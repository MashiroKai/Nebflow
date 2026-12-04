package nebflow.core.eventtask

import cats.effect.IO
import io.circe.syntax.*
import io.circe.{Codec, Json}
import nebflow.core.daemon.{DaemonConfig, DaemonStore}
import nebflow.core.scheduler.{ScheduledTask, ScheduledTaskStore}
import nebflow.core.todo.{HumanTodo, HumanTodoStore}
import nebflow.shared.{NebflowLogger, PathUtil}

import java.nio.file.{Files, StandardCopyOption}
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

final case class MigrationClassification(
  sourceFile: String,
  legacyId: String,
  targetBucket: String,
  targetKind: String,
  title: String
)

object MigrationClassification:
  given Codec[MigrationClassification] = io.circe.generic.semiauto.deriveCodec

final case class MigrationPreview(
  todoCount: Int,
  scheduledCount: Int,
  conditionalCount: Int,
  perceptionDaemonRemoved: Boolean,
  classifications: List[MigrationClassification],
  alreadyMigrated: Boolean
)

object MigrationPreview:
  given Codec[MigrationPreview] = io.circe.generic.semiauto.deriveCodec

final case class MigrationResult(
  skipped: Boolean,
  todoMigrated: Int,
  eventTasksMigrated: Int,
  perceptionDaemonRemoved: Boolean,
  backupDir: Option[String]
)

object MigrationResult:
  given Codec[MigrationResult] = io.circe.generic.semiauto.deriveCodec

final case class ClaimResult(
  legacyId: String,
  targetBucket: String,
  eventTask: Option[EventTask],
  humanTodo: Option[HumanTodo],
  backupFile: String
)

object ClaimResult:
  given Codec[ClaimResult] = io.circe.generic.semiauto.deriveCodec

object TodoEventMigration:
  private val logger = NebflowLogger.forName("nebflow.event-task.migration")
  private val MarkerFileName = ".migration-todo-event-v1.done"
  private val PerceptionDaemonId = "perception-daemon"
  private val TsFmt = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss_SSS").withZone(ZoneOffset.UTC)

  def dryRun(dataRoot: os.Path = PathUtil.dataRoot): IO[MigrationPreview] = IO.blocking {
    val scheduledDir = dataRoot / "scheduled-tasks"
    val daemonsPath = dataRoot / "daemons.json"
    val markerPath = dataRoot / MarkerFileName

    val jsonFiles = listLegacyTaskFiles(scheduledDir)
    val parsed = jsonFiles.flatMap(f => readLegacyTasks(f).map(t => (f.last, t)))

    val classifications = parsed.map { case (fileName, t) =>
      if t.isTodo then
        MigrationClassification(
          sourceFile = fileName,
          legacyId = t.id,
          targetBucket = "human-todos",
          targetKind = "todo",
          title = deriveTitle(t)
        )
      else
        val kind = if t.condition.exists(_.trim.nonEmpty) then "conditional" else "scheduled"
        MigrationClassification(
          sourceFile = fileName,
          legacyId = t.id,
          targetBucket = "event-tasks",
          targetKind = kind,
          title = deriveTitle(t)
        )
    }

    val perceptionPresent = hasPerceptionDaemon(daemonsPath)
    val alreadyDone = os.exists(markerPath) && jsonFiles.isEmpty && !perceptionPresent

    MigrationPreview(
      todoCount = classifications.count(_.targetBucket == "human-todos"),
      scheduledCount = classifications.count(c => c.targetBucket == "event-tasks" && c.targetKind == "scheduled"),
      conditionalCount = classifications.count(c => c.targetBucket == "event-tasks" && c.targetKind == "conditional"),
      perceptionDaemonRemoved = perceptionPresent,
      classifications = classifications,
      alreadyMigrated = alreadyDone
    )
  }

  /**
   * One-shot, idempotent, rollbackable migration.
   * `injectFailureAt`: test-only fault injection hook ("backup" | "write-stores" | "rename-legacy" | "write-marker").
   */
  def migrate(
    dataRoot: os.Path = PathUtil.dataRoot,
    now: Long = System.currentTimeMillis(),
    injectFailureAt: Option[String] = None
  ): IO[MigrationResult] =
    val scheduledDir = dataRoot / "scheduled-tasks"
    val daemonsPath = dataRoot / "daemons.json"
    val markerPath = dataRoot / MarkerFileName
    val eventStore = new EventTaskStore(dataRoot / "event-tasks")
    val todoStore = new HumanTodoStore(dataRoot / "human-todos")

    def maybeFail(stage: String): Unit =
      if injectFailureAt.contains(stage) then throw new RuntimeException(s"Injected migration failure at stage: $stage")

    for
      preview <- dryRun(dataRoot)
      res <-
        if preview.alreadyMigrated then
          IO.pure(MigrationResult(skipped = true, 0, 0, perceptionDaemonRemoved = false, backupDir = None))
        else
          val ts = TsFmt.format(Instant.ofEpochMilli(now))
          val backupDir = dataRoot / "backups" / s"todo-event-v1-$ts"
          val hadEventFile = os.exists(eventStore.storeFilePath)
          val prevEventBytes = if hadEventFile then Some(os.read.bytes(eventStore.storeFilePath)) else None
          val hadTodoFile = os.exists(todoStore.storeFilePath)
          val prevTodoBytes = if hadTodoFile then Some(os.read.bytes(todoStore.storeFilePath)) else None
          val hadDaemonsFile = os.exists(daemonsPath)
          val prevDaemonsBytes = if hadDaemonsFile then Some(os.read.bytes(daemonsPath)) else None
          val legacyFiles = listLegacyTaskFiles(scheduledDir)
          val renamedFiles = scala.collection.mutable.ListBuffer.empty[(os.Path, os.Path)]

          val runIO: IO[MigrationResult] =
            for
              // 1. Backup raw files byte-for-byte
              _ <- IO.blocking {
                os.makeDir.all(backupDir)
                if legacyFiles.nonEmpty then
                  val stBackup = backupDir / "scheduled-tasks"
                  os.makeDir.all(stBackup)
                  legacyFiles.foreach { f =>
                    Files.copy(f.toNIO, (stBackup / f.last).toNIO, StandardCopyOption.REPLACE_EXISTING)
                  }
                if os.exists(daemonsPath) then
                  Files.copy(daemonsPath.toNIO, (backupDir / "daemons.json").toNIO, StandardCopyOption.REPLACE_EXISTING)
                maybeFail("backup")
              }
              // 2. Convert & write into new stores + filter perception-daemon from daemons.json
              counts <- IO
                .blocking {
                  val allLegacy = legacyFiles.flatMap(readLegacyTasks)
                  val (todoTasks, eventLegacy) = allLegacy.partition(_.isTodo)
                  val humanTodos = todoTasks.map(toHumanTodo(_, now))
                  val eventTasks = eventLegacy.map(toEventTask(_, now))
                  maybeFail("write-stores")
                  (humanTodos, eventTasks)
                }
                .flatMap { case (humanTodos, eventTasks) =>
                  for
                    addedTodos <- todoStore.upsertMigrated(humanTodos)
                    addedEvents <- upsertMigratedEvents(eventStore, eventTasks)
                    removedDaemon <- filterPerceptionDaemon(daemonsPath)
                  yield (addedTodos, addedEvents, removedDaemon)
                }
              // 3. Rename legacy files to *.json.migrated (retain one version cycle)
              _ <- IO.blocking {
                maybeFail("rename-legacy")
                legacyFiles.foreach { f =>
                  val target = scheduledDir / s"${f.last}.migrated"
                  os.move.over(f, target)
                  renamedFiles += ((f, target))
                }
              }
              // 4. Write completion marker
              _ <- IO.blocking {
                maybeFail("write-marker")
                val markerJson = Json.obj(
                  "version" -> 1.asJson,
                  "migratedAt" -> now.asJson,
                  "todoMigrated" -> counts._1.asJson,
                  "eventTasksMigrated" -> counts._2.asJson,
                  "perceptionDaemonRemoved" -> counts._3.asJson,
                  "backupDir" -> backupDir.toString.asJson
                )
                os.write.over(markerPath, markerJson.spaces2)
              }
            yield MigrationResult(
              skipped = false,
              todoMigrated = counts._1,
              eventTasksMigrated = counts._2,
              perceptionDaemonRemoved = counts._3,
              backupDir = Some(backupDir.toString)
            )

          runIO.handleErrorWith { err =>
            IO.blocking {
              // Rollback any renamed files
              renamedFiles.reverse.foreach { case (orig, migrated) =>
                if os.exists(migrated) && !os.exists(orig) then os.move.over(migrated, orig)
              }
              // Restore or remove store files
              prevEventBytes match
                case Some(bytes) => os.write.over(eventStore.storeFilePath, bytes)
                case None => if os.exists(eventStore.storeFilePath) then os.remove(eventStore.storeFilePath)
              prevTodoBytes match
                case Some(bytes) => os.write.over(todoStore.storeFilePath, bytes)
                case None => if os.exists(todoStore.storeFilePath) then os.remove(todoStore.storeFilePath)
              prevDaemonsBytes match
                case Some(bytes) => os.write.over(daemonsPath, bytes)
                case None => if os.exists(daemonsPath) then os.remove(daemonsPath)
              if os.exists(markerPath) then os.remove(markerPath)
              if os.exists(backupDir) then os.remove.all(backupDir)
            }.handleError(_ => ()) *> IO.raiseError(err)
          }
    yield res

  private def listLegacyTaskFiles(scheduledDir: os.Path): List[os.Path] =
    if !os.exists(scheduledDir) || !os.isDir(scheduledDir) then Nil
    else os.list(scheduledDir).filter(p => os.isFile(p) && p.ext == "json").sortBy(_.last).toList

  private def readLegacyTasks(file: os.Path): List[ScheduledTask] =
    val raw = os.read(file)
    if raw.trim.isEmpty then Nil
    else
      io.circe.parser.decode[List[ScheduledTask]](raw) match
        case Right(list) => list
        case Left(err) =>
          logger.warnSync(s"Migration skipping unreadable file ${file.last}: ${err.getMessage}")
          Nil

  private def hasPerceptionDaemon(daemonsPath: os.Path): Boolean =
    if !os.exists(daemonsPath) then false
    else
      val store = new DaemonStore(daemonsPath)
      store.load().unsafeRunSync()(using cats.effect.unsafe.implicits.global).exists(_.id == PerceptionDaemonId)

  private def filterPerceptionDaemon(daemonsPath: os.Path): IO[Boolean] =
    if !os.exists(daemonsPath) then IO.pure(false)
    else
      val store = new DaemonStore(daemonsPath)
      store.load().flatMap { list =>
        val filtered = list.filterNot(_.id == PerceptionDaemonId)
        if filtered.size == list.size then IO.pure(false)
        else store.save(filtered).as(true)
      }

  private def upsertMigratedEvents(store: EventTaskStore, incoming: List[EventTask]): IO[Int] =
    if incoming.isEmpty then IO.pure(0)
    else
      store.mutateAll { existing =>
        val existingIds = existing.map(_.id).toSet
        val toAdd = incoming.filterNot(t => existingIds.contains(t.id))
        (existing ++ toAdd, toAdd.size)
      }

  private def deriveTitle(t: ScheduledTask): String =
    t.name
      .map(_.trim)
      .filter(_.nonEmpty)
      .getOrElse {
        val first = t.content.linesIterator.nextOption().getOrElse("").trim
        if first.length <= 48 then first else first.take(48) + "…"
      }

  private def toHumanTodo(t: ScheduledTask, now: Long): HumanTodo =
    val dueAt = t.due
      .flatMap {
        case nebflow.core.scheduler.TodoDue.Once(at, _, _, _) => Some(at)
        case _ => t.nextDueAt
      }
      .orElse(Some(t.triggerAt).filter(_ > 0L))
    HumanTodo(
      id = t.id,
      title = deriveTitle(t),
      notes = t.detail.orElse(Option(t.content).map(_.trim).filter(c => c.nonEmpty && c != deriveTitle(t))),
      listName = t.project.map(_.trim).filter(_.nonEmpty).getOrElse("默认"),
      dueAt = dueAt,
      completed = t.completedAt.isDefined,
      completedAt = t.completedAt,
      pinned = t.priority >= 3,
      createdAt = t.createdAt,
      updatedAt = now,
      legacyId = Some(t.id)
    )

  private def toEventTask(t: ScheduledTask, now: Long): EventTask =
    val title = deriveTitle(t)
    val condOpt = t.condition.map(_.trim).filter(_.nonEmpty)
    val (kind, spec, nextAt) = condOpt match
      case Some(cond) =>
        val (probeKind, probeParam) = ConditionalProbeKind.detectFromCondition(cond)
        val spec = EventTriggerSpec.Conditional(
          probeKind = probeKind,
          probeParam = probeParam,
          intervalMs = 30 * 60 * 1000L,
          nextCheckAt = t.triggerAt,
          repeat = t.repeat,
          conditionState = t.conditionState,
          referencePath = t.referencePath
        )
        (EventTaskKind.Conditional, spec, Some(t.triggerAt))
      case None =>
        val spec = EventTriggerSpec.Scheduled(
          triggerAt = t.triggerAt,
          repeat = t.repeat,
          referencePath = t.referencePath
        )
        (EventTaskKind.Scheduled, spec, Some(t.triggerAt))

    val status =
      if !t.enabled then EventTaskStatus.Paused
      else if t.triggered && t.repeat.isEmpty then EventTaskStatus.Completed
      else EventTaskStatus.Running

    EventTask(
      id = t.id,
      title = if title.nonEmpty then title else s"迁移任务 ${t.id}",
      content = t.content,
      detail = t.detail,
      targetSessionId = t.sessionId,
      kind = kind,
      triggerSpec = spec,
      status = status,
      lastTriggeredAt = t.triggeredAt.orElse(t.lastFiredAt),
      nextTriggerAt = if status == EventTaskStatus.Completed then None else nextAt,
      source = EventTaskSource.Migrated,
      createdAt = t.createdAt,
      updatedAt = now,
      name = t.name,
      idleStreak = t.idleStreak,
      reviewFlag = t.reviewFlag,
      lastFiredAt = t.lastFiredAt,
      revision = t.revision,
      executionPolicy = t.executionPolicy
    )

  /**
   * 显式认领单条旧版 ScheduledTask 并迁入 EventTaskStore / HumanTodoStore（11-24 OQ10）：
   * 先落盘备份，再幂等写入目标 store，确认后从旧 store 撤除；若撤除失败则回滚新写入。
   */
  def claimLegacyTask(
    legacyId: String,
    scheduledStore: ScheduledTaskStore,
    eventStore: EventTaskStore,
    humanTodoStore: HumanTodoStore,
    backupDir: os.Path = PathUtil.dataRoot / "backups",
    now: Long = System.currentTimeMillis(),
    injectFailureAt: Option[String] = None
  ): IO[Either[String, ClaimResult]] =
    scheduledStore.findTaskById(legacyId).flatMap {
      case None =>
        eventStore.findById(legacyId).flatMap {
          case Some(ev) =>
            IO.pure(Right(ClaimResult(legacyId, "event-task", Some(ev), None, "")))
          case None =>
            humanTodoStore.findById(legacyId).map {
              case Some(ht) => Right(ClaimResult(legacyId, "human-todo", None, Some(ht), ""))
              case None => Left(s"Legacy task not found: $legacyId")
            }
        }
      case Some(task) =>
        val backupPath = backupDir / s"claim-${legacyId}-${TsFmt.format(Instant.ofEpochMilli(now))}.json"
        for
          _ <- IO.blocking {
            os.makeDir.all(backupDir)
            os.write.over(backupPath, task.asJson.spaces2)
          }
          res <-
            if task.isTodo then
              val ht = toHumanTodo(task, now)
              (for
                _ <- humanTodoStore.upsertMigrated(List(ht))
                _ <-
                  if injectFailureAt.contains("remove-legacy") then
                    IO.raiseError(new RuntimeException("injected remove-legacy failure"))
                  else IO.unit
                _ <- scheduledStore.cancelTask(legacyId)
              yield Right(ClaimResult(legacyId, "human-todo", None, Some(ht), backupPath.toString)))
                .onError(_ => humanTodoStore.delete(ht.id).attempt.void)
            else
              val ev = toEventTask(task, now)
              for
                alreadyExisted <- eventStore.findById(ev.id).map(_.isDefined)
                _ <- upsertMigratedEvents(eventStore, List(ev))
                out <- (for
                  _ <-
                    if injectFailureAt.contains("remove-legacy") then
                      IO.raiseError(new RuntimeException("injected remove-legacy failure"))
                    else IO.unit
                  _ <- scheduledStore.cancelTask(legacyId)
                yield Right(ClaimResult(legacyId, "event-task", Some(ev), None, backupPath.toString))).onError(_ =>
                  (if alreadyExisted then IO.unit else eventStore.delete(ev.id).attempt.void) *>
                    scheduledStore.addTask(task).attempt.void
                )
              yield out
        yield res
    }
end TodoEventMigration
