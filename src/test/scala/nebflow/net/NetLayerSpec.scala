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
    val log = new ConnectionEventLog(
      () => clock.get,
      line =>
        lines.add(line); ()
    )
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

  // ===== ⑦ 未配置对照（neblink-client-tuning，2026-12-01）：与今天行为一致 =====

  test("未配置对照：解析器无代理 ⇒ 直连连败后仍恒直连（今天行为：备腿缺席，不切换、不卡死）") {
    val (_, events) = newEvents
    val resolver = StubResolver(None)
    val layer = DefaultNetLayer(resolver, events, () => clock.get)
    val p = directProxyPolicy
    (for
      s1 <- planOf(layer, p)
      _ <- s1.recordFailure(new java.net.ConnectException("x"))
      s2 <- planOf(layer, p)
      _ <- IO(assertEquals(s2.viaProxy, None, "阈值未到 ⇒ 直连（与今天一致）"))
      _ <- s2.recordFailure(new java.net.SocketTimeoutException("connect timed out"))
      s3 <- planOf(layer, p) // 阈值触达 ⇒ 咨询解析器，但无代理可解析
      s4 <- planOf(layer, p)
      _ <- IO {
        assertEquals(s3.leg.name, "direct", "未配置 ⇒ 阈值触达也回主腿（备腿缺席）")
        assertEquals(s3.viaProxy, None, "未配置 ⇒ 绝无代理地址")
        assertEquals(s4.leg.name, "direct", "未配置 ⇒ 连败再多也恒直连（不卡死、不空翻）")
        assertEquals(s4.viaProxy, None)
        assertEquals(
          resolver.invocations.get,
          2,
          "解析器只在回退态的选备腿拍被咨询（s3、s4 两拍；健康拍零咨询语义不变）"
        )
      }
    yield ())
  }

  // ===== ⑧ 配置不可达优雅回落（neblink-client-tuning，2026-12-01） =====

  test("配置不可达（192.0.2.1 不可路由）：切备腿后代理腿失败不迁移状态、不延长冷却；冷却到期优雅回直连") {
    val (_, events) = newEvents
    val resolver = StubResolver(Some(ProxyEndpoint("192.0.2.1", 9))) // 不可路由地址（对照纪律）
    val layer = DefaultNetLayer(resolver, events, () => clock.get)
    val p = directProxyPolicy
    // 套件级 clock 归零（run2 教训：前置测试把 clock 推到 T0+301s ⇒ 冷却起算点漂移，
    // 本测试自身翻红——测试缺陷，非产品缺陷）。
    (IO(clock.set(T0)) *> (for
      s1 <- planOf(layer, p)
      _ <- s1.recordFailure(new java.net.ConnectException("direct down"))
      _ <- planOf(layer, p).flatMap(s => s.recordFailure(new java.net.ConnectException("direct down 2")))
      via <- planOf(layer, p)
      _ <- IO(assert(via.viaProxy.isDefined, "连败 2 次 ⇒ 备腿计划在场（192.0.2.1 不可路由地址）"))
      // 代理腿失败回执：层不迁移状态（若此处误把代理失败计成直连连败/延长冷却，
      // 下方「冷却到期回直连」断言即翻红 —— 优雅回落的机械钉）
      _ <- via.recordFailure(new java.net.ConnectException("proxy unreachable"))
      stillVia <- planOf(layer, p)
      _ <- IO(assert(stillVia.viaProxy.isDefined, "冷却内仍给备腿计划（业务梯继续重试，不卡死）"))
      _ <- IO(clock.set(T0 + 301_000L)) // 冷却 300s 过期（未被代理腿失败延长）
      back <- planOf(layer, p)
      _ <- IO {
        assertEquals(back.leg.name, "direct", "冷却到期 ⇒ 回直连（代理不可达也优雅回落，不卡死）")
        assertEquals(back.viaProxy, None, "回直连 ⇒ 无代理地址")
      }
    yield ()))
  }

  // ===== ⑨ 其它提供方腿始终直连、不受显式代理影响（neblink-client-tuning，2026-12-01） =====

  test("显式代理只进 NebLink 层内：JVM 全局默认 ProxySelector 不被改写、provider 形状 URI 仍恒 DIRECT") {
    import scala.jdk.CollectionConverters.*
    val before = java.net.ProxySelector.getDefault()
    val (_, events) = newEvents
    val resolver = StubResolver(Some(ProxyEndpoint("127.0.0.1", 7897)))
    val layer = DefaultNetLayer(resolver, events, () => clock.get)
    val p = directProxyPolicy
    val providerUri = java.net.URI.create("https://api.openai.com/v1/models") // provider 形状（LLM 腿）
    IO(clock.set(T0)) *> (for
      s1 <- planOf(layer, p)
      _ <- s1.recordFailure(new java.net.ConnectException("x"))
      _ <- planOf(layer, p).flatMap(s => s.recordFailure(new java.net.ConnectException("x")))
      via <- planOf(layer, p)
      _ <- IO(assert(via.viaProxy.isDefined, "判别力前提：NebLink 腿已切备腿"))
      after = java.net.ProxySelector.getDefault()
      _ <- IO(
        assertEquals(
          after,
          before,
          "层内切备腿绝不改写 JVM 全局默认选择器（provider 腿经它取路，必须零感知）"
        )
      )
      routes = Option(java.net.ProxySelector.getDefault())
        .map(sel => sel.select(providerUri))
        .getOrElse(java.util.List.of[java.net.Proxy]())
      _ <- IO(
        assert(
          routes.asScala.forall(_.`type`() == java.net.Proxy.Type.DIRECT),
          s"provider 形状 URI 在默认选择器下必须恒 DIRECT，实测 $routes"
        )
      )
      directLeg <- planOf(layer, directOnlyPolicy) // provider/P2P 形状：全 Route.Direct 腿表
      _ <- IO {
        assertEquals(directLeg.leg.name, "direct", "Route.Direct 腿永不切走（既有 ④ 断言在本判别态复验）")
        assertEquals(directLeg.viaProxy, None, "Route.Direct 腿永不带代理地址")
      }
    yield ())
  }

  // ===== ⑩ 观测收口（阶段 0b，2026-12-02）：回退状态机转移 ⇒ 结构化 conn-event =====
  //
  // 设计稿 §4.3「回退状态机切换事件（现只在 WARN 日志）」：切换（down/proxy-failover）、
  // 恢复（up/direct-restored：直连在回退态内成功、冷却到期两条路）与「回退态在册但
  // 代理解析缺席」（retry/proxy-failover detail=no-proxy-resolved）三类事件；选腿与
  // 代理解析行为零变更（事件是纯增量）。

  test("观测(0b)：连败切备腿 ⇒ conn-event down/proxy-failover（streak/cooldown/backoffMs 随行）") {
    val (lines, events) = newEvents
    val resolver = StubResolver(Some(proxyAddr))
    val layer = DefaultNetLayer(resolver, events, () => clock.get)
    val p = directProxyPolicy
    (IO(clock.set(T0)) *> (for
      s1 <- planOf(layer, p)
      _ <- s1.recordFailure(new java.net.ConnectException("black-hole"))
      _ <- planOf(layer, p).flatMap(s => s.recordFailure(new java.net.ConnectException("black-hole")))
      _ <- IO {
        val text = String.join("\n", lines)
        assert(text.contains("event=down reason=proxy-failover"), s"缺切换转移行：$text")
        assert(text.contains("streak=2"), s"切换行应带连败数：$text")
        assert(text.contains("reason=ConnectException"), s"切换行应带回退原因（根因类名）：$text")
        assert(text.contains("cooldownSec=300"), s"切换行应带冷却秒：$text")
        assert(text.contains("backoffMs=300000"), s"切换行 backoffMs = 冷却窗：$text")
      }
    yield ()))
  }

  test("观测(0b)：冷却到期自动回直连 ⇒ conn-event up/direct-restored（cooldown-elapsed）") {
    val (lines, events) = newEvents
    val resolver = StubResolver(Some(proxyAddr))
    val layer = DefaultNetLayer(resolver, events, () => clock.get)
    val p = directProxyPolicy
    (IO(clock.set(T0)) *> (for
      s1 <- planOf(layer, p)
      _ <- s1.recordFailure(new java.net.ConnectException("x"))
      _ <- planOf(layer, p).flatMap(s => s.recordFailure(new java.net.ConnectException("y")))
      _ <- planOf(layer, p) // 备腿拍（via-proxy 行）
      _ <- IO(clock.set(T0 + 301_000L))
      _ <- planOf(layer, p) // 冷却到期 ⇒ 回直连 + 恢复转移行
      _ <- IO {
        val text = String.join("\n", lines)
        assert(
          text.contains("event=up reason=direct-restored detail=cooldown-elapsed"),
          s"缺冷却到期恢复行：$text"
        )
      }
    yield ()))
  }

  test("观测(0b)：直连在回退态内成功 ⇒ conn-event up/direct-restored（direct-success）") {
    val (lines, events) = newEvents
    val resolver = StubResolver(None) // 备腿解析缺席 ⇒ 回退态内主腿继续拨（生产未配置形态）
    val layer = DefaultNetLayer(resolver, events, () => clock.get)
    val p = directProxyPolicy
    (IO(clock.set(T0)) *> (for
      s1 <- planOf(layer, p)
      _ <- s1.recordFailure(new java.net.ConnectException("x"))
      _ <- planOf(layer, p).flatMap(s => s.recordFailure(new java.net.ConnectException("y")))
      s3 <- planOf(layer, p)
      _ <- IO(assertEquals(s3.viaProxy, None, "无备腿可解析 ⇒ 仍直连（既有 ⑦ 语义）"))
      _ <- s3.recordSuccess() // 直连在回退态内成功 ⇒ 恢复转移行
      _ <- IO {
        val text = String.join("\n", lines)
        assert(
          text.contains("event=up reason=direct-restored detail=direct-success"),
          s"缺直连成功恢复行：$text"
        )
      }
    yield ()))
  }

  test("观测(0b)：回退态在册但代理解析缺席 ⇒ retry/proxy-failover detail=no-proxy-resolved（选腿结果不变）") {
    val (lines, events) = newEvents
    val resolver = StubResolver(None)
    val layer = DefaultNetLayer(resolver, events, () => clock.get)
    val p = directProxyPolicy
    (IO(clock.set(T0)) *> (for
      s1 <- planOf(layer, p)
      _ <- s1.recordFailure(new java.net.ConnectException("x"))
      _ <- planOf(layer, p).flatMap(s => s.recordFailure(new java.net.ConnectException("y")))
      s3 <- planOf(layer, p)
      _ <- IO {
        assertEquals(s3.leg.name, "direct", "解析缺席 ⇒ 留主腿（行为不变）")
        assertEquals(s3.viaProxy, None, "解析缺席 ⇒ 无代理地址（行为不变）")
        val text = String.join("\n", lines)
        assert(
          text.contains("event=retry reason=proxy-failover detail=no-proxy-resolved"),
          s"缺「想切备腿但无代理」观测行：$text"
        )
      }
    yield ()))
  }

  test("观测(0b)：directOnly 裸层事件面接唯一宿主（no-op sink 退役，真实 sink 可出）") {
    // 阶段 0b：directOnly 的 no-op sink 换成 ConnectionEventLog 单例（默认订阅者 =
    // nebflow.conn 结构化日志）——同一宿主 ⇒ 恒直连裸层下事件面仍能出、诊断查询可见。
    assert(NetLayer.directOnly.events eq ConnectionEventLog.current, "directOnly.events 必须是唯一宿主单例")
  }

  test("观测(0b)：诊断查询 legFacts——每策略一行（腿表/最近选腿/回退态/连败数/解析结果）") {
    val (_, events) = newEvents
    val resolver = StubResolver(Some(proxyAddr))
    val layer = DefaultNetLayer(resolver, events, () => clock.get)
    val p = directProxyPolicy
    (IO(clock.set(T0)) *> (for
      _ <- planOf(layer, p) // 首拨登记策略腿表 + 最近选腿读数
      s1 <- planOf(layer, p)
      _ <- s1.recordFailure(new java.net.ConnectException("x"))
      facts0 = layer.legFacts
      _ <- IO {
        assert(facts0.exists(_.policy == "relay"), s"拨过的 relay 策略必须在册: ${facts0.map(_.policy)}")
        val f0 = facts0.find(_.policy == "relay").get
        assertEquals(f0.legs, "direct(auto),proxy(proxy)", "装配腿表按声明序")
        assertEquals(f0.currentLeg, "direct")
        assertEquals(f0.viaProxy, "-")
        assertEquals(f0.fallback, "idle", "未达阈值 ⇒ 回退态 idle")
        assertEquals(f0.streak, 1)
      }
      _ <- planOf(layer, p).flatMap(s => s.recordFailure(new java.net.ConnectException("y")))
      _ <- planOf(layer, p) // 备腿拍（选腿=proxy）
      facts = layer.legFacts
      _ <- IO {
        val f = facts.find(_.policy == "relay").get
        assertEquals(f.currentLeg, "proxy", "最近选腿=备腿（选了哪条腿可观测）")
        assertEquals(f.viaProxy, s"${proxyAddr.host}:${proxyAddr.port}", "代理解析结果可观测")
        assertEquals(f.fallback, "active", "回退态在册")
        assertEquals(f.streak, 2)
      }
    yield ()))
  }

end NetLayerSpec
