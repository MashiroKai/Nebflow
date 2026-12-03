package nebflow.llm.providers

import io.circe.{Json, JsonObject}
import munit.FunSuite
import nebflow.actor.AgentDef
import nebflow.core.DynamicToolLoadConfig
import nebflow.llm.{DynamicToolLoad, SendMessageParams, ToolLoadMode}
import nebflow.shared.*

/**
 * browser-tools-wire-grant 批（2026-12-02）判据闸——修「ExecutionGate 档把 9 件
 * browser_* 刻意不上 wire、通告通道在发不出未声明工具名的腿上必然塌缩成占位循环」
 * 的断点（2026-12-01 诊断报告 §5 最小修法的配置化）。
 *
 * 判据（与诊断报告 §5.4 测试计划对应）：
 *   WG1 定档：静态授予开关感知的三参 forModel/forLeg——非白名单腿 wireGrant=true ⇒
 *       StaticWire；=false ⇒ ExecutionGate（旧行为）；claude-5 白名单腿恒 Deferred。
 *   WG2 StaticWire plan：动态工具以**普通形态**（非 deferred）并入 wire，通告恒空，
 *       事件如实记 before/after 与装载后指纹。
 *   WG3 会话内前缀稳定：同输入连续两次 plan ⇒ wire 逐字节相等 ⇒ 两面可缓存前缀
 *       指纹相等（静态授予「前缀从头稳定」的本旨）。
 *   WG4 两面核（anthropic/openai）：静态授予后请求 tools 数组**真的**含 browser_*，
 *       普通形态 ⇒ 进 anthropic 可缓存前缀（一次性成本，会话内恒定）。
 *   WG5 负控：静态授予的 wire 指纹必 ≠ 旧行为 wire 指纹（工具真进数组才算修）；
 *       旧行为（Legacy）装载前后前缀指纹逐字节相等（dynload 批旧不变量不回归）。
 *   WG6 通告护栏：guard=true 含「只许调用已声明工具/禁占位等注入/如实报告」护栏
 *       要素；guard=false 与旧通告逐字节相同（回退面）；两文本互斥（负控）。
 *   WG7 腿能力闸：ExecutionGate + 抑制 ⇒ 通告面关（Nil）、wire 不变；缺省不抑制
 *       （旧行为逐字）。
 *   WG8 装配面接线：真实九动词（ToolRegistry/BrowserVerbNames）经 buildToolPlan——
 *       DefaultOn ⇒ 九动词全上 wire、无通告；LegacyOff ⇒ 不上 wire、通告在（旧闸）；
 *       claude-5 腿 ⇒ Deferred 档不受开关影响。
 *   WG9 代价素材：九动词真实 wire JSON 字符数（token 估算输入，报告引用）。
 *
 * 运行入口：`sbt "Test/testOnly nebflow.llm.providers.DynamicToolLoadWireGrantSpec"`。
 */
class DynamicToolLoadWireGrantSpec extends FunSuite:

  private def anthropic: AnthropicAdapter = new AnthropicAdapter("http://localhost:0", "k", null)
  private def openai: OpenAiAdapter = new OpenAiAdapter("http://localhost:0", "k", null)

  private def td(name: String, deferred: Boolean = false): ToolDefinition =
    ToolDefinition(name, s"description of $name", JsonObject.empty, deferLoading = deferred)

  private val baseTools = List(td("Read"), td("Bash"))
  private val newTool = td("browser_open")

  /** 真实十六动词 ToolDefinition（ToolRegistry 注册面，与线上一致）。 */
  private def browserDefs: List[ToolDefinition] =
    val names = nebflow.core.tools.BrowserVerbNames.All.toSet
    val defs = nebflow.core.tools.ToolRegistry.ALL_TOOLS.filter(t => names.contains(t.name))
    // static-layers-fix 批 2026-12-02 断言同步：动词面九→十一（bu-p1-login-rules
    // 4650a7f8e 加 browser_login、browser_download_batch；声明处 BrowserVerbNames.All）。
    // 895b51697（bu-p2 页签池）再加 tabsList/tabsOpen/tabsClose：十一→十四。
    // cu-stage2 P2（2026-12-02）桌面录制两动词再扩：十四→十六（browser_record_start/
    // browser_record_stop，声明处 BrowserVerbNames.All 单点同步）。
    assertEquals(defs.size, 16, "十六动词必须在 ToolRegistry 注册面齐全")
    defs

  private def params(tools: List[ToolDefinition], model: String): SendMessageParams =
    SendMessageParams(
      messages = List(Message(MessageRole.User, Left("hello"))),
      model = model,
      tools = Some(tools),
      systemStable = Some("STABLE-SYSTEM-PROMPT")
    )

  private def anthropicBody(tools: List[ToolDefinition]): Json =
    anthropic.bodyOf(params(tools, "claude-sonnet-5-5"), streaming = false)

  private def openaiBody(tools: List[ToolDefinition]): Json =
    val msgs = openai.requestMessages(params(tools, "deepseek/deepseek-v4-flash"), passback = false)
    openai.bodyWithSearchTools(
      Json.obj("model" -> Json.fromString("deepseek/deepseek-v4-flash"), "messages" -> Json.fromValues(msgs)),
      Some(tools),
      None
    )

  private def fp(body: Json): String = DynamicToolLoad.cacheablePrefixFingerprint(body)

  private def wireNames(tools: List[ToolDefinition]): List[String] = tools.map(_.name)

  /** 两面通用取工具名：anthropic 平铺 `name` / openai 嵌套 `function.name`。 */
  private def bodyToolNames(body: Json): Vector[String] =
    body.hcursor
      .downField("tools")
      .focus
      .flatMap(_.asArray)
      .getOrElse(Vector.empty)
      .flatMap(t =>
        t.hcursor
          .downField("name")
          .as[String]
          .toOption
          .orElse(t.hcursor.downField("function").downField("name").as[String].toOption)
      )

  // ── WG1 定档 ─────────────────────────────────────────────────────

  test("WG1 定档: wireGrant=true ⇒ 非白名单腿 StaticWire；false ⇒ ExecutionGate；白名单腿恒 Deferred"):
    assertEquals(ToolLoadMode.forModel(Some("zhipu/glm-5.3-flash"), staticWireGrant = true), ToolLoadMode.StaticWire)
    assertEquals(
      ToolLoadMode.forModel(Some("zhipu/glm-5.3-flash"), staticWireGrant = false),
      ToolLoadMode.ExecutionGate,
      "开关关 = 旧行为逐字（回退面）"
    )
    assertEquals(
      ToolLoadMode.forModel(Some("claude-sonnet-5-5"), staticWireGrant = true),
      ToolLoadMode.Deferred,
      "白名单腿不受开关影响（deferred 通道本来就可用）"
    )
    assertEquals(ToolLoadMode.forLeg("openai", Some("deepseek/deepseek-v4-flash"), true), ToolLoadMode.StaticWire)
    assertEquals(ToolLoadMode.forLeg("anthropic", Some("claude-opus-5-5"), true), ToolLoadMode.Deferred)
    assertEquals(ToolLoadMode.forLeg("anthropic", Some("zhipu/glm-5.3-flash"), true), ToolLoadMode.StaticWire)
    // 单参版语义逐字不变（既有闸基线）
    assertEquals(ToolLoadMode.forModel(Some("zhipu/glm-5.3-flash")), ToolLoadMode.ExecutionGate)
    assertEquals(ToolLoadMode.forModel(Some("claude-haiku-5-5")), ToolLoadMode.Deferred)

  // ── WG2 StaticWire plan ──────────────────────────────────────────

  test("WG2 StaticWire plan: 普通形态进 wire、通告恒空、事件如实记 before/after"):
    val plan = DynamicToolLoad.plan("s-sw", ToolLoadMode.StaticWire, baseTools, List(newTool))
    assertEquals(wireNames(plan.wireTools), List("Read", "Bash", "browser_open"))
    assert(!plan.wireTools.last.deferLoading, "静态授予是普通形态，不得带 deferred 标记")
    assertEquals(plan.advertisedTools, Nil, "静态授予后通告通道关闭（工具已在 tools 数组声明）")
    assertEquals(plan.event.mode, ToolLoadMode.StaticWire)
    assertEquals(plan.event.addedTools, List("browser_open"))
    assertEquals(plan.event.wireToolsBefore, 2)
    assertEquals(plan.event.wireToolsAfter, 3)
    assertEquals(plan.event.wireToolsFingerprintAfter, DynamicToolLoad.fingerprint(plan.wireTools))

  // ── WG3 会话内前缀稳定 ───────────────────────────────────────────

  test("WG3 会话内稳定: 同输入连续两次 plan ⇒ wire 逐字节相等 ⇒ 两面可缓存前缀指纹相等"):
    val grants = browserDefs
    val p1 = DynamicToolLoad.plan("s-stable", ToolLoadMode.StaticWire, baseTools, grants)
    val p2 = DynamicToolLoad.plan("s-stable", ToolLoadMode.StaticWire, baseTools, grants)
    assertEquals(p1.wireTools, p2.wireTools, "会话内每请求 wire 工具集必须恒同（前缀从头稳定）")
    assertEquals(
      fp(openaiBody(p1.wireTools)),
      fp(openaiBody(p2.wireTools)),
      "openai 面可缓存前缀跨请求恒同"
    )
    assertEquals(
      fp(anthropicBody(p1.wireTools)),
      fp(anthropicBody(p2.wireTools)),
      "anthropic 面可缓存前缀跨请求恒同"
    )
    assertEquals(p1.event.wireToolsFingerprintAfter, p2.event.wireToolsFingerprintAfter)

  // ── WG4 两面核（anthropic / openai）──────────────────────────────

  test("WG4 两面核: 静态授予后 anthropic/openai 请求 tools 数组真含十六动词（普通形态）"):
    val plan = DynamicToolLoad.plan("s-wire", ToolLoadMode.StaticWire, baseTools, browserDefs)
    for face <- List("anthropic" -> anthropicBody(plan.wireTools), "openai" -> openaiBody(plan.wireTools)) do
      val names = bodyToolNames(face._2)
      for v <- nebflow.core.tools.BrowserVerbNames.All do
        assert(names.contains(v), s"$face 面请求 tools 数组必须真实声明 $v（断点修复的本体）")
    // 普通形态 ⇒ 进 anthropic 可缓存前缀（一次性成本，会话内恒定——诚实核算）
    val names = anthropicBody(plan.wireTools).hcursor.downField("tools").focus.get.asArray.get
    val open = names.find(_.hcursor.get[String]("name").toOption.contains("browser_open")).get
    assert(open.hcursor.downField("defer_loading").focus.isEmpty, "静态授予工具不得带 deferred 标记")
    assertNotEquals(
      fp(anthropicBody(plan.wireTools)),
      fp(anthropicBody(baseTools)),
      "静态授予编辑了一次前缀（一次性成本）——判据只要求会话内恒定（WG3），不要求与旧前缀相等"
    )

  // ── WG5 负控 ─────────────────────────────────────────────────────

  test("WG5 负控: 静态授予 wire 指纹 ≠ 旧行为 wire 指纹；旧行为装载前后前缀逐字节相等"):
    val staticWire = DynamicToolLoad.plan("s-n", ToolLoadMode.StaticWire, baseTools, List(newTool))
    val legacy = DynamicToolLoad.plan("s-n", ToolLoadMode.ExecutionGate, baseTools, List(newTool))
    assertNotEquals(
      DynamicToolLoad.fingerprint(staticWire.wireTools),
      DynamicToolLoad.fingerprint(legacy.wireTools),
      "静态授予必须真的把工具放进 tools 数组（否则没修任何东西）"
    )
    assertEquals(legacy.wireTools, baseTools, "旧行为回退面：不上 wire")
    assertEquals(fp(openaiBody(legacy.wireTools)), fp(openaiBody(baseTools)), "旧行为装载前后前缀不变（旧不变量）")

  // ── WG6 通告护栏 ─────────────────────────────────────────────────

  test("WG6 通告护栏: guard=true 含护栏要素；guard=false 与旧通告逐字节相同；互斥"):
    val text = DynamicToolLoad.advertisementText(List(newTool), guard = true)
    assert(text.contains("NOT declared in this request's tools array"), "必须明示不在 tools 数组")
    assert(text.contains("Only call tools that ARE declared in the tools array"), "只许调用已声明工具")
    assert(text.contains("Do NOT emit placeholder calls"), "禁占位等注入")
    assert(text.contains("unavailable on this leg"), "如实报告不可用")
    assert(text.contains("browser_open") && text.contains("description of browser_open"), "工具清单仍在")
    // 回退面：guard=false 与旧文本逐字节相同（对照 = 旧实现字符串）
    val legacyText = DynamicToolLoad.advertisementText(List(newTool), guard = false)
    val legacyReference =
      "<system-reminder>\nDynamically loaded tools for this session (not declared in the request's tools array). " +
        "Call them directly by name; authorization is checked when the call executes.\n" +
        "- browser_open: description of browser_open\n" +
        "  parameters: {}\n</system-reminder>"
    assertEquals(legacyText, legacyReference, "guard=false 必须与旧通告逐字节相同（回退开关的判据）")
    assert(!legacyText.contains("Do NOT emit placeholder"), "负控：旧文本不得混入护栏句")

  // ── WG7 腿能力闸 ─────────────────────────────────────────────────

  test("WG7 腿能力闸: ExecutionGate + 抑制 ⇒ 通告面关；缺省不抑制（旧行为逐字）"):
    val suppressed = DynamicToolLoad.plan(
      "s-gate",
      ToolLoadMode.ExecutionGate,
      baseTools,
      List(newTool),
      legGateSuppressAdvert = true
    )
    assertEquals(suppressed.wireTools, baseTools, "抑制只关通告面，wire 语义不变")
    assertEquals(suppressed.advertisedTools, Nil, "该腿发不出未声明名 ⇒ 不产通告（装载不可用，如实日志）")
    val unsuppressed =
      DynamicToolLoad.plan("s-gate", ToolLoadMode.ExecutionGate, baseTools, List(newTool))
    assertEquals(unsuppressed.advertisedTools.map(_.name), List("browser_open"), "缺省 = 旧行为（照产通告）")

  // ── WG8（装配面接线）移至 nebflow.agent.DynamicToolLoadWiringSpec——
  //    AgentCore 为 private[agent]，装配面判据必须在同包测试里验证。
  //    本文件只锁机制层（plan / advertisementText / forModel / forLeg 纯函数）。

  // ── WG9 代价素材（报告引用）──────────────────────────────────────

  test("WG9 代价素材: 十六动词 wire JSON 字符数（anthropic 全量 / openai 实发两口径）"):
    val plan = DynamicToolLoad.plan("s-cost", ToolLoadMode.StaticWire, baseTools, browserDefs)
    val verbs = nebflow.core.tools.BrowserVerbNames.All.toSet
    val aTools = anthropicBody(plan.wireTools).hcursor
      .downField("tools")
      .focus
      .get
      .asArray
      .get
      .filter(t => verbs.contains(t.hcursor.get[String]("name").getOrElse("")))
    assertEquals(aTools.size, 16)
    val aChars = aTools.map(t => t.noSpaces.length).sum
    val oTools = openaiBody(plan.wireTools).hcursor
      .downField("tools")
      .focus
      .get
      .asArray
      .get
      .filter(t => verbs.contains(t.hcursor.downField("function").downField("name").as[String].getOrElse("")))
    assertEquals(oTools.size, 16)
    val oChars = oTools.map(t => t.noSpaces.length).sum
    println(s"[WG9] browser verbs wire chars: anthropic(full)=$aChars openai(sent)=$oChars avg=${oChars / 16}")
    assert(aChars > 0 && oChars > 0)

end DynamicToolLoadWireGrantSpec
