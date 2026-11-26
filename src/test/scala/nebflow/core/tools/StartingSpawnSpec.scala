package nebflow.core.tools

import cats.effect.{IO, Ref}
import munit.CatsEffectSuite

class StartingSpawnSpec extends CatsEffectSuite:
  test("persist starting before spawn and running afterwards") {
    for
      events <- Ref.of[IO, List[String]](Nil)
      add = (s: String) => events.update(_ :+ s)
      value <- StartingSpawn.run(add("starting"), add("spawn").as(42), add("running"), _ => add("failed"))
      seen <- events.get
    yield
      assertEquals(value, 42)
      assertEquals(seen, List("starting", "spawn", "running"))
  }

  test("a failed starting write prevents spawn") {
    for
      spawned <- Ref.of[IO, Boolean](false)
      outcome <- StartingSpawn.run(IO.raiseError(new Exception("write")), spawned.set(true), IO.unit, _ => IO.unit).attempt
      didSpawn <- spawned.get
    yield
      assert(outcome.isLeft)
      assertEquals(didSpawn, false)
  }

  test("running write retries once then reports degradation without stopping spawned actor") {
    for
      attempts <- Ref.of[IO, Int](0)
      degraded <- Ref.of[IO, Boolean](false)
      value <- StartingSpawn.run(IO.unit, IO.pure(42),
        attempts.update(_ + 1) *> IO.raiseError[Unit](new Exception("disk")), _ => IO.unit,
        _ => degraded.set(true))
      count <- attempts.get
      reported <- degraded.get
    yield
      assertEquals(value, 42)
      assertEquals(count, 2)
      assert(reported)
  }

  test("spawn failure records failed without hiding the original error") {
    for
      reason <- Ref.of[IO, Option[String]](None)
      outcome <- StartingSpawn.run(IO.unit, IO.raiseError[Unit](new Exception("spawn")), IO.unit,
        message => reason.set(Some(message))).attempt
      recorded <- reason.get
    yield
      assert(outcome.isLeft)
      assertEquals(recorded, Some("spawn"))
  }
