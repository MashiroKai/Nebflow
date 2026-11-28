package nebflow.core.compact

import cats.effect.IO
import io.circe.JsonObject
import munit.CatsEffectSuite
import nebflow.agent.ColdPreCompaction
import nebflow.llm.{
  CacheGovernanceConfig,
  CacheGovernanceMetrics,
  KeepWarmConfig,
  ModelPricing,
  ModelPricingTable,
  PriceSource,
  RenewalSupport
}
import nebflow.shared.{ContentBlock, Message, MessageRole}

/**
 * 冷态小 LLM 预压缩判据（cache-keepwarm 批 2026-11-28，设计 §3）。
 *
 * 判据：
 *   K1 **受控开关**：`enabled = false` ⇒ 不评估、不调用小模型、零成本；
 *   K2 **冷态门**：仍热（idle < coldAfter）⇒ 不压（热态走既有 L2 主模型内联压缩）；
 *   K3 **成本门**：价格未知 / 小模型不比主模型便宜 / 净节省率与绝对金额不达标 ⇒ 不调用；
 *      小模型引用与主模型相同时无损回退；
 *   K4 **保真**：摘要 + 保留尾部必须 ① 含最新真人指令 ② 工具调用/结果配对完整
 *      ③ 摘要在长度窗内；任一不满足 ⇒ 回退，绝不写半成品；
 *   K5 **无损回退**：超时 / 空回文 / 异常 / 摘要过短过长 / 配对破损 ⇒ 回退到 L0 结果
 *      （或原样），并记录原因（`cold_precompact_runs_total{outcome}`）；
 *   K6 **无生产请求**：全部判据在假小模型 + 注入时钟下完成，不发真实请求。
 *
 * 运行入口：`sbt "Test/testOnly nebflow.core.compact.ColdPreCompactSpec"`
 */
class ColdPreCompactSpec extends CatsEffectSuite:

  private val T0 = 1_700_000_000_000L

  private def conversation(turns: Int, resultChars: Int, ts: Long = T0): List[Message] =
    val pairs = (1 to turns).toList.flatMap { i =>
      List(
        Message(
          MessageRole.Assistant,
          Right(List(ContentBlock.ToolUse(s"tu$i", "Read", JsonObject.empty, None))),
          timestamp = ts
        ),
        Message(
          MessageRole.User,
          Right(List(ContentBlock.ToolResult(s"tu$i", "x" * resultChars, None))),
          timestamp = ts
        )
      )
    }
    pairs :+ Message(MessageRole.User, Left("FINAL HUMAN INSTRUCTION — do not lose me"), timestamp = ts)

  private val cfgOn =
    ColdPreCompactConfig(enabled = true, thresholdTokens = 3_000, keepRecentMessages = 6, minSummaryChars = 100)

  private val econGood = ColdPreCompact.Economics(
    mainInputPerMTok = Some(BigDecimal("3.00")),
    smallInputPerMTok = Some(BigDecimal("0.10")),
    smallOutputPerMTok = Some(BigDecimal("0.50"))
  )

  /** 一个够长、能过保真闸的中性摘要。 */
  private val goodSummary: String =
    ("UNFINISHED WORK: finish the batch. CONSTRAINTS: no production requests. " +
      "DECISIONS: pricing table is config-sourced. STATE: tests pending. " * 6).trim

  // ── K1：受控开关 ─────────────────────────────────────────────────────

  test("K1 disabled by default: no assessment, no small-model call, zero cost (negative control)"):
    var calls = 0
    val msgs = conversation(10, 4_000)
    val a = ColdPreCompact.assess(msgs, Some(T0), T0 + 3_600_000L, ColdPreCompactConfig(), econGood)
    assert(!a.l1Wanted)
    assertEquals(a.l1SkipReason, Some("disabled"))
    assertEquals(a.l0Applied, false, "no L0 either while the switch is off")
    val out = ColdPreCompact
      .execute(a, ColdPreCompactConfig(), _ => IO { calls += 1; Some(goodSummary) })
      .unsafeRunSync()
    assertEquals(calls, 0)
    assertEquals(out.getClass.getSimpleName, "Unchanged")

  // ── K2：冷态门 ───────────────────────────────────────────────────────

  test("K2 a still-hot cache skips cold compaction (hot limit is L2's job)"):
    val msgs = conversation(10, 4_000)
    val a = ColdPreCompact.assess(msgs, Some(T0), T0 + 60_000L, cfgOn, econGood)
    assert(!a.l1Wanted)
    assertEquals(a.l1SkipReason, Some("cache-still-hot"))

  // ── K3：成本门 ───────────────────────────────────────────────────────

  test("K3 unknown prices keep L1 switched off (fail closed, no guessing)"):
    val msgs = conversation(10, 4_000)
    val a = ColdPreCompact.assess(msgs, Some(T0), T0 + 3_600_000L, cfgOn, ColdPreCompact.Economics(None, None, None))
    assert(!a.l1Wanted)
    assertEquals(a.l1SkipReason, Some("main-model-price-unknown"))

  test("K3 a small model that is not cheaper than the main model can never be profitable"):
    val msgs = conversation(10, 4_000)
    val same = econGood.copy(smallInputPerMTok = Some(BigDecimal("3.00")))
    val a = ColdPreCompact.assess(msgs, Some(T0), T0 + 3_600_000L, cfgOn, same)
    assertEquals(a.l1SkipReason, Some("small-model-not-cheaper-than-main"))

  test("K3 design §3.2 last row: Gemini Hydrogen x Gemini 3.8 Flash is net-negative and gets refused"):
    val gemini = ColdPreCompact.Economics(
      mainInputPerMTok = Some(BigDecimal("1.50")),
      smallInputPerMTok = Some(BigDecimal("0.75")),
      smallOutputPerMTok = Some(BigDecimal("3.75"))
    )
    val saved = ColdPreCompact.netSavingsUsd(200_000, gemini).getOrElse(fail("expected a number"))
    assert(saved < 0, s"expected negative net savings, got $saved")
    assertEquals(ColdPreCompact.economicsGate(200_000, gemini), Some("absolute-savings-below-floor"))

  test("K3 profitable combination passes the gate and reports the expected savings ratio"):
    val saved = ColdPreCompact.netSavingsUsd(50_000, econGood).getOrElse(fail("expected a number"))
    val ratio = ColdPreCompact.netSavingsRatio(50_000, econGood).getOrElse(0.0)
    assert(saved > 0, s"expected positive savings, got $saved")
    assert(ratio > 0.5, s"expected a high savings ratio, got $ratio")
    assertEquals(ColdPreCompact.economicsGate(50_000, econGood), None)

  // ── K4 / K6：保真与成功路径 ──────────────────────────────────────────

  test(
    "K4 cold + over threshold + profitable ⇒ L1 compacts, keeps the newest human instruction and keeps tool pairing intact"
  ):
    val msgs = conversation(10, 4_000)
    val a = ColdPreCompact.assess(msgs, Some(T0), T0 + 3_600_000L, cfgOn, econGood)
    assert(a.l1Wanted, a.l1SkipReason.toString)
    assert(a.l0Applied, "L0 must run before L1 (zero-cost shrink first)")
    val outcome = ColdPreCompact.execute(a, cfgOn, _ => IO.pure(Some(goodSummary))).unsafeRunSync()
    outcome match
      case ColdPreCompact.Compacted(reason, out, saved) =>
        assertEquals(reason, "l1-cold-precompact")
        assert(saved > 0, s"expected token savings, got $saved")
        assert(out.head.textContent.startsWith(ColdPreCompact.SummaryMarker.trim))
        assert(out.exists(_.textContent.contains("FINAL HUMAN INSTRUCTION")), "newest human instruction must survive")
        assert(ColdPreCompact.pairingIntact(out), "tool_use / tool_result pairing must stay intact")
        assert(out.size < msgs.size)
      case other => fail(s"expected Compacted, got $other")

  test("K4 tail boundary never splits a tool_use / tool_result pair (keeps the newest human instruction)"):
    val msgs = conversation(12, 500)
    for keep <- 1 to 12 do
      ColdPreCompact.tailBoundary(msgs, keep).foreach { idx =>
        val tail = msgs.drop(idx)
        assert(ColdPreCompact.pairingIntact(tail), s"keep=$keep idx=$idx splits a tool pair")
        assert(
          tail.exists(m => m.content == Left("FINAL HUMAN INSTRUCTION — do not lose me")),
          s"keep=$keep idx=$idx dropped the newest human instruction"
        )
      }

  // ── K5：无损回退（超时 / 空回文 / 破损摘要 / 异常）───────────────────

  test("K5 an empty reply falls back to the L0 result instead of writing a half-baked summary"):
    val msgs = conversation(10, 4_000)
    val a = ColdPreCompact.assess(msgs, Some(T0), T0 + 3_600_000L, cfgOn, econGood)
    val outcome = ColdPreCompact.execute(a, cfgOn, _ => IO.pure(None)).unsafeRunSync()
    outcome match
      case ColdPreCompact.MicroCompacted(reason, out, _) =>
        assertEquals(reason, "l1-empty-reply-fallback")
        assertEquals(out, a.messagesAfterL0, "fallback must be byte-identical to the L0 result")
      case other => fail(s"expected MicroCompacted, got $other")

  test("K5 a too-short (lossy) summary falls back; a too-long one does too (did not compress)"):
    val msgs = conversation(10, 4_000)
    val a = ColdPreCompact.assess(msgs, Some(T0), T0 + 3_600_000L, cfgOn, econGood)
    ColdPreCompact.execute(a, cfgOn, _ => IO.pure(Some("ok"))).unsafeRunSync() match
      case ColdPreCompact.MicroCompacted(reason, _, _) => assertEquals(reason, "l1-summary-too-short-fallback")
      case other => fail(s"expected too-short fallback, got $other")
    ColdPreCompact.execute(a, cfgOn, _ => IO.pure(Some("y" * 100_000))).unsafeRunSync() match
      case ColdPreCompact.MicroCompacted(reason, _, _) => assertEquals(reason, "l1-summary-too-long-fallback")
      case other => fail(s"expected too-long fallback, got $other")

  test("K5 a small-model exception falls back without touching history"):
    val msgs = conversation(10, 4_000)
    val a = ColdPreCompact.assess(msgs, Some(T0), T0 + 3_600_000L, cfgOn, econGood)
    val outcome = ColdPreCompact
      .execute(a, cfgOn, _ => IO.raiseError(new RuntimeException("boom")))
      .unsafeRunSync()
    assert(outcome.reason.startsWith("l1-error-fallback"), outcome.reason)

  test("K5 timeout falls back (no indefinite wake-up stall)"):
    val msgs = conversation(10, 4_000)
    val a = ColdPreCompact.assess(msgs, Some(T0), T0 + 3_600_000L, cfgOn, econGood)
    ColdPreCompact
      .execute(a, cfgOn.copy(timeoutMs = 50L), _ => IO.never)
      .map { outcome =>
        assertEquals(outcome.reason, "l1-timeout-fallback")
      }

  // ── 装配面：小模型 = 主模型 ⇒ 负优化闸 ───────────────────────────────

  test("L1 is skipped when the configured small model resolves to the main model (SchemePolicy fallback)"):
    val cfg = CacheGovernanceConfig(
      pricing = ModelPricingTable(
        List(
          ModelPricing(
            "P",
            "M",
            scheme = nebflow.llm.CacheScheme.AutoPrefix,
            inputPerMTok = Some(BigDecimal(3)),
            cacheReadPerMTok = Some(BigDecimal("0.3")),
            outputPerMTok = Some(BigDecimal(15)),
            ttlSec = Some(300),
            renewal = RenewalSupport.AutomaticRequestRenewal,
            source = PriceSource.Config
          )
        ),
        referenceFallback = false
      ),
      keepWarm = KeepWarmConfig(),
      coldPreCompact = cfgOn
    )
    var calls = 0
    val out = ColdPreCompaction
      .run(
        messages = conversation(10, 4_000),
        nowMs = T0 + 3_600_000L,
        cfg = cfg,
        mainRef = Some("P/M"),
        smallRef = Some("P/M"),
        callSmall = _ => IO { calls += 1; Some(goodSummary) }
      )
      .unsafeRunSync()
    assertEquals(out, None)
    assertEquals(calls, 0)
    val runs = CacheGovernanceMetrics.snapshot.coldPreCompactRuns
    assert(runs.keys.exists(_.contains("small-model-same-as-main")), runs.toString)

end ColdPreCompactSpec
