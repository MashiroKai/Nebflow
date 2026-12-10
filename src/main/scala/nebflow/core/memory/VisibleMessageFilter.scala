package nebflow.core.memory

import nebflow.shared.{Message, MessageRole}

import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/**
 * 阶段二小 LLM 输入过滤器（设计件 §2.1 可见范围契约 + 审核意见 8 脱敏 + 审核意见 9 源流对齐）。
 *
 * 规则：
 *   1. 保留：`role == user` 的真实用户文本；`role == assistant` 中成对 `<report>...</report>` 标签内部的文本。
 *   2. 剔除：工具调用/回执、`<system-reminder>` 注入块、模型推理过程、`assistant` 在 `<report>` 之外的过程文本、
 *      系统/派发/Mail 等非用户输入源。
 *   3. 脱敏：送入小 LLM 前统一经 `Redaction.mask` 对凭据形态打码。
 *   4. 信封：每条保留文本附带只读信封 `{ sourceMsgId, sessionId, role, ts }`。
 */
object VisibleMessageFilter:

  final case class MessageEnvelope(
    sourceMsgId: String,
    sessionId: Option[String],
    role: String,
    ts: Long,
    text: String
  )

  private val SystemReminderPattern = """(?s)<system-reminder>.*?</system-reminder>""".r
  private val ReportTagPattern = """(?s)<report>(.*?)</report>""".r
  private val NonUserSources = Set("mail", "delegate", "subtask", "flow", "skill", "tool", "system", "reminder")

  def filter(messages: List[Message], sessionId: Option[String]): List[MessageEnvelope] =
    messages.zipWithIndex.flatMap { (msg, idx) =>
      val sid = sessionId.map(_.trim).filter(_.nonEmpty)
      val msgId = msg.messageId.map(_.trim).filter(_.nonEmpty).getOrElse(s"msg-${msg.timestamp}-$idx")
      msg.role match
        case MessageRole.System => None
        case MessageRole.User =>
          val isInjected = msg.source.exists(s => NonUserSources.contains(s.trim.toLowerCase))
          if isInjected then None
          else
            val cleaned = cleanAndMask(msg.textContent)
            if cleaned.isEmpty then None
            else Some(MessageEnvelope(msgId, sid, "user", msg.timestamp, cleaned))
        case MessageRole.Assistant =>
          val reports = extractReports(msg.textContent)
          val cleaned = cleanAndMask(reports)
          if cleaned.isEmpty then None
          else Some(MessageEnvelope(msgId, sid, "assistant", msg.timestamp, cleaned))
    }

  /** 从 `memory.db` 源表行 `(id, sessionId, ts, role, text)` 构造同一口径的只读信封（审核意见 9 / 重启自愈用）。 */
  def filterFromRecallRows(rows: List[(Long, String, Long, String, String)]): List[MessageEnvelope] =
    rows.flatMap { (id, sid, ts, roleRaw, text) =>
      val msgId = s"msg-$id"
      val sessionOpt = Option(sid).map(_.trim).filter(_.nonEmpty)
      roleRaw.trim.toLowerCase match
        case "user" =>
          val cleaned = cleanAndMask(text)
          if cleaned.isEmpty then None
          else Some(MessageEnvelope(msgId, sessionOpt, "user", ts, cleaned))
        case "assistant" =>
          val cleaned = cleanAndMask(extractReports(text))
          if cleaned.isEmpty then None
          else Some(MessageEnvelope(msgId, sessionOpt, "assistant", ts, cleaned))
        case _ => None
    }

  def computeWindowKey(sessionId: Option[String], envelopes: List[MessageEnvelope]): String =
    val sid = sessionId.map(_.trim).filter(_.nonEmpty).getOrElse("root").replaceAll("\\s+", "_")
    if envelopes.isEmpty then s"$sid:0-0:empty"
    else
      val fromTs = envelopes.map(_.ts).min
      val toTs = envelopes.map(_.ts).max
      val digestInput = envelopes.map(e => s"${e.sourceMsgId}:${e.ts}:${e.role}:${e.text}").mkString("\n")
      val md = MessageDigest.getInstance("SHA-256")
      val hash8 = md.digest(digestInput.getBytes(StandardCharsets.UTF_8)).map(b => f"$b%02x").mkString.take(8)
      s"$sid:$fromTs-$toTs:$hash8"

  private[memory] def extractReports(raw: String): String =
    if raw == null || raw.isEmpty then ""
    else ReportTagPattern.findAllMatchIn(raw).map(_.group(1).trim).filter(_.nonEmpty).mkString("\n\n")

  private def cleanAndMask(raw: String): String =
    if raw == null || raw.isEmpty then ""
    else
      val stripped = SystemReminderPattern.replaceAllIn(raw, "").trim
      if stripped.isEmpty then ""
      else Redaction.mask(stripped)

end VisibleMessageFilter
