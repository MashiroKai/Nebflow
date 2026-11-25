package nebflow.core.plugin

import cats.effect.IO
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

  test("missing session is never reported alive") {
    for
      authority <- SessionLivenessAuthority.create
      result <- authority.status("missing")
    yield assertNotEquals(result, SessionLivenessAuthority.Alive)
  }

  test("a registered session with a terminated execution body is dead") {
    for
      authority <- SessionLivenessAuthority.create
      generation <- authority.register("session", IO.pure(false))
      result <- authority.query("session", generation)
    yield assertEquals(result, SessionLivenessAuthority.Dead)
  }
