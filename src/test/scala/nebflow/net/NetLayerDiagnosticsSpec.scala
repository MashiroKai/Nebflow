package nebflow.net

import munit.FunSuite

/**
 * 阶段 0b 观测收口（2026-12-02）诊断查询面的规格钉：**一次查询 = 三类行**
 * （策略腿表 / P2P 负缓存台账 / 最近回退事件），行词汇沿用 conn-event／conn-summary
 * 家族（前缀 `conn-diag`，同一 `nebflow.conn` 观测流，不另起诊断入口）。
 * 纯渲染 + 取数判据，全覆盖（数据由装配层喂入——层序 net < core/tools，台账条目
 * 由调用方映射成纯数据再进来）。
 */
class NetLayerDiagnosticsSpec extends FunSuite:

  test("report(0b): 每策略一行腿状态（腿表/当前腿/viaProxy/回退态/连败数）") {
    val rows = NetLayerDiagnostics.report(
      legs = List(
        NetLayerDiagnostics.LegFact("relay", "direct(auto),proxy(proxy)", "proxy", "198.51.100.7:7897", "active", 2)
      ),
      negcache = Nil,
      recentFallback = Nil
    )
    assertEquals(rows.size, 1)
    val r = rows.head
    assert(r.startsWith("conn-diag "), r)
    Seq(
      "layer=relay",
      "legs=direct(auto),proxy(proxy)",
      "leg=proxy",
      "viaProxy=198.51.100.7:7897",
      "fallback=active",
      "streak=2"
    ).foreach(f => assert(r.contains(f), s"missing [$f] in: $r"))
  }

  test("report(0b): 每条负缓存一行（设备/地址集/连败数/剩余窗）") {
    val rows = NetLayerDiagnostics.report(
      legs = Nil,
      negcache = List(NetLayerDiagnostics.NegcacheFact("dev-12345678", "addr-key", 3, 55_000L)),
      recentFallback = Nil
    )
    assertEquals(rows.size, 1)
    val r = rows.head
    assert(r.contains("layer=p2p"), r)
    assert(r.contains("negcache device=dev-12345678"), r)
    assert(r.contains("addr=addr-key"), r)
    assert(r.contains("consecutive=3"), r)
    assert(r.contains("remainingMs=55000"), r)
  }

  test("report(0b): 最近回退事件行原样携带（不二次加工）；三类行顺序=腿表→台账→事件") {
    val eventLine =
      "conn-event layer=relay dir=out peer=- link=- attempt=- event=down reason=proxy-failover " +
        "detail=streak=2 reason=ConnectException cooldownSec=300 heldMs=- backoffMs=300000"
    val rows = NetLayerDiagnostics.report(
      legs = List(NetLayerDiagnostics.LegFact("relay", "direct(auto)", "direct", "-", "idle", 0)),
      negcache = List(NetLayerDiagnostics.NegcacheFact("d", "k", 1, 1000L)),
      recentFallback = List(eventLine)
    )
    assertEquals(
      rows,
      List(
        "conn-diag layer=relay legs=direct(auto) leg=direct viaProxy=- fallback=idle streak=0 directSuccess=0 directFailure=0 proxySuccess=0 proxyFailure=0 lastSwitch=-",
        "conn-diag layer=p2p negcache device=d addr=k consecutive=1 remainingMs=1000",
        eventLine
      )
    )
  }

  test("isFallbackRow(0b): 回退家族判据=切换/恢复行 + 台账负缓存行；其余不取") {
    assert(
      NetLayerDiagnostics.isFallbackRow(
        "conn-event layer=relay dir=out peer=- link=- attempt=- event=down reason=proxy-failover detail=streak=2 heldMs=- backoffMs=300000"
      ),
      "层内切换行"
    )
    assert(
      NetLayerDiagnostics.isFallbackRow(
        "conn-event layer=relay dir=out peer=- link=- attempt=- event=up reason=direct-restored detail=cooldown-elapsed heldMs=- backoffMs=-"
      ),
      "恢复转移行"
    )
    assert(
      NetLayerDiagnostics.isFallbackRow(
        "conn-event layer=p2p dir=out peer=dev link=dev attempt=- event=retry reason=negative-cache detail=addr=k relay heldMs=- backoffMs=55000"
      ),
      "台账命中旁路行"
    )
    assert(
      !NetLayerDiagnostics.isFallbackRow(
        "conn-event layer=presence dir=out peer=dev link=dev attempt=- event=abort reason=ping-timeout detail=9320 heldMs=68000 backoffMs=-"
      ),
      "presence 判死行不是回退家族"
    )
    assert(!NetLayerDiagnostics.isFallbackRow("conn-summary layer=relay state=up"), "汇总行不取")
  }

end NetLayerDiagnosticsSpec
