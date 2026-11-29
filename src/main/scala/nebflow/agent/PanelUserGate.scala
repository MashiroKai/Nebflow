package nebflow.agent

/** Pure user-gate transitions; storage and execution admission must serialize these transitions. */
object PanelUserGate:

  enum State:
    case None, Requested, Paused

  final case class Snapshot(state: State, generation: Long)

  val initial: Snapshot = Snapshot(State.None, 0L)

  def requestPause(snapshot: Snapshot): Snapshot =
    if snapshot.state == State.None then Snapshot(State.Requested, snapshot.generation + 1L) else snapshot

  def confirmBoundary(snapshot: Snapshot, generation: Long): Snapshot =
    if snapshot.state == State.Requested && snapshot.generation == generation then snapshot.copy(state = State.Paused)
    else snapshot

  def resume(snapshot: Snapshot): Snapshot =
    if snapshot.state == State.None then snapshot else Snapshot(State.None, snapshot.generation + 1L)
