package nebflow.core.tools

import io.circe.JsonObject

/**
 * **远端 shell 车道的线级契约**（delegate 项目绑定 S1 收口批，2026-11-29）。
 *
 * 为什么必须有这一层（缺陷本体，实测见 `DelegateProjectBindingRemoteLaneSpec`）：
 * 绑定批把「绑定腿的默认起步目录 = 项目根」写成下游请求的 `cwd` 参数，而接收面按
 * 「`cwd` = 模型显式单次」处理（[[ShellSession.execute]] 的回写判据明确把 `oneShotCwd`
 * 排除在会话记账推进之外）。于是绑定腿**每条**调用都被按次钉回项目根 —— S1 的
 * 「同一会话前台成功命令后保留 cwd」在**主用腿**（绑定的 delegate）上永不生效。
 * 座椅（默认起点）与一次性 cwd 是两种语义，不能共用一个键。
 *
 * 另外，去掉按次钉定后，隔离不能丢：改前所有远端 Bash 在接收端共用字面
 * `"default"` 这一个 shell 会话（[[ShellSession]] 键 = `ctx.sessionId`；远端请求
 * 没有会话身份 ⇒ [[BashTool]] 回落 `"default"`）。同一设备上两个 delegate 就会串
 * 目录。故本批同时给出**车道键**：发送侧只从**引擎侧会话身份**取（`ctx.sessionId`，
 * 不是模型参数、更不是命令 stdout 自报），接收端把它当 shell 会话键 —— 一条
 * delegate 一条车道，跨 delegate 零共享。
 *
 * 线级形态（三条键，语义互斥、各自可判）：
 *  - [[SeatCwdParam]]：**座椅**（引擎默认起点）。接收端只把它当会话初 cwd（首次
 *    起点），**不**抑制会话记账推进；会话已存在时它不重新钉定。
 *  - [[SessionParam]]：**车道键**。接收端据此选 shell 会话（不同 delegate 不同键）。
 *  - `cwd`（既有键，**不**在本对象里）：**显式单次**，本条命令在指定目录起步且
 *    **不**写回会话记账 —— 语义逐字不变（模型给的 cwd、以及旧宿主的下发都走它）。
 *
 * 座椅的**旧面镜像**（混合版本过渡的唯一让步，判据见 [[ofParams]]）：绑定腿同时下发
 * `cwd` = 同一个根。已升级的接收端把这份镜像识别为「座椅的旧面镜像」并剥离（否则它
 * 会被当成一次性 cwd，S1 又失效）；**未升级**的接收端不认识 `seatCwd`，仍按旧语义读
 * `cwd` ⇒ 该设备上行为逐字不变（每调用钉回项目根），只是还没有 S1。没有这份镜像时，
 * 未升级的对端会拿不到任何起步目录（回落到进程 cwd）—— 那才是真的回归。
 *
 * 兼容面（双向）：旧宿主不发改写后的键 ⇒ 接收端行为逐字不变（`cwd` 仍按次钉定、
 * 会话仍走 `"default"`）；新宿主对旧接收端下发未知键 ⇒ 旧接收端只读它认识的键，同样
 * 逐字不变。故本契约可单侧先落地，无版本握手（唯一需要握手的是 S1 本身的收益）。
 */
object RemoteShellLane:

  /** 座椅 cwd（引擎侧默认起步目录；只在会话创建时生效）。 */
  val SeatCwdParam: String = "seatCwd"

  /**
   * 旧面镜像显式标记：绑定腿为未升级对端同时下发 `cwd = boundRoot` 时置为 `true`。
   * 已升级接收端只认本显式标记，**绝不**以 `cwd == seatCwd` 路径相等推断用户意图
   * （模型显式传 `cwd = boundRoot` 时本标记缺席，按一次性 `oneShotCwd` 处理、不推进记账）。
   */
  val SeatMirrorParam: String = "seatCwdMirror"

  /** 车道键（发送侧引擎会话身份；接收端按 `(已认证来源, 会话)` 绑定）。 */
  val SessionParam: String = "shellSession"

  /**
   * 车道键前缀。两个要求：① **不**与接收端本机会话命名空间相撞（`node-` /
   * `dispatcher-` 前缀在 [[BgTaskRegistry.originFor]] 等判据里有语义，撞上会改写
   * 后台记录的 origin）；② 可读，便于在接收端日志里认出「这是远端来的车道」。
   */
  val KeyPrefix: String = "remote:"

  /**
   * **宿主侧已接管的分离作业**标记（跨设备后台）：宿主把 `run_in_background` /
   * `persistent` 摘除后以**同步** exec 代跑（自己等结果、自己通知），对端因此只看到
   * 一条普通同步命令。若不额外标记，「后台不回写」的 S1 判据在设备侧就不成立——一条
   * `cd x && …` 的设备后台任务会把车道挪走。收到本键 ⇒ 该条 exec 照常执行、照常出读数，
   * 但**不**推进会话 cwd 记账（[[ToolContext.detachedExec]]）。
   */
  val DetachedParam: String = "detachedExec"

  /** 线级私有键集合：模型工具入参禁止携带/伪造，进工具面前一律剥离。 */
  val PrivateKeys: Set[String] = Set(SeatCwdParam, SeatMirrorParam, SessionParam, DetachedParam)

  /** 剥离所有线级私有键（宿主派发前与接收端进工具前共用）。 */
  def stripPrivateKeys(params: JsonObject): JsonObject =
    PrivateKeys.foldLeft(params)((acc, k) => acc.remove(k))

  /**
   * 车道键的唯一构造点：入参只接受**引擎侧**会话身份（None/空 ⇒ None = 旧行为，
   * 接收端按已认证来源隔离的默认车道运行）。
   */
  def laneKey(sessionId: Option[String]): Option[String] =
    sessionId.map(_.trim).filter(_.nonEmpty).map(id => KeyPrefix + id)

  private def sanitizeSegment(raw: String, fallback: String): String =
    val cleaned = raw.trim.replace('/', '_').replace(':', '_')
    if cleaned.isEmpty then fallback else cleaned

  /**
   * 接收端唯一会话键构造点：隔离范围绑定 `(已认证来源, 会话)`，且恒带 `remote--` 前缀。
   * 绝不直接采用对端传入的裸 `shellSession`，防止伪造 `default` / `node-*` /
   * `dispatcher-*` 或跨来源串目录。段间用 `--`（禁 `:`、`/` 等路径非法/分隔符，避免 Windows 落盘报错）。
   */
  def scopedSessionId(authSource: String, lane: Option[String]): String =
    val src = sanitizeSegment(authSource, "unknown")
    val rawLane = lane.map(_.trim).filter(_.nonEmpty).map(_.stripPrefix(KeyPrefix)).getOrElse("default")
    val laneSeg = sanitizeSegment(rawLane, "default")
    s"remote--$src--$laneSeg"

  /**
   * 接收面解析结果：座椅 / 车道 / **模型显式单次 cwd** / **剥离了本契约私有键的工具入参**
   * （工具面只应看到它自己的参数，私有键不外溢 ⇒ [[BashTool]] 的 `input("cwd")` 判据面
   * 零变化）。`oneShotCwd` 只作「未升级宿主的会话初 cwd」回落，判据仍是工具面自己的。
   */
  final case class Wire(
    seatCwd: Option[String],
    lane: Option[String],
    oneShotCwd: Option[String],
    detached: Boolean,
    toolParams: JsonObject
  )

  /** 接收端唯一解析点（relay 腿与 P2P 腿同源，禁第二份）。 */
  def ofParams(params: JsonObject): Wire =
    def str(key: String): Option[String] =
      params(key).flatMap(_.asString).map(_.trim).filter(_.nonEmpty)
    val seat = str(SeatCwdParam)
    val oneShot = str("cwd")
    // 仅当显式镜像标记为 true 且座椅存在时剥离兼容镜像 `cwd`；绝不以 `cwd == seatCwd`
    // 推断用户意图（模型显式传 `cwd = 项目根` 时无镜像标记，恒保留为一次性 `oneShotCwd`）。
    val mirrorFlag = params(SeatMirrorParam).flatMap(_.asBoolean).getOrElse(false)
    val mirrored = seat.isDefined && mirrorFlag
    Wire(
      seatCwd = seat,
      lane = str(SessionParam),
      oneShotCwd = if mirrored then None else oneShot,
      detached = params(DetachedParam).flatMap(_.asBoolean).getOrElse(false),
      toolParams = stripPrivateKeys(if mirrored then params.remove("cwd") else params)
    )

  /**
   * 接收端统一构造工具入参与 `ToolContext`（P2P 与 relay 两条接收面共用，零重复）。
   * 非 `Bash` 工具不注入 shell 车道上下文，但同样剥离私有键。
   */
  def receiverContext(
    params: JsonObject,
    action: String,
    projectRoot: String,
    authSource: String
  ): (JsonObject, ToolContext) =
    val wire = ofParams(params)
    if action == "Bash" then
      val ctx = ToolContext(
        projectRoot = projectRoot,
        isRemoteExec = true,
        sessionCwd = wire.seatCwd.orElse(wire.oneShotCwd),
        sessionId = Some(scopedSessionId(authSource, wire.lane)),
        detachedExec = wire.detached
      )
      (wire.toolParams, ctx)
    else (wire.toolParams, ToolContext(projectRoot = projectRoot, isRemoteExec = true))

end RemoteShellLane
