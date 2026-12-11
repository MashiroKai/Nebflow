package nebflow.agent

import cats.effect.IO
import nebflow.core.SubAgentTaskStorePort
import nebflow.shared.{SubAgentTask, SystemReminder}

import java.time.Instant

/**
 * 失败账本下回合随单注入（监督链通知，2026-12-11 裁定）：
 * 调用者会话装配下一回合时（无论触发源：用户输入 / 邮件 / 定时 / 任何新消息），
 * 从 SubAgentTaskStore 只读查询名下待达失败账（`source ∈ {delegate, subagent}` 且
 * `failed`/`interrupted` 且 `lossDeliveredAt` 为空），合并为单个 `SystemReminder`
 * 走既有 `contextReminders` → `requestOnlyContext` 缝注入，并在注入时幂等落盘 `lossDeliveredAt`。
 */
object ChainLossReminder:

  val Category: String = "chain-loss"

  final case class TurnInjection(
    reminder: SystemReminder,
    taskIds: List[String]
  )

  def collectForTurn(
    isUserTurn: Boolean,
    isCompactTurn: Boolean,
    isAskTurn: Boolean,
    sessionId: Option[String],
    store: SubAgentTaskStorePort
  ): IO[Option[TurnInjection]] =
    if !isUserTurn || isCompactTurn || isAskTurn then IO.pure(None)
    else
      sessionId match
        case None => IO.pure(None)
        case Some(sid) =>
          store.findPendingLossTasks(sid).map { pending =>
            if pending.isEmpty then None
            else
              Some(
                TurnInjection(
                  reminder = SystemReminder(Category, formatContent(pending)),
                  taskIds = pending.map(_.taskId)
                )
              )
          }

  def consumeForTurn(
    isUserTurn: Boolean,
    isCompactTurn: Boolean,
    isAskTurn: Boolean,
    sessionId: Option[String],
    store: SubAgentTaskStorePort,
    nowMs: Long = System.currentTimeMillis()
  ): IO[Option[SystemReminder]] =
    collectForTurn(isUserTurn, isCompactTurn, isAskTurn, sessionId, store).flatMap {
      case None => IO.pure(None)
      case Some(inj) =>
        sessionId match
          case Some(sid) =>
            store.markLossDelivered(sid, inj.taskIds, nowMs).as(Some(inj.reminder))
          case None => IO.pure(None)
    }

  private[agent] def formatContent(tasks: List[SubAgentTask]): String =
    val header =
      s"[Background Agent Loss Ledger] ${tasks.size} child task(s) failed or were interrupted before delivering a result:"
    val rows = tasks.map { t =>
      val status = t.executionStatus.getOrElse(t.status)
      val desc = if t.description.trim.nonEmpty then t.description.trim else t.taskId
      val errLine = SubAgentTaskStore.firstErrorLine(t.lastError.orElse(t.terminalReason))
      val errPart = if errLine.nonEmpty then s" | lastError: $errLine" else ""
      val atMs = t.completedAt.orElse(t.statusAt)
      val atPart = atMs.map(ms => s" | at: ${Instant.ofEpochMilli(ms)}").getOrElse("")
      s"- ${t.taskId} [${t.source}/$status] $desc$errPart$atPart"
    }
    val actions =
      "Available recovery actions: use `ManualRevival` (to resume/revive an interrupted task), " +
        "`AgentControl` (`restart` / `cancel`), or `Mail` to coordinate."
    (header :: rows ::: List(actions)).mkString("\n")
