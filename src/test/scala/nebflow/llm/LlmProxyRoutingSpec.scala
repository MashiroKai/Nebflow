package nebflow.llm

import munit.FunSuite
import nebflow.shared.*

import java.net.{Proxy, ProxySelector, URI}

/** direct-connect 批（2026-11-19）: [[LlmProxyRouting]] 的 host 路由与开关语义。 */
class LlmProxyRoutingSpec extends FunSuite:

  private def cfg(baseUrls: String*): NebflowServiceConfig =
    NebflowServiceConfig(
      llm = ServiceLlmConfig(
        providers = baseUrls.zipWithIndex.map { case (u, i) =>
          s"p$i" -> ProviderConfig(u, "secret:config-x", LlmProtocol.OpenAI)
        }.toMap
      )
    )

  test("hostOf: parses host, tolerates trailing slash/path and rejects junk") {
    assertEquals(LlmProxyRouting.hostOf("https://api.commandcode.ai/provider/v1/"), Some("api.commandcode.ai"))
    assertEquals(LlmProxyRouting.hostOf("https://sub.lrical.com/"), Some("sub.lrical.com"))
    assertEquals(LlmProxyRouting.hostOf("https://Open.BigModel.CN/api/anthropic/"), Some("open.bigmodel.cn"))
    assertEquals(LlmProxyRouting.hostOf(""), None)
    assertEquals(LlmProxyRouting.hostOf("not a url"), None)
  }

  test("directHosts: dedupes and lowercases provider hosts") {
    assertEquals(
      LlmProxyRouting.directHosts(
        List("https://sub.lrical.com/v1/", "https://sub.lrical.com/", "https://Open.BigModel.CN/api/")
      ),
      Set("sub.lrical.com", "open.bigmodel.cn")
    )
  }

  test("selector: direct host -> NO_PROXY; other host -> fallback") {
    val fallback = new ProxySelector:
      override def select(uri: URI): java.util.List[Proxy] =
        java.util.List.of(new Proxy(Proxy.Type.HTTP, new java.net.InetSocketAddress("127.0.0.1", 7890)))
      override def connectFailed(uri: URI, sa: java.net.SocketAddress, ioe: java.io.IOException): Unit = ()
    val sel = new LlmProxyRouting.HostDirectProxySelector(Set("api.commandcode.ai"), fallback)

    assertEquals(sel.select(URI.create("https://api.commandcode.ai/provider/v1/")), java.util.List.of(Proxy.NO_PROXY))
    assertEquals(sel.select(URI.create("https://API.CommandCode.AI/x")), java.util.List.of(Proxy.NO_PROXY))
    val other = sel.select(URI.create("https://example.com/"))
    assertEquals(other.size, 1)
    assert(other.get(0).`type`() == Proxy.Type.HTTP, "non-direct host must fall through to the proxy")
  }

  test("selector: self/null fallback degrades to direct without recursion") {
    val sel = new LlmProxyRouting.HostDirectProxySelector(Set("a.example"), null)
    assertEquals(sel.select(URI.create("https://b.example/")), java.util.List.of(Proxy.NO_PROXY))
  }

  test("fromConfig: disabled switch -> None (zero behavior change)") {
    assertEquals(LlmProxyRouting.fromConfig(cfg("https://api.commandcode.ai/v1/"), enabled = false), None)
  }

  test("fromConfig: no providers -> None") {
    assertEquals(LlmProxyRouting.fromConfig(cfg(), enabled = true), None)
  }

  test("fromConfig: enabled with providers -> direct set == configured provider hosts") {
    val sel = LlmProxyRouting.fromConfig(
      cfg("https://api.commandcode.ai/provider/v1/", "https://open.bigmodel.cn/api/anthropic/"),
      enabled = true
    )
    assert(sel.isDefined)
    val h = sel.get.asInstanceOf[LlmProxyRouting.HostDirectProxySelector]
    assertEquals(h.direct, Set("api.commandcode.ai", "open.bigmodel.cn"))
    assertEquals(h.select(URI.create("https://api.commandcode.ai/")), java.util.List.of(Proxy.NO_PROXY))
  }

  test("Defaults.LlmDirectConnect default is true (direct is the new default)") {
    assert(Defaults.LlmDirectConnect)
    assert(Defaults.LlmProxyFallback)
    assert(Defaults.NeblinkDirectConnect)
    assert(Defaults.NeblinkProxyFallback)
  }

  test("selector: fallbackActive switches configured direct host to system proxy and back") {
    val fallback = new ProxySelector:
      override def select(uri: URI): java.util.List[Proxy] =
        java.util.List.of(new Proxy(Proxy.Type.HTTP, new java.net.InetSocketAddress("127.0.0.1", 7897)))
      override def connectFailed(uri: URI, sa: java.net.SocketAddress, ioe: java.io.IOException): Unit = ()
    var active = false
    val sel = new LlmProxyRouting.HostDirectProxySelector(Set("sub.lrical.com"), fallback, () => active)

    assertEquals(sel.select(URI.create("https://sub.lrical.com/chat/completions")), java.util.List.of(Proxy.NO_PROXY))
    active = true
    val routed = sel.select(URI.create("https://sub.lrical.com/chat/completions"))
    assertEquals(routed.size, 1)
    assertEquals(routed.get(0).`type`(), Proxy.Type.HTTP)
    active = false
    assertEquals(sel.select(URI.create("https://sub.lrical.com/chat/completions")), java.util.List.of(Proxy.NO_PROXY))
  }

  test(
    "DirectProxyFallback: activates on consecutive connect timeouts/unreachable when proxy exists, resets on success or cooldown"
  ) {
    var now = 1000L
    var enabled = true
    val fb = new DirectProxyFallback(
      channel = "test-llm",
      thresholdFn = () => 2,
      cooldownMsFn = () => 60000L,
      enabledFn = () => enabled,
      clockMs = () => now
    )

    assert(!fb.isFallbackActive)
    // Non-connect error does not advance streak
    assertEquals(fb.recordFailure(new IllegalStateException("bad response"), proxyAvailable = true), None)
    assertEquals(fb.currentFailureStreak, 0)

    // 1st connect timeout -> below threshold
    val tmo = new java.net.http.HttpConnectTimeoutException("HTTP connect timed out")
    assertEquals(fb.recordFailure(tmo, proxyAvailable = true), None)
    assert(!fb.isFallbackActive)

    // 2nd connect failure without available proxy -> stays direct
    val unreach = new java.net.SocketException("Network is unreachable")
    assertEquals(fb.recordFailure(unreach, proxyAvailable = false), None)
    assert(!fb.isFallbackActive)

    // 3rd connect failure with proxy available -> activates fallback
    val activated = fb.recordFailure(tmo, proxyAvailable = true)
    assert(activated.isDefined)
    assertEquals(activated.get.channel, "test-llm")
    assertEquals(activated.get.reason, "HttpConnectTimeoutException")
    assert(fb.isFallbackActive)

    // Cooldown expiry restores direct probing
    now += 60001L
    assert(!fb.isFallbackActive)

    // Re-activate and test explicit success reset & disable switch
    fb.recordFailure(tmo, proxyAvailable = true)
    assert(fb.isFallbackActive)
    enabled = false
    assert(!fb.isFallbackActive)
    enabled = true
    assert(fb.recordSuccess())
    assert(!fb.isFallbackActive)
    assertEquals(fb.currentFailureStreak, 0)
  }

  test(
    "OutboundHttpClients.directOrFallbackProxySelector: default direct, switches on explicit flag or consecutive connect failures"
  ) {
    val prevDefault = ProxySelector.getDefault
    val prevProp = sys.props.get("nebflow.neblink.directConnect")
    val fakeProxy = new ProxySelector:
      override def select(uri: URI): java.util.List[Proxy] =
        java.util.List.of(new Proxy(Proxy.Type.HTTP, new java.net.InetSocketAddress("127.0.0.1", 7897)))
      override def connectFailed(uri: URI, sa: java.net.SocketAddress, ioe: java.io.IOException): Unit = ()
    try
      ProxySelector.setDefault(fakeProxy)
      nebflow.neblink.core.OutboundHttpClients.recordDirectConnectSuccess()
      sys.props.remove("nebflow.neblink.directConnect")

      val target = URI.create("https://link.mystand.space/ws")
      val sel = nebflow.neblink.core.OutboundHttpClients.directOrFallbackProxySelector
      assertEquals(sel.select(target), java.util.List.of(Proxy.NO_PROXY))

      // Explicit switch to system proxy
      sys.props("nebflow.neblink.directConnect") = "false"
      assertEquals(sel.select(target).get(0).`type`(), Proxy.Type.HTTP)
      sys.props.remove("nebflow.neblink.directConnect")
      assertEquals(sel.select(target), java.util.List.of(Proxy.NO_PROXY))

      // Consecutive connect timeouts trigger fallback
      val tmo = new java.net.http.HttpConnectTimeoutException("connect timed out")
      nebflow.neblink.core.OutboundHttpClients.recordDirectConnectFailure(Some(target), tmo)
      assertEquals(sel.select(target), java.util.List.of(Proxy.NO_PROXY))
      val ev = nebflow.neblink.core.OutboundHttpClients.recordDirectConnectFailure(Some(target), tmo)
      assert(ev.isDefined)
      assertEquals(sel.select(target).get(0).`type`(), Proxy.Type.HTTP)

      // Success restores direct
      assert(nebflow.neblink.core.OutboundHttpClients.recordDirectConnectSuccess())
      assertEquals(sel.select(target), java.util.List.of(Proxy.NO_PROXY))
    finally
      nebflow.neblink.core.OutboundHttpClients.recordDirectConnectSuccess()
      prevProp match
        case Some(v) => sys.props("nebflow.neblink.directConnect") = v
        case None => sys.props.remove("nebflow.neblink.directConnect")
      ProxySelector.setDefault(prevDefault)
  }
end LlmProxyRoutingSpec
