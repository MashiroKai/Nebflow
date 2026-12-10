package nebflow.llm

import cats.effect.{IO, Ref}
import cats.syntax.all.*
import munit.CatsEffectSuite
import nebflow.shared.*
import sttp.capabilities.fs2.Fs2Streams
import sttp.client4.StreamBackend

import scala.concurrent.duration.*

/**
 * 统一模型层 golden（模型分配规则引擎 P1，行为等价）：新 `ModelDecision` 与旧直接调用逐项相等。
 *
 * 覆盖（本文件，无需数据根 sidecar 的场景）：
 *   - 无槽（sessionId=None）× 有钉 / 无钉：组合结果 = 旧 `pin.fold(base)` 组合；
 *   - 钉链失效（钉首不在配置）：组合仍按钉链物化（失效判据在 AgentSessionExecution 上游，不变）；
 *   - 全部超限：spawnPin = None 且 assign 不占坑；
 *   - 占坑幂等：同 actor 二次 spawnPin 不迁移；
 *   - trace：每个候选至少一条 `candidate` 命中。
 *
 * 未覆盖（P1 后续补齐，需数据根 fixture）：有槽（slot sidecar）、时段内外（需固定时钟注入）、
 * 小模型、决策路由——这些类别的 golden 在 P1 收尾前补，见终报「未闭环项」。
 */
class ModelDecisionGoldenSpec extends CatsEffectSuite:

  override val munitIOTimeout = 60.seconds

  private val NullBackend = null.asInstanceOf[StreamBackend[IO, Fs2Streams[IO]]]

  private def provider(cap: Option[Int], models: String*): ProviderConfig =
    ProviderConfig(
      baseUrl = "http://127.0.0.1:1/",
      apiKey = "fake-key-not-a-secret",
      protocol = LlmProtocol.OpenAI,
      models = models.toList.map(m => ModelConfig(m, contextWindow = 1000)),
      maxConcurrentActors = cap
    )

  private val cfg: NebflowServiceConfig =
    NebflowServiceConfig(
      llm = ServiceLlmConfig(
        providers = Map("a" -> provider(Some(1), "m1"), "b" -> provider(None, "m1")),
        fallback = Some(AgentModelConfig(Some("a/m1"), Nil))
      )
    )

  private def reg: IO[ProviderRegistry] =
    Ref.of[IO, NebflowServiceConfig](cfg).map(r => new ProviderRegistry(r, NullBackend))

  private val base: Option[AgentModelConfig] = Some(AgentModelConfig(Some("b/m1"), Nil))
  private val pinned: PinnedChain = ProviderConcurrency.pinAt(List("a" -> "m1", "b" -> "m1"), 0)

  test("rule spawn returns a token and consumes queue timeout") {
    import nebflow.llm.rules.{ModelRuleDsl, ModelRuleStore}
    val loaded =
      ModelRuleStore.Loaded(ModelRuleDsl.parse("rule limited { model a/m1 queue-seconds 0 }").toOption.get, None)
    val ctx = ModelRuleDsl.Session(Some("root"), None, "main-chat", java.time.LocalDateTime.of(2026, 1, 1, 12, 0))
    for
      r <- reg
      counts <- ProviderConcurrency.create()
      first <- ModelDecision.spawnPin(
        r,
        counts,
        "rule-1",
        "agent",
        base,
        Some(ctx),
        generation = "g1",
        loadedRules = Some(loaded)
      )
      denied <- ModelDecision
        .spawnPin(r, counts, "rule-2", "agent", base, Some(ctx), generation = "g2", loadedRules = Some(loaded))
        .attempt
      _ = assert(first.ruleToken.nonEmpty, "rule assignment must return its release token")
      _ = assert(denied.isLeft, "zero queue timeout must reject a full provider")
      _ <- first.ruleToken.traverse_(counts.release)
      snapshot <- counts.get
    yield assert(snapshot.byProvider.isEmpty)
  }

  test("empty rule candidates reject immediately with legacy classification") {
    import nebflow.llm.rules.{ModelRuleDsl, ModelRuleStore}
    val loaded =
      ModelRuleStore.Loaded(ModelRuleDsl.parse("rule empty { model missing/m1 queue-seconds 60 }").toOption.get, None)
    val ctx = ModelRuleDsl.Session(Some("root"), None, "main-chat", java.time.LocalDateTime.of(2026, 1, 1, 12, 0))
    cats.effect.testkit.TestControl.executeEmbed(for
      r <- reg
      counts <- ProviderConcurrency.create()
      result <- IO.race(
        ModelDecision
          .spawnPin(r, counts, "empty", "agent", base, Some(ctx), generation = "g", loadedRules = Some(loaded))
          .attempt,
        IO.sleep(1.second)
      )
      state <- counts.ruleSnapshot
      _ = assert(
        result.fold(_.swap.toOption.exists(_.isInstanceOf[ModelDecision.RuleDispatchRejected]), _ => false),
        s"expected RuleDispatchRejected, got timeout or $result"
      )
      _ = assertEquals(state._2, Nil)
    yield ())
  }

  test("full rule candidates queue until timeout then reject") {
    import nebflow.llm.rules.{ModelRuleDsl, ModelRuleStore}
    val loaded =
      ModelRuleStore.Loaded(ModelRuleDsl.parse("rule limited { model a/m1 queue-seconds 5 }").toOption.get, None)
    val ctx = ModelRuleDsl.Session(Some("root"), None, "main-chat", java.time.LocalDateTime.of(2026, 1, 1, 12, 0))
    for
      counts <- ProviderConcurrency.create()
      r <- reg
      control <- cats.effect.testkit.TestControl.execute(for
        first <- ModelDecision.spawnPin(
          r,
          counts,
          "owner",
          "agent",
          base,
          Some(ctx),
          generation = "g1",
          loadedRules = Some(loaded)
        )
        second <- ModelDecision
          .spawnPin(r, counts, "waiter", "agent", base, Some(ctx), generation = "g2", loadedRules = Some(loaded))
          .attempt
          .start
        result <- second.joinWithNever
        _ = assert(
          result.swap.toOption.exists(_.isInstanceOf[ModelDecision.RuleDispatchRejected]),
          s"full waiter must reject with RuleDispatchRejected: $result"
        )
        _ <- first.ruleToken.traverse_(counts.release)
        state <- counts.ruleSnapshot
        _ = assert(state._1.byProvider.isEmpty && state._2.isEmpty, s"ledger not clean: $state")
      yield ())
      _ <- control.tick
      queued <- counts.ruleSnapshot
      _ = assertEquals(queued._2, List("waiter"))
      _ <- control.advanceAndTick(5.seconds)
      result <- control.results
    yield assert(result.exists(_.isSuccess), s"queue timeout scenario failed: $result")
  }

  test("G1 无槽无钉：resolveRequest 候选 == 旧 getCandidatesForAgent(base)") {
    for
      r <- reg
      legacy <- r.getCandidatesForAgent(base)
      d <- ModelDecision.resolveRequest(r, ModelDecision.RequestCtx(None), base)
    yield
      assertEquals(d.candidates.map(c => c.providerId -> c.model), legacy.map(c => c.providerId -> c.model))
      assertEquals(d.pin, None)
  }

  test("G2 无槽有钉：组合链 == 钉链物化（旧 agentModelWithPin 语义）") {
    for
      r <- reg
      legacy <- r.getCandidatesForAgent(Some(pinned.toAgentModelConfig))
      d <- ModelDecision.resolveRequest(r, ModelDecision.RequestCtx(None, pinnedChain = Some(pinned)), base)
    yield
      assertEquals(d.candidates.map(c => c.providerId -> c.model), legacy.map(c => c.providerId -> c.model))
      assertEquals(d.pin, Some(pinned))
  }

  test("运行 pin 保持仅新派发语义：已开始运行的会话继续使用冻结模型") {
    val runPin = nebflow.core.SlotModelPin("Nebula", Some(AgentModelConfig(Some("b/m1"), Nil)), "run-1", 123L)
    val (composed, hits) =
      ModelDecision.composeAgentModel(None, None, Some(AgentModelConfig(Some("a/m1"), Nil)), None, Some(runPin))
    assertEquals(composed, runPin.model)
    assert(hits.exists(_.detail.contains("slot run pin")))
  }

  test("无 pin 补录前的兼容路径仍按当前槽配置解析") {
    val legacyPin = nebflow.core.SlotModelPin("Nebula", Some(AgentModelConfig(Some("a/m1"), Nil)), "legacy-run", 123L)
    val ended = legacyPin.copy(running = false)
    val (composed, hits) = ModelDecision.composeAgentModel(None, None, base, None, Some(ended))
    assertEquals(composed, base)
    assert(hits.exists(_.detail.contains("new run")))
  }

  test("G3 钉链失效判据：组合仍按钉链物化，失效回落由上游 pinVerdict 决定（不变）") {
    val stale = ProviderConcurrency.pinAt(List("gone" -> "x"), 0)
    val (composed, _) = ModelDecision.composeAgentModel(None, None, base, Some(stale))
    assertEquals(composed, Some(stale.toAgentModelConfig))
  }

  test("G4 全部超限：spawnPin = None 且不占坑") {
    for
      r <- reg
      counts <- ProviderConcurrency.create()
      // 占满 a（cap=1）后，链 = [a/m1] ⇒ 全满 ⇒ None
      _ <- ModelDecision.spawnPin(r, counts, "actor-1", "agent", Some(AgentModelConfig(Some("a/m1"), Nil)))
      d <- ModelDecision.spawnPin(r, counts, "actor-2", "agent", Some(AgentModelConfig(Some("a/m1"), Nil)))
      c <- counts.get
    yield
      assertEquals(d.pin, None)
      assert(!c.byProvider.values.exists(_.contains("actor-2")), "all-full must not occupy a slot")
  }

  test("G5 占坑幂等：同 actor 二次 spawnPin（同一 agent 链）不迁移，返回首钉") {
    // 注意：幂等路径按「现链里找首钉 provider 的下标」回快照（ProviderConcurrency.assign:
    // 幂等分支 indexWhere）——故二次派发的链必须与首次同源（生产同 agent 同链）。
    // 换链二次派发会返回 None，这是既有行为，P1 逐字保留，不在本批修改。
    for
      r <- reg
      counts <- ProviderConcurrency.create()
      first <- ModelDecision.spawnPin(r, counts, "actor-x", "agent", base)
      again <- ModelDecision.spawnPin(r, counts, "actor-x", "agent", base)
    yield
      assertEquals(first.pin.map(_.headRef), Some("b/m1"))
      assertEquals(again.pin.map(_.headRef), first.pin.map(_.headRef))
  }

  test("G6 trace：每个候选至少一条 candidate 命中（并打印真实 trace 样例）") {
    for
      r <- reg
      d <- ModelDecision.resolveRequest(r, ModelDecision.RequestCtx(None), base)
    yield
      d.trace.foreach(h => println(s"[TRACE-SAMPLE] ${h.step} :: ${h.detail}"))
      val candHits = d.trace.count(_.step == "candidate")
      assertEquals(candHits, d.candidates.size)
      assert(d.candidates.nonEmpty, "fixture must yield at least one candidate")
  }

  test("team warning and switch proposal do not switch a chain") {
    import nebflow.llm.rules.{ModelRuleDsl, ModelRuleStore}
    val script = ModelRuleDsl.parse("rule retired { level team switch b/m1 confirm }").toOption.get
    val ctx = ModelRuleDsl.Session(Some("team"), None, "delegate", java.time.LocalDateTime.of(2026, 1, 1, 12, 0))
    assert(ModelRuleDsl.warnings(script).nonEmpty)
    assert(ModelDecision.switchProposals(ModelRuleStore.Loaded(script, None), ctx).isEmpty)
    val root = ModelRuleDsl.parse("rule proposal { level root switch b/m1 confirm }").toOption.get
    assertEquals(
      ModelDecision.switchProposals(ModelRuleStore.Loaded(root, None), ctx.copy(level = Some("root"))).map(_.ref),
      List("b/m1")
    )
  }

  test("rule level follows registered kind and Flow spawn declarations") {
    import nebflow.actor.AgentKind
    assertEquals(ModelDecision.ruleLevel(AgentKind.Root, false, false), Some("root"))
    assertEquals(ModelDecision.ruleLevel(AgentKind.Flow, true, false), Some("node"))
    assertEquals(ModelDecision.ruleLevel(AgentKind.Flow, true, true), Some("subtask"))
    assertEquals(ModelDecision.ruleLevel(AgentKind.Flow, false, false), None)
    assertEquals(ModelDecision.ruleLevel(AgentKind.Delegate, false, false), Some("subtask"))
    assertEquals(ModelDecision.ruleLevel(AgentKind.External, false, false), None)
  }

end ModelDecisionGoldenSpec
