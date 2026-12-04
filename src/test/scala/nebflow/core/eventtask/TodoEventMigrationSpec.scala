package nebflow.core.eventtask

import cats.effect.IO
import io.circe.syntax.*
import munit.CatsEffectSuite
import nebflow.core.daemon.{DaemonConfig, DaemonConfigFile, DaemonStore}
import nebflow.core.scheduler.ScheduledTask
import nebflow.core.todo.HumanTodoStore

import java.nio.file.Files

class TodoEventMigrationSpec extends CatsEffectSuite:

  private val tempRoot: os.Path = os.pwd / "target" / "test-todo-event-migration"

  private def resetRoot(): IO[Unit] = IO.blocking {
    if os.exists(tempRoot) then os.remove.all(tempRoot)
    os.makeDir.all(tempRoot / "scheduled-tasks")
  }

  private def seedFixtures(): IO[(Array[Byte], Array[Byte], Array[Byte])] = IO.blocking {
    val now = 1_764_672_000_000L
    val todo1 = ScheduledTask.create(
      "s1",
      "买咖啡豆",
      now,
      name = Some("买咖啡豆"),
      kind = Some("todo"),
      project = Some("生活"),
      priority = 3
    )
    val todo2 = ScheduledTask.create("s1", "核对账单", now, name = Some("核对账单"), kind = Some("todo"), project = Some("工作"))
    val sched1 = ScheduledTask.create("s1", "每日晨报", now + 3600_000L, repeat = Some("daily"), name = Some("每日晨报"))
    val cond1 = ScheduledTask.create("s1", "分支哨兵", now + 60_000L, name = Some("分支哨兵"), condition = Some("exit 0"))

    val todosFile = tempRoot / "scheduled-tasks" / "s1-todos.json"
    val eventsFile = tempRoot / "scheduled-tasks" / "s1-events.json"
    os.write.over(todosFile, List(todo1, todo2).asJson.spaces2)
    os.write.over(eventsFile, List(sched1, cond1).asJson.spaces2)

    val perception = DaemonConfig(
      id = "perception-daemon",
      name = "感知守护进程",
      command = List("java", "-version"),
      autoStart = true,
      restartOnExit = true,
      port = Some(53557),
      healthCheckSec = 15
    )
    val custom = DaemonConfig(
      id = "custom-worker",
      name = "自定义进程",
      command = List("echo", "hi"),
      autoStart = false
    )
    val daemonsFile = tempRoot / "daemons.json"
    os.write.over(daemonsFile, DaemonConfigFile(List(perception, custom)).asJson.noSpaces)

    (os.read.bytes(todosFile), os.read.bytes(eventsFile), os.read.bytes(daemonsFile))
  }

  test("dryRun reports accurate counts and classifications without mutating files"):
    for
      _ <- resetRoot()
      _ <- seedFixtures()
      preview <- TodoEventMigration.dryRun(tempRoot)
    yield
      assertEquals(preview.todoCount, 2)
      assertEquals(preview.scheduledCount, 1)
      assertEquals(preview.conditionalCount, 1)
      assert(preview.perceptionDaemonRemoved)
      assert(!preview.alreadyMigrated)
      assertEquals(preview.classifications.size, 4)
      assert(!os.exists(tempRoot / "human-todos" / "todos.json"))
      assert(!os.exists(tempRoot / "event-tasks" / "event-tasks.json"))

  test("migrate creates byte-identical backups, migrates stores, renames legacy files, and is idempotent"):
    for
      _ <- resetRoot()
      (origTodosBytes, origEventsBytes, origDaemonsBytes) <- seedFixtures()
      res1 <- TodoEventMigration.migrate(tempRoot, now = 1_764_672_100_000L)
      _ = assert(!res1.skipped)
      _ = assertEquals(res1.todoMigrated, 2)
      _ = assertEquals(res1.eventTasksMigrated, 2)
      _ = assert(res1.perceptionDaemonRemoved)
      backupPath = os.Path(res1.backupDir.get)
      _ = assert(
        java.util.Arrays
          .equals(Files.readAllBytes((backupPath / "scheduled-tasks" / "s1-todos.json").toNIO), origTodosBytes)
      )
      _ = assert(
        java.util.Arrays
          .equals(Files.readAllBytes((backupPath / "scheduled-tasks" / "s1-events.json").toNIO), origEventsBytes)
      )
      _ = assert(java.util.Arrays.equals(Files.readAllBytes((backupPath / "daemons.json").toNIO), origDaemonsBytes))
      // Legacy files renamed, not deleted
      _ = assert(!os.exists(tempRoot / "scheduled-tasks" / "s1-todos.json"))
      _ = assert(os.exists(tempRoot / "scheduled-tasks" / "s1-todos.json.migrated"))
      _ = assert(os.exists(tempRoot / "scheduled-tasks" / "s1-events.json.migrated"))
      // Verify new stores
      todos <- new HumanTodoStore(tempRoot / "human-todos").listAll()
      events <- new EventTaskStore(tempRoot / "event-tasks").listAll()
      daemons <- new DaemonStore(tempRoot / "daemons.json").load()
      _ = assertEquals(todos.size, 2)
      _ = assertEquals(events.size, 2)
      _ = assertEquals(daemons.map(_.id), List("custom-worker"))
      // Idempotent re-run
      res2 <- TodoEventMigration.migrate(tempRoot, now = 1_764_672_200_000L)
      _ = assert(res2.skipped)
      todosAfter <- new HumanTodoStore(tempRoot / "human-todos").listAll()
      eventsAfter <- new EventTaskStore(tempRoot / "event-tasks").listAll()
    yield
      assertEquals(todosAfter.size, 2)
      assertEquals(eventsAfter.size, 2)

  test("fault injection during migration rolls back dataRoot to exact pre-migration state"):
    for
      _ <- resetRoot()
      (origTodosBytes, origEventsBytes, origDaemonsBytes) <- seedFixtures()
      attempt <- TodoEventMigration
        .migrate(tempRoot, now = 1_764_672_300_000L, injectFailureAt = Some("rename-legacy"))
        .attempt
    yield
      assert(attempt.isLeft)
      assert(os.exists(tempRoot / "scheduled-tasks" / "s1-todos.json"))
      assert(os.exists(tempRoot / "scheduled-tasks" / "s1-events.json"))
      assert(!os.exists(tempRoot / "scheduled-tasks" / "s1-todos.json.migrated"))
      assert(!os.exists(tempRoot / "human-todos" / "todos.json"))
      assert(!os.exists(tempRoot / "event-tasks" / "event-tasks.json"))
      assert(java.util.Arrays.equals(os.read.bytes(tempRoot / "scheduled-tasks" / "s1-todos.json"), origTodosBytes))
      assert(java.util.Arrays.equals(os.read.bytes(tempRoot / "scheduled-tasks" / "s1-events.json"), origEventsBytes))
      assert(java.util.Arrays.equals(os.read.bytes(tempRoot / "daemons.json"), origDaemonsBytes))

  test("claimLegacyTask migrates a single legacy scheduled task on explicit user claim and is idempotent"):
    for
      _ <- resetRoot()
      _ <- seedFixtures()
      schedStore = new nebflow.core.scheduler.ScheduledTaskStore(tempRoot / "scheduled-tasks")
      eventStore = new EventTaskStore(tempRoot / "event-tasks")
      todoStore = new HumanTodoStore(tempRoot / "human-todos")
      beforePending <- schedStore.getAllPendingTasks
      target = beforePending.find(t => !t.isTodo && t.name.contains("每日晨报")).get
      res1 <- TodoEventMigration.claimLegacyTask(
        target.id,
        schedStore,
        eventStore,
        todoStore,
        backupDir = tempRoot / "backups",
        now = 1_764_672_400_000L
      )
      _ = assert(res1.isRight)
      _ = assertEquals(res1.toOption.get.targetBucket, "event-task")
      _ = assert(os.exists(os.Path(res1.toOption.get.backupFile)))
      afterLegacy <- schedStore.findTaskById(target.id)
      afterEvent <- eventStore.findById(target.id)
      _ = assertEquals(afterLegacy, None)
      _ = assert(afterEvent.isDefined)
      // Idempotent second call
      res2 <- TodoEventMigration.claimLegacyTask(
        target.id,
        schedStore,
        eventStore,
        todoStore,
        backupDir = tempRoot / "backups",
        now = 1_764_672_500_000L
      )
    yield assert(res2.isRight)

  test("claimLegacyTask rolls back eventStore when removing legacy row fails"):
    for
      _ <- resetRoot()
      _ <- seedFixtures()
      schedStore = new nebflow.core.scheduler.ScheduledTaskStore(tempRoot / "scheduled-tasks")
      eventStore = new EventTaskStore(tempRoot / "event-tasks")
      todoStore = new HumanTodoStore(tempRoot / "human-todos")
      beforePending <- schedStore.getAllPendingTasks
      target = beforePending.find(t => !t.isTodo).get
      attempt <- TodoEventMigration
        .claimLegacyTask(
          target.id,
          schedStore,
          eventStore,
          todoStore,
          backupDir = tempRoot / "backups",
          injectFailureAt = Some("remove-legacy")
        )
        .attempt
      afterLegacy <- schedStore.findTaskById(target.id)
      afterEvent <- eventStore.findById(target.id)
    yield
      assert(attempt.isLeft)
      assert(afterLegacy.isDefined)
      assertEquals(afterEvent, None)
