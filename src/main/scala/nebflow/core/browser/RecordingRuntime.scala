package nebflow.core.browser

import io.circe.Json
import io.circe.syntax.*

import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger

import scala.util.control.NonFatal

/*
 * BU P2 · 录制引擎编排（BrowserSessions 侧；纯策略在 [[BrowserRecording]]）。
 *
 * 会话内单录制：起录=独立 CDP 连接订阅 Page.screencastFrame（不占用会话句柄连接、
 * 不触碰接管/围观泵），帧经有界 RecordingBuffer 单线程排空写 JPEG＋Ack；达到帧帽内部
 * 停流（有界纪律，回执注记 capped）。停录=停流→排空→ffmpeg（image2pipe→libvpx WebM）
 * →BrowserEvidence.evidenceCopy 落 stand-evidence 批次；任何失败路径都清中间产物
 * （帧目录）——evidence 批次本身由 withBatch 保证失败也 finish（防滞留）。
 */
private[browser] final class RecordingBuffer(bound: Int = 16):
  private val q = scala.collection.mutable.ArrayDeque.empty[(Int, String)]

  def offer(id: Int, data: String): Unit = synchronized:
    if q.size >= bound then throw new IllegalStateException("CDP frame window exceeded")
    q.append((id, data))

  def drainAll(): List[(Int, String)] = synchronized:
    val out = q.toList
    q.clear()
    out

  def size: Int = synchronized(q.size)

/** 录制中的运行期句柄（引擎内存态；引擎重启即失——同池态口径，回执不虚报持久性）。 */
private[nebflow] final class RecordingSession(
  val conn: CdpConnection,
  val dir: java.nio.file.Path,
  val startedAtMs: Long,
  val buffer: RecordingBuffer
):
  val frameSeq: AtomicInteger = new AtomicInteger(0)
  @volatile var capped: Boolean = false
  @volatile var failed: Option[String] = None
  val executor = java.util.concurrent.Executors.newSingleThreadExecutor()

  /** 帧写盘＋Ack 的单点排空（executor 单线程；Ack 在写盘后发——流控）。 */
  def drain(): Unit =
    buffer.drainAll().foreach { case (id, data) =>
      if !capped && frameSeq.get() >= BrowserRecording.MaxFrames then
        capped = true
        scala.util.Try(conn.send("Page.stopScreencast", io.circe.Json.obj()))
      if !capped then
        BrowserRecording.writeFrame(dir, frameSeq.get() + 1, data) match
          case Right(_) => frameSeq.incrementAndGet()
          case Left(e) =>
            if failed.isEmpty then failed = Some(Option(e.getMessage).getOrElse(e.getClass.getSimpleName))
      scala.util.Try(conn.send("Page.screencastFrameAck", io.circe.Json.obj("sessionId" -> id.asJson)))
    }
