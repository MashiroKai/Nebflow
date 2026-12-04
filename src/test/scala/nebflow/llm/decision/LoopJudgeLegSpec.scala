package nebflow.llm.decision

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import munit.FunSuite
import nebflow.llm.kernel.LlmKernel

import scala.collection.concurrent.TrieMap

/**
 * LoopJudgeLeg 判读（loop-guard v2 二期，作者裁定 ①②③）：
 *
 *  - 回文解析：pass / rewind_and_inject / escalate_human 三态 + 坏形 → Unavailable；
 *  - 回滚安全栏：跨 turn 起点、超 20 条、越历史末端、跨不可逆副作用全部拒绝；
 *  - fail-open：超时 / 链耗尽 / 桩异常 ⇒ Unavailable（挂载点放行，不冻结）；
 *  - 负控：桩钉「恒循环（rewind）」与「恒放行（pass）」——两者判词必然相反，
 *    对应的挂载点用例（LoopGuardWiringSpec 冻结抑制面）翻红可断言。
 */
class LoopJudgeLegSpec extends FunSuite:

  private val evidence = LoopJudgeLeg.Evidence(
    sessionId = "s1",
    depth = 0,
    taskSummary = "fix the build",
    trace = List(
      LoopJudgeLeg.RoundTrace(0, "User", "fix the build", false, 0L),
      LoopJudgeLeg.RoundTrace(1, "Assistant", "tool Read(/x)", false, 0L),
      LoopJudgeLeg.RoundTrace(2, "User", "result (error): not found", false, 0L)
    ),
    focusFp = "abc123",
    focusTool = "Read",
    focusError = "File does not exist: /x",
    messageCount = 3,
    turnStartMessageIdx = 0,
    irreversibleSideEffectsInFocus = Nil
  )

  private def leg(reply: Option[String]): LoopJudgeLeg =
    new LoopJudgeLeg(_ => IO.pure(reply.map(r => LlmKernel.KernelReply(r, None, "p", "m"))), timeoutMs = 5000)

  private def leg(reply: String): LoopJudgeLeg = leg(Some(reply))

  private def legFailing: LoopJudgeLeg =
    new LoopJudgeLeg(_ => IO.raiseError(new java.util.concurrent.TimeoutException("judge timed out")), timeoutMs = 100)

  private def legNever: LoopJudgeLeg =
    new LoopJudgeLeg(_ => IO.never, timeoutMs = 150)

  // ── 回文解析 ──────────────────────────────────────────────────

  test("pass verdict parses (bare JSON)") {
    val l = leg("""{"decision":"pass","reason":"waiting on an offline device"}""")
    assertEquals(l.judge(evidence).unsafeRunSync(), LoopJudgeLeg.PassVerdict)
  }

  test("pass verdict parses (fenced JSON)") {
    val l = leg("```json\n{\"decision\": \"pass\", \"reason\": \"legit wait\"}\n```")
    assertEquals(l.judge(evidence).unsafeRunSync(), LoopJudgeLeg.PassVerdict)
  }

  test("rewind_and_inject parses to the boundary + continue message") {
    val l = leg(
      """{"decision":"rewind_and_inject","reason":"true loop","rewindToMessageIdx":1,"injectMessage":"change strategy"}"""
    )
    l.judge(evidence).unsafeRunSync() match
      case LoopJudgeLeg.RewindInjectVerdict(idx, msg) =>
        assertEquals(idx, 1)
        // 注入面是**确定性前缀**（判官自拟的 injectMessage 不可信——防注入纪律），
        // 模型给的 injectMessage 被刻意丢弃
        assertEquals(msg, LoopJudgeLeg.InjectPrefix)
        assert(msg.contains("Change strategy"), s"continue message must redirect the model: $msg")
      case other => fail(s"expected RewindInject, got $other")
  }

  test("escalate_human parses with the reason") {
    val l = leg("""{"decision":"escalate_human","reason":"irreversible risk"}""")
    l.judge(evidence).unsafeRunSync() match
      case LoopJudgeLeg.EscalateVerdict(r) => assert(r.contains("irreversible"))
      case other => fail(s"expected Escalate, got $other")
  }

  test("malformed / unknown verdicts fold to Unavailable (fail-open)") {
    val cases = List(
      """{"decision":"something_else"}""",
      """not json at all""",
      """{"decision":"rewind_and_inject","reason":"no idx"}""",
      ""
    )
    cases.foreach { raw =>
      assertEquals(
        leg(raw).judge(evidence).unsafeRunSync(),
        LoopJudgeLeg.Unavailable,
        s"raw=$raw must fold to Unavailable"
      )
    }
  }

  // ── 回滚安全栏（验收 4 / LGV-SCN-020/021）──────────────────────

  test("rewind across the turn-start boundary is refused (falls back to pass)") {
    val strict = evidence.copy(turnStartMessageIdx = 2)
    val l = leg("""{"decision":"rewind_and_inject","reason":"x","rewindToMessageIdx":0,"injectMessage":"m"}""")
    // 越界判词被拒 ⇒ 裁决腿降级为 PassVerdict（放行，绝不误删历史）
    assertEquals(l.judge(strict).unsafeRunSync(), LoopJudgeLeg.PassVerdict)
  }

  test("rewind beyond the 20-message budget is refused") {
    val long = evidence.copy(messageCount = 40, turnStartMessageIdx = 0)
    val l = leg("""{"decision":"rewind_and_inject","reason":"x","rewindToMessageIdx":5,"injectMessage":"m"}""")
    assertEquals(l.judge(long).unsafeRunSync(), LoopJudgeLeg.PassVerdict)
  }

  test("rewind within budget and inside the turn is accepted") {
    val ok = evidence.copy(messageCount = 10, turnStartMessageIdx = 2)
    val l = leg("""{"decision":"rewind_and_inject","reason":"x","rewindToMessageIdx":5,"injectMessage":"m"}""")
    l.judge(ok).unsafeRunSync() match
      case LoopJudgeLeg.RewindInjectVerdict(idx, _) => assertEquals(idx, 5)
      case other => fail(s"expected RewindInject, got $other")
  }

  test("rewind across a succeeded irreversible side effect is refused (LGV-SCN-021)") {
    val dirty = evidence.copy(
      messageCount = 10,
      turnStartMessageIdx = 0,
      irreversibleSideEffectsInFocus = List("SendMessage")
    )
    val l = leg("""{"decision":"rewind_and_inject","reason":"x","rewindToMessageIdx":3,"injectMessage":"m"}""")
    assertEquals(
      l.judge(dirty).unsafeRunSync(),
      LoopJudgeLeg.PassVerdict,
      "side-effect-crossing rewind must degrade to pass"
    )
  }

  test("rewind boundary beyond the transcript end is refused") {
    val l = leg("""{"decision":"rewind_and_inject","reason":"x","rewindToMessageIdx":99,"injectMessage":"m"}""")
    assertEquals(l.judge(evidence).unsafeRunSync(), LoopJudgeLeg.PassVerdict)
  }

  // ── fail-open：超时 / 挂死 / 链耗尽 ───────────────────────────

  test("timeout releases (Unavailable), never freezes (fail-open, author ruling ②)") {
    assertEquals(legFailing.judge(evidence).unsafeRunSync(), LoopJudgeLeg.Unavailable)
    assertEquals(legNever.judge(evidence).unsafeRunSync(), LoopJudgeLeg.Unavailable)
  }

  test("chain exhaustion (None from the call seam) folds to Unavailable") {
    val l = new LoopJudgeLeg(_ => IO.pure(None), timeoutMs = 100)
    assertEquals(l.judge(evidence).unsafeRunSync(), LoopJudgeLeg.Unavailable)
  }

  // ── 负控：桩钉两态必然相反（LGV-SCN-019） ─────────────────────

  test("negative control: always-loop vs always-pass stubs produce opposite verdicts") {
    val alwaysLoop =
      leg("""{"decision":"rewind_and_inject","reason":"stub","rewindToMessageIdx":1,"injectMessage":"redo"}""")
    val alwaysPass = leg("""{"decision":"pass","reason":"stub"}""")
    val loopV = alwaysLoop.judge(evidence).unsafeRunSync()
    val passV = alwaysPass.judge(evidence).unsafeRunSync()
    assert(loopV.isInstanceOf[LoopJudgeLeg.RewindInjectVerdict], s"stub pinned to loop must rewind, got $loopV")
    assertEquals(passV, LoopJudgeLeg.PassVerdict)
    assert(loopV != passV, "the two pins must be observably opposite")
  }

  // ── 证据包正文（reasoning 面） ────────────────────────────────

  test("evidence body carries the task, trace indexes, focus error and side-effect flags") {
    val l = leg(None)
    val body = l.evidenceBody(evidence.copy(irreversibleSideEffectsInFocus = List("Mail")))
    assert(body.contains("fix the build"))
    assert(body.contains("abc123"))
    assert(body.contains("File does not exist: /x"))
    assert(body.contains("Mail"), "side-effect markers must be visible to the judge")
    assert(body.contains("rewindToMessageIdx"), "the answer contract must be in the prompt")
  }

  test("production assembly refuses a null registry (test fixtures stay legless)") {
    assertEquals(LoopJudgeLeg.fromRegistry(null, 15000), None)
  }
