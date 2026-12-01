package nebflow.core.tools

import cats.effect.IO
import munit.CatsEffectSuite

import java.net.{InetAddress, InetSocketAddress, ServerSocket}

/**
 * direct-leg-recovery 批（2026-12-01）判据钉子：负缓存续期细则（F2）/负缓存窗内保底复探
 * （F3）/无路由候选短窗压制（F5）。
 *
 * 病灶（诊断报告 `直连腿掉中继原因__20261201_222420`）：负缓存 60s 起指数退避、封顶 15min，
 * 却被每次失败拨号「续回满窗」（exec 旁路 7041 次里 99% 剩余窗 ≈899.9s 钉死在封顶）；窗内
 * 执行侧零复探 ⇒ 路径恢复不可发现（恢复时延最坏 15min）。对端公网 v6 候选在本机无 v6 出口下
 * 每拍必败（×65，结构性噪声）。
 *
 * 时间全部经 `nowMs` 显式注入（虚拟时间，无 sleep、无真实等待）。指数曲线
 * `negativeWindowMs` 本身**保留不动**——它还被 `DirectRoute.CachedTailnetProbe`（tailnet
 * 探测器负退避，独立规则面）引用；本 spec 钉的是**账本续期**不再由曲线派生。
 */
class DirectLegRecoveryLedgerSpec extends CatsEffectSuite:

  private val key = "http://a:6138|http://b:6138"

  // ===== F2：叠加式续期细则 =====

  test("F2:首败窗 = 60s（与既有基窗同值）") {
    val l = new P2pReachability
    assertEquals(l.noteFailure("dev", key, nowMs = 1_000L), 1)
    assertEquals(l.negativeRemainingMs("dev", key, 1_001L), Some(59_999L))
  }

  test("F2:续败 = max(剩余窗, 0) + 60s 滚动——失败后剩余窗不反弹超 60s 流逝") {
    val l = new P2pReachability
    l.noteFailure("dev", key, nowMs = 0L)
    // 修前形态：第二拍失败（30s 时）把窗续回 2min（曲线翻倍、atMs 重置）；修后 = 30s 剩窗与 +60s 取 max ⇒ 到期=90s
    l.noteFailure("dev", key, nowMs = 30_000L)
    assertEquals(l.negativeRemainingMs("dev", key, 30_001L), Some(59_999L), "续败后剩余窗回到 60s 滚动，不再翻倍")
    assertEquals(l.negativeRemainingMs("dev", key, 89_999L), Some(1L), "到期 = 最后失败+60s")
    assert(!l.shouldSkip("dev", key, 90_001L), "到期即半开")
  }

  test("F2:连续失败 12 次（4 分钟）后窗仍是 60s 滚动（修前=15min 满窗钉死）") {
    val l = new P2pReachability
    (0 until 12).foreach(i => l.noteFailure("dev", key, nowMs = i.toLong * 20_000L))
    val last = 11L * 20_000L
    val left = l.negativeRemainingMs("dev", key, last + 1_000L).getOrElse(fail("应有剩余窗"))
    assert(left <= 60_000L, s"连败后剩余窗 ≤60s（滚动），修前此点 ≈ 15min 满窗: got ${left}ms")
  }

  test("F2:失败不丢地址集失效/成功清账语义（既有失效条件回归）") {
    val l = new P2pReachability
    l.noteFailure("dev", "old-key", nowMs = 1_000L)
    assert(!l.shouldSkip("dev", "new-key", 1_100L), "地址集变化 ⇒ 判决失效")
    l.noteSuccess("dev")
    assert(!l.shouldSkip("dev", "old-key", 1_100L), "成功 ⇒ 立即清账")
  }

  // ===== F3：负缓存窗内保底复探 =====

  test("F3:失败后 60s 内不复探（0ms 旁路），≥60s 到复探点") {
    val l = new P2pReachability
    l.noteFailure("dev", key, nowMs = 0L)
    assertEquals(l.dueForReprobe("dev", key, 59_999L), false, "复探点未到 ⇒ 0ms 旁路")
    assertEquals(l.dueForReprobe("dev", key, 60_000L), true, "距上次真拨 ≥60s ⇒ 到复探点")
  }

  test("F3:presence 侧的真实失败拨号同样刷新复探时钟（共享账本同一写面）") {
    val l = new P2pReachability
    l.noteFailure("dev", key, nowMs = 0L) // exec 探测失败
    // presence 在 t=50s 拍全败（noteFailure）⇒ 复探时钟重置 ⇒ t=70s 仍不到点（刚拨过 20s）
    l.noteFailure("dev", key, nowMs = 50_000L)
    assertEquals(l.dueForReprobe("dev", key, 70_000L), false, "presence 刚真拨失败过 ⇒ exec 不必 60s 内再拨")
    assertEquals(l.dueForReprobe("dev", key, 110_001L), true, "距 presence 真拨 ≥60s ⇒ 复探")
  }

  test("F3:无负缓存 ⇒ 复探判定恒 false（正常探测路径不受影响）") {
    val l = new P2pReachability
    assertEquals(l.dueForReprobe("dev", key, 0L), false)
  }

  // ===== F3×F2 闭环：死→活时间线（注入时间，无 sleep）=====

  test("夹具时间线:对端死 5min（多轮失败续窗）后恢复 ⇒ ≤复探间隔+预算 内回到直连") {
    val l = new P2pReachability
    // 0s..300s:每 60s 一拍真拨失败（对端死）⇒ 每拍叠加续窗（修前此链把窗钉死 15min）
    val beats = 0L to 300_000L by 60_000L
    beats.foreach(t => l.noteFailure("dev", key, nowMs = t))
    // 300s:对端复活。下一次派发在 300_001ms:负缓存在册（窗被续到 360s）⇒ 距上次真拨仅 1ms ⇒ 0ms 旁路
    assert(l.shouldSkip("dev", key, 300_001L), "窗仍有效（续期链）")
    assertEquals(l.dueForReprobe("dev", key, 300_001L), false, "刚拨过 ⇒ 本拍 0ms 旁路")
    // 360s:复探点到 ⇒ 复探（真实拨号成功 ⇒ noteSuccess 清账）
    assertEquals(l.dueForReprobe("dev", key, 360_000L), true, "恢复后最迟 60s 触发复探")
    l.noteSuccess("dev") // 复探成功（真拨通）
    assert(!l.shouldSkip("dev", key, 360_001L), "清账 ⇒ 下一拍派发直连")
    // 恢复时延 = 复探触发点（≤间隔 60s）+ 探测预算 1.2s + 清账即时 ⇒ ≤ 61.2s（修前 = 15min 满窗）
  }

  // ===== F5：无路由候选压制 =====

  test("F5:isNoRoute 消息矩阵（只认明确两类；超时/refused 不压制）") {
    assert(P2pProbePolicy.isNoRoute("Network is unreachable"))
    assert(P2pProbePolicy.isNoRoute("No route to host"))
    assertEquals(P2pProbePolicy.isNoRoute(null), false)
    assert(!P2pProbePolicy.isNoRoute("connection refused: /127.0.0.1:1"), "refused = 对端无服务，不是本机无出口")
    assert(!P2pProbePolicy.isNoRoute("connect timed out"), "超时不压制（可能是瞬时抖动）")
    assert(!P2pProbePolicy.isNoRoute(""), "空消息不压制")
  }

  test("F5:压制过滤——NoRoute 候选被滤除，TTL(300s) 到期自动复评") {
    val l = new P2pReachability
    val eps = List("http://[2001:db8::1]:6138", "http://10.0.0.2:6138")
    l.suppressNoRoute(eps.head, nowMs = 0L)
    val (usable1, n1) = l.suppressFilter(eps, nowMs = 1_000L)
    assertEquals(usable1, List("http://10.0.0.2:6138"), "无出口候选被滤除")
    assertEquals(n1, 1, "压制计数=1")
    val (usable2, _) = l.suppressFilter(eps, nowMs = 299_999L)
    assertEquals(usable2, List("http://10.0.0.2:6138"), "300s 内仍压制")
    val (usable3, n3) = l.suppressFilter(eps, nowMs = 300_001L)
    assertEquals(usable3, eps, "TTL 到期 ⇒ 复评（误压新配 v6 的最坏代价=5min）")
    assertEquals(n3, 0)
  }

  test("F5:压制键按 host:port 归一（地址集顺序/形态变化不漏压）") {
    val l = new P2pReachability
    l.suppressNoRoute("[2001:db8::1]:6138", nowMs = 0L)
    val (_, n) = l.suppressFilter(List("http://[2001:db8::1]:6138"), nowMs = 1_000L)
    assertEquals(n, 1, "裸 v6 与带 scheme 形态同键")
  }

  // ===== 并发探测（既有三条，改实例调用：压制账本同实例）=====

  /** 无 HTTP 服务的本机端口（探针必须判不可用）。 */
  private def deadEndpoint(): String =
    val s = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
    try s"http://127.0.0.1:${s.getLocalPort}"
    finally s.close()

  /** 一台真在服务的桩对端（应答 `/api/health` 200）——探针是 HTTP 探针，桩必须真应答。 */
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

  test("probeConcurrently:探测到真服务的端点 ⇒ 首胜即放行（活桩胜出）") {
    val l = new P2pReachability
    val (server, liveEp) = liveStub()
    l.probeConcurrently(List(liveEp), 1_200)
      .map { winner =>
        assertEquals(winner, Some(liveEp), "the serving candidate must win (HTTP probe, any status)")
      }
      .guarantee(IO.blocking(server.stop(0)))
  }

  test("probeConcurrently:死候选 + 活桩 ⇒ 首胜即放行，活的那个胜出（并发不串行）") {
    val l = new P2pReachability
    val (server, liveEp) = liveStub()
    val eps = List(deadEndpoint(), liveEp, deadEndpoint())
    val t0 = System.nanoTime()
    l.probeConcurrently(eps, 1_200)
      .map { winner =>
        val ms = (System.nanoTime() - t0) / 1000000L
        assertEquals(winner, Some(liveEp))
        assert(ms < 1_200L, s"first-wins must release as soon as the live candidate answers (took ${ms}ms)")
      }
      .guarantee(IO.blocking(server.stop(0)))
  }

  test("probeConcurrently:全部不可服务 ⇒ None，且耗时上界 = 单端点预算（不是候选数 × 预算）") {
    val l = new P2pReachability
    val eps = List(deadEndpoint(), deadEndpoint(), deadEndpoint())
    val t0 = System.nanoTime()
    l.probeConcurrently(eps, 1_200).map { winner =>
      val ms = (System.nanoTime() - t0) / 1000000L
      assertEquals(winner, None)
      assert(ms < 1_200L, s"concurrent probe must be bounded by one budget, took ${ms}ms")
    }
  }

end DirectLegRecoveryLedgerSpec
