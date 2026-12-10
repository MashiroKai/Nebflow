package nebflow.gateway

import cats.effect.IO
import io.circe.Json
import io.circe.syntax.*
import nebflow.core.browser.{BrowserSessions, BrowserTabPool, BrowserTakeoverTickets}
import org.http4s.dsl.io.*
import org.http4s.headers.`Content-Type`
import org.http4s.{HttpRoutes, MediaType, Response, Status}

import java.net.{InetAddress, URI}
import java.util.UUID
import java.util.concurrent.{Executors, TimeUnit}

/**
 * Canvas `url` 页签内置浏览器会话受控路由：
 *   - `POST /api/canvas/browser-open`：经网关鉴权 + URL/SSRF 校验后在引擎侧 Chrome 打开新页签并签发一次性接管票。
 *   - `POST /api/canvas/browser-close`：关闭并释放指定 `tabId`（不泄漏孤儿标签）。
 */
object CanvasBrowserRoutes:

  val CanvasSessionName: String = "canvas"
  val CanvasOwner: String = "__canvas__"

  private lazy val idleReaperStarted: Unit =
    val exec = Executors.newSingleThreadScheduledExecutor { r =>
      val t = new Thread(r, "canvas-browser-idle-reaper")
      t.setDaemon(true)
      t
    }
    val reapTask: Runnable = () =>
      try
        BrowserSessions.reapIdleTabs(CanvasSessionName, BrowserTabPool.IdleTtlMs)
        ()
      catch case _: Throwable => ()
    exec.scheduleWithFixedDelay(reapTask, 60L, 60L, TimeUnit.SECONDS)

  /**
   * 仅允许 `http://` / `https://`；拒绝 `file://`、`javascript:`、userinfo、
   * 私有/回环/元数据地址，以及指向 Stand 自身网关端口的 SSRF 自指请求。
   */
  def validateCanvasUrl(
    raw: String,
    gatewayPort: Int,
    resolve: String => List[InetAddress] = ExternalOpenPolicy.resolveHost
  ): Either[ExternalOpenPolicy.Refusal, URI] =
    ExternalOpenPolicy.gateUrl(raw, resolve).flatMap { case (uri, _, _) =>
      if Option(uri.getRawUserInfo).exists(_.nonEmpty) then
        Left(ExternalOpenPolicy.Refusal(400, "url-userinfo", "URL userinfo is not allowed"))
      else if gatewayPort > 0 && uri.getPort == gatewayPort then
        Left(
          ExternalOpenPolicy.Refusal(
            403,
            "url-self-port",
            s"refusing self-referential request to gateway port $gatewayPort"
          )
        )
      else Right(uri)
    }

  private def jsonError(statusInt: Int, code: String, message: String): IO[Response[IO]] =
    val status = Status.fromInt(statusInt).getOrElse(Status.BadRequest)
    IO.pure(
      Response[IO](status = status)
        .withEntity(Json.obj("ok" -> false.asJson, "code" -> code.asJson, "error" -> message.asJson).noSpaces)
        .withContentType(`Content-Type`(MediaType.application.json))
    )

  def routes(
    ctx: RestApiCtx,
    tickets: BrowserTakeoverTickets,
    openTabFn: String => (String, String, String) = url =>
      BrowserSessions.openCanvasTab(CanvasSessionName, CanvasOwner, url),
    closeTabFn: String => Boolean = tabId => BrowserSessions.closeCanvasTab(CanvasSessionName, tabId),
    resolveHost: String => List[InetAddress] = ExternalOpenPolicy.resolveHost,
    startReaper: Boolean = true
  ): HttpRoutes[IO] =
    if startReaper then idleReaperStarted
    HttpRoutes.of[IO] {
      case req @ POST -> Root / "canvas" / "browser-open" =>
        ctx.withAuth(req) {
          req.as[String].flatMap { body =>
            val parsed = io.circe.parser.parse(body).getOrElse(Json.obj())
            val rawUrl = parsed.hcursor.get[String]("url").getOrElse("").trim
            if rawUrl.isEmpty then jsonError(400, "url-empty", "缺少 url 参数")
            else
              validateCanvasUrl(rawUrl, ctx.gatewayPort, resolveHost) match
                case Left(refusal) =>
                  jsonError(refusal.status, refusal.reason, refusal.message)
                case Right(uri) =>
                  IO.blocking(openTabFn(uri.toString)).attempt.flatMap {
                    case Left(e: IllegalStateException) =>
                      jsonError(503, "browser-unavailable", Option(e.getMessage).getOrElse("内置浏览器不可用"))
                    case Left(e) =>
                      jsonError(502, "browser-open-failed", Option(e.getMessage).getOrElse("内置浏览器打开失败"))
                    case Right((tabId, finalUrl, title)) =>
                      val reqId = s"canvas:$tabId:${UUID.randomUUID()}"
                      val ticket = tickets.issue(
                        request = reqId,
                        agent = CanvasOwner,
                        session = CanvasSessionName,
                        tabId = Some(tabId),
                        askHost = false
                      )
                      Ok(
                        Json
                          .obj(
                            "ok" -> true.asJson,
                            "session" -> CanvasSessionName.asJson,
                            "tabId" -> tabId.asJson,
                            "ticket" -> ticket.asJson,
                            "url" -> finalUrl.asJson,
                            "title" -> title.asJson
                          )
                          .noSpaces,
                        `Content-Type`(MediaType.application.json)
                      )
                  }
          }
        }

      case req @ POST -> Root / "canvas" / "browser-close" =>
        ctx.withAuth(req) {
          req.as[String].flatMap { body =>
            val parsed = io.circe.parser.parse(body).getOrElse(Json.obj())
            val session = parsed.hcursor.get[String]("session").getOrElse("").trim
            val tabId = parsed.hcursor.get[String]("tabId").getOrElse("").trim
            if tabId.isEmpty then jsonError(400, "tab-id-empty", "缺少 tabId 参数")
            else if session.nonEmpty && session != CanvasSessionName then
              jsonError(403, "session-forbidden", s"不允许关闭非 Canvas 会话: $session")
            else
              IO.blocking(closeTabFn(tabId)).attempt.flatMap {
                case Left(e) =>
                  jsonError(500, "browser-close-failed", Option(e.getMessage).getOrElse("关闭浏览器页签失败"))
                case Right(closed) =>
                  Ok(
                    Json.obj("ok" -> true.asJson, "closed" -> closed.asJson).noSpaces,
                    `Content-Type`(MediaType.application.json)
                  )
              }
          }
        }
    }
