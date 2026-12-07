package nebflow.agent

import cats.effect.IO
import munit.CatsEffectSuite
import nebflow.core.{BotStore, SessionStore}
import nebflow.shared.{AgentModelConfig, PathUtil}

class BotModelIsolationSpec extends CatsEffectSuite:

  private def withTempDataRoot[A](f: os.Path => IO[A]): IO[A] =
    val original = PathUtil.dataRoot
    val tmp = os.temp.dir(prefix = "nb-bot-model-iso-")
    PathUtil.setDataRoot(tmp)
    f(tmp).guarantee(IO(PathUtil.setDataRoot(original)) *> IO(os.remove.all(tmp)))

  test("Two bots keep independent modelRef configs, do not cross-talk on update, and survive clearAllSessionModels") {
    withTempDataRoot { root =>
      val botStore = new BotStore(root / "bots.json")
      val sessionStore = new SessionStore(root / "sessions", root / "tasks")
      val globalDefault = Some(AgentModelConfig(preferred = Some("Global/default"), fallbacks = List("Global/fb")))
      for
        botARes <- botStore.create(name = "Bot A", modelRef = Some("provA/model-x"))
        botBRes <- botStore.create(name = "Bot B", modelRef = Some("provB/model-y"))
        botA = botARes.toOption.get
        botB = botBRes.toOption.get

        _ <- sessionStore.getOrCreateSession(botA.sessionId, botA.name, sessionKind = Some("bot"))
        _ <- sessionStore.promoteToBotSession(botA.sessionId, botA.id)
        _ <- sessionStore.getOrCreateSession(botB.sessionId, botB.name, sessionKind = Some("bot"))
        _ <- sessionStore.promoteToBotSession(botB.sessionId, botB.id)

        // Temp session remains isolated from both bots
        _ <- sessionStore.getOrCreateSession("temp-sess-1", "Temp", sessionKind = Some("temp"))
        _ <- sessionStore.updateSessionModel("temp-sess-1", Some("provTemp/model-t"))

        resolvedA1 <- BotIdentityResolver.resolveForSession(Some(botA.sessionId), sessionStore, botStore)
        resolvedB1 <- BotIdentityResolver.resolveForSession(Some(botB.sessionId), sessionStore, botStore)
        resolvedTemp <- BotIdentityResolver.resolveForSession(Some("temp-sess-1"), sessionStore, botStore)

        _ = assertEquals(resolvedA1.flatMap(_.modelRef), Some("provA/model-x"))
        _ = assertEquals(resolvedB1.flatMap(_.modelRef), Some("provB/model-y"))
        _ = assertEquals(resolvedTemp, None)
        _ = assertEquals(
          BotIdentityResolver.resolveBotModel(resolvedA1.get, globalDefault),
          Some(AgentModelConfig(preferred = Some("provA/model-x")))
        )
        _ = assertEquals(
          BotIdentityResolver.resolveBotModel(resolvedB1.get, globalDefault),
          Some(AgentModelConfig(preferred = Some("provB/model-y")))
        )

        // Simulate restart: clearAllSessionModels wipes SessionMeta.modelRef, but BotStore retains Bot A & Bot B
        _ <- sessionStore.updateSessionModel(botA.sessionId, Some("provA/model-x"))
        _ <- sessionStore.updateSessionModel(botB.sessionId, Some("provB/model-y"))
        _ <- sessionStore.clearAllSessionModels()

        metaAAfterRestart <- sessionStore.getSessionMeta(botA.sessionId)
        metaBAfterRestart <- sessionStore.getSessionMeta(botB.sessionId)
        _ = assertEquals(metaAAfterRestart.flatMap(_.modelRef), None)
        _ = assertEquals(metaBAfterRestart.flatMap(_.modelRef), None)

        // Reload BotStore from disk to verify persistence across restart
        reloadedBotStore = new BotStore(root / "bots.json")
        resolvedA2 <- BotIdentityResolver.resolveForSession(Some(botA.sessionId), sessionStore, reloadedBotStore)
        resolvedB2 <- BotIdentityResolver.resolveForSession(Some(botB.sessionId), sessionStore, reloadedBotStore)
        _ = assertEquals(resolvedA2.flatMap(_.modelRef), Some("provA/model-x"))
        _ = assertEquals(resolvedB2.flatMap(_.modelRef), Some("provB/model-y"))

        // Updating Bot A to follow global default (None) does not affect Bot B
        _ <- reloadedBotStore.update(botA.id, modelRef = Some(None))
        resolvedA3 <- BotIdentityResolver.resolveForSession(Some(botA.sessionId), sessionStore, reloadedBotStore)
        resolvedB3 <- BotIdentityResolver.resolveForSession(Some(botB.sessionId), sessionStore, reloadedBotStore)
        _ = assertEquals(resolvedA3.flatMap(_.modelRef), None)
        _ = assertEquals(BotIdentityResolver.resolveBotModel(resolvedA3.get, globalDefault), globalDefault)
        _ = assertEquals(resolvedB3.flatMap(_.modelRef), Some("provB/model-y"))
      yield ()
    }
  }
