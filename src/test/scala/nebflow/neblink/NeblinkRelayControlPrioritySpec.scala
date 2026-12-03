package nebflow.neblink

import cats.effect.std.Dispatcher
import cats.effect.{Deferred, IO}
import cats.syntax.all.*
import munit.CatsEffectSuite
import nebflow.neblink.core.*
import nebflow.neblink.portal.*
import nebflow.neblink.relay.*
import nebflow.shared.PathUtil

import java.net.http.WebSocket
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.util.concurrent.{CompletableFuture, ConcurrentLinkedQueue, Executors, TimeUnit}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}

import scala.concurrent.duration.*

/**
 * 2026-12-02 Neblink 中继控制面优先级与死信重放防自激回归钉：
 *   T1: 突洪期间（≤64 KiB ws_frame 排队 + 假链路首帧拖住上行）pong 独占最高优先级车道，
 *       越过所有业务帧率先出线，最大延迟受控且隧道不被踢；
 *   T2: 心跳 ping 走同一 RelayFrameSender 发送出口排队，不再因 Send pending 静默跳拍；
 *   T3: ack / bind_confirm 同样越过 ≤64 KiB 业务 ws_frame 排队；
 *   T4: 死信重放防自激——按配额分批节流重放，且重放期间控制帧仍优先。
 */
class NeblinkRelayControlPrioritySpec extends CatsEffectSuite:

  private var tmpDir: java.nio.file.Path = null
  private var savedRoot: os.Path = scala.compiletime.uninitialized

  override def beforeEach(context: BeforeEach): Unit =
    super.beforeEach(context)
    savedRoot = PathUtil.dataRoot
    tmpDir = Files.createTempDirectory("nb-relay-ctl-prio-spec")
    PathUtil.setDataRoot(os.Path(tmpDir, os.pwd))

  override def afterEach(context: AfterEach): Unit =
    PathUtil.setDataRoot(savedRoot)
    os.remove.all(os.Path(tmpDir, os.pwd))
    super.afterEach(context)

  /**
   * 可控假链路：
   *   - 首帧（或指定闸门）被 holdFuture 拖住，模拟慢 WAN / 首屏大帧占住 JDK 单发位；
   *   - 后续每帧可配置写入耗时 delayMs（模拟 6s 窗口下的业务帧排队积压）；
   *   - 若在飞帧未完成时有绕锁直发的 ws.sendText 撞上来，按真 JDK 语义返回
   *     ISE("Send pending") 失败 future 且不入 sent。
   */
  private final class StallingRelayWebSocket(
    firstFrameGate: CompletableFuture[WebSocket],
    perBusinessFrameDelayMs: Long = 0L
  ) extends WebSocket:
    val sent = new ConcurrentLinkedQueue[String]()
    val sentAtMs = new ConcurrentLinkedQueue[(String, Long)]()

    /** 每次调用的 (text, last, 发送线程名)——T5/T7（分片形 / 专用线程）读数位。 */
    val calls = new ConcurrentLinkedQueue[(String, Boolean, String)]()
    @volatile var aborted = false
    private val inFlight = new AtomicBoolean(false)
    private val firstUsed = new AtomicBoolean(false)

    private val timer = Executors.newSingleThreadScheduledExecutor { r =>
      val t = new Thread(r, "stalling-fake-ws")
      t.setDaemon(true)
      t
    }

    override def sendText(data: CharSequence, last: Boolean): CompletableFuture[WebSocket] =
      val text = data.toString
      calls.add((text, last, Thread.currentThread().getName))
      if !inFlight.compareAndSet(false, true) then
        CompletableFuture.failedFuture(new IllegalStateException("Send pending"))
      else
        val now = System.currentTimeMillis()
        sent.add(text)
        sentAtMs.add((text, now))
        val fut = new CompletableFuture[WebSocket]()
        if firstUsed.compareAndSet(false, true) then
          firstFrameGate.whenComplete { (_, err) =>
            inFlight.set(false)
            if err != null then fut.completeExceptionally(err)
            else fut.complete(this)
          }
        else if perBusinessFrameDelayMs > 0L && !text.contains(""""type":"pong"""") && !text.contains(
            """"type":"ping""""
          ) &&
          !text.contains(""""type":"ack"""") && !text.contains(""""type":"bind_confirm"""")
        then
          timer.schedule(
            new Runnable:
              override def run(): Unit =
                inFlight.set(false)
                fut.complete(StallingRelayWebSocket.this)
            ,
            perBusinessFrameDelayMs,
            TimeUnit.MILLISECONDS
          )
        else
          inFlight.set(false)
          fut.complete(this)
        end if
        fut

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
    override def isInputClosed: Boolean = false
    override def isOutputClosed: Boolean = false

    override def abort(): Unit =
      aborted = true
      timer.shutdownNow()
    def closeTimer(): Unit = timer.shutdownNow()

  end StallingRelayWebSocket

  private def mkBridge(
    sender: RelayFrameSender
  ): PortalTunnelBridge =
    val faces = new PortalHostFaces(gatewayPort = 1)
    faces.bindHttpApp(org.http4s.HttpApp[IO](_ => IO.raiseError(new IllegalStateException("not under test"))))
    new PortalTunnelBridge(
      new PortalTunnelDeps(
        faces,
        ConsoleTicketStore.unsafeCreate(),
        PortalBindingState.unsafeCreate(),
        IO.pure(DeviceIdentity("qa-device", "qa-host", "windows")),
        IO(0)
      ),
      sender
    )

  private val UuidFlood = "00000000-0000-4000-8000-0000000000aa"

  private def smallWsFrame(seq: Int): String =
    // ≤ 64 KiB（约 4 KiB），模拟首屏/控制台小 ws_frame 突洪
    val payload = s"ws-msg-$seq-" + ("x" * 4000)
    PortalWireCodec.encode(
      PortalWireCodec.WsFrame(UuidFlood, "text", payload.getBytes(UTF_8), fin = true)
    )

  test("T1 突洪期间（首帧拖住 1.2s + 20 条 ≤64KiB ws_frame 排队）pong 越过所有业务帧率先出线，延迟受控且不被踢"):
    Dispatcher.parallel[IO].use { dispatcher =>
      val gate = new CompletableFuture[WebSocket]()
      // 每条业务帧 350ms × 20 = 7s（超过服务端 6s 窗口），模拟首屏突洪积压
      val fake = new StallingRelayWebSocket(gate, perBusinessFrameDelayMs = 350L)
      val sender = new RelayFrameSender(fake, sendTimeoutSec = 15, pendingRetryMillis = 5)
      val conn = new PortalConnection(dispatcher)
      val bridge = mkBridge(sender)
      conn.bind(bridge)

      val program =
        for
          // 1. 首帧先占住上行 1.2s
          fibFirst <- sender.send(smallWsFrame(0)).start
          _ <- IO.sleep(80.millis)
          // 2. 20 条 ≤64KiB 业务 ws_frame 排队
          floodFibs <- (1 to 20).toList.traverse(i => sender.send(smallWsFrame(i)).start)
          _ <- IO.sleep(100.millis)
          // 3. 服务端 ping 到来，经 PortalConnection.sendControlText 发 pong
          pongRequestedAt <- IO(System.currentTimeMillis())
          _ <- IO(conn.sendControlText("""{"type":"pong"}""", fake))
          _ <- IO.sleep(50.millis)
          // 4. 释放首帧闸门
          _ <- IO(gate.complete(fake))
          // 5. 等待 pong 上线（最多等 2.5s，绝不能等完 7s 突洪）
          pongSentAt <-
            val deadline = System.currentTimeMillis() + 2500L
            def poll: IO[Option[Long]] =
              IO {
                val arr = fake.sentAtMs.toArray.toList.asInstanceOf[List[(String, Long)]]
                arr.find(_._1 == """{"type":"pong"}""").map(_._2)
              }.flatMap {
                case some @ Some(_) => IO.pure(some)
                case None if System.currentTimeMillis() < deadline => IO.sleep(20.millis) >> poll
                case None => IO.pure(None)
              }
            poll
          _ <- IO {
            assert(pongSentAt.isDefined, s"pong 必须在首帧释放后 2.5s 内出线（不能被 7s 的 ≤64KiB 业务突洪拖死），sentSize=${fake.sent.size()}")
            val delayMs = pongSentAt.get - pongRequestedAt
            assert(delayMs < 2500L, s"pong 最大延迟必须 < 2.5s，实测=${delayMs}ms")
            val sentList = fake.sent.toArray.toList.map(_.toString)
            val pongIdx = sentList.indexOf("""{"type":"pong"}""")
            // 只允许首帧在 pong 前面（≤1 条排队间隙），绝不能排在 20 条 ws_frame 之后
            assert(pongIdx <= 2, s"pong 必须越过排队的 ≤64KiB ws_frame 率先出线，实测 pongIdx=$pongIdx / total=${sentList.size}")
            assertEquals(fake.aborted, false, "隧道不能被踢/abort")
          }
          _ <- fibFirst.join.void
          _ <- floodFibs.traverse_(_.join.void)
        yield ()

      program.guarantee(IO(fake.closeTimer())).timeout(20.seconds)
    }

  test("T2 心跳 ping 走 RelayFrameSender 排队，不因 Send pending 静默跳拍"):
    Dispatcher.parallel[IO].use { dispatcher =>
      val gate = new CompletableFuture[WebSocket]()
      val fake = new StallingRelayWebSocket(gate)
      val sender = new RelayFrameSender(fake, sendTimeoutSec = 10, pendingRetryMillis = 5)
      for
        ms <- NeblinkService.create(0, dispatcher)
        tunnel = new NeblinkRelayTunnel(ms, () => IO.pure(Option.empty[String]))(dispatcher)
        closed <- Deferred[IO, Unit]
        _ = tunnel.bindSenderForTest(fake, sender)
        prevAskedAt = tunnel.lastPingSentAt.get()
        // 首帧占住单发位（若绕锁直调 ws.sendText 会直接撞 Send pending）
        fibFirst <- sender.send(smallWsFrame(0)).start
        _ <- IO.sleep(80.millis)
        _ <- IO(tunnel.sendHeartbeatPing(fake, closed))
        _ <- IO.sleep(80.millis)
        _ <- IO(gate.complete(fake))
        _ <- fibFirst.join.void
        // 等待 ping 经 sender 排队出线
        _ <-
          val deadline = System.currentTimeMillis() + 2000L
          def waitPing: IO[Unit] =
            IO(fake.sent.contains("""{"type":"ping"}""")).flatMap {
              case true => IO.unit
              case false if System.currentTimeMillis() < deadline => IO.sleep(20.millis) >> waitPing
              case false => IO.unit
            }
          waitPing
        _ <- IO {
          assert(
            fake.sent.contains("""{"type":"ping"}"""),
            s"ping 必须走 sender 排队出线，不能因 Send pending 跳拍，sent=${fake.sent}"
          )
          assert(tunnel.lastPingSentAt.get() >= prevAskedAt, "ping 出线后 lastPingSentAt 应更新")
          assertEquals(fake.aborted, false)
        }
        _ <- tunnel.stop()
      yield ()
    }

  test("T3 ack 与 bind_confirm 同样越过排队的 ≤64KiB 业务 ws_frame 率先出线"):
    Dispatcher
      .parallel[IO]
      .use { dispatcher =>
        val gate = new CompletableFuture[WebSocket]()
        val fake = new StallingRelayWebSocket(gate, perBusinessFrameDelayMs = 250L)
        val sender = new RelayFrameSender(fake, sendTimeoutSec = 15, pendingRetryMillis = 5)
        for
          ms <- NeblinkService.create(0, dispatcher)
          tunnel = new NeblinkRelayTunnel(ms, () => IO.pure(Option.empty[String]))(dispatcher)
          _ = tunnel.bindSenderForTest(fake, sender)
          fibFirst <- sender.send(smallWsFrame(0)).start
          _ <- IO.sleep(80.millis)
          floodFibs <- (1 to 10).toList.traverse(i => sender.send(smallWsFrame(i)).start)
          _ <- IO.sleep(80.millis)
          ackFib <- tunnel.sendAck("message-1").start
          bindFib <- tunnel.sendBindConfirm("654321", 300L).start
          _ <- IO.sleep(80.millis)
          _ <- IO(gate.complete(fake))
          _ <- ackFib.join.void.timeout(3.seconds)
          _ <- bindFib.join.void.timeout(3.seconds)
          _ <- IO {
            val sentList = fake.sent.toArray.toList.map(_.toString)
            val ackIdx = sentList.indexWhere(_.contains(""""type":"ack""""))
            val bindIdx = sentList.indexWhere(_.contains(""""type":"bind_confirm""""))
            assert(ackIdx >= 0 && ackIdx <= 3, s"ack 必须越过排队 ws_frame，ackIdx=$ackIdx")
            assert(bindIdx >= 0 && bindIdx <= 3, s"bind_confirm 必须越过排队 ws_frame，bindIdx=$bindIdx")
          }
          _ <- fibFirst.join.void
          _ <- floodFibs.traverse_(_.join.void)
          _ <- tunnel.stop()
        yield ()
      }
      .timeout(15.seconds)

  test("T4 死信重放防自激：按配额分批节流重放（非首拍全量瞬发）"):
    Dispatcher.parallel[IO].use { dispatcher =>
      val gate = new CompletableFuture[WebSocket]()
      val fake = new StallingRelayWebSocket(gate)
      val _ = gate.complete(fake)
      val sender = new RelayFrameSender(fake, sendTimeoutSec = 10, pendingRetryMillis = 5)
      val bridge = mkBridge(sender)
      for
        _ <- IO {
          (1 to 12).foreach { i =>
            PortalUplinkDeadLetter.enqueueSync(
              s"req-dl-$i",
              PortalUplinkDeadLetter.SourceTeardown,
              "ws_frame",
              smallWsFrame(i),
              4000L,
              "unit"
            )
          }
        }
        t0 <- IO(System.currentTimeMillis())
        _ <- bridge.replayDeadLetters
        elapsedMs <- IO(System.currentTimeMillis() - t0)
        after <- PortalUplinkDeadLetter.pending
        _ = assertEquals(after, Nil, "全部死信最终应重放出队")
        // 12 条按配额分批 + 批间节流停顿，必然 > 200ms（修前一口气瞬发 < 50ms）
        _ = assert(elapsedMs >= 200L, s"死信重放必须分批节流，不能首拍全量瞬发，elapsedMs=${elapsedMs}ms")
      yield ()
    }

  test("T5 armLifecycle 首拍不重放：等首个 ping/pong 往返门闩释放后才分批重放，且重放期间 pong 仍优先"):
    Dispatcher.parallel[IO].use { dispatcher =>
      val gate = new CompletableFuture[WebSocket]()
      val _ = gate.complete(null)
      val fake = new StallingRelayWebSocket(gate, perBusinessFrameDelayMs = 120L)
      val sender = new RelayFrameSender(fake, sendTimeoutSec = 10, pendingRetryMillis = 5)
      val conn = new PortalConnection(dispatcher)
      val bridge = mkBridge(sender)
      conn.bind(bridge)

      val program =
        for
          _ <- IO {
            (1 to 10).foreach { i =>
              PortalUplinkDeadLetter.enqueueSync(
                s"req-arm-$i",
                PortalUplinkDeadLetter.SourceTeardown,
                "ws_frame",
                smallWsFrame(i),
                4000L,
                "unit"
              )
            }
          }
          closed <- Deferred[IO, Unit]
          firstPong <- Deferred[IO, Unit]
          _ <- IO(conn.armLifecycle(closed, firstPong.get))
          _ <- IO.sleep(250.millis)
          _ <- IO(assertEquals(fake.sent.size(), 0, "首拍未完成 ping/pong 往返前，不得重放积压死信"))
          _ <- firstPong.complete(())
          _ <- IO.sleep(150.millis) // 重放进行中
          _ <- IO(conn.sendControlText("""{"type":"pong"}""", fake))
          _ <-
            val deadline = System.currentTimeMillis() + 5000L
            def waitDrain: IO[Unit] =
              PortalUplinkDeadLetter.pending.flatMap { p =>
                if p.isEmpty || System.currentTimeMillis() >= deadline then IO.unit
                else IO.sleep(50.millis) >> waitDrain
              }
            waitDrain
          _ <- IO {
            val sentList = fake.sent.toArray.toList.map(_.toString)
            val pongIdx = sentList.indexOf("""{"type":"pong"}""")
            assert(
              pongIdx >= 0 && pongIdx < sentList.size - 1,
              s"重放期间 pong 必须优先插队，不能排到全部重放末尾，pongIdx=$pongIdx total=${sentList.size}"
            )
          }
          _ <- closed.complete(())
        yield ()

      program.guarantee(IO(fake.closeTimer())).timeout(15.seconds)
    }

  // ═══════════════════════════════════════════════════════════════════════
  // 假死座位批 2026-12-03 ④：pong/写出专用优先线程 + 大帧分片。
  // 本机侧诱因实证：07:00:41 `relay frame write stalled 15s`、08:43–08:47 高负载
  // （io/compute 被长命令与子代理拖慢）⇒ relay 3s×3 无入向帧即踢（close-1001）。
  // 修后：T5 大帧分片让控制帧在片界可插队；T6 片界插队的确定性排序；
  // T7 pong 写出彻底离开 CE runtime（专用守护线程，io 池占满也不误点）。
  // ═══════════════════════════════════════════════════════════════════════

  /** 分片/线程读数：(text, last, 发送线程名)；重组 = 拼接全部片。 */
  private def callSeq(fake: StallingRelayWebSocket): List[(String, Boolean, String)] =
    fake.calls.toArray.toList.asInstanceOf[List[(String, Boolean, String)]]

  test("T5 超阈业务大帧按 fragmentChars 分片出线：last 序列正确、重组逐字等价、小帧与控制帧不分片"):
    val gate = new CompletableFuture[WebSocket]()
    val fake = new StallingRelayWebSocket(gate)
    gate.complete(fake) // 本用例不占首帧位：分片形读数即到即完成
    // 测试缝阈值 4KiB：12000 字符业务帧 ⇒ 3 片
    val sender = new RelayFrameSender(fake, sendTimeoutSec = 10, pendingRetryMillis = 5, fragmentChars = 4096)
    val big = "B" * 12000
    for
      f <- sender.send(big)
      calls = callSeq(fake)
      // 控制帧（sendControlBlocking 直写）绝不分片：整帧一次出线
      _ <- IO(sender.sendControlBlocking("""{"type":"pong"}"""))
      ctrlCalls = callSeq(fake).drop(calls.size)
    yield
      assertEquals(calls.map(_._2), List(false, false, true), "分片 last 序列 = false,false,true")
      assertEquals(calls.map(_._1).mkString, big, "分片重组必须与输入逐字等价")
      assertEquals(calls.length, 3, "12000 字符 / 4096 阈值 ⇒ 3 片")
      assertEquals(ctrlCalls.map(c => (c._1, c._2)), List(("""{"type":"pong"}""", true)), "控制帧整帧出线（不分片）")
    end for

  test("T6 pong 在大帧片界确定性插队：pong 出线先于下一片（bulk 语义零变化）"):
    val gate = new CompletableFuture[WebSocket]()
    // 每条业务帧延迟 60ms ⇒ 每片写窗 60ms；首帧（片 1）被 gate 拖住 = 可控的「在飞」位
    val fake = new StallingRelayWebSocket(gate, perBusinessFrameDelayMs = 60L)
    val sender = new RelayFrameSender(fake, sendTimeoutSec = 10, pendingRetryMillis = 5, fragmentChars = 4096)
    val big = "B" * 12000 // 3 片
    for
      bulk <- sender.send(big).start
      _ <- IO.sleep(120.millis) // 片 1 已入线且被 gate 拖住（bulk 持锁停在 fut.get）
      // pong 到来（relay ping）：控制车道计数先排队，再排队等公平锁
      pongFib <- IO(sender.sendControlBlocking("""{"type":"pong"}""")).start
      _ <- IO.sleep(150.millis) // pong 线程已在锁队列上（tunnelControlWaiters=1）
      _ <- IO(gate.complete(fake)) // 释放片 1
      _ <- bulk.join.timeout(5.seconds)
      _ <- pongFib.join.timeout(5.seconds)
      calls = callSeq(fake)
    yield
      val idx = calls.indexWhere(_._1 == """{"type":"pong"}""")
      assert(idx >= 0, s"pong 必须出线，calls=${calls.map(_._1).map(_.take(20))}")
      assert(idx == 1, s"pong 必须在片 1 之后、片 2 之前出线（片界插队），实测 idx=$idx / ${calls.length}")
      val bulkOnly = calls.filter(_._1 != """{"type":"pong"}""")
      assertEquals(bulkOnly.map(_._2), List(false, false, true), "bulk 分片序列不变（false,false,true）")
      assertEquals(bulkOnly.map(_._1).mkString, big, "bulk 重组逐字等价（bulk 语义零变化）")
    end for

  test("T7 pong 写出由专用优先线程执行：io/compute 池饱和窗内照常出线，且线程名 = relay-ctrl-writer"):
    Dispatcher.parallel[IO].use { dispatcher =>
      val gate = new CompletableFuture[WebSocket]()
      val fake = new StallingRelayWebSocket(gate)
      gate.complete(fake) // 本用例不占首帧位
      val sender = new RelayFrameSender(fake, sendTimeoutSec = 10, pendingRetryMillis = 5)
      val bridge = mkBridge(sender)
      val conn = new PortalConnection(dispatcher)
      conn.bind(bridge)
      val cores = Runtime.getRuntime.availableProcessors()
      for
        // 占满 compute 池：cores 条热旋块（同步块不可抢占）。设计不变量 = pong 写出
        // **不在 CE runtime 上**（旧路径 dispatch 要过被拖慢的队列）——故断言落在
        // 发送线程名（确定性）而非墙钟（墙钟会被测试自身的轮询协程一起拖慢）。
        spins <- List
          .fill(cores)(
            IO {
              val deadline = System.currentTimeMillis() + 800L
              while System.currentTimeMillis() < deadline do ()
            }.start
          )
          .sequence
        _ <- IO(conn.sendControlText("""{"type":"pong"}""", fake))
        pongThread <-
          val deadline = System.currentTimeMillis() + 8000L
          def poll: IO[Option[String]] =
            IO(callSeq(fake).find(_._1 == """{"type":"pong"}""").map(_._3)).flatMap {
              case some @ Some(_) => IO.pure(some)
              case None if System.currentTimeMillis() < deadline => IO.sleep(20.millis) >> poll
              case None => IO.pure(None)
            }
          poll
        _ <- spins.traverse_(_.join.timeout(3.seconds)).void
      yield assertEquals(
        pongThread.getOrElse("<not-sent>"),
        "relay-ctrl-writer",
        "pong 必须由专用守护线程（relay-ctrl-writer）写出，绝不落 CE runtime 线程"
      )
      end for
    }

end NeblinkRelayControlPrioritySpec
