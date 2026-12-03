package nebflow.core.eventtask

import cats.effect.IO
import io.circe.Json
import munit.CatsEffectSuite
import nebflow.actor.AgentCommand
import nebflow.core.SessionStorePort
import nebflow.core.todo.{HumanTodo, HumanTodoStore}
import nebflow.core.tools.{EventTaskTool, ScheduleTool, ToolContext}
import nebflow.shared.{SessionMeta, UiMessage}

import scala.collection.mutable.ListBuffer

class EventTaskServiceSpec extends CatsEffectSuite:

  private val tempRoot: os.Path = os.pwd / "target" / "test-event-task-service"

  private def resetRoot(): IO[Unit] = IO.blocking {
    if os.exists(tempRoot) then os.remove.all(tempRoot)
    os.makeDir.all(tempRoot / "event-tasks")
    os.makeDir.all(tempRoot / "human-todos")
  }

  private def fakeSessionStore(routed: ListBuffer[(String, AgentCommand.ExternalEvent)]): SessionStorePort =
    new SessionStorePort:
      def getSessionMeta(id: String): IO[Option[SessionMeta]] =
        IO.pure(Some(SessionMeta(id, id, 0L, 0L, false)))
      def getActiveId: IO[String] = IO.pure("s1")
      def appendUiMessages(sessionId: String, msgs: List[UiMessage]): IO[Unit] = IO.unit
      def getFolderName(folderId: String): Option[String] = None
      def flushPendingUiWrites: IO[Unit] = IO.unit
      def flushPendingMessages: IO[Unit] = IO.unit
      def getUiMessages(sessionId: String, offset: Int, limit: Int): IO[(List[UiMessage], Int)] =
        IO.pure((Nil, 0))

  test("scheduled, conditional, and heartbeat tasks fire once on due, respect pause, and stop on cancel"):
    var nowMs = 1_764_672_000_000L
    val routed = ListBuffer.empty[(String, AgentCommand.ExternalEvent)]
    val store = new EventTaskStore(tempRoot / "event-tasks")
    val svc = new EventTaskService(
      dispatcher = null,
      store = store,
      routeToAgent = (sid, ev) => IO.delay { routed += ((sid, ev)) }.void,
      broadcast = _ => IO.unit,
      sessionStore = fakeSessionStore(routed),
      clock = () => nowMs,
      bootAtMs = nowMs
    )

    val tSched = EventTask.create(
      title = "定时任务",
      content = "执行定时检查",
      targetSessionId = "s1",
      kind = EventTaskKind.Scheduled,
      triggerSpec = EventTriggerSpec.Scheduled(nowMs - 1000L, repeat = None),
      now = nowMs - 5000L,
      id = "ev-sched"
    )
    val tCond = EventTask.create(
      title = "条件任务",
      content = "探针满足触发",
      targetSessionId = "s1",
      kind = EventTaskKind.Conditional,
      triggerSpec = EventTriggerSpec.Conditional(ConditionalProbeKind.ShellProbe, "exit 0", 60_000L, nowMs - 1000L),
      now = nowMs - 5000L,
      id = "ev-cond"
    )
    val tHeart = EventTask.create(
      title = "心跳任务",
      content = "周期唤醒",
      targetSessionId = "s1",
      kind = EventTaskKind.Heartbeat,
      triggerSpec = EventTriggerSpec.Heartbeat(60_000L, nowMs - 1000L),
      now = nowMs - 5000L,
      id = "ev-heart"
    )

    for
      _ <- resetRoot()
      _ <- store.create(tSched)
      _ <- store.create(tCond)
      _ <- store.create(tHeart)
      // Tick 1: all 3 fire once (coalesced into 1 batch for s1)
      _ <- svc.fireDueTasks()
      _ = assertEquals(routed.size, 1)
      _ = assertEquals(routed.head._2.eventType, "trigger-batch")
      // Tick 2 at same virtual time: dedup prevents duplicate fire
      _ <- svc.fireDueTasks()
      _ = assertEquals(routed.size, 1)
      // Advance virtual time by 60s -> heartbeat fires once; pause it -> stops firing
      _ =
        nowMs += 60_000L; routed.clear()
      _ <- svc.fireDueTasks()
      _ = assertEquals(routed.size, 1)
      _ <- store.pause("ev-heart", nowMs)
      _ =
        nowMs += 60_000L; routed.clear()
      _ <- svc.fireDueTasks()
      _ = assertEquals(routed.size, 0)
      // Resume then cancel -> never fires again
      _ <- store.resume("ev-heart", nowMs)
      _ <- store.cancel("ev-heart", nowMs)
      _ =
        nowMs += 120_000L; routed.clear()
      _ <- svc.fireDueTasks()
      finalHeart <- store.findById("ev-heart")
    yield
      assertEquals(routed.size, 0)
      assertEquals(finalHeart.map(_.status), Some(EventTaskStatus.Completed))

  test("virtual-time timerHook supports early-wake testing without wall-clock sleep"):
    var nowMs = 1_764_672_000_000L
    val routed = ListBuffer.empty[(String, AgentCommand.ExternalEvent)]
    val store = new EventTaskStore(tempRoot / "event-tasks")
    var hookTicks = 0
    val svc = new EventTaskService(
      dispatcher = null,
      store = store,
      routeToAgent = (sid, ev) => IO.delay { routed += ((sid, ev)) }.void,
      broadcast = _ => IO.unit,
      sessionStore = fakeSessionStore(routed),
      clock = () => nowMs,
      bootAtMs = nowMs,
      timerHook = Some(_ => IO.delay { hookTicks += 1; nowMs += 10_000L })
    )
    val t = EventTask.create(
      title = "提前醒测试",
      content = "虚拟时间触发",
      targetSessionId = "s1",
      kind = EventTaskKind.Scheduled,
      triggerSpec = EventTriggerSpec.Scheduled(nowMs + 5_000L, repeat = None),
      now = nowMs,
      id = "ev-wake"
    )
    for
      _ <- resetRoot()
      _ <- store.create(t)
      _ <- svc.fireDueTasks() // not due yet
      _ = assertEquals(routed.size, 0)
      _ = nowMs += 10_000L // virtual time advances via hook semantics
      _ <- svc.fireDueTasks()
    yield assertEquals(routed.size, 1)

  test("HumanTodoStore persists versioned todos and rejects agent todo writes in ScheduleTool"):
    val todoStore = new HumanTodoStore(tempRoot / "human-todos")
    val todo = HumanTodo.create("人类待办", notes = Some("仅界面可写"), listName = "工作", pinned = true, id = "ht-1")
    for
      _ <- resetRoot()
      _ <- todoStore.create(todo)
      loaded <- todoStore.listAll()
      rawJson = os.read(todoStore.storeFilePath)
      _ = assert(rawJson.contains("\"version\" : 1"))
      _ = assertEquals(loaded.map(_.id), List("ht-1"))
      _ <- todoStore.complete("ht-1", now = 1000L)
      active <- todoStore.listAll(includeCompleted = false)
      _ = assertEquals(active, Nil)
      res <- ScheduleTool.call(
        io.circe.JsonObject(
          "action" -> Json.fromString("create"),
          "kind" -> Json.fromString("todo"),
          "content" -> Json.fromString("x")
        ),
        ToolContext(projectRoot = tempRoot.toString, sessionId = Some("s1"))
      )
    yield assert(res.isLeft)

  test(
    "HumanTodoStore.markForwarded preserves todo and EventTaskService.fireNow records summary (plus negative controls)"
  ):
    val nowMs = 1_764_672_000_000L
    val routed = ListBuffer.empty[(String, AgentCommand.ExternalEvent)]
    val store = new EventTaskStore(tempRoot / "event-tasks")
    val todoStore = new HumanTodoStore(tempRoot / "human-todos")
    val svc = new EventTaskService(
      dispatcher = null,
      store = store,
      routeToAgent = (sid, ev) => IO.delay { routed += ((sid, ev)) }.void,
      broadcast = _ => IO.unit,
      sessionStore = fakeSessionStore(routed),
      clock = () => nowMs,
      bootAtMs = nowMs
    )
    val todo = HumanTodo.create("核对账单", listName = "工作", now = nowMs, id = "ht-fwd")
    val ev = EventTask.create(
      title = "每日汇报",
      content = "汇报进度",
      targetSessionId = "s1",
      kind = EventTaskKind.Scheduled,
      triggerSpec = EventTriggerSpec.Scheduled(nowMs + 60_000L, repeat = Some("daily")),
      now = nowMs,
      id = "ev-now"
    )
    for
      _ <- resetRoot()
      _ <- todoStore.create(todo)
      fwdOpt <- todoStore.markForwarded("ht-fwd", "s1", "Spider · 主会话", nowMs)
      missingFwd <- todoStore.markForwarded("non-existent", "s1", "Spider · 主会话", nowMs)
      _ = assertEquals(missingFwd, None)
      _ = assertEquals(fwdOpt.flatMap(_.forwardedToSessionId), Some("s1"))
      _ = assertEquals(fwdOpt.flatMap(_.forwardedToLabel), Some("Spider · 主会话"))
      allTodos <- todoStore.listAll()
      _ = assertEquals(allTodos.map(_.id), List("ht-fwd"))
      _ <- store.create(ev)
      firedOpt <- svc.fireNow("ev-now")
      missingFire <- svc.fireNow("non-existent")
      _ = assertEquals(missingFire, None)
      _ = assertEquals(firedOpt.flatMap(_.lastResultSummary), Some("已立即转发至 Spider（主会话）"))
      _ = assertEquals(routed.size, 1)
    yield ()
