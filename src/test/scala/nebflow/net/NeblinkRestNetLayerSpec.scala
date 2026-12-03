package nebflow.net

import munit.FunSuite
import nebflow.core.plugin.FixtureHttp

import java.io.{BufferedInputStream, BufferedOutputStream}
import java.net.{InetAddress, ServerSocket, Socket}
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import scala.concurrent.Await
import scala.concurrent.ExecutionContext.Implicits.global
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

  test("two direct connection refusals select configured proxy for idempotent GET") {
    val proxy = new ServerSocket(0, 10, InetAddress.getLoopbackAddress())
    val worker = new Thread(() =>
      val socket = proxy.accept()
      socket.setSoTimeout(5000)
      val input = new BufferedInputStream(socket.getInputStream)
      val header = new StringBuilder
      var current = input.read()
      while current >= 0 do
        header.append(current.toChar)
        if header.toString.endsWith("\r\n\r\n") then current = -1 else current = input.read()
      val body = "ok"
      val response = s"HTTP/1.1 200 OK\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
      socket.getOutputStream.write(response.getBytes(StandardCharsets.US_ASCII))
      socket.getOutputStream.flush()
      socket.close()
    )
    worker.setDaemon(true)
    worker.start()
    val old = sys.props.get("nebflow.neblink.relay.proxyUrl")
    sys.props("nebflow.neblink.relay.proxyUrl") = s"http://127.0.0.1:${proxy.getLocalPort}"
    val request = HttpRequest.newBuilder(java.net.URI.create("http://127.0.0.1:1/failover")).GET().build()
    try
      intercept[Exception] {
        HttpFaces.neblinkRestSend(request, HttpResponse.BodyHandlers.ofString(), 10000L, idempotent = true)
      }
      val response = HttpFaces.neblinkRestSend(request, HttpResponse.BodyHandlers.ofString(), 10000L, idempotent = true)
      assertEquals(response.body(), "ok")
      assertEquals(HttpFaces.neblinkRestLegFact.currentLeg, "proxy")
    finally
      old.fold(sys.props.remove("nebflow.neblink.relay.proxyUrl"))(v => sys.props("nebflow.neblink.relay.proxyUrl") = v)
      proxy.close()
  }

  test("POST connection refusal is not treated as a post-send replay") {
    val request = HttpRequest
      .newBuilder(java.net.URI.create("http://127.0.0.1:1/no-listener"))
      .POST(HttpRequest.BodyPublishers.ofString("message"))
      .build()
    val before = HttpFaces.neblinkRestFailureCounts
    intercept[Exception] {
      HttpFaces.neblinkRestSend(request, HttpResponse.BodyHandlers.ofString(), 10000L, idempotent = false)
    }
    val after = HttpFaces.neblinkRestFailureCounts
    assertEquals(after._2, before._2, "non-idempotent direct refusal must not try backup")
  }

  test("local HTTP proxy receives CONNECT for HTTPS (10s hard test deadline)") {
    val proxy = new ServerSocket(0, 10, InetAddress.getLoopbackAddress())
    val observed = new java.util.concurrent.LinkedBlockingQueue[String]()
    val thread = new Thread(() =>
      val socket = proxy.accept()
      socket.setSoTimeout(5000)
      val input = new BufferedInputStream(socket.getInputStream)
      val header = new StringBuilder
      var b = input.read()
      while b >= 0 do
        header.append(b.toChar)
        if header.toString.endsWith("\r\n\r\n") then b = -1 else b = input.read()
      observed.offer(header.toString.linesIterator.next())
      val out = new BufferedOutputStream(socket.getOutputStream)
      out.write("HTTP/1.1 200 Connection Established\r\n\r\n".getBytes(StandardCharsets.US_ASCII))
      out.flush()
      socket.close()
    )
    thread.setDaemon(true)
    thread.start()
    val client = HttpFaces.freshClient(
      HttpPolicy("neblink-rest-connect-test", 2.seconds, HttpProxyFace.Explicit("127.0.0.1", proxy.getLocalPort))
    )
    val request = HttpRequest
      .newBuilder(java.net.URI.create("https://neblink-connect.invalid/"))
      .timeout(java.time.Duration.ofSeconds(5))
      .GET()
      .build()
    try
      intercept[Exception] {
        Await.result(
          scala.concurrent.Future(client.send(request, HttpResponse.BodyHandlers.ofString())),
          10.seconds
        )
      }
      val line = observed.poll(1, java.util.concurrent.TimeUnit.SECONDS)
      assert(line != null && line.startsWith("CONNECT neblink-connect.invalid:443 "), s"expected CONNECT, got $line")
    finally proxy.close()
  }
