package nebflow.gateway.ws

import cats.effect.{Deferred, IO, Ref}
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import munit.CatsEffectSuite
import nebflow.actor.{ActorSystem, AgentCommand, AgentKind, AgentRecord, AgentStatus, Behaviors}
import nebflow.agent.SharedResources
import nebflow.core.task.FileTaskStore
import nebflow.core.{RateLimiter, SessionStore}
import nebflow.gateway.{GatewaySessionStore, WebSocketRoutes}
import nebflow.llm.ModelCandidate
import nebflow.shared.{NebflowServiceConfig, PathUtil, ServiceLlmConfig, ThinkingConfig}

import scala.concurrent.duration.*

class WsSessionDeviceZoneSpec extends CatsEffectSuite:

  test("authenticated device reports are durable and select the newest zone deterministically") {
    val root = os.temp.dir(prefix = "device-zone-reports-")
    val reports = new nebflow.core.scheduler.DeviceZoneReports(root)
    val tokyo =
      Json.obj("type" -> "takeoverIdentify".asJson, "clientId" -> "a".asJson, "timeZone" -> "Asia/Tokyo".asJson)
    val paris =
      Json.obj("type" -> "takeoverIdentify".asJson, "clientId" -> "b".asJson, "timeZone" -> "Europe/Paris".asJson)
    for
      _ <- reports.recordIdentify(tokyo, authenticated = false, 100L)
      empty <- reports.latest
      _ = assertEquals(empty, None)
      _ <- reports.recordIdentify(tokyo, authenticated = true, 100L)
      _ <- reports.recordIdentify(paris, authenticated = true, 200L)
      _ <- reports.recordIdentify(paris.deepMerge(Json.obj("clientId" -> "".asJson)), authenticated = true, 300L)
      _ <- reports.recordIdentify(tokyo.deepMerge(Json.obj("clientId" -> "z".asJson)), authenticated = false, 400L)
      loaded <- new nebflow.core.scheduler.DeviceZoneReports(root).latest
      _ = assertEquals(loaded.map(_.zoneId), Some("Europe/Paris"))
      _ = assertEquals(loaded.map(_.deviceId), Some("browser:b"))
      _ <- reports.recordIdentify(tokyo, authenticated = true, 200L)
      tied <- reports.latest
      _ = assertEquals(tied.map(_.deviceId), Some("browser:a"))
      _ <- IO(os.remove.all(root))
    yield ()
  }

  test("gateway forwards a device zone with the user input") {
    val root = os.temp.dir(prefix = "device-zone-gateway-")
    val previousRoot = PathUtil.dataRoot
    PathUtil.setDataRoot(root)
    val store = SessionStore(root / "sessions", root / "tasks")
    val sid = "device-zone-test"
    ActorSystem
      .resource("device-zone-gateway")
      .use { system =>
        for
          received <- Ref.of[IO, List[AgentCommand]](Nil)
          gotUserInput <- Deferred[IO, Unit]
          sink <- system.spawn(
            {
              def loop: nebflow.actor.Behavior[AgentCommand] = Behaviors.receiveMessage[AgentCommand] { msg =>
                received.update(_ :+ msg) *>
                  (msg match
                    case _: AgentCommand.UserInput => gotUserInput.complete(()).void
                    case _                         => IO.unit
                  ) *>
                  IO.pure(loop)
              }
              loop
            },
            sid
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
            actorSystem = system,
            voiceMutedRef = Ref.unsafe[IO, Boolean](false)
          )
          _ <- resources.agentRegistry.set(
            Map(
              sid -> AgentRecord(
                sessionId = sid,
                ref = sink,
                kind = AgentKind.Root,
                rootSessionId = sid,
                status = AgentStatus.Idle
              )
            )
          )
          routes = new WebSocketRoutes(
            wsb = null,
            sessionService = null,
            agentService = null,
            configService = nebflow.service.ConfigService,
            configRef =
              Ref.unsafe[IO, NebflowServiceConfig](NebflowServiceConfig(llm = ServiceLlmConfig(providers = Map.empty))),
            rateLimiter = rate,
            tokenRef = Ref.unsafe[IO, String]("test"),
            sessions = GatewaySessionStore.unsafeCreate(),
            fileChangeTracker = null,
            sessionStore = store,
            wsHub = null,
            sharedResources = resources,
            mcpManager = null
          )
          frame = Json.obj(
            "sessionId" -> sid.asJson,
            "content" -> "execute".asJson,
            "device" -> Json.obj("timeZone" -> "Asia/Tokyo".asJson)
          )
          _ <- routes.handleMessagePublic(frame.noSpaces, _ => IO.unit)
          _ <- gotUserInput.get.timeout(5.seconds)
          messages <- received.get
          _ <- store.flushPendingUiWrites
        yield assertEquals(
          messages.collectFirst { case u: AgentCommand.UserInput => u.deviceZone }.flatten,
          Some("Asia/Tokyo")
        )
      }
      .guarantee(IO { nebflow.db.DbHost.release(root.toNIO); PathUtil.setDataRoot(previousRoot); os.remove.all(root) })
  }
