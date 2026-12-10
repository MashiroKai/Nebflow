package nebflow.gateway

import cats.effect.IO
import io.circe.Json
import io.circe.syntax.*
import munit.CatsEffectSuite
import nebflow.actor.{ActorRef, AgentCommand, AgentKind, AgentRecord, AgentStatus}
import nebflow.agent.SharedResources
import nebflow.core.compact.HistoryArchiver
import nebflow.core.migration.{HostMigrationApply, HostMigrationPack}
import nebflow.core.task.FileTaskStore
import nebflow.core.tools.FileLockManager
import nebflow.llm.ModelCandidate
import nebflow.shared.*
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import org.typelevel.ci.CIString

import java.nio.file.Files

class DataPackRoutesSpec extends CatsEffectSuite:

  private val AuthToken = "test-token-data-pack-routes"
  private val TestPass = "test-pack-pass-2026"

  private def withTempDir(prefix: String)(f: os.Path => IO[Unit]): IO[Unit] =
    IO(os.Path(Files.createTempDirectory(prefix))).flatMap { tmp =>
      f(tmp).guarantee(IO.blocking {
        // Also clean up any sibling .bak-* directories created during backup tests
        val parent = tmp / os.up
        val base = tmp.last
        scala.util.Try {
          os.list(parent)
            .filter(p => p.last.startsWith(s"$base.bak-"))
            .foreach(p => scala.util.Try(os.remove.all(p)))
        }
        os.remove.all(tmp)
      })
    }

  private def mkCtx(dataRoot: os.Path): IO[(RestApiCtx, SharedResources)] =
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
    yield (api.restApiCtx, resources)

  private def getJson(routes: HttpRoutes[IO], path: String): IO[(Status, Json)] =
    val req = Request[IO](
      method = Method.GET,
      uri = Uri.unsafeFromString(path),
      headers = Headers(Header.Raw(CIString("Authorization"), s"Bearer $AuthToken"))
    )
    routes.orNotFound.run(req).flatMap(resp => resp.as[Json].map(j => (resp.status, j)))

  private def postJson(routes: HttpRoutes[IO], path: String, body: Json): IO[(Status, Json)] =
    val req = Request[IO](
      method = Method.POST,
      uri = Uri.unsafeFromString(path),
      headers = Headers(Header.Raw(CIString("Authorization"), s"Bearer $AuthToken"))
    ).withEntity(body)
    routes.orNotFound.run(req).flatMap(resp => resp.as[Json].map(j => (resp.status, j)))

  private def createValidBundle(srcRoot: os.Path, outBundle: os.Path): Unit =
    os.makeDir.all(srcRoot / "sessions")
    os.makeDir.all(srcRoot / "secrets")
    os.write.over(srcRoot / "sessions" / "sess-pack-1.jsonl", """{"role":"user","content":"from-pack"}""" + "\n")
    os.write.over(srcRoot / "secrets" / "demo-key", "secret-val-1")
    val res = HostMigrationPack.run(
      srcRoot,
      HostMigrationPack.PackOptions(
        outputPath = outBundle,
        dryRun = false,
        allSessions = true,
        passphraseProvider = Some(() => Right(TestPass.toCharArray)),
        kdfIterations = 1000
      )
    )
    assert(res.isRight, s"Expected pack to succeed: $res")

  test("running agent blocks preflight and export, stopped agent allows export to chosen outputDir") {
    withTempDir("dp-export-guard-") { tmp =>
      val dataRoot = tmp / "data"
      val outDir = tmp / "exports"
      os.makeDir.all(dataRoot / "sessions")
      os.makeDir.all(outDir)
      os.write.over(dataRoot / "sessions" / "s1.jsonl", """{"role":"user","content":"hello"}""" + "\n")

      for
        (ctx, resources) <- mkCtx(dataRoot)
        _ <- resources.agentRegistry.update(
          _ + ("sess-running-1" -> AgentRecord(
            sessionId = "sess-running-1",
            ref = null.asInstanceOf[ActorRef[AgentCommand]],
            kind = AgentKind.Delegate,
            rootSessionId = "root-1",
            status = AgentStatus.Processing
          ))
        )
        routes = MigrationRoutes.routes(ctx, () => dataRoot)
        (preSt1, preJ1) <- getJson(routes, "/migration/preflight")
        _ = assertEquals(preSt1, Status.Ok)
        _ = assertEquals(preJ1.hcursor.get[Boolean]("canExport"), Right(false))
        _ = assert(preJ1.hcursor.downField("activeAgents").values.exists(_.nonEmpty))

        // Direct POST /migration/pack bypass attempt is also blocked
        (packSt1, packJ1) <- postJson(
          routes,
          "/migration/pack",
          Json.obj(
            "dryRun" -> false.asJson,
            "passphrase" -> TestPass.asJson,
            "outputDir" -> outDir.toString.asJson
          )
        )
        _ = assertEquals(packSt1, Status.Conflict)
        _ = assertEquals(packJ1.hcursor.get[String]("error"), Right("ACTIVE_AGENTS_RUNNING"))
        _ = assert(os.list(outDir).isEmpty, "No file should be exported while agent is running")

        // Mark agent Idle -> export succeeds to chosen outputDir
        _ <- resources.agentRegistry.update(m =>
          m.updated("sess-running-1", m("sess-running-1").copy(status = AgentStatus.Idle))
        )
        (preSt2, preJ2) <- getJson(routes, "/migration/preflight")
        _ = assertEquals(preSt2, Status.Ok)
        _ = assertEquals(preJ2.hcursor.get[Boolean]("canExport"), Right(true))

        (packSt2, packJ2) <- postJson(
          routes,
          "/migration/pack",
          Json.obj(
            "dryRun" -> false.asJson,
            "passphrase" -> TestPass.asJson,
            "outputDir" -> outDir.toString.asJson
          )
        )
        _ = assertEquals(packSt2, Status.Ok)
        _ = assertEquals(packJ2.hcursor.get[Boolean]("ok"), Right(true))
        outPath = packJ2.hcursor.get[String]("outputPath").toOption.getOrElse("")
        _ = assert(outPath.startsWith(outDir.toString), s"Expected outputPath under $outDir, got $outPath")
        _ = assert(os.isFile(os.Path(outPath)), s"Exported file should exist at $outPath")
      yield ()
    }
  }

  test("non-Stand format file is rejected on verify and import without touching local data") {
    withTempDir("dp-invalid-fmt-") { tmp =>
      val dataRoot = tmp / "data"
      os.makeDir.all(dataRoot / "sessions")
      os.write.over(dataRoot / "sessions" / "keep.jsonl", "keep-me\n")
      val badFile = tmp / "not-a-stand-pack.tar.gz"
      os.write.over(badFile, "plain text content not gzip")

      for
        (ctx, _) <- mkCtx(dataRoot)
        routes = MigrationRoutes.routes(ctx, () => dataRoot)
        (vSt, vJ) <- postJson(
          routes,
          "/migration/verify",
          Json.obj("bundlePath" -> badFile.toString.asJson, "passphrase" -> TestPass.asJson)
        )
        _ = assertEquals(vSt, Status.BadRequest)
        _ = assertEquals(vJ.hcursor.get[String]("error"), Right("INVALID_BUNDLE"))

        (iSt, iJ) <- postJson(
          routes,
          "/migration/import",
          Json.obj(
            "bundlePath" -> badFile.toString.asJson,
            "passphrase" -> TestPass.asJson,
            "confirmBackupAndOverwrite" -> true.asJson
          )
        )
        _ = assertEquals(iSt, Status.BadRequest)
        _ = assertEquals(iJ.hcursor.get[String]("error"), Right("INVALID_BUNDLE"))
        _ = assertEquals(os.read(dataRoot / "sessions" / "keep.jsonl"), "keep-me\n")
      yield ()
    }
  }

  test("empty local dataRoot (only skeleton/machine files) imports safely without backup") {
    withTempDir("dp-empty-import-") { tmp =>
      val srcRoot = tmp / "src"
      val bundle = tmp / "stand-data-pack-test.tar.gz"
      createValidBundle(srcRoot, bundle)

      val targetRoot = tmp / "target"
      os.makeDir.all(targetRoot / "sessions")
      os.makeDir.all(targetRoot / "logs")
      os.write.over(targetRoot / "device.json", """{"deviceId":"target-dev-1"}""")
      os.write.over(targetRoot / "sessions" / "index.json", "[]")
      os.write.over(targetRoot / "logs" / "app.log", "boot\n")

      assertEquals(HostMigrationApply.inspectLocalDataState(targetRoot).isEmpty, true)

      for
        (ctx, _) <- mkCtx(targetRoot)
        routes = MigrationRoutes.routes(ctx, () => targetRoot)
        (vSt, vJ) <- postJson(
          routes,
          "/migration/verify",
          Json.obj("bundlePath" -> bundle.toString.asJson, "passphrase" -> TestPass.asJson)
        )
        _ = assertEquals(vSt, Status.Ok)
        _ = assertEquals(vJ.hcursor.get[Boolean]("localDataEmpty"), Right(true))

        (iSt, iJ) <- postJson(
          routes,
          "/migration/import",
          Json.obj(
            "bundlePath" -> bundle.toString.asJson,
            "passphrase" -> TestPass.asJson,
            "confirmBackupAndOverwrite" -> false.asJson
          )
        )
        _ = assertEquals(iSt, Status.Ok)
        _ = assertEquals(iJ.hcursor.get[Boolean]("ok"), Right(true))
        _ = assertEquals(iJ.hcursor.get[Boolean]("backupCreated"), Right(false))
        _ = assert(os.isFile(targetRoot / "sessions" / "sess-pack-1.jsonl"))
        _ = assertEquals(os.read(targetRoot / "secrets" / "demo-key"), "secret-val-1")
      yield ()
    }
  }

  test("non-empty local dataRoot requires confirmation; confirm backs up local data and returns backupPath") {
    withTempDir("dp-nonempty-backup-") { tmp =>
      val srcRoot = tmp / "src"
      val bundle = tmp / "stand-data-pack-test.tar.gz"
      createValidBundle(srcRoot, bundle)

      val targetRoot = tmp / "target"
      os.makeDir.all(targetRoot / "sessions")
      os.write.over(targetRoot / "device.json", """{"deviceId":"target-dev-2"}""")
      os.write.over(
        targetRoot / "sessions" / "local-existing.jsonl",
        """{"role":"user","content":"local-old"}""" + "\n"
      )

      assertEquals(HostMigrationApply.inspectLocalDataState(targetRoot).isEmpty, false)

      for
        (ctx, _) <- mkCtx(targetRoot)
        routes = MigrationRoutes.routes(ctx, () => targetRoot)
        // Without confirmation -> 409 requiresConfirmation, zero changes
        (st1, j1) <- postJson(
          routes,
          "/migration/import",
          Json.obj(
            "bundlePath" -> bundle.toString.asJson,
            "passphrase" -> TestPass.asJson,
            "confirmBackupAndOverwrite" -> false.asJson
          )
        )
        _ = assertEquals(st1, Status.Conflict)
        _ = assertEquals(j1.hcursor.get[Boolean]("requiresConfirmation"), Right(true))
        _ = assert(!os.exists(targetRoot / "sessions" / "sess-pack-1.jsonl"), "Cancel/unconfirmed must not import")

        // With confirmation -> backs up local data first, then imports, returns backupPath
        (st2, j2) <- postJson(
          routes,
          "/migration/import",
          Json.obj(
            "bundlePath" -> bundle.toString.asJson,
            "passphrase" -> TestPass.asJson,
            "confirmBackupAndOverwrite" -> true.asJson
          )
        )
        _ = assertEquals(st2, Status.Ok)
        _ = assertEquals(j2.hcursor.get[Boolean]("ok"), Right(true))
        _ = assertEquals(j2.hcursor.get[Boolean]("backupCreated"), Right(true))
        backupPathStr = j2.hcursor.get[String]("backupPath").toOption.getOrElse("")
        _ = assert(backupPathStr.nonEmpty, "backupPath must be returned")
        backupDir = os.Path(backupPathStr)
        _ = assert(os.isDir(backupDir), s"Backup directory should exist: $backupDir")
        _ = assert(os.isFile(backupDir / "sessions" / "local-existing.jsonl"), "Existing local data must be in backup")
        _ = assert(
          os.isFile(targetRoot / "sessions" / "sess-pack-1.jsonl"),
          "Imported data must be placed in targetRoot"
        )
      yield ()
    }
  }

end DataPackRoutesSpec
