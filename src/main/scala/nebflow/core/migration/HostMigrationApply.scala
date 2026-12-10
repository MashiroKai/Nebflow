// scalafix:off DisableSyntax.return
package nebflow.core.migration

import io.circe.Json
import io.circe.parser.decode
import io.circe.syntax.*
import nebflow.core.migration.MigrationManifest.*
import nebflow.core.project.ProjectOrigin
import nebflow.core.root.{AccountRoot, RootLadder, RootLayer}
import nebflow.core.{AtomicJson, CredentialFileAcl, RecallEngine}
import nebflow.shared.NebflowLogger

import java.nio.file.{Files, StandardCopyOption}
import java.time.format.DateTimeFormatter
import java.time.{Instant, ZoneId}
import java.util.Arrays

import scala.collection.mutable.ListBuffer

/**
 * S3 (`stand apply`) 目标机解包落位引擎：
 *   1. 先解到临时目录并校验 `manifest.json` 与逐文件 SHA-256；
 *   2. 若包内含 `secrets.enc`，先校验口令并验证 GCM Tag（最多 3 次交互或 `--passphrase-file`），
 *      口令错或密文被篡改立即拒绝，目标 `dataRoot` 零写入；
 *   3. 在 staging 内对解密出的 `secrets/` 执行 `CredentialFileAcl.restrict` + `windowsTight`（Windows）/
 *      `0700`/`0600`（POSIX）权限收紧校验，不通过则清 staging、零写入；
 *   4. 冲突三模式：同 SHA-256 幂等跳过；异内容按 `Prompt`（交互询问，非交互拒绝）/ `Overwrite`（`--overwrite`）/
 *      `KeepExisting`（`--keep-existing` 严格拒绝）处理；
 *   5. 覆盖前逐个备份至 `<dataRoot>.bak-<时间戳>/`（保持相对路径），任意一步失败完整回滚；
 *   6. 绝不覆盖本机 `device.json` / `neblink/` / `auth.json` 等机器与运行时凭据。
 */
object HostMigrationApply:

  private val logger = NebflowLogger.forName("nebflow.migration.apply")

  enum ConflictMode:
    case Prompt
    case Overwrite
    case KeepExisting

  final case class ApplyOptions(
    bundlePath: os.Path,
    dryRun: Boolean = false,
    conflictMode: ConflictMode = ConflictMode.Prompt,
    rebindSelf: Boolean = false,
    targetDeviceId: Option[String] = None,
    rebuildRecallIndex: Boolean = true,
    passphraseProvider: Option[Int => Either[String, Array[Char]]] = None,
    maxPassphraseAttempts: Int = 3,
    conflictPromptConfirm: Option[(List[String], os.Path) => Boolean] = None,
    onBeforeFinishHook: () => Unit = () => (),
    skipPidCheck: Boolean = false
  )

  final case class LocalDataState(
    isEmpty: Boolean,
    summary: List[String]
  )

  final case class ApplyResult(
    dryRun: Boolean,
    createdCount: Int,
    overwrittenCount: Int,
    skippedIdempotentCount: Int,
    conflicts: List[String],
    backupDir: Option[os.Path],
    reboundProjects: List[String],
    secretsRestoredCount: Int,
    recallUpdated: Boolean
  )

  final case class VerifyFailure(
    code: String,
    message: String
  )

  final case class VerifyResult(
    sourceHostName: String,
    sourceAccountDir: Option[String],
    createdAt: Long,
    itemCount: Int,
    secretsCount: Int,
    willCreateCount: Int,
    conflicts: List[String],
    identicalSkipped: List[String],
    sessionStats: SessionStats
  )

  private final case class PendingFile(
    archivePath: String,
    stagedFile: os.Path,
    expectedSha256: String,
    isSecret: Boolean
  )

  /**
   * 控制台导入校验单点（不落位、不写目标根、不要求目标根停服）：
   * 校验归档与 manifest → 校验账号匹配 →（若有加密凭据）校验口令解密 →
   * 对比目标根计算冲突与将跳过的相同文件。
   */
  def inspectAndVerify(
    dataRoot: os.Path,
    bundlePath: os.Path,
    passphrase: Option[Array[Char]]
  ): Either[VerifyFailure, VerifyResult] =
    if !os.isFile(bundlePath) then Left(VerifyFailure("INVALID_BUNDLE", s"Migration bundle not found: $bundlePath"))
    else
      val stageDir = os.Path(Files.createTempDirectory("stand-verify-stage-"))
      try
        scala.util.Try(TarGzArchive.extractTo(bundlePath, stageDir)) match
          case scala.util.Failure(_) =>
            return Left(VerifyFailure("INVALID_BUNDLE", "该文件不是有效的 Stand 数据包格式（归档格式无效或已损坏）"))
          case scala.util.Success(_) => ()
        val manifestPath = stageDir / ManifestFileName
        if !os.isFile(manifestPath) then
          return Left(VerifyFailure("INVALID_BUNDLE", s"该文件不是有效的 Stand 数据包格式（缺少 $ManifestFileName）"))

        val manifest = decode[Manifest](os.read(manifestPath)) match
          case Right(m) => m
          case Left(e) =>
            return Left(
              VerifyFailure("INVALID_BUNDLE", s"该文件不是有效的 Stand 数据包格式（$ManifestFileName 解析失败：${e.getMessage}）")
            )

        if manifest.formatVersion != FormatVersion then
          return Left(
            VerifyFailure(
              "INVALID_BUNDLE",
              s"Unsupported formatVersion=${manifest.formatVersion} (expected $FormatVersion)"
            )
          )

        checkAccountMatch(dataRoot, manifest) match
          case Left((code, msg)) => return Left(VerifyFailure(code, msg))
          case Right(_) => ()

        val verificationErrors = ListBuffer.empty[String]
        val pendingFiles = ListBuffer.empty[PendingFile]
        manifest.items.foreach { item =>
          if isProtectedMachinePath(item.archivePath) then
            verificationErrors += s"Protected machine/runtime path forbidden in bundle: ${item.archivePath}"
          else
            val stagedFile = stageDir / os.RelPath(item.archivePath)
            if !os.isFile(stagedFile) then verificationErrors += s"Missing staged file: ${item.archivePath}"
            else
              val actualSha = sha256Hex(Files.readAllBytes(stagedFile.toNIO))
              if actualSha != item.sha256 then verificationErrors += s"Checksum mismatch for ${item.archivePath}"
              else if item.archivePath != SecretsBundleFileName then
                pendingFiles += PendingFile(item.archivePath, stagedFile, item.sha256, isSecret = false)
        }
        if verificationErrors.nonEmpty then
          return Left(
            VerifyFailure("INVALID_BUNDLE", s"Bundle verification failed: ${verificationErrors.mkString("; ")}")
          )

        var secretsCount = 0
        manifest.encryption.filter(_.secretsEncrypted) match
          case None => ()
          case Some(encMeta) =>
            val encPath = stageDir / SecretsBundleFileName
            if !os.isFile(encPath) then
              return Left(
                VerifyFailure(
                  "INVALID_BUNDLE",
                  s"Manifest declares encrypted secrets, but $SecretsBundleFileName is missing"
                )
              )
            val pass = passphrase match
              case Some(p) if p.nonEmpty => p
              case _ => return Left(VerifyFailure("PASSPHRASE_REQUIRED", "请输入导出时设置的保护口令"))
            val decStage = stageDir / "_decrypted_secrets"
            os.makeDir.all(decStage)
            val encBytes = Files.readAllBytes(encPath.toNIO)
            SecretsCrypto.decrypt(encBytes, pass, encMeta, decStage) match
              case Left(err) =>
                return Left(VerifyFailure("BAD_PASSPHRASE", s"保护口令不正确或凭据密文已损坏：$err"))
              case Right(entries) =>
                entries.foreach { rel =>
                  val outPath = decStage / os.RelPath(rel)
                  if os.isFile(outPath) then
                    val sha = sha256Hex(Files.readAllBytes(outPath.toNIO))
                    val isSec = rel.startsWith("secrets/") || rel.startsWith("lt-secrets/")
                    pendingFiles += PendingFile(rel, outPath, sha, isSecret = isSec)
                    if isSec then secretsCount += 1
                }

        val willCreate = ListBuffer.empty[String]
        val identicalSkipped = ListBuffer.empty[String]
        val conflicts = ListBuffer.empty[String]
        pendingFiles.foreach { pf =>
          val dest = dataRoot / os.RelPath(pf.archivePath)
          if os.exists(dest) then
            if os.isDir(dest) then conflicts += s"${pf.archivePath} (target is a directory)"
            else
              val existingSha = sha256Hex(Files.readAllBytes(dest.toNIO))
              if existingSha == pf.expectedSha256 then identicalSkipped += pf.archivePath
              else conflicts += pf.archivePath
          else willCreate += pf.archivePath
        }

        Right(
          VerifyResult(
            sourceHostName = manifest.sourceHostName,
            sourceAccountDir = manifest.sourceAccountDir,
            createdAt = manifest.createdAt,
            itemCount = manifest.items.size,
            secretsCount = secretsCount,
            willCreateCount = willCreate.size,
            conflicts = conflicts.toList,
            identicalSkipped = identicalSkipped.toList,
            sessionStats = manifest.sessionStats
          )
        )
      catch case e: Exception => Left(VerifyFailure("INVALID_BUNDLE", s"Bundle verification failed: ${e.getMessage}"))
      finally
        try os.remove.all(stageDir)
        catch case _: Throwable => ()

  def run(dataRoot: os.Path, opts: ApplyOptions): Either[String, ApplyResult] =
    if !os.isFile(opts.bundlePath) then Left(s"Data pack not found: ${opts.bundlePath}")
    else if !opts.dryRun && !opts.skipPidCheck then
      checkTargetNotRunning(dataRoot) match
        case Left(err) => Left(err)
        case Right(_) => runAfterPidCheck(dataRoot, opts)
    else runAfterPidCheck(dataRoot, opts)

  private def runAfterPidCheck(dataRoot: os.Path, opts: ApplyOptions): Either[String, ApplyResult] =
    val stageDir = os.Path(Files.createTempDirectory("stand-apply-stage-"))
    try
      // 1. Extract to temp staging dir
      scala.util.Try(TarGzArchive.extractTo(opts.bundlePath, stageDir)) match
        case scala.util.Failure(_) =>
          return Left("该文件不是有效的 Stand 数据包格式（归档格式无效或已损坏）")
        case scala.util.Success(_) => ()

      // 2. Parse and validate manifest.json
      val manifestPath = stageDir / ManifestFileName
      if !os.isFile(manifestPath) then return Left(s"Invalid migration bundle: missing $ManifestFileName")

      val manifest = decode[Manifest](os.read(manifestPath)) match
        case Right(m) => m
        case Left(e) => return Left(s"Invalid $ManifestFileName: ${e.getMessage}")

      if manifest.formatVersion != FormatVersion then
        return Left(s"Unsupported migration bundle formatVersion=${manifest.formatVersion} (expected $FormatVersion)")

      // 2b. Account consistency check
      checkAccountMatch(dataRoot, manifest) match
        case Left((_, msg)) => return Left(msg)
        case Right(_) => ()

      // 3. Verify SHA-256 of every staged item before touching dataRoot
      val verificationErrors = ListBuffer.empty[String]
      val pendingFiles = ListBuffer.empty[PendingFile]

      manifest.items.foreach { item =>
        if isProtectedMachinePath(item.archivePath) then
          verificationErrors += s"Protected machine/runtime path forbidden in bundle: ${item.archivePath}"
        else
          val stagedFile = stageDir / os.RelPath(item.archivePath)
          if !os.isFile(stagedFile) then verificationErrors += s"Missing staged file: ${item.archivePath}"
          else
            val actualSha = sha256Hex(Files.readAllBytes(stagedFile.toNIO))
            if actualSha != item.sha256 then
              verificationErrors += s"Checksum mismatch for ${item.archivePath}: expected ${item.sha256}, got $actualSha"
            else if item.archivePath != SecretsBundleFileName then
              pendingFiles += PendingFile(item.archivePath, stagedFile, item.sha256, isSecret = false)
      }
      if verificationErrors.nonEmpty then
        return Left(s"Bundle verification failed:\n  - ${verificationErrors.mkString("\n  - ")}")

      // 4. Decrypt secrets.enc & enforce ACL in staging BEFORE touching dataRoot
      var secretsRestoredCount = 0
      manifest.encryption.filter(_.secretsEncrypted) match
        case None => ()
        case Some(encMeta) =>
          val encPath = stageDir / SecretsBundleFileName
          if !os.isFile(encPath) then
            return Left(s"Manifest declares encrypted secrets, but $SecretsBundleFileName is missing")

          val encBytes = Files.readAllBytes(encPath.toNIO)
          val decStage = stageDir / "_decrypted_secrets"
          os.makeDir.all(decStage)

          val decResult = decryptWithRetries(encBytes, encMeta, decStage, opts)
          val extractedSecrets = decResult match
            case Right(list) => list
            case Left(err) => return Left(err)

          // Tighten ACL inside staging before placement; fail-closed if ACL tightening fails
          tightenStagedSecretsAcl(decStage, extractedSecrets) match
            case Some(err) => return Left(err)
            case None => ()

          extractedSecrets.foreach { rel =>
            val sf = decStage / os.RelPath(rel)
            if os.isFile(sf) then
              val sha = sha256Hex(Files.readAllBytes(sf.toNIO))
              val isSec = rel.startsWith("secrets/") || rel.startsWith("lt-secrets/")
              pendingFiles += PendingFile(rel, sf, sha, isSecret = isSec)
              if isSec then secretsRestoredCount += 1
          }

      // 5. Inspect target dataRoot for idempotency and conflicts
      val toCreate = ListBuffer.empty[PendingFile]
      val toOverwrite = ListBuffer.empty[PendingFile]
      val skippedIdempotent = ListBuffer.empty[String]
      val conflicts = ListBuffer.empty[String]

      pendingFiles.foreach { pf =>
        val dest = dataRoot / os.RelPath(pf.archivePath)
        if os.exists(dest) then
          if os.isDir(dest) then conflicts += s"${pf.archivePath} (target is a directory)"
          else
            val existingSha = sha256Hex(Files.readAllBytes(dest.toNIO))
            if existingSha == pf.expectedSha256 then skippedIdempotent += pf.archivePath
            else conflicts += pf.archivePath
        else toCreate += pf
      }

      val ts = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneId.systemDefault()).format(Instant.now())
      val backupDir = dataRoot / os.up / s"${dataRoot.last}.bak-$ts"

      if conflicts.nonEmpty then
        opts.conflictMode match
          case ConflictMode.KeepExisting =>
            return Left(
              s"Apply aborted (--keep-existing) — ${conflicts.size} conflict(s) in $dataRoot:\n  - ${conflicts.mkString("\n  - ")}"
            )
          case ConflictMode.Prompt =>
            opts.conflictPromptConfirm match
              case Some(askFn) =>
                if !askFn(conflicts.toList, backupDir) then
                  return Left("Apply cancelled by user due to conflicts (target data root untouched)")
                else conflicts.foreach(c => pendingFiles.find(_.archivePath == c).foreach(toOverwrite += _))
              case None =>
                return Left(
                  s"Apply aborted (non-interactive mode with conflicts; pass --overwrite or --keep-existing):\n  - ${conflicts.mkString("\n  - ")}"
                )
          case ConflictMode.Overwrite =>
            conflicts.foreach(c => pendingFiles.find(_.archivePath == c).foreach(toOverwrite += _))

      if opts.dryRun then
        return Right(
          ApplyResult(
            dryRun = true,
            createdCount = toCreate.size,
            overwrittenCount = toOverwrite.size,
            skippedIdempotentCount = skippedIdempotent.size,
            conflicts = conflicts.toList,
            backupDir = if toOverwrite.nonEmpty then Some(backupDir) else None,
            reboundProjects = Nil,
            secretsRestoredCount = secretsRestoredCount,
            recallUpdated = false
          )
        )

      // 6. Atomic placement with backup to <dataRoot>.bak-<ts>/ and full rollback on failure
      os.makeDir.all(dataRoot)
      val createdFiles = ListBuffer.empty[os.Path]
      val backedUpFiles = ListBuffer.empty[(os.Path, os.Path)]
      val usedBackupDir = if toOverwrite.nonEmpty then Some(backupDir) else None

      try
        toOverwrite.foreach { pf =>
          val dest = dataRoot / os.RelPath(pf.archivePath)
          val backup = backupDir / os.RelPath(pf.archivePath)
          os.makeDir.all(backup / os.up)
          Files.copy(dest.toNIO, backup.toNIO, StandardCopyOption.REPLACE_EXISTING)
          backedUpFiles += ((dest, backup))
          Files.copy(pf.stagedFile.toNIO, dest.toNIO, StandardCopyOption.REPLACE_EXISTING)
          if pf.isSecret then tightenDestSecretAcl(dataRoot, dest)
        }

        toCreate.foreach { pf =>
          val dest = dataRoot / os.RelPath(pf.archivePath)
          os.makeDir.all(dest / os.up)
          Files.copy(pf.stagedFile.toNIO, dest.toNIO, StandardCopyOption.REPLACE_EXISTING)
          createdFiles += dest
          if pf.isSecret then tightenDestSecretAcl(dataRoot, dest)
        }

        val reboundProjects =
          if opts.rebindSelf then
            val targetId = opts.targetDeviceId.orElse(readDeviceIdReadOnly(dataRoot))
            targetId match
              case Some(tid) =>
                rebindAppliedProjects(dataRoot, manifest.sourceDeviceId, tid, createdFiles, backedUpFiles, backupDir)
              case None => Nil
          else Nil

        opts.onBeforeFinishHook()

        val recallUpdated =
          if opts.rebuildRecallIndex && os.isFile(dataRoot / "sessions" / "_index.json") then
            try
              RecallEngine.update(dataRoot, source = "apply", rebuild = false)
              true
            catch case _: Throwable => false
          else false

        Right(
          ApplyResult(
            dryRun = false,
            createdCount = toCreate.size,
            overwrittenCount = toOverwrite.size,
            skippedIdempotentCount = skippedIdempotent.size,
            conflicts = Nil,
            backupDir = usedBackupDir,
            reboundProjects = reboundProjects,
            secretsRestoredCount = secretsRestoredCount,
            recallUpdated = recallUpdated
          )
        )
      catch
        case e: Exception =>
          rollback(createdFiles.toList, backedUpFiles.toList)
          Left(s"Apply failed and rolled back cleanly: ${e.getMessage}")
    catch case e: Exception => Left(s"stand apply failed: ${e.getMessage}")
    finally
      try os.remove.all(stageDir)
      catch case _: Throwable => ()

  private def decryptWithRetries(
    encBytes: Array[Byte],
    meta: EncryptionMeta,
    decStage: os.Path,
    opts: ApplyOptions
  ): Either[String, List[String]] =
    opts.passphraseProvider match
      case None =>
        Left("Passphrase is required to decrypt secrets.enc (provide --passphrase-file or run interactively)")
      case Some(provider) =>
        val maxAttempts = opts.maxPassphraseAttempts.max(1)
        var attempt = 1
        var lastErr = "Decryption failed"
        while attempt <= maxAttempts do
          provider(attempt) match
            case Left(err) => return Left(err)
            case Right(passChars) =>
              try
                SecretsCrypto.decrypt(encBytes, passChars, meta, decStage) match
                  case Right(files) => return Right(files)
                  case Left(err) => lastErr = err
              finally Arrays.fill(passChars, '\u0000')
          attempt += 1
        Left(lastErr)

  private def tightenStagedSecretsAcl(decStage: os.Path, relPaths: List[String]): Option[String] =
    try
      val secretsDir = decStage / "secrets"
      if os.isDir(secretsDir) then CredentialFileAcl.restrictDirectory(secretsDir.toNIO)
      val askUserDir = secretsDir / ".askuser"
      if os.isDir(askUserDir) then CredentialFileAcl.restrictDirectory(askUserDir.toNIO)

      relPaths.filter(_.startsWith("secrets/")).collectFirst {
        case rel if {
              val p = decStage / os.RelPath(rel)
              if os.isFile(p) then
                CredentialFileAcl.restrict(p.toNIO)
                CredentialFileAcl.isWindows(CredentialFileAcl.currentOsName) && !CredentialFileAcl.windowsTight(p.toNIO)
              else false
            } =>
          s"Staged secret failed Windows ACL tightening check: $rel"
      }
    catch case e: Exception => Some(s"Failed to tighten ACL on staged secrets: ${e.getMessage}")

  private def tightenDestSecretAcl(dataRoot: os.Path, dest: os.Path): Unit =
    val secretsDir = dataRoot / "secrets"
    if os.isDir(secretsDir) then CredentialFileAcl.restrictDirectory(secretsDir.toNIO)
    val askUserDir = secretsDir / ".askuser"
    if os.isDir(askUserDir) then CredentialFileAcl.restrictDirectory(askUserDir.toNIO)
    CredentialFileAcl.restrict(dest.toNIO)

  final case class ReclaimCandidate(
    name: String,
    workspace: String,
    currentDevice: String,
    currentOriginDevice: Option[String],
    targetDevice: String
  )

  final case class ReclaimSkipped(
    name: String,
    workspace: String,
    currentDevice: String,
    originDevice: Option[String],
    reason: String
  )

  final case class ReclaimPreview(
    targetDeviceId: String,
    willReclaim: List[ReclaimCandidate],
    protectedSkipped: List[ReclaimSkipped]
  )

  final case class ReclaimResult(
    reclaimed: List[ReclaimCandidate],
    skipped: List[ReclaimSkipped],
    backupId: Option[String],
    backupDir: Option[os.Path]
  )

  final case class UndoReclaimResult(
    backupId: String,
    restored: List[String]
  )

  private val ReclaimBackupTimeFmt =
    DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS").withZone(ZoneId.systemDefault())

  /**
   * 预览将要认领的本机项目清单（只读，零写入）：
   *   - 远端 `origin`（非 self 且非本机 `targetDeviceId`）永不改写，列入 `protectedSkipped`（reason="remote_origin"）；
   *   - `device != targetDeviceId` 且工作区目录在本机存在 ⇒ 列入 `willReclaim`；
   *   - `device != targetDeviceId` 但工作区目录在本机不存在 ⇒ 列入 `protectedSkipped`（reason="workspace_not_found"）。
   */
  def previewReclaimLocalProjects(
    dataRoot: os.Path,
    targetDeviceId: String,
    projectNames: Option[Set[String]] = None
  ): Either[String, ReclaimPreview] =
    val trimmedTarget = targetDeviceId.trim
    val projectsDir = dataRoot / "projects"
    if trimmedTarget.isEmpty then Left("Target selfDeviceId is empty")
    else if !os.isDir(projectsDir) then Right(ReclaimPreview(trimmedTarget, Nil, Nil))
    else
      val willReclaim = ListBuffer.empty[ReclaimCandidate]
      val skipped = ListBuffer.empty[ReclaimSkipped]
      os.list(projectsDir).sortBy(_.last).foreach { dir =>
        if os.isDir(dir) && projectNames.forall(_.contains(dir.last)) then
          val pj = dir / "project.json"
          if os.isFile(pj) then
            io.circe.parser.parse(os.read(pj)).toOption.foreach { json =>
              val cur = json.hcursor
              val wsOpt = cur.get[String]("workspace").toOption.map(_.trim).filter(_.nonEmpty)
              val curDev = cur.get[String]("device").toOption.map(_.trim).getOrElse("")
              val originDevOpt = cur.downField("origin").get[String]("device").toOption.map(_.trim).filter(_.nonEmpty)
              val hasRemoteOrigin = originDevOpt.exists { od =>
                !ProjectOrigin.isSelfLiteral(od) && !od.equalsIgnoreCase(trimmedTarget)
              }
              val wsExistsLocally = wsOpt.exists { ws =>
                try Files.isDirectory(java.nio.file.Path.of(ws))
                catch case _: Throwable => false
              }
              if hasRemoteOrigin then
                skipped += ReclaimSkipped(
                  name = dir.last,
                  workspace = wsOpt.getOrElse(""),
                  currentDevice = curDev,
                  originDevice = originDevOpt,
                  reason = "remote_origin"
                )
              else if !curDev.equalsIgnoreCase(trimmedTarget) then
                if wsExistsLocally then
                  willReclaim += ReclaimCandidate(
                    name = dir.last,
                    workspace = wsOpt.getOrElse(""),
                    currentDevice = curDev,
                    currentOriginDevice = originDevOpt,
                    targetDevice = trimmedTarget
                  )
                else
                  skipped += ReclaimSkipped(
                    name = dir.last,
                    workspace = wsOpt.getOrElse(""),
                    currentDevice = curDev,
                    originDevice = originDevOpt,
                    reason = "workspace_not_found"
                  )
            }
      }
      Right(ReclaimPreview(trimmedTarget, willReclaim.toList, skipped.toList))

  /**
   * 执行认领本机项目（带时间戳备份）：
   *   1. 先按 `previewReclaimLocalProjects` 过滤（远端 `origin` 永不改写）；
   *   2. 对每个将改写的 `project.json`，先原样备份到 `<dataRoot>/backups/reclaim/<backupId>/<project>/project.json`；
   *   3. 再将 `device` 更新为 `targetDeviceId` 并清除指向旧主机的 `origin`。
   */
  def executeReclaimLocalProjects(
    dataRoot: os.Path,
    targetDeviceId: String,
    projectNames: Option[Set[String]] = None,
    backupStamp: Option[String] = None
  ): Either[String, ReclaimResult] =
    previewReclaimLocalProjects(dataRoot, targetDeviceId, projectNames).map { preview =>
      preview.protectedSkipped.foreach { s =>
        if s.reason == "remote_origin" then
          logger.infoSync(
            s"[reclaim] skipped '${s.name}': explicit remote origin=${s.originDevice.getOrElse("")} (not overwritten)"
          )
      }
      if preview.willReclaim.isEmpty then ReclaimResult(Nil, preview.protectedSkipped, None, None)
      else
        val stamp = backupStamp
          .map(_.trim)
          .filter(_.nonEmpty)
          .getOrElse(ReclaimBackupTimeFmt.format(Instant.now()))
        val backupDir = dataRoot / "backups" / "reclaim" / stamp
        os.makeDir.all(backupDir)

        val reclaimed = ListBuffer.empty[ReclaimCandidate]
        preview.willReclaim.foreach { cand =>
          val pj = dataRoot / "projects" / cand.name / "project.json"
          if os.isFile(pj) then
            val bakProjDir = backupDir / cand.name
            os.makeDir.all(bakProjDir)
            Files.copy(pj.toNIO, (bakProjDir / "project.json").toNIO, StandardCopyOption.REPLACE_EXISTING)
            io.circe.parser.parse(os.read(pj)).toOption.foreach { json =>
              val updated = json
                .deepMerge(Json.obj("device" -> Json.fromString(cand.targetDevice)))
                .mapObject(_.remove("origin"))
              AtomicJson.writeSync(pj, updated.noSpaces)
              reclaimed += cand
            }
        }
        val manifest = Json.obj(
          "backupId" -> stamp.asJson,
          "createdAt" -> Instant.now().toString.asJson,
          "targetDeviceId" -> preview.targetDeviceId.asJson,
          "projects" -> reclaimed.toList.map(_.name).asJson
        )
        AtomicJson.writeSync(backupDir / "manifest.json", manifest.spaces2)
        ReclaimResult(reclaimed.toList, preview.protectedSkipped, Some(stamp), Some(backupDir))
    }

  /** 按备份批次还原 `project.json`（撤销认领）。 */
  def undoReclaimLocalProjects(
    dataRoot: os.Path,
    backupId: String
  ): Either[String, UndoReclaimResult] =
    val cleanId = Option(backupId).getOrElse("").trim
    if cleanId.isEmpty || !cleanId.matches("[A-Za-z0-9._-]+") then Left("Invalid backupId")
    else
      val backupDir = dataRoot / "backups" / "reclaim" / cleanId
      if !os.isDir(backupDir) then Left(s"Backup not found: $cleanId")
      else
        val restored = ListBuffer.empty[String]
        os.list(backupDir).sortBy(_.last).foreach { entry =>
          if os.isDir(entry) then
            val bakPj = entry / "project.json"
            val targetDir = dataRoot / "projects" / entry.last
            if os.isFile(bakPj) && os.isDir(targetDir) then
              val raw = os.read(bakPj)
              AtomicJson.writeSync(targetDir / "project.json", raw)
              restored += entry.last
        }
        if restored.isEmpty then Left(s"No backed-up projects found in $cleanId")
        else Right(UndoReclaimResult(cleanId, restored.toList))

  /**
   * 身份变更后认领本机项目（S3 恢复路径单点）：
   * 校验目标项目的工作区目录在本机真实存在后，将 `project.json` 的 `device` 更新为 `targetDeviceId`，
   * 并清除指向旧主机的 `origin`。
   */
  def reclaimLocalProjects(
    dataRoot: os.Path,
    targetDeviceId: String,
    projectNames: Option[Set[String]] = None
  ): Either[String, List[String]] =
    executeReclaimLocalProjects(dataRoot, targetDeviceId, projectNames).map(_.reclaimed.map(_.name))

  private def rebindAppliedProjects(
    dataRoot: os.Path,
    sourceDeviceId: Option[String],
    targetDeviceId: String,
    createdFiles: ListBuffer[os.Path],
    backedUpFiles: ListBuffer[(os.Path, os.Path)],
    backupDir: os.Path
  ): List[String] =
    val projectsDir = dataRoot / "projects"
    if !os.isDir(projectsDir) then Nil
    else
      val rebound = ListBuffer.empty[String]
      os.list(projectsDir).sortBy(_.last).foreach { dir =>
        val pj = dir / "project.json"
        if os.isFile(pj) then
          io.circe.parser.parse(os.read(pj)).toOption.foreach { json =>
            val curDev = json.hcursor.get[String]("device").toOption.map(_.trim).getOrElse("")
            val originDevOpt =
              json.hcursor.downField("origin").get[String]("device").toOption.map(_.trim).filter(_.nonEmpty)
            val hasThirdPartyOrigin = originDevOpt.exists { od =>
              !ProjectOrigin.isSelfLiteral(od) &&
              !sourceDeviceId.exists(_.equalsIgnoreCase(od)) &&
              !od.equalsIgnoreCase(targetDeviceId)
            }
            val matchesSource =
              ProjectOrigin.isSelfLiteral(curDev) || sourceDeviceId.exists(_.equalsIgnoreCase(curDev))
            if hasThirdPartyOrigin then
              logger.infoSync(
                s"[rebind] skipped '${dir.last}': explicit third-party origin=${originDevOpt.getOrElse("")} (not overwritten)"
              )
            else if matchesSource && !curDev.equalsIgnoreCase(targetDeviceId) then
              if !createdFiles.contains(pj) && !backedUpFiles.exists(_._1 == pj) then
                val backup = backupDir / "rebind-backup" / dir.last / "project.json"
                os.makeDir.all(backup / os.up)
                Files.copy(pj.toNIO, backup.toNIO, StandardCopyOption.REPLACE_EXISTING)
                backedUpFiles += ((pj, backup))
              val updated =
                json.deepMerge(Json.obj("device" -> Json.fromString(targetDeviceId))).mapObject(_.remove("origin"))
              AtomicJson.writeSync(pj, updated.noSpaces)
              rebound += dir.last
          }
      }
      rebound.toList

  private def rollback(createdFiles: List[os.Path], backedUpFiles: List[(os.Path, os.Path)]): Unit =
    createdFiles.foreach { p =>
      try if os.exists(p) then os.remove(p)
      catch case _: Throwable => ()
    }
    backedUpFiles.foreach { case (dest, backup) =>
      try
        if os.isFile(backup) then
          os.makeDir.all(dest / os.up)
          Files.copy(backup.toNIO, dest.toNIO, StandardCopyOption.REPLACE_EXISTING)
      catch case _: Throwable => ()
    }

  private def checkTargetNotRunning(dataRoot: os.Path): Either[String, Unit] =
    val pidFile = dataRoot / ".pid"
    if !os.isFile(pidFile) then Right(())
    else
      val pidOpt =
        try Some(os.read(pidFile).trim.toLong)
        catch case _: Exception => None
      pidOpt match
        case None => Right(())
        case Some(pid) =>
          val alive =
            try java.lang.ProcessHandle.of(pid).map(_.isAlive).orElse(false)
            catch case _: Throwable => true
          if alive then Left(s"检测到目标数据目录仍有 Stand 正在运行（PID=$pid），请先退出后再执行导入")
          else Right(())

  private[migration] def checkAccountMatch(dataRoot: os.Path, manifest: Manifest): Either[(String, String), Unit] =
    manifest.sourceAccountDir match
      case None => Right(())
      case Some(srcAcc) =>
        if AccountRoot.isAccountRoot(dataRoot) then
          val targetAcc = dataRoot.last
          if targetAcc == srcAcc then Right(())
          else Left(("ACCOUNT_MISMATCH", s"请先登录打包时的账号（包来源账号：$srcAcc，当前账号：$targetAcc）"))
        else
          RootLadder.resolve(dataRoot) match
            case RootLayer.Account(_, _, accDir) =>
              val targetAcc = accDir.last
              if targetAcc == srcAcc then Right(())
              else Left(("ACCOUNT_MISMATCH", s"请先登录打包时的账号（包来源账号：$srcAcc，当前账号：$targetAcc）"))
            case RootLayer.Unauthenticated(_, _) =>
              Left(("NOT_LOGGED_IN", "请先登录再导入"))
            case RootLayer.Flat(_, _) =>
              val machineRoot = RootLadder.machineRootOf(dataRoot)
              val isUnauthSubdir =
                dataRoot.last == RootLadder.UnauthenticatedDirName &&
                  AccountRoot.readLayoutMarker(dataRoot / os.up).isDefined &&
                  AccountRoot.readPointer(dataRoot / os.up).isEmpty
              val isAccountsV1Unauth =
                AccountRoot.readLayoutMarker(machineRoot).isDefined &&
                  AccountRoot.readPointer(machineRoot).isEmpty
              if isUnauthSubdir || isAccountsV1Unauth then Left(("NOT_LOGGED_IN", "请先登录再导入"))
              else Right(())

  private def readDeviceIdReadOnly(dataRoot: os.Path): Option[String] =
    val p = dataRoot / "device.json"
    if !os.isFile(p) then None
    else
      try
        io.circe.parser
          .parse(os.read(p))
          .toOption
          .flatMap(_.hcursor.get[String]("deviceId").toOption)
          .map(_.trim)
          .filter(_.nonEmpty)
      catch case _: Throwable => None

  private def isProtectedMachinePath(rel: String): Boolean =
    val norm = rel.replace('\\', '/').stripPrefix("./")
    val exactProtected = Set(
      "device.json",
      "neblink/device.json",
      "neblink/config.json",
      "auth.json",
      "daemons.json",
      ".pid",
      ".pid.meta",
      "layout.json",
      "active-account"
    )
    exactProtected.contains(norm) ||
    norm.startsWith("device-zone-lock/") ||
    norm.startsWith("portal-uplink-deadletter/") ||
    norm.startsWith("accounts/") ||
    norm.startsWith("pending-claim/")

  /** 检测本机 dataRoot 是否为「真·空数据」（仅空骨架或刚初始化的机器/运行时文件不算有数据）。 */
  def inspectLocalDataState(dataRoot: os.Path): LocalDataState =
    if !os.isDir(dataRoot) then LocalDataState(isEmpty = true, summary = Nil)
    else
      val summary = ListBuffer.empty[String]

      def countFilesInDir(sub: String, filterFn: os.Path => Boolean = _ => true): Int =
        val d = dataRoot / sub
        if !os.isDir(d) then 0
        else
          try os.walk(d).count(p => os.isFile(p) && !p.last.endsWith(".lock") && filterFn(p))
          catch case _: Throwable => 0

      val sessionFiles = countFilesInDir(
        "sessions",
        p =>
          if p.last == "index.json" then
            try
              val raw = os.read(p).trim
              raw.nonEmpty && raw != "[]" && raw != "{}" && raw != """{"sessions":[]}"""
            catch case _: Throwable => true
          else p.last.endsWith(".jsonl") || p.last.endsWith(".json")
      )
      if sessionFiles > 0 then summary += s"会话记录（$sessionFiles 项）"

      val projectItems =
        val pd = dataRoot / "projects"
        if !os.isDir(pd) then 0
        else
          try os.list(pd).count(p => os.isDir(p) || (os.isFile(p) && p.last.endsWith(".json")))
          catch case _: Throwable => 0
      if projectItems > 0 then summary += s"项目配置（$projectItems 项）"

      val taskFiles = countFilesInDir(
        "tasks",
        p =>
          if p.last == "tasks-v2.json" then
            try
              val raw = os.read(p).trim
              raw.nonEmpty && raw != "[]" && raw != "{}"
            catch case _: Throwable => true
          else true
      ) + countFilesInDir("scheduled-tasks") + countFilesInDir("event-tasks") + countFilesInDir("todos")
      if taskFiles > 0 then summary += s"任务记录（$taskFiles 项）"

      val memoryFiles = countFilesInDir("memories") + countFilesInDir("memory-db") + countFilesInDir("workspace-items")
      if memoryFiles > 0 then summary += s"记忆与知识库（$memoryFiles 项）"

      val agentFiles =
        countFilesInDir("delegates") + countFilesInDir("chains") + countFilesInDir("subagent-tasks") +
          countFilesInDir("bots") + countFilesInDir("agents")
      if agentFiles > 0 then summary += s"Bot / Agent 记录（$agentFiles 项）"

      val secretFiles = countFilesInDir("secrets", p => !p.toString.replace('\\', '/').contains("/.otp/"))
      if secretFiles > 0 then summary += s"凭据记录（$secretFiles 项）"

      val skillAndMediaFiles = countFilesInDir("skills") + countFilesInDir("ask") + countFilesInDir("uploads")
      if skillAndMediaFiles > 0 then summary += s"技能与附件（$skillAndMediaFiles 项）"

      val hasUserConfig = List("stand.json", "nebflow.json").exists { name =>
        val cfgPath = dataRoot / name
        if !os.isFile(cfgPath) then false
        else
          try
            io.circe.parser.parse(os.read(cfgPath)).toOption.exists { j =>
              val c = j.hcursor
              val hasProviders = c.downField("llm").downField("providers").as[Map[String, Json]].exists(_.nonEmpty)
              val hasBots = c.downField("bots").as[Map[String, Json]].exists(_.nonEmpty) ||
                c.downField("bots").as[List[Json]].exists(_.nonEmpty)
              val hasMcp = c.downField("mcpServers").as[Map[String, Json]].exists(_.nonEmpty)
              hasProviders || hasBots || hasMcp
            }
          catch case _: Throwable => false
      }
      if hasUserConfig then summary += "本地服务与模型配置"

      LocalDataState(isEmpty = summary.isEmpty, summary = summary.toList)

  /** 完整备份当前本地数据至独立带时间戳的安全目录，并在返回前校验备份完整性。 */
  def backupLocalData(dataRoot: os.Path): Either[String, os.Path] =
    if !os.isDir(dataRoot) then Left(s"数据目录不存在: $dataRoot")
    else
      val ts = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneId.systemDefault()).format(Instant.now())
      var candidate = dataRoot / os.up / s"${dataRoot.last}.bak-$ts"
      var idx = 1
      while os.exists(candidate) do
        candidate = dataRoot / os.up / s"${dataRoot.last}.bak-$ts-$idx"
        idx += 1

      val skipTopDirs = Set("backups", "logs", "tmp", "cache")
      val skipExactFiles = Set(".pid", ".pid.meta", "INSTANCE.lock")

      try
        os.makeDir.all(candidate)
        os.walk(dataRoot).foreach { src =>
          if os.isFile(src) then
            val rel = src.relativeTo(dataRoot)
            val top = rel.segments.headOption.getOrElse("")
            val isSkipped =
              skipTopDirs.contains(top) ||
                skipExactFiles.contains(src.last) ||
                src.last.endsWith(".lock")
            if !isSkipped then
              val dst = candidate / rel
              os.makeDir.all(dst / os.up)
              Files.copy(src.toNIO, dst.toNIO, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES)
              if !os.isFile(dst) || os.size(dst) != os.size(src) then
                throw new IllegalStateException(s"Backup verification failed for $rel")
        }
        if !os.isDir(candidate) then Left("备份目录创建失败")
        else Right(candidate)
      catch
        case e: Throwable =>
          Left(s"本地数据备份失败（已中止导入，原数据未受影响）：${e.getMessage}")

end HostMigrationApply
