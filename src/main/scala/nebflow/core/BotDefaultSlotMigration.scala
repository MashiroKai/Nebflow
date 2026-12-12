package nebflow.core

import io.circe.Json
import io.circe.generic.semiauto.deriveEncoder
import io.circe.syntax.*
import nebflow.shared.{NebflowLogger, PathUtil}

/**
 * Bot 默认模型槽搬迁迁移（模型类与根 agent 身份解耦批，2026-12-11 拍板）。
 *
 * == 为什么需要 ==
 * 三类收敛批把模型类收敛成三类，但模型类仍住在根 agent 的家里：Bot 默认模型链写在
 * `agents/Nebula/agent.json` 的 `model` 键里。`agents/Nebula/` **不是模型槽**——它是
 * 根 agent 的家（`agent.json` 的 `name`/`displayName`/`identityUpdatedAt`，同目录
 * `system.md`/`memory.md`/`avatar`/`projects/`）。一个目录同时承载「身份」与「模型」
 * 两个真相面，改名/改模型互相污染。本批把模型类搬进独立槽目录
 * `agents/bot-default/`（只有模型链，没有实体身份），根身份目录一字不动。
 *
 * == 做什么 ==
 *   - 只搬**模型字段**（[[ModelFields]]：`model` / `modelChain` / `preferredModel` /
 *     `fallbackModels`）到 `agents/bot-default/agent.json` 的 `model` 键；
 *   - 源文件 `agents/Nebula/agent.json` 剥离这些字段，**其余字段（`name` /
 *     `displayName` / `identityUpdatedAt` / 任意插件字段…）原样保留**，JSON 对象以
 *     原子写回（[[AtomicJson]]）；**只碰 agent.json**——同目录的 `system.md` /
 *     `memory.md` / `avatar` / `projects/` 一个字节都不动；
 *   - 动手前把**原始字节逐字**（sha256 + sizeBytes 记录）备份进
 *     `<dataRoot>/migrations/bot-default-slot/<timestamp>-<epochMs>/<role>/agent.json`，
 *     并生成 `manifest.json`（schemaVersion / migratedAt / epochMs / dataRoot /
 *     entries / rollbackNote）；[[restoreFromAudit]] 可据此逐字节回滚
 *     （目标槽迁移前不存在 ⇒ 回滚时删除该文件，恢复「无此槽」原状）。
 *
 * == 幂等与降级 ==
 * 幂等：二次启动时源文件已无模型字段 ⇒ `status = "already-clean"`，不写文件、不建
 * 审计目录（`auditDir = None`）。源文件缺席 ⇒ `"skipped-missing"`。JSON 解析失败
 * ⇒ `"skipped-unreadable"`（保守：不改写读不懂的文件）。
 *
 * 目标槽若**已经有非空模型链**（用户先在新槽配过），迁移**不覆盖**它——只剥源字段，
 * 目标条目记 `"target-kept"`。「用户显式设置」永远赢过「历史搬迁」。
 *
 * 失败不阻断启动：[[runAtBoot]] 由 [[GatewayMain]] 在 try 里调用，任何异常只记日志。
 */
object BotDefaultSlotMigration:

  private val logger = NebflowLogger.forName("nebflow.core.BotDefaultSlotMigration")

  /** 模型类的历史家（根 agent 目录——本迁移只从它**搬走**模型字段）。 */
  val SourceRole: String = "Nebula"

  /** 模型类的规范槽目录（单点 = [[ModelRoles.BotDefaultSlot]]）。 */
  val TargetRole: String = ModelRoles.BotDefaultSlot

  /** 源 `agent.json` 里的模型字段（都要搬走；其余字段一律保留）。 */
  val ModelFields: Set[String] = Set("model", "modelChain", "preferredModel", "fallbackModels")

  /** 单条审计记录（`originalPath` 为 dataRoot 相对路径，正斜杠）。 */
  final case class Entry(
    role: String,
    originalPath: String,
    backupPath: Option[String],
    sha256: Option[String],
    sizeBytes: Long,
    movedFields: List[String],
    status: String,
    /** 迁移前该文件是否存在（回滚据此决定「复原字节」还是「删除新建文件」）。 */
    existedBefore: Boolean
  )

  /** 迁移结果（同时是 manifest.json 的主体）。 */
  final case class MigrationReport(
    schemaVersion: Int,
    migratedAt: String,
    epochMs: Long,
    dataRoot: String,
    auditDir: Option[String],
    entries: List[Entry]
  )

  given io.circe.Encoder[Entry] = deriveEncoder[Entry]
  given io.circe.Decoder[Entry] = io.circe.generic.semiauto.deriveDecoder[Entry]
  given io.circe.Encoder[MigrationReport] = deriveEncoder[MigrationReport]

  val SchemaVersion: Int = 1

  private val RootRel = "migrations/bot-default-slot"

  private val RollbackNote: String =
    "Restore both agent.json files byte-for-byte: " +
      "BotDefaultSlotMigration.restoreFromAudit(<auditDir>). " +
      "The audit directory keeps the pre-migration bytes verbatim (sha256 in entries); " +
      "an entry with existedBefore=false had no file before and is deleted on rollback."

  // 状态值（manifest/日志同一套字面量）
  private val StatusMissing = "skipped-missing"
  private val StatusClean = "already-clean"
  private val StatusUnreadable = "skipped-unreadable"
  private val StatusMigrated = "migrated"
  private val StatusTargetKept = "target-kept"

  /**
   * 迁移入口：把 `agents/Nebula/agent.json` 的模型字段搬到 `agents/bot-default/agent.json`。
   * 没有模型字段需要搬时不建审计目录（`auditDir = None`）、不写盘。
   */
  def migrate(dataRoot: os.Path): MigrationReport =
    val epochMs = System.currentTimeMillis()
    val migratedAt = java.time.format.DateTimeFormatter
      .ofPattern("yyyy-MM-dd'T'HH:mm:ssXXX")
      .format(java.time.OffsetDateTime.now())
    val sourceFile = dataRoot / "agents" / SourceRole / "agent.json"
    val targetFile = dataRoot / "agents" / TargetRole / "agent.json"
    val inspected = inspect(sourceFile)
    inspected.status match
      case StatusPending =>
        val auditDir = dataRoot / os.RelPath(
          RootRel
        ) / s"${java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss").format(java.time.LocalDateTime.now())}-$epochMs"
        os.makeDir.all(auditDir)
        val sourceBackup = auditDir / SourceRole / "agent.json"
        os.makeDir.all(sourceBackup / os.up)
        os.write.over(sourceBackup, inspected.bytes, createFolders = true) // 原始字节逐字留存（取证面）
        val targetBefore =
          if os.exists(targetFile) && os.isFile(targetFile) then
            val bytes = os.read.bytes(targetFile)
            val backup = auditDir / TargetRole / "agent.json"
            os.makeDir.all(backup / os.up)
            os.write.over(backup, bytes, createFolders = true)
            Some((bytes, backup))
          else None
        val targetJson = targetBefore
          .flatMap { case (b, _) =>
            io.circe.parser.parse(new String(b, java.nio.charset.StandardCharsets.UTF_8)).toOption
          }
          .filter(_.isObject)
          .getOrElse(Json.obj())
        val targetHasOwnChain = chainOf(targetJson).exists(hasChain)
        val movedChain = chainOf(inspected.json)
        val targetUpdated =
          if targetHasOwnChain || movedChain.isEmpty then targetJson
          else
            val withoutModel = stripModelFields(targetJson)
            withoutModel.deepMerge(
              Json.obj(
                "model" -> movedChain.get.asJson,
                "name" -> Json.fromString(TargetRole)
              )
            )
        if targetUpdated != targetJson then AtomicJson.writeSync(targetFile, targetUpdated.noSpaces)
        val sourceUpdated = stripModelFields(inspected.json)
        AtomicJson.writeSync(sourceFile, sourceUpdated.noSpaces)
        val sourceEntry = Entry(
          role = SourceRole,
          originalPath = relativeTo(dataRoot, sourceFile),
          backupPath = Some(relativeTo(auditDir, sourceBackup)),
          sha256 = Some(sha256Hex(inspected.bytes)),
          sizeBytes = inspected.bytes.length.toLong,
          movedFields = inspected.presentFields,
          status = StatusMigrated,
          existedBefore = true
        )
        val targetEntry = Entry(
          role = TargetRole,
          originalPath = relativeTo(dataRoot, targetFile),
          backupPath = targetBefore.map { case (_, b) => relativeTo(auditDir, b) },
          sha256 = targetBefore.map { case (b, _) => sha256Hex(b) },
          sizeBytes = targetBefore.map { case (b, _) => b.length.toLong }.getOrElse(0L),
          movedFields = if targetHasOwnChain then Nil else movedChain.map(_ => List("model")).getOrElse(Nil),
          status = if targetHasOwnChain then StatusTargetKept else StatusMigrated,
          existedBefore = targetBefore.isDefined
        )
        val report =
          MigrationReport(
            SchemaVersion,
            migratedAt,
            epochMs,
            dataRoot.toString,
            Some(auditDir.toString),
            List(sourceEntry, targetEntry)
          )
        val manifest = migrationManifest(report)
        AtomicJson.writeSync(auditDir / "manifest.json", manifest.spaces2)
        logger.infoSync(
          s"bot-default slot migration: model fields '${inspected.presentFields.mkString(",")}' moved " +
            s"$SourceRole -> $TargetRole (audit: $auditDir)"
        )
        report
      case other =>
        MigrationReport(
          SchemaVersion,
          migratedAt,
          epochMs,
          dataRoot.toString,
          None,
          List(
            Entry(
              role = SourceRole,
              originalPath = relativeTo(dataRoot, sourceFile),
              backupPath = None,
              sha256 = Option.when(inspected.bytes.nonEmpty)(sha256Hex(inspected.bytes)),
              sizeBytes = inspected.bytes.length.toLong,
              movedFields = Nil,
              status = other,
              existedBefore = inspected.bytes.nonEmpty
            )
          )
        )

  /**
   * 从审计目录逐字节回滚（`BotDefaultSlotMigration.restoreFromAudit(<auditDir>)` 是用户面回滚入口）。
   *
   * @return 实际复原/删除的文件数（备份缺席/路径越界/解析失败的条目跳过并 WARN）
   */
  def restoreFromAudit(auditDir: os.Path): Int =
    val manifestPath = auditDir / "manifest.json"
    if !os.exists(manifestPath) then
      logger.warnSync(s"bot-default slot restore: no manifest at $manifestPath")
      0
    else
      io.circe.parser.parse(os.read(manifestPath)).toOption match
        case None =>
          logger.warnSync(s"bot-default slot restore: unreadable manifest $manifestPath")
          0
        case Some(json) =>
          val rootOpt = json.hcursor.downField("dataRoot").as[String].toOption.map(os.Path(_))
          val entries = json.hcursor.downField("entries").as[List[Entry]].getOrElse(Nil)
          var restored = 0
          entries.foreach { entry =>
            val targetOpt = resolveOriginal(rootOpt, entry.originalPath)
            (targetOpt, entry.backupPath, entry.existedBefore) match
              case (None, _, _) =>
                logger.warnSync(
                  s"bot-default slot restore: '${entry.role}' has unusable originalPath '${entry.originalPath}'"
                )
              case (Some(target), Some(backupRel), _) =>
                val backup = auditDir / os.RelPath(backupRel)
                if os.exists(backup) && os.isFile(backup) then
                  try
                    os.write.over(target, os.read.bytes(backup), createFolders = true)
                    restored += 1
                    logger.infoSync(s"bot-default slot restore: '${entry.role}' <- $backup")
                  catch
                    case e: Exception =>
                      logger.warnSync(s"bot-default slot restore: '${entry.role}' failed: ${e.getMessage}")
                else logger.warnSync(s"bot-default slot restore: '${entry.role}' backup missing at $backup")
              case (Some(target), None, false) =>
                // 迁移前该文件不存在 ⇒ 回滚即删除（恢复「无此槽」原状）
                if os.exists(target) then
                  try
                    os.remove(target)
                    restored += 1
                    logger.infoSync(s"bot-default slot restore: '${entry.role}' removed (did not exist before)")
                  catch
                    case e: Exception =>
                      logger.warnSync(s"bot-default slot restore: '${entry.role}' remove failed: ${e.getMessage}")
              case (Some(_), None, true) => () // 未搬迁过的条目：无可复原物
          }
          restored

  /** 启动腿：跑迁移并记录摘要（失败由调用方兜住，绝不阻断启动）。 */
  def runAtBoot(dataRoot: os.Path = PathUtil.dataRoot): Unit =
    val report = migrate(dataRoot)
    val migrated = report.entries.count(_.status == StatusMigrated)
    val kept = report.entries.count(_.status == StatusTargetKept)
    val clean = report.entries.count(_.status == StatusClean)
    val missing = report.entries.count(_.status == StatusMissing)
    val unreadable = report.entries.count(_.status == StatusUnreadable)
    val summary =
      s"bot-default slot migration: migrated=$migrated target-kept=$kept already-clean=$clean " +
        s"missing=$missing unreadable=$unreadable audit=${report.auditDir.getOrElse("-")}"
    if migrated > 0 then logger.infoSync(summary) else logger.debugSync(summary)

  // ── inspection ────────────────────────────────────────────────────────────

  private val StatusPending = "pending-migrate"

  private final case class Inspection(
    file: os.Path,
    bytes: Array[Byte],
    json: Json,
    presentFields: List[String],
    status: String
  )

  /** 只读检查源文件（本步骤绝不写盘）。 */
  private def inspect(file: os.Path): Inspection =
    if !os.exists(file) || !os.isFile(file) then Inspection(file, Array.emptyByteArray, Json.obj(), Nil, StatusMissing)
    else
      val bytes =
        try os.read.bytes(file)
        catch
          case e: Exception =>
            logger.warnSync(s"bot-default slot migration: cannot read $file: ${e.getMessage}")
            Array.emptyByteArray
      val parsed =
        if bytes.isEmpty then None
        else
          io.circe.parser
            .parse(new String(bytes, java.nio.charset.StandardCharsets.UTF_8))
            .toOption
            .filter(_.isObject)
      parsed match
        case None => Inspection(file, bytes, Json.obj(), Nil, StatusUnreadable)
        case Some(json) =>
          val present = ModelFields.toList.filter(f => json.asObject.exists(_.contains(f))).sorted
          Inspection(file, bytes, json, present, if present.isEmpty then StatusClean else StatusPending)

  // ── helpers ───────────────────────────────────────────────────────────────

  /** 历史模型字段 → 规范链对象（`model` 优先，其次 `modelChain`，再其次 `preferredModel` + `fallbackModels`）。 */
  private def chainOf(json: Json): Option[AgentModelJson] =
    val cursor = json.hcursor
    val direct = cursor
      .downField("model")
      .focus
      .filter(_.isObject)
      .orElse(cursor.downField("modelChain").focus.filter(_.isObject))
    direct
      .flatMap { node =>
        val preferred = node.hcursor.downField("preferred").as[Option[String]].toOption.flatten
        val fallbacks = node.hcursor.downField("fallbacks").as[Option[List[String]]].toOption.flatten.getOrElse(Nil)
        Option.when(preferred.exists(_.trim.nonEmpty) || fallbacks.nonEmpty)(AgentModelJson(preferred, fallbacks))
      }
      .orElse {
        val preferred = cursor.downField("preferredModel").as[Option[String]].toOption.flatten
        val fallbacks = cursor.downField("fallbackModels").as[Option[List[String]]].toOption.flatten.getOrElse(Nil)
        Option.when(preferred.exists(_.trim.nonEmpty) || fallbacks.nonEmpty)(AgentModelJson(preferred, fallbacks))
      }

  private def hasChain(c: AgentModelJson): Boolean = c.preferred.exists(_.trim.nonEmpty) || c.fallbacks.nonEmpty

  /** 链的最小 JSON 形（与 `AgentModelConfig` 的同名字段逐字对齐）。 */
  private final case class AgentModelJson(preferred: Option[String], fallbacks: List[String])

  private object AgentModelJson:

    given io.circe.Encoder[AgentModelJson] = io.circe.Encoder.instance { c =>
      Json.obj("preferred" -> c.preferred.asJson, "fallbacks" -> c.fallbacks.asJson)
    }

  /** 剥离模型字段，保留对象里其余全部字段（非对象/解码异常 ⇒ 原样返回）。 */
  private def stripModelFields(json: Json): Json =
    json.asObject
      .map(obj => Json.fromJsonObject(obj.filter { case (k, _) => !ModelFields.contains(k) }))
      .getOrElse(json)

  /** manifest 主体（schemaVersion 恒定写入，便于未来演进判据）。 */
  private def migrationManifest(report: MigrationReport): Json =
    report.asJson.deepMerge(
      Json.obj(
        "schemaVersion" -> SchemaVersion.asJson,
        "rollbackNote" -> Json.fromString(RollbackNote)
      )
    )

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

end BotDefaultSlotMigration
