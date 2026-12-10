package nebflow.core.root

import io.circe.generic.semiauto.*
import io.circe.parser.decode
import io.circe.syntax.*
import io.circe.{Codec, Decoder, Encoder}
import nebflow.core.AtomicJson
import nebflow.shared.NebflowLogger

/**
 * 首次登录切根与崩溃回滚状态机（步骤 1）。
 *
 * 两条轨道：
 *  - 轨道 1（`RootLayer.Unauthenticated`）：有 `layout.json` 无 `active-account` 指针时，
 *    允许显式登录建账号根、铸账号域 `deviceId`、注册并落盘凭据至目标账号根，**最后**写指针。
 *  - 轨道 2（`RootLayer.Flat`）：仅当 `isEmptyDataRoot(machineRoot) == true`（全新空数据根）时
 *    直接晋升为账号层；若存在既有业务数据（老用户平铺根），绝不隐式迁移，保持只落凭据。
 *
 * 幂等键 = `AccountRoot.dirNameOf(accountSub)`；操作日志落在机器层
 * `cutover-journal-<dirName>.json`。任何阶段失败或进程崩溃均不写 `active-account` 指针，
 * 新根不被 `RootLadder.resolve` 认作权威，源根保持可用。
 */
object FirstLoginCutover:

  private val logger = NebflowLogger.forName("nebflow.core.root.cutover")

  enum Stage(val wire: String):
    case Prepared extends Stage("prepared")
    case IdentityMinted extends Stage("identity_minted")
    case RegisteredAndPersisted extends Stage("registered_and_persisted")
    case Committed extends Stage("committed")

  object Stage:

    given Codec[Stage] = Codec.from(
      Decoder.decodeString.emap {
        case "prepared" => Right(Stage.Prepared)
        case "identity_minted" => Right(Stage.IdentityMinted)
        case "registered_and_persisted" => Right(Stage.RegisteredAndPersisted)
        case "committed" => Right(Stage.Committed)
        case other => Left(s"unknown cutover stage: $other")
      },
      Encoder.encodeString.contramap(_.wire)
    )

  final case class Journal(
    idempotencyKey: String,
    accountSub: String,
    accountRoot: String,
    stage: Stage,
    createdNewAccountDir: Boolean,
    hadLayoutBefore: Boolean,
    updatedAt: String
  )

  object Journal:
    given Codec[Journal] = deriveCodec[Journal]

  def journalPath(machineRoot: os.Path, accountSub: String): os.Path =
    machineRoot / s"cutover-journal-${AccountRoot.dirNameOf(accountSub)}.json"

  def readJournal(machineRoot: os.Path, accountSub: String): Option[Journal] =
    val p = journalPath(machineRoot, accountSub)
    if !os.isFile(p) then None
    else decode[Journal](os.read(p)).toOption

  private def writeJournal(machineRoot: os.Path, j: Journal): Unit =
    AtomicJson.writeSync(journalPath(machineRoot, j.accountSub), j.asJson.spaces2)

  private def deleteJournal(machineRoot: os.Path, accountSub: String): Unit =
    val p = journalPath(machineRoot, accountSub)
    if os.exists(p) then os.remove.all(p)

  /**
   * 判别平铺机器根是否为「空数据根」（全新安装）：
   * 机器根下不存在既有业务数据（`projects/`、`sessions/`、`secrets/`、`memory/` 非空或
   * `tasks-v2.json` 存在）且不存在已登录凭据（`neblink/device.json` 或含 `deviceToken` 的
   * `neblink/config.json`）。仅启动期铸造的 `device.json` 或无 token 的 `neblink/config.json`
   * 不影响空数据根判定。
   */
  def isEmptyDataRoot(machineRoot: os.Path): Boolean =
    val hasCredential = os.exists(machineRoot / "neblink" / "device.json")
    val hasConfigToken =
      val cfg = machineRoot / "neblink" / "config.json"
      os.isFile(cfg) && scala.util
        .Try {
          io.circe.parser
            .parse(os.read(cfg))
            .toOption
            .flatMap(_.hcursor.downField("neblinkServer").downField("deviceToken").as[String].toOption)
            .exists(_.trim.nonEmpty)
        }
        .getOrElse(false)
    val hasTasks = os.exists(machineRoot / "tasks-v2.json")
    def nonEmptyDir(name: String): Boolean =
      val d = machineRoot / name
      os.isDir(d) && os.list(d).nonEmpty
    val hasBusinessDirs =
      List("projects", "sessions", "secrets", "memory", "db").exists(nonEmptyDir)
    !hasCredential && !hasConfigToken && !hasTasks && !hasBusinessDirs

  /** 是否属于首次登录需要执行切根状态机的场景（未登录层，或空数据根的平铺层）。 */
  def shouldCutover(layer: RootLayer): Boolean =
    layer match
      case RootLayer.Unauthenticated(_, _) => true
      case RootLayer.Flat(mr, _) => isEmptyDataRoot(mr)
      case RootLayer.Account(_, _, _) => false

  /**
   * 阶段 1（Prepared）：校验前置、按幂等键清理未提交残留、创建目标账号目录与 `profile.json`。
   * 不写 `layout.json`，不写 `active-account` 指针。
   */
  def prepare(
    machineRoot: os.Path,
    accountSub: String,
    email: String,
    switchedAt: String
  ): (Journal, os.Path) =
    val key = AccountRoot.dirNameOf(accountSub)
    // 幂等恢复：若上次同 sub 切根在未提交状态崩溃且未写入 active-account，先回滚清理半成品。
    readJournal(machineRoot, accountSub).foreach { prev =>
      if prev.stage != Stage.Committed && AccountRoot.readPointer(machineRoot).isEmpty then
        logger.infoSync(s"[cutover] cleaning uncommitted journal for key=$key stage=${prev.stage.wire}")
        rollback(machineRoot, prev)
    }
    val dir = AccountRoot.accountRoot(machineRoot, accountSub)
    val createdNew = !os.exists(dir)
    val hadLayout = AccountRoot.readLayoutMarker(machineRoot).isDefined
    val journal = Journal(
      idempotencyKey = key,
      accountSub = accountSub,
      accountRoot = dir.toString,
      stage = Stage.Prepared,
      createdNewAccountDir = createdNew,
      hadLayoutBefore = hadLayout,
      updatedAt = switchedAt
    )
    writeJournal(machineRoot, journal)
    try
      val ensured = AccountRoot.ensureAccountDir(machineRoot, accountSub)
      val existing = AccountRoot.readProfile(ensured)
      if !existing.exists(_.accountSub == accountSub) then
        AccountRoot.writeProfile(ensured, AccountProfile(accountSub, email, switchedAt, None))
      if createdNew then RootLayout.claimPendingIfAny(machineRoot, ensured)
      (journal, ensured)
    catch
      case e: Throwable =>
        rollback(machineRoot, journal)
        throw e

  /** 阶段 2（IdentityMinted）：标记账号域设备身份已就位。 */
  def markIdentityMinted(machineRoot: os.Path, journal: Journal, now: String): Journal =
    val next = journal.copy(stage = Stage.IdentityMinted, updatedAt = now)
    writeJournal(machineRoot, next)
    next

  /** 阶段 3（RegisteredAndPersisted）：标记服务端注册与凭据落盘已完成。 */
  def markRegisteredAndPersisted(machineRoot: os.Path, journal: Journal, now: String): Journal =
    val next = journal.copy(stage = Stage.RegisteredAndPersisted, updatedAt = now)
    writeJournal(machineRoot, next)
    next

  /**
   * 阶段 4（Committed）：写 `layout.json`（若此前不存在），**最后**写 `active-account` 指针并清理 journal。
   * 任何异常均回滚指针、本次新建的 `layout.json` 与未提交账号目录，保持源根可用。
   */
  def commit(
    machineRoot: os.Path,
    journal: Journal,
    acct: ActiveAccount,
    writePointer: (os.Path, ActiveAccount) => Unit = AccountRoot.writePointer
  ): os.Path =
    try
      if !journal.hadLayoutBefore then AccountRoot.writeLayoutMarker(machineRoot)
      writePointer(machineRoot, acct)
      deleteJournal(machineRoot, journal.accountSub)
      os.Path(journal.accountRoot)
    catch
      case e: Throwable =>
        rollback(machineRoot, journal)
        throw e

  /** 失败回退：清指针、若原无 `layout.json` 则删之、清理本次新建账号目录并删 journal。 */
  def rollback(machineRoot: os.Path, journal: Journal): Unit =
    scala.util.Try(AccountRoot.clearPointer(machineRoot))
    if !journal.hadLayoutBefore then
      val layoutFile = AccountRoot.layoutMarkerPath(machineRoot)
      if os.exists(layoutFile) then scala.util.Try(os.remove.all(layoutFile))
    if journal.createdNewAccountDir then
      val dir = os.Path(journal.accountRoot)
      if os.exists(dir) then scala.util.Try(os.remove.all(dir))
    deleteJournal(machineRoot, journal.accountSub)

end FirstLoginCutover
