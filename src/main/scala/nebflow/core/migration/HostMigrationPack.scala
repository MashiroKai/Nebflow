// scalafix:off DisableSyntax.return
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
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.{FileVisitOption, FileVisitResult, Files, SimpleFileVisitor}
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

  enum InventoryTier(val code: String):
    case A extends InventoryTier("A")
    case B extends InventoryTier("B")
    case C extends InventoryTier("C")

  final case class DataRootInventoryEntry(
    name: String,
    tier: InventoryTier,
    storageEngine: String,
    snapshotMethod: String,
    reasonAndConsequence: String,
    fileCount: Int = 0,
    totalBytes: Long = 0L,
    rawFileCount: Int = 0,
    rawTotalBytes: Long = 0L
  ):
    def included: Boolean = tier == InventoryTier.A

  /**
   * 数据根顶层目录「进不进包」权威清单（同时供预览弹窗展示与单测覆盖断言）：
   *   - 必带数据：配置、会话、任务、定时任务、技能、凭据、媒体/图表/文档/captures 等
   *   - 可选数据：随「包含全部历史后台会话」开关带入（过期后台会话、history/、delegates-archive/、delegate-attachments/）
   *   - 不会带入：派生索引、锁、临时与缓存、日志、设备身份、账号容器、运行期队列
   * 若数据根新增顶层目录而未在此表登记，单测 `missingTopLevelDirs` 必红。
   */
  val DataRootInventory: List[DataRootInventoryEntry] = List(
    // ── 必带数据（用户数据） ───────────────────────────────────────────────
    DataRootInventoryEntry(
      "projects",
      InventoryTier.A,
      "JSON + Markdown",
      "原子文件拷贝（固化源 deviceId）",
      "含项目配置、.stand/docs 与脑图；迁移后若工作区仍在本机，可绑定到当前设备"
    ),
    DataRootInventoryEntry(
      "sessions",
      InventoryTier.A,
      "JSON / JSONL（AtomicJson）",
      "原子文件拷贝（常驻与近 30 天必进包）",
      "常驻与近 30 天会话必带；已过期后台会话为可选数据，可随开关带入"
    ),
    DataRootInventoryEntry("uploads", InventoryTier.A, "二进制/媒体文件", "直接拷贝（随选中会话）", "包含随选中会话关联的上传附件"),
    DataRootInventoryEntry("tool-results", InventoryTier.A, "文本/JSON 文件", "直接拷贝（随选中会话）", "包含随选中会话关联的工具大输出缓存"),
    DataRootInventoryEntry("ask", InventoryTier.A, "JSON（index.json）", "直接拷贝", "含画布文件问答索引"),
    DataRootInventoryEntry("tasks", InventoryTier.A, "JSON（FileTaskStore）", "原子文件拷贝", "含任务记录与 tasks-v2.json"),
    DataRootInventoryEntry(
      "scheduled-tasks",
      InventoryTier.A,
      "JSON（定时任务/提醒）",
      "直接拷贝（排除 .scheduled-tasks.lock）",
      "作者自建的定时任务与提醒定义，迁移后在新机继续生效"
    ),
    DataRootInventoryEntry("skills", InventoryTier.A, "Markdown / 脚本", "直接拷贝", "作者自建技能与工作区技能定义"),
    DataRootInventoryEntry("delegates", InventoryTier.A, "JSON / JSONL", "直接拷贝", "含委托/智能体身份与轮次台账权威源文件"),
    DataRootInventoryEntry("chains", InventoryTier.A, "JSON", "直接拷贝", "含委托链拓扑定义"),
    DataRootInventoryEntry(
      "db",
      InventoryTier.A,
      "自研嵌入式文件库（DbCore）",
      "持 DbHandle.writeGate 全局写锁 + flushSync 后拷贝 events/ 与 seq/counter.json",
      "随包迁移事件流（events/）与单调计数器（seq/counter.json）；排除 INSTANCE.lock、db/sessions/ 及运行态"
    ),
    DataRootInventoryEntry(
      "memory-db",
      InventoryTier.A,
      "SQLite（sqlite-jdbc WAL）",
      "VACUUM INTO 事务级在线一致性导出",
      "排除 -wal/-shm 临时页；含全部记忆索引与元数据"
    ),
    DataRootInventoryEntry(
      "structured-memory",
      InventoryTier.A,
      "SQLite（sqlite-jdbc WAL）",
      "VACUUM INTO 事务级在线一致性导出",
      "排除 -wal/-shm 临时页；含结构化记忆事实/演化事件/proposedCases 待审队列与提炼心跳（账本双库片 1c 补登记，2026-12-10）"
    ),
    DataRootInventoryEntry(
      "social-db",
      InventoryTier.A,
      "SQLite（sqlite-jdbc WAL）",
      "VACUUM INTO 事务级在线一致性导出",
      "排除 -wal/-shm 临时页；含全部好友/群/设备会话历史与投递水位（本地唯一真源）"
    ),
    DataRootInventoryEntry("profile-db", InventoryTier.A, "Markdown / YAML", "直接拷贝", "含用户/维度画像文档"),
    DataRootInventoryEntry("plugins", InventoryTier.A, "插件目录（JSON/JS/Python）", "直接拷贝", "含已安装插件"),
    DataRootInventoryEntry("weekly-report", InventoryTier.A, "Markdown / JSON", "直接拷贝", "含周报配置与记录"),
    DataRootInventoryEntry(
      "secrets",
      InventoryTier.A,
      "凭据文件 + .askuser/",
      "PBKDF2-HMAC-SHA256 + AES-256-GCM 加密为 secrets.enc",
      "排除 .otp/（一次性验证码）；导出需设保护口令"
    ),
    DataRootInventoryEntry(
      "lt-secrets",
      InventoryTier.A,
      "长期凭据目录",
      "随 secrets.enc 加密进包",
      "若存在长期凭据文件，与 secrets/ 一并加密进包"
    ),
    DataRootInventoryEntry("captures", InventoryTier.A, "PNG / 跨设备捕获文件", "直接拷贝", "其它设备传来的截图与捕获文件（<数据根>/captures）"),
    DataRootInventoryEntry(
      "neblink/captures",
      InventoryTier.A,
      "PNG / 跨设备传输文件",
      "直接拷贝（仅 captures 子目录）",
      "其它设备经 neblink 传来的文件；neblink 设备身份与配对状态仍不进包"
    ),
    DataRootInventoryEntry("usage-records", InventoryTier.A, "JSONL / JSON", "直接拷贝", "用户模型调用用量统计记录"),
    DataRootInventoryEntry(
      "checkin-records",
      InventoryTier.A,
      "JSONL（DoneRecordStore）",
      "直接拷贝",
      "用户打卡/完成记录（done-records.jsonl），供周报与记录回溯使用"
    ),
    DataRootInventoryEntry("media", InventoryTier.A, "媒体文件（weixin-inbound 等）", "直接拷贝", "用户收到的入站媒体文件，会话消息按路径引用"),
    DataRootInventoryEntry("plots", InventoryTier.A, "图表/图像文件", "直接拷贝", "会话与界面按白名单路径引用的图表产物"),
    DataRootInventoryEntry("docs", InventoryTier.A, "Markdown / 资源", "直接拷贝", "全局文档库，界面与文档索引按路径引用"),
    DataRootInventoryEntry(
      "general",
      InventoryTier.A,
      "JSON / flow-maps",
      "直接拷贝",
      "默认非项目委托工作区与 flow-maps 账本，调度与界面按路径引用"
    ),
    DataRootInventoryEntry(
      "agents",
      InventoryTier.A,
      "JSON / Markdown",
      "直接拷贝",
      "智能体配置与记忆（agent.json / memory.md / system.md）"
    ),
    DataRootInventoryEntry("bots", InventoryTier.A, "JSON（bots.json，引擎单写）", "原子文件拷贝", "用户自建的常驻 Bot 定义；目录尚不存在时按缺失处理不报错"),

    // ── 可选数据（随「包含全部历史后台会话」开关带入） ───────────────────────────────
    DataRootInventoryEntry("history", InventoryTier.B, "历史冷归档文件", "开启「包含全部历史后台会话」时直接拷贝", "数 GB 级历史冷归档；默认不进包，打开开关后全量迁走"),
    DataRootInventoryEntry(
      "delegates-archive",
      InventoryTier.B,
      "JSON / 归档",
      "开启「包含全部历史后台会话」时直接拷贝",
      "已归档委托冷历史；默认不进包，打开开关后随包迁移"
    ),
    DataRootInventoryEntry(
      "delegate-attachments",
      InventoryTier.B,
      "二进制/附件",
      "开启「包含全部历史后台会话」时直接拷贝",
      "委托链历史附件（体量较大），默认不进包，打开开关后随包迁移"
    ),
    DataRootInventoryEntry(
      "social-media",
      InventoryTier.B,
      "二进制/社交附件",
      "开启「包含全部历史后台会话」时直接拷贝",
      "好友/群/设备会话入站附件本地镜像（体量较大），默认不进包，打开开关后随包迁移；未迁移时历史消息保留占位提示"
    ),

    // ── 不会带入（派生索引、锁、临时与缓存、日志、设备身份、账号容器、运行期队列） ──
    DataRootInventoryEntry(
      "delegate-index",
      InventoryTier.C,
      "SQLite（sqlite-jdbc）",
      "不进包（派生索引）",
      "理由：由 delegates/ 权威源文件惰性派生；后果：导入后首次读取委托列表时自动重建，仅首次加载略慢"
    ),
    DataRootInventoryEntry(
      "wiki-index",
      InventoryTier.C,
      "SQLite（Python sqlite3）",
      "不进包（派生索引）",
      "理由：由项目 .stand/docs 派生的词条缓存；后果：导入后需运行 stand terms rebuild 重建"
    ),
    DataRootInventoryEntry(
      "search-index",
      InventoryTier.C,
      "SQLite（sqlite-jdbc）",
      "不进包（派生索引）",
      "理由：数 GB 级全文检索索引，强制排除；后果：导入后自动按会话重建，未重建前搜索回退扫盘"
    ),
    DataRootInventoryEntry(
      "neblink",
      InventoryTier.C,
      "JSON / 设备密钥",
      "不进包（主机绑定）",
      "理由：本机设备组网身份与配对状态（neblink/captures 另作为必带数据带入）；后果：新机需重新配对，避免双机身份冲突"
    ),
    DataRootInventoryEntry("device-zone-lock", InventoryTier.C, "文件锁", "不进包（运行期锁）", "理由：本机单实例运行锁；后果：无迁移价值，拷贝会误锁新机"),
    DataRootInventoryEntry(
      "portal-uplink-deadletter",
      InventoryTier.C,
      "JSONL",
      "不进包（链路队列）",
      "理由：本机上行死信队列；后果：仅限本机链路状态，不跨机迁移"
    ),
    DataRootInventoryEntry(
      "accounts",
      InventoryTier.C,
      "accounts-v1 容器目录",
      "不进包（多账号容器）",
      "理由：机器层账号容器；后果：每次迁移只针对当前登录账号，不嵌套打包其它账号"
    ),
    DataRootInventoryEntry("pending-claim", InventoryTier.C, "临时队列", "不进包（本机临时态）", "理由：本机待认领状态临时文件；后果：新机按实际状态生成"),
    DataRootInventoryEntry("logs", InventoryTier.C, "日志文本", "不进包（诊断日志）", "理由：本机运行诊断日志；后果：新机从零记录，旧会话里引用的诊断日志路径将打不开"),
    DataRootInventoryEntry("cache", InventoryTier.C, "临时缓存", "不进包（可再生缓存）", "理由：可再生下载与编译缓存；后果：无数据损失，按需自动重建"),
    DataRootInventoryEntry("tmp", InventoryTier.C, "临时目录", "不进包（临时文件）", "理由：运行期临时交换文件；后果：旧会话里引用的临时输出路径将打不开，不影响业务数据"),
    DataRootInventoryEntry(
      "apply",
      InventoryTier.C,
      "JSON / 备份快照",
      "不进包（本机应用记录）",
      "理由：本机迁移 apply 审计与回滚记录；后果：仅记录本机变更历史，不跨机迁移"
    ),
    DataRootInventoryEntry(
      "askhost",
      InventoryTier.C,
      "JSON / 交互缓存",
      "不进包（本机交互态）",
      "理由：本机 AskHost 临时交互记录；后果：仅限本机运行期交互，不影响新机"
    ),
    DataRootInventoryEntry("backups", InventoryTier.C, "备份目录", "不进包（本机备份）", "理由：本机自动备份与回滚快照；后果：避免嵌套打包历史备份"),
    DataRootInventoryEntry(
      "bg-task-logs",
      InventoryTier.C,
      "日志文本",
      "不进包（后台任务日志）",
      "理由：本机后台命令执行输出日志；后果：新机按新任务重新记录，旧会话里引用的后台任务日志将打不开"
    ),
    DataRootInventoryEntry(
      "browser-use",
      InventoryTier.C,
      "浏览器缓存/快照",
      "不进包（本机浏览器态）",
      "理由：本机无头浏览器运行态与截图缓存；后果：新机按需重建，旧会话里引用的临时截图将打不开"
    ),
    DataRootInventoryEntry(
      "cards",
      InventoryTier.C,
      "HTML / 卡片产物",
      "不进包（派生展示产物）",
      "理由：可视化卡片渲染产物；后果：可由会话数据重新生成，旧会话里直接引用的历史卡片文件在新机将打不开"
    ),
    DataRootInventoryEntry(
      "child-report-journal",
      InventoryTier.C,
      "JSONL / 流水",
      "不进包（运行期流水）",
      "理由：子节点汇报中间流水日志；后果：结果已汇总至会话/任务，流水不迁移"
    ),
    DataRootInventoryEntry(
      "memory-backups",
      InventoryTier.C,
      "SQLite 备份",
      "不进包（本机备份）",
      "理由：memory-db 的本机历史备份；后果：最新记忆库已随 memory-db/ 迁移，旧会话里引用的历史备份路径将打不开"
    ),
    DataRootInventoryEntry(
      "social-backups",
      InventoryTier.C,
      "SQLite 备份",
      "不进包（本机备份）",
      "理由：social-db 的本机定时 VACUUM INTO 备份；后果：最新社交历史库已随 social-db/ 迁移"
    ),
    DataRootInventoryEntry(
      "plugin-sources",
      InventoryTier.C,
      "源码/下载包",
      "不进包（插件源缓存）",
      "理由：插件安装源缓存（已装插件位于 plugins/）；后果：已安装插件随 plugins/ 迁移"
    ),
    DataRootInventoryEntry("plugins-backups", InventoryTier.C, "插件备份", "不进包（本机备份）", "理由：插件升级前的本机备份；后果：避免冗余备份进包"),
    DataRootInventoryEntry("state", InventoryTier.C, "JSON / 标记", "不进包（本机运行态）", "理由：本机运行状态标记；后果：新机启动时自动初始化"),
    DataRootInventoryEntry(
      "subagent-tasks",
      InventoryTier.C,
      "JSON / 状态",
      "不进包（运行期子任务）",
      "理由：子代理运行期任务状态；后果：仅限本机进程生命周期"
    ),
    DataRootInventoryEntry("tmp_wiki_assets", InventoryTier.C, "临时资源", "不进包（临时文件）", "理由：维基资产处理临时目录；后果：无数据损失"),
    DataRootInventoryEntry("tools", InventoryTier.C, "脚本/工具", "不进包（本机工具链）", "理由：本机 CLI 工具或包装脚本；后果：由新机安装包提供"),
    DataRootInventoryEntry(
      "workspaces",
      InventoryTier.C,
      "目录映射/占位",
      "不进包（本机工作区路径）",
      "理由：绑定本机磁盘路径的空占位映射；后果：新机需通过「认领本机项目」绑定本地路径"
    ),
    DataRootInventoryEntry("xfer", InventoryTier.C, "临时传输文件", "不进包（传输缓冲）", "理由：本机文件传输临时缓冲区；后果：无数据损失")
  )

  def missingTopLevelDirs(dataRoot: os.Path): List[String] =
    if !os.isDir(dataRoot) then Nil
    else
      val known = DataRootInventory.map(_.name.takeWhile(_ != '/')).toSet
      os.list(dataRoot)
        .filter(os.isDir)
        .map(_.last)
        .filterNot(known.contains)
        .toList
        .sorted

  def measureInventory(dataRoot: os.Path): List[DataRootInventoryEntry] =
    DataRootInventory.map { entry =>
      val (cnt, bytes) = measureRawDir(dataRoot, entry.name)
      entry.copy(fileCount = cnt, totalBytes = bytes, rawFileCount = cnt, rawTotalBytes = bytes)
    }

  def measureInventoryForPack(
    dataRoot: os.Path,
    items: List[ManifestItem],
    allSessions: Boolean
  ): List[DataRootInventoryEntry] =
    DataRootInventory.map { entry =>
      val (rawCnt, rawBytes) = measureRawDir(dataRoot, entry.name)
      val (packCnt, packBytes) = entry.tier match
        case InventoryTier.A =>
          entry.name match
            case "secrets" | "lt-secrets" => (rawCnt, rawBytes)
            case "tasks" =>
              val matched = items.filter(i => i.archivePath.startsWith("tasks/") || i.archivePath == "tasks-v2.json")
              (matched.size, matched.map(_.sizeBytes).sum)
            case other =>
              val prefix = s"$other/"
              val matched = items.filter(i => i.archivePath.startsWith(prefix) || i.archivePath == other)
              (matched.size, matched.map(_.sizeBytes).sum)
        case InventoryTier.B =>
          if allSessions then (rawCnt, rawBytes) else (0, 0L)
        case InventoryTier.C =>
          (rawCnt, rawBytes)
      entry.copy(
        fileCount = packCnt,
        totalBytes = packBytes,
        rawFileCount = rawCnt,
        rawTotalBytes = rawBytes
      )
    }

  private def measureRawDir(dataRoot: os.Path, name: String): (Int, Long) =
    name match
      case "neblink" =>
        val dir = (dataRoot / "neblink").toNIO
        val capDir = dir.resolve("captures")
        walkSize(dir, p => p.startsWith(capDir))
      case "neblink/captures" =>
        walkSize((dataRoot / "neblink" / "captures").toNIO, _ => false)
      case "scheduled-tasks" =>
        walkSize((dataRoot / "scheduled-tasks").toNIO, p => p.getFileName.toString == ".scheduled-tasks.lock")
      case "secrets" =>
        val (c1, b1) = walkSize(
          (dataRoot / "secrets").toNIO,
          p => p.getFileName.toString == ".otp" || p.toString.contains(s"${java.io.File.separator}.otp")
        )
        val extra = List("secrets-meta.json", "secrets-catalog.md").map(dataRoot / _).filter(os.isFile)
        (c1 + extra.size, b1 + extra.map(os.size).sum)
      case "db" =>
        val (c1, b1) = walkSize((dataRoot / "db" / "events").toNIO, _ => false)
        val counter = dataRoot / "db" / "seq" / "counter.json"
        if os.isFile(counter) then (c1 + 1, b1 + os.size(counter)) else (c1, b1)
      case other =>
        walkSize((dataRoot / other).toNIO, _ => false)

  private val FollowLinksOpts: java.util.Set[FileVisitOption] =
    java.util.EnumSet.of(FileVisitOption.FOLLOW_LINKS)

  private final case class WalkedFile(path: os.Path, sizeBytes: Long, mtimeMs: Long)

  /**
   * 单遍遍历目录下的常规文件（遵循 Windows junction / symlink），直接从 BasicFileAttributes
   * 取 size 与 mtime，避免对每个文件重复 stat；遇到损坏符号链接或瞬态不可读文件跳过不崩溃。
   */
  private def walkRegularFiles(dir: os.Path): List[WalkedFile] =
    if !os.isDir(dir) then Nil
    else
      val rootNio = dir.toNIO
      val buf = List.newBuilder[WalkedFile]
      val visitor = new SimpleFileVisitor[java.nio.file.Path]:
        override def visitFile(f: java.nio.file.Path, attrs: BasicFileAttributes): FileVisitResult =
          if attrs.isRegularFile then buf += WalkedFile(os.Path(f), attrs.size(), attrs.lastModifiedTime().toMillis)
          FileVisitResult.CONTINUE
        override def visitFileFailed(f: java.nio.file.Path, exc: java.io.IOException): FileVisitResult =
          FileVisitResult.CONTINUE
      try Files.walkFileTree(rootNio, FollowLinksOpts, Int.MaxValue, visitor)
      catch case _: Throwable => ()
      buf.result().sortBy(_.path.toString)

  private def walkSize(dir: java.nio.file.Path, skipDirOrFile: java.nio.file.Path => Boolean): (Int, Long) =
    if !Files.isDirectory(dir) then (0, 0L)
    else
      var count = 0
      var total = 0L
      val visitor = new SimpleFileVisitor[java.nio.file.Path]:
        override def preVisitDirectory(
          d: java.nio.file.Path,
          attrs: BasicFileAttributes
        ): FileVisitResult =
          if d != dir && skipDirOrFile(d) then FileVisitResult.SKIP_SUBTREE
          else FileVisitResult.CONTINUE
        override def visitFile(
          f: java.nio.file.Path,
          attrs: BasicFileAttributes
        ): FileVisitResult =
          if attrs.isRegularFile && !skipDirOrFile(f) then
            count += 1
            total += attrs.size()
          FileVisitResult.CONTINUE
        override def visitFileFailed(f: java.nio.file.Path, exc: java.io.IOException): FileVisitResult =
          FileVisitResult.CONTINUE
      try Files.walkFileTree(dir, FollowLinksOpts, Int.MaxValue, visitor)
      catch case _: Throwable => ()
      (count, total)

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
    overrideBytes: Option[Array[Byte]] = None,
    sizeBytes: Option[Long] = None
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
          if opts.dryRun then
            val size = sf.overrideBytes.map(_.length.toLong).orElse(sf.sizeBytes).getOrElse {
              try Files.size(sf.sourcePath.toNIO)
              catch case _: Throwable => 0L
            }
            itemsBuilder += ManifestItem(sf.archivePath, sf.category, size, "")
          else
            val bytes = sf.overrideBytes.getOrElse(Files.readAllBytes(sf.sourcePath.toNIO))
            val sha = sha256Hex(bytes)
            val mtime =
              try Files.getLastModifiedTime(sf.sourcePath.toNIO).toMillis
              catch case _: Throwable => 0L
            itemsBuilder += ManifestItem(sf.archivePath, sf.category, bytes.length.toLong, sha)
            entriesBuilder += TarGzArchive.ArchiveEntry(sf.archivePath, bytes, mtime)
        }

        var encryptionMeta: Option[EncryptionMeta] = None
        if opts.dryRun then
          secretStaged.foreach { sf =>
            val size = sf.sizeBytes.getOrElse {
              try Files.size(sf.sourcePath.toNIO)
              catch case _: Throwable => 0L
            }
            itemsBuilder += ManifestItem(sf.archivePath, "secrets", size, "")
          }
        else
          val passRes = opts.passphraseProvider match
            case Some(fn) => fn()
            case None => Left("Passphrase is required for stand pack (provide --passphrase-file or run interactively)")
          val passChars = passRes match
            case Right(chars) => chars
            case Left(err) => return Left(err)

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
                itemsBuilder += ManifestItem(
                  SecretsBundleFileName,
                  "secrets",
                  encBytes.length.toLong,
                  sha256Hex(encBytes)
                )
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

        val measuredInventory = measureInventoryForPack(dataRoot, items, opts.allSessions)

        if opts.dryRun then
          Right(
            PackResult(
              dryRun = true,
              outputPath = None,
              archiveBytes = 0L,
              manifest = manifest,
              categories = categories,
              inventory = measuredInventory
            )
          )
        else
          val manifestBytes = manifest.asJson.spaces2.getBytes(StandardCharsets.UTF_8)
          val allEntries =
            TarGzArchive.ArchiveEntry(ManifestFileName, manifestBytes, opts.nowMs) :: entriesBuilder.result()
          TarGzArchive.write(opts.outputPath, allEntries)
          val archiveBytes = if os.exists(opts.outputPath) then os.size(opts.outputPath) else 0L
          Right(
            PackResult(
              dryRun = false,
              outputPath = Some(opts.outputPath),
              archiveBytes = archiveBytes,
              manifest = manifest,
              categories = categories,
              inventory = measuredInventory
            )
          )
      catch case e: Exception => Left(s"stand pack failed: ${e.getMessage}")

  private def readDeviceIdReadOnly(dataRoot: os.Path): Option[String] =
    val p = dataRoot / "device.json"
    if !os.isFile(p) then None
    else
      try
        val raw = os.read(p)
        io.circe.parser
          .parse(raw)
          .toOption
          .flatMap(_.hcursor.get[String]("deviceId").toOption)
          .map(_.trim)
          .filter(_.nonEmpty)
      catch case _: Throwable => None

  private def readSecretsMetadataReadOnly(dataRoot: os.Path): List[SecretMetaEntry] =
    val secretsDir = dataRoot / "secrets"
    if !os.isDir(secretsDir) then Nil
    else
      try
        import cats.effect.unsafe.implicits.global
        SecretsStore(dataRoot).list().unsafeRunSync() match
          case Right(entries) => entries.map(e => SecretMetaEntry(e.name, e.description, e.mtime))
          case Left(_) => Nil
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
          val sz =
            try Some(Files.size(p.toNIO))
            catch case _: Throwable => None
          out += StagedFile(s"secrets/$name", "secrets", p, sizeBytes = sz)
      }
      val askUserDir = secretsDir / ".askuser"
      if os.isDir(askUserDir) then
        walkRegularFiles(askUserDir).foreach { wf =>
          val f = wf.path
          if !f.last.endsWith(".tmp") && !f.last.startsWith(".") then
            val rel = f.relativeTo(askUserDir).segments.mkString("/")
            out += StagedFile(s"secrets/.askuser/$rel", "secrets", f, sizeBytes = Some(wf.sizeBytes))
        }
    addIfFile(dataRoot / "secrets-meta.json", "secrets", "secrets-meta.json", out)
    addIfFile(dataRoot / "secrets-catalog.md", "secrets", "secrets-catalog.md", out)
    val ltSecretsDir = dataRoot / "lt-secrets"
    if os.isDir(ltSecretsDir) then
      walkRegularFiles(ltSecretsDir).foreach { wf =>
        val f = wf.path
        if !f.last.endsWith(".tmp") && !f.last.startsWith(".") then
          val rel = f.relativeTo(ltSecretsDir).segments.mkString("/")
          out += StagedFile(s"lt-secrets/$rel", "secrets", f, sizeBytes = Some(wf.sizeBytes))
      }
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
              else if os.isFile(askSub) then
                out += StagedFile(s"uploads/${entry.last}/${askSub.last}", "uploads", askSub)
          }
      }

    val toolResultsDir = dataRoot / "tool-results"
    if os.isDir(toolResultsDir) then
      os.list(toolResultsDir).sortBy(_.last).foreach { entry =>
        if os.isDir(entry) && includedSessionIds.contains(entry.last) then
          collectTree(entry, s"tool-results/${entry.last}", "tool-results", out)
      }

    // 4. 必带用户数据
    //    (forced exclusions: device.json, neblink/* except neblink/captures/*, auth.json, daemons.json, .pid*,
    //     device-zone-lock/, portal-uplink-deadletter/, layout.json, active-account, accounts/, pending-claim/,
    //     search-index/, delegate-index/, wiki-index/, logs/)
    addIfFile(dataRoot / "ask" / "index.json", "ask", "ask/index.json", out)
    addIfFile(dataRoot / "tasks-v2.json", "tasks", "tasks-v2.json", out)
    collectTree(dataRoot / "tasks", "tasks", "tasks", out)
    collectTreeFiltered(dataRoot / "scheduled-tasks", "scheduled-tasks", "scheduled-tasks", out)(f =>
      f.last != ".scheduled-tasks.lock"
    )
    collectTree(dataRoot / "skills", "skills", "skills", out)
    collectTree(dataRoot / "delegates", "delegates", "delegates", out)
    collectTree(dataRoot / "chains", "chains", "chains", out)
    collectDbDir(dataRoot, opts.dryRun, out)
    collectSqliteDir(dataRoot / "memory-db", "memory-db", "memory-db", opts.dryRun, out)
    collectSqliteDir(dataRoot / "structured-memory", "structured-memory", "structured-memory", opts.dryRun, out)
    collectSqliteDir(dataRoot / "social-db", "social-db", "social-db", opts.dryRun, out)
    collectTree(dataRoot / "profile-db", "profile-db", "profile-db", out)
    collectTree(dataRoot / "plugins", "plugins", "plugins", out)
    collectTree(dataRoot / "weekly-report", "config", "weekly-report", out)
    collectTree(dataRoot / "captures", "captures", "captures", out)
    collectTree(dataRoot / "neblink" / "captures", "neblink/captures", "captures", out)
    collectTree(dataRoot / "usage-records", "usage-records", "usage-records", out)
    collectTree(dataRoot / "checkin-records", "checkin-records", "checkin-records", out)
    collectTree(dataRoot / "media", "media", "media", out)
    collectTree(dataRoot / "plots", "plots", "plots", out)
    collectTree(dataRoot / "docs", "docs", "docs", out)
    collectTree(dataRoot / "general", "general", "general", out)
    collectTree(dataRoot / "agents", "agents", "agents", out)
    collectTree(dataRoot / "bots", "bots", "bots", out)
    List(
      "config.json",
      "nebflow.json",
      "stand.json",
      "models.json",
      "model-chains.json",
      "preferences.json",
      "Soul.md",
      "User.md",
      "friend-remarks.json",
      "profile-descriptions.json",
      "actor-watches.json"
    ).foreach { f =>
      addIfFile(dataRoot / f, "config", f, out)
    }

    // 5. 可选数据（随「包含全部历史后台会话」开关带入）
    if opts.allSessions then
      collectTree(dataRoot / "history", "history", "history", out)
      collectTree(dataRoot / "delegates-archive", "delegates-archive", "delegates-archive", out)
      collectTree(dataRoot / "delegate-attachments", "delegate-attachments", "delegate-attachments", out)
      collectTree(dataRoot / "social-media", "social-media", "social-media", out)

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
        io.circe.parser
          .parse(os.read(indexPath))
          .toOption
          .flatMap { json =>
            json.hcursor
              .downField("sessions")
              .as[List[SessionMeta]]
              .toOption
              .orElse(json.as[List[SessionMeta]].toOption)
          }
          .getOrElse(Nil)
          .map(m => m.id -> m)
          .toMap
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

      // Single-pass scan per session entry: compute mtimeMs, sizeBytes, and staged files together
      var mtimeMs = 0L
      var sizeBytes = 0L
      val stagedForSession = List.newBuilder[StagedFile]
      paths.foreach { p =>
        val nio = p.toNIO
        if Files.isDirectory(nio) then
          val dirMtime =
            try Files.getLastModifiedTime(nio).toMillis
            catch case _: Throwable => 0L
          if dirMtime > mtimeMs then mtimeMs = dirMtime
          val prefix = s"sessions/${p.last}"
          walkRegularFiles(p).foreach { wf =>
            sizeBytes += wf.sizeBytes
            if wf.mtimeMs > mtimeMs then mtimeMs = wf.mtimeMs
            val rel = wf.path.relativeTo(p).segments.mkString("/")
            stagedForSession += StagedFile(s"$prefix/$rel", "sessions", wf.path, sizeBytes = Some(wf.sizeBytes))
          }
        else if Files.isRegularFile(nio) then
          try
            val attrs = Files.readAttributes(nio, classOf[BasicFileAttributes])
            val sz = attrs.size()
            val mt = attrs.lastModifiedTime().toMillis
            sizeBytes += sz
            if mt > mtimeMs then mtimeMs = mt
            stagedForSession += StagedFile(s"sessions/${p.last}", "sessions", p, sizeBytes = Some(sz))
          catch case _: Throwable => ()
      }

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
        out ++= stagedForSession.result()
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
    if os.isFile(p) then
      val sz =
        try Some(Files.size(p.toNIO))
        catch case _: Throwable => None
      out += StagedFile(archivePath, category, p, sizeBytes = sz)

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
          walkRegularFiles(eventsDir).filter(wf => !wf.path.last.contains(".tmp-")).foreach { wf =>
            val f = wf.path
            val rel = f.relativeTo(dbDir).segments.mkString("/")
            val bytes = if dryRun then None else Some(Files.readAllBytes(f.toNIO))
            buf += StagedFile(s"db/$rel", "db", f, bytes, sizeBytes = Some(wf.sizeBytes))
          }
        val counterFile = dbDir / "seq" / "counter.json"
        if os.isFile(counterFile) then
          val bytes = if dryRun then None else Some(Files.readAllBytes(counterFile.toNIO))
          val sz =
            try Some(Files.size(counterFile.toNIO))
            catch case _: Throwable => None
          buf += StagedFile("db/seq/counter.json", "db", counterFile, bytes, sizeBytes = sz)
        buf.result()

      val staged = DbHost.peek(dataRoot.toNIO) match
        case Some(handle) if !dryRun => handle.withWriteGateSnapshot(_ => gather())
        case _ => gather()
      out ++= staged

  private def collectSqliteDir(
    dir: os.Path,
    archivePrefix: String,
    category: String,
    dryRun: Boolean,
    out: scala.collection.mutable.Builder[StagedFile, List[StagedFile]]
  ): Unit =
    if os.isDir(dir) then
      walkRegularFiles(dir).foreach { wf =>
        val f = wf.path
        val name = f.last.toLowerCase
        if name.endsWith(".db-wal") || name.endsWith(".db-shm") || name.endsWith(".db-journal") then
          () // Included transactionally via VACUUM INTO on the main .db file
        else
          val rel = f.relativeTo(dir).segments.mkString("/")
          if name.endsWith(".db") && !dryRun then
            val snapshotBytes = snapshotSqlite(f)
            out += StagedFile(
              s"$archivePrefix/$rel",
              category,
              f,
              Some(snapshotBytes),
              sizeBytes = Some(snapshotBytes.length.toLong)
            )
          else out += StagedFile(s"$archivePrefix/$rel", category, f, sizeBytes = Some(wf.sizeBytes))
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
      try Files.deleteIfExists(tmpOut)
      catch case _: Throwable => ()
      try Files.deleteIfExists(tmpDir)
      catch case _: Throwable => ()

  private def collectTree(
    dir: os.Path,
    archivePrefix: String,
    category: String,
    out: scala.collection.mutable.Builder[StagedFile, List[StagedFile]]
  ): Unit =
    collectTreeFiltered(dir, archivePrefix, category, out)(_ => true)

  private def collectTreeFiltered(
    dir: os.Path,
    archivePrefix: String,
    category: String,
    out: scala.collection.mutable.Builder[StagedFile, List[StagedFile]]
  )(pred: os.Path => Boolean): Unit =
    if os.isDir(dir) then
      walkRegularFiles(dir).filter(wf => pred(wf.path)).foreach { wf =>
        val f = wf.path
        val rel = f.relativeTo(dir).segments.mkString("/")
        out += StagedFile(s"$archivePrefix/$rel", category, f, sizeBytes = Some(wf.sizeBytes))
      }

end HostMigrationPack
