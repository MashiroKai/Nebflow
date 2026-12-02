package nebflow.core.browser

import io.circe.Json
import io.circe.syntax.*

import java.net.URI

import scala.util.Try

/*
 * BU P2 · 页签池纯策略层（权威依据：vault 审计文档主线三「页签池：并发批下载用页签池——
 * LRU 上限、每站限速、全列表协议防串号（协议形状同 ZCode 页签面）」；现状审计 §五#6
 * 「BrowserSessions（多 target 池）…并发任务防串号断言」）。
 *
 * 无 IO（可单测）：
 * - 全列表协议：tabId = CDP target id（签活期间稳定，防串号）；按 tab_id 定位，绝不按列表位置猜。
 * - 按站复用：同 origin 的存活页签即复用（最近使用优先）——结构性「每站单签」：池不为已有
 *   同站签的站点再开第二签（「每站限速」的落法，design.md 明示理由）。
 * - 上限与闲置回收：max_tabs（NEBFLOW_BROWSER_MAX_TABS 覆盖，钳制 1..8，缺省 4）；开签
 *   时机惰性回收——闲置超 TTL 先回收（未知近期 0 最先），超上限再按 LRU 压回。
 * - target 列表与时刻由调用方注入：编排缝可单测防串号（同站连开复用同签、异站独立签）。
 */
object BrowserTabPool:

  /** 闲置阈值：最近使用早于 now-TTL 即闲置（开签时惰性回收）。 */
  val IdleTtlMs: Long = 600_000L

  val DefaultMaxTabs: Int = 4

  /** 池内一个页签的读数（tabId = CDP target id，稳定）。lastUsedMs=0 = 未知近期（回收序最先）。 */
  final case class TabEntry(tabId: String, url: String, title: String, lastUsedMs: Long)

  /** 开签计划：命中复用（evict 空、create=false）；未命中给淘汰清单并建新签。 */
  final case class TabPlan(reuse: Option[String], evict: List[String], create: Boolean)

  /** origin 归一：http(s) 取 scheme://host（80/443 显式端口归一省略）；非 http(s)/坏 url → ""。 */
  def originOf(url: String): String =
    Try(URI(url)).toOption
      .flatMap { u =>
        Option(u.getScheme).map(_.toLowerCase).filter(s => s == "http" || s == "https").map { s =>
          val host = Option(u.getHost).getOrElse("")
          val port = u.getPort
          if port == -1 || (s == "http" && port == 80) || (s == "https" && port == 443) then s"$s://$host"
          else s"$s://$host:$port"
        }
      }
      .getOrElse("")

  /** 按站复用：同 origin 存活页签（最近使用优先）；无命中 / url 无 origin → None。 */
  def findReusable(entries: List[TabEntry], url: String): Option[String] =
    val origin = originOf(url)
    if origin.isEmpty then None
    else
      entries
        .filter(e => originOf(e.url) == origin)
        .sortBy(-_.lastUsedMs)
        .headOption
        .map(_.tabId)

  /**
   * 淘汰计划（开签时机惰性回收）：闲置超 TTL 的签全回收（未知近期 0 最先）；超上限时
   * 再按「闲置优先、其后 LRU」取足数量压回 cap。返回待关 tabId 清单。
   */
  def planEviction(entries: List[TabEntry], cap: Int, nowMs: Long, idleTtlMs: Long): List[String] =
    val idle = entries.filter(e => e.lastUsedMs < nowMs - idleTtlMs).sortBy(_.lastUsedMs)
    val rest = entries.filterNot(idle.contains).sortBy(_.lastUsedMs)
    if entries.size <= cap then idle.map(_.tabId)
    else (idle ++ rest).take(math.max(entries.size - cap, idle.size)).map(_.tabId)

  /**
   * 开签计划：同站命中即复用（不淘汰、不建签）；未命中则按淘汰计划腾位（预留新签一位：
   * 建签后总数 ≤ cap）并建新签。
   */
  def planOpen(entries: List[TabEntry], url: String, cap: Int, nowMs: Long, idleTtlMs: Long): TabPlan =
    findReusable(entries, url) match
      case Some(id) => TabPlan(Some(id), Nil, false)
      case None => TabPlan(None, planEviction(entries, cap - 1, nowMs, idleTtlMs), true)

  /** 池上限：NEBFLOW_BROWSER_MAX_TABS 覆盖（非法值回缺省），钳制 1..8，缺省 4。 */
  def maxTabs(env: String => Option[String]): Int =
    env("NEBFLOW_BROWSER_MAX_TABS")
      .flatMap(v => Try(v.trim.toInt).toOption)
      .map(BrowserPolicy.clampInt(_, 1, 8))
      .getOrElse(DefaultMaxTabs)

  /**
   * 全列表协议渲染：稳定 tabId 透传、url 脱敏（查询串整段替换）、origin、标题、active 标记；
   * 按最近使用降序（稳定排序，同刻保持原序）。
   */
  def renderList(entries: List[TabEntry], activeTabId: Option[String]): Json =
    Json.obj(
      "tabs" -> entries
        .sortBy(-_.lastUsedMs)
        .map { t =>
          Json.obj(
            "tabId" -> t.tabId.asJson,
            "url" -> BrowserPolicy.redactUrl(t.url).asJson,
            "origin" -> originOf(t.url).asJson,
            "title" -> t.title.asJson,
            "active" -> activeTabId.contains(t.tabId).asJson
          )
        }
        .asJson
    )

end BrowserTabPool
