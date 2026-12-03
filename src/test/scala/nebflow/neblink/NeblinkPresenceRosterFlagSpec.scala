package nebflow.neblink

import cats.effect.IO
import cats.effect.kernel.Resource
import cats.effect.std.Dispatcher
import cats.effect.unsafe.implicits.global
import cats.syntax.all.*
import com.comcast.ip4s.*
import munit.CatsEffectSuite
import nebflow.agent.SharedResources
import nebflow.core.compact.HistoryArchiver
import nebflow.core.task.FileTaskStore
import nebflow.core.tools.FileLockManager
import nebflow.gateway.RestApiRoutes
import nebflow.llm.ModelCandidate
import nebflow.neblink.core.*
import nebflow.neblink.relay.*
import nebflow.shared.*

import org.http4s.HttpApp
import org.http4s.ember.server.EmberServerBuilder
import org.http4s.server.Router

import java.net.{InetAddress, ServerSocket, Socket}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger

import scala.concurrent.duration.*

/**
 * rosterflag 批（2026-12-01 · 设备在线态口径修复 A2）—— presence 掉线「打 offline 旗标、
 * 不出名册」的行为钉。
 *
 * 上游唯一技术依据 = `D:/stand-tmp/stand-neblink-presence-flap/report.md`（#3609）§0/§5：
 * 名册把「直连路径抖动」渲染成「设备离线」——presence WS 判死（10s 无 pong）⇒
 * `neblinkService.removePeer` ⇒ 15s 宽限后**出名册** ⇒ 提示词名册 `[offline]`，而设备
 * 事实在线（link-server 名册 online = 心跳/隧道活 = relay 可达）。修法 = 两条掉线入口
 * （心跳超时 `openConnection` 心跳回调 / `closeConnection`）把 `removePeer` 换成
 * `applyServerPeerStatus(deviceId, online = false)` 同语义：**行保留、lastSeen=0、
 * notify 不变**；恢复面不变（梯子拨通 `upsertPeer` / 名册每拍刷新 ⇒ 新鲜度谓词翻回 online）。
 *
 * 判据（负控口径 = 产品自己的状态转移，无手改内部状态）：
 *  - **旗标腿**：真实 WS 连接（真 101 握手，无 WS mock）断掉后，peersRef **仍含该 peer**
 *    且 `lastSeen == 0`（改前 = removePeer 宽限后出册 ⇒ 本 spec 全红）；
 *  - **心跳腿**：聋对端（握手成功、吞掉一切帧）⇒ 心跳超时腿同样不出册；
 *  - **翻回腿**：名册刷新（`upsertPeer`，syncPeers 每拍同款转移）后新鲜度谓词翻回 online。
 *
 * 🔴 隔离纪律（同 `NeblinkPresenceRecoveryLedgerSpec`）：全程 127.0.0.1 回环 + 空闲临时端口
 * （非 8080/非 6138）+ 每实例自有 home（独立 dataRoot ⇒ 独立 deviceId）+ 不配凭据、
 * 不建 NebLink 客户端 ⇒ 零出网。`NeblinkService.createForTest` 用 **250ms 出册宽限**——
 * 旧行为的出册落在亚秒窗口内，红/绿判读不烧 15s 生产宽限。
 */
class NeblinkPresenceRosterFlagSpec extends CatsEffectSuite:

  override def munitIOTimeout: FiniteDuration = 180.seconds

  /** 拨号预算放宽到 tailnet 档（3000ms）——同既有 presence spec 的冷启动取舍。 */
  private val TestBudget: DialBudget = DialBudget(classify = _ => DialAddressClass.Tailnet)

  /** 出册宽限（判据复现口径，非生产 15s）：旧实现出册落在亚秒窗，红/绿判读秒级完成。 */
  private val Grace = 250.millis

  private var tmpRoot: Path = null
  private var savedRoot: os.Path = scala.compiletime.uninitialized

  override def beforeEach(context: BeforeEach): Unit =
    super.beforeEach(context)
    savedRoot = PathUtil.dataRoot
    tmpRoot = Files.createTempDirectory("nb-rosterflag-spec")
    PathUtil.setDataRoot(os.Path(tmpRoot, os.pwd))

  override def afterEach(context: AfterEach): Unit =
    PathUtil.setDataRoot(savedRoot)
    // best-effort：后台梯子腿可能仍在写，清理异常绝不得顶掉真正的断言
    var attempts = 0
    var removed = false
    while !removed && attempts < 3 do
      attempts += 1
      try
        os.remove.all(os.Path(tmpRoot, os.pwd))
        removed = true
      catch case _: Exception => java.util.concurrent.locks.LockSupport.parkNanos(200_000_000L)
    super.afterEach(context)

  // ===== 夹具 =====

  /**
   * 回环 presence 夹具（真 TCP + 真 WS 101 握手；握手后**吞掉一切帧** ⇒ 不回 pong）。
   * - `stop()`：关监听 + 掐全部在连 socket（现役 WS 读到 EOF ⇒ 走「连接关闭」腿）；
   * - `sealListener()`：只关监听、**保留**已建立 socket（现役连接沉默 ⇒ 走「心跳超时」腿，
   *   且此后梯子重连拨 = refused，不再有 upsertPeer 翻转噪声）。
   */
  private[neblink] final class LoopbackPresenceFixture:
    private val serverSocket = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
    val port: Int = serverSocket.getLocalPort
    assert(port != 6138 && port != 8080, s"夹具端口必须避开 6138/8080: $port")
    private val clients = new java.util.concurrent.CopyOnWriteArrayList[Socket]()
    @volatile private var stopped = false // 全停：serve 读循环退出 + 掐 socket（stop()）
    @volatile private var accepting = true // 只关 accept 循环（sealListener；已建 socket 保留）

    private val acceptor = new Thread(
      () =>
        while accepting && !stopped do
          try
            val s = serverSocket.accept()
            clients.add(s)
            val t = new Thread(() => serve(s), "rosterflag-fixture-handler")
            t.setDaemon(true)
            t.start()
          catch case _: Throwable => accepting = false
      ,
      "rosterflag-fixture-accept"
    )
    acceptor.setDaemon(true)
    acceptor.start()

    def endpoint: String = s"http://127.0.0.1:$port"

    private def serve(s: Socket): Unit =
      try
        val in = s.getInputStream
        val sb = new StringBuilder
        var state = 0
        var b = in.read()
        while b >= 0 && state < 4 do
          val c = b.toChar
          sb.append(c)
          state = (state, c) match
            case (0, '\r') => 1
            case (1, '\n') => 2
            case (2, '\r') => 3
            case (3, '\n') => 4
            case _ => 0
          if state < 4 then b = in.read()
        val request = sb.toString
        val key = request.linesIterator
          .map(_.trim)
          .find(_.toLowerCase.startsWith("sec-websocket-key:"))
          .map(_.substring(18).trim)
          .getOrElse("")
        val accept = java.util.Base64
          .getEncoder()
          .encodeToString(
            java.security.MessageDigest
              .getInstance("SHA-1")
              .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.UTF_8))
          )
        s.getOutputStream.write(
          ("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
            s"Sec-WebSocket-Accept: $accept\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1)
        )
        s.getOutputStream.flush()
        val sink = new Array[Byte](2048)
        while !stopped && in.read(sink) >= 0 do () // 吞掉对端的一切帧（含 ping ⇒ 心跳必然逾期）
      catch case _: Throwable => ()
      finally
        try s.close()
        catch case _: Throwable => ()

    /** 关监听（此后拨该端口 = connection refused）；**已建立的 socket 保留**（serve 循环继续吞帧 ⇒ 心跳判死腿）。 */
    def sealListener(): Unit =
      accepting = false
      try serverSocket.close()
      catch case _: Throwable => ()

    def stop(): Unit =
      stopped = true
      try serverSocket.close()
      catch case _: Throwable => ()
      clients.forEach(s =>
        try s.close()
        catch case _: Throwable => ()
      )

    def close(): Unit = stop()
  end LoopbackPresenceFixture

  // ===== harness =====

  private def freePort(): Int =
    val s = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
    try s.getLocalPort
    finally s.close()

  private def createRoster(name: String, grace: FiniteDuration, d: Dispatcher[IO]): IO[NeblinkService] =
    IO.blocking {
      val home = tmpRoot.resolve(s"home-$name")
      Files.createDirectories(home)
      PathUtil.setDataRoot(os.Path(home, os.pwd))
    } *> NeblinkService.createForTest(freePort(), d, grace)

  private def syncSec(ms: NeblinkService): Int = ms.neblinkConfig.unsafeRunSync().syncIntervalSec

  private def freshRowOnline(ms: NeblinkService, deviceId: String): Boolean =
    ms.peers.unsafeRunSync().filter(_.deviceId == deviceId) match
      case row :: Nil => NeblinkService.isPeerOnline(row, System.currentTimeMillis(), syncSec(ms))
      case _ => false

  private def awaitCond(timeoutMs: Long, what: String)(pred: => Boolean): IO[Unit] =
    IO.defer {
      val deadline = System.currentTimeMillis() + timeoutMs
      def loop: IO[Unit] =
        IO.defer {
          if pred then IO.unit
          else if System.currentTimeMillis() > deadline then
            IO.raiseError(new AssertionError(s"未在 ${timeoutMs}ms 内满足：$what"))
          else IO.sleep(20.millis).flatMap(_ => loop)
        }
      loop
    }

  // ===== 判据 ①：连接关闭腿（closeConnection）—— 打旗标不出册 =====

  test("① presence 断连打 offline 旗标不出册：行保留 + lastSeen=0 + 名册刷新翻回 online（旧实现 = 宽限后出册 ⇒ 红）") {
    val fixture = new LoopbackPresenceFixture
    Dispatcher
      .parallel[IO]
      .use { d =>
        for
          ms <- createRoster("close-leg", Grace, d)
          ps = new NeblinkPresenceService(ms, freePort(), TestBudget)(d)
          _ <- IO(ms.setPresenceService(ps))
          p = PeerInfo(
            deviceId = "rosterflag-close",
            deviceName = "FlagPeer",
            platform = "test",
            address = fixture.endpoint,
            endpoints = List(fixture.endpoint),
            lastSeen = System.currentTimeMillis() // server 报 online 的形态（新鲜度在线）
          )
          flags <- IO(new AtomicInteger(0))
          _ <- ms.addPeerChangeCallback(IO(flags.incrementAndGet()).void)
          _ <- ms.upsertPeer(p)
          freshBefore <- IO(freshRowOnline(ms, p.deviceId))
          _ <- ps.connect(p)
          _ <- awaitCond(15_000L, "WS 未接通")(ps.isConnected(p.deviceId))
          // 真断连：夹具掐断 socket ⇒ WS 读到 EOF ⇒ closeConnection（A2 两处入口之一）
          _ <- IO(fixture.stop())
          // 旧行为：removePeer ⇒ 250ms 宽限后出册；新行为：行保留 + lastSeen=0
          _ <- awaitCond(15_000L, "断连腿未落定（行既未消失也未打旗标）") {
            val r = ms.peers.unsafeRunSync().find(_.deviceId == p.deviceId)
            r.isEmpty || r.exists(_.lastSeen == 0L)
          }
          rosterAfter <- ms.peers
          row = rosterAfter.find(_.deviceId == p.deviceId)
          flagged = row.map(_.lastSeen == 0L)
          verdict = row.map(r => NeblinkService.isPeerOnline(r, System.currentTimeMillis(), syncSec(ms)))
          cbAfterFlag <- IO(flags.get)
          // 翻回腿：名册刷新（syncPeers 每拍同款 upsert 转移）⇒ 新鲜度谓词翻回 online
          _ <- ms.upsertPeer(p.copy(lastSeen = System.currentTimeMillis()))
          backOnline = freshRowOnline(ms, p.deviceId)
          _ <- ps.disconnectAll().handleErrorWith(_ => IO.unit)
        yield (freshBefore, row, flagged, verdict, cbAfterFlag, backOnline)
      }
      .guarantee(IO(fixture.close()))
      .map { case (freshBefore, row, flagged, verdict, cbAfterFlag, backOnline) =>
        assert(freshBefore, "前置：upsert 后新鲜度在线（server 报 online 形态）")
        assert(
          row.isDefined,
          "🔴 A2：presence 断连后名册行必须保留（旧行为 = removePeer 宽限后出册 ⇒ 此处红）"
        )
        assertEquals(flagged, Some(true), "🔴 A2：出册改为打 offline 旗标（lastSeen=0，行保留）")
        assertEquals(verdict, Some(false), "行保留且新鲜度判 offline（诚实降级，不冒充在线）")
        assert(cbAfterFlag >= 1, "状态迁移触发 peers-change 回调（devicesDelta 面不静默）")
        assert(backOnline, "名册刷新（server 报 online）后新鲜度谓词翻回 online")
      }
  }

  // ===== 判据 ②：心跳超时腿（openConnection 心跳回调）—— 同样不出册 =====

  test("② 心跳超时同样打旗标不出册：peersRef 仍含该 peer 且 lastSeen=0（旧实现 = 出册 ⇒ 红）") {
    val fixture = new LoopbackPresenceFixture
    Dispatcher
      .parallel[IO]
      .use { d =>
        for
          ms <- createRoster("hb-leg", Grace, d)
          ps = new NeblinkPresenceService(ms, freePort(), TestBudget)(d)
          _ <- IO(ms.setPresenceService(ps))
          p = PeerInfo(
            deviceId = "rosterflag-hb",
            deviceName = "HbPeer",
            platform = "test",
            address = fixture.endpoint,
            endpoints = List(fixture.endpoint),
            lastSeen = System.currentTimeMillis()
          )
          _ <- ms.upsertPeer(p)
          _ <- ps.connect(p)
          _ <- awaitCond(15_000L, "WS 未接通")(ps.isConnected(p.deviceId))
          // 现役连接沉默（聋对端）：只关监听、保留 socket ⇒ 心跳 5s 一拍、10s 无 pong 判死
          // ⇒ 首个超时腿落在 [10s, 15s]；此后梯子拨 = refused（无 upsertPeer 翻转噪声）
          _ <- IO(fixture.sealListener())
          _ <- awaitCond(30_000L, "心跳超时腿未落定（行既未消失也未打旗标）") {
            val r = ms.peers.unsafeRunSync().find(_.deviceId == p.deviceId)
            r.isEmpty || r.exists(_.lastSeen == 0L)
          }
          roster <- ms.peers
          row = roster.find(_.deviceId == p.deviceId)
          flagged = row.map(_.lastSeen == 0L)
          _ <- ps.disconnectAll().handleErrorWith(_ => IO.unit)
        yield (row, flagged)
      }
      .guarantee(IO(fixture.close()))
      .map { case (row, flagged) =>
        assert(
          row.isDefined,
          "🔴 A2：心跳超时后名册行必须保留（旧行为 = removePeer 宽限后出册 ⇒ 此处红）"
        )
        assertEquals(flagged, Some(true), "🔴 A2：心跳超时改为打 offline 旗标（lastSeen=0，行保留）")
      }
  }

  // ===== 判据 ③：入站会话收尾腿（PresenceRoutes presenceWsStreams finalizer → 生产接线）=====
  // 同一抖动拓扑里 WS 双向都有（诊断报告 §7 实测对端→本机入站 ESTABLISHED）：入站会话死亡
  // 的生产接线（PresenceRoutes.scala removePeer 钩子）同样不得出名册——旧行为 = ms.removePeer
  // ⇒ 250ms 宽限后出册（本判据红）；新行为 = applyServerPeerStatus(offline) 打旗标。

  test("③ 入站会话死亡打旗标不出册（真 presence 路由 + 真 WS 升级；旧接线 = ms.removePeer ⇒ 红）") {
    val portB = freePort()
    Dispatcher
      .parallel[IO]
      .use { d =>
        for
          msB <- createRoster("rx", Grace, d)
          psB = mkPresence(msB, portB, d)
          msA <- createRoster("tx", Grace, d)
          psA = mkPresence(msA, freePort(), d)
          out <- serve(msB, psB, portB).use { _ =>
            for
              idA <- msA.identity
              p = PeerInfo(
                deviceId = idA.deviceId,
                deviceName = idA.deviceName,
                platform = idA.platform,
                address = s"http://127.0.0.1:$portB",
                endpoints = List(s"http://127.0.0.1:$portB"),
                lastSeen = System.currentTimeMillis()
              )
              // 信任闸回退腿（isKnownNetworkDevice = 名册在册 ∧ 新鲜度在线）：接收方名册先种
              // 拨入方身份（hblife seedPeer 同款）——upgrade 信任闸在入站 upsert **之前**。
              _ <- msB.upsertPeer(p)
              _ <- psA.connect(p)
              _ <- awaitCond(15_000L, "WS 未接通")(psA.isConnected(p.deviceId))
              // 入站受理（PresenceRoutes :577 upsert）⇒ 接收方名册有拨入方且新鲜
              _ <- awaitCond(10_000L, s"接收方名册缺 ${idA.deviceId.take(8)}（入站 upsert 未落）") {
                msB.peers.unsafeRunSync().exists(_.deviceId == idA.deviceId)
              }
              freshBefore = msB.peers.unsafeRunSync().filter(_.deviceId == idA.deviceId) match
                case row :: Nil => NeblinkService.isPeerOnline(row, System.currentTimeMillis(), syncSec(msB))
                case _ => false
              // 显式断开：拨入方关 socket ⇒ 接收方入站会话收尾 ⇒ removePeer 钩子（当前代际）
              _ <- psA.disconnect(p.deviceId).handleErrorWith(_ => IO.unit)
              _ <- awaitCond(15_000L, "入站收尾腿未落定（行既未消失也未打旗标）") {
                val r = msB.peers.unsafeRunSync().find(_.deviceId == idA.deviceId)
                r.isEmpty || r.exists(_.lastSeen == 0L)
              }
              rosterAfter <- msB.peers
              row = rosterAfter.find(_.deviceId == idA.deviceId)
              flagged = row.map(_.lastSeen == 0L)
              _ <- psA.disconnectAll().handleErrorWith(_ => IO.unit)
              _ <- psB.disconnectAll().handleErrorWith(_ => IO.unit)
            yield (freshBefore, row, flagged)
          }
        yield out
      }
      .map { case (freshBefore, row, flagged) =>
        assert(freshBefore, "前置：入站 upsert 后接收方名册在线")
        assert(row.isDefined, "🔴 A2（入站腿）：入站会话死亡后名册行必须保留（旧接线 = removePeer 宽限后出册 ⇒ 红）")
        assertEquals(flagged, Some(true), "🔴 A2（入站腿）：收尾钩子改为打 offline 旗标（lastSeen=0）")
      }
  }

  // ===== 入站路由 harness（`NeblinkPresenceHeartbeatLifecycleSpec.serve` 同形，裁剪）=====

  private def mkPresence(ms: NeblinkService, port: Int, d: Dispatcher[IO]): NeblinkPresenceService =
    val ps = new NeblinkPresenceService(ms, port, TestBudget)(d)
    ms.setPresenceService(ps)
    ps

  private def mkResources: SharedResources =
    SharedResources(
      llm = null,
      dispatcher = null,
      sessionStore = null,
      projectRoot = os.pwd,
      thinkingConfigRef = cats.effect.Ref.unsafe[IO, ThinkingConfig](ThinkingConfig()),
      rateLimiter = null,
      fileChangeTracker = null,
      contextWindow = 100_000,
      agentLibrary = null,
      taskStore = FileTaskStore,
      historyArchiver = HistoryArchiver.fileSystem(os.Path(tmpRoot.resolve("shared"), os.pwd) / "archives"),
      fileLockManager = FileLockManager.create.unsafeRunSync(),
      sessionModelOverrides = cats.effect.Ref.unsafe[IO, Map[String, ModelCandidate]](Map.empty),
      providerRegistry = null,
      healthMonitor = null,
      actorSystem = null,
      voiceMutedRef = cats.effect.Ref.unsafe[IO, Boolean](false),
      friendService = None
    )

  /** 服务端：`Router("/api" -> rest <+> presenceWsRoutes)`（同 GatewayMain 挂载形），只绑 127.0.0.1。 */
  private def serve(ms: NeblinkService, ps: NeblinkPresenceService, port: Int): Resource[IO, Unit] =
    Resource.eval(
      ms.updateTrustedIps(
        Set("127.0.0.1", "::1", InetAddress.getByName("127.0.0.1").toString)
      ) // 运行 IO 本体（勿包 IO(...) —— 嵌套 IO 只构造不执行）
    ) *>
      EmberServerBuilder
        .default[IO]
        .withHost(ipv4"127.0.0.1")
        .withPort(Port.fromInt(port).get)
        .withShutdownTimeout(2.seconds)
        .withHttpWebSocketApp { wsb =>
          val routes = new RestApiRoutes(
            tokenRef = cats.effect.Ref.unsafe[IO, String]("test-token-rosterflag"),
            configRef = cats.effect.Ref.unsafe[IO, NebflowServiceConfig](
              NebflowServiceConfig(llm = ServiceLlmConfig(providers = Map.empty))
            ),
            sharedResources = mkResources,
            sessionStore = null,
            wsRoutes = null,
            neblinkService = Some(ms),
            neblinkDiscovery = Some(new NeblinkDiscovery(ms, port, ps, None))
          )
          val app: HttpApp[IO] =
            Router("/api" -> (routes.routes <+> routes.presenceWsRoutes(wsb))).orNotFound
          app
        }
        .build
        .void

end NeblinkPresenceRosterFlagSpec
