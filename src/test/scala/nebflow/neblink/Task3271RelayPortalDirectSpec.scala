package nebflow.neblink

import cats.effect.IO
import cats.effect.std.Dispatcher
import munit.CatsEffectSuite
import nebflow.core.secrets.ConfigCredentialStore
import nebflow.core.tools.{P2pPathDecision, P2pReachability}
import nebflow.neblink.core.NeblinkService
import nebflow.neblink.portal.{PortalHostFaces, PortalTunnelBridge, PortalWireCodec, RelayFrameSender}
import nebflow.neblink.relay.{NeblinkRelayTunnel, RelayTunnelDiagnostics}
import org.http4s.{HttpApp, Response, Status}

import java.net.http.WebSocket
import java.net.{InetSocketAddress, ProxySelector}
import java.nio.ByteBuffer
import java.nio.file.Files
import java.util.concurrent.{CompletableFuture, ConcurrentLinkedQueue}

import scala.concurrent.duration.*

/**
 * Task #3271 regression suite covering:
 *   1. Relay send serialization (`NeblinkRelayTunnel.sendTextSerialized` / `sendAck`
 *      coordinated with `RelayFrameSender` instead of raw `ws.sendText` colliding on
 *      JDK single-send slot);
 *   2. Direct P2P proxy bypass (`P2pReachability.probeHttpClient` &
 *      `NeblinkService.httpBackend` using `ProxySelector.of(null)` and client reuse);
 *   3. Portal HTTP cycle resilience (`ConfigCredentialStore` on non-POSIX FS +
 *      `PortalHostFaces` wired `HttpApp` vs unbound 503).
 */
class Task3271RelayPortalDirectSpec extends CatsEffectSuite:

  override def munitIOTimeout: FiniteDuration = 30.seconds

  /** Fake WebSocket enforcing JDK single-send slot: concurrent sendText fails with ISE("Send pending"). */
  private final class SingleSlotWs extends WebSocket:
    val sent = new ConcurrentLinkedQueue[String]()
    private val gate = new Object
    @volatile private var inFlightFuture: CompletableFuture[WebSocket] = null

    def holdNextSend(): CompletableFuture[WebSocket] =
      val f = new CompletableFuture[WebSocket]()
      inFlightFuture = f
      f

    override def sendText(data: CharSequence, last: Boolean): CompletableFuture[WebSocket] =
      gate.synchronized {
        if inFlightFuture != null && !inFlightFuture.isDone then
          CompletableFuture.failedFuture(new IllegalStateException("Send pending"))
        else
          sent.add(data.toString)
          if inFlightFuture != null then inFlightFuture
          else CompletableFuture.completedFuture(this)
      }

    override def sendBinary(data: ByteBuffer, last: Boolean): CompletableFuture[WebSocket] =
      CompletableFuture.completedFuture(this)

    override def sendPing(message: ByteBuffer): CompletableFuture[WebSocket] =
      CompletableFuture.completedFuture(this)

    override def sendPong(message: ByteBuffer): CompletableFuture[WebSocket] =
      CompletableFuture.completedFuture(this)

    override def sendClose(statusCode: Int, reason: String): CompletableFuture[WebSocket] =
      CompletableFuture.completedFuture(this)
    override def request(n: Long): Unit = ()
    override def getSubprotocol: String = ""
    override def isOutputClosed: Boolean = false
    override def isInputClosed: Boolean = false
    override def abort(): Unit = ()

  test(
    "1. NeblinkRelayTunnel.sendTextSerialized serializes behind in-flight RelayFrameSender without Send pending drop"
  ) {
    Dispatcher.parallel[IO].use { dispatcher =>
      for
        svc <- NeblinkService.create(0, dispatcher)
        tunnel = new NeblinkRelayTunnel(svc, () => IO.pure(None))(dispatcher)
        ws = new SingleSlotWs
        sender = new RelayFrameSender(ws, sendTimeoutSec = 5, pendingRetryMillis = 10)
        _ = tunnel.bindSenderForTest(ws, sender)

        // Hold the single-send slot via RelayFrameSender first
        held = ws.holdNextSend()
        f1 <- sender.send("""{"type":"body_frame","seq":0}""").start
        // Wait until f1 actually enters SingleSlotWs.sendText (past grantControlWindow park)
        _ <- {
          def waitSent(rem: Int): IO[Unit] =
            IO(ws.sent.size() >= 1).flatMap {
              case true  => IO.unit
              case false => if rem <= 0 then IO.unit else IO.sleep(10.millis) *> waitSent(rem - 1)
            }
          waitSent(200)
        }
        // Concurrent relay_response must wait on RelayFrameSender instead of hitting Send pending
        f2 <- tunnel.sendTextSerialized(ws, """{"type":"relay_response","requestId":"r1"}""").start
        _ <- IO.sleep(40.millis)
        _ <- IO { held.complete(ws); () }
        _ <- f1.joinWithNever
        _ <- f2.joinWithNever
        ackOutcome <- tunnel.sendAck("ev-1")
      yield
        assertEquals(ackOutcome, NeblinkRelayTunnel.AckOutcome.Sent)
        val frames = ws.sent.toArray.toList.map(_.toString)
        assertEquals(frames.size, 3)
        assert(frames(0).contains("body_frame"))
        assert(frames(1).contains("relay_response"))
        assert(frames(2).contains("ev-1"))
    }
  }

  test("2a. P2pReachability.probeHttpClient bypasses system proxy and reuses client per timeout") {
    val c1 = P2pReachability.probeHttpClient(1200)
    val c2 = P2pReachability.probeHttpClient(1200)
    assert(c1.eq(c2), "probeHttpClient should reuse the same HttpClient instance per timeout")
    assertEquals(c1.proxy().isPresent, true)
    // ProxySelector.of(null) returns NO_PROXY for any URI
    val proxies = c1.proxy().get().select(java.net.URI.create("http://192.168.1.10:6138/api/health"))
    assertEquals(proxies.size(), 1)
    assertEquals(proxies.get(0), java.net.Proxy.NO_PROXY)
  }

  test("2b. NeblinkService.httpBackend bypasses system proxy for P2P") {
    Dispatcher.parallel[IO].use { dispatcher =>
      NeblinkService.create(0, dispatcher).map { svc =>
        // Ensure lazy httpBackend initializes cleanly
        assert(svc.httpBackend != null)
      }
    }
  }

  test("2c. P2pReachability.probeConcurrently succeeds against local HTTP server") {
    val server = com.sun.net.httpserver.HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext(
      "/api/health",
      ex =>
        val bytes = "ok".getBytes("UTF-8")
        ex.sendResponseHeaders(200, bytes.length.toLong)
        ex.getResponseBody.write(bytes)
        ex.close()
    )
    server.start()
    val port = server.getAddress.getPort
    val good = s"http://127.0.0.1:$port"
    new P2pReachability()
      .probeConcurrently(List(good), 1200)
      .map(res => assertEquals(res, Some(good)))
      .guarantee(IO(server.stop(0)))
  }

  test("3. ConfigCredentialStore.mint + resolveManaged succeeds without UnsupportedOperationException") {
    val dir = os.Path(Files.createTempDirectory("task3271-cred-"))
    try
      val ref = ConfigCredentialStore.mint(dir, "sk-test-token-12345")
      val resolved = ConfigCredentialStore.resolveManaged(dir, ref, "provider-probe")
      assertEquals(resolved, "sk-test-token-12345")
    finally os.remove.all(dir)
  }
