package nebflow.core

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import io.circe.Json
import io.circe.syntax.*
import munit.FunSuite
import nebflow.actor.{AgentKind, AgentRecord}
import nebflow.agent.BotIdentityResolver
import nebflow.core.ask.{AskBinding, AskSessionRegistry}
import nebflow.llm.{CacheGovernanceConfig, KeepWarmMode}
import nebflow.shared.{AgentModelConfig, ThinkingConfig, ThinkingEffort}

import java.nio.file.Files

class BotSubagentModelSpec extends FunSuite:

  test("BotRecord backward-compatible decode without subagentModelRef and round-trip with subagentModelRef") {
    val legacyJson = Json.obj(
      "id" -> "bot-1".asJson,
      "name" -> "Helper".asJson,
      "modelRef" -> "p1/m1".asJson,
      "createdAt" -> 100L.asJson
    )
    val decodedLegacy = legacyJson.as[BotRecord].toOption.get
    assertEquals(decodedLegacy.modelRef, Some("p1/m1"))
    assertEquals(decodedLegacy.subagentModelRef, None)

    val withSub = decodedLegacy.copy(subagentModelRef = Some("p2/sub-m"))
    val roundTripped = withSub.asJson.as[BotRecord].toOption.get
    assertEquals(roundTripped.subagentModelRef, Some("p2/sub-m"))
  }

  test("BotIdentityResolver.resolveBotSubagentModel overrides global fallback when set, and falls back when None") {
    val globalSub = Some(AgentModelConfig(preferred = Some("p1/global-sub")))
    val botWithSub = BotRecord(
      id = "bot-a",
      name = "BotA",
      modelRef = Some("p1/bot-main"),
      subagentModelRef = Some("p2/bot-sub"),
      createdAt = 1L,
      updatedAt = 1L
    )
    val botWithoutSub = botWithSub.copy(subagentModelRef = None)

    assertEquals(
      BotIdentityResolver.resolveBotSubagentModel(botWithSub, globalSub),
      Some(AgentModelConfig(preferred = Some("p2/bot-sub")))
    )
    assertEquals(
      BotIdentityResolver.resolveBotSubagentModel(botWithoutSub, globalSub),
      globalSub
    )
  }

  test("BotIdentityResolver.resolveOwnerBotForSubagent resolves owner Bot from AgentRecord.ownerBotId") {
    val tmpDir = os.Path(Files.createTempDirectory("bot-sub-spec"))
    try
      val botStore = new BotStore(tmpDir / "bots.json")
      val sessionStore = new SessionStore(tmpDir / "sessions", tmpDir / "tasks")
      val created = botStore
        .create(
          name = "WorkerBot",
          modelRef = Some("p1/main-m"),
          subagentModelRef = Some("p2/sub-m")
        )
        .unsafeRunSync()
        .toOption
        .get

      val res = (for
        reg <- cats.effect.Ref.of[IO, Map[String, AgentRecord]](
          Map(
            "delegate-nebflow-12345678" -> AgentRecord(
              sessionId = "delegate-nebflow-12345678",
              ref = null,
              kind = AgentKind.Delegate,
              rootSessionId = created.sessionId,
              parentSessionId = created.sessionId,
              ownerBotId = Some(created.id)
            ),
            "subagent-abcdef12" -> AgentRecord(
              sessionId = "subagent-abcdef12",
              ref = null,
              kind = AgentKind.Delegate,
              rootSessionId = created.sessionId,
              parentSessionId = created.sessionId,
              ownerBotId = Some(created.id)
            )
          )
        )
        fromDelegate <- BotIdentityResolver.resolveOwnerBotForSubagent(
          Some("delegate-nebflow-12345678"),
          reg,
          sessionStore,
          botStore
        )
        fromSubagent <- BotIdentityResolver.resolveOwnerBotForSubagent(
          Some("subagent-abcdef12"),
          reg,
          sessionStore,
          botStore
        )
        fromMain <- BotIdentityResolver.resolveOwnerBotForSubagent(
          Some(created.sessionId),
          reg,
          sessionStore,
          botStore
        )
      yield (fromDelegate, fromSubagent, fromMain)).unsafeRunSync()

      assertEquals(res._1.map(_.id), Some(created.id))
      assertEquals(res._1.flatMap(_.subagentModelRef), Some("p2/sub-m"))
      assertEquals(res._2.map(_.id), Some(created.id))
      assertEquals(res._3, None)
    finally os.remove.all(tmpDir)
  }

  test("AskSessionRegistry persists and reloads modelRef and thinking, and tolerates legacy index.json") {
    val tmpDir = os.Path(Files.createTempDirectory("ask-persist-spec"))
    try
      val indexFile = tmpDir / "ask-index.json"
      val reg1 = new AskSessionRegistry(indexFile)
      val filePath = (tmpDir / "doc.md").toString
      val binding = reg1.bind(filePath, "doc.md").unsafeRunSync()
      val tc = ThinkingConfig(enabled = true, budgetTokens = 8192, effort = Some(ThinkingEffort.Medium))
      reg1.updateSessionModel(binding.id, Some("p1/ask-m")).unsafeRunSync()
      reg1.updateSessionThinking(binding.id, Some(tc)).unsafeRunSync()

      val reg2 = new AskSessionRegistry(indexFile)
      val reloaded = reg2.byId(binding.id).unsafeRunSync().get
      assertEquals(reloaded.modelRef, Some("p1/ask-m"))
      assertEquals(reloaded.thinking, Some(tc))
    finally os.remove.all(tmpDir)
  }

  test("ModelRoles maps subagent- to subagent and temp- to the bot-default slot") {
    assertEquals(ModelRoles.slotOfSessionId(Some("subagent-1234abcd")), Some("subagent"))
    assertEquals(ModelRoles.slotOfSessionId(Some("temp-1234abcd")), Some(ModelRoles.BotDefaultSlot))
  }

  test("CacheGovernanceConfig defaults keepWarm.mode to Off and tolerates legacy cacheGovernance JSON") {
    val defaultCfg = CacheGovernanceConfig.load(None)
    assertEquals(defaultCfg.keepWarm.mode, KeepWarmMode.Off)

    val legacyJson = Json.obj(
      "keepWarm" -> Json.obj("mode" -> "shadow".asJson, "tickMs" -> 15000.asJson),
      "unknownLegacyField" -> "kept".asJson
    )
    val loaded = CacheGovernanceConfig.load(Some(legacyJson))
    assertEquals(loaded.keepWarm.mode, KeepWarmMode.Shadow)
  }
