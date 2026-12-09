package nebflow.agent

import cats.effect.std.Semaphore
import cats.effect.{IO, Ref}
import cats.syntax.all.*
import io.circe.syntax.*
import io.circe.{Json, JsonObject}
import nebflow.actor.{ActorRef, ActorSystem, AgentCommand, AgentDef, AgentEvent, AgentKind}
import nebflow.core.delegate.{ChainStore, DelegateRegistry}
import nebflow.core.executor.ExecutorRegistry
import nebflow.core.node.NodeRunner
import nebflow.core.plugin.PluginRegistry
import nebflow.core.project.DelegateFlowHosts
import nebflow.core.{ResumeHandoff, SessionStore}
import nebflow.shared.{Defaults, NebflowLogger, SubAgentTask}

/**
 * DelegateRevival —— delegate 监督链**跨重启复活腿**（监督链自动恢复批 2026-10-22，
 * 作者令；设计 `docs/design/delegate-supervision-revival-design.zh-CN.md`）。
 *
 * == 关闭的缺口（监督链 L3 层）==
 * 进程内，`BackoffSupervisor.respawn` 用磁盘 transcript 做断点续跑（recovered
 * messages + continue nudge + 预算重挂）；但**引擎进程本身**重启后监督链随进程消亡，
 * `SubAgentStartupRecovery` 启动清扫只做收殓（running → failed + 父通知）——在飞
 * delegate 的工作被迫整段重派。而 delegate 的四件恢复现场盘上样样俱全：任务行
 * （SubAgentTaskStore）、地址簿记录（DelegateRegistry：cwd/worktree/branch/plugins）、
 * 会话转录（SessionStore）、工作产物（座位目录）。本对象把它们重新接起来：**同 id
 * 复活**（session 身份 = transcript 身份 = `delegate:<id>` 地址身份），从 checkpoint
 * 续跑，父会话最终收**续作结果**而非失败通知。
 *
 * == 分工边界（防双头管理，设计 §2.5）==
 *  - 本对象只是 `SubAgentStartupRecovery` sweep 的**复活腿**：资格不满足/预算耗尽/
 *    复活失败 → 调用方落既有收殓链（逐字不改）。无第二个 sweep、无新 watchdog。
 *  - `ProjectCrashRecovery`（flow-map 节点轨 L1/L2）零触碰。
 *  - 复活重建的监督链此后归 `BackoffSupervisor` 管（respawn/终态/停靠全链复用）。
 *
 * == 复活判据（设计 §2.2，全部满足才复活）==
 * kill-switch 开 ∧ source=delegate ∧ registry 记录在（内置执行器、未归档）∧ 座位目录
 * 在 ∧ 父会话在 ∧ 任务级预算（revivalCount < max）∧ 年龄预算 ∧ boot 级预算（调用方
 * 按 spawnedAt 新者优先截取）。
 *
 * == 复活动作（设计 §2.3，镜像 `BackoffSupervisor.respawn` 的跨进程版）==
 * 任务行先行翻 running（复活半途再崩 = 下一 boot 看到诚实的 running 行）→ spawn
 * 同 id 会话（`initialMessages = transcript`）→ registerAgent 活体回写 → 作用域图
 * 宿主重挂（fail-soft）→ 插件 best-effort 重挂（fail-open）→ nudge 注入 →
 * ChainStore `delegate-revival` 审计行。
 */
object DelegateRevival:

  private val logger = NebflowLogger.forName("nebflow.agent.delegate-revival")

  /** 复活依赖（GatewayMain boot 装配点传入；None = 复活腿整体旁路——测试/无载体场）。 */
  final case class Deps(
    /** 运行期依赖面（boot 装配点与 Mail/面板唤醒腿共用；窄端口 ⇒ core 侧可构造）。 */
    resources: nebflow.core.AgentRuntimePort,
    system: ActorSystem,
    /** 子会话 WS 事件面（boot 链 = wsHub broadcast；None = 静默）。 */
    wsSend: Option[Json => IO[Unit]]
  )

  /** 座位目录存在性（java 判——record.cwd 可能是任意历史串，构造失败 = 缺席）。 */
  private def seatExists(cwd: String): Boolean =
    try java.nio.file.Files.isDirectory(java.nio.file.Path.of(cwd))
    catch case _: Throwable => false

  /** 冻结保留期是否已过（**状态派生**：`frozenSince` 龄 vs `DelegateFreeze.retentionMs`）。 */
  private def frozenRetentionExpired(rec: nebflow.core.delegate.DelegateRegistry.Record): Boolean =
    rec.frozenSince.exists(ts => nebflow.core.delegate.DelegateFreeze.retentionExpired(ts))

  // ══════════════════════════════════════════════════════════════════════════
  // standby 分型（中断恢复批 2026-11-04 · 审计 D2；作者 11:27 裁定「链等待形态
  // 必须自动复活」）
  //
  // 缺陷：案A 批（2026-10-31，`f62a1795c`）新增的 standby 闸只读 `standbySince`，
  // 把「等自己下游链节点 / 等合并窗口」的**在飞编排态**与「纯待命等作者」混为一谈
  // （BB1 实证：22:41:49 申报正文自述「8 个兄弟节点在飞」，09:09:28 被该闸判死 →
  // 收殓 failed，而其链节点照常复活 ⇒ 归属真空）。
  //
  // 三分法（arch919 考古结论，带 sha 可直接核对）：9.19 所指 = annotated tag
  // `2026.9.19` → commit `249a83958`（恢复面与 `949ce9159` 逐字节一致）。
  //   - **能力退化：无**（复活/续跑机器 9.19 即有且今天仍在，`reviveImpl` 的
  //     `initialMessages = transcript` 腿是同一实现）；
  //   - **触发条件收紧：仅此一项**——standby 闸是 `f62a1795c` 新增的，9.19 的其他
  //     资格判据（`CrashRecoveryEnabled` / `ShutdownInterruptEnabled` 仍默认 true、
  //     并发仍 3）无一收紧；
  //   - 故本闸的误判 = 能力「看起来退化」的唯一成因，修它即恢复 9.19 语义。
  //
  // 判据（全部可从盘上机械求值；任一在场即「有未完成业务」⇒ 走复活腿）：
  //   ① 作用域图仍有**非终态节点**（`SessionResumption.openNodeCount`，读
  //      `<base>/.nebflow/flow-maps/<id>/flow-map.json`）——等自家链 = 在飞；
  //   ② **worktree 脏**（`GitWorktrees.dirtyPaths`，`git status --porcelain`）——手上
  //      有未提交的工作；
  //   ③ **分支领先基分支**（`git rev-list --count <base>..<branch>`）——有未合并交付
  //      提交（`record.branch` / `record.baseBranch` 均在 registry 上；集成走项目
  //      merger 的授权请求，未并提交 = 未完业务）。
  // 反向（纯待命等作者，语义保留）：以上全缺席 ⇒ 不复活（诚实 failed + 父通知，
  // Mail 可续）。
  //
  // 刻意**不用**「没交过 finish 报告」做 standby 分型判据：纯待命记录的申报槽正是
  // `reportStatus="standby"`（申报 standby 即写该槽），与在飞待命在这一维上不可分；
  // 该信号留给「failed 行复活」腿（见 `SubAgentStartupRecovery.isRestartLostRow`
  // 与 `markInterruptedRecords` 的 reportStatus 闸）。
  // ══════════════════════════════════════════════════════════════════════════

  /** standby 记录的**在飞旁证**读数（分型判据的载体；全零 = 纯待命等作者）。 */
  final case class StandbyEvidence(
    openChainNodes: Int,
    dirtyWorktreePaths: Int,
    unmergedCommits: Int
  ):

    /** 任一在场 = 有未完成业务（在飞）⇒ 可复活。 */
    def inFlight: Boolean =
      openChainNodes > 0 || dirtyWorktreePaths > 0 || unmergedCommits > 0

    /** 判词/日志读数（一行机械可核）。 */
    def describe: String =
      s"openChainNodes=$openChainNodes " +
        s"dirtyWorktreePaths=$dirtyWorktreePaths unmergedCommits=$unmergedCommits"

  end StandbyEvidence

  /** 记录座位根（作用域目录基座 = 项目工作区优先，回落 cwd；`SessionResumption` 同判）。 */
  private def scopeBaseOf(rec: DelegateRegistry.Record): String =
    rec.projectWorkspace.map(_.trim).filter(_.nonEmpty).getOrElse(rec.cwd)

  /**
   * Seat-unfinished reading: the seat's HEAD differs from the current round's
   * baseline head (round ledger `baseHeadSha`) — the same mechanical fact the
   * old branch/baseBranch pair carried, anchored on the round baseline instead
   * of an engine-assigned branch. Unreadable baseline/seat = 0.
   */
  private def unmergedCommitsOf(rec: DelegateRegistry.Record): Int =
    nebflow.core.delegate.DelegateRoundLedger.currentRound(rec.id).flatMap(_.baseHeadSha) match
      case Some(baseSha) =>
        try
          val p = os.Path(scopeBaseOf(rec))
          if !nebflow.core.GitWorktrees.isGitRepo(p) then 0
          else
            // 1 = seat HEAD moved off the round baseline (commits exist that the
            // round has not settled); 0 = still at baseline or unreadable.
            if nebflow.core.GitWorktrees.headSha(p).exists(_ != baseSha) then 1
            else 0
        catch case _: Throwable => 0
      case None => 0

  /** 作用域图非终态节点数（读盘，纯同步；缺图 = 0）。 */
  private def openNodesOf(rec: DelegateRegistry.Record): Int =
    try
      nebflow.core.delegate.SessionResumption.openNodeCount(
        nebflow.core.project.ScopeHandover.scopeDir(scopeBaseOf(rec), rec.id)
      )
    catch case _: Throwable => 0

  /** worktree 脏路径数（非 repo = 0）。 */
  private def dirtyPathsOf(rec: DelegateRegistry.Record): Int =
    try nebflow.core.GitWorktrees.dirtyPaths(os.Path(scopeBaseOf(rec))).map(_.size).getOrElse(0)
    catch case _: Throwable => 0

  /**
   * standby 分型读数（eligibility 只在 `standbySince` 在场且未冻结时调用）。
   * 读盘失败一律按**零旁证**处理（保守：宁可维护「纯待命不复活」旧语义，也不
   * 因读数故障把闲置会话批量炸醒）。
   */
  private def standbyTriage(rec: DelegateRegistry.Record): IO[StandbyEvidence] =
    IO.blocking {
      StandbyEvidence(
        openChainNodes = openNodesOf(rec),
        dirtyWorktreePaths = dirtyPathsOf(rec),
        unmergedCommits = unmergedCommitsOf(rec)
      )
    }.map { ev =>
      // 判词可查的决策回执（chain-wait vs author-wait 的两侧各一行）。
      if ev.inFlight then
        logger.info(
          s"[delegate-revival] standby triage for ${rec.id}: IN-FLIGHT (${ev.describe}) — " +
            "waiting on its own chain or holding unfinished work, revivable through the boot revival leg"
        )
      else
        logger.info(
          s"[delegate-revival] standby triage for ${rec.id}: AUTHOR-WAIT (${ev.describe}) — " +
            "zero unfinished business in flight, not revivable"
        )
      ev
    }.handleErrorWith(e =>
      logger
        .warn(
          s"[delegate-revival] standby triage read failed for ${rec.id} (treating as pure standby): ${e.getMessage}"
        )
        .as(StandbyEvidence(0, 0, 0))
    )

  /**
   * 一条孤儿的复活资格判读。None = 可复活；Some(reason) = 不可复活（落收殓链）。
   * boot 级预算（cap）由调用方按 spawnedAt 新者优先截取——不在本判据内。
   *
   * 闸序（自上而下，先命中先裁决）：kill-switch → 非 delegate 轨 → 外部执行器 →
   * **cancel 墓碑**（永不复活，压过一切）→ 已交付收尾报告（failed 行复活腿的
   * 「没交过 finish 报告」信号）→ 归档 → 座位 → 父会话 → 预算 → 年龄 → **纯待命**
   * （standby 分型见 [[standbyTriage]]：带在飞旁证者在本闸放行）。
   */
  def eligibility(sessionStore: SessionStore, task: SubAgentTask): IO[Option[String]] =
    if !Defaults.DelegateRevivalEnabled then IO.pure(Some("kill-switch off (nebflow.delegate.revival.enabled=false)"))
    else if task.source != "delegate" then
      IO.pure(Some(s"source=${task.source} (only delegate tasks revive; subtasks are cheap to re-dispatch)"))
    else
      IO.blocking(DelegateRegistry.find(task.taskId)).flatMap {
        case None => IO.pure(Some("no DelegateRegistry record — cannot rebuild the seat"))
        case Some(rec) =>
          // 阶段②：复活资格不再吃归档旗——改吃**状态派生收口读数**（轮次结算证据 ∨ 存量
          // 归档旗；见 [[nebflow.core.delegate.DelegateVisibility]]）。收口身份 = 无未完
          // 业务 ⇒ 不复活（不诈尸）；判据单点，四条行为腿同源。
          val settled = nebflow.core.delegate.DelegateVisibility.settledOf(rec)
          val budgetLeft = task.revivalCount.getOrElse(0) < Defaults.DelegateRevivalMaxPerTask
          val ageOk = java.lang.System.currentTimeMillis() - task.spawnedAt <= Defaults.DelegateRevivalMaxAgeMs
          // 错误冻结批（2026-11-01）：冻结记录 = **异常冻结待唤醒**——与 standby
          // （自愿待命、不复活）相反，冻结**正是**要复活的对象（同 id 续原上下文；
          // 冻结期的现场全在盘上）。冻结腿的年龄判据走冻结保留期
          // （`Defaults.DelegateFreezeRetentionDays`）而非在飞年龄预算——保留期内
          // 的冻结一律可复活（超保留期的由 `DelegateFreeze.dormantSweep` 留痕，
          // 状态派生收口读数在此拒绝）。
          val frozen = rec.frozenSince
          val ageBudget = frozen
            .map(_ => nebflow.core.delegate.DelegateFreeze.retentionMs)
            .filter(_ > 0L)
            .getOrElse(Defaults.DelegateRevivalMaxAgeMs)
          val ageOkFrozen = frozen.forall(ts => java.lang.System.currentTimeMillis() - ts <= ageBudget)
          // standby 分型（中断恢复批 2026-11-04）：只有「纯待命」才不可复活。
          val standbyGate = rec.standbySince.isDefined && frozen.isEmpty
          val evidenceIo = if standbyGate then standbyTriage(rec).map(Some(_)) else IO.pure(None)
          // failed 行复活腿（本批任务②）：「已交付收尾报告」的记录不再有未完成业务。
          val deliveredReport = rec.reportStatus.filter(s =>
            s == nebflow.core.delegate.DelegateRegistry.FinishValue ||
              s == nebflow.core.delegate.DelegateRegistry.MergeValue
          )
          evidenceIo.flatMap { evidenceOpt =>
            // 父会话在场判据 = [[SessionLiveness]] 记录面（索引 ∪ 盘上会话记录）。
            // 改前只读会话索引 ⇒ 父会话是 delegate 等后台会话时恒判「已不存在」，
            // 孤儿 delegate 被错误地拒绝复活（OWNER-GONE 误判修复批 2026-11-06 同因）。
            SessionLiveness.recordAlive(sessionStore, task.parentSessionId).map { parentExists =>
              if rec.executor != ExecutorRegistry.DefaultId then
                Some(
                  s"external executor '${rec.executor}' (boot revival is internal-executor only; use the Mail continuation leg)"
                )
              else if rec.cancelRequestedAt.isDefined then
                // R1 缝隙 C 修（七闸加一道）：取消墓碑在场 = 取消意图持久在案 ⇒
                // 永不复活——「行仍 running」不再能覆盖用户取消（实证僵尸
                // e25cd0c2/b5646a58 的机制封口；报告二 §1.3 硬验收）。
                // 墓碑压过一切（含本批新增的在飞旁证豁免）：人工 cancel/close 的
                // 永不复活（作者 2026-11-04 原话）。
                Some(
                  s"cancel tombstone present (cancelled by ${rec.cancelRequestedBy.getOrElse("?")} at ${rec.cancelRequestedAt.get}) — a cancelled delegate is never revived"
                )
              else if task.status == "failed" && deliveredReport.isDefined then
                // failed 行复活腿的排除面：收尾报告已交付的终态记录 = 活干完了，
                // 没有「未完成业务」可续（防「completed 报告 + failed 行」的
                // 自相矛盾状态被诈尸重跑）。
                Some(
                  s"closing report already delivered (reportStatus=${deliveredReport.get}) — not an unfinished delegate"
                )
              else if settled then
                Some(
                  "identity is settled by state-derived visibility (settled round or legacy archive evidence) — " +
                    "it has no unfinished business; dispatch a fresh delegate instead"
                )
              else if !seatExists(rec.cwd) then Some(s"seat directory missing: ${rec.cwd}")
              else if !parentExists then Some(s"parent session '${task.parentSessionId}' no longer exists")
              else if !budgetLeft then
                Some(
                  s"revival budget exhausted (${task.revivalCount.getOrElse(0)}/${Defaults.DelegateRevivalMaxPerTask})"
                )
              else if frozen.isEmpty && !ageOk then
                Some(
                  s"orphan older than revival age budget (${Defaults.DelegateRevivalMaxAgeMs}ms) — stale, salvage only"
                )
              else if !ageOkFrozen then
                Some(s"frozen longer than the freeze retention window (${ageBudget}ms) — salvage only")
              else if standbyGate && !evidenceOpt.exists(_.inFlight) then
                // 纯待命（等作者事件，手上零未完成业务）——语义逐字保留（案A 批
                // 2026-10-31）：不复活 ⇒ 落收殓链（failed + 父通知，诚实终态、绝不
                // completed 假终态）；Mail `delegate:<id>` 续聊腿照常可唤醒。
                Some(
                  "standby at engine restart — parked awaiting the author with NO unfinished business in flight " +
                    s"(${evidenceOpt.map(_.describe).getOrElse("no triage readout")}); not revivable " +
                    "(Mail the delegate continuation address to wake a fresh session)"
                )
              else None
            }
          }
      }

  /**
   * 复活一条孤儿（资格已由调用方判过）。返回 Left(reason) = spawn 链失败
   * （调用方落收殓链）；Right(()) = 已复活（行已翻 running、活体已注册、nudge 已注入）。
   */
  def revive(deps: Deps, task: SubAgentTask): IO[Either[String, Unit]] =
    reviveImpl(deps, task)
      .handleErrorWith(e =>
        logger
          .warn(s"[delegate-revival] revival errored for ${task.taskId}: ${e.getMessage}")
          .as(Left(s"revival error: ${e.getMessage}"))
      )

  /**
   * **运行期冻结唤醒腿**（错误冻结批 2026-11-01）：非 boot 场景（Mail
   * `delegate:<id>` 唤醒 / 面板「唤醒」按钮）下，冻结的记录在统一注册表里**没有
   * 活体 actor**（`childAlive=false` 的冻结 = 监督者已自停），旧续聊腿会起**新会话**
   * （`continueDelegate`）——那正是作者令「别丢上下文」要禁止的形态。本腿以
   * [[reviveImpl]] 的单条路径重建**同 id** 会话（transcript checkpoint 续跑），
   * 与 boot 复活腿共用全部 spawn/注册/插件/pending 处置，唯一增量 = 唤醒者指令
   * 拼在唤醒横幅之后（`instruction` 非空时）。
   *
   * 资格：记录在册 ∧ 带冻结线值（`frozenReason` 是本批词表）∧ 冻结龄未过保留期
   * （阶段②：状态派生的 `frozenSince` 龄判据；原「已归档」闸即该事实的存储式表达）。
   * 其余（非冻结记录 / 外部执行器 / 超保留期）⇒ Left(reason)，调用方落既有腿。
   *
   * @param instruction 唤醒者的一句指令（Mail 正文 / 面板输入框）；空 = 纯唤醒。
   */
  def wakeFrozen(
    deps: Deps,
    delegateId: String,
    instruction: String
  ): IO[Either[String, Unit]] =
    IO.blocking(DelegateRegistry.find(delegateId)).flatMap {
      case None => IO.pure(Left(s"No delegate instance '$delegateId' on record"))
      case Some(rec)
          if rec.frozenSince.isEmpty || !nebflow.core.delegate.DelegateFreeze.isFreezeWire(
            rec.frozenReason.getOrElse("")
          ) =>
        IO.pure(Left("record is not in the delegate-error frozen state"))
      case Some(rec) if frozenRetentionExpired(rec) =>
        IO.pure(
          Left(
            "frozen longer than the freeze retention window (state-derived from frozenSince — the retired archive " +
              "flag used to express this) — dispatch a fresh delegate instead"
          )
        )
      case Some(rec) if rec.executor != ExecutorRegistry.DefaultId =>
        IO.pure(Left(s"external executor '${rec.executor}' — use the Mail continuation leg"))
      case Some(rec) =>
        deps.resources.subAgentTaskStore.findByTaskId(delegateId).flatMap {
          case Some(task) => reviveImpl(deps, task, instruction).map(_.left.map(r => s"frozen wake failed: $r"))
          case None =>
            IO.pure(Left("no task-ledger row for the frozen delegate — cannot rebuild the execution window"))
        }
    }

  /**
   * spawn 链本体（镜像 `BackoffSupervisor.respawn` 的跨进程版；设计 §2.3 ①–⑨）。
   *
   * @param instruction 唤醒者指令（运行期唤醒腿传入；boot 复活腿恒空）——拼在唤醒
   *                    横幅之后成为本窗口的首条指令；空 = 纯「从冻结点继续」。
   */
  private def reviveImpl(deps: Deps, task: SubAgentTask, instruction: String = ""): IO[Either[String, Unit]] =
    deps.resources.executionProtection(task.taskId).flatMap {
      case nebflow.shared.ExecutionProtection.Unprotected =>
        nebflow.core.delegate.SessionStartLease
          .exclusive(task.taskId) {
            deps.resources.agentRegistry.get.flatMap { live =>
              live.get(task.taskId).fold(IO.pure(false))(record => deps.system.isAlive(record.ref.path)).flatMap {
                case true => IO.pure(Left("Session is already live; use its explicit wake or continuation entry"))
                case false =>
                  deps.resources.sessionStore.loadMessagesForSession(task.taskId).flatMap { transcript =>
                    nebflow.core.ResumeHandoff.recoverableAskHostOnly(task.taskId, transcript).flatMap { safe =>
                      val rollback = nebflow.core.ResumeHandoff.rollbackToCheckpoint(transcript)
                      if transcript.isEmpty || (!safe && rollback.verifiedMessages.isEmpty) then
                        IO.pure(
                          Left(
                            "Saved context or a tool outcome is unknown; review before retrying (RECOVERY_UNVERIFIED)"
                          )
                        )
                      else reviveAdmitted(deps, task, instruction)
                    }
                  }
              }
            }
          }
          .handleErrorWith(error => IO.pure(Left(s"Recovery could not safely start: ${error.getMessage}")))
      case _ =>
        IO.pure(Left("Protected or unknown execution requires exact-ref recovery; legacy revival is unavailable"))
    }

  private def reviveAdmitted(deps: Deps, task: SubAgentTask, instruction: String): IO[Either[String, Unit]] =
    IO.blocking(DelegateRegistry.find(task.taskId)).flatMap {
      case None => IO.pure(Left("no DelegateRegistry record — cannot rebuild the seat"))
      case Some(record) =>
        val now = java.lang.System.currentTimeMillis()
        val nextCount = task.revivalCount.getOrElse(0) + 1
        val parentSid = task.parentSessionId
        // 错误冻结批（2026-11-01）：本腿同时是**冻结唤醒腿**（冻结记录在 boot 后
        // 不 live ⇒ 同 id 续原上下文）。两形态共用 spawn 链，只有三处随 frozen 分叉：
        // nudge 文案（「从冻结点继续，已完成的不重做，别从头重规划」）、唤醒后清冻结
        // 槽（DelegateFreeze.onWoken）、ChainStore 审计行 kind（frozen-revived）。
        val frozen = record.frozenSince
        val frozenReason = record.frozenReason.getOrElse("")
        val frozenDetail = record.frozenDetail.getOrElse("")
        Ref.of[IO, IO[Unit]](IO.unit).flatMap { cleanup =>
          val admitted = Ref.unsafe[IO, Option[SubAgentTask]](None)
          val attempt = for
            // Re-read and verify the checkpoint before changing the task row or spawning.
            rawTranscript <- deps.resources.sessionStore.loadMessagesForSession(task.taskId)
            safe <- nebflow.core.ResumeHandoff.recoverableAskHostOnly(task.taskId, rawTranscript)
            rollback = nebflow.core.ResumeHandoff.rollbackToCheckpoint(rawTranscript)
            _ <- IO.raiseWhen(rawTranscript.isEmpty || (!safe && rollback.verifiedMessages.isEmpty))(
              new IllegalStateException("Saved context changed or a tool outcome is unknown (RECOVERY_UNVERIFIED)")
            )
            transcriptAndNotice <-
              if safe || !rollback.rolledBack then IO.pure((rawTranscript, instruction))
              else
                val rbNotice = nebflow.core.ResumeHandoff.formatCheckpointRollbackNotice(rollback)
                val mergedInstr = if instruction.trim.isEmpty then rbNotice else s"$rbNotice\n\n$instruction"
                deps.resources.sessionStore
                  .durableSwapMessages(task.taskId, rollback.verifiedMessages)
                  .as((rollback.verifiedMessages, mergedInstr))
            (transcript, effectiveInstruction) = transcriptAndNotice
            _ <-
              if task.runId.nonEmpty then
                deps.resources.subAgentTaskStore.resumeObserved(
                  task.copy(revivalCount = Some(nextCount), revivedAt = Some(now))
                )
              else deps.resources.subAgentTaskStore.markRevived(parentSid, task.taskId, nextCount, now)
            _ <- deps.resources.subAgentTaskStore.findByTaskId(task.taskId).flatMap(admitted.set)
            // ②b 断点台账（中断恢复批 2026-11-04 · V4/审计 D6）：把「已完成到哪」写成
            //    机器可读件（转录游标 + 已完成回合/工具回合 + 步骤摘要），随 nudge 交付
            //    ⇒ 复活后模型能机械区分「已完成/待做」，不重做已完成步骤的副作用。
            //    fail-soft：写失败只 WARN，复活照常（救命腿不被台账拖死）。
            checkpoint <- RevivalCheckpoint.write(task.taskId, transcript, nextCount, now)
            // ②c 续跑交接单（无感恢复批 2026-11-07）：断点处若停在工具调用中途，模型
            //    拿到的**是那次调用的结果**（tool_result），而不是一条系统提示——
            //    单点 = [[ResumeHandoff]]，本腿不自行拼注入文案。
            //    `legacyNudge` 逐字保留改前的提示文案：仅当没有工具边界（普通中断 /
            //    旧格式会话）时才注入它，行为与改前一字不差。
            handoff0 =
              val ckLine = checkpoint
                .map(f =>
                  s"\n\nCompleted-work checkpoint (machine-readable ledger `sessions/${task.taskId}/${RevivalCheckpoint.FileName}`): " +
                    s"${f.describe} — those steps must NOT be redone; resume at the first unfinished step."
                )
                .getOrElse("")
              val wakeInstr = if effectiveInstruction.trim.isEmpty then "" else s"\n\n$effectiveInstruction"
              ResumeHandoff.plan(
                transcript = transcript,
                cause = if frozen.isDefined then ResumeHandoff.Cause.Freeze else ResumeHandoff.Cause.EngineRestart,
                instruction = if effectiveInstruction.trim.isEmpty then "" else s"$effectiveInstruction$ckLine",
                legacyText = if frozen.isDefined then
                  val banner =
                    nebflow.core.delegate.DelegateFreeze.wakeBanner(task.taskId, frozenReason, frozenDetail)
                  if transcript.nonEmpty then
                    s"$banner\n\nYour work so far (${transcript.size} transcript messages) is loaded above — continue from there.$ckLine$wakeInstr"
                  else s"$banner\n\n${task.prompt}$wakeInstr"
                else if transcript.nonEmpty then
                  s"[system] The engine process restarted while your task was in flight. Your work so far (${transcript.size} transcript messages) is loaded below — continue the task from where you left off.$ckLine$wakeInstr"
                else s"${task.prompt}$wakeInstr"
              )
            handoff <- ResumeHandoff.resolveAskHost(task.taskId, handoff0)
            _ <- IO(
              ResumeHandoff.logPlan(
                task.taskId,
                handoff,
                if frozen.isDefined then ResumeHandoff.Cause.Freeze else ResumeHandoff.Cause.EngineRestart
              )
            )
            // ③ 父会话活引用（Mail 续聊腿 resolveContinuationParentRef 同款判读）；
            //    不 live = None ⇒ 终态走监督者 F2 队列兜底（notifyParentAndStop 的
            //    parentRef=None 分支，本批加持久投递腿）。
            parentRef <- resolveParentRef(deps.resources, parentSid)
            // ④ agentDef：全部内置 delegate 同一 entry（spawnKernel 同源，确定性重建）；
            //    插件 best-effort 重挂（fail-open——重挂失败绝不阻塞复活）。
            baseDef <- IO.blocking(
              nebflow.core.entity.BuiltinAgents
                .delegateEntry(nebflow.core.entity.BuiltinAgents.ExecutorName)
                .map(_.toAgentDef)
                .get
            )
            effectiveDef <- regrantPlugins(deps.resources, task.taskId, record, baseDef)
            childWsSend = nebflow.core.tools.DelegateTool.routeWsSendFor(
              task.taskId,
              Some(parentSid),
              deps.wsSend
            )
            params = NodeRunner.SpawnParams(
              agentDef = effectiveDef,
              resources = deps.resources,
              sessionId = task.taskId,
              sessionName = task.description,
              depth = 1, // 原 depth 不在盘上；深度预算从复活窗重起算（设计 §2.6）
              parentRef = parentRef,
              wsSend = childWsSend,
              projectRoot = Some(record.cwd),
              // 项目绑定批（2026-11-29）：复活腿复原同一绑定——否则工具路由门回落到
              // 「无绑定」的旧门，设备项目的六件调用立刻被拒（绑定 ≠ 一次性许可）。
              projectBinding = record.projectBinding,
              rootSessionId = parentSid, // 根归属以 parent 估计（registry 不存根 id，设计 §2.6）
              // **上下文到场**（错误冻结批 2026-11-01 · 作者令逐字「别丢上下文」）：
              // spawn 的 initialMessages 必须逐字节喂入复活前的 transcript——否则新
              // actor 以空历史起跑（日志 msgs=0），首个回合收尾的
              // `saveMessagesForSession(sid, newMessages)` 会把盘上的历史**整段覆盖**
              // 成「唤醒横幅 + 残留 1 条」= 唤醒即焚毁现场。冻结唤醒与 boot 复活同源。
              // 无感恢复批 2026-11-07：历史经 [[ResumeHandoff]] 交接（已配对消息零改；
              // 中段悬挂就地修补），断点处的工具调用结果由注入块承担。
              initialMessages = handoff.transcript
            )
            // ⑤ spawn 双件套（spawnWithPlugins 同点）+ 活体回写。
            subagentRef <- deps.resources.spawnAgentActor(deps.system, params)
            _ <- cleanup.update(previous => deps.system.stop(subagentRef).attempt.void *> previous)
            adapterRef <- deps.resources.spawnSupervisedAdapter(
              system = deps.system,
              params = params,
              childRef = subagentRef,
              childName = task.taskId,
              description = task.description,
              agentName = task.agentName,
              subagentId = task.taskId,
              parentSessionId = parentSid,
              initialPrompt = task.prompt,
              source = "delegate",
              extraMetadata = JsonObject("revivedBy" -> "startup-recovery".asJson),
              wsSend = Some(childWsSend)
            )
            _ <- cleanup.update(previous => deps.system.stop(adapterRef).attempt.void *> previous)
            _ <- NodeRunner.registerAgent(
              deps.resources,
              id = task.taskId,
              ref = subagentRef,
              kind = AgentKind.Delegate,
              rootSessionId = parentSid,
              parentRef = parentRef,
              startedAt = now,
              lastActivityMs = now,
              supervisorRef = Some(adapterRef),
              parentSessionId = parentSid
            )
            // ⑥ 作用域图宿主重挂（spawn 腿同点；fail-soft——delegate 本体不等宿主）。
            _ <- DelegateFlowHosts
              .mount(
                delegateId = task.taskId,
                project = record.project,
                baseWorkspace = record.projectWorkspace.getOrElse(record.cwd),
                engineCwd = record.cwd,
                system = deps.system,
                resources = deps.resources,
                wsSend = Some(childWsSend)
              )
              .handleErrorWith(e =>
                logger
                  .warn(
                    s"[delegate-revival] flow-host mount failed for ${task.taskId} (delegate continues without a scope map): ${e.getMessage}"
                  )
                  .as(None)
              )
            // ⑦ 预算重挂（respawn 同款——机制现值为 no-op，调用保结构同位，机制重挂时
            //    复活腿自动正确）。
            _ <- DelegateBudget.register(task.taskId)(adapterRef ! AgentEvent.Cancelled(task.taskId, "timeout"))
            // ⑧ ChainStore 审计行（delegate-spawn 行族同构；#1228 链视图数据源可见）。
            _ <- IO
              .blocking(
                ChainStore.appendSync(
                  ChainStore.keyFor(record.taskId, task.taskId),
                  if frozen.isDefined then "delegate-frozen-revived" else "delegate-revival",
                  Json.obj(
                    "action" -> "revived".asJson,
                    "delegateId" -> task.taskId.asJson,
                    "phase" -> (if frozen.isDefined then "frozen-wake" else "boot-recovery").asJson,
                    "revivalCount" -> nextCount.asJson,
                    "workspace" -> record.cwd.asJson,
                    "branch" -> record.branch.asJson,
                    "transcriptMessages" -> transcript.size.asJson,
                    // 断点读数随审计行落账（判词/审计可机械核对「复活到哪一步」）。
                    "checkpointCursor" -> checkpoint.map(_.cursor).getOrElse(transcript.size).asJson,
                    "completedTurns" -> checkpoint.map(_.completedTurns).getOrElse(0).asJson,
                    "completedToolRounds" -> checkpoint.map(_.completedToolRounds).getOrElse(0).asJson
                  )
                )
              )
              .handleErrorWith(e =>
                logger.warn(s"[delegate-revival] ChainStore row failed for ${task.taskId}: ${e.getMessage}").void
              )
            // ⑨ nudge 注入：转录非空 = checkpoint 续跑；空 = 原 prompt 重注（respawn
            //    fresh-start fallback 同款）。冻结腿（frozen 在场）：文案换成冻结唤醒
            //    横幅（原因在场、明确「已完成的不重做、别从头重规划」），并在注入之后
            //    清冻结槽 + 合并队列重排（[[DelegateFreeze.onWoken]]）——唤醒 = 冻结
            //    生命周期的唯一出口。
            // ⑨ 注入：**单点载荷**（[[ResumeHandoff.userInput]]）。断点停在工具调用中途时，
            //    模型收到的是那次调用的 tool_result（无感续跑）；否则逐字回落改前的提示文案。
            //    冻结腿（frozen 在场）注完之后清冻结槽 + 合并队列重排
            //    （[[DelegateFreeze.onWoken]]）——唤醒 = 冻结生命周期的唯一出口。
            _ <- subagentRef ! ResumeHandoff.userInput(handoff, replyTo = Some(adapterRef))
            _ <-
              if frozen.isDefined then
                nebflow.core.delegate.DelegateFreeze.onWoken(
                  deps.resources,
                  task.taskId,
                  if instruction.trim.isEmpty then "boot-revival" else "frozen-wake",
                  // 冻结状态两套真相批（2026-11-05）：复活腿同样要发状态变更帧——
                  // 会话复活了而面板还挂着「需唤醒」= 本轮报障的同一形态。
                  deps.wsSend
                )
              else IO.unit
            _ <- logger.info(
              s"[delegate-revival] revived ${task.taskId} (agent=${task.agentName}, revival #$nextCount, " +
                s"seat=${record.cwd}, transcript=${transcript.size} msgs, parentLive=${parentRef.isDefined}" +
                (if frozen.isDefined then s", FROZEN-WAKE reason=${frozenReason}" else "") + ") — " +
                "supervision chain rebuilt (BackoffSupervisor watching again)"
            )
          yield Right(())

          val failed = admitted.get
            .flatMap {
              case Some(row) if row.runId.nonEmpty =>
                deps.resources.subAgentTaskStore
                  .completeRun(
                    row.parentSessionId,
                    row.taskId,
                    row.runId.get,
                    "failed",
                    reason = Some("Revival startup failed; manual recovery required"),
                    incomplete = true,
                    notifyParent = false
                  )
                  .void
              case _ => IO.unit
            }
            .attempt
            .void *> cleanup.get.flatten.void
          attempt.onError { case _ => failed }.onCancel(failed)
        }

    }

  /**
   * 插件 best-effort 重挂：registry 记录的 plugins 集逐名 resolve → MCP 授予 +
   * builtin 工具并集 → effectiveDef。零分配/全失败 = 原 def（fail-open）。
   * 会话续命批（2026-11-03）：原位续腿（`nebflow.core.delegate.SessionResumption`）
   * 同点复用——`private[nebflow]` 跨包单点消费（`spawnBackground`/`resolveRoots`
   * 同款豁免先例：一个表达式一份拷贝，两份必漂移）。
   */
  private[nebflow] def regrantPlugins(
    resources: nebflow.core.AgentRuntimePort,
    sessionId: String,
    record: DelegateRegistry.Record,
    baseDef: AgentDef
  ): IO[AgentDef] =
    val names = record.plugins.getOrElse(Nil)
    if names.isEmpty then IO.pure(baseDef)
    else
      names
        .traverse(n => PluginRegistry.resolve(n).map(_.toOption))
        .flatMap { resolved =>
          val defs = resolved.flatten
          val missing = resolved.count(_.isEmpty)
          if missing > 0 then
            logger.warn(
              s"[delegate-revival] plugin re-grant: $missing of ${names.size} package(s) unresolvable for $sessionId (continuing without them)"
            )
          val mcpDefs = defs.filter(d => d.mcpServers.nonEmpty || d.engineTools.nonEmpty)
          val builtinTools = defs.flatMap(_.toolsExtension).distinct
          val grantIo: IO[Either[String, nebflow.core.plugin.PluginMcpManager.Grant]] =
            if mcpDefs.isEmpty then IO.pure(Right(nebflow.core.plugin.PluginMcpManager.Grant(Nil)))
            else resources.pluginMcp.acquire(sessionId, mcpDefs)
          grantIo
            .map {
              case Left(err) =>
                logger.warn(s"[delegate-revival] plugin MCP re-grant failed for $sessionId (continuing without): $err")
                baseDef
              case Right(grant) =>
                if grant.serverIds.isEmpty && builtinTools.isEmpty then baseDef
                else baseDef.copy(pluginMcpServers = grant.serverIds, pluginTools = builtinTools)
            }
            .handleErrorWith(e =>
              logger
                .warn(s"[delegate-revival] plugin re-grant error for $sessionId (continuing without): ${e.getMessage}")
                .as(baseDef)
            )
        }

    end if

  end regrantPlugins

  /** 父会话活引用（Mail 续聊腿同款判读：统一注册表现查——重启后一律视为不 live）。 */
  private def resolveParentRef(
    resources: nebflow.core.AgentRuntimePort,
    parentSessionId: String
  ): IO[Option[ActorRef[AgentCommand]]] =
    if parentSessionId.isEmpty then IO.pure(None)
    else resources.agentRegistry.get.map(_.get(parentSessionId).map(_.ref))

  /**
   * 慢段复活执行器（sweep 调用）：信号量并发护栏 + 逐条 fork 并发复活 + **join 收口**
   * （护栏管批内吞吐；收口保证 sweep 返回时 revived 报告读数精确、复活腿的
   * registerAgent 已落定——后续 boot 的活体清退不再与本 fork 竞态，设计 §2.2「报告
   * 如实」）。spawn 链失败的单条经 `salvage` 落既有收殓链（诚实终态化 + 父通知——
   * 绝不静默悬挂）。
   */
  def reviveAll(deps: Deps, tasks: List[SubAgentTask], salvage: SubAgentTask => IO[Unit]): IO[Ref[IO, List[String]]] =
    Ref.of[IO, List[String]](Nil).flatMap { revivedRef =>
      Semaphore[IO](math.max(1, Defaults.DelegateRevivalConcurrency)).flatMap { sem =>
        tasks
          .traverse { t =>
            (sem.permit
              .use(_ =>
                revive(deps, t).flatMap {
                  case Right(()) => revivedRef.update(_ :+ t.taskId)
                  case Left(reason) =>
                    logger.warn(
                      s"[delegate-revival] revival failed for ${t.taskId}: $reason — falling through to the salvage chain"
                    ) *> salvage(t)
                }
              ))
              .start
          }
          .flatMap(fibers => fibers.traverse_(_.join.void)) *> IO.pure(revivedRef)
      }
    }

end DelegateRevival
