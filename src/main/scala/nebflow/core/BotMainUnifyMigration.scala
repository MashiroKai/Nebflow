package nebflow.core

import cats.effect.IO
import io.circe.Json
import io.circe.syntax.*
import nebflow.actor.RootAgentIdentity
import nebflow.shared.{MemoryStore, NebflowLogger, PathUtil}

/**
 * Bot unify Phase 1: idempotent, lossless boot-time migration from the legacy
 * single Nebula root session to the unified Bot model.
 *
 * When no `isDefault = true` Bot exists yet:
 *   1. Claims the legacy Nebula main session in-place (preserving `sessionId` and all message files).
 *   2. Copies existing `Soul.md` (or legacy `agents/Nebula/memory.md`) to `<dataRoot>/bots/<botId>/Soul.md`.
 *   3. Copies existing Nebula custom avatar (if any) to `<dataRoot>/bots/<botId>/avatar`.
 *   4. Associates all currently mounted projects with the default Bot (`projectIds`).
 *   5. Promotes the claimed `SessionMeta` to `sessionKind = Some("bot")` and `botId = Some(bot.id)`.
 */
object BotMainUnifyMigration:

  private val log = NebflowLogger.forName("nebflow.core.BotMainUnifyMigration")
  val DefaultBotId = "bot-default"
  val MarkerFileName = ".unify-migrated-v1.json"

  enum Result:
    case AlreadyMigrated(bot: BotRecord)
    case Migrated(bot: BotRecord, soulCopied: Boolean, avatarCopied: Boolean, projectCount: Int)

  private def readLegacyDisplayName(dataRoot: os.Path): Option[String] =
    val agentJson = dataRoot / "agents" / RootAgentIdentity.Name / "agent.json"
    if !os.isFile(agentJson) then None
    else
      scala.util
        .Try {
          io.circe.parser
            .parse(os.read(agentJson))
            .toOption
            .flatMap(_.hcursor.downField("displayName").as[Option[String]].toOption.flatten)
            .map(_.trim)
            .filter(_.nonEmpty)
        }
        .toOption
        .flatten

  private def copySoulIfNeeded(dataRoot: os.Path, targetSoul: os.Path): Boolean =
    if os.isFile(targetSoul) && os.stat(targetSoul).size > 0 then false
    else
      val rootSoul = dataRoot / "Soul.md"
      val legacySoul = dataRoot / "agents" / RootAgentIdentity.Name / "memory.md"
      val sourceOpt =
        if os.isFile(rootSoul) && os.read(rootSoul).trim.nonEmpty then Some(rootSoul)
        else if os.isFile(legacySoul) && os.read(legacySoul).trim.nonEmpty then Some(legacySoul)
        else None
      sourceOpt match
        case Some(src) =>
          os.makeDir.all(targetSoul / os.up)
          os.write.over(targetSoul, os.read(src), createFolders = true)
          true
        case None => false

  private def copyAvatarIfNeeded(dataRoot: os.Path, targetAvatar: os.Path): Boolean =
    if os.isFile(targetAvatar) && os.stat(targetAvatar).size > 0 then true
    else
      val legacyAvatar = dataRoot / "agents" / RootAgentIdentity.Name / "avatar"
      if os.isFile(legacyAvatar) && os.stat(legacyAvatar).size > 0 then
        os.makeDir.all(targetAvatar / os.up)
        os.write.over(targetAvatar, os.read.bytes(legacyAvatar), createFolders = true)
        true
      else false

  def migrate(
    dataRoot: os.Path,
    botStore: BotStore,
    sessionStore: SessionStore,
    mountedProjectNames: List[String],
    preferredSessionId: Option[String] = None
  ): IO[Result] =
    botStore.defaultBot.flatMap {
      case Some(existing) =>
        sessionStore
          .promoteToBotSession(existing.sessionId, existing.id, Some(existing.name))
          .as(Result.AlreadyMigrated(existing))
      case None =>
        for
          legacyOpt <- sessionStore.findLegacyRootSession(preferredSessionId)
          defaultName = readLegacyDisplayName(dataRoot).getOrElse("Stand")
          resolvedSid <- legacyOpt match
            case Some(meta) => IO.pure(meta.id)
            case None =>
              val freshSid = s"bot-sess-$DefaultBotId"
              sessionStore
                .getOrCreateSession(
                  freshSid,
                  defaultName,
                  agentName = Some(RootAgentIdentity.Name),
                  sessionKind = Some("bot")
                )
                .map(_._1.id)
          (soulCopied, avatarCopied) <- IO.blocking {
            val soulTarget = botStore.botSoulPath(DefaultBotId)
            val avatarTarget = botStore.botAvatarFile(DefaultBotId)
            val sCopied = copySoulIfNeeded(dataRoot, soulTarget)
            val aCopied = copyAvatarIfNeeded(dataRoot, avatarTarget)
            (sCopied, aCopied)
          }
          _ = if soulCopied then MemoryStore.invalidateBotSoulCache(DefaultBotId)
          now = System.currentTimeMillis()
          cleanProjects = mountedProjectNames.map(_.trim).filter(_.nonEmpty).distinct
          record = BotRecord(
            id = DefaultBotId,
            name = defaultName,
            avatar = BotAvatar(),
            intro = "",
            plugins = Nil,
            modelRef = None,
            sessionId = resolvedSid,
            createdAt = now,
            updatedAt = now,
            isDefault = true,
            avatarUrl = if avatarCopied then Some(s"/api/bots/$DefaultBotId/avatar") else None,
            projectIds = cleanProjects
          )
          saved <- botStore.upsertDefaultBot(record)
          _ <- sessionStore.promoteToBotSession(saved.sessionId, saved.id, Some(saved.name))
          _ <- IO.blocking {
            val marker = dataRoot / "bots" / MarkerFileName
            val payload = Json.obj(
              "version" -> 1.asJson,
              "defaultBotId" -> saved.id.asJson,
              "sessionId" -> saved.sessionId.asJson,
              "migratedAt" -> now.asJson,
              "projectCount" -> saved.projectIds.size.asJson
            )
            os.write.over(marker, payload.spaces2, createFolders = true)
          }.attempt
        yield Result.Migrated(saved, soulCopied, avatarCopied, saved.projectIds.size)
    }

  def runAtBoot(
    sessionStore: SessionStore,
    mountedProjectNames: => List[String],
    preferredSessionId: Option[String] = None,
    botStore: BotStore = BotStore.default,
    dataRoot: => os.Path = PathUtil.dataRoot
  ): IO[Unit] =
    IO(mountedProjectNames)
      .flatMap(projects => migrate(dataRoot, botStore, sessionStore, projects, preferredSessionId))
      .flatMap {
        case Result.AlreadyMigrated(_) => IO.unit
        case Result.Migrated(bot, soulCopied, avatarCopied, projectCount) =>
          log.info(
            s"BotMainUnifyMigration: created default bot id=${bot.id} session=${bot.sessionId} " +
              s"soulCopied=$soulCopied avatarCopied=$avatarCopied projects=$projectCount"
          )
      }
      .handleErrorWith { err =>
        log.warn(s"BotMainUnifyMigration failed (non-fatal): ${err.getMessage}")
      }

end BotMainUnifyMigration
