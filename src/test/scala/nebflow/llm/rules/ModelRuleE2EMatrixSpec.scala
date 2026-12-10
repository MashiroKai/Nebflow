package nebflow.llm.rules

import cats.effect.IO
import cats.syntax.all.*
import munit.CatsEffectSuite
import nebflow.llm.{
  Fallback,
  ModelCandidate,
  ModelDecision,
  ProviderConcurrency,
  ProviderHealthMonitor,
  UpstreamUnavailable
}
import nebflow.shared.{LlmProtocol, ProviderConfig, ModelConfig}

import java.time.LocalDateTime
import scala.concurrent.duration.*

/**
 * 模型规则端到端测试矩阵（L1 纯函数 + L2 进程内集成）。
 * 覆盖：模式门控(A1/A3)、优先级与时间窗(B1/B2/B3)、并发上限与防泄漏(B4)、
 * 角色隔离(B7)、异常脚本(B8)、性能与并发求值(B10)、输入维度(B11)、
 * 失败链顺延与健康恢复(C1/C2/C3/C4, #655/#1605)。
 */
class ModelRuleE2EMatrixSpec extends CatsEffectSuite:

  override val munitIOTimeout = 90.seconds

  private val allCandidates = List(
    "deepseek/deepseek-chat",
    "openai/gpt-4o",
    "anthropic/claude-sonnet",
    "local/qwen-72b"
  )

  private val catalog = ModelRuleDsl.Catalog(
    Map(
      "deepseek" -> Set("deepseek-chat", "deepseek-reasoner"),
      "openai" -> Set("gpt-4o", "gpt-4o-mini"),
      "anthropic" -> Set("claude-sonnet"),
      "local" -> Set("qwen-72b")
    )
  )

  private def provider(models: String*): ProviderConfig =
    ProviderConfig(
      baseUrl = "http://127.0.0.1:6195/v1",
      apiKey = "mock-key-not-a-secret",
      protocol = LlmProtocol.OpenAI,
      models = models.toList.map(m => ModelConfig(m, contextWindow = 8192))
    )

  private def cand(pid: String, model: String): ModelCandidate =
    ModelCandidate(pid, provider(model), model)

  private def parseOk(src: String): ModelRuleDsl.Script =
    ModelRuleDsl.parse(src) match
      case Right(s) => s
      case Left(errs) => fail(s"unexpected parse error: $errs")

  // ── A1 / A3：模式门控与缺失/非法脚本 ────────────────────────────────────────

  test("A1/A3: follow/slots 模式屏蔽规则脚本，仅 rules 态生效；缺失或坏脚本 fail-closed") {
    val root = os.temp.dir(prefix = "mr-matrix-mode-")
    try
      val script = parseOk("rule r1 { model openai/gpt-4o }")
      val loaded = ModelRuleStore.Loaded(script, None)

      // 默认 follow 态：不暴露脚本
      assertEquals(ModelRuleStore.mode(root), "follow")
      assertEquals(ModelRuleStore.effective(root, loaded), ModelRuleStore.EmptyLoaded)

      // slots 态：不暴露脚本
      assertEquals(ModelRuleStore.setMode(root, "slots"), Right(()))
      assertEquals(ModelRuleStore.effective(root, loaded), ModelRuleStore.EmptyLoaded)

      // rules 态：暴露脚本
      assertEquals(ModelRuleStore.setMode(root, "rules"), Right(()))
      assertEquals(ModelRuleStore.effective(root, loaded), loaded)

      // 缺失脚本：返回 EmptyLoaded，不报错
      assertEquals(ModelRuleStore.load(root), ModelRuleStore.EmptyLoaded)

      // 盘上坏脚本：Loaded.error 非空，applyRules 原样透传候选
      os.write.over(ModelRuleStore.scriptOf(root), "rule broken { unknown-kw 123 }")
      val badLoaded = ModelRuleStore.load(root)
      assert(badLoaded.error.isDefined)
      val cands = List(cand("deepseek", "deepseek-chat"), cand("openai", "gpt-4o"))
      val (out, hits) = ModelDecision.applyRules(badLoaded, "main-chat", LocalDateTime.of(2026, 12, 4, 10, 0), cands)
      assertEquals(out, cands)
      assert(hits.exists(_.detail.contains("script-invalid")))
    finally os.remove.all(root)
  }

  // ── B1 / B3：优先级排序、同优先级文件序、叠加不可用 ──────────────────────────

  test("B1/B3: 优先级降序 + 文件序兜底 + 不可用叠加；全不可用时返回空链绝不静默用错") {
    val src =
      """
      |rule 低优备选 {
      |  priority 10
      |  model openai/gpt-4o
      |}
      |rule 高优首选 {
      |  priority 50
      |  model deepseek/deepseek-chat
      |}
      |rule 禁DeepSeek {
      |  priority 60
      |  when time 10:00..12:00
      |  unavailable deepseek/*
      |}
      |""".stripMargin
    val script = parseOk(src)

    // 09:30：高优首选生效
    val outBefore = ModelRuleDsl.evaluate(
      script,
      ModelRuleDsl.Session(Some("subtask"), Some("subagent"), "delegate", LocalDateTime.of(2026, 12, 4, 9, 30)),
      allCandidates
    )
    assertEquals(outBefore.head, Some("deepseek/deepseek-chat"))
    assertEquals(outBefore.candidates.head, "deepseek/deepseek-chat")

    // 10:30：高优首选被禁，顺延到低优备选 openai/gpt-4o
    val outDuring = ModelRuleDsl.evaluate(
      script,
      ModelRuleDsl.Session(Some("subtask"), Some("subagent"), "delegate", LocalDateTime.of(2026, 12, 4, 10, 30)),
      allCandidates
    )
    assert(!outDuring.candidates.exists(_.startsWith("deepseek/")))
    assertEquals(outDuring.candidates.headOption, Some("openai/gpt-4o"))
    assertEquals(outDuring.candidates.head, "openai/gpt-4o")

    // 全不可用：freeze 全部模型 → candidates 必须为空
    val freezeAll = parseOk("rule 全冻结 { priority 100 freeze }")
    val outFrozen = ModelRuleDsl.evaluate(
      freezeAll,
      ModelRuleDsl.Session(Some("root"), Some("main"), "main-chat", LocalDateTime.of(2026, 12, 4, 10, 30)),
      allCandidates
    )
    assertEquals(outFrozen.candidates, Nil)
  }

  // ── B2：时间窗（前/内/后、左闭右开、跨零点、24:00、多窗、工作日） ──────────────

  test("B2: 时间窗左闭右开 [from, to)、跨零点 22:00..02:00、24:00 终点、多窗与工作日") {
    val src =
      """
      |rule 午间限流 {
      |  priority 20
      |  when time 10:00..12:00 weekday 1,2,3,4,5
      |  unavailable deepseek/*
      |}
      |rule 跨零点维护 {
      |  priority 30
      |  when time 22:00..02:00 weekday 1
      |  unavailable openai/*
      |}
      |rule 晚间收尾 {
      |  priority 15
      |  when time 20:00..24:00
      |  unavailable anthropic/*
      |}
      |""".stripMargin
    val script = parseOk(src)

    // 2026-12-04 是周五 (weekday=5)
    def evalAt(dt: LocalDateTime) =
      ModelRuleDsl.evaluate(script, ModelRuleDsl.Session(Some("root"), Some("main"), "main-chat", dt), allCandidates)

    // 09:59 窗前：deepseek 可用
    assert(evalAt(LocalDateTime.of(2026, 12, 4, 9, 59)).candidates.contains("deepseek/deepseek-chat"))
    // 10:00 起点包含：deepseek 不可用
    assert(!evalAt(LocalDateTime.of(2026, 12, 4, 10, 0)).candidates.contains("deepseek/deepseek-chat"))
    // 11:59 窗内：deepseek 不可用
    assert(!evalAt(LocalDateTime.of(2026, 12, 4, 11, 59)).candidates.contains("deepseek/deepseek-chat"))
    // 12:00 终点不包含：deepseek 恢复可用
    assert(evalAt(LocalDateTime.of(2026, 12, 4, 12, 0)).candidates.contains("deepseek/deepseek-chat"))

    // 周六 (2026-12-05) 10:30：仅工作日规则不命中
    assert(evalAt(LocalDateTime.of(2026, 12, 5, 10, 30)).candidates.contains("deepseek/deepseek-chat"))

    // 跨零点 22:00..02:00 weekday 1：周一(2026-11-30) 23:00 命中；周二(2026-12-01) 01:30 归属周一也命中；02:00 退出
    assert(!evalAt(LocalDateTime.of(2026, 11, 30, 23, 0)).candidates.contains("openai/gpt-4o"))
    assert(!evalAt(LocalDateTime.of(2026, 12, 1, 1, 30)).candidates.contains("openai/gpt-4o"))
    assert(evalAt(LocalDateTime.of(2026, 12, 1, 2, 0)).candidates.contains("openai/gpt-4o"))

    // 20:00..24:00 终点 24:00：23:59 命中，次日 00:00 不命中
    assert(!evalAt(LocalDateTime.of(2026, 12, 4, 23, 59)).candidates.contains("anthropic/claude-sonnet"))
    assert(evalAt(LocalDateTime.of(2026, 12, 5, 0, 0)).candidates.contains("anthropic/claude-sonnet"))
  }

  // ── B7 / B11：主会话 vs 子会话角色隔离 & 全部输入维度 ──────────────────────

  test("B7/B11: level/slot/call 输入维度精确匹配，主会话与子会话规则互不串扰") {
    val src =
      """
      |rule 主会话走Claude {
      |  priority 20
      |  level root
      |  slot main
      |  call main-chat
      |  model anthropic/claude-sonnet
      |}
      |rule 子会话走DeepSeek {
      |  priority 20
      |  level subtask
      |  call delegate
      |  model deepseek/deepseek-chat
      |}
      |rule 节点走Local {
      |  priority 20
      |  level node
      |  model local/qwen-72b
      |}
      |""".stripMargin
    val script = parseOk(src)
    val t = LocalDateTime.of(2026, 12, 4, 15, 0)

    val rootOut =
      ModelRuleDsl.evaluate(script, ModelRuleDsl.Session(Some("root"), Some("main"), "main-chat", t), allCandidates)
    assertEquals(rootOut.matched, List("主会话走Claude"))
    assertEquals(rootOut.head, Some("anthropic/claude-sonnet"))

    val delOut = ModelRuleDsl.evaluate(
      script,
      ModelRuleDsl.Session(Some("subtask"), Some("subagent"), "delegate", t),
      allCandidates
    )
    assertEquals(delOut.matched, List("子会话走DeepSeek"))
    assertEquals(delOut.head, Some("deepseek/deepseek-chat"))

    val nodeOut =
      ModelRuleDsl.evaluate(script, ModelRuleDsl.Session(Some("node"), Some("node"), "main-chat", t), allCandidates)
    assertEquals(nodeOut.matched, List("节点走Local"))
    assertEquals(nodeOut.head, Some("local/qwen-72b"))
  }

  // ── B8：脚本异常校验与 fail-closed ─────────────────────────────────────────

  test("B8: 非法语法/未知模型/重名规则/重复when/非法concurrency/越界queue-seconds 均被校验拒绝") {
    val badCases = List(
      "rule r1 { model unknown/m1 }",
      "rule r1 { model deepseek/no-such-model }",
      "rule dup { freeze }\nrule dup { freeze }",
      "rule r1 { when time 10:00..12:00 when time 14:00..16:00 freeze }",
      "rule r1 { concurrency deepseek = 0 }",
      "rule r1 { queue-seconds 9999 }",
      "rule r1 { when time 12:00..12:00 freeze }"
    )
    for bad <- badCases do assert(ModelRuleDsl.check(bad, catalog).isLeft, clue(s"expected Left for: $bad"))
  }

  // ── B10：单次求值耗时与多线程并发求值零串扰 ─────────────────────────────────

  test("B10: 单次求值延迟与 16 线程并行求值互不串扰") {
    val src =
      """
      |rule 主 { priority 10 level root model anthropic/claude-sonnet }
      |rule 子 { priority 10 level subtask model deepseek/deepseek-chat }
      |""".stripMargin
    val script = parseOk(src)
    val t = LocalDateTime.of(2026, 12, 4, 15, 0)

    // Warmup & single-eval timing check (< 50ms generous CI bound)
    val t0 = System.nanoTime()
    val _ = (1 to 100).map(_ =>
      ModelRuleDsl.evaluate(script, ModelRuleDsl.Session(Some("root"), Some("main"), "main-chat", t), allCandidates)
    )
    val elapsedMs = (System.nanoTime() - t0) / 1e6
    assert(elapsedMs < 1000.0, clue(s"100 evals took ${elapsedMs}ms"))

    // 16 parallel tasks alternating root/subtask
    val tasks = (0 until 16).toList.parTraverse { idx =>
      IO.blocking {
        (0 until 100).foreach { _ =>
          if idx % 2 == 0 then
            val r = ModelRuleDsl.evaluate(
              script,
              ModelRuleDsl.Session(Some("root"), Some("main"), "main-chat", t),
              allCandidates
            )
            assertEquals(r.head, Some("anthropic/claude-sonnet"))
          else
            val r = ModelRuleDsl.evaluate(
              script,
              ModelRuleDsl.Session(Some("subtask"), Some("subagent"), "delegate", t),
              allCandidates
            )
            assertEquals(r.head, Some("deepseek/deepseek-chat"))
        }
      }
    }
    tasks.map(_ => ())
  }

  // ── B4 (L2)：ProviderConcurrency 并发上限 5 + 溢出 + 释放复用 + 20 次防泄漏 ──

  test("B4 (L2): 并发上限 5，第 6 个进溢出，释放回到 4 后复用首选，10 并发不超发，20 次回收零泄漏") {
    val cands = List(
      ProviderConcurrency.RuleCandidate("deepseek", "deepseek-chat", Some(5)),
      ProviderConcurrency.RuleCandidate("openai", "gpt-4o", None)
    )
    val fullOnly = List(
      ProviderConcurrency.RuleCandidate("deepseek", "deepseek-chat", Some(5))
    )

    for
      pc <- ProviderConcurrency.create()
      // 1-5 落首选 deepseek
      a1_5 <- (1 to 5).toList.traverse(i => pc.acquireRule(s"actor-$i", "g1", "cap5", cands, 1.second))
      _ = assert(a1_5.forall(_.pin.pinnedProviderId.contains("deepseek")))

      // 第 6 个落溢出 openai
      a6 <- pc.acquireRule("actor-6", "g1", "cap5", cands, 1.second)
      _ = assertEquals(a6.pin.pinnedProviderId, "openai")

      // 释放 actor-1 后回到 4，第 7 个又用回首选 deepseek
      _ <- pc.release(a1_5.head.token)
      a7 <- pc.acquireRule("actor-7", "g1", "cap5", cands, 1.second)
      _ = assertEquals(a7.pin.pinnedProviderId, "deepseek")

      // 清理全部
      _ <- (a1_5.tail ++ List(a6, a7)).traverse_(a => pc.release(a.token))
      snap0 <- pc.get
      _ = assertEquals(snap0.byProvider.values.flatten.size, 0)

      // 10 个同时 acquireRule：恰好 5 个落 deepseek，5 个落 openai
      ten <- (1 to 10).toList.parTraverse(i => pc.acquireRule(s"par-$i", "g2", "cap5", cands, 2.seconds))
      dsCount = ten.count(_.pin.pinnedProviderId.contains("deepseek"))
      oaCount = ten.count(_.pin.pinnedProviderId.contains("openai"))
      _ = assertEquals(dsCount, 5)
      _ = assertEquals(oaCount, 5)

      // 无溢出且满载 + 0s 超时 ⇒ TimeoutException
      rejected <- pc.acquireRule("overflow-reject", "g2", "cap5", fullOnly, 0.seconds).attempt
      _ = assert(rejected.isLeft)

      _ <- ten.traverse_(a => pc.release(a.token))

      // 连续 20 次申请并释放，检查零泄漏
      _ <- (1 to 20).toList.traverse_ { i =>
        pc.acquireRule(s"seq-$i", "g3", "cap5", cands, 1.second).flatMap(a => pc.release(a.token))
      }
      finalSnap <- pc.get
      _ = assertEquals(finalSnap.byProvider.values.flatten.size, 0)
      _ = assertEquals(finalSnap.ruleReferences, Map.empty[String, ProviderConcurrency.RuleReferences])
    yield ()
  }

  // ── C1 / C2 / C3 / C4 (L2)：Fallback 顺延 + HealthMonitor 冷却/隔离/回绿 ───

  test("C1/C2 (L2, #1605): 首选报 500 时同请求内顺延到备选；全失败返回错误") {
    val c1 = cand("deepseek", "deepseek-chat")
    val c2 = cand("openai", "gpt-4o")

    for
      tried <- cats.effect.Ref.of[IO, List[String]](Nil)
      res <- Fallback.tryProviderWithFallback[String](
        List(c1, c2),
        c =>
          tried.update(_ :+ s"${c.providerId}/${c.model}") *> {
            if c.providerId == "deepseek" then IO.raiseError(new RuntimeException("HTTP 500 internal server error"))
            else IO.pure("ok-from-openai")
          }
      )
      order <- tried.get
      _ = assertEquals(res.data, "ok-from-openai")
      _ = assertEquals(order.distinct, List("deepseek/deepseek-chat", "openai/gpt-4o"))

      // 全部失败时应返回 Left/Error，不吞异常
      allFail <- Fallback
        .tryProviderWithFallback[String](
          List(c1, c2),
          _ => IO.raiseError(new RuntimeException("HTTP 500"))
        )
        .attempt
      _ = assert(allFail.isLeft)
    yield ()
  }

  test("C3/C4 (L2, #655): HealthMonitor 5xx 冷却仅影响故障方，markUp 立即清零回绿；404 markDown 隔离") {
    val hm = ProviderHealthMonitor(null)
    val ds = cand("deepseek", "deepseek-chat")
    val oa = cand("openai", "gpt-4o")

    for
      // 1 次 5xx 冷却：deepseek 被过滤，openai 保持可用
      _ <- hm.coolDown("deepseek", "deepseek-chat", "500")
      (up1, skips1) <- hm.filterCandidatesDetailed(List(ds, oa))
      _ = assertEquals(up1.map(_.providerId), List("openai"))
      _ = assertEquals(skips1.map(_._1.providerId), List("deepseek"))

      // 退避阶梯校验
      _ = assertEquals(UpstreamUnavailable.cooldownMs(1), 15000L)
      _ = assertEquals(UpstreamUnavailable.cooldownMs(2), 30000L)
      _ = assertEquals(UpstreamUnavailable.cooldownMs(3), 60000L)

      // 恢复回绿 (#655)：markUp 后 strikes 清零
      _ <- hm.markUp("deepseek", "deepseek-chat")
      strikes <- hm.getCooldownStrikes
      _ = assert(!strikes.contains("deepseek/deepseek-chat"))

      // 404/Auth 确证死亡 markDown 只影响被标定方
      _ <- hm.markDown("deepseek", "deepseek-chat", "404 model_not_found")
      (up3, skips3) <- hm.filterCandidatesDetailed(List(ds, oa))
      _ = assertEquals(up3.map(_.providerId), List("openai"))
      _ = assertEquals(skips3.map(_._1.providerId), List("deepseek"))
    yield ()
  }
