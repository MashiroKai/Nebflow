package nebflow.llm

import cats.effect.std.Mutex
import cats.effect.{Deferred, IO, Ref, Resource}
import cats.syntax.all.*

import scala.concurrent.duration.*

/** Independent in-memory FIFO admission prototype; a restart discards queued waiters. */
final class RuleDispatchQueue private (
  state: Ref[IO, RuleDispatchQueue.State],
  lock: Mutex[IO],
  interleave: IO[Unit],
  beforeAdmit: IO[Unit],
  afterRelease: IO[Unit]
):
  import RuleDispatchQueue.*

  private def log(
    event: String,
    id: String,
    rule: String,
    start: FiniteDuration,
    now: FiniteDuration,
    depth: Int
  ): IO[Unit] =
    IO(
      org.slf4j.LoggerFactory
        .getLogger("nebflow.llm.rule-queue")
        .info(
          s"event=$event waiter=$id rule=$rule elapsed_ms=${(now - start).toMillis} depth=$depth"
        )
    )

  /** Caller holds lock; every state write and completion happens before unlocking. */
  private def drain(s: State, now: FiniteDuration): IO[Unit] =
    s.queue.headOption match
      case None => state.set(s)
      case Some(w) if now >= w.deadline =>
        val next = s.copy(queue = s.queue.tail)
        state.set(next) *> w.signal.complete(Left("timeout")).void *>
          log("timeout", w.id, w.rule, w.start, now, next.queue.size) *> drain(next, now)
      case Some(w) =>
        w.providers.find(p => s.running.getOrElse(p, Set.empty).size < w.caps.getOrElse(p, Int.MaxValue)) match
          case None => state.set(s)
          case Some(p) =>
            val next = s.copy(
              queue = s.queue.tail,
              running = s.running.updated(p, s.running.getOrElse(p, Set.empty) + w.id),
              assigned = s.assigned.updated(w.id, p)
            )
            state.set(next) *> w.signal.complete(Right(p)).void *>
              log("handoff", w.id, w.rule, w.start, now, next.queue.size) *> drain(next, now)

  private def remove(id: String, reason: String): IO[Unit] =
    lock.lock.surround {
      for
        now <- IO.monotonic
        s <- state.get
        waiting = s.queue.find(_.id == id)
        owner = s.assigned.get(id)
        running = owner.fold(s.running)(p => s.running.updated(p, s.running.getOrElse(p, Set.empty) - id))
        next = s.copy(running = running, assigned = s.assigned - id, queue = s.queue.filterNot(_.id == id))
        _ <- state.set(next)
        _ <- waiting.traverse_(w =>
          w.signal.complete(Left(reason)).void *> log(reason, w.id, w.rule, w.start, now, next.queue.size)
        )
        _ <- drain(next, now)
      yield ()
    }

  private[llm] def release(id: String): IO[Unit] = remove(id, "release") *> afterRelease

  private[llm] def admit(
    id: String,
    rule: String,
    providers: List[String],
    caps: Map[String, Int],
    timeout: FiniteDuration
  ): IO[Admission] =
    for
      _ <- beforeAdmit
      gate <- Deferred[IO, Either[String, String]]
      start <- IO.monotonic
      decision <- lock.lock.surround {
        state.get.flatMap { s =>
          interleave *> (if s.assigned.contains(id) || s.queue.exists(_.id == id) then
                           IO.raiseError[Option[String]](new IllegalStateException("duplicate waiter"))
                         else
                           val free =
                             if s.queue.isEmpty then
                               providers
                                 .find(p => s.running.getOrElse(p, Set.empty).size < caps.getOrElse(p, Int.MaxValue))
                             else None
                           free match
                             case Some(p) =>
                               state
                                 .set(
                                   s.copy(
                                     running = s.running.updated(p, s.running.getOrElse(p, Set.empty) + id),
                                     assigned = s.assigned.updated(id, p)
                                   )
                                 )
                                 .as(Some(p))
                             case None if timeout <= Duration.Zero =>
                               IO.raiseError[Option[String]](new IllegalStateException("queue disabled"))
                             case None =>
                               val next = s.copy(queue =
                                 s.queue :+ Waiter(id, rule, providers, caps, gate, start, start + timeout)
                               )
                               state.set(next) *> log("enqueue", id, rule, start, start, next.queue.size).as(None))
        }
      }
    yield Admission(id, gate, start + timeout, decision)

  private[llm] def await(admission: Admission): IO[String] = IO.uncancelable { poll =>
    admission.direct match
      case Some(p) => IO.pure(p)
      case None =>
        IO.monotonic.flatMap { now =>
          val remaining = (admission.deadline - now).max(Duration.Zero)
          poll(IO.race(admission.signal.get, IO.sleep(remaining))).onCancel(remove(admission.id, "cancel")).flatMap {
            case Left(Right(p)) => IO.pure(p)
            case Left(Left(reason)) =>
              remove(admission.id, reason) *> IO.raiseError[String](new java.util.concurrent.TimeoutException(reason))
            case Right(_) =>
              remove(admission.id, "timeout") *> IO.raiseError[String](
                new java.util.concurrent.TimeoutException(s"waiter=${admission.id}")
              )
          }
        }
  }

  def acquire(
    id: String,
    rule: String,
    providers: List[String],
    caps: Map[String, Int],
    timeout: FiniteDuration
  ): Resource[IO, String] =
    Resource.makeFull[IO, String] { poll =>
      admit(id, rule, providers, caps, timeout).flatMap(a => poll(await(a)).onCancel(remove(id, "cancel")))
    }(_ => release(id))

  private[llm] def snapshot: IO[(Map[String, Set[String]], List[String])] =
    lock.lock.surround(state.get.map(s => (s.running, s.queue.map(_.id).toList)))

object RuleDispatchQueue:

  private[llm] final case class Admission(
    id: String,
    signal: Deferred[IO, Either[String, String]],
    deadline: FiniteDuration,
    direct: Option[String]
  )

  private final case class Waiter(
    id: String,
    rule: String,
    providers: List[String],
    caps: Map[String, Int],
    signal: Deferred[IO, Either[String, String]],
    start: FiniteDuration,
    deadline: FiniteDuration
  )

  private final case class State(
    running: Map[String, Set[String]] = Map.empty,
    assigned: Map[String, String] = Map.empty,
    queue: Vector[Waiter] = Vector.empty
  )
  def create: IO[RuleDispatchQueue] = createWithHook(IO.unit)

  private[llm] def createWithHook(
    interleave: IO[Unit],
    beforeAdmit: IO[Unit] = IO.unit,
    afterRelease: IO[Unit] = IO.unit
  ): IO[RuleDispatchQueue] =
    (Ref.of[IO, State](State()), Mutex[IO]).mapN(new RuleDispatchQueue(_, _, interleave, beforeAdmit, afterRelease))
