package nebflow.agent

import cats.effect.unsafe.implicits.global
import munit.CatsEffectSuite
import nebflow.actor.AgentDef

/**
 * agentdef-tidy 批（2026-09-11）安全回归：**收敛名无视 agent.json `category`**。
 *
 * 后门形态（批前结构开放，今天无人走）：给任一 keeper（全局层
 * `agents/<name>/agent.json`，name ∈ [[AgentCore.ConvergedAgentNames]]）写
 * `"category":"team"` 后，per-turn 重载路径（ContextRefresher.loadCurrentDef →
 * AgentLibrary.get → loadFromDir）会把它带进两处消费者：
 *   ① 工具面 —— AgentCore.fixedToolsFor 首分支 `case "team" | "flow" =>
 *      legacyFixedTools` ⇒ Mail / SubTask / TeamTask 三件；
 *   ② 身份段 —— PromptContext.agentCategory（AgentCore.scala:730）⇒
 *      PromptSections order-395 段的 `agentCategory == "team"` 分支
 *      ⇒ team 成员身份块。
 *
 * 本 spec 对**两处消费者**各自断言，并另加非收敛面逐字节 parity 对照
 * （team / flow / legacy standalone 的推断、工具面、身份段零变化）。
 *
 * 锚点均为符号名（行号会随 main 前移漂移）：`AgentLibrary.loadFromDir`、
 * `AgentCore.fixedToolsFor` / `.legacyFixedTools` / `.ConvergedAgentNames`、
 * `PromptSections.all`（order 395）。
 */
class AgentDefCategoryBackdoorSpec extends CatsEffectSuite:

  /** 收敛名 → 机制固定集（**只引 AgentCore 常量**，零裸清单 / 零裸数字）。 */
  private val MechanismFixed: Map[String, Set[String]] = Map(
    "Nebula" -> AgentCore.RootOrchestrationTools,
    "project-dispatcher" -> AgentCore.DispatcherFixedTools,
    "nebflow" -> AgentCore.NebflowFixedTools,
    "subagent" -> AgentCore.SubagentFixedTools,
    "subagent-worker" -> AgentCore.SubagentWorkerFixedTools
    // E5 batch 2026-10-01: the fifth registry entry (the memory-consolidation agent
    // name -> KernelFixedTools) was removed together with the name itself. That agent
    // retired on 2026-09-25 (govmemory batch); the dangling member it left inside
    // ConvergedAgentNames is cleaned up by this batch. The guard
    // `ConvergedAgentNames == MechanismFixed.keySet` in test 5 below is why these
    // two deletions must be atomic.
  )

  /**
   * friendseal (2026-09-25): flag-aware expectation for the Nebula face — the
   * MechanismFixed registry above stays UNTOUCHED; the sealed default strips
   * ListFriends at the single delivery point (AgentCore.friendsSealedStrip), so
   * every expectation compared against a delivered face subtracts the same strip
   * derived from the snapshot it is compared against. Never a bare number.
   */
  private def mechanismFace(name: String): Set[String] =
    val face = MechanismFixed.getOrElse(name, fail(s"$name 无机制固定集常量登记"))
    if name == "Nebula" then
      // imagegen 双层批（2026-10-24）resume 合入适配：GenerateImage 的编译期
      // seal 剥离面经单点 AgentCore.imageGenSealedStrip 一并扣除（friendseal
      // 同消费点——交付面 = 静态集 -- friendsSealedStrip -- imageGenSealedStrip）。
      face -- (if nebflow.core.FriendsSeal.isSealed then Set("ListFriends") else Set.empty[String]) --
        AgentCore.imageGenSealedStrip
    else face

  /**
   * legacyFixedTools 的 category=team 分支产物：BaseTools + Mail。
   * 团队类型面删除批阶段 B2：TeamTask 三件随团队任务工具面退役（作者裁定 Q11），
   * team 固定面只剩 BaseTools + Mail。
   */
  private val LegacyTeamFace: Set[String] = AgentCore.BaseTools + "Mail"

  /**
   * 已退役的 SubTask 名称（连同已无生产者、只剩字符串身份的 TeamTask 三件名）
   * 组成负向守卫。收敛名的机制固定集与 BaseTools 有正当交集（Read/Glob/Grep 等），
   * 故「遗留件零出现」只能按 team 面独有件判定，不能拿整集求交。
   * R2「一个 Mail 统一」（2026-09-12）后 `Mail` 从本集合摘除——它已是 Nebula
   * （NebulaOrchestrationTools）与分发器（DispatcherFixedTools）机制固定集的
   * 正当成员，不再标志「team 面遗留件」。团队类型面删除批阶段 B2 起 TeamTask 三件
   * 已从固定集与注册表摘除，本集合以字面量保留（仍是「零出现」的守卫对象）。
   */
  private val LegacyTeamOnlyTools: Set[String] = Set("SubTask", "TeamTaskCreate", "TeamTaskUpdate", "TeamTaskList")

  private def fixture(name: String, json: String): os.Path =
    val dir = os.temp.dir(prefix = "agentdef-cat-spec-") / name
    os.makeDir.all(dir)
    os.write.over(dir / "agent.json", json)
    dir

  private def loadFromDisk(name: String, json: String): AgentDef =
    val dir = fixture(name, json)
    try
      new AgentLibrary(dir / os.up, None)
        .loadFromDir(dir)
        .getOrElse(
          fail(s"fixture for $name failed to load")
        )
    finally os.remove.all(dir / os.up)

  /**
   * builtin-def 批（2026-10-03 作者令①）：收敛名的磁盘目录是**死信**——
   * `loadFromDir` 读侧单点直接 None（比 agentdef-tidy 批的「读进来再无视」更早
   * 一层关死后门）。收敛名 keeper 形态由此从磁盘夹具改为**代码合成 def**：
   * fixedToolsFor 的按名收敛与 category 无关性照旧由 ①/② 组钉死。
   */
  private def loadBuiltinFromDisk(name: String, json: String): Option[AgentDef] =
    val dir = fixture(name, json)
    try new AgentLibrary(dir / os.up, None).loadFromDir(dir)
    finally os.remove.all(dir / os.up)

  /** 收敛名 keeper（代码合成）：显式声明 category 的后门形态。 */
  private def keeper(name: String, category: String): AgentDef =
    AgentDef(name = name, description = "fixture", tools = Nil, systemPrompt = "", category = category)

  /**
   * order-395 段（身份段载体）在 buildConditionalBlocks 同款 filter+render 下的产物。
   * 条件 `guardrailsOn`（:281）；渲染体内层 `agentCategory == "team"`（:284）。
   */
  private def identitySectionOutput(defn: AgentDef, guardrailsOn: Boolean = true, isTeamLead: Boolean = false): String =
    val ctx = PromptSections.PromptContext(
      agentCategory = defn.category,
      agentName = defn.name,
      guardrailsOn = guardrailsOn,
      isTeamLead = isTeamLead
    )
    PromptSections.all
      .filter(_.order == 395)
      .map(s => if s.shouldInclude(ctx) then s.render(ctx) else "")
      .mkString

  // ===== ① 收敛名 × JSON category 后门：工具面 =====

  test("收敛名的磁盘定义是死信：loadFromDir 对 builtin 目录恒 None（读侧单点，builtin-def 2026-10-03）"):
    AgentCore.ConvergedAgentNames.toList.sorted.foreach { name =>
      val json = "{\"name\":\"" + name + "\",\"description\":\"fixture\",\"category\":\"team\",\"tools\":[\"SubTask\"]}"
      val loaded = loadBuiltinFromDisk(name, json)
      assertEquals(loaded, None, s"$name: 磁盘 agent.json 必须是死信（任何内容都不进装载面）")
    }

  test("fixedToolsFor 的按名收敛与 category 无关：带 team/flow/未知 category 的合成收敛 def 恒得机制固定集（零 SubTask/TeamTask*）"):
    // builtin-def 批（2026-10-03）：「磁盘 category 无法抵达消费面」已由上面的死信钉
    // 关死；本组把「即便有人合成出带 category 的收敛 def，fixedToolsFor 仍按名收敛」
    // 的纵深锚在合成 def 上（fixedToolsFor 源码的按名短路语义）。
    List("team", "flow", "something-unknown", "standalone").foreach { cat =>
      AgentCore.ConvergedAgentNames.toList.sorted.foreach { name =>
        val defn = keeper(name, cat)
        val expected = mechanismFace(name)
        val fixed = AgentCore.fixedToolsFor(defn)
        assertEquals(fixed, expected, s"$name (category=$cat): 工具面必须等于机制固定集常量（不得走 legacyFixedTools）")
        assertEquals(fixed.intersect(LegacyTeamOnlyTools), Set.empty[String], s"$name: team 面独有件必须零出现")
      }
    }

  test("代码定义的收敛名 category 恒 standalone（BuiltinAgents 单点）—— order 395 身份段恒空"):
    AgentCore.ConvergedAgentNames.toList.sorted.foreach { name =>
      val defn = nebflow.core.entity.BuiltinAgents.entry(name).map(_.toAgentDef).get
      assertEquals(defn.category, "standalone", s"$name: 代码定义的 category 恒 standalone（磁盘死信后唯一的 def 来源）")
      assertEquals(identitySectionOutput(defn), "", s"$name: team 成员身份段不得渲染")
      // 同一渲染器在真 team 成员上必须照常产出（证明断言有载力，不是「渲染器恒空」）
      val teamMember = AgentDef(name = "SomeMember", description = "", category = "team")
      assert(identitySectionOutput(teamMember).nonEmpty, "真 team 成员的 order-395 段必须非空（对照）")
    }

  // ===== ③ 非收敛面逐字节 parity =====

  test("非收敛 agent 的 category=team 逐字节 parity（legacyFixedTools 分支 + 身份段仍渲染）"):
    val defn = keeper("LegacyTeamThing", "team")
    assertEquals(defn.category, "team", "非收敛 agent 的 JSON category 必须原样保留")
    assertEquals(AgentCore.fixedToolsFor(defn), LegacyTeamFace, "非收敛 team agent 仍走 legacyFixedTools(team)")
    assert(identitySectionOutput(defn).nonEmpty, "非收敛 team agent 的 team 成员身份段必须仍渲染")

  test("非收敛 agent 的 category=flow 逐字节 parity（BaseTools + 无 Mail）"):
    val defn = keeper("LegacyFlowThing", "flow")
    assertEquals(defn.category, "flow")
    assertEquals(AgentCore.fixedToolsFor(defn), AgentCore.BaseTools, "非收敛 flow agent 仍走 legacyFixedTools(flow)")

  test("非收敛 standalone parity：无 category 键 → 默认 standalone；显式 standalone 同值"):
    val absent = loadFromDisk("LegacyPlain", """{"name":"LegacyPlain","description":"fixture"}""")
    assertEquals(absent.category, "standalone", "缺 category 键 → getOrElse(\"standalone\") 不变")
    assertEquals(AgentCore.fixedToolsFor(absent), AgentCore.BaseTools, "legacy standalone 仍走 BaseTools catch-all")
    val explicit = keeper("LegacyPlain2", "standalone")
    assertEquals(explicit.category, "standalone")
    assertEquals(AgentCore.fixedToolsFor(explicit), AgentCore.BaseTools)

  test("JSON category 解析能力保留：非收敛名读到 JSON 值（含未知值原样透传，不做白名单收窄）"):
    val defn = keeper("LegacyWeird", "some-future-category")
    assertEquals(defn.category, "some-future-category", "解析能力不得因本批收窄（EntityTypes/EntityLoader/面板回显面保持）")
    assertEquals(AgentCore.fixedToolsFor(defn), AgentCore.BaseTools, "未知 category → legacyFixedTools catch-all 不变")

  // ===== ④ 观测面形变（记录，非行为断言）=====

  test("解码默认值不变：agent.json 缺 tools 键 → AgentLibrary 默认 List(\"*\")（删键后的观测面形变来源）"):
    val defn = loadFromDisk("LegacyPlain3", """{"name":"LegacyPlain3","description":"fixture"}""")
    assertEquals(defn.tools, List("*"), "tools 键缺席走 AgentJson 解码默认 List(\"*\")")

  // ===== ⑤ 收敛集与 name 分支固定集映射同集合守卫 =====

  test("ConvergedAgentNames 与机制固定集常量登记必须同集合（防新增收敛名漏补分支）"):
    assertEquals(
      AgentCore.ConvergedAgentNames,
      MechanismFixed.keySet,
      "新增收敛名时必须同步登记机制固定集常量（fixedToolsFor 的 name 分支 + 本 spec 的 MechanismFixed）"
    )
    AgentCore.ConvergedAgentNames.toList.sorted.foreach { name =>
      val asStandalone = AgentDef(name = name, description = "", category = "standalone")
      val asTeam = AgentDef(name = name, description = "", category = "team")
      assertEquals(
        AgentCore.fixedToolsFor(asStandalone),
        AgentCore.fixedToolsFor(asTeam),
        s"$name: 固定面必须与 category 无关（收敛名 category 短路）"
      )
      assertEquals(AgentCore.fixedToolsFor(asStandalone), mechanismFace(name))
    }

end AgentDefCategoryBackdoorSpec
