package nebflow.core.tools

import nebflow.shared.{MemoryBudget, MemoryPaths, MemoryWriteGate}

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import java.util.concurrent.ConcurrentHashMap

import scala.util.Try

/**
 * MemoryDirectWriteGuard — budget pre-check + over-budget system-reminder for
 * the direct-write memory form (
 * 写前检查 + 超限即时提醒 + 24h 防骚扰).
 *
 * Since the MemoryNote tool and the memory queue are retired, memory is written
 * by agents directly with Edit/Write on the three memory layers. This guard
 * gives that path the same budget discipline the old single-point write face
 * had, WITHOUT becoming a second write gate:
 *
 *   - [[preCheck]] (read-only, runs before the write): classifies the target
 *     path against the three memory layers; if the projected content would push
 *     the file past its hard cap AND the write is net growth, the write is
 *     refused with a structured error (zero file writes, [[MemoryBudget]]
 *     constants only — no new thresholds). A write that shrinks the file stays
 *     exempt: shrinking is the self-rescue channel, and the byte-ratio judgment
 *     is single-sourced in [[MemoryWriteGate.shrinkExempt]].
 *   - [[postWriteReminder]] (runs after a successful write): if the file now
 *     sits over its 80% soft line, returns a `<system-reminder>` block that the
 *     caller appends to the tool result (same form as the engine's other
 *     system-reminders; hard-cap variant when the file is over the cap).
 *   - 24h anti-harassment: at most one reminder per file per 24h window
 *     (in-memory, process lifetime — a restart resets it; the injection-side
 *     hygiene notice stays the per-lifecycle channel).
 *
 * Scope notes:
 *   - Only the three budgeted layers are classified (user `~/.nebflow/User.md`,
 *     agent `~/.nebflow/agents/Nebula/memory.md`, project
 *     `<workspace>/.nebflow/memory.md`). Detail files (`~/.nebflow/memory/<id>.md`)
 *     and other agents' memory files are outside the budget whitelist (same
 *     scope as the retired bookkeeping tool's targets).
 *   - Memory.md direct Write/Edit calls validate each non-empty line as a case.
 *   - Bash command mentions are denied before execution by AgentSessionExecution;
 *     captured index snapshots are post-validated and invalid content is rolled back/audited.
 *     This remains heuristic and cannot prove all opaque paths are captured.
 */
object MemoryDirectWriteGuard:

  /** Anti-harassment window (same key = same file path). */
  private val SuppressionWindowMs: Long = 24L * 60 * 60 * 1000

  private val CaseLine = "^\\s*[-*]\\s*([^→:：]{2,80})(?:→|：|:)\\s*([^→:：]{1,120})\\s*$".r

  /**
   * 阶段四来源词法白名单（对齐合流设计 §3 五种合法词形）：
   * 工具+参数 / 命令+检索词 / 库+定位键 / 文档或路径锚点 / 回退链。
   * 任何不以合法记忆源前缀开头的条目（如伪装成 case 的事实句）一律拒绝。
   */
  val AllowedSourcePrefixes: List[String] = List(
    // 1. 工具 + 参数
    "TaskSearch",
    "Task get",
    "Task ",
    "StructuredMemorySearch",
    "StructuredMemory",
    "ConversationSearch",
    "Read ",
    "Grep ",
    "Glob ",
    // 2. 命令 + 检索词
    "stand-recall",
    "stand recall",
    "stand-profile",
    "stand profile",
    "stand-terms",
    "stand terms",
    "stand-messages",
    "stand messages",
    "stand-plugins",
    "stand plugins",
    "stand secrets",
    "stand-secrets",
    // 3. 库 + 定位键
    "profile-db",
    "结构化任务账本",
    "结构化记忆库",
    "对话历史库",
    "任务账本",
    // 4. 文档 / 路径锚点
    "agent-requirements",
    "仓内路径",
    "归档路径",
    "项目路径",
    "文档路径",
    "openspec/",
    "docs/",
    ".stand/",
    "src/",
    "scripts/",
    "tools/",
    "delivery/",
    "evidence/",
    "~/.stand/"
  )

  private def isAllowedSource(rawSource: String): Boolean =
    val s = rawSource.trim
    if s.isEmpty then false
    else
      val lower = s.toLowerCase(java.util.Locale.ROOT)
      AllowedSourcePrefixes.exists { prefix =>
        val pLower = prefix.toLowerCase(java.util.Locale.ROOT)
        lower.startsWith(pLower)
      }

  /** Memory.md accepts only one-line trigger → memory-source cases with whitelisted sources. */
  def validateIndex(content: String): Either[String, Unit] =
    val lines = content.linesIterator.map(_.trim).filter(_.nonEmpty).toList
    if lines.isEmpty then
      Left("Memory.md 只能包含 case 行。请按「- 场景 → 记忆来源」逐行改写；不得写记忆事实、摘要或经历。")
    else
      lines.collectFirst {
        case line if !CaseLine.matches(line) =>
          s"拒绝写入 Memory.md：第一个不符合 case 格式的条目为「${line.take(80)}」。仅允许「- 触发场景 → 记忆来源」一行一条；删除具体事实并改写为查阅指引。"
        case CaseLine(_, source) if !isAllowedSource(source) =>
          s"拒绝写入 Memory.md：记忆来源未命中合法白名单「${source.trim.take(80)}」。来源须以合法工具名（TaskSearch/Task get/StructuredMemorySearch/ConversationSearch）、命令（stand-recall/stand-profile）、库名（profile-db/结构化任务账本/结构化记忆库/对话历史库）或文档/路径前缀开头。"
      } match
        case Some(err) => Left(err)
        case None => Right(())

  private val lastRemindedAt = new ConcurrentHashMap[String, Long]()

  /**
   * Classify a path against the three budgeted memory layers.
   * `Some("user" | "agent" | "project")` = budgeted layer; `None` = not guarded.
   *
   * `"agent"` 层已从 `agents/<root>/memory.md` 上收到
   * 根层 `<root>/Soul.md`（与 `User.md` 同级）。**双读过渡**⇒两处都判 `"agent"`
   * （旧位仍可被直写，归档期不能失去预算保护）。路径基见
   * [[nebflow.shared.MemoryPaths.globalBases]]——并认运行时数据根与默认 home 根，
   * 使层判定与进程内换根顺序解耦（此前只认运行时根 ⇒ 被不还原的 setDataRoot
   * 的相邻 suite 打成全 `None`，闸门 fail-open + 顺序相关假红）。
   */
  def classify(pathStr: String): Option[String] =
    val normalized = MemoryPaths.normalizePath(pathStr)
    val bases = MemoryPaths.globalBases
    val rootName = nebflow.actor.RootAgentIdentity.Name
    if bases.exists(b => normalized == s"$b/User.md") then Some("user")
    else if bases.exists(b => normalized == s"$b/Soul.md") then Some("agent")
    else if bases.exists(b => normalized.equalsIgnoreCase(s"$b/Memory.md")) ||
      normalized.toLowerCase(java.util.Locale.ROOT).endsWith("/.stand/memory.md")
    then Some("index")
    else if bases.exists(b => normalized == s"$b/agents/$rootName/memory.md") then Some("agent")
    else if normalized.endsWith("/.nebflow/memory.md")
      && !MemoryPaths.isUnderGlobalBase(normalized, bases)
    then Some("project")
    else None

  /**
   * Current file size; missing/unreadable ⇒ 0 (first write ⇒ anything is net
   * growth, matching MemoryWriteGate.preSizeBytes semantics). Read-only.
   */
  private def preSizeBytes(pathStr: String): Long =
    Try(if Files.exists(Paths.get(pathStr)) then Files.size(Paths.get(pathStr)).toLong else 0L)
      .getOrElse(0L)

  /**
   * Budget pre-check (read-only, zero file writes). `Left` = refuse with a
   * structured error (caller must not write); `Right` = allowed.
   *
   * `projectedContent` = the full file content this write would produce (Write:
   * the new content; Edit: the updated buffer). Refusal only fires when the
   * projected size is net growth past the hard cap — shrinkExempt (byte ratio,
   * single-sourced) is consulted first so the self-rescue path stays open.
   */
  def preCheck(pathStr: String, projectedContent: String): Either[ToolError, Unit] =
    classify(pathStr) match
      case None => Right(())
      case Some("index") => validateIndex(projectedContent).left.map(message => ToolError(message))
      case Some(target) =>
        val projected = projectedContent.getBytes(StandardCharsets.UTF_8).length.toLong
        val exempt = MemoryWriteGate.shrinkExempt(preSizeBytes(pathStr), projected, shrinkChannel = true)
        if exempt then Right(())
        else
          MemoryBudget.verdict(target, projected) match
            case MemoryBudget.Exceeded(_, _) =>
              Left(ToolError(MemoryBudget.exceededMessage("write", target, pathStr, projected, projectedContent)))
            case MemoryBudget.Warn(_, _, _) => Right(())
            case MemoryBudget.Within => Right(())

  /**
   * Post-write reminder text (""): empty = no reminder (not a budgeted layer,
   * within budget, or suppressed by the 24h window). Non-empty = a
   * `<system-reminder>` block the caller appends to the tool result.
   * Reads the file size from disk (POST-WRITE state).
   */
  def postWriteReminder(pathStr: String, nowMs: Long = System.currentTimeMillis()): String =
    classify(pathStr) match
      case None => ""
      case Some(target) =>
        val (soft, hard) = target match
          case "user" => (MemoryBudget.UserSoftBytes, MemoryBudget.UserHardBytes)
          case "agent" => (MemoryBudget.AgentSoftBytes, MemoryBudget.AgentHardBytes)
          case "project" => (MemoryBudget.ProjectSoftBytes, MemoryBudget.ProjectHardBytes)
          case "index" => (Long.MaxValue, Long.MaxValue)
          case other => (-1L, -1L) // unreachable: classify only yields guarded layers
        val bytes = preSizeBytes(pathStr)
        if bytes <= soft then ""
        else
          val key = s"$target:$pathStr"
          val last = Option(lastRemindedAt.get(key)).getOrElse(0L)
          if nowMs - last < SuppressionWindowMs then ""
          else
            lastRemindedAt.put(key, nowMs)
            reminderText(pathStr, bytes, soft, hard)

  /** Reminder copy (§4.3 drafts: soft-line variant / hard-cap variant). */
  private def reminderText(pathStr: String, bytes: Long, soft: Long, hard: Long): String =
    val pct = if hard > 0 then f"${bytes * 100.0 / hard}%.0f%%" else "?"
    if bytes > hard then
      s"""<system-reminder>
         |Memory budget HARD CAP: $pathStr is at $bytes bytes, over the $hard-byte hard cap. Writes that grow this layer are refused. Shrink first (rewrite the largest `## ` section down, delete stale `- ` entries), snapshot to `~/.stand/memory-backups/<ts>/` before editing, then retry the write.
         |</system-reminder>"""
    else
      s"""<system-reminder>
         |Memory budget: $pathStr is at $bytes bytes ($pct% of the $hard-byte hard cap; soft line $soft).
         |Consolidate this turn: trim stale batch-status sections and superseded rulings first (replace in place, never append a correction beside the old line). Further writes past the hard cap will be refused until the file is back under budget.
         |</system-reminder>"""

  /**
   * Test hook: clear the suppression ledger (spec only; production code must
   * not call this).
   */
  private[tools] def resetForTest(): Unit = lastRemindedAt.clear()

end MemoryDirectWriteGuard
