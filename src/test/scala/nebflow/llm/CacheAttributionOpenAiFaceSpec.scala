package nebflow.llm

import io.circe.Json
import io.circe.JsonObject
import io.circe.syntax.*
import munit.FunSuite
import nebflow.shared.*

/**
 * OpenAI 兼容面归因契约（cache-attribution 修复批，2026-11-28，作者派发令）。
 *
 * 事故面（只读审查 `D:/stand-tmp/audit-cache-hit-rate/progress.md` §3/§4）：
 * 同一模型其余 15 个 delegate 命中 81–96%，`delegate-nebflow-db3baa78` 只有 7.8%；
 * 日志里 469 条归因中 402 条 `unknown`、30 条 `persistent-breakpoint-missing`
 * **全部**落在 `d7c3cb54` 的 OpenAI 兼容腿上。两条都会骗人：前者把「历史真变了」
 * 说成「客户端没变化」，后者把 Anthropic 的显式断点判据套到隐式缓存面上。
 *
 * 契约（本 spec 逐条机械钉）：
 *   C-OBS-7  字符串 content / `tool_calls` / `tool` role 与 `tool_call_id` 配对标识 /
 *            role 身份，任何一项变化都必须被指纹看见（归为 history-changed，位次 =
 *            首个差异消息位）；**负控**：未变化与纯追加必须仍为 unknown（不许为了
 *            「看得见」把无变化误报成历史变更）。
 *   C-OBS-8  隐式缓存面（openai）非空持久历史无 `cache_control` **不是**缺陷；
 *            **负控**：同一形态换到 anthropic 面必须照旧报 persistent-breakpoint-missing
 *            （判据被限定到适用面，不是被删掉）。
 *   C-OBS-9  `StablePrefix` / `None_` 腿本就不钉尾断点，缺 marker 不许报缺。
 *   C-OBS-10 稳定序列化：同一逻辑内容的不同 JSON 键序不得伪造 history-changed；
 *            **负控**：同长度真实内容变化必须仍报 history-changed。
 *   C-OBS-11 缺报（无 usage）/ 未上报（无缓存读数字段）/ 真零命中三分，日志行机械可分；
 *            日志与快照不含消息正文与密钥。
 *
 * 运行入口：`sbt "Test/testOnly nebflow.llm.CacheAttributionOpenAiFaceSpec"`
 * 归属 CI：既有 `sbt test` 家族。纯内存、零生产请求（只喂 wire Json）。
 */
class CacheAttributionOpenAiFaceSpec extends FunSuite:

  override def beforeEach(context: BeforeEach): Unit =
    CacheAttribution.resetForTest()
    CacheAttribution.attributionLogSink = _ => ()

  // ── fixtures：与 OpenAiAdapter.toOpenAiMessages 的 wire 形状逐字一致 ──────

  private def userText(t: String): Json = Json.obj("role" -> "user".asJson, "content" -> t.asJson)

  private def assistantText(t: String): Json = Json.obj("role" -> "assistant".asJson, "content" -> t.asJson)

  private def assistantCalls(id: String, name: String, args: String): Json =
    Json.obj(
      "role" -> "assistant".asJson,
      "content" -> Json.Null,
      "tool_calls" -> Json.arr(
        Json.obj(
          "id" -> id.asJson,
          "type" -> "function".asJson,
          "function" -> Json.obj("name" -> name.asJson, "arguments" -> args.asJson)
        )
      )
    )

  private def toolResult(id: String, content: String): Json =
    Json.obj("role" -> "tool".asJson, "content" -> content.asJson, "tool_call_id" -> id.asJson)

  private def clockMsg(epoch: Long): Json = userText(s"clock $epoch")

  /** 块数组形态的 content（OpenAiAdapter 对 `Right(blocks)` 就发这个形状）。 */
  private def blockText(role: String, t: String): Json =
    Json.obj("role" -> role.asJson, "content" -> Json.arr(Json.obj("type" -> "text".asJson, "text" -> t.asJson)))

  /**
   * 隐式缓存面的典型持久历史：字符串 content + 一次工具调用与它的配对结果 +
   * **一条块数组消息**。最后那条是故意留的：修复前的指纹只拍平数组块，块数决定
   * 「缺 marker」假报是否触发（审查 §3 的 30 条就是这么来的），因此夹具必须同时
   * 覆盖两种 content 形态，C-OBS-8 才真的在测判据适用面。
   */
  private def openAiHistory: List[Json] = List(
    userText("inspect file"),
    assistantCalls("call_1", "Read", """{"path":"a.txt"}"""),
    toolResult("call_1", "file contents"),
    blockText("assistant", "summary of the file")
  )

  private def paramsOf(
    sid: String,
    breakpoints: CacheBreakpoints = CacheBreakpoints.Conversation
  ): SendMessageParams =
    SendMessageParams(
      messages = Nil,
      model = "gemini-4-hydrogen",
      tools = Some(List(ToolDefinition("Read", "read file", JsonObject.empty))),
      systemStable = Some("STABLE"),
      sessionId = Some(sid),
      agentId = Some("test"),
      cacheBreakpoints = breakpoints
    )

  private val hit = TokenUsage(1000, 10, Some(900))
  private val zeroHit = TokenUsage(1200, 10, Some(0))
  private var seq = 0

  /** 首发送走正常命中带（不留归因），随后喂变更历史并造真零命中——返回归因类别名。 */
  private def classifyMutation(face: String, baseline: List[Json], mutated: List[Json]): Option[String] =
    seq += 1
    val sid = s"mut-$face-$seq"
    CacheAttribution.observeWire(face, paramsOf(sid), "IricalGemini", baseline, List(clockMsg(1)))
    assertEquals(CacheAttribution.observeUsage(sid, "IricalGemini", "gemini-4-hydrogen", Some(hit)), None)
    CacheAttribution.observeWire(face, paramsOf(sid), "IricalGemini", mutated, List(clockMsg(2)))
    CacheAttribution
      .observeUsage(sid, "IricalGemini", "gemini-4-hydrogen", Some(zeroHit))
      .map(_.category.name)

  // ── C-OBS-7：指纹覆盖四条内容面 ──────────────────────────────────────

  test("C-OBS-7 openai face: string content change is observed at the changed message index"):
    val baseline = openAiHistory
    val mutated = baseline.updated(0, userText("inspect file!")) // 字符串 content 变化
    CacheAttribution.observeWire("openai", paramsOf("s-str"), "IricalGemini", baseline, List(clockMsg(1)))
    assertEquals(CacheAttribution.observeUsage("s-str", "IricalGemini", "gemini-4-hydrogen", Some(hit)), None)
    CacheAttribution.observeWire("openai", paramsOf("s-str"), "IricalGemini", mutated, List(clockMsg(2)))
    val rec = CacheAttribution.observeUsage("s-str", "IricalGemini", "gemini-4-hydrogen", Some(zeroHit))
    assertEquals(rec.map(_.category.name), Some("history-changed"))
    assertEquals(rec.flatMap(_.firstDiffIdx), Some(0))

  test("C-OBS-7 openai face: tool_calls arguments change is observed at the call's message index"):
    val baseline = openAiHistory
    val rewritten = baseline.updated(1, assistantCalls("call_1", "Read", """{"path":"b.txt"}""")) // 等长改写
    CacheAttribution.observeWire("openai", paramsOf("s-args"), "IricalGemini", baseline, List(clockMsg(1)))
    assertEquals(CacheAttribution.observeUsage("s-args", "IricalGemini", "gemini-4-hydrogen", Some(hit)), None)
    CacheAttribution.observeWire("openai", paramsOf("s-args"), "IricalGemini", rewritten, List(clockMsg(2)))
    val rec = CacheAttribution.observeUsage("s-args", "IricalGemini", "gemini-4-hydrogen", Some(zeroHit))
    assertEquals(rec.map(_.category.name), Some("history-changed"))
    assertEquals(rec.flatMap(_.firstDiffIdx), Some(1))

  test("C-OBS-7 openai face: tool-role pairing identity change is observed"):
    val baseline = openAiHistory
    val repointed = baseline.updated(2, toolResult("call_9", "file contents")) // 等长配对 id 变化
    assertEquals(classifyMutation("openai", baseline, repointed), Some("history-changed"))

  test("C-OBS-7 openai face: role identity is observed even when the texts are identical"):
    val baseline = List(userText("same"), assistantText("same"))
    val swapped = List(assistantText("same"), userText("same"))
    assertEquals(classifyMutation("openai", baseline, swapped), Some("history-changed"))

  test("C-OBS-7 NEGATIVE CONTROL: an unchanged openai history stays unknown (not history-changed)"):
    assertEquals(classifyMutation("openai", openAiHistory, openAiHistory), Some("unknown"))

  test("C-OBS-7 NEGATIVE CONTROL: pure append with an identical prefix stays unknown"):
    val appended = openAiHistory :+ userText("next question")
    assertEquals(classifyMutation("openai", openAiHistory, appended), Some("unknown"))

  // ── C-OBS-8/9：显式断点判据的适用面 ──────────────────────────────────

  test("C-OBS-8 openai face: non-empty history without cache_control is never a marker defect"):
    val names = {
      CacheAttribution.observeWire("openai", paramsOf("s-implicit"), "IricalGemini", openAiHistory, List(clockMsg(1)))
      CacheAttribution.observeUsage("s-implicit", "IricalGemini", "gemini-4-hydrogen", Some(hit))
      CacheAttribution.observeWire("openai", paramsOf("s-implicit"), "IricalGemini", openAiHistory, List(clockMsg(2)))
      CacheAttribution.observeUsage("s-implicit", "IricalGemini", "gemini-4-hydrogen", Some(zeroHit))
      CacheAttribution.snapshot.recentMisses.map(_.category.name)
    }
    assert(
      !names.contains("persistent-breakpoint-missing"),
      s"implicit cache face must not claim a missing marker: $names"
    )
    assert(
      !names.contains("persistent-breakpoint-misplaced"),
      s"implicit cache face must not claim a misplaced marker: $names"
    )
    assertEquals(names, List("unknown"))

  test("C-OBS-8 NEGATIVE CONTROL: the same shape on the anthropic face still reports the missing marker"):
    // 同一批消息（无 cache_control）换到 anthropic 面：判据必须照旧生效。
    CacheAttribution.observeWire("anthropic", paramsOf("s-explicit"), "Zai", openAiHistory, List(clockMsg(1)))
    assertEquals(CacheAttribution.observeUsage("s-explicit", "Zai", "gemini-4-hydrogen", Some(hit)), None)
    CacheAttribution.observeWire("anthropic", paramsOf("s-explicit"), "Zai", openAiHistory, List(clockMsg(2)))
    val rec = CacheAttribution.observeUsage("s-explicit", "Zai", "gemini-4-hydrogen", Some(zeroHit))
    assertEquals(rec.map(_.category.name), Some("persistent-breakpoint-missing"))

  test("C-OBS-9 StablePrefix / None_ legs never report a missing tail marker"):
    for bp <- List(CacheBreakpoints.StablePrefix, CacheBreakpoints.None_) do
      val names = {
        val sid = s"s-nomarker-$bp"
        CacheAttribution.observeWire("anthropic", paramsOf(sid, bp), "Zai", openAiHistory, List(clockMsg(1)))
        CacheAttribution.observeUsage(sid, "Zai", "gemini-4-hydrogen", Some(hit))
        CacheAttribution.observeWire("anthropic", paramsOf(sid, bp), "Zai", openAiHistory, List(clockMsg(2)))
        CacheAttribution.observeUsage(sid, "Zai", "gemini-4-hydrogen", Some(zeroHit))
        CacheAttribution.snapshot.recentMisses.map(_.category.name)
      }
      assert(!names.contains("persistent-breakpoint-missing"), s"$bp leg pins no tail marker by design, got: $names")

  // ── C-OBS-10：稳定序列化 ─────────────────────────────────────────────

  test("C-OBS-10 JSON key order inside tool arguments does not fabricate a history change"):
    val a = openAiHistory.updated(1, assistantCalls("call_1", "Read", """{"path":"a.txt","flag":true}"""))
    val b = openAiHistory.updated(1, assistantCalls("call_1", "Read", """{"flag":true,"path":"a.txt"}"""))
    assertEquals(
      classifyMutation("openai", a, b),
      Some("unknown"),
      "logically identical arguments in a different key order must not be claimed as a history change"
    )

  test("C-OBS-10 NEGATIVE CONTROL: a real value change in the same argument shape is still visible"):
    val a = openAiHistory.updated(1, assistantCalls("call_1", "Read", """{"path":"a.txt","flag":true}"""))
    val b = openAiHistory.updated(1, assistantCalls("call_1", "Read", """{"path":"a.txt","flag":false}"""))
    assertEquals(classifyMutation("openai", a, b), Some("history-changed"))

  // ── C-OBS-11：缺报 / 未上报 / 真零命中三分 ───────────────────────────

  test("C-OBS-11 missing usage is labelled missing and never counted as a zero hit"):
    var emitted = List.empty[String]
    CacheAttribution.attributionLogSink = line => emitted = emitted :+ line
    val rec = CacheAttribution.observeUsage("s-missing", "IricalGemini", "gemini-4-hydrogen", None)
    val snap = CacheAttribution.snapshot
    assertEquals(rec.map(_.category.name), Some("usage-missing"))
    assertEquals(rec.map(_.usage), Some(CacheAttribution.UsagePresence.Missing))
    assertEquals(snap.usageMissing, 1L)
    assertEquals(snap.cacheReadUnreported, 0L)
    assertEquals(snap.business.requests, 0L, "缺报不进分母")
    assert(emitted.head.contains("usage=missing"), emitted.head)
    assert(!emitted.head.contains("usage=observed"), emitted.head)

  test("C-OBS-11 an unreported cache-read reading is not a zero hit"):
    var emitted = List.empty[String]
    CacheAttribution.attributionLogSink = line => emitted = emitted :+ line
    val rec = CacheAttribution.observeUsage("s-unrep", "IricalGemini", "gemini-4-hydrogen", Some(TokenUsage(1000, 10)))
    val snap = CacheAttribution.snapshot
    assertEquals(rec.map(_.category.name), Some("cache-read-unreported"))
    assertEquals(rec.map(_.usage), Some(CacheAttribution.UsagePresence.Unreported))
    assertEquals(snap.cacheReadUnreported, 1L)
    assertEquals(snap.usageMissing, 0L)
    assertEquals(snap.business.requests, 1L, "有 usage 的请求仍进账目")
    assertEquals(snap.business.cacheRead, 0L)
    assert(emitted.head.contains("usage=cache-read-unreported"), emitted.head)
    assert(!emitted.head.contains("usage=observed"), emitted.head)

  test("C-OBS-11 NEGATIVE CONTROL: an observed zero hit is a real miss, not a missing report"):
    CacheAttribution.observeWire("openai", paramsOf("s-zero"), "IricalGemini", openAiHistory, List(clockMsg(1)))
    CacheAttribution.observeUsage("s-zero", "IricalGemini", "gemini-4-hydrogen", Some(hit))
    CacheAttribution.observeWire("openai", paramsOf("s-zero"), "IricalGemini", openAiHistory, List(clockMsg(2)))
    val rec = CacheAttribution.observeUsage("s-zero", "IricalGemini", "gemini-4-hydrogen", Some(zeroHit))
    val snap = CacheAttribution.snapshot
    assertEquals(rec.map(_.usage), Some(CacheAttribution.UsagePresence.Observed))
    assertEquals(rec.map(_.cacheReadTokens), Some(0L))
    assertEquals(snap.usageMissing, 0L)
    assertEquals(snap.cacheReadUnreported, 0L)
    assert(!snap.missCounts.contains("usage-missing"))
    assert(!snap.missCounts.contains("cache-read-unreported"))

  test("C-OBS-11 attribution logs carry no message body and no key material"):
    var emitted = List.empty[String]
    CacheAttribution.attributionLogSink = line => emitted = emitted :+ line
    val secret = "PROMPT-BODY-secret-0xC0FFEE"
    val history = List(userText(secret), assistantCalls("call_1", "Read", s"""{"path":"$secret"}"""))
    CacheAttribution.observeWire("openai", paramsOf("s-log"), "IricalGemini", history, List(clockMsg(1)))
    CacheAttribution.observeUsage("s-log", "IricalGemini", "gemini-4-hydrogen", Some(zeroHit))
    assertEquals(emitted.length, 1, s"expected one attribution line, got: $emitted")
    assert(!emitted.head.contains(secret), emitted.head)
    assert(!emitted.head.contains("sk-"), emitted.head) // 行内无密钥形态
    assert(!CacheAttribution.snapshot.toString.contains(secret))

end CacheAttributionOpenAiFaceSpec
