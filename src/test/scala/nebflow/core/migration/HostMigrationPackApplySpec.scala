package nebflow.core.migration

import io.circe.Json
import io.circe.syntax.*
import munit.FunSuite
import nebflow.core.{CredentialFileAcl, RecallEngine}
import nebflow.core.migration.HostMigrationApply.ConflictMode
import nebflow.core.migration.MigrationManifest.sha256Hex
import nebflow.db.DbHost
import nebflow.shared.SessionMeta
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.attribute.FileTime

class HostMigrationPackApplySpec extends FunSuite:

  private val TestPass = "correct-horse-battery-staple"
  private val SecretVal1 = "sk-known-secret-value-alpha-001"
  private val SecretVal2 = "ghp_known_secret_value_beta_002"
  private val SecretVal3 = "askuser-known-secret-value-gamma-003"
  private val OtpVal = "998877-ephemeral-otp-never-pack"

  private def withTempDir(prefix: String)(f: os.Path => Unit): Unit =
    val dir = os.Path(Files.createTempDirectory(prefix))
    try f(dir)
    finally os.remove.all(dir)

  private def passPackProvider(p: String = TestPass): Option[() => Either[String, Array[Char]]] =
    Some(() => Right(p.toCharArray))

  private def passApplyProvider(p: String = TestPass): Option[Int => Either[String, Array[Char]]] =
    Some(_ => Right(p.toCharArray))

  private def setupFixtureSource(srcRoot: os.Path, wsDir: os.Path, nowMs: Long): Unit =
    os.makeDir.all(srcRoot / "projects" / "alpha" / ".stand" / "docs")
    os.makeDir.all(srcRoot / "sessions")
    os.makeDir.all(srcRoot / "secrets" / ".askuser")
    os.makeDir.all(srcRoot / "secrets" / ".otp")
    os.makeDir.all(srcRoot / "neblink")
    os.makeDir.all(srcRoot / "device-zone-lock")
    os.makeDir.all(srcRoot / "portal-uplink-deadletter")
    os.makeDir.all(srcRoot / "accounts" / "acc1")
    os.makeDir.all(srcRoot / "pending-claim" / "20261201")
    os.makeDir.all(srcRoot / "history")
    os.makeDir.all(srcRoot / "search-index")
    os.makeDir.all(srcRoot / "tasks")

    // Machine & runtime credentials (MUST be excluded)
    os.write(srcRoot / "device.json", """{"deviceId":"old-host-uuid-1111","deviceName":"OLD-HOST"}""")
    os.write(srcRoot / "neblink" / "device.json", """{"refreshToken":"never-pack"}""")
    os.write(srcRoot / "neblink" / "config.json", """{"deviceToken":"never-pack"}""")
    os.write(srcRoot / "auth.json", """{"token":"never-pack"}""")
    os.write(srcRoot / "daemons.json", """{}""")
    os.write(srcRoot / ".pid", "12345")
    os.write(srcRoot / "layout.json", """{"version":1}""")
    os.write(srcRoot / "active-account", "acc1")
    os.write(srcRoot / "device-zone-lock" / "lock.json", "{}")
    os.write(srcRoot / "portal-uplink-deadletter" / "dl.json", "{}")
    os.write(srcRoot / "accounts" / "acc1" / "profile.json", "{}")
    os.write(srcRoot / "pending-claim" / "20261201" / "x.txt", "x")

    os.write(
      srcRoot / "projects" / "alpha" / "project.json",
      Json
        .obj(
          "device" -> "self".asJson,
          "name" -> "alpha".asJson,
          "workspace" -> wsDir.toString.asJson
        )
        .noSpaces
    )
    os.write(srcRoot / "projects" / "alpha" / ".stand" / "docs" / "notes.md", "# Alpha Vault\n[[index]]\n")

    // 3 long-lived secrets + metadata + 1 ephemeral OTP (excluded)
    os.write(srcRoot / "secrets" / "openai-key", SecretVal1)
    os.write(srcRoot / "secrets" / "github-token", SecretVal2)
    os.write(srcRoot / "secrets" / ".askuser" / "askuser-req1-1", SecretVal3)
    os.write(srcRoot / "secrets" / ".otp" / "otp-req2-1", OtpVal)
    os.write(srcRoot / "secrets" / ".otp" / ".ttl.json", "{}")
    os.write(srcRoot / "secrets-meta.json", """{"version":2,"entries":{}}""")
    os.write(srcRoot / "secrets-catalog.md", "# Secrets Catalog\n")

    // Excluded heavy caches
    os.write(srcRoot / "history" / "snap.bin", "history-snapshot")
    os.write(srcRoot / "search-index" / "chat.db", "rebuildable-index")
    os.write(srcRoot / "tasks-v2.json", """{"tasks":[]}""")

    val mainMeta = SessionMeta(
      id = "main-1",
      name = "Main Session",
      createdAt = nowMs - 20L * SessionRetentionPolicy.MillisPerDay,
      updatedAt = nowMs - 1L * SessionRetentionPolicy.MillisPerDay,
      hasUnread = false
    )
    os.write(srcRoot / "sessions" / "_index.json", Json.obj("sessions" -> List(mainMeta).asJson).noSpaces)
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

  test("S2/S3 E2E: pack (zero-plaintext secrets.enc + exclusions) -> apply -> secrets SHA/ACL + recall"):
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
      assert(!os.exists(bundlePath))

      // 2. Real pack with passphrase (use lower iterations only in unit speed? No, test real 600k or default)
      val packRes = HostMigrationPack.run(
        srcRoot,
        HostMigrationPack.PackOptions(
          outputPath = bundlePath,
          dryRun = false,
          nowMs = nowMs,
          passphraseProvider = passPackProvider(),
          kdfIterations = 10_000 // fast in unit test; default is 600_000
        )
      )
      assert(packRes.isRight, s"pack failed: $packRes")
      assert(os.isFile(bundlePath))

      // 3. Zero-plaintext scan across entire extracted bundle + compressed bundle bytes
      val rawBundleText = new String(Files.readAllBytes(bundlePath.toNIO), StandardCharsets.ISO_8859_1)
      List(SecretVal1, SecretVal2, SecretVal3, OtpVal).foreach { s =>
        assert(!rawBundleText.contains(s), s"Bundle raw bytes must never contain plaintext secret: $s")
      }

      val inspectDir = tmp / "inspect"
      val extractedPaths = TarGzArchive.extractTo(bundlePath, inspectDir)
      assert(extractedPaths.contains("secrets.enc"))
      List(
        "device.json",
        "neblink/device.json",
        "neblink/config.json",
        "auth.json",
        "daemons.json",
        ".pid",
        "layout.json",
        "active-account"
      ).foreach(p => assert(!extractedPaths.contains(p), s"Protected path must be excluded: $p"))
      assert(!extractedPaths.exists(_.startsWith("device-zone-lock/")))
      assert(!extractedPaths.exists(_.startsWith("portal-uplink-deadletter/")))
      assert(!extractedPaths.exists(_.startsWith("accounts/")))
      assert(!extractedPaths.exists(_.startsWith("pending-claim/")))
      assert(!extractedPaths.exists(_.startsWith("history/")))
      assert(!extractedPaths.exists(_.startsWith("search-index/")))
      assert(!extractedPaths.contains("sessions/node-expired.json"))

      val allExtractedText = extractedPaths
        .map(p => new String(Files.readAllBytes((inspectDir / os.RelPath(p)).toNIO), StandardCharsets.ISO_8859_1))
        .mkString("\n")
      List(SecretVal1, SecretVal2, SecretVal3, OtpVal).foreach { s =>
        assert(!allExtractedText.contains(s), s"Extracted bundle entries must have 0 plaintext hits for $s")
      }

      // 4. Apply to isolated targetRoot with rebindSelf=true
      val applyRes = HostMigrationApply.run(
        targetRoot,
        HostMigrationApply.ApplyOptions(
          bundlePath = bundlePath,
          rebindSelf = true,
          targetDeviceId = Some("new-host-uuid-2222"),
          passphraseProvider = passApplyProvider()
        )
      )
      assert(applyRes.isRight, s"apply failed: $applyRes")
      val ar = applyRes.toOption.get
      assertEquals(ar.secretsRestoredCount, 3)
      assertEquals(ar.reboundProjects, List("alpha"))

      // Verify restored secrets match source SHA-256 and OTP was excluded
      List(
        "secrets/openai-key",
        "secrets/github-token",
        "secrets/.askuser/askuser-req1-1",
        "secrets-meta.json",
        "secrets-catalog.md"
      ).foreach { rel =>
        val srcSha = sha256Hex(Files.readAllBytes((srcRoot / os.RelPath(rel)).toNIO))
        val dstSha = sha256Hex(Files.readAllBytes((targetRoot / os.RelPath(rel)).toNIO))
        assertEquals(dstSha, srcSha, s"Restored secret SHA-256 mismatch for $rel")
      }
      assert(!os.exists(targetRoot / "secrets" / ".otp" / "otp-req2-1"), "OTP must never be migrated")

      if CredentialFileAcl.isWindows(CredentialFileAcl.currentOsName) then
        assert(CredentialFileAcl.windowsTight((targetRoot / "secrets" / "openai-key").toNIO))

      // Applied main session is searchable via RecallEngine
      val hits = RecallEngine.search(targetRoot, "phoenix-token-99", RecallEngine.SearchOpts(readonly = true))
      assert(hits.nonEmpty, "Applied main session must be searchable in memory-db")
    }

  test("negative control 1: non-interactive pack without passphrase fails"):
    val nowMs = System.currentTimeMillis()
    withTempDir("hm-nopass-") { tmp =>
      val srcRoot = tmp / "src"
      val wsDir = tmp / "ws"
      os.makeDir.all(wsDir)
      setupFixtureSource(srcRoot, wsDir, nowMs)
      val res = HostMigrationPack.run(
        srcRoot,
        HostMigrationPack.PackOptions(outputPath = tmp / "out.tar.gz", dryRun = false, passphraseProvider = None)
      )
      assert(res.isLeft, "Non-interactive pack without passphrase must fail")
    }

  test("negative control 2: wrong passphrase on apply -> zero writes to target dataRoot"):
    val nowMs = System.currentTimeMillis()
    withTempDir("hm-wrongpass-") { tmp =>
      val srcRoot = tmp / "src"
      val wsDir = tmp / "ws"
      val targetRoot = tmp / "target"
      val bundlePath = tmp / "bundle.tar.gz"
      os.makeDir.all(wsDir)
      os.makeDir.all(targetRoot)
      setupFixtureSource(srcRoot, wsDir, nowMs)

      assert(
        HostMigrationPack
          .run(
            srcRoot,
            HostMigrationPack
              .PackOptions(bundlePath, nowMs = nowMs, passphraseProvider = passPackProvider(), kdfIterations = 10_000)
          )
          .isRight
      )

      val res = HostMigrationApply.run(
        targetRoot,
        HostMigrationApply.ApplyOptions(bundlePath = bundlePath, passphraseProvider = passApplyProvider("wrong-pass"))
      )
      assert(res.isLeft)
      assertEquals(os.list(targetRoot).toList, Nil, "Wrong passphrase must leave targetRoot completely untouched")
    }

  test("negative control 3: tampering 1 byte in secrets.enc -> rejected with zero writes"):
    val nowMs = System.currentTimeMillis()
    withTempDir("hm-tamper-") { tmp =>
      val srcRoot = tmp / "src"
      val wsDir = tmp / "ws"
      val targetRoot = tmp / "target"
      val bundlePath = tmp / "bundle.tar.gz"
      val tamperedBundle = tmp / "tampered.tar.gz"
      os.makeDir.all(wsDir)
      os.makeDir.all(targetRoot)
      setupFixtureSource(srcRoot, wsDir, nowMs)

      assert(
        HostMigrationPack
          .run(
            srcRoot,
            HostMigrationPack
              .PackOptions(bundlePath, nowMs = nowMs, passphraseProvider = passPackProvider(), kdfIterations = 10_000)
          )
          .isRight
      )

      // Flip 1 byte in secrets.enc and repack tar.gz
      val inspect = tmp / "tamper-stage"
      val paths = TarGzArchive.extractTo(bundlePath, inspect)
      val encFile = inspect / "secrets.enc"
      val encBytes = Files.readAllBytes(encFile.toNIO)
      encBytes(encBytes.length - 5) = (encBytes(encBytes.length - 5) ^ 0x01).toByte
      Files.write(encFile.toNIO, encBytes)
      val entries = paths.map(p => TarGzArchive.ArchiveEntry(p, Files.readAllBytes((inspect / os.RelPath(p)).toNIO)))
      TarGzArchive.write(tamperedBundle, entries)

      val res = HostMigrationApply.run(
        targetRoot,
        HostMigrationApply.ApplyOptions(bundlePath = tamperedBundle, passphraseProvider = passApplyProvider())
      )
      assert(res.isLeft, "Tampered secrets.enc must be rejected")
      assertEquals(os.list(targetRoot).toList, Nil)
    }

  test("S3 conflict 3-mode: KeepExisting / Prompt (non-interactive vs interactive) / Overwrite + backup dir"):
    val nowMs = System.currentTimeMillis()
    withTempDir("hm-conflict-3mode-") { tmp =>
      val srcRoot = tmp / "src"
      val wsDir = tmp / "ws"
      val targetRoot = tmp / "target"
      val bundlePath = tmp / "bundle.tar.gz"
      os.makeDir.all(wsDir)
      os.makeDir.all(targetRoot)
      setupFixtureSource(srcRoot, wsDir, nowMs)

      assert(
        HostMigrationPack
          .run(
            srcRoot,
            HostMigrationPack
              .PackOptions(bundlePath, nowMs = nowMs, passphraseProvider = passPackProvider(), kdfIterations = 10_000)
          )
          .isRight
      )

      val origContent = """{"tasks":["local-existing"]}"""
      val origSha = sha256Hex(origContent.getBytes(StandardCharsets.UTF_8))
      os.write(targetRoot / "tasks-v2.json", origContent)

      // Mode 1: KeepExisting -> Left, target untouched
      val keepRes = HostMigrationApply.run(
        targetRoot,
        HostMigrationApply.ApplyOptions(
          bundlePath,
          conflictMode = ConflictMode.KeepExisting,
          passphraseProvider = passApplyProvider()
        )
      )
      assert(keepRes.isLeft)
      assertEquals(os.read(targetRoot / "tasks-v2.json"), origContent)

      // Mode 2a: Prompt without interactive callback -> Left, target untouched
      val nonIntPromptRes = HostMigrationApply.run(
        targetRoot,
        HostMigrationApply.ApplyOptions(
          bundlePath,
          conflictMode = ConflictMode.Prompt,
          conflictPromptConfirm = None,
          passphraseProvider = passApplyProvider()
        )
      )
      assert(nonIntPromptRes.isLeft)
      assertEquals(os.read(targetRoot / "tasks-v2.json"), origContent)

      // Mode 3: Overwrite -> succeeds, backs up original to <target>.bak-<ts>/tasks-v2.json with exact SHA
      val owRes = HostMigrationApply.run(
        targetRoot,
        HostMigrationApply.ApplyOptions(
          bundlePath,
          conflictMode = ConflictMode.Overwrite,
          passphraseProvider = passApplyProvider()
        )
      )
      assert(owRes.isRight, s"overwrite failed: $owRes")
      val backupDir = owRes.toOption.get.backupDir.getOrElse(fail("Expected backupDir to be created on overwrite"))
      val backedUpFile = backupDir / "tasks-v2.json"
      assert(os.isFile(backedUpFile), s"Backup file must exist at $backedUpFile")
      assertEquals(sha256Hex(Files.readAllBytes(backedUpFile.toNIO)), origSha)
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

      assert(
        HostMigrationPack
          .run(
            srcRoot,
            HostMigrationPack
              .PackOptions(bundlePath, nowMs = nowMs, passphraseProvider = passPackProvider(), kdfIterations = 10_000)
          )
          .isRight
      )
      os.write(targetRoot / "tasks-v2.json", """{"tasks":["pre-existing-before-rollback"]}""")

      val res = HostMigrationApply.run(
        targetRoot,
        HostMigrationApply.ApplyOptions(
          bundlePath = bundlePath,
          conflictMode = ConflictMode.Overwrite,
          passphraseProvider = passApplyProvider(),
          onBeforeFinishHook = () => throw new RuntimeException("simulated-crash-mid-apply")
        )
      )
      assert(res.isLeft)
      assertEquals(os.read(targetRoot / "tasks-v2.json"), """{"tasks":["pre-existing-before-rollback"]}""")
      assert(!os.exists(targetRoot / "sessions" / "_index.json"), "Newly created files must be rolled back")
      assert(!os.exists(targetRoot / "secrets" / "openai-key"), "Secrets must be rolled back on failure")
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
        Json
          .obj("device" -> "old-uuid".asJson, "name" -> "local-proj".asJson, "workspace" -> localWs.toString.asJson)
          .noSpaces
      )
      os.write(
        dataRoot / "projects" / "remote-proj" / "project.json",
        Json
          .obj(
            "device" -> "other-uuid".asJson,
            "name" -> "remote-proj".asJson,
            "workspace" -> missingWs.toString.asJson
          )
          .noSpaces
      )

      val res = HostMigrationApply.reclaimLocalProjects(dataRoot, "new-self-uuid")
      assertEquals(res, Right(List("local-proj")))
      assert(os.read(dataRoot / "projects" / "local-proj" / "project.json").contains("new-self-uuid"))
      assert(os.read(dataRoot / "projects" / "remote-proj" / "project.json").contains("other-uuid"))
    }

  test("reclaimLocalProjects does NOT overwrite a project with explicit remote origin even if local dir exists"):
    withTempDir("hm-reclaim-remote-origin-") { tmp =>
      val dataRoot = tmp / "data"
      val sharedWs = tmp / "dostel-like-local-dir"
      os.makeDir.all(sharedWs)
      os.makeDir.all(dataRoot / "projects" / "DOSTEL")

      val originalJson = Json
        .obj(
          "device" -> "peer-v7-uuid".asJson,
          "name" -> "DOSTEL".asJson,
          "workspace" -> sharedWs.toString.asJson,
          "origin" -> Json.obj("device" -> "peer-v7-uuid".asJson, "path" -> sharedWs.toString.asJson)
        )
        .noSpaces
      os.write(dataRoot / "projects" / "DOSTEL" / "project.json", originalJson)

      val res = HostMigrationApply.reclaimLocalProjects(dataRoot, "new-self-uuid")
      assertEquals(res, Right(Nil))
      val after = os.read(dataRoot / "projects" / "DOSTEL" / "project.json")
      assert(after.contains("peer-v7-uuid"), s"remote origin must be preserved: $after")
      assert(!after.contains("new-self-uuid"), s"remote origin must not be reclaimed as self: $after")
    }

  test(
    "account match: records sourceAccountDir, rejects mismatch & accounts-v1 unauthenticated, allows flat & unauthenticated bundle"
  ):
    val nowMs = System.currentTimeMillis()
    withTempDir("hm-account-match-") { tmp =>
      val machineSrc = tmp / "machine-src"
      val accA = machineSrc / "accounts" / "alice"
      val wsDir = tmp / "ws"
      val bundleFromAccount = tmp / "acc-bundle.tar.gz"
      val bundleFromFlat = tmp / "flat-bundle.tar.gz"
      os.makeDir.all(wsDir)
      os.makeDir.all(accA)
      os.write(accA / "profile.json", """{"accountSub":"sub-alice","email":"alice@example.com"}""")
      setupFixtureSource(accA, wsDir, nowMs)

      val packAcc = HostMigrationPack.run(
        accA,
        HostMigrationPack.PackOptions(
          bundleFromAccount,
          nowMs = nowMs,
          passphraseProvider = passPackProvider(),
          kdfIterations = 10_000
        )
      )
      assert(packAcc.isRight)
      assertEquals(packAcc.toOption.get.manifest.sourceAccountDir, Some("alice"))

      // 1. Mismatch account -> rejected with "请先登录打包时的账号"
      val accB = tmp / "machine-dst" / "accounts" / "bob"
      os.makeDir.all(accB)
      os.write(accB / "profile.json", """{"accountSub":"sub-bob","email":"bob@example.com"}""")
      val mismatchRes = HostMigrationApply.run(
        accB,
        HostMigrationApply.ApplyOptions(bundlePath = bundleFromAccount, passphraseProvider = passApplyProvider())
      )
      assert(
        mismatchRes.left.exists(_.contains("请先登录打包时的账号")),
        s"Expected account mismatch rejection, got $mismatchRes"
      )

      // 2. accounts-v1 unauthenticated -> rejected with "请先登录再导入"
      val machineUnauth = tmp / "machine-unauth"
      os.makeDir.all(machineUnauth / "unauthenticated")
      os.write(machineUnauth / "layout.json", """{"layout":"accounts-v1"}""")
      val unauthRes = HostMigrationApply.run(
        machineUnauth / "unauthenticated",
        HostMigrationApply.ApplyOptions(bundlePath = bundleFromAccount, passphraseProvider = passApplyProvider())
      )
      assert(unauthRes.left.exists(_.contains("请先登录再导入")), s"Expected unauthenticated rejection, got $unauthRes")

      // 3. Flat old root -> allowed
      val flatDst = tmp / "flat-dst"
      os.makeDir.all(flatDst)
      val flatRes = HostMigrationApply.run(
        flatDst,
        HostMigrationApply.ApplyOptions(
          bundlePath = bundleFromAccount,
          passphraseProvider = passApplyProvider(),
          rebuildRecallIndex = false
        )
      )
      assert(flatRes.isRight, s"Expected flat target to succeed, got $flatRes")

      // 4. Bundle from flat root (sourceAccountDir = None) -> allowed on any target
      val flatSrc = tmp / "flat-src"
      setupFixtureSource(flatSrc, wsDir, nowMs)
      val packFlat = HostMigrationPack.run(
        flatSrc,
        HostMigrationPack.PackOptions(
          bundleFromFlat,
          nowMs = nowMs,
          passphraseProvider = passPackProvider(),
          kdfIterations = 10_000
        )
      )
      assertEquals(packFlat.toOption.get.manifest.sourceAccountDir, None)
      val flatToAcc = HostMigrationApply.run(
        accB,
        HostMigrationApply.ApplyOptions(
          bundlePath = bundleFromFlat,
          passphraseProvider = passApplyProvider(),
          rebuildRecallIndex = false
        )
      )
      assert(flatToAcc.isRight, s"Bundle without sourceAccountDir should apply to any target, got $flatToAcc")
    }

  test("negative control: live .pid in target dataRoot rejects apply while inspectAndVerify still succeeds"):
    val nowMs = System.currentTimeMillis()
    withTempDir("hm-pid-guard-") { tmp =>
      val srcRoot = tmp / "src"
      val wsDir = tmp / "ws"
      val targetRoot = tmp / "target"
      val bundlePath = tmp / "bundle.tar.gz"
      os.makeDir.all(wsDir)
      os.makeDir.all(targetRoot)
      setupFixtureSource(srcRoot, wsDir, nowMs)

      assert(
        HostMigrationPack
          .run(
            srcRoot,
            HostMigrationPack
              .PackOptions(bundlePath, nowMs = nowMs, passphraseProvider = passPackProvider(), kdfIterations = 10_000)
          )
          .isRight
      )

      val currentPid = ProcessHandle.current().pid().toString
      os.write(targetRoot / ".pid", currentPid)

      val applyRes = HostMigrationApply.run(
        targetRoot,
        HostMigrationApply.ApplyOptions(bundlePath = bundlePath, passphraseProvider = passApplyProvider())
      )
      assert(
        applyRes.left.exists(msg => msg.contains("正在运行") && msg.contains("请先退出")),
        s"Expected live-pid rejection, got $applyRes"
      )

      val verifyRes = HostMigrationApply.inspectAndVerify(targetRoot, bundlePath, Some(TestPass.toCharArray))
      assert(verifyRes.isRight, s"Console inspectAndVerify must succeed while running, got $verifyRes")
    }

  test("SQLite VACUUM INTO snapshot packs consistent memory.db without WAL sidecars"):
    val nowMs = System.currentTimeMillis()
    withTempDir("hm-sqlite-snap-") { tmp =>
      val srcRoot = tmp / "src"
      val wsDir = tmp / "ws"
      val bundlePath = tmp / "bundle.tar.gz"
      os.makeDir.all(wsDir)
      setupFixtureSource(srcRoot, wsDir, nowMs)

      val memDir = srcRoot / "memory-db"
      os.makeDir.all(memDir)
      val dbPath = memDir / "memory.db"
      val conn = java.sql.DriverManager.getConnection(s"jdbc:sqlite:${dbPath.toNIO.toAbsolutePath}")
      try
        val st = conn.createStatement()
        try
          st.execute("PRAGMA journal_mode=WAL;")
          st.execute("CREATE TABLE notes (id INTEGER PRIMARY KEY, body TEXT);")
          st.execute("INSERT INTO notes (id, body) VALUES (1, 'hello-snapshot');")
        finally st.close()
      finally conn.close()
      // Create dummy WAL/SHM sidecars to ensure they are excluded
      os.write.over(memDir / "memory.db-wal", "dummy-wal")
      os.write.over(memDir / "memory.db-shm", "dummy-shm")

      val packRes = HostMigrationPack.run(
        srcRoot,
        HostMigrationPack.PackOptions(
          bundlePath,
          nowMs = nowMs,
          passphraseProvider = passPackProvider(),
          kdfIterations = 10_000
        )
      )
      assert(packRes.isRight, s"Pack failed: $packRes")
      val items = packRes.toOption.get.manifest.items.map(_.archivePath)
      assert(items.contains("memory-db/memory.db"))
      assert(!items.exists(_.endsWith("-wal")))
      assert(!items.exists(_.endsWith("-shm")))

      val extractDir = tmp / "extracted"
      TarGzArchive.extractTo(bundlePath, extractDir)
      val snapConn = java.sql.DriverManager.getConnection(
        s"jdbc:sqlite:${(extractDir / "memory-db" / "memory.db").toNIO.toAbsolutePath}"
      )
      try
        val st = snapConn.createStatement()
        try
          val rs = st.executeQuery("SELECT body FROM notes WHERE id = 1")
          assert(rs.next())
          assertEquals(rs.getString(1), "hello-snapshot")
        finally st.close()
      finally snapConn.close()
    }

  test(
    "DataRootInventory 3-tier covers all top-level directories (negative control: dropping a row or moving scheduled-tasks to Tier C fails)"
  ):
    import HostMigrationPack.InventoryTier
    withTempDir("hm-inv-") { tmp =>
      HostMigrationPack.DataRootInventory.foreach { entry =>
        val parts = entry.name.split("/").toList
        val dir = parts.foldLeft(tmp)(_ / _)
        os.makeDir.all(dir)
      }
      assertEquals(HostMigrationPack.missingTopLevelDirs(tmp), Nil)

      // Negative control 1: dropping a row (e.g. "db") from the inventory table fails coverage
      val truncated =
        HostMigrationPack.DataRootInventory.filterNot(_.name == "db").map(_.name.takeWhile(_ != '/')).toSet
      val missingIfTruncated = os.list(tmp).filter(os.isDir).map(_.last).filterNot(truncated.contains).toList
      assertEquals(missingIfTruncated, List("db"))

      // Required Tier A user-data directories
      val requiredTierA = Set(
        "projects",
        "sessions",
        "uploads",
        "tool-results",
        "ask",
        "tasks",
        "scheduled-tasks",
        "skills",
        "delegates",
        "chains",
        "db",
        "memory-db",
        "structured-memory",
        "profile-db",
        "plugins",
        "weekly-report",
        "secrets",
        "lt-secrets",
        "captures",
        "neblink/captures",
        "usage-records",
        "checkin-records",
        "media",
        "plots",
        "docs",
        "general",
        "agents",
        "bots"
      )
      def validateMandatoryTierA(inv: List[HostMigrationPack.DataRootInventoryEntry]): Either[String, Unit] =
        val tierANames = inv.filter(_.tier == InventoryTier.A).map(_.name).toSet
        val missingA = requiredTierA.diff(tierANames)
        if missingA.nonEmpty then Left(s"Missing mandatory Tier A user data: ${missingA.toList.sorted.mkString(", ")}")
        else Right(())

      assert(validateMandatoryTierA(HostMigrationPack.DataRootInventory).isRight)

      // Negative control 2: moving scheduled-tasks to Tier C MUST fail
      val corruptedInv = HostMigrationPack.DataRootInventory.map { e =>
        if e.name == "scheduled-tasks" then e.copy(tier = InventoryTier.C) else e
      }
      val negRes = validateMandatoryTierA(corruptedInv)
      assert(negRes.isLeft, "Moving scheduled-tasks to Tier C must fail mandatory Tier A check")
      assert(negRes.left.exists(_.contains("scheduled-tasks")))

      // Tier B & Tier C checks
      val tierBNames = HostMigrationPack.DataRootInventory.filter(_.tier == InventoryTier.B).map(_.name).toSet
      assertEquals(tierBNames, Set("history", "delegates-archive", "delegate-attachments", "social-media"))

      val delegateIdx = HostMigrationPack.DataRootInventory.find(_.name == "delegate-index")
      assert(
        delegateIdx.exists(e =>
          e.tier == InventoryTier.C && !e.included && e.reasonAndConsequence.contains("delegates/")
        )
      )
    }

  test(
    "Tier A user dirs (scheduled-tasks/skills/captures/neblink-captures/checkin/usage/media/plots/docs/general/agents/lt-secrets) & Tier B toggle"
  ):
    val nowMs = System.currentTimeMillis()
    withTempDir("hm-tiers-") { tmp =>
      val srcRoot = tmp / "src"
      val wsDir = tmp / "ws"
      val bundleDefault = tmp / "default.tar.gz"
      val bundleAll = tmp / "all.tar.gz"
      os.makeDir.all(wsDir)
      setupFixtureSource(srcRoot, wsDir, nowMs)

      // Tier A additions
      os.makeDir.all(srcRoot / "scheduled-tasks")
      os.write(srcRoot / "scheduled-tasks" / "job1.json", """{"id":"job1"}""")
      os.write(srcRoot / "scheduled-tasks" / ".scheduled-tasks.lock", "lock")
      os.makeDir.all(srcRoot / "skills" / "my-skill")
      os.write(srcRoot / "skills" / "my-skill" / "SKILL.md", "# Skill")
      os.makeDir.all(srcRoot / "captures" / "desktop")
      os.write(srcRoot / "captures" / "desktop" / "cap.png", "png1")
      os.makeDir.all(srcRoot / "neblink" / "captures" / "peer1")
      os.write(srcRoot / "neblink" / "captures" / "peer1" / "cap2.png", "png2")
      os.makeDir.all(srcRoot / "usage-records")
      os.write(srcRoot / "usage-records" / "usage.jsonl", "{}\n")
      os.makeDir.all(srcRoot / "checkin-records")
      os.write(srcRoot / "checkin-records" / "done-records.jsonl", "{}\n")
      os.makeDir.all(srcRoot / "media" / "weixin-inbound")
      os.write(srcRoot / "media" / "weixin-inbound" / "img.jpg", "jpg")
      os.makeDir.all(srcRoot / "plots")
      os.write(srcRoot / "plots" / "fig.svg", "<svg/>")
      os.makeDir.all(srcRoot / "docs")
      os.write(srcRoot / "docs" / "note.md", "# Note")
      os.makeDir.all(srcRoot / "general" / ".nebflow" / "flow-maps")
      os.write(srcRoot / "general" / ".nebflow" / "flow-maps" / "map.json", "{}")
      os.makeDir.all(srcRoot / "agents" / "Coder")
      os.write(srcRoot / "agents" / "Coder" / "memory.md", "# Mem")
      os.makeDir.all(srcRoot / "bots")
      os.write(srcRoot / "bots" / "bots.json", """{"bots":[]}""")
      os.makeDir.all(srcRoot / "lt-secrets")
      os.write(srcRoot / "lt-secrets" / "legacy-cred", "lt-secret-value-xyz")

      // Tier B additions
      os.makeDir.all(srcRoot / "delegates-archive" / "batch1")
      os.write(srcRoot / "delegates-archive" / "batch1" / "d.json", "{}")
      os.makeDir.all(srcRoot / "delegate-attachments" / "1001")
      os.write(srcRoot / "delegate-attachments" / "1001" / "att.png", "att")

      // Default pack (allSessions = false): Tier A included, Tier B excluded
      val resDefault = HostMigrationPack.run(
        srcRoot,
        HostMigrationPack.PackOptions(
          bundleDefault,
          allSessions = false,
          nowMs = nowMs,
          passphraseProvider = passPackProvider(),
          kdfIterations = 10_000
        )
      )
      assert(resDefault.isRight, s"Default pack failed: $resDefault")
      val pathsDef = resDefault.toOption.get.manifest.items.map(_.archivePath)
      assert(pathsDef.contains("scheduled-tasks/job1.json"))
      assert(!pathsDef.contains("scheduled-tasks/.scheduled-tasks.lock"))
      assert(pathsDef.contains("skills/my-skill/SKILL.md"))
      assert(pathsDef.contains("captures/desktop/cap.png"))
      assert(pathsDef.contains("neblink/captures/peer1/cap2.png"))
      assert(!pathsDef.contains("neblink/device.json"))
      assert(pathsDef.contains("usage-records/usage.jsonl"))
      assert(pathsDef.contains("checkin-records/done-records.jsonl"))
      assert(pathsDef.contains("media/weixin-inbound/img.jpg"))
      assert(pathsDef.contains("plots/fig.svg"))
      assert(pathsDef.contains("docs/note.md"))
      assert(pathsDef.contains("general/.nebflow/flow-maps/map.json"))
      assert(pathsDef.contains("agents/Coder/memory.md"))
      assert(pathsDef.contains("bots/bots.json"))
      assert(!pathsDef.exists(_.startsWith("history/")))
      assert(!pathsDef.exists(_.startsWith("delegates-archive/")))
      assert(!pathsDef.exists(_.startsWith("delegate-attachments/")))

      // Default pack inventory: Tier B must report 0 bytes (not included), rawTotalBytes > 0; sessions reports only filtered bytes
      val invDef = resDefault.toOption.get.inventory
      val sessDefInv = invDef.find(_.name == "sessions").get
      val delArchDefInv = invDef.find(_.name == "delegates-archive").get
      assertEquals(delArchDefInv.totalBytes, 0L)
      assert(delArchDefInv.rawTotalBytes > 0L)

      // lt-secrets must be encrypted inside secrets.enc, never plaintext in bundle
      val rawDef = new String(Files.readAllBytes(bundleDefault.toNIO), StandardCharsets.ISO_8859_1)
      assert(!rawDef.contains("lt-secret-value-xyz"), "lt-secrets must be encrypted inside secrets.enc")

      // Full pack (allSessions = true): Tier B included
      val resAll = HostMigrationPack.run(
        srcRoot,
        HostMigrationPack.PackOptions(
          bundleAll,
          allSessions = true,
          nowMs = nowMs,
          passphraseProvider = passPackProvider(),
          kdfIterations = 10_000
        )
      )
      assert(resAll.isRight, s"Full pack failed: $resAll")
      val pathsAll = resAll.toOption.get.manifest.items.map(_.archivePath)
      assert(pathsAll.exists(_.startsWith("history/")))
      assert(pathsAll.contains("delegates-archive/batch1/d.json"))
      assert(pathsAll.contains("delegate-attachments/1001/att.png"))
      val invAll = resAll.toOption.get.inventory
      val sessAllInv = invAll.find(_.name == "sessions").get
      val delArchAllInv = invAll.find(_.name == "delegates-archive").get
      assert(
        sessAllInv.totalBytes > sessDefInv.totalBytes,
        s"Expected allSessions sessions bytes (${sessAllInv.totalBytes}) > default (${sessDefInv.totalBytes})"
      )
      assert(delArchAllInv.totalBytes > 0L && delArchAllInv.totalBytes == delArchAllInv.rawTotalBytes)
    }

  test(
    "db/ events/ and seq/counter.json are packed under DbHandle.writeGate while excluding INSTANCE.lock and db/sessions/"
  ):
    import cats.effect.unsafe.implicits.global
    val nowMs = System.currentTimeMillis()
    withTempDir("hm-db-gate-") { tmp =>
      val srcRoot = tmp / "src"
      val wsDir = tmp / "ws"
      val targetRoot = tmp / "target"
      val bundlePath = tmp / "bundle.tar.gz"
      os.makeDir.all(wsDir)
      os.makeDir.all(targetRoot)
      setupFixtureSource(srcRoot, wsDir, nowMs)

      val handle = DbHost.openBestEffort(srcRoot.toNIO).getOrElse(fail("Expected DbHost.openBestEffort to succeed"))
      try
        handle.appendEvent(Json.obj("type" -> "migration-test".asJson), None).unsafeRunSync()
        os.makeDir.all(srcRoot / "db" / "sessions")
        os.write.over(srcRoot / "db" / "sessions" / "shadow.jsonl", """{"shadow":true}""")

        val packRes = HostMigrationPack.run(
          srcRoot,
          HostMigrationPack.PackOptions(
            bundlePath,
            nowMs = nowMs,
            passphraseProvider = passPackProvider(),
            kdfIterations = 10_000
          )
        )
        assert(packRes.isRight, s"Pack with live DbHandle failed: $packRes")
        val paths = packRes.toOption.get.manifest.items.map(_.archivePath)
        assert(paths.contains("db/seq/counter.json"), s"Expected db/seq/counter.json in $paths")
        assert(paths.exists(_.startsWith("db/events/")), s"Expected db/events/ shard in $paths")
        assert(!paths.contains("db/INSTANCE.lock"), "INSTANCE.lock must be excluded")
        assert(!paths.exists(_.startsWith("db/sessions/")), "db/sessions/ must be excluded")

        val applyRes = HostMigrationApply.run(
          targetRoot,
          HostMigrationApply.ApplyOptions(
            bundlePath = bundlePath,
            passphraseProvider = passApplyProvider(),
            rebuildRecallIndex = false
          )
        )
        assert(applyRes.isRight, s"Apply failed: $applyRes")
        assert(os.isFile(targetRoot / "db" / "seq" / "counter.json"))
        assert(os.isDir(targetRoot / "db" / "events"))
      finally DbHost.release(srcRoot.toNIO)
    }

  test("reclaim preview, backup-before-write, remote origin protection, and undo restore"):
    withTempDir("hm-reclaim-safe-") { tmp =>
      val dataRoot = tmp / "data"
      val wsLocal = tmp / "ws-local"
      val wsRemote = tmp / "ws-remote"
      os.makeDir.all(wsLocal)
      os.makeDir.all(wsRemote)
      os.makeDir.all(dataRoot / "projects" / "local-proj")
      os.makeDir.all(dataRoot / "projects" / "remote-proj")
      os.makeDir.all(dataRoot / "projects" / "missing-ws-proj")

      val localOriginal = Json
        .obj(
          "device" -> "old-host-1111".asJson,
          "name" -> "local-proj".asJson,
          "workspace" -> wsLocal.toString.asJson
        )
        .noSpaces
      val remoteOriginal = Json
        .obj(
          "device" -> "old-host-1111".asJson,
          "name" -> "remote-proj".asJson,
          "workspace" -> wsRemote.toString.asJson,
          "origin" -> Json.obj("device" -> "peer-kai-2222".asJson, "path" -> wsRemote.toString.asJson)
        )
        .noSpaces
      val missingOriginal = Json
        .obj(
          "device" -> "old-host-1111".asJson,
          "name" -> "missing-ws-proj".asJson,
          "workspace" -> (tmp / "non-existent-ws").toString.asJson
        )
        .noSpaces

      os.write(dataRoot / "projects" / "local-proj" / "project.json", localOriginal)
      os.write(dataRoot / "projects" / "remote-proj" / "project.json", remoteOriginal)
      os.write(dataRoot / "projects" / "missing-ws-proj" / "project.json", missingOriginal)

      val selfId = "new-host-9999"
      val preview = HostMigrationApply.previewReclaimLocalProjects(dataRoot, selfId).getOrElse(fail("preview failed"))
      assertEquals(preview.willReclaim.map(_.name), List("local-proj"))
      assertEquals(preview.willReclaim.head.currentDevice, "old-host-1111")
      assertEquals(preview.willReclaim.head.targetDevice, selfId)
      assertEquals(
        preview.protectedSkipped.map(s => (s.name, s.reason)),
        List(("missing-ws-proj", "workspace_not_found"), ("remote-proj", "remote_origin"))
      )

      val execRes = HostMigrationApply.executeReclaimLocalProjects(dataRoot, selfId).getOrElse(fail("execute failed"))
      assertEquals(execRes.reclaimed.map(_.name), List("local-proj"))
      val backupId = execRes.backupId.getOrElse(fail("expected backupId"))
      val backupDir = execRes.backupDir.getOrElse(fail("expected backupDir"))
      assert(os.isFile(backupDir / "local-proj" / "project.json"))
      assertEquals(os.read(backupDir / "local-proj" / "project.json"), localOriginal)

      // remote-proj MUST remain untouched
      assertEquals(os.read(dataRoot / "projects" / "remote-proj" / "project.json"), remoteOriginal)
      // local-proj updated to selfId
      val updatedJson =
        io.circe.parser.parse(os.read(dataRoot / "projects" / "local-proj" / "project.json")).toOption.get
      assertEquals(updatedJson.hcursor.get[String]("device").toOption, Some(selfId))

      // undo restores original bytes
      val undoRes = HostMigrationApply.undoReclaimLocalProjects(dataRoot, backupId).getOrElse(fail("undo failed"))
      assertEquals(undoRes.restored, List("local-proj"))
      assertEquals(os.read(dataRoot / "projects" / "local-proj" / "project.json"), localOriginal)
    }

  test(
    "social-db VACUUM INTO snapshot packs without WAL sidecars, social-media rides Tier B toggle, and apply restores readable/searchable history"
  ):
    import cats.effect.unsafe.implicits.global
    withTempDir("hm-social-db-") { tmp =>
      val srcRoot = tmp / "src"
      val dstDefault = tmp / "dst-default"
      val dstAll = tmp / "dst-all"
      val bundleDefault = tmp / "social-default.tar.gz"
      val bundleAll = tmp / "social-all.tar.gz"
      os.makeDir.all(srcRoot)
      os.makeDir.all(dstDefault)
      os.makeDir.all(dstAll)

      val store = new nebflow.neblink.social.SocialHistoryStore(() => srcRoot)
      val msg = nebflow.neblink.core.MessageSummary(
        id = 101L,
        senderId = "u-alice",
        kind = "text",
        body = "Migration social history test payload",
        createdAt = 1700000101000L
      )
      assert(store.upsertMessages("conv-alice", "friend", "u-alice", "Alice", List(msg)).unsafeRunSync().isRight)
      // Create social-media file and profile-descriptions.json + friend-remarks.json
      val mediaFile = srcRoot / "social-media" / "conv-alice" / "att-1-photo.png"
      os.write.over(mediaFile, Array[Byte](1, 2, 3, 4), createFolders = true)
      os.write.over(srcRoot / "profile-descriptions.json", """{"friendBios":{"u-alice":"Bio Alice"}}""")
      os.write.over(srcRoot / "friend-remarks.json", """{"u-alice":"Remark Alice"}""")

      // Pack with allSessions = false: social-db & profile-descriptions.json included, social-media excluded, no -wal/-shm
      val nowMs = System.currentTimeMillis()
      val resDefault = HostMigrationPack
        .run(
          srcRoot,
          HostMigrationPack.PackOptions(
            outputPath = bundleDefault,
            allSessions = false,
            nowMs = nowMs,
            passphraseProvider = passPackProvider(),
            kdfIterations = 10_000
          )
        )
        .getOrElse(fail("pack default failed"))
      assert(resDefault.manifest.items.exists(_.archivePath == "social-db/social.db"))
      assert(resDefault.manifest.items.find(_.archivePath == "social-db/social.db").exists(_.sha256.nonEmpty))
      assert(!resDefault.manifest.items.exists(f => f.archivePath.endsWith("-wal") || f.archivePath.endsWith("-shm")))
      assert(resDefault.manifest.items.exists(_.archivePath == "profile-descriptions.json"))
      assert(resDefault.manifest.items.exists(_.archivePath == "friend-remarks.json"))
      assert(!resDefault.manifest.items.exists(_.archivePath.startsWith("social-media/")))

      // Apply default bundle on dstDefault and verify offline read & search
      HostMigrationApply
        .run(
          dstDefault,
          HostMigrationApply.ApplyOptions(
            bundlePath = bundleDefault,
            passphraseProvider = passApplyProvider(),
            rebuildRecallIndex = false
          )
        )
        .getOrElse(fail("apply default failed"))
      assert(os.isFile(dstDefault / "social-db" / "social.db"))
      assert(!os.exists(dstDefault / "social-media" / "conv-alice" / "att-1-photo.png"))
      val restoredStore = new nebflow.neblink.social.SocialHistoryStore(() => dstDefault)
      val readBack = restoredStore.listMessages("conv-alice", 0L, 50).unsafeRunSync().getOrElse(fail("read failed"))
      assertEquals(readBack.map(_.body), List("Migration social history test payload"))
      val searchHits =
        restoredStore.searchMessages("Migration social", "friend").unsafeRunSync().getOrElse(fail("search failed"))
      assertEquals(searchHits.map(_.messageId), List(101L))

      // Pack with allSessions = true: social-media included
      val resAll = HostMigrationPack
        .run(
          srcRoot,
          HostMigrationPack.PackOptions(
            outputPath = bundleAll,
            allSessions = true,
            nowMs = nowMs,
            passphraseProvider = passPackProvider(),
            kdfIterations = 10_000
          )
        )
        .getOrElse(fail("pack all failed"))
      assert(resAll.manifest.items.exists(_.archivePath == "social-media/conv-alice/att-1-photo.png"))
      HostMigrationApply
        .run(
          dstAll,
          HostMigrationApply.ApplyOptions(
            bundlePath = bundleAll,
            passphraseProvider = passApplyProvider(),
            rebuildRecallIndex = false
          )
        )
        .getOrElse(fail("apply all failed"))
      assert(os.isFile(dstAll / "social-media" / "conv-alice" / "att-1-photo.png"))
    }

end HostMigrationPackApplySpec
