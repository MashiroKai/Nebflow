package nebflow.net

import cats.effect.IO
import munit.CatsEffectSuite
import nebflow.shared.ConnectionEventLog

import java.util.concurrent.atomic.{AtomicInteger, AtomicLong}
import scala.concurrent.duration.*

/** 可控桩代理解析器：记录调用次数（「直连成功时绝不碰代理」的观测面）。 */
private[net] final class StubResolver(var answer: Option[ProxyEndpoint]) extends ProxyResolver:
  val invocations = new AtomicInteger(0)
  def resolve: Option[ProxyEndpoint] =
    invocations.incrementAndGet()
    answer

/**
 * 备腿种子（第 2 阶段条目 2，作者裁定 2026-12-01）的钉子——本地桩红→绿：
 *   ① 直连连续失败 2 次 ⇒ 下一拍拨号走代理备腿（经代理建连）；
 *   ② 直连成功（健康）时**绝不碰代理解析**（invocations == 0）；
 *   ③ 冷却到期 ⇒ 自动回直连（下一次拨号仍先直连）；
 *   ④ `Route.Direct` 的腿**永不走代理**（禁代理语义按腿声明，一刀切不存在）；
 *   ⑤ 每次走备腿打 `conn-event … event=retry reason=proxy-failover detail=via-proxy`；
 *   ⑥ 总闸关闭 ⇒ 整体回直连（解析器永不咨询、备腿永不激活）。
 * 代理解析链优先级（显式配置 → 环境变量 → 注册表）单独一组钉在 ProxyResolverSpec。
 */
class NetLayerSpec extends CatsEffectSuite:

  private val T0 = 1_000_000L
  private val clock = new AtomicLong(T0)
  private val proxyAddr = ProxyEndpoint("127.0.0.1", 7897)

  private def newEvents: (java.util.List[String], ConnectionEventLog) =
    val lines = new java.util.concurrent.CopyOnWriteArrayList[String]()
    val log = new ConnectionEventLog(() => clock.get, line => { lines.add(line); () })
    (lines, log)

  private def directProxyPolicy: StreamPolicy =
    StreamPolicy(
      "relay",
      List(
        Leg("direct", LegKind.Ws, route = Route.Auto()),
        Leg("proxy", LegKind.Ws, route = Route.ProxyOnly)
      )
    )

  private def directOnlyPolicy: StreamPolicy =
    StreamPolicy(
      "p2p",
      List(
        Leg("direct", LegKind.Ws, route = Route.Direct),
        Leg("backup", LegKind.Ws, route = Route.Direct)
      )
    )

  /** 拿一次拨号计划（种子版 release 为 no-op，allocated 后丢弃 release）。 */
  private def planOf(layer: NetLayer, policy: StreamPolicy): IO[NetStream] =
    layer.stream(policy).allocated.map(_._1)

  // ===== ① 直连连败 → 备腿 =====

  test("直连连续失败 2 次 ⇒ 下一拍走代理备腿（plan 携带已解析代理地址）") {
    val (lines, events) = newEvents
    val resolver = StubResolver(Some(proxyAddr))
    val layer = DefaultNetLayer(resolver, events, () => clock.get)
    val p = directProxyPolicy
    (for
      s1 <- planOf(layer, p)
      _ <- s1.recordFailure(new java.net.ConnectException("black-hole"))
      s2 <- planOf(layer, p) // 第 1 次失败未达 threshold ⇒ 仍直连
      _ <- IO(assertEquals(s2.viaProxy, None, "threshold 未到 ⇒ 直连"))
      _ <- s2.recordFailure(new java.net.ConnectException("black-hole"))
      s3 <- planOf(layer, p) // 第 2 次 ⇒ 切备腿
      _ <- IO(assertEquals(s3.leg.name, "proxy", "连败 2 次 ⇒ 备腿"))
      _ <- IO(assertEquals(s3.viaProxy, Some(proxyAddr), "备腿携带已解析代理地址"))
      _ <- IO(assertEquals(resolver.invocations.get, 1, "解析器只在备腿选择时被咨询 1 次"))
      _ <- IO {
        val text = String.join("\n", lines)
        assert(text.contains("event=retry reason=proxy-failover detail=via-proxy"), s"缺 via-proxy 行：$text")
        assert(text.contains("layer=relay"), s"缺 layer=relay：$text")
      }
    yield ())
  }

  // ===== ② 直连健康 ⇒ 绝不碰代理 =====

  test("直连成功/健康时绝不碰代理（解析器调用数恒 0；直连成功清零连败）") {
    val (_, events) = newEvents
    val resolver = StubResolver(Some(proxyAddr))
    val layer = DefaultNetLayer(resolver, events, () => clock.get)
    val p = directProxyPolicy
    (for
      s1 <- planOf(layer, p)
      _ <- s1.recordFailure(new java.net.ConnectException("one flake"))
      s2 <- planOf(layer, p)
      _ <- s2.recordSuccess() // 直连成功 ⇒ 连败清零、退出回退态
      _ <- planOf(layer, p)
      _ <- planOf(layer, p)
      _ <- planOf(layer, p)
      _ <- IO(assertEquals(resolver.invocations.get, 0, "直连健康 ⇒ 解析器零调用"))
      _ <- planOf(layer, p)
      _ <- IO(assertEquals(resolver.invocations.get, 0, "多次拨号依旧零调用"))
    yield ())
  }

  // ===== ③ 冷却到期 ⇒ 回直连 =====

  test("备腿激活后冷却到期 ⇒ 自动回直连（下一次拨号仍先直连）") {
    val (lines, events) = newEvents
    val resolver = StubResolver(Some(proxyAddr))
    val layer = DefaultNetLayer(resolver, events, () => clock.get)
    val p = directProxyPolicy
    (for
      s1 <- planOf(layer, p)
      _ <- s1.recordFailure(new java.net.ConnectException("x"))
      _ <- planOf(layer, p).flatMap(s => s.recordFailure(new java.net.SocketTimeoutException("connect timed out")))
      viaProxy <- planOf(layer, p)
      _ <- IO(assert(viaProxy.viaProxy.isDefined, "备腿在场"))
      _ <- IO(clock.set(T0 + 301_000L)) // 推进 301s > cooldown 300s
      back <- planOf(layer, p)
      _ <- IO(assertEquals(back.leg.name, "direct", "冷却到期 ⇒ 回直连"))
      _ <- IO(assertEquals(back.viaProxy, None, "回直连 ⇒ 无代理地址"))
    yield ())
  }

  // ===== ④ Route.Direct 永不走代理 =====

  test("Route.Direct 的腿永不走代理（备腿激活 + 代理在场也只回直连腿）") {
    val (_, events) = newEvents
    val resolver = StubResolver(Some(proxyAddr))
    val layer = DefaultNetLayer(resolver, events, () => clock.get)
    val p = directOnlyPolicy // 两条腿都是 Route.Direct（P2P/LAN 语义）
    (for
      s1 <- planOf(layer, p)
      _ <- s1.recordFailure(new java.net.ConnectException("x"))
      _ <- planOf(layer, p).flatMap(s => s.recordFailure(new java.net.ConnectException("x")))
      s3 <- planOf(layer, p) // 若按「连败切备腿」一刀切，这里会被错切到代理
      _ <- IO(assertEquals(s3.leg.name, "direct", "Direct 腿永不切走"))
      _ <- IO(assertEquals(s3.viaProxy, None, "Direct 腿永不带代理"))
    yield ())
  }

  // ===== ⑥ 总闸关闭 =====

  test("总闸关闭（enabled=false）⇒ 解析器永不咨询、备腿永不激活") {
    val (_, events) = newEvents
    val resolver = StubResolver(Some(proxyAddr))
    val layer = DefaultNetLayer(resolver, events, () => clock.get, proxyFallbackEnabled = false)
    val p = directProxyPolicy
    (for
      s1 <- planOf(layer, p)
      _ <- s1.recordFailure(new java.net.ConnectException("x"))
      _ <- planOf(layer, p).flatMap(s => s.recordFailure(new java.net.ConnectException("x")))
      _ <- planOf(layer, p)
      _ <- planOf(layer, p)
      _ <- IO(assertEquals(resolver.invocations.get, 0, "总闸关 ⇒ 解析器零调用"))
      s <- planOf(layer, p)
      _ <- IO(assertEquals(s.leg.name, "direct", "总闸关 ⇒ 恒直连"))
    yield ())
  }

  // ===== 策略类型守卫 =====

  test("StreamPolicy 守卫：主腿不得是 ProxyOnly（ProxyOnly 只做备腿）；空腿表拒绝") {
    val _ = intercept[IllegalArgumentException](
      StreamPolicy("bad", List(Leg("only", LegKind.Ws, route = Route.ProxyOnly)))
    )
    val _ = intercept[IllegalArgumentException](StreamPolicy("empty", Nil))
  }

end NetLayerSpec
