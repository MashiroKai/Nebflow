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
  // 单文件本地编辑器打开、元数据与 OOXML 轻量写回单测
  // ──────────────────────────────────────────────────────────────────────

  private def officeOnlyRoutes(cacheDir: os.Path): org.http4s.HttpRoutes[IO] =
    NfOfficeRoutes.officeRoutes(store, policy, legs = noLegs, cacheDir = cacheDir)

  private def postJson(rt: org.http4s.HttpRoutes[IO], path: String, body: String) =
    val req = Request[IO](Method.POST, Uri.unsafeFromString(path)).withEntity(body)
    rt(req).value.unsafeRunSync().get

  private def buildZipBytes(entries: List[(String, Array[Byte])]): Array[Byte] =
    val baos = new java.io.ByteArrayOutputStream()
    val zos = new java.util.zip.ZipOutputStream(baos)
    try
      entries.foreach { case (name, data) =>
        zos.putNextEntry(new java.util.zip.ZipEntry(name))
        zos.write(data)
        zos.closeEntry()
      }
    finally zos.close()
    baos.toByteArray

  private def readZipEntries(bytes: Array[Byte]): Map[String, Array[Byte]] =
    val map = scala.collection.mutable.Map.empty[String, Array[Byte]]
    val zis = new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(bytes))
    try
      var entry = zis.getNextEntry
      while entry != null do
        if !entry.isDirectory then map.put(entry.getName, zis.readAllBytes())
        zis.closeEntry()
        entry = zis.getNextEntry
    finally zis.close()
    map.toMap

  test("office-open-apps returns apps list for docx/pptx/xlsx and always includes system default on supported OS") {
    withTempCache { cache =>
      val rt = officeOnlyRoutes(cache)
      for ext <- List("docx", "pptx", "xlsx") do
        val resp = get(rt, s"/api/office-open-apps?ext=$ext").get
        assertEquals(resp.status, Status.Ok)
        val json = io.circe.parser.parse(resp.as[String].unsafeRunSync()).toOption.get
        assertEquals(json.hcursor.get[String]("ext").toOption, Some(ext))
        val apps = json.hcursor.downField("apps").focus.flatMap(_.asArray).getOrElse(Vector.empty)
        assert(apps.nonEmpty, s"Expected non-empty apps for $ext")
        assert(apps.exists(_.hcursor.get[String]("id").toOption.contains("system")))
    }
  }

  test("office open-in-app enforces NfFilePolicy path security and rejects missing or credential files") {
    withTempCache { cache =>
      val rt = officeOnlyRoutes(cache)
      // Empty path -> 400
      val rMissing = postJson(rt, "/api/office/open-in-app", """{"path":"","app":"system"}""")
      assertEquals(rMissing.status, Status.BadRequest)

      // Credential path -> 403
      withTempDir { dir =>
        val envFile = dir.resolve(".env")
        Files.writeString(envFile, "SECRET=1")
        val rCred = postJson(
          rt,
          "/api/office/open-in-app",
          io.circe.Json.obj("path" := envFile.toRealPath().toString, "app" := "system").noSpaces
        )
        assertEquals(rCred.status, Status.Forbidden)
      }

      // Non-existent file -> 404
      val rNotFound = postJson(
        rt,
        "/api/office/open-in-app",
        io.circe.Json.obj("path" := "/no/such/file/demo.docx", "app" := "system").noSpaces
      )
      assertEquals(rNotFound.status, Status.NotFound)

      // Unknown app id -> 400
      withSeedFile("demo.docx", "PK".getBytes(StandardCharsets.UTF_8)) { (f, _) =>
        val rBadApp = postJson(
          rt,
          "/api/office/open-in-app",
          io.circe.Json.obj("path" := f.toRealPath().toString, "app" := "nonexistent-editor").noSpaces
        )
        assertEquals(rBadApp.status, Status.BadRequest)
      }
    }
  }

  test("office/meta returns mtimeMs and size and enforces NfFilePolicy") {
    withTempCache { cache =>
      val rt = officeOnlyRoutes(cache)
      withSeedFile("meta.docx", "hello-docx".getBytes(StandardCharsets.UTF_8)) { (f, _) =>
        val resp = get(rt, s"/api/office/meta?path=${url(f)}").get
        assertEquals(resp.status, Status.Ok)
        val json = io.circe.parser.parse(resp.as[String].unsafeRunSync()).toOption.get
        assertEquals(json.hcursor.get[Long]("size").toOption, Some(10L))
        assert(json.hcursor.get[Long]("mtimeMs").toOption.exists(_ > 0L))
      }
    }
  }

  test("docx/save patches word/document.xml, preserves styles and media, and enforces mtime optimistic lock") {
    withTempCache { cache =>
      val initialDocXml =
        """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
          |<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
          |  <w:body>
          |    <w:p><w:r><w:t>Old</w:t></w:r></w:p>
          |    <w:sectPr><w:pgSz w:w="12240" w:h="15840"/></w:sectPr>
          |  </w:body>
          |</w:document>""".stripMargin.getBytes(StandardCharsets.UTF_8)
      val stylesBytes = "<w:styles/>".getBytes(StandardCharsets.UTF_8)
      val mediaBytes = Array[Byte](1, 2, 3, 4)
      val zipBytes = buildZipBytes(
        List(
          "word/document.xml" -> initialDocXml,
          "word/styles.xml" -> stylesBytes,
          "word/media/image1.png" -> mediaBytes
        )
      )

      withSeedFile("sample.docx", zipBytes) { (f, _) =>
        val rt = officeOnlyRoutes(cache)
        val mtime0 = Files.getLastModifiedTime(f).toMillis

        // Stale mtime -> 409 Conflict
        val conflictPayload = io.circe.Json.obj(
          "path" := f.toRealPath().toString,
          "expectedMtimeMs" := (mtime0 - 5000L),
          "blocks" := List(
            io.circe.Json.obj("kind" := "h1", "runs" := List(io.circe.Json.obj("text" := "ShouldFail")))
          )
        )
        val conflictResp = postJson(rt, "/api/office/docx/save", conflictPayload.noSpaces)
        assertEquals(conflictResp.status, Status.Conflict)

        // Matching mtime -> 200 OK
        val okPayload = io.circe.Json.obj(
          "path" := f.toRealPath().toString,
          "expectedMtimeMs" := mtime0,
          "blocks" := List(
            io.circe.Json.obj("kind" := "h1", "runs" := List(io.circe.Json.obj("text" := "Updated Title"))),
            io.circe.Json.obj(
              "kind" := "p",
              "runs" := List(
                io.circe.Json.obj("text" := "BoldText", "bold" := true, "highlight" := true)
              )
            )
          )
        )
        val okResp = postJson(rt, "/api/office/docx/save", okPayload.noSpaces)
        assertEquals(okResp.status, Status.Ok)

        val updatedEntries = readZipEntries(Files.readAllBytes(f))
        assertEquals(new String(updatedEntries("word/styles.xml"), StandardCharsets.UTF_8), "<w:styles/>")
        assertEquals(updatedEntries("word/media/image1.png").toList, mediaBytes.toList)
        val docStr = new String(updatedEntries("word/document.xml"), StandardCharsets.UTF_8)
        assert(docStr.contains("Updated Title"), docStr)
        assert(docStr.contains("BoldText"), docStr)
        assert(docStr.contains("Heading1"), docStr)
        assert(docStr.contains("sectPr"), docStr)
      }
    }
  }

  test("xlsx/save patches cell values while preserving styles and enforces mtime optimistic lock") {
    withTempCache { cache =>
      val wbXml =
        """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
          |<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
          |  <sheets><sheet name="Sheet1" sheetId="1" r:id="rId1"/></sheets>
          |</workbook>""".stripMargin.getBytes(StandardCharsets.UTF_8)
      val wbRels =
        """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
          |<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
          |  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/>
          |</Relationships>""".stripMargin.getBytes(StandardCharsets.UTF_8)
      val sheet1Xml =
        """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
          |<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
          |  <sheetData>
          |    <row r="1"><c r="A1" s="5" t="inlineStr"><is><t>Item</t></is></c><c r="B1"><v>10</v></c></row>
          |  </sheetData>
          |</worksheet>""".stripMargin.getBytes(StandardCharsets.UTF_8)

      val zipBytes = buildZipBytes(
        List(
          "xl/workbook.xml" -> wbXml,
          "xl/_rels/workbook.xml.rels" -> wbRels,
          "xl/worksheets/sheet1.xml" -> sheet1Xml
        )
      )

      withSeedFile("budget.xlsx", zipBytes) { (f, _) =>
        val rt = officeOnlyRoutes(cache)
        val mtime0 = Files.getLastModifiedTime(f).toMillis

        // Conflict check
        val conflictResp = postJson(
          rt,
          "/api/office/xlsx/save",
          io.circe.Json
            .obj(
              "path" := f.toRealPath().toString,
              "expectedMtimeMs" := (mtime0 - 1000L),
              "edits" := List(io.circe.Json.obj("sheetIndex" := 0, "row" := 0, "col" := 0, "value" := "X"))
            )
            .noSpaces
        )
        assertEquals(conflictResp.status, Status.Conflict)

        // Valid save
        val okResp = postJson(
          rt,
          "/api/office/xlsx/save",
          io.circe.Json
            .obj(
              "path" := f.toRealPath().toString,
              "expectedMtimeMs" := mtime0,
              "edits" := List(
                io.circe.Json
                  .obj("sheetIndex" := 0, "row" := 0, "col" := 0, "value" := "UpdatedItem", "isNumber" := false),
                io.circe.Json.obj("sheetIndex" := 0, "row" := 0, "col" := 1, "value" := "99", "isNumber" := true),
                io.circe.Json.obj("sheetIndex" := 0, "row" := 1, "col" := 0, "value" := "NewRow", "isNumber" := false)
              )
            )
            .noSpaces
        )
        assertEquals(okResp.status, Status.Ok)

        val updatedEntries = readZipEntries(Files.readAllBytes(f))
        val sheetStr = new String(updatedEntries("xl/worksheets/sheet1.xml"), StandardCharsets.UTF_8)
        assert(sheetStr.contains("UpdatedItem"), sheetStr)
        assert(sheetStr.contains("""s="5""""), sheetStr)
        assert(sheetStr.contains("<v>99</v>"), sheetStr)
        assert(sheetStr.contains("NewRow"), sheetStr)
      }
    }
  }

  test("pptx/save-notes creates or updates notesSlide xml and enforces mtime optimistic lock") {
    withTempCache { cache =>
      val ctXml =
        """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
          |<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
          |  <Default Extension="xml" ContentType="application/xml"/>
          |</Types>""".stripMargin.getBytes(StandardCharsets.UTF_8)
      val presXml =
        """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
          |<p:presentation xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
          |  <p:sldIdLst><p:sldId id="256" r:id="rId1"/></p:sldIdLst>
          |</p:presentation>""".stripMargin.getBytes(StandardCharsets.UTF_8)
      val presRels =
        """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
          |<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
          |  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slide" Target="slides/slide1.xml"/>
          |</Relationships>""".stripMargin.getBytes(StandardCharsets.UTF_8)
      val slide1 = """<p:sld xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main"/>""".getBytes(
        StandardCharsets.UTF_8
      )

      val zipBytes = buildZipBytes(
        List(
          "[Content_Types].xml" -> ctXml,
          "ppt/presentation.xml" -> presXml,
          "ppt/_rels/presentation.xml.rels" -> presRels,
          "ppt/slides/slide1.xml" -> slide1
        )
      )

      withSeedFile("deck.pptx", zipBytes) { (f, _) =>
        val rt = officeOnlyRoutes(cache)
        val mtime0 = Files.getLastModifiedTime(f).toMillis

        val conflictResp = postJson(
          rt,
          "/api/office/pptx/save-notes",
          io.circe.Json
            .obj(
              "path" := f.toRealPath().toString,
              "expectedMtimeMs" := (mtime0 - 2000L),
              "notes" := io.circe.Json.obj("1" := "StaleNote")
            )
            .noSpaces
        )
        assertEquals(conflictResp.status, Status.Conflict)

        val okResp = postJson(
          rt,
          "/api/office/pptx/save-notes",
          io.circe.Json
            .obj(
              "path" := f.toRealPath().toString,
              "expectedMtimeMs" := mtime0,
              "notes" := io.circe.Json.obj("1" := "第一页演讲备注\n第二行")
            )
            .noSpaces
        )
        assertEquals(okResp.status, Status.Ok)

        val updatedEntries = readZipEntries(Files.readAllBytes(f))
        val notesXml = new String(updatedEntries("ppt/notesSlides/notesSlide1.xml"), StandardCharsets.UTF_8)
        assert(notesXml.contains("第一页演讲备注"), notesXml)
        assert(notesXml.contains("第二行"), notesXml)
        val ctStr = new String(updatedEntries("[Content_Types].xml"), StandardCharsets.UTF_8)
        assert(ctStr.contains("notesSlide1.xml"), ctStr)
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
