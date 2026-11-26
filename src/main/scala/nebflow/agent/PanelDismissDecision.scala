package nebflow.agent

object PanelDismissDecision:
  enum Activity:
    case Stopped, Active, Starting, Unknown
  enum Refusal:
    case VersionConflict, ActiveOrStarting, AuthorityUnavailable
  final case class Node(id: String, parent: Option[String], activity: Activity)
  final case class Snapshot(version: String, complete: Boolean, nodes: List[Node])

  def decide(root: String, expectedVersion: String, snapshot: Snapshot): Either[Refusal, Unit] =
    if expectedVersion != snapshot.version then Left(Refusal.VersionConflict)
    else if !snapshot.complete || snapshot.nodes.map(_.id).distinct.size != snapshot.nodes.size then
      Left(Refusal.AuthorityUnavailable)
    else
      val byId = snapshot.nodes.map(node => node.id -> node).toMap
      if !byId.contains(root) then Left(Refusal.AuthorityUnavailable)
      else
        def descendants(frontier: Set[String], visited: Set[String]): Set[String] =
          if frontier.isEmpty then visited
          else
            val next = snapshot.nodes.iterator.filter(node => node.parent.exists(frontier.contains))
              .map(_.id).toSet -- visited
            descendants(next, visited ++ next)
        val subtree = descendants(Set(root), Set(root)).toList.map(byId)
        if subtree.exists(_.activity == Activity.Unknown) then Left(Refusal.AuthorityUnavailable)
        else if subtree.exists(node => node.activity == Activity.Active || node.activity == Activity.Starting) then
          Left(Refusal.ActiveOrStarting)
        else Right(())
