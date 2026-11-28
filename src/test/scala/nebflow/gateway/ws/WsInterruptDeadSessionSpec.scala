package nebflow.gateway.ws

import cats.effect.std.Dispatcher
import cats.effect.{IO, Ref}
import cats.syntax.all.*
import io.circe.Json
import munit.CatsEffectSuite
import nebflow.actor.*
import nebflow.agent.{AgentLibrary, SharedResources, SubAgentTaskStore}
import nebflow.core.compact.HistoryArchiver
import nebflow.core.task.FileTaskStore
import nebflow.core.tools.FileLockManager
import nebflow.core.{FileChangeTracker, RateLimiter, SessionStore}
import nebflow.gateway.{ExplorerWatchSession, WsDispatchCtx, WsSessionChatHandlers}
import nebflow.llm.{ModelCandidate, ProviderHealthMonitor}
import nebflow.service.ConfigService
import nebflow.shared.{NebflowLogger, SubAgentTask, ThinkingConfig}

import scala.concurrent.duration.*

/**
 * Task #3264: UI/WS Stop (`interrupt`) and panel `cancelAgent` on dead/orphan sessions.
 */
class WsInterruptDeadSessionSpec extends CatsEffectSuite:

  override def munitIOTimeout: FiniteDuration = 30.seconds

  private def mkResources(system: ActorSystem, tmp: os.Path): IO[SharedResources] =
    for
      dispatcher <- Dispatcher.parallel[IO].allocated.map(_._1)
      rateLimiter <- RateLimiter.create()
      tracker <- FileChangeTracker.create(tmp.toString)
      fileLocks <- FileLockManager.create
      thinkingRef <- Ref.of[IO, ThinkingConfig](ThinkingConfig())
      modelOverrides <- Ref.of[IO, Map[String, ModelCandidate]](Map.empty)
      voiceMuted <- Ref.of[IO, Boolean](false)
    yield SharedResources(
      llm = null,
      dispatcher = dispatcher,
      sessionStore = SessionStore(tmp / "sessions", tmp / "tasks"),
      projectRoot = tmp,
      thinkingConfigRef = thinkingRef,
      rateLimiter = rateLimiter,
      fileChangeTracker = tracker,
      contextWindow = 100_000,
      agentLibrary = new AgentLibrary(tmp / "agents"),
      taskStore = FileTaskStore,
      historyArchiver = HistoryArchiver.fileSystem(tmp / "archives"),
      fileLockManager = fileLocks,
      sessionModelOverrides = modelOverrides,
      providerRegistry = null,
      healthMonitor = ProviderHealthMonitor(null),
      actorSystem = system,
      subAgentTaskStore = new SubAgentTaskStore(tmp / "subagent-tasks"),
      voiceMutedRef = voiceMuted
    )

  private def chatCtx(resources: SharedResources): WsDispatchCtx =
    WsDispatchCtx(
      logger = NebflowLogger.forName("ws-interrupt-dead-spec"),
      sessionService = null,
      agentService = null,
      configService = ConfigService,
      configRef = null,
      sessionStore = resources.sessionStore,
      sharedResources = resources,
      mcpManager = null,
      sttServiceRef = null,
      textSearch = null,
      sessionTextBuffers = null,
      sessionThinkingBuffers = null,
      sessionTurnStarts = null,
      replayPendingAsksImpl = null,
      listAllPendingAsksImpl = null,
      applyPermissionUpgradeImpl = null,
      persistGlobalSafetyModeImpl = null,
      removeRootAgentImpl = null,
      stopChildDelegateActorsImpl = null,
      forwardInteractionAnswerImpl = null,
      isRootScopeSessionImpl = null,
      compactThresholdInfoImpl = null,
      ensureAgentImpl = null,
      maybeSessionKickImpl = null,
      broadcastServerConfigImpl = null,
      persistThinkingConfigImpl = null,
      persistWorkScheduleImpl = null,
      persistMcpServerEnabledImpl = null,
      broadcastMcpServersUpdateImpl = null,
      sendAgentSessionListImpl = null,
      sendAgentSessionListByNameImpl = null,
      sendMemoryStatusImpl = null,
      sendToolsListImpl = null,
      expandTildeImpl = null,
      wsBrowseEventImpl = null,
      browseResultFrameImpl = null,
      browseErrorFrameImpl = null,
      browseEntryCapImpl = 0,
      resolveExplorerBaseRootImpl = null,
      admitWorkOrRefuseImpl = null,
      handleUserTextImpl = null,
      deviceProvenanceImpl = null,
      skipCurrentFreezeWindowImpl = null,
      executeAskImpl = null,
      executeSkillImpl = null,
      resolveRootSessionIdImpl = null,
      projectCreateBroadcastImpl = null
    )

  test("WS interrupt on dead Processing session prunes stale registry row and emits Interrupted") {
    val system = ActorSystem("ws-int-dead")
    def idleLoop: Behavior[AgentCommand] = Behaviors.receiveMessage(_ => IO.pure(idleLoop))
    for
      tmp <- IO(os.temp.dir(prefix = "ws-int-"))
      resources <- mkResources(system, tmp)
      deadRef <- system.spawn(idleLoop, "delegate-dead-ws")
      _ <- system.stop(deadRef)
      _ <- resources.agentRegistry.set(
        Map(
          "delegate-dead-ws" -> AgentRecord(
            sessionId = "delegate-dead-ws",
            ref = deadRef,
            kind = AgentKind.Delegate,
            rootSessionId = "root-ws",
            status = AgentStatus.Processing
          )
        )
      )
      frames <- Ref.of[IO, List[Json]](Nil)
      wsSend = (j: Json) => frames.update(_ :+ j)
      watch = new ExplorerWatchSession(wsSend, NebflowLogger.forName("ws-test"), live = false)
      handler = WsSessionChatHandlers.handlers("interrupt")
      _ <- handler(chatCtx(resources), """{"type":"interrupt","sessionId":"delegate-dead-ws"}""", wsSend, watch)
      regAfter <- resources.agentRegistry.get
      sent <- frames.get
    yield
      assert(!regAfter.contains("delegate-dead-ws"), s"stale registry row must be removed: $regAfter")
      assert(
        sent.exists(j => j.hcursor.downField("type").as[String].toOption.contains("interrupted")),
        s"UI must receive interrupted frame: $sent"
      )
  }

  test("WS cancelAgent on orphan task settles task row and replies ok=true") {
    val system = ActorSystem("ws-cancel-orphan")
    for
      tmp <- IO(os.temp.dir(prefix = "ws-can-"))
      resources <- mkResources(system, tmp)
      _ <- resources.subAgentTaskStore.saveTasks(
        "root-ws",
        List(
          SubAgentTask(
            taskId = "delegate-orphan-ws",
            parentSessionId = "root-ws",
            agentName = "nebflow",
            prompt = "work",
            description = "orphan",
            status = "running",
            retryCount = 0,
            spawnedAt = System.currentTimeMillis(),
            completedAt = None,
            lastError = None,
            source = "delegate"
          )
        )
      )
      frames <- Ref.of[IO, List[Json]](Nil)
      wsSend = (j: Json) => frames.update(_ :+ j)
      watch = new ExplorerWatchSession(wsSend, NebflowLogger.forName("ws-test"), live = false)
      handler = WsSessionChatHandlers.handlers("cancelAgent")
      _ <- handler(chatCtx(resources), """{"type":"cancelAgent","sessionId":"delegate-orphan-ws"}""", wsSend, watch)
      taskAfter <- resources.subAgentTaskStore.findByTaskId("delegate-orphan-ws")
      sent <- frames.get
    yield
      assertEquals(taskAfter.map(_.status), Some("cancelled"))
      assert(
        sent.exists(j =>
          j.hcursor.downField("type").as[String].toOption.contains("cancelAgentResult") &&
            j.hcursor.downField("ok").as[Boolean].toOption.contains(true)
        ),
        s"cancelAgent must reply ok=true: $sent"
      )
  }
