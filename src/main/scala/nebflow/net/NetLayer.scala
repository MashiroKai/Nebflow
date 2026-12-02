package nebflow.net

import cats.effect.{IO, Resource}
import nebflow.shared.{ConnectionEvent, ConnectionEventLog, DirectProxyFallback, NebflowLogger}

import java.util.concurrent.ConcurrentHashMap

/**
 * 统一网络层 · 种子实现（第 2 阶段条目 2，作者裁定 2026-12-01「relay 腿的代理备腿」）。
 *
 * 本批是**种子子集**（接口草案 v1 的最小实现；草案评审后可能改名改形，以行为与测试为准）：
 *   - 只声明 `stream(policy)` 与 `events` 两个成员（`http`/`selfCheck` 不实现就不声明）；
 *   - `NetStream` 在种子版 = **连接计划句柄**（生效腿 + 已解析代理地址 + 成败回执），
 *     relay 腿经它拿连接配置，**不直接碰代理解析**；草案 v1 的帧面
 *     （send/inbound/state）留给 v2 收编，种子版不占名。
 *
 * 行为面（spec 钉死）：
 *   ① 主腿健康（未触发回退）⇒ 恒发主腿、**绝不咨询代理解析器**（零调用可观测）；
 *   ② 主腿连续失败达 `Route.Auto(fallback).threshold`（缺省 2）⇒ 切备腿
 *      （`Route.ProxyOnly`），每次走备腿打一行
 *      `conn-event … event=retry reason=proxy-failover detail=via-proxy`；
 *   ③ 冷却 `cooldown`（缺省 5min）到期 ⇒ 自动回直连（下一次拨号仍先直连）；
 *      主腿成功即清零计数（复用 [[DirectProxyFallback]] 语义，实现零新状态机）；
 *   ④ `Route.Direct` 的腿**永不走代理**（按腿声明，P2P/LAN 语义保留）；
 *   ⑤ 备腿自身失败不迁移状态（退避由业务腿既有梯子承担）；
 *   ⑥ 总闸 `nebflow.net.proxyFallback.enabled=false` ⇒ 解析器永不咨询、备腿永不激活。
 */
trait NetLayer:
  /** 长连接拨号计划：acquire = 选腿（备腿时打 via-proxy conn-event）；种子版 release 为 no-op。 */
  def stream(policy: StreamPolicy): Resource[IO, NetStream]
  /** conn-event／conn-summary 唯一宿主（`nebflow.conn` 观测面，第 1 阶段词汇原样沿用）。 */
  def events: ConnectionEventLog

/** 一次拨号的层内产物：生效腿 + 代理地址 + 成败回执面。 */
trait NetStream:
  /** 本次生效腿（直连腿 / 备腿）。 */
  def leg: Leg
  /** 走备腿时 = 已解析代理地址；直连 = None。 */
  def viaProxy: Option[ProxyEndpoint]
  /** 连接成功回执：直连腿 ⇒ 清零连败（若由此退出回退态，打一行恢复日志）。 */
  def recordSuccess(): IO[Unit]
  /** 连接失败回执：直连腿计连败；达到阈值即切备腿。备腿失败不动层内状态。 */
  def recordFailure(err: Throwable): IO[Unit]

object NetLayer:

  /** 进程级单例（生产装配点 GatewayMain；spec 用 DefaultNetLayer 注入桩自建）。 */
  lazy val production: NetLayer =
    DefaultNetLayer(ProxyResolver.production(), ConnectionEventLog.current)

  /**
   * 阶段 1 裸层（2026-12-02 收编批）：恒直连（解析器恒 `None`）+ 无宿主事件
   * （no-op sink）。腿未装配生产层时的缺省面——旧 `OutboundHttpClients`
   * `directOrFallbackProxySelector` 生产行为的层内承接：部署 JVM 无
   * `ProxySelector.setDefault` 且未开 `useSystemProxies` ⇒ 默认选择器恒 NO_PROXY，
   * 旧直连臂在任何属性组合下都恒直连；本裸层的「解析器恒 None ⇒ 备腿缺席不切换」
   * 形态与 NetLayerSpec 的「未配置对照」用例同形，行为逐字节一致。
   * 单例共享安全：备腿缺席 ⇒ 回退状态机的状态对拨号行为零影响（激活与否都留主腿），
   * 多个腿实例 / spec 共享不投毒。
   */
  lazy val directOnly: NetLayer = DefaultNetLayer(
    new ProxyResolver:
      def resolve: Option[ProxyEndpoint] = None,
    ConnectionEventLog(() => System.currentTimeMillis(), _ => ())
  )

end NetLayer

final case class DefaultNetLayer(
  resolver: ProxyResolver,
  eventsLog: ConnectionEventLog,
  clockMs: () => Long = () => System.currentTimeMillis(),
  proxyFallbackEnabled: Boolean = true
) extends NetLayer:

  override def events: ConnectionEventLog = eventsLog

  private val logger = NebflowLogger.forName("nebflow.net")

  /** 每策略一个回退状态机（复用 [[DirectProxyFallback]]——同一语义零新实现）。 */
  private val fallbacks = new ConcurrentHashMap[String, DirectProxyFallback]()

  private def fallbackFor(policy: StreamPolicy): DirectProxyFallback =
    fallbacks.computeIfAbsent(
      policy.name,
      _ =>
        val fbCfg = primaryFallback(policy).getOrElse(Fallback())
        new DirectProxyFallback(
          channel = policy.name,
          thresholdFn = () => fbCfg.threshold,
          cooldownMsFn = () => fbCfg.cooldown.toMillis,
          enabledFn = () => proxyFallbackEnabled,
          clockMs = clockMs
        )
    )

  private def primaryFallback(policy: StreamPolicy): Option[Fallback] = policy.legs.headOption.flatMap {
    case Leg(_, _, Route.Auto(fb), _, _) => fb
    case _                               => None
  }

  /**
   * 备腿候选 = 除主腿外按声明序的 **ProxyOnly** 腿（须解析到代理才算可用）。
   * `Route.Direct` 的腿不构成备腿目标——直连语义没有「切换」意义（永不走代理、
   * 也不在直连腿之间翻飞），回退状态对全 Direct 策略是空转。
   */
  private def selectBackup(policy: StreamPolicy): Option[(Leg, Option[ProxyEndpoint])] =
    policy.legs.drop(1).iterator.flatMap { leg =>
      leg.route match
        case Route.ProxyOnly => resolver.resolve.map(addr => (leg, Some(addr)))
        case _               => None // Direct/Auto 备腿不参与回退切换
    }.nextOption()

  override def stream(policy: StreamPolicy): Resource[IO, NetStream] =
    Resource.eval {
      val fb = fallbackFor(policy)
      val selected: (Leg, Option[ProxyEndpoint]) =
        if !fb.isFallbackActive then (policy.legs.head, None) // 主腿健康：解析器零咨询
        else selectBackup(policy).getOrElse((policy.legs.head, None)) // 无可用备腿 ⇒ 留主腿
      IO {
        selected._2.foreach { proxy =>
          // 每次走备腿打一行（作者令：conn-event … detail=via-proxy）。
          eventsLog.logEvent(
            ConnectionEvent(
              policy.name, "out", proxy.host, "-", -1, "retry", "proxy-failover", "via-proxy", -1L, -1L
            )
          )
        }
        StreamPlan(policy, fb, selected._1, selected._2, logger)
      }
    }

  /** [[NetStream]] 的种子实现：持腿选择结果 + 策略的回退状态机引用。 */
  private final case class StreamPlan(
    policy: StreamPolicy,
    fb: DirectProxyFallback,
    leg: Leg,
    viaProxy: Option[ProxyEndpoint],
    logger: NebflowLogger
  ) extends NetStream:

    def recordSuccess(): IO[Unit] = IO {
      // 直连腿成功才清零（备腿成功不迁移状态：冷却到期自然回直连）。
      if viaProxy.isEmpty && fb.recordSuccess() then
        logger.info(s"[net-layer] channel=${policy.name} restored direct connect")
    }

    def recordFailure(err: Throwable): IO[Unit] = IO {
      // 只统计主腿（直连）的连接类失败；备腿失败交业务腿既有退避（层不改状态）。
      if viaProxy.isEmpty then
        // proxyAvailable 在选腿时才核实（成功路径零解析器咨询）；这里只看「总闸开」。
        fb.recordFailure(err, proxyAvailable = proxyFallbackEnabled) match
          case Some(ev) =>
            logger.warn(
              s"[net-layer] channel=${ev.channel} switched to proxy backup after ${ev.streak} consecutive " +
                s"connect failures (reason=${ev.reason}, cooldownSec=${ev.cooldownSec})"
            )
          case None => ()
    }

end DefaultNetLayer
