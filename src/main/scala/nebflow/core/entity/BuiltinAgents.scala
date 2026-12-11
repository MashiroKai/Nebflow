package nebflow.core.entity

import nebflow.prompts.PromptCatalog
import nebflow.shared.PathUtil

/**
 * BuiltinAgents —— 四个收敛 agent（Nebula、nebflow、subagent、subagent-worker）的
 * **代码级唯一定义源**（builtin-def batch 2026-10-03；`project-dispatcher` 已在
 * Batch 1/2 全面退役删除，不再走代码定义，也不再从磁盘加载）。
 *
 * 本对象取代旧的「磁盘定义 + 种子镜像」三层来源：
 *  - 定义面（name / description / system prompt / identity / category）= 本文件
 *    内嵌字符串常量，磁盘上的 `agents/<name>/{agent.json,system.md}` 对这四个名
 *    是**死信**（读侧单点跳过，见 [[EntityLoader.loadAgent]] /
 *    [[nebflow.agent.AgentLibrary.loadAll]]；存量文件零删除、零读取）。
 *  - `seed/agents/` 资源树与 SeedService 的 agent 播种 / reconcile 腿随本批退役
 *    ——代码即权威，种子镜像的第二份拷贝是漂移源，不留。
 *  - **模型链引用是用户设置，不是定义**：`agent.json` 对这四个名收缩为纯
 *    model-chain sidecar（`model` 键，可写面 = `PUT /api/agents/:name/model`，
 *    core.SchemePolicy 单点），本对象的条目构造**每次现读**该 sidecar（def 而
 *    非 val），per-turn 重载才能拿到 `/model` 面板的新链。
 *  - 面板只读：`Names.contains(name)` 是 REST/WS 写通道的统一拒绝判据，
 *    `/api/agents` 与 `GET /api/agents/:name` 响应带 `builtin: true` 标记。
 *
 * 工具面不在本对象——[[nebflow.agent.AgentCore.fixedToolsFor]] 按名派发静态集
 * 的机制不变（AgentEntry.tools 恒 Nil = 非权威面，同 AgentLibrary.Seeds 先例）。
 */
object BuiltinAgents:

  /**
   * 代码定义名的单点（AgentCore.ConvergedAgentNames 引用本集）。
   *
   * builtin-merge 批（2026-10-03）：kernel + general 合并为执行 agent
   * `nebflow`（kernel 基础工具 + Subagent + Workflow 三面）；+`subagent`
   * （只读侦察子面，SubagentTool 的 spawn 目标，Explore 同型）及
   * `subagent-worker`（可写执行子面）。`general` 与 `kernel` 退役（读侧解析
   * 兜底到 `nebflow`）；`project-dispatcher` 已彻底退役移除（见
   * [[RetiredRemovedNames]]，读侧直接拦截为 None，禁止磁盘回落）。
   */
  val Names: Set[String] = Set("Nebula", "nebflow", "subagent", "subagent-worker")

  /**
   * 已彻底退役且不再允许磁盘回落加载的 agent 名单（Batch 2 清理）：
   * 即使数据目录 `agents/project-dispatcher/` 仍残留旧 `agent.json`/`system.md`，
   * [[EntityLoader]] 也必须直接返回 None，绝不加载或 spawn。
   */
  val RetiredRemovedNames: Set[String] = Set("project-dispatcher")

  def isRetiredRemoved(name: String): Boolean = RetiredRemovedNames.contains(name)

  val PanelHiddenNames: Set[String] = Set.empty

  /**
   * 面板枚举可见性判据（枚举链单一判据面：REST 与前端共用本语义）。
   * 🔴 只用于**枚举/列表**面——单取（GET /api/agents/:name）、解析、派发、
   * Mail 等生命面一律不走本判据。
   */
  def panelVisible(name: String): Boolean = !PanelHiddenNames.contains(name)

  /** 合并后的执行 agent 定义名（Delegate 的 spawn 目标；builtin-merge 批起取代 kernel）。 */
  val ExecutorName: String = "nebflow"

  /** 只读侦察子 agent 名（SubagentTool 的 spawn 目标）。 */
  val SubagentName: String = "subagent"

  /** 可写执行子 agent 名（SubagentTool mode="worker" 的 spawn 目标）。 */
  val SubagentWorkerName: String = "subagent-worker"

  /**
   * 退役名解析表（P0-1 旧数据兼容批 2026-10-03）：`general` / `kernel` 在
   * builtin-merge 批（2026-10-03）合并为执行 agent [[ExecutorName]]，但**存量
   * 数据仍带这两个名字**——节点 JSON 的 `agent` / `verify` 字段、旧会话元数据、
   * 旧 model sidecar 目录。全新 home 上这些名字在磁盘上不存在 ⇒ 直接
   * `loadAgentFromDir` 落空 ⇒ 旧项目节点无法 spawn（审计 §三 的 P0-1 下半面）。
   *
   * 本表是**读侧解析兜底的单点**：名字仍可被解析，语义落到合并后的执行 agent。
   * 新写入面（NodeEditTool / ProjectTypes 缺省）一律直接写 [[ExecutorName]]，
   * 不再产出这些名字。
   */
  val RetiredNames: Map[String, String] = Map(
    "general" -> ExecutorName,
    "kernel" -> ExecutorName
  )

  /** 退役名 ⇒ 现行内置名；非退役名 ⇒ None（自定义名不受影响，仍走磁盘解析）。 */
  def resolveRetired(name: String): Option[String] = RetiredNames.get(name)

  def isBuiltin(name: String): Boolean = Names.contains(name)

  /**
   * 用户为根 agent 起的显示名（personal-agent 批 2026-10-04，方案 §2.3）。
   *
   * 读取 `agents/<root>/agent.json` 的 `displayName`；**缺省回落机制名**
   * （`RootAgentIdentity.Name`）——无名字用户零回归。
   *
   * 这是**显示面**的读取单点：UI 渲染与提示词自报家门都走它。
   * 🔴 **身份键恒为 `"Nebula"`**，本对象不参与任何判据（白名单见任务书 §2 C）。
   *
   * 独立于 [[sidecarRefs]] 的第二个读点（那里返回 preset/model），但同文件同宽容
   * 策略（坏 JSON / 缺文件 ⇒ 回落机制名）。
   */
  def displayNameForRoot: String =
    try
      val p = PathUtil.dataRoot / "agents" / nebflow.actor.RootAgentIdentity.Name / "agent.json"
      if !os.exists(p) then nebflow.actor.RootAgentIdentity.Name
      else
        io.circe.parser
          .parse(os.read(p))
          .toOption
          .flatMap(_.hcursor.downField("displayName").as[Option[String]].toOption.flatten)
          .map(_.trim)
          .filter(_.nonEmpty)
          .getOrElse(nebflow.actor.RootAgentIdentity.Name)
    catch case _: Throwable => nebflow.actor.RootAgentIdentity.Name

  /**
   * 读 model-chain sidecar 的 `preset` / `model` 引用（缺文件 / 坏 JSON ⇒ 空引用，
   * 与 core.SchemePolicy.ownChainOf 同款宽容；fresh home 上该文件可以根本不存在）。
   */
  private def sidecarRefs(name: String): (Option[String], Option[nebflow.shared.AgentModelConfig]) =
    try
      val p = PathUtil.dataRoot / "agents" / name / "agent.json"
      if !os.exists(p) then (None, None)
      else
        io.circe.parser.parse(os.read(p)).toOption match
          case None => (None, None)
          case Some(json) =>
            val preset = json.hcursor.downField("preset").as[Option[String]].toOption.flatten
            val model = json.hcursor.downField("model").as[Option[nebflow.shared.AgentModelConfig]].toOption.flatten
            (preset, model)
    catch case _: Throwable => (None, None)

  /** 单个内置条目（**每次调用现读 sidecar**——per-turn 模型链跟随的依据）。 */
  def entry(name: String): Option[AgentEntry] =
    if !Names.contains(name) then None
    else
      val (preset, model) = sidecarRefs(name)
      val (description, prompt, displayName, skills) = name match
        // 🔴 root entry's displayName = the user's chosen name (falling back to
        // the mechanism name). Display face only — `name` (the judgement key)
        // stays "Nebula" and the whole backend addresses the agent by it.
        case "Nebula" => (NebulaDescription, NebulaPrompt, Some(displayNameForRoot), List("*"))
        case "nebflow" => (NebflowDescription, NebflowDelegatePrompt, Some(nebflow.shared.Branding.productName), Nil)
        case "subagent" => (SubagentDescription, SubagentPrompt, Some("Subagent"), Nil)
        case "subagent-worker" => (SubagentWorkerDescription, SubagentWorkerPrompt, Some("Subagent (Worker)"), Nil)
        case _ => ("", "", None, Nil)
      Some(
        AgentEntry(
          name = name,
          description = description,
          useWhen = "",
          tools = Nil, // 非权威面——fixedToolsFor 按名派发静态集
          systemPrompt = prompt,
          category = "standalone",
          model = model,
          preset = preset,
          skills = skills,
          displayName = displayName // display face（Nebula = Some(displayNameForRoot)，用户起的名）——判定键仍是 name
        )
      )

  /** 四件全集（每件现读 sidecar）。 */
  def entries(): Map[String, AgentEntry] =
    Names.flatMap(n => entry(n)).map(e => e.name -> e).toMap

  /**
   * delegate 面解析路径（提示词来源拆分批 2026-10-08）：**与 [[entry]] 并列的第二
   * 条读路**——delegate spawn 的唯二读点（`DelegateTool.spawnKernel` 新鲜派发 +
   * `MailTool` 续聊复活腿）经本函数取条目，`nebflow` 名落 [[NebflowDelegatePrompt]]
   * （delegate 终态语义；模型可见面零节点申报纪律）。非 `nebflow` 名无 delegate
   * 面变体，逐字回落 [[entry]]（今日 delegate spawn 只落 `ExecutorName` 一名，本
   * 回落是机械完备性而非第二行为面）。节点 spawn（`EntityLoader.loadAgent`）**不
   * 经本函数**——节点面恒走 [[entry]]，两来源机械可分。
   */
  def delegateEntry(name: String): Option[AgentEntry] =
    entry(name).map(e => if name == ExecutorName then e.copy(systemPrompt = NebflowDelegatePrompt) else e)

  /**
   * 面板提示词双面投影（prompt-panel 面板批 2026-10-09）：builtin 名在**面板展示
   * 面**的提示词页签清单——(faceId, systemPrompt) 对。仅 [[ExecutorName]] 有两面
   * （delegate 面在前 = 默认页签，与列表行/详情头的 Delegate 目标描述同面；node
   * 面在后），且两面确异才产出（常量同文时退化为空 = 面板维持单 prompt 展示）；
   * 其余名（含全部自定义名）恒 Nil。🔴 纯只读投影面：判据/生命面零触碰。REST
   * 单取（GET /api/agents/:name，[[nebflow.gateway.PresenceRoutes]]）按本函数
   * 下发 `promptFaces`，前端按 faceId 配 locale 标注——面板不再「借 node 面正文
   * 配 Delegate 目标标注」（2026-10-09 用户报告的面板错配即此）。
   */
  def panelPromptFaces(name: String): List[(String, String)] =
    if name != ExecutorName then Nil
    else
      // 引擎加固批 2026-10-09 顺手收口（上批被重启打断的半成品：yield List 产出
      // List[List[(String,String)]] 与返回类型不合，编译红）——按原意 flatten：
      // 两面确异 = [("delegate", …), ("node", …)]，同文 = Nil。语义零改写。
      (for
        node <- entry(name).toList
        delegate <- delegateEntry(name).toList
        if node.systemPrompt != delegate.systemPrompt
      yield List("delegate" -> delegate.systemPrompt, "node" -> node.systemPrompt)).flatten

  // ============================================================
  // 定义文案（内嵌常量；本文件即唯一权威）
  // ============================================================

  private val NebulaDescription =
    "Orchestrator — reads the user's intent, dispatches work to projects, supervises execution, reports synthesized results; does not execute project work itself"

  private val NebflowDescription =
    "Built-in executor agent (the Delegate target): kernel base tools + Subagent " +
      "(reconnaissance / worker); no project context, no memory. " +
      "Definition is mechanism-fixed in code."

  private val SubagentDescription =
    "Recon sub-agent (the Subagent tool's target): Read/Glob/Grep/WebSearch/WebFetch/Bash, " +
      "blocking one-shot runs; finish foreground shell work before returning findings. " +
      "Reconnaissance is role policy, not a read-only shell sandbox; no separate Write/Edit, messaging or recursive agent tools."

  private val SubagentWorkerDescription =
    "Writable worker sub-agent (the Subagent tool's mode='worker' target): " +
      "Read/Write/Edit/Glob/Grep/Bash/WebSearch/WebFetch, blocking one-shot runs; " +
      "no recursive Subagent, AskUserQuestion/AskHost, or Delegate/Mail orchestration tools."

  /**
   * Nebula system prompt —— 原 seed/agents/Nebula/system.md 全文随本批上收进代码；
   * builtin-def 批仅改写 kernel 路由行（作者令②：Delegate 直接触发 kernel，
   * Mail 降级为通信——`kernel:<id>` 续聊腿保留，起实例腿退役）。
   *
   * **自报家门参数化**（personal-agent 批 2026-10-04，方案 §2.3）：首句的显示名取
   * [[displayNameForRoot]]（缺省回落机制名）。🔴 **只参数化这一处显示名**：
   * 正文里的 `"Nebula"` 是**机制地址**（Mail 拒收自身地址所用的判据键），
   * 属于身份键白名单，**恒不替换**（以参数化之名改它会让 Mail 地址判据漂移）。
   * 模板以 `{{agent_display_name}}` 占位，渲染在 [[NebulaPrompt]] 内完成。
   */
  private val NebulaPromptTemplate: String = PromptCatalog.Roles.NebulaPromptTemplate

  /** 渲染后的 Nebula 提示词（自报家门 = 用户起的显示名）。 */
  private def NebulaPrompt: String =
    NebulaPromptTemplate.replace("{{agent_display_name}}", displayNameForRoot)

  private val NebflowDelegatePrompt: String = PromptCatalog.Roles.NebflowDelegatePrompt
// 🔴 上两串常量 = 提示词来源拆分批（2026-10-08 作者令）的两个独立来源——
// 节点面（NebflowNodePrompt）/ delegate 面（NebflowDelegatePrompt），一模板双面
// 引用的旧形态（单一 NebflowPrompt）已拆。delegate 面模型可见文本零节点申报纪律。
// 「Integration discipline (hard)」行钉死：delegate 永不自并——落地 = 项目 merger
// 的授权请求。§16 待过目（模型可见文案，成稿归 N3 提示词批）。
// 注记用 Scala 注释而非 HTML 注释：种子契约（NodeSeedOutputContractSpec）要求
// 代码级 prompt 零 HTML 注释。

  /** 只读侦察子 agent 提示词（SubagentTool 的 spawn 目标；Explore 同型）。 */
  private val SubagentPrompt: String = PromptCatalog.Roles.SubagentPrompt

  /** 可写执行子 agent 提示词（SubagentTool mode="worker" 的 spawn 目标）。 */
  private val SubagentWorkerPrompt: String = PromptCatalog.Roles.SubagentWorkerPrompt

end BuiltinAgents
