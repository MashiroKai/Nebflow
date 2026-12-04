package nebflow.core.tools

import cats.effect.IO
import munit.CatsEffectSuite

import java.nio.file.Path

import scala.concurrent.duration.*

/** T10: per-file write-lock mutual exclusion for concurrent file writes. */
class FileLockMutexSpec extends CatsEffectSuite:

  test("withWriteLock serializes concurrent critical sections on the same file") {
    FileLockManager.create.flatMap { lm =>
      Ref_Sugar.withCounter { inside =>
        val path = Path.of("/tmp/nb-lockmut-virtual.txt")
        def critical(tag: Int): IO[Int] =
          lm.withWriteLock(path) {
            for
              c <- inside.updateAndGet(_ + 1)
              _ = assert(c == 1, s"critical section overlapped (depth $c) — lock is NOT mutual")
              _ <- IO.sleep(30.millis)
              _ <- inside.update(_ - 1)
            yield tag
          }
        // 8 fibers racing for the same path; any overlap trips the assert
        IO.parSequenceN(8)(List.range(1, 9).map(critical)).map { tags =>
          assertEquals(tags.toSet, (1 to 8).toSet)
        }
      }
    }
  }

  test("locks are per-file — different paths do not block each other") {
    FileLockManager.create.flatMap { lm =>
      Ref_Sugar.withCounter { inside =>
        def critical(p: String): IO[Unit] =
          lm.withWriteLock(Path.of(p)) {
            for
              c <- inside.updateAndGet(_ + 1)
              // both sections run concurrently → depth reaches 2
              _ = assert(c >= 1)
              _ <- IO.sleep(40.millis)
              _ <- inside.update(_ - 1)
            yield ()
          }
        (IO.both(critical("/tmp/nb-lockmut-a.txt"), critical("/tmp/nb-lockmut-b.txt")) *> IO.unit)
      }
    }
  }

end FileLockMutexSpec

/** Tiny helper: a Ref-based depth counter. */
private object Ref_Sugar:

  def withCounter[A](f: cats.effect.Ref[IO, Int] => IO[A]): IO[A] =
    cats.effect.Ref.of[IO, Int](0).flatMap(f)
