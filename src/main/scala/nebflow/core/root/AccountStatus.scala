package nebflow.core.root

import io.circe.Json
import io.circe.syntax.*
import nebflow.shared.PathUtil

/**
 * 账号数据隔离批（2026-12-06）· P1「status 类命令能显示当前账号与有效根」与
 * I1–I5 的**可检验形式**（派单要求「做成机器可检的断言，不是文档口号」）。
 *
 * == 分工（勿混）==
 *  - [[AccountStatus]]：只读面。给 `stand account status` 与健康面的读数口径，并把 I1/I4
 *    的判定显式化成 `problems` 列表（`problems.isEmpty` 就是一条机器断言）。
 *  - [[IsolationGuards]]：断言面。每次返回 `Either[String, Unit]`，`Left` 带稳定码
 *    （`CROSS-ACCOUNT-PATH` / `CHANNEL-ACCOUNT-MISMATCH` / `SECRETS-CROSS-ACCOUNT` /
 *    `SWITCH-NOT-ROLLED-BACK`），供生产路径在切换/起引擎时硬拒，spec 直接断言两个方向。
 *
 * == 路径一律归一化后比对 ==
 * Windows 下 `\` 与 `/`、盘符大小写、尾部斜杠都会让「前缀比对」判错（同根被当成跨根，
 * 或跨根被当成同根）。所有判定都先走 [[IsolationGuards.normalize]]，并补齐分隔符再比前缀 ——
 * 这条是全部断言的共同前提，只有一个实现点。
 */
final case class AccountStatusReport(
  layer: String,
  accountSub: Option[String],
  email: Option[String],
  machineRoot: String,
  effectiveRoot: String,
  /** 有效根是否真实存在于盘上（派单硬要求：路径必须真实存在）。 */
  effectiveRootExists: Boolean,
  /** 有效根是否落在该档应有的分区（账号档 ⇒ 直接子目录 `machineRoot/accounts/<dir>`）。 */
  inExpectedPartition: Boolean,
  /** 设备层现存的布局物（白名单内）。 */
  machineLayerPresent: List[String],
  /** 设备层出现的**非**布局物顶层条目（账号档下应为空；空 = 无串号面）。 */
  machineLayerExtras: List[String],
  /** I1 违规清单；空 = 通过。 */
  problems: List[String],
  /** 设备层 pid 台账里的引擎 pid（P5：台账在设备层，切账号不丢；空 = 无实例记账）。 */
  enginePid: Option[Long] = None,
  /** pid 台账文件路径（设备层；实测存在性用）。 */
  pidLedgerPath: String = ""
):
  def ok: Boolean = problems.isEmpty

  def toJson: Json =
    Json.obj(
      "layer" -> layer.asJson,
      "accountSub" -> accountSub.asJson,
      "email" -> email.asJson,
      "machineRoot" -> machineRoot.asJson,
      "effectiveRoot" -> effectiveRoot.asJson,
      "effectiveRootExists" -> effectiveRootExists.asJson,
      "inExpectedPartition" -> inExpectedPartition.asJson,
      "machineLayerPresent" -> machineLayerPresent.asJson,
      "machineLayerExtras" -> machineLayerExtras.asJson,
      "problems" -> problems.asJson,
      "ok" -> ok.asJson,
      "enginePid" -> enginePid.asJson,
      "pidLedgerPath" -> pidLedgerPath.asJson
    )

object AccountStatus:

  /**
   * 设备层允许出现的顶层条目（设计 §8-I4 白名单 + 布局容器 + 本批 P2 的设备注册件）。
   * 名单外的东西留在设备层 = 该随账号的东西没随账号（串号面），在 `machineLayerExtras` 里点名。
   */
  val MachineLayerAllowed: List[String] = List(
    "accounts",
    "unauthenticated",
    "pending-claim",
    // 布局物与生命周期（设计 §2 #24/#25/#26/#27）
    "layout.json",
    "active-account",
    "migration-report.json",
    "install-manifest.json",
    "logs",
    ".pid",
    ".pid.meta",
    "shutdown-marker.json",
    // 设备层共享但需说明（设计 §2 #29）
    "backups",
    "apply",
    "recovery-evidence",
    // P2：设备注册件留在设备层
    "device.json"
  )

  /** 纯读清点（零写盘、零网络）。 */
  def render(machineRoot: os.Path): AccountStatusReport =
    val layer = RootLadder.resolve(machineRoot)
    val partition = layer match
      case RootLayer.Account(mr, _, root) =>
        val accounts = mr / RootLadder.AccountsDirName
        IsolationGuards.normalize(root / os.up) == IsolationGuards.normalize(accounts)
      case RootLayer.Unauthenticated(mr, root) =>
        IsolationGuards.normalize(root) == IsolationGuards.normalize(mr / RootLadder.UnauthenticatedDirName)
      case RootLayer.Flat(mr, root) =>
        IsolationGuards.normalize(root) == IsolationGuards.normalize(mr)

    val present = if os.exists(machineRoot) then os.list(machineRoot).map(_.last).toList.sorted else Nil
    val (allowed, extras) = present.partition(MachineLayerAllowed.contains)

    val problems = List(
      Option.when(!os.isDir(layer.root))(s"I1: effective root does not exist on disk: ${layer.root}"),
      Option.when(!partition)(
        s"I1: effective root is outside the expected partition for layer '${layer.name}': ${layer.root}"
      )
    ).flatten

    val flatIdentity = layer match
      case RootLayer.Flat(_, root) => readFlatCredentialIdentity(root)
      case _ => None

    AccountStatusReport(
      layer = layer.name,
      accountSub = layer match
        case RootLayer.Account(_, sub, _) => Some(sub)
        case RootLayer.Flat(_, _) => flatIdentity.map(_._1)
        case _ => None
      ,
      email = AccountRoot.readPointer(machineRoot).map(_.email).orElse(flatIdentity.flatMap(_._2)),
      machineRoot = machineRoot.toString,
      effectiveRoot = layer.root.toString,
      effectiveRootExists = os.isDir(layer.root),
      inExpectedPartition = partition,
      machineLayerPresent = allowed,
      machineLayerExtras = extras,
      problems = problems,
      enginePid = DeviceLedger.readPid(machineRoot),
      pidLedgerPath = DeviceLedger.pidPath(machineRoot).toString
    )

  /**
   * 纯读提取 flat 根 `<root>/neblink/device.json` 中的登录身份（`logto.idToken` -> `(sub, email)`）。
   * 不触发 selfHeal 写盘，不依赖全局 `PathUtil.dataRoot`。
   */
  private[nebflow] def readFlatCredentialIdentity(root: os.Path): Option[(String, Option[String])] =
    val devFile = root / "neblink" / "device.json"
    if !os.isFile(devFile) then None
    else
      scala.util
        .Try {
          val raw = os.read(devFile)
          io.circe.parser.parse(raw).toOption.flatMap { json =>
            val idTokenOpt = json.hcursor.downField("logto").downField("idToken").as[String].toOption.map(_.trim)
            idTokenOpt.filter(_.nonEmpty).flatMap { jwt =>
              val parts = jwt.split("\\.")
              if parts.length < 2 then None
              else
                val payloadBytes = java.util.Base64.getUrlDecoder.decode(parts(1))
                val payloadStr = new String(payloadBytes, java.nio.charset.StandardCharsets.UTF_8)
                io.circe.parser.parse(payloadStr).toOption.flatMap { claims =>
                  val c = claims.hcursor
                  val subOpt = c.downField("sub").as[String].toOption.map(_.trim).filter(_.nonEmpty)
                  val emailOpt = c.downField("email").as[String].toOption.map(_.trim).filter(_.nonEmpty)
                  subOpt.map(sub => (sub, emailOpt))
                }
            }
          }
        }
        .toOption
        .flatten

  /** `problems` 的机器判定面（`stand account status` 退出码 / 健康面共用一个口径）。 */
  def check(machineRoot: os.Path): Either[List[String], AccountStatusReport] =
    val r = render(machineRoot)
    if r.problems.isEmpty then Right(r) else Left(r.problems)

end AccountStatus

/** 路径归一化与 I1–I5 断言的唯一实现点。 */
object IsolationGuards:

  /** 归一化：反斜杠转正斜杠、折叠重复分隔符、去尾部斜杠、Windows 盘符大写。 */
  private[nebflow] def normalize(p: os.Path): String = normalizeString(p.toString)

  private[nebflow] def normalizeString(s: String): String =
    var out = s.replace('\\', '/')
    while out.contains("//") do out = out.replace("//", "/")
    if out.length > 1 && out.endsWith("/") then out = out.dropRight(1)
    if out.length >= 2 && out.charAt(1) == ':' then
      out = out.charAt(0).toUpper.toString + out.substring(1)
    out

  /**
   * I2（跨账号读取闸）：`path` 必须落在 `root` 之内。用于任何「只读本账号数据面」的读取 ——
   * 一旦路径越出有效根，就是读到了别人的账号（或设备层），必须当场挡住。
   */
  def assertWithinRoot(root: os.Path, path: os.Path): Either[String, Unit] =
    val r = normalize(root)
    val p = normalize(path)
    if p == r || p.startsWith(r + "/") then Right(())
    else Left(s"CROSS-ACCOUNT-PATH: '$path' is outside the effective root '$root'")

  /** I4（渠道与账号一致）：社交渠道（微信/飞书 sidecar）的连接根必须就是当前有效根。 */
  def assertChannelRoot(channelName: String, channelRoot: os.Path, effectiveRoot: os.Path): Either[String, Unit] =
    if normalize(channelRoot) == normalize(effectiveRoot) then Right(())
    else
      Left(
        s"CHANNEL-ACCOUNT-MISMATCH: channel '$channelName' is bound to '$channelRoot' but the active account root is " +
          s"'$effectiveRoot' — the sidecar of a previous account is still attached"
      )

  /** I5（secrets 分区）：凭据目录与元数据都必须落在本账号有效根内。 */
  def assertSecretsPartitioned(
    effectiveRoot: os.Path,
    secretsDir: os.Path,
    secretsMeta: os.Path
  ): Either[String, Unit] =
    for
      _ <- assertWithinRoot(effectiveRoot, secretsDir)
      _ <- assertWithinRoot(effectiveRoot, secretsMeta)
    yield ()

  /**
   * I3（切换失败必须回到原账号且数据根不变）：失败分支上校验指针与有效根**逐字未变**。
   * `before` = 切换前解析出的档，`after` = 失败分支上重新解析出的档。
   */
  def assertSwitchRolledBack(before: RootLayer, after: RootLayer): Either[String, Unit] =
    (before, after) match
      case (RootLayer.Account(_, subBefore, rootBefore), RootLayer.Account(_, subAfter, rootAfter))
          if subBefore == subAfter && normalize(rootBefore) == normalize(rootAfter) =>
        Right(())
      case (RootLayer.Flat(m1, r1), RootLayer.Flat(m2, r2))
          if normalize(m1) == normalize(m2) && normalize(r1) == normalize(r2) =>
        Right(())
      case _ =>
        Left(
          s"SWITCH-NOT-ROLLED-BACK: expected to stay on ${describe(before)} but the machine is now on ${describe(after)}"
        )

  /** I1（启动定根闸）：账号/未登录档的有效根必须在各自分区内且真实存在。 */
  def assertEffectiveRoot(machineRoot: os.Path, layer: RootLayer): Either[String, Unit] =
    layer match
      case RootLayer.Account(mr, _, root) =>
        val accounts = mr / RootLadder.AccountsDirName
        if !os.isDir(root) then Left(s"ROOT-MISSING: account root '$root' does not exist on disk")
        else if normalize(root / os.up) != normalize(accounts) then
          Left(s"ROOT-OUTSIDE-PARTITION: account root '$root' is not a direct child of '$accounts'")
        else Right(())
      case RootLayer.Unauthenticated(mr, root) =>
        if normalize(root) == normalize(mr / RootLadder.UnauthenticatedDirName) then Right(())
        else Left(s"ROOT-OUTSIDE-PARTITION: unauthenticated root '$root' is not '<machineRoot>/unauthenticated'")
      case RootLayer.Flat(mr, root) =>
        if normalize(root) == normalize(mr) then Right(())
        else Left(s"ROOT-OUTSIDE-PARTITION: flat root '$root' must equal the machine root '$mr'")

  private def describe(l: RootLayer): String = l match
    case RootLayer.Account(_, sub, root) => s"account('$sub' @ $root)"
    case RootLayer.Unauthenticated(_, root) => s"unauthenticated(@ $root)"
    case RootLayer.Flat(_, root) => s"flat(@ $root)"

  /** 进程级快照上的 I1（启动面直接调用，避免调用点各自取档）。 */
  def assertCurrentEffectiveRoot(): Either[String, Unit] =
    assertEffectiveRoot(PathUtil.machineRoot, RootLadder.current)

end IsolationGuards
