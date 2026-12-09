package nebflow.gateway

import java.net.InetAddress

import cats.effect.{IO, Ref}
import io.circe.Json
import io.circe.syntax.*
import munit.CatsEffectSuite
import nebflow.agent.SharedResources
import nebflow.core.browser.{BrowserTakeoverRegistry, BrowserTakeoverTickets}
import nebflow.core.compact.HistoryArchiver
import nebflow.core.tools.FileLockManager
import nebflow.llm.ModelCandidate
import nebflow.shared.*
import org.http4s.*
import org.http4s.server.Router
import org.typelevel.ci.CIString

class CanvasBrowserRoutesSpec extends CatsEffectSuite:

  private val TestToken = "test-token-canvas-browser"
  private val GatewayPort = 6138

  private val NullBackend =
    null.asInstanceOf[sttp.client4.StreamBackend[IO, sttp.capabilities.fs2.Fs2Streams[IO]]]

  private def mkCtx: RestApiCtx =
    val configRef = Ref.unsafe[IO, NebflowServiceConfig](
      NebflowServiceConfig(llm = ServiceLlmConfig(providers = Map.empty))
    )
    val sr = SharedResources(
      llm = null,
      dispatcher = null,
      sessionStore = null,
      projectRoot = os.pwd,
      thinkingConfigRef = Ref.unsafe[IO, ThinkingConfig](ThinkingConfig()),
      rateLimiter = null,
      fileChangeTracker = null,
      contextWindow = 100_000,
      agentLibrary = null,
      taskStore = nebflow.core.task.FileTaskStore,
      historyArchiver = HistoryArchiver.fileSystem(os.temp.dir() / "canvas-browser-routes-spec"),
      fileLockManager = FileLockManager.create.unsafeRunSync(),
      sessionModelOverrides = Ref.unsafe[IO, Map[String, ModelCandidate]](Map.empty),
      providerRegistry = new nebflow.llm.ProviderRegistry(configRef, NullBackend),
      healthMonitor = nebflow.llm.ProviderHealthMonitor(null),
      actorSystem = null,
      voiceMutedRef = Ref.unsafe[IO, Boolean](false),
      friendService = None
    )
    new RestApiRoutes(
      tokenRef = Ref.unsafe[IO, String](TestToken),
      configRef = configRef,
      sharedResources = sr,
      sessionStore = null,
      wsRoutes = null,
      gatewayPort = GatewayPort
    ).restApiCtx

  private val publicResolve: String => List[InetAddress] = {
    case "localhost" | "127.0.0.1" => List(InetAddress.getByName("127.0.0.1"))
    case "::1"                      => List(InetAddress.getByName("::1"))
    case "10.0.0.1"                 => List(InetAddress.getByName("10.0.0.1"))
    case "169.254.169.254"          => List(InetAddress.getByName("169.254.169.254"))
    case "example.com"              => List(InetAddress.getByName("93.184.216.34"))
    case _                          => List(InetAddress.getByName("93.184.216.34"))
  }

  private def post(path: String, body: Json, auth: Boolean = true): Request[IO] =
    val base = Request[IO](Method.POST, Uri.unsafeFromString(path))
      .withEntity(body.noSpaces)
    if auth then base.putHeaders(Header.Raw(CIString("Authorization"), s"Bearer $TestToken"))
    else base

  test("unauthenticated browser-open and browser-close are rejected with 403") {
    val tickets = new BrowserTakeoverTickets(() => 1000L, 120000L)
    val app = Router(
      "/api" -> CanvasBrowserRoutes.routes(
        mkCtx,
        tickets,
        openTabFn = u => ("tab-1", u, "Example"),
        closeTabFn = _ => true,
        resolveHost = publicResolve,
        startReaper = false
      )
    ).orNotFound

    for
      r1 <- app.run(post("/api/canvas/browser-open", Json.obj("url" -> "https://example.com".asJson), auth = false))
      r2 <- app.run(post("/api/canvas/browser-close", Json.obj("tabId" -> "tab-1".asJson), auth = false))
    yield
      assertEquals(r1.status, Status.Forbidden)
      assertEquals(r2.status, Status.Forbidden)
  }

  test("URL protocol validation rejects file://, javascript:, data:, empty, and userinfo") {
    val tickets = new BrowserTakeoverTickets(() => 1000L, 120000L)
    val app = Router(
      "/api" -> CanvasBrowserRoutes.routes(
        mkCtx,
        tickets,
        openTabFn = u => ("tab-1", u, "Example"),
        closeTabFn = _ => true,
        resolveHost = publicResolve,
        startReaper = false
      )
    ).orNotFound

    val badUrls = List(
      "",
      "file:///etc/passwd",
      "javascript:alert(1)",
      "data:text/html,<h1>hi</h1>",
      "https://user:pass@example.com/"
    )
    badUrls.foldLeft(IO.unit) { (acc, url) =>
      acc *> app.run(post("/api/canvas/browser-open", Json.obj("url" -> url.asJson))).map { resp =>
        assertEquals(resp.status, Status.BadRequest, s"Expected 400 for $url")
      }
    }
  }

  test("SSRF protection blocks localhost, loopback, private IP, metadata IP, and gateway port") {
    val tickets = new BrowserTakeoverTickets(() => 1000L, 120000L)
    val app = Router(
      "/api" -> CanvasBrowserRoutes.routes(
        mkCtx,
        tickets,
        openTabFn = u => ("tab-1", u, "Example"),
        closeTabFn = _ => true,
        resolveHost = publicResolve,
        startReaper = false
      )
    ).orNotFound

    val ssrfUrls = List(
      "http://localhost/api/health",
      "http://127.0.0.1:8080/",
      "http://[::1]:6138/",
      "http://10.0.0.1/admin",
      "http://169.254.169.254/latest/meta-data/",
      s"http://example.com:$GatewayPort/api/health"
    )
    ssrfUrls.foldLeft(IO.unit) { (acc, url) =>
      acc *> app.run(post("/api/canvas/browser-open", Json.obj("url" -> url.asJson))).map { resp =>
        assertEquals(resp.status, Status.Forbidden, s"Expected 403 SSRF refusal for $url")
      }
    }
  }

  test("valid https URL opens tab, issues non-AskHost takeover ticket, and browser-close releases it") {
    var closedTabs = List.empty[String]
    val tickets = new BrowserTakeoverTickets(() => 1000L, 120000L)
    val app = Router(
      "/api" -> CanvasBrowserRoutes.routes(
        mkCtx,
        tickets,
        openTabFn = u => ("tab-canvas-1", u, "Example Domain"),
        closeTabFn = id => { closedTabs = closedTabs :+ id; true },
        resolveHost = publicResolve,
        startReaper = false
      )
    ).orNotFound

    for
      openResp <- app.run(post("/api/canvas/browser-open", Json.obj("url" -> "https://example.com/docs".asJson)))
      openBody <- openResp.as[String]
      openJson = io.circe.parser.parse(openBody).toOption.get
      ticket = openJson.hcursor.get[String]("ticket").toOption.get
      consumed = tickets.consume(ticket, _ => true)
      closeResp <- app.run(
        post(
          "/api/canvas/browser-close",
          Json.obj("session" -> "canvas".asJson, "tabId" -> "tab-canvas-1".asJson)
        )
      )
      closeBody <- closeResp.as[String]
    yield
      assertEquals(openResp.status, Status.Ok)
      assertEquals(openJson.hcursor.get[String]("session").toOption, Some("canvas"))
      assertEquals(openJson.hcursor.get[String]("tabId").toOption, Some("tab-canvas-1"))
      assert(consumed.isDefined)
      assertEquals(consumed.get.askHost, false)
      assertEquals(consumed.get.tabId, Some("tab-canvas-1"))
      assertEquals(closeResp.status, Status.Ok)
      assert(closeBody.contains("\"closed\":true"))
      assertEquals(closedTabs, List("tab-canvas-1"))
  }

  test("missing Chrome returns 503 browser-unavailable with readable error") {
    val tickets = new BrowserTakeoverTickets(() => 1000L, 120000L)
    val app = Router(
      "/api" -> CanvasBrowserRoutes.routes(
        mkCtx,
        tickets,
        openTabFn = _ => throw new IllegalStateException("未找到本机 Chrome/Edge（设置 NEBFLOW_BROWSER_USE_CHROME 或安装 Chrome）"),
        closeTabFn = _ => true,
        resolveHost = publicResolve,
        startReaper = false
      )
    ).orNotFound

    for
      resp <- app.run(post("/api/canvas/browser-open", Json.obj("url" -> "https://example.com".asJson)))
      body <- resp.as[String]
    yield
      assertEquals(resp.status, Status.ServiceUnavailable)
      assert(body.contains("browser-unavailable"))
      assert(body.contains("未找到本机 Chrome/Edge"))
  }

  test("BrowserTakeoverRegistry supports concurrent direct leases without blocking each other") {
    val reg = new BrowserTakeoverRegistry
    reg.created("canvas", "__canvas__")
    assertEquals(reg.beginDirect("canvas", "__canvas__", "canvas:t1:1"), Right(()))
    assertEquals(reg.beginDirect("canvas", "__canvas__", "canvas:t2:2"), Right(()))
    assert(reg.isTakingOver("canvas"))
    assert(reg.holds("canvas", "canvas:t1:1"))
    assertEquals(reg.withInput("canvas", "canvas:t1:1")("ok"), Right("ok"))
    reg.finish("canvas:t1:1")
    assert(!reg.holds("canvas", "canvas:t1:1"))
    assert(reg.holds("canvas", "canvas:t2:2"))
    assert(reg.isTakingOver("canvas"))
    reg.remove("canvas")
    assert(!reg.isTakingOver("canvas"))
  }
