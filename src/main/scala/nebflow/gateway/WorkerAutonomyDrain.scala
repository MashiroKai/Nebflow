package nebflow.gateway

import cats.effect.IO
import nebflow.core.ExecutorRoleGate

import scala.concurrent.duration.*

/**
 * (worker-executor-only batch, author directive 2026-11-29 20:38) Demote-side
 * autonomy drain: close the engine role gate FIRST (so no new LLM call can
 * start), then bounded-wait the LLM funnel in-flight counter down to zero.
 *
 * Mirrors the social-bridge drain honesty contract (#3416): a local shutdown
 * that did not settle within the bound is NEVER reported as success — the
 * caller answers 503 `autonomous_drain_incomplete` carrying the persisted
 * status, and the demotion must be re-confirmed after the residual leg ends.
 *
 * COVERAGE (honest boundary): the counter observes the STREAM funnel legs
 * (`sendStream` registers; plain `send` does not). A plain request/response
 * send that started before the gate closed is bounded by its own provider
 * watchdog, and its bounded retry re-entry is REFUSED by the already-closed
 * gate — so residuals terminate without the counter seeing them. The 503
 * therefore reports exactly what the engine verified: stream legs drained
 * within the bound; nothing new can start.
 *
 * Deterministic spec seams: `inflight` and `sleepMs` are injected (offline
 * specs never wait real time and never touch a real provider).
 */
object WorkerAutonomyDrain:

  val DefaultBound: FiniteDuration = 2.seconds
  val DefaultPoll: FiniteDuration  = 200.millis

  /** true = funnel drained to zero within the bound (safe stop confirmed). */
  def closeAndDrain(
    closeState: ExecutorRoleGate.State,
    dataRoot: os.Path,
    bound: FiniteDuration = DefaultBound,
    poll: FiniteDuration = DefaultPoll,
    inflight: IO[Int] = nebflow.llm.LlmInterface.inflightCount,
    sleepMs: Long => IO[Unit] = ms => IO.sleep(ms.millis)
  ): IO[Boolean] =
    IO(ExecutorRoleGate.install(closeState, dataRoot)) *> {
      def loop(deadlineMs: Long): IO[Boolean] =
        inflight.flatMap { n =>
          val now = System.currentTimeMillis()
          if n <= 0 then IO.pure(true)
          else if now >= deadlineMs then IO.pure(false)
          else sleepMs(poll.toMillis) *> loop(deadlineMs)
        }
      IO(System.currentTimeMillis() + bound.toMillis).flatMap(loop)
    }

end WorkerAutonomyDrain
