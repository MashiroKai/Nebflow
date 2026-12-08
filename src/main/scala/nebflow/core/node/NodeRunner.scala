package nebflow.core.node

import cats.effect.IO
import io.circe.syntax.*
import io.circe.{Json, JsonObject}
import nebflow.actor.*
import nebflow.core.AgentRuntimePort
import nebflow.shared.{FileHistory, Message, ReadTracker}

// 严格DAG第⑥步第三批A裁定(dwfq-5c7a31ea-1,R-C/M6):spawn 工厂体迁 agent.SharedResources,本文件改委托
/**
 * NodeRunner 共享执行内核（统一分析方案 A，阶段 0 —— #28）。
 *
 * Delegate / SubTask / flow 节点三处重复的 spawn 逻辑收敛于此：
 * 1. **spawn** —— readTracker/fileHistory 创建 + AgentActor 构造（三处统一）
 * 2. **registry** —— AgentRegistry 注册（AgentRecord 统一构造）
 * 3. **结果捕获 adapter** —— BackoffSupervisor 构造（delegate/subtask 共用）
 *
 * 行为零变化纪律（R9）：所有参数逐一透传、默认值与各调用方现值一致；
 * 结果形态差异（ExternalEvent vs ImmediateInput vs bridge-deferred）属调用方
 * 契约，保留各处。本文件只消除重复、不改变语义——改动后全 spec 回归必须全绿
 * 才进 0b（新模型 Node 工具集）。
 *
 * 使用约定：
 * - `spawnAgentActor`：初始 spawn（带 readTracker/fileHistory）；restart 重建
 *   传 `withTracking = false`（与旧 BackoffSupervisor childSpawnFn 一致——
 *   现状 restart 重建的 AgentActor 不携带 readTracker/fileHistory）。
 * - `spawnSupervisedAdapter`：BackoffSupervisor 包裹（delegate/subtask 的
 *   崩溃自动重启 + AgentEvent.Cancelled 处理）；flow 节点的 bridge-deferred
 *   捕获在 FlowDagExecutor 内（结构差异大，属 flow 专属监督语义，不外抽）。
 */
object NodeRunner:

  /** AgentActor spawn 参数（覆盖 Delegate/SubTask/flow 三处差异面）。 */
  final case class SpawnParams(
    agentDef: AgentDef,
    resources: AgentRuntimePort,
    sessionId: String,
    sessionName: String,
    depth: Int,
    parentRef: Option[ActorRef[AgentCommand]],
    wsSend: Json => IO[Unit],
    /** None = 不设置（flow 节点现状：沿用 agent 自身 projectRoot）。 */
    projectRoot: Option[String] = None,
    safetyMode: String = "confirm-edits",
    /**
     * 已解析的根 session（调用方算好传入：delegate/subtask 用
     * `if root.nonEmpty then root else parentSessionId.getOrElse(id)`；
     * flow 用 `if root.nonEmpty then root else sessionId`）。
     */
    rootSessionId: String = "",
    initialMessages: List[Message] = Nil,
    isFlowNode: Boolean = false,
    expectsMail: Boolean = false,
    userFacingNode: Boolean = false,
    /**
     * Project 任务板身份（TaskBoard 批 2，详见 SessionContext 同名字段）：
     * NodeEngine 节点 spawn 置 flowNodeId=Some(node.id)+projectName；ProjectActor
     * 分发器 spawn 置 isDispatcher=true+projectName。默认空=非项目会话（零变化）。
     */
    flowNodeId: Option[String] = None,
    isDispatcher: Boolean = false,
    /**
     * 节点角色（nrloop 一期 2026-09-12；设计 §3.2 + B1 透传链）：NodeDef.role
     * （`task` | `verifier`）随 spawn 注入 —— NodeEngine 节点/loop 会话 spawn 点
     * 置 `Some(node.role)`；分发器与非项目轨（Delegate/SubTask/flow）保持 None。
     * 经 SessionContext → AgentCore → ToolContext.flowNodeRole 全链透传，是
     * 终态协议角色分支（ProtocolFootnote verifier 附录）的来源。None = 判据侧
     * 回落 `NodeRoles.Task`（缺省语义）。
     */
    flowNodeRole: Option[String] = None,
    projectName: Option[String] = None,
    /**
     * **Task attribution fingerprint** (taskunify batch 2026-09-24, ruling e①): the task
     * id this session is attributed to -- a NodeEngine node spawn sets `node.taskId` (at
     * creation time it lands in `NodeDef.taskId` from the engine-side `ctx.taskId`); a
     * ProjectActor dispatcher spawn sets the task it was created to serve. Passed through
     * the whole chain SessionContext → AgentCore → ToolContext.taskId, it is the source of
     * `TaskInfo`'s zero-parameter attribution resolution and of the uplink refusal face.
     * Default None = no attribution (zero change).
     */
    taskId: Option[String] = None,
    /**
     * D6 批 F1（G9 路径 a）：节点人类可读名随 spawn 注入（NodeEngine 置
     * node.name）——AskUser payload nodeName 字段来源。详见 SessionContext。
     */
    flowNodeName: Option[String] = None,
    /**
     * 链级抽象 P2（20260910 process-doc-chain-attribution spec §9.2 项 4/5）：
     * 节点所属链 id（spawn 时刻快照）——NodeEngine 节点/loop 会话 spawn 置
     * NodeEngine.chainContextOf(nodeId) 快照值（与 FlowMapStore.chainIdOf 同口径，
     * 一次分量重算同时取 id/title/成员数）；分发器 spawn 显式置 None（不属任何链，
     * ProjectActor 口径）；Delegate/SubTask/flow 轨默认 None = 零变化。
     * 详见 SessionContext.flowChainId / ToolContext.flowChainId。
     */
    flowChainId: Option[String] = None,
    /** actor 名字（默认 = sessionId；flow 节点用 "dagnode-<nodeId>-<sid>" 前缀）。 */
    actorName: String = "",
    /**
     * 阶段 2a 沙箱（§A.6）：project 节点/分发器置 true——AgentCore 从
     * projectRoot 派生 SandboxPolicy（root=worktree 或 workspace）。
     */
    sandboxEnabled: Boolean = false,
    /**
     * 显式沙箱根（2026-09-05 21:05 作者裁定——worktree 节点继承项目沙箱）：
     * NodeEngine 传项目工作区根，worktree 节点沙箱 root = 工作区根而非 worktree
     * 自身（主仓 .git/worktrees/<name>/ 元数据可直写）。None = 沿用 projectRoot
     * 推导（旧行为）。
     */
    sandboxRoot: Option[String] = None,
    /**
     * **会话初始 cwd**（B5 缺口② · 作者 2026-09-17 M-1 裁定，选项①）：NodeEngine
     * 两个 spawn 点传座椅路径（worktree 节点 ⇒ 会话 cwd = 座椅，兑现提示词
     * 「worktree 节点 = worktree 根」）；座椅缺失 ⇒ 该会话 Bash 显式失败
     * （fail-closed，禁静默回落工作区根）。围栏面（sandboxRoot）语义不动。
     * 其余 spawn 点不传 ⇒ None ⇒ 旧行为逐字节不变。
     */
    sessionCwd: Option[String] = None,
    /**
     * 项目会话信号（沙箱拆围栏批 S1/R8 解耦）：project 节点 spawn（NodeEngine
     * ×2）/ 分发器 spawn（ProjectActor ×1）置 true——AGENTS.md 注入判据来源，
     * 与沙箱总闸（sandboxEnabled）解耦。默认 false = 旧行为不变。
     */
    projectSession: Boolean = false,
    /**
     * restart 重建传 false（旧 childSpawnFn 的 AgentActor 不带
     * readTracker/fileHistory，保持行为零变化）。
     */
    withTracking: Boolean = true,
    /**
     * 会话默认设备（跨设备项目挂载批 2026-10-25）：设备项目的节点/loop/分发器
     * 会话注入 origin 设备——Bash/Read/Write/Edit/Glob/Grep 未显式带 `device`
     * 时默认路由到该设备（消费点 = AgentSessionExecution.executeToolInner；
     * 显式 `device="local"` 恒本机）。None = 本机项目/非项目轨（现状零变化）。
     */
    sessionDevice: Option[String] = None,
    /**
     * 会话默认设备的 workspace（设备本盘绝对路径）：Bash 设备腿下发时注入为
     * 对端会话初始 cwd（对端接收面 params.cwd → ToolContext.sessionCwd）。
     * None = 无注入（现状零变化）。
     */
    sessionDeviceWorkspace: Option[String] = None,
    /**
     * **项目绑定**（delegate 项目绑定 + S1 Shell cwd 批）：可信的「项目 × 设备 × 该设备
     * 项目根」三元组，只在引擎侧构造（Delegate 派发腿），供工具路由门的授权与默认 cwd
     * 使用。None = 无绑定（节点轨/根会话，行为逐字节不变）。
     */
    projectBinding: Option[nebflow.shared.project.ProjectBinding] = None,
    protectedExecution: Option[nebflow.core.ProtectedExecutionHandle] = None,
    /** Durable checkpoint state restored before the protected actor starts. */
    initialState: Option[AgentState] = None,
    /** Protected recovery must continue from the next legal boundary on spawn. */
    continueOnSpawn: Boolean = false,
    // ── 阶段 A 收口的等价旋钮（G1，行为不变）：默认值 = 收口前 spawnAgentActor 的既有行为。
    // 直连路径（root WS / MailTool 团队成员）经此把各自原有差异显式声明，阶段 B/C 清理时移除。
    /** AgentActor 构造实参透传（root 路径原本传入，spawnAgentActor 旧版不传）。 */
    rulesMd: Option[String] = None,
    folderId: Option[String] = None,
    gitBranch: Option[String] = None,
    compactThresholdRatio: Option[Double] = None,
    /** 非 None ⇒ 覆盖工厂的 contextWindow（root 按会话 modelOverrides 解出；团队成员原本取 Defaults）。 */
    contextWindowOverride: Option[Int] = None,
    /** false ⇒ 跳过 provider 并发占坑（root/团队成员原本不占坑）。 */
    pinProvider: Boolean = true,
    /** false ⇒ 不走 executionCommitPort.withUnprotectedSession 准入闸（root/团队成员原本不走）。 */
    admissionGuard: Boolean = true,
    /** false ⇒ 跳过 KernelChildSpawnGate（团队成员原本不过闸；Q10 冲突待作者裁，见终报）。 */
    kernelGate: Boolean = true,
    /** true ⇒ AgentActor.sessionName 传 None（root 无会话 meta 时旧行为；忽略 sessionName 字段）。 */
    sessionNameAbsent: Boolean = false,
    ruleKind: AgentKind = AgentKind.Delegate
  ):
    /** AgentActor.sessionName 实参（spawnActor 唯一取值口径；None 与 Some("") 在 AgentStart 线上不同）。 */
    def sessionNameOpt: Option[String] = if sessionNameAbsent then None else Some(sessionName)

  /**
   * 共享 spawn:readTracker/fileHistory 创建 + AgentActor spawn。
   * 严格DAG第⑥步第三批A裁定(dwfq-5c7a31ea-1,R-C):方法体逐字迁
   * agent.SharedResources.spawnAgentActor(resources 以 this 代入,receiver == p.resources
   * 由本委托保证);此处一行委托,零行为差。
   */
  def admitProtected(
    p: SpawnParams,
    admission: nebflow.shared.ExecutionAdmission
  ): IO[Either[String, SpawnParams]] =
    val unsupported = p.isDispatcher || p.isFlowNode || p.expectsMail ||
      p.flowNodeId.nonEmpty || p.flowNodeRole.nonEmpty || p.flowChainId.nonEmpty ||
      p.sessionDevice.nonEmpty || p.sessionDeviceWorkspace.nonEmpty || p.projectSession || p.initialMessages.nonEmpty
    if p.sessionId != admission.sessionId || p.protectedExecution.nonEmpty then
      IO.pure(Left("invalid-protected-binding"))
    else if unsupported || p.agentDef.name != nebflow.core.entity.BuiltinAgents.ExecutorName then
      IO.pure(Left("unsupported-boundary"))
    else
      p.resources.executionProtection(admission.ownerBinding).flatMap {
        case nebflow.shared.ExecutionProtection.Unprotected =>
          nebflow.core.ExecutionCommitPort
            .admitHandle(p.resources.executionCommitPort, admission)
            .map(_.map(handle => p.copy(protectedExecution = Some(handle))))
        case _ => IO.pure(Left("unsupported-protected-parent"))
      }

  end admitProtected

  def spawnAgentActor(system: ActorSystem, p: SpawnParams): IO[ActorRef[AgentCommand]] =
    if p.protectedExecution.nonEmpty then p.resources.spawnAgentActor(system, p)
    else
      p.resources.executionProtection(p.sessionId).flatMap {
        case nebflow.shared.ExecutionProtection.Unprotected => p.resources.spawnAgentActor(system, p)
        case _ => IO.raiseError(new IllegalStateException("protected-or-unknown-execution-requires-recovery"))
      }

  /**
   * 子会话 WS 路由包装（node/dispatcher 会话进 subagent 面板的接线点，#28
   * 可观测缺口修复）。
   *
   * DelegateTool.routeWsSend 为 Delegate/SubTask 注入 rootSessionId + sessionId
   * （前端 sessionBgAgents 按 rootSessionId 归桶）+ nodeSessionId（子会话自身
   * id，popup/历史路由）。node/dispatcher 会话此前直接透传 engine 的 wsSendFn——
   * 事件要么到不了前端（启动挂载 wsSend=None → no-op），要么缺 rootSessionId
   * 归属键无法归桶。本包装补齐同一契约：
   * - rootSessionId：前端 sessionBgAgents 的归桶键（顶层根会话 id）
   * - sessionId：缺省时注入 rootSessionId（事件路由目标视图；Delegate 同款语义）
   * - nodeSessionId：已有则保留（toJson 已盖章自身会话），否则补子会话 id
   * - project（可选）：agentStart 帧注入项目名（Sub-Agents 面板项目徽标，
   *   2026-09-06 作者裁定）——仅 Project 域调用方（NodeEngine/ProjectActor）传值
   */
  def routeSubagentWsSend(
    base: Json => IO[Unit],
    rootSessionId: String,
    subagentId: String,
    project: Option[String] = None,
    taskId: Option[String] = None,
    taskTitle: Option[String] = None
  ): Json => IO[Unit] =
    json =>
      json.asObject match
        case Some(obj) =>
          // freshinstall-rootsessionid 批 M4（展示面非空才注入）：判据 = `rootSessionId`
          // **只有在非空时才可作为键出现**（空 = 该面显式缺失）。空串无条件下发会让
          // 前端 `||` 链把非法值洗白成看似正常的分桶键；前端对「键缺失」的兜底分支
          // 早已存在（main.js Defensive fallback），非新增兼容面。
          val withRoot =
            if rootSessionId.nonEmpty then obj.add("rootSessionId", rootSessionId.asJson) else obj
          // 已有 sessionId（如 usageUpdate 的自身会话 id）不覆盖——避免把
          // 子会话用量写入根会话的 sessionModelInfo；仅缺省时注入路由键。
          val withSession =
            if obj.contains("sessionId") then withRoot
            else withRoot.add("sessionId", rootSessionId.asJson)
          val withNodeSession =
            if obj.contains("nodeSessionId") then withSession
            else withSession.add("nodeSessionId", subagentId.asJson)
          // 项目归属（2026-09-06 作者裁定：面板 Flow 徽标旁标注项目名）——仅
          // agentStart（面板入口帧）注入：其余流事件（textDelta/toolStart/…）
          // 零载荷膨胀，前端也只从 agentStart 读 project。非 Project 域会话
          // （Delegate/SubTask 走 routeWsSend）不经过本包装 → 无 project 字段
          // → 前端不渲染徽标（恢复路径见 AgentRecord.project）。
          // Task attribution (taskbadge batch 2026-09-27: subagent panel task
          // badge) -- the same entry frame gets taskId + taskTitle injected (the
          // title is resolved once at spawn time by the caller via the ledger);
          // the injection criterion is independent of project's (each field is
          // injected when defined, never bound to the other), and an empty value
          // on the frontend = no badge rendered (same falsy contract as project).
          // (W1 provisional shim: params + injection ported verbatim from main's
          // taskbadge batch so main-side specs compile against the merged tree.)
          val finalObj =
            if obj("type").exists(_.asString.contains("agentStart")) then
              val withProject = project.fold(withNodeSession)(p => withNodeSession.add("project", p.asJson))
              val withTaskId = taskId.fold(withProject)(t => withProject.add("taskId", t.asJson))
              taskTitle.fold(withTaskId)(s => withTaskId.add("taskTitle", s.asJson))
            else withNodeSession
          base(Json.fromJsonObject(finalObj))
        case None => base(json)

  /**
   * Sub-Agents 面板实时终态帧（取消/终止实时刷新修复，2026-09-03）。
   *
   * 缺口：Project flow 会话（node-/dispatcher-）被取消注销（AgentControl
   * cancel / 面板 cancelAgent / TaskStuckWatcher giveUp / 观察桥 Failed+
   * Cancelled）时，后端此前不发任何面板可理解的事件——面板行由 agentStart
   * 创建、只被 agentDone 或会话级 done 清理，取消后 Processing 幽灵行滞留到
   * 浏览器刷新（activeAgents 快照重拉才消失）。
   *
   * 补发 agentDone 同构帧（agentId=会话 id；rootSessionId 归桶键、sessionId
   * 路由键、nodeSessionId 弹窗键由 routeSubagentWsSend 注入，与活体事件契约
   * 全同构）：前端零改动复用既有终态管线——agentDone 处理器 done 标记 + 2s
   * 移除 + cleanupBgAgentView，会话级 done 分支（node-/dispatcher- 前缀）立即
   * 删行。仅 Project flow 会话终态补发使用；Delegate/SubTask 自有事件链，勿用。
   */
  def emitSubagentPanelDone(wsSend: Json => IO[Unit], sessionId: String, rootSessionId: String): IO[Unit] =
    routeSubagentWsSend(wsSend, rootSessionId, sessionId)(
      Json.obj("type" -> "agentDone".asJson, "agentId" -> sessionId.asJson)
    )

  /** 共享 registry 注册（AgentRecord 统一构造；默认值 = AgentRecord 默认）。 */
  def registerAgent(
    resources: AgentRuntimePort,
    id: String,
    ref: ActorRef[AgentCommand],
    kind: AgentKind,
    rootSessionId: String,
    parentRef: Option[ActorRef[AgentCommand]] = None,
    startedAt: Long = 0L,
    lastActivityMs: Long = 0L,
    supervisorRef: Option[ActorRef[AgentEvent]] = None,
    parentSessionId: String = "",
    ownerBotId: Option[String] = None
  ): IO[Unit] =
    resources.agentRegistry.update { reg =>
      val inheritedBotId = ownerBotId
        .map(_.trim)
        .filter(_.nonEmpty)
        .orElse(AgentRecord.resolveBotIdFromRegistry(id, parentSessionId, rootSessionId, reg))
      reg + (
        id -> AgentRecord(
          sessionId = id,
          ref = ref,
          kind = kind,
          rootSessionId = rootSessionId,
          parentRef = parentRef,
          startedAt = startedAt,
          lastActivityMs = lastActivityMs,
          supervisorRef = supervisorRef,
          parentSessionId = parentSessionId,
          ownerBotId = inheritedBotId
        )
      )
    }

  /**
   * 共享 BackoffSupervisor adapter spawn(delegate/subtask 共用)。
   * 严格DAG第⑥步第三批A裁定(dwfq-5c7a31ea-1,R-C):方法体逐字迁
   * agent.SharedResources.spawnSupervisedAdapter(resources 以 this 代入);
   * 此处一行委托,零行为差。childSpawnFn 用 spawnAgentActor(withTracking=false)
   * 重建——与旧 childSpawnFn 的 AgentActor 构造逐一对应。
   */
  def spawnSupervisedAdapter(
    system: ActorSystem,
    params: SpawnParams,
    childRef: ActorRef[AgentCommand],
    childName: String,
    description: String,
    agentName: String,
    subagentId: String,
    parentSessionId: String,
    initialPrompt: String,
    source: String,
    extraMetadata: JsonObject = JsonObject.empty,
    wsSend: Option[Json => IO[Unit]] = None
  ): IO[ActorRef[AgentEvent]] =
    params.resources.spawnSupervisedAdapter(
      system = system,
      params = params,
      childRef = childRef,
      childName = childName,
      description = description,
      agentName = agentName,
      subagentId = subagentId,
      parentSessionId = parentSessionId,
      initialPrompt = initialPrompt,
      source = source,
      extraMetadata = extraMetadata,
      wsSend = wsSend
    )
  end spawnSupervisedAdapter
end NodeRunner
