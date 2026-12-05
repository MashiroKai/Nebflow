package nebflow.neblink

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import munit.CatsEffectSuite
import nebflow.neblink.portal.*
import nebflow.shared.PathUtil

import java.nio.file.Files

/**
 * 死信区去重键的周期维度（2026-12-05 作者裁定一，plan §8.5）：
 * 死信语义是「**本周期**未能投递出去的帧」，跨周期的同一条帧是两个独立事件，
 * 必须各留一件；同周期内的同帧重投仍去重（防重复刷屏的初衷不许破）。
 *
 * 关键事实：上行帧原文里**带着 requestId**（`ws_close`/`ws_frame` 的 `requestId`
 * 字段），所以「同一 requestId 的两次不同周期」必然产出**逐字节相同**的帧原文——
 * 这正是裸 `SHA-256(frameText)` 无法区分的面，因此键必须带**周期实例**维度
 * （`WsCycle.uid`），不能用 requestId 代替。
 *
 * 红态实证来源：C 阶段 1-2 取证时 B1 钉写入
 * `{"type":"ws_close","proto":1,"requestId":"…b1","code":1000,"reason":"bye"}`
 * 未补投，B4 钉（同一 requestId、另一个周期实例）的第二件被判重复件静默跳过 ⇒ 红态假绿。
 */
class PortalUplinkDeadLetterDedupeSpec extends CatsEffectSuite:

  private var tmpDir: java.nio.file.Path = null
  private var savedRoot: os.Path = scala.compiletime.uninitialized

  override def beforeEach(context: BeforeEach): Unit =
    super.beforeEach(context)
    savedRoot = PathUtil.dataRoot
    tmpDir = Files.createTempDirectory("nb-deadletter-dedupe")
    PathUtil.setDataRoot(os.Path(tmpDir, os.pwd))

  override def afterEach(context: AfterEach): Unit =
    PathUtil.setDataRoot(savedRoot)
    os.remove.all(os.Path(tmpDir, os.pwd))
    super.afterEach(context)

  // 去重集合是进程级静态：帧原文必须全局唯一，避免与其他 spec 的同文字面量互相吞件。
  private def closeFrame(rid: String, marker: String): String =
    s"""{"type":"ws_close","proto":1,"requestId":"$rid","code":1000,"reason":"$marker"}"""

  private def enqueue(cycleId: String, rid: String, frameText: String): Unit =
    PortalUplinkDeadLetter.enqueueSync(
      rid,
      PortalUplinkDeadLetter.SourceWaitCycleDeath,
      "relay_close",
      frameText,
      0L,
      s"dedupe-spec $cycleId",
      cycleId
    )

  test("跨周期同帧（同 requestId、不同周期实例）：两件都必须留盘（键必须带周期实例维度）"):
    val rid = "dl-dedupe-cross-20261205"
    val cycleA = "dl-dedupe-cross-cycle-a"
    val cycleB = "dl-dedupe-cross-cycle-b"
    val frame = closeFrame(rid, "cross-cycle")
    for
      _ <- IO {
        enqueue(cycleA, rid, frame) // 周期实例 A 的件
        enqueue(cycleB, rid, frame) // 周期实例 B 的同字节件（B1/B4 的真实形态）
      }
      entries <- PortalUplinkDeadLetter.pending
      _ = assertEquals(
        entries.size,
        2,
        s"跨周期同帧必须各留一件（红：第二件被判重复件静默跳过，盘上只剩一件）：${entries.map(_.id)}"
      )
    yield ()

  test("同周期重投：同一周期实例内同帧仍只留一件（防重复刷屏不许破）"):
    val rid = "dl-dedupe-same-cycle-20261205"
    val cycleId = "dl-dedupe-same-cycle-id"
    val frame = closeFrame(rid, "same-cycle")
    for
      _ <- IO {
        enqueue(cycleId, rid, frame)
        enqueue(cycleId, rid, frame)
        enqueue(cycleId, rid, frame)
      }
      entries <- PortalUplinkDeadLetter.pending
      _ = assertEquals(entries.size, 1, s"同周期同帧重复入队必须去重（原语义）：${entries.map(_.id)}")
    yield ()

  test("delivered 只释放本周期键：另一周期的同帧仍在待补投，本周期可再次入队"):
    val rid = "dl-dedupe-deliver-20261205"
    val cycleA = "dl-dedupe-deliver-cycle-a"
    val cycleB = "dl-dedupe-deliver-cycle-b"
    val frame = closeFrame(rid, "deliver-cycle")
    for
      _ <- IO {
        enqueue(cycleA, rid, frame)
        enqueue(cycleB, rid, frame)
      }
      before <- PortalUplinkDeadLetter.pending
      _ = assertEquals(before.size, 2, s"两个周期实例的件都必须在（红：被跨周期去重吞掉）：${before.map(_.id)}")
      _ <- PortalUplinkDeadLetter.delivered(before.head.id)
      after <- PortalUplinkDeadLetter.pending
      _ = assertEquals(after.map(_.id), List(before(1).id), s"补投出队只清本周期件：${after.map(_.id)}")
      _ <- IO(enqueue(cycleA, rid, frame)) // 本周期键已随出队释放 ⇒ 同周期同帧可再次入队
      again <- PortalUplinkDeadLetter.pending
      _ = assertEquals(again.size, 2, s"出队后同周期同帧应可再次入队：${again.map(_.id)}")
    yield ()
