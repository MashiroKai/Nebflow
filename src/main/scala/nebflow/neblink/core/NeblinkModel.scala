package nebflow.neblink.core

import cats.effect.IO
import io.circe.*
import io.circe.generic.semiauto.*
import io.circe.parser.decode
import io.circe.syntax.*
import nebflow.core.*
import nebflow.core.root.{RootLadder, RootLayer}
import nebflow.neblink.attachment.*
import nebflow.neblink.logto.*
import nebflow.neblink.social.*
import nebflow.shared.*

import java.util.UUID

import scala.util.matching.Regex

/**
 * Owner-only ACL bound to a credential WRITE PATH (A6, 2026-09-20 device-face
 * hardening batch).
 *
 * WHY it hangs off the write instead of a one-off `chmod`: [[AtomicJson]] writes
 * a temp file and `ATOMIC_MOVE`s it over the target, so every
 * `DeviceIdentity.save` yields a NEW inode — a permission applied anywhere else
 * (at boot, by an operator, by a migration script) is silently discarded by the
 * next write. Measured on the live root: `~/.nebflow/device.json` sat at `0644`
 * while the sibling credential written through the same AtomicJson shape PLUS
 * `restrict` (`neblink/device.json`, `DeviceCredentialStore.scala:379`) stayed
 * `0600`. `NeblinkConfig.save` truncates in place instead, and a FIRST write
 * there inherits the process umask — so both write shapes get the same
 * post-write step.
 *
 * Reuse, not a second mechanism: the file step is [[CredentialFileAcl.restrict]]
 * (the same call the other credential writer uses), the directory step is
 * [[CredentialFileAcl.restrictDirectory]] (POSIX `rwx------`; Windows directory
 * DACLs are outside this batch's face and stay a no-op).
 *
 * Failure is NOT fatal — the credential is on disk either way — but it is never
 * silent: a guarantee that failed has to say so.
 */
private[neblink] object CredentialWriteAcl:

  private val logger = NebflowLogger.forName("nebflow.neblink.credential")

  /**
   * Narrow `path` and the directory holding it to owner-only, after the write.
   * `osName`/`port`/`ladder` are parameters only so the call-face spec can drive
   * the failure branch on a host without ACLs (same seam shape as
   * `DeviceCredentialStore.save`). In production all three are the defaults.
   */
  def bind(
    path: os.Path,
    osName: String = CredentialFileAcl.currentOsName,
    port: CredentialFileAcl.Port = CredentialFileAcl.systemPort,
    ladder: CredentialFileAcl.WindowsLadder = CredentialFileAcl.systemLadder
  ): IO[Unit] =
    IO.blocking {
      val nio = path.toNIO
      CredentialFileAcl.restrict(nio, osName, port, ladder)
      val parent = nio.getParent
      if parent != null then CredentialFileAcl.restrictDirectory(parent, osName, port)
    }.handleErrorWith { e =>
      logger.warn(
        s"owner-only ACL not applied to '${path.last}' (${e.getClass.getSimpleName}: " +
          s"${Option(e.getMessage).getOrElse("")}) — that credential may be readable by principals " +
          "other than the current user"
      )
    }
end CredentialWriteAcl

// ===== Device Identity =====

/** Local device identity — generated once, stored in ~/.nebflow/device.json. */
case class DeviceIdentity(
  deviceId: String,
  deviceName: String,
  platform: String,
  deviceSecret: String = "",
  capabilities: Map[String, String] = Map.empty,
  userDescription: String = "",
  avatarUrl: Option[String] = None,
  githubLogin: Option[String] = None
) extends DeviceIdentityView // 严格DAG第⑥步第二批裁定(2026-09-27,R2):原地混入 core 窄视图(字段即成员,签名零变更)

object DeviceIdentity:
  private val logger = NebflowLogger.forName("nebflow.neblink.device")

  given Encoder[DeviceIdentity] = deriveEncoder

  /**
   * Manual decoder: deriveDecoder does NOT honor Scala parameter defaults
   * (circe semiauto limitation — a defaulted field is still REQUIRED on the
   * wire). The gateway's own encoder writes every field, so gateway-written
   * files round-trip; but any hand-written or backup-restored device.json
   * that omits `capabilities`/`userDescription`/... silently failed the
   * WHOLE decode -> loadOrCreate fell back to createNew() -> a fresh random
   * identity every boot -> "403 Invalid device credential" against the
   * server (2026-08-30 E2E finding; identity is never persisted on the
   * decode-failure path, which kept the file looking pristine).
   */
  given Decoder[DeviceIdentity] = Decoder.instance { c =>
    for
      deviceId <- c.downField("deviceId").as[String]
      deviceName <- c.downField("deviceName").as[String]
      platform <- c.downField("platform").as[String]
      deviceSecret <- c.downField("deviceSecret").as[Option[String]].map(_.getOrElse(""))
      capabilities <- c.downField("capabilities").as[Option[Map[String, String]]].map(_.getOrElse(Map.empty))
      userDescription <- c.downField("userDescription").as[Option[String]].map(_.getOrElse(""))
      avatarUrl <- c.downField("avatarUrl").as[Option[Option[String]]].map(_.flatten)
      githubLogin <- c.downField("githubLogin").as[Option[Option[String]]].map(_.flatten)
    yield DeviceIdentity(
      deviceId,
      deviceName,
      platform,
      deviceSecret,
      capabilities,
      userDescription,
      avatarUrl,
      githubLogin
    )
  }

  // def, not val: PathUtil.dataRoot is redirectable (setDataRoot); a val would
  // freeze the path at object-init and break per-test data roots (f1cd3709 rule).
  //
  // 🔴 账号数据隔离批（P2，2026-12-06 作者裁定）：**设备注册件钉设备层** —— 这个文件
  // 是「本机是哪台设备」的注册凭据（deviceId/deviceName/platform/deviceSecret + 绑定的
  // accountSub），与登录哪个账号无关的机器事实 ⇒ `PathUtil.machineRoot`。落在有效根时，
  // 换账号等于换一份注册件（两个账号两台「设备」），中继的「一机一活登录」会把后登录的
  // 当成抢占；钉设备层后注册件只有一份、切换时按新账号重铸 id（见 [[rebindToCurrentAccount]]），
  // 前后两条注册永不同时在线。
  //
  // 平铺档（今日生产）machineRoot == dataRoot ⇒ 磁盘路径逐字节不变（零漂移红线）。
  private def devicePath = PathUtil.machineRoot / "device.json"

  /**
   * 账号资料件（P2）：`githubLogin` / `avatarUrl` / `userDescription` —— **随账号**。
   * 这三项名字挂在设备身份结构上，语义却是「这个账号的人是谁」；共享即 B 的控制台顶着 A
   * 的头像和 GitHub 名。落有效根（= 账号根）⇒ 与账号生命周期同进退。
   */
  val AccountProfileFileName: String = "account-profile.json"

  private def accountProfilePath = PathUtil.dataRoot / AccountProfileFileName

  /**
   * 只读身份探测（v2.1 阶段 1 出口白名单用）：读现有 device.json 的 deviceId，
   * **零写盘、零铸造**（与 [[loadOrCreate]] 的差异 = 缺文件/坏文件 ⇒ None 而非
   * mint+persist）。读不到 = 本机尚无身份 ⇒ 消费方按「无本机 id」口径降级。
   *
   * 未登录层（契约 §6.2）恒 `None`：不铸造、也不读别的层的 id（有效根本就没有
   * device.json，机器层/账号层里的任何历史遗留身份都不是「本层身份」）。
   */
  def readDeviceIdOnly: Option[String] =
    if isUnauthenticatedLayer then None
    else
      try readRegistrations().get(registrationSlot).map(_.deviceId)
      catch case _: Exception => None

  /**
   * 只读本机显示名探测（readDeviceIdOnly 同族，设备角标本名批 2026-10-27）：读
   * 现有 device.json 的 deviceName，**零写盘、零铸造**（缺文件/坏文件/空白 ⇒
   * None）。⚠️ 返回**原值**（含隔离实例 `-iso-<hex8>` 后缀）——剥后缀是**显示面**
   * 职责（前端 stripIsoNameSuffix），身份/配对/日志面保真不动。
   */
  def readDeviceNameOnly: Option[String] =
    try
      readRegistrations()
        .get(registrationSlot)
        .map(_.deviceName.trim)
        .filter(_.nonEmpty)
    catch case _: Exception => None

  /**
   * 本机设备显示名供给读数（configData.selfDevice 加法字段的值面）：device.json
   * 的 deviceName；无身份文件/读不开 ⇒ 主机名兜底（[[detectDeviceName]] 同族
   * 读法，零铸造零写盘）——兜底**永不**是「local」字样（作者令 2026-10-27
   * 「不要用local，本地的也显示本地的设备名」）。
   */
  def selfDeviceNameOrHost: String =
    readDeviceNameOnly.getOrElse(detectDeviceName)

  private def detectPlatform: String =
    val osName = System.getProperty("os.name", "unknown").toLowerCase
    if osName.contains("mac") then "macos"
    else if osName.contains("win") then "windows"
    else if osName.contains("linux") then "linux"
    else "unknown"

  private def detectDeviceName: String =
    Option(System.getenv("HOSTNAME"))
      .orElse(Option(System.getenv("COMPUTERNAME")))
      .orElse(
        try Some(java.net.InetAddress.getLocalHost.getHostName)
        catch case _: Exception => None
      )
      .map(_.stripSuffix(".local")) // macOS mDNS returns "hostname.local"
      .getOrElse("Unknown")

  // ── Machine-code derived device id (2026-09-11 作者裁定) ────────────────────
  //
  // 过去 deviceId = UUID.randomUUID()，每次重铸都在服务端留下一条新的 devices
  // 行（服务端对同一 id 幂等 —— store.rs 四条 ON CONFLICT(id, network_id)
  // upsert，但它从不铸造 id），这是「同机 5 条设备行」的近因
  // （dup-device-verdict §1.2 类 2）。现在改为「机器码 + scope」的确定性派生：
  //
  //   deviceId = UUIDv5(namespace = DeviceIdNamespace, name = machineCode|scope)
  //
  // 语义（一次钉死，勿混）：
  //   - 同一 (机器码, scope) ⇒ 同 id。默认 home 下任意重装 / 删 device.json /
  //     换安装目录都得到同一个 id（服务端因此不再堆幽灵行）。
  //   - 非默认 home（CLI --home 或 <PREFIX>_HOME，见 PathUtil.dataRoot）的 scope
  //     = 隔离 home 摘要（见 [[isolatedHomeScope]]）⇒ **有意**派生不同 id：隔离/
  //     测试实例与作者主客户端不撞身份（同 id 会因服务端
  //     one-live-session-per-(device, network) 把主客户端踢下线，见
  //     NeblinkClient.scala:448 一带注释）。
  //   - 🔴 熵修复（coldstart DX 批④，2026-10-14 作者令）：隔离 scope 曾是 dataRoot
  //     **裸路径字符串**——同一台机器上「该路径的确定性再铸」恒等于历史铸造值。事故
  //     实录：/tmp/nebflow-coldstart 曾铸出 6a64d249-…，该隔离身份后来（种子/搬运链）
  //     落进了默认 home 的 device.json ⇒ 之后再跑冷启动（同路径）= 再铸同一 id ⇒
  //     与主客户端在服务端同 (device_id) 维度相撞。修复 = 隔离 scope 改为
  //     `home|<路径稳定摘要>` 形态：与「default」和一切裸路径**形态级不相交**，
  //     历史铸造值不再可被任何新铸复现；同机不同 home ⇒ 不同 id 的原语义不变。
  //     兼容面硬约束：默认 home 的 scope 语义保持原值 `default`（派生算法逐字不动，
  //     DeviceIdentitySpec 钉死），既有 device.json（可解码即沿用）也一律不受影响；
  //     只有「非默认 home 上的新铸」换用新 scope（一次性换牌，非漂移）。
  //   - 一台机器上开两个不同账号的实例（各自 home）互不影响：身份按 home 隔离，
  //     服务端踢线只发生在同一 (device_id, network_id) 维度（store.rs:1039 /
  //     :1801）——「同机同账号被踢」允许发生，但**不是**必须发生。
  //   - 机器码读不到（权限 / 平台不支持 / 沙箱受限）⇒ 回退随机 UUID，但**照样
  //     落盘**（见 loadOrCreate），不再有「新铸不落盘 ⇒ 每次启动都新铸」的粘性循环。
  //
  // 结果保持 UUID 形态（36 字符）：wire 契约不变。服务端 devices.id 是 TEXT、
  // 无长度/字符集约束（store.rs:145-153），故 36 字符 UUID 恒在可容纳范围内。

  /**
   * Fixed UUIDv5 namespace for the device-id derivation. Wire-visible constant:
   * changing it re-mints every client's id — do not touch without a migration.
   */
  private[neblink] val DeviceIdNamespace: UUID =
    UUID.fromString("6f1a2c3d-4e5b-4a7c-8d9e-0f1a2b3c4d5e")

  /** Scope value for the standard (production) data root. */
  private[neblink] val DefaultScope: String = "default"

  /**
   * Env override for the machine code — test/debug ONLY (see the value table in
   * the batch report). It replaces the machine-code *source*, not the semantics:
   * the id stays a pure function of (value, scope), so reproducibility is
   * unaffected — same override value always yields the same id.
   */
  private[neblink] val MachineIdEnv: String = "NEBLINK_MACHINE_ID"

  /**
   * True when the MACHINE root was redirected away from `<user.home>/<brand dir>`
   * (CLI `--home`, see Main.scala; or the `<PREFIX>_HOME` env, both funnel
   * through PathUtil.machineRoot).
   *
   * 🔴 三层数据根批（B1）判据校正：**机器层根**而不是有效根。账号档下有效根恒为
   * `~/.stand/accounts/<sub>`（≠ 默认根），若沿用有效根，每个**真实账号**都会被判成
   * 「隔离 home」—— EnrollGuard 会拒绝生产注册、设备名被扣 `-iso-` 后缀、scope 落到
   * 路径摘要档。`--home` / `<PREFIX>_HOME` 重定向的既有全部测试引用（`setDataRoot`，
   * 机器层与有效根同值）逐字零变化。
   */
  private[neblink] def isNonDefaultHome: Boolean =
    PathUtil.machineRoot.toNIO.toAbsolutePath.normalize !=
      (os.home / Branding.homeDirName).toNIO.toAbsolutePath.normalize

  /**
   * Scope component of the derivation (see the block comment above).
   *
   * 判定顺序（契约 `design-api.md` §7，**顺序即契约**）：
   *   1. 账号档 + 默认机器根 ⇒ `acct|<accountSub>`（作者裁定：deviceId 主键改账号，不用路径哈希）；
   *   2. 账号档 + 非默认机器根（canary / `--home` / `STAND_HOME`）⇒ `acct|<sub>|iso|<hash>` —— 后缀是
   *      **隔离保持**，不参与账号识别：若无它，每个账号第一次跑 canary 就会在服务端
   *      「one-live-session-per-(device, network)」维度撞 id，把作者主客户端踢下线；
   *   3. 其余（平铺档 / 未登录档）+ 非默认机器根 ⇒ [[isolatedHomeScope]]（**逐字不动**）；
   *   4. 其余 + 默认机器根 ⇒ [[DefaultScope]]（**逐字不动**，`DeviceIdentitySpec` 钉死）。
   *
   * 既有 `device.json` 可解码即沿用（`loadOrCreate` 既有分支不动）⇒ 老用户 id 零漂移。
   */
  private[neblink] def deviceIdScope: String =
    RootLadder.current match
      case RootLayer.Account(machine, sub, _) =>
        if isNonDefaultMachineRoot then s"acct|$sub|iso|${machineScopeFingerprint(machine)}"
        else s"acct|$sub"
      case _ =>
        if isNonDefaultHome then isolatedHomeScope(PathUtil.dataRoot) else DefaultScope

  /** 机器层根是否非默认（账号档第 1/2 档的判据；与 [[isNonDefaultHome]] 同一套归一化）。 */
  private[neblink] def isNonDefaultMachineRoot: Boolean =
    PathUtil.machineRoot.toNIO.toAbsolutePath.normalize !=
      (os.home / Branding.homeDirName).toNIO.toAbsolutePath.normalize

  /** 机器根的稳定摘要（**隔离保持后缀**：`uuidV5(DeviceIdNamespace, "iso-scope|<归一化机器根>")`）。 */
  private[neblink] def machineScopeFingerprint(machineRoot: os.Path): String =
    val normalized = machineRoot.toNIO.toAbsolutePath.normalize.toString
    uuidV5(DeviceIdNamespace, s"iso-scope|$normalized").toString

  /**
   * 未登录层守卫（契约 §6.2）：无账号根时可以起引擎、可以开登录页，但**绝不铸设备身份**。
   * fail-closed 抛出（不静默返回临时 id —— 静默一次就在服务端留一条幽灵设备行，
   * 正是 `NeblinkModel.scala:178-212` 记录的历史病根）。
   */
  private[neblink] def isUnauthenticatedLayer: Boolean =
    RootLadder.current.name == RootLayer.UnauthenticatedName

  private[neblink] def unauthenticatedLayerRefusal: IllegalStateException =
    new IllegalStateException(
      s"${RootLayer.UnauthenticatedMarker}: refusing to mint device identity " +
        "(no account root); sign in first"
    )

  /** 未登录层内存只读占位（绝不写盘）：允许网关仅以登录面启动，不铸造幽灵设备身份。 */
  private[neblink] def unauthenticatedPlaceholder: DeviceIdentity =
    DeviceIdentity("", detectDeviceName, detectPlatform, "")

  private def requireIdentifiableLayer(): Unit =
    if isUnauthenticatedLayer then throw unauthenticatedLayerRefusal

  /**
   * Entropy fix (coldstart DX 批④, 2026-10-14 作者令): the stable scope for a
   * redirected data root — `home|<uuidV5-of-the-normalized-path>`.
   *
   * Why NOT the raw path string (the pre-fix shape): a raw path is a perfectly
   * deterministic scope, but determinism cuts both ways — the id minted at a
   * given path is reproducible forever, INCLUDING after that identity has been
   * carried somewhere else (the 2026-09-11 → 2026-10-14 incident chain: the
   * /tmp/nebflow-coldstart identity 6a64d249-… ended up in the default home's
   * device.json, so every fresh coldstart at that path re-minted the host's
   * own id and the two homes collided on the server). The `home|<uuid>` shape
   * is disjoint from BOTH the default scope (`default`) and every raw path
   * (a POSIX path never starts with `home|`), so no historical derivation can
   * be reproduced by a fresh mint — while staying a pure, deterministic
   * function of the normalized absolute path (same home ⇒ same id across
   * restarts; different homes ⇒ different ids).
   *
   * The path itself is normalized (`toAbsolutePath.normalize`) so aliasing
   * spellings of the same directory (trailing slashes, `..` segments, symlinks
   * resolved by the OS mount) derive one id, not several.
   */
  private[neblink] def isolatedHomeScope(root: os.Path): String =
    val normalized = root.toNIO.toAbsolutePath.normalize.toString
    s"home|${uuidV5(DeviceIdNamespace, s"iso-scope|$normalized")}"

  /**
   * Pure: the device id for a (machineCode, scope) pair — same input, same
   * output, always UUID-shaped.
   */
  def deriveDeviceId(machineCode: String, scope: String): String =
    uuidV5(DeviceIdNamespace, s"$machineCode|$scope").toString

  /**
   * RFC 4122 §4.3 UUIDv5 (SHA-1, name-based). The JDK ships no v5 generator
   * (`UUID.nameUUIDFromBytes` is v3/MD5). Namespace and name bytes are hashed
   * in network (big-endian) byte order, then the version/variant bits are
   * overwritten per the RFC.
   */
  private[neblink] def uuidV5(namespace: UUID, name: String): UUID =
    val md = java.security.MessageDigest.getInstance("SHA-1")
    md.update(bytesOf(namespace))
    md.update(name.getBytes(java.nio.charset.StandardCharsets.UTF_8))
    val h = md.digest()
    h(6) = ((h(6) & 0x0f) | 0x50).toByte // version 5
    h(8) = ((h(8) & 0x3f) | 0x80).toByte // RFC 4122 variant
    val bb = java.nio.ByteBuffer.wrap(h)
    new UUID(bb.getLong, bb.getLong)

  private def bytesOf(u: UUID): Array[Byte] =
    val bb = java.nio.ByteBuffer.allocate(16)
    bb.putLong(u.getMostSignificantBits)
    bb.putLong(u.getLeastSignificantBits)
    bb.array()

  // ── Machine code (platform probes) ────────────────────────────────────────
  //
  // macOS: IOPlatformUUID (ioreg) · Windows: MachineGuid (registry) ·
  // Linux: /etc/machine-id, falling back to the DMI product UUID.

  private val PlatformUuidRe: Regex = """"IOPlatformUUID"\s*=\s*"([^"]+)"""".r
  private val MachineGuidRe: Regex = """(?im)^\s*MachineGuid\s+REG_SZ\s+(\S+)\s*$""".r

  /**
   * Known non-identifying placeholder values (systemd leaves "uninitialized"
   * when it never generated an id) — treated as "unreadable" so that every such
   * machine does NOT collapse onto one shared derived id.
   */
  private val MachineCodePlaceholders: Set[String] = Set("uninitialized", "none", "unknown")

  /**
   * Machine code, or None when unreadable (permission / unsupported platform /
   * restricted sandbox / placeholder value). `NEBLINK_MACHINE_ID` (test/debug)
   * REPLACES the probe verbatim — it is a source override, not a semantic one:
   * the id stays a pure function of (value, scope), so the same override always
   * yields the same id.
   */
  private[neblink] def readMachineCode(): Option[String] =
    envValue(MachineIdEnv)
      .orElse(envValue("NEBFLOW_MACHINE_ID")) match
      case Some(overridden) => sanitizeMachineCode(Some(overridden))
      case None => sanitizeMachineCode(readMachineCodeFromOs())

  /**
   * Machine fingerprint for the register payload (单设备单账号批, wire field
   * `machineFingerprint` — literal pinned across repos: engine
   * `LogtoTransport.registerRequest` ↔ server `DeviceRegisterRequest`).
   *
   * Same source and same moment as the deviceId derivation (`readMachineCode`,
   * the exact probe `mint()` ran): a fresh read at register-request build
   * time, so the reported fingerprint always describes the machine this
   * deviceId was derived from. `None` (unreadable — permission / unsupported
   * platform / placeholder) ⇒ the payload carries NO field and the server
   * fail-opens with a WARN (design §A.3, Q3 ruling): the honest boundary is
   * "constraint lost", never "login bricked".
   *
   * Public on purpose: the register call sites live in `nebflow.gateway`
   * (AuthRoutes PKCE callback) and in this package (silent re-login) — both
   * must report the same dimension.
   */
  def machineFingerprint(): Option[String] = readMachineCode()

  private[neblink] def sanitizeMachineCode(raw: Option[String]): Option[String] =
    raw
      .map(_.trim)
      .filter(_.nonEmpty)
      .filterNot(v => MachineCodePlaceholders.contains(v.toLowerCase))

  private[neblink] def readMachineCodeFromOs(): Option[String] =
    val osName = System.getProperty("os.name", "").toLowerCase
    if osName.contains("mac") then
      firstMatch(
        runCapture(Seq("ioreg", "-rd1", "-c", "IOPlatformExpertDevice")),
        PlatformUuidRe
      )
    else if osName.contains("win") then
      firstMatch(
        runCapture(
          Seq("reg", "query", """HKLM\SOFTWARE\Microsoft\Cryptography""", "/v", "MachineGuid")
        ),
        MachineGuidRe
      )
    else if osName.contains("linux") then
      readTrimmed(os.Path("/etc/machine-id"))
        .orElse(readTrimmed(os.Path("/sys/class/dmi/id/product_uuid")))
    else None

    end if

  end readMachineCodeFromOs

  private def envValue(name: String): Option[String] =
    sys.env.get(name).map(_.trim).filter(_.nonEmpty)

  private def firstMatch(out: Option[String], re: Regex): Option[String] =
    out.flatMap(s => re.findFirstMatchIn(s).map(_.group(1).trim)).filter(_.nonEmpty)

  private def runCapture(cmd: Seq[String]): Option[String] =
    try
      val r = os.proc(cmd).call(check = false, stdout = os.Pipe, stderr = os.Pipe, timeout = 5000)
      if r.exitCode == 0 then Some(r.out.text()) else None
    catch case _: Exception => None

  private def readTrimmed(p: os.Path): Option[String] =
    try if os.exists(p) then Some(os.read(p).trim).filter(_.nonEmpty) else None
    catch case _: Exception => None

  // ── Load / persist (self-healing) ─────────────────────────────────────────

  /**
   * One load attempt: the identity to use, whether it must be written back,
   * and a log line to emit (`IO.unit` on the silent happy path).
   */
  private case class Loaded(identity: DeviceIdentity, needsSave: Boolean, log: IO[Unit])

  /**
   * Load the persisted identity, minting one when there is none usable.
   *
   * Exactly one decode per call (the old shape decoded twice — once to load,
   * once to decide `needsSave`). Three branches:
   *  1. file present + decodes  -> reuse verbatim; write back ONLY if a legacy
   *     migration changed something (empty deviceSecret / ".local" deviceName).
   *  2. file present + decode fails -> back the corrupt file up, mint, and
   *     persist immediately (the old code minted WITHOUT saving, so every boot
   *     minted again — the sticky re-mint loop of dup-device-verdict §1.2).
   *  3. file absent -> mint (machine-code-derived, see above) and persist.
   *
   * A redirected data root keeps an existing decodable identity (conservative
   * reading: identity reuse only when the CURRENT dataRoot holds a decodable
   * file); otherwise the deterministic derivation supplies the id.
   */
  def loadOrCreate: IO[DeviceIdentity] =
    // 未登录层守卫（契约 §6.2）：唯一入口，fail-closed —— 抛在 IO 里，调用方拿到的是异常
    // 而不是一个「临时 id」（静默一次就在服务端留一条幽灵设备行）。
    IO.blocking(requireIdentifiableLayer()) *>
      (for
        loaded <- IO.blocking(loadOnce())
        _ <- loaded.log
        id <-
          if loaded.needsSave then save(loaded.identity).as(loaded.identity)
          else IO.pure(loaded.identity)
      yield id)

  private def loadOnce(): Loaded =
    val path = devicePath
    val slot = registrationSlot
    // 坏件留证：文件在、但两种形态都读不出任何注册 ⇒ 先挪开再重铸（否则 save 会覆盖掉事故现场）。
    val table =
      try readRegistrations()
      catch
        case e: Exception =>
          logger.warnSync(s"${e.getMessage} — moved aside to ${backupCorruptFile()}")
          Map.empty[String, DeviceIdentity]
    table.get(slot) match
      case Some(saved) =>
        // P2：先叠加账号资料件（随账号）。分槽表里该账号的 id/secret 成对稳定 ⇒ 不重铸。
        val withProfile = applyAccountProfile(saved)
        val migrated = ensureSecret(ensureCleanDeviceName(withProfile))
        Loaded(migrated, needsSave = migrated != saved, log = IO.unit)
      case None if table.nonEmpty || os.exists(path) =>
        // 设备层有注册表但没有本账号的槽位（首次在本账号下起引擎）⇒ 按本账号派生铸一条新注册，
        // **不动别的账号的槽位**（A 的 id/secret 原样留着，切回去还在）。
        val m = mint()
        Loaded(
          m.identity,
          needsSave = true,
          log = logger.info(
            s"no registration for slot '$slot' in $path — minted deviceId=${m.identity.deviceId} " +
              s"(scope=${deviceIdScope}, ${m.source}); other accounts' slots untouched"
          )
        )
      case None =>
        // 迁移臂（P2）：设备层没有注册件、但有效根里有老式 device.json（平铺档老机器）⇒ 认它、
        // 不重铸（老用户 deviceId 零漂移）。
        val legacy = PathUtil.dataRoot / "device.json"
        val adopted =
          if legacy != path && os.exists(legacy) then decode[DeviceIdentity](os.read(legacy)).toOption else None
        adopted match
          case Some(id) =>
            Loaded(
              ensureSecret(ensureCleanDeviceName(id)),
              needsSave = true,
              log = logger.info(
                s"adopted the per-account device.json at $legacy into slot '$slot' of the device layer ($path) — " +
                  "deviceId unchanged, account profile split out"
              )
            )
          case None =>
            val m = mint()
            Loaded(
              m.identity,
              needsSave = true,
              log = logger.info(
                s"no device.json at $path — minted deviceId=${m.identity.deviceId} " +
                  s"(scope=${deviceIdScope}, ${m.source}) and persisted"
              )
            )
    end match

  end loadOnce

  /** 账号资料件叠加（P2）：读有效根里的 account-profile.json，缺件/坏件一律沿用入参值。 */
  private def applyAccountProfile(id: DeviceIdentity): DeviceIdentity =
    val p = accountProfilePath
    if !os.exists(p) then id
    else
      io.circe.parser.parse(os.read(p)).toOption match
        case None => id
        case Some(j) =>
          val c = j.hcursor
          id.copy(
            userDescription = c.get[String]("userDescription").toOption.getOrElse(id.userDescription),
            avatarUrl = c.get[Option[String]]("avatarUrl").toOption.flatten.orElse(id.avatarUrl),
            githubLogin = c.get[Option[String]]("githubLogin").toOption.flatten.orElse(id.githubLogin)
          )

  /**
   * 当前有效层的设备注册槽位（P2）。设备层注册件按账号分槽：
   *  - 账号档 ⇒ 该账号的 `accountSub`；
   *  - 平铺档 / 未登录层 ⇒ [[DefaultSlot]]（历史单槽，老用户 deviceId 零漂移）。
   *
   * 为什么分槽而不是单槽+重铸：deviceId 是**确定式派生**（`acct|<sub>`），但 deviceSecret 是
   * 随机铸的。单槽在 A→B→A 来回切换时会把 A 的 secret 覆盖成 B 的，而中继按 id(A) 校验签名
   * ⇒ 登录静默失败。分槽让每个账号的 (id, secret) 成对稳定，串号面为零。
   */
  private def registrationSlot: String =
    RootLadder.current match
      case RootLayer.Account(_, sub, _) => sub
      case _ => DefaultSlot

  /** 平铺/未登录层的注册槽名（历史单槽语义；不含 `|`，不会与账号 sub 撞名）。 */
  private[nebflow] val DefaultSlot: String = "default"

  /**
   * 读设备层注册件里的**分槽表**（`{"registrations":{slot: DeviceIdentity}}`）。
   * 兼容臂：老式单对象 device.json（无 `registrations` 键）⇒ 视为 [[DefaultSlot]] 的一条，
   * 读到即认、下次 save 顺手改写成表形态（老用户 deviceId/secret 一个字节不变）。
   *
   * **fail-closed**：文件在、但两种形态都读不出任何注册 ⇒ 抛（不是静默空表）。运行时的自愈
   * （留证 + 重铸）由 [[loadOnce]] 显式做；登录腿的 staging 则直接把它浮出去，绝不用新身份
   * 覆盖一份读不懂的老注册（一次覆盖 = 一次静默重注册）。
   */
  private def readRegistrations(): Map[String, DeviceIdentity] = readRegistrationsAt(devicePath)

  /** 分槽表的读取实现（pa​th 显式传入：登录腿 staging 用**它自己拿到的**机器根，不读进程根）。 */
  private def readRegistrationsAt(p: os.Path): Map[String, DeviceIdentity] =
    if !os.exists(p) then Map.empty
    else
      val raw = os.read(p)
      io.circe.parser.parse(raw) match
        case Left(err) =>
          throw new IllegalStateException(s"device.json at $p is not decodable JSON: ${err.message}")
        case Right(j) =>
          j.hcursor.downField("registrations").as[Map[String, DeviceIdentity]] match
            case Right(m) => m
            case Left(_) =>
              decode[DeviceIdentity](raw) match
                case Right(id) => Map(DefaultSlot -> id)
                case Left(e) =>
                  throw new IllegalStateException(
                    s"device.json at $p has neither a registrations table nor a device identity: $e"
                  )

  /** 按槽位写回（读表 → 合并 → 整表原子写）。账号资料字段不进设备层（见 save）。 */
  private def writeRegistration(slot: String, identity: DeviceIdentity): IO[Unit] =
    AtomicJson.write(devicePath, registrationTableJson(devicePath, slot, identity)) *>
      CredentialWriteAcl.bind(devicePath)

  /** 分槽表的落盘形态（异步写面与登录腿的同步写面共用一份，勿复制第二份结构）。 */
  private def registrationTableJson(p: os.Path, slot: String, identity: DeviceIdentity): String =
    val merged = readRegistrationsAt(p).updated(slot, identity)
    Json
      .obj(
        "registrations" -> Json.fromFields(
          merged.toList.sortBy(_._1).map { case (s, id) => s -> strippedJson(id) }
        ),
        "activeSlot" -> slot.asJson
      )
      .spaces2

  /** 设备层只留设备字段：账号资料（githubLogin/avatarUrl/userDescription）落账号资料件。 */
  private def strippedJson(identity: DeviceIdentity): Json =
    identity.asJson.mapObject(_.remove("githubLogin").remove("avatarUrl").remove("userDescription"))

  /**
   * Move the undecodable file aside so the failure is forensically visible
   * (`device.json.corrupt-<ts>`) and the next boot is a clean one. A failed
   * move is NOT fatal — `save` rewrites the path anyway. Returns the backup
   * path, or the failure description.
   */
  private def backupCorruptFile(): String =
    val ts = java.time.format.DateTimeFormatter
      .ofPattern("yyyyMMdd-HHmmss-SSS")
      .withZone(java.time.ZoneId.systemDefault())
      .format(java.time.Instant.now())
    val backup = devicePath / os.up / s"${devicePath.last}.corrupt-$ts"
    try
      os.move(devicePath, backup)
      backup.toString
    catch case e: Exception => s"(backup failed: ${e.getMessage})"

  /**
   * Atomic write (tmp + `ATOMIC_MOVE`): a crash mid-write can no longer leave
   * a half-written device.json, which used to be the entry into the "decode
   * fails -> new id every boot" loop.
   *
   * A6 (2026-09-20 device-face hardening batch): the owner-only ACL is bound to
   * the WRITE (see [[CredentialWriteAcl]]) — this file is the credential the
   * device face trusts, and it is re-created on every write.
   */
  def save(identity: DeviceIdentity): IO[Unit] =
    writeRegistration(registrationSlot, identity) *>
      saveAccountProfile(identity, accountProfilePath)

  /**
   * 账号资料件的落盘定位（P2）：一律跟随**有效根**（= 账号根）。
   * 设备层注册件只留设备字段 —— 这是「B 的控制台不得顶着 A 的头像/GitHub 名」的机械保证。
   */

  /** 账号资料件落盘（随有效根 ⇒ 随账号）。 */
  private def saveAccountProfile(identity: DeviceIdentity, path: os.Path): IO[Unit] =
    AtomicJson.write(path, accountProfileJson(identity)) *> CredentialWriteAcl.bind(path)

  /** 账号资料件的 JSON 形态（同步写面与异步写面共用一份，勿复制第二份字段清单）。 */
  private def accountProfileJson(identity: DeviceIdentity): String =
    Json
      .obj(
        "userDescription" -> identity.userDescription.asJson,
        "avatarUrl" -> identity.avatarUrl.asJson,
        "githubLogin" -> identity.githubLogin.asJson
      )
      .spaces2

  /**
   * Stage identity under an explicitly supplied account root, without touching
   * the process root. Existing identities are preserved; corrupt files fail
   * closed rather than replacing a potentially registered identity.
   *
   * P2（2026-12-06）：注册件写**设备层**（`<machineRoot>/device.json`），账号资料写**该账号根**
   * （`<accountRoot>/account-profile.json`）—— 登录腿在未登录层跑，所以这里不能靠
   * `PathUtil.dataRoot` 定位账号资料件，必须用它显式拿到的账号根。
   */
  private[nebflow] def loadOrCreateAtAccount(machineRoot: os.Path, accountSub: String): IO[DeviceIdentity] =
    IO.blocking {
      require(accountSub.trim.nonEmpty, "account identity required")
      val root = nebflow.core.root.AccountRoot.ensureAccountDir(machineRoot, accountSub)
      // 注册件在设备层、**按账号分槽**（P2）：同账号重复调用 ⇒ 同一 id/secret（稳定）；
      // 不同账号 ⇒ 各占一槽、互不覆盖（隔离）。老式账号根 device.json 作为采纳来源。
      val registrationPath = machineRoot / "device.json"
      val existing = readRegistrationsAt(registrationPath).get(accountSub).orElse {
        val legacy = root / "device.json"
        if os.exists(legacy) then decode[DeviceIdentity](os.read(legacy)).toOption else None
      }
      existing match
        case Some(id) =>
          if !readRegistrationsAt(registrationPath).contains(accountSub) then
            AtomicJson.writeSyncRestricted(registrationPath, registrationTableJson(registrationPath, accountSub, id))
          val profile = root / AccountProfileFileName
          if !os.exists(profile) then AtomicJson.writeSyncRestricted(profile, accountProfileJson(id))
          id
        case None =>
          val nonDefault = machineRoot.toNIO.toAbsolutePath.normalize !=
            (os.home / Branding.homeDirName).toNIO.toAbsolutePath.normalize
          val scope =
            if nonDefault then s"acct|$accountSub|iso|${machineScopeFingerprint(machineRoot)}" else s"acct|$accountSub"
          val id = readMachineCode().map(code => deriveDeviceId(code, scope)).getOrElse(UUID.randomUUID().toString)
          val identity = DeviceIdentity(
            id,
            mintedDeviceName(detectDeviceName, nonDefault, scope),
            detectPlatform,
            UUID.randomUUID().toString + UUID.randomUUID().toString
          )
          AtomicJson.writeSyncRestricted(
            registrationPath,
            registrationTableJson(registrationPath, accountSub, identity)
          )
          AtomicJson.writeSyncRestricted(root / AccountProfileFileName, accountProfileJson(identity))
          identity
      end match
    }

  /** Minted identity plus the (log-only) provenance of its device id. */
  private case class Minted(identity: DeviceIdentity, source: String)

  /**
   * A brand-new identity. The id is the machine-code derivation when the
   * machine code is readable, else a random UUID — either way `loadOrCreate`
   * persists it, so the fallback is a one-time event, not a per-boot loop.
   * `source` is logged so an unreadable machine code is never silent.
   */
  private def mint(): Minted =
    val name = mintedDeviceName(detectDeviceName, isNonDefaultHome, deviceIdScope)
    val platform = detectPlatform
    val secret = UUID.randomUUID().toString + UUID.randomUUID().toString
    readMachineCode() match
      case Some(code) =>
        Minted(
          DeviceIdentity(deriveDeviceId(code, deviceIdScope), name, platform, secret),
          "machine-code derived"
        )
      case None =>
        Minted(
          DeviceIdentity(UUID.randomUUID().toString, name, platform, secret),
          "machine code unreadable — random UUID fallback"
        )

  end mint

  /**
   * 案 a（2026-09-20 作者令 · 测试卫生）：隔离实例**新铸**的身份名带隔离后缀
   * `<真机名>-iso-<scope 指纹8>`。
   *
   * 为什么只改 name、不动 id：id 早已是 `UUIDv5(machineCode|scope)`（见上），隔离实例与
   * 作者主客户端**不撞身份**；事故的真形态是「同账号 + **同名**第二条设备行」——
   * 对端列表 / 联系人面板里两个 `<真机名>` 无从分辨
   * （核查卡 `20260920_214729_seedpath-card` §2 环 1 / §4.2 补强②）。后缀让隔离实例在
   * 出网显示面（presence query 的 `deviceName`）一眼可辨。
   *
   * 指纹取 scope 的哈希（8 位十六进制）而**不是**路径本身：deviceName 会随 presence
   * 出网，**禁**带本机路径。id / platform / secret 一律不动；`loadOnce` 的「重定向 root
   * 沿用既有可解码身份」语义也不动 —— 本函数只作用于**新铸**。
   */
  private[neblink] def mintedDeviceName(base: String, nonDefaultHome: Boolean, scope: String): String =
    if nonDefaultHome then s"$base-iso-${scopeFingerprint(scope)}" else base

  /**
   * 隔离 scope（= dataRoot 路径字符串）的 8 位十六进制指纹：纯函数、确定性 ——
   * 同一个 home 每次铸造得到同一后缀（与 id 推导同族：UUIDv5 + SHA-1，仅取前 8 位）。
   */
  private[neblink] def scopeFingerprint(scope: String): String =
    uuidV5(DeviceIdNamespace, s"iso-name|$scope").toString.replace("-", "").take(8)

  /** Migrate old DeviceIdentity without deviceSecret — generate one on first load. */
  private def ensureSecret(id: DeviceIdentity): DeviceIdentity =
    if id.deviceSecret.isEmpty then id.copy(deviceSecret = UUID.randomUUID().toString + UUID.randomUUID().toString)
    else id

  /** Migrate old DeviceIdentity with ".local" suffix in deviceName (macOS mDNS artifact). */
  private def ensureCleanDeviceName(id: DeviceIdentity): DeviceIdentity =
    if id.deviceName.endsWith(".local") then id.copy(deviceName = id.deviceName.stripSuffix(".local"))
    else id
end DeviceIdentity

// ===== Device Discovery Info =====

/**
 * Device info exchanged during NebLink discovery (returned by GET /api/neblink/discover).
 *
 *  Note: userDescription is intentionally NOT included — descriptions are purely local,
 *  never exchanged between devices. See NeblinkService.handleAnnounce.
 */
case class DeviceDiscoveryInfo(
  deviceId: String,
  deviceName: String,
  platform: String,
  capabilities: Map[String, String] = Map.empty
)

object DeviceDiscoveryInfo:
  given Encoder[DeviceDiscoveryInfo] = deriveEncoder
  given Decoder[DeviceDiscoveryInfo] = deriveDecoder

// 严格DAG第⑥步第二批裁定(2026-09-27):PeerInfo(含伴生 codec)整块剪出下沉 shared/PeerModels.scala(逐字);本包内引用改经 import nebflow.shared.PeerInfo。

/**
 * Endpoint preference ordering (C1, 2026-09-11 P2P 直连修复批) — 方案 §3.3 目标口径.
 *
 * Order: `100.64.0.0/10` (Tailscale / CGNAT) → 本机同网段 (`/24`) → 其余.
 * Rationale: a Tailscale address is reachable across networks by construction,
 * while a LAN address only works on the same link — in the incident the server
 * picked the LAN one and dialing it went out via the default gateway
 * (`route -n get 192.0.2.145` → `gateway 198.51.100.1`). Same-subnet `/24` is
 * the next best guess when Tailscale is absent.
 *
 * Pure and side-effect free so the ordering is unit-testable without a network;
 * ties keep the server's original order (`sortBy` is stable), so a namelist that
 * already arrives well-ordered is left untouched.
 */
object EndpointPreference:

  /** Extract the host from `"http://100.x.y.z:8080"` (mirrors presence `extractHost`). */
  def hostOf(url: String): String =
    val stripped = url.replaceFirst("(?i)^https?://", "")
    val slashIdx = stripped.indexOf('/')
    val authority = if slashIdx >= 0 then stripped.substring(0, slashIdx) else stripped
    // IPv6 literals are bracketed; keep them whole rather than splitting on ':'
    if authority.startsWith("[") then
      val close = authority.indexOf(']')
      if close > 0 then authority.substring(1, close) else authority
    else
      val colonIdx = authority.indexOf(':')
      (if colonIdx > 0 then authority.substring(0, colonIdx) else authority).trim

  private def octets(host: String): Option[Vector[Int]] =
    val parts = host.split('.')
    if parts.length != 4 then None
    else
      val nums = parts.toVector.map(_.toIntOption.filter(n => n >= 0 && n <= 255))
      if nums.forall(_.isDefined) then Some(nums.map(_.get)) else None

  /** `100.64.0.0/10` — the Tailscale / CGNAT carrier-grade range. */
  def isTailscaleHost(host: String): Boolean =
    octets(host).exists(o => o(0) == 100 && o(1) >= 64 && o(1) <= 127)

  /**
   * Tailscale 的 IPv6 ULA 段 `fd7a:115c:a1e0::/48`（IPv6 优先批 2026-11-04）。
   *
   * WHY 只认这一个 /48：它是 Tailscale 官方分配给 tailnet 的 ULA（`fd7a:115c:a1e0::/48`），
   * 与 `100.64/10` 是同一张网的两个地址族。**不**把任意 `fc00::/7` ULA 当 tailnet：
   * 别的 overlay（ZeroTier `fd00::/8` 自定义段、企业 VPN）也有 ULA，误判会让「① 档」
   * 的门（Tailscale 服务探测）去管一条根本不是 tailnet 的地址。
   */
  def isTailnetV6(host: String): Boolean =
    val h = Option(host).getOrElse("").trim.toLowerCase.stripPrefix("[").stripSuffix("]")
    h.startsWith(TailnetV6Prefix) || h == "fd7a:115c:a1e0::"

  /** Tailscale ULA 前缀（小写、带尾冒号）—— [[isTailnetV6]] 的唯一常量来源。 */
  val TailnetV6Prefix: String = "fd7a:115c:a1e0:"

  /**
   * 主机是否是 IPv6 字面量（含方括号形态）。
   *
   * 用途只有一个：**URL 拼装必须给 v6 加方括号**（`http://[fd7a::1]:6138`），否则
   * `URI.create` 会把端口当成地址的一部分而抛异常 / 解析成别的主机。判据按「含冒号且
   * 不是 v4 字面量」——比正则更保守的地方也在此：主机名不会含冒号，误判面为零。
   */
  def isIpv6Literal(host: String): Boolean =
    val h = Option(host).getOrElse("").trim.stripPrefix("[").stripSuffix("]")
    h.contains(":") && octets(h).isEmpty

  /**
   * **host 归一化唯一入口**：把「主机怎么写」变成「URL 里必须怎么写」。
   *
   * 输出契约（v4/域名逐字节不变，只有 v6 形态被改写）：
   *   - `::1` / `2001:db8::1` ⇒ `[::1]` / `[2001:db8::1]`；
   *   - `fe80::1%en0`（带 zone id）⇒ `[fe80::1%en0]`；**zone id 保持裸 `%`**，
   *     不转成 RFC 6874 的 `%25`。理由是本机 JDK 实测（device-flap-and-ipv6-dial 批
   *     2026-11-26，Temurin 23.0.1）：`InetAddress.getByName("fe80::1%25lo0")` 抛
   *     `UnknownHostException: no such interface 25lo0`，而 `getByName("fe80::1%lo0")`
   *     正常解析；`java.net.URI` 也收得下裸 `%`（`getHost` 取回 `[fe80::1%lo0]`）。
   *     为兼容手写配置里已经写成 `%25` 的形态，输入中的 `%25` 会被解回 `%`（幂等）。
   *   - `192.168.1.145` / `host.local` ⇒ 原样（含大小写与大小写混合的域名）。
   *   - 已带方括号的输入先剥再拼（防 `[[fd7a::1]]`）。
   *
   * WHY 必须只有一个入口：野外件 `Presence dial failed … URI must contain a host`
   * 就是「host 与 port 直接字符串相接」的产物 —— `URI.create("ws://2001:db8::1:6138")`
   * 解析成功但 `getHost == null`，JDK 的 `newWebSocketBuilder` 随即抛错，客户端每
   * 60 秒先失败一次再回落。凡是要拼 `scheme://host:port` 的地方都必须经这里。
   */
  def urlHost(host: String): String =
    val raw = Option(host).getOrElse("").trim
    val bare = raw.stripPrefix("[").stripSuffix("]")
    if isIpv6Literal(bare) then s"[${normalizeZoneId(bare)}]" else raw

  /** zone id 归一到本机 JDK 能真正拨出去的那一种形式（裸 `%`，见 [[urlHost]]）。 */
  private def normalizeZoneId(v6: String): String =
    val pct = v6.indexOf('%')
    if pct < 0 then v6
    else
      val zone = v6.substring(pct + 1).stripPrefix("25") // 手写 %25en0 ⇒ en0（幂等）
      s"${v6.substring(0, pct)}%$zone"

  /** `host:port` 的 authority（[[urlHost]] 的唯一消费者，v6 带方括号）。 */
  def authorityOf(host: String, port: Int): String = s"${urlHost(host)}:$port"

  /**
   * `scheme://host:port<tail>` 的**唯一拼装点**（v6 自动加方括号）——所有拨号 URL、
   * 候选 URL、健康探针 URL 都走这里，不再各自 `s"http://$host:$port"`。
   * `tail` 必须以 `/` 开头（或为空串）；它刻意不参与归一化。
   */
  def url(scheme: String, host: String, port: Int, tail: String = ""): String =
    s"$scheme://${authorityOf(host, port)}$tail"

  /**
   * `(host, port)` → `http://…`（[[url]] 的 http 便捷面，既有调用点语义不变）。
   *
   * WHY 单列：改前 `NeblinkClient.toNeblinkPeers` 里是裸的 `s"http://${ep.address}:${ep.port}"`，
   * v6 地址会拼出 `http://fd7a:115c:a1e0::1:6138`（URI 解析直接报错）——即「v6 地址塞进
   * 只认 v4 的地方」的典型。所有候选 URL 都必须经这里。
   */
  def urlOf(host: String, port: Int): String = url("http", host, port)

  /** `/24` prefix key (`"198.51.100."`) — the cheap "same LAN?" approximation. */
  def subnet24(host: String): Option[String] =
    octets(host).map(o => s"${o(0)}.${o(1)}.${o(2)}.")

  /** Local `/24` prefixes derived from this device's own IPv4 addresses. */
  def localPrefixesOf(localAddresses: List[String]): Set[String] =
    localAddresses.flatMap(subnet24).toSet

  /**
   * Lower = tried first. 0 = Tailscale/CGNAT, 1 = same `/24` as a local NIC, 2 = the rest.
   *
   * 🔴 `rank` 是**纯排序提示**，不是「① 档可用」的判据（三档选路批 2026-11-04 作者裁定）：
   * 「地址像 tailnet」只说明它属于那张网，**不说明这台机器的 Tailscale 服务在跑、也不说明
   * 对端在这张网上 online**。可用性判据与门控唯一落在 `nebflow.core.tools.DirectRoute`
   * （服务运行态 + 本机 tailnet 地址 + 对端 netmap online 三条全中；不中则整档跳过后落
   * relay，而不是「排第一再失败回落」）。本函数保持纯、零探测，排序语义与改前逐字节相同。
   */
  def rank(url: String, localPrefixes: Set[String]): Int =
    val host = hostOf(url)
    if isTailscaleHost(host) then 0
    else if subnet24(host).exists(localPrefixes.contains) then 1
    else 2

  /** Preference-ordered, de-duplicated candidate list (stable within a rank). */
  def order(urls: List[String], localPrefixes: Set[String]): List[String] =
    urls.filter(_.nonEmpty).distinct.sortBy(u => rank(u, localPrefixes))
end EndpointPreference

// ===== Neblink Config =====

case class NeblinkConfig(
  enabled: Boolean = false,
  syncIntervalSec: Int = 45,
  neblinkServer: Option[NeblinkServerConfig] = None,
  /**
   * External OIDC provider for device-flow authentication (Logto stage 1).
   * When set, the gateway's device-flow start and poll routes talk to the
   * provider's RFC 8628 endpoints instead of neblink-server's self-hosted
   * ones.
   */
  logto: Option[LogtoConfig] = None,
  /**
   * Agent messaging permissions (A2A 一期, spec §7.2): how the
   * SendMessage tool may send on the user's behalf.
   */
  agentMessaging: AgentMessagingConfig = AgentMessagingConfig(),
  /**
   * Portal (neblink 网页控制台) base URL — the startup browser-open target
   * (portal MVP, 2026-10-10). Decoded from THIS file's top level
   * (`<dataRoot>/neblink/config.json`); 🔴 there is deliberately NO
   * nebflow.json surface (its neblink block is inert — see the LogtoConfig
   * doc above). Resolution order lives in `nebflow.gateway.PortalUrl`:
   * STAND_PORTAL_URL / NEBFLOW_PORTAL_URL env > this field > the website portal. An empty
   * string means explicitly OFF (the startup open falls back to the local
   * localhost UI — dev mode).
   */
  portalUrl: Option[String] = None
):
  /**
   * Login-chain resolution: an explicit `logto` block wins verbatim; a
   * missing block falls back to `LogtoConfig.embeddedDefault` so fresh
   * installs get the hosted PKCE login out of the box. PKCE consumers
   * (auth/start, silent re-login) read this instead of the raw `logto`
   * field; the legacy device-flow sites keep reading raw `logto` so their
   * no-provider branch (neblink-server proxy) stays reachable exactly as
   * before.
   */
  def effectiveLogto: Option[LogtoConfig] = Some(logto.getOrElse(LogtoConfig.embeddedDefault))

end NeblinkConfig

/**
 * Agent messaging permission tier (A2A 一期, spec §7.2-7.3). `mode`:
 *  - auto (default, user ruling 2026-08-17): send directly, no prompt; bounded
 *    by the two-layer client rate limit (perFriendPerHour / globalPerHour);
 *    on exceeding, auto-downgrades to ask (confirmation prompt) — never a hard
 *    failure.
 *  - ask: every send prompts the user (60s timeout = declined).
 *  - off: tool returns "user has disabled agent messaging".
 * Server side enforces an independent 30 msg/min token bucket (§7.3).
 */
case class AgentMessagingConfig(
  mode: String = "auto",
  perFriendPerHour: Int = 20,
  globalPerHour: Int = 60
)

object AgentMessagingConfig:
  given Encoder[AgentMessagingConfig] = deriveEncoder

  given Decoder[AgentMessagingConfig] = Decoder.instance { c =>
    for
      mode <- c.downField("mode").as[Option[String]].map(_.getOrElse("auto"))
      perFriend <- c.downField("perFriendPerHour").as[Option[Int]].map(_.getOrElse(20))
      global <- c.downField("globalPerHour").as[Option[Int]].map(_.getOrElse(60))
    yield AgentMessagingConfig(mode, perFriend, global)
  }

/**
 * Logto (OIDC provider) connection settings — Native apps (public clients,
 * no secret). `clientId` = the device-flow app (RFC 8628 legacy + fallback);
 * `pkceClientId` = the Authorization Code + PKCE app (stage 2 primary
 * login, 2026-08-28). Separate apps because the deployed Logto pins a
 * device-flow app to the device_code grant via `isDeviceFlow` and that
 * metadata is not editable through the Management API.
 *
 * Config surface (single, deliberate): decoded from
 * `<home>/neblink/config.json` → `logto{endpoint,clientId,pkceClientId}`.
 * There is NO reader for a nebflow.json `neblink.logto` block — entries
 * there are inert (2026-08-28 dispatch misdirected the file once; qa
 * fact-checked it).
 */
case class LogtoConfig(
  endpoint: String,
  clientId: String,
  pkceClientId: Option[String] = None
)

object LogtoConfig:

  given Encoder[LogtoConfig] = Encoder.instance { c =>
    val base = JsonObject(
      "endpoint" -> c.endpoint.asJson,
      "clientId" -> c.clientId.asJson
    )
    Json.fromJsonObject(
      c.pkceClientId.fold(base)(v => base.add("pkceClientId", v.asJson))
    )
  }

  given Decoder[LogtoConfig] = Decoder.instance { c =>
    for
      endpoint <- c.downField("endpoint").as[String]
      // Optional with empty default (mirrors the encoder + embeddedDefault):
      // a hand-written {endpoint, pkceClientId} block must not fail the WHOLE
      // block decode just because the legacy device-flow clientId is absent
      // (2026-08-30 login-blocked finding — the block silently decoded to
      // None and the PKCE callback reported "Logto 登录未配置").
      clientId <- c.downField("clientId").as[Option[String]].map(_.getOrElse(""))
      pkceClientId <- c.downField("pkceClientId").as[Option[String]]
    yield LogtoConfig(endpoint, clientId, pkceClientId)
  }

  /**
   * Embedded default login provider: the product's own hosted auth service
   * (production constants — public client identifiers, not secrets and not
   * user-private knowledge; the 2026-08-19 red line targets user-specific
   * runtime config like private gateways/keys, which this is not). This is
   * the distribution fallback for fresh installs whose
   * `<home>/neblink/config.json` has no `logto` block yet — without it every
   * new user silently falls back to the legacy device-flow chain
   * (beta.53 install-test finding, 2026-08-28). An explicit config.json
   * `logto` block always wins (self-hosted scenarios). `clientId` is
   * intentionally empty: the embedded default covers the PKCE login chain
   * only; the legacy device-flow chain keeps its neblink-server proxy
   * fallback and is scheduled for removal (beta.54).
   */
  val embeddedDefault: LogtoConfig = LogtoConfig(
    // REBRAND.md 裁定（官网登录双域灰度收尾）：现役托管登录域 = auth.mystand.space
    // （旧域 auth.nebflow.space 仅保留为灰期回调别名）。登录失效路径曾因此把
    // 用户跳去旧域（作者 2026-10-31 手机实测报障批）——内嵌默认必须与现役域一致；
    // 显式 config.json `logto` 块仍永远优先（自托管场景）。
    endpoint = "https://auth.mystand.space",
    clientId = "",
    pkceClientId = Some("csxh16cas0x03bgk6w7ej")
  )

end LogtoConfig

object NeblinkConfig:
  given Encoder[NeblinkConfig] = deriveEncoder

  given Decoder[NeblinkConfig] = Decoder.instance { c =>
    for
      enabled <- c.downField("enabled").as[Option[Boolean]].map(_.getOrElse(false))
      syncIntervalSec <- c.downField("syncIntervalSec").as[Option[Int]].map(_.getOrElse(45))
      // Backward compat: try "neblinkServer" first, fall back to "coordinator"
      neblinkServer <- c.downField(Protocol.neblinkServerField).as[Option[NeblinkServerConfig]].flatMap {
        case Some(config) => Right(Some(config))
        case None => c.downField("coordinator").as[Option[NeblinkServerConfig]]
      }
      logto <- c.downField("logto").as[Option[LogtoConfig]]
      agentMessaging <- c
        .downField("agentMessaging")
        .as[Option[AgentMessagingConfig]]
        .map(_.getOrElse(AgentMessagingConfig()))
      portalUrl <- c.downField("portalUrl").as[Option[String]]
    yield NeblinkConfig(enabled, syncIntervalSec, neblinkServer, logto, agentMessaging, portalUrl)
  }

  // def, not val: PathUtil.dataRoot is redirectable (setDataRoot); a val would
  // freeze the path at object-init and break per-test data roots (f1cd3709 rule).
  private def configPath = PathUtil.dataRoot / "neblink" / "config.json"

  def load: IO[NeblinkConfig] =
    IO.blocking {
      if os.exists(configPath) then
        decode[NeblinkConfig](os.read(configPath)) match
          case Right(c) => c
          case Left(_) => NeblinkConfig()
      else NeblinkConfig()
    }

  /**
   * A6 (2026-09-20 device-face hardening batch): `<dataRoot>/neblink` holds the
   * device credentials and was measured `0755`; the write path binds owner-only
   * access to both the file and that directory (see [[CredentialWriteAcl]]).
   */
  /**
   * Write staged configuration to an explicit root without changing the
   * running process's data root or activating its networking.
   */
  private[nebflow] def saveAt(root: os.Path, config: NeblinkConfig): IO[Unit] =
    IO.blocking {
      val dir = root / "neblink"
      os.makeDir.all(dir)
      nebflow.core.CredentialFileAcl.restrictDirectory(dir.toNIO)
      AtomicJson.writeSyncRestricted(dir / "config.json", config.asJson.spaces2)
    }

  def save(config: NeblinkConfig): IO[Unit] =
    IO.blocking {
      os.write.over(configPath, config.asJson.spaces2, createFolders = true)
    } *> CredentialWriteAcl.bind(configPath)
end NeblinkConfig

// ===== A2A 好友与消息域类型（spec §6.1 REST 响应，客户端侧解码） =====

// 严格DAG第⑥步第二批裁定(2026-09-27):FriendSummary/FriendRequestSummary/OutgoingRequestSummary/FriendListResponse 四块整块剪出下沉 shared/PeerModels.scala(逐字);本包内引用(FriendCodecs/ConversationSummary 等)改经 import nebflow.shared。

/**
 * 附件元数据镜像（4b 腿 A-1；逐字对齐 neblink-server 契约件 §B.2 `M6`：
 * `{id, name, size, mime?, sha256, state}`，**camelCase**）。
 *
 * 🔴 `state` **必填**（不是 `Option`）：§B.7 的线上枚举恒为
 *   `"uploading" | "ready" | "expired"` ⇒ 客户端**总能**判读。
 *   键缺失/取值越界**不**折叠成 None（那会让「不可判」与「无附件」同形），而是
 *   落进 [[AttachmentState.Unknown]]（可判读的降级态，见 `messages.js` 渲染面）；
 *   这与 §B.3 的「旧端容忍」不冲突——那条只针对**键缺席**（服务端无附件时根本不发
 *   该键，见本文件 `attachmentsOf`）。
 *
 * 🔴 blob 是瞬态的、**元数据永久保留**（§F.2）：`state == "expired"` 时 `name`/`size`
 *   仍是真值，必须继续渲染（禁静默消失，§B.7 ②1）。
 */
case class AttachmentSummary(
  id: String,
  name: String,
  size: Long,
  sha256: String,
  state: String,
  mime: Option[String] = None,
  // 字段方言双兼容批（2026-09-22）：可选内联预览。`None` ⇒ 出参**省键**（不是 `null`）
  // ⇒ 旧端载荷逐字节不变；`Some` ⇒ 按该对象**自己说的方言**（`dialectId`）回写。
  preview: Option[AttachmentPreview] = None
):
  def stateKind: AttachmentState = AttachmentState.of(state)

  /**
   * 可下载判据 = 线上就绪 **且** 有 id。非就绪态一律不可下载（§B.7 ②1 末句：
   * 禁渲染成「可点但点了报错」的按钮）。
   */
  def downloadable: Boolean = stateKind == AttachmentState.Ready && id.nonEmpty

end AttachmentSummary

/**
 * 图片附件的**内联预览** —— **方言无关的内部表示**（字段方言双兼容批 2026-09-22）。
 *
 * 刻意**不是**任何一版线上拼写的镜像：不同方言（`{mime,w,h,size,b64}` / `{fmt,w,h,bytes,sha256,b64}`）
 * 在这一个形状上收敛，`dialectId` 记住「这个对象说哪一版」。拼写 ↔ 内部表示的翻译**只有一处**
 * （[[AttachmentPreviewContract]] 的方言登记表；本 case class 只是载体，禁第二处校验/映射）。
 *
 *   · `mime` = **标准内部拼写**（full MIME `image/webp` / `image/jpeg`）—— 与线面方言无关；
 *   · `w`/`h` = 预览件像素（长边 ≤1280）；`size` = **解码后**字节数；
 *   · `sha256` = `Option`：**有的方言带摘要、有的不带**（方言 A 无摘要步）—— 缺席不是「残缺」，
 *     但若该对象要按**带摘要的方言**（B）写出，缺摘要即拒（见 `encodeIn`）；
 *   · `b64` = RFC 4648 §4 标准 base64（带 `=` 填充、**纯字串**、无 `data:` 前缀；`data:` 合成
 *     只落客户端单点）；
 *   · `dialectId` = 本对象说哪一版方言（解析面 = 被识别到的那版；产出面 = 申报的那版）。
 */
case class AttachmentPreview(
  mime: String,
  w: Int,
  h: Int,
  size: Long,
  sha256: Option[String],
  b64: String,
  dialectId: String = AttachmentPreviewContract.DefaultSendDialectId
)

/** `AttachmentDto.state` 的客户端口径（唯一映射点，§B.7 ① 的线上枚举 + 越界兜底）。 */
enum AttachmentState:
  case Uploading
  case Ready
  case Expired
  case Unknown(raw: String)

object AttachmentState:

  def of(raw: String): AttachmentState = raw match
    case "uploading" => Uploading
    case "ready" => Ready
    case "expired" => Expired
    case other => Unknown(other)

/**
 * 代发消息的发送者身份（作者令 2026-12-12 批5 · 加性可选 wire 键 `senderBot`）。
 *
 * `id` = 发起本次代发的 **bot id**（服务端/客户端两侧同一词表，`bot:` 前缀由展示层归一）；
 * `name` = **接收方没有该 bot 时**的显示 fallback —— 头像与名字的**真源**是接收方
 * bot store 的实时解析（前端 createBotIdentityPill 单点），本字段只是兜底。
 *
 * 🔴 键**缺席**（`None`）=「发送方未提供身份」⇒ 接收端退化为现有通用「Agent 代发」
 * 徽章；**不是**「无 bot」。因此编码侧省键、解码侧 `None`，与 `origin` 同一条纪律。
 */
case class SenderBotIdentity(
  id: String,
  name: Option[String] = None
)

case class MessageSummary(
  id: Long,
  senderId: String,
  kind: String,
  body: String,
  createdAt: Long,
  /**
   * 4b 腿 A-1 新增（§B.2 `M1`）：`Option` + 缺省 `None` ⇒ 旧端形态逐字节等价
   * （无附件消息**不含该键**，见 `FriendCodecs` 的 Encoder）。
   */
  attachments: Option[List[AttachmentSummary]] = None,
  /**
   * 批 D 新增（agent 代发 footer 标识）：消息来源 —— 线上取值 `"agent" | "user"`，
   * **键可缺席**（`#290 spec v1.1 §2.4`：wire 上可选，缺席 = `"user"`）。
   *
   * 🔴 这是**语义承载键**，不是纯展示字段（徽标 / 审计 / §7.2 限速区分）；
   *   本批**不得**把它降级为纯 UI 字段。
   *
   * 两条纪律（与 `attachments` 同款，`derive*` codec 已因 r2 扩面改手写 ⇒ 本字段
   * **必须**在**手写** decoder / encoder 两侧同时给，缺一侧即静默丢字段）：
   *  ① **解码**：键缺席 / `null` ⇒ `None`（不折叠成 `Some("user")` —— 「不可判」与
   *     「服务端明说 user」是两态，折叠会把老服务端的缺键伪装成确证值）；
   *  ② **编码**：`None` ⇒ **省键**（不是 `"origin":null`）⇒ 无来源消息的出参形态与
   *     旧形态逐字节一致，且「缺键 = user」的线上口径端到端保持。
   *
   * 键序**追加在末位**：既有位置实参调用（5 参 / 6 参）零改动。
   */
  origin: Option[String] = None,
  /**
   * MVP-2 设备会话域统一（契约 §8.3）：**发送设备 id**，仅 `kind='device'` 会话的
   * 消息非 NULL；直聊/群聊消息（两端是不同 **user**）**永不带**该键。
   *
   * 🔴 方向（out/in）**不落库、不上线**：设备会话两端是同一账号 ⇒ 方向是「每台
   * 机器的视角」（契约 §8.3 逐字「方向（out/in）由 `sender_device_id == 本机 id`
   * 重算，不落库（P2 缓解）」）。本字段是前端做那次重算的**唯一**输入。
   *
   * 键缺席 / null ⇒ `None`：legacy 直聊/群聊行的出参形态**逐字节不变**，
   * 旧客户端的解码路径零改动（与 `attachments`/`origin` 同一条纪律）。
   */
  senderDeviceId: Option[String] = None,
  /**
   * 批5（作者令 2026-12-12）加性可选键：代发消息的 bot 身份。
   *
   * 两条纪律与 `origin` / `senderDeviceId` **逐条同款**（手写 codec 两侧必须成对给）：
   *  ① 解码：键缺席 / null ⇒ `None`（不折叠成 `Some(SenderBotIdentity(""))`）；
   *  ② 编码：`None` ⇒ **省键** ⇒ 非代发消息的出参形态与旧形态逐字节一致。
   *
   * 键序追加在末位：既有 5/6/7/8 参位置实参调用零改动。
   */
  senderBot: Option[SenderBotIdentity] = None
)

case class ConversationSummary(
  conversationId: String,
  friend: FriendSummary,
  lastMessage: Option[MessageSummary] = None,
  unreadCount: Int = 0,
  /**
   * MVP-2 设备会话判别键（契约 §8.1）：`Some("device")` = 设备行；直聊行**缺键**。
   *
   * 🔴 判别**只认这个键**，不靠 `conversationId` 前缀猜（契约 §8.1 逐字：
   * 「直聊/群聊行无 `kind` / `deviceId` 两个键」）。前缀猜法会在「用户 id 恰好
   * 以 `dev:` 开头」这类退化输入上把直聊行误判成设备行。
   */
  kind: Option[String] = None,
  /**
   * MVP-2：设备行所依据的设备 id（会话 id = `dev:<deviceId>`）。设备**显示名**
   * 不在本行（`title` 恒 NULL，契约 §8.1 + §9.7）——名字由前端自己的 `peers`
   * 列表提供，服务端不冻结会过期的名字快照。
   */
  deviceId: Option[String] = None
)

// 严格DAG第⑥步第二批裁定(2026-09-27):GroupSummary(含字段注释)整块剪出下沉 shared/PeerModels.scala(逐字);本包内引用(FriendCodecs/FriendService 等)改经 import nebflow.shared.GroupSummary。

/**
 * 客户端本地未读 cursor 状态（spec §3.4：自己看角标，无回执）。
 *
 * ## §3.5 字段拆分（好友消息静默丢失修复批 A）
 *
 * 修前**三个语义挤在一个字段**上：拉取锚点（keyset `after=`）与已读水位共用
 * `lastReadMessageId`。两处直接后果：
 *  ① 「推进而未派发」与「派发而未推进」两态**塌成一个数** ⇒ 两种失效都不可判；
 *  ② 更坏的一条：`setRead`（前端开窗收帧即 `markConversationRead`）会**顺带把
 *     补拉锚点推走** ⇒ 落在锚点之后的未派发消息**永久不可达**（静默丢失机制之一，
 *     与「推送丢了就永远丢」同族）。`FriendMessageOriginSpec` 之外的本族回归钉子在
 *     `FriendUnreadCursorRebuildSpec` L4（本轮按其新语义同步更新）。
 *
 * 拆后**一字段一语义**（三字段互不代偿）：
 *  - `lastReadMessageId` = **已读**水位（用户读到哪儿）；唯一写入口 `FriendMessagingGuard.setRead`；
 *  - `pullAnchor`        = **拉取**水位（keyset `after=` 的唯一取值来源）；唯一写入口
 *    `FriendMessagingGuard.advancePullCursor`；
 *  - `dispatchedMax`     = **已派发**水位（已构造帧并投给 UI 的最大消息 id）；与
 *    `pullAnchor` 由**同一个原子更新**同时推进（见 `advancePullCursor`）。
 *
 * 两条不变式（`FriendPulledDispatchSpec` 逐条钉死）：
 *  ① `pullAnchor == dispatchedMax`——锚点**只在派发成功后**前进；🔴 **禁**
 *     `pullAnchor > dispatchedMax`（越过未派发条前进 = 该条此后不可达）；
 *  ② `dispatchedMax <= serverMax`（派发水位不得越过服务端本次实际返回的最大 id）。
 *
 * 纯本地态：本 case class **从不序列化/永不入 wire** ⇒ 零跨仓依赖（§3.5）。
 *
 * 后两位参数取缺省 0L：既有构造点 `ConversationCursor(id, 0L, 0)` 全部保持可编译，
 * 且缺省值 = 「全新会话，尚未拉取/尚未派发」，与四条兄弟路径的语义逐字一致。
 */
case class ConversationCursor(
  conversationId: String,
  lastReadMessageId: Long,
  unreadCount: Int,
  pullAnchor: Long = 0L,
  dispatchedMax: Long = 0L
)

object FriendCodecs:

  import io.circe.Decoder
  import io.circe.Encoder
  import io.circe.HCursor
  import io.circe.generic.semiauto.*

  // ── 容错解码（2026-09-04 审计修复：契约不对齐会毁掉整个列表） ──
  // Rust 侧 wire 形态（neblink-server model.rs）与早先 spec 形态有三处偏差：
  //  ① FriendRequestEntry/Outgoing 用 #[serde(flatten)] 把 profile 铺平
  //     （无 from/to 嵌套）——deriveDecoder 的非 Option `from` 字段直接
  //     DecodingFailure → 整个 GET /api/friends 折叠为空列表；
  //  ② FriendPublic.neblink_id/name 均为 Option（存量 GitHub 账号 NULL）——
  //     null 打到非 Option String 上同样整表失败；
  //  ③ 请求条目带 created_at（新增透传）。
  // 自定义 Decoder 同时吃两种形态（flat 优先兜底嵌套缺席），空值折叠为 ""，
  // 单行坏数据不再毁整表；web 端本就有 `||` 回退显示。网关对 web 的出参
  // 契约（from/to 嵌套）由 Encoder 保持不变。
  //
  // Username 契约切换（friend-search-contract v1.0 + §8，作者 2026-09-05 裁定：
  // NL 号 = 官网 Username；统一切换、无双写别名期 §4.7）：解码以契约四字段
  // username / display_name / avatar 为准（字面 snake_case，§4.0），旧字段
  // neblinkId/name/avatarUrl 仅作窗口期回退（§4.7 发布窗口自愈，非别名期）。
  // lookup 本身为纯 Json 透传不经此 Decoder，此处护的是 /api/friends 列表链。
  // 注意不能用 get[Option].orElse：circe 的 Option 解码对「字段缺席」也
  // 成功返回 None，orElse 永远不可达——必须以 focus 区分缺席/为 null。

  /** 字段回退读：primary 缺席或为 null/空白 → fallback；都缺席 → None。 */
  private def strOr(c: HCursor, primary: String, fallback: String): Option[String] =
    def pick(name: String): Option[String] =
      c.downField(name).focus.flatMap(v => if v.isNull then None else v.asString.filter(_.trim.nonEmpty))
    pick(primary).orElse(pick(fallback))

  /**
   * display_name 必填语义（契约 §4.0/§3.1：服务端永不为 null，服务端 fallback
   *  链 name→username→user_id）。客户端镜像同链后折叠 ""（单行容错不毁整表，
   *  2026-09-04 审计口径）：display_name → name（窗口期旧字段）→ username →
   *  neblinkId → userId → ""。
   */
  private def displayNameOf(c: HCursor): String =
    strOr(c, "display_name", "name")
      .orElse(strOr(c, "username", "neblinkId"))
      .orElse(c.downField("userId").focus.flatMap(v => if v.isNull then None else v.asString.filter(_.trim.nonEmpty)))
      .getOrElse("")

  private[neblink] def flatFriendSummary(c: HCursor): Decoder.Result[FriendSummary] =
    c.get[String]("userId")
      .map(userId =>
        FriendSummary(
          userId,
          strOr(c, "username", "neblinkId").getOrElse(""),
          displayNameOf(c),
          strOr(c, "avatar", "avatarUrl"),
          c.get[Option[Long]]("since").getOrElse(None),
          c.get[Option[Boolean]]("blocked").getOrElse(None),
          remark = c.get[Option[String]]("remark").getOrElse(None).map(_.trim).filter(_.nonEmpty),
          bio = strOr(c, "bio", "description"),
          remarkUpdatedAt = c.get[Option[Long]]("remarkUpdatedAt").getOrElse(None)
        )
      )

  /**
   * 入参契约（上游 → 网关）：读取上游账号级 `remark` 与 `remarkUpdatedAt`（若存在）。
   * 若对端为旧版 server（不带该两键），两字段均为 `None`，由 `FriendService`
   * 结合本地 `FriendRemarkStore` / `FriendRemarkSyncStore` 做一次性无损迁移与降级回退。
   *
   * `bio`（2026-11-02 件一）：**对方自我介绍**，真源在上游 ⇒ 上游一旦加性出
   * `bio`（或历史别名 `description`）本解码器直接吃下；缺席 ⇒ `None`。本仓不用
   * 上游值覆盖用户在本地缓存里写入的值（出站口的合并顺序见
   * `FriendService.applyDescriptions`：**上游在场优先**，因为 bio 的语义真源是对方）。
   */
  given Decoder[FriendSummary] = Decoder.instance { c =>
    for
      userId <- c.get[String]("userId")
      since <- c.get[Option[Long]]("since")
      blocked <- c.get[Option[Boolean]]("blocked")
    yield FriendSummary(
      userId,
      strOr(c, "username", "neblinkId").getOrElse(""),
      displayNameOf(c),
      strOr(c, "avatar", "avatarUrl"),
      since,
      blocked,
      remark = c.get[Option[String]]("remark").getOrElse(None).map(_.trim).filter(_.nonEmpty),
      bio = strOr(c, "bio", "description"),
      remarkUpdatedAt = c.get[Option[Long]]("remarkUpdatedAt").getOrElse(None)
    )
  }

  given Decoder[FriendRequestSummary] = Decoder.instance { c =>
    for
      requestId <- c.get[String]("requestId")
      from <- c.downField("from").as[FriendSummary].orElse(flatFriendSummary(c))
      note <- c.get[Option[String]]("note")
      createdAt <- c.get[Option[Long]]("createdAt")
    yield FriendRequestSummary(requestId, from, note, createdAt)
  }

  given Decoder[OutgoingRequestSummary] = Decoder.instance { c =>
    for
      requestId <- c.get[String]("requestId")
      to <- c.downField("to").as[FriendSummary].orElse(flatFriendSummary(c))
      createdAt <- c.get[Option[Long]]("createdAt")
    yield OutgoingRequestSummary(requestId, to, createdAt)
  }

  given Decoder[FriendListResponse] = deriveDecoder

  // ── 附件镜像面（4b 腿 A-1，§B.2 M1/M6 + §B.3）─────────────────────────
  //
  // 容错方向（**单点**，与上文 FriendSummary 的 2026-09-04 审计口径同源）：
  //   ① **键缺席 / null** ⇒ None —— 这就是 §B.3 的「旧端容忍 = 逐字节等价现状」
  //      （服务端只在真有附件时下发该键）；
  //   ② 数组 ⇒ 逐条解码，**任何一条都不丢弃**：字段坏掉一项就折成安全缺省并让
  //      `state` 落 Unknown（渲染成「附件状态不可判读」灰卡），绝不把附件条目从
  //      消息里抹掉 —— 「静默丢弃附件」正是本批（§B.7 ②1）明令禁止的缺陷形态；
  //   ③ 出现了非数组值（越出契约）⇒ 合成一条**不可判读条目**，同样是「可见的降级」
  //      而不是静默消失。
  //   ④ 其余 5 个既有字段（id/senderId/kind/body/createdAt）**语义零变更**。
  private def strField(c: HCursor, name: String): Option[String] =
    c.downField(name).focus.flatMap(v => if v.isNull then None else v.asString)

  private def longField(c: HCursor, name: String): Option[Long] =
    c.downField(name).focus.flatMap(v => if v.isNull then None else v.asNumber.flatMap(_.toLong))

  /** 不可判读条目的**唯一**构造点（id 空 ⇒ 不可下载 ⇒ 前端渲染降级卡）。 */
  private def unreadableAttachment(rawState: String): AttachmentSummary =
    AttachmentSummary(id = "", name = "", size = 0L, sha256 = "", state = rawState)

  /**
   * 附件解码（**方言双兼容** · 2026-09-22）：`preview` 与 `mime` 同一条纪律 ——
   * 键缺席 / `null` / **任何已登记方言都认不出该形状**（键集不匹配、mime 越域、长边越界、
   * 字节数越界、摘要非 64 位小写 hex、b64 长度与字节数不自洽）⇒ `None` ⇒ 上层按「无预览」回落。
   * 🔴 **降级是可见的**：`preview` 判不可用**不得**让整条附件解码失败（旧形态载荷仍然解得出，
   * 既有键取值逐字段不变）—— 判定单点 = [[AttachmentPreviewContract.parsePreviewAttachment]]
   * （按方言登记表逐条试，**零版本协商**）。
   */
  given Decoder[AttachmentSummary] = Decoder.instance { c =>
    Right(
      AttachmentSummary(
        id = strField(c, "id").getOrElse(""),
        name = strField(c, "name").getOrElse(""),
        size = longField(c, "size").getOrElse(0L),
        sha256 = strField(c, "sha256").getOrElse(""),
        state = strField(c, "state").getOrElse(""),
        mime = strField(c, "mime"),
        preview = AttachmentPreviewContract.parsePreviewAttachment(c.value)
      )
    )
  }

  private def attachmentsOf(c: HCursor): Option[List[AttachmentSummary]] =
    c.downField("attachments").focus match
      case None => None
      case Some(v) if v.isNull => None
      case Some(v) =>
        v.asArray match
          case Some(items) =>
            Some(items.toList.map(_.as[AttachmentSummary].getOrElse(unreadableAttachment(""))))
          case None => Some(List(unreadableAttachment(v.noSpaces)))

  /** `senderBot` 解码助手（键缺席 / 非对象 / 空 id ⇒ None；name 空串 ⇒ None）。 */
  private def decodeSenderBot(j: Json): Option[SenderBotIdentity] =
    j.asObject.flatMap { o =>
      val id = o("id").flatMap(_.asString).map(_.trim).filter(_.nonEmpty)
      id.map { v =>
        val name = o("name").flatMap(_.asString).map(_.trim).filter(_.nonEmpty)
        SenderBotIdentity(v, name)
      }
    }

  /** `senderBot` 编码助手（对称于 decodeSenderBot：name 缺席 ⇒ 省该键）。 */
  private def encodeSenderBot(b: SenderBotIdentity): Json =
    Json.fromFields(List("id" -> b.id.asJson) ++ b.name.map(n => "name" -> n.asJson))

  given Decoder[MessageSummary] = Decoder.instance { c =>
    for
      id <- c.get[Long]("id")
      senderId <- c.get[String]("senderId")
      kind <- c.get[String]("kind")
      body <- c.get[String]("body")
      createdAt <- c.get[Long]("createdAt")
      // 批 D：`origin` 可选（键缺席 / null ⇒ None）。手写 decoder 的每一行都是一条
      // 白名单 —— 漏一行即静默丢字段（本批的病灶形态），故此处与 encoder 成对维护。
      origin <- c.get[Option[String]]("origin")
      // MVP-2（契约 §8.3）：设备消息的发送设备 id —— 与 `origin` 同款「键缺席 /
      // null ⇒ None」，直聊/群聊行永不带该键 ⇒ 解码结果与旧形态一致。
      senderDeviceId <- c.get[Option[String]]("senderDeviceId")
      // 批5：`senderBot: { id, name? }` —— 键缺席 / null ⇒ None；`id` 空串按缺席处理
      // （空身份不构成「有身份的代发」）。name 缺席 ⇒ None（前端退化为 bot id 显示）。
      senderBot <- c.get[Option[Json]]("senderBot").map(_.flatMap(decodeSenderBot))
    yield MessageSummary(id, senderId, kind, body, createdAt, attachmentsOf(c), origin, senderDeviceId, senderBot)
  }

  /**
   * 会话行解码（MVP-2 加性扩面 · 契约 §8.1）：`kind` / `deviceId` 两个键**只在
   * 设备行**出现 ⇒ 一律 `Option` 宽容解码（缺席 / null ⇒ `None`），直聊/群聊行
   * 解码结果与 MVP-2 之前**逐字段相同**。
   *
   * 🔴 `lastMessage` 仍是同一条解码链（`MessageSummary` 的 `senderDeviceId` 由上面
   * 的手写 decoder 一并带上）——不得为设备行开第二条会话解码路径。
   */
  given Decoder[ConversationSummary] = Decoder.instance { c =>
    for
      conversationId <- c.get[String]("conversationId")
      friend <- c.downField("friend").as[FriendSummary]
      lastMessage <- c.get[Option[MessageSummary]]("lastMessage")
      unreadCount <- c.get[Option[Int]]("unreadCount")
      kind <- c.get[Option[String]]("kind")
      deviceId <- c.get[Option[String]]("deviceId")
    yield ConversationSummary(conversationId, friend, lastMessage, unreadCount.getOrElse(0), kind, deviceId)
  }

  /**
   * 群行解码（gmsgsend 批）：两个解析键 `groupId`/`title` 为**硬键**（缺席即解码
   * 失败 —— 缺这两个键的「群行」对群寻址无意义，且**不得**退化成空串后参与 L1
   * 精确匹配：空串 groupId 会把任何 `group:` 空串查询变成一次假命中）。
   *
   * 其余键一律**宽容**（缺席 / `null` ⇒ 缺省值）：它们是加性行内键（`selfUserId`
   * 即加性小批新增），上游老版本缺席时**不得**让整份群列表解码失败 —— 那会把
   * 「一个可选键缺席」升级成「群全部不可寻址」（本仓「静默不达」缺陷族）。
   * 🔴 宽容仅限**非解析键**：解析键的缺席仍是硬失败（显式，不静默）。
   */
  given Decoder[GroupSummary] = Decoder.instance { c =>
    for
      groupId <- c.get[String]("groupId")
      title <- c.get[String]("title")
    yield GroupSummary(
      groupId = groupId,
      title = title,
      role = strField(c, "role").getOrElse(""),
      memberCount = longField(c, "memberCount").map(_.toInt).getOrElse(0),
      unreadCount = longField(c, "unreadCount").map(_.toInt).getOrElse(0),
      lastMessageId = longField(c, "lastMessageId").getOrElse(0L),
      createdAt = longField(c, "createdAt").getOrElse(0L),
      selfUserId = strField(c, "selfUserId").getOrElse(""),
      // 件一（2026-11-02）：上游一旦加性下发群介绍即直接吃下（`description` 为其
      // 契约名；`bio` 作同义别名容忍）；`remark` 是**本仓本地态**，上游值一律丢弃
      // （与好友 remark 同一条纪律：上游不得覆盖用户自己的备注）。
      description = strField(c, "description").orElse(strField(c, "bio"))
    )
  }

  // Encoders for gateway REST responses (client decodes server JSON; gateway
  // re-encodes the same domain objects for the frontend UI).
  /**
   * 出参契约钉死（friend-search-contract v1.0 §4.0/§4.5）：档案四字段字面
   *  snake_case（username / display_name / avatar；relation_status 由
   *  /api/users/search 独有），信封字段维持 camelCase（userId/since/blocked，
   *  以及上层 requestId/note/createdAt 由 deriveEncoder 保持）。网关对 web 的
   *  /api/friends、/api/conversations 内嵌档案经此 Encoder 统一切换。
   *
   *  `remark`（2026-09-12 ⑦）：**本地备注**，加性出参键，**键恒在**——未设备注
   *  时输出 `null`（不是省略键；⑦-D8 定稿「加性最简、前端不必容错两态」）。
   *  前端据此在 `GET /api/friends` 与 conversations 内嵌 `friend` 档案两处拿到
   *  备注值。
   */
  given Encoder[FriendSummary] = Encoder.instance { f =>
    Json.obj(
      "userId" -> f.userId.asJson,
      "username" -> f.username.asJson,
      "display_name" -> f.displayName.asJson,
      "avatar" -> f.avatar.asJson,
      "since" -> f.since.asJson,
      "blocked" -> f.blocked.asJson,
      "remark" -> f.remark.asJson,
      // 件一（2026-11-02）：对方自我介绍，**键恒在**（未设置 ⇒ null，同 remark 口径
      // ——前端不必容错「键缺席」与「键为 null」两态）。
      "bio" -> f.bio.asJson,
      // 三点入口批（2026-11-05）：会话级本地偏好，**键恒在**（未设置 ⇒ null =
      // 该偏好为关；前端只判 truthy，不必容错第二形态）。
      "muted" -> f.muted.asJson,
      "pinned" -> f.pinned.asJson
    )
  }
  given Encoder[FriendRequestSummary] = deriveEncoder
  given Encoder[OutgoingRequestSummary] = deriveEncoder
  given Encoder[FriendListResponse] = deriveEncoder

  /**
   * 附件出参（§B.2 M6）：`mime` 缺席即**省键**（`skip_serializing_if` 同形）。
   *
   * 传输集成批加性扩面（同一条纪律）：`preview` 为 `Some` ⇒ 随附件一起出、**追加末位**
   * （结构体声明序的最后一项）；`None` ⇒ **省键**（不是 `null`）⇒ 无预览件的出参形态与
   * 旧形态**逐字节一致**。🔴 必须**手写**：`deriveEncoder` 会按 case class 形状过滤，
   * 而 `preview` 是**对象**（不是标量）—— 派生编码在这里既会漏键也会改键序。
   * 方言双兼容批（2026-09-22）：内层对象由 [[AttachmentPreviewContract.encodePreview]] 按
   * **该预览自己说的方言**（`dialectId`）写出 ⇒「收到哪套拼写就还哪套」的收发恒等；写出
   * 失败（该方言说不出这个 MIME、或缺该方言要求的摘要）⇒ 该预览**整体省略**（省键而非半截）
   * —— 与「无预览」同一形态，**禁**发形状不完整的字段。
   */
  given Encoder[AttachmentSummary] = Encoder.instance { a =>
    Json.fromFields(
      List(
        Some("id" -> a.id.asJson),
        Some("name" -> a.name.asJson),
        Some("size" -> a.size.asJson),
        a.mime.map(m => "mime" -> m.asJson),
        Some("sha256" -> a.sha256.asJson),
        Some("state" -> a.state.asJson),
        for
          p <- a.preview
          js <- AttachmentPreviewContract.encodePreview(p)
        yield AttachmentPreviewContract.PreviewKey -> js
      ).flatten
    )
  }

  /**
   * 🔴 出参**不得静默丢弃**附件字段（4b 腿 A-1 的病灶：网关 REST 出口
   * `convs.asJson` / `r.map(_.asJson)` 用本编码器重编码，`deriveEncoder` 会按
   * case class 形状过滤掉服务端已下发的键）。
   *
   * 两条硬约束：
   *  ① **无附件 ⇒ 不含 `attachments` 键**（不是 `null`）：§B.3 要求服务端→旧端
   *     路径逐字节不变；`deriveEncoder` 会输出 `"attachments":null` ⇒ 字节不等价。
   *     故此处手写编码器，前 5 键顺序与旧形态逐字一致。
   *  ② 有附件 ⇒ 数组随消息一起出（含空数组：`Some(Nil)` 与「无附件」同义，省键）。
   *
   * 批 D 加性扩面（同一条纪律）：`origin` 为 `Some` ⇒ 随消息一起出；`None` ⇒
   * **省键**（不是 `null`）⇒ 无来源消息的出参形态与旧形态逐字节一致，且
   * 「缺键 = `user`」的线上口径（`#290 spec v1.1 §2.4`）端到端保持。
   */
  given Encoder[MessageSummary] = Encoder.instance { m =>
    val legacy = List(
      "id" -> m.id.asJson,
      "senderId" -> m.senderId.asJson,
      "kind" -> m.kind.asJson,
      "body" -> m.body.asJson,
      "createdAt" -> m.createdAt.asJson
    )
    Json.fromFields(
      legacy
        ++ m.origin.map(o => "origin" -> o.asJson)
        ++ m.attachments.filter(_.nonEmpty).map(a => "attachments" -> a.asJson)
        // MVP-2（契约 §8.3）：设备消息多出**第 8 键**（`senderDeviceId`）；
        // `None` ⇒ **省键**（不是 `null`）⇒ legacy 直聊/群聊消息的出参形态与
        // 旧形态**逐字节一致**（与 `origin` / `attachments` 同一条纪律）。
        ++ m.senderDeviceId.map(d => "senderDeviceId" -> d.asJson)
        // 批5：`senderBot` 为 Some ⇒ 随消息一起出（`{id, name?}`）；None ⇒ **省键**。
        ++ m.senderBot.map(b => "senderBot" -> encodeSenderBot(b))
    )
  }

  /**
   * 会话行出参：**手写**（替换 `deriveEncoder`）—— 理由是 `kind` / `deviceId` 必须
   * **省键**而非输出 `null`（契约 §8.1 逐字：「直聊/群聊行无 `kind` / `deviceId`
   * 两个键」，legacy 响应**逐字不变**）；`deriveEncoder` 会把 `None` 写成
   * `"kind":null`，即在每一条直聊行上多出两个键（静默改线上形态）。
   *
   * 🔴 既有四键（`conversationId` / `friend` / `lastMessage` / `unreadCount`）的
   * **顺序与取值逐字不变**，`lastMessage = None` 仍输出 `null`（不是省键）——
   * 这是本编码器与旧 `deriveEncoder` 的唯一差异面：只**追加**两个仅在设备行出现的键。
   * 🔴 加性扩面须与本行成对维护：新增会话行字段时，忘改本编码器 = 静默丢字段。
   */
  given Encoder[ConversationSummary] = Encoder.instance { cv =>
    Json.fromFields(
      List(
        Some("conversationId" -> cv.conversationId.asJson),
        Some("friend" -> cv.friend.asJson),
        Some("lastMessage" -> cv.lastMessage.asJson),
        Some("unreadCount" -> cv.unreadCount.asJson),
        cv.kind.map(k => "kind" -> k.asJson),
        cv.deviceId.map(d => "deviceId" -> d.asJson)
      ).flatten
    )
  }
end FriendCodecs

// ===== Peer Description Store =====

/** Persists user-set peer descriptions across restarts. Stored in ~/.nebflow/peer-descriptions.json. */
object PeerDescriptionStore:
  // def, not val: PathUtil.dataRoot is redirectable (setDataRoot); a val would
  // freeze the path at object-init and break per-test data roots (f1cd3709 rule).
  private def path = PathUtil.dataRoot / "peer-descriptions.json"

  def load: IO[Map[String, String]] =
    IO.blocking {
      if os.exists(path) then decode[Map[String, String]](os.read(path)).getOrElse(Map.empty)
      else Map.empty
    }

  def save(descs: Map[String, String]): IO[Unit] =
    IO.blocking {
      os.write.over(path, descs.asJson.spaces2, createFolders = true)
    }
end PeerDescriptionStore

// ===== Friend Remark Store（好友备注，2026-09-12 好友消息改造批 ⑦）=====

/**
 * 用户设置的好友备注（备注 = 本地别名），跨重启持久化：`<dataRoot>/friend-remarks.json`。
 *
 * **与 `PeerDescriptionStore` 完全同形**（方案 `20260912_011320` §4.3(a)1 定稿）：
 * 形态 `Map[String, String]`，**键 = friend `userId`**（不用 username/displayName：
 * 后者可变——NL 号可自定义、昵称可改；`userId` 是唯一稳定键，同 `⑦` 的解析与
 * 回映射口径）。
 *
 * 边界（刻意不做）：**零上游协议变更、零跨设备同步**（⑦-D1 不做）——备注按 home
 * 本地存，同族先例 `peer-descriptions.json` / `fm_blocked` / `fm_seen_requests`。
 * 权限面：读写都只在网关进程内（`FriendService`），不经任何 REST 直读文件。
 */
object FriendRemarkStore:
  // def, not val: PathUtil.dataRoot is redirectable (setDataRoot); a val would
  // freeze the path at object-init and break per-test data roots (f1cd3709 rule).
  private def path = PathUtil.dataRoot / "friend-remarks.json"

  def load: IO[Map[String, String]] =
    IO.blocking {
      if os.exists(path) then decode[Map[String, String]](os.read(path)).getOrElse(Map.empty)
      else Map.empty
    }

  def save(remarks: Map[String, String]): IO[Unit] =
    IO.blocking {
      os.write.over(path, remarks.asJson.spaces2, createFolders = true)
    }
end FriendRemarkStore

enum SetFriendRemarkOutcome:
  case Synced(remark: Option[String], updatedAt: Long)
  case UnsupportedByServer(status: Int)
  case Rejected(status: Int, code: String, message: String)
  case Failed(error: String)

final case class FriendRemarkSyncState(
  updatedAt: Map[String, Long] = Map.empty,
  pending: Map[String, Long] = Map.empty,
  migrated: Set[String] = Set.empty
)

object FriendRemarkSyncState:
  val empty: FriendRemarkSyncState = FriendRemarkSyncState()

  given Encoder[FriendRemarkSyncState] = Encoder.instance { s =>
    Json.obj(
      "updatedAt" -> s.updatedAt.asJson,
      "pending" -> s.pending.asJson,
      "migrated" -> s.migrated.asJson
    )
  }

  given Decoder[FriendRemarkSyncState] = Decoder.instance { c =>
    for
      updatedAt <- c.getOrElse[Map[String, Long]]("updatedAt")(Map.empty)
      pending <- c.getOrElse[Map[String, Long]]("pending")(Map.empty)
      migrated <- c.getOrElse[Set[String]]("migrated")(Set.empty)
    yield FriendRemarkSyncState(updatedAt, pending, migrated)
  }

object FriendRemarkSyncStore:
  private def path = PathUtil.dataRoot / "friend-remarks-sync.json"

  def load: IO[FriendRemarkSyncState] =
    IO.blocking {
      if os.exists(path) then decode[FriendRemarkSyncState](os.read(path)).getOrElse(FriendRemarkSyncState.empty)
      else FriendRemarkSyncState.empty
    }

  def save(state: FriendRemarkSyncState): IO[Unit] =
    IO.blocking {
      os.write.over(path, state.asJson.spaces2, createFolders = true)
    }
end FriendRemarkSyncStore
