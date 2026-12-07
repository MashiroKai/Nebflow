package nebflow.core.project

import cats.effect.*
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import nebflow.actor.*
import nebflow.core.AgentRuntimePort
import nebflow.core.entity.EntityLoader
import nebflow.core.node.NodeRunner
import nebflow.core.plugin.{PluginMcpManager, PluginRegistry, PluginsConfig}
import nebflow.core.skill.SkillService
import nebflow.core.tools.BgTaskRegistry
import nebflow.shared.{Message, NebflowLogger, PathUtil}

import scala.concurrent.duration.*

// 严格DAG第⑥步第三批A裁定(dwfq-5c7a31ea-1,M1/M6):定位器字段窄化
/**
 * NodeEngine —— 节点执行内核（#28 阶段 0，方案 §2.7 + §3.1）。
 *
 * 职责：
 * 1. spawn 节点 agent（NodeRunner 共享内核；sessionId = "node-<uuid>"，干净上下文、
 *    leaf、无记忆无持久会话；projectRoot = worktree 或工作区）
 * 2. 结果捕获（bridge actor + Deferred）：节点 agent 完成 → 其最终输出文本即结果
 *    （无 FlowReport/verdict/slots）→ 写节点 result（持久化）+ status=completed +
 *    ttlExpireAt=+24h → 沿 out 投递
 * 3. 投递（§2.7）：out=节点 → 下游 deliveredTo 记录 + barrier 归零启动下游（输入 =
 *    task 上下文 + 各上游 result 带 === Node <name> === 头）；out=Nebula →
 *    ImmediateInput("[Node '<name>' completed]\n<result>", source="node") 投根会话；
 *    out=null → 结果保留（接线后从活动/归档自动投递）；failed →
 *    ImmediateInput("[Node '<name>' failed]\n<err>")
 * 4. NodeCancel：运行中节点 → cancel 信号 → 停 agent + status=cancelled（不投递）
 *
 * 硬约束：不设运行超时（TaskStuckWatcher 10min 零活动兜底）；节点无 Mail 身份。
 */
class NodeEngine(
  val store: FlowMapStore,
  private[project] val system: ActorSystem,
  private[project] val resources: AgentRuntimePort,
  val wsSendFn: Json => IO[Unit],
  private[project] val workspace: String,
  val rootSessionId: String,
  /** 项目名：Node 完成通知蓝气泡 header 第二段（NODE · <项目名> · <节点名> · <状态>）。 */
  val projectName: String,
  /** WS 事件推送（type → payload 载体）。 */
  private[project] val emitEvent: (String, String, Json) => IO[Unit],
  /**
   * 产物完整性闸门的 git 执行器（audit 20260905）：默认真实 git 只读命令；
   * spec 注 stub。闸门本体与 kill-switch 见 CompletionGate。
   */
  private[project] val gateRunner: CompletionGate.GitRunner = CompletionGate.defaultRunner,
  /**
   * 节点完成闸等待总上限兜底（bgtask-completion-gate 批）：单个 bg 等待期超过
   * 此值 → 节点 failed+注明（防通知链断裂永久悬挂）。默认 Defaults.BgGateWaitTimeoutMs
   * （system prop nebflow.bgtask.gate.timeoutMs 可调）；spec 注小值验红。
   */
  private[project] val backgroundWaitCapMs: Long = nebflow.shared.Defaults.BgGateWaitTimeoutMs,
  /**
   * 项目任务板 store（TaskBoard 批 2 §3a）：节点 buildInput 头部板块数据源；
   * None = 该项目无板（节点注入整块省略）。mount 时传入。
   */
  val board: Option[TaskBoardStore] = None,
  /** 项目目标行来源（TaskBoard 批 2 §3b：ProjectDef.description；None 整行省略）。 */
  val projectGoal: Option[String] = None,
  /**
   * 会话默认设备（跨设备项目挂载批 2026-10-25）：设备项目挂载时由 mount 注入
   * （origin 设备名）——节点/loop 会话的 Bash/Read/Write/Edit/Glob/Grep 六件在
   * 调用未显式带 `device` 时**默认路由到该设备**（消费点 =
   * AgentSessionExecution.executeToolInner；显式 `device="local"` 恒本机）。
   * None = 本机项目（现状零变化）。
   */
  val sessionDevice: Option[String] = None,
  /**
   * 会话默认设备的 workspace（设备本盘绝对路径，如 `C:\Users\name\stand`）：Bash
   * 经设备通道下发时注入为对端会话初始 cwd（「派发任务的命令 cwd 指向设备
   * workspace」——对端接收面 params.cwd → ToolContext.sessionCwd）。节点首条消息
   * 的 `[device workspace]` 行同源本值。None = 本机项目（现状零变化）。
   */
  val sessionDeviceWorkspace: Option[String] = None,
  /**
   * dispatch-notify 触发通道覆盖（取消静默死锁修复批 R1，测试接缝）：Some 时取代
   * 真实触发链（ProjectRuntimeRegistry → ProjectActor.TriggerDispatcher）——spec
   * 用它捕获**通知文本原文**断言「cancelled 专属处置指引」。生产调用点零传参
   * （默认 None = 真实链，零行为变化）。
   */
  notifyTriggerOverride: Option[String => IO[Unit]] = None,
  /**
   * dispatch-notify **投递目标**覆盖（P0 投递地址批 2026-11-02，与
   * `notifyTriggerOverride` 同族接缝但语义不同）：`None`（缺省 / per-project 引擎）=
   * 逐字节旧行为——投给项目分发器（[[DispatchNotify.defaultTrigger]] 链）；
   * `Some(t)` = 投给 `t`（[[DelegateFlowHosts.mount]] 恒传
   * `delegate-creator:<delegateId>` + `DelegateNotify.inject` ——通知投给**创建者
   * delegate 本人**）。探针 false（creator 不 live）⇒ 件**滞留**（不 markSent，留补投
   * 候选集），**绝不旁路回项目分发器**；探针 true ⇒ 照旧 markSent + 既有审计行。
   */
  notifyDeliveryTarget: Option[DispatchNotify.DeliveryTarget] = None,
  /**
   * 完成门腿 1 开关（noderpt 批 A 段 2026-09-11；缺省面 T4 批 2026-11-04 翻转）：
   * 后台任务存活是否拦节点终态化。None = 现读 `Defaults.BgGateCompletionHold`
   * （生产默认 **true = 默认保结果**：查 `BgTaskRegistry.waitingFor` 并 hold，任务
   * 全部完成后自动续；要丢弃必须显式 `-Dnebflow.bgGate.completionHold=false` 或
   * `nebflow.json` 同名键经启动面转成 `-D`）；Some = spec 显式注入（避开全局 prop
   * 的跨 suite 污染，
   * 测试矩阵双态各一条）。
   */
  bgGateCompletionHold: Option[Boolean] = None,
  /**
   * 完成门腿 2 开关（noderpt 批 A 段；**休眠旋钮**——申报槽闸的放行面检查已随
   * 终态申报工具通道整体退役后，本参数仅作 spec 构造面兼容保留，生产路径不再读）。
   * None = 现读 `Defaults.NodeReportCompletionHold`；Some = spec 注入。
   */
  reportGateHold: Option[Boolean] = None,
  /**
   * 终态延迟销毁窗口（noderpt 批 B 段 2026-09-11 作者裁定「一律存活 30 分钟再销毁」）：
   * None = 现读 `Defaults.NodeDestroyWindowMs`（生产默认 30min）；Some = spec 注入
   * （压到 0/秒级，避开全局 prop 的跨 suite 污染——`bgGateCompletionHold` 同款接缝）。
   */
  destroyWindowMs: Option[Long] = None,
  /**
   * 静默/去抖窗口生效值（M4，b64 批 2026-09-13）：project.json 的 `notify.quietMs`
   * （键名为对外冻结命名），由挂载面经 `NotifyPolicy.parseQuietMs` 校验后注入
   * （缺键 = 缺省 5s；超限 ⇒ 挂载面 fail-fast，**不截断**）。None = 现读缺省值
   * （`NotifyPolicy.NotifyQuietMsDefaultMs`），spec 注入用于确定性断言。
   */
  notifyQuietMs: Option[Long] = None,
  /**
   * mount-stalled **告警升级**间隔覆盖（engine-defects 批 #85，2026-09-15；接缝形态
   * 与 `destroyWindowMs` / `notifyQuietMs` 同款）：None = 现读
   * [[nebflow.shared.Defaults.StallReNotifyMs]]（生产默认 10min）；Some = spec 显式
   * 注入毫秒级窗口做确定性断言（**避开全局 prop 的跨 suite 污染**——本工程测试 JVM 下
   * `sys.props.update` 与 `System.setProperty` **写入后同进程读回均为空**（实测
   * `Obtained: None` / `Obtained: null`）⇒ 用 prop 做 spec 注入口会**静默失效**，
   * 断言只会看到默认值；故走构造器接缝）。
   */
  stallReNotifyMs: Option[Long] = None,
  /**
   * root 通道通知打包窗生效值（notifybatch 批 2026-09-18）：None = 现读
   * [[nebflow.shared.Defaults.RootNotifyQuietMs]]（生产默认 5s）；Some = spec 显式注入
   * （`notifyQuietMs` / `destroyWindowMs` / `stallReNotifyMs` 同款接缝——本工程测试 JVM 下
   * `sys.props`/`System.setProperty` **写入后同进程读回为空** ⇒ 用 prop 做 spec 注入口会
   * 静默失效；`Some(0)` = 关窗，逐条等价旧行为）。
   */
  private[project] val rootNotifyQuietMs: Option[Long] = None,
  /**
   * root 通道打包条数上限生效值（同上接缝形态）：None = 现读
   * [[nebflow.shared.Defaults.RootNotifyBatchMax]]（生产默认 10）。
   */
  private[project] val rootNotifyBatchMax: Option[Int] = None,
  /**
   * 🔴 **Uplink fail-closed gate** (taskunify merge batch 2026-09-24 · ruling T ·
   * implplan §10.4): `None` = read
   * [[nebflow.shared.Defaults.TaskLedgerUplinkFailClosed]] (**production default false =
   * legacy behaviour byte-for-byte**); `Some(true)` = enabled (every uplink without an
   * attribution fingerprint is refused + double trace). Specs inject through this
   * constructor seam — same reason as `stallReNotifyMs`. (W1 provisional shim:
   * parameter surface ported from main so main-side specs compile; the uplink
   * refusal face that consumes it lands with the owning wave.)
   */
  taskLedgerUplinkFailClosed: Option[Boolean] = None,
  /**
   * Loud-alert window effective value (same seam): None = read
   * [[nebflow.shared.Defaults.TaskLedgerUplinkLoudAlertFirstN]]. (W1 provisional
   * shim: same surface-only port as above.)
   */
  taskLedgerUplinkLoudAlertFirstN: Option[Int] = None,
  /**
   * **S19① 通知目标形态**（N1 刀3 · 设计 v3 §7.1；候裁 v3-⑨ 分发器代裁照落）：
   * `ProjectRoot`（缺省）= 既有 per-project 面——root 通道目标 = 项目根会话，行为
   * **逐字节不变**；`CreatorDelegate` = delegate 作用域面——root 通道（out=Nebula
   * 腿：完成/failed/补投六路同入口 [[NodeDelivery.offerRootNotify]]）的投递目标 =
   * **创建者 delegate 本人**（[[nebflow.core.delegate.DelegateNotify.NotifyRule]]
   * .Target=creator-delegate；通道 ImmediateInput 不变——v3「改的是目标不是通道」）。
   * delegate 宿主（[[DelegateFlowHosts.mount]]）恒传 CreatorDelegate 且
   * rootSessionId 已 = delegate 自己（刀1 自根），故投递行为与刀1 逐字节一致；本参
   * 把它从「事实如此」升格为「显式规则」：每次 root 通知 offer 落一行
   * [[NotifyRedirectedEventType]] 审计（v3 §7.1「落真＝EventLog 留痕」），creator 不
   * live = Parked 滞留零旁路（⑬A：不改投 Nebula、不建第二上送；补投扫描保留候选）。
   */
  private[project] val notifyTargetKind: NodeEngine.NotifyTargetKind = NodeEngine.NotifyTargetKind.ProjectRoot,
  /**
   * S19① 审计行的事件流锚点覆盖：None = [[workspace]]（引擎既有锚——与 retry /
   * node-message 等引擎审计行同源）；delegate 宿主传 `Some(基工作区)`（刀1 审计腿
   * 同款判据：作用域审计寿命必须长于 worktree 座位——座位可被 cleanup 拆除，基
   * 工作区 `.nebflow` 常驻）。只服务 [[NodeDelivery.notifyRedirectAudit]] 一条腿。
   */
  private[project] val notifyAuditWorkspace: Option[String] = None,
  /**
   * **delegate 作用域引擎**标记（jev-plugins 批 #1226 · S9 扩面）：`false`（缺省，
   * per-project 面）= 逐字节旧行为——节点空声明即空注入，分配面零参与；`true`
   * （[[DelegateFlowHosts.mount]] 恒传）= 节点 `plugins` **空声明**时走分配面
   * （[[PluginInjection.forNode]]——delegate spawn ＋ flow/链每步 spawn 是分配
   * 触发点全集；声明集在场仍恒为权威，派发许可判定点在落库时刻的既有口径不变）。
   */
  val delegateScope: Boolean = false,
  /**
   * 显式目标项目作用域（`DelegateFlowHosts.mount` 传入 `project: Option[String]`；
   * `None` 且 `delegateScope = true` 表示无归属项目的通用 delegate，仅可见通用插件；
   * per-project 引擎缺省回落 `Some(projectName)`）。
   */
  val projectScope: Option[String] = None
) extends NodeCanceller
    with NodeRecovery
    with NodeDelivery
    with NodeGating
    with NodeLoopRunner
    with NodeCompletion
    with NodeStarter:
  private[project] val logger = NebflowLogger.forName("nebflow.node.engine")

  def effectiveProjectScope: Option[String] =
    projectScope.orElse(if delegateScope then None else Some(projectName))

  /**
   * **属主边槽**（面板代际层级批 2026-11-06 · design 裁定 A②）：本项目「当前分发器」
   * 会话 id——node-/loop 会话注册 AgentRecord 时 `parentSessionId` 的唯一读取源。
   * 写点唯一 = `ProjectActor.spawnDispatcher` 注册区（spawn 事务区，先于任何节点
   * spawn；分发器单例化裁定保证同项目活分发器至多一个，槽覆写即「当前分发器」）；
   * 清点 = `ProjectUnmount.removeMountFace`（卸载面显式归零）+ 引擎重启自然归零
   * （纯内存态，无持久化）。`None` = 本项目当前无在册分发器（纯引擎流 root 直启 /
   * 重启后 crash-recovery 续跑）⇒ 注册点兜底 `parentSessionId = rootSessionId`
   * （depth 1 降级，回执声明项）。body val + `Ref.unsafe`：构造签名零改动
   * （mount / DelegateFlowHosts 双构造面原样）。
   */
  private[project] val dispatcherSlot: Ref[IO, Option[String]] = Ref.unsafe[IO, Option[String]](None)

  /**
   * Uplink fail-closed effective value (re-read on every check; there is no online flip
   * route ⇒ changing the prop in production requires a host restart).
   */
  private def uplinkFailClosedEnabled: Boolean =
    taskLedgerUplinkFailClosed.getOrElse(nebflow.shared.Defaults.TaskLedgerUplinkFailClosed)

  /**
   * In-process count of uplink refusals (used **only** for the "first N loud alerts"
   * window; the persistent criterion face is the event file, which does not depend on this
   * counter).
   */
  private val uplinkRefusals: java.util.concurrent.atomic.AtomicLong =
    new java.util.concurrent.atomic.AtomicLong(0L)

  /**
   * 🔴 **Uplink attribution gate (the common precondition of U1–U7; ruling T's single
   * mechanism point)**.
   *
   * Semantics: when a node's **attribution cannot be resolved** (no `taskId` fingerprint),
   * that node's uplink notifications are **all refused** (Q2ⓐ strict fail-closed, no grace
   * period, no exemption). Returns `true` = **allowed**, `false` = already refused.
   *
   * 🔴 **Double trace + the three text elements (criteria 10.4.4/10.4.5 · ruling T ⓑ)**:
   *   ① **event face** = one [[FlowMapEventLog.UplinkRefusedType]] (`grep uplink-refused`);
   *   ② **log face** = one WARN (plus an extra ALERT inside the window, prefix
   *      `[UPLINK-REFUSED]`);
   * ③ that same text carries the **node id** ∧ the **refusal reason**
   *      (`no-attribution`) ∧ the **way out** (`register-attribution` / fix the
   *      `taskId` / `Flow Map` / `manual`).
   * **Silence is forbidden, and a log line alone is forbidden** — criterion 10.4.5 states
   * plainly "log only, no event face = red".
   *
   * 🔴 **One refusal ⇒ exactly one event** (criteria 10.4.1/10.4.2): **no same-key window
   * suppression, no merging** ("two in a row ⇒ two events" is a hard criterion; this is
   * **deliberately different** from `enqueueRootNotify`'s merging semantics).
   *
   * `kind` = the uplink class (`failed` / `completed` / `landing` / `redelivery`).
   * 🔴 **The landing/merge class must carry `landing`** (the
   * core of criterion 10.4.3: `grep uplink-refused | grep -c 'landing' >= 1`).
   *
   * A node's own terminal result is carried by its final assistant text at the
   * session-completion point and **never passes through this function**.
   */
  private[project] def uplinkAllowed(node: NodeDef, kind: String): IO[Boolean] =
    if !uplinkFailClosedEnabled then IO.pure(true)
    else if node.taskId.exists(_.trim.nonEmpty) then IO.pure(true)
    else
      val n = uplinkRefusals.incrementAndGet()
      val reason = "no-attribution"
      val way =
        "register-attribution/fix the node's taskId; visibility stays via the Flow Map"
      val loud = taskLedgerUplinkLoudAlertFirstN
        .getOrElse(nebflow.shared.Defaults.TaskLedgerUplinkLoudAlertFirstN)
      val text =
        s"Node '${node.name}' (${node.id}) uplink REFUSED [kind=$kind reason=$reason] — this node has no task " +
          s"attribution fingerprint (taskId), so its $kind notification cannot be attributed to a task and was not delivered. " +
          s"Way out: $way."
      FlowMapEventLog
        .append(
          workspace,
          projectName,
          node.id,
          FlowMapEventLog.UplinkRefusedType,
          FlowMapEventLog.uplinkRefusedSummary(node.id, node.name, kind, reason, way),
          chainId = node.chainId
        )
        .handleErrorWith(e => logger.warn(s"uplink-refused audit append failed: ${e.getMessage}")) *>
        (if loud > 0 && n <= loud then
           logger.warn(s"[UPLINK-REFUSED] $text (refusal #$n of the first $loud — significant alert window)")
         else logger.warn(text)) *>
        IO.pure(false)

  /** 完成门腿 1 生效值（每次判定现读；无在线翻转路由 ⇒ 生产侧改 prop 需重启宿主）。 */
  private[project] def bgGateHoldEnabled: Boolean =
    bgGateCompletionHold.getOrElse(nebflow.shared.Defaults.BgGateCompletionHold)

  /** 完成门腿 2 生效值（同上，现读）。 */
  private[project] def reportGateHoldEnabled: Boolean =
    reportGateHold.getOrElse(nebflow.shared.Defaults.NodeReportCompletionHold)

  /** 终态延迟销毁窗口生效值（现读；spec 走构造入参注入）。 */
  private[project] def destroyWindowDurationMs: Long =
    destroyWindowMs.getOrElse(nebflow.shared.Defaults.NodeDestroyWindowMs)

  /**
   * Retry-cap escalation router（P2 RetryCap）：failed 节点自动回跳预算耗尽时的
   * 升级通道。escalateFailed = 本引擎的 [[enqueueRootNotify]]（eventType="failed"）。
   * ⚠ notifybatch 批（2026-09-18）：通道走**打包入口**（决策②「异常类一并合并、
   * 不单列」）——`nodeId=None`（fire-and-forget，不记账）语义逐字未变，只是投递节拍
   * 由 root 通道打包窗统一（单件场景文本逐字不变）。
   */
  private[project] val feedbackRouter: FeedbackRouter = new FeedbackRouter(
    projectName = projectName,
    workspace = workspace,
    escalateFailed = (text, nodeName) => enqueueRootNotify(text, nodeName, NodeLifecycle.Failed)
  )

  /**
   * dispatch-notify 通道（2026-09-05 批接线 completion；2026-09-07 批接线 failed；
   * 取消静默死锁修复批 2026-09-10 接线 cancelled/R1）：
   * 节点终态结果回流分发器的单一通知入口（completion 查 notifyDispatcher flag；
   * failed/cancelled 不查——异常低频事件拓扑主人全知情；防循环+预算独立分账+
   * 窗口熔断+持久去重见 DispatchNotify）。挂接点四处：completedNode 尾部 +
   * deliverFailed 尾部直触发 + **cancelNode 尾部（R1）** + ProjectActor.TtlTick 周期补投。
   */
  private[project] val dispatchNotify: DispatchNotify = DispatchNotify.forEngine(
    store,
    workspace,
    projectName,
    rootSessionId,
    // notice 语义（监督通报，非终态改判）：预算耗尽时节点保持 completed。
    // notifybatch 批（2026-09-18）：改走 root 打包入口（异常/监督通报同窗打包，决策②）。
    escalate = (text, nodeName) => enqueueRootNotify(text, nodeName, DispatchNotify.NoticeEventType),
    emitUpdated = emitUpdated,
    triggerOverride = notifyTriggerOverride,
    // P0（投递地址批 2026-11-02）：投递目标覆盖——None = 项目分发器（逐字节旧行为），
    // Some = 链属主 delegate（作用域引擎由 DelegateFlowHosts.mount 注入）。
    deliveryTarget = notifyDeliveryTarget,
    // M4（b64 批）：`notify.quietMs` → 打包/静默窗口（缺省 5s，上界 60s 由挂载面校验）。
    windowMs = notifyQuietMs.getOrElse(NotifyPolicy.NotifyQuietMsDefaultMs)
  )

  /** 运行中节点 → cancel 信号（NodeCancel 用）。 */
  private[project] val running: Ref[IO, Map[String, Deferred[IO, Unit]]] =
    Ref.unsafe[IO, Map[String, Deferred[IO, Unit]]](Map.empty)

  /**
   * NodeMessage 注入链（20260905 机制批，作者裁定②）：running 节点 nodeId →
   * sessionId 活映射。runWithAgent 在飞登记时与 running 表同步置位、清理段
   * 同步移除——sendNodeMessage 据此定位节点会话 actor 发 ImmediateInput
   * （turn 边界 drain 既有基建：pendingImmediateInputs + TurnBoundaryDrains
   * .drainHead + CompactionQueueStore 压缩窗口保全，全部复用零重造）。
   * 无映射 = 会话已终结（裁定②竞态兜底入口：回退记录追加「注入未达」）。
   */
  private[project] val nodeSessions: Ref[IO, Map[String, String]] =
    Ref.unsafe[IO, Map[String, String]](Map.empty)

  /**
   * boot 恢复排队集（crash-recovery 批 2026-09-07）：快段已认领（翻 Pending）但慢段
   * 尚未 startNode(resume) 的节点 id——settleRunnableSweep 对其跳过（资格回扫的
   * 新鲜启动会与续跑竞速，CAS 裁决虽不双 spawn 但恢复降级为无 transcript 的全新重
   * 跑）。进程内 boot 生命周期状态：慢段逐节点认领前移除；慢段异常（节点级
   * handleErrorWith）后该节点回归正常 pending 池，settle 回扫以新鲜路径兜底启动
   * （R4 降级语义——恢复优先、收殓兜底）。
   */
  private[project] val bootRecoveryQueue: Ref[IO, Set[String]] =
    Ref.unsafe[IO, Set[String]](Set.empty)

  /**
   * 缺口4（2026-09-04 重复投递去重）：同 (identity, status) 60s 窗口内重复
   * Nebula 通知抑制——进程内时间窗 map（固定窗，顺路淘汰过期条目）。与 V8
   * nebulaDeliveredAt 账本**正交**：账本管跨重启 at-least-once（持久化，管
   * 「结果是否到达过 Nebula」），本表管秒级抖动（内存，管「同一通知短窗内
   * 重复轰炸」——09-03 ProjectCreate 合并回报三连投实证）。窗口内重复被抑制
   * 时仍 markNebulaDelivered，账本一致性不破坏。identity = nodeId（无 nodeId
   * 的 fire-and-forget 通道用 nodeName——escalate 各节点独立窗口）。
   */
  private[project] val recentRootDeliveries: Ref[IO, Map[(String, String), Long]] =
    Ref.unsafe[IO, Map[(String, String), Long]](Map.empty)

  /**
   * Pre-W1 name for [[recentRootDeliveries]] -- the same `Ref` instance, so the
   * dedup window table keeps exactly one source (the PR-side rename is a pure
   * rename; see `git log -SrecentRootDeliveries`).
   */
  private[project] val recentNebulaDeliveries: Ref[IO, Map[(String, String), Long]] = recentRootDeliveries

  /**
   * **取代面跨调用判据（R2/R3，chaincancel 批 2026-09-17）**：本进程内「由级联/链级
   * 取消腿取消」的节点集。
   *
   * 为什么必须有它（而不是只靠 `suppressTargets` 形参）：级联腿对**有在飞 fiber** 的
   * running 成员只发取消信号，其 `cancelled` 终态由**既有的桥/收殓腿**异步落盘，届时
   * 走的是默认参数（`suppressTargets = ∅`）——没有本集，那条腿会给**已取消**的下游补打
   * `pendingSuccession` 噪标（正是 `detachCancelledUpstream` 头注禁止的「打标 + 紧接
   * 取消」自相矛盾态，判据 M3）。`detachCancelledUpstream` 对本集成员**不打标**。
   *
   * 生命周期/上界：进程内、只增不缩（无持久化、无需持久化——它只服务于同一进程内
   * 秒级的异步终态腿）。FIFO 上界 [[NodeEngine.CascadeSuppressCap]]（超限丢最旧）：
   * 正常情况下成员在写入后数秒内就完成摘除，上界只为防长跑进程无界增长；被逐出者
   * 最坏后果 = 已取消下游被补一条噪标（零功能影响，非安全面）。
   *
   * 零回归：默认空集 ⇒ `cancelNode` / `reapStaleRunning` / `NodeCancel` 工具 / 面板
   * 会话键等既有腿**逐字零改动**（Z4）。
   */
  private[project] val cascadeCancelledIds: Ref[IO, List[String]] = Ref.unsafe[IO, List[String]](Nil)

  /**
   * 死会话 running 周期对账（僵尸收敛批 2026-09-06；ProjectActor.TtlTick 30s 驱动
   * ——复用既有心跳点零新调度器，与 settleRunnableSweep 同族）。对每个 status=Running
   * 节点做死会话判定。
   *
   * 🔴 **killruling 批（2026-09-23 作者裁定 #19）改判**：命中的死者**不再自动收敛
   * failed**——改走 [[autoFailDeadRunning]] 的**降档处置**（只提醒：写
   * `dead-session-reaped` + `node-session-dead-reminder` + barrier 告警腿；节点保持
   * `Running`，处置交人工）。判定口径（作者 2026-09-06 裁定：收敛必须以「可证明无活会话
   * 且 无在途后台任务」触发）**逐字未变**——变的是命中后的动作（判死 → 提醒）。
   *   - 活会话 = nodeSessions(sessionId) 在 agentRegistry 有记录（agent 已 spawn 且
   *     未清理）——有记录即视为活（保守，宁可漏一期不可误杀）；
   *   - nodeSessions 无映射 = 会话未登记/登记已清（重启内存清空 / 翻转即崩溃於登记
   *     前）→ 用 running 表再判：无在飞 fiber（running 表无此节点）才收敛（有 fiber
   *     却无 nodeSessions 是异常带，保守不收敛）；
   *   - 记录缺失但过了 spawn 窗口（StaleSpawnGraceMs）→ 判死（fiber 已死未登记
   *     agent，而非刚启动的 spawn 窗口内）；
   *   - 「无在途后台任务」= BgTaskRegistry.waitingFor(sessionId) 为空——非空 = 设计
   *     内等待后台任务（节点按设计保持 running，**不得收敛/提前结算**——作者红线，
   *     禁把「等待后台任务」当 bug 提前结算）。
   * 不误杀活会话：registry 有活记录 / waitingFor 非空 → 一律跳过。
   *
   * noderpt 批 A 段（2026-09-11 代裁 6）：判据**原样保留**（bg 等待不算死），只补
   * 「在事件里标出该态节点供人监督」——命中该豁免时单发一条
   * [[NodeEngine.DeadSessionBgCompletionEventType]] 事件（进程内每节点一条，防 30s 节拍刷屏）。
   */
  def settleStaleRunningNodes(): IO[Unit] =
    store.snapshot.flatMap { s =>
      s.nodes.values
        .filter(_.status == NodeLifecycle.Running)
        .toList
        .filterA { n =>
          val deadSession: IO[Boolean] =
            nodeSessions.get.map(_.get(n.id)).flatMap {
              case None =>
                running.get.map(m => !m.contains(n.id))
              case Some(sid) =>
                resources.agentRegistry.get.map { reg =>
                  val pastSpawnWindow =
                    n.startedAt.exists(st => System.currentTimeMillis() - st > NodeEngine.StaleSpawnGraceMs)
                  !reg.contains(sid) && pastSpawnWindow
                }
            }
          deadSession.flatMap {
            case false => IO.pure(false)
            case true =>
              nodeSessions.get.map(_.get(n.id)).flatMap {
                case Some(sid) =>
                  BgTaskRegistry.waitingFor(sid).flatMap {
                    case waiting if waiting.nonEmpty =>
                      markDeadSessionBgCompletionExemption(n, sid, waiting).as(false)
                    case _ => IO.pure(true)
                  }
                case None => IO.pure(true)
              }
          }
        }
        .flatMap { zombies =>
          zombies.traverse_ { z =>
            autoFailDeadRunning(
              z.id,
              // 🔴 killruling 批（2026-09-23 裁定 #19）：本 err 文案**同批改**——原为
              // 「auto-converged to failed by dead-session watchdog」，降档后该腿**不再
              // 写终态**，留着会与 `dead-session-reaped` 的新文案自相矛盾（判据面：
              // 「无自动判定 ⇒ 文案不得声称已判定」）。改后只陈述事实（会话死 + 无在飞
              // 后台任务 = 判定输入），处置由 `autoFailDeadRunning` 的降档腿表达。
              "node session dead (no live session, no in-flight background task) — dead-session watchdog reminder leg (no auto-fail, node kept Running)"
            )
          }
        }
    }

  /** 死会话 background-task 豁免留痕单发记账（nodeId 集合，进程内一次）。 */
  private val bgCompletionExemptNotified: Ref[IO, Set[String]] = Ref.unsafe[IO, Set[String]](Set.empty)

  /**
   * J1 形态的**单发**事件留痕（`worktree-missing`；取证件 §6.1 建议 4）：节点声明的
   * worktree 裸名在权威位置与顶层存量**两处均不存在** ⇒ 写一行事件 + 一行 WARN。
   * 同名只写一次（避免每轮扫描刷屏）；**零行为变更**（不终态化、不改状态）。
   */
  private[project] val worktreeMissingNoted = Ref.unsafe[IO, Set[String]](Set.empty)

  /**
   * 代裁 6「在事件里标出该态节点供人监督」：`settleStaleRunningNodes` 命中
   * 「死会话 + 仍在途后台任务」豁免时单发一条留痕（判据本身原样保留——bg 等待不算死）。
   */
  private def markDeadSessionBgCompletionExemption(
    node: NodeDef,
    sessionId: String,
    waiting: List[BgTaskRegistry.ActiveTask]
  ): IO[Unit] =
    bgCompletionExemptNotified.modify(s => if s.contains(node.id) then (s, false) else (s + node.id, true)).flatMap {
      case false => IO.unit
      case true =>
        FlowMapEventLog.append(
          workspace,
          projectName,
          node.id,
          NodeEngine.DeadSessionBgCompletionEventType,
          s"dead-session node kept Running (background-task exemption): ${waiting.size} background task(s) still " +
            s"in flight (${waiting.map(t => s"'${t.description}'").mkString(", ")}) — not reaped, needs human supervision"
        ) *>
          logger.warn(
            s"Node '${node.name}' (${node.id}) session '$sessionId' looks dead but still owns ${waiting.size} " +
              "in-flight background task(s) — kept Running for human supervision (background-task exemption, no auto-convergence)"
          )
    }

  /**
   * 死会话 running 节点的**提醒腿**（killruling 批 2026-09-23 作者裁定 **#19**「降档」）。
   *
   * 改判前：`autoFailDeadRunning` 把死会话 running 节点收敛成 `failed` 终态 + 投递失败
   * 通知（`deliverFailed`）。作者裁定降档：**不写终态**（复用 #30 L3 挂起腿形态 = 停旧
   * 会话 / 节点留 `Running`）、`deliverFailed` 同删、`checkBarriersNow` 改**告警腿**
   * （只告警不终态化，与 #27 mount-stalled 同族）。
   *
   * 🔴 顺序义务（令第 6 条「**先补提醒覆盖再降档**」，裸降档 ⇒ dead-session 节点永久挂）：
   * 本腿 = 降档后的**覆盖补齐件**——写 `node-session-dead-reminder` 事件 + `logger.warn`：
   * **只提醒、永不判死、
   * 永不上报失败、永不杀进程或会话**（节点保持 Running 等人工处置）。
   *
   * 🔴 `private[project]`（not `private`）because the single caller that remains after the
   * killruling #19 downgrade lives in the `NodeCanceller` trait (`autoFailDeadRunning`):
   * the class-private form is invisible across the split and would force a duplicate
   * reminder leg — one reminder implementation, reachable from the trait that needs it.
   */
  private[project] def remindDeadSession(node: NodeDef, sessionId: String, err: String): IO[Unit] =
    FlowMapEventLog.append(
      workspace,
      projectName,
      node.id,
      NodeEngine.NodeSessionDeadReminderEventType,
      s"dead-session node kept Running (session '$sessionId' has no live session) — needs human supervision; " +
        s"no auto-fail, no delivery: ${err.take(160)}"
    ) *>
      logger.warn(
        s"Node '${node.name}' (${node.id}) session '$sessionId' is dead — kept Running, reminder only " +
          "(no failed convergence, no failed delivery)"
      )

  private[project] def suspendLog(sessionId: String, nodeId: String): Unit =
    logger.info(
      s"[stuck-recovery] session $sessionId suspended (actor stopped, node $nodeId left Running — NOT terminalized; " +
        "the L3 recovery leg will CAS it back to Pending and resume from the transcript breakpoint)"
    )

  /**
   * 判词闸**回退告警**单发记账（下游 id → 上次留痕的持有者 key 序列）——
   * 同一 (下游, 持有者+判词) 组合只留一条，防每启动路径刷屏。
   */
  private[project] val verdictGapLogged: Ref[IO, Map[String, List[String]]] =
    Ref.unsafe[IO, Map[String, List[String]]](Map.empty)

  /**
   * 死链 / RISKY 链引用**单发记账**（nodeId → 上次留痕的文案）：`depsSatisfied` 在资格回扫 /
   * 启动腿被高频调用，而判据是**声明式状态查询**（幂等）⇒ 无去重会每次调用都打一行。
   * 与 [[verdictGapLogged]] 同款形态（`deps` 文案变化时再留一条，同形态不刷屏）。
   */
  private[project] val deadChainWarned: Ref[IO, Map[String, String]] =
    Ref.unsafe[IO, Map[String, String]](Map.empty)

  // ── LoopNode 执行（LoopNode 批 2026-09-06，主设计 §2.2 状态机 + §2.4 异常路径）──
  //
  // LoopNode 语义（作者 13 条红线，主设计 §2）：
  //  - worker/verify 双会话**贯穿节点存续期**（裁定 B 2026-09-03 00:59）：首轮 spawn、
  //    跨轮同会话注入续跑、终态（PASS 投递 /failed/cancelled）双会话一并销毁。
  //  - worker 会话生产 → verify 会话校验：PASS → completeNode（投递 worker 最终产出
  //    原文，§2.2 裁定建议）。FAIL → 打回 worker（输入恒定，同会话注入返工模板二）
  //    重跑；达 maxRounds(K) 仍未 PASS → 终态（failNode，§2.5 轮级兜底）。
  //  - 打回输入恒定：返工输入只含【LoopNode 返工 · 第 N 轮】+ 新意见 + 协议脚注，
  //    不重复注入产出全文/历史（持久会话模型收益，§2.2 模板二——「重跑≠改需求」）。
  //  - LoopGuard（turn 级，会话内既有防线）与 maxRounds（轮级）两轴独立：worker/verify
  //    会话内部 LoopGuard R-text 精确重复 → 会话 L1 终止 → 以执行层 failed 形态上浮 →
  //    整 Loop failed；轮级由 runLoopNode 的 maxRounds 兜底（本方法）。
  //
  // 关键：本方法只编排**已 spawn 的** worker/verify 双会话（spawnAndRunLoop 负责
  // 翻转+spawn+插件/MCP）；终态会话销毁在 spawnAndRunLoop 的 guarantee 内。

  /**
   * Loop 会话（worker/verify 各一）：持久 agent 会话 + 常驻桥。跨轮同 ActorRef 复用
   * （裁定 B——上下文贯穿），每轮经 round Ref 等待本轮 Completed。桥常驻存活
   * （每轮 Completes 本轮 Deferred 后回 idle 等下一轮），终态由 spawnAndRunLoop 停毁。
   */
  private[project] final case class LoopSession(
    sessionId: String,
    agentRef: ActorRef[AgentCommand],
    bridgeRef: ActorRef[AgentEvent],
    round: Ref[IO, Deferred[IO, Either[String, List[Message]]]]
  )

  /**
   * **待接线队列扫描腿**（B5 缺口③ · 作者 2026-09-17 M-3 裁定「待接线队列（到点自动
   * 接）」，选项①）：挂既有 30s `TtlTick`（与 `settleRunnableSweep` /
   * `sweepLoopBudgets` 同族——零新调度器、零新 fiber）。
   *
   * 判据（幂等 · 零副作用面）：节点 `pendingOut` 非空 ∧ 该控制边的目标**已离开
   * running**（终态 / wiring / pending / 已归档不可寻址）⇒ 把该边**接线**
   * （`pendingOut` → `out`，canonical 合并）+ `wiring-applied` 事件 + WS 同构更新。
   * 目标仍 running ⇒ 原地保留（下一轮再判，本腿零写）。
   *
   * 红线①（nrloop 一期 2026-09-12）逐字不变：控制边不进 in 镜像、不进 barrier、不进
   * 环检 ⇒ 「接线」= 纯 `out` 声明面追加：**零补投递、零启动**（控制边零投递语义）。
   * 写路径在 `store.mutate` 内**现读 fresh** 并按 `pendingOut` 存在性收窄（并发改接/
   * 删边/已接线 ⇒ 幂等跳过，不复活陈旧声明）。
   */
  def applyDeferredWiring(): IO[Unit] =
    store.snapshot.flatMap { s =>
      s.nodes.values.toList.filter(_.pendingOut.nonEmpty).traverse_ { from =>
        val due = from.pendingOut.filter { e =>
          OutEdge.resolveTargetId(s.nodes, e.to).flatMap(s.nodes.get).forall(_.status != NodeLifecycle.Running)
        }
        if due.isEmpty then IO.unit
        else
          store
            .mutateWithResult { st =>
              st.nodes.get(from.id) match
                case Some(fresh) =>
                  val wired = fresh.pendingOut.filter(due.contains)
                  if wired.isEmpty then (st, Nil)
                  else
                    (
                      st.copy(nodes =
                        st.nodes.updated(
                          from.id,
                          fresh.copy(
                            out = OutEdge.canonical(fresh.out ++ wired),
                            pendingOut = fresh.pendingOut.filterNot(wired.contains)
                          )
                        )
                      ),
                      // 边集变更留痕（缺陷③批 2026-10-01 · 案 A 写点 9）：待接线队列到点
                      // **自动接线**逐边一行（`reason=auto-wire`）。🔴 与 `wiring-applied`
                      // 分工不重叠：该行承载 `pendingOut` 面的「队列 → 已接线」事实，
                      // `edge-changed` 只在 `out` **真变**时出声——此处 `out` 恒有新增
                      // （`wired` 非空），故视图恒非空；`canonical` 幂等已由写前 `wired`
                      // 判空把守（`wired.isEmpty` 早退 ⇒ 零行）。
                      FlowMapEventLog.outEdgeViews(
                        from.id,
                        fresh.out,
                        OutEdge.canonical(fresh.out ++ wired),
                        FlowMapEventLog.EdgeChangeReason.AutoWire,
                        t => OutEdge.resolveTargetId(st.nodes, t).getOrElse(t)
                      )
                    )
                  end if
                case None => (st, Nil)
            }
            .flatMap { case (_, edgeViews) =>
              FlowMapEventLog.appendEdgeChanges(workspace, projectName, edgeViews) *>
                store.getNode(from.id).flatMap {
                  case Some(fresh) if !fresh.pendingOut.exists(due.contains) =>
                    FlowMapEventLog.append(
                      workspace,
                      projectName,
                      from.id,
                      FlowMapEventLog.WiringAppliedType,
                      s"deferred control edge(s) auto-wired: ${due.map(e => s"${e.to}:${e.mode}").mkString(",")} — " +
                        "target(s) left running (pendingOut → out; control edge = zero delivery, zero start)"
                    ) *>
                      emitUpdated(fresh) *>
                      logger.info(
                        s"Node '${fresh.name}' (${fresh.id}) deferred control edge(s) auto-wired: ${due.map(_.to).mkString(",")}"
                      )
                  case _ => IO.unit
                }
            }
        end if
      }
    }

  /**
   * 依赖者触发饥饿记账（§6.3）：nodeId → 连续「资格满足却未获会话」的回扫轮数。
   * 节点启动/终态/消失即移除（下一轮重新起算）。
   */
  private[project] val starveRounds: Ref[IO, Map[String, Int]] =
    Ref.unsafe[IO, Map[String, Int]](Map.empty)

  /**
   * mount-stalled 告警**升级**记账（mount-enforce 批 + engine-defects 批 #85，2026-09-15）：
   * nodeId → (上次发射时刻 ms, 本停滞期已发射条数)。
   *
   * 前身 =「单发 Set」——一个停滞期**全生命周期只发一条** `mount-stalled`，其后永久
   * 静默。实际形态（真身 `.nebflow/flow-map-events.jsonl:5553`，2026-09-15 夹具）：
   * 上游被 R4 摘除并写入 `pendingSuccession` ⇒ barrier 被**永久** hold（唯一出口 =
   * 分发器 `NodeEdit` 人工介入，`NodeTools.scala:2373-2390`），节点 `wiring` 不动、
   * 却仍以「开态 rank 更小者」身份占着合并队列临界区 ⇒ **整条合并队列静默死锁**
   * （真身 `:5581`：两个 `wiring` 持有者挡死 `n-25e6daf7`）。单发档位在此形态下
   * 等于零告警。
   *
   * 本批改为**有界重复告警**：首次仍是 60s 档（逐字保留今日行为，`NodeMountEnforceSpec`
   * M5/M6/M7 零变化）；此后只要该节点**仍在当轮停滞集内**，每过
   * [[NodeEngine.StallReNotifyMs]] 再发一条，summary 带升级标 `escalation=#N`。
   * 节点出集（恢复/承接/启动）即自动出表 ⇒ 下次停滞 = 新停滞期、重新从 #1 起算。
   *
   * 🔴 本批**不改** R4「待承接槽位不自动结算」的裁定：自动放行会让下游按**缺轨输入**
   * 启动并产出缺轨结论（R4 头注逐字）；故只做告警可见性，不做语义放行。
   */
  private[project] val stallNotified: Ref[IO, Map[String, (Long, Int)]] =
    Ref.unsafe[IO, Map[String, (Long, Int)]](Map.empty)

  /**
   * 生效的告警升级间隔（构造器接缝优先；生产 = 现读 prop 默认 10min）。
   * `private[project]` 供 spec 断言接缝真的接进来了（其余字段同款可读面）。
   */
  private[project] val stallReNotifyWindowMs: Long =
    stallReNotifyMs.getOrElse(nebflow.shared.Defaults.StallReNotifyMs)

  /**
   * R3 即时 barrier 告警单发记账（取消静默死锁修复批）：已由**终态写点同步**
   * （[[checkBarriersNow]]）发过 `barrier-blocked` 的下游 id 集。与 [[stallNotified]]
   * 分工：本集管「即时告警已发」，周期回扫发射集要排除本集成员（同一停滞不得发
   * 两条）；每轮 sweep 按「此刻是否仍被终态上游闸住」剪枝——恢复（承接/改接/启动）
   * 即出集，未来再次停滞可再告警一次。
   */
  private[project] val barrierAlerted: Ref[IO, Set[String]] =
    Ref.unsafe[IO, Set[String]](Set.empty)

  /**
   * **链级终态回执单发记账**（P0 dispatch-notify 批 2026-11-02，RCA §7-P1）：
   * 已发过 `chain-wedged` 回执的 **chainId** 集（key = chainId，**与 [[barrierAlerted]]
   * 的 key 面正交**——后者按下游节点 id 单发告警事件，本集按链单发**上层回执**）。
   *
   * 语义对齐 [[barrierAlerted]]：同一 chainId 只发一次；由 `settleRunnableSweep`
   * 每轮按「此刻该链是否仍有节点被终态上游闸住」剪枝（恢复 ⇒ 出集 ⇒ 该链未来再次
   * wedged 时可再回执一次），⇒ 集合有界（≤ 活在链数），不会随 tick 无界增长。
   *
   * 为什么必须去重：`checkBarriersNow` 由**每个终态写点**同步调用（failed/cancelled/
   * dead-session 各腿），一条多成员链的多次终态会反复命中同一 chainId。
   */
  private[project] val chainWedgedAlerted: Ref[IO, Set[String]] =
    Ref.unsafe[IO, Set[String]](Set.empty)

  /**
   * **分发器唤醒看门狗内存态**（dispatcher-hang 修复批 2026-11-18）：per-scope 单例，
   * 语义见 [[NodeEngine.WakeWatchdogState]]。仅 delegate 作用域引擎消费
   * （[[dispatcherWakeWatchdog]] 的 `notifyTargetKind` 门）；per-project 引擎结构性
   * 不触达。
   */
  private[project] val dispatcherWakeWatchdogState: Ref[IO, NodeEngine.WakeWatchdogState] =
    Ref.unsafe[IO, NodeEngine.WakeWatchdogState](NodeEngine.WakeWatchdogState())

  /**
   * 失败投递（P1 语义门控，spec §2.2 #3；D5 零结算为底座）：
   * ① Nebula 上报（on ∋ failed）：mode=result → 通报（旧 "Nebula" 双通报形态零漂移）；
   *    mode=signal → 只记账。
   * ② on-failed signal 节点目标：settleTo 记账归零 barrier + 启动（buildInput 按边
   *    mode 抑制载荷——failed 节点 result=错误文本不作输入投递）。
   * ③ 其余（on-failed result 节点目标 = D5 零结算语义对齐，及无 failed 边覆盖的
   *    pass-only 旧拓扑目标）：停等——不结算不投递，恢复零步（上游 reactivate 修复
   *    重跑完成后经 deliverOut 正常投递）。
   * **`:loop` 控制边不在 nodeTargets 内**（nrloop 一期：verdict 选通面与 failed
   * 结算面正交）。
   * 尾部 dispatch-notify 挂点不变（failed 版，不查 flag）。
   */
  private[project] def deliverFailed(node: NodeDef, err: String): IO[Unit] =
    val edges = OutEdge.canonical(node.out)
    val failedEdges = edges.filter(_.on.contains(OutEdge.Failed))
    // **`:loop` 控制边排除（nrloop 一期 2026-09-12，B3 末条 / 设计 §3.5）**：`:loop`
    // 边是 verdict 选通的控制边（`on={fail}`，与 `failed` 门正交），不进任何 failed
    // 结算面——否则 vera 的 loop 目标会被误当「失败下游」做停等留痕
    // （无 failed 门覆盖 ⇒ 恒落 waiting 分支，每轮刷一条误导日志）。
    val nodeTargets = edges.filterNot(OutEdge.isLoopEdge).map(_.to).filterNot(_ == OutEdge.RootTarget).distinct
    val signalTargets = failedEdges
      .filter(e => e.to != OutEdge.RootTarget && e.mode == OutEdge.Signal)
      .map(_.to)
      .distinct
    // Pre-W1 name for the same local (the PR-side rebuild renamed the whole `Nebula*` family
    // to `root*`; `git log -SnebulaIO` lands on the synthetic PR head, so this is W1 rename
    // fallout). Both names must keep declaration sites here, and there may be only ONE
    // computation -- `rootIO` therefore binds to `nebulaIO` instead of re-deriving the
    // decision (a second derivation would be a second source of truth for the failed-leg
    // uplink decision).
    val nebulaIO = failedEdges.filter(_.to == OutEdge.RootTarget) match
      case Nil => IO.unit
      case nes if nes.exists(_.mode == OutEdge.Result) =>
        // notifybatch 批（2026-09-18，M-2）：失败腿同走打包入口（决策②异常类一并合并）。
        // taskunify (2026-09-24 · U1): uplink attribution gate — no fingerprint ⇒ refused +
        // double trace.
        uplinkAllowed(node, "failed").flatMap {
          case false => IO.unit
          case true => enqueueRootNotify(s"[Node '${node.name}' failed]\n$err", node.name, "failed", Some(node.id))
        }
      case _ => markRootDelivered(node.id)
    val rootIO = nebulaIO
    val signalIO = signalTargets.traverse_(t => settleTo(node, t))
    val waitLog: IO[Unit] =
      val waiting = nodeTargets.diff(signalTargets) // 非 signal 覆盖的目标 = D5 停等
      if waiting.nonEmpty then
        logger.info(
          s"Node '${node.name}' failed — downstream(s) ${waiting.mkString(", ")} keep waiting (D5 zero-settlement; on-failed signal edges opt targets out; reactivate upstream to auto-resume)"
        )
      else IO.unit
    for
      _ <- rootIO
      _ <- signalIO
      _ <- waitLog
      // P2 retry 单点触发（spec §2.3，wf3 §8-2）：retry 命中（gen < max）→ 自动回跳
      // 重激活链**替代**本轮 dispatch-notify failed 通知（自愈处置中不扰分发器——
      // 可见性由 nodeUpdated 事件 + FlowMapEventLog "retry" 留痕承载，cap 耗尽的
      // RetryCap 升级才是人工注意力挂点）；未配置 → 既有 failed 通知原样（D5 尾部
      // 挂点零改动）；cap 耗尽 → failed 通知 + RetryCap 升级双发（分发器拓扑通知
      // 不丢，Nebula 另获预算耗尽升级）。
      _ <- retryOrNotify(node, err)
    yield ()

  end deliverFailed

  /**
   * P2 retry 触发判定（spec §2.3）：三态分流见 deliverFailed 尾注。
   *
   * **R4（cancelsem 批 1 · 2026-09-17）：用户主动取消的上游不得被重新武装** —— 第四态
   * 「抑制」：`retry.upstream` 是**用户**（人/Agent）主动取消的节点
   * （[[CancelSource.isUserCancelled]]）⇒ 本次自动重试**整腿不触发**（既不重激活本节点、
   * 也不重跑上游），本节点留 failed 并走既有 failed 回流告知分发器；抑制事实落
   * `retry` 审计事件 + WARN。判据单点 = 上游自身 `result` 的 source 前缀
   * （[[CancelSource.fromResult]]，禁二次派生）。
   *
   * 为什么是「整腿不触发」而非「只跳过上游重激活」：后者会让本节点在**缺轨**（上游已
   * 被取消终态写点摘除出 in 镜像）状态下被重跑——白烧一轮后再次 failed，正是用户报的
   * 「还在重试」形态；而用户取消表达的意图就是「这条轨停下」。
   * **引擎发起**的取消（L3 硬恢复 / 看门狗 giveUp / 死会话收殓）**语义逐条不变**
   * （照旧重激活上游，与 L3 恢复链、RetryCap 预算链零交互）；source **不可判定**
   * （R2 落地前的旧数据 / abandon 不写 result）⇒ 保持现状不抑制（语义选择项，
   * 见批报告待拍板栏，禁自裁）。
   *
   * **判据单点（cancelsem 批 2，2026-09-17）**：第四态的判定条件抽到
   * [[DispatchNotify.userCancelSuppression]]（同一函数、同一常量
   * [[CancelSource.isUserCancelled]]）——本处与 failed 回流文本
   * （`DispatchNotify.suppressedFailedNotifyTaskText`）共用同一判据，禁二次派生；
   * 本处语义（整腿不触发 + `retry` 审计 + WARN + failed 回流）逐字未改。
   */
  private def retryOrNotify(node: NodeDef, err: String): IO[Unit] =
    node.retry match
      case None => dispatchNotify.notifyTerminal(node, NotifyReason.Failed)
      case Some(policy) if node.gen < policy.max =>
        // 判据单点（cancelsem 批 2，2026-09-17）：第四态「抑制」的判定条件抽到
        // DispatchNotify.userCancelSuppression（与 failed 回流文本变体**共用同一
        // 函数、同一常量 CancelSource.isUserCancelled**，禁二次派生第二套判定）。
        // 本处行为逐字未改（整腿不触发 + retry 审计 + WARN + failed 回流）。
        dispatchNotify.userCancelSuppression(node).flatMap {
          case Some(up) =>
            val note =
              s"auto-retry suppressed: retry.upstream '${up.name}' (${up.id}) was cancelled by the user " +
                s"(source=user) — a user cancel is never re-armed; node stays failed (no self-reactivation, gen stays ${node.gen}/${policy.max})"
            FlowMapEventLog.append(workspace, projectName, node.id, "retry", note) *>
              logger.warn(s"Node '${node.name}' (${node.id}) $note") *>
              dispatchNotify.notifyTerminal(node, NotifyReason.Failed)
          case _ => retryReactivate(node, policy, err)
        }
      case Some(_) =>
        dispatchNotify.notifyTerminal(node, NotifyReason.Failed) *>
          feedbackRouter.routeRetryCap(node, err)

  /**
   * 自动回跳重激活链（spec §2.3：既有重激活协议的自动化——「不是新机制，是分发器
   * 今天人工处置的自动化」）：
   * ① 本节点（failed）重激活：gen+1（代次载体，blockCount 分立口径不变）、
   *    deliveredTo 清、result/时间戳/投递记账复位、轮次历史复位（与 NodeEdit
   *    failed 重激活同字段族）；R2 纪律——事务内现读 fresh 仍 failed 才写。
   * ② retry.upstream 重激活（仅终态上游——wiring/pending/running 的上游已有在途
   *    重跑，不干预不双跑）。
   * ③ 本节点其余 in 上游（终态有结果）重投（NodeEdit 重激活补投同款，
   *    deliverOutTo dedup 幂等）——否则清账后 barrier 永不归零。
   * ④ fork：上游补投+启动（入口上游直接启动）——上游重跑完成经 pass 边重投本节点
   *    （settleTo 记账归零 barrier → 启动），deps 邻居场景经 settleDeps 触达 →
   *    本节点新代次启动。
   * 已终态的其他消费者不被重跑意外重触发：deliverOut 幂等记账 + startNode 终态
   * 幂等跳过——与今天人工重激活语义完全一致（spec §2.3 红线）。
   */
  private def retryReactivate(failed: NodeDef, policy: RetryPolicy, err: String): IO[Unit] =
    for
      now <- IO(System.currentTimeMillis())
      s <- store.mutate { st =>
        st.nodes.get(failed.id) match
          case Some(fresh) if fresh.status == NodeLifecycle.Failed =>
            val nextStatus =
              if fresh.task.exists(_.trim.nonEmpty) && fresh.in.isEmpty then NodeLifecycle.Pending
              else NodeLifecycle.Wiring
            st.copy(nodes =
              st.nodes.updated(
                failed.id,
                fresh.copy(
                  status = nextStatus,
                  result = None,
                  deliveredTo = Nil,
                  gen = fresh.gen + 1,
                  nebulaDeliveredAt = None,
                  startedAt = None,
                  completedAt = None,
                  ttlExpireAt = None,
                  blockCount = 0, // failed 重激活轮次历史复位（NodeEdit 同款口径）
                  blockedFeedback = None,
                  notifySentAt = None
                )
              )
            )
          case _ => st // 状态已变（并发 abandon/人工重激活）→ 拒写不回跳
      }
      _ <- s.nodes.get(failed.id) match
        case Some(b)
            if b.gen == failed.gen + 1 &&
              (b.status == NodeLifecycle.Wiring || b.status == NodeLifecycle.Pending) =>
          val retryNote =
            s"failed (gen ${b.gen}/${policy.max}): ${err.take(140)} — auto-retry: reactivating self + rerunning upstream '${policy.upstream}'"
          emitWithChain("nodeUpdated", b.id, NodePayload.buildNodeJson(b, now)) *>
            FlowMapEventLog.append(workspace, projectName, b.id, "retry", retryNote) *>
            logger.warn(s"Node '${b.name}' (${b.id}) $retryNote") *>
            store.getNode(policy.upstream).flatMap {
              case Some(up) if NodeLifecycle.Terminal.contains(up.status) =>
                reactivateForRetry(up, now)
              case _ => IO.unit
            } *>
            b.in.filterNot(_ == policy.upstream).traverse_ { upId =>
              store.findNode(upId).flatMap {
                // Terminal（completed/failed/cancelled）有结果即重投；blocked 已退役，
                // 不在 Terminal 集（legacy blocked 行天然不命中）。
                case Some(up) if up.result.isDefined && NodeLifecycle.Terminal.contains(up.status) =>
                  deliverOutTo(up, b.id, up.result.get)
                case _ => IO.unit
              }
            } *>
            forkStart(s"retry-rerun -> ${policy.upstream}")(store.getNode(policy.upstream).flatMap {
              case None => IO.unit
              case Some(up) => redeliverInAndStart(up)
            })
        case _ =>
          logger.info(
            s"Node '${failed.name}' retry skipped — state changed before retry finalize (fresh-read discipline)"
          )
    yield ()

  /**
   * retry 上游重激活（既有重激活协议字段族，NodeEdit failed 重激活同构——不触碰
   * task/description/in/out/deps/loop/retry）：result 清（旧产物不作投递，重跑产出
   * 全新投递）、deliveredTo/nebulaDeliveredAt 清（重跑完成后重新投递+记账）、时间戳
   * 复位；failed 上游轮次历史复位，completed 上游轮次字段原样。R2 竞态守卫：fresh
   * 仍处重激活前看到的终态才写（并发人工重激活/abandon → 拒写）。
   *
   * **R4 输入域（cancelsem 批 1）**：本方法的唯一生产调用方 = [[retryReactivate]] 的
   * retry.upstream 腿，而「**用户主动取消**」的上游已在 [[retryOrNotify]] 被整腿抑制
   * ⇒ 本方法的输入域**不含** user-cancel 节点（判据单点 [[CancelSource.isUserCancelled]]）；
   * 引擎发起取消（Cancelled ∧ source=engine/不可判定）与 completed/failed 照旧
   * 入域——「某轨是否可以重新武装」的裁决点只有一个（retryOrNotify），本方法只做写。
   */
  private def reactivateForRetry(up: NodeDef, now: Long): IO[Unit] =
    store
      .mutate { st =>
        st.nodes.get(up.id) match
          case Some(fresh) if fresh.status == up.status && NodeLifecycle.Terminal.contains(fresh.status) =>
            val fromFailed = fresh.status == NodeLifecycle.Failed
            val nextStatus =
              if fresh.task.exists(_.trim.nonEmpty) && fresh.in.isEmpty then NodeLifecycle.Pending
              else NodeLifecycle.Wiring
            st.copy(nodes =
              st.nodes.updated(
                up.id,
                fresh.copy(
                  status = nextStatus,
                  result = None,
                  deliveredTo = Nil,
                  nebulaDeliveredAt = None,
                  startedAt = None,
                  completedAt = None,
                  ttlExpireAt = None,
                  blockCount = if fromFailed then 0 else fresh.blockCount,
                  blockedFeedback = if fromFailed then None else fresh.blockedFeedback,
                  notifySentAt = if fromFailed then None else fresh.notifySentAt
                )
              )
            )
          case _ => st
      }
      .flatMap { s2 =>
        s2.nodes.get(up.id) match
          case Some(u2) if u2.status == NodeLifecycle.Wiring || u2.status == NodeLifecycle.Pending =>
            emitWithChain("nodeUpdated", u2.id, NodePayload.buildNodeJson(u2, now))
          case _ => IO.unit
      }

  /**
   * 重激活补投递 + 启动（NodeTools 重激活链同款骨架，引擎内单点）：全部 in 上游
   * 「终态有结果」重投（deliverOutTo dedup 幂等）→ barrier 归零启动；
   * 入口节点（无 in、Pending）直接启动。
   */
  private def redeliverInAndStart(n: NodeDef): IO[Unit] =
    n.in.traverse_ { upId =>
      store.findNode(upId).flatMap {
        // Terminal（completed/failed/cancelled）有结果即重投；blocked 已退役，
        // 不在 Terminal 集（legacy blocked 行天然不命中）。
        case Some(up) if up.result.isDefined && NodeLifecycle.Terminal.contains(up.status) =>
          deliverOutTo(up, n.id, up.result.get)
        case _ => IO.unit
      }
    } *> store.getNode(n.id).flatMap {
      case Some(n2) if n2.in.nonEmpty && n2.in.forall(n2.deliveredTo.contains) => startNode(n2.id)
      case Some(n2) if n2.in.isEmpty && n2.status == NodeLifecycle.Pending => startNode(n2.id)
      case _ => IO.unit
    }

  /**
   * root 打包条目（`nodeId=None` 的 escalate/notice 腿以 nodeName 作身份，
   * 与 [[dedupeNebulaDelivery]] 的 identity 口径同源）。
   */
  private[project] case class RootNotifyEntry(text: String, nodeName: String, status: String, nodeId: Option[String]):
    def identity: String = nodeId.getOrElse(nodeName)

  /**
   * 缓冲状态：`entries` = 本窗（+溢出留队）尚未注入的件，FIFO；`windowArmed` = 本窗
   * 计时是否已在走（防同窗第二件重复起算 ⇒ 保持「首件起算、不随新件延长」）。
   */
  private[project] case class RootNotifyBatchState(
    entries: Vector[RootNotifyEntry] = Vector.empty,
    windowArmed: Boolean = false
  )

  private[project] val rootNotifyBatchState: Ref[IO, RootNotifyBatchState] =
    Ref.unsafe[IO, RootNotifyBatchState](RootNotifyBatchState())

  /**
   * **root 通道打包窗 · 合并批的载体构造面**（原 `NodeEngine.flushRootNotify` 的
   * `case many` 分支，语义与行序逐字同源）。
   *
   * 🔴 **写入点唯一性的承载位**：`windowItems` 的 `Some(...)` 写入在全仓恰此一处，且必须
   * 落在 `NodeEngine.flushRootNotify` 的 `case many` 语义面内——`RootNotifyBatchSpec.N6` 的
   * 静态判据（源码现读计数 + 文件路径）即钉在 `NodeEngine.scala` 上。行为保持重构把
   * `flushRootNotify` 的**单件腿/窗口排空/记账序**迁到 `NodeDelivery` trait（batched
   * `case many` 的两跳拆分），但**载荷写入点**按此判据留在本文件——若把写入点一并迁出，
   * 静态判据会在无损重构上误报，而该判据是 notifypack 解 b 批「生产者侧唯一写入点」
   * 纪律的机械锚。
   *
   * 逐件 `sender` 在**此写入点**用 `projectName` 直接构造（该处确在作用域内）⇒ 展开点
   * 零字符串手术，与 `NotificationHeader.split` 的「首个 `/`」切分口径结构同源。
   *
   * **记账序（F-1，作者 2026-09-18 裁定 (a)）**：`Offered` = 交付事实成立 ⇒ 逐件
   * `markNebulaDelivered`；`Parked`/`Suppressed` = 本批**没发出去** ⇒ 一件都不记
   * （否则件被标已发却未发、补投判据 `nebulaDeliveredAt.isEmpty` 永不命中 ⇒ 整窗永久
   * 丢失，宁重复不丢失）。
   */
  private[project] def flushRootNotifyMerged(entries: List[RootNotifyEntry]): IO[Unit] =
    entries match
      case Nil => IO.unit
      case many =>
        offerRootNotify(
          mergedRootNotifyText(many),
          many.head.nodeName,
          mergedRootNotifyStatus(many),
          nodeId = None,
          // notifypack 解 b 批（2026-09-23 · 作者裁定 A · 载体 A-ii）：**唯一写入点**
          // ——把 N 件原始载荷挂在本件上，供消费侧在同一边界（同一 turn）逐件展开
          // （N 气泡 / 1 次唤醒）。`text` / `sender`（= 首件）/ `eventType` / 去重键 /
          // 记账序**逐字不变**。
          sourceNodeIds = many.flatMap(_.nodeId),
          windowItems = Some(
            many.map(e =>
              AgentCommand.WindowItem(
                text = e.text,
                nodeName = e.nodeName,
                status = e.status,
                sender = s"$projectName/${e.nodeName}"
              )
            )
          )
        ).flatMap {
          case RootNotifyOffer.Offered => many.flatMap(_.nodeId).distinct.traverse_(markRootDelivered)
          case _ => IO.unit
        }

  /**
   * 链级摘要**降级登记**（作者 2026-09-16 裁定「**全部降级列表态**」；本批前语义 = 投根）。
   *
   * == 语义（本批起）==
   * **零投主对话**：链完成横幅**不再注入 root 会话**——不再 `ref ! AgentCommand.ImmediateInput(...)`，
   * 故 ① 不进 LLM 上下文（`AgentActor` 的 `immediateMessages` 腿不接本链件）
   * ② 不出即时气泡（`emitInjectedUserEvent` 链腿不再被调用，`.ui.json` 零
   * `source="chain"` 行）。本方法退化为**一次日志登记**（可观测性 + R-10 口径区分：
   * 「本回合出库链数 / 降级登记数 / 投递数 0」）。
   *
   * **聚合信息不删除**（降级 ≠ 删除）：链级事实的承载面 = **链级列表/明细面**
   * ——归档 sweep 照跑（`FlowMapStore.sweepCompletedChainsDetailed`）、批文件 + 归档区
   * 照写、`chain-archived` 审计事件照记；UI 侧由 **Flow Map 归档面板**
   * （`GET /projects/<n>/flow-map/archive` 批次聚合 → 链条目 → 成员行 → 详情窗按需
   * 取结果全文）**在用户主动查看时**呈现（含 §「读取指引」等价提示）。
   * ⇒ root 侧不再有横幅，但「链已归档、可去查明细」在列表态**可达**，非静默丢信息。
   *
   * == 记账（R-9）==
   * 调用方（`ProjectActor.deliverChainSummaries`）在本方法**恒成功后**照记
   * `markChainSummarySent` ⇒ 批文件 `summarySentAt` 置位（防每拍重算 / 重复降级）。
   * **不再依赖 root 会话 ref 存在性**（本批前：ref 缺失 ⇒ false ⇒ 不记账 ⇒ 下拍补投）；
   * 降级后 root 面不存在 ⇒ 该依赖与其 redelivery 语义一并退出（**语义变化显式申报**，
   * 见批报告 R-10 节）。
   *
   * == 保留的历史形态（不再触发）==
   * 本批前的气泡 header 契约（`source="chain"` + `eventType` 三元 + `sender="<project>/<chainId>"`）
   * 与「不过 60s 同 (identity,status) 去重」纪律**一并失效**——`source="chain"` 词表项
   * 仍在（`InjectionAttribution.BackendNamedSources` + 前端表），仅服务**存量历史行**
   * 的渲染（宿主 sessions 面**现取**：单文件 `5cc7590a-…ui.json` 内 49 处 `source="chain"`，
   * 全部**无 `header` 键** ⇒ 逐行走前端回落渲染；条数随宿主 session 轮转漂移，禁当恒值）。
   */
  private[project] def deliverChainSummary(text: String, chainId: String, eventType: String): IO[Unit] =
    logger.info(
      s"Project '$projectName' chain summary DOWNGRADED to list state (no root injection): chain=$chainId event=$eventType chars=${text.length}"
    )

  /**
   * 缺口4：去重判定+登记（固定窗：首投时间戳起算 60s，不滑动；过期条目顺路
   * 淘汰=时间窗淘汰）。true = 窗口内重复（应抑制 offer）。
   */
  private[project] def dedupeRootDelivery(identity: String, status: String): IO[Boolean] =
    IO(System.currentTimeMillis()).flatMap { now =>
      recentRootDeliveries.modify { m =>
        val live = m.view.filter { case (_, ts) => now - ts < NodeEngine.RootDedupWindowMs }.toMap
        live.get((identity, status)) match
          case Some(_) => (live, true)
          case None => (live.updated((identity, status), now), false)
      }
    }

  /**
   * Pre-W1 name for [[dedupeRootDelivery]] (the PR-side `Root`/`nebula*` rename is a pure
   * rename: `git log -SdedupeRootDelivery` lands on the synthetic PR head, not on an
   * organised main-side rename) -- delegates to the single implementation, so there is
   * exactly one dedup criterion.
   */
  private[project] def dedupeNebulaDelivery(identity: String, status: String): IO[Boolean] =
    dedupeRootDelivery(identity, status)

  /**
   * V8: 写 nebulaDeliveredAt 记账（活动区优先，归档区兜底——TTL 归档的
   * 未投递节点同样要记账，否则扫描每次重启都重投）。
   */
  private[project] def markRootDelivered(nodeId: String): IO[Unit] =
    store.getNode(nodeId).flatMap {
      case Some(_) =>
        store.mutate { s =>
          s.nodes.get(nodeId) match
            case Some(n) =>
              s.copy(nodes = s.nodes.updated(nodeId, n.copy(nebulaDeliveredAt = Some(System.currentTimeMillis()))))
            case None => s
        }.void
      case None =>
        store.mutateArchive { a =>
          a.nodes.get(nodeId) match
            case Some(n) =>
              a.copy(nodes = a.nodes.updated(nodeId, n.copy(nebulaDeliveredAt = Some(System.currentTimeMillis()))))
            case None => a
        }.void
    }

  /**
   * Pre-W1 name for [[markRootDelivered]] (pure rename, same attribution as
   * [[dedupeNebulaDelivery]]) -- delegates to the single ledger write point, so the
   * `nebulaDeliveredAt` anchor keeps exactly one writer.
   */
  private[project] def markNebulaDelivered(nodeId: String): IO[Unit] =
    markRootDelivered(nodeId)

  /**
   * **Pre-W1 name for [[redeliverUnconsumedRootResults]]** (W2b' backfill; same W1 rename
   * family as the other `Nebula*`/`root*` pairs -- `git log -SredeliverUnconsumedNebulaResults`
   * lands on the synthetic PR head and on main's own dispatch-notify/notifybatch batches, which
   * main later re-spelled). Delegates to the one scan implementation: a second scan would keep
   * its own candidate criterion and could double-deliver against the 30 s leg.
   */
  def redeliverUnconsumedNebulaResults(): IO[Int] =
    redeliverUnconsumedRootResults()

  /**
   * V8 (2026-09-03): 重启重投扫描——扫活动区+归档区全部「终态（completed/failed）
   * + out=Nebula + 有 result + 未记账」的节点，补投并记账。挂载时立即跑一次
   * （ProjectRuntimeRegistry.mount），此后挂载在 TtlTick 周期（GatewayMain 启动的
   * projectTtlScanner，30s）——启动期根会话 actor 通常尚未 spawn（懒加载），周期
   * 扫描保证根会话可用后的 30s 内补投。根 ref 缺失时静默跳过（结果滞留 map，
   * 不消费不记账，下个 tick 再试）。返回本次补投的节点数（>0 时 actor 记 info）。
   */
  def redeliverUnconsumedRootResults(): IO[Int] =
    resources.agentRegistry.get.flatMap { registry =>
      if !registry.contains(rootSessionId) then IO.pure(0)
      else
        for
          active <- store.snapshot
          arch <- store.archiveSnapshot
          now <- IO(System.currentTimeMillis())
          unpaid = (active.nodes.values ++ arch.nodes.values)
            .filter(NodeEngine.rootResultUndelivered)
          // 缺口3（2026-09-04 夹具信封排除）：名字命中夹具家族 ∧ 任务载荷带夹具
          // 自证标记 → 排除投递 + WARN（09-03 实证 cancel-test-* 夹具家族轰炸根
          // 会话）。排除后照常记账（nebulaDeliveredAt 置位=通知通道对该信封关闭）
          // ——否则 30s 周期扫描每轮重复 WARN。结果不删不改，滞留节点可查。
          fixtures = unpaid.filter(NodeEngine.isFixtureEnvelope).toList
          _ <- fixtures.traverse_(n =>
            logger.warn(
              s"[fixture-guard] excluded fixture envelope from redelivery scan: node '${n.name}' (${n.id}) status=${n.status} — name matches fixture family and task carries fixture marker"
            )
              *> markRootDelivered(n.id)
          )
          pending = unpaid.filterNot(NodeEngine.isFixtureEnvelope).toList
          // 缺口2（2026-09-04 补投新鲜度门控）：completedAt 距今 ≤24h（与节点显示
          // TTL 同口径）= 新鲜欠账 → 逐条投（既有形态零改动）；>24h = 历史欠账 →
          // 同批合并单条汇总通知（结果照投不丢：每节点 id+状态+摘要入汇总并逐节点
          // 记账）。completedAt 缺失 = 无法判旧 → 按新鲜逐条（宁投勿丢）。首次实时
          // 投递（completeNode/deliverOut）不走此路径，零改动。
          // MUTATION-2 已恢复：新鲜度门控（缺口2）——completedAt 距今 ≤24h 逐条、>24h 合并
          (fresh, stale) = pending.partition(n => n.completedAt.forall(c => now - c <= NodeEngine.StaleRedeliveryMs))
          _ <- fresh.traverse_(n =>
            // notifybatch 批（2026-09-18，M-4）：fresh 腿改走**同一打包入口**（与实时腿
            // 同窗同 digest 形态 ⇒ 补投扫描撞窗时合并而非逐件补投）；stale 腿
            // [[deliverStaleSummary]]（>24h 合并摘要，唯一现存合并点）**零行为改动**。
            // taskunify (2026-09-24 · U7): the redelivery scan is an uplink leg too, so the
            // attribution gate must be on the **scan leg** too (not just the real-time leg) —
            // otherwise, after the real-time leg refuses and leaves `nebulaDeliveredAt` unset,
            // the 30 s scan would **revive and deliver** the very same unattributed node, which
            // amounts to bypassing the U1/U2/U3 gates. Refused ⇒ not delivered and **not
            // marked** (same semantics as the real-time leg: a refusal is not a delivery —
            // leave the trace rather than drop silently).
            uplinkAllowed(n, "redelivery").flatMap {
              case false => IO.unit
              case true =>
                enqueueRootNotify(s"[Node '${n.name}' ${n.status}]\n${n.result.get}", n.name, n.status, Some(n.id))
            }
          )
          _ <- if stale.nonEmpty then deliverStaleSummary(stale) else IO.unit
          _ <-
            if pending.nonEmpty then
              logger.info(
                s"Node redelivery scan: re-delivered ${pending.size} unconsumed out=Nebula result(s) to root '$rootSessionId' (fresh=${fresh.size} stale-merged=${stale.size} fixture-excluded=${fixtures.size})"
              )
            else IO.unit
        yield pending.size
    }

  /**
   * 缺口2：历史欠账（completedAt >24h）同批合并单条汇总通知（形态 (a) 取舍：
   * 纯后端立即生效，不依赖前端改动——形态 (b) 载荷打标记需后续前端批才可见）。
   * 一条文本含 N 条 nodeId+状态+结果摘要（160 字/条）。eventType：混含 failed →
   * "failed"（强提醒），全 completed → "completed"。**绕过缺口4 去重直投**——
   * 汇总文本每批唯一，若走 deliverToRoot 会与 60s 前一批汇总同 key 相撞被
   * 误抑制（节点已被记账=通知丢失）。offer 后逐节点记账（at-least-once：offer
   * 与记账间崩溃 → 下轮扫描重汇总，宁重复不丢失）。
   */
  private def deliverStaleSummary(stale: List[NodeDef]): IO[Unit] =
    val eventType =
      if stale.exists(_.status == NodeLifecycle.Failed) then NodeLifecycle.Failed else NodeLifecycle.Completed
    val lines = stale.zipWithIndex
      .map((n, i) =>
        s"${i + 1}. [${n.status}] ${n.name} (${n.id}): ${n.result.get.trim.take(NodeEngine.StaleSummaryPerNodeChars)}"
      )
      .mkString("\n")
    val text =
      s"[Node 历史欠账汇总补投 ×${stale.size}（>${NodeEngine.StaleRedeliveryMs / 3600000}h 未消费，项目 $projectName）]\n$lines"
    resources.agentRegistry.get.map(_.get(rootSessionId).map(_.ref)).flatMap {
      case Some(ref) =>
        (ref ! AgentCommand.ImmediateInput(
          text,
          source = Some("node"),
          eventType = Some(eventType),
          sender = Some(s"$projectName/stale-redelivery-summary"),
          fromUser = false // ② 服务端注入（重投汇总），不是真人输入
        )) *> stale.traverse_(n => markRootDelivered(n.id))
      case None => IO.unit // 根不可达 → 不记账不丢账，下轮扫描重汇总
    }
  end deliverStaleSummary

  /**
   * **分发器唤醒看门狗**（dispatcher-hang 修复批 2026-11-18；挂点 =
   * [[nebflow.core.project.DelegateFlowHosts]] 的 ~30s tick，per-project 引擎结构性
   * 不触达——`notifyTargetKind` 门）。
   *
   * == 问题（本批 RCA）==
   * 节点终态 → dispatcher 唤醒链有**多处单点丢失面**：root 通知 offer 后
   * tell-then-mark 即记账（[[nebulaDeliveredAt]] 持久锚 ⇒ 30s 补投扫描**不再重投**，
   * NodeDelivery `:620`），而消费确认（`InputLanding.consume`）只在 turn **成功后**落
   * （AgentIdle D3 锚点）——唤醒 turn 中途死亡 / 幂等键撞 Duplicate / 冻结窗吞帧时，
   * 「已投递」与「已消费」之间的缺口**没有任何既有看门狗覆盖**（mount-stall 管挂载、
   * TaskStuckWatcher 管 Processing 卡死、sweepIdleDispatchers 管拆除——都不管
   * 「dispatcher Idle + 链无人推进」）。事故形态：dispatcher 会话静默 2h+，链上终态
   * 结果无人承接、非终态节点无人推进。
   *
   * == 判据（全机械，零新持久字段）==
   * 每 tick 现读：`capMs ≤ 0`（回滚开关）或非 delegate 作用域 ⇒ 短路。图上**有节点**
   * （终态或非终态均可——终态未收口同样要 dispatcher 收口汇报）∧ 根会话
   * （rootSessionId = delegate 本人）registry 有行且 `status == Idle`（Processing =
   * 在忙不扰；Frozen = ⑬A 既有升级链的领地，本腿不越界）∧ root 通知打包窗**未武装**
   * （有在途通知就等它）∧ 锚点静默 ≥ [[nebflow.shared.Defaults.DispatcherWakeWatchdogMs]]。
   * 锚点 = max(图上节点时间戳[createdAt/startedAt/completedAt/notifySentAt/
   * nebulaDeliveredAt]、根会话 `lastActivityMs`、上次看门狗唤醒)。锚点前进 ⇒ 新
   * 静默期，唤醒预算重置——**链有进展就永不误扰**。
   *
   * == 动作（有界 + 可读结论）==
   * 预算内（wakes < [[nebflow.shared.Defaults.DispatcherWakeWatchdogMaxWakes]]）⇒
   * [[nebflow.core.delegate.DelegateNotify.inject]] 注入一条 fallback 唤醒（与节点
   * 终态通知同通道族：`ImmediateInput` → idle 转 `UserInput` → Gated turn），identity
   * 携 wake 序号（幂等键唯一，不与任何既有帧相撞）+ 落一行
   * [[NodeEngine.DispatcherWakeWatchdogEventType]] 事件（outcome=wake）。预算耗尽仍
   * 静默 ⇒ 落 outcome=exhausted 结论行（**可读结论**：链面状态留痕、看门狗停止注入、
   * 绝不无限骚扰也绝不静默挂死）后 concluded=true 封口。注入失败（registry 行消失，
   * reapOrphans 领地）不计次不封口。
   */
  private[project] def dispatcherWakeWatchdog(): IO[Unit] =
    val capMs = nebflow.shared.Defaults.DispatcherWakeWatchdogMs
    if capMs <= 0 || notifyTargetKind != NodeEngine.NotifyTargetKind.CreatorDelegate then IO.unit
    else
      resources.agentRegistry.get.flatMap { registry =>
        registry.get(rootSessionId) match
          case Some(rec) if rec.status == AgentStatus.Idle =>
            for
              snap <- store.snapshot
              nodes = snap.nodes.values.toList
              _ <-
                if nodes.isEmpty then IO.unit
                else
                  rootNotifyWindowArmed.flatMap { armed =>
                    if armed then IO.unit
                    else
                      val now = System.currentTimeMillis()
                      val mapAnchor = nodes
                        .flatMap(n =>
                          List(
                            n.createdAt,
                            n.startedAt.getOrElse(0L),
                            n.completedAt.getOrElse(0L),
                            n.notifySentAt.getOrElse(0L),
                            n.nebulaDeliveredAt.getOrElse(0L)
                          )
                        )
                        .max
                      val anchor = math.max(math.max(mapAnchor, rec.lastActivityMs), 0L)
                      val nonTerminal = nodes.filterNot(n => NodeLifecycle.Terminal.contains(n.status))
                      val terminal = nodes.filter(n => NodeLifecycle.Terminal.contains(n.status))
                      dispatcherWakeWatchdogState
                        .modify { s =>
                          if mapAnchor > s.episodeAnchor then
                            (NodeEngine.WakeWatchdogState(mapAnchor, s.lastWakeAt, 0, concluded = false), true)
                          else (s, false)
                        }
                        .flatMap { episodeAdvanced =>
                          dispatcherWakeWatchdogState.get.flatMap { wd =>
                            val effLastWake = if episodeAdvanced then 0L else wd.lastWakeAt
                            val quiet = now - math.max(anchor, effLastWake)
                            val maxWakes = nebflow.shared.Defaults.DispatcherWakeWatchdogMaxWakes
                            if quiet < capMs then IO.unit
                            else if wd.wakes >= maxWakes then
                              if wd.concluded then IO.unit
                              else
                                val conclusion =
                                  s"root=$rootSessionId quietMs=$quiet wake=${wd.wakes}/$maxWakes outcome=exhausted " +
                                    s"nonTerminal=${nonTerminal.map(n => s"${n.name}(${n.status})").mkString(",")} " +
                                    s"terminal=${terminal.map(n => s"${n.name}(${n.status})").mkString(",")} — no chain advance after all watchdog wakes; nudging stops here, manual attention may be required"
                                dispatcherWakeWatchdogState.update(_.copy(concluded = true)) *>
                                  logger.warn(
                                    s"[dispatcher-wake-watchdog] exhausted for '$rootSessionId': quietMs=$quiet wakes=${wd.wakes}/$maxWakes"
                                  ) *>
                                  FlowMapEventLog
                                    .append(
                                      notifyAuditWorkspace.getOrElse(workspace),
                                      projectName,
                                      "dispatcher-wake-watchdog",
                                      NodeEngine.DispatcherWakeWatchdogEventType,
                                      conclusion
                                    )
                                    .handleErrorWith(e =>
                                      logger
                                        .warn(s"[dispatcher-wake-watchdog] conclusion append failed: ${e.getMessage}")
                                    )
                            else
                              val wakeNo = wd.wakes + 1
                              val maxWakes_ = maxWakes
                              val nodeLine =
                                (nonTerminal.map(n => s"${n.name}(${n.status})") ++ terminal
                                  .map(n => s"${n.name}(${n.status})"))
                                  .mkString(", ")
                              val text =
                                s"[dispatcher-wake-watchdog wake #$wakeNo/$maxWakes_] No chain advance for ${quiet / 1000}s and the dispatcher " +
                                  s"session is idle (engine fallback wake; chain nodes: $nodeLine). " +
                                  "If non-terminal work remains, advance it now (inspect the chain, re-dispatch or finish nodes as needed). " +
                                  "If all nodes are terminal, close out: report the chain conclusion back. Do not wait silently."
                              val identity =
                                s"dispatcher-wake-watchdog:$rootSessionId:${math.max(wd.episodeAnchor, mapAnchor)}:$wakeNo"
                              nebflow.core.delegate.DelegateNotify
                                .inject(resources.agentRegistry, rootSessionId, text, Some(identity))
                                .flatMap {
                                  case true =>
                                    dispatcherWakeWatchdogState
                                      .update(s => s.copy(wakes = s.wakes + 1, lastWakeAt = now)) *>
                                      logger.warn(
                                        s"[dispatcher-wake-watchdog] wake #$wakeNo/$maxWakes_ injected to '$rootSessionId' (quietMs=$quiet nodes=${nodes.size} nonTerminal=${nonTerminal.size})"
                                      ) *>
                                      FlowMapEventLog
                                        .append(
                                          notifyAuditWorkspace.getOrElse(workspace),
                                          projectName,
                                          "dispatcher-wake-watchdog",
                                          NodeEngine.DispatcherWakeWatchdogEventType,
                                          s"root=$rootSessionId quietMs=$quiet wake=$wakeNo/$maxWakes_ outcome=wake " +
                                            s"nonTerminal=${nonTerminal.map(n => s"${n.name}(${n.status})").mkString(",")} " +
                                            s"terminal=${terminal.map(n => s"${n.name}(${n.status})").mkString(",")}"
                                        )
                                        .handleErrorWith(e =>
                                          logger
                                            .warn(s"[dispatcher-wake-watchdog] event append failed: ${e.getMessage}")
                                        )
                                  case false => IO.unit
                                }
                            end if
                          }
                        }
                  }
            yield ()
          case _ => IO.unit
      }
    end if
  end dispatcherWakeWatchdog

  // `deliverDispatcherOutputToNebula` 已删净（R2「一个 Mail 统一」批 2026-09-12，
  // R7-b 桥收敛 + D-4 二次裁定）：分发器 turn 终态**不再**无条件把最终 assistant
  // 文本注入 root——root 注入面 100% 由显式载体驱动（分发器显式
  // `Mail(address="Nebula", type=RESULT, chainId=<本批链 id>, ...)`）。
  // 该函数全仓零第三方调用者（唯一调用点 = ProjectActor.dispatcherBridge，同批移除），
  // 按 B5-c 精神删净而不留死代码。观测口径随之而定：source=="dispatcher" 族
  // **生产者归零**（`project-dispatcher/system.md` 的「自动投递」措辞同批改写，
  // 否则分发器以为会自动投递 ⇒ root 面静默收不到）。

  private[project] def extractLastAssistantText(messages: List[Message]): String =
    messages.reverse
      .collectFirst {
        case m if m.role == nebflow.shared.MessageRole.Assistant => m.textContent
      }
      .filter(_.trim.nonEmpty)
      .getOrElse("")

  private[project] case class FailOutcome(message: String)

end NodeEngine

object NodeEngine:

  /**
   * **会话已死提醒事件类型**（killruling 批 2026-09-23 作者裁定 **#19**「先补提醒覆盖
   * 再降档」）：提醒阶梯碰上「节点 Running 且过了第 N 拍，但候会话在 `agentRegistry`
   * 里**全无活记录**」时，改前是 `IO.unit`（注入不可达 ⇒ 静默跳过）⇒ 该形态在阶梯面
   * **零可见性**。降档后 `autoFailDeadRunning` 也不再判死 ⇒ 若不补本腿，该形态将完全
   * 无人管。本事件即覆盖补齐件（与 `fireQuiescentEvent` 同款：只写事件、不注入、
   * 永不判死、永不杀）。
   */
  val NodeSessionDeadReminderEventType: String = "node-session-dead-reminder"

  /**
   * **S19① 改向审计事件类型**（N1 刀3 · v3 §7.1「落真＝EventLog 留痕」）：delegate
   * 作用域引擎每次 root 通知 offer（完成/failed/补投六路同入口）落一行本类型审计，
   * summary 携 `target=creator-delegate`（[[nebflow.core.delegate.DelegateNotify]]
   * .NotifyRule.Target 单点复用）＋ offer 结果（offered/parked/suppressed）。锚点 =
   * [[notifyAuditWorkspace]]（delegate 宿主 = 基工作区）。per-project 引擎零写。
   */
  val NotifyRedirectedEventType: String = "notify-redirected"

  /**
   * **链级终态回执事件类型**（P0 dispatch-notify 批 2026-11-02，RCA §7-P1「链断了要有
   * 人知道」）：`checkBarriersNow` 发现「某 pending/wiring 下游被终态上游永久闸死 ∧
   * 该下游带 `chainId`」时，除既有 `barrier-blocked` 留痕外**追加**一行本类型事件，
   * summary 携三要素 `chain=<chainId> node=<被闸死的下游 id> wedgedBy=<terminalId id>`
   * （机械可 grep），并由同一分支发一条上层回执（`enqueueRootNotify`）。
   *
   * 与 `barrier-blocked` 的关系：**追加而非替换**——后者文本/发射条件逐字未动（既有
   * 消费方零影响）；本类型是「链级」聚合面（一条链一条），前者是「节点级」留痕面。
   * 作用域面落作用域事件流，项目面落项目流（与既有事件同锚点，未改）。
   */
  val ChainWedgedEventType: String = "chain-wedged"

  /**
   * **分发器唤醒看门狗事件类型**（dispatcher-hang 修复批 2026-11-18）：delegate 作用域
   * 引擎每 ~30s tick 检查「图上有节点 ∧ 根会话（dispatcher 本人）Idle ∧ 锚点静默 ≥
   * [[nebflow.shared.Defaults.DispatcherWakeWatchdogMs]]」⇒ 注入一条 fallback 唤醒并落
   * 一行本类型事件（summary 携 `root=<delegateId> quietMs=… wake=n/max
   * outcome=wake|exhausted nonTerminal=… terminal=…`，机械可 grep）。锚点 = 基工作区
   * 事件流（与 [[NotifyRedirectedEventType]] 同锚点）。耗尽（outcome=exhausted）即
   * **可读结论**：看门狗停止注入，链面状态留痕交人工/上层。
   */
  val DispatcherWakeWatchdogEventType: String = "dispatcher-wake-watchdog"

  /**
   * 看门狗单作用域内存态（dispatcher-hang 修复批 2026-11-18）。episode 语义：图上
   * 锚点（节点 createdAt/startedAt/completedAt/notifySentAt/nebulaDeliveredAt 最大值）
   * 前进 ⇒ 新静默期，`wakes`/`concluded` 重置（链有进展就重新给预算）；`lastWakeAt`
   * 参与下次静默 gap 计算（两次唤醒之间至少隔一个阈值）。
   */
  private[project] final case class WakeWatchdogState(
    episodeAnchor: Long = 0L,
    lastWakeAt: Long = 0L,
    wakes: Int = 0,
    concluded: Boolean = false
  )

  /** S19① 通知目标形态（判别单点；见构造参 [[NodeEngine.notifyTargetKind]]）。 */
  private[project] enum NotifyTargetKind:
    /** per-project 面：root 通道目标 = 项目根会话（既有行为，逐字节不变）。 */
    case ProjectRoot

    /** delegate 作用域面：root 通道目标 = 创建者 delegate（NotifyRule.Target）。 */
    case CreatorDelegate
  end NotifyTargetKind

  // 伴生契约已整体迁至 NodeEngineContract.scala(行为保持重构,2026-09-25):
  // val/def 逐成员保留同名同签名委托;嵌套类型(FlipOutcome / StartRaceLost /
  // RetireDetach / PluginPreparation / RecoveryAnchor / NodeChainContext /
  // ResumeContext)以 type 别名 + val 别名成对承接(类型位与伴生对象位一并
  // 再导出);全部 NodeEngine.X 调用点(含测试)零改动。
  val CascadeSuppressCap: Int = NodeEngineContract.CascadeSuppressCap

  def l3CascadeAllowed(deferDetach: Boolean): Boolean = NodeEngineContract.l3CascadeAllowed(deferDetach)

  def prunedReferrersBetween(before: FlowMapState, after: FlowMapState, cancelIds: Set[String]): List[String] =
    NodeEngineContract.prunedReferrersBetween(before, after, cancelIds)

  val TtlDisplayMs: Long = NodeEngineContract.TtlDisplayMs

  type FlipOutcome = NodeEngineContract.FlipOutcome
  val FlipOutcome: NodeEngineContract.FlipOutcome.type = NodeEngineContract.FlipOutcome

  val StarvedRounds: Int = NodeEngineContract.StarvedRounds

  val MountStalledMs: Long = NodeEngineContract.MountStalledMs

  def StallReNotifyMs: Long = NodeEngineContract.StallReNotifyMs

  val StaleSpawnGraceMs: Long = NodeEngineContract.StaleSpawnGraceMs

  type StartRaceLost = NodeEngineContract.StartRaceLost
  val StartRaceLost: NodeEngineContract.StartRaceLost.type = NodeEngineContract.StartRaceLost

  type RetireDetach = NodeEngineContract.RetireDetach
  val RetireDetach: NodeEngineContract.RetireDetach.type = NodeEngineContract.RetireDetach

  val StaleRedeliveryMs: Long = NodeEngineContract.StaleRedeliveryMs

  val StaleSummaryPerNodeChars: Int = NodeEngineContract.StaleSummaryPerNodeChars

  val FixtureFamilyRegex = NodeEngineContract.FixtureFamilyRegex

  val FixtureTaskMarker = NodeEngineContract.FixtureTaskMarker

  def isFixtureEnvelope(node: NodeDef): Boolean = NodeEngineContract.isFixtureEnvelope(node)

  /** V8 补投候选判据单点（[[nebflow.core.project.NodeEngineContract.rootResultUndelivered]]）。 */
  def rootResultUndelivered(node: NodeDef): Boolean = NodeEngineContract.rootResultUndelivered(node)

  val RootDedupWindowMs: Long = NodeEngineContract.RootDedupWindowMs

  /** Pre-W1 name for [[RootDedupWindowMs]] -- the same value (one source). */
  val NebulaDedupWindowMs: Long = RootDedupWindowMs

  type PluginPreparation = NodeEngineContract.PluginPreparation
  val PluginPreparation: NodeEngineContract.PluginPreparation.type = NodeEngineContract.PluginPreparation

  val NodeMessagePrefix: String = NodeEngineContract.NodeMessagePrefix

  val NodeMessageEventType: String = NodeEngineContract.NodeMessageEventType

  def nodeMessageHeader(nodeName: String): String = NodeEngineContract.nodeMessageHeader(nodeName)

  def nodeMessageSection(undelivered: Boolean): String = NodeEngineContract.nodeMessageSection(undelivered)

  val SessionPrefix = NodeEngineContract.SessionPrefix

  val DeadSessionBgCompletionEventType: String = NodeEngineContract.DeadSessionBgCompletionEventType

  val DestroyScheduledEventType: String = NodeEngineContract.DestroyScheduledEventType

  val DestroyedEventType: String = NodeEngineContract.DestroyedEventType

  val DestroyWithdrawnEventType: String = NodeEngineContract.DestroyWithdrawnEventType

  def findNodeForSession(snap: FlowMapState, sessionId: String): Option[NodeDef] =
    NodeEngineContract.findNodeForSession(snap, sessionId)

  def frozenSessionBlocksResume(live: Option[AgentRecord]): Boolean =
    NodeEngineContract.frozenSessionBlocksResume(live)

  def sessionLevelPrimitiveAllowed(rec: AgentRecord): Boolean =
    NodeEngineContract.sessionLevelPrimitiveAllowed(rec)

  def capReplayMessages(msgs: List[Message], max: Int): (List[Message], Boolean) =
    NodeEngineContract.capReplayMessages(msgs, max)

  def replayCapNote(total: Int, kept: Int): String = NodeEngineContract.replayCapNote(total, kept)

  val SuspendReasonPrefix = NodeEngineContract.SuspendReasonPrefix

  def isSuspendOutcome(msg: String): Boolean = NodeEngineContract.isSuspendOutcome(msg)

  def finalizeCause(msg: String): String = NodeEngineContract.finalizeCause(msg)

  type RecoveryAnchor = NodeEngineContract.RecoveryAnchor
  val RecoveryAnchor: NodeEngineContract.RecoveryAnchor.type = NodeEngineContract.RecoveryAnchor

  def stuckResumeNote(anchor: Option[RecoveryAnchor]): String = NodeEngineContract.stuckResumeNote(anchor)

  private[project] def a3UnavailableNote(dir: String): String = NodeEngineContract.a3UnavailableNote(dir)

  val ProtocolFootnote: String = NodeEngineContract.ProtocolFootnote

  val VerifierVerdictFootnote: String = NodeEngineContract.VerifierVerdictFootnote

  /**
   * 公开再导出（NodeEngineContract 为 private[project]）。report 块可见性批
   * （2026-11-20）：`includeOutputRule` 与 `outputBlock.enabled` 总闸一并退役
   * ——纪律行恒注入，调用点只剩单参形态（`NodeStarter` 等既有调用零波及）。
   */
  def protocolFootnoteFor(role: Option[String]): String =
    NodeEngineContract.protocolFootnoteFor(role)

  type NodeChainContext = NodeEngineContract.NodeChainContext
  val NodeChainContext: NodeEngineContract.NodeChainContext.type = NodeEngineContract.NodeChainContext

  def chainHeaderLine(c: NodeChainContext): String = NodeEngineContract.chainHeaderLine(c)

  val DocProvenanceBlock: String = NodeEngineContract.DocProvenanceBlock

  val LoopPhaseWorker: String = NodeEngineContract.LoopPhaseWorker

  val LoopPhaseVerify: String = NodeEngineContract.LoopPhaseVerify

  val BootRecoveryEventType: String = NodeEngineContract.BootRecoveryEventType

  val InterruptedEventType: String = NodeEngineContract.InterruptedEventType

  type ResumeContext = NodeEngineContract.ResumeContext
  val ResumeContext: NodeEngineContract.ResumeContext.type = NodeEngineContract.ResumeContext

  def nodeResumePrompt(projectName: String, node: NodeDef, recoveredCount: Int, bgWaitNote: Option[String]): String =
    NodeEngineContract.nodeResumePrompt(projectName, node, recoveredCount, bgWaitNote)

  def loopWorkerResumePrompt(node: NodeDef, round: Int, phase: String, recoveredCount: Int): String =
    NodeEngineContract.loopWorkerResumePrompt(node, round, phase, recoveredCount)

  def loopVerifyResumeAnnotation(round: Int): String = NodeEngineContract.loopVerifyResumeAnnotation(round)

  val VerifyVerdictFootnote: String = NodeEngineContract.VerifyVerdictFootnote

  val VerifyDefaultTask: String = NodeEngineContract.VerifyDefaultTask

  def loopReworkAdmission(status: String): Either[String, Unit] = NodeEngineContract.loopReworkAdmission(status)

  def loopReworkInput(round: Int, issues: List[String], requirements: String): String =
    NodeEngineContract.loopReworkInput(round, issues, requirements)

  def loopVerifyInput(
    round: Int,
    nodeTask: String,
    upstreamSection: String,
    workerOutput: String,
    verifyTask: String
  ): String =
    NodeEngineContract.loopVerifyInput(round, nodeTask, upstreamSection, workerOutput, verifyTask)

end NodeEngine
