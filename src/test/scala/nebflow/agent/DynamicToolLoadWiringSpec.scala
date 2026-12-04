package nebflow.agent

import munit.FunSuite
import nebflow.actor.AgentDef
import nebflow.core.tools.{ExternalToolConfig, ScriptTool, ToolRegistry}
import nebflow.llm.ToolLoadMode
import nebflow.shared.AgentModelConfig

/**
 * 动态工具装载的**装配面**验证（dynload 批 2026-11-19）：证明 `buildToolPlan`
 * （= `buildToolList` 的唯一实现）真的把插件授予的工具按腿档分流——不是只有模块
 * 单测，而是装配面接线也成立：
 *
 *   · ExecutionGate 腿（活跃腿 deepseek）：plugin 工具**不上 wire**，但**仍在授权集**
 *     （执行门）且**产尾部通告**；
 *   · Deferred 腿（claude tool-search 模型）：plugin 工具带上 `defer_loading` 进入 wire，
 *     不产通告；
 *   · 无插件授予：零变化。
 */
object PluginExecutionGateProbe extends AgentCore:
  def allowed(defn: AgentDef): Set[String] = buildAllowedToolSet(defn, isFlowNode = true)

class DynamicToolLoadWiringSpec extends FunSuite:

  private object CoreProbe extends AgentCore:

    /**
     * browser-tools-wire-grant 批（2026-12-02）：dynload 开关快照显式参。既有闸
     * 默认钉在 [[nebflow.core.DynamicToolLoadConfig.LegacyOff]]（= 改动前的线上
     * ExecutionGate 形态，判据逐字保留）；新行为判据显式传 `DefaultOn`。
     */
    def planFor(
      defn: AgentDef,
      isFlowNode: Boolean = false,
      dynCfg: nebflow.core.DynamicToolLoadConfig.Snapshot = nebflow.core.DynamicToolLoadConfig.LegacyOff
    ): nebflow.llm.DynamicToolLoad.Plan =
      buildToolPlan(defn, isFlowNode = isFlowNode, dynCfg = dynCfg)

    def allowed(defn: AgentDef, isFlowNode: Boolean = false): Set[String] =
      buildAllowedToolSet(defn, isFlowNode = isFlowNode)

    def roleAllowed(defn: AgentDef, role: String): Set[String] =
      buildAllowedToolSet(
        defn,
        isFlowNode = role == "flow",
        isDispatcher = role == "dispatcher",
        delegateSession = role == "delegate",
        askSession = role == "ask",
        askGitViz = role == "ask-gitviz"
      )

  private val probe = "mcp__plugin_dynload_probe__probe_tool"

  private def register(): Unit =
    ToolRegistry.registerTool(
      new ScriptTool(
        ExternalToolConfig(
          name = probe,
          description = "dynload wiring probe",
          command = "true",
          inputSchema = io.circe.JsonObject.empty
        ),
        os.pwd
      )
    )

  private def pluginDef(model: Option[String]): AgentDef =
    AgentDef(name = "general", description = "", tools = Nil, category = "standalone")
      .copy(
        pluginMcpServers = List("plugin_dynload_probe"),
        model = model.map(m => AgentModelConfig(preferred = Some(m)))
      )

  test("wiring: ExecutionGate 腿 plugin 工具不上 wire（仍在授权集+通告）；Deferred 腿带 defer 上 wire"):
    register()
    try
      // ── ExecutionGate（活跃腿模型）──────────────────────────────────
      val execPlan = CoreProbe.planFor(pluginDef(Some("deepseek/deepseek-v4-flash")))
      assertEquals(execPlan.event.mode, ToolLoadMode.ExecutionGate)
      assert(
        CoreProbe.allowed(pluginDef(Some("deepseek/deepseek-v4-flash"))).contains(probe),
        "执行门必须仍授权该工具（授权判在执行门）"
      )
      assert(!execPlan.wireTools.exists(_.name == probe), "ExecutionGate：plugin 工具不得上 wire（前缀不变量）")
      assert(execPlan.advertisedTools.exists(_.name == probe), "ExecutionGate：必须产尾部通告")
      assert(
        nebflow.llm.DynamicToolLoad.advertisementText(execPlan.advertisedTools).contains(probe),
        "通告正文须点名该工具"
      )

      // ── Deferred（claude tool-search 模型）──────────────────────────
      val defPlan = CoreProbe.planFor(pluginDef(Some("claude-sonnet-5-5")))
      assertEquals(defPlan.event.mode, ToolLoadMode.Deferred)
      val onWire = defPlan.wireTools.find(_.name == probe)
      assert(onWire.isDefined, "Deferred：plugin 工具须在 wire 上")
      assert(onWire.get.deferLoading, "Deferred：必须带 deferred 标记")
      assertEquals(defPlan.advertisedTools, Nil, "Deferred：不产尾部通告")

      // ── 无插件授予 ⇒ 零变化 ─────────────────────────────────────────
      val none = CoreProbe.planFor(AgentDef(name = "general", description = "", tools = Nil))
      assert(!none.wireTools.exists(_.name == probe))
      assertEquals(none.advertisedTools, Nil)
    finally ToolRegistry.unregisterTool(probe)

    end try

  test("撤权竞态：通告不是授权——旧通告仍在场，执行门已撤权 ⇒ 门拒绝（防发现后撤销）"):
    register()
    try
      val granted = pluginDef(Some("deepseek/deepseek-v4-flash"))
      val planWithGrant = CoreProbe.planFor(granted)
      assert(planWithGrant.advertisedTools.exists(_.name == probe), "撤权前：通告在场")
      // 撤权 = 运行时 AgentDef 的 pluginMcpServers 不再含该 server（NodeEngine 的
      // 授予面）；执行门重评面（allowed）按当前 def 判 —— 通告文本不是授权凭据。
      val revoked = granted.copy(pluginMcpServers = Nil)
      assert(
        !CoreProbe.allowed(revoked).contains(probe),
        "撤权后执行门必须拒绝该工具（旧通告在场 ≠ 授权；双保险的第二半）"
      )
    finally ToolRegistry.unregisterTool(probe)

  test("ordinary MCP configuration is not an engine grant"):
    val base = AgentDef(name = "general", description = "", tools = Nil)
    val browser = nebflow.core.plugin.PluginRegistry.engineGrantFor(List("plugin_browser-use_engine"))
    val ordinary = base.copy(mcpServers = List("plugin_browser-use_engine"))
    assert(CoreProbe.allowed(ordinary).intersect(browser).isEmpty)

  test("request mount tool appears on ordinary role faces but not the closed Ask faces"):
    for name <- List("Nebula", "general", "project-dispatcher", "custom") do
      val defn = AgentDef(name = name, description = "", tools = Nil, category = "standalone")
      for role <- List("standard", "flow", "dispatcher", "delegate") do
        assert(CoreProbe.roleAllowed(defn, role).contains("request_plugin_mount"), s"missing $name/$role")
      for role <- List("ask", "ask-gitviz") do
        assert(!CoreProbe.roleAllowed(defn, role).contains("request_plugin_mount"), s"over-granted $name/$role")
      assert(CoreProbe.planFor(defn).wireTools.exists(_.name == "request_plugin_mount"), s"missing wire $name")

  test("plugin engine grant is dynamic and preserves the cacheable prefix"):
    val before = AgentDef(name = "general", description = "", tools = Nil, category = "standalone")
      .copy(model = Some(AgentModelConfig(preferred = Some("deepseek/deepseek-v4-flash"))))
    val after = before.copy(pluginMcpServers = List("plugin_browser-use_engine"))
    val grant = nebflow.core.plugin.PluginRegistry.engineGrantFor(after.pluginMcpServers)
    val base = CoreProbe.planFor(before)
    val loaded = CoreProbe.planFor(after)
    assert(grant.nonEmpty)
    assert(grant.subsetOf(CoreProbe.allowed(after)))
    assertEquals(loaded.wireTools, base.wireTools)
    def prefix(plan: nebflow.llm.DynamicToolLoad.Plan): String =
      val tools = plan.wireTools.map { t =>
        io.circe.Json.obj(
          "name" -> io.circe.Json.fromString(t.name),
          "description" -> io.circe.Json.fromString(t.description),
          "input_schema" -> io.circe.Json.fromJsonObject(t.inputSchema)
        )
      }
      nebflow.llm.DynamicToolLoad.cacheablePrefixFingerprint(
        io.circe.Json.obj("tools" -> io.circe.Json.fromValues(tools))
      )
    assertEquals(prefix(loaded), prefix(base))
    assertEquals(loaded.advertisedTools.map(_.name).toSet, grant)
    assert(grant.forall(nebflow.llm.DynamicToolLoad.advertisementText(loaded.advertisedTools).contains))
    val deferred = CoreProbe.planFor(after.copy(model = Some(AgentModelConfig(preferred = Some("claude-sonnet-5-5")))))
    assert(grant.forall(n => deferred.wireTools.exists(t => t.name == n && t.deferLoading)))

  // ── browser-tools-wire-grant 批（2026-12-02）：静态授予装配面 ──────
  // 真实十六动词（ToolRegistry 全局注册面，BrowserVerbNames 单点）经 buildToolPlan：
  //   · DefaultOn（线上默认）+ GLM 腿 ⇒ StaticWire：十六动词全进请求 tools 数组、
  //     无通告、事件记 10->21 形态——断点修复的本体（GLM 发不出未声明名，通告
  //     通道必然塌缩；上 wire 是唯一可调形态）；
  //   · LegacyOff ⇒ 回退面逐字：十六动词不上 wire、通告在（旧 ExecutionGate 闸）；
  //   · claude-5 白名单腿恒 Deferred（不受开关影响）。
  // static-layers-fix 批 2026-12-02 断言同步：动词面九→十一（bu-p1-login-rules
  // 4650a7f8e 加 browser_login、browser_download_batch；声明处 BrowserTools.scala
  // BrowserVerbNames.All 十一名），本 spec 断言未随扩容同步而红。
  // static-layers-fix 批 2026-12-02 二次同步：十一→十四（bu-p2 页签池 895b51697 加 tabsList/tabsOpen/tabsClose）；cu-stage2 P2（2026-12-02）三次同步：十四→十六（browser_record_start/browser_record_stop，声明处 BrowserVerbNames.All 单点）。

  private val browserUseDef: AgentDef =
    AgentDef(name = "general", description = "", tools = Nil, category = "standalone")
      .copy(
        pluginMcpServers = List("plugin_browser-use_engine"),
        model = Some(AgentModelConfig(preferred = Some("zhipu/glm-5.3-flash")))
      )

  private val VerbNames = nebflow.core.tools.BrowserVerbNames.All

  test("wire grant 装配面: DefaultOn ⇒ 十六动词全上 wire、无通告；LegacyOff ⇒ 旧行为闸；claude 腿恒 Deferred"):
    val verbs = VerbNames
    val on = CoreProbe.planFor(browserUseDef, dynCfg = nebflow.core.DynamicToolLoadConfig.DefaultOn)
    assertEquals(
      verbs.count(v => on.wireTools.exists(_.name == v)),
      16,
      "静态授予：十六动词必须全部进请求 tools 数组（GLM 腿可发真实 tool_use）"
    )
    assertEquals(on.advertisedTools, Nil, "静态授予：无通告")
    assertEquals(on.event.mode, ToolLoadMode.StaticWire)
    assertEquals(on.event.wireToolsAfter - on.event.wireToolsBefore, 16, "事件如实记 wire 前后差")
    // 授权面同源（执行门照常授权——上 wire 不改授权判据）
    val grant = nebflow.core.plugin.PluginRegistry.engineGrantFor(browserUseDef.pluginMcpServers)
    assertEquals(grant, verbs.toSet)
    assert(grant.subsetOf(CoreProbe.allowed(browserUseDef)))

    val legacy = CoreProbe.planFor(browserUseDef, dynCfg = nebflow.core.DynamicToolLoadConfig.LegacyOff)
    assertEquals(verbs.count(v => legacy.wireTools.exists(_.name == v)), 0, "回退面：十六动词不上 wire")
    assertEquals(legacy.advertisedTools.map(_.name).sorted, verbs.sorted, "回退面：通告在（旧 ExecutionGate 闸）")

    val deferred =
      CoreProbe.planFor(
        browserUseDef.copy(model = Some(AgentModelConfig(preferred = Some("claude-sonnet-5-5")))),
        dynCfg = nebflow.core.DynamicToolLoadConfig.DefaultOn
      )
    assertEquals(deferred.event.mode, ToolLoadMode.Deferred, "白名单腿不受开关影响")
    assert(
      verbs.forall(v => deferred.wireTools.find(_.name == v).exists(_.deferLoading)),
      "Deferred 腿：十六动词带 deferred 标记上 wire"
    )

end DynamicToolLoadWiringSpec
