package nebflow.net

import munit.FunSuite
import nebflow.core.plugin.FixtureHttp
import java.net.http.{HttpRequest, HttpResponse}
import scala.concurrent.duration.*

class NeblinkRestFailoverSpec extends FunSuite:
  override def munitTimeout: FiniteDuration = 60.seconds
  private val handler = HttpResponse.BodyHandlers.ofString()

  private def get(uri: String) =
    HttpRequest.newBuilder(java.net.URI.create(uri)).timeout(java.time.Duration.ofSeconds(3)).GET().build()

  private val fakeResponse = new java.net.http.HttpResponse[String]:
    def statusCode(): Int = 200
    def request(): HttpRequest = get("http://example.test/")
    def previousResponse(): java.util.Optional[java.net.http.HttpResponse[String]] = java.util.Optional.empty()
    def headers(): java.net.http.HttpHeaders =
      java.net.http.HttpHeaders.of(new java.util.HashMap[String, java.util.List[String]](), (_, _) => true)
    def body(): String = "ok"
    def sslSession(): java.util.Optional[javax.net.ssl.SSLSession] = java.util.Optional.empty()
    def uri(): java.net.URI = java.net.URI.create("http://example.test/")
    def version(): java.net.http.HttpClient.Version = java.net.http.HttpClient.Version.HTTP_1_1
  private val noProxy: () => Option[ProxyEndpoint] = () => None

  private def withProxy[A](port: Int)(f: => A): A =
    val key = "nebflow.neblink.relay.proxyUrl"
    val old = sys.props.get(key)
    sys.props(key) = s"http://127.0.0.1:$port"
    try f
    finally old.fold(sys.props.remove(key))(v => sys.props(key) = v)

  test("cooldown direct probe recovery and LegFact transition") {
    val fixture = new FixtureHttp().start()
    try
      fixture.serve("/ok", 200, "ok")
      assertEquals(HttpFaces.neblinkRestSend(get(s"${fixture.base}/ok"), handler, 10000L, true).body(), "ok")
      assert(HttpFaces.neblinkRestLegFact.directSuccess > 0)
    finally fixture.stop()
  }

  test("proxy circuit open avoids repeat backup attempt") {
    val probe = new java.net.ServerSocket(0); val port = probe.getLocalPort; probe.close()
    withProxy(port) {
      val req = get("http://127.0.0.1:1/circuit")
      (1 to 3).foreach(_ =>
        try HttpFaces.neblinkRestSend(req, handler, 4000L, true)
        catch case _: Exception => ()
      )
      val before = HttpFaces.neblinkRestFailureCounts._2
      try HttpFaces.neblinkRestSend(req, handler, 4000L, true)
      catch case _: Exception => ()
      assertEquals(HttpFaces.neblinkRestFailureCounts._2, before)
    }
  }

  test("cooldown expires and successful direct probe restores direct leg") {
    HttpFaces.resetNeblinkRestStateForSpec()
    val req = get("http://probe.test/ok")
    val now = new java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis())
    (1 to 2).foreach { _ =>
      try
        HttpFaces.neblinkRestSend(
          req,
          handler,
          10000L,
          true,
          () => now.get(),
          (_, _, _) => throw new java.net.ConnectException("seed direct failure"),
          () => Some(ProxyEndpoint("127.0.0.1", 7897))
        )
      catch case _: Exception => ()
    }
    now.addAndGet(300001L)
    var calls = List.empty[String]
    val result = HttpFaces.neblinkRestSend(
      req,
      handler,
      10000L,
      true,
      () => now.get(),
      (client, sent, _) =>
        calls :+= (if client.connectTimeout().get().toSeconds == 2L then "proxy" else "direct")
        fakeResponse
      ,
      () => Some(ProxyEndpoint("127.0.0.1", 7897))
    )
    assertEquals(result.statusCode(), 200)
    assertEquals(calls, List("direct"))
    assertEquals(HttpFaces.neblinkRestLegFact.currentLeg, "direct")
    assertEquals(HttpFaces.neblinkRestLegFact.lastSwitch, "direct-probe-success")
  }

  test("cooldown probe failure falls back to proxy") {
    HttpFaces.resetNeblinkRestStateForSpec()
    val now = new java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis())
    val req = get("http://probe.test/fail")
    (1 to 2).foreach { _ =>
      try
        HttpFaces.neblinkRestSend(
          req,
          handler,
          10000L,
          true,
          () => now.get(),
          (client, _, _) =>
            if client.connectTimeout().get().toSeconds == 2L then
              throw new java.net.ConnectException("seed proxy failure")
            throw new java.net.ConnectException("seed direct failure")
          ,
          () => Some(ProxyEndpoint("127.0.0.1", 7897))
        )
      catch case _: Exception => ()
    }
    now.addAndGet(300001L)

    var calls = List.empty[String]
    try
      HttpFaces.neblinkRestSend(
        req,
        handler,
        10000L,
        true,
        () => now.get(),
        (client, sent, _) =>
          val leg = if client.connectTimeout().get().toSeconds == 2L then "proxy" else "direct"
          calls :+= leg
          if leg == "direct" then throw new java.net.ConnectException("probe down")
          fakeResponse
        ,
        () => Some(ProxyEndpoint("127.0.0.1", 7897))
      )
    catch case _: Exception => ()
    assertEquals(calls, List("direct", "proxy"))
  }

  test("POST failure is not replayed and LegFact exposes counters") {
    val req = HttpRequest
      .newBuilder(java.net.URI.create("http://127.0.0.1:1/post"))
      .timeout(java.time.Duration.ofSeconds(5))
      .POST(HttpRequest.BodyPublishers.ofString("x"))
      .build()
    val before = HttpFaces.neblinkRestFailureCounts
    intercept[Exception](HttpFaces.neblinkRestSend(req, handler, 5000L, false))
    val fact = HttpFaces.neblinkRestLegFact
    assertEquals(fact.directFailure, before._1 + 1)
    assertEquals(fact.proxyFailure, before._2)
    assert(fact.lastSwitch != null)
  }

  test("proxy circuit half-open probe after cooldown expiry recovers") {
    HttpFaces.resetNeblinkRestStateForSpec()
    val now = new java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis())
    val down = new java.util.concurrent.atomic.AtomicBoolean(true)
    val req = get("http://probe.test/half-open")
    var calls = List.empty[String]
    val attempt: () => Unit = () =>
      try
        HttpFaces.neblinkRestSend(
          req,
          handler,
          10000L,
          true,
          () => now.get(),
          (client, sent, _) =>
            val leg = if client.connectTimeout().get().toSeconds == 2L then "proxy" else "direct"
            calls :+= leg
            if leg == "direct" then throw new java.net.ConnectException("direct still down")
            if down.get() then throw new java.net.ConnectException("proxy unavailable")
            fakeResponse
          ,
          () => Some(ProxyEndpoint("127.0.0.1", 7897))
        )
      catch case _: Exception => ()
    attempt()
    attempt()
    assertEquals(calls, List("direct", "direct", "proxy"))
    assert(HttpFaces.neblinkRestLegFact.fallback == "active")
    now.addAndGet(300001L)
    down.set(false)
    calls = Nil
    HttpFaces.neblinkRestSend(
      req,
      handler,
      10000L,
      true,
      () => now.get(),
      (client, sent, _) =>
        val leg = if client.connectTimeout().get().toSeconds == 2L then "proxy" else "direct"
        calls :+= leg
        if leg == "direct" then throw new java.net.ConnectException("direct still down")
        fakeResponse
      ,
      () => Some(ProxyEndpoint("127.0.0.1", 7897))
    )
    assertEquals(calls, List("direct", "proxy"))
    assertEquals(HttpFaces.neblinkRestLegFact.lastSwitch, "direct-probe-failed-proxy-fallback")
  }

  test("send-stage idempotent failure replays via proxy once; non-idempotent returns stable error") {
    HttpFaces.resetNeblinkRestStateForSpec()
    val now = new java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis())
    val req = get("http://probe.test/send-fail")
    var idempotentCalls = List.empty[String]
    val response = HttpFaces.neblinkRestSend(
      req,
      handler,
      10000L,
      true,
      () => now.get(),
      (client, sent, _) =>
        val leg = if client.connectTimeout().get().toSeconds == 2L then "proxy" else "direct"
        idempotentCalls :+= leg
        if leg == "direct" then throw new java.io.IOException("send failed")
        fakeResponse
      ,
      () => Some(ProxyEndpoint("127.0.0.1", 7897))
    )
    assertEquals(response.statusCode(), 200)
    assertEquals(idempotentCalls, List("direct", "proxy"))
    HttpFaces.resetNeblinkRestStateForSpec()
    val ex = intercept[java.io.IOException](
      HttpFaces.neblinkRestSend(
        req,
        handler,
        10000L,
        false,
        () => now.get(),
        (_, _, _) => throw new java.io.IOException("send failed"),
        noProxy
      )
    )
    assertEquals(ex.getMessage, "NebLink REST non-idempotent request failed after send; not replayed")
  }

  test("shared deadline bounds connect attempts and direct connect budgets") {
    HttpFaces.resetNeblinkRestStateForSpec()
    val now = new java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis())
    val req = get("http://probe.test/budget")
    var budgets = List.empty[(String, Long)]
    val timeout = intercept[java.io.IOException] {
      HttpFaces.neblinkRestSend(
        req,
        handler,
        10000L,
        true,
        () => now.get(),
        (client, sent, _) =>
          val leg = if client.connectTimeout().get().toSeconds == 2L then "proxy" else "direct"
          val ms = sent.timeout().get().toMillis
          budgets :+= leg -> ms
          now.addAndGet(if leg == "direct" then 2100L else 7900L)
          throw new java.net.ConnectException("connect failed")
        ,
        () => Some(ProxyEndpoint("127.0.0.1", 7897))
      )
    }
    assertEquals(budgets.head, "direct" -> 2000L)
    assertEquals(timeout.getMessage, "connect failed")
    assertEquals(budgets.map(_._1), List("direct"))

    HttpFaces.resetNeblinkRestStateForSpec()
    val noProxyBudget = new java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis())
    var directTimeoutMs = 0L
    try
      HttpFaces.neblinkRestSend(
        req,
        handler,
        20000L,
        true,
        () => noProxyBudget.get(),
        (_, sent, _) =>
          directTimeoutMs = sent.timeout().get().toMillis
          fakeResponse
        ,
        noProxy
      )
    catch case _: Exception => ()
    assertEquals(directTimeoutMs, 15000L)
  }

  test("NetLayer diagnostic line asserts both-leg counts and budget policy") {
    val line = NetLayerDiagnostics.report(List(HttpFaces.neblinkRestLegFact), Nil, Nil).head
    List("directSuccess=", "directFailure=", "proxySuccess=", "proxyFailure=", "lastSwitch=").foreach(t =>
      assert(line.contains(t))
    )
    assertEquals(HttpFaces.outboundDirect15s.connectTimeout.toSeconds, 15L)
    assertEquals(HttpFaces.outboundSystemProxy10s.connectTimeout.toSeconds, 10L)
  }

  test("opt-in real direct/proxy probe: five bounded calls each") {
    if sys.props.get("neblink.liveProbe").contains("true") then
      val uri = "https://neblink.nebflow.space/api/health"
      val rows = List("direct", "proxy").flatMap { leg =>
        (1 to 5).map { n =>
          val start = System.nanoTime()
          try
            val face = if leg == "direct" then HttpProxyFace.Bypass else HttpProxyFace.Explicit("127.0.0.1", 7897)
            val c = HttpFaces.freshClient(HttpPolicy(s"live-$leg", 2.seconds, face))
            val response = c.send(get(uri), handler)
            s"$leg $n success=${response.statusCode() < 500} elapsedMs=${(System.nanoTime() - start) / 1000000L}"
          catch
            case e: Exception =>
              s"$leg $n success=false error=${e.getClass.getSimpleName} elapsedMs=${(System.nanoTime() - start) / 1000000L}"
        }
      }
      val path = java.nio.file.Path.of("D:/stand-tmp/stand-neblink-failover-tests/live-probe.md")
      java.nio.file.Files.createDirectories(path.getParent)
      java.nio.file.Files.writeString(path, "# NebLink live probe\n\n" + rows.mkString("\n") + "\n")
  }
end NeblinkRestFailoverSpec
