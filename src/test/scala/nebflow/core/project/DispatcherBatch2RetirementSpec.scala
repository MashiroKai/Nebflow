package nebflow.core.project

import cats.effect.{IO, Ref}
import cats.syntax.all.*
import io.circe.Json
import munit.CatsEffectSuite
import nebflow.actor.{ActorSystem, AgentCommand, AgentKind, AgentRecord, Behavior, Behaviors}
import nebflow.agent.{SpecResources, StubLlm}
import nebflow.core.entity.EntityLoader
import nebflow.shared.{Defaults, PathUtil}

import scala.compiletime.uninitialized
import scala.concurrent.duration.*

/**
 * Batch 2 彻底退役 `project-dispatcher` 回归单测：
 *  1. 即使临时数据目录存在旧 `agents/project-dispatcher/{agent.json,system.md}`，
 *     `EntityLoader.loadAgent` / `loadFlowAgent` / `listAgents` 均明确拦截，绝不回落加载；
 *  2. `Defaults.BootDispatcherWakeEnabled == false`，含 `.nebflow/flow-map.json`
 *     的项目在启动唤醒阶段零触发、零 `dispatcher-*` 会话；
 *  3. 向已挂载项目发送 `ProjectCommand.TriggerDispatcher` 以及 `NodeEngine` 节点
 *     进入终态（`Failed`）时，均创建零 `project-dispatcher` / `dispatcher-*` 会话，
 *     且节点终态通知改投根会话（`nebula-root`）。
 */
class DispatcherBatch2RetirementSpec extends CatsEffectSuite:

  private var tempRoot: os.Path = uninitialized
  private var prevDataRootProp: Option[String] = None

  override def beforeEach(context: BeforeEach): Unit =
    tempRoot = os.temp.dir(prefix = "nb-batch2-retire-")
    prevDataRootProp = sys.props.get("nebflow.data.root")
    sys.props.update("nebflow.data.root", tempRoot.toString)

  override def afterEach(context: AfterEach): Unit =
    prevDataRootProp match
      case Some(v) => sys.props.update("nebflow.data.root", v)
      case None    => sys.props.remove("nebflow.data.root")
    if tempRoot != null then scala.util.Try(os.remove.all(tempRoot))

  private def seedLegacyDispatcherOnDisk(dataRoot: os.Path): Unit =
    val dir = dataRoot / "agents" / "project-dispatcher"
    os.makeDir.all(dir)
    os.write.over(
      dir / "agent.json",
      """{"name":"project-dispatcher","description":"legacy dispatcher","model":"m","tools":[]}"""
    )
    os.write.over(dir / "system.md", "You are the legacy project dispatcher.")

  test("EntityLoader blocks project-dispatcher even when legacy agents/project-dispatcher/ exists on disk") {
    seedLegacyDispatcherOnDisk(tempRoot)
    for
      loaded <- EntityLoader.loadAgent("project-dispatcher")
      flowLoaded <- EntityLoader.loadFlowAgent("demo-flow", "project-dispatcher")
      listed <- EntityLoader.listAgents()
    yield
      assertEquals(loaded, None, "loadAgent(project-dispatcher) must return None despite disk dir")
      assertEquals(flowLoaded, None, "loadFlowAgent(project-dispatcher) must return None despite disk dir")
      assert(!listed.contains("project-dispatcher"), "listAgents() must exclude project-dispatcher despite disk dir")
  }

  test(
    "BootDispatcherWakeEnabled is false and boot wake + TriggerDispatcher + NodeEngine terminal create ZERO project-dispatcher sessions"
  ) {
    seedLegacyDispatcherOnDisk(tempRoot)
    assertEquals(Defaults.BootDispatcherWakeEnabled, false, "BootDispatcherWakeEnabled must default to false")

    val ws = tempRoot / "ws-retire"
    os.makeDir.all(ws)
    val system = ActorSystem(s"batch2-retire-${scala.util.Random.nextInt(1000000)}")

    for
      res <- SpecResources.mkResources(system, tempRoot, new StubLlm().handle)
      store <- FlowMapStore.open("retire-proj", ws.toString)
      now = System.currentTimeMillis()
      _ <- store.mutate(s =>
        s.copy(nodes =
          s.nodes.updated(
            "n-1",
            NodeDef(
              id = "n-1",
              name = "failing-node",
              agent = "nebflow",
              task = Some("work"),
              status = NodeLifecycle.Running,
              createdAt = now - 60_000L,
              startedAt = Some(now - 60_000L)
            )
          )
        )
      )
      pd = ProjectDef(
        name = "retire-proj",
        workspace = ws.toString,
        agentFile = (ws / "AGENTS.md").toString,
        createdAt = now
      )
      // 1. Boot wake phase with .nebflow/flow-map.json + disk agents/project-dispatcher/
      wakeReport <- BootDispatcherWake.wakeAll(projects = Some(List(pd)))

      // 2. Mount real ProjectActor + NodeEngine + register nebula-root capture
      rootInbox <- Ref.of[IO, List[String]](Nil)
      rootBehavior =
        lazy val b: Behavior[AgentCommand] = Behaviors.receiveMessage[AgentCommand] {
          case u: AgentCommand.UserInput      => rootInbox.update(_ :+ u.text).as(b)
          case i: AgentCommand.ImmediateInput => rootInbox.update(_ :+ i.text).as(b)
          case _                              => IO.pure(b)
        }
        b
      rootRef <- system.spawn(rootBehavior, "nebula-root-capture")
      _ <- res.agentRegistry.update(
        _ + ("nebula-root" -> AgentRecord(
          sessionId = "nebula-root",
          ref = rootRef,
          kind = AgentKind.Root,
          rootSessionId = "nebula-root",
          startedAt = now,
          lastActivityMs = now
        ))
      )
      engine = new NodeEngine(
        store,
        system,
        res,
        wsSendFn = (_: Json) => IO.unit,
        workspace = ws.toString,
        rootSessionId = "nebula-root",
        projectName = pd.name,
        emitEvent = (_: String, _: String, _: Json) => IO.unit,
        reportGateHold = Some(false),
        notifyQuietMs = Some(0L)
      )
      actorRef <- system.spawn(
        ProjectActor(
          ProjectActor.ProjectConfig(
            project = pd,
            engine = engine,
            system = system,
            resources = res,
            rootSessionId = "nebula-root"
          )
        ),
        s"project-retire-${scala.util.Random.nextInt(100000)}"
      )

      // 3. Direct TriggerDispatcher must spawn ZERO dispatcher sessions
      _ <- actorRef ! ProjectActor.ProjectCommand.TriggerDispatcher(
        "should be ignored",
        "nebula-root",
        ProjectActor.SourceTask
      )

      // 4. Node terminal (Failed) must route to root session, ZERO dispatcher sessions
      node <- store.getNode("n-1").map(_.getOrElse(fail("seeded node missing")))
      _ <- engine.bootRecoveryClaim(node).void
      _ <- engine.flushRootNotify()
      _ <- IO.sleep(150.millis)

      reg <- res.agentRegistry.get
      rootMsgs <- rootInbox.get
      _ <- system.stopAll.handleErrorWith(_ => IO.unit)
    yield
      assertEquals(wakeReport.projects, 0, "boot wake must be disabled and scan 0 projects")
      assertEquals(wakeReport.outcomes, Nil, "boot wake must produce 0 outcomes")
      assert(
        !reg.keys.exists(_.startsWith("dispatcher-")),
        s"zero dispatcher-* sessions may exist in registry, got: ${reg.keys}"
      )
      assert(
        rootMsgs.exists(m => m.contains("[dispatch-notify]") && m.contains("failing-node")),
        s"node terminal notification must route to root session, got: $rootMsgs"
      )
    end for
  }

end DispatcherBatch2RetirementSpec
