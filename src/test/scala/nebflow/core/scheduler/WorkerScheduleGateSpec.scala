package nebflow.core.scheduler

import cats.effect.IO
import munit.CatsEffectSuite
import nebflow.actor.AgentCommand
import nebflow.core.ExecutorRoleGate
import nebflow.core.SessionStorePort
import nebflow.shared.{PathUtil, SessionMeta, UiMessage}

import scala.collection.mutable.ListBuffer

/**
 * worker-executor-only 批（作者令 2026-11-29 20:38：从机禁自主调度）：引擎角色门
 * 关闭 ⇒ fireDueTasks 整轮跳过——到点任务不评估、不触发、不注入会话；门未安装/
 * 打开 ⇒ 既有触发语义零变化（同轮触发恰好一次）。
 */
class WorkerScheduleGateSpec extends CatsEffectSuite:

  private val tempRoot: os.Path = os.Path {
    java.nio.file.Files.createTempDirectory("nb-worker-sched-gate-")
  }
  PathUtil.setDataRoot(tempRoot)

  private val taskStore: ScheduledTaskStore = new ScheduledTaskStore(tempRoot / "scheduled-tasks")

  private val routed = ListBuffer.empty[(String, AgentCommand.ExternalEvent)]
  private val appendedUi = ListBuffer.empty[(String, List[UiMessage])]

  private def fakeSessionStore(metaIds: Set[String], activeId: String): SessionStorePort =
    new SessionStorePort:
      def getSessionMeta(id: String): IO[Option[SessionMeta]] =
        IO.pure(if metaIds.contains(id) then Some(SessionMeta(id, id, 0L, 0L, false)) else None)
      def getActiveId: IO[String] = IO.pure(activeId)
      def appendUiMessages(sessionId: String, msgs: List[UiMessage]): IO[Unit] =
        IO.delay { appendedUi += ((sessionId, msgs)) }.void
      def getFolderName(folderId: String): Option[String] = None
      def flushPendingUiWrites: IO[Unit] = IO.unit
      def flushPendingMessages: IO[Unit] = IO.unit
      def getUiMessages(sessionId: String, offset: Int, limit: Int): IO[(List[UiMessage], Int)] =
        IO.pure((Nil, 0))

  private def mkService(): ScheduledTaskService =
    routed.clear(); appendedUi.clear()
    new ScheduledTaskService(
      dispatcher = null,
      taskStore = taskStore,
      routeToAgent = (sid, event) => IO.delay { routed += ((sid, event)) }.void,
      broadcast = _ => IO.unit,
      sessionStore = fakeSessionStore(Set("s1"), "s1")
    )

  private def seedDueTask(): IO[ScheduledTask] =
    for
      _ <- IO.delay { if os.exists(tempRoot) then os.remove.all(tempRoot) }
      _ <- IO.delay { os.makeDir.all(tempRoot / "scheduled-tasks") }
      t <- IO(
        ScheduledTask.create(
          "s1",
          "synthetic worker-gate due task",
          System.currentTimeMillis() - 60_000L,
          None,
          None,
          None,
          None,
          None
        )
      )
      _ <- taskStore.addTask(t)
    yield t

  override def afterEach(context: munit.AfterEach): Unit =
    ExecutorRoleGate.resetForSpec()

  test("closed gate: due task is NOT fired, NOT evaluated — the whole cycle is skipped"):
    for
      t <- seedDueTask()
      _ <- IO(
        ExecutorRoleGate.install(
          ExecutorRoleGate.Closed("follower", "pure executor", System.currentTimeMillis()),
          tempRoot
        )
      )
      _ <- mkService().fireDueTasks
      _ <- IO {
        assertEquals(routed.toList, Nil, "no ExternalEvent may be routed while the gate is closed")
        assertEquals(appendedUi.toList, Nil, "no UI injection while the gate is closed")
      }
      stillThere <- taskStore.findTaskById(t.id)
      _ <- IO {
        assert(stillThere.isDefined, "the stored task must remain (skip, not consume)")
        assertEquals(stillThere.get.triggered, false, "skipped task must NOT be marked triggered")
      }
    yield ()

  test("uninstalled gate: existing firing semantics unchanged (due task fires exactly once)"):
    for
      _ <- seedDueTask()
      svc = mkService()
      _ <- svc.fireDueTasks
      _ <- IO {
        assertEquals(routed.toList.map(_._1), List("s1"), "due task fires into its session exactly once")
      }
      // 同一任务第二轮不再触发（一次性语义保持；判据与既有 ScheduleInitiativeSpec
      // 同口径 = routed ExternalEvent 计数；复用同一 service，避免 mkService 清缓存）。
      _ <- svc.fireDueTasks
      _ <- IO {
        assertEquals(routed.toList.map(_._1).size, 1, "second cycle must not re-fire a one-shot task")
      }
    yield ()

  test("open gate (unregistered legacy standalone): due task fires exactly once"):
    for
      _ <- seedDueTask()
      _ <- IO(ExecutorRoleGate.install(ExecutorRoleGate.Open("standalone", System.currentTimeMillis()), tempRoot))
      _ <- mkService().fireDueTasks
      _ <- IO {
        assertEquals(routed.toList.map(_._1), List("s1"), "open gate must not block firing")
      }
    yield ()

end WorkerScheduleGateSpec
