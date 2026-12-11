package nebflow.core.scheduler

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

  test("evaluate sorts by importance desc, caps at maxItems, and suppresses repeated polls within backoff"):
    val tasks = List(
      entry("10", "Low imp overdue", importance = Some(1), dueTime = Some(T0 - 1000L)),
      entry("20", "High imp overdue", importance = Some(5), dueTime = Some(T0 - 1000L)),
      entry("30", "Med imp nextCheck", importance = Some(3), nextCheckAt = Some(T0 - 500L))
    )
    val (alerts1, state1) =
      TaskLedgerDueReminder.evaluate(tasks, TaskLedgerDueReminder.ReminderState(), T0, maxItems = 2)
    assertEquals(alerts1.map(_.task.id), List("20", "30"))

    // 10s later: already alerted tasks suppressed within 24h backoff, only unalerted #10 fires
    val (alerts2, state2) = TaskLedgerDueReminder.evaluate(tasks, state1, T0 + 10_000L, maxItems = 2)
    assertEquals(alerts2.map(_.task.id), List("10"))

    // Another 10s later: all 3 in backoff -> zero alerts
    val (alerts3, _) = TaskLedgerDueReminder.evaluate(tasks, state2, T0 + 20_000L, maxItems = 2)
    assertEquals(alerts3, Nil)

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

  test("ScheduledTaskService.fireDueTasksBody injects ledger due alert through Schedule InjectionChannel"):
    val tempRoot = os.Path(java.nio.file.Files.createTempDirectory("ledger-due-sched-"))
    try
      val taskStore = new ScheduledTaskStore(tempRoot / "scheduled-tasks")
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
          val svc = new ScheduledTaskService(
            dispatcher = dispatcher,
            taskStore = taskStore,
            routeToAgent = (sid, ev) => IO.delay { routed += ((sid, ev)) }.void,
            broadcast = j => IO.delay { broadcasts += j }.void,
            sessionStore = sessionStore,
            taskLedgerDueReminder = Some(monitor)
          )
          svc.fireDueTasksBody *> svc.fireDueTasksBody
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

end TaskLedgerDueReminderSpec
