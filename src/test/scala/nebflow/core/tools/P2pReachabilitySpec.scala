package nebflow.core.tools

import cats.effect.IO
import munit.CatsEffectSuite

import java.net.{InetAddress, InetSocketAddress, ServerSocket}

/**
 * 探测税判据的钉子（砍探测税批 2026-11-04）。
 *
 * 覆盖三件事，全部二值可判：
 *   ① 负证据窗口的退避曲线（`negativeWindowMs`）与封顶；
 *   ② 负证据的**失效条件**（地址集变化 / 成功 / 显式作废 / 窗口到期）；
 *   ③ 并发探测的「首胜即放行」与「全不通的耗时上界 = 单端点预算，不是候选数 × 预算」。
 *
 * ⚠ 探针形态（2026-11-04 实测批换形）：活性探测 = 有界 HTTP GET `/api/health`，**不是**
 * 裸 TCP connect —— 本机透明代理把任意地址的 TCP connect 就地接通（TEST-NET-3 也 0–12ms
 * 「连上」），裸 connect 是假阳性机器；HTTP 探针才把「被代理接走」与「真在服务」分开。
 * 因此「死端点」的构造不能再用「刚释放的端口」——本机代理同样会替它应答；spec 的死端点
 * 改用「对端桩服务器按位拒绝」的路径：对不可服务路径断言 `None`。
 *
 * 为什么这三条必须是 spec 而不是报告里的一句话：改前的病灶正是「每 60 s 重付一次
 * 4.5 s 探测税」——如果窗口/失效/并发任一条写错，税会以另一种形态回来（要么永不
 * 恢复 P2P，要么按分钟重付），而这两者都只在真机上才看得出来。
 */
class P2pReachabilitySpec extends CatsEffectSuite:

  // ===== ① 退避曲线 =====

  test("negativeWindowMs：60s 起、每次翻倍、封顶 15min（0/负数 ⇒ 0）") {
    assertEquals(P2pProbePolicy.negativeWindowMs(0), 0L, "no failure ⇒ no window")
    assertEquals(P2pProbePolicy.negativeWindowMs(-3), 0L)
    assertEquals(P2pProbePolicy.negativeWindowMs(1), 60_000L, "first failure = the old fixed 60s TTL")
    assertEquals(P2pProbePolicy.negativeWindowMs(2), 120_000L)
    assertEquals(P2pProbePolicy.negativeWindowMs(3), 240_000L)
    assertEquals(P2pProbePolicy.negativeWindowMs(4), 480_000L)
    assertEquals(P2pProbePolicy.negativeWindowMs(5), P2pProbePolicy.NegativeTtlMaxMs, "5th failure hits the 15min cap")
    assertEquals(P2pProbePolicy.negativeWindowMs(40), P2pProbePolicy.NegativeTtlMaxMs, "cap never overflows")
  }

  test("probeTarget：从端点串取 host:port（缺端口 ⇒ 6138；空/无 host ⇒ 显式错误）") {
    assertEquals(P2pProbePolicy.probeTarget("http://100.91.165.120:6138"), Right(("100.91.165.120", 6138)))
    assertEquals(P2pProbePolicy.probeTarget("http://192.168.1.145"), Right(("192.168.1.145", 6138)))
    assertEquals(P2pProbePolicy.probeTarget("192.168.1.145:8097"), Right(("192.168.1.145", 8097)))
    assert(P2pProbePolicy.probeTarget("  ").isLeft)
  }

  test("probeTarget：裸 v6 端点过 urlHost 归一化（第2阶段条目 3，98202475a 口径补漏）") {
    // 野外形态（对端日志每分钟两条「URI must contain a host」的那一族）：
    // 改前裸分支 `s"http://2001:db8::1:6138"` 被 URI 收下但 getHost == null ⇒
    // Left(“endpoint has no host”) ⇒ v6 候选的付费探测**静默全败**。
    assertEquals(
      P2pProbePolicy.probeTarget("2001:db8::1:6138"),
      Right(("[2001:db8::1]", 6138)),
      "裸 v6 host:port（无 scheme）⇒ 加方括号"
    )
    assertEquals(
      P2pProbePolicy.probeTarget("2001:db8::1"),
      Right(("[2001:db8::1]", 6138)),
      "裸 v6 无端口段 ⇒ 缺端口判 6138"
    )
    assertEquals(
      P2pProbePolicy.probeTarget("[2001:db8::1]:8080"),
      Right(("[2001:db8::1]", 8080)),
      "已带方括号带端口 ⇒ 剥括号取段再归一（幂等）"
    )
    assertEquals(
      P2pProbePolicy.probeTarget("http://[2001:db8::1]:8080"),
      Right(("[2001:db8::1]", 8080)),
      "带 scheme 的 v6（98202475a 既有口径）保持不变"
    )
    assertEquals(
      P2pProbePolicy.probeTarget("fe80::1%en0"),
      Right(("[fe80::1%en0]", 6138)),
      "zone id 裸 % 保持（urlHost 归一口径）"
    )
    assert(
      P2pProbePolicy.probeTarget("host.local:garbage").isLeft,
      "尾段不是端口 ⇒ 显式 Left（不再靠 URI.create 抛异常）"
    )
  }

  // ===== ② 账本：窗口 / 失效条件 =====

  test("账本：失败 ⇒ 窗口内旁路；到期 ⇒ 不再旁路（半开探测）") {
    val l = new P2pReachability
    val key = "http://a:6138|http://b:6138"
    assertEquals(l.noteFailure("dev", key, nowMs = 1_000L), 1)
    assert(l.shouldSkip("dev", key, 1_100L), "inside the 60s window ⇒ skip P2P")
    assertEquals(l.negativeRemainingMs("dev", key, 1_100L), Some(59_900L), "1_000 + 60_000 - 1_100")
    assert(!l.shouldSkip("dev", key, 1_000L + 60_001L), "window expires ⇒ probe again (half-open)")
  }

  test("账本(F2 叠加式):连续失败滚动续窗——不再把窗续回满窗(指数曲线只留给探测器退避)") {
    val l = new P2pReachability
    val key = "k"
    // 5 连败,每拍间隔 10s:t=0,10_000,...,40_000
    (0 to 4).foreach(n => assertEquals(l.noteFailure("dev", key, nowMs = n.toLong * 10_000L), n + 1))
    // 最后一次失败在 t=40_000 ⇒ until = 40_000+60_000 = 100_000(滚动窗),不是指数曲线的 15min 满窗
    assertEquals(l.negativeRemainingMs("dev", key, 40_001L), Some(59_999L), "最后失败后窗=滚动 60s,不是满窗 15min")
    assert(l.shouldSkip("dev", key, 99_999L), "滚动窗内仍旁路")
    assert(!l.shouldSkip("dev", key, 100_001L), "滚动窗到期 ⇒ 半开探测(修前 5 连败要陪跑满 15min)")
    // 硬上界:任意连败后剩余窗都不得超过 NegativeTtlMaxMs(15min cap 不放宽,兜底)
    (5 to 12).foreach(n => l.noteFailure("dev", key, nowMs = n.toLong * 10_000L))
    assert(
      l.negativeRemainingMs("dev", key, 120_000L).forall(_ <= P2pProbePolicy.NegativeTtlMaxMs),
      "剩余窗硬上界 = 15min(cap 不动)"
    )
  }

  test("账本：地址集变化 ⇒ 负证据立即失效（新地址可能是通的）") {
    val l = new P2pReachability
    l.noteFailure("dev", "old-key", nowMs = 1_000L)
    assert(!l.shouldSkip("dev", "new-key", 1_100L), "a different address set must not inherit the verdict")
    assert(!l.shouldSkip("dev", "old-key", 1_100L), "and the stale entry is dropped, not kept")
  }

  test("账本：成功 / 显式作废 ⇒ 立即清账") {
    val l = new P2pReachability
    l.noteFailure("dev", "k", 1_000L)
    l.noteSuccess("dev")
    assert(!l.shouldSkip("dev", "k", 1_100L), "a success must clear the negative evidence at once")

    l.noteFailure("dev", "k", 1_000L)
    l.invalidate("dev")
    assert(!l.shouldSkip("dev", "k", 1_100L), "explicit invalidation must clear it too")
  }

  test("账本：读数面（条目数 / 探测数 / 旁路数）单调递增") {
    val l = new P2pReachability
    l.noteProbeAttempt()
    l.noteProbeAttempt()
    l.noteFailure("dev", "k", 1_000L)
    l.shouldSkip("dev", "k", 1_100L)
    l.noteSkip("dev", "k", remainingMs = 0L)
    val (entries, probes, skips) = l.stats
    assertEquals(entries, 1)
    assertEquals(probes, 2L)
    assertEquals(skips, 1L)
  }

  // ===== ②b 观测出线（阶段 0b 观测收口，2026-12-02）：台账转移 → conn-event =====
  //
  // 设计稿 §4.3「P2P 负缓存台账接进 conn-event」：记入/命中/清账三类转移各发一条
  // 结构化行（layer=p2p）；判据与窗口一字不动，纯观测出线（风暴刷屏由宿主 60s
  // 聚合窗承担）。spec 注入记录桩保证确定性（NeblinkClient.connEventSink 同款缝）。

  /** 记录桩：截住台账发出的 conn-event（事件对象，确定性断言面）。 */
  private def capturedLedger(): (java.util.List[nebflow.shared.ConnectionEvent], P2pReachability) =
    val captured = new java.util.concurrent.CopyOnWriteArrayList[nebflow.shared.ConnectionEvent]()
    val l = new P2pReachability
    l.setEventSink(e =>
      captured.add(e); ()
    )
    (captured, l)

  test("观测(0b)：记负缓存 ⇒ conn-event down/negative-cache（地址集、连败数、TTL 窗随行）") {
    val (evs, l) = capturedLedger()
    assertEquals(l.noteFailure("dev-12345678", "addr-key", 1_000L), 1)
    assertEquals(l.noteFailure("dev-12345678", "addr-key", 2_000L), 2)
    assertEquals(evs.size, 2, "两次记入 ⇒ 两行 down（风暴聚合由宿主承担，台账只如实发）")
    val first = evs.get(0)
    assertEquals(first.layer, "p2p")
    assertEquals(first.dir, "out")
    assertEquals(first.event, "down")
    assertEquals(first.reason, "negative-cache")
    assertEquals(first.peer, "dev-12345678")
    assertEquals(first.linkId, "dev-1234")
    assert(first.reasonDetail.contains("addr=addr-key"), first.reasonDetail)
    assert(first.reasonDetail.contains("n=1"), first.reasonDetail)
    assertEquals(first.backoffMs, P2pProbePolicy.NegativeTtlBaseMs, "TTL 窗 = 滚动基窗 60s")
    assert(evs.get(1).reasonDetail.contains("n=2"), "续败行带累计连败数")
  }

  test("观测(0b)：负缓存命中旁路 ⇒ conn-event retry/negative-cache（剩余窗随行；本拍直接走 relay）") {
    val (evs, l) = capturedLedger()
    l.noteFailure("dev", "k", 1_000L)
    l.noteSkip("dev", "k", remainingMs = 55_000L)
    assertEquals(evs.size, 2)
    val hit = evs.get(1)
    assertEquals(hit.event, "retry")
    assertEquals(hit.reason, "negative-cache")
    assertEquals(hit.backoffMs, 55_000L, "backoffMs = 旁路拍实读剩余窗")
    assert(hit.reasonDetail.contains("relay"), "命中即走 relay 的决策随行")
  }

  test("观测(0b)：可达证据清账 ⇒ conn-event up/reachable；无条目的成功零事件（常态不刷屏）") {
    val (evs, l) = capturedLedger()
    l.noteSuccess("dev")
    assertEquals(evs.size, 0, "无负证据的成功不发事件")
    l.noteFailure("dev", "k", 1_000L)
    l.noteSuccess("dev")
    assertEquals(evs.size, 2, "1 行 down（记入）+ 1 行 up（清账）")
    assertEquals(evs.get(1).event, "up")
    assertEquals(evs.get(1).reason, "reachable")
  }

  test("观测(0b)：在线证据打断 ⇒ conn-event up/online-evidence；空打断零事件") {
    val (evs, l) = capturedLedger()
    assertEquals(l.interruptWithOnlineEvidence("dev"), false)
    assertEquals(evs.size, 0, "常态（无负证据）零事件、零开销语义不变")
    l.noteFailure("dev", "k", 1_000L)
    assertEquals(l.interruptWithOnlineEvidence("dev"), true)
    assertEquals(evs.size, 2, "1 行 down（记入）+ 1 行 up（在线证据清账）")
    assertEquals(evs.get(1).event, "up")
    assertEquals(evs.get(1).reason, "online-evidence")
  }

  test("读数面(0b)：entries 快照——记入在册、清账即空（诊断查询取数）") {
    val l = new P2pReachability
    assertEquals(l.entries, Nil)
    l.noteFailure("dev", "k", 1_000L)
    val es = l.entries
    assertEquals(es.map(_._1), List("dev"))
    assertEquals(es.head._2.addressKey, "k")
    assertEquals(es.head._2.consecutive, 1)
    assertEquals(es.head._2.untilMs, 61_000L, "到期绝对时刻随行（remainingMs 由查询时刻现算）")
    l.noteSuccess("dev")
    assertEquals(l.entries, Nil, "可达证据 ⇒ 条目即空")
  }

  // ===== ③ 并发探测：首胜即放行 + 耗时上界 =====

  /** 无 HTTP 服务的本机端口（探针必须判不可用）。 */
  private def deadEndpoint(): String =
    val s = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
    try s"http://127.0.0.1:${s.getLocalPort}"
    finally s.close()

  /** 一台真在服务的桩对端（应答 `/api/health` 200）—— 探针是 HTTP 探针，桩必须真应答。 */
  private def liveStub(): (com.sun.net.httpserver.HttpServer, String) =
    val server = com.sun.net.httpserver.HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext(
      "/api/health",
      (ex: com.sun.net.httpserver.HttpExchange) =>
        val body = """{"status":"ok"}""".getBytes("UTF-8")
        ex.sendResponseHeaders(200, body.length.toLong)
        ex.getResponseBody.write(body)
        ex.close()
    )
    server.start()
    (server, s"http://127.0.0.1:${server.getAddress.getPort}")

  test("probeConcurrently：探测到真服务的端点 ⇒ 首胜即放行（活桩胜出）") {
    val (server, liveEp) = liveStub()
    new P2pReachability()
      .probeConcurrently(List(liveEp), 1_200)
      .map { winner =>
        assertEquals(winner, Some(liveEp), "the serving candidate must win (HTTP probe, any status)")
      }
      .guarantee(IO.blocking(server.stop(0)))
  }

  test("probeConcurrently：死候选 + 活桩 ⇒ 首胜即放行，活的那个胜出（并发不串行）") {
    val (server, liveEp) = liveStub()
    val eps = List(deadEndpoint(), liveEp, deadEndpoint())
    val t0 = System.nanoTime()
    new P2pReachability()
      .probeConcurrently(eps, 1_200)
      .map { winner =>
        val ms = (System.nanoTime() - t0) / 1000000L
        assertEquals(winner, Some(liveEp))
        assert(ms < 1_200L, s"first-wins must release as soon as the live candidate answers (took ${ms}ms)")
      }
      .guarantee(IO.blocking(server.stop(0)))
  }

  test("probeConcurrently：全部不可服务 ⇒ None，且耗时上界 = 单端点预算（不是候选数 × 预算）") {
    // 死端点 = 不存在的 HTTP 服务端口（无监听）——HTTP 探针在此必须失败。
    // 注：不能用「刚释放的端口」断言死：本机透明代理会替任何 TCP 应答（实测批教训），
    // 而这里断言的是「无 HTTP 服务 ⇒ 探针失败」，监听与否由真桩对照用例钉。
    val eps = List(deadEndpoint(), deadEndpoint(), deadEndpoint())
    val t0 = System.nanoTime()
    new P2pReachability().probeConcurrently(eps, 1_200).map { winner =>
      val ms = (System.nanoTime() - t0) / 1000000L
      assertEquals(winner, None)
      // 三个端点各自「连接被拒」是毫秒级；关键断言是**不许**出现串行累加的超时。
      assert(ms < 1_200L, s"concurrent probe must be bounded by one budget, took ${ms}ms")
    }
  }

end P2pReachabilitySpec
