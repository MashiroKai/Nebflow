package nebflow.core.eventtask

import cats.effect.std.Semaphore
import cats.effect.{IO, Resource}
import io.circe.syntax.*
import nebflow.core.AtomicJson
import nebflow.shared.{NebflowLogger, PathUtil}

import java.nio.file.{Files, Path, StandardOpenOption}
import java.util.concurrent.ConcurrentHashMap

import scala.concurrent.duration.*

class EventTaskStore(baseDir: os.Path = PathUtil.dataRoot / "event-tasks"):
  private val logger = NebflowLogger.forName("nebflow.event-task.store")
  private val filePath: os.Path = baseDir / "event-tasks.json"

  def storeFilePath: os.Path = filePath

  def withStoreLock[A](action: IO[A]): IO[A] =
    for
      canonical <- IO.blocking {
        Files.createDirectories(baseDir.toNIO)
        baseDir.toNIO.toRealPath()
      }
      result <- EventTaskStore.mutexFor(canonical).permit.surround {
        val fileLock = Resource
          .make {
            IO.blocking(
              java.nio.channels.FileChannel.open(
                canonical.resolve(".event-tasks.lock"),
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE
              )
            )
          }(ch => IO.blocking(ch.close()).handleError(_ => ()))
          .flatMap { ch =>
            def acquire: IO[java.nio.channels.FileLock] =
              IO.blocking(Option(ch.tryLock())).flatMap {
                case Some(lock) => IO.pure(lock)
                case None => IO.sleep(25.millis) *> acquire
              }
            Resource.makeFull[IO, java.nio.channels.FileLock](poll => poll(acquire))(lock =>
              IO.blocking(lock.release()).handleError(_ => ())
            )
          }
        fileLock.use(_ => action)
      }
    yield result

  private def loadUnlocked(): List[EventTask] =
    if !os.exists(filePath) then Nil
    else
      val raw = os.read(filePath)
      if raw.trim.isEmpty then Nil
      else
        io.circe.parser.decode[EventTaskFile](raw) match
          case Right(f) => f.tasks
          case Left(err) =>
            logger.warnSync(s"Failed to decode event-tasks.json: ${err.getMessage}")
            Nil

  private def saveUnlocked(tasks: List[EventTask]): Unit =
    os.makeDir.all(baseDir)
    val payload = EventTaskFile(version = EventTask.CurrentVersion, tasks = tasks).asJson.spaces2
    AtomicJson.writeSync(filePath, payload)

  def listAll(): IO[List[EventTask]] =
    withStoreLock(IO.blocking(loadUnlocked().sortBy(t => (t.createdAt, t.id))))

  def findById(id: String): IO[Option[EventTask]] =
    withStoreLock(IO.blocking(loadUnlocked().find(_.id == id)))

  def getDueTasks(now: Long): IO[List[EventTask]] =
    withStoreLock(IO.blocking {
      loadUnlocked()
        .filter(t => t.isRunnable && t.nextTriggerAt.exists(_ <= now))
        .sortBy(t => (t.nextTriggerAt.getOrElse(Long.MaxValue), t.createdAt, t.id))
    })

  def create(task: EventTask): IO[EventTask] =
    withStoreLock(IO.blocking {
      val existing = loadUnlocked()
      val updated = existing.filterNot(_.id == task.id) :+ task
      saveUnlocked(updated)
      task
    })

  /** Upsert by (name, kind) when name is non-empty; preserves id & createdAt on replacement. */
  def upsertByName(task: EventTask): IO[(EventTask, Option[EventTask])] =
    withStoreLock(IO.blocking {
      val existing = loadUnlocked()
      val keyOpt = task.name.map(_.trim).filter(_.nonEmpty)
      keyOpt match
        case None =>
          saveUnlocked(existing.filterNot(_.id == task.id) :+ task)
          (task, None)
        case Some(k) =>
          existing.find(e =>
            e.name.exists(_.trim == k) && e.kind == task.kind && e.status != EventTaskStatus.Completed
          ) match
            case None =>
              saveUnlocked(existing.filterNot(_.id == task.id) :+ task)
              (task, None)
            case Some(old) =>
              val merged = task.copy(
                id = old.id,
                createdAt = old.createdAt,
                revision = Math.addExact(old.revision, 1L)
              )
              val nextList = existing.filterNot(_.id == old.id) :+ merged
              saveUnlocked(nextList)
              (merged, Some(old))
    })

  def updateById(id: String)(fn: EventTask => EventTask): IO[Option[EventTask]] =
    withStoreLock(IO.blocking {
      val existing = loadUnlocked()
      var updatedOpt: Option[EventTask] = None
      val nextList = existing.map { t =>
        if t.id == id then
          val u = fn(t)
          updatedOpt = Some(u)
          u
        else t
      }
      if updatedOpt.isDefined then saveUnlocked(nextList)
      updatedOpt
    })

  def pause(id: String, now: Long = System.currentTimeMillis()): IO[Option[EventTask]] =
    updateById(id) { t =>
      if t.status == EventTaskStatus.Completed then t
      else t.copy(status = EventTaskStatus.Paused, updatedAt = now, revision = t.revision + 1)
    }

  def resume(id: String, now: Long = System.currentTimeMillis()): IO[Option[EventTask]] =
    updateById(id) { t =>
      if t.status == EventTaskStatus.Completed then t
      else
        val nextAt = t.nextTriggerAt.filter(_ > now).orElse {
          t.triggerSpec match
            case EventTriggerSpec.Heartbeat(intervalMs, _, _) => Some(now + math.max(1000L, intervalMs))
            case EventTriggerSpec.Conditional(_, _, intervalMs, _, _, _, _, _) =>
              Some(now + math.max(1000L, intervalMs))
            case EventTriggerSpec.Scheduled(at, _, _, cronOpt) =>
              cronOpt
                .map(_.trim)
                .filter(_.nonEmpty)
                .flatMap(expr => CronExpression.parse(expr).toOption.flatMap(_.nextFireAfter(now)))
                .orElse(Some(math.max(at, now)))
        }
        t.copy(
          status = EventTaskStatus.Running,
          nextTriggerAt = nextAt,
          updatedAt = now,
          revision = t.revision + 1
        )
    }

  def cancel(id: String, now: Long = System.currentTimeMillis()): IO[Option[EventTask]] =
    updateById(id) { t =>
      t.copy(
        status = EventTaskStatus.Completed,
        nextTriggerAt = None,
        updatedAt = now,
        revision = t.revision + 1
      )
    }

  def delete(id: String): IO[Boolean] =
    withStoreLock(IO.blocking {
      val existing = loadUnlocked()
      val next = existing.filterNot(_.id == id)
      val changed = next.size != existing.size
      if changed then saveUnlocked(next)
      changed
    })

  /** Atomic read-modify-write under store lock for tick claiming / batch updates. */
  def mutateAll[A](fn: List[EventTask] => (List[EventTask], A)): IO[A] =
    withStoreLock(IO.blocking {
      val current = loadUnlocked()
      val (next, res) = fn(current)
      if next != current then saveUnlocked(next)
      res
    })

  /** Idempotent cleanup of legacy completed rows; failed/running/paused rows are preserved. */
  def pruneCompleted(): IO[Int] =
    mutateAll { current =>
      val next = current.filterNot(_.status == EventTaskStatus.Completed)
      (next, current.size - next.size)
    }
end EventTaskStore

object EventTaskStore:
  private val mutexes = new ConcurrentHashMap[Path, Semaphore[IO]]()

  private def mutexFor(canonicalDir: Path): Semaphore[IO] =
    mutexes.computeIfAbsent(
      canonicalDir,
      _ => Semaphore[IO](1).unsafeRunSync()(using cats.effect.unsafe.implicits.global)
    )
