package nebflow.gateway

import cats.effect.IO
import io.circe.Json
import io.circe.syntax.*
import munit.CatsEffectSuite
import nebflow.agent.SharedResources
import nebflow.core.compact.HistoryArchiver
import nebflow.core.task.FileTaskStore
import nebflow.core.tools.FileLockManager
import nebflow.llm.ModelCandidate
import nebflow.shared.*
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import org.typelevel.ci.CIString

import java.nio.file.Files

class MigrationReclaimRoutesSpec extends CatsEffectSuite:

  private val AuthToken = "test-token-reclaim-routes"
  private val SelfId = "self-host-aaaa-1111"
  private val OldId = "old-host-bbbb-2222"
  private val PeerId = "peer-kai-cccc-3333"

  private def withTempRoot(f: os.Path => IO[Unit]): IO[Unit] =
    IO(os.Path(Files.createTempDirectory("mig-reclaim-routes-"))).flatMap { tmp =>
      f(tmp).guarantee(IO.blocking(os.remove.all(tmp)))
    }

  private def mkRoutes(dataRoot: os.Path): IO[HttpRoutes[IO]] =
    for
      sessions <- GatewaySessionStore.create()
      resources = SharedResources(
        llm = null,
        dispatcher = null,
        sessionStore = null,
        projectRoot = dataRoot,
        thinkingConfigRef = cats.effect.Ref.unsafe[IO, ThinkingConfig](ThinkingConfig()),
        rateLimiter = null,
        fileChangeTracker = null,
        contextWindow = 100_000,
        agentLibrary = null,
        taskStore = FileTaskStore,
        historyArchiver = HistoryArchiver.fileSystem(dataRoot / "archives"),
        fileLockManager = FileLockManager.create.unsafeRunSync(),
        sessionModelOverrides = cats.effect.Ref.unsafe[IO, Map[String, ModelCandidate]](Map.empty),
        providerRegistry = null,
        healthMonitor = null,
        actorSystem = null,
        voiceMutedRef = cats.effect.Ref.unsafe[IO, Boolean](false),
        friendService = None
      )
      api = new RestApiRoutes(
        tokenRef = cats.effect.Ref.unsafe[IO, String](AuthToken),
        sessions = sessions,
        configRef = cats.effect.Ref.unsafe[IO, NebflowServiceConfig](
          NebflowServiceConfig(llm = ServiceLlmConfig(providers = Map.empty))
        ),
        sharedResources = resources,
        sessionStore = null,
        wsRoutes = null,
        neblinkService = None
      )
    yield MigrationRoutes.routes(api.restApiCtx, () => dataRoot)

  private def postJson(routes: HttpRoutes[IO], path: String, body: Json): IO[(Status, Json)] =
    val req = Request[IO](
      method = Method.POST,
      uri = Uri.unsafeFromString(path),
      headers = Headers(
        Header.Raw(CIString("Authorization"), s"Bearer $AuthToken"),
        Header.Raw(CIString("User-Agent"), "ReclaimSpec/1.0"),
        Header.Raw(CIString("Origin"), "http://localhost:18790")
      )
    ).withEntity(body)
    routes.orNotFound.run(req).flatMap { resp =>
      resp.as[Json].map(j => (resp.status, j))
    }

  test("preview -> token-gated reclaim -> single-use token -> backup & audit -> undo"):
    withTempRoot { tmp =>
      val dataRoot = tmp / "data"
      val wsLocal = tmp / "ws-local"
      val wsRemote = tmp / "ws-remote"
      os.makeDir.all(wsLocal)
      os.makeDir.all(wsRemote)
      os.makeDir.all(dataRoot / "projects" / "alpha")
      os.makeDir.all(dataRoot / "projects" / "remote-beta")
      os.write(dataRoot / "device.json", Json.obj("deviceId" -> SelfId.asJson, "deviceName" -> "SELF".asJson).noSpaces)

      val alphaOriginal = Json
        .obj("device" -> OldId.asJson, "name" -> "alpha".asJson, "workspace" -> wsLocal.toString.asJson)
        .noSpaces
      val remoteOriginal = Json
        .obj(
          "device" -> OldId.asJson,
          "name" -> "remote-beta".asJson,
          "workspace" -> wsRemote.toString.asJson,
          "origin" -> Json.obj("device" -> PeerId.asJson, "path" -> wsRemote.toString.asJson)
        )
        .noSpaces
      os.write(dataRoot / "projects" / "alpha" / "project.json", alphaOriginal)
      os.write(dataRoot / "projects" / "remote-beta" / "project.json", remoteOriginal)

      for
        routes <- mkRoutes(dataRoot)
        // 1. Reject reclaim without confirmToken
        (stNoTok, jNoTok) <- postJson(routes, "/migration/reclaim", Json.obj())
        _ = assertEquals(stNoTok, Status.BadRequest)
        _ = assertEquals(jNoTok.hcursor.get[String]("error").toOption, Some("confirm_token_required"))
        _ = assertEquals(os.read(dataRoot / "projects" / "alpha" / "project.json"), alphaOriginal)

        // 2. Preview returns willReclaim + protectedSkipped + confirmToken
        (stPrev, jPrev) <- postJson(routes, "/migration/reclaim/preview", Json.obj())
        _ = assertEquals(stPrev, Status.Ok)
        token = jPrev.hcursor.get[String]("confirmToken").toOption.getOrElse(fail("missing confirmToken"))
        willNames = jPrev.hcursor
          .downField("willReclaim")
          .as[List[Json]]
          .toOption
          .get
          .flatMap(_.hcursor.get[String]("name").toOption)
        skipNames = jPrev.hcursor
          .downField("protectedSkipped")
          .as[List[Json]]
          .toOption
          .get
          .flatMap(_.hcursor.get[String]("name").toOption)
        _ = assertEquals(willNames, List("alpha"))
        _ = assertEquals(skipNames, List("remote-beta"))

        // 3. Execute with confirmToken
        (stExec, jExec) <- postJson(routes, "/migration/reclaim", Json.obj("confirmToken" -> token.asJson))
        _ = assertEquals(stExec, Status.Ok)
        _ = assertEquals(jExec.hcursor.get[Int]("count").toOption, Some(1))
        backupId = jExec.hcursor.get[String]("backupId").toOption.getOrElse(fail("missing backupId"))
        _ = assertEquals(os.read(dataRoot / "projects" / "remote-beta" / "project.json"), remoteOriginal)
        _ = assertEquals(
          io.circe.parser
            .parse(os.read(dataRoot / "projects" / "alpha" / "project.json"))
            .toOption
            .flatMap(_.hcursor.get[String]("device").toOption),
          Some(SelfId)
        )

        // 4. Token is single-use
        (stReplay, jReplay) <- postJson(routes, "/migration/reclaim", Json.obj("confirmToken" -> token.asJson))
        _ = assertEquals(stReplay, Status.BadRequest)
        _ = assertEquals(jReplay.hcursor.get[String]("error").toOption, Some("invalid_or_expired_token"))

        // 5. Audit log written
        auditLines = os.read.lines(dataRoot / "logs" / "migration-reclaim-audit.jsonl").toList
        _ = assertEquals(auditLines.size, 1)
        audit0 = io.circe.parser.parse(auditLines.head).toOption.get
        _ = assertEquals(audit0.hcursor.get[String]("action").toOption, Some("reclaim"))
        _ = assertEquals(audit0.hcursor.downField("source").get[String]("userAgent").toOption, Some("ReclaimSpec/1.0"))

        // 6. Undo restores original file and writes undo audit entry
        (stUndo, jUndo) <- postJson(routes, "/migration/reclaim/undo", Json.obj("backupId" -> backupId.asJson))
        _ = assertEquals(stUndo, Status.Ok)
        _ = assertEquals(jUndo.hcursor.get[Int]("count").toOption, Some(1))
        _ = assertEquals(os.read(dataRoot / "projects" / "alpha" / "project.json"), alphaOriginal)
        auditLinesAfter = os.read.lines(dataRoot / "logs" / "migration-reclaim-audit.jsonl").toList
        _ = assertEquals(auditLinesAfter.size, 2)
        audit1 = io.circe.parser.parse(auditLinesAfter(1)).toOption.get
        _ = assertEquals(audit1.hcursor.get[String]("action").toOption, Some("reclaim_undo"))
      yield ()
    }

end MigrationReclaimRoutesSpec
