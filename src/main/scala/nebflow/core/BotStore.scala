package nebflow.core

import cats.effect.IO
import io.circe.syntax.*
import io.circe.{Decoder, Encoder, Json}
import nebflow.shared.PathUtil

import java.util.UUID
import java.util.concurrent.locks.ReentrantLock

/**
 * Bot v2 P0: 7×7 pixel avatar representation for a resident Bot.
 * `pattern` holds 7 strings of 7 characters: legacy `'0'`/`'1'` (single `color`),
 * or digit-indexed `'1'`..`'9'` where digit N picks `palette(N-1)`; `'0'` = transparent.
 * `palette` is empty for legacy single-color avatars (renderers fall back to `color`).
 */
case class BotAvatar(
  color: String = "#6366f1",
  pattern: List[String] = Nil,
  palette: List[String] = Nil
)

object BotAvatar:

  given Encoder[BotAvatar] = Encoder.instance { a =>
    Json.obj(
      "color" -> a.color.asJson,
      "pattern" -> a.pattern.asJson,
      "palette" -> a.palette.asJson
    )
  }

  given Decoder[BotAvatar] = Decoder.instance { c =>
    for
      color <- c.downField("color").as[Option[String]].map(_.map(_.trim).filter(_.nonEmpty).getOrElse("#6366f1"))
      pattern <- c.downField("pattern").as[Option[List[String]]].map(_.getOrElse(Nil))
      palette <- c
        .downField("palette")
        .as[Option[List[String]]]
        .map(
          _.getOrElse(Nil).map(_.trim).filter(_.nonEmpty).take(9)
        )
    yield BotAvatar(color, pattern, palette)
  }

/**
 * Bot v2 P0: Resident Bot record persisted in `<dataRoot>/bots/bots.json`.
 * `plugins` reserves the "capability = plugin set" data slot for P1 without exposing a picker UI in P0.
 */
case class BotRecord(
  id: String,
  name: String,
  avatar: BotAvatar = BotAvatar(),
  intro: String = "",
  plugins: List[String] = Nil,
  modelRef: Option[String] = None,
  subagentModelRef: Option[String] = None,
  sessionId: String = "",
  createdAt: Long,
  updatedAt: Long,
  isDefault: Boolean = false,
  avatarUrl: Option[String] = None,
  projectIds: List[String] = Nil,
  safetyMode: Option[String] = None
)

object BotRecord:

  given Encoder[BotRecord] = Encoder.instance { b =>
    Json.obj(
      "id" -> b.id.asJson,
      "name" -> b.name.asJson,
      "avatar" -> b.avatar.asJson,
      "intro" -> b.intro.asJson,
      "plugins" -> b.plugins.asJson,
      "modelRef" -> b.modelRef.asJson,
      "subagentModelRef" -> b.subagentModelRef.asJson,
      "sessionId" -> b.sessionId.asJson,
      "createdAt" -> b.createdAt.asJson,
      "updatedAt" -> b.updatedAt.asJson,
      "isDefault" -> b.isDefault.asJson,
      "avatarUrl" -> b.avatarUrl.asJson,
      "projectIds" -> b.projectIds.asJson,
      "safetyMode" -> b.safetyMode.asJson
    )
  }

  given Decoder[BotRecord] = Decoder.instance { c =>
    for
      id <- c.downField("id").as[String]
      name <- c.downField("name").as[String]
      avatar <- c.downField("avatar").as[Option[BotAvatar]].map(_.getOrElse(BotAvatar()))
      intro <- c.downField("intro").as[Option[String]].map(_.getOrElse(""))
      pluginsRaw <- c.downField("plugins").as[Option[List[String]]]
      botPluginIdsAlias <- c.downField("botPluginIds").as[Option[List[String]]]
      plugins = pluginsRaw.orElse(botPluginIdsAlias).getOrElse(Nil).map(_.trim).filter(_.nonEmpty).distinct
      modelRef <- c.downField("modelRef").as[Option[String]].map(_.map(_.trim).filter(_.nonEmpty))
      subagentModelRef <- c.downField("subagentModelRef").as[Option[String]].map(_.map(_.trim).filter(_.nonEmpty))
      sessionId <- c
        .downField("sessionId")
        .as[Option[String]]
        .map(_.map(_.trim).filter(_.nonEmpty).getOrElse(s"bot-sess-$id"))
      createdAt <- c.downField("createdAt").as[Option[Long]].map(_.getOrElse(0L))
      updatedAt <- c.downField("updatedAt").as[Option[Long]].map(_.getOrElse(createdAt))
      isDefault <- c.downField("isDefault").as[Option[Boolean]].map(_.getOrElse(false))
      avatarUrl <- c.downField("avatarUrl").as[Option[String]].map(_.map(_.trim).filter(_.nonEmpty))
      projectIdsRaw <- c.downField("projectIds").as[Option[List[String]]]
      projectsAlias <- c.downField("projects").as[Option[List[String]]]
      projectIds = projectIdsRaw.orElse(projectsAlias).getOrElse(Nil).map(_.trim).filter(_.nonEmpty).distinct
      safetyMode <- c
        .downField("safetyMode")
        .as[Option[String]]
        .map(_.map(_.trim).filter(_.nonEmpty).flatMap(SafetyMode.fromWire).map(SafetyMode.toString))
    yield BotRecord(
      id,
      name,
      avatar,
      intro,
      plugins,
      modelRef,
      subagentModelRef,
      sessionId,
      createdAt,
      updatedAt,
      isDefault,
      avatarUrl,
      projectIds,
      safetyMode
    )
  }

final class BotStore(storeFile: => os.Path):
  private val ioLock = new ReentrantLock()
  @volatile private var cachedBotsState: Option[(os.Path, Long, List[BotRecord])] = None

  def botDir(botId: String): os.Path = (storeFile / os.up) / botId

  def botSoulPath(botId: String): os.Path = botDir(botId) / "Soul.md"

  def botAvatarFile(botId: String): os.Path = botDir(botId) / "avatar"

  private def readAllSync(): List[BotRecord] =
    ioLock.lock()
    try
      val f = storeFile
      if !os.isFile(f) then
        cachedBotsState = None
        Nil
      else
        val mtime = os.mtime(f)
        cachedBotsState match
          case Some((cachedPath, cachedMtime, cached)) if cachedPath == f && cachedMtime == mtime =>
            cached
          case _ =>
            val parsed = io.circe.parser
              .parse(os.read(f))
              .toOption
              .flatMap(_.hcursor.downField("bots").as[List[BotRecord]].toOption)
              .getOrElse(Nil)
            cachedBotsState = Some((f, mtime, parsed))
            parsed
    finally ioLock.unlock()

  private def writeAllSync(bots: List[BotRecord]): Unit =
    ioLock.lock()
    try
      val f = storeFile
      os.makeDir.all(f / os.up)
      val tmp = f / os.up / s"${f.last}.${UUID.randomUUID()}.tmp"
      os.write.over(tmp, Json.obj("bots" -> bots.asJson).spaces2)
      os.move(tmp, f, replaceExisting = true, atomicMove = true)
      val mtime = if os.isFile(f) then os.mtime(f) else 0L
      cachedBotsState = Some((f, mtime, bots))
    finally ioLock.unlock()

  def list: IO[List[BotRecord]] =
    IO.blocking(readAllSync())

  def get(id: String): IO[Option[BotRecord]] =
    list.map(_.find(_.id == id))

  def defaultBot: IO[Option[BotRecord]] =
    list.map(_.find(_.isDefault))

  def findBySessionId(sessionId: String): IO[Option[BotRecord]] =
    val clean = sessionId.trim
    if clean.isEmpty then IO.pure(None)
    else list.map(_.find(_.sessionId == clean))

  def botsForProject(projectName: String, projectId: Option[String] = None): IO[List[BotRecord]] =
    val targets = (List(projectName) ++ projectId.toList).map(_.trim).filter(_.nonEmpty).toSet
    if targets.isEmpty then IO.pure(Nil)
    else list.map(_.filter(_.projectIds.exists(ref => targets.contains(ref.trim))))

  def create(
    name: String,
    avatar: BotAvatar = BotAvatar(),
    intro: String = "",
    plugins: List[String] = Nil,
    modelRef: Option[String] = None,
    subagentModelRef: Option[String] = None,
    sessionId: Option[String] = None,
    isDefault: Boolean = false,
    avatarUrl: Option[String] = None,
    projectIds: List[String] = Nil,
    safetyMode: Option[String] = None
  ): IO[Either[String, BotRecord]] =
    val cleanName = name.trim
    if cleanName.isEmpty then IO.pure(Left("Bot name must not be empty"))
    else
      IO.blocking {
        ioLock.lock()
        try
          val now = System.currentTimeMillis()
          val id = s"bot-${UUID.randomUUID().toString.take(8)}"
          val resolvedSessionId = sessionId.map(_.trim).filter(_.nonEmpty).getOrElse(s"bot-sess-$id")
          val cleanPlugins = plugins.map(_.trim).filter(_.nonEmpty).distinct
          val cleanModelRef = modelRef.map(_.trim).filter(_.nonEmpty)
          val cleanSubagentModelRef = subagentModelRef.map(_.trim).filter(_.nonEmpty)
          val cleanAvatarUrl = avatarUrl.map(_.trim).filter(_.nonEmpty)
          val cleanProjectIds = projectIds.map(_.trim).filter(_.nonEmpty).distinct
          val cleanSafetyMode =
            safetyMode.map(_.trim).filter(_.nonEmpty).flatMap(SafetyMode.fromWire).map(SafetyMode.toString)
          val record = BotRecord(
            id = id,
            name = cleanName,
            avatar = avatar,
            intro = intro.trim,
            plugins = cleanPlugins,
            modelRef = cleanModelRef,
            subagentModelRef = cleanSubagentModelRef,
            sessionId = resolvedSessionId,
            createdAt = now,
            updatedAt = now,
            isDefault = isDefault,
            avatarUrl = cleanAvatarUrl,
            projectIds = cleanProjectIds,
            safetyMode = cleanSafetyMode
          )
          val existing = readAllSync()
          writeAllSync(record :: existing)
          Right(record)
        finally ioLock.unlock()
      }

  def upsertDefaultBot(record: BotRecord): IO[BotRecord] =
    IO.blocking {
      ioLock.lock()
      try
        val existing = readAllSync()
        existing.find(_.isDefault) match
          case Some(cur) => cur
          case None =>
            val clean = record.copy(
              isDefault = true,
              projectIds = record.projectIds.map(_.trim).filter(_.nonEmpty).distinct
            )
            val withoutSameId = existing.filterNot(_.id == clean.id)
            writeAllSync(clean :: withoutSameId)
            clean
      finally ioLock.unlock()
    }

  def update(
    id: String,
    name: Option[String] = None,
    avatar: Option[BotAvatar] = None,
    intro: Option[String] = None,
    plugins: Option[List[String]] = None,
    modelRef: Option[Option[String]] = None,
    subagentModelRef: Option[Option[String]] = None,
    avatarUrl: Option[Option[String]] = None,
    projectIds: Option[List[String]] = None,
    safetyMode: Option[Option[String]] = None
  ): IO[Either[String, BotRecord]] =
    IO.blocking {
      ioLock.lock()
      try
        val existing = readAllSync()
        existing.find(_.id == id) match
          case None => Left(s"Bot not found: $id")
          case Some(cur) =>
            val nextName = name.map(_.trim).filter(_.nonEmpty).getOrElse(cur.name)
            val nextAvatar = avatar.getOrElse(cur.avatar)
            val nextIntro = intro.map(_.trim).getOrElse(cur.intro)
            val nextPlugins = plugins.map(_.map(_.trim).filter(_.nonEmpty).distinct).getOrElse(cur.plugins)
            val nextModelRef = modelRef.map(_.map(_.trim).filter(_.nonEmpty)).getOrElse(cur.modelRef)
            val nextSubagentModelRef =
              subagentModelRef.map(_.map(_.trim).filter(_.nonEmpty)).getOrElse(cur.subagentModelRef)
            val nextAvatarUrl = avatarUrl.map(_.map(_.trim).filter(_.nonEmpty)).getOrElse(cur.avatarUrl)
            val nextProjectIds = projectIds.map(_.map(_.trim).filter(_.nonEmpty).distinct).getOrElse(cur.projectIds)
            val nextSafetyMode =
              safetyMode
                .map(_.map(_.trim).filter(_.nonEmpty).flatMap(SafetyMode.fromWire).map(SafetyMode.toString))
                .getOrElse(cur.safetyMode)
            val updated = cur.copy(
              name = nextName,
              avatar = nextAvatar,
              intro = nextIntro,
              plugins = nextPlugins,
              modelRef = nextModelRef,
              subagentModelRef = nextSubagentModelRef,
              avatarUrl = nextAvatarUrl,
              projectIds = nextProjectIds,
              safetyMode = nextSafetyMode,
              updatedAt = System.currentTimeMillis()
            )
            writeAllSync(existing.map(b => if b.id == id then updated else b))
            Right(updated)
      finally ioLock.unlock()
    }

  /**
   * Idempotently bind a project name to a Bot's `projectIds` list.
   * No-op (returns current record) if already bound; preserves order and deduplicates.
   */
  def bindProject(botId: String, projectName: String): IO[Either[String, BotRecord]] =
    val cleanBotId = botId.trim
    val cleanProject = projectName.trim
    if cleanBotId.isEmpty || cleanProject.isEmpty then IO.pure(Left("botId and projectName must not be empty"))
    else
      IO.blocking {
        ioLock.lock()
        try
          val existing = readAllSync()
          existing.find(_.id == cleanBotId) match
            case None => Left(s"Bot not found: $cleanBotId")
            case Some(cur) =>
              if cur.projectIds.contains(cleanProject) then Right(cur)
              else
                val updated = cur.copy(
                  projectIds = (cur.projectIds :+ cleanProject).distinct,
                  updatedAt = System.currentTimeMillis()
                )
                writeAllSync(existing.map(b => if b.id == cleanBotId then updated else b))
                Right(updated)
        finally ioLock.unlock()
      }

  /**
   * Idempotently bind a project name to multiple Bots (deduplicated).
   * Unknown botIds are skipped; returns the resulting BotRecords for bound bots.
   */
  def bindProjects(botIds: List[String], projectName: String): IO[List[BotRecord]] =
    val cleanProject = projectName.trim
    val cleanIds = botIds.map(_.trim).filter(_.nonEmpty).distinct
    if cleanIds.isEmpty || cleanProject.isEmpty then IO.pure(Nil)
    else
      IO.blocking {
        ioLock.lock()
        try
          val existing = readAllSync()
          val idSet = cleanIds.toSet
          val now = System.currentTimeMillis()
          var changed = false
          val updatedList = existing.map { cur =>
            if idSet.contains(cur.id) && !cur.projectIds.contains(cleanProject) then
              changed = true
              cur.copy(
                projectIds = (cur.projectIds :+ cleanProject).distinct,
                updatedAt = now
              )
            else cur
          }
          if changed then writeAllSync(updatedList)
          updatedList.filter(b => idSet.contains(b.id))
        finally ioLock.unlock()
      }

  /**
   * 级联迁移/更新所有 Bot 的 `projectIds` 中的项目引用（`oldRef` → `newRef`）。
   * 典型场景：项目 rename 时将存量按旧 `name` 书写的绑定迁移为不可变项目 `id`，
   * 幂等且去重，返回实际发生变更的 Bot ID 列表。
   */
  def migrateProjectRef(oldRef: String, newRef: String): IO[List[String]] =
    val cleanOld = Option(oldRef).map(_.trim).getOrElse("")
    val cleanNew = Option(newRef).map(_.trim).getOrElse("")
    if cleanOld.isEmpty || cleanNew.isEmpty || cleanOld == cleanNew then IO.pure(Nil)
    else
      IO.blocking {
        ioLock.lock()
        try
          val existing = readAllSync()
          val now = System.currentTimeMillis()
          val changedIds = List.newBuilder[String]
          val updated = existing.map { bot =>
            if bot.projectIds.exists(_.trim == cleanOld) then
              val nextIds = bot.projectIds
                .map(p => if p.trim == cleanOld then cleanNew else p.trim)
                .filter(_.nonEmpty)
                .distinct
              if nextIds != bot.projectIds then
                changedIds += bot.id
                bot.copy(projectIds = nextIds, updatedAt = now)
              else bot
            else bot
          }
          val changed = changedIds.result()
          if changed.nonEmpty then writeAllSync(updated)
          changed
        finally ioLock.unlock()
      }

  /**
   * 显式清理所有 Bot 中指向已卸载/已移除项目的 `projectIds`（同时匹配 `projectName` 与不可变 `projectId`）。
   * 返回实际发生变更的 Bot ID 列表，供 `ProjectUnmount` 记录审计日志。
   */
  def removeProjectRef(projectName: String, projectId: Option[String] = None): IO[List[String]] =
    val targets =
      (Option(projectName).map(_.trim).filter(_.nonEmpty).toSet ++
        projectId.map(_.trim).filter(_.nonEmpty).toSet)
    if targets.isEmpty then IO.pure(Nil)
    else
      IO.blocking {
        ioLock.lock()
        try
          val existing = readAllSync()
          val now = System.currentTimeMillis()
          val changedIds = List.newBuilder[String]
          val updated = existing.map { bot =>
            val nextIds = bot.projectIds.map(_.trim).filter(p => p.nonEmpty && !targets.contains(p)).distinct
            if nextIds != bot.projectIds then
              changedIds += bot.id
              bot.copy(projectIds = nextIds, updatedAt = now)
            else bot
          }
          val changed = changedIds.result()
          if changed.nonEmpty then writeAllSync(updated)
          changed
        finally ioLock.unlock()
      }

  def readBotAvatar(botId: String): IO[Option[Array[Byte]]] =
    IO.blocking {
      val f = botAvatarFile(botId)
      if os.isFile(f) then Some(os.read.bytes(f)) else None
    }

  def writeBotAvatar(botId: String, bytes: Array[Byte]): IO[Either[String, BotRecord]] =
    IO.blocking {
      val f = botAvatarFile(botId)
      os.makeDir.all(f / os.up)
      os.write.over(f, bytes, createFolders = true)
    } *> update(botId, avatarUrl = Some(Some(s"/api/bots/$botId/avatar")))

  def clearBotAvatar(botId: String): IO[Either[String, BotRecord]] =
    IO.blocking {
      val f = botAvatarFile(botId)
      if os.exists(f) then os.remove(f)
    } *> update(botId, avatarUrl = Some(None))

  def delete(id: String): IO[Boolean] =
    deleteChecked(id).map(_.isRight)

  def deleteChecked(id: String): IO[Either[String, BotRecord]] =
    IO.blocking {
      ioLock.lock()
      try
        val existing = readAllSync()
        existing.find(_.id == id) match
          case None => Left("not_found")
          case Some(bot) if bot.isDefault => Left("default_protected")
          case Some(bot) =>
            val remaining = existing.filterNot(_.id == id)
            writeAllSync(remaining)
            val dir = botDir(id)
            if os.exists(dir) then os.remove.all(dir)
            Right(bot)
      finally ioLock.unlock()
    }

object BotStore:
  val default: BotStore = new BotStore(PathUtil.dataRoot / "bots" / "bots.json")
