package nebflow.llm.providers

import cats.effect.IO
import cats.effect.std.Dispatcher
import com.sun.net.httpserver.{HttpExchange, HttpServer}

import java.io.ByteArrayInputStream
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets.UTF_8
import java.util.zip.GZIPInputStream
import munit.CatsEffectSuite
import nebflow.llm.SendMessageParams
import nebflow.shared.{Message, MessageRole}
import io.circe.parser.decode
import nebflow.shared.ProviderConfig
import sttp.capabilities.fs2.Fs2Streams
import sttp.client4.httpclient.fs2.HttpClientFs2Backend
import sttp.client4.StreamBackend

/**
 * 引擎 gzip 实装链路实测（irical-gzip-retry 批 2026-12-02，任务书 B1 的在仓夹具腿）。
 *
 * 报告《Irical并发矩阵gzip验证__20261201_211052》§八.3：「未验证引擎内 requestBodyGzip
 * 实装链路」。本 spec 补两环：
 *   1. **配置面**：A1 写入的 `requestBodyGzip` 叶子键（true/false/缺席）经 ProviderConfig
 *      circe 解码进入引擎配置（提供方配置解码如实接受三态——A1 写 true 的前置条件）;
 *   2. **线上字节**：OpenAiAdapter（compressRequest=Some(true)，即 A1 显式配置面）+
 *      真 JDK HttpClient + sttp 后端，两档 padding（200KB／750KB，§五直连轮同形状）的
 *      实发线上字节落回数百字节量级（§五预期 200,116B→331B、750,116B→863B；Java Deflater
 *      默认压缩级与 Python level-9 允许 ±字节差，量级判据而非逐字节相等），Content-Encoding:
 *      gzip 在位；负控 compressRequest=Some(false) 同一断言变红（线上字节回 200KB 级）。
 *
 * 真·中转腿（成功率／send 耗时与直连轮一致性）属 B3 隔离实例验证，不在本 spec
 * （凭据不进仓）。
 */
class OpenAiAdapterWireBytesSpec extends CatsEffectSuite:

  private val okJson =
    """{"id":"1","choices":[{"message":{"role":"assistant","content":"pong"}}],"usage":{"prompt_tokens":10,"completion_tokens":2}}"""

  // ── 组 1：A1 配置面（ProviderConfig 解码三态） ──────────────────────

  test("B1-config: requestBodyGzip leaf key decodes into ProviderConfig (true/false/absent)") {
    val withTrue = decode[ProviderConfig](
      """{"baseUrl":"https://sub.lrical.com/v1","apiKey":"k","protocol":"openai","requestBodyGzip":true,"models":[]}"""
    )
    val withFalse = decode[ProviderConfig](
      """{"baseUrl":"https://sub.lrical.com/v1","apiKey":"k","protocol":"openai","requestBodyGzip":false,"models":[]}"""
    )
    val absent = decode[ProviderConfig](
      """{"baseUrl":"https://sub.lrical.com/v1","apiKey":"k","protocol":"openai","models":[]}"""
    )
    assertEquals(withTrue.map(_.requestBodyGzip), Right(Some(true)))
    assertEquals(withFalse.map(_.requestBodyGzip), Right(Some(false)))
    assertEquals(absent.map(_.requestBodyGzip), Right(None))
  }

  // ── mock 提供方（真 socket，记录线上字节与 Content-Encoding） ──

  private final class WireRecordingProvider:
    private val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    @volatile var encodings: List[Option[String]] = Nil
    @volatile var wireBytes: List[Int] = Nil
    @volatile var sendNanos: List[Long] = Nil // 请求处理起点（近似 t_send 上界）

    def port: Int = server.getAddress.getPort
    def lastWireBytes: Int = synchronized(wireBytes.lastOption.getOrElse(-1))
    def lastEncoding: Option[String] = synchronized(encodings.lastOption.flatten)

    def start(): this.type =
      server.createContext(
        "/",
        (ex: HttpExchange) =>
          sendNanos = sendNanos :+ System.nanoTime()
          val raw = ex.getRequestBody.readAllBytes()
          val enc = Option(ex.getRequestHeaders.getFirst("Content-Encoding"))
          synchronized {
            encodings = encodings :+ enc
            wireBytes = wireBytes :+ raw.length
          }
          val bytes = okJson.getBytes(UTF_8)
          ex.getResponseHeaders.add("Content-Type", "application/json")
          ex.sendResponseHeaders(200, bytes.length.toLong)
          ex.getResponseBody.write(bytes)
          ex.close()
      )
      server.start()
      this

    def stop(): Unit = server.stop(0)

  private def withProvider[A](f: (WireRecordingProvider, String) => IO[A]): IO[A] =
    IO.delay {
      val p = new WireRecordingProvider().start()
      (p, s"http://127.0.0.1:${p.port}")
    }.flatMap { case (p, base) =>
      f(p, base).guarantee(IO(p.stop()))
    }

  private def backendFor(): IO[StreamBackend[IO, Fs2Streams[IO]]] =
    Dispatcher.parallel[IO].allocated.map { case (dispatcher, _) =>
      HttpClientFs2Backend.usingClient[IO](
        java.net.http.HttpClient.newBuilder().version(java.net.http.HttpClient.Version.HTTP_1_1).build(),
        dispatcher
      )
    }

  private def params(padding: String): SendMessageParams =
    SendMessageParams(
      messages = List(Message(MessageRole.User, Left(s"ping $padding"))),
      model = "mock-model",
      maxTokensOverride = Some(32)
    )

  // ── 组 2：引擎链两档线上字节（A1 显式 true 面） ──────────────────────

  test("B1-wire: engine chain sends 200KB pad as hundreds of wire bytes (gzip), explicit requestBodyGzip=true face") {
    withProvider { (p, base) =>
      backendFor().flatMap { backend =>
        val adapter = OpenAiAdapter(
          baseUrl = base,
          apiKey = "test-key",
          backend = backend,
          providerId = "wire-bytes-mock",
          compressRequest = Some(true)
        )
        val t0 = System.nanoTime()
        for
          r <- adapter.sendMessage(params("x" * 200_000)).attempt
          elapsedMs = (System.nanoTime() - t0) / 1000000L
        yield
          assert(r.isRight, s"gzip leg failed: ${r.fold(_.toString, _.toString)}")
          assertEquals(p.lastEncoding, Some("gzip"), "Content-Encoding: gzip must be on the wire")
          val wire = p.lastWireBytes
          assert(
            wire > 0 && wire <= 1500,
            s"200KB pad must compress to hundreds of bytes, got $wire B (§五 direct-connect round: 331 B)"
          )
          println(s"[wire-bytes] 200KB pad -> $wire B (t_round=${elapsedMs}ms, §五 expected 331 B)")
          ()
      }
    }
  }

  test("B1-wire: 750KB pad compresses the same way (§五 expected 863 B)") {
    withProvider { (p, base) =>
      backendFor().flatMap { backend =>
        val adapter = OpenAiAdapter(
          baseUrl = base,
          apiKey = "test-key",
          backend = backend,
          providerId = "wire-bytes-mock",
          compressRequest = Some(true)
        )
        for r <- adapter.sendMessage(params("x" * 750_000)).attempt yield
          assert(r.isRight, s"gzip 750KB leg failed: ${r.fold(_.toString, _.toString)}")
          assertEquals(p.lastEncoding, Some("gzip"))
          val wire = p.lastWireBytes
          assert(
            wire > 0 && wire <= 2500,
            s"750KB pad must compress to ~KB, got $wire B (§五 direct-connect round: 863 B)"
          )
          println(s"[wire-bytes] 750KB pad -> $wire B (§五 expected 863 B)")
          ()
      }
    }
  }

  test(
    "B1-wire-negative: compressRequest=false (base face) sees the SAME wire-size assertion turn red — plain 200KB on the wire, no Content-Encoding"
  ) {
    withProvider { (p, base) =>
      backendFor().flatMap { backend =>
        val adapter = OpenAiAdapter(
          baseUrl = base,
          apiKey = "test-key",
          backend = backend,
          providerId = "wire-bytes-mock",
          compressRequest = Some(false)
        )
        for r <- adapter.sendMessage(params("x" * 200_000)).attempt yield
          assert(r.isRight, s"plain leg failed: ${r.fold(_.toString, _.toString)}")
          assertEquals(p.lastEncoding, None, "negative control: no Content-Encoding")
          val wire = p.lastWireBytes
          assert(
            wire > 190_000,
            s"negative control: same compression assertion is RED here — plain body stayed large ($wire B)"
          )
      }
    }
  }
