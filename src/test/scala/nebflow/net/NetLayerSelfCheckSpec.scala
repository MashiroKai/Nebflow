package nebflow.net

import munit.FunSuite

import java.net.{InetSocketAddress, ServerSocket}
import java.nio.charset.StandardCharsets

import scala.concurrent.duration.*

/**
 * 阶段 4 收口：`NetLayer.selfCheck`（吸收原 `LoopbackProbes`）与 `HttpFaces.legFacts` 喂入
 * `NetLayerDiagnostics` 验证。全部回环/内存，零外网。
 */
class NetLayerSelfCheckSpec extends FunSuite:

  test("selfCheck.portListening returns true for listening loopback socket and false for closed port") {
    val ss = new ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))
    val port = ss.getLocalPort
    try
      assertEquals(NetLayer.directOnly.selfCheck.portListening(port), true)
    finally ss.close()
    assertEquals(NetLayer.directOnly.selfCheck.portListening(port), false)
  }

  test("selfCheck.healthzOk returns true only for 2xx with ok:true body") {
    val server = com.sun.net.httpserver.HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    val port = server.getAddress.getPort
    @volatile var body = """{"ok":true}"""
    server.createContext(
      "/healthz",
      ex => {
        val bytes = body.getBytes(StandardCharsets.UTF_8)
        ex.sendResponseHeaders(200, bytes.length.toLong)
        val os = ex.getResponseBody
        os.write(bytes)
        os.close()
      }
    )
    server.start()
    try
      assertEquals(NetLayer.directOnly.selfCheck.healthzOk(port), true)
      body = """{"ok":false}"""
      assertEquals(NetLayer.directOnly.selfCheck.healthzOk(port), false)
    finally server.stop(0)
  }

  test("HttpFaces.legFacts feeds DefaultNetLayer.legFacts and NetLayerDiagnostics.report") {
    val policy = HttpPolicy("stage4-diag-probe", 5.seconds, HttpProxyFace.Bypass)
    HttpFaces.httpClient(policy)
    val facts = NetLayer.directOnly.legFacts
    assert(facts.exists(_.policy == "stage4-diag-probe"), s"missing stage4-diag-probe in $facts")
    val lines = NetLayerDiagnostics.report(facts, Nil, Nil)
    assert(lines.exists(_.contains("conn-diag layer=stage4-diag-probe")))
  }

end NetLayerSelfCheckSpec
