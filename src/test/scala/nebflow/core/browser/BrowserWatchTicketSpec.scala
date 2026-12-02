package nebflow.core.browser

import munit.FunSuite

/**
 * BU 按需围观入口批 · 支1（2026-12-02）：围观票族回归（设计稿 §十一 支1 测试清单
 * 「票族回归：一次性／过期／归属不匹配拒绝」）——票形态与接管票同类（同一
 * [[BrowserTakeoverTickets]] 实现，注入假钟驱动过期），本 spec 钉住围观侧用法的
 * 四条语义：
 *   ① 一次性：consume 成功后票即出册，二次消费拒；
 *   ② 过期：TTL 过后 inspect／consume 双拒；
 *   ③ 归属不匹配拒绝 = consume 谓词不过 ⇒ 返回 None **且不消耗票**（失败不消耗，
 *      重开卡面即可重铸——设计稿 §六票行口径）；
 *   ④ 无主会话拒围观 = 谓词（`isOwned`）在发放与消费两端都要成立（发放端由主 /ws
 *      `browserWatchTicket` 分支执行「名下在线会话为空即不发」，消费端由
 *      `/ws/browser-watch` start 分支执行）。
 */
class BrowserWatchTicketSpec extends FunSuite:

  private val t0 = 1_000_000L

  private def newTickets(ttl: Long = 120_000L): (BrowserTakeoverTickets, () => Long) =
    var now = t0
    val tickets = new BrowserTakeoverTickets(() => now, ttl)
    (
      tickets,
      () =>
        now += 1_000L; now
    )

  test("一次性：consume 成功即出册，二次消费拒") {
    val (tickets, _) = newTickets()
    val ticket = tickets.issue("watch", "agent-1", "browser-1")
    val first = tickets.consume(ticket, b => b.session == "browser-1")
    assertEquals(first.map(_.session), Some("browser-1"))
    assertEquals(first.map(_.agent), Some("agent-1"))
    assertEquals(tickets.consume(ticket, _ => true), None)
    assertEquals(tickets.inspect(ticket), None)
  }

  test("过期：TTL 后 inspect／consume 双拒") {
    val (tickets, tick) = newTickets(ttl = 120_000L)
    val ticket = tickets.issue("watch", "agent-1", "browser-1")
    assertEquals(tickets.inspect(ticket).map(_.session), Some("browser-1"))
    // 121 秒后过期。
    for _ <- 1 to 121 do tick()
    assertEquals(tickets.inspect(ticket), None)
    assertEquals(tickets.consume(ticket, _ => true), None)
  }

  test("归属不匹配拒绝：谓词不过 ⇒ None 且不消耗票（可原票重试）") {
    val (tickets, _) = newTickets()
    val ticket = tickets.issue("watch", "agent-1", "browser-1")
    // 会话易主/无主窗口：谓词不过不消耗——授权链恢复后原票仍可用（TTL 内）。
    assertEquals(tickets.consume(ticket, _ => false), None)
    assertEquals(tickets.inspect(ticket).map(_.session), Some("browser-1"))
    assertEquals(tickets.consume(ticket, _ => true).map(_.session), Some("browser-1"))
  }

  test("无主会话拒围观：isOwned=false 的会话在消费端谓词处被拒") {
    val registry = new BrowserTakeoverRegistry
    val (tickets, _) = newTickets()
    // 模拟发放后归属被移除（引擎重启/会话关闭窗口）：票在、登记不在 → 拒。
    registry.created("browser-1", "agent-1")
    val ticket = tickets.issue("watch", "agent-1", "browser-1")
    registry.remove("browser-1")
    assertEquals(registry.isOwned("browser-1"), false)
    assertEquals(tickets.consume(ticket, b => registry.isOwned(b.session)), None)
  }

  test("两族票互不通用：围观票不能当接管票用（实例隔离）") {
    val takeover = new BrowserTakeoverTickets(() => t0, 120_000L)
    val watch = new BrowserTakeoverTickets(() => t0, 120_000L)
    val wt = watch.issue("watch", "agent-1", "browser-1")
    assertEquals(takeover.inspect(wt), None)
    assertEquals(takeover.consume(wt, _ => true), None)
  }

  test("tabId 随票据保存并归一化空白值") {
    val (tickets, _) = newTickets()
    val tWithTab = tickets.issue("watch", "agent-1", "browser-1", Some(" tab-42 "))
    val tBlankTab = tickets.issue("watch", "agent-1", "browser-1", Some("   "))
    assertEquals(tickets.consume(tWithTab, _ => true).flatMap(_.tabId), Some("tab-42"))
    assertEquals(tickets.consume(tBlankTab, _ => true).flatMap(_.tabId), None)
  }

end BrowserWatchTicketSpec
