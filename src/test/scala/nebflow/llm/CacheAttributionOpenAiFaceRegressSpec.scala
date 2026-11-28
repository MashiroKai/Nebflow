package nebflow.llm

import io.circe.Json
import io.circe.JsonObject
import io.circe.syntax.*
import munit.FunSuite
import nebflow.shared.*

/**
 * 负控（cache-attribution 修复批，2026-11-28）：同一批判据写成**只能用修复前 API
 * 编译**的形式，用来证明这些断言不是事后描红：
 *   · 在修复前的底座（`feat/base` @ 673765950）上运行本文件必须 **失败**——缺陷
 *     当时真的存在；
 *   · 在修复分支上运行必须全绿——缺陷真的没了。
 *
 * 只使用修复前就存在的表面（`observeWire` / `observeUsage` / `snapshot.missCounts` /
 * `snapshot.recentMisses`），因此**不需要**新增 API 就能在旧底座上编译。
 *
 * 运行入口：`sbt "Test/testOnly nebflow.llm.CacheAttributionOpenAiFaceRegressSpec"`
 */
class CacheAttributionOpenAiFaceRegressSpec extends FunSuite:

  override def beforeEach(context: BeforeEach): Unit =
    CacheAttribution.resetForTest()
    CacheAttribution.attributionLogSink = _ => ()

  private def userText(t: String): Json = Json.obj("role" -> "user".asJson, "content" -> t.asJson)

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

  /** 块数组形态的 content（OpenAiAdapter 对 Right(blocks) 就发这个形状）。 */
  private def blockText(role: String, t: String): Json =
    Json.obj("role" -> role.asJson, "content" -> Json.arr(Json.obj("type" -> "text".asJson, "text" -> t.asJson)))

  /**
   * 隐式缓存面的典型持久历史：纯文本 + 工具调用配对 + **一条块数组消息**。
   * 块数组那条是必需的：base 的指纹只拍平数组块，没有它 `historyBlocks == 0`，
   * 假报分支（缺 marker）根本不会触发——负控就测不到缺陷本身。
   */
  private def openAiHistory: List[Json] = List(
    userText("inspect file"),
    assistantCalls("call_1", "Read", """{"path":"a.txt"}"""),
    toolResult("call_1", "file contents"),
    blockText("assistant", "summary of the file")
  )

  private def paramsOf(sid: String): SendMessageParams =
    SendMessageParams(
      messages = Nil,
      model = "gemini-4-hydrogen",
      tools = Some(List(ToolDefinition("Read", "read file", JsonObject.empty))),
      systemStable = Some("STABLE"),
      sessionId = Some(sid),
      agentId = Some("test")
    )

  private val hit = TokenUsage(1000, 10, Some(900))
  private val zeroHit = TokenUsage(1200, 10, Some(0))

  private def secondSendNames(sid: String, baseline: List[Json], mutated: List[Json]): List[String] =
    CacheAttribution.observeWire("openai", paramsOf(sid), "IricalGemini", baseline, List(userText("clock 1")))
    CacheAttribution.observeUsage(sid, "IricalGemini", "gemini-4-hydrogen", Some(hit))
    CacheAttribution.observeWire("openai", paramsOf(sid), "IricalGemini", mutated, List(userText("clock 2")))
    CacheAttribution.observeUsage(sid, "IricalGemini", "gemini-4-hydrogen", Some(zeroHit))
    CacheAttribution.snapshot.recentMisses.map(_.category.name)

  // 缺陷①：隐式缓存面被套用显式断点判据（审查 §3：30 条假报）。
  test("REGRESS openai face: a marker-less history reports no breakpoint defect"):
    val names = secondSendNames("rg-implicit", openAiHistory, openAiHistory)
    assert(!names.contains("persistent-breakpoint-missing"), s"false marker defect on the implicit face: $names")

  // 缺陷②：字符串 content 不进指纹 ⇒ 真实变化被写成「客户端没观测到变化」。
  test("REGRESS openai face: a string-content rewrite is attributed as a history change"):
    val mutated = openAiHistory.updated(0, userText("inspect file!"))
    val names = secondSendNames("rg-string", openAiHistory, mutated)
    assertEquals(names, List("history-changed"), s"string content must be visible to the fingerprint: $names")

  // 缺陷②（配对标识面）：tool_call_id 变了但块数组没变。
  test("REGRESS openai face: a tool_call_id rewrite is attributed as a history change"):
    val mutated = openAiHistory.updated(2, toolResult("call_9", "file contents"))
    val names = secondSendNames("rg-pair", openAiHistory, mutated)
    assertEquals(names, List("history-changed"), s"tool pairing identity must be visible: $names")

  // 缺陷③：无缓存读数被当成零命中。
  test("REGRESS an unreported cache-read reading is its own category, not a zero hit"):
    val rec = CacheAttribution.observeUsage("rg-unrep", "IricalGemini", "gemini-4-hydrogen", Some(TokenUsage(1000, 10)))
    assertEquals(rec.map(_.category.name), Some("cache-read-unreported"))
    assertEquals(CacheAttribution.snapshot.missCounts.get("cache-read-unreported"), Some(1))

end CacheAttributionOpenAiFaceRegressSpec
