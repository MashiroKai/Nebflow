package nebflow.agent

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import cats.syntax.all.*
import io.circe.syntax.*
import munit.FunSuite
import nebflow.shared.*

/**
 * bg-lifecycle 批 B1/C1（2026-12-01 作者裁定「× 真删／一键清理已完成已取消」）：
 *  [[SubAgentTaskStore.clearTerminalRows]] 与路由侧两步（findByTaskId → removeTask）
 *  的值域与墓碑契约——终态三档（completed/cancelled/failed）剪除，pending-recovery
 *  与 running/restarting 保留（待恢复动作面 + 在飞红线）；skipPinned 生效（registry
 *  置顶行永不清）；每剪一行 fireWriteHook 外推 `status="removed"` 墓碑（跨端收敛
 *  唯一载体，台账 #929 同缝）。种子 = 直写 JSON（与新盘行同形，零专用口）。
 */
class SubAgentTaskStoreClearTerminalSpec extends FunSuite:

  private def newStore(): SubAgentTaskStore =
    new SubAgentTaskStore(os.temp.dir() / "subagent-tasks")

  private def row(taskId: String, parent: String, status: String, at: Long): SubAgentTask =
    SubAgentTask(
      taskId = taskId,
      parentSessionId = parent,
      agentName = "Executor",
      prompt = "seed brief",
      description = "seed task",
      status = status,
      retryCount = 0,
      spawnedAt = at - 1000L,
      completedAt = None,
      lastError = None,
      source = "delegate",
      statusAt = Some(at)
    )

  /** 种子 = 直写父文件（JSON 数组；编码走盘上同一 Encoder——不经过 store 专用口）。 */
  private def seed(store: SubAgentTaskStore, parent: String, rows: List[SubAgentTask]): Unit =
    os.makeDir.all(store.baseDir)
    os.write.over(store.baseDir / s"$parent.json", rows.asJson.noSpaces)

  test(
    "clearTerminalRows sweeps the three terminal statuses, keeps pending-recovery/running, fires removed tombstones"
  ):
    val store = newStore()
    val t0 = System.currentTimeMillis()
    seed(
      store,
      "parent-a",
      List(
        row("delegate-done", "parent-a", "completed", t0),
        row("delegate-cxl", "parent-a", "cancelled", t0),
        row("delegate-fail", "parent-a", "failed", t0),
        row("delegate-run", "parent-a", "running", t0),
        row("delegate-pend", "parent-a", "pending-recovery", t0)
      )
    )
    val tomb = collection.mutable.ListBuffer.empty[SubAgentTask]
    store.setWriteHook(r => IO { tomb += r })

    val removed = store.clearTerminalRows(_ => false).unsafeRunSync()

    assertEquals(removed.map(_._2.taskId).sorted, List("delegate-cxl", "delegate-done", "delegate-fail"))
    // 保留面：待恢复动作面与在飞行仍在台账（findByTaskId 与路由同缝）。
    assert(store.findByTaskId("delegate-pend").unsafeRunSync().isDefined, "pending-recovery row must survive")
    assert(store.findByTaskId("delegate-run").unsafeRunSync().isDefined, "running row must survive")
    // 剪除面：终态三档从台账消失。
    assert(store.findByTaskId("delegate-done").unsafeRunSync().isEmpty, "completed row must be cut")
    assert(store.findByTaskId("delegate-cxl").unsafeRunSync().isEmpty, "cancelled row must be cut")
    assert(store.findByTaskId("delegate-fail").unsafeRunSync().isEmpty, "failed row must be cut")
    // 墓碑契约：每剪一行外推 status="removed"（LWW 戳 = 剪行时刻，必新于种子戳）。
    assertEquals(tomb.map(_.taskId).toSet, Set("delegate-done", "delegate-cxl", "delegate-fail"))
    assert(
      tomb.forall(_.status == SubAgentTaskStore.StatusRemoved),
      s"tombstones must carry removed status, got ${tomb.map(_.status)}"
    )
    assert(tomb.forall(_.statusAt.exists(_ >= t0)), "tombstone LWW stamp must be the cut moment")

  test("skipPinned spares the pinned terminal row"):
    val store = newStore()
    val t0 = System.currentTimeMillis()
    seed(
      store,
      "parent-b",
      List(
        row("delegate-pin", "parent-b", "completed", t0),
        row("delegate-gone", "parent-b", "failed", t0)
      )
    )
    val removed = store.clearTerminalRows(taskId => taskId == "delegate-pin").unsafeRunSync()
    assertEquals(removed.map(_._2.taskId), List("delegate-gone"))
    assert(store.findByTaskId("delegate-pin").unsafeRunSync().isDefined, "pinned row must survive")

  test("missing directory yields Nil and multi-parent sweep returns parent ids"):
    val missing = newStore()
    assertEquals(missing.clearTerminalRows(_ => false).unsafeRunSync(), Nil)

    val store = newStore()
    val t0 = System.currentTimeMillis()
    seed(store, "parent-c", List(row("delegate-c1", "parent-c", "completed", t0)))
    seed(store, "parent-d", List(row("delegate-d1", "parent-d", "cancelled", t0)))
    val removed = store.clearTerminalRows(_ => false).unsafeRunSync()
    assertEquals(removed.size, 2)
    assertEquals(removed.map(_._1).toSet, Set("parent-c", "parent-d"))

  test("corrupt parent file is skipped without dragging the batch down"):
    val store = newStore()
    val t0 = System.currentTimeMillis()
    seed(store, "parent-e", List(row("delegate-e1", "parent-e", "completed", t0)))
    os.write.over(store.baseDir / "parent-f.json", "{not json")
    val removed = store.clearTerminalRows(_ => false).unsafeRunSync()
    assertEquals(removed.map(_._2.taskId), List("delegate-e1"))
    assert(store.findByTaskId("delegate-e1").unsafeRunSync().isEmpty)

  test("route shape (findByTaskId then removeTask) cuts the row and fires one removed tombstone"):
    val store = newStore()
    val t0 = System.currentTimeMillis()
    seed(store, "parent-g", List(row("delegate-g1", "parent-g", "completed", t0)))
    val tomb = collection.mutable.ListBuffer.empty[SubAgentTask]
    store.setWriteHook(r => IO { tomb += r })

    val found = store.findByTaskId("delegate-g1").unsafeRunSync()
    assert(found.isDefined, "route precondition: row present before cut")
    store.removeTask(found.get.parentSessionId, "delegate-g1").unsafeRunSync()

    assert(store.findByTaskId("delegate-g1").unsafeRunSync().isEmpty, "row must be cut")
    assertEquals(tomb.map(_.taskId).toList, List("delegate-g1"))
    assertEquals(tomb.head.status, SubAgentTaskStore.StatusRemoved)

end SubAgentTaskStoreClearTerminalSpec
