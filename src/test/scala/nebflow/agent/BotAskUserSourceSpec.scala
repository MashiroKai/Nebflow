package nebflow.agent

import cats.effect.IO
import munit.CatsEffectSuite
import nebflow.core.{BotRecord, BotStore, SessionStore}

import java.nio.file.Files
import scala.jdk.CollectionConverters.*

class BotAskUserSourceSpec extends CatsEffectSuite:

  private def withStores(test: (SessionStore, BotStore) => IO[Unit]): IO[Unit] =
    val tmp = Files.createTempDirectory("nebflow-bot-asksource-test")
    val sessionsDir = os.Path(tmp.resolve("sessions"))
    val tasksDir = os.Path(tmp.resolve("tasks"))
    val botStore = BotStore(os.Path(tmp.resolve("bots").resolve("bots.json")))
    val sessionStore = SessionStore(sessionsDir, tasksDir)
    val run = for
      _ <- sessionStore.load
      _ <- test(sessionStore, botStore)
    yield ()
    run.guarantee(IO.blocking {
      if Files.exists(tmp) then
        Files.walk(tmp).sorted(java.util.Comparator.reverseOrder()).iterator().asScala.foreach(Files.deleteIfExists)
    })

  test("custom Bot session resolves to its configured Bot name instead of Nebula") {
    withStores { (sessionStore, botStore) =>
      for
        botEither <- botStore.create(name = "PhysicsBot")
        bot = botEither.toOption.get
        _ <- sessionStore.getOrCreateSession(bot.sessionId, bot.name, sessionKind = Some("bot"))
        resolved <- BotIdentityResolver.resolveAskSourceAgent(Some(bot.sessionId), "Nebula", sessionStore, botStore)
      yield assertEquals(resolved, "PhysicsBot")
    }
  }

  test("renamed bot-default resolves to its customized display name (e.g. Mashiro)") {
    withStores { (sessionStore, botStore) =>
      val defaultBot = BotRecord(
        id = "bot-default",
        name = "Mashiro",
        sessionId = "bot-sess-bot-default",
        createdAt = 1000L,
        updatedAt = 1000L,
        isDefault = true
      )
      for
        _ <- botStore.upsertDefaultBot(defaultBot)
        _ <- sessionStore.getOrCreateSession(defaultBot.sessionId, defaultBot.name, sessionKind = Some("bot"))
        resolved <- BotIdentityResolver.resolveAskSourceAgent(
          Some(defaultBot.sessionId),
          "Nebula",
          sessionStore,
          botStore
        )
      yield assertEquals(resolved, "Mashiro")
    }
  }

  test("bot-default with blank name falls back to fallbackAgentName") {
    withStores { (sessionStore, botStore) =>
      val defaultBot = BotRecord(
        id = "bot-default",
        name = "   ",
        sessionId = "bot-sess-bot-default",
        createdAt = 1000L,
        updatedAt = 1000L,
        isDefault = true
      )
      for
        _ <- botStore.upsertDefaultBot(defaultBot)
        _ <- sessionStore.getOrCreateSession(defaultBot.sessionId, "Stand", sessionKind = Some("bot"))
        resolved <- BotIdentityResolver.resolveAskSourceAgent(
          Some(defaultBot.sessionId),
          "Nebula",
          sessionStore,
          botStore
        )
      yield assertEquals(resolved, "Nebula")
    }
  }

  test("non-bot session preserves fallbackAgentName") {
    withStores { (sessionStore, botStore) =>
      for
        _ <- sessionStore.createSession("delegate-1", Nil)
        resolved <- BotIdentityResolver.resolveAskSourceAgent(Some("delegate-1"), "Nebula", sessionStore, botStore)
      yield assertEquals(resolved, "Nebula")
    }
  }
