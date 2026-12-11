package nebflow.core.mcp

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import io.circe.generic.auto.*
import io.circe.syntax.*
import io.circe.{Json, JsonObject, parser}
import nebflow.net.HttpFaces
import nebflow.shared.NebflowLogger

import java.io.{BufferedReader, InputStreamReader, PrintWriter}
import java.util.concurrent.{ConcurrentHashMap, atomic}

import scala.concurrent.duration.DurationInt
import scala.concurrent.{ExecutionContext, Promise}

/** MCP Transport interface */
trait McpTransport:
  def send(request: JsonRpcRequest): IO[JsonRpcResponse]
  def sendNotification(notification: JsonRpcNotification): IO[Unit]
  def onNotification(handler: JsonRpcNotification => IO[Unit]): IO[Unit]
  def close(): IO[Unit]

/** MCP protocol version (2025-06-18 — latest stable, Streamable HTTP). */
object McpProtocol:
  val Version = "2025-06-18"

/** Stdio transport — communicates with MCP server via subprocess stdin/stdout. */
class StdioTransport private (
  command: String,
  args: List[String],
  env: Map[String, String],
  proc: Process,
  stdin: PrintWriter,
  stdout: BufferedReader
) extends McpTransport:

  private val logger = NebflowLogger.forName("nebflow.mcp.stdio")
  private val stderrTail = new java.util.concurrent.ConcurrentLinkedDeque[String]()
  private val stderrTailLimit = 20
  @volatile private var exitCode: Option[Int] = None

  private[mcp] def startupDiagnostics: String =
    if exitCode.isEmpty && !proc.isAlive then
      try exitCode = Some(proc.exitValue())
      catch case _: IllegalThreadStateException => ()
    val tail = stderrTail.toArray(new Array[String](0)).mkString(" | ")
    s"exitCode=${exitCode.map(_.toString).getOrElse("running/unknown")}, stderrTail=${
        if tail.isEmpty then "<empty>" else tail
      }"

  private val counter = new atomic.AtomicInteger(0)
  private val pending = new ConcurrentHashMap[String, Promise[JsonRpcResponse]]()
  private val notificationHandlers = new java.util.concurrent.CopyOnWriteArrayList[JsonRpcNotification => IO[Unit]]()
  @volatile private var running = true

  /** Called by factory after construction to start reader threads. */
  private[mcp] def startReaderThreads(): Unit =
    // Capture exit status independently of stderr/stdout draining.
    val exitThread = new Thread(
      (
        () =>
          try exitCode = Some(proc.waitFor())
          catch case _: InterruptedException => ()
      ),
      "mcp-process-exit"
    )
    exitThread.setDaemon(true)
    exitThread.start()

    // stderr reader thread — logs server stderr through nebflow logger
    val stderrThread = new Thread(
      () =>
        try
          val errReader = new BufferedReader(
            new InputStreamReader(proc.getErrorStream, java.nio.charset.StandardCharsets.UTF_8)
          )
          var line: String = null
          var stderrOpen = true
          while running && stderrOpen do
            line = errReader.readLine()
            if line != null then
              stderrTail.addLast(line.take(1000))
              while stderrTail.size() > stderrTailLimit do stderrTail.pollFirst()
              logger.info(s"[stderr] $line")
            else stderrOpen = false
        catch case _: Exception => () // stderr closed, that's fine
      ,
      "mcp-stderr-reader"
    )
    stderrThread.setDaemon(true)
    stderrThread.start()

    // stdout reader thread — dispatches responses and notifications
    val readerThread = new Thread(
      () =>
        try
          while running do
            val line = stdout.readLine()
            if line != null then
              parser.parse(line) match
                case Left(err) =>
                  logger.warn(s"Failed to parse MCP message: ${err.message}")
                case Right(json) =>
                  // Distinguish: messages with "id" are responses, without are notifications
                  val hasId = json.hcursor.downField("id").as[Json].toOption.exists(_ != Json.Null)
                  if hasId then dispatchResponse(json) else dispatchNotification(json)
            else
              running = false
              // Wait briefly for the exiting subprocess to finish terminating and flushing stderr
              // so startupDiagnostics captures the real exitCode and stderrTail instead of "running/unknown".
              try
                if exitCode.isEmpty then proc.waitFor(500, java.util.concurrent.TimeUnit.MILLISECONDS)
                if exitCode.isEmpty && !proc.isAlive then exitCode = Some(proc.exitValue())
                stderrThread.join(200)
              catch case _: InterruptedException => ()
              val remaining = new java.util.ArrayList(pending.values())
              pending.clear()
              remaining.forEach(_.failure(new RuntimeException(s"MCP subprocess stdout closed; ${startupDiagnostics}")))
        catch
          case _: InterruptedException => () // normal shutdown
          case e: Exception =>
            running = false
            // Notify all pending promises so callers don't hang forever
            val failure =
              new RuntimeException(s"MCP subprocess stdout reader failed; ${startupDiagnostics}: ${e.getMessage}", e)
            val remaining = new java.util.ArrayList(pending.values())
            pending.clear()
            remaining.forEach(_.failure(failure))
      ,
      "mcp-stdout-reader"
    )
    readerThread.setDaemon(true)
    readerThread.start()

  end startReaderThreads

  private def dispatchResponse(json: Json): Unit =
    val id = json.hcursor.downField("id").as[Json].getOrElse(Json.Null)
    val idStr = id.toString
    pending.get(idStr) match
      case null => logger.warn(s"Received response with unknown id: $idStr")
      case p =>
        val result = json.hcursor.downField("result").as[Json].toOption
        val error = json.hcursor.downField("error").as[Json].toOption
        val response = error match
          case Some(err) =>
            val code = err.hcursor.downField("code").as[Int].getOrElse(-1)
            val msg = err.hcursor.downField("message").as[String].getOrElse("Unknown error")
            JsonRpcResponse(id = id, error = Some(JsonRpcError(code, msg)))
          case None =>
            JsonRpcResponse(id = id, result = result)
        p.success(response)
        pending.remove(idStr)

  end dispatchResponse

  private def dispatchNotification(json: Json): Unit =
    val method = json.hcursor.downField("method").as[String].toOption.getOrElse("")
    val params = json.hcursor.downField("params").as[JsonObject].toOption
    val notification = JsonRpcNotification(method = method, params = params)
    // Fire and forget — handlers run on the reader thread's EC via IO.eval
    notificationHandlers.forEach { handler =>
      handler(notification).unsafeRunAndForget()
    }

  def send(request: JsonRpcRequest): IO[JsonRpcResponse] =
    IO.defer {
      val id = counter.incrementAndGet()
      val reqWithId = request.copy(id = Json.fromInt(id))
      val idStr = Json.fromInt(id).toString
      val p = Promise[JsonRpcResponse]()

      // Register promise FIRST, then write — prevents race with fast server
      pending.put(idStr, p)

      val cancelToken: IO[Unit] = IO {
        pending.remove(idStr)
        p.failure(new RuntimeException(s"MCP request $id cancelled"))
        ()
      }

      IO.blocking {
        stdin.println(reqWithId.asJson.deepDropNullValues.noSpaces)
        stdin.flush()
      } *> IO.async { (cb: Either[Throwable, JsonRpcResponse] => Unit) =>
        p.future.onComplete {
          case scala.util.Success(r) => cb(Right(r))
          case scala.util.Failure(e) => cb(Left(e))
        }(ExecutionContext.global)
        IO.pure(Some(cancelToken))
      }
    }

  def sendNotification(notification: JsonRpcNotification): IO[Unit] =
    IO.blocking {
      stdin.println(notification.asJson.deepDropNullValues.noSpaces)
      stdin.flush()
    }

  def onNotification(handler: JsonRpcNotification => IO[Unit]): IO[Unit] =
    IO { notificationHandlers.add(handler); () }

  def close(): IO[Unit] = IO {
    running = false
    proc.destroy()
    // Notify all pending promises so callers receive an error instead of hanging
    val remaining = new java.util.ArrayList(pending.values())
    pending.clear()
    remaining.forEach(_.failure(new RuntimeException("MCP transport closed")))
  }

end StdioTransport

object StdioTransport:

  /**
   * Factory method — creates process inside IO for proper error handling.
   * cwd（协议符合度批）：Some(dir) → 子进程在该目录运行（插件 MCP §11.1-7
   * 插件根/占位展开后的绝对路径；全局配置缺省 None = 继承进程 cwd，零变化）。
   */
  def apply(
    command: String,
    args: List[String],
    env: Map[String, String],
    cwd: Option[os.Path] = None
  ): IO[StdioTransport] =
    IO.blocking {
      val processBuilder = new ProcessBuilder((command :: args)*)
        .redirectInput(ProcessBuilder.Redirect.PIPE)
        .redirectOutput(ProcessBuilder.Redirect.PIPE)
        .redirectError(ProcessBuilder.Redirect.PIPE)
      cwd.foreach(d => processBuilder.directory(new java.io.File(d.toString)))
      env.foreach { case (k, v) => processBuilder.environment().put(k, v) }
      val proc = processBuilder.start()
      // MCP JSON-RPC uses UTF-8. Explicit charset prevents garbled text on Windows
      // where the default charset is GBK/CP936.
      val stdin = new PrintWriter(
        new java.io.OutputStreamWriter(proc.getOutputStream, java.nio.charset.StandardCharsets.UTF_8),
        true
      )
      val stdout = new BufferedReader(
        new InputStreamReader(proc.getInputStream, java.nio.charset.StandardCharsets.UTF_8)
      )
      new StdioTransport(command, args, env, proc, stdin, stdout)
    }.flatTap { transport =>
      // Start reader threads after construction
      IO(transport.startReaderThreads())
    }
end StdioTransport

/**
 * HTTP transport — Streamable HTTP (MCP 2025-06-18).
 *
 * One POST per JSON-RPC message, `Accept: application/json, text/event-stream`.
 * The response is either a single JSON document (application/json) or an SSE
 * stream (text/event-stream) whose `data:` events carry the JSON-RPC response.
 * A session id returned by the server (typically on initialize) is captured
 * and sent on all subsequent requests; DELETE closes the session.
 */
class HttpTransport(url: String, headers: Map[String, String]) extends McpTransport:

  import sttp.client4.*

  private val logger = NebflowLogger.forName("nebflow.mcp.http")
  // backend 构造经统一出站网络层（阶段 3 第一批收编）：每实例新建（无参
  // HttpClientSyncBackend 形态逐字承接），close() 释放纪律在本类保留。
  private val backend = HttpFaces.sttpSyncBare()
  private val baseUrl = url.replaceAll("/+$", "")
  private val counter = new atomic.AtomicInteger(0)
  private val notificationHandlers = new java.util.concurrent.CopyOnWriteArrayList[JsonRpcNotification => IO[Unit]]()

  /** Session id from the server (initialize response header) — sent on later requests. */
  @volatile private var sessionId: Option[String] = None

  private def baseRequest(body: String): Request[Either[String, String]] =
    var req = basicRequest
      .post(uri"$baseUrl")
      .header("content-type", "application/json")
      .header("Accept", "application/json, text/event-stream")
      .header("MCP-Protocol-Version", McpProtocol.Version)
      .readTimeout(30.seconds)
      .body(body)
    sessionId.foreach(sid => req = req.header("Mcp-Session-Id", sid))
    headers.foreach { case (k, v) => req = req.header(k, v) }
    req

  def send(request: JsonRpcRequest): IO[JsonRpcResponse] = IO.blocking {
    val json = request.asJson.deepDropNullValues
    val response = baseRequest(json.noSpaces).response(asStringAlways).send(backend)

    // Capture session id from the response (typically the initialize response).
    response.headers
      .find(_.name.equalsIgnoreCase("Mcp-Session-Id"))
      .foreach(h => sessionId = Some(h.value))

    val contentType = response.contentType.getOrElse("application/json")
    if contentType.contains("text/event-stream") then parseSseResponse(response.body, request.id)
    else parseJsonResponse(response.body)
  }

  def sendNotification(notification: JsonRpcNotification): IO[Unit] = IO.blocking {
    val json = notification.asJson.deepDropNullValues
    baseRequest(json.noSpaces).response(asStringAlways).send(backend)
    ()
  }

  def onNotification(handler: JsonRpcNotification => IO[Unit]): IO[Unit] =
    IO { notificationHandlers.add(handler); () }

  def close(): IO[Unit] = IO.blocking {
    // Per Streamable HTTP spec, DELETE with the session id terminates the session.
    sessionId.foreach { sid =>
      try
        basicRequest
          .delete(uri"$baseUrl")
          .header("Mcp-Session-Id", sid)
          .response(asStringAlways)
          .send(backend)
      catch case _: Exception => () // best-effort session teardown
    }
    backend.close()
  }

  /** Parse a single-JSON response body into a JSON-RPC response. */
  private def parseJsonResponse(body: String): JsonRpcResponse =
    parser.parse(body) match
      case Left(err) => throw new RuntimeException(s"Failed to parse MCP response: ${err.message}")
      case Right(json) => jsonToResponse(json)

  /**
   * Parse an SSE body — multiple `data: {...}` events separated by blank lines
   * (notifications + the response). Returns the event whose id matches the
   * request id, falling back to the first event carrying an id.
   */
  private def parseSseResponse(body: String, requestId: Json): JsonRpcResponse =
    val events = body
      .split("\n\n")
      .toList
      .flatMap { block =>
        block.linesIterator.collect { case l if l.startsWith("data:") => l.drop("data:".length).trim }.toList
      }
      .flatMap(line => parser.parse(line).toOption)

    val matched = events.find(j => j.hcursor.downField("id").as[Json].toOption.exists(_ == requestId))
    val responseJson = matched
      .orElse(events.find(j => j.hcursor.downField("id").as[Json].toOption.exists(_ != Json.Null)))
    responseJson match
      case Some(json) => jsonToResponse(json)
      case None =>
        throw new RuntimeException(
          s"No JSON-RPC response in SSE stream (request id $requestId, ${events.size} event(s))"
        )

  end parseSseResponse

  private def jsonToResponse(json: Json): JsonRpcResponse =
    val id = json.hcursor.downField("id").as[Json].getOrElse(Json.Null)
    val result = json.hcursor.downField("result").as[Json].toOption
    val error = json.hcursor.downField("error").as[Json].toOption
    error match
      case Some(err) =>
        val code = err.hcursor.downField("code").as[Int].getOrElse(-1)
        val msg = err.hcursor.downField("message").as[String].getOrElse("Unknown error")
        JsonRpcResponse(id = id, error = Some(JsonRpcError(code, msg)))
      case None => JsonRpcResponse(id = id, result = result)

end HttpTransport
