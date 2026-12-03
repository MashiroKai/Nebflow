package nebflow.core.mcp

import cats.effect.IO
import cats.syntax.all.*
import io.circe.syntax.*
import io.circe.{Json, JsonObject}
import nebflow.core.tools.{Tool, ToolContext, ToolRegistry}
import nebflow.shared.NebflowLogger

import scala.concurrent.duration.*

class McpClient(serverId: String, transport: McpTransport, callTimeout: Option[FiniteDuration] = None):
  private val logger = NebflowLogger.forName(s"nebflow.mcp.client.$serverId")
  private val counter = new java.util.concurrent.atomic.AtomicInteger(0)

  private def nextId: Json = Json.fromInt(counter.incrementAndGet())

  def initialize(): IO[Unit] =
    val request = JsonRpcRequest(
      id = nextId,
      method = "initialize",
      params = Some(
        JsonObject.fromIterable(
          List(
            "protocolVersion" -> McpProtocol.Version.asJson,
            "capabilities" -> Json.obj(),
            "clientInfo" -> Json.obj("name" -> "nebflow".asJson, "version" -> "1.0.0".asJson)
          )
        )
      )
    )
    for
      response <- transport.send(request)
      _ <- response.error match
        case Some(err) => IO.raiseError(new RuntimeException(s"MCP initialize failed: ${err.message}"))
        case None => IO.unit
      // Complete handshake per MCP spec: send initialized notification
      _ <- transport.sendNotification(JsonRpcNotification(method = "notifications/initialized"))
      _ <- logger.info(s"Handshake complete")
    yield ()

  end initialize

  def listTools(): IO[List[McpTool]] =
    val request = JsonRpcRequest(
      id = nextId,
      method = "tools/list",
      params = Some(JsonObject.empty)
    )
    transport.send(request).timeout(30.seconds).map { response =>
      response.result match
        case Some(result) =>
          result.hcursor.downField("tools").as[List[Json]].getOrElse(Nil).flatMap { t =>
            val name = t.hcursor.downField("name").as[String].getOrElse("")
            val desc = t.hcursor.downField("description").as[String].toOption
            val schema = t.hcursor.downField("inputSchema").as[JsonObject].getOrElse(JsonObject.empty)
            if name.nonEmpty then Some(McpTool(name, desc, schema))
            else
              logger.warn(s"Skipping malformed tool from server '$serverId': missing 'name' field")
              None
          }
        case None => Nil
    }

  end listTools

  def callTool(name: String, arguments: JsonObject): IO[String] =
    val request = JsonRpcRequest(
      id = nextId,
      method = "tools/call",
      params = Some(
        JsonObject.fromIterable(
          List(
            "name" -> name.asJson,
            "arguments" -> Json.fromJsonObject(arguments)
          )
        )
      )
    )
    // R3 (wait-timeout-fix, 2026-09-03 作者裁定②): the blanket 120s client
    // hard top is REMOVED — MCP tools now share the built-in tools' semantics:
    // run to completion (browser automation / deep retrieval / long simulation
    // are legitimate), with the session-level backstops (no-progress ceiling /
    // TaskStuckWatcher) catching truly wedged calls. A server may still opt in
    // to a per-server ceiling via `timeoutMs` in its config (R3 field design):
    // absent = unbounded, set = this server's tools are capped with the same
    // error semantics as before (TimeoutException → ToolError "Error: …").
    // NOTE: tools/list keeps its fixed 30s probe — infrastructure discovery,
    // not tool execution.
    val send = transport.send(request)
    callTimeout
      .fold(send)(send.timeout(_))
      .map { response =>
        response.result match
          case Some(result) => McpCardProtocol.extractContentText(result)
          case None =>
            response.error match
              case Some(err) => s"[MCP Error ${err.code}] ${err.message}"
              case None => ""
      }
  end callTool

  def callToolOutcome(name: String, arguments: JsonObject): IO[McpCardProtocol.McpCallOutcome] =
    val request = JsonRpcRequest(
      id = nextId,
      method = "tools/call",
      params = Some(
        JsonObject.fromIterable(
          List(
            "name" -> name.asJson,
            "arguments" -> Json.fromJsonObject(arguments)
          )
        )
      )
    )
    val send = transport.send(request)
    callTimeout
      .fold(send)(send.timeout(_))
      .map { response =>
        McpCardProtocol.parseCallToolResult(response.result, response.error)
      }
  end callToolOutcome

  def sendCardAction(
    cardId: String,
    toolName: String,
    decision: String,
    finalValues: Map[String, Json],
    diff: McpCardProtocol.McpCardDiff,
    originalArguments: JsonObject
  ): IO[Either[String, (String, Boolean)]] =
    val params = McpCardProtocol.buildCardActionParams(cardId, toolName, decision, finalValues, diff, originalArguments)
    val request = JsonRpcRequest(
      id = nextId,
      method = "mcp/card_action",
      params = Some(params)
    )
    // card_action 是用户已确认后的动作回传，必须有界：与普通 MCP 工具的可选无界时限
    // 不同，永远 pending 会让人误以为动作还在执行。缺省 30s；若服务器显式配置更短
    // 的 ceiling 则服从较短值。超时由下方 handleError 转成 Left，让 Store 写 failed 终态。
    val actionCeiling = callTimeout.fold(30.seconds)(_.min(30.seconds))
    val send = transport.send(request)
    send
      .timeout(actionCeiling)
      .map { response =>
        response.result match
          case Some(result) =>
            val text = McpCardProtocol.extractContentText(result)
            val isErr = result.hcursor.downField("isError").as[Boolean].getOrElse(false)
            Right((text, isErr))
          case None =>
            response.error match
              case Some(err) => Left(s"[MCP Error ${err.code}] ${err.message}")
              case None => Left("Empty mcp/card_action response")
      }
      .handleError {
        case _: java.util.concurrent.TimeoutException => Left(s"mcp/card_action timed out after $actionCeiling")
        case e => Left(s"mcp/card_action failed: ${e.getMessage}")
      }
  end sendCardAction

  def close(): IO[Unit] = transport.close()

end McpClient

object McpClientRegistry:
  private val activeClients = new java.util.concurrent.ConcurrentHashMap[String, McpClient]()
  def register(serverId: String, client: McpClient): Unit = activeClients.put(serverId, client)
  def unregister(serverId: String): Unit = activeClients.remove(serverId)
  def get(serverId: String): Option[McpClient] = Option(activeClients.get(serverId))

def createMcpToolWrapper(serverId: String, tool: McpTool, client: McpClient): Tool =
  McpClientRegistry.register(serverId, client)
  val toolName = s"mcp__${serverId}__${tool.name}"
  new Tool:
    def name: String = toolName
    def description: String = tool.description.getOrElse(s"MCP tool: ${tool.name}")
    def inputSchema: JsonObject = tool.inputSchema
    def call(input: JsonObject, ctx: ToolContext): IO[Either[nebflow.core.tools.ToolError, String]] =
      client
        .callToolOutcome(tool.name, input)
        .flatMap {
          case McpCardProtocol.McpCallOutcome.Normal(text, isError) =>
            if isError then IO.pure(Left(nebflow.core.tools.ToolError(text)))
            else IO.pure(Right(text))
          case McpCardProtocol.McpCallOutcome.MalformedCard(err) =>
            IO.pure(Left(nebflow.core.tools.ToolError(s"Malformed MCP card payload: $err")))
          case McpCardProtocol.McpCallOutcome.UnsupportedCard(_, text) =>
            // ① 未知 cardType：宿主不渲染、不挂起；工具结果就是这段纯文本（不是错误——
            //    插件声明的 fallbackText 是其合法降级面，旧宿主同样按文本展示）。
            IO.pure(Right(text))
          case McpCardProtocol.McpCallOutcome.PendingCard(card, _) =>
            ctx.mcpCardCoordinator match
              case Some(coord) => coord.awaitCard(serverId, tool.name, input, card, client, ctx)
              case None =>
                IO.pure(Right(card.fallbackText.getOrElse(s"[Card Pending] ${card.title} (cardId=${card.cardId})")))
        }
        .handleError { e =>
          Left(nebflow.core.tools.ToolError(s"Error: ${e.getMessage}"))
        }
    def summarize(input: JsonObject): String = s"[MCP] ${tool.name}"
    def summarizeResult(input: JsonObject, result: String): String =
      val firstLine = result.split("\n").headOption.getOrElse("")
      if firstLine.length > 80 then firstLine.take(80) + "..." else firstLine
