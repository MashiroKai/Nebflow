package nebflow.net

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import munit.FunSuite

import java.net.http.{HttpClient, WebSocket}
import java.net.{InetSocketAddress, Proxy, ProxySelector}
import java.net.URI

import scala.concurrent.duration.*

import nebflow.core.plugin.FixtureHttp

/**
 * HTTP/WS 出站构造面（阶段 1 收编批，2026-12-02）的层内钉定：
 *
 *   - 构造语义：`outboundDirect15s` / `outboundSystemProxy10s` 两档的读数
 *     （version / connectTimeout / proxy 面）与改前 `OutboundHttpClients` 逐字一致
 *     （同款断言见 neblink 侧 OutboundTransportPolicySpec 件 3，那边还钉网络层复用）；
 *   - WS 拨号构造面：`wsClientFor` 的代理面翻谱（备腿 Explicit / 直连 Bypass）与
 *     version 透传（presence 的 JDK 缺省偏好保留）；
 *   - `directOnly` 裸层：连败后拨号计划恒直连（旧直连臂生产行为的层内承接）；
 *   - relay 策略装配的属性承接：`nebflow.neblink.directConnect` /
 *     `nebflow.neblink.proxyFallback` 任一 false ⇒ 备腿剔除恒直连（替代已退役
 *     `directOrFallbackProxySelector` 的「explicit flag」用例）。
 *
 * 全部用 introspection 读数与内存对象：零外部网络、零真实拨号。
 */
class HttpFacesSpec extends FunSuite:

  // ── memoized 工厂 ─────────────────────────────────────────────────────────

  test("same policy returns the same instance; different policies never share") {
    val before = HttpFaces.constructedClients
    val d1 = HttpFaces.httpClient(HttpFaces.outboundDirect15s)
    val d2 = HttpFaces.httpClient(HttpFaces.outboundDirect15s)
    val p1 = HttpFaces.httpClient(HttpFaces.outboundSystemProxy10s)
    assert(d1 eq d2, "same policy must return the same instance")
    assert(!(d1 eq p1), "different policies must not share an instance")
    val built = HttpFaces.constructedClients - before
    // 首跑到此（同 JVM 内无前序构造）⇒ 恰 2 次（每 policy 一次）；前序 suite 已
    // 构造过同 policy ⇒ 0。恒 ≤2 = memoized 命中绝不重复构造。
    assert(built <= 2L, s"memoized lookups must construct at most one client per policy, built=$built")
  }

  test("sttpSync is memoized per policy and built on the shared client") {
    val b1 = HttpFaces.sttpSync(HttpPolicy("spec-sttp", 3.seconds, version = None))
    val b2 = HttpFaces.sttpSync(HttpPolicy("spec-sttp", 3.seconds, version = None))
    assert(b1 eq b2, "same policy must return the same backend")
  }

  // ── 两档策略读数（与改前 OutboundHttpClients 逐字一致） ───────────────────

  test("outboundDirect15s: h1 + bypass-proxy selector + 15s") {
    val c = HttpFaces.httpClient(HttpFaces.outboundDirect15s)
    assertEquals(c.version(), HttpClient.Version.HTTP_1_1)
    assertEquals(c.connectTimeout().get().getSeconds, 15L)
    assert(c.proxy().isPresent, "direct face must pin a selector")
    // of(null) 的读数：select 恒回 NO_PROXY 列表（直连）。
    val sel = c.proxy().get
    assertEquals(
      sel.select(URI.create("https://link.mystand.space/ws")),
      java.util.List.of(java.net.Proxy.NO_PROXY)
    )
  }

  test("outboundSystemProxy10s: h1 + JDK default selector (no .proxy call) + 10s") {
    val c = HttpFaces.httpClient(HttpFaces.outboundSystemProxy10s)
    assertEquals(c.version(), HttpClient.Version.HTTP_1_1)
    assertEquals(c.connectTimeout().get().getSeconds, 10L)
    assert(c.proxy().isEmpty, "JdkDefault face must leave the builder default selector")
  }

  // ── WS 拨号构造面 ─────────────────────────────────────────────────────────

  test("wsClientFor: viaProxy=Some builds the Explicit selector; None stays bypass") {
    val proxied = HttpFaces.wsClientFor(
      WsConnectRequest(
        URI.create("wss://relay.example/ws"),
        listener = new WebSocket.Listener {},
        viaProxy = Some(ProxyEndpoint("127.0.0.1", 7897)),
        connectTimeout = 15.seconds,
        version = Some(HttpClient.Version.HTTP_1_1)
      )
    )
    val sel = proxied.proxy().get
    // 备腿显式代理：select 该 URI ⇒ 恰一条 http 代理（127.0.0.1:<port>）。
    val selected = sel.select(URI.create("https://relay.example/ws"))
    assertEquals(selected.size(), 1)
    assertEquals(selected.get(0).address(), new InetSocketAddress("127.0.0.1", 7897))

    val direct = HttpFaces.wsClientFor(
      WsConnectRequest(
        URI.create("wss://relay.example/ws"),
        listener = new WebSocket.Listener {},
        connectTimeout = 15.seconds,
        version = Some(HttpClient.Version.HTTP_1_1)
      )
    )
    assertEquals(
      direct.proxy().get.select(URI.create("https://relay.example/ws")),
      java.util.List.of(java.net.Proxy.NO_PROXY)
    )
  }

  test("wsClientFor: version=None preserves the JDK default preference (presence semantics)") {
    val presenceFace = HttpFaces.wsClientFor(
      WsConnectRequest(
        URI.create("ws://127.0.0.1:9/ws"),
        listener = new WebSocket.Listener {},
        connectTimeout = 900.millis,
        version = None
      )
    )
    assertEquals(presenceFace.version(), HttpClient.Version.HTTP_2, "no .version() call ⇒ JDK default h2 preference")
    assertEquals(presenceFace.connectTimeout().get().toMillis, 900L)
  }

  // ── directOnly 裸层（旧直连臂生产行为的层内承接） ─────────────────────────

  test("directOnly: plan stays direct after consecutive failures (no backup leg, no switch)") {
    val layer = NetLayer.directOnly
    val policy = StreamPolicy(
      "relay",
      List(
        Leg("direct", LegKind.Ws, route = Route.Auto(), connectTimeout = 15.seconds),
        Leg("proxy", LegKind.Ws, route = Route.ProxyOnly, connectTimeout = 15.seconds)
      )
    )
    val program = for
      s1 <- layer.stream(policy).allocated.map(_._1)
      _ <- s1.recordFailure(new java.net.ConnectException("black-hole 1"))
      _ <- s1.recordFailure(new java.net.ConnectException("black-hole 2"))
      s2 <- layer.stream(policy).allocated.map(_._1) // 状态机已激活，但解析器恒 None ⇒ 备腿缺席
    yield assert(s2.viaProxy.isEmpty, s"directOnly must never dial via proxy, got ${s2.viaProxy}")
    program.unsafeRunSync()
  }

  // ── relay 策略装配的属性承接（替代已退役 directOrFallbackProxySelector 用例）──

  test("relayLegsPolicy: default ⇒ Auto + ProxyOnly backup; either legacy flag=false ⇒ direct-only") {
    val prevDirect = sys.props.get("nebflow.neblink.directConnect")
    val prevFallback = sys.props.get("nebflow.neblink.proxyFallback")
    try
      // 缺省（两属性都不在场）⇒ 现行生产形态：直连 Auto + 代理备腿。
      sys.props.remove("nebflow.neblink.directConnect")
      sys.props.remove("nebflow.neblink.proxyFallback")
      val p = nebflow.neblink.relay.NeblinkRelayTunnel.relayLegsPolicy
      assertEquals(p.legs.size, 2)
      assertEquals(p.legs.head.name, "direct")
      assert(p.legs.head.route.isInstanceOf[Route.Auto], s"default main leg must be Auto, got ${p.legs.head.route}")
      assertEquals(p.legs(1).name, "proxy")
      assertEquals(p.legs(1).route, Route.ProxyOnly)

      // directConnect=false ⇒ 恒直连（主腿 Direct、备腿剔除）——改前行为一致。
      sys.props("nebflow.neblink.directConnect") = "false"
      val d = nebflow.neblink.relay.NeblinkRelayTunnel.relayLegsPolicy
      assertEquals(d.legs.size, 1)
      assertEquals(d.legs.head.route, Route.Direct)

      // proxyFallback=false ⇒ 同样恒直连（备腿剔除）。
      sys.props.remove("nebflow.neblink.directConnect")
      sys.props("nebflow.neblink.proxyFallback") = "false"
      val f = nebflow.neblink.relay.NeblinkRelayTunnel.relayLegsPolicy
      assertEquals(f.legs.size, 1)
      assertEquals(f.legs.head.route, Route.Direct)
    finally
      prevDirect match
        case Some(v) => sys.props("nebflow.neblink.directConnect") = v
        case None => sys.props.remove("nebflow.neblink.directConnect")
      prevFallback match
        case Some(v) => sys.props("nebflow.neblink.proxyFallback") = v
        case None => sys.props.remove("nebflow.neblink.proxyFallback")
  }

  // ── 阶段 3 第一批：URLConnection 打开构造面 ───────────────────────────────

  test("urlConnection: URL readback + timeout injection; None keeps the JDK defaults") {
    val url = URI.create("http://127.0.0.1:1/never-dialed").toURL
    val conn = HttpFaces.urlConnection(
      HttpFaces.UrlConnRequest(url, Some(5.seconds), Some(15.seconds))
    )
    assertEquals(conn.getURL, url)
    assertEquals(conn.getConnectTimeout, 5000)
    assertEquals(conn.getReadTimeout, 15000)
    // jar:/file: 腿的无超时形态：不注入（对照 = 裸打开的缺省读数逐位同）。
    val bare = url.openConnection()
    val none = HttpFaces.urlConnection(HttpFaces.UrlConnRequest(url))
    assertEquals(none.getConnectTimeout, bare.getConnectTimeout)
    assertEquals(none.getReadTimeout, bare.getReadTimeout)
  }

  test("urlConnection: NoProxy ignores a stubbed default selector; System eats it (loopback fixture)") {
    val fixture = new FixtureHttp().start()
    val prev = ProxySelector.getDefault
    try
      fixture.serve("/ping", 200, "pong")
      // 桩：一切 URI 都指到 loopback 死代理（死端口 ⇒ 吃桩的腿必失败）。
      ProxySelector.setDefault(new ProxySelector:
        def select(u: URI): java.util.List[Proxy] =
          java.util.List.of(new Proxy(java.net.Proxy.Type.HTTP, new InetSocketAddress("127.0.0.1", 1)))
        def connectFailed(u: URI, sa: java.net.SocketAddress, e: java.io.IOException): Unit = ())
      val url = URI.create(s"http://127.0.0.1:${fixture.port}/ping").toURL
      // NoProxy（HealthHttp 既有语义）：显式恒直连——桩在场也拐不走，直连夹具成功。
      val direct = HttpFaces.urlConnection(
        HttpFaces.UrlConnRequest(url, Some(2.seconds), Some(2.seconds), HttpFaces.UrlProxyFace.NoProxy)
      )
      val body = new String(direct.getInputStream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
      assertEquals(body, "pong")
      // System（九腿既有形态）：无参 openConnection——吃桩，经死代理 ⇒ 连接失败。
      val viaSystem = HttpFaces.urlConnection(
        HttpFaces.UrlConnRequest(url, Some(2.seconds), Some(2.seconds), HttpFaces.UrlProxyFace.System)
      )
      val failed =
        try
          viaSystem.getInputStream.readAllBytes(); false
        catch case _: java.io.IOException => true
      assert(failed, "System face must honor the stubbed default selector (dead proxy ⇒ fail)")
    finally
      ProxySelector.setDefault(prev)
      fixture.stop()
  }

  test("bareClient: bypass pinned + no connectTimeout/version injection + per-call new") {
    val before = HttpFaces.constructedClients
    val c1 = HttpFaces.bareClient(HttpProxyFace.Bypass)
    val c2 = HttpFaces.bareClient(HttpProxyFace.Bypass)
    assert(!(c1 eq c2), "bare client is per-call new (dropbox P2P never shared/memoized)")
    assertEquals(HttpFaces.constructedClients - before, 2L)
    assertEquals(
      c1.proxy().get.select(URI.create("http://127.0.0.1:1/x")),
      java.util.List.of(Proxy.NO_PROXY)
    )
    assert(
      c1.connectTimeout().isEmpty,
      "bare face must not inject connectTimeout (request-level .timeout stays in the leg)"
    )
    assertEquals(c1.version(), HttpClient.Version.HTTP_2, "no .version() call ⇒ JDK default h2 preference preserved")
  }

  test("sttpSyncBare: per-call new backends (per-instance close discipline stays in the leg)") {
    val b1 = HttpFaces.sttpSyncBare()
    val b2 = HttpFaces.sttpSyncBare()
    assert(!(b1 eq b2), "bare sync backend is per-call new, never memoized")
  }

  // ── 阶段 3 第三批：freshClient（每调用新建完整策略）与 wsBuilderOn（既有 client 的 WS 构造）──

  test("freshClient: per-call new full-policy clients; never memoized; reads pinned") {
    val before = HttpFaces.constructedClients
    val c1 = HttpFaces.freshClient(HttpPolicy("spec-fresh", 7.seconds, HttpProxyFace.JdkDefault, version = None))
    val c2 = HttpFaces.freshClient(HttpPolicy("spec-fresh", 7.seconds, HttpProxyFace.JdkDefault, version = None))
    assert(!(c1 eq c2), "freshClient is per-call new (per-instance/per-object field legs never share)")
    assert(
      !(c1 eq HttpFaces.httpClient(HttpPolicy("spec-fresh", 7.seconds, HttpProxyFace.JdkDefault, version = None))),
      "freshClient must bypass the memoized map (resource semantics stay per-leg)"
    )
    assertEquals(
      HttpFaces.constructedClients - before,
      3L,
      "each fresh call constructs once (incl. the memoized comparison arm)"
    )
    assertEquals(c1.connectTimeout().get().toMillis, 7000L)
    assertEquals(c1.version(), HttpClient.Version.HTTP_2, "version=None keeps the JDK default h2 preference")
    assert(c1.proxy().isEmpty, "JdkDefault face leaves the builder default selector")
  }

  test("freshClient: Bypass face pins of(null) — P2pReachability probe semantics") {
    val c = HttpFaces.freshClient(
      HttpPolicy(
        "spec-fresh-bypass",
        1200.millis,
        HttpProxyFace.Bypass,
        version = None,
        followRedirects = Some(HttpClient.Redirect.NEVER)
      )
    )
    assertEquals(
      c.proxy().get.select(URI.create("http://127.0.0.1:1/x")),
      java.util.List.of(Proxy.NO_PROXY)
    )
    assertEquals(c.followRedirects(), HttpClient.Redirect.NEVER)
    assertEquals(c.connectTimeout().get().toMillis, 1200L)
  }

  test("wsBuilderOn: builds from the given client without dialing; per-call builder") {
    val c = HttpFaces.freshClient(HttpPolicy("spec-wsb", 5.seconds, HttpProxyFace.JdkDefault, version = None))
    val b1 = HttpFaces.wsBuilderOn(c)
    val b2 = HttpFaces.wsBuilderOn(c, headers = List("X-Probe" -> "1"), subprotocol = None)
    assert(b1 != null && b2 != null, "upgrade construction must yield usable builders (no dial at build time)")
    // headers 装配不抛即面行为（WebSocket.Builder 无读数接口；装配错误在 buildAsync 才暴露——
    // 非法头名在此会抛，本用例同时钉定「构造面允许装配头」）。
  }

  // ── 阶段 3 第二批收编面（feishu rawHttpLive 承接） ────────────────────────

  test("dialClient: per-call new + policy readings verbatim (feishu raw-http shape)") {
    val before = HttpFaces.constructedClients
    val p = HttpPolicy(
      "spec-dial",
      15.seconds,
      HttpProxyFace.JdkDefault,
      version = None,
      followRedirects = Some(HttpClient.Redirect.NEVER)
    )
    val c1 = HttpFaces.dialClient(p)
    val c2 = HttpFaces.dialClient(p)
    assert(!(c1.eq(c2)), "dial client is per-call new (rawHttpLive never shared/memoized)")
    assertEquals(HttpFaces.constructedClients - before, 2L)
    assertEquals(c1.connectTimeout().get().toMillis, 15000L)
    assertEquals(c1.followRedirects(), HttpClient.Redirect.NEVER, "followRedirects() is non-Optional in the JDK API")
    assertEquals(c1.version(), HttpClient.Version.HTTP_2, "no .version() ⇒ JDK default h2 preference preserved")
    assert(c1.proxy().isEmpty, "JdkDefault face must leave the builder default selector")
    // memoized 面不受影响：同策略 httpClient 仍单例、且与 dialClient 产物互不共享。
    val memo = HttpFaces.httpClient(p)
    val memo2 = HttpFaces.httpClient(p)
    assert(memo.eq(memo2), "httpClient stays memoized per policy")
    assert(!(memo.eq(c1)), "dialClient must not pollute the memoized per-policy instance")
  }

  test("bareClient(JdkDefault) is byte-identical to newHttpClient() (weixin scan-bind/probe shape)") {
    val before = HttpFaces.constructedClients
    val c = HttpFaces.bareClient(HttpProxyFace.JdkDefault)
    assertEquals(HttpFaces.constructedClients - before, 1L)
    assert(c.connectTimeout().isEmpty, "newHttpClient() never sets connectTimeout")
    assertEquals(c.version(), HttpClient.Version.HTTP_2, "newHttpClient() keeps the JDK default h2 preference")
    assert(c.proxy().isEmpty, "JdkDefault = no .proxy() call — identical to newHttpClient()")
  }

end HttpFacesSpec
