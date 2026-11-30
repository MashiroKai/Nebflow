package nebflow.llm.providers

import cats.effect.IO
import fs2.Stream
import io.circe.parser.decode
import io.circe.syntax.*
import munit.FunSuite
import nebflow.llm.SendMessageParams
import nebflow.shared.*
import sttp.capabilities.fs2.Fs2Streams
import sttp.client4.*

/**
 * `prompt_cache_key` 能力契约（cache-attribution 修复批，2026-11-28，作者派发令）。
 *
 * 判决：**按显式 provider 能力支持，缺省关**。理由（不是偏好，是可证的风险）：
 *   · OpenAI 兼容面是隐式前缀缓存；`prompt_cache_key` 只是「把同会话请求钉到同一
 *     后端副本」的**路由粘性提示**，不是命中必需项；
 *   · 兼容端点严格校验未知字段时会直接 400（`reasoning_effort` 的既有教训：协议
 *     兼容 ≠ 参数兼容）。因此不做「openai 面 ⇒ 支持」的推断；
 *   · 本机主力通道 `IricalGemini` 是**中转**：它是否转发/识别该键没有实测证据，
 *     所以**不猜开**——默认关、配置显式开、开了才发。
 *
 * 契约：
 *   C-OBS-12 缺省（`promptCacheKey` 未配置 / false）⇒ 请求 body **零字节变化**，
 *            不出现 `prompt_cache_key`；
 *   C-OBS-13 显式开启 ⇒ 带 `sessionId` 的请求附 `prompt_cache_key`（值 = 会话身份），
 *            无 `sessionId` 的辅助面不附；
 *   C-OBS-14 值不泄露密钥、不含正文；配置解码向后兼容（旧配置无此键 ⇒ None = 关）。
 *
 * 全部测试只经内存假后端（[[CaptureBackend]]）与直接 body 装配，**零生产请求**。
 */
class OpenAiPromptCacheKeySpec extends FunSuite:

  // ── 假后端：捕获 outbound body，不发网络 ─────────────────────────────

  /** 捕获 base：只记 outbound body，不发网络。 */
  private abstract class CaptureBase extends StreamBackend[IO, Fs2Streams[IO]]:
    @volatile var bodies: List[String] = Nil

    protected def record[T](request: GenericRequest[T, Fs2Streams[IO] & sttp.capabilities.Effect[IO]]): Unit =
      val raw = request.body match
        case b: sttp.client4.StringBody => b.s
        case other => other.toString
      bodies = bodies :+ raw

    def monad: sttp.monad.MonadError[IO] = new sttp.client4.impl.cats.CatsMonadError[IO](using IO.asyncForIO)
    def close(): IO[Unit] = IO.unit
  end CaptureBase

  /** 非流腿：payload 是完整 JSON 字符串。 */
  private class JsonCaptureBackend(payload: String) extends CaptureBase:

    def send[T](request: GenericRequest[T, Fs2Streams[IO] & sttp.capabilities.Effect[IO]]): IO[Response[T]] =
      IO.delay {
        record(request)
        Response(Right(payload).asInstanceOf[T], sttp.model.StatusCode.Ok, "", Nil)
      }

  /** 流腿：payload 是 SSE 字节流。 */
  private class SseCaptureBackend(payload: Stream[IO, Byte]) extends CaptureBase:

    def send[T](request: GenericRequest[T, Fs2Streams[IO] & sttp.capabilities.Effect[IO]]): IO[Response[T]] =
      IO.delay {
        record(request)
        Response(Right(payload).asInstanceOf[T], sttp.model.StatusCode.Ok, "", Nil)
      }

  private def sse(frames: String*): Stream[IO, Byte] =
    Stream.emits(frames.map(f => s"data: $f\n\n")).through(fs2.text.utf8.encode)

  private val openAiJson =
    """{"id":"c1","object":"chat.completion","choices":[{"index":0,"message":{"role":"assistant","content":"OK"},""" +
      """"finish_reason":"stop"}],"usage":{"prompt_tokens":5,"completion_tokens":2}}"""

  private def params(sid: Option[String] = Some("sess-cache-1")): SendMessageParams =
    SendMessageParams(
      messages = List(Message(MessageRole.User, Left("hello"))),
      model = "gemini-4-hydrogen",
      systemStable = Some("STABLE"),
      sessionId = sid
    )

  private def jsonBackend: JsonCaptureBackend = new JsonCaptureBackend(openAiJson)

  private def sseBackend(frames: String*): SseCaptureBackend = new SseCaptureBackend(sse(frames*))

  private def adapter(promptCacheKey: Boolean, backend: CaptureBase): OpenAiAdapter =
    new OpenAiAdapter(
      "https://synthetic.invalid/v1",
      "sk-test-key",
      backend,
      providerId = "IricalGemini",
      promptCacheKey = promptCacheKey
    )

  // ── C-OBS-12：缺省零行为变化 ─────────────────────────────────────────

  test("C-OBS-12 capability is off by default: no prompt_cache_key on the wire"):
    import cats.effect.unsafe.implicits.global
    val backend = jsonBackend
    adapter(promptCacheKey = false, backend).sendMessage(params()).attempt.unsafeRunSync()
    assertEquals(backend.bodies.length, 1, "exactly one outbound request")
    val body = backend.bodies.head
    assert(!body.contains("prompt_cache_key"), s"default-off must not add the field: $body")
    assert(body.contains("\"model\""), body)

  test("C-OBS-12 streaming leg is byte-identical when the capability is off"):
    import cats.effect.unsafe.implicits.global
    val backend = sseBackend("""{"choices":[{"index":0,"delta":{"content":"OK"},"finish_reason":"stop"}]}""", "[DONE]")
    adapter(promptCacheKey = false, backend)
      .sendMessageStream(params())
      .compile
      .drain
      .attempt
      .unsafeRunSync()
    assert(backend.bodies.nonEmpty, "streaming leg must reach the backend")
    assert(!backend.bodies.head.contains("prompt_cache_key"), backend.bodies.head)

  test("C-OBS-12 config layer defaults to off and decodes without the key"):
    // deriveDecoder 不认 case class 默认值 ⇒ 存量配置必须自带 models 数组（形状纪律）
    val legacy = """{"baseUrl":"https://x/v1","apiKey":"k","protocol":"openai","models":[]}"""
    val decoded = decode[ProviderConfig](legacy).toOption.get
    assertEquals(decoded.promptCacheKey, None)
    assertEquals(decoded.promptCacheKey.getOrElse(false), false, "absent ⇒ off")

  test("C-OBS-12 config layer accepts an explicit per-provider opt-in"):
    val explicit =
      """{"baseUrl":"https://x/v1","apiKey":"k","protocol":"openai","models":[],"promptCacheKey":true}"""
    assertEquals(decode[ProviderConfig](explicit).toOption.get.promptCacheKey, Some(true))

  // ── C-OBS-13：显式开启才发 ───────────────────────────────────────────

  test("C-OBS-13 explicit opt-in attaches prompt_cache_key = normalized session UUID"):
    import cats.effect.unsafe.implicits.global
    val backend = jsonBackend
    val expectedUuid = SessionIdWire.normalize(Some("sess-cache-1")).get
    adapter(promptCacheKey = true, backend).sendMessage(params(Some("sess-cache-1"))).attempt.unsafeRunSync()
    val body = backend.bodies.head
    assert(body.contains(s"\"prompt_cache_key\":\"$expectedUuid\""), body)

  test("C-OBS-13 auxiliary faces without a session never carry the key"):
    import cats.effect.unsafe.implicits.global
    val backend = jsonBackend
    adapter(promptCacheKey = true, backend).sendMessage(params(None)).attempt.unsafeRunSync()
    assert(!backend.bodies.head.contains("prompt_cache_key"), backend.bodies.head)

  test("C-OBS-13 streaming leg attaches the normalized UUID key when opted in"):
    import cats.effect.unsafe.implicits.global
    val backend = sseBackend("""{"choices":[{"index":0,"delta":{"content":"OK"},"finish_reason":"stop"}]}""", "[DONE]")
    val expectedUuid = SessionIdWire.normalize(Some("sess-cache-1")).get
    adapter(promptCacheKey = true, backend).sendMessageStream(params()).compile.drain.attempt.unsafeRunSync()
    assert(backend.bodies.head.contains(s"\"prompt_cache_key\":\"$expectedUuid\""), backend.bodies.head)

  // ── C-OBS-14：值不泄密 ──────────────────────────────────────────────

  test("C-OBS-14 the key value is the normalized session UUID, never the api key or message text"):
    val body = "{}".asJson // 纯装配面：不触网
    val p = params(Some("sess-cache-1"))
    val expectedUuid = SessionIdWire.normalize(Some("sess-cache-1")).get
    val withKey = adapter(promptCacheKey = true, jsonBackend).withCacheKey(body, p)
    assertEquals(withKey.hcursor.get[String]("prompt_cache_key").toOption, Some(expectedUuid))
    val serialized = withKey.noSpaces
    assert(!serialized.contains("sk-test-key"), serialized)
    assert(!serialized.contains("hello"), serialized)

  test("C-OBS-14 default-off body assembly is the identity function"):
    val body = """{"model":"m","messages":[]}""".asJson
    val off = adapter(promptCacheKey = false, jsonBackend).withCacheKey(body, params())
    assertEquals(off, body, "off must not touch the body at all")

end OpenAiPromptCacheKeySpec
