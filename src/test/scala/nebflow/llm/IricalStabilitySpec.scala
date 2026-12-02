package nebflow.llm

import cats.effect.IO
import munit.CatsEffectSuite
import nebflow.core.delegate.ProviderFault
import nebflow.llm.providers.OpenAiAdapter
import nebflow.shared.{
  Defaults,
  ErrorPermanence,
  FailoverReason,
  HealthState,
  LlmProtocol,
  Message,
  MessageRole,
  ProviderConfig
}
import sttp.capabilities.fs2.Fs2Streams
import sttp.client4.{Backend, GenericRequest, Response, StringBody}
import sttp.client4.testing.BackendStub
import sttp.model.{Header, StatusCode}

import java.io.{ByteArrayInputStream, ByteArrayOutputStream}
import java.util.zip.GZIPInputStream

/**
 * IricalGemini / sub.lrical.com 稳定性加固（irical-stability 第二阶段）：
 *   1. Defaults 可配默认值：瞬时重试 4 次 / 500ms 起步 / 连续 3 次才 DOWN / EmptyStream 重试 1 次 / gzip hosts / host 并发上限
 *   2. ConnectionReset 沿 getCause 链识别（ReadException 包装下不再落入 Unknown）
 *   3. HealthMonitor 连续 N 次失败才 markDown，单次/两次失败后成功清零不标 DOWN
 *   4. ProviderFault 不再把内部卡片文案「因模型不可用未完成」误冻为 ModelUnavailable(ConfigInvalid)，401/404 保持原样
 *   5. OpenAiAdapter 请求体 gzip 压缩 + 不被接受时自动回退无压缩且结果一致
 */
class IricalStabilitySpec extends CatsEffectSuite:

  test("Defaults expose configurable stability knobs with expected defaults") {
    assertEquals(Defaults.LlmTransientMaxRetries, 4)
    assertEquals(Defaults.LlmTransientInitialBackoffMs, 500L)
    assertEquals(Defaults.LlmTransientMaxBackoffMs, 4000L)
    assertEquals(Defaults.LlmDownConsecutiveThreshold, 3)
    assertEquals(Defaults.LlmEmptyStreamRetries, 1)
    assert(Defaults.LlmRequestGzipHosts.contains("sub.lrical.com"))
    assertEquals(Defaults.LlmDefaultHostMaxConcurrency.get("sub.lrical.com"), Some(2))
  }

  test("ConnectionReset wrapped inside ReadException is classified via cause chain, not Unknown") {
    val root = new java.io.IOException("Connection reset by peer")
    val mid = new java.io.IOException("HTTP/1.1 header parser received no bytes", root)
    val outer = new sttp.client4.SttpClientException.ReadException(
      sttp.client4.basicRequest.post(sttp.model.Uri.unsafeParse("https://sub.lrical.com/chat/completions")),
      mid
    )
    val c = Fallback.classifyError(outer)
    assertEquals(c.reason, FailoverReason.ConnectionReset)
    assertEquals(c.permanence, ErrorPermanence.Transient)
  }

  test("EmptyStream allows retry (Transient, evict=false on first attempt or configurable retries)") {
    val err = new RuntimeException("Stream completed with no content")
    val c = Fallback.classifyError(err)
    assertEquals(c.reason, FailoverReason.EmptyStream)
    assertEquals(c.permanence, ErrorPermanence.Transient)
  }

  test("HealthMonitor requires consecutive N failures before marking DOWN, and resets on success") {
    val monitor = ProviderHealthMonitor(null, None)
    val threshold = 3
    for
      _ <- monitor.recordConsecutiveFailure("IricalGemini", "gemini-4-hydrogen", "reset-1", threshold)
      s1 <- monitor.getHealth("IricalGemini", "gemini-4-hydrogen")
      _ <- monitor.recordConsecutiveFailure("IricalGemini", "gemini-4-hydrogen", "reset-2", threshold)
      s2 <- monitor.getHealth("IricalGemini", "gemini-4-hydrogen")
      _ <- monitor.markUp("IricalGemini", "gemini-4-hydrogen")
      _ <- monitor.recordConsecutiveFailure("IricalGemini", "gemini-4-hydrogen", "reset-3", threshold)
      s3 <- monitor.getHealth("IricalGemini", "gemini-4-hydrogen")
      _ <- monitor.recordConsecutiveFailure("IricalGemini", "gemini-4-hydrogen", "reset-4", threshold)
      _ <- monitor.recordConsecutiveFailure("IricalGemini", "gemini-4-hydrogen", "reset-5", threshold)
      s5 <- monitor.getHealth("IricalGemini", "gemini-4-hydrogen")
    yield
      assertEquals(s1, HealthState.Up)
      assertEquals(s2, HealthState.Up)
      assertEquals(s3, HealthState.Up)
      assert(s5.isInstanceOf[HealthState.Down], s"expected Down after 3 consecutive failures, got $s5")
  }

  test(
    "ProviderFault does not misclassify internal card text as ModelUnavailable, while 404/401 keep original behavior"
  ) {
    val cardText = "因模型不可用未完成，原始错误已转入卡片，不进入上级上下文 [session=delegate-nebflow-123]"
    assert(!ProviderFault.isConfigInvalid(cardText), "internal card text must not trigger ConfigInvalid")

    val err404 = """404 Model "x" is not available for this group"""
    assertEquals(ProviderFault.familyOf(err404), Some(ProviderFault.Family.ModelUnavailable))
    assert(ProviderFault.isConfigInvalid(err404))

    val err401 = "HTTP 401 unauthorized: invalid api key"
    assertEquals(ProviderFault.familyOf(err401), Some(ProviderFault.Family.AuthSubscription))
  }

  test("all-candidates wait notice is also not misclassified as ModelUnavailable") {
    assert(!ProviderFault.isConfigInvalid("所有模型不可用，等待恢复中..."))
    // 兜底语义：正文不再命中任何族 ⇒ 非 ConfigInvalid、非可静默（宁可照常通知）
    assertEquals(ProviderFault.familyOf("所有模型不可用，等待恢复中..."), None)
  }

  test("ProviderConcurrency.capOf: host default (sub.lrical.com -> 2), explicit config wins, other hosts unlimited") {
    val irical = ProviderConfig(baseUrl = "https://sub.lrical.com/", apiKey = "k", protocol = LlmProtocol.OpenAI)
    assertEquals(ProviderConcurrency.capOf(irical), Some(2))
    assertEquals(ProviderConcurrency.capOf(irical.copy(maxConcurrentActors = Some(4))), Some(4))
    assertEquals(ProviderConcurrency.capOf(irical.copy(baseUrl = "https://open.bigmodel.cn/api")), None)
    assertEquals(ProviderConcurrency.capOf(irical.copy(baseUrl = "not-a-url")), None)
  }

  test("OpenAiAdapter compresses request body when enabled and falls back to uncompressed on 415/400") {
    final class RecordingBackend(val okJson: String) extends sttp.client4.StreamBackend[IO, Fs2Streams[IO]]:
      @volatile var seenEncodings: List[Option[String]] = Nil
      @volatile var seenBodies: List[String] = Nil

      def send[T](
        request: sttp.client4.GenericRequest[T, Fs2Streams[IO] & sttp.capabilities.Effect[IO]]
      ): IO[sttp.client4.Response[T]] =
        IO.delay {
          val enc = request.headers.find(_.name.equalsIgnoreCase("Content-Encoding")).map(_.value)
          seenEncodings = seenEncodings :+ enc
          if enc.contains("gzip") then
            sttp.client4
              .Response(
                Left("""{"error":{"message":"gzip Content-Encoding not supported"}}""").asInstanceOf[T],
                StatusCode.UnsupportedMediaType,
                "",
                Nil
              )
          else
            request.body match
              case b: sttp.client4.StringBody => seenBodies = seenBodies :+ b.s
              case _ => ()
            sttp.client4.Response(Right(okJson).asInstanceOf[T], StatusCode.Ok, "", Nil)
        }

      def monad: sttp.monad.MonadError[IO] =
        new sttp.client4.impl.cats.CatsMonadError[IO](using IO.asyncForIO)
      def close(): IO[Unit] = IO.unit
    end RecordingBackend

    val stub = new RecordingBackend(
      """{"id":"1","choices":[{"message":{"role":"assistant","content":"pong"}}],"usage":{"prompt_tokens":10,"completion_tokens":2}}"""
    )
    val adapter = OpenAiAdapter(
      baseUrl = "https://sub.lrical.com/",
      apiKey = "test-key",
      backend = stub,
      providerId = "IricalGemini",
      compressRequest = Some(true)
    )
    val params = SendMessageParams(
      model = "gemini-4-hydrogen",
      messages = List(Message(MessageRole.User, Left("hello"))),
      maxTokensOverride = Some(32)
    )
    for
      r1 <- adapter.sendMessage(params).attempt
      _ <- IO.println(
        s"[gzip-test] r1=${r1.map(_.reply)} enc=${stub.seenEncodings} bodies=${stub.seenBodies.size}"
      )
      r2 <- adapter.sendMessage(params).attempt
      _ <- IO.println(s"[gzip-test] r2=${r2.map(_.reply)} enc=${stub.seenEncodings}")
    yield
      assert(r1.isRight, s"r1 failed: ${r1.fold(_.toString, _.toString)}; enc=${stub.seenEncodings}")
      assert(r2.isRight, s"r2 failed: ${r2.fold(_.toString, _.toString)}; enc=${stub.seenEncodings}")
      // 第一次尝试 gzip 被 415 拒绝后自动回退无压缩，第二次直接无压缩不再试探
      assertEquals(clue(stub.seenEncodings), List(Some("gzip"), None, None))
      assertEquals(clue(stub.seenBodies.size), 2)
      assertEquals(r1.map(_.reply), Right("pong"))
      assertEquals(r2.map(_.reply), Right("pong"))
  }
end IricalStabilitySpec
