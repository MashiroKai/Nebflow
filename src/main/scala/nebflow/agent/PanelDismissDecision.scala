package nebflow.agent

object PanelDismissDecision:
  enum Activity:
    case Stopped, Active, Starting, Unknown
  enum Refusal:
    case VersionConflict, ActiveOrStarting, AuthorityUnavailable
  final case class Node(id: String, parent: Option[String], activity: Activity)
  final case class Snapshot(version: String, complete: Boolean, nodes: List[Node])

  def decide(root: String, expectedVersion: String, snapshot: Snapshot): Either[Refusal, Unit] =
    Left(Refusal.AuthorityUnavailable)
