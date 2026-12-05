package nebflow.neblink

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import cats.syntax.all.*
import munit.CatsEffectSuite
import nebflow.neblink.core.*
import nebflow.neblink.portal.*
import nebflow.neblink.portal.PortalWireCodec.*
import nebflow.shared.PathUtil
import org.http4s.HttpApp

import java.net.http.WebSocket
import java.nio.file.Files
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicLong}
import java.util.concurrent.{CompletableFuture, ConcurrentLinkedQueue, TimeoutException}

import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/**
 * 2026-12-04「Portal 大帧上行写停顿 → 死信重放拖垮中继隧道」复现与修复钉。
 *
 * 复现链路（21:45:23 实测现场）：
 *   1. 一条 156,222 字节的 ws_data_frame 因连接 teardown 进入 PortalUplinkDeadLetter；
 *   2. 每次重连后 firstPong（小帧）通过，readyToReplay 触发 bridge.replayDeadLetters；
 *   3. 修前 selectWithinQuota 对首条超配额（>64 KiB）豁免、bumpAttempt 无上限无退避、
 *      大帧在慢中继上写停顿（TimeoutException）后 inFlight 仍占位，阻塞后续控制/小帧；
 *   4. 下一轮重连又先重发同一 156KB 帧 → 再停顿 → 隧道短命断连死循环。
 *
 * 修后被钉语义：
 *   - 死信指数退避 + 最大重试上限丢弃（不阻塞后续健康小帧，终结死循环）；
 *   - portalV2 重放自动压缩分片，避免单条 156KB 帧击穿慢链路；
 *   - 写停顿熔断本轮重放 + 隧道控制帧短排空预算隔离，不因 bulk 停摆卡死 15s 锁；
 *   - PortalRelayMetrics 记录写停顿、死信丢弃/重放及帧大小分布。
 */
class RelayFrameStallLoopSpec extends CatsEffectSuite:

  private var tmpDir: java.nio.file.Path = null
  private var savedRoot: os.Path = scala.compiletime.uninitialized

  override def beforeEach(context: BeforeEach): Unit =
    super.beforeEach(context)
    savedRoot = PathUtil.dataRoot
    tmpDir = Files.createTempDirectory("nb-relay-stall-loop-spec")
    PathUtil.setDataRoot(os.Path(tmpDir, os.pwd))
    PortalUplinkDeadLetter.clear().unsafeRunSync()

  override def afterEach(context: AfterEach): Unit =
    PortalUplinkDeadLetter.clear().unsafeRunSync()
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

  private def mkBridge(ws: WebSocket, sendTimeoutSec: Int = 1, portalV2: Boolean = false): PortalTunnelBridge =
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
      new RelayFrameSender(ws, sendTimeoutSec = sendTimeoutSec, pendingRetryMillis = 10L),
      portalV2 = portalV2
    )

  test("repro (legacy unbounded mode): 156KB dead-letter replay stalls every reconnect"):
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
      roundResults <- (1 to 3).toList.traverse { _ =>
        val ws = new SlowRelayFakeWebSocket(stallThresholdChars = 64 * 1024)
        val sender = new RelayFrameSender(ws, sendTimeoutSec = 1, pendingRetryMillis = 10L)
        for
          _ <- PortalUplinkDeadLetter.drainBatched(
            batchSize = 5,
            batchPause = 10.millis,
            maxAttempts = Int.MaxValue,
            retryBaseMs = 0L,
            retryCapMs = 0L,
            stopOnStall = false
          )(e => sender.send(e.frameText))
          pendingNow <- PortalUplinkDeadLetter.pending
        yield (ws.stalledCount.get(), pendingNow.headOption.map(_.attempts).getOrElse(0))
      }
    yield
      assertEquals(roundResults.map(_._1), List(1, 1, 1))
      assertEquals(roundResults.last._2, 3)

  test("fix: exponential backoff skips stalled 156KB entry so healthy small frames pass, then drops at maxAttempts"):
    val payload156k = Array.fill[Byte](156222)(0x41.toByte)
    val bigFrameText = PortalWireCodec.encode(WsFrame(UuidBig, "text", payload156k, fin = true))
    val smallFrameText = PortalWireCodec.encode(WsFrame(UuidSmall, "text", "hello".getBytes("UTF-8"), fin = true))
    val clock = new AtomicLong(10000L)

    for
      _ <- IO {
        PortalUplinkDeadLetter.enqueueSync(
          requestId = UuidBig,
          source = PortalUplinkDeadLetter.SourceTeardown,
          kind = "ws_data_frame",
          frameText = bigFrameText,
          bytes = payload156k.length.toLong,
          reason = "stall test"
        )
        PortalUplinkDeadLetter.enqueueSync(
          requestId = UuidSmall,
          source = PortalUplinkDeadLetter.SourceTeardown,
          kind = "ws_frame",
          frameText = smallFrameText,
          bytes = 5L,
          reason = "healthy small frame behind poison"
        )
      }
      // 第 1 轮（t=10s）：大帧超时熔断，进入 2s 退避（attempts=1, nextRetryAt=12000）
      ws1 = new SlowRelayFakeWebSocket(stallThresholdChars = 64 * 1024)
      b1 = mkBridge(ws1, sendTimeoutSec = 1, portalV2 = false)
      _ <- b1.replayDeadLetters(
        batchSize = 5,
        batchPause = 10.millis,
        maxAttempts = 3,
        retryBaseMs = 2000L,
        retryCapMs = 10000L,
        nowMs = () => clock.get()
      )
      after1 <- PortalUplinkDeadLetter.pending
      _ = assertEquals(ws1.stalledCount.get(), 1)
      _ = assertEquals(after1.size, 2)
      _ = assertEquals(after1.head.attempts, 1)

      // 第 2 轮（t=10.5s，仍在 2s 退避窗内）：跳过大帧，健康小帧立刻补投出队！
      _ = clock.set(10500L)
      ws2 = new SlowRelayFakeWebSocket(stallThresholdChars = 64 * 1024)
      b2 = mkBridge(ws2, sendTimeoutSec = 1, portalV2 = false)
      _ <- b2.replayDeadLetters(
        batchSize = 5,
        batchPause = 10.millis,
        maxAttempts = 3,
        retryBaseMs = 2000L,
        retryCapMs = 10000L,
        nowMs = () => clock.get()
      )
      after2 <- PortalUplinkDeadLetter.pending
      _ = assertEquals(ws2.stalledCount.get(), 0, "poison entry in backoff must be skipped")
      _ = assertEquals(after2.map(_.requestId), List(UuidBig), "healthy small frame must be replayed and removed")

      // 第 3 轮（t=13s，退避期满）：大帧第 2 次失败（attempts=2, backoff=4s → nextRetryAt=17000）
      _ = clock.set(13000L)
      ws3 = new SlowRelayFakeWebSocket(stallThresholdChars = 64 * 1024)
      b3 = mkBridge(ws3, sendTimeoutSec = 1, portalV2 = false)
      _ <- b3.replayDeadLetters(
        batchSize = 5,
        batchPause = 10.millis,
        maxAttempts = 3,
        retryBaseMs = 2000L,
        retryCapMs = 10000L,
        nowMs = () => clock.get()
      )
      after3 <- PortalUplinkDeadLetter.pending
      _ = assertEquals(after3.headOption.map(_.attempts), Some(2))

      // 第 4 轮（t=18s，退避期满）：大帧第 3 次失败达到 maxAttempts=3 → 丢弃出队，终结循环！
      _ = clock.set(18000L)
      ws4 = new SlowRelayFakeWebSocket(stallThresholdChars = 64 * 1024)
      b4 = mkBridge(ws4, sendTimeoutSec = 1, portalV2 = false)
      _ <- b4.replayDeadLetters(
        batchSize = 5,
        batchPause = 10.millis,
        maxAttempts = 3,
        retryBaseMs = 2000L,
        retryCapMs = 10000L,
        nowMs = () => clock.get()
      )
      after4 <- PortalUplinkDeadLetter.pending
    yield
      assertEquals(after4, Nil, "poison entry must be dropped after maxAttempts=3")
      assert(PortalRelayMetrics.deadLetterDroppedCount >= 1L)

  test("fix: portalV2 dead-letter replay shards oversized ws_data_frame instead of sending single 208KB frame"):
    val payload156k = new Array[Byte](156222)
    new scala.util.Random(42).nextBytes(payload156k)
    val bigFrameText = PortalWireCodec.encode(WsFrame(UuidBig, "text", payload156k, fin = true))
    val ws = new SlowRelayFakeWebSocket(stallThresholdChars = 64 * 1024)
    val bridge = mkBridge(ws, sendTimeoutSec = 1, portalV2 = true)

    for
      _ <- IO(
        PortalUplinkDeadLetter.enqueueSync(
          requestId = UuidBig,
          source = PortalUplinkDeadLetter.SourceTeardown,
          kind = "ws_data_frame",
          frameText = bigFrameText,
          bytes = payload156k.length.toLong,
          reason = "sharded replay check"
        )
      )
      _ <- bridge.replayDeadLetters(batchSize = 5, batchPause = 10.millis)
      pendingNow <- PortalUplinkDeadLetter.pending
    yield
      assertEquals(ws.stalledCount.get(), 0, "sharded replay must keep every chunk under 64KiB")
      assertEquals(pendingNow, Nil, "sharded dead-letter entry must succeed and dequeue")
      val frames = ws.sentFrames.asScala.toList
      assert(frames.size >= 3, s"expected >= 3 sharded frames, got ${frames.size}")
      assert(frames.forall(_.length <= 64 * 1024))

  test(
    "fix: control frame (pong) is bounded by the control wait budget — no 1.5s drop, no 15s stall — and small frames stay zero-regression"
  ):
    val ws = new SlowRelayFakeWebSocket(stallThresholdChars = 1024)
    val sender = new RelayFrameSender(ws, sendTimeoutSec = 5, pendingRetryMillis = 10L)

    // 先验证小帧正常发送零回归
    for
      _ <- sender.send("""{"type":"pong"}""")
      _ <- IO(assert(!sender.isWriteStalled))
      // 触发一次大帧写停顿，占住 JDK 单发位
      bulkRes <- sender.send("X" * 2048).attempt
      _ = assert(bulkRes.left.exists(_.isInstanceOf[TimeoutException]))
      _ = assert(sender.isWriteStalled)
      // 控制帧等满「控制可等预算的生效值」再如实失败，不被帧预算卡死。
      //
      // **这是刻意的取舍，不是把判据改松**（2026-12-05 作者裁定 (a)）：旧行为是
      // 「1.5s 让不出就丢拍」（`ControlDrainTimeoutMs`：`controlDropped>0`，pong 静默
      // 丢拍 ⇒ 服务端 3 拍无应答驱逐）；新行为是「控制帧最多等 `ControlWaitBudgetMs`
      // 但不丢帧」——用**延迟**换**不丢拍**。此处 sender 把 sendTimeoutSec 压到 5s，
      // 生效预算 = min(8000, 5000) = 5s，故读数落在 5s 档；看到 ~9s 的红先核对预算
      // 常量与生效值，别当成回归。
      budget = sender.effectiveControlWaitBudgetMs
      t0 <- IO.monotonic
      ctrlRes <- IO.blocking(sender.sendControlBlocking("""{"type":"pong"}""")).attempt
      t1 <- IO.monotonic
    yield
      assert(ctrlRes.left.exists(_.isInstanceOf[TimeoutException]))
      assertEquals(budget, 5000L, "控制可等预算必须收敛到帧预算 min(ControlWaitBudgetMs, sendTimeoutSec*1000)")
      assert(
        (t1 - t0) < (budget.millis + 1500.millis),
        s"control frame blocked beyond the control wait budget: ${t1 - t0} (budget=${budget}ms)"
      )
      assert(PortalRelayMetrics.writeStallCount >= 1L)
      assert(PortalRelayMetrics.snapshotSummary().contains("writeStalls="))

end RelayFrameStallLoopSpec
