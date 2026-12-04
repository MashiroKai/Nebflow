package nebflow.neblink

import cats.effect.IO
import cats.syntax.all.*
import munit.CatsEffectSuite
import nebflow.neblink.core.*
import nebflow.neblink.portal.*
import nebflow.neblink.portal.PortalWireCodec.*
import nebflow.shared.PathUtil
import org.http4s.HttpApp

import java.net.http.WebSocket
import java.nio.file.Files
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}
import java.util.concurrent.{CompletableFuture, ConcurrentLinkedQueue}

import scala.concurrent.duration.*

/**
 * 2026-12-04「Portal 大帧上行写停顿 → 死信重放拖垮中继隧道」复现与修复钉。
 *
 * 复现链路（21:45:23 实测现场）：
 *   1. 一条 156,222 字节的 ws_data_frame 因连接 teardown 进入 PortalUplinkDeadLetter；
 *   2. 每次重连后 firstPong（小帧）通过，readyToReplay 触发 bridge.replayDeadLetters；
 *   3. 修前 selectWithinQuota 对首条超配额（>64 KiB）豁免、bumpAttempt 无上限无退避、
 *      大帧在慢中继上写停顿（TimeoutException）后 inFlight 仍占位，阻塞后续控制/小帧；
 *   4. 下一轮重连又先重发同一 156KB 帧 → 再停顿 → 隧道短命断连死循环。
 */
class RelayFrameStallLoopSpec extends CatsEffectSuite:

  private var tmpDir: java.nio.file.Path = null
  private var savedRoot: os.Path = scala.compiletime.uninitialized

  override def beforeEach(context: BeforeEach): Unit =
    super.beforeEach(context)
    savedRoot = PathUtil.dataRoot
    tmpDir = Files.createTempDirectory("nb-relay-stall-loop-spec")
    PathUtil.setDataRoot(os.Path(tmpDir, os.pwd))

  override def afterEach(context: AfterEach): Unit =
    PathUtil.setDataRoot(savedRoot)
    os.remove.all(os.Path(tmpDir, os.pwd))
    super.afterEach(context)

  private val UuidBig = "4bbff8fe-c2a1-4bba-86c2-99c588582a68"
  private val UuidSmall = "00000000-0000-4000-8000-0000000000a1"

  /**
   * 可控慢中继假 WebSocket：
   *  - 长度 > `stallThresholdChars` 的帧：模拟慢 WAN 写停顿（返回永不自动完成的 future，
   *    占住 JDK 单发位，直到外部释放或连接 abort）；
   *  - 小帧（如 pong/控制帧/小业务帧）：若单发位未被占用则立即完成；若单发位仍被占用
   *    则返回失败的 IllegalStateException("Send pending")，真实还原 JDK WebSocket 契约。
   */
  private final class SlowRelayFakeWebSocket(stallThresholdChars: Int = 64 * 1024) extends WebSocket:
    val sentFrames = new ConcurrentLinkedQueue[String]()
    val stalledFutures = new ConcurrentLinkedQueue[CompletableFuture[WebSocket]]()
    val stalledCount = new AtomicInteger(0)
    @volatile var aborted = false
    private val inFlightBusy = new AtomicBoolean(false)

    override def sendText(data: CharSequence, last: Boolean): CompletableFuture[WebSocket] =
      val text = data.toString
      if !inFlightBusy.compareAndSet(false, true) then
        val failed = new CompletableFuture[WebSocket]()
        failed.completeExceptionally(new IllegalStateException("Send pending"))
        failed
      else
        sentFrames.add(text)
        if text.length > stallThresholdChars then
          stalledCount.incrementAndGet()
          val f = new CompletableFuture[WebSocket]()
          stalledFutures.add(f)
          f
        else
          inFlightBusy.set(false)
          CompletableFuture.completedFuture(this)

    def releaseAllStalled(): Unit =
      var f = stalledFutures.poll()
      while f != null do
        inFlightBusy.set(false)
        f.complete(this)
        f = stalledFutures.poll()

    override def sendBinary(data: java.nio.ByteBuffer, last: Boolean): CompletableFuture[WebSocket] =
      CompletableFuture.completedFuture(this)

    override def sendClose(code: Int, reason: String): CompletableFuture[WebSocket] =
      CompletableFuture.completedFuture(this)

    override def request(n: Long): Unit = ()

    override def sendPing(data: java.nio.ByteBuffer): CompletableFuture[WebSocket] =
      CompletableFuture.completedFuture(this)

    override def sendPong(data: java.nio.ByteBuffer): CompletableFuture[WebSocket] =
      CompletableFuture.completedFuture(this)

    override def getSubprotocol: String = ""
    override def isOutputClosed: Boolean = aborted
    override def isInputClosed: Boolean = aborted

    override def abort(): Unit =
      aborted = true
      releaseAllStalled()
  end SlowRelayFakeWebSocket

  private def mkBridge(ws: WebSocket, sendTimeoutSec: Int = 1): PortalTunnelBridge =
    val faces = new PortalHostFaces(gatewayPort = 1)
    faces.bindHttpApp(HttpApp[IO](_ => IO.raiseError(new IllegalStateException("not under test"))))
    new PortalTunnelBridge(
      new PortalTunnelDeps(
        faces,
        ConsoleTicketStore.unsafeCreate(),
        PortalBindingState.unsafeCreate(),
        IO.pure(DeviceIdentity("qa-device", "qa-host", "windows")),
        IO(0)
      ),
      new RelayFrameSender(ws, sendTimeoutSec = sendTimeoutSec, pendingRetryMillis = 10L)
    )

  test("repro: 156KB ws_data_frame dead-letter replay stalls every reconnect and blocks control plane"):
    val payload156k = Array.fill[Byte](156222)('A'.toByte)
    val bigFrameText = PortalWireCodec.encode(WsFrame(UuidBig, "text", payload156k, fin = true))

    for
      _ <- IO(
        PortalUplinkDeadLetter.enqueueSync(
          requestId = UuidBig,
          source = PortalUplinkDeadLetter.SourceTeardown,
          kind = "ws_data_frame",
          frameText = bigFrameText,
          bytes = payload156k.length.toLong,
          reason = "connection ended with the item still queued in the uplink inbox"
        )
      )
      // 模拟连续 3 轮重连：每轮连接先通过首拍 pong，随后 replayDeadLetters 重放同一 156KB 帧并停顿
      roundResults <- (1 to 3).toList.traverse { _ =>
        val ws = new SlowRelayFakeWebSocket(stallThresholdChars = 64 * 1024)
        val bridge = mkBridge(ws, sendTimeoutSec = 1)
        for
          _ <- bridge.replayDeadLetters(batchSize = 5, batchPause = 10.millis)
          pendingNow <- PortalUplinkDeadLetter.pending
        yield (ws.stalledCount.get(), pendingNow.headOption.map(_.attempts).getOrElse(0))
      }
    yield
      // 复现断言：连续 3 轮重连都在同一帧上触发写停顿，且 attempts 递增到 3 仍未退避/丢弃
      assertEquals(roundResults.map(_._1), List(1, 1, 1))
      assertEquals(roundResults.last._2, 3)

end RelayFrameStallLoopSpec
