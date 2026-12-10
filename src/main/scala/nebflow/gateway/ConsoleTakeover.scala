package nebflow.gateway

import cats.effect.{IO, Ref}
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import nebflow.shared.{Branding, NebflowLogger}

/**
 * 控制台单实例 · 接管注册表（2026-10-27 批，设计稿
 * `reports/20261027_231456_console-single-instance/DESIGN.md`）。
 *
 * 目标（作者令）：同一时刻只有一个可信实例在查看/操作控制台——第二台电脑/浏览器
 * 进入时，第一台弹「控制台已在其他位置打开」（【退出】【重新接管】两按钮，重新
 * 接管即反向踢，互斥权最后写入者胜）。
 *
 * 数据可见性（2026-10-29 作者令四修修订，原批「数据透明照旧」作废）：被顶出
 * （superseded）会话的连接**断喂对话内容帧**——[[ConsoleTakeover.gateFrame]] 只放行
 * 接管协议帧（隐私面：被顶出的标签页不得继续看到最新对话）。#929 多设备透明对
 * **主动控制权**的独占语义不变。
 *
 * == 身份与粒度（误报根修批 2026-11-02；在带声明批 2026-11-03） ==
 * 实例 = **浏览器客户端**（`clientId`，`deviceIdentity.js` 的 localStorage 稳定 id），
 * 会话仅作退路。身份到达有**两条腿**：
 *   ① 握手 query：`/ws?clientId=`（直连脸；**不可靠**——门户/隧道腿与部分中转代理
 *      会重写请求目标，query 不保证送到引擎，`stand.log` 2026-11-03 10:07–10:30 连续
 *      7 条连接全部落会话退路即为实证）；
 *   ② 在带声明（本批新增）：ws open 后客户端立刻上行
 *      `{"type":"takeoverIdentify","clientId":"…"}`（[[ConsoleTakeover.identifyFrame]]，
 *      收流管拦截 → [[ConsoleTakeover.onIdentify]]）——**帧体走数据面**，任何把该连接
 *      的应用层帧原样送到引擎的交付路径都无法丢掉它 ⇒ 声明必达。两腿逐字同核
 *      （同一 holder 口径 + 同一 [[ConsoleTakeover.settle]]），声明后到 = 连接账与
 *      所有权**迁移**（[[ConsoleTakeover.migrateConn]]），不是第二实例。
 * 旧口径「实例 = 门户会话 `sessionId`」是把**易变的凭据**当身份，实测误报链（日志
 * stand.2026-11-02.0 12:29–12:53 连续 19 次 `took over from … pushed to 0 conn(s)`）：
 *   手机/桌面会话过期或被保险丝截断（`GatewaySessionStore` idle 表）⇒ ws.js
 *   [[remintHostSessionAndReload]] 静默重座 ⇒ `/api/portal/console-ticket` ⇒
 *   `/` 兑换**新 sessionId** ⇒ 同一台设备以**新会话**连回 ⇒ 旧口径视作「另一个
 *   实例」⇒ 向自己推 `takeover` 帧 ⇒ 「没人挤我，也显示被挤」。
 * 现口径：`holder = "c:" + clientId`（有 clientId）/ `holder = sessionId`（无，退路
 * ——老缓存页）。同一浏览器刷新/多标签/后台恢复/静默重座**恒同 holder** ⇒ 静默
 * 续位；浏览器会话被清空（localStorage 换 id）才换 holder。
 * 安全边界声明：`clientId` 是**UX 级身份键**，不是鉴权凭据（鉴权仍由 HttpOnly
 * 会话 cookie 决定）——伪造 clientId 最坏只是「不弹提示」，拿不到任何数据面。
 *
 * == 同端判据批（2026-11-07 作者报障「手机这一个端反复弹控制台已在其他位置打开」） ==
 * 报障根因（`stand.log` 2026-11-07 10:36–10:53 实证，见批文档）：`clientId` 是
 * **per-origin / per-浏览器进程** 的 `crypto.randomUUID()`（`deviceIdentity.js`
 * [[deviceClientId]] 存 localStorage），于是「同一台物理设备」在下面三种情形下
 * 会得到**新 clientId**，旧口径 `verdict` 把它当作「可证不同的第二个端」⇒ 弹窗：
 *   ① 每一次 Playwright/headless 自动化运行（临时 profile ⇒ 空 localStorage ⇒
 *      新 UUID）——当日 24 条 `origin=local-ticket ua=…HeadlessChrome` 控制台会话，
 *      每一条都顶掉作者手机端的控制权；
 *   ② 同一台手机走另一条入口（`link.mystand.space` 与直连 `:6138` 是**不同
 *      origin** ⇒ 不同 localStorage ⇒ 不同 clientId）；
 *   ③ 浏览器清理存储 / 换浏览器外壳。
 * 以及一个「没有可见活动也弹」的缺口：翻位推送不看被顶端**是否真的还在看**。
 *
 * 本批三条判据（[[ConsoleTakeover.verdict]] / [[ConsoleTakeover.settle]] 单源）：
 *   A. **同端判据**：实例身份除 clientId 外再带一枚**端指纹**
 *      ([[ConsoleTakeover.endprintOf]]，= 握手 UA 规范化后的短哈希)。双方指纹
 *      在场且相等 ⇒ `Verdict.SameEnd` ⇒ **静默让位/并账**：owner 翻到新键、
 *      零出帧、零弹窗（"同 ua + 同 device" 的重连必须静默 —— 作者令）。
 *   B. **可见活动闸**：向被顶端推 `takeover` 只推给**此刻真有可见活动**
 *      （存在活连接且 [[ConsoleTakeover.ActivityTtlMs]] 内有过入站帧）的实例；
 *      已死/僵尸/静默的旧端 ⇒ 静默让位（它下次回连按 pastOwners 走同一条同端
 *      判据，不会平白弹窗）。
 *   C. **自动化端不夺权**：声明了 `navigator.webdriver`（Playwright/Puppeteer）
 *      或 UA 带 `Headless` 的实例落**观察位**（spectator）：不翻 owner、不收帧、
 *      内容闸对它放行（测试要看得见内容），只有无人持有或它自己显式 retake 时
 *      才拿座位。开关 `CONSOLE_AUTOMATION_SPECTATOR=off` 回退旧行为。
 * 判据只增不减：指纹缺席（老缓存页/spec 构造面）⇒ 退回 clientId 口径，行为逐字
 * 同上一批（零漂移）。
 *
 * == claim 规则（互斥权写入点只有两个） ==
 *   1. fresh claim：owner==None ⇒ 即位；owner==他会话 且 本实例 ∉ pastOwners ⇒
 *      接管（owner 翻位 + 向旧主全部活跃连接推 `takeover` 帧，尽力送达）。
 *      但**只有当双方身份都可证且不同**才判冲突（见 [[ConsoleTakeover.verdict]]）：
 *      任一方 clientId 不明（老缓存页/升级窗）⇒ 宁可**不提示不踢**（假阴性可接受，
 *      假阳性不可接受——误报会让人以为账号被盗）。
 *   2. Canvas 写者席位另行独占（[[ConsoleTakeover.claimCanvas]]，2026-11-18 作者令；
 *      **静默接管**批 2026-11-19 作者令改为抢占）：**单写者、静默抢占**——无写者或
 *      就是本标签即授予；已有**别的**写者时**静默接管**（翻位 + epoch 自增，旧写者
 *      当场失权）。零卡片、零阻断式通知：被顶下的写者收到一条既有帧型的静默席位
 *      变更帧（`canvasWriterChanged`，[[ConsoleTakeover.claimCanvas]] 注释），前端据此
 *      把当前编辑缓冲落成**未合并草稿**（见下「Canvas 席位：静默抢占 + 失权端草稿」）。
 *      真失败（网络/服务端）仍走真实「保存失败」文案；接管本身不是失败，不弹任何东西。
 *      **席位与控制台归属彻底解耦**（补齐 2026-11-18 作者令「席位与 owner 解耦」的反向；
 *      也是「静默」的必要条件）：席位变更**不翻 `owner`、不推 `takeover` 帧**——否则
 *      每一次他窗写入都会翻一次控制台归属并弹出那张「控制台已在其他位置打开」卡片，
 *      正是作者要消灭的可见通知。控制台归属照旧只由 [[ConsoleTakeover.settle]]（连接
 *      入账）自己管。
 * 旧主回连（owner==他会话 且 本实例 ∈ pastOwners）**不自动反抢**：回连是机器自动
 * 行为（休眠唤醒/抖动重连），不携带用户意图；若回连即反抢，则 B 操作中 A 的后台
 * 标签醒来即可隐身夺权——正是要防的误踢。回连方落被踢面（本连接收 `takeover`
 * 帧），一键 retake 可预期。
 *
 * == Canvas 席位：静默抢占 + 失权端草稿（静默接管批 2026-11-19；作者令
 *    「直接静默吧 交给主会话实现」） ==
 * 前情（2026-11-18 席位活性批）：席位当时是**非抢占**的——只有「持有者已不在」才准许
 * 重新授予，靠一条惰性活性判据治「席位被永久占住」。它治好了那个洞，代价是一条判据腿
 * 加一串永远清不干净的残余面（同一浏览器多标签按浏览器记账、账键与席位键不同源、
 * 连接还在但页面被后台冻结会被误判超时…）。
 * 作者的取舍（2026-11-19 08:05）：把「永久占住」这一失效面**从结构上删掉**——
 * **申请即授予，谁最新申请谁得席位**；不丢改动不再由服务端的活性判据承接，改由
 * **失权端的自动落草稿**承接。三条约束决定了服务端能做什么、不能做什么：
 *   ① 未保存的字节**从未上过服务端**（界面停在本轮未保存的文案上）⇒ 服务端无物可存，
 *      「保存上一个的更改」只能是失权端**自己**的动作；
 *   ② 失权端可能**已经死了**（强杀 / 后台冻结 / 换设备）⇒ 它收不到信号、也写不出自己的
 *      内存；对已死端草稿是空话，那部分字节物理上找不回（本设计如实承认，不假装找回）；
 *   ③ 「静默」与「保存」要同时成立，唯一形态 = 失权端**零用户可见通知**地把当前编辑
 *      缓冲落成一份**未合并草稿**（静默发生），事后以一个**非阻断的取回入口**呈现。
 * 于是本类的服务端职责只剩一件事：**申请即静默接管**（[[ConsoleTakeover.claimCanvas]]）；
 * 失权端草稿是**纯前端**行为（何时落 / 落在哪 / 如何取回 / 边界见 vault 设计稿
 * `canvas-seat-liveness__20261118_191119.md` 的「失权端草稿」一节）。
 * **活性惰性腿的判定（本批结论）：移除，不是保留。** 三条理由：
 *   ① 它存在的唯一目的是回答「非抢占席位何时可以重新授予」；抢占式下那个问题不再存在，
 *      「永久占住」结构上不可表达 ⇒ 该腿无事可做；
 *   ② 保留它会新增**第二条**席位变更路径，而那条路径**不给失权端任何信号**：一个活着的
 *      写者会被静默清席位、只在下次写入撞 409 时才发现——正是新设计要消灭的「静默丢、
 *      无取回」；新设计的不变量是「每一次席位变更都通知被顶下的写者，让它落草稿」，
 *      时间腿违反这个不变量；
 *   ③ 它连同 `Instance.goneSince` 字段、`onDisconnect` 的记账、[[ConsoleTakeover.sweepStale]]
 *      的席位清扫一起，是一整块可移除的机制（本类净减）。
 *   两枚时间窗本身**保留不动**：它们另有消费者（[[ConsoleTakeover.isLive]] 的可见活动闸
 *   与 [[ConsoleTakeover.sweepStale]] 的陈旧账清扫）；删的是席位侧的消费点，不是窗。
 *
 * == 陈旧账清理（误报根修批第二条：不靠长 TTL 兜底） ==
 * 实例账在**每次连接入账时**做机会式清扫（[[ConsoleTakeover.sweepStale]]）：
 * 「零活连接 且 超过 `StaleTtl`（缺省 10 分钟）无入账」⇒ 整条实例摘账；若它是
 * 当前 owner，**owner 一并清空**（下次连接走 fresh claim = 零提示，而不是向一个
 * 已不存在的持有者「接管」）。对比：会话 store 的 idle 窗口是 7d、绝对窗口 30d
 * （`GatewaySessionStore.IdleTimeoutSeconds`）——用会话寿命兜底陈旧账，正是旧
 * 口径误报的温床。
 *
 * == 座位自愈批（2026-12-05 硬阻断报障「一直进不去控制台，点了刷新升级还是反复显示这张卡」）==
 * 根因（`stand.log` 2026-12-05 14:10:36–14:11:44 实证，不是「另有活窗口」）：
 *   ① 门户/隧道腿的握手既丢 `clientId` 也把 UA 换成 JDK 默认值（日志 `ua=other end=-`）
 *      ⇒ 加入页面只能以**一次性的会话票据键**入账（`XvFLKoP9` / `26pzCEst`，每次刷新
 *      都是新的），与 owner 键 `c:68fb20e7` 不成同端 ⇒ `verdict` 落 `Undecidable`；
 *   ② 那个「旧主」恰恰是这台设备的**上一跳**（同一 clientId，`conns` 非空、心跳新鲜）
 *      ⇒ `incumbentDead=false` ⇒ 向**自己**推了一条 `consoleRecovery`；
 *   ③ 490ms 后 `takeoverIdentify` 把连接迁到 `c:68fb20e7`（= owner），`settle` 被
 *      `cur.contains(key)` 跳过 ⇒ **再无任何帧收回那张卡**。于是每次刷新 100% 复现、
 *      而页面其实一直持有座位、内容一直正常下发（只是被全屏模态盖住）。
 * 三条修法：
 *   A. **座位强制残龄**（[[ConsoleTakeover.seatVacant]]，缺省 90s = 心跳 30s×2 + 30s）：
 *      先于一切身份判据的无条件接管腿——超窗即即位，不询问、不挡屏，日志留
 *      `seat takeover: stale=<age>s`。僵尸座位不再需要人点刷新来回收。
 *   B. **提示可回收**（[[ConsoleTakeover.clearRecovery]] + `consoleRecoveryClear` 帧）：
 *      已发的自愈提示一旦被证实「本连接就是 owner」当场撤回——这是 ③ 的直接补洞。
 *   C. **文案不冤枉窗口**（`recoveryFrame` 的 `other`）：只有两侧 clientId 都在场且不同
 *      （确实可证是另一个端）时才允许前端说「另一个已打开的窗口」，否则只说「上一个
 *      窗口的座位还没释放」。
 *
 * == 边界（与 #960 WsZombieGuard 的分工） ==
 * 掉线 ≠ 让位：`onDisconnect` 只摘连接账（判死回收/关闭/异常四途同归），owner
 * 永不因断线转移、注册表在断线路径上**零出帧**——僵尸回收不触发 takeover 提示，
 * 抖动误踢结构上不可表达。takeover 帧的唯一发射点 = fresh claim 翻位与显式 retake。
 *
 * == 总闸（灰度/回退） ==
 * env `CONSOLE_SINGLE_INSTANCE`（[[Branding.env]] 双前缀）：`off/0/false/no`
 * （大小写不敏感）= 关闭——`onConnect`/`onDisconnect`/`handleRetake` 全 no-op 且
 * 路由侧不拦截 retake 帧（未知帧走既有分派回退）＝现行为零漂移；缺省/其余值 = 启用。
 *
 * 帧（协议 4 型，shape 由 spec 钉）：
 *   服务端→旧实例 `{"type":"takeover","at":ms}`；客户端→服务端
 *   `{"type":"takeoverRetake"}`；服务端→接管者 `{"type":"takeoverResult","ok":b}`；
 *   服务端→**身份不可证的加入者** `{"type":"consoleRecovery","at":ms,"reason":s,"hint":"refresh-or-upgrade"}`
 *   （假死座位批 2026-12-03：旧主仍活着时给出路，绝不许静默零帧）；
 *   服务端→**曾被误发提示的加入者** `{"type":"consoleRecoveryClear","at":ms}`
 *   （座位自愈批 2026-12-05：该提示已不成立 ⇒ 撤卡。前端只收 at 相等的那张）。
 */
final class ConsoleTakeover(
  /** 装配缝：向指定连接推帧（生产 = `wsHub.sendTo`；spec 注入假发送）。实现需自带容错（sendTo 对亡连接静默）。 */
  sendTo: (String, Json) => IO[Unit],
  logger: NebflowLogger,
  /** 总闸读数（进程级常量，boot 一次）：false = 全 no-op。路由侧读此值决定是否拦截 retake 帧。 */
  val enabled: Boolean = ConsoleTakeover.defaultEnabled,
  /**
   * 实例账陈旧窗（零活连接 + 超此窗无入账 ⇒ 摘账；owner 随之清空）。
   * 席位活性批起曾同时是画布席位「连接但静默腿」的明确超时窗；静默接管批
   * （2026-11-19）席位侧消费点已移除，这里只剩陈旧账清扫这一个消费者。
   */
  staleTtlMs: Long = ConsoleTakeover.StaleTtlMs,
  /**
   * 可见活动窗（同端判据批 B；spec 注入短窗以钉「静默让位」判据）。席位活性批起曾
   * 同时是画布席位「无活连接腿」的宽限；静默接管批（2026-11-19）席位侧消费点已移除，
   * 这里只剩 [[ConsoleTakeover.isLive]] 这一个消费者。
   */
  activityTtlMs: Long = ConsoleTakeover.ActivityTtlMs,
  /** 自动化端观察位开关（同端判据批 C；缺省读 env，spec 可显式开/关）。 */
  automationSpectator: Boolean = ConsoleTakeover.automationSpectator,
  /**
   * 补推账落盘路径（2026-11-21 作者裁定 5「错过事件不能静默丢」）：None = 纯内存（spec 缺省）；
   * 生产 = `<dataRoot>/console-takeover-pending.json`。启动时同步读回，每次账变更原子写盘。
   */
  pendingStorePath: Option[java.nio.file.Path] = None,
  /**
   * 座位强制残龄（座位自愈批 2026-12-05，作者令「任何超过『心跳周期×N + 30s』的座位
   * 一律强制接管（不询问、不挡屏）」）：owner 的最后入站帧距此刻超过此窗 ⇒ 座位视为
   * **空出**，加入者无条件即位（见 [[ConsoleTakeover.settle]] 的第一条腿）。
   * 客户心跳是 30s 一拍（`ws.js` HB_INTERVAL_MS），故缺省 = 30×2 + 30 = 90s：
   * 连丢两拍再加安全余量，活着的窗口绝不可能被误判（活窗口每拍都在刷新 lastActivity）。
   */
  seatStaleMs: Long = ConsoleTakeover.SeatStaleMs,
  /**
   * 后台挂起宽限窗（座位误判批 2026-12-06）：**身份可证**的座位在入站静默未超过此窗时
   * 一律视为「可能只是切后台被挂起」，不做空出/死亡判定。见
   * [[ConsoleTakeover.SeatSuspendGraceMs]]（取值依据与反向红线都在那里）。
   */
  seatSuspendMs: Long = ConsoleTakeover.SeatSuspendGraceMs
):
  // Default domain combines console control and shared Canvas; subject to author review.
  // Both console ownership and Canvas fencing live in this single authoritative record.
  private val controlRef: Ref[IO, ConsoleTakeover.ControlState] = Ref.unsafe(ConsoleTakeover.ControlState())
  private val canvasLock = new java.util.concurrent.Semaphore(1)

  // Serialize claim/release with the entire authorized write, not just its check.
  private def canvasExclusive[A](fa: IO[A]): IO[A] =
    IO.uncancelable { poll =>
      IO.blocking(canvasLock.acquire()) *> poll(fa).guarantee(IO(canvasLock.release()))
    }

  // 单写者独占、**静默抢占**（静默接管批 2026-11-19，作者令「直接静默吧 交给主会话
  // 实现」）：申请即授予——无写者、写者就是本标签（刷新/重连的自我续位）、或已有
  // **别的**写者时一律授予；已有别的写者时**静默接管**：席位翻给本次申请者、epoch
  // 自增，旧写者当场失权。旧写者若还活着，其连接会收到一条既有帧型的静默席位变更帧
  // （`canvasWriterChanged`，见 [[ConsoleTakeover.notifyDisplacedWriter]]），前端据此
  // 把当前编辑缓冲落成**未合并草稿**——零阻断式通知（类文档「Canvas 席位：静默抢占 +
  // 失权端草稿」）。
  // **席位与「控制台所有权」彻底解耦**（补齐 2026-11-18 作者令；也是「静默」的必要条件）：
  // 本方法不再翻 `owner`、不再向旧控制台主推 `takeover` 帧——席位变更的唯一出帧就是
  // 上一条定向的静默席位变更帧。旧口径里「画布席位新主顺带成为控制台主并踢掉旧主」
  // 是 2026-11-18 解耦前的残留；抢占式下它会让每一次他窗写入都翻一次控制台归属并弹出
  // 那张「控制台已在其他位置打开」卡片——正是作者要消灭的可见通知。控制台归属照旧由
  // [[ConsoleTakeover.settle]]（连接入账时）自己管，两件事互不触碰。
  // expectedEpoch 仍是严格 compare-and-set（并发同 epoch 只有一个赢家）；它为真且不等于
  // 当前 epoch ⇒ None（只读，路由回 `writer_already_held` 这一真实保存失败面）。
  def claimCanvas(
    principal: String,
    client: String,
    tab: String,
    expectedEpoch: Option[Long] = None
  ): IO[Option[Long]] =
    canvasExclusive {
      controlRef
        .modify { state =>
          val mine =
            state.writer.exists(w => w.principal == principal && w.clientId == client && w.tabInstanceId == tab)
          if expectedEpoch.exists(_ != state.canvasEpoch) then (state, None)
          else
            val displaced = if mine then None else state.writer
            val next = Math.addExact(state.canvasEpoch, 1L)
            val writer = ConsoleTakeover.CanvasWriter(principal, client, tab, next)
            (state.copy(canvasEpoch = next, writer = Some(writer)), Some((next, displaced)))
        }
        .flatMap {
          case None => IO.pure(None)
          case Some((epoch, displaced)) =>
            notifyDisplacedWriter(displaced, epoch).as(Some(epoch))
        }
    }

  def canvasRole(principal: String, client: String, tab: String): IO[Option[Long]] =
    controlRef.get.map(
      _.writer.filter(w => w.principal == principal && w.clientId == client && w.tabInstanceId == tab).map(_.epoch)
    )

  def releaseCanvas(principal: String, client: String, tab: String, epoch: Long): IO[Boolean] =
    canvasExclusive(controlRef.modify { state =>
      if state.writer.contains(ConsoleTakeover.CanvasWriter(principal, client, tab, epoch)) then
        (state.copy(writer = None), true)
      else (state, false)
    })

  def withCanvasWriter[A](principal: String, client: String, tab: String, epoch: Long)(write: IO[A]): IO[Option[A]] =
    canvasExclusive(controlRef.get.flatMap { state =>
      if state.writer.contains(ConsoleTakeover.CanvasWriter(principal, client, tab, epoch)) then write.map(Some(_))
      else IO.pure(None)
    })

  /** holder → 实例账（活跃连接集 + 身份 + 最后入账时刻）。 */
  private val instancesRef: Ref[IO, Map[String, ConsoleTakeover.Instance]] = Ref.unsafe(Map.empty)

  /**
   * 曾持有过控制权的实例账（插入序，帽 [[ConsoleTakeover.PastOwnerCap]] 淘汰最旧）：
   * 「旧主回连不反抢」的判据面——A 被 B 接管后重连，落被踢面而非隐身夺权。
   */
  private val pastOwnersRef: Ref[IO, Vector[(String, Long)]] = Ref.unsafe(Vector.empty)

  /**
   * 未确认的接管通知（补推账；2026-11-21 作者令「端未连接 ⇒ 重连后补推，错过事件不能静默丢」）：
   * 被顶下的 holder 键 → 那次接管的 at。每次接管都记（不论旧端活动窗），仅当客户端回
   * `takeoverAck` 且 at 相等才清。该键下一次连接（握手腿或在带声明腿）即补推。
   * 注意：in-memory，引擎重启即丢（已知限制，见终报）。
   */
  private val pendingNoticeRef: Ref[IO, Map[String, Long]] =
    Ref.unsafe(pendingStorePath.fold(Map.empty[String, Long])(ConsoleTakeover.loadPending))

  /** 账变更 ⇒ 原子落盘（tmp + move）。落盘失败只记日志：内存账仍生效，不阻断接管。 */
  private def persistPending(m: Map[String, Long]): IO[Unit] =
    pendingStorePath.traverse_ { p =>
      IO.blocking {
        java.nio.file.Files.createDirectories(p.toAbsolutePath.getParent)
        val tmp = p.resolveSibling(p.getFileName.toString + ".tmp")
        java.nio.file.Files.writeString(tmp, ConsoleTakeover.encodePending(m))
        java.nio.file.Files.move(
          tmp,
          p,
          java.nio.file.StandardCopyOption.REPLACE_EXISTING,
          java.nio.file.StandardCopyOption.ATOMIC_MOVE
        )
      }.handleErrorWith(e => logger.warn(s"console-takeover: pending ledger persist failed — ${e.getMessage}"))
    }

  private def updatePending(f: Map[String, Long] => Map[String, Long]): IO[Unit] =
    pendingNoticeRef
      .modify(m =>
        val n = f(m); (n, n)
      )
      .flatMap(persistPending)

  /**
   * 接管帧的文案理由 + 对方端类（推帧点单源，座位误判批 2026-12-06）：查两侧实例账后按
   * [[ConsoleTakeover.takeoverReason]] 判「可证另一台设备」还是「无法证明另有设备」。
   * 禁各推帧点自拼字符串——第二份判据 = 漂移源。
   */
  private def takeoverFrameFor(mineKey: String, otherKey: String, at: Long): IO[Json] =
    instancesRef.get.map { m =>
      ConsoleTakeover.takeoverFrame(
        at,
        ConsoleTakeover.takeoverReason(m.get(mineKey), m.get(otherKey)),
        m.get(otherKey).map(_.uaClass).getOrElse("-")
      )
    }

  /**
   * **回前台续租**（座位误判批 2026-12-06，作者报障「手机切后台再回来就要求重新接管」）。
   *
   * 触发点：带声明腿收到 `hiddenMs > 0` 的身份帧（客户端从 hidden 回 visible 的第一件事，
   * 见 `web/js/ws.js` 的 `declareSeatIdentity`）。语义 = 「这段静默是挂起，不是我走了」。
   *
   * 判定（与作者令「座位是否丢失应以『是否存在另一个 clientId 实际持有』为准」同源）：
   *   · 座位就是本键、或无人持有 ⇒ **静默续租**：清掉本键名下未确认的接管通知（否则
   *     它会在补推腿/重连腿把那张「已被挤掉」的卡再补上来），并向本键的连接**定向发出**
   *     `takeoverClear`（若卡已上屏，当场撤掉）——零弹卡、零整页刷新，用户直接继续用；
   *   · 座位确实在**另一个** clientId 手里 ⇒ 什么都不做：该弹的「另一台设备接管」照弹
   *     （负控腿：修法不是把手一盖了事）。
   *
   * 返回值：true = 已按本人座位静默续租（调用方据此跳过补推，别再把卡补上来）；
   * false = 座位不在本键手里（续租无事可做）。
   */
  private def settleResume(key: String, hiddenMs: Long, now: Long): IO[Boolean] =
    controlRef.get.flatMap { st =>
      if !st.owner.forall(_ == key) then IO.pure(false)
      else
        for
          res <- pendingNoticeRef.modify(m => (m - key, (m.get(key), m - key)))
          (taken, remaining) = res
          _ <- if taken.isDefined then persistPending(remaining) else IO.unit
          _ <- clearRecovery(key)
          conns <- instancesRef.get.map(_.get(key).map(_.conns.toList.sorted).getOrElse(Nil))
          _ <- conns.traverse_(cid => sendTo(cid, ConsoleTakeover.takeoverClearFrame(now)))
          _ <- logWith(
            s"seat resume: ${label(key)} back after ${hiddenMs / 1000L}s in background — " +
              s"silent renewal (owner unchanged, pending notice " +
              s"${if taken.isDefined then "cleared" else "none"}, takeover card retracted if shown; " +
              s"zero prompt, zero reload)",
            key
          )
        yield true
    }

  /** 补推：若 key 有未确认通知，经 connId 重发一次 takeover 帧（幂等，客户端 show() 不叠弹）。 */
  private def replayPending(key: String, connId: String): IO[Unit] =
    for
      m <- pendingNoticeRef.get
      owner <- controlRef.get.map(_.owner)
      _ <- m.get(key) match
        case None => IO.unit
        case Some(at) =>
          // 补推的对方端 = 此刻的 owner（本键已不是 owner 时才会走补推）。文案按身份判据取，
          // 不无条件指控「另一台设备」（座位误判批 2026-12-06）。
          takeoverFrameFor(key, owner.getOrElse(""), at).flatMap(sendTo(connId, _))
    yield ()

  /**
   * **已发但可能已不成立的自愈提示**（connId → 那次的 at；座位自愈批 2026-12-05）。
   *
   * 存在的理由（`stand.log` 2026-12-05 14:10:36–14:11:44 实证的挡屏死循环）：
   * 门户/隧道腿的握手既丢 `clientId` 也把 UA 换成 JDK 默认值，于是加入页面**先**以
   * 一次性的会话票据入账（键 = sessionId），与 owner 键（同一台设备的稳定
   * `c:<clientId>`）不成同端 ⇒ `verdict` 落 `Undecidable`；而那个「旧主」此刻活得好好的
   * （它就是这台设备的**上一跳**，`conns` 非空、心跳新鲜）⇒ 向**自己**推了一条
   * `consoleRecovery`。490ms 后 `takeoverIdentify` 把连接迁到 owner 键，`settle` 被
   * `cur.contains(key)` 跳过——**卡片从此再无任何帧收回**，每次刷新 100% 重现，
   * 而那个页面其实一直拥有座位、内容一直正常下发（只是被全屏模态盖住）。
   *
   * 所以：发过的提示要记账，**一旦该连接被证实就是 owner，立即定向回收**。
   */
  private val recoverySentRef: Ref[IO, Map[String, Long]] = Ref.unsafe(Map.empty)

  /** 记一笔已发自愈提示（仅内存：提示本身是瞬时 UI 态，重启后页面自会重连重判）。 */
  private def noteRecovery(connId: String, at: Long): IO[Unit] =
    recoverySentRef.update(_ + (connId -> at))

  /**
   * 定向回收自愈提示卡：`key` 名下的全部连接若收到过本卡的提示，各发一条
   * `consoleRecoveryClear{at}`（at 用于前端只收自己那张，不误收新卡）。
   * 调用点 = 该键**被证实为 owner** 的每一条落地路径（见 [[ConsoleTakeover.claim]]、
   * [[ConsoleTakeover.settle]] 续位腿、[[ConsoleTakeover.onIdentifyDeclared]] 迁移腿）。
   */
  private def clearRecovery(key: String): IO[Unit] =
    instancesRef.get.flatMap { m =>
      val conns = m.get(key).map(_.conns).getOrElse(Set.empty[String])
      recoverySentRef
        .modify { cur =>
          val hit = cur.filter { case (c, _) => conns.contains(c) }
          (cur -- hit.keys, hit)
        }
        .flatMap { hit =>
          if hit.isEmpty then IO.unit
          else
            hit.toList.sortBy(_._1).traverse_ { case (c, at) =>
              sendTo(c, ConsoleTakeover.recoveryClearFrame(at))
            } *> logger.info(
              s"console-takeover: ${label(key)} confirmed as owner — recovery card retracted " +
                s"on ${hit.size} connection(s) (the notice never applied to this seat)"
            )
        }
    }

  /** 客户端确认：连接所在键的未确认通知且 at 相等 ⇒ 清账。 */
  def ackNotice(connId: String, at: Long): IO[Unit] =
    for
      m <- instancesRef.get
      _ <- m.collectFirst { case (k, i) if i.conns.contains(connId) => k } match
        case Some(k) => updatePending(p => if p.get(k).contains(at) then p - k else p)
        case None => IO.unit
    yield ()

  /**
   * 内容帧闸（2026-10-29 作者令四修 · 隐私面；误报根修批放宽判据）：被顶出
   * （superseded）实例的连接对 wsHub 广播/定向扇出一律断喂对话内容——只放行接管
   * 协议帧（takeover/takeoverResult）。pong/心跳与本连接直回帧（perConnJsonSend）
   * 不经此闸。
   *
   * 裁决（每帧一次；owner 命中即放行、零解析开销——热路径只是一次 Ref 读）：
   *   总闸关 / holder==owner / owner 未定（claim 前引导窗） ⇒ 放行；
   *   **双方身份不可证（任一方无 clientId） ⇒ 放行**——身份不明时既不弹提示也不
   *   断喂（否则老缓存页会「无提示但全白」，比提示更糟）；
   *   双方身份可证且不同 ⇒ 仅接管协议帧放行，其余内容帧断喂。
   *
   * 语义：retake 翻位后 owner==本实例 ⇒ 闸自动放开（后续帧照常送达）；前端在
   * takeoverResult ok 后 reload 全量重同步——闸窗期的内容缺口只经 reload 愈合，
   * 不做增量续传（单实例语义：同一时刻只有一个可信实例在查看控制台）。
   */
  def gateFrame(holder: String, text: String): IO[Boolean] =
    if !enabled then IO.pure(true)
    else
      controlRef.get.map(_.owner).flatMap {
        case None => IO.pure(true) // owner 未定（claim 前引导窗）⇒ 放行——首实例就位前不饿引导帧
        case Some(o) if o == holder => IO.pure(true)
        case Some(o) =>
          instancesRef.get.map { m =>
            val mine = m.get(holder)
            val theirs = m.get(o)
            // 观察位/自动化端永不断喂（同端判据批 C：测试页要看得见内容，且它不参与
            // 互斥，断喂只会让自动化验证据失真）。
            val spectator = mine.exists(_.spectator) || mine.exists(_.automated) || theirs.exists(_.automated)
            // 同端判据（批 A）：同一物理端的两个标签/两条入口/换 clientId 的自我顶替
            // 不是「闯进来的人」，内容照喂——否则会退化成「不弹窗但全白」。
            val sameEnd =
              for
                a <- mine.flatMap(_.endprint)
                b <- theirs.flatMap(_.endprint)
              yield a == b
            val provenDifferent =
              for
                a <- mine.flatMap(_.clientId)
                b <- theirs.flatMap(_.clientId)
              yield a != b
            if spectator || sameEnd.contains(true) then true
            else
              provenDifferent match
                // 可证不同：superseded ⇒ 只放行接管协议帧。
                case Some(true) => ConsoleTakeover.isProtocolFrame(text)
                // 不可证（身份不明/账已被清扫）⇒ 放行：宁可少断喂，不可把同一个人误判成闯入者。
                case _ => true
          }
      }

  /** 控制权读数（spec / 未来观测面用）：当前 owner 的 holder 键。 */
  def owner: IO[Option[String]] = controlRef.get.map(_.owner)

  /** 会话的活跃连接数（spec 读数；同一浏览器多标签/多 holder 求和）。 */
  def connCount(sessionId: String): IO[Int] =
    instancesRef.get.map(_.values.filter(_.sessionId == sessionId).map(_.conns.size).sum)

  /**
   * 连接入账 + claim 裁决（`WebSocketRoutes` 在 `wsHub.register` 后、build 前调用；
   * 推帧经该连接 outbound 队列缓冲，随 serverConfig 同批送达）。禁 total 调用。
   *
   * `clientId` = 握手上的浏览器稳定身份（缺省 None = 老缓存页/无身份，落 session 退路）。
   */
  def onConnect(sessionId: String, connId: String, clientId: Option[String]): IO[Unit] =
    onConnect(sessionId, connId, ConsoleTakeover.ClientMeta(clientId = clientId))

  /** 握手腿入账（同端判据批：带端指纹/UA 类/来源 IP/自动化标记的完整身份）。 */
  def onConnect(sessionId: String, connId: String, meta: ConsoleTakeover.ClientMeta): IO[Unit] =
    if !enabled then IO.unit
    else
      val key = ConsoleTakeover.holderOf(sessionId, meta.clientId)
      IO.uncancelable { _ =>
        for
          now <- nowMs()
          _ <- sweepStale(now)
          _ <- addConn(key, sessionId, meta, connId, now)
          _ <- replayPending(key, connId)
          _ <- settle(key, connId)
        yield ()
      }

  /**
   * 在带身份声明（**握手 query 不可靠批 2026-11-03**）：浏览器在 ws open 后立刻上行
   * `{"type":"takeoverIdentify","clientId":"…"}`，本方法是它的落账核。
   *
   * 为什么必须有这条腿（根因实证）：实例身份自误报根修批（2026-11-02）起只认握手上的
   * `?clientId=`，而控制台的真实交付路径（门户/隧道腿、以及任何会重写请求目标的
   * 中转代理）**不保证把 query 送到引擎**——`stand.log` 2026-11-03 10:07–10:30 连续
   * 7 条连接全部以**会话 id**入账（`instance <sid> joined — no takeover (joining page
   * carries no client id …)`），其中一个还来自刚刚在 HTTP retake 体里带上 clientId 的
   * 同一浏览器 ⇒ `verdict` 恒 `Undecidable` ⇒ **永不提示、永不踢**（作者报障「手机端
   * 和电脑端同时在线，没有被挤掉」的直接成因；同时 `gateFrame` 也因身份不可证全放行，
   * 单实例语义整体失效）。故身份补一条**在带**通路：与 `?clientId=` 逐字同核
   * （[[ConsoleTakeover.holderOf]] + 同一 [[settle]]），差异只在时机——先按退路键
   * 入账，声明到达后[[migrateConn]]把连接账与所有权迁到 `c:<clientId>`，再重裁决。
   *
   * `clientId` 缺席（老缓存页/无 storage）⇒ 只回报当前 holder，零改动（静默空转）。
   * 返回值 = 本连接此后应使用的 holder 键（`WebSocketRoutes` 的 content-gate 读数）。
   */
  def onIdentify(sessionId: String, connId: String, clientId: Option[String]): IO[Option[String]] =
    onIdentifyDeclared(sessionId, connId, clientId.map(cid => ConsoleTakeover.ClientMeta(clientId = Some(cid))))

  /** 在带声明腿（带端指纹/自动化声明的完整身份形态；`None` = 声明缺席）。 */
  def onIdentifyDeclared(
    sessionId: String,
    connId: String,
    meta: Option[ConsoleTakeover.ClientMeta]
  ): IO[Option[String]] =
    if !enabled then IO.pure(Some(ConsoleTakeover.holderOf(sessionId, meta.flatMap(_.clientId))))
    else
      meta.flatMap(_.clientId) match
        case None =>
          instancesRef.get.map { m =>
            Some(
              m.collectFirst { case (k, i) if i.conns.contains(connId) => k }
                .getOrElse(ConsoleTakeover.holderOf(sessionId, None))
            )
          }
        case Some(cid) =>
          val full = meta.getOrElse(ConsoleTakeover.ClientMeta(clientId = Some(cid)))
          val key = ConsoleTakeover.holderOf(sessionId, Some(cid))
          IO.uncancelable { _ =>
            def migrateNote(moved: Boolean): IO[Unit] =
              if moved then
                logWith(
                  s"console-takeover: ${label(key)} declared identity in-band — " +
                    s"instance account migrated (handshake carried no clientId)",
                  key
                )
              else IO.unit
            for
              now <- nowMs()
              moved <- migrateConn(connId, key, sessionId, full, now)
              // 座位误判批（2026-12-06）：回前台续租申报**先于**任何「静默 ⇒ 死亡/让出」
              // 判定——静默的最可能成因是手机被系统挂起（hidden 期零 ping），不是座位易主。
              renewing <- if full.resuming then settleResume(key, full.hiddenMs, now) else IO.pure(false)
              // 只在真正换键（握手无 clientId ⇒ 退路键迁到身份键）时补推：握手已带身份
              // 的连接在 onConnect 已补过，这里再推即双帧（2026-11-21 裁定 6）。续租已成立
              // （座位就是本键）⇒ 不再补推那张卡（否则后台回来的手机端先收到一张「已被
              // 挤掉」再被收回——正是报障现象）；续租不成立（座位在别人手里）⇒ 照旧补推。
              _ <- if moved && !renewing then replayPending(key, connId) else IO.unit
              cur <- controlRef.get.map(_.owner)
              _ <- if moved && !cur.contains(key) then settle(key, connId) else IO.unit
              // 座位自愈批（反挡屏）：身份到达后声明键就是 owner ⇒ 握手期那张「座位没释放」
              // 的提示对本连接已不成立，立即定向收回（`stand.log` 2026-12-05 14:10–14:11 的
              // 每次刷新都卡在这条缝上：提示发了，随后证实是自己，卡片却无人收回）。
              _ <- if cur.contains(key) then clearRecovery(key) else IO.unit
              _ <- migrateNote(moved)
            yield Some(key)
          }

  /**
   * 连接出账（`onFinalize` 与 `wsHub.unregister` 同拍——关闭/EOF/异常/#960 判死回收
   * 四途同归）。只摘连接账：**掉线 ≠ 让位**，owner 不动、零出帧（僵尸回收不触发提示）。
   *
   * 实例账条目保留（不因零连接立刻删键）：同 clientId 的重连必须还能认出「这就是
   * 我」——键被删了就会退化成一次 fresh claim。真正失效交给
   * [[ConsoleTakeover.sweepStale]]（零连接 + 超窗）。
   *
   * 零出帧、零判定：掉线照旧不等于让位（此处不碰席位）。席位侧的活性时间腿已随
   * 静默接管批（2026-11-19）整体移除——席位变更只走「申请即静默接管」一条路，
   * 每次变更都通知失权端落草稿。
   */
  def onDisconnect(connId: String): IO[Unit] =
    if !enabled then IO.unit
    else
      instancesRef.update { m =>
        m.map { case (k, inst) =>
          if inst.conns.contains(connId) then k -> inst.copy(conns = inst.conns - connId)
          else k -> inst
        }
      } *> recoverySentRef.update(_ - connId) // 连接没了，提示账随之作废（防漏账长大）

  /**
   * 【重新接管】（收流管拦截 `takeoverRetake` 帧后调用）：owner 翻回本连接的实例 +
   * 向前主活跃连接反向踢 + 回执。未注册连接（Bearer）⇒ ok:false。
   */
  def handleRetake(connId: String, reply: Json => IO[Unit]): IO[Unit] =
    if !enabled then IO.unit
    else
      instancesRef.get.flatMap { m =>
        m.collectFirst { case (k, inst) if inst.conns.contains(connId) => k } match
          case None =>
            logger.warn(s"console-takeover: retake from unregistered conn $connId refused") *>
              reply(ConsoleTakeover.resultFrame(ok = false))
          case Some(key) =>
            IO.uncancelable { _ =>
              for
                cur <- controlRef.get.map(_.owner)
                _ <- cur match
                  case Some(c) if c == key =>
                    // 已是 owner（竞态窗：模态未收时所有权已回）——幂等 ok，零帧。
                    IO.unit
                  case _ =>
                    for
                      _ <- claimAndReverseKick(key, cur)
                      _ <- logWith(
                        s"console-takeover: ${label(key)} retook console control (ws leg)" +
                          cur.fold("")(p => s" — reverse takeover pushed to ${label(p)}"),
                        (key +: cur.toList)*
                      )
                    yield ()
                // 统一回执（already-owner 竞态腿同为幂等 ok；ok:false 只在未注册腿发）。
                _ <- reply(ConsoleTakeover.resultFrame(ok = true))
              yield ()
            }
      }

  /** 旧会话 retake 方法：HTTP 路由已移除，方法暂留待后端状态机收敛。 */
  def retakeBySession(sessionId: String, clientId: Option[String] = None): IO[ConsoleTakeover.RetakeOutcome] =
    if !enabled then IO.pure(ConsoleTakeover.RetakeOutcome.Disabled)
    else
      val key = ConsoleTakeover.holderOf(sessionId, clientId)
      IO.uncancelable { _ =>
        for
          cur <- controlRef.get.map(_.owner)
          kicked <- cur match
            case Some(c) if c == key =>
              // 已是 owner（竞态窗：模态未收时所有权已回）——幂等成功，零帧。
              IO.pure(0)
            case _ =>
              for
                kicked <- claimAndReverseKick(key, cur)
                _ <- logWith(
                  s"console-takeover: ${label(key)} retook console control (http leg) — " +
                    s"reverse takeover pushed to $kicked conn(s)" +
                    cur.fold("")(p => s" of ${label(p)}"),
                  (key +: cur.toList)*
                )
              yield kicked
        yield ConsoleTakeover.RetakeOutcome.Ok(kicked)
      }

  // ── 内部 ────────────────────────────────────────────────────────────────

  /**
   * 入账后的 claim 裁决（握手腿 `onConnect` 与在带声明腿 `onIdentify` 单源）：
   *   无主 ⇒ 首实例即位（零帧）；
   *   本键即 owner ⇒ 静默续位（刷新/多标签/重连/静默重座，零帧）；
   *   **自动化端 + 人类活跃主** ⇒ 观察位（同端判据批 C：不夺权、零帧）；
   *   **同端指纹** ⇒ 静默让位（同端判据批 A：换 clientId / 换入口的一次自我顶替）；
   *   本键 ∈ pastOwners ⇒ 旧主回连，向本连接推 superseded 通知，owner 不动；
   *   否则按 [[ConsoleTakeover.verdict]]：可证不同 ⇒ 翻位 + 向旧主**仍有可见活动**的
   *   连接尽力送达（同端判据批 B：已死/静默的旧端静默让位，不弹）；
   *   不可证 ⇒ 既不提示也不踢（假阴性可接受，假阳性不可接受）。
   */
  private def settle(key: String, connId: String): IO[Unit] =
    for
      now <- nowMs()
      m <- instancesRef.get
      cur <- controlRef.get.map(_.owner)
      _ <- cur match
        case None =>
          // 首实例即位：无事件。
          claim(key) *> logWith(
            s"console-takeover: ${label(key)} claimed console control (first instance)",
            key
          )
        case Some(c) if c == key =>
          // 刷新 / 同浏览器第二标签 / 掉线重连 / 静默重座（同 clientId）：静默续位，零帧。
          // 座位自愈批：本连接若曾收过自愈提示（身份未到时的误判），此刻已证实就是 owner，
          // 立即回收那张卡——否则它会一直盖在内容上（「刷新无效」的直接成因）。
          clearRecovery(key)
        case Some(prevOwner) =>
          val me = m.get(key)
          val prev = m.get(prevOwner)
          val automatedMe = me.exists(_.automated)
          // 座位误判批（2026-12-06，作者报障）：**入站帧静默不是座位空出的证据**。
          // 手机切后台时本页心跳整拍跳过、定时器被系统掐、socket 可能被杀，故「90s 无入站」
          // 在手机上就等于「切出去两分钟」（`stand.log` 2026-12-06 08:49:06 stale=116s 实证）。
          // 身份可证（有 clientId）的座位只认两条空出判据：①账上已无该实例；②静默超过
          // [[ConsoleTakeover.SeatSuspendGraceMs]]（挂起宽限窗）。身份不可证的老缓存页仍用
          // seatStaleMs——那种静默无法归因为挂起，且它的回归本来就走 Undecidable 腿。
          val identityKnown = prev.flatMap(_.clientId).isDefined
          val suspendMs = math.max(seatStaleMs, seatSuspendMs)
          val vacantMs = if identityKnown then suspendMs else seatStaleMs
          // 同一条纪律用在活人判据（批 C 观察位）：后台挂起的人类端仍算「活着的人」，
          // 否则一次切后台就把手机端的座位让给了自动化页（实测 09:09:53 那条 takeover）。
          val liveTtlMs = if identityKnown then math.max(activityTtlMs, suspendMs) else activityTtlMs
          // 座位归属以「是否存在另一个 clientId 实际持有」为准：同一个 clientId 的两次入账
          // 不是易主，静默即位、零帧、不记补推账。
          val sameClientAsPrev = ConsoleTakeover.sameClientId(me, prev)
          val prevHumanLive = prev.exists(p => !p.automated && ConsoleTakeover.isLive(p, now, liveTtlMs))
          val seatAgeMs = prev.map(p => math.max(0L, now - p.lastActivity)).getOrElse(-1L)
          // 座位自愈（座位自愈批 2026-12-05，作者令「任何超过『心跳周期×N + 30s』的座位
          // 一律强制接管，不询问、不挡屏」）：这条腿**先于**所有身份判据——僵尸座位不再
          // 需要人去点刷新，也不再借「身份不可证」把活人挡在门外。判据见
          // [[ConsoleTakeover.seatVacant]]（心跳 30s 一拍；身份可证的座位按挂起宽限窗收窄，
          // 座位误判批 2026-12-06）。
          val seatVacant = ConsoleTakeover.seatVacant(prev, now, vacantMs)
          pastOwnersRef.get.flatMap { past =>
            if sameClientAsPrev then
              claim(key) *> logWith(
                s"console-takeover: ${label(key)} same clientId as ${label(prevOwner)} " +
                  "(one device, one seat — silent claim, zero frames)",
                key,
                prevOwner
              )
            else if seatVacant then
              claim(key) *> logWith(
                s"seat takeover: stale=${if seatAgeMs < 0 then "-1" else (seatAgeMs / 1000L).toString}s — " +
                  s"${label(key)} took the seat unconditionally (owner ${label(prevOwner)} " +
                  (if prev.isEmpty then "has no live account"
                   else
                     s"has sent nothing for ${seatAgeMs / 1000L}s > ${vacantMs / 1000L}s" +
                       (if identityKnown then " — identity-known seat, background-suspend grace window"
                        else " — identity-less seat, stale window")) +
                  "); no prompt, no blocking card",
                key,
                prevOwner
              )
            else if automationSpectator && automatedMe && prevHumanLive then
              // 批 C：自动化端（Playwright/headless）不夺人类端的座位——落观察位。
              //
              // 假死座位批复核（插件协议修复批 2026-12-03 作者裁定④）：观察位此前是
              // **唯一**零帧的加入路径。当那个「活跃人类端」其实是孤儿浏览器（测试工具
              // 没关浏览器、进程还在、连接还在、心跳把 lastActivity 养着）时，新页面
              // 既不夺权、又收不到任何提示 = 无声空页（实测：新页面「失聪」，wake/mount
              // 全无回应）。故观察位也给加入者一条自愈提示帧：不夺权、不弹接管卡，
              // 只把「座位有人、点刷新/重开」这个事实摆到页面上。零接管帧语义不变。
              markSpectator(key) *>
                sendTo(connId, ConsoleTakeover.recoveryFrame(now, "automation-spectator", other = true)) *>
                noteRecovery(connId, now) *>
                logWith(
                  s"console-takeover: ${label(key)} joined as SPECTATOR (automated client never " +
                    s"displaces a live human console) — owner ${label(prevOwner)} untouched, " +
                    s"recovery notice pushed to the joining page (never a silent page)",
                  key,
                  prevOwner
                )
            else if ConsoleTakeover.sameEnd(me.flatMap(_.endprint), prev.flatMap(_.endprint)) then
              // 批 A：同端让位——同一物理端换了 clientId/换了入口，不是第二个端。
              claim(key) *> logWith(
                s"console-takeover: ${label(key)} same-end handover from ${label(prevOwner)} " +
                  s"(identical end fingerprint — clientId churn or a second origin of ONE device); " +
                  s"silent, zero frames",
                key,
                prevOwner
              )
            else if past.exists(_._1 == key) then
              // 旧主回连不反抢：owner 不动，向回连方本连接推 superseded 通知。
              // 若补推账已在本连接上补过（replayPending），不再重复推，保证每连接一帧。
              pendingNoticeRef.get.flatMap { pend =>
                if pend.contains(key) then
                  logWith(
                    s"console-takeover: ${label(key)} reconnected as non-owner — " +
                      s"superseded notice already replayed from pending ledger (owner ${label(prevOwner)} untouched)",
                    key,
                    prevOwner
                  )
                else
                  takeoverFrameFor(key, prevOwner, now).flatMap(f =>
                    sendTo(connId, f) *> logWith(
                      s"console-takeover: ${label(key)} reconnected as non-owner — " +
                        s"superseded notice sent to its connection (owner ${label(prevOwner)} untouched)",
                      key,
                      prevOwner
                    )
                  )
              }
            else
              ConsoleTakeover.verdict(
                me.flatMap(_.clientId),
                prev.flatMap(_.clientId),
                me.flatMap(_.endprint),
                prev.flatMap(_.endprint)
              ) match
                case ConsoleTakeover.Verdict.SameEnd =>
                  claim(key) *> logWith(
                    s"console-takeover: ${label(key)} same-end handover from ${label(prevOwner)} " +
                      s"(identical end fingerprint); silent, zero frames",
                    key,
                    prevOwner
                  )
                case ConsoleTakeover.Verdict.Conflict =>
                  // 2026-11-21 作者令（优先于批 B 的活动窗判据）：推给**所有已知旧连接**
                  // （不限 120s 活动窗），并把通知记入补推账——旧端此刻未连接/推送落空，
                  // 其下一次连接即补推，直到客户端 takeoverAck 确认。自动化/观察位仍不接
                  // 弹窗帧（它们不看控制台，弹窗只会污染自动化验证据）。
                  val prevConns = prev.filterNot(_.automated).map(_.conns.toList.sorted).getOrElse(Nil)
                  for
                    n <- nowMs()
                    _ <- claim(key)
                    _ <- if prev.exists(!_.automated) then updatePending(_ + (prevOwner -> n)) else IO.unit
                    frame <- takeoverFrameFor(key, prevOwner, n)
                    _ <- prevConns.traverse_(cid => sendTo(cid, frame))
                    _ <- logWith(
                      s"console-takeover: ${label(key)} took over from ${label(prevOwner)} — " +
                        s"takeover pushed to ${prevConns.size} known conn(s); notice pending until ack" +
                        s" (reason=${ConsoleTakeover.takeoverReason(me, prev)})" +
                        (if prevConns.isEmpty then " (no conn now: replayed on its next connect)" else ""),
                      key,
                      prevOwner
                    )
                  yield ()
                case ConsoleTakeover.Verdict.Undecidable(why) =>
                  // 身份不可证 ⇒ 不按真冲突裁决（假阳性不可接受）。但「不许静默零帧」
                  // （假死座位批 2026-12-03，作者令：新票据绝不能被判零帧）分两路：
                  //
                  // ① 死座位即位：先占位者已无活连接（中继 close-1001 后僵尸回收/
                  //    页面已关）或活动窗外零入站（半开 TCP/上游断连未回传）⇒ 它
                  //    收不到内容也看不见控制台，座位对它是空的——加入者（老缓存页、
                  //    兑新票据的页面、在带声明尚未到达的握手腿）直接即位并正常下发
                  //    帧。死座位无需推送：没有连接可推。否则交接死锁成「Undecidable
                  //    ⇒ 零帧」永久空页（`stand.log` 2026-12-03 06:48–07:04 成因）。
                  // ② 自动化端让位：座位被自动化页占着而加入者是真人页（老缓存页
                  //    无 clientId 可证）⇒ 真人即位（与批 C「自动化不夺人」同一方向；
                  //    否则真人永远收不到 seats，只剩自愈提示循环）。
                  // ③ 活座位自愈提示：旧主仍健康 ⇒ owner 不动，向加入者推一条
                  //    consoleRecovery（刷新/升级缓存的可见出路），绝不静默。
                  // 判死窗与座位空出窗同源（座位误判批 2026-12-06）：身份可证的座位在挂起
                  // 宽限窗内不算死——否则「切后台两分钟」的加入者会把还活着的手机端判成死座位。
                  if ConsoleTakeover.incumbentDead(prev, now, liveTtlMs) then
                    claim(key) *> logWith(
                      s"console-takeover: ${label(key)} claimed console control from a dead seat " +
                        s"(${label(prevOwner)} has no live console: conns=${prev.map(_.conns.size).getOrElse(0)}, " +
                        s"silentMs=${prev.map(p => now - p.lastActivity).getOrElse(-1L)}) — frames resume; zero frames pushed",
                      key,
                      prevOwner
                    )
                  else if prev.exists(_.automated) && !automatedMe then
                    claim(key) *> logWith(
                      s"console-takeover: ${label(key)} claimed console control back from an automated seat " +
                        s"(${label(prevOwner)} is automated; the joining human page outranks it)",
                      key,
                      prevOwner
                    )
                  else
                    // ③ 活座位自愈提示（**不是指控**，座位自愈批 2026-12-05）：owner 仍活着、
                    //    加入者身份不可证 ⇒ 只能如实说「座位还没释放」，**不得**指认「另一个
                    //    旧窗口」——身份不可证的那些案例（今天的实证：加入者就是 owner 自己
                    //    上一跳）里，所谓「另一个窗口」根本不存在。`other` 只在此刻**确实**
                    //    可证是另一个端时才为真（两侧 clientId 都在场且不同），前端据此选文案。
                    //    该提示已记入 [[ConsoleTakeover.recoverySentRef]]：一旦这条连接被证实
                    //    就是 owner，[[ConsoleTakeover.clearRecovery]] 会定向把它收回。
                    val other = ConsoleTakeover.provablyAnother(me, prev)
                    sendTo(connId, ConsoleTakeover.recoveryFrame(now, why, other)) *>
                      noteRecovery(connId, now) *> logWith(
                        s"console-takeover: ${label(key)} joined — no takeover ($why); " +
                          s"owner ${label(prevOwner)} untouched, recovery notice pushed to the joining page " +
                          s"(other-window=${if other then "yes" else "unproven"}; retracted as soon as this " +
                          s"connection is confirmed as the owner)",
                        key,
                        prevOwner
                      )
          }
    yield ()

  /**
   * 连接账迁移（在带声明腿）：把 `connId` 从它当前所在的实例账（退路键 = sessionId）
   * 挪到身份键 `key = c:<clientId>`，并把「所有权」「pastOwners 史」一并带过去
   * ——同一物理实例只是换了标签，**不是**新实例，故迁移本身零出帧（kick 与否由迁移
   * 之后的 [[settle]] 对**旧 owner** 裁决）。旧键的连接账摘空即删键（否则会留一条
   * 零连接的陈旧账，10 分钟后被 sweepStale 再记一行噪音）。
   *
   * 返回 true = 键确实变了（调用方据此跑一次重裁决）；false = 握手已带同一身份
   * （直连脸/老路径），零重复裁决。
   */
  private def migrateConn(
    connId: String,
    key: String,
    sessionId: String,
    meta: ConsoleTakeover.ClientMeta,
    now: Long
  ): IO[Boolean] =
    instancesRef.get.flatMap { m =>
      val oldKey = m.collectFirst { case (k, i) if i.conns.contains(connId) => k }
      if oldKey.contains(key) then addConn(key, sessionId, meta, connId, now).as(false)
      else
        for
          _ <- instancesRef.update { m2 =>
            val pruned = oldKey.fold(m2) { old =>
              m2.get(old) match
                case None => m2
                case Some(inst) =>
                  val left = inst.copy(conns = inst.conns - connId)
                  if left.conns.isEmpty then m2 - old else m2.updated(old, left)
            }
            val prev = pruned.get(key).getOrElse(ConsoleTakeover.Instance(key, sessionId, None, Set.empty, now))
            pruned.updated(key, ConsoleTakeover.merged(prev, sessionId, meta, Set(connId), now))
          }
          // 所有权与历史随标签走：迁移是**同一次落地的换键**（在带声明腿），不是身份
          // 变化，故 owner 随迁、写者席位不动（写入由 epoch 栅栏判定，与 holder 键无关）。
          _ <- oldKey.traverse_(old =>
            canvasExclusive(controlRef.update(s => if s.owner.contains(old) then s.copy(owner = Some(key)) else s))
          )
          _ <- oldKey.traverse_ { old =>
            pastOwnersRef.update { v =>
              v.map { case (k, t) => (if k == old then key else k, t) }
                .foldLeft(Vector.empty[(String, Long)]) { (acc, e) =>
                  if acc.exists(_._1 == e._1) then acc else acc :+ e
                }
            }
          }
        yield true
      end if
    }

  private def addConn(
    key: String,
    sessionId: String,
    meta: ConsoleTakeover.ClientMeta,
    connId: String,
    now: Long
  ): IO[Unit] =
    instancesRef.update { m =>
      val prev = m.get(key).getOrElse(ConsoleTakeover.Instance(key, sessionId, None, Set.empty, now))
      m.updated(key, ConsoleTakeover.merged(prev, sessionId, meta, Set(connId), now))
    }

  /**
   * 控制台可见活动戳（同端判据批 B）：入站帧（含心跳 ping）证明「这一端此刻真在看」。
   * 只更新本连接所属实例的 `lastActivity`；调用侧节流（最密 5s 一次），这里不做判断。
   */
  def noteActivity(connId: String): IO[Unit] =
    if !enabled then IO.unit
    else
      nowMs().flatMap(now =>
        instancesRef.update { m =>
          m.map { case (k, i) => if i.conns.contains(connId) then k -> i.copy(lastActivity = now) else k -> i }
        }
      )

  /** 观察位（同端判据批 C）：自动化端不得夺权，但内容闸对它放行。 */
  private def markSpectator(key: String): IO[Unit] =
    instancesRef.update { m =>
      m.get(key).fold(m)(i => m.updated(key, i.copy(spectator = true, automated = true)))
    }

  /** 日志附加面（同端判据批③：补齐「谁顶了谁」的证据位——sid/ip/ua 类/端指纹/自动化）。 */
  private def logWith(msg: String, keys: String*): IO[Unit] =
    instancesRef.get.flatMap { m =>
      val suffix = keys.distinct
        .map(k => s"${ConsoleTakeover.maskHolder(k)}=${ConsoleTakeover.describe(m.get(k))}")
        .mkString(" ")
      logger.info(if suffix.isEmpty then msg else s"$msg [$suffix]")
    }

  /**
   * 机会式陈旧清扫（每次入账先跑一次，O(实例数)，无后台 fiber）：
   * 「零活连接 且 超 `staleTtl` 无入账」⇒ 摘账；若摘掉的正是 owner ⇒ owner 一并
   * 清空（下一个连接就是普通首实例即位——零提示）。有活连接的实例永不清扫。
   */
  private def sweepStale(now: Long): IO[Unit] =
    instancesRef
      .modify { m =>
        val (dead, alive) = m.partition { case (_, i) => i.conns.isEmpty && (now - i.lastSeen) > staleTtlMs }
        (alive, dead.keySet)
      }
      .flatMap { dead =>
        if dead.isEmpty then IO.unit
        else
          // 席位与本类 owner 解耦（2026-11-18 作者令「控制台首实例即位不清画布席位」）：
          // 这里只清 **owner**（既有语义，逐字不变）。席位侧不再有任何时间腿（静默接管批
          // 2026-11-19：每次席位变更都必须通知失权端去落草稿，时间腿违反该不变量）——
          // 陈旧/已死持有者的席位无害：下一次申请静默接管即可用。
          canvasExclusive(
            controlRef.update { s =>
              if s.owner.exists(dead.contains) then s.copy(owner = None) else s
            }
          ) *>
            logger.info(
              s"console-takeover: swept ${dead.size} stale instance(s) " +
                s"[${dead.toList.sorted.map(label).mkString(", ")}] — owner cleared if among them"
            )
      }

  /**
   * 静默席位变更通知（静默接管批 2026-11-19）：把接管后的 epoch **定向**推给被顶下的
   * 写者的全部活连接。复用既有 `canvasWriterChanged` 帧（同型同载荷，无第二套协议）——
   * 广播那条腿在路由侧照旧，这里只是把「席位丢了」这件事**指向它真正该去的地方**，
   * 于是失权端的自动落草稿（前端）有一个确定、可测、单源的触发点，且与本方法同处
   * 序列化临界区（不与其他 claim 交错）。
   *
   * 零用户可见文案：前端收到后只静默把当前编辑缓冲落成未合并草稿，不弹任何阻断式通知。
   * 被顶下的写者若已死（零活连接）⇒ 无连接可送，那条路本就没有接收方（设计如实承认）。
   */
  private def notifyDisplacedWriter(displaced: Option[ConsoleTakeover.CanvasWriter], newEpoch: Long): IO[Unit] =
    displaced match
      case None => IO.unit
      case Some(w) =>
        val holderKey = ConsoleTakeover.holderOf(w.principal, Some(w.clientId))
        instancesRef.get
          .map(m => m.get(holderKey).map(_.conns.toList.sorted).getOrElse(Nil))
          .flatMap(_.traverse_(cid => sendTo(cid, ConsoleTakeover.writerChangedFrame(newEpoch))))

  private def claimAndReverseKick(key: String, prevOwner: Option[String]): IO[Int] =
    claim(key) *> reverseKickAfterClaim(key, prevOwner)

  // Shared post-transition path: Canvas performs its state transition atomically under
  // the same lock, so it cannot call claim(key) again (that would clear its writer).
  private def reverseKickAfterClaim(key: String, prevOwner: Option[String]): IO[Int] =
    for
      now <- nowMs()
      prevInst <- prevOwner.flatTraverse(p => instancesRef.get.map(_.get(p)))
      _ <- recordOwner(key)
      // Align with settle (2026-11-21): push to all known non-automated connections regardless
      // of activity window, and record pending notice for offline/missed reconnect replay.
      _ <- (prevOwner, prevInst) match
        case (Some(p), Some(inst)) if !inst.automated => updatePending(_ + (p -> now))
        case (Some(p), None) => updatePending(_ + (p -> now))
        case _ => IO.unit
      // 文案理由按身份判据取（座位误判批 2026-12-06）：可证另一个 clientId 才是「另一台设备」。
      mine <- instancesRef.get.map(_.get(key))
      frame <- prevOwner.flatTraverse(p => takeoverFrameFor(key, p, now).map(Some(_)))
      // 同 clientId 的连接不是「被顶下」的一方（座位没易主）——不推判定卡。
      _ <- prevInst
        .filterNot(_.automated)
        .filterNot(p => ConsoleTakeover.sameClientId(mine, Some(p)))
        .traverse_(p => p.conns.toList.sorted.traverse_(cid => frame.traverse_(f => sendTo(cid, f))))
    yield prevInst.filterNot(_.automated).map(_.conns.size).getOrElse(0)

  /**
   * 记 owner + pastOwners 账（LRU 帽内淘汰最旧）。写者席位与 owner 标签解耦
   *  （2026-11-18；静默接管批 2026-11-19 补齐反向：席位变更**不**翻 owner、**不**出帧）。
   */
  private def claim(key: String): IO[Unit] =
    canvasExclusive(
      controlRef.update(s => if s.owner.contains(key) then s else s.copy(owner = Some(key)))
    ) *> recordOwner(key) *>
      pendingNoticeRef.get.flatMap(m => if m.contains(key) then updatePending(_ - key) else IO.unit) *>
      // 座位自愈批：本键已是 owner ⇒ 它名下任何「座位没释放」的提示一律不成立，当场收回
      // （claim 是全类唯一的即位单点，故回收挂在这里即可覆盖 settle/retake 全部路径）。
      clearRecovery(key)

  private def recordOwner(key: String): IO[Unit] =
    nowMs().flatMap { now =>
      pastOwnersRef.update { v =>
        val pruned = v.filterNot(_._1 == key) :+ ((key, now))
        if pruned.length > ConsoleTakeover.PastOwnerCap then pruned.drop(pruned.length - ConsoleTakeover.PastOwnerCap)
        else pruned
      }
    }

  private def nowMs(): IO[Long] = IO.realTime.map(_.toMillis)

  /** 日志面脱敏：holder 键去掉 `c:`/`s:` 前缀后取前 8 位（与旧日志可读性同档）。 */
  private def label(holder: String): String = s"instance ${ConsoleTakeover.maskHolder(holder)}"

end ConsoleTakeover

object ConsoleTakeover:

  final case class CanvasWriter(principal: String, clientId: String, tabInstanceId: String, epoch: Long)

  final case class ControlState(
    owner: Option[String] = None,
    canvasEpoch: Long = 0L,
    writer: Option[CanvasWriter] = None
  )

  /**
   * 实例账（holder → 活跃连接 + 身份 + 最后入账时刻 + 端指纹 + 可见活动戳）。
   *
   * 同端判据批（2026-11-07）新增字段全部带缺省值：既有 spec 的构造面逐字不变
   * （`Instance(holder, sessionId, clientId, conns, lastSeen)` 仍编译且语义同旧）。
   *   · `endprint` —— 端指纹（UA 规范化短哈希）：同端的第二判据（批 A）；
   *   · `uaClass` / `ip` —— 日志证据位（批③：谁顶了谁，一眼可判）；
   *   · `automated` —— 自动化端标记（webdriver/headless UA，批 C）；
   *   · `spectator` —— 观察位（自动化端不夺权，见 [[ConsoleTakeover.settle]]）；
   *   · `lastActivity` —— 最近一次入站帧时刻（可见活动闸，批 B）；
   * 席位活性批曾加一枚 `goneSince`（无活连接腿的计时起点）；静默接管批（2026-11-19）
   * 席位侧活性腿整体移除，该字段一并删除（实例账回到纯连接/身份/活动账）。
   */
  final case class Instance(
    holder: String,
    sessionId: String,
    clientId: Option[String],
    conns: Set[String],
    lastSeen: Long,
    endprint: Option[String] = None,
    uaClass: String = "-",
    ip: Option[String] = None,
    automated: Boolean = false,
    spectator: Boolean = false,
    lastActivity: Long = 0L
  )

  /**
   * 连接身份声明（握手腿/在带声明腿同一形态）：clientId + 端指纹素材 + 来源 IP +
   * 自动化声明。`automatedDeclared` 由客户端 `navigator.webdriver` 上报（批 C），
   * `ua` 侧另有兜底判据（headless UA）——两条任一命中即自动化端。
   *
   * `hiddenMs`（座位误判批 2026-12-06）：客户端回前台时申报的**后台挂起时长**。
   * > 0 = 这一帧是「续租申报」而不是一次普通接入：它把「这段入站静默」归因为
   * 「手机切后台被系统挂起」（hidden 期本页一个 ping 都不发，见 ws.js HB 腿），
   * 而不是「持有者走了」。见 [[ConsoleTakeover]] 的 settleResume。
   */
  final case class ClientMeta(
    clientId: Option[String] = None,
    ua: Option[String] = None,
    ip: Option[String] = None,
    automatedDeclared: Boolean = false,
    hiddenMs: Long = 0L
  ):
    def endprint: Option[String] = ConsoleTakeover.endprintOf(ua)
    def uaClass: String = ConsoleTakeover.uaClass(ua)
    def automated: Boolean = automatedDeclared || ConsoleTakeover.uaLooksAutomated(ua)
    def resuming: Boolean = hiddenMs > 0L

  /** 实例账的字段合并核（入账/迁移单源）：身份以最近一次入账为准，连接集只增。 */
  def merged(prev: Instance, sessionId: String, meta: ClientMeta, added: Set[String], now: Long): Instance =
    prev.copy(
      sessionId = sessionId,
      clientId = meta.clientId.orElse(prev.clientId),
      endprint = meta.endprint.orElse(prev.endprint),
      uaClass = if meta.uaClass == "-" then prev.uaClass else meta.uaClass,
      ip = meta.ip.orElse(prev.ip),
      automated = prev.automated || meta.automated,
      conns = prev.conns ++ added,
      lastSeen = now,
      lastActivity = now
    )

  /** 「此刻真有可见活动」：存在活连接 且 `ttlMs` 内有过入站帧（同端判据批 B 的唯一判据）。 */
  def isLive(inst: Instance, nowMs: Long, ttlMs: Long): Boolean =
    inst.conns.nonEmpty && (nowMs - inst.lastActivity) <= ttlMs

  /**
   * 「先占位的座位已经死了」（假死座位批 2026-12-03 的唯一判据）：
   *   · 账上零活连接 ⇒ 它的所有连接都已关闭/被僵尸回收，座位对它是空的；
   *   · 或虽挂着连接但入站活动窗（[[ActivityTtlMs]]，缺省 120s = 心跳 30s 连丢四拍）
   *     内零入站帧 ⇒ 假死连接（半开 TCP / 上游断连未回传 / 页面已冻结），
   *     它既收不到内容也看不见控制台。
   * 两条都成立的前提是**本进程没见到它有任何最新证据**，故即位对活人零副作用。
   *
   * 反向红线（负控）：旧主 `conns` 非空且窗口内有入站帧 ⇒ 不在此列，仍走既有裁决
   * （同端静默让位 / 真冲突推 takeover / 不可证只发自愈提示），绝不因「新票据」顶掉活人。
   *
   * 与 [[ConsoleTakeover.seatVacant]] 的分工（座位自愈批 2026-12-05）：本判据用于
   * 「身份不可证」分支的即位裁决；seatable 的强制残龄是**先于全部身份判据**的无条件
   * 接管腿，阈值更宽（90s）且不区分身份——两条腿互补，不是同一判据的两份拷贝。
   */
  def incumbentDead(inst: Option[Instance], nowMs: Long, ttlMs: Long): Boolean =
    inst.exists(i => i.conns.isEmpty || (nowMs - i.lastActivity) > ttlMs)

  /**
   * **座位强制残龄**（座位自愈批 2026-12-05，作者令：「任何超过『心跳周期×N
   * + 30s』的座位一律强制接管（不询问、不挡屏）」）。
   * 心跳是客户端 30s 一拍（`web/js/ws.js` HB_INTERVAL_MS，服务端 `noteActivity` 最密
   * 5s 记一次），故 30×2 + 30 = 90s：连丢两拍再加 30s 余量。活着的窗口每拍都在刷新
   * `lastActivity`，落在窗外**在几何上**就不可能——这是「不误伤活人」的依据，不是经验值。
   */
  val SeatStaleMs: Long = 90L * 1000L

  /**
   * **后台挂起宽限窗**（座位误判批 2026-12-06，作者报障「手机切后台再回来就要求重新接管，
   * 我没有在其他设备上接管」）。
   *
   * 事实依据：手机浏览器切到后台/被系统挂起时，本页 `visibilitychange=hidden` ⇒ 心跳整拍
   * 跳过（`web/js/ws.js` HB 腿），移动浏览器还会把定时器掐掉，socket 也可能被直接杀掉。
   * 由此「入站帧静默」在手机上**不是**「持有者走了」的证据：实测 `stand.log`
   * 2026-12-06 08:49:06 `seat takeover: stale=116s … has sent nothing for 116s > 90s` 就是
   * 一次普通的「切到其他 app 两分钟」。90s 的强制残龄对后台页必然误判。
   *
   * 故：**身份可证**（有 clientId）的座位只认两条空出判据——①账上已无该实例；②静默超过
   * 本窗。取值 10 分钟 = [[ConsoleTakeover.StaleTtlMs]]（陈旧账清扫窗）同量级：账还在，
   * 就当它「可能只是挂着」。身份不可证的老缓存页仍走 90s（[[SeatStaleMs]]），那种静默
   * 无法归因为挂起，且它的回归本来就走 Undecidable 腿。
   *
   * 反向红线（负控，不许「一律不弹卡」糊过去）：座位归属以「是否存在另一个 clientId
   * 实际持有」为准——真接管走 [[ConsoleTakeover.Verdict.Conflict]] 身份判据，与本窗无关，
   * 仍照旧弹卡（文案带 `reason=other-device`）。
   */
  val SeatSuspendGraceMs: Long = 10L * 60L * 1000L

  /**
   * 「座位已经空出、必须无条件接管」（座位自愈批 2026-12-05，[[ConsoleTakeover.settle]]
   * 的第一条腿）：账上已无该 owner 的实例（账被清扫/迁移走了）⇒ 空；或最后入站帧距今
   * 超过 `staleMs` ⇒ 空。落在窗外即**无条件即位**，不询问、不弹卡、不需要人点刷新。
   * 清理依据：座位在服务端只有这一份权威账（`instancesRef`），账上证据过期 = 座位无主。
   */
  def seatVacant(inst: Option[Instance], nowMs: Long, staleMs: Long): Boolean =
    inst.forall(i => (nowMs - i.lastActivity) > staleMs)

  /**
   * 「确实还有另一个活着的端」（座位自愈批 2026-12-05 的文案判据，作者令「不要再冤枉
   * 窗口」）：只有两侧 clientId **都在场且不同**才算可证是另一个端。任一缺席（老缓存页、
   * 门户腿握手丢身份、加入者其实就是 owner 自己）⇒ false ⇒ 前端禁说「另一个旧窗口」。
   */
  def provablyAnother(mine: Option[Instance], prev: Option[Instance]): Boolean =
    (mine.flatMap(_.clientId), prev.flatMap(_.clientId)) match
      case (Some(a), Some(b)) => a != b
      case _ => false

  /**
   * 「就是同一个端」（座位误判批 2026-12-06）：两侧 clientId 都在场且相同 ⇒ 这是同一个
   * 浏览器的两次入账（迁移中间态 / 上一跳残留），座位**没有易主**。
   *
   * 座位是否丢失的唯一权威判据是「是否存在**另一个** clientId 实际持有」
   * （[[ConsoleTakeover.provablyAnother]] 的补集），不是入站帧静默——静默跑不赢
   * 手机后台挂起（[[ConsoleTakeover.SeatSuspendGraceMs]]）。
   */
  def sameClientId(mine: Option[Instance], prev: Option[Instance]): Boolean =
    (mine.flatMap(_.clientId), prev.flatMap(_.clientId)) match
      case (Some(a), Some(b)) => a == b
      case _ => false

  /**
   * 服务端→加入者的自愈提示帧（假死座位批 2026-12-03）：身份不可证、旧主仍活着时，
   * 加入者收不到内容但**必须**知道为什么、以及怎么恢复——绝不许静默零帧。
   * 前端按 `type` 分派（`takeoverModal.js`），并用 `consoleRecoveryAck{at}` 回执消音。
   *
   * `other`（座位自愈批 2026-12-05，作者令「文案不再冤枉人」）：
   *   true  = **确实**可证还有另一个活着的端占着座位（两侧 clientId 都在场且不同）
   *           ⇒ 前端才可以说「另一个已打开的窗口」；
   *   false = 身份不可证（含「加入者其实自己就是 owner」这种最常见的情形）
   *           ⇒ 前端只能说「上一个窗口的座位还没释放，正在收回」，不指认具体窗口。
   */
  def recoveryFrame(atMs: Long, why: String, other: Boolean = false): Json =
    Json.obj(
      "type" -> "consoleRecovery".asJson,
      "at" -> atMs.asJson,
      "reason" -> why.asJson,
      "hint" -> "refresh-or-upgrade".asJson,
      "other" -> other.asJson
    )

  /**
   * 服务端→加入者的**提示回收**帧（座位自愈批 2026-12-05）：那条 `consoleRecovery`
   * 所描述的处境已经不成立（本连接被证实就是 owner / 座位已被接管）⇒ 撤卡，别挡屏。
   * `at` 与当初提示帧的 `at` 相等，前端据此只收自己那张（不误收新一轮的卡）。
   */
  def recoveryClearFrame(atMs: Long): Json =
    Json.obj("type" -> RecoveryClearFrameType.asJson, "at" -> atMs.asJson)

  /** 提示回收帧型（前端 `ws.js` GLOBAL 路由 + `takeoverModal.js` 消费点同源比较点）。 */
  val RecoveryClearFrameType: String = "consoleRecoveryClear"

  /**
   * 席位变更帧（静默接管批 2026-11-19 单源）：新 epoch 广播/定向送达给**全部**已连端
   * （路由侧广播腿）与**被顶下的写者**（[[ConsoleTakeover.notifyDisplacedWriter]] 定向腿）。
   * 帧型与载荷沿用既有 `canvasWriterChanged`（不新增第二套协议）：前端按
   * `msg.epoch > 自己持有的 epoch` 判「我丢了席位」，静默落草稿。
   */
  def writerChangedFrame(epoch: Long): Json =
    Json.obj("type" -> "canvasWriterChanged".asJson, "epoch" -> epoch.asJson)

  /** 可见活动窗（缺省 120s）：手机端心跳 30s 一拍 ⇒ 连续两拍丢失才算「没在看」。 */
  val ActivityTtlMs: Long = 120L * 1000L

  /** 端指纹：UA 规范化（trim + 折叠空白）后的 SHA-256 前 6 字节十六进制（排除隧道/JDK 默认 UA）。 */
  def endprintOf(ua: Option[String]): Option[String] =
    ua.map(_.trim.replaceAll("\\s+", " "))
      .filter(u => u.nonEmpty && !u.startsWith("Java-http-client/"))
      .map { u =>
        val md = java.security.MessageDigest.getInstance("SHA-256")
        md.digest(u.getBytes(java.nio.charset.StandardCharsets.UTF_8)).take(6).map(b => f"${b & 0xff}%02x").mkString
      }

  /** UA 类（日志证据位；判不出 = `-`）。只做可读分类，不作身份键。 */
  def uaClass(ua: Option[String]): String =
    ua.getOrElse("") match
      case u if u.isEmpty => "-"
      case u if uaLooksAutomated(Some(u)) =>
        if u.contains("iPhone") || u.contains("Android") then "mobile-headless" else "headless-browser"
      case u if u.contains("iPhone") => "iphone"
      case u if u.contains("iPad") => "ipad"
      case u if u.contains("Android") => "android"
      case u if u.contains("Macintosh") => "mac"
      case u if u.contains("Windows") => "windows"
      case _ => "other"

  /** 自动化端判据（批 C 兜底腿）：仅匹配 Headless / PhantomJS；Electron 桌面端是真实人类客户端。 */
  def uaLooksAutomated(ua: Option[String]): Boolean =
    ua.exists(u => u.contains("Headless") || u.contains("PhantomJS"))

  /** 同端判据（批 A 单源）：两枚端指纹都在场且相等。任一缺席 ⇒ false（退回 clientId 口径）。 */
  def sameEnd(mine: Option[String], prev: Option[String]): Boolean =
    (mine, prev) match
      case (Some(a), Some(b)) => a == b
      case _ => false

  /** 日志证据位（批③：补最小埋点——sid/ip/ua 类/端指纹/自动化，永不含 token）。 */
  def describe(inst: Option[Instance]): String =
    inst match
      case None => "sid=? ip=? ua=? end=? auto=?"
      case Some(i) =>
        val sid = i.sessionId.take(8)
        s"sid=$sid ip=${i.ip.filter(_.nonEmpty).getOrElse("-")} ua=${i.uaClass} " +
          s"end=${i.endprint.getOrElse("-")} auto=${if i.automated then "yes" else "no"}" +
          (if i.spectator then " spectator=yes" else "")

  /** 【重新接管】HTTP 腿的裁决（`retakeBySession`）：Ok 带反向踢送达连接数；Disabled = 总闸关。 */
  sealed trait RetakeOutcome extends Product with Serializable

  object RetakeOutcome:
    final case class Ok(kickedConns: Int) extends RetakeOutcome
    case object Disabled extends RetakeOutcome

  /**
   * 接管判定（单源）：
   *   SameEnd                      —— **同端指纹**（批 A）⇒ 静默让位/并账，零帧零弹窗；
   *   Conflict                     —— 两个可证不同的客户端（真并发抢占）；
   *   Undecidable(why)             —— 任一方 clientId 不明 ⇒ 不提示不踢（假阴性可接受）。
   */
  enum Verdict:
    case SameEnd
    case Conflict
    case Undecidable(why: String)

  def verdict(
    mine: Option[String],
    prev: Option[String],
    mineEnd: Option[String] = None,
    prevEnd: Option[String] = None
  ): Verdict =
    if sameEnd(mineEnd, prevEnd) then Verdict.SameEnd
    else
      (mine, prev) match
        case (Some(a), Some(b)) if a != b => Verdict.Conflict
        case (Some(_), Some(_)) => Verdict.Undecidable("same client id (refresh / second tab / reseat)")
        case (None, _) => Verdict.Undecidable("joining page carries no client id (legacy cache)")
        case (_, None) => Verdict.Undecidable("incumbent carries no client id (legacy cache)")

  /** pastOwners 账帽（淘汰最旧）：内存态、会话 ≤30d 寿命，64 富余。 */
  val PastOwnerCap: Int = 64

  /** 实例账陈旧窗（缺省 10 分钟）：零活连接 + 超窗无入账 ⇒ 摘账（owner 随之清空）。 */
  val StaleTtlMs: Long = 10L * 60L * 1000L

  /** 总闸 env 名（裸后缀；`Branding.env` 补品牌前缀/NEBFLOW_ 回退）。 */
  val EnvName: String = "CONSOLE_SINGLE_INSTANCE"

  /** 自动化端观察位开关（同端判据批 C，裸后缀）：`off/0/false/no` = 回退旧行为（自动化端照常夺权）。 */
  val AutomationEnvName: String = "CONSOLE_AUTOMATION_SPECTATOR"

  /** 观察位开关读数（boot 一次）：缺省开——自动化验跑不该顶掉作者的控制台。 */
  lazy val automationSpectator: Boolean =
    Branding
      .env(AutomationEnvName)
      .map(v => !OffValues.contains(v.trim.toLowerCase))
      .getOrElse(true)

  /** 关闭值集合（大小写不敏感）；缺省与其余值 = 启用。 */
  private val OffValues: Set[String] = Set("off", "0", "false", "no")

  /** 总闸读数：boot 一次读 env（进程级常量）。缺省启用（本批即产品行为）。 */
  lazy val defaultEnabled: Boolean =
    Branding.env(EnvName).map(v => !OffValues.contains(v.trim.toLowerCase)).getOrElse(true)

  /** 路由侧缺省实例（`connGuard.disabled` 同款缝）：既有构造点零改动、行为零漂移。 */
  lazy val disabled: ConsoleTakeover =
    new ConsoleTakeover((_, _) => IO.unit, NebflowLogger.forName("nebflow.console-takeover"), enabled = false)

  /**
   * holder 键（实例身份）：有 `clientId` ⇒ `"c:<clientId>"`（同一浏览器的刷新/多标签/
   * 后台恢复/静默重座恒同键）；无 ⇒ 退路用 sessionId 原值（老缓存页与既有 spec
   * 的构造面，行为与 2026-10-27 批一致）。
   * `c:` 前缀避免与 sessionId 撞键（会话 id 是 base64url 随机串，理论可撞；
   * 撞了也只是把无关实例并成一个 holder，不能越权——鉴权不在本表）。
   */
  def holderOf(sessionId: String, clientId: Option[String]): String =
    clientId.map(c => "c:" + c).getOrElse(sessionId)

  /** 日志脱敏（前 8 位）。 */
  def maskHolder(holder: String): String =
    val bare = if holder.startsWith("c:") then holder.drop(2) else holder
    bare.take(8)

  /**
   * 服务端→旧实例的接管帧（无 sessionId：前端 GLOBAL 路由，不抢 activeView）。
   *
   * `reason`（座位误判批 2026-12-06，作者令「弹卡文案必须区分两种情形，不许共用一句」）：
   *   [[TakeoverReasonOtherDevice]] ⇒ 可证**另一台设备**确实接管（两侧 clientId 都在场且不同，
   *     即 [[ConsoleTakeover.provablyAnother]] 为真）；`otherUa` 给出对方的端类读数（可能为 "-"）。
   *   [[TakeoverReasonInterrupted]]  ⇒ 无法证明另有设备（自己上一跳的残留 / 门户腿丢了身份）
   *     ⇒ 前端只说「连接中断期间让出了座位」，绝不指控一台并不存在的设备。
   *   缺省空串 ⇒ 老前端原句兜底（零漂移）。
   */
  def takeoverFrame(
    atMs: Long,
    reason: String = "",
    otherUa: String = ""
  ): Json =
    val base = Json.obj("type" -> "takeover".asJson, "at" -> atMs.asJson)
    if reason.isEmpty then base
    else base.deepMerge(Json.obj("reason" -> reason.asJson, "otherUa" -> otherUa.asJson))

  /**
   * 服务端→**本键**的接管卡定向收回帧（座位误判批 2026-12-06）：回前台按同一 clientId
   * 续租成功 ⇒ 那张断言「已被挤掉」的卡当场撤掉（零弹卡、零整页刷新）。`at` 与当初
   * `takeover` 帧的 `at` 相等，前端据此只收自己那张。
   */
  def takeoverClearFrame(atMs: Long): Json =
    Json.obj("type" -> TakeoverClearFrameType.asJson, "at" -> atMs.asJson)

  /** 接管卡收回帧型（前端 `ws.js` GLOBAL 白名单 + `takeoverModal.js` 消费点同源比较点）。 */
  val TakeoverClearFrameType: String = "takeoverClear"

  /** 可证另一台设备接管（文案腿 ①）。 */
  val TakeoverReasonOtherDevice: String = "other-device"

  /** 无法证明另有设备（文案腿 ②）。 */
  val TakeoverReasonInterrupted: String = "interrupted"

  /**
   * 帧文案理由：可证另一个 clientId 持有 ⇒ other-device；否则 interrupted。
   * 两腿共用此单源，禁各自字符串比较。
   */
  def takeoverReason(mine: Option[Instance], prev: Option[Instance]): String =
    if provablyAnother(mine, prev) then TakeoverReasonOtherDevice else TakeoverReasonInterrupted

  /** 补推账落盘编码：`{ "<holderKey>": <at ms>, … }`。 */
  def encodePending(m: Map[String, Long]): String =
    Json.fromFields(m.map { case (k, v) => k -> Json.fromLong(v) }).noSpaces

  /** 启动读回（同步，仅 boot 一次）：缺文件/坏文件 ⇒ 空账（不阻断启动，坏内容不静默吞：记 stderr 不可得，故以空账兜底并在日志由调用方可见）。 */
  def loadPending(path: java.nio.file.Path): Map[String, Long] =
    try
      if java.nio.file.Files.exists(path) then
        io.circe.parser
          .parse(java.nio.file.Files.readString(path))
          .toOption
          .flatMap(_.asObject)
          .map { obj =>
            obj.toList.flatMap { case (k, v) => v.asNumber.flatMap(_.toLong).map(k -> _) }.toMap
          }
          .getOrElse(Map.empty)
      else Map.empty
    catch case _: Exception => Map.empty

  /** retake 回执帧。 */
  def resultFrame(ok: Boolean): Json = Json.obj("type" -> "takeoverResult".asJson, "ok" -> ok.asJson)

  /**
   * 内容帧闸放行集（[[ConsoleTakeover.gateFrame]]）：被顶出连接只喂接管协议帧。
   * 集中一处，禁各调用点自列（第二份判据 = 漂移源）。
   */
  private val GatePassTypes: Set[String] =
    Set("takeover", "takeoverResult", "consoleRecovery", RecoveryClearFrameType, TakeoverClearFrameType)

  /** 帧是否属于接管协议（廉价 parse + type 比对；非 JSON/异型 ⇒ false）。 */
  def isProtocolFrame(text: String): Boolean =
    io.circe.parser
      .parse(text)
      .flatMap(_.hcursor.downField("type").as[String])
      .toOption
      .exists(GatePassTypes)

  /** 收流管判别（廉价 parse + type 比对；非 JSON/异型 ⇒ false 走常规分派）。 */
  def isRetakeFrame(text: String): Boolean =
    io.circe.parser
      .parse(text)
      .flatMap(_.hcursor.downField("type").as[String])
      .toOption
      .contains("takeoverRetake")

  /** 客户端接管通知确认帧 `{"type":"takeoverAck","at":ms}`（2026-11-21 补推账）。 */
  def isAckFrame(text: String): Boolean =
    io.circe.parser
      .parse(text)
      .flatMap(_.hcursor.downField("type").as[String])
      .toOption
      .contains("takeoverAck")

  /** 自愈提示回执帧 `{"type":"consoleRecoveryAck","at":ms}`（假死座位批 2026-12-03，纯消音面）。 */
  def isRecoveryAckFrame(text: String): Boolean =
    io.circe.parser
      .parse(text)
      .flatMap(_.hcursor.downField("type").as[String])
      .toOption
      .contains("consoleRecoveryAck")

  /** 确认帧的 at（缺席/坏体 ⇒ None，静默忽略）。 */
  def ackAt(text: String): Option[Long] =
    io.circe.parser.parse(text).flatMap(_.hcursor.downField("at").as[Long]).toOption

  /** 帧型常量（客户端 `ws.js` 与前端静态哨兵 `scripts/check-takeover-identify.mjs` 同源比较点）。 */
  val IdentifyFrameType: String = "takeoverIdentify"

  /** 声明体 clientId 上限（与握手上的 `?clientId=`、HTTP retake 体同档）。 */
  val ClientIdMax: Int = 128

  /** 收流管判别：在带身份声明帧（**握手 query 不可靠批 2026-11-03**）。 */
  def isIdentifyFrame(text: String): Boolean =
    io.circe.parser
      .parse(text)
      .flatMap(_.hcursor.downField("type").as[String])
      .toOption
      .contains(IdentifyFrameType)

  /**
   * 从声明帧里取 clientId（与 [[isIdentifyFrame]] 同一 parse 口径：trim 后非空且
   * 不超 [[ClientIdMax]]；异型/坏体 ⇒ None = 按缺席走退路，绝不因坏帧断连）。
   */
  def declaredClientId(text: String): Option[String] =
    io.circe.parser
      .parse(text)
      .toOption
      .flatMap(_.hcursor.downField("clientId").as[String].toOption)
      .map(_.trim)
      .filter(id => id.nonEmpty && id.length <= ClientIdMax)

  /** 在带身份声明帧（客户端 → 服务端；`ConsoleTakeover.onIdentify` 消费）。 */
  def identifyFrame(clientId: String): Json =
    Json.obj("type" -> IdentifyFrameType.asJson, "clientId" -> clientId.asJson)

  /**
   * 声明帧的自动化标记（同端判据批 C，客户端腿）：`{"automated":true}` = 本页由
   * `navigator.webdriver` 判定为自动化（Playwright/Puppeteer/Selenium）。坏体/缺席
   * ⇒ false（只有真声明才算，绝不按缺席推定）。
   */
  def declaredAutomated(text: String): Boolean =
    io.circe.parser
      .parse(text)
      .toOption
      .flatMap(_.hcursor.downField("automated").as[Boolean].toOption)
      .getOrElse(false)

  /**
   * 声明帧的**后台挂起时长**（座位误判批 2026-12-06，客户端腿）：`{"hiddenMs":ms}` =
   * 本页从 hidden 回到 visible 后申报的实测后台时长（`Date.now()` 差值，客户端算）。
   * 坏体/缺席/负数 ⇒ 0（0 = 不是续租申报，走普通接入路径）。上限 24h：防呆值只挡
   * 明显的坏体（如把秒当毫秒），正常挂起再长也不该被当异常。
   */
  def declaredHiddenMs(text: String): Long =
    io.circe.parser
      .parse(text)
      .toOption
      .flatMap(_.hcursor.downField("hiddenMs").as[Long].toOption)
      .map(ms => math.max(0L, math.min(ms, 24L * 60L * 60L * 1000L)))
      .getOrElse(0L)

end ConsoleTakeover
