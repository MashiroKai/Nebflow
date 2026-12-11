package nebflow.gateway

import cats.effect.IO
import fs2.Stream
import io.circe.Json
import io.circe.syntax.*
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.dsl.io.*
import org.http4s.headers.`Content-Type`
import org.typelevel.ci.CIString

/**
 * Link Layer v0.1:
 *   - `/api/link/unfurl` (GET ?url=... / POST {"url": "..."})
 *   - `/api/link/img` (GET ?u=<encoded>): same-origin image proxy so console CSP
 *     (`img-src 'self' ...`) stays strict with zero CSP modification.
 */
object LinkUnfurlRoutes:

  def routes(ctx: RestApiCtx): HttpRoutes[IO] =
    import ctx.*
    HttpRoutes.of[IO] {
      case req @ GET -> Root / "link" / "unfurl" =>
        withAuth(req) {
          req.uri.query.params.get("url").map(_.trim).filter(_.nonEmpty) match
            case None =>
              BadRequest(Json.obj("error" -> "missing url parameter".asJson))
            case Some(rawUrl) =>
              val refresh = req.uri.query.params.get("refresh").exists(v => v == "1" || v.equalsIgnoreCase("true"))
              LinkUnfurlService.unfurl(rawUrl, refresh).flatMap(res => Ok(res.asJson))
        }

      case req @ POST -> Root / "link" / "unfurl" =>
        withAuth(req) {
          req.as[Json].attempt.flatMap {
            case Left(_) =>
              BadRequest(Json.obj("error" -> "invalid json body".asJson))
            case Right(body) =>
              body.hcursor.get[String]("url").toOption.map(_.trim).filter(_.nonEmpty) match
                case None =>
                  BadRequest(Json.obj("error" -> "missing url field".asJson))
                case Some(rawUrl) =>
                  val refresh = body.hcursor.get[Boolean]("refresh").getOrElse(false)
                  LinkUnfurlService.unfurl(rawUrl, refresh).flatMap(res => Ok(res.asJson))
          }
        }

      // Same-origin image proxy for favicon & og:image (CSP stays 'self'-only; zero CSP header changes).
      case req @ GET -> Root / "link" / "img" =>
        withAuth(req) {
          req.uri.query.params.get("u").map(_.trim).filter(_.nonEmpty) match
            case None =>
              BadRequest(Json.obj("error" -> "missing u parameter".asJson))
            case Some(rawUrl) =>
              LinkImgProxyService.fetchImage(rawUrl).flatMap {
                case LinkImgProxyService.ImageResult.Hit(ct, bytes, _) =>
                  val mediaType = MediaType.parse(ct).getOrElse(MediaType.application.`octet-stream`)
                  Ok(Stream.emits(bytes).covary[IO]).map(
                    _.withContentType(`Content-Type`(mediaType)).putHeaders(
                      Header.Raw(CIString("Cache-Control"), "private, max-age=604800"),
                      Header.Raw(CIString("X-Content-Type-Options"), "nosniff")
                    )
                  )
                case LinkImgProxyService.ImageResult.Miss(status, reason, message, _) =>
                  val st = Status.fromInt(status).getOrElse(Status.BadGateway)
                  val body = Json.obj("error" -> reason.asJson, "message" -> message.asJson)
                  IO.pure(
                    Response[IO](status = st)
                      .withEntity(body)
                      .putHeaders(Header.Raw(CIString("X-Nf-Reason"), reason))
                  )
              }
        }
    }
