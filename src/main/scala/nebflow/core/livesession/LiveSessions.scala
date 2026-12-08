package nebflow.core.livesession

/** Process-local singleton for unified BU / CU live-session state. */
object LiveSessions:
  val registry: LiveSessionRegistry = new LiveSessionRegistry()
