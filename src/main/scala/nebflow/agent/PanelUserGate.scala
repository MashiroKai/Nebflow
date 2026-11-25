package nebflow.agent

/** Transition shell; intentionally has no pause behavior until the implementation commit. */
object PanelUserGate:
  enum State:
    case None, Requested, Paused

  final case class Snapshot(state: State, generation: Long)

  val initial: Snapshot = Snapshot(State.None, 0L)
  def requestPause(snapshot: Snapshot): Snapshot = snapshot
  def confirmBoundary(snapshot: Snapshot, generation: Long): Snapshot = snapshot
  def resume(snapshot: Snapshot): Snapshot = snapshot
