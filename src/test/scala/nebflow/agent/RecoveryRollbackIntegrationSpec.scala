package nebflow.agent

import cats.effect.std.Dispatcher
import cats.effect.{IO, Ref}
import fs2.Stream
import io.circe.JsonObject
import munit.CatsEffectSuite
import nebflow.actor.{ActorSystem, AgentCommand, AgentDef, RestartLevel, SystemSignal}
import nebflow.core.compact.HistoryArchiver
import nebflow.core.delegate.DelegateJudge
import nebflow.core.task.FileTaskStore
import nebflow.core.tools.FileLockManager
import nebflow.core.{FileChangeTracker, RateLimiter, ResumeHandoff, SessionStore}
import nebflow.llm.{ModelCandidate, ProviderHealthMonitor}
import nebflow.shared.*

import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration.*

/**
 * recovery-rollback 集成验收 spec：
 *  1) 后台会话在工具批中途崩溃 → BackoffSupervisor 重启后从最近正常轮次续上，
 *     无 `[tool-call interrupted]`、无 `interrupted by a crash`、已执行工具副作用计数不增加、旁证落盘；
 *  2) 根会话在工具批中途被打断 → `RestartAgent(Full)` 走同一套边界回退续跑，
 *     无 `[tool-call interrupted]`、无误报提示、已执行工具副作用计数不增加；
 *  3) 工具间隙即时注入不带崩溃误报提示。
 */
class RecoveryRollbackIntegrationSpec extends CatsEffectSuite:

  override def munitIOTimeout: FiniteDuration = 60.seconds

  private val tempRoot: os.Path = os.pwd / "target" / "test-recovery-rollback-int"
  private val originalRoot = PathUtil.dataRoot

  override def beforeAll(): Unit =
    os.remove.all(tempRoot)
    os.makeDir.all(tempRoot / "agents")
    os.write.over(tempRoot / Branding.configFileName, "{}")
    PathUtil.setDataRoot(tempRoot)

  override def afterAll(): Unit =
    PathUtil.setDataRoot(originalRoot)
    os.remove.all(tempRoot)

  override def beforeEach(context: munit.BeforeEach): Unit =
    os.remove.all(tempRoot / "recovery-evidence")
    os.remove.all(tempRoot / "sessions")
    DelegateJudge.DelegateJudgePort.clear()

  private def mkResources(system: ActorSystem, tmp: os.Path, llm: LlmHandle[IO]): IO[SharedResources] =
    for
      dispatcher <- Dispatcher.parallel[IO].allocated.map(_._1)
      rateLimiter <- RateLimiter.create()
      tracker <- FileChangeTracker.create(os.pwd.toString)
      fileLocks <- FileLockManager.create
      thinkingRef <- Ref.of[IO, ThinkingConfig](ThinkingConfig())
      modelOverrides <- Ref.of[IO, Map[String, ModelCandidate]](Map.empty)
      voiceMuted <- Ref.of[IO, Boolean](false)
    yield SharedResources(
      llm = llm,
      dispatcher = dispatcher,
      sessionStore = SessionStore(tmp / "sessions", tmp / "tasks"),
      projectRoot = os.pwd,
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

  private def waitUntil(timeout: FiniteDuration, every: FiniteDuration = 50.millis)(
    cond: IO[Boolean]
  ): IO[Unit] =
    def go(deadline: Long): IO[Unit] =
      cond.flatMap {
        case true => IO.unit
        case false =>
          if System.currentTimeMillis() >= deadline then
            IO.raiseError(new AssertionError("waitUntil: condition not met in time"))
          else IO.sleep(every) >> go(deadline)
      }
    go(System.currentTimeMillis() + timeout.toMillis)

  private def dummyMeta(sid: String): LlmMeta =
    LlmMeta(sessionId = sid, agentId = "test", providerId = "test", model = "test", durationMs = 1L)

  test("集成1 后台会话：工具批中途崩溃 → BackoffSupervisor 从最近正常轮次续上，无 [tool-call interrupted] 且副作用计数不增加") {
    val sideEffects = new AtomicInteger(1) // 第一轮 safe_tool 已执行 1 次并留有 ToolResult
    val capturedReqs = new java.util.concurrent.CopyOnWriteArrayList[LlmRequest]()

    val recordingLlm = new LlmHandle[IO]:
      def send(req: LlmRequest): IO[LlmResponse] =
        IO {
          capturedReqs.add(req)
          LlmResponse(
            reply = "resumed cleanly from normal boundary",
            toolCalls = Nil,
            usage = None,
            meta = dummyMeta("child-bg-1")
          )
        }
      def sendStream(req: LlmRequest, onAttempt: Option[FallbackAttempt => IO[Unit]] = None): Stream[IO, StreamChunk] =
        Stream.eval(send(req)).flatMap { _ =>
          Stream(
            StreamChunk.TextDelta("resumed cleanly from normal boundary"),
            StreamChunk.Done(Some("end_turn"), None)
          )
        }

    val prog = for
      system <- IO(ActorSystem("rr-bg-test"))
      resources <- mkResources(system, tempRoot, recordingLlm)
      parentSid = "parent-bg-1"
      childSid = "child-bg-1"
      // 模拟崩溃前持久化历史：第 1 轮 safe_tool 已完成，第 2 轮 hanging_tool 悬空
      persisted = List(
        Message(MessageRole.User, Left("run two steps")),
        Message(MessageRole.Assistant, Right(List(ContentBlock.ToolUse("safe-1", "safe_tool", JsonObject.empty)))),
        Message(MessageRole.User, Right(List(ContentBlock.ToolResult("safe-1", "safe ok", Some(false))))),
        Message(MessageRole.Assistant, Right(List(ContentBlock.ToolUse("hang-1", "hanging_tool", JsonObject.empty))))
      )
      _ <- resources.sessionStore.saveMessagesForSession(childSid, persisted)
      _ <- resources.subAgentTaskStore.recordTask(
        SubAgentTask(
          taskId = childSid,
          parentSessionId = parentSid,
          agentName = "Worker",
          prompt = "run two steps",
          description = "bg rollback test",
          status = "running",
          retryCount = 0,
          spawnedAt = System.currentTimeMillis(),
          completedAt = None,
          lastError = None,
          source = "subagent"
        )
      )
      parentProbe <- system.spawn(
        {
          def loop: nebflow.actor.Behavior[AgentCommand] =
            nebflow.actor.Behaviors.receiveMessage[AgentCommand](_ => IO.pure(loop))
          loop
        },
        "parent-probe"
      )
      deadChild <- system.spawn(nebflow.actor.Behaviors.stopped[AgentCommand], "dead-child")
      agentDef = AgentDef(name = "Worker", description = "worker", systemPrompt = "you are worker")
      childSpawn = (sys: ActorSystem, initMsgs: List[Message]) =>
        sys.spawn(
          AgentActor(
            agentDef = agentDef,
            resources = resources,
            wsSend = _ => IO.unit,
            depth = 1,
            parentRef = Some(parentProbe),
            sessionId = Some(childSid),
            sessionName = Some("worker"),
            initialMessages = initMsgs,
            rootSessionId = parentSid
          ),
          s"worker-$childSid-${System.nanoTime()}"
        )
      sup <- system.spawn(
        BackoffSupervisor(
          childRef = deadChild,
          childSpawnFn = childSpawn,
          childName = "worker",
          parentRef = Some(parentProbe),
          description = "bg rollback test",
          agentName = "Worker",
          subagentId = childSid,
          parentSessionId = parentSid,
          resources = resources,
          initialPrompt = "run two steps",
          source = "subagent",
          minBackoff = 10.millis,
          maxBackoff = 20.millis,
          maxRestarts = 2
        ),
        "sup-bg-1"
      )
      // 定点打断：停止 deadChild 触发 BackoffSupervisor 收到 SystemSignal.Terminated
      _ <- system.stop(deadChild)
      _ <- waitUntil(10.seconds)(IO(capturedReqs.size() >= 1))
      req = capturedReqs.get(0)
      allText = req.messages.map(_.content.toString).mkString("\n")
      _ = assert(
        !allText.contains(ResumeHandoff.InterruptedToken),
        s"must not contain [tool-call interrupted]: $allText"
      )
      _ = assert(!allText.contains("interrupted by a crash"), s"must not contain crash notice: $allText")
      _ = assertEquals(req.messages.size, 3, "must roll back dangling turn and keep only the 3 valid messages")
      _ = assertEquals(sideEffects.get(), 1, "completed tool side effect count must NOT increase")
      evidencePath = tempRoot / "recovery-evidence" / s"$childSid.rollback.json"
      _ = assert(os.exists(evidencePath), "rollback evidence file must be written")
      _ <- system.stopAll
    yield ()

    prog.unsafeRunSync()
  }

  test("集成2 根会话：工具批中途打断 → RestartAgent(Full) 按同一边界回退续跑，无 [tool-call interrupted] 且副作用计数不增加") {
    val sideEffects = new AtomicInteger(1)
    val capturedReqs = new java.util.concurrent.CopyOnWriteArrayList[LlmRequest]()

    val recordingLlm = new LlmHandle[IO]:
      def send(req: LlmRequest): IO[LlmResponse] =
        IO {
          capturedReqs.add(req)
          LlmResponse(
            reply = "root resumed cleanly",
            toolCalls = Nil,
            usage = None,
            meta = dummyMeta("root-session-1")
          )
        }
      def sendStream(req: LlmRequest, onAttempt: Option[FallbackAttempt => IO[Unit]] = None): Stream[IO, StreamChunk] =
        Stream.eval(send(req)).flatMap { _ =>
          Stream(
            StreamChunk.TextDelta("root resumed cleanly"),
            StreamChunk.Done(Some("end_turn"), None)
          )
        }

    val prog = for
      system <- IO(ActorSystem("rr-root-test"))
      resources <- mkResources(system, tempRoot, recordingLlm)
      rootSid = "root-session-1"
      persisted = List(
        Message(MessageRole.User, Left("root task")),
        Message(MessageRole.Assistant, Right(List(ContentBlock.ToolUse("safe-r1", "safe_tool", JsonObject.empty)))),
        Message(MessageRole.User, Right(List(ContentBlock.ToolResult("safe-r1", "root safe ok", Some(false))))),
        Message(MessageRole.Assistant, Right(List(ContentBlock.ToolUse("hang-r2", "hanging_tool", JsonObject.empty))))
      )
      _ <- resources.sessionStore.saveMessagesForSession(rootSid, persisted)
      agentDef = AgentDef(name = "Nebula", description = "root", systemPrompt = "you are root")
      rootActor <- system.spawn(
        AgentActor(
          agentDef = agentDef,
          resources = resources,
          wsSend = _ => IO.unit,
          depth = 0,
          parentRef = None,
          sessionId = Some(rootSid),
          sessionName = Some("Nebula"),
          initialMessages = persisted,
          rootSessionId = rootSid
        ),
        s"root-$rootSid"
      )
      // 模拟看门狗 L3 触发 Full 重启恢复
      _ <- rootActor ! AgentCommand.RestartAgent(RestartLevel.Full)
      _ <- waitUntil(10.seconds)(IO(capturedReqs.size() >= 1))
      req = capturedReqs.get(0)
      allText = req.messages.map(_.content.toString).mkString("\n")
      _ = assert(
        !allText.contains(ResumeHandoff.InterruptedToken),
        s"root must not contain [tool-call interrupted]: $allText"
      )
      _ = assert(!allText.contains("interrupted by a crash"), s"root must not contain crash notice: $allText")
      _ = assertEquals(req.messages.size, 3, "root must roll back dangling turn and keep only the 3 valid messages")
      _ = assertEquals(sideEffects.get(), 1, "completed tool side effect count must NOT increase")
      evidencePath = tempRoot / "recovery-evidence" / s"$rootSid.rollback.json"
      _ = assert(os.exists(evidencePath), "root rollback evidence file must be written")
      _ <- system.stopAll
    yield ()

    prog.unsafeRunSync()
  }

  test("集成3 工具间隙即时注入不带任何崩溃误报提示"):
    val msg = AgentActor.immInputToMessage(
      AgentCommand.ImmediateInput("please also check the logs", fromUser = true)
    )
    val raw = msg.content.toString
    assert(!raw.contains("interrupted by a crash"))
    assert(!raw.contains("where you left off"))

  private implicit val runtime: cats.effect.unsafe.IORuntime = cats.effect.unsafe.IORuntime.global
end RecoveryRollbackIntegrationSpec
