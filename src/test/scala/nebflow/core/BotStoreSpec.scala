package nebflow.core

import cats.effect.unsafe.implicits.global
import io.circe.syntax.*
import munit.FunSuite
import nebflow.shared.SessionMeta

class BotStoreSpec extends FunSuite:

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
