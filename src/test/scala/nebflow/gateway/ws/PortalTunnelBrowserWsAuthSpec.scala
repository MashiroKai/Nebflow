package nebflow.gateway.ws

import cats.effect.{IO, Ref}
import com.comcast.ip4s.*
import io.circe.Json
import munit.CatsEffectSuite
import nebflow.agent.SharedResources
import nebflow.core.task.FileTaskStore
import nebflow.core.{RateLimiter, SessionStore}
import nebflow.gateway.{
  BrowserTakeoverAuth,
  BrowserTakeoverQueryFixture,
  GatewaySessionStore,
  OwnerIdentity,
  WebSocketRoutes,
  WsHub
}
import nebflow.llm.ModelCandidate
import nebflow.neblink.PortalTunnelTestSupport
import nebflow.neblink.identity.{DeviceCredential, LogtoRefresh}
import nebflow.shared.{NebflowServiceConfig, PathUtil, ServiceLlmConfig, ThinkingConfig, TunnelOriginMark}
import org.http4s.{Header, Headers, HttpApp, Request}
import org.http4s.ember.server.EmberServerBuilder
import org.http4s.server.Router
import org.typelevel.ci.CIString

import java.net.URI
import java.net.http.{HttpClient, WebSocket, WebSocketHandshakeException}
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.{CompletableFuture, CompletionException, ConcurrentLinkedQueue}
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

class PortalTunnelBrowserWsAuthSpec extends CatsEffectSuite:

  override def munitIOTimeout: Duration = 120.seconds

  private def withIsolatedGateway[A](
    body: (Int, GatewaySessionStore, String, String, ConcurrentLinkedQueue[(String, List[(String, String)])]) => IO[A]
  ): IO[A] =
    val root = os.temp.dir(prefix = "portal-ws-auth-")
    val previous = PathUtil.dataRoot
    PathUtil.setDataRoot(root)
    OwnerIdentity.resetCache()
    TunnelOriginMark.arm()
    def enc(s: String) = Base64.getUrlEncoder.withoutPadding().encodeToString(s.getBytes(StandardCharsets.UTF_8))
    val token = s"${enc("{}")}.${enc("""{"sub":"fixture-owner"}""")}.signature"
    val store = SessionStore(root / "sessions", root / "tasks")
    val captured = new ConcurrentLinkedQueue[(String, List[(String, String)])]()
    (for
      _ <- DeviceCredential.save(
        DeviceCredential("https://example.invalid", "n", "d", "fixture", Some(LogtoRefresh("", 0L, Some(token))))
      )
      rate <- RateLimiter.create()
      resources = SharedResources(
        llm = null,
        dispatcher = null,
        sessionStore = store,
        projectRoot = root,
        thinkingConfigRef = Ref.unsafe[IO, ThinkingConfig](ThinkingConfig()),
        rateLimiter = rate,
        fileChangeTracker = null,
        contextWindow = 100000,
        agentLibrary = null,
        taskStore = FileTaskStore,
        historyArchiver = null,
        fileLockManager = null,
        sessionModelOverrides = Ref.unsafe[IO, Map[String, ModelCandidate]](Map.empty),
        providerRegistry = null,
        healthMonitor = null,
        actorSystem = null,
        voiceMutedRef = Ref.unsafe[IO, Boolean](false)
      )
      sessions = GatewaySessionStore.unsafeCreate()
      ownerAuth <- sessions.create("fixture-owner", "local-ticket", "fixture")
      otherAuth <- sessions.create("other-user", "local-ticket", "fixture")
      mcp <- nebflow.core.mcp.McpManager.create
      count = new AtomicInteger(0)
      fixture = BrowserTakeoverQueryFixture.Dependencies(
        new BrowserTakeoverQueryFixture.LeaseView:
          def current: IO[BrowserTakeoverQueryFixture.Lease] = IO {
            count.getAndIncrement() match
              case _ => BrowserTakeoverQueryFixture.Lease.Valid("request", "session", "fixture-owner", Long.MaxValue)
          }
        ,
        new BrowserTakeoverQueryFixture.Elements:
          def query(session: String, request: String): IO[Either[String, Json]] =
            IO.pure(Right(Json.arr(Json.obj("label" -> Json.fromString(s"$session/$request")))))
      )
      runner = EmberServerBuilder
        .default[IO]
        .withHost(ipv4"127.0.0.1")
        .withPort(port"0")
        .withHttpWebSocketApp { wsb =>
          val routes = new WebSocketRoutes(
            wsb = wsb,
            sessionService = new nebflow.service.SessionService(store),
            agentService = null,
            configService = nebflow.service.ConfigService,
            configRef =
              Ref.unsafe[IO, NebflowServiceConfig](NebflowServiceConfig(llm = ServiceLlmConfig(providers = Map.empty))),
            rateLimiter = rate,
            tokenRef = Ref.unsafe[IO, String]("fixture"),
            sessions = sessions,
            fileChangeTracker = null,
            sessionStore = store,
            wsHub = new WsHub,
            sharedResources = resources,
            mcpManager = mcp,
            browserTakeoverQueryFixture = Some(fixture)
          )
          val inner = Router("/" -> routes.routes).orNotFound
          HttpApp[IO] { (req: Request[IO]) =>
            val hs = req.headers.headers.map(h => h.name.toString -> h.value)
            val p = req.uri.path.renderString
            captured.add(p -> hs)
            inner.run(req)
          }
        }
        .build
      out <- runner.use { server =>
        body(server.address.getPort, sessions, ownerAuth.sessionId, otherAuth.sessionId, captured)
      }
    yield out).guarantee(IO {
      PathUtil.setDataRoot(previous)
      OwnerIdentity.resetCache()
      os.remove.all(root)
    })

  private def directWsHandshakeStatus(port: Int, path: String, headers: Seq[(String, String)]): IO[Int] =
    IO.blocking {
      val client = HttpClient.newBuilder().build()
      val builder = client.newWebSocketBuilder()
      headers.foreach { case (k, v) => builder.header(k, v) }
      val listener = new WebSocket.Listener {}
      try
        val ws = builder.buildAsync(URI.create(s"ws://127.0.0.1:$port$path"), listener).join()
        ws.abort()
        101
      catch
        case ce: CompletionException =>
          ce.getCause match
            case hs: WebSocketHandshakeException => Option(hs.getResponse).map(_.statusCode()).getOrElse(0)
            case other => throw other
    }

  test("validRequestOrigin unit matrix: armed mark vs direct origin vs missing/forged") {
    TunnelOriginMark.arm()
    val armed = TunnelOriginMark.armedValue.get
    val markedNoOrigin = Request[IO](headers = Headers(Header.Raw(CIString(TunnelOriginMark.headerName), armed)))
    val forgedNoOrigin =
      Request[IO](headers = Headers(Header.Raw(CIString(TunnelOriginMark.headerName), "0" * 64)))
    val directNoOrigin = Request[IO](headers = Headers(Header.Raw(CIString("Host"), "127.0.0.1:6138")))
    val directValidOrigin = Request[IO](
      headers = Headers(
        Header.Raw(CIString("Host"), "127.0.0.1:6138"),
        Header.Raw(CIString("Origin"), "http://127.0.0.1:6138")
      )
    )
    assert(BrowserTakeoverAuth.validRequestOrigin(markedNoOrigin, Set.empty))
    assert(!BrowserTakeoverAuth.validRequestOrigin(forgedNoOrigin, Set.empty))
    assert(!BrowserTakeoverAuth.validRequestOrigin(directNoOrigin, Set.empty))
    assert(BrowserTakeoverAuth.validRequestOrigin(directValidOrigin, Set.empty))
  }

  test(
    "portal tunnel ws_open with owner session succeeds on browser-takeover, browser-watch, cu-watch, and /ws rails"
  ) {
    withIsolatedGateway { (port, _, ownerSid, _, captured) =>
      val cookie = s"${GatewaySessionStore.CookieName}=$ownerSid"
      val clientHeaders = Vector(
        "Origin" -> "https://portal.example",
        "Cookie" -> cookie,
        TunnelOriginMark.headerName -> "forged-by-client"
      )
      for
        (r1, frames1) <- PortalTunnelTestSupport.openViaTunnel(
          port,
          "/ws/browser-takeover",
          clientHeaders,
          List("""{"type":"elements"}""", """{"type":"finish"}"""),
          expectedReplyCount = 2
        )
        (r2, frames2) <- PortalTunnelTestSupport.openViaTunnel(
          port,
          "/ws/browser-watch",
          clientHeaders,
          List("""{"type":"input"}"""),
          expectedReplyCount = 1
        )
        (r3, frames3) <- PortalTunnelTestSupport.openViaTunnel(
          port,
          "/ws/cu-watch",
          clientHeaders,
          List("""{"type":"input"}"""),
          expectedReplyCount = 1
        )
        (r4, frames4) <- PortalTunnelTestSupport.openViaTunnel(
          port,
          "/ws",
          clientHeaders,
          List("""{"type":"liveSessions"}"""),
          expectedReplyCount = 1,
          waitUntilFrames = _.exists(_.contains("liveSessionsResult"))
        )
      yield
        val hdrs = captured.asScala.toList
        assert(hdrs.nonEmpty)
        hdrs.foreach { case (p, hs) =>
          val names = hs.map(_._1.toLowerCase)
          assert(!names.contains("origin"), s"tunnel handshake for $p should not carry Origin: $hs")
          val marks = hs.collect { case (k, v) if k.equalsIgnoreCase(TunnelOriginMark.headerName) => v }
          assertEquals(marks, List(TunnelOriginMark.armedValue.get), s"drop-then-inject mark mismatch on $p: $hs")
        }
        assertEquals((r1.accepted, r1.status), (true, 101))
        assert(frames1.exists(_.contains("session/request")), s"expected elements response, got $frames1")
        assert(frames1.exists(_.contains("接管租约不存在")), s"expected finish response (not origin error), got $frames1")
        assertEquals((r2.accepted, r2.status), (true, 101))
        assert(frames2.exists(_.contains("围观连接不接受输入")), s"expected watch reply, got $frames2")
        assertEquals((r3.accepted, r3.status), (true, 101))
        assert(frames3.exists(_.contains("READONLY_OBSERVER")), s"expected cu-watch reply, got $frames3")
        assertEquals((r4.accepted, r4.status), (true, 101))
        assert(frames4.exists(_.contains("liveSessionsResult")), s"expected liveSessionsResult, got $frames4")
        assert(!frames4.exists(_.contains("未授权")), s"unexpected unauthorized on /ws liveSessions: $frames4")
    }
  }

  test("portal tunnel ws_open with non-owner session is rejected with 403 on all three endpoints") {
    withIsolatedGateway { (port, _, _, otherSid, _) =>
      val cookie = s"${GatewaySessionStore.CookieName}=$otherSid"
      val clientHeaders = Vector("Origin" -> "https://portal.example", "Cookie" -> cookie)
      for
        (r1, _) <- PortalTunnelTestSupport.openViaTunnel(port, "/ws/browser-takeover", clientHeaders)
        (r2, _) <- PortalTunnelTestSupport.openViaTunnel(port, "/ws/browser-watch", clientHeaders)
        (r3, _) <- PortalTunnelTestSupport.openViaTunnel(port, "/ws/cu-watch", clientHeaders)
      yield
        assertEquals((r1.accepted, r1.status), (false, 403))
        assertEquals((r2.accepted, r2.status), (false, 403))
        assertEquals((r3.accepted, r3.status), (false, 403))
    }
  }

  test(
    "direct connection without Origin and without valid mark is rejected with 403; forged mark also 403; valid Origin passes"
  ) {
    withIsolatedGateway { (port, _, ownerSid, _, _) =>
      val cookie = s"${GatewaySessionStore.CookieName}=$ownerSid"
      val paths = List("/ws/browser-takeover", "/ws/browser-watch", "/ws/cu-watch")
      for
        noOriginStatuses <- IO.traverse(paths)(p => directWsHandshakeStatus(port, p, Seq("Cookie" -> cookie)))
        forgedStatuses <- IO.traverse(paths)(p =>
          directWsHandshakeStatus(
            port,
            p,
            Seq("Cookie" -> cookie, TunnelOriginMark.headerName -> "forged-mark-value")
          )
        )
        validOriginStatuses <- IO.traverse(paths)(p =>
          directWsHandshakeStatus(port, p, Seq("Cookie" -> cookie, "Origin" -> s"http://127.0.0.1:$port"))
        )
      yield
        assertEquals(noOriginStatuses, List(403, 403, 403))
        assertEquals(forgedStatuses, List(403, 403, 403))
        assertEquals(validOriginStatuses, List(101, 101, 101))
    }
  }
