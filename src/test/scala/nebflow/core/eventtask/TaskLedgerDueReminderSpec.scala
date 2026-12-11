package nebflow.core.eventtask

import cats.effect.IO
import cats.effect.std.Dispatcher
import io.circe.Json
import munit.CatsEffectSuite
import nebflow.actor.AgentCommand
import nebflow.core.SessionStorePort
import nebflow.core.project.TaskLedgerStore.Status
import nebflow.core.project.TaskEntry
import nebflow.shared.{SessionMeta, UiMessage}

import java.time.Instant
import scala.collection.mutable.ListBuffer

class TaskLedgerDueReminderSpec extends CatsEffectSuite:

  override def beforeEach(context: munit.BeforeEach): Unit =
    nebflow.core.ExecutorRoleGate.resetForSpec()

  private val DayMs = 86_400_000L
  private val T0 = 1_800_000_000_000L

  private def entry(
    id: String,
    title: String = "Task",
    status: String = Status.Open,
    importance: Option[Int] = Some(3),
    dueTime: Option[Long] = None,
    nextCheckAt: Option[Long] = None,
    staleAfter: Option[Long] = None,
    // 缺省 = 新鲜证据（四刀·③ 兜底档位假定「已被追踪」；无证据场景显式传 None）
    lastEvidenceAt: Option[Long] = Some(T0),
    phase: Option[String] = Some("impl"),
    updatedAt: Long = T0 - 10_000L
  ): TaskEntry =
    TaskEntry(
      id = id,
      title = title,
      status = status,
      createdAt = Some(Instant.ofEpochMilli(T0 - 100_000L).toString),
      updatedAt = Some(Instant.ofEpochMilli(updatedAt).toString),
      importance = importance,
      dueTime = dueTime,
      nextCheckAt = nextCheckAt,
      staleAfter = staleAfter,
      lastEvidenceAt = lastEvidenceAt,
      phase = phase
    )

  test("detectTier covers T-7d, T-3d, T-0, overdue, nextCheckAt, staleAfter"):
    assertEquals(
      TaskLedgerDueReminder.detectTier(entry("1", dueTime = Some(T0 + 6 * DayMs)), T0),
      Some(TaskLedgerDueReminder.DueTier.DueT7d)
    )
    assertEquals(
      TaskLedgerDueReminder.detectTier(entry("2", dueTime = Some(T0 + 2 * DayMs)), T0),
      Some(TaskLedgerDueReminder.DueTier.DueT3d)
    )
    assertEquals(
      TaskLedgerDueReminder.detectTier(entry("3", dueTime = Some(T0 + 12 * 3_600_000L)), T0),
      Some(TaskLedgerDueReminder.DueTier.DueT0)
    )
    assertEquals(
      TaskLedgerDueReminder.detectTier(entry("4", dueTime = Some(T0 - 1000L)), T0),
      Some(TaskLedgerDueReminder.DueTier.Overdue)
    )
    assertEquals(
      TaskLedgerDueReminder.detectTier(entry("5", nextCheckAt = Some(T0 - 100L)), T0),
      Some(TaskLedgerDueReminder.DueTier.NextCheck)
    )
    assertEquals(
      TaskLedgerDueReminder.detectTier(entry("6", staleAfter = Some(T0 - 100L)), T0),
      Some(TaskLedgerDueReminder.DueTier.Stale)
    )
    assertEquals(
      TaskLedgerDueReminder.detectTier(entry("7", status = Status.Completed, dueTime = Some(T0 - 100L)), T0),
      None
    )

  test("四刀·③ stale-evidence: open with missing or aged evidence derives the fallback tier"):
    // 缺证据 → 派生兜底档位
    assertEquals(
      TaskLedgerDueReminder.detectTier(entry("e1", lastEvidenceAt = None), T0),
      Some(TaskLedgerDueReminder.DueTier.StaleEvidence)
    )
    // 证据超龄（>30 天窗口）→ 派生兜底档位
    assertEquals(
      TaskLedgerDueReminder.detectTier(
        entry("e2", lastEvidenceAt = Some(T0 - TaskLedgerDueReminder.EvidenceStaleWindowMs - 1000L)),
        T0
      ),
      Some(TaskLedgerDueReminder.DueTier.StaleEvidence)
    )
    // 证据新鲜 → 不派生（其余档位不受影响）
    assertEquals(TaskLedgerDueReminder.detectTier(entry("e3", lastEvidenceAt = Some(T0 - 1000L)), T0), None)
    // 高优先档位（overdue）仍压过 stale-evidence
    assertEquals(
      TaskLedgerDueReminder.detectTier(entry("e4", dueTime = Some(T0 - 1000L), lastEvidenceAt = None), T0),
      Some(TaskLedgerDueReminder.DueTier.Overdue)
    )
    // 同优先级平手时保留先到的原档位（DueT7d 与 stale-evidence 同级，列表序在先者胜）
    assertEquals(
      TaskLedgerDueReminder.detectTier(entry("e6", dueTime = Some(T0 + 6 * DayMs), lastEvidenceAt = None), T0),
      Some(TaskLedgerDueReminder.DueTier.DueT7d)
    )
    // 终态不触发
    assertEquals(
      TaskLedgerDueReminder.detectTier(entry("e5", status = Status.Completed, lastEvidenceAt = None), T0),
      None
    )
    // 历史陈年积压（无 dueTime / 无 nextCheckAt / 无 staleAfter / 无活跃 delegate，且长期无活动记录）不触发 stale-evidence
    val ancientTs = Some(Instant.ofEpochMilli(T0 - TaskLedgerDueReminder.EvidenceStaleWindowMs - 5 * DayMs).toString)
    val ancientBacklog = entry("e7", lastEvidenceAt = None).copy(
      createdAt = ancientTs,
      updatedAt = ancientTs,
      delegateAddress = None
    )
    assertEquals(TaskLedgerDueReminder.detectTier(ancientBacklog, T0), None)
    val missingTsBacklog = entry("e8", lastEvidenceAt = None).copy(
      createdAt = None,
      updatedAt = None,
      delegateAddress = None
    )
    assertEquals(TaskLedgerDueReminder.detectTier(missingTsBacklog, T0), None)
    // 有活跃 delegate 的陈旧任务仍需跟进
    val activeDelegated = ancientBacklog.copy(id = "e9", delegateAddress = Some("delegate:nebflow-1234"))
    assertEquals(
      TaskLedgerDueReminder.detectTier(activeDelegated, T0),
      Some(TaskLedgerDueReminder.DueTier.StaleEvidence)
    )

  test("evaluate coalesces all due tasks into 1 summary, records all for backoff, and enforces global cooldown"):
    val tasks = List(
      entry("10", "Low imp overdue", importance = Some(1), dueTime = Some(T0 - 1000L)),
      entry("20", "High imp overdue", importance = Some(5), dueTime = Some(T0 - 1000L)),
      entry("30", "Med imp nextCheck", importance = Some(3), nextCheckAt = Some(T0 - 500L))
    )
    val (summary1, state1) =
      TaskLedgerDueReminder.evaluateSummary(tasks, TaskLedgerDueReminder.ReminderState(), T0, maxItems = 2)
    assertEquals(summary1.totalCount, 3)
    assertEquals(summary1.topAlerts.map(_.task.id), List("20", "30"))
    // 全部 3 条（含未展示的 #10）均写入退避记录，杜绝后续 tick 拆批连发
    assertEquals(state1.records.keySet, Set("10", "20", "30"))
    assertEquals(state1.lastDispatchedAt, Some(T0))

    // 10s later & 20s later: zero alerts (both per-task backoff and global cooldown)
    val (summary2, state2) = TaskLedgerDueReminder.evaluateSummary(tasks, state1, T0 + 10_000L, maxItems = 2)
    assert(summary2.isEmpty)
    val (summary3, state3) = TaskLedgerDueReminder.evaluateSummary(tasks, state2, T0 + 20_000L, maxItems = 2)
    assert(summary3.isEmpty)

    // Even a brand new due task arriving 15s later is held until globalCooldownMs elapses
    val tasksWithNew = tasks :+ entry("40", "Brand new overdue", importance = Some(5), dueTime = Some(T0 - 500L))
    val (summary4, state4) = TaskLedgerDueReminder.evaluateSummary(tasksWithNew, state3, T0 + 15_000L, maxItems = 2)
    assert(summary4.isEmpty)

    // Once globalCooldownMs (30m) elapses, only the new unalerted #40 fires
    val (summary5, _) =
      TaskLedgerDueReminder.evaluateSummary(
        tasksWithNew,
        state4,
        T0 + TaskLedgerDueReminder.DefaultGlobalCooldownMs,
        maxItems = 2
      )
    assertEquals(summary5.totalCount, 1)
    assertEquals(summary5.topAlerts.map(_.task.id), List("40"))

  test("auto-clearing without <report>: updating lastEvidenceAt/phase/nextCheckAt/status clears alert"):
    val t1 = entry("1", "Overdue task", dueTime = Some(T0 - 1000L))
    val (alerts1, state1) = TaskLedgerDueReminder.evaluate(List(t1), TaskLedgerDueReminder.ReminderState(), T0)
    assertEquals(alerts1.map(_.task.id), List("1"))

    // Agent updates lastEvidenceAt and pushes nextCheckAt to future (no <report> needed)
    val t1Updated = t1.copy(
      lastEvidenceAt = Some(T0 + 5_000L),
      nextCheckAt = Some(T0 + 3_600_000L),
      phase = Some("verifying"),
      updatedAt = Some(Instant.ofEpochMilli(T0 + 5_000L).toString)
    )
    val (alerts2, state2) = TaskLedgerDueReminder.evaluate(List(t1Updated), state1, T0 + 10_000L)
    assertEquals(alerts2, Nil)

    // When the new nextCheckAt arrives, it alerts again
    val (alerts3, state3) = TaskLedgerDueReminder.evaluate(List(t1Updated), state2, T0 + 3_600_000L)
    assertEquals(alerts3.map(_.task.id), List("1"))
    assertEquals(alerts3.head.tier, TaskLedgerDueReminder.DueTier.NextCheck)

    // Completing task permanently clears its record
    val t1Done =
      t1Updated.copy(status = Status.Completed, updatedAt = Some(Instant.ofEpochMilli(T0 + 3_601_000L).toString))
    val (alerts4, state4) = TaskLedgerDueReminder.evaluate(List(t1Done), state3, T0 + 3_602_000L)
    assertEquals(alerts4, Nil)
    assert(!state4.records.contains("1"))

  test("EventTaskService.fireDueTasks injects ledger due alert through Schedule InjectionChannel"):
    val tempRoot = os.Path(java.nio.file.Files.createTempDirectory("ledger-due-sched-"))
    try
      val taskStore = new EventTaskStore(tempRoot / "event-tasks")
      val routed = ListBuffer.empty[(String, AgentCommand.ExternalEvent)]
      val appendedUi = ListBuffer.empty[(String, List[UiMessage])]
      val broadcasts = ListBuffer.empty[Json]

      val sessionStore: SessionStorePort = new SessionStorePort:
        def getSessionMeta(id: String): IO[Option[SessionMeta]] =
          IO.pure(Some(SessionMeta(id, id, 0L, 0L, false)))
        def getActiveId: IO[String] = IO.pure("root-sess-1")
        def appendUiMessages(sessionId: String, msgs: List[UiMessage]): IO[Unit] =
          IO.delay { appendedUi += ((sessionId, msgs)) }.void
        def getFolderName(folderId: String): Option[String] = None
        def flushPendingUiWrites: IO[Unit] = IO.unit
        def flushPendingMessages: IO[Unit] = IO.unit
        def getUiMessages(sessionId: String, offset: Int, limit: Int): IO[(List[UiMessage], Int)] =
          IO.pure((Nil, 0))
        def getTotalUiMessageCount(sessionId: String): IO[Int] = IO.pure(0)

      val now = System.currentTimeMillis()
      val dueEntry = entry("3988", "Verify phase3 schedule", importance = Some(5), dueTime = Some(now - 5_000L))
      val monitor = new TaskLedgerDueReminder(
        stateFile = tempRoot / "task-ledger-due-state.json",
        loadTasks = () => List(dueEntry)
      )

      Dispatcher
        .parallel[IO]
        .use { dispatcher =>
          val svc = new EventTaskService(
            dispatcher = dispatcher,
            store = taskStore,
            routeToAgent = (sid, ev) => IO.delay { routed += ((sid, ev)) }.void,
            broadcast = j => IO.delay { broadcasts += j }.void,
            sessionStore = sessionStore,
            taskLedgerDueReminder = Some(monitor)
          )
          svc.fireDueTasks() *> svc.fireDueTasks()
        }
        .map { _ =>
          // Fired exactly once across two consecutive ticks
          assertEquals(routed.size, 1)
          assertEquals(routed.head._1, "root-sess-1")
          assert(routed.head._2.payload.contains("#3988"))
          assert(routed.head._2.payload.contains("自动消警"))
          assertEquals(appendedUi.size, 1)
          val uiMsg = appendedUi.head._2.head.asInstanceOf[UiMessage.User]
          assertEquals(uiMsg.injected, true)
          assertEquals(uiMsg.source, Some("schedule"))
          assertEquals(uiMsg.eventType, Some("trigger"))
        }
    finally os.remove.all(tempRoot)

  test("60+ overdue/stale tasks coalesce into exactly 1 summary notification and do not re-fire in cooldown"):
    val tempRoot = os.Path(java.nio.file.Files.createTempDirectory("ledger-due-coalesce-"))
    try
      val taskStore = new EventTaskStore(tempRoot / "event-tasks")
      val routed = ListBuffer.empty[(String, AgentCommand.ExternalEvent)]
      val appendedUi = ListBuffer.empty[(String, List[UiMessage])]
      val broadcasts = ListBuffer.empty[Json]

      val sessionStore: SessionStorePort = new SessionStorePort:
        def getSessionMeta(id: String): IO[Option[SessionMeta]] =
          IO.pure(Some(SessionMeta(id, id, 0L, 0L, false)))
        def getActiveId: IO[String] = IO.pure("root-sess-1")
        def appendUiMessages(sessionId: String, msgs: List[UiMessage]): IO[Unit] =
          IO.delay { appendedUi += ((sessionId, msgs)) }.void
        def getFolderName(folderId: String): Option[String] = None
        def flushPendingUiWrites: IO[Unit] = IO.unit
        def flushPendingMessages: IO[Unit] = IO.unit
        def getUiMessages(sessionId: String, offset: Int, limit: Int): IO[(List[UiMessage], Int)] =
          IO.pure((Nil, 0))
        def getTotalUiMessageCount(sessionId: String): IO[Int] = IO.pure(0)

      var now = 1_800_000_000_000L
      val manyTasks = (1 to 60).toList.map { i =>
        if i <= 25 then
          entry(f"t-$i%03d", s"Overdue #$i", importance = Some(5), dueTime = Some(now - i * 1000L), updatedAt = now)
        else
          entry(
            f"t-$i%03d",
            s"Stale #$i",
            importance = Some(2),
            lastEvidenceAt = None,
            updatedAt = now - 1000L
          )
      }
      val monitor = new TaskLedgerDueReminder(
        stateFile = tempRoot / "task-ledger-due-state.json",
        loadTasks = () => manyTasks,
        maxItems = 10
      )

      Dispatcher
        .parallel[IO]
        .use { dispatcher =>
          val svc = new EventTaskService(
            dispatcher = dispatcher,
            store = taskStore,
            routeToAgent = (sid, ev) => IO.delay { routed += ((sid, ev)) }.void,
            broadcast = j => IO.delay { broadcasts += j }.void,
            sessionStore = sessionStore,
            clock = () => now,
            taskLedgerDueReminder = Some(monitor)
          )
          for
            _ <- svc.fireDueTasks()
            _ <- IO { now += 15_000L }
            _ <- svc.fireDueTasks()
            _ <- IO { now += 30_000L }
            _ <- svc.fireDueTasks()
            _ <- IO { now += 10 * 60_000L }
            _ <- svc.fireDueTasks()
          yield ()
        }
        .map { _ =>
          assertEquals(routed.size, 1)
          assertEquals(appendedUi.size, 1)
          val payload = routed.head._2.payload
          assert(payload.contains("共 60 条任务到达核验窗口"))
          assert(payload.contains("展示最需关注的前 10 条"))
          assert(payload.contains("按类别汇总："))
          assert(payload.contains("overdue=25"))
          assert(payload.contains("stale-evidence=35"))
          assert(payload.contains("按重要度汇总："))
          assert(payload.contains("其余 50 条已合并计入本次冷却周期"))
        }
    finally os.remove.all(tempRoot)

end TaskLedgerDueReminderSpec
