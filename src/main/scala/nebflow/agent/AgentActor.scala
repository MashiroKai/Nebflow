package nebflow.agent

import cats.effect.IO
import cats.syntax.all.*
import io.circe.syntax.*
import io.circe.{Json, JsonObject}
import nebflow.actor.*
import nebflow.actor.AgentCommand.*
import nebflow.core.*
import nebflow.core.ask.AskService
import nebflow.core.compact.*
import nebflow.core.mail.SessionMailbox
import nebflow.core.project.NotificationHeader
import nebflow.core.tools.{AskUserQuestionTool, BgTaskRegistry}
import nebflow.llm.*
import nebflow.shared.given
import nebflow.shared.{NebflowLogger, *}

import scala.concurrent.duration.*

object AgentActor extends AgentCore with AgentSession:

  private[agent] val MaxEmptyResponseRetries = 5

  private[agent] def stampSourceIdentity(
    json: Json,
    agentDef: AgentDef,
    depth: Int,
    isTempOrBot: Boolean = false
  ): Json =
    json.asObject match
      case Some(obj) if !obj.contains("isRoot") =>
        val isRoot = !isTempOrBot && RootAgentIdentity.isRootAgent(Some(agentDef), depth)
        Json.fromJsonObject(obj.add("isRoot", isRoot.asJson))
      case _ => json

  /** Overload-class reasons: provider saturated, backoff can heal it. */
  def isOverloadReason(r: FailoverReason): Boolean =
    r == FailoverReason.Overloaded || r == FailoverReason.RateLimit

  /**
   * Flow-node supervision P1 (2026-08-26): agent-turn-level retryability of an
   * LLM failure. Retryable = overload-class (saturation may clear during
   * backoff) OR stream-inactivity stall (phase-2 watchdog — upstream jitter;
   * a clean-checkpoint re-send within the SAME OverloadRetryMax/MaxTurnLlmCalls
   * budget, no new quota; NOT a stream-level resume, so the seam guard is never
   * violated). Everything else fails fast (2026-08-18 token-incident ruling).
   * Single source: the llm-fail retry branch AND AgentError.retryable (P2).
   */
  def llmFailureRetryable(error: Throwable): Boolean = error match
    case e: FallbackExhaustedError =>
      e.attempts.nonEmpty && e.attempts.forall(a =>
        a.reason.exists(isOverloadReason)
        // 5xx 归批（2026-11-05）：上游暂时不可用（500/502/503/504/550）可重试。
        // 对 root/team agent 它先被 AgentProcessing 的 waiting-network 分支接走
        // （退避等待，不烧重试预算）；本行真正生效的面是 **flow 节点**
        // （等待语义豁免 ⇒ AgentError.retryable 决定 flow executor 是否 Restart）。
          || (a.reason.contains(FailoverReason.ServerError) && a.permanence.contains(ErrorPermanence.Transient))
          || (a.reason.contains(FailoverReason.Timeout) && a.permanence.contains(ErrorPermanence.Transient))
      )
    case _: ToolPipelineError => false
    case _: StreamInactivityTimeout => true
    // Hard-recovery P6 (2026-09-07): a transport-aborted turn (SessionKick on
    // a wedged read / watcher L2) is recoverable — re-send the whole turn
    // within the SAME OverloadRetryMax/MaxTurnLlmCalls budget (no new quota,
    // 设计 D-4). Distinct from StuckAbort (watcher kill semantics: not
    // retryable — the Stop waiting in the mailbox is the recovery).
    case _: RecoverableAbort => true
    case _ =>
      val cls = Fallback.classifyError(error)
      cls.permanence == ErrorPermanence.Transient && isOverloadReason(cls.reason)

  /**
   * Inactivity-class failure (drives the ≥30s retry backoff): a typed stall,
   * or every attempt in an exhausted chain was a Transient timeout.
   */
  def llmFailureInactivityClass(error: Throwable): Boolean = error match
    case _: StreamInactivityTimeout => true
    case e: FallbackExhaustedError =>
      e.attempts.nonEmpty && e.attempts
        .forall(a => a.reason.contains(FailoverReason.Timeout) && a.permanence.contains(ErrorPermanence.Transient))
    case _ => false

  /** Max "you must call Mail" reminder injections before giving up (initial + retries). */
  private[agent] val MaxMailReminders = 2

  /**
   * Max llm-fail retries for overload-class failures (429 rate-limit / 529
   * overloaded): the provider is saturated — a ≥5s backoff gives it a chance
   * to recover. Token incident (2026-08-18): every retry re-sends the full
   * ~250k-token context, so ALL other transient errors now fail fast — the
   * messages are unchanged between retries (96% cache hit), so retrying them
   * mostly amplifies spend without healing anything.
   */
  private[agent] val OverloadRetryMax = 1

  /**
   * Max in-place retries at the same LLM boundary for mid-flight stream read
   * drops (e.g. chunked READING_LENGTH / EOFException). Decoupled from
   * OverloadRetryMax so 429 rate-limits never enter this path and stream drops
   * do not freeze on the first transient cut.
   */
  private[agent] val StreamDropRetryMax = 3

  /** Short backoff schedule (ms) for consecutive mid-flight stream drop retries. */
  private[agent] val StreamDropBackoffMs: Vector[Long] = Vector(500L, 1500L, 3000L)

  /** Test hook to shorten stream-drop backoff in unit/integration specs; reset to None in finally. */
  var testStreamDropBackoffMs: Option[Long] = None

  private[agent] def effectiveStreamDropBackoffMs(retryCount: Int): Long =
    testStreamDropBackoffMs.getOrElse {
      val idx = math.max(0, math.min(retryCount - 1, StreamDropBackoffMs.length - 1))
      val jitter = java.util.concurrent.ThreadLocalRandom.current().nextLong(0, 300L)
      StreamDropBackoffMs(idx) + jitter
    }

  /**
   * Flow-node supervision P1: stream-inactivity retries back off at least
   * this long — the upstream stall lasted 60s+ (watchdog window), an
   * immediate re-send would hit the same stall.
   */
  private val InactivityRetryBackoffMinMs = 30_000L

  /**
   * Test hook: override the inactivity retry backoff floor (specs inject
   * ~100ms so checkpoint-restart integration tests don't wait 30s per retry).
   * Public for cross-package specs (core.entity supervision spec). Global
   * var — specs MUST reset to None in a finally.
   */
  var testInactivityBackoffMs: Option[Long] = None

  private[agent] def effectiveInactivityBackoffMinMs: Long =
    testInactivityBackoffMs.getOrElse(InactivityRetryBackoffMinMs)

  /** Exponential backoff base for LLM fail retries (ms). */
  private[agent] val LlmFailBackoffBaseMs = 2000L

  /** Cap for LLM fail backoff (ms). */
  private[agent] val LlmFailBackoffMaxMs = 10000L

  /** Overload-class failures always back off ≥5s before retrying. */
  private[agent] val OverloadBackoffMinMs = 5000L

  /**
   * Cancel-batch debounce window (user ruling 2026-08-26 08:33): task
   * cancellations arriving while the agent is processing merge into ONE
   * packaged notice, flushed when the window (measured from the FIRST
   * buffered cancellation) expires. 45s = mid of the approved 30-60s range.
   * The timer rides forkTurn — a turn boundary naturally cancels it and the
   * buffer degrades to the idle-cache semantics (delivered, never lost).
   */

  // ── v2 冻结式错误恢复（20260824_frozen-error-recovery-plan §3.3/§5.1）─────
  /** 同 reason 连续 ErrorFrozen ≥ 本值 → 进入升级链（请求父干预，不再直接 fatal）。 */
  private[agent] val ErrorFreezeEscalationThreshold = 3

  /**
   * Block 3 循环检测器 L2（supervision trio §D3）：Loop 冻结的 resumeAt 偏移。
   * loop-guard v2 一期（作者裁定 Q3 2026-12-03）：**循环冻结 30 分钟自动过期**——
   * 旧值 365 天（「永不自动续跑」）在无人值守时把主会话锁死 6 小时（12-03 事故
   * 实测），退役。新值 = 热读 `supervision.loopGuard.freezeTtlMs`（缺省
   * 30 分钟，0/负值回落缺省）；到期由 CheckFreezeGate 的既有
   * `resumeAt` 腿自动恢复（resumeState 清零跨 turn 观察窗），人工唤醒路径不变。
   */
  private[agent] def loopFreezeResumeMs: Long =
    val ttl = nebflow.core.processor.LoopGuard.loadConfigLoopFreezeTtlMs
    if ttl > 0L then ttl else 30L * 60L * 1000L

  /** Network 类错误的 ErrorFrozen 退避窗口：10-30s（含 jitter），短退避后自动重试 1-2 次。 */
  private[agent] val NetworkErrorFreezeBackoffMs = 10_000L

  /** ProviderDown 的 ErrorFrozen 退避：≈ 探测周期（120s+jitter），P0 用 R1 轮询兜底。 */
  private[agent] val ProviderDownFreezeBackoffMs = 120_000L

  /** FreezeReason → wire 字符串（与 protocol.toJson 序列化一致，单源映射）。 */
  private[agent] def reasonStr(r: FreezeReason): String = r match
    case FreezeReason.Schedule => "schedule"
    case FreezeReason.LlmTransient => "llm-transient"
    case FreezeReason.Network => "network"
    case FreezeReason.ProviderDown => "provider-down"
    case FreezeReason.RestartRecovery => "restart-recovery"
    case FreezeReason.Loop => "loop"
    case FreezeReason.WaitingNetwork => "waiting-network"

  // ── #692 网络不可达退避等待（2026-10-21 作者令）────────────────────────
  /**
   * 等待退避基值：首轮等 5s，之后每轮 ×3（5s/15s/45s/135s/405s），封顶 5min。
   * 语义 = 「等网络/供应商恢复」，不是「重试 N 次后放弃」——没有放弃轮，唯一
   * 出口是恢复成功或作者取消（面板可见的 waiting-network 状态即监测面）。
   */
  private[agent] val WaitingNetworkBackoffBaseMs = 5_000L

  /**
   * 等待退避封顶：5min（作者的「恢复重启屏障僵死 7.5h」教训 —— 等待要有节律，
   * 但绝不终态化）。
   */
  private[agent] val WaitingNetworkBackoffMaxMs = 300_000L

  /**
   * 等待退避阶梯（纯函数，spec 锚）：`min(base × 3^(round-1), max)`——第 1 轮
   * 5s、第 2 轮 15s、第 3 轮 45s、第 4 轮 135s、第 5 轮起封顶 300s。round 由
   * 同 reason 连续冻结计数驱动（[[nextErrorFreezeCount]]），跨恢复累计、turn
   * 成功完成自动清零（ExecutionContext.idle 重建）。
   */
  private[agent] def waitingNetworkBackoffMs(round: Int): Long =
    val clamped = math.max(round, 1)
    // 迭代累乘、每步封顶（round 再大也无溢出面——收敛在 max 后不再增长）。
    (1 until clamped).foldLeft(WaitingNetworkBackoffBaseMs)((acc, _) => math.min(acc * 3, WaitingNetworkBackoffMaxMs))
  end waitingNetworkBackoffMs

  /**
   * 同 reason 连续错误冻结的下一轮计数（enterFrozen 的计数规则单点镜像——
   * AgentProcessing 需要在计数写回**前**算退避，与 enterFrozen 保持同判据）。
   */
  private[agent] def nextErrorFreezeCount(state: AgentState, reason: FreezeReason): Int =
    if state.lastErrorFreezeReason.contains(reason) then state.errorFreezeCount + 1 else 1

  /** Overload-class reasons: provider saturated, backoff can heal it. */
  private def isOverloadClass(r: FailoverReason): Boolean = AgentActor.isOverloadReason(r)

  private[agent] val logger = NebflowLogger.forName("nebflow.agent")

  /**
   * ② (2026-09-11, queue-direct-pass diagnosis §2 根因): a REAL human input must
   * never carry an injection source. Single definition of the rule so it holds
   * identically at every ImmediateInput/UserInput → Message conversion point
   * (idle judgement, compaction drain, turn-end batch drain) — a caller that
   * sets both `source=Some(...)` and `fromUser=true` still renders as a plain
   * user turn, because 真人性 wins over the label.
   */
  private[agent] def injectionSourceFor(fromUser: Boolean, source: Option[String]): Option[String] =
    if fromUser then None else source

  /** Only input conversion may attach a clock; retries/events/tool results never call this. */
  private[agent] def withUserClock(message: Message, realUser: Boolean): Message =
    if !realUser then message
    else
      val clock = s"<system-reminder>${TimeAnchor.userLine()}</system-reminder>"
      message.copy(content = message.content match
        case Left(text) => Left(s"$clock\n$text")
        case Right(blocks) => Right(ContentBlock.Text(clock) :: blocks))

  private val UserClockPrefixRegex =
    """^<system-reminder>(?:Now|Current time): [^\n]*</system-reminder>\n""".r

  /** Strip the single leading clock line attached by [[withUserClock]] (for token reminder lookup). */
  private[agent] def stripUserClock(text: String): String =
    UserClockPrefixRegex.replaceFirstIn(text, "")

  /**
   * issue #31 Fix D (2026-08-20)：把自身 barrier 状态快照进 agentRegistry，
   * 供 AgentControl list/status 展示——phantom slot（成员 hang / 停止失败时
   * barrier 永不归还）从日志考古变成一条命令可见。诊断语义：idle 期
   * outstanding > 0 且无在飞任务 = phantom；outstanding > 0 且 pending > 0 =
   * 有结果被 HOLD 扣留等批。幂等，registry 无该 session 时 no-op。
   * 刷新点：spawn 计数（tools-complete）、ExternalEvent 三分支。
   */
  private[agent] def touchBarrierSnapshot(
    resources: SharedResources,
    sessionId: Option[String],
    outstanding: Int,
    pending: Int
  ): IO[Unit] =
    sessionId.fold(IO.unit) { sid =>
      resources.agentRegistry.modify { m =>
        m.get(sid) match
          case Some(rec) =>
            (m.updated(sid, rec.copy(outstandingSubagents = outstanding, pendingEventCount = pending)), ())
          case None => (m, ())
      }
    }

  /**
   * ExternalEvent sources whose result-notification payload should render as a
   * visible injected-user bubble (任务 Q, report §3 🔴).
   *
   * 外部注入统一通道批（2026-11-05，作者 08:44 报障逐字「所有的外部注入消息应该有
   * 统一的途径和蓝色气泡通知，我刚刚看到你好多条消息触发你，我都看不到是什么」）：
   * 判据从**白名单**（delegate / subtask / background-task / inject 四类可见，其余
   * 「低价值内部源」一律隐藏）翻转为**总函数**（外部事件一律可见，只有**自写行腿**
   * 例外）。翻转理由：白名单里「低价值」的那批（merge-queue 放行/属主失联、
   * bg-lifecycle 催办、waiting-dock-care 升级、chain-orphan 回收、team 错误升级）
   * 恰恰是**会唤醒一个回合**的通知 —— 它们以 `<system-reminder>` 进了 LLM 上下文、
   * 前端却零气泡 ⇒ 作者只看到「我又被触发了」，看不到触发内容。白名单的存在本身
   * 就是「新增源默认不可见」的漏点，故改成总函数：新增外部源**默认可见**。
   *
   * 唯一的 None 例外 = [[SelfEmittingSources]]（调度器自己落卡广播的两族）：
   * 它们的事件也会走到本门，若此处再发一条会变成**双泡**（气泡流里同一件事两行）。
   *
   *   delegate / subtask        → A6/A9 sub-agent completion
   *   delegate + eventType=frozen → 冻结回执单独成格 `delegate-frozen`
   *   background-task           → B1 background command completion（源名 background）
   *   eventType=="inject"       → B4 API inject (source is user-controlled)
   *   其余一切 source           → 原样作标签（前端 `INJECTED_SOURCE_LABELS` 逐值登记）
   */
  private[agent] def visibleExternalEventSource(source: String, eventType: String): Option[String] =
    if eventType == "inject" then Some(source)
    // 错误冻结批（2026-11-01）：冻结回执**不是**失败/完成结果——气泡来源单独成
    // 一格 `delegate-frozen`（前端按它渲染「已冻结」来源标注与原因徽标；沿用
    // "delegate" 会让冻结回执长得像一份委托完成报告）。判据与
    // `TurnBoundaryDrains.isFreezeReceipt` 同源同形（source=delegate × type=frozen）。
    else if source == "delegate" && eventType == "frozen" then Some("delegate-frozen")
    // 解冻重放面合并件（修复批 2026-11-06）：静默族（provider 故障 / 额度）回执在
    // 解冻轮已被 `FreezeNotice.collapseSilentReceipts` 合成**一条**状态行——单独成
    // 一格 `frozen-waiting`，前端渲染「等待恢复中」而不是「已冻结」（与真失败在
    // 视觉与文案上必须分开）。
    else if source == "delegate" && eventType == "frozen-waiting" then Some("frozen-waiting")
    else if source == "background-task" then Some("background")
    else if SelfEmittingSources.contains(source) then None
    else Some(source)

  /**
   * **自写行腿**（外部注入统一通道批 2026-11-05）：该 source 的注入气泡行由**事件
   * 生产方自己**落盘+广播（`ScheduledTaskActor#injectScheduleCard` /
   * `#injectTodoDigest`，两者走同一 `InjectionChannel.deliver` 但带调度卡载荷与
   * 自己的呈现源名 `schedule` / `todo`）。
   *
   * 判据 = 「本门的标签 ≠ 该腿实际落盘行的 source」⇒ 本门再发一条就是双泡。
   * 加新条目等于新增一条双泡风险面，因此本集合是**封闭**的（新增自写腿须在此表态）。
   */
  private[agent] val SelfEmittingSources: Set[String] =
    Set("scheduled-task", "todo-surface")

  /**
   * **呈现级去重源集**（外部注入统一通道批 2026-11-05）：这一族 source 的注入气泡
   * 按「会话 × 来源 × 事件类型 × 发送方 × 正文」去重（[[InjectionChannel.dedupKey]]），
   * 窗口内同一条只留一行、状态变化（正文变）才追加。
   *
   * 为什么是**闭集**而不是「除 Mail 外全部」：判据 = 「该 source 的正文是**引擎通知**，
   * 重复投递 ⇒ 纯噪声」。Mail / node / skill / task / dispatch 等族的同文两次可能是
   * 两次合法投递（同一发送方真的发了两封同文邮件），呈现层吞掉就是丢件。
   * 判据外的族保持改前行为逐字不变（`dedup` 缺省 false）。
   *
   * 覆盖面：`ImmediateInput`/`UserInput` 注入腿（AgentIdle 直投 —— merge-turn 放行
   * 提示走这里）与 `ExternalEvent` 可见化四站点（那四点恒置 true）。
   */
  private[agent] val DedupedNoticeSources: Set[String] =
    Set("merge-queue", "bg-lifecycle", "waiting-dock-care", "chain-orphan", "team")

  /**
   * **自带显示面的入站腿**（飞书/微信重复气泡批 2026-11-19，作者 12:58 报障逐字
   * 「飞书消息现在是会重复发送吗 你看 绿色气泡已经有一组内容了 检查同类微信等会
   * 不会这样」）：这一族 source 的入站**已经有自己的会话显示行**，[[emitInjectedUserEvent]]
   * 再发一条就是**同一条入站的两个气泡 + 两行 `.ui.json`**。
   *
   * 判据与 [[SelfEmittingSources]] **同款**（「这条腿自己就把行落了/播了」），但形态
   * 不同，故分列两集、不合并：`SelfEmittingSources` 的自带行是**注入泡行**（调度器
   * 落卡），而本族的自带行是**显示面裸行** —— `source = "bridge"` 的社交通道入站
   * （`WebSocketRoutes.handleBridgeMessage`，**唯一**发射点）自己就：
   *   · 落盘一条裸 `UiMessage.User(displayText)`（= 作者自己的消息行），且
   *   · 广播一帧 `bridgeUser`（前端 `main.js` 渲染成绿色用户气泡）。
   * 两集都不能用同一个集合承载：[[visibleExternalEventSource]] 的返回值**同时**喂养
   * 注入泡标签与模型面 `Message.source`（`AgentIdle` / `MailboxDrain` 的
   * `visSource.orElse(Some("external"))`），把 `bridge` 塞进 `SelfEmittingSources`
   * 会把模型面的 `source="bridge"` 悄悄改成 `"external"` —— 那是对模型上下文的语义
   * 改动，超出本批（本批只削**呈现面**）。故本族在**气泡唯一发射点**
   * [[emitInjectedUserEvent]] 门口收口，模型面逐字不动。
   *
   * 为什么必须削：2026-11-05「外部注入统一通道批」把可见性判据从白名单翻成总函数
   * 后，`bridge` 也发了注入泡；而注入泡正文是**模型面** payload（
   * `BridgeOrigin.faces(...).modelPayload`，含 `<system-reminder>以下消息来自…`
   * 来源块）⇒ 折叠摘要（`injectSummaryLine` 跳过 reminder 包裹行后取首条正文行）
   * 恰好取到那行来源块 = 违反作者早前硬裁定「system reminder 永远不显示在会话中」。
   * 削掉后：一条入站 = 一行 = 一个气泡；来源块只留在 `ExternalEvent.payload`（模型面）。
   */
  private[agent] val SelfDisplayingInboundSources: Set[String] =
    Set("bridge")

  /**
   * Build the system-reminder message for one or more external events (sub-agent
   * results). Single events produce the existing one-payload reminder; a
   * completed sub-agent batch produces ONE message with all payloads numbered,
   * so the LLM sees the whole batch in a single turn instead of N interruptions.
   * Retryable-failure guidance is appended per event, mirroring the single-event
   * idle path.
   *
   * 媒体统一适配批（2026-10-20）：任一事件携带 vision 块（`blocks`）⇒ 消息升为
   * `Right(blocks)` —— 逐事件贡献「编号行（含各自 reminder 包裹 + retryable 提示）
   * 的 Text 块 + 该事件的块」并顺序拼合（单事件 = 桥媒体常态，marker 语义与旧形态
   * 等价）。无块事件（全部历史事件）⇒ 走既有单 reminder 包裹路径，**逐字现状**。
   */
  private[agent] def buildEventReminder(events: List[AgentCommand.ExternalEvent]): Message =
    val hasBlocks = events.exists(_.blocks.exists(_.nonEmpty))
    if !hasBlocks then
      val parts = events.zipWithIndex.map { (e, i) =>
        val hint =
          if e.eventType == "failed" && e.metadata("retryable").exists(_.asBoolean.getOrElse(false)) then
            val failureType = e.metadata("failureType").flatMap(_.asString).getOrElse("unknown")
            val failedSession = e.metadata("failedSessionId").flatMap(_.asString).getOrElse("")
            val agentName = e.metadata("agentName").flatMap(_.asString).getOrElse("")
            s"\n<system-reminder>\nA sub-agent task${if agentName.nonEmpty then s" ($agentName)" else ""}" +
              s"${if failedSession.nonEmpty then s" [session=$failedSession]" else ""} failed" +
              s" (failure type: $failureType). This is a retryable error — consider re-delegating" +
              s" the same task with an available Delegate or Subagent tool.\n</system-reminder>"
          else ""
        s"${i + 1}. ${e.payload}$hint"
      }
      // Reminder refactor (2026-08-20): source marker is the fromUser signal —
      // external-event injections must NOT look like user-typed messages.
      Message(
        MessageRole.User,
        Left(s"<system-reminder>\n${parts.mkString("\n\n")}\n</system-reminder>"),
        source = Some("external")
      )
    else
      val blocks = events.zipWithIndex.flatMap { (e, i) =>
        val hint =
          if e.eventType == "failed" && e.metadata("retryable").exists(_.asBoolean.getOrElse(false)) then
            val failureType = e.metadata("failureType").flatMap(_.asString).getOrElse("unknown")
            val failedSession = e.metadata("failedSessionId").flatMap(_.asString).getOrElse("")
            val agentName = e.metadata("agentName").flatMap(_.asString).getOrElse("")
            s"\n<system-reminder>\nA sub-agent task${if agentName.nonEmpty then s" ($agentName)" else ""}" +
              s"${if failedSession.nonEmpty then s" [session=$failedSession]" else ""} failed" +
              s" (failure type: $failureType). This is a retryable error — consider re-delegating" +
              s" the same task with an available Delegate or Subagent tool.\n</system-reminder>"
          else ""
        ContentBlock.Text(s"<system-reminder>\n${i + 1}. ${e.payload}$hint\n</system-reminder>") :: e.blocks
          .getOrElse(Nil)
      }
      Message(MessageRole.User, Right(blocks), source = Some("external"))
    end if
  end buildEventReminder

  /**
   * 媒体统一适配批（2026-10-20）：ExternalEvent 的 **idle 直投**消息组装单点——
   * 无块事件 = 既有 `Left(injectionText)` 逐字现状；带块事件（桥媒体）⇒
   * `Right(Text(injectionText) + blocks)`（文本行 = marker+标签线在前，vision 块随后，
   * 与控制台 images 的「文本+图」同序语义）。source 口径两处调用点各自保持原值。
   */
  private[agent] def immediateEventMessage(
    injectionText: String,
    event: AgentCommand.ExternalEvent,
    source: Option[String]
  ): Message =
    event.blocks.filter(_.nonEmpty) match
      case Some(blocks) =>
        Message(MessageRole.User, Right(ContentBlock.Text(injectionText) :: blocks), source = source)
      case None => Message(MessageRole.User, Left(injectionText), source = source)
  end immediateEventMessage

  // ============================================================
  // Held-receipt delivery reliability（平台修复批 2026-10-21，fix 1/2/3）
  // ============================================================

  /**
   * 台账对账单点：以当前 pendingEvents 为准同步 HeldReceiptStore，返回
   * (held 行数, exhausted 未读数)。hold / drain / flush 各接线点调用；写失败
   * 由 store 内吞（簿记面绝不阻断主路径）。
   */
  private[agent] def syncHeldReceipts(
    resources: SharedResources,
    sessionId: Option[String],
    pendingEvents: List[AgentCommand.ExternalEvent]
  ): IO[(Int, Int)] =
    sessionId.fold(IO.pure((0, 0))) { sid =>
      nebflow.core.processor.HeldReceiptStore
        .syncFromEvents(sid, pendingEvents)
        .map(entries => (entries.size, entries.count(_.exhausted)))
    }

  /**
   * 徽标帧（fix 3 可见化面）：held/unread 计数随会话 wsSend 下发——前端
   * `heldReceipts` 处理器置头部胶囊与 Sub-Agents 行徽标。计数无变化时的重复
   * 发送无害（幂等置位），调用点以路径自然到达为准、不做本地去重缓存。
   */
  private[agent] def emitHeldReceiptsBadge(
    state: AgentState,
    held: Int,
    unread: Int
  ): IO[Unit] =
    state.sessionId.fold(IO.unit) { sid =>
      state
        .wsSend(
          Json.obj(
            "type" -> "heldReceipts".asJson,
            "sessionId" -> sid.asJson,
            "held" -> held.asJson,
            "unread" -> unread.asJson
          )
        )
        .handleErrorWith(e =>
          NebflowLogger.forName("nebflow.agent").warn(s"heldReceipts badge frame failed: ${e.getMessage}")
        )
    }

  /**
   * held 回执**先补注入**决策（纯函数；fix 1 第三腿的状态面）：pendingEvents 非空
   * ⇒ 本输入事件所在 turn 先携带全部 held 回执（buildEventReminder 合批一件），
   * 并归还屏障（outstanding 清零——回执全部产出后剩余槽位只能是幻影，issue #31）。
   * 空队列 ⇒ None（调用路径逐字现状，零影响）。
   *
   * 侧效应（台账对账 / 快照 / 徽标帧）不在本函数——调用方以 [[flushHeldSideEffects]]
   * 在 IO 链内执行，保持决策可独立 spec。
   */
  private[agent] case class HeldFlushPlan(
    /** 前置于本输入事件消息之前的 reminder 消息（先补注入语义：回执在用户消息前）。 */
    messages: List[Message],
    /** 清空 held 队列与幻影槽位后的 state（调用方以此为基础继续组本回合消息）。 */
    state: AgentState,
    /** 被 flush 的事件（对账/日志输入）。 */
    events: List[AgentCommand.ExternalEvent]
  )

  private[agent] def heldFlushPlan(state: AgentState): Option[HeldFlushPlan] =
    if state.execution.pendingEvents.isEmpty then None
    else
      val held = state.execution.pendingEvents
      val cleaned = state.copy(execution = state.execution.copy(pendingEvents = Nil, outstandingSubagentResults = 0))
      Some(HeldFlushPlan(List(buildEventReminder(held)), cleaned, held))

  /** [[heldFlushPlan]] 的伴生副作用：日志 + 屏障快照 + 台账对账 + 徽标帧。 */
  private[agent] def flushHeldSideEffects(
    agentDef: AgentDef,
    resources: SharedResources,
    depth: Int,
    plan: HeldFlushPlan
  )(using ctx: ActorContext[AgentCommand]): IO[Unit] =
    IO(
      logAgentEvent(
        agentDef,
        depth,
        plan.state.sessionId,
        plan.state.sessionName,
        "held-receipts-flushed-before-input",
        s"held=${plan.events.size}"
      )
    ) *>
      plan.events.traverse_ { event =>
        visibleExternalEventSource(event.source, event.eventType).fold(IO.unit) { source =>
          val sender = event
            .metadata("agentName")
            .flatMap(_.asString)
            .orElse(event.metadata("taskId").flatMap(_.asString))
            .orElse(event.correlationId)
          emitInjectedUserEvent(
            resources,
            plan.state.wsSend,
            plan.state.sessionId,
            event.payload,
            source,
            Some(event.eventType),
            sender,
            sessionProject = plan.state.projectName,
            fileChanges = event.metadata("fileChanges"),
            dedup = true,
            askAddress = event.metadata("askMailAddress").flatMap(_.asString)
          )
        }
      } *>
      touchBarrierSnapshot(resources, plan.state.sessionId, 0, 0) *>
      syncHeldReceipts(resources, plan.state.sessionId, Nil).flatMap((held, unread) =>
        emitHeldReceiptsBadge(plan.state, held, unread)
      ) *>
      persistQueues(plan.state.sessionId, plan.state.execution) *>
      // #886 完成回执重启去重批（2026-10-26）：先补注入腿同认投递——ack（重投件
      // 归位原回执）+ 持久投递标记（重启恢复闸的判据）。此前本腿漏两件：ack 缺席
      // ⇒ sweep 按超龄未确认重投（#886 重复链之一）；标记缺席 ⇒ 重启后重放闸放行。
      plan.events.traverse_(nebflow.core.delegate.DelegateDeliveryReceipts.ackEvent) *>
      nebflow.core.processor.DeliveredReceiptLedger.markDelivered(
        plan.state.sessionId.getOrElse(""),
        // 不过时批 2026-10-29：按身份键标记（重投件的原件 id 随行）。
        nebflow.core.processor.DeliveredReceiptLedger.identityKeysOf(plan.events)
      )

  // ═══ 后台任务完成事件账本补投腿（修复批 2026-10-24 spec ②）══════════════
  // 「会话下一次被唤醒时先补投未消费的完成事件」——挂在 idle 三个唤醒点
  // （UserInput / ExternalEvent / ImmediateInput），先于本回合输入组消息。
  // 判重幂等（consume-on-injection）：payloadHead 已在转录（直投路径此前已把
  // 事件注入过——如 PPT 病历的「通知没唤醒但账目在」形态）或在途（本回合正
  // 在注入的同一事件）⇒ 只消费不重注；否则合批一条 reminder 注入 + 消费。
  // 账本故障降级为「不补投」，绝不阻断唤醒主路径。

  final case class LedgerFlushPlan(
    /** 前置于本回合既有消息之后的补投 reminder（先补投语义：在用户消息/在途事件之前）。 */
    messages: List[Message],
    /** 本次消费的 jobId（账本出账）。 */
    consumedJobIds: List[String],
    /** 补投的账目条目（日志/断言输入）。 */
    entries: List[nebflow.core.tools.BgTaskLedger.Entry]
  )

  private[agent] def emitLedgerReplay(
    resources: SharedResources,
    state: AgentState,
    plan: LedgerFlushPlan
  )(using ActorContext[AgentCommand]): IO[Unit] =
    plan.entries.traverse_ { entry =>
      val text = s"Background task ${entry.jobId}: ${entry.description}\n${entry.payload.take(2000)}"
      emitInjectedUserEvent(
        resources,
        state.wsSend,
        state.sessionId,
        text,
        "background",
        Some(entry.eventType),
        Some(entry.jobId),
        sessionProject = state.projectName
      )
    }

  private[agent] def flushPendingLedgerCompletions(
    state: AgentState,
    inFlightPayloads: List[String]
  ): IO[LedgerFlushPlan] =
    state.sessionId.fold(IO.pure(LedgerFlushPlan(Nil, Nil, Nil))) { sid =>
      nebflow.core.tools.BgTaskLedger.pending(sid).flatMap { entries =>
        // 补投面只消费**完成事件**条目；orphan（cap 孤儿取证行，payload 为空）
        // 不参与判重与注入——它们等 recordCompletion 原位升级或作为证据留存。
        val completions = entries.filter(e => e.kind == "completion" && e.payloadHead.nonEmpty)
        if completions.isEmpty then IO.pure(LedgerFlushPlan(Nil, Nil, Nil))
        else
          val transcript = state.messages.map(_.textContent).mkString("\n")
          val (toInject, toConsumeOnly) =
            nebflow.core.tools.BgTaskLedger.splitForRedelivery(completions, transcript, inFlightPayloads)
          val consumed = (toInject ++ toConsumeOnly).map(_.jobId)
          val messages =
            if toInject.isEmpty then Nil
            else
              val body = toInject.zipWithIndex
                .map { (e, i) =>
                  s"${i + 1}. [${e.eventType}] ${e.payload.take(2000)}"
                }
                .mkString("\n")
              List(
                Message(
                  MessageRole.User,
                  Left(
                    s"<system-reminder>\n[Background-task ledger replay] ${toInject.size} background-task completion " +
                      s"notification(s) were recorded but never delivered into this session (lost wake / idle without " +
                      s"a barrier). Re-delivered now — never evaporate:\n$body\n</system-reminder>"
                  )
                ).copy(source = Some("external"))
              )
          nebflow.core.tools.BgTaskLedger
            .consume(sid, consumed)
            .handleErrorWith(e =>
              NebflowLogger
                .forName("nebflow.agent")
                .warn(s"bg-ledger consume failed for $sid: ${e.getMessage}")
            )
            .as(LedgerFlushPlan(messages, consumed, toInject))
        end if
      }
    }

  // ============================================================
  // F1 (2026-08-30, compact-injection-shield G1): unified post-compaction
  // queue drain. Both CompactionComplete(Right) branches (resume=true
  // auto-compaction continuation and resume=false return-to-idle) share ONE
  // drain so queued injections accumulated during the compaction window are
  // NEVER lost: immediate inputs + user input head + barrier-drained events
  // all land in the very next turn.
  // ============================================================

  /** Result of [[drainQueuesAfterCompaction]]. */
  private[agent] case class PostCompactDrain(
    /** Messages to append to the continuation round (immediate inputs + user inputs + events). */
    appended: List[Message],
    /** Messages appended from immediate inputs (for per-input WS bubble emission). */
    immMessages: List[Message],
    /** Original immediate inputs (source/eventType/sender for emitInjectedUserEvent). */
    injectedImms: List[AgentCommand.ImmediateInput],
    /** Queued UserInput commands converted to messages (injected inline). */
    userMessages: List[Message],
    /** Original UserInput commands (source/eventType/sender for emitInjectedUserEvent). */
    injectedUsers: List[AgentCommand.UserInput],
    /** Queued external events injected as ONE batched reminder (None if none drained). */
    eventMessage: Option[Message],
    /** Number of events folded into eventMessage. */
    eventCount: Int,
    /** The drained events themselves (#886 投递回执批：ack/标记消费面用)。 */
    drainedEvents: List[AgentCommand.ExternalEvent],
    /** Updated execution with queues drained. */
    exec: ExecutionContext
  )

  /** Shared input conversion: only explicitly human inputs receive a clock. */
  private[agent] def immInputToMessage(imm: AgentCommand.ImmediateInput): Message =
    withUserClock(
      (imm.blocks match
        case Some(blocks) if blocks.nonEmpty => Message(MessageRole.User, Right(blocks))
        case _ => Message(MessageRole.User, Left(imm.text))
      ).copy(source = injectionSourceFor(imm.fromUser, imm.source)),
      imm.fromUser
    )

  private[agent] def userCmdToMessage(ui: AgentCommand.UserInput): Message =
    withUserClock(
      (ui.blocks match
        case Some(blocks) if blocks.nonEmpty => Message(MessageRole.User, Right(blocks))
        case _ => Message(MessageRole.User, Left(ui.text))
      ).copy(source = injectionSourceFor(ui.fromUser, ui.source)),
      ui.fromUser || ui.clientMessageId.isDefined
    )

  /**
   * 消息身份牌铸牌（msgtokens 批 2026-10-31）：真人输入（`fromUser=true`、纯文本——
   * blocks 在场时 text 非权威，不铸）在**入队 / 直投**时急切铸牌。牌不嵌入消息正文——
   * 只写映射（先映射后会话数组的双写序；JSONL 在会话目录旁挂，压缩/重启存活），
   * 随后经 system-reminder 管线向本会话宣告（pipeLlmCall 的 msgtoken reminder）。
   * 接线点三处，每条到达恰走其一：idle 直投 UserInput 腿 / busy 入队 UserInput 腿 /
   * busy 入队 ImmediateInput 腿（idle ImmediateInput fromUser 件转发 UserInput 后归第一腿）。
   * 机制关 / 无会话号 / 空文本 = 静默无牌（mint 内部同判据）；失败只 WARN 不阻断输入链。
   */
  private[agent] def mintUserMsgToken(
    resources: SharedResources,
    sessionId: Option[String],
    text: String,
    fromUser: Boolean,
    blocks: Option[List[ContentBlock]],
    clientMessageId: Option[String] = None
  ): IO[Unit] =
    if fromUser && blocks.forall(_.isEmpty) then resources.msgTokens.mint(sessionId, text, clientMessageId).void
    else IO.unit

  /**
   * F1 (2026-08-30): drain the queues that were held back during the
   * compaction window (ToolsComplete guard keeps pendingImmediateInputs and
   * pendingEvents untouched while a job is pending; the processing handler
   * buffers UserInputs into pendingUserInputs). 2026-09-15 ub 缺陷批（root 裁定
   * 禁合并语义）把「Inject ALL of it」收敛为**逐条**：continuation round 最多携带
   * **一件**排队消息（immediate input 队首优先，否则队首 replyTo-free 的 UserInput），
   * 其余留在队列由后续 turn 边界逐条消费；events 仍按 buildEventReminder 合批
   * （sub-agent barrier：Delegate/SubTask 结果在批未完成前保持 HELD — #25/#31）。
   * replyTo-bearing UserInput 与非 UserInput 命令（SkillActivate/AskQuestion）
   * 只走全元数据队列：它们留在 pendingUserInputs，由下一个 turn 边界的 head-forward
   * （finishTurnCont）逐条处理 — never lost, only deferred.
   */
  /**
   * F2 (2026-08-30): snapshot the injection queues to disk. Called on every
   * enqueue and every drain so a crash mid-compaction degrades to "queued
   * injections survive the restart" instead of "silently lost". Failures are
   * logged inside the store and never propagate — enqueue must not block.
   */
  private[agent] def persistQueues(sessionId: Option[String], exec: ExecutionContext): IO[Unit] =
    sessionId match
      case Some(sid) =>
        CompactionQueueStore.save(
          sid,
          CompactionQueueStore.PersistedQueues(
            exec.pendingImmediateInputs,
            exec.pendingEvents,
            exec.outstandingSubagentResults
          )
        )
      case None => IO.unit

  /**
   * V13 (2026-09-03): is this mail delivery inside the REPLAY window — i.e.
   * could it be the MailTool restart-recovery re-fire of the disk head? That
   * re-fire is the only proven true-duplicate source and it happens within
   * seconds of the recipient session's activation (AgentRecord.startedAt).
   * Inside the window → dedup ledger consult applies (suppress restart
   * replays); outside → a same-content re-send is legitimate and must deliver
   * (V13: the 30min triple fingerprint used to eat it). Missing registry
   * record / legacy 0 stamp → conservative fallback: dedup active
   * (pre-V13 behavior).
   */
  private[agent] def mailDedupInReplayWindow(sid: String, resources: SharedResources): IO[Boolean] =
    resources.agentRegistry.get.map { reg =>
      reg.get(sid) match
        case Some(rec) if rec.startedAt > 0 =>
          System.currentTimeMillis() - rec.startedAt <= nebflow.shared.Defaults.MailDedupReplayWindowMs
        case _ => true
    }

  /**
   * root 通知窗载荷展开的**单点绑定**（notifypack 解 b 批 · 作者裁定 A）：全部消费侧
   * 接线点共用同一个展开器 ⇒ 语义只有一处定义（与仓内「单一来源」纪律同源）。
   * 判据（`windowItems.isDefined`）与幂等性全在
   * [[TurnBoundaryDrains.expandWindowFlush]] 内（唯一定义处），此处不做任何额外判断：
   * `windowItems = None` 的件恒等返回（1→1）⇒ 用户消息腿与其余全部注入腿零影响。
   *
   * 接线点（6）＝turn 边界三处（`AgentFinishTurn.finishTurnCont`、
   * `AgentProcessing` 的 recoverable-abort 腿与 tools-complete 腿）、压缩后恢复
   * （[[drainQueuesAfterCompaction]]，经本单点绑定）与 **idle 直投腿**
   * （`AgentIdle.idle` —— 本链的生产常态到达路径）。
   *
   * W3 回填（2026-09-29）：`0b26aa857`/`ee1c8058c` 那对 Revert/Reapply 把本成员与它的
   * 全部接线一起从合并树里抹掉（载体 `TurnBoundaryDrains.expandWindowFlush` 因 W1
   * shim 留在树上，但生产调用点归零）。本件按 MAINPRE `6903f202a` 的语义逐字恢复；
   * 可见性取 `private[agent]`（MAINPRE 为 `private` —— 该处三处接线都在本 object 内，
   * 现树同域实现已按 2026-09-25 行为保持重构拆至 `AgentIdle` / `AgentProcessing` /
   * `AgentFinishTurn` 三件，与同域助手 `drainQueuesAfterCompaction` 的可见性同款）。
   */
  private[agent] def expandRootNotify(imm: AgentCommand.ImmediateInput): List[AgentCommand.ImmediateInput] =
    TurnBoundaryDrains.expandWindowFlush(imm)

  private[agent] def drainQueuesAfterCompaction(compactedState: AgentState): PostCompactDrain =
    val exec = compactedState.execution
    // 排队消息逐条注入（2026-09-15 ub 缺陷批，禁合并语义）：压缩窗口之后的续轮请求
    // 只携带**一件**排队消息 —— immediate input 队首优先（与旧 appended 的
    // imm → user 相对顺序同源），否则取队首 replyTo-free 的 UserInput；其余保持队列，
    // 由后续 turn 边界逐条消费（到达顺序不变）。原「窗口内所有 imm + 所有可内联
    // UserInput 一起注入」（缺陷⑥ 合批）已按 root 裁定删除。
    // replyTo-bearing UserInput / 非 UserInput 命令（SkillActivate / AskQuestion）
    // 依旧只走全元数据路径（turn 末 head-forward），完成目标不搁浅。
    val (imms, immTail) = exec.pendingImmediateInputs match
      case head :: tail => (expandRootNotify(head), tail)
      case Nil => (Nil, Nil)
    val (injectedUsers, userTail): (List[AgentCommand.UserInput], List[AgentCommand]) =
      if imms.nonEmpty then (Nil, exec.pendingUserInputs)
      else
        exec.pendingUserInputs match
          case (ui: AgentCommand.UserInput) :: tail if ui.replyTo.isEmpty => (List(ui), tail)
          case _ => (Nil, exec.pendingUserInputs)
    val immMessages = imms.map(immInputToMessage)
    val userMsgs = injectedUsers.map(userCmdToMessage)
    // Full flush (2026-08-30, G1): EVERY event held during the compaction
    // window is injected together in the continuation round — the window is a
    // one-time flush, not the steady-state one-event-per-turn-boundary drain
    // (drainBarrier's serial pacing). The only exception is the sub-agent
    // barrier (#25/#31): while a parallel Delegate/SubTask batch is still
    // outstanding, its result events stay HELD — injecting them one at a time
    // would break the batch-injection contract. Non-subagent events
    // (background/mail notifications) flush regardless, exactly as the
    // steady-state drain lets them pass during an outstanding batch.
    val (drainedEvents, remainingEvents) =
      if exec.outstandingSubagentResults > 0 then
        val (subtaskHeld, others) = exec.pendingEvents.partition(TurnBoundaryDrains.isSubagentResult)
        (others, subtaskHeld)
      else (exec.pendingEvents, Nil)
    val eventMessage =
      if drainedEvents.nonEmpty then Some(buildEventReminder(drainedEvents)) else None
    val appended = immMessages ++ userMsgs ++ eventMessage.toList
    val updatedExec = exec.copy(
      pendingImmediateInputs = immTail,
      pendingUserInputs = userTail,
      pendingEvents = remainingEvents
    )
    PostCompactDrain(
      appended,
      immMessages,
      imms,
      userMsgs,
      injectedUsers,
      eventMessage,
      drainedEvents.size,
      drainedEvents,
      updatedExec
    )

  end drainQueuesAfterCompaction

  /**
   * WS bubble emission for every injected immediate/user input that carries a source.
   * ② (2026-09-11): fromUser 优先于 source —— 真人输入不产注入气泡。
   */
  private[agent] def emitInjectedBubbles(
    resources: SharedResources,
    state: AgentState,
    drain: PostCompactDrain
  )(using ctx: ActorContext[AgentCommand]): IO[Unit] =
    val immBubbles = drain.injectedImms.traverse_ { imm =>
      injectionSourceFor(imm.fromUser, imm.source) match
        case Some(src) =>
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
            // 气泡四段式统一批（2026-09-15）：PROJECT 段链首级随件转发（发送方所属
            // 项目），② 级 = 本会话所属项目。
            project = imm.project,
            sessionProject = state.projectName
          )
        case None => IO.unit
    }
    val userBubbles = drain.injectedUsers.traverse_ { ui =>
      injectionSourceFor(ui.fromUser, ui.source) match
        case Some(src) =>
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
            // 收件判别字段随 UserInput 同源转发（mailbadge 批 2026-09-13）。
            intake = ui.intake,
            // 气泡四段式统一批（2026-09-15）：PROJECT 段链首级/② 级（同上）。
            project = ui.project,
            sessionProject = state.projectName
          )
        case None => IO.unit
    }
    immBubbles *> userBubbles

  end emitInjectedBubbles

  /** F1/F3: audit log — how many queued injections landed in the continuation round. */
  private[agent] def logPostCompactInjection(
    agentDef: AgentDef,
    depth: Int,
    state: AgentState,
    drain: PostCompactDrain
  )(using ctx: ActorContext[AgentCommand]): IO[Unit] =
    IO(
      logAgentEvent(
        agentDef,
        depth,
        state.sessionId,
        state.sessionName,
        "queues-injected-after-compaction",
        s"imm=${drain.immMessages.size} user=${drain.userMessages.size} events=${drain.eventCount} " +
          s"remainingImm=${drain.exec.pendingImmediateInputs.size} " +
          s"remainingUser=${drain.exec.pendingUserInputs.size} " +
          s"remainingEvents=${drain.exec.pendingEvents.size}"
      )
    )

  /**
   * Emit a `user` WS event so the frontend renders an injected-task bubble
   * (浅蓝, source-labeled) instead of leaving the task prompt invisible.
   * Mirrors the `user` event shape the frontend already handles for normal
   * user input (SessionRecorder records it as UiMessage.User with injected=true).
   */
  private[agent] def emitInjectedUserEvent(
    resources: SharedResources,
    wsSend: Json => IO[Unit],
    sessionId: Option[String],
    text: String,
    source: String,
    eventType: Option[String] = None,
    sender: Option[String] = None,
    senderTeam: Option[String] = None,
    delivery: Option[String] = None,
    /**
     * 收件通道判别（mailbadge 批 2026-09-13，选项 C）：与 `senderTeam` /
     * `delivery` **同款可选帧字段**（缺席即不 merge，帧逐字节不变 ⇒ 向后兼容）。
     * 只做**呈现判别**：前端标签优先取它、缺席回落 `source` 表；`source` 的
     * 会计语义（`"task"` = 桥的消费计数口径）不受任何影响。
     */
    intake: Option[String] = None,
    /**
     * **发送方所属项目**（「气泡四段式统一」批 2026-09-15）：四段式 header 第 2 段的
     * 链首级（构造点置位）。`None` ⇒ 走 `sessionProject`（本项目）⇒
     * [[NotificationHeader.RootProject]]（跨 root 直投 / 根域）。
     */
    project: Option[String] = None,
    /**
     * 接收会话所属项目（= `AgentState.projectName`）：PROJECT 段落回链第 ② 级。
     * 由调用点逐处传入（本方法不读 `state`——沿用既有「state 字段显式传参」纪律）。
     */
    sessionProject: Option[String] = None,
    waitingForBatch: Boolean = false,
    /**
     * file-diff → 委托结果行（bug #58 修，2026-10-09）：delegate 终态事件
     * metadata 携带的**改动文件 diff 载荷**（`FileChangeReport.delegateBatchMetadata`
     * 产物，形状 = REST `file-changes` 面 {nodeId,generatedAt,root,files:[…]}）。
     * 完工卡 diff 统计恢复批（2026-11-01）起，delegate 终态载荷可另带一枚**可选**
     * `merge` 锚键 {commit,added,removed}（合并提交第一亲 diff 行数统计——卡面
     * 「+新增 −删除」数据源，BackoffSupervisor.terminalDiffMetadata 合成）。
     * 随注入帧（WS `fileChanges` 键）与 `.ui.json` 行**同源落盘** ⇒ live 渲染与
     * 历史恢复同构获得 diff 视图。缺席（None = 非 delegate 源 / 零改动 / 生成
     * 失败）即不落键 ⇒ 旧行字节形态与旧读法逐字不变（intake/header/quote 先例
     * 同款条件编码）。
     */
    fileChanges: Option[Json] = None,
    /**
     * **呈现级去重开关**（外部注入统一通道批 2026-11-05）：true = 同一「会话 × 来源 ×
     * 事件类型 × 发送方 × 正文」在窗口内只投一条（见
     * [[InjectionChannel.dedupKey]]）。缺省 false = 改前行为逐字不变（Mail / skill /
     * ask 等族的同文两次是两次合法投递，不得被呈现层吞掉）。只有外部事件可见化
     * 四站点（AgentIdle / AgentFinishTurn / AgentProcessing ×2）置 true。
     */
    dedup: Boolean = false,
    /**
     * **ask 会话的 Mail 续聊地址**（ask-mail 批 2026-11-16）：ask handoff 注入行
     * （source="ask"）携带的 `ask:<会话id>` 形态字符串——随注入帧（WS
     * `askAddress` 键）与 `.ui.json` 行**同源落盘** ⇒ live 渲染与历史恢复在该泡
     * 标签行渲染同一枚**可复制**地址 chip（引擎字段是唯一真源，面板零推导）。
     * 缺席即不落键 ⇒ 非 ask 行与旧行字节形态逐字不变（intake/header 先例同款
     * 条件编码）。
     */
    askAddress: Option[String] = None
  )(using ctx: ActorContext[AgentCommand]): IO[Unit] =
    // 自带显示面的入站腿（飞书/微信重复气泡批 2026-11-19）：该腿已自己落显示行 + 广播
    // （见 [[SelfDisplayingInboundSources]]）⇒ 本门零动作，否则同一条入站会有两个气泡、
    // 两行 `.ui.json`，且第二行是把模型面 payload（含来源块 marker）当正文渲染。
    // 注意：本门**只**削呈现面——模型面的 ExternalEvent 注入与 `Message.source` 不受影响。
    if SelfDisplayingInboundSources.contains(source) then IO.unit
    else
      sessionId.fold(IO.unit) { sid =>
        // 气泡四段式统一批（2026-09-15，作者 12:33 令）：**唯一格式化调用点**——
        // `NotificationHeader.header` 是全仓唯一的 header 组装实现（引擎单一来源），
        // 覆盖 `BackendNamedSources` 全部源（含 CHAIN/NODE/MAIL）。产出的 header 同时
        // 进 WS 帧（前端逐字渲染，禁二次拼接）与落盘（.ui.json 历史行同源 ⇒ live 与
        // 历史恢复逐字节一致）。
        //   PROJECT 段落回链：① `project`（构造点 = 发送方所属项目）→ ②
        //   `sessionProject`（接收会话所属项目）→ ③ `NotificationHeader.RootProject`
        //   （跨 root 直投 / 根域）。三级都取不到的场合不存在（③ 恒有值）。
        //   词表外的 source（在飞批新增源，如 device-mail 批的 deviceMail）⇒ None ⇒
        //   **帧不带 header 键**，前端回落既有 `injectedSourceLabel`（逐字节不变）。
        val headerOpt =
          NotificationHeader.header(
            source,
            intake,
            project.orElse(sessionProject).orElse(Some(NotificationHeader.RootProject)),
            sender,
            senderTeam,
            eventType
          )
        // 外部注入统一通道批（2026-11-05）：帧组装本身也**不再是本点的事**——
        // `InjectionChannel.frame` 逐 keys 复刻本点改前的帧形态（type/text/injected/
        // source/sessionId + 可选段），本点只保留**本腿特有的**一枚可选键
        // `waitingForBatch`（issue #31 Fix C，UiMessage.User 无此字段）作为 extra 透传。
        val extra = if waitingForBatch then JsonObject("waitingForBatch" -> true.asJson) else JsonObject.empty
        // bluebubble 批（2026-09-12）：注入行的落盘**在唯一发射点收口**。
        // 本方法是全仓唯一的 injected user 帧发射点（grep `"injected" -> true` 单命中），
        // 故它也是这条 .ui.json 记录的唯一写者——此前落盘依赖 WS 录制层
        // （`WebSocketRoutes#makeRecordingWsSend` 的 `user` 分支按帧内 nodeSessionId 嗅探），
        // 而**启动挂载**的项目 engine.wsSendFn = 裸 `wsHub.broadcast`（非录制 send，
        // GatewayMain.startupMount）⇒ 分发器/节点会话的注入气泡只在 live 广播里存在、
        // 永不落盘 ⇒ 会话抽屉/行内视图「看不到蓝气泡」（作者 2026-09-12 19:42 现象）。
        // 此处 `sid` 恒 = 发射者自身会话（= 帧内 `sessionId`，与既有 WS 路由目标
        // 一致：routeWsSend/routeSubagentWsSend 只在缺省时改写 sessionId，而本帧
        // 必带自身 sid；二者重合使落盘目标与前端 live 路由目标严格同源）。
        // 落盘判据与旧录制层逐字保持（`text.nonEmpty && injected` ⇒ 空文本注入
        // 只广播不落盘），写入顺序也保持「先落盘、后广播」单链（同一条 forkTurn
        // 内串行，避免两条 fiber 竞争导致 .ui.json 行序与旧读法不一致）。
        // bluebubble 批的这条 UI 行现在**一次构造、两处使用**（本会话落盘 + 子代理收件
        // 镜像）：本会话落盘用**原实例**（root 自身那份行零改动）；镜像腿传同一实例，
        // 由 [[InjectedInboxMirror.mirror]] 在唯一写点落**标记副本**（裁定 A 2026-12-01：
        // 副本只多 mirrorOf/mirror 两枚标记键，其余字段同源逐字不变——旧「逐字节同形
        // 裸副本」契约随裁定退役，镜像行必须可辨）。
        val injectedUiRow = UiMessage.User(
          text,
          Nil,
          injected = true,
          timestamp = System.currentTimeMillis(),
          source = Some(source),
          eventType = eventType,
          sender = sender,
          senderTeam = senderTeam,
          delivery = delivery,
          // 与帧同源（同一批名字）：历史恢复路径靠这条落盘字段重建标签。
          intake = intake,
          // 气泡四段式统一批（2026-09-15）：**已渲染 header 随行落盘**——
          // 历史恢复路径逐字渲染同一串（引擎单一来源；前端不再二次拼接）。
          // 词表外 source ⇒ None ⇒ 不落键（旧读法逐字不变，前端走旧回落）。
          header = headerOpt,
          // file-diff → 委托结果行（bug #58 修）：与 WS 帧**同一实例**同源落盘
          // （live 与历史恢复逐字同构；缺席 ⇒ 不落键，旧行逐字不变）。
          fileChanges = fileChanges,
          // ask-mail 批（2026-11-16）：ask 会话的 Mail 续聊地址同源落盘
          // （缺席 ⇒ 不落键，非 ask 行逐字不变）。
          askAddress = askAddress
        )
        // 外部注入统一通道批（2026-11-05）：落盘 + 广播两腿改走**唯一投递入口**
        // [[InjectionChannel.deliver]]（去重闸 → 落盘 → 广播）。改前本点自带一份手写
        // 落盘 + 一份手拼帧，调度器另有第三份（ScheduledTaskActor 两条腿）⇒ 三份实现
        // 各自漂移就是作者报障「外部注入看不到」的结构性来源。生效去重 = 由调用点
        // 显式表态的 `dedup` 参数（外部事件可见化四站点置 true；Mail/skill 等族保持
        // 改前逐字行为）。
        val deliver =
          InjectionChannel.deliver(
            resources.sessionStore,
            wsSend,
            sid,
            injectedUiRow,
            extra = extra,
            dedup = dedup
          )
        // 子代理收件（卡08 裁点 2，作者 2026-09-20 07:33 批「建」；缺省关＋标记副本 =
        // Mail 根收件串显修复批裁定 A 2026-12-01）：**投递侧增量**。
        // 本点是全仓唯一的 injected user 行写者（上方 bluebubble 批注释）⇒ 11 处
        // `emitInjectedUserEvent` 调用点的镜像扩展**在此单点收口**（逐处复制 11 份
        // 同款镜像腿会造出 11 份会漂移的副本，违反本仓「单一来源」纪律）：11 处调用点
        // 的全部差异只在**传入字段**，镜像判据只吃 `sid`/`source`/行本身，故单点等价覆盖。
        // 路由与边界（白名单族 / parent 链 / 前缀族 / 开关缺省关 / 只落流不投 agent /
        // 零 WS 帧 / 镜像行带根收件镜像标记副本）全在 [[InjectedInboxMirror]] 内
        // （唯一来源）。空文本与落盘腿同判据（只广播不落盘 ⇒ 零镜像行）。位置刻意在
        // `wsSend` **之后**：live 帧时序与改前逐字一致。
        val inboxMirror =
          if text.nonEmpty then
            resources.agentRegistry.get
              .flatMap(reg =>
                InjectedInboxMirror.mirror(
                  reg.iterator.map((s, rec) => (s, rec.rootSessionId)).toList,
                  sid,
                  source,
                  injectedUiRow,
                  (target, row) => resources.sessionStore.appendUiMessages(target, List(row))
                )
              )
              .handleErrorWith(e => logger.warn(s"injected inbox mirror failed: ${e.getMessage}"))
              .void
          else IO.unit
        ctx.forkTurn(deliver.flatMap {
          case InjectionChannel.Outcome.Collapsed => IO.unit
          case InjectionChannel.Outcome.Failed(true, _) => IO.unit
          case _ => inboxMirror
        })
      }

  def apply(
    agentDef: AgentDef,
    resources: SharedResources,
    wsSend: io.circe.Json => IO[Unit],
    depth: Int,
    parentRef: Option[ActorRef[AgentCommand]] = None,
    sessionId: Option[String] = None,
    sessionName: Option[String] = None,
    initialMessages: List[Message] = Nil,
    readTracker: Option[nebflow.shared.ReadTracker] = None,
    fileHistory: Option[nebflow.shared.FileHistory] = None,
    contextWindow: Int = Defaults.ContextWindow,
    projectRoot: Option[String] = None,
    rulesMd: Option[String] = None,
    agentsMd: Option[String] = None,
    folderId: Option[String] = None,
    safetyMode: String = "confirm-edits",
    gitBranch: Option[String] = None,
    expectsMail: Boolean = false,
    /**
     * P2: permission-policy bucket (inheritance anchor). Explicitly passed at
     * every spawn site (Root=itself, Team=parent root session, Flow/Ephemeral=
     * itself, Delegate=resolved caller root). Falls back to sessionId so legacy
     * spawn sites still get a sane bucket (P1 best-effort behavior).
     */
    rootSessionId: String = "",
    /** D11 交互豁免：freezeExempt 会话不参与冻结。 */
    freezeExempt: Boolean = false,
    /** #406: one-shot FlowExecute node — leaf tools stripped (see SessionContext.isFlowNode). */
    isFlowNode: Boolean = false,
    /** 轨道二 #5: 节点 userFacing 白名单声明（详见 SessionContext.userFacingNode）。 */
    userFacingNode: Boolean = false,
    /**
     * Project 任务板身份（TaskBoard 批 2，详见 SessionContext.flowNodeId/isDispatcher/
     * projectName）：NodeEngine 置 flowNodeId+projectName，ProjectActor 置
     * isDispatcher+projectName；经 AgentCore 透传 ToolContext。默认空=非项目会话。
     */
    flowNodeId: Option[String] = None,
    isDispatcher: Boolean = false,
    ruleKind: nebflow.actor.AgentKind = nebflow.actor.AgentKind.Delegate,
    /**
     * 节点角色（nrloop 一期 2026-09-12；设计 §3.2 + B1 透传链）：NodeDef.role 随
     * spawn 注入（NodeEngine 节点/loop 会话），经 AgentCore 透传
     * ToolContext.flowNodeRole——终态协议角色分支（ProtocolFootnote）
     * 的来源。默认 None = 非项目会话/旧路径（判据回落 NodeRoles.Task）。
     */
    flowNodeRole: Option[String] = None,
    projectName: Option[String] = None,
    /**
     * **Task attribution fingerprint** (taskunify batch 2026-09-24, ruling e①): the task
     * id this session is attributed to (a dispatcher = the task it was created to serve; a
     * project node = the task recorded as its origin). Injected at NodeEngine / ProjectActor
     * spawn -> passed through AgentCore into `ToolContext.taskId` -- the only source of
     * `TaskInfo`'s zero-parameter attribution resolution (engine-side identity, never a
     * client parameter). Default None = no attribution (pre-existing nodes / the Nebula
     * root / team / dual-track flow / direct REST calls).
     */
    taskId: Option[String] = None,
    /**
     * D6 批 F1（G9 路径 a）：节点人类可读名随 spawn 注入——AskUser payload
     * nodeName 字段来源。详见 SessionContext.flowNodeName。
     */
    flowNodeName: Option[String] = None,
    /**
     * 链级抽象 P2（20260910 spec §9.2 项 2）：节点所属链 id spawn 时刻快照
     * （NodeEngine 注入，None = 无链/非项目会话）。详见 SessionContext.flowChainId。
     */
    flowChainId: Option[String] = None,
    /**
     * 阶段 2a 沙箱（§A.6）：project 节点/分发器 spawn 置 true——AgentCore 据此
     * 从 projectRoot 派生 ToolContext.sandbox。默认 false=旧行为（双轨豁免面）。
     */
    sandboxEnabled: Boolean = false,
    /**
     * 显式沙箱根（2026-09-05 21:05 作者裁定——worktree 节点继承项目沙箱）：
     * NodeEngine 传项目工作区根，沙箱 root 不再收窄到 worktree 目录自身。None =
     * 沿用 projectRoot 推导（旧行为）。
     */
    sandboxRoot: Option[String] = None,
    /**
     * **会话初始 cwd**（B5 缺口② · 作者 2026-09-17 M-1 裁定，选项①）：NodeEngine
     * 两个 spawn 点传座椅路径（worktree 节点 ⇒ `<ws>/.nebflow/worktrees/<name>`）。
     * 围栏面（sandboxRoot）不动；座椅缺失 ⇒ 该会话 Bash 显式失败（fail-closed）。
     * 非项目轨不传 ⇒ None ⇒ 旧行为逐字节不变。详见 SessionContext.sessionCwd。
     */
    sessionCwd: Option[String] = None,
    /**
     * 项目会话信号（沙箱拆围栏批 S1/R8 解耦）：project 节点 / 分发器 spawn 置
     * true（NodeEngine ×2 + ProjectActor ×1），AGENTS.md 注入判据据此置位——
     * 不再挂在沙箱总闸上。默认 false = WS 根会话/双轨面不注入（旧行为不变）。
     */
    projectSession: Boolean = false,
    /**
     * ctxthresh 批（2026-09-15 方案 A）：会话级压缩阈值比例覆盖（root 会话专属）。
     * 🔴 唯一注入点 = `WebSocketRoutes.doSpawnRootAgent`（depth=0）；非 root spawn
     * 一律不传 ⇒ None ⇒ 走现值函数（口径③ / §5.3 静态泄漏判据）。
     */
    compactThresholdRatio: Option[Double] = None,
    /**
     * 会话默认设备（跨设备项目挂载批 2026-10-25）：设备项目的节点/loop/分发器
     * 会话注入 origin 设备，经 AgentCore 透传 ToolContext.sessionDevice——Bash/
     * Read/Write/Edit/Glob/Grep 未显式带 device 时默认路由到该设备（引擎侧身份，
     * 不信客户端参数）。None = 本机项目/非项目轨（现状零变化）。
     */
    sessionDevice: Option[String] = None,
    /**
     * 会话默认设备的 workspace（设备本盘绝对路径）：Bash 设备腿下发时注入为对端
     * 会话初始 cwd。详见 SessionContext.sessionDeviceWorkspace。
     */
    sessionDeviceWorkspace: Option[String] = None,
    /**
     * **项目绑定**（delegate 项目绑定 + S1 批）：可信的「项目 × 设备 × 该设备上的项目根」，
     * 由 Delegate 派发腿构造 ∈ 引擎侧身份。None = 无绑定（节点轨/根会话，行为不变）。
     * 详见 SessionContext.projectBinding。
     */
    projectBinding: Option[nebflow.shared.project.ProjectBinding] = None,
    /** 派发时刻钉定的模型链快照（provider-concurrency 批）。None = 不钉（既有行为）。唯一写入点 = SharedResources.spawnAgentActor。 */
    providerChainPin: Option[nebflow.llm.PinnedChain] = None,
    /** Explicit protected recovery restores the verified checkpoint execution state. */
    initialState: Option[AgentState] = None,
    /** Explicit protected recovery continues at the next legal turn boundary. */
    continueOnSpawn: Boolean = false
  ): Behavior[AgentCommand] =
    Behaviors.setup { ctx =>
      val effectiveRootSessionId =
        if rootSessionId.nonEmpty then rootSessionId else sessionId.getOrElse("")
      logAgentEvent(
        agentDef,
        depth,
        sessionId,
        sessionName,
        "spawn",
        s"parent=${parentRef.map(_.path.name).getOrElse("-")} msgs=${initialMessages.size}"
      )(using ctx)
      // F2 (2026-08-30): replay persisted injection queues. Sent to self
      // BEFORE any external delivery can enqueue — Pekko mailbox ordering
      // guarantees this message is processed first, so a recovered entry is
      // never re-ordered after a fresh enqueue.
      // NOTE: `ctx.self !` returns IO[Unit] — a bare statement would be
      // built-not-run (2026-08-30 probe: setup-time self-send silently
      // dropped), so it MUST be sequenced into the factory's IO.
      (sessionId match
        case Some(sid) if sid.nonEmpty =>
          resources.sessionStore
            .getSessionMeta(sid)
            .map(
              _.flatMap(_.sessionKind).exists(k => k.trim.equalsIgnoreCase("temp") || k.trim.equalsIgnoreCase("bot"))
            )
        case _ => IO.pure(false)
      ).flatMap { isTempOrBotSession =>
        (if sessionId.exists(resources.protectedExecutions.contains) then IO.unit
         else ctx.self ! AgentCommand.RecoverPersistedQueues) *>
          // 乒乓压缩重启恢复自投（主会话无感上下文压缩一期，2026-10-09 spec §E-7/8）：
          // phase=compacting → 作废重触发；phase=s-ready → S 续用换入（幂等闸防重换）。
          // 仅根会话非 no-op（recoverAtIdle 内含 RootAgentIdentity 谓词闸，此处
          // 同谓词预筛避免无谓 IO）；邮箱序保证先于任何外部投递处理。
          (if !isTempOrBotSession && RootAgentIdentity.isRootAgent(Some(agentDef), depth) then
             ctx.self ! AgentCommand.PingpongRecover
           else IO.unit) *>
          (if continueOnSpawn && sessionId.exists(resources.protectedExecutions.contains) then
             ctx.self ! AgentCommand.ContinueProtectedRun
           else IO.unit) *>
          // child-report 残槽收口（checkpoint-restart 批 2026-11-21）：**同一 sessionId
          // 换 actor 实例续跑**时（flow 层 retryable 失败 → FlowDagExecutor 恢复消息后
          // 派生新 actor；BackoffSupervisor respawn 同形），上一个实例被取消的 turn 若已
          // 消费过 open 槽就再没人会写报告 ⇒ 槽永久 open ⇒ 本实例首个 turn 的
          // `ChildReportJournal.beginRequest` 的 require（"open request must be
          // recovered before allocation"）把它直接打回 idle（实测日志：spawn 后
          // turn=1 立刻 `Actor error: requirement failed: open request must be
          // recovered before allocation`，FlowNodeSupervisionSpec P2-1/P1-backoff 120s 超时）。
          // 判据 = `initialMessages` 非空（恢复续跑；全新派发无残槽）；收口实现单点 =
          // [[ChildReportJournal.closeAllOpenAsNoReport]]（与 RestartAgent 腿同一幂等口径）。
          (if initialMessages.nonEmpty then
             sessionId match
               case Some(sid) if sid.nonEmpty =>
                 IO.blocking {
                   val journal = ChildReportJournal.open(
                     (nebflow.shared.PathUtil.dataRoot / "child-report-journal").toNIO,
                     sid
                   )
                   val closed = journal.closeAllOpenAsNoReport()
                   if closed.nonEmpty then
                     logger.info(
                       s"child-report: closed ${closed.size} orphan open slot(s) on respawn for $sid: ${closed.mkString(",")}"
                     )
                 }.handleErrorWith(e =>
                   logger.warn(s"child-report orphan open-slot close on respawn failed for $sid: ${e.getMessage}")
                 )
               case _ => IO.unit
           else IO.unit) *>
          IO.pure(
            idle(
              agentDef,
              resources,
              depth,
              parentRef, {
                val base = AgentState(
                  messages = initialMessages,
                  status = AgentStatus.Idle,
                  depth = depth,
                  sessionId = sessionId,
                  sessionName = sessionName,
                  pendingCompaction = None,
                  latestUsage = None,
                  pendingAskUser = None,
                  pendingPermission = None,
                  wsSend = json => wsSend(stampSourceIdentity(json, agentDef, depth, isTempOrBotSession)),
                  readTracker = readTracker,
                  fileHistory = fileHistory,
                  contextWindow = contextWindow,
                  projectRoot = projectRoot,
                  rulesMd = rulesMd,
                  agentsMd = agentsMd,
                  folderId = folderId,
                  safetyMode = safetyMode,
                  gitBranch = gitBranch,
                  expectsMail = expectsMail,
                  rootSessionId = effectiveRootSessionId,
                  freezeExempt = freezeExempt,
                  isFlowNode = isFlowNode,
                  userFacingNode = userFacingNode,
                  flowNodeId = flowNodeId,
                  isDispatcher = isDispatcher,
                  ruleKind = ruleKind,
                  flowNodeRole = flowNodeRole,
                  projectName = projectName,
                  taskId = taskId,
                  flowNodeName = flowNodeName,
                  flowChainId = flowChainId,
                  sandboxEnabled = sandboxEnabled,
                  sandboxRoot = sandboxRoot,
                  sessionCwd = sessionCwd,
                  projectSession = projectSession,
                  compactThresholdRatio = compactThresholdRatio,
                  sessionDevice = sessionDevice,
                  sessionDeviceWorkspace = sessionDeviceWorkspace,
                  projectBinding = projectBinding,
                  providerChainPin = providerChainPin
                )
                initialState match
                  case Some(restored) =>
                    base.copy(
                      execution = restored.execution,
                      loopTurnKey = restored.loopTurnKey,
                      loopCounters = restored.loopCounters,
                      pingpong = restored.pingpong,
                      pilogicLedger = restored.pilogicLedger,
                      cachedSystemStable = None,
                      stableSnapshot = None
                    )
                  case None => base
              }
            )(using ctx)
          )
      }
    }

  private def buildHookContext(state: AgentState): nebflow.core.hooks.HookContext =
    nebflow.core.hooks.HookContext(
      sessionId = state.sessionId,
      projectRoot = state.projectRoot.getOrElse(""),
      cwd = state.projectRoot.getOrElse("")
    )

  private[agent] def fireLifecycleStopHooks(resources: SharedResources, state: AgentState)(using
    ctx: ActorContext[AgentCommand]
  ): IO[Unit] =
    // P0-2（spec §2.5）：会话终态清空 MCP 审批卡的 scope=session 放行记忆 ——
    // 「不落盘 + 会话终态失效 ⇒ 零跨会话残留」。**放在 depth 判据之外**：子代理会话
    // （depth>0）的放行记忆同样必须随其终态释放（否则 map 只增不减）。
    // 只清本会话键（`SessionApprovals.clear(sessionId)` 幂等）。
    // cu-write-gate 批（2026-12-02）：写类熔断计数同点清空（零跨会话残留，幂等）。
    val clearMcpSessionApprovals =
      IO.delay {
        nebflow.core.SessionApprovals.clear(state.sessionId.getOrElse(""))
        nebflow.core.desktop.DesktopWriteGate.DesktopWriteBreaker.clear(state.sessionId.getOrElse(""))
        nebflow.core.desktop.DesktopWriteGate.AllowAll.disableSession(state.sessionId.getOrElse(""))
        state.sessionId.foreach(nebflow.core.plugin.SessionPluginGrants.closeSession)
      }.handleErrorWith(_ => IO.unit)
    if state.depth == 0 then
      val hookCtx = buildHookContext(state)
      clearMcpSessionApprovals *>
        ctx.forkTurn(resources.hookEngine.onStop(hookCtx) *> resources.hookEngine.onSessionEnd(hookCtx))
    else clearMcpSessionApprovals

  end fireLifecycleStopHooks

  /**
   * #391 机制 E：restart/Stop 联动——杀该 session 全部 shell 进程树（前台 +
   * 后台 runProcess 注册的 OS 进程）+ 注销 BgTaskRegistry + WS cancelled 通知。
   *
   * B9 残留根因链修复：AgentControl restart → Stop → cancelCurrentTurn 只取消
   * turn fiber（cats-effect Fiber），shell.scala 全程 IO.blocking 取消不中断线程，
   * bracket release 的 killProcessTree 永不执行 → bash/Chrome/helpers 进程树残留
   * 需手动 pkill。killSessionProcesses 直接杀注册的进程树，断掉这条链。
   * 不碰：其他 session 的进程、JVM 自身（ProcessTree 只操作注册的 ProcessHandle）。
   */
  private[agent] def killSessionShellProcesses(state: AgentState): IO[Unit] =
    // 抽公共收殓函数（孤儿后台任务收割 D1）：杀进程树 + 注销 BgTaskRegistry +
    // WS cancelled 帧三件事合一，与 NodeEngine 终态出口共用（去重）。
    BgTaskRegistry.reclaimSession(state.sessionId, state.wsSend, state.rootSessionId)

  /**
   * 归属命名批（2026-11-05 作者令「问题卡片要显示 delegate / node 的名字」）：
   * askUser 载荷 `ownerName` 的**解析单点**（纯函数，lookup 可注入 ⇒ 面 spec 可钉）。
   *
   *   · delegate 会话本人提问 ⇒ 自己的批次短名（`lookup(自身 sessionId)`）；
   *   · 节点会话提问 ⇒ 委托它的 delegate（节点会话 `rootSessionId` 即该 delegate——
   *     NodeEngine 自根，见 `DelegateFlowHosts.mount`）；
   *   · Nebula 自问 / 项目分发器（`dispatcher-*` 非 delegate 会话）/ 无名旧记录 ⇒ None
   *     （载荷零键 ⇒ 前端回落项目名，零空白零 `undefined`）。
   *
   * `lookup` 缺省 = `DelegateRegistry.ownerNameOf`（与后台任务归属批同源同判据，
   * 不新造名字读面）。
   */
  private[agent] def askOwnerNameOf(
    sessionId: Option[String],
    rootSessionId: String,
    lookup: Option[String] => Option[String] = nebflow.core.delegate.DelegateRegistry.ownerNameOf
  ): Option[String] =
    lookup(sessionId)
      .orElse(lookup(Option(rootSessionId).filter(_.nonEmpty)))
      .map(_.trim)
      .filter(_.nonEmpty)

  /**
   * Build the "askUser" WS payload for the frontend. When the question comes
   * from a sub-agent (ForwardAskUser), agentName is set to the source agent
   * for attribution and sourceAgent/sourceSession carry the origin info.
   * Pure — `private[agent]` so the #380 passthrough contract (canvas/preview
   * emitted only when present, byte-identical otherwise) is unit-covered.
   * D6 批 F1（G9）：project/nodeName 来源标注字段——仅在项目上下文（项目节点
   * 或分发器会话）时携带，缺省 payload 与恢复前字节一致（AskUserBuildJsonSpec
   * V11b 防线同款纪律）。
   */
  /**
   * 内核会话判定（单一判据）：会话 id 前缀 `delegate-kernel-`（与 R10 审计行的
   * 事后过滤口径、`SessionStore.DelegateId` 命名同源）。
   */
  private[agent] def isKernelSession(sessionId: String): Boolean =
    sessionId.startsWith("delegate-kernel-")

  /**
   * U3（作者裁定 2026-09-11：自定义答「显示 subagent-任务」，否决裸 `kernel`）：
   * 内核 ask 的来源标注 = `subagent · <任务摘要>`——一眼看出「这是子代理在问」，
   * 并带上它正在做的那个任务，使多张卡可区分。摘要来源 = 调用方传入的
   * `description`（= 会话语义名 `state.sessionName`；缺省回落到会话 id 尾段），
   * 上限 24 字符（不把整段任务文本灌进标签）。
   *
   * 落点仍是**来源标注的回落分支**：payload 的 `agentName` 字段即前端 badge 的
   * 回落来源（`askPending.js:38-41` / `chat.js:2033`）⇒ 纯后端注入标签文本，
   * **零 web/ 改动**（读 `askPending.js:35-41` + `main.js:1297-1333` 确认：
   * `project` 缺省时标签 = `msg.agentName` 原样渲染）。
   */
  private[agent] def subagentAskLabel(sessionName: Option[String], sessionId: String): String =
    val raw = sessionName.map(_.trim).filter(_.nonEmpty).getOrElse {
      // 无 description：退回会话 id 尾段（可辨识，且不编造任务语义）
      sessionId.split('-').lastOption.filter(_.nonEmpty).getOrElse("task")
    }
    val summary = if raw.length > 24 then raw.take(23) + "…" else raw
    s"subagent · $summary"

  private[agent] def buildAskUserJson(
    sessionId: Option[String],
    agentName: String,
    items: List[AskItem],
    sourceAgent: Option[String] = None,
    sourceSession: Option[String] = None,
    project: Option[String] = None,
    nodeName: Option[String] = None,
    /**
     * 归属实体名（归属命名批 2026-11-05 作者令「问题卡片要显示 delegate / node 的
     * 名字，不再只显示项目名」）：发起会话所属 **delegate 批次短名**
     * （`DelegateRegistry.Record.name`，解析单点 = `DelegateRegistry.ownerNameOf`，
     * 与后台任务归属批 `ownerName` 同源同判据）。三段取值：
     *   · delegate 会话本人提问 ⇒ 自己的批次名（`ownerNameOf(自己的 sessionId)`）；
     *   · 项目/委托节点提问 ⇒ 所属 delegate（节点会话的 `rootSessionId` 即委托它的
     *     delegate——NodeEngine 自根，见 `DelegateFlowHosts.mount`）；
     *   · Nebula 自问 / 项目分发器 / 无名旧记录 ⇒ None（**缺省不落键**，前端回落
     *     项目名——零空白、零 `undefined`）。
     * 缺席即不落键 ⇒ 非 delegate 载荷与既有形态**逐字节相等**（V11b 字节契约同款）。
     */
    ownerName: Option[String] = None,
    /**
     * 附件引用（本批：AskUser 顶层可选参数 `attachments`）。与 `canvas`（下方
     * `:899`）同款纪律 = **仅在场发**：为空时**不落键** ⇒ 缺席载荷与既有形态
     * **逐字节相等**（`AskUserBuildJsonSpec` 的字节契约不受影响）。
     */
    attachments: List[String] = Nil
  ): Json =
    val fields = scala.collection.mutable.ListBuffer(
      "type" -> "askUser".asJson,
      "sessionId" -> sessionId.asJson,
      "agentName" -> agentName.asJson
    )
    sourceAgent.foreach(sa => fields += "sourceAgent" -> sa.asJson)
    sourceSession.foreach(ss => fields += "sourceSession" -> ss.asJson)
    project.foreach(p => fields += "project" -> p.asJson)
    nodeName.foreach(nn => fields += "nodeName" -> nn.asJson)
    // 归属命名批：发起实体自身名（delegate 批次短名）——只在场发，空串视同缺席。
    ownerName.map(_.trim).filter(_.nonEmpty).foreach(on => fields += "ownerName" -> on.asJson)
    // attachments emitted only when non-empty — pre-attachment payloads stay byte-identical
    if attachments.nonEmpty then fields += "attachments" -> attachments.asJson
    fields += "items" -> Json.fromValues(items.map { item =>
      val base = scala.collection.mutable.ListBuffer(
        "question" -> item.question.asJson,
        "options" -> Json.fromValues(item.options.map { opt =>
          val optFields = scala.collection.mutable.ListBuffer("label" -> opt.label.asJson)
          opt.description.foreach(d => optFields += "description" -> d.asJson)
          // preview emitted only when present — pre-#380 option payloads stay byte-identical
          opt.preview.foreach { pv =>
            val pvFields = scala.collection.mutable.ListBuffer("type" -> pv.`type`.asJson)
            pv.colors.foreach(cs => pvFields += "colors" -> cs.asJson)
            pv.src.foreach(s => pvFields += "src" -> s.asJson)
            // askuser-media 批 2026-11-18：两个新键**只在场发**（`poster` / `items`）
            // —— swatch / 单图 / 无预览的旧载荷逐字节不变（`AskUserBuildJsonSpec`
            // 字节契约 V11a–V11c 不受影响）。`items` 走**与消息面媒体件同形**的
            // 字段名（kind/src/poster/name/path），前端直接喂叠卡组件。
            pv.poster.foreach(p => pvFields += "poster" -> p.asJson)
            pv.items.filter(_.nonEmpty).foreach { list =>
              pvFields += "items" -> Json.fromValues(list.map { m =>
                val mf = scala.collection.mutable.ListBuffer("kind" -> m.kind.asJson)
                m.src.foreach(s => mf += "src" -> s.asJson)
                m.poster.foreach(p => mf += "poster" -> p.asJson)
                m.name.foreach(n => mf += "name" -> n.asJson)
                m.path.foreach(p => mf += "path" -> p.asJson)
                Json.obj(mf.toList*)
              })
            }
            optFields += "preview" -> Json.obj(pvFields.toList*)
          }
          Json.obj(optFields.toList*)
        }),
        "allowOther" -> item.allowOther.asJson
      )
      item.merge.foreach(m => base += "merge" -> m)
      item.id.foreach(id => base += "id" -> id.asJson)
      item.dependsOn.foreach { dep =>
        base += "dependsOn" -> Json.obj("ref" -> dep.ref.asJson, "equals" -> dep.equals.asJson)
      }
      // multiple is emitted only when true — every pre-multiple payload stays byte-identical
      if item.multiple then base += "multiple" -> true.asJson
      // canvas emitted only when present — pre-#380 question payloads stay byte-identical
      item.canvas.foreach(c => base += "canvas" -> c.asJson)
      // dirPicker emitted only when true — pre-workspace-picker payloads stay byte-identical
      // (2026-09-05 作者裁定：工作区选择卡；前端据此渲染「选择工作区」应用内目录浏览器大目标)
      if item.dirPicker then base += "dirPicker" -> true.asJson
      // freeInput emitted only when false — payloads that omit it (or carry the default
      // true) stay byte-identical (2026-09-17 作者裁定 ②-7：dirPicker 卡显式置 false，
      // 前端据此不渲染自由输入 textarea / 不恢复草稿)
      if !item.freeInput then base += "freeInput" -> false.asJson
      // secret 型题（本批，规格 §1/§4.3）：四个新键**只在场发**——secret=false 的
      // 题（含全部历史载荷）逐字节不变（AskUserBuildJsonSpec 字节契约延续）。载荷里
      // 只有「这是一道密码题 + 落盘名/一次性参数」这些**元数据**：值走
      // secretSlots 专用 WS 键，永远不进 items/answers/载荷任何字段。
      if item.secret then
        base += "secret" -> true.asJson
        item.secretName.foreach(n => base += "secretName" -> n.asJson)
        if item.ephemeral then
          base += "ephemeral" -> true.asJson
          item.ttlSec.foreach(t => base += "ttlSec" -> t.asJson)
        // 可查询批（2026-11-18）：说明与关键词标签只在场发——没有它们的历史
        // 载荷逐字节不变（与上面四个键同一条「只在场发」纪律）。两者都是
        // 元数据（这个凭据干什么用），与值无关。
        item.secretDescription.foreach(d => base += "secretDescription" -> d.asJson)
        if item.secretTags.nonEmpty then base += "secretTags" -> item.secretTags.asJson
      Json.obj(base.toList*)
    })
    Json.obj(fields.toList*)
  end buildAskUserJson

  /**
   * 多 AskUser 并发批（#250 第②项，2026-09-13 作者裁定「6 项全补」）：
   * turn 被用户 Interrupt 后，回收本会话仍挂在 InteractionHub 的 pending 槽。
   *
   * 改前现象（代码判据）：`AgentCommand.Interrupt` 的 processing 分支只做
   * `cancelCurrentTurn` + `emitStream(Interrupted)` + registry 回 `Idle`
   * （本文件 Interrupt 分支），**不触发** `CleanupForSession`；而全仓
   * `CleanupForSession` 只有 2 个调用点（`NodeEngine` 节点 cancel/abandon/死会话回收、
   * `BackoffSupervisor` 子代理终态）——**root 会话没有清理入口**。后果：turn 没了、
   * 等待方（工具里的 `.?`）已死，但 hub 槽位与前端卡片仍然挂着；用户点它 =
   * 对一个没有听众的动作作答（`InteractionHub.handleAnswered` 里 `replyTo` 早已
   * 无人接收），且 R1 起等待无超时 ⇒ 卡片是永久僵尸。
   *
   * 语义边界：中断 = 该 turn 的**全部**人类等待一起作废 —— AskUser 卡与权限卡
   * 共用同一个槽容器（`InteractionHub` 的 `pending` Map，两种 kind），故按
   * `sourceSession` 批量回收正是既有 `CleanupForSession` 语义；`reason =
   * "turn-interrupted"` 让前端把卡片文案从「来源已关闭」改成中断文案。
   * （相邻但**不同**的 Exit —— `ResetSession` / `Retry` / `Stop` —— 本批按
   * 「禁扩面」只登记不修，见报告「邻接问题登记」。）
   *
   * 无静默路径核证：hub 未装配（早期 boot / 测试）时**无槽可清**——请求在
   * `AskUser` 分支（本文件）与权限分支（`AgentCore.sendPermissionRequest`）就已
   * WARN 丢弃；此处仍打一行 info 供归因，绝不静默吞掉一次中断清理意图。
   *
   * ask-death-exit 批（2026-10-28，作者报障「黄色问题胶囊无问题仍显示计数」排查
   * 面①）：本助手升格为**全部死亡出口的单一收口点** —— `reason` 参数化（原
   * 字面量 "turn-interrupted" 为缺省值，Interrupt 调用点零改动）。原批按
   * 「禁扩面」只登记不修的三个邻接 Exit —— `Stop` / `Retry` / `ResetSession`
   * （+ `RestartAgent`）—— 现各态 case 统一接入本助手：turn 的等待方已死，
   * hub 槽位与前端卡片/待答徽标必须随死亡收口（幂等：hub 侧按 sourceSession
   * 过滤，零命中 = 无操作）。reason 语义（前端 main.js 映射）：
   *   - "turn-interrupted" → 中断文案（Interrupt / Retry 同款：turn 没了）；
   *   - "source-stopped"   → 来源已关闭（Stop / deferred-stop 兑现点）；
   *   - "session-reset"    → 来源已关闭（ResetSession /clear）；
   *   - "agent-restarted"  → 来源已关闭（RestartAgent supervisor 重启）。
   * 未知 reason 在前端回落「已取消」文案，兼容矩阵不破。
   */
  private[agent] def closePendingInteractionsForInterruptedTurn(
    resources: SharedResources,
    sessionId: String,
    reason: String = "turn-interrupted"
  ): IO[Unit] =
    if sessionId.isEmpty then IO.unit
    else
      resources.interactionHubRef.get.flatMap {
        case Some(hub) =>
          logger.info(
            s"Interrupt: closing pending interaction slots for session=$sessionId reason=$reason"
          )
          (hub ! InteractionHubCommand.CleanupForSession(sessionId, reason = reason)).void
        case None =>
          logger.info(
            s"Interrupt: no InteractionHub spawned — nothing to clean for session=$sessionId " +
              "(no hub slot can exist without the hub)"
          )
      }

  // ============================================================
  // Idle state
  // ============================================================

  // idle 态已整体迁至 agent/AgentIdle.scala(行为保持重构,2026-09-25):idle
  // 行为及其唯一消费的注入判源助手 inferInjectionSource 的实现都在那边
  // (方法体逐字未动);此处保留同名委托 def(签名原样),调用点零改动。
  private[agent] def idle(
    agentDef: AgentDef,
    resources: SharedResources,
    depth: Int,
    parentRef: Option[ActorRef[AgentCommand]],
    state: AgentState
  )(using ctx: ActorContext[AgentCommand]): Behavior[AgentCommand] =
    AgentIdle.idle(agentDef, resources, depth, parentRef, state)
  // ============================================================
  // Processing state
  // ============================================================

  // processing 域已整体迁至 agent/AgentProcessing.scala(行为保持重构,2026-09-25):
  // processing 行为、mail 检查 / supervisor 重启助手与两枚 dispatch 管道的实现
  // 都在那边(方法体逐字未动,详见 AgentProcessing.scala 头注);此处保留同名
  // 委托 def(签名与默认参数原样),调用点零改动。hasUsedMail / rollbackLastToolCall
  // 为私有单消费助手,随实现迁走、不留委托。
  private[agent] def processing(
    agentDef: AgentDef,
    resources: SharedResources,
    depth: Int,
    parentRef: Option[ActorRef[AgentCommand]],
    state: AgentState,
    pending: List[AgentCommand] = Nil
  )(using ctx: ActorContext[AgentCommand]): Behavior[AgentCommand] =
    AgentProcessing.processing(agentDef, resources, depth, parentRef, state, pending)
  // ============================================================
  // Mail check — flow agents must call Mail before finishing
  // ============================================================

  private[agent] def handleMissingMail(
    agentDef: AgentDef,
    resources: SharedResources,
    depth: Int,
    parentRef: Option[ActorRef[AgentCommand]],
    state: AgentState,
    replyTo: Option[ActorRef[AgentEvent]],
    result: ConsumeResult
  )(using ctx: ActorContext[AgentCommand]): IO[Behavior[AgentCommand]] =
    AgentProcessing.handleMissingMail(agentDef, resources, depth, parentRef, state, replyTo, result)

  // ============================================================
  // Supervisor restart helpers
  // ============================================================

  private[agent] def restartStateFor(
    level: RestartLevel,
    state: AgentState,
    resources: SharedResources
  ): IO[AgentState] = AgentProcessing.restartStateFor(level, state, resources)

  // turn 收尾族已整体迁至 agent/AgentFinishTurn.scala(行为保持重构,2026-09-25):
  // handleLlmCompleteBranch / finishTurn / finishTurnCont /
  // fullyIdle / emitDequeuedWs 的实现都在那边(方法体逐字未动);
  // 此处保留同名委托 def(签名与默认参数原样),调用点零改动。pipeLlmCall /
  // pipeToolExecutions 后随 processing 域迁至 agent/AgentProcessing.scala(同日,
  // 见上方 processing 委托处注释)。
  // 团队功能删除批阶段 3：团队 busy 标记面（markTeamBusy / markTeamIdle）已整体
  // 退役（退役登记见 AgentFinishTurn 同位注释），本文件的委托 def 一并删除。
  private[agent] def handleLlmCompleteBranch(
    agentDef: AgentDef,
    resources: SharedResources,
    depth: Int,
    parentRef: Option[ActorRef[AgentCommand]],
    state: AgentState,
    replyTo: Option[ActorRef[AgentEvent]],
    result: ConsumeResult,
    pending: List[AgentCommand]
  )(using ctx: ActorContext[AgentCommand]): IO[Behavior[AgentCommand]] =
    AgentFinishTurn.handleLlmCompleteBranch(agentDef, resources, depth, parentRef, state, replyTo, result, pending)

  private[agent] def finishTurn(
    agentDef: AgentDef,
    resources: SharedResources,
    depth: Int,
    parentRef: Option[ActorRef[AgentCommand]],
    state: AgentState,
    replyTo: Option[ActorRef[AgentEvent]],
    text: String,
    thinking: Option[String] = None,
    thinkingSignature: Option[String] = None,
    textAlreadyStreamed: Boolean = false,
    model: Option[String] = None
  )(using ctx: ActorContext[AgentCommand]): IO[Behavior[AgentCommand]] =
    AgentFinishTurn.finishTurn(
      agentDef,
      resources,
      depth,
      parentRef,
      state,
      replyTo,
      text,
      thinking,
      thinkingSignature,
      textAlreadyStreamed,
      model
    )

  private[agent] def finishTurnCont(
    agentDef: AgentDef,
    resources: SharedResources,
    depth: Int,
    parentRef: Option[ActorRef[AgentCommand]],
    state: AgentState,
    replyTo: Option[ActorRef[AgentEvent]],
    newMessages: List[Message],
    turnFinal: Option[Message],
    text: String,
    model: Option[String],
    thinking: Option[String],
    thinkingSignature: Option[String],
    textStreamed: Boolean,
    isSubagent: Boolean
  )(using ctx: ActorContext[AgentCommand]): IO[Behavior[AgentCommand]] =
    AgentFinishTurn.finishTurnCont(
      agentDef,
      resources,
      depth,
      parentRef,
      state,
      replyTo,
      newMessages,
      turnFinal,
      text,
      model,
      thinking,
      thinkingSignature,
      textStreamed,
      isSubagent
    )

  private[agent] def fullyIdle(
    sid: String,
    state: AgentState,
    resources: SharedResources,
    skipSelfStatus: Boolean = false
  ): IO[Boolean] = AgentFinishTurn.fullyIdle(sid, state, resources, skipSelfStatus)

  private[agent] def emitDequeuedWs(wsSend: Json => IO[Unit], sessionId: String, itemId: String): IO[Unit] =
    AgentFinishTurn.emitDequeuedWs(wsSend, sessionId, itemId)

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
    AgentProcessing.pipeLlmCall(agentDef, resources, depth, parentRef, state, replyTo, cause)

  private[agent] def pipeToolExecutions(
    agentDef: AgentDef,
    resources: SharedResources,
    depth: Int,
    parentRef: Option[ActorRef[AgentCommand]],
    state: AgentState,
    result: ConsumeResult,
    replyTo: Option[ActorRef[AgentEvent]]
  )(using ctx: ActorContext[AgentCommand]): IO[Behavior[AgentCommand]] =
    AgentProcessing.pipeToolExecutions(agentDef, resources, depth, parentRef, state, result, replyTo)

  // processing 域迁移(2026-09-25)配套:AgentCore 的 pipeLlmCall / pipeToolExecutions
  // 是 protected,super. 只在本对象(继承 AgentCore)内合法;AgentProcessing 不继承
  // AgentCore(避免复制 trait 每实例可变状态),其迁移体经此两枚薄桥转发。
  private[agent] def corePipeLlmCall(
    agentDef: AgentDef,
    resources: SharedResources,
    depth: Int,
    parentRef: Option[ActorRef[AgentCommand]],
    state: AgentState,
    replyTo: Option[ActorRef[AgentEvent]],
    processing: ProcessingFn
  )(using ctx: ActorContext[AgentCommand]): IO[Behavior[AgentCommand]] =
    super.pipeLlmCall(agentDef, resources, depth, parentRef, state, replyTo, processing)

  private[agent] def corePipeToolExecutions(
    agentDef: AgentDef,
    resources: SharedResources,
    depth: Int,
    parentRef: Option[ActorRef[AgentCommand]],
    state: AgentState,
    result: ConsumeResult,
    replyTo: Option[ActorRef[AgentEvent]],
    processing: ProcessingFn
  )(using ctx: ActorContext[AgentCommand]): IO[Behavior[AgentCommand]] =
    super.pipeToolExecutions(agentDef, resources, depth, parentRef, state, result, replyTo, processing)

  // ============================================================
  // Frozen state (freeze-schedule spec 6c / D3)
  // ============================================================

  /**
   * v2 升级链通知（§5.1）：父是 agent → ExternalEvent("error-escalated") 注入
   * 父上下文（排队不唤醒，T_escalate 兜底）；父是用户（无 parentRef）→ WS
   * errorEscalated 事件 + UI 升级卡片。通知不消耗本 agent LLM token（D2）。
   * 幂等：由 enterFrozen 的 escalation.isEmpty 守卫保证每轮升级链只通知一次。
   * v2 反推送风暴批（2026-10-28）：父投递腿统一走 [[sendEscalationToParent]]
   * ——风暴闸按父会话限流（修复面④），超限静默 + 压制计数随下一条放行通知
   * 摘要回流。
   */
  private[agent] def notifyEscalation(
    resources: SharedResources,
    agentDef: AgentDef,
    depth: Int,
    state: AgentState,
    parentRef: Option[ActorRef[AgentCommand]],
    reason: FreezeReason,
    count: Int,
    esc: EscalationInfo
  ): IO[Unit] =
    val sid = state.sessionId.getOrElse("")
    parentRef match
      case Some(parent) =>
        sendEscalationToParent(
          resources,
          parent,
          agentDef,
          depth,
          state,
          reason,
          retryCount = count,
          level = esc.level,
          payload = s""""${agentDef.name}" auto-recovery failed $count times (reason=${reasonStr(
              reason
            )}); awaiting parent decision (restart/cancel/wait)"""
        )
      case None =>
        // 无父（root/standalone）→ 用户级：WS errorEscalated 事件（前端升级卡片）
        state
          .wsSend(
            Json.obj(
              "type" -> "errorEscalated".asJson,
              "sessionId" -> sid.asJson,
              "reason" -> reasonStr(reason).asJson,
              "retryCount" -> count.asJson,
              "level" -> esc.level.asJson,
              "escalateAt" -> esc.escalateAt.asJson
            )
          )
          .handleErrorWith(_ => IO.unit)

    end match

  end notifyEscalation

  /**
   * v2 反推送风暴批（2026-10-28）：error-escalated → 父会话的**唯一投递口**。
   * notifyEscalation（链进入 L1）与 frozen Escalate（L2+ 升级）共用——风暴闸
   * （修复面④）在此单点生效：Defaults.EscalationNotifyWindowMs 滑窗内超过
   * Defaults.EscalationNotifyCapPerHour 条 ⇒ 本条静默吞掉（升级链状态照常推进，
   * 只是不再打扰父）；放行时若此前有压制 ⇒ 摘要行前置（「已压制 N 条」），
   * 父侧可感知风暴规模。闸故障降级为直投（簿记面绝不阻断主路径，同
   * syncHeldReceipts 纪律）。闸键 = 父会话 id（反查 registry）；查无 = 直投
   * （父不是 registry 会话——罕见形态，限流无从挂靠，语义回退）。
   */
  private[agent] def sendEscalationToParent(
    resources: SharedResources,
    parent: ActorRef[AgentCommand],
    agentDef: AgentDef,
    depth: Int,
    state: AgentState,
    reason: FreezeReason,
    retryCount: Int,
    level: Int,
    payload: String
  ): IO[Unit] =
    val sid = state.sessionId.getOrElse("")
    val metadata = JsonObject(
      "reason" -> reasonStr(reason).asJson,
      "retryCount" -> retryCount.asJson,
      "level" -> level.asJson,
      "escalateAfterMs" -> nebflow.shared.Defaults.ErrorEscalateAfterMs.asJson,
      "failedSessionId" -> sid.asJson,
      "agentName" -> agentDef.name.asJson
    )
    def deliver(extraPayload: String): IO[Unit] =
      (parent ! AgentCommand.ExternalEvent(
        source = "team",
        eventType = "error-escalated",
        payload = extraPayload,
        metadata = metadata,
        correlationId = Some(sid).filter(_.nonEmpty)
      )).void
    def throttledLog(parentSid: String): IO[Unit] =
      // 静默吞掉：升级链状态照常推进（registry/actor 侧不受影响），只是不再向父
      // 投递。logger 留痕供事后审计（本次报障的考古入口）。
      logger
        .info(
          s"[escalation-gate] notify throttled session=${sid.take(24)} parentSession=$parentSid " +
            s"level=$level reason=${reasonStr(reason)}"
        )
        .void
    sessionIdOfRef(resources, Some(parent)).flatMap {
      case Some(parentSid) =>
        // ═══ P2 邮箱化 + 风暴闸换轴（开放决策② 采纳推荐案：drop→合条）════════
        // 升级通知改走**收件方持久邮箱**：每条落箱（写成功=必达），同因键
        // （failed 会话）原位合条——最新 level/payload 胜出 + suppressedCount 累加，
        // **一条不丢**（旧 admit 滑窗超限静默吞 = 23:32 五批冻结升级被吞的病灶，
        // 物理拆除）。打断代价由 drain 合批吸收（忙父不打断、冻结父解冻首拍注入）。
        // correlationId 每级唯一（escalation-<sid>-L<level>-<ts>）——多级升级永不
        // 互杀；条目身份（escalation-<sid>）稳定，崩溃重放 ≤1 重复零丢失。
        // EscalationNotifyGate 对象保留待 P3 退役（本投递口不再咨询 admit）。
        val perLevelEvent = AgentCommand.ExternalEvent(
          source = "team",
          eventType = "error-escalated",
          payload = payload,
          metadata = metadata,
          correlationId =
            if sid.isEmpty then None
            else Some(s"escalation-$sid-L$level-${System.currentTimeMillis()}")
        )
        MailboxProducer
          .deliver(
            resources,
            parentSid,
            perLevelEvent,
            identity = nebflow.core.mail.SessionMailbox.escalationIdentity(sid),
            kind = "escalation",
            coalesce = true,
            producer = "escalation-gate"
          )
          .flatMap {
            case SessionMailbox.MailResult.Failed(cause) if cause != "parent-session-gone" =>
              // 落箱失败（磁盘面）= 这一条不在盘上 ⇒ 直接投兜底**无双发风险**；
              // 响亮 WARN 留痕（升级面故障绝不静默）。
              logger.warn(
                s"[escalation-gate] mailbox enqueue failed for '$sid' L$level (parent=$parentSid cause=$cause) — falling back to direct delivery (entry NOT on disk, no double-send)"
              ) *> deliver(payload)
            case _ => IO.unit // Enqueued/Coalesced/AlreadyPresent/parent-gone：已按邮箱语义处置
          }
      case None => deliver(payload)
    }
  end sendEscalationToParent

  /**
   * 同级事件去重键（v2 反推送风暴批 2026-10-28）：升级事件的可合并身份 =
   * (source, eventType="error-escalated", failedSessionId)。同键未升级前只投一次
   * ——投递层在 pendingEvents 队列里**原位替换**（③合并：同源连续升级合并为
   * 单条携带最新 level 的通知），非升级事件逐字不动。
   */
  private[agent] def escalationEventKey(e: AgentCommand.ExternalEvent): Option[(String, String, String)] =
    if e.eventType != "error-escalated" then None
    else Some((e.source, e.eventType, e.metadata("failedSessionId").flatMap(_.asString).getOrElse("")))

  /**
   * ③合并（修复面）：把 incoming 并入 pending 队列——同键（[[escalationEventKey]]
   * 相等）的既有升级事件**原位替换**为 incoming（最新 level/retryCount/payload
   * 胜出，队列位置不变），非升级事件与异会话升级事件照常追加。父忙（processing/
   * frozen）期间风暴波只能在队列里留一条/会话，turn 边界 reminder 天然携带最新
   * level。纯函数（可单测）；AgentProcessing.ExternalEvent 与 frozen
   * ExternalEvent 两处入队口共用。
   */
  private[agent] def coalesceEscalationEvents(
    pending: List[AgentCommand.ExternalEvent],
    incoming: AgentCommand.ExternalEvent
  ): List[AgentCommand.ExternalEvent] =
    escalationEventKey(incoming) match
      case None => pending :+ incoming
      case Some(key) =>
        val idx = pending.indexWhere(e => escalationEventKey(e).contains(key))
        if idx < 0 then pending :+ incoming
        else pending.updated(idx, incoming)

  /**
   * 反查 ActorRef → registry 中对应 sessionId（升级链「父存活」判定）。
   * registry 小（几十条），O(n) 可接受。
   */
  private[agent] def sessionIdOfRef(
    resources: SharedResources,
    ref: Option[ActorRef[AgentCommand]]
  ): IO[Option[String]] =
    ref match
      case None => IO.pure(None)
      case Some(r) =>
        resources.agentRegistry.get.map(_.collectFirst { case (sid, rec) if rec.ref == r => sid })

  /**
   * registry 的 escalation + frozenReason 快照（FreezeScheduler.scan / WS
   * parentRestart 只读侧；actor 层为权威）。
   */
  private[agent] def updateRegistryEscalation(
    resources: SharedResources,
    sessionId: Option[String],
    esc: Option[EscalationInfo]
  ): IO[Unit] =
    sessionId.fold(IO.unit) { sid =>
      resources.agentRegistry.modify { m =>
        m.get(sid) match
          case Some(rec) =>
            (m.updated(sid, rec.copy(escalation = esc)), ())
          case None => (m, ())
      }
    }

  /**
   * registry 的 frozenReason 快照（WS parentRestart 区分时间表/错误族冻结）。
   * 冻结进入时写 Some(reasonStr)，恢复/唤醒/中断时清 None。
   */
  private[agent] def updateRegistryFrozenReason(
    resources: SharedResources,
    sessionId: Option[String],
    reason: Option[String]
  ): IO[Unit] =
    sessionId.fold(IO.unit) { sid =>
      val memoryWrite = resources.agentRegistry.modify { m =>
        m.get(sid) match
          case Some(rec) =>
            // llm-silent-recovery 批：恢复（reason=None）同拍归零错误冻结窗口快照
            // （errorFreezeRound/ResumeAt/Since——设计差距表 #6 四元组），与
            // frozenReason 同生命周期。
            val cleared =
              if reason.isEmpty then rec.copy(errorFreezeRound = 0, errorFreezeResumeAt = 0L, errorFreezeSince = 0L)
              else rec
            (m.updated(sid, cleared.copy(frozenReason = reason)), ())
          case None => (m, ())
      }
      // 陈旧冻结告警修复批（#3343，2026-11-29）：**恢复**（reason=None）时同步清掉落盘的
      // `DelegateRegistry` 冻结四槽。旧世界这里只抹内存 `AgentRecord.frozenReason`——
      // 错误冻结的自动退避恢复（CheckFreezeGate → backoff-elapsed）走的就是本方法，落盘
      // frozenSince 无人清，配合 14 天保留期把已恢复/已完成的会话长期渲染成「服务商不可用」。
      // 恢复腿处理的永远是当前轮（活 actor 不会同时开新轮）⇒ clearFrozen 无条件即同轮清除；
      // fail-soft：无登记/写失败只 WARN，绝不阻断恢复主路径。
      val persistedClear =
        if reason.isEmpty then
          IO.blocking(nebflow.core.delegate.DelegateRegistry.clearFrozen(sid))
            .attempt
            .flatMap {
              case Right(Left(err)) => logger.warn(s"[freeze-recover] clearFrozen skipped for $sid: $err")
              case Left(e) => logger.warn(s"[freeze-recover] clearFrozen failed for $sid: ${e.getMessage}")
              case _ => IO.unit
            }
        else IO.unit
      memoryWrite *> persistedClear
    }

  /**
   * llm-silent-recovery 批（2026-12-02 作者设计令；设计差距表 #6）：错误冻结窗口
   * 快照写点（第几次 round / 退避续跑点 resumeAt / 进入时刻 since）——
   * enterErrorFrozen 调用；AgentControl list/status 的 freeze.wait 行读它。
   */
  private[agent] def updateErrorFreezeWindow(
    resources: SharedResources,
    sessionId: Option[String],
    round: Int,
    resumeAtMs: Long,
    sinceMs: Long
  ): IO[Unit] =
    sessionId.fold(IO.unit) { sid =>
      resources.agentRegistry.modify { m =>
        m.get(sid) match
          case Some(rec) =>
            (
              m.updated(
                sid,
                rec.copy(errorFreezeRound = round, errorFreezeResumeAt = resumeAtMs, errorFreezeSince = sinceMs)
              ),
              ()
            )
          case None => (m, ())
      }
    }

  /**
   * 当前冻结窗口态的下一翻转点（现象 2 契约补全 2026-08-30）：恢复/唤醒路径
   * 发 Resumed 事件时附带——工作态 = 下一冻结开始时刻（前端展示「下一段 HH:mm
   * 再冻结」），配置关闭/全天无翻转 = None。错误族恢复（与时间表无关）也带当前
   * 窗口态，让前端输入栏状态机始终有权威依据。
   */
  private[agent] def currentNextChange(resources: SharedResources): IO[Option[Long]] =
    for
      cfg <- resources.freezeScheduleRef.get
      skipUntil <- resources.freezeSkipUntilRef.get
    yield nebflow.core.schedule.FreezeSchedule
      .evalWithSkip(cfg, skipUntil, System.currentTimeMillis())
      .nextChangeAt

  // 冻结域(enterErrorFrozen / enterFrozen / frozen)已整体迁至 agent/AgentFrozen.scala
  // (行为保持重构,2026-09-25):方法体逐字未动,frozen 行为内部的 actor 变换与
  // 自递归(返回下一 frozen behavior)保持原逻辑;notifyEscalation / sessionIdOfRef /
  // updateRegistryEscalation / updateRegistryFrozenReason / currentNextChange /
  // reasonStr / ErrorFreezeEscalationThreshold 等冻结域 helper 与常量留守此处;
  // 此处保留同名委托 def(签名与默认参数原样),调用点零改动。
  private[agent] def enterErrorFrozen(
    agentDef: AgentDef,
    resources: SharedResources,
    depth: Int,
    parentRef: Option[ActorRef[AgentCommand]],
    state: AgentState,
    replyTo: Option[ActorRef[AgentEvent]],
    reason: FreezeReason,
    resumeInMs: Long,
    error: Throwable
  )(using ctx: ActorContext[AgentCommand]): IO[Behavior[AgentCommand]] =
    AgentFrozen.enterErrorFrozen(agentDef, resources, depth, parentRef, state, replyTo, reason, resumeInMs, error)

  private[agent] def enterFrozen(
    agentDef: AgentDef,
    resources: SharedResources,
    depth: Int,
    parentRef: Option[ActorRef[AgentCommand]],
    state: AgentState,
    replyTo: Option[ActorRef[AgentEvent]],
    resumeAt: Option[Long],
    reason: FreezeReason = FreezeReason.Schedule,
    detail: Option[String] = None
  )(using ctx: ActorContext[AgentCommand]): IO[Behavior[AgentCommand]] =
    AgentFrozen.enterFrozen(agentDef, resources, depth, parentRef, state, replyTo, resumeAt, reason, detail)

  private[agent] def frozen(
    agentDef: AgentDef,
    resources: SharedResources,
    depth: Int,
    parentRef: Option[ActorRef[AgentCommand]],
    state: AgentState,
    replyTo: Option[ActorRef[AgentEvent]],
    resumeAt: Option[Long],
    reason: FreezeReason = FreezeReason.Schedule,
    retryCount: Int = 0,
    escalation: Option[EscalationInfo] = None
  )(using ctx: ActorContext[AgentCommand]): Behavior[AgentCommand] =
    AgentFrozen.frozen(agentDef, resources, depth, parentRef, state, replyTo, resumeAt, reason, retryCount, escalation)

  // 压缩/ask 收尾 handler 族已整体迁至 agent/AgentCompactionHandlers.scala(行为保持
  // 重构,2026-09-25):handleCompactResponse / handleCompactFailure /
  // emitAbandonedCompaction / dropCompactionScratch / handleAskComplete / isAskReminder /
  // handleTriggerCompaction / handleEmptyResponse 的实现都在那边(方法体逐字未动);
  // 此处保留同名委托 def(签名与默认参数原样),调用点零改动。
  private[agent] def handleCompactResponse(
    agentDef: AgentDef,
    resources: SharedResources,
    depth: Int,
    parentRef: Option[ActorRef[AgentCommand]],
    state: AgentState,
    responseText: String
  )(using ctx: ActorContext[AgentCommand]): IO[Behavior[AgentCommand]] =
    AgentCompactionHandlers.handleCompactResponse(
      agentDef,
      resources,
      depth,
      parentRef,
      state,
      responseText
    )

  private[agent] def handleCompactFailure(
    agentDef: AgentDef,
    resources: SharedResources,
    depth: Int,
    parentRef: Option[ActorRef[AgentCommand]],
    state: AgentState,
    err: String
  )(using ctx: ActorContext[AgentCommand]): IO[Behavior[AgentCommand]] =
    AgentCompactionHandlers.handleCompactFailure(agentDef, resources, depth, parentRef, state, err)

  private[agent] def emitAbandonedCompaction(state: AgentState, depth: Int)(using
    ctx: ActorContext[AgentCommand]
  ): IO[Unit] = AgentCompactionHandlers.emitAbandonedCompaction(state, depth)

  /** P0-1（2026-12-12）：Compact 相位空正文（thinking-only）的重试/降级腿。 */
  private[agent] def handleCompactEmptyText(
    agentDef: AgentDef,
    resources: SharedResources,
    depth: Int,
    parentRef: Option[ActorRef[AgentCommand]],
    state: AgentState,
    replyTo: Option[ActorRef[AgentEvent]],
    result: ConsumeResult
  )(using ctx: ActorContext[AgentCommand]): IO[Behavior[AgentCommand]] =
    AgentCompactionHandlers.handleCompactEmptyText(agentDef, resources, depth, parentRef, state, replyTo, result)

  private[agent] def dropCompactionScratch(state: AgentState): AgentState =
    AgentCompactionHandlers.dropCompactionScratch(state)

  private[agent] def handleAskComplete(
    agentDef: AgentDef,
    resources: SharedResources,
    depth: Int,
    parentRef: Option[ActorRef[AgentCommand]],
    state: AgentState,
    answerText: String,
    model: Option[String]
  )(using ctx: ActorContext[AgentCommand]): IO[Behavior[AgentCommand]] =
    AgentCompactionHandlers.handleAskComplete(
      agentDef,
      resources,
      depth,
      parentRef,
      state,
      answerText,
      model
    )

  private[agent] def isAskReminder(msg: Message): Boolean =
    AgentCompactionHandlers.isAskReminder(msg)

  private[agent] def handleTriggerCompaction(
    agentDef: AgentDef,
    resources: SharedResources,
    depth: Int,
    parentRef: Option[ActorRef[AgentCommand]],
    state: AgentState,
    mode: String,
    replyDeferred: Option[cats.effect.Deferred[IO, Either[String, CompactionResult]]],
    resumeAfterCompact: Boolean = true,
    postCompactInstruction: Option[String] = None
  )(using ctx: ActorContext[AgentCommand]): IO[Behavior[AgentCommand]] =
    AgentCompactionHandlers.handleTriggerCompaction(
      agentDef,
      resources,
      depth,
      parentRef,
      state,
      mode,
      replyDeferred,
      resumeAfterCompact,
      postCompactInstruction
    )

  private[agent] def handleEmptyResponse(
    agentDef: AgentDef,
    resources: SharedResources,
    depth: Int,
    parentRef: Option[ActorRef[AgentCommand]],
    state: AgentState,
    replyTo: Option[ActorRef[AgentEvent]],
    result: ConsumeResult
  )(using ctx: ActorContext[AgentCommand]): IO[Behavior[AgentCommand]] =
    AgentCompactionHandlers.handleEmptyResponse(
      agentDef,
      resources,
      depth,
      parentRef,
      state,
      replyTo,
      result
    )

  // ============================================================
  // F (2026-09-25 命令消重): idle/processing/frozen 三行为里**逐字同形**的
  // 日常命令 handler 收敛为共享助手。判据 = case 体逐字同形（Retry/ResetSession,
  // 两态一致、仅注释差异），或除返回的行为变换外逐字同形（此时以 `stay` 续参
  // 注入各态的「留在本态」构造——语义与返回行为变换逐字保持）。不同形的分支
  // （Stop/Interrupt/RestartAgent/MailQueued/CompactionComplete/ImmediateInput/
  // AskQuestion/SkillActivate/ExternalEvent/UserInput 及 idle 态特有形态）保留在
  // 各行为文件,不收敛。实现体自 AgentIdle/AgentProcessing/AgentFrozen 的对应
  // case 原样收敛（带日期裁定注释随行）。
  // ============================================================

  /**
   * F (2026-09-25 命令消重): processing/frozen 两态的 Retry case 体逐字同形
   * （仅注释差异）——原样收敛。cancel 当前 turn 后按 lastDispatch checkpoint
   * 重派;无 checkpoint 则回 idle。
   */
  private[agent] def retryFromCheckpoint(
    agentDef: AgentDef,
    resources: SharedResources,
    depth: Int,
    parentRef: Option[ActorRef[AgentCommand]],
    state: AgentState,
    reason: String
  )(using ctx: ActorContext[AgentCommand]): IO[Behavior[AgentCommand]] =
    logAgentEvent(agentDef, depth, state.sessionId, state.sessionName, "retry", s"reason=$reason")
    // ask-death-exit 批（2026-10-28）：Retry 也取消当前 turn —— 挂在 hub 的
    // 待答槽随 turn 作废（重派的是新 turn / 新工具执行，旧槽的等待方已死）。
    // 幂等：零命中 = no-op。reason 沿用中断语义（同一「turn 没了」面）。
    // v2 反推送风暴批（2026-10-28，修复面①销账）：retry = 上级决策落地——升级链
    // 随重派关闭（state.withEscalation(None) + registry 快照清 None）。provider
    // 仍 down 时重派后按既有计数语义重新冻结、重新走 L1 进入判定（同 restart）。
    ctx.cancelCurrentTurn() *>
      closePendingInteractionsForInterruptedTurn(
        resources,
        state.sessionId.getOrElse(""),
        reason = "turn-interrupted"
      ) *>
      updateRegistryEscalation(resources, state.sessionId, None) *>
      (state.withEscalation(None).lastDispatch match
        case Some(LastDispatch(false, _)) =>
          // Re-dispatch LLM call with same messages. 6-arg call goes through
          // the AgentActor shadow (freeze gate) — retry must not bypass the
          // work schedule (spec §5.4: 冻结时段不重试，出冻结段后恢复即重试).
          pipeLlmCall(agentDef, resources, depth, parentRef, state.withEscalation(None), None)
        case Some(LastDispatch(true, Some(cr))) =>
          // Re-dispatch tool execution with same LLM result
          pipeToolExecutions(agentDef, resources, depth, parentRef, state.withEscalation(None), cr, None)
        case _ =>
          // No checkpoint — go to idle
          IO.pure(idle(agentDef, resources, depth, parentRef, state.withEscalation(None).resetForInterrupt)))
  end retryFromCheckpoint

  /**
   * F (2026-09-25 命令消重): processing/frozen 两态的 ResetSession case 体逐字
   * 同形（仅 processing 侧多一段 R2 注释,随行迁入）——原样收敛,重置后统一回
   * idle 态。idle 态的 ResetSession 不同形（cancelCurrentTurn 起手 / 无
   * Interrupted 事件与 registry 回写 / 无 resetToIdle）,保留在 AgentIdle。
   */
  private[agent] def resetSessionHandler(
    agentDef: AgentDef,
    resources: SharedResources,
    depth: Int,
    parentRef: Option[ActorRef[AgentCommand]],
    state: AgentState
  )(using ctx: ActorContext[AgentCommand]): IO[Behavior[AgentCommand]] =
    for
      // ask-death-exit 批（2026-10-28）：/clear 丢弃整段会话上下文 —— 挂在 hub
      // 的待答槽（AskUser/权限卡）随之收口；否则卡片对着一个已被清空、永不推进
      // 的会话挂着（待答徽标「有数无问」）。幂等：零命中 = no-op。
      _ <- closePendingInteractionsForInterruptedTurn(
        resources,
        state.sessionId.getOrElse(""),
        reason = "session-reset"
      )
      _ <- state.readTracker.fold(IO.unit)(t => t.clear())
      _ <- emitStream(state.wsSend, AgentStreamEvent.Interrupted, isSubagent = depth > 0, state.sessionId)
      // R2 closure (wait-timeout-fix): ResetSession discards a turn that
      // may be parked on a pending AskUser/permission wait — un-mark
      // WaitingForUser (mirror of the Interrupt handler), the registry row
      // must never keep a waiting status for a turn that no longer exists.
      _ <- touchRegistryActivity(resources, state.sessionId, AgentStatus.Idle)
      // §E-10（乒乓压缩一期，2026-10-09）：/clear 作废影子——清 state.json +
      // 清全部乒乓位（消息已 Nil，C₀ 作废；在飞影子的迟到 SwapReady 由
      // shadowPending 校验丢弃）。非 pingpong 会话无 sidecar 文件 ⇒ 清理恒 no-op。
      _ <- state.sessionId.fold(IO.unit)(sid => PingpongStateFile.clear(sid))
    yield
      val resetState = state
        .withMessages(Nil)
        .withLatestUsage(None)
        .withPendingCompaction(None)
        .withCompactionFailures(0)
        .withLastCompactionFailureAt(0L)
        .withRecentMessageIds(Nil)
        .invalidateSystemStableCache
        .withPingpongCleared
        .resetToIdle(Nil)
      idle(agentDef, resources, depth, parentRef, resetState)
  end resetSessionHandler

  /**
   * F (2026-09-25 命令消重): 三态 UpdateGitBranch case 体除返回的行为变换外
   * 逐字同形——状态更新 `withGitBranch` 单点化,`stay` 注入各态的「留在本态」
   * 构造（调用点语义与返回行为逐字保持）。
   */
  private[agent] def updateGitBranchStay(
    state: AgentState,
    branch: Option[String]
  )(stay: AgentState => IO[Behavior[AgentCommand]]): IO[Behavior[AgentCommand]] =
    stay(state.withGitBranch(branch))

  /**
   * F (2026-09-25 命令消重): 三态 ClearReadTracker case 体除返回的行为变换外
   * 逐字同形——清空读取跟踪器后原 state 留在本态。
   */
  private[agent] def clearReadTrackerStay(
    state: AgentState
  )(stay: IO[Behavior[AgentCommand]]): IO[Behavior[AgentCommand]] =
    state.readTracker.fold(IO.unit)(t => t.clear()) *> stay

  /**
   * F (2026-09-25 命令消重): 三态 BackgroundTaskNotification case 体除返回的
   * 行为变换外逐字同形——转成 ExternalEvent 重新投递自身（各态由对应分支
   * 排队/注入）,原 state 留在本态。
   */
  private[agent] def forwardBackgroundTaskNotification(
    n: AgentCommand.BackgroundTaskNotification
  )(stay: IO[Behavior[AgentCommand]])(using ctx: ActorContext[AgentCommand]): IO[Behavior[AgentCommand]] =
    (ctx.self ! n.toExternalEvent) *> stay

  /**
   * F (2026-09-25 命令消重): processing/frozen 两态的 SetPermissionDeferred
   * case 体除返回的行为变换外逐字同形——持有 deferred,防子 agent 权限应答
   * 悬空。idle 态不同形（并入 stale-LLM 族 no-op case,不落 pendingPermission）,
   * 保留在 AgentIdle。
   */
  private[agent] def setPermissionDeferredStay(
    state: AgentState,
    deferred: cats.effect.Deferred[IO, Boolean]
  )(stay: AgentState => IO[Behavior[AgentCommand]]): IO[Behavior[AgentCommand]] =
    stay(state.withPendingPermission(Some(deferred)))

  /**
   * F (2026-09-25 命令消重): processing/frozen 两态的 UpdateContextWindow
   * case 体除返回的行为变换外逐字同形——轻量存储,下一次 dispatch 自会按新
   * 窗口评估溢出。idle 态不同形（含 model-switch-compact 触发判定）,保留在
   * AgentIdle。
   */
  private[agent] def updateContextWindowStay(
    state: AgentState,
    window: Int
  )(stay: AgentState => IO[Behavior[AgentCommand]]): IO[Behavior[AgentCommand]] =
    stay(state.withContextWindow(window))

  /**
   * F (2026-09-25 命令消重): processing/frozen 两态的 SetCompactThresholdRatio
   * case 体除返回的行为变换外逐字同形——轻量存储,下一回合边界起用新值。idle
   * 态不同形（多 compact-threshold-set 日志）,保留在 AgentIdle。
   */
  private[agent] def setCompactThresholdRatioStay(
    state: AgentState,
    ratio: Option[Double]
  )(stay: AgentState => IO[Behavior[AgentCommand]]): IO[Behavior[AgentCommand]] =
    stay(state.withCompactThresholdRatio(ratio))

  /**
   * F (2026-09-25 命令消重): processing/frozen 两态的 SessionStarted/
   * SessionUpdate/SessionClosed case 体除返回的行为变换外逐字同形——会话表
   * 更新单点化（追加/改状态/删除由各调用点先算好新表）。idle 态无此三分支
   * （catch-all 兜底）。
   */
  private[agent] def agentSessionsStay(
    state: AgentState,
    sessions: List[AgentSessionInfo]
  )(stay: AgentState => IO[Behavior[AgentCommand]]): IO[Behavior[AgentCommand]] =
    stay(state.withAgentSessions(sessions))

  private[nebflow] def queryAskStatusStay(
    resources: SharedResources,
    state: AgentState,
    replyTo: cats.effect.Deferred[IO, AgentCommand.AskActorStatus]
  )(stay: IO[Behavior[AgentCommand]]): IO[Behavior[AgentCommand]] =
    resources.agentRegistry.get.flatMap { reg =>
      val rec = state.sessionId.flatMap(reg.get)
      val running = state.status == AgentStatus.Processing
      val queued = !running && state.execution.pendingImmediateInputs.nonEmpty
      val reason = state.status match
        case AgentStatus.Error(msg) => msg
        case _ =>
          rec
            .flatMap(_.status match
              case AgentStatus.Error(msg) => Some(msg)
              case _ => None)
            .getOrElse("")
      val statusStr =
        if running then "running"
        else if queued then "queued"
        else if reason.nonEmpty then "failed"
        else
          state.status match
            case AgentStatus.WaitingForUser | AgentStatus.Waiting => "waiting"
            case AgentStatus.Frozen => "queued"
            case _ => "idle"
      val activity = rec.flatMap(_.currentToolName).filter(_.nonEmpty).getOrElse {
        state.execution.interaction match
          case Some(inter) if inter.pendingAskUser.nonEmpty || inter.pendingPermission.nonEmpty => "Waiting for input"
          case _ if running => "Thinking"
          case _ => ""
      }
      replyTo.complete(
        AgentCommand.AskActorStatus(
          running = running,
          queued = queued,
          status = statusStr,
          startedAt = rec.map(_.turnStartedAt).getOrElse(0L),
          lastActivityAt = rec.map(_.lastActivityMs).getOrElse(0L),
          activity = activity,
          reason = reason,
          round = state.execution.turnIdx
        )
      )
    } *> stay

end AgentActor
