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
 * 账号级静默云端同步本地状态与诊断触发路由（`/api/account/sync/...`）。
 *
 * 账号登录后自动静默同步，无需用户交互或独立主密码；所有端点均受 `withAuth` 保护。
 */
object AccountCloudSyncRoutes:

  private val NoStoreHeader = Header.Raw(CIString("Cache-Control"), "no-store")

  private def statusJson(s: AccountCloudSyncService.SyncStatus): Json =
    Json.obj(
      "ok" -> true.asJson,
      "enabled" -> s.enabled.asJson,
      "mode" -> s.mode.asJson,
      "connected" -> s.connected.asJson,
      "deviceId" -> s.deviceId.asJson,
      "deviceName" -> s.deviceName.asJson,
      "lastSyncAt" -> s.lastSyncAt.asJson,
      "lastError" -> s.lastError.asJson,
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
      case req @ GET -> Root / "account" / "sync" / "status" =>
        withAuth(req) {
          val svc = serviceForCurrentRoot()
          svc.status().flatMap(s => Ok(statusJson(s)).map(_.putHeaders(NoStoreHeader)))
        }

      case req @ POST -> Root / "account" / "sync" / "now" =>
        withAuth(req) {
          val svc = serviceForCurrentRoot()
          svc.syncNow().flatMap {
            case Right(s) => Ok(statusJson(s)).map(_.putHeaders(NoStoreHeader))
            case Left(err) => BadRequest(Json.obj("error" -> "sync_failed".asJson, "message" -> err.asJson))
          }
        }
    }

end AccountCloudSyncRoutes
