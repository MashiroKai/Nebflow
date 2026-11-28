package nebflow.llm

import nebflow.agent.CacheWarming
import nebflow.shared.{NebflowLogger, TokenUsage}

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.{AtomicLong, AtomicReference}

import scala.jdk.CollectionConverters.*

/**
 * 缓存治理可观测面（cache-keepwarm 批 2026-11-28）——设计 §4.4「核心可观测指标」的
 * 实装面，挂在既有 [[CacheStats]] / [[CacheAttribution]] **之外**，不改它们的口径。
 *
 * 三个必须分开的账（作者令 2026-11-28「本批观测必须区分未知/缺报与真未命中」）：
 *
 *   · [[HitEvidence.Hit]] / [[HitEvidence.PartialHit]]：真的有缓存读回；
 *   · [[HitEvidence.TrueMiss]]：usage 明确上报 `cached_tokens=0` **且**已过供应商
 *     TTL（冷态成立）——这是「真未命中」，可以作为 TTL/折扣的校准证据；
 *   · [[HitEvidence.Unreported]]：usage 缺失或该渠道不上报 `cached_tokens`
 *     （`Irical*` 中转常见）——**不是未命中**，不许进命中率分母、不许当作冷态证据；
 *   · [[HitEvidence.SuspectedUpstreamRegression]]：usage 上报 0 但**仍在 TTL 内**
 *     （idle < τ_eff）——按 2026-11-28 只读审查（`D:/stand-tmp/audit-cache-hit-rate/
 *     progress.md`、`D:/stand-tmp/audit-spider-unresponsive-20261128/report.md`）的
 *     结论，这更像上游 ~90–95K 上下文静默回退/截断（`delegate-nebflow-db3baa78`
 *     连续 270 轮 `cr=0`、`d7c3cb54` 每次 Turn 2 回到 94.9K），**不是 TTL 到期**。
 *     本批只「标记」，不据此判冷、不改 failover（异常→假设，待受控验证）。
 *
 * 保活账：`cache_keepwarm_decision_total{role,decision,reason}` 与
 * `cache_keepwarm_net_savings_usd`（shadow 估算与 active 实测分列）。默认模式下
 * 只有 shadow 估算行——**零真实请求**也能读数。
 */
object CacheGovernanceMetrics:

  private val logger = NebflowLogger.forName("nebflow.llm.cache-governance-metrics")

  /** 聚合发射闸（同 CacheStats 的双闸形态：单数或时间窗，先到先发）。 */
  private[llm] val EmitEveryRequests = 200L
  private[llm] val EmitWindowMs = 15L * 60 * 1000L

  enum HitEvidence:
    case Hit
    case PartialHit
    case TrueMiss
    case Unreported
    case SuspectedUpstreamRegression

    def name: String = this match
      case Hit => "hit"
      case PartialHit => "partial-hit"
      case TrueMiss => "true-miss"
      case Unreported => "unreported"
      case SuspectedUpstreamRegression => "suspected-upstream-regression"

  /** 决策计数键：`role|decision|reason`（低基数，够做分布读数）。 */
  final case class DecisionKey(role: String, decision: String, reason: String):
    override def toString: String = s"$role|$decision|$reason"

  final case class Snapshot(
    decisions: Map[String, Long],
    shadowWarmsWanted: Long,
    shadowCostUsd: BigDecimal,
    shadowAvoidableUsd: BigDecimal,
    activeWarmsSent: Long,
    activeCostUsd: BigDecimal,
    evidence: Map[String, Long],
    coldPreCompactRuns: Map[String, Long],
    coldPreCompactTokensSaved: Long
  )

  private val decisions = new ConcurrentHashMap[String, AtomicLong]()
  private val evidence = new ConcurrentHashMap[String, AtomicLong]()
  private val coldRuns = new ConcurrentHashMap[String, AtomicLong]()
  private val shadowWarmsWanted = new AtomicLong(0L)
  private val activeWarmsSent = new AtomicLong(0L)
  private val shadowCost = new AtomicReference[BigDecimal](BigDecimal(0))
  private val shadowAvoidable = new AtomicReference[BigDecimal](BigDecimal(0))
  private val activeCost = new AtomicReference[BigDecimal](BigDecimal(0))
  private val coldTokensSaved = new AtomicLong(0L)
  private val totalObservations = new AtomicLong(0L)

  private val lock = new Object
  private var lastEmitAtMs: Long = 0L
  private var lastEmitted: Long = 0L

  /** 时钟注入点（spec 模拟时间窗专用；生产 = 系统时钟）。 */
  private[llm] var clockMs: () => Long = () => System.currentTimeMillis()

  private def bump(map: ConcurrentHashMap[String, AtomicLong], key: String): Unit =
    map.computeIfAbsent(key, _ => new AtomicLong(0L)).incrementAndGet()
    ()

  /** 决策记账（[[CacheWarming.evaluate]] / `decide` 的调用点）。 */
  def recordDecision(role: String, decision: CacheWarming.Decision): Unit =
    val (kind, cost, avoidable) = decision match
      case CacheWarming.NoWarm(reason) =>
        bump(decisions, DecisionKey(role, "no-warm", reason).toString)
        ("no-warm", BigDecimal(0), BigDecimal(0))
      case CacheWarming.WarmShadow(reason, c, s) =>
        bump(decisions, DecisionKey(role, "shadow", reason).toString)
        shadowWarmsWanted.incrementAndGet()
        shadowCost.updateAndGet(_ + c)
        shadowAvoidable.updateAndGet(_ + s)
        ("shadow", c, s)
      case CacheWarming.WarmSend(reason, c, s) =>
        bump(decisions, DecisionKey(role, "send", reason).toString)
        activeWarmsSent.incrementAndGet()
        activeCost.updateAndGet(_ + c)
        ("send", c, s)
    totalObservations.incrementAndGet()
    maybeEmit()
    val _ = kind

  /** active 模式实际发出的一次保活（成本按实测/估算入账，与决策账分开）。 */
  def recordWarmSent(role: String, costUsd: BigDecimal): Unit =
    bump(decisions, DecisionKey(role, "sent", "keepalive-request").toString)
    activeWarmsSent.incrementAndGet()
    activeCost.updateAndGet(_ + costUsd)
    maybeEmit()

  /** 冷压结果记账（`cold_precompact_runs_total{outcome}` + 节省 token）。 */
  def recordColdPreCompact(outcome: String, tokensSaved: Long): Unit =
    bump(coldRuns, outcome)
    if tokensSaved > 0L then coldTokensSaved.addAndGet(tokensSaved)
    maybeEmit()

  /**
   * 缓存证据分类（见类注释的四分法）。**纯函数**：给定 usage / 空闲时长 / TTL 就能
   * 定级，不读全局状态。
   */
  def classifyEvidence(
    usage: Option[TokenUsage],
    idleMs: Option[Long],
    ttlSec: Option[Long],
    guardMs: Long = 30_000L
  ): HitEvidence =
    usage match
      case None => HitEvidence.Unreported
      case Some(u) =>
        val read = u.cacheReadTokens
        val input = u.inputTokens
        read match
          case None => HitEvidence.Unreported // 渠道不上报 cached_tokens ⇒ 不是未命中
          case Some(0) =>
            val coldWindow = ttlSec.filter(_ > 0L).map(t => t * 1000L - guardMs)
            idleMs match
              case Some(idle) if coldWindow.exists(idle < _) => HitEvidence.SuspectedUpstreamRegression
              case _ => HitEvidence.TrueMiss
          case Some(r) if input > 0 && r * 2 >= input => HitEvidence.Hit
          case Some(_) => HitEvidence.PartialHit

  /** 观测入口：分类并计数（不产生任何网络/落盘副作用）。 */
  def observeEvidence(
    providerId: String,
    model: String,
    usage: Option[TokenUsage],
    idleMs: Option[Long],
    ttlSec: Option[Long],
    guardMs: Long = 30_000L
  ): HitEvidence =
    val e = classifyEvidence(usage, idleMs, ttlSec, guardMs)
    bump(evidence, s"${e.name}|$providerId/$model")
    totalObservations.incrementAndGet()
    maybeEmit()
    e

  /** 聚合行发射（同 CacheStats 双闸；`force` 供测试/手动打点）。 */
  def maybeEmit(force: Boolean = false): Unit = lock.synchronized {
    val now = clockMs()
    val n = totalObservations.get()
    if lastEmitAtMs == 0L && n > 0L then lastEmitAtMs = now
    val due =
      force || n - lastEmitted >= EmitEveryRequests ||
        (lastEmitAtMs > 0L && n > lastEmitted && now - lastEmitAtMs >= EmitWindowMs)
    if !due then ()
    else
      val snap = snapshot
      val topDecisions = snap.decisions.toList.sortBy(-_._2).take(4).map { case (k, v) => s"$k=$v" }.mkString(", ")
      val ev = snap.evidence.toList.sortBy(-_._2).take(4).map { case (k, v) => s"$k=$v" }.mkString(", ")
      logger.infoSync(
        s"cache-governance: decisions(n=${snap.decisions.values.sum}) shadow-wanted=${snap.shadowWarmsWanted} " +
          s"shadow-cost=$$${snap.shadowCostUsd.setScale(5, BigDecimal.RoundingMode.HALF_UP)} " +
          s"shadow-avoidable=$$${snap.shadowAvoidableUsd.setScale(5, BigDecimal.RoundingMode.HALF_UP)} " +
          s"sent=${snap.activeWarmsSent} active-cost=$$${snap.activeCostUsd.setScale(5, BigDecimal.RoundingMode.HALF_UP)} " +
          s"| evidence: $ev | top decisions: $topDecisions" +
          (if snap.coldPreCompactRuns.nonEmpty then
             s" | cold-precompact: ${snap.coldPreCompactRuns.toList.sortBy(-_._2).map { case (k, v) => s"$k=$v" }.mkString(", ")} " +
               s"saved=${snap.coldPreCompactTokensSaved}t"
           else "")
      )
      lastEmitAtMs = now
      lastEmitted = n
  }

  def snapshot: Snapshot =
    def toMap(m: ConcurrentHashMap[String, AtomicLong]): Map[String, Long] =
      m.asScala.toList.map { case (k, v) => k -> v.get() }.toMap
    Snapshot(
      decisions = toMap(decisions),
      shadowWarmsWanted = shadowWarmsWanted.get(),
      shadowCostUsd = shadowCost.get(),
      shadowAvoidableUsd = shadowAvoidable.get(),
      activeWarmsSent = activeWarmsSent.get(),
      activeCostUsd = activeCost.get(),
      evidence = toMap(evidence),
      coldPreCompactRuns = toMap(coldRuns),
      coldPreCompactTokensSaved = coldTokensSaved.get()
    )

  /** 测试钩子（真实引擎不调用）。 */
  private[llm] def resetForTest(): Unit = lock.synchronized {
    decisions.clear(); evidence.clear(); coldRuns.clear()
    shadowWarmsWanted.set(0L); activeWarmsSent.set(0L)
    shadowCost.set(BigDecimal(0)); shadowAvoidable.set(BigDecimal(0)); activeCost.set(BigDecimal(0))
    coldTokensSaved.set(0L); totalObservations.set(0L)
    lastEmitAtMs = 0L; lastEmitted = 0L
  }

end CacheGovernanceMetrics
