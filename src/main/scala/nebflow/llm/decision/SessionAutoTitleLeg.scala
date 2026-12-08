package nebflow.llm.decision

import cats.effect.IO
import io.circe.Json
import io.circe.syntax.*
import nebflow.core.SessionStore
import nebflow.llm.ProviderRegistry
import nebflow.llm.kernel.{KernelCallSites, LlmKernel}
import nebflow.shared.{Defaults, Message, MessageRole}

import java.util.concurrent.ConcurrentHashMap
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

  val DefaultTempNames: Set[String] = Set("新对话", "New Session", "New Chat", "新临时会话", "临时会话", "")

  private val SystemReminderRegex = """(?s)<system-reminder>.*?</system-reminder>""".r
  private val inFlightSessions = ConcurrentHashMap.newKeySet[String]()

  val Instruction: String =
    "你是对话标题生成助手。根据用户的第一条消息，生成一个简短的对话标题（不超过12个汉字或6个英文单词）。" +
      "只输出标题文本本身，不要加引号、句号或任何解释。"

  def stripSystemReminders(raw: String): String =
    SystemReminderRegex.replaceAllIn(raw, " ").trim.replaceAll("\\s+", " ")

  def fallbackTitle(firstUserText: String): String =
    val clean = stripSystemReminders(firstUserText)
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
    val cleanText = stripSystemReminders(firstUserText)
    val fallback = fallbackTitle(cleanText)
    if cleanText.isEmpty || registry == null then IO.pure(fallback)
    else
      val call = LlmKernel.KernelCall(
        site = KernelCallSites.SessionAutoTitle,
        systemPrefix = LlmKernel.SystemPrefix.Stable(Instruction),
        messages = List(Message(MessageRole.User, Left(cleanText.take(500)))),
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
      .iterator
      .filter(m => m.role == MessageRole.User && m.source.isEmpty)
      .map(m => stripSystemReminders(m.textContent))
      .find(_.nonEmpty)

  private def autoTitleWithText(
    sessionStore: SessionStore,
    registry: ProviderRegistry,
    wsSend: Json => IO[Unit],
    sessionId: String,
    rawUserText: String,
    timeout: FiniteDuration
  ): IO[Option[String]] =
    autoTitleWithGenerator(sessionStore, registry, wsSend, sessionId, rawUserText, timeout)(generateTitle)

  private[decision] def autoTitleWithGenerator(
    sessionStore: SessionStore,
    registry: ProviderRegistry,
    wsSend: Json => IO[Unit],
    sessionId: String,
    rawUserText: String,
    timeout: FiniteDuration
  )(
    generator: (ProviderRegistry, String, FiniteDuration) => IO[String]
  ): IO[Option[String]] =
    val cleanText = stripSystemReminders(rawUserText)
    if cleanText.isEmpty then IO.pure(None)
    else
      IO(inFlightSessions.add(sessionId)).flatMap {
        case false => IO.pure(None)
        case true =>
          val fallback = fallbackTitle(cleanText)
          val run = sessionStore.getSessionMeta(sessionId).flatMap {
            case Some(meta) if meta.sessionKind.contains("temp") && DefaultTempNames.contains(meta.name.trim) =>
              val immediateStep =
                if fallback.nonEmpty && fallback != meta.name.trim then
                  sessionStore.renameSession(sessionId, fallback) *>
                    wsSend(
                      Json.obj(
                        "type" -> "sessionRenamed".asJson,
                        "sessionId" -> sessionId.asJson,
                        "name" -> fallback.asJson
                      )
                    ).handleErrorWith(_ => IO.unit)
                else IO.unit

              immediateStep *> generator(registry, cleanText, timeout).flatMap { title =>
                if title == fallback && fallback != meta.name.trim then
                  IO.pure(Some(fallback))
                else
                  // Re-check meta after async LLM call so a manual rename or concurrent update is never overwritten.
                  sessionStore.getSessionMeta(sessionId).flatMap {
                    case Some(latest)
                        if latest.sessionKind.contains("temp") &&
                          (DefaultTempNames.contains(latest.name.trim) || latest.name.trim == fallback) =>
                      sessionStore.renameSession(sessionId, title) *>
                        wsSend(
                          Json.obj(
                            "type" -> "sessionRenamed".asJson,
                            "sessionId" -> sessionId.asJson,
                            "name" -> title.asJson
                          )
                        ).handleErrorWith(_ => IO.unit) *>
                        IO.pure(Some(title))
                    case _ => IO.pure(None)
                  }
              }
            case _ => IO.pure(None)
          }
          run.guarantee(IO(inFlightSessions.remove(sessionId)).void)
      }

  def autoTitleFromUserText(
    sessionStore: SessionStore,
    registry: ProviderRegistry,
    wsSend: Json => IO[Unit],
    sessionId: String,
    userText: String,
    timeout: FiniteDuration = DefaultTimeout
  ): IO[Option[String]] =
    autoTitleWithText(sessionStore, registry, wsSend, sessionId, userText, timeout)

  def autoTitleIfNeeded(
    sessionStore: SessionStore,
    registry: ProviderRegistry,
    wsSend: Json => IO[Unit],
    sessionId: String,
    messages: List[Message],
    timeout: FiniteDuration = DefaultTimeout
  ): IO[Option[String]] =
    firstUserMessageText(messages) match
      case None => IO.pure(None)
      case Some(userText) =>
        autoTitleWithText(sessionStore, registry, wsSend, sessionId, userText, timeout)

end SessionAutoTitleLeg
