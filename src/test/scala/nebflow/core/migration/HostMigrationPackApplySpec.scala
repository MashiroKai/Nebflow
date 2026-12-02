package nebflow.core.migration

import io.circe.Json
import io.circe.syntax.*
import munit.FunSuite
import nebflow.core.RecallEngine
import nebflow.shared.SessionMeta
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.attribute.FileTime

class HostMigrationPackApplySpec extends FunSuite:

  private def withTempDir(prefix: String)(f: os.Path => Unit): Unit =
    val dir = os.Path(Files.createTempDirectory(prefix))
    try f(dir)
    finally os.remove.all(dir)

  private def setupFixtureSource(srcRoot: os.Path, wsDir: os.Path, nowMs: Long): Unit =
    os.makeDir.all(srcRoot / "projects" / "alpha" / ".stand" / "docs")
    os.makeDir.all(srcRoot / "sessions")
    os.makeDir.all(srcRoot / "secrets")
    os.makeDir.all(srcRoot / "history")
    os.makeDir.all(srcRoot / "search-index")
    os.makeDir.all(srcRoot / "tasks")

    os.write(srcRoot / "device.json", """{"deviceId":"old-host-uuid-1111","deviceName":"OLD-HOST"}""")
    os.write(
      srcRoot / "projects" / "alpha" / "project.json",
      Json.obj(
        "device" -> "old-host-uuid-1111".asJson,
        "name" -> "alpha".asJson,
        "workspace" -> wsDir.toString.asJson
      ).noSpaces
    )
    os.write(srcRoot / "projects" / "alpha" / ".stand" / "docs" / "notes.md", "# Alpha Vault\n[[index]]\n")

    // Secret file (value must NEVER enter the migration bundle)
    os.write(srcRoot / "secrets" / "openai-key.secret", "sk-super-secret-value-never-pack")
    os.write(srcRoot / "secrets" / "openai-key.meta.json", """{"name":"openai-key","purpose":"LLM API","updatedAt":1700000000000}""")

    // Excluded heavy caches
    os.write(srcRoot / "history" / "snap.bin", "history-snapshot")
    os.write(srcRoot / "search-index" / "chat.db", "rebuildable-index")
    os.write(srcRoot / "tasks-v2.json", """{"tasks":[]}""")

    // Sessions: 1 main (resident), 1 ask (resident), 1 recent delegate (2d), 1 expired node (10d), 1 orphan UUID
    val mainMeta = SessionMeta(
      id = "main-1",
      name = "Main Session",
      createdAt = nowMs - 20L * SessionRetentionPolicy.MillisPerDay,
      updatedAt = nowMs - 1L * SessionRetentionPolicy.MillisPerDay,
      hasUnread = false
    )
    os.write(srcRoot / "sessions" / "_index.json", List(mainMeta).asJson.noSpaces)
    os.write(
      srcRoot / "sessions" / "main-1.json",
      """[{"role":"user","content":"Remember the migration keyword phoenix-token-99"}]"""
    )
    os.write(srcRoot / "sessions" / "ask-deadbeef.json", """[{"role":"user","content":"ask question"}]""")

    val recentPath = srcRoot / "sessions" / "delegate-recent.json"
    os.write(recentPath, """[{"role":"assistant","content":"recent delegate"}]""")
    Files.setLastModifiedTime(recentPath.toNIO, FileTime.fromMillis(nowMs - 2L * SessionRetentionPolicy.MillisPerDay))

    val expiredPath = srcRoot / "sessions" / "node-expired.json"
    os.write(expiredPath, """[{"role":"assistant","content":"expired node"}]""")
    Files.setLastModifiedTime(expiredPath.toNIO, FileTime.fromMillis(nowMs - 10L * SessionRetentionPolicy.MillisPerDay))

    val orphanPath = srcRoot / "sessions" / "550e8400-e29b-41d4-a716-446655440000.json"
    os.write(orphanPath, """[{"role":"user","content":"legacy orphan"}]""")
    Files.setLastModifiedTime(orphanPath.toNIO, FileTime.fromMillis(nowMs - 60L * SessionRetentionPolicy.MillisPerDay))

  test("S2/S3 E2E: pack (dry-run + real) -> apply to isolated dataRoot -> rebind device & recall searchable"):
    val nowMs = System.currentTimeMillis()
    withTempDir("hm-e2e-") { tmp =>
      val srcRoot = tmp / "src-data"
      val wsDir = tmp / "ws-alpha"
      val targetRoot = tmp / "target-data"
      val bundlePath = tmp / "migration.tar.gz"
      os.makeDir.all(wsDir)
      os.makeDir.all(targetRoot)
      os.write(targetRoot / "device.json", """{"deviceId":"new-host-uuid-2222","deviceName":"NEW-HOST"}""")

      setupFixtureSource(srcRoot, wsDir, nowMs)

      // 1. Dry-run pack does not write archive
      val dryRes = HostMigrationPack.run(
        srcRoot,
        HostMigrationPack.PackOptions(outputPath = bundlePath, dryRun = true, nowMs = nowMs)
      )
      assert(dryRes.isRight, s"dry-run failed: $dryRes")
      assert(!os.exists(bundlePath), "dry-run must not write bundle file")
      val dryManifest = dryRes.toOption.get.manifest
      assertEquals(dryManifest.sessionStats.residentCount, 2)
      assertEquals(dryManifest.sessionStats.ephemeralIncludedCount, 1)
      assertEquals(dryManifest.sessionStats.ephemeralExcludedCount, 1)
      assertEquals(dryManifest.sessionStats.orphanCount, 1)

      // 2. Real pack
      val packRes = HostMigrationPack.run(
        srcRoot,
        HostMigrationPack.PackOptions(outputPath = bundlePath, dryRun = false, nowMs = nowMs)
      )
      assert(packRes.isRight, s"pack failed: $packRes")
      assert(os.isFile(bundlePath))

      // Verify archive contents: no secret value, no device.json, no expired node, no history/search-index
      val inspectDir = tmp / "inspect"
      val extractedPaths = TarGzArchive.extractTo(bundlePath, inspectDir)
      assert(!extractedPaths.contains("device.json"))
      assert(!extractedPaths.exists(_.startsWith("secrets/")))
      assert(!extractedPaths.exists(_.startsWith("history/")))
      assert(!extractedPaths.exists(_.startsWith("search-index/")))
      assert(!extractedPaths.contains("sessions/node-expired.json"))
      assert(extractedPaths.contains("sessions/delegate-recent.json"))
      assert(extractedPaths.contains("sessions/550e8400-e29b-41d4-a716-446655440000.json"))
      val allText = extractedPaths.map(p => new String(Files.readAllBytes((inspectDir / os.RelPath(p)).toNIO), StandardCharsets.UTF_8)).mkString("\n")
      assert(!allText.contains("sk-super-secret-value-never-pack"), "Secret value must never enter bundle")

      // 3. Apply to isolated targetRoot with rebindSelf=true
      val applyRes = HostMigrationApply.run(
        targetRoot,
        HostMigrationApply.ApplyOptions(
          bundlePath = bundlePath,
          rebindSelf = true,
          targetDeviceId = Some("new-host-uuid-2222")
        )
      )
      assert(applyRes.isRight, s"apply failed: $applyRes")
      val ar = applyRes.toOption.get
      assert(ar.createdCount > 0)
      assertEquals(ar.reboundProjects, List("alpha"))
      assert(os.read(targetRoot / "device.json").contains("new-host-uuid-2222"))
      assert(os.read(targetRoot / "projects" / "alpha" / "project.json").contains("new-host-uuid-2222"))

      // 4. Applied main session is searchable via RecallEngine
      val hits = RecallEngine.search(targetRoot, "phoenix-token-99", RecallEngine.SearchOpts(readonly = true))
      assert(hits.nonEmpty, "Applied main session must be searchable in memory-db")

      // 5. Idempotent re-apply without --overwrite succeeds with 0 creates/conflicts
      val reapplyRes = HostMigrationApply.run(
        targetRoot,
        HostMigrationApply.ApplyOptions(bundlePath = bundlePath, rebindSelf = false)
      )
      assert(reapplyRes.isRight, s"idempotent re-apply failed: $reapplyRes")
      assertEquals(reapplyRes.toOption.get.createdCount, 0)
      assertEquals(reapplyRes.toOption.get.conflicts, Nil)
    }

  test("S2: --all-sessions escape hatch includes expired ephemeral sessions"):
    val nowMs = System.currentTimeMillis()
    withTempDir("hm-all-sess-") { tmp =>
      val srcRoot = tmp / "src"
      val wsDir = tmp / "ws"
      val bundlePath = tmp / "all.tar.gz"
      os.makeDir.all(wsDir)
      setupFixtureSource(srcRoot, wsDir, nowMs)

      val res = HostMigrationPack.run(
        srcRoot,
        HostMigrationPack.PackOptions(outputPath = bundlePath, allSessions = true, nowMs = nowMs)
      )
      assert(res.isRight)
      val outDir = tmp / "out"
      val paths = TarGzArchive.extractTo(bundlePath, outDir)
      assert(paths.contains("sessions/node-expired.json"))
    }

  test("negative control: apply conflict without --overwrite aborts and never overwrites target"):
    val nowMs = System.currentTimeMillis()
    withTempDir("hm-conflict-") { tmp =>
      val srcRoot = tmp / "src"
      val wsDir = tmp / "ws"
      val targetRoot = tmp / "target"
      val bundlePath = tmp / "bundle.tar.gz"
      os.makeDir.all(wsDir)
      os.makeDir.all(targetRoot)
      setupFixtureSource(srcRoot, wsDir, nowMs)

      assert(HostMigrationPack.run(srcRoot, HostMigrationPack.PackOptions(bundlePath, nowMs = nowMs)).isRight)
      os.write(targetRoot / "tasks-v2.json", """{"tasks":["local-existing"]}""")

      val res = HostMigrationApply.run(targetRoot, HostMigrationApply.ApplyOptions(bundlePath = bundlePath, overwrite = false))
      assert(res.isLeft, "Conflict without --overwrite must fail")
      assert(res.left.toOption.get.contains("tasks-v2.json"))
      assertEquals(os.read(targetRoot / "tasks-v2.json"), """{"tasks":["local-existing"]}""")
    }

  test("negative control: mid-apply failure rolls back both created and overwritten files"):
    val nowMs = System.currentTimeMillis()
    withTempDir("hm-rollback-") { tmp =>
      val srcRoot = tmp / "src"
      val wsDir = tmp / "ws"
      val targetRoot = tmp / "target"
      val bundlePath = tmp / "bundle.tar.gz"
      os.makeDir.all(wsDir)
      os.makeDir.all(targetRoot)
      setupFixtureSource(srcRoot, wsDir, nowMs)

      assert(HostMigrationPack.run(srcRoot, HostMigrationPack.PackOptions(bundlePath, nowMs = nowMs)).isRight)
      os.write(targetRoot / "tasks-v2.json", """{"tasks":["pre-existing-before-rollback"]}""")

      val res = HostMigrationApply.run(
        targetRoot,
        HostMigrationApply.ApplyOptions(
          bundlePath = bundlePath,
          overwrite = true,
          onBeforeFinishHook = () => throw new RuntimeException("simulated-crash-mid-apply")
        )
      )
      assert(res.isLeft)
      assertEquals(os.read(targetRoot / "tasks-v2.json"), """{"tasks":["pre-existing-before-rollback"]}""")
      assert(!os.exists(targetRoot / "sessions" / "_index.json"), "Newly created files must be rolled back")
    }

  test("S3 recovery: reclaimLocalProjects rebinds only projects whose workspace exists locally"):
    withTempDir("hm-reclaim-") { tmp =>
      val dataRoot = tmp / "data"
      val localWs = tmp / "real-local-ws"
      val missingWs = tmp / "non-existent-remote-ws"
      os.makeDir.all(localWs)
      os.makeDir.all(dataRoot / "projects" / "local-proj")
      os.makeDir.all(dataRoot / "projects" / "remote-proj")

      os.write(
        dataRoot / "projects" / "local-proj" / "project.json",
        Json.obj("device" -> "old-uuid".asJson, "name" -> "local-proj".asJson, "workspace" -> localWs.toString.asJson).noSpaces
      )
      os.write(
        dataRoot / "projects" / "remote-proj" / "project.json",
        Json.obj("device" -> "other-uuid".asJson, "name" -> "remote-proj".asJson, "workspace" -> missingWs.toString.asJson).noSpaces
      )

      val res = HostMigrationApply.reclaimLocalProjects(dataRoot, "new-self-uuid")
      assertEquals(res, Right(List("local-proj")))
      assert(os.read(dataRoot / "projects" / "local-proj" / "project.json").contains("new-self-uuid"))
      assert(os.read(dataRoot / "projects" / "remote-proj" / "project.json").contains("other-uuid"))
    }

end HostMigrationPackApplySpec
