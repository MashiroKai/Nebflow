package nebflow.core

import cats.effect.unsafe.implicits.global
import io.circe.syntax.*
import munit.FunSuite
import nebflow.shared.SessionMeta

class BotStoreSpec extends FunSuite:

  test("BotAvatar codec roundtrips palette digits and keeps legacy single-color decode") {
    import io.circe.parser.*

    // 新格式：数字索引 + palette 往返
    val multi = BotAvatar(
      color = "#6366f1",
      pattern = List("0001000", "2212122"),
      palette = List("#111827", "#FACC15")
    )
    val json = multi.asJson.noSpaces
    assertEquals(
      decode[BotAvatar](json).toOption.get,
      multi
    )

    // 旧格式：无 palette 字段 → palette = Nil，color 原样保留（渲染器回退单色）
    val legacyJson = """{"color":"#10b981","pattern":["0111110","1000001"]}"""
    val legacy = decode[BotAvatar](legacyJson).toOption.get
    assertEquals(legacy.color, "#10b981")
    assertEquals(legacy.palette, Nil)
    assertEquals(legacy.pattern, List("0111110", "1000001"))

    // palette 白名单清洗：空串剔除、截断到 9 色
    val dirty = decode[BotAvatar](
      """{"color":"#6366f1","pattern":[],"palette":[" #111827 ","","","#FACC15","#EC4899","#06b6d4","#8b5cf6","#f59e0b","#10b981","#6366f1","#ec4899"]}"""
    ).toOption.get
    assertEquals(dirty.palette.take(2), List("#111827", "#FACC15"))
    assertEquals(dirty.palette.length, 9)
  }

  test("BotStore create/list/get/update/delete roundtrip preserves plugins slot") {
    val dir = os.temp.dir()
    try
      val store = new BotStore(dir / "bots" / "bots.json")
      assertEquals(store.list.unsafeRunSync(), Nil)

      val created = store
        .create(
          name = "  Mail Helper  ",
          avatar = BotAvatar(color = "#10b981", pattern = List("0111110", "1000001")),
          intro = "Drafts and sends emails",
          plugins = List("mail-sender", "mail-sender", "calendar")
        )
        .unsafeRunSync()

      assert(created.isRight)
      val bot = created.toOption.get
      assertEquals(bot.name, "Mail Helper")
      assertEquals(bot.intro, "Drafts and sends emails")
      assertEquals(bot.plugins, List("mail-sender", "calendar"))
      assertEquals(bot.avatar.color, "#10b981")
      assert(bot.sessionId.startsWith("bot-sess-"))

      val listed = store.list.unsafeRunSync()
      assertEquals(listed.map(_.id), List(bot.id))
      assertEquals(store.get(bot.id).unsafeRunSync().map(_.name), Some("Mail Helper"))

      val updated = store
        .update(bot.id, name = Some("Mail Pro"), plugins = Some(List("mail-sender")))
        .unsafeRunSync()
      assertEquals(updated.map(_.name), Right("Mail Pro"))
      assertEquals(updated.map(_.plugins), Right(List("mail-sender")))

      assertEquals(store.delete(bot.id).unsafeRunSync(), true)
      assertEquals(store.delete(bot.id).unsafeRunSync(), false)
      assertEquals(store.list.unsafeRunSync(), Nil)
    finally os.remove.all(dir)
  }

  test("BotStore rejects empty name") {
    val dir = os.temp.dir()
    try
      val store = new BotStore(dir / "bots.json")
      val res = store.create(name = "   ").unsafeRunSync()
      assert(res.isLeft)
    finally os.remove.all(dir)
  }

  test("SessionMeta sessionKind roundtrips and defaults to None when absent") {
    val tempMeta = SessionMeta(
      id = "s-1",
      name = "新对话",
      createdAt = 100L,
      updatedAt = 200L,
      hasUnread = false,
      sessionKind = Some("temp")
    )
    val encoded = tempMeta.asJson
    val decoded = encoded.as[SessionMeta]
    assertEquals(decoded.map(_.sessionKind), Right(Some("temp")))

    val legacyJson = io.circe.Json.obj(
      "id" -> "s-0".asJson,
      "name" -> "Legacy".asJson,
      "createdAt" -> 10L.asJson,
      "updatedAt" -> 20L.asJson
    )
    assertEquals(legacyJson.as[SessionMeta].map(_.sessionKind), Right(None))
  }

  test("BotStore modelRef roundtrip, backward compatibility, and findBySessionId") {
    val dir = os.temp.dir()
    try
      val store = new BotStore(dir / "bots.json")
      val created = store
        .create(
          name = "Schedule Bot",
          intro = "Only schedules",
          modelRef = Some("Irical/schedule-fast")
        )
        .unsafeRunSync()
        .toOption
        .get

      assertEquals(created.modelRef, Some("Irical/schedule-fast"))
      assertEquals(store.findBySessionId(created.sessionId).unsafeRunSync().map(_.id), Some(created.id))
      assertEquals(store.findBySessionId("unknown-session").unsafeRunSync(), None)

      val cleared = store.update(created.id, modelRef = Some(None)).unsafeRunSync().toOption.get
      assertEquals(cleared.modelRef, None)

      val legacyBotJson = io.circe.Json.obj(
        "id" -> "bot-legacy".asJson,
        "name" -> "LegacyBot".asJson,
        "createdAt" -> 1L.asJson,
        "updatedAt" -> 2L.asJson
      )
      val decoded = legacyBotJson.as[BotRecord]
      assertEquals(decoded.map(_.modelRef), Right(None))
      assertEquals(decoded.map(_.sessionId), Right("bot-sess-bot-legacy"))
    finally os.remove.all(dir)
  }

  test("BotStore deleteChecked protects default bot and cleans up botDir") {
    val dir = os.temp.dir()
    try
      val store = new BotStore(dir / "bots" / "bots.json")
      val defaultBot = store.create(name = "Spider", isDefault = true).unsafeRunSync().toOption.get
      val customBot = store.create(name = "Helper").unsafeRunSync().toOption.get
      store.writeBotAvatar(customBot.id, Array[Byte](1, 2, 3)).unsafeRunSync()
      assert(os.exists(store.botDir(customBot.id)))

      assertEquals(store.deleteChecked(defaultBot.id).unsafeRunSync(), Left("default_protected"))
      assertEquals(store.delete(defaultBot.id).unsafeRunSync(), false)
      assertEquals(store.get(defaultBot.id).unsafeRunSync().map(_.id), Some(defaultBot.id))

      assertEquals(store.deleteChecked("missing-id").unsafeRunSync(), Left("not_found"))

      val deleted = store.deleteChecked(customBot.id).unsafeRunSync()
      assertEquals(deleted.map(_.id), Right(customBot.id))
      assert(!os.exists(store.botDir(customBot.id)))
      assertEquals(store.get(customBot.id).unsafeRunSync(), None)
    finally os.remove.all(dir)
  }

  test("BotStore list mtime cache refreshes on external file update or removal") {
    val dir = os.temp.dir()
    try
      val storeFile = dir / "bots" / "bots.json"
      val store = new BotStore(storeFile)
      val bot1 = store.create(name = "Alpha").unsafeRunSync().toOption.get
      assertEquals(store.list.unsafeRunSync().map(_.id), List(bot1.id))

      // External overwrite with bumped mtime must invalidate cache
      val prevMtime = os.mtime(storeFile)
      val bot2 = bot1.copy(id = "bot-external", name = "ExternalBot", sessionId = "bot-sess-bot-external")
      os.write.over(storeFile, io.circe.Json.obj("bots" -> List(bot1, bot2).asJson).spaces2)
      os.mtime.set(storeFile, prevMtime + 2000L)
      assertEquals(store.list.unsafeRunSync().map(_.id), List(bot1.id, bot2.id))

      // File removal must clear cache
      os.remove(storeFile)
      assertEquals(store.list.unsafeRunSync(), Nil)
    finally os.remove.all(dir)
  }
