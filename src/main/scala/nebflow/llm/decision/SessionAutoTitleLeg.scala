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
 * first user message within `MaxFallbackDisplayWidth` without raising errors or blocking the UI.
 */
object SessionAutoTitleLeg:

  val DefaultTimeout: FiniteDuration = 4.seconds
  /**
   * Max single-line display width in `.bot-conv-name` (full-width/CJK = 2, half-width/ASCII = 1).
   * Measured from desktop default sidebar (`236px` outer -> `136px` `.bot-conv-main` -> `81-100px`
   * after timestamp + gap at `13px` `--ds-fs-body`): 14 units = 7 CJK chars or 14 ASCII chars (~91px).
   */
  val MaxTitleDisplayWidth: Int = 14
  val MaxFallbackDisplayWidth: Int = 14

  val DefaultTempNames: Set[String] = Set("新对话", "New Session", "New Chat", "新临时会话", "临时会话", "")

  private val SystemReminderRegex = """(?s)<system-reminder>.*?</system-reminder>""".r
  private val inFlightSessions = ConcurrentHashMap.newKeySet[String]()

  val Instruction: String =
    "你是对话标题生成助手。根据用户的第一条消息，提炼一个极简标题，确保在侧栏单行完整显示不截断：" +
      "中文不超过7个汉字，英文不超过14个字符（中英混排按中文2、英文1合计不超过14）。" +
      "只输出标题本身，禁止加引号、句末标点，禁止使用「关于」「排查」「讨论」「请问」等冗余前缀或任何解释。"

  def stripSystemReminders(raw: String): String =
    SystemReminderRegex.replaceAllIn(raw, " ").trim.replaceAll("\\s+", " ")

  def codePointDisplayWidth(cp: Int): Int =
    val charType = Character.getType(cp)
    if cp == 0x200d || cp == 0x200b || cp == 0x200c || cp == 0xfeff ||
      (cp >= 0xfe00 && cp <= 0xfe0f) || (cp >= 0xe0100 && cp <= 0xe01ef) ||
      charType == Character.NON_SPACING_MARK.toInt ||
      charType == Character.ENCLOSING_MARK.toInt ||
      charType == Character.COMBINING_SPACING_MARK.toInt
    then 0
    else if (cp >= 0x1100 && cp <= 0x11ff) ||
      (cp >= 0x2600 && cp <= 0x27bf) ||
      (cp >= 0x2e80 && cp <= 0x303f) ||
      (cp >= 0x3040 && cp <= 0x33ff) ||
      (cp >= 0x3400 && cp <= 0x4dbf) ||
      (cp >= 0x4e00 && cp <= 0x9fff) ||
      (cp >= 0xac00 && cp <= 0xd7af) ||
      (cp >= 0xf900 && cp <= 0xfaff) ||
      (cp >= 0xff01 && cp <= 0xff60) ||
      (cp >= 0xffe0 && cp <= 0xffe6) ||
      (cp >= 0x1f300 && cp <= 0x1faff) ||
      (cp >= 0x20000 && cp <= 0x2fa1f) ||
      cp == 0x2026 // '…' renders at full-width in CJK UI fonts
    then 2
    else 1

  def displayWidth(s: String): Int =
    var i = 0
    var w = 0
    val len = s.length
    while i < len do
      val cp = s.codePointAt(i)
      w += codePointDisplayWidth(cp)
      i += Character.charCount(cp)
    w

  def truncateByDisplayWidth(s: String, maxWidth: Int): String =
    if maxWidth <= 0 || s.isEmpty then ""
    else
      val sb = new java.lang.StringBuilder()
      var i = 0
      var w = 0
      val len = s.length
      var stop = false
      while i < len && !stop do
        val cp = s.codePointAt(i)
        val cw = codePointDisplayWidth(cp)
        if cw == 0 then
          if sb.length() > 0 then sb.appendCodePoint(cp)
          i += Character.charCount(cp)
        else if w + cw <= maxWidth then
          sb.appendCodePoint(cp)
          w += cw
          i += Character.charCount(cp)
        else
          stop = true
      // Never leave a dangling ZWJ at the end
      while sb.length() > 0 && sb.charAt(sb.length() - 1) == '\u200d' do
        sb.deleteCharAt(sb.length() - 1)
      sb.toString

  private def truncateWithEllipsis(s: String, maxWidth: Int): String =
    if displayWidth(s) <= maxWidth then s
    else
      val ellipsisWidth = 2 // '…'
      val budget = math.max(1, maxWidth - ellipsisWidth)
      val prefix = truncateByDisplayWidth(s, budget).replaceAll("""[\s.,!?;:，。！？；：、]+$""", "")
      if prefix.isEmpty then truncateByDisplayWidth(s, maxWidth)
      else prefix + "…"

  def fallbackTitle(firstUserText: String): String =
    val clean = stripSystemReminders(firstUserText)
    if clean.isEmpty then "新对话"
    else truncateWithEllipsis(clean, MaxFallbackDisplayWidth)

  def sanitizeTitle(raw: String, fallback: String): String =
    val firstLine = raw.linesIterator.map(_.trim).find(_.nonEmpty).getOrElse("")
    val stripped = firstLine
      .replaceAll("""^["'“”‘’「」『』《》【】〈〉`]+|["'“”‘’「」『』《》【】〈〉`]+$""", "")
      .replaceAll("""[。．.!！?？,，;；:：、]+$""", "")
      .replaceAll("""^["'“”‘’「」『』《》【】〈〉`]+|["'“”‘’「」『』《》【】〈〉`]+$""", "")
      .replaceAll("\\s+", " ")
      .trim
    if stripped.isEmpty then fallback
    else truncateWithEllipsis(stripped, MaxTitleDisplayWidth)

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
