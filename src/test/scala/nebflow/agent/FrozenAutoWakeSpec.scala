package nebflow.agent

import cats.effect.IO
import munit.CatsEffectSuite
import nebflow.core.delegate.DelegateFreeze

import java.nio.charset.StandardCharsets
import scala.concurrent.duration.*

/**
 * frozen-auto-wake 批（2026-12-01）：**配置变更自动唤醒 model-unavailable 冻结会话**
 * 判红锚。
 *
 * 背景（作者 2026-12-01 报障）：槽位 agent.json 的 model.preferred 改完后，因
 * `model-unavailable` 冻结的批一个都没自动恢复（引擎冻结后不自动重试——冻结回执原文
 * 「the wake is the retry」），全靠派发席手动 Mail 逐个唤醒（15+）。本件钉死：
 *
 *  1. **配置指纹**：槽位 agent.json（全部 Slots 槽目录）∪ nebflow.json `llm` 段
 *     （提供方条目增删改 / 启停 / 凭据=apiKey 同段）——任一字节变化 ⇒ 指纹必变；
 *     同输入恒同 hash（确定性）；条目序不敏感；缺席 ≠ 空内容。指纹只落 hash，
 *     绝不落原文（llm 段内含 apiKey）。
 *  2. **候选过滤（定向负控①）**：只有 `delegate-frozen:model-unavailable` 的在冻
 *     记录进唤醒计划；其它原因（llm-failure / tool-failure / engine-fault /
 *     cancelled-by-quota / 非 delegate 冻结族 / 无冻结槽）一律不动。
 *  3. **同指纹只唤醒一次（定向负控②）**：冻结时（首观测）记录配置指纹；指纹不变 ⇒
 *     绝不唤醒；指纹变化 ⇒ 唤醒**一次**并把记录翻到新指纹——同指纹下再冻结不重复
 *     唤醒（防循环）；首次观测（部署后首见 / 重启后首见）只记指纹不唤醒（不追溯
 *     引爆存量，存量由面板「唤醒全部（模型不可用）」人工清账）。
 *  4. **防抖（定向负控③）**：debounce 窗内的指纹抖动不算事件（连续保存算一次）；
 *     窗满才算。
 *  5. **错峰与上限**：同会话两次唤醒最短间隔（缺省 30s）内跳过；单事件唤醒数上限
 *     （缺省 50）截断。
 */
class FrozenAutoWakeSpec extends CatsEffectSuite:

  override def munitIOTimeout: FiniteDuration = 60.seconds

  private def bytes(s: String): Array[Byte] = s.getBytes(StandardCharsets.UTF_8)

  // ── 1. 配置指纹 ──────────────────────────────────────────────────────────

  test("fingerprint: 任一槽位 agent.json 字节变化 ⇒ 指纹必变") {
    val a = FrozenAutoWake.computeFingerprint(
      List("kernel" -> Some(bytes("{\"model\":{\"preferred\":\"glm\"}}")), "node" -> Some(bytes("{}"))),
      None
    )
    val b = FrozenAutoWake.computeFingerprint(
      List("kernel" -> Some(bytes("{\"model\":{\"preferred\":\"deepseek\"}}")), "node" -> Some(bytes("{}"))),
      None
    )
    assert(a != b, "changing model.preferred must change the fingerprint")
  }

  test("fingerprint: 同输入恒同 hash（确定性，条目序不敏感）") {
    val a = FrozenAutoWake.computeFingerprint(
      List("kernel" -> Some(bytes("x")), "node" -> Some(bytes("y"))),
      Some("{\"providers\":{}}")
    )
    val b = FrozenAutoWake.computeFingerprint(
      List("node" -> Some(bytes("y")), "kernel" -> Some(bytes("x"))),
      Some("{\"providers\":{}}")
    )
    assertEquals(a, b)
  }

  test("fingerprint: 缺席 ≠ 空内容 ≠ 有内容（三态互异）") {
    val absent = FrozenAutoWake.computeFingerprint(List("kernel" -> None), None)
    val empty = FrozenAutoWake.computeFingerprint(List("kernel" -> Some(bytes(""))), None)
    val some = FrozenAutoWake.computeFingerprint(List("kernel" -> Some(bytes("{}"))), None)
    assert(absent != empty, "absent file must not equal empty content")
    assert(empty != some)
    assert(absent != some)
  }

  test("fingerprint: 提供方条目增删改 / 启停 / 凭据（llm 段）变化 ⇒ 指纹必变") {
    def fp(llm: String) = FrozenAutoWake.computeFingerprint(List("kernel" -> Some(bytes("k"))), Some(llm))
    val base = fp("""{"providers":{"a":{"baseUrl":"https://x","apiKey":"k1","enabled":true}}}""")
    assert(
      fp("""{"providers":{"a":{"baseUrl":"https://x","apiKey":"k1","enabled":false}}}""") != base,
      "disable/enable must change fp"
    )
    assert(
      fp("""{"providers":{"a":{"baseUrl":"https://x","apiKey":"k2","enabled":true}}}""") != base,
      "credential change must change fp"
    )
    assert(
      fp("""{"providers":{"a":{"baseUrl":"https://y","apiKey":"k1","enabled":true}}}""") != base,
      "baseUrl change must change fp"
    )
    assert(
      fp(
        """{"providers":{"a":{"baseUrl":"https://x","apiKey":"k1","enabled":true},"b":{"baseUrl":"https://z","apiKey":"k3","enabled":true}}}"""
      ) != base,
      "provider add must change fp"
    )
    assert(fp("""{"providers":{}}""") != base, "provider remove must change fp")
  }

  test("llmSectionOf: 从 nebflow.json 提取 llm 段（canonical，键序不敏感；无 llm 段 = None）") {
    val s1 = FrozenAutoWake.llmSectionOf("""{"llm":{"providers":{"a":1,"b":2}},"ui":{"dark":true}}""")
    val s2 = FrozenAutoWake.llmSectionOf("""{"ui":{"dark":true},"llm":{"providers":{"b":2,"a":1}}}""")
    assert(s1.isDefined)
    assertEquals(s1, s2, "llm section extraction must be key-order independent")
    assertEquals(FrozenAutoWake.llmSectionOf("""{"ui":{}}"""), None)
    assertEquals(FrozenAutoWake.llmSectionOf("not-json"), None)
  }

  // ── 2. 候选过滤（负控①：其它冻结原因不动）───────────────────────────────

  test("planEvent: 只计划 model-unavailable；其它原因一律不动（负控①）") {
    val cands = List(
      ("d-mu", "delegate-frozen:model-unavailable[trigger=failed-event; errorType=LlmFailed]", None),
      ("d-llm", "delegate-frozen:llm-failure", None),
      ("d-tool", "delegate-frozen:tool-failure", None),
      ("d-eng", "delegate-frozen:engine-fault[trigger=failed-event; errorType=Timeout]", None),
      ("d-quota", "delegate-frozen:cancelled-by-quota", None),
      ("d-sched", "schedule", None),
      ("d-loop", "loop", None),
      ("d-none", "", None)
    )
    // 全部预锚旧指纹 ⇒ 过滤语义成为唯一变量：model-unavailable 计划唤醒，其余绝不入列。
    val anchored = cands.map(c => c._1 -> "FP-A").toMap
    val (plans, updates) = FrozenAutoWake.planEvent(
      candidates = cands,
      recordedFp = anchored,
      currentFp = "FP-B",
      lastAttemptAtMs = Map.empty,
      now = 1_000_000L,
      sameSessionGapMs = 30_000L,
      maxPerEvent = 50
    )
    assertEquals(plans.map(_.sessionId).sorted, List("d-mu"), "only the model-unavailable frozen session may be woken")
    assertEquals(updates.keySet, Set("d-mu"), "no other freeze family may get its anchor flipped")
  }

  // ── 3. 同指纹只唤醒一次（负控②）＋ 防循环 ───────────────────────────────

  test("planEvent: 首次观测（无记录指纹）只记不唤醒（不追溯引爆存量）") {
    val (plans, updates) = FrozenAutoWake.planEvent(
      candidates = List(("d-mu", "delegate-frozen:model-unavailable", None)),
      recordedFp = Map.empty,
      currentFp = "FP-CURRENT",
      lastAttemptAtMs = Map.empty,
      now = 1_000_000L,
      sameSessionGapMs = 30_000L,
      maxPerEvent = 50
    )
    assertEquals(plans, Nil, "first observation must only record the fingerprint, never wake")
    assertEquals(updates.get("d-mu"), Some("FP-CURRENT"), "first observation must anchor the frozen-at fingerprint")
  }

  test("planEvent: 指纹未变（同指纹再冻结）⇒ 不唤醒（负控②，防循环）") {
    val (plans, _) = FrozenAutoWake.planEvent(
      candidates = List(("d-mu", "delegate-frozen:model-unavailable", Some("FP-A"))),
      recordedFp = Map("d-mu" -> "FP-A"),
      currentFp = "FP-A",
      lastAttemptAtMs = Map.empty,
      now = 1_000_000L,
      sameSessionGapMs = 30_000L,
      maxPerEvent = 50
    )
    assertEquals(plans, Nil, "the same fingerprint must never re-wake (anti-loop)")
  }

  test("planEvent: 指纹变化 ⇒ 唤醒一次且记录翻到新指纹；同指纹的下一次事件不再唤醒") {
    val (plans1, updates1) = FrozenAutoWake.planEvent(
      candidates = List(("d-mu", "delegate-frozen:model-unavailable", Some("FP-A"))),
      recordedFp = Map("d-mu" -> "FP-A"),
      currentFp = "FP-B",
      lastAttemptAtMs = Map("d-mu" -> 0L),
      now = 1_000_000L,
      sameSessionGapMs = 30_000L,
      maxPerEvent = 50
    )
    assertEquals(plans1.map(_.sessionId), List("d-mu"))
    assertEquals(updates1.get("d-mu"), Some("FP-B"), "the anchor must flip to the new fingerprint on wake")
    // 唤醒失败/再冻结发生在同一指纹下 ⇒ 不再唤醒
    val (plans2, _) = FrozenAutoWake.planEvent(
      candidates = List(("d-mu", "delegate-frozen:model-unavailable", Some("FP-B"))),
      recordedFp = updates1,
      currentFp = "FP-B",
      lastAttemptAtMs = Map("d-mu" -> 1_000_000L),
      now = 1_100_000L,
      sameSessionGapMs = 30_000L,
      maxPerEvent = 50
    )
    assertEquals(plans2, Nil, "re-freeze under the same fingerprint must not re-wake")
  }

  // ── 4. 同会话最短间隔 ───────────────────────────────────────────────────

  test("planEvent: 同会话最短间隔内跳过（错峰防抖动）") {
    val now = 1_000_000L
    val (plans, _) = FrozenAutoWake.planEvent(
      candidates = List(("d-mu", "delegate-frozen:model-unavailable", Some("FP-A"))),
      recordedFp = Map("d-mu" -> "FP-A"),
      currentFp = "FP-B",
      lastAttemptAtMs = Map("d-mu" -> (now - 5_000L)), // 5s ago < 30s gap
      now = now,
      sameSessionGapMs = 30_000L,
      maxPerEvent = 50
    )
    assertEquals(plans, Nil, "a wake within the same-session gap must be skipped")
  }

  // ── 5. 单事件上限 ───────────────────────────────────────────────────────

  test("planEvent: 单事件唤醒数上限截断（缺省语义：cap 生效、按序取前 N）") {
    val cands = (1 to 60).map(i => (s"d-$i", "delegate-frozen:model-unavailable", Some("FP-A"))).toList
    val recorded = cands.map(c => c._1 -> "FP-A").toMap
    val (plans, updates) = FrozenAutoWake.planEvent(
      candidates = cands,
      recordedFp = recorded,
      currentFp = "FP-B",
      lastAttemptAtMs = Map.empty,
      now = 1_000_000L,
      sameSessionGapMs = 30_000L,
      maxPerEvent = 50
    )
    assertEquals(plans.size, 50, "maxPerEvent must cap the wake batch")
    assertEquals(updates.size, 50, "only planned sessions flip their anchor")
  }

  // ── 6. 防抖（负控③）────────────────────────────────────────────────────

  test("debounceDue: 窗内不算事件、窗满才算（连续保存算一次）") {
    val firstChangeAt = 1_000_000L
    // 1s 后（< 2s debounce）⇒ 未到期
    assertEquals(FrozenAutoWake.debounceDue(firstChangeAt, now = firstChangeAt + 1_000L, debounceMs = 2_000L), false)
    // 2s 后（>= 2s debounce）⇒ 到期
    assertEquals(FrozenAutoWake.debounceDue(firstChangeAt, now = firstChangeAt + 2_000L, debounceMs = 2_000L), true)
    // 30s 拍场景：firstChangeAt 恰在本拍（差 0）⇒ 未到期
    assertEquals(FrozenAutoWake.debounceDue(firstChangeAt, now = firstChangeAt, debounceMs = 2_000L), false)
  }

  // ── 7. 唤醒指令面（与 DelegateWakeLeg 的契约对账）────────────────────────

  test("候选判据与 DelegateFreeze.parse 单源：model-unavailable 线值（带诊断后缀）可识别") {
    val wire = DelegateFreeze.wireValue(DelegateFreeze.Reason.ModelUnavailable)
    assertEquals(FrozenAutoWake.isWakeCandidate(wire), true)
    assertEquals(FrozenAutoWake.isWakeCandidate(wire + "[trigger=failed-event; errorType=LlmFailed]"), true)
    assertEquals(FrozenAutoWake.isWakeCandidate("delegate-frozen:llm-failure"), false)
    assertEquals(FrozenAutoWake.isWakeCandidate(""), false)
    assertEquals(FrozenAutoWake.isWakeCandidate(null), false)
  }

end FrozenAutoWakeSpec
