package nebflow.agent

import cats.effect.{IO, Ref}
import cats.effect.std.Dispatcher
import munit.CatsEffectSuite
import nebflow.actor.*
import nebflow.core.*
import nebflow.core.compact.HistoryArchiver
import nebflow.core.delegate.{DelegateRegistry, SessionResumption}
import nebflow.core.project.*
import nebflow.core.task.FileTaskStore
import nebflow.core.tools.FileLockManager
import nebflow.db.DbHost
import nebflow.llm.ModelCandidate
import nebflow.shared.*
import nebflow.shared.project.{ProjectBinding, TargetEnvironment}

import java.nio.file.Files
import scala.concurrent.duration.*

/**
 * 崩溃恢复后设备项目绑定丢失与失效处置验收 spec（2026-12-04）：
 *   1. 崩溃恢复（manual=true -> pending-recovery）原样保留恢复前的 `projectBinding`（不重算为 origin=self）；
 *   2. 启动挂载后 `validateRecoveryBindings` 检测到绑定确实失效（如项目归属已变）⇒ 任务转为明确可见的 `failed`
 *      并向根会话发一条事件（「会话 X 的项目绑定失效，原因 …，需重派」）；
 *   3. 远端设备启动暂时离线并已登记 `DeferredDeviceMounts` 时 ⇒ 不误判为绑定失效；
 *   4. 唤醒 `pending-recovery`（`SessionResumption.resumeInPlace`）时若绑定失效 ⇒ 拒绝拉起空转、标 `failed` 并通知根会话。
 */
class RecoveryBindingValidationSpec extends CatsEffectSuite:

  override def munitIOTimeout: FiniteDuration = 60.seconds

  private def withIsolatedResources(
    body: (os.Path, ActorSystem, SharedResources, SubAgentTaskStore, SessionStore, Ref[IO, List[AgentCommand.ExternalEvent]]) => IO[Unit]
  ): IO[Unit] =
    val originalRoot = PathUtil.dataRoot
    IO(os.Path(Files.createTempDirectory("test-recovery-binding-"))).flatMap { tempRoot =>
      os.makeDir.all(tempRoot / "agents")
      os.makeDir.all(tempRoot / "projects")
      os.makeDir.all(tempRoot / "delegates")
      os.makeDir.all(tempRoot / "sessions")
      os.makeDir.all(tempRoot / "tasks")
      os.makeDir.all(tempRoot / "subagent-tasks")
      os.write.over(tempRoot / Branding.configFileName, "{}")
      PathUtil.setDataRoot(tempRoot)
      DeferredDeviceMounts.resetForTests()

      val store = new SubAgentTaskStore(tempRoot / "subagent-tasks")
      val sessionStore = SessionStore(tempRoot / "sessions", tempRoot / "tasks")
      val llm = new LlmHandle[IO]:
        def send(req: LlmRequest): IO[LlmResponse] = IO.raiseError(new RuntimeException("not expected"))
        def sendStream(req: LlmRequest, onAttempt: Option[FallbackAttempt => IO[Unit]] = None) =
          fs2.Stream.empty

      val run = ProjectRuntimeRegistry.clear *>
        ActorSystem.resource("test-recovery-binding").both(Dispatcher.parallel[IO]).use {
          case (system, dispatcher) =>
            val eventsRef = Ref.unsafe[IO, List[AgentCommand.ExternalEvent]](Nil)
            lazy val rootCapture: Behavior[AgentCommand] = Behaviors.receiveMessage {
              case ev: AgentCommand.ExternalEvent => eventsRef.update(_ :+ ev).as(rootCapture)
              case _ => IO.pure(rootCapture)
            }
            for
              thinkingRef <- Ref.of[IO, ThinkingConfig](ThinkingConfig())
              modelOverrides <- Ref.of[IO, Map[String, ModelCandidate]](Map.empty)
              voiceMuted <- Ref.of[IO, Boolean](false)
              fileLocks <- FileLockManager.create
              resources = SharedResources(
                llm = llm,
                dispatcher = dispatcher,
                sessionStore = sessionStore,
                projectRoot = tempRoot,
                thinkingConfigRef = thinkingRef,
                rateLimiter = null,
                fileChangeTracker = null,
                contextWindow = 100_000,
                agentLibrary = null,
                taskStore = FileTaskStore,
                historyArchiver = HistoryArchiver.fileSystem(tempRoot / "archives"),
                fileLockManager = fileLocks,
                sessionModelOverrides = modelOverrides,
                providerRegistry = null,
                healthMonitor = null,
                actorSystem = system,
                subAgentTaskStore = store,
                voiceMutedRef = voiceMuted
              )
              _ <- sessionStore.saveMessagesForSession("root-sid", List(Message(MessageRole.User, Left("init"))))
              rootRef <- system.spawn(rootCapture, "root-session")
              _ <- resources.agentRegistry.update(
                _ + ("root-sid" -> AgentRecord("root-sid", rootRef, AgentKind.Root, "root-sid"))
              )
              _ <- body(tempRoot, system, resources, store, sessionStore, eventsRef)
            yield ()
        }

      run.guarantee(
        ProjectRuntimeRegistry.clear *>
          IO(DeferredDeviceMounts.resetForTests()) *>
          IO(PathUtil.setDataRoot(originalRoot)) *>
          IO.blocking {
            try DbHost.release(tempRoot.toNIO)
            catch case _: Throwable => ()
            try os.remove.all(tempRoot)
            catch case _: Throwable => ()
          }
      )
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

    withIsolatedResources { (tempRoot, _, resources, store, sessionStore, eventsRef) =>
      val localWs = tempRoot / "dostel-local"
      os.makeDir.all(localWs)
      val task = SubAgentTask(
        taskId = delegateId,
        parentSessionId = "root-sid",
        rootSessionId = Some("root-sid"),
        agentName = "executor",
        prompt = "run sim",
        description = "DOSTEL sim",
        status = "running",
        retryCount = 0,
        spawnedAt = System.currentTimeMillis() - 10_000L,
        completedAt = None,
        lastError = None,
        source = "delegate"
      )
      val rec = DelegateRegistry.Record(
        id = delegateId,
        executor = "stand",
        cwd = (tempRoot / "projects" / "DOSTEL" / "brain").toString,
        project = Some("DOSTEL"),
        projectBinding = Some(binding),
        taskId = Some("3933"),
        parentSessionId = "root-sid",
        title = "DOSTEL sim",
        createdAt = System.currentTimeMillis() - 10_000L
      )
      for
        _ <- store.recordTask(task)
        _ <- IO.blocking(DelegateRegistry.put(rec))
        _ <- sessionStore.saveMessagesForSession(
          delegateId,
          List(Message(MessageRole.User, Left("run sim")), Message(MessageRole.Assistant, Left("working")))
        )
        // 1) 模拟崩溃恢复（manual=true -> pending-recovery）
        report <- SubAgentStartupRecovery.sweep(store, sessionStore, None, manual = true)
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

        // 验证：根会话邮箱收到一条绑定失效事件
        entries <- nebflow.core.mail.SessionMailbox.scanPending("root-sid")
        _ = assertEquals(entries.size, 1, s"root session must receive 1 binding-invalid event, got: $entries")
        ev = entries.head.event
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

    withIsolatedResources { (tempRoot, _, resources, store, sessionStore, eventsRef) =>
      val task = SubAgentTask(
        taskId = delegateId,
        parentSessionId = "root-sid",
        rootSessionId = Some("root-sid"),
        agentName = "executor",
        prompt = "run offline",
        description = "DOSTEL offline",
        status = "running",
        retryCount = 0,
        spawnedAt = System.currentTimeMillis() - 5_000L,
        completedAt = None,
        lastError = None,
        source = "delegate"
      )
      val rec = DelegateRegistry.Record(
        id = delegateId,
        executor = "stand",
        cwd = tempRoot.toString,
        project = Some("DOSTEL-OFFLINE"),
        projectBinding = Some(binding),
        taskId = Some("3934"),
        parentSessionId = "root-sid",
        title = "DOSTEL offline",
        createdAt = System.currentTimeMillis() - 5_000L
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
        _ <- IO.blocking(DelegateRegistry.put(rec))
        _ <- SubAgentStartupRecovery.sweep(store, sessionStore, None, manual = true)
        _ <- DeferredDeviceMounts.register(offlinePd, "device offline")
        invalidated <- SubAgentStartupRecovery.validateRecoveryBindings(store, resources)
        _ = assertEquals(invalidated, Nil)
        afterTask <- store.findByTaskId(delegateId)
        _ = assertEquals(afterTask.map(_.status), Some(SubAgentStartupRecovery.PendingRecoveryStatus))
        events <- eventsRef.get
        _ = assertEquals(events, Nil)
        pending <- nebflow.core.mail.SessionMailbox.scanPending("root-sid")
        _ = assertEquals(pending, Nil)
      yield ()
    }

  test("SessionResumption 唤醒绑定已失效的 pending-recovery 会话时拒绝拉起并转 failed + 通知根会话"):
    val delegateId = "delegate-nebflow-resume-fail"
    val binding = ProjectBinding
      .forDevice("DOSTEL-RES", "peer-v7", "DESKTOP-V7EUCHT", "D:\\dostel")
      .toOption
      .get

    withIsolatedResources { (tempRoot, system, resources, store, sessionStore, eventsRef) =>
      val localWs = tempRoot / "dostel-local-resume"
      os.makeDir.all(localWs)
      val task = SubAgentTask(
        taskId = delegateId,
        parentSessionId = "root-sid",
        rootSessionId = Some("root-sid"),
        agentName = "executor",
        prompt = "resume test",
        description = "DOSTEL resume test",
        status = SubAgentStartupRecovery.PendingRecoveryStatus,
        retryCount = 0,
        spawnedAt = System.currentTimeMillis() - 5_000L,
        completedAt = None,
        lastError = None,
        source = "delegate"
      )
      val rec = DelegateRegistry.Record(
        id = delegateId,
        executor = "stand",
        cwd = tempRoot.toString,
        project = Some("DOSTEL-RES"),
        projectBinding = Some(binding),
        taskId = Some("3935"),
        parentSessionId = "root-sid",
        title = "DOSTEL resume test",
        createdAt = System.currentTimeMillis() - 5_000L
      )
      for
        _ <- store.recordTask(task)
        _ <- IO.blocking(DelegateRegistry.put(rec))
        _ <- sessionStore.saveMessagesForSession(
          delegateId,
          List(Message(MessageRole.User, Left("run")), Message(MessageRole.Assistant, Left("ok")))
        )
        _ <- ProjectRuntimeRegistry.register(mkRuntime("DOSTEL-RES", localWs.toString, origin = None))
        res <- SessionResumption.resumeInPlace(
          SessionResumption.Deps(resources, system, None),
          rec,
          "continue",
          gateReleased = true
        )
        _ = assert(res.isLeft, s"resume with invalid binding must fail: $res")
        _ = assert(res.left.exists(_.contains(ProjectBinding.AuthorizationLost)), s"expected code in $res")
        afterTask <- store.findByTaskId(delegateId)
        _ = assertEquals(afterTask.map(_.status), Some("failed"))
        entries <- nebflow.core.mail.SessionMailbox.scanPending("root-sid")
        _ = assertEquals(entries.size, 1)
        _ = assertEquals(entries.head.event.eventType, "binding-invalid")
      yield ()
    }
end RecoveryBindingValidationSpec
