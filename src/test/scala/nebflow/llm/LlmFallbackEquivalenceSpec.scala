package nebflow.llm

import cats.effect.IO
import munit.CatsEffectSuite
import nebflow.net.{
  DefaultNetLayer,
  Fallback,
  Leg,
  LegKind,
  NetLayerDiagnostics,
  ProxyEndpoint,
  ProxyResolver,
  Route,
  StreamPolicy
}
import nebflow.shared.{ConnectionEvent, ConnectionEventLog, DirectProxyFallback}

import java.net.{ConnectException, InetSocketAddress, Proxy, ProxySelector, SocketAddress, URI}
import java.util.List as JList
import java.util.concurrent.atomic.AtomicLong

import scala.concurrent.duration.*

/**
 * 阶段 4 裁定收口：两份平行回退状态机对照与观测词汇统一验证。
 *
 * 1. 当代理可用时，`DefaultNetLayer`（`nebflow/net`）与 `LlmInterface.llmProxyFallback`
 *    （`nebflow/llm`）底层共用 `DirectProxyFallback`，同事件序列下的状态转移（连败计数、
 *    激活阈值、冷却到期闩、成功清零）完全等价；
 * 2. 当代理不可用时（`proxyAvailable == false`），`LlmInterface` 在 `recordFailure` 时
 *    即以 `LlmProxyRouting.hasFallbackProxy` 门控（不激活 `isFallbackActive`），而
 *    `DefaultNetLayer` 在 `stream` 选腿时才咨询 `ProxyResolver`（激活态但留主腿并打
 *    `no-proxy-resolved`）——因此保留两套实例、仅统一 0b 观测词汇与 `consumeCooldownExpiry` 闩；
 * 3. 验证 `LlmInterface.recordLlmConnectFailure` / `recordLlmConnectSuccess` 与 0b 词汇一致
 *    （`down/proxy-failover`、`up/direct-restored`）。
 */
class LlmFallbackEquivalenceSpec extends CatsEffectSuite:

  private val fakeProxySelector: ProxySelector = new ProxySelector:
    override def select(uri: URI): JList[Proxy] =
      JList.of(new Proxy(Proxy.Type.HTTP, new InetSocketAddress("127.0.0.1", 7890)))
    override def connectFailed(uri: URI, sa: SocketAddress, ioe: java.io.IOException): Unit = ()

  test("same event sequence equivalence when proxy is available: fail*2 -> active -> cooldown -> restored") {
    val now = new AtomicLong(1000L)
    val layerLog = new ConnectionEventLog(() => now.get(), _ => ())
    val layer = DefaultNetLayer(
      resolver = new ProxyResolver:
        def resolve: Option[ProxyEndpoint] = Some(ProxyEndpoint("127.0.0.1", 7890))
      ,
      eventsLog = layerLog,
      clockMs = () => now.get(),
      proxyFallbackEnabled = true
    )
    val policy = StreamPolicy(
      name = "equiv-ch",
      legs = List(
        Leg("direct", LegKind.Ws, Route.Auto(Some(Fallback(threshold = 2, cooldown = 10.seconds)))),
        Leg("proxy", LegKind.Ws, Route.ProxyOnly)
      )
    )
    val llmFb = new DirectProxyFallback(
      channel = "llm",
      thresholdFn = () => 2,
      cooldownMsFn = () => 10000L,
      enabledFn = () => true,
      clockMs = () => now.get()
    )

    val err = new ConnectException("refused")
    for
      // Fail 1: still direct / inactive
      _ <- layer.stream(policy).use(s => s.recordFailure(err))
      _ = llmFb.recordFailure(err, proxyAvailable = true)
      _ <- layer.stream(policy).use { s =>
        IO {
          assertEquals(s.viaProxy, None)
          assertEquals(llmFb.isFallbackActive, false)
        }
      }
      // Fail 2: activates fallback on both
      _ <- layer.stream(policy).use(s => s.recordFailure(err))
      act = llmFb.recordFailure(err, proxyAvailable = true)
      _ = assert(act.isDefined)
      _ <- layer.stream(policy).use { s =>
        IO {
          assert(s.viaProxy.isDefined)
          assertEquals(llmFb.isFallbackActive, true)
        }
      }
      // Advance past cooldown -> both expire and restore direct
      _ = now.addAndGet(15000L)
      _ <- layer.stream(policy).use { s =>
        IO {
          assertEquals(s.viaProxy, None)
          assertEquals(llmFb.isFallbackActive, false)
          assertEquals(llmFb.consumeCooldownExpiry(), true)
        }
      }
    yield ()
  }

  test(
    "divergence when no proxy is available: LlmInterface stays inactive while DefaultNetLayer emits no-proxy-resolved"
  ) {
    val layerLog = new ConnectionEventLog(() => System.currentTimeMillis(), _ => ())
    val layer = DefaultNetLayer(
      resolver = new ProxyResolver:
        def resolve: Option[ProxyEndpoint] = None
      ,
      eventsLog = layerLog,
      proxyFallbackEnabled = true
    )
    val policy = StreamPolicy(
      name = "diverge-ch",
      legs = List(
        Leg("direct", LegKind.Ws, Route.Auto(Some(Fallback(threshold = 2, cooldown = 10.seconds)))),
        Leg("proxy", LegKind.Ws, Route.ProxyOnly)
      )
    )
    val llmFb = new DirectProxyFallback(
      channel = "llm",
      thresholdFn = () => 2,
      cooldownMsFn = () => 10000L,
      enabledFn = () => true
    )
    val err = new ConnectException("refused")
    for
      _ <- layer.stream(policy).use(s => s.recordFailure(err) *> s.recordFailure(err))
      _ = llmFb.recordFailure(err, proxyAvailable = false)
      _ = llmFb.recordFailure(err, proxyAvailable = false)
      _ <- layer.stream(policy).use { s =>
        IO {
          assertEquals(s.viaProxy, None)
          assertEquals(llmFb.isFallbackActive, false)
          assert(layerLog.recentLines(20).exists(NetLayerDiagnostics.isFallbackRow))
        }
      }
    yield ()
  }

  test("LlmInterface emits 0b conn-event vocabulary on proxy-failover and direct-restored") {
    val prevSel = LlmInterface.providerProxySelector
    LlmInterface.llmProxyFallback.recordSuccess()
    LlmInterface.llmProxyFallback.consumeCooldownExpiry()
    LlmInterface.providerProxySelector = Some(
      new LlmProxyRouting.HostDirectProxySelector(
        Set("api.example.com"),
        fakeProxySelector,
        () => LlmInterface.llmProxyFallback.isFallbackActive
      )
    )
    val err = new ConnectException("refused")
    val action = for
      _ <- LlmInterface.recordLlmConnectFailure(err)
      _ <- LlmInterface.recordLlmConnectFailure(err)
      _ <- LlmInterface.recordLlmConnectSuccess()
    yield
      val lines = ConnectionEventLog.current.recentLines(64)
      assert(lines.exists(l => l.contains("layer=llm") && l.contains("reason=proxy-failover")))
      assert(
        lines.exists(l =>
          l.contains("layer=llm") && l.contains("reason=direct-restored") && l.contains("detail=direct-success")
        )
      )
    action.guarantee(IO {
      LlmInterface.llmProxyFallback.recordSuccess()
      LlmInterface.llmProxyFallback.consumeCooldownExpiry()
      LlmInterface.providerProxySelector = prevSel
    })
  }

end LlmFallbackEquivalenceSpec
