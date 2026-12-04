package nebflow.net

/**
 * 阶段 0b 观测收口（2026-12-02）诊断查询面——**扩既有 conn 面，不另起诊断入口**
 * （设计稿 §4.3 + 任务书第 3 项）：一次查询 = 三类行，行词汇沿用 conn-event／
 * conn-summary 家族（前缀 `conn-diag`，同一观测流、同一可 grep 的 token 面）：
 *
 *   1. 每策略一行：装配腿表 / 最近选腿 / viaProxy（代理解析结果）/ 回退态 / 连败数；
 *   2. 每条负缓存条目一行（P2P 负缓存台账读数）；
 *   3. 最近 N 次回退事件行（取 [[nebflow.shared.ConnectionEventLog.recentLines]] 的
 *      回退家族子集，行文本原样携带——不二次加工）。
 *
 * 本文件是纯渲染 + 取数判据（spec 全覆盖）；数据由装配层喂入——层序 net < core/tools，
 * 台账条目由调用方映射成本文件的纯数据再进来，层内零上层 import。
 */
object NetLayerDiagnostics:

  /** 一条策略的腿状态快照（[[DefaultNetLayer.legFacts]] 产出）。 */
  final case class LegFact(
    policy: String,
    /** 装配腿表按声明序：`direct(auto),proxy(proxy)`。 */
    legs: String,
    /** 最近一次选腿（`-` = 该策略还没拨过）。 */
    currentLeg: String,
    /** 代理解析结果（走备腿时的已解析地址；`-` = 直连/未解析）。 */
    viaProxy: String,
    /** 回退态：`active` / `idle`。 */
    fallback: String,
    /** 直连连败数（状态机读数）。 */
    streak: Int,
    /** REST 专用各腿成功/失败累计；非 REST 策略为 0。 */
    directSuccess: Long = 0L,
    directFailure: Long = 0L,
    proxySuccess: Long = 0L,
    proxyFailure: Long = 0L,
    /** 最近一次切换原因，未发生切换为 `-`。 */
    lastSwitch: String = "-"
  )

  /** 一条负缓存条目快照（P2pReachability 条目由装配层映射；remainingMs 查询时刻现算）。 */
  final case class NegcacheFact(deviceId: String, addressKey: String, consecutive: Int, remainingMs: Long)

  /** 回退家族行判据（「最近 N 次回退事件」的取数口径）：层内切换/恢复行 + 台账负缓存行。 */
  def isFallbackRow(line: String): Boolean =
    line.contains("reason=proxy-failover") ||
      line.contains("reason=negative-cache") ||
      line.contains("reason=direct-restored")

  /** 一次查询 = 三类行（顺序固定：策略腿表 → 负缓存台账 → 最近回退事件）。 */
  def report(legs: List[LegFact], negcache: List[NegcacheFact], recentFallback: List[String]): List[String] =
    legs.map { f =>
      s"conn-diag layer=${f.policy} legs=${f.legs} leg=${f.currentLeg} viaProxy=${f.viaProxy} " +
        s"fallback=${f.fallback} streak=${f.streak} directSuccess=${f.directSuccess} " +
        s"directFailure=${f.directFailure} proxySuccess=${f.proxySuccess} proxyFailure=${f.proxyFailure} " +
        s"lastSwitch=${f.lastSwitch}"
    } ++
      negcache.map { n =>
        s"conn-diag layer=p2p negcache device=${n.deviceId} addr=${n.addressKey} " +
          s"consecutive=${n.consecutive} remainingMs=${n.remainingMs}"
      } ++
      recentFallback

end NetLayerDiagnostics
