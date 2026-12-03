package nebflow.core.delegate

import cats.effect.IO
import io.circe.Json
import io.circe.syntax.*
import nebflow.actor.{ActorRef, ActorSystem, AgentRecord, AgentStatus}

/** Instance-local ownership is an incarnation identity, not a retained reference or activity timestamp. */
object DelegateLiveness:

  final case class Verdict(running: Boolean):
    def json: Json = Json.obj("status" -> (if running then "running" else "interrupted").asJson)

  /** Take one actor-system snapshot for the whole row set. Stale same-path refs do not match. */
  def adopted(system: ActorSystem, agents: Map[String, AgentRecord]): IO[Set[String]] =
    // system == null：夹具形态（SharedResources 无 actor 面的纯存储 spec）——没有
    // actor system 就没有任何本实例拥有的 actor，语义同 ref==null ⇒ 不在场。
    if system == null then IO.pure(Set.empty)
    else
      system.ownedActors.map { owned =>
        agents.iterator.collect {
          case (id, agent)
              if agent.ref != null &&
                owned.get(agent.ref.path.toString).exists(_ eq agent.ref) =>
            id
        }.toSet
      }

  /** Single source of truth for whether an actor handle is currently live in the actor system. */
  def isRefLive(system: ActorSystem, ref: ActorRef[?]): IO[Boolean] =
    if ref == null || system == null then IO.pure(false)
    else system.ownedActors.map(_.get(ref.path.toString).exists(_ eq ref))

  def verdictOf(agent: Option[AgentRecord], adopted: Boolean): Verdict =
    Verdict(adopted && agent.exists(a => a.status == AgentStatus.Processing || a.status == AgentStatus.WaitingForUser))
end DelegateLiveness
