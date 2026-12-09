package nebflow.core.tools

import io.circe.*
import io.circe.syntax.*
import nebflow.core.ask.AskSessions
import nebflow.shared.PathUtil

import java.nio.charset.StandardCharsets

/**
 * Audit logger for `SocialRead` tool invocations (`<dataRoot>/social-read-audit.jsonl`).
 *
 * Mirrors `ExecutorRoleGate`'s `role-gate-audit.jsonl` family:
 *   - Append-only JSONL under `<dataRoot>/social-read-audit.jsonl` (synchronized, `createFolders = true`).
 *   - Failures in audit I/O never break tool execution.
 *   - Records caller role, sessionId, botId, timestamp, action, target (conversationId / scope),
 *     locator/query summary, hitCount, and status.
 */
object SocialReadAudit:
  val FileName = "social-read-audit.jsonl"
  private val MaxSummaryChars = 160
  private val lock = new AnyRef

  @volatile private var auditRootOverride: Option[os.Path] = None

  /** Test seam: redirect audit output to a temp directory for isolated unit specs. */
  private[nebflow] def setAuditRootForSpec(dir: os.Path): Unit =
    auditRootOverride = Some(dir)

  /** Test seam: clear test override. */
  private[nebflow] def resetAuditRootForSpec(): Unit =
    auditRootOverride = None

  def auditFile(dataRootOverride: Option[os.Path] = None): os.Path =
    val root = dataRootOverride.orElse(auditRootOverride).getOrElse(PathUtil.dataRoot)
    root / FileName

  private def truncateSummary(raw: Option[String]): Option[String] =
    raw.map(_.trim).filter(_.nonEmpty).map { s =>
      if s.length <= MaxSummaryChars then s else s.take(MaxSummaryChars - 3) + "..."
    }

  private def callerLabel(ctx: ToolContext): String =
    if ctx.isNebulaRoot then "nebula-root"
    else if AskSessions.isAskSession(ctx.sessionId) then "ask"
    else
      ctx.agentDef
        .map(_.category)
        .filter(_.nonEmpty)
        .getOrElse("session")

  private def resolveBotId(ctx: ToolContext): Option[String] =
    ctx.agentDef
      .map(_.name)
      .filter(_.nonEmpty)
      .orElse(ctx.sessionName.filter(_.nonEmpty))

  def record(
    ctx: ToolContext,
    action: String,
    target: Option[String],
    locator: Option[String],
    query: Option[String],
    hitCount: Int,
    status: String,
    error: Option[String] = None,
    dataRootOverride: Option[os.Path] = None
  ): Unit =
    try
      val row = Json.obj(
        "ts" -> System.currentTimeMillis().asJson,
        "event" -> "social_read".asJson,
        "caller" -> callerLabel(ctx).asJson,
        "sessionId" -> ctx.sessionId.asJson,
        "botId" -> resolveBotId(ctx).asJson,
        "action" -> action.asJson,
        "target" -> target.filter(_.nonEmpty).asJson,
        "locator" -> truncateSummary(locator).asJson,
        "querySummary" -> truncateSummary(query).asJson,
        "hitCount" -> hitCount.asJson,
        "status" -> status.asJson,
        "error" -> truncateSummary(error).asJson
      )
      val file = auditFile(dataRootOverride)
      lock.synchronized {
        os.write.append(file, (row.noSpaces + "\n").getBytes(StandardCharsets.UTF_8), createFolders = true)
      }
    catch case _: Exception => ()
end SocialReadAudit
