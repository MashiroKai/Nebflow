package nebflow.gateway.rest

import cats.effect.IO
import cats.syntax.parallel.*
import io.circe.Json
import io.circe.syntax.*
import munit.CatsEffectSuite
import nebflow.core.CanvasNotesStore
import nebflow.gateway.*
import nebflow.shared.{NebflowServiceConfig, PathUtil, ServiceLlmConfig}
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.headers.Authorization

import scala.concurrent.duration.*

class CanvasNotesRoutesSpec extends CatsEffectSuite:

  override def munitIOTimeout: FiniteDuration = 60.seconds

  private val TestToken = "test-token-canvas-notes"
  private val tempRoot: os.Path = os.pwd / "target" / "test-canvas-notes"
  private val originalRoot = PathUtil.dataRoot

  override def beforeAll(): Unit =
    os.remove.all(tempRoot)
    os.makeDir.all(tempRoot)
    PathUtil.setDataRoot(tempRoot)

  override def afterAll(): Unit =
    PathUtil.setDataRoot(originalRoot)
    os.remove.all(tempRoot)

  private def bearer(req: Request[IO]): Request[IO] =
    req.putHeaders(Authorization(Credentials.Token(AuthScheme.Bearer, TestToken)))

  private def mkRoutes(): HttpRoutes[IO] =
    PathUtil.setDataRoot(tempRoot)
    new RestApiRoutes(
      tokenRef = cats.effect.Ref.unsafe[IO, String](TestToken),
      configRef = cats.effect.Ref.unsafe[IO, NebflowServiceConfig](
        NebflowServiceConfig(llm = ServiceLlmConfig(providers = Map.empty))
      ),
      sharedResources = null,
      sessionStore = null,
      wsRoutes = null,
      neblinkService = None,
      ttsService = None
    ).routes

  private def send(req: Request[IO], auth: Boolean = true): IO[(Status, Json)] =
    val authed = if auth then bearer(req) else req
    mkRoutes()(authed).value.map(_.getOrElse(fail(s"route fell through: ${req.uri}"))).flatMap { resp =>
      resp.as[Json].map(body => (resp.status, body))
    }

  private def notesUri(path: String, id: Option[String] = None): Uri =
    val base = Uri.unsafeFromString("/canvas/notes").withQueryParam("path", path)
    id.fold(base)(i => base.withQueryParam("id", i))

  test("unauthenticated request is rejected with 403") {
    val req = Request[IO](Method.GET, notesUri("/tmp/docs/sample.md"))
    send(req, auth = false).map { case (st, _) =>
      assertEquals(st, Status.Forbidden)
    }
  }

  test("CRUD lifecycle: empty read -> create -> update -> delete") {
    val docPath = "/tmp/canvas-notes-test/arch.md"
    for
      (st0, body0) <- send(Request[IO](Method.GET, notesUri(docPath)))
      _ = assertEquals(st0, Status.Ok)
      _ = assertEquals(body0.hcursor.downField("notes").as[List[Json]].toOption.getOrElse(Nil), Nil)

      createPayload = Json.obj(
        "path" -> docPath.asJson,
        "color" -> "yellow".asJson,
        "quote" -> Json.obj(
          "exact" -> "侧车 JSON 独立持久化".asJson,
          "prefix" -> "采用".asJson,
          "suffix" -> "方案".asJson,
          "heading" -> "1. 架构".asJson
        ),
        "note" -> "零侵入原文档".asJson
      )
      (st1, body1) <- send(Request[IO](Method.POST, Uri.unsafeFromString("/canvas/notes")).withEntity(createPayload))
      _ = assertEquals(st1, Status.Ok)
      noteId = body1.hcursor.downField("note").downField("id").as[String].toOption.getOrElse("")
      _ = assert(noteId.startsWith("cn-"), s"unexpected noteId: $noteId")

      (st2, body2) <- send(Request[IO](Method.GET, notesUri(docPath)))
      _ = assertEquals(st2, Status.Ok)
      notes2 = body2.hcursor.downField("notes").as[List[Json]].toOption.getOrElse(Nil)
      _ = assertEquals(notes2.size, 1)
      _ = assertEquals(notes2.head.hcursor.downField("color").as[String].toOption, Some("yellow"))

      patchPayload = Json.obj(
        "path" -> docPath.asJson,
        "id" -> noteId.asJson,
        "color" -> "blue".asJson,
        "note" -> "更新后的批注".asJson
      )
      (st3, body3) <- send(Request[IO](Method.PATCH, Uri.unsafeFromString("/canvas/notes")).withEntity(patchPayload))
      _ = assertEquals(st3, Status.Ok)
      _ = assertEquals(body3.hcursor.downField("note").downField("color").as[String].toOption, Some("blue"))
      _ = assertEquals(body3.hcursor.downField("note").downField("note").as[String].toOption, Some("更新后的批注"))

      (st4, body4) <- send(Request[IO](Method.DELETE, notesUri(docPath, Some(noteId))))
      _ = assertEquals(st4, Status.Ok)
      _ = assertEquals(body4.hcursor.downField("notes").as[List[Json]].toOption.getOrElse(Nil), Nil)
    yield ()
  }

  test("notes are isolated per document path") {
    val docA = "D:/workspace/docs/a.pdf"
    val docB = "D:/workspace/docs/b.pdf"
    val payloadA = Json.obj(
      "path" -> docA.asJson,
      "color" -> "green".asJson,
      "quote" -> Json.obj("exact" -> "PDF page 1 quote".asJson, "page" -> 1.asJson)
    )
    for
      (st1, _) <- send(Request[IO](Method.POST, Uri.unsafeFromString("/canvas/notes")).withEntity(payloadA))
      _ = assertEquals(st1, Status.Ok)
      (stB, bodyB) <- send(Request[IO](Method.GET, notesUri(docB)))
      _ = assertEquals(stB, Status.Ok)
      _ = assertEquals(bodyB.hcursor.downField("notes").as[List[Json]].toOption.getOrElse(Nil), Nil)
    yield ()
  }

  test("path traversal, credential paths, and invalid colors are rejected") {
    val traversal = Request[IO](Method.GET, notesUri("/tmp/docs/../../etc/passwd"))
    val relative = Request[IO](Method.GET, notesUri("relative/path.md"))
    val cred = Request[IO](Method.GET, notesUri("/tmp/project/secrets/api-key.json"))
    val badColor = Request[IO](Method.POST, Uri.unsafeFromString("/canvas/notes")).withEntity(
      Json.obj(
        "path" -> "/tmp/docs/ok.md".asJson,
        "color" -> "neon-red".asJson,
        "quote" -> Json.obj("exact" -> "hello".asJson)
      )
    )
    for
      (stTrav, _) <- send(traversal)
      _ = assertEquals(stTrav, Status.BadRequest)
      (stRel, _) <- send(relative)
      _ = assertEquals(stRel, Status.BadRequest)
      (stCred, _) <- send(cred)
      _ = assertEquals(stCred, Status.Forbidden)
      (stCol, _) <- send(badColor)
      _ = assertEquals(stCol, Status.BadRequest)
    yield ()
  }

  test("concurrent atomic writes preserve all notes without corruption") {
    val docPath = "/tmp/canvas-notes-test/concurrent.html"
    val creates = (1 to 12).toList.parTraverse { idx =>
      val payload = Json.obj(
        "path" -> docPath.asJson,
        "color" -> "purple".asJson,
        "quote" -> Json.obj("exact" -> s"concurrent snippet #$idx".asJson),
        "note" -> s"note $idx".asJson
      )
      send(Request[IO](Method.POST, Uri.unsafeFromString("/canvas/notes")).withEntity(payload))
    }
    for
      results <- creates
      _ = results.foreach { case (st, _) => assertEquals(st, Status.Ok) }
      (stGet, bodyGet) <- send(Request[IO](Method.GET, notesUri(docPath)))
      _ = assertEquals(stGet, Status.Ok)
      notes = bodyGet.hcursor.downField("notes").as[List[Json]].toOption.getOrElse(Nil)
      _ = assertEquals(notes.size, 12)
      file = CanvasNotesStore.sidecarFile(CanvasNotesStore.docKeyFor(docPath))
      _ = assert(os.isFile(file))
    yield ()
  }
