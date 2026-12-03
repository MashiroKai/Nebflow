package nebflow.core.mcp

import cats.effect.{Deferred, IO, Ref}
import io.circe.{Json, JsonObject}
import io.circe.syntax.*
import munit.CatsEffectSuite
import nebflow.core.mcp.McpCardProtocol.*
import nebflow.core.tools.ToolContext

import scala.concurrent.duration.*

/** Protocol-level host/plugin interaction tests for the plugin-card-fix batch. */
class McpCardLifecycleSpec extends CatsEffectSuite:
  private val sessionId = "sess-lifecycle"
  private val serverId = "plugin_email-card_email"

  private def cardJson(cardType: String, fallback: Option[String] = None): Json =
    val base = Json.obj(
      "protocolVersion" -> "1.0".asJson,
      "status" -> "pending_user_action".asJson,
      "cardId" -> "email_confirm_1".asJson,
      "cardType" -> cardType.asJson,
      "title" -> "发送邮件确认".asJson,
      "revision" -> 1.asJson,
      "timeoutSec" -> 3600.asJson,
      "fields" -> Json.arr(
        Json.obj(
          "key" -> "to".asJson,
          "label" -> "收件人".asJson,
          "type" -> "email_list".asJson,
          "editable" -> true.asJson,
          "required" -> true.asJson,
          "value" -> Json.arr("alice@example.com".asJson)
        ),
        Json.obj(
          "key" -> "subject".asJson,
          "label" -> "主题".asJson,
          "type" -> "text".asJson,
          "editable" -> true.asJson,
          "required" -> true.asJson,
          "value" -> "周报".asJson,
          "maxLength" -> 100.asJson
        ),
        Json.obj(
          "key" -> "from_account".asJson,
          "label" -> "发件账号".asJson,
          "type" -> "text".asJson,
          "editable" -> false.asJson,
          "required" -> true.asJson,
          "value" -> "bot@stand.local".asJson
        )
      )
    )
    fallback.fold(base)(ft => Json.fromJsonObject(base.asObject.get.add("fallbackText", ft.asJson)))

  private def pluginTransport(
    onToolCall: IO[JsonRpcResponse],
    onCardAction: IO[JsonRpcResponse]
  ): McpTransport =
    new McpTransport:
      def send(request: JsonRpcRequest): IO[JsonRpcResponse] =
        request.method match
          case "tools/call" => onToolCall
          case "mcp/card_action" => onCardAction
          case _ => IO.pure(JsonRpcResponse(id = request.id, result = Some(Json.obj())))
      def sendNotification(notification: JsonRpcNotification): IO[Unit] = IO.unit
      def onNotification(handler: JsonRpcNotification => IO[Unit]): IO[Unit] = IO.unit
      def close(): IO[Unit] = IO.unit

  private def cardResult(cardType: String, fallback: Option[String] = None): IO[JsonRpcResponse] =
    IO.pure(
      JsonRpcResponse(
        id = Json.fromInt(1),
        result = Some(
          Json.obj(
            "content" -> Json.arr(Json.obj("type" -> "text".asJson, "text" -> "请确认发送邮件".asJson)),
            "structuredContent" -> cardJson(cardType, fallback)
          )
        )
      )
    )

  private def ctxWith(coordinator: McpCardCoordinator): ToolContext =
    ToolContext(
      projectRoot = ".",
      sessionId = Some(sessionId),
      rootSessionId = Some(sessionId),
      mcpCardCoordinator = Some(coordinator),
      wsSend = Some((_: Json) => IO.unit)
    )

  private def setup(
    cardType: String = "structured_confirm",
    fallback: Option[String] = None,
    onCardAction: IO[JsonRpcResponse] = IO.pure(
      JsonRpcResponse(
        id = Json.fromInt(2),
        result = Some(
          Json.obj(
            "content" -> Json.arr(Json.obj("type" -> "text".asJson, "text" -> "已投递".asJson))
          )
        )
      )
    ),
    actionTimeout: Option[FiniteDuration] = None
  ): IO[(McpCardStore, McpClient, Ref[IO, Int], McpCardCoordinator)] =
    for
      awaits <- Ref.of[IO, Int](0)
      transport <- IO.delay(pluginTransport(cardResult(cardType, fallback), onCardAction))
      client <- IO.delay(new McpClient(serverId, transport, callTimeout = actionTimeout))
      store <- McpCardStore.create(None, None, None, _ => IO.pure(Some(client)))
      coordinator <- IO.delay(new McpCardCoordinator:
        def awaitCard(
          sid: String,
          toolName: String,
          originalArguments: JsonObject,
          card: McpCardPayload,
          client: McpClient,
          ctx: ToolContext
        ): IO[Either[nebflow.core.tools.ToolError, String]] =
          awaits.update(_ + 1) *> store.awaitCard(sid, toolName, originalArguments, card, client, ctx)
        def submitUserAction(requestId: String, sid: String, decision: String, submittedValues: Map[String, Json]) =
          store.submitUserAction(requestId, sid, decision, submittedValues)
        def interruptSession(sid: String, reason: String) = store.interruptSession(sid, reason)
        def getCard(requestId: String) = store.getCard(requestId)
        def reconcileOnBoot: IO[Unit] = store.reconcileOnBoot)
      tool <- IO.delay(createMcpToolWrapper(serverId, McpTool("send_email", None, JsonObject.empty), client))
      _ <- IO.delay(McpClientRegistry.register(serverId, client))
    yield (store, client, awaits, coordinator)

  private def runTool(
    coordinator: McpCardCoordinator,
    client: McpClient
  ): IO[Either[nebflow.core.tools.ToolError, String]] =
    val tool = createMcpToolWrapper(serverId, McpTool("send_email", None, JsonObject.empty), client)
    tool.call(JsonObject.empty, ctxWith(coordinator))

  private def pendingCard(store: McpCardStore): IO[McpCardStore.McpCardRecord] =
    def loop: IO[McpCardStore.McpCardRecord] =
      store.pendingCardsForSession(sessionId).flatMap {
        case cards if cards.nonEmpty => IO.pure(cards.head)
        case _ => IO.sleep(10.millis) *> loop
      }
    loop
      .timeout(2.seconds)
      .flatMap { case card =>
        IO.pure(card)
      }
      .handleErrorWith { _ =>
        store
          .cardsForSession(sessionId)
          .flatMap(cards => IO.raiseError(new RuntimeException(s"expected pending card; store snapshot=$cards")))
      }

  test("fix① plugin response unknown cardType is plain text and never suspends"):
    for
      transport <- IO.delay(
        pluginTransport(
          cardResult("alien_rejector", Some("fallback from plugin")),
          IO.pure(JsonRpcResponse(id = Json.fromInt(2)))
        )
      )
      client <- IO.delay(new McpClient(serverId, transport))
      store <- McpCardStore.create(None, None, None, _ => IO.pure(Some(client)))
      awaits <- Ref.of[IO, Int](0)
      coordinator <- IO.delay(new McpCardCoordinator:
        def awaitCard(s: String, t: String, a: JsonObject, c: McpCardPayload, cl: McpClient, ctx: ToolContext) =
          awaits.update(_ + 1) *> store.awaitCard(s, t, a, c, cl, ctx)
        def submitUserAction(r: String, s: String, d: String, v: Map[String, Json]) = store.submitUserAction(r, s, d, v)
        def interruptSession(s: String, reason: String) = store.interruptSession(s, reason)
        def getCard(r: String) = store.getCard(r)
        def reconcileOnBoot = store.reconcileOnBoot)
      tool <- IO.delay(createMcpToolWrapper(serverId, McpTool("send_email", None, JsonObject.empty), client))
      result <- tool.call(JsonObject.empty, ctxWith(coordinator))
      count <- awaits.get
    yield
      // 负控：撤掉未知类型分支后，工具将走 awaitCard；此断言翻红。
      assertEquals(count, 0)
      assertEquals(result, Right("fallback from plugin"))

  test("fix① host parser rejects unknown cardType and explains fallback"):
    val result = parseCallToolResult(
      Some(Json.obj("structuredContent" -> cardJson("alien_rejector"))),
      None
    )
    result match
      case McpCallOutcome.UnsupportedCard(cardType, text) =>
        assertEquals(cardType, "alien_rejector")
        assert(text.contains("alien_rejector"))
      case other => fail(s"Expected UnsupportedCard, got $other")
    assert(validateCardJson(cardJson("alien_rejector")).isLeft)

  test("fix① negative control: supported cardType still suspends"):
    val parsed = parseCallToolResult(cardResult("structured_confirm").unsafeRunSync().result, None)
    assert(parsed.isInstanceOf[McpCallOutcome.PendingCard], clues(parsed))
    for
      (store, client, awaits, coordinator) <- setup()
      fiber <- runTool(coordinator, client).start
      _ <- pendingCard(store)
      count <- awaits.get
      records <- store.cardsForSession(sessionId)
      _ <- fiber.cancel
    yield
      assertEquals(count, 1)
      assertEquals(records.size, 1)

  test("fix② plugin-side JSON-RPC error ends failed and reaches model as failed tool result"):
    for
      failure <- IO.pure(JsonRpcResponse(id = Json.fromInt(2), error = Some(JsonRpcError(-32000, "smtp reset"))))
      (store, client, _, coordinator) <- setup(onCardAction = IO.pure(failure))
      fiber <- runTool(coordinator, client).start
      card <- pendingCard(store)
      outcome <- store.submitUserAction(card.requestId, sessionId, "confirm", Map.empty)
      toolResult <- fiber.joinWithNever
    yield
      assertEquals(outcome.toOption.map(_.record.status), Some("failed"))
      assert(outcome.toOption.flatMap(_.record.resultSummary).exists(_.contains("smtp reset")))
      assert(toolResult.swap.toOption.exists(_.message.contains("插件执行失败")))

  test("fix② timeout in mcp/card_action is returned as failure"):
    for
      never <- Deferred[IO, JsonRpcResponse]
      (store, client, _, coordinator) <- setup(onCardAction = never.get, actionTimeout = Some(200.millis))
      fiber <- runTool(coordinator, client).start
      card <- pendingCard(store)
      outcome <- store.submitUserAction(card.requestId, sessionId, "confirm", Map.empty).timeout(2.seconds)
      toolResult <- fiber.joinWithNever.timeout(2.seconds)
      record <- store.getCard(card.requestId)
    yield
      assertEquals(outcome.toOption.map(_.record.status), Some("failed"))
      assert(
        outcome.toOption
          .flatMap(_.record.resultSummary)
          .exists(text => text.contains("timed out") || text.contains("超时"))
      )
      assert(
        toolResult.swap.toOption.exists(error => error.message.contains("timed out") || error.message.contains("超时"))
      )
      assertEquals(record.map(_.status), Some("failed"))

  test("fix② negative control: same-process action completes and non-pending resubmission is rejected"):
    for
      (store, client, _, coordinator) <- setup()
      fiber <- runTool(coordinator, client).start
      card <- pendingCard(store)
      outcome <- store.submitUserAction(card.requestId, sessionId, "confirm", Map.empty)
      result <- fiber.joinWithNever
      repeated <- store.submitUserAction(card.requestId, sessionId, "confirm", Map.empty)
    yield
      assertEquals(outcome.toOption.map(_.record.status), Some("confirmed"))
      assertEquals(outcome.toOption.map(_.wasPostRestart), Some(false))
      assert(repeated.isLeft)
      assert(result.isRight)

  test("fix③ interrupt invalidates unconsumed pending cards and ends tool call"):
    for
      (store, client, _, coordinator) <- setup()
      fiber <- runTool(coordinator, client).start
      card <- pendingCard(store)
      count <- store.invalidatePendingForSession(sessionId, "turn-interrupted")
      result <- fiber.joinWithNever.timeout(2.seconds).handleErrorWith { _ =>
        store
          .cardsForSession(sessionId)
          .flatMap(cards =>
            IO.raiseError(new RuntimeException(s"tool did not finish after invalidation; store snapshot=$cards"))
          )
      }
      record <- store.getCard(card.requestId)
    yield
      // 负控：撤掉 invalidation 实现后 status/count/tool-result 均翻红。
      assertEquals(count, 1)
      assertEquals(record.map(_.status), Some("invalidated"))
      assert(record.flatMap(_.resultSummary).exists(_.contains("已失效")))
      assert(result.isLeft)

  test("fix③ accepted action finishes after interrupt and is marked unconsumed"):
    for
      started <- Deferred[IO, Unit]
      release <- Deferred[IO, JsonRpcResponse]
      gate = started.complete(()).void *> release.get
      (store, client, _, coordinator) <- setup(onCardAction = gate)
      fiber <- runTool(coordinator, client).start
      card <- pendingCard(store)
      action <- store.submitUserAction(card.requestId, sessionId, "confirm", Map.empty).start
      _ <- started.get.timeout(2.seconds)
      _ <- store.interruptSession(sessionId, "turn-interrupted")
      during <- store.getCard(card.requestId)
      _ <- release.complete(
        JsonRpcResponse(
          id = Json.fromInt(2),
          result = Some(
            Json.obj(
              "content" -> Json.arr(Json.obj("type" -> "text".asJson, "text" -> "messageId=42".asJson))
            )
          )
        )
      )
      outcome <- action.joinWithNever.timeout(2.seconds)
      record <- store.getCard(card.requestId)
      _ <- fiber.cancel
    yield
      assertEquals(during.map(_.interrupted), Some(true), "accepted action is marked interrupted before result")
      assertEquals(during.map(_.status), Some("pending"), "accepted action remains reserved")
      assertEquals(record.map(_.status), Some("confirmed"))
      assert(outcome.toOption.exists(_.unconsumed), "no consumer: route must persist a system receipt")
