package nebflow.agent

import munit.FunSuite
import nebflow.agent.CacheWarming.*
import nebflow.llm.{CacheScheme, PriceSource, RenewalSupport}

/**
 * 保温**经济门与边界**的校正判据（cache-keepwarm 批 2026-11-28）。
 *
 * 与既有 [[CacheWarmingSpec]]（角色硬闸/预算/账本分列）互补：本规格专盯
 * 「计费口径修正」与「盈亏平衡边界」，全部用**确定性价格夹具 + 虚拟时钟**，
 * 不做任何真实请求、不 sleep。
 *
 * 判据（逐条对作者令 2026-11-28）：
 *   G1 **标价≠实付**：`Reference`（官方牌价用在中转/未核价渠道）永不驱动真实发送；
 *      只有 `Config`/`Ledger` 且价格/TTL/续租能力全部有据才允许 `WarmSend`。
 *   G2 **成本口径**：保活成本按「前缀缓存读 + 探针未命中输入 + 最小输出」计，**不再**
 *      按 cacheWrite 计（旧口径对 Anthropic 高估 12.5×）。
 *   G3 **冷读惩罚分档**：显式 ephemeral（写入溢价）用 `P_write−P_read`；自动前缀用
 *      `P_in−P_read`。
 *   G4 **边界与设计 §2.4 逐档一致**（T=50K, p=1.0, m=0.5, τ_eff=270s）：Sonnet 7 /
 *      Opus 5.5 14 / GPT-4o 0 / GPT-4.1 1 / GPT-5.4 5 / GPT-6.1-sol 11 / Qwen 7；
 *      Δt_max 36m / 67.5m / 0 / 9m / 27m / 54m / 36m。
 *   G5 **严禁默认发**：`decide(active=false)` 恒 shadow；active 但证据不足 ⇒ 仍 shadow
 *      并给出 `send-blocked:<原因>`。
 *   G6 **三路比较同一口径**：保温 / 自然变冷 / 冷压按**净成本**比较（不是折扣倍数）。
 *   G7 **未知即闭锁**：价格 / TTL / 续租能力任一未知 ⇒ 只 shadow。
 *
 * 运行入口：`sbt "Test/testOnly nebflow.agent.CacheWarmingGovernanceSpec"`
 */
class CacheWarmingGovernanceSpec extends FunSuite:

  private def anthropic(
    in: String,
    write: String,
    read: String,
    out: String,
    ttl: Long = 300L,
    scheme: CacheScheme = CacheScheme.ExplicitEphemeral,
    priceSource: PriceSource = PriceSource.Config,
    renewal: RenewalSupport = RenewalSupport.AutomaticRequestRenewal
  ): Economics =
    Economics(
      inputPerMTok = Some(BigDecimal(in)),
      cacheWritePerMTok = Some(BigDecimal(write)),
      cacheReadPerMTok = Some(BigDecimal(read)),
      outputPerMTok = Some(BigDecimal(out)),
      ttlSec = Some(ttl),
      scheme = scheme,
      priceSource = priceSource,
      renewal = renewal,
      renewalSuccess = Some(1.0),
      safetyMargin = 0.5,
      maxWarmsPerSession = 100
    )

  private def autoPrefix(
    in: String,
    read: String,
    out: String,
    ttl: Long = 300L
  ): Economics =
    Economics(
      inputPerMTok = Some(BigDecimal(in)),
      cacheReadPerMTok = Some(BigDecimal(read)),
      outputPerMTok = Some(BigDecimal(out)),
      ttlSec = Some(ttl),
      scheme = CacheScheme.AutoPrefix,
      priceSource = PriceSource.Config,
      renewal = RenewalSupport.AutomaticRequestRenewal,
      renewalSuccess = Some(1.0),
      safetyMargin = 0.5,
      maxWarmsPerSession = 100
    )

  private def waiting(
    tokens: Long = 50_000L,
    p: Double = 1.0,
    expectMs: Option[Long] = None,
    role: Role = ParentAwaitingChild
  ): Candidate =
    Candidate(
      sessionId = "gov-spec",
      role = role,
      state = WaitingChildReturn,
      contextTokens = tokens,
      coldBeforeNextBusinessProbability = p,
      expectedNextBusinessMs = expectMs,
      idleMs = 600_000L
    )

  // ── G2：成本口径（读价 + 探针，不再按写入价）──────────────────────────

  test("G2 keepalive cost bills the prefix at cache-read, not cache-write (12.5x overstatement removed)"):
    val econ = anthropic("3", "3.75", "0.3", "15")
    val cost = warmCostUsd(200_000, econ).get
    // 0.2M × $0.30/M = 0.06（读）+ 15t × $3/M + 64t × $15/M
    assertEquals(cost, BigDecimal("0.06") + BigDecimal("0.000045") + BigDecimal("0.00096"))
    val writeBilled = BigDecimal(200_000) / 1_000_000 * BigDecimal("3.75") + BigDecimal("0.00096")
    assert(cost < writeBilled, "read billing must be cheaper than the old write billing")

  test("G2 unknown prices never fabricate a cost (fail closed)"):
    assertEquals(warmCostUsd(50_000, Economics()), None)
    assertEquals(coldReadExtraUsd(50_000, Economics()), None)

  // ── G3：冷读惩罚分档 ─────────────────────────────────────────────────

  test("G3 cold penalty uses write premium for explicit-ephemeral and plain input price otherwise"):
    val ephemeral = coldReadExtraUsd(1_000_000, anthropic("3", "3.75", "0.3", "15")).get
    assertEquals(ephemeral, BigDecimal("3.45")) // (3.75 − 0.30)
    val auto = coldReadExtraUsd(1_000_000, autoPrefix("2", "0.5", "8")).get
    assertEquals(auto, BigDecimal("1.5")) // (2.00 − 0.50)

  // ── G4：设计与真实费率的分档边界（逐档复算）──────────────────────────

  test("G4 k_max / delta_t_max reproduce the design §2.4 tiers at T=50K, p=1.0, m=0.5, tau_eff=270s"):
    val cases: List[(String, Economics, Int, Long)] = List(
      ("claude-sonnet-4-6", anthropic("3", "3.75", "0.3", "15"), 7, 36L * 60 * 1000),
      ("claude-opus-5-5", anthropic("4", "5", "0.2", "20"), 14, 67L * 60 * 1000 + 30 * 1000),
      ("qwen3.8-max", anthropic("2", "2.5", "0.2", "6"), 7, 36L * 60 * 1000),
      ("gpt-4o", autoPrefix("2.5", "1.25", "10"), 0, 270_000L),
      ("gpt-4.1", autoPrefix("2", "0.5", "8"), 1, 9L * 60 * 1000),
      ("gpt-5.4", autoPrefix("2.5", "0.25", "15"), 5, 27L * 60 * 1000),
      ("gpt-6.1-sol", autoPrefix("2", "0.1", "10"), 11, 54L * 60 * 1000)
    )
    cases.foreach { case (name, econ, kExpected, dtExpected) =>
      val lim = limits(50_000, econ, 1.0).getOrElse(fail(s"$name: limits unavailable"))
      assertEquals(lim.tauEffMs, 270_000L, s"$name tau_eff must be TTL − guard(30s)")
      assertEquals(lim.kMax, kExpected, s"$name k_max")
      assertEquals(lim.deltaTMaxMs, dtExpected, s"$name delta_t_max")
    }

  test("G4 zero-margin tiers (OpenAI 50%) are mathematically never worth warming"):
    val econ = autoPrefix("2.5", "1.25", "10")
    assertEquals(evaluate(waiting(), econ, new Ledger(), nowMs = 1_000L), NoWarm("negative-expected-value"))

  test("G4 k-max reached stops further pings (same predicate as design §2.3.4, single implementation)"):
    val econ = anthropic("3", "3.75", "0.3", "15")
    val ledger = new Ledger()
    (1 to 7).foreach(i => ledger.recordWarm("gov-spec", i * 1_000L, BigDecimal("0.016")))
    assertEquals(evaluate(waiting(), econ, ledger, nowMs = 10_000L), NoWarm("k-max-reached"))

  test("G4 expected wait beyond delta_t_max gives up instead of pinging forever"):
    val econ = anthropic("3", "3.75", "0.3", "15") // Δt_max = 36min
    val d = evaluate(waiting(expectMs = Some(40L * 60 * 1000)), econ, new Ledger(), nowMs = 1_000L)
    assertEquals(d, NoWarm("wait-exceeds-safe-window"))

  test("G4 T_min (static pruning quantity) is the exact break-even boundary and the decision follows it"):
    // 设计 §2.3.5 的 T_min：令 k=1 且 T 项与固定探针成本打平。
    // Sonnet 档、p=1.0、m=0.5：writeTerm=3.45，denom=3.45−1.5×0.30=3.00，
    // fixed=15t×3 + 64t×15 = 1005 ⇒ T_min=ceil(1.5×1005/3.00)=503。
    val econ = anthropic("3", "3.75", "0.3", "15")
    val lim = limits(50_000, econ, 1.0).getOrElse(fail("limits unavailable"))
    assertEquals(lim.minContextTokens, Some(503L))
    // 边界可执行性：T_min−1 仍是负期望（不许剪枝量与实际判定脱节），T_min 才允许保温。
    assert(
      evaluate(waiting(tokens = 502L), econ, new Ledger(), nowMs = 1_000L).isInstanceOf[NoWarm],
      "one token below T_min must not be warmed"
    )
    assert(
      evaluate(waiting(tokens = 503L), econ, new Ledger(), nowMs = 1_000L).isInstanceOf[WarmShadow],
      "T_min itself must pass the expected-value gate"
    )
    // 分母 ≤ 0（读价高到写-读差价打不平）⇒ 不可达 ⇒ None（不是 0，也不是无穷）
    assertEquals(limits(50_000, autoPrefix("2", "2.0", "8"), 1.0).flatMap(_.minContextTokens), None)

  test("G7 unknown renewal SUCCESS rate is not a send gate (capability is); it only weights the 3-way comparison"):
    val econ = anthropic("3", "3.75", "0.3", "15").copy(renewalSuccess = None)
    assert(!econ.sendIneligibleReasons.exists(_.contains("renewal-success")), econ.sendIneligibleReasons.toString)
    assertEquals(
      decide(waiting(), econ, new Ledger(), nowMs = 1_000L, active = true).getClass.getSimpleName,
      "WarmSend"
    )
    // 未知成功率在三路比较里按唤醒概率 p 保守加权，不会凭空报出更高收益
    val cmp = compare(waiting(expectMs = Some(10L * 60 * 1000)), econ, ColdBranch(), new Ledger(), 1_000L, false)
    assertEquals(cmp.warmExpectedBenefitUsd, BigDecimal("0.1725"))

  // ── G1 / G5 / G7：真实发送资格与默认关闭 ─────────────────────────────

  test("G5 default (active=false) stays shadow even when every number is known"):
    val econ = anthropic("3", "3.75", "0.3", "15")
    val d = decide(waiting(), econ, new Ledger(), nowMs = 1_000L, active = false)
    assert(d.isInstanceOf[WarmShadow], s"expected shadow, got $d")

  test("G5 active sends only when price/TTL/renewal evidence is complete"):
    val econ = anthropic("3", "3.75", "0.3", "15")
    val d = decide(waiting(), econ, new Ledger(), nowMs = 1_000L, active = true)
    assertEquals(d.getClass.getSimpleName, "WarmSend")

  test("G1 reference pricing (official list price on an unaccounted relay) can never drive a real send"):
    val econ = anthropic("3", "3.75", "0.3", "15", priceSource = PriceSource.Reference)
    val d = decide(waiting(), econ, new Ledger(), nowMs = 1_000L, active = true)
    d match
      case WarmShadow(reason, _, _) => assert(reason.startsWith("send-blocked:"), reason)
      case other => fail(s"reference pricing must stay shadow, got $other")

  test("G7 unknown renewal capability keeps active mode fail-closed"):
    val econ = anthropic("3", "3.75", "0.3", "15", renewal = RenewalSupport.Unknown)
    val d = decide(waiting(), econ, new Ledger(), nowMs = 1_000L, active = true)
    assert(d.isInstanceOf[WarmShadow], s"unknown renewal must shadow, got $d")
    assert(econ.sendIneligibleReasons.exists(_.startsWith("renewal-")), econ.sendIneligibleReasons.toString)

  test("G7 unknown TTL keeps shadow and never claims savings"):
    val econ = anthropic("3", "3.75", "0.3", "15").copy(ttlSec = None)
    assertEquals(evaluate(waiting(), econ, new Ledger(), nowMs = 1_000L).reason, "unknown-price-or-ttl")

  // ── 角色覆盖：持久 Bot 默认不保温 ─────────────────────────────────────

  test("idle persistent bot is zero-warm by default (only allowlisted waiters are registered)"):
    val econ = anthropic("3", "3.75", "0.3", "15")
    val cand = waiting(role = PersistentBot).copy(state = IdleUser)
    assertEquals(evaluate(cand, econ, new Ledger(), nowMs = 1_000L), NoWarm("idle-bot-default-zero"))

  // ── G6：三路比较（同一口径的净成本）────────────────────────────────

  test("G6 warm vs natural-cold vs cold-compact comparison uses net cost, not a discount multiplier"):
    val econ = anthropic("3", "3.75", "0.3", "15")
    // 50K 前缀（p=1.0，续租成功率 1.0，τ_eff=270s）：
    //   ping = 0.05×0.3 + 15/1M×3 + 64/1M×15 = $0.016005
    //   冷读惩罚 ΔC = 0.05×(3.75−0.3) = $0.1725（显式 ephemeral ⇒ 按写−读差价）
    //   10 分钟等待 ⇒ 2 次 ping = $0.03201（Δt ≤ Δt_max，k_max=7）
    val warmOnly = compare(
      waiting(expectMs = Some(10 * 60 * 1000)),
      econ,
      ColdBranch(),
      new Ledger(),
      nowMs = 1_000L,
      active = false
    )
    assertEquals(warmOnly.recommendation, "warm", warmOnly.reasons.mkString(","))
    assertEquals(warmOnly.warmExpectedCostUsd, BigDecimal("0.03201"))
    assertEquals(warmOnly.warmExpectedBenefitUsd, BigDecimal("0.1725"))
    assertEquals(warmOnly.coldExpectedCostUsd, BigDecimal("0.1725"), "no L1 ⇒ natural cooling eats the full ΔC")
    // 净成本口径：保温 −0.14049 vs 自然变冷 +0.1725。
    // 冷压若要胜出，必须比「保温净成本」更低：l1Net > 0.1725 + 0.14049 = 0.3130；
    // 因此 $0.30 的 L1 净节省其实**不够**（旧断言把它当成了必然胜出）——取 0.40。
    val insufficient = compare(
      waiting(expectMs = Some(10 * 60 * 1000)),
      econ,
      ColdBranch(l1NetSavingsUsd = Some(BigDecimal("0.30"))),
      new Ledger(),
      nowMs = 1_000L,
      active = false
    )
    assertEquals(
      insufficient.recommendation,
      "warm",
      "0.30 L1 saving leaves cold-compact net cost at −0.1275, worse than warm's −0.14049"
    )
    val withCompaction = compare(
      waiting(expectMs = Some(10 * 60 * 1000)),
      econ,
      ColdBranch(l1NetSavingsUsd = Some(BigDecimal("0.40"))),
      new Ledger(),
      nowMs = 1_000L,
      active = false
    )
    assertEquals(withCompaction.recommendation, "cold-compact")
    assertEquals(withCompaction.coldExpectedCostUsd, BigDecimal("-0.2275"))
    // 预计等待在 TTL 内 ⇒ 根本不需要 ping
    val naturalHit = compare(waiting(expectMs = Some(60_000L)), econ, ColdBranch(), new Ledger(), 1_000L, false)
    assertEquals(naturalHit.recommendation, "no-action-needed")

  test("G6 tier with k_max = 0 falls back to the cold path (never warms just because the discount looks big)"):
    val comparison = compare(
      waiting(),
      autoPrefix("2.5", "1.25", "10"),
      ColdBranch(l1NetSavingsUsd = Some(BigDecimal("0.02"))),
      new Ledger(),
      nowMs = 1_000L,
      active = false
    )
    assertEquals(comparison.recommendation, "cold-compact")
    assert(comparison.reasons.contains("k-max-zero"))

end CacheWarmingGovernanceSpec
