package nebflow.gateway

import cats.effect.IO
import io.circe.Json
import io.circe.syntax.*
import nebflow.core.{BotAvatar, BotStore}
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.dsl.io.*

/**
 * `/api/bots` — Resident Bot CRUD endpoints (Bot v2 P0).
 *
 * - `GET  /api/bots`     -> `{ "bots": [...] }`
 * - `POST /api/bots`     -> `{ "bot": {...} }`
 * - `PUT  /api/bots/:id` -> `{ "bot": {...} }`
 * - `DELETE /api/bots/:id` -> `{ "ok": true }`
 */
private[gateway] object BotRoutes:

  def routes(ctx: RestApiCtx, store: BotStore = BotStore.default): HttpRoutes[IO] =
    import ctx.*
    HttpRoutes.of[IO] {
      case req @ GET -> Root / "bots" =>
        withAuth(req) {
          store.list.flatMap(bots => Ok(Json.obj("bots" -> bots.asJson)))
        }

      case req @ POST -> Root / "bots" =>
        withAuth(req) {
          req.as[Json].flatMap { body =>
            val c = body.hcursor
            val name = c.downField("name").as[String].getOrElse("")
            val avatar = c.downField("avatar").as[Option[BotAvatar]].toOption.flatten.getOrElse(BotAvatar())
            val intro = c.downField("intro").as[Option[String]].toOption.flatten.getOrElse("")
            val plugins = c.downField("plugins").as[Option[List[String]]].toOption.flatten.getOrElse(Nil)
            val modelRef = c.downField("modelRef").as[Option[String]].toOption.flatten.map(_.trim).filter(_.nonEmpty)
            store.create(name = name, avatar = avatar, intro = intro, plugins = plugins, modelRef = modelRef).flatMap {
              case Right(bot) =>
                sessionStore
                  .getOrCreateSession(bot.sessionId, bot.name, sessionKind = Some("bot"))
                  .attempt *> Ok(Json.obj("bot" -> bot.asJson))
              case Left(err) => BadRequest(Json.obj("error" -> err.asJson))
            }
          }
        }

      case req @ PUT -> Root / "bots" / botId =>
        withAuth(req) {
          req.as[Json].flatMap { body =>
            val c = body.hcursor
            val name = c.downField("name").as[Option[String]].toOption.flatten
            val avatar = c.downField("avatar").as[Option[BotAvatar]].toOption.flatten
            val intro = c.downField("intro").as[Option[String]].toOption.flatten
            val plugins = c.downField("plugins").as[Option[List[String]]].toOption.flatten
            val modelRefField = c.downField("modelRef")
            val modelRef =
              if modelRefField.succeeded then
                Some(modelRefField.as[Option[String]].toOption.flatten.map(_.trim).filter(_.nonEmpty))
              else None
            store
              .update(botId, name = name, avatar = avatar, intro = intro, plugins = plugins, modelRef = modelRef)
              .flatMap {
                case Right(bot) => Ok(Json.obj("bot" -> bot.asJson))
                case Left(err) => NotFound(Json.obj("error" -> err.asJson))
              }
          }
        }

      case req @ DELETE -> Root / "bots" / botId =>
        withAuth(req) {
          store.delete(botId).flatMap {
            case true => Ok(Json.obj("ok" -> true.asJson, "id" -> botId.asJson))
            case false => NotFound(Json.obj("error" -> s"Bot not found: $botId".asJson))
          }
        }
    }

end BotRoutes
