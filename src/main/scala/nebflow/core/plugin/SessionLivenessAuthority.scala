package nebflow.core.plugin

import cats.effect.{IO, Ref}

private[nebflow] object SessionLivenessAuthority:

  enum Result:
    case Alive, Dead, Unknown
  export Result.*
  private case class Entry(generation: Long, binding: java.util.UUID, probe: IO[Boolean])
  private case class State(next: Long, sessions: Map[String, Entry])

  def create: IO[SessionLivenessAuthority] =
    Ref.of[IO, State](State(0L, Map.empty)).map(new SessionLivenessAuthority(_))
  def unsafe: SessionLivenessAuthority = new SessionLivenessAuthority(Ref.unsafe(State(0L, Map.empty)))

private[nebflow] final class SessionLivenessAuthority private (state: Ref[IO, SessionLivenessAuthority.State]):
  import SessionLivenessAuthority.*

  def register(session: String, probe: IO[Boolean]): IO[Long] =
    IO(java.util.UUID.randomUUID()).flatMap { id =>
      state.modify { s =>
        val generation = s.next + 1
        (State(generation, s.sessions.updated(session, Entry(generation, id, probe))), generation)
      }
    }

  def binding(session: String, generation: Long): IO[Option[java.util.UUID]] =
    state.get.map(_.sessions.get(session).filter(_.generation == generation).map(_.binding))

  def unregister(session: String, generation: Long): IO[Unit] =
    state.update(s =>
      if s.sessions.get(session).exists(_.generation == generation) then s.copy(sessions = s.sessions - session) else s
    )

  def query(session: String, generation: Long): IO[Result] =
    state.get.flatMap { before =>
      before.sessions.get(session) match
        case Some(entry) if entry.generation == generation =>
          entry.probe.attempt.flatMap { result =>
            state.get.map { after =>
              if !after.sessions.get(session).exists(_.generation == generation) then Dead
              else
                result match
                  case Right(true) => Alive
                  case Right(false) => Dead
                  case Left(_) => Unknown
            }
          }
        case _ => IO.pure(Dead)
    }

  def status(session: String): IO[Result] =
    state.get.flatMap(_.sessions.get(session) match
      case Some(entry) => query(session, entry.generation)
      case None => IO.pure(Dead))
