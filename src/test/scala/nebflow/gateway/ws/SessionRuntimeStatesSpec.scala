package nebflow.gateway.ws

import munit.FunSuite
import nebflow.actor.{ActorRef, AgentCommand, AgentKind, AgentRecord, AgentStatus}
import nebflow.gateway.WebSocketRoutes

class SessionRuntimeStatesSpec extends FunSuite:

  private def rec(
    sessionId: String,
    status: AgentStatus,
    kind: AgentKind = AgentKind.Root
  ): AgentRecord =
    AgentRecord(
      sessionId = sessionId,
      ref = null.asInstanceOf[ActorRef[AgentCommand]],
      kind = kind,
      rootSessionId = sessionId,
      status = status
    )

  test("sessionBusyStates, sessionFrozenStates, sessionErrorStates map non-active bot/spider/temp sessions accurately"):
    val registry = Map(
      "bot-sess-spider" -> rec("bot-sess-spider", AgentStatus.Processing),
      "bot-sess-alpha" -> rec("bot-sess-alpha", AgentStatus.Frozen),
      "bot-sess-beta" -> rec("bot-sess-beta", AgentStatus.Error("provider timeout")),
      "bot-sess-gamma" -> rec("bot-sess-gamma", AgentStatus.WaitingForUser),
      "temp-sess-1" -> rec("temp-sess-1", AgentStatus.Idle)
    )
    val queryIds = List(
      "bot-sess-spider",
      "bot-sess-alpha",
      "bot-sess-beta",
      "bot-sess-gamma",
      "temp-sess-1",
      "bot-sess-cold"
    )

    val busy = WebSocketRoutes.sessionBusyStates(registry, queryIds)
    assertEquals(busy("bot-sess-spider"), true)
    assertEquals(busy("bot-sess-alpha"), false)
    assertEquals(busy("bot-sess-beta"), false)
    assertEquals(busy("bot-sess-gamma"), false)
    assertEquals(busy("temp-sess-1"), false)
    assertEquals(busy("bot-sess-cold"), false)

    val frozen = WebSocketRoutes.sessionFrozenStates(registry, queryIds)
    assertEquals(frozen("bot-sess-spider"), false)
    assertEquals(frozen("bot-sess-alpha"), true)
    assertEquals(frozen("bot-sess-beta"), false)
    assertEquals(frozen("bot-sess-gamma"), false)
    assertEquals(frozen("temp-sess-1"), false)
    assertEquals(frozen("bot-sess-cold"), false)

    val errors = WebSocketRoutes.sessionErrorStates(registry, queryIds)
    assertEquals(errors("bot-sess-spider"), false)
    assertEquals(errors("bot-sess-alpha"), false)
    assertEquals(errors("bot-sess-beta"), true)
    assertEquals(errors("bot-sess-gamma"), false)
    assertEquals(errors("temp-sess-1"), false)
    assertEquals(errors("bot-sess-cold"), false)
