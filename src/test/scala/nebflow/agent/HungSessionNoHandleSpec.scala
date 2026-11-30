package nebflow.agent

import cats.effect.std.Dispatcher
import cats.effect.{IO, Ref}
import cats.syntax.all.*
import munit.CatsEffectSuite
import nebflow.actor.*
import nebflow.core.compact.HistoryArchiver
import nebflow.core.delegate.{DelegateLiveness, DelegateRegistry}
import nebflow.core.processor.{TaskStuckWatcher, WatchdogEventLog}
import nebflow.core.task.FileTaskStore
import nebflow.core.tools.{AgentControlTool, FileLockManager, ToolContext}
import nebflow.core.{FileChangeTracker, RateLimiter, SessionStore}
import nebflow.gateway.WsHub
import nebflow.llm.{ModelCandidate, ProviderHealthMonitor}
import nebflow.shared.{
  LlmHandle,
  LlmRequest,
  LlmResponse,
  Message,
  MessageRole,
  PathUtil,
  StreamChunk,
  SubAgentTask,
  ThinkingConfig
}

import scala.concurrent.duration.*

/**
 * Task #3264: Hung session with no live actor / abortable handle.
 *
 * Verifies that when a session/task is still marked Processing / running
 * while its underlying actor and/or supervisor handle is dead or missing:
 *  - TaskStuckWatcher.scan settles it immediately without spinning
 *  - AgentControl cancel settles it directly without waiting or leaking parent barrier
 *  - AgentControl cancel on an orphan task (no registry row) settles the task row
 *  - AgentControl restart revives a dead Delegate from its transcript checkpoint
 *  - Negative controls: live sessions within threshold, already-terminal orphans,
 *    and cancel-tombstoned sessions are respected.
 */
class HungSessionNoHandleSpec extends CatsEffectSuite:

  override def munitIOTimeout: FiniteDuration = 30.seconds

  private val originalRoot = PathUtil.dataRoot
  private val watchdogLogTmp = os.temp.dir(prefix = "hung-no-handle-watchdog")

  override def beforeAll(): Unit =
    WatchdogEventLog.setLogDirForTest(watchdogLogTmp.toNIO)
    nebflow.core.LlmLogWriter.setEnabled(false)

  override def afterAll(): Unit =
    WatchdogEventLog.resetLogDirForTest()
    PathUtil.setDataRoot(originalRoot)
    nebflow.core.LlmLogWriter.setEnabled(true)

  private val hangLlm = new LlmHandle[IO]:
    def send(req: LlmRequest): IO[LlmResponse] = IO.raiseError(new RuntimeException("not expected"))
    def sendStream(req: LlmRequest, onAttempt: Option[nebflow.shared.FallbackAttempt => IO[Unit]] = None) =
      fs2.Stream.never[IO]

  private def mkRecordingCmd(record: Ref[IO, List[AgentCommand]]): Behavior[AgentCommand] =
    def loop: Behavior[AgentCommand] =
      Behaviors.receiveMessage(cmd => record.update(_ :+ cmd).as(loop))
    loop

  private def mkRecordingEvt(record: Ref[IO, List[AgentEvent]]): Behavior[AgentEvent] =
    def loop: Behavior[AgentEvent] =
      Behaviors.receiveMessage(evt => record.update(_ :+ evt).as(loop))
    loop

  private def mkResources(system: ActorSystem, tmp: os.Path): IO[SharedResources] =
    for
      _ <- IO(PathUtil.setDataRoot(tmp))
      dispatcher <- Dispatcher.parallel[IO].allocated.map(_._1)
      rateLimiter <- RateLimiter.create()
      tracker <- FileChangeTracker.create(tmp.toString)
      fileLocks <- FileLockManager.create
      thinkingRef <- Ref.of[IO, ThinkingConfig](ThinkingConfig())
      modelOverrides <- Ref.of[IO, Map[String, ModelCandidate]](Map.empty)
      voiceMuted <- Ref.of[IO, Boolean](false)
    yield SharedResources(
      llm = hangLlm,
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

  private def mkTask(parentSid: String, childSid: String, status: String = "running"): SubAgentTask =
    SubAgentTask(
      taskId = childSid,
      parentSessionId = parentSid,
      agentName = "nebflow",
      prompt = "finish work",
      description = "hung session task",
      status = status,
      retryCount = 0,
      spawnedAt = System.currentTimeMillis() - 60_000L,
      completedAt = None,
      lastError = None,
      source = "delegate"
    )

  test("TaskStuckWatcher.scan settles dead Processing Delegate without waiting for threshold") {
    val system = ActorSystem("hung-watcher-dead")
    for
      tmp <- IO(os.temp.dir(prefix = "hung-w1-"))
      resources <- mkResources(system, tmp)
      wsHub = new WsHub()
      parentCmds <- Ref.of[IO, List[AgentCommand]](Nil)
      parentRef <- system.spawn(mkRecordingCmd(parentCmds), "root-w1")
      deadChildRef <- system.spawn(mkRecordingCmd(Ref.unsafe(Nil)), "delegate-nebflow-dead1")
      _ <- system.stop(deadChildRef) // child died, but registry row remains Processing
      now = System.currentTimeMillis()
      _ <- resources.subAgentTaskStore.saveTasks("root-w1", List(mkTask("root-w1", "delegate-nebflow-dead1")))
      _ <- resources.agentRegistry.set(
        Map(
          "root-w1" -> AgentRecord(
            sessionId = "root-w1",
            ref = parentRef,
            kind = AgentKind.Root,
            rootSessionId = "root-w1",
            status = AgentStatus.Idle,
            startedAt = now
          ),
          "delegate-nebflow-dead1" -> AgentRecord(
            sessionId = "delegate-nebflow-dead1",
            kind = AgentKind.Delegate,
            ref = deadChildRef,
            status = AgentStatus.Processing,
            startedAt = now,
            lastActivityMs = now, // fresh! would never hit 600s time threshold
            rootSessionId = "root-w1",
            parentSessionId = "root-w1",
            parentRef = Some(parentRef),
            supervisorRef = None
          )
        )
      )
      _ <- TaskStuckWatcher.scan(resources, wsHub, thresholdMs = 600_000L)
      regAfter <- resources.agentRegistry.get
      taskAfter <- resources.subAgentTaskStore.findByTaskId("delegate-nebflow-dead1")
      pCmds <- parentCmds.get
    yield
      assert(!regAfter.contains("delegate-nebflow-dead1"), s"stale registry row must be removed: $regAfter")
      assertEquals(taskAfter.map(_.status), Some("failed"))
      assert(
        pCmds.exists {
          case AgentCommand.ExternalEvent(_, "failed", _, _, _, _) => true
          case _ => false
        },
        s"parent must be notified of failed dead child: $pCmds"
      )
  }

  test("TaskStuckWatcher.scan negative control: live Processing Delegate with fresh activity is untouched") {
    val system = ActorSystem("hung-watcher-live-neg")
    for
      tmp <- IO(os.temp.dir(prefix = "hung-w2-"))
      resources <- mkResources(system, tmp)
      wsHub = new WsHub()
      childCmds <- Ref.of[IO, List[AgentCommand]](Nil)
      liveChildRef <- system.spawn(mkRecordingCmd(childCmds), "delegate-nebflow-live1")
      now = System.currentTimeMillis()
      _ <- resources.subAgentTaskStore.saveTasks("root-w2", List(mkTask("root-w2", "delegate-nebflow-live1")))
      _ <- resources.agentRegistry.set(
        Map(
          "delegate-nebflow-live1" -> AgentRecord(
            sessionId = "delegate-nebflow-live1",
            kind = AgentKind.Delegate,
            ref = liveChildRef,
            status = AgentStatus.Processing,
            startedAt = now,
            lastActivityMs = now,
            rootSessionId = "root-w2",
            parentSessionId = "root-w2"
          )
        )
      )
      _ <- TaskStuckWatcher.scan(resources, wsHub, thresholdMs = 600_000L)
      regAfter <- resources.agentRegistry.get
      taskAfter <- resources.subAgentTaskStore.findByTaskId("delegate-nebflow-live1")
      cCmds <- childCmds.get
    yield
      assert(regAfter.contains("delegate-nebflow-live1"))
      assertEquals(taskAfter.map(_.status), Some("running"))
      assertEquals(cCmds, Nil)
  }

  test("AgentControl cancel on dead child + dead supervisor settles immediately and notifies parent") {
    val system = ActorSystem("hung-cancel-dead-sup")
    for
      tmp <- IO(os.temp.dir(prefix = "hung-c1-"))
      resources <- mkResources(system, tmp)
      parentCmds <- Ref.of[IO, List[AgentCommand]](Nil)
      parentRef <- system.spawn(mkRecordingCmd(parentCmds), "root-c1")
      deadChildRef <- system.spawn(mkRecordingCmd(Ref.unsafe(Nil)), "delegate-nebflow-c1")
      deadSupRef <- system.spawn(mkRecordingEvt(Ref.unsafe(Nil)), "sup-c1")
      _ <- system.stop(deadChildRef)
      _ <- system.stop(deadSupRef)
      _ <- resources.subAgentTaskStore.saveTasks("root-c1", List(mkTask("root-c1", "delegate-nebflow-c1")))
      _ <- IO(
        DelegateRegistry.put(
          DelegateRegistry.Record(
            id = "delegate-nebflow-c1",
            executor = "stand",
            cwd = tmp.toString,
            project = None,
            taskId = None,
            parentSessionId = "root-c1",
            title = "hung session task",
            createdAt = System.currentTimeMillis()
          )
        )
      )
      _ <- resources.agentRegistry.set(
        Map(
          "root-c1" -> AgentRecord(
            sessionId = "root-c1",
            ref = parentRef,
            kind = AgentKind.Root,
            rootSessionId = "root-c1",
            status = AgentStatus.Idle
          ),
          "delegate-nebflow-c1" -> AgentRecord(
            sessionId = "delegate-nebflow-c1",
            kind = AgentKind.Delegate,
            ref = deadChildRef,
            status = AgentStatus.Processing,
            rootSessionId = "root-c1",
            parentSessionId = "root-c1",
            parentRef = Some(parentRef),
            supervisorRef = Some(deadSupRef)
          )
        )
      )
      ctx = ToolContext(projectRoot = tmp.toString, sessionId = Some("root-c1"), sharedResources = Some(resources))
      res <- AgentControlTool.call(
        io.circe.JsonObject(
          "action" -> io.circe.Json.fromString("cancel"),
          "sessionId" -> io.circe.Json.fromString("delegate-nebflow-c1"),
          "reason" -> io.circe.Json.fromString("hung no handle")
        ),
        ctx
      )
      regAfter <- resources.agentRegistry.get
      taskAfter <- resources.subAgentTaskStore.findByTaskId("delegate-nebflow-c1")
      pCmds <- parentCmds.get
    yield
      assert(res.isRight, s"cancel must succeed: $res")
      assert(!regAfter.contains("delegate-nebflow-c1"))
      assertEquals(taskAfter.map(_.status), Some("cancelled"))
      assert(
        pCmds.exists {
          case AgentCommand.ExternalEvent(_, "cancelled", _, _, _, _) => true
          case _ => false
        },
        s"parent must receive cancelled event when supervisor is dead: $pCmds"
      )
  }

  test("AgentControl cancel on orphan task (no registry entry) cancels task row and notifies parent") {
    val system = ActorSystem("hung-cancel-orphan")
    for
      tmp <- IO(os.temp.dir(prefix = "hung-c2-"))
      resources <- mkResources(system, tmp)
      parentCmds <- Ref.of[IO, List[AgentCommand]](Nil)
      parentRef <- system.spawn(mkRecordingCmd(parentCmds), "root-c2")
      _ <- resources.subAgentTaskStore.saveTasks(
        "root-c2",
        List(
          mkTask("root-c2", "delegate-nebflow-orphan"),
          mkTask("root-c2", "delegate-nebflow-done", status = "completed")
        )
      )
      _ <- resources.agentRegistry.set(
        Map(
          "root-c2" -> AgentRecord(
            sessionId = "root-c2",
            ref = parentRef,
            kind = AgentKind.Root,
            rootSessionId = "root-c2",
            status = AgentStatus.Idle
          )
        )
      )
      ctx = ToolContext(projectRoot = tmp.toString, sessionId = Some("root-c2"), sharedResources = Some(resources))
      res <- AgentControlTool.call(
        io.circe.JsonObject(
          "action" -> io.circe.Json.fromString("cancel"),
          "sessionId" -> io.circe.Json.fromString("delegate-nebflow-orphan")
        ),
        ctx
      )
      negRes <- AgentControlTool.call(
        io.circe.JsonObject(
          "action" -> io.circe.Json.fromString("cancel"),
          "sessionId" -> io.circe.Json.fromString("delegate-nebflow-done")
        ),
        ctx
      )
      taskAfter <- resources.subAgentTaskStore.findByTaskId("delegate-nebflow-orphan")
      pCmds <- parentCmds.get
    yield
      assert(res.isRight, s"orphan cancel must succeed: $res")
      assert(negRes.isLeft, s"already-terminal orphan cancel must be rejected: $negRes")
      assertEquals(taskAfter.map(_.status), Some("cancelled"))
      assert(
        pCmds.exists {
          case AgentCommand.ExternalEvent(_, "cancelled", _, _, _, _) => true
          case _ => false
        },
        s"parent must receive cancelled notification: $pCmds"
      )
  }

  test("AgentControl restart on dead Delegate revives from transcript checkpoint and rejects tombstoned") {
    val system = ActorSystem("hung-restart-dead")
    for
      tmp <- IO(os.temp.dir(prefix = "hung-r1-"))
      resources <- mkResources(system, tmp)
      parentRef <- system.spawn(mkRecordingCmd(Ref.unsafe(Nil)), "root-r1")
      deadChildRef <- system.spawn(mkRecordingCmd(Ref.unsafe(Nil)), "delegate-nebflow-r1")
      _ <- system.stop(deadChildRef)
      sid = "delegate-nebflow-r1"
      _ <- resources.subAgentTaskStore.saveTasks("root-r1", List(mkTask("root-r1", sid)))
      _ <- IO(
        DelegateRegistry.put(
          DelegateRegistry.Record(
            id = sid,
            executor = "stand",
            cwd = tmp.toString,
            project = None,
            taskId = None,
            parentSessionId = "root-r1",
            title = "hung session task",
            createdAt = System.currentTimeMillis()
          )
        )
      )
      _ <- resources.sessionStore.saveMessagesForSession(
        sid,
        List(Message(MessageRole.User, Left("please complete the task")))
      )
      _ <- resources.agentRegistry.set(
        Map(
          "root-r1" -> AgentRecord(
            sessionId = "root-r1",
            ref = parentRef,
            kind = AgentKind.Root,
            rootSessionId = "root-r1",
            status = AgentStatus.Idle
          ),
          sid -> AgentRecord(
            sessionId = sid,
            kind = AgentKind.Delegate,
            ref = deadChildRef,
            status = AgentStatus.Processing,
            rootSessionId = "root-r1",
            parentSessionId = "root-r1",
            parentRef = Some(parentRef),
            supervisorRef = None
          )
        )
      )
      ctx = ToolContext(projectRoot = tmp.toString, sessionId = Some("root-r1"), sharedResources = Some(resources))
      res <- AgentControlTool.call(
        io.circe.JsonObject(
          "action" -> io.circe.Json.fromString("restart"),
          "sessionId" -> io.circe.Json.fromString(sid),
          "reason" -> io.circe.Json.fromString("revive dead actor")
        ),
        ctx
      )
      regAfter <- resources.agentRegistry.get
      liveAfter <- regAfter.get(sid).fold(IO.pure(false))(r => DelegateLiveness.isRefLive(system, r.ref))
      taskAfter <- resources.subAgentTaskStore.findByTaskId(sid)
      // Negative control: tombstoned dead delegate cannot be restarted
      sid2 = "delegate-nebflow-r2"
      _ <- resources.subAgentTaskStore.saveTasks("root-r1", List(mkTask("root-r1", sid2)))
      _ <- IO(
        DelegateRegistry.put(
          DelegateRegistry.Record(
            id = sid2,
            executor = "stand",
            cwd = tmp.toString,
            project = None,
            taskId = None,
            parentSessionId = "root-r1",
            title = "hung session task",
            createdAt = System.currentTimeMillis()
          )
        )
      )
      _ <- IO(DelegateRegistry.markCancelRequested(sid2, "operator"))
      negRes <- AgentControlTool.call(
        io.circe.JsonObject(
          "action" -> io.circe.Json.fromString("restart"),
          "sessionId" -> io.circe.Json.fromString(sid2)
        ),
        ctx
      )
    yield
      assert(res.isRight, s"restart must revive dead delegate: $res")
      assert(liveAfter, "revived delegate must have a live actor in ActorSystem")
      assertEquals(taskAfter.map(_.status), Some("running"))
      assertEquals(taskAfter.flatMap(_.revivalCount), Some(1))
      assert(negRes.isLeft, s"tombstoned dead delegate must not restart: $negRes")
  }
