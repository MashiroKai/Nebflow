package nebflow.agent

import nebflow.llm.{ModelPricing, PriceSource, RenewalSupport, CacheScheme}
import nebflow.shared.NebflowLogger

import scala.collection.mutable

/**
 * Stand 场景低成本保温——**决策面**（cache-warmup 批 2026-11-06 起；cache-keepwarm
 * 批 2026-11-28 校正计费口径与收益门，并补齐 k_max / Δt_max / T_min 边界）。
 *
 * 两层分清（方案 §四 开篇）：actor/session 驻留复用是**本地零请求**；供应商 KV
 * 续租**可能收费/占并发额度**。本模块只做后者（前者由引擎既有生命周期承担）。
 *
 * ## 本批（2026-11-28）对既有实现的更正
 *
 * 1. **保活成本口径修正**（设计 §2.1.3）：原 `warmCostUsd` 把整个前缀按
 *    `cacheWritePerMTok` 计费，Anthropic 高估约 12.5×（1.25/0.10）。未过期窗口内
 *    续租时前缀命中的是**已有缓存**，按 `cacheReadPerMTok` 计费；只有极短的探针
 *    追加（[[PingProbeTokens]]）按未命中输入价 → 首次建缓存/超窗后的冷重建才付
 *    `cacheWritePerMTok`。修正后的单次成本 =
 *    `T·P_read + Δ_ping·P_in + O_ping·P_out`。
 * 2. **冷读惩罚按缓存机制分档**（设计 §2.3.2）：显式 ephemeral（有写入溢价）⇒
 *    `T·(P_write − P_read)`；自动前缀/长 TTL ⇒ `T·(P_in − P_read)`。
 * 3. **盈亏平衡判据单点化**：设计 §2.3.4 与既有「累计保温 ≥ 单次冷读 ⇒ 拒」是同一
 *    判据的两次实现 ⇒ 合并为 `k_max` 单点（[[Limits.kMax]]），删除重复的累计比较。
 * 4. **未知即失败闭锁**：价格 / TTL / 续租能力任一未知 ⇒ 只能 shadow（[[PriceSource]]
 *    与 [[RenewalSupport]]）；`Reference`（官方牌价用在未核价的中转上）**永不驱动真实
 *    发送**——「标价 ≠ 实付」，中转没有实账时不硬填（作者令 2026-11-28）。
 *
 * ## 角色策略（author 补充令 §四.9 逐条；本批新增 [[PersistentBot]]）
 *
 *   · 主会话/kernel（[[MainOrKernel]]）：有新输入自然续用，纯空闲不自动花钱保温；
 *   · 持久 Bot / 定时会话（[[PersistentBot]]）：空闲默认零保温；只有显式列入
 *     `botAllowlist` 的高频定时任务才在等待态被登记（登记由调度侧决定）；
 *   · 等待活跃子任务返回且上下文大：候选（过收益门）；
 *   · dispatcher：仅任务未终态且有 running 子任务/可预测回报；
 *   · subagent/node：频繁工具往返时真实请求已续用 ⇒ 禁止重复预热；
 *   · blocked/frozen/取消/结束/owner-gone 不保温；终态立即取消计划。
 *
 * ## 结构纪律（本批不变）
 *
 * `evaluate` 仍**结构性不产 WarmSend**（无发送器入参）；真实发送由
 * [[decide]] 依据配置（`mode = active`）把 [[WarmShadow]] 升格为 [[WarmSend]]。
 * 因此纯决策面可被单测穷举而不产生任何网络副作用。
 *
 * 运行入口：`sbt "Test/testOnly nebflow.agent.CacheWarmingSpec"`（既有）+ 本批新增
 * `CacheWarmingGovernanceSpec`。
 */
object CacheWarming:

  private val logger = NebflowLogger.forName("nebflow.agent.cache-warming")

  /** 保温探针输入（tokens）：最小无害追加，置于断点之后（设计 §2.3.1 取 15）。 */
  val PingProbeTokens: Long = 15L

  /** 保温输出预算（tokens）：兼容 thinking 预算与各厂商 max_tokens 下限（设计取 64）。 */
  val PingOutputTokens: Long = 64L

  // ── 模型 ──────────────────────────────────────────────────────────────

  sealed trait Role:
    def name: String

  case object MainOrKernel extends Role:
    val name = "main-or-kernel"

  /** 持久 Bot / 定时会话（SocialChannels / ScheduledTaskActor）——本批新增。 */
  case object PersistentBot extends Role:
    val name = "persistent-bot"

  case object Dispatcher extends Role:
    val name = "dispatcher"

  case object ParentAwaitingChild extends Role:
    val name = "parent-awaiting-child"

  case object SubagentOrNode extends Role:
    val name = "subagent-or-node"

  object Role:

    def parse(s: String): Option[Role] = s.trim.toLowerCase.replace('_', '-') match
      case "main-or-kernel" | "root" | "kernel" => Some(MainOrKernel)
      case "persistent-bot" | "bot" | "scheduled" => Some(PersistentBot)
      case "dispatcher" => Some(Dispatcher)
      case "parent-awaiting-child" | "parent" => Some(ParentAwaitingChild)
      case "subagent-or-node" | "subagent" | "node" => Some(SubagentOrNode)
      case _ => None

  sealed trait SessionState:
    def name: String

  /** 活跃工具往返——真实请求已在续租供应商 KV。 */
  case object ActiveToolRoundTrip extends SessionState:
    val name = "active-tool-roundtrip"

  /** 用户纯空闲（无活任务、无可预测回报）。 */
  case object IdleUser extends SessionState:
    val name = "idle-user"

  /** 等待活跃子任务返回（大上下文、回报可预测）。 */
  case object WaitingChildReturn extends SessionState:
    val name = "waiting-child-return"

  /** blocked / frozen / owner-gone。 */
  case object BlockedOrFrozen extends SessionState:
    val name = "blocked-or-frozen"

  /** 终态（完成/取消）——立即取消计划，零补发。 */
  case object Terminal extends SessionState:
    val name = "terminal"

  /** 新建短叶子会话（输入快速增长中）。 */
  case object FreshShortLeaf extends SessionState:
    val name = "fresh-short-leaf"

  /** 长 Bash/人工等待，但预计会恢复的活跃节点。 */
  case object LongWaitExpectedResume extends SessionState:
    val name = "long-wait-expected-resume"

  final case class Candidate(
    sessionId: String,
    role: Role,
    state: SessionState,
    /** 可复用前缀 token 数（持久历史+system+tools 的估算）。 */
    contextTokens: Long,
    /**
     * **条件唤醒收益概率**（0-1，调用方注入，不猜）：下一次业务调用真的发生并真的
     * 吃到冷读惩罚的联合概率 = `P(唤醒) × P(未命中) × P(续租有效)`。调度侧无据时
     * 传 0.5 以下并只用于 shadow；active 必须由调用方给出有依据的估计。
     */
    coldBeforeNextBusinessProbability: Double,
    expectedNextBusinessMs: Option[Long],
    /** 距上次真实业务请求的 ms（虚拟时钟注入）。 */
    idleMs: Long
  )

  /**
   * 价格面（$/1M tokens）。None = 未知 ⇒ 一律 shadow，不伪称省钱。
   *
   * @param scheme          缓存机制类别（决定冷读惩罚公式：写入溢价 vs 无溢价）
   * @param renewal         真实续租**能力**（Unknown ⇒ 只能 shadow；这是发送资格闸）
   * @param priceSource     价格来源可信度（Reference = 官方牌价，只估不发）
   * @param renewalSuccess  实测续租**成功率**（0-1）：只用于三路比较的收益加权，None =
   *                        无据 ⇒ 按唤醒概率 p 保守估计；它**不是**发送资格闸——能力面
   *                        由 [[renewal]] 决定（见 [[Economics.sendIneligibleReasons]]）
   * @param guardMs         提前于 TTL 的触发量（安全提前量 δ_guard）
   */
  final case class Economics(
    inputPerMTok: Option[BigDecimal] = None,
    cacheReadPerMTok: Option[BigDecimal] = None,
    cacheWritePerMTok: Option[BigDecimal] = None,
    outputPerMTok: Option[BigDecimal] = None,
    ttlSec: Option[Long] = None,
    safetyMargin: Double = 0.5,
    budgetUsd: Option[BigDecimal] = None,
    maxWarmsPerSession: Int = 4,
    scheme: CacheScheme = CacheScheme.AutoPrefix,
    renewal: RenewalSupport = RenewalSupport.Unknown,
    priceSource: PriceSource = PriceSource.Config,
    renewalSuccess: Option[Double] = None,
    guardMs: Long = 30_000L
  ):

    /** 真实发送资格（失败闭锁，逐项判定；空 = 可发）。 */
    def sendIneligibleReasons: List[String] =
      val r = List.newBuilder[String]
      if !priceSource.trustedForActive then r += s"price-${priceSource.toString.toLowerCase}-not-trusted"
      if !inputPerMTok.isDefined then r += "input-price-unknown"
      if !cacheReadPerMTok.isDefined then r += "cache-read-price-unknown"
      if !outputPerMTok.isDefined then r += "output-price-unknown"
      if !ttlSec.exists(_ > 0L) then r += "ttl-unknown"
      if renewal != RenewalSupport.AutomaticRequestRenewal then r += s"renewal-${renewal.name}"
      if scheme == CacheScheme.None_ then r += "provider-cache-absent"
      r.result()

    def sendEligible: Boolean = sendIneligibleReasons.isEmpty

  object Economics:

    /** 由价格表行构造（价格表缺项 ⇒ 未知 ⇒ 只能 shadow）。 */
    def fromPricing(p: ModelPricing, safetyMargin: Double = 0.5, maxWarms: Int = 4): Economics =
      Economics(
        inputPerMTok = p.inputPerMTok,
        cacheReadPerMTok = p.cacheReadPerMTok,
        cacheWritePerMTok = p.cacheWritePerMTok,
        outputPerMTok = p.outputPerMTok,
        ttlSec = p.ttlSec,
        safetyMargin = safetyMargin,
        maxWarmsPerSession = maxWarms,
        scheme = p.scheme,
        renewal = p.renewal,
        priceSource = p.source
      )

  sealed trait Decision:
    def reason: String

  /** 不保温（含终态/真实流量已续用/负收益/预算触顶等）。 */
  final case class NoWarm(reason: String) extends Decision

  /** shadow：只出决策与预计费用，不发额外请求。 */
  final case class WarmShadow(reason: String, estimatedCostUsd: BigDecimal, estimatedAvoidableUsd: BigDecimal)
      extends Decision

  /** 真实保活请求（只有 `mode = active` 且门全过才会出现，见 [[decide]]）。 */
  final case class WarmSend(reason: String, estimatedCostUsd: BigDecimal, estimatedAvoidableUsd: BigDecimal)
      extends Decision

  // ── 角色硬闸（补充令 §四.9 表驱动判据的实现面）──────────────────────

  /** 角色×状态硬闸：返回 Some(NoWarm 理由) = 该会话在**任何经济参数**下都不保温。 */
  def hardGate(cand: Candidate): Option[String] =
    cand.state match
      case Terminal => Some("terminal-state-zero-reissue") // 终态立即取消，重启不复活
      case BlockedOrFrozen => Some("blocked-frozen-owner-gone")
      case ActiveToolRoundTrip => Some("real-traffic-renews") // 频繁真实调用已续用 ⇒ 零额外保温
      case FreshShortLeaf => Some("fresh-short-leaf-no-warm") // 几秒内 miss/内容快速增长不用心跳掩盖
      case IdleUser if cand.role == MainOrKernel => Some("idle-main-default-zero") // 主会话/kernel 纯空闲不花钱
      case IdleUser if cand.role == PersistentBot => Some("idle-bot-default-zero")
      case IdleUser => Some("idle-no-pending-work")
      case _ => None // WaitingChildReturn / LongWaitExpectedResume：进收益门

  // ── 账本（进程内存活；重启清零 ⇒ 不复活过期保温）─────────────────────

  final class Ledger:
    private val warmsPerSession = mutable.Map.empty[String, Int]
    private var totalCostUsd = BigDecimal(0)

    /** 业务让位闸的观测：本批无发送器，账本只记录决策面消耗。 */
    private val entries = mutable.ArrayDeque.empty[(String, Long, BigDecimal)] // (sessionId, atMs, cost)

    def recordWarm(sessionId: String, atMs: Long, costUsd: BigDecimal): Unit = synchronized {
      warmsPerSession.update(sessionId, warmsPerSession.getOrElse(sessionId, 0) + 1)
      totalCostUsd += costUsd
      entries.addOne((sessionId, atMs, costUsd))
      while entries.length > 512 do entries.removeHead()
    }

    def warmCount(sessionId: String): Int = synchronized(warmsPerSession.getOrElse(sessionId, 0))
    def spentUsd: BigDecimal = synchronized(totalCostUsd)
    def entryCount: Int = synchronized(entries.length)

    def reset(): Unit = synchronized {
      warmsPerSession.clear(); totalCostUsd = BigDecimal(0); entries.clear()
    }
  end Ledger

  // ── 收益门 + 边界（纯函数；nowMs 虚拟时钟注入，零 sleep）─────────────

  /**
   * 单次保温的预计全成本（**修正后口径**：前缀按缓存读计费 + 探针输入 + 输出预算）。
   * 价格未知 ⇒ None（不伪称成本）。
   */
  def warmCostUsd(contextTokens: Long, econ: Economics): Option[BigDecimal] =
    for
      inW <- econ.inputPerMTok
      readW <- econ.cacheReadPerMTok
      outW <- econ.outputPerMTok
    yield
      val read = BigDecimal(contextTokens) / 1_000_000 * readW
      val probe = BigDecimal(PingProbeTokens) / 1_000_000 * inW
      val out = BigDecimal(PingOutputTokens) / 1_000_000 * outW
      read + probe + out

  /**
   * 单次冷读的可避免额外成本（按缓存机制分档）：
   *   · 有写入溢价（显式 ephemeral）⇒ `T·(P_write − P_read)`（还要重建缓存）；
   *   · 无写入溢价（自动前缀 / 长 TTL 磁盘缓存）⇒ `T·(P_in − P_read)`。
   */
  def coldReadExtraUsd(contextTokens: Long, econ: Economics): Option[BigDecimal] =
    for
      inW <- econ.inputPerMTok
      readW <- econ.cacheReadPerMTok
    yield
      val perMTok = econ.scheme match
        case CacheScheme.ExplicitEphemeral =>
          econ.cacheWritePerMTok.map(_ - readW).getOrElse(inW - readW)
        case _ => inW - readW
      BigDecimal(contextTokens) / 1_000_000 * perMTok

  /** 有效续租周期（ms）：TTL − 安全提前量；TTL 未知 ⇒ None。 */
  def effectiveTtlMs(econ: Economics): Option[Long] =
    econ.ttlSec.filter(_ > 0L).map(ttl => ttl * 1000L - econ.guardMs)

  /**
   * 收益边界（设计 §2.3.5）：`k_max = floor(p·ΔC_cold / (C_ping·(1+m)))`，
   * `Δt_max = (k_max+1)·τ_eff`，`T_min` 为令 k=1 的上下文下限（分母 ≤ 0 时不可达）。
   *
   * 这三个量是**静态剪枝**参数：`k_max ≤ 0` ⇒ 数学上永不划算（如 OpenAI 50% 档）。
   */
  final case class Limits(
    tauEffMs: Long,
    pingCostUsd: BigDecimal,
    coldExtraUsd: BigDecimal,
    kMax: Int,
    deltaTMaxMs: Long,
    minContextTokens: Option[Long]
  )

  def limits(contextTokens: Long, econ: Economics, wakeProbability: Double): Option[Limits] =
    for
      tauEff <- effectiveTtlMs(econ)
      ping <- warmCostUsd(contextTokens, econ)
      cold <- coldReadExtraUsd(contextTokens, econ)
      inW <- econ.inputPerMTok
      readW <- econ.cacheReadPerMTok
    yield
      val p = math.max(0.0, math.min(1.0, wakeProbability))
      val marginFactor = BigDecimal(1.0 + math.max(0.0, econ.safetyMargin))
      val benefit = BigDecimal(p) * cold
      val kMax =
        if tauEff <= 0L || ping <= 0 then 0
        else
          val raw = benefit / (ping * marginFactor)
          math.max(0, math.min(raw.setScale(0, BigDecimal.RoundingMode.FLOOR).toInt, 10_000))
      val deltaTMax = (kMax.toLong + 1L) * math.max(tauEff, 0L)
      // T_min：令 k=1 且 T 项与固定输出项平衡；分母 ≤ 0 ⇒ 不可达（None）
      val writeTerm = econ.scheme match
        case CacheScheme.ExplicitEphemeral =>
          econ.cacheWritePerMTok.map(_ - readW).getOrElse(inW - readW) * BigDecimal(p)
        case _ => (inW - readW) * BigDecimal(p)
      val denom = writeTerm - marginFactor * readW
      val fixed = BigDecimal(PingProbeTokens) * inW + BigDecimal(PingOutputTokens) *
        econ.outputPerMTok.getOrElse(BigDecimal(0))
      val minTokens =
        if denom <= 0 then None
        else Some(math.max(0L, (marginFactor * fixed / denom).setScale(0, BigDecimal.RoundingMode.CEILING).toLong))
      Limits(tauEff, ping, cold, kMax, deltaTMax, minTokens)

  def evaluate(cand: Candidate, econ: Economics, ledger: Ledger, nowMs: Long): Decision =
    // ① 角色×状态硬闸（任何经济参数下不保温）
    hardGate(cand) match
      case Some(reason) => NoWarm(reason)
      case None =>
        // ② 预算/次数上限触顶 ⇒ 停止（0 = 显式禁保温）
        if econ.maxWarmsPerSession <= 0 then NoWarm("warming-disabled-zero-cap")
        else if ledger.warmCount(cand.sessionId) >= econ.maxWarmsPerSession then NoWarm("session-warm-count-cap")
        else if econ.budgetUsd.exists(_ <= ledger.spentUsd) then NoWarm("budget-exhausted")
        else
          // ③ 未知价格/TTL ⇒ shadow（不伪称省钱；补充令 §四.10）
          val cost = warmCostUsd(cand.contextTokens, econ)
          val saving = coldReadExtraUsd(cand.contextTokens, econ)
          (cost, saving, econ.ttlSec) match
            // ②' 预算必须**前瞻**判定：付不起「这一次」ping 就停。事后比较（只比已花费）
            //     会让最后一条 ping 把预算顶穿——保活是自愿开销，不许超支。
            case (Some(c), Some(_), Some(_)) if econ.budgetUsd.exists(b => ledger.spentUsd + c > b) =>
              NoWarm("budget-exhausted")
            case (Some(c), Some(s), Some(_)) =>
              val p = math.max(0.0, math.min(1.0, cand.coldBeforeNextBusinessProbability))
              val marginFactor = BigDecimal(1.0 + math.max(0.0, econ.safetyMargin))
              val expectedBenefit = BigDecimal(p) * s
              limits(cand.contextTokens, econ, p) match
                case None => WarmShadow("unknown-price-or-ttl", c, s)
                case Some(lim) if lim.tauEffMs <= 0L =>
                  WarmShadow("ttl-shorter-than-guard-window", c, s)
                // ④ 收益门：E[可避免] > E[全成本] × (1+安全余量) 才有正期望。
                //    同一判据的「k_max = 0」形态（OpenAI 50% 档等）在此一并被拒。
                case Some(_) if expectedBenefit <= c * marginFactor =>
                  NoWarm("negative-expected-value")
                // ⑤ 预计等待超出划算窗口（Δt > Δt_max）⇒ 让自然变冷
                case Some(lim) if cand.expectedNextBusinessMs.exists(_ > lim.deltaTMaxMs) =>
                  NoWarm("wait-exceeds-safe-window")
                // ⑥ 已续租 k_max 次（累计保温成本已吃掉全部可避免收益）⇒ 停
                case Some(lim) if ledger.warmCount(cand.sessionId) >= lim.kMax =>
                  NoWarm("k-max-reached")
                // ⑦ 发送器能力缺席（纯决策面结构性）⇒ shadow 交付
                case Some(_) => WarmShadow("send-capability-absent-shadow-only", c, s)
            case _ =>
              WarmShadow("unknown-price-or-ttl", cost.getOrElse(BigDecimal(0)), saving.getOrElse(BigDecimal(0)))

  /**
   * 生产决策面：在 [[evaluate]] 的纯判定之上叠加「能不能真的发」的唯一开关。
   *
   * 🔴 只有 `mode = active` 且 [[Economics.sendEligible]]（价格/来源/TTL/续租能力与
   * 成功率全部有据）时，[[WarmShadow]] 才升格为 [[WarmSend]]；其余一律保持 shadow。
   * 默认 `active = false` ⇒ **默认一个保活请求都不发**。
   */
  def decide(cand: Candidate, econ: Economics, ledger: Ledger, nowMs: Long, active: Boolean): Decision =
    evaluate(cand, econ, ledger, nowMs) match
      case WarmShadow(reason, c, s) =>
        val blockers = econ.sendIneligibleReasons
        if !active then WarmShadow(reason, c, s)
        else if blockers.nonEmpty then WarmShadow(s"send-blocked:${blockers.mkString(",")}", c, s)
        else WarmSend("profitable-keepalive", c, s)
      case other => other

  // ── 三路比较（保温 / 不保温 / 冷压）──────────────────────────────────

  /**
   * 冷态路径的预期账（由调用方用 [[nebflow.core.compact.ColdPreCompact]] 的判定填入；
   * 缺省 = 不压）。
   *
   * @param l1NetSavingsUsd L1 的预期净节省（$，负 = 亏）
   * @param l1CostUsd       L1 的预期小模型成本
   * @param fidelityRisk    保真风险说明（非空 ⇒ 不推荐 L1）
   */
  final case class ColdBranch(
    l1NetSavingsUsd: Option[BigDecimal] = None,
    l1CostUsd: Option[BigDecimal] = None,
    fidelityRisk: Option[String] = None
  )

  /** 三路比较输出（数字全部为**同一口径的期望值**，不是折扣倍数）。 */
  final case class Comparison(
    warmDecision: Decision,
    warmExpectedCostUsd: BigDecimal,
    warmExpectedBenefitUsd: BigDecimal,
    coldExpectedCostUsd: BigDecimal,
    coldExpectedBenefitUsd: BigDecimal,
    recommendation: String,
    reasons: List[String]
  )

  /**
   * 保温 / 不保温 / 冷压 的**同一口径**比较（作者令：不得以折扣倍数孤立决策）。
   *
   * 口径：
   *   · 保温路：期望成本 = k 次 ping 成本（k 由预计等待/τ_eff 给出，封顶 k_max）；
   *     期望收益 = p·ΔC_cold·续租成功率；
   *   · 不保温（自然变冷）：期望成本 = p·ΔC_cold（吃满冷读惩罚），收益 0；
   *   · 冷压路：在自然变冷之上叠加 L1 的小模型成本与主模型重算净额。
   * 只有在「保温期望收益 − 保温期望成本」严格大于另两路时才推荐 warm。
   */
  def compare(
    cand: Candidate,
    econ: Economics,
    cold: ColdBranch,
    ledger: Ledger,
    nowMs: Long,
    active: Boolean
  ): Comparison =
    val decision = decide(cand, econ, ledger, nowMs, active)
    val p = math.max(0.0, math.min(1.0, cand.coldBeforeNextBusinessProbability))
    val renewal = econ.renewalSuccess.map(r => math.max(0.0, math.min(1.0, r))).getOrElse(p)
    val ping = warmCostUsd(cand.contextTokens, econ).getOrElse(BigDecimal(0))
    val coldExtra = coldReadExtraUsd(cand.contextTokens, econ).getOrElse(BigDecimal(0))
    val lim = limits(cand.contextTokens, econ, p)
    val expectedPings =
      cand.expectedNextBusinessMs
        .filter(_ > 0L)
        .zip(lim.map(_.tauEffMs).filter(_ > 0L))
        .map { case (t, tau) =>
          math.max(0L, math.min(t / tau, lim.map(_.kMax.toLong).getOrElse(0L)))
        }
        .getOrElse(lim.map(_.kMax.max(1).toLong).getOrElse(0L))
    val warmCost = ping * BigDecimal(expectedPings)
    val warmBenefit = BigDecimal(p) * coldExtra * BigDecimal(renewal)
    val coldCost = BigDecimal(p) * coldExtra
    val l1Net = cold.l1NetSavingsUsd.getOrElse(BigDecimal(0))
    val coldWithCompactionCost = coldCost - l1Net
    val reasons = List.newBuilder[String]
    decision match
      case NoWarm(r) => reasons += s"warm-blocked:$r"
      case WarmShadow(r, _, _) => reasons += s"warm-shadow:$r"
      case WarmSend(r, _, _) => reasons += s"warm-allowed:$r"
    if lim.forall(_.kMax <= 0) then reasons += "k-max-zero"
    if expectedPings <= 0L then reasons += "within-ttl-no-ping-needed"
    if cold.fidelityRisk.nonEmpty then reasons += s"l1-fidelity-risk:${cold.fidelityRisk.get}"
    if l1Net <= 0 then reasons += "l1-not-profitable"
    // 🔴 三路比较必须比**净成本**（成本 − 收益），不是「净收益 vs 毛成本」：
    //   保温路净成本 = k 次 ping 成本 − 期望可避免损失；自然变冷路净成本 =
    //   期望可避免损失 − L1 净节省。两者同一口径才可比（作者令：不得以折扣倍数
    //   孤立决策）。
    val warmNetUsd = warmCost - warmBenefit
    val coldNetUsd = coldCost - l1Net
    val recommend =
      if lim.forall(_.kMax <= 0) then if l1Net > 0 then "cold-compact" else "cold"
      else if expectedPings <= 0L then "no-action-needed"
      else if warmNetUsd < coldNetUsd then "warm"
      else if l1Net > 0 then "cold-compact"
      else "cold"
    Comparison(
      warmDecision = decision,
      warmExpectedCostUsd = warmCost,
      warmExpectedBenefitUsd = warmBenefit,
      coldExpectedCostUsd = coldWithCompactionCost,
      coldExpectedBenefitUsd = l1Net,
      recommendation = recommend,
      reasons = reasons.result()
    )

  // ── 请求构造器（为发送批预置；决策面不发送）──────────────────────────

  /**
   * 影响前缀的配置必须原样保留（tools/system/thinking/tool 顺序）；输出上限与
   * thinking 预算不兼容/不支持安全低输出 ⇒ 拒绝构造（不盲用 max_tokens=1）。
   */
  def buildWarmingPlan(
    sessionId: String,
    providerId: String,
    model: String,
    toolsFingerprint: String,
    systemFingerprint: String,
    thinkingBudgetTokens: Int,
    supportsSmallOutputCap: Boolean
  ): Either[String, WarmingPlan] =
    if !supportsSmallOutputCap then Left("no-safe-small-output-cap-skip")
    else if thinkingBudgetTokens > 0 && thinkingBudgetTokens < 1024 then Left("thinking-budget-incompatible-skip")
    else Right(WarmingPlan(sessionId, providerId, model, toolsFingerprint, systemFingerprint, thinkingBudgetTokens))

  /** 保温请求计划——复用相同真实缓存域与可复用前缀；不改 thinking/tool_choice。 */
  final case class WarmingPlan(
    sessionId: String,
    providerId: String,
    model: String,
    toolsFingerprint: String, // 与业务请求同序同 schema（改了=换缓存域，禁止）
    systemFingerprint: String,
    thinkingBudgetTokens: Int // 不为省输出关 thinking（前缀完整性优先）
  )

end CacheWarming
