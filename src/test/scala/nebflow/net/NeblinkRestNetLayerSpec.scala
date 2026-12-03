package nebflow.net

import munit.FunSuite
import nebflow.core.plugin.FixtureHttp

import java.io.{BufferedInputStream, BufferedOutputStream}
import java.net.{InetAddress, ServerSocket, Socket}
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import scala.concurrent.duration.*

class NeblinkRestNetLayerSpec extends FunSuite:
  test("REST request uses direct leg when reachable") {
    val server = new FixtureHttp().start()
    try
      server.serve("/ok", 200, "ok")
      val req = HttpRequest.newBuilder(java.net.URI.create(s"${server.base}/ok")).GET().build()
      val response = HttpFaces.neblinkRestSend(req, HttpResponse.BodyHandlers.ofString(), 10000L, idempotent = true)
      assertEquals(response.body(), "ok")
      assertEquals(HttpFaces.neblinkRestLegFact.currentLeg, "direct")
    finally server.stop()
  }

  test("POST connection refusal is not treated as a post-send replay") {
    val request = HttpRequest.newBuilder(java.net.URI.create("http://127.0.0.1:1/no-listener"))
      .POST(HttpRequest.BodyPublishers.ofString("message"))
      .build()
    val before = HttpFaces.neblinkRestFailureCounts
    intercept[Exception] {
      HttpFaces.neblinkRestSend(request, HttpResponse.BodyHandlers.ofString(), 10000L, idempotent = false)
    }
    val after = HttpFaces.neblinkRestFailureCounts
    assertEquals(after._2, before._2, "non-idempotent direct refusal must not try backup")
  }

  test("local HTTP proxy CONNECT tunnel carries the request") {
    val destination = new FixtureHttp().start()
    val proxy = new ServerSocket(0, 10, InetAddress.getLoopbackAddress())
    val running = new AtomicBoolean(true)
    val thread = new Thread(() =>
      while running.get() do
        try
          val client = proxy.accept()
          val requestLine = new String(client.getInputStream.readNBytes(1), StandardCharsets.US_ASCII)
          val input = new BufferedInputStream(client.getInputStream)
          val header = new StringBuilder(requestLine)
          var b = input.read()
          while b >= 0 do
            header.append(b.toChar)
            if header.toString.endsWith("\r\n\r\n") then b = -1 else b = input.read()
          val first = header.toString.linesIterator.next()
          val authority = first.split(" ")(1).split(":")
          val upstream = new Socket(authority(0), authority(1).toInt)
          val out = new BufferedOutputStream(client.getOutputStream)
          out.write("HTTP/1.1 200 Connection Established\r\n\r\n".getBytes(StandardCharsets.US_ASCII)); out.flush()
          val copier = new Thread(() => { input.transferTo(upstream.getOutputStream); () })
          copier.setDaemon(true); copier.start()
          upstream.getInputStream.transferTo(out); out.flush()
          upstream.close(); client.close()
        catch case _: Exception => ()
    )
    thread.setDaemon(true)
    thread.start()
    val previous = sys.props.get("nebflow.neblink.relay.proxyUrl")
    try
      destination.serve("/tunnel", 200, "through-proxy")
      sys.props("nebflow.neblink.relay.proxyUrl") = s"http://127.0.0.1:${proxy.getLocalPort}"
      val client = HttpFaces.freshClient(HttpPolicy("neblink-rest-connect-test", 2.seconds, HttpProxyFace.Explicit("127.0.0.1", proxy.getLocalPort)))
      val request = HttpRequest.newBuilder(java.net.URI.create(s"${destination.base}/tunnel")).GET().build()
      assertEquals(client.send(request, HttpResponse.BodyHandlers.ofString()).body(), "through-proxy")
    finally
      previous match
        case Some(v) => sys.props("nebflow.neblink.relay.proxyUrl") = v
        case None => sys.props.remove("nebflow.neblink.relay.proxyUrl")
      running.set(false); proxy.close(); destination.stop()
  }
