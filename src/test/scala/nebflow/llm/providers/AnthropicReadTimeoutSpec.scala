package nebflow.llm.providers

import cats.effect.IO
import munit.CatsEffectSuite
import nebflow.llm.SendMessageParams
import nebflow.shared.{Defaults, Message, MessageRole}
import sttp.capabilities.fs2.Fs2Streams
import sttp.client4.{GenericRequest, Response, StreamBackend}
import sttp.model.StatusCode

import java.util.concurrent.ConcurrentLinkedQueue

import scala.concurrent.duration.*

/**
 * 阶段 4 裁定收口：Anthropic 非流式 readTimeout 漂移修复验证。
 *
 * 背景：改前 `AnthropicAdapter.sendMessage` 未调用 `.readTimeout(...)`，隐式落入
 * sttp client4 默认 60s（而流式 `sendMessageStream` 与 OpenAiAdapter 非流式均显式
 * 使用 `Defaults.LlmReadTimeoutSec.seconds` = 600s）。
 *
 * 复现行为（改前）：`sendMessage` 构造出的 `request.options.readTimeout` 为 `60.seconds`，
 * 与 `sendMessageStream` 的 `600.seconds` 不一致。
 * 修复后：两者均显式设为 `Defaults.LlmReadTimeoutSec.seconds`。
 */
class AnthropicReadTimeoutSpec extends CatsEffectSuite:

  private final class CapturingBackend extends StreamBackend[IO, Fs2Streams[IO]]:
    val readTimeouts = new ConcurrentLinkedQueue[Duration]()

    override def send[T](request: GenericRequest[T, Fs2Streams[IO] & sttp.capabilities.Effect[IO]]): IO[Response[T]] =
      IO.delay {
        readTimeouts.add(request.options.readTimeout)
        val okJson =
          """{"id":"msg_1","type":"message","role":"assistant","content":[{"type":"text","text":"ok"}],"model":"claude-3-5-sonnet","stop_reason":"end_turn","usage":{"input_tokens":1,"output_tokens":1}}"""
        if request.body.toString.contains("\"stream\":true") then
          val sse = "event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n"
          Response(
            Right(fs2.Stream.emits(sse.getBytes("UTF-8")).covary[IO].asInstanceOf[Any]).asInstanceOf[T],
            StatusCode.Ok,
            "ok",
            Nil
          )
        else Response(Right(okJson).asInstanceOf[T], StatusCode.Ok, "ok", Nil)
      }

    override def monad: sttp.monad.MonadError[IO] =
      new sttp.client4.impl.cats.CatsMonadError[IO](using IO.asyncForIO)

    override def close(): IO[Unit] = IO.unit

  private val sampleParams = SendMessageParams(
    model = "claude-3-5-sonnet-20241022",
    messages = List(Message(role = MessageRole.User, content = Left("hi")))
  )

  test("non-streaming sendMessage uses Defaults.LlmReadTimeoutSec instead of sttp 60s default") {
    val be = new CapturingBackend
    val adapter = new AnthropicAdapter("https://api.example.com", "k", be)
    adapter.sendMessage(sampleParams).map { _ =>
      val captured = be.readTimeouts.poll()
      assertEquals(captured, Defaults.LlmReadTimeoutSec.seconds)
    }
  }

  test("streaming sendMessageStream also uses Defaults.LlmReadTimeoutSec") {
    val be = new CapturingBackend
    val adapter = new AnthropicAdapter("https://api.example.com", "k", be)
    adapter.sendMessageStream(sampleParams).compile.drain.map { _ =>
      val captured = be.readTimeouts.poll()
      assertEquals(captured, Defaults.LlmReadTimeoutSec.seconds)
    }
  }

end AnthropicReadTimeoutSpec
