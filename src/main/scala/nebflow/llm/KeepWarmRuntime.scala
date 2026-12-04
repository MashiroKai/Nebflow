package nebflow.llm

import cats.effect.IO
import cats.syntax.all.*
import nebflow.llm.CacheWarming.Economics
import nebflow.shared.{Message, MessageRole, NebflowLogger}

import scala.collection.mutable
import scala.concurrent.duration.*

/**
 * opt-in 最小保温调度（cache-keepwarm 批 2026-11-28，设计 §4.1–§4.3 的实装面）。
 *
 * 设计只说「进程内易失定时器 + 全路径即时取消」，但**取消点的数量本身就是风险面**
 * （AgentIdle / ProjectActor / BackoffSupervisor 各自多腿）。本实装把取消语义压成
 * 一条**构造性**规则，不新增任何 actor 钩子：
 *
 *   · **登记即续约**：每次业务请求结束后由请求侧登记一次（[[KeepWarmRuntime.register]]），
 *     登记会**覆盖**同会话旧条目并提升 generation —— 于是「会话被唤醒 / 路由或前缀变了 /
 *     业务真的回来了」这三类撤销由**同一个动作**完成（旧条目已不存在）；
 *   · **发前再校验**：`tick` 取条目后在真正发送前校验 generation 与 `inFlight`，期间
 *     任何新登记 ⇒ 本次 ping 撤销（不发送、不排下一次）；
 *   · **限额硬顶**：`min(配置上限, k_max)` 次 + `sessionBudgetUsd` + TTL 窗口；触顶即
 *     从表里移除（不再 ping，自然变冷，唤醒走冷压链路）；
 *   · **零污染**：ping 请求 = 业务前缀原样 + 断点之后的极短探针，响应**丢弃**：不写
 *     `state.messages`、不推 UI 事件、不执行 tool_calls（`tools` 原样保留只为不破坏
 *     缓存前缀，见 [[pingParams]]）；
 *   · **默认不发**：`mode != active` 时 `tick` 只记账（[[CacheGovernanceMetrics]]），
 *     一个 HTTP 请求都不发（作者令「严禁默认发保活请求」）。
 *
 * 时钟与发送面全部注入（[[KeepWarmRuntime.create]] 的 `clockMs` / `send`），spec 用
 * 虚拟时钟 + 假 adapter 驱动：零真实等待、零真实请求。
 */
object KeepWarmRuntime:

  private[llm] val logger = NebflowLogger.forName("nebflow.llm.keep-warm")

  /** 探针正文（置于断点之后；越短越好，只用于「发起一次免工具请求」）。 */
  val ProbeText: String = "keepalive"

  /** 供应商 TTL 未知时的保守窗口（与实测 prompt 缓存衰减口径一致：~30min）。 */
  val FallbackTtlMs: Long = 30L * 60L * 1000L

  /** 会话登记项（登记时的业务事实；不含任何可变调度状态）。 */
  final case class Registration(
    sessionId: String,
    role: CacheWarming.Role,
    providerId: String,
    model: String,
    prefixTokens: Long,
    /** 条件唤醒收益概率（调用方注入；无据时 ≤ 0.5 且只会进 shadow）。 */
    wakeProbability: Double,
    expectedNextBusinessMs: Option[Long],
    /** 已构造好的保活请求（前缀与业务逐字一致，仅追加探针 + 小输出帽）。 */
    ping: nebflow.llm.kernel.LlmKernel.KernelCall,
    /** 业务状态（等待态才可能被登记；硬闸仍在决策面复核）。 */
    state: CacheWarming.SessionState = CacheWarming.WaitingChildReturn
  )

  private final case class Entry(
    reg: Registration,
    generation: Long,
    registeredAtMs: Long,
    nextPingAtMs: Long,
    warms: Int,
    spentUsd: BigDecimal,
    inFlight: Boolean
  )

  /** 一次 tick 的结果（供指标/日志与 spec 判据使用）。 */
  final case class TickResult(
    decisions: List[(String, CacheWarming.Decision)],
    sent: List[String],
    dropped: List[(String, String)]
  )

  /**
   * 从业务请求派生保活请求：**前缀逐字不变**，只在尾部追加探针并压小输出上限。
   * 任何会改变前缀的字段（messages / systemStable / tools / thinking / model）都不动。
   */
  def pingParams(base: SendMessageParams): SendMessageParams =
    base.copy(
      requestOnlyContext = base.requestOnlyContext :+ Message(MessageRole.User, Left(ProbeText)),
      maxTokensOverride = Some(64)
    )

  /** 发送面类型（生产 = `LlmKernel.run`：同一条候选解析/过闸/计量路径）。 */
  type SendFn = nebflow.llm.kernel.LlmKernel.KernelCall => IO[Either[String, Unit]]

  /** 造一个可运行的运行时（生产装配点自行注入真实 send / clock）。 */
  def create(
    cfg: CacheGovernanceConfig,
    table: ModelPricingTable,
    ledger: CacheWarming.Ledger = new CacheWarming.Ledger(),
    send: SendFn = _ => IO.pure(Right(())),
    clockMs: () => Long = () => System.currentTimeMillis()
  ): KeepWarmRuntime =
    new KeepWarmRuntime(cfg, table, ledger, send, clockMs)

  // ── 生产装配（唯一登记点 = LlmKernel.meter；未安装 ⇒ 零动作）───────────

  @volatile private var current: Option[KeepWarmRuntime] = None

  def install(rt: KeepWarmRuntime): Unit = current = Some(rt)

  def uninstall(): Unit = current = None

  def installed: Option[KeepWarmRuntime] = current

  /**
   * 业务调用完成后的**唯一登记点**（`LlmKernel.meter`）。零价格域 ⇒ 不登记；
   * `mode = off` ⇒ 不登记；其余情况登记一次（覆盖旧条目 = 撤销旧计划）。
   *
   * 角色按会话身份字面量判定（`dispatcher-*` / `subagent-*` / 其余 = 主链），这是
   * **保守启发式**：判错只会改变适用哪条上限/硬闸，永远不会绕过经济门与价格闭锁。
   */
  def observeBusinessCall(
    call: nebflow.llm.kernel.LlmKernel.KernelCall,
    outcome: Option[nebflow.llm.kernel.LlmKernel.KernelReply]
  ): Unit =
    val rtOpt = current
    val business = call.meterKind == nebflow.llm.kernel.LlmKernel.MeterKind.Business
    if rtOpt.isEmpty || !business then ()
    else
      val rt = rtOpt.get
      val cfg = rt.config
      if cfg.keepWarm.mode == KeepWarmMode.Off then ()
      else
        for
          reply <- outcome
          sid <- call.sessionId
          u <- reply.usage
          if u.inputTokens > 0
          role = roleOf(sid, call.agentId)
          // 持久 Bot 的显式 allowlist 闸（设计 §1.1 角色矩阵）：渠道长期静默默认不保活，
          // 只有配置里显式列入的高频定时任务才登记。
          if botAllowed(role, sid, call.agentId, cfg.keepWarm.botAllowlist)
        do
          rt.register(
            Registration(
              sessionId = sid,
              role = role,
              providerId = reply.providerId,
              model = reply.model,
              prefixTokens = u.inputTokens.toLong,
              wakeProbability = cfg.keepWarm.defaultWakeProbability,
              expectedNextBusinessMs = None,
              ping = probeCall(call),
              // 主会话/kernel 的「纯空闲不保温」由硬闸兜住；这里登记的是
              // 「本回合最后一次业务请求之后可能等待」的保守事实。
              state = CacheWarming.WaitingChildReturn
            )
          )

  /** 保活请求 = 原调用 **逐字** 换装：同一 prefix 声明、同一候选来源、同一断点策略。 */
  def probeCall(call: nebflow.llm.kernel.LlmKernel.KernelCall): nebflow.llm.kernel.LlmKernel.KernelCall =
    call.copy(
      requestOnlyContext = call.requestOnlyContext :+ Message(MessageRole.User, Left(ProbeText)),
      maxTokensOverride = Some(64),
      meterKind = nebflow.llm.kernel.LlmKernel.MeterKind.Probe
    )

  /**
   * 持久 Bot 的登记闸：未列入 `botAllowlist` 的身份**根本不登记**（零条目、零决策，
   * 不靠后续硬闸兜）。身份按 sessionId / agentId 做大小写不敏感的精确匹配；其它角色
   * 不受此闸影响（等待态 Kernel / Dispatcher / delegate 是设计指定的高价值对象）。
   */
  private def botAllowed(
    role: CacheWarming.Role,
    sessionId: String,
    agentId: Option[String],
    allow: List[String]
  ): Boolean =
    if role != CacheWarming.PersistentBot then true
    else
      val allowSet = allow.map(_.trim.toLowerCase).filter(_.nonEmpty).toSet
      (sessionId :: agentId.toList).exists(id => allowSet.contains(id.toLowerCase))

  private def roleOf(sessionId: String, agentId: Option[String]): CacheWarming.Role =
    val id = s"$sessionId|${agentId.getOrElse("")}".toLowerCase
    if sessionId.startsWith("dispatcher-") then CacheWarming.Dispatcher
    else if sessionId.startsWith("subagent-") || agentId.exists(_.startsWith("subagent-")) || id.contains("node-") then
      CacheWarming.SubagentOrNode
    else if sessionId.startsWith("delegate-") then CacheWarming.ParentAwaitingChild
    else if id.contains("scheduled") || id.contains("bot") then CacheWarming.PersistentBot
    else CacheWarming.MainOrKernel

/**
 * 可变运行时（单实例/进程；状态全在内存，重启清零 ⇒ 不复活过期保活）。
 * 所有状态变更都在 `lock` 内，网络面在锁外——发送期间不阻塞登记/取消。
 */
final class KeepWarmRuntime(
  cfgRef: CacheGovernanceConfig,
  table: ModelPricingTable,
  ledger: CacheWarming.Ledger,
  send: KeepWarmRuntime.SendFn,
  clockMs: () => Long
):

  import KeepWarmRuntime.*

  private val lock = new Object
  private val entries = mutable.LinkedHashMap.empty[String, Entry]
  private final case class SessionFailure(untilMs: Long, cooldownMs: Long, reason: String)
  private val retryCooldownHistory = mutable.Map.empty[String, Long]
  private val failureRegistrations = mutable.Map.empty[String, Registration]
  private val sessionFailures = mutable.Map.empty[String, SessionFailure]
  private val globalFailures = mutable.Queue.empty[(Long, String)]
  private var globalLockoutUntilMs = 0L
  private var globalLockoutReason = ""
  private var generationCounter = 0L
  @volatile private var cfg = cfgRef

  def config: CacheGovernanceConfig = cfg

  /** 配置热更（`cacheGovernance` 节重载）。 */
  def reconfigure(next: CacheGovernanceConfig): Unit = lock.synchronized { cfg = next }

  /**
   * 业务请求结束后登记（**登记即续约**）：覆盖旧条目 ⇒ 旧计划的 ping 自动撤销。
   * 返回新 generation（测试/日志可用）。
   */
  def register(reg: Registration): Long = lock.synchronized {
    failureRegistrations.remove(reg.sessionId)
    sessionFailures.remove(reg.sessionId)
    retryCooldownHistory.remove(reg.sessionId)
    generationCounter += 1
    val now = clockMs()
    val tauEff = tauEffMs(reg)
    entries.update(
      reg.sessionId,
      Entry(reg, generationCounter, now, now + tauEff, 0, BigDecimal(0), inFlight = false)
    )
    generationCounter
  }

  /** 显式撤销（终态 / frozen / 任务结束）。 */
  def cancel(sessionId: String): Unit = lock.synchronized { entries.remove(sessionId); () }

  def cancelAll(): Unit = lock.synchronized { entries.clear() }

  def size: Int = lock.synchronized(entries.size)

  final case class LockoutState(
    sessionCount: Int,
    sessionReason: Option[String],
    globalReason: Option[String],
    retryAtMs: Option[Long]
  )

  private[llm] final case class FailureStatus(
    sessionCount: Int,
    sessionReason: Option[String],
    globalReason: Option[String],
    retryAtMs: Option[Long]
  )

  def lockoutState: LockoutState = lock.synchronized {
    val now = clockMs()
    val liveFailures = sessionFailures.values.filter(_.untilMs > now).toList
    val sessionRetryAt =
      sessionFailures.values.filter(_.untilMs != Long.MaxValue).map(_.untilMs).toList.sorted.headOption
    LockoutState(
      liveFailures.size,
      liveFailures.headOption.map(_.reason),
      Option.when(globalLockoutUntilMs > now)(globalLockoutReason),
      Option.when(globalLockoutUntilMs > now)(globalLockoutUntilMs).orElse(sessionRetryAt)
    )
  }

  def sessionRetryAtMs: Option[Long] = lock.synchronized {
    sessionFailures.values.filter(_.untilMs != Long.MaxValue).map(_.untilMs).toList.sorted.headOption
  }

  def failureReason: Option[String] = lock.synchronized {
    val now = clockMs()
    Option
      .when(globalLockoutUntilMs > now)(globalLockoutReason)
      .orElse(
        sessionFailures.values.find(_.untilMs > now).map(_.reason)
      )
  }

  def retryNow(): Unit = lock.synchronized {
    failureRegistrations.foreach { case (sid, reg) =>
      generationCounter += 1
      entries.update(sid, Entry(reg, generationCounter, clockMs(), clockMs(), 0, BigDecimal(0), inFlight = false))
    }
    globalLockoutUntilMs = 0L
    globalLockoutReason = ""
    sessionFailures.clear()
    retryCooldownHistory.clear()
    globalFailures.clear()
    val now = clockMs()
    entries.keys.toList.foreach { id =>
      entries.get(id).foreach(e => entries.update(id, e.copy(nextPingAtMs = now, inFlight = false)))
    }
  }

  /** 测试/读数面：`(登记项, 已发次数, 下次 ping 时刻)`。 */
  def entryOf(sessionId: String): Option[(Registration, Int, Long)] = lock.synchronized {
    entries.get(sessionId).map(e => (e.reg, e.warms, e.nextPingAtMs))
  }

  private def ttlMsOf(reg: Registration): Long =
    table
      .resolve(reg.providerId, reg.model, route = "")
      .flatMap(_.ttlSec)
      .map(_ * 1000L)
      .getOrElse(FallbackTtlMs)
      .max(1_000L)

  private def tauEffMs(reg: Registration): Long =
    math.max(1_000L, ttlMsOf(reg) - cfg.keepWarm.guardWindowSec * 1000L)

  private def economicsOf(reg: Registration): Economics =
    val base = table
      .resolve(reg.providerId, reg.model, route = "")
      .map(p => Economics.fromPricing(p))
      .getOrElse(Economics())
    base.copy(
      safetyMargin = cfg.keepWarm.safetyMargin,
      maxWarmsPerSession = cfg.keepWarm.maxWarmsPerSession,
      budgetUsd = Some(cfg.keepWarm.sessionBudgetUsd),
      guardMs = cfg.keepWarm.guardWindowSec * 1000L
    )

  /** 会话级账本视图（k_max 与预算按本会话计数，不混全局）。 */
  private def scopedLedger(sessionId: String, entry: Entry): CacheWarming.Ledger =
    val l = new CacheWarming.Ledger()
    var i = 0
    while i < entry.warms do
      l.recordWarm(sessionId, entry.registeredAtMs, entry.spentUsd / BigDecimal(math.max(1, entry.warms)))
      i += 1
    l

  /** 单步调度。默认（shadow/off）**零发送**；只有 active 且门全过才调用 `send`。 */
  def tick(): IO[TickResult] =
    val now = clockMs()
    val dueNow = lock.synchronized {
      globalFailures.dequeueAll(_._1 < now - cfg.keepWarm.globalFailureWindowMs)
      if globalLockoutUntilMs <= now then
        globalLockoutUntilMs = 0L
        globalLockoutReason = ""
      if globalLockoutUntilMs > now then Nil
      else
        val expired = sessionFailures.toList.filter { case (_, failure) =>
          failure.untilMs != Long.MaxValue && failure.untilMs <= now
        }
        expired.foreach { case (sid, failure) =>
          failureRegistrations.get(sid).foreach { reg =>
            generationCounter += 1
            entries.update(sid, Entry(reg, generationCounter, now, now, 0, BigDecimal(0), inFlight = false))
          }
          sessionFailures.remove(sid)
          failureRegistrations.remove(sid)
          ()
        }
        entries.values.toList.filter(e =>
          !e.inFlight && now >= e.nextPingAtMs && !sessionFailures.get(e.reg.sessionId).exists(_.untilMs > now)
        )
    }
    val decisions = mutable.ListBuffer.empty[(String, CacheWarming.Decision)]
    val sent = mutable.ListBuffer.empty[String]
    val dropped = mutable.ListBuffer.empty[(String, String)]

    dueNow
      .foldLeft(IO.unit) { (acc, entry) =>
        acc *> handleOne(entry, now, decisions, sent, dropped)
      }
      .map { _ =>
        decisions.foreach { case (sid, dec) =>
          CacheGovernanceMetrics.recordDecision(roleOf(sid), dec)
        }
        TickResult(decisions.toList, sent.toList, dropped.toList)
      }

  private def failureCategory(reason: String): String =
    val text = reason.toLowerCase
    if text.contains("timeout") || text.contains("timed out") then "provider-timeout"
    else if text.contains("429") || text.contains("rate") || text.contains("limit") then "provider-rate-limit"
    else if text.contains("401") || text.contains("403") || text.contains("auth") || text.contains("credential") then
      "provider-authentication"
    else "provider-error"

  private def recordFailure(sessionId: String, reason: String, now: Long): Unit =
    val cooldown = retryCooldownHistory
      .get(sessionId)
      .map(previous => math.min(previous * 2, 3_600_000L))
      .getOrElse(cfg.keepWarm.failureCooldownMs)
    retryCooldownHistory.update(sessionId, cooldown)
    entries.remove(sessionId).foreach { entry => failureRegistrations.update(sessionId, entry.reg) }
    sessionFailures.update(sessionId, SessionFailure(now + cooldown, cooldown, failureCategory(reason)))
    globalFailures.enqueue(now -> failureCategory(reason))
    while globalFailures.nonEmpty && globalFailures.front._1 < now - cfg.keepWarm.globalFailureWindowMs do
      globalFailures.dequeue()
    if globalFailures.size >= cfg.keepWarm.globalFailureThreshold then
      globalLockoutUntilMs = now + cfg.keepWarm.globalFailureCooldownMs
      globalLockoutReason = globalFailures.last._2

  private def roleOf(sessionId: String): String = lock.synchronized {
    entries.get(sessionId).map(_.reg.role.name).getOrElse("unknown")
  }

  private def handleOne(
    snapshot: Entry,
    now: Long,
    decisions: mutable.ListBuffer[(String, CacheWarming.Decision)],
    sent: mutable.ListBuffer[String],
    dropped: mutable.ListBuffer[(String, String)]
  ): IO[Unit] =
    val reg = snapshot.reg
    val econ = economicsOf(reg)
    val cand = CacheWarming.Candidate(
      sessionId = reg.sessionId,
      role = reg.role,
      state = reg.state,
      contextTokens = reg.prefixTokens,
      coldBeforeNextBusinessProbability = reg.wakeProbability,
      expectedNextBusinessMs = reg.expectedNextBusinessMs,
      idleMs = now - snapshot.registeredAtMs
    )
    val active = cfg.keepWarmSendsEnabled
    val decision = CacheWarming.decide(cand, econ, scopedLedger(reg.sessionId, snapshot), now, active = active)
    decisions += (reg.sessionId -> decision)

    decision match
      case CacheWarming.WarmSend(_, cost, _) =>
        // 发前再校验：期间有新登记（唤醒/换路由）⇒ 撤销本次
        val claimed = lock.synchronized {
          entries.get(reg.sessionId) match
            case Some(e) if e.generation == snapshot.generation && !e.inFlight =>
              entries.update(reg.sessionId, e.copy(inFlight = true))
              true
            case _ => false
        }
        if !claimed then IO.unit
        else
          send(reg.ping).attempt
            .map {
              case Right(Right(_)) =>
                sent += reg.sessionId
                ledger.recordWarm(reg.sessionId, now, cost)
                lock.synchronized {
                  sessionFailures.remove(reg.sessionId)
                  failureRegistrations.remove(reg.sessionId)
                  retryCooldownHistory.remove(reg.sessionId)
                  ()
                }
                CacheGovernanceMetrics.recordWarmSent(reg.role.name, cost)
                lock.synchronized {
                  entries.get(reg.sessionId).filter(_.generation == snapshot.generation).foreach { e =>
                    val warms = e.warms + 1
                    val spent = e.spentUsd + cost
                    val capReached = warms >= cfg.keepWarm.maxWarmsPerSession ||
                      spent >= cfg.keepWarm.sessionBudgetUsd
                    if capReached then
                      entries.remove(reg.sessionId)
                      dropped += (reg.sessionId -> "cap-reached-after-send")
                      ()
                    else
                      entries.update(
                        reg.sessionId,
                        e.copy(warms = warms, spentUsd = spent, nextPingAtMs = now + tauEffMs(reg), inFlight = false)
                      )
                      ()
                  }
                }
                ()
              case Right(Left(reason)) =>
                lock.synchronized { recordFailure(reg.sessionId, reason, now); () }
                dropped += (reg.sessionId -> s"send-failed:${failureCategory(reason)}")
                ()
              case Left(err) =>
                val reason = err.getClass.getSimpleName
                lock.synchronized { recordFailure(reg.sessionId, reason, now); () }
                dropped += (reg.sessionId -> s"send-error:${failureCategory(reason)}")
                ()
            }
            .handleError { case err =>
              lock.synchronized { entries.remove(reg.sessionId); () }
              dropped += (reg.sessionId -> s"send-unexpected:${err.getClass.getSimpleName}")
              ()
            }
      case CacheWarming.NoWarm(reason) =>
        // 硬闸/负收益/触顶 ⇒ 撤销本会话剩余计划（自然变冷，唤醒走冷压）
        lock.synchronized { entries.remove(reg.sessionId); () }
        dropped += (reg.sessionId -> s"no-warm:$reason")
        IO.unit
      case CacheWarming.WarmShadow(_, _, _) =>
        // shadow：不发、排下一次（保持观测连续）
        lock.synchronized {
          entries.get(reg.sessionId).filter(_.generation == snapshot.generation).foreach { e =>
            entries.update(reg.sessionId, e.copy(nextPingAtMs = now + tauEffMs(reg)))
          }
        }
        IO.unit

  /** 常驻循环（active 模式才值得启动；`stop` 完成、或本实例被 [[KeepWarmRuntime.install]] 替换即停）。 */
  def runForever(stop: IO[Unit]): IO[Unit] =
    def loop: IO[Unit] =
      tick()
        .handleErrorWith(e =>
          IO(logger.warnSync(s"keep-warm tick failed: ${e.getClass.getSimpleName}: ${e.getMessage}"))
        ) *> IO.sleep(cfg.keepWarm.tickMs.millis) *>
        (if KeepWarmRuntime.installed.contains(this) then loop else IO.unit)
    loop.race(stop).void
