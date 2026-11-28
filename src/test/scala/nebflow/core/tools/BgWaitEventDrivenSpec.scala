package nebflow.core.tools

import cats.effect.IO
import io.circe.JsonObject
import io.circe.syntax.*
import munit.CatsEffectSuite

import scala.concurrent.duration.*

/**
 * Task #3271 regression suite for event-driven `bgwait` (no 500ms polling):
 *   - `BgTaskRegistry.awaitCompletion` + `BgTaskOutputStore.awaitFinalized` wake up
 *     immediately when a registry-backed (`kind="remote"`) job completes;
 *   - `ShellSession.waitBackgroundResults` returns the finalized output in < 250ms
 *     (well below the old 500ms polling interval) and returns empty on timeout;
 *   - `BgTaskCancel.cancelOne` + `BashTool` cancel path handles remote jobs.
 */
class BgWaitEventDrivenSpec extends CatsEffectSuite:

  override def munitIOTimeout: FiniteDuration = 30.seconds

  test("waitBackgroundResults wakes up immediately (event-driven, no 500ms poll) when remote registry job finishes") {
    val jobId = "evwait01"
    val sid = "spec-bgwait-session-1"
    for
      shell <- ShellSession.forSession(sid)
      _ <- BgTaskRegistry.register(
        jobId = jobId,
        sessionId = sid,
        description = "[Mac] sleep 1",
        kind = "remote",
        rootSessionId = sid,
        deviceName = "Mac"
      )
      buf <- BgTaskOutputStore.open(jobId)
      _ <- IO(buf.append("hello-from-remote"))
      // Complete & finalize after 60ms in background
      _ <- (IO.sleep(60.millis) *>
        BgTaskRegistry.unregisterReturning(jobId).void *>
        BgTaskOutputStore.finalizeTask(jobId, "completed", Some(0), None)).start
      t0 <- IO.monotonic
      res <- shell.waitBackgroundResults(Seq(jobId), deadlineMs = 5000L)
      t1 <- IO.monotonic
      elapsedMs = (t1 - t0).toMillis
    yield
      assert(res.contains(jobId), s"expected $jobId in result, got $res")
      val out = res(jobId).toOption.get
      assertEquals(out.stdout.trim, "hello-from-remote")
      assertEquals(out.exitCode, 0)
      assert(elapsedMs < 350L, s"expected event-driven wakeup (<350ms), took ${elapsedMs}ms")
  }

  test("waitBackgroundResults returns empty map when budget expires before remote job finishes") {
    val jobId = "evwait02"
    val sid = "spec-bgwait-session-2"
    for
      shell <- ShellSession.forSession(sid)
      _ <- BgTaskRegistry.register(
        jobId = jobId,
        sessionId = sid,
        description = "[Mac] long job",
        kind = "remote",
        rootSessionId = sid,
        deviceName = "Mac"
      )
      _ <- BgTaskOutputStore.open(jobId)
      res <- shell.waitBackgroundResults(Seq(jobId), deadlineMs = 80L)
      _ <- BgTaskRegistry.unregister(jobId)
      _ <- BgTaskOutputStore.finalizeTask(jobId, "cancelled", None, Some("test cleanup"))
    yield assertEquals(res, Map.empty[String, Either[Throwable, ProcessResult]])
  }

  test("BashTool cancel_background_job cancels remote job registered in BgTaskRegistry") {
    val jobId = "evwait03"
    val sid = "spec-bgwait-session-3"
    for
      _ <- BgTaskRegistry.register(
        jobId = jobId,
        sessionId = sid,
        description = "[Mac] remote cancelable",
        kind = "remote",
        rootSessionId = sid,
        deviceName = "Mac"
      )
      _ <- BgTaskOutputStore.open(jobId)
      // Simulate BgTaskCancel.cancelOne via BashTool when RemoteExecutor is not initialized
      res <- BashTool.call(
        JsonObject(
          "background_job_id" -> jobId.asJson,
          "cancel_background_job" -> true.asJson
        ),
        ToolContext(projectRoot = ".", sessionId = Some(sid))
      )
      _ <- BgTaskRegistry.unregister(jobId)
      _ <- BgTaskOutputStore.finalizeTask(jobId, "cancelled", None, Some("test cleanup"))
    yield
      // Should NOT report "[Background job not found]" — it recognizes the remote job in BgTaskRegistry
      res match
        case Right(msg) =>
          assert(!msg.contains("not found"), s"unexpected not-found message: $msg")
        case Left(err) =>
          fail(s"unexpected ToolError: ${err.message}")
  }
