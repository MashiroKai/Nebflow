package nebflow.core.scheduler

import cats.effect.IO
import io.circe.generic.semiauto.*
import io.circe.parser.decode
import io.circe.syntax.*
import io.circe.{Decoder, Encoder, Json, JsonObject}
import nebflow.core.project.TaskLedgerStore.Status
import nebflow.core.project.{TaskEntry, TaskLedgerStore}

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, StandardCopyOption}
import java.time.Instant
import java.util.UUID

/**
 * 阶段三：任务账本到期/超期提醒监视器（接入既有 `ScheduledTaskService` 注入管线，不另起第二套定时体系）。
 *
 * 纪律（对齐合流设计 §4.1 & 审核意见 11/12）：
 * - 扫描 `dueTime`（T-7d / T-3d / T-0 / overdue）、`nextCheckAt`、`staleAfter`；
 * - **引擎兜底（四刀·③，2026-12-10 作者令）**：open 且无推进证据（`lastEvidenceAt`
 *   缺失或早于 30 天窗口）的条目派生 `stale-evidence` 档位——不依赖 agent 自设
 *   `staleAfter`，历史淤积条目也能进核验面；
 * - 重要度（`importance`）高者置顶，单轮最多注入 `maxItems` 条，避免历史 open 任务刷屏；
 * - **消警不绑 `<report>`**：主代理更新账本（`lastEvidenceAt` / `phase` / `nextCheckAt` / `staleAfter` /
 *   关闭或完成）即自动消警；仅需作者拍板或知情时才在 `<report>` 中汇报。
 */
final class TaskLedgerDueReminder(
  stateFile: os.Path,
  loadTasks: () => List[TaskEntry],
  maxItems: Int = TaskLedgerDueReminder.DefaultMaxItems,
  backoffMs: Long = TaskLedgerDueReminder.DefaultBackoffMs
):
  import TaskLedgerDueReminder.*

  private val lock = new Object

  def tick(nowMs: Long = System.currentTimeMillis()): IO[Option[DueDispatch]] =
    IO.blocking {
      lock.synchronized {
        val tasks = scala.util.Try(loadTasks()).getOrElse(Nil)
        val prevState = readState(stateFile)
        val (alerts, nextState) = evaluate(tasks, prevState, nowMs, maxItems, backoffMs)
        if nextState != prevState then writeState(stateFile, nextState)
        if alerts.isEmpty then None
        else
          val payload = formatPayload(alerts)
          val meta = JsonObject(
            "kind" -> "task-ledger-due".asJson,
            "count" -> alerts.size.asJson,
            "taskIds" -> alerts.map(_.task.id).asJson,
            "triggeredAt" -> nowMs.asJson
          ).asJson
          Some(DueDispatch(alerts, payload, meta, firingKey(alerts, nowMs)))
      }
    }

end TaskLedgerDueReminder

object TaskLedgerDueReminder:

  val DefaultMaxItems: Int = 10
  val DefaultBackoffMs: Long = 24L * 3_600_000L
  private val DayMs: Long = 86_400_000L

  /** 四刀·③（2026-12-10 作者令）：open 任务推进证据的超龄窗口（30 天，缺证据同判）。 */
  val EvidenceStaleWindowMs: Long = 30L * DayMs

  enum DueTier(val code: String, val priority: Int):
    case Overdue extends DueTier("overdue", 6)
    case NextCheck extends DueTier("nextCheckAt", 5)
    case DueT0 extends DueTier("due-T0", 4)
    case DueT3d extends DueTier("due-T3d", 3)
    case DueT7d extends DueTier("due-T7d", 2)
    case StaleEvidence extends DueTier("stale-evidence", 2)
    case Stale extends DueTier("stale", 1)

  private def tierPriority(code: String): Int =
    DueTier.values.find(_.code == code).map(_.priority).getOrElse(0)

  final case class AlertRecord(
    taskId: String,
    tier: String,
    remindedAt: Long,
    lastEvidenceAtSnapshot: Option[Long] = None,
    nextCheckAtSnapshot: Option[Long] = None,
    phaseSnapshot: Option[String] = None,
    staleAfterSnapshot: Option[Long] = None
  )

  final case class ReminderState(records: Map[String, AlertRecord] = Map.empty)

  given Encoder[AlertRecord] = deriveEncoder
  given Decoder[AlertRecord] = deriveDecoder
  given Encoder[ReminderState] = deriveEncoder
  given Decoder[ReminderState] = deriveDecoder

  final case class DueAlert(task: TaskEntry, tier: DueTier)

  final case class DueDispatch(
    alerts: List[DueAlert],
    payload: String,
    scheduleMeta: Json,
    correlationId: String
  )

  def default(dataRoot: os.Path): TaskLedgerDueReminder =
    new TaskLedgerDueReminder(
      stateFile = dataRoot / "task-ledger-due-reminder-state.json",
      loadTasks = () => TaskLedgerStore.open().allTasksSync()
    )

  private def parseUpdatedAtMs(updatedAt: Option[String]): Long =
    updatedAt.flatMap(s => scala.util.Try(Instant.parse(s.trim).toEpochMilli).toOption).getOrElse(0L)

  /** 判定单条 open 任务在 `nowMs` 下的最高优先级到期档位。 */
  def detectTier(t: TaskEntry, nowMs: Long): Option[DueTier] =
    if t.status != Status.Open then None
    else
      val dueTier = t.dueTime.flatMap { due =>
        if nowMs >= due then Some(DueTier.Overdue)
        else if nowMs >= due - DayMs then Some(DueTier.DueT0)
        else if nowMs >= due - 3L * DayMs then Some(DueTier.DueT3d)
        else if nowMs >= due - 7L * DayMs then Some(DueTier.DueT7d)
        else None
      }
      val nextCheckTier = t.nextCheckAt.collect { case nc if nowMs >= nc => DueTier.NextCheck }
      val staleTier = t.staleAfter.collect { case sa if nowMs >= sa => DueTier.Stale }
      // 四刀·③（2026-12-10 作者令）：引擎兜底——open 且推进证据缺失或超龄（默认 30 天）
      // 即派生 stale-evidence 档位，不依赖 agent 自设 staleAfter。
      val evidenceStaleTier =
        if t.lastEvidenceAt.exists(_ >= nowMs - EvidenceStaleWindowMs) then None
        else Some(DueTier.StaleEvidence)
      List(dueTier, nextCheckTier, staleTier, evidenceStaleTier).flatten.maxByOption(_.priority)

  /**
   * 纯评估函数：
   * - 非 open 任务或不再命中任何触发条件的任务自动从状态表清除（消警）；
   * - 已通过更新 `lastEvidenceAt` / `phase` / `nextCheckAt` / `staleAfter` 核验的任务在退避窗内不再重复打扰，
   *   除非新设定的 `nextCheckAt` 到期；
   * - 未核验任务在同档位内受 `backoffMs` 退避，仅当档位升级（如 T-7d → T-3d → T-0 → overdue）或退避期满才再次触发。
   */
  def evaluate(
    tasks: List[TaskEntry],
    state: ReminderState,
    nowMs: Long,
    maxItems: Int = DefaultMaxItems,
    backoffMs: Long = DefaultBackoffMs
  ): (List[DueAlert], ReminderState) =
    val byId = tasks.map(t => t.id -> t).toMap
    // 1. 清理已关闭/完成/不存在/不再触发的任务记录（自动消警）
    val prunedRecords = state.records.filter { case (id, _) =>
      byId.get(id).exists(t => detectTier(t, nowMs).isDefined)
    }

    val candidates = List.newBuilder[DueAlert]
    var updatedRecords = prunedRecords

    tasks.foreach { t =>
      detectTier(t, nowMs).foreach { tier =>
        updatedRecords.get(t.id) match
          case None =>
            candidates += DueAlert(t, tier)
          case Some(rec) =>
            val updatedMs = parseUpdatedAtMs(t.updatedAt)
            val evidenceUpdated = t.lastEvidenceAt.exists(_ > rec.remindedAt)
            val phaseUpdated = t.phase != rec.phaseSnapshot && updatedMs > rec.remindedAt
            val nextCheckUpdated = t.nextCheckAt != rec.nextCheckAtSnapshot && updatedMs > rec.remindedAt
            val staleUpdated = t.staleAfter != rec.staleAfterSnapshot && updatedMs > rec.remindedAt
            val clearedSinceLast = evidenceUpdated || phaseUpdated || nextCheckUpdated || staleUpdated

            val newNextCheckArrived =
              t.nextCheckAt.exists(nc => nc > rec.remindedAt && nc <= nowMs)

            val shouldFire =
              if clearedSinceLast then newNextCheckArrived || (nowMs - rec.remindedAt >= backoffMs)
              else
                tier.priority > tierPriority(rec.tier) || newNextCheckArrived || (nowMs - rec.remindedAt >= backoffMs)

            if shouldFire then
              val effectiveTier = if newNextCheckArrived then DueTier.NextCheck else tier
              candidates += DueAlert(t, effectiveTier)
            else if clearedSinceLast then
              // 同步最新快照，保持已消警状态直到退避期满或新 nextCheckAt 到期
              updatedRecords = updatedRecords.updated(
                t.id,
                rec.copy(
                  lastEvidenceAtSnapshot = t.lastEvidenceAt,
                  nextCheckAtSnapshot = t.nextCheckAt,
                  phaseSnapshot = t.phase,
                  staleAfterSnapshot = t.staleAfter
                )
              )
      }
    }

    val sorted = candidates
      .result()
      .sortBy { a =>
        val imp = a.task.importance.getOrElse(3)
        val due = a.task.dueTime.getOrElse(Long.MaxValue)
        (-imp, -a.tier.priority, due, a.task.id)
      }
      .take(maxItems.max(1))

    val finalRecords = sorted.foldLeft(updatedRecords) { (acc, alert) =>
      val t = alert.task
      acc.updated(
        t.id,
        AlertRecord(
          taskId = t.id,
          tier = alert.tier.code,
          remindedAt = nowMs,
          lastEvidenceAtSnapshot = t.lastEvidenceAt,
          nextCheckAtSnapshot = t.nextCheckAt,
          phaseSnapshot = t.phase,
          staleAfterSnapshot = t.staleAfter
        )
      )
    }

    (sorted, ReminderState(finalRecords))

  def formatPayload(alerts: List[DueAlert]): String =
    val lines = alerts.map { a =>
      val t = a.task
      val title = t.title.replaceAll("\\s+", " ").trim.take(80)
      val phase = t.phase.getOrElse("-")
      val imp = t.importance.getOrElse(3)
      val due = t.dueTime.map(ms => Instant.ofEpochMilli(ms).toString).getOrElse("-")
      val ev = t.lastEvidenceAt.map(ms => Instant.ofEpochMilli(ms).toString).getOrElse("-")
      val del = t.delegateAddress.getOrElse("-")
      s"- #${t.id} [${a.tier.code}] $title | phase=$phase | importance=$imp | due=$due | lastEvidence=$ev | delegate=$del"
    }
    (List(
      "[Task Ledger Due Verification] 以下任务到达核验窗口；核验后更新 Task 账本（phase / blocker / nextAction / lastEvidenceAt / nextCheckAt / completed / closed）即自动消警，仅需作者拍板或知情时才写 <report>："
    ) ++ lines).mkString("\n")

  def firingKey(alerts: List[DueAlert], nowMs: Long): String =
    val ids = alerts.map(_.task.id).sorted.mkString(",")
    val hash = Integer.toHexString(ids.hashCode)
    s"task-ledger-due-$hash@$nowMs"

  private def readState(file: os.Path): ReminderState =
    if !os.isFile(file) then ReminderState()
    else
      scala.util
        .Try(os.read(file))
        .toOption
        .flatMap(raw => decode[ReminderState](raw).toOption)
        .getOrElse(ReminderState())

  private def writeState(file: os.Path, state: ReminderState): Unit =
    val parent = file / os.up
    Files.createDirectories(parent.toNIO)
    val tmp = parent / s".${file.last}.tmp-${UUID.randomUUID()}.tmp"
    try
      Files.writeString(tmp.toNIO, state.asJson.noSpaces, StandardCharsets.UTF_8)
      Files.move(tmp.toNIO, file.toNIO, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    finally Files.deleteIfExists(tmp.toNIO)

end TaskLedgerDueReminder
