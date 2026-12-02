package nebflow.llm.providers

import cats.effect.IO
import com.sun.net.httpserver.{HttpExchange, HttpServer}

import java.io.ByteArrayInputStream
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets.UTF_8
import java.util.zip.GZIPInputStream
import munit.CatsEffectSuite
import nebflow.shared.{Defaults, Message, MessageRole}
import sttp.capabilities.fs2.Fs2Streams

import scala.collection.mutable

/**
 * LLM 请求体 gzip 白名单(llm-gzip-whitelist 批,2026-12-01)。
 *
 * 背景:机制(applyBody + Content-Encoding: gzip + 415/400-encoding 永久回退)已在
 * irical-stability 批落地;本批实测 zhipu(open.bigmodel.cn)后落地白名单结论:
 *   - anthropic 面(/api/anthropic/,现网槽位):gzip 8/8 发全 400
 *     `{"detail":"There was an error parsing the body"}`(FastAPI 网关无视
 *     Content-Encoding,把压缩字节直接当 JSON 解析);plain 对照 4/4 发 200 正常。
 *   - OpenAI 面(/api/paas/v4/):gzip 400 Jackson「Illegal character (CTRL-CHAR,
 *     code 31)」(code 31 = gzip 魔数字节)⇒ 同样不解压;对照腿 429 限流。
 *   ⇒ 判定「拒绝」:open.bigmodel.cn 不进默认白名单,只保留显式配置入口
 *     (requestBodyGzip);Anthropic 面不接线 gzip(探测拒绝,无意义)。
 *
 * 本 spec 四组:
 *   1. 白名单解析语义(大小写归一、整表覆盖、子域不自动命中、带端口条目不命中);
 *   2. 真实 socket mock 提供方:引擎内真实走 gzip、线上字节下降、解压还原 ——
 *      负控 compressRequest=false 时同一断言变红;
 *   3. zhipu 式 400「error parsing the body」必须触发永久回退(红法先红后绿);
 *   4. 白名单自动命中/关闭的系统属性开关(端口不影响匹配、URL host 大小写归一)。
 */
class LlmRequestGzipWhitelistSpec extends CatsEffectSuite:

  private val okJson =
    """{"id":"1","choices":[{"message":{"role":"assistant","content":"pong"}}],"usage":{"prompt_tokens":10,"completion_tokens":2}}"""

  private val GzipHostsProp = "nebflow.llm.requestGzipHosts"

  /** 同步版:仅用于纯数据断言(set → 断言 → 恢复,当場生效)。 */
  private def withRequestGzipHosts[A](v: String)(f: => A): A =
    val old = System.getProperty(GzipHostsProp)
    try
      System.setProperty(GzipHostsProp, v)
      f
    finally
      if old == null then System.clearProperty(GzipHostsProp)
      else System.setProperty(GzipHostsProp, old)

  /**
   * IO 版:属性包裹必须覆盖 **IO 执行期**(gzipActive 在请求装配时才读属性)。
   * 同步包裹只包住 IO 描述的构造期,执行时属性已被恢复——首跑(sbt-red.log)
   * 的 LOCALHOST 红与 auto-activation 第一腿被丢弃正是这个脚手架 bug。
   */
  private def withHostsProp[A](v: String)(f: IO[A]): IO[A] =
    IO {
      val old = System.getProperty(GzipHostsProp)
      System.setProperty(GzipHostsProp, v)
      old
    }.flatMap { old =>
      f.guarantee(IO {
        if old == null then System.clearProperty(GzipHostsProp)
        else System.setProperty(GzipHostsProp, old)
      })
    }

  // ── 组 1:白名单解析语义 ──────────────────────────────────────────────

  test("default whitelist: irical in, zhipu out (2026-12-01 probe verdict) — and -D override can add zhipu back") {
    assert(Defaults.LlmRequestGzipHosts.contains("sub.lrical.com"))
    assert(!Defaults.LlmRequestGzipHosts.contains("open.bigmodel.cn"))
    withRequestGzipHosts("open.bigmodel.cn, sub.lrical.com") {
      assert(Defaults.LlmRequestGzipHosts.contains("open.bigmodel.cn"))
    }
  }

  test("whitelist entries are normalized to lowercase; matching set stays lowercase") {
    withRequestGzipHosts("Sub.LRICAL.COM, Open.BigModel.CN") {
      val hosts = Defaults.LlmRequestGzipHosts
      assert(hosts.contains("sub.lrical.com"))
      assert(hosts.contains("open.bigmodel.cn"))
      assert(!hosts.exists(_.exists(_.isUpper)))
    }
  }

  test("matching is exact-host: subdomains do not match, entries carrying ports never match") {
    withRequestGzipHosts("lrical.com") {
      assert(!Defaults.LlmRequestGzipHosts.contains("sub.lrical.com"), "subdomain must not auto-match parent entry")
    }
    withRequestGzipHosts("example.com:8443") {
      assert(
        !Defaults.LlmRequestGzipHosts.contains("example.com"),
        "port-carrying entry is dead weight: hosts carry no port"
      )
      assert(Defaults.LlmRequestGzipHosts.contains("example.com:8443"))
    }
  }

  // ── mock 提供方(真实 socket,记录 Content-Encoding / 线上字节 / 解压体) ──

  private final class GzipRecordingProvider:
    private val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    private val scripted = mutable.Queue.empty[(Int, String)]
    @volatile var encodings: List[Option[String]] = Nil
    @volatile var wireBytes: List[Int] = Nil
    @volatile var seenPlainBodies: List[String] = Nil

    def port: Int = server.getAddress.getPort
    def requestCount: Int = wireBytes.size

    /** 依次弹出脚本化响应;弹尽后回默认 200 okJson。 */
    def script(status: Int, body: String): Unit = scripted.synchronized { scripted.enqueue((status, body)) }

    def start(): this.type =
      server.createContext(
        "/",
        (ex: HttpExchange) =>
          val raw = ex.getRequestBody.readAllBytes()
          val enc = Option(ex.getRequestHeaders.getFirst("Content-Encoding"))
          val plain =
            enc
              .filter(_.equalsIgnoreCase("gzip"))
              .map { _ =>
                val in = new GZIPInputStream(new ByteArrayInputStream(raw))
                new String(in.readAllBytes(), UTF_8)
              }
              .getOrElse(new String(raw, UTF_8))
          synchronized {
            encodings = encodings :+ enc
            wireBytes = wireBytes :+ raw.length
            seenPlainBodies = seenPlainBodies :+ plain
          }
          val (status, respBody) = scripted.synchronized(scripted.removeHeadOption()).getOrElse((200, okJson))
          val bytes = respBody.getBytes(UTF_8)
          ex.getResponseHeaders.add("Content-Type", "application/json")
          ex.sendResponseHeaders(status, bytes.length.toLong)
          ex.getResponseBody.write(bytes)
          ex.close()
      )
      server.start()
      this

    def stop(): Unit = server.stop(0)

  private def withProvider[A](f: (GzipRecordingProvider, String) => IO[A]): IO[A] =
    IO.delay {
      val p = new GzipRecordingProvider().start()
      (p, s"http://127.0.0.1:${p.port}")
    }.flatMap { case (p, base) =>
      f(p, base).guarantee(IO(p.stop()))
    }

  private def backendFor(): IO[sttp.client4.StreamBackend[IO, Fs2Streams[IO]]] =
    cats.effect.std.Dispatcher.parallel[IO].allocated.map { case (dispatcher, _) =>
      sttp.client4.httpclient.fs2.HttpClientFs2Backend
        .usingClient[IO](
          java.net.http.HttpClient.newBuilder().version(java.net.http.HttpClient.Version.HTTP_1_1).build(),
          dispatcher
        )
    }

  private def gzipParams(padding: String): nebflow.llm.SendMessageParams =
    nebflow.llm.SendMessageParams(
      messages = List(Message(MessageRole.User, Left(s"ping $padding"))),
      model = "mock-model",
      maxTokensOverride = Some(32)
    )

  // ── 组 2:引擎内真实 gzip + 线上字节下降 + 负控 ──────────────────────

  test(
    "engine sends a real gzip body over the wire (200KB shrinks), mock decompresses to the original JSON — and the negative control with compressRequest=false sees plain"
  ) {
    withProvider { (p, base) =>
      backendFor()
        .flatMap { backend =>
          val padding = "x" * 200_000
          val params = gzipParams(padding)
          val gzipAdapter = OpenAiAdapter(
            baseUrl = base,
            apiKey = "test-key",
            backend = backend,
            providerId = "gzip-probe-mock",
            compressRequest = Some(true)
          )
          val plainAdapter = OpenAiAdapter(
            baseUrl = base,
            apiKey = "test-key",
            backend = backend,
            providerId = "gzip-probe-mock",
            compressRequest = Some(false)
          )
          for
            r1 <- gzipAdapter.sendMessage(params).attempt
            r2 <- plainAdapter.sendMessage(params).attempt
          yield
            assert(r1.isRight, s"gzip leg failed: ${r1.fold(_.toString, _.toString)}")
            assert(r2.isRight, s"plain leg failed: ${r2.fold(_.toString, _.toString)}")
            assertEquals(r1.map(_.reply), Right("pong"))
            // 正例:线上真见 gzip 头,体可解压且还原出请求语义(padding 在场)
            assertEquals(p.encodings(0), Some("gzip"))
            assert(p.seenPlainBodies(0).contains("ping ") && p.seenPlainBodies(0).contains(padding))
            // 负控:同一断言在显式关闭时变红的事实 —— 第二腿线上无 gzip 头、体是明文
            assertEquals(p.encodings(1), None)
            assertEquals(p.wireBytes(1), p.seenPlainBodies(1).getBytes(UTF_8).length)
            // 字节下降(与负控腿同一 body 形状的明文线上字节对比)
            assert(
              p.wireBytes(0) < p.wireBytes(1),
              s"gzip wire ${p.wireBytes(0)}B must be smaller than plain wire ${p.wireBytes(1)}B"
            )
        }
        .flatTap { _ =>
          IO.println(
            s"[gzip-wire] plain=${p.wireBytes(1)}B gzip=${p.wireBytes(0)}B " +
              f"ratio=${p.wireBytes(1).toDouble / p.wireBytes(0)}%.1fx"
          )
        }
    }
  }

  test(
    "whitelist auto-activation: host listed sends gzip with no explicit config; empty list closes it; URL port does not break the match"
  ) {
    def leg(expectEnc: Option[String]): (GzipRecordingProvider, String) => IO[Unit] = (p, base) =>
      backendFor().flatMap { backend =>
        // baseUrl 自带端口(:randomPort),白名单条目只有 host ⇒ 端口不影响匹配
        val adapter =
          OpenAiAdapter(baseUrl = base, apiKey = "test-key", backend = backend, providerId = "gzip-probe-mock")
        adapter.sendMessage(gzipParams(s"auto-${expectEnc.getOrElse("off")}")).attempt.map { r =>
          assert(r.isRight, s"auto leg failed: ${r.fold(_.toString, _.toString)}")
          assertEquals(p.encodings, List(expectEnc))
        }
      }
    withHostsProp("127.0.0.1") {
      withProvider { (p, base) => leg(Some("gzip"))(p, base) }
    } *> withHostsProp("") {
      withProvider { (p, base) => leg(None)(p, base) }
    }
  }

  test("URL host case is normalized before whitelist matching (LOCALHOST resolves like localhost)") {
    withHostsProp("localhost") {
      withProvider { (p, _) =>
        backendFor().flatMap { backend =>
          val adapter = OpenAiAdapter(
            baseUrl = s"http://LOCALHOST:${p.port}",
            apiKey = "test-key",
            backend = backend,
            providerId = "gzip-probe-mock"
          )
          adapter.sendMessage(gzipParams("case")).attempt.map { r =>
            assert(r.isRight, s"case-normalization leg failed: ${r.fold(_.toString, _.toString)}")
            assertEquals(p.encodings, List(Some("gzip")))
          }
        }
      }
    }
  }

  // ── 组 3:端点拒绝的永久回退(红法:zhipu 式 400 文案) ────────────────

  test(
    "zhipu-style 400 'error parsing the body' with gzip on triggers permanent uncompressed fallback and the retry succeeds"
  ) {
    withProvider { (p, base) =>
      backendFor().flatMap { backend =>
        p.script(400, """{"detail":"There was an error parsing the body"}""")
        val adapter = OpenAiAdapter(
          baseUrl = base,
          apiKey = "test-key",
          backend = backend,
          providerId = "gzip-probe-mock",
          compressRequest = Some(true)
        )
        adapter.sendMessage(gzipParams("fallback")).attempt.map { r =>
          assert(r.isRight, s"fallback leg must succeed after uncompressed retry: ${r.fold(_.toString, _.toString)}")
          assertEquals(
            p.encodings,
            List(Some("gzip"), None),
            "first attempt must carry gzip, retry after parsing-body rejection must be plain"
          )
          assertEquals(p.requestCount, 2)
        }
      }
    }
  }

  test("415 still triggers permanent uncompressed fallback (existing behavior kept)") {
    withProvider { (p, base) =>
      backendFor().flatMap { backend =>
        p.script(415, """{"error":{"message":"Unsupported Media Type"}}""")
        val adapter = OpenAiAdapter(
          baseUrl = base,
          apiKey = "test-key",
          backend = backend,
          providerId = "gzip-probe-mock",
          compressRequest = Some(true)
        )
        adapter.sendMessage(gzipParams("fallback415")).attempt.map { r =>
          assert(r.isRight)
          assertEquals(p.encodings, List(Some("gzip"), None))
          assertEquals(p.requestCount, 2)
        }
      }
    }
  }

  test("plain 400 Format error with gzip on is NOT consumed as a gzip rejection (no retry, error surfaces)") {
    withProvider { (p, base) =>
      backendFor().flatMap { backend =>
        p.script(400, """{"error":{"message":"invalid model name","type":"invalid_request_error"}}""")
        val adapter = OpenAiAdapter(
          baseUrl = base,
          apiKey = "test-key",
          backend = backend,
          providerId = "gzip-probe-mock",
          compressRequest = Some(true)
        )
        adapter.sendMessage(gzipParams("format400")).attempt.map { r =>
          assert(r.isLeft, "a genuine Format 400 must surface as an error")
          assertEquals(p.requestCount, 1, "Format 400 must not trigger the gzip fallback retry")
        }
      }
    }
  }

end LlmRequestGzipWhitelistSpec
