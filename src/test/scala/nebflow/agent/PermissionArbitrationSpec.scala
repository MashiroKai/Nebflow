package nebflow.agent

import cats.effect.{Deferred, IO, Ref}
import cats.effect.testkit.TestControl
import cats.syntax.all.*
import io.circe.Json
import munit.CatsEffectSuite
import nebflow.actor.*

import scala.concurrent.duration.*

/** Production hub and boot entry points; only persistence and effects are replaced. */
class PermissionArbitrationSpec extends CatsEffectSuite:
  import PermissionPorts.*

  private def request(id: String, reply: Deferred[IO, Boolean], deadline: Long = 10000L) =
    InteractionRequest(
      requestId = id,
      kind = InteractionKind.Permission,
      payload = Json.obj("type" -> Json.fromString("askPermission")),
      reply = InteractionReply.PermissionReply(reply),
      rootSessionId = "root",
      sourceAgent = "test",
      sourceSession = "source",
      deadline = Some(deadline)
    )

  private final class MemoryStore(
    rows: Ref[IO, Vector[Stored]],
    openEntered: Deferred[IO, Unit],
    releaseOpen: Deferred[IO, Unit],
    failOpen: Boolean
  ) extends Store:
    def open(req: InteractionRequest, generation: Long): IO[Stored] =
      openEntered.complete(()).void *> releaseOpen.get *>
        (if failOpen then IO.raiseError(new RuntimeException("open failed"))
         else rows.modify { current =>
           current.find(r => r.request.requestId == req.requestId && r.generation == generation) match
             case Some(existing) => (current, existing)
             case None =>
               val row = Stored(req, generation, None, effectsDone = false)
               (current :+ row, row)
         })
    def close(id: String, generation: Long, winner: String): IO[Terminal] =
      rows.modify { current =>
        val index = current.indexWhere(r => r.request.requestId == id && r.generation == generation)
        if index < 0 then (current, Left(new IllegalStateException("no open row")))
        else
          val row = current(index)
          val terminal = row.terminal.getOrElse(Terminal(id, generation, 1L, winner))
          (current.updated(index, row.copy(terminal = Some(terminal))), Right(terminal))
      }.flatMap(IO.fromEither)
    def recover: IO[List[Stored]] = rows.get.map(_.toList)
    def markEffectsDone(eventId: String): IO[Unit] = rows.update(_.map { row =>
      if row.terminal.exists(_.eventId == eventId) then row.copy(effectsDone = true) else row
    })

  private final class MemoryEffects(events: Ref[IO, Vector[(String, String)]]) extends Effects:
    def opened(req: InteractionRequest): IO[Unit] = events.update(_ :+ ("open" -> req.requestId))
    def closed(t: Terminal): IO[Unit] = events.update(_ :+ ("close" -> t.eventId))
    def audit(t: Terminal): IO[Unit] = events.update(_ :+ ("audit" -> t.eventId))
    def frame(t: Terminal): IO[Unit] = events.update(_ :+ ("frame" -> t.eventId))
    def openingIntent(id: String, generation: Long, intent: String): IO[Unit] =
      events.update(_ :+ ("opening-intent" -> s"$id:$generation:$intent"))

  private final case class Fixture(
    system: ActorSystem,
    hub: ActorRef[InteractionHubCommand],
    rows: Ref[IO, Vector[Stored]],
    events: Ref[IO, Vector[(String, String)]],
    entered: Deferred[IO, Unit],
    release: Deferred[IO, Unit],
    ports: PermissionPorts
  )

  private def fixture(failOpen: Boolean = false): IO[Fixture] = for
    rows <- Ref.of[IO, Vector[Stored]](Vector.empty)
    events <- Ref.of[IO, Vector[(String, String)]](Vector.empty)
    entered <- Deferred[IO, Unit]
    release <- Deferred[IO, Unit]
    store = new MemoryStore(rows, entered, release, failOpen)
    ports = PermissionPorts(store, new MemoryEffects(events))
    system = ActorSystem("permission-arbitration")
    hub <- system.spawn(InteractionHub(permissionPorts = Some(ports)), "hub")
  yield Fixture(system, hub, rows, events, entered, release, ports)

  private def answer(hub: ActorRef[InteractionHubCommand], id: String, approved: Boolean): IO[Unit] =
    hub ! InteractionHubCommand.Answered(
      InteractionAnswered(id, "root", Json.obj("approved" -> Json.fromBoolean(approved)))
    )

  private def barrier(hub: ActorRef[InteractionHubCommand]): IO[Unit] =
    hub.?[Unit](InteractionHubCommand.PermissionBarrier.apply)

  for
    intent <- List("approve", "deny", "withdraw", "timeout")
    fails <- List(false, true)
  do
    test(s"Opening: $intent before ${if fails then "failed" else "successful"} durable open") {
      val program = for
        f <- fixture(fails)
        waiter <- Deferred[IO, Boolean]
        opened <- Deferred[IO, Either[String, Unit]]
        _ <- f.hub ! InteractionHubCommand.OpenPermission(request(s"opening-$intent-$fails", waiter), 1L, opened)
        _ <- f.entered.get
        id = s"opening-$intent-$fails"
        _ <- intent match
          case "approve" => answer(f.hub, id, true)
          case "deny" => answer(f.hub, id, false)
          case "withdraw" => f.hub ! InteractionHubCommand.CloseRequest(id)
          case _ => IO.sleep(11.seconds)
        _ <- barrier(f.hub)
        before <- f.events.get
        _ = assert(!before.exists(_._1 == "open"), "开单落盘前不能展示卡")
        _ <- f.release.complete(())
        openResult <- opened.get
        _ <- barrier(f.hub)
        rows <- f.rows.get
        events <- f.events.get
        result <- waiter.tryGet
        _ = if fails then
          assert(openResult.isLeft, "开单失败必须返回等待方")
          assert(rows.isEmpty)
          assert(result.isEmpty)
          assert(events.exists(_._1 == "opening-intent"), "先到意图必须留审计")
        else
          assert(openResult.isRight)
          assertEquals(rows.count(_.terminal.nonEmpty), 1)
          assertEquals(result, Some(intent == "approve"))
        _ <- f.system.stopAll
      yield ()
      TestControl.executeEmbed(program)
    }

  test("actual deadline on virtual clock reaches the real waiter and durable terminal") {
    val program = for
      f <- fixture()
      _ <- f.release.complete(())
      waiter <- Deferred[IO, Boolean]
      opened <- Deferred[IO, Either[String, Unit]]
      _ <- f.hub ! InteractionHubCommand.OpenPermission(request("clock", waiter), 1L, opened)
      _ <- opened.get
      _ <- IO.sleep(9.seconds)
      before <- waiter.tryGet
      _ = assertEquals(before, None)
      _ <- IO.sleep(2.seconds)
      result <- waiter.get
      _ <- barrier(f.hub)
      rows <- f.rows.get
      _ = assertEquals(result, false)
      _ = assertEquals(rows.head.terminal.map(_.winner), Some("timeout"))
      _ <- f.system.stopAll
    yield ()
    TestControl.executeEmbed(program)
  }

  test("duplicate opens and closes have one durable open and one terminal winner") {
    val program = for
      f <- fixture()
      _ <- f.release.complete(())
      waiter <- Deferred[IO, Boolean]
      first <- Deferred[IO, Either[String, Unit]]
      second <- Deferred[IO, Either[String, Unit]]
      req = request("duplicate", waiter)
      _ <- f.hub ! InteractionHubCommand.OpenPermission(req, 1L, first)
      _ <- first.get
      _ <- f.hub ! InteractionHubCommand.OpenPermission(req, 1L, second)
      _ <- second.get
      _ <- answer(f.hub, "duplicate", true)
      _ <- waiter.get
      _ <- f.hub ! InteractionHubCommand.CloseRequest("duplicate")
      _ <- answer(f.hub, "duplicate", false)
      _ <- barrier(f.hub)
      rows <- f.rows.get
      _ = assertEquals(rows.size, 1)
      _ = assertEquals(rows.head.terminal.map(_.winner), Some("approved"))
      _ <- f.system.stopAll
    yield ()
    TestControl.executeEmbed(program)
  }

  test("recovery keeps original deadline, allows answer and does not complete deceased waiter") {
    val program = for
      f <- fixture()
      _ <- f.release.complete(())
      oldWaiter <- Deferred[IO, Boolean]
      req = request("recover-live", oldWaiter, deadline = 10000L)
      _ <- f.ports.store.open(req, 1L)
      ledger = new PendingAskLedger(os.temp.dir() / "pending.json", permissionPorts = Some(f.ports))
      _ <- IO(ledger.attachReinstallSink(f.hub))
      _ <- IO.sleep(5.seconds)
      report <- ledger.bootReconcile(_ => IO.unit, (_, _) => IO.unit)
      _ = assertEquals(report.dbReinstalled, 1)
      _ <- answer(f.hub, "recover-live", true)
      _ <- barrier(f.hub)
      rows <- f.rows.get
      old <- oldWaiter.tryGet
      _ = assertEquals(old, None)
      _ = assertEquals(rows.head.request.deadline, Some(10000L))
      _ = assertEquals(rows.head.terminal.map(_.winner), Some("approved"))
      _ <- f.system.stopAll
    yield ()
    TestControl.executeEmbed(program)
  }

  test("recovery does not renew deadline and expires the reinstalled card at original time") {
    val program = for
      f <- fixture()
      _ <- f.release.complete(())
      old <- Deferred[IO, Boolean]
      _ <- f.ports.store.open(request("recover-expire", old, 10000L), 1L)
      ledger = new PendingAskLedger(os.temp.dir() / "pending.json", permissionPorts = Some(f.ports))
      _ <- IO(ledger.attachReinstallSink(f.hub))
      _ <- IO.sleep(7.seconds)
      report <- ledger.bootReconcile(_ => IO.unit, (_, _) => IO.unit)
      _ = assertEquals(report.dbReinstalled, 1)
      _ <- IO.sleep(4.seconds)
      _ <- barrier(f.hub)
      rows <- f.rows.get
      _ = assertEquals(rows.head.terminal.map(_.winner), Some("timeout"))
      original <- old.tryGet
      _ = assertEquals(original, None)
      _ <- f.system.stopAll
    yield ()
    TestControl.executeEmbed(program)
  }

  test("competing close is suspended while terminal writer holds the arbitration lock") {
    // The probe brackets the real production lock, not a substitute state machine.
    // tick runs only runnable work and does not advance the virtual deadline.
    for
      holderInside <- Deferred[IO, Unit]
      releaseHolder <- Deferred[IO, Unit]
      waiterStarted <- Deferred[IO, Unit]
      joinCompleted <- Deferred[IO, Unit]
      holderReleased <- Deferred[IO, Unit]
      program = for
        f <- fixture()
        _ <- f.release.complete(())
        waiter <- Deferred[IO, Boolean]
        opened <- Deferred[IO, Either[String, Unit]]
        _ <- f.ports.installArbitrationProbe(
          PermissionPorts.ArbitrationProbe(
            onHolderInside = holderInside.complete(()).void *> releaseHolder.get *> holderReleased.complete(()).void,
            onWaiterStarted = waiterStarted.complete(()).void
          )
        )
        _ <- f.hub ! InteractionHubCommand.OpenPermission(request("locked", waiter), 1L, opened)
        _ <- opened.get
        holder <- f.hub.?[Unit](reply => InteractionHubCommand.PermissionDecide("locked", "approved", reply)).start
        _ <- holderInside.get
        competitor <- f.hub.?[Unit](reply => InteractionHubCommand.PermissionDecide("locked", "withdrawn", reply)).start
        _ <- waiterStarted.get
        observer <- (competitor.join *> joinCompleted.complete(()).void).start
        _ <- holder.joinWithNever *> observer.joinWithNever
        _ <- f.system.stopAll
      yield ()
      control <- TestControl.execute(program)
      _ <- control.tick
      entered <- holderInside.tryGet
      started <- waiterStarted.tryGet
      joined <- joinCompleted.tryGet
      released <- holderReleased.tryGet
      result <- control.results
      _ = assertEquals(entered, Some(()), "持有者必须已进入临界区")
      _ = assertEquals(started, Some(()), "竞争者必须已启动")
      _ = assertEquals(joined, None, "静默后竞争者的 join 不得完成")
      _ = assertEquals(released, None, "持有者仍停在临界区闸门")
      _ = assertEquals(result, None)
      _ <- releaseHolder.complete(())
      _ <- control.tick
      completed <- control.results
      _ = assert(completed.nonEmpty, "放行后双方必须结束")
    yield ()
  }

  test("MCP permission persists deadline and returns the approved answer through hub") {
    val program = for
      f <- fixture()
      _ <- f.release.complete(())
      waiter <- Deferred[IO, nebflow.shared.McpPermissionAnswer]
      opened <- Deferred[IO, Either[String, Unit]]
      req = InteractionRequest(
        requestId = "mcp-approved",
        kind = InteractionKind.McpPermission,
        payload = Json.obj("type" -> Json.fromString("mcpPermission")),
        reply = InteractionReply.McpPermissionReply(waiter),
        rootSessionId = "root",
        sourceAgent = "test",
        sourceSession = "source",
        deadline = Some(10000L)
      )
      _ <- f.hub ! InteractionHubCommand.OpenPermission(req, 1L, opened)
      _ <- opened.get
      _ <- answer(f.hub, "mcp-approved", true)
      result <- waiter.get
      _ <- barrier(f.hub)
      rows <- f.rows.get
      _ = assert(result.approved)
      _ = assertEquals(rows.head.request.deadline, Some(10000L))
      _ = assertEquals(rows.head.terminal.map(_.winner), Some("approved"))
      _ <- f.system.stopAll
    yield ()
    TestControl.executeEmbed(program)
  }

  test("production bounded waiter returns hub winner rather than a fabricated timeout") {
    val program = for
      f <- fixture()
      _ <- f.release.complete(())
      waiter <- Deferred[IO, Boolean]
      opened <- Deferred[IO, Either[String, Unit]]
      _ <- f.hub ! InteractionHubCommand.OpenPermission(request("waiter-winner", waiter), 1L, opened)
      _ <- opened.get
      // The production waiting primitive must request timeout arbitration and await the hub receipt.
      result <- AgentCore.awaitPermissionDecisionArbitrated(waiter, 10000L, f.hub, "waiter-winner").start
      _ <- IO.sleep(9.seconds)
      _ <- answer(f.hub, "waiter-winner", true)
      outcome <- result.joinWithNever
      _ <- barrier(f.hub)
      rows <- f.rows.get
      _ = assertEquals(outcome, AgentCore.PermissionWaitOutcome.Answered(true))
      _ = assertEquals(rows.head.terminal.map(_.winner), Some("approved"))
      _ <- f.system.stopAll
    yield ()
    TestControl.executeEmbed(program)
  }

  test("production bounded waiter returns the hub's actual timeout after virtual deadline") {
    val program = for
      f <- fixture()
      _ <- f.release.complete(())
      waiter <- Deferred[IO, Boolean]
      opened <- Deferred[IO, Either[String, Unit]]
      _ <- f.hub ! InteractionHubCommand.OpenPermission(request("waiter-timeout", waiter), 1L, opened)
      _ <- opened.get
      result <- AgentCore.awaitPermissionDecisionArbitrated(waiter, 10000L, f.hub, "waiter-timeout").start
      _ <- IO.sleep(11.seconds)
      outcome <- result.joinWithNever
      rows <- f.rows.get
      _ = assertEquals(outcome, AgentCore.PermissionWaitOutcome.TimedOut(10000L))
      _ = assertEquals(rows.head.terminal.map(_.winner), Some("timeout"))
      _ <- f.system.stopAll
    yield ()
    TestControl.executeEmbed(program)
  }

  test("recovery retries unfinished terminal effects using the same stable event ID") {
    val program = for
      rows <- Ref.of[IO, Vector[Stored]](Vector.empty)
      events <- Ref.of[IO, Vector[(String, String)]](Vector.empty)
      entered <- Deferred[IO, Unit]
      release <- Deferred[IO, Unit]
      _ <- release.complete(())
      failOnce <- Ref.of[IO, Boolean](true)
      store = new MemoryStore(rows, entered, release, false)
      effects = new Effects:
        def opened(req: InteractionRequest): IO[Unit] = IO.unit
        def closed(t: Terminal): IO[Unit] = events.update(_ :+ ("close" -> t.eventId))
        def audit(t: Terminal): IO[Unit] = events.update(_ :+ ("audit" -> t.eventId))
        def frame(t: Terminal): IO[Unit] =
          events.update(_ :+ ("frame" -> t.eventId)) *>
            failOnce.getAndSet(false).flatMap { fail =>
              if fail then IO.raiseError(new RuntimeException("frame unavailable")) else IO.unit
            }
        def openingIntent(id: String, generation: Long, intent: String): IO[Unit] = IO.unit
      ports = PermissionPorts(store, effects)
      old <- Deferred[IO, Boolean]
      _ <- store.open(request("effects-retry", old), 7L)
      terminal <- store.close("effects-retry", 7L, "timeout")
      ledger = new PendingAskLedger(os.temp.dir() / "pending.json", permissionPorts = Some(ports))
      _ <- ledger.bootReconcile(_ => IO.unit, (_, _) => IO.unit).attempt
      afterFailure <- rows.get
      _ = assertEquals(afterFailure.head.terminal, Some(terminal), "终态已落盘不可回滚")
      _ = assertEquals(afterFailure.head.effectsDone, false, "副作用失败不得标完成")
      _ <- ledger.bootReconcile(_ => IO.unit, (_, _) => IO.unit)
      afterRetry <- rows.get
      observed <- events.get
      oldResult <- old.tryGet
      _ = assertEquals(afterRetry.head.terminal, Some(terminal))
      _ = assertEquals(afterRetry.head.effectsDone, true)
      _ = assertEquals(oldResult, None, "重启后不能声称送达旧等待方")
      _ = assert(observed.count(_ == ("frame" -> terminal.eventId)) >= 2)
      _ = assert(observed.filter(_._1 == "audit").forall(_._2 == terminal.eventId))
      _ = assert(observed.exists(_ == ("close" -> terminal.eventId)))
    yield ()
    TestControl.executeEmbed(program)
  }

  test("terminal committed before lost receipt is recovered without completing old waiter") {
    val program = for
      f <- fixture()
      _ <- f.release.complete(())
      oldWaiter <- Deferred[IO, Boolean]
      req = request("lost-receipt", oldWaiter)
      _ <- f.ports.store.open(req, 1L)
      terminal <- f.ports.store.close(req.requestId, 1L, "approved")
      // Crash after terminal append and before waiter or external effects.
      ledger = new PendingAskLedger(os.temp.dir() / "pending.json", permissionPorts = Some(f.ports))
      report <- ledger.bootReconcile(_ => IO.unit, (_, _) => IO.unit)
      rows <- f.rows.get
      events <- f.events.get
      old <- oldWaiter.tryGet
      _ = assertEquals(old, None)
      _ = assert(rows.head.effectsDone)
      _ = assertEquals(report.dbReinstalled, 0)
      _ = assert(events.contains("close" -> terminal.eventId))
      _ = assert(events.contains("audit" -> terminal.eventId))
      _ = assert(events.contains("frame" -> terminal.eventId))
      _ <- ledger.bootReconcile(_ => IO.unit, (_, _) => IO.unit)
      after <- f.rows.get
      _ = assertEquals(after.size, 1)
      _ = assertEquals(after.head.terminal, Some(terminal))
      _ <- f.system.stopAll
    yield ()
    TestControl.executeEmbed(program)
  }
