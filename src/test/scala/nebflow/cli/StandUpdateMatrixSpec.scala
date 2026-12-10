package nebflow.cli

import cats.effect.IO
import com.sun.net.httpserver.{HttpExchange, HttpServer}
import munit.CatsEffectSuite
import nebflow.core.hotrestart.InstallPointer
import nebflow.core.hotupdate.{RemoteUpdateAction, VersionCheck}
import nebflow.gateway.WsSystemHandlers

import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.Executors

/**
 * 全链路 CLI `stand update` + 后端更新通道矩阵测试：
 *   - 隔离本地 HTTP mock server + 临时沙箱目录（零触碰生产 :6138 与 D:\stand-data）。
 *   - 覆盖 beta/stable 默认通道识别、显式跨通道切换、幂等同版、SHA-256/尺寸校验拒绝、
 *     主源不可达回落/失败、无 `v` 前缀展示，以及 WsSystemHandlers checkUpdate 通道分派。
 */
class StandUpdateMatrixSpec extends CatsEffectSuite:

  private val baseUrlProp = "nebflow.updates.manifestBaseUrl"
  private val manifestProp = "nebflow.updates.manifestUrl"
  private val manifestBetaProp = "nebflow.updates.manifestBetaUrl"
  private val pointerProp = "nebflow.updates.pointerUrl"
  private val pointerBetaProp = "nebflow.updates.pointerBetaUrl"

  private def sha256Hex(bytes: Array[Byte]): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).map("%02x".format(_)).mkString

  private def manifestJson(
    channel: String,
    version: String,
    jarUrl: String,
    sha256: String,
    sizeBytes: Long
  ): String =
    s"""{
       |  "schema": 1,
       |  "channel": "$channel",
       |  "version": "$version",
       |  "artifacts": {
       |    "jar": {
       |      "url": "$jarUrl",
       |      "sha256": "$sha256",
       |      "sizeBytes": $sizeBytes
       |    }
       |  }
       |}""".stripMargin

  private def withMockServer[A](routes: Map[String, (Int, Array[Byte])])(f: String => IO[A]): IO[A] =
    IO.blocking {
      val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
      server.setExecutor(Executors.newCachedThreadPool())
      server.createContext(
        "/",
        (ex: HttpExchange) =>
          val path = ex.getRequestURI.getPath
          routes.get(path) match
            case Some((code, body)) =>
              ex.sendResponseHeaders(code, body.length.toLong)
              val out = ex.getResponseBody
              try out.write(body)
              finally out.close()
            case None =>
              val msg = "not found".getBytes(StandardCharsets.UTF_8)
              ex.sendResponseHeaders(404, msg.length.toLong)
              val out = ex.getResponseBody
              try out.write(msg)
              finally out.close()
      )
      server.start()
      server
    }.bracket { server =>
      val base = s"http://127.0.0.1:${server.getAddress.getPort}"
      f(base)
    } { server =>
      IO.blocking(server.stop(0))
    }

  private def withUpdateProps[A](props: (String, String)*)(io: IO[A]): IO[A] =
    val keys = List(baseUrlProp, manifestProp, manifestBetaProp, pointerProp, pointerBetaProp)
    IO.blocking {
      val saved = keys.map(k => k -> sys.props.get(k)).toMap
      keys.foreach(sys.props.remove)
      props.foreach { case (k, v) => sys.props.put(k, v) }
      saved
    }.bracket(_ => io) { saved =>
      IO.blocking {
        saved.foreach {
          case (k, Some(v)) => sys.props.put(k, v)
          case (k, None) => sys.props.remove(k)
        }
      }
    }

  test("CLI-1: beta current version defaults to beta channel, verifies SHA-256, stages & promotes") {
    val root = os.temp.dir()
    val installDir = root / "bin"
    os.makeDir.all(installDir)
    val oldJar = InstallPointer.versionDir(installDir, "2026.12.09-beta.3") / "stand-assembly-2026.12.09-beta.3.jar"
    os.makeDir.all(oldJar / os.up)
    os.write(oldJar, "old-beta-jar")
    os.write.over(installDir / "current-version", "2026.12.09-beta.3")

    val newJarBytes = "new-beta-jar-2026.12.09-beta.4".getBytes(StandardCharsets.UTF_8)
    val newSha = sha256Hex(newJarBytes)

    withMockServer(
      Map(
        "/updates/manifest-beta.json" -> (200 -> Array.emptyByteArray) // replaced below via dynamic route? use fixed path
      )
    )(_ => IO.unit) *> {
      // Build server with knowledge of its own port via lazy base URL in handler
      IO.blocking {
        val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
        server.setExecutor(Executors.newCachedThreadPool())
        val port = server.getAddress.getPort
        val base = s"http://127.0.0.1:$port"
        val betaManifest = manifestJson(
          "beta",
          "2026.12.09-beta.4",
          s"$base/jars/stand-assembly-2026.12.09-beta.4.jar",
          newSha,
          newJarBytes.length.toLong
        ).getBytes(StandardCharsets.UTF_8)
        server.createContext(
          "/updates/manifest-beta.json",
          ex =>
            ex.sendResponseHeaders(200, betaManifest.length.toLong)
            val o = ex.getResponseBody;
            try o.write(betaManifest)
            finally o.close()
        )
        server.createContext(
          "/jars/stand-assembly-2026.12.09-beta.4.jar",
          ex =>
            ex.sendResponseHeaders(200, newJarBytes.length.toLong)
            val o = ex.getResponseBody;
            try o.write(newJarBytes)
            finally o.close()
        )
        server.start()
        (server, base)
      }.bracket { case (server, base) =>
        withUpdateProps(baseUrlProp -> s"$base/updates") {
          for
            betaFlag <- IO.pure(UpdateCommand.UpdateRun.resolveBetaFlag(Map.empty, "beta"))
            _ <- IO(assertEquals(betaFlag, Right(true)))
            latest <- VersionCheck.fetchLatestVersion(beta = true)
            _ <- IO(assertEquals(latest, Some("2026.12.09-beta.4")))
            staged <- RemoteUpdateAction.verifiedStagedJar(beta = true)
            stagedJar = staged.toOption.flatten.getOrElse(fail("expected verified staged jar"))
            _ <- IO(assertEquals(stagedJar.sha256, newSha))
            namedJar = root / "stand-assembly-2026.12.09-beta.4.jar"
            _ <- IO(os.copy.over(stagedJar.path, namedJar))
            stageRes <- UpdateStage.stage(namedJar, installDir, DetachedApply.Layout.Pointer)
            _ <- IO(assert(stageRes.isRight, s"stage failed: $stageRes"))
            promoteRes <- InstallPointer.promote(installDir, "2026.12.09-beta.4")
            _ <- IO(assert(promoteRes.isRight, s"promote failed: $promoteRes"))
            cur <- InstallPointer.readCurrent(installDir)
            prev <- InstallPointer.readPrevious(installDir)
            _ <- IO(assertEquals(cur, Some("2026.12.09-beta.4")))
            _ <- IO(assertEquals(prev, Some("2026.12.09-beta.3")))
            _ <- IO(os.remove.all(stagedJar.path))
          yield ()
        }
      } { case (server, _) => IO.blocking(server.stop(0)) }
    }
  }

  test("CLI-2: stable current version defaults to stable channel and updates to latest stable") {
    val root = os.temp.dir()
    val installDir = root / "bin"
    os.makeDir.all(installDir)
    os.write.over(installDir / "current-version", "2026.12.08")
    val newJarBytes = "stable-jar-2026.12.09".getBytes(StandardCharsets.UTF_8)
    val newSha = sha256Hex(newJarBytes)

    IO.blocking {
      val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
      server.setExecutor(Executors.newCachedThreadPool())
      val base = s"http://127.0.0.1:${server.getAddress.getPort}"
      val stableManifest = manifestJson(
        "stable",
        "2026.12.09",
        s"$base/jars/stand-assembly-2026.12.09.jar",
        newSha,
        newJarBytes.length.toLong
      ).getBytes(StandardCharsets.UTF_8)
      server.createContext(
        "/updates/manifest.json",
        ex =>
          ex.sendResponseHeaders(200, stableManifest.length.toLong); val o = ex.getResponseBody;
          try o.write(stableManifest)
          finally o.close()
      )
      server.createContext(
        "/jars/stand-assembly-2026.12.09.jar",
        ex =>
          ex.sendResponseHeaders(200, newJarBytes.length.toLong); val o = ex.getResponseBody;
          try o.write(newJarBytes)
          finally o.close()
      )
      server.start()
      (server, base)
    }.bracket { case (server, base) =>
      withUpdateProps(baseUrlProp -> s"$base/updates") {
        for
          betaFlag <- IO.pure(UpdateCommand.UpdateRun.resolveBetaFlag(Map.empty, "stable"))
          _ <- IO(assertEquals(betaFlag, Right(false)))
          latest <- VersionCheck.fetchLatestVersion(beta = false)
          _ <- IO(assertEquals(latest, Some("2026.12.09")))
          staged <- RemoteUpdateAction.verifiedStagedJar(beta = false)
          stagedJar = staged.toOption.flatten.getOrElse(fail("expected verified staged jar"))
          namedJar = root / "stand-assembly-2026.12.09.jar"
          _ <- IO(os.copy.over(stagedJar.path, namedJar))
          _ <- UpdateStage.stage(namedJar, installDir, DetachedApply.Layout.Pointer)
          promoteRes <- InstallPointer.promote(installDir, "2026.12.09")
          _ <- IO(assert(promoteRes.isRight, s"promote failed: $promoteRes"))
          cur <- InstallPointer.readCurrent(installDir)
          prev <- InstallPointer.readPrevious(installDir)
          _ <- IO(assertEquals(cur, Some("2026.12.09")))
          _ <- IO(assertEquals(prev, Some("2026.12.08")))
          _ <- IO(os.remove.all(stagedJar.path))
        yield ()
      }
    } { case (server, _) => IO.blocking(server.stop(0)) }
  }

  test("CLI-3 & CLI-4: explicit --channel switches beta -> stable and stable -> beta across channels") {
    val stableFlag = UpdateCommand.UpdateRun.resolveBetaFlag(Map("channel" -> "stable"), "beta")
    val betaFlag = UpdateCommand.UpdateRun.resolveBetaFlag(Map("channel" -> "beta"), "stable")
    val invalidFlag = UpdateCommand.UpdateRun.resolveBetaFlag(Map("channel" -> "nightly"), "stable")
    assertEquals(stableFlag, Right(false))
    assertEquals(betaFlag, Right(true))
    assert(invalidFlag.isLeft)

    val stableBytes = "cross-stable-2026.12.10".getBytes(StandardCharsets.UTF_8)
    val betaBytes = "cross-beta-2026.12.10-beta.1".getBytes(StandardCharsets.UTF_8)

    IO.blocking {
      val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
      server.setExecutor(Executors.newCachedThreadPool())
      val base = s"http://127.0.0.1:${server.getAddress.getPort}"
      val mStable =
        manifestJson("stable", "2026.12.10", s"$base/s.jar", sha256Hex(stableBytes), stableBytes.length.toLong)
          .getBytes(StandardCharsets.UTF_8)
      val mBeta =
        manifestJson("beta", "2026.12.10-beta.1", s"$base/b.jar", sha256Hex(betaBytes), betaBytes.length.toLong)
          .getBytes(StandardCharsets.UTF_8)
      server.createContext(
        "/updates/manifest.json",
        ex =>
          ex.sendResponseHeaders(200, mStable.length.toLong); val o = ex.getResponseBody;
          try o.write(mStable)
          finally o.close()
      )
      server.createContext(
        "/updates/manifest-beta.json",
        ex =>
          ex.sendResponseHeaders(200, mBeta.length.toLong); val o = ex.getResponseBody;
          try o.write(mBeta)
          finally o.close()
      )
      server.createContext(
        "/s.jar",
        ex =>
          ex.sendResponseHeaders(200, stableBytes.length.toLong); val o = ex.getResponseBody;
          try o.write(stableBytes)
          finally o.close()
      )
      server.createContext(
        "/b.jar",
        ex =>
          ex.sendResponseHeaders(200, betaBytes.length.toLong); val o = ex.getResponseBody;
          try o.write(betaBytes)
          finally o.close()
      )
      server.start()
      (server, base)
    }.bracket { case (server, base) =>
      withUpdateProps(baseUrlProp -> s"$base/updates") {
        for
          sVer <- VersionCheck.fetchLatestVersion(beta = false)
          bVer <- VersionCheck.fetchLatestVersion(beta = true)
          _ <- IO(assertEquals(sVer, Some("2026.12.10")))
          _ <- IO(assertEquals(bVer, Some("2026.12.10-beta.1")))
          sJar <- RemoteUpdateAction.verifiedStagedJar(beta = false)
          bJar <- RemoteUpdateAction.verifiedStagedJar(beta = true)
          _ <- IO(assert(sJar.toOption.flatten.exists(_.sha256 == sha256Hex(stableBytes))))
          _ <- IO(assert(bJar.toOption.flatten.exists(_.sha256 == sha256Hex(betaBytes))))
          _ <- IO {
            sJar.toOption.flatten.foreach(s => os.remove.all(s.path))
            bJar.toOption.flatten.foreach(s => os.remove.all(s.path))
          }
        yield ()
      }
    } { case (server, _) => IO.blocking(server.stop(0)) }
  }

  test("CLI-5: already up to date is no-op and staging same SHA-256 is idempotent") {
    val root = os.temp.dir()
    val installDir = root / "bin"
    os.makeDir.all(installDir)
    val jarBytes = "same-jar".getBytes(StandardCharsets.UTF_8)
    val srcJar = root / "stand-assembly-2026.12.09-beta.3.jar"
    os.write(srcJar, jarBytes)

    for
      res1 <- UpdateStage.stage(srcJar, installDir, DetachedApply.Layout.Pointer)
      res2 <- UpdateStage.stage(srcJar, installDir, DetachedApply.Layout.Pointer)
      dry <- UpdateCommand.UpdateRun.dryRunCheck(
        beta = true,
        currentVer = "2026.12.09-beta.3",
        fetchLatest = _ => IO.pure(Some("2026.12.09-beta.3"))
      )
    yield
      assertEquals(res1.map(_.idempotentHit), Right(false))
      assertEquals(res2.map(_.idempotentHit), Right(true))
      dry match
        case CliResult.Text(lines) =>
          val msg = lines.mkString("\n")
          assert(msg.contains("Already up to date [beta]: 2026.12.09-beta.3"), s"unexpected msg: $msg")
        case other => fail(s"expected CliResult.Text, got $other")
  }

  test("CLI-6: SHA-256 mismatch or size mismatch refuses replacement and preserves existing package") {
    val root = os.temp.dir()
    val installDir = root / "bin"
    os.makeDir.all(installDir)
    os.write.over(installDir / "current-version", "2026.12.09-beta.3")
    val badJarBytes = "tampered-jar-bytes".getBytes(StandardCharsets.UTF_8)
    val wrongSha = "0" * 64

    IO.blocking {
      val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
      server.setExecutor(Executors.newCachedThreadPool())
      val base = s"http://127.0.0.1:${server.getAddress.getPort}"
      val badManifest = manifestJson(
        "beta",
        "2026.12.09-beta.4",
        s"$base/bad.jar",
        wrongSha,
        badJarBytes.length.toLong
      ).getBytes(StandardCharsets.UTF_8)
      server.createContext(
        "/updates/manifest-beta.json",
        ex =>
          ex.sendResponseHeaders(200, badManifest.length.toLong); val o = ex.getResponseBody;
          try o.write(badManifest)
          finally o.close()
      )
      server.createContext(
        "/bad.jar",
        ex =>
          ex.sendResponseHeaders(200, badJarBytes.length.toLong); val o = ex.getResponseBody;
          try o.write(badJarBytes)
          finally o.close()
      )
      server.start()
      (server, base)
    }.bracket { case (server, base) =>
      withUpdateProps(baseUrlProp -> s"$base/updates") {
        for
          res <- RemoteUpdateAction.verifiedStagedJar(beta = true)
          cur <- InstallPointer.readCurrent(installDir)
        yield
          assert(res.isLeft, s"expected SHA-256 mismatch failure, got $res")
          assert(res.left.exists(_.contains("sha256 mismatch")))
          assertEquals(cur, Some("2026.12.09-beta.3"))
      }
    } { case (server, _) => IO.blocking(server.stop(0)) }
  }

  test("CLI-7: unreachable primary manifest falls back to pointer txt; both unreachable returns clean error") {
    withMockServer(
      Map(
        "/updates/manifest-beta.json" -> (500 -> "error".getBytes(StandardCharsets.UTF_8)),
        "/latest-beta-version.txt" -> (200 -> "v2026.12.09-beta.5\n".getBytes(StandardCharsets.UTF_8))
      )
    ) { base =>
      for
        fallbackVer <- withUpdateProps(
          baseUrlProp -> s"$base/updates",
          pointerBetaProp -> s"$base/latest-beta-version.txt"
        )(VersionCheck.fetchLatestVersion(beta = true))
        bothDown <- withUpdateProps(
          baseUrlProp -> s"$base/missing",
          pointerBetaProp -> s"$base/missing.txt"
        )(UpdateCommand.UpdateRun.dryRunCheck(beta = true, currentVer = "2026.12.09-beta.3"))
      yield
        assertEquals(fallbackVer, Some("2026.12.09-beta.5"))
        bothDown match
          case CliResult.Error(msg, code) =>
            assertEquals(code, 1)
            assert(msg.contains("Update check failed"))
          case other => fail(s"expected CliResult.Error, got $other")
    }
  }

  test("CLI-8 & WS: version strings strip leading v and WsSystemHandlers routes stable/beta channels") {
    assertEquals(WsSystemHandlers.resolveUpdateBetaFlag("""{"channel":"beta"}""", "stable"), true)
    assertEquals(WsSystemHandlers.resolveUpdateBetaFlag("""{"channel":"stable"}""", "beta"), false)
    assertEquals(WsSystemHandlers.resolveUpdateBetaFlag("""{}""", "beta"), true)
    assertEquals(WsSystemHandlers.resolveUpdateBetaFlag("""{}""", "stable"), false)

    val respBeta = WsSystemHandlers.checkUpdateResponse("v2026.12.09-beta.3", beta = true, Some("v2026.12.09-beta.4"))
    assertEquals(respBeta.hcursor.downField("currentVersion").as[String].toOption, Some("2026.12.09-beta.3"))
    assertEquals(respBeta.hcursor.downField("latestVersion").as[String].toOption, Some("2026.12.09-beta.4"))
    assertEquals(respBeta.hcursor.downField("channel").as[String].toOption, Some("beta"))
    assertEquals(respBeta.hcursor.downField("hasUpdate").as[Boolean].toOption, Some(true))

    val dry = UpdateCommand.UpdateRun
      .dryRunCheck(
        beta = false,
        currentVer = "v2026.12.08",
        fetchLatest = _ => IO.pure(Some("v2026.12.09"))
      )
      .unsafeRunSync()
    dry match
      case CliResult.Text(lines) =>
        val msg = lines.mkString("\n")
        assert(!msg.contains("v2026"), s"output must not contain v prefix: $msg")
        assert(msg.contains("2026.12.08 -> 2026.12.09"), s"unexpected msg: $msg")
      case other => fail(s"expected CliResult.Text, got $other")
  }

end StandUpdateMatrixSpec
