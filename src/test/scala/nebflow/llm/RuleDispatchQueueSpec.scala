package nebflow.llm

import cats.effect.testkit.TestControl
import cats.effect.{Deferred, IO}
import cats.syntax.all.*
import munit.CatsEffectSuite

import scala.concurrent.duration.*

class RuleDispatchQueueSpec extends CatsEffectSuite:
  private val cap = Map("a" -> 1, "b" -> 1)

  test("overflow is admitted before queueing") {
    for
      q <- RuleDispatchQueue.create
      result <- q.acquire("one", "r", List("a"), cap, 1.second).use { _ =>
        q.acquire("two", "r", List("a", "b"), cap, 1.second).use { p =>
          q.snapshot.map(s => (p, s._2))
        }
      }
    yield assertEquals(result, ("b", Nil))
  }

  test("timeout leaves no waiter or slot") {
    TestControl.executeEmbed(for
      q <- RuleDispatchQueue.create
      _ <- q.acquire("one", "r", List("a"), cap, 1.second).use { _ =>
        q.acquire("two", "r", List("a"), cap, 20.millis).use(_ => IO.unit).attempt.flatMap(r => IO(assert(r.isLeft)))
      }
      snapshot <- q.snapshot
    yield
      assertEquals(snapshot._2, Nil)
      assert(snapshot._1.values.forall(_.isEmpty)))
  }

  test("concurrent admission is serialized across read and write") {
    TestControl.executeEmbed(for
      entered <- Deferred[IO, Unit]
      proceed <- Deferred[IO, Unit]
      calls <- cats.effect.Ref.of[IO, Int](0)
      q <- RuleDispatchQueue.createWithHook(calls.updateAndGet(_ + 1).flatMap { n =>
        if n == 1 then entered.complete(()).void *> proceed.get else IO.unit
      })
      first <- q.admit("one", "r", List("a"), cap, 10.seconds).start
      _ <- entered.get
      second <- q.admit("two", "r", List("a"), cap, 10.seconds).start
      _ <- IO.sleep(1.millis)
      before <- calls.get
      _ <- proceed.complete(())
      a <- first.joinWithNever
      b <- second.joinWithNever
      s <- q.snapshot
      _ <- q.release("one") *> q.release("two")
    yield
      assertEquals(before, 1)
      assertEquals(a.direct, Some("a"))
      assertEquals(b.direct, None)
      assertEquals(s._1.getOrElse("a", Set.empty), Set("one"))
      assertEquals(s._2, List("two")))
  }

  test("handoff reserves slot for waiter before newcomer") {
    TestControl.executeEmbed(for
      arrived <- Deferred[IO, Unit]
      proceed <- Deferred[IO, Unit]
      calls <- cats.effect.Ref.of[IO, Int](0)
      settled <- Deferred[IO, Unit]
      releases <- cats.effect.Ref.of[IO, Int](0)
      q <- RuleDispatchQueue.createWithHook(
        IO.unit,
        calls.updateAndGet(_ + 1).flatMap { n =>
          if n == 3 then arrived.complete(()).void *> proceed.get else IO.unit
        },
        releases.updateAndGet(_ + 1).flatMap { n =>
          if n == 1 then proceed.complete(()).void *> settled.get else IO.unit
        }
      )
      _ <- q.admit("owner", "r", List("a"), cap, 10.seconds)
      waiter <- q.admit("waiter", "r", List("a"), cap, 10.seconds)
      before <- q.snapshot
      newcomer <- (q.admit("newcomer", "r", List("a"), cap, 10.seconds).flatTap(_ => settled.complete(()).void)).start
      _ <- arrived.get *> q.release("owner")
      newcomerAdmission <- newcomer.joinWithNever
      signal <- waiter.signal.tryGet
      after <- q.snapshot
      _ <- q.release("waiter") *> q.release("newcomer")
    yield
      assertEquals(before._2, List("waiter"))
      assertEquals(signal, Some(Right("a")))
      assertEquals(newcomerAdmission.direct, None)
      assertEquals(after._1.getOrElse("a", Set.empty), Set("waiter"))
      assertEquals(after._2, List("newcomer")))
  }

  test("FIFO admits queued actors in order") {
    TestControl.executeEmbed(for
      q <- RuleDispatchQueue.create
      owner <- q.acquire("one", "r", List("a"), cap, 10.seconds).allocated
      secondReady <- Deferred[IO, Unit]
      releaseSecond <- Deferred[IO, Unit]
      second <- q
        .acquire("two", "r", List("a"), cap, 10.seconds)
        .use(_ => secondReady.complete(()).void *> releaseSecond.get)
        .start
      _ <- IO.sleep(1.millis)
      thirdReady <- Deferred[IO, Unit]
      third <- q.acquire("three", "r", List("a"), cap, 10.seconds).use(_ => thirdReady.complete(()).void).start
      _ <- IO.sleep(1.millis)
      queued <- q.snapshot
      _ <- owner._2
      _ <- secondReady.get
      mid <- q.snapshot
      _ <- releaseSecond.complete(())
      _ <- thirdReady.get
      _ <- second.joinWithNever *> third.joinWithNever
    yield
      assertEquals(queued._2, List("two", "three"))
      assertEquals(mid._1.getOrElse("a", Set.empty), Set("two")))
  }

  test("handoff followed by cancellation gives the slot to the next waiter") {
    TestControl.executeEmbed(for
      q <- RuleDispatchQueue.create
      owner <- q.acquire("one", "r", List("a"), cap, 10.seconds).allocated
      acquired <- Deferred[IO, Unit]
      second <- q.acquire("two", "r", List("a"), cap, 10.seconds).use(_ => acquired.complete(()) *> IO.never).start
      _ <- IO.sleep(1.millis)
      thirdReady <- Deferred[IO, Unit]
      third <- q.acquire("three", "r", List("a"), cap, 10.seconds).use(_ => thirdReady.complete(()).void).start
      _ <- IO.cede *> owner._2 *> acquired.get *> second.cancel *> thirdReady.get *> third.joinWithNever
      s <- q.snapshot
    yield
      assertEquals(s._2, Nil)
      assert(s._1.values.forall(_.isEmpty)))
  }

  test("cancelled waiter is removed") {
    TestControl.executeEmbed(for
      q <- RuleDispatchQueue.create
      owner <- q.acquire("one", "r", List("a"), cap, 10.seconds).allocated
      waiter <- q.acquire("two", "r", List("a"), cap, 10.seconds).use(_ => IO.unit).start
      _ <- IO.sleep(1.millis)
      before <- q.snapshot
      _ <- waiter.cancel
      after <- q.snapshot
      _ <- owner._2
      s <- q.snapshot
    yield
      assertEquals(before._2, List("two"))
      assertEquals(after._2, Nil)
      assertEquals(s._2, Nil)
      assert(s._1.values.forall(_.isEmpty)))
  }

  test("timeout wins before release without leaving a reservation") {
    TestControl.executeEmbed(for
      q <- RuleDispatchQueue.create
      owner <- q.acquire("one", "r", List("a"), cap, 10.seconds).allocated
      waiter <- q.acquire("two", "r", List("a"), cap, 1.second).use(_ => IO.unit).attempt.start
      _ <- IO.sleep(2.seconds)
      outcome <- waiter.joinWithNever
      _ <- owner._2
      snapshot <- q.snapshot
    yield
      assert(outcome.isLeft)
      assertEquals(snapshot._2, Nil)
      assert(snapshot._1.values.forall(_.isEmpty)))
  }

  test("handoff before deadline succeeds") {
    TestControl.executeEmbed(for
      q <- RuleDispatchQueue.create
      owner <- q.acquire("one", "r", List("a"), cap, 10.seconds).allocated
      ready <- Deferred[IO, String]
      waiter <- q.acquire("two", "r", List("a"), cap, 5.seconds).use(p => ready.complete(p).void).start
      _ <- IO.cede *> owner._2
      result <- ready.get
      _ <- waiter.joinWithNever
      snapshot <- q.snapshot
    yield
      assertEquals(result, "a")
      assert(snapshot._1.values.forall(_.isEmpty)))
  }

  test("handoff rejects an expired waiter before it starts waiting") {
    TestControl.executeEmbed(for
      q <- RuleDispatchQueue.create
      _ <- q.admit("one", "r", List("a"), cap, 10.seconds)
      b <- q.admit("two", "r", List("a"), cap, 1.second)
      _ <- IO.sleep(2.seconds) *> q.release("one")
      verdict <- b.signal.get
      snapshot <- q.snapshot
      later <- q.await(b).attempt
    yield
      assertEquals(verdict, Left("timeout"))
      assertEquals(snapshot._2, Nil)
      assert(snapshot._1.values.forall(_.isEmpty))
      assert(later.isLeft))
  }

  test("await after removal observes completed rejection and leaves no residue") {
    TestControl.executeEmbed(for
      q <- RuleDispatchQueue.create
      _ <- q.admit("one", "r", List("a"), cap, 10.seconds)
      b <- q.admit("two", "r", List("a"), cap, 1.second)
      _ <- IO.sleep(2.seconds) *> q.release("one")
      result <- q.await(b).attempt
      _ <- IO.sleep(2.seconds)
      s <- q.snapshot
    yield
      assert(result.isLeft)
      assertEquals(s._2, Nil)
      assert(s._1.values.forall(_.isEmpty)))
  }

  test("invalid queue seconds fail parsing") {
    import nebflow.llm.rules.ModelRuleDsl
    assert(ModelRuleDsl.parse("rule a { queue-seconds 3601 }").isLeft)
    assert(ModelRuleDsl.parse("rule a { queue-seconds -1 }").isLeft)
    assert(ModelRuleDsl.parse("rule a { queue-seconds x }").isLeft)
    assert(ModelRuleDsl.parse("rule a { queue-seconds 0 }").isRight)
  }

  test("zero timeout rejects without queueing") {
    for
      q <- RuleDispatchQueue.create
      _ <- q.acquire("one", "r", List("a"), cap, 1.second).use { _ =>
        q.acquire("two", "r", List("a"), cap, Duration.Zero)
          .use(_ => IO.unit)
          .attempt
          .flatMap(r => IO(assert(r.isLeft)))
      }
      snapshot <- q.snapshot
    yield assertEquals(snapshot._2, Nil)
  }
