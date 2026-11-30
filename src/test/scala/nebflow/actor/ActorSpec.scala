package nebflow.actor

import cats.effect.{IO, Ref}
import cats.syntax.all.*
import munit.CatsEffectSuite

import scala.concurrent.duration.*

class ActorSpec extends CatsEffectSuite:

  test("cancel during spawn publication leaves no unreturned actor") {
    cats.effect.testkit.TestControl.executeEmbed {
      for
        entered <- cats.effect.Deferred[IO, Unit]
        gate <- cats.effect.Deferred[IO, Unit]
        cancelStarted <- cats.effect.Deferred[IO, Unit]
        releases <- Ref.of[IO, Int](0)
        system = ActorSystem("publish-cancel").asInstanceOf[LocalActorSystem]
        _ = system.afterSpawnFiberStarted = entered.complete(()).void *> gate.get
        spawn <- system
          .spawn(
            Behaviors.receiveMessage[String](_ => IO.pure(Behaviors.stopped)),
            "child",
            onTerminate = releases.update(_ + 1)
          )
          .start
        _ <- entered.get
        cancel <- (cancelStarted.complete(()).void *> spawn.cancel).start
        _ <- cancelStarted.get *> IO.cede *> gate.complete(())
        _ <- cancel.join
        result <- spawn.join
        owned <- system.ownedActors
        releaseCount <- releases.get
        _ <- system.stopAll
      yield result match
        case cats.effect.kernel.Outcome.Succeeded(ref) =>
          assert(owned.nonEmpty, "returned actor must be registered")
        case _ =>
          assert(owned.isEmpty, "unreturned canceled spawn must not leave an actor registered")
          assertEquals(releaseCount, 1, "unreturned actor must terminate")
    }
  }

  test("ticket release precedes real watcher notification") {
    for
      entered <- cats.effect.Deferred[IO, Unit]
      gate <- cats.effect.Deferred[IO, Unit]
      notified <- cats.effect.Deferred[IO, Unit]
      first <- cats.effect.Deferred[IO, String]
      count <- Ref.of[IO, Int](0)
      system = new LocalActorSystem("ticket-watch", afterNotifyWatchers = first.complete("notify").void)
      target <- system.spawnWithTicket(
        Behaviors.receiveMessage[String](_ => IO.pure(Behaviors.stopped)),
        "target",
        onTerminate = first.complete("release").void *> entered.complete(()).void *> gate.get *> count.update(_ + 1)
      )
      watcher <- system.spawn(
        new Behavior[String]:
          def receive(ctx: ActorContext[String], msg: String): IO[Behavior[String]] = IO.pure(this)
          override def onSignal(ctx: ActorContext[String], signal: SystemSignal): IO[Behavior[String]] =
            notified.complete(()).void.as(this)
        ,
        "watcher"
      )
      _ <- system.watch(watcher.path, target.path)
      stop <- system.stop(target).start
      winner <- first.get.timeoutTo(
        20.seconds,
        IO.raiseError(new RuntimeException("real IO did not complete within budget"))
      )
      _ <- gate.complete(())
      _ <- stop.joinWithNever.timeout(20.seconds)
      _ <- entered.get.timeout(20.seconds) *> notified.get.timeout(20.seconds)
      calls <- count.get
      _ <- system.stopAll
    yield
      assertEquals(winner, "release", "ticket release must precede watcher notification")
      assertEquals(calls, 1, "ticket terminal effect must run exactly once")
  }

  test("ticketed terminal effect never invokes the legacy name release") {
    val system = ActorSystem("ticket-release").asInstanceOf[LocalActorSystem]
    for
      legacy <- Ref.of[IO, Int](0)
      ticket <- Ref.of[IO, Int](0)
      _ = system.providerSlotRelease = _ => legacy.update(_ + 1)
      ref <- system.spawnWithTicket(
        Behaviors.receiveMessage[String](_ => IO.pure(Behaviors.stopped)),
        "same-name",
        onTerminate = ticket.update(_ + 1)
      )
      _ <- system.stop(ref)
      legacyCalls <- legacy.get
      ticketCalls <- ticket.get
    yield
      assertEquals(ticketCalls, 1, "ticket effect runs once")
      assertEquals(legacyCalls, 0, "ticketed actor must not invoke name release")
  }

  test("ordinary spawn with an explicit terminal effect retains name release") {
    val system = ActorSystem("legacy-release").asInstanceOf[LocalActorSystem]
    for
      legacy <- Ref.of[IO, Int](0)
      terminal <- Ref.of[IO, Int](0)
      _ = system.providerSlotRelease = _ => legacy.update(_ + 1)
      ref <- system.spawn(
        Behaviors.receiveMessage[String](_ => IO.pure(Behaviors.stopped)),
        "legacy",
        onTerminate = terminal.update(_ + 1)
      )
      _ <- system.stop(ref)
      legacyCalls <- legacy.get
      terminalCalls <- terminal.get
    yield
      assertEquals(terminalCalls, 1)
      assertEquals(legacyCalls, 1, "ordinary explicit terminal effect must retain name release")
  }

  test("optional terminal effect runs once on stop") {
    val system = ActorSystem("test-device")
    for
      releases <- Ref.of[IO, Int](0)
      ref <- system.spawn(
        Behaviors.receiveMessage[String](_ => IO.pure(Behaviors.stopped)),
        "terminal-effect",
        onTerminate = releases.update(_ + 1)
      )
      _ <- system.stop(ref)
      count <- releases.get
    yield assertEquals(count, 1)
  }

  // ============================================================
  // Basic lifecycle: spawn → send message → receive → stop
  // ============================================================

  test("actor receives and processes a message") {
    val system = ActorSystem("test-device")
    for
      received <- Ref.of[IO, Option[String]](None)
      ref <- system.spawn(
        Behaviors.receiveMessage[String] { msg =>
          received.set(Some(msg)).as(Behaviors.stopped)
        },
        "test-actor"
      )
      _ <- ref ! "hello"
      _ <- IO.sleep(100.millis)
      result <- received.get
      _ <- system.stopAll
    yield assertEquals(result, Some("hello"))
  }

  // ============================================================
  // State machine: behavior chaining carries state
  // ============================================================

  test("actor state machine transitions through behaviors") {
    val system = ActorSystem("test-device")
    sealed trait Cmd
    case class Add(n: Int) extends Cmd
    case class Get(replyTo: ActorRef[Int]) extends Cmd

    def counter(value: Int): Behavior[Cmd] =
      Behaviors.receiveMessage {
        case Add(n) => IO.pure(counter(value + n))
        case Get(r) => (r ! value) *> IO.pure(counter(value))
      }

    for
      ref <- system.spawn(counter(0), "counter")
      _ <- ref ! Add(5)
      _ <- ref ! Add(3)
      result <- ref ? (Get(_), Some(5.seconds))
      _ <- system.stopAll
    yield assertEquals(result, 8)
  }

  // ============================================================
  // forkTurn + cancelCurrentTurn
  // ============================================================

  test("forkTurn runs IO and cancelCurrentTurn stops it") {
    val system = ActorSystem("test-device")
    sealed trait Cmd
    case object Start extends Cmd
    case object Interrupt extends Cmd
    case class Done(value: String) extends Cmd

    def behavior(completed: Ref[IO, Boolean]): Behavior[Cmd] =
      Behaviors.setup { ctx =>
        IO.pure(Behaviors.receiveMessage[Cmd] {
          case Start =>
            ctx
              .forkTurn(
                IO.sleep(10.seconds) *> completed.set(true) *> (ctx.self ! Done("finished"))
              )
              .as(
                Behaviors.receiveMessage[Cmd] {
                  case Done(_) => IO.pure(Behaviors.stopped)
                  case Interrupt => IO.pure(Behaviors.stopped)
                  case Start => IO.pure(Behaviors.stopped)
                }
              )
          case Interrupt =>
            ctx.cancelCurrentTurn().as(Behaviors.stopped)
          case Done(_) => IO.pure(Behaviors.stopped)
        })
      }

    for
      completed <- Ref.of[IO, Boolean](false)
      ref <- system.spawn(behavior(completed), "fork-test")
      _ <- ref ! Start
      _ <- IO.sleep(50.millis)
      _ <- ref ! Interrupt
      _ <- IO.sleep(100.millis)
      wasCompleted <- completed.get
      _ <- system.stopAll
    yield assert(!wasCompleted, "IO work should have been cancelled before completing")
  }

  // ============================================================
  // Ask pattern: send message with reply-to, get response
  // ============================================================

  test("ask pattern returns reply") {
    val system = ActorSystem("test-device")
    sealed trait Cmd
    case class Ping(replyTo: ActorRef[String]) extends Cmd

    val pong = Behaviors.receiveMessage[Cmd] { case Ping(r) =>
      (r ! "pong") *> IO.pure(Behaviors.stopped)
    }

    for
      ref <- system.spawn(pong, "ping-pong")
      result <- ref ? (Ping(_), Some(5.seconds))
      _ <- system.stopAll
    yield assertEquals(result, "pong")
  }

  // ============================================================
  // Error handling: actor survives message processing errors
  // ============================================================

  test("actor resumes after error in message processing") {
    val system = ActorSystem("test-device")
    for
      count <- Ref.of[IO, Int](0)
      ref <- system.spawn(
        Behaviors.receiveMessage[String] { msg =>
          if msg == "boom" then IO.raiseError(new RuntimeException("deliberate"))
          else count.update(_ + 1).as(Behaviors.stopped)
        },
        "error-test"
      )
      _ <- ref ! "boom"
      _ <- IO.sleep(50.millis)
      _ <- ref ! "ok"
      _ <- IO.sleep(50.millis)
      finalCount <- count.get
      _ <- system.stopAll
    yield assertEquals(finalCount, 1)
    end for
  }

  // ============================================================
  // Regression: ref ! msg returns IO[Unit] — wrapping in IO(...) silently discards it
  // ============================================================

  test("ref ! msg delivers when used directly as IO[Unit] (not wrapped in IO(...))") {
    val system = ActorSystem("test-device")
    def listener(received: Ref[IO, List[String]]): Behavior[String] =
      Behaviors.receiveMessage[String] { msg =>
        received.update(_ :+ msg).as(listener(received))
      }
    for
      received <- Ref.of[IO, List[String]](Nil)
      ref <- system.spawn(listener(received), "delivery-test")
      // This mirrors the production routeToAgent pattern: a function
      // ActorRef[Msg] => IO[Unit] that must return ref ! msg directly.
      // Writing IO(ref ! msg) instead would trigger Scala value-discarding,
      // producing IO(()) — a no-op that never delivers the message.
      routeToActor: (String => IO[Unit]) = msg => ref ! msg
      _ <- routeToActor("first")
      _ <- routeToActor("second")
      _ <- IO.sleep(100.millis)
      messages <- received.get
      _ <- system.stopAll
    yield assertEquals(messages, List("first", "second"))
  }

end ActorSpec
