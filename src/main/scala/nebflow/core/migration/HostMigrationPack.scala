package nebflow.core.migration

import io.circe.Json
import io.circe.parser.decode
import io.circe.syntax.*
import nebflow.core.migration.MigrationManifest.*
import nebflow.core.project.ProjectOrigin
import nebflow.core.root.AccountRoot
import nebflow.core.secrets.SecretsStore
import nebflow.shared.SessionMeta
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.sql.DriverManager
import java.util.Arrays

/**
 * S2 (`stand pack`) 核心打包引擎：
 *   - 对源 `dataRoot` 严格只读（不删不改）；
 *   - 会话过滤唯一调用 `SessionRetentionPolicy.classifySessionRetention`；
 *   - 凭据随包加密：`secrets/`（含 `.askuser/` 长期命名凭据，排除 `.otp/` 一次性验证码）+
 *     `secrets-meta.json` + `secrets-catalog.md` 整体以 PBKDF2WithHmacSHA256 (600,000 次) +
 *     AES-256-GCM 加密为 `secrets.enc`；
 *   - 强制排除设备身份与运行时凭据：`device.json`、`neblink/device.json`、`neblink/config.json`、
 *     `auth.json`、`daemons.json`、`.pid`、`.pid.meta`、`device-zone-lock/`、
 *     `portal-uplink-deadletter/`、`layout.json`、`active-account`、`accounts/`、`pending-claim/`；
 *   - 支持 `--dry-run` 预览与 `--all-sessions` 逃生开关；非交互无口令必败。
 */
object HostMigrationPack:

  final case class PackOptions(
    outputPath: os.Path,
    dryRun: Boolean = false,
    allSessions: Boolean = false,
    retentionDays: Int = SessionRetentionPolicy.DefaultRetentionDays,
    nowMs: Long = System.currentTimeMillis(),
    passphraseProvider: Option[() => Either[String, Array[Char]]] = None,
    kdfIterations: Int = SecretsCrypto.DefaultIterations
  )

  final case class CategorySummary(
    category: String,
    fileCount: Int,
    totalBytes: Long
  )

  final case class PackResult(
    dryRun: Boolean,
    outputPath: Option[os.Path],
    archiveBytes: Long,
    manifest: Manifest,
    categories: List[CategorySummary]
  )

  private final case class StagedFile(
    archivePath: String,
    category: String,
    sourcePath: os.Path,
    overrideBytes: Option[Array[Byte]] = None
  )

  def run(dataRoot: os.Path, opts: PackOptions): Either[String, PackResult] =
    if !os.exists(dataRoot) || !os.isDir(dataRoot) then
      Left(s"Data root does not exist or is not a directory: $dataRoot")
    else
      try
        val sourceDeviceId = readDeviceIdReadOnly(dataRoot)
        val sourceAccountDir =
          if AccountRoot.isAccountRoot(dataRoot) then Some(dataRoot.last) else None
        val sourceHostName =
          try java.net.InetAddress.getLocalHost.getHostName
          catch case _: Throwable => sys.env.getOrElse("COMPUTERNAME", sys.env.getOrElse("HOSTNAME", "unknown-host"))

        val (staged, sessionStats) = collectFiles(dataRoot, opts, sourceDeviceId)
        val secretStaged = collectSecretsFiles(dataRoot)
        val secretsMeta = readSecretsMetadataReadOnly(dataRoot)

        val entriesBuilder = List.newBuilder[TarGzArchive.ArchiveEntry]
        val itemsBuilder = List.newBuilder[ManifestItem]

        staged.foreach { sf =>
          val bytes = sf.overrideBytes.getOrElse(Files.readAllBytes(sf.sourcePath.toNIO))
          val sha = sha256Hex(bytes)
          val mtime =
            try Files.getLastModifiedTime(sf.sourcePath.toNIO).toMillis
            catch case _: Throwable => 0L
          itemsBuilder += ManifestItem(sf.archivePath, sf.category, bytes.length.toLong, sha)
          if !opts.dryRun then entriesBuilder += TarGzArchive.ArchiveEntry(sf.archivePath, bytes, mtime)
        }

        var encryptionMeta: Option[EncryptionMeta] = None
        if opts.dryRun then
          secretStaged.foreach { sf =>
            val bytes = Files.readAllBytes(sf.sourcePath.toNIO)
            itemsBuilder += ManifestItem(sf.archivePath, "secrets", bytes.length.toLong, sha256Hex(bytes))
          }
        else
          val passRes = opts.passphraseProvider match
            case Some(fn) => fn()
            case None     => Left("Passphrase is required for stand pack (provide --passphrase-file or run interactively)")
          val passChars = passRes match
            case Right(chars) => chars
            case Left(err)    => return Left(err)

          try
            val secretArchiveEntries = secretStaged.map { sf =>
              val bytes = Files.readAllBytes(sf.sourcePath.toNIO)
              val mtime =
                try Files.getLastModifiedTime(sf.sourcePath.toNIO).toMillis
                catch case _: Throwable => 0L
              TarGzArchive.ArchiveEntry(sf.archivePath, bytes, mtime)
            }
            SecretsCrypto.encrypt(secretArchiveEntries, passChars, opts.kdfIterations) match
              case Left(err) => return Left(err)
              case Right((encBytes, meta)) =>
                encryptionMeta = Some(meta)
                itemsBuilder += ManifestItem(SecretsBundleFileName, "secrets", encBytes.length.toLong, sha256Hex(encBytes))
                entriesBuilder += TarGzArchive.ArchiveEntry(SecretsBundleFileName, encBytes, opts.nowMs)
          finally Arrays.fill(passChars, '\u0000')

        val items = itemsBuilder.result()
        val manifest = Manifest(
          formatVersion = FormatVersion,
          createdAt = opts.nowMs,
          sourceDeviceId = sourceDeviceId,
          sourceHostName = sourceHostName,
          retentionDays = opts.retentionDays.max(1),
          allSessions = opts.allSessions,
          items = items,
          sessionStats = sessionStats,
          secretsMetadata = secretsMeta,
          encryption = encryptionMeta,
          sourceAccountDir = sourceAccountDir
        )

        val categories = items
          .groupBy(_.category)
          .toList
          .sortBy(_._1)
          .map { case (cat, catItems) =>
            CategorySummary(cat, catItems.size, catItems.map(_.sizeBytes).sum)
          }

        if opts.dryRun then
          Right(PackResult(dryRun = true, outputPath = None, archiveBytes = 0L, manifest = manifest, categories = categories))
        else
          val manifestBytes = manifest.asJson.spaces2.getBytes(StandardCharsets.UTF_8)
          val allEntries = TarGzArchive.ArchiveEntry(ManifestFileName, manifestBytes, opts.nowMs) :: entriesBuilder.result()
          TarGzArchive.write(opts.outputPath, allEntries)
          val archiveBytes = if os.exists(opts.outputPath) then os.size(opts.outputPath) else 0L
          Right(PackResult(dryRun = false, outputPath = Some(opts.outputPath), archiveBytes = archiveBytes, manifest = manifest, categories = categories))
      catch case e: Exception => Left(s"stand pack failed: ${e.getMessage}")

  private def readDeviceIdReadOnly(dataRoot: os.Path): Option[String] =
    val p = dataRoot / "device.json"
    if !os.isFile(p) then None
    else
      try
        val raw = os.read(p)
        io.circe.parser.parse(raw).toOption.flatMap(_.hcursor.get[String]("deviceId").toOption).map(_.trim).filter(_.nonEmpty)
      catch case _: Throwable => None

  private def readSecretsMetadataReadOnly(dataRoot: os.Path): List[SecretMetaEntry] =
    val secretsDir = dataRoot / "secrets"
    if !os.isDir(secretsDir) then Nil
    else
      try
        import cats.effect.unsafe.implicits.global
        SecretsStore(dataRoot).list().unsafeRunSync() match
          case Right(entries) => entries.map(e => SecretMetaEntry(e.name, e.purpose, e.updatedAt))
          case Left(_)        => Nil
      catch case _: Throwable => Nil

  /**
   * 收集随包加密的凭据文件：
   *   - `secrets/` 顶层常规文件（排除 `.tmp`、`rollback*`）
   *   - `secrets/.askuser/` 长期命名凭据（排除 `.tmp`）
   *   - 强制排除 `secrets/.otp/`（一次性验证码及 `.ttl.json`）
   *   - `<dataRoot>/secrets-meta.json` 与 `<dataRoot>/secrets-catalog.md`
   */
  private def collectSecretsFiles(dataRoot: os.Path): List[StagedFile] =
    val out = List.newBuilder[StagedFile]
    val secretsDir = dataRoot / "secrets"
    if os.isDir(secretsDir) then
      os.list(secretsDir).sortBy(_.last).foreach { p =>
        val name = p.last
        if os.isFile(p) && !name.startsWith(".") && !name.endsWith(".tmp") && !name.startsWith("rollback") then
          out += StagedFile(s"secrets/$name", "secrets", p)
      }
      val askUserDir = secretsDir / ".askuser"
      if os.isDir(askUserDir) then
        os.walk(askUserDir).filter(os.isFile).sortBy(_.toString).foreach { f =>
          if !f.last.endsWith(".tmp") && !f.last.startsWith(".") then
            val rel = f.relativeTo(askUserDir).segments.mkString("/")
            out += StagedFile(s"secrets/.askuser/$rel", "secrets", f)
        }
    addIfFile(dataRoot / "secrets-meta.json", "secrets", "secrets-meta.json", out)
    addIfFile(dataRoot / "secrets-catalog.md", "secrets", "secrets-catalog.md", out)
    out.result()

  private def collectFiles(
    dataRoot: os.Path,
    opts: PackOptions,
    sourceDeviceId: Option[String]
  ): (List[StagedFile], SessionStats) =
    val out = List.newBuilder[StagedFile]

    // 1. Projects (registrations + registration-dir .stand/docs vault + brain; solidify self/local -> sourceDeviceId)
    val projectsDir = dataRoot / "projects"
    if os.isDir(projectsDir) then
      os.list(projectsDir).sortBy(_.last).foreach { projDir =>
        if os.isDir(projDir) then
          val name = projDir.last
          val pj = projDir / "project.json"
          if os.isFile(pj) then
            val solidifiedBytes = solidifyProjectDevice(pj, sourceDeviceId)
            out += StagedFile(s"projects/$name/project.json", "projects", pj, solidifiedBytes)
          collectTree(projDir / ".stand" / "docs", s"projects/$name/.stand/docs", "projects", out)
          collectTree(projDir / "brain", s"projects/$name/brain", "projects", out)
      }

    // 2. Sessions (filtered via SessionRetentionPolicy.classifySessionRetention)
    val sessionsDir = dataRoot / "sessions"
    val (includedSessionIds, sessionStats) =
      if os.isDir(sessionsDir) then collectSessions(sessionsDir, opts, out)
      else (Set.empty[String], SessionStats(0, 0, 0, 0, 0L, 0L))

    // 3. Session-scoped uploads & tool-results
    val uploadsDir = dataRoot / "uploads"
    if os.isDir(uploadsDir) then
      os.list(uploadsDir).sortBy(_.last).foreach { entry =>
        if os.isDir(entry) && includedSessionIds.contains(entry.last) then
          collectTree(entry, s"uploads/${entry.last}", "uploads", out)
        else if os.isDir(entry) then
          os.list(entry).filter(sub => sub.last.startsWith(SessionRetentionPolicy.AskPrefix)).foreach { askSub =>
            if includedSessionIds.contains(askSub.last) then
              if os.isDir(askSub) then collectTree(askSub, s"uploads/${entry.last}/${askSub.last}", "uploads", out)
              else if os.isFile(askSub) then out += StagedFile(s"uploads/${entry.last}/${askSub.last}", "uploads", askSub)
          }
      }

    val toolResultsDir = dataRoot / "tool-results"
    if os.isDir(toolResultsDir) then
      os.list(toolResultsDir).sortBy(_.last).foreach { entry =>
        if os.isDir(entry) && includedSessionIds.contains(entry.last) then
          collectTree(entry, s"tool-results/${entry.last}", "tool-results", out)
      }

    // 4. Ask index, tasks, delegates, chains, memory-db, config, plugins
    //    (forced exclusions: device.json, neblink/*, auth.json, daemons.json, .pid*, device-zone-lock/,
    //     portal-uplink-deadletter/, layout.json, active-account, accounts/, pending-claim/, search-index/, history/, logs/)
    addIfFile(dataRoot / "ask" / "index.json", "ask", "ask/index.json", out)
    addIfFile(dataRoot / "tasks-v2.json", "tasks", "tasks-v2.json", out)
    collectTree(dataRoot / "tasks", "tasks", "tasks", out)
    collectTree(dataRoot / "delegates", "delegates", "delegates", out)
    collectTree(dataRoot / "chains", "chains", "chains", out)
    collectSqliteDir(dataRoot / "memory-db", "memory-db", "memory-db", opts.dryRun, out)
    collectTree(dataRoot / "plugins", "plugins", "plugins", out)
    collectTree(dataRoot / "weekly-report", "config", "weekly-report", out)
    List("config.json", "nebflow.json", "stand.json", "models.json", "model-chains.json", "preferences.json",
         "Soul.md", "User.md", "friend-remarks.json", "actor-watches.json").foreach { f =>
      addIfFile(dataRoot / f, "config", f, out)
    }

    (out.result(), sessionStats)

  private def solidifyProjectDevice(pj: os.Path, sourceDeviceId: Option[String]): Option[Array[Byte]] =
    sourceDeviceId.flatMap { sid =>
      try
        val raw = os.read(pj)
        io.circe.parser.parse(raw).toOption.flatMap { json =>
          val curDev = json.hcursor.get[String]("device").toOption.map(_.trim).getOrElse("")
          if curDev.isEmpty || ProjectOrigin.isSelfLiteral(curDev) then
            val updated = json.deepMerge(Json.obj("device" -> Json.fromString(sid)))
            Some(updated.noSpaces.getBytes(StandardCharsets.UTF_8))
          else None
        }
      catch case _: Throwable => None
    }

  private def collectSessions(
    sessionsDir: os.Path,
    opts: PackOptions,
    out: scala.collection.mutable.Builder[StagedFile, List[StagedFile]]
  ): (Set[String], SessionStats) =
    val indexPath = sessionsDir / "_index.json"
    val indexMap: Map[String, SessionMeta] =
      if os.isFile(indexPath) then
        out += StagedFile("sessions/_index.json", "sessions", indexPath)
        decode[List[SessionMeta]](os.read(indexPath)).getOrElse(Nil).map(m => m.id -> m).toMap
      else Map.empty

    val grouped = scala.collection.mutable.LinkedHashMap.empty[String, scala.collection.mutable.ListBuffer[os.Path]]
    os.list(sessionsDir).sortBy(_.last).foreach { p =>
      SessionRetentionPolicy.sessionIdFromEntryName(p.last).foreach { sid =>
        grouped.getOrElseUpdate(sid, scala.collection.mutable.ListBuffer.empty) += p
      }
    }

    var residentCount = 0
    var ephemeralIncludedCount = 0
    var ephemeralExcludedCount = 0
    var orphanCount = 0
    var totalSessionBytes = 0L
    var excludedSessionBytes = 0L
    val includedIds = Set.newBuilder[String]

    grouped.foreach { case (sid, paths) =>
      val sidecarMeta = paths.find(_.last == s"$sid.meta.json").flatMap { mp =>
        try decode[SessionMeta](os.read(mp)).toOption
        catch case _: Throwable => None
      }
      val meta = sidecarMeta.orElse(indexMap.get(sid))
      val inMainIndex = indexMap.contains(sid)
      val mtimeMs = paths.map(latestMtime).foldLeft(0L)(math.max)
      val sizeBytes = paths.map(treeSize).sum

      val decision = SessionRetentionPolicy.classifySessionRetention(
        sessionId = sid,
        meta = meta,
        inMainIndex = inMainIndex,
        fileMtimeMs = mtimeMs,
        nowMs = opts.nowMs,
        retentionDays = opts.retentionDays
      )

      val include = opts.allSessions || decision.shouldPackDefault
      decision.kind match
        case SessionRetentionPolicy.RetentionKind.Resident(_) => residentCount += 1
        case SessionRetentionPolicy.RetentionKind.EphemeralWithinTtl(_) => ephemeralIncludedCount += 1
        case SessionRetentionPolicy.RetentionKind.EphemeralExpired(_) =>
          if include then ephemeralIncludedCount += 1 else ephemeralExcludedCount += 1
        case SessionRetentionPolicy.RetentionKind.OrphanUnindexed => orphanCount += 1

      if include then
        includedIds += sid
        totalSessionBytes += sizeBytes
        paths.foreach { p =>
          if os.isDir(p) then collectTree(p, s"sessions/${p.last}", "sessions", out)
          else if os.isFile(p) then out += StagedFile(s"sessions/${p.last}", "sessions", p)
        }
      else excludedSessionBytes += sizeBytes
    }

    val stats = SessionStats(
      residentCount = residentCount,
      ephemeralIncludedCount = ephemeralIncludedCount,
      ephemeralExcludedCount = ephemeralExcludedCount,
      orphanCount = orphanCount,
      totalSessionBytes = totalSessionBytes,
      excludedSessionBytes = excludedSessionBytes
    )
    (includedIds.result(), stats)

  private def addIfFile(
    p: os.Path,
    category: String,
    archivePath: String,
    out: scala.collection.mutable.Builder[StagedFile, List[StagedFile]]
  ): Unit =
    if os.isFile(p) then out += StagedFile(archivePath, category, p)

  private def collectSqliteDir(
    dir: os.Path,
    archivePrefix: String,
    category: String,
    dryRun: Boolean,
    out: scala.collection.mutable.Builder[StagedFile, List[StagedFile]]
  ): Unit =
    if os.isDir(dir) then
      os.walk(dir).filter(os.isFile).sortBy(_.toString).foreach { f =>
        val name = f.last.toLowerCase
        if name.endsWith(".db-wal") || name.endsWith(".db-shm") || name.endsWith(".db-journal") then
          () // Included transactionally via VACUUM INTO on the main .db file
        else
          val rel = f.relativeTo(dir).segments.mkString("/")
          if name.endsWith(".db") && !dryRun then
            val snapshotBytes = snapshotSqlite(f)
            out += StagedFile(s"$archivePrefix/$rel", category, f, Some(snapshotBytes))
          else
            out += StagedFile(s"$archivePrefix/$rel", category, f)
      }

  private def snapshotSqlite(dbPath: os.Path): Array[Byte] =
    val tmpDir = Files.createTempDirectory("stand-sqlite-snap-")
    val tmpOut = tmpDir.resolve("snapshot.db")
    try
      val jdbcUrl = s"jdbc:sqlite:${dbPath.toNIO.toAbsolutePath}"
      val conn = DriverManager.getConnection(jdbcUrl)
      try
        val stmt = conn.createStatement()
        try
          val escaped = tmpOut.toAbsolutePath.toString.replace("\\", "/").replace("'", "''")
          stmt.execute(s"VACUUM INTO '$escaped'")
        finally stmt.close()
      finally conn.close()
      Files.readAllBytes(tmpOut)
    catch
      case e: Throwable =>
        throw new IllegalStateException(s"Failed to create consistent SQLite snapshot for $dbPath: ${e.getMessage}", e)
    finally
      try Files.deleteIfExists(tmpOut) catch case _: Throwable => ()
      try Files.deleteIfExists(tmpDir) catch case _: Throwable => ()

  private def collectTree(
    dir: os.Path,
    archivePrefix: String,
    category: String,
    out: scala.collection.mutable.Builder[StagedFile, List[StagedFile]]
  ): Unit =
    if os.isDir(dir) then
      os.walk(dir).filter(os.isFile).sortBy(_.toString).foreach { f =>
        val rel = f.relativeTo(dir).segments.mkString("/")
        out += StagedFile(s"$archivePrefix/$rel", category, f)
      }

  private def treeSize(p: os.Path): Long =
    if os.isFile(p) then os.size(p)
    else if os.isDir(p) then os.walk(p).filter(os.isFile).map(os.size).sum
    else 0L

  private def latestMtime(p: os.Path): Long =
    try
      if os.isFile(p) then Files.getLastModifiedTime(p.toNIO).toMillis
      else if os.isDir(p) then
        os.walk(p).map(x => Files.getLastModifiedTime(x.toNIO).toMillis).foldLeft(Files.getLastModifiedTime(p.toNIO).toMillis)(math.max)
      else 0L
    catch case _: Throwable => 0L

end HostMigrationPack
