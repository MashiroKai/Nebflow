package nebflow.gateway

import cats.effect.IO
import io.circe.Json
import io.circe.syntax.*
import nebflow.core.CanvasNotesStore
import nebflow.core.CanvasNotesStore.{NoteQuote, StoreError}
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.dsl.io.*

/**
 * `/api/canvas/notes` — Canvas 阅读面（PDF / Markdown / HTML）统一高亮与批注 HTTP API。
 *
 * 侧车独立持久化至 `<dataRoot>/notes/<docKey>.json`，原文档零侵入。
 */
private[gateway] object CanvasNotesRoutes:

  private object PathParam extends QueryParamDecoderMatcher[String]("path")
  private object IdParam extends QueryParamDecoderMatcher[String]("id")

  private def mapError(err: StoreError): IO[Response[IO]] =
    val body = Json.obj("error" -> err.message.asJson, "code" -> err.code.asJson)
    err match
      case _: StoreError.ForbiddenPath => Forbidden(body)
      case _: StoreError.NotFound => NotFound(body)
      case _ => BadRequest(body)

  def routes(ctx: RestApiCtx): HttpRoutes[IO] =
    import ctx.withAuth

    HttpRoutes.of[IO] {
      case req @ GET -> Root / "canvas" / "notes" :? PathParam(rawPath) =>
        withAuth(req) {
          IO.blocking(CanvasNotesStore.list(rawPath)).flatMap {
            case Left(err) => mapError(err)
            case Right((cleanPath, notes)) =>
              Ok(Json.obj("ok" -> true.asJson, "docPath" -> cleanPath.asJson, "notes" -> notes.asJson))
          }
        }

      case req @ POST -> Root / "canvas" / "notes" =>
        withAuth(req) {
          req.as[Json].attempt.flatMap {
            case Left(_) => BadRequest(Json.obj("error" -> "invalid JSON body".asJson))
            case Right(body) =>
              val c = body.hcursor
              val rawPath = c.downField("path").as[String].getOrElse("")
              val color = c.downField("color").as[String].getOrElse("yellow")
              val noteOpt = c.downField("note").as[Option[String]].toOption.flatten
              val quoteRes = c.downField("quote").as[NoteQuote]
              quoteRes match
                case Left(_) => BadRequest(Json.obj("error" -> "quote object with exact text is required".asJson))
                case Right(quote) =>
                  IO.blocking(CanvasNotesStore.create(rawPath, color, quote, noteOpt)).flatMap {
                    case Left(err) => mapError(err)
                    case Right((created, all)) =>
                      Ok(Json.obj("ok" -> true.asJson, "note" -> created.asJson, "notes" -> all.asJson))
                  }
          }
        }

      case req @ PATCH -> Root / "canvas" / "notes" =>
        withAuth(req) {
          req.as[Json].attempt.flatMap {
            case Left(_) => BadRequest(Json.obj("error" -> "invalid JSON body".asJson))
            case Right(body) =>
              val c = body.hcursor
              val rawPath = c.downField("path").as[String].getOrElse("")
              val id = c.downField("id").as[String].getOrElse("")
              if id.trim.isEmpty then BadRequest(Json.obj("error" -> "id is required".asJson))
              else
                val colorOpt = c.downField("color").as[Option[String]].toOption.flatten
                val noteOpt =
                  if c.downField("note").succeeded then
                    Some(c.downField("note").as[Option[String]].toOption.flatten.getOrElse(""))
                  else None
                IO.blocking(CanvasNotesStore.update(rawPath, id, colorOpt, noteOpt)).flatMap {
                  case Left(err) => mapError(err)
                  case Right((updated, all)) =>
                    Ok(Json.obj("ok" -> true.asJson, "note" -> updated.asJson, "notes" -> all.asJson))
                }
          }
        }

      case req @ DELETE -> Root / "canvas" / "notes" :? PathParam(rawPath) +& IdParam(id) =>
        withAuth(req) {
          if id.trim.isEmpty then BadRequest(Json.obj("error" -> "id is required".asJson))
          else
            IO.blocking(CanvasNotesStore.delete(rawPath, id)).flatMap {
              case Left(err) => mapError(err)
              case Right(remaining) =>
                Ok(Json.obj("ok" -> true.asJson, "removed" -> true.asJson, "notes" -> remaining.asJson))
            }
        }
    }
