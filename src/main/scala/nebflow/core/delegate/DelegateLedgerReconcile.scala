package nebflow.core.delegate

import cats.effect.IO
import cats.syntax.all.*
import nebflow.core.GitWorktrees
import nebflow.core.project.TaskLedgerStore
import nebflow.shared.NebflowLogger

/**
 * DelegateLedgerReconcile —— **台账 ↔ delegate 面板两层状态打通**（监督链自动恢复
 * 批增补，2026-10-22 作者补充需求；设计
 * `docs/design/delegate-supervision-revival-design.zh-CN.md` 增补节）。
 *
 * == 关闭的两个脱节 ==
 *  - **台账→面板**：Task 工具把台账条目 complete/close 掉，面板 delegate 行不收敛
 *    （两层零联动）。且 sweep 收殓腿**绕过 `DelegateTerminal.onTerminalCleanup`**——
 *    被标「重启打断·已中断」的收殓行永驻现役窗（读面判据「旗 ∧ 未收口」，无收敛出口）。
 *  - **面板→台账**：delegate 终态交付后台账零痕迹（反向脱节）。
 *
 * == 三条触发腿（分工红线）==
 *  - 🔴 delegate-lifecycle-reform 阶段②：**归档写点已整体退役**（本件不再写任何归档旗）
 *    ——腿 1/腿 3 的收敛动作改为「**摘除重启打断标记**」（`clearRestartInterrupted`）：
 *    活标记摘掉后，该身份的可见性由**状态派生现读**（[[DelegateVisibility]]：轮次结算
 *    证据 ∨ 存量归档旗）决定，行自行落到正确的窗口，零存储式归档。
 *  - 旗写点唯一：`markRestartInterrupted`（语义不变）；腿 3 是它的下游对账。
 *  - **复活行（running/未收口/无旗）三条腿都不碰**。
 *
 * 腿 1 [[onLedgerTerminal]]：TaskTool complete/close 成功后——关联记录（taskId
 * 命中）且任务行终态（completed/failed/cancelled；行缺失 = 完成宽限已清，同视终态）
 * → 打断标记摘除；在飞（running/restarting/ready-to-merge）→ 不替它收尸。
 *
 * 腿 2（在 `DelegateTerminal.onTerminalCleanup` 序列内，verdictLine 邻位）：
 * 终态交付自动台账记账（`ledgerSettlementNote`）——至少 note 级推进，复活注记随行
 * （revivalCount>0 → 「经 N 次重启复活续作」）。
 *
 * 腿 3 [[reconcileInterruptedRecords]]：boot sweep 收尾（markInterruptedRecords 之后）
 * 对「假中断候选」（打断旗在 ∧ **状态派生未收口**）逐条裁定——台账条目终态 → 摘旗
 * （收口身份自行落窗）；台账 open 但分支已并入基分支 → 摘旗 + 台账 note（合并事实
 * 佐证，父零打扰）；台账 open 且无证据 / 无台账关联 → **旗保留**（真中断，保守）。
 */
object DelegateLedgerReconcile:

  val RestartLossFingerprint = "process restart during in-flight task"

  private val logger = NebflowLogger.forName("nebflow.delegate.ledger-reconcile")

  /** 任务行终态集（ready-to-merge 不算——合并轮在飞，不算收口）。 */
  private val TerminalTaskStatuses = Set("completed", "failed", "cancelled")

  /** 腿 3 汇总（boot 日志行 + 测试断言面）。 */
  final case class Report(
    settledByLedger: List[String] = Nil,
    settledByMerge: List[String] = Nil,
    kept: List[String] = Nil
  ):

    def summary: String =
      s"ledger=${settledByLedger.size} merge=${settledByMerge.size} kept=${kept.size}"

  // ── 腿 1：台账 → 面板 ─────────────────────────────────────────────────

  /**
   * TaskTool complete/close 成功后的面板联动（fail-soft：任何失败只 WARN，绝不
   * 影响工具结果——台账写已成功，面板收敛是观测面补强）。`store` 经参数注入
   * （测试接缝，TaskTool 从 ToolContext.sharedResources 传入）。
   */
  def onLedgerTerminal(store: nebflow.core.SubAgentTaskStorePort, entryId: String): IO[Unit] =
    IO.blocking(DelegateRegistry.list().filter(_.taskId.contains(entryId)))
      .flatMap { matched =>
        if matched.isEmpty then IO.unit
        else
          logger.info(
            s"[ledger-reconcile] ledger entry '$entryId' reached a terminal state — reconciling ${matched.size} linked delegate row(s)"
          ) *> matched.traverse_ { rec =>
            store.findByTaskId(rec.id).flatMap {
              case Some(t) if !TerminalTaskStatuses.contains(t.status) =>
                // 在飞（running/restarting/ready-to-merge）——delegate 还活着或
                // 合并轮在飞，不替它收尸（面板保持活跃是真值）。
                IO.unit
              case _ =>
                // 终态行 ∨ 行缺失（完成宽限期后 removeTask 清零）⇒ 台账已裁定
                // （complete=实际完成 / close=撤单收口）⇒ 摘除重启打断标记
                // （可见性随后由状态派生读面自行落窗——阶段② 零归档写）。
                clearInterruptMark(rec.id, reason = s"ledger entry '$entryId' terminal")
            }
          }
      }
      .handleErrorWith(e =>
        logger.warn(s"[ledger-reconcile] onLedgerTerminal('$entryId') failed (panel left as-is): ${e.getMessage}")
      )

  /**
   * 收敛动作单点（阶段②）：摘除重启打断标记——**只动 `restartInterruptedAt` 单槽**
   * （记录/子代理记账/转录/轮次台账原样）。幂等：无旗 = 零写。
   */
  private def clearInterruptMark(delegateId: String, reason: String): IO[Unit] =
    IO.blocking(DelegateRegistry.clearRestartInterrupted(delegateId)).attempt.flatMap {
      case Right(Right(())) =>
        logger.info(
          s"[ledger-reconcile] delegate row '$delegateId' interrupt mark cleared ($reason) — " +
            "state-derived visibility now owns its window (no archive flag written)"
        )
      case Right(Left(err)) =>
        logger.warn(s"[ledger-reconcile] interrupt-mark clear failed for '$delegateId': $err")
      case Left(err) =>
        logger.warn(s"[ledger-reconcile] interrupt-mark clear failed for '$delegateId': ${err.getMessage}")
    }

  // ── 腿 2：面板 → 台账（onTerminalCleanup 序列内调用）───────────────────

  /**
   * 结构化锚点解析（审核意见 #3 的「锚点不得猜测」）：`branch`/`commit` 只从
   * **结构化来源**取——① 台账既有值（主代理显式声明，最高优先）；② 记录里的
   * `branch`（spawn 时结构化落盘，恒 `delegate/<id>`）；③ 座位上的 git 读数
   * （`git rev-parse`，确定性、非文本解析）。非 git 座位 / 座位不存在 / git 不可用
   * → `None`（note 落「未取到」，禁猜）。
   *
   * 返回 `(branch, commit)`；commit 恒按已定分支（无分支持取座位 HEAD）解引用。
   */
  private def gitAnchorsAt(
    seat: Option[String],
    branchHint: Option[String]
  ): (Option[String], Option[String]) =
    // 座位路径来自盘面记档（Windows 反斜杠绝对路径）。os-lib 的路径工具按 `/` 分段，
    // `D:\a\b` 会被当成单段相对名（⇒ 恒判不存在 / CreateProcess 267），故目录一律经
    // `git -C <posix 形态>` 承载，不做任何 os-lib 路径构造。
    def gitAt(dir: String, args: String*): Option[String] =
      try
        val posix = dir.replace('\\', '/')
        val res = os
          .proc(Seq("git", "-C", posix) ++ args)
          .call(check = false, timeout = 5000, stderr = os.Pipe)
        val out = res.out.text().trim
        Option.when(out.nonEmpty)(out)
      catch case _: Throwable => None
    val resolved = seat.flatMap { s =>
      try
        val branch = branchHint
          .map(_.trim)
          .filter(_.nonEmpty)
          .orElse(gitAt(s, "rev-parse", "--abbrev-ref", "HEAD").filter(_ != "HEAD"))
        val commit = gitAt(s, "rev-parse", "--verify", s"${branch.getOrElse("HEAD")}^{commit}")
        Option.when(branch.isDefined || commit.isDefined)((branch, commit))
      catch case _: Throwable => None
    }
    resolved.getOrElse((None, None))

  /**
   * **派发即落账**（防断链片 1b）：所有派发腿（内置执行器腿、外部执行器腿、跨设备腿）
   * 共用这一个函数——两条腿各写一遍必然漂移，锚点解析口径也只有一处。
   *
   * 落 `delegateAddress`/`worktree` 与结构化解析出的 `branch`/`commit`
   * （`gitAnchorsAt`：台账显式声明优先 → 记录 → 座位 git 读数；禁猜，不推进
   * `lastEvidenceAt`），并追加与既有逐字相同的派发 note。
   *
   * 返回 `Left` = **看得见的失败**（台账条目不存在 / 写盘失败）：派发侧据此打 WARN 留痕，
   * 不再像片 1a 之前那样静默吞掉。
   */
  def recordDispatchSync(
    taskId: Option[String],
    delegateId: String,
    workspace: String,
    executor: String
  ): Either[String, Unit] =
    taskId match
      case None => Right(())
      case Some(tid) =>
        try
          val ledger = TaskLedgerStore.open()
          val existing = ledger.findSync(tid)
          val (gitBranch, gitCommit) = gitAnchorsAt(Option(workspace).filter(_.trim.nonEmpty), None)
          val branchOpt = existing.flatMap(_.branch).map(_.trim).filter(_.nonEmpty).orElse(gitBranch)
          val commitOpt = existing.flatMap(_.commit).map(_.trim).filter(_.nonEmpty).orElse(gitCommit)
          ledger.recordEvidenceSync(
            tid,
            delegateAddress = Some(s"delegate:$delegateId"),
            worktree = Option(workspace).filter(_.trim.nonEmpty),
            branch = branchOpt,
            commit = commitOpt
          ) match
            case Left(err) => Left(s"ledger entry '$tid' evidence write rejected: ${err.message}")
            case Right(_) =>
              ledger.appendNoteSync(
                tid,
                s"Delegate dispatched → $delegateId (executor=$executor, workspace=$workspace)",
                from = nebflow.core.project.TaskLedgerHistory.Origins.Nebula,
                actor = nebflow.core.project.TaskLedgerHistory.Actors.Nebula
              ) match
                case Left(err) => Left(s"ledger entry '$tid' dispatch note rejected: ${err.message}")
                case Right(_) => Right(())
        catch case e: Throwable => Left(s"dispatch ledger write failed for '$tid': ${e.getMessage}")

  /**
   * 终态交付的台账记账（`DelegateTerminal.onTerminalCleanup` verdictLine 邻位）：
   * `record.taskId` 定义时往台账 append 一条结算 note（复活注记读任务行
   * revivalCount——>0 即「经 N 次重启复活续作」）。台账条目已删 = notFound 吞 WARN
   * （既有清理序列的 fail-soft 纪律：记账绝不拖垮终态三清）。
   *
   * @param delivered **真实投递结果**（P0-2，2026-12-12 作者令：「结果已回投派发会话」
   *                  注记必须在结果真实投递成功后才可写入）。`false` ⇒ 注记写诚实的
   *                  「结果未回投派发会话（…）」，绝不无条件声称回投——本轮事故的台账
   *                  正是「注记说已回投、台账 state 仍 open」的自相矛盾。缺省 `true`
   *                  只为既有调用点/单测兼容；生产调用点由 BackoffSupervisor 显式传入
   *                  邮箱投递链的实测结果。
   */
  def ledgerSettlementNote(
    store: nebflow.core.SubAgentTaskStorePort,
    record: Option[DelegateRegistry.Record],
    delegateId: String,
    taskStatus: String,
    delivered: Boolean = true
  ): IO[Unit] =
    record.flatMap(_.taskId) match
      case None => IO.unit
      case Some(tid) =>
        store.findByTaskId(delegateId).attempt.flatMap {
          case Left(err) =>
            logger.warn(s"[ledger-reconcile] settlement-note task-row read failed for $delegateId: ${err.getMessage}")
          case Right(row) =>
            val revivalNote = row.flatMap(_.revivalCount).filter(_ > 0).map(n => s"，经 $n 次重启复活续作").getOrElse("")
            IO.blocking {
              val ledger = TaskLedgerStore.open()
              val wsOpt = record.flatMap(_.worktree).map(_.trim).filter(_.nonEmpty)
              // 防断链（阶段一残留片 1）：锚点不再恒硬编码「未取到」——台账既有值（主代理
              // 显式声明）优先，其次记录里的结构化分支，再次座位上的 git 读数；解析不出才留空。
              val existing = ledger.findSync(tid)
              val seat = record.flatMap { r =>
                wsOpt
                  .orElse(r.projectWorkspace.map(_.trim).filter(_.nonEmpty))
                  .orElse(Option(r.cwd).map(_.trim).filter(_.nonEmpty))
              }
              val (gitBranch, gitCommit) = gitAnchorsAt(seat, record.flatMap(_.branch))
              val branchOpt = existing.flatMap(_.branch).map(_.trim).filter(_.nonEmpty).orElse(gitBranch)
              val commitOpt = existing.flatMap(_.commit).map(_.trim).filter(_.nonEmpty).orElse(gitCommit)
              ledger.recordEvidenceSync(
                tid,
                delegateAddress = Some(s"delegate:$delegateId"),
                worktree = wsOpt,
                branch = branchOpt,
                commit = commitOpt
              )
              val anchorNote =
                if branchOpt.isEmpty && commitOpt.isEmpty then "（分支/提交锚点：未取到）"
                else
                  val bPart = branchOpt.getOrElse("未取到")
                  val cPart = commitOpt.map(_.take(12)).getOrElse("未取到")
                  s"（锚点：分支 $bPart / 提交 $cPart）"
              // 回投口径（P0-2）：只有真实投递成功才允许写「结果已回投派发会话」。
              val deliveryNote =
                if delivered then "结果已回投派发会话"
                else "结果未回投派发会话（终态事件未落到派发会话的持久邮箱；boot 对账按台账重建条目）"
              ledger.appendNoteSync(
                tid,
                s"delegate $delegateId 终态 $taskStatus（${record.map(_.title).getOrElse(delegateId)}）—— $deliveryNote$revivalNote$anchorNote",
                from = nebflow.core.project.TaskLedgerHistory.Origins.Nebula,
                actor = nebflow.core.project.TaskLedgerHistory.Actors.Nebula
              )
            }.attempt
              .flatMap {
                case Right(_) => IO.unit
                case Left(err) =>
                  logger.warn(s"[ledger-reconcile] settlement note failed for $delegateId (ledger entry '$tid'): $err")
              }
        }

  // ── 腿 3：boot 对账（假中断候选的逐条裁定）─────────────────────────────

  /**
   * 确认终态行的活动期重启旗摘除：取消墓碑及带 restart-loss 指纹的重启旗是
   * 跨 boot 的语义证据，必须保留；其他终态行的重启旗可摘除。
   *
   * 触发条件（逐条，任一不满足 ⇒ 零触碰）：
   *  - 登记条目在册；
   *  - 任务行在册且 status ∈ {completed, failed, cancelled}（**fail-close**：行缺失 /
   *    读失败 / 在飞 / `pending-recovery` 一律不清——`pending-recovery` 是等作者手动
   *    恢复的态，摘旗会让 [[DelegateRevival.eligibility]] 的 settled 闸拒绝手动恢复）。
   *
   * 挂接：boot sweep settle 腿（markInterruptedRecords 之前）——重启后对账一次，幂等。
   * 返回本拍实际摘除的条目数（测试/日志读数）。
   */
  def reconcileTerminalMarks(store: nebflow.core.SubAgentTaskStorePort): IO[Int] =
    IO.blocking(
      DelegateRegistry.list().filter(r => r.cancelRequestedAt.isDefined || r.restartInterruptedAt.isDefined)
    ).flatMap(_.traverse(r => clearIfTerminalRow(store, r)))
      .map(_.count(identity))
      .handleErrorWith(e =>
        logger.warn(s"[ledger-reconcile] terminal-mark reconcile failed (marks left as-is): ${e.getMessage}").as(0)
      )

  private def clearIfTerminalRow(store: nebflow.core.SubAgentTaskStorePort, rec: DelegateRegistry.Record): IO[Boolean] =
    store.findByTaskId(rec.id).attempt.flatMap {
      case Right(Some(t)) if TerminalTaskStatuses.contains(t.status) =>
        IO.blocking {
          // Cancellation and restart-loss are durable recovery semantics, not transient UI marks.
          val cancelOk = Right(())
          val restartLoss = t.lastError.exists(_.startsWith(RestartLossFingerprint))
          val restartOk =
            if rec.restartInterruptedAt.isDefined && !restartLoss then DelegateRegistry.clearRestartInterrupted(rec.id)
            else Right(())
          (cancelOk, restartOk)
        }.flatMap {
          case (Right(_), Right(_)) =>
            logger
              .info(s"[ledger-reconcile] '${rec.id}' terminal row '${t.status}' — tombstone/restart marks cleared")
              .as(true)
          case (c, r) =>
            logger
              .warn(s"[ledger-reconcile] terminal-mark clear failed for '${rec.id}': cancel=$c restart=$r")
              .as(false)
        }
      case Right(_) => IO.pure(false) // 在飞 / pending-recovery / 行缺失：fail-close 零触碰
      case Left(err) =>
        logger
          .warn(s"[ledger-reconcile] task-row read failed for '${rec.id}' (marks kept): ${err.getMessage}")
          .as(false)
    }

  /** boot sweep 收尾调用（markInterruptedRecords 之后）：旗先落、对账后收敛。 */
  def reconcileInterruptedRecords(store: nebflow.core.SubAgentTaskStorePort): IO[Report] =
    IO.blocking(
      DelegateRegistry
        .list()
        .filter(r => r.restartInterruptedAt.isDefined && !DelegateVisibility.settledOf(r))
    ).flatMap { candidates =>
      if candidates.isEmpty then IO.pure(Report())
      else
        logger.info(
          s"[ledger-reconcile] boot reconcile: ${candidates.size} restart-interrupted row(s) to adjudicate"
        ) *>
          candidates.traverse(c => adjudicateOne(store, c)).map { reports =>
            val merged = reports.foldLeft(Report())((a, b) =>
              Report(
                settledByLedger = a.settledByLedger ++ b.settledByLedger,
                settledByMerge = a.settledByMerge ++ b.settledByMerge,
                kept = a.kept ++ b.kept
              )
            )
            logger.info(s"[ledger-reconcile] boot reconcile done: ${merged.summary}")
            merged
          }
    }.handleErrorWith(e =>
      logger.warn(s"[ledger-reconcile] boot reconcile failed (flags left as-is): ${e.getMessage}").as(Report())
    )

  /** 单条假中断候选的裁定（逐条 fail-soft 不串扰）。 */
  private def adjudicateOne(store: nebflow.core.SubAgentTaskStorePort, rec: DelegateRegistry.Record): IO[Report] =
    (rec.taskId match
      case None => IO.pure(Report(kept = List(rec.id))) // 无台账关联——真中断待再派发
      case Some(tid) =>
        IO.blocking(TaskLedgerStore.open().findSync(tid)).flatMap {
          case Some(entry) if TaskLedgerStore.Status.isTerminal(entry.status) =>
            // 台账已裁定（completed=实际完成 / closed=撤单收口）⇒ 打断标记摘除
            // （阶段②：零归档写——可见性由状态派读面自行落窗）。
            clearInterruptMark(rec.id, reason = s"ledger entry '$tid' is ${entry.status}").as(
              Report(settledByLedger = List(rec.id))
            )
          case Some(_) =>
            // 台账 open：合并佐证裁定——分支已并入基分支 = 完成的最硬证据。
            if mergeEvidence(rec) then
              val note =
                s"delegate ${rec.id} 的面板行标「重启打断」，但分支 `${rec.branch.getOrElse("?")}` 已并入基分支——按合并事实收敛面板行（台账仍 open，请按需 complete）"
              IO.blocking(
                TaskLedgerStore
                  .open()
                  .appendNoteSync(
                    tid,
                    note,
                    from = nebflow.core.project.TaskLedgerHistory.Origins.Nebula,
                    actor = nebflow.core.project.TaskLedgerHistory.Actors.Nebula
                  )
              ).attempt
                .flatMap {
                  case Left(err) =>
                    logger.warn(s"[ledger-reconcile] merge-evidence note failed for '$tid': $err")
                  case Right(_) => IO.unit
                } *> clearInterruptMark(rec.id, reason = "branch merged into base").as(
                Report(settledByMerge = List(rec.id))
              )
            else IO.pure(Report(kept = List(rec.id))) // 真中断——旗保留
          case None =>
            // 台账条目已删：无裁定源——保守保留旗（不替作者猜）。
            IO.pure(Report(kept = List(rec.id)))
        }
    ).handleErrorWith(e =>
      logger
        .warn(s"[ledger-reconcile] adjudicate failed for '${rec.id}': ${e.getMessage}")
        .as(Report(kept = List(rec.id)))
    )

  /** 合并佐证：分支 ∧ 基分支 ∧ 工作区可解析 ∧ 分支已并入基分支（isAncestor）。 */
  private def mergeEvidence(rec: DelegateRegistry.Record): Boolean =
    (rec.branch, rec.baseBranch) match
      case (Some(branch), Some(baseBranch)) =>
        scala.util.Try(os.Path(rec.projectWorkspace.getOrElse(rec.cwd))).toOption.exists { ws =>
          GitWorktrees.isAncestor(ws, branch, baseBranch).contains(true)
        }
      case _ => false

end DelegateLedgerReconcile
