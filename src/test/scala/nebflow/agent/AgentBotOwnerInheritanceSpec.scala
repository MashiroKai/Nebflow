package nebflow.agent

import cats.effect.{IO, Ref}
import munit.CatsEffectSuite
import nebflow.actor.{AgentKind, AgentRecord}
import nebflow.core.{AgentRuntimePort, BotAvatar, BotRecord, BotStore, SessionStore}
import nebflow.core.node.NodeRunner
import nebflow.gateway.WebSocketRoutes

import scala.concurrent.duration.*

class AgentBotOwnerInheritanceSpec extends CatsEffectSuite:

  override def munitIOTimeout: FiniteDuration = 60.seconds

  private def makePort(reg: Ref[IO, Map[String, AgentRecord]]): AgentRuntimePort =
    new AgentRuntimePort:
      def processingSessionIds: IO[List[String]] = IO.pure(Nil)
      def agentRegistry: Ref[IO, Map[String, AgentRecord]] = reg
      def actorSystem: nebflow.actor.ActorSystem = ???
      def agentActorBehavior(
        agentDef: nebflow.actor.AgentDef,
        wsSend: io.circe.Json => IO[Unit],
        depth: Int,
        parentRef: Option[nebflow.actor.ActorRef[nebflow.actor.AgentCommand]],
        sessionId: Option[String],
        sessionName: Option[String],
        initialMessages: List[nebflow.shared.Message],
        readTracker: Option[nebflow.shared.ReadTracker],
        fileHistory: Option[nebflow.shared.FileHistory],
        contextWindow: Int,
        projectRoot: Option[String],
        rulesMd: Option[String],
        agentsMd: Option[String],
        folderId: Option[String],
        safetyMode: String,
        gitBranch: Option[String],
        expectsMail: Boolean,
        rootSessionId: String,
        freezeExempt: Boolean,
        isFlowNode: Boolean,
        userFacingNode: Boolean,
        flowNodeId: Option[String],
        isDispatcher: Boolean,
        flowNodeRole: Option[String],
        projectName: Option[String],
        flowNodeName: Option[String],
        flowChainId: Option[String],
        sandboxEnabled: Boolean,
        sandboxRoot: Option[String],
        sessionCwd: Option[String],
        projectSession: Boolean,
        compactThresholdRatio: Option[Double],
        sessionDevice: Option[String],
        sessionDeviceWorkspace: Option[String],
        projectBinding: Option[nebflow.shared.project.ProjectBinding]
      ): nebflow.actor.Behavior[nebflow.actor.AgentCommand] = ???
      def contextWindow: Int = 0
      def dropboxService: Option[nebflow.core.DropboxServicePort[?]] = None
      def effectiveSafetyMode: IO[nebflow.core.SafetyMode] = ???
      def friendService: Option[nebflow.core.FriendServicePort] = None
      def healthMonitor: nebflow.core.ProviderHealthPort = ???
      def interactionHubRef: Ref[IO, Option[nebflow.actor.ActorRef[nebflow.actor.InteractionHubCommand]]] = ???
      def neblinkService: Option[nebflow.core.NeblinkServicePort] = None
      def pluginMcp: nebflow.core.plugin.PluginMcpManager = ???
      def scheduledTaskService: Option[nebflow.core.scheduler.ScheduledTaskService] = None
      def scheduledTaskStore: nebflow.core.scheduler.ScheduledTaskStore = ???
      def sessionStore: SessionStore = ???
      def spawnAgentActor(
        system: nebflow.actor.ActorSystem,
        p: NodeRunner.SpawnParams
      ): IO[nebflow.actor.ActorRef[nebflow.actor.AgentCommand]] = ???
      def spawnSupervisedAdapter(
        system: nebflow.actor.ActorSystem,
        params: NodeRunner.SpawnParams,
        childRef: nebflow.actor.ActorRef[nebflow.actor.AgentCommand],
        childName: String,
        description: String,
        agentName: String,
        subagentId: String,
        parentSessionId: String,
        initialPrompt: String,
        source: String,
        extraMetadata: io.circe.JsonObject,
        wsSend: Option[io.circe.Json => IO[Unit]]
      ): IO[nebflow.actor.ActorRef[nebflow.actor.AgentEvent]] = ???
      def subAgentTaskStore: nebflow.core.SubAgentTaskStorePort = ???

  private def withTempStores[A](fn: (SessionStore, BotStore) => IO[A]): IO[A] =
    IO.blocking(os.temp.dir(prefix = "agent-bot-owner-spec-")).flatMap { dir =>
      val sessions = new SessionStore(dir / "sessions", dir / "tasks")
      val bots = new BotStore(dir / "bots.json")
      fn(sessions, bots).guarantee(IO.blocking(os.remove.all(dir)).void)
    }

  test("custom bot (PsCube) -> Delegate -> Subagent -> 3rd-level Subagent inherits ownerBotId & serializes PsCube") {
    withTempStores { (sessionStore, botStore) =>
      val pscubeBot = BotRecord(
        id = "bot-pscube",
        name = "PsCube",
        avatar = BotAvatar(color = "#ec4899"),
        sessionId = "bot-sess-pscube",
        createdAt = 1000L,
        updatedAt = 1000L,
        isDefault = false
      )
      val spiderBot = BotRecord(
        id = "bot-default",
        name = "Spider",
        avatar = BotAvatar(color = "#3b82f6"),
        sessionId = "bot-sess-bot-default",
        createdAt = 1000L,
        updatedAt = 1000L,
        isDefault = true
      )
      val bots = List(spiderBot, pscubeBot)

      for
        created <- sessionStore.createSession(name = "PsCube", sessionKind = Some("bot"))
        _ <- sessionStore.promoteToBotSession(created.id, "bot-pscube", Some("PsCube"))
        pscubeSession = created.id
        reg <- Ref.of[IO, Map[String, AgentRecord]](Map.empty)
        port = makePort(reg)

        // 1) Root bot session
        rootOwner <- BotIdentityResolver.resolveBotIdForHierarchy(
          sessionId = pscubeSession,
          parentSessionId = "",
          rootSessionId = pscubeSession,
          registry = Map.empty,
          sessionStore = sessionStore,
          botStore = botStore,
          preloadedBots = Some(bots)
        )
        _ = assertEquals(rootOwner, Some("bot-pscube"))
        _ <- NodeRunner.registerAgent(
          port,
          id = pscubeSession,
          ref = null,
          kind = AgentKind.Root,
          rootSessionId = pscubeSession,
          ownerBotId = rootOwner
        )

        // 2) Level 1: Delegate spawned by PsCube
        _ <- NodeRunner.registerAgent(
          port,
          id = "delegate-nebflow-1",
          ref = null,
          kind = AgentKind.Delegate,
          rootSessionId = pscubeSession,
          parentSessionId = pscubeSession
        )

        // 3) Level 2: Subagent spawned by Delegate
        _ <- NodeRunner.registerAgent(
          port,
          id = "subagent-b56e70",
          ref = null,
          kind = AgentKind.Delegate,
          rootSessionId = pscubeSession,
          parentSessionId = "delegate-nebflow-1"
        )

        // 4) Level 3: Nested Subagent spawned by Level 2 Subagent
        _ <- NodeRunner.registerAgent(
          port,
          id = "subagent-nested-3",
          ref = null,
          kind = AgentKind.Delegate,
          rootSessionId = pscubeSession,
          parentSessionId = "subagent-b56e70"
        )

        snapshot <- reg.get
        _ = assertEquals(snapshot("delegate-nebflow-1").ownerBotId, Some("bot-pscube"))
        _ = assertEquals(snapshot("subagent-b56e70").ownerBotId, Some("bot-pscube"))
        _ = assertEquals(snapshot("subagent-nested-3").ownerBotId, Some("bot-pscube"))

        // Also verify API serialization emits ownerBotId=bot-pscube and ownerBotName=PsCube
        resolved3 <- BotIdentityResolver.resolveBotIdForHierarchy(
          sessionId = "subagent-nested-3",
          parentSessionId = "subagent-b56e70",
          rootSessionId = pscubeSession,
          registry = snapshot,
          sessionStore = sessionStore,
          botStore = botStore,
          preloadedBots = Some(bots)
        )
        _ = assertEquals(resolved3, Some("bot-pscube"))
        json3 = WebSocketRoutes.activeAgentEntryJson(
          snapshot("subagent-nested-3"),
          None,
          ownerBotId = resolved3,
          ownerBotName = resolved3.flatMap(id => bots.find(_.id == id).map(_.name))
        )
        _ = assertEquals(json3.hcursor.downField("ownerBotId").as[String].toOption, Some("bot-pscube"))
        _ = assertEquals(json3.hcursor.downField("ownerBotName").as[String].toOption, Some("PsCube"))
      yield ()
    }
  }

  test("ancestor walk resolves ownerBotId when intermediate records lack ownerBotId and guards against cycles") {
    withTempStores { (sessionStore, botStore) =>
      val pscubeSession = "bot-sess-pscube"
      val bots = List(
        BotRecord(
          id = "bot-default",
          name = "Spider",
          avatar = BotAvatar(),
          sessionId = "bot-sess-bot-default",
          createdAt = 1000L,
          updatedAt = 1000L,
          isDefault = true
        ),
        BotRecord(
          id = "bot-pscube",
          name = "PsCube",
          avatar = BotAvatar(),
          sessionId = pscubeSession,
          createdAt = 1000L,
          updatedAt = 1000L,
          isDefault = false
        )
      )
      val regWithMissingIntermediate = Map(
        "delegate-1" -> AgentRecord(
          sessionId = "delegate-1",
          ref = null,
          kind = AgentKind.Delegate,
          rootSessionId = "", // deliberately blank to force parentSessionId walk
          parentSessionId = pscubeSession,
          ownerBotId = None
        ),
        "subagent-2" -> AgentRecord(
          sessionId = "subagent-2",
          ref = null,
          kind = AgentKind.Delegate,
          rootSessionId = "",
          parentSessionId = "delegate-1",
          ownerBotId = None
        )
      )
      val cyclicReg = Map(
        "cyc-a" -> AgentRecord(
          sessionId = "cyc-a",
          ref = null,
          kind = AgentKind.Delegate,
          rootSessionId = "",
          parentSessionId = "cyc-b",
          ownerBotId = None
        ),
        "cyc-b" -> AgentRecord(
          sessionId = "cyc-b",
          ref = null,
          kind = AgentKind.Delegate,
          rootSessionId = "",
          parentSessionId = "cyc-a",
          ownerBotId = None
        )
      )
      for
        resolved <- BotIdentityResolver.resolveBotIdForHierarchy(
          sessionId = "subagent-2",
          parentSessionId = "delegate-1",
          rootSessionId = "",
          registry = regWithMissingIntermediate,
          sessionStore = sessionStore,
          botStore = botStore,
          preloadedBots = Some(bots)
        )
        _ = assertEquals(resolved, Some("bot-pscube"))

        // Cycle protection: terminates cleanly with None instead of infinite loop or Spider fallback
        cyclicResolved <- BotIdentityResolver.resolveBotIdForHierarchy(
          sessionId = "cyc-a",
          parentSessionId = "cyc-b",
          rootSessionId = "",
          registry = cyclicReg,
          sessionStore = sessionStore,
          botStore = botStore,
          preloadedBots = Some(bots)
        )
        _ = assertEquals(cyclicResolved, None)
      yield ()
    }
  }

  test("Spider (default bot) chain resolves to bot-default / Spider") {
    withTempStores { (sessionStore, botStore) =>
      val spiderSession = "bot-sess-bot-default"
      val bots = List(
        BotRecord(
          id = "bot-default",
          name = "Spider",
          avatar = BotAvatar(),
          sessionId = spiderSession,
          createdAt = 1000L,
          updatedAt = 1000L,
          isDefault = true
        ),
        BotRecord(
          id = "bot-pscube",
          name = "PsCube",
          avatar = BotAvatar(),
          sessionId = "bot-sess-pscube",
          createdAt = 1000L,
          updatedAt = 1000L,
          isDefault = false
        )
      )
      for
        reg <- Ref.of[IO, Map[String, AgentRecord]](Map.empty)
        port = makePort(reg)
        rootOwner <- BotIdentityResolver.resolveBotIdForHierarchy(
          sessionId = spiderSession,
          parentSessionId = "",
          rootSessionId = spiderSession,
          registry = Map.empty,
          sessionStore = sessionStore,
          botStore = botStore,
          preloadedBots = Some(bots)
        )
        _ = assertEquals(rootOwner, Some("bot-default"))
        _ <- NodeRunner.registerAgent(
          port,
          id = spiderSession,
          ref = null,
          kind = AgentKind.Root,
          rootSessionId = spiderSession,
          ownerBotId = rootOwner
        )
        _ <- NodeRunner.registerAgent(
          port,
          id = "delegate-spider-1",
          ref = null,
          kind = AgentKind.Delegate,
          rootSessionId = spiderSession,
          parentSessionId = spiderSession
        )
        _ <- NodeRunner.registerAgent(
          port,
          id = "subagent-spider-2",
          ref = null,
          kind = AgentKind.Delegate,
          rootSessionId = spiderSession,
          parentSessionId = "delegate-spider-1"
        )
        snap <- reg.get
        _ = assertEquals(snap("subagent-spider-2").ownerBotId, Some("bot-default"))
        json = WebSocketRoutes.activeAgentEntryJson(
          snap("subagent-spider-2"),
          None,
          ownerBotId = snap("subagent-spider-2").ownerBotId,
          ownerBotName = Some("Spider")
        )
        _ = assertEquals(json.hcursor.downField("ownerBotId").as[String].toOption, Some("bot-default"))
        _ = assertEquals(json.hcursor.downField("ownerBotName").as[String].toOption, Some("Spider"))
      yield ()
    }
  }
