package nebflow.core.tools

import cats.effect.std.Semaphore
import cats.effect.{IO, Ref}
import io.circe.{Json, JsonObject}
import nebflow.actor.{RootAgentIdentity, *}
import nebflow.core.hooks.*
import nebflow.core.task.TaskStore
import nebflow.core.{AgentLibraryView, AgentRuntimePort, FileChangeLedger, FileChangeTracker}
import nebflow.shared.*

/** Runtime-only identity minted by AgentSessionExecution; not representable in tool input. */
final class ToolExecutionIdentity private[tools] (val agentName: String, val role: String, private val seal: AnyRef)

object ToolExecutionIdentity:
  private val seal = new Object

  /**
   * 会话层面的执行身份（引擎执行门 2026-12-11 放行批）。角色集合是**会话层面**，
   * 不是特权等级：`root`（Nebula 主会话，depth 0）/ `temp`（临时会话，depth 0）/
   * `bot`（用户可见 bot 及 delegate / ask / gitviz 会话，depth 0）/
   * `subagent`（depth > 0 的子智能体会话，名字无固定值）。
   *
   * 身份本身**不授权任何工具**：每个 trusted-identity 工具各自声明认哪些层面
   * （[[Tool.allowsTempSessionIdentity]] / [[Tool.allowsBotSessionIdentity]] /
   * [[Tool.allowsSubagentIdentity]]），未声明的工具仍只认 root——subagent 拿到身份
   * 不等于拿到全部高危工具。
   */
  private[nebflow] def issue(agentName: String, role: String): ToolExecutionIdentity =
    val named = agentName.trim.nonEmpty
    val validRoot = agentName == RootAgentIdentity.Name && role == "root"
    val validTemp = agentName == "temp" && role == "temp"
    val validBot = role == "bot" && named
    val validSubagent = role == "subagent" && named
    require(
      validRoot || validTemp || validBot || validSubagent,
      "an execution identity is minted only for a session layer: root (Nebula), temp, bot, or subagent"
    )
    new ToolExecutionIdentity(agentName, role, seal)
  private[tools] def isAuthentic(identity: ToolExecutionIdentity): Boolean = identity.seal eq seal

// 字段类型窄化,agent 定位器类型退出 core
case class ToolContext(
  projectRoot: String,
  deviceZone: Option[String] = None,
  recentDeviceZone: Option[nebflow.core.eventtask.DeviceZoneReport] = None,
  deviceZoneFallbackAllowed: Boolean = false,
  llm: Option[LlmHandle[IO]] = None,
  sessionStore: Option[nebflow.core.SessionStorePort] = None,
  agentActorRef: Option[ActorRef[AgentCommand]] = None,
  contextWindow: Int = Defaults.ContextWindow,
  sessionId: Option[String] = None,
  sessionName: Option[String] = None,
  /**
   * 顶层根会话 id（P0 接线修复，Explorer 取证 c759e8c）：AgentState 已持有
   * effectiveRootSessionId（spawn 时计算，非空用 rootSessionId 参数否则 sessionId），
   * thread 进 ToolContext——Project mount 传真正顶层而非挂载者自身，
   * 使节点 out="Nebula" 投递到根会话而非执行者（防 qa-backend 自维持循环）。
   * None = 非 agent 会话上下文（如 REST 直调）。
   */
  rootSessionId: Option[String] = None,
  taskStore: Option[TaskStore] = None,
  wsSend: Option[Json => IO[Unit]] = None,
  readTracker: Option[ReadTracker] = None,
  fileHistory: Option[FileHistory] = None,
  parentRef: Option[ActorRef[AgentCommand]] = None,
  depth: Int = 0,
  agentDef: Option[AgentDef] = None,
  agentLibrary: Option[AgentLibraryView] = None,
  fileLockManager: Option[FileLockManager] = None,
  fileChangeTracker: Option[FileChangeTracker] = None,
  /**
   * Session-level ledger of file changes (file-diff feature): Write / Edit
   * append one event per successful write; keys = sessionId ∪
   * flowNodeId ∪ taskId. At node completion NodeEngine drains the node's slice
   * by flowNodeId and FileChangeReport recomputes git diffs + persists the
   * report. None = non-agent context (direct REST calls / spec harness without
   * assembly) — tools skip silently.
   */
  fileChangeLedger: Option[FileChangeLedger] = None,
  hookEngine: HookEngine = HookEngine.noop,
  hookContext: HookContext = HookContext(None, "", ""),
  folderId: Option[String] = None,
  mailboxAddress: Option[String] = None,
  sharedResources: Option[AgentRuntimePort] = None,
  mcpCardCoordinator: Option[nebflow.core.mcp.McpCardCoordinator] = None,
  actorSystem: Option[ActorSystem] = None,
  messages: List[Message] = Nil,
  toolCallId: String = "",
  /**
   * 当轮 LLM 请求 id（审计 20260903 方案 B 关联增强）：pipeLlmCall 生成 →
   * ConsumeResult.requestId → pipeToolExecutions 注入本字段 → AgentCore 结构化
   * 埋点写入 ToolsLogWriter，tools 与 router 两类 JSONL 同 request_id 精确
   * 对齐。非 LLM 触发（REST 直调 / spec harness）为 None——key 必在、值可空。
   */
  requestId: Option[String] = None,
  /**
   * True when this call originates from another Stand instance via remote-exec.
   * Disables BashTool's auto-background mechanism — the caller manages lifecycle.
   */
  isRemoteExec: Boolean = false,
  /**
   * Project 上下文（#28 阶段 0）：项目分发器会话注入——Node 工具 project
   * 参数缺省从本字段取（分发器无需每次传 project）。None = 非项目上下文。
   * project 节点会话亦注入（SessionContext.projectName 链路
   * 接通——此前生产代码从未赋值），节点会话内 Node 系工具的
   * project 缺省解析随之生效。
   */
  projectName: Option[String] = None,
  /**
   * Project 任务板身份：flowNodeId = project 节点
   * 会话的 NodeDef.id；isDispatcher = 分发器会话标记。由 AgentCore 从
   * SessionContext 透传（引擎侧身份，不信客户端参数）——TaskBoardTool 权限
   * 矩阵判定来源；两字段皆空 = 非项目会话（工具未挂载 + 工具内拒绝双保险）。
   */
  flowNodeId: Option[String] = None,
  isDispatcher: Boolean = false,
  /**
   * 节点角色：本节点会话所属
   * `NodeDef.role`（`task` | `verifier`，见 `NodeRoles`）。由 AgentCore 从
   * SessionContext 透传（引擎侧身份，不信客户端参数）——提示词面角色分支
   * （`ProtocolFootnote` 的 verifier 附录段）的唯一来源。
   * None / 非项目会话 = 回落 `NodeRoles.Task`（与 `NodeDef` 解码缺省同口径）。
   */
  flowNodeRole: Option[String] = None,
  /**
   * 链级抽象 P2（20260910 process-doc-chain-attribution spec §9.2 项 1）：本节点
   * 所属链 id = `chain-<分量最早 createdAt 节点 id>`（FlowMapStore.chainIdOf 判据
   * 单点，分量成员数 ≥2 才带值——孤立单节点链不带，与 payload chainId 条件键
   * 同口径）。NodeEngine 在节点 spawn 时一次性取值注入，经 SessionContext →
   * AgentCore 透传至此。分发器/非项目会话/单节点分量 = None。
   * 快照语义（§4.1 失败面③）：spawn 后接线并链不改本值 → 节点写文档时标
   * `chain-source: engine`（快照归属），权威归属留给索引。
   */
  flowChainId: Option[String] = None,
  /**
   * Bash 卡死防护阈值（#391）：默认 Defaults 值，测试可注入小阈值验证
   * 自动转后台/硬超时/停滞窗口；GatewayMain 从 nebflow.json 顶层键覆写。
   */
  bashConfig: nebflow.shared.BashResilienceConfig = nebflow.shared.BashResilienceConfig(),
  /**
   * 阶段 2a 沙箱策略（设计文档 §A.3）：从节点 projectRoot 构造、随 spawn 传递
   * （复用 projectRoot 传递链，AgentCore 在 ToolContext 构造点派生）。默认
   * SandboxPolicy.off = 全部闸门旁路（旧行为，§G.1 回滚语义；存量测试零改动）。
   * 相对路径一律以 sandbox.root 为基准解析（修掉 Glob/Grep 默认根=user.dir）。
   */
  sandbox: nebflow.core.sandbox.SandboxPolicy = nebflow.core.sandbox.SandboxPolicy.off,
  /**
   * **会话初始 cwd**（「会话启动即 `cd` 座椅」）：Some = 本会话 shell 的初 cwd（worktree 节点的**座椅路径**，NodeEngine
   * 两个 spawn 点经 SessionContext.sessionCwd → AgentState 透传到此处）。
   *
   * 与 [[sandbox]] **分道**（本字段不参与策略构造）：sandbox 仍是围栏面
   * （root = 工作区根），本字段只决定「shell 从哪个目录
   * 起步」。消费单点 = `BashTool`（`initialDir` 优先取本字段，缺省回落 `sandbox.root`）。
   * 座椅缺失 ⇒ `ShellSession.resolveCwdOrFail` 显式失败（fail-closed），**不**回落
   * 工作区根。None = 旧行为（初 cwd = 沙箱根）逐字节不变。
   */
  sessionCwd: Option[String] = None,
  /**
   * **Task attribution fingerprint** (a single
   * field, the same shape as `chainId`): the task id this session is attributed to (a
   * dispatcher = the task it was created to serve; a project node = the task recorded as
   * its origin). Passed through by AgentCore from SessionContext (**engine-side identity,
   * never a client parameter**) -- the resolution source of `TaskInfo`'s read-only
   * attributed single entry (zero parameters ⇒ attribution can only come from here) and the
   * criterion of the engine-side uplink refusal face (no fingerprint ⇒ a fail-closed
   * refusal + a double trace).
   * 🔴 **Value discipline**: it must **not** be taken from `NodeEditTool`'s `project`
   * parameter (that parameter can override `ctx.projectName` ⇒ client-forgeable); it must
   * take `ctx`'s engine-side identity.
   * None = no attribution (pre-existing nodes / the Nebula root / team / dual-track flow /
   * direct REST calls).
   */
  taskId: Option[String] = None,
  /**
   * 会话默认设备（跨设备项目挂载批 2026-10-25）：设备项目的节点/loop/分发器/
   * delegate 会话注入 origin 设备——Bash/Read/Write/Edit/Glob/Grep（remoteable
   * 六件）在调用**未显式带 `device`** 时默认路由到该设备（消费单点 =
   * AgentSessionExecution.executeToolInner；显式 `device="local"` 恒本机）。
   * 经 SessionContext → AgentCore 透传（引擎侧身份，不信客户端参数）。
   * None = 本机项目/非项目轨（现状零变化）。
   */
  sessionDevice: Option[String] = None,
  /**
   * 会话默认设备的 workspace（设备本盘绝对路径）：Bash 经设备通道下发时注入为
   * 对端会话初始 cwd（「派发任务的命令 cwd 指向设备 workspace」——下发面
   * params.cwd → 对端接收面 ToolContext.sessionCwd）。None = 无注入。
   */
  sessionDeviceWorkspace: Option[String] = None,
  /**
   * **项目绑定**（delegate 项目绑定 + S1 Shell cwd 批，2026-11-29；调研稿 §四/§五）：
   * 一个**可信、已校验**的「项目 × 设备 × 该设备上的项目根」三元组，只在引擎侧
   * 构造（Delegate 派发腿 / 设备侧 delegate 腿），**绝不来自模型参数**。
   *
   * 消费面（单点 = `nebflow.agent.AgentSessionExecution.executeToolInner`）：
   *   - 适用的文件/shell 工具（remoteable 六件）**未显式带 `device`** 时，绑定设备即
   *     本次目标——它满足 `fleet.enforceExplicitDevice` 的门（授权来自绑定，不是
   *     放宽开关；开关对无绑定会话逐字不变）；
   *   - 默认 cwd = 绑定的项目根（本机绑定 = 本机 shell 起步目录；设备绑定 = 下发
   *     注入的单次 cwd，且只在「目标就是绑定设备」时注入——显式异设备调用绝不串目录）；
   *   - 每次调用前经 `nebflow.core.project.ProjectBindingRevalidate.revalidate` 再校验
   *     （卸载/换设备/换根 ⇒ 显式失败，不回退宿主、也不当成未绑定）；
   *   - 子 Agent 的环境提示见 `ProjectBinding.renderEnvironmentLine`。
   * None = 无绑定（节点轨/根会话/一般 workspace 派发）：显式 device 强制与现有权限
   * 逐字节不变。
   */
  projectBinding: Option[nebflow.shared.project.ProjectBinding] = None,
  /** Protected-only engine-state roots that JVM file tools must not write. */
  protectedExecutionRoots: List[java.nio.file.Path] = Nil,
  /**
   * **本条调用是宿主侧已接管的分离作业**（跨设备后台，S1 收口批 2026-11-29）：
   * 宿主把 `run_in_background` / `persistent` 摘除、以**同步** exec 代跑并自行
   * 通知，对端只看到一条普通同步命令。置位 ⇒ 照常执行、照常出读数，但**不**推进
   * 会话 cwd 记账（「后台不回写」的 S1 判据必须在设备侧同样成立）。
   * 只由远端接收面按线级键置位（[[RemoteShellLane.DetachedParam]]）；本机轨恒 false
   * （本机走 [[ShellSession.executeBackground]] 的真后台，无需本旗）。
   */
  detachedExec: Boolean = false,
  /** Sealed runtime identity: only AgentSessionExecution can mint an authentic value. */
  private[nebflow] executionIdentity: Option[ToolExecutionIdentity] = None,
  /** Parent session's effective allowed tool set for one-way subagent permission tightening. */
  parentAllowedTools: Option[Set[String]] = None,
  /** Resolved Bot ID when this tool executes inside a Bot session. */
  botId: Option[String] = None,
  /**
   * **会话生效模型覆盖**（小 LLM 档门批 2026-12-11，作者裁定 ④ 方案 A 的数据面）：
   * `/model` 面板给**这个会话**显式切换后的模型引用 `"provider/model"`，由引擎从
   * `SharedResources.sessionModelOverrides` 现读取值与 `sessionId` 一起注入
   * （引擎侧身份，**不信模型参数**）。None = 无会话级覆盖。
   *
   * 消费单点 = [[nebflow.core.browser.BrowserSmallLlmGate]]（浏览器九动词的小 LLM 档
   * 门）：`override 优先 > 会话槽链` 的解析链在那一处，本字段只提供原始读数。
   */
  sessionModelOverride: Option[String] = None
):
  def hasTrustedExecutionIdentity: Boolean = executionIdentity.exists(ToolExecutionIdentity.isAuthentic)

  /**
   * **未显式带 `device` 时的会话默认设备**（单点判据链）：可信项目绑定优先，其次
   * 会话默认设备（节点/loop/分发器轨的跨设备项目上下文）。显式 `device` 参数
   * 永远压过本方法（逃生门 `device="local"` 亦同）；两处都无 ⇒ None ⇒ 本机执行。
   */
  def defaultDevice: Option[String] =
    projectBinding.map(_.deviceName).map(_.trim).filter(_.nonEmpty).orElse(sessionDevice)

  /**
   * 与 [[defaultDevice]] 同一条判据链的「设备盘 workspace」：设备绑定给绑定根，
   * 否则沿用会话默认设备 workspace。本机绑定**不**参与（本机路径不是设备盘路径）。
   */
  def defaultDeviceWorkspace: Option[String] =
    projectBinding.filterNot(_.isLocal).map(_.projectRoot).orElse(sessionDeviceWorkspace)

  def isTrustedRootExecution: Boolean =
    hasTrustedExecutionIdentity &&
      executionIdentity.exists(i => i.agentName == RootAgentIdentity.Name && i.role == "root") &&
      depth == 0 &&
      agentDef.exists(_.name == RootAgentIdentity.Name)

  def isTrustedTempExecution: Boolean =
    hasTrustedExecutionIdentity &&
      executionIdentity.exists(i => i.agentName == "temp" && i.role == "temp") &&
      depth == 0 &&
      agentDef.exists(_.name == "temp")

  def isTrustedBotExecution: Boolean =
    hasTrustedExecutionIdentity &&
      executionIdentity.exists(_.role == "bot") &&
      depth == 0

  /**
   * **子智能体会话层面**（2026-12-11 放行批 ②）：depth > 0 的子智能体会话在**引擎侧**
   * 领到的身份，发放单点 = `AgentSessionExecution`（身份名 = 该会话的 effective
   * agentDef.name，故此处按名字一致复核，与 root 腿同款 fail-closed）。
   *
   * 本判据**不**继承任何上层会话的特权：它是独立角色，只有逐名声明
   * [[Tool.allowsSubagentIdentity]] 的工具才认它——其余 trusted-identity 工具
   * （生成图 / AskUserQuestion / 桌面六动词等）对 subagent 的保护边界逐字不变。
   */
  def isTrustedSubagentExecution: Boolean =
    hasTrustedExecutionIdentity &&
      depth > 0 &&
      (for
        identity <- executionIdentity
        defn <- agentDef
      yield identity.role == "subagent" && identity.agentName == defn.name).getOrElse(false)

  /**
   * 「Nebula 本体根会话」身份判据的**运行期求值面**——**纯委托**给单点 [[nebflow.agent.AgentCore.isRootAgent]]
   * （同一份实现的第二个求值面；第一个 = 定义期挑 schema 变体）。**禁**在此
   * 重写 `name=="Nebula" && depth==0`（判红：spec 的静态断言）。
   *
   * 派生 def（不是字段）⇒ 零构造点改动；`agentDef=None`（REST 直调 / harness）
   * fail-closed 为 false。
   */
  // 单点已下沉 actor.RootAgentIdentity(AgentCore 不留转发别名)。
  def isRootAgent: Boolean = RootAgentIdentity.isRootAgent(agentDef, depth)

  /**
   * 「Nebula 本体根会话」身份判据的**运行期求值面**——**纯委托**给单点 [[nebflow.agent.AgentCore.isNebulaRoot]]
   * （同一份实现的第二个求值面；第一个 = 定义期挑 schema 变体）。**禁**在此
   * 重写 `name=="Nebula" && depth==0`（判红：spec 的静态断言）。
   *
   * 派生 def（不是字段）⇒ 零构造点改动；`agentDef=None`（REST 直调 / harness）
   * fail-closed 为 false。
   *
   * (W1 provisional shim: ported from main -- the PR blob predates the B1
   * batch; FQN reference, no import, so the merge keeps main's single
   * `core/tools/types.scala -> nebflow.agent` edge and nothing else.)
   */
  def isNebulaRoot: Boolean = nebflow.agent.AgentCore.isNebulaRoot(agentDef, depth)

  /**
   * **The symmetric identity gate**: the Nebula root session
   * may write the task ledger.
   * The criterion is [[ToolContext.isNebulaRoot]] (**a delegated single point**; never
   * re-write the expression here); `agentDef=None` (direct REST calls / a spec harness / a
   * non-agent context) is fail-closed false -- the same discipline as "a direct REST call
   * never writes the ledger", and **not** "nobody can write".
   * This is the `Task` tool's second (runtime) identity gate; the first = the mount face
   * (neither the dispatcher's fixed set nor a node session sees `Task`, and a non-Nebula
   * agent.json declaration grants nothing).
   */
  def isNebulaWriter: Boolean = isNebulaRoot
end ToolContext

case class ToolError(message: String)
case class ProcessResult(stdout: String, stderr: String, exitCode: Int, cwd: String)

trait Tool:
  def name: String
  def description: String
  def inputSchema: JsonObject
  def call(input: JsonObject, ctx: ToolContext): IO[Either[ToolError, String]]

  /** Opt-in gate for tools whose authority must come from an engine execution, never a request. */
  def requiresTrustedExecutionIdentity: Boolean = false

  /** Whether this trusted-identity tool is also permitted in lightweight temp sessions (`sessionKind = "temp"`). */
  def allowsTempSessionIdentity: Boolean = false

  /** Whether this trusted-identity tool is also permitted in user-facing bot sessions (`role = "bot"`). */
  def allowsBotSessionIdentity: Boolean = false

  /**
   * Whether this trusted-identity tool is also permitted in subagent sessions
   * (`depth > 0`, [[ToolExecutionIdentity]] role `subagent`). Default `false`:
   * a subagent identity is **not** inherited authority — every high-risk tool
   * keeps its existing protection boundary unless it opts in here explicitly.
   */
  def allowsSubagentIdentity: Boolean = false

  /**
   * **执行身份准入单点**（工具 × 会话层面，2026-12-11 放行批）：引擎执行门
   * （`AgentSessionExecution.executeToolInner`）与单测共用同一条判据，禁写第二份。
   *
   * 未声明 [[requiresTrustedExecutionIdentity]] 的工具恒准入（默认零变化）。声明了的
   * 工具：root 会话恒准入；`temp` / `bot` / `subagent` 三个层面**逐角色显式 opt-in**，
   * 角色之间互不继承（bot 会话里 spawn 出的 subagent 只按 subagent 腿判，不顶替
   * 上层 bot 的授权）。信封两个轴（身份真实性 + depth）仍由 `isTrusted*Execution`
   * 各自 fail-closed。
   */
  def admitsExecutionIdentity(ctx: ToolContext): Boolean =
    if !requiresTrustedExecutionIdentity then true
    else
      ctx.isTrustedRootExecution ||
      (allowsTempSessionIdentity && ctx.isTrustedTempExecution) ||
      (allowsBotSessionIdentity && ctx.isTrustedBotExecution) ||
      (allowsSubagentIdentity && ctx.isTrustedSubagentExecution)

  def summarize(input: JsonObject): String
  def summarizeResult(input: JsonObject, result: String): String
  def maxResultSizeChars: Int = Defaults.DefaultMaxResultSizeChars

  /**
   * Extract image content blocks from a successful tool result.
   * Override in tools that produce image data (e.g. Read on image files).
   * Returns None for text-only results. When present, these blocks are
   * injected into the LLM message alongside the tool_result so vision
   * APIs can process the image.
   */
  def extractImages(input: JsonObject, result: String): Option[List[ContentBlock.Image]] = None

  /**
   * The **model-facing projection** of a successful tool result.
   *
   * A tool returns ONE string from [[call]], and the engine hands that same
   * string to both consumers: the frontend (`ToolExecResult.frontendContent` →
   * the ToolEnd frame and the `.ui.json` history line) and the model
   * (`ToolExecResult.content` → `ContentBlock.ToolResult`). For a tool whose
   * payload exists for the browser rather than for a language model — Card's
   * HTML body with its base64-inlined images — the two consumers want different
   * strings: the model gains nothing from the markup, and the payload's size is
   * what pushes the result past `Defaults.DefaultMaxResultSizeChars`, at which
   * point `ToolResultGuard` replaces what the model sees with a truncated
   * preview plus a disk copy.
   *
   * This hook narrows **only** the model-facing string. The frontend face stays
   * the tool's verbatim result, so nothing about rendering, replay or the
   * stored history changes. Default = identity: every tool that does not
   * override it keeps today's behaviour byte-for-byte.
   */
  def modelFacingResult(result: String): String = result
end Tool
