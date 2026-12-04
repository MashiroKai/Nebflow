package nebflow.gateway

import cats.effect.IO
import cats.syntax.all.*
import fs2.io.file.{Files as Fs2Files, Path as Fs2Path}
import io.circe.Json
import io.circe.syntax.*
import nebflow.core.migration.{HostMigrationApply, HostMigrationPack}
import nebflow.core.root.AccountRoot
import nebflow.shared.{NebflowLogger, PathUtil}
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.dsl.io.*
import org.http4s.multipart.Multipart
import org.typelevel.ci.CIString

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, StandardOpenOption}
import java.time.{Instant, ZoneId}
import java.time.format.DateTimeFormatter
import java.util.{Arrays, UUID}
import java.util.concurrent.ConcurrentHashMap
import scala.collection.mutable.ListBuffer
import scala.jdk.CollectionConverters.*

/**
 * 主机迁移与数据备份控制台 HTTP 端点（host-migration 批）：
 *   - `GET  /migration/status`          — 查询本机账号目录、可认领本机项目、默认 30 天会话体积分布
 *   - `POST /migration/pack`            — 运行中一致性快照导出（支持 `dryRun: true` 清单预览）
 *   - `POST /migration/verify`          — 导入包校验（仅校验清单/口令/账号/冲突与跳过项，零写入目标根）
 *   - `POST /migration/reclaim/preview` — 认领本机项目预览（返回待改写清单、受保护跳过清单与一次性确认令牌）
 *   - `POST /migration/reclaim`         — 认领本机项目执行（必须携带预览颁发的一次性确认令牌，执行前备份并写审计日志）
 *   - `POST /migration/reclaim/undo`    — 按备份批次还原认领改写（写审计日志）
 */
private[gateway] object MigrationRoutes:

  private val logger = NebflowLogger.forName("nebflow.migration.routes")
  private val ReclaimTokenTtlMs = 10L * 60L * 1000L

  private final case class ReclaimConfirmToken(
    targetDeviceId: String,
    expectedNames: List[String],
    createdAtMs: Long
  )

  private val pendingReclaimTokens = new ConcurrentHashMap[String, ReclaimConfirmToken]()

  def routes(ctx: RestApiCtx, dataRootProvider: () => os.Path = () => PathUtil.dataRoot): HttpRoutes[IO] =
    import ctx.*

    HttpRoutes.of[IO] {
      case req @ GET -> Root / "migration" / "status" =>
        withAuth(req) {
          IO.blocking {
            val dataRoot = dataRootProvider()
            val selfDeviceId = readSelfDeviceId(ctx, dataRoot)
            val sourceAccountDir =
              if AccountRoot.isAccountRoot(dataRoot) then Some(dataRoot.last) else None
            val hostName =
              try java.net.InetAddress.getLocalHost.getHostName
              catch
                case _: Throwable => sys.env.getOrElse("COMPUTERNAME", sys.env.getOrElse("HOSTNAME", "unknown-host"))

            val claimable = listClaimableProjects(dataRoot, selfDeviceId)
            val previewOpt = HostMigrationPack
              .run(
                dataRoot,
                HostMigrationPack.PackOptions(
                  outputPath = dataRoot / "_dryrun.tar.gz",
                  dryRun = true,
                  allSessions = false,
                  retentionDays = 30
                )
              )
              .toOption

            val statsJson = previewOpt
              .map(_.manifest.sessionStats)
              .map(sessionStatsJson)
              .getOrElse(
                Json.obj(
                  "residentCount" -> 0.asJson,
                  "ephemeralIncludedCount" -> 0.asJson,
                  "ephemeralExcludedCount" -> 0.asJson,
                  "orphanCount" -> 0.asJson,
                  "totalSessionBytes" -> 0L.asJson,
                  "excludedSessionBytes" -> 0L.asJson
                )
              )
            val catsJson = previewOpt.map(_.categories.map(categoryJson)).getOrElse(Nil).asJson
            val invJson = previewOpt
              .map(_.inventory)
              .getOrElse(HostMigrationPack.measureInventory(dataRoot))
              .map(inventoryJson)
              .asJson

            Json.obj(
              "hostName" -> hostName.asJson,
              "sourceAccountDir" -> sourceAccountDir.asJson,
              "selfDeviceId" -> selfDeviceId.asJson,
              "claimableProjects" -> claimable.asJson,
              "claimableProjectsCount" -> claimable.size.asJson,
              "sessionStats" -> statsJson,
              "categories" -> catsJson,
              "inventory" -> invJson
            )
          }.flatMap(Ok(_))
        }

      case req @ POST -> Root / "migration" / "pack" =>
        withAuth(req) {
          req.as[Json].attempt.flatMap {
            case Left(_) =>
              BadRequest(
                Json.obj("ok" -> false.asJson, "error" -> "invalid_json".asJson, "message" -> "请求体必须是 JSON".asJson)
              )
            case Right(body) =>
              val c = body.hcursor
              val dryRun = c.get[Boolean]("dryRun").getOrElse(false)
              val allSessions = c.get[Boolean]("allSessions").getOrElse(false)
              val retentionDays = c.get[Int]("retentionDays").getOrElse(30).max(1)
              val passphrase = c.get[String]("passphrase").toOption.filter(_.nonEmpty)
              val requestedOut = c.get[String]("outputPath").toOption.map(_.trim).filter(_.nonEmpty)

              if !dryRun && passphrase.isEmpty then
                BadRequest(
                  Json.obj("ok" -> false.asJson, "error" -> "passphrase_required".asJson, "message" -> "请设置保护口令".asJson)
                )
              else
                IO.blocking {
                  val dataRoot = dataRootProvider()
                  val outPath = requestedOut
                    .map(s => os.Path(s, os.home))
                    .getOrElse(defaultExportPath())
                  val passChars = passphrase.map(_.toCharArray)
                  val provider = passChars.map(chars => () => Right(chars.clone()))
                  try
                    HostMigrationPack.run(
                      dataRoot,
                      HostMigrationPack.PackOptions(
                        outputPath = outPath,
                        dryRun = dryRun,
                        allSessions = allSessions,
                        retentionDays = retentionDays,
                        passphraseProvider = provider
                      )
                    )
                  finally
                    passChars.foreach(Arrays.fill(_, '\u0000'))
                }.flatMap {
                  case Left(err) =>
                    BadRequest(Json.obj("ok" -> false.asJson, "error" -> "pack_failed".asJson, "message" -> err.asJson))
                  case Right(res) =>
                    Ok(
                      Json.obj(
                        "ok" -> true.asJson,
                        "dryRun" -> res.dryRun.asJson,
                        "outputPath" -> res.outputPath.map(_.toString).asJson,
                        "archiveBytes" -> res.archiveBytes.asJson,
                        "sourceHostName" -> res.manifest.sourceHostName.asJson,
                        "sourceAccountDir" -> res.manifest.sourceAccountDir.asJson,
                        "categories" -> res.categories.map(categoryJson).asJson,
                        "inventory" -> res.inventory.map(inventoryJson).asJson,
                        "sessionStats" -> sessionStatsJson(res.manifest.sessionStats)
                      )
                    )
                }
          }
        }

      case req @ POST -> Root / "migration" / "verify" =>
        withAuth(req) {
          req.decode[Multipart[IO]] { mp =>
            val filePartOpt = mp.parts.collectFirst { case p if p.name.contains("file") || p.filename.nonEmpty => p }
            val passPartOpt = mp.parts.collectFirst { case p if p.name.contains("passphrase") => p }
            filePartOpt match
              case None =>
                BadRequest(
                  Json.obj(
                    "ok" -> false.asJson,
                    "error" -> "MISSING_FILE".asJson,
                    "message" -> "请先选择迁移包文件（.tar.gz）".asJson
                  )
                )
              case Some(filePart) =>
                val fileName = filePart.filename.map(_.trim).filter(_.nonEmpty).getOrElse("stand-migration.tar.gz")
                val tmpFileIO = IO.blocking(os.Path(Files.createTempFile("stand-verify-upload-", ".tar.gz")))
                tmpFileIO.flatMap { tmpPath =>
                  (for
                    _ <- filePart.body.through(Fs2Files[IO].writeAll(Fs2Path.fromNioPath(tmpPath.toNIO))).compile.drain
                    passStrOpt <- passPartOpt.traverse(_.as[String])
                    passChars = passStrOpt.map(_.trim).filter(_.nonEmpty).map(_.toCharArray)
                    res <- IO.blocking {
                      try HostMigrationApply.inspectAndVerify(dataRootProvider(), tmpPath, passChars)
                      finally passChars.foreach(Arrays.fill(_, '\u0000'))
                    }
                    resp <- res match
                      case Left(fail) =>
                        BadRequest(
                          Json.obj("ok" -> false.asJson, "error" -> fail.code.asJson, "message" -> fail.message.asJson)
                        )
                      case Right(v) =>
                        val quotedFile = if fileName.contains(" ") then s"\"$fileName\"" else fileName
                        Ok(
                          Json.obj(
                            "ok" -> true.asJson,
                            "fileName" -> fileName.asJson,
                            "sourceHostName" -> v.sourceHostName.asJson,
                            "sourceAccountDir" -> v.sourceAccountDir.asJson,
                            "createdAt" -> v.createdAt.asJson,
                            "itemCount" -> v.itemCount.asJson,
                            "secretsCount" -> v.secretsCount.asJson,
                            "willCreateCount" -> v.willCreateCount.asJson,
                            "conflicts" -> v.conflicts.asJson,
                            "identicalSkipped" -> v.identicalSkipped.asJson,
                            "sessionStats" -> sessionStatsJson(v.sessionStats),
                            "cliCommand" -> s"stand apply $quotedFile --rebind-self".asJson
                          )
                        )
                  yield resp).guarantee(IO.blocking {
                    try os.remove(tmpPath)
                    catch case _: Throwable => ()
                  })
                }
          }
        }

      case req @ POST -> Root / "migration" / "reclaim" / "preview" =>
        withAuth(req) {
          IO.blocking {
            val dataRoot = dataRootProvider()
            readSelfDeviceId(ctx, dataRoot) match
              case None =>
                Left("无法读取本机设备标识（device.json 缺失）")
              case Some(selfId) =>
                HostMigrationApply.previewReclaimLocalProjects(dataRoot, selfId).map { preview =>
                  pruneExpiredReclaimTokens()
                  val tokenOpt =
                    if preview.willReclaim.isEmpty then None
                    else
                      val tok = UUID.randomUUID().toString
                      pendingReclaimTokens.put(
                        tok,
                        ReclaimConfirmToken(
                          targetDeviceId = preview.targetDeviceId,
                          expectedNames = preview.willReclaim.map(_.name),
                          createdAtMs = System.currentTimeMillis()
                        )
                      )
                      Some(tok)
                  (preview, tokenOpt)
                }
          }.flatMap {
            case Left(err) =>
              BadRequest(
                Json.obj("ok" -> false.asJson, "error" -> "reclaim_preview_failed".asJson, "message" -> err.asJson)
              )
            case Right((preview, tokenOpt)) =>
              Ok(
                Json.obj(
                  "ok" -> true.asJson,
                  "confirmToken" -> tokenOpt.asJson,
                  "targetDeviceId" -> preview.targetDeviceId.asJson,
                  "willReclaim" -> preview.willReclaim.map(reclaimCandidateJson).asJson,
                  "protectedSkipped" -> preview.protectedSkipped.map(reclaimSkippedJson).asJson
                )
              )
          }
        }

      case req @ POST -> Root / "migration" / "reclaim" =>
        withAuth(req) {
          req.as[Json].attempt.flatMap {
            case Left(_) =>
              BadRequest(
                Json.obj("ok" -> false.asJson, "error" -> "invalid_json".asJson, "message" -> "请求体必须是 JSON".asJson)
              )
            case Right(body) =>
              val tokenOpt = body.hcursor.get[String]("confirmToken").toOption.map(_.trim).filter(_.nonEmpty)
              tokenOpt match
                case None =>
                  BadRequest(
                    Json.obj(
                      "ok" -> false.asJson,
                      "error" -> "confirm_token_required".asJson,
                      "message" -> "缺少一次性确认令牌，请先预览认领清单".asJson
                    )
                  )
                case Some(token) =>
                  pruneExpiredReclaimTokens()
                  val entryOpt = Option(pendingReclaimTokens.remove(token))
                  entryOpt match
                    case None =>
                      BadRequest(
                        Json.obj(
                          "ok" -> false.asJson,
                          "error" -> "invalid_or_expired_token".asJson,
                          "message" -> "确认令牌无效或已过期，请重新预览".asJson
                        )
                      )
                    case Some(entry) if System.currentTimeMillis() - entry.createdAtMs > ReclaimTokenTtlMs =>
                      BadRequest(
                        Json.obj(
                          "ok" -> false.asJson,
                          "error" -> "invalid_or_expired_token".asJson,
                          "message" -> "确认令牌已过期，请重新预览".asJson
                        )
                      )
                    case Some(entry) =>
                      val sourceInfo = extractRequestSource(req)
                      IO.blocking {
                        val dataRoot = dataRootProvider()
                        readSelfDeviceId(ctx, dataRoot) match
                          case None =>
                            Left("无法读取本机设备标识（device.json 缺失）")
                          case Some(selfId) if !selfId.equalsIgnoreCase(entry.targetDeviceId) =>
                            Left("本机设备标识已变更，请重新预览")
                          case Some(selfId) =>
                            HostMigrationApply
                              .executeReclaimLocalProjects(dataRoot, selfId, Some(entry.expectedNames.toSet))
                              .map { res =>
                                writeReclaimAuditLog(
                                  dataRoot = dataRoot,
                                  action = "reclaim",
                                  sourceInfo = sourceInfo,
                                  targetDeviceId = Some(selfId),
                                  backupId = res.backupId,
                                  projects = res.reclaimed.map { c =>
                                    Json.obj(
                                      "name" -> c.name.asJson,
                                      "fromDevice" -> c.currentDevice.asJson,
                                      "toDevice" -> c.targetDevice.asJson
                                    )
                                  },
                                  skippedCount = res.skipped.size
                                )
                                res
                              }
                      }.flatMap {
                        case Left(err) =>
                          BadRequest(
                            Json.obj("ok" -> false.asJson, "error" -> "reclaim_failed".asJson, "message" -> err.asJson)
                          )
                        case Right(res) =>
                          Ok(
                            Json.obj(
                              "ok" -> true.asJson,
                              "reclaimed" -> res.reclaimed.map(_.name).asJson,
                              "count" -> res.reclaimed.size.asJson,
                              "backupId" -> res.backupId.asJson,
                              "backupDir" -> res.backupDir.map(_.toString).asJson,
                              "skippedCount" -> res.skipped.size.asJson
                            )
                          )
                      }
          }
        }

      case req @ POST -> Root / "migration" / "reclaim" / "undo" =>
        withAuth(req) {
          req.as[Json].attempt.flatMap {
            case Left(_) =>
              BadRequest(
                Json.obj("ok" -> false.asJson, "error" -> "invalid_json".asJson, "message" -> "请求体必须是 JSON".asJson)
              )
            case Right(body) =>
              val backupIdOpt = body.hcursor.get[String]("backupId").toOption.map(_.trim).filter(_.nonEmpty)
              backupIdOpt match
                case None =>
                  BadRequest(
                    Json.obj(
                      "ok" -> false.asJson,
                      "error" -> "backup_id_required".asJson,
                      "message" -> "缺少 backupId".asJson
                    )
                  )
                case Some(backupId) =>
                  val sourceInfo = extractRequestSource(req)
                  IO.blocking {
                    val dataRoot = dataRootProvider()
                    HostMigrationApply.undoReclaimLocalProjects(dataRoot, backupId).map { res =>
                      writeReclaimAuditLog(
                        dataRoot = dataRoot,
                        action = "reclaim_undo",
                        sourceInfo = sourceInfo,
                        targetDeviceId = readSelfDeviceId(ctx, dataRoot),
                        backupId = Some(res.backupId),
                        projects = res.restored.map(n => Json.obj("name" -> n.asJson)),
                        skippedCount = 0
                      )
                      res
                    }
                  }.flatMap {
                    case Left(err) =>
                      BadRequest(
                        Json.obj("ok" -> false.asJson, "error" -> "reclaim_undo_failed".asJson, "message" -> err.asJson)
                      )
                    case Right(res) =>
                      Ok(
                        Json.obj(
                          "ok" -> true.asJson,
                          "backupId" -> res.backupId.asJson,
                          "restored" -> res.restored.asJson,
                          "count" -> res.restored.size.asJson
                        )
                      )
                  }
          }
        }
    }

  private def pruneExpiredReclaimTokens(): Unit =
    val now = System.currentTimeMillis()
    pendingReclaimTokens.entrySet().asScala.foreach { e =>
      if now - e.getValue.createdAtMs > ReclaimTokenTtlMs then pendingReclaimTokens.remove(e.getKey, e.getValue)
    }

  private def extractRequestSource(req: Request[IO]): Json =
    val remoteAddr = req.remoteAddr.map(_.toString).getOrElse("unknown")
    val userAgent = req.headers.get(CIString("User-Agent")).map(_.head.value).getOrElse("")
    val origin =
      req.headers.get(CIString("Origin")).orElse(req.headers.get(CIString("Referer"))).map(_.head.value).getOrElse("")
    Json.obj(
      "remoteAddr" -> remoteAddr.asJson,
      "userAgent" -> userAgent.asJson,
      "origin" -> origin.asJson
    )

  private def writeReclaimAuditLog(
    dataRoot: os.Path,
    action: String,
    sourceInfo: Json,
    targetDeviceId: Option[String],
    backupId: Option[String],
    projects: List[Json],
    skippedCount: Int
  ): Unit =
    val now = Instant.now()
    val entry = Json.obj(
      "timestamp" -> now.toString.asJson,
      "epochMs" -> now.toEpochMilli.asJson,
      "action" -> action.asJson,
      "source" -> sourceInfo,
      "targetDeviceId" -> targetDeviceId.asJson,
      "backupId" -> backupId.asJson,
      "projects" -> projects.asJson,
      "skippedCount" -> skippedCount.asJson
    )
    logger.infoSync(s"[reclaim-audit] ${entry.noSpaces}")
    try
      val logsDir = dataRoot / "logs"
      os.makeDir.all(logsDir)
      val auditFile = logsDir / "migration-reclaim-audit.jsonl"
      Files.writeString(
        auditFile.toNIO,
        entry.noSpaces + "\n",
        StandardCharsets.UTF_8,
        StandardOpenOption.CREATE,
        StandardOpenOption.APPEND
      )
    catch
      case e: Throwable =>
        logger.warnSync(s"[reclaim-audit] failed to write audit jsonl: ${e.getMessage}")

  private def reclaimCandidateJson(c: HostMigrationApply.ReclaimCandidate): Json =
    Json.obj(
      "name" -> c.name.asJson,
      "workspace" -> c.workspace.asJson,
      "currentDevice" -> c.currentDevice.asJson,
      "currentOriginDevice" -> c.currentOriginDevice.asJson,
      "targetDevice" -> c.targetDevice.asJson
    )

  private def reclaimSkippedJson(s: HostMigrationApply.ReclaimSkipped): Json =
    Json.obj(
      "name" -> s.name.asJson,
      "workspace" -> s.workspace.asJson,
      "currentDevice" -> s.currentDevice.asJson,
      "originDevice" -> s.originDevice.asJson,
      "reason" -> s.reason.asJson
    )

  private def readSelfDeviceId(ctx: RestApiCtx, dataRoot: os.Path): Option[String] =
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

  private def listClaimableProjects(dataRoot: os.Path, selfDeviceId: Option[String]): List[Json] =
    selfDeviceId match
      case None => Nil
      case Some(selfId) =>
        HostMigrationApply.previewReclaimLocalProjects(dataRoot, selfId) match
          case Left(_) => Nil
          case Right(preview) =>
            preview.willReclaim.map { c =>
              Json.obj(
                "name" -> c.name.asJson,
                "workspace" -> c.workspace.asJson,
                "currentDevice" -> c.currentDevice.asJson
              )
            }

  private def defaultExportPath(): os.Path =
    val rawHost =
      try java.net.InetAddress.getLocalHost.getHostName
      catch case _: Throwable => "stand"
    val safeHost = rawHost.replaceAll("[^A-Za-z0-9._-]", "-")
    val ts = DateTimeFormatter.ofPattern("yyyyMMdd-HHmm").withZone(ZoneId.systemDefault()).format(Instant.now())
    val desktop = os.home / "Desktop"
    val dir = if os.isDir(desktop) then desktop else os.home
    dir / s"stand-migration-$safeHost-$ts.tar.gz"

  private def sessionStatsJson(s: nebflow.core.migration.MigrationManifest.SessionStats): Json =
    Json.obj(
      "residentCount" -> s.residentCount.asJson,
      "ephemeralIncludedCount" -> s.ephemeralIncludedCount.asJson,
      "ephemeralExcludedCount" -> s.ephemeralExcludedCount.asJson,
      "orphanCount" -> s.orphanCount.asJson,
      "totalSessionBytes" -> s.totalSessionBytes.asJson,
      "excludedSessionBytes" -> s.excludedSessionBytes.asJson
    )

  private def categoryJson(c: HostMigrationPack.CategorySummary): Json =
    Json.obj(
      "category" -> c.category.asJson,
      "fileCount" -> c.fileCount.asJson,
      "totalBytes" -> c.totalBytes.asJson
    )

  private def inventoryJson(e: HostMigrationPack.DataRootInventoryEntry): Json =
    Json.obj(
      "name" -> e.name.asJson,
      "tier" -> e.tier.code.asJson,
      "included" -> e.included.asJson,
      "storageEngine" -> e.storageEngine.asJson,
      "snapshotMethod" -> e.snapshotMethod.asJson,
      "reasonAndConsequence" -> e.reasonAndConsequence.asJson,
      "fileCount" -> e.fileCount.asJson,
      "totalBytes" -> e.totalBytes.asJson,
      "rawFileCount" -> e.rawFileCount.asJson,
      "rawTotalBytes" -> e.rawTotalBytes.asJson
    )

end MigrationRoutes
