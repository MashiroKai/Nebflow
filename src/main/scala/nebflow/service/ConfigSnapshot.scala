package nebflow.service

import cats.effect.IO
import io.circe.parser.parse
import nebflow.shared.{Branding, PathUtil}
import os.Path

/**
 * Manages config file snapshots for crash recovery.
 * Saves a backup on every successful config load/update.
 * Restores from latest valid snapshot when config is corrupted.
 */
object ConfigSnapshot:
  // def (not val): dataRoot must resolve per access (test isolation), and
  // the backup dir follows a migrated data root.
  private def backupDir: Path = PathUtil.dataRoot / "backups"
  private val MaxSnapshots = 5

  /**
   * Snapshot file prefix — matches the brand config name and the historical
   * name (pre-rename snapshots stay restorable). The legacy spelling comes from
   * the single source [[nebflow.shared.PathUtil.LegacyConfigFileName]], never a
   * literal at a new call site (config-single-source batch 2026-11-05).
   */
  private def snapshotPrefixes: List[String] =
    List(Branding.configFileName + ".", nebflow.shared.PathUtil.LegacyConfigFileName + ".")

  /** Save current config as a timestamped snapshot. */
  def save(): IO[Unit] = IO.blocking {
    val configPath = nebflow.shared.Config.DefaultConfigPath
    if !os.exists(configPath) then ()
    else
      os.makeDir.all(backupDir)
      val ts = java.time.LocalDateTime
        .now()
        .format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
      val snapshot = backupDir / s"${Branding.configFileName}.$ts"
      // Never copy a legacy inline provider credential to a new snapshot.
      // Convert first; the snapshot remains recoverable through the same references.
      val source = parse(os.read(configPath))
        .fold(_ => throw new IllegalArgumentException("Cannot snapshot invalid configuration"), identity)
      val converted = ConfigService.persistSearchCredentials(ConfigService.persistProviderCredentials(source))
      nebflow.core.AtomicJson.writeSyncRestricted(snapshot, converted.spaces2)
      prune()
  }

  /**
   * Restore the latest valid snapshot to config path. Returns true if restored.
   *
   * 2026-09-07 插件信任持久化修复（防御纵深）：收窄触发条件——只在当前配置
   * **真正损坏（非法 JSON / 不可读）** 时恢复。一个「合法 JSON 但字段不全」的
   * 配置（如冷启动种子写入的 plugins.trust 对象、无 llm 节）**不是**损坏——用
   * 陈旧 {} 快照打回会摧毁这段时间的可信写入（信任表 / 已配置 provider 等）。
   * 该形态现可被 Config.loadServiceConfig 正常解码（llm 缺省），恢复仅兜底真
   * 损坏文件。
   */
  private val logger = nebflow.shared.NebflowLogger.forName("nebflow.config")

  private[service] final case class SnapshotRestoreResult(
    restored: Boolean,
    unreadableConfig: Boolean = false,
    warnings: List[String] = Nil
  )

  def restoreLatest(): IO[Boolean] =
    restoreLatestWith(warn = msg => logger.warnSync(msg)).map(_.restored)

  private[service] def restoreLatestWith(
    readText: Path => String = p => os.read(p),
    warn: String => Unit = _ => ()
  ): IO[SnapshotRestoreResult] = IO.blocking {
    // Corrupt check goes through the READ face (legacy-name fallback); the
    // restore itself is a WRITE, so it always lands on the canonical name.
    val configPath = PathUtil.configJsonReadPath(PathUtil.dataRoot)
    val writePath = PathUtil.configJsonWritePath(PathUtil.dataRoot)
    val warns = scala.collection.mutable.ListBuffer.empty[String]
    def emitWarn(msg: String): Unit =
      warns += msg
      warn(msg)

    // 当前配置是否真损坏（而非「合法 JSON、只是字段不全」，也非「不可读」）。
    enum ConfigState:
      case Healthy
      case Corrupt
      case Unreadable(reason: String)

    val state: ConfigState =
      if !os.exists(configPath) then ConfigState.Healthy
      else
        try
          if parse(readText(configPath)).isLeft then ConfigState.Corrupt
          else ConfigState.Healthy
        catch
          case e: Exception =>
            val msg =
              s"当前配置不可读 (config unreadable): ${configPath.last} (${e.getClass.getSimpleName}: ${Option(e.getMessage).getOrElse("")})"
            ConfigState.Unreadable(msg)

    state match
      case ConfigState.Healthy =>
        SnapshotRestoreResult(restored = false)
      case ConfigState.Unreadable(msg) =>
        emitWarn(msg)
        SnapshotRestoreResult(restored = false, unreadableConfig = true, warnings = warns.toList)
      case ConfigState.Corrupt =>
        val chosen = snapshots().iterator
          .flatMap { snap =>
            try
              val content = readText(snap)
              parse(content) match
                case Right(_) => Some(snap)
                case Left(err) =>
                  emitWarn(
                    s"跳过无法解析的配置快照 ${snap.last} (${err.getClass.getSimpleName}: ${err.message})"
                  )
                  None
            catch
              case e: Exception =>
                emitWarn(
                  s"跳过不可读的配置快照 ${snap.last} (${e.getClass.getSimpleName}: ${Option(e.getMessage).getOrElse("")})"
                )
                None
          }
          .nextOption()

        chosen match
          case Some(snap) =>
            os.copy.over(snap, writePath, createFolders = true)
            SnapshotRestoreResult(restored = true, warnings = warns.toList)
          case None =>
            SnapshotRestoreResult(restored = false, warnings = warns.toList)
  }

  /**
   * List all snapshots, newest first.
   *
   * cfgwrite ⑤（2026-12-01）：写残迹 tmp **不是**快照——快照失败的 tmp 名形
   * `stand.json.<ts>.tmp.<uuid>` 与真快照同前缀（`stand.json.`），修前被
   * [[prune]] 当快照计入 MaxSnapshots=5 配额：负控环境里 5 枚滞留 tmp 就能把
   * 真实恢复快照挤出配额（rev2 报告 ③-1，隔离 home 实测）；[[restoreLatest]]
   * 也不得选中 tmp。清理残迹本身是另一条腿（[[cleanupStaleTmps]]），prune
   * 只负责「配额只数真快照」。
   */
  def snapshots(): Seq[Path] =
    if !os.exists(backupDir) then Seq.empty
    else
      os.list(backupDir)
        .filter(p => snapshotPrefixes.exists(p.last.startsWith))
        .filterNot(p => nebflow.core.AtomicJson.isTmpResidue(p.last))
        .sortBy(_.last)
        .reverse

  /**
   * 滞留写残迹清理入口（cfgwrite ⑤）：数据根层 + backups/ 一起清。启动腿
   * （GatewayMain boot，Try+warn）与保存成功腿（ConfigService.updateConfig
   * Right，best-effort）共用；清理语义单源 =
   * [[nebflow.core.AtomicJson.cleanupStaleTmp]]（本函数只定「清哪些目录」）。
   * 返回清除件数。
   */
  def cleanupStaleTmps(): Int =
    val root = PathUtil.dataRoot
    nebflow.core.AtomicJson.cleanupStaleTmp(root) +
      nebflow.core.AtomicJson.cleanupStaleTmp(backupDir)

  /** Keep only the latest MaxSnapshots. */
  private def prune(): Unit =
    val all = snapshots()
    if all.length > MaxSnapshots then
      all
        .drop(MaxSnapshots)
        .foreach(s =>
          try os.remove(s)
          catch case _ => ()
        )
end ConfigSnapshot
