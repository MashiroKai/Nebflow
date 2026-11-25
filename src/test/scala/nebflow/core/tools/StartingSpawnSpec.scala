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
