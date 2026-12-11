package nebflow.core.delegate

import cats.effect.IO
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import nebflow.shared.SubAgentTask

/**
 * DelegateCard —— 引用卡（delegate-ref-card 批，2026-12-05 作者令
 * 「让我可以在消息里引用 delegate，点击就能看到那次 delegate 的任务具体内容与当前状态」）
 * 的**只读投影单点**。
 *
 * == 职责边界 ==
 * `GET /api/delegates/:id/card` 的载荷全部由本件产出：卡片的每一个字段都来自**现读**
 * 既有权威面（[[DelegateRegistry]] 持久记录 × [[nebflow.agent.SubAgentTaskStore]] 任务行 ×
 * agentRegistry 活性判词 × ChainStore `terminal-verdict` 判词行），本件零写盘、零缓存、
 * 零第二状态机。
 *
 * == 「状态不得撒谎」的落法 ==
 * 卡片状态由 [[readingOf]] 的**固定优先级**推出，且每一条读数都携带 `statusSource`
 * （引擎侧唯一判定点，前端只做文案映射，绝不自行推导）：
 *   1. 任务行终态（completed / failed / cancelled / ready-to-merge）——终态是既成事实，
 *      优先于任何活性提示（重启后 agentRegistry 必然「无活体」，但昨天已完成的任务不该
 *      被显示成「中断」）。
 *   2. agentRegistry 活体（DelegateLiveness 判 running）——「运行中」只在**本实例真持有
 *      该 actor** 时为真（kill -9 / 重启后自动落回 3）。
 *   3. 任务行 running/restarting 但无活体 ⇒ interrupted / restarting（**不冒充运行中**）。
 *   4. 记录的状态槽（reportStatus：finish / merge / standby / blocked）。
 *   5. 判词行（`terminal-verdict`）。
 *   6. 全无 ⇒ unknown（**不猜 running**）——任务行被 clear-terminal/remove-task 剪掉后
 *      卡片显式说「状态未知（任务行已清理）」而不是假装还在跑。
 *
 * == 失效策略 ==
 *   · 记录被清理（`delegates/<id>.json` 不在）= 404 ⇒ 前端渲染显式
 *     「引用未能解析：<原文>」标记（绝不静默丢弃）。
 *   · 任务行被剪掉但记录还在 ⇒ status=unknown + `taskRowPresent=false`
 *     （brief 也不可达 ⇒ `briefPresent=false`，卡片显式注记）。
 *   · 归档（历史窗）= `archived=true`（[[DelegateVisibility]] 状态派生读数）。
 */
object DelegateCard:

  /** 卡片状态值域（wire 形；前端只做文案映射，禁自行推导状态）。 */
  enum Status(val wire: String):
    case Running extends Status("running")
    case Waiting extends Status("waiting")
    case Frozen extends Status("frozen")
    case PendingRecovery extends Status("pending-recovery")
    case Interrupted extends Status("interrupted")
    case Restarting extends Status("restarting")
    case Completed extends Status("completed")
    case Failed extends Status("failed")
    case Cancelled extends Status("cancelled")
    case ReadyToMerge extends Status("ready-to-merge")
    case Standby extends Status("standby")
    case Blocked extends Status("blocked")
    case Unknown extends Status("unknown")

  object Status:
    def ofWire(w: String): Option[Status] = values.find(_.wire == w)

  /** 读数来源（可观测/可断言；`engine` = 无任何权威面）。 */
  object Source:
    val TaskRow = "task-row"
    val AgentRegistry = "agent-registry"
    val Record = "record"
    val Verdict = "chain-verdict"
    val None_ = "none"

  /** 一次状态读数（status = wire 值；source = 该读数出自哪个权威面）。 */
  final case class Reading(status: Status, source: String)

  /** 任务行终态值域（[[nebflow.shared.SubAgentTask]] status 全集里的终态子集）。 */
  private val TerminalTaskStatuses: Set[String] =
    Set("completed", "failed", "cancelled", "ready-to-merge")

  /**
   * 状态判定（纯函数单点）。判据顺序见对象头注「状态不得撒谎」——**改顺序就是改语义**，
   * 任何调整必须同时改 `DelegateCardSpec` 的对照表。
   */
  def readingOf(
    reportStatus: Option[String],
    taskStatus: Option[String],
    liveRunning: Boolean,
    verdict: Option[String]
  ): Reading =
    readingOf(reportStatus, taskStatus, liveRunning, verdict, liveWaiting = false, frozen = false)

  def readingOf(
    reportStatus: Option[String],
    taskStatus: Option[String],
    liveRunning: Boolean,
    verdict: Option[String],
    liveWaiting: Boolean,
    frozen: Boolean
  ): Reading =
    val task = taskStatus.map(_.trim).filter(_.nonEmpty)
    task match
      case Some(s) if TerminalTaskStatuses.contains(s) =>
        Reading(Status.ofWire(s).getOrElse(Status.Unknown), Source.TaskRow)
      case _ =>
        if liveWaiting then Reading(Status.Waiting, Source.AgentRegistry)
        else if liveRunning then Reading(Status.Running, Source.AgentRegistry)
        else
          task match
            case Some("restarting") => Reading(Status.Restarting, Source.TaskRow)
            case Some("pending-recovery") => Reading(Status.PendingRecovery, Source.TaskRow)
            case Some("frozen") => Reading(Status.Frozen, Source.TaskRow)
            case Some("running") => Reading(Status.Interrupted, Source.TaskRow)
            case _ =>
              if frozen then Reading(Status.Frozen, Source.Record)
              else
                reportStatus.map(_.trim).filter(_.nonEmpty) match
                  case Some("finish") => Reading(Status.Completed, Source.Record)
                  case Some("merge") => Reading(Status.ReadyToMerge, Source.Record)
                  case Some("standby") => Reading(Status.Standby, Source.Record)
                  case Some("blocked") => Reading(Status.Blocked, Source.Record)
                  case _ =>
                    verdict.map(_.trim).filter(_.nonEmpty) match
                      case Some("completed") => Reading(Status.Completed, Source.Verdict)
                      case Some("ready-to-merge") => Reading(Status.ReadyToMerge, Source.Verdict)
                      case Some("blocked") => Reading(Status.Blocked, Source.Verdict)
                      case Some("failed") => Reading(Status.Failed, Source.Verdict)
                      case _ => Reading(Status.Unknown, Source.None_)

  /** 失败/阻塞原因首行（任务行 lastError/terminalReason → 判词 reason → 记录 detail）。 */
  def firstLineOf(candidates: List[Option[String]]): String =
    candidates.flatten
      .map(_.trim)
      .find(_.nonEmpty)
      .map(_.linesIterator.next().trim)
      .getOrElse("")

  /** 结果摘要（任务行 diagnostic → 记录 workReport → 判词 reason；逐字取源，不加工）。 */
  def resultSummaryOf(task: Option[SubAgentTask], rec: DelegateRegistry.Record, verdictReason: Option[String]): String =
    val raw = List(
      task.flatMap(_.diagnostic),
      rec.workReport,
      rec.reportDetail,
      verdictReason
    ).flatten.map(_.trim).find(_.nonEmpty).getOrElse("")
    raw.linesIterator.take(24).mkString("\n")

  /**
   * 卡片载荷（`GET /api/delegates/:id/card` 的唯一投影点）。
   *
   * @param rec        [[DelegateRegistry]] 持久记录（现读）
   * @param task       引擎任务行（[[nebflow.agent.SubAgentTaskStore.findByTaskId]] 现读；
   *                   None = 任务行已清理 ⇒ 状态 unknown、brief 不可达）
   * @param liveRunning agentRegistry 活性判词（[[DelegateLiveness.verdictOf]]）
   * @param verdict    最新 `terminal-verdict` 行（无 = None）
   */
  def cardJson(
    rec: DelegateRegistry.Record,
    task: Option[SubAgentTask],
    liveRunning: Boolean,
    verdict: Option[Json],
    archived: Boolean,
    model: Option[String] = None,
    diffStats: Option[DelegateWorkReport.DiffSummary] = None,
    tokenUsage: Option[nebflow.core.SessionUsageSummary] = None,
    liveWaiting: Boolean = false,
    waitingReason: Option[String] = None,
    frozen: Boolean = false
  ): Json =
    val verdictVerdict = verdict.flatMap(_.hcursor.get[String]("verdict").toOption)
    val verdictReason = verdict.flatMap(_.hcursor.get[String]("reason").toOption).map(_.trim).filter(_.nonEmpty)
    val reading = readingOf(rec.reportStatus, task.map(_.status), liveRunning, verdictVerdict, liveWaiting, frozen)
    val brief = task.map(_.prompt).getOrElse("")
    val errorFirstLine = firstLineOf(
      List(
        task.flatMap(_.lastError),
        task.flatMap(_.terminalReason),
        verdictReason,
        if reading.status == Status.Failed || reading.status == Status.Blocked || reading.status == Status.Cancelled
        then rec.reportDetail
        else None
      )
    )
    val completedAt = task.flatMap(_.completedAt)
    val resolvedModel = model.map(_.trim).filter(_.nonEmpty).orElse(rec.externalModel.map(_.trim).filter(_.nonEmpty))
    val diffJson = diffStats.map(DelegateCard.diffStatsJson)
    val usageJson = tokenUsage.map(DelegateCard.tokenUsageJson)
    Json.obj(
      "found" -> true.asJson,
      "id" -> rec.id.asJson,
      "name" -> rec.name.getOrElse("").asJson,
      "title" -> rec.title.asJson,
      "taskNo" -> rec.taskId.getOrElse("").asJson,
      "executor" -> rec.executor.asJson,
      "project" -> rec.project.getOrElse("").asJson,
      "cwd" -> rec.cwd.asJson,
      "branch" -> rec.branch.getOrElse("").asJson,
      "worktree" -> rec.worktree.getOrElse("").asJson,
      "createdAt" -> rec.createdAt.asJson,
      "continuation" -> s"delegate:${rec.id}".asJson,
      "status" -> reading.status.wire.asJson,
      "statusSource" -> reading.source.asJson,
      "statusAt" -> task.flatMap(_.statusAt).getOrElse(rec.createdAt).asJson,
      "completedAt" -> completedAt.asJson,
      "liveRunning" -> liveRunning.asJson,
      "archived" -> archived.asJson,
      "errorFirstLine" -> errorFirstLine.asJson,
      "resultSummary" -> resultSummaryOf(task, rec, verdictReason).asJson,
      "brief" -> brief.asJson,
      "briefChars" -> brief.length.asJson,
      "briefPresent" -> brief.nonEmpty.asJson,
      "taskRowPresent" -> task.isDefined.asJson,
      "verdict" -> verdict.getOrElse(Json.Null),
      "model" -> resolvedModel.asJson,
      "diffStats" -> diffJson.asJson,
      "tokenUsage" -> usageJson.asJson,
      "waitingReason" -> waitingReason.map(_.trim).filter(_.nonEmpty).asJson,
      "chainLoss" -> task.flatMap(_.chainLoss).asJson
    )

  /** 卡片查询（IO 装配点；路由只做参数校验与 HTTP 语义）。None = 查无记录（404 面）。 */
  def load(
    id: String,
    taskRows: String => IO[Option[SubAgentTask]],
    liveRunning: IO[Boolean],
    usageSummary: IO[Option[nebflow.core.SessionUsageSummary]] = IO.pure(None),
    liveWaiting: IO[Option[String]] = IO.pure(None)
  ): IO[Option[Json]] =
    if !DelegateRegistry.validId(id) then IO.pure(None)
    else
      IO.blocking(DelegateRegistry.find(id)).flatMap {
        case None => IO.pure(None)
        case Some(rec) =>
          val verdictIO = IO.blocking {
            val key = ChainStore.keyFor(rec.taskId, rec.id)
            ChainStore.readSync(key).flatMap { r =>
              r.entries
                .filter(_.kind == "terminal-verdict")
                .sortBy(_.at)
                .lastOption
                .map(e =>
                  Json.obj(
                    "verdict" -> e.payload.hcursor.get[String]("verdict").getOrElse("").asJson,
                    "reason" -> e.payload.hcursor.get[String]("reason").getOrElse("").asJson,
                    "source" -> e.payload.hcursor.get[String]("source").getOrElse("").asJson,
                    "at" -> e.at.asJson
                  )
                )
            }
          }
          val archivedIO = IO.blocking {
            try DelegateVisibility.readOf(id).historyWindow
            catch case _: Throwable => false
          }
          val diffIO = IO.blocking(DelegateWorkReport.worktreeDiffStat(rec))
          (taskRows(id), liveRunning, verdictIO, archivedIO, usageSummary, diffIO, liveWaiting)
            .mapN { (task, live, verdict, archived, usage, diff, waitingReasonOpt) =>
              val resolvedModel = usage.flatMap(_.model).orElse(rec.externalModel)
              val isWaiting = waitingReasonOpt.exists(_.trim.nonEmpty)
              val isFrozen = rec.frozenSince.isDefined
              Some(
                cardJson(
                  rec,
                  task,
                  live,
                  verdict,
                  archived,
                  model = resolvedModel,
                  diffStats = diff,
                  tokenUsage = usage,
                  liveWaiting = isWaiting,
                  waitingReason = waitingReasonOpt,
                  frozen = isFrozen
                )
              )
            }
        // 🔴 读盘异常**不**折成 None（None 的 HTTP 语义是 404 = 记录已清理，卡片会落
        // 「引用未能解析」——那是**撒谎**）。异常照旧冒泡 ⇒ 500 ⇒ 前端「暂时读不到」。
      }

  private[nebflow] def diffStatsJson(d: DelegateWorkReport.DiffSummary): Json =
    Json.obj(
      "additions" -> d.additions.asJson,
      "deletions" -> d.deletions.asJson,
      "files" -> d.files.asJson,
      "source" -> d.source.asJson
    )

  private[nebflow] def zeroDiffStatsJson: Json =
    Json.obj(
      "additions" -> 0L.asJson,
      "deletions" -> 0L.asJson,
      "files" -> 0.asJson,
      "source" -> "worktree".asJson
    )

  private[nebflow] def tokenUsageJson(u: nebflow.core.SessionUsageSummary): Json =
    Json.obj(
      "inputTokens" -> u.inputTokens.asJson,
      "outputTokens" -> u.outputTokens.asJson,
      "cacheReadTokens" -> u.cacheReadTokens.asJson,
      "cacheWriteTokens" -> u.cacheWriteTokens.asJson,
      "totalTokens" -> u.totalTokens.asJson,
      "netTokens" -> u.netTokens.asJson,
      "rounds" -> u.rounds.asJson
    )

  private[nebflow] def statsUpdateFrame(
    diffStats: Option[Json] = None,
    tokenUsage: Option[Json] = None
  ): Json =
    val fields = List.newBuilder[(String, Json)]
    fields += ("type" -> "delegateStatsUpdate".asJson)
    diffStats.foreach(d => fields += ("diffStats" -> d))
    tokenUsage.foreach(t => fields += ("tokenUsage" -> t))
    Json.obj(fields.result()*)

end DelegateCard
