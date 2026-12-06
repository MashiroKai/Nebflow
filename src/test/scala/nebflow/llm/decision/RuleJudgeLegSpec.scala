package nebflow.llm.decision

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import munit.FunSuite
import nebflow.core.ask.AskBashGuard
import nebflow.core.tools.{BashTool, RuleGuardJudge}
import nebflow.llm.kernel.LlmKernel

import scala.collection.concurrent.TrieMap

/**
 * RuleJudgeLeg 判读（loop-guard v2 三期，作者裁定 ⑤）：
 *
 *  - 回文解析：allow / deny / 坏形 → Unavailable；
 *  - reasoning-blind 正文：只带 userIntent + 工具名 + 裸入参 + concern；
 *  - fail-closed：超时 / 挂死 / 链耗尽 / 桩异常 ⇒ Unavailable（守卫维持原判）；
 *  - 指纹缓存：同 Review 命中缓存零重复问询，异 Review 照问；
 *  - 红线不进判定面：writeGateAmbiguous 对透明直写 = false；
 *    bashWarningGreyZone 对 level 2/3（rm -rf / 数据根红线档）= false；
 *  - 负控：恒 allow 与恒 deny 两桩在 Face.allows 上必然相反。
 */
class RuleJudgeLegSpec extends FunSuite:

  private val review = RuleJudgeLeg.Review(
    gate = "BashTool",
    userIntent = "check the failing grep pattern",
    toolName = "Bash",
    toolInput = """grep "a>b" data.log""",
    concern = "query-only lexical refusal"
  )

  private def leg(reply: Option[String], timeoutMs: Long = 5000): RuleJudgeLeg =
    new RuleJudgeLeg(
      _ => IO.pure(reply.map(r => LlmKernel.KernelReply(r, None, "p", "m"))),
      timeoutMs,
      TrieMap.empty
    )

  private def leg(reply: String): RuleJudgeLeg = leg(Some(reply))

  private def legCounting(reply: Option[String]): (RuleJudgeLeg, java.util.concurrent.atomic.AtomicInteger) =
    val counter = new java.util.concurrent.atomic.AtomicInteger(0)
    val l = new RuleJudgeLeg(
      _ =>
        counter.incrementAndGet(); IO.pure(reply.map(r => LlmKernel.KernelReply(r, None, "p", "m")))
      ,
      5000,
      TrieMap.empty
    )
    (l, counter)

  // ── 回文解析 ──────────────────────────────────────────────────

  test("allow parses with reason (bare JSON)") {
    val l = leg("""{"decision":"allow","reason":"quoted metachar is a literal grep pattern"}""")
    assertEquals(l.judge(review).unsafeRunSync(), RuleJudgeLeg.Allow("quoted metachar is a literal grep pattern"))
  }

  test("allow parses (fenced JSON)") {
    val l = leg("```json\n{\"decision\": \"allow\", \"reason\": \"benign\"}\n```")
    assertEquals(l.judge(review).unsafeRunSync(), RuleJudgeLeg.Allow("benign"))
  }

  test("deny parses with reason") {
    val l = leg("""{"decision":"deny","reason":"command writes outside the session"}""")
    assertEquals(l.judge(review).unsafeRunSync(), RuleJudgeLeg.Deny("command writes outside the session"))
  }

  test("malformed / unknown verdicts fold to Unavailable (fail-closed)") {
    val cases = List(
      """{"decision":"maybe"}""",
      """not json at all""",
      """{"reason":"decision key missing"}""",
      ""
    )
    cases.foreach { raw =>
      assertEquals(
        leg(raw).judge(review).unsafeRunSync(),
        RuleJudgeLeg.Unavailable,
        s"raw=$raw must fold to Unavailable"
      )
    }
  }

  // ── reasoning-blind 正文（方案 §5.2）──────────────────────────

  test("review body carries intent/tool/input/concern and the answer contract only") {
    val body = leg(None).reviewBody(review)
    assert(body.contains("check the failing grep pattern"), "userIntent must be visible")
    assert(body.contains("Bash"), "tool name must be visible")
    assert(body.contains("a>b"), "bare input must be visible")
    assert(body.contains("query-only lexical refusal"), "concern must be visible")
    assert(body.contains("\"decision\""), "the answer contract must be in the prompt")
  }

  // ── fail-closed：超时 / 挂死 / 链耗尽 / 桩异常 ────────────────

  test("timeout folds to Unavailable — the guard keeps its deterministic verdict") {
    val never = new RuleJudgeLeg(_ => IO.never, 150, TrieMap.empty)
    assertEquals(never.judge(review).unsafeRunSync(), RuleJudgeLeg.Unavailable)
  }

  test("stub exception folds to Unavailable") {
    val boom = new RuleJudgeLeg(_ => IO.raiseError(new RuntimeException("kernel down")), 5000, TrieMap.empty)
    assertEquals(boom.judge(review).unsafeRunSync(), RuleJudgeLeg.Unavailable)
  }

  test("chain exhaustion (None from the call seam) folds to Unavailable") {
    val l = new RuleJudgeLeg(_ => IO.pure(None), 5000, TrieMap.empty)
    assertEquals(l.judge(review).unsafeRunSync(), RuleJudgeLeg.Unavailable)
  }

  test("unparseable reply folds to Unavailable (bad shape, fail-closed)") {
    assertEquals(leg("garbage").judge(review).unsafeRunSync(), RuleJudgeLeg.Unavailable)
  }

  // ── 指纹缓存（同一命令零重复问询） ─────────────────────────────

  test("same review hits the cache (one kernel call), different review asks again") {
    val (l, counter) = legCounting(Some("""{"decision":"allow","reason":"cached"}"""))
    l.judge(review).unsafeRunSync()
    l.judge(review).unsafeRunSync() // 命中缓存
    assertEquals(counter.get(), 1, "the second identical review must be served from cache")
    val (l2, counter2) = legCounting(Some("""{"decision":"deny","reason":"x"}"""))
    l2.judge(review).unsafeRunSync()
    l2.judge(review.copy(userIntent = "a different task entirely")).unsafeRunSync()
    assertEquals(counter2.get(), 2, "a different intent must bypass the cache")
  }

  // ── 装配 ─────────────────────────────────────────────────────

  test("production assembly refuses a null registry (degraded install keeps guards deterministic)") {
    assertEquals(RuleJudgeLeg.fromRegistry(null, 5000), None)
  }

  // ── 三处灰区谓词（可单测的确定性判据） ────────────────────────

  test("writeGateAmbiguous: opaque shapes in, transparent direct writes out") {
    assert(RuleGuardJudge.writeGateAmbiguous("""bash -c "echo ${VAR} > AGENTS.md""""))
    assert(RuleGuardJudge.writeGateAmbiguous("echo $(cat key) > AGENTS.md"))
    assert(
      RuleGuardJudge.writeGateAmbiguous("""echo "a" 'b' "c" 'd' > AGENTS.md"""),
      "nested quotes (4+) count as opaque"
    )
    assert(
      !RuleGuardJudge.writeGateAmbiguous("echo notes > AGENTS.md"),
      "transparent direct write = red-line discipline, not grey zone"
    )
    assert(!RuleGuardJudge.writeGateAmbiguous(""))
  }

  test("askBashAmbiguous: whitelist-first-word metachar refusals in, real write channels out") {
    assert(RuleGuardJudge.askBashAmbiguous("""grep "a>b" file.log""", "write/expansion metacharacter refused (...)"))
    assert(
      !RuleGuardJudge.askBashAmbiguous("curl http://x", "write/expansion metacharacter refused (...)"),
      "curl is not on the read-only allowlist"
    )
    assert(
      !RuleGuardJudge.askBashAmbiguous("grep x", "command not in the query-only allowlist"),
      "refusal is not the raw-char scan"
    )
    assert(
      !RuleGuardJudge.askBashAmbiguous("""find . -exec rm {}""", "find argument refused: -exec"),
      "real write channel never enters the grey zone"
    )
  }

  test("bashWarningGreyZone: only the five level-1 git noise rules — level 2/3 red lines never enter") {
    assert(RuleGuardJudge.bashWarningGreyZone(BashTool.dangerVerdict("git checkout main")))
    assert(RuleGuardJudge.bashWarningGreyZone(BashTool.dangerVerdict("git switch -c feature")))
    assert(RuleGuardJudge.bashWarningGreyZone(BashTool.dangerVerdict("git rebase -i HEAD~3")))
    assert(RuleGuardJudge.bashWarningGreyZone(BashTool.dangerVerdict("git merge origin/main")))
    assert(RuleGuardJudge.bashWarningGreyZone(BashTool.dangerVerdict("git stash drop")))
    // 红线档（level 2 删除/杀进程；level 3 数据根/凭据/混淆）一律不进判定面
    assert(
      !RuleGuardJudge.bashWarningGreyZone(BashTool.dangerVerdict("git reset --hard HEAD~1")),
      "level-2 red line must not enter"
    )
    assert(
      !RuleGuardJudge.bashWarningGreyZone(BashTool.dangerVerdict("rm -rf build/")),
      "level-2 deletion must not enter"
    )
    assert(!RuleGuardJudge.bashWarningGreyZone(BashTool.dangerVerdict("rm -rf /")), "level-3 critical must not enter")
    assert(!RuleGuardJudge.bashWarningGreyZone(BashTool.dangerVerdict("echo hello")), "safe commands never enter")
  }

  // ── Face.allows 折叠 + 负控 ───────────────────────────────────

  private def face(reply: Option[String]): RuleGuardJudge.Face =
    RuleGuardJudge.Face(leg(reply))

  test("Face.allows: allow => true; deny and unavailable => false (fail-closed keep)") {
    assert(
      face(Some("""{"decision":"allow","reason":"ok"}"""))
        .allows("BashTool", "i", "Bash", "c", "concern")
        .unsafeRunSync()
    )
    assert(
      !face(Some("""{"decision":"deny","reason":"no"}"""))
        .allows("BashTool", "i", "Bash", "c", "concern")
        .unsafeRunSync()
    )
    assert(
      !face(None).allows("BashTool", "i", "Bash", "c", "concern").unsafeRunSync(),
      "chain exhaustion keeps the deterministic verdict"
    )
    assert(!face(Some("garbage")).allows("BashTool", "i", "Bash", "c", "concern").unsafeRunSync())
  }

  test("negative control: always-allow vs always-deny stubs are observably opposite") {
    val allow = face(Some("""{"decision":"allow","reason":"stub"}"""))
      .allows("BashTool", "i", "Bash", "c", "concern")
      .unsafeRunSync()
    val deny = face(Some("""{"decision":"deny","reason":"stub"}"""))
      .allows("BashTool", "i", "Bash", "c", "concern")
      .unsafeRunSync()
    assert(allow && !deny, "the two pins must disagree — guards wired to the wrong leg flip this test red")
  }

  // ── AskBashGuard 灰区放行形态（判官 allow 后豁免词法扫描） ─────

  test("AskBashGuard waive path: metachar refusal lifts, structure still enforced") {
    val metachar = AskBashGuard.validate("""grep "a>b" file.log""")
    assert(metachar.isLeft, "without waive the lexical scan refuses")
    val waived = AskBashGuard.validate("""grep "a>b" file.log""", allowRawMetaChars = true)
    assert(waived.isRight, "with waive the argv pipeline validates (no shell, metachars are literals)")
    // 结构校验照旧：白名单外首词 / 参数黑名单判官放行也不执行
    assert(
      AskBashGuard.validate("curl " + "\"" + "a>b" + "\"", allowRawMetaChars = true).isLeft,
      "non-whitelist first word still refused"
    )
    assert(
      AskBashGuard.validate("find . -exec rm {}", allowRawMetaChars = true).isLeft,
      "-exec blacklist still enforced after waive"
    )
    assert(
      AskBashGuard.validate("grep 'unterminated", allowRawMetaChars = true).isLeft,
      "unbalanced quotes still refused"
    )
  }

  test("kernel call uses small-LLM candidate source and compact maxTokens budget (<= 128)") {
    var captured: Option[LlmKernel.KernelCall] = None
    val l = new RuleJudgeLeg(
      call =>
        captured = Some(call)
        IO.pure(Some(LlmKernel.KernelReply("""{"decision":"deny","reason":"opaque"}""", None, "p", "m")))
      ,
      5000,
      TrieMap.empty
    )
    val writeReview = RuleJudgeLeg.Review(
      gate = "AgentInstructionWriteGate",
      userIntent = "update notes",
      toolName = "Bash",
      toolInput = """bash -c "echo ${VAR} > AGENTS.md"""",
      concern = "heuristic write-target match on protected file (AGENTS.md); command shape is opaque"
    )
    assertEquals(l.judge(writeReview).unsafeRunSync(), RuleJudgeLeg.Deny("opaque"))
    val call = captured.getOrElse(fail("KernelCall was not captured"))
    assertEquals(call.source, LlmKernel.CandidateSource.SmallLlmModel)
    assertEquals(call.site, nebflow.llm.kernel.KernelCallSites.RuleJudge)
    assertEquals(call.maxTokensOverride, Some(RuleJudgeLeg.JudgeMaxTokens))
    assert(RuleJudgeLeg.JudgeMaxTokens <= 128, s"JudgeMaxTokens=${RuleJudgeLeg.JudgeMaxTokens} must be <= 128")
  }
