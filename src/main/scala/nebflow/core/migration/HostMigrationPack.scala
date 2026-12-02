package nebflow.core.migration

import io.circe.Json
import io.circe.parser.decode
import io.circe.syntax.*
import nebflow.core.migration.MigrationManifest.*
import nebflow.core.project.ProjectOrigin
import nebflow.core.root.AccountRoot
import nebflow.core.secrets.SecretsStore
import nebflow.db.DbHost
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

  final case class DataRootInventoryEntry(
    name: String,
    included: Boolean,
    storageEngine: String,
    snapshotMethod: String,
    reasonAndConsequence: String
  )

  /**
   * 数据根顶层目录「进不进包」权威清单（同时供预览弹窗展示与单测覆盖断言）。
   * 若数据根新增顶层目录而未在此表登记，单测 `missingTopLevelDirs` 必红。
   */
  val DataRootInventory: List[DataRootInventoryEntry] = List(
    DataRootInventoryEntry("projects", true, "JSON + Markdown", "原子文件拷贝（固化源 deviceId）", "含项目配置、.stand/docs 与脑图；迁移后可通过「认领本机项目」重新绑定"),
    DataRootInventoryEntry("sessions", true, "JSON / JSONL（AtomicJson）", "原子文件拷贝（按保留策略过滤）", "常驻与近 30 天会话全量进包；过期后台会话默认不进包（可开关全量导出）"),
    DataRootInventoryEntry("uploads", true, "二进制/媒体文件", "直接拷贝（随选中会话）", "仅包含随选中会话关联的上传附件"),
    DataRootInventoryEntry("tool-results", true, "文本/JSON 文件", "直接拷贝（随选中会话）", "仅包含随选中会话关联的工具大输出缓存"),
    DataRootInventoryEntry("ask", true, "JSON（index.json）", "直接拷贝", "含画布文件问答索引"),
    DataRootInventoryEntry("tasks", true, "JSON（FileTaskStore）", "原子文件拷贝", "含历史任务记录"),
    DataRootInventoryEntry("delegates", true, "JSON / JSONL", "直接拷贝", "含委托/智能体身份与轮次台账权威源文件"),
    DataRootInventoryEntry("chains", true, "JSON", "直接拷贝", "含委托链拓扑定义"),
    DataRootInventoryEntry("db", true, "自研嵌入式文件库（DbCore）", "持 DbHandle.writeGate 全局写锁 + flushSync 后拷贝 events/ 与 seq/counter.json，拷完即放锁", "随包迁移事件流（events/）与单调计数器（seq/counter.json）；排除 INSTANCE.lock（运行时锁）、db/sessions/（已由 sessions/ 权威迁移）及 pending/guard/schedule 运行态"),
    DataRootInventoryEntry("memory-db", true, "SQLite（sqlite-jdbc WAL）", "VACUUM INTO 事务级在线一致性导出", "排除 -wal/-shm 临时页；含全部记忆索引与元数据"),
    DataRootInventoryEntry("profile-db", true, "Markdown / YAML", "直接拷贝", "含用户/维度画像文档"),
    DataRootInventoryEntry("plugins", true, "插件目录（JSON/JS/Python）", "直接拷贝", "含已安装插件"),
    DataRootInventoryEntry("weekly-report", true, "Markdown / JSON", "直接拷贝", "含周报配置与记录"),
    DataRootInventoryEntry("secrets", true, "凭据文件 + .askuser/", "PBKDF2-HMAC-SHA256 + AES-256-GCM 加密为 secrets.enc", "排除 .otp/（一次性验证码）；导出需设保护口令"),
    DataRootInventoryEntry("delegate-index", false, "SQLite（sqlite-jdbc）", "不进包（派生索引）", "理由：由 delegates/ 权威源文件惰性派生；后果：导入后首次读取委托列表时自动重建，仅首次加载略慢"),
    DataRootInventoryEntry("wiki-index", false, "SQLite（Python sqlite3）", "不进包（派生索引）", "理由：由项目 .stand/docs 派生的词条缓存；后果：导入后需运行 stand-terms rebuild 重建"),
    DataRootInventoryEntry("search-index", false, "SQLite（sqlite-jdbc）", "不进包（派生索引）", "理由：数 GB 级全文检索索引，强制排除；后果：导入后自动按会话重建，未重建前搜索回退扫盘"),
    DataRootInventoryEntry("neblink", false, "JSON / 设备密钥", "不进包（主机绑定）", "理由：本机设备组网身份与配对状态；后果：新机需重新登录/配对，避免双机身份冲突"),
    DataRootInventoryEntry("device-zone-lock", false, "文件锁", "不进包（运行期锁）", "理由：本机单实例运行锁；后果：无迁移价值，拷贝会误锁新机"),
    DataRootInventoryEntry("portal-uplink-deadletter", false, "JSONL", "不进包（链路队列）", "理由：本机上行死信队列；后果：仅限本机链路状态，不跨机迁移"),
    DataRootInventoryEntry("accounts", false, "accounts-v1 容器目录", "不进包（多账号容器）", "理由：机器层账号容器；后果：每次迁移只针对当前登录账号，不嵌套打包其它账号"),
    DataRootInventoryEntry("pending-claim", false, "临时队列", "不进包（本机临时态）", "理由：本机待认领状态临时文件；后果：新机按实际状态生成"),
    DataRootInventoryEntry("history", false, "历史冷归档文件", "不进包（冷归档）", "理由：数 GB 级只读冷归档；后果：历史冷归档不随包迁移，如需保留请手动拷贝 history/"),
    DataRootInventoryEntry("logs", false, "日志文本", "不进包（诊断日志）", "理由：本机运行诊断日志；后果：新机从零记录，不影响业务数据"),
    DataRootInventoryEntry("cache", false, "临时缓存", "不进包（可再生缓存）", "理由：可再生下载与编译缓存；后果：无数据损失，按需自动重建"),
    DataRootInventoryEntry("tmp", false, "临时目录", "不进包（临时文件）", "理由：运行期临时交换文件；后果：无数据损失"),
    DataRootInventoryEntry("agents", false, "JSON / 配置", "不进包（历史遗留/运行态）", "理由：旧版/运行态代理目录；后果：不随包迁移，当前工作流由 projects/ 与 delegates/ 承载"),
    DataRootInventoryEntry("apply", false, "JSON / 备份快照", "不进包（本机应用记录）", "理由：本机迁移 apply 审计与回滚记录；后果：仅记录本机变更历史，不跨机迁移"),
    DataRootInventoryEntry("askhost", false, "JSON / 交互缓存", "不进包（本机交互态）", "理由：本机 AskHost 临时交互记录；后果：仅限本机运行期交互，不影响新机"),
    DataRootInventoryEntry("backups", false, "备份目录", "不进包（本机备份）", "理由：本机自动备份与回滚快照；后果：避免嵌套打包历史备份"),
    DataRootInventoryEntry("bg-task-logs", false, "日志文本", "不进包（后台任务日志）", "理由：本机后台命令执行输出日志；后果：新机按新任务重新记录，不影响业务状态"),
    DataRootInventoryEntry("browser-use", false, "浏览器缓存/快照", "不进包（本机浏览器态）", "理由：本机无头浏览器运行态与截图缓存；后果：新机按需重建"),
    DataRootInventoryEntry("captures", false, "PNG / 媒体截图", "不进包（本机截图缓存）", "理由：本机屏幕/画布捕获缓存；后果：不随包迁移，仅保留本机"),
    DataRootInventoryEntry("cards", false, "HTML / 卡片产物", "不进包（派生展示产物）", "理由：可视化卡片渲染产物；后果：可由会话与数据重新生成"),
    DataRootInventoryEntry("checkin-records", false, "JSONL", "不进包（本机打卡记录）", "理由：本机运行态记录；后果：不随包迁移"),
    DataRootInventoryEntry("child-report-journal", false, "JSONL / 流水", "不进包（运行期流水）", "理由：子节点汇报中间流水日志；后果：结果已汇总至会话/任务，流水不迁移"),
    DataRootInventoryEntry("delegate-attachments", false, "二进制/附件", "不进包（运行期附件）", "理由：委托链运行期临时附件；后果：不随包迁移，如需保留请手动拷贝"),
    DataRootInventoryEntry("delegates-archive", false, "JSON / 归档", "不进包（冷归档）", "理由：已归档委托冷历史；后果：冷归档不随包迁移，如需保留请手动拷贝"),
    DataRootInventoryEntry("docs", false, "Markdown / 资源", "不进包（全局参考文档）", "理由：全局文档目录（项目文档位于 projects/<name>/.stand/docs）；后果：项目知识库随 projects/ 迁移"),
    DataRootInventoryEntry("general", false, "JSON / 配置", "不进包（通用运行态）", "理由：通用临时配置/状态；后果：新机按默认初始化"),
    DataRootInventoryEntry("lt-secrets", false, "凭据目录", "不进包（旧版凭据目录）", "理由：已被 secrets/ 取代的旧版凭据目录；后果：当前凭据已通过 secrets.enc 加密迁移"),
    DataRootInventoryEntry("media", false, "媒体文件", "不进包（本机媒体缓存）", "理由：本机媒体交换缓存；后果：会话关联媒体随 uploads/ 迁移"),
    DataRootInventoryEntry("memory-backups", false, "SQLite 备份", "不进包（本机备份）", "理由：memory-db 的本机历史备份；后果：最新记忆库已通过 memory-db/ 事务导出"),
    DataRootInventoryEntry("plots", false, "图表/图像文件", "不进包（派生图表）", "理由：绘图工具输出缓存；后果：可由分析流程重新生成"),
    DataRootInventoryEntry("plugin-sources", false, "源码/下载包", "不进包（插件源缓存）", "理由：插件安装源缓存（已装插件位于 plugins/）；后果：已安装插件随 plugins/ 迁移"),
    DataRootInventoryEntry("plugins-backups", false, "插件备份", "不进包（本机备份）", "理由：插件升级前的本机备份；后果：避免冗余备份进包"),
    DataRootInventoryEntry("scheduled-tasks", false, "JSON / 状态", "不进包（本机定时态）", "理由：本机定时任务调度状态；后果：新机需按目标环境重新启用调度"),
    DataRootInventoryEntry("skills", false, "Markdown / 脚本", "不进包（内置/工作区技能）", "理由：全局技能缓存（插件技能随 plugins/ 迁移）；后果：新机由内置与插件重新提供"),
    DataRootInventoryEntry("state", false, "JSON / 标记", "不进包（本机运行态）", "理由：本机运行状态标记；后果：新机启动时自动初始化"),
    DataRootInventoryEntry("subagent-tasks", false, "JSON / 状态", "不进包（运行期子任务）", "理由：子代理运行期任务状态；后果：仅限本机进程生命周期"),
    DataRootInventoryEntry("tmp_wiki_assets", false, "临时资源", "不进包（临时文件）", "理由：维基资产处理临时目录；后果：无数据损失"),
    DataRootInventoryEntry("tools", false, "脚本/工具", "不进包（本机工具链）", "理由：本机 CLI 工具或包装脚本；后果：由新机安装包提供"),
    DataRootInventoryEntry("usage-records", false, "JSONL", "不进包（本机用量明细）", "理由：本机模型调用用量统计归档；后果：不影响功能，新机重新统计"),
    DataRootInventoryEntry("workspaces", false, "目录映射/占位", "不进包（本机工作区路径）", "理由：绑定本机磁盘路径的空占位映射；后果：新机需通过「认领本机项目」绑定本地路径"),
    DataRootInventoryEntry("xfer", false, "临时传输文件", "不进包（传输缓冲）", "理由：本机文件传输临时缓冲区；后果：无数据损失")
  )

  def missingTopLevelDirs(dataRoot: os.Path): List[String] =
    if !os.isDir(dataRoot) then Nil
    else
      val known = DataRootInventory.map(_.name).toSet
      os.list(dataRoot)
        .filter(os.isDir)
        .map(_.last)
        .filterNot(known.contains)
        .toList
        .sorted

  final case class PackResult(
    dryRun: Boolean,
    outputPath: Option[os.Path],
    archiveBytes: Long,
    manifest: Manifest,
    categories: List[CategorySummary],
    inventory: List[DataRootInventoryEntry] = DataRootInventory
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
    collectDbDir(dataRoot, opts.dryRun, out)
    collectSqliteDir(dataRoot / "memory-db", "memory-db", "memory-db", opts.dryRun, out)
    collectTree(dataRoot / "profile-db", "profile-db", "profile-db", out)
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

  private def collectDbDir(
    dataRoot: os.Path,
    dryRun: Boolean,
    out: scala.collection.mutable.Builder[StagedFile, List[StagedFile]]
  ): Unit =
    val dbDir = dataRoot / "db"
    if os.isDir(dbDir) then
      def gather(): List[StagedFile] =
        val buf = List.newBuilder[StagedFile]
        val eventsDir = dbDir / "events"
        if os.isDir(eventsDir) then
          os.walk(eventsDir).filter(f => os.isFile(f) && !f.last.contains(".tmp-")).sortBy(_.toString).foreach { f =>
            val rel = f.relativeTo(dbDir).segments.mkString("/")
            val bytes = if dryRun then None else Some(Files.readAllBytes(f.toNIO))
            buf += StagedFile(s"db/$rel", "db", f, bytes)
          }
        val counterFile = dbDir / "seq" / "counter.json"
        if os.isFile(counterFile) then
          val bytes = if dryRun then None else Some(Files.readAllBytes(counterFile.toNIO))
          buf += StagedFile("db/seq/counter.json", "db", counterFile, bytes)
        buf.result()

      val staged = DbHost.peek(dataRoot.toNIO) match
        case Some(handle) if !dryRun => handle.withWriteGateSnapshot(_ => gather())
        case _                       => gather()
      out ++= staged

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
