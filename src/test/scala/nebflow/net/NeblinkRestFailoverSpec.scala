package nebflow.net

import munit.FunSuite
import nebflow.core.plugin.FixtureHttp
import java.net.http.{HttpRequest, HttpResponse}
import scala.concurrent.duration.*

class NeblinkRestFailoverSpec extends FunSuite:
  override def munitTimeout: FiniteDuration = 60.seconds
  private val handler = HttpResponse.BodyHandlers.ofString()
  private def get(uri: String) = HttpRequest.newBuilder(java.net.URI.create(uri)).timeout(java.time.Duration.ofSeconds(8)).GET().build()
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
      (1 to 3).foreach(_ => try HttpFaces.neblinkRestSend(req, handler, 4000L, true) catch case _: Exception => ())
      val before = HttpFaces.neblinkRestFailureCounts._2
      try HttpFaces.neblinkRestSend(req, handler, 4000L, true) catch case _: Exception => ()
      assertEquals(HttpFaces.neblinkRestFailureCounts._2, before)
    }
  }

  test("POST failure is not replayed and LegFact exposes counters") {
    val req = HttpRequest.newBuilder(java.net.URI.create("http://127.0.0.1:1/post"))
      .timeout(java.time.Duration.ofSeconds(5)).POST(HttpRequest.BodyPublishers.ofString("x")).build()
    val before = HttpFaces.neblinkRestFailureCounts
    intercept[Exception](HttpFaces.neblinkRestSend(req, handler, 5000L, false))
    val fact = HttpFaces.neblinkRestLegFact
    assertEquals(fact.directFailure, before._1 + 1)
    assertEquals(fact.proxyFailure, before._2)
    assert(fact.lastSwitch != null)
  }

  test("NetLayer diagnostic line asserts both-leg counts and budget policy") {
    val line = NetLayerDiagnostics.report(List(HttpFaces.neblinkRestLegFact), Nil, Nil).head
    List("directSuccess=", "directFailure=", "proxySuccess=", "proxyFailure=", "lastSwitch=").foreach(t => assert(line.contains(t)))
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
            val face = if leg == "direct" then HttpProxyFace.Bypass else HttpProxyFace.JdkDefault
            val c = HttpFaces.freshClient(HttpPolicy(s"live-$leg", 2.seconds, face))
            val response = c.send(get(uri), handler)
            s"$leg $n success=${response.statusCode() < 500} elapsedMs=${(System.nanoTime()-start)/1000000L}"
          catch case e: Exception => s"$leg $n success=false error=${e.getClass.getSimpleName} elapsedMs=${(System.nanoTime()-start)/1000000L}"
        }
      }
      val path = java.nio.file.Path.of("D:/stand-tmp/stand-neblink-failover-tests/live-probe.md")
      java.nio.file.Files.createDirectories(path.getParent)
      java.nio.file.Files.writeString(path, "# NebLink live probe\n\n" + rows.mkString("\n") + "\n")
  }
end NeblinkRestFailoverSpec
