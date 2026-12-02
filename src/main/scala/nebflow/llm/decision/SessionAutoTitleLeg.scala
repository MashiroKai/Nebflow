package nebflow.llm.decision

import cats.effect.IO
import io.circe.Json
import io.circe.syntax.*
import nebflow.core.SessionStore
import nebflow.llm.ProviderRegistry
import nebflow.llm.kernel.{KernelCallSites, LlmKernel}
import nebflow.shared.{Defaults, Message, MessageRole}

import scala.concurrent.duration.*

/**
 * Bot v2 P0: Temporary session auto-naming leg.
 *
 * Uses `CandidateSource.SmallLlmModel` (`small-llm` virtual slot) with a strict 4-second timeout.
 * If `small-llm` is unconfigured, times out, or fails, silently falls back to truncating the
 * first user message (<= 16 chars + `…`) without raising errors or blocking the UI.
 */
object SessionAutoTitleLeg:

  val DefaultTimeout: FiniteDuration = 4.seconds
  val MaxFallbackChars: Int = 16
  val MaxTitleChars: Int = 24

  val DefaultTempNames: Set[String] = Set("新对话", "New Session", "新临时会话", "")

  val Instruction: String =
    "你是对话标题生成助手。根据用户的第一条消息，生成一个简短的对话标题（不超过12个汉字或6个英文单词）。" +
      "只输出标题文本本身，不要加引号、句号或任何解释。"

  def fallbackTitle(firstUserText: String): String =
    val clean = firstUserText.trim.replaceAll("\\s+", " ")
    if clean.isEmpty then "新对话"
    else if clean.length <= MaxFallbackChars then clean
    else clean.take(MaxFallbackChars) + "…"

  def sanitizeTitle(raw: String, fallback: String): String =
    val firstLine = raw.linesIterator.map(_.trim).find(_.nonEmpty).getOrElse("")
    val stripped = firstLine
      .replaceAll("""^["'「《【]+|["'」》】]+$""", "")
      .replaceAll("\\s+", " ")
      .trim
    if stripped.isEmpty then fallback
    else if stripped.length <= MaxTitleChars then stripped
    else stripped.take(MaxTitleChars) + "…"

  def generateTitle(
    registry: ProviderRegistry,
    firstUserText: String,
    timeout: FiniteDuration = DefaultTimeout
  ): IO[String] =
    val fallback = fallbackTitle(firstUserText)
    if firstUserText.trim.isEmpty || registry == null then IO.pure(fallback)
    else
      val call = LlmKernel.KernelCall(
        site = KernelCallSites.SessionAutoTitle,
        systemPrefix = LlmKernel.SystemPrefix.Stable(Instruction),
        messages = List(Message(MessageRole.User, Left(firstUserText.trim.take(500)))),
        source = LlmKernel.CandidateSource.SmallLlmModel,
        sessionId = Some("session-auto-title"),
        agentId = Some("session-auto-title"),
        maxTokensOverride = Some(Defaults.ProbeMaxTokens),
        retrySameCandidateOnTransportError = false
      )
      LlmKernel
        .run(registry, call)
        .timeoutTo(timeout, IO.pure(None))
        .attempt
        .map {
          case Right(Some(reply)) => sanitizeTitle(reply.reply, fallback)
          case _ => fallback
        }

  def firstUserMessageText(messages: List[Message]): Option[String] =
    messages
      .find(m => m.role == MessageRole.User && m.source.isEmpty)
      .map(_.textContent.trim)
      .filter(_.nonEmpty)

  def autoTitleIfNeeded(
    sessionStore: SessionStore,
    registry: ProviderRegistry,
    wsSend: Json => IO[Unit],
    sessionId: String,
    messages: List[Message],
    timeout: FiniteDuration = DefaultTimeout
  ): IO[Option[String]] =
    sessionStore.getSessionMeta(sessionId).flatMap {
      case Some(meta) if meta.sessionKind.contains("temp") && DefaultTempNames.contains(meta.name.trim) =>
        firstUserMessageText(messages) match
          case None => IO.pure(None)
          case Some(userText) =>
            for
              title <- generateTitle(registry, userText, timeout)
              _ <- sessionStore.renameSession(sessionId, title)
              _ <- wsSend(
                Json.obj(
                  "type" -> "sessionRenamed".asJson,
                  "sessionId" -> sessionId.asJson,
                  "name" -> title.asJson
                )
              ).handleErrorWith(_ => IO.unit)
            yield Some(title)
      case _ => IO.pure(None)
    }

end SessionAutoTitleLeg
