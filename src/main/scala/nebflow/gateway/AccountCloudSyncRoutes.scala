package nebflow.gateway

import cats.effect.IO
import io.circe.Json
import io.circe.syntax.*
import nebflow.shared.PathUtil
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.dsl.io.*
import org.typelevel.ci.CIString

/**
 * 账号级 E2EE 同步本地控制路由（`/api/account/e2ee/...`）。
 *
 * 所有端点均受 `withAuth` 保护；主密码仅在请求体中短暂出现，立即转为 `Array[Char]`
 * 并在 `AccountCloudSyncService` 中使用后清零，绝不写入日志或磁盘。
 */
object AccountCloudSyncRoutes:

  private val NoStoreHeader = Header.Raw(CIString("Cache-Control"), "no-store")

  private def statusJson(s: AccountCloudSyncService.SyncStatus): Json =
    Json.obj(
      "ok" -> true.asJson,
      "enabled" -> s.enabled.asJson,
      "cloudInitialized" -> s.cloudInitialized.asJson,
      "unlocked" -> s.unlocked.asJson,
      "deviceId" -> s.deviceId.asJson,
      "deviceName" -> s.deviceName.asJson,
      "lastSyncAt" -> s.lastSyncAt.asJson,
      "lastError" -> s.lastError.asJson,
      "kekVersion" -> s.kekVersion.asJson,
      "syncedLlmCount" -> s.syncedLlmCount.asJson,
      "syncedSecretCount" -> s.syncedSecretCount.asJson
    )

  def routes(ctx: RestApiCtx): HttpRoutes[IO] =
    routesWithRoot(ctx, () => PathUtil.dataRoot)

  private[gateway] def routesWithRoot(
    ctx: RestApiCtx,
    rootProvider: () => os.Path,
    transportOverride: Option[() => Option[nebflow.neblink.core.CloudSyncTransport]] = None
  ): HttpRoutes[IO] =
    import ctx.*

    def serviceForCurrentRoot(): AccountCloudSyncService =
      transportOverride match
        case Some(ov) => AccountCloudSyncRegistry.forRoot(rootProvider(), Some(ov))
        case None =>
          AccountCloudSyncRegistry.configureTransport(() => ctx.neblinkService.flatMap(_.relayClientOpt))
          AccountCloudSyncRegistry.forRoot(rootProvider())

    HttpRoutes.of[IO] {
      case req @ GET -> Root / "account" / "e2ee" / "status" =>
        withAuth(req) {
          val svc = serviceForCurrentRoot()
          val probe = req.params.get("probe").forall(v => v != "0" && v != "false")
          svc.status(probeCloud = probe).flatMap(s => Ok(statusJson(s)).map(_.putHeaders(NoStoreHeader)))
        }

      case req @ POST -> Root / "account" / "e2ee" / "enable" =>
        withAuth(req) {
          req.as[Json].attempt.flatMap {
            case Left(_) =>
              BadRequest(Json.obj("error" -> "bad_request".asJson, "message" -> "Invalid JSON body".asJson))
            case Right(body) =>
              val pw = body.hcursor.downField("masterPassword").as[String].getOrElse("")
              if pw.isEmpty then
                BadRequest(Json.obj("error" -> "master_password_required".asJson, "message" -> "masterPassword is required".asJson))
              else
                val svc = serviceForCurrentRoot()
                svc.enableAndInit(pw.toCharArray).flatMap {
                  case Right(s) => Ok(statusJson(s)).map(_.putHeaders(NoStoreHeader))
                  case Left(err) => BadRequest(Json.obj("error" -> "enable_failed".asJson, "message" -> err.asJson))
                }
          }
        }

      case req @ POST -> Root / "account" / "e2ee" / "unlock" =>
        withAuth(req) {
          req.as[Json].attempt.flatMap {
            case Left(_) =>
              BadRequest(Json.obj("error" -> "bad_request".asJson, "message" -> "Invalid JSON body".asJson))
            case Right(body) =>
              val pw = body.hcursor.downField("masterPassword").as[String].getOrElse("")
              if pw.isEmpty then
                BadRequest(Json.obj("error" -> "master_password_required".asJson, "message" -> "masterPassword is required".asJson))
              else
                val svc = serviceForCurrentRoot()
                svc.unlock(pw.toCharArray).flatMap {
                  case Right(s) => Ok(statusJson(s)).map(_.putHeaders(NoStoreHeader))
                  case Left(err) => BadRequest(Json.obj("error" -> "unlock_failed".asJson, "message" -> err.asJson))
                }
          }
        }

      case req @ POST -> Root / "account" / "e2ee" / "lock" =>
        withAuth(req) {
          val svc = serviceForCurrentRoot()
          svc.lockSync().flatMap(s => Ok(statusJson(s)).map(_.putHeaders(NoStoreHeader)))
        }

      case req @ POST -> Root / "account" / "e2ee" / "sync" =>
        withAuth(req) {
          val svc = serviceForCurrentRoot()
          svc.syncNow().flatMap {
            case Right(s) => Ok(statusJson(s)).map(_.putHeaders(NoStoreHeader))
            case Left(err) => BadRequest(Json.obj("error" -> "sync_failed".asJson, "message" -> err.asJson))
          }
        }

      case req @ POST -> Root / "account" / "e2ee" / "disable" =>
        withAuth(req) {
          val svc = serviceForCurrentRoot()
          svc.disable().flatMap(s => Ok(statusJson(s)).map(_.putHeaders(NoStoreHeader)))
        }

      case req @ POST -> Root / "account" / "e2ee" / "reset" =>
        withAuth(req) {
          req.as[Json].attempt.flatMap {
            case Left(_) =>
              BadRequest(Json.obj("error" -> "bad_request".asJson, "message" -> "Invalid JSON body".asJson))
            case Right(body) =>
              val confirm = body.hcursor.downField("confirm").as[String].getOrElse("")
              if confirm != "RESET" then
                BadRequest(Json.obj("error" -> "confirm_required".asJson, "message" -> "confirm must be 'RESET'".asJson))
              else
                val newPw = body.hcursor.downField("newMasterPassword").as[String].toOption.filter(_.nonEmpty).map(_.toCharArray)
                val svc = serviceForCurrentRoot()
                svc.resetAndClearCloud(newPw).flatMap {
                  case Right(s) => Ok(statusJson(s)).map(_.putHeaders(NoStoreHeader))
                  case Left(err) => BadRequest(Json.obj("error" -> "reset_failed".asJson, "message" -> err.asJson))
                }
          }
        }
    }

end AccountCloudSyncRoutes
