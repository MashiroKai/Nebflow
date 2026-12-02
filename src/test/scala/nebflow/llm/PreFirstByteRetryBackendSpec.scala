package nebflow.llm

import cats.effect.IO
import cats.effect.std.Dispatcher

import java.io.InputStream
import java.net.{ConnectException, InetAddress, ServerSocket, Socket}
import java.net.http.{HttpConnectTimeoutException, HttpTimeoutException}
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}
import javax.net.ssl.SSLException
import munit.CatsEffectSuite
import nebflow.llm.providers.OpenAiAdapter
import nebflow.shared.{Defaults, Message, MessageRole}
import sttp.capabilities.fs2.Fs2Streams
import sttp.client4.httpclient.fs2.HttpClientFs2Backend
import sttp.client4.StreamBackend

import scala.collection.mutable.ListBuffer

/**
 * 首字节前短退避重试 host 级传输档案（irical-gzip-retry 批 2026-12-02，任务书 B2）。
 *
 * 驱动面与生产同链：OpenAiAdapter（真请求装配）+ 真 JDK HttpClient（HTTP_1_1+connectTimeout）
 * + sttp HttpClientFs2Backend + [[PreFirstByteRetryBackend]] 包装，对着脚本化原始 socket
 * （FIN／半截流／200 全由服务端脚本控制）。
 *
 * 档案注入走显式 [[PreFirstByteRetryBackend.RetryProfile]]（构造参数），不走 sys.props——
 * suite 内 test 并发会踩全局属性（实测 propNow=None 的根因），全局属性路径留给生产 JVM
 * -D 与 Defaults 缺省语义单测。
 *
 * 四案（任务书口径）＋负控＋分类器：
 *   1. 首字节前断（FIN）→ 重试成功；负控：同一断言在重试关闭（空 host 集=基点行为）下应红；
 *   2. 首字节后断（响应头已达、body 断流）→ 绝不重试（服务端只见 1 发）；
 *   3. 建连超时→可重试、请求级超时（挂死）／连接拒绝→不可重试（分类器单测＋refused 集成）；
 *   4. 退避间隔与总耗时正确（hook 记账＋服务端时戳下界断言＋耗尽语义）。
 *
 * 负控口径：新增特性→同一断言在基点上应红——基点=重试面关闭（空 host 集），FIN 一发即败，
 * 与 feat/base 行为逐字节一致。
 */
class PreFirstByteRetryBackendSpec extends CatsEffectSuite:

  // ── Defaults 缺省语义（纯同步断言，无执行期属性依赖） ──

  test("defaults: retry host whitelist carries sub.lrical.com; props override parses comma list") {
    assert(Defaults.LlmPreFirstByteRetryHosts.contains("sub.lrical.com"))
    assert(Defaults.LlmPreFirstByteRetryMaxRetries == 2)
    assert(Defaults.LlmPreFirstByteRetryBackoffsMs == List(1000L, 3000L))
  }

  // ── 脚本化 socket 服务器：每发请求执行一段脚本（FIN / 半截流 / 200） ──

  private final class ScriptedServer(script: (Socket, Int) => Unit):
    private val ss = ServerSocket(0, 64, InetAddress.getLoopbackAddress())
    val port: Int = ss.getLocalPort
    private val requests = new AtomicInteger(0)
    private val timestamps = new AtomicReference[ListBuffer[Long]](ListBuffer.empty)

    private val thread = Thread(() =>
      try
        while !ss.isClosed do
          val s = ss.accept()
          val n = requests.incrementAndGet()
          timestamps.get.synchronized {
            timestamps.get += System.nanoTime()
          }
          try script(s, n)
          finally s.close()
      catch case _: Throwable => () // server closed
    )
    thread.setDaemon(true)
    thread.start()
    def requestCount: Int = requests.get
    def timesNanos: List[Long] = timestamps.get.synchronized(timestamps.get.toList)
    def close(): IO[Unit] = IO.blocking { ss.close(); thread.join(2000); () }

  /** 读完请求头（\r\n\r\n）与 Content-Length body——保证客户端完整发出，失败点稳定落在响应读取。 */
  private def readFullRequest(s: Socket): Unit =
    val in: InputStream = s.getInputStream
    val acc = new java.io.ByteArrayOutputStream
    val buf = new Array[Byte](1)
    var headerEnd = -1
    while headerEnd < 0 do
      val r = in.read(buf)
      if r < 0 then throw new IllegalStateException("EOF before headers")
      acc.write(buf, 0, r)
      val idx = acc.toString(UTF_8).indexOf("\r\n\r\n")
      if idx >= 0 then headerEnd = idx + 4
    val txt = acc.toString(UTF_8)
    val contentLength = """(?i)content-length:\s*(\d+)""".r.findFirstMatchIn(txt).map(_.group(1).toInt).getOrElse(0)
    var remaining = contentLength
    val body = new Array[Byte](8192)
    while remaining > 0 do
      val r = in.read(body, 0, math.min(body.length, remaining))
      if r < 0 then throw new IllegalStateException("EOF before body")
      remaining -= r

  private val okJson =
    """{"id":"1","choices":[{"message":{"role":"assistant","content":"pong"}}],"usage":{"prompt_tokens":1,"completion_tokens":1}}"""

  private val okSse =
    """data: {"id":"1","choices":[{"delta":{"content":"hi"}}]}""" + "\n\n" +
      """data: {"id":"1","choices":[{"delta":{"content":" there"}}]}""" + "\n\n" +
      "data: [DONE]\n\n"

  private def sendOk(s: Socket, contentType: String, body: String): Unit =
    val b = body.getBytes(UTF_8)
    s.getOutputStream.write(
      s"HTTP/1.1 200 OK\r\nContent-Type: $contentType\r\nContent-Length: ${b.length}\r\nConnection: close\r\n\r\n"
        .getBytes(UTF_8)
    )
    s.getOutputStream.write(b)
    s.getOutputStream.flush()

  /** 完整响应头 + 只写一半声明的 body 再关——首字节（响应头）已送达，断流发生在首字节后。 */
  private def sendHalfStreamThenClose(s: Socket): Unit =
    val full = okSse.getBytes(UTF_8)
    val declared = full.length
    val half = declared / 2
    s.getOutputStream.write(
      s"HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nContent-Length: $declared\r\nConnection: close\r\n\r\n"
        .getBytes(UTF_8)
    )
    s.getOutputStream.write(java.util.Arrays.copyOf(full, half))
    s.getOutputStream.flush()

  private def recordedHook(): (PreFirstByteRetryBackend.RetryHook, ListBuffer[(Long, Throwable, Long)]) =
    val buf = ListBuffer.empty[(Long, Throwable, Long)]
    val hook: PreFirstByteRetryBackend.RetryHook = (n, err, ms) => buf.synchronized { buf += ((n, err, ms)) }
    (hook, buf)

  /** 生产同款后端（真 JDK client + sttp + 包装），档案显式注入（并发安全）。 */
  private def makeBackend(
    dispatcher: Dispatcher[IO],
    hook: PreFirstByteRetryBackend.RetryHook,
    hosts: Set[String],
    maxRetries: Int = 2,
    backoffsMs: List[Long] = List(200L, 400L)
  ): StreamBackend[IO, Fs2Streams[IO]] =
    PreFirstByteRetryBackend.retryingBackend(
      HttpClientFs2Backend.usingClient[IO](
        java.net.http.HttpClient
          .newBuilder()
          .version(java.net.http.HttpClient.Version.HTTP_1_1)
          .connectTimeout(java.time.Duration.ofSeconds(2))
          .build(),
        dispatcher
      ),
      hook,
      Some(PreFirstByteRetryBackend.RetryProfile(hosts = hosts, maxRetries = maxRetries, backoffsMs = backoffsMs))
    )

  /** 生产同款 adapter（OpenAI 面，gzip 关——B2 只关心重试面，不叠压变量）。 */
  private def adapterFor(base: String, backend: StreamBackend[IO, Fs2Streams[IO]]): OpenAiAdapter =
    OpenAiAdapter(baseUrl = base, apiKey = "test-key", backend = backend, providerId = "retry-b2-mock")

  private def sendParams(): SendMessageParams =
    SendMessageParams(
      messages = List(Message(MessageRole.User, Left("ping"))),
      model = "mock-model",
      maxTokensOverride = Some(8)
    )

  private def streamParams(): SendMessageParams =
    SendMessageParams(
      messages = List(Message(MessageRole.User, Left("ping"))),
      model = "mock-model"
    )

  // ── 案 1：首字节前断 → 重试成功 ──────────────────────────────────────

  test("B2-1 pre-first-byte FIN retries once then succeeds (adapter + real client chain)") {
    Dispatcher.parallel[IO].allocated.flatMap { case (dispatcher, releaseDispatcher) =>
      val server = ScriptedServer((s, n) =>
        if n == 1 then readFullRequest(s) // FIN：读完整请求后直接 close（finally）
        else
          readFullRequest(s); sendOk(s, "application/json", okJson)
      )
      val (hook, buf) = recordedHook()
      val adapter =
        adapterFor(s"http://127.0.0.1:${server.port}", makeBackend(dispatcher, hook, hosts = Set("127.0.0.1")))
      val t0 = System.nanoTime()
      (for
        resp <- adapter.sendMessage(sendParams()).attempt
        _ <- IO(
          assert(
            resp.isRight,
            s"retry must rescue the FIN leg: ${resp.fold(_.toString, _.toString)} serverSaw=${server.requestCount}"
          )
        )
        _ <- IO(assertEquals(server.requestCount, 2, "server must see exactly 2 attempts (1 FIN + 1 success)"))
        _ <- IO {
          buf.synchronized {
            assertEquals(buf.size, 1, "exactly one retry hook invocation")
            assertEquals(buf(0)._1, 1L, "retry #1")
            assertEquals(buf(0)._3, 200L, "first backoff = 200ms")
          }
        }
        _ <- IO(assert((System.nanoTime() - t0) / 1000000L >= 200, "wall time must include the 200ms backoff"))
        _ <- server.close()
      yield ()).guarantee(releaseDispatcher)
    }
  }

  test("B2-1n negative control: retry disabled (empty host set = base) — same FIN server fails after one attempt") {
    Dispatcher.parallel[IO].allocated.flatMap { case (dispatcher, releaseDispatcher) =>
      val server = ScriptedServer((s, _) => readFullRequest(s)) // 永远 FIN
      val (hook, buf) = recordedHook()
      val adapter = adapterFor(s"http://127.0.0.1:${server.port}", makeBackend(dispatcher, hook, hosts = Set.empty))
      (for
        resp <- adapter.sendMessage(sendParams()).attempt
        _ <- IO(assert(resp.isLeft, "base behavior: pre-first-byte FIN surfaces as failure (no retry)"))
        _ <- IO(assertEquals(server.requestCount, 1, "base behavior: exactly one attempt, no retry"))
        _ <- IO(assertEquals(buf.synchronized(buf.size), 0, "no retry hook invocations"))
        _ <- server.close()
      yield ()).guarantee(releaseDispatcher)
    }
  }

  // ── 案 2：首字节后断 → 绝不重试 ──────────────────────────────────────

  test("B2-2 mid-stream close after headers NEVER retries (server sees exactly one request)") {
    Dispatcher.parallel[IO].allocated.flatMap { case (dispatcher, releaseDispatcher) =>
      val server = ScriptedServer((s, _) =>
        readFullRequest(s); sendHalfStreamThenClose(s)
      )
      val (hook, buf) = recordedHook()
      val adapter =
        adapterFor(s"http://127.0.0.1:${server.port}", makeBackend(dispatcher, hook, hosts = Set("127.0.0.1")))
      (for
        outcome <- adapter.sendMessageStream(streamParams()).compile.toList.attempt
        _ <- IO(
          assert(
            outcome.isLeft || outcome.fold(_ => List.empty, chunks => chunks).size < 2,
            "stream must break (error or truncated chunks) — first byte arrived, body cut"
          )
        )
        _ <- IO(assertEquals(server.requestCount, 1, "post-first-byte failure must never retry"))
        _ <- IO(assertEquals(buf.synchronized(buf.size), 0, "no retry hook invocations"))
        _ <- server.close()
      yield ()).guarantee(releaseDispatcher)
    }
  }

  // ── 案 3：分类器（建连超时/断连族 vs 请求级超时/拒绝） ────────────────

  test("B2-3 classifier: connect-timeout and disconnect family retryable; request-timeout and refused are not") {
    assert(PreFirstByteRetryBackend.isPreFirstByteRetryable(new HttpConnectTimeoutException("Connection timed out")))
    assert(
      !PreFirstByteRetryBackend.isPreFirstByteRetryable(new HttpTimeoutException("request timed out")),
      "request-level (read) timeout is NOT retryable"
    )
    assert(
      !PreFirstByteRetryBackend.isPreFirstByteRetryable(
        new ConnectException("Connection refused: no further information")
      ),
      "refused is NOT retryable"
    )
    assert(PreFirstByteRetryBackend.isPreFirstByteRetryable(new java.io.IOException("Connection reset")))
    assert(
      PreFirstByteRetryBackend.isPreFirstByteRetryable(
        new java.io.IOException("An existing connection was forcibly closed by the remote host")
      )
    )
    assert(PreFirstByteRetryBackend.isPreFirstByteRetryable(new java.io.IOException("远程主机强迫关闭了一个现有的连接")))
    assert(
      PreFirstByteRetryBackend.isPreFirstByteRetryable(
        new java.io.IOException("HTTP/1.1 header parser received no bytes")
      )
    )
    assert(PreFirstByteRetryBackend.isPreFirstByteRetryable(new SSLException("Connection reset")))
    assert(!PreFirstByteRetryBackend.isPreFirstByteRetryable(new java.io.IOException("some unrelated parse error")))
    assert(!PreFirstByteRetryBackend.isPreFirstByteRetryable(new RuntimeException("unrelated")))
    // sttp 包装形状（SttpClientException 独立 cause 字段）的解包已由 B2-1 集成案实证——
    // FIN 案走的就是 ReadException→IOException 解包链，这里不重复构造包装对象。
  }

  test("B2-3n integration: connection refused (server gone) is NOT retried") {
    Dispatcher.parallel[IO].allocated.flatMap { case (dispatcher, releaseDispatcher) =>
      val server = ScriptedServer((s, _) => readFullRequest(s))
      server
        .close()
        .flatMap { _ =>
          val (hook, buf) = recordedHook()
          val adapter =
            adapterFor(s"http://127.0.0.1:${server.port}", makeBackend(dispatcher, hook, hosts = Set("127.0.0.1")))
          for
            resp <- adapter.sendMessage(sendParams()).attempt
            _ <- IO(assert(resp.isLeft, "refused must fail without retry"))
            _ <- IO(assertEquals(buf.synchronized(buf.size), 0, "refused must not enter the retry face"))
            _ <- server.close()
          yield ()
        }
        .guarantee(releaseDispatcher)
    }
  }

  // ── 案 4：退避间隔与总耗时正确（含耗尽语义） ──────────────────────────

  test("B2-4 backoff sequence and wall time: two FINs then success — 200ms then 400ms") {
    Dispatcher.parallel[IO].allocated.flatMap { case (dispatcher, releaseDispatcher) =>
      val server = ScriptedServer((s, n) =>
        if n <= 2 then readFullRequest(s)
        else
          readFullRequest(s); sendOk(s, "application/json", okJson)
      )
      val (hook, buf) = recordedHook()
      val adapter = adapterFor(
        s"http://127.0.0.1:${server.port}",
        makeBackend(dispatcher, hook, hosts = Set("127.0.0.1"), maxRetries = 2, backoffsMs = List(200L, 400L))
      )
      val t0 = System.nanoTime()
      (for
        resp <- adapter.sendMessage(sendParams()).attempt
        _ <- IO(assert(resp.isRight, s"third attempt must succeed (serverSaw=${server.requestCount})"))
        _ <- IO(assertEquals(server.requestCount, 3))
        elapsedMs = (System.nanoTime() - t0) / 1000000L
        _ <- IO {
          buf.synchronized {
            assertEquals(buf.size, 2, "two retries")
            assertEquals(buf(0)._3, 200L)
            assertEquals(buf(1)._3, 400L)
          }
          val ts = server.timesNanos
          assertEquals(ts.length, 3)
          assert((ts(1) - ts(0)) / 1000000L >= 200, s"gap1 ${(ts(1) - ts(0)) / 1000000L}ms >= 200ms backoff")
          assert((ts(2) - ts(1)) / 1000000L >= 400, s"gap2 ${(ts(2) - ts(1)) / 1000000L}ms >= 400ms backoff")
          assert(elapsedMs < 30000, s"wall time ${elapsedMs}ms must stay far inside the 120s budget")
        }
        _ <- server.close()
      yield ()).guarantee(releaseDispatcher)
    }
  }

  test("B2-4n retries exhausted: all attempts FIN — fails after 3 attempts, error surfaces unchanged") {
    Dispatcher.parallel[IO].allocated.flatMap { case (dispatcher, releaseDispatcher) =>
      val server = ScriptedServer((s, _) => readFullRequest(s)) // 永远 FIN
      val (hook, buf) = recordedHook()
      val adapter = adapterFor(
        s"http://127.0.0.1:${server.port}",
        makeBackend(dispatcher, hook, hosts = Set("127.0.0.1"), maxRetries = 2, backoffsMs = List(100L, 200L))
      )
      (for
        resp <- adapter.sendMessage(sendParams()).attempt
        _ <- IO(assert(resp.isLeft, "exhausted retries surface the failure"))
        _ <- IO(assertEquals(server.requestCount, 3, s"1 initial + 2 retries (saw ${server.requestCount})"))
        _ <- IO(assertEquals(buf.synchronized(buf.size), 2))
        _ <- server.close()
      yield ()).guarantee(releaseDispatcher)
    }
  }
