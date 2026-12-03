package nebflow.llm

import cats.effect.IO
import munit.CatsEffectSuite
import nebflow.llm.kernel.{KernelCallSites, LlmKernel}
import nebflow.shared.{Message, MessageRole}

import java.util.concurrent.atomic.AtomicInteger

import scala.concurrent.duration.*

/**
 * opt-in 最小保温调度判据（cache-keepwarm 批 2026-11-28，设计 §4.1–§4.3）。
 *
 * 判据（逐条对作者令 2026-11-28）：
 *   M1 **严禁默认发**：`mode != active` ⇒ tick 只记账，`send` 调用数为 0（负控）；
 *   M2 **有据才发**：active 下仍需 `Config/Ledger` 价格 + TTL + 续租能力；`Reference`
 *      或未知价格 ⇒ 0 发送；
 *   M3 **每会话最多一条 + 限额**：发送串行（同会话 in-flight 期间不重入，并发 tick 只
 *      发一次）、次数受 `maxWarmsPerSession` 顶、预算顶、k_max 顶；触顶即撤销；
 *   M4 **唤醒/取消/路由变化即撤销**：重新登记（= 新业务请求/换路由/换前缀）覆盖旧条目，
 *      旧计划不再发；`cancel` 立即撤销；
 *   M5 **失败即撤**：发送失败/异常/硬闸拒 ⇒ 该会话计划移除，不重试（不制造保活风暴）。
 *
 * 全部用**虚拟时钟 + 假发送器**驱动：零真实请求、零真实等待（并发用例仅 30ms 让位）。
 *
 * 运行入口：`sbt "Test/testOnly nebflow.llm.KeepWarmRuntimeSpec"`
 */
class KeepWarmRuntimeSpec extends CatsEffectSuite:

  private var nowMs: Long = 0L
  private def clock: () => Long = () => nowMs
  private def advance(ms: Long): Unit = nowMs += ms

  private def eligibleRow: ModelPricing =
    ModelPricing(
      providerId = "P",
      model = "M",
      scheme = CacheScheme.ExplicitEphemeral,
      inputPerMTok = Some(BigDecimal("3")),
      cacheWritePerMTok = Some(BigDecimal("3.75")),
      cacheReadPerMTok = Some(BigDecimal("0.3")),
      outputPerMTok = Some(BigDecimal("15")),
      ttlSec = Some(300),
      renewal = RenewalSupport.AutomaticRequestRenewal,
      source = PriceSource.Config
    )

  private def table(rows: List[ModelPricing]): ModelPricingTable =
    ModelPricingTable(rows, referenceFallback = false)

  private def activeCfg(maxWarms: Int = 4, budget: String = "0.25"): CacheGovernanceConfig =
    CacheGovernanceConfig(
      pricing = table(List(eligibleRow)),
      keepWarm = KeepWarmConfig(
        mode = KeepWarmMode.Active,
        maxWarmsPerSession = maxWarms,
        sessionBudgetUsd = BigDecimal(budget)
      )
    )

  private def shadowCfg: CacheGovernanceConfig =
    CacheGovernanceConfig(pricing = table(List(eligibleRow)), keepWarm = KeepWarmConfig(mode = KeepWarmMode.Shadow))

  private def businessCall(sid: String): LlmKernel.KernelCall =
    LlmKernel.KernelCall(
      site = KernelCallSites.ColdPreCompact,
      systemPrefix = LlmKernel.SystemPrefix.Absent(KernelCallSites.ColdPreCompactAbsence),
      messages = List(Message(MessageRole.User, Left("business turn"))),
      source = LlmKernel.CandidateSource.NebulaChain,
      sessionId = Some(sid)
    )

  private def registration(
    sid: String = "subagent-spec",
    role: CacheWarming.Role = CacheWarming.SubagentOrNode,
    provider: String = "P",
    model: String = "M",
    tokens: Long = 50_000L,
    p: Double = 1.0
  ): KeepWarmRuntime.Registration =
    KeepWarmRuntime.Registration(
      sessionId = sid,
      role = role,
      providerId = provider,
      model = model,
      prefixTokens = tokens,
      wakeProbability = p,
      expectedNextBusinessMs = None,
      ping = KeepWarmRuntime.probeCall(businessCall(sid))
    )

  private def countingRuntime(cfg: CacheGovernanceConfig): (KeepWarmRuntime, AtomicInteger) =
    val sends = new AtomicInteger(0)
    val rt = KeepWarmRuntime.create(
      cfg = cfg,
      table = cfg.pricing,
      send = _ => IO { sends.incrementAndGet(); Right(()) },
      clockMs = clock
    )
    (rt, sends)

  override def beforeEach(context: BeforeEach): Unit =
    nowMs = 0L
    CacheGovernanceMetrics.resetForTest()

  // ── M1：默认不发 ─────────────────────────────────────────────────────

  test("M1 shadow mode never sends a request, but still records the decision (negative control)"):
    val (rt, sends) = countingRuntime(shadowCfg)
    rt.register(registration())
    advance(300_000L)
    rt.tick().map { result =>
      assertEquals(sends.get(), 0, "shadow mode must not send a single request")
      assert(result.decisions.nonEmpty, "shadow mode must still produce decisions")
      assertEquals(result.sent, Nil)
      assertEquals(rt.size, 1, "shadow keeps the entry for continuous observation")
    }

  test("M1 'off' mode does not even register a business call"):
    val (rt, sends) = countingRuntime(CacheGovernanceConfig(keepWarm = KeepWarmConfig(mode = KeepWarmMode.Off)))
    KeepWarmRuntime.uninstall()
    KeepWarmRuntime.install(rt)
    KeepWarmRuntime.observeBusinessCall(
      businessCall("subagent-off"),
      Some(LlmKernel.KernelReply("ok", Some(nebflow.shared.TokenUsage(1000, 10, Some(900), None)), "P", "M"))
    )
    KeepWarmRuntime.uninstall()
    assertEquals(rt.size, 0)
    assertEquals(sends.get(), 0)

  test("business registration is what feeds the registry (meter single point)"):
    val (rt, _) = countingRuntime(shadowCfg)
    KeepWarmRuntime.uninstall()
    KeepWarmRuntime.install(rt)
    KeepWarmRuntime.observeBusinessCall(
      businessCall("dispatcher-1234abcd"),
      Some(LlmKernel.KernelReply("ok", Some(nebflow.shared.TokenUsage(12000, 10, Some(9000), None)), "P", "M"))
    )
    KeepWarmRuntime.uninstall()
    assertEquals(rt.size, 1)
    assertEquals(rt.entryOf("dispatcher-1234abcd").map(_._1.role), Some(CacheWarming.Dispatcher))
    assertEquals(rt.entryOf("dispatcher-1234abcd").map(_._1.prefixTokens), Some(12_000L))

  test("a missing usage report means no registration (never guess the prefix size)"):
    val (rt, _) = countingRuntime(shadowCfg)
    KeepWarmRuntime.uninstall()
    KeepWarmRuntime.install(rt)
    KeepWarmRuntime.observeBusinessCall(
      businessCall("subagent-nousage"),
      Some(LlmKernel.KernelReply("ok", None, "P", "M"))
    )
    KeepWarmRuntime.uninstall()
    assertEquals(rt.size, 0)

  test("persistent bots are registered only when explicitly allowlisted (idle channel bots stay zero-warm)"):
    val allowCfg = shadowCfg.copy(
      keepWarm = KeepWarmConfig(mode = KeepWarmMode.Shadow, botAllowlist = List("Scheduled-Allowlisted"))
    )
    val (rt, sends) = countingRuntime(allowCfg)
    val reply = Some(LlmKernel.KernelReply("ok", Some(nebflow.shared.TokenUsage(9000, 10, Some(900), None)), "P", "M"))
    KeepWarmRuntime.uninstall()
    KeepWarmRuntime.install(rt)
    KeepWarmRuntime.observeBusinessCall(businessCall("scheduled-nightly"), reply)
    assertEquals(rt.size, 0, "an unlisted scheduled bot is not even registered (no decision, no cost)")
    KeepWarmRuntime.observeBusinessCall(businessCall("scheduled-allowlisted"), reply)
    KeepWarmRuntime.uninstall()
    assertEquals(rt.size, 1, "an explicitly allowlisted bot is registered")
    assertEquals(rt.entryOf("scheduled-allowlisted").map(_._1.role), Some(CacheWarming.PersistentBot))
    assertEquals(sends.get(), 0, "shadow still sends nothing")

  // ── M2：有据才发 ─────────────────────────────────────────────────────

  test("M2 active + config-sourced pricing + TTL + renewal support ⇒ the ping is actually sent"):
    val (rt, sends) = countingRuntime(activeCfg())
    rt.register(registration())
    advance(270_000L) // τ_eff = 300s − 30s guard
    rt.tick().map { result =>
      assertEquals(sends.get(), 1)
      assertEquals(result.sent, List("subagent-spec"))
    }

  test("M2 reference pricing and missing prices send nothing even in active mode"):
    val reference = eligibleRow.copy(source = PriceSource.Reference)
    val refCfg = activeCfg().copy(pricing = table(List(reference)))
    val (refRt, refSends) = countingRuntime(refCfg)
    refRt.register(registration())
    advance(270_000L)
    for
      r <- refRt.tick()
      _ = assertEquals(refSends.get(), 0, "reference pricing must not drive real sends")
      _ = assert(r.decisions.head._2.isInstanceOf[CacheWarming.WarmShadow])
      noPrice <- IO {
        val (rt, sends) = countingRuntime(activeCfg().copy(pricing = ModelPricingTable.empty))
        rt.register(registration())
        (rt, sends)
      }
      _ <- IO(advance(270_000L))
      _ <- noPrice._1.tick()
      _ = assertEquals(noPrice._2.get(), 0, "unknown model pricing must not send")
    yield ()

  // ── M3：限额与防重入 ─────────────────────────────────────────────────

  test("M3 per-session cap is a hard stop: exactly maxWarmsPerSession pings, then the plan is dropped"):
    val (rt, sends) = countingRuntime(activeCfg(maxWarms = 2))
    rt.register(registration())
    (1 to 3).toList
      .foldLeft(IO(List.empty[String])) { (acc, _) =>
        acc.flatMap(seen =>
          IO(advance(270_000L)) *> rt.tick().map(r => seen :+ s"sent=${r.sent} dropped=${r.dropped} dec=${r.decisions}")
        )
      }
      .map { seen =>
        assertEquals(sends.get(), 2, s"cap must bound the pings; ticks=${seen.mkString(" | ")}")
        assertEquals(rt.size, 0, "after the cap the plan is dropped (natural cooling)")
      }

  test("M3 budget cap stops earlier than the count cap when the budget is small"):
    val (rt, sends) = countingRuntime(activeCfg(maxWarms = 100, budget = "0.02"))
    rt.register(registration())
    (1 to 3).toList
      .foldLeft(IO(List.empty[String])) { (acc, _) =>
        acc.flatMap(seen =>
          IO(advance(270_000L)) *> rt.tick().map(r => seen :+ s"sent=${r.sent} dropped=${r.dropped} dec=${r.decisions}")
        )
      }
      .map { seen =>
        assertEquals(
          sends.get(),
          1,
          s"one ping (~0.016 USD) exhausts a 0.02 USD session budget; ticks=${seen.mkString(" | ")}"
        )
        assertEquals(rt.size, 0, "the next ping is unaffordable ⇒ plan dropped, budget never overspent")
      }

  test("M3 concurrent ticks never double-send the same session (anti-reentrancy)"):
    val sends = new AtomicInteger(0)
    val rt = KeepWarmRuntime.create(
      cfg = activeCfg(),
      table = activeCfg().pricing,
      send = _ => IO.sleep(30.millis) *> IO { sends.incrementAndGet(); Right(()) },
      clockMs = clock
    )
    rt.register(registration())
    advance(270_000L)
    IO.both(rt.tick(), rt.tick()).map { _ =>
      assertEquals(sends.get(), 1, "same session may have at most one in-flight ping")
    }

  // ── M4：撤销 ─────────────────────────────────────────────────────────

  test("M4 re-registration (new business request / route change) cancels the previous plan"):
    val (rt, sends) = countingRuntime(activeCfg())
    rt.register(registration(model = "M"))
    advance(200_000L)
    rt.register(registration(model = "M")) // 新的业务回合：旧计划作废
    advance(100_000L)
    rt.tick().map { _ =>
      assertEquals(sends.get(), 0, "the re-registered session is not yet due (100s < 270s)")
      assertEquals(rt.entryOf("subagent-spec").map(_._1.model), Some("M"))
    }

  test("M4 explicit cancel removes the plan (terminal / frozen)"):
    val (rt, sends) = countingRuntime(activeCfg())
    rt.register(registration())
    rt.cancel("subagent-spec")
    advance(600_000L)
    rt.tick().map { _ =>
      assertEquals(sends.get(), 0)
      assertEquals(rt.size, 0)
    }

  test("M4 a wake after an in-flight send starts from a fresh generation"):
    val (rt, sends) = countingRuntime(activeCfg())
    rt.register(registration())
    advance(270_000L)
    for
      _ <- rt.tick()
      _ <- IO(rt.register(registration())) // 唤醒：新登记
      warms <- IO(rt.entryOf("subagent-spec").map(_._2))
    yield
      assertEquals(sends.get(), 1)
      assertEquals(warms, Some(0), "the new generation starts with a fresh warm counter")

  // ── M5：失败即撤 ─────────────────────────────────────────────────────

  test("M5 failed send enters timed session lockout and retries after cooldown"):
    var attempts = 0
    val rt = KeepWarmRuntime.create(
      cfg = activeCfg(),
      table = activeCfg().pricing,
      send = _ => IO { attempts += 1; if attempts == 1 then Left("provider-unavailable") else Right(()) },
      clockMs = clock
    )
    rt.register(registration())
    advance(270_000L)
    for
      r <- rt.tick()
      state <- IO(rt.lockoutState)
      _ = assertEquals(rt.size, 0)
      _ = assert(r.dropped.exists(_._2.startsWith("send-failed")), r.dropped.toString)
      _ = assertEquals(state.sessionCount, 1)
      _ = assertEquals(state.retryAtMs, Some(nowMs + 600_000L))
      _ <- IO(advance(600_000L))
      retry <- rt.tick()
      _ = assertEquals(retry.sent, List("subagent-spec"))
      _ = assertEquals(rt.lockoutState.sessionCount, 0)
      _ = assertEquals(rt.lockoutState.retryAtMs, None)
    yield ()

  test("M5 cooldown doubles on repeated failure and caps at one hour"):
    var sends = 0
    val rt = KeepWarmRuntime.create(
      cfg = activeCfg()
        .copy(keepWarm = activeCfg().keepWarm.copy(failureCooldownMs = 600_000L, globalFailureThreshold = 100)),
      table = activeCfg().pricing,
      send = _ => IO { sends += 1; Left("timeout") },
      clockMs = clock
    )
    rt.register(registration("cap"))
    advance(270_000L)
    val cooldowns = List(600_000L, 1_200_000L, 2_400_000L, 3_600_000L, 3_600_000L)
    def retryAfter(expected: Long): IO[Unit] =
      for
        _ <- rt.tick()
        state = rt.lockoutState
        _ = assertEquals(state.sessionCount, 1)
        _ = assertEquals(state.retryAtMs, Some(clock() + expected))
        _ <- IO(advance(expected))
        _ <- rt.tick()
        afterFailure = rt.lockoutState
        _ = assertEquals(afterFailure.sessionCount, 1)
        _ = assertEquals(afterFailure.retryAtMs, Some(clock() + math.min(expected * 2, 3_600_000L)))
      yield ()
    cooldowns.foldLeft(IO.unit)((acc, cooldown) => acc *> retryAfter(cooldown)) *> rt.tick().map { _ =>
      assertEquals(sends, cooldowns.size + 1)
      assertEquals(rt.lockoutState.retryAtMs, Some(clock() + 3_600_000L))
    }

  test("M5 five cross-session failures globally lock warm sends and retryNow clears lock"):
    var sends = 0
    val rt = KeepWarmRuntime.create(
      cfg = activeCfg(),
      table = activeCfg().pricing,
      send = _ => IO { sends += 1; Left("429 rate limit") },
      clockMs = clock
    )
    (1 to 5).foreach(i => rt.register(registration(sid = s"subagent-$i")))
    advance(270_000L)
    for
      _ <- rt.tick()
      locked = rt.lockoutState
      _ <- IO(rt.retryNow())
      unlocked = rt.lockoutState
    yield
      assertEquals(sends, 5)
      assertEquals(locked.globalReason, Some("provider-rate-limit"))
      assert(locked.retryAtMs.isDefined)
      assertEquals(unlocked.globalReason, None)
      assertEquals(unlocked.sessionCount, 0)

  test("M5 a hard-gate rejection (terminal state) is dropped without any send"):
    val (rt, sends) = countingRuntime(activeCfg())
    rt.register(registration().copy(state = CacheWarming.Terminal))
    advance(270_000L)
    rt.tick().map { r =>
      assertEquals(sends.get(), 0)
      assertEquals(rt.size, 0)
      assert(r.dropped.exists(_._2.contains("terminal-state-zero-reissue")), r.dropped.toString)
    }

  // ── 探针请求形态 ─────────────────────────────────────────────────────

  test("probe request keeps the business prefix byte-identical and only appends one short probe"):
    val base = LlmKernel.KernelCall(
      site = KernelCallSites.ColdPreCompact,
      systemPrefix = LlmKernel.SystemPrefix.Stable("STABLE SYSTEM"),
      messages = List(Message(MessageRole.User, Left("history")), Message(MessageRole.Assistant, Left("answer"))),
      source = LlmKernel.CandidateSource.NebulaChain,
      sessionId = Some("subagent-spec"),
      maxTokensOverride = None
    )
    val probe = KeepWarmRuntime.probeCall(base)
    assertEquals(probe.messages, base.messages, "persisted history must be identical")
    assertEquals(probe.systemPrefix, base.systemPrefix, "system prefix must be identical")
    assertEquals(probe.source, base.source, "candidate source (cache domain) must be identical")
    assertEquals(probe.requestOnlyContext.size, base.requestOnlyContext.size + 1)
    assertEquals(probe.requestOnlyContext.last.textContent, KeepWarmRuntime.ProbeText)
    assertEquals(probe.maxTokensOverride, Some(64))
    assertEquals(probe.meterKind, LlmKernel.MeterKind.Probe, "warm-up traffic must not be metered as business")

end KeepWarmRuntimeSpec
