package nebflow.core.migration

import io.circe.Json
import io.circe.parser.decode
import nebflow.core.AtomicJson
import nebflow.core.RecallEngine
import nebflow.core.migration.MigrationManifest.*
import nebflow.core.project.ProjectOrigin
import java.nio.file.{Files, StandardCopyOption}
import scala.collection.mutable.ListBuffer

/**
 * S3 (`stand apply`) 目标机解包落位引擎：
 *   1. 先解到临时目录并校验 `manifest.json` 与逐文件 SHA-256；
 *   2. 幂等（同 SHA-256 自动跳过）；冲突逐条上报，未传 `--overwrite` 绝不覆盖；
 *   3. 落位前备份被覆盖文件，任何一步失败即完整回滚，目标 `dataRoot` 保持原样；
 *   4. 绝不覆盖目标机 `device.json` / `secrets/`；
 *   5. 按 S1 口径处理项目设备归属（支持 `--rebind-self` 认领本机项目），并刷新 `memory-db` 索引使会话立即可检索。
 */
object HostMigrationApply:

  final case class ApplyOptions(
    bundlePath: os.Path,
    dryRun: Boolean = false,
    overwrite: Boolean = false,
    rebindSelf: Boolean = false,
    targetDeviceId: Option[String] = None,
    rebuildRecallIndex: Boolean = true,
    onBeforeFinishHook: () => Unit = () => ()
  )

  final case class ApplyResult(
    dryRun: Boolean,
    createdCount: Int,
    overwrittenCount: Int,
    skippedIdempotentCount: Int,
    conflicts: List[String],
    reboundProjects: List[String],
    secretsToReenter: List[SecretMetaEntry],
    recallUpdated: Boolean
  )

  def run(dataRoot: os.Path, opts: ApplyOptions): Either[String, ApplyResult] =
    if !os.isFile(opts.bundlePath) then
      Left(s"Migration bundle not found: ${opts.bundlePath}")
    else
      val stageDir = os.Path(Files.createTempDirectory("stand-apply-stage-"))
      val rollbackDir = os.Path(Files.createTempDirectory("stand-apply-rollback-"))
      try
        // 1. Extract to temp staging dir
        TarGzArchive.extractTo(opts.bundlePath, stageDir)

        // 2. Parse and validate manifest.json
        val manifestPath = stageDir / ManifestFileName
        if !os.isFile(manifestPath) then
          return Left(s"Invalid migration bundle: missing $ManifestFileName")

        val manifest = decode[Manifest](os.read(manifestPath)) match
          case Right(m) => m
          case Left(e)  => return Left(s"Invalid $ManifestFileName: ${e.getMessage}")

        if manifest.formatVersion != FormatVersion then
          return Left(s"Unsupported migration bundle formatVersion=${manifest.formatVersion} (expected $FormatVersion)")

        // 3. Verify SHA-256 of every staged item before touching dataRoot
        val verificationErrors = ListBuffer.empty[String]
        manifest.items.foreach { item =>
          if isProtectedPath(item.archivePath) then
            verificationErrors += s"Protected path forbidden in bundle: ${item.archivePath}"
          else
            val stagedFile = stageDir / os.RelPath(item.archivePath)
            if !os.isFile(stagedFile) then
              verificationErrors += s"Missing staged file: ${item.archivePath}"
            else
              val actualSha = sha256Hex(Files.readAllBytes(stagedFile.toNIO))
              if actualSha != item.sha256 then
                verificationErrors += s"Checksum mismatch for ${item.archivePath}: expected ${item.sha256}, got $actualSha"
        }
        if verificationErrors.nonEmpty then
          return Left(s"Bundle verification failed:\n  - ${verificationErrors.mkString("\n  - ")}")

        // 4. Inspect target dataRoot for idempotency and conflicts
        val toCreate = ListBuffer.empty[ManifestItem]
        val toOverwrite = ListBuffer.empty[ManifestItem]
        val skippedIdempotent = ListBuffer.empty[String]
        val conflicts = ListBuffer.empty[String]

        manifest.items.foreach { item =>
          val dest = dataRoot / os.RelPath(item.archivePath)
          if os.exists(dest) then
            if os.isDir(dest) then conflicts += s"${item.archivePath} (target is a directory)"
            else
              val existingSha = sha256Hex(Files.readAllBytes(dest.toNIO))
              if existingSha == item.sha256 then skippedIdempotent += item.archivePath
              else if opts.overwrite then toOverwrite += item
              else conflicts += item.archivePath
          else toCreate += item
        }

        if conflicts.nonEmpty then
          return Left(
            s"Apply aborted — ${conflicts.size} conflict(s) in $dataRoot (re-run with --overwrite to replace):\n  - ${conflicts.mkString("\n  - ")}"
          )

        if opts.dryRun then
          return Right(
            ApplyResult(
              dryRun = true,
              createdCount = toCreate.size,
              overwrittenCount = toOverwrite.size,
              skippedIdempotentCount = skippedIdempotent.size,
              conflicts = Nil,
              reboundProjects = Nil,
              secretsToReenter = manifest.secretsMetadata,
              recallUpdated = false
            )
          )

        // 5. Atomic placement with full rollback on any failure
        os.makeDir.all(dataRoot)
        val createdFiles = ListBuffer.empty[os.Path]
        val backedUpFiles = ListBuffer.empty[(os.Path, os.Path)]

        try
          toOverwrite.foreach { item =>
            val src = stageDir / os.RelPath(item.archivePath)
            val dest = dataRoot / os.RelPath(item.archivePath)
            val backup = rollbackDir / os.RelPath(item.archivePath)
            os.makeDir.all(backup / os.up)
            Files.copy(dest.toNIO, backup.toNIO, StandardCopyOption.REPLACE_EXISTING)
            backedUpFiles += ((dest, backup))
            Files.copy(src.toNIO, dest.toNIO, StandardCopyOption.REPLACE_EXISTING)
          }

          toCreate.foreach { item =>
            val src = stageDir / os.RelPath(item.archivePath)
            val dest = dataRoot / os.RelPath(item.archivePath)
            os.makeDir.all(dest / os.up)
            Files.copy(src.toNIO, dest.toNIO, StandardCopyOption.REPLACE_EXISTING)
            createdFiles += dest
          }

          // Optional S1 rebind of source-host local projects to target selfDeviceId
          val reboundProjects =
            if opts.rebindSelf then
              val targetId = opts.targetDeviceId.orElse(readDeviceIdReadOnly(dataRoot))
              targetId match
                case Some(tid) => rebindAppliedProjects(dataRoot, manifest.sourceDeviceId, tid, createdFiles, backedUpFiles, rollbackDir)
                case None      => Nil
            else Nil

          // Test/failure-injection hook before finalizing
          opts.onBeforeFinishHook()

          // Refresh memory-db so applied sessions are immediately searchable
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
              reboundProjects = reboundProjects,
              secretsToReenter = manifest.secretsMetadata,
              recallUpdated = recallUpdated
            )
          )
        catch
          case e: Exception =>
            rollback(createdFiles.toList, backedUpFiles.toList)
            Left(s"Apply failed and rolled back cleanly: ${e.getMessage}")
      catch case e: Exception => Left(s"stand apply failed: ${e.getMessage}")
      finally
        try os.remove.all(stageDir) catch case _: Throwable => ()
        try os.remove.all(rollbackDir) catch case _: Throwable => ()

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
    val projectsDir = dataRoot / "projects"
    if targetDeviceId.trim.isEmpty then Left("Target selfDeviceId is empty")
    else if !os.isDir(projectsDir) then Right(Nil)
    else
      val reclaimed = ListBuffer.empty[String]
      os.list(projectsDir).sortBy(_.last).foreach { dir =>
        if os.isDir(dir) && projectNames.forall(_.contains(dir.last)) then
          val pj = dir / "project.json"
          if os.isFile(pj) then
            io.circe.parser.parse(os.read(pj)).toOption.foreach { json =>
              val cur = json.hcursor
              val wsOpt = cur.get[String]("workspace").toOption.map(_.trim).filter(_.nonEmpty)
              val curDev = cur.get[String]("device").toOption.map(_.trim).getOrElse("")
              val wsExistsLocally = wsOpt.exists { ws =>
                try Files.isDirectory(java.nio.file.Path.of(ws))
                catch case _: Throwable => false
              }
              if wsExistsLocally && !curDev.equalsIgnoreCase(targetDeviceId) then
                val updated = json
                  .deepMerge(Json.obj("device" -> Json.fromString(targetDeviceId)))
                  .mapObject(_.remove("origin"))
                AtomicJson.writeSync(pj, updated.noSpaces)
                reclaimed += dir.last
            }
      }
      Right(reclaimed.toList)

  private def rebindAppliedProjects(
    dataRoot: os.Path,
    sourceDeviceId: Option[String],
    targetDeviceId: String,
    createdFiles: ListBuffer[os.Path],
    backedUpFiles: ListBuffer[(os.Path, os.Path)],
    rollbackDir: os.Path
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
            val matchesSource =
              ProjectOrigin.isSelfLiteral(curDev) || sourceDeviceId.exists(_.equalsIgnoreCase(curDev))
            if matchesSource && !curDev.equalsIgnoreCase(targetDeviceId) then
              if !createdFiles.contains(pj) && !backedUpFiles.exists(_._1 == pj) then
                val backup = rollbackDir / "rebind-backup" / dir.last / "project.json"
                os.makeDir.all(backup / os.up)
                Files.copy(pj.toNIO, backup.toNIO, StandardCopyOption.REPLACE_EXISTING)
                backedUpFiles += ((pj, backup))
              val updated = json.deepMerge(Json.obj("device" -> Json.fromString(targetDeviceId))).mapObject(_.remove("origin"))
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

  private def readDeviceIdReadOnly(dataRoot: os.Path): Option[String] =
    val p = dataRoot / "device.json"
    if !os.isFile(p) then None
    else
      try
        io.circe.parser.parse(os.read(p)).toOption
          .flatMap(_.hcursor.get[String]("deviceId").toOption)
          .map(_.trim)
          .filter(_.nonEmpty)
      catch case _: Throwable => None

  private def isProtectedPath(rel: String): Boolean =
    val norm = rel.replace('\\', '/').stripPrefix("./")
    norm == "device.json" || norm == "secrets" || norm.startsWith("secrets/")

end HostMigrationApply
