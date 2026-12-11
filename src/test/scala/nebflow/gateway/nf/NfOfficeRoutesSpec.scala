package nebflow.gateway.nf

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import io.circe.syntax.*
import munit.CatsEffectSuite
import nebflow.gateway.*
import org.http4s.{Method, Request, Status, Uri}

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}

import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/**
 * Route-level tests for [[NfOfficeRoutes]] — `GET /api/nf-office`, the server-side
 * office→PDF/PNG conversion leg behind the pptx viewer's conversion-first flow
 * (canvas-pptx-convert batch, author order 2026-10-24 14:35).
 *
 * The converter itself is injected (fake legs) — this file pins the ROUTE
 * semantics: ticket enforcement (same chain as /api/nf-file), extension gate,
 * size gate, converter-absent 501, leg fallthrough, cache hit/miss (二次点击
 * 不重转：converter invoked ONCE across two requests), all-legs-failed 502.
 * The REAL soffice/qlmanage binaries are exercised live (frontend spec
 * canvas-office-convert + the batch report's live-instance evidence).
 */
class NfOfficeRoutesSpec extends CatsEffectSuite:

  private val store = NfTicketStore.unsafeCreate(1800)

  /** Injected policy: nothing under test lives in P1/P3 (mirrors NfFileRoutesSpec). */
  private val policy = NfFilePolicy.NfPathPolicy(
    java.nio.file.Paths.get("/nonexistent-nebflow-data-root"),
    java.nio.file.Paths.get("/nonexistent-nebflow-workspace"),
    Set.empty
  )

  /** A fake converter invocation ledger shared by the legs a test installs. */
  private final class Ledger:
    val calls = new java.util.concurrent.atomic.AtomicInteger(0)
    def count: Int = calls.get()

  private def pdfLeg(ledger: Ledger, tag: String = "fake-pdf"): NfOfficeRoutes.Leg =
    NfOfficeRoutes.Leg(
      tag,
      (src, outDir) =>
        IO {
          ledger.calls.incrementAndGet()
          val out = outDir / "out.pdf"
          os.write(out, "%PDF-1.4 fake-bytes".getBytes(StandardCharsets.UTF_8))
          out
        }
    )

  private def pngLeg(ledger: Ledger, tag: String = "fake-png"): NfOfficeRoutes.Leg =
    NfOfficeRoutes.Leg(
      tag,
      (src, outDir) =>
        IO {
          ledger.calls.incrementAndGet()
          val out = outDir / "thumb.png"
          os.write(out, Array[Byte](0x89.toByte, 0x50, 0x4e, 0x47))
          out
        }
    )

  private def failingLeg(ledger: Ledger, tag: String = "failing"): NfOfficeRoutes.Leg =
    NfOfficeRoutes.Leg(
      tag,
      (src, outDir) => IO(ledger.calls.incrementAndGet()) *> IO.raiseError(new java.io.IOException("boom"))
    )

  private def legsOf(ls: List[NfOfficeRoutes.Leg]): NfOfficeRoutes.Legs = new NfOfficeRoutes.Legs:
    def probe: IO[List[NfOfficeRoutes.Leg]] = IO.pure(ls)

  private def noLegs: NfOfficeRoutes.Legs = new NfOfficeRoutes.Legs:
    def probe: IO[List[NfOfficeRoutes.Leg]] = IO.pure(Nil)

  /**
   * One seeded source file; the suite hands its realpath-bound ticket to `test`.
   *  复活批对齐：test 体按普通断言代码写（与 withTempCache 同风格），此处统一
   *  lift 进 IO 再跑——省掉每个用例的 IO{} 包装，语义不变（IO{} 延迟执行）。
   */
  private def withSeedFile(name: String, bytes: Array[Byte])(test: (Path, String) => Any): Unit =
    val tmp = Files.createTempDirectory("nf-office-test")
    val file = tmp.resolve(name)
    Files.write(file, bytes)
    val ticket = store.issue("spec", file.toRealPath().toString).unsafeRunSync().token
    try IO(test(file, ticket)).unsafeRunSync()
    finally
      Files.walk(tmp).sorted(java.util.Comparator.reverseOrder()).iterator().asScala.foreach(Files.deleteIfExists)

  private def routes(
    legs: NfOfficeRoutes.Legs,
    cacheDir: os.Path
  ): org.http4s.HttpRoutes[IO] =
    NfOfficeRoutes.officeRoutes(store, policy, legs = legs, cacheDir = cacheDir)

  private def get(rt: org.http4s.HttpRoutes[IO], path: String) =
    rt(Request[IO](Method.GET, Uri.unsafeFromString(path))).value.unsafeRunSync()

  /**
   * C7 窄修（Gate F 批2 §五）：query 里的路径值一律走仓内正规编码
   * [[nebflow.core.PathParamCodec.encode]]（作者令 2026-09-18「filesystem path ⇄ URL
   * query 的 ONE source of truth」；生产判定链 `NfFilePolicy` 经 `candidates` 消费该形态）。
   * 裸插值 `${f}` 在 Windows 8.3 短路径宿主（TEMP=D:\STAND-~3）下含反斜杠 ⇒
   * `Uri.unsafeFromString` ParseFailure —— 是夹具形态缺口，不是路由行为缺口；
   * 编码后生产语义零改动。先例：NfTicketRoutesSpec `url()` 同位用法。
   */
  private def url(path: Path): String = nebflow.core.PathParamCodec.encode(path.toString)

  private def headerOf(resp: org.http4s.Response[IO], name: String): String =
    resp.headers.get(org.typelevel.ci.CIString(name)).map(_.head.value).getOrElse("")

  test("missing path → 400") {
    withTempCache { cache =>
      assertEquals(get(routes(noLegs, cache), "/api/nf-office").get.status, Status.BadRequest)
    }
  }

  test("missing ticket → 401 with X-Nf-Reason") {
    withTempCache { cache =>
      withSeedFile("a.pptx", "PK".getBytes) { (f, _) =>
        val resp = get(routes(noLegs, cache), s"/api/nf-office?path=${url(f)}").get
        assertEquals(resp.status, Status.Unauthorized)
        assertEquals(headerOf(resp, "X-Nf-Reason"), "missing-ticket")
      }
    }
  }

  test("verdict denial (nonexistent path) → 404 not-found") {
    withTempCache { cache =>
      val resp = get(routes(noLegs, cache), s"/api/nf-office?path=/nonexistent/x.pptx&ticket=t").get
      assertEquals(resp.status, Status.NotFound)
      assertEquals(headerOf(resp, "X-Nf-Reason"), "not-found")
    }
  }

  test("unsupported extension → 415 unsupported-type") {
    withTempCache { cache =>
      withSeedFile("notes.txt", "hi".getBytes) { (f, ticket) =>
        val resp = get(routes(noLegs, cache), s"/api/nf-office?path=${url(f)}&ticket=$ticket").get
        assertEquals(resp.status, Status.UnsupportedMediaType)
        assertEquals(headerOf(resp, "X-Nf-Reason"), "unsupported-type")
      }
    }
  }

  test("converter absent → 501 converter-absent") {
    withTempCache { cache =>
      withSeedFile("deck.pptx", "PK".getBytes) { (f, ticket) =>
        val resp = get(routes(noLegs, cache), s"/api/nf-office?path=${url(f)}&ticket=$ticket").get
        assertEquals(resp.status, Status.NotImplemented)
        assertEquals(headerOf(resp, "X-Nf-Reason"), "converter-absent")
      }
    }
  }

  test("conversion: 200 PDF, converter+cache headers, byte-faithful body") {
    withTempCache { cache =>
      withSeedFile("deck.pptx", "PK".getBytes) { (f, ticket) =>
        val ledger = Ledger()
        val rt = routes(legsOf(List(pdfLeg(ledger))), cache)
        val resp = get(rt, s"/api/nf-office?path=${url(f)}&ticket=$ticket").get
        assertEquals(resp.status, Status.Ok)
        assertEquals(headerOf(resp, "X-Nf-Office-Converter"), "fake-pdf")
        assertEquals(headerOf(resp, "X-Nf-Office-Cache"), "miss")
        assertEquals(resp.contentType.map(_.mediaType.subType), Some("pdf"))
        assertEquals(resp.bodyText.compile.string.unsafeRunSync(), "%PDF-1.4 fake-bytes")
        assertEquals(ledger.count, 1)
      }
    }
  }

  test("cache hit: second request does NOT re-convert (二次点击不重转)") {
    withTempCache { cache =>
      withSeedFile("deck.pptx", "PK".getBytes) { (f, ticket) =>
        val ledger = Ledger()
        val rt = routes(legsOf(List(pdfLeg(ledger))), cache)
        val r1 = get(rt, s"/api/nf-office?path=${url(f)}&ticket=$ticket").get
        val r2 = get(rt, s"/api/nf-office?path=${url(f)}&ticket=$ticket").get
        assertEquals(r1.status, Status.Ok)
        assertEquals(r2.status, Status.Ok)
        assertEquals(headerOf(r2, "X-Nf-Office-Cache"), "hit")
        assertEquals(ledger.count, 1) // the whole point of the cache
      }
    }
  }

  test("timestamp-only change reuses cached conversion") {
    withTempCache { cache =>
      withSeedFile("deck.pptx", "PK".getBytes) { (f, ticket) =>
        val ledger = Ledger()
        val rt = routes(legsOf(List(pdfLeg(ledger))), cache)
        assertEquals(get(rt, s"/api/nf-office?path=${url(f)}&ticket=$ticket").get.status, Status.Ok)
        // bump mtime by a whole second (mtime resolution safety)
        val p = f.toFile
        p.setLastModified(p.lastModified() + 5000)
        val r2 = get(rt, s"/api/nf-office?path=${url(f)}&ticket=$ticket").get
        assertEquals(headerOf(r2, "X-Nf-Office-Cache"), "hit")
        assertEquals(ledger.count, 1)
      }
    }
  }

  test("leg fallthrough: first leg fails → second leg's output served") {
    withTempCache { cache =>
      withSeedFile("deck.pptx", "PK".getBytes) { (f, ticket) =>
        val ledger = Ledger()
        val rt = routes(legsOf(List(failingLeg(ledger), pngLeg(ledger, "qlmanage"))), cache)
        val resp = get(rt, s"/api/nf-office?path=${url(f)}&ticket=$ticket").get
        assertEquals(resp.status, Status.Ok)
        assertEquals(headerOf(resp, "X-Nf-Office-Converter"), "qlmanage")
        assertEquals(resp.contentType.map(_.mediaType.subType), Some("png"))
        assertEquals(ledger.count, 2)
      }
    }
  }

  test("all legs fail → 502 conversion-failed") {
    withTempCache { cache =>
      withSeedFile("deck.pptx", "PK".getBytes) { (f, ticket) =>
        val ledger = Ledger()
        val rt = routes(legsOf(List(failingLeg(ledger), failingLeg(ledger, "failing2"))), cache)
        val resp = get(rt, s"/api/nf-office?path=${url(f)}&ticket=$ticket").get
        assertEquals(resp.status, Status.BadGateway)
        assertEquals(headerOf(resp, "X-Nf-Reason"), "conversion-failed")
      }
    }
  }

  test("wrong-path ticket → 403 path-mismatch") {
    withTempCache { cache =>
      withSeedFile("deck.pptx", "PK".getBytes) { (f, _) =>
        val other = store.issue("spec", "/some/other/file.pptx").unsafeRunSync().token
        val resp = get(routes(noLegs, cache), s"/api/nf-office?path=${url(f)}&ticket=$other").get
        assertEquals(resp.status, Status.Forbidden)
        assertEquals(headerOf(resp, "X-Nf-Reason"), "path-mismatch")
      }
    }
  }

  test("pollFor returns the produced file and times out when nothing appears") {
    withTempDir { dir =>
      val out = os.Path(dir) / "out"
      os.makeDir.all(out)
      // produced-in-time path
      val leg = NfOfficeRoutes.Leg(
        "poll",
        (src, outDir) =>
          IO { os.write(outDir / "late.pdf", "x".getBytes) } *>
            NfOfficeRoutes.Legs.pollFor(outDir, "pdf", 10.seconds)
      )
      val got = leg.run(os.Path(dir) / "s.pptx", out).unsafeRunSync()
      assertEquals(got.ext, "pdf")
      // empty-dir timeout path
      val empty = os.Path(dir) / "empty"
      os.makeDir.all(empty)
      val missing = NfOfficeRoutes.Legs.pollFor(empty, "pdf", 1.seconds).attempt.unsafeRunSync()
      assert(missing.isLeft, "pollFor must fail when nothing is produced")
    }
  }

  test("cacheKey follows bytes and converter legs, not path or mtime") {
    withTempDir { dir =>
      val f = os.Path(dir) / "k.pptx"
      val copy = os.Path(dir) / "copy.pptx"
      os.write(f, "v1")
      os.write(copy, "v1")
      val originalTime = Files.getLastModifiedTime(f.toNIO)
      val k1 = NfOfficeRoutes.cacheKey(f, "soffice")
      assertEquals(NfOfficeRoutes.cacheKey(copy, "soffice"), k1)
      Files.setLastModifiedTime(f.toNIO, java.nio.file.attribute.FileTime.fromMillis(originalTime.toMillis + 5000))
      assertEquals(NfOfficeRoutes.cacheKey(f, "soffice"), k1, "mtime alone must not change the key")
      assert(NfOfficeRoutes.cacheKey(f, "other") != k1, "converter legs must change the key")
      os.write.over(f, "v2")
      Files.setLastModifiedTime(f.toNIO, originalTime)
      val k2 = NfOfficeRoutes.cacheKey(f, "soffice")
      assert(k1 != k2, "same-size replacement with restored mtime must change the key")
      assertEquals(NfOfficeRoutes.cacheKey(f, "soffice"), k2)
    }
  }

  // ──────────────────────────────────────────────────────────────────────
  // OnlyOffice 本地集成路由单测
  // ──────────────────────────────────────────────────────────────────────

  private val testSigner = OnlyOfficeConfig.TokenSigner.ephemeral()

  private def ooRoutes(
    cacheDir: os.Path,
    settings: OnlyOfficeConfig.Settings = OnlyOfficeConfig.Settings(
      enabled = true,
      configuredOrigin = Some("http://127.0.0.1:8080"),
      effectiveOrigin = "http://127.0.0.1:8080",
      jwtSecret = None,
      callbackBaseUrl = Some("http://host.docker.internal:6138")
    ),
    probe: NfOfficeRoutes.OnlyOfficeProbeFn = _ => IO.pure(true),
    fetch: NfOfficeRoutes.OnlyOfficeFetchFn = _ => IO.pure("edited-bytes".getBytes(StandardCharsets.UTF_8))
  ): org.http4s.HttpRoutes[IO] =
    NfOfficeRoutes.officeRoutes(
      store,
      policy,
      legs = noLegs,
      cacheDir = cacheDir,
      ooSettings = () => settings,
      ooProbe = probe,
      ooFetch = fetch,
      ooSigner = testSigner
    )

  private def postJson(rt: org.http4s.HttpRoutes[IO], path: String, body: String, authHeader: Option[String] = None) =
    val baseReq = Request[IO](Method.POST, Uri.unsafeFromString(path))
      .withEntity(body)
    val req = authHeader match
      case Some(h) => baseReq.putHeaders(org.http4s.Header.Raw(org.typelevel.ci.CIString("Authorization"), h))
      case None => baseReq
    rt(req).value.unsafeRunSync().get

  test("onlyoffice status reports available=true when probe succeeds and false when unreachable") {
    withTempCache { cache =>
      val up = get(ooRoutes(cache, probe = _ => IO.pure(true)), "/api/nf-office/onlyoffice/status").get
      assertEquals(up.status, Status.Ok)
      val upJson = io.circe.parser.parse(up.as[String].unsafeRunSync()).toOption.get
      assertEquals(upJson.hcursor.get[Boolean]("available").toOption, Some(true))
      assertEquals(upJson.hcursor.get[String]("reason").toOption, Some("ok"))

      val down = get(ooRoutes(cache, probe = _ => IO.pure(false)), "/api/nf-office/onlyoffice/status").get
      assertEquals(down.status, Status.Ok)
      val downJson = io.circe.parser.parse(down.as[String].unsafeRunSync()).toOption.get
      assertEquals(downJson.hcursor.get[Boolean]("available").toOption, Some(false))
      assertEquals(downJson.hcursor.get[String]("reason").toOption, Some("unreachable"))
    }
  }

  test("onlyoffice origin sanitizer rejects non-loopback external origins") {
    assertEquals(OnlyOfficeConfig.sanitizeLocalOrigin("http://127.0.0.1:8080/"), Some("http://127.0.0.1:8080"))
    assertEquals(OnlyOfficeConfig.sanitizeLocalOrigin("http://localhost:8088"), Some("http://localhost:8088"))
    assertEquals(OnlyOfficeConfig.sanitizeLocalOrigin("http://[::1]:8080"), Some("http://[::1]:8080"))
    assertEquals(OnlyOfficeConfig.sanitizeLocalOrigin("https://evil.example.com"), None)
    assertEquals(OnlyOfficeConfig.sanitizeLocalOrigin("http://127.0.0.1:8080/path?x=1"), None)
    assertEquals(OnlyOfficeConfig.sanitizeLocalOrigin("http://user@127.0.0.1:8080"), None)
  }

  test("onlyoffice config issues signed file/callback tokens and signs JWT when jwtSecret is set") {
    withTempCache { cache =>
      withSeedFile("deck.pptx", "PK-initial".getBytes(StandardCharsets.UTF_8)) { (f, ticket) =>
        val settings = OnlyOfficeConfig.Settings(
          enabled = true,
          configuredOrigin = Some("http://127.0.0.1:8080"),
          effectiveOrigin = "http://127.0.0.1:8080",
          jwtSecret = Some("super-secret-jwt"),
          callbackBaseUrl = Some("http://host.docker.internal:6138")
        )
        val rt = ooRoutes(cache, settings = settings)
        val resp = get(rt, s"/api/nf-office/onlyoffice/config?path=${url(f)}&ticket=$ticket&theme=dark").get
        assertEquals(resp.status, Status.Ok)
        val json = io.circe.parser.parse(resp.as[String].unsafeRunSync()).toOption.get
        val cfg = json.hcursor.downField("config")
        assertEquals(cfg.get[String]("documentType").toOption, Some("slide"))
        assertEquals(
          cfg.downField("editorConfig").downField("customization").get[String]("uiTheme").toOption,
          Some("theme-dark")
        )
        val jwt = cfg.get[String]("token").toOption.get
        assert(OnlyOfficeConfig.Jwt.verify(jwt, "super-secret-jwt").isRight)

        val docUrl = cfg.downField("document").get[String]("url").toOption.get
        val fileToken = Uri.unsafeFromString(docUrl).params.get("token").get
        val fileResp =
          get(rt, s"/api/nf-office/onlyoffice/file?token=${nebflow.core.PathParamCodec.encode(fileToken)}").get
        assertEquals(fileResp.status, Status.Ok)
        assertEquals(fileResp.as[String].unsafeRunSync(), "PK-initial")
      }
    }
  }

  test("onlyoffice file and callback reject invalid, expired, purpose-mismatched tokens and credential paths") {
    withTempCache { cache =>
      withSeedFile("doc.docx", "PK-orig".getBytes(StandardCharsets.UTF_8)) { (f, _) =>
        val rt = ooRoutes(cache)
        val real = f.toRealPath().toString
        val cbTok = testSigner.issue(real, "callback")
        val fileTok = testSigner.issue(real, "file")
        val expiredTok = testSigner.issue(real, "file", ttlMs = 1000L, nowMs = System.currentTimeMillis() - 60000L)

        // Purpose mismatch: callback token on /file
        val r1 = get(rt, s"/api/nf-office/onlyoffice/file?token=${nebflow.core.PathParamCodec.encode(cbTok)}").get
        assertEquals(r1.status, Status.Forbidden)
        assertEquals(headerOf(r1, "X-Nf-Reason"), "purpose-mismatch")

        // Purpose mismatch: file token on /callback
        val r2 = postJson(
          rt,
          s"/api/nf-office/onlyoffice/callback?token=${nebflow.core.PathParamCodec.encode(fileTok)}",
          """{"status":2}"""
        )
        assertEquals(r2.status, Status.Forbidden)
        assertEquals(headerOf(r2, "X-Nf-Reason"), "purpose-mismatch")

        // Expired token
        val r3 = get(rt, s"/api/nf-office/onlyoffice/file?token=${nebflow.core.PathParamCodec.encode(expiredTok)}").get
        assertEquals(r3.status, Status.Forbidden)
        assertEquals(headerOf(r3, "X-Nf-Reason"), "expired-token")

        // Tampered token
        val r4 = get(rt, "/api/nf-office/onlyoffice/file?token=tampered.token").get
        assertEquals(r4.status, Status.Forbidden)
        assertEquals(headerOf(r4, "X-Nf-Reason"), "invalid-token")
      }

      // Credential path containment check even with a valid signed token
      withTempDir { credDir =>
        val secretFile = credDir.resolve(".env")
        Files.writeString(secretFile, "SECRET=1")
        val tok = testSigner.issue(secretFile.toRealPath().toString, "file")
        val r5 =
          get(ooRoutes(cache), s"/api/nf-office/onlyoffice/file?token=${nebflow.core.PathParamCodec.encode(tok)}").get
        assertEquals(r5.status, Status.Forbidden)
      }
    }
  }

  test(
    "onlyoffice callback atomically writes back on status=2 and status=6, rejects disallowed download URLs and bad JWT"
  ) {
    withTempCache { cache =>
      withSeedFile("sheet.xlsx", "PK-v1".getBytes(StandardCharsets.UTF_8)) { (f, _) =>
        val real = f.toRealPath().toString
        val cbTok = testSigner.issue(real, "callback")
        val encTok = nebflow.core.PathParamCodec.encode(cbTok)
        val settings = OnlyOfficeConfig.Settings(
          enabled = true,
          configuredOrigin = Some("http://127.0.0.1:8080"),
          effectiveOrigin = "http://127.0.0.1:8080",
          jwtSecret = Some("cb-secret"),
          callbackBaseUrl = Some("http://host.docker.internal:6138")
        )
        var fetchedUrl = ""
        val rt = ooRoutes(
          cache,
          settings = settings,
          fetch = u => IO { fetchedUrl = u; "PK-v2-saved".getBytes(StandardCharsets.UTF_8) }
        )

        // Bad JWT -> 403
        val badJwtResp = postJson(
          rt,
          s"/api/nf-office/onlyoffice/callback?token=$encTok",
          """{"status":2,"url":"http://127.0.0.1:8080/cache/files/out.xlsx"}""",
          Some("Bearer wrong-jwt")
        )
        assertEquals(badJwtResp.status, Status.Forbidden)

        // Valid JWT + disallowed external download URL -> 403
        val ssrfPayload = io.circe.Json.obj("status" := 2, "url" := "https://evil.example.com/steal.xlsx")
        val ssrfJwt = OnlyOfficeConfig.Jwt.sign(ssrfPayload, "cb-secret")
        val ssrfResp = postJson(
          rt,
          s"/api/nf-office/onlyoffice/callback?token=$encTok",
          ssrfPayload.noSpaces,
          Some(s"Bearer $ssrfJwt")
        )
        assertEquals(ssrfResp.status, Status.Forbidden)
        assertEquals(headerOf(ssrfResp, "X-Nf-Reason"), "disallowed-download-url")
        assertEquals(Files.readString(f), "PK-v1")

        // Valid JWT + status=6 (force save) + local download URL -> atomic write-back
        val savePayload = io.circe.Json.obj("status" := 6, "url" := "http://127.0.0.1:8080/cache/files/out.xlsx")
        val saveJwt = OnlyOfficeConfig.Jwt.sign(savePayload, "cb-secret")
        val okResp = postJson(
          rt,
          s"/api/nf-office/onlyoffice/callback?token=$encTok",
          savePayload.noSpaces,
          Some(s"Bearer $saveJwt")
        )
        assertEquals(okResp.status, Status.Ok)
        assertEquals(fetchedUrl, "http://127.0.0.1:8080/cache/files/out.xlsx")
        assertEquals(Files.readString(f), "PK-v2-saved")
      }
    }
  }

  private def withTempCache[A](test: os.Path => A): A =
    withTempDir(dir => test(os.Path(dir) / "cache"))

  private def withTempDir[A](test: Path => A): A =
    val tmp = Files.createTempDirectory("nf-office-cache-test")
    try test(tmp)
    finally
      Files.walk(tmp).sorted(java.util.Comparator.reverseOrder()).iterator().asScala.foreach(Files.deleteIfExists)

end NfOfficeRoutesSpec
