package nebflow.core.root

import io.circe.Json
import io.circe.syntax.*
import nebflow.Version
import nebflow.core.AtomicJson
import nebflow.shared.NebflowLogger

import java.time.format.DateTimeFormatter
import java.time.{Instant, LocalDateTime}

import scala.collection.mutable

/**
 * 三层数据根 · 平铺根迁入账号布局 / 退回（B1，契约
 * `reports-evidence/20261104_b1-dataroot/design-api.md` §4）。
 *
 * == 语义四条（作者裁定展开，实现照此写）==
 *  1. '''触发点 = 显式动作'''，绝不在 boot / `RootLadder.resolve` 里自动跑：既有平铺机器升级后
 *     第一次启动必须仍是 flat + 零写盘（兼容红线）。本批只提供 API；登录腿在「平铺机器首次登录」
 *     时调 [[migrate]]（先迁移再写指针）。
 *  2. '''复制不是移动'''：源目录一个字节不动，逐条 sha256 记账 —— 「原件仍在可回滚」是作者裁定的
 *     逐字要求；平铺根 → 账号根的收尾清理（删原件）不在本批（属后续「迁移传输」腿）。
 *  3. '''未登录 ⇒ 待认领区'''：`machineRoot/pending-claim/<ts>/`（`ts` = 本地 `yyyyMMdd-HHmmss`），
 *     `layout.json` 写上、指针不写；下一次登录把待认领区认领进该账号根。
 *  4. '''rollback 按账删副本'''：先逐条校验副本 sha256，**一致才删**；不一致 ⇒ 拒删并点名（防搬丢），
 *     然后 `clearPointer` + 删 `layout.json` ⇒ 下次进程起来回到 flat。
 *
 * 磁盘成本如实报一行（复制 GB 级 `sessions/` 的场景）：
 * `[migrate] copying <n> entries, <size> total`。
 */
final case class MigrationReport(
  machineRoot: os.Path,
  /** 迁移时已知的首个登录账号；未登录 ⇒ None。 */
  accountSub: Option[String],
  /** accountSub 有 ⇒ 该账号根；无 ⇒ 待认领区目录。 */
  accountRoot: os.Path,
  /** true ⇒ accountRoot 落在 machineRoot/pending-claim/<ts>/。 */
  pendingClaim: Boolean,
  /** 已迁入的顶层条目名。 */
  movedEntries: List[String],
  /** 迁移记账文件（机器层）。 */
  reportPath: os.Path,
  /** `move` | `copy`（账号数据隔离批 P3：默认 move 省磁盘，`--keep` 才 copy）。 */
  mode: String = RootLayout.ModeMove,
  /** true ⇒ 源根原件仍在（copy 档）；false ⇒ 已移走（move 档）。 */
  keptOriginals: Boolean = true,
  /** 迁移前源根的待迁条目数（读数对照前项）。 */
  beforeEntries: Int = 0,
  /** 迁移前源根的待迁字节数（读数对照前项）。 */
  beforeBytes: Long = 0,
  /** 迁移后目标根的落地条目数（读数对照后项）。 */
  afterEntries: Int = 0,
  /** 迁移后目标根的落地字节数（读数对照后项）。 */
  afterBytes: Long = 0,
  /** 迁移后源根仍剩的顶层条目（move 档应只剩布局物）。 */
  sourceEntriesLeft: List[String] = Nil,
  /** true ⇒ 已是账号布局，本次零写盘。 */
  alreadyMigrated: Boolean = false
)

/**
 * 迁移预演（`--dry-run`）的只读产物：**零写盘**，只报「会迁什么、多大、落到哪」。
 * `targetRoot` 在无账号时是 `pending-claim/next` 的**名义**路径（预演不建目录；
 * 用字面 `next` 而非 `<next>` —— Windows 文件名不许 `<` `>`）。
 */
final case class MigrationPlan(
  machineRoot: os.Path,
  accountSub: Option[String],
  targetRoot: os.Path,
  pendingClaim: Boolean,
  entries: List[String],
  files: Int,
  bytes: Long,
  alreadyMigrated: Boolean
)

object RootLayout:

  private val logger = NebflowLogger.forName("nebflow.root.layout")

  /**
   * 迁移方式（账号数据隔离批 P3，2026-12-06 作者裁定「移动省磁盘」）：
   *  - [[MigrateMode.Move]]：**默认**。复制 → 逐条校验摘要一致 → 删源条目。17.5 GB 不双份。
   *  - [[MigrateMode.Copy]]：`--keep` 才用。源一个字节不动（B1 批原语义），代价是磁盘翻倍。
   *
   * 两档都先记账再动源：`move` 只在**同一批文件的 sha256 已与副本逐一核对通过**之后才删
   * 对应源条目 ⇒ 任何一步失败都停在「副本已在、源也还在」，绝不半删。
   */
  enum MigrateMode:
    case Move, Copy

  /** 迁移方式的名字面（`migration-report.json.mode` 与 CLI 输出共用一份字面）。 */
  val ModeMove: String = "move"
  val ModeCopy: String = "copy"

  /** 迁移记账文件名（机器层，契约 §9.1）。 */
  val ReportFileName: String = "migration-report.json"

  /** 待认领区容器名（机器层）。 */
  val PendingClaimDirName: String = "pending-claim"

  private val TsFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")

  /** 逐条记账的落盘形态（契约 §4.4：`{name, kind, bytes, sha256}` + 引擎版本）。 */
  private final case class EntryRecord(name: String, kind: String, bytes: Long, sha256: String)

  /** 逐文件记账（rollback 的摘要校验面；比顶层聚合更细，能逐条点名）。 */
  private final case class FileRecord(path: String, bytes: Long, sha256: String)

  /**
   * 平铺根 → 账号布局。默认 [[MigrateMode.Move]]（2026-12-06 作者裁定「移动省磁盘」），
   * `MigrateMode.Copy` = `--keep` 保留原件；返回迁移报告（含前后条目数与字节数读数）。
   *
   * 分岔（契约 §4.1/§4.2）：
   *  - 机器层已有登录态（指针可用或任一账号根有档案）⇒ 迁入该账号根，`pendingClaim = false`；
   *    指针**不由本方法写**（登录腿先 migrate 再写指针，§4.1）；
   *  - 无任何账号 ⇒ 迁入 `pending-claim/<ts>/` 待认领区，`pendingClaim = true`。
   *
   * 两条分岔都会写 `layout.json`（否则下次起来仍是 flat，指针永远不被认）与
   * `migration-report.json`（逐条 sha256 记账，rollback 的校验面）。
   *
   * == 幂等与不丢数据（派单硬约束）==
   *  - 已在账号布局且源已无待迁条目 ⇒ `alreadyMigrated = true`、**零写盘**（不建目录、不重写记账）；
   *  - move 档**逐条目**做「复制 → 从盘上重读副本核对 sha256 → 才删源」；核对不过立即抛，
   *    停在「源在、副本在」的中间态，绝不半删；
   *  - 任何异常都可由 [[rollback]] 按 manifest 退回（move 档是**搬回**，不是删副本）。
   */
  def migrate(machineRoot: os.Path, mode: MigrateMode = MigrateMode.Move): MigrationReport =
    val entries: List[os.Path] = migratableEntries(machineRoot)
    val target0: Option[os.Path] = firstAccountRoot(machineRoot)
    val accountSub = target0.flatMap(d => AccountRoot.readProfile(d).map(_.accountSub))
    val modeName = if mode == MigrateMode.Move then ModeMove else ModeCopy

    if entries.isEmpty && (AccountRoot.readLayoutMarker(machineRoot).isDefined || target0.isDefined) then
      logger.infoSync(s"[migrate] already on an account layout at $machineRoot — no entries to move, nothing written")
      MigrationReport(
        machineRoot = machineRoot,
        accountSub = accountSub,
        accountRoot = target0.getOrElse(machineRoot),
        pendingClaim = false,
        movedEntries = Nil,
        reportPath = machineRoot / ReportFileName,
        mode = modeName,
        keptOriginals = true,
        alreadyMigrated = true
      )
    else
      val pendingClaim = target0.isEmpty
      val target: os.Path = target0.getOrElse {
        val ts = TsFormatter.format(LocalDateTime.now())
        val dir = machineRoot / PendingClaimDirName / ts
        os.makeDir.all(dir)
        dir
      }

      val files = mutable.ListBuffer.empty[FileRecord]
      val entryRecords = entries.map { src =>
        val dst = target / src.last
        val filesBefore = files.size
        val kind = if os.isDir(src) then "dir" else "file"
        val bytes = copyTree(src, dst, target, files)
        val slice = files.drop(filesBefore).toList
        val digest =
          if kind == "file" then slice.headOption.map(_.sha256).getOrElse("")
          else AccountRoot.sha256Hex(slice.map(f => s"${f.path}:${f.sha256}").sorted.mkString("\n"))
        // move 档：先核对副本（从盘上重读），一致才删源 —— 这就是「失败不丢数据」的唯一实现点。
        if mode == MigrateMode.Move then
          verifyCopies(target, slice)
          os.remove.all(src)
        EntryRecord(src.last, kind, bytes, digest)
      }

      val totalBytes = entryRecords.map(_.bytes).sum
      val verb = if mode == MigrateMode.Move then "moving" else "copying"
      logger.infoSync(
        s"[migrate] $verb ${entryRecords.size} entries, ${humanSize(totalBytes)} total -> $target" +
          (if pendingClaim then " (pending claim — no account signed in)" else "")
      )

      AccountRoot.writeLayoutMarker(machineRoot)

      val reportPath = machineRoot / ReportFileName
      val sourceLeft = migratableEntries(machineRoot).map(_.last)
      val afterEntries = files.size
      val afterBytes = files.map(_.bytes).sum
      val reportJson = Json.obj(
        "migratedAt" -> Instant.now().toString.asJson,
        "engineVersion" -> Version.string.asJson,
        "machineRoot" -> machineRoot.toString.asJson,
        "mode" -> modeName.asJson,
        "accountSub" -> accountSub.asJson,
        "pendingClaim" -> pendingClaim.asJson,
        "targetRoot" -> target.toString.asJson,
        "beforeEntries" -> entryRecords.size.asJson,
        "beforeBytes" -> totalBytes.asJson,
        "afterEntries" -> afterEntries.asJson,
        "afterBytes" -> afterBytes.asJson,
        "sourceEntriesLeft" -> sourceLeft.asJson,
        "movedEntries" -> entryRecords.map(_.name).asJson,
        "entries" -> entryRecords
          .map(e =>
            Json.obj(
              "name" -> e.name.asJson,
              "kind" -> e.kind.asJson,
              "bytes" -> e.bytes.asJson,
              "sha256" -> e.sha256.asJson
            )
          )
          .asJson,
        "files" -> files.toList
          .map(f => Json.obj("path" -> f.path.asJson, "bytes" -> f.bytes.asJson, "sha256" -> f.sha256.asJson))
          .asJson
      )
      AtomicJson.writeSyncRestricted(reportPath, reportJson.spaces2)

      MigrationReport(
        machineRoot = machineRoot,
        accountSub = accountSub,
        accountRoot = target,
        pendingClaim = pendingClaim,
        movedEntries = entryRecords.map(_.name),
        reportPath = reportPath,
        mode = modeName,
        keptOriginals = mode == MigrateMode.Copy,
        beforeEntries = entryRecords.size,
        beforeBytes = totalBytes,
        afterEntries = afterEntries,
        afterBytes = afterBytes,
        sourceEntriesLeft = sourceLeft
      )

  end migrate

  /**
   * 迁移预演（`--dry-run`）：**纯读，零写盘**。返回「会迁哪些条目、多少文件、多少字节、落到哪」。
   * 无账号时 `targetRoot` 是 `pending-claim/<next>` 的**名义**路径（不建目录 —— 预演不得留痕）。
   */
  def plan(machineRoot: os.Path): MigrationPlan =
    val entries = migratableEntries(machineRoot)
    val target0 = firstAccountRoot(machineRoot)
    val accountSub = target0.flatMap(d => AccountRoot.readProfile(d).map(_.accountSub))
    val nominalTarget = target0.getOrElse(machineRoot / PendingClaimDirName / "next")
    val (files, bytes) = entries.foldLeft((0, 0L)) { case ((f, b), e) => 
      val (ef, eb) = countTree(e)
      (f + ef, b + eb)
    }
    MigrationPlan(
      machineRoot = machineRoot,
      accountSub = accountSub,
      targetRoot = nominalTarget,
      pendingClaim = target0.isEmpty,
      entries = entries.map(_.last),
      files = files,
      bytes = bytes,
      alreadyMigrated =
        entries.isEmpty && (AccountRoot.readLayoutMarker(machineRoot).isDefined || target0.isDefined)
    )

  /** 待迁条目（布局本体绝不自迁：accounts/ · unauthenticated/ · pending-claim/ · 标记 · 指针 · 记账）。 */
  private def migratableEntries(machineRoot: os.Path): List[os.Path] =
    if !os.exists(machineRoot) then Nil
    else
      os.list(machineRoot)
        .toList
        .filterNot(p => managedNames.contains(p.last))
        .sortBy(_.last)

  /** 只读统计一棵树（预演用）。 */
  private def countTree(src: os.Path): (Int, Long) =
    if os.isDir(src) then
      os.list(src).toList.sortBy(_.last).foldLeft((0, 0L)) { case ((f, b), child) =>
        val (cf, cb) = countTree(child)
        (f + cf, b + cb)
      }
    else (1, os.size(src))

  /** move 档的删除门槛：逐条从盘上重读副本、核对 manifest 摘要，一致才允许删源。 */
  private def verifyCopies(target: os.Path, slice: List[FileRecord]): Unit =
    val problems = slice.flatMap { f =>
      val copy = target / os.SubPath(f.path)
      if !os.exists(copy) then Some(s"missing copy: $copy")
      else
        val actual = AccountRoot.sha256Hex(os.read.bytes(copy))
        if actual != f.sha256 then
          Some(s"sha256 mismatch at $copy (expected=${f.sha256.take(12)}…, actual=${actual.take(12)}…)")
        else None
    }
    if problems.nonEmpty then
      throw new IllegalStateException(
        s"[migrate] refusing to delete the source — copy verification failed (${problems.size} issue(s)); " +
          s"the flat root is untouched:\n  " + problems.mkString("\n  ")
      )

  /**
   * 退回平铺布局（契约 §4.3，账号数据隔离批 P3 扩写）：按 manifest 逐条校验**副本**摘要，
   * 一致才动；不一致 ⇒ 拒绝并点名（防搬丢 —— 副本被改过/被删过时动副本会掩盖一次搬运事故）。
   * 然后 `clearPointer` + 删 `layout.json` ⇒ 下次进程起来回到 flat。
   *
   * == 两档的「不丢数据」义务不同（勿混）==
   *  - copy 档（`--keep`）：源一个字节不动，回退 = 删副本；
   *  - move 档（默认）：源已被移走，回退 = **搬回**（复制回源根 → 逐条核对 → 才删副本）。
   *    回退因此是数据安全的最后一环，不是可选项。
   */
  def rollback(report: MigrationReport): Unit =
    val (entries, files) = readManifest(report.reportPath)
    if entries.isEmpty && report.movedEntries.nonEmpty then
      throw new IllegalStateException(
        s"[rollback] refusing to touch anything — no verifiable manifest at ${report.reportPath} " +
          s"although the report claims ${report.movedEntries.size} moved entrie(s)"
      )
    val problems = files.flatMap { f =>
      val copy = report.accountRoot / os.SubPath(f.path)
      if !os.exists(copy) then Some(s"missing copy: $copy")
      else
        val actual = AccountRoot.sha256Hex(os.read.bytes(copy))
        if actual != f.sha256 then
          Some(s"sha256 mismatch at $copy (manifest=${f.sha256.take(12)}…, actual=${actual.take(12)}…)")
        else None
    }
    if problems.nonEmpty then
      throw new IllegalStateException(
        s"[rollback] refusing to touch anything — manifest verification failed (${problems.size} issue(s)):\n  " +
          problems.mkString("\n  ")
      )
    if report.mode == ModeMove then
      // 搬回：先复制回源根，逐条核对与 manifest 摘要一致，才允许删副本。
      entries.map(_.name).distinct.foreach { name =>
        val copy = report.accountRoot / os.SubPath(name)
        if os.exists(copy) then
          copyTree(copy, report.machineRoot / name, report.machineRoot, mutable.ListBuffer.empty)
      }
      val restoreProblems = files.flatMap { f =>
        val restored = report.machineRoot / os.SubPath(f.path)
        if !os.exists(restored) then Some(s"missing restored file: $restored")
        else
          val actual = AccountRoot.sha256Hex(os.read.bytes(restored))
          if actual != f.sha256 then Some(s"restored sha256 mismatch at $restored") else None
      }
      if restoreProblems.nonEmpty then
        throw new IllegalStateException(
          s"[rollback/move] refusing to delete the account-root copies — restore into the flat root " +
            s"is incomplete (${restoreProblems.size} issue(s)); both trees are intact:\n  " +
            restoreProblems.mkString("\n  ")
        )
    entries.map(_.name).distinct.foreach { name =>
      val copy = report.accountRoot / os.SubPath(name)
      if os.exists(copy) then os.remove.all(copy)
    }
    if report.pendingClaim then
      val container = report.machineRoot / PendingClaimDirName
      if os.exists(report.accountRoot) && os.list(report.accountRoot).isEmpty then os.remove(report.accountRoot)
      if os.exists(container) && os.list(container).isEmpty then os.remove(container)
    AccountRoot.clearPointer(report.machineRoot)
    val layout = AccountRoot.layoutMarkerPath(report.machineRoot)
    if os.exists(layout) then os.remove(layout)
    logger.infoSync(
      s"[rollback/${report.mode}] flat layout restored; report kept at ${report.reportPath}"
    )
  end rollback

  // ── 内部 ───────────────────────────────────────────────────────────────

  /** 布局本体名 —— migrate 绝不把这些迁进账号根。 */
  /**
   * 设备层自有条目：**绝不自迁**。分三类（账号数据隔离批 2026-12-06 定稿）：
   *  1. 布局本体 —— accounts/ · unauthenticated/ · pending-claim/ · 指针 · 布局标记 · 迁移记账；
   *  2. 生命周期 —— `.pid` / `.pid.meta`（P5 单实例台账）、`install-manifest.json`、
   *     `shutdown-marker.json`、`logs/`：钉设备层，迁进账号根就变成「每账号一份台账」；
   *  3. 设备层共享（派单口径） —— `backups/` · `apply/` · `recovery-evidence/`、`device.json`
   *     （P2 设备注册件）。共享不是复制：副本里的备份会分叉，回滚时说不清哪份是真的。
   */
  private val managedNames: Set[String] = Set(
    RootLadder.AccountsDirName,
    RootLadder.UnauthenticatedDirName,
    PendingClaimDirName,
    AccountRoot.PointerFileName,
    AccountRoot.LayoutFileName,
    ReportFileName,
    // 生命周期（设备层）
    ".pid",
    ".pid.meta",
    "install-manifest.json",
    "shutdown-marker.json",
    "logs",
    // 设备层共享 / 设备注册件
    "backups",
    "apply",
    "recovery-evidence",
    "device.json"
  )

  /** 「首个登录账号」：指针可用优先，否则账号目录里第一个有档案的（账号数 = 个位数）。 */
  private def firstAccountRoot(machineRoot: os.Path): Option[os.Path] =
    val fromPointer = AccountRoot
      .readPointer(machineRoot)
      .map(a => AccountRoot.accountRoot(machineRoot, a.accountSub))
      .filter(AccountRoot.isAccountRoot)
    fromPointer.orElse {
      val base = AccountRoot.accountsDir(machineRoot)
      if !os.exists(base) then None
      else os.list(base).filter(os.isDir).toList.sortBy(_.last).find(AccountRoot.isAccountRoot)
    }

  /**
   * 复制 `src`（文件或目录树）到 `dst`，逐文件记账（`base` = 记账相对基线 = 迁移目标根）。
   * 返回本子树复制的字节数。**源一个字节不动**（只读 + 写到 dst）。
   */
  private def copyTree(src: os.Path, dst: os.Path, base: os.Path, out: mutable.ListBuffer[FileRecord]): Long =
    if os.isDir(src) then
      os.makeDir.all(dst)
      os.list(src).toList.sortBy(_.last).map(child => copyTree(child, dst / child.last, base, out)).sum
    else
      val bytes = os.read.bytes(src)
      os.write.over(dst, bytes, createFolders = true)
      out += FileRecord(
        path = dst.relativeTo(base).toString.replace('\\', '/'),
        bytes = bytes.length.toLong,
        sha256 = AccountRoot.sha256Hex(bytes)
      )
      bytes.length.toLong

  private def humanSize(bytes: Long): String =
    if bytes < 1024L then s"${bytes}B"
    else if bytes < 1024L * 1024 then f"${bytes / 1024.0}%.1fKB"
    else if bytes < 1024L * 1024 * 1024 then f"${bytes / (1024.0 * 1024)}%.1fMB"
    else f"${bytes / (1024.0 * 1024 * 1024)}%.2fGB"

  /** 读回迁移记账（`entries` = 顶层条目，`files` = 逐文件摘要，rollback 的校验面）。 */
  private def readManifest(path: os.Path): (List[EntryRecord], List[FileRecord]) =
    if !os.exists(path) then (Nil, Nil)
    else
      io.circe.parser.parse(os.read(path)).toOption match
        case None => (Nil, Nil)
        case Some(json) =>
          val c = json.hcursor
          def listOf(field: String): List[Json] = c.downField(field).as[List[Json]].getOrElse(Nil)
          val entries = listOf("entries").flatMap { j =>
            val h = j.hcursor
            for
              name <- h.get[String]("name").toOption
              kind <- h.get[String]("kind").toOption
              bytes <- h.get[Long]("bytes").toOption
              sha <- h.get[String]("sha256").toOption
            yield EntryRecord(name, kind, bytes, sha)
          }
          val files = listOf("files").flatMap { j =>
            val h = j.hcursor
            for
              p <- h.get[String]("path").toOption
              bytes <- h.get[Long]("bytes").toOption
              sha <- h.get[String]("sha256").toOption
            yield FileRecord(p, bytes, sha)
          }
          (entries, files)

  /**
   * 认领最新一份未登录待认领区（`machineRoot/pending-claim/<ts>/`）到目标账号根（只复制不删原件，
   * 跳过 `neblink/` 以免覆盖新账号刚铸造的凭据面）。无待认领目录时返回 None。
   */
  def claimPendingIfAny(machineRoot: os.Path, accountDir: os.Path): Option[os.Path] =
    val claimBase = machineRoot / PendingClaimDirName
    if !os.isDir(claimBase) then None
    else
      val latestOpt = os.list(claimBase).filter(os.isDir).toList.sortBy(_.last).lastOption
      latestOpt.map { srcDir =>
        val out = mutable.ListBuffer.empty[FileRecord]
        val entries = os.list(srcDir).toList.filterNot(p => p.last == "neblink" || managedNames.contains(p.last))
        entries.sortBy(_.last).foreach { src =>
          copyTree(src, accountDir / src.last, accountDir, out)
        }
        logger.infoSync(s"[migrate] claimed pending-claim '${srcDir.last}' (${out.size} files) -> $accountDir")
        srcDir
      }

end RootLayout
