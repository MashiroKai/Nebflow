package nebflow.gateway

import cats.effect.IO
import cats.syntax.all.*
import fs2.io.file.{Files as Fs2Files, Path as Fs2Path}
import io.circe.Json
import io.circe.syntax.*
import nebflow.core.migration.{HostMigrationApply, HostMigrationPack}
import nebflow.core.root.AccountRoot
import nebflow.shared.PathUtil
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.dsl.io.*
import org.http4s.multipart.Multipart

import java.nio.file.Files
import java.time.{Instant, ZoneId}
import java.time.format.DateTimeFormatter
import java.util.Arrays
import scala.collection.mutable.ListBuffer

/**
 * 主机迁移与数据备份控制台 HTTP 端点（host-migration 批）：
 *   - `GET  /migration/status`  — 查询本机账号目录、可认领本机项目、默认 30 天会话体积分布
 *   - `POST /migration/pack`    — 运行中一致性快照导出（支持 `dryRun: true` 清单预览）
 *   - `POST /migration/verify`  — 导入包校验（仅校验清单/口令/账号/冲突与跳过项，零写入目标根）
 *   - `POST /migration/reclaim` — 认领本机项目（单点调用 `HostMigrationApply.reclaimLocalProjects`）
 */
private[gateway] object MigrationRoutes:

  def routes(ctx: RestApiCtx): HttpRoutes[IO] =
    import ctx.*

    HttpRoutes.of[IO] {
      case req @ GET -> Root / "migration" / "status" =>
        withAuth(req) {
          IO.blocking {
            val dataRoot = PathUtil.dataRoot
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
                  val dataRoot = PathUtil.dataRoot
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
                      try HostMigrationApply.inspectAndVerify(PathUtil.dataRoot, tmpPath, passChars)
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

      case req @ POST -> Root / "migration" / "reclaim" =>
        withAuth(req) {
          IO.blocking {
            val dataRoot = PathUtil.dataRoot
            readSelfDeviceId(ctx, dataRoot) match
              case None =>
                Left("无法读取本机设备标识（device.json 缺失）")
              case Some(selfId) =>
                HostMigrationApply.reclaimLocalProjects(dataRoot, selfId)
          }.flatMap {
            case Left(err) =>
              BadRequest(Json.obj("ok" -> false.asJson, "error" -> "reclaim_failed".asJson, "message" -> err.asJson))
            case Right(reclaimed) =>
              Ok(
                Json.obj(
                  "ok" -> true.asJson,
                  "reclaimed" -> reclaimed.asJson,
                  "count" -> reclaimed.size.asJson
                )
              )
          }
        }
    }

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
    val projectsDir = dataRoot / "projects"
    selfDeviceId match
      case None => Nil
      case Some(selfId) if os.isDir(projectsDir) =>
        val out = ListBuffer.empty[Json]
        os.list(projectsDir).sortBy(_.last).foreach { dir =>
          if os.isDir(dir) then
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
                if wsExistsLocally && !curDev.equalsIgnoreCase(selfId) then
                  out += Json.obj(
                    "name" -> dir.last.asJson,
                    "workspace" -> wsOpt.getOrElse("").asJson,
                    "currentDevice" -> curDev.asJson
                  )
              }
        }
        out.toList
      case _ => Nil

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
