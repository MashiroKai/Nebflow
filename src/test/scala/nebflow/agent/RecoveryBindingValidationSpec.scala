package nebflow.agent

import cats.effect.{IO, Ref}
import cats.effect.std.Dispatcher
import munit.CatsEffectSuite
import nebflow.actor.*
import nebflow.core.*
import nebflow.core.delegate.{DelegateRegistry, SessionResumption}
import nebflow.core.entity.AgentLibrary
import nebflow.core.filelock.FileLockManager
import nebflow.core.project.*
import nebflow.shared.*
import nebflow.shared.project.{ProjectBinding, TargetEnvironment}

import scala.concurrent.duration.*

/**
 * 崩溃恢复后设备项目绑定丢失与失效处置验收 spec（2026-12-04）：
 *   1. 崩溃恢复（manual=true -> pending-recovery）原样保留恢复前的 `projectBinding`（不重算为 origin=self）；
 *   2. 启动挂载后 `validateRecoveryBindings` 检测到绑定确实失效（如项目归属已变）⇒ 任务转为明确可见的 `failed`
 *      并向根会话发一条事件（「会话 X 的项目绑定失效，原因 …，需重派」）；
 *   3. 远端设备启动暂时离线并已登记 `DeferredDeviceMounts` 时 ⇒ 不误判为绑定失效；
 *   4. 唤醒 `pending-recovery`（`SessionResumption.resume`）时若绑定失效 ⇒ 拒绝拉起空转、标 `failed` 并通知根会话。
 */
class RecoveryBindingValidationSpec extends CatsEffectSuite:

  override def munitIOTimeout: FiniteDuration = 60.seconds

  private val tempRoot: os.Path = os.pwd / "target" / "test-recovery-binding-validation"
  private val originalRoot = PathUtil.dataRoot

  override def beforeEach(context: BeforeEach): Unit =
    os.remove.all(tempRoot)
    os.makeDir.all(tempRoot / "agents")
    os.makeDir.all(tempRoot / "projects")
    os.makeDir.all(tempRoot / "delegates")
    os.makeDir.all(tempRoot / "sessions")
    os.makeDir.all(tempRoot / "tasks")
    os.makeDir.all(tempRoot / "subagent-tasks")
    os.write.over(tempRoot / Branding.configFileName, "{}")
    PathUtil.setDataRoot(tempRoot)
    ProjectRuntimeRegistry.clear.unsafeRunSync()(using cats.effect.unsafe.implicits.global)
    DeferredDeviceMounts.resetForTests()

  override def afterEach(context: AfterEach): Unit =
    ProjectRuntimeRegistry.clear.unsafeRunSync()(using cats.effect.unsafe.implicits.global)
    DeferredDeviceMounts.resetForTests()
    PathUtil.setDataRoot(originalRoot)
    os.remove.all(tempRoot)

  private def withIsolatedResources(
    body: (ActorSystem, SharedResources, SubAgentTaskStore, SessionStore, Ref[IO, List[AgentCommand.ExternalEvent]]) => IO[Unit]
  ): IO[Unit] =
    val store = new SubAgentTaskStore(tempRoot / "subagent-tasks")
    val sessionStore = SessionStore(tempRoot / "sessions", tempRoot / "tasks")
    val llm = new LlmHandle[IO]:
      def send(req: LlmRequest): IO[LlmResponse] = IO.raiseError(new RuntimeException("not expected"))
      def sendStream(req: LlmRequest, onAttempt: Option[FallbackAttempt => IO[Unit]] = None) =
        fs2.Stream.empty
    (ActorSystem.create("test-recovery-binding").allocated, Dispatcher.parallel[IO].allocated).tupled.use {
      case ((system, stopSys), (dispatcher, stopDisp)) =>
        for
          thinkingRef <- Ref.of[IO, Option[ThinkingConfig]](None)
          modelOverrides <- Ref.of[IO, Map[String, String]](Map.empty)
          voiceMuted <- Ref.of[IO, Boolean](false)
          rateLimiter <- RateLimiter.create
          tracker <- FileChangeTracker.create
          fileLocks <- FileLockManager.create(tempRoot / "locks")
          eventsRef <- Ref.of[IO, List[AgentCommand.ExternalEvent]](Nil)
          resources = SharedResources(
            llm = llm,
            dispatcher = dispatcher,
            sessionStore = sessionStore,
            projectRoot = tempRoot,
            thinkingConfigRef = thinkingRef,
            rateLimiter = rateLimiter,
            fileChangeTracker = tracker,
            contextWindow = 100_000,
            agentLibrary = new AgentLibrary(tempRoot / "agents"),
            taskStore = FileTaskStore,
            historyArchiver = HistoryArchiver.fileSystem(tempRoot / "archives"),
            fileLockManager = fileLocks,
            sessionModelOverrides = modelOverrides,
            providerRegistry = null,
            healthMonitor = ProviderHealthMonitor(null),
            actorSystem = system,
            subAgentTaskStore = store,
            voiceMutedRef = voiceMuted
          )
          rootCapture = Behaviors.receiveMessage[AgentCommand] {
            case ev: AgentCommand.ExternalEvent => eventsRef.update(_ :+ ev).as(Behaviors.same)
            case _ => IO.pure(Behaviors.same)
          }
          rootRef <- system.spawn(rootCapture, "root-session")
          _ <- resources.agentRegistry.update(
            _ + ("root-sid" -> AgentRecord("root-sid", rootRef, AgentKind.Root, "root-sid"))
          )
          _ <- sessionStore.saveSessionMetadata("root-sid", tempRoot.toString, Some("Root"))
          _ <- body(system, resources, store, sessionStore, eventsRef).guarantee(stopSys *> stopDisp)
        yield ()
    }

  private def mkRuntime(project: String, workspace: String, origin: Option[ProjectOrigin]): ProjectRuntime =
    val pd = ProjectDef(
      name = project,
      description = None,
      workspace = workspace,
      agentFile = s"$workspace/AGENTS.md",
      createdAt = 1L,
      origin = origin,
      device = origin.map(_.device)
    )
    ProjectRuntime(pd, null, null, null, null, null)

  test("崩溃恢复保留原绑定；项目归属变更后转 failed 并通知根会话"):
    val delegateId = "delegate-nebflow-4ca5f1f3"
    val remoteDeviceId = "c8cb88f3-ba2a-56e1-82f8-c54f118f5e97"
    val remoteRoot = "D:\\dostel"
    val localWs = tempRoot / "dostel-local"
    os.makeDir.all(localWs)

    val binding = ProjectBinding
      .forDevice(
        project = "DOSTEL",
        deviceId = remoteDeviceId,
        deviceName = "DESKTOP-V7EUCHT",
        projectRoot = remoteRoot,
        environment = TargetEnvironment("DESKTOP-V7EUCHT", "windows", "Windows 11", "bash 5.3")
      )
      .toOption
      .get

    withIsolatedResources { (_, resources, store, sessionStore, eventsRef) =>
      val task = SubAgentTask(
        taskId = delegateId,
        parentSessionId = "root-sid",
        rootSessionId = Some("root-sid"),
        agentName = "executor",
        description = "DOSTEL sim",
        status = "running",
        spawnedAt = System.currentTimeMillis() - 10_000L,
        runId = Some("run-1")
      )
      for
        _ <- store.recordTask(task)
        _ <- IO.blocking(
          DelegateRegistry.record(
            id = delegateId,
            cwd = (tempRoot / "projects" / "DOSTEL" / "brain").toString,
            project = Some("DOSTEL"),
            projectBinding = Some(binding),
            taskId = "3933",
            parentSessionId = "root-sid"
          )
        )
        _ <- sessionStore.saveMessagesForSession(
          delegateId,
          List(Message(MessageRole.User, Left("run sim")), Message(MessageRole.Assistant, Left("working")))
        )
        // 1) 模拟崩溃恢复（manual=true -> pending-recovery）
        report <- SubAgentStartupRecovery.reconcile(store, sessionStore, manual = true)
        _ = assertEquals(report.pended, List(delegateId))
        // 验证：恢复后保留了恢复前的绑定（绝不重算成 origin=self）
        persistedBinding = DelegateRegistry.find(delegateId).flatMap(_.projectBinding)
        _ = assertEquals(persistedBinding, Some(binding))
        pendingTask <- store.findByTaskId(delegateId)
        _ = assertEquals(pendingTask.map(_.status), Some(SubAgentStartupRecovery.PendingRecoveryStatus))

        // 2) 新实例启动挂载：项目 DOSTEL 归属已变成当前本机（origin=None）
        _ <- ProjectRuntimeRegistry.register(mkRuntime("DOSTEL", localWs.toString, origin = None))
        invalidated <- SubAgentStartupRecovery.validateRecoveryBindings(store, resources)
        _ = assertEquals(invalidated, List(delegateId))

        // 验证：状态变为明确可见的 failed，原因包含 PROJECT_BINDING_AUTHORIZATION_LOST
        afterTask <- store.findByTaskId(delegateId)
        _ = assertEquals(afterTask.map(_.status), Some("failed"))
        _ = assert(
          afterTask.flatMap(_.lastError).exists(_.contains(ProjectBinding.AuthorizationLost)),
          s"expected AuthorizationLost in lastError: ${afterTask.flatMap(_.lastError)}"
        )

        // 验证：根会话收到一条绑定失效事件
        events <- eventsRef.get
        _ = assertEquals(events.size, 1, s"root session must receive 1 binding-invalid event, got: $events")
        ev = events.head
        _ = assertEquals(ev.eventType, "binding-invalid")
        _ = assert(ev.payload.contains(delegateId), ev.payload)
        _ = assert(ev.payload.contains("失效") && ev.payload.contains("需重派"), ev.payload)
      yield ()
    }

  test("远端设备启动离线进入 DeferredDeviceMounts 时不误判为失效"):
    val delegateId = "delegate-nebflow-deferred"
    val binding = ProjectBinding
      .forDevice("DOSTEL-OFFLINE", "peer-offline-1", "DEV-OFF", "D:\\dostel")
      .toOption
      .get

    withIsolatedResources { (_, resources, store, sessionStore, eventsRef) =>
      val task = SubAgentTask(
        taskId = delegateId,
        parentSessionId = "root-sid",
        rootSessionId = Some("root-sid"),
        agentName = "executor",
        description = "DOSTEL offline",
        status = "running",
        spawnedAt = System.currentTimeMillis() - 5_000L
      )
      val offlinePd = ProjectDef(
        name = "DOSTEL-OFFLINE",
        description = None,
        workspace = "D:\\dostel",
        agentFile = "D:\\dostel/AGENTS.md",
        createdAt = 1L,
        origin = Some(ProjectOrigin("peer-offline-1", "D:\\dostel")),
        device = Some("peer-offline-1")
      )
      for
        _ <- store.recordTask(task)
        _ <- IO.blocking(
          DelegateRegistry.record(
            id = delegateId,
            cwd = tempRoot.toString,
            project = Some("DOSTEL-OFFLINE"),
            projectBinding = Some(binding),
            taskId = "3934",
            parentSessionId = "root-sid"
          )
        )
        _ <- SubAgentStartupRecovery.reconcile(store, sessionStore, manual = true)
        _ <- DeferredDeviceMounts.onMountRefused(
          offlinePd,
          DeviceProjectMount.DeviceOfflineRefusal("DOSTEL-OFFLINE", "peer-offline-1", "device offline")
        )
        invalidated <- SubAgentStartupRecovery.validateRecoveryBindings(store, resources)
        _ = assertEquals(invalidated, Nil)
        afterTask <- store.findByTaskId(delegateId)
        _ = assertEquals(afterTask.map(_.status), Some(SubAgentStartupRecovery.PendingRecoveryStatus))
        events <- eventsRef.get
        _ = assertEquals(events, Nil)
      yield ()
    }

  test("SessionResumption 唤醒绑定已失效的 pending-recovery 会话时拒绝拉起并转 failed + 通知根会话"):
    val delegateId = "delegate-nebflow-resume-fail"
    val localWs = tempRoot / "dostel-local-resume"
    os.makeDir.all(localWs)
    val binding = ProjectBinding
      .forDevice("DOSTEL-RES", "peer-v7", "DESKTOP-V7EUCHT", "D:\\dostel")
      .toOption
      .get

    withIsolatedResources { (system, resources, store, sessionStore, eventsRef) =>
      val task = SubAgentTask(
        taskId = delegateId,
        parentSessionId = "root-sid",
        rootSessionId = Some("root-sid"),
        agentName = "executor",
        description = "DOSTEL resume test",
        status = SubAgentStartupRecovery.PendingRecoveryStatus,
        spawnedAt = System.currentTimeMillis() - 5_000L
      )
      for
        _ <- store.recordTask(task)
        _ <- IO.blocking(
          DelegateRegistry.record(
            id = delegateId,
            cwd = tempRoot.toString,
            project = Some("DOSTEL-RES"),
            projectBinding = Some(binding),
            taskId = "3935",
            parentSessionId = "root-sid"
          )
        )
        _ <- sessionStore.saveMessagesForSession(
          delegateId,
          List(Message(MessageRole.User, Left("run")), Message(MessageRole.Assistant, Left("ok")))
        )
        _ <- ProjectRuntimeRegistry.register(mkRuntime("DOSTEL-RES", localWs.toString, origin = None))
        res <- SessionResumption.resume(
          SessionResumption.Deps(system, resources, None),
          delegateId,
          "continue",
          gateReleased = true
        )
        _ = assert(res.isLeft, s"resume with invalid binding must fail: $res")
        _ = assert(res.left.exists(_.contains(ProjectBinding.AuthorizationLost)), s"expected code in $res")
        afterTask <- store.findByTaskId(delegateId)
        _ = assertEquals(afterTask.map(_.status), Some("failed"))
        events <- eventsRef.get
        _ = assertEquals(events.size, 1)
        _ = assertEquals(events.head.eventType, "binding-invalid")
      yield ()
    }
end RecoveryBindingValidationSpec
