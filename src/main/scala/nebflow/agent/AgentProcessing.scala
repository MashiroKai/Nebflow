/* 从 AgentActor 迁出(行为保持重构,2026-09-25)。 */
package nebflow.agent

import cats.effect.IO
import cats.syntax.all.*
import io.circe.syntax.*
import io.circe.{Json, JsonObject}
import nebflow.actor.*
import nebflow.actor.AgentCommand.*
import nebflow.core.*
import nebflow.core.compact.*
import nebflow.llm.*
import nebflow.shared.given
import nebflow.shared.{NebflowLogger, *}

import scala.concurrent.duration.*

/**
 * processing 域:原 object AgentActor 内 processing 行为、mail 检查助手
 * (hasUsedMail / handleMissingMail)、supervisor 重启助手(restartStateFor /
 * rollbackLastToolCall)与两枚 dispatch 管道(pipeLlmCall / pipeToolExecutions)
 * 的实现整体迁入本件(方法体逐字未动)。AgentActor 侧保留同名委托 def(签名与
 * 默认参数原样),全部调用点(含 AgentIdle / AgentFrozen / AgentFinishTurn /
 * AgentCompactionHandlers 与测试)零改动。pipeLlmCall / pipeToolExecutions 原
 * 体内的 super.pipeLlmCall / super.pipeToolExecutions 仅在继承 AgentCore 的
 * 对象内合法,迁入后改为经 AgentActor.corePipeLlmCall / corePipeToolExecutions
 * 薄桥转发(AgentProcessing 不继承 AgentCore,AgentCore 的每实例可变状态仍单
 * 实例)。hasUsedMail / rollbackLastToolCall 为私有单消费助手,随实现迁入、不
 * 留委托。emitInjectedUserEvent / buildEventReminder / persistQueues /
 * logAgentEvent / persistIfSession 等共用助手留驻 AgentActor / AgentCore /
 * AgentSession,经 import AgentActor.* 引用。
 */
private[agent] object AgentProcessing:
  import nebflow.agent.AgentActor.*

  // ============================================================
  // Processing state
  // ============================================================

  private[agent] def processing(
    agentDef: AgentDef,
    resources: SharedResources,
    depth: Int,
    parentRef: Option[ActorRef[AgentCommand]],
    state: AgentState,
    pending: List[AgentCommand] = Nil
  )(using ctx: ActorContext[AgentCommand]): Behavior[AgentCommand] =
    val base = Behaviors.receiveMessage[AgentCommand]:

      case AgentCommand.UpdateGitBranch(branch) =>
        updateGitBranchStay(state, branch)(s => IO.pure(processing(agentDef, resources, depth, parentRef, s, pending)))

      // --- LLM completed ---
      case LlmComplete(result, replyTo, turnId) =>
        // pi-logic 接线点 2（轮 A 织入）：stale 判定经 TurnNumber 类型化（数值语义不变）。
        if PiLoopWiring.isStaleTurn(turnId, state.currentTurnId) then
          logAgentEvent(
            agentDef,
            depth,
            state.sessionId,
            state.sessionName,
            "stale-llm-complete-discarded",
            s"turnId=$turnId current=${state.currentTurnId}"
          )
          IO.pure(processing(agentDef, resources, depth, parentRef, state, pending))
        else
          val updatedState = state
            .withLatestUsage(result.usage.orElse(state.latestUsage))
            .withLastModel(result.model.orElse(state.lastModel))
            .withLlmFailRetries(0)
            .withStreamDropRetries(0)
            .updateContextWindowIfNeeded(result.contextWindow)
          val isSubagent = depth > 0
          // Emit usageUpdate: use provider-reported tokens if available, otherwise
          // estimate from message history so the UI context bar always updates.
          val effectiveTokens = updatedState.latestUsage
            .map(_.inputTokens)
            .filter(_ > 0)
            .getOrElse(nebflow.core.compact.TokenEstimator.estimate(updatedState.messages))
          val usageEvent: IO[Unit] =
            emitStream(
              state.wsSend,
              AgentStreamEvent.UsageUpdate(
                effectiveTokens,
                updatedState.contextWindow,
                updatedState.effectiveCompactThresholdRatio,
                updatedState.latestUsage.flatMap(u => Option.when(u.outputTokens > 0)(u.outputTokens)),
                // #308: per-round actual model (lastModel was just refreshed from
                // this round's result at withLastModel above) — lets the frontend
                // live-refresh the popup/tile model badge every LLM round.
                model = updatedState.lastModel
              ),
              isSubagent = isSubagent,
              state.sessionId
            )
          // Structured usage telemetry (token dashboard): record provider/model/
          // agent/session + token buckets for every successful LLM call. model
          // arrives as "providerId/modelId" from aggregateChunks.
          //
          // 用量按 Bot 拆分批（2026-12-11 拍板）：行上带**归属 Bot**
          // （`botId`）+ **类别**（第二维：default / subagent / temp）。归属解析
          // 走 `BotIdentityResolver.resolveBotIdForUsageRecord`——主腿 = 本会话
          // 自身的 Bot（根会话 / ask 归 `bot-default`）、子智能体腿沿
          // `AgentRecord.ownerBotId` 父链继承；解析失败只降级为 None（面板显示
          // 「未归属」），绝不丢行、绝不阻断轮次。
          val usageRecordIO: IO[Unit] =
            (result.usage, result.model) match
              case (Some(u), Some(modelRef)) =>
                val idx = modelRef.indexOf('/')
                val (provider, model) =
                  if idx > 0 then (modelRef.take(idx), modelRef.drop(idx + 1)) else ("unknown", modelRef)
                val isTempSession = state.sessionId.exists(_.trim.startsWith("temp-"))
                val usageClass =
                  if isSubagent then Some(nebflow.core.ModelRoles.SubagentWire)
                  else if isTempSession then Some(nebflow.core.UsageAggCache.CategoryTemp)
                  else Some(nebflow.core.UsageAggCache.CategoryDefault)
                val botIdIO: IO[Option[String]] =
                  resources.agentRegistry.get
                    .flatMap { reg =>
                      BotIdentityResolver.resolveBotIdForUsageRecord(
                        state.sessionId,
                        reg,
                        resources.sessionStore
                      )
                    }
                    .handleErrorWith(_ => IO.pure(None))
                botIdIO
                  .flatMap { botId =>
                    resources.usageRecordStore
                      .record(
                        nebflow.core.LlmUsageRecord(
                          timestamp = System.currentTimeMillis(),
                          provider = provider,
                          model = model,
                          agent = agentDef.name,
                          sessionId = state.sessionId,
                          inputTokens = u.inputTokens,
                          outputTokens = u.outputTokens,
                          cacheReadTokens = u.cacheReadTokens.getOrElse(0),
                          cacheWriteTokens = u.cacheWriteTokens.getOrElse(0),
                          requestId = result.requestId,
                          usageClass = usageClass,
                          siteId = Some(nebflow.llm.kernel.KernelCallSites.MainAgent.id),
                          botId = botId
                        )
                      )
                  }
                  .handleErrorWith(e =>
                    // 2026-09-10 死日志修复：warn 已返回 IO[Unit]，再包 IO(...) 得 IO[IO[Unit]]（静默）。
                    NebflowLogger
                      .forName("nebflow.agent")
                      .warn(s"usage record failed: ${e.getMessage}")
                  )
              case _ => IO.unit
          val liveTokenStatsIO: IO[Unit] =
            if !isSubagent then IO.unit
            else
              updatedState.sessionId match
                case Some(sid) if sid.trim.nonEmpty =>
                  resources.usageRecordStore
                    .sessionUsage(sid)
                    .flatMap {
                      case Some(summary) =>
                        val frame = nebflow.core.delegate.DelegateCard.statsUpdateFrame(
                          tokenUsage = Some(nebflow.core.delegate.DelegateCard.tokenUsageJson(summary))
                        )
                        state.wsSend(frame).handleErrorWith(_ => IO.unit)
                      case None => IO.unit
                    }
                    .handleErrorWith(_ => IO.unit)
                case _ => IO.unit
          // 卡片批收卡钩子（2026-11-21 补接）：成功调用 ⇒ 若本代理在失败表内则发
          // llmFailureRecovered / 收窄后的组快照；无失败态 ⇒ None，零刷帧。
          val recoveredIO: IO[Unit] =
            updatedState.sessionId.fold(IO.unit)(sid =>
              nebflow.llm.LlmFailureCard.recordSuccess(sid, agentDef.name) match
                case Some(frame) => updatedState.wsSend(frame).handleErrorWith(_ => IO.unit)
                case None => IO.unit
            )
          usageEvent *> usageRecordIO *> liveTokenStatsIO *> recoveredIO *> handleLlmCompleteBranch(
            agentDef,
            resources,
            depth,
            parentRef,
            updatedState,
            replyTo,
            result,
            pending
          )
        end if

      case _: LlmFailed if state.sessionId.exists(resources.protectedExecutions.contains) =>
        val handle = resources.protectedExecutions(state.sessionId.get)
        ProtectedAgentExecution.suspend(handle, "failed-round-review-required") *>
          IO.pure(processing(agentDef, resources, depth, parentRef, state, pending))

      case LlmFailed(error, replyTo, turnId, msg) =>
        // pi-logic 接线点 2（轮 A 织入）：stale 判定经 TurnNumber 类型化（数值语义不变）。
        if PiLoopWiring.isStaleTurn(turnId, state.currentTurnId) then
          logAgentEvent(
            agentDef,
            depth,
            state.sessionId,
            state.sessionName,
            "stale-llm-failed-discarded",
            s"turnId=$turnId current=${state.currentTurnId}"
          )
          IO.pure(processing(agentDef, resources, depth, parentRef, state, pending))
        else
          // pi-logic 接线点 4（PiLoopTranslator 影子面）：失败轮收束审计行
          // （TurnEnded(Error)——重试/冻结去留由下方 handler 决定，轮本身已收束）。
          PiLoopWiring
            .bridge(state, state.pilogicLedger)((ev, d) =>
              logAgentEvent(agentDef, depth, state.sessionId, state.sessionName, ev, d)
            )
            .llmFailedTurnEnd(turnId)
          val cleanedState = msg match
            case Some(cnt) => state.withLoopCounters(cnt) // Block 3：L1 终止的计数器写回
            case None => state
          // P4 (flow-node supervision): provider/attempt/stall-age observability
          // on llm-fail — the fields needed to tell "upstream jitter" from
          // "provider dead" in post-mortems without re-reading router logs.
          val failExtras = error match
            case e: StreamInactivityTimeout =>
              s" class=stream-inactivity lastChunkAgeMs=${e.lastChunkAgeMs}"
            case e: FallbackExhaustedError =>
              val last = e.attempts.lastOption
              s" class=exhausted attempts=${e.attempts.size}" +
                last.map(a => s" last=${a.providerId}/${a.model}:${a.reason.getOrElse("unknown")}").getOrElse("")
            case _ => ""
          logAgentEvent(
            agentDef,
            depth,
            state.sessionId,
            state.sessionName,
            "llm-fail",
            s"err=${Option(error.getMessage).getOrElse(error.getClass.getSimpleName).take(80)}$failExtras"
          )
          // Auto-retry overload-class LLM failures (429/529) once with a ≥5s
          // backoff: the provider is saturated and may recover. Token incident
          // (2026-08-18): every retry re-dispatches the FULL message history
          // (~250k tokens, 96% cache read), so anything else — connection
          // resets, timeouts, unknown transients — fails fast: the messages
          // haven't changed, retrying mostly burns tokens without healing.
          // The per-turn budget (Fallback.MaxTurnLlmCalls) is the final
          // backstop: even legitimate retries are capped per turn.
          // Flow-node supervision P1 (2026-08-26): stream-inactivity stalls
          // (phase-2 watchdog, upstream jitter) join the retryable set — a
          // clean-checkpoint re-send within the SAME OverloadRetryMax budget,
          // no new quota. Not a stream-level resume: the full turn re-sends,
          // so the seam guard (no provider switch after partial content) is
          // never violated. Single source: AgentActor.llmFailureRetryable.
          val isStreamInactivity = AgentActor.llmFailureInactivityClass(error)
          val retryable = AgentActor.llmFailureRetryable(error)
          // ── #692 网络不可达退避等待（2026-10-21 作者令）──────────────────
          // 网络级失败（连接被拒/DNS/超时/未知瞬态的链穷尽形态，判据单点
          // Fallback.isNetworkUnreachableExhaustion）≠ 任务失败：**不进终态、不烧
          // 重试预算**，进指数退避等待循环（5s→15s→45s→…封顶 5min，走既有
          // ErrorFrozen 恢复机制：冻结零 LLM 调用，CheckFreezeGate 到期续跑，条件
          // 未消除再入等待——天然闭环），直到网络恢复（turn 成功，计数随 idle 清零）
          // 或作者取消（frozen 态的 Interrupt/Stop/AgentControl cancel 全部在位）。
          // 10-21 断网实测 [zhipu Timeout(Permanent), kimi Unknown(Transient)] 在
          // 旧语义下走 fatal 判死——本分支是那次两批阵亡的直接堵点。
          // 供应商明确拒绝（401/403/404/400）不命中判据 ⇒ 照旧走 fatal（这类等不
          // 来）；flow 节点豁免（确定性执行，失败由 flow executor Restart 链处置，
          // 同 shouldErrorFreeze 的豁免判据）。
          // 状态可见面：registry Frozen + frozenReason="waiting-network" +
          // agentFrozen WS 帧（reason=waiting-network, retryCount=等待轮数）——
          // 对齐「正确性靠监测手段表达」：等待是显式状态，不是静默卡死。
          // Hard-recovery P4 (设计 §2.5「用户意图优先」): a transport-aborted turn
          // with QUEUED user input must NOT blindly retry — the abort happened
          // precisely BECAUSE a user message could not get in (wedged turn).
          // Failing the turn routes to the turn-boundary drain, which batch-
          // injects the queued inputs (缺陷⑥ 合批) as the next turn. Empty queue
          // (VPN mid-stream flap) keeps the bounded auto-retry (增量#1 验收).
          val recoverableAbortYieldsToQueued = error.isInstanceOf[RecoverableAbort] &&
            state.execution.pendingImmediateInputs.nonEmpty
          // 5xx 归批（2026-11-05，作者令「deepseek 抖一下不能再把 agent 冻掉」）：
          // 判据扩到**上游暂时不可用**（500/502/503/504/550，全链皆然）——它和
          // 网络不可达是同一类「等得来」的处境：供应商此刻供不出服务，退避之后
          // 大概率自己好。旧语义把 550 归 ProviderError ⇒ 不命中本判据 ⇒ 落到
          // shouldErrorFreeze=false 的 fatal 分支 ⇒ delegate FROZEN
          // reason=llm-failure（作者 2026-11-05 10:19 现场）。单点判据见
          // Fallback.isWaitingRetryableExhaustion（网络不可达 + 5xx 两面的并集）。
          val isStreamDrop = Fallback.isStreamReadDrop(error)
          val networkWaitable = !isStreamDrop && !state.isFlowNode && Fallback.isWaitingRetryableExhaustion(error)
          if isStreamDrop && state.streamDropRetries < StreamDropRetryMax then
            val retryState = state.withStreamDropRetries(state.streamDropRetries + 1)
            val delayMs = effectiveStreamDropBackoffMs(retryState.streamDropRetries)
            val resetFrame = AgentStreamEvent
              .StreamReset("stream-drop-retry", retryState.streamDropRetries, StreamDropRetryMax)
              .toJson(ctx.self.path.name, isSubagent = depth > 0, state.sessionId)
            logAgentEvent(
              agentDef,
              depth,
              state.sessionId,
              state.sessionName,
              "stream-drop-retry",
              s"err=${Option(error.getMessage).getOrElse(error.getClass.getSimpleName).take(80)} " +
                s"retry=${retryState.streamDropRetries}/$StreamDropRetryMax backoff=${delayMs}ms"
            )
            state.wsSend(resetFrame).handleErrorWith(_ => IO.unit) *>
              IO.sleep(delayMs.millis) *>
              pipeLlmCall(agentDef, resources, depth, parentRef, retryState, replyTo)
          else if networkWaitable then
            val reason = FreezeReason.WaitingNetwork
            val waitRound = AgentActor.nextErrorFreezeCount(state, reason)
            val resumeInMs =
              AgentActor.waitingNetworkBackoffMs(waitRound) + java.util.concurrent.ThreadLocalRandom
                .current()
                .nextLong(0, 1_000L)
            logAgentEvent(
              agentDef,
              depth,
              state.sessionId,
              state.sessionName,
              "network-wait",
              s"err=${error.getMessage.take(80)} round=$waitRound resumeIn=${resumeInMs}ms " +
                "(waiting for network/provider recovery — exponential backoff, no terminal)"
            )
            enterErrorFrozen(agentDef, resources, depth, parentRef, state, replyTo, reason, resumeInMs, error)
          else if retryable && !recoverableAbortYieldsToQueued && state.llmFailRetries < OverloadRetryMax then
            // 方案 C（2026-08-18 误杀修复）：预算只在重试路径递增——llmCallsThisTurn
            // 与 llmFailRetries 的区别：后者成功即重置（只限连续重试），前者 turn 内
            // 单调累计（限全 turn 重试总量，正常工具循环的成功调用不计入）。
            val retryState = state
              .withLlmFailRetries(state.llmFailRetries + 1)
              .withLlmCallsThisTurn(state.llmCallsThisTurn + 1)
            // Inactivity retries back off ≥30s (upstream stall needs a recovery
            // window — the incident stall was 60s+). Overload retries keep the
            // existing [OverloadBackoffMinMs, LlmFailBackoffMaxMs] pipeline.
            val backoffMs =
              if isStreamInactivity then
                math.max(
                  LlmFailBackoffBaseMs * (1L << (retryState.llmFailRetries - 1)),
                  effectiveInactivityBackoffMinMs
                )
              else
                math.min(
                  math.max(LlmFailBackoffBaseMs * (1L << (retryState.llmFailRetries - 1)), OverloadBackoffMinMs),
                  LlmFailBackoffMaxMs
                )
            val jitter = java.util.concurrent.ThreadLocalRandom.current().nextLong(0, 500)
            val delayMs = backoffMs + jitter
            logAgentEvent(
              agentDef,
              depth,
              state.sessionId,
              state.sessionName,
              "llm-fail-retry",
              s"err=${error.getMessage.take(80)} retry=${retryState.llmFailRetries}/$OverloadRetryMax backoff=${delayMs}ms"
            )
            // The failed LLM call produced no content — re-dispatch with the
            // same messages from the last checkpoint, after a backoff delay.
            // The sleep must be INLINE: ctx.forkTurn is fire-and-forget
            // (ActorContext.forkTurn .start), so wrapping the sleep there made
            // `*>` re-dispatch IMMEDIATELY — the backoff was fake (both the
            // 08-18 overload retry and the P1 inactivity retry re-sent into a
            // still-stalled upstream). Inline sleep is consistent with how
            // pipeLlmCall itself runs (whole turns block the actor loop).
            IO.sleep(delayMs.millis) *>
              pipeLlmCall(agentDef, resources, depth, parentRef, retryState, replyTo)
          else if recoverableAbortYieldsToQueued then
            // ── Hard-recovery P4「用户意图优先」（2026-09-15 ub 缺陷批改形态）──
            // transport abort 的目的就是让排队的用户消息进来：失败回合不带内容
            // （seam guard 弃置部分流），取队首**一件**排队输入开一个**独立** turn
            // （roundComplete 一次 / 蓝气泡一件 / 单次 LLM 往返）；其余留队，由后续
            // turn 边界逐条消费。原「整批合并为一个新 turn」（缺陷⑥）已按 root 裁定
            // 删除——那正是「一报错，队列里的消息一次全发」的 burst 面之一。
            // 不得落入下方 freeze-or-fail——RecoverableAbort 分类为 Fatal
            // （stream 层禁 provider 拼接），fatal 会连队列一起丢且 UI 报错，
            // 「恢复」退化成「失败」（round-5 隔离冒烟实证：kick 后零恢复请求、
            // agent 直接 idle、队列滞留）。
            // 注入时机判定单点（midturn-injection-timing 批）：中断恢复面走**同一个**
            // [[InjectionTiming.decide]]（stage=AbortRecovery）——immediate 腿照旧在
            // 恢复轮注入，真人 typeless 帧在恢复面同样不丢（留队，由后续边界/回合末
            // head-forward 送达）。
            val abortPlan = InjectionTiming.planBoundary(
              state.execution.pendingImmediateInputs,
              state.execution.pendingUserInputs,
              stage = InjectionTiming.Stage.AbortRecovery,
              compactionPending = false,
              expand = expandRootNotify
            )
            val (immInputs, remainingImmAfterAbort) = (abortPlan.immediate, abortPlan.remainingImmediate)
            val immMessages = immInputs.map(imm => immInputToMessage(imm))
            logAgentEvent(
              agentDef,
              depth,
              state.sessionId,
              state.sessionName,
              "immediate-input-injected-after-recoverable-abort",
              s"batch=${immInputs.size} texts=${immInputs.map(_.text.take(40)).mkString(" | ").take(200)} remaining=${remainingImmAfterAbort.size}"
            )
            val updatedState = state
              .copy(execution =
                ExecutionContext
                  .idle(state.execution.messages ++ immMessages, state.execution.turnIdx, state.execution.currentTurnId)
                  .copy(
                    pendingImmediateInputs = remainingImmAfterAbort,
                    pendingMailQueueCount = state.execution.pendingMailQueueCount,
                    pendingUserInputs = state.execution.pendingUserInputs,
                    pendingEvents = state.execution.pendingEvents,
                    outstandingSubagentResults = state.execution.outstandingSubagentResults,
                    owedCompletion = state.execution.owedCompletion
                  )
              )
              .withNextLoopTurn
            for
              _ <- InputLanding.checkpointProducerInputs(
                resources,
                state.sessionId,
                updatedState.messages,
                immInputs.flatMap(_.clientMessageId).toSet
              )
              // F2: disk snapshot in sync after the drain (queue emptied).
              _ <- persistQueues(state.sessionId, updatedState.execution)
              _ <- state.sessionId.fold(IO.unit)(sid => emitSessionBusy(state.wsSend, sid, busy = true))
              // One blue injected bubble per sourced input — same (new) turn group.
              // ② (2026-09-11): 真人输入不产注入气泡（fromUser 优先于 source）。
              _ <- immInputs.flatMap { imm =>
                injectionSourceFor(imm.fromUser, imm.source).map(src =>
                  emitInjectedUserEvent(
                    resources,
                    state.wsSend,
                    state.sessionId,
                    imm.text,
                    src,
                    imm.eventType,
                    imm.sender,
                    imm.senderTeam,
                    project = imm.project,
                    sessionProject = state.projectName
                  )
                )
              }.sequence_
              _ <- state.sessionId.fold(IO.unit)(sid =>
                resources.sessionStore.durableSwapMessages(sid, updatedState.execution.messages) *>
                  resources.sessionStore.flushIndex
              )
              _ <- state.sessionId.fold(IO.unit)(sid =>
                ctx.forkTurn(
                  state
                    .wsSend(Json.obj("type" -> "roundComplete".asJson, "sessionId" -> sid.asJson))
                    .handleErrorWith(e =>
                      NebflowLogger.forName("nebflow.agent").warn(s"roundComplete delivery failed: ${e.getMessage}")
                    )
                )
              )
              b <- pipeLlmCall(agentDef, resources, depth, parentRef, updatedState, replyTo)
            yield b
            end for
          else
            // ── v2 冻结式错误恢复（§3.3/§6.1 步骤 3）────────────────────────
            // transient 类错误不再 fail-fast（原「turn 死亡」语义）→ 进入
            // ErrorFrozen：退避到期自动续跑（重新过 gate，条件未消除再入冻结，
            // 天然闭环）；同 reason 连续 ≥3 次 → 升级父干预（不直接 fatal）。
            // 保留 Permanent/Fatal（Timeout/EmptyStream/Auth/Format/ModelNotFound/
            // TurnBudgetExceeded/StuckAbort/context overflow）→ 下方 fatal 路径。
            val effectiveError: Throwable =
              if isStreamDrop then
                val msg =
                  s"重试 ${StreamDropRetryMax} 次仍断流: ${Option(error.getMessage).getOrElse(error.getClass.getSimpleName)}"
                logAgentEvent(
                  agentDef,
                  depth,
                  state.sessionId,
                  state.sessionName,
                  "stream-drop-exhausted",
                  msg.take(120)
                )
                new StreamDropExhaustedException(msg, error)
              else error
            val errCls = Fallback.classifyError(effectiveError)
            // Flow-node supervision P2: flow nodes are exempt from ErrorFrozen —
            // a DAG is deterministic execution, there is no "wait for the
            // condition to clear" semantics. A retryable-exhausted stall fails
            // the turn (AgentError.retryable=true) so the flow executor's
            // Restart path checkpoint-resumes the node. Root/team agents keep
            // the v2 freeze-then-resume semantics for the same error class.
            val shouldErrorFreeze = !state.isFlowNode && (effectiveError match
              // retryable 预算耗尽（attempts 全 overload/inactivity）：饱和或上游
              // 抖动可能恢复 → 冻结等待（与 llmFailureRetryable 同判定，单点来源）
              case _: FallbackExhaustedError => AgentActor.llmFailureRetryable(effectiveError)
              // 工具管道错误：工具链路问题，不是 provider 条件性错误 → 不冻结（原语义）
              case _: ToolPipelineError => false
              // Block 3 循环检测器 L1：turn 级终止，非条件性错误 → 不冻结
              // （L2 冻结走 LoopFreezeDetected 独立路径，不经 LlmFailed）
              case _: LoopDetectedError => false
              // llm-silent-recovery（作者设计令 2026-12-02 00:43）：LLM 失败——服务商
              // 不可用／报错／限流／流停摆／网络波动——一律静默退避重试（不通知主会话、
              // 不终态化），退避封顶 5 分钟、到顶按 5 分钟一次一直试，直到恢复或用户在
              // LLM 卡片上切 provider／手动恢复。判据面 = 分类**非 Fatal**：Permanent
              // （600s 整流停摆/Format/401/403/404/400/额度）自本批起同样入冻结等待；
              // Fatal（上下文溢出/StuckAbort/RecoverableAbort 等会话本地终态条件——等不来
              // 也不该等）照旧走 fatal，flow 节点豁免（Restart 链处置）不变。
              case _ => errCls.permanence != ErrorPermanence.Fatal)
            if shouldErrorFreeze then
              val errReason = effectiveError match
                case _: AllProvidersDownTimeout => FreezeReason.ProviderDown
                case _ =>
                  errCls.reason match
                    case FailoverReason.ConnectionReset => FreezeReason.Network
                    case _ => FreezeReason.LlmTransient
              val jitter = java.util.concurrent.ThreadLocalRandom.current().nextLong(0, 500)
              val resumeInMs = errReason match
                case FreezeReason.Network =>
                  NetworkErrorFreezeBackoffMs + java.util.concurrent.ThreadLocalRandom.current().nextLong(0, 20_000L)
                case FreezeReason.ProviderDown => ProviderDownFreezeBackoffMs + jitter
                case _ =>
                  // llm-silent-recovery（作者设计令 2026-12-02 00:43）：冻结等待退避按同
                  // reason 连续轮数走 waitingNetwork 阶梯（5s/15s/45s/135s，封顶 5min，
                  // 到顶恒 5min）——与 WaitingNetwork 同一节律：等待有律、绝不终态化；
                  // 旧的「overload 退避管线平铺 ≤10s」只服务同 turn 的 llm-fail-retry
                  // 快腿（预算 1），冻结等待面统一收敛到本阶梯（跨轮累计，轮数经
                  // nextErrorFreezeCount 与 enterFrozen 同判据）。
                  val round = AgentActor.nextErrorFreezeCount(state, errReason)
                  AgentActor.waitingNetworkBackoffMs(round) + jitter
              // 卡片批（2026-11-21）：LLM 类冻结 ⇒ 发 llmFailure 卡（非阻塞：发帧即返回，
              // 退避到期自动续跑，续跑成功由 recordSuccess 发 recovered 收卡）。
              // provider-notice-card-unify 批（2026-11-23）：失败分类与窗口描述经
              // LlmFailureCard 单点投影——时段窗全受限出 `llm-schedule-window` 卡态。
              (if nebflow.llm.LlmFailureSignal.isLlmClass(effectiveError) then
                 state.sessionId.fold(IO.unit)(sid =>
                   state
                     .wsSend(
                       nebflow.llm.LlmFailureCard.recordFailure(
                         sid,
                         agentDef.name,
                         // 卡片摘要/分类走 LlmFailureCard 单点投影（作者令 2026-11-29 18:45：
                         // 失败阶段 + 可证原因；跳过候选不写成调用失败；未知写未知）。
                         nebflow.llm.LlmFailureCard.summaryOf(effectiveError),
                         LlmFailureCard
                           .failureClassOf(effectiveError, nebflow.llm.LlmFailureCard.reasonCardClass(errCls.reason)),
                         LlmFailureCard.layerOf(depth, replyTo.isEmpty && parentRef.isDefined),
                         LlmFailureCard.modelRefOf(effectiveError, agentDef.model.flatMap(_.preferred)),
                         LlmFailureCard.windowDescOf(effectiveError).getOrElse(""),
                         LlmFailureCard.noAttemptOf(effectiveError)
                       )
                     )
                     .handleErrorWith(_ => IO.unit)
                 )
               else IO.unit) *>
                enterErrorFrozen(
                  agentDef,
                  resources,
                  depth,
                  parentRef,
                  state,
                  replyTo,
                  errReason,
                  resumeInMs,
                  effectiveError
                )
            else
              // 2026-11-02「循环检测误杀整批任务」批 ③：L1 终止路径的**交付面
              // 文本** = 终止原因 + 被终止那一轮已产出的助手输出（salvagedText）。
              // 该轮文本从未进 transcript（本路径不投 ToolsComplete），若不在这
              // 里带出，就会随一条卡死的命令一起蒸发：节点 results/<nodeId>.md
              // 只写错误串，父会话/用户只看到 "loop-detected"。fullMessage 把
              // 「已完成的部分」并列进 AgentError.message（⇒ AgentEvent.Failed ⇒
              // NodeStarter FailOutcome ⇒ failNode 的 result 文件）与 WS error 帧。
              val errorText = effectiveError match
                case e: LoopDetectedError => e.fullMessage
                case _ => effectiveError.getMessage
              val agentError =
                AgentError(
                  ctx.self.path.name,
                  agentDef.name,
                  depth,
                  AgentErrorType.LlmFailed,
                  errorText,
                  retryable = Some(AgentActor.llmFailureRetryable(effectiveError)),
                  // 判据单点：LlmFailureSignal（卡片批）。团队路径与 subtask 路径共读此位。
                  llmClass = nebflow.llm.LlmFailureSignal.isLlmClass(effectiveError)
                )
              val errMsg = effectiveError match
                case e: FallbackExhaustedError =>
                  // visionfix (甲): the user-facing "images could not be sent"
                  // text is gated on whether THIS turn carried images, so the
                  // predicate must be fed the very message list the failed call
                  // sent. `FallbackExhaustedError.hadImage` already carries it
                  // (set at the LlmInterface send point, llm/interface.scala);
                  // fall back to the state's messages for error instances built
                  // elsewhere (e.g. rethrown wrappers) so the flag is never
                  // silently lost. `hadImageIn` is the single predicate.
                  //
                  // flysin 收口批（2026-11-04）：字段装配收口到
                  // `NebflowError.llmFailure`（与 ChatRoutes 同一装配点）——
                  // 「谁拒收图片」的判据不许在各调用点各拼一份，否则总有一处
                  // 忘了传，作者在那里就重新看到笼统的 provider 失败。
                  val turnHadImage =
                    e.hadImage || nebflow.llm.LlmInterface.hadImageIn(cleanedState.messages)
                  NebflowError.toUserMessage(NebflowError.llmFailure(e, hadImage = turnHadImage))
                case e: ToolPipelineError =>
                  e.message
                case e: LoopDetectedError =>
                  // 用户可见面同 AgentError.message：终止原因 + 抢救的最后一轮输出
                  e.fullMessage
                case _ =>
                  NebflowError.toUserMessage(
                    NebflowError.Internal(Option(effectiveError.getMessage).getOrElse("internalError"))
                  )
              for

                _ <- cleanedState.sessionId.fold(IO.unit) { sid =>
                  val doneEvent = AgentStreamEvent.Done(None)
                  val doneJson = doneEvent.toJson(ctx.self.path.name, false, cleanedState.sessionId)
                  ctx.forkTurn(
                    (cleanedState
                      .wsSend(
                        Json.obj(
                          "type" -> "error".asJson,
                          "sessionId" -> cleanedState.sessionId.asJson,
                          "message" -> errMsg.asJson
                        )
                      )
                      .handleErrorWith(_ => IO.unit)) *>
                      cleanedState.wsSend(doneJson).handleErrorWith(_ => IO.unit) *>
                      emitSessionBusy(cleanedState.wsSend, sid, busy = false)
                  )
                }
                _ <- cleanedState.sessionId.fold(IO.unit) { sid =>
                  // Persist the conversation before failing so the parent can
                  // resume from saved history (re-dispatch / fork on this session).
                  resources.sessionStore.durableSwapMessages(sid, cleanedState.messages) *>
                    resources.sessionStore.flushIndex
                }
                // 卡片批（2026-11-21）：致命 LLM 类失败 ⇒ llmFailure 卡（非阻塞）。判据 = agentError.llmClass
                // （单点 LlmFailureSignal），与上级注入的 llmClass 同源。
                // provider-notice-card-unify 批：分类/窗口描述同上方冻结腿（单点投影）。
                _ <- cleanedState.sessionId.fold(IO.unit)(sid =>
                  if agentError.llmClass then
                    cleanedState
                      .wsSend(
                        nebflow.llm.LlmFailureCard.recordFailure(
                          sid,
                          agentDef.name,
                          // 卡片摘要/分类走 LlmFailureCard 单点投影（作者令 2026-11-29 18:45，
                          // 与上方冻结腿同口径：失败阶段 + 可证原因；语义零变化）。
                          nebflow.llm.LlmFailureCard.summaryOf(error),
                          LlmFailureCard
                            .failureClassOf(error, nebflow.llm.LlmFailureCard.reasonCardClass(errCls.reason)),
                          LlmFailureCard.layerOf(depth, replyTo.isEmpty && parentRef.isDefined),
                          LlmFailureCard.modelRefOf(error, agentDef.model.flatMap(_.preferred)),
                          LlmFailureCard.windowDescOf(error).getOrElse(""),
                          LlmFailureCard.noAttemptOf(error)
                        )
                      )
                      .handleErrorWith(_ => IO.unit)
                  else IO.unit
                )
                // #25: a fatal failure must discharge the completion debt with
                // Failed — a parked requester (supervisor/bridge waiting for the
                // post-batch answer) would otherwise hang forever, and the clone
                // would sit registered as running. Targets = this turn's replyTo
                // plus any parked debt (deduped).
                failTargets = (replyTo.toList ++ state.execution.owedCompletion).distinct
                // 卡片批（2026-11-21）：上行 Failed 的 message 是上级 LLM / 节点结果的输入，LLM 类只给
                // 中性句（原文已由上方 recordFailure 卡片直呈用户）；非 LLM 类逐字原路径。
                upstreamError = agentError.copy(message =
                  nebflow.llm.LlmFailureSignal.upstreamMessage(agentError.llmClass)(agentError.message)
                )
                _ <- failTargets.traverse_(_ ! AgentEvent.Failed(cleanedState.sessionId.getOrElse(""), upstreamError))
                // Mail team members have no replyTo (their turns are driven by
                // UserInput(replyTo=None)), so the notification above is a no-op
                // for them and a fatal LLM failure evaporated silently — the
                // Manager kept waiting for a [RESULT] that would never come
                // (2026-08-15: 53-minute mutual-wait deadlock). Route the same
                // "failed" external event to the parent (team lead) instead,
                // mirroring BackoffSupervisor's notifyParentAndStop metadata
                // contract (failedSessionId / retryable / failureType) so the
                // parent's re-delegate system-reminder kicks in.
                // #25: only when NO requester at all (no replyTo AND no parked
                // debt) — a debt discharge above already reaches the parent via
                // the supervisor's source="delegate/subtask" failed event (which
                // also releases the parent's barrier; source="team" would not).
                _ <- (failTargets, parentRef) match
                  case (Nil, Some(parent)) =>
                    val sid = cleanedState.sessionId.getOrElse("")
                    val sessionInfo = if sid.nonEmpty then s" [session=$sid]" else ""
                    // ActorRef.! returns IO[Unit] — return it directly.
                    parent ! AgentCommand.ExternalEvent(
                      source = "team",
                      eventType = "failed",
                      // LLM 类（卡片批 2026-11-21）：provider 原文零注入，只给中性句；
                      // 非 LLM 类（代码异常等）逐字保留原文。
                      payload =
                        if agentError.llmClass then
                          s""""${agentDef.name}" (team member) hit a fatal LLM failure: """ +
                            s"${nebflow.llm.LlmFailureSignal.ParentNeutralNotice}$sessionInfo"
                        else
                          s""""${agentDef.name}" (team member) hit a fatal LLM failure: """ +
                            s"${Option(error.getMessage).getOrElse("unknown").take(200)}$sessionInfo"
                      ,
                      metadata = JsonObject(
                        "failedSessionId" -> sid.asJson,
                        "retryable" -> true.asJson,
                        "failureType" -> agentError.errorType.toString.asJson,
                        "agentName" -> agentDef.name.asJson
                      ),
                      correlationId = Some(sid).filter(_.nonEmpty)
                    )
                  case _ => IO.unit
                // A pending CompactionJob whose LLM call died fatally must not
                // survive into idle (zombie): the next normal reply would be
                // misrouted as the compact summary and replace all messages.
                // Complete the deferred waiter and record the failure — mirrors
                // finishTurn's zombie guard and the CompactionComplete(Left) path.
                _ <- state.pendingCompaction
                  .flatMap(_.replyDeferred)
                  .traverse_(d =>
                    d.complete(Left("Compaction abandoned: LLM failed during compaction"))
                      .void
                      .handleErrorWith(_ => IO.unit)
                  )
                // F1 (2026-08-29, loop-detected report §4.1/§6): the fatal path
                // never wrote the registry back — the last entry stayed
                // status=Processing (written by the crashed round's loop-counter
                // touch), so TaskStuckWatcher flagged a zombie every 30s until a
                // human restarted the actor. Every other terminal path
                // (turn-done AgentFinishTurn.finishTurnCont / Interrupt
                // processing·frozen 的 Interrupt 分支 / Stop frozen 的 Stop 分支 /
                // ResetSession AgentActor.resetSessionHandler / ErrorFrozen
                // AgentFrozen.enterFrozen) writes the registry; this was the
                // last one missing. Idle = "no active turn" (the behavior state
                // keeps the Error detail; the watcher only flags Processing).
                // （2026-09-25 行号引用修正：原单文件行号已随行为域拆分漂移,
                //   改指文件+成员名。）
                _ <- touchRegistryActivity(resources, cleanedState.sessionId, AgentStatus.Idle)
              yield
                val compactionWasPending = state.pendingCompaction.isDefined
                val fatalState = cleanedState
                  .withStatus(AgentStatus.Error(error.getMessage))
                  .withPendingCompaction(None)
                  // #25: the debt was discharged with Failed above — never
                  // carry it into the idle state.
                  .withOwedCompletion(Nil)
                val finalState =
                  if compactionWasPending then
                    logAgentEvent(
                      agentDef,
                      depth,
                      state.sessionId,
                      state.sessionName,
                      "compaction-abandoned",
                      s"reason=llm-fatal job=${state.pendingCompaction.map(_.subagentId).getOrElse("")}"
                    )
                    fatalState
                      .withCompactionFailures(state.compactionFailures + 1)
                      .withLastCompactionFailureAt(System.currentTimeMillis())
                  else fatalState
                idle(agentDef, resources, depth, parentRef, finalState)
              end for
            end if
          end if
        end if

      // --- Tools completed ---
      case _: ToolsComplete
          if state.execution.stopDeferred && state.sessionId.exists(resources.protectedExecutions.contains) =>
        val handle = resources.protectedExecutions(state.sessionId.get)
        ProtectedAgentExecution.suspend(handle, "deferred-stop-review-required") *>
          IO.pure(processing(agentDef, resources, depth, parentRef, state, pending))

      case tc: ToolsComplete if state.execution.stopDeferred =>
        // eng-deferred-cancel batch (2026-10-02) — K-1 observer + K-2 artifact
        // preservation, both landing here because a transcript is only
        // reconstructible from a COMPLETE they/result pair (the native
        // Anthropic/OpenAI client format rejects an assistant ``tool_use``
        // without its matching ``tool_result``).
        //
        //  ① K-2 (preserve produced artifacts): the batch's assistant/result
        //     messages are appended under the batch's original base and the
        //     result is persisted FIRST. This is the whole point of deferring:
        //     under the historical immediate path the batch's fiber is
        //     cancelled and these results never reach the transcript at all.
        //  ② K-1 (no new tool call after cancellation takes effect): the
        //     batch did not come back through ``pipeToolExecutions``, so
        //     ``toolsCompleted`` was never sent — the stop intent is applied
        //     here and no further LLM turn is dispatched (ToolsComplete's
        //     ``case None`` branch, which would call ``pipeLlmCall``, is not
        //     reached).
        //  ③ K-1 (readable cancellation face): the stop is observable on two
        //     existing surfaces — the ``stop-deferred`` lifecycle log line
        //     written when the intent was recorded, and (at the chain level)
        //     ``ChainLedger.cancellingChains``. The actor emits neither events
        //     nor WS frames from here, so the surfaces stay unchanged.
        //
        // Deliberately none of the batch-continuation work of the normal
        // branch: no event/queue drains, no deferral/barrier bookkeeping, no
        // completion debt — the turn is over and nothing will consume them.
        // ``lastDispatch`` is deliberately left UNTOUCHED (it still names the
        // in-flight tool batch). Rewriting it as an LLM dispatch would require
        // a synthesized ``ConsumeResult`` — a second, fabricated artifact face
        // — and nothing reads the checkpoint here: the actor stops and
        // ``retryFromCheckpoint`` is unreachable from a stopped behavior.
        val stoppedState0 = state
          .copy(execution =
            state.execution
              .copy(
                messages = batchMessages(tc, state.messages),
                stopDeferred = false
              )
          )
        // ── pi-logic 接线点 1/④（轮 A 织入）：deferred stop = run 收口（行为停止面）。──
        val stoppedState =
          if stoppedState0.pilogicLedger.runId.nonEmpty then
            val ledgerAfter =
              PiLoopWiring
                .bridge(stoppedState0, stoppedState0.pilogicLedger)((ev, d) =>
                  logAgentEvent(agentDef, depth, state.sessionId, state.sessionName, ev, d)
                )
                .runEnd("stopped-deferred", stoppedState0.pilogicLedger)
            stoppedState0.copy(pilogicLedger = ledgerAfter)
          else stoppedState0
        for
          _ <- IO(
            logAgentEvent(
              agentDef,
              depth,
              state.sessionId,
              state.sessionName,
              "stop-deferred-honoured",
              s"tool batch finished (${tc.results.size} result(s)) — artifacts persisted, actor stopping"
            )
          )
          _ <- persistIfSession(resources, stoppedState)
            .handleErrorWith(e =>
              NebflowLogger.forName("nebflow.agent").warn(s"Persist session failed: ${e.getMessage}")
            )
          _ <- persistQueues(state.sessionId, stoppedState.execution)
          // ask-death-exit 批（2026-10-28）：deferred stop 在批边界兑现 = 同一死亡
          // 出口 —— 待答槽随死收口（与即时 Stop 同 reason）。幂等。
          _ <- closePendingInteractionsForInterruptedTurn(
            resources,
            stoppedState.sessionId.getOrElse(""),
            reason = "source-stopped"
          )
          _ <- killSessionShellProcesses(stoppedState)
          _ <- fireLifecycleStopHooks(resources, stoppedState)
        yield Behaviors.stopped
        end for

      // Normal batch continuation. The deferred variant above never falls
      // through here — it stops the actor.

      case tc: ToolsComplete if state.sessionId.exists(resources.protectedExecutions.contains) =>
        val handle = resources.protectedExecutions(state.sessionId.get)
        val nextState = state
          .withMessages(batchMessages(tc, state.messages))
          .copy(loopCounters = tc.loopCounters.getOrElse(state.loopCounters))
        if tc.compactedMessages.nonEmpty || tc.freezeAfter.nonEmpty || tc.loopReminder.nonEmpty then
          ProtectedAgentExecution.suspend(handle, "unsupported-tool-boundary") *>
            IO.pure(processing(agentDef, resources, depth, parentRef, state, pending))
        else
          val immediate = nextState.execution.pendingImmediateInputs
          val queued = nextState.execution.pendingUserInputs
          val users = queued.collect { case input: UserInput => input }
          // A merged LLM request cannot attribute a tool call to an individual input.
          val turnZone = nebflow.core.eventtask.DeviceZone.mergedDeviceZone(
            immediate.map(_.deviceZone) ++ users.map(_.deviceZone)
          )
          val cleanState = nextState.copy(execution =
            nextState.execution.copy(
              pendingImmediateInputs = Nil,
              pendingUserInputs = Nil,
              deviceZone = turnZone,
              deviceZoneFallbackAllowed = false
            )
          )
          val selectedImmediate = immediate.map { input =>
            val content =
              input.blocks.filter(_.nonEmpty).fold[Either[String, List[ContentBlock]]](Left(input.text))(Right(_))
            Message(MessageRole.User, content, source = input.source, messageId = input.clientMessageId)
          }
          val selectedUsers = users.map { input =>
            val content =
              input.blocks.filter(_.nonEmpty).fold[Either[String, List[ContentBlock]]](Left(input.text))(Right(_))
            Message(MessageRole.User, content, source = input.source, messageId = input.clientMessageId)
          }
          if users.size != queued.size || users.size > 1 || (immediate.nonEmpty && queued.nonEmpty) then
            ProtectedAgentExecution.suspend(handle, "unsupported-input-order") *>
              IO.pure(processing(agentDef, resources, depth, parentRef, state, pending))
          else
            ProtectedAgentExecution.commitTranscriptRound(handle, cleanState) *>
              pipeLlmCall(
                agentDef,
                resources,
                depth,
                parentRef,
                cleanState.withMessages(cleanState.messages ++ selectedImmediate ++ selectedUsers),
                tc.replyTo
              )
        end if

      case tc: ToolsComplete =>
        // ── pi-logic 接线点 6（轮 A 织入）：tool.BatchSettled 位点 + 工具轮收束审计行
        //     （批结果落地即轮收束，下一 dispatch = 下一轮——影子事件序随主链真实序）。──
        PiLoopWiring
          .bridge(state, state.pilogicLedger)((ev, d) =>
            logAgentEvent(agentDef, depth, state.sessionId, state.sessionName, ev, d)
          )
          .toolsComplete(tc.results.size, tc.results.count(_._2.isError))
        val toolCalls = tc.results.map((call, _) => call)
        val assistantBlocks = scala.collection.mutable.ListBuffer.empty[ContentBlock]
        tc.thinking.foreach(t => assistantBlocks += ContentBlock.Thinking(t, tc.thinkingSignature))
        if !tc.originalText.isBlank then assistantBlocks += ContentBlock.Text(tc.originalText)
        toolCalls.foreach(c => assistantBlocks += ContentBlock.ToolUse(c.id, c.name, c.input, tc.delegatedTo.get(c.id)))
        val assistantMsg = Message(MessageRole.Assistant, Right(assistantBlocks.toList))
        val resultBlocks = tc.results.map { (call, r) =>
          ContentBlock.ToolResult(call.id, r.content, Some(r.isError))
        }
        val trustedIds = tc.results.collect { case (call, r) if r.subagentBoundaryReturn => call.id }
        val resultMsg = Message(
          MessageRole.User,
          Right(resultBlocks),
          source = Option.when(trustedIds.nonEmpty)("subagent-tool-returns:" + trustedIds.mkString(","))
        )
        // Collect image blocks from tool results and inject as a separate user message.
        // For Anthropic: mergeConsecutive merges this with resultMsg → single user message
        //   with tool_result + image blocks (valid Anthropic format).
        // For OpenAI: resultMsg → {role: "tool"} messages, imageMsg → {role: "user"} message
        //   with image_url content (correct OpenAI format for tool results + images).
        val imageBlocks = tc.results.flatMap { (call, r) =>
          r.imageBlocks.getOrElse(List.empty[ContentBlock.Image])
        }
        val imageMsgs =
          if imageBlocks.nonEmpty then List(Message(MessageRole.User, Right(imageBlocks)))
          else Nil
        val baseMessages = tc.compactedMessages.getOrElse(state.messages)
        // Drain queued external events alongside tool results (serial processing,
        // same as pendingImmediateInputs). While a parallel sub-agent batch is
        // still outstanding, subtask/delegate results are HELD (barrier, worker
        // blocking semantics) — they are injected ALL together when the batch
        // completes; other event types keep the existing one-at-a-time drain.
        // Guarded against a pending compaction job: the save/compact turn's
        // history is replaced by the summary, so an event drained here would be
        // consumed from the queue yet discarded with the pre-compaction
        // messages. CompactionComplete re-drains afterwards.
        // ═══ W2 邮箱批门禁面（P2 邮箱化批，设计 §3.4 唤醒点②）═══════════════
        // 邮箱条目与本边界 pendingEvents drain 同拍合流：批未关成员条目留箱
        // （barrierPlan 在飞估算 = outstanding − 箱内件数），成员齐 ⇒ 全取随续轮
        // 注入（一回合，呈现 = buildEventReminder 合批形）。条目已在盘上（取走
        // = rename 进 taken），单拷贝纪律不受 pendingEvents 影响。
        val (mailboxTaken, mailboxHeld) =
          if state.pendingCompaction.isDefined then
            // compaction 守卫（与 drainBarrier 同款）：注入进将被 summary 替换的
            // 历史 = 消费即丢失——条目留箱，CompactionComplete/下个边界重扫。
            (Nil, MailboxDrain.mailboxHeldCount(state.sessionId.getOrElse("")))
          else
            MailboxDrain.drainBarrierFaceSync(
              state.sessionId.getOrElse(""),
              state.execution.outstandingSubagentResults
            )
        val (drainedEvents, remainingEvents) =
          TurnBoundaryDrains.drainBarrier(
            state.execution.pendingEvents,
            state.pendingCompaction.isDefined,
            state.execution.outstandingSubagentResults
          )
        val boundaryEvents = drainedEvents ++ mailboxTaken
        // P1⑤（送达链路修复批 2026-11-23）：delegate 终态事件逐件独立成 user 消息——
        // 不再并入工具结果批的编号 system-reminder（作者极易漏看，实证 11-22 按钮批
        // R1）；其余事件保持既有合批形（buildEventReminder）。
        val (terminalReportMessages, batchedBoundaryEvents) =
          boundaryEvents.partition(MailboxDrain.isDelegateTerminal)
        val eventMessages =
          (if batchedBoundaryEvents.nonEmpty then
             logAgentEvent(
               agentDef,
               depth,
               state.sessionId,
               state.sessionName,
               "pending-events-injected-at-tools-complete",
               s"events=${batchedBoundaryEvents.size} remaining=${remainingEvents.size} mailbox=${mailboxTaken.size} " +
                 s"mailboxHeld=${mailboxHeld} terminalOwn=${terminalReportMessages.size}"
             )
             List(buildEventReminder(batchedBoundaryEvents))
           else
             logAgentEvent(
               agentDef,
               depth,
               state.sessionId,
               state.sessionName,
               "pending-events-injected-at-tools-complete",
               s"events=0 remaining=${remainingEvents.size} mailbox=${mailboxTaken.size} mailboxHeld=${mailboxHeld} " +
                 s"terminalOwn=${terminalReportMessages.size}"
             )
             Nil
          )
          ++ terminalReportMessages.map(e => MailboxDrain.injectionMessages(List(e)).head)
        // ── 注入时机判定**单点**（midturn-injection-timing 批 2026-11-05）─────────
        // 三条注入腿（用户输入 / Mail delegate / dispatcher→node）在本工具边界
        // 「即注入」还是「留队等下一个边界」，**唯一**由
        // [[InjectionTiming.planBoundary]] → [[InjectionTiming.decide]] 决定。
        // 本处不再各写一份谓词：旧的三份（immediate 队首一件 / mail 豁免整包 /
        // 真人 typeless 帧落回合末）已收敛进那个纯函数点，此处只消费它的计划。
        // 预算与守卫（compaction 挂起零消费、每边界一件 immediate、windowItems
        // 展开、mail 整包）逐字保留在单点内 ⇒ 既有语义零漂移。
        val boundaryPlan = InjectionTiming.planBoundary(
          state.execution.pendingImmediateInputs,
          state.execution.pendingUserInputs,
          stage = InjectionTiming.Stage.ToolBoundary,
          compactionPending = state.pendingCompaction.isDefined,
          expand = expandRootNotify
        )
        // 排队消息逐条注入（2026-09-15 ub 缺陷批）：本边界只消费队首**一件**
        // immediate input（原缺陷⑥ 合批 = 整队塞进同一次续轮，已按 root 裁定删除）。
        // While compaction is in progress, keep inputs queued — injecting mid-compaction
        // risks the input being lost in the summary. CompactionComplete drains them.
        val (immInputs, remainingImmInputs) = (boundaryPlan.immediate, boundaryPlan.remainingImmediate)
        val immediateMessages = immInputs match
          case Nil => Nil
          case inputs =>
            logAgentEvent(
              agentDef,
              depth,
              state.sessionId,
              state.sessionName,
              "immediate-input-injected-at-tools-complete",
              s"batch=${inputs.size} texts=${inputs.map(_.text.take(40)).mkString(" | ").take(200)} remaining=${remainingImmInputs.size}"
            )
            inputs.map(imm => immInputToMessage(imm))
        // ② (2026-09-11): 真人输入不产注入气泡（fromUser 优先于 source）。
        val immEventIO = immInputs.flatMap { imm =>
          injectionSourceFor(imm.fromUser, imm.source).map(src =>
            emitInjectedUserEvent(
              resources,
              state.wsSend,
              state.sessionId,
              imm.text,
              src,
              imm.eventType,
              imm.sender,
              imm.senderTeam,
              imm.delivery,
              project = imm.project,
              sessionProject = state.projectName
            )
          )
        }.sequence_
        // Q1-A2′ 的「本边界整队合批注入 queued UserInput」已于 2026-09-15 ub 缺陷批
        // 退役（root 裁定：排队消息按序逐条注入、每条独立成 turn、禁合并语义）：
        // `pendingUserInputs` 在本边界**一律不消费**，全部留在全元数据队列，由 turn
        // 末完成路径逐条重投给 idle 处理器（head-forward，见 finishTurnCont）——那
        // 条路径本就是逐条 + 独立 turn + 带全元数据（replyTo 完成结算不搁浅），
        // 也正是本缺陷的「正常路径同规」形态。
        // ── #939（2026-10-26 作者令）：Mail 补充件 = 工具边界合并注入 ──────────
        // Mail(delegate:<id>) 对 Processing 会话投的 UserInput（replyTo=supervisor）
        // 旧路径在本边界**一律不消费**（2026-09-15 真人消息「逐条独立 turn」裁定面
        // ——原 Q1-A2′ 合批退役），只在 turn 末 head-forward 给 idle ⇒ 小时级长回合
        // 的补充指令干等整个回合。#939 按作者令收窄出**第二个显式豁免**（与
        // 2026-09-23 windowItems 先例同构）：mail 来源件（fromUser=false +
        // source="mail"）在本边界**整包合并注入**——多件合一包（批头 + 逐件分节，
        // 到达顺序保持）、一次性并入续轮请求；单件即 idle 等价形（零内容漂移）。
        // replyTo 结算不搁浅：各件 replyTo 并入 owedCompletion（完成债既有通道——
        // turn 末 completionTargets = replyTo ++ owedCompletion，含在飞子代理时的
        // 停靠重放），delegate 结果仍走 source="delegate" 回投链。
        // 🔴 判据/摘取已并入上面的 [[InjectionTiming.planBoundary]] 单点（本批）：
        // 这里只取计划的两个字段，不再自带 drainMailPackage 谓词。
        val (mailInputs, userInputsAfterMail) = (boundaryPlan.mails, boundaryPlan.remainingUser)
        // 腿①′用户 typeless 帧（附件 / 引用 / 引言 / queue drain 承载形）：与上面两条
        // 腿同一个判定点产出（`Leg.UserFrame`）；此前它两个边界消费器都不收、整个
        // 工具循环零消费、直到回合末 head-forward ⇒ 作者报障的那条。本边界注入后
        // 即出队（幂等），身份（clientMessageId）在下方 updatedState 同拍登记。
        val humanFrameInputs = boundaryPlan.humanFrames
        val mailPackage = TurnBoundaryDrains.mergeMailPackage(mailInputs)
        val mailMessages = mailInputs match
          case Nil => Nil
          case mails =>
            val nowMs = System.currentTimeMillis()
            val ages = mails.flatMap(_.queuedAtMs) match
              case Nil => "n/a"
              case stamps => stamps.map(s => s"${nowMs - s}ms").mkString(",")
            logAgentEvent(
              agentDef,
              depth,
              state.sessionId,
              state.sessionName,
              "mail-injected-at-tools-complete",
              s"items=${mails.size} blocks=${mailPackage.blocks.size} agesMs=$ages " +
                s"textLen=${mailPackage.text.length} remainingUserInputs=${userInputsAfterMail.size}"
            )
            List(
              (mailPackage.text, mailPackage.blocks) match
                case ("", blocks) if blocks.nonEmpty => Message(MessageRole.User, Right(blocks))
                case (text, blocks) if blocks.nonEmpty =>
                  Message(MessageRole.User, Right(ContentBlock.Text(text) :: blocks))
                case (text, _) => Message(MessageRole.User, Left(text))
            )
        // 逐件注入气泡（与 immEventIO 同形——呈现面逐件归属不因合并而抹平；
        // ② 真人输入不产注入气泡——mail 件恒 fromUser=false，恒有 source）。
        val mailEventIO = mailInputs.flatMap { ui =>
          injectionSourceFor(ui.fromUser, ui.source).map(src =>
            emitInjectedUserEvent(
              resources,
              state.wsSend,
              state.sessionId,
              ui.text,
              src,
              ui.eventType,
              ui.sender,
              ui.senderTeam,
              ui.delivery,
              intake = ui.intake,
              project = ui.project,
              sessionProject = state.projectName
            )
          )
        }.sequence_
        // 腿①′真人 typeless 帧的续轮消息（与 imm/mail 同拍；`source = None`——真人
        // 输入不产注入气泡，前端本就有乐观渲染的用户气泡，身份/顺序零变化）。
        val humanFrameMessages = humanFrameInputs match
          case Nil => Nil
          case frames =>
            logAgentEvent(
              agentDef,
              depth,
              state.sessionId,
              state.sessionName,
              "human-frame-injected-at-tools-complete",
              s"batch=${frames.size} blocks=${frames.count(_.blocks.exists(_.nonEmpty))} " +
                s"texts=${frames.map(_.text.take(40)).mkString(" | ").take(200)} " +
                s"remainingUserInputs=${userInputsAfterMail.size}"
            )
            frames.map(ui => userCmdToMessage(ui))
        // Block 3 循环检测器 L0（supervision trio §D3）：LoopGuard Warn 提醒以
        // user system-reminder 追加在工具结果之后（同系统 reminder 形态）
        // ——零成本给模型自纠机会；不阻断轮次。
        val loopReminderMsgs = tc.loopReminder match
          case Some(rem) => List(Message(MessageRole.User, Left(rem)))
          case None => Nil
        // ── loop-guard v2 二期（作者裁定 ①）：小模型判「真循环」⇒ 回滚循环轮次
        // + 注入继续消息 ──────────────────────────────────────────────────
        // 执行点 = 本消息组装点（锁内）：截断 [boundary, baseMessages.end) 的
        // 循环轮次（durableSwapMessages 随下方既有 persist 腿落盘），随后追加
        // 注入的 user 消息。边界与副作用安全栏已在裁决腿校验（validateRewind）；
        // 此处再守一道：boundary 越界 ⇒ 原样放行（绝不误删历史）。
        // 回滚与注入各落一条 `loop-judge` 审计行（回滚 + 注入都要有审计记录）。
        val rewoundBase: List[Message] = tc.loopRewindTo match
          case Some(boundary) if boundary >= 0 && boundary <= baseMessages.size =>
            val removed = baseMessages.size - boundary
            logAgentEvent(
              agentDef,
              depth,
              state.sessionId,
              state.sessionName,
              "loop-judge",
              s"action=rewind boundary=$boundary removed=$removed msgs"
            )
            baseMessages.take(boundary)
          case _ => baseMessages
        val loopInjectMsgs = tc.loopInjectMessage match
          case Some(inject) if tc.loopRewindTo.isDefined =>
            logAgentEvent(
              agentDef,
              depth,
              state.sessionId,
              state.sessionName,
              "loop-judge",
              s"action=inject len=${inject.length}"
            )
            List(Message(MessageRole.User, Left(inject)))
          case _ => Nil
        // 回滚后的计数器同样要清理（循环轮次删掉了，其上的 crossTurn/warnedKeys
        // 记账已无事实对象——保留会让唤醒后的第一次失败瞬间再触阈）。
        val countersAfterRewind = tc.loopRewindTo.map(_ => state.loopCounters.resetCrossTurn)
        val effectiveLoopCounters = countersAfterRewind.orElse(tc.loopCounters)
        val newMessages =
          rewoundBase ++ List(
            assistantMsg,
            resultMsg
          ) ++ imageMsgs ++ loopInjectMsgs ++ eventMessages ++ immediateMessages ++ mailMessages ++
            humanFrameMessages ++ loopReminderMsgs
        // Increment delegate count for Delegate/SubTask calls
        val delegateIncrement = toolCalls.count(_.name == "Delegate")
        val newDelegateCount = state.delegateCount + delegateIncrement
        // Sub-agent barrier: each SUCCESSFULLY spawned ephemeral Delegate or
        // any SubTask in this turn adds one outstanding result slot. Failed
        // spawns (depth limit, invalid agent, missing ActorSystem) return a
        // ToolError and never produce an ExternalEvent — counting them would
        // stall the barrier forever, blocking every later result delivery.
        //
        // Persistent Delegates are EXCLUDED (qa-backend 2026-08-19): their
        // completion event carries source=address (the actor path, via
        // persistentAdapter in DelegateTool:618-626), NOT "delegate" — so
        // isSubagentResult (:39-40) never matches it, and the counter would
        // never decrement. Counting them creates a phantom slot that permanently
        // holds every later ephemeral batch's results.
        val spawnedIncrement = TurnBoundaryDrains.countBarrierIncrements(tc.results)
        // P2 邮箱化：本边界取走的子代理邮箱件各占一个已满足的槽（取走拍会计，
        // 恰一次——留箱件零会计，等批次真齐时的下个取走拍再减）。
        val mailboxTakenSlots = MailboxDrain.takenSubagentSlots(mailboxTaken)
        val newOutstanding = math.max(
          0,
          state.execution.outstandingSubagentResults - mailboxTakenSlots + spawnedIncrement
        )
        val updatedState0 =
          state.copy(execution =
            state.execution
              .copy(
                messages = newMessages,
                // Mid-turn inputs share the next LLM request: any unknown or differing
                // source makes the whole turn ambiguous, without changing batching.
                deviceZoneFallbackAllowed =
                  if immInputs.nonEmpty || mailInputs.nonEmpty || humanFrameInputs.nonEmpty then false
                  else state.execution.deviceZoneFallbackAllowed,
                deviceZone =
                  if immInputs.nonEmpty || mailInputs.nonEmpty || humanFrameInputs.nonEmpty then
                    nebflow.core.eventtask.DeviceZone.mergedDeviceZone(
                      List(state.execution.deviceZone) ++ immInputs.map(_.deviceZone) ++
                        mailInputs.map(_ => None) ++ humanFrameInputs.map(_.deviceZone)
                    )
                  else state.execution.deviceZone,
                // D3: keep a pending permission across the turn boundary — the
                // root holds the sub-agent's Deferred while waiting for the user
                // answer; clearing it here would strand the sub-agent until the
                // 5-minute timeout. Only pendingPermission survives (bounded by
                // PermissionTimeout), pendingAskUserReplyTo still resets.
                interaction = state.execution.interaction.filter(_.pendingPermission.isDefined),
                pendingEvents = remainingEvents,
                pendingImmediateInputs = remainingImmInputs,
                // ub 缺陷批：本边界不再消费排队 UserInput（原 Q1-A2′ 内联合批已退役），
                // 队列原样带过 turn 边界，由 turn 末 head-forward 逐条处理。
                // #939 豁免：mail 来源件已于上方边界整包消费（userInputsAfterMail =
                // 真人消息与其余 replyTo 件，逐字不动）。
                pendingUserInputs = userInputsAfterMail,
                delegateCount = newDelegateCount,
                outstandingSubagentResults = newOutstanding,
                // #939：边界注入 mail 件的 replyTo 挂完成债——本 turn 结束（或子代理
                // 批屏障归还后的重放 turn 结束）时经 completionTargets 统一结付
                // （AgentEvent.Completed → supervisor → source="delegate" 回投链）。
                owedCompletion = (state.execution.owedCompletion ++ mailInputs.flatMap(_.replyTo)).distinct,
                mailUsedThisTurn = state.mailUsedThisTurn ||
                  tc.results.exists((call, r) => call.name == "Mail" && !r.isError)
              )
          )
        // Block 3：LoopGuard 计数器快照写回（pipeToolExecutions 异步 IO 内计算、
        // 经消息携带——S1/S2 跨轮 + S3 跨 turn 持久化的唯一载体）。
        // 幂等面（midturn-injection-timing 批）：边界注入的真人 typeless 帧已出队，
        // 其 `clientMessageId` 在**同拍**登记进 `recentMessageIds` —— 重连补发的同一
        // id 重复帧仍会被 `AgentProcessing` 的入队查重丢弃（该处查而不记的纪律不变：
        // 登记点只此一处与 idle 直投的 `checkDuplicate` 两处）。
        val promotedIds = humanFrameInputs.flatMap(_.clientMessageId)
        val updatedStateWithIds =
          if promotedIds.isEmpty then updatedState0
          else updatedState0.withRecentMessageIds((state.recentMessageIds ++ promotedIds).takeRight(100))
        val updatedState = tc.loopCounters match
          case Some(cnt) => updatedStateWithIds.withLoopCounters(cnt)
          case None => updatedStateWithIds
        // loop-guard v2 二期：回滚路径的计数器 = 清理后的跨 turn 观察窗（循环轮次
        // 已删，其上的记账作废）。
        val finalState = countersAfterRewind match
          case Some(cleaned) => updatedState.withLoopCounters(cleaned)
          case None => updatedState
        tc.freezeAfter match
          case Some(detail) =>
            // Block 3 L2（supervision trio §D3）：消息组装/持久化/计数器写回后
            // 不续轮——WS loopDetected 广播 + 父 ExternalEvent("loop-detected") +
            // enterFrozen(Loop) 待人工（用户唤醒 / Manager·Nebula AgentControl
            // restart / cancel 终态；loop-guard v2 一期起 TTL 缺省 30 分钟，
            // 到期 CheckFreezeGate 自动续跑）。
            for
              _ <- InputLanding.checkpointProducerInputs(
                resources,
                state.sessionId,
                finalState.messages,
                immInputs.flatMap(_.clientMessageId).toSet
              )
              _ <- persistIfSession(resources, finalState)
                .handleErrorWith(e =>
                  NebflowLogger.forName("nebflow.agent").warn(s"Persist session failed: ${e.getMessage}")
                )
              // F2@freeze：冻结分支同样在 drain 后落队列快照（崩溃重放禁重复注入已消费队首）
              _ <- persistQueues(state.sessionId, finalState.execution)
              _ <- IO {
                logAgentEvent(
                  agentDef,
                  depth,
                  state.sessionId,
                  state.sessionName,
                  "loop-freeze",
                  s"detail=${detail.take(120)}"
                )
              }
              _ <- state.sessionId.fold(IO.unit) { sid =>
                state
                  .wsSend(
                    Json.obj(
                      "type" -> "loopDetected".asJson,
                      "sessionId" -> sid.asJson,
                      "detail" -> detail.take(300).asJson
                    )
                  )
                  .handleErrorWith(_ => IO.unit)
              }
              _ <- parentRef.fold(IO.unit) { parent =>
                val sid = state.sessionId.getOrElse("")
                parent ! AgentCommand.ExternalEvent(
                  source = "team",
                  eventType = "loop-detected",
                  payload = s""""${agentDef.name}" loop detected and frozen: ${detail.take(200)}""" +
                    (if sid.nonEmpty then s" [session=$sid]" else ""),
                  metadata = JsonObject(
                    "failedSessionId" -> sid.asJson,
                    "retryable" -> false.asJson,
                    "failureType" -> "loop".asJson,
                    "agentName" -> agentDef.name.asJson
                  ),
                  correlationId = Some(sid).filter(_.nonEmpty)
                )
              }
              result <- enterErrorFrozen(
                agentDef,
                resources,
                depth,
                parentRef,
                finalState,
                tc.replyTo,
                FreezeReason.Loop,
                // loop-guard v2 一期（作者裁定 Q3）：循环冻结 30 分钟自动过期
                // （热读 freezeTtlMs）——旧 365 天「永不自动续跑」退役。
                loopFreezeResumeMs,
                LoopDetectedError(detail)
              )
            yield result
          case None =>
            for
              _ <- InputLanding.checkpointProducerInputs(
                resources,
                state.sessionId,
                finalState.messages,
                immInputs.flatMap(_.clientMessageId).toSet
              )
              _ <- ctx.forkTurn(
                persistIfSession(resources, finalState)
                  .handleErrorWith(e =>
                    NebflowLogger.forName("nebflow.agent").warn(s"Persist session failed: ${e.getMessage}")
                  )
              )
              _ <- persistQueues(
                state.sessionId,
                finalState.execution
              ) // F2@tools-complete：drain 后快照队列（崩溃重放禁重复注入已消费队首）
              _ <- immEventIO
              _ <- mailEventIO // #939：mail 件逐件注入气泡（呈现面归属不因合并抹平）
              _ <- touchBarrierSnapshot(resources, state.sessionId, newOutstanding, remainingEvents.size + mailboxHeld)
              // 台账对账 + 徽标帧（fix 1 补漏批，2026-10-22）：tools-complete 边界
              // drainBarrier 投递面——与 AgentFinishTurn 的 drainBarrier 对账（:483）
              // 同形。此前修复批只接了 finishTurn 面、漏本孪生面：边界投递成功的回执
              // 永挂台账 ⇒ watchdog 对已投递回执假催注直至假穷尽（实证 2026-10-22
              // 13:42:43 入队/13:42:44 边界投递/13:52–14:14 假催注 5 次/14:15:55 假穷尽）。
              _ <- syncHeldReceipts(resources, state.sessionId, remainingEvents).flatMap((h, u) =>
                emitHeldReceiptsBadge(state, h, u)
              )
              // #886 完成回执重启去重批（2026-10-26）：本边界是投递腿却缺 ack——
              // 10-24 批只接了 AgentFinishTurn/AgentIdle 两面，忙碌父会话经此边界
              // 投递的终态回执永挂未确认 ⇒ sweep 按 10min grace 重投至上限（#886
              // 重复链的源头之一：canvas/imagegen 的首件即经本面投出）。补 ack +
              // 持久投递标记（重启恢复重放闸判据），与孪生面同形。
              _ <- drainedEvents.traverse_(nebflow.core.delegate.DelegateDeliveryReceipts.ackEvent)
              _ <- nebflow.core.processor.DeliveredReceiptLedger.markDelivered(
                state.sessionId.getOrElse(""),
                // 不过时批 2026-10-29：按身份键标记（重投件的原件 id 随行）。
                nebflow.core.processor.DeliveredReceiptLedger.identityKeysOf(drainedEvents)
              )
              // P2 邮箱化：邮箱件消费完成清除（taken → unlink =「已投递」物理事实；
              // 幂等）；气泡面与既有 drainedEvents 同点补发（邮箱件没有 arrive 时点）。
              _ <- MailboxDrain.unlinkConsumed(state.sessionId.getOrElse(""), mailboxTaken)
              _ <- MailboxDrain.notifyBatch(resources, state, mailboxTaken, depth)
              result <- pipeLlmCall(
                agentDef,
                resources,
                depth,
                parentRef,
                finalState.copy(execution = finalState.execution.copy(childReportSlot = None)),
                tc.replyTo
              )
            yield result
        end match

      // --- Interrupt ---
      case AgentCommand.Interrupt() =>
        logAgentEvent(agentDef, depth, state.sessionId, state.sessionName, "interrupt", "reason=user")
        for
          _ <- state.sessionId.traverse_(sid => nebflow.core.tools.AskHostLedger.cancelWorker(sid, "user interrupted"))
          _ <- ctx.cancelCurrentTurn()

          _ <- emitStream(state.wsSend, AgentStreamEvent.Interrupted, isSubagent = depth > 0, state.sessionId)

          // compactui 批（2026-09-15 事故，作者 16:45–16:48 实证）：压缩作业被中断
          // 必须补发**终局帧**——否则客户端 pill 永挂、落盘孤儿 chat.compacting
          // 每次历史重放复活。详见 emitAbandonedCompaction 文档。
          _ <- emitAbandonedCompaction(state, depth)

          _ <- state.pendingCompaction
            .flatMap(_.replyDeferred)
            .traverse_(d => d.complete(Left("Interrupted by user")).void.handleErrorWith(_ => IO.unit))
          // Back to idle without finishing the turn — clear the busy mark so a
          // interrupted team agent isn't stuck "running" in the Teams panel.
          // R2 closure (wait-timeout-fix): user cancel is the guaranteed exit
          // from WaitingForUser (AskUser/permission parks the turn fiber on a
          // deferred — no finishTurnCont runs). Without this touch the registry
          // would keep the waiting status forever. Idle — NOT Processing — so
          // the watcher sees a consistent idle row (also fixes the pre-existing
          // stale-Processing-after-interrupt gap).
          _ <- touchRegistryActivity(resources, state.sessionId, AgentStatus.Idle)
          // #250 第②项（2026-09-13 作者裁定「6 项全补」）：turn 被中断 ⇒ 回收本会话
          // 仍挂在 InteractionHub 的 pending 槽（中断前那一问已无人等待）。
          _ <- closePendingInteractionsForInterruptedTurn(resources, state.sessionId.getOrElse(""))
          // ③ 插件协议修复批（2026-12-03 作者裁定「人已确认的动作不丢 / 模型必须知情 /
          // 没人消费的卡片不停在 pending」）：本 turn 名下仍 pending 的 MCP 卡片置
          // 「已失效」终态。语义边界：
          //   · 只动 pending —— 用户已确认、宿主正在回传（submitUserAction 持锁在飞）
          //     的动作排在收口锁之后，照常执行并投递，人的动作不丢；
          //   · 该动作的结果若无活消费者（本 turn 的等待 fiber 已随 cancelCurrentTurn
          //     取消），handleMcpCardAction 会补一条系统记录，模型下一轮知情；
          //   · detach 起跑：收口要取卡片锁，插件的 card_action 可能还在飞（无 callTimeout
          //     时无上限），绝不能让 actor 的 idle 迁移等它。
          _ <- resources.mcpCardStore
            .invalidatePendingForSession(state.sessionId.getOrElse(""), "turn-interrupted")
            .handleErrorWith(e => logger.warn(s"MCP card invalidation on interrupt failed: ${e.getMessage}").as(0))
            .start
            .map(_ => ())
        yield
          // Hard-recovery P3: cancelCurrentTurn is now fire-and-forget — the
          // abandoned turn fiber may still complete and send a late
          // LlmComplete/LlmFailed. Bump currentTurnId so the stale-turnId
          // guard discards them (turnId is monotonic; the next dispatch takes
          // +1 from here with no collision — AgentCore.pipeLlmCall 的
          // `currentTurnId + 1` 取号处；2026-09-25 行号引用修正)。
          // compactui 批（2026-09-15 事故 ②）：dropCompactionScratch 必须在
          // withPendingCompaction(None) **之前**应用（判据依赖作业仍在）。
          // ── pi-logic 接线点 1/④（轮 A 织入）：Interrupt = run 收口（Aborted 形；
          //     账本关 run 随 interruptedState 值传递——idle 无在飞 run 时零发）。──
          val piLedgerAfterInterrupt =
            if state.pilogicLedger.runId.nonEmpty then
              PiLoopWiring
                .bridge(state, state.pilogicLedger)((ev, d) =>
                  logAgentEvent(agentDef, depth, state.sessionId, state.sessionName, ev, d)
                )
                .runEnd("aborted", state.pilogicLedger)
            else state.pilogicLedger
          val interruptedState = dropCompactionScratch(state).resetForInterrupt
            .withCurrentTurnId(state.execution.currentTurnId + 1)
            .withPendingCompaction(None)
            .copy(pilogicLedger = piLedgerAfterInterrupt)
          idle(agentDef, resources, depth, parentRef, interruptedState)
        end for

      // --- Retry: cancel current work, re-dispatch from last checkpoint ---
      // F (2026-09-25 命令消重): 与 frozen 态逐字同形,收敛至
      // AgentActor.retryFromCheckpoint（实现体原样迁入,注释随行）。
      case AgentCommand.Retry(reason) =>
        retryFromCheckpoint(agentDef, resources, depth, parentRef, state, reason)

      // --- Supervisor restart ---
      case AgentCommand.RestartAgent(level) =>
        logAgentEvent(agentDef, depth, state.sessionId, state.sessionName, "restart", s"level=${level.toString}")
        for
          _ <- ctx.cancelCurrentTurn()
          // ask-death-exit 批（2026-10-28）：supervisor 重启 = 本 turn 的等待方
          // 随取消作废 —— 待答槽随死收口（重启后重派的是新 turn）。幂等。
          _ <- closePendingInteractionsForInterruptedTurn(
            resources,
            state.sessionId.getOrElse(""),
            reason = "agent-restarted"
          )
          _ <- state.pendingCompaction
            .flatMap(_.replyDeferred)
            .traverse_(d => d.complete(Left("Restarted by supervisor")).void.handleErrorWith(_ => IO.unit))
          _ <- emitStream(state.wsSend, AgentStreamEvent.Interrupted, isSubagent = depth > 0, state.sessionId)
          // child-report 日志收口（restart-recovery 批 2026-11-21）：被取消的 turn 若已
          // 消费一个 open 槽，就再没人会为它写报告 ⇒ 槽会永久 open，而 `beginRequest`
          // 的 require（"open request must be recovered before allocation"）正是这条
          // 不变式的门 —— 重启腿此前不收口，Soft/Full 重启后**首个** turn 立刻被打回
          // idle（RestartRecoverySpec #13A/#13B/#13C 三红，实测日志即该 require 文本）。
          // 口径与 BackoffSupervisor respawn 腿一致：open ⇒ no-report 收口。
          _ <- closeAbandonedChildReports(state)
          restartState <- restartStateFor(level, state, resources)
          _ <- state
            .wsSend(
              Json.obj(
                "type" -> "agentRestarted".asJson,
                "sessionId" -> state.sessionId.asJson,
                "level" -> level.toString.asJson
              )
            )
            .handleErrorWith(_ => IO.unit)
          result <- pipeLlmCall(agentDef, resources, depth, parentRef, restartState.withNextLoopTurn, None)
        yield result
        end for

      // --- Stop ---
      case stop: AgentCommand.Stop =>
        // eng-deferred-cancel batch (2026-10-02), K-1: a deferred stop must not
        // tear down a tool batch that is still in flight — the batch's results
        // are the artifacts K-2 requires us to preserve. Where the intent is
        // honoured depends on what "in flight" means at this instant:
        //   · a tool batch (``pipeToolExecutions`` turn fiber, ``lastDispatch
        //     .isToolExecution``) — honoured at the batch boundary, i.e. in the
        //     ``ToolsComplete`` handler below, AFTER ``persistIfSession`` has
        //     written the batch's results to the transcript. This is the case
        //     the batch exists for: the node was cancelled while a tool ran.
        //   · an LLM turn (``lastDispatch`` is an LLM dispatch, or no dispatch
        //     recorded yet while status is still Processing) — nothing was
        //     produced yet; the historical immediate path already drops nothing
        //     durable, so it applies verbatim.
        //   · no work in flight (Idle/Stop race, agent parked between turns) —
        //     same, immediate path.
        // Everything here is the historical body; the only addition is the
        // intent branch. ``Stop(reason)`` (``deferred == false``) can never take
        // it, so every pre-existing Stop site is byte-identical in behaviour.
        val stopDeferred = stop.deferred && state.lastDispatch.exists(_.isToolExecution)
        if stopDeferred then
          logAgentEvent(
            agentDef,
            depth,
            state.sessionId,
            state.sessionName,
            "stop-deferred",
            "reason=chain-cancel tool-batch in flight — stop honoured at the batch boundary"
          )
          IO.pure(
            processing(
              agentDef,
              resources,
              depth,
              parentRef,
              state.copy(execution = state.execution.copy(stopDeferred = true)),
              pending
            )
          )
        else
          logAgentEvent(agentDef, depth, state.sessionId, state.sessionName, "stop", "reason=user")
          for
            _ <- ctx.cancelCurrentTurn()
            // ask-death-exit 批（2026-10-28）：Stop（链取消 / 会话删除 / 父重启 /
            // 卡死收殓等全部 Stop 位）= 会话/turn 死亡 —— 挂在 hub 的待答槽随死
            // 收口（原批「禁扩面」登记面的第 ① 个 Exit，本批接线）。幂等。
            _ <- closePendingInteractionsForInterruptedTurn(
              resources,
              state.sessionId.getOrElse(""),
              reason = "source-stopped"
            )

            _ <- killSessionShellProcesses(state)
            _ <- fireLifecycleStopHooks(resources, state)
          yield Behaviors.stopped
        end if

      case AgentCommand.ClearReadTracker =>
        clearReadTrackerStay(state)(IO.pure(processing(agentDef, resources, depth, parentRef, state, pending)))

      case AgentCommand.QueryAskStatus(replyTo) =>
        queryAskStatusStay(resources, state, replyTo)(
          IO.pure(processing(agentDef, resources, depth, parentRef, state, pending))
        )

      // F (2026-09-25 命令消重): 与 frozen 态逐字同形,收敛至
      // AgentActor.resetSessionHandler（实现体原样迁入,R2 注释随行）。
      case AgentCommand.ResetSession =>
        resetSessionHandler(agentDef, resources, depth, parentRef, state)

      // --- Compaction completed ---
      case AgentCommand.CompactionComplete(result) =>
        if state.pendingCompaction.isEmpty then
          IO.pure(processing(agentDef, resources, depth, parentRef, state, pending))
        else
          val compactionPending = state.pendingCompaction
          result match
            case Right(compactedMessages) =>
              logAgentEvent(
                agentDef,
                depth,
                state.sessionId,
                state.sessionName,
                "compaction-complete",
                s"before=${state.messages.size} after=${compactedMessages.size}"
              )
              val archiveIO = state.sessionId match
                case Some(sid) =>
                  resources.historyArchiver.archiveCompaction(
                    sessionId = sid,
                    sessionName = state.sessionName,
                    agentName = agentDef.name,
                    before = state.messages,
                    after = compactedMessages,
                    mode = compactionPending.map(_.mode).getOrElse("full"),
                    // 尾部保真 (2026-09-07): truthful count read back from the
                    // summary label written by FullCompact.parseResponseDetailed.
                    extra = Map("preservedRounds" -> FullCompact.preservedRoundsOf(compactedMessages).toString)
                  )
                case None => IO.pure(Left("no sessionId"))
              val compactEmitIO = archiveIO
                .flatMap {
                  // 2026-09-15 作者令：压缩不再落 report ⇒ 不再有 reportPath 可播报，
                  // 与失败分支一致播报 None（该字段承载的「report: xxx.md」详情已随
                  // 生成链删除，见 HistoryArchiver 头注）。
                  case Right(_) =>
                    emitStreamIO(
                      state.wsSend,
                      AgentStreamEvent
                        .CompactComplete(state.messages.size, compactedMessages.size),
                      isSubagent = depth > 0,
                      state.sessionId
                    )
                  case Left(err) =>
                    NebflowLogger.forName("nebflow.agent").warn(s"Compaction archive failed: $err")
                    emitStreamIO(
                      state.wsSend,
                      AgentStreamEvent.CompactComplete(state.messages.size, compactedMessages.size),
                      isSubagent = depth > 0,
                      state.sessionId
                    )
                }
                .handleErrorWith(_ => IO.unit)
              // 收殓回执重感知腿（中断恢复批 2026-11-04 · 审计 D1）：压缩正是「一次
              // 性注入被抹除」的那一拍——父会话若有未确认的重启丢失通知（持久提醒账
              // `<dataRoot>/sessions/<sid>/restart-loss-ledger.json`），把一句
              // `<system-reminder>` 重述拼在压缩后历史的尾部（每条至多 2 次，24h 自清）。
              // 无账 = os.exists 快路 None（零行为漂移）。
              val compactedState = state
                .withMessages(
                  compactedMessages ++ RestartLossLedger.restatementForTail(state.sessionId, compactedMessages).toList
                )
                .withPendingCompaction(None)
                .withCompactionFailures(0)
                .withEmptyResponseRetries(0)
                .withLatestUsage(None)
                // Cache v2: compaction shrinks history; the cached systemStable
                // is rebuilt on the next turn (lifecycle node).
                .invalidateSystemStableCache
              // F1 (2026-08-30, compact-injection-shield G1): BOTH branches now
              // drain the held-back queues through ONE shared helper. Previously
              // only the no-resume path drained (and only one injection per
              // round); the resume=true auto-compaction continuation injected
              // NOTHING, deferring queued Mail/delegate results to the next turn
              // boundary — G1, the loss-window this batch closes.
              val drain = drainQueuesAfterCompaction(compactedState)
              // F2: persist the post-drain queue state (drained entries removed;
              // deferred/barrier-held entries survive) before continuing.
              val persistDrainIO = persistQueues(state.sessionId, drain.exec)
              if compactionPending.exists(_.resumeAfterCompact) then
                val stateWithInstruction = compactionPending.flatMap(_.postCompactInstruction) match
                  case Some(instruction) =>
                    compactedState.withMessages(compactedState.messages :+ Message(MessageRole.User, Left(instruction)))
                  case None => compactedState
                val drainedState = stateWithInstruction
                  .copy(execution =
                    drain.exec.copy(
                      messages = stateWithInstruction.messages ++ drain.appended
                    )
                  )
                  .withNextLoopTurn // Block 3：压缩后注入 = 新 turn
                for
                  _ <- ctx.forkTurn(compactEmitIO)
                  _ <- persistDrainIO
                  _ <- logPostCompactInjection(agentDef, depth, state, drain)
                  _ <- emitInjectedBubbles(resources, state, drain)
                  // #886：压缩窗全量 flush 是投递腿——ack + 持久投递标记（与
                  // tools-complete/finishTurn 边界面同形；drainedEvents 随行）。
                  _ <- drain.drainedEvents.traverse_(nebflow.core.delegate.DelegateDeliveryReceipts.ackEvent)
                  _ <- nebflow.core.processor.DeliveredReceiptLedger.markDelivered(
                    state.sessionId.getOrElse(""),
                    drain.drainedEvents.flatMap(_.correlationId)
                  )
                  result <- pipeLlmCall(
                    agentDef,
                    resources,
                    depth,
                    parentRef,
                    drainedState,
                    compactionPending.flatMap(_.replyTo)
                  )
                yield result
                end for
              else
                for
                  _ <- ctx.forkTurn(compactEmitIO)
                  _ <- ctx.forkTurn(
                    persistIfSession(resources, compactedState)
                      .handleErrorWith(e =>
                        // 2026-09-10 死日志修复：去掉外层 IO(...)（内层 IO 永不执行）。
                        NebflowLogger.forName("nebflow.agent").warn(s"Persist after compact failed: ${e.getMessage}")
                      )
                  )
                  _ <- persistDrainIO
                  result <-
                    if drain.appended.nonEmpty then
                      for
                        _ <- logPostCompactInjection(agentDef, depth, state, drain)
                        _ <- emitInjectedBubbles(resources, state, drain)
                        // #886：压缩窗全量 flush 是投递腿——ack + 持久投递标记。
                        _ <- drain.drainedEvents.traverse_(nebflow.core.delegate.DelegateDeliveryReceipts.ackEvent)
                        _ <- nebflow.core.processor.DeliveredReceiptLedger.markDelivered(
                          state.sessionId.getOrElse(""),
                          // 不过时批 2026-10-29：按身份键标记（重投件的原件 id 随行）。
                          nebflow.core.processor.DeliveredReceiptLedger.identityKeysOf(drain.drainedEvents)
                        )
                        res <- pipeLlmCall(
                          agentDef,
                          resources,
                          depth,
                          parentRef,
                          compactedState
                            .copy(execution = drain.exec.copy(messages = compactedState.messages ++ drain.appended))
                            .withNextLoopTurn, // Block 3：压缩后注入 = 新 turn
                          None
                        )
                      yield res
                    else
                      // Nothing injected inline — but deferred commands (replyTo-bearing
                      // UserInputs and non-UserInput commands such as SkillActivate /
                      // AskQuestion, held for full-metadata forwarding) may
                      // still be parked in pendingUserInputs. Forward the head to self
                      // so the idle handler processes it with full metadata — the
                      // replyTo completion target must NOT be stranded — preserving the
                      // tail for the next turn boundary drain (mirrors finishTurnCont).
                      drain.exec.pendingUserInputs.headOption match
                        case Some(userCmd) =>
                          (ctx.self ! userCmd) *>
                            IO.pure(
                              idle(
                                agentDef,
                                resources,
                                depth,
                                parentRef,
                                compactedState.copy(execution =
                                  drain.exec.copy(pendingUserInputs = drain.exec.pendingUserInputs.tail)
                                )
                              )
                            )
                        case None =>
                          // Truly nothing queued during the window — the continuation
                          // state (messages compacted, pendingCompaction cleared) is final.
                          IO.pure(idle(agentDef, resources, depth, parentRef, compactedState))
                yield result
                end for
              end if
            case Left(err) =>
              logAgentEvent(agentDef, depth, state.sessionId, state.sessionName, "compaction-failed", s"err=$err")
              val now = System.currentTimeMillis()
              // P1（2026-12-12）：失败轮先摘掉压缩轮临时输入（摘要 reminder）再继续——
              // checkpoint 里留下的必须是可续跑的历史，不是「请给我摘要」这句指令。
              val failedState = dropCompactionScratch(state)
                .withPendingCompaction(None)
                .withCompactionFailures(state.compactionFailures + 1)
                .withLastCompactionFailureAt(now)
                .withCompactionTextRetries(0)
              val baseIO: IO[Unit] = for
                _ <- ctx.forkTurn(
                  emitStreamIO(
                    state.wsSend,
                    AgentStreamEvent.CompactFailed(
                      err,
                      state.compactionFailures + 1,
                      CompactConfig().circuitBreakerMax
                    ),
                    isSubagent = depth > 0,
                    state.sessionId
                  ).handleErrorWith(_ => IO.unit)
                )
                _ <- compactionPending
                  .flatMap(_.replyDeferred)
                  .fold(IO.unit)(d => d.complete(Left(err)).void.handleErrorWith(_ => IO.unit))
              yield ()
              compactionPending.flatMap(_.replyTo) match
                case Some(replyTo) =>
                  baseIO *> finishTurn(
                    agentDef,
                    resources,
                    depth,
                    parentRef,
                    failedState,
                    Some(replyTo),
                    // P0-2：终稿带 `compact_failed` 机读锚 ⇒ 监督者绝不结算 completed。
                    CompactionTerminal.failureText(err),
                    None,
                    None,
                    textAlreadyStreamed = false,
                    None
                  )
                case None =>
                  if compactionPending.exists(!_.resumeAfterCompact) then
                    baseIO *> IO.pure(idle(agentDef, resources, depth, parentRef, failedState))
                  else baseIO *> IO.pure(processing(agentDef, resources, depth, parentRef, failedState, pending))
              end match
          end match
        end if

      // --- Background task completed while processing ---
      case n: AgentCommand.BackgroundTaskNotification =>
        forwardBackgroundTaskNotification(n)(IO.pure(processing(agentDef, resources, depth, parentRef, state, pending)))

      // --- External event while processing ---
      case AgentCommand.ExternalEvent(source, eventType, payload, metadata, correlationId, blocks) =>
        val event = AgentCommand.ExternalEvent(source, eventType, payload, metadata, correlationId, blocks)
        // 不过时批 intake 闸（投递可靠性批 2026-10-29 · 作者令「消息按 (sessionId,
        // kind, 幂等键) 去重」；cancel 回执必须单发）：身份（raw correlationId ∪
        // delegate 终态回执归位 id）已投递（DeliveredReceiptLedger）或已在
        // pendingEvents 队列 ⇒ 丢弃 + 审计（实证 2026-10-29 21:49→21:59：原件在
        // 忙父队列滞留，sweep 按 grace 重投改写 correlationId，两件同入回合 =
        // 「cancelled by Nebula」双投）。无身份键事件恒放行（既有纪律零回退）。
        nebflow.core.processor.DeliveredReceiptLedger
          .intakeAccepts(state.sessionId.getOrElse(""), state.execution.pendingEvents, event)
          .flatMap {
            case false =>
              IO(
                logAgentEvent(
                  agentDef,
                  depth,
                  state.sessionId,
                  state.sessionName,
                  "external-event-duplicate-suppressed",
                  s"source=$source type=$eventType corr=${correlationId.getOrElse("-")} — identity already delivered/queued, exactly-once intake"
                )
              ) *> IO.pure(processing(agentDef, resources, depth, parentRef, state, pending))
            case true =>
              logAgentEvent(
                agentDef,
                depth,
                state.sessionId,
                state.sessionName,
                "external-event-queued",
                s"source=$source type=$eventType"
              )
              // Sub-agent barrier: a Delegate/SubTask result (completed or failed)
              // satisfies one outstanding slot of the parallel batch. The drain at the
              // turn boundary only releases subtask/delegate events once the counter
              // hits 0, so a batch completing mid-turn is still injected together.
              // 完成通道修复批（2026-11-12）：与 idle 面 ackDelegateDelivery 同判——
              // 无身份（owner/recipient 任一为空）的 delegate 终态事件不进终端验收面
              // （checkAcceptance 的 require 会炸掉忙面 actor，见 ReminderWiringSpec.①
              // 阶梯证据）；无债身份可验 ⇒ 跳过债面，事件照常入队。
              val owner = event.correlationId.getOrElse("")
              val recipient = event.metadata("parentSessionId").flatMap(_.asString).getOrElse("")
              val completionDebtAck =
                if event.source == "delegate" && Set("completed", "failed", "cancelled").contains(event.eventType)
                  && owner.nonEmpty && recipient.nonEmpty
                then
                  val completionEvent = event.copy(payload = payload)
                  nebflow.core.mail.CompletionDebtStore.checkAcceptance(owner, recipient, completionEvent).flatMap {
                    case nebflow.core.mail.CompletionDebtStore.Acceptance.Conflict =>
                      NebflowLogger
                        .forName("nebflow.agent")
                        .error(s"conflicting duplicate terminal '$owner' withheld from parent processing")
                    case nebflow.core.mail.CompletionDebtStore.Acceptance.Duplicate =>
                      // Acceptance survived a crash before ACK; retain the atomic identity guard.
                      event.metadata("completionMessages").flatMap(_.as[List[nebflow.shared.Message]].toOption) match
                        case Some(messages) =>
                          nebflow.core.mail.CompletionDebtStore
                            .acknowledge(
                              owner,
                              recipient,
                              messages,
                              nebflow.core.mail.CompletionDebtStore.generationOf(event)
                            )
                            .flatMap(settled =>
                              IO.whenA(!settled)(
                                NebflowLogger
                                  .forName("nebflow.agent")
                                  .info(
                                    s"duplicate terminal '$owner' replayed against non-matching debt; debt retained"
                                  )
                              )
                            )
                        case None => IO.unit
                    case nebflow.core.mail.CompletionDebtStore.Acceptance.New =>
                      val consumed = state.execution.pendingEvents.exists(e =>
                        e.source == event.source && e.eventType == event.eventType && e.correlationId == event.correlationId && e.payload == event.payload
                      )
                      if consumed then IO.unit
                      else
                        nebflow.core.mail.CompletionDebtStore.pending(owner).flatMap {
                          case Right(Some(debt)) if recipient.nonEmpty && debt.recipientSessionId == recipient =>
                            event
                              .metadata("completionMessages")
                              .flatMap(_.as[List[nebflow.shared.Message]].toOption) match
                              case Some(messages) =>
                                IO.unit // pending/held completion is not acknowledged before injection
                              case None => IO.unit
                          case Right(None) => IO.unit
                          case _ =>
                            NebflowLogger
                              .forName("nebflow.agent")
                              .error(s"completion debt ack withheld for '$owner': recipient mismatch/unreadable")
                        }
                      end if
                  }
                else IO.unit
              val updatedOutstanding =
                if TurnBoundaryDrains.isSubagentResult(event) then
                  math.max(0, state.execution.outstandingSubagentResults - 1)
                else state.execution.outstandingSubagentResults
              // v2 反推送风暴批（2026-10-28，修复面③合并）：升级事件同键（同 failed
              // 会话）在 pendingEvents 里原位替换——父忙期间同源升级波只积一条/会话，
              // turn 边界 drain 的 reminder 天然单条携带最新 level（此前逐条 21 轮打断
              // 的构成面之一）。
              val coalescedPending = AgentActor.coalesceEscalationEvents(state.execution.pendingEvents, event)
              val updatedExec = state.execution.copy(
                pendingEvents = coalescedPending,
                outstandingSubagentResults = updatedOutstanding
              )
              // 任务 Q: emit the visible bubble at receive time (the combined
              // <system-reminder> injected later at finishTurn is for the LLM).
              val visSource = visibleExternalEventSource(source, eventType)
              val bubbleIO = visSource match
                case Some(s) =>
                  val agentName = metadata("agentName").flatMap(_.asString)
                  emitInjectedUserEvent(
                    resources,
                    state.wsSend,
                    state.sessionId,
                    payload,
                    s,
                    Some(eventType),
                    agentName,
                    // file-diff → 委托结果行（bug #58 修）：delegate 终态事件 metadata
                    // 携带的改动文件 diff 载荷，随注入行落盘/下发（缺席 = 旧行为逐字）。
                    fileChanges = metadata("fileChanges"),
                    sessionProject = state.projectName,
                    // 外部注入统一通道批（2026-11-05）：外部事件气泡的呈现级去重。
                    dedup = true,
                    // ask-mail 批（2026-11-16）：ask handoff 载荷的续聊地址透传
                    // （缺席 = 非 ask 腿，旧行为逐字）。
                    askAddress = metadata("askMailAddress").flatMap(_.asString)
                  )
                case None => IO.unit
              bubbleIO *>
                emitStream(
                  state.wsSend,
                  AgentStreamEvent.ExternalEventReceived(source, eventType, correlationId),
                  isSubagent = depth > 0,
                  state.sessionId
                ) *> persistQueues(state.sessionId, updatedExec) *> completionDebtAck *>
                // 台账对账（平台修复批 fix 1 落账点）：回执入 held 队列即记 producedAt，
                // HeldDeliveryWatchdog 据此起算「N 分钟未投递」催注时钟；徽标帧随行
                // （held 计数上升面）。
                syncHeldReceipts(resources, state.sessionId, updatedExec.pendingEvents)
                  .flatMap((h, u) => emitHeldReceiptsBadge(state, h, u)) *> IO.pure(
                  processing(agentDef, resources, depth, parentRef, state.copy(execution = updatedExec), pending)
                )
          }

      // --- AskUser from tool ---
      case AgentCommand.AskUser(requestId, items, replyToOpt, askAttachments, awaitsAnswer) =>
        // P2: every agent (root or sub-agent) sends the question straight to
        // the InteractionHub — no ForwardAskUser relay chain. The hub holds
        // replyTo, renders the question in the Nebula window (sessionId =
        // rootSessionId + source attribution) and routes the answers back.
        BotIdentityResolver.resolveAskSourceAgent(state.sessionId, agentDef.name, resources.sessionStore).flatMap {
          srcAgent =>
            val srcSession = state.sessionId.getOrElse("")
            val rootSid =
              Option(state.session.rootSessionId).filter(_.nonEmpty).getOrElse(state.sessionId.getOrElse(""))
            // D6 批 F1（G9 来源标注）：项目上下文随 payload 携带——项目节点=flowNodeName
            // （spawn 置位路径 a），分发器提问标注 "dispatcher"；非项目会话（Nebula
            // 自问/REPL）无此两字段，前端 badge 回落 agentName（不回归）。
            val askProject = state.projectName
            val askNodeName =
              if state.isDispatcher then Some("dispatcher") else state.flowNodeName
            // 归属命名批（2026-11-05 作者令「问题卡片要显示 delegate / node 的名字」）：
            // 卡片归属首段 = 发起实体**自身名**，解析单点 = AgentActor.askOwnerNameOf
            // （内部走 DelegateRegistry.ownerNameOf，与后台任务归属批同源同判据）：
            //   · delegate 会话本人提问 ⇒ 自己的批次短名；
            //   · 节点会话提问 ⇒ 所属 delegate（节点会话 rootSessionId 即委托它的
            //     delegate——NodeEngine 自根，见 DelegateFlowHosts.mount）；
            //   · Nebula 自问 / 项目分发器（dispatcher-*，非 delegate 会话）/ 无名旧记录
            //     ⇒ None（载荷零键，前端回落项目名）。
            val askOwnerName = askOwnerNameOf(state.sessionId, state.rootSessionId)
            val payload0 = buildAskUserJson(
              Some(rootSid),
              srcAgent,
              items,
              Some(srcAgent),
              Some(srcSession),
              askProject,
              askNodeName,
              askOwnerName,
              askAttachments
            )
            // U3（2026-09-11 作者裁定）：内核会话的来源标注覆盖为 `subagent · <任务摘要>`
            // （纯后端注入——落点仍是来源标注的回落分支：payload.agentName 即前端 badge
            // 回落来源；`project`/`nodeName` 对内核恒空）。非内核会话 payload 逐字节不变
            // （AskUserBuildJsonSpec V11b 的字节一致性防线不受影响）。
            val payload =
              if isKernelSession(srcSession) then
                payload0.deepMerge(Json.obj("agentName" -> subagentAskLabel(state.sessionName, srcSession).asJson))
              else payload0
            // D6 批 F1（方案 A 监督补齐件，spec §3.2/§3.3）：节点提问留痕 node-ask
            // 事件——分发器监督从实时把关变审计可见（FlowMapEventLog 既有基座，
            // NodeEngine start-aborted 等写入点先例）。仅项目节点会话留痕（分发器
            // 提问本就在监督链内）；best-effort——留痕失败绝不阻断提问链。
            val nodeAskEventIO = (state.flowNodeId, askProject) match
              case (Some(nodeId), Some(proj)) =>
                val q0 = items.headOption.map(_.question).getOrElse("")
                val short = if q0.length > 40 then q0.take(37) + "..." else q0
                val multi = if items.length > 1 then s" (+${items.length - 1} more)" else ""
                val summary =
                  s"node=${askNodeName.getOrElse(nodeId)} requestId=$requestId ask: $short$multi"
                state.sandboxRoot.orElse(state.projectRoot) match
                  case Some(workspace) =>
                    nebflow.core.project.FlowMapEventLog
                      .append(workspace, proj, nodeId, "node-ask", summary)
                      .handleErrorWith(e =>
                        logger.warn(s"node-ask event append failed (node=$nodeId): ${e.getMessage}")
                      )
                  case None =>
                    logger.warn(s"node-ask event skipped: no workspace path (node=$nodeId)")
              case _ => IO.unit
            // 🔴 本批「非阻塞-only」后**无等待态标记**：提问一律非阻塞（发起即返回），
            // 本命令的 `replyTo` 只指向答案桥（`AgentCommand.AskUser` 的答复在后续 turn
            // 边界经 `ImmediateInput` 投达）⇒ 无 `WaitingForUser` 标注、无
            // `DelegateBudget.pause`（等待从未发生，无配对物；误标即造出「永不解除的
            // 等待」，误 pause 即把没暂停的预算重复 resume）。历史门控判据
            // `AskMode.parksTurn` 已随阻塞腿一并移除。
            val sendIO = resources.interactionHubRef.get.flatMap {
              case Some(hub) =>
                // 等待态标记（R2 wait-timeout-fix，2026-09-03 作者裁定）：**只**在本次
                // 派发确有等待答复的调用方时标注 —— `TaskStuckWatcher` 据此豁免该会话
                // （否则「等人回答」会被判成真卡死并触发破坏性的 Stop→hard-cancel 链），
                // 且内核的 3600s wall-clock 预算在等待期暂停（R11 第 4 层 / U1=C-a +
                // U8=(ii)：等待无界/不计入预算）。
                // 🔴 2026-10-09 作者裁定拆除（追加式注释，原块保持原样）：该 wall-clock
                // 预算已整体拆除——下方 `DelegateBudget.pause` 现为墓碑壳无害 no-op；
                // 等待期治理只剩本处 `WaitingForUser` 豁免（TaskStuckWatcher）。
                //
                //
                // 🔴 本批（root 2026-10-02 令 #462 裁①「非阻塞-only」）后的判据 = **命令面
                // 客观事实** `awaitsAnswer`，不再是历史工具面模式枚举 `AskMode.parksTurn`：
                // `AskUserQuestionTool` 一律非阻塞 ⇒ 恒 `false`（无 WaitingForUser、无
                // pause）；`ProjectTool.pathPanel` 仍在自己的 fiber 里阻塞等待并把
                // 答案作为返回值消费（`applyPanelAnswer` → `createChain`）⇒ 置 `true`。
                // 配对恢复点 = 该调用方的答复单点（pathPanel 走
                // `AskUserPrompt.answerLanded`）。
                val waitMarks: IO[Unit] =
                  if awaitsAnswer then
                    touchRegistryActivity(resources, state.sessionId, AgentStatus.WaitingForUser) *>
                      DelegateBudget.pause(srcSession)
                  else IO.unit
                waitMarks *>
                  (hub ! InteractionHubCommand.Request(
                    InteractionRequest(
                      requestId = requestId,
                      kind = InteractionKind.AskUser,
                      payload = payload,
                      reply = InteractionReply.AskUserReply(replyToOpt),
                      rootSessionId = rootSid,
                      sourceAgent = srcAgent,
                      sourceSession = srcSession
                    )
                  )).void *> nodeAskEventIO
              case None =>
                // 承接面缺席（early boot / headless / harness）：问题从未上卡 ⇒ 答复
                // 永不投达。本腿对 `replyTo` 给出**可判读的失败信号**（自描述：失败
                // 类别 + requestId + sourceAgent，见 [[nebflow.shared.AskUserDispatch]]），
                // 而不是空载荷 —— 空载荷在订阅腿那里与「用户没答」同形：桥会把它当
                // 用户答复注入会话，面板会把它当「用户关闭了面板」静默搁置。两个订阅
                // 腿都据该信号分支处理（桥不注入、面板明确报错）。
                val failure = AskUserDispatch.unavailable(requestId, srcAgent)
                logger.warn(
                  s"AskUser dispatch FAILED (${AskUserDispatch.UnavailableCode}): InteractionHub is not " +
                    s"available — the question was never shown and the answer can never be delivered " +
                    s"(requestId=$requestId sourceAgent=$srcAgent)"
                ) *>
                  replyToOpt.fold(IO.unit)(replyTo => (replyTo ! failure).attempt.void)
            }
            sendIO *> IO.pure(processing(agentDef, resources, depth, parentRef, state, pending))
        }

      // --- Set permission deferred while processing (P1 fallback, hub absent) ---
      case AgentCommand.SetPermissionDeferred(deferred) =>
        setPermissionDeferredStay(state, deferred)(s =>
          IO.pure(processing(agentDef, resources, depth, parentRef, s, pending))
        )

      // --- Bypass toggled while processing（permshield S1：命令已退役，catch-all 兜底）---

      // Pin update is serialized in the mailbox; the currently built request is untouched.
      case AgentCommand.UpdateRunSlotModel(pin) =>
        resources.sessionStore.writeSlotModelPin(state.sessionId.getOrElse(""), Some(pin)) *>
          IO.pure(
            processing(
              agentDef,
              resources,
              depth,
              parentRef,
              state.copy(slotModelPin = Some(pin), slotModelRunActive = true),
              pending
            )
          )

      // --- Session model switched ---
      case AgentCommand.UpdateContextWindow(window) =>
        updateContextWindowStay(state, window)(s =>
          IO.pure(processing(agentDef, resources, depth, parentRef, s, pending))
        )

      // ctxthresh 批：processing 态收到阈值热更 ⇒ 轻量存储（无压缩副作用）。
      // 在飞 turn 用旧值、下一回合边界起用新值（口径 §8.3-E7 的时序语义）。
      case AgentCommand.SetCompactThresholdRatio(ratio) =>
        setCompactThresholdRatioStay(state, ratio)(s =>
          IO.pure(processing(agentDef, resources, depth, parentRef, s, pending))
        )

      // --- Buffer user-initiated messages during processing ---
      // Stored in ExecutionContext.pendingUserInputs (not the dead-end `pending`
      // parameter) so they are drained at the next turn boundary — the head is
      // re-sent to self and processed by the idle handler with full metadata.
      // resend-dedup 批（修复批 #569）：排队入队**前**先查 clientMessageId 是否
      // 已被受理过（与 AgentIdle 直投 / AgentFrozen 唤醒同一窗口判据）。此前本支
      // 无查重：断线重连后补发的重复帧（同一 clientMessageId）会被原样追加进
      // pendingUserInputs ⇒ 下一 turn 边界再派发一次 = 第二个 turn + 第二个气泡
      // （报障「重复气泡」的服务端半边之一）。重复 ⇒ 丢弃 + messageDuplicate 回执。
      // 🔴 查而不记：这里**不能**注册 id —— 排队项在 turn 边界会原样转发给自己
      // （head-to-self drain），真正的注册点 = idle 直投的 checkDuplicate；若在入队
      // 时注册，转发到 idle 的队头会被自己的注册误判成重复 ⇒ 排队消息永远不派发。
      case msg: AgentCommand.UserInput if state.sessionId.exists(resources.protectedExecutions.contains) =>
        val handle = resources.protectedExecutions(state.sessionId.get)
        InputLanding.protectedUserReceipt(handle, msg).flatMap {
          case Right(receipt) if receipt.accepted =>
            val queued = msg.copy(clientMessageId = Some(receipt.identity))
            val execution = state.execution.copy(pendingUserInputs = state.execution.pendingUserInputs :+ queued)
            IO.pure(processing(agentDef, resources, depth, parentRef, state.copy(execution = execution), pending))
          case Right(_) =>
            emitDuplicateReceipt(state.wsSend, state.sessionId, msg.clientMessageId) *>
              IO.pure(processing(agentDef, resources, depth, parentRef, state, pending))
          case Left(reason) =>
            logger.warn(s"Protected input admission failed: $reason") *>
              IO.pure(processing(agentDef, resources, depth, parentRef, state, pending))
        }
      case msg: AgentCommand.UserInput =>
        val isDuplicate = msg.clientMessageId.exists(state.recentMessageIds.contains)
        if isDuplicate then
          logger.info(
            s"Dropping duplicate queued message clientMessageId=${msg.clientMessageId.getOrElse("")} " +
              s"(session busy — not appended to pendingUserInputs)"
          )
          emitDuplicateReceipt(state.wsSend, state.sessionId, msg.clientMessageId) *>
            IO.pure(processing(agentDef, resources, depth, parentRef, state, pending))
        else
          // #939（2026-10-26 作者令）：mail 来源件入队即盖**到达戳**——工具边界
          // 注入时据此打「到达→实际注入」延迟（`mail-injected-at-tools-complete`
          // 的 agesMs 观测面）。仅排队路径置位；既有件已带戳（frozen 腿转发）
          // 则原样保留，不重盖。
          val stamped =
            if TurnBoundaryDrains.isMailSupplement(msg) then
              msg.copy(queuedAtMs = msg.queuedAtMs.orElse(Some(System.currentTimeMillis())))
            else msg
          logAgentEvent(
            agentDef,
            depth,
            state.sessionId,
            state.sessionName,
            "user-input-queued",
            s"textLen=${stamped.text.length} pending=${state.execution.pendingUserInputs.size + 1}" +
              stamped.source.map(s => s" source=$s").getOrElse("")
          )
          val updatedExec = state.execution.copy(
            pendingUserInputs = state.execution.pendingUserInputs :+ stamped
          )
          // 消息身份牌铸牌（msgtokens 批）：busy 入队即铸（先于 turn 边界注入与映射
          // 消费；dedup 丢弃在上，被丢件不铸）。idle 直投腿另有接线点——clientMessageId
          // 幂等键保证转发回 idle 腿的同一消息不双铸。
          mintUserMsgToken(resources, state.sessionId, msg.text, msg.fromUser, msg.blocks, msg.clientMessageId) *>
            IO.pure(
              processing(agentDef, resources, depth, parentRef, state.copy(execution = updatedExec), pending)
            )
        end if
      case msg: AgentCommand.SkillActivate =>
        val updatedExec = state.execution.copy(
          pendingUserInputs = state.execution.pendingUserInputs :+ msg
        )
        IO.pure(processing(agentDef, resources, depth, parentRef, state.copy(execution = updatedExec), pending))
      case msg: AgentCommand.AskQuestion =>
        val updatedExec = state.execution.copy(
          pendingUserInputs = state.execution.pendingUserInputs :+ msg
        )
        IO.pure(processing(agentDef, resources, depth, parentRef, state.copy(execution = updatedExec), pending))
      case msg: AgentCommand.ImmediateInput if state.sessionId.exists(resources.protectedExecutions.contains) =>
        val handle = resources.protectedExecutions(state.sessionId.get)
        InputLanding.protectedImmediateReceipt(handle, msg).flatMap {
          case Right(receipt) if receipt.accepted =>
            val queued = msg.copy(clientMessageId = Some(receipt.identity))
            val execution =
              state.execution.copy(pendingImmediateInputs = state.execution.pendingImmediateInputs :+ queued)
            IO.pure(processing(agentDef, resources, depth, parentRef, state.copy(execution = execution), pending))
          case Right(_) => IO.pure(processing(agentDef, resources, depth, parentRef, state, pending))
          case Left(reason) =>
            logger.warn(s"Protected immediate input admission failed: $reason") *>
              IO.pure(processing(agentDef, resources, depth, parentRef, state, pending))
        }
      case msg: AgentCommand.ImmediateInput =>
        logAgentEvent(
          agentDef,
          depth,
          state.sessionId,
          state.sessionName,
          "immediate-input-queued",
          s"textLen=${msg.text.length}"
        )
        val updatedExec = state.execution.copy(
          pendingImmediateInputs = state.execution.pendingImmediateInputs :+ msg
        )
        // 消息身份牌铸牌（msgtokens 批）：真人 ImmediateInput（WS 直发件）busy 入队即铸。
        mintUserMsgToken(resources, state.sessionId, msg.text, msg.fromUser, msg.blocks) *>
          persistQueues(state.sessionId, updatedExec) *> IO.pure(
            processing(agentDef, resources, depth, parentRef, state.copy(execution = updatedExec), pending)
          )

      // Queued mail arriving while busy — just count; actual content is on disk
      case AgentCommand.MailQueued(item, _) =>
        logAgentEvent(
          agentDef,
          depth,
          state.sessionId,
          state.sessionName,
          "mail-queued",
          s"from=${item.from} pendingCount=${state.execution.pendingMailQueueCount + 1}"
        )
        val updatedExec = state.execution.copy(
          pendingMailQueueCount = state.execution.pendingMailQueueCount + 1
        )
        IO.pure(processing(agentDef, resources, depth, parentRef, state.copy(execution = updatedExec), pending))

      // --- Session management (persistent sub-agents) ---
      case AgentCommand.SessionStarted(address, agentName, taskDescription) =>
        val session = AgentSessionInfo(address, agentName, taskDescription, "running")
        agentSessionsStay(state, state.agentSessions :+ session)(s =>
          IO.pure(processing(agentDef, resources, depth, parentRef, s, pending))
        )

      case AgentCommand.SessionUpdate(address, status) =>
        val updated = state.agentSessions.map(s => if s.address == address then s.copy(status = status) else s)
        agentSessionsStay(state, updated)(s => IO.pure(processing(agentDef, resources, depth, parentRef, s, pending)))

      case AgentCommand.SessionClosed(address) =>
        val updated = state.agentSessions.filterNot(_.address == address)
        agentSessionsStay(state, updated)(s => IO.pure(processing(agentDef, resources, depth, parentRef, s, pending)))

      // ── 乒乓压缩（主会话无感上下文压缩一期，2026-10-09）──────────────────
      // §D2-2：S 就绪但本会话轮进行中 ⇒ 只置 sReadyPending + 落 state.json
      // （phase=s-ready，崩溃后 S 续用的依据）；换入挂在本轮 finishTurn→idle 边界
      // （本轮提交与换入之间不插入任何 LLM 调用，进行中的轮绝不被换底）。
      case cmd: AgentCommand.PingpongSwapReady =>
        AgentPingpong
          .handleSwapReadyRecorded(agentDef, depth, state, cmd)
          .map(st => processing(agentDef, resources, depth, parentRef, st, pending))

      // §E-1：影子失败置态（processing 版）——计数 + 清位，主腿无感知继续 C+Δ。
      case cmd: AgentCommand.PingpongShadowFailed =>
        AgentPingpong
          .handleShadowFailed(agentDef, depth, state, cmd)
          .map(st => processing(agentDef, resources, depth, parentRef, st, pending))

      // ── HeldDeliveryWatchdog 催注（平台修复批 fix 2）：processing 态收到 = 留任
      // no-op——turn 边界的 drainBarrier 兜正常投递；催注只对 idle 态生效（调度器
      // 本就按 registry status==Idle 过滤，此分支是竞态窗口的宽容面）。仅留痕。
      case AgentCommand.DrainHeldReceipts =>
        logAgentEvent(
          agentDef,
          depth,
          state.sessionId,
          state.sessionName,
          "held-receipts-nudge-deferred",
          s"held=${state.execution.pendingEvents.size} outstanding=${state.execution.outstandingSubagentResults} turn-in-flight"
        )
        IO.pure(processing(agentDef, resources, depth, parentRef, state, pending))

      // ── W5 邮箱门铃（P2 邮箱化批）：processing 态 = 留任 no-op ──────────────
      // 信已在盘上；条目由回合边界 drain（W2）或 idle 收口 drain（W3）兜住——
      // 忙会话不被打断（投递不打断回合是邮箱化的本底收益）。
      case AgentCommand.MailboxArrived =>
        IO.pure(processing(agentDef, resources, depth, parentRef, state, pending))

      case _ =>
        IO.pure(processing(agentDef, resources, depth, parentRef, state, pending))

    // Supervision: on unhandled error, return to idle with safe state
    new Behavior[AgentCommand]:
      def receive(c: ActorContext[AgentCommand], msg: AgentCommand): IO[Behavior[AgentCommand]] =
        base.receive(c, msg)
      override def onError(c: ActorContext[AgentCommand], err: Throwable): IO[Behavior[AgentCommand]] =
        for
          _ <- c.log.error(s"Agent error in processing, returning to idle: ${err.getMessage}")
          _ <- emitStream(state.wsSend, AgentStreamEvent.Interrupted, isSubagent = depth > 0, state.sessionId)
        yield idle(agentDef, resources, depth, parentRef, state.withStatus(AgentStatus.Idle).withInteraction(None))
  end processing

  // ============================================================
  // Mail check — flow agents must call Mail before finishing
  // ============================================================

  /** Check if the conversation contains any SUCCESSFUL Mail tool call. */
  private def hasUsedMail(messages: List[Message]): Boolean =
    val mailToolUseIds = messages
      .flatMap(_.content match
        case Right(blocks) =>
          blocks.collect {
            case ContentBlock.ToolUse(id, name, _, _) if name == "Mail" => id
          }
        case _ => Nil)
      .toSet
    if mailToolUseIds.isEmpty then false
    else
      // At least one Mail result must NOT be an error
      messages.exists(_.content match
        case Right(blocks) =>
          blocks.exists {
            case tr: ContentBlock.ToolResult if mailToolUseIds.contains(tr.toolUseId) =>
              !tr.isError.getOrElse(false)
            case _ => false
          }
        case _ => false)

  end hasUsedMail

  /** Inject a system reminder telling the agent to use Mail, then trigger a new turn. */
  private[agent] def handleMissingMail(
    agentDef: AgentDef,
    resources: SharedResources,
    depth: Int,
    parentRef: Option[ActorRef[AgentCommand]],
    state: AgentState,
    replyTo: Option[ActorRef[AgentEvent]],
    result: ConsumeResult
  )(using ctx: ActorContext[AgentCommand]): IO[Behavior[AgentCommand]] =
    logAgentEvent(
      agentDef,
      depth,
      state.sessionId,
      state.sessionName,
      "mail-reminder",
      s"agent finished without Mail (reminder ${state.mailReminders + 1}/$MaxMailReminders)"
    )
    val assistantContent = AgentFinishTurn.assistantContentOf(result.thinking, result.thinkingSignature, result.text)
    val assistantMsg = Message(MessageRole.Assistant, assistantContent)
    val reminderMsg = Message(
      MessageRole.User,
      Left(
        "<system-reminder>\nYou must use the Mail tool to report your result before finishing. Call Mail now with your findings.\n</system-reminder>"
      )
    )
    val newMessages = state.messages ++ List(assistantMsg, reminderMsg)
    val updatedState =
      state.copy(execution =
        state.execution.copy(
          messages = newMessages,
          status = AgentStatus.Processing,
          mailReminders = state.mailReminders + 1
        )
      )
    pipeLlmCall(agentDef, resources, depth, parentRef, updatedState, replyTo)
  end handleMissingMail

  // ============================================================
  // Supervisor restart helpers
  // ============================================================

  /**
   * 重启/中断收口本会话遗留的 open child-report 槽：被取消的 turn 不会再产出报告，
   * 槽按 no-report 落终态。不这么做，`ChildReportJournal.beginRequest` 的
   * require（open 未恢复不得分配）会让重启后的首个 turn 直接失败——重启语义本身
   * 没有错，缺的是这条收口。与 [[BackoffSupervisor]] respawn 腿同一口径（open ⇒
   * no-report）。
   *
   * 逐槽容错（restart-recovery 批 2026-11-21）：取消是**竞态**的——被取消的 turn 自己
   * 也在收尾它的槽，于是本腿可能在 `openRequests()` 与收口之间看到槽已被对方关掉。
   * 故一律走幂等收口 [[ChildReportJournal.closeNoReportIfOpen]]（终态之后再收口是空操作，
   * 不是错误）；整体失败也不阻断重启（fail-soft）。
   */
  private def closeAbandonedChildReports(state: AgentState): IO[Unit] =
    state.sessionId.filter(_.nonEmpty) match
      case None => IO.unit
      case Some(sid) =>
        IO.blocking {
          val journal =
            ChildReportJournal.open((nebflow.shared.PathUtil.dataRoot / "child-report-journal").toNIO, sid)
          journal.openRequests().foreach(journal.closeNoReportIfOpen)
        }.handleErrorWith(e =>
          logger.warn(s"child-report open-slot close on restart failed for ${sid}: ${e.getMessage}")
        )

  /**
   * Rollback the last tool call: truncate messages from the last ToolUse
   *  Assistant message onwards, inject a supervisor error message.
   *  If no tool call is found, returns state unchanged.
   */
  /**
   * Restart state by level (#13). Soft cancels current work keeping
   * messages; Rollback additionally truncates the last tool pair; Full
   * rebuilds message state from persisted history (documented "(future)
   * reset to empty, reload from persisted history" — implemented per issue
   * #13; it was silently aliased to Soft). Prune stays a Soft alias until
   * context-prune exists. Disk-load failure degrades to Soft (fail-safe).
   */
  private[agent] def restartStateFor(
    level: RestartLevel,
    state: AgentState,
    resources: SharedResources
  ): IO[AgentState] =
    def base: AgentState = state.resetForInterrupt.withPendingCompaction(None)
    level match
      case RestartLevel.Rollback => IO.pure(rollbackLastToolCall(base))
      case RestartLevel.Full =>
        val sid = state.sessionId.getOrElse("")
        if sid.isEmpty then IO.pure(base)
        else
          resources.sessionStore
            .loadMessagesForSession(sid)
            .flatMap { msgs =>
              val rb = nebflow.core.ResumeHandoff.rollbackToNormalBoundary(msgs)
              val persistIO =
                if rb.dropped.nonEmpty then
                  nebflow.core.ResumeHandoff
                    .recordRollbackEvidence(sid, rb, nebflow.core.ResumeHandoff.Cause.NodeRecovery)
                    .handleErrorWith(e =>
                      logger.warn(s"Full restart: rollback evidence failed for $sid: ${e.getMessage}")
                    ) *>
                    resources.sessionStore
                      .saveMessagesForSession(sid, rb.kept)
                      .handleErrorWith(e =>
                        logger.warn(s"Full restart: persist rolled-back messages failed for $sid: ${e.getMessage}")
                      )
                else IO.unit
              persistIO.as(base.copy(execution = base.execution.copy(messages = rb.kept)))
            }
            .handleErrorWith { e =>
              logger.warn(
                s"Full restart: history reload failed for $sid (${e.getMessage}) — degrading to Soft"
              ) *> IO.pure(base)
            }
      case _ => IO.pure(base)
    end match
  end restartStateFor

  private def rollbackLastToolCall(state: AgentState): AgentState =
    val messages = state.messages
    // Find the index of the last Assistant message containing ToolUse blocks
    val lastToolUseIdx = messages.lastIndexWhere { msg =>
      msg.role == MessageRole.Assistant && {
        msg.content match
          case Right(blocks) => blocks.exists(_.isInstanceOf[ContentBlock.ToolUse])
          case _ => false
      }
    }
    if lastToolUseIdx < 0 then state // No tool call found — nothing to rollback
    else
      // Extract the tool name for the error message
      val toolName = messages(lastToolUseIdx).content match
        case Right(blocks) =>
          blocks.collectFirst { case ContentBlock.ToolUse(_, name, _, _) => name }.getOrElse("unknown")
        case _ => "unknown"
      // Truncate from the tool call onwards
      val truncated = messages.take(lastToolUseIdx)
      // Inject supervisor message
      val supervisorMsg = Message(
        MessageRole.User,
        Left(
          s"[SUPERVISOR] Your last action ($toolName) was rolled back because it caused a problem. " +
            "Do not repeat the same approach. Try a different strategy."
        )
      )
      state.withMessages(truncated :+ supervisorMsg)
    end if
  end rollbackLastToolCall

  // ============================================================
  // Pipe wrappers
  // ============================================================

  private[agent] def pipeLlmCall(
    agentDef: AgentDef,
    resources: SharedResources,
    depth: Int,
    parentRef: Option[ActorRef[AgentCommand]],
    state: AgentState,
    replyTo: Option[ActorRef[AgentEvent]],
    cause: DispatchCause = DispatchCause.Gated
  )(using ctx: ActorContext[AgentCommand]): IO[Behavior[AgentCommand]] =
    // 团队功能删除批阶段 3：此处原有 turn 起手的 `markTeamBusy`（写团队 busyMap，
    // 供 Teams 面板「运行中」呈现；「MUST run before the freeze gate」那条纪律
    // 随该面一并退役——唯一读者已随团队会话面删除）。
    // ── Freeze gate (freeze-schedule spec ⑥, F2 single choke point) ──
    // 所有 AgentActor 层 dispatch 都经过本 shadow；AgentCore 内部递归
    // （maybeAutoCompact 等）静态解析不经此处，但只会在 gate 放行后执行。
    // 冻结期间零 LLM 调用（零 token 硬指标）——拦截后转入 frozen behavior，
    // 持有完整 state（工具结果已在冻结前持久化，F1）。
    // #337：黑名单语义——segments 是冻结时间，段内 window.frozen=true。
    resources.freezeScheduleRef.get.flatMap { cfg =>
      resources.freezeSkipUntilRef.get.flatMap { skipUntil =>
        // #337 黑名单语义：segments = 冻结时段（非工作时间），段内 frozen=true。
        // 2026-08-25 裁定：用户消息全局跳过——skipUntil 未到期（用户消息作废了
        // 本次冻结窗口）→ evalWithSkip 返回 frozen=false，所有 agent 恢复工作。
        val now = System.currentTimeMillis()
        val window = nebflow.core.schedule.FreezeSchedule.evalWithSkip(cfg, skipUntil, now)
        // D11 交互豁免：ask 轮（用户在场等回答）与 freezeExempt 会话
        // （交互场景）不冻结——冻结它们省的 token 远低于浪费的用户等待。
        val interactive = state.askMode.isDefined || state.session.freezeExempt
        if window.frozen && cause == DispatchCause.Gated && !interactive then
          logAgentEvent(
            agentDef,
            depth,
            state.sessionId,
            state.sessionName,
            "freeze-enter",
            s"resumeAt=${window.nextChangeAt.map(_.toString).getOrElse("none")}"
          )
          enterFrozen(agentDef, resources, depth, parentRef, state, replyTo, window.nextChangeAt)
        else
          AgentActor.corePipeLlmCall(
            agentDef,
            resources,
            depth,
            parentRef,
            state,
            replyTo,
            (ad, r, d, p, s) => processing(ad, r, d, p, s)
          )
        end if
      }
    }

  private[agent] def pipeToolExecutions(
    agentDef: AgentDef,
    resources: SharedResources,
    depth: Int,
    parentRef: Option[ActorRef[AgentCommand]],
    state: AgentState,
    result: ConsumeResult,
    replyTo: Option[ActorRef[AgentEvent]]
  )(using ctx: ActorContext[AgentCommand]): IO[Behavior[AgentCommand]] =
    AgentActor.corePipeToolExecutions(
      agentDef,
      resources,
      depth,
      parentRef,
      state,
      result,
      replyTo,
      (ad, r, d, p, s) => processing(ad, r, d, p, s)
    )

  // ── eng-deferred-cancel batch (2026-10-02): deferred-stop batch helpers ──
  //
  // A batch that is abandoned at the tool-batch boundary (see the
  // ``ToolsComplete`` deferred branch) still has to leave a coherent transcript
  // — the native client formats reject an assistant ``tool_use`` without its
  // ``tool_result``, so a partial batch would make the session unreadable and
  // the K-2 artifacts unrecoverable. These two helpers do exactly that and
  // nothing else.

  /**
   * Append the batch's assistant/tool-result pair under the batch's ORIGINAL
   * message base.
   *
   * ``tc.compactedMessages`` carries the history the batch was started from;
   * the normal branch uses it as ``baseMessages``. Reusing it keeps the same
   * "the messages this batch saw" semantics — messages that arrived while the
   * batch was running (queued inputs/events) are NOT injected by the deferred
   * exit, because the actor is stopping and nothing would consume the
   * continuation a synthetic reminder would have to stand for. The produced
   * tool results are the artifact; they are kept verbatim.
   */
  private def batchMessages(tc: ToolsComplete, current: List[Message]): List[Message] =
    val toolCalls = tc.results.map((call, _) => call)
    val assistantBlocks = scala.collection.mutable.ListBuffer.empty[ContentBlock]
    tc.thinking.foreach(t => assistantBlocks += ContentBlock.Thinking(t, tc.thinkingSignature))
    if !tc.originalText.isBlank then assistantBlocks += ContentBlock.Text(tc.originalText)
    toolCalls.foreach(c => assistantBlocks += ContentBlock.ToolUse(c.id, c.name, c.input, tc.delegatedTo.get(c.id)))
    val resultBlocks = tc.results.map { (call, r) =>
      ContentBlock.ToolResult(call.id, r.content, Some(r.isError))
    }
    // Image blocks are separate user messages upstream (Anthropic merge /
    // OpenAI role split) — preserved here too, otherwise the artifact face
    // would silently drop the images this batch produced.
    val imageBlocks = tc.results.flatMap { (_, r) => r.imageBlocks.getOrElse(List.empty[ContentBlock.Image]) }
    val imageMsgs =
      if imageBlocks.nonEmpty then List(Message(MessageRole.User, Right(imageBlocks))) else Nil
    tc.compactedMessages.getOrElse(current) ++
      List(
        Message(MessageRole.Assistant, Right(assistantBlocks.toList)),
        Message(
          MessageRole.User,
          Right(resultBlocks),
          source = Option.when(tc.results.exists(_._2.subagentBoundaryReturn))(
            "subagent-tool-returns:" + tc.results
              .collect { case (call, r) if r.subagentBoundaryReturn => call.id }
              .mkString(",")
          )
        )
      ) ++
      imageMsgs
  end batchMessages

end AgentProcessing
