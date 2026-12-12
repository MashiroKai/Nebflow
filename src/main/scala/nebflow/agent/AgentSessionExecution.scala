/* 从 AgentCore.scala 迁出(行为保持重构,2026-09-25)。 */
package nebflow.agent

import cats.effect.{IO, Ref}
import cats.syntax.all.*
import io.circe.syntax.*
import io.circe.{Json, JsonObject}
import nebflow.actor.*
import nebflow.actor.AgentCommand.*
import nebflow.agent.PromptSections.*
import nebflow.core.*
import nebflow.core.compact.*
import nebflow.core.hooks.*
import nebflow.core.project.{NodeRoles, ProjectRuntimeRegistry, ProjectStore}
import nebflow.core.tools.*
import nebflow.llm.kernel.KernelCallSites
import nebflow.llm.{Fallback, TurnBudgetExceeded}
import nebflow.neblink.core.*
import nebflow.shared.given
import nebflow.shared.{NebflowLogger, *}

import scala.concurrent.duration.*

private[agent] trait AgentSessionExecution extends AgentRegistryEmit with AgentStreamPipelines:

  protected val MaxDepth = 5

  private val LiveDiffThrottleMs = 1500L
  private val lastLiveDiffPushAt = new java.util.concurrent.ConcurrentHashMap[String, java.lang.Long]()

  private val ReadOnlyDiffSkipTools =
    Set("Read", "Glob", "Grep", "WebSearch", "WebFetch", "AskHost", "AskUserQuestion", "Mail")

  private def maybeEmitLiveDiffStats(
    sid: String,
    wsSend: Json => IO[Unit],
    calls: List[(ToolCall, ToolExecResult)]
  ): IO[Unit] =
    val hasMutating = calls.exists { case (c, r) => !r.isError && !ReadOnlyDiffSkipTools.contains(c.name) }
    if !hasMutating then IO.unit
    else
      IO.defer {
        val now = System.currentTimeMillis()
        val prev = Option(lastLiveDiffPushAt.get(sid)).map(_.longValue()).getOrElse(0L)
        if now - prev < LiveDiffThrottleMs then IO.unit
        else
          lastLiveDiffPushAt.put(sid, java.lang.Long.valueOf(now))
          IO.blocking(nebflow.core.delegate.DelegateRegistry.find(sid))
            .flatMap {
              case None => IO.unit
              case Some(rec) =>
                IO.blocking(nebflow.core.delegate.DelegateWorkReport.worktreeDiffStat(rec)).flatMap { diffOpt =>
                  val diffJson = diffOpt
                    .map(nebflow.core.delegate.DelegateCard.diffStatsJson)
                    .getOrElse(nebflow.core.delegate.DelegateCard.zeroDiffStatsJson)
                  val frame = nebflow.core.delegate.DelegateCard.statsUpdateFrame(diffStats = Some(diffJson))
                  wsSend(frame).handleErrorWith(_ => IO.unit)
                }
            }
            .handleErrorWith(_ => IO.unit)
            .start
            .void
      }

  // R1（wait-timeout-fix，2026-09-03）→ permission-landing 批 P1（2026-11-18 重派
  // 裁定「超时必到」）：R1 移除的是「用户**能答**时 5min 定时器抢先自动拒绝」；
  // 但「用户**答不了**」（目标会话不可达 / 卡从未渲染到任何窗口）时无界等待成了
  // 纯债务（现场：节点 WaitingForUser 40-60min、父链级联 Idle）。现口径 = 有界
  // 等待（AgentCore.awaitPermissionDecisionBounded，可配置
  // NEBFLOW_PERMISSION_WAIT_TIMEOUT_SEC，缺省 10min）：等待期内作答照常生效（R1
  // 保住的那半边），到期失败关闭（deny）+ 可读结论 + 精确撤卡（CloseRequest），
  // 不计入 #12 用户拒绝。Interrupt 仍是任何时刻的用户出口。

  // Nebula 专属工具的剥离语义已收口到 AgentCore.exclusiveToolsFor 单点
  // （2026-09-05 dream 准入例外：MemoryNote 对 dream 放开，动作面仍限修订）。
  // 消费点：buildAllowedToolSet 的 nebulaFiltered 与 AgentLibrary 保存侧 strip。

  protected def maybeAutoCompact(
    agentDef: AgentDef,
    resources: SharedResources,
    depth: Int,
    parentRef: Option[ActorRef[AgentCommand]],
    state: AgentState,
    replyTo: Option[ActorRef[AgentEvent]],
    processing: ProcessingFn
  )(using ctx: ActorContext[AgentCommand]): IO[Option[IO[Behavior[AgentCommand]]]] =
    // 刀一④（2026-10-28 无感压缩批）：返回类型 Option[IO] → IO[Option[IO]]——
    // 乒乓门状态（pingpong.enabled 热读 × 根会话谓词）必须在**触发决策点**已知，
    // 「门关 + 仅 ×0.9 预置线越阈」才能同步返回 None（派发原样续跑，§G1 逐字节
    // 不变）；若门读留在 forkOrLegacy 内部，窗口内的门关分支将无「拒绝」终值可用。
    if state.pendingCompaction.isDefined then IO.pure(None)
    else
      val config = CompactConfig()
      // ── P0-2（2026-08-22 Write-only 循环批）：满上下文硬截断前置 ──
      // 估算/上轮上报超 0.95×window 时，LLM 依赖的压缩路径（save turn 与
      // compact turn 都要带全量消息再调一次 LLM）数学上不可行。原
      // emergencyClean 保底挂在 circuitBreaker 之后且失败计数是内存态
      // （激活-失败-放弃循环中 actor 重建重置，circuitBreakerMax 永远攒不
      // 够）——满死锁下不可达。前置到一切回退条件之前：backoff 未满足也
      // 不能挡（否则 dispatch 裸奔超窗 LLM 调用，intake 后静默死）。
      // estimate 是 500/msg 粗估（可高估）——但正常路径早在 80% 阈值就触发
      // LLM 压缩，能走到 0.95 的只有「压缩持续失败/被卡」，正是 emergency
      // 的既定场景。
      val hardLimit = (state.contextWindow.toDouble * 0.95).toInt
      val reported = state.latestUsage.map(_.inputTokens).filter(_ > 0)
      val estimatedNow = TokenEstimator.estimate(state.messages)
      // Cooldown: emergencyClean keeps the last N messages — if those tails
      // alone still estimate above the limit, an unthrottled guard would
      // re-fire on every dispatch of the SAME turn chain (infinite loop,
      // found by the former SaveTurnGuardSpec P0-2). Re-checking is fine a minute later.
      val cooldownOk =
        System.currentTimeMillis() - state.lastCompactionFailureAt > EmergencyHardGuardCooldownMs
      if (reported.exists(_ > hardLimit) || estimatedNow > hardLimit) && cooldownOk then
        IO.pure(
          runEmergencyCompact(
            agentDef,
            resources,
            depth,
            parentRef,
            state,
            replyTo,
            processing,
            s"P0-2 hard-guard: estimated=$estimatedNow reported=${reported.getOrElse(0)} hardLimit=$hardLimit messages=${state.messages.size}"
          )
        )
      else
        val backoffOk =
          if state.compactionFailures == 0 then true
          else
            val elapsed = System.currentTimeMillis() - state.lastCompactionFailureAt
            val ok = config.isBackoffSatisfied(state.compactionFailures, elapsed)
            if !ok then
              logAgentEvent(
                agentDef,
                depth,
                state.sessionId,
                state.sessionName,
                "auto-compact-skipped",
                s"backoff=${config.backoffMs(state.compactionFailures)}ms elapsed=${elapsed}ms failures=${state.compactionFailures}"
              )
            ok
        if !backoffOk then IO.pure(None)
        else if state.compactionFailures >= config.circuitBreakerMax then
          if !config.emergencyAutoFallback then
            logAgentEvent(
              agentDef,
              depth,
              state.sessionId,
              state.sessionName,
              "auto-compact-skipped",
              s"circuitBreakerOpen failures=${state.compactionFailures} max=${config.circuitBreakerMax}"
            )
            IO.pure(None)
          else
            IO.pure(
              runEmergencyCompact(
                agentDef,
                resources,
                depth,
                parentRef,
                state,
                replyTo,
                processing,
                s"circuitBreakerOpen failures=${state.compactionFailures} messages=${state.messages.size}"
              )
            )
        else
          val inputTokensOpt = state.latestUsage.map(_.inputTokens)
          // Unified threshold: hardcoded, role-independent (CompactThreshold).
          // ctxthresh 批（2026-09-15 方案 A）：会话级 override 优先——有覆盖用覆盖
          // （window × r），无覆盖逐字走 CompactThreshold.threshold（口径②承重钉）。
          // 本处是**判定点唯一**（触发决策），上报表在 AgentActor / 下方 emit 点。
          val threshold = state.compactThresholdTokens
          // ── 刀一④（2026-10-28 无感压缩批）：fork 判据提前到阈值 ×0.9 预置 ──
          // 仅乒乓门开（根会话 × pingpong.enabled）的 fork 观测点提前；换入仍在
          // 轮边界（语义不变）。门关（谓词假/开关关）与 pp-fallback 老同步路径的
          // 触发阈值逐字不变。[0.9t, t] 窗口是给影子腿 fork 内重试（刀一②）与
          // 失败退避的时间余量，避免三连败后直接被 0.95 硬守卫逮住。
          val ppForkThreshold = PingpongConfig.forkPrePositionThreshold(threshold)
          def crossing(t: Int): Option[String] = inputTokensOpt match
            case Some(inputTokens) if inputTokens > 0 && inputTokens > t =>
              Some(s"inputTokens=$inputTokens threshold=$t")
            case _ =>
              val estimated = TokenEstimator.estimate(state.messages)
              if estimated > t then Some(s"estimated=$estimated threshold=$t (provider did not report inputTokens)")
              else None
          val legacyCrossing = crossing(threshold)
          val ppForkCrossing = crossing(ppForkThreshold)
          // ── 乒乓门（主会话无感上下文压缩一期，2026-10-09 spec §G1/§A3/§A4）──
          // 全部行为差异收在本门之后（spec §G1 零改动论证）。门状态在本判定点
          // 单次热读（刀一④上提，见函数头注）：
          //   影子在飞（含其 S 待换入窗）⇒ 布尔排队位（不堆叠）后照常续跑（§A4）；
          //     排队判据仍在**原阈值**（预置只挪 fork 观测点，第二拍复查语义不变）；
          //   影子失败退避窗（30s×2^n）⇒ 本派发跳过 fork，主腿照常服务（§E-1）；
          //   影子三连败（= circuitBreakerMax）⇒ 回落老同步路径一拍（§E-1），
          //     触发仍在原阈值（回落不预置——老同步路径语义零漂移）；
          //   门关（谓词假/开关关）⇒ 只有原阈值越阈才走 startDirectCompaction 逐字
          //     （×0.9 窗口内 ⇒ None，派发原样续跑）；门开 ⇒ 原阈值越阈或 ×0.9
          //     预置线越阈都 fork 影子，主腿照常续跑本派发。
          //   0.95 硬守卫与熔断应急在本函数上半段原样先行（乒乓不绕过最终安全网，§A2）。
          PingpongConfig.enabled.flatMap { switchOn =>
            val ppGateOpen = AgentPingpong.gateOpen(agentDef, depth, switchOn)
            val pp = state.pingpong
            if pp.shadowPending.isDefined then
              if legacyCrossing.isEmpty then IO.pure(None)
              else if pp.forkQueued then IO.pure(None)
              else
                logAgentEvent(
                  agentDef,
                  depth,
                  state.sessionId,
                  state.sessionName,
                  "auto-compact-trigger",
                  legacyCrossing.get
                )
                AgentPingpong.logQueued(agentDef, depth, state, legacyCrossing.get)
                IO.pure(
                  Some(
                    pipeLlmCall(agentDef, resources, depth, parentRef, state.withForkQueued(true), replyTo, processing)
                  )
                )
            else if legacyCrossing.isDefined && pp.ppFailures >= config.circuitBreakerMax then
              logAgentEvent(
                agentDef,
                depth,
                state.sessionId,
                state.sessionName,
                "auto-compact-trigger",
                legacyCrossing.get
              )
              IO.pure(
                Some(
                  IO(
                    logAgentEvent(
                      agentDef,
                      depth,
                      state.sessionId,
                      state.sessionName,
                      "pp-fallback",
                      s"failures=${pp.ppFailures}/${config.circuitBreakerMax} → legacy sync compaction (§E-1)"
                    )
                  ) *> startDirectCompaction(
                    agentDef,
                    resources,
                    depth,
                    parentRef,
                    state.withPpFailures(0, 0L),
                    replyTo,
                    processing,
                    "full"
                  )
                )
              )
            else if pp.ppFailures > 0 && !config.isBackoffSatisfied(
                pp.ppFailures,
                System.currentTimeMillis() - pp.lastPpFailureAt
              )
            then IO.pure(None)
            else if legacyCrossing.isDefined then
              // 原阈值越阈：门开 fork（观测行逐字）/ 门关老同步路径——两态都由
              // forkOrLegacyAuto 按 gateOpen 分流，观测行/路径与旧序列逐字。
              IO.pure(
                Some(
                  AgentPingpong.forkOrLegacyAuto(
                    agentDef,
                    resources,
                    depth,
                    parentRef,
                    state,
                    replyTo,
                    processing,
                    gateOpen = ppGateOpen,
                    triggerDetail = legacyCrossing.get,
                    prePosition = false
                  )
                )
              )
            else if ppGateOpen && ppForkCrossing.isDefined then
              // 刀一④核心面：门开 + 仅 ×0.9 预置线越阈（原阈值未到）⇒ 预 fork
              // 影子（C₀ 含当前全量；换入仍只在轮边界）。门关到不了这里（上方
              // legacyCrossing 空且本分支有 ppGateOpen 闸）⇒ None = §G1 零漂移。
              IO.pure(
                Some(
                  AgentPingpong.forkOrLegacyAuto(
                    agentDef,
                    resources,
                    depth,
                    parentRef,
                    state,
                    replyTo,
                    processing,
                    gateOpen = true,
                    triggerDetail = ppForkCrossing.get,
                    prePosition = true
                  )
                )
              )
            else IO.pure(None)
            end if
          }
        end if

      end if

  /**
   * Emergency fallback: non-LLM rule-based compaction (extracted 2026-08-22
   * Write-only loop batch). Strips tool results, removes old tool-result
   * pairs, truncates to last N. Two callers:
   *   - P0-2 hard guard: estimated/reported tokens > 0.95×contextWindow — the
   *     LLM-dependent compaction paths are mathematically infeasible there
   *     (both stages resend the full history; the saturated-window call dies
   *     silently after intake — the a5431750 deadlock).
   *   - circuitBreaker open (original behavior, unchanged).
   * withLatestUsage(None) is load-bearing for P0-2: a stale over-limit
   * reported usage would re-trigger the guard right after truncation.
   */
  /**
   * P0-2 hard-guard cooldown: minimum spacing between emergencyClean runs
   * for the SAME session (guards against re-fire loops when the retained
   * tail alone still estimates above 0.95×window).
   */
  protected val EmergencyHardGuardCooldownMs: Long = 60_000L

  protected def runEmergencyCompact(
    agentDef: AgentDef,
    resources: SharedResources,
    depth: Int,
    parentRef: Option[ActorRef[AgentCommand]],
    state: AgentState,
    replyTo: Option[ActorRef[AgentEvent]],
    processing: ProcessingFn,
    reason: String
  )(using ctx: ActorContext[AgentCommand]): Option[IO[Behavior[AgentCommand]]] =
    val config = CompactConfig()
    logAgentEvent(agentDef, depth, state.sessionId, state.sessionName, "emergency-compact-trigger", reason)
    val (cleaned, desc) = CompactUtils.emergencyClean(state.messages, config.emergencyKeepMessages)
    val emergencyState = state
      .withMessages(cleaned)
      .withCompactionFailures(0)
      .withLatestUsage(None)
      // Timestamp doubles as the P0-2 hard-guard cooldown anchor (compaction
      // failures are reset to 0 above, so the backoff reader is unaffected).
      .withLastCompactionFailureAt(System.currentTimeMillis())
    Some(for
      _ <- ctx.forkTurn(
        emitStreamIO(
          state.wsSend,
          // 刀二（2026-10-28 彻底零痕迹批）：emergency=true —— 0.95 硬守卫真清
          // 上下文（数据有损）是唯一保留的可见例外（安全阀），前端据 flag 渲卡。
          AgentStreamEvent.CompactComplete(state.messages.size, cleaned.size, emergency = true),
          isSubagent = depth > 0,
          state.sessionId
        ).handleErrorWith(_ => IO.unit)
      )
      _ <- state.sessionId.fold(IO.unit)(sid =>
        ctx.forkTurn(
          resources.historyArchiver
            .archiveCompaction(
              sessionId = sid,
              sessionName = state.sessionName,
              agentName = agentDef.name,
              before = state.messages,
              after = cleaned,
              mode = "emergency",
              extra = Map("description" -> desc, "reason" -> reason)
            )
            .void
            .handleErrorWith(_ => IO.unit)
        )
      )
      result <- pipeLlmCall(agentDef, resources, depth, parentRef, emergencyState, replyTo, processing)
    yield result)

  end runEmergencyCompact

  /**
   * B5: whether this depth-1 agent is a team lead — a registered Manager
   * session, or name-based lead of any defined team (covers fork/temporary
   * sessions, same fallback as the retired MailTool root-access gate).
   * Non-lead depth-1 agents compact with the Worker profile instead of Manager.
   *
   * 团队功能删除批（team-feature-deletion-20261104）阶段 3：两条判据（团队会话
   * 登记表的 managerMap / `EntityLoader.listTeams` 的 lead 名匹配）随团队面一并
   * 退役 ⇒ **恒 false**（团队 Manager 概念不存在，depth-1 一律走 Worker 档）。
   */
  protected def isTeamLeadForCompaction(agentDef: AgentDef, sessionId: Option[String]): IO[Boolean] =
    IO.pure(false)

  /**
   * Team Manager task tool gating (2026-08-25): is this session the lead
   * (Manager) of its team? Strict registry lookup only — the team session
   * registry's managerMap was populated at mount by the tree actor
   * (agentName == teamDef.lead). NO nameIsLead fallback (unlike
   * isTeamLeadForCompaction): a team MEMBER whose agent name happens to match
   * some other team's lead must not receive the owner toolset (U2).
   *
   * 团队功能删除批阶段 3：团队 Manager 概念随团队面退役 ⇒ **恒 false**
   * （owner 工具集不再有团队维度；U2 的「成员不得拿 owner 工具集」由「无人拿到」
   * 这一更严的结果覆盖）。
   */
  protected def isTeamLeadStatus(agentDef: AgentDef, sessionId: Option[String]): IO[Boolean] =
    IO.pure(false)

  private[agent] def startDirectCompaction(
    agentDef: AgentDef,
    resources: SharedResources,
    depth: Int,
    parentRef: Option[ActorRef[AgentCommand]],
    state: AgentState,
    replyTo: Option[ActorRef[AgentEvent]],
    processing: ProcessingFn,
    mode: String,
    resumeAfterCompact: Boolean = true,
    postCompactInstruction: Option[String] = None
  )(using ctx: ActorContext[AgentCommand]): IO[Behavior[AgentCommand]] =
    for
      // B5: depth 1 must distinguish lead (Manager profile) from members
      // (Worker profile). Depths 0 / 2+ don't need the lookup.
      isLead <- if depth == 1 then isTeamLeadForCompaction(agentDef, state.sessionId) else IO.pure(false)
      profile = CompactionProfile.fromDepth(depth, isLead)
      memoryExtractor =
        if profile == CompactionProfile.Root then
          Some { (msgs: List[Message], sid: Option[String]) =>
            val turn = nebflow.llm.memory.SmallLlmMemoryExtractor.fromRegistry(
              resources.providerRegistry,
              sid,
              Some(agentDef.name)
            )
            nebflow.llm.memory.SmallLlmMemoryExtractor.extract(PathUtil.dataRoot, msgs, sid, turn)
          }
        else None
      hook = PreCompactionHooks.forProfile(profile, memoryExtractor)

      // ── 1. Role-based pre-compaction extraction (fire-and-forget, non-blocking) ──
      preHookIO = hook
        .run(state.messages, agentDef.name, state.sessionId, None)
        .handleErrorWith(e =>
          // 2026-09-10 死日志修复：去掉外层 IO(...)（内层 IO 永不执行）。
          lifecycleLog.warn(s"Pre-compaction hook failed for ${agentDef.name}: ${e.getMessage}").void
        )

      // ── 2. Single-stage compaction ──
      //    Memory maintenance is OUT of the compaction round (2026-08-31
      //    redesign): compaction only compresses. Every agent goes straight
      //    to the Compact turn (tools disabled, text-only summary).
      jobId = s"compact-${java.util.UUID.randomUUID().toString.take(8)}"
      reminder = CompactService.buildCompactReminder(depth, isLead, state.sessionId)
      pending = CompactionJob(jobId, mode, None, replyTo, resumeAfterCompact, postCompactInstruction)
      // #38 Layer B (2026-09-01): compact 轮输入先剔除超大 ToolResult（落盘
      // 已有或在此补盘）——压缩轮只需全文概貌 + 路径引用，不需要大结果本体。
      // 此前 compact turn 跳过 FastMicroCompact/TTL 携带全量历史，历史超
      // provider 上限时拒绝 → 失败冷却刷新 → 永久死锁（qa-backend 失能根因之二）。
      // 本层只改喂给压缩轮的输入；产物形态原为「summary 替换历史」，2026-09-07
      // 尾部保真批起改为「summary + 尾部 N 轮原样保留」（见 FullCompact.preservedTail
      // 与 CompactConfig.preservedRounds）。
      compactionInput <- CompactUtils.prepareCompactionInput(
        state.messages,
        state.sessionId.getOrElse("default")
      )
      firstState = state
        .withPendingCompaction(Some(pending))
        // P0-1：摘要相位 thinking-only 的重试计数按**作业**归零（每次压缩从 0 计）。
        .withCompactionTextRetries(0)
        .withMessages(compactionInput :+ reminder)
      // F3 (2026-08-30, compact-injection-shield G3): audit snapshot of the
      // queues held back during the compaction window. Paired with the
      // "queues-injected-after-compaction" log emitted by the completion
      // handler — window-start counts vs injected+remaining counts prove
      // zero loss across the window.
      _ <- IO(
        logAgentEvent(
          agentDef,
          depth,
          state.sessionId,
          state.sessionName,
          "compaction-window-start",
          s"phase=Compact imm=${state.execution.pendingImmediateInputs.size} " +
            s"user=${state.execution.pendingUserInputs.size} events=${state.execution.pendingEvents.size}"
        )
      )
      _ <- ctx.forkTurn(preHookIO)
      _ <- ctx.forkTurn(
        emitStreamIO(
          state.wsSend,
          AgentStreamEvent.CompactStart(
            mode,
            state.latestUsage.map(_.inputTokens),
            Some(state.compactThresholdTokens)
          ),
          isSubagent = depth > 0,
          state.sessionId
        ).handleErrorWith(_ => IO.unit)
      )
      result <- pipeLlmCall(agentDef, resources, depth, parentRef, firstState, replyTo, processing)
    yield result

    end for

  end startDirectCompaction

  // ============================================================
  // Reminder refactor (2026-08-20, user ruling — audit
  // system-reminder audit 设计件):
  // time/tasks injection gating + tasks delta state.
  // ============================================================

  /**
   * 时间锚注入闸（时间感知修复批，作者指令 2026-11-05 18:48「修复你的时间感知问题」）。
   *
   * 旧形态 = `TimeReminderMinGapMs`（1 小时）+ `lastTimeReminderMs`：只有**真人轮**
   * 无条件注入，system-event 轮（Mail / 节点消息 / 定时任务 / 外部事件 / 后台作业通知）
   * 最多每小时一次 ⇒ 交给模型的新输入可能**完全不带「现在」**，或带一个最多 59 分钟前
   * 的旧锚。这正是「10 天前的提交被说成两年」那类系统性误判的入口：模型没有可信锚就
   * 只能猜。
   *
   * 现行判据（时钟简化批，作者令 2026-11-06 22:26/22:29）= **只随真用户轮**
   * （`isRealUserTurn`：source=None 的真人输入）注入（[[SystemReminders.collectAllIO]]
   * 内的 `isRealUserTurn` 闸）——Mail / 节点消息 / 定时任务 / 外部事件驱动的
   * system-event 轮与工具往返轮**零时钟**（「永不主动注入」）。
   *
   * 请求级锚已**整体退役**（原 `LlmRequest.systemDynamic = TimeAnchor.block()`，
   * 2026-11-05 批引入）：空转/pingpong 轮被每请求时钟反复叫醒、无法收轮是本批病根
   * （多租户 delegate 实证）。全仓唯一注入面 = 真用户轮的持久化时钟行
   * （[[nebflow.shared.TimeAnchor.userLine]]，append-only 进历史）。
   */

  /**
   * Previous turn's task lines (id -> "#id [status] subject") for delta
   * detection. Actor-local by design: one AgentActor serves one session, and
   * a restart/compaction (lifecycle) resets it back to a full render.
   */
  @volatile private var lastTaskLines: Map[String, String] = Map.empty

  private val TaskLineRegex = """^\s*#(\d+)\s+(.+)$""".r

  /**
   * Extract "#id ..." task lines from a renderForPrompt output (headers and
   * fold lines don't match and are ignored).
   */
  private def parseTaskLines(rendered: String): Map[String, String] =
    rendered.linesIterator.collect { case TaskLineRegex(id, rest) =>
      id -> s"#$id $rest".trim
    }.toMap

  /** Full / delta / unchanged task text for this turn's reminder. */
  private def renderTasksForTurn(
    resources: SharedResources,
    sessionId: String,
    lifecycleReset: Boolean
  ): IO[String] =
    resources.taskStore.renderForPrompt(sessionId).map { full =>
      val current = parseTaskLines(full)
      val text =
        if full.isEmpty then
          // Active set became empty — announce the clearing once, then stay quiet.
          if lastTaskLines.nonEmpty then "All tasks done — the task list is now empty."
          else ""
        else if lifecycleReset || lastTaskLines.isEmpty then full
        else if current == lastTaskLines then s"Tasks unchanged (${current.size} active)."
        else renderTaskDelta(lastTaskLines, current)
      lastTaskLines = current
      text
    }

  /** "+ added / ~ changed / - removed" lines against the previous turn. */
  private def renderTaskDelta(oldMap: Map[String, String], newMap: Map[String, String]): String =
    val byId = (k: String) => k.toIntOption.getOrElse(Int.MaxValue)
    val added = newMap.keySet.diff(oldMap.keySet).toList.sortBy(byId)
    val removed = oldMap.keySet.diff(newMap.keySet).toList.sortBy(byId)
    val changed = newMap.collect { case (k, v) if oldMap.get(k).exists(_ != v) => k }.toList.sortBy(byId)
    val sb = new StringBuilder
    sb.append(s"## Task changes (${newMap.size} active)\n")
    added.foreach(id => sb.append(s"+ ${newMap(id)}\n"))
    changed.foreach(id => sb.append(s"~ ${newMap(id)}\n"))
    removed.foreach(id => sb.append(s"- ${oldMap(id)}\n"))
    sb.toString

  /**
   * Devices delta: "+ entry" for new devices, "- entry" for gone ones.
   * Falls back to the full block when only ordering/hints changed (entries
   * identical) so the agent still gets a coherent picture.
   */
  private def devicesDeltaLines(oldInfo: String, newInfo: String): String =
    def entries(s: String): Vector[String] =
      s.split("[;\n]").map(_.trim).filter(_.nonEmpty).toVector
    val oldE = entries(oldInfo)
    val newE = entries(newInfo)
    val added = newE.filterNot(oldE.contains)
    val removed = oldE.filterNot(newE.contains)
    if added.isEmpty && removed.isEmpty then newInfo
    else (added.map("+" + _) ++ removed.map("-" + _)).mkString("\n")

  protected def pipeLlmCall(
    agentDef: AgentDef,
    resources: SharedResources,
    depth: Int,
    parentRef: Option[ActorRef[AgentCommand]],
    state: AgentState,
    replyTo: Option[ActorRef[AgentEvent]],
    processing: ProcessingFn
  )(using ctx: ActorContext[AgentCommand]): IO[Behavior[AgentCommand]] =
    // 刀一④：maybeAutoCompact 现为 IO[Option[IO]]（门状态热读上提）——None 仍
    // 逐字落回本派发体（FastMicroCompact/ContextRefresher 等零漂移）。
    val protectedHandle = state.sessionId.flatMap(resources.protectedExecutions.get)
    val slotPinIO: IO[Option[nebflow.core.SlotModelPin]] =
      val mode = nebflow.core.delegate.DelegateRegistry.rawModeOf(state.sessionId)
      val slot = nebflow.core.ModelRoles.slotOfSessionId(state.sessionId, mode)
      val currentRunId = state.slotModelPin.filter(_ => state.slotModelRunActive).map(_.runId)
      def resolve(slotName: String): IO[Option[nebflow.core.SlotModelPin]] =
        AgentSessionExecution.resolveFreshSlotPin(resources.providerRegistry, state.sessionId, mode, slotName)
      state.slotModelPin.filter(p => state.slotModelRunActive && state.sessionId.contains(p.runId)) match
        case Some(pin) => IO.pure(Some(pin))
        case None if state.slotModelRunActive => IO.pure(None)
        case None =>
          slot.fold(IO.pure(Option.empty[nebflow.core.SlotModelPin])) { slotName =>
            state.sessionId.flatTraverse(id => resources.sessionStore.readSlotModelPin(id)).flatMap {
              case Some(pin) if pin.slot == slotName && pin.running && currentRunId.contains(pin.runId) =>
                IO.pure(Some(pin))
              case Some(pin) if pin.slot == slotName && pin.running && currentRunId.isEmpty => IO.pure(Some(pin))
              case _ => resolve(slotName)
            }
          }
    val admission = protectedHandle.traverse_ { handle =>
      ProtectedAgentExecution.validate(handle) *>
        IO.raiseWhen(!state.sessionId.exists(resources.protectedRunners.contains))(
          new IllegalStateException("protected-runner-unavailable")
        ) *> IO.raiseWhen(
          state.pendingCompaction.nonEmpty || state.askMode.nonEmpty ||
            state.session.sessionDevice.nonEmpty || state.isDispatcher || state.isFlowNode
        )(
          new IllegalStateException("unsupported-execution-boundary")
        )
    }
    (admission *> slotPinIO.flatMap { pin =>
      val runState = state.copy(slotModelPin = pin, slotModelRunActive = true)
      pin.traverse_(p => resources.sessionStore.writeSlotModelPin(p.runId, Some(p))).as(runState)
    }).flatMap { runState =>
      val compact = maybeAutoCompact(agentDef, resources, depth, parentRef, runState, replyTo, processing).flatMap {
        case Some(_) if protectedHandle.nonEmpty =>
          IO.raiseError(new IllegalStateException("unsupported-compaction-boundary"))
        case result => IO.pure(result)
      }
      compact.flatMap {
        case Some(ioBehavior) => ioBehavior
        case None =>
          // 动态工具装载开关快照（browser-tools-wire-grant 批 2026-12-02）：本请求
          // 装配内两处工具计划评估共用一次读盘——键 `dynload.*`（默认全 true：
          // 静态授予上 wire + 通告护栏 + 腿能力闸；全 false = 旧 ExecutionGate 行为）。
          val dynCfg = nebflow.core.DynamicToolLoadConfig.snapshot()
          // Phase-aware compaction: Compact turn disables tools (existing behavior).
          val isCompactTurn = runState.pendingCompaction.exists(_.phase == CompactionPhase.Compact)
          val isAskTurn = runState.askMode.isDefined
          val isSubagent = depth > 0
          val sessionIdOpt = runState.sessionId
          // Track the first model that failed (for modelChanged notification)
          val firstFailedModel: cats.effect.Ref[IO, Option[String]] = cats.effect.Ref.unsafe(None)
          val onAttemptCb: FallbackAttempt => IO[Unit] = attempt =>
            // Record the first failed model for modelChanged comparison
            firstFailedModel.get.flatMap {
              case None => firstFailedModel.set(Some(s"${attempt.providerId}/${attempt.model}"))
              case _ => IO.unit
            } *> {
              val msg = attempt.message.getOrElse(s"${attempt.providerId}/${attempt.model} failed, retrying...")
              state.wsSend(AgentStreamEvent.RetryStatus(msg).toJson(ctx.self.path.name, isSubagent, sessionIdOpt))
            }
          // ── pi-logic 接线点 1/2（轮 A 织入，PiLoopWiring）：TurnNumber 序域取号 +
          //     run 边界判定（ledger.runKey ≠ loopTurnKey ⇒ 新 run ⇒ RunStarted 审计行 +
          //     KernelEvent 影子 + 账本推进）+ 轮起点审计行。全部纯增日志面——帧/消息流零改动。──
          val turnId = PiLoopWiring.nextTurnNumber(state.currentTurnId).value
          val piBoundary = PiLoopWiring.runBoundary(state.pilogicLedger, state.loopTurnKey, turnId)
          val piBridge =
            PiLoopWiring.bridge(state, if piBoundary.fresh then piBoundary.ledger else state.pilogicLedger)((ev, d) =>
              logAgentEvent(agentDef, depth, state.sessionId, state.sessionName, ev, d)
            )
          val piLedger =
            if piBoundary.fresh then piBridge.runStart(piBoundary.ledger) // RunStarted 行+run-started KernelEvent
            else state.pilogicLedger
          piBridge.turnStart(turnId)
          // 方案 B（审计 20260903）：当轮 LLM 请求关联 id——生成于派发前，同时
          // 传给 LlmLogWriter（router JSONL 的 request_id）并附入 ConsumeResult
          // （工具执行轮经 ToolContext.requestId 流入 tools JSONL），两类日志
          // 精确对齐。Retry 重跑同一 ConsumeResult 时 id 不变（同一 LLM 响应）。
          val llmRequestId = java.util.UUID.randomUUID().toString
          // Compact/ask turns skip FastMicroCompact: the agent needs the full
          // history for the summary. #38 Layer B (2026-09-01): oversized
          // ToolResults are stripped BEFORE this point (startDirectCompaction
          // runs prepareCompactionInput) — the compact input carries overview +
          // persisted-path references, not the giant bodies, so this skip no
          // longer risks a provider rejection on multi-MB histories.
          val microResult =
            if isCompactTurn || isAskTurn || protectedHandle.nonEmpty then None else FastMicroCompact(runState.messages)
          val stateForLlm = microResult match
            case Some(compacted) =>
              logAgentEvent(
                agentDef,
                depth,
                runState.sessionId,
                runState.sessionName,
                "fast-micro-compact",
                s"before=${runState.messages.size} after=${compacted.size}"
              )
              runState.copy(execution = runState.execution.copy(messages = compacted)).withCurrentTurnId(turnId)
            case None => runState.withCurrentTurnId(turnId)
          val runStateForRequest = stateForLlm.copy(slotModelPin = runState.slotModelPin)
          // Synchronous context preparation (fast: file reads with mtime cache)
          val contextIo = for
            botRecordOpt <- BotIdentityResolver.resolveForSession(stateForLlm.sessionId, resources.sessionStore)
            ownerBotRecordOpt <-
              if botRecordOpt.isDefined then IO.pure(None)
              else
                BotIdentityResolver.resolveOwnerBotForSubagent(
                  stateForLlm.sessionId,
                  resources.agentRegistry,
                  resources.sessionStore
                )
            isTempSession <- BotIdentityResolver.isTempSession(stateForLlm.sessionId, resources.sessionStore)
            tools =
              if isCompactTurn then Some(Nil)
              else
                buildToolList(
                  agentDef,
                  depth,
                  runState.isFlowNode,
                  projectBoardSession = runState.isDispatcher || runState.flowNodeId.isDefined,
                  flowNodeSession = runState.flowNodeId.isDefined,
                  flowNodeRole = runState.session.flowNodeRole,
                  isDispatcher = runState.isDispatcher,
                  delegateSession = nebflow.core.delegate.DelegateSessions.isDelegateSession(runState.sessionId),
                  askSession = nebflow.core.ask.AskSessions.isAskSession(runState.sessionId),
                  askGitViz = nebflow.core.ask.AskSessions.isGitVizSession(runState.sessionId),
                  tempSession = isTempSession,
                  delegateMode = nebflow.core.delegate.DelegateRegistry.modeFaceOf(runState.sessionId),
                  dynCfg = dynCfg,
                  sessionId = runState.sessionId
                )
            turnCtx <- ContextRefresher.refreshTurn(
              stateForLlm,
              resources,
              agentDef,
              botId = botRecordOpt.map(_.id),
              isTempSession = isTempSession
            )
            freshDef = turnCtx.agentDef
            voiceMuted <- resources.voiceMutedRef.get
            voiceEnabled = freshDef.voiceEnabled && !voiceMuted
            // Team Manager task tools (#D 2026-08-25): the team lead (Manager)
            // gets the owner toolset; derived from the registry at turn time so
            // mount/unmount/hot-reload always reflects reality.
            isTeamLead <- isTeamLeadStatus(freshDef, stateForLlm.sessionId)
            // 轨道二 #5: hot-read the dedicatedAgents flag once per turn — flows
            // into tool stripping (T1 leaf display tools) + identity clause.
            guardrailsOn <- nebflow.core.Guardrails.enabled
            // ── 冷态小 LLM 预压缩 L1（cache-keepwarm 批 2026-11-28，设计 §3.1；**默认关**）
            // 与 L0（上文 FastMicroCompact）同一位置、同一写回语义：命中即替换
            // stateForLlm 的历史（`stateWithReminder` 由它派生 ⇒ 请求与落盘同源）。
            // 四条不变量全在 ColdPreCompaction/ColdPreCompact 内：受控开关、冷态、
            // 成本门（价格未知 ⇒ 拒）、超时/保真失败/小模型=主模型 ⇒ 无损回退。
            // 压缩轮/ask 轮/受保护执行跳过（与 L0 的排除面逐项一致）。
            coldCfg <- resources.cacheGovernanceRef.get
            coldOutcome <-
              if isCompactTurn || isAskTurn || protectedHandle.nonEmpty then
                IO.pure(None: Option[ColdPreCompact.Outcome])
              else
                ColdPreCompaction.run(
                  messages = stateForLlm.messages,
                  nowMs = System.currentTimeMillis(),
                  cfg = coldCfg,
                  mainRef = freshDef.model.flatMap(_.preferred),
                  smallRef = nebflow.core.SchemePolicy.smallLlmModel().preferred,
                  callSmall = msgs =>
                    nebflow.llm.kernel.LlmKernel
                      .run(
                        resources.providerRegistry,
                        nebflow.llm.kernel.LlmKernel.KernelCall(
                          site = nebflow.llm.kernel.KernelCallSites.ColdPreCompact,
                          systemPrefix =
                            nebflow.llm.kernel.LlmKernel.SystemPrefix.Absent(KernelCallSites.ColdPreCompactAbsence),
                          messages = msgs,
                          source = nebflow.llm.kernel.LlmKernel.CandidateSource.SmallLlmModel,
                          sessionId = stateForLlm.sessionId,
                          agentId = Some(agentDef.name),
                          maxTokensOverride = Some(nebflow.shared.Defaults.ProbeMaxTokens),
                          meterKind = nebflow.llm.kernel.LlmKernel.MeterKind.Probe,
                          cacheBreakpoints = nebflow.llm.CacheBreakpoints.StablePrefix
                        )
                      )
                      .map(_.map(_.reply))
                )
            _ = coldOutcome.foreach { o =>
              logAgentEvent(
                agentDef,
                depth,
                state.sessionId,
                state.sessionName,
                "cold-pre-compact",
                s"${o.reason} before=${stateForLlm.messages.size} after=${o.messages.size}"
              )
            }
            stateForCold = coldOutcome.map(o => stateForLlm.withMessages(o.messages)).getOrElse(stateForLlm)
            _ <- (botRecordOpt, stateForLlm.sessionId) match
              case (Some(bot), Some(sid)) if bot.plugins.nonEmpty =>
                BotIdentityResolver.ensureBotPluginsMounted(sid, bot.plugins, resources.pluginMcp)
              case _ => IO.unit
            baseAllowedTools = buildAllowedToolSet(
              freshDef,
              depth,
              isFlowNode = stateForLlm.isFlowNode,
              isTeamLead = isTeamLead,
              userFacingNode = stateForLlm.userFacingNode,
              guardrailsOn = guardrailsOn,
              projectBoardSession = stateForLlm.isDispatcher || stateForLlm.flowNodeId.isDefined,
              flowNodeSession = stateForLlm.flowNodeId.isDefined,
              isDispatcher = stateForLlm.isDispatcher,
              delegateSession = nebflow.core.delegate.DelegateSessions.isDelegateSession(stateForLlm.sessionId),
              askSession = nebflow.core.ask.AskSessions.isAskSession(stateForLlm.sessionId),
              askGitViz = nebflow.core.ask.AskSessions.isGitVizSession(stateForLlm.sessionId),
              tempSession = isTempSession,
              delegateMode = nebflow.core.delegate.DelegateRegistry.modeFaceOf(stateForLlm.sessionId),
              sessionId = stateForLlm.sessionId
            )
            allowedTools = botRecordOpt match
              case Some(bot) =>
                baseAllowedTools + "Pop" ++
                  BotIdentityResolver.buildBotAllowedToolSet(stateForLlm.sessionId, bot.plugins.toSet)
              case None => baseAllowedTools
            // #16 observability: one log line per LLM call when MCP tools are
            // injected — names the servers explicitly so phantom-tool suspicion
            // can be settled by grepping the log instead of reconstructing
            // requests. Zero-MCP agents stay silent (no noise).
            mcpInjected = allowedTools.filter(_.startsWith("mcp__"))
            _ = if mcpInjected.nonEmpty then
              val servers = mcpInjected.map(_.split("__").apply(1)).toList.sorted
              NebflowLogger
                .forName("nebflow.agent.mcp")
                .info(
                  s"injecting ${mcpInjected.size} MCP tools from servers: ${servers.mkString(", ")} " +
                    s"(agent=${freshDef.name}, session=${stateForLlm.sessionId.getOrElse("-")})"
                )
            devInfo = deviceInfoBlock
            sessionsText = formatAgentSessions(stateForLlm.agentSessions)
            // Lifecycle nodes (new session / compaction / restart): rebuild the
            // whole systemStable and refresh the snapshot — mid-session changes
            // are reported via reminders instead of invalidating the cache.
            // Computed BEFORE the task-list render: a lifecycle reset also resets
            // the tasks delta back to a full render (2026-08-20 refactor).
            isLifecycleRebuild = isCompactTurn || stateForLlm.cachedSystemStable.isEmpty
            // Reminder refactor (2026-08-20, user ruling — see
            // system-reminder audit 设计件): "real user turn"
            // means the triggering message was typed by the user (source=None).
            // Tool-injected User messages (mail/mail-queue/skill/flow/external)
            // carry a source marker — system-event turns. time fires on system
            // events at most once per hour; tasks only on real-user turns.
            lastMsgOpt = stateForLlm.messages.lastOption
            isUserTurn = lastMsgOpt.exists { m =>
              m.role == MessageRole.User && !m.content.toOption.exists(
                _.exists(_.isInstanceOf[ContentBlock.ToolResult])
              )
            }
            isRealUserTurn = isUserTurn && lastMsgOpt.exists(_.source.isEmpty)
            isRootAgent = !isTempSession && (botRecordOpt.isDefined || freshDef.name == RootAgentIdentity.Name)
            // Mounted-project list (progressive disclosure 2026-09-07): Nebula / Bot
            // unified — only projects bound to this Bot (M:N `bot.projectIds`) are
            // injected into `# Mounted Projects`.
            devInfoMap <- rosterDeviceInfo
            mountedProjectsText <-
              if isRootAgent || isTempSession then
                (ProjectRuntimeRegistry.all, nebflow.core.BotStore.default.list.handleError(_ => Nil)).parTupled
                  .flatMap { case (rts, bots) =>
                    val (taggedRts, danglingRefs) = botRecordOpt match
                      case Some(bot) =>
                        val (assigned, readOnly, dangling) = BotIdentityResolver.partitionProjectsForBot(rts, bot)(
                          _.project.name,
                          rt => Some(ProjectStore.effectiveId(rt.project))
                        )
                        (assigned.map(_ -> false) ++ readOnly.map(_ -> true), dangling)
                      case None => (rts.map(_ -> false), Nil)
                    val warnDanglingIO =
                      if danglingRefs.nonEmpty then
                        NebflowLogger
                          .forName("nebflow.agent.bot")
                          .warn(
                            s"bot_project_binding_dangling botId=${botRecordOpt.map(_.id).getOrElse("-")} " +
                              s"botName=${botRecordOpt.map(_.name).getOrElse("-")} " +
                              s"sessionId=${stateForLlm.sessionId.getOrElse("-")} " +
                              s"danglingRefs=${danglingRefs.mkString(",")}"
                          )
                      else IO.unit
                    val nameOf: String => Option[String] = id => devInfoMap.get(id).map(_._1)
                    val defaultBotRef =
                      if isTempSession then
                        bots
                          .find(_.isDefault)
                          .map(b => (b.id, if b.name.trim.nonEmpty then b.name.trim else b.id))
                      else None
                    val rendered = MountedProjectList.renderLinesWithLocation(taggedRts.map { case (rt, isReadOnly) =>
                      val responsible =
                        if isTempSession || botRecordOpt.isEmpty || isReadOnly then
                          bots
                            .filter(b => BotIdentityResolver.botMatchesProject(b, rt.project))
                            .map(b => (b.id, if b.name.trim.nonEmpty then b.name.trim else b.id))
                        else Nil
                      MountedProjectList.entryFor(
                        name = rt.project.name,
                        workspace = rt.project.workspace,
                        rawDevice = ProjectStore.effectiveDevice(rt.project),
                        isLocal = ProjectStore.isLocalDevice(rt.project),
                        deviceNameOf = nameOf,
                        deviceInfo = devInfoMap,
                        selfDeviceId = ProjectStore.currentSelfDeviceId,
                        description = rt.project.description,
                        responsibleBots = responsible,
                        defaultBot = defaultBotRef,
                        readOnly = isReadOnly
                      )
                    })
                    warnDanglingIO.as(rendered)
                  }
              else IO.pure("")
            // 可用执行器段（external-executors 批 #1225，S14 运行时半）：根代理
            // only——数据源 = GET /api/executors 检测面快照（每次现读，安装/卸载
            // 即时反映；注入时机 = systemStable 生命周期重建——「会话装配时快照
            // 一次」口径，回报已注明）。非根会话恒空 = 段不注入。
            executorsText <-
              if isRootAgent then
                IO.blocking(
                  nebflow.core.executor.ExecutorRegistry.availableLine(
                    sys.env.getOrElse("PATH", ""),
                    nebflow.core.executor.ExecutorRegistry.curatedProbeDirs
                  )
                )
              else IO.pure("")
            // identity-sync 批（2026-10-23）：展示身份现读（displayName + 头像 sha）——
            // `## Self` 段体（order 396）与 identity 变更提醒的唯一数据源。空 = 该
            // agent 无非默认身份（未起名且无自定义头像）= 段不注入、提醒不产生 =
            // 既有会话字节零变化。
            identitySelfText <-
              botRecordOpt match
                case Some(bot) => BotIdentityResolver.buildBotIdentityWithPlugins(bot)
                case None => nebflow.core.entity.AgentIdentityStore.readSelfSection(freshDef.name, freshDef.displayName)
            // 时间锚闸（时间感知修复批 2026-11-05）：见 `TimeAnchorInjection` 头注——
            // 起始轮一律注入，不再有 1 小时 gap；工具往返轮靠请求级 systemDynamic 锚。
            // Plugin surface live convergence (plugins-live 批 2026-09-12). The Plugin
            // Catalog enters the session ONLY via its first message
            // (ProjectActor.pluginCatalogText → newTaskPrompt/newPrompt), so an
            // already-open dispatcher session kept advertising a revoked plugin's
            // capability forever (author report 2026-09-12 12:52). Change detection
            // lives here, delta reporting in SystemReminders — same shape as the
            // devices / mounted-projects channels: no change ⇒ no injection, and the
            // first message is never rewritten.
            // dispatcher-only gate: no other session has a plugin face in context, so
            // no other session pays the read or risks a spurious reminder.
            pluginSurfaceText <- IO.pure("")
            pluginSurfaceChange =
              // Baseline = what this session was last TOLD (spawn-time snapshot, then
              // advanced per emitted reminder) — not the raw first message text, which
              // is immutable. Lifecycle nodes (new session / compaction / restart)
              // rebuild the baseline from the current render; ask turns skip the
              // channel entirely (same gate as every other reminder).
              val baseline = stateForLlm.stableSnapshot.map(_.pluginCatalog).getOrElse(pluginSurfaceText)
              Option.when(!isLifecycleRebuild && !isAskTurn && baseline != pluginSurfaceText)(
                PluginSurfaceChange(baseline, pluginSurfaceText)
              )
            // Tasks: team 成员 only（任务工具重做 2026-08-30——任务=进展展示，
            // Nebula 不再有任务工具、不再注入；成员 reminder 用 team scope 的
            // 进展列表）。renderForPrompt returns the FULL list; the delta
            // against the previous turn lives here (unchanged → one line;
            // changed → +/-/~ lines; lifecycle → full).
            // 团队功能删除批阶段 3：`teamOfSession` 已随团队会话面删除 ⇒ 本段恒 None
            // （团队 scope 的任务列表注入不存在；`renderTasksForTurn` 本体与
            // `TaskStore.teamScopeKey` 保留 —— 它们仍服务项目/链 scope 的任务渲染）。
            taskTeamOpt = Option.empty[String]
            taskListText <-
              (taskTeamOpt, stateForLlm.sessionId) match
                case (Some(team), Some(_)) =>
                  renderTasksForTurn(
                    resources,
                    nebflow.core.task.TaskStore.teamScopeKey(team),
                    isLifecycleRebuild
                  )
                case _ => IO.pure("")
            // # Environment（#4017 Slice 3 / 4a）：按本会话执行设备与项目根确定性生成，
            // 由 buildConditionalBlocks 注入 systemStable（普通轮次字节级复用缓存）。
            sessionTargetEnv = Some(resolveSessionTargetEnv(stateForLlm.session, devInfoMap))
            // Snapshot of the dynamic values at systemStable build time.
            currentSnapshot = SystemStableSnapshot(
              devices = devInfo,
              sessions = sessionsText,
              language = stateForLlm.language,
              mountedProjects = mountedProjectsText,
              pluginCatalog = pluginSurfaceText,
              identity = identitySelfText
            )
            promptCtx = PromptContext(
              availableTools = allowedTools,
              depth = depth,
              voiceEnabled = voiceEnabled,
              hasDevices = devInfo.nonEmpty,
              deviceInfo = devInfo,
              hasActiveSessions = sessionsText.nonEmpty,
              agentSessionsText = sessionsText,
              language = stateForLlm.language,
              chatWidth = state.session.chatWidth,
              agentCategory = freshDef.category,
              agentName = freshDef.name,
              skillCatalog = turnCtx.skillCatalog,
              flowCatalog = turnCtx.flowCatalog,
              teamCatalog = turnCtx.teamCatalog,
              memoryBlock = turnCtx.memoryBlock,
              rulesMd = turnCtx.rulesMd,
              agentsMd = turnCtx.agentsMd,
              guardrailsOn = guardrailsOn,
              isFlowNode = stateForLlm.isFlowNode,
              userFacingNode = stateForLlm.userFacingNode,
              isTeamLead = isTeamLead,
              isRootAgent = isRootAgent,
              isTempSession = isTempSession,
              isBotSession = !isTempSession && botRecordOpt.isDefined,
              mountedProjectsText = mountedProjectsText,
              executorsText = executorsText,
              identitySelfText = identitySelfText,
              projectBinding = stateForLlm.session.projectBinding,
              sessionDevice = stateForLlm.session.sessionDevice,
              projectRoot = stateForLlm.session.projectRoot,
              sessionCwd = stateForLlm.session.sessionCwd,
              targetEnvironment = sessionTargetEnv
            )
            // systemStable: rebuilt only at lifecycle nodes; otherwise reuse the
            // cached string byte-for-byte (provider prefix cache stays hit).
            // Memory block (turnCtx.memoryBlock) is therefore consumed only at
            // rebuild — memory edits take effect at the next lifecycle node.
            // Reminder refactor (2026-08-20): sessions/environment change
            // reminders removed (user ruling) — devices (delta) and language
            // remain as change notifications, plus mounted projects (2026-09-07).
            // identity 变更差量（identity-sync 批 2026-10-23）：会话上次被告知的身份
            // （快照轴）vs 现读——变更 ⇒ 提醒文本（真用户轮注入、注入后基线推进，
            // devices 轴 F-C 同款）；生命周期轮不产提醒（重建的 systemStable 已携带
            // 新身份段）。AgentState 不持久化 ⇒ 重启即生命周期轮，天然自愈。
            identityDeltaText =
              if isLifecycleRebuild then ""
              else
                val prevIdentity = stateForLlm.stableSnapshot
                  .map(_.identity)
                  .getOrElse(currentSnapshot.identity)
                if prevIdentity == identitySelfText then ""
                else SystemReminders.renderIdentityChange(prevIdentity, identitySelfText)
            (systemStable, changeDevices, changeLanguage, changeProjects) =
              if isLifecycleRebuild then (buildSystemPrompt(freshDef, promptCtx), "", Option.empty[String], "")
              else
                val cached = stateForLlm.cachedSystemStable.getOrElse(
                  buildSystemPrompt(freshDef, promptCtx)
                )
                val snap = stateForLlm.stableSnapshot.getOrElse(currentSnapshot)
                (
                  cached,
                  if snap.devices != devInfo then devicesDeltaLines(snap.devices, devInfo) else "",
                  if snap.language != stateForLlm.language then stateForLlm.language else None,
                  if snap.mountedProjects != mountedProjectsText then
                    MountedProjectList.delta(snap.mountedProjects, mountedProjectsText)
                  else ""
                )
            reminders <-
              SystemReminders.collectAllIO(
                isUserTurn,
                resources.eventTaskStore,
                stateForLlm.sessionId,
                deviceDelta = changeDevices,
                taskListText = taskListText,
                language = changeLanguage,
                isRootAgent = isRootAgent,
                mountedProjectsDelta = changeProjects,
                pluginSurfaceChange = pluginSurfaceChange,
                identityDelta = identityDeltaText,
                // F-2 M2（kaiflap-diag §2.4）：compact / ask 轮的请求级提醒在下面的
                // `contextMsg` 闸处**一律为空** ⇒ 提示对象到不了模型。抑制位让这类轮
                // **不产生提醒对象**（连带不打计数行）——「没交付就不记数」。真变化保持
                // pending（基线不动），下个真用户轮照常提示。
                suppressContextReminders = isCompactTurn || isAskTurn,
                // F-2 M1/M3：计数键 = 设备**成员集合**（与 `devInfo` 同帧的读数）。
                deviceMemberKey = deviceMemberKey
              )
            // 消息身份牌宣告（msgtokens 批 2026-11-02）：真用户轮把本条消息的牌经
            // 请求级 reminder 下发（context 族——非持久化，compact/ask 轮被下方注入闸
            // 抑制；映射本体在会话级 JSONL，压缩/重启后仍可按文本反查）。未铸牌 = None =
            // 零注入零噪声（机制关 / 旧会话无牌史）。铸牌点 = AgentIdle 直投腿 +
            // AgentProcessing 两入队腿，均先于本 pipeLlmCall。
            msgTokenReminder <-
              if isRealUserTurn then
                (stateForLlm.sessionId, lastMsgOpt.flatMap(_.content.swap.toOption)) match
                  case (Some(sid), Some(text)) => resources.msgTokens.reminderFor(sid, AgentActor.stripUserClock(text))
                  case _ => IO.pure(None)
              else IO.pure(None)
            // Branch change: persist synchronously (no async message needed)
            _ <- turnCtx.branchChange match
              case Some(_) =>
                stateForLlm.sessionId.traverse_(sid =>
                  resources.sessionStore
                    .updateGitBranch(sid, turnCtx.currentBranch)
                    .handleErrorWith(e =>
                      NebflowLogger.forName("nebflow.agent").warn(s"Failed to persist gitBranch: ${e.getMessage}")
                    )
                )
              case None => IO.unit
            // Passive task ledger reminder: only a genuine root-session user turn may
            // consult the throttle. This is attached to the already-running input turn;
            // no scheduler, wakeup, or background-event path exists.
            passiveTaskReminder <- IO.blocking {
              TaskLedgerPassiveReminder.forTurn(
                isRealUserTurn = isRealUserTurn,
                isRootAgent = isRootAgent,
                isCompactTurn = isCompactTurn,
                isAskTurn = isAskTurn,
                sessionId = stateForLlm.sessionId,
                nowMs = System.currentTimeMillis(),
                summary = nebflow.core.project.TaskLedgerStore.open().passiveReminderSummary()
              )
            }
            chainLossReminder <- ChainLossReminder.consumeForTurn(
              isUserTurn = isUserTurn,
              isCompactTurn = isCompactTurn,
              isAskTurn = isAskTurn,
              sessionId = stateForLlm.sessionId,
              store = resources.subAgentTaskStore
            )
            loggedReminders <- SystemReminders.logAndReturn(
              reminders ++ msgTokenReminder.toList ++ passiveTaskReminder.toList ++ chainLossReminder.toList
            )
            // Clock is attached once at explicit real-user input conversion; this
            // request/reminder assembly path never creates or injects one.
            // Plugins-live (2026-09-12): the plugin-surface reminder is PERSISTED (like
            // the time reminder) instead of request-only — the stale catalog sits in
            // the first message for the whole session, so the retraction has to stay
            // in history to keep the session's plugin face correct on every later
            // turn. Older ones are pruned on injection (each one is authoritative).
            pluginSurfaceReminders = loggedReminders.filter(_.category == SystemReminders.PluginSurfaceCategory)
            contextReminders = loggedReminders.filterNot(r =>
              r.category == "time" || r.category == SystemReminders.PluginSurfaceCategory
            )
            pluginSurfaceMsg =
              if isCompactTurn || isAskTurn || pluginSurfaceReminders.isEmpty then Nil
              else List(Message(MessageRole.User, Left(SystemReminder.renderAll(pluginSurfaceReminders))))
            contextMsg =
              if isCompactTurn || isAskTurn || contextReminders.isEmpty then Nil
              else List(Message(MessageRole.User, Left(SystemReminder.renderAll(contextReminders))))
            branchMsg =
              if isCompactTurn || isAskTurn then Nil
              else turnCtx.branchChange.toList.map(r => Message(MessageRole.User, Left(r.render)))
            stateWithReminder =
              if pluginSurfaceMsg.isEmpty then stateForCold
              else
                stateForCold.withMessages(
                  SystemReminders.prunePluginSurfaceReminders(stateForCold.messages ++ pluginSurfaceMsg)
                )
            // Cache v2: persist the rebuilt systemStable + snapshot in state at
            // lifecycle nodes (next turns reuse it). Non-lifecycle turns keep the
            // existing cache untouched — except the per-axis baselines that advance
            // when (and only when) the session was actually told about a change
            // (otherwise the pending change stays pending): plugin-surface, and
            // devices (F-C, devoscfix 批 2026-09-17).
            //
            // F-C（诊断 §7 / 作者三答②）：**devices 轴基线真播报即推进**。
            // 旧行为 = 基线只在 lifecycle 轮推进（原 `:865-870`）⇒ 一次真变更在其后
            // **每一轮**被重新差量、逐轮复播同一条（诊断实测 28 行 / 23min 逐字相同，
            // 把「变更次数」高估达一个数量级）。
            // 判据 = **本轮真的把 devices 提示行注入了请求** —— 即 `contextMsg` 非空
            // 的同一条件（非 compact / 非 ask 轮）**且** devices 类提醒在场。
            // 与 plugin-surface 基线同一取舍（`:861-863` 注释自陈的语义）：
            //   · system-event 轮 ⇒ `collectAllIO` 在 `!isUserTurn` 直接返回 `Nil`
            //     ⇒ 无提醒对象 ⇒ **不**推进；
            //   · compact / ask 轮 ⇒ `contextMsg` 为空 ⇒ 提醒未进请求 ⇒ **不**推进。
            // ⇒ 未播报的真变更保持 pending，下个真用户轮照常提示
            //   （🔴 不得为凑「复播归零」把真变化一并吞掉）。
            // `systemStable` 字符串与其余快照轴（sessions/language/env/projects/plugin）
            // **不动** —— provider 前缀缓存零影响。
            devicesDeltaInjected =
              contextMsg.nonEmpty && contextReminders.exists(_.category == "devices")
            // identity 轴基线推进与 devices 轴同一取舍（F-C）：真播报才推进——本轮
            // 真把 identity 提醒注入了请求（非 compact / 非 ask 轮且提醒在场）。
            identityDeltaInjected =
              contextMsg.nonEmpty && contextReminders.exists(_.category == "identity")
            stateWithCache =
              if isLifecycleRebuild then stateWithReminder.withSystemStableCache(systemStable, currentSnapshot)
              else
                val withPluginBaseline =
                  if pluginSurfaceMsg.nonEmpty then stateWithReminder.withPluginSurfaceBaseline(pluginSurfaceText)
                  else stateWithReminder
                // 三轴同一轮可各自推进（devices / identity 各自的播报判据独立，
                // 链式 copy 而非 else-if——「双变更同一轮」不漏轴）。语义与既有
                // `withPluginSurfaceBaseline` 逐字同构（无快照 ⇒ 空转不炸）。
                val withDevicesBaseline =
                  if devicesDeltaInjected then
                    withPluginBaseline.copy(
                      stableSnapshot = withPluginBaseline.stableSnapshot.map(_.copy(devices = devInfo))
                    )
                  else withPluginBaseline
                if identityDeltaInjected then
                  withDevicesBaseline.copy(
                    stableSnapshot = withDevicesBaseline.stableSnapshot.map(_.copy(identity = identitySelfText))
                  )
                else withDevicesBaseline
            // Maintenance check: every N delegate/flow calls
            maintenanceMsg =
              if MaintenanceService.shouldTrigger(stateWithReminder, depth, isCompactTurn, isAskTurn) then
                List(MaintenanceService.buildReminder(stateWithReminder.delegateCount))
              else Nil
            toolPlan =
              if isCompactTurn then None
              else
                botRecordOpt match
                  case Some(bot) =>
                    val botDefs = ToolRegistry.ALL_TOOLS.filter(td => allowedTools.contains(td.name))
                    Some(
                      nebflow.llm.DynamicToolLoad.plan(
                        s"bot:${bot.id}",
                        nebflow.llm.ToolLoadMode.StaticWire,
                        botDefs,
                        Nil,
                        legGateSuppressAdvert = true
                      )
                    )
                  case None =>
                    Some(
                      buildToolPlan(
                        freshDef,
                        depth,
                        stateForLlm.isFlowNode,
                        isTeamLead,
                        userFacingNode = stateForLlm.userFacingNode,
                        guardrailsOn = guardrailsOn,
                        projectBoardSession = stateForLlm.isDispatcher || stateForLlm.flowNodeId.isDefined,
                        flowNodeSession = stateForLlm.flowNodeId.isDefined,
                        flowNodeRole = stateForLlm.session.flowNodeRole,
                        isDispatcher = stateForLlm.isDispatcher,
                        delegateSession =
                          nebflow.core.delegate.DelegateSessions.isDelegateSession(stateForLlm.sessionId),
                        askSession = nebflow.core.ask.AskSessions.isAskSession(stateForLlm.sessionId),
                        askGitViz = nebflow.core.ask.AskSessions.isGitVizSession(stateForLlm.sessionId),
                        tempSession = isTempSession,
                        delegateMode = nebflow.core.delegate.DelegateRegistry.modeFaceOf(stateForLlm.sessionId),
                        dynCfg = dynCfg,
                        sessionId = stateForLlm.sessionId
                      )
                    )
            maxTurnsReached = freshDef.maxTurns.exists(max => turnId >= max)
            freshTools = if isCompactTurn || maxTurnsReached then Some(Nil) else toolPlan.map(_.wireTools)
            // ExecutionGate 腿的尾部通告（dynload 批 2026-11-19）：动态装载、未上 wire
            // 的工具在**请求尾部**（持久历史断点之后）通告——追加在尾部不会使更早的
            // 前缀失配（探针 S5/S6：cached_tokens 稳定 7040）；模型据此按名调用，执行门
            // （buildAllowedToolSet 重评面）裁决授权。
            // browser-tools-wire-grant 批（2026-12-02）：①静态授予开（默认）时本通道
            // 恒空（工具在 tools 数组里真实声明，无通告）；②通告护栏——仍产出通告时
            // （wireGrant=false 回退面）指令段改护栏版（禁占位等注入），开关
            // `dynload.advertGuard.enabled`。
            dynAdvertMsg =
              if maxTurnsReached then
                List(
                  Message(
                    MessageRole.User,
                    Left(
                      s"[Max turns reached] You have reached the maximum turn limit (${freshDef.maxTurns.getOrElse(turnId)}). " +
                        "All tools are disabled for this final turn; provide your final summary now."
                    )
                  )
                )
              else
                toolPlan.map(_.advertisedTools).getOrElse(Nil) match
                  case Nil => Nil
                  case tools =>
                    List(
                      Message(
                        MessageRole.User,
                        Left(nebflow.llm.DynamicToolLoad.advertisementText(tools, guard = dynCfg.advertGuard))
                      )
                    )
            // 冷启动路由已删除（2026-08-19 用户裁决：「这是错误的，按 preset」）：
            // 它把闲置唤醒/重启后的第一发改道到 LowCost preset，偏离用户设置的
            // preset 链。模型选择现在严格 = freshDef.model（preset 解析结果）。
            // #341 工具结果 TTL 清理（tool-result-ttl 设计件）：
            // REQUEST-ONLY——只作用于本次请求的消息副本，stateWithReminder 与
            // 落盘会话零改动（语义三分：显示/LLM 上下文/会话文件）。门控与
            // FastMicroCompact 相同的 turn 排除（压缩/存档/ask 需要全量输入）；
            // keepRecent 窗保证 turn 中途的当前结果永不被清理（构造性安全）。
            // #38 Layer B（2026-09-01）：压缩轮的「全量输入」已由入口处的
            // prepareCompactionInput 剔除超大 ToolResult——这里 skip 保留的是
            // M4/M5 的规则压缩与 TTL 老化语义，不再承担防超限职责。
            // #341 WS 尾巴：配置 Ref 化——每请求读当前值，setToolResultTtl 热更
            // 即时生效（无需重启）。
            ttlCfg <- resources.toolResultTtlRef.get
            ttlCleanedMessages =
              if isCompactTurn || isAskTurn then None
              else ToolResultTtl.cleanRequestMessages(stateWithReminder.messages, ttlCfg)
            _ = ttlCleanedMessages.foreach { _ =>
              logAgentEvent(
                agentDef,
                depth,
                state.sessionId,
                state.sessionName,
                "tool-result-ttl",
                "request-only cleanup applied (session history untouched)"
              )
            }
            // 四修④（2026-10-07 修复令）：worker 侧思考预算帽——派生会话
            // （depth>0：delegate / subtask / team 成员）不继承根会话被 UI 调高
            // 的 thinking 预算，钳到 Defaults.SubagentThinkingBudgetCap（32000，
            // UI 客户端缺省形态）以下，防 20 分钟空烧再现（现场：鹦鹉骑自行车
            // delegate，thinking 146K 字符、textLen=0、零工具调用）。纯函数钳在
            // ThinkingConfig.cappedForSubagent（spec 判红锚）；根会话零变化。
            workerThinking = turnCtx.thinkingConfig
            // ask 思考低档（2026-11-02 换装批，作者令「思考强度低」）：ask 会话
            // （ask- 前缀身份，AskSessions 单点）逐请求 effort 强制 low——经
            // req.thinking 语义载体的 effort 键携带（toLlmJson 主面不变；非 ask
            // 会话该键恒缺席 ⇒ 行为逐字节不变），interface.resolveThinkingFor 单点
            // 读回后走 ThinkingEffortGate 族 gate 出口（GLM Toggle 族 / Kimi K3 顶层
            // 族已点亮；Budget 族无 effort wire，原预算语义不受影响）。
            askThinkingJson =
              val base = nebflow.shared.ThinkingConfig.toLlmJson(workerThinking)
              // 载体检修：enabled=false 时 base = Null（语义 off）——保持 off 不叠档。
              if base.isNull then base
              else if nebflow.core.ask.AskSessions.isAskSession(stateForLlm.sessionId) then
                base.deepMerge(Json.obj("effort" -> nebflow.shared.ThinkingEffort.Low.wireName.asJson))
              else base
            // 钉链失效回落（model-404-freeze 批 2026-11-07）：钉链是 spawn 时刻的链快照，
            // 配置是热读的——钉链首一旦在当前配置里不再存在（现场：`Irical/gpt-6.1-terra`
            // 12:50 被从 `Irical` 的模型清单移走、只剩在 `IricalGpt` 分组下），每个请求都会
            // 照旧打那个 ref 并吃 `404 model_not_found`。判据单点 =
            // ProviderConcurrency.pinVerdict（纯函数，可测）；「还在不在配置里」由本方法
            // 喂配置回答：失效 ⇒ 弃用钉链、回落该会话现配置链；仍配置 ⇒ 原样保留
            // （快照语义不回归）。
            pinVerdict <- resources.pinVerdictFor(stateForLlm.providerChainPin, freshDef.model)
            effectivePin = pinVerdict match
              case nebflow.llm.ProviderConcurrency.PinVerdict.Drop(_, _) => None
              case nebflow.llm.ProviderConcurrency.PinVerdict.Keep => stateForLlm.providerChainPin
            _ = pinVerdict match
              case nebflow.llm.ProviderConcurrency.PinVerdict.Drop(from, to) =>
                logAgentEvent(
                  agentDef,
                  depth,
                  state.sessionId,
                  state.sessionName,
                  "pin-stale",
                  s"pinned chain head $from no longer in the current config — pin dropped, " +
                    s"falling back to the configured chain (head=${to.getOrElse("none")})"
                )
              case _ => ()
            // dynload-layer2 第二层（改令第 3 条）：会话挂载账本的技能知识进**请求尾部
            // 上下文**（request-only 尾巴，不落持久历史、不改 system prefix）；无挂载
            // ⇒ Nil（请求面逐字节不变）。工具面本体走 tools 数组（StaticWire 批量），
            // 本段只承载技能入口（名称/描述/SKILL.md 路径）。
            dynMountSkillsMsg =
              if dynCfg.agentLoad then nebflow.core.plugin.SessionPluginMounts.tailContextFor(stateForLlm.sessionId)
              else
                botRecordOpt match
                  case Some(bot) if bot.plugins.nonEmpty =>
                    BotIdentityResolver.buildBotTailContext(stateForLlm.sessionId, bot.plugins.toSet)
                  case _ => Nil
            request = LlmRequest(
              // cache-warmup 批（2026-11-06）：messages 只装**持久历史**（会与
              // stateWithReminder 一起落盘/下一轮重放的序列），REQUEST-ONLY 提醒段
              // （contextMsg/branchMsg/maintenanceMsg）改走 requestOnlyContext——
              // 适配器把它们排在持久历史断点之后上线。旧形态「H ++ R 拼进 messages」
              // 会让尾断点落在 R 上 ⇒ 缓存写到 H+R ⇒ 下一轮（H+assistant）必 miss
              // （CachePrefixAssemblySpec 判据①②的红）。
              messages = ttlCleanedMessages.getOrElse(stateWithReminder.messages),
              requestOnlyContext = contextMsg ++ branchMsg ++ maintenanceMsg ++ dynAdvertMsg ++ dynMountSkillsMsg,
              sessionId = stateForLlm.sessionId.getOrElse(ctx.self.path.name),
              agentId = freshDef.name,
              tools = freshTools,
              thinking = Some(askThinkingJson),
              subagentThinkingBudgetCap = Option.when(depth > 0)(nebflow.shared.Defaults.SubagentThinkingBudgetCap),
              systemStable = Some(systemStable),
              // 时钟简化批（作者令 2026-11-06 22:26/22:29）：动态段时钟整体退役——
              // **永不主动注入**（空转/pingpong/工具往返轮被每请求时钟反复叫醒、无法
              // 收轮是本批病根，多租户 delegate 实证）。时钟只随真用户轮的消息持久化
              // 进历史（SystemReminders time 提醒，append-only）；requestOnlyContext
              // 临时段保持 REQUEST-ONLY 提醒语义，断点位置与命中率不受影响。
              systemDynamic = None,
              // 派发时刻链快照下发（provider-concurrency 批，2026-11-06）：本 actor 的
              // agentModel = spawn 时钉死的 (preferred=链首, fallbacks=尾链)——运行期
              // llm.fallback / agent.json 变化 / 储备层追加都**不再改变链首**（缓存键
              // 稳定）。pin = None ⇒ 原值透传 = 既有行为逐字节不变。
              // 模型粒度批（2026-11-06 20:36 作者令，五类槽）：会话命中 kernel/node/
              // subagent 槽且**槽已配置** ⇒ 槽链压过钉链（类切换要「同类会话都变」，
              // 快照让位——切类是显式用户动作）；槽空 ⇒ 钉链照旧（零行为变化）。
              // 🔴 组合序 = 槽链 > 钉链 > base：slotChainOf 槽未配置时返回 None，
              // 钉链照常物化（T2 快照稳定面不回归的判据）。
              // 🔴 归槽批（2026-11-18）：delegate 身份的槽**由记录 mode 判**（真相来源
              // = `DelegateRegistry.Record.mode`，读面用 raw 版 `rawModeOf`——`modeFaceOf`
              // 的 isModeWord 过滤会把「有 mode 但不识别」折成「没有 mode」，吞掉兜底
              // 要陈述的真信息）。不再按 `delegate-` 前缀一律归 subagent：生产实证
              // kernel 808 + dispatcher 96 条全是 `delegate-nebflow-<8hex>` 形状，旧判据
              // 让它们全部吃 subagent 槽链（「配置 cmdcode 实际跑 terra」的成因）。
              // 未归槽（mode 缺席/不识别）⇒ slotChainOf 返回 None ⇒ 原样走钉链/base；
              // 可读原因由 ModelRoles 单点记 WARN（兜底不许吞真信息）。组合序未动。
              // 统一模型层：组合优先使用本次运行 slot pin；None 表示升级前运行，首次请求按当时配置补录。
              // 组合序只在 ModelDecision.composeAgentModel 出现一次。
              agentModel = AgentSessionExecution.resolveEffectiveAgentModel(
                botRecordOpt = botRecordOpt,
                ownerBotRecordOpt = ownerBotRecordOpt,
                sessionId = stateForLlm.sessionId,
                delegateMode = nebflow.core.delegate.DelegateRegistry.rawModeOf(stateForLlm.sessionId),
                baseModel = freshDef.model,
                effectivePin = effectivePin,
                slotModelPin = runStateForRequest.slotModelPin
              ),
              // 派发钉链剔除账本（缺陷批 2026-11-06）：spawn 时因满载被链首扫描剔出的
              // 候选连原因随请求下发——进候选账本 seeded 层。没有它，这些候选既不在链上
              // 也没有原因 ⇒ `SILENTLY EXCLUDED`（现网实证 UTSC/glm-5.3-flash）。缺省 Nil。
              pinSkips = effectivePin.map(_.preExcluded).getOrElse(Nil),
              // WebSearch P0: housekeeping turns (compact/ask) opt out of
              // provider-native search injection — a server-side search tool
              // must never leak into summarization loops.
              searchAllowed =
                !(isCompactTurn || isAskTurn || sessionIdOpt.exists(resources.protectedExecutions.contains)),
              requestId = Some(llmRequestId),
              ruleContext = nebflow.llm.ModelDecision.ruleContext(
                stateForLlm.session.ruleKind,
                stateForLlm.isFlowNode,
                stateForLlm.isDispatcher,
                stateForLlm.sessionId,
                nebflow.core.delegate.DelegateRegistry.rawModeOf(stateForLlm.sessionId)
              ),
              rulePinned = effectivePin.exists(_.ruleAssigned)
            )
          yield (turnCtx, request, stateWithCache)

          // #22 (2026-08-19): the context build runs INLINE in the actor's
          // message loop — a hang here (file lock, blocking read) freezes the
          // whole actor with zero log artifacts and matches the "turn starts,
          // next request never fires, no error" signature. Bound it: on breach
          // the turn fails loudly via LlmFailed instead of freezing silently.
          val ContextBuildTimeout = 60.seconds

          val agentStartIO =
            if depth > 0 && !isCompactTurn && !isAskTurn then
              emitStream(
                state.wsSend,
                AgentStreamEvent.AgentStart(agentDef.name, agentDef.description, state.sessionName),
                isSubagent = true,
                state.sessionId
              )
            else IO.unit
          for
            _ <- agentStartIO
            // P0 阶段 3：LLM 调用开始——registry 状态快照置 Processing 并 touch
            // 活动戳（流 chunk 期间由 evalTap 持续刷新，见下方 sendStream 管道）。
            // 2026-09-10 换轴：turnStart=true → status 真由非 Processing 转入时
            // 置 turnStartedAt（同 turn 后续轮次不重置）。
            _ <- touchRegistryActivity(
              resources,
              sessionIdOpt,
              AgentStatus.Processing,
              turnStart = true,
              modelSlot = runState.slotModelPin.map(_.slot)
            )
            ctxTriple <- contextIo.timeout(ContextBuildTimeout).attempt
            result <- ctxTriple match
              case Right((turnCtx, request, stateWithReminder)) =>
                val reportJournal =
                  if depth > 0 && !isCompactTurn && !isAskTurn then
                    sessionIdOpt.map(sid =>
                      ChildReportJournal.open((nebflow.shared.PathUtil.dataRoot / "child-report-journal").toNIO, sid)
                    )
                  else None
                // 审计 20260903 子项⑤：逐事件 SSE 编码器——每个流 chunk 到达即
                // 实时落盘（时间戳=到达时刻），首 token 延迟/chunk 间隙才可实测。
                // 编码器持有单请求的 block index 状态（原批量版 chunksToSseEvents
                // 的可变状态迁移于此）。
                val sseEncoder = new nebflow.core.LlmLogWriter.StreamEventEncoder(llmRequestId, request.agentId)
                // Synchronously update gitBranch in state — no async message
                val stateWithBranch = stateWithReminder.withGitBranch(turnCtx.currentBranch)
                def runModel(work: IO[ConsumeResult]): IO[ConsumeResult] =
                  sessionIdOpt.flatMap(resources.protectedExecutions.get) match
                    case None => work
                    case Some(handle) =>
                      sessionIdOpt.flatMap(resources.protectedRunners.get) match
                        case Some(runner) =>
                          ProtectedAgentExecution.modelRound(
                            handle,
                            runner,
                            request,
                            math.max(0, nebflow.llm.Fallback.MaxTurnLlmCalls - stateForLlm.execution.llmCallsThisTurn)
                          )(work)
                        case None => IO.raiseError(new IllegalStateException("protected-runner-unavailable"))
                IO.blocking(reportJournal.map(j => state.execution.childReportSlot.getOrElse(j.beginRequest())))
                  .flatMap { reportSlot =>
                    ctx
                      .forkTurn(
                        // ── Token 止损（2026-08-18 事故，方案 C）：per-turn LLM 重试预算 ──
                        // 同 turn 内失败重试次数（仅 LlmFailed 分支递增；正常工具循环的
                        // 成功调用不计）超限 → 抛 TurnBudgetExceeded（Permanent 分类，
                        // llm-fail-retry 不会再触发）→ 下方 .attempt 捕获后发 LlmFailed，
                        // turn 快速失败并给用户明确原因。
                        // ── pi-logic 接线点 3（轮 A 织入）：per-turn LLM 重试闸 → RetryPolicy
                        //     策略位（数值单源仍是 Fallback.MaxTurnLlmCalls，归属显式化；
                        //     谓词等价：旧 `>= MaxTurnLlmCalls` ≡ `!allows`，阈值/异常/文案逐字）──
                        IO.raiseWhen(PiLoopWiring.turnRetryExceeded(stateForLlm.execution.llmCallsThisTurn))(
                          new TurnBudgetExceeded(
                            turnId,
                            stateForLlm.execution.llmCallsThisTurn
                          )
                        ) *>
                          // 审计 20260903 子项⑤：request 行在流派发时落盘（旧批量版
                          // 在流收集完成后才写，request→response 时间戳全部 <1.2s 失真）。
                          LlmLogWriter.logRequest(request, llmRequestId, isSubagent, isCompactTurn) *>
                          // pi-logic 接线点 1：LLM 流起点审计行（MessageStarted——纯增日志）。
                          IO(piBridge.messageStart(turnId)) *>
                          runModel(
                            resources.llm
                              .sendStream(request, onAttempt = Some(onAttemptCb))
                              // B2（RC-2，2026-10-04）：携带本轮 LLM 轮次标识 (round, block)。
                              // round 取 dispatch 序号 stateForLlm.currentTurnId——它恰好是
                              // 「本 turn 内第几个 LLM 轮次」（每次 dispatch 取号 +1，工具续轮
                              // 不递增），与前端 roundComplete 的轮次口径同源。这里用
                              // stateForLlm（本轮的 state 快照）而非 state：与 state.startTurn
                              // 的判定同一份输入，不引入新的时序面。block 由管道内的合批计数
                              // 给出（见 StreamBatching）。后端流断开消费不到本字段（SSE 走
                              // toSse 的字段集，本批零改动）。
                              .through(
                                streamEmitter(
                                  stateForLlm.wsSend,
                                  isSubagent,
                                  sessionIdOpt,
                                  isAskTurn,
                                  isCompactTurn,
                                  round = stateForLlm.execution.currentTurnId.toInt
                                )
                              )
                              // 审计 20260903 子项⑤：逐事件实时落盘——ts 取 chunk 到达时刻。
                              .evalTap(chunk => LlmLogWriter.logStreamEvent(sseEncoder, chunk))
                              // P0 阶段 3：每个流 chunk touch 活动戳——流活着 = turn 有活动 =
                              // 不判卡死。Ref.modify 是原子的，按流序逐 chunk 更新，开销可忽略。
                              .evalTap(_ =>
                                touchRegistryActivity(
                                  resources,
                                  sessionIdOpt,
                                  AgentStatus.Processing,
                                  modelSlot = runState.slotModelPin.map(_.slot)
                                )
                              )
                              .compile
                              .toList
                              .flatMap { chunks =>
                                val cr = aggregateChunks(chunks)
                                // pi-logic 接线点 1：LLM 聚合完成位审计行（MessageEnded——纯增日志）。
                                piBridge.messageEnd(turnId, cr.stopReason, cr.toolCalls.nonEmpty)
                                // Track runtime model for this session
                                val trackModel = sessionIdOpt match
                                  case Some(sid) if cr.model.isDefined =>
                                    resources.runtimeModels.update(_ + (sid -> cr.model.get))
                                  case _ => IO.unit
                                // Broadcast modelChanged if fallback occurred
                                val notifyModelChanged = firstFailedModel.get.flatMap {
                                  case Some(oldModel) if cr.model.isDefined && cr.model.get != oldModel =>
                                    state.wsSend(
                                      io.circe.Json.obj(
                                        "type" -> "modelChanged".asJson,
                                        "sessionId" -> sessionIdOpt.asJson,
                                        "oldModel" -> oldModel.asJson,
                                        "newModel" -> cr.model.get.asJson
                                      )
                                    )
                                  case _ => IO.unit
                                }
                                trackModel *> notifyModelChanged *>
                                  LlmLogWriter.logResponse(
                                    requestId = llmRequestId,
                                    resultText = cr.text,
                                    resultToolCalls = cr.toolCalls,
                                    resultThinking = cr.thinking,
                                    resultStopReason = cr.stopReason,
                                    resultUsage = cr.usage,
                                    resultModel = cr.model
                                  ) *> IO.pure(cr.copy(requestId = Some(llmRequestId)))
                              }
                          ).attempt
                            .flatMap {
                              // pi-logic 接线点 4（PiLoopTranslator 影子面）：完成腿事件——
                              // Left=失败轮收束（TurnEnded(Error) 审计行）；Right 的轮收束在
                              // 六分支/ToolsComplete（影子事件序随主链真实序）。
                              case Right(r) => ctx.self ! LlmComplete(r, replyTo, turnId)
                              case Left(e) =>
                                (
                                  sessionIdOpt.flatMap(resources.protectedExecutions.get),
                                  sessionIdOpt.flatMap(resources.protectedRunners.get)
                                ) match
                                  case (Some(handle), Some(runner)) =>
                                    ProtectedAgentExecution.suspendModel(handle, runner) *>
                                      NebflowLogger
                                        .forName("nebflow.agent")
                                        .warn(
                                          s"Protected model boundary requires review: ${e.getMessage}"
                                        )
                                  case (Some(_), None) =>
                                    NebflowLogger
                                      .forName("nebflow.agent")
                                      .warn("Protected model runner unavailable; review required")
                                  case _ =>
                                    IO(piBridge.llmFailedTurnEnd(turnId)) *> (ctx.self ! LlmFailed(e, replyTo, turnId))
                            }
                            .handleErrorWith { e =>
                              NebflowLogger
                                .forName("nebflow.agent")
                                .warn(s"pipeLlmCall failed: ${e.getMessage}")
                                // pi-logic 接线期四件 ④（崩溃兜底）：synthesizeTruncatedEvents
                                // 合成终态对经桥 audit 面——「循环崩溃对下游仍呈现为一次正常收尾」。
                                .flatMap { _ =>
                                  (
                                    sessionIdOpt.flatMap(resources.protectedExecutions.get),
                                    sessionIdOpt.flatMap(resources.protectedRunners.get)
                                  ) match
                                    case (Some(handle), Some(runner)) =>
                                      ProtectedAgentExecution.suspendModel(handle, runner)
                                    case (Some(_), None) =>
                                      IO.raiseError(new IllegalStateException("protected-runner-unavailable", e))
                                    case _ =>
                                      PiLoopWiring
                                        .crashTailIO(piBridge, turnId) *> (ctx.self ! LlmFailed(e, replyTo, turnId))
                                }
                            }
                      )
                      .map { _ =>
                        val nextState =
                          (if MaintenanceService.shouldTrigger(stateWithReminder, depth, isCompactTurn, isAskTurn) then
                             stateWithBranch.withLastMaintenanceDelegateCount(stateWithReminder.delegateCount)
                           else stateWithBranch).withLastDispatch(Some(LastDispatch(isToolExecution = false)))
                        processing(
                          agentDef,
                          resources,
                          depth,
                          parentRef,
                          nextState.copy(
                            execution = nextState.execution.copy(childReportSlot = reportSlot),
                            pilogicLedger = piLedger
                          )
                          // 方案 C（2026-08-18 误杀修复）：成功调用不计入预算——llmCallsThisTurn
                          // 仅在 AgentActor 的 LlmFailed 重试分支递增，正常工具循环（读→改→
                          // 编译→再改）每次成功继续调用都不再 +1。
                        )
                      }
                  }
              case Left(e) =>
                // Context build timed out / failed — fail the turn loudly instead
                // of freezing the actor. State must carry the new turnId or the
                // LlmFailed below is discarded as stale.
                IO(
                  logAgentEvent(
                    agentDef,
                    depth,
                    state.sessionId,
                    state.sessionName,
                    "context-build-failed",
                    s"err=${e.getMessage.take(120)}"
                  )
                ) *>
                  // pi-logic 四件 ④（崩溃兜底）：context-build 超时/失败 = 轮崩溃——合成终态对。
                  PiLoopWiring.crashTailIO(piBridge, turnId) *>
                  (ctx.self ! LlmFailed(
                    ToolPipelineError(
                      s"Turn context build failed after ${ContextBuildTimeout.toSeconds}s " +
                        s"(file lock or blocking read?): ${Option(e.getMessage).getOrElse(e.getClass.getSimpleName)}"
                    ),
                    replyTo,
                    turnId
                  )) *>
                  IO.pure(
                    processing(
                      agentDef,
                      resources,
                      depth,
                      parentRef,
                      state.withCurrentTurnId(turnId).copy(pilogicLedger = piLedger)
                    )
                  )
          yield result

          end for
      }
    }

  end pipeLlmCall

  protected def pipeToolExecutions(
    agentDef: AgentDef,
    resources: SharedResources,
    depth: Int,
    parentRef: Option[ActorRef[AgentCommand]],
    state: AgentState,
    result: ConsumeResult,
    replyTo: Option[ActorRef[AgentEvent]],
    processing: ProcessingFn
  )(using ctx: ActorContext[AgentCommand]): IO[Behavior[AgentCommand]] =
    val nextTurnIdx = state.turnIdx + 1
    val permissionDeferredRef = cats.effect.Ref.unsafe[IO, Option[cats.effect.Deferred[IO, Boolean]]](None)
    // P0-1 / P-M1（2026-09-20）：mcpPermission 卡的答复槽（`{approved, scope?, upgradeMode?}`）。
    // 与 permissionDeferredRef 并列、独立型别 —— 内置工具审批链的类型/语义零改动（A1-8）。
    // turn 级生命周期与 permissionDeferredRef 一致（turn 结束自然清零）。
    val mcpPermissionAnswerRef =
      cats.effect.Ref.unsafe[IO, Option[cats.effect.Deferred[IO, nebflow.shared.McpPermissionAnswer]]](None)
    // #12 劝停：同 turn 同工具的用户拒绝计数（per-turn lifecycle 与
    // permissionDeferredRef 一致——turn 结束自然清零）。
    val permissionDenialsRef = cats.effect.Ref.unsafe[IO, Map[String, Int]](Map.empty)
    val isSubagent = depth > 0
    val sessionIdOpt = state.sessionId
    // ── pi-logic 接线点 9（轮 A 织入）：批腿事件（toolExecution.Started/Ended 审计行，
    //     与既有 ToolStart/ToolEnd 帧同步落）；批本体 parTraverse 并行**不动**——
    //     runBatch 串行 vs 主链并行 = 语义分歧 D-B 上报，割接轮作者裁。──
    val piBridge = PiLoopWiring.bridge(state, state.pilogicLedger)((ev, d) =>
      logAgentEvent(agentDef, depth, state.sessionId, state.sessionName, ev, d)
    )

    val io = for
      // Executor gate reads the CURRENT def — the same refresh source the
      // per-turn schema build uses (ContextRefresher.loadCurrentDef) — so
      // panel edits to agent.json (flows whitelist, tools) take effect on
      // the running actor instead of waiting for an actor rebuild. This
      // closes the 2026-08-15 follow-up: mid-session flows edits were still
      // gated by the actor-startup snapshot ("Allowed: <stale list>").
      // 团队类型面删除批阶段 B2：`teamNameOpt`（阶段 3 起恒 None）与
      // `loadCurrentDef` 的团队分支一并删除——重载只走全局 agents 路径。
      currentDefOpt <- ContextRefresher.loadCurrentDef(resources, agentDef)
      effectiveDef = currentDefOpt.getOrElse(agentDef)
      isTeamLead <- isTeamLeadStatus(effectiveDef, state.sessionId)
      guardrailsOn <- nebflow.core.Guardrails.enabled
      botRecordOpt <- BotIdentityResolver.resolveForSession(state.sessionId, resources.sessionStore)
      isTempSession <- BotIdentityResolver.isTempSession(state.sessionId, resources.sessionStore)
      // 会话级模型覆盖（小 LLM 档门批 2026-12-11）：`/model` 面板切换的现读值——
      // 消费单点 = BrowserSmallLlmGate（浏览器九动词的小 LLM 档门）。
      sessionModelOverrides <- resources.sessionModelOverrides.get
      // 会话形态身份（单点现读一次，授权面与执行身份发放面共用同一份读数——
      // 禁在两处各判一次，否则同一个 turn 里两份判据可能漂移）。
      delegateSession = nebflow.core.delegate.DelegateSessions.isDelegateSession(state.sessionId)
      askSession = nebflow.core.ask.AskSessions.isAskSession(state.sessionId)
      askGitViz = nebflow.core.ask.AskSessions.isGitVizSession(state.sessionId)
      allowedTools =
        if effectiveDef.maxTurns.exists(max => state.currentTurnId >= max) then Set.empty[String]
        else
          val baseAllowedTools = buildAllowedToolSet(
            effectiveDef,
            depth,
            state.isFlowNode,
            isTeamLead,
            userFacingNode = state.userFacingNode,
            guardrailsOn = guardrailsOn,
            projectBoardSession = state.isDispatcher || state.flowNodeId.isDefined,
            flowNodeSession = state.flowNodeId.isDefined,
            isDispatcher = state.isDispatcher,
            delegateSession = delegateSession,
            askSession = askSession,
            askGitViz = askGitViz,
            tempSession = isTempSession,
            delegateMode = nebflow.core.delegate.DelegateRegistry.modeFaceOf(state.sessionId),
            sessionId = state.sessionId
          )
          botRecordOpt match
            case Some(bot) =>
              baseAllowedTools + "Pop" ++
                BotIdentityResolver.buildBotAllowedToolSet(state.sessionId, bot.plugins.toSet)
            case None => baseAllowedTools
      // An AskHost must not become externally visible before its original tool-use
      // boundary is durable. Mixed batches remain subject to the existing
      // RECOVERY_UNVERIFIED gate because other tools may have side effects.
      _ <-
        if result.toolCalls.exists(_.name == "AskHost") && !sessionIdOpt.exists(resources.protectedExecutions.contains)
        then
          sessionIdOpt.traverse_ { sid =>
            val blocks = result.thinking.toList.map(t => ContentBlock.Thinking(t, result.thinkingSignature)) ++
              (if !result.text.isBlank then List(ContentBlock.Text(result.text)) else Nil) ++
              result.toolCalls.map(c => ContentBlock.ToolUse(c.id, c.name, c.input))
            resources.sessionStore.saveMessagesForSession(
              sid,
              state.messages :+ Message(MessageRole.Assistant, Right(blocks))
            )
          }
        else IO.unit
      _ <-
        if sessionIdOpt.exists(resources.protectedExecutions.contains) &&
          result.toolCalls.exists(c => c.name == "ask_edit" || c.name == "ask_write")
        then IO.raiseError(new IllegalStateException("受保护执行模式下的 Ask 委托暂未支持"))
        else IO.unit
      normalizedCalls <- result.toolCalls.traverse { call =>
        val sid = state.sessionId.getOrElse("")
        val isAsk =
          nebflow.core.ask.AskSessions.isAskSession(sid) && !sessionIdOpt.exists(resources.protectedExecutions.contains)
        val isAskEdit =
          isAsk && (call.name == "ask_edit" || call.name == "ask_write") && allowedTools.contains(call.name)
        val isPlainEditInAsk = isAsk && (call.name == "Edit" || call.name == "Write") &&
          allowedTools.contains(if call.name == "Edit" then "ask_edit" else "ask_write")
        if !isAskEdit && !isPlainEditInAsk then IO.pure(call)
        else
          nebflow.core.ask.AskGatewayServices.instance match
            case None => IO.pure(call)
            case Some(services) =>
              services.registry.byId(sid).map {
                case Some(binding) if isAskEdit && {
                      val explicit = call.input("device").flatMap(_.asString).map(_.trim).filter(_.nonEmpty)
                      val effective = explicit match
                        case Some(d) if d.equalsIgnoreCase("local") => None
                        case Some(d) => Some(d)
                        case None => state.session.sessionDevice.map(_.trim).filter(_.nonEmpty)
                      // Remote inline review is not implemented; even a matching remote binding delegates.
                      effective.nonEmpty || binding.device != effective || !nebflow.core.ask.AskPathBoundary
                        .isBoundDocument(
                          binding.file,
                          call.input("path").flatMap(_.asString).getOrElse("")
                        )
                    } =>
                  val rename =
                    if call.name == "ask_edit" then
                      List("path" -> "file_path", "old_str" -> "old_string", "new_str" -> "new_string")
                    else List("path" -> "file_path")
                  val mapped = rename.foldLeft(call.input) { case (input, (from, to)) =>
                    input(from).fold(input)(value => input.remove(from).add(to, value))
                  }
                  val withDevice = binding.device.fold(mapped)(d => mapped.add("device", d.asJson))
                  call.copy(
                    name = if call.name == "ask_edit" then "Edit" else "Write",
                    input = withDevice,
                    rawArguments = None
                  )
                case Some(binding) if isPlainEditInAsk && binding.device.nonEmpty =>
                  val rename =
                    if call.name == "Edit" then
                      List("file_path" -> "path", "old_string" -> "old_str", "new_string" -> "new_str")
                    else List("file_path" -> "path")
                  val mapped = rename.foldLeft(call.input) { case (input, (from, to)) =>
                    input(from).fold(input)(value => input.remove(from).add(to, value))
                  }
                  val callWithDevice = mapped.add("device", binding.device.get.asJson)
                  call.copy(
                    name = if call.name == "Edit" then "ask_edit" else "ask_write",
                    input = callWithDevice,
                    rawArguments = None
                  )
                case Some(binding) if isPlainEditInAsk && {
                      val explicit = call.input("device").flatMap(_.asString).map(_.trim).filter(_.nonEmpty)
                      val effective = explicit match
                        case Some(d) if d.equalsIgnoreCase("local") => None
                        case Some(d) => Some(d)
                        case None => state.session.sessionDevice.map(_.trim).filter(_.nonEmpty)
                      val targetPath = call.input("file_path").flatMap(_.asString).getOrElse("")
                      val hasNonEmptyOldStr =
                        call.name != "Edit" || call.input("old_string").flatMap(_.asString).exists(_.nonEmpty)
                      effective.isEmpty && binding.device.isEmpty && hasNonEmptyOldStr &&
                      nebflow.core.ask.AskPathBoundary.isBoundDocument(binding.file, targetPath)
                    } =>
                  val rename =
                    if call.name == "Edit" then
                      List("file_path" -> "path", "old_string" -> "old_str", "new_string" -> "new_str")
                    else List("file_path" -> "path")
                  val mapped = rename.foldLeft(call.input) { case (input, (from, to)) =>
                    input(from).fold(input)(value => input.remove(from).add(to, value))
                  }
                  val callWithDevice = mapped.add("device", binding.device.fold(Json.fromString("local"))(_.asJson))
                  call.copy(
                    name = if call.name == "Edit" then "ask_edit" else "ask_write",
                    input = callWithDevice,
                    rawArguments = None
                  )
                case _ => call
              }
      }
      _ <- normalizedCalls.zip(result.toolCalls).traverse_ { (actual, original) =>
        if actual.name == original.name then IO.unit
        else
          IO(
            logAgentEvent(
              agentDef,
              depth,
              state.sessionId,
              state.sessionName,
              "tool-delegation",
              Json
                .obj(
                  "toolUseId" -> original.id.asJson,
                  "originalTool" -> original.name.asJson,
                  "delegatedTo" -> actual.name.asJson,
                  "path" -> actual.input("file_path").getOrElse(Json.Null),
                  "device" -> actual.input("device").getOrElse(Json.Null)
                )
                .noSpaces
            )
          )
      }
      (filteredCalls, droppedCalls) =
        // WebSearch P0: kimi's native $web_search tool call bypasses the
        // agent-tool whitelist — it is provider-injected (not an agent tool)
        // and MUST pass through; filtering it here would re-create the
        // "Tool not available" retry storm (2026-08-20 qwen incident shape).
        val (kept, dropped) = normalizedCalls.partition(tc =>
          allowedTools.contains(tc.name) || tc.name == nebflow.llm.SearchProviderResolver.KimiWebSearchToolName
        )
        // warnSync: this is a synchronous code path — the plain IO-returning
        // warn would be discarded silently (it was, before 2026-08-15).
        if dropped.nonEmpty then
          NebflowLogger
            .forName("nebflow.agent")
            .warnSync(s"Tool calls filtered (not in allowed set): ${dropped.map(_.name).distinct.mkString(", ")}")
        (kept, dropped)
      freshProjectRoot <- ContextRefresher.resolveProjectRootForTool(state, resources, effectiveDef)
      effectiveProjectRoot = freshProjectRoot.getOrElse(resources.projectRoot.toString)
      // 阶段 2a 沙箱（§A.3/§A.6）：root = 会话 projectRoot（node.worktree=Some →
      // <workspace>/.nebflow/<wt>；None → workspace；分发器 → project workspace，
      // H-5①）。sandboxEnabled（会话级围栏总闸）为真时构造策略；本块同时是
      // SandboxPolicy.pathRoot（路径语义载体，拆闸保解析）的唯一生产者。
      // [沙箱拆围栏批 S1, 2026-09-10] AGENTS.md 注入判据已与 sandboxEnabled 解耦
      // （改用 SessionContext.projectSession）——本块的启用面变化不再连带影响注入面。
      // Nebula 无文件工具天然豁免、team/flow/Delegate 双轨会话默认旧行为（§A.7）。
      //
      // [verify-fix] 2026-09-03 独立验证节点（E2E 实证）：sandbox root 必须取
      // SessionContext.projectRoot（NodeEngine.scala:159-161 / ProjectActor spawn
      // 写入的 worktree/workspace 路径，§A.6 唯一权威），不能沿用 effectiveProjectRoot
      // ——后者走 folderId 链（ContextRefresher.resolveProjectRootForTool），节点会话
      // 无 folderId → 回落 resources.projectRoot = 实例 os.pwd，E2E 实测节点的
      // SANDBOX_DENIED 消息显示 sandbox root = 实例 cwd 而非项目 workspace。
      // ToolContext.projectRoot 的既有 folderId 语义保持不动（防回归），只修沙箱根。
      sandboxPolicy =
        if state.sandboxEnabled then
          // Nebula 根会话（2026-09-05 作者裁定 13:09）：写根=~/.nebflow 数据根
          // （PathUtil.dataRoot，与读白名单 nebflowReadExtras 同源——NEBFLOW_HOME/
          // --home 重定向自动跟随），让 Nebula 直接处理定义层（agents/plugins/
          // skills/prompts/flows）与运维配置（*.json 补丁）与记忆运维。推导见
          // SandboxPolicy.sessionRoot（isNebulaRootSession 判据：depth==0 排除
          // NodeDef.agent="Nebula" 的节点会话——它们 root 留在 projectRoot，
          // §A.6 零回归）。[2026-09-05 21:05 裁定] worktree 节点经显式
          // sandboxRoot=工作区根继承项目沙箱（不收窄到 worktree 自身），优先于
          // projectRoot；分发器/未接线节点 sandboxRoot=None 旧行为零变化。
          val sandboxRootStr = nebflow.core.sandbox.SandboxPolicy.sessionRoot(
            state.sandboxEnabled,
            state.depth,
            effectiveDef.name,
            state.projectRoot,
            effectiveProjectRoot,
            state.sandboxRoot
          )
          try nebflow.core.sandbox.SandboxPolicy.forRoot(os.Path(sandboxRootStr), resources.sandboxConfig)
          catch
            case e: Exception =>
              // projectRoot 形态异常（空串/跨盘符等）——fail-open 到旧行为并留痕，
              // 不让策略构造失败打断会话。
              NebflowLogger
                .forName("nebflow.agent")
                .warnSync(
                  s"sandbox policy build failed (${e.getMessage}); falling back to unsandboxed for this session"
                )
              nebflow.core.sandbox.SandboxPolicy.off
        else nebflow.core.sandbox.SandboxPolicy.off
      recentDeviceZone <-
        if state.execution.deviceZoneFallbackAllowed then
          new nebflow.core.eventtask.DeviceZoneReports(nebflow.shared.PathUtil.dataRoot).latest
        else IO.pure(None)
      toolCtx = ToolContext(
        projectRoot = effectiveProjectRoot,
        deviceZone = state.execution.deviceZone,
        deviceZoneFallbackAllowed = state.execution.deviceZoneFallbackAllowed,
        recentDeviceZone = recentDeviceZone,
        llm = Some(resources.llm),
        sessionStore = Some(resources.sessionStore),
        agentActorRef = Some(ctx.self),
        contextWindow = state.contextWindow,
        sessionId = state.sessionId,
        sessionName = state.sessionName,
        // freshinstall-rootsessionid 批 M2（源头归一）：`ToolContext.rootSessionId`
        // 的契约是 `None = 非 agent 会话上下文`（core/tools/types.scala:21-26），
        // `Some("")` 是违反该契约的第三态——下游 `orElse` 不过滤非空 ⇒ `Some("")`
        // 会取胜并顶掉真实 `sessionId`（空桶/落错桶）。此处一行归一为 `None`，
        // 覆盖全部 ToolContext 消费者（Mail/Bash/RemoteExecutor/BgTaskRegistry/
        // NodeTools），消费者侧不再重复修。
        rootSessionId = Some(state.rootSessionId).filter(_.nonEmpty),
        taskStore = Some(resources.taskStore),
        wsSend = Some(state.wsSend),
        readTracker = state.readTracker,
        fileHistory = state.fileHistory,
        parentRef = parentRef,
        depth = depth,
        agentDef = Some(effectiveDef),
        agentLibrary = Some(resources.agentLibrary),
        fileLockManager = Some(resources.fileLockManager),
        fileChangeTracker = Some(resources.fileChangeTracker),
        fileChangeLedger = Some(resources.fileChangeLedger),
        hookEngine = resources.hookEngine,
        hookContext =
          HookContext(sessionId = state.sessionId, projectRoot = effectiveProjectRoot, cwd = effectiveProjectRoot),
        folderId = state.folderId,
        mailboxAddress = state.session.sessionId,
        sharedResources = Some(resources),
        mcpCardCoordinator = Some(resources.mcpCardStore),
        actorSystem = Some(ctx.system),
        messages = state.messages,
        requestId = result.requestId,
        bashConfig = resources.bashResilience,
        // TaskBoard 批 2（§1d 身份接线收尾）：项目任务板身份从 SessionContext 透传
        // 进 ToolContext——TaskBoardTool 权限矩阵的引擎侧判定来源（不信客户端参数）；
        // projectName 同批接通既有空置字段（分发器/节点 spawn 注入 → 节点会话内
        // Node 系工具 project 缺省解析生效，证据 §6-2 空置历史就此终结）。
        flowNodeId = state.session.flowNodeId,
        isDispatcher = state.session.isDispatcher,
        // 节点角色（nrloop 一期 2026-09-12，B1 透传链第三段）：SessionContext.flowNodeRole
        // → ToolContext.flowNodeRole——终态协议角色分支与 ProtocolFootnote
        // 角色分支的引擎侧判据来源（不信客户端参数，与 flowNodeId 同款纪律）。
        flowNodeRole = state.session.flowNodeRole,
        projectName = state.session.projectName,
        // 链级抽象 P2（20260910 process-doc-chain-attribution spec §9.2 项 3）：
        // 链身份随身份三元组同路透传——节点会话内的产出据此在过程文档**文件名
        // 尾段**写链归属 `__<chainId>`（值 = spawn 时刻快照；正文零元数据头，
        // 2026-09-11 作者裁定 R-3）。
        // 分发器/非项目会话/孤立单节点分量 = None（与 payload chainId 同判据）。
        flowChainId = state.session.flowChainId,
        // B5 缺口②（作者 2026-09-17 M-1 裁定，选项①）：会话初始 cwd 信号透传——
        // NodeEngine spawn 点置座椅路径（worktree 节点），其余会话 None。消费单点
        // = BashTool.initialDir（壳层 fail-closed 见 ShellSession.resolveCwdOrFail）。
        sessionCwd = state.session.sessionCwd,
        // 跨设备批（2026-10-25 透传链第三段）：设备项目的会话默认设备上下文——
        // 消费单点 = executeToolInner 的 remoteable 六件默认路由 + Bash cwd 注入。
        // 本机项目/非项目轨 None（现状零变化）。
        sessionDevice = state.session.sessionDevice,
        sessionDeviceWorkspace = state.session.sessionDeviceWorkspace,
        // 会话级模型覆盖（小 LLM 档门批，2026-12-11 作者裁定 ④ 方案 A）：引用形态与
        // `/model` 面板一致（`provider/model`），只在本会话有显式覆盖时给值。
        sessionModelOverride = sessionIdOpt.flatMap(sessionModelOverrides.get).map(c => s"${c.providerId}/${c.model}"),
        // 项目绑定批（2026-11-29）：可信绑定的透传末端——工具面据此满足 fleet 门、
        // 定默认 cwd 并做每次调用的授权再校验（详见 ToolContext.projectBinding）。
        projectBinding = state.session.projectBinding,
        protectedExecutionRoots = if sessionIdOpt.exists(resources.protectedExecutions.contains) then
          val sessions = resources.sessionStore.executionAuthorityRoot
          List(sessions, sessions.getParent.resolve("subagent-tasks"))
        else Nil,
        // 执行身份（2026-12-11 放行批）：角色抉择单点 = `toolExecutionIdentityRole`——
        // 会话层面全放行（temp / bot（含 ask / gitviz / 分发器）/ depth>0 的 subagent），
        // 授权仍在工具侧逐角色 opt-in。无层面命中 ⇒ None（fail-closed）。
        executionIdentity = toolExecutionIdentityRole(
          effectiveDef.name,
          depth,
          isTempSession,
          botRecordOpt.isDefined,
          state.isDispatcher,
          isUserFacingStandaloneBot(
            effectiveDef,
            depth,
            state.isFlowNode,
            delegateSession,
            askSession,
            askGitViz
          ),
          askSession,
          askGitViz,
          delegateSession
        ).map(role => nebflow.core.tools.ToolExecutionIdentity.issue(effectiveDef.name, role)),
        sandbox = sandboxPolicy,
        parentAllowedTools = Some(allowedTools),
        botId = botRecordOpt.map(_.id)
      )
      _ <- sessionIdOpt.filter(resources.protectedExecutions.contains).traverse_ { sid =>
        val execution = resources.protectedExecutions(sid)
        execution.authority.observeChain(sid, execution.admission.executionId).flatMap {
          case nebflow.shared.ExecutionChainObservation.Verified(chain)
              if chain.attemptId == execution.admission.attemptId &&
                chain.incarnationId == execution.admission.incarnationId && chain.phase == "decided" =>
            val expected = result.toolCalls.map { call =>
              chain.intents.values.find(i =>
                i.modelCallId == call.id && i.tool == call.name &&
                  i.arguments == Json.fromJsonObject(call.input)
              )
            }
            val allPrepared = expected.forall(
              _.exists(i => Set("prepared", "outcome").contains(chain.operations.getOrElse(i.operationId, "")))
            ) &&
              expected.flatten.map(_.operationId).distinct.size == chain.intents.size
            val supported = result.toolCalls.forall { call =>
              val path = call.input("file_path").flatMap(_.asString).getOrElse("")
              val extension = path.split('.').lastOption.getOrElse("").toLowerCase
              call.name == "Read" && path.nonEmpty &&
              !Set("png", "jpg", "jpeg", "gif", "webp", "bmp").contains(extension) &&
              call.input("device").isEmpty
            }
            if droppedCalls.nonEmpty || expected.size != chain.intents.size || !allPrepared || !supported ||
              toolCtx.sessionDevice.nonEmpty || (toolCtx.hookEngine ne nebflow.core.hooks.HookEngine.noop)
            then IO.raiseError(new IllegalStateException("unsupported-or-unprepared-tool-batch"))
            else IO.unit
          case _ => IO.raiseError(new IllegalStateException("execution-review-required"))
        }
      }
      runTool = (call: ToolCall) =>
        val skipStreaming = call.name == "AskUserQuestion"
        val callCtx = toolCtx.copy(toolCallId = call.id)
        // pi-logic 接线点 9：单调用起点审计行（与 ToolStart 帧位同步——纯增日志）。
        val modelCall = result.toolCalls.find(_.id == call.id).getOrElse(call)
        IO(piBridge.toolStart(modelCall.id, modelCall.name)) *>
          ((if !skipStreaming then
              emitStreamIO(
                state.wsSend,
                AgentStreamEvent.ToolStart(nebflow.core.summarizeToolCall(modelCall)),
                isSubagent,
                sessionIdOpt
              )
            else IO.unit) *>
            (
              // WebSearch P0: kimi's native $web_search round-trip — the caller
              // echoes the model's arguments back VERBATIM as the tool result
              // (Moonshot semantics: the search then runs server-side next
              // round). Pure echo, zero side effects — bypasses the permission
              // system (an Ask here would deadlock the round-trip on a
              // synthetic tool the user never configured).
              if sessionIdOpt.exists(resources.protectedExecutions.contains) then
                protectedRead(call, callCtx, resources, sessionIdOpt.get)
              else if call.name == nebflow.llm.SearchProviderResolver.KimiWebSearchToolName then
                IO.delay(
                  NebflowLogger
                    .forName("nebflow.agent")
                    .infoSync(
                      s"[${agentDef.name}] kimi native web search round-trip (echo ${call.rawArguments
                          .map(_.length)
                          .getOrElse(0)} chars)"
                    )
                ).as(ToolExecResult(nebflow.llm.SearchProviderResolver.kimiEchoContent(call)))
                  .flatTap(r => logToolStructured(call, callCtx, r))
              else
                permissionDecision(resources, call, sessionIdOpt.getOrElse(""), callCtx)
                  .flatMap {
                    case PermissionDecision.Allow =>
                      // 2026-09-10 卡死判据换轴：工具**开始**点——记当前工具相位
                      // （名字 + 起始时刻）供 TaskStuckWatcher 判「单个工具调用持续
                      // 超阈且 turn 未完成」。复用既有 touchRegistryActivity 写入路径
                      // （不新开第二条 registry 写路径），并同时刷新 agent 侧活动戳
                      // ——「agent 正在执行工具」本身就是 agent 侧活动。
                      // 批量工具（parTraverse）并发起步：登记为最后起步者，同一批次
                      // 内各 call 的起始时刻相差毫秒级，对 10min 档判据无实质影响。
                      touchRegistryActivity(
                        resources,
                        sessionIdOpt,
                        AgentStatus.Processing,
                        toolStarting = Some((call.name, System.currentTimeMillis())),
                        // R6（取消静默死锁修复批 2026-09-10）：工具自己声明的授权时长
                        // （入参 `timeout`，只读声明值）随工具相位一并登记 —— 判据据此
                        // 尊重「命令被允许跑多久」，不再对带长授权的前台命令误杀。
                        toolDeadlineMs = nebflow.shared.Defaults.declaredToolTimeoutMs(call.input),
                        toolCallId = Some(call.id)
                      ) *>
                        // 审计 20260903 子项①：工具执行期心跳包裹（仅实际执行段——
                        // 权限 Ask/AskUserQuestion 等待由前端 askUser 处理器既有
                        // 「抑制 timer」契约覆盖，包裹会反向重武装 timer，故排除）。
                        withToolHeartbeat(nebflow.core.summarizeToolCall(call), state.wsSend, isSubagent, sessionIdOpt)(
                          withAuthoritativeFallbackGuard(call, callCtx, resources, state, sessionIdOpt)(
                            executeTool(call, callCtx)
                          )
                        )
                    case PermissionDecision.Ask =>
                      askUserPermission(call, state, resources, permissionDeferredRef, permissionDenialsRef, callCtx)
                    case PermissionDecision.Deny(reason) =>
                      // cu-write-gate 批：写类卡前拒绝（开关关/宿主/禁区/熔断/目标缺失）
                      // ——不出卡、不执行，回执给模型（判定链已落审计）。
                      val r = ToolExecResult(reason, isError = true)
                      logToolStructured(call, callCtx, r).as(r)
                    case PermissionDecision.AskMcp(outcome) =>
                      askMcpPermission(
                        call,
                        outcome,
                        state,
                        resources,
                        mcpPermissionAnswerRef,
                        permissionDenialsRef,
                        callCtx
                      )
                  }
            ) .map(r => (call, r)).attempt
            .flatMap {
              case Right(pair) => IO.pure(pair)
              case Left(e) if sessionIdOpt.exists(resources.protectedExecutions.contains) => IO.raiseError(e)
              case Left(e) =>
                val r = ToolExecResult(s"Tool error: ${e.getMessage}", isError = true)
                logToolStructured(call, callCtx, r).as((call, r))
            }
            .flatTap { (call, r) =>
              // dynload-layer2 阶段 1（观测面）：动态面工具（plugin MCP 前缀 / 插件
              // 引擎动词）的真实 tool_use 落观测事件——纯日志零行为（判据单点
              // DynLoadObservation.isDynamicFaceTool；无 sessionId 不记）。
              val dynCallObserve =
                sessionIdOpt.filter(_ => nebflow.core.plugin.DynLoadObservation.isDynamicFaceTool(call.name)) match
                  case Some(sid) =>
                    IO(nebflow.core.plugin.DynLoadObservation.observeDynamicToolCall(sid, call.name, !r.isError))
                  case None => IO.unit
              // pi-logic 接线点 9：单调用收束审计行（与 ToolEnd 帧位同步——纯增日志）。
              dynCallObserve *> IO(piBridge.toolEnd(call.id, r.isError)) *>
                (if call.name != "AskUserQuestion" then
                   val summary = summarizeToolResult(call, r.content)
                   val frontendContent = r.frontendContent.getOrElse(r.content)
                   emitStreamIO(
                     state.wsSend,
                     AgentStreamEvent.ToolEnd(
                       nebflow.core.summarizeToolCall(call),
                       summary,
                       frontendContent,
                       r.isError,
                       input = Some(call.input)
                     ),
                     isSubagent,
                     sessionIdOpt
                   )
                 else IO.unit)
            }
            .flatMap { (call, r) =>
              if sessionIdOpt.exists(resources.protectedExecutions.contains) then IO.pure((call, r))
              else ToolResultGuard.guardResult(call, r, state.sessionId.getOrElse("default")).map(r => (call, r))
            })
      freshResults <-
        if sessionIdOpt.exists(resources.protectedExecutions.contains) then filteredCalls.traverse(runTool)
        else filteredCalls.parTraverse(runTool)
      _ <-
        if isSubagent then sessionIdOpt.fold(IO.unit)(sid => maybeEmitLiveDiffStats(sid, state.wsSend, freshResults))
        else IO.unit
      guardedBatch <-
        if sessionIdOpt.exists(resources.protectedExecutions.contains) then IO.pure(freshResults)
        else ToolResultGuard.guardBatch(freshResults, state.sessionId.getOrElse("default"))
      droppedResults <- droppedCalls.traverse { call =>
        val r = ToolExecResult(s"Tool not available: ${call.name}", isError = true)
        logToolStructured(call, toolCtx, r).as((call, r))
      }
      delegationDetails = normalizedCalls
        .zip(result.toolCalls)
        .collect {
          case (actual, original) if actual.name != original.name =>
            original.id -> Json.obj(
              "tool" -> actual.name.asJson,
              "path" -> actual.input("file_path").getOrElse(Json.Null),
              "device" -> actual.input("device").getOrElse(state.session.sessionDevice.asJson)
            )
        }
        .toMap
      originalCallsById = result.toolCalls.map(c => c.id -> c).toMap
      // bgguard 批（fixbgdup 第 2 阶段 · 裁定 2026-12-01）护栏 2 接线点：
      // 助手文本谎报某后台任务完成而引擎侧它仍在跑 ⇒ 本批第一条工具结果的 LLM 可见
      // 内容开头追加固定纠正文案（[[BgFabricationGuard.applyToBatch]]）——不拦工具、
      // 不改 isError；同一任务一轮只纠一次。loopEvents 仍吃**未纠正**原批（环检测
      // 不消费纠正前缀，判据零漂移）。
      correctedBatch <- BgFabricationGuard.applyToBatch(
        sessionIdOpt,
        result.text,
        guardedBatch ++ droppedResults
      )
      transcriptResults = correctedBatch.map { (call, output) =>
        (originalCallsById.getOrElse(call.id, call), output)
      }
      // ── Block 3 循环检测器（supervision trio §D2-A，2026-08-27）────────
      // guardBatch 之后、ToolsComplete 之前的单一 choke point——一切 kind 的
      // AgentActor 工具轮都过此环。Root 例外（D3）：depth==0 的 L1 降级为
      // L0 警告（root turn 不自动终止，错误由用户裁决）。
      loopCfg <- nebflow.core.processor.LoopGuard.loadConfig
      loopEvents = (guardedBatch ++ droppedResults).map { (call, r) =>
        nebflow.core.processor.LoopGuard.RoundEvent(
          toolName = call.name,
          args = Json.fromJsonObject(call.input),
          isError = r.isError,
          errorText = if r.isError then r.content.take(160) else "",
          permissionDenied = r.isError &&
            r.content.startsWith(s"Tool ${call.name} is denied by the session permission policy")
        )
      }
      (loopCounters, loopVerdictRaw) = nebflow.core.processor.LoopGuard.evaluate(
        loopEvents,
        // turnKey = 逻辑 turn 纪元（loopTurnKey）——currentTurnId 是每次 dispatch
        // 都 +1 的序号（wiring 实证：一轮工具 = 一个新 currentTurnId，S1 永不
        // 累计、S3 假命中），不能用。
        state.loopTurnKey.toString,
        state.loopCounters,
        loopCfg,
        // R-text：本轮助手文本输出（复读检测；result.text 为该轮全文）
        assistantText = result.text
      )
      // ── loop-guard v2 二期 + 作者裁定 Q1/Q2 接线（修复接线倒挂）────────
      // 作用域：仅 depth == 0（主会话 / Bot / Temp）在命中 Freeze/Terminate 时
      // 先问 LoopJudgeLeg（必须先于 downgradeForRoot，否则 root 永远被提前降级为
      // Warn 而进不去小模型）；depth > 0 子会话/Delegate 严格维持确定性硬阈值与
      // fail-closed 终止/冻结，不走 fail-open 的 LoopJudgeLeg。
      //
      // Root 判词处理：Pass / RewindInject / Unavailable → 放行（Warn，其中
      // RewindInject 携带回滚边界与注入消息）；Escalate → 交由 downgradeForRoot
      // 按 rootFreezeExempt 决定是否仍降级为 Warn（rootFreezeExempt=true 时永不冻结）。
      judgeEnabled = loopCfg.judgeEnabled
      judgeScopeEnabled = judgeEnabled && depth == 0
      judgeLeg =
        if !judgeScopeEnabled then None
        else
          resources.loopJudgeKernelOverride
            .map(nebflow.llm.decision.LoopJudgeLeg.withKernelCall(_, loopCfg.judgeTimeoutMs))
            .orElse(
              nebflow.llm.decision.LoopJudgeLeg.fromRegistry(
                resources.providerRegistry,
                loopCfg.judgeTimeoutMs
              )
            )
      loopJudgeOutcome: Option[nebflow.llm.decision.LoopVerdict] <-
        loopVerdictRaw match
          case f: nebflow.core.processor.LoopGuard.Verdict.Freeze if judgeScopeEnabled =>
            judgeLeg match
              case Some(judge) =>
                val evidence = nebflow.llm.decision.LoopJudgeLeg.Evidence(
                  sessionId = state.sessionId.getOrElse(""),
                  depth = depth,
                  taskSummary = summarizeRecentTaskText(state),
                  trace = condensedTrace(state),
                  focusFp = crossTurnFocusFp(loopEvents),
                  focusTool = crossTurnFocusTool(loopEvents, f.msg),
                  focusError = crossTurnFocusError(loopEvents),
                  messageCount = state.messages.size,
                  turnStartMessageIdx = turnStartMessageCount(state),
                  irreversibleSideEffectsInFocus = irreversibleSideEffectsBetween(state, turnStartMessageCount(state))
                )
                judge.judge(evidence).map(Some(_))
              case None =>
                // judge 开但 registry 缺席（测试降级装配）⇒ fail-open 放行。
                NebflowLogger
                  .forName("nebflow.agent")
                  .warn("[loop-judge] enabled but no registry — fail-open release") *>
                  IO.pure(Some(nebflow.llm.decision.LoopJudgeLeg.Unavailable))
          case t: nebflow.core.processor.LoopGuard.Verdict.Terminate if judgeScopeEnabled =>
            // L1 终止同样先问小模型（仅 depth == 0：判非循环则放行；真循环回滚）。
            judgeLeg match
              case Some(judge) =>
                val evidence = nebflow.llm.decision.LoopJudgeLeg.Evidence(
                  sessionId = state.sessionId.getOrElse(""),
                  depth = depth,
                  taskSummary = summarizeRecentTaskText(state),
                  trace = condensedTrace(state),
                  focusFp = t.fp,
                  focusTool = loopEvents
                    .find(e =>
                      nebflow.core.processor.LoopGuard
                        .fingerprint(e.toolName, e.args) == t.fp
                    )
                    .map(_.toolName)
                    .getOrElse("unknown"),
                  focusError = loopEvents.filter(e => e.isError).map(_.errorText).mkString(" | "),
                  messageCount = state.messages.size,
                  turnStartMessageIdx = turnStartMessageCount(state),
                  irreversibleSideEffectsInFocus = irreversibleSideEffectsBetween(state, turnStartMessageCount(state))
                )
                judge.judge(evidence).map(Some(_))
              case None =>
                NebflowLogger
                  .forName("nebflow.agent")
                  .warn("[loop-judge] enabled but no registry — fail-open release") *>
                  IO.pure(Some(nebflow.llm.decision.LoopJudgeLeg.Unavailable))
          case _ => IO.pure(None)
      verdictAfterJudge: nebflow.core.processor.LoopGuard.Verdict =
        (loopVerdictRaw, loopJudgeOutcome) match
          case (f: nebflow.core.processor.LoopGuard.Verdict.Freeze, Some(judgeV)) =>
            judgeV match
              // 真循环（小模型确认）→ 保留 Freeze（后续仍受 rootFreezeExempt 约束）
              case _: nebflow.llm.decision.LoopJudgeLeg.EscalateVerdict => f
              // 判非循环 / 回滚 / 不可用 → 全部放行（回滚经 loopJudgeOutcome 交给 handler）
              case _ =>
                NebflowLogger
                  .forName("nebflow.agent")
                  .info(
                    s"[loop-judge] freeze suppressed by judge verdict: ${nebflow.llm.decision.LoopJudgeLeg.wire(judgeV)}"
                  )
                nebflow.core.processor.LoopGuard.Verdict.Warn(
                  s"loop guard suspected a loop (original verdict: ${f.msg.take(160)}) — released by the small-model judge"
                )
          case (t: nebflow.core.processor.LoopGuard.Verdict.Terminate, Some(judgeV)) =>
            judgeV match
              case _: nebflow.llm.decision.LoopJudgeLeg.EscalateVerdict => t
              case _ =>
                NebflowLogger
                  .forName("nebflow.agent")
                  .info(
                    s"[loop-judge] terminate suppressed by judge verdict: ${nebflow.llm.decision.LoopJudgeLeg.wire(judgeV)}"
                  )
                nebflow.core.processor.LoopGuard.Verdict.Warn(
                  s"loop guard suspected a loop (original verdict: ${t.msg.take(160)}) — released by the small-model judge"
                )
          case (v, _) => v
      effectiveVerdict = nebflow.core.processor.LoopGuard.downgradeForRoot(verdictAfterJudge, depth, loopCfg)
      _ <-
        // Root 降级留痕（loop-guard v2 一期）：仅当小模型未拦截（Escalate 或 judge 关闭）
        // 且 rootFreezeExempt=true 时在此兜底降级并可见留痕。
        if effectiveVerdict != verdictAfterJudge then
          NebflowLogger
            .forName("nebflow.agent")
            .warn(s"[loop-guard] root session (depth=0) verdict downgraded to warning: $verdictAfterJudge")
        else IO.unit
      _ <- effectiveVerdict match
        case f: nebflow.core.processor.LoopGuard.Verdict.Freeze =>
          // L2：单条 ToolsComplete(freezeAfter)——handler 组装/持久化/计数器写回
          // 后不续轮，转冻结（loopDetected 广播 + 父通知 + enterFrozen(Loop)）。
          // 不用独立的 LoopFreezeDetected 消息：ToolsComplete 链式 dispatch 会
          // 递增 currentTurnId，后续消息 stale 丢弃，冻结永不落地（wiring 实证）。
          ctx.self ! ToolsComplete(
            transcriptResults,
            result.text,
            replyTo,
            None,
            result.thinking,
            result.thinkingSignature,
            loopCounters = Some(loopCounters),
            freezeAfter = Some(f.msg),
            delegatedTo = delegationDetails
          )
        case t: nebflow.core.processor.LoopGuard.Verdict.Terminate =>
          // L1：turn 以 LoopDetected 失败——不投 ToolsComplete，走 LlmFailed fatal
          // 链（supervisor notify / team 成员父 ExternalEvent(failed) / Done / 持久化）。
          // 计数器（含 terminatedFps）随 LlmFailed 写回——后续 turn 同 fp 复发
          // → recurrence → L2 冻结。
          //
          // 2026-11-02「误杀整批」批 ③：终止前把**本轮已产出的文本**随错误带出
          // （salvagedText）——它进不了 transcript（本路径不投 ToolsComplete），
          // fatal 链会把它拼进 AgentError.message ⇒ 节点 results/<nodeId>.md /
          // WS error 帧 / 父会话失败载荷三面可见，整批工作不再随一条卡死的命令
          // 一起蒸发。工具批的产物（文件、命令输出）本就在盘上，文本是唯一
          // 会凭空消失的那部分。
          ctx.self ! AgentCommand.LlmFailed(
            LoopDetectedError(t.msg, salvagedText = result.text),
            replyTo,
            state.currentTurnId,
            Some(loopCounters)
          )
        case w: nebflow.core.processor.LoopGuard.Verdict.Warn =>
          // L0：正常续轮 + loopReminder（下一轮 user system-reminder 注入，D3）。
          // loop-guard v2 二期：小模型判 RewindInject ⇒ 回滚 + 注入的执行载荷随
          // ToolsComplete 带给 handler（在消息组装点锁内执行截断与注入）。
          val rewind = loopJudgeOutcome.collect { case r: nebflow.llm.decision.LoopJudgeLeg.RewindInjectVerdict =>
            r
          }
          ctx.self ! ToolsComplete(
            transcriptResults,
            result.text,
            replyTo,
            None,
            result.thinking,
            result.thinkingSignature,
            loopReminder = Some(nebflow.core.processor.LoopGuard.reminderMessage(w)),
            loopCounters = Some(loopCounters),
            loopRewindTo = rewind.map(_.boundaryMessageIdx),
            loopInjectMessage = rewind.map(_.continueMessage),
            delegatedTo = delegationDetails
          )
        case nebflow.core.processor.LoopGuard.Verdict.Pass =>
          ctx.self ! ToolsComplete(
            transcriptResults,
            result.text,
            replyTo,
            None,
            result.thinking,
            result.thinkingSignature,
            loopCounters = Some(loopCounters),
            delegatedTo = delegationDetails
          )
      // P0 阶段 3：工具执行完成——touch 活动戳（长工具执行期间流已结束，
      // 若无此 touch 会被误判卡死；下轮 LLM 调用开始会再次 mark Processing）。
      // 2026-09-10 换轴：clearToolPhase=true → 批次完成即清工具相位（新判据的
      // 主轴是「单个工具调用持续超阈」，批次结束必须归零，否则下一轮 LLM 期间
      // 会带着过期相位被误判）。
      // Block 3：同点镜像 loopStreak/loopRounds（AgentControl list 的 loop×N）。
      // stuck 自动恢复批 P1（2026-09-11）：同点镜像 LoopGuard 跨轮指纹**只读投影**
      // （loopStrikeCount/lastLoopFp，设计 §3.4 互斥点 2）——投影口径单点 =
      // [[AgentCore.projectLoopCounters]]，不在此二次派生。**只读不回流判据**：
      // 两个新字段都不进任何判死不等式，只供 watcher 识别「恢复 → 立刻又被
      // LoopGuard 冻结」的自激循环（停恢复链的互斥信号）。
      _ <- touchRegistryActivity(
        resources,
        sessionIdOpt,
        AgentStatus.Processing,
        clearToolPhase = true,
        modelSlot = state.slotModelPin.map(_.slot)
      ) *>
        sessionIdOpt.fold(IO.unit) { sid =>
          resources.agentRegistry.update { m =>
            m.get(sid) match
              case Some(rec) =>
                val (strikeCount, lastFp) = AgentCore.projectLoopCounters(loopCounters)
                m.updated(
                  sid,
                  rec.copy(
                    loopStreak = loopCounters.streakCount,
                    loopRounds = loopCounters.repeatStreak,
                    loopStrikeCount = strikeCount,
                    lastLoopFp = lastFp
                  )
                )
              case None => m
          }
        }
    yield ()

    for _ <- ctx.forkTurn(io.handleErrorWith { e =>
        val msg = Option(e.getMessage).getOrElse(e.getClass.getSimpleName)
        state.sessionId.flatMap(resources.protectedExecutions.get) match
          case Some(execution) =>
            val admission = execution.admission
            execution.authority.observeChain(admission.sessionId, admission.executionId).flatMap {
              case nebflow.shared.ExecutionChainObservation.Verified(current) =>
                val id = java.util.UUID.randomUUID().toString
                execution.authority
                  .transition(
                    nebflow.shared.ExecutionTransition(
                      admission.sessionId,
                      admission.executionId,
                      id,
                      id,
                      current.ref,
                      admission.attemptId,
                      admission.incarnationId,
                      nebflow.shared.ExecutionEvent.Suspended(
                        if msg.contains("受保护执行模式下的 Ask 委托暂未支持") then "受保护执行模式下的 Ask 委托暂未支持"
                        else "tool-pipeline-review-required"
                      )
                    )
                  )
                  .flatMap(result =>
                    NebflowLogger
                      .forName("nebflow.agent")
                      .warn(s"Protected tool pipeline suspended: $msg; commit=$result")
                  )
              case _ => NebflowLogger.forName("nebflow.agent").warn(s"Protected tool pipeline requires review: $msg")
            }
          case None =>
            NebflowLogger.forName("nebflow.agent").warn(s"pipeToolExecutions failed (this should be rare): $msg") *>
              PiLoopWiring.crashTailIO(piBridge, state.execution.currentTurnId) *>
              (ctx.self ! LlmFailed(
                ToolPipelineError(s"Tool execution pipeline failed: $msg"),
                replyTo,
                state.currentTurnId
              ))
        end match
      })
    yield
      // loopCounters 不在此写回——它在 forkTurn 的异步 IO 内计算，行为返回时
      // 尚不可见；经 ToolsComplete.loopCounters 由 handler 应用（见上）。
      val updatedState = state
        .copy(execution = state.execution.copy(turnIdx = nextTurnIdx))
        .withLastDispatch(Some(LastDispatch(isToolExecution = true, Some(result))))
      processing(agentDef, resources, depth, parentRef, updatedState)
    end for

  end pipeToolExecutions

  /**
   * 权限判定（permshield S1 / 2026-09-13 作者重裁「候选 B」）：档位只有一个来源 ——
   * 应用级全局持久值（`SharedResources.effectiveSafetyMode` → `nebflow.json` 的
   * `safety.defaultMode`）。会话级覆盖桶已删除，故本判定**不接受会话参数**：
   * 任何会话/子代理/流程节点在同一时刻读到同一个档位。
   *
   * 判定顺序：可逆（按档位规则）→ 直接放行；否则 → 出确认卡（Ask）。
   * （此前的 `deny`/`allow` 工具名单来自每会话 `PermissionPolicy`，全仓从未有写入点
   * ——恒空，随桶一并删除；`Deny` 分支因此不可达，已移除。）
   *
   * P0-1 / P-M1（2026-09-20）插点：**MCP / ScriptTool 面**在 `isReversible` 之前改走
   * `McpToolGate.decide`（面判定为 None 的内置工具 ⇒ 上述原路径逐字不变）。
   */
  /** Protected dispatch currently supports only local text Read with an empty hook engine. */
  private[agent] def protectedRead(
    call: ToolCall,
    toolCtx: ToolContext,
    resources: SharedResources,
    sessionId: String,
    read: (JsonObject, ToolContext) => IO[Either[ToolError, String]] = ReadTool.call
  ): IO[ToolExecResult] =
    val handle = resources.protectedExecutions.get(sessionId)
    val runner = resources.protectedRunners.get(sessionId)
    val path = call.input("file_path").flatMap(_.asString).getOrElse("")
    val image =
      Set("png", "jpg", "jpeg", "gif", "webp", "bmp").contains(path.split('.').lastOption.getOrElse("").toLowerCase)
    if call.name != "Read" || image || path.isEmpty || toolCtx.sessionDevice.nonEmpty ||
      call.input("device").nonEmpty || (toolCtx.hookEngine ne nebflow.core.hooks.HookEngine.noop)
    then IO.raiseError(new IllegalStateException("unsupported-boundary"))
    else
      (handle, runner) match
        case (Some(execution), Some(owner)) =>
          execution.authority.observeChain(sessionId, execution.admission.executionId).flatMap {
            case nebflow.shared.ExecutionChainObservation.Verified(state)
                if state.attemptId == execution.admission.attemptId && state.incarnationId == execution.admission.incarnationId &&
                  state.phase == "decided" =>
              val previous = state.intents.values
                .find(i =>
                  i.modelCallId == call.id && i.tool == call.name &&
                    i.arguments == Json.fromJsonObject(call.input)
                )
                .flatMap(i => state.outcomes.get(i.operationId))
              previous match
                case Some(value) =>
                  (
                    value.hcursor.get[String]("content"),
                    value.hcursor.get[Boolean]("isError"),
                    value.hcursor.get[Option[String]]("frontendContent")
                  ) match
                    case (Right(content), Right(isError), Right(frontend))
                        if value.hcursor.downField("imageBlocks").focus.contains(Json.Null) =>
                      IO.pure(ToolExecResult(content, isError = isError, frontendContent = frontend))
                    case _ => IO.raiseError(new IllegalStateException("stored-tool-outcome-invalid"))
                case None => protectedReadFresh(call, toolCtx, resources, sessionId, execution, owner, read)
            case _ => IO.raiseError(new IllegalStateException("execution-review-required"))
          }
        case _ => IO.raiseError(new IllegalStateException("runner-unavailable"))

    end if

  end protectedRead

  private def protectedReadFresh(
    call: ToolCall,
    toolCtx: ToolContext,
    resources: SharedResources,
    sessionId: String,
    execution: nebflow.core.ProtectedExecutionHandle,
    owner: ExecutionCommitStore#RunnerHandle,
    read: (JsonObject, ToolContext) => IO[Either[ToolError, String]]
  ): IO[ToolExecResult] =
    permissionDecision(resources, call, sessionId, toolCtx).flatMap {
      case PermissionDecision.Allow =>
        val admission = execution.admission
        def command(ref: nebflow.shared.ExecutionCommitRef, event: nebflow.shared.ExecutionEvent) =
          val id = java.util.UUID.randomUUID().toString
          nebflow.shared.ExecutionTransition(
            sessionId,
            admission.executionId,
            id,
            id,
            ref,
            admission.attemptId,
            admission.incarnationId,
            event
          )
        for
          observed <- execution.authority.observeChain(sessionId, admission.executionId)
          current <- observed match
            case nebflow.shared.ExecutionChainObservation.Verified(value) => IO.pure(value)
            case _ => IO.raiseError(new IllegalStateException("execution-review-required"))
          intent <- current.intents.values.find(i =>
            i.modelCallId == call.id && i.tool == call.name &&
              i.arguments == Json.fromJsonObject(call.input)
          ) match
            case Some(value) => IO.pure(value)
            case None => IO.raiseError(new IllegalStateException("intent-mismatch"))
          value <- cats.effect.Deferred[IO, ToolExecResult]
          permission <- permissionDecision(resources, call, sessionId, toolCtx)
          _ <- permission match
            case PermissionDecision.Allow => IO.unit
            case _ => IO.raiseError(new IllegalStateException("permission-boundary-unsupported"))
          started <- owner.dispatch(
            command(current.ref, nebflow.shared.ExecutionEvent.ToolStarted(intent.operationId)),
            intent
          ) {
            read(call.input, toolCtx).flatMap {
              case Right(content) => value.complete(ToolExecResult(content)).void
              case Left(error) => value.complete(ToolExecResult(error.message, isError = true)).void
            }
          }
          receipt <- started match
            case Right((_, receipt)) => IO.pure(receipt)
            case Left(result) => IO.raiseError(new IllegalStateException(s"dispatch-unconfirmed: $result"))
          completed <- receipt.await
          result <- completed match
            case cats.effect.kernel.Outcome.Succeeded(_) => value.get
            case _ => IO.raiseError(new IllegalStateException("tool-outcome-unknown"))
          beforeOutcome <- execution.authority.observeChain(sessionId, admission.executionId)
          outcomeRef <- beforeOutcome match
            case nebflow.shared.ExecutionChainObservation.Verified(state) => IO.pure(state.ref)
            case _ => IO.raiseError(new IllegalStateException("execution-review-required"))
          installed <- owner.outcome(
            command(
              outcomeRef,
              nebflow.shared.ExecutionEvent.ToolOutcome(
                intent.operationId,
                Json.obj(
                  "content" -> result.content.asJson,
                  "isError" -> result.isError.asJson,
                  "frontendContent" -> result.frontendContent.asJson,
                  "imageBlocks" -> Json.Null
                )
              )
            ),
            receipt
          )
          _ <- installed match
            case _: nebflow.shared.ExecutionCommitResult.Committed => IO.unit
            case _ => IO.raiseError(new IllegalStateException(s"outcome-unconfirmed: $installed"))
        yield result
        end for
      case _ => IO.raiseError(new IllegalStateException("permission-boundary-unsupported"))
    }

  private[agent] enum PermissionDecision:
    case Allow, Ask

    /**
     * P0-1（spec §2.3）：MCP / ScriptTool 面命中审批门且需出卡 —— 携带门判定结果供
     * 卡面构造（tier / declared / hostBanner / 遮蔽摘要）与审计使用。
     */
    case AskMcp(outcome: nebflow.core.McpGateOutcome)

    /**
     * cu-write-gate 批（2026-12-02）：写类动词在**卡之前**的拒绝（全局开关关/宿主
     * 永拒/禁区/熔断/目标缺失）——不出卡、不发起系统调用，reason = 面向模型的回执
     * （判定码前缀，判定链已落审计）。
     */
    case Deny(reason: String)

  private def effectiveAuthoritativeCwd(call: ToolCall, toolCtx: ToolContext): Option[String] =
    call
      .input("cwd")
      .flatMap(_.asString)
      .map(_.trim)
      .filter(_.nonEmpty)
      .orElse(toolCtx.sessionCwd.map(_.trim).filter(_.nonEmpty))
      .orElse(toolCtx.projectBinding.filter(_.isLocal).map(_.projectRoot.trim).filter(_.nonEmpty))
      .orElse(Option(toolCtx.projectRoot).map(_.trim).filter(_.nonEmpty))

  /**
   * 权威文件配置的唯读取点。providerRegistry 可能缺席（测试夹具以 null 装配
   * SharedResources；生产宿主装配恒非空）——与 SharedResources 内部的
   * `providerRegistry match { case null => … }` 容忍先例同判：缺席 ⇒ 回落默认集，
   * 不抛 NPE。零生产行为变化（生产永远走 registry 热读分支）。
   */
  private def authoritativeConfigOf(resources: SharedResources): IO[nebflow.core.tools.AuthoritativeFilesConfig] =
    resources.providerRegistry match
      case null => IO.pure(nebflow.core.tools.AuthoritativeFilesConfig.fromJsonOpt(None))
      case reg =>
        reg.currentConfig.map(cfg => nebflow.core.tools.AuthoritativeFilesConfig.fromJsonOpt(cfg.authoritativeFiles))

  private def withAuthoritativeFallbackGuard(
    call: ToolCall,
    toolCtx: ToolContext,
    resources: SharedResources,
    state: AgentState,
    sessionIdOpt: Option[String]
  )(exec: IO[ToolExecResult]): IO[ToolExecResult] =
    if call.name != "Bash" then exec
    else
      for
        authConfig <- authoritativeConfigOf(resources)
        role = nebflow.core.tools.AuthoritativeWritePolicy.SessionRole.fromToolContext(toolCtx)
        cwdOpt = effectiveAuthoritativeCwd(call, toolCtx)
        gateDecision = nebflow.core.tools.AgentInstructionWriteGate.evaluate(call, role, authConfig, cwdOpt)
        sid = sessionIdOpt.getOrElse("")
        agentName = toolCtx.agentDef.map(_.name).getOrElse("agent")
        rootSid = Option(state.session.rootSessionId).filter(_.nonEmpty).orElse(sessionIdOpt)
        res <- nebflow.core.tools.AuthoritativeFallbackGuard.wrapExecution(
          call = call,
          role = role,
          gateDecision = gateDecision,
          config = authConfig,
          cwdOpt = cwdOpt,
          projectRoot = Option(toolCtx.projectRoot).map(_.trim).filter(_.nonEmpty),
          sessionId = sid,
          agentName = agentName,
          onRollback = ev =>
            state
              .wsSend(
                Json.obj(
                  "type" -> "authoritativeFileReverted".asJson,
                  "sessionId" -> sid.asJson,
                  "rootSessionId" -> rootSid.asJson,
                  "agent" -> agentName.asJson,
                  "file" -> ev.protectedLabel.asJson,
                  "path" -> ev.path.asJson,
                  "deleted" -> ev.deleted.asJson,
                  "message" -> ev.message.asJson
                )
              )
              .handleErrorWith(_ => IO.unit)
        )(exec)
      yield res

  private def auditAuthoritativeRootWrite(
    call: ToolCall,
    matched: nebflow.core.tools.AuthoritativeFiles.ProtectedMatch,
    sessionId: String,
    toolContext: ToolContext
  ): IO[Unit] =
    val targetDeviceOpt = nebflow.core.tools.RealDiffPreview.resolveTargetDevice(call, Some(toolContext))
    nebflow.core.tools.RealDiffPreview
      .previewIO(call, targetDeviceOpt, includeBashUnavailable = true)
      .flatMap { previewOpt =>
        val targetPath = nebflow.core.tools.RealDiffPreview.targetPathOf(call)
        val diffSummary = previewOpt match
          case Some(nebflow.core.tools.RealDiffPreview.PreviewResult.UnifiedDiff(text, added, removed)) =>
            s"diff(+${added}/-${removed}):\n$text"
          case Some(nebflow.core.tools.RealDiffPreview.PreviewResult.NewFile(text, added)) =>
            s"new_file(+${added}):\n$text"
          case Some(nebflow.core.tools.RealDiffPreview.PreviewResult.Unavailable(reason)) =>
            s"unavailable($reason)"
          case None => "none"
        nebflow.shared.NebflowLogger
          .forName("nebflow.audit")
          .info(
            s"[authoritative-root-write] session=$sessionId tool=${call.name} target=$targetPath protected=${matched.label} $diffSummary"
          )
      }
      .handleErrorWith(_ => IO.unit)

  private[agent] def permissionDecision(
    resources: SharedResources,
    call: ToolCall,
    sessionId: String,
    toolContext: ToolContext
  ): IO[PermissionDecision] =
    for
      mode <- resources.effectiveSafetyModeFor(Some(sessionId))
      authConfig <- authoritativeConfigOf(resources)
      role = nebflow.core.tools.AuthoritativeWritePolicy.SessionRole.fromToolContext(toolContext)
      cwdOpt = effectiveAuthoritativeCwd(call, toolContext)
      decision <-
        if call.name == "Bash" && call
            .input("command")
            .flatMap(_.asString)
            .exists(_.toLowerCase(java.util.Locale.ROOT).contains("memory.md"))
        then IO.pure(PermissionDecision.Deny("拒绝 Bash 命令：命令涉及 Memory.md；只能通过 case 校验后的专用文件写入路径修改。"))
        else
          nebflow.core.tools.AgentInstructionWriteGate.evaluate(call, role, authConfig, cwdOpt) match
            case nebflow.core.tools.AuthoritativeWritePolicy.WritePolicyDecision.RequireCard(matched) =>
              // Opaque Bash write targets retain the existing fail-closed gray-zone judge behavior.
              val isBash = call.name == "Bash"
              val ambiguous = isBash &&
                nebflow.core.tools.RuleGuardJudge
                  .writeGateAmbiguous(call.input("command").flatMap(_.asString).getOrElse(""))
              (nebflow.core.tools.RuleGuardJudge.current, ambiguous) match
                case (Some(face), true) =>
                  val userIntent = toolContext.messages
                    .filter(m => m.role == MessageRole.User)
                    .lastOption
                    .map(_.textContent.take(300))
                    .getOrElse("")
                  val command = call.input("command").flatMap(_.asString).getOrElse("")
                  face
                    .allows(
                      gate = "AgentInstructionWriteGate",
                      userIntent = userIntent,
                      toolName = call.name,
                      toolInput = command,
                      concern =
                        s"heuristic write-target match on protected file (${matched.label}); command shape is opaque"
                    )
                    .flatMap {
                      case true =>
                        NebflowLogger
                          .forName("nebflow.audit")
                          .info(s"[rule-judge] AgentInstructionWriteGate allow: ${command.take(120)} — card waived")
                          .as(PermissionDecision.Allow)
                      case false => IO.pure(PermissionDecision.Ask)
                    }
                case _ => IO.pure(PermissionDecision.Ask)
            case nebflow.core.tools.AuthoritativeWritePolicy.WritePolicyDecision.AllowWithAudit(matched) =>
              auditAuthoritativeRootWrite(call, matched, sessionId, toolContext).as(PermissionDecision.Allow)
            case nebflow.core.tools.AuthoritativeWritePolicy.WritePolicyDecision.Allow =>
              // P0-1 / P-M1 插点（spec §2.3）：工具名命中 MCP / ScriptTool 注册面时，在
              // `ToolReversibility.isReversible` 分支**之前**改走 `McpToolGate.decide`。
              //
              // 面判定为 None（内置工具：Read/Write/Edit/Bash/Curl/Pop/…) ⇒ 走原路径**逐字不变**
              // —— `isReversible` 函数体与调用形状零改动（验收 A1-8 零回归的机械保证）。
              nebflow.core.McpToolGate.surfaceOf(call.name) match
                case Some(ref) =>
                  val outcome = nebflow.core.McpToolGate.decide(ref, call.input, mode, sessionId)
                  auditMcpGate(outcome, mode, sessionId) *>
                    IO.pure(
                      if outcome.allowed then PermissionDecision.Allow else PermissionDecision.AskMcp(outcome)
                    )
                case None =>
                  // cu-write-gate 批（2026-12-02）：写类五动词（click/type/key/scroll/focus）
                  // 在 isReversible **之前**改走写类门（同 McpToolGate 的插点纪律：内置工具
                  // 非写类名字走原路径逐字不变）。门内顺序 = 身份 → 全局开关（默认关）→
                  // 宿主永拒 → 禁区（管理面/凭据形状）→ 只读禁区探针（密码框）→ 熔断；
                  // 全过 ⇒ Ask（最高审确认卡），任一命中 ⇒ Deny（先于卡拒绝并落账）。
                  if nebflow.core.desktop.DesktopWriteGate.isWriteVerb(call.name) then
                    desktopWritePreCardDecision(
                      call,
                      sessionId,
                      toolContext,
                      safetyAutoAll = mode == nebflow.core.SafetyMode.AutoAll
                    )
                  else
                    val deterministic =
                      if ToolReversibility.isReversible(call.name, call.input, mode) then PermissionDecision.Allow
                      else PermissionDecision.Ask
                    // ── loop-guard v2 三期（作者裁定 ⑤）：BashTool 警告级灰区小模型
                    // 裁决——仅确定性判定落 Ask 的 Bash 命令进本判定面（Allow 语义
                    // 零扰动）；红线（level 2/3）由谓词排除（只认 level==1 的五条
                    // git 噪声规则）。deny / 超时 / 未装配 ⇒ 维持 Ask（fail-closed）。
                    if deterministic == PermissionDecision.Ask && call.name == "Bash" then
                      bashWarningGreyZoneDecision(call, toolContext)
                    else IO.pure(deterministic)
    yield decision

  /**
   * loop-guard v2 三期（作者裁定 ⑤）：`BashTool` 警告级灰区小模型裁决。确定性
   * 判定已落 Ask 且 `dangerVerdict` 命中 warning 档（level 1）的**误报噪声源
   * 规则**（git checkout/switch/rebase/merge/stash-drop——正则易被参数注释与
   * 字符串字面量触发）时问规则判官：allow ⇒ 降级放行（PermissionDecision.Allow
   * + 审计行）；deny / 超时 / 未装配 ⇒ 维持 Ask（fail-closed）。dangerous
   * （level 2）与 critical（level 3 红线：数据根抹除 / 凭据 / fork 炸弹 /
   * 混淆载荷）**永不进本判定面**——谓词只认 level==1 的五条规则 id。
   */
  private def bashWarningGreyZoneDecision(call: ToolCall, toolContext: ToolContext): IO[PermissionDecision] =
    val command = call.input("command").flatMap(_.asString).getOrElse("")
    val verdict = nebflow.core.tools.BashTool.dangerVerdict(command)
    (nebflow.core.tools.RuleGuardJudge.current, nebflow.core.tools.RuleGuardJudge.bashWarningGreyZone(verdict)) match
      case (Some(face), true) =>
        val userIntent = toolContext.messages
          .filter(_.role == MessageRole.User)
          .lastOption
          .map(_.textContent.take(300))
          .getOrElse("")
        face
          .allows(
            gate = "BashTool",
            userIntent = userIntent,
            toolName = call.name,
            toolInput = command,
            concern =
              s"warning-level danger rule ${verdict.ruleId} (${verdict.label}) matched — known false-positive noise source"
          )
          .flatMap {
            case true =>
              nebflow.shared.NebflowLogger
                .forName("nebflow.audit")
                .info(
                  s"[rule-judge] BashTool downgrade: ${command.take(120)} — warning ${verdict.ruleId} waived to Allow"
                )
                .as(PermissionDecision.Allow)
            case false => IO.pure(PermissionDecision.Ask) // deny / unavailable = 维持 Ask
          }
      case _ => IO.pure(PermissionDecision.Ask)

  /**
   * spec §2.3 末条：每次 Ask / Allow 落结构化审计面（tier / declared / 来源齐备）。
   * 审计面 = 既有 `nebflow.audit` 单点（与 InteractionHub 的 ask/answer 审计同族；
   * 零新存储、零新事件类型）。best-effort：审计失败绝不改变判定。
   */
  private def auditMcpGate(
    outcome: nebflow.core.McpGateOutcome,
    mode: nebflow.core.SafetyMode,
    sessionId: String
  ): IO[Unit] =
    nebflow.shared.NebflowLogger
      .forName("nebflow.audit")
      .info(nebflow.core.McpToolGate.auditLine(outcome, mode, sessionId))
      .handleErrorWith(_ => IO.unit)

  /**
   * cu-write-gate 批 · 写类审计行单点（卡前拒绝 / 卡超时 / 卡拒绝 / 执行成败共用）。
   * JSONL（events/desktop-write.jsonl）+ nebflow.audit 人读行，双面 best-effort。
   */
  private def writeDenyRow(
    call: ToolCall,
    toolCtx: ToolContext,
    sessionId: String,
    result: String,
    code: String
  ): IO[Unit] =
    val verb = call.name
    val input = call.input
    val snap = nebflow.core.desktop.DesktopWriteGate.DesktopWriteBreaker.snapshot(sessionId)
    val row = nebflow.core.desktop.DesktopWriteGate.auditJson(
      ts = nebflow.core.desktop.DesktopWriteGate.nowStamp,
      verb = verb,
      session = sessionId,
      agent = toolCtx.agentDef.map(_.name).getOrElse("unknown"),
      app = input("app").flatMap(_.asString).getOrElse(""),
      pid = None,
      window = input("window").flatMap(_.asString).getOrElse(""),
      target = nebflow.core.desktop.DesktopWriteGate.auditTarget(verb, input),
      execLevel = "none",
      result = result,
      code = code,
      ms = 0L,
      sessionCount = snap.approved,
      consecFail = snap.consecFail
    )
    nebflow.core.desktop.DesktopWrite.Audit.write(row) *>
      nebflow.shared.NebflowLogger
        .forName("nebflow.audit")
        .info(nebflow.core.desktop.DesktopWriteGate.auditLine(verb, sessionId, result, code, 0L))
        .handleErrorWith(_ => IO.unit)

  /**
   * cu-write-gate（2026-12-02）· 写类动词**卡前**判定（设计稿 §四 图 3 判定流）。
   * 顺序：身份 → 全局开关（默认关）→ 宿主永拒/管理面/凭据形状（静态面）→ 熔断 →
   * 只读禁区探针（解析目标窗 + 密码框形状；目标不可解析 = TARGET-NOT-FOUND 计一次
   * 连败）→ 解析后标题复跑宿主名单（fail-closed）→ 全过 ⇒ Ask（最高审确认卡）。
   * 每个拒绝都先落一行审计（events/desktop-write.jsonl，result=denied）再返回 Deny。
   */
  private def desktopWritePreCardDecision(
    call: ToolCall,
    sessionId: String,
    toolContext: ToolContext,
    safetyAutoAll: Boolean = false
  ): IO[PermissionDecision] =
    val verb = call.name
    val input = call.input
    def writeRow(result: String, code: String): IO[Unit] = writeDenyRow(call, toolContext, sessionId, result, code)
    def denyAudit(code: String): IO[Unit] = writeDenyRow(call, toolContext, sessionId, "denied", code)

    val callerOk = nebflow.core.desktop.DesktopPolicy.callerAllowed(toolContext.isNebulaRoot, toolContext.sessionId)
    nebflow.core.desktop.DesktopWriteGate.preCardDecision(callerOk, verb, input, sessionId, safetyAutoAll).flatMap {
      case nebflow.core.desktop.DesktopWriteGate.PreCardOutcome.Allow(code) =>
        writeRow("allow-all", code) *> IO.pure(PermissionDecision.Allow)
      case nebflow.core.desktop.DesktopWriteGate.PreCardOutcome.Ask =>
        writeRow("ask", "CARD") *> IO.pure(PermissionDecision.Ask)
      case nebflow.core.desktop.DesktopWriteGate.PreCardOutcome.Deny(code, message) =>
        denyAudit(code).as(PermissionDecision.Deny(s"$verb: $message"))
    }

  end desktopWritePreCardDecision

  private def askUserPermission(
    call: ToolCall,
    state: AgentState,
    resources: SharedResources,
    permissionDeferredRef: Ref[IO, Option[cats.effect.Deferred[IO, Boolean]]],
    permissionDenialsRef: Ref[IO, Map[String, Int]],
    toolCtx: ToolContext
  )(using ctx: ActorContext[AgentCommand]): IO[ToolExecResult] =
    // 递进式放行链 (2026-08-30)：卡帧带**当前档位**，前端据此渲染升级项
    // （confirm-edits + Write/Edit → 升 auto-edits；auto-edits + Bash/Curl →
    // 升 auto-all）。递进链**保留**（作者 09-13 边界一）。
    //
    // permshield S1（2026-09-13）：卡帧档位与判定（permissionDecision）**同源**，
    // 都取应用级全局持久值（`SharedResources.effectiveSafetyMode`，唯一入口）。
    // 升级后的落点也变了：不再是本会话内存覆盖，而是写同一个全局键（见
    // `WebSocketRoutes.applyPermissionUpgrade` ⇒ 重启后仍生效）。
    resources.effectiveSafetyModeFor(toolCtx.sessionId).flatMap { effectiveMode =>
      val currentMode = nebflow.core.SafetyMode.toString(effectiveMode)
      permissionDeferredRef.modify {
        case existing @ Some(_) =>
          val r = ToolExecResult("Another permission request is already pending", isError = true)
          (existing, logToolStructured(call, toolCtx, r).as(r))
        case None =>
          val deferred = cats.effect.Deferred.unsafe[IO, Boolean]
          (
            Some(deferred),
            (for
              authConfig <- authoritativeConfigOf(resources)
              role = nebflow.core.tools.AuthoritativeWritePolicy.SessionRole.fromToolContext(toolCtx)
              cwdOpt = effectiveAuthoritativeCwd(call, toolCtx)
              gateDecision = nebflow.core.tools.AgentInstructionWriteGate.evaluate(call, role, authConfig, cwdOpt)
              targetDeviceOpt = nebflow.core.tools.RealDiffPreview.resolveTargetDevice(call, Some(toolCtx))
              diffPreviewOpt <- nebflow.core.tools.RealDiffPreview.previewIO(
                call,
                targetDeviceOpt,
                includeBashUnavailable = gateDecision match
                  case nebflow.core.tools.AuthoritativeWritePolicy.WritePolicyDecision.RequireCard(_) => true
                  case _ => false
              )
            yield
              val summary = nebflow.core.summarizeToolCall(call)
              // 三要素载荷（报障批 2026-11-19）：命令正文 / 为什么危险 / 作用域。
              // 理由与档位**同源**于判定闸（ToolReversibility.askReason 与
              // BashTool.dangerVerdict 各自的命中规则）——本处不再自己判一次危险，
              // 只把既有判定投影成卡面可读的形状。
              val detail = nebflow.core.PermissionCardDetail
              val askReason = gateDecision match
                case nebflow.core.tools.AuthoritativeWritePolicy.WritePolicyDecision.RequireCard(matched) =>
                  Some(
                    nebflow.core.ToolReversibility.AskReason(
                      "AgentInstructionWriteGate",
                      s"policy.${matched.kind.ruleKey}",
                      s"将修改 ${matched.label}"
                    )
                  )
                case _ => nebflow.core.ToolReversibility.askReason(call.name, call.input, effectiveMode)
              val dangerLevel = detail.levelOf(call).value
              val selfDeviceName =
                try nebflow.neblink.core.DeviceIdentity.selfDeviceNameOrHost
                catch case _: Throwable => ""
              val displayDeviceName = targetDeviceOpt.getOrElse(selfDeviceName)
              // cu-write-gate 批：写类动词卡面带 write 扩展字段（第 N 次/熔断上限/120s/scope）。
              val isWriteVerb = nebflow.core.desktop.DesktopWriteGate.isWriteVerb(call.name)
              val writeExtra =
                if isWriteVerb then Some(nebflow.core.desktop.DesktopWriteGate.cardExtra(state.sessionId.getOrElse("")))
                else None
              val permDetail =
                detail.build(
                  call,
                  toolCtx.projectRoot,
                  effectiveMode,
                  askReason,
                  toolCtx.isRemoteExec || targetDeviceOpt
                    .exists(d => selfDeviceName.nonEmpty && !d.equalsIgnoreCase(selfDeviceName)),
                  displayDeviceName,
                  diffPreviewOpt,
                  writeExtra
                )
              Json.obj(
                "type" -> "askPermission".asJson,
                "toolName" -> call.name.asJson,
                "summary" -> summary.asJson,
                "input" -> call.input.asJson,
                "dangerLevel" -> dangerLevel.asJson,
                "safetyMode" -> currentMode.asJson,
                "permDetail" -> permDetail.asJson
              )
            ).flatMap { permJson =>
              // P2: every agent (root or sub-agent) sends the request straight to
              // the InteractionHub — no depth/parentRef relay chain. The hub holds
              // the Deferred, renders the card in the Nebula window and routes the
              // answer back by requestId. permission-landing 批 P1（2026-11-18）后
              // 等待**有界**：AgentCore.awaitPermissionDecisionBounded（重派裁定
              // 「等待方必须有超时」取代 R1 的无界口径）——到期失败关闭、可读结论、
              // 不计用户拒绝。
              val sourceAgent = toolCtx.agentDef.map(_.name).getOrElse("unknown")
              val sourceSession = state.sessionId.getOrElse("")
              val rootSessionId =
                Option(state.session.rootSessionId).filter(_.nonEmpty).getOrElse(state.sessionId.getOrElse(""))
              for
                // R2 (wait-timeout-fix): the turn is now parked on a
                // human-in-the-loop wait — mark WaitingForUser so TaskStuckWatcher
                // skips the session (previously stayed Processing → stuck false
                // positives; permission waits were only accidentally shielded by
                // the removed 5min timer being < the 10min stuck threshold).
                // Paired un-mark below: decision landed → Processing.
                _ <- touchRegistryActivity(resources, state.sessionId, AgentStatus.WaitingForUser)
                ridOpt <- sendPermissionRequest(
                  toolCtx,
                  state,
                  permJson,
                  deferred,
                  sourceAgent,
                  sourceSession,
                  rootSessionId
                )
                // permission-landing 批 P1：有界等待——等待期内用户作答 ⇒ 如实返回
                // （迟到回答照常生效）；到期 ⇒ 先按 requestId 精确撤回槽位
                // （CloseRequest：关卡帧广播到所有可能显卡的窗口）再以 TimedOut
                // 失败关闭收口。
                // cu-write-gate 批：写类确认卡专用 120s 未决超时（设计稿 §四②），
                // 到期引擎侧自动拒绝并落账（reason=timeout，计入连败）。
                isWriteVerb = nebflow.core.desktop.DesktopWriteGate.isWriteVerb(call.name)
                writeWaitMs = nebflow.core.desktop.DesktopWriteGate.ConfirmTimeoutMs
                decision <- AgentCore.awaitPermissionDecisionBounded(
                  deferred,
                  if isWriteVerb then writeWaitMs else AgentCore.permissionWaitTimeoutMs,
                  markPermissionRequestTimedOut(toolCtx.sharedResources, ridOpt)
                )
                _ <- permissionDeferredRef.set(None)
                // R2 closure: the decision landed — restore Processing with a
                // fresh activity stamp so the watcher's idle window restarts here
                // (paired with the WaitingForUser mark above).
                _ <- touchRegistryActivity(resources, state.sessionId, AgentStatus.Processing)
                result <- decision match
                  case AgentCore.PermissionWaitOutcome.TimedOut(afterMs) =>
                    // 超时 = 失败关闭：按拒绝处理，但**不计入** #12 用户拒绝计数
                    // （非用户真实操作），结论文本写明原因与调参入口。
                    // cu-write-gate 批：写类确认卡 120s 未决 = 引擎侧自动拒绝并落账
                    // （reason=timeout，计入连败；设计稿 §四②）。
                    val auditTimeout: IO[Unit] =
                      if isWriteVerb then
                        val sid = state.sessionId.getOrElse("")
                        writeDenyRow(call, toolCtx, sid, "denied", nebflow.core.desktop.DesktopWriteGate.CodeTimeout) *>
                          IO(nebflow.core.desktop.DesktopWriteGate.DesktopWriteBreaker.recordFailure(sid))
                      else IO.unit
                    val r =
                      if isWriteVerb then
                        ToolExecResult(
                          s"写类确认卡等待超时（${afterMs / 1000}s 未决，可用环境变量 NEBFLOW_DESKTOP_WRITE_CONFIRM_TIMEOUT_SEC 调整）：引擎侧自动拒绝并落账（计入连败，2 次连败将暂停写类 10 分钟；卡片保留，用户仍可迟到答复）。",
                          isError = true
                        )
                      else
                        ToolExecResult(
                          s"权限等待超时（${afterMs / 1000}s，可用环境变量 NEBFLOW_PERMISSION_WAIT_TIMEOUT_SEC 调整）："
                            + "等待期间未收到答复，本次按拒绝收口（未计入用户拒绝；卡片保留，用户仍可迟到答复）",
                          isError = true
                        )
                    auditTimeout *> logToolStructured(call, toolCtx, r).as(r)
                  case AgentCore.PermissionWaitOutcome.Answered(approved) =>
                    if approved then executeTool(call, toolCtx)
                    else
                      // cu-write-gate 批：写类用户拒绝 → 落账 + 计入连败（拒绝回环熔断）。
                      val writeAudit: IO[Unit] =
                        if isWriteVerb then
                          val sid = state.sessionId.getOrElse("")
                          writeDenyRow(
                            call,
                            toolCtx,
                            sid,
                            "denied",
                            nebflow.core.desktop.DesktopWriteGate.CodeDenied
                          ) *>
                            IO(nebflow.core.desktop.DesktopWriteGate.DesktopWriteBreaker.recordFailure(sid))
                        else IO.unit
                      // #12 劝停（用户 2026-08-20 批准）：第 ≥2 次用户拒绝时注入
                      // system-reminder——对齐 retryableHint 模式，防 LLM 无限重试。
                      // （permission-landing 批 P1 后超时腿走上面的 TimedOut 分支、
                      // 不进本计数——这里的每一次拒绝都是用户真实操作。）
                      writeAudit *> permissionDenialsRef
                        .modify { m =>
                          val n = m.getOrElse(call.name, 0) + 1
                          (m.updated(call.name, n), n)
                        }
                        .flatMap { n =>
                          val r = ToolExecResult(AgentCore.denialMessage(call.name, n), isError = true)
                          logToolStructured(call, toolCtx, r).as(r)
                        }
              yield result
              end for
            }
          )
      }.flatten
    }

  /**
   * permission-landing 批 P1（2026-11-18）：超时撤回——按 requestId **精确**回收 hub
   * 槽位（`CloseRequest`：幂等 + 广播 askUserClosed 关卡帧到所有可能显卡的窗口）。
   * 与 `CleanupForSession` 的区别同 #147 接线段：不按 sourceSession 批量回收，同
   * 会话其它 pending 卡不受牵连。`ridOpt=None`（hub 未接线 / 本地渲染腿）⇒ no-op。
   */
  /**
   * permission-card-timeout 批（2026-12-02）：等待超时后不再销毁 hub 槽位——改为发送
   * `TimeoutRequest(rid)` 标记 `timedOut = true` 并广播 `askPermissionTimedOut`，
   * 卡片保持可点，用户迟到答复仍可送达并唤醒对应会话。`ridOpt=None`（hub 未接线 / 本地
   * 渲染腿）⇒ no-op。
   */
  private def markPermissionRequestTimedOut(
    resourcesOpt: Option[AgentRuntimePort],
    requestIdOpt: Option[String]
  ): IO[Unit] =
    requestIdOpt.traverse_ { rid =>
      resourcesOpt.traverse_(_.interactionHubRef.get.flatMap {
        case Some(hub) => (hub ! InteractionHubCommand.TimeoutRequest(rid)).void
        case None => IO.unit
      })
    }

  /**
   * Send a permission request to the InteractionHub (P2), or fall back to P1 local render.
   *
   * permission-landing 批 P1（2026-11-18）：返回 `Some(requestId)`（hub 路径）——
   * 调用方的有界等待到期时凭它精确撤回槽位（`CloseRequest`：关卡帧广播 + 幂等回收），
   * 卡片不再挂在「没人在听」的位置。`None` = hub 未接线（early boot / 隔离单测），
   * 超时撤回无可撤对象。
   */
  private def sendPermissionRequest(
    toolCtx: ToolContext,
    state: AgentState,
    permJson: Json,
    deferred: cats.effect.Deferred[IO, Boolean],
    sourceAgent: String,
    sourceSession: String,
    rootSessionId: String
  )(using ctx: ActorContext[AgentCommand]): IO[Option[String]] =
    // Origin attribution for the permission card: flow name (parsed from
    // sessionName "flowName/nodeId" set by FlowDagExecutor, confirmed via
    // agentRegistry kind == Flow so a standalone agent whose sessionName happens
    // to contain '/' is not misread).
    // 团队功能删除批阶段 3：原第一档 `sourceTeam`（团队会话登记表查询）随团队
    // 会话面删除 ⇒ 标注面只剩 flow 一档（`sourceTeam` 字段本体保留 = 存量历史行
    // 渲染契约不变，只是不再有产出点）。
    val resourcesOpt = toolCtx.sharedResources
    for
      recordOpt <- resourcesOpt
        .fold(IO.pure(Option.empty[AgentRecord]))(_.agentRegistry.get.map(_.get(sourceSession)))
      flowOpt = recordOpt match
        case Some(rec) if rec.kind == AgentKind.Flow && state.sessionName.exists(_.contains("/")) =>
          state.sessionName.map(_.takeWhile(_ != '/'))
        case _ => None
      enrichment =
        flowOpt.map(f => Json.obj("sourceFlow" -> f.asJson)).getOrElse(Json.obj())
      enriched = permJson.deepMerge(enrichment)
      rid <- resourcesOpt.traverse(_.interactionHubRef.get).map(_.flatten).flatMap {
        case Some(hub) =>
          IO.delay(InteractionRequestId.forPermission())
            .flatTap { rid =>
              (hub ! InteractionHubCommand.Request(
                InteractionRequest(
                  // #250 第⑤项：requestId 熵强化（单点生成器，作用域 perm-）
                  requestId = rid,
                  kind = InteractionKind.Permission,
                  payload = enriched,
                  reply = InteractionReply.PermissionReply(deferred),
                  rootSessionId = rootSessionId,
                  sourceAgent = sourceAgent,
                  sourceSession = sourceSession
                )
              )).void
            }
            .map(Some(_))
        case None =>
          // Hub not spawned (early boot / tests): P1 fallback — the requesting
          // agent holds the Deferred itself and renders locally.
          ((ctx.self ! AgentCommand.SetPermissionDeferred(deferred)) *>
            state.wsSend(
              enriched.deepMerge(
                Json.obj(
                  "sessionId" -> state.sessionId.asJson,
                  "sourceAgent" -> sourceAgent.asJson,
                  "sourceSession" -> sourceSession.asJson
                )
              )
            )).as(None)
      }
    yield rid

    end for

  end sendPermissionRequest

  // ============================================================
  // P0-1 / P-M1（2026-09-20）：mcpPermission 卡的等待链 + 发送链
  //
  // 与 `askUserPermission` / `sendPermissionRequest` 的关系（**刻意同构、不合并**）：
  //   · 同款等待语义：WaitingForUser 标记对、**无超时**（R1）、Interrupt 唯一出口、
  //     拒绝计数 + #12 劝停文案。
  //   · 分化的卡面与答复面：payload 由 `McpToolGate.cardPayload` 产出
  //     （riskTier/declared/hostBanner/凭据 redact 摘要）；答复型别
  //     `McpPermissionAnswer`（approved 必需 + scope/upgradeMode 可选）。
  //   · 不改造既有者 ⇒ 内置工具审批链类型与语义零改动（验收 A1-8）。
  // ============================================================

  /** mcpPermission 卡：等待用户批答（无超时）。 */
  private def askMcpPermission(
    call: ToolCall,
    outcome: nebflow.core.McpGateOutcome,
    state: AgentState,
    resources: SharedResources,
    answerRef: Ref[IO, Option[cats.effect.Deferred[IO, nebflow.shared.McpPermissionAnswer]]],
    permissionDenialsRef: Ref[IO, Map[String, Int]],
    toolCtx: ToolContext
  )(using ctx: ActorContext[AgentCommand]): IO[ToolExecResult] =
    resources.effectiveSafetyModeFor(toolCtx.sessionId).flatMap { effectiveMode =>
      val currentMode = nebflow.core.SafetyMode.toString(effectiveMode)
      answerRef.modify {
        case existing @ Some(_) =>
          val r = ToolExecResult("Another permission request is already pending", isError = true)
          (existing, logToolStructured(call, toolCtx, r).as(r))
        case None =>
          val deferred = cats.effect.Deferred.unsafe[IO, nebflow.shared.McpPermissionAnswer]
          (
            Some(deferred),
            IO(nebflow.core.McpToolGate.cardPayload(outcome, currentMode)).flatMap { cardJson =>
              val sourceAgent = toolCtx.agentDef.map(_.name).getOrElse("unknown")
              val sourceSession = state.sessionId.getOrElse("")
              val rootSessionId =
                Option(state.session.rootSessionId).filter(_.nonEmpty).getOrElse(state.sessionId.getOrElse(""))
              for
                // R2：等待期标记 WaitingForUser（与内置审批卡同款，watcher 不误判 stuck）
                _ <- touchRegistryActivity(resources, state.sessionId, AgentStatus.WaitingForUser)
                ridOpt <- sendMcpPermissionRequest(
                  toolCtx,
                  state,
                  cardJson,
                  deferred,
                  sourceAgent,
                  sourceSession,
                  rootSessionId
                )
                // permission-landing 批 P1：与内置审批卡同款有界等待——到期先按
                // requestId 精确撤回槽位（CloseRequest）再失败关闭（可读结论、
                // 不计用户拒绝），等待期内作答照常生效。
                decision <- AgentCore.awaitMcpPermissionDecisionBounded(
                  deferred,
                  AgentCore.permissionWaitTimeoutMs,
                  markPermissionRequestTimedOut(toolCtx.sharedResources, ridOpt)
                )
                _ <- answerRef.set(None)
                _ <- touchRegistryActivity(resources, state.sessionId, AgentStatus.Processing)
                result <- decision match
                  case Left(afterMs) =>
                    val r = ToolExecResult(
                      s"mcpPermission 等待超时（${afterMs / 1000}s，可用环境变量 NEBFLOW_PERMISSION_WAIT_TIMEOUT_SEC 调整）："
                        + "等待期间未收到答复，本次按拒绝收口（未计入用户拒绝；卡片保留，用户仍可迟到答复）",
                      isError = true
                    )
                    logToolStructured(call, toolCtx, r).as(r)
                  case Right(answer) =>
                    if answer.approved then executeTool(call, toolCtx)
                    else
                      // 拒绝路径语义 = 现内置 deny 分支同款：调用返回 deny 结果给模型（spec §2.3）
                      // （P0-2 的 scope=session 由 InteractionHub 在答复单点记录，见 InteractionHub.complete）
                      permissionDenialsRef
                        .modify { m =>
                          val n = m.getOrElse(call.name, 0) + 1
                          (m.updated(call.name, n), n)
                        }
                        .flatMap { n =>
                          val r = ToolExecResult(AgentCore.denialMessage(call.name, n), isError = true)
                          logToolStructured(call, toolCtx, r).as(r)
                        }
              yield result
              end for
            }
          )
      }.flatten
    }

  /**
   * mcpPermission 卡发送（InteractionHub 单点渲染；归属字段与内置卡同款补齐）。
   *
   * 无 hub 时（early boot / 隔离单测）**fail-closed**：审批门不得因「问不到人」而静默放行
   * （spec §2.2 缺省 confirm 的 fail-safe 方向）⇒ 立即以 approved=false 完成答复，
   * 调用走 deny 路径。
   */
  private def sendMcpPermissionRequest(
    toolCtx: ToolContext,
    state: AgentState,
    cardJson: Json,
    deferred: cats.effect.Deferred[IO, nebflow.shared.McpPermissionAnswer],
    sourceAgent: String,
    sourceSession: String,
    rootSessionId: String
  )(using ctx: ActorContext[AgentCommand]): IO[Option[String]] =
    val resourcesOpt = toolCtx.sharedResources
    for
      recordOpt <- resourcesOpt
        .fold(IO.pure(Option.empty[AgentRecord]))(_.agentRegistry.get.map(_.get(sourceSession)))
      flowOpt = recordOpt match
        case Some(rec) if rec.kind == AgentKind.Flow && state.sessionName.exists(_.contains("/")) =>
          state.sessionName.map(_.takeWhile(_ != '/'))
        case _ => None
      enrichment =
        flowOpt.map(f => Json.obj("sourceFlow" -> f.asJson)).getOrElse(Json.obj())
      enriched = cardJson.deepMerge(enrichment)
      rid <- resourcesOpt.traverse(_.interactionHubRef.get).map(_.flatten).flatMap {
        case Some(hub) =>
          IO.delay(InteractionRequestId.forPermission())
            .flatTap { rid =>
              (hub ! InteractionHubCommand.Request(
                InteractionRequest(
                  requestId = rid,
                  kind = InteractionKind.McpPermission,
                  payload = enriched,
                  reply = InteractionReply.McpPermissionReply(deferred),
                  rootSessionId = rootSessionId,
                  sourceAgent = sourceAgent,
                  sourceSession = sourceSession
                )
              )).void
            }
            .map(Some(_))
        case None =>
          (IO
            .delay(
              NebflowLogger
                .forName("nebflow.audit")
                .infoSync(
                  s"event=mcpGate permission-card-unavailable session=$sourceSession " +
                    s"agent=$sourceAgent tool=${cardJson.hcursor.downField("toolName").as[String].toOption.getOrElse("-")}" +
                    " — no InteractionHub spawned; failing CLOSED (deny)"
                )
            )
            .handleErrorWith(_ => IO.unit) *>
            deferred
              .complete(nebflow.shared.McpPermissionAnswer(approved = false, scope = None, upgradeMode = None))
              .void
              .handleErrorWith(_ => IO.unit)).as(None)
      }
    yield rid

    end for

  end sendMcpPermissionRequest

  /**
   * 方案 B（审计 20260903）：结构化工具执行写入——经 ToolsLogWriter 异步落盘
   * tools JSONL。所有产出 ToolExecResult 的路径（executeToolInner 内外）
   * 统一走本 helper，保证 §2.1 九类失败路径与成功路径都有一行结构化记录；
   * 原 nebflow.log 文本行零改动。kind 来自 agentRegistry（best-effort，
   * 非注册上下文为 null）；requestId 经 ToolContext 透传（非 LLM 轮为 null）。
   */
  private def logToolStructured(
    call: ToolCall,
    ctx: ToolContext,
    result: ToolExecResult,
    elapsedMs: Long = 0L
  ): IO[Unit] =
    ctx.sharedResources.traverse(_.agentRegistry.get).flatMap { registryOpt =>
      val kind = for
        reg <- registryOpt
        sid <- ctx.sessionId
        rec <- reg.get(sid)
      yield rec.kind.toString
      ToolsLogWriter.log(
        tool = call.name,
        agent = ctx.agentDef.map(_.name),
        sessionId = ctx.sessionId,
        kind = kind,
        isError = result.isError,
        elapsedMs = elapsedMs,
        errorText = if result.isError then result.content else "",
        inputSummary = nebflow.core.summarizeToolCall(call),
        resultChars = result.content.length,
        requestId = ctx.requestId
      )
    }

  protected def executeTool(call: ToolCall, ctx: ToolContext): IO[ToolExecResult] =
    // WebSearch P0: defense in depth — the turn loop normally handles kimi's
    // native $web_search before the permission gate; if one ever reaches here
    // (e.g. via the deferred-approval path), echo instead of failing it
    // through the malformed/registry checks below.
    if ctx.sharedResources.exists(resources => ctx.sessionId.exists(resources.isProtectedExecution)) then
      IO.raiseError(new IllegalStateException("protected-tool-dispatch-not-integrated"))
    else if call.name == nebflow.llm.SearchProviderResolver.KimiWebSearchToolName then
      IO.pure(ToolExecResult(nebflow.llm.SearchProviderResolver.kimiEchoContent(call)))
    else
      // Issue #18: adapters mark tool calls whose arguments JSON could not be
      // parsed (rescued past repair). Executing them would surface a misleading
      // "parameter is required" error — report the parse failure itself instead,
      // with the raw arguments, so the LLM can correct its JSON and retry.
      nebflow.llm.providers.ToolInputJson.malformedDetails(call.input, call.name) match
        case Some(msg) =>
          val r = ToolExecResult(msg, isError = true)
          logToolStructured(call, ctx, r).as(r)
        case None =>
          executeToolInner(call, ctx)

  private def executeToolInner(call: ToolCall, ctx: ToolContext): IO[ToolExecResult] =
    ToolRegistry.lookupTool(call.name) match
      // 身份准入单点 = `Tool.admitsExecutionIdentity`（工具 × 会话层面；本处不再
      // 复制判据）：root 恒准入，temp / bot / subagent 逐角色 opt-in。
      case Some(tool) if !tool.admitsExecutionIdentity(ctx) =>
        IO.pure(
          ToolExecResult(
            s"Tool ${tool.name} requires a trusted execution identity; access denied.",
            isError = true
          )
        )
      case Some(tool) =>
        val summary = tool.summarize(call.input)
        val logger = NebflowLogger.forName("nebflow.handlers")
        val agentName = ctx.agentDef.map(_.name).getOrElse("-")
        val sessionName = ctx.sessionName.getOrElse("-")
        val logCtx = logger.ctxPrefix(agentName, sessionName)
        val hookEngine = ctx.hookEngine
        val hookCtx = ctx.hookContext
        IO.delay(System.nanoTime()).flatMap { start =>
          hookEngine
            .beforeTool(call.name, call.input, hookCtx)
            .flatMap { preResult =>
              if preResult.decision == HookDecision.Block then
                val blockMsg = preResult.reason.getOrElse(s"Tool ${call.name} blocked by hook")
                logger.info(s"$logCtx Hook blocked $summary: $blockMsg")
                IO.pure(ToolExecResult(blockMsg, isError = true))
              else
                val finalInput = preResult.updatedInput.getOrElse(call.input)
                // S3（2026-09-14 作者裁定，工具面 `device` 摘除批的引擎面第二层）：
                // `device` 的远端消费**收窄到 `RemoteExecutor.remoteableTools`**（六件真
                // 远端），使代码回到 `RemoteExecutor.scala` 的自陈意图（「Only these tools
                // get the `device` parameter … Other tools (Card, AskUser, Delegate, etc.)
                // always run locally.」）。此前**不分工具名**：任何工具带 `device` 且
                // NebLink 在场 ⇒ 整条调用被投到对端（对端 ctx 无 actorSystem ⇒ 必错路径）。
                //
                // 跨设备批（2026-10-25）第三段——**会话默认设备**：设备项目的会话
                // （SessionContext.sessionDevice，挂载时注入）其 remoteable 六件在调用
                // 未显式带 `device` 时**默认路由到该设备**（「派发任务的命令 cwd 指向
                // 设备 workspace 经设备通道执行」的机制面）。判据次序：
                //   显式 device（模型带参）> 会话默认（引擎身份）> 本机；
                //   显式 device="local" ⇒ 恒本机（压过会话默认——逃生门）；
                //   非 remoteable 工具 ⇒ 恒本机（S3 收窄不动；stray 语义下方原样保留）。
                val explicitDeviceRaw = finalInput("device").flatMap(_.asString).map(_.trim).filter(_.nonEmpty)
                val explicitLocal = explicitDeviceRaw.exists(_.equalsIgnoreCase("local"))
                val deviceOpt = explicitDeviceRaw.filterNot(_.equalsIgnoreCase("local"))
                val remoteable = RemoteExecutor.remoteableTools.contains(call.name)
                // 项目绑定（delegate 项目绑定 + S1 批，2026-11-29）：可信绑定是**引擎身份**，
                // 只有 remoteable 六件吃它（非六件 = 本机语义，见下方 stray 面不动）。
                // 判据链 = 显式 device > 项目绑定 > 会话默认设备 > 本机；绑定与
                // sessionDevice 由同一派发点构造（不会漂移），ToolContext.defaultDevice 是单一
                // 判据链，此处不复制。
                val binding = if remoteable then ctx.projectBinding else None
                val sessionDefaultDevice =
                  if remoteable && !explicitLocal then ctx.defaultDevice.map(_.trim).filter(_.nonEmpty) else None
                val remoteDeviceOpt = deviceOpt.filter(_ => remoteable).orElse(sessionDefaultDevice)
                // stray 豁免面（台账 #901，2026-10-26）：schema **自陈** `device` 键的工具
                // （Project 的 create 参数面——device 是它自己的业务入参）= 工具自消费，
                // 不是误投 ⇒ 不告警。S3 三条语义对真 stray 面原样保留（仍禁静默忽略/改写；
                // ①不投对端由 remoteable 判据独立保证——schema 豁免只收窄 ③ 的可见性告警）。
                val schemaDeclaresDevice = RemoteExecutor.schemaDeclaresDeviceParam(tool.inputSchema)
                val strayDeviceOpt = deviceOpt.filterNot(_ => remoteable || schemaDeclaresDevice)
                // fleet 强制显式设备（台账 #913 ③，2026-10-26）：开关开 ⇒ 六件缺省
                // `device` 的调用**直接报错**（零执行、列可用设备名引导显式选择）。
                // 显式 `device="local"` 是合法逃生门（被禁的是「不写」）。判据位置 =
                // 会话默认设备解析**之后**、远端分支之前——强制模式下会话默认设备
                // 不再兜底（点名该写什么），开关关 ⇒ 本块整体短路（零行为变化）。
                val fleetEnforceOn = nebflow.core.device.FleetConfig.enforceExplicitDevice
                // 项目绑定（2026-11-29）：**有效绑定满足强制门**——授权来自派发方的显式
                // 绑定事件，不是模型省略参数，也不是放开全局开关（开关对**无绑定**会话
                // 逐字不变；显式 device 仍是逃生门）。这里只做「绑定是否仍然有效」的
                // 再校验：卸载/换设备/换根 ⇒ 显式失败，既不回退宿主、也不当成未绑定继续。
                //
                // 治理面口径：只有当本次调用未显式指定 `device`（目标**由绑定决定**）时才校验
                // 并受绑定约束——显式点名任意设备（含绑定同名设备或 `device="local"`）是调用者
                // 自己的 one-off 选择，不得被已失效的绑定拒绝（否则错误提示中的出路不可达）。
                val bindingGovernsCall: Boolean = binding.isDefined && explicitDeviceRaw.isEmpty
                val bindingRefusal: IO[Option[ToolExecResult]] =
                  if !bindingGovernsCall then IO.pure(None)
                  else
                    binding match
                      case None => IO.pure(None)
                      case Some(b) =>
                        nebflow.core.project.ProjectBindingRevalidate.revalidate(b).map {
                          case Right(_) => None
                          case Left(err) =>
                            Some(
                              ToolExecResult(
                                s"${call.name} refused: the project binding for '${b.project}' is no longer valid — " +
                                  s"${err.message} (${err.code}). No host fallback: the call did not run locally. " +
                                  "Re-dispatch the work, or pass an explicit device=<name> for a one-off call.",
                                isError = true
                              )
                            )
                        }
                val enforceRefusal: Option[IO[ToolExecResult]] =
                  Option.when(fleetEnforceOn && remoteable && explicitDeviceRaw.isEmpty && binding.isEmpty) {
                    fleetDeviceRefusalIO(call.name, sessionDefaultDevice, ctx)
                  }
                val bgJobWaitId =
                  if call.name == "Bash" then
                    finalInput("background_job_id").flatMap(_.asString).map(_.trim).filter(_.nonEmpty)
                  else None
                val isHostOwnedBgJob: IO[Boolean] = bgJobWaitId match
                  case None => IO.pure(false)
                  case Some(jid) =>
                    nebflow.core.tools.BgTaskRegistry.find(jid).flatMap {
                      case Some(_) => IO.pure(true)
                      case None => nebflow.core.tools.BgTaskOutputStore.read(jid, 0L).map(_.isDefined)
                    }
                // 「这个名字是不是本机」= 一次身份解析（自指 ⇒ 不构成对端归属）。
                def peerIfNotSelf(target: String): IO[Option[String]] =
                  RemoteExecutor.current.flatMap(_.neblinkServiceOpt) match
                    case Some(svc) =>
                      svc.identity.attempt.map {
                        case Right(id) if FleetRoster.isSelf(target, id.deviceId, id.deviceName) => None
                        case _ => Some(target)
                      }
                    case None => IO.pure(Some(target))
                // 背景任务控制（wait/cancel）的**归属裁决**（缺陷 #3296 修复单点，
                // 判据 = `RemoteExecutor.routeBgControl`）：
                //   ① 宿主管辖（注册表/留存区有行）⇒ 本机 BashTool 是权威。带设备名的
                //      行由它按**行里的设备**转发取消——模型的 `device` 不得改写归属
                //      （设备不匹配路径：以归属为准，不以模型说法为准）；
                //   ② 宿主无行 + 模型**显式点名**对端 ⇒ 投该对端（对端先行收编的 job
                //      只在设备侧有行，本侧看不到它，但本侧自己的回执点名了设备）；
                //   ③ 宿主无行 + 无显式对端（缺省/`device="local"`）⇒ **无可靠归属，
                //      明确报错**：不按用户给的 job ID 盲发远端取消、不假装已处理。
                // ⚠ 会话默认设备（引擎身份）**不参与**归属——它不是所有权声明。
                val bgControlRoute: IO[Option[nebflow.core.tools.RemoteExecutor.BgControlRoute]] =
                  bgJobWaitId match
                    case None => IO.pure(None)
                    case Some(jid) =>
                      (isHostOwnedBgJob, deviceOpt.map(peerIfNotSelf).getOrElse(IO.pure(None))).mapN {
                        case (known, peer) =>
                          Some(nebflow.core.tools.RemoteExecutor.routeBgControl(jid, known, peer))
                      }
                val bgControlRefusal: IO[Option[ToolExecResult]] = bgControlRoute.map {
                  case Some(nebflow.core.tools.RemoteExecutor.BgControlRoute.Refuse(jid)) =>
                    Some(
                      ToolExecResult(nebflow.core.tools.RemoteExecutor.unattributedBgControlError(jid), isError = true)
                    )
                  case _ => None
                }
                val resolvedDevice: IO[Option[String]] = bgControlRoute.flatMap {
                  case Some(nebflow.core.tools.RemoteExecutor.BgControlRoute.HostLocal) =>
                    IO.pure(None) // host-owned background job (local or remote): wait/cancel via host BashTool
                  case Some(nebflow.core.tools.RemoteExecutor.BgControlRoute.Peer(device)) => IO.pure(Some(device))
                  // 无归属：由 bgControlRefusal 承载（resolvedDevice 恒 None，永不投递）。
                  case Some(nebflow.core.tools.RemoteExecutor.BgControlRoute.Refuse(_)) => IO.pure(None)
                  case None =>
                    remoteDeviceOpt match
                      case Some(target) => peerIfNotSelf(target)
                      case None => IO.pure(None)
                }
                val localOrRemoteExec: IO[ToolExecResult] = resolvedDevice.flatMap { resolved =>
                  resolved match
                    case Some(deviceName) if RemoteExecutor.current.isDefined =>
                      var remoteInput = RemoteShellLane.stripPrivateKeys(finalInput.remove("device"))
                      // 「命令 cwd 指向设备 workspace」（跨设备批 2026-10-25）：会话默认
                      // 设备上下文在场时，Bash 下发注入 `cwd` = 设备盘 workspace——对端
                      // 接收面（remote-exec/relay 的 params.cwd → ToolContext.sessionCwd）
                      // 使对端 shell 初 cwd 即设备工作区。模型显式给了 cwd 则不覆盖。
                      //
                      // 项目绑定批（2026-11-29）加固：**只在目标就是本绑定设备时**注入
                      // 绑定根——显式点名另一台设备的调用不复用项目 cwd（那台机器上
                      // 没有这条路径，注入 = 造「路径错觉」），也不污染本会话的 cwd 记账
                      // （本机壳会话根本没参与本次调用）。无绑定的节点轨沿用旧形态，
                      // 但同样加上「目标 = 会话默认设备」这一条，避免跨机路径错觉。
                      //
                      // S1 收口批（2026-11-29）：绑定根是**座椅**（引擎默认起点），不是
                      // 一次性 cwd——改前它走 `cwd` 键，接收面按「模型显式单次」处理 ⇒
                      // 每条调用都被按次钉回项目根，S1（同一会话成功后保留 cwd）在绑定腿
                      // 永不生效（缺陷本体与线级契约见 [[nebflow.core.tools.RemoteShellLane]]）。
                      // 故绑定腿改写 `seatCwd`；节点轨（无绑定）仍走 `cwd`，逐字不变。
                      //
                      // 车道键**无条件**随 Bash 下发（含显式异设备腿与控制腿）：接收端据
                      // 它分 shell 会话，跨 delegate 不再共用字面 "default"。取值只来自
                      // 引擎侧会话身份（`ctx.sessionId`），不看模型参数、不看命令自报。
                      if call.name == "Bash" then
                        RemoteShellLane.laneKey(ctx.sessionId).foreach { key =>
                          remoteInput = remoteInput.add(RemoteShellLane.SessionParam, key.asJson)
                        }
                        // 宿主代跑的分离作业（跨设备后台：宿主摘旗、代跑同步 exec、
                        // 自行通知）⇒ 显式标记：对端照常执行/读数，但**不**推进会话
                        // cwd 记账（否则一条 `cd x && …` 的设备后台任务会把车道挪走）。
                        val detachedNow =
                          remoteInput("run_in_background").flatMap(_.asBoolean).getOrElse(false) ||
                            remoteInput("persistent").flatMap(_.asBoolean).getOrElse(false)
                        if detachedNow then remoteInput = remoteInput.add(RemoteShellLane.DetachedParam, true.asJson)
                      val prepareRemoteInput: IO[JsonObject] =
                        if call.name == "Bash" && !remoteInput.contains("cwd") then
                          ctx.projectBinding match
                            case Some(b) if b.matchesDevice(deviceName) =>
                              val allowBoundRoot: IO[Boolean] =
                                if explicitDeviceRaw.isEmpty then IO.pure(true)
                                else nebflow.core.project.ProjectBindingRevalidate.revalidate(b).map(_.isRight)
                              allowBoundRoot.map { ok =>
                                val boundRoot = b.projectRoot.trim
                                if !ok || boundRoot.isEmpty then remoteInput
                                else
                                  // 座椅 + **旧面镜像**：镜像给未升级的对端（它不认识
                                  // seatCwd，仍按旧语义读 cwd ⇒ 行为逐字不变，只是还没
                                  // 有 S1）；已升级的对端把「cwd 逐字等于座椅」识别为镜像
                                  // 并剥离（见 [[RemoteShellLane.ofParams]]），S1 才成立。
                                  remoteInput
                                    .add(RemoteShellLane.SeatCwdParam, boundRoot.asJson)
                                    .add(RemoteShellLane.SeatMirrorParam, true.asJson)
                                    .add("cwd", boundRoot.asJson)
                              }
                            case Some(_) => IO.pure(remoteInput) // 显式异设备：不注入本绑定的根（无路径错觉）
                            case None =>
                              val legacyWorkspace = ctx.sessionDeviceWorkspace.filter(_ =>
                                ctx.sessionDevice.exists(s => AgentSessionExecution.sameDevice(s, deviceName))
                              )
                              val next = legacyWorkspace.map(_.trim).filter(_.nonEmpty).fold(remoteInput) { ws =>
                                remoteInput.add("cwd", ws.asJson)
                              }
                              IO.pure(next)
                        else IO.pure(remoteInput)
                      prepareRemoteInput.flatMap { finalRemoteInput =>
                        remoteInput = finalRemoteInput
                        val exec = RemoteExecutor.current.get
                        val targetPlatformIO: IO[String] =
                          exec.neblinkServiceOpt match
                            case Some(svc) =>
                              svc.peers
                                .map(ps =>
                                  RemoteExecutor
                                    .resolvePeer(deviceName, ps)
                                    .toOption
                                    .map(_.platform)
                                    .filter(_.nonEmpty)
                                    .orElse(
                                      ctx.projectBinding
                                        .filter(_.matchesDevice(deviceName))
                                        .map(_.environment.platform)
                                    )
                                    .getOrElse("")
                                )
                                .handleError(_ => "")
                            case None =>
                              IO.pure(
                                ctx.projectBinding
                                  .filter(_.matchesDevice(deviceName))
                                  .map(_.environment.platform)
                                  .getOrElse("")
                              )
                        targetPlatformIO.flatMap { targetPlatform =>
                          RemoteExecutor.checkDevicePathMismatch(
                            call.name,
                            remoteInput,
                            deviceName,
                            targetPlatform
                          ) match
                            case Some(mismatchMsg) =>
                              logger.warn(s"$logCtx $mismatchMsg") *>
                                IO.pure(ToolExecResult(mismatchMsg, isError = true))
                            case None =>
                              logger.info(s"$logCtx Remote tool: [${deviceName}] ${tool.summarize(remoteInput)}")
                              exec.execute(deviceName, call.name, remoteInput, Some(ctx)).flatMap {
                                case Right(result) =>
                                  // A1（作者裁定 2026-09-16）：设备腿的结果域恒为 `String`（视觉块
                                  // **从未产生**），故远端结果命中 `[image: …]` 标记时经**既有**
                                  // FileTransfer 回拉字节并在**调用侧**构块——即判词 L6（调用侧注入
                                  // 缺失）的补点。形态与本地分支对齐（:1763 取块 / :1774 置块），
                                  // 不复刻机制：回拉/解码/超限一律降级为 None（该方法内自吞 + WARN），
                                  // 🔴 绝不让取字节失败把工具调用整体打挂或吞掉原输出。
                                  exec
                                    .remoteReadImages(deviceName, call.name, remoteInput, result)
                                    .flatMap { imageBlocks =>
                                      hookEngine.afterTool(call.name, finalInput, result, true, hookCtx).map {
                                        postResult =>
                                          val hookSuffix = postResult.additionalContext.getOrElse("")
                                          ToolExecResult(
                                            result + (if hookSuffix.nonEmpty then s"\n\n$hookSuffix" else ""),
                                            frontendContent = Some(result),
                                            imageBlocks = imageBlocks
                                          )
                                      }
                                    }
                                case Left(err) =>
                                  val annotatedErr = RemoteExecutor.annotateDeviceError(err, deviceName, targetPlatform)
                                  hookEngine
                                    .afterToolFailure(call.name, finalInput, annotatedErr.message, hookCtx)
                                    .map { postResult =>
                                      val appended = postResult.additionalContext match
                                        case Some(r) => s"${annotatedErr.message}\n\n$r"
                                        case None => annotatedErr.message
                                      ToolExecResult(appended, isError = true)
                                    }
                              }
                        }
                      }
                    case Some(deviceName) =>
                      IO.pure(
                        ToolExecResult(
                          s"Device '$deviceName' cannot be routed: remote executor is unavailable.",
                          isError = true
                        )
                      )
                    case None =>
                      // 非 remoteable 工具带 `device`（stray 输入：旧提示词 / 外部客户端 /
                      // hook 注入）⇒ 作者逐字三条语义，🔴 禁实现成「静默忽略」或「自动改写目标」：
                      //   ① **不投对端**——remoteDeviceOpt 对非名单工具恒 None，永不进远端分支；
                      //   ② **参数原样传给工具**——下面 `tool.call(finalInput, ctx)` 用的
                      //      `finalInput` **未改写、未删除 device 键**（禁改写 / 禁丢弃）；
                      //   ③ **WARN + 事件（可见）**——WARN 落 stand.log，事件经
                      //      AgentCommand.ExternalEvent 进 agent 事件面（logAgentEvent +
                      //      可见外部事件注入），不静默。
                      val strayDeviceNotice: IO[Unit] = strayDeviceOpt match
                        case None => IO.unit
                        case Some(strayDevice) =>
                          val remoteableList = RemoteExecutor.remoteableTools.toList.sorted.mkString("/")
                          val warnIO: IO[Unit] = logger.warn(
                            s"$logCtx device=\"$strayDevice\" on non-remoteable tool '${call.name}' — " +
                              s"NOT routed to the peer (remoteable = $remoteableList); " +
                              "the parameter is passed to the tool UNCHANGED (S3: no silent ignore, no target rewrite)."
                          )
                          // 🔴 `ActorRef.!` 返回的是**惰性 `IO[Unit]`**（见 actor/ActorRef.scala）
                          // ——必须在本 IO 链里被真正执行，禁用 `foreach`/丢弃式调用（那等于不发）。
                          val eventIO: IO[Unit] = ctx.agentActorRef match
                            case Some(ref) =>
                              ref ! AgentCommand.ExternalEvent(
                                source = "engine",
                                eventType = "device-stray",
                                payload =
                                  s"""device="$strayDevice" was passed to '${call.name}', which is NOT a remoteable tool """ +
                                    s"""(remoteable = $remoteableList). """ +
                                    "The call was executed locally and the parameter was passed to the tool UNCHANGED — nothing was routed to that device.",
                                metadata = JsonObject(
                                  "tool" -> call.name.asJson,
                                  "device" -> strayDevice.asJson,
                                  "reason" -> "not-remoteable".asJson
                                )
                              )
                            case None => IO.unit
                          warnIO *> eventIO
                      // WebSearch P0: Tier 2 routing — capable provider executes
                      // the search natively (SLA-backed, with provenance); any
                      // miss degrades to the builtin aggregation (Tier 3).
                      val baseCall: IO[Either[ToolError, String]] = tool.call(finalInput, ctx)
                      val routedCall: IO[Either[ToolError, String]] =
                        if call.name == "WebSearch" then routeWebSearchThroughProvider(finalInput, ctx, baseCall)
                        else if call.name == "WebFetch" then routeWebFetchThroughProvider(finalInput, ctx, baseCall)
                        else baseCall
                      strayDeviceNotice *> routedCall.flatMap {
                        case Left(err) =>
                          val effectiveErr =
                            if remoteable then
                              val osLower = sys.props.getOrElse("os.name", "").toLowerCase
                              val localPlat =
                                if osLower.contains("win") then "windows"
                                else if osLower.contains("mac") then "macos"
                                else if osLower.contains("nux") || osLower.contains("nix") then "linux"
                                else "unknown"
                              RemoteExecutor.annotateDeviceError(err, "local", localPlat)
                            else err
                          hookEngine.afterToolFailure(call.name, finalInput, effectiveErr.message, hookCtx).map {
                            postResult =>
                              val appended = postResult.additionalContext match
                                case Some(r) => s"${effectiveErr.message}\n\n$r"
                                case None => effectiveErr.message
                              ToolExecResult(appended, isError = true)
                          }
                        case Right(result) =>
                          val isFileEdit = call.name == "Edit" || call.name == "Write"
                          val imageBlocks = tool.extractImages(finalInput, result)
                          hookEngine.afterTool(call.name, finalInput, result, true, hookCtx).map { postResult =>
                            val hookSuffix = postResult.additionalContext.getOrElse("")
                            // 模型面-用户面分离（imgticket 批 ii，作者 #687-D 2026-09-16）：
                            // `result` 是工具的原样返回 —— 它同时是**用户面**（下面的
                            // `frontendContent`，逐字进 ToolEnd 帧与 .ui.json）与模型面的
                            // 起点。工具可以用 `modelFacingResult` 只收窄**模型面**
                            // （Card：整张卡片载荷 → 计数 + warnings 摘要），用户面一字不动。
                            // 🔴 此前 Card 的模型面恒为整张载荷（本行原有一个 `if false`
                            // 常量假分支写着 `"Card (title) rendered"`，从未生效）——
                            // 那段死码由本批删除：模型面现在是工具自己声明的投影，不再
                            // 由引擎对工具名做特判（引擎不复制任何工具的载荷知识）。
                            val llmContent =
                              if isFileEdit then nebflow.core.summarizeToolResult(call, result)
                              else tool.modelFacingResult(result)
                            ToolExecResult(
                              llmContent + (if hookSuffix.nonEmpty then s"\n\n$hookSuffix" else ""),
                              frontendContent = Some(result + (if hookSuffix.nonEmpty then s"\n\n$hookSuffix" else "")),
                              imageBlocks = imageBlocks,
                              subagentBoundaryReturn =
                                call.name == "Subagent" && (tool eq nebflow.core.tools.SubagentTool)
                            )
                          }
                      }
                } // resolved device and enforcement
                val execIO: IO[ToolExecResult] = enforceRefusal.getOrElse(
                  // 项目绑定再校验先于一切投递（失效的绑定不得静默继续；零执行、零误投）。
                  bindingRefusal.flatMap {
                    case Some(refusal) => IO.pure(refusal)
                    case None =>
                      bgControlRefusal.flatMap {
                        // 无可靠归属 ⇒ 显式拒绝，零投递（不猜设备、不盲发取消）。
                        case Some(refusal) => IO.pure(refusal)
                        case None => localOrRemoteExec
                      }
                  }
                )
                execIO.handleErrorWith {
                  case _: UserAbort => IO.raiseError(new UserAbort())
                  case e => IO.pure(ToolExecResult(s"Tool execution error: ${e.getMessage}", isError = true))
                }
            }
            .flatTap { result =>
              val elapsed = (System.nanoTime() - start) / 1_000_000
              // 原 nebflow.log 文本行零改动（100 字截断维持现状）
              val textLine =
                if result.isError then
                  logger.warn(s"$logCtx Tool $summary failed (${elapsed}ms): ${result.content.take(100)}")
                else logger.info(s"$logCtx Tool $summary OK (${elapsed}ms)")
              // 方案 B：结构化 JSONL（errorText 全量不截断）
              // 例程自检降频批（2026-10-29）：工具成功落点 = 会话活动时钟的
              // 唯一写点（ScheduledTaskService 据此判例行任务空转）——失败
              // 不算活动（失败的工具调用不构成「有动作」的证据）。
              val activityRecord =
                if result.isError then IO.unit else nebflow.core.eventtask.SessionToolActivity.record(ctx.sessionId)
              textLine *> activityRecord *> logToolStructured(call, ctx, result, elapsedMs = elapsed)
            }
        }
      case None =>
        // §2.1 收敛：此路径原先绕过 flatTap（无文本行、无结构化记录）——
        // 现补结构化写入（文本行为保持零改动仍不新增）。
        // R2 批（2026-09-12，B5-c 残余形态 C-1）：退役工具的**可诊断错误**——
        // 迁移指引表先查，命中则把「改用什么」写进错误文案，再退回通用兜底。
        // 本表**只产错误文案、零执行面**（硬禁静默 no-op 与悄悄转发）。
        val msg = AgentCore.RetiredToolGuides.get(call.name) match
          case Some(guide) => s"Tool '${call.name}' is not available. $guide"
          case None => s"No such tool available: ${call.name}"
        val r = ToolExecResult(msg, isError = true)
        logToolStructured(call, ctx, r).as(r)

  /**
   * WebSearch P0: Tier 2 routing for the WebSearch tool call. When the
   * session's provider has native search (zhipu/kimi/qwen — resolved from
   * the agent's model chain head) and the call did NOT pin a specific
   * engine, the search runs on the provider; results carry provenance
   * ("Search source: provider:<id>") and structured URLs. Any miss — no
   * capability, no search evidence, or an execution error — degrades to the
   * builtin aggregation (Tier 3, annotated non-guaranteed). An explicitly
   * requested engine (e.g. engine="arXiv") always goes to the builtin path:
   * the caller asked for THAT engine.
   */
  private def routeWebSearchThroughProvider(
    input: JsonObject,
    ctx: ToolContext,
    fallback: IO[Either[ToolError, String]]
  ): IO[Either[ToolError, String]] =
    val enginePinned = input("engine").flatMap(_.asString).exists(_.trim.nonEmpty)
    val query = input("query").flatMap(_.asString).getOrElse("")
    if enginePinned || query.isBlank then fallback
    else
      nebflow.llm.SearchProviderResolver
        .executeProviderSearchFor(
          query,
          ctx.llm,
          ctx.sessionId.getOrElse(""),
          ctx.agentDef.map(_.name).getOrElse("-"),
          ctx.agentDef.flatMap(_.model),
          health = ctx.sharedResources.map(_.healthMonitor)
        )
        .flatMap {
          case Some(result) => IO.pure(Right(result))
          case None => fallback
        }

    end if

  end routeWebSearchThroughProvider

  /**
   * Standalone fetch routing (DeepSeek Fetch leg): when `search.fetchProvider`
   * is configured & enabled, routes WebFetch through `executeProviderFetchFor`.
   * Unconfigured, disabled, or failed calls degrade cleanly to built-in `WebFetchTool`.
   */
  private def routeWebFetchThroughProvider(
    input: JsonObject,
    ctx: ToolContext,
    fallback: IO[Either[ToolError, String]]
  ): IO[Either[ToolError, String]] =
    val url = input("url").flatMap(_.asString).getOrElse("").trim
    val maxChars = input("maxChars").flatMap(_.asNumber).flatMap(_.toInt).getOrElse(20_000)
    if url.isEmpty then fallback
    else
      nebflow.llm.SearchProviderResolver
        .executeProviderFetchFor(
          url,
          maxChars = maxChars,
          health = ctx.sharedResources.map(_.healthMonitor)
        )
        .flatMap {
          case Some(result) => IO.pure(Right(result))
          case None => fallback
        }
  end routeWebFetchThroughProvider

  protected def buildAllowedToolSet(
    agentDef: AgentDef,
    depth: Int = 0,
    isFlowNode: Boolean = false,
    isTeamLead: Boolean = false,
    userFacingNode: Boolean = false,
    guardrailsOn: Boolean = false,
    projectBoardSession: Boolean = false,
    flowNodeSession: Boolean = false,
    isDispatcher: Boolean = false,
    delegateSession: Boolean = false,
    askSession: Boolean = false,
    /** GitViz retains scoped extra tools in addition to ordinary grants. */
    askGitViz: Boolean = false,
    /** Phase 3: temp session (sessionKind = "temp") gets unified kernel base + Card + WebSearch + ChatHistorySearch + SendMessage. */
    tempSession: Boolean = false,
    /** 双模式批：delegate 会话生效执行形态（None = 总闸关/未判定——本参数全部分叉即失效）。 */
    delegateMode: Option[String] = None,
    /** dynload-layer2 批：所属会话 id（第二层挂载账本判据腿；None = 旧形态逐字节）。 */
    sessionId: Option[String] = None,
    /** 生图设置开关（默认读 AgentCore.isImageGenToolEnabled；测试可显式注入）。 */
    imagegenEnabled: Boolean = AgentCore.isImageGenToolEnabled
  ): Set[String] =
    // Ask uses the ordinary authorization chain; scoped extras are added at the end.
    // 阶段 2c（§C.1/裁定 11）：收敛三定义（Nebula/project-dispatcher/general）
    // 的 agent.json tools 声明整体失效——工具面全部机制固定，零配置。存量
    // agent.json 里的文件工具声明（Nebula 六件 / dispatcher Write+Edit）由此
    // 自动变 no-op（定义层与机制层解耦，改定义不破机制）。
    val base =
      if AgentCore.ConvergedAgentNames.contains(agentDef.name) then Set.empty[String]
      else
        agentDef.tools match
          case Nil => Set.empty[String]
          case List("*") => ToolRegistry.ALL_TOOLS.map(_.name).toSet
          case names => names.toSet
    // 阶段 2d（D.1-11）：SendMessage 声明式注入通道删除——机制固定唯一
    // 授权（RootOrchestrationTools，2c 起）。任何 agent.json 声明（含 "*"）
    // 不再授能（TeamTaskTools 防逃逸先例：the tool name IS the permission
    // boundary）。Root 的静态集照常携带该工具，行为零变化。
    val declaredBase = base - "SendMessage"
    // Fixed tools are auto-injected based on agent category — they don't
    // need to be listed in agent.json. Mail is team-only. 阶段 2d（D.1-1）：
    // 注入唯一入口 = fixedToolsForDef——收敛三角色直接返回静态集常量（收口），
    // team/flow/legacy standalone 走 legacy 分支。
    val withBuiltin = declaredBase ++ AgentCore.fixedToolsFor(agentDef)
    // FlowTrigger 白名单注入已退役（2026-09-06 工具面裁撤批，作者裁定提前执行
    // 阶段 2d 子集）：agent.json flows 声明解析保留（决策 A①——legacy 授能中
    // 声明字段活到阶段 3），但不再驱动任何工具注入；FlowTrigger 工具本身已从
    // ToolRegistry 摘除。Nebula 的旧体系退役口径（2026-09-05 08:40 裁定）不变。
    val isRoot = agentDef.name == RootAgentIdentity.Name
    // Nebula 专属剥离（单点语义 AgentCore.exclusiveToolsFor）：Nebula 全保留
    // （空集）；dream 豁免 MemoryNote（2026-09-05 作者签准——动作面原受记账工具
    // 的 DREAM_APPEND_DENIED 约束、append 不可用，该约束随工具与队列族退役
    // 2026-09-29 一并消失；授能豁免本身保留，收口归 e5 批）；其余身份剥全集，
    // 行为零变化。
    val rootFiltered = withBuiltin -- AgentCore.exclusiveToolsFor(agentDef.name)
    // Block 1 (supervision trio §C2, 2026-08-27): AgentControl mechanism-layer
    // grant — a team lead (Manager) gains subtree-scoped control over its own
    // team (members + their sub-agents; the subtree guard in AgentControlTool
    // enforces the scope), Nebula keeps global authority. The grant is the
    // ONLY source: declaring AgentControl in agent.json grants nothing
    // (the tool name IS the permission boundary).
    val controlGrant = if isRoot || isTeamLead then Set("AgentControl") else Set.empty[String]
    val withControl = (rootFiltered -- Set("AgentControl")) ++ controlGrant
    // Task tools: Nebula/lead 专属的 session 域 TaskCreate/TaskUpdate 已退役
    // （任务工具重做 2026-08-30）。团队类型面删除批阶段 B2 后 TeamTask* 已无
    // 注入源（工具已删），depth≥2 的 "*" 叶子剥离随之失去对象 ⇒ 本段仅保留
    // 结构位（withControl 原样透传）。
    val taskFiltered = withControl
    // MCP tools: agents may use MCP tools from explicitly granted servers
    // (mcpServers) plus their own dedicated agent-scoped servers, which are
    // always auto-allowed. Tool names are mcp__<serverId>__<tool>; dedicated
    // servers use serverId "agent-<agentName>-<serverName>".
    val agentOwnPrefix = s"mcp__agent-${agentDef.name}-"
    // 阶段 2d（D.1-9）：converged 三角色 agent.json mcpServers 声明退役——与
    // tools 声明同批失效（裁定 11 机制固定零配置）。三角色的 MCP 唯一通道 =
    // node.plugins 分配（pluginMcpServers，§B.4）；定义层 mcpServers 不再授能。
    val effectiveMcpServers =
      if AgentCore.ConvergedAgentNames.contains(agentDef.name) then Nil else agentDef.mcpServers
    // 阶段 2b Plugins（§B.4 第 4 步）：node 分配的 plugin MCP 前缀来源——
    // serverId `plugin_<p>_<s>` → 工具名 `mcp__plugin_<p>_<s>__<t>`。分配链
    // （NodeEdit plugins 参数 → 信任门解析 → PluginMcpManager 启动）是唯一授权
    // 源；未受信（即被封禁）plugin 根本到不了这里（resolve 即 failNode）。
    // 注：这是「追加」而非「保留」——base 宇宙（agentDef.tools + fixed）天然
    // 不含 mcp__* 名，须从注册表按前缀捞取并入（蓝图 §B.4-③「追加对应前缀」）；
    // 配额期间 server 未注册的工具名自然落空（注册表即事实源）。
    // dynload-layer2 第二层（作者令 08:27）：会话挂载账本（agent 自选挂载，确认卡
    // 批准后记账）的 serverId 并回同一判据腿——与 spawn 授予同形状，零新机制；
    // 账本空 / 无 sessionId ⇒ 逐字节不变。
    val allGrantIds = agentDef.pluginMcpServers ++ nebflow.core.plugin.SessionPluginMounts.serverIdsFor(sessionId)
    val pluginPrefixes = allGrantIds.map(sid => s"mcp__${sid}__")
    val pluginAppended =
      if pluginPrefixes.isEmpty then taskFiltered
      else
        val pluginMcpNames = ToolRegistry.registeredToolNames.filter(t => pluginPrefixes.exists(t.startsWith))
        taskFiltered ++ pluginMcpNames
    val mcpFiltered =
      if effectiveMcpServers.isEmpty then
        pluginAppended.filter(t =>
          !t.startsWith("mcp__") || t.startsWith(agentOwnPrefix) || pluginPrefixes.exists(t.startsWith)
        )
      else
        val prefixes = effectiveMcpServers.map(sid => s"mcp__${sid}__")
        pluginAppended.filter(t =>
          !t.startsWith("mcp__") || t.startsWith(agentOwnPrefix) || prefixes.exists(t.startsWith) ||
            pluginPrefixes.exists(t.startsWith)
        )
    // Flow nodes are isolated leaves: no delegation tools and no team task-board
    // tools left (TeamTask* retired in the B2 batch; the SubTask tool name is inert
    // after B3 — the blocking subagent entry point is `Subagent`, so only
    // `Delegate` remains to strip). Mail stays available to team-category nodes.
    val categoryFiltered =
      if isFlowNode then
        val leafStripped = mcpFiltered - "Delegate"
        // 轨道二 #5（专用化护栏，设计 §C1）：T1 flow worker 默认剥离面向用户
        // 的展示类工具——引擎级剥离而非提示词恳求（deck-v6 实证：提示词约束在
        // 错位人设下会被推翻）。即使 agent.json 显式声明也扣掉；userFacing:true
        // 节点（白名单）豁免。策略=「写文件给下游」≠「Pop 给用户」。
        // G8（2026-09-08 作者 gate，D6 spec §3.2）：AskUserQuestion 对本剥离链
        // （isFlowNode 会话，项目节点同走此分支）豁免——节点提问有来源标注
        // 「项目 · 节点」+ node-ask 留痕事件对分发器审计可见（F1F2 批同窗落地），
        // 与「错位人设下表演性交付」风险面不同；Pop 仍剥（展示交付无留痕约束）。
        // 不豁免的暗坑：guardrails 一开即静默收回提问工具，「开着开着不能问了」。
        if guardrailsOn && !userFacingNode then
          leafStripped -- (nebflow.core.Guardrails.FlowWorkerStrippedTools - "AskUserQuestion")
        else leafStripped
      // Flow agents have no Mail — flow nodes report their result as plain
      // text output consumed by the executor (the structured FlowReport
      // verdict channel retired 2026-09-06).
      // Structurally defends against the 08-14 P0 root cause: a flow agent
      // whose agent.json lists Mail (or uses "*") could block forever on a
      // Mail ask (flow callers cannot receive background notifications).
      else if agentDef.category == "flow" then mcpFiltered - "Mail"
      else mcpFiltered
    // 阶段 2b Plugins（§B.6 内建工具授予）：org.nebflow/tools 申请的 builtin 工具
    // 追加在全部角色过滤之后——信任门审批是授权权威（§B.3 审批清单必审区块），
    // 审批通过 = 用户明确授予该节点此工具；白名单 {WebSearch, WebFetch, Curl}
    // （2026-09-10 作者裁定：Pop 移出——收归 Nebula 专属，插件再授予通道关闭）
    // 在 PluginRegistry 装载层强制，此处再过滤一次（纵深防御：损坏的 AgentDef
    // 也造不出白名单外授予）。编排类工具（Task/Mail/NodeEdit 等）永不进白名单，
    // §C.1 静态矩阵不被 plugin 授予绕过。
    // dynload-layer2 第二层：会话挂载账本贡献的白名单 builtin 授予（装载层过滤
    // 已在记账时做——这里纵深防御再过滤一次，同款纪律）。
    val pluginGranted =
      categoryFiltered ++ (agentDef.pluginTools ++
        nebflow.core.plugin.SessionPluginMounts.builtinToolsFor(sessionId))
        .filter(nebflow.core.plugin.PluginRegistry.BuiltinToolWhitelist)
    // TaskBoard（20260908 任务板批 2，规格 §1c）：project 会话按身份挂载——
    // projectBoardSession = isDispatcher || flowNodeId.isDefined（分发器/项目节点）。
    // 追加点在全部角色过滤与 NebulaExclusiveTools 剥离【之后】：分发器固定面
    // 九件先被 nebulaFiltered 剥、此处按会话身份重挂，两段不冲突；双轨 flow/
    // team/Nebula 会话 flag=false 恒不挂（工具面 + 工具内身份拒绝双保险 §1d-4）。
    // Batch 1 (dispatcher + FlowMap removal): TaskBoard, isDispatcher AskUserQuestion, and
    // DelegateNodeToolsFace (ChainWrite/NodeEdit/NodeList/NodeCancel) are no longer granted.
    val _ = (projectBoardSession, delegateMode)
    val withDelegateFace = pluginGranted
    // S6=C（N1 刀3 · v3 §7.2 ①授权面扩＝创建者 delegate＋root）：delegate 会话挂
    // Mail——地址面经 MailTool.layeredRoute 分层判据收窄为自己作用域的
    // `node:<id|name>` 腿（SenderRole.Delegate 单点；其余形态显式越界报错）。同段
    // 追加（全部角色过滤与 NebulaExclusiveTools 剥离之后）：挂载面授权 + 工具内
    // 地址面分层 = 双保险（TaskBoard 同款纪律）；kernel-def 的极简内核
    // 纪律不受扰——本授能只对 delegateSession 身份生效，Subagent/AgentFlow 步会话
    // 不经此腿。
    val withDelegateMail = if delegateSession then withDelegateFace + "Mail" else withDelegateFace
    // Strip only the two Ask-exclusive message/history tools from other roles.
    // Shared lookup tools and Bash retain their existing role permissions.
    // B3：`SubTask` 工具名已退役（不在注册表）⇒ 剥离集不再需要它。
    // browser-verbs-p0 插件分发裁定（作者 2026-11-22）：引擎工具面（浏览器九动词）经**挂载的插件**
    // 授予——plugin 声明 `org.nebflow/engine-tools`，PluginMcpManager.acquire 产出前缀来源
    // `plugin_<p>_engine`（无子进程）。本腿仅认挂载态：agentDef.pluginMcpServers 含该前缀 ⇒ 并入
    // EngineToolWhitelist（现即九动词；挂载判据是插件有 engine-tools 声明，粒度为白名单整集——
    // 按插件逐名授予需 AgentDef 新增字段，留作后续）；无挂载 ⇒ 空集（默认工具面无名字）。不看身份名单。
    // dynload-layer2 第二层：账本 serverId 并入同一 engineGrant 判据（含 plugin_<p>_engine
    // 前缀——挂载即整插件授权，改令第 1 条）。
    val pluginEngineGrant =
      nebflow.core.plugin.PluginRegistry.engineGrantFor(
        agentDef.pluginMcpServers ++ nebflow.core.plugin.SessionPluginMounts.serverIdsFor(sessionId)
      )
    val stripSet =
      if isRoot then nebflow.core.ask.AskSessions.AskExclusiveTools
      else nebflow.core.ask.AskSessions.AskExclusiveTools ++ nebflow.core.ask.AskSessions.UserFacingOnlyTools
    val ordinary = (withDelegateMail ++ pluginEngineGrant) -- stripSet
    val imagegenTools = if imagegenEnabled then Set("GenerateImage") else Set.empty[String]
    val baseResult =
      // 九动词全会话层面放行批（2026-12-11）：Canvas Ask / GitViz 的**封闭工具面**照旧，
      // 只并入挂载态引擎授权（`pluginEngineGrant`）——未挂载 ⇒ 空集 ⇒ 逐字节零变化；
      // 挂了 browser-use 才有九动词名字可调（否则身份门放行了也没有名字送达）。
      if askGitViz then nebflow.core.ask.AskSessions.GitVizAllowedTools ++ pluginEngineGrant
      else if askSession then nebflow.core.ask.AskSessions.AllowedTools ++ pluginEngineGrant
      else if tempSession then
        val ledgerServerIds = nebflow.core.plugin.SessionPluginMounts.serverIdsFor(sessionId)
        val ledgerMcpTools =
          if ledgerServerIds.isEmpty then Set.empty[String]
          else
            val prefixes = ledgerServerIds.map(sid => s"mcp__${sid}__")
            ToolRegistry.registeredToolNames.filter(t => prefixes.exists(t.startsWith))
        val ledgerEngineTools = nebflow.core.plugin.PluginRegistry.engineGrantFor(ledgerServerIds)
        val ledgerBuiltinTools =
          nebflow.core.plugin.SessionPluginMounts
            .builtinToolsFor(sessionId)
            .filter(nebflow.core.plugin.PluginRegistry.BuiltinToolWhitelist)
        nebflow.core.ask.AskSessions
          .tempSessionAllowedTools(imagegenEnabled) ++ ledgerMcpTools ++ ledgerEngineTools ++ ledgerBuiltinTools
      else if agentDef.name == nebflow.core.entity.BuiltinAgents.SubagentWorkerName || agentDef.name == nebflow.core.entity.BuiltinAgents.SubagentName
      then ordinary
      else if isUserFacingStandaloneBot(agentDef, depth, isFlowNode, delegateSession, askSession, askGitViz) then
        ordinary + "request_plugin_mount" + nebflow.core.tools.AskUserQuestionTool.Name + "SendMessage" + nebflow.core.tools.SocialReadTool.Name ++ imagegenTools
      else ordinary + "request_plugin_mount"
    agentDef.parentAllowedTools.fold(baseResult)(baseResult.intersect)

  end buildAllowedToolSet

  /**
   * **执行身份角色抉择单点**（2026-12-11 作者令 ①②；纯函数，发放点与单测共用）。
   *
   * 会话层面 → 身份角色（[[nebflow.core.tools.ToolExecutionIdentity.issue]] 的合法域）：
   *   - `root`：Nebula 主会话（depth 0）；
   *   - `temp`：临时会话（depth 0，sessionKind = temp / 名字 = temp）；
   *   - `bot`：用户可见会话层面（depth 0：bot 账号 / 分发器 / 用户可见 bot / Canvas Ask / GitViz / depth-0 delegate 会话）；
   *   - `subagent`：depth > 0 的一切子会话（delegate / subagent / blocking subagent / 邮件唤醒 agent ——
   *     delegate 的 `childDepth = parentDepth + 1 ≥ 1`，故 delegate 恒走本腿）。
   *
   * 角色**本身不授权**：它只是执行身份的分类，工具各自 opt-in 认哪些层面
   * （`Tool.allowsTempSessionIdentity` / `allowsBotSessionIdentity` / `allowsSubagentIdentity`）。
   * 无任一层面命中 ⇒ None（该会话的工具调用拿不到执行身份，trusted-identity 工具对它 fail-closed）。
   */
  private[agent] def toolExecutionIdentityRole(
    agentName: String,
    depth: Int,
    tempSession: Boolean,
    botRecordPresent: Boolean,
    dispatcher: Boolean,
    userFacingBot: Boolean,
    askSession: Boolean,
    askGitViz: Boolean,
    delegateSession: Boolean
  ): Option[String] =
    if depth == 0 && agentName == nebflow.actor.RootAgentIdentity.Name then Some("root")
    else if depth == 0 && (tempSession || agentName == BotIdentityResolver.TempSessionAgentName) then Some("temp")
    else if depth == 0 && (botRecordPresent || dispatcher || userFacingBot || askSession || askGitViz || delegateSession)
    then Some("bot")
    else if depth > 0 then Some("subagent")
    else None

  private[agent] def isUserFacingStandaloneBot(
    agentDef: AgentDef,
    depth: Int,
    isFlowNode: Boolean,
    delegateSession: Boolean,
    askSession: Boolean,
    askGitViz: Boolean
  ): Boolean =
    depth == 0 &&
      !isFlowNode &&
      !delegateSession &&
      !askSession &&
      !askGitViz &&
      agentDef.category != "flow" &&
      agentDef.category != "team" &&
      agentDef.name != nebflow.core.entity.BuiltinAgents.ExecutorName &&
      agentDef.name != nebflow.core.entity.BuiltinAgents.SubagentName &&
      agentDef.name != nebflow.core.entity.BuiltinAgents.SubagentWorkerName

  protected def buildToolList(
    agentDef: AgentDef,
    depth: Int = 0,
    isFlowNode: Boolean = false,
    isTeamLead: Boolean = false,
    userFacingNode: Boolean = false,
    guardrailsOn: Boolean = false,
    projectBoardSession: Boolean = false,
    flowNodeSession: Boolean = false,
    flowNodeRole: Option[String] = None,
    isDispatcher: Boolean = false,
    delegateSession: Boolean = false,
    askSession: Boolean = false,
    /** gitviz 分支管理问答批（2026-11-19 第二轮）：更窄的 ask 工具面（无 Bash）。 */
    askGitViz: Boolean = false,
    /** temp 会话（sessionKind = "temp"）：仅保留 TempSessionAllowedTools。 */
    tempSession: Boolean = false,
    /** 双模式批：delegate 会话生效执行形态（None = 总闸关/未判定）。 */
    delegateMode: Option[String] = None,
    /** browser-tools-wire-grant 批：dynload 开关快照（缺省 = 读盘；测试显式传）。 */
    dynCfg: nebflow.core.DynamicToolLoadConfig.Snapshot = nebflow.core.DynamicToolLoadConfig.snapshot(),
    /** dynload-layer2 批：所属会话 id（透传 buildToolPlan；None = 旧形态）。 */
    sessionId: Option[String] = None,
    /** 生图设置开关（默认读 AgentCore.isImageGenToolEnabled；测试可显式注入）。 */
    imagegenEnabled: Boolean = AgentCore.isImageGenToolEnabled
  ): Option[List[ToolDefinition]] =
    Some(
      buildToolPlan(
        agentDef,
        depth,
        isFlowNode,
        isTeamLead,
        userFacingNode,
        guardrailsOn,
        projectBoardSession,
        flowNodeSession,
        flowNodeRole,
        isDispatcher,
        delegateSession,
        askSession,
        askGitViz,
        tempSession,
        delegateMode,
        dynCfg,
        sessionId,
        imagegenEnabled
      ).wireTools
    )

  /**
   * 动态工具装载的**单一装配点**（dynload 批 2026-11-19）：把「新工具进入可见面」
   * 与 wire 前缀解耦——所有上 wire 的工具集都经 [[nebflow.llm.DynamicToolLoad.plan]]，
   * **禁止第二套装载路径**（追加点漂移会让前缀字节再次被编辑）。
   *
   * - Deferred 腿（原生 deferred / tool_search）：动态工具以 `defer_loading` 追加，
   *   可缓存前缀字节不动；
   * - ExecutionGate 腿（无原生支持）：动态工具移出 wire，改由**请求尾部通告**
   *   （`plan.advertisedTools` → request-only 尾巴）+ **执行门授权**
   *   （[[buildAllowedToolSet]] 在 `executeTool` 前的重评面按名放行）。
   *
   * 动态面 = 本会话插件授予的工具（plugin MCP 前缀 / plugin builtin 白名单），与
   * [[buildAllowedToolSet]] 的 `pluginAppended`/`pluginGranted` 同源（同两个 agentDef 字段）。
   */
  protected def buildToolPlan(
    agentDef: AgentDef,
    depth: Int = 0,
    isFlowNode: Boolean = false,
    isTeamLead: Boolean = false,
    userFacingNode: Boolean = false,
    guardrailsOn: Boolean = false,
    projectBoardSession: Boolean = false,
    flowNodeSession: Boolean = false,
    flowNodeRole: Option[String] = None,
    isDispatcher: Boolean = false,
    delegateSession: Boolean = false,
    askSession: Boolean = false,
    askGitViz: Boolean = false,
    /** temp 会话（sessionKind = "temp"）：仅保留 TempSessionAllowedTools。 */
    tempSession: Boolean = false,
    /** 双模式批：delegate 会话生效执行形态（None = 总闸关/未判定）。 */
    delegateMode: Option[String] = None,
    /** browser-tools-wire-grant 批：dynload 开关快照（缺省 = 读盘；测试显式传）。 */
    dynCfg: nebflow.core.DynamicToolLoadConfig.Snapshot = nebflow.core.DynamicToolLoadConfig.snapshot(),
    /** dynload-layer2 批：所属会话 id（观测面 / 第二层挂载账本判据；None = 旧形态）。 */
    sessionId: Option[String] = None,
    /** 生图设置开关（默认读 AgentCore.isImageGenToolEnabled；测试可显式注入）。 */
    imagegenEnabled: Boolean = AgentCore.isImageGenToolEnabled
  ): nebflow.llm.DynamicToolLoad.Plan =
    val allowedSet = buildAllowedToolSet(
      agentDef,
      depth,
      isFlowNode,
      isTeamLead,
      userFacingNode,
      guardrailsOn,
      projectBoardSession,
      flowNodeSession,
      isDispatcher,
      delegateSession,
      askSession,
      askGitViz,
      tempSession = tempSession,
      delegateMode,
      sessionId = sessionId,
      imagegenEnabled = imagegenEnabled
    )
    // 2026-09-06 工具面裁撤批：FlowReport 的 per-node contract describe 注入
    // 随工具退役一并移除（contract 数据本体仍在 AgentDef.flowContract，引擎
    // spawn 注入路径零触碰）。
    // 工具面按角色分化批 B2（2026-09-13）+ Q4/Q5 批（同日）：定义期分组——**第一性
    // 机制**。判据 = 身份装配单点 [[toolFaceIdentity]]（内部委托 [[isRootAgent]] /
    // `NodeRoles`；禁在此内联第二份表达式），默认分支恒基础变体（fail-closed）。
    // 成员资格逐位不变，只有目标工具那一段 `description` 因身份不同。
    val identity = AgentCore.toolFaceIdentity(agentDef, depth, flowNodeRole, isDispatcher)
    val allDefs = ToolRegistry.ALL_TOOLS.flatMap { td =>
      if !allowedSet.contains(td.name) then None
      else Some(AgentCore.schemaVariantFor(td, identity))
    }
    // 动态装载面 = 本会话插件授予的工具（plugin MCP 前缀 `mcp__plugin_<p>_<s>__*`
    // / plugin builtin 白名单名），与 buildAllowedToolSet 的 pluginAppended /
    // pluginGranted 同源（同两个 agentDef 字段：pluginMcpServers / pluginTools）。
    // dynload-layer2 第二层（作者令 08:27）：会话挂载账本的 serverId/builtin 并入
    // 同一判据——挂载插件的工具从下一腿起经 StaticWire 批量进 tools（按腿分流、
    // 一次 miss）；账本空 ⇒ 逐字节不变。
    val ledgerServerIds = nebflow.core.plugin.SessionPluginMounts.serverIdsFor(sessionId)
    val allGrantIds = agentDef.pluginMcpServers ++ ledgerServerIds
    val pluginMcpPrefixes = allGrantIds.map(sid => s"mcp__${sid}__")
    val pluginEngineTools = nebflow.core.plugin.PluginRegistry.engineGrantFor(allGrantIds)
    val ledgerBuiltins = nebflow.core.plugin.SessionPluginMounts.builtinToolsFor(sessionId)
    def isPluginLoaded(n: String): Boolean =
      pluginMcpPrefixes.exists(n.startsWith) || agentDef.pluginTools.contains(n) || ledgerBuiltins.contains(n) ||
        pluginEngineTools.contains(n)
    val (dynamicDefs, baseDefs) = allDefs.partition(td => isPluginLoaded(td.name))
    // dynload-layer2 阶段 1（观测面，插件粒度——作者 08:27 裁定）：本会话装配观测
    // 到的插件挂载 serverId 集落观测账（logs/dynload-events.jsonl + toolload 日志，
    // 集合变化才落事件）。**纯观测零 wire 行为**；无 sessionId（旧调用点/测试缺省）
    // ⇒ 不记（与改动前行为逐字节一致）。
    sessionId.foreach(sid =>
      nebflow.core.plugin.DynLoadObservation.observeSessionMounts(sid, agentDef.pluginMcpServers)
    )
    // browser-tools-wire-grant 批（2026-12-02）：①静态授予——`dynload.wireGrant.enabled`
    // （默认 true）开时非 Deferred 白名单腿判 StaticWire，动态工具从会话起始进请求
    // tools 数组（spawn 即带插件 ⇒ 每请求 wire 恒同 ⇒ 前缀从头稳定）；③腿能力闸——
    // `dynload.legCapabilityGate.enabled`（默认 true）在 ExecutionGate 档关通告面
    // （该腿发不出未声明工具名，通告只会诱发占位循环——2026-12-01 两 delegate 实证），
    // 抑制时本方法补一条如实登记日志（不许静默降级，同「缺通告 = 装载不可用」先例）。
    val mode = nebflow.llm.ToolLoadMode.forModel(agentDef.model.flatMap(_.preferred), dynCfg.wireGrant)
    val plan =
      nebflow.llm.DynamicToolLoad
        .plan(agentDef.name, mode, baseDefs, dynamicDefs, legGateSuppressAdvert = dynCfg.legCapabilityGate)
    if dynamicDefs.nonEmpty then
      // 腿能力闸抑制登记（ExecutionGate 档 + 闸开 ⇒ 通告面关 ⇒ 装载不可用，如实记）。
      if mode == nebflow.llm.ToolLoadMode.ExecutionGate && plan.advertisedTools.isEmpty then
        NebflowLogger
          .forName("nebflow.agent.toolload")
          .warnSync(
            s"dynamic tool load suppressed by leg capability gate agent=${agentDef.name} " +
              s"mode=$mode tools=[${plan.event.addedTools.mkString(",")}] — this leg cannot call " +
              s"undeclared tool names; tools are NOT loaded (advertised=0). " +
              s"Disable dynload.wireGrant to restore the (legacy) advertisement path."
          )
      // 装载点可观测事件（前缀呼吸可见）：档位 / 新装载工具 / wire 工具数前后 / 前缀指纹。
      NebflowLogger
        .forName("nebflow.agent.toolload")
        .infoSync(
          s"dynamic tool load (${plan.event.mode}) agent=${agentDef.name} " +
            s"added=[${plan.event.addedTools.mkString(",")}] " +
            s"wireTools=${plan.event.wireToolsBefore}->${plan.event.wireToolsAfter} " +
            s"prefixFp=${plan.event.wireToolsFingerprintAfter} " +
            s"advertised=${plan.advertisedTools.size}"
        )
    plan

  end buildToolPlan

  /**
   * 工具执行期心跳（审计 20260903 子项①，RemoteExecutor 活动心跳先例的 WS
   * 面补充）：io 运行期间每 Defaults.ToolHeartbeatSec 秒发一条 toolHeartbeat
   * WS 事件喂活前端 busy timer——前台长工具执行（toolStart→toolEnd 之间零
   * 事件）不再触发前端 630s 纯静默超时误杀仍在干活的 turn（实测 56/359
   * turn 超 630s）。心跳发送失败绝不影响工具执行（吞掉 + 告警日志）。
   */
  protected def withToolHeartbeat[A](
    label: String,
    wsSend: io.circe.Json => IO[Unit],
    isSubagent: Boolean,
    sessionId: Option[String]
  )(io: IO[A])(using ctx: ActorContext[AgentCommand]): IO[A] =
    val emit = emitStreamIO(wsSend, AgentStreamEvent.ToolHeartbeat(label), isSubagent, sessionId)
      .handleErrorWith(e => NebflowLogger.forName("nebflow.agent").warn(s"toolHeartbeat emit failed: ${e.getMessage}"))
    ToolHeartbeat.span(emit, Defaults.ToolHeartbeatSec.seconds)(io)

  protected def buildSystemPrompt(
    agentDef: AgentDef,
    ctx: PromptContext
  ): String =
    val rawPrompt = if agentDef.systemPrompt.nonEmpty then agentDef.systemPrompt else Repl.loadSystemPrompt()
    val cleanedPrompt = PromptSections.stripAllMigrated(rawPrompt)
    val conditionalBlocks = PromptSections.buildConditionalBlocks(ctx)
    // 数据根占位符渲染（home 硬编码 → 运行时动态化批 2026-09-11）：插在
    // stripAllMigrated 之后、assembleSystemPrompt 之前 —— 默认 home 下渲染值
    // 恰为 `~/.nebflow`（字节零变），隔离实例下为其实例 home 绝对路径。磁盘上的
    // system.md 保持占位符形态（渲染层变换，不改字节）。
    PromptSections.assembleSystemPrompt(PathUtil.substituteDataRoot(cleanedPrompt), conditionalBlocks)

  end buildSystemPrompt

  /** Format active persistent sub-agent sessions for system prompt injection. */
  protected def formatAgentSessions(sessions: List[AgentSessionInfo]): String =
    if sessions.isEmpty then ""
    else
      val lines = sessions.map: s =>
        s"${s.address} — ${s.agentName}: ${s.taskDescription} (${s.status})"
      "# Active Sessions\n\n" + lines.mkString("\n") +
        "\n\nUse Mail to send follow-up instructions to any session above."

  /**
   * `# Devices` 块的 30s memo。**键含「源身份」**（isofix 批 · 2026-09-17）。
   *
   * 旧形态（本次修复前）= `(Long, String)`，只按 30s 窗口判定，且**短路在读
   * `RemoteExecutor.current` 之前** ⇒ 同 JVM 内一旦有谁 `RemoteExecutor.initialize`
   * 把全局执行器**重新指向**另一个 `NeblinkService`，本 memo 里的**上一个执行器**
   * 设备清单仍会在窗口内被继续复用。这正是 `DevicesDeltaBaselineSpec` 在
   * `sbt -batch "testOnly nebflow.agent.*"` 下确定性转红的根因（跨 suite 串扰：
   * 邻居 suite 建的 service + 别的 agent 回合写进 memo ⇒ 本 spec 的 turn-1 基线
   * 拿到 `peer-one` 而非自身 roster）。判据 = `.nebflow/reports/20260917_devicesred-diag.md`
   * §3 四要素链 + `.nebflow/reports/20260917_isofix-impl.md` §C 双向红绿钉。
   *
   * 修法选择（最小面 · 断源头而非掩盖）：memo 的**失效判据**由「仅时间窗」改为
   * 「**时间窗 ∧ 源身份不变**」——`RemoteExecutor.current` 换实例（= 换 service）
   * 即失效，下一次装配实读新源。**不动断言、不动测试、不加 sleep/特判**。
   *
   * 生产语义（`GatewayMain.scala:811` 是唯一生产 `initialize` 调用点，启动一次、
   * 执行器身份此后恒不变）⇒ memo 行为与改前**逐字等价**，零生产行为回归；
   * **被收窄**的风险面 = 「同进程内重新指向执行器」（测试 / 内嵌多实例）不再拿到
   * ≤30s 陈旧块；**未收窄**的是「同一执行器内 roster 原地变更后的 ≤30s 陈旧窗」
   * （与改前一致，本次不动、也不属本批范围）。
   */
  /**
   * `# Devices` 段的一次读数：渲染文本 + 其**成员集合键**（deviceId 面，F-2）。
   *
   * 🔴 两者必须来自**同一次读**（同一个 memo 槽）：若成员键与渲染文本分两次读，
   * 中途的 roster 变化会让「键」与「文本」错位——文本轴抖动就可能凭空造出一个新键
   * （计数面 M3 的反面）。
   */
  private final case class DeviceInfoSnapshot(rendered: String, memberKey: String)

  private val EmptyDeviceInfo = DeviceInfoSnapshot("", "")

  @volatile private var deviceInfoCache: (Option[RemoteExecutor], Long, DeviceInfoSnapshot) =
    (None, 0L, EmptyDeviceInfo)

  /** Rendered `# Devices` block (unchanged). */
  private def deviceInfoBlock: String = deviceInfoSnapshot.rendered

  /**
   * fleet 强制显式设备的拒绝面（台账 #913 ③）：读名册（self 名 + 对端名，读失败
   * 按空册降级——文案诚实写「roster unavailable」）→ [[FleetConfig.explicitDeviceRefusal]]
   * 单点成文。结果恒 `isError=true`、**零工具执行**（hook Block 先例同形）。
   */
  private def fleetDeviceRefusalIO(
    toolName: String,
    sessionDefault: Option[String],
    ctx: ToolContext
  ): IO[ToolExecResult] =
    val svcOpt = ctx.sharedResources.flatMap(_.neblinkService)
    val read: IO[(String, List[String])] = svcOpt match
      case None => IO.pure(("", Nil))
      case Some(svc) =>
        (svc.identity.attempt, svc.peers.attempt).mapN { (self, ps) =>
          val localName = self.toOption.map(_.deviceName).getOrElse("")
          (localName, ps.getOrElse(Nil).map(_.deviceName).filter(_.nonEmpty))
        }
    read.map { case (localName, peerNames) =>
      NebflowLogger
        .forName("nebflow.agent.tools")
        .info(s"fleet enforcement: refused $toolName without explicit device (peers=${peerNames.size})")
      ToolExecResult(
        nebflow.core.device.FleetConfig.explicitDeviceRefusal(toolName, localName, peerNames, sessionDefault),
        isError = true
      )
    }

  end fleetDeviceRefusalIO

  private def rosterDeviceInfo: IO[Map[String, (String, String)]] =
    MountedProjectList.rosterDeviceInfo

  /**
   * 解析当前会话的目标执行环境（#4017 Slice 3 / 4a + 继承规则）：
   *   - 本机会话（绑定为本机 / 无远端设备）：取**本机实测**事实（目标就是宿主，
   *     实测值合法）；
   *   - 远端会话：`binding.environment` → 名册 platform + `DeviceProfile` 缓存画像
   *     （kernel/bash）；画像缺失的字段**保持空串**，由渲染器写「未测量」——
   *     严禁回退填宿主本机事实（方案卡 §3.1 规则 2）。
   */
  private def resolveSessionTargetEnv(
    session: SessionContext,
    devInfoMap: Map[String, (String, String)]
  ): nebflow.shared.project.TargetEnvironment =
    val selfIdOpt = nebflow.core.project.ProjectStore.currentSelfDeviceId
    def isSelfTarget(dev: String): Boolean =
      nebflow.shared.project.DeviceSelfMark.isSelfLiteral(dev) ||
        selfIdOpt.exists(_.equalsIgnoreCase(dev)) ||
        selfIdOpt.flatMap(devInfoMap.get).exists(_._1.equalsIgnoreCase(dev))

    def localTargetEnv: nebflow.shared.project.TargetEnvironment =
      val selfInfo = selfIdOpt.flatMap(devInfoMap.get)
      val devName = selfInfo.map(_._1).filter(_.nonEmpty).getOrElse("local")
      PromptSections.localMeasuredEnvironment(devName)

    def remoteTargetEnv(dev: String): nebflow.shared.project.TargetEnvironment =
      val profiles = DeviceProfile.loadSyncSafe()
      val matchedPeer = devInfoMap.find { case (id, (name, _)) =>
        id.equalsIgnoreCase(dev) || name.equalsIgnoreCase(dev)
      }
      val peerIdOpt = matchedPeer.map(_._1)
      val peerName = matchedPeer.map(_._2._1).getOrElse(dev)
      val peerPlatform = matchedPeer.map(_._2._2).filter(_.nonEmpty).getOrElse("")
      val profOpt = peerIdOpt.flatMap(profiles.get)
      val osStr = profOpt.flatMap(_.fields.get("kernel").map(_.value)).filter(_.nonEmpty).getOrElse("")
      val shellStr = profOpt
        .flatMap(_.fields.get("bash").map(_.value))
        .filter(v => v.nonEmpty && v != "unknown")
        .map(v => if v.toLowerCase.startsWith("bash") then v else s"bash $v")
        .getOrElse("")
      nebflow.shared.project.TargetEnvironment(peerName, peerPlatform, osStr, shellStr)

    session.projectBinding match
      case Some(b) =>
        if b.isLocal then if b.environment.platform.trim.isEmpty then localTargetEnv else b.environment
        else if b.environment.platform.trim.isEmpty then remoteTargetEnv(b.deviceId)
        else b.environment
      case None =>
        session.sessionDevice.map(_.trim).filter(_.nonEmpty) match
          case Some(dev) if !isSelfTarget(dev) => remoteTargetEnv(dev)
          case _ => localTargetEnv
  end resolveSessionTargetEnv

  /** F-2 计数键：当前设备**成员集合**（deviceId 面）——与 [[deviceInfoBlock]] 同源同帧。 */
  private def deviceMemberKey: String = deviceInfoSnapshot.memberKey

  private def deviceInfoSnapshot: DeviceInfoSnapshot =
    val now = System.currentTimeMillis()
    // 源身份在**读 memo 之前**取（与失效判据同源）⇒ 键与值不可能错位（无 TOCTOU）。
    val src = RemoteExecutor.current
    val (cachedSrc, lastUpdate, cached) = deviceInfoCache
    if cachedSrc == src && now - lastUpdate < 30000 && cached.rendered.nonEmpty then cached
    else
      val refreshed = src
        .flatMap(_.neblinkServiceOpt)
        .flatMap { ms =>
          try
            import cats.effect.unsafe.implicits.global
            val id = ms.identity.unsafeRunSync()
            val peersList = ms.peers.unsafeRunSync()
            // rosterflag 批（2026-12-01 A1）：新鲜度窗参数单一真源（窄口现读，与 UI badge 同源）；
            // 合批修正（scala-layers 闸判据「core 不得引 neblink」）：谓词在装配点烤窗合成——
            // FleetRoster 只收函数值（peerFresh），core 面零 neblink 引用，单源不变。
            val nbSyncIntervalSec = ms.syncIntervalSec.unsafeRunSync()
            // xdev 批（2026-09-15）：画像摘要进 # Devices（root 令①）。**只读缓存**
            // ——本函数是提示词装配的同步路径，绝不在此发起探测（探测挂在
            // RemoteExecutor 首触下发前）。load = 本地文件读 + 失败回空 Map。
            val profiles = DeviceProfile.loadSyncSafe()
            val nowMs = System.currentTimeMillis()
            // fleet roster（台账 #913 ①，2026-10-26）：deviceId/名称/platform/
            // 在线态/版本/能力面 逐台一行——数据源 = 本机 device.json 身份（含
            // #913 批增员的 platform/capabilities 视图成员）+ presence 名册 + 配对
            // 登记表（neblink/devices.json）+ 画像 store；行数超 MaxRows 截断 +
            // 指针（上下文预算纪律）。渲染单点 = FleetRoster（纯函数，spec 直测）。
            // 设备增删/上下线自动反映沿既有机制（30s memo + devicesDelta 差量）。
            // rosterflag 批（2026-12-01 A1）：在线口径 = UI badge 同一新鲜度谓词；
            // directConnected 读 presence 在册表（直连 WS 不在但新鲜度在线 ⇒ 行内
            // relay 标记——中继可达即在线，直连状态单独显示）。
            val rendered = FleetRoster.render(
              local = Some(
                FleetRoster.LocalDevice(
                  deviceId = id.deviceId,
                  deviceName = id.deviceName,
                  userDescription = id.userDescription,
                  platform = id.platform,
                  capabilities = id.capabilities,
                  version = nebflow.Version.string
                )
              ),
              peers = peersList,
              offlineKnown = FleetRoster.knownOfflineFromRegistry(FleetRoster.registrySyncSafe()) ++
                FleetRoster.knownOfflineFromProfiles(profiles),
              profiles = profiles,
              now = nowMs,
              enforce = nebflow.core.device.FleetConfig.enforceExplicitDevice,
              peerFresh = (p: nebflow.shared.PeerInfo, rowNow: Long) =>
                nebflow.neblink.core.NeblinkService.isPeerOnline(p, rowNow, nbSyncIntervalSec),
              directConnected = (deviceId: String) => ms.presenceServiceOpt.exists(_.isConnected(deviceId))
            )
            // F-2：成员集合键（deviceId 面）与渲染文本同帧产出 ⇒ 文本轴抖动（画像 /
            // ⚠stale）绝不换键（计数零增量），顺序抖动也被排序去重抹平。键域 =
            // presence 在场集合（本机 + 在线对端）——离线已知行只影响文本轴，
            // 不进计数键（与改前口径一致）。
            val memberKey = SystemReminders.deviceMemberKey(id.deviceId :: peersList.map(_.deviceId))
            Some(DeviceInfoSnapshot(rendered, memberKey))
          catch case _: Exception => None
        }
        .getOrElse(EmptyDeviceInfo)
      deviceInfoCache = (src, now, refreshed)
      refreshed

    end if

  end deviceInfoSnapshot

  protected def summarizeToolResult(call: ToolCall, result: String): String =
    nebflow.core.summarizeToolResult(call, result)

  // ── loop-guard v2 二期：小模型证据包拼装（挂载点侧的纯投影） ──────────

  /** 最近 8 条消息的浓缩轨迹（index = messages 下标；summary 截 120）。 */
  protected def condensedTrace(state: AgentState): List[nebflow.llm.decision.LoopJudgeLeg.RoundTrace] =
    val take = math.min(8, state.messages.size)
    val start = state.messages.size - take
    state.messages.drop(start).zipWithIndex.map { (m, i) =>
      val idx = start + i
      val summary = m.content match
        case Left(text) => text.replaceAll("\\s+", " ").take(120)
        case Right(blocks) =>
          blocks
            .map {
              case ContentBlock.Text(t) => t.replaceAll("\\s+", " ")
              case ContentBlock.ToolUse(_, name, input, _) =>
                s"tool $name(${input.keys.mkString(",")})"
              case ContentBlock.ToolResult(_, content, err) =>
                s"result${if err.getOrElse(false) then " (error)" else ""}: ${content.replaceAll("\\s+", " ").take(80)}"
              case ContentBlock.Image(_, _) => "[image]"
              case ContentBlock.Thinking(t, _) => t.replaceAll("\\s+", " ")
            }
            .mkString(" | ")
            .take(120)
      nebflow.llm.decision.LoopJudgeLeg.RoundTrace(
        idx = idx,
        role = m.role.toString,
        summary = summary,
        isError = false,
        atMs = 0L
      )
    }

  /** 当前 turn 的起始消息下标（回滚不得越过；保守面 = 全历史 − 本轮两轮消息）。 */
  protected def turnStartMessageCount(state: AgentState): Int =
    math.max(0, state.messages.size - 2)

  /** 拟清理区间内已成功且不可逆的外部副作用（SendMessage/Mail 成功 + 写类 Bash）。 */
  protected def irreversibleSideEffectsBetween(state: AgentState, fromIdx: Int): List[String] =
    state.messages.zipWithIndex
      .collect { case (m, i) if i >= fromIdx => m }
      .flatMap { m =>
        m.content match
          case Right(blocks) =>
            blocks
              .collect {
                case ContentBlock.ToolUse(_, name, _, _) if name == "SendMessage" || name == "Mail" => name
                case ContentBlock.ToolUse(_, "Bash", input, _) =>
                  val cmd = input("command").flatMap(_.asString).getOrElse("")
                  val writeish =
                    List("rm ", "mv ", "cp ", ">", ">>", "tee ", "git commit", "git push").exists(cmd.contains)
                  if writeish then s"Bash(${cmd.take(40)})" else ""
              }
              .filter(_.nonEmpty)
          case Left(_) => Nil
      }
      .toList

  /** 重复焦点 fp（本轮失败事件的多数派；无失败 ⇒ 空串）。 */
  protected def crossTurnFocusFp(events: List[nebflow.core.processor.LoopGuard.RoundEvent]): String =
    events
      .filter(_.isError)
      .map(e => nebflow.core.processor.LoopGuard.fingerprint(e.toolName, e.args))
      .groupBy(identity)
      .maxByOption(_._2.size)
      .map(_._1)
      .getOrElse("")

  /** 重复焦点工具名。 */
  protected def crossTurnFocusTool(
    events: List[nebflow.core.processor.LoopGuard.RoundEvent],
    fallback: String
  ): String =
    events.find(_.isError).map(_.toolName).getOrElse(fallback.take(40))

  /** 重复焦点的错误原文（多条失败拼接，截 400）。 */
  protected def crossTurnFocusError(events: List[nebflow.core.processor.LoopGuard.RoundEvent]): String =
    events.filter(_.isError).map(_.errorText).mkString(" | ").take(400)

  /** 最近任务摘要（最后一条真人 user 消息；无 ⇒ 空串）。 */
  protected def summarizeRecentTaskText(state: AgentState): String =
    state.messages
      .filter(m => m.role == MessageRole.User && m.source.forall(s => s != "external" && !s.startsWith("subagent")))
      .lastOption
      .map { m =>
        m.content match
          case Left(text) => text.replaceAll("\\s+", " ").take(300)
          case Right(blocks) =>
            blocks.collectFirst { case ContentBlock.Text(t) => t.replaceAll("\\s+", " ").take(300) }.getOrElse("")
      }
      .getOrElse("")

end AgentSessionExecution

/**
 * 项目绑定批（delegate 项目绑定 + S1 Shell cwd，2026-11-29）的工具面纯判据。
 *
 * 与 [[nebflow.core.tools.FleetRoster.isSelf]] 同口径的**设备同一性**匹配（名 / 全 id /
 * id 前 8 位，大小写不敏感）：它决定「本次下发目标是不是本绑定设备」，从而决定
 * 是否注入绑定项目根作 cwd（显式异设备调用绝不注入 —— 那台机器上没有这条路径）。
 * 纯函数、零 IO，spec 直测。
 */
private[agent] object AgentSessionExecution:

  def sameDevice(a: String, b: String): Boolean =
    val x = Option(a).map(_.trim).filter(_.nonEmpty).getOrElse("")
    val y = Option(b).map(_.trim).filter(_.nonEmpty).getOrElse("")
    if x.isEmpty || y.isEmpty then false
    else
      def eqv(s: String, t: String): Boolean = s.equalsIgnoreCase(t)
      eqv(x, y) ||
      (x.length >= 8 && eqv(x.take(8), y)) ||
      (y.length >= 8 && eqv(x, y.take(8)))

  def resolveFreshSlotPin(
    providerRegistry: nebflow.llm.ProviderRegistry,
    sessionId: Option[String],
    delegateMode: Option[String],
    slotName: String
  ): IO[Option[nebflow.core.SlotModelPin]] =
    Option(providerRegistry) match
      case None => IO.pure(None)
      case Some(reg) =>
        val slotChain = nebflow.core.ModelRoles.slotChainOf(sessionId, delegateMode)
        reg
          .resolveDisplayedModel(slotName, slotChain)
          .map { case (model, _) =>
            Some(
              nebflow.core
                .SlotModelPin(slotName, Some(model), sessionId.getOrElse(""), System.currentTimeMillis())
            )
          }

  def resolveEffectiveAgentModel(
    botRecordOpt: Option[BotRecord],
    ownerBotRecordOpt: Option[BotRecord],
    sessionId: Option[String],
    delegateMode: Option[String],
    baseModel: Option[AgentModelConfig],
    effectivePin: Option[nebflow.llm.PinnedChain],
    slotModelPin: Option[nebflow.core.SlotModelPin]
  ): Option[AgentModelConfig] =
    botRecordOpt match
      case Some(bot) if bot.modelRef.exists(_.trim.nonEmpty) =>
        BotIdentityResolver.resolveBotModel(bot, baseModel)
      case _ =>
        val composed = nebflow.llm.ModelDecision
          .composeAgentModel(
            sessionId,
            delegateMode,
            baseModel,
            effectivePin,
            slotModelPin
          )
          ._1
        if effectivePin.exists(_.ruleAssigned) then composed
        else
          ownerBotRecordOpt match
            case Some(ownerBot) if ownerBot.subagentModelRef.exists(_.trim.nonEmpty) =>
              BotIdentityResolver.resolveBotSubagentModel(ownerBot, composed)
            case _ => composed

end AgentSessionExecution
