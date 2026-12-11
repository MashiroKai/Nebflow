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

  test(
    "status, dryRun preview, and export E2E through junction/symlink dataRoot with realistic fixtures and zero secret leakage"
  ) {
    withTempDir("dp-junction-e2e-") { tmp =>
      val realRoot = tmp / "real-data"
      val outDir = tmp / "exports"
      val extSkill = tmp / "external-skill"
      os.makeDir.all(realRoot / "sessions")
      os.makeDir.all(realRoot / "projects" / "demo" / ".stand" / "docs")
      os.makeDir.all(realRoot / "plugins" / "sample-plugin")
      os.makeDir.all(realRoot / "profile-db")
      os.makeDir.all(realRoot / "skills")
      os.makeDir.all(realRoot / "secrets")
      os.makeDir.all(outDir)
      os.makeDir.all(extSkill)

      val sessionPayload = """{"role":"user","content":"junction-session-msg"}""" + "\n"
      val projectDocPayload = "# Demo Vault\n[[index]]\n"
      val pluginPayload = """{"name":"sample-plugin","version":"1.0.0"}"""
      val profilePayload = "# K1\nTest profile memory\n"
      val skillPayload = "# Linked Skill\n"
      val secretPlaintext = "sk-never-leak-plaintext-99887766"

      os.write.over(realRoot / "device.json", """{"deviceId":"dev-junc-1"}""")
      os.write.over(realRoot / "sessions" / "sess-j1.jsonl", sessionPayload)
      os.write.over(
        realRoot / "projects" / "demo" / "project.json",
        """{"name":"demo","device":"self","workspace":"D:/tmp/demo"}"""
      )
      os.write.over(realRoot / "projects" / "demo" / ".stand" / "docs" / "notes.md", projectDocPayload)
      os.write.over(realRoot / "plugins" / "sample-plugin" / "plugin.json", pluginPayload)
      os.write.over(realRoot / "profile-db" / "K1.md", profilePayload)
      os.write.over(realRoot / "secrets" / "api-key", secretPlaintext)
      os.write.over(extSkill / "SKILL.md", skillPayload)

      // Create a junction (Windows) or symlink (Unix) for both dataRoot and a subdirectory
      val isWin = System.getProperty("os.name", "").toLowerCase.contains("win")
      val junctionRoot = tmp / "junction-data"
      val linkedSkillDir = realRoot / "skills" / "linked-skill"
      if isWin then
        os.proc("cmd", "/c", "mklink", "/J", junctionRoot.toString, realRoot.toString).call(check = true)
        os.proc("cmd", "/c", "mklink", "/J", linkedSkillDir.toString, extSkill.toString).call(check = true)
      else
        Files.createSymbolicLink(junctionRoot.toNIO, realRoot.toNIO)
        Files.createSymbolicLink(linkedSkillDir.toNIO, extSkill.toNIO)

      (for
        (ctx, _) <- mkCtx(junctionRoot)
        routes = MigrationRoutes.routes(ctx, () => junctionRoot)
        // 1. GET /migration/status
        (stStatus, jStatus) <- getJson(routes, "/migration/status")
        _ = assertEquals(stStatus, Status.Ok)
        _ = assertEquals(jStatus.hcursor.get[Option[String]]("packError"), Right(None))
        statusCats = jStatus.hcursor.downField("categories").as[List[Json]].getOrElse(Nil)
        _ = assert(statusCats.nonEmpty, s"Expected non-empty categories in /migration/status, got: ${jStatus.noSpaces}")
        statusTotalBytes = statusCats.flatMap(_.hcursor.get[Long]("totalBytes").toOption).sum
        _ = assert(statusTotalBytes > 0L, s"Expected totalBytes > 0 in /migration/status, got $statusTotalBytes")
        _ = assert(
          !jStatus.noSpaces.contains(secretPlaintext),
          "Secret plaintext must never appear in /migration/status"
        )

        // 2. POST /migration/pack (dryRun = true)
        (stDry, jDry) <- postJson(
          routes,
          "/migration/pack",
          Json.obj("dryRun" -> true.asJson, "allSessions" -> false.asJson, "retentionDays" -> 30.asJson)
        )
        _ = assertEquals(stDry, Status.Ok)
        _ = assertEquals(jDry.hcursor.get[Boolean]("ok"), Right(true))
        dryCats = jDry.hcursor.downField("categories").as[List[Json]].getOrElse(Nil)
        dryInv = jDry.hcursor.downField("inventory").as[List[Json]].getOrElse(Nil)
        _ = assert(dryCats.nonEmpty, "Expected non-empty categories in dryRun preview")
        _ = assert(dryInv.exists(_.hcursor.get[String]("name").contains("skills")), "Expected skills in inventory")
        drySkillBytes = dryInv
          .find(_.hcursor.get[String]("name").contains("skills"))
          .flatMap(_.hcursor.get[Long]("totalBytes").toOption)
          .getOrElse(0L)
        _ = assert(
          drySkillBytes >= skillPayload.getBytes("UTF-8").length,
          s"Junctioned skill should be counted, got $drySkillBytes"
        )
        _ = assert(!jDry.noSpaces.contains(secretPlaintext), "Secret plaintext must never appear in dryRun preview")

        // 3. POST /migration/pack (dryRun = false) -> unpack & verify bytes + zero secret leakage
        (stPack, jPack) <- postJson(
          routes,
          "/migration/pack",
          Json.obj(
            "dryRun" -> false.asJson,
            "allSessions" -> false.asJson,
            "passphrase" -> TestPass.asJson,
            "outputDir" -> outDir.toString.asJson
          )
        )
        _ = assertEquals(stPack, Status.Ok)
        _ = assertEquals(jPack.hcursor.get[Boolean]("ok"), Right(true))
        outPath = os.Path(jPack.hcursor.get[String]("outputPath").toOption.get)
        _ = assert(os.isFile(outPath) && os.size(outPath) > 0L, "Exported tar.gz must exist and be non-empty")

        extractedDir = tmp / "extracted"
        extractedPaths = nebflow.core.migration.TarGzArchive.extractTo(outPath, extractedDir)
        _ = assert(extractedPaths.contains("manifest.json"), "Archive must contain manifest.json")
        _ = assert(extractedPaths.contains("secrets.enc"), "Archive must contain encrypted secrets.enc")
        _ = assert(
          extractedPaths.contains("skills/linked-skill/SKILL.md"),
          "Archive must include junctioned skill file"
        )
        _ = assertEquals(os.read(extractedDir / "skills" / "linked-skill" / "SKILL.md"), skillPayload)
        _ = assertEquals(os.read(extractedDir / "plugins" / "sample-plugin" / "plugin.json"), pluginPayload)
        _ = assertEquals(os.read(extractedDir / "profile-db" / "K1.md"), profilePayload)

        // Verify manifest item byte sizes match extracted files 100% and zero plaintext secret anywhere in extracted files
        manifestJson = io.circe.parser.parse(os.read(extractedDir / "manifest.json")).toOption.get
        manifestItems = manifestJson.hcursor.downField("items").as[List[Json]].getOrElse(Nil)
        _ = manifestItems.foreach { item =>
          val ap = item.hcursor.get[String]("archivePath").toOption.get
          val sz = item.hcursor.get[Long]("sizeBytes").toOption.get
          val f = extractedDir / os.SubPath(ap)
          assert(os.isFile(f), s"Extracted archive missing manifest item $ap")
          assertEquals(os.size(f), sz, s"Byte size mismatch for $ap")
        }
        _ = extractedPaths.foreach { rel =>
          if rel != "secrets.enc" then
            val f = extractedDir / os.SubPath(rel)
            if os.isFile(f) then
              val txt = os.read(f)
              assert(!txt.contains(secretPlaintext), s"Secret plaintext leaked in archive entry $rel")
        }
      yield ()).guarantee(IO.blocking {
        if isWin then
          scala.util.Try(os.proc("cmd", "/c", "rmdir", junctionRoot.toString).call(check = false))
          scala.util.Try(os.proc("cmd", "/c", "rmdir", linkedSkillDir.toString).call(check = false))
        else
          scala.util.Try(Files.deleteIfExists(junctionRoot.toNIO))
          scala.util.Try(Files.deleteIfExists(linkedSkillDir.toNIO))
        ()
      })
    }
  }

end DataPackRoutesSpec
