package nebflow.core

import io.circe.Json
import io.circe.generic.semiauto.{deriveDecoder, deriveEncoder}
import io.circe.syntax.*
import nebflow.shared.{NebflowLogger, PathUtil}

/**
 * 退役 sidecar 模型字段迁移（会话模型三类收敛批，2026-12-11 拍板）。
 *
 * [[ModelRoles]] 把定模型面收敛成三类 —— 主会话（`Nebula`）/ 子智能体（`subagent`）/
 * 辅助小模型（`small-llm`）。原 `kernel` / `node` / `project-dispatcher` / 执行 agent
 * （`nebflow`）四类已从**运行时定模型**彻底退役：引擎不再读取它们的 `agent.json` 模型
 * 字段（[[ModelRoles]] 注释：「盘上若遗留旧 …/agent.json，不报错、不删改，但运行时不再
 * 读取」）。「不删改」只保证不炸面；遗留的模型字段仍是**第二真相**：用户改完三类槽后
 * 旧槽里那串模型照样在盘上显示（面板/设置页读面以外的任何读盘者都可能被误导），且
 * 无人再写它 ⇒ 永久滞留。
 *
 * 本迁移做的是**一次性、可回滚、取证齐全**的收尾：
 *   - 只在这四类槽的 `agents/<role>/agent.json` 存有模型字段
 *     （[[ModelFields]]：`model` / `modelChain` / `preferredModel` / `fallbackModels`）时动手；
 *   - 动手前把**原始字节逐字**（sha256 + sizeBytes 记录）备份进
 *     `<dataRoot>/migrations/retired-sidecar-models/<timestamp>-<epochMs>/<role>/agent.json`；
 *   - 只剥离上述模型字段，其它字段（`name` / `persona` / `enabled` / 任意插件字段…）
 *     原样保留，JSON 对象以原子写回（[[AtomicJson]]）；**只碰 agent.json**——
 *     同目录的 `system.md` 等文件一个字节都不动；
 *   - 生成 `manifest.json`（migratedAt / epochMs / dataRoot / entries / rollbackNote），
 *     [[restoreFromAudit]] 可据此逐字节回滚。
 *
 * 幂等：二次启动时四类槽的 agent.json 已无模型字段 ⇒ `status = "already-clean"`，
 * 不写文件、不建审计目录（`auditDir = None`）。文件缺席 ⇒ `"skipped-missing"`。
 * JSON 解析失败 ⇒ `"skipped-unreadable"`（保守：不改写读不懂的文件）。
 */
object RetiredSidecarModelMigration:

  private val logger = NebflowLogger.forName("nebflow.core.RetiredSidecarModelMigration")

  /** 已从运行时定模型退役的 sidecar 槽（盘上可能仍有遗留 `agent.json`）。 */
  val RetiredRoles: List[String] = List("kernel", "node", "project-dispatcher", "nebflow")

  /** 退役槽 `agent.json` 里的模型字段（都要剥离；其余字段一律保留）。 */
  val ModelFields: Set[String] = Set("model", "modelChain", "preferredModel", "fallbackModels")

  /** 单条审计记录。`originalPath` 为 dataRoot 相对路径（正斜杠），`backupPath` 为审计目录内相对路径。 */
  final case class Entry(
      role: String,
      originalPath: String,
      backupPath: Option[String],
      sha256: Option[String],
      sizeBytes: Long,
      strippedFields: List[String],
      status: String
  )

  /** 迁移结果（同时是 manifest.json 的主体）。 */
  final case class MigrationReport(
      migratedAt: String,
      epochMs: Long,
      dataRoot: String,
      auditDir: Option[String],
      entries: List[Entry]
  )

  given io.circe.Encoder[Entry] = deriveEncoder[Entry]
  given io.circe.Decoder[Entry] = deriveDecoder[Entry]
  given io.circe.Encoder[MigrationReport] = deriveEncoder[MigrationReport]

  private val RootRel = "migrations/retired-sidecar-models"

  private val RollbackNote: String =
    "Restore every stripped agent.json byte-for-byte: " +
      "RetiredSidecarModelMigration.restoreFromAudit(<auditDir>). " +
      "The audit directory keeps the pre-migration bytes verbatim (sha256 in entries)."

  // 状态值（manifest/日志同一套字面量）
  private val StatusMissing = "skipped-missing"
  private val StatusClean = "already-clean"
  private val StatusUnreadable = "skipped-unreadable"
  private val StatusMigrated = "migrated"

  /**
   * 迁移入口：只剥离退役槽 agent.json 里的模型字段。
   * 没有任何文件需要迁移时不建审计目录（`auditDir = None`）、不写盘。
   */
  def migrate(dataRoot: os.Path): MigrationReport =
    val epochMs = System.currentTimeMillis()
    val migratedAt = java.time.format.DateTimeFormatter
      .ofPattern("yyyy-MM-dd'T'HH:mm:ssXXX")
      .format(java.time.OffsetDateTime.now())
    val inspected = inspect(dataRoot)
    val needMigration = inspected.filter(_.status == StatusPending)
    if needMigration.isEmpty then
      MigrationReport(migratedAt, epochMs, dataRoot.toString, None, inspected.map(toCleanEntry(dataRoot, _)))
    else
      val auditDir = dataRoot / os.RelPath(RootRel) / s"${
          java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss").format(java.time.LocalDateTime.now())
        }-$epochMs"
      os.makeDir.all(auditDir)
      val migratedEntries = needMigration.map { insp =>
        val backup = auditDir / insp.role / "agent.json"
        os.makeDir.all(backup / os.up)
        os.write.over(backup, insp.bytes, createFolders = true) // 原始字节逐字留存（取证面）
        val updated = stripModelFields(insp.json)
        AtomicJson.writeSync(insp.file, updated.noSpaces)
        logger.infoSync(
          s"retired sidecar model migration: '${insp.role}' stripped ${insp.presentFields.mkString(",")} " +
            s"(backup: ${backup.relativeTo(auditDir)})"
        )
        Entry(
          role = insp.role,
          originalPath = relativeTo(dataRoot, insp.file),
          backupPath = Some(relativeTo(auditDir, backup)),
          sha256 = Some(sha256Hex(insp.bytes)),
          sizeBytes = insp.bytes.length.toLong,
          strippedFields = insp.presentFields,
          status = StatusMigrated
        )
      }
      val entries = inspected.map { insp =>
        migratedEntries.find(_.role == insp.role).getOrElse(toCleanEntry(dataRoot, insp))
      }
      val report = MigrationReport(migratedAt, epochMs, dataRoot.toString, Some(auditDir.toString), entries)
      val manifest = report.asJson.deepMerge(Json.obj("rollbackNote" -> Json.fromString(RollbackNote)))
      AtomicJson.writeSync(auditDir / "manifest.json", manifest.spaces2)
      logger.infoSync(
        s"retired sidecar model migration: ${migratedEntries.size} sidecar(s) cleaned; audit at $auditDir"
      )
      report

  /**
   * 从审计目录逐字节回滚（`restoreFromAudit(<auditDir>)` 即用户面回滚入口）。
   *
   * @return 实际复原的文件数（备份缺席/路径越界/解析失败的条目跳过并 WARN）
   */
  def restoreFromAudit(auditDir: os.Path): Int =
    val manifestPath = auditDir / "manifest.json"
    if !os.exists(manifestPath) then
      logger.warnSync(s"retired sidecar model restore: no manifest at $manifestPath")
      0
    else
      io.circe.parser.parse(os.read(manifestPath)).toOption match
        case None =>
          logger.warnSync(s"retired sidecar model restore: unreadable manifest $manifestPath")
          0
        case Some(json) =>
          val rootOpt = json.hcursor.downField("dataRoot").as[String].toOption.map(os.Path(_))
          val entries = json.hcursor
            .downField("entries")
            .as[List[Entry]]
            .getOrElse(Nil)
          var restored = 0
          entries.foreach { entry =>
            entry.backupPath match
              case None => () // 未迁移过的条目（missing / already-clean）：无可复原物
              case Some(backupRel) =>
                val backup = auditDir / os.RelPath(backupRel)
                val targetOpt = resolveOriginal(rootOpt, entry.originalPath)
                (targetOpt, os.exists(backup) && os.isFile(backup)) match
                  case (Some(target), true) =>
                    try
                      os.write.over(target, os.read.bytes(backup), createFolders = true)
                      restored += 1
                      logger.infoSync(s"retired sidecar model restore: '${entry.role}' <- $backup")
                    catch
                      case e: Exception =>
                        logger.warnSync(s"retired sidecar model restore: '${entry.role}' failed: ${e.getMessage}")
                  case (None, _) =>
                    logger.warnSync(
                      s"retired sidecar model restore: '${entry.role}' has unusable originalPath '${entry.originalPath}'"
                    )
                  case (_, false) =>
                    logger.warnSync(s"retired sidecar model restore: '${entry.role}' backup missing at $backup")
          }
          restored

  /** 启动腿：跑迁移并记录摘要（失败由调用方兜住，绝不阻断启动）。 */
  def runAtBoot(dataRoot: os.Path = PathUtil.dataRoot): Unit =
    val report = migrate(dataRoot)
    val migrated = report.entries.filter(_.status == StatusMigrated)
    val missing = report.entries.count(_.status == StatusMissing)
    val clean = report.entries.count(_.status == StatusClean)
    val unreadable = report.entries.count(_.status == StatusUnreadable)
    val summary =
      s"retired sidecar model migration: migrated=${migrated.size} already-clean=$clean " +
        s"missing=$missing unreadable=$unreadable audit=${report.auditDir.getOrElse("-")}"
    if migrated.nonEmpty then logger.infoSync(summary) else logger.debugSync(summary)

  // ── inspection ────────────────────────────────────────────────────────────

  private val StatusPending = "pending-migrate"

  private final case class Inspection(
      role: String,
      file: os.Path,
      bytes: Array[Byte],
      json: Json,
      presentFields: List[String],
      status: String
  )

  /** 逐角色检查遗留 sidecar（只读：本步骤绝不写盘）。 */
  private def inspect(dataRoot: os.Path): List[Inspection] =
    RetiredRoles.map { role =>
      val file = dataRoot / "agents" / role / "agent.json"
      if !os.exists(file) || !os.isFile(file) then
        Inspection(role, file, Array.emptyByteArray, Json.obj(), Nil, StatusMissing)
      else
        val bytes =
          try os.read.bytes(file)
          catch
            case e: Exception =>
              logger.warnSync(s"retired sidecar model migration: cannot read $file: ${e.getMessage}")
              Array.emptyByteArray
        val parsed =
          if bytes.isEmpty then None
          else
            io.circe.parser
              .parse(new String(bytes, java.nio.charset.StandardCharsets.UTF_8))
              .toOption
              .filter(_.isObject)
        parsed match
          case None => Inspection(role, file, bytes, Json.obj(), Nil, StatusUnreadable)
          case Some(json) =>
            val present = ModelFields.toList.filter(f => json.asObject.exists(_.contains(f))).sorted
            Inspection(role, file, bytes, json, present, if present.isEmpty then StatusClean else StatusPending)
    }

  private def toCleanEntry(dataRoot: os.Path, insp: Inspection): Entry =
    Entry(
      role = insp.role,
      originalPath = relativeTo(dataRoot, insp.file),
      backupPath = None,
      sha256 = Option.when(insp.bytes.nonEmpty)(sha256Hex(insp.bytes)),
      sizeBytes = insp.bytes.length.toLong,
      strippedFields = Nil,
      status = insp.status
    )

  // ── helpers ───────────────────────────────────────────────────────────────

  /** 剥离模型字段，保留对象里其余全部字段（非对象/解码异常 ⇒ 原样返回）。 */
  private def stripModelFields(json: Json): Json =
    json.asObject
      .map(obj => Json.fromJsonObject(obj.filter { case (k, _) => !ModelFields.contains(k) }))
      .getOrElse(json)

  /** dataRoot 相对路径（正斜杠）；不在其下时退回绝对串。 */
  private def relativeTo(root: os.Path, path: os.Path): String =
    try path.relativeTo(root).toString.replace('\\', '/')
    catch case _: Exception => path.toString.replace('\\', '/')

  /** manifest 里 `dataRoot` + 相对 `originalPath` ⇒ 目标文件；越界拒绝。 */
  private def resolveOriginal(rootOpt: Option[os.Path], originalPath: String): Option[os.Path] =
    rootOpt.flatMap { root =>
      val rel = originalPath.replace('\\', '/')
      try
        val relPath = os.RelPath(rel)
        if relPath.ups > 0 then None else Some(root / relPath)
      catch case _: Exception => None
    }

  private def sha256Hex(bytes: Array[Byte]): String =
    java.security.MessageDigest
      .getInstance("SHA-256")
      .digest(bytes)
      .map(b => f"${b & 0xff}%02x")
      .mkString

end RetiredSidecarModelMigration
