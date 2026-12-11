package nebflow.core

import cats.effect.{IO, Ref}
import munit.CatsEffectSuite
import nebflow.actor.{AgentKind, AgentRecord, AgentStatus}
import nebflow.agent.SharedResources
import nebflow.core.ask.{AskBinding, AskGatewayServices, AskSessionRegistry}
import nebflow.shared.{PathUtil, SessionMeta}
import os.*

import java.nio.file.Files

class SafetyModeInheritanceSpec extends CatsEffectSuite:

  private var savedRoot: os.Path = null
  private var tmp: os.Path = null

  override def beforeEach(context: BeforeEach): Unit =
    savedRoot = PathUtil.dataRoot
    tmp = Path(Files.createTempDirectory("nb-safety-inherit"))
    PathUtil.setDataRoot(tmp)

  override def afterEach(context: AfterEach): Unit =
    PathUtil.setDataRoot(savedRoot)
    os.remove.all(tmp)

  private def writeGlobal(mode: String): Unit =
    os.write.over(tmp / nebflow.shared.Branding.configFileName, s"""{"safety": {"defaultMode": "$mode"}}""")

  private def makeResources(
    sessionStore: SessionStore,
    botStore: BotStore,
    agentRegistry: Ref[IO, Map[String, AgentRecord]],
    sessionSafetyOverrides: Ref[IO, Map[String, SafetyMode]]
  ): SharedResources =
    SharedResources(
      llm = null,
      dispatcher = null,
      sessionStore = sessionStore,
      projectRoot = tmp,
      thinkingConfigRef = null,
      rateLimiter = null,
      fileChangeTracker = null,
      contextWindow = 100_000,
      agentLibrary = null,
      taskStore = null,
      historyArchiver = null,
      fileLockManager = null,
      sessionModelOverrides = Ref.unsafe(Map.empty),
      sessionSafetyOverrides = sessionSafetyOverrides,
      botStore = botStore,
      providerRegistry = null,
      healthMonitor = null,
      actorSystem = null,
      voiceMutedRef = null,
      agentRegistry = agentRegistry
    )

  test("unconfigured global safety mode defaults to ConfirmEdits (never AutoAll)"):
    for mode <- GlobalSafety.defaultMode
    yield assertEquals(mode, SafetyMode.ConfirmEdits)

  test("3-tier inheritance: Global -> Bot -> Session override and clear restores Bot/Global"):
    writeGlobal("confirm-edits")
    val sessionStore = new SessionStore(tmp / "sessions", tmp / "tasks")
    val botStore = new BotStore(tmp / "bots" / "bots.json")
    for
      reg <- Ref.of[IO, Map[String, AgentRecord]](Map.empty)
      overrides <- Ref.of[IO, Map[String, SafetyMode]](Map.empty)
      res = makeResources(sessionStore, botStore, reg, overrides)
      botRes <- botStore.create(name = "SafeBot", safetyMode = Some("auto-edits"))
      bot = botRes.toOption.get
      botSess <- sessionStore.createSession(name = "SafeBot", sessionKind = Some("bot"))
      _ <- sessionStore.promoteToBotSession(botSess.id, bot.id, Some(bot.name))
      mainSess <- sessionStore.createSession(name = "Main")
      // 1. Main follows global (ConfirmEdits); Bot follows Bot default (AutoEdits)
      m0 <- res.effectiveSafetyModeFor(Some(mainSess.id))
      b0 <- res.effectiveSafetyModeFor(Some(botSess.id))
      _ = assertEquals(m0, SafetyMode.ConfirmEdits)
      _ = assertEquals(b0, SafetyMode.AutoEdits)
      // 2. Session override on Bot session to AutoAll; Main unaffected
      _ <- sessionStore.updateSessionSafetyMode(botSess.id, Some(SafetyMode.AutoAll))
      _ <- overrides.update(_ + (botSess.id -> SafetyMode.AutoAll))
      m1 <- res.effectiveSafetyModeFor(Some(mainSess.id))
      b1 <- res.effectiveSafetyModeFor(Some(botSess.id))
      _ = assertEquals(m1, SafetyMode.ConfirmEdits)
      _ = assertEquals(b1, SafetyMode.AutoAll)
      // 3. Clearing Bot session override restores Bot default (AutoEdits)
      _ <- sessionStore.updateSessionSafetyMode(botSess.id, None)
      _ <- overrides.update(_ - botSess.id)
      b2 <- res.effectiveSafetyModeFor(Some(botSess.id))
      _ = assertEquals(b2, SafetyMode.AutoEdits)
      // 4. Persisted SessionMeta round-trips safetyModeOverride
      _ <- sessionStore.updateSessionSafetyMode(mainSess.id, Some(SafetyMode.AutoEdits))
      reloaded <- sessionStore.getSessionMeta(mainSess.id)
    yield assertEquals(reloaded.flatMap(_.safetyModeOverride), Some("auto-edits"))

  test("Delegate and nested Subagent inherit Bot default or parent session override"):
    writeGlobal("confirm-edits")
    val sessionStore = new SessionStore(tmp / "sessions", tmp / "tasks")
    val botStore = new BotStore(tmp / "bots" / "bots.json")
    for
      reg <- Ref.of[IO, Map[String, AgentRecord]](Map.empty)
      overrides <- Ref.of[IO, Map[String, SafetyMode]](Map.empty)
      res = makeResources(sessionStore, botStore, reg, overrides)
      botRes <- botStore.create(name = "WorkerBot", safetyMode = Some("auto-edits"))
      bot = botRes.toOption.get
      botSess <- sessionStore.createSession(name = "WorkerBot", sessionKind = Some("bot"))
      _ <- sessionStore.promoteToBotSession(botSess.id, bot.id, Some(bot.name))
      delegateId = "delegate-kernel-11112222"
      subagentId = "delegate-subagent-33334444"
      orphanDelegateId = "delegate-kernel-55556666"
      _ <- reg.set(
        Map(
          delegateId -> AgentRecord(
            sessionId = delegateId,
            ref = null,
            kind = AgentKind.Delegate,
            rootSessionId = botSess.id,
            status = AgentStatus.Processing,
            parentSessionId = botSess.id,
            ownerBotId = Some(bot.id)
          ),
          subagentId -> AgentRecord(
            sessionId = subagentId,
            ref = null,
            kind = AgentKind.Delegate,
            rootSessionId = botSess.id,
            status = AgentStatus.Processing,
            parentSessionId = delegateId,
            ownerBotId = Some(bot.id)
          ),
          orphanDelegateId -> AgentRecord(
            sessionId = orphanDelegateId,
            ref = null,
            kind = AgentKind.Delegate,
            rootSessionId = botSess.id,
            status = AgentStatus.Idle,
            parentSessionId = "",
            ownerBotId = Some(bot.id)
          )
        )
      )
      // Inherits Bot default (AutoEdits) across Delegate -> Subagent and ownerBotId fallback
      d0 <- res.effectiveSafetyModeFor(Some(delegateId))
      s0 <- res.effectiveSafetyModeFor(Some(subagentId))
      o0 <- res.effectiveSafetyModeFor(Some(orphanDelegateId))
      _ = assertEquals(d0, SafetyMode.AutoEdits)
      _ = assertEquals(s0, SafetyMode.AutoEdits)
      _ = assertEquals(o0, SafetyMode.AutoEdits)
      // Parent session override (ConfirmEdits) propagates to Delegate & nested Subagent
      _ <- overrides.update(_ + (botSess.id -> SafetyMode.ConfirmEdits))
      d1 <- res.effectiveSafetyModeFor(Some(delegateId))
      s1 <- res.effectiveSafetyModeFor(Some(subagentId))
      _ = assertEquals(d1, SafetyMode.ConfirmEdits)
      _ = assertEquals(s1, SafetyMode.ConfirmEdits)
    yield ()

  test("overlaySessionList resolves per-session effective safetyMode"):
    writeGlobal("confirm-edits")
    val sessionStore = new SessionStore(tmp / "sessions", tmp / "tasks")
    val botStore = new BotStore(tmp / "bots" / "bots.json")
    for
      reg <- Ref.of[IO, Map[String, AgentRecord]](Map.empty)
      overrides <- Ref.of[IO, Map[String, SafetyMode]](Map.empty)
      res = makeResources(sessionStore, botStore, reg, overrides)
      botRes <- botStore.create(name = "OverlayBot", safetyMode = Some("auto-edits"))
      bot = botRes.toOption.get
      botSess <- sessionStore.createSession(name = "OverlayBot", sessionKind = Some("bot"))
      _ <- sessionStore.promoteToBotSession(botSess.id, bot.id, Some(bot.name))
      mainSess <- sessionStore.createSession(name = "Main")
      _ <- overrides.update(_ + (mainSess.id -> SafetyMode.AutoAll))
      all <- sessionStore.listSessions
      json <- res.overlaySessionList(all)
      byId = json.asArray
        .getOrElse(Vector.empty)
        .flatMap { item =>
          for
            id <- item.hcursor.downField("id").as[String].toOption
            sm <- item.hcursor.downField("safetyMode").as[String].toOption
          yield id -> sm
        }
        .toMap
    yield
      assertEquals(byId.get(mainSess.id), Some("auto-all"))
      assertEquals(byId.get(botSess.id), Some("auto-edits"))

end SafetyModeInheritanceSpec
