package nebflow.gateway

import cats.effect.IO
import io.circe.Json
import io.circe.syntax.*
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.dsl.io.*

/**
 * Link Layer v0.1: `/api/link/unfurl` endpoint (GET ?url=... / POST {"url": "..."}).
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
              LinkUnfurlService.unfurl(rawUrl).flatMap(res => Ok(res.asJson))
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
                  LinkUnfurlService.unfurl(rawUrl).flatMap(res => Ok(res.asJson))
          }
        }
    }
