package nebflow.gateway.ws

import cats.effect.{IO, Ref}
import com.comcast.ip4s.*
import io.circe.Json
import munit.CatsEffectSuite
import nebflow.agent.SharedResources
import nebflow.core.task.FileTaskStore
import nebflow.core.{RateLimiter, SessionStore}
import nebflow.gateway.{BrowserTakeoverQueryFixture, GatewaySessionStore, OwnerIdentity, WebSocketRoutes, WsHub}
import nebflow.llm.ModelCandidate
import nebflow.neblink.identity.{DeviceCredential, LogtoRefresh}
import nebflow.shared.{NebflowServiceConfig, PathUtil, ServiceLlmConfig, ThinkingConfig}
import org.http4s.ember.server.EmberServerBuilder
import org.http4s.server.Router

import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger

import scala.concurrent.duration.*

/** Real HTTP upgrade and server-frame coverage; successful leased query requires a browser fixture. */
class BrowserTakeoverWebSocketSpec extends CatsEffectSuite:

  test("elements handles missing, valid and ended lease over the real websocket") {
    val root = os.temp.dir(prefix = "takeover-real-ws-")
    val previous = PathUtil.dataRoot
    PathUtil.setDataRoot(root)
    OwnerIdentity.resetCache()
    def enc(s: String) = Base64.getUrlEncoder.withoutPadding().encodeToString(s.getBytes(StandardCharsets.UTF_8))
    val token = s"${enc("{}")}.${enc("""{"sub":"fixture-owner"}""")}.signature"
    val store = SessionStore(root / "sessions", root / "tasks")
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
      auth <- sessions.create("fixture-owner", "local-ticket", "fixture")
      mcp <- nebflow.core.mcp.McpManager.create
      count = new AtomicInteger(0)
      fixture = BrowserTakeoverQueryFixture.Dependencies(
        new BrowserTakeoverQueryFixture.LeaseView:
          def current: IO[BrowserTakeoverQueryFixture.Lease] = IO {
            count.getAndIncrement() match
              case 0 => BrowserTakeoverQueryFixture.Lease.Missing
              case 1 => BrowserTakeoverQueryFixture.Lease.Valid("request", "session", "fixture-owner", Long.MaxValue)
              case _ => BrowserTakeoverQueryFixture.Lease.Ended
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
          Router("/" -> routes.routes).orNotFound
        }
        .build
      _ <- runner.use { server =>
        IO.blocking {
          val script =
            """const WebSocket=require('ws');const p=process.argv[1], cookie=process.argv[2],name=process.argv[3];const w=new WebSocket(`ws://127.0.0.1:${p}/ws/browser-takeover`,{headers:{Origin:`http://127.0.0.1:${p}`,Cookie:`${name}=${cookie}`}});const t=setTimeout(()=>{console.error('timeout');process.exit(2)},5000);w.on('open',()=>w.send(JSON.stringify({type:'elements'})));let n=0;w.on('message',b=>{const x=JSON.parse(b);if(n===1 ? x.type!=='elements'||x.list?.[0]?.label!=='session/request' : x.type!=='status'||x.error!=='接管租约不存在')process.exit(3);if(++n<3)w.send(JSON.stringify({type:'elements'}));else{clearTimeout(t);w.close();}});w.on('error',e=>{console.error(e);process.exit(4)});"""
          val p = new ProcessBuilder(
            "node",
            "-e",
            script,
            server.address.getPort.toString,
            auth.sessionId,
            GatewaySessionStore.CookieName
          ).redirectErrorStream(true).start()
          val output = new String(p.getInputStream.readAllBytes(), StandardCharsets.UTF_8)
          assertEquals(p.waitFor(), 0, output)
        }.timeout(15.seconds)
      }
    yield ()).guarantee(IO { PathUtil.setDataRoot(previous); OwnerIdentity.resetCache(); os.remove.all(root) })
  }
