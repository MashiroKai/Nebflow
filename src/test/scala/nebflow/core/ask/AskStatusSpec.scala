package nebflow.core.ask

import cats.effect.{Deferred, IO, Ref}
import cats.effect.unsafe.implicits.global
import nebflow.actor.{ActorPath, ActorRef, AgentCommand, AgentKind, AgentRecord, AgentState, AgentStatus}
import nebflow.agent.{AgentActor, SharedResources, SpecResources}
import nebflow.gateway.WsAskHandlers
import nebflow.llm.{ModelCandidate, ProviderHealthMonitor}
import nebflow.shared.ThinkingConfig

import java.nio.file.Files

final class AskStatusSpec extends munit.FunSuite:

  private def tempRoot(): os.Path = os.Path(Files.createTempDirectory("ask-status-spec"))

  test("AskSessionRegistry persists terminal status (completed/failed/cancelled) across reload") {
    val root = tempRoot()
    val reg1 = new AskSessionRegistry(root)
    val file = (root / "doc.md").toString
    val b = reg1.bind(file, "doc.md").unsafeRunSync()

    reg1
      .recordTerminal(b.id, AskTerminalStatus.Completed, endedAt = 1000L, resultPreview = "done summary")
      .unsafeRunSync()
    val reg2 = new AskSessionRegistry(root)
    val loaded1 = reg2.terminalOf(b.id).unsafeRunSync()
    assertEquals(loaded1, Some(AskTerminalRecord(AskTerminalStatus.Completed, "", 1000L, "done summary")))

    reg2.recordTerminal(b.id, AskTerminalStatus.Failed, reason = "Model timeout", endedAt = 2000L).unsafeRunSync()
    val reg3 = new AskSessionRegistry(root)
    val loaded2 = reg3.terminalOf(b.id).unsafeRunSync()
    assertEquals(loaded2, Some(AskTerminalRecord(AskTerminalStatus.Failed, "Model timeout", 2000L, "")))

    reg3.recordTerminal(b.id, AskTerminalStatus.Cancelled, endedAt = 3000L).unsafeRunSync()
    val reg4 = new AskSessionRegistry(root)
    assertEquals(
      reg4.terminalOf(b.id).unsafeRunSync(),
      Some(AskTerminalRecord(AskTerminalStatus.Cancelled, "", 3000L, ""))
    )

    reg4.clearTerminal(b.id).unsafeRunSync()
    val reg5 = new AskSessionRegistry(root)
    assertEquals(reg5.terminalOf(b.id).unsafeRunSync(), None)
  }

  test("AskSessionRegistry loads legacy index.json without terminal field") {
    val root = tempRoot()
    val dir = root / "ask"
    os.makeDir.all(dir)
    val legacyJson = io.circe.Json.obj(
      "bindings" -> io.circe.Json.arr(
        io.circe.Json.obj(
          "id" -> io.circe.Json.fromString("ask-12345678"),
          "file" -> io.circe.Json.fromString("/tmp/legacy.md"),
          "fileName" -> io.circe.Json.fromString("legacy.md"),
          "createdAt" -> io.circe.Json.fromLong(12345L),
          "mainSessionId" -> io.circe.Json.fromString(""),
          "kind" -> io.circe.Json.fromString("file")
        )
      )
    )
    os.write.over(dir / "index.json", legacyJson.spaces2)
    val reg = new AskSessionRegistry(root)
    assertEquals(reg.byId("ask-12345678").unsafeRunSync().map(_.fileName), Some("legacy.md"))
    assertEquals(reg.terminalOf("ask-12345678").unsafeRunSync(), None)
  }

  test("WsAskHandlers.askStatusJson encodes status fields and optional requestId") {
    val running = WsAskHandlers.askStatusJson(
      "ask-aabbccdd",
      requestId = Some("req-1"),
      status = "running",
      running = true,
      startedAt = 100L,
      lastActivityAt = 200L,
      activity = "Read",
      round = 2
    )
    assertEquals(running.hcursor.downField("type").as[String].toOption, Some("askStatus"))
    assertEquals(running.hcursor.downField("requestId").as[String].toOption, Some("req-1"))
    assertEquals(running.hcursor.downField("status").as[String].toOption, Some("running"))
    assertEquals(running.hcursor.downField("running").as[Boolean].toOption, Some(true))
    assertEquals(running.hcursor.downField("activity").as[String].toOption, Some("Read"))
    assertEquals(running.hcursor.downField("round").as[Int].toOption, Some(2))

    val failed = WsAskHandlers.askStatusJson(
      "ask-aabbccdd",
      status = "failed",
      reason = "LLM rate limit",
      endedAt = 500L
    )
    assertEquals(failed.hcursor.downField("requestId").focus, None)
    assertEquals(failed.hcursor.downField("status").as[String].toOption, Some("failed"))
    assertEquals(failed.hcursor.downField("reason").as[String].toOption, Some("LLM rate limit"))
  }

  test("AgentActor.queryAskStatusStay reports running, queued, and error details") {
    val root = tempRoot()
    val resources = SpecResources.mkResources(null, root, null).unsafeRunSync()
    val sid = "ask-deadbeef"
    val dummyRef: ActorRef[AgentCommand] = new ActorRef[AgentCommand]:
      val path: ActorPath = ActorPath("test", "ask")
      def !(msg: AgentCommand): IO[Unit] = IO.unit
      def ?[Reply](
        makeMsg: ActorRef[Reply] => AgentCommand,
        timeout: Option[scala.concurrent.duration.FiniteDuration]
      ): IO[Reply] = IO.raiseError(new UnsupportedOperationException("?"))
    resources.agentRegistry
      .update(
        _ + (sid -> AgentRecord(
          sessionId = sid,
          ref = dummyRef,
          kind = AgentKind.Root,
          rootSessionId = sid,
          lastActivityMs = 900L,
          turnStartedAt = 500L,
          currentToolName = Some("Grep")
        ))
      )
      .unsafeRunSync()

    val baseState = AgentState(sessionId = Some(sid))
    val runningState = baseState.copy(
      execution = baseState.execution.copy(
        status = AgentStatus.Processing,
        turnIdx = 3
      )
    )
    val d1 = Deferred.unsafe[IO, AgentCommand.AskActorStatus]
    val sameBehavior = IO.pure(nebflow.actor.Behaviors.stopped[AgentCommand])
    AgentActor.queryAskStatusStay(resources, runningState, d1)(sameBehavior).unsafeRunSync()
    val s1 = d1.get.unsafeRunSync()
    assertEquals(s1.running, true)
    assertEquals(s1.status, "running")
    assertEquals(s1.activity, "Grep")
    assertEquals(s1.round, 3)
    assertEquals(s1.startedAt, 500L)

    val errState = baseState.copy(
      execution = baseState.execution.copy(status = AgentStatus.Error("API key invalid"))
    )
    val d2 = Deferred.unsafe[IO, AgentCommand.AskActorStatus]
    AgentActor.queryAskStatusStay(resources, errState, d2)(sameBehavior).unsafeRunSync()
    val s2 = d2.get.unsafeRunSync()
    assertEquals(s2.running, false)
    assertEquals(s2.status, "failed")
    assertEquals(s2.reason, "API key invalid")
  }
