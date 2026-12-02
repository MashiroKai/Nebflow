package nebflow.core.browser

import io.circe.parser.parse
import munit.FunSuite

import scala.util.Try

/*
 * BU P2 · 页签池契约（权威依据：vault 审计文档主线三「页签池：并发批下载用页签池——
 * LRU 上限、每站限速、全列表协议防串号（协议形状同 ZCode 页签面）」；现状审计 §五#6
 * 「BU P2：页签池、录制 | BrowserSessions（多 target 池） | 并发任务防串号断言」）。
 *
 * 钉死：
 *  1. origin 归一：http(s) 取 scheme://host（80/443 归一省略端口）；非 http(s)/坏 url → 空（永不复用）。
 *  2. 按站复用：同 origin 命中最近使用优先；blank/未知 origin 不复用。
 *  3. 上限与闲置回收：未超上限只回收闲置超 TTL 的签（未知近期 0 最先）；超上限先闲置后 LRU，压回上限。
 *  4. 开签计划：命中即复用不淘汰；未命中给淘汰清单＋建新签。
 *  5. max_tabs：NEBFLOW_BROWSER_MAX_TABS 覆盖，非法回缺省 4，钳制 1..8。
 *  6. 全列表协议：稳定 tabId 透传、url 脱敏、active 标记、按最近使用排序。
 *  7. 防串号：同站连开复用同签（不产生第二签）；异站连开各自独立签。
 *  8. 注册面：browser_tabs_* 三名进 TOOL_MAP / ALL_TOOLS / 引擎白名单，要求可信身份；动词面十四名。
 */
class BrowserTabPoolSpec extends FunSuite:

  private val Now = 1_000_000_000L
  private val Ttl = BrowserTabPool.IdleTtlMs

  private def e(id: String, url: String, used: Long, title: String = "t"): BrowserTabPool.TabEntry =
    BrowserTabPool.TabEntry(id, url, title, used)

  // ── 1. origin 归一 ─────────────────────────────────────────────────

  test("origin 归一：http(s) 取 scheme://host（80/443 归一省略）；非 http(s) 与坏 url 给空") {
    assertEquals(BrowserTabPool.originOf("https://a.example.com/p?q=1"), "https://a.example.com")
    assertEquals(BrowserTabPool.originOf("http://a.example.com:80/x"), "http://a.example.com")
    assertEquals(BrowserTabPool.originOf("https://a.example.com:443/"), "https://a.example.com")
    assertEquals(BrowserTabPool.originOf("https://a.example.com:8443/x"), "https://a.example.com:8443")
    assertEquals(BrowserTabPool.originOf("http://a.example.com:8080/"), "http://a.example.com:8080")
    assertEquals(BrowserTabPool.originOf("about:blank"), "")
    assertEquals(BrowserTabPool.originOf("data:text/html,x"), "")
    assertEquals(BrowserTabPool.originOf("ftp://f.example.com/x"), "")
    assertEquals(BrowserTabPool.originOf("not a url"), "")
    assertEquals(BrowserTabPool.originOf(""), "")
  }

  // ── 2. 按站复用 ────────────────────────────────────────────────────

  test("按站复用：同 origin 命中最近使用优先；无命中 / blank 不复用") {
    val entries = List(
      e("A", "https://a.example.com/old", 100L),
      e("B", "https://a.example.com/new", 200L),
      e("C", "https://c.example.com/", 300L)
    )
    assertEquals(BrowserTabPool.findReusable(entries, "https://a.example.com/x"), Some("B"))
    assertEquals(BrowserTabPool.findReusable(entries, "https://zz.example.com/"), None)
    assertEquals(BrowserTabPool.findReusable(List(e("B", "about:blank", 1L)), "https://a.example.com/"), None)
    assertEquals(BrowserTabPool.findReusable(Nil, "https://a.example.com/"), None)
  }

  // ── 3. 上限与闲置回收 ──────────────────────────────────────────────

  test("上限与闲置回收：未超上限只回收闲置（未知近期 0 最先）；超上限先闲置后 LRU 压回上限") {
    val fresh = List(e("A", "https://a.com/", Now - 100L), e("B", "https://b.com/", Now))
    assertEquals(BrowserTabPool.planEviction(fresh, 4, Now, Ttl), Nil, "未超上限且无闲置：不淘汰")
    val withUnknown = e("U", "https://u.com/", 0L) :: fresh
    assertEquals(BrowserTabPool.planEviction(withUnknown, 4, Now, Ttl), List("U"), "未超上限：只回收闲置（0=未知近期最先）")
    val idleTooOld = e("I", "https://i.com/", Now - Ttl - 1L) :: fresh
    assertEquals(BrowserTabPool.planEviction(idleTooOld, 4, Now, Ttl), List("I"), "闲置超 TTL 即回收")
    val overCap = List(
      e("I", "https://i.com/", Now - Ttl - 5L),
      e("U", "https://u.com/", 0L),
      e("C", "https://c.com/", Now),
      e("D", "https://d.com/", Now - 1L)
    )
    assertEquals(
      BrowserTabPool.planEviction(overCap, 2, Now, Ttl),
      List("U", "I"),
      "超上限 2：闲置两条正好压回（闲置序：0 未知先，其次更久闲置）"
    )
    val noIdle = List(
      e("A", "https://a.com/", Now - 100L),
      e("B", "https://b.com/", Now - 50L),
      e("C", "https://c.com/", Now)
    )
    assertEquals(BrowserTabPool.planEviction(noIdle, 2, Now, Ttl), List("A"), "无闲置：按 LRU 淘汰最久未用")
    val idleBeyondNeed = List(
      e("I1", "https://i1.com/", Now - Ttl - 9L),
      e("I2", "https://i2.com/", Now - Ttl - 1L),
      e("C", "https://c.com/", Now),
      e("D", "https://d.com/", Now - 1L)
    )
    assertEquals(
      BrowserTabPool.planEviction(idleBeyondNeed, 3, Now, Ttl),
      List("I1", "I2"),
      "闲置数超出压回所需：闲置全回收（闲置回收不受压回数限制）"
    )
  }

  // ── 4. 开签计划 ────────────────────────────────────────────────────

  test("开签计划：命中即复用不淘汰；未命中给淘汰清单＋建新签") {
    val entries = List(e("A", "https://a.com/p", Now - 10L), e("B", "https://b.com/", Now))
    val reuse = BrowserTabPool.planOpen(entries, "https://a.com/other", 4, Now, Ttl)
    assertEquals(reuse, BrowserTabPool.TabPlan(Some("A"), Nil, false), "同站命中：复用、不淘汰、不建签")
    val create = BrowserTabPool.planOpen(entries, "https://z.com/", 2, Now, Ttl)
    assertEquals(create.reuse, None)
    assert(create.create, "未命中：建新签")
    assertEquals(create.evict, List("A"), "cap=2 已满：淘汰最久未用的 A 给新签腾位")
    val roomy = BrowserTabPool.planOpen(entries, "https://z.com/", 4, Now, Ttl)
    assertEquals(roomy.evict, Nil, "cap 未满：不淘汰")
  }

  // ── 5. max_tabs 钳制 ───────────────────────────────────────────────

  test("max_tabs：环境覆盖；非法回缺省 4；钳制 1..8") {
    assertEquals(BrowserTabPool.maxTabs(_ => None), 4)
    assertEquals(BrowserTabPool.maxTabs(k => if k == "NEBFLOW_BROWSER_MAX_TABS" then Some("6") else None), 6)
    assertEquals(BrowserTabPool.maxTabs(k => if k == "NEBFLOW_BROWSER_MAX_TABS" then Some("abc") else None), 4)
    assertEquals(BrowserTabPool.maxTabs(k => if k == "NEBFLOW_BROWSER_MAX_TABS" then Some(" 2 ") else None), 2)
    assertEquals(BrowserTabPool.maxTabs(k => if k == "NEBFLOW_BROWSER_MAX_TABS" then Some("99") else None), 8)
    assertEquals(BrowserTabPool.maxTabs(k => if k == "NEBFLOW_BROWSER_MAX_TABS" then Some("0") else None), 1)
  }

  // ── 6. 全列表协议 ──────────────────────────────────────────────────

  test("全列表协议：稳定 tabId 透传、url 脱敏、active 标记、按最近使用排序") {
    val json = BrowserTabPool.renderList(
      List(e("A", "https://a.com/p?token=secret", 5L, "A页"), e("B", "https://b.com/", 10L, "B页")),
      activeTabId = Some("A")
    )
    val c = parse(json.spaces2).toOption.get.hcursor
    val tabs = c.downField("tabs").focus.get.asArray.get
    assertEquals(tabs.length, 2)
    val first = tabs(0).hcursor
    assertEquals(first.get[String]("tabId").toOption, Some("B"), "最近使用的排前")
    assertEquals(first.get[Boolean]("active").toOption, Some(false))
    val second = tabs(1).hcursor
    assertEquals(second.get[String]("tabId").toOption, Some("A"), "tabId 原样透传（稳定 id）")
    assertEquals(second.get[String]("url").toOption, Some("https://a.com/p?…"), "url 脱敏")
    assertEquals(second.get[Boolean]("active").toOption, Some(true))
  }

  // ── 7. 防串号（编排缝） ────────────────────────────────────────────

  test("防串号：同站连开复用同签（不产生第二签）；异站连开各自独立签") {
    var live = List.empty[BrowserTabPool.TabEntry]
    var seq = 0
    def open(url: String): String =
      val plan = BrowserTabPool.planOpen(live, url, 4, Now, Ttl)
      plan.evict.foreach(id => live = live.filterNot(_.tabId == id))
      val id = plan.reuse.getOrElse { seq += 1; s"T$seq" }
      live = live.filterNot(_.tabId == id) :+ BrowserTabPool.TabEntry(id, url, "t", Now)
      id
    val t1 = open("https://a.example.com/x")
    val t2 = open("https://a.example.com/y")
    assertEquals(t2, t1, "同站连开：复用同一签（结构性每站单签，不产生第二签）")
    val t3 = open("https://b.example.com/x")
    assert(t3 != t1, "异站连开：独立新签")
    val t4 = open("https://c.example.com/x")
    assert(t4 != t1 && t4 != t3, "第三站再开：独立新签")
    assertEquals(live.map(_.tabId).distinct.length, live.length, "签 id 全程不重（稳定 id，无串号）")
  }

  // ── 8. 注册面 ──────────────────────────────────────────────────────

  test("注册面：browser_tabs_* 三名进 TOOL_MAP / ALL_TOOLS / 白名单，可信身份；动词面十四名") {
    import nebflow.core.tools.*
    List(BrowserTabsListTool.Name, BrowserTabsOpenTool.Name, BrowserTabsCloseTool.Name).foreach { n =>
      assert(ToolRegistry.TOOL_MAP.contains(n), s"$n in TOOL_MAP")
      assert(ToolRegistry.TOOL_MAP(n).requiresTrustedExecutionIdentity, s"$n trusted identity")
      assert(ToolRegistry.ALL_TOOLS.exists(_.name == n), s"$n in ALL_TOOLS")
      assert(nebflow.core.plugin.PluginRegistry.EngineToolWhitelist.contains(n), s"$n in engine whitelist")
    }
    assertEquals(BrowserVerbNames.All.size, 14, "动词面：九动词＋download_batch＋login＋tabs×3 = 14")
    val schema = ToolRegistry.TOOL_MAP(BrowserTabsOpenTool.Name).inputSchema
    assert(schema("properties").flatMap(_.asObject).exists(_.contains("url")))
  }

end BrowserTabPoolSpec
