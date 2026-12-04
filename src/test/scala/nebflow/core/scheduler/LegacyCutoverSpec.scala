package nebflow.core.scheduler

import cats.effect.IO
import io.circe.Json
import io.circe.syntax.*
import munit.CatsEffectSuite
import nebflow.core.eventtask.{EventTask, EventTaskKind, EventTaskSource, EventTaskStore, EventTriggerSpec}
import nebflow.core.todo.HumanTodoStore
import nebflow.core.tools.{ScheduleTool, ToolContext}

import scala.collection.mutable.ListBuffer

class LegacyCutoverSpec extends CatsEffectSuite:

  private val tempRoot: os.Path = os.pwd / "target" / "test-legacy-cutover"

  private def resetRoot(): IO[Unit] = IO.blocking {
    if os.exists(tempRoot) then os.remove.all(tempRoot)
    os.makeDir.all(tempRoot / "scheduled-tasks")
  }

  test("AskTodoBridge mirrors attach and retire to HumanTodoStore when wired"):
    val schedStore = new ScheduledTaskStore(tempRoot / "scheduled-tasks")
    val humanStore = new HumanTodoStore(tempRoot / "human-todos")
    val frames = ListBuffer.empty[Json]
    val bridge = new AskTodoBridge(
      schedStore,
      None,
      j => IO.delay { frames += j }.void,
      Some(humanStore)
    )
    for
      _ <- resetRoot()
      _ <- bridge.attach("s1", "req-1", "是否继续部署？", "coder", Some("stand"))
      todosAfterAttach <- humanStore.listAll()
      _ = assert(todosAfterAttach.exists(_.id == "ask-req-1"))
      _ <- bridge.retire("req-1")
      todosAfterRetire <- humanStore.listAll()
    yield
      assert(!todosAfterRetire.exists(_.id == "ask-req-1"))
      assert(frames.exists(_.hcursor.get[String]("type").toOption.contains("humanTodoCreated")))
      assert(frames.exists(_.hcursor.get[String]("type").toOption.contains("humanTodoDeleted")))

  test("ScheduleTool rejects edit on un-claimed legacy row and routes EventTask edit"):
    val schedStore = new ScheduledTaskStore(tempRoot / "scheduled-tasks")
    val eventStore = new EventTaskStore(tempRoot / "event-tasks")
    val now = 1_764_672_000_000L
    val legacy = ScheduledTask.create("s1", "旧任务", now + 60_000L, name = Some("旧任务"))
    val ev = EventTask.create(
      title = "新任务",
      content = "新任务内容",
      targetSessionId = "s1",
      kind = EventTaskKind.Scheduled,
      triggerSpec = EventTriggerSpec.Scheduled(now + 60_000L, None),
      source = EventTaskSource.User,
      now = now
    )
    for
      _ <- resetRoot()
      _ <- schedStore.addTask(legacy)
      _ <- eventStore.create(ev)
      sr = nebflow.agent.SharedResources(
        scheduledTaskStore = schedStore,
        eventTaskStore = eventStore
      )
      ctx = ToolContext(sessionId = "s1", sharedResources = Some(sr))
      legacyEdit <- ScheduleTool.call(
        io.circe.JsonObject("action" -> "edit".asJson, "id" -> legacy.id.asJson, "content" -> "改写".asJson),
        ctx
      )
      evEdit <- ScheduleTool.call(
        io.circe.JsonObject("action" -> "edit".asJson, "id" -> ev.id.asJson, "content" -> "已更新内容".asJson),
        ctx
      )
      updatedEv <- eventStore.findById(ev.id)
    yield
      assert(legacyEdit.isLeft)
      assert(legacyEdit.swap.toOption.get.message.contains("迁入"))
      assert(evEdit.isRight)
      assertEquals(updatedEv.map(_.content), Some("已更新内容"))
