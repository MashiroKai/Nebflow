package nebflow.core.todo

import cats.effect.std.Semaphore
import cats.effect.{IO, Resource}
import io.circe.syntax.*
import nebflow.core.AtomicJson
import nebflow.shared.{NebflowLogger, PathUtil}

import java.nio.file.{Files, Path, StandardOpenOption}
import java.util.concurrent.ConcurrentHashMap

import scala.concurrent.duration.*

class HumanTodoStore(baseDir: os.Path = PathUtil.dataRoot / "human-todos"):
  private val logger = NebflowLogger.forName("nebflow.human-todo.store")
  private val filePath: os.Path = baseDir / "todos.json"

  def storeFilePath: os.Path = filePath

  def withStoreLock[A](action: IO[A]): IO[A] =
    for
      canonical <- IO.blocking {
        Files.createDirectories(baseDir.toNIO)
        baseDir.toNIO.toRealPath()
      }
      result <- HumanTodoStore.mutexFor(canonical).permit.surround {
        val fileLock = Resource
          .make {
            IO.blocking(
              java.nio.channels.FileChannel.open(
                canonical.resolve(".human-todos.lock"),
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

  private def loadUnlocked(): List[HumanTodo] =
    if !os.exists(filePath) then Nil
    else
      val raw = os.read(filePath)
      if raw.trim.isEmpty then Nil
      else
        io.circe.parser.decode[HumanTodoFile](raw) match
          case Right(f) => f.items
          case Left(err) =>
            logger.warnSync(s"Failed to decode human-todos/todos.json: ${err.getMessage}")
            Nil

  private def saveUnlocked(items: List[HumanTodo]): Unit =
    os.makeDir.all(baseDir)
    val payload = HumanTodoFile(version = HumanTodo.CurrentVersion, items = items).asJson.spaces2
    AtomicJson.writeSync(filePath, payload)

  private def sortItems(items: List[HumanTodo]): List[HumanTodo] =
    items.sortBy(t => (t.completed, !t.pinned, t.dueAt.getOrElse(Long.MaxValue), t.createdAt, t.id))

  def listAll(includeCompleted: Boolean = true): IO[List[HumanTodo]] =
    withStoreLock(IO.blocking {
      val all = loadUnlocked()
      val filtered = if includeCompleted then all else all.filterNot(_.completed)
      sortItems(filtered)
    })

  def findById(id: String): IO[Option[HumanTodo]] =
    withStoreLock(IO.blocking(loadUnlocked().find(_.id == id)))

  def create(todo: HumanTodo): IO[HumanTodo] =
    withStoreLock(IO.blocking {
      val existing = loadUnlocked()
      val next = existing.filterNot(_.id == todo.id) :+ todo
      saveUnlocked(next)
      todo
    })

  def update(id: String)(fn: HumanTodo => HumanTodo): IO[Option[HumanTodo]] =
    withStoreLock(IO.blocking {
      val existing = loadUnlocked()
      var updatedOpt: Option[HumanTodo] = None
      val next = existing.map { t =>
        if t.id == id then
          val u = fn(t)
          updatedOpt = Some(u)
          u
        else t
      }
      if updatedOpt.isDefined then saveUnlocked(next)
      updatedOpt
    })

  def complete(id: String, now: Long = System.currentTimeMillis()): IO[Option[HumanTodo]] =
    update(id)(t => t.copy(completed = true, completedAt = Some(t.completedAt.getOrElse(now)), updatedAt = now))

  def uncomplete(id: String, now: Long = System.currentTimeMillis()): IO[Option[HumanTodo]] =
    update(id)(t => t.copy(completed = false, completedAt = None, updatedAt = now))

  def setPinned(id: String, pinned: Boolean, now: Long = System.currentTimeMillis()): IO[Option[HumanTodo]] =
    update(id)(t => t.copy(pinned = pinned, updatedAt = now))

  def markForwarded(
    id: String,
    sessionId: String,
    label: String,
    now: Long = System.currentTimeMillis()
  ): IO[Option[HumanTodo]] =
    update(id)(t =>
      t.copy(
        forwardedToSessionId = Some(sessionId),
        forwardedToLabel = Some(label),
        forwardedAt = Some(now),
        updatedAt = now
      )
    )

  def delete(id: String): IO[Boolean] =
    withStoreLock(IO.blocking {
      val existing = loadUnlocked()
      val next = existing.filterNot(_.id == id)
      val changed = next.size != existing.size
      if changed then saveUnlocked(next)
      changed
    })

  /** Idempotent batch import for migration (dedups by legacyId or id). */
  def upsertMigrated(incoming: List[HumanTodo]): IO[Int] =
    if incoming.isEmpty then IO.pure(0)
    else
      withStoreLock(IO.blocking {
        val existing = loadUnlocked()
        val existingIds = existing.map(_.id).toSet
        val existingLegacy = existing.flatMap(_.legacyId).toSet
        val toAdd = incoming.filterNot { item =>
          existingIds.contains(item.id) || item.legacyId.exists(existingLegacy.contains)
        }
        if toAdd.nonEmpty then saveUnlocked(existing ++ toAdd)
        toAdd.size
      })
end HumanTodoStore

object HumanTodoStore:
  private val mutexes = new ConcurrentHashMap[Path, Semaphore[IO]]()

  private def mutexFor(canonicalDir: Path): Semaphore[IO] =
    mutexes.computeIfAbsent(
      canonicalDir,
      _ => Semaphore[IO](1).unsafeRunSync()(using cats.effect.unsafe.implicits.global)
    )
