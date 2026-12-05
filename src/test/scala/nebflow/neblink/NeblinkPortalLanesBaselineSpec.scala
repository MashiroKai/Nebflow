package nebflow.neblink

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import munit.CatsEffectSuite
import nebflow.neblink.core.*
import nebflow.neblink.portal.*
import nebflow.neblink.portal.PortalWireCodec.*
import nebflow.shared.PathUtil
import org.http4s.HttpApp

import java.net.http.WebSocket
import java.nio.file.Files
import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}
import java.util.concurrent.{CompletableFuture, ConcurrentLinkedQueue}

import scala.concurrent.duration.*

/**
 * 中继通路分离 C 阶段 1-2 的**红态可复现钉**（2026-12-05）。
 *
 * 与 [[NeblinkPortalLanesSpec]] 的分工：那份 spec 钉的是修后的新结构
 * （`offerControl` / `nextUplinkForPump` / `controlDeferredCount`），因此在修前的
 * src/main 上**编译都过不去**——它的红是「API 不存在」的结构红，证明不了行为。
 * 本文件只用**修前就存在的 API**（`offerUplinkAwaitCapacity` / `uplink` 队列 /
 * `alarm` / 死信区 / `RelayFrameSender.send`+`sendControl`），所以在修前实现上
 * 能编译、能跑、能拿到**行为红**的失败行原文；同一份代码在修后必须转绿。
 *
 * 复现方式（取证脚本 `evidence/run-lanes-baseline.sh` 同形）：
 * {{{ git checkout 41d9f7afc -- src/main/scala && sbt "testOnly nebflow.neblink.NeblinkPortalLanesBaselineSpec" }}}
 *
 * 归因见设计卡 `D:/stand-tmp/stand-relay-lanes-20261205/plan.md` §2.3：口子①是
 * 周期上行 inbox 单条 64 槽 FIFO 把控制件与数据件混排，口子②是控制帧让位预算
 * 1.5s（`ControlDrainTimeoutMs`）一到就抛 `previousStallTimeout` 丢帧。
 */
class NeblinkPortalLanesBaselineSpec extends CatsEffectSuite:

  private var tmpDir: java.nio.file.Path = null
  private var savedRoot: os.Path = scala.compiletime.uninitialized

  override def beforeEach(context: BeforeEach): Unit =
    super.beforeEach(context)
    savedRoot = PathUtil.dataRoot
    tmpDir = Files.createTempDirectory("nb-portal-lanes-baseline")
    PathUtil.setDataRoot(os.Path(tmpDir, os.pwd))

  override def afterEach(context: AfterEach): Unit =
    PathUtil.setDataRoot(savedRoot)
    os.remove.all(os.Path(tmpDir, os.pwd))
    super.afterEach(context)

  private final class FakeWebSocket extends WebSocket:
    val sent = new ConcurrentLinkedQueue[String]()

    private def done: CompletableFuture[WebSocket] = CompletableFuture.completedFuture(this)

    override def sendText(data: CharSequence, last: Boolean): CompletableFuture[WebSocket] =
      sent.add(data.toString); done

    override def sendBinary(data: java.nio.ByteBuffer, last: Boolean): CompletableFuture[WebSocket] = done
    override def sendClose(code: Int, reason: String): CompletableFuture[WebSocket] = done
    override def request(n: Long): Unit = ()
    override def sendPing(data: java.nio.ByteBuffer): CompletableFuture[WebSocket] = done
    override def sendPong(data: java.nio.ByteBuffer): CompletableFuture[WebSocket] = done
    override def getSubprotocol: String = ""
    override def isOutputClosed: Boolean = false
    override def isInputClosed: Boolean = false
    override def abort(): Unit = ()

  end FakeWebSocket

  /** 首帧 `sendText` 永不自动完成＝「写预算耗尽但单发位仍在飞」的生产形态。 */
  private final class StallableWebSocket extends WebSocket:
    val sent = new ConcurrentLinkedQueue[String]()
    private val gate = new CompletableFuture[WebSocket]()
    private val firstUsed = new AtomicBoolean(false)
    @volatile private var held: String = null

    def release(): Unit =
      val h = held
      if h != null then sent.add(h)
      gate.complete(this)

    private def done: CompletableFuture[WebSocket] = CompletableFuture.completedFuture(this)

    override def sendText(data: CharSequence, last: Boolean): CompletableFuture[WebSocket] =
      if firstUsed.compareAndSet(false, true) then
        held = data.toString
        gate
      else
        sent.add(data.toString); done

    override def sendBinary(data: java.nio.ByteBuffer, last: Boolean): CompletableFuture[WebSocket] = done
    override def sendClose(code: Int, reason: String): CompletableFuture[WebSocket] = done
    override def request(n: Long): Unit = ()
    override def sendPing(data: java.nio.ByteBuffer): CompletableFuture[WebSocket] = done
    override def sendPong(data: java.nio.ByteBuffer): CompletableFuture[WebSocket] = done
    override def getSubprotocol: String = ""
    override def isOutputClosed: Boolean = false
    override def isInputClosed: Boolean = false
    override def abort(): Unit = ()

  end StallableWebSocket

  private def mkBridge(fake: FakeWebSocket): PortalTunnelBridge =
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
      new RelayFrameSender(fake)
    )

  private val Uuid = "00000000-0000-4000-8000-0000000000b1"
  private val UuidDead = "00000000-0000-4000-8000-0000000000b4"
  private val Slots = PortalTunnelBridge.WsQueueSlots

  private def frame(b: Int): PortalTunnelBridge.WsCycle.UplinkItem.Frame =
    PortalTunnelBridge.WsCycle.UplinkItem.Frame(WsFrame(Uuid, "text", Array(b.toByte), fin = true))

  private val PongFrame = """{"type":"pong"}"""
  private val BulkFrame = """{"type":"body_frame","requestId":"baseline","seq":0,"more":true,"data":"AAAA"}"""

  test("B1（L1 红态）数据队列打满 64 槽：控制件 relay_close 必须立即入队，不得阻塞在 capacity-wait"):
    val bridge = mkBridge(new FakeWebSocket)
    val cycle = new PortalTunnelBridge.WsCycle(Uuid)
    bridge.wsCycles.put(Uuid, cycle)
    (0 until Slots).foreach(_ => cycle.uplink.offer(frame(0x11)))
    val close = PortalTunnelBridge.WsCycle.UplinkItem.RelayClose(1000, "bye")
    val worker = new Thread(() => bridge.offerUplinkAwaitCapacity(cycle, close), "baseline-close-offer")
    worker.setDaemon(true)
    worker.start()
    worker.join(500)
    val blocked = worker.isAlive
    if blocked then
      bridge.wsCycles.remove(Uuid, cycle)
      worker.join(2000L)
    assert(
      !blocked,
      "控制件被数据队列满阻塞在 capacity-wait（红：控制面被数据面挤掉，周期一死它就进死信）"
    )
    assertEquals(cycle.alarm.strikeCount, 0L, "控制件不得触发 inbox-full 报警：它不该进数据容量")
    assertEquals(cycle.uplink.size(), Slots, "数据队列不得被控制件占用槽位")

  test("B2（L2 红态）前驱帧停摆占着单发位：控制帧不得抛异常丢帧，须在前驱释放后出线"):
    val fake = new StallableWebSocket
    // sendTimeoutSec=3：修前让位预算 = min(1500, 3*500)=1.5s（红态在 1.5s 抛丢帧），修后
    // 生效控制预算 = min(ControlWaitBudgetMs, 3s)=3s（等过 1.5s 仍不丢）。压到 1s 会让修后
    // 预算也只剩 1s（2026-12-05 加固的收敛面），红/绿两面都测不干净。
    val sender = new RelayFrameSender(fake, sendTimeoutSec = 3, pendingRetryMillis = 5)
    val controlFailure = new AtomicReference[Option[Throwable]](None)
    val run =
      for
        _ <- sender.send(BulkFrame).attempt
        _ <- IO.sleep(1200.millis)
        fiber <- sender
          .sendControl(PongFrame)
          .attempt
          .flatMap(r => IO(controlFailure.set(r.left.toOption)).as(r))
          .start
        _ <- IO.sleep(2000.millis) // 越过修前 1.5s 让位预算，且仍在修后的生效预算内
        _ = assert(
          controlFailure.get.isEmpty,
          s"控制帧在 2s 时已经失败（红：1.5s 让位预算一到即抛 previousStallTimeout 丢拍）：${controlFailure.get}"
        )
        _ = fake.release()
        outcome <- fiber.join.timeout(3.seconds).attempt
        _ = assert(outcome.isRight, s"控制帧必须在前驱释放后的窗口内成功出线：$outcome")
        sent <- IO(fake.sent.toArray(Array.empty[String]).toList)
        _ = assert(sent.contains(PongFrame), s"pong 必须真的到线上（红：它在让位预算后被静默丢弃）：$sent")
      yield ()
    run

  test("B3（L3 红态）控制面过旧：数据帧须让出位置一个窗口，控制帧先出线"):
    val fake = new FakeWebSocket
    val sender = new RelayFrameSender(fake)
    val run =
      for
        dataFiber <- sender.send(BulkFrame).start
        _ <- IO.sleep(20.millis)
        _ <- sender.sendControl(PongFrame)
        _ <- dataFiber.join
        order <- IO(fake.sent.toArray(Array.empty[String]).toList)
        idxPong = order.indexOf(PongFrame)
        idxBulk = order.indexWhere(_.startsWith("""{"type":"body_frame""""))
        _ = assert(idxPong >= 0 && idxBulk >= 0, s"两帧都必须到线上：$order")
        _ = assert(
          idxPong < idxBulk,
          s"控制帧必须越过数据帧出线（红：数据帧抢先占住单发位，pong 排在整帧数据之后）：$order"
        )
      yield ()
    run

  test("B4（L6 红态）数据队列满 + 周期已死：控制件必须入队待发，不得被挤进死信"):
    val bridge = mkBridge(new FakeWebSocket)
    // 独立 requestId：死信区按**帧原文**去重（B1 的 relay_close 同原文还在盘上未补投，
    // 同 id 会被当重复件跳过——那样红态根本写不出来）。
    val cycle = new PortalTunnelBridge.WsCycle(UuidDead) // 不注册＝周期已死
    (0 until Slots).foreach(_ => cycle.uplink.offer(frame(0x11)))
    val close = PortalTunnelBridge.WsCycle.UplinkItem.RelayClose(1000, "bye")
    bridge.offerUplinkAwaitCapacity(cycle, close)
    for
      entries <- PortalUplinkDeadLetter.pending
      _ = assertEquals(cycle.alarm.strikeCount, 0L, "控制件不进容量等待 ⇒ 不报警")
      _ = assert(
        entries.isEmpty,
        s"控制件不落死信（红：它被写进死信区 kind=relay_close source=uplink-wait-cycle-death）：$entries"
      )
    yield ()
