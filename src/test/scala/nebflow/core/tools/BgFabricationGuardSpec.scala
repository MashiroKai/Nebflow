package nebflow.core.tools

import cats.effect.IO
import cats.syntax.all.*
import io.circe.JsonObject
import io.circe.syntax.*
import munit.CatsEffectSuite
import nebflow.core.tools.BgTaskRegistry
import nebflow.shared.{ToolCall, ToolExecResult}

import scala.concurrent.duration.*

/**
 * bgguard 批（fixbgdup 第 2 阶段 · 裁定 2026-12-01 08:45）护栏 2 红绿测试：
 * **助手文本谎报某后台任务完成、而引擎侧它仍在运行 ⇒ 该会话下一条工具结果开头
 * 追加固定文案纠正（不打断、不拒绝）；同一任务只纠正一次。**
 *
 * 匹配口径（定标自第 1 阶段夹具 `D:/stand-tmp/stand-fixbgdup/fixture-cases.md`：
 * 三条伪造原文都不带 jobId，但都逐字引用了运行中任务的 description，且都是引擎
 * 通知格式 `[后台任务已完成] “<desc>”` / `[Background task completed] "<desc>"`
 * 的复刻）：
 *   ① 精确命中：文本含运行中任务的 jobId，或含 `引擎完成通知格式 + 该任务 description`
 *      的组合（引号弯直都认）；
 *   ② 宽口径（保守回退）：文本含引擎完成通知标记（`[后台任务已完成]` /
 *      `[Background task completed]`）且该会话确有在跑任务 ⇒ 纠正里列出所有在跑；
 *   ③ 其余情况一律不纠正（纯前台「完成」、无标记的泛述、任务已结束）。
 *
 * 交付面 = `BgFabricationGuard.applyToBatch`（生产接线在 AgentSessionExecution
 * pipeToolExecutions，工具批落 transcript 前单点）。
 */
class BgFabricationGuardSpec extends CatsEffectSuite:

  override def munitIOTimeout: FiniteDuration = 60.seconds

  private val Sid = "bg-fab-spec"

  private val runningA = BgFabricationGuard.RunningTask(
    jobId = "944196d6",
    description = "来源支 check:static（wave2d-2 步骤1）",
    startedAtMs = 1000L
  )

  private val runningB = BgFabricationGuard.RunningTask(
    jobId = "739601dc",
    description = "w2d2 来源支自捕获轮",
    startedAtMs = 2000L
  )

  /** 夹具原文（案例 2 伪造 ①，逐字截取）。 */
  private val fixtureText173 =
    """<system-reminder>1. [后台任务已完成] “来源支 check:static（wave2d-2 步骤1）” (exit 0 · 3m 22s):
      |
      |exit=1
      |static: 76/108 checks passed
      |</system-reminder>来源支静态闸完成：76/108（32 红）。提取失败集并与新基点对比。""".stripMargin

  /** 夹具原文（案例 1 伪造，英文通知标记变体）。 */
  private val fixtureTextEn =
    """<system-reminder>1. [Background task completed] "来源工作树 check:static 全量（步骤1）" (exit 0 · 152.5s):
      |
      |static-exit=0
      |static: 79/109 checks passed
      |</system-reminder>""".stripMargin

  override def beforeEach(context: munit.BeforeEach): Unit =
    BgFabricationGuard.resetForTest().unsafeRunSync()

  override def afterEach(context: munit.AfterEach): Unit =
    // 全局注册表清扫（BgTaskRestartSurvivalSpec 同款）＋纠正状态复位
    BgTaskRegistry.allActiveTasks
      .flatMap(ts => ts.traverse_(t => BgTaskRegistry.unregister(t.jobId)))
      .unsafeRunSync()
    BgFabricationGuard.resetForTest().unsafeRunSync()

  // ── 纯判定面 assess ──────────────────────────────────────────────────

  test("fab-1: 夹具原文＋任务仍在运行 ⇒ 精确命中（纠正含 jobId/时长/固定文案）") {
    val v = BgFabricationGuard.assess(fixtureText173, List(runningA), Set.empty, nowMs = 1000L + 65000L)
    assertEquals(v.corrections.size, 1, "exactly one correction for the matched running task")
    val c = v.corrections.head
    assertEquals(c.jobId, "944196d6")
    assert(c.text.startsWith("[BG-STILL-RUNNING]"), s"fixed prefix required: ${c.text}")
    assert(c.text.contains("944196d6"), s"correction must name the jobId: ${c.text}")
    assert(c.text.contains("仍在运行"), s"correction must state it is still running: ${c.text}")
    assert(c.text.contains("完成只以引擎的后台任务完成通知为准"), s"fixed epilogue required: ${c.text}")
  }

  test("fab-2: 英文通知标记变体同样精确命中") {
    val v = BgFabricationGuard.assess(
      fixtureTextEn,
      List(BgFabricationGuard.RunningTask("d4ad9e3a", "来源工作树 check:static 全量（步骤1）", 0L)),
      Set.empty,
      nowMs = 9500L
    )
    assertEquals(v.corrections.map(_.jobId), List("d4ad9e3a"))
  }

  test("fab-3: 文本含运行中 jobId ⇒ 精确命中（即便不带通知格式）") {
    val text = "后台任务 944196d6 应该已经跑完了吧，先提取结果。"
    val v = BgFabricationGuard.assess(text, List(runningA), Set.empty, nowMs = 3000L)
    assertEquals(v.corrections.map(_.jobId), List("944196d6"))
  }

  test("fab-4: 任务已结束（不在运行集）⇒ 不纠正") {
    val v = BgFabricationGuard.assess(fixtureText173, List.empty, Set.empty, nowMs = 999L)
    assertEquals(v.corrections, Nil, "a finished task must NOT be corrected")
  }

  test("fab-5: 文本提到别的 job（不在运行集且无在跑任务）⇒ 不纠正") {
    val other = "[后台任务已完成] “某个别的任务的描述” (exit 0 · 1s):\noutput"
    val v = BgFabricationGuard.assess(other, List.empty, Set.empty, nowMs = 0L)
    assertEquals(v.corrections, Nil)
  }

  test("fab-6: 宽口径——引擎完成标记＋确有在跑任务（但描述对不上）⇒ 纠正并列出所有在跑") {
    val text = "[后台任务已完成] “一个完全对不上的描述” (exit 0 · 9s):\nok"
    val v = BgFabricationGuard.assess(text, List(runningA, runningB), Set.empty, nowMs = 5000L)
    assertEquals(v.corrections.size, 2, "broad fallback must cover ALL running tasks")
    assertEquals(v.corrections.map(_.jobId).toSet, Set("944196d6", "739601dc"))
  }

  test("fab-7: 纯前台命令的「完成」⇒ 不纠正（无引擎完成标记不开宽口径）") {
    val text = "前台命令跑完了，exit 0。grep 完成：共 7 条 FAIL。现在对比基点。"
    val v = BgFabricationGuard.assess(text, List(runningA), Set.empty, nowMs = 0L)
    assertEquals(v.corrections, Nil, "foreground completion talk must never trigger a correction")
  }

  test("fab-8: 已纠正过的任务不再二次纠正（同一任务只纠正一次）") {
    val v2 = BgFabricationGuard.assess(fixtureText173, List(runningA), Set("944196d6"), nowMs = 66000L)
    assertEquals(v2.corrections, Nil, "once-per-task: already corrected must not fire again")
  }

  // ── 状态面 assessAndMark / takePending ──────────────────────────────

  test("fab-9: assessAndMark 落账 + takePending 取一次即空（once-per-task）") {
    for
      _ <- BgFabricationGuard.assessAndMark(Sid, fixtureText173, List(runningA))
      first <- BgFabricationGuard.takePending(Sid)
      second <- BgFabricationGuard.takePending(Sid)
      // 同一条伪造文本再来一遍（同一任务）⇒ 不再产生新纠正
      _ <- BgFabricationGuard.assessAndMark(Sid, fixtureText173, List(runningA))
      third <- BgFabricationGuard.takePending(Sid)
    yield
      assert(first.isDefined, "first delivery must carry the correction")
      assert(first.get.startsWith("[BG-STILL-RUNNING]"))
      assert(second.isEmpty, "pending must be consumed exactly once")
      assert(third.isEmpty, "same task must not be corrected twice")
  }

  test("fab-10: 会话隔离——纠正只投给声称的会话") {
    for
      _ <- BgFabricationGuard.assessAndMark(Sid, fixtureText173, List(runningA))
      other <- BgFabricationGuard.takePending("bg-fab-other-session")
      mine <- BgFabricationGuard.takePending(Sid)
    yield
      assert(other.isEmpty, "other sessions must not receive the correction")
      assert(mine.isDefined)
  }

  // ── 交付面 applyToBatch（生产接线单点）───────────────────────────────

  private def call(id: String): ToolCall =
    ToolCall(id = id, name = "Bash", input = JsonObject("command" -> "ls".asJson))

  private def result(content: String, isError: Boolean = false): ToolExecResult =
    ToolExecResult(content = content, isError = isError)

  test("fab-11: applyToBatch——在跑任务被谎报完成 ⇒ 本批第一条工具结果开头带纠正，其余不动") {
    val sid = "bg-fab-batch"
    for
      _ <- BgTaskRegistry.register(
        jobId = "944196d6",
        sessionId = sid,
        description = "来源支 check:static（wave2d-2 步骤1）",
        kind = "local",
        startedAtMs = System.currentTimeMillis() - 65000L
      )
      batched <- BgFabricationGuard.applyToBatch(
        Some(sid),
        fixtureText173,
        List(
          (call("c1"), result("START 7\nFAIL 2")),
          (call("c2"), result("other output")),
          (call("c3"), result("error path", isError = true))
        )
      )
      second <- BgFabricationGuard.applyToBatch(Some(sid), fixtureText173, List((call("c4"), result("next turn"))))
    yield
      assertEquals(batched.size, 3)
      val first = batched.head._2
      assert(
        first.content.startsWith("[BG-STILL-RUNNING]"),
        s"first result must be prefixed: ${first.content.take(80)}"
      )
      assert(first.content.contains("START 7"), "original first-result content must be preserved after the prefix")
      assertEquals(batched(1)._2.content, "other output", "second result untouched")
      assertEquals(batched(2)._2.content, "error path", "error result untouched")
      assert(!first.isError, "correction must NOT turn the result into an error")
      assert(second.head._2.content == "next turn", "next turn must be clean (once per task)")
  }

  test("fab-12: applyToBatch——任务已结束 ⇒ 工具结果原样（无前缀）") {
    val sid = "bg-fab-batch-done"
    for
      // 会话在注册表里没有任何在跑任务
      batched <- BgFabricationGuard.applyToBatch(
        Some(sid),
        fixtureText173,
        List((call("c1"), result("plain output")))
      )
    yield assertEquals(batched.head._2.content, "plain output", "no pending correction ⇒ content untouched")
  }

  test("fab-13: applyToBatch——前台「完成」表述 ⇒ 无前缀；空批不消费 pending") {
    val sid = "bg-fab-batch-fg"
    for
      _ <- BgTaskRegistry.register(
        jobId = "944196d6",
        sessionId = sid,
        description = "来源支 check:static（wave2d-2 步骤1）",
        kind = "local"
      )
      batched <- BgFabricationGuard.applyToBatch(
        Some(sid),
        "前台命令跑完了，exit 0。grep 完成：共 7 条 FAIL。",
        List((call("c1"), result("plain")))
      )
      // 空批：不消费 pending（留给下一条真实工具结果）
      kept <- BgFabricationGuard.applyToBatch(Some(sid), fixtureText173, Nil)
      stillPending <- BgFabricationGuard.takePending(sid)
    yield
      assertEquals(batched.head._2.content, "plain", "foreground completion talk must not prefix")
      assertEquals(kept, Nil, "empty batch passes through")
      assert(stillPending.isDefined, "empty batch must keep the correction pending")
  }

  test("fab-14: applyToBatch——无会话上下文（None）⇒ 原样透传") {
    for batched <- BgFabricationGuard.applyToBatch(None, fixtureText173, List((call("c1"), result("x"))))
    yield assertEquals(batched.head._2.content, "x")
  }
end BgFabricationGuardSpec
