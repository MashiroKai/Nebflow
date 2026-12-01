package nebflow.agent

import cats.effect.std.Dispatcher
import cats.effect.unsafe.implicits.global
import cats.effect.{IO, Ref}
import munit.FunSuite
import nebflow.actor.*
import nebflow.core.compact.HistoryArchiver
import nebflow.core.task.FileTaskStore
import nebflow.core.tools.FileLockManager
import nebflow.core.{InjectionChannel, RateLimiter, SessionStore}
import nebflow.llm.{ModelCandidate, ProviderHealthMonitor}
import nebflow.shared.{NebflowLogger, ThinkingConfig, UiMessage}

import scala.concurrent.duration.FiniteDuration

class InboxMirrorDeliveryRiskSpec extends FunSuite:

  test("actor emission mirrors after collapsed delivery and failed broadcast") {
    val tmp = os.temp.dir(prefix = "mirror-delivery-risk")
    val system = ActorSystem("mirror-delivery-risk")
    val program = Dispatcher
      .parallel[IO]
      .use { dispatcher =>
        for
          ref <- system.spawn(Behaviors.receiveMessage[AgentCommand](_ => IO.pure(Behaviors.stopped)), "sink")
          fibers <- Ref.of[IO, Map[String, cats.effect.Fiber[IO, Throwable, Unit]]](Map.empty)
          children <- Ref.of[IO, List[ActorRef[?]]](Nil)
          local = LocalActorContext(ref, system, NebflowLogger.forName("test"), fibers, children)
          // Execute the exact forked production effect synchronously to provide a deterministic barrier.
          ctx = new ActorContext[AgentCommand]:
            def self = local.self
            def system = local.system
            def log = local.log
            def forkTurn(io: IO[Unit]) = io
            def cancelCurrentTurn() = local.cancelCurrentTurn()
            def spawn[A](b: Behavior[A], n: String) = local.spawn(b, n)
            def watch(r: ActorRef[?]) = local.watch(r)
            def unwatch(r: ActorRef[?]) = local.unwatch(r)
            def scheduleOnce(d: FiniteDuration, m: AgentCommand) = local.scheduleOnce(d, m)
          rate <- RateLimiter.create()
          tracker <- nebflow.core.FileChangeTracker.create(os.pwd.toString)
          locks <- FileLockManager.create
          thinking <- IO.ref(ThinkingConfig())
          overrides <- IO.ref(Map.empty[String, ModelCandidate])
          muted <- IO.ref(false)
          store = new SessionStore(tmp / "sessions", tmp / "tasks"):
            override def appendUiMessages(sid: String, rows: List[UiMessage]): IO[Unit] =
              if sid == "root-1" && rows.exists {
                  case u: UiMessage.User => u.text == "root failure probe"
                  case _ => false
                }
              then IO.raiseError(new RuntimeException("root append failed"))
              else super.appendUiMessages(sid, rows)
          resources = SharedResources(
            llm = null,
            dispatcher = dispatcher,
            sessionStore = store,
            projectRoot = os.pwd,
            thinkingConfigRef = thinking,
            rateLimiter = rate,
            fileChangeTracker = tracker,
            contextWindow = 100000,
            agentLibrary = new AgentLibrary(tmp / "agents"),
            taskStore = FileTaskStore,
            historyArchiver = HistoryArchiver.fileSystem(tmp / "archives"),
            fileLockManager = locks,
            sessionModelOverrides = overrides,
            providerRegistry = null,
            healthMonitor = ProviderHealthMonitor(null),
            actorSystem = system,
            subAgentTaskStore = new SubAgentTaskStore(tmp / "subagent"),
            voiceMutedRef = muted
          )
          _ <- resources.agentRegistry.set(
            Map(
              "delegate-A" -> AgentRecord(
                sessionId = "delegate-A",
                ref = ref,
                kind = AgentKind.Root,
                rootSessionId = "root-1",
                status = AgentStatus.Idle
              )
            )
          )
          _ <- IO(InjectionChannel.resetForTest())
          _ <- AgentActor.emitInjectedUserEvent(
            resources,
            _ => IO.unit,
            Some("root-1"),
            "dedup probe",
            "mail",
            dedup = true
          )(using ctx)
          _ <- AgentActor.emitInjectedUserEvent(
            resources,
            _ => IO.unit,
            Some("root-1"),
            "dedup probe",
            "mail",
            dedup = true
          )(using ctx)
          root <- store.getUiMessages("root-1", 0, 0)
          mirror <- store.getUiMessages("delegate-A", 0, 0)
          _ <- IO { assertEquals(root._1.size, 1); assertEquals(mirror._1.size, 1) }
          _ <- AgentActor.emitInjectedUserEvent(
            resources,
            _ => IO.raiseError(new RuntimeException("send failed")),
            Some("root-1"),
            "failure probe",
            "mail"
          )(using ctx)
          root2 <- store.getUiMessages("root-1", 0, 0)
          mirror2 <- store.getUiMessages("delegate-A", 0, 0)
          _ <- IO { assertEquals(root2._1.size, 2); assertEquals(mirror2._1.size, 2) }
          _ <- AgentActor.emitInjectedUserEvent(
            resources,
            _ => IO.raiseError(new RuntimeException("send failed")),
            Some("root-1"),
            "root failure probe",
            "mail"
          )(using ctx)
          root3 <- store.getUiMessages("root-1", 0, 0)
          mirror3 <- store.getUiMessages("delegate-A", 0, 0)
          _ <- IO { assertEquals(root3._1.size, 2); assertEquals(mirror3._1.size, 2) }
        yield ()
      }
      .guarantee(system.stopAll)
    // Mail 根收件串显修复批（裁定 A 2026-12-01）：镜像腿**缺省关**。本 spec 验的是
    // 镜像腿自身的投递风险语义（折叠/失败后仍镜像）⇒ 显式置开（保存/恢复现场，
    // 不泄漏到其他用例；缺省关形态由 SubAgentInboxMirrorSpec ①-1/② 负控）。
    val prevSwitch = sys.props.get(InjectedInboxMirror.SwitchProp)
    try
      sys.props(InjectedInboxMirror.SwitchProp) = "on"
      try program.unsafeRunSync()
      finally os.remove.all(tmp)
    finally
      prevSwitch match
        case Some(v) => sys.props(InjectedInboxMirror.SwitchProp) = v
        case None => sys.props.remove(InjectedInboxMirror.SwitchProp)
  }
end InboxMirrorDeliveryRiskSpec
