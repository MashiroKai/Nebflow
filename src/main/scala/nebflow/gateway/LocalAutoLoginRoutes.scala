package nebflow.gateway

import cats.effect.IO
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import nebflow.neblink.identity.DeviceCredential
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.dsl.io.*
import org.typelevel.ci.CIString

private[gateway] object LocalAutoLoginRoutes:
  private val origins = Set("https://mystand.space", "https://staging.mystand.space")

  private def header(req: Request[IO], name: String): Option[String] =
    req.headers.headers.filter(_.name == CIString(name)) match
      case single if single.size == 1 => Some(single.head.value)
      case _ => None

  private[gateway] def allowed(req: Request[IO], port: Int): Boolean =
    LoopbackLeg.isLoopback(req) &&
      header(req, "Host").contains(s"127.0.0.1:$port") &&
      header(req, "Origin").exists(origins.contains)

  private[gateway] def validReturnTo(value: String): Boolean =
    try
      val uri = new java.net.URI(value)
      uri.getUserInfo == null && uri.getFragment == null &&
      origins.exists(origin => value == origin || value.startsWith(origin + "/") || value.startsWith(origin + "?")) &&
      origins.contains(s"${uri.getScheme}://${uri.getAuthority}")
    catch case scala.util.control.NonFatal(_) => false

  private def cors(req: Request[IO], response: Response[IO]): Response[IO] =
    response.putHeaders(
      Header.Raw(CIString("Access-Control-Allow-Origin"), header(req, "Origin").getOrElse("")),
      Header.Raw(CIString("Vary"), "Origin"),
      Header.Raw(CIString("Access-Control-Allow-Credentials"), "true"),
      Header.Raw(CIString("Access-Control-Allow-Methods"), "GET, POST, OPTIONS"),
      Header.Raw(CIString("Access-Control-Allow-Headers"), "Content-Type"),
      Header.Raw(CIString("Access-Control-Allow-Private-Network"), "true")
    )

  def routes(ctx: RestApiCtx): HttpRoutes[IO] =
    HttpRoutes.of[IO] {
      case req @ OPTIONS -> Root / "neblink" / "local" / "auto-login" / "status" =>
        if allowed(req, ctx.gatewayPort) then Ok().map(cors(req, _)) else Forbidden()
      case req @ OPTIONS -> Root / "neblink" / "local" / "auto-login" =>
        if allowed(req, ctx.gatewayPort) then Ok().map(cors(req, _)) else Forbidden()
      case req @ GET -> Root / "neblink" / "local" / "auto-login" / "status" =>
        if !allowed(req, ctx.gatewayPort) then
          ctx.logger.warn("event=local_auto_login_rejected reason=origin_host_or_peer") *> Forbidden()
        else
          ctx.logger.info("event=local_auto_login_status") *> DeviceCredential.readAccountSubOnly
            .flatMap {
              case Left(_) => Conflict(Json.obj("error" -> "local-state-invalid".asJson))
              case Right(None) => Ok(Json.obj("loggedIn" -> false.asJson))
              // 契约 v2（2026-11-26 批 ②，作者定稿「网关自报 deviceId/deviceName，
              // deviceId 为必需字段」）：已登录应答 = v1 形状 + 本机身份自报。
              // 自报载荷由 [[LocalDeviceReport]] 单源给出（无本机身份 ⇒ `{}` ⇒ 与 v1
              // 逐字节相同，旧官网零回归；`deviceName` 缺失不伪造主机名）。
              case Right(Some(sub)) =>
                LocalDeviceReport.json.flatMap(identity =>
                  Ok(Json.obj("loggedIn" -> true.asJson, "accountSub" -> sub.asJson).deepMerge(identity))
                )
            }
            .map(cors(req, _))
      case req @ POST -> Root / "neblink" / "local" / "auto-login" =>
        if !allowed(req, ctx.gatewayPort) then
          ctx.logger.warn("event=local_auto_login_rejected reason=origin_host_or_peer") *> Forbidden()
        else
          req
            .attemptAs[Json]
            .value
            .flatMap {
              case Right(json)
                  if json.isObject && json.asObject.exists(_.keys.forall(_ == "returnTo")) &&
                    (json.hcursor.downField("returnTo").focus.isEmpty || json.hcursor
                      .get[String]("returnTo")
                      .isRight) =>
                val target =
                  json.hcursor.get[String]("returnTo").toOption.orElse(header(req, "Origin").map(_ + "/settings"))
                if !target.exists(validReturnTo) then BadRequest(Json.obj("error" -> "error".asJson))
                else
                  DeviceCredential.readAccountSubOnly.flatMap {
                    case Left(_) => Conflict(Json.obj("error" -> "local-state-invalid".asJson))
                    case Right(_) =>
                      ctx.neblinkService match
                        case None => BadRequest(Json.obj("error" -> "error".asJson))
                        case Some(ms) =>
                          given RestApiCtx = ctx
                          ctx.neblinkServerUrl(None).flatMap {
                            case None => BadRequest(Json.obj("error" -> "error".asJson))
                            case Some(server)
                                if nebflow.neblink.identity.EnrollGuard.prodFallbackRefusal.nonEmpty ||
                                  nebflow.neblink.identity.EnrollGuard.enrollRefusal(server).nonEmpty =>
                              BadRequest(Json.obj("error" -> "error".asJson))
                            case Some(_) =>
                              ctx.logger.info("event=local_auto_login_start") *>
                                AuthRoutes.switchHandoff.disarm *>
                                AuthRoutes
                                  .beginPkceLogin(ms, forceLogin = false, uiLocales = "", returnTo = target)
                                  .flatMap {
                                    case Some((url, _)) =>
                                      Ok(Json.obj("authorizeUrl" -> url.asJson, "returnTo" -> target.get.asJson))
                                    case None => BadRequest(Json.obj("error" -> "error".asJson))
                                  }
                          }
                  }
              case _ => BadRequest(Json.obj("error" -> "error".asJson))
            }
            .map(cors(req, _))
    }
end LocalAutoLoginRoutes
