package nebflow.agent

import cats.effect.IO
import cats.syntax.all.*
import munit.CatsEffectSuite
import nebflow.shared.SubAgentTask

import java.nio.file.{AccessDeniedException, Files, Path}
import java.nio.file.attribute.DosFileAttributeView
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Regression tests for Windows `AccessDeniedException` on `SubAgentTaskStore`
 * atomic ledger replacement (`Files.move(temp, target, ATOMIC_MOVE, REPLACE_EXISTING)`).
 *
 * Covers:
 *  - Transient Windows handle contention (reader without FILE_SHARE_DELETE)
 *  - Persistent/real denial (read-only target) is never swallowed
 *  - Concurrent beginRun/updateRun/completeRun preserves active/terminal states and never duplicates dispatches
 */
class SubAgentTaskStoreAccessDeniedSpec extends CatsEffectSuite:

  private val isWindows: Boolean =
    Option(System.getProperty("os.name")).exists(_.toLowerCase.contains("win"))

  private def mkTask(parentId: String, taskId: String): SubAgentTask =
    SubAgentTask(
      taskId = taskId,
      parentSessionId = parentId,
      agentName = "nebflow",
      prompt = "test",
      description = "test",
      status = "running",
      retryCount = 0,
      spawnedAt = System.currentTimeMillis(),
      completedAt = None,
      lastError = None,
      source = "delegate"
    )

  private def withTempStore[A](body: (Path, SubAgentTaskStore) => IO[A]): IO[A] =
    IO.blocking(Files.createTempDirectory("subagent-task-store-access-denied-")).flatMap { dir =>
      val store = new SubAgentTaskStore(os.Path(dir))
      body(dir, store).guarantee(IO.blocking {
        // Clear read-only flags before recursive delete on Windows.
        val stream = Files.walk(dir)
        try
          stream.sorted(java.util.Comparator.reverseOrder()).forEach { p =>
            try
              val dos = Files.getFileAttributeView(p, classOf[DosFileAttributeView])
              if dos != null then dos.setReadOnly(false)
            catch case _: Exception => ()
            Files.deleteIfExists(p)
          }
        finally stream.close()
      })
    }

  test("Windows transient handle contention during atomic replace succeeds without losing ledger state"):
    assume(isWindows, "Windows-specific handle sharing contention test")
    withTempStore { (dir, store) =>
      val parentId = "parent-transient"
      val taskId = "delegate-nebflow-transient"
      val runId = "run-1"
      val target = dir.resolve(s"$parentId.json")

      for
        r0 <- store.beginRun(mkTask(parentId, taskId), runId, parentId, "nebflow")
        _ = assert(r0.isRight, s"initial beginRun failed: $r0")
        // Spawn a short-lived Python reader that opens target without FILE_SHARE_DELETE for ~100ms.
        ready = new CountDownLatch(1)
        holder <- IO.blocking {
          val script =
            """import sys, time
              |p = sys.argv[1]
              |with open(p, 'r', encoding='utf-8') as f:
              |    print('LOCKED', flush=True)
              |    time.sleep(0.10)
              |""".stripMargin
          val pb = new ProcessBuilder("python3", "-c", script, target.toString)
          pb.redirectErrorStream(true)
          val proc = pb.start()
          val reader = new java.io.BufferedReader(new java.io.InputStreamReader(proc.getInputStream))
          val line = reader.readLine()
          assertEquals(line, "LOCKED")
          ready.countDown()
          proc
        }
        _ = assert(ready.await(5, TimeUnit.SECONDS))
        r1 <- store.updateRun(parentId, taskId, runId, executionStatus = Some("running"))
        exitCode <- IO.blocking(holder.waitFor())
        _ = assertEquals(exitCode, 0)
        rows <- store.loadTasks(parentId)
      yield
        assert(r1.isRight, s"updateRun under transient handle contention failed: $r1")
        assertEquals(rows.size, 1)
        assertEquals(rows.head.executionStatus, Some("running"))
        assertEquals(rows.head.committedRevision, Some(2L))
        // No leftover .task-*.tmp files.
        val leftover = Files.list(dir).filter(_.getFileName.toString.startsWith(".task-")).count()
        assertEquals(leftover, 0L)
    }

  test("persistent/real AccessDeniedException (read-only target) is never swallowed and leaves target intact"):
    assume(isWindows, "Windows DOS read-only attribute test")
    withTempStore { (dir, store) =>
      val parentId = "parent-readonly"
      val taskId = "delegate-nebflow-readonly"
      val runId = "run-1"
      val target = dir.resolve(s"$parentId.json")

      for
        r0 <- store.beginRun(mkTask(parentId, taskId), runId, parentId, "nebflow")
        _ = assert(r0.isRight)
        before <- IO.blocking(Files.readString(target))
        _ <- IO.blocking {
          val dos = Files.getFileAttributeView(target, classOf[DosFileAttributeView])
          dos.setReadOnly(true)
        }
        res <- store.updateRun(parentId, taskId, runId, executionStatus = Some("running")).attempt
        after <- IO.blocking(Files.readString(target))
      yield
        assert(res.isLeft, "Expected AccessDeniedException for read-only target, but succeeded")
        assert(res.left.exists(_.isInstanceOf[AccessDeniedException]), s"Expected AccessDeniedException, got $res")
        assertEquals(after, before)
        val leftover = Files.list(dir).filter(_.getFileName.toString.startsWith(".task-")).count()
        assertEquals(leftover, 0L)
    }

  test("concurrent beginRun and status updates never duplicate dispatches or lose terminal state"):
    withTempStore { (dir, store) =>
      val parentId = "parent-concurrent"
      val taskId = "delegate-nebflow-concurrent"
      val runId = "run-1"
      for
        first <- store.beginRun(mkTask(parentId, taskId), runId, parentId, "nebflow")
        _ = assert(first.isRight)
        // Duplicate beginRun with same runId is idempotent; different runId while active is refused.
        dupSame <- store.beginRun(mkTask(parentId, taskId), runId, parentId, "nebflow")
        dupOther <- store.beginRun(mkTask(parentId, taskId), "run-2", parentId, "nebflow")
        _ = assertEquals(dupSame.map(_.runId), Right(Some(runId)))
        _ = assertEquals(dupOther, Left("active-run"))
        // Concurrent updateRun + completeRun: terminal state wins and never regresses.
        _ <- List.fill(5)(store.updateRun(parentId, taskId, runId, executionStatus = Some("running"))).parSequence
        term <- store.completeRun(parentId, taskId, runId, "finished", resultRef = Some("done"))
        _ = assert(term.isRight, s"completeRun failed: $term")
        afterTerm <- store.updateRun(parentId, taskId, runId, executionStatus = Some("running"))
        rows <- store.loadTasks(parentId)
      yield
        assertEquals(afterTerm, Left("terminal-run"))
        assertEquals(rows.size, 1)
        assertEquals(rows.head.executionStatus, Some("finished"))
        assertEquals(rows.head.status, "completed")
    }
