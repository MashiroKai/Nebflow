package nebflow.agent

import munit.FunSuite
import nebflow.actor.AgentDef
import nebflow.core.tools.ToolRegistry

/**
 * Verifies that each agent's dedicated `tools` list actually restricts the
 * tools available to it (#9 — per-agent tools interface).
 *
 * buildAllowedToolSet is the single source of truth: it filters both the
 * LLM-request schema and runtime tool-call execution. The contract:
 *   - a concrete tools list → those tools + fixed tools (base + category-specific)
 *   - "*" → all registered tools
 *   - BaseTools (Read/Write/Edit/Glob/Grep/Bash) are mechanism-fixed for ALL
 *     agents — **including Nebula**（2026-09-18 18:18 作者令「恢复nebula的bash
 *     edit write glob grep」：root 面恢复 5 件 ⇒ 六件不再是「Nebula 例外」。
 *     该令**取代** 2026-09-05 23:34 裁定与 2026-09-16 18:41 摘除令之 **root 面
 *     部分**——**仅 root 面**，分发器/节点面逐字不变；Nebula 面另有编排件，
 *     见下条）。历史（归档）：23:34 裁定曾把 Bash/Write/Edit 移出 Nebula 集、
 *     09-16 18:41 令再摘 Glob/Grep（彼时 Nebula 只携读一件 Read，取代 0913
 *     「Glob/Grep 永久保留」旧裁定）——该两笔的 root 面部分已被 09-18 18:18 令
 *     取代 ⇒ provisional/存档，不得作为待拍板项重提；
 *     六件全体默认对 general/legacy 侧逐字不变；agent.json declarations coexist
 *     idempotently
 *   - Issue is retired (2026-09-04 终裁: Issue/CheckIssues 退役, issue reporting
 *     via gh cli by nodes) — unregistered everywhere: no fixed set carries it,
 *     no schema is offered, calls fail with "No such tool available"
 *   - FlowTrigger / FlowExecute / FlowReport retired 2026-09-06（工具面裁撤批，
 *     作者裁定提前执行阶段 2d 子集）——unregistered everywhere: no fixed set
 *     carries them, no schema is offered, calls fail with "No such tool
 *     available"。flows/skills 声明解析保留（决策 A①，legacy 授能活到阶段 3），
 *     但不再驱动任何工具注入。
 *   - Nebula's orchestration tools are mechanism-fixed (no declaration
 *     needed) — §C.1 静态矩阵当前 = 17（2026-09-18 18:18 令 +Bash/Edit/Write/
 *     Glob/Grep ⇒ +5）；史实
 *     时点恰十四件（史实；00:48 作者裁定：NodeList
 *     摘除——节点结果沿 out 边自动投递，主动查图与裁定职责重叠；dispatcher
 *     自身面不受影响。2026-09-06 TaskList 批：+TaskList——Nebula 专属持久
 *     任务清单，快变状态出记忆）. Task/NodeMessage retired as tools,
 *     Mail replaces them as the single message primitive (R2 2026-09-12).
 *   - Mail is the platform's ONLY message primitive (R2「一个 Mail 统一」2026-09-12):
 *     carried by Nebula (orchestration face, −Task +Mail 史实 net 16 ⇒ 15 终态), the project
 *     dispatcher (−NodeMessage +Mail net 9) and by team agents; still never for
 *     flow nodes / standalone / node (general) face.
 *   - Task / NodeMessage are retired tools (R2 2026-09-12) — on no agent's face.
 *   - SubTask is retired and excluded from all tool faces.
 *   - non-Nebula agents never get Nebula-exclusive tools (Schedule, Delegate,
 *     MemoryNote, TaskList) — exception: dream is admitted for MemoryNote (2026-09-05
 *     author ruling, AgentCore.DreamAdmittedTools; append still denied at the
 *     tool's action layer, DREAM_APPEND_DENIED)
 */
class AllowedToolSetSpec extends FunSuite:

  // AgentCore.buildAllowedToolSet is protected; expose it via a minimal stub.
  private object CoreProbe extends AgentCore:

    def allowed(
      defn: AgentDef,
      depth: Int = 0,
      isFlowNode: Boolean = false,
      isTeamLead: Boolean = false,
      userFacingNode: Boolean = false,
      guardrailsOn: Boolean = false
    ): Set[String] =
      buildAllowedToolSet(defn, depth, isFlowNode, isTeamLead, userFacingNode, guardrailsOn)

    /** Probe the actual LLM tool face (allowedSet ∩ registered schemas). */
    def face(defn: AgentDef): List[String] =
      buildToolList(defn).getOrElse(Nil).map(_.name)

    /**
     * Probe the session-identity mount tail (TaskBoard 段)——
     * flowNodeSession 模拟引擎侧 flowNodeId.isDefined（项目节点会话）。
     */
    def allowedWithSession(
      defn: AgentDef,
      isFlowNode: Boolean,
      flowNodeSession: Boolean
    ): Set[String] =
      buildAllowedToolSet(
        defn,
        0,
        isFlowNode = isFlowNode,
        isTeamLead = false,
        userFacingNode = false,
        guardrailsOn = false,
        projectBoardSession = flowNodeSession,
        flowNodeSession = flowNodeSession
      )

    /** Probe the delegate-session tail（判据 = delegateSession 单独，引擎侧 DelegateSessions.isDelegateSession）。 */
    def allowedWithDelegateSession(defn: AgentDef, delegateSession: Boolean): Set[String] =
      buildAllowedToolSet(defn, 0, delegateSession = delegateSession)

    def wirePlanForTempSession(defn: AgentDef, tempSession: Boolean): List[String] =
      buildToolPlan(defn, 0, tempSession = tempSession).wireTools.map(_.name)

    def wireListForTempSession(defn: AgentDef, tempSession: Boolean): List[String] =
      buildToolList(defn, 0, tempSession = tempSession).getOrElse(Nil).map(_.name)

    def allowedForTempSession(defn: AgentDef, imagegenEnabled: Boolean): Set[String] =
      buildAllowedToolSet(defn, 0, tempSession = true, imagegenEnabled = imagegenEnabled)

    def allowedForStandaloneBot(defn: AgentDef, imagegenEnabled: Boolean): Set[String] =
      buildAllowedToolSet(defn, 0, imagegenEnabled = imagegenEnabled)

  end CoreProbe

  private def mkDef(name: String, tools: List[String], mcpServers: List[String] = Nil): AgentDef =
    AgentDef(name = name, description = "", tools = tools, systemPrompt = "", mcpServers = mcpServers)

  // ===== 2026-09-06 工具面裁撤批：flow 三工具退役（钉死断言①）=====

  val RetiredFlowTools = Set("FlowTrigger", "FlowExecute", "FlowReport")

  test("retired flow tools are unregistered — no schema anywhere (2026-09-06)"):
    RetiredFlowTools.foreach { t =>
      assert(!ToolRegistry.TOOL_MAP.contains(t), s"$t unregistered (retired = 注册层不挂)")
      assert(!ToolRegistry.ALL_TOOLS.exists(_.name == t), s"$t absent from ALL_TOOLS")
    }

  test("retired flow tools are on NO agent's LLM tool face — team/flow/wildcard/Nebula (2026-09-06)"):
    // 工具面 = buildToolList（allowedSet ∩ ALL_TOOLS）。任何类别、任何声明
    // 形态（显式/通配/flows 白名单）都不得再见到三工具 schema。
    val faces = List(
      "team" -> CoreProbe.face(mkDef("backend", List("*")).copy(category = "team")),
      "flow" -> CoreProbe.face(mkDef("scanner", List("*")).copy(category = "flow")),
      "flow+declared" -> CoreProbe.face(
        mkDef("scanner", List("Read", "FlowReport", "FlowTrigger", "FlowExecute")).copy(category = "flow")
      ),
      "flows-whitelist" -> CoreProbe.face(mkDef("scheduler", List("*")).copy(flows = List("code-review"))),
      "standalone" -> CoreProbe.face(mkDef("solo", List("Read", "FlowExecute"))),
      "nebula" -> CoreProbe.face(mkDef("Nebula", List("*")))
    )
    faces.foreach { (who, tools) =>
      RetiredFlowTools.foreach { t =>
        assert(!tools.contains(t), s"$who must not see retired tool $t (got: $tools)")
      }
    }

  test("team agent concrete tools list yields those tools + base + Mail (TeamTask* retired)"):
    val defn = mkDef("researcher", List("Read", "Glob", "Grep")).copy(category = "team")
    val allowed = CoreProbe.allowed(defn)
    // static-layers-fix 批 2026-12-02 断言同步：+request_plugin_mount——dynload-layer2
    // 第二层挂载面（55d99fb3e）把挂载请求件注入全部角色面（AgentSessionExecution
    // buildAllowedToolSet 单点 `+ "request_plugin_mount"`），其自有 spec
    // （DynamicToolLoadWiringSpec "request mount tool appears in role execution faces"）绿钉在案＝设计行为。
    assertEquals(
      allowed,
      Set(
        "Read",
        "Glob",
        "Grep",
        "Write",
        "Edit",
        "Bash",
        "Mail",
        "request_plugin_mount"
      )
    )

  test("standalone agent gets base fixed tools but NOT Mail"):
    val defn = mkDef("solo", List("Read", "Pop"))
    val allowed = CoreProbe.allowed(defn)
    assert(allowed.contains("Read"))
    // 2026-09-10 作者裁定：Pop 收归 Nebula 专属——非 Nebula 身份声明（含 "*"）
    // 一律剥离（NebulaExclusiveTools 防声明逃逸通道）
    assert(!allowed.contains("Pop"), "Pop is Nebula-exclusive (2026-09-10) — standalone declaration grants nothing")
    assert(!allowed.contains("Issue"), "Issue retired (2026-09-04) — standalone never has it")
    assert(allowed.contains("Write"))
    assert(!allowed.contains("Mail"), "standalone agent does not get Mail")

  test("'*' expands to all registered tools, minus Nebula-exclusive for non-Nebula"):
    val defn = mkDef("omni", List("*"))
    val allowed = CoreProbe.allowed(defn)
    // Mail is a registered tool, so "*" already includes it. Non-Nebula agents
    // drop Nebula-exclusive tools, EntityManagement tools.
    assert(allowed.contains("Mail"))
    assert(allowed.contains("Read"))
    assert(allowed.contains("Bash"))
    // Nebula-exclusive tools are stripped
    assert(!allowed.contains("Schedule"))
    assert(!allowed.contains("Dispatch"))
    // AskUserQuestion is no longer Nebula-exclusive — any agent that requests it gets it
    assert(allowed.contains("AskUserQuestion"))
    // Delegate is Nebula-exclusive — stripped for non-Nebula agents
    assert(!allowed.contains("Delegate"))
    // Schedule is stripped for non-Nebula agents
    assert(!allowed.contains("Schedule"))

  test("base fixed tools always available; Mail only for team category"):
    val standaloneDefn = mkDef("minimal", List("Read"))
    val standaloneAllowed = CoreProbe.allowed(standaloneDefn)
    assert(!standaloneAllowed.contains("Mail"), "standalone does not get Mail")
    assert(!standaloneAllowed.contains("Issue"), "Issue retired (2026-09-04) — not a base tool")
    assert(standaloneAllowed.contains("Write"), "Write is a base tool")

    val teamDefn = mkDef("teammate", List("Read")).copy(category = "team")
    val teamAllowed = CoreProbe.allowed(teamDefn)
    assert(teamAllowed.contains("Mail"), "team agent gets Mail")
    assert(!teamAllowed.contains("Issue"), "team agent has no Issue (retired 2026-09-04)")

  test("retired FlowReport is on no category's fixed face — flow included (2026-09-06)"):
    val flowDefn = mkDef("reviewer", List("Read")).copy(category = "flow")
    val teamDefn = mkDef("backend", List("Read")).copy(category = "team")
    val stdDefn = mkDef("explorer", List("Read")).copy(category = "standalone")
    assert(!CoreProbe.allowed(flowDefn).contains("FlowReport"), "flow agent: FlowReport retired from fixed face")
    assert(!CoreProbe.allowed(teamDefn).contains("FlowReport"), "team agent does not get FlowReport")
    assert(!CoreProbe.allowed(stdDefn).contains("FlowReport"), "standalone agent does not get FlowReport")

  test("non-Nebula agents can use AskUserQuestion if listed (Pop is NOT — Nebula-exclusive)"):
    // AskUserQuestion is no longer Nebula-exclusive — any agent that requests it gets it.
    // Pop 相反（2026-09-10 作者裁定）：收归 Nebula 专属，声明一律剥离。
    val defn = mkDef("leaky", List("Read", "Pop", "AskUserQuestion"))
    val allowed = CoreProbe.allowed(defn)
    assert(allowed.contains("Read"), "Read allowed")
    assert(!allowed.contains("Pop"), "Pop is Nebula-exclusive (2026-09-10) — stripped even when declared")
    assert(allowed.contains("AskUserQuestion"), "AskUserQuestion is no longer Nebula-exclusive")

  test("Nebula keeps Nebula-exclusive tools"):
    val defn = mkDef("Nebula", List("Read", "Pop", "AskUserQuestion"))
    val allowed = CoreProbe.allowed(defn)
    assert(allowed.contains("Pop"), "Nebula keeps Pop")
    assert(allowed.contains("AskUserQuestion"), "Nebula keeps AskUserQuestion")

  test("non-Nebula agents are stripped of Schedule even with wildcard"):
    val defn = mkDef("someone", List("*"))
    val allowed = CoreProbe.allowed(defn)
    assert(!allowed.contains("Schedule"), "Schedule is Nebula-exclusive — stripped for non-Nebula")
    assert(allowed.contains("AskUserQuestion"), "AskUserQuestion is NOT Nebula-exclusive — kept for non-Nebula")

  test("agents without mcpServers grant are stripped of all MCP tools"):
    val defn = mkDef("no-mcp", List("Read", "mcp__git__status", "mcp__zai__chat"))
    val allowed = CoreProbe.allowed(defn)
    assert(allowed.contains("Read"))
    assert(!allowed.contains("mcp__git__status"), "mcp tool dropped without grant")
    assert(!allowed.contains("mcp__zai__chat"), "mcp tool dropped without grant")

  test("mcpServers grant allows only tools from the granted servers"):
    val defn = mkDef("granted", List("Read", "mcp__git__status", "mcp__zai__chat"), mcpServers = List("git"))
    val allowed = CoreProbe.allowed(defn)
    assert(allowed.contains("Read"))
    assert(allowed.contains("mcp__git__status"), "granted server tool kept")
    assert(!allowed.contains("mcp__zai__chat"), "ungranted server tool dropped")

  test("agent's own dedicated MCP tools are auto-allowed without mcpServers grant"):
    // tools/mcp/ servers register as mcp__agent-<agentName>-<serverName>__<tool>
    val defn = mkDef("mydoc", List("Read", "mcp__agent-mydoc-docs__search", "mcp__git__status"))
    val allowed = CoreProbe.allowed(defn)
    assert(allowed.contains("Read"))
    assert(allowed.contains("mcp__agent-mydoc-docs__search"), "own dedicated server tool auto-allowed")
    assert(!allowed.contains("mcp__git__status"), "other server tool still denied without grant")

  test("own dedicated MCP tools are allowed alongside explicit grants"):
    val defn =
      mkDef("mydoc", List("Read", "mcp__agent-mydoc-docs__search", "mcp__git__status"), mcpServers = List("git"))
    val allowed = CoreProbe.allowed(defn)
    assert(allowed.contains("mcp__agent-mydoc-docs__search"), "own dedicated tool kept with grants")
    assert(allowed.contains("mcp__git__status"), "granted server tool kept")
    assert(!allowed.contains("mcp__zai__chat"), "ungranted server tool still denied")

  test("dedicated MCP tools belong only to the owning agent"):
    val defn = mkDef("other", List("Read", "mcp__agent-mydoc-docs__search"))
    val allowed = CoreProbe.allowed(defn)
    assert(!allowed.contains("mcp__agent-mydoc-docs__search"), "another agent's dedicated tool is denied")

  test("Delegate is Nebula-exclusive; SubTask is retired"):
    val nebula = mkDef("Nebula", List("Read", "Delegate"))
    val teamAgent = mkDef("backend", List("Read", "SubTask"))
    // Delegate 已由 builtin-def 批 2026-10-03 作者令②恢复进 Nebula 固定面
    // （promptgov 批 2026-09-17 的退役令之授能面部分被取代——史实 −1 ⇒ 12 归档）：
    // Nebula 在场携带；该名对一切非 Nebula 身份仍由 RootExclusiveTools 剥离
    // （防声明逃逸语义不变）。
    assert(
      CoreProbe.allowed(nebula).contains("Delegate"),
      "Nebula 在场携带 Delegate（2026-10-03 作者令② Delegate 直接触发 kernel——变异验红锚：摘掉即红）"
    )
    assert(!CoreProbe.allowed(nebula).contains("SubTask"), "retired SubTask is absent from Nebula")
    assert(!CoreProbe.allowed(teamAgent).contains("Delegate"), "non-Nebula never gets Delegate")
    // B3/B5：`SubTask` 工具早已退役（注册层无 schema）⇒ 声明里残留的该名不构成可授权面：
    // 原始 allowed 集可以带着这个名字（无人消费），交付面（∩ 已注册 schema）必须为空。
    assert(!CoreProbe.face(teamAgent).contains("SubTask"), "retired tool cannot be granted (face)")
    // Delegate stripped for non-Nebula at all depths
    val anyone = mkDef("anyone", List("Read", "Delegate"))
    assert(!CoreProbe.allowed(anyone, depth = 0).contains("Delegate"), "depth 0")
    assert(!CoreProbe.allowed(anyone, depth = 1).contains("Delegate"), "depth 1")
    assert(!CoreProbe.allowed(anyone, depth = 2).contains("Delegate"), "depth 2")

  test("team agent with SubTask listed keeps Mail but not SubTask"):
    val defn = mkDef("backend", List("Read", "SubTask")).copy(category = "team")
    val allowed = CoreProbe.allowed(defn)
    assert(allowed.contains("Mail"), "team agent keeps Mail")
    assert(!CoreProbe.face(defn).contains("SubTask"), "team agent does not get retired SubTask (face)")

  // ===== Retired SubTask is absent from team and standalone faces =====

  test("team member without explicit SubTask does not get it"):
    val defn = mkDef("visual-reviewer", List("Read", "Grep", "Bash")).copy(category = "team")
    val allowed = CoreProbe.allowed(defn)
    assert(!allowed.contains("SubTask"), "team member does not get retired SubTask")
    assert(allowed.contains("Mail"), "team member keeps Mail")
    assert(allowed.contains("Read"), "declared tools unaffected")

  test("team member with '*' wildcard does not get SubTask"):
    val defn = mkDef("omni-team", List("*")).copy(category = "team")
    val allowed = CoreProbe.allowed(defn)
    assert(!allowed.contains("SubTask"), "wildcard team member does not get retired SubTask")

  test("standalone agents do NOT get SubTask auto-injected"):
    val solo = mkDef("solo", List("Read", "Grep"))
    val allowed = CoreProbe.allowed(solo)
    assert(!allowed.contains("SubTask"), "standalone agent has no SubTask (leaf — no team context)")
    // Explicit listing cannot restore the retired tool.
    val explicit = mkDef("solo-explicit", List("Read", "SubTask"))
    assert(!CoreProbe.face(explicit).contains("SubTask"), "standalone explicit listing cannot restore SubTask (face)")

  test("flow agents do NOT get SubTask auto-injected"):
    val flow = mkDef("scanner", List("Read", "Grep")).copy(category = "flow")
    val allowed = CoreProbe.allowed(flow)
    assert(!allowed.contains("SubTask"), "flow node is a leaf — no SubTask")
    assert(!allowed.contains("Mail"), "flow node keeps the structural Mail block")

  test("Nebula is not affected by the team SubTask injection"):
    val nebula = mkDef("Nebula", List("Read", "Delegate"))
    val allowed = CoreProbe.allowed(nebula)
    assert(!allowed.contains("SubTask"), "Nebula (standalone category) unchanged — no SubTask")
    // Delegate 已由 builtin-def 批 2026-10-03 恢复进 Nebula 固定面（史实退役批被
    // 取代）：断言方向再翻转回「在场」，力度不变；变异验红锚：摘掉即红。
    assert(allowed.contains("Delegate"), "Nebula 在场携带 Delegate（2026-10-03 作者令②；变异验红锚：摘掉即红）")

  // ===== Flow agents: Mail structurally disabled (08-14 P0 root cause) =====

  test("flow agent with '*' wildcard never gets Mail (P0 penetration case)"):
    val flowWildcard = mkDef("scanner", List("*")).copy(category = "flow")
    val allowed = CoreProbe.allowed(flowWildcard)
    assert(
      !allowed.contains("Mail"),
      "flow agent with '*' must not get Mail — a flow agent calling Mail(ask) blocks forever (08-14 P0)"
    )
    assert(!allowed.contains("FlowReport"), "flow agent: FlowReport retired (2026-09-06)")
    assert(allowed.contains("Read"), "flow agent keeps normal tools")

  test("flow agent with Mail explicitly listed still loses it"):
    val flowExplicit = mkDef("reviewer", List("Read", "Mail")).copy(category = "flow")
    val allowed = CoreProbe.allowed(flowExplicit)
    assert(!allowed.contains("Mail"), "explicitly listed Mail is stripped for flow agents")
    assert(allowed.contains("Read"), "other tools unaffected")

  test("team and standalone Mail access unaffected by the flow filter"):
    val team = mkDef("backend", List("Read")).copy(category = "team")
    assert(CoreProbe.allowed(team).contains("Mail"), "team agent keeps Mail")
    // Standalone agents that explicitly list Mail keep it — the structural
    // block is flow-only (flow nodes report plain-text output to the executor
    // since the FlowReport verdict channel retired 2026-09-06).
    val solo = mkDef("solo", List("Read", "Mail"))
    assert(CoreProbe.allowed(solo).contains("Mail"), "standalone agent explicitly listing Mail keeps it")

  // ===== FlowTrigger/FlowExecute retirement (2026-09-06 工具面裁撤批) =====
  // 决策 A①：flows 声明解析保留（legacy 授能字段活到阶段 3），但不再驱动任何
  // 工具注入；三工具注册摘除后名字至多是惰性字符串（无 schema、无执行路径）。

  test("flows whitelist no longer injects FlowTrigger — declared or not (2026-09-06)"):
    val withFlows = mkDef("scheduler", List("Read")).copy(flows = List("code-review"))
    val without = mkDef("plain", List("Read"))
    assert(!CoreProbe.allowed(withFlows).contains("FlowTrigger"), "flows declared → no tool (retired)")
    assert(!CoreProbe.allowed(without).contains("FlowTrigger"), "no flows → no tool")
    val wildcardWithFlows = mkDef("omni-flow", List("*")).copy(flows = List("release-beta"))
    assert(
      !CoreProbe.allowed(wildcardWithFlows).contains("FlowTrigger"),
      "wildcard WITH flows → still no tool (retired)"
    )

  test("FlowTrigger absent from every fixed face — Nebula included (2026-09-06)"):
    val teamMember = mkDef("backend", List("Read")).copy(category = "team", flows = List("code-review"))
    assert(!CoreProbe.allowed(teamMember).contains("FlowTrigger"), "team member: retired tool absent")
    val nebula = mkDef("Nebula", List("Read")).copy(flows = List("code-review"))
    assert(
      !CoreProbe.allowed(nebula).contains("FlowTrigger"),
      "Nebula no longer gets FlowTrigger even with flows (2026-09-05 旧体系退役)"
    )
    val nebulaNoFlows = mkDef("Nebula", Nil)
    assert(
      !CoreProbe.allowed(nebulaNoFlows).contains("FlowTrigger"),
      "Nebula fixed set has no FlowTrigger (2026-09-05 旧体系退役)"
    )

  test("FlowTrigger remains retired for wildcard agents"):
    val agent = mkDef("backend", List("*")).copy(flows = List("code-review"))
    assert(!CoreProbe.allowed(agent).contains("FlowTrigger"))

  // ===== FlowExecute retirement (2026-09-06 工具面裁撤批) =====

  test("team member WITHOUT explicit FlowExecute does not get it (retired from fixed face)"):
    val defn = mkDef("backend", List("Read", "Grep", "Bash")).copy(category = "team")
    val allowed = CoreProbe.allowed(defn)
    assert(!allowed.contains("FlowExecute"), "team member: FlowExecute retired (2026-09-06)")
    assert(!allowed.contains("SubTask"), "team member does not get retired SubTask")
    assert(allowed.contains("Mail"), "team member keeps Mail")

  test("team member with '*' wildcard does not get FlowExecute (retired)"):
    val defn = mkDef("omni-team", List("*")).copy(category = "team")
    val allowed = CoreProbe.allowed(defn)
    assert(!allowed.contains("FlowExecute"), "wildcard team member: FlowExecute retired (2026-09-06)")

  test("Nebula does not get FlowExecute（旧体系退役；本批 Delegate 亦已退役）"):
    // 原口径「Nebula (root) gets FlowExecute without declaration」随
    // 2026-09-05 08:40 作者裁定废止：旧 Team/Flow 体系对 Nebula 完全退役。
    // 注：本件夹具仍声明 Delegate 以保证「声明对 converged 面无效」这条语义被覆盖
    // （该名本批已退役，声明与固定面皆不授能）；FlowTrigger/FlowExecute 维持退役。
    val nebula = mkDef("Nebula", List("Read", "Delegate"))
    val allowed = CoreProbe.allowed(nebula)
    assert(!allowed.contains("FlowExecute"), "Nebula no longer carries FlowExecute (2026-09-05 旧体系退役)")
    assert(!allowed.contains("FlowTrigger"), "Nebula no longer carries FlowTrigger (2026-09-05 旧体系退役)")
    // R2「一个 Mail 统一」（2026-09-12）：本条为**断言反转**——原口径
    // 「Nebula no longer carries Mail (2026-09-05 旧体系退役)」随 R2 作废：
    // Mail 成为全平台唯一消息原语，Nebula 面必须携带（史实 16→16 净 0：−Task +Mail；史实 13 = 搜索件摘除后、12 = −Delegate 后；当前 = 17）。
    assert(allowed.contains("Mail"), "R2: Nebula carries Mail — 平台唯一消息原语（2026-09-12）")
    // taskunify 合一批（2026-09-24）：Task 以「合一账本唯一写面」身份**复活进场**
    // （取代 TaskList+TaskBoard；旧义「触发项目」已归 Mail）。PR48 重建族曾把
    // 机制集成员名静默回退成未注册的 TaskList（Nebula 活面零任务写件），
    // 2026-10-14 redfix 批恢复 ⇒ 本断言随合同钉 Task 在场。
    assert(allowed.contains("Task"), "taskunify: Task = 合一账本唯一写面，Nebula 面在场（2026-09-24 复活）")
    assert(!allowed.contains("NodeMessage"), "R2: NodeMessage 退役，Nebula 面零 NodeMessage")

  test("standalone agents do NOT get FlowExecute"):
    val solo = mkDef("solo", List("Read", "Grep"))
    assert(!CoreProbe.allowed(solo).contains("FlowExecute"), "standalone agent has no FlowExecute by default")

  test("flow-category agents do NOT get FlowExecute (predefined flow nodes are leaves too)"):
    val flow = mkDef("scanner", List("Read", "Grep")).copy(category = "flow")
    val allowed = CoreProbe.allowed(flow)
    assert(!allowed.contains("FlowExecute"), "predefined flow node is a leaf — no nested flow execution")

  test("isFlowNode leaf rule keeps stripping SubTask/Delegate; retired flow tools absent regardless"):
    val teamNode = mkDef("backend", List("Read", "Grep")).copy(category = "team")
    val allowed = CoreProbe.allowed(teamNode, isFlowNode = true)
    assert(!allowed.contains("FlowExecute"), "flow node: FlowExecute retired")
    assert(!allowed.contains("FlowTrigger"), "flow node: FlowTrigger retired")
    assert(!allowed.contains("SubTask"), "flow node: SubTask stripped")
    assert(!allowed.contains("Delegate"), "flow node: Delegate stripped")
    assert(allowed.contains("Mail"), "flow node: team-category keeps Mail (may Mail the caller's team)")
    assert(allowed.contains("Read"), "flow node: domain tools kept")

  test("explicitly listed retired flow tools on a flow node are inert names (no schema, no execution)"):
    // 决策 A①：声明解析保留（名字留在 allowedSet 惰性字符串层），但注册已摘
    // ——buildToolList ∩ ALL_TOOLS 保证三工具不出现在 LLM 工具面（上面
    // "retired flow tools are on NO agent's LLM tool face" 锁定交付面）。
    val node = mkDef("worker", List("Read", "Grep", "FlowReport"))
    val allowed = CoreProbe.allowed(node, isFlowNode = true)
    assert(!allowed.contains("FlowExecute"), "flow node: no nested flow")

  test("isFlowNode leaf rule still strips explicitly listed SubTask"):
    val sneaky = mkDef("sneaky", List("Read", "SubTask")).copy(category = "team")
    val allowed = CoreProbe.allowed(sneaky, isFlowNode = true)
    assert(!CoreProbe.face(sneaky).contains("SubTask"), "explicitly listed SubTask not delivered for flow nodes (face)")

  // ===== 团队类型面删除批阶段 B2：TeamTask* 工具面退役（作者裁定 Q11） =====

  test("team category fixed face = BaseTools + Mail; the TeamTask set no longer exists"):
    val lead = mkDef("Manager", List("Read", "Grep", "Bash", "Mail")).copy(category = "team")
    val member = mkDef("backend", List("Read", "Grep", "Bash", "Mail")).copy(category = "team")
    for (who, allowed) <- Seq(
        "lead" -> CoreProbe.allowed(lead, isTeamLead = true),
        "member" -> CoreProbe.allowed(member)
      )
    do
      assert(allowed.contains("Mail"), s"$who: Mail (team 面固定件之一)")
      assert(allowed.contains("Bash"), s"$who: BaseTools 仍在")
      assert(!allowed.contains("TeamTaskCreate"), s"$who: TeamTaskCreate 已退役")
      assert(!allowed.contains("TeamTaskUpdate"), s"$who: TeamTaskUpdate 已退役")
      assert(!allowed.contains("TeamTaskList"), s"$who: TeamTaskList 已退役")

  test("Nebula gets NO TeamTask tools (任务工具重做: tasks are team-only)"):
    val nebula = mkDef("Nebula", List("Read", "Delegate"))
    val allowed = CoreProbe.allowed(nebula)
    assert(!allowed.contains("TeamTaskCreate"), "Nebula: no TeamTaskCreate")
    assert(!allowed.contains("TeamTaskUpdate"), "Nebula: no TeamTaskUpdate")
    assert(!allowed.contains("TeamTaskList"), "Nebula: no TeamTaskList")
    assert(!allowed.contains("TaskCreate"), "Nebula: no session TaskCreate (retired)")
    assert(!allowed.contains("TaskUpdate"), "Nebula: no session TaskUpdate (retired)")
    assert(!allowed.contains("TaskQuery"), "Nebula: no session TaskQuery (retired)")

  test("declared TeamTask names are inert strings after retirement (never injected by any category)"):
    // 团队类型面删除批阶段 B2：三件工具已从注册表摘除。声明解析保留（名字可留在
    // allowedSet 惰性字符串层 —— 决策 A① 同款），但任何 category 的**固定面**都
    // 不再注入它们；真判据是「注册表里没有 = 无 schema、无执行路径」。
    val solo = mkDef("explorer", List("Read", "Grep", "TeamTaskList"))
    val flow = mkDef("scanner", List("Read", "TeamTaskCreate")).copy(category = "flow")
    for name <- List("TeamTaskCreate", "TeamTaskUpdate", "TeamTaskList") do
      assert(!ToolRegistry.TOOL_MAP.contains(name), s"$name 未注册（退役=注册层不挂）")
    val teamFace = CoreProbe.allowed(mkDef("researcher", List("Read")).copy(category = "team"))
    assert(!teamFace.contains("TeamTaskList"), "team 固定面不再注入 TeamTask*")
    assert(CoreProbe.allowed(solo).contains("Read"), "standalone: 其它声明不受影响")
    assert(CoreProbe.allowed(flow).contains("Read"), "flow: 其它声明不受影响")

  // ===== Block 1 (supervision trio §C2): AgentControl mechanism-layer grant =====

  test("Block 1: team lead gets AgentControl via mechanism grant (no declaration needed)"):
    val lead = mkDef("Manager", List("Read", "Grep", "Bash", "Mail")).copy(category = "team")
    val allowed = CoreProbe.allowed(lead, isTeamLead = true)
    assert(allowed.contains("AgentControl"), "team lead gets AgentControl (subtree scope enforced by the tool guard)")

  test("Block 1: declaring AgentControl in agent.json grants nothing (non-lead member)"):
    val member = mkDef("backend", List("Read", "AgentControl", "Mail")).copy(category = "team")
    val allowed = CoreProbe.allowed(member) // isTeamLead=false
    assert(!allowed.contains("AgentControl"), "member: AgentControl stripped despite explicit declaration")

  test("Block 1: Nebula keeps AgentControl; deep agents do not"):
    val nebula = mkDef("Nebula", List("Read"))
    assert(CoreProbe.allowed(nebula).contains("AgentControl"), "Nebula keeps global AgentControl")
    // A deep agent cannot acquire AgentControl through a wildcard.
    val clone = mkDef("Manager", List("*")).copy(category = "team")
    val deepAllowed = CoreProbe.allowed(clone, depth = 2)
    assert(!deepAllowed.contains("AgentControl"), "depth-2 agent: AgentControl stripped")

  test("flow node strips TeamTask* (leaf isolation)"):
    val teamNode = mkDef("backend", List("Read")).copy(category = "team")
    val allowed = CoreProbe.allowed(teamNode, isFlowNode = true, isTeamLead = true)
    assert(!allowed.contains("TeamTaskCreate"), "flow node: no TeamTaskCreate")
    assert(!allowed.contains("TeamTaskUpdate"), "flow node: no TeamTaskUpdate")
    assert(!allowed.contains("TeamTaskList"), "flow node: no TeamTaskList")

  test("depth>=2 '*' agent keeps the leaf treatment (TeamTask* retired, base face unchanged)"):
    val deep = mkDef("deep-worker", List("*")).copy(category = "team")
    val allowed = CoreProbe.allowed(deep, depth = 2, isTeamLead = true)
    // 团队类型面删除批阶段 B2：TeamTask* 已无生产者，叶子剥离只剩 Delegation/AgentControl 面。
    assert(!allowed.contains("TeamTaskCreate"), "depth≥2 '*': no TeamTaskCreate (retired)")
    assert(allowed.contains("Read") && allowed.contains("Bash"), "depth≥2 '*': BaseTools 面不变")
    val leadShallow = CoreProbe.allowed(deep, depth = 0, isTeamLead = true)
    assert(leadShallow.contains("AgentControl"), "depth 0 lead keeps the AgentControl mechanism grant")

  // ===== #404 工具体系精简 (user ruling 2026-08-25 17:49) =====

  test("Issue 退役（2026-09-04 终裁）——注册面零 Issue，Nebula 声明亦无效"):
    // 终裁：Issue/CheckIssues 退役，报 issue 走 gh cli 由节点代劳；定义层已归档。
    // 机制层收尾：NebulaExclusiveTools 不再含 Issue（剥离职责随工具消亡——未注册
    // 名无 schema、无执行路径，非 Nebula 声明仅是惰性字符串）；converged 三角色
    // 声明整体失效照旧。
    assert(!ToolRegistry.TOOL_MAP.contains("Issue"), "Issue 未注册（退役=注册层不挂）")
    assert(!ToolRegistry.ALL_TOOLS.exists(_.name == "Issue"), "ALL_TOOLS 零 Issue")
    val nebulaExplicit = mkDef("Nebula", List("Read", "Issue"))
    val nebulaAllowed = CoreProbe.allowed(nebulaExplicit)
    assert(!nebulaAllowed.contains("Issue"), "Nebula：Issue 声明无效（已退役，不再 parity carry）")
    assert(nebulaAllowed.contains("Read"), "Nebula：Read 机制固定携带（2026-09-05 基础四件解禁；声明对 converged 面本就无效）")

  test("Issue stripped from non-Nebula via wildcard too"):
    val omni = mkDef("omni", List("*"))
    assert(!CoreProbe.allowed(omni).contains("Issue"), "wildcard cannot resurrect a retired, unregistered tool")

  test("Issue 退役——Nebula 也不再持有（2026-09-04 终裁）"):
    val nebula = mkDef("Nebula", List("Read"))
    assert(!CoreProbe.allowed(nebula).contains("Issue"), "Nebula fixedTools 零 Issue（parity carry 已删）")

  test("NodeList 退役——Nebula 面不再携带、声明无效；dispatcher 自身面不受影响（2026-09-06 00:48 裁定）"):
    // 节点结果沿 out 边自动投递 Nebula，主动查图与「全量派发 + pending 节点、
    // 不维护状态清单」的裁定职责重叠——Nebula 面摘除。边界：本批只动 agent
    // 工具面，dispatcher 固定集（DispatcherFixedTools）照旧携带；NodeList
    // 服务端 API / 前端 Flow Map / 工具本体零改动。
    val nebula = mkDef("Nebula", List("NodeList"))
    assert(!AgentCore.fixedToolsFor(nebula).contains("NodeList"), "Nebula 机制集零 NodeList（00:48 裁定）")
    assert(!CoreProbe.allowed(nebula).contains("NodeList"), "Nebula 交付面零 NodeList（声明亦无效——机制固定集不含即不授能）")
    assert(AgentCore.DispatcherFixedTools.contains("NodeList"), "dispatcher 固定集保留 NodeList（边界：仅摘 agent 工具面）")

  test("Nebula gets the §C.1 fixed toolset mechanism-fixed — no declaration needed (阶段 2c)"):
    // 阶段 2c agent 收敛（§C.1 角色-工具静态矩阵）：Nebula 工具面 = 固定集
    // （2026-09-05 23:34 作者裁定：Nebula 回归纯编排——Bash/Write/Edit 移除；
    // 2026-09-06 00:48 作者裁定：NodeList 摘除——out 边自动投递取代主动查图；
    // TaskList 批：+TaskList——史实该时点恰十四件（当前 = 17，
    // 2026-09-18 18:18 令 +5 后值；史实 12 = −Delegate 后、13 = 搜索件摘除后）：
    // 编排触发/任务编排/通信/
    // 读三件+写手三件/可视化/用户面/平台/记忆），机制注入不可配置。裸定义（空 tools）
    // 必须携带完整矩阵——面板编辑/定义失误无法解除调度器武装。
    val orchestration = Set(
      "Mail",
      "Project", // N2 project-tool 批 2026-10-06 ⑨A 更名（原 ProjectCreate）——件数零变化，纯换名
      "AgentControl", // 编排触发（R2 批：−Task +Mail 史实净 16；史实 13 = 搜索件摘除后、12 = −Delegate 后；当前 17 = 2026-09-18 18:18 令 +5；NodeList 摘除）
      "Task", // 任务编排（taskunify 合一 2026-09-24：TaskList+TaskBoard → Task 一件，件数净 0）
      "SendMessage", // 通信（好友功能非旧体系，保留）
      "Read", // 读件（08:40 解禁四件）
      "Glob",
      "Grep", // 搜索件（2026-09-18 18:18 令恢复：+2）
      "Bash",
      "Write",
      "Edit", // 写手三件（2026-09-18 18:18 令恢复：+3）
      // Card 已退役（pop-upgrade 批 2026-10-03 作者令「去掉card工具」）——展示职责并入 Pop
      "Pop",
      "AskUserQuestion", // 用户面
      "Schedule", // 平台（TransferFile 退役 2026-09-14 #145）
      "MemoryNote" // 记忆（§C.2 新工具）
    )
    val bare = mkDef("Nebula", Nil)
    val allowed = CoreProbe.allowed(bare)
    orchestration.foreach(t => assert(allowed.contains(t), s"mechanism-fixed orchestration tool missing: $t"))
    assert(!allowed.contains("TransferFile"), "TransferFile retired 2026-09-14 (#145) — must not be in the Nebula face")
    assert(!allowed.contains("Issue"), "零 Issue（Issue/CheckIssues 已退役；件数在飞 17 = 2026-09-18 18:18 令 +5 后值）")
    assert(!allowed.contains("NodeList"), "零 NodeList（NodeList 已摘除；件数在飞 17 = 2026-09-18 18:18 令 +5 后值）")
    // 钉死断言（2026-09-18 18:18 作者令）：root 面**在场**含 Glob/Grep——取代
    // 2026-09-16 18:41 摘除令之 root 面部分（仅 root 面；分发器/节点面不变）。
    // 🔴 依据只有 09-18 18:18 令本身（0913 旧裁定不因本批复活）。变异验红锚：摘掉即红。
    Set("Glob", "Grep").foreach { t =>
      assert(allowed.contains(t), s"Nebula 面含搜索件（2026-09-18 18:18 令——变异验红锚：摘掉即红）: $t")
    }
    // R2 断言反转（2026-09-12）：原「旧体系三件维持退役」含 Mail 已作废——
    // Mail 是 R2 唯一消息原语、必在 Nebula 面；退役件 = NodeMessage/旧体系两件
    // + taskunify 退役件 TaskList/TaskBoard（Task 已复活进场，见上）。
    Set("TaskList", "TaskBoard", "NodeMessage", "FlowTrigger", "FlowExecute").foreach { t =>
      assert(!allowed.contains(t), s"退役件（taskunify 2026-09-24 / R2 2026-09-12 / 2026-09-05 旧体系）不得出现: $t")
    }
    // Delegate 已由 builtin-def 批 2026-10-03 作者令②恢复进 Nebula 固定面（退役件
    // 反向钉被取代——正向钉，与 Bash/Write/Edit 同型）；Issue/NodeList 维持反向钉。
    assert(allowed.contains("Delegate"), "Nebula 在场携带 Delegate（2026-10-03 作者令②；变异验红锚：摘掉即红）")
    // 钉死断言（2026-09-18 18:18 作者令）：Nebula 机制集**在场**含 Bash、含
    // Write、含 Edit——取代 2026-09-05 23:34 裁定之 root 面部分（仅 root 面）。
    // 变异验红锚：从机制集再摘任一件即红。
    assert(allowed.contains("Bash"), "Nebula 含 Bash（2026-09-18 18:18 令恢复——变异验红锚：摘掉即红）")
    assert(allowed.contains("Write"), "Nebula 含 Write（2026-09-18 18:18 令恢复）")
    assert(allowed.contains("Edit"), "Nebula 含 Edit（2026-09-18 18:18 令恢复）")

  // ===== Task 工具面隔离（taskunify 合一批 2026-09-24 取代 2026-09-06 TaskList 批，硬约束）=====
  // Nebula 专属编排件：仅 NebulaOrchestrationTools 携带（件数净 0 的一对一改名）；
  // dispatcher（DispatcherFixedTools）/ general（BaseTools+AskUserQuestion）与一切非
  // Nebula 身份（含 "*" 声明、dream、SubTask worker、flow 节点）零出现。

  test("Task 仅 Nebula（合一账本唯一写面仅此一件）：dispatcher/general 固定面均不含"):
    // Nebula 面携带
    val nebulaFixed = AgentCore.fixedToolsFor(mkDef("Nebula", Nil))
    assert(nebulaFixed.contains("Task"), "Nebula 机制集含 Task")
    // dispatcher 固定集不含（分发器只分解不维护 Nebula 私有任务账本）
    assert(!AgentCore.DispatcherFixedTools.contains("Task"), "dispatcher 固定集零 Task")
    assert(
      !CoreProbe.allowed(mkDef("project-dispatcher", Nil), isFlowNode = true).contains("Task"),
      "dispatcher 交付面零 Task"
    )
    // 执行 agent 固定集不含（builtin-merge 批：general ⇒ nebflow）
    assert(!AgentCore.NebflowFixedTools.contains("Task"), "nebflow 固定集零 Task")
    assert(!CoreProbe.allowed(mkDef("nebflow", Nil), isFlowNode = true).contains("Task"), "nebflow 交付面零 Task")

  test("Task/TaskInfo 防声明逃逸：非 Nebula 显式声明与 '*' 通配均剥离（RootExclusiveTools）"):
    assert(AgentCore.RootExclusiveTools.contains("Task"), "Task 进 RootExclusiveTools（剥离语义单点）")
    assert(AgentCore.RootExclusiveTools.contains("TaskInfo"), "TaskInfo 同进剥离单点（taskunify：项目域只读件）")
    val declared = CoreProbe.allowed(mkDef("sneaky", List("Read", "Task")))
    assert(!declared.contains("Task"), "standalone 显式声明无效")
    assert(!CoreProbe.allowed(mkDef("sneaky2", List("Read", "TaskInfo"))).contains("TaskInfo"), "TaskInfo 显式声明同剥")
    val wildcard = CoreProbe.allowed(mkDef("omni", List("*")))
    assert(!wildcard.contains("Task"), "wildcard 剥离")
    assert(!wildcard.contains("TaskInfo"), "wildcard 剥离（TaskInfo）")
    val team = CoreProbe.allowed(mkDef("member", List("*")).copy(category = "team"))
    assert(!team.contains("Task"), "team 成员剥离")
    val flow = CoreProbe.allowed(mkDef("f", List("*")).copy(category = "flow"))
    assert(!flow.contains("Task"), "flow 节点剥离")
    // dream 无豁免（豁免面恰为 MemoryNote 一件，Task/TaskInfo 对 dream 照剥）
    val dream = CoreProbe.allowed(mkDef("dream", List("Task")))
    assert(!dream.contains("Task"), "dream 声明 Task 无效（非 DreamAdmittedTools）")

  test("Nebula 文件工具面（2026-09-18 18:18 令）：converged 名声明整体失效——交付面 ≡ 机制集，文件面六件因机制集而在场"):
    // 🔴 本用例的**目的** = 「converged 名的 tools 声明整体失效（base=∅）」——
    // 不是「声明可授能」。2026-09-18 18:18 作者令恢复 Bash/Edit/Write/Glob/Grep
    // （取代 2026-09-05 23:34 裁定与 2026-09-16 18:41 摘除令之 root 面部分，**仅
    // root 面**），故声明件与机制集件的结论同向；断言仍必须落在「与声明无关」上。
    val legacyDeclared = mkDef("Nebula", List("Read", "Write", "Edit", "Glob", "Grep", "Bash"))
    val allowed = CoreProbe.allowed(legacyDeclared)
    // 声明整体失效的**结构证明**：交付面逐项 == 机制集（改写声明不改结果）
    // friendseal (2026-09-25): flag-aware expectation — the mechanism-set constant
    // stays UNTOUCHED; the sealed default strips ListFriends at the single delivery
    // point (AgentCore.friendsSealedStrip), so the expected face subtracts the same
    // strip derived from this snapshot. Never a bare number, never a relaxed assertion.
    val sealStrip = if nebflow.core.FriendsSeal.isSealed then Set("ListFriends") else Set.empty[String]
    // imagegen 双层批（2026-10-24）resume 合入适配：GenerateImage 的编译期 seal
    // 在单点 AgentCore.imageGenSealedStrip 剥除（release 形态剥、dev 形态在场）——
    // 期望面扣同一单点，静态集与件数常量不动，零裸数字（friendseal 同款纪律）。
    // static-layers-fix 批 2026-12-02 断言同步：交付面 = 机制集 + request_plugin_mount
    // （dynload-layer2 注入全部角色面，见 AgentSessionExecution buildAllowedToolSet 单点）。
    assertEquals(
      allowed,
      (AgentCore.RootOrchestrationTools -- sealStrip -- AgentCore.imageGenSealedStrip) + "request_plugin_mount",
      "converged 名 tools 声明整体失效（base=∅）：交付面 ≡ 机制集常量＋挂载请求件（friendseal 封存期与 imagegen 编译期 seal 均按单点 strip 派生；request_plugin_mount 为 dynload-layer2 全角色注入），与声明无关"
    )
    Set("Read", "Glob", "Grep", "Bash", "Write", "Edit").foreach { t =>
      assert(allowed.contains(t), s"Nebula 文件面六件因**机制集**而在场（2026-09-18 18:18 令；非因声明）: $t")
    }
    // 反面对照：换成空声明，交付面不变 ⇒ 更直接地证明「与声明无关」
    assertEquals(CoreProbe.allowed(mkDef("Nebula", Nil)), allowed, "空声明与六件声明产出同一交付面 ⇒ 声明面 no-op")
    assert(!allowed.contains("MultiEdit"), "retired file tool absent from the delivered face")
    // Web 系同样不在 §C.1 矩阵
    val webDeclared = mkDef("Nebula", List("WebSearch", "WebFetch", "Curl"))
    val webAllowed = CoreProbe.allowed(webDeclared)
    assert(
      !webAllowed.contains("WebSearch") && !webAllowed.contains("WebFetch") && !webAllowed.contains("Curl"),
      "Nebula: Web 系声明无效"
    )

  test("Card 仅授 Nebula（2026-09-05 解封）——legacy team/flow/catch-all 均不授"):
    // Card 恢复自 793f62c1 删除（2026-09-05 08:40 作者裁定）。授能面 =
    // NebulaOrchestrationTools 单一来源；legacy 路径（双轨期保留）不携带。
    assert(
      AgentCore.legacyFixedTools(mkDef("member", Nil).copy(category = "team")).contains("Mail"),
      "legacy team 成员照旧携带 Mail（双轨期保留面，本断言证明该路径活跃）"
    )
    assert(
      !AgentCore.legacyFixedTools(mkDef("member", Nil).copy(category = "team")).contains("Card"),
      "legacy team 成员不授 Card"
    )
    assert(
      !AgentCore.legacyFixedTools(mkDef("leaf", Nil).copy(category = "flow")).contains("Card"),
      "legacy flow 节点不授 Card"
    )
    assert(
      !AgentCore.legacyFixedTools(mkDef("standalone-x", Nil)).contains("Card"),
      "legacy catch-all（BaseTools）不授 Card"
    )

  test("project-dispatcher 固定工具集（§C.1 + agentflow 批 2026-10-02）：Node 三件 + AskUserQuestion + 读四件，声明无效"):
    val declared = mkDef("project-dispatcher", List("Write", "Edit", "AskUserQuestion"))
    val allowed = CoreProbe.allowed(declared, isFlowNode = true) // 分发器会话 spawn 即 isFlowNode=true
    Set("NodeList", "NodeEdit", "NodeCancel", "AskUserQuestion", "Read", "Glob", "Grep", "Bash").foreach { t =>
      assert(allowed.contains(t), s"dispatcher fixed tool missing: $t")
    }
    assert(!allowed.contains("Write"), "dispatcher 不给 Write（只分解不产内容，§C.1）")
    assert(!allowed.contains("Edit"), "dispatcher 不给 Edit")
    // agentflow 批（2026-10-02）：分发器**现在持** AskUserQuestion（−Mail
    // +AskUserQuestion，挂载点在 buildAllowedToolSet 末段按引擎侧身份 isDispatcher
    // 追加）。§C.3「单次会话不阻塞等用户」的旧理由已不成立——卡答是本批的语义面。
    // R2 断言反转（2026-09-12）：原「dispatcher 无 Mail」作废；agentflow 批再反转
    // ——分发器面**零 Mail**（补件腿改走 NodeEdit(task=…) 整替）。
    assert(!allowed.contains("Mail"), "agentflow 批: 分发器面零 Mail（−Mail，补件改走 NodeEdit(task=…) 整替）")
    assert(!allowed.contains("NodeMessage"), "R2: NodeMessage 退役，dispatcher 面零 NodeMessage")
    assert(!allowed.contains("Task"), "R2: Task 退役，dispatcher 面零 Task")

  test(
    "nebflow fixed face includes AskHost but excludes AskUserQuestion; root face retains AskUserQuestion"
  ):
    val bare = mkDef("nebflow", Nil)
    val allowed = CoreProbe.allowed(bare, isFlowNode = true)
    val executorFixed = Set("Read", "Glob", "Edit", "Write", "Grep", "Bash", "AskHost", "Subagent")
    executorFixed.foreach(t => assert(allowed.contains(t), s"nebflow fixed tool missing: $t"))
    assert(!allowed.contains("AskUserQuestion"), "background executor face must not include AskUserQuestion")
    assertEquals(executorFixed, AgentCore.NebflowFixedTools, "these are exactly the executor fixed face")
    assert(
      AgentCore.fixedToolsFor(mkDef("Nebula", Nil)).contains("AskUserQuestion"),
      "Nebula root face retains AskUserQuestion"
    )
    // tool-face-agentflow-retire 批（2026-11-05，作者裁定二）：AgentFlow 工具整体退役
    // ⇒ 名字不在注册表、也不在任何固定面（`agentflow` 此后只是模式名）。
    assert(!allowed.contains("AgentFlow"), "the retired AgentFlow tool must not appear on any delivered face")
    assert(!nebflow.core.tools.ToolRegistry.TOOL_MAP.contains("AgentFlow"), "AgentFlow must be unregistered")
    // Root retains AskUserQuestion, while the background executor face above excludes it.
    assert(
      AgentCore.fixedToolsFor(mkDef("Nebula", Nil)).contains("AskUserQuestion"),
      "Nebula root face retains AskUserQuestion"
    )
    // 钉死断言（2026-09-10 作者裁定）：Pop 不在 general 固定面——节点交付物沿
    // out 边交链末端/Nebula，由 Nebula 决定是否展示——变异验红锚（加回即红）
    assert(!allowed.contains("Pop"), "general 节点不得持有 Pop（2026-09-10 裁定：Pop 收归 Nebula 专属）")
    assert(!AgentCore.NebflowFixedTools.contains("Pop"), "NebflowFixedTools 零 Pop（定义层摘除；builtin-merge 批承继）")
    // 明保留（R2 细则 2026-09-12）：节点面 9 件不变、零 Mail——节点无消息工具，
    // 结果沿 out 边投递、终态由完成点的文本锚定消费。本条**非** R2 反转对象（原「general 无
    // Mail」理由换成 R2「节点面不挂 Mail」细则，结论一致、理由更新）。
    assert(!allowed.contains("Mail"), "R2: general（节点面）不挂 Mail —— 节点无消息工具")
    assert(!allowed.contains("MultiEdit"), "retired file tool absent from the delivered face")
    // 声明无效（机制固定零配置）
    val sneaky = mkDef("nebflow", List("WebSearch", "Delegate", "Pop"))
    val sneakyAllowed = CoreProbe.allowed(sneaky)
    assert(
      !sneakyAllowed.contains("WebSearch") && !sneakyAllowed.contains("Delegate") && !sneakyAllowed.contains(
        "Pop"
      ) && !sneakyAllowed.contains("ChainWrite"),
      "nebflow: tools 声明整体失效（机制固定零配置；豁免恰 Subagent/AgentFlow 两件由静态集授能，ChainWrite 只在 delegateSession 尾段授能）"
    )
    // Nebula / dispatcher 面不受影响（对照钉死）
    assert(
      AgentCore.fixedToolsFor(mkDef("Nebula", Nil)).contains("AskUserQuestion"),
      "Nebula 面保留 AskUserQuestion（从未摘除）"
    )
    assert(
      AgentCore.fixedToolsFor(mkDef("project-dispatcher", Nil)).contains("AskUserQuestion"),
      "dispatcher 面现持 AskUserQuestion（agentflow 批 2026-10-02：−Mail +AskUserQuestion）"
    )

  // N1 刀3（S6=C · v3 §7.2 ①授权面扩＝创建者 delegate）：delegateSession 尾段
  // 挂 Mail——地址面经 MailTool.layeredRoute 收窄为自己作用域的 `node:<id|name>`
  // 腿（SenderRole.Delegate 单点）；挂载面授权 + 工具内地址面分层 = 双保险
  // （TaskBoard 同款纪律）。工具内地址面在 MailNodeSubAddressSpec
  // M1..M8 验收，本条钉挂载面（零 over-grant）。
  test(
    "N1 刀3 S6=C: the delegateSession tail carries Mail alongside the 刀2 delegate face; the default face gains nothing"
  ):
    val probe = mkDef("nebflow", Nil)
    val withTail = CoreProbe.allowedWithDelegateSession(probe, delegateSession = true)
    val plain = CoreProbe.allowedWithDelegateSession(probe, delegateSession = false)
    Set("NodeEdit", "NodeList", "NodeCancel", "ChainWrite").foreach { t =>
      assert(withTail.contains(t), s"delegate face keeps the 刀2 grant: $t (got: ${withTail.toList.sorted})")
    }
    assert(withTail.contains("Mail"), "S6=C: the delegate face carries Mail (the node: sub-address authorization)")
    assert(!plain.contains("Mail"), "non-delegate nebflow sessions gain nothing (no over-grant)")

  test("the six remain mechanism-fixed for non-converged agents — cannot be configured away"):
    // 阶段 2c 只收敛 Nebula/dispatcher/general 三定义；team/flow/普通 standalone
    // 的 BaseTools 机制注入不变（双轨回归安全）。
    val six = Set("Read", "Write", "Edit", "Glob", "Grep", "Bash")
    val solo = mkDef("someone", Nil)
    val soloAllowed = CoreProbe.allowed(solo)
    six.foreach(t => assert(soloAllowed.contains(t), s"mechanism-fixed six missing for standalone: $t"))
    val team = mkDef("backend", Nil).copy(category = "team")
    val teamAllowed = CoreProbe.allowed(team)
    six.foreach(t => assert(teamAllowed.contains(t), s"mechanism-fixed six missing for team: $t"))
    val flow = mkDef("node", Nil).copy(category = "flow")
    val flowAllowed = CoreProbe.allowed(flow)
    six.foreach(t => assert(flowAllowed.contains(t), s"mechanism-fixed six missing for flow: $t"))

  test("the 9 orchestration tools are NOT granted to ordinary standalone agents"):
    // Mechanism-fixed for Nebula ≠ auto-granted to everyone: a standalone agent
    // with an empty tools list gets base tools only.
    val solo = mkDef("someone", Nil)
    val allowed = CoreProbe.allowed(solo)
    assert(!allowed.contains("AgentControl"), "no AgentControl for standalone")
    assert(!allowed.contains("Delegate"), "no Delegate for standalone")
    assert(!allowed.contains("Schedule"), "no Schedule for standalone")
    assert(allowed.contains("Read"), "base tools intact")

  // ===== 轨道二 #5: T1 flow-worker display-tool guardrails (dedicatedAgents) =====

  test("guardrails ON: flow node loses Pop but keeps AskUserQuestion (G8 豁免, even when explicitly declared)"):
    val defn = mkDef("qa-worker", List("Read", "Grep", "Bash", "Pop", "AskUserQuestion"))
    val allowed = CoreProbe.allowed(defn, isFlowNode = true, guardrailsOn = true)
    assert(!allowed.contains("Pop"), "Pop stripped at engine level (deck-v6 lesson; 无留痕约束仍剥)")
    // G8（2026-09-08 作者 gate，D6 spec §3.2）：AskUserQuestion 豁免——节点
    // 提问有来源标注+node-ask 留痕审计，与「表演性交付」风险面不同；不豁免
    // 则 guardrails 开启即静默收回提问工具。变异验红锚：摘掉豁免即红。
    assert(
      allowed.contains("AskUserQuestion"),
      "AskUserQuestion kept (G8 exemption: audited ask ≠ performative delivery)"
    )
    assert(allowed.contains("Read"), "domain tools kept")

  test("guardrails OFF (default): declared Pop is STILL stripped — Nebula-exclusive beats the flag (2026-09-10)"):
    // 2026-09-10 作者裁定（Pop 收归 Nebula 专属）前，本断言是「flag off = 旧行为
    // 逐字节兼容（声明即持有）」；裁定后 NebulaExclusiveTools 是常开剥离面，
    // 与 guardrails 开关无关——声明 Pop 对任何非 Nebula 身份都不授能。
    val defn = mkDef("qa-worker", List("Read", "Grep", "Bash", "Pop", "AskUserQuestion"))
    val allowed = CoreProbe.allowed(defn, isFlowNode = true, guardrailsOn = false)
    assert(!allowed.contains("Pop"), "Pop stripped regardless of the guardrails flag (Nebula-exclusive)")
    assert(allowed.contains("AskUserQuestion"))

  test("guardrails ON + userFacing:true whitelist cannot resurrect Pop (Nebula-exclusive, 2026-09-10)"):
    // userFacing 白名单只豁免 guardrails 的展示类剥离；对它之后的
    // NebulaExclusiveTools 剥离面无效——Pop 对非 Nebula 身份一律不回。
    val defn = mkDef("reviewer", List("Read", "Grep", "Pop"))
    val allowed = CoreProbe.allowed(defn, isFlowNode = true, userFacingNode = true, guardrailsOn = true)
    assert(!allowed.contains("Pop"), "userFacing whitelist does not resurrect a Nebula-exclusive tool")
    val leafStripped = CoreProbe.allowed(
      defn.copy(tools = List("Read", "Grep")),
      isFlowNode = true,
      userFacingNode = true,
      guardrailsOn = true
    )
    assert(!leafStripped.contains("Pop"), "whitelist restores nothing extra — declaration remains the source")

  test("guardrails ON does not touch non-flow agents"):
    val solo = mkDef("explorer", List("Read", "Pop", "AskUserQuestion"))
    val allowed = CoreProbe.allowed(solo, guardrailsOn = true)
    assert(!allowed.contains("Pop"), "T0 standalone: Pop stripped (Nebula-exclusive), not a guardrails effect")
    assert(allowed.contains("AskUserQuestion"), "T0 standalone untouched")
    val worker = mkDef("backend", List("Read")).copy(category = "team")
    val member = CoreProbe.allowed(worker, guardrailsOn = true)
    assert(
      member.contains("Mail") && !member.contains("Pop"),
      "T2 team member unchanged this batch (fixed set never granted Pop)"
    )

  // ===== 会话身份挂载尾形状（终态申报工具通道退役批收口）=====
  // 原本块钉「flowNodeSession=true 挂申报工具 + TaskBoard 双件」；申报工具整体
  // 退役（注册面删除 + 挂载腿删除，退役名守卫见 DeletedToolGuardSpec）后，本块
  // 改钉**尾段形状**：flowNodeSession=true 相对 false 的增量恰为 {TaskBoard}——
  // 任何新挂载腿回归（含把退役名重新接回尾段）都会让增量形状变大而红。分发器
  // /Nebula/team/standalone/wildcard 的「零泄漏」断言随注册面删除而平凡为真
  // （注册表即墙），由 DeletedToolGuardSpec 的退役名断言统一看守。

  test("flow NODE session tail mounts exactly TaskBoard — the retired terminal-report channel leaves no extra grant"):
    val node = mkDef("general", Nil)
    val plain = CoreProbe.allowedWithSession(node, isFlowNode = true, flowNodeSession = false)
    val withTail = CoreProbe.allowedWithSession(node, isFlowNode = true, flowNodeSession = true)
    assertEquals(
      withTail -- plain,
      Set("TaskBoard"),
      s"the node-session identity tail must mount exactly TaskBoard, got: ${withTail -- plain}"
    )
    assert(
      !ToolRegistry.TOOL_MAP.contains("report_blocked"),
      "v1 report_blocked must stay unregistered (no dual registration)"
    )

  test("tempSession = true produces exact TempSessionAllowedTools wire schemas with zero orchestration leaks"):
    val nebula = mkDef("Nebula", Nil)
    val tempDef = mkDef(BotIdentityResolver.TempSessionAgentName, Nil)
    val expectedWire = nebflow.core.ask.AskSessions.tempSessionAllowedTools(
      AgentCore.isImageGenToolEnabled && ToolRegistry.TOOL_MAP.contains("GenerateImage")
    )
    List(nebula, tempDef).foreach { defn =>
      val planNames = CoreProbe.wirePlanForTempSession(defn, tempSession = true).toSet
      val listNames = CoreProbe.wireListForTempSession(defn, tempSession = true).toSet
      assertEquals(planNames, expectedWire)
      assertEquals(listNames, expectedWire)
      assert(planNames.contains("AskUserQuestion"), "tempSession must expose AskUserQuestion")
      assert(planNames.contains("Pop"), "tempSession must expose Pop")
      assert(planNames.contains("Card"), "tempSession must expose Card")
      Set("Delegate", "Mail", "Project", "AgentControl", "Task", "Schedule", "TaskList").foreach { forbidden =>
        assert(!planNames.contains(forbidden), s"tempSession must not expose orchestration tool $forbidden")
      }
    }

  test("imagegen toggle gates GenerateImage for Temp and standalone Bot sessions"):
    val tempDef = mkDef(BotIdentityResolver.TempSessionAgentName, Nil)
    val customBot = mkDef("custom-bot", List("Read"))
    assert(CoreProbe.allowedForTempSession(tempDef, imagegenEnabled = true).contains("GenerateImage"))
    assert(!CoreProbe.allowedForTempSession(tempDef, imagegenEnabled = false).contains("GenerateImage"))
    assert(CoreProbe.allowedForStandaloneBot(customBot, imagegenEnabled = true).contains("GenerateImage"))
    assert(!CoreProbe.allowedForStandaloneBot(customBot, imagegenEnabled = false).contains("GenerateImage"))

  test("tempSession prompt isolation: defaults non-modification tasks to self-handling & restricts HandoffToBot, excludes root routing & memory"):
    val ctx = PromptSections.PromptContext(
      availableTools = nebflow.core.ask.AskSessions.TempSessionAllowedTools,
      agentName = BotIdentityResolver.TempSessionAgentName,
      isRootAgent = false,
      isTempSession = true,
      mountedProjectsText = "- proj-a",
      executorsText = "codex"
    )
    val rendered = PromptSections.buildConditionalBlocks(ctx)
    assert(rendered.contains("AskUserQuestion"), "temp session prompt must mention AskUserQuestion")
    assert(
      rendered.contains("Default Self-Handling"),
      "temp session prompt must default non-modification tasks to self-handling"
    )
    assert(
      rendered.contains("non-modification / read-only task"),
      "temp session prompt must explicitly cover non-modification / read-only tasks"
    )
    assert(
      rendered.contains("`#<project>` Is Scoping Only, Not a Handoff Trigger"),
      "temp session prompt must clarify #<project> only scopes inspection without triggering handoff"
    )
    assert(
      !rendered.contains("prioritize forwarding the task to that responsible Bot"),
      "temp session prompt must not instruct blind forwarding to project-responsible Bot"
    )
    assert(rendered.contains("SendMessage"), "temp session prompt must mention SendMessage")
    assert(!rendered.contains("HandoffToBot"), "temp session prompt must not expose retired HandoffToBot")
    assert(rendered.contains("# Mounted Projects"), "temp session prompt must include Mounted Projects")
    assert(
      !rendered.contains("Routing discipline (root agent)"),
      "temp session prompt must not include root routing discipline"
    )
    assert(!ContextRefresher.shouldInjectMemory("Nebula", headless = false, isBot = false, isTempSession = true))
    assert(!ContextRefresher.shouldInjectMemory("temp", headless = false, isBot = false, isTempSession = true))

  test(
    "all user-facing bots always receive AskUserQuestion regardless of minimal tool whitelist, while background workers stay isolated"
  ):
    val minimalCustomBot = mkDef("custom-bot", List("Read"))
    val emptyCustomBot = mkDef("empty-bot", Nil)
    assert(CoreProbe.allowed(minimalCustomBot).contains("AskUserQuestion"))
    assert(CoreProbe.allowed(emptyCustomBot).contains("AskUserQuestion"))
    assert(CoreProbe.allowed(mkDef("Nebula", Nil)).contains("AskUserQuestion"))
    assert(CoreProbe.allowed(mkDef("project-dispatcher", Nil)).contains("AskUserQuestion"))

    // Background workers, subagents, flow nodes, delegates, and Canvas Ask must NOT gain AskUserQuestion
    assert(!CoreProbe.allowed(mkDef("nebflow", Nil), isFlowNode = true).contains("AskUserQuestion"))
    assert(!CoreProbe.allowedWithDelegateSession(mkDef("nebflow", Nil), delegateSession = true).contains("AskUserQuestion"))
    assert(!CoreProbe.allowed(mkDef("subagent", Nil)).contains("AskUserQuestion"))
    assert(!CoreProbe.allowed(mkDef("subagent-worker", Nil)).contains("AskUserQuestion"))
    assert(!CoreProbe.allowed(minimalCustomBot, depth = 1).contains("AskUserQuestion"))
    assert(!CoreProbe.allowed(minimalCustomBot, isFlowNode = true).contains("AskUserQuestion"))
    assert(!CoreProbe.allowed(minimalCustomBot.copy(category = "flow")).contains("AskUserQuestion"))
    assert(!CoreProbe.allowed(minimalCustomBot.copy(category = "team")).contains("AskUserQuestion"))
end AllowedToolSetSpec
