package nebflow.core.tools

import io.circe.syntax.*
import nebflow.core.device.{DeviceEntry, DeviceRegistry}
import nebflow.shared.PeerInfo

/**
 * Fleet roster —— `# Devices` 段的花名册渲染器（台账 #913 ①，2026-10-26）。
 *
 * 纯函数件：输入 = 本机身份（deviceId/名称/platform/能力面/version）+ 在线对端
 * （presence 名册，`PeerInfo`）+ 配对登记表（`DeviceRegistry`，neblink 注册表）
 * + 设备画像（`DeviceProfile` store），输出 = 逐台一行的紧凑名册文本。装配点 =
 * `AgentSessionExecution.deviceInfoSnapshot`（system prompt 的 `# Devices` 段，
 * order 600）——设备增删/上下线自动反映沿**既有机制**（30s memo + devicesDelta
 * 差量提醒），本件不新增任何失效/提醒通道。
 *
 * 行格式（一行一台，**无列表符号**——devicesDelta 差量解析按 `[;\n]` 切行，
 * 条目行保持 `+<entry>` / `-<entry>` 净形；紧凑，不撑上下文）：
 *   - `<win> (40742cd4) [online · v2026.10.26-beta.1 · windows] - 描述 · caps: node,git,java`
 *   - `Mac (dd8cfd22) [online · macos] - 描述 · caps: … [cwd=… | os=Darwin …]`
 *   - `OldBox (abcd1234) [offline · linux]`（登记表/画像在册但 presence 不在）
 *
 * 在线口径（rosterflag 批 2026-12-01 A1，改前 = 在册即 `[online]`）：对端行的状态段由
 * 注入的新鲜度谓词（单源 = `NeblinkService.isPeerOnline`，UI badge 同源；经装配方以
 * 函数值注入——core 面不引 neblink 类型，分层闸 scala-layers 判据）判定；新鲜度在线
 * 但直连 presence WS 不在 ⇒ `[online · relay · …]`（中继可达即在线，直连状态单独
 * 显示——设备事实与直连路径两态解耦，名册不再把「直连抖动」渲染成「设备离线」）。
 * 本机行恒 `[online]` 不变（本机引擎此刻正在跑）。
 *
 * 本机行与对端行**同形态**（同一 `[状态 · …平台]` 括号语法，无任何身份徽标）：2026-11-02
 * 批「local 展示面退场」（作者裁定「仅改 local 展示面」）把 `[local …]` 徽标与
 * `FleetConfig.explicitDeviceRefusal` 的 `(= local)` 括注整对退役 —— 「这台就是当前
 * 机器」这一事实**改由行序承载**（[[render]] 恒把本机行放首行），不再靠文字标注。
 * 「本机」这个参数的**写法**仍只在两处操作说明里出现（[[hintLine]] 与
 * refusal 尾句的 `device="local"`），那是「该写什么值」不是身份标注。
 *
 * 预算纪律（任务口径「表行数多时截断+指针」）：设备行数超过 [[MaxRows]] 时截断，
 * 尾行 `(+N more not shown — full roster: GET /api/neblink/status)` 指权威全量面。
 * capabilities 只列**键名**（值是绝对路径，逐字列出会撑爆上下文）。
 *
 * 版本诚实性：本机行带引擎 VERSION；对端 presence wire 不携带引擎版本 ⇒ 对端行
 * 不显示 version（不装已知）。
 */
object FleetRoster:

  /** 设备行上限（含本机行；超出截断 + 指针行）。 */
  val MaxRows: Int = 24

  /** 本机行的输入面（neblink.DeviceIdentity 经 core 窄视图 + 版本串）。 */
  final case class LocalDevice(
    deviceId: String,
    deviceName: String,
    userDescription: String,
    platform: String,
    capabilities: Map[String, String],
    version: String
  )

  /** Match only the roster's own identity, including its displayed eight-character ID. */
  def isSelf(target: String, deviceId: String, deviceName: String): Boolean =
    val value = target.trim
    def same(s: String): Boolean = s.trim.nonEmpty && value.equalsIgnoreCase(s.trim)
    value.nonEmpty && (same(deviceName) || same(deviceId) || (deviceId.trim.length >= 8 && same(deviceId.trim.take(8))))

  /** 一台「已知但当前不在 presence 名册」的设备（离线行的数据源）。 */
  final case class KnownOffline(
    deviceId: String,
    deviceName: String,
    platform: String,
    capabilities: Map[String, String] = Map.empty
  )

  /** 登记表条目 → 离线行输入（core.device 注册表面；名称缺省 = id 原样）。 */
  def knownOfflineFromRegistry(entries: List[DeviceEntry]): List[KnownOffline] =
    entries.map(e => KnownOffline(e.deviceId, if e.deviceName.nonEmpty then e.deviceName else e.deviceId, ""))

  /** 画像条目 → 离线行输入（probeVersion 落后/负条目也照列——「已知」诚实优先）。 */
  def knownOfflineFromProfiles(profiles: Map[String, DeviceProfileEntry]): List[KnownOffline] =
    profiles.values.toList.map(e =>
      KnownOffline(e.deviceId, if e.deviceName.nonEmpty then e.deviceName else e.deviceId, e.platform)
    )

  /**
   * 渲染整个 `# Devices` 段体（不含 `# Devices` 标题本身——由 PromptSections
   * 段模板承担，与改前装配形状一致）。返回空串 = 名册全空（调用方据此不注入段）。
   *
   * @param enforce   fleet.enforceExplicitDevice 现值（提示行二态：缺省措辞 /
   *                  强制措辞——与引擎实际报错行为同源，禁两处漂移）
   */
  def render(
    local: Option[LocalDevice],
    peers: List[PeerInfo],
    offlineKnown: List[KnownOffline],
    profiles: Map[String, DeviceProfileEntry],
    now: Long,
    enforce: Boolean,
    /**
     * rosterflag 批（2026-12-01 A1）：在线新鲜度谓词（UI badge 同源，窗口参数在装配点
     * 经窄口 `NeblinkServicePort.syncIntervalSec` 现读后烤进谓词；core 面只收函数值，
     * 不引 neblink 类型——单源仍 = `NeblinkService.isPeerOnline`，禁两套「在线」定义）。
     */
    peerFresh: (PeerInfo, Long) => Boolean,
    /**
     * 直连 presence WS 在册读数（`presenceServiceOpt.isConnected`）；新鲜度在线但直连
     * 不在 ⇒ 行内 `relay` 标记——中继可达即在线，直连状态单独显示，不冒充直连。
     */
    directConnected: String => Boolean,
    maxRows: Int = MaxRows
  ): String =
    val rows = scala.collection.mutable.ListBuffer.empty[String]
    local.foreach(l => rows += localRow(l))
    peers.foreach(p => rows += peerRow(p, profiles, now, peerFresh, directConnected))
    // 离线已知行：presence 在场的（对端表）与配对/画像去重后剩余的，按名排序。
    val onlineIds = peers.map(_.deviceId).toSet ++ local.map(_.deviceId).toSet
    offlineKnown
      .filterNot(k => onlineIds.contains(k.deviceId))
      .sortBy(_.deviceName)
      .foreach(k => rows += offlineRow(k))
    if rows.isEmpty then ""
    else
      val shown = rows.take(maxRows)
      val hidden = rows.length - shown.length
      val truncation =
        if hidden > 0 then s"\n(+${hidden} more device(s) not shown — full roster: GET /api/neblink/status)"
        else ""
      shown.mkString("\n") + truncation + hintLine(peers, enforce)

  end render

  // ── 行渲染 ─────────────────────────────────────────────────────────

  private def capsSegment(caps: Map[String, String]): String =
    val keys = caps.keys.toList.sorted
    if keys.isEmpty then "" else s" · caps: ${keys.mkString(",")}"

  private def descSegment(desc: String): String =
    if desc.trim.isEmpty then "" else s" - ${desc.trim}"

  /**
   * 本机行 —— 与 [[peerRow]] **同形态**（同一 `[状态 · …平台]` 语法）：本机引擎此刻
   * 正在跑，`online` 是诚实取值，不是占位。与对端行的唯一内容差 = 多一段引擎版本
   * （对端 presence wire 不带版本，见文件头注「版本诚实性」——这是**数据可得性**差，
   * 不是身份徽标）。「这台是本机」由行序承载（[[render]] 恒首行），本行不再带任何
   * `local` 字样（2026-11-02 批）。
   */
  private def localRow(l: LocalDevice): String =
    val version = if l.version.trim.isEmpty then "" else s" · v${l.version.trim}"
    s"${l.deviceName} (${shortId(l.deviceId)}) [online$version · ${l.platform}]${descSegment(l.userDescription)}${capsSegment(l.capabilities)}"

  /**
   * 对端行 —— rosterflag 批（2026-12-01 A1）改口径：在册**不再**无条件 `[online]`，改用
   * 与 UI badge / `/neblink/status` 同一新鲜度谓词（注入的 [[peerFresh]]，单源 =
   * `NeblinkService.isPeerOnline`，`NeblinkRoutes.scala` 同源，禁两套「在线」定义）：
   *   - 新鲜度窗外（server 报 offline / 心跳链路断超窗）⇒ `[offline …]`（诚实降级）；
   *   - 新鲜度在线 + 直连 WS 在 ⇒ `[online · platform]`（直连面健康，形状与改前逐字一致）；
   *   - 新鲜度在线 + 直连 WS 不在 ⇒ `[online · relay · platform]`——**中继可达即在线**
   *     （link-server 心跳活 = 对端可服务的真源），直连抖动不再谎报离线，也不冒充直连。
   */
  private def peerRow(
    p: PeerInfo,
    profiles: Map[String, DeviceProfileEntry],
    now: Long,
    peerFresh: (PeerInfo, Long) => Boolean,
    directConnected: String => Boolean
  ): String =
    val fresh = peerFresh(p, now)
    val state =
      if !fresh then "offline"
      else if directConnected(p.deviceId) then "online"
      else "online · relay"
    val base =
      s"${p.deviceName} (${shortId(p.deviceId)}) [$state · ${p.platform}]${descSegment(p.userDescription)}${capsSegment(p.capabilities)}"
    // 画像摘要 + 回拉约定提示沿既有渲染面（DeviceProfileSpec 钉住的两函数，禁改）。
    // #4017 Slice 2 (4c)：在线且尚未探测的 peer 显式标 `unprobed`，避免误以为与本机同构。
    val summary =
      if fresh && !profiles.contains(p.deviceId) then " [profile: unprobed]"
      else DeviceProfile.renderSummary(p, profiles, now)
    base + summary + DeviceProfile.renderCaptureHint(p, profiles)

  private def offlineRow(k: KnownOffline): String =
    val platform = if k.platform.trim.isEmpty then "" else s" · ${k.platform.trim}"
    s"${k.deviceName} (${shortId(k.deviceId)}) [offline$platform]${capsSegment(k.capabilities)}"

  private def shortId(id: String): String = if id.length > 8 then id.take(8) else id

  /**
   * 尾部 `device` 参数提示行（改前逐字 = 开关关；开关开 = 强制措辞——与
   * [[nebflow.core.device.FleetConfig.explicitDeviceRefusal]] 的引擎行为同源）。
   * 前导 `\n` 与改前一致（贴在名册行尾）。
   */
  private def hintLine(peers: List[PeerInfo], enforce: Boolean): String =
    if peers.isEmpty then ""
    else if enforce then
      "\nfleet.enforceExplicitDevice is ON: Bash/Read/Write/Edit/Glob/Grep REQUIRE an explicit `device` parameter on EVERY call — pass the target device's name from this roster (\"local\" for this machine); every other tool always runs locally."
    else
      "\nRead/Write/Edit/Glob/Grep/Bash accept a `device` parameter to run on another machine; every other tool always runs locally."

  // ── 装配点便捷读（同步核；失败按空值继续——提示词装配路径绝不抛）────

  /** 配对登记表现读（DeviceRegistry.loadSync 的吞错包装；读不到 = 空表）。 */
  def registrySyncSafe(): List[DeviceEntry] =
    try DeviceRegistry.loadSync
    catch case _: Exception => Nil

end FleetRoster
