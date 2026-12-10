package nebflow.core

import munit.FunSuite
import nebflow.core.eventtask.{EventTask, EventTaskKind, EventTriggerSpec}
import nebflow.core.scheduler.ScheduledTask

class BotTaskIsolationSpec extends FunSuite:

  private val defaultBot = BotRecord(
    id = "bot-default",
    name = "Stand",
    sessionId = "main-legacy-sess",
    createdAt = 1L,
    updatedAt = 1L,
    isDefault = true
  )

  private val botA = BotRecord(
    id = "bot-a",
    name = "Bot A",
    sessionId = "bot-sess-bot-a",
    createdAt = 2L,
    updatedAt = 2L
  )

  private val botB = BotRecord(
    id = "bot-b",
    name = "Bot B",
    sessionId = "",
    createdAt = 3L,
    updatedAt = 3L
  )

  private val bots = List(defaultBot, botA, botB)

  test("resolveBotId prefers explicit botId and falls back to matching bot sessionId") {
    assertEquals(BotTaskIsolation.resolveBotId(Some(" bot-a "), "main-legacy-sess", bots), Some("bot-a"))
    assertEquals(BotTaskIsolation.resolveBotId(None, "bot-sess-bot-a", bots), Some("bot-a"))
    assertEquals(BotTaskIsolation.resolveBotId(None, "bot-sess-bot-b", bots), Some("bot-b"))
    assertEquals(BotTaskIsolation.resolveBotId(None, "main-legacy-sess", bots), Some("bot-default"))
    assertEquals(BotTaskIsolation.resolveBotId(None, "unknown-sess", bots), None)
  }

  test("matchesScope isolates bot tasks and assigns legacy unattributed tasks to bot-default") {
    assert(BotTaskIsolation.matchesScope(Some("bot-a"), "bot-sess-bot-a", Some("bot-a"), Some("bot-sess-bot-a"), bots))
    assert(!BotTaskIsolation.matchesScope(Some("bot-a"), "bot-sess-bot-a", Some("bot-b"), Some("bot-sess-bot-b"), bots))
    assert(
      !BotTaskIsolation.matchesScope(
        Some("bot-a"),
        "bot-sess-bot-a",
        Some("bot-default"),
        Some("main-legacy-sess"),
        bots
      )
    )

    // Legacy task with no botId and legacy session defaults to bot-default, never leaks to bot-a/bot-b
    assert(BotTaskIsolation.matchesScope(None, "legacy-root", Some("bot-default"), Some("main-legacy-sess"), bots))
    assert(!BotTaskIsolation.matchesScope(None, "legacy-root", Some("bot-a"), Some("bot-sess-bot-a"), bots))
    assert(!BotTaskIsolation.matchesScope(None, "legacy-root", Some("bot-b"), Some("bot-sess-bot-b"), bots))

    // Task created on bot-b's session without explicit botId is still scoped to bot-b only
    assert(BotTaskIsolation.matchesScope(None, "bot-sess-bot-b", None, Some("bot-sess-bot-b"), bots))
    assert(!BotTaskIsolation.matchesScope(None, "bot-sess-bot-b", Some("bot-default"), Some("main-legacy-sess"), bots))
  }

  test("EventTask and ScheduledTask codecs remain backward-compatible without botId") {
    val et = EventTask.create(
      title = "Check CI",
      content = "Check CI",
      targetSessionId = "bot-sess-bot-a",
      kind = EventTaskKind.Scheduled,
      triggerSpec = EventTriggerSpec.Scheduled(1700000000000L, None),
      botId = Some("bot-a")
    )
    val etJson = io.circe.syntax.EncoderOps(et).asJson
    val etNoBot = etJson.mapObject(_.remove("botId"))
    val decodedEt = etNoBot.as[EventTask].toTry.get
    assertEquals(decodedEt.botId, None)
    assertEquals(etJson.as[EventTask].toTry.get.botId, Some("bot-a"))

    val st = ScheduledTask.create("bot-sess-bot-b", "Ping", 1700000000000L).copy(botId = Some("bot-b"))
    val stJson = io.circe.syntax.EncoderOps(st).asJson
    val stNoBot = stJson.mapObject(_.remove("botId"))
    assertEquals(stNoBot.as[ScheduledTask].toTry.get.botId, None)
    assertEquals(stJson.as[ScheduledTask].toTry.get.botId, Some("bot-b"))
  }
