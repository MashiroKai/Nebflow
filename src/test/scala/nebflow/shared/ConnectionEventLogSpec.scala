package nebflow.shared

import munit.FunSuite

import java.util.concurrent.atomic.AtomicLong

/**
 * linkdiag 第 1 阶段（作者第一优先：本地连接日志）——结构化 conn-event / conn-summary
 * 的规格钉。红→绿：先有本 spec（引用尚不存在的 API = 计划内基点红），再最小实现转绿。
 *
 * 字段契约（任务书）：一行一次状态变化，含 方向与对端、链路 id、第几次尝试、
 * 原因（关闭码＋短语／错误类／ping 超时毫秒）、上一段存活时长、本次退避；
 * 低频汇总（链路状态、最近入向帧距今、往返时延、重连次数、丢弃计数）；
 * 风暴时按窗口聚合不刷屏、总量有上限。
 */
class ConnectionEventLogSpec extends FunSuite:

  private def newLog(startMs: Long = 1_000_000L): (ConnectionEventLog, AtomicLong) =
    val clock = new AtomicLong(startMs)
    (new ConnectionEventLog(() => clock.get), clock)

  private def ev(
    event: String = "down",
    layer: String = "relay",
    peer: String = "link.mystand.space",
    attempt: Int = 3,
    reason: String = "close-1005",
    detail: String = "no-status",
    heldMs: Long = 1766000L,
    backoffMs: Long = 8000L,
    linkId: String = "t-abc12345",
    dir: String = "out"
  ): ConnectionEvent =
    ConnectionEvent(layer, dir, peer, linkId, attempt, event, reason, detail, heldMs, backoffMs)

  test("state change renders one k=v line with all required fields") {
    val (log, _) = newLog()
    val lines = log.decide(ev())
    assertEquals(lines.size, 1)
    val l = lines.head
    assert(l.startsWith("conn-event "), s"prefix in: $l")
    val required = Seq(
      "layer=relay",
      "dir=out",
      "peer=link.mystand.space",
      "link=t-abc12345",
      "attempt=3",
      "event=down",
      "reason=close-1005",
      "heldMs=1766000",
      "backoffMs=8000"
    )
    required.foreach(f => assert(l.contains(f), s"missing [$f] in: $l"))
    assert(l.contains("detail=no-status"), s"detail in: $l")
    assertEquals(lines.count(_.contains("conn-event")), 1) // exactly ONE line per state change
  }

  test("n/a attempt/held/backoff render as dash") {
    val (log, _) = newLog()
    val l = log.decide(ev(attempt = -1, heldMs = -1, backoffMs = -1)).head
    assert(l.contains("attempt=-"), l)
    assert(l.contains("heldMs=-"), l)
    assert(l.contains("backoffMs=-"), l)
  }

  test("close code helper renders code plus RFC phrase") {
    assertEquals(ConnectionEvent.closeReason(1005), "close-1005(no-status)")
    assertEquals(ConnectionEvent.closeReason(1006), "close-1006(abnormal)")
    assertEquals(ConnectionEvent.closeReason(1000), "close-1000(normal)")
    assertEquals(ConnectionEvent.closeReason(3000), "close-3000")
  }

  test("ping timeout abort carries the overdue ms") {
    val (log, _) = newLog()
    val l = log
      .decide(ev(event = "abort", reason = "ping-timeout", detail = "9320", heldMs = 68000L, backoffMs = -1L))
      .head
    assert(l.contains("event=abort"), l)
    assert(l.contains("reason=ping-timeout"), l)
    assert(l.contains("detail=9320"), l)
    assert(!l.contains("detail=no-status"), l)
  }

  test("storm: repeats inside the window are counted, flush emits ONE aggregate line") {
    val (log, clock) = newLog()
    assertEquals(log.decide(ev()).size, 1) // first: immediate line
    clock.addAndGet(1000)
    for _ <- 1 to 50 do
      log.decide(ev())
      clock.addAndGet(100)
    // inside the window: no further lines were observable — decide returned empty
    clock.addAndGet(ConnectionEventLog.StormWindowMs + 1)
    val next = log.decide(ev()) // new window starts; the old one must flush as aggregate
    val agg = next.filter(_.contains("aggregate=true"))
    assertEquals(agg.size, 1, s"exactly one aggregate line in: $next")
    assert(agg.head.contains("count=51"), s"first + 50 repeats in: ${agg.head}")
    assert(agg.head.contains("layer=relay") && agg.head.contains("event=down"), agg.head)
    assertEquals(next.count(_.startsWith("conn-event")), 2) // aggregate + fresh line
  }

  test("different (layer,peer,event) keys never merge") {
    val (log, _) = newLog()
    val a = log.decide(ev(peer = "link.mystand.space"))
    val b = log.decide(ev(layer = "presence", peer = "DESKTOP-V7EUCHT"))
    assertEquals(a.size, 1)
    assertEquals(b.size, 1)
    assert(b.head.contains("layer=presence"), b.head)
  }

  test("summary sweep renders required fields and dropped counter; stale storms flush there too") {
    val (log, clock) = newLog()
    log.noteHeartbeat(
      "relay",
      "link.mystand.space",
      "t-abc12345",
      "up",
      lastInboundAgoMs = 42,
      rttMs = Some(118),
      reconnects = 3
    )
    log.decide(ev()) // open a storm window (state flips to down: event is newer than the heartbeat)
    clock.addAndGet(1000)
    for _ <- 1 to 9 do
      log.decide(ev())
      clock.addAndGet(100)
    clock.addAndGet(ConnectionEventLog.StormWindowMs + 1)
    val lines = log.summarySweep()
    val s = lines.find(_.startsWith("conn-summary")).getOrElse(fail(s"no conn-summary in: $lines"))
    Seq(
      "layer=relay",
      "peer=link.mystand.space",
      "link=t-abc12345",
      "state=down", // events (down) are newer than the heartbeat (up): latest signal wins
      "lastInboundAgoMs=",
      "rttMs=118", // rtt/reconnects survive event-driven updates (only heartbeats carry them)
      "reconnects=3"
    ).foreach(f => assert(s.contains(f), s"missing [$f] in: $s"))
    // the stale storm window must have been flushed by the sweep (aggregate present)
    assert(
      lines.exists(l => l.contains("aggregate=true") && l.contains("count=10")),
      s"storm flush in sweep: $lines"
    )
  }

  test("hard cap: keys beyond the cap are dropped and counted, never logged") {
    val (log, _) = newLog()
    var logged = 0
    for i <- 0 until ConnectionEventLog.MaxTrackedKeys + 50 do
      logged += log.decide(ev(peer = s"peer-$i", event = "down")).size
    assert(log.droppedCount >= 50, s"dropped=${log.droppedCount}")
    assert(logged <= ConnectionEventLog.MaxTrackedKeys, s"logged=$logged cap=${ConnectionEventLog.MaxTrackedKeys}")
  }

  test("sanitizer: newlines collapse, oversize detail truncates") {
    val (log, _) = newLog()
    val l = log.decide(ev(detail = "bad\nstuff\r\nwith  spaces" + "x" * 300)).head
    assert(!l.contains("\n"), l)
    assert(l.length < 500, s"line too long: ${l.length}")
  }

  // ===== 阶段 0b 观测收口（2026-12-02）：最近事件环（诊断查询取数面） =====
  //
  // 「最近 N 次回退事件」的取数底座：宿主有界保留最近渲染行（conn-event 原样），
  // 查询面（NetLayerDiagnostics / 装配层）取尾部子集。风暴静默计数不进环——环里
  // 只有真落过日志的行，与日志流一一对应。

  test("recent(0b): rendered lines land in the ring, old→new order") {
    val (log, _) = newLog()
    log.decide(ev(peer = "a", event = "down"))
    log.decide(ev(peer = "b", event = "up"))
    val recent = log.recentLines(10)
    assertEquals(recent.size, 2)
    assert(recent.head.contains("peer=a"), s"old first: $recent")
    assert(recent.last.contains("peer=b"), s"newest last: $recent")
  }

  test("recent(0b): storm-counted repeats do NOT enter the ring (rendered lines only)") {
    val (log, clock) = newLog()
    log.decide(ev()) // rendered
    for _ <- 1 to 5 do
      log.decide(ev()) // silently counted inside the storm window
      clock.addAndGet(100)
    assertEquals(log.recentLines(10).size, 1, "silently-counted repeats leave no line")
  }

  test("recent(0b): take bounded by max, ring capped, reset clears") {
    val (log, _) = newLog()
    for i <- 0 until ConnectionEventLog.RecentMax + 20 do log.decide(ev(peer = s"p-$i", event = "down"))
    assertEquals(log.recentLines(Int.MaxValue).size, ConnectionEventLog.RecentMax, "ring cap holds memory bounded")
    assertEquals(log.recentLines(3).size, 3, "take bounded by max")
    assert(log.recentLines(1).head.contains("p-147"), "newest line wins")
    log.reset()
    assertEquals(log.recentLines(10).size, 0, "reset clears the ring")
  }
