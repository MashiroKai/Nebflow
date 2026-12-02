package nebflow.core.plugin

import cats.effect.{Deferred, IO}
import munit.CatsEffectSuite

class SessionLivenessAuthoritySpec extends CatsEffectSuite:

  test("replacing a generation invalidates the old generation and old cleanup cannot remove the new one") {
    for
      authority <- SessionLivenessAuthority.create
      first <- authority.register("session", IO.pure(true))
      second <- authority.register("session", IO.pure(true))
      old <- authority.query("session", first)
      _ <- authority.unregister("session", first)
      current <- authority.query("session", second)
    yield
      assertEquals(old, SessionLivenessAuthority.Dead)
      assertEquals(current, SessionLivenessAuthority.Alive)
  }

  test("a query in flight during replacement never reports the old generation alive") {
    for
      authority <- SessionLivenessAuthority.create
      entered <- Deferred[IO, Unit]
      release <- Deferred[IO, Unit]
      first <- authority.register("session", entered.complete(()).void *> release.get.as(true))
      fiber <- authority.query("session", first).start
      _ <- entered.get
      second <- authority.register("session", IO.pure(true))
      _ <- release.complete(())
      old <- fiber.joinWithNever
      current <- authority.query("session", second)
    yield
      assertEquals(old, SessionLivenessAuthority.Dead)
      assertEquals(current, SessionLivenessAuthority.Alive)
  }

  test("generation bindings are unique across independent authority instances") {
    for
      firstAuthority <- SessionLivenessAuthority.create
      secondAuthority <- SessionLivenessAuthority.create
      first <- firstAuthority.register("session", IO.pure(true))
      second <- secondAuthority.register("session", IO.pure(true))
      firstBinding <- firstAuthority.binding("session", first)
      secondBinding <- secondAuthority.binding("session", second)
    yield
      assert(firstBinding.nonEmpty)
      assert(secondBinding.nonEmpty)
      assertNotEquals(firstBinding, secondBinding)
  }

  test("missing session is never reported alive") {
    for
      authority <- SessionLivenessAuthority.create
      result <- authority.status("missing")
    yield assertNotEquals(result, SessionLivenessAuthority.Alive)
  }

  test("probe failure returns unknown rather than alive") {
    for
      authority <- SessionLivenessAuthority.create
      generation <- authority.register("session", IO.raiseError(new RuntimeException("probe failed")))
      result <- authority.query("session", generation)
    yield assertEquals(result, SessionLivenessAuthority.Unknown)
  }

  test("a registered session with a terminated execution body is dead") {
    for
      authority <- SessionLivenessAuthority.create
      generation <- authority.register("session", IO.pure(false))
      result <- authority.query("session", generation)
    yield assertEquals(result, SessionLivenessAuthority.Dead)
  }
