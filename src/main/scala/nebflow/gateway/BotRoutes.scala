package nebflow.gateway

import cats.effect.IO
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import nebflow.agent.BotIdentityResolver
import nebflow.core.plugin.PluginRegistry
import nebflow.core.{BotAvatar, BotOnboardingService, BotRecord, BotStore, SafetyMode}
import nebflow.shared.{MemoryStore, MemoryWriteGate, PathUtil}
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.dsl.io.*
import org.http4s.headers.`Content-Type`

import java.util.Base64

/**
 * `/api/bots` — Resident Bot CRUD, M:N project binding, per-bot Soul, and avatar endpoints.
 *
 * - `GET    /api/bots`             -> `{ "bots": [...] }`
 * - `GET    /api/bots/:id`         -> `{ "bot": {...} }`
 * - `POST   /api/bots`             -> `{ "bot": {...} }`
 * - `PUT    /api/bots/:id`         -> `{ "bot": {...} }`
 * - `DELETE /api/bots/:id`         -> `{ "ok": true, "id": "..." }`
 * - `GET    /api/bots/:id/profile` -> `{ "bot": {...}, "soul": "..." }`
 * - `PUT    /api/bots/:id/profile` -> `{ "bot": {...}, "soul": "..." }`
 * - `GET    /api/bots/:id/soul`    -> `{ "botId": "...", "content": "..." }`
 * - `PUT    /api/bots/:id/soul`    -> `{ "ok": true, "botId": "..." }`
 * - `GET    /api/bots/:id/avatar`  -> image bytes
 * - `PUT    /api/bots/:id/avatar`  -> `{ "bot": {...} }`
 * - `DELETE /api/bots/:id/avatar` -> `{ "bot": {...} }`
 */
private[gateway] object BotRoutes:

  private val MaxAvatarBytes = 200 * 1024
  private val DataUrlPattern = """^data:image/(png|jpeg|jpg|webp);base64,(.+)$""".r

  private def decodeAvatarDataUrl(raw: String): Either[String, Array[Byte]] =
    raw.trim match
      case DataUrlPattern(_, b64) =>
        scala.util
          .Try(Base64.getDecoder.decode(b64))
          .toEither
          .left
          .map(_ => "Invalid base64 avatar payload")
          .flatMap { bytes =>
            if bytes.isEmpty then Left("Avatar image must not be empty")
            else if bytes.length > MaxAvatarBytes then Left(s"Avatar image exceeds ${MaxAvatarBytes / 1024}KB limit")
            else Right(bytes)
          }
      case _ => Left("Avatar must be a base64 data:image/(png|jpeg|jpg|webp) URL")

  private def parseProjectIds(c: io.circe.HCursor): Option[List[String]] =
    val primary = c.downField("projectIds")
    val alias = c.downField("projects")
    if primary.succeeded then primary.as[Option[List[String]]].toOption.flatten
    else if alias.succeeded then alias.as[Option[List[String]]].toOption.flatten
    else None

  private def parseBotPlugins(c: io.circe.HCursor): Option[List[String]] =
    val primary = c.downField("botPluginIds")
    val alias = c.downField("plugins")
    val raw =
      if primary.succeeded then primary.as[Option[List[String]]].toOption.flatten
      else if alias.succeeded then alias.as[Option[List[String]]].toOption.flatten
      else None
    raw.map(_.map(_.trim).filter(_.nonEmpty).distinct)

  private[gateway] def validateBotPlugins(plugins: List[String]): IO[Either[String, List[String]]] =
    val clean = plugins.map(_.trim).filter(_.nonEmpty).distinct
    if clean.isEmpty then IO.pure(Right(Nil))
    else
      clean
        .traverse { pluginName =>
          PluginRegistry.resolve(pluginName).map {
            case Left(reason) =>
              Left(s"Unknown or invalid bot plugin '$pluginName': $reason")
            case Right(p) if !p.trust.trusted =>
              Left(s"Plugin '${p.name}' is blocked and cannot be assigned to a Bot")
            case Right(p) if p.pluginType != PluginRegistry.PluginType.Bot =>
              Left(
                s"Plugin '${p.name}' has type '${p.pluginType.wireName}'; only 'bot' type plugins can be assigned to a Bot"
              )
            case Right(p) =>
              Right(p.name)
          }
        }
        .map(_.sequence)

  private def syncBotRuntimeAfterUpdate(
    ctx: RestApiCtx,
    bot: BotRecord,
    modelRefUpdated: Boolean,
    pluginsUpdated: Boolean
  ): IO[Unit] =
    import ctx.*
    val syncModel =
      if !modelRefUpdated || sharedResources.providerRegistry == null then IO.unit
      else
        bot.modelRef.map(_.trim).filter(_.nonEmpty) match
          case Some(ref) =>
            sharedResources.providerRegistry.getCandidateForRef(ref).flatMap {
              case Some(cand) =>
                val canonical = s"${cand.providerId}/${cand.model}"
                sessionStore.updateSessionModel(bot.sessionId, Some(canonical)) *>
                  sharedResources.sessionModelOverrides.update(_ + (bot.sessionId -> cand)) *>
                  wsHub.broadcast(
                    Json.obj(
                      "type" -> "sessionModelSet".asJson,
                      "sessionId" -> bot.sessionId.asJson,
                      "modelRef" -> canonical.asJson
                    )
                  )
              case None =>
                sessionStore.updateSessionModel(bot.sessionId, Some(ref)) *>
                  sharedResources.sessionModelOverrides.update(_ - bot.sessionId) *>
                  wsHub.broadcast(
                    Json.obj(
                      "type" -> "sessionModelSet".asJson,
                      "sessionId" -> bot.sessionId.asJson,
                      "modelRef" -> ref.asJson
                    )
                  )
            }
          case None =>
            sessionStore.updateSessionModel(bot.sessionId, None) *>
              sharedResources.sessionModelOverrides.update(_ - bot.sessionId) *>
              wsHub.broadcast(
                Json.obj(
                  "type" -> "sessionModelSet".asJson,
                  "sessionId" -> bot.sessionId.asJson,
                  "modelRef" -> "default".asJson
                )
              )
    val syncPlugins =
      if !pluginsUpdated then IO.unit
      else BotIdentityResolver.syncBotPluginsRuntime(bot.sessionId, bot.plugins, sharedResources.pluginMcp)
    val broadcastBotUpdated =
      if wsHub == null then IO.unit
      else
        wsHub.broadcast(
          Json.obj(
            "type" -> "botUpdated".asJson,
            "botId" -> bot.id.asJson,
            "projectIds" -> bot.projectIds.asJson
          )
        )
    (sessionStore.promoteToBotSession(bot.sessionId, bot.id, Some(bot.name)) *>
      syncModel *>
      syncPlugins *>
      broadcastBotUpdated).attempt.void

  private def handleUpdateBot(ctx: RestApiCtx, store: BotStore, botId: String, req: Request[IO]): IO[Response[IO]] =
    req.as[Json].flatMap { body =>
      val c = body.hcursor
      val name = c.downField("name").as[Option[String]].toOption.flatten
      val avatar = c.downField("avatar").as[Option[BotAvatar]].toOption.flatten
      val intro = c.downField("intro").as[Option[String]].toOption.flatten
      val pluginsOpt = parseBotPlugins(c)
      val modelRefField = c.downField("modelRef")
      val modelRef =
        if modelRefField.succeeded then
          Some(modelRefField.as[Option[String]].toOption.flatten.map(_.trim).filter(_.nonEmpty))
        else None
      val subagentModelRefField = c.downField("subagentModelRef")
      val subagentModelRef =
        if subagentModelRefField.succeeded then
          Some(subagentModelRefField.as[Option[String]].toOption.flatten.map(_.trim).filter(_.nonEmpty))
        else None
      val safetyModeField = c.downField("safetyMode")
      val parsedSafetyMode: Either[String, Option[Option[String]]] =
        if !safetyModeField.succeeded then Right(None)
        else
          safetyModeField.as[Option[String]].toOption.flatten.map(_.trim).filter(_.nonEmpty) match
            case None => Right(Some(None))
            case Some(raw) =>
              SafetyMode.fromWire(raw) match
                case Some(m) => Right(Some(Some(SafetyMode.toString(m))))
                case None => Left(s"Invalid safetyMode '$raw' — valid: confirm-edits, auto-edits, auto-all")
      val avatarUrlField = c.downField("avatarUrl")
      val avatarUrl =
        if avatarUrlField.succeeded then
          Some(avatarUrlField.as[Option[String]].toOption.flatten.map(_.trim).filter(_.nonEmpty))
        else None
      val avatarDataUrl =
        c.downField("avatarDataUrl").as[Option[String]].toOption.flatten.map(_.trim).filter(_.nonEmpty)
      val decodedAvatarBytes: Either[String, Option[Array[Byte]]] = avatarDataUrl match
        case Some(raw) => decodeAvatarDataUrl(raw).map(Some(_))
        case None => Right(None)
      val projectIds = parseProjectIds(c)
      val validatedPluginsIO: IO[Either[String, Option[List[String]]]] = pluginsOpt match
        case Some(ps) => validateBotPlugins(ps).map(_.map(Some(_)))
        case None => IO.pure(Right(None))
      (parsedSafetyMode, decodedAvatarBytes) match
        case (Left(err), _) => BadRequest(Json.obj("error" -> err.asJson))
        case (_, Left(err)) => BadRequest(Json.obj("error" -> err.asJson))
        case (Right(safetyMode), Right(avatarBytesOpt)) =>
          validatedPluginsIO.flatMap {
            case Left(err) => BadRequest(Json.obj("error" -> err.asJson))
            case Right(validPlugins) =>
              store
                .update(
                  botId,
                  name = name,
                  avatar = avatar,
                  intro = intro,
                  plugins = validPlugins,
                  modelRef = modelRef,
                  subagentModelRef = subagentModelRef,
                  avatarUrl = avatarUrl,
                  projectIds = projectIds,
                  safetyMode = safetyMode
                )
                .flatMap {
                  case Right(bot) =>
                    val persistAvatarIO: IO[BotRecord] = avatarBytesOpt match
                      case Some(bytes) => store.writeBotAvatar(bot.id, bytes).map(_.getOrElse(bot))
                      case None => IO.pure(bot)
                    persistAvatarIO.flatMap { savedBot =>
                      syncBotRuntimeAfterUpdate(
                        ctx,
                        savedBot,
                        modelRefUpdated = modelRefField.succeeded,
                        pluginsUpdated = pluginsOpt.isDefined
                      ) *> Ok(Json.obj("bot" -> savedBot.asJson))
                    }
                  case Left(err) => NotFound(Json.obj("error" -> err.asJson))
                }
          }
    }

  def routes(
    ctx: RestApiCtx,
    store: BotStore = BotStore.default,
    feishuRegisterFn: nebflow.social.FeishuScanBind.RegisterFn = nebflow.social.FeishuScanBind.sdkRegister
  ): HttpRoutes[IO] =
    import ctx.*
    val botFeishuScanBinds = new java.util.concurrent.ConcurrentHashMap[String, nebflow.social.FeishuScanBind]()
    def scanBindForBot(botId: String): nebflow.social.FeishuScanBind =
      botFeishuScanBinds.computeIfAbsent(
        botId,
        _ =>
          new nebflow.social.FeishuScanBind(
            root = PathUtil.dataRoot,
            registerFn = feishuRegisterFn,
            activate = store.get(botId).flatMap {
              case Some(freshBot) =>
                sharedResources.bridgeManager
                  .traverse_(m => nebflow.social.FeishuBridgePlugin.syncBot(m, PathUtil.dataRoot, freshBot))
              case None => IO.unit
            },
            persistFn = Some { saveBody =>
              store.list.flatMap { bots =>
                val isDef = bots.find(_.id == botId).exists(_.isDefault)
                IO.blocking(
                  nebflow.social.SocialChannels.saveForBot(PathUtil.dataRoot, botId, isDef, saveBody, bots).map(_ => ())
                )
              }
            }
          )
      )
    HttpRoutes.of[IO] {
      case req @ GET -> Root / "bots" =>
        withAuth(req) {
          store.list.flatMap(bots => Ok(Json.obj("bots" -> bots.asJson)))
        }

      case req @ GET -> Root / "bots" / "binding-audit" =>
        withAuth(req) {
          nebflow.core.BotProjectBindingAudit
            .scanStores(store, includeUnmountedCheck = true)
            .flatMap(report => Ok(report.asJson))
        }

      case req @ GET -> Root / "bots" / botId =>
        withAuth(req) {
          store.get(botId).flatMap {
            case Some(bot) => Ok(Json.obj("bot" -> bot.asJson))
            case None => NotFound(Json.obj("error" -> s"Bot not found: $botId".asJson))
          }
        }

      case req @ POST -> Root / "bots" =>
        withAuth(req) {
          req.as[Json].flatMap { body =>
            val c = body.hcursor
            val name = c.downField("name").as[String].getOrElse("")
            val avatar = c.downField("avatar").as[Option[BotAvatar]].toOption.flatten.getOrElse(BotAvatar())
            val intro = c.downField("intro").as[Option[String]].toOption.flatten.getOrElse("")
            val plugins = parseBotPlugins(c).getOrElse(Nil)
            val modelRef = c.downField("modelRef").as[Option[String]].toOption.flatten.map(_.trim).filter(_.nonEmpty)
            val subagentModelRef =
              c.downField("subagentModelRef").as[Option[String]].toOption.flatten.map(_.trim).filter(_.nonEmpty)
            val rawSafetyMode =
              c.downField("safetyMode").as[Option[String]].toOption.flatten.map(_.trim).filter(_.nonEmpty)
            val parsedSafetyMode: Either[String, Option[String]] = rawSafetyMode match
              case None => Right(None)
              case Some(raw) =>
                SafetyMode.fromWire(raw) match
                  case Some(m) => Right(Some(SafetyMode.toString(m)))
                  case None => Left(s"Invalid safetyMode '$raw' — valid: confirm-edits, auto-edits, auto-all")
            val projectIds = parseProjectIds(c).getOrElse(Nil)
            val avatarUrl = c.downField("avatarUrl").as[Option[String]].toOption.flatten.map(_.trim).filter(_.nonEmpty)
            val avatarDataUrl =
              c.downField("avatarDataUrl").as[Option[String]].toOption.flatten.map(_.trim).filter(_.nonEmpty)
            val decodedAvatarBytes: Either[String, Option[Array[Byte]]] = avatarDataUrl match
              case Some(raw) => decodeAvatarDataUrl(raw).map(Some(_))
              case None => Right(None)
            (parsedSafetyMode, decodedAvatarBytes) match
              case (Left(err), _) => BadRequest(Json.obj("error" -> err.asJson))
              case (_, Left(err)) => BadRequest(Json.obj("error" -> err.asJson))
              case (Right(safetyMode), Right(avatarBytesOpt)) =>
                validateBotPlugins(plugins).flatMap {
                  case Left(err) => BadRequest(Json.obj("error" -> err.asJson))
                  case Right(validPlugins) =>
                    store
                      .create(
                        name = name,
                        avatar = avatar,
                        intro = intro,
                        plugins = validPlugins,
                        modelRef = modelRef,
                        subagentModelRef = subagentModelRef,
                        avatarUrl = avatarUrl,
                        projectIds = projectIds,
                        safetyMode = safetyMode
                      )
                      .flatMap {
                        case Right(bot) =>
                          val persistAvatarIO: IO[BotRecord] = avatarBytesOpt match
                            case Some(bytes) => store.writeBotAvatar(bot.id, bytes).map(_.getOrElse(bot))
                            case None => IO.pure(bot)
                          persistAvatarIO.flatMap { savedBot =>
                            val syncModel = savedBot.modelRef.map(_.trim).filter(_.nonEmpty) match
                              case Some(ref) =>
                                sharedResources.providerRegistry.getCandidateForRef(ref).flatMap {
                                  case Some(cand) =>
                                    val canonical = s"${cand.providerId}/${cand.model}"
                                    sessionStore.updateSessionModel(savedBot.sessionId, Some(canonical)) *>
                                      sharedResources.sessionModelOverrides.update(_ + (savedBot.sessionId -> cand))
                                  case None => IO.unit
                                }
                              case None => IO.unit
                            (sessionStore.getOrCreateSession(
                              savedBot.sessionId,
                              savedBot.name,
                              sessionKind = Some("bot")
                            ) *>
                              sessionStore.promoteToBotSession(savedBot.sessionId, savedBot.id, Some(savedBot.name)) *>
                              syncModel).attempt *>
                              Ok(Json.obj("bot" -> savedBot.asJson))
                          }
                        case Left(err) => BadRequest(Json.obj("error" -> err.asJson))
                      }
                }
          }
        }

      case req @ (PUT | PATCH) -> Root / "bots" / botId =>
        withAuth(req) {
          handleUpdateBot(ctx, store, botId, req)
        }

      case req @ DELETE -> Root / "bots" / botId =>
        withAuth(req) {
          store.deleteChecked(botId).flatMap {
            case Right(bot) =>
              (Option(botFeishuScanBinds.remove(bot.id)).traverse_(_.cancelActive()) *>
                sharedResources.bridgeManager
                  .traverse_(m => nebflow.social.FeishuBridgePlugin.unregisterBot(m, bot.id)) *>
                IO.blocking(nebflow.social.SocialChannels.deleteBotChannels(PathUtil.dataRoot, bot.id)) *>
                sessionStore.deleteSession(bot.sessionId) *>
                sharedResources.sessionModelOverrides.update(_ - bot.sessionId) *>
                sharedResources.sessionThinkingOverrides.update(_ - bot.sessionId) *>
                wsHub.broadcast(
                  Json.obj(
                    "type" -> "botDeleted".asJson,
                    "id" -> bot.id.asJson,
                    "sessionId" -> bot.sessionId.asJson
                  )
                )).attempt.void *>
                Ok(Json.obj("ok" -> true.asJson, "id" -> botId.asJson))
            case Left("default_protected") =>
              Forbidden(Json.obj("error" -> "Cannot delete default bot".asJson))
            case Left(_) =>
              NotFound(Json.obj("error" -> s"Bot not found: $botId".asJson))
          }
        }

      case req @ POST -> Root / "bots" / botId / "clear-history" =>
        withAuth(req) {
          store.get(botId).flatMap {
            case None => NotFound(Json.obj("error" -> s"Bot not found: $botId".asJson))
            case Some(bot) =>
              sessionStore.clearSessionHistory(bot.sessionId) *>
                wsHub.broadcast(
                  Json.obj(
                    "type" -> "sessionHistoryCleared".asJson,
                    "sessionId" -> bot.sessionId.asJson,
                    "botId" -> bot.id.asJson
                  )
                ) *>
                Ok(Json.obj("ok" -> true.asJson, "botId" -> bot.id.asJson, "sessionId" -> bot.sessionId.asJson))
          }
        }

      case req @ GET -> Root / "bots" / botId / "profile" =>
        withAuth(req) {
          store.get(botId).flatMap {
            case None => NotFound(Json.obj("error" -> s"Bot not found: $botId".asJson))
            case Some(bot) =>
              IO.blocking(MemoryStore.loadBotSoulMemory(botId).getOrElse("")).flatMap { soul =>
                Ok(Json.obj("bot" -> bot.asJson, "soul" -> soul.asJson))
              }
          }
        }

      case req @ PUT -> Root / "bots" / botId / "profile" =>
        withAuth(req) {
          store.get(botId).flatMap {
            case None => NotFound(Json.obj("error" -> s"Bot not found: $botId".asJson))
            case Some(existing) =>
              req.as[Json].flatMap { body =>
                val c = body.hcursor
                val name = c.downField("name").as[Option[String]].toOption.flatten
                val avatar = c.downField("avatar").as[Option[BotAvatar]].toOption.flatten
                val intro = c.downField("intro").as[Option[String]].toOption.flatten
                val pluginsOpt = parseBotPlugins(c)
                val modelRefField = c.downField("modelRef")
                val modelRef =
                  if modelRefField.succeeded then
                    Some(modelRefField.as[Option[String]].toOption.flatten.map(_.trim).filter(_.nonEmpty))
                  else None
                val subagentModelRefField = c.downField("subagentModelRef")
                val subagentModelRef =
                  if subagentModelRefField.succeeded then
                    Some(subagentModelRefField.as[Option[String]].toOption.flatten.map(_.trim).filter(_.nonEmpty))
                  else None
                val safetyModeField = c.downField("safetyMode")
                val parsedSafetyMode: Either[String, Option[Option[String]]] =
                  if !safetyModeField.succeeded then Right(None)
                  else
                    safetyModeField.as[Option[String]].toOption.flatten.map(_.trim).filter(_.nonEmpty) match
                      case None => Right(Some(None))
                      case Some(raw) =>
                        SafetyMode.fromWire(raw) match
                          case Some(m) => Right(Some(Some(SafetyMode.toString(m))))
                          case None => Left(s"Invalid safetyMode '$raw' — valid: confirm-edits, auto-edits, auto-all")
                val avatarUrlField = c.downField("avatarUrl")
                val avatarUrl =
                  if avatarUrlField.succeeded then
                    Some(avatarUrlField.as[Option[String]].toOption.flatten.map(_.trim).filter(_.nonEmpty))
                  else None
                val projectIds = parseProjectIds(c)
                val soulOpt = c.downField("soul").as[Option[String]].toOption.flatten
                val validatedPluginsIO: IO[Either[String, Option[List[String]]]] = pluginsOpt match
                  case Some(ps) => validateBotPlugins(ps).map(_.map(Some(_)))
                  case None => IO.pure(Right(None))
                parsedSafetyMode match
                  case Left(err) => BadRequest(Json.obj("error" -> err.asJson))
                  case Right(safetyMode) =>
                    validatedPluginsIO.flatMap {
                      case Left(err) => BadRequest(Json.obj("error" -> err.asJson))
                      case Right(validPlugins) =>
                        val saveSoulIo: IO[Either[String, Unit]] = soulOpt match
                          case None => IO.pure(Right(()))
                          case Some(content) =>
                            MemoryStore
                              .saveBotSoulMemory(botId, content)
                              .as(Right(()))
                              .recover { case rej: MemoryWriteGate.Rejected => Left(rej.detail) }
                        saveSoulIo.flatMap {
                          case Left(err) => BadRequest(Json.obj("error" -> err.asJson))
                          case Right(_) =>
                            val hasBotUpdate =
                              name.isDefined || avatar.isDefined || intro.isDefined ||
                                validPlugins.isDefined || modelRef.isDefined ||
                                subagentModelRef.isDefined || safetyMode.isDefined ||
                                avatarUrl.isDefined || projectIds.isDefined
                            val updateIo =
                              if hasBotUpdate then
                                store.update(
                                  botId,
                                  name = name,
                                  avatar = avatar,
                                  intro = intro,
                                  plugins = validPlugins,
                                  modelRef = modelRef,
                                  subagentModelRef = subagentModelRef,
                                  avatarUrl = avatarUrl,
                                  projectIds = projectIds,
                                  safetyMode = safetyMode
                                )
                              else IO.pure(Right(existing))
                            updateIo.flatMap {
                              case Left(err) => NotFound(Json.obj("error" -> err.asJson))
                              case Right(updatedBot) =>
                                syncBotRuntimeAfterUpdate(
                                  ctx,
                                  updatedBot,
                                  modelRefUpdated = modelRefField.succeeded,
                                  pluginsUpdated = pluginsOpt.isDefined
                                ) *>
                                  IO.blocking(MemoryStore.loadBotSoulMemory(botId).getOrElse("")).flatMap { soul =>
                                    Ok(Json.obj("bot" -> updatedBot.asJson, "soul" -> soul.asJson))
                                  }
                            }
                        }
                    }
              }
          }
        }

      case req @ GET -> Root / "bots" / botId / "soul" =>
        withAuth(req) {
          store.get(botId).flatMap {
            case None => NotFound(Json.obj("error" -> s"Bot not found: $botId".asJson))
            case Some(_) =>
              IO.blocking(MemoryStore.loadBotSoulMemory(botId).getOrElse("")).flatMap { content =>
                Ok(Json.obj("botId" -> botId.asJson, "content" -> content.asJson))
              }
          }
        }

      case req @ PUT -> Root / "bots" / botId / "soul" =>
        withAuth(req) {
          store.get(botId).flatMap {
            case None => NotFound(Json.obj("error" -> s"Bot not found: $botId".asJson))
            case Some(_) =>
              req.as[Json].flatMap { body =>
                val content = body.hcursor.downField("content").as[String].getOrElse("")
                MemoryStore
                  .saveBotSoulMemory(botId, content)
                  .flatMap(_ => Ok(Json.obj("ok" -> true.asJson, "botId" -> botId.asJson)))
                  .recoverWith { case rej: MemoryWriteGate.Rejected =>
                    BadRequest(Json.obj("error" -> rej.detail.asJson, "code" -> rej.code.toString.asJson))
                  }
              }
          }
        }

      case GET -> Root / "bots" / botId / "avatar" =>
        store.readBotAvatar(botId).flatMap {
          case None => NotFound(Json.obj("error" -> s"Avatar not found for bot: $botId".asJson))
          case Some(bytes) =>
            val isPng = bytes.length >= 4 && bytes(0) == 0x89.toByte && bytes(1) == 0x50.toByte &&
              bytes(2) == 0x4e.toByte && bytes(3) == 0x47.toByte
            val isWebp = bytes.length >= 12 &&
              bytes(0) == 'R'.toByte && bytes(1) == 'I'.toByte && bytes(2) == 'F'.toByte && bytes(3) == 'F'.toByte &&
              bytes(8) == 'W'.toByte && bytes(9) == 'E'.toByte && bytes(10) == 'B'.toByte && bytes(11) == 'P'.toByte
            val mediaType =
              if isPng then MediaType.image.png
              else if isWebp then MediaType.image.webp
              else MediaType.image.jpeg
            IO.pure(
              Response[IO](Status.Ok)
                .withEntity(fs2.Stream.emits(bytes).covary[IO])
                .withContentType(`Content-Type`(mediaType))
                .putHeaders(Header.Raw(org.typelevel.ci.CIString("Cache-Control"), "private, max-age=300"))
            )
        }

      case req @ PUT -> Root / "bots" / botId / "avatar" =>
        withAuth(req) {
          store.get(botId).flatMap {
            case None => NotFound(Json.obj("error" -> s"Bot not found: $botId".asJson))
            case Some(_) =>
              req.as[Json].flatMap { body =>
                val dataUrl = body.hcursor.downField("dataUrl").as[String].getOrElse("")
                decodeAvatarDataUrl(dataUrl) match
                  case Left(err) => BadRequest(Json.obj("error" -> err.asJson))
                  case Right(bytes) =>
                    store.writeBotAvatar(botId, bytes).flatMap {
                      case Right(bot) => Ok(Json.obj("bot" -> bot.asJson))
                      case Left(err) => NotFound(Json.obj("error" -> err.asJson))
                    }
              }
          }
        }

      case req @ DELETE -> Root / "bots" / botId / "avatar" =>
        withAuth(req) {
          store.clearBotAvatar(botId).flatMap {
            case Right(bot) => Ok(Json.obj("bot" -> bot.asJson))
            case Left(err) => NotFound(Json.obj("error" -> err.asJson))
          }
        }

      case req @ GET -> Root / "bots" / botId / "feishu" =>
        withAuth(req) {
          store.get(botId).flatMap {
            case None => NotFound(Json.obj("error" -> s"Bot not found: $botId".asJson))
            case Some(bot) =>
              val pName = nebflow.social.FeishuBridgePlugin.pluginNameFor(bot.id)
              for
                reg <- sharedResources.bridgeManager.fold(IO.pure(Set.empty[String]))(_.registeredNames)
                pluginOpt <- sharedResources.bridgeManager.fold(IO.pure(Option.empty[nebflow.bridge.BridgePlugin])) {
                  mgr =>
                    mgr.plugin(pName).flatMap {
                      case some @ Some(_) => IO.pure(some)
                      case None if bot.isDefault => mgr.plugin(nebflow.social.FeishuBridgePlugin.Name)
                      case None => IO.pure(None)
                    }
                }
                fbOpt = pluginOpt.collect { case fb: nebflow.social.FeishuBridgePlugin => fb }
                payload <- IO.blocking {
                  val base = nebflow.social.SocialChannels.botFeishuJson(PathUtil.dataRoot, bot.id, bot.isDefault, reg)
                  val conn = nebflow.social.FeishuBridgePlugin.connectionJsonForBot(
                    PathUtil.dataRoot,
                    bot.id,
                    bot.isDefault,
                    fbOpt
                  )
                  val connected = conn.hcursor.downField("connected").as[Boolean].getOrElse(false)
                  base.deepMerge(Json.obj("connected" -> connected.asJson, "connection" -> conn))
                }
                resp <- Ok(payload)
              yield resp
          }
        }

      case req @ (PUT | POST) -> Root / "bots" / botId / "feishu" =>
        withAuth(req) {
          store.get(botId).flatMap {
            case None => NotFound(Json.obj("error" -> s"Bot not found: $botId".asJson))
            case Some(bot) =>
              req.as[Json].flatMap { body =>
                store.list.flatMap { bots =>
                  IO.blocking(
                    nebflow.social.SocialChannels.saveForBot(PathUtil.dataRoot, bot.id, bot.isDefault, body, bots)
                  ).flatMap {
                    case Right(res) =>
                      sharedResources.bridgeManager
                        .traverse_(m => nebflow.social.FeishuBridgePlugin.syncBot(m, PathUtil.dataRoot, bot))
                        .start
                        .void *> Ok(res)
                    case Left(nebflow.social.SocialChannels.Failure.AppIdConflict(appId, cId, cName)) =>
                      Conflict(
                        Json.obj(
                          "error" -> s"该飞书 App ID ($appId) 已被 Bot「$cName」绑定，请先解绑或使用其他飞书应用".asJson,
                          "code" -> "feishu_app_id_conflict".asJson,
                          "conflictBotId" -> cId.asJson,
                          "conflictBotName" -> cName.asJson
                        )
                      )
                    case Left(nebflow.social.SocialChannels.Failure.InvalidField(f, r)) =>
                      BadRequest(
                        Json.obj(
                          "error" -> s"Invalid field '$f': $r".asJson,
                          "code" -> "invalid_field".asJson,
                          "field" -> f.asJson
                        )
                      )
                    case Left(nebflow.social.SocialChannels.Failure.SecretMode(f, r)) =>
                      Forbidden(
                        Json.obj(
                          "error" -> r.asJson,
                          "code" -> "secret_mode".asJson,
                          "field" -> f.asJson
                        )
                      )
                    case Left(nebflow.social.SocialChannels.Failure.UnknownChannel(id)) =>
                      BadRequest(Json.obj("error" -> s"Unknown channel: $id".asJson))
                    case Left(nebflow.social.SocialChannels.Failure.Io(r)) =>
                      InternalServerError(Json.obj("error" -> r.asJson, "code" -> "io_error".asJson))
                  }
                }
              }
          }
        }

      case req @ POST -> Root / "bots" / botId / "feishu" / "scan-bind" / "begin" =>
        withAuth(req) {
          store.get(botId).flatMap {
            case None => NotFound(Json.obj("error" -> s"Bot not found: $botId".asJson))
            case Some(bot) =>
              scanBindForBot(bot.id).begin().flatMap(Ok(_))
          }
        }

      case req @ GET -> Root / "bots" / botId / "feishu" / "scan-bind" / "status" =>
        withAuth(req) {
          store.get(botId).flatMap {
            case None => NotFound(Json.obj("error" -> s"Bot not found: $botId".asJson))
            case Some(bot) =>
              val scanId = req.params.getOrElse("scanId", "").trim
              if scanId.isEmpty then BadRequest(Json.obj("error" -> "scanId is required".asJson))
              else
                scanBindForBot(bot.id).status(scanId).flatMap {
                  case Some(j) => Ok(j)
                  case None => NotFound(Json.obj("error" -> s"Unknown scanId: $scanId".asJson))
                }
          }
        }

      case req @ DELETE -> Root / "bots" / botId / "feishu" =>
        withAuth(req) {
          store.get(botId).flatMap {
            case None => NotFound(Json.obj("error" -> s"Bot not found: $botId".asJson))
            case Some(bot) =>
              Option(botFeishuScanBinds.remove(bot.id)).traverse_(_.cancelActive()) *>
                IO.blocking(nebflow.social.SocialChannels.unbindForBot(PathUtil.dataRoot, bot.id)).flatMap {
                  case Left(err) =>
                    InternalServerError(Json.obj("error" -> err.toString.asJson))
                  case Right(()) =>
                    val clearLegacy =
                      if bot.isDefault then
                        sharedResources.bridgeManager.traverse_(_.unregister(nebflow.social.FeishuBridgePlugin.Name))
                      else IO.unit
                    clearLegacy *>
                      sharedResources.bridgeManager
                        .traverse_(m => nebflow.social.FeishuBridgePlugin.unregisterBot(m, bot.id)) *>
                      Ok(Json.obj("ok" -> true.asJson, "botId" -> bot.id.asJson))
                }
          }
        }

      case req @ GET -> Root / "onboarding" / "v2" =>
        withAuth(req) {
          for
            st <- BotOnboardingService.getState(PathUtil.dataRoot)
            defBot <- store.defaultBot
            configured <- nebflow.service.ConfigService.isConfigured.handleError(_ => false)
            userName <- IO.delay(
              MemoryStore.loadUserMemory.map(BotOnboardingService.extractUserNameFromMarkdown).getOrElse("")
            )
            resp <- Ok(
              Json.obj(
                "state" -> st.state.asJson,
                "profileSaved" -> st.profileSaved.asJson,
                "injectedSessionId" -> st.injectedSessionId.asJson,
                "botId" -> defBot.map(_.id).asJson,
                "botName" -> defBot.map(_.name).asJson,
                "userName" -> userName.asJson,
                "configured" -> configured.asJson
              )
            )
          yield resp
        }

      case req @ POST -> Root / "onboarding" / "v2" / "profile" =>
        withAuth(req) {
          req.as[Json].flatMap { body =>
            val c = body.hcursor
            val reqBotId = c.downField("botId").as[Option[String]].toOption.flatten.map(_.trim).filter(_.nonEmpty)
            val botName = c.downField("botName").as[Option[String]].toOption.flatten.map(_.trim).filter(_.nonEmpty)
            val userName = c.downField("userName").as[Option[String]].toOption.flatten.map(_.trim).filter(_.nonEmpty)
            for
              targetBot <- reqBotId match
                case Some(id) => store.get(id)
                case None => store.defaultBot
              updatedBotRes <- (targetBot, botName) match
                case (Some(b), Some(newName)) if newName != b.name =>
                  store.update(b.id, name = Some(newName))
                case (Some(b), _) =>
                  IO.pure(Right(b))
                case (None, _) =>
                  IO.pure(Left("Default bot not found"))
              resp <- updatedBotRes match
                case Left(err) => BadRequest(Json.obj("error" -> err.asJson))
                case Right(savedBot) =>
                  val saveUserIo = userName match
                    case Some(uName) =>
                      val nextMd = BotOnboardingService.upsertUserNameInMarkdown(MemoryStore.loadUserMemory, uName)
                      MemoryStore.saveUserMemory(nextMd)
                    case None => IO.unit
                  for
                    _ <- saveUserIo
                    _ <- sessionStore.promoteToBotSession(savedBot.sessionId, savedBot.id, Some(savedBot.name)).attempt
                    st <- BotOnboardingService.markProfileSaved(PathUtil.dataRoot)
                    finalUser <- IO.delay(
                      MemoryStore.loadUserMemory
                        .map(BotOnboardingService.extractUserNameFromMarkdown)
                        .getOrElse(userName.getOrElse(""))
                    )
                    r <- Ok(
                      Json.obj(
                        "ok" -> true.asJson,
                        "bot" -> savedBot.asJson,
                        "userName" -> finalUser.asJson,
                        "profileSaved" -> st.profileSaved.asJson,
                        "state" -> st.state.asJson
                      )
                    )
                  yield r
            yield resp
          }
        }

      case req @ POST -> Root / "onboarding" / "v2" / "done" =>
        withAuth(req) {
          BotOnboardingService.markDone(PathUtil.dataRoot).flatMap { st =>
            Ok(Json.obj("ok" -> true.asJson, "state" -> st.state.asJson))
          }
        }
    }

end BotRoutes
