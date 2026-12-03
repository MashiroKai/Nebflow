package nebflow.neblink

import cats.effect.IO
import cats.effect.std.Dispatcher
import cats.effect.unsafe.implicits.global
import cats.syntax.all.*
import munit.CatsEffectSuite
import nebflow.core.tools.{P2pPathDecision, P2pProbePolicy, P2pReachability}
import nebflow.neblink.core.*
import nebflow.neblink.relay.*
import nebflow.shared.{PathUtil, PeerInfo}

import java.net.{InetAddress, InetSocketAddress, ServerSocket, Socket}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths, StandardOpenOption}
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.{ConcurrentLinkedQueue, CopyOnWriteArrayList}

import scala.concurrent.duration.*

/**
 * recfix 批（2026-11-29 · 恢复期负缓存拦截缺口）—— 离线合成链路复现 + 行为钉。
 *
 * 上游唯一技术依据 = `D:/stand-tmp/neblink-live-connectivity-20261129/
 * neblink-connectivity-forensics__20261129_203615.md`：
 *   - 19:47:36-19:52:53 ≥9 波下发失败**全部**是「negative cache, no probe paid」；
 *   - 19:53 时负缓存升级窗剩 ~14 分钟；对端 19:54:25 恰好因**候选表变更**（地址集变 ⇒
 *     `P2pPathDecision.addressKey` 失效）侥幸恢复——同地址恢复没有这条兜底。
 *
 * 缺陷形态（改前，两处互相叠加）：
 *   ① [[NeblinkPresenceService.dialGatedRound]] 在 F-D 全候选抑制（半开探测拍）时，
 *      共用负缓存分支**先**把整拍折成零成本轮 ⇒ F-D 自己的契约「全部候选都在剔除窗内时
 *      仍每拍半开探测最优候选，绝不出现零拨号」被吃掉：对端恢复后（地址集不变 ⇒ 账本
 *      不失效）presence 腿要陪跑满升级窗（封顶 15 min）才第一次真拨；
 *   ② [[NeblinkPresenceService.noteReachOutcome]] 在 `probeOnly` 拍把**成功与失败一起**
 *      跳过 ⇒ 即便半开探测真拨通了（传输已证通），共用账本照样拦住执行面下发。
 *
 * 修法（本批）：半开拍不受共用负缓存拦截（成本 = F-D 既有预算的 1×budget/拍，失败不写
 * 账本 ⇒ 不续期）；赢家（含半开探测赢家）恒清账。
 *
 * 🔴 合成口径（诚实标注）：生产 F-D 门槛 = refused 3 连击 / timeout 5 连击、TTL 300s；
 * 本 spec 用 **strikes=1 / TTL 120s** 的判据复现参数。原因：共用负缓存命中轮**不写 F-D
 * 账本**（税砍批的既有正确行为）⇒ F-D 连击只在「账本窗口到期后的真拨轮」上累加，生产
 * 参数下要到第 2~5 个窗口 expiry 才进抑制窗（分钟级）；合成把门槛压到 1 ⇒ **第一次真拨
 * 失败同时毒化两面**（F-D 置窗 + 共用账本 #1），正是事件里「抑制窗 ∧ 账本为正」的 contested
 * 形态，墙钟压进秒级。账本窗口曲线本身不改、由 P2pReachabilitySpec 钉。
 *
 * 判读面（两类用例）：
 *   - **复现组**（改前必红 / 改后绿）：`recovery probe pierces the shared negative cache`、
 *     `half-open win clears the shared ledger`、`a failed half-open probe leaves the window intact`；
 *   - **D8 复现组**（rosterflag 批 2026-12-01）：`presence leg dials even when the shared
 *     ledger is hot`——presence 腿退出共享账本**读面**（写面与工具腿读面照旧），热账本下
 *     每拍真拨；改前的守卫组①「正常拍零成本轮」契约随之退役；
 *   - **守卫组**（改前改后同绿）：失败分层（refused/timeout 双轴）、单一路径失败仍可达、
 *     地址集更新即时失效、并发回连单飞、退避/预算上限、失败不清账 + 探测只发只读 GET。
 *
 * 🔴 隔离纪律（同 `NeblinkPresenceServiceSpec` 先例）：全程 127.0.0.1 回环 + 空闲临时端口
 * （非 8080/非 6138）+ 每实例自有 home（独立 dataRoot ⇒ 独立 deviceId）+ 不配凭据、
 * 不建 NebLink 客户端 ⇒ 零出网；对端夹具是**真 TCP + 真 WS 101 握手**（无 WS mock）。
 * 🔴 夹具生命周期走 IO `guarantee`（同 DialConcurrencySpec 的 `.guarantee(IO(srv.close()))`
 * 先例）——裸 `try { IO } finally { close }` 会在 IO **构造期**就关夹具（首轮实测踩坑，
 * 读数留痕：`stopped=true listenerClosed=true` 于首拨之前）。
 * 证据落盘仅当设置 `NB_RECOVERY_EVIDENCE_ROOT`（对照跑由外层设置；缺省零写盘）。
 */
class NeblinkPresenceRecoveryLedgerSpec extends CatsEffectSuite:

  override def munitIOTimeout: FiniteDuration = 300.seconds

  /** 拨号预算放宽到 tailnet 档（3000ms）——同既有 presence spec 的冷启动取舍。 */
  private val TestBudget: DialBudget = DialBudget(classify = _ => DialAddressClass.Tailnet)

  /**
   * 快速剔除参数（**判据复现口径**，非生产值）：一次真拨失败即置窗（生产 = refused 3 /
   * timeout 5 连击、TTL 300s；压缩理由见类注释 🔴 合成口径）。
   */
  private val FastEviction: EvictionPolicy =
    EvictionPolicy(refusalStrikes = 1, timeoutStrikes = 1, suppressedTtlMs = 120_000L)

  private var tmpRoot: Path = null
  private var savedRoot: os.Path = scala.compiletime.uninitialized

  override def beforeEach(context: BeforeEach): Unit =
    super.beforeEach(context)
    savedRoot = PathUtil.dataRoot
    tmpRoot = Files.createTempDirectory("nb-recfix-spec")
    PathUtil.setDataRoot(os.Path(tmpRoot, os.pwd))

  override def afterEach(context: AfterEach): Unit =
    PathUtil.setDataRoot(savedRoot)
    var attempts = 0
    var removed = false
    while !removed && attempts < 3 do
      attempts += 1
      try
        os.remove.all(os.Path(tmpRoot, os.pwd))
        removed = true
      catch case _: Exception => java.util.concurrent.locks.LockSupport.parkNanos(200_000_000L)
    super.afterEach(context)

  // ===== 证据落盘（仅当 nb.recovery.evidenceRoot 设置；对照跑取数用） =====

  private def ev(scenario: String, event: String, kvs: (String, String)*): Unit =
    sys.props.get("nb.recovery.evidenceRoot") match
      case None => ()
      case Some(root) =>
        try
          val dir = Paths.get(root)
          Files.createDirectories(dir)
          val line = (List(
            "ts" -> System.currentTimeMillis().toString,
            "scenario" -> scenario,
            "event" -> event
          ) ++ kvs).map((k, v) => s""""$k":"${v.replace("\"", "'")}"""").mkString("{", ",", "}")
          Files.write(
            dir.resolve("recovery-events.jsonl"),
            (line + "\n").getBytes(StandardCharsets.UTF_8),
            StandardOpenOption.CREATE,
            StandardOpenOption.APPEND
          )
        catch case _: Exception => () // 证据写盘失败不得顶掉断言

  // ===== 夹具 =====

  /**
   * 可重启的对端夹具（真 TCP + 真 WS 101 握手；hold 住连接但不跑 presence 协议 ⇒
   * 心跳拍约 10-15s 后会退役连接——本 spec 的节拍全部在秒级内完成，不受影响）。
   * `stop()`/`start()` 模拟 断网/恢复（同地址）：端口固定，重启 = **同一候选端点**。
   */
  private[neblink] final class RestartablePeer:
    private val first = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
    val port: Int = first.getLocalPort
    assert(port != 6138 && port != 8080, s"夹具端口必须避开 6138/8080: $port")
    private var listener: ServerSocket = first
    private val clients = new CopyOnWriteArrayList[Socket]()
    private val handlers = new CopyOnWriteArrayList[Thread]()
    private val requests = new ConcurrentLinkedQueue[String]()
    private val handshakes = new AtomicInteger(0)
    @volatile private var stopped = false

    private def acceptLoop(): Unit =
      while !stopped do
        try
          val s = listener.accept()
          clients.add(s)
          val h = new Thread(() => serve(s))
          h.setDaemon(true)
          handlers.add(h)
          h.start()
        catch case _: Throwable => ()

    /** 每次恢复（start）都要一颗**新**acceptor：旧线程随 stop 的循环退出已终结。 */
    private def spawnAcceptor(): Unit =
      val t = new Thread(() => acceptLoop(), "recfix-peer-accept")
      t.setDaemon(true)
      t.start()
    spawnAcceptor()

    def endpoint: String = s"http://127.0.0.1:$port"

    /** 记录的请求首行（方法 + 路径）——「只发只读 GET」断言的取数面。 */
    def requestLines: List[String] = requests.toArray.toList.map(_.toString)

    def handshakeCount: Int = handshakes.get()

    /** 断网：关监听 + 掐全部在连 socket（此后拨该端口 = connection refused）。 */
    def stop(): Unit = synchronized {
      stopped = true
      try listener.close()
      catch case _: Throwable => ()
      clients.forEach(s =>
        try s.close()
        catch case _: Throwable => ()
      )
      handlers.forEach(_.interrupt())
    }

    /** 恢复：同端口重绑（SO_REUSEADDR ⇒ 同地址恢复形态）+ 重启 acceptor。 */
    def start(): Unit = synchronized {
      if listener.isClosed then
        val ss = new ServerSocket()
        ss.setReuseAddress(true)
        ss.bind(new InetSocketAddress("127.0.0.1", port), 16)
        listener = ss
        stopped = false
        spawnAcceptor()
    }

    def close(): Unit = stop()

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
        requests.add(sb.toString.linesIterator.nextOption().getOrElse("(empty)"))
        if !stopped then
          val key = sb.toString.linesIterator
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
          handshakes.incrementAndGet()
          val sink = new Array[Byte](2048)
          while !stopped && in.read(sink) >= 0 do ()
      catch case _: Throwable => ()
      finally
        try s.close()
        catch case _: Throwable => ()
    end serve
  end RestartablePeer

  /** 静默黑洞夹具：接受 TCP 但永不回包 ⇒ 拨号预算耗尽 = Timeout 轴（本机环回会把 */
  /** 关闭端口折成 refused，Timeout 轴只能由「在听但哑」构造，同 BudgetSpec T1 教训）。 */
  private[neblink] final class SilentPeer:
    private val ss = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
    private val held = new CopyOnWriteArrayList[Socket]()
    @volatile private var stopped = false

    private val acceptor = new Thread(
      () =>
        while !stopped do
          try
            val s = ss.accept()
            held.add(s) // 接住，永不回包
          catch case _: Throwable => ()
      ,
      "recfix-silent-accept"
    )
    acceptor.setDaemon(true)
    acceptor.start()

    def port: Int = ss.getLocalPort
    def endpoint: String = s"http://127.0.0.1:$port"

    def close(): Unit =
      stopped = true
      try ss.close()
      catch case _: Throwable => ()
      held.forEach(s =>
        try s.close()
        catch case _: Throwable => ()
      )
  end SilentPeer

  /** 拨号方实例：自有 home（独立 dataRoot）+ 注入式账本/剔除参数（判据复现口径）。 */
  private def withStack[T](
    ledger: P2pReachability,
    eviction: EvictionPolicy = FastEviction,
    dialResultOverride: Option[(String, Long) => Either[DialFailure, Unit]] = None
  )(
    f: (NeblinkService, NeblinkPresenceService) => IO[T]
  ): IO[T] =
    Dispatcher.parallel[IO].use { d =>
      val dialerPort = freePort()
      for
        ms <- createInstance("dialer", dialerPort, d)
        ps = new NeblinkPresenceService(
          ms,
          dialerPort,
          TestBudget,
          eviction,
          PresenceDialSchedule.Production,
          Some(ledger),
          dialHook = (_, _, _) => (),
          dialResultOverride = dialResultOverride
        )(d)
        _ <- IO(ms.setPresenceService(ps))
        out <- f(ms, ps)
        _ <- ps.disconnectAll().handleErrorWith(_ => IO.unit)
      yield out
    }

  private def freePort(): Int =
    val s = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
    try s.getLocalPort
    finally s.close()

  private def createInstance(name: String, port: Int, d: Dispatcher[IO]): IO[NeblinkService] =
    IO.blocking {
      val home = tmpRoot.resolve(s"home-$name")
      Files.createDirectories(home)
      PathUtil.setDataRoot(os.Path(home, os.pwd))
    } *> NeblinkService.create(port, d)

  private def peer(id: String, candidates: List[String]): PeerInfo =
    PeerInfo(
      deviceId = id,
      deviceName = s"Dev-$id",
      platform = "test",
      address = candidates.head,
      endpoints = candidates
    )

  private def keyOf(p: PeerInfo): String = P2pPathDecision.addressKey(p)

  // ===== 复现组 ①（端到端）：断网 → 首败双面置窗 → 同地址恢复拍 =====

  test("recovery probe pierces the shared negative cache (same-address recovery within the window)") {
    val ledger = new P2pReachability
    val peerA = new RestartablePeer
    val peerB = new RestartablePeer
    val scenario = "T2-end-to-end"
    val p = peer("rec-e2e", List(peerA.endpoint, peerB.endpoint))
    withStack(ledger) { (_, ps) =>
      for
        // 健康期：真拨通（真 101 握手），证明「恢复前对端本来可达」
        _ <- ps.connect(p)
        healthy <- IO(ps.isConnected(p.deviceId))
        _ <- IO {
          ev(
            scenario,
            "healthy",
            "connected" -> healthy.toString,
            "shouldSkip" -> ledger.shouldSkip(p.deviceId, keyOf(p), System.currentTimeMillis()).toString
          )
          assert(healthy, "健康期必须真拨通（对端夹具在听）")
        }
        _ <- ps.disconnectAll() // 干净退役，避免心跳/重连腿噪声
        // 断网：双路径全死（两个候选端口都关 ⇒ refused 轴）
        _ <- IO { peerA.stop(); peerB.stop() }
        outageAt <- IO(System.currentTimeMillis())
        _ <- IO(ev(scenario, "outage-start"))
        // 拍1：真拨全败 ⇒ 账本 #1（窗 60s）∧ F-D refused 1/1 ⇒ 两面同置（合成口径）
        _ <- ps.connect(p)
        leftAfterOutage <- IO(ledger.negativeRemainingMs(p.deviceId, keyOf(p), System.currentTimeMillis()))
        blockedAfterOutage <- IO(ledger.shouldSkip(p.deviceId, keyOf(p), System.currentTimeMillis()))
        // 拍2：F-D 抑制窗 ∧ 账本为正 —— 半开探测拍（改前 = 被折成零成本轮的 contested 拍）
        _ <- ps.connect(p)
        leftAfterProbe <- IO(ledger.negativeRemainingMs(p.deviceId, keyOf(p), System.currentTimeMillis()))
        stillBlocked <- IO(ledger.shouldSkip(p.deviceId, keyOf(p), System.currentTimeMillis()))
        probeRound <- IO(ps.lastDialRound(p.deviceId))
        _ <- IO {
          ev(
            scenario,
            "outage-beats",
            "leftAfterOutageMs" -> leftAfterOutage.getOrElse(-1L).toString,
            "leftAfterProbeMs" -> leftAfterProbe.getOrElse(-1L).toString,
            "stillBlocked" -> stillBlocked.toString,
            "probeAttempted" -> probeRound.map(_.attempted.mkString("|")).getOrElse("(none)")
          )
        }
        // 同地址恢复：两个候选同一对端口复活（无候选表变更 ⇒ 账本不失效——正是缺口形态）
        _ <- IO { peerA.start(); peerB.start() }
        recoveredAt <- IO(System.currentTimeMillis())
        _ <- ps.connect(p) // 恢复拍：半开探测（改前被负缓存拦成零拨号）
        afterConnected <- IO(ps.isConnected(p.deviceId))
        afterBlocked <- IO(ledger.shouldSkip(p.deviceId, keyOf(p), System.currentTimeMillis()))
        round <- IO(ps.lastDialRound(p.deviceId))
        status <- IO(ps.dialStatus(p.deviceId))
        _ <- IO {
          ev(
            scenario,
            "recovery-beat",
            "recoveryWallMs" -> (System.currentTimeMillis() - recoveredAt).toString,
            "outageWallMs" -> (recoveredAt - outageAt).toString,
            "connectedAfterRecovery" -> afterConnected.toString,
            "execPlaneBlockedAfterRecovery" -> afterBlocked.toString,
            "attempted" -> round.map(_.attempted.mkString("|")).getOrElse("(none)"),
            "lastError" -> status.flatMap(_.error).getOrElse("(none)")
          )
        }
      yield (healthy, blockedAfterOutage, stillBlocked, leftAfterProbe, probeRound, afterConnected, afterBlocked, round)
    }
      .guarantee(IO { peerA.close(); peerB.close() })
      .map {
        case (
              healthy,
              blockedAfterOutage,
              stillBlocked,
              leftAfterProbe,
              probeRound,
              afterConnected,
              afterBlocked,
              round
            ) =>
          assert(healthy, "健康期真拨通")
          assert(blockedAfterOutage, "拍1 全败 ⇒ 账本为正（毒化）")
          // 断网中：失败的半开探测**不**清账（左窗保持为正）
          assert(stillBlocked, "断网中半开探测失败 ⇒ 账本仍为正（失败不清账）")
          val pre = leftAfterProbe.getOrElse(fail("断网中账本应有剩余窗"))
          assert(pre > 0, "剩余窗必须仍为正")
          // 拍2 断言（复现组）：半开探测拍必须真拨最优候选（改前 = 零拨号的 relay-negative-cache ⇒ 红）
          assertEquals(
            probeRound.map(_.attempted),
            Some(List(peerA.endpoint)),
            s"断网中的半开探测拍必须真拨（F-D 契约「抑制窗内绝不零拨号」；改前被共用负缓存拦截）: $probeRound"
          )
          // 恢复拍（本批判据）：半开探测真拨通 ⇒ WS 在册 ∧ 执行面立即可用 P2P
          assertEquals(
            round.map(_.attempted),
            Some(List(peerA.endpoint)),
            s"恢复拍必须真拨最优候选: $round"
          )
          assert(afterConnected, "恢复拍后 WS 必须在册（传输面已证通）")
          assert(
            !afterBlocked,
            s"恢复拍后执行面必须立即可用 P2P（shouldSkip=false；改前陪跑满升级窗，本窗实测剩 ${pre}ms）"
          )
      }
  }

  // ===== 复现组 ②：半开探测的赢家必须清共用账本（noteReachOutcome 的 delta） =====

  test("half-open win clears the shared ledger (a probeOnly success is real positive evidence)") {
    val ledger = new P2pReachability
    val silent = new SilentPeer
    val p = peer("rec-clear", List(silent.endpoint))
    // 拨号腿注缝（既有测试缝 dialResultOverride；它不发布连接——本用例只判账本面，
    // 「真握手 + 发布 + 清账」的连接面由复现组①覆盖）：前 2 拍必败（timeout 轴），此后必成。
    val legCounter = new AtomicInteger(0)
    val legs: (String, Long) => Either[DialFailure, Unit] = (_, _) =>
      if legCounter.incrementAndGet() <= 2 then
        Left(DialFailure(s"timeout after ${TestBudget.roundBudgetMs}ms", DialFailureClass.Timeout))
      else Right(())
    withStack(ledger, dialResultOverride = Some(legs)) { (_, ps) =>
      for
        // 拍1：真拨全败（Timeout 轴）⇒ 账本 #1 ∧ F-D timeout 1/1 ⇒ 两面同置
        _ <- ps.connect(p)
        blockedBefore <- IO(ledger.shouldSkip(p.deviceId, keyOf(p), System.currentTimeMillis()))
        // 拍2：半开探测拍，注缝仍败 ⇒ 不清账不续期
        _ <- ps.connect(p)
        blockedMid <- IO(ledger.shouldSkip(p.deviceId, keyOf(p), System.currentTimeMillis()))
        roundMid <- IO(ps.lastDialRound(p.deviceId))
        // 拍3：半开探测拍，注缝拨通 ⇒ 赢家必须清账
        _ <- ps.connect(p)
        blockedAfter <- IO(ledger.shouldSkip(p.deviceId, keyOf(p), System.currentTimeMillis()))
        round <- IO(ps.lastDialRound(p.deviceId))
      yield (blockedBefore, blockedMid, roundMid, blockedAfter, round)
    }
      .guarantee(IO(silent.close()))
      .map { case (blockedBefore, blockedMid, roundMid, blockedAfter, round) =>
        assert(blockedBefore, "前置：拍1 全败 ⇒ 账本为正")
        assertEquals(roundMid.map(_.attempted), Some(List(silent.endpoint)), "拍2 = 半开探测（真拨一候选）")
        assert(blockedMid, "拍2 失败 ⇒ 账本仍为正（失败不清账）")
        assertEquals(round.map(_.attempted), Some(List(silent.endpoint)), "拍3 = 半开探测（真拨一候选）")
        assert(
          !blockedAfter,
          "半开探测的赢家必须清共用账本（改前 probeOnly 连成功面一起跳过 ⇒ 执行面在已证通的对端身上陪跑满升级窗）"
        )
      }
  }

  // ===== 复现组 ③：半开探测失败不清账、不续期（防「恢复探测」变成「无限续命」） =====

  test("a failed half-open probe leaves the negative window intact") {
    val ledger = new P2pReachability
    val dead = new RestartablePeer
    val p = peer("rec-keep", List(dead.endpoint))
    withStack(ledger) { (_, ps) =>
      for
        _ <- IO(dead.stop()) // 断网形态：夹具构造即在听，先停（此后拨 = refused）
        _ <- ps.connect(p) // 拍1：refused ⇒ 账本 #1 ∧ F-D refused 1/1 ⇒ 置窗
        leftBefore <- IO(ledger.negativeRemainingMs(p.deviceId, keyOf(p), System.currentTimeMillis()))
        _ <- ps.connect(p) // 拍2：半开探测（对端仍死 ⇒ 失败）
        leftAfter <- IO(ledger.negativeRemainingMs(p.deviceId, keyOf(p), System.currentTimeMillis()))
        stillBlocked <- IO(ledger.shouldSkip(p.deviceId, keyOf(p), System.currentTimeMillis()))
        round <- IO(ps.lastDialRound(p.deviceId))
      yield (leftBefore, leftAfter, stillBlocked, round)
    }
      .guarantee(IO(dead.close()))
      .map { case (leftBefore, leftAfter, stillBlocked, round) =>
        val before = leftBefore.getOrElse(fail("前置：账本应有剩余窗"))
        val after = leftAfter.getOrElse(fail("探测失败不得清账"))
        assertEquals(round.map(_.attempted), Some(List(dead.endpoint)), "半开探测拍真拨了最优候选")
        assert(stillBlocked, "失败 ⇒ 仍拦截（不许误清）")
        assert(
          math.abs(before - after) <= 500L,
          s"失败的半开探测不得续期窗口（前 ${before}ms vs 后 ${after}ms；续期会让文件腿永远等不到重探）"
        )
      }
  }

  // ===== 复现组 ④（D8 2026-12-01 · presence 腿退出共享负缓存读面）=====
  // 改前此处是守卫组①「账本命中的正常拍零成本轮」（砍探测税契约）；D8 把 presence 的读面
  // 整体退场（写面照旧、工具腿读面照旧）⇒ 热账本下 presence 每拍照真拨，恢复不再被
  // 60s→×2→900s 的执行面窗口推迟（00:02–00:09 整段 dialed=0 的形态）。

  test(
    "D8: presence dials even when the shared ledger is hot (read face exited; recovery is never deferred to the exec-plane window)"
  ) {
    val ledger = new P2pReachability
    val dead = new RestartablePeer
    val p = peer("rec-d8", List(dead.endpoint))
    withStack(ledger, EvictionPolicy(refusalStrikes = 99, timeoutStrikes = 99, suppressedTtlMs = 120_000L)) { (_, ps) =>
      for
        // 共享账本热（工具腿写的负证据；地址集与 presence 候选一致 ⇒ 改前此拍必然命中零成本轮）
        _ <- IO(ledger.noteFailure(p.deviceId, keyOf(p), System.currentTimeMillis()))
        hotBefore <- IO(ledger.shouldSkip(p.deviceId, keyOf(p), System.currentTimeMillis()))
        // 对端真死（D8 后 presence 照真拨：夹具必须在听之外的形态 ⇒ refused，写面断言才成立）
        _ <- IO(dead.stop())
        _ <- ps.connect(p) // D8 后：presence 照拨（F-D 剔除窗未置 ⇒ 正常真拨轮）
        round <- IO(ps.lastDialRound(p.deviceId))
        stillBlocked <- IO(ledger.shouldSkip(p.deviceId, keyOf(p), System.currentTimeMillis()))
      yield (hotBefore, round, stillBlocked)
    }
      .guarantee(IO(dead.close()))
      .map { case (hotBefore, round, stillBlocked) =>
        assert(hotBefore, "前置：共享账本为热（负证据在窗内）")
        assertEquals(
          round.map(_.attempted),
          Some(List(dead.endpoint)),
          s"🔴 D8：共享账本热时 presence 仍必须真拨候选（改前 = relay-negative-cache 零成本轮 dialed=0 ⇒ 红）：$round"
        )
        assert(
          stillBlocked,
          "写面照旧：真拨失败 ⇒ 负证据仍在（工具腿的零成本旁路不受 D8 影响，省的是真税）"
        )
      }
  }

  // ===== 守卫组 ②：失败分层（refused / timeout 双轴，单拍双候选并发全败） =====

  test("guard: failure classes stay on their axes (refused=closed port, timeout=silent listener)") {
    val ledger = new P2pReachability
    val dead = new RestartablePeer
    val silent = new SilentPeer
    val p = peer("rec-axes", List(dead.endpoint, silent.endpoint))
    withStack(ledger) { (_, ps) =>
      for
        _ <- IO(dead.stop()) // refused 轴 = 关端口（夹具构造即在听，先停）；silent 留听 = timeout 轴
        _ <- ps.connect(p) // 单拍：双候选并发全败（refused 轴 + timeout 轴各一）
        r1 <- IO(ps.lastDialRound(p.deviceId))
        left1 <- IO(ledger.negativeRemainingMs(p.deviceId, keyOf(p), System.currentTimeMillis()))
      yield (r1, left1)
    }
      .guarantee(IO { dead.close(); silent.close() })
      .map { case (r1, left1) =>
        val eps = Set(dead.endpoint, silent.endpoint)
        assertEquals(r1.map(_.attempted).getOrElse(Nil).toSet, eps, "拍1 双候选全拨")
        val failures = r1.map(_.failures.map(_._2)).getOrElse(Nil)
        assert(
          failures.contains(DialFailureClass.Refused) && failures.contains(DialFailureClass.Timeout),
          s"失败必须按轴分层（refused=关端口 / timeout=哑监听）；实测 $failures"
        )
        assert(left1.isDefined && left1.get > 0, "全败 ⇒ 账本为正（毒化）")
      }
  }

  // ===== 守卫组 ③：单一路径失败 ⇒ 对端仍可达（不误伤） =====

  test("guard: one dead path among two does not mark the peer unreachable") {
    val ledger = new P2pReachability
    val live = new RestartablePeer
    val silent = new SilentPeer
    val p = peer("rec-half", List(live.endpoint, silent.endpoint))
    withStack(ledger) { (_, ps) =>
      for
        _ <- ps.connect(p)
        connected <- IO(ps.isConnected(p.deviceId))
        st <- IO(ps.dialStatus(p.deviceId))
        blocked <- IO(ledger.shouldSkip(p.deviceId, keyOf(p), System.currentTimeMillis()))
      yield (connected, st, blocked)
    }
      .guarantee(IO { live.close(); silent.close() })
      .map { case (connected, st, blocked) =>
        assert(connected, "双候选一死一活 ⇒ 首胜放行，对端可达")
        assertEquals(st.map(_.error), Some(None), s"拨号结论 = 成功: $st")
        assert(!blocked, "有赢家 ⇒ 账本清（单路径失败不毒化账本）")
      }
  }

  // ===== 守卫组 ④：地址集更新（切网）⇒ 负证据即时失效 =====

  test("guard: an address-set change invalidates negative evidence immediately") {
    val ledger = new P2pReachability
    val dead = new RestartablePeer
    val fresh = new RestartablePeer
    val p = peer("rec-switch", List(dead.endpoint))
    withStack(ledger) { (ms, ps) =>
      for
        _ <- IO(dead.stop()) // 旧地址集置负证据前先断（夹具构造即在听，不停 = 拨得通）
        _ <- ps.connect(p) // 全败 ⇒ 账本记在 key(旧地址集)
        blockedBefore <- IO(ledger.shouldSkip(p.deviceId, keyOf(p), System.currentTimeMillis()))
        // 切网：候选集换成新端点（addressKey 变）
        switched = p.copy(address = fresh.endpoint, endpoints = List(fresh.endpoint))
        blockedAfter <- IO(ledger.shouldSkip(switched.deviceId, keyOf(switched), System.currentTimeMillis()))
        staleDropped <- IO(ledger.negativeRemainingMs(p.deviceId, keyOf(p), System.currentTimeMillis()))
        // 新地址集 ⇒ 正常真拨（不被旧账拦截）
        _ <- ms.upsertPeer(switched)
        _ <- ps.connect(switched)
        connected <- IO(ps.isConnected(switched.deviceId))
      yield (blockedBefore, blockedAfter, staleDropped, connected)
    }
      .guarantee(IO { dead.close(); fresh.close() })
      .map { case (blockedBefore, blockedAfter, staleDropped, connected) =>
        assert(blockedBefore, "前置：旧地址集上有负证据")
        assert(!blockedAfter, "地址集一变 ⇒ 新判据不命中（切网即时生效）")
        assertEquals(staleDropped, None, "旧条目被丢弃（不跨地址集复用）")
        assert(connected, "新地址集真拨通")
      }
  }

  // ===== 守卫组 ⑤：并发回连单飞（同一设备并发两条关闭触发 ⇒ 只起一个重连梯） =====

  test("guard: concurrent close triggers start a single reconnect ladder per device") {
    val ledger = new P2pReachability
    val live = new RestartablePeer
    val silent = new SilentPeer // 对端断开后梯子拨的是死端口 ⇒ 快速 refused
    val p = peer("rec-storm", List(live.endpoint, silent.endpoint))
    withStack(ledger) { (_, ps) =>
      for
        _ <- ps.connect(p) // 先发布一条真连接
        connected <- IO(ps.isConnected(p.deviceId))
        _ <- IO(assert(connected, "前置：连接在册"))
        // 并发两条关闭触发（半开判定 + 对端关闭同时到达的形态）
        fiberA <- IO(ps.onClosed(p.deviceId, p)).start
        fiberB <- IO(ps.onClosed(p.deviceId, p)).start
        _ <- fiberA.join
        _ <- fiberB.join
        _ <- IO(live.stop()) // 梯子此后拨的是死端口（refused，毫秒级）
        dialLegs <- IO.interruptibleMany(sampleNewRounds(ps, p.deviceId, windowMs = 3_600L))
        _ <- ps.disconnect(p.deviceId).handleErrorWith(_ => IO.unit) // 收梯
        _ <- IO(ev("T8-single-flight", "sampled-new-dial-rounds", "legs" -> dialLegs.toString))
      yield dialLegs
    }
      .guarantee(IO { live.close(); silent.close() })
      .map { dialLegs =>
        // dialStatus 一次/轮写（并发口径由轮收口）：单梯 0s/1s/2s 三拍 ⇒ ≤4 次「有新轮」；
        // 双梯（回归形态）起步重叠 ⇒ 观察窗内 ≥6。断言取两者之间的容差中点。
        assert(
          dialLegs <= 5,
          s"并发关闭触发后观察窗内新拨号轮 = $dialLegs（>5 ⇒ 两条梯子在跑，并发回连风暴面）"
        )
      }
  }

  /** 观察窗内「新拨号轮」采样数（并发回连单飞的取数面）：`dialStatus` 由轮收口一次写， */
  /** `atMs` 前进一次 = 一个新的退避拍。单梯退避 0s/1s/2s ⇒ 窗内 ≤4；双梯同拍起步 ⇒ ≥6。 */
  private def sampleNewRounds(ps: NeblinkPresenceService, deviceId: String, windowMs: Long): Int =
    val deadline = System.currentTimeMillis() + windowMs
    var legs = 0
    var last = ps.dialStatus(deviceId).map(_.atMs).getOrElse(0L)
    while System.currentTimeMillis() < deadline do
      java.util.concurrent.locks.LockSupport.parkNanos(100_000_000L)
      val cur = ps.dialStatus(deviceId).map(_.atMs).getOrElse(0L)
      if cur > last then
        legs += 1
        last = cur
    legs

  // ===== 守卫组 ⑥：退避/预算上限（全部引用生产源码同一份公式，不抄数） =====

  test("guard: backoff ladder, drain bound and probe budgets stay capped") {
    // 重连梯曲线：0 → 1 → 2 → 4 → 8 → 16 → 30(封顶)，且封顶 ≤ 同步拍（45s）
    val delays = (0 to 8).map(NeblinkPresenceService.reconnectDelayMs)
    assertEquals(delays.take(7).toList, List(0L, 1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 30_000L))
    assert(delays.forall(_ <= NeblinkPresenceService.ReconnectDelayCapMs), "梯延迟不得越过 30s 封顶")
    assert(
      NeblinkPresenceService.ReconnectDelayCapMs <= NeblinkPresenceService.SyncBeatFloorMs,
      "梯封顶 ≤ 同步拍 ⇒ 梯子永不比拍子慢"
    )
    // 梯子全部耗尽的时长上界（20 次 = 生产 ReconnectMaxAttempts）有界且随次数单调
    val drain = NeblinkPresenceService.ladderDrainUpperBoundMs(NeblinkPresenceService.ReconnectMaxAttempts, 3_000L)
    val drainHalf = NeblinkPresenceService.ladderDrainUpperBoundMs(10, 3_000L)
    assert(drain > drainHalf && drain < 20L * 60 * 1000, s"20 次梯子的时长上界必须有界: $drain ms")
    // 负缓存窗口曲线细则由 P2pReachabilitySpec 钉；这里收上限
    assertEquals(P2pProbePolicy.negativeWindowMs(64), P2pProbePolicy.NegativeTtlMaxMs)
    // 并发口径一轮拨号的上界 = 单批最大单候选预算，且 ≤ 轮预算
    val roundBound = NeblinkPresenceService.concurrentDialRoundUpperBoundMs(
      List("http://127.0.0.1:1", "http://127.0.0.1:2"),
      TestBudget
    )
    assert(roundBound <= TestBudget.roundBudgetMs, s"并发轮上界 $roundBound ≤ 轮预算 ${TestBudget.roundBudgetMs}")
  }

  // ===== 守卫组 ⑦：授权/撤销不弱化 + 绝不自动重放未知结果的命令/写入 =====

  test("guard: failures never clear the ledger (negative evidence yields to real success only)") {
    val ledger = new P2pReachability
    val dead = new RestartablePeer
    val p = peer("rec-auth", List(dead.endpoint))
    withStack(ledger) { (_, ps) =>
      for
        _ <- IO(ledger.noteFailure(p.deviceId, keyOf(p), System.currentTimeMillis()))
        // 一连串「确定性不可达」失败形态（连接级：命令/写入从未到达对端 ⇒ 无重放问题）。
        // D8 后 presence 照真拨 ⇒ 夹具必须真死（stop），「失败」才成立。
        _ <- IO(dead.stop())
        _ <- ps.connect(p)
        stillBlocked1 <- IO(ledger.shouldSkip(p.deviceId, keyOf(p), System.currentTimeMillis()))
        _ <- ps.connect(p)
        stillBlocked2 <- IO(ledger.shouldSkip(p.deviceId, keyOf(p), System.currentTimeMillis()))
      yield (stillBlocked1, stillBlocked2)
    }
      .guarantee(IO(dead.close()))
      .map { case (b1, b2) =>
        assert(b1 && b2, "失败（连接级）不清账——负证据只被真实成功清掉；授权/信任面零改动")
      }
  }

  test("guard: the synthetic peer only ever received WS upgrade GETs (no command/write replay)") {
    val ledger = new P2pReachability
    val live = new RestartablePeer
    val silent = new SilentPeer
    val p = peer("rec-readonly", List(live.endpoint, silent.endpoint))
    withStack(ledger) { (_, ps) =>
      for
        _ <- ps.connect(p) // 一胜一 LostRace 的真拨轮
        _ <- ps.connect(p) // 对端在册 ⇒ connect 短路
      yield ()
    }
      .guarantee(IO { live.close(); silent.close() })
      .flatMap { _ =>
        IO {
          val lines = live.requestLines
          assert(lines.nonEmpty, "夹具必须收到过请求")
          lines.foreach { l =>
            assert(l.startsWith("GET "), s"对端只应收到只读 WS 升级 GET，实测首行: $l")
            assert(l.contains("/api/neblink/presence"), s"请求必须打在 presence 路由上: $l")
          }
          assert(live.handshakeCount >= 1, "至少一次真 101 握手")
        }
      }
  }

end NeblinkPresenceRecoveryLedgerSpec
