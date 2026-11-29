package nebflow.agent

import munit.FunSuite

/** Pure transition checks; integration tests must additionally prove persistence and dispatch coverage. */
class PanelUserGateSpec extends FunSuite:

  test("pause is requested until the matching safe-boundary acknowledgement") {
    val initial = PanelUserGate.initial
    val requested = PanelUserGate.requestPause(initial)
    assertEquals(requested.state, PanelUserGate.State.Requested)
    val paused = PanelUserGate.confirmBoundary(requested, requested.generation)
    assertEquals(paused.state, PanelUserGate.State.Paused)
  }

  test("resume invalidates an acknowledgement from the cancelled request") {
    val requested = PanelUserGate.requestPause(PanelUserGate.initial)
    val resumed = PanelUserGate.resume(requested)
    val late = PanelUserGate.confirmBoundary(resumed, requested.generation)
    assertEquals(late.state, PanelUserGate.State.None)
  }

  test("a stale acknowledgement cannot confirm a newer request") {
    val first = PanelUserGate.requestPause(PanelUserGate.initial)
    val second = PanelUserGate.requestPause(PanelUserGate.resume(first))
    val late = PanelUserGate.confirmBoundary(second, first.generation)
    assertEquals(late.state, PanelUserGate.State.Requested)
  }
