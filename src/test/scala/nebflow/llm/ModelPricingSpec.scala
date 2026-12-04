package nebflow.llm

import io.circe.Json
import io.circe.parser.parse
import munit.FunSuite
import nebflow.core.compact.ColdPreCompactConfig

/**
 * `ModelPricing` / `cacheGovernance` 配置面判据（cache-keepwarm 批 2026-11-28）。
 *
 * 判据：
 *   P1 **标价≠实付**：行必须显式声明 `source`；未声明/不可识别 ⇒ 该行被丢弃（失败
 *      闭锁），不会被当成「官方价」偷偷用于真实发送。
 *   P2 **按 provider/model/route 对齐**：同一 model 在中转与直连可分别定价；
 *      精确 route 命中优先于无 route 行；无命中 ⇒ None（未知）。
 *   P3 **active 资格**：`Reference` 永不 active；价格/TTL/续租能力缺项 ⇒ 不可 active。
 *   P4 **配置 fail-safe**：`cacheGovernance` 缺节/垃圾 ⇒ 缺省（保温 shadow、冷压关闭）。
 *   P5 **设计片段被修正为 JSON 节**：`pricingByModel`/`keepWarm`/`coldPreCompact` 三段可装载，
 *      且 `coldPreCompact.enabled` 缺省 **false**（受控开关默认关闭）。
 *
 * 运行入口：`sbt "Test/testOnly nebflow.llm.ModelPricingSpec"`
 */
class ModelPricingSpec extends FunSuite:

  private def row(json: String): Either[String, ModelPricing] =
    ModelPricing.decodeRow("P/M", parse(json).toOption.get)

  test("P1 a row without a recognised price source is dropped (fail closed, no silent list-price assumption)"):
    val noSource = row("""{"inputPerMTok":3,"cacheReadPerMTok":0.3,"outputPerMTok":15,"ttlSec":300}""")
    assert(noSource.isLeft, s"expected Left, got $noSource")
    assert(noSource.left.getOrElse("").contains("source"), noSource.toString)

  test("P1 explicit reference source stays untrusted for real sends"):
    val ref = row(
      """{"source":"reference","inputPerMTok":3,"cacheReadPerMTok":0.3,"outputPerMTok":15,"ttlSec":300,"renewal":"automatic-request-renewal"}"""
    )
    val p = ref.getOrElse(fail(ref.toString))
    assertEquals(p.source, PriceSource.Reference)
    assert(!p.activeEligible, "reference pricing must never be active-eligible")
    assert(p.ineligibleReasons.exists(_.contains("reference")), p.ineligibleReasons.toString)

  test("P1 configured row with complete cache semantics is active-eligible"):
    val cfg = row(
      """{"source":"config","scheme":"explicit-ephemeral","inputPerMTok":3,"cacheWritePerMTok":3.75,"cacheReadPerMTok":0.3,"outputPerMTok":15,"ttlSec":300,"renewal":"automatic-request-renewal"}"""
    )
    val p = cfg.getOrElse(fail(cfg.toString))
    assert(p.activeEligible, p.ineligibleReasons.toString)
    assert(p.usesWritePremium)

  test("P3 missing TTL or renewal support keeps a row out of active mode"):
    val noTtl = row(
      """{"source":"config","inputPerMTok":3,"cacheReadPerMTok":0.3,"outputPerMTok":15,"renewal":"automatic-request-renewal"}"""
    ).getOrElse(fail("decode"))
    assert(noTtl.ineligibleReasons.contains("ttl-unknown"))
    val unknownRenewal = row(
      """{"source":"config","inputPerMTok":3,"cacheReadPerMTok":0.3,"outputPerMTok":15,"ttlSec":300}"""
    ).getOrElse(fail("decode"))
    assertEquals(unknownRenewal.renewal, RenewalSupport.Unknown)
    assert(!unknownRenewal.activeEligible)

  test("P2 lookup is provider+model+route specific, and a route row beats the generic row"):
    val generic = ModelPricing("IricalGemini", "gemini-4-hydrogen", inputPerMTok = Some(BigDecimal(1.5)))
    val relay = ModelPricing(
      "IricalGemini",
      "gemini-4-hydrogen",
      route = "openai#sub.lrical.com",
      inputPerMTok = Some(BigDecimal(2.0))
    )
    val table = ModelPricingTable(List(generic, relay), referenceFallback = false)
    assertEquals(
      table.resolve("IricalGemini", "gemini-4-hydrogen", "openai#sub.lrical.com").map(_.inputPerMTok),
      Some(Some(BigDecimal(2.0)))
    )
    assertEquals(
      table.resolve("IricalGemini", "gemini-4-hydrogen", "openai#api.other.com").map(_.inputPerMTok),
      Some(Some(BigDecimal(1.5)))
    )
    assertEquals(table.resolve("IricalGemini", "unknown-model", ""), None)
    assertEquals(ModelPricingTable.routeOf("OpenAI", "https://sub.lrical.com/"), "openai#sub.lrical.com")

  test("keep-warm switch defaults off and its persisted config round-trips"):
    val default = CacheGovernanceConfig.load(None)
    assertEquals(default.keepWarm.mode, KeepWarmMode.Shadow)
    val activeJson = parse("""{"keepWarm":{"mode":"active","failureCooldownMs":900000}}""").toOption.get
    val active = CacheGovernanceConfig.load(Some(activeJson))
    assertEquals(active.keepWarm.mode, KeepWarmMode.Active)
    assertEquals(active.keepWarm.failureCooldownMs, 900_000L)
    val roundTrip = CacheGovernanceConfig.load(Some(CacheGovernanceConfig.toJson(active)))
    assertEquals(roundTrip.keepWarm.mode, KeepWarmMode.Active)
    assertEquals(roundTrip.keepWarm.failureCooldownMs, 900_000L)

  test("keep-warm toggle defaults off and persisted config round-trips"):
    val default = CacheGovernanceConfig.load(None)
    assertEquals(default.keepWarm.mode, KeepWarmMode.Shadow)
    val activeJson = parse("""{"keepWarm":{"mode":"active","failureCooldownMs":900000}}""").toOption.get
    val active = CacheGovernanceConfig.load(Some(activeJson))
    assertEquals(active.keepWarm.mode, KeepWarmMode.Active)
    assertEquals(active.keepWarm.failureCooldownMs, 900_000L)
    val roundTrip = CacheGovernanceConfig.load(Some(CacheGovernanceConfig.toJson(active)))
    assertEquals(roundTrip.keepWarm.mode, KeepWarmMode.Active)
    assertEquals(roundTrip.keepWarm.failureCooldownMs, 900_000L)

  test("P4 garbage config section decodes to the safe defaults (shadow + cold compaction off)"):
    List("""{"cacheGovernance": 42}""", """{"cacheGovernance": {"keepWarm": "nope"}}""").foreach { raw =>
      val cfg = parse(raw).toOption.flatMap(_.hcursor.downField("cacheGovernance").focus)
      val loaded = CacheGovernanceConfig.load(cfg)
      assertEquals(loaded.keepWarm.mode, KeepWarmMode.Shadow)
      assert(!loaded.keepWarmSendsEnabled, "shadow must never send")
      assert(!loaded.coldPreCompact.enabled)
    }
    assertEquals(CacheGovernanceConfig.load(None).keepWarm.mode, KeepWarmMode.Shadow)

  test("P5 the design §4.4 sections load from a JSON node (HOCON snippet corrected) and cold compaction defaults OFF"):
    val raw =
      """{"cacheGovernance":{
        |  "pricingByModel":{
        |    "IricalGemini/gemini-4-hydrogen":{"source":"config","scheme":"auto-prefix","inputPerMTok":1.5,
        |      "cacheReadPerMTok":0.15,"outputPerMTok":7.5,"ttlSec":300,"renewal":"automatic-request-renewal"}
        |  },
        |  "keepWarm":{"mode":"active","safetyMargin":0.4,"maxWarmsPerSession":3,"sessionBudgetUsd":0.1},
        |  "coldPreCompact":{"thresholdTokens":30000,"minSavingsRatio":0.35}
        |}}""".stripMargin
    val node = parse(raw).toOption.flatMap(_.hcursor.downField("cacheGovernance").focus)
    val cfg = CacheGovernanceConfig.load(node)
    assertEquals(cfg.keepWarm.mode, KeepWarmMode.Active)
    assertEquals(cfg.keepWarm.maxWarmsPerSession, 3)
    assertEquals(cfg.keepWarm.safetyMargin, 0.4)
    assertEquals(cfg.coldPreCompact.thresholdTokens, 30_000)
    assertEquals(cfg.coldPreCompact.minSavingsRatio, 0.35)
    assert(!cfg.coldPreCompact.enabled, "cold compaction stays an explicit opt-in")
    assert(cfg.pricing.resolve("IricalGemini", "gemini-4-hydrogen", "").exists(_.activeEligible))

  test("P4 outgoing config keeps the section round-trippable (no silent key loss on settings saves)"):
    val cfg = CacheGovernanceConfig.default.copy(
      keepWarm = KeepWarmConfig(mode = KeepWarmMode.Active, maxWarmsPerSession = 2),
      coldPreCompact = ColdPreCompactConfig(enabled = true, thresholdTokens = 25_000)
    )
    val re = CacheGovernanceConfig.load(Some(CacheGovernanceConfig.toJson(cfg)))
    assertEquals(re.keepWarm.mode, KeepWarmMode.Active)
    assertEquals(re.coldPreCompact.thresholdTokens, 25_000)
    assert(re.coldPreCompact.enabled)

  test("reference defaults are marked Reference and cover the local relay aliases used by the design"):
    val alias = ModelPricingTable.empty.resolve("IricalGemini", "gemini-4-hydrogen", "")
    assert(alias.exists(_.source == PriceSource.Reference), alias.toString)
    assert(ModelPricingTable.empty.resolve("IricalGpt", "gpt-6-luna", "").exists(_.source == PriceSource.Reference))
    // 参考表只说「怎么算」，不授权真实发送
    assert(alias.forall(!_.activeEligible), "reference alias must not be active-eligible")

end ModelPricingSpec
