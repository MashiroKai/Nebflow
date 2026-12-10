package nebflow.gateway

import cats.effect.{IO, Ref, Resource}
import cats.syntax.all.*
import io.circe.syntax.*
import io.circe.{Decoder, Json}
import nebflow.shared.{NebflowLogger, PathUtil}
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.dsl.io.*
import org.typelevel.ci.CIString

import java.io.BufferedInputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.{Files, Path, StandardOpenOption}
import java.security.MessageDigest
import java.util.UUID

/**
 * Binary streaming & chunked HTTP upload routes for main/bot chat attachments.
 *
 * Endpoints (mounted under `/api` in RestApiRoutes):
 *   - `POST /api/uploads/single?sessionId=...&name=...&mimeType=...&sha256=...`
 *     Fast single-request binary upload for files <= ChunkSizeBytes (or any file <= MaxFileBytes).
 *   - `POST /api/uploads/init`
 *     Initialize a chunked upload session for large files.
 *   - `PUT  /api/uploads/:uploadId/chunks/:index`
 *     Idempotent positional binary chunk upload (supports concurrent & out-of-order chunks).
 *   - `POST /api/uploads/:uploadId/complete`
 *     Verify completeness, size, and SHA-256, then atomically commit via [[AttachmentCommitService]].
 */
private[gateway] object UploadRoutes:

  private val logger = NebflowLogger.forName("nebflow.uploads")

  val ChunkSizeBytes: Int = 2 * 1024 * 1024
  val MinChunkSizeBytes: Int = 256 * 1024
  val MaxChunkSizeBytes: Int = 4 * 1024 * 1024
  val MaxFileBytes: Long = 256L * 1024 * 1024
  val StagingTtlMs: Long = 24L * 60 * 60 * 1000

  final case class UploadSession(
    uploadId: String,
    sessionId: String,
    scopeSegment: String,
    owner: GatewayOwnership.Principal,
    name: String,
    mimeType: String,
    size: Long,
    chunkSize: Int,
    totalChunks: Int,
    expectedSha256: Option[String],
    partFile: Path,
    completedChunks: Set[Int],
    createdAtMs: Long
  )

  private val sessionsRef: Ref[IO, Map[String, UploadSession]] = Ref.unsafe(Map.empty)

  private final case class InitReq(
    sessionId: String,
    name: String,
    mimeType: Option[String],
    size: Long,
    chunkSize: Option[Int],
    totalChunks: Option[Int],
    sha256: Option[String]
  )

  private given Decoder[InitReq] = Decoder.forProduct7(
    "sessionId",
    "name",
    "mimeType",
    "size",
    "chunkSize",
    "totalChunks",
    "sha256"
  )(InitReq.apply)

  private final case class CompleteReq(sha256: Option[String])
  private given Decoder[CompleteReq] = Decoder.forProduct1("sha256")(CompleteReq.apply)

  private final case class StreamTooLarge() extends RuntimeException("upload exceeds max size")

  private def stagingDir: Path =
    PathUtil.dataRoot.toNIO.resolve("uploads").resolve(".staging")

  private def uploadRootFor(sessionId: String): Path =
    PathUtil.dataRoot.toNIO.resolve("uploads").resolve(sessionId)

  private def errJson(status: Status, code: String, msg: String): IO[Response[IO]] =
    IO.pure(
      Response[IO](status = status)
        .withEntity(Json.obj("ok" -> false.asJson, "code" -> code.asJson, "error" -> msg.asJson))
    )

  private def buildResourceKey(rawName: String, sha: String): ResourceKey =
    val trimmed = Option(rawName).map(_.trim).filter(_.nonEmpty).getOrElse("file")
    val dotIdx = trimmed.lastIndexOf('.')
    val (stemRaw, extRaw) =
      if dotIdx > 0 && dotIdx < trimmed.length - 1 then (trimmed.substring(0, dotIdx), trimmed.substring(dotIdx + 1))
      else (trimmed, "")
    val stem = stemRaw
      .replaceAll("[^A-Za-z0-9._-]", "_")
      .replaceAll("_+", "_")
      .dropWhile(c => c == '.' || c == '_' || c == '-')
      .take(64)
    val ext = extRaw.replaceAll("[^A-Za-z0-9]", "").take(16)
    val safeStem = if stem.isEmpty || !stem.head.isLetterOrDigit then s"f_${sha.take(8)}" else stem
    val candidate =
      val prefix = s"${System.nanoTime()}_$safeStem"
      if ext.nonEmpty then s"$prefix.$ext" else prefix
    ResourceKey
      .from(candidate)
      .getOrElse(
        ResourceKey
          .from(s"${System.nanoTime()}_${sha.take(12)}${if ext.nonEmpty then s".$ext" else ""}")
          .toOption
          .get
      )

  private def sha256OfFile(path: Path): IO[String] =
    IO.blocking {
      val md = MessageDigest.getInstance("SHA-256")
      val buf = new Array[Byte](64 * 1024)
      val in = new BufferedInputStream(Files.newInputStream(path))
      try
        var read = in.read(buf)
        while read != -1 do
          if read > 0 then md.update(buf, 0, read)
          read = in.read(buf)
      finally in.close()
      md.digest().map("%02x".format(_)).mkString
    }

  private def streamToFile(
    body: fs2.Stream[IO, Byte],
    target: Path,
    maxBytes: Long
  ): IO[Either[String, (Long, String)]] =
    IO.blocking(Files.createDirectories(target.getParent)) *>
      Resource
        .make(
          IO.blocking(
            FileChannel.open(
              target,
              StandardOpenOption.CREATE,
              StandardOpenOption.WRITE,
              StandardOpenOption.TRUNCATE_EXISTING
            )
          )
        )(ch => IO.blocking(ch.close()).handleError(_ => ()))
        .use { ch =>
          val md = MessageDigest.getInstance("SHA-256")
          body.chunks
            .evalMapAccumulate(0L) { (written, chunk) =>
              IO.blocking {
                val next = written + chunk.size
                if next > maxBytes then throw StreamTooLarge()
                val bytes = chunk.toArray[Byte]
                md.update(bytes)
                val bb = ByteBuffer.wrap(bytes)
                while bb.hasRemaining do ch.write(bb)
                (next, next)
              }
            }
            .compile
            .last
            .flatMap { count =>
              IO.blocking(ch.force(false)) *>
                IO.pure(Right((count.map(_._2).getOrElse(0L), md.digest().map("%02x".format(_)).mkString)))
            }
            .handleErrorWith {
              case _: StreamTooLarge => IO.pure(Left("UPLOAD_TOO_LARGE"))
              case e =>
                logger.warn(s"upload stream failed: ${e.getMessage}").as(Left("UPLOAD_IO_ERROR"))
            }
        }

  private def writeChunkAtOffset(
    body: fs2.Stream[IO, Byte],
    partFile: Path,
    offset: Long,
    expectedBytes: Long
  ): IO[Either[(Status, String, String), (Long, String)]] =
    IO.blocking(Files.createDirectories(partFile.getParent)) *>
      Resource
        .make(
          IO.blocking(FileChannel.open(partFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE))
        )(ch => IO.blocking(ch.close()).handleError(_ => ()))
        .use { ch =>
          val md = MessageDigest.getInstance("SHA-256")
          body.chunks
            .evalMapAccumulate(0L) { (written, chunk) =>
              IO.blocking {
                val next = written + chunk.size
                if next > expectedBytes then throw StreamTooLarge()
                val bytes = chunk.toArray[Byte]
                md.update(bytes)
                val bb = ByteBuffer.wrap(bytes)
                var pos = offset + written
                while bb.hasRemaining do
                  val n = ch.write(bb, pos)
                  pos += n
                (next, next)
              }
            }
            .compile
            .last
            .flatMap { count =>
              val total = count.map(_._2).getOrElse(0L)
              if total != expectedBytes then
                IO.pure(
                  Left(
                    (
                      Status.BadRequest,
                      "UPLOAD_CHUNK_SIZE_MISMATCH",
                      s"expected $expectedBytes bytes for chunk, got $total"
                    )
                  )
                )
              else
                IO.blocking(ch.force(false)) *>
                  IO.pure(Right((total, md.digest().map("%02x".format(_)).mkString)))
            }
            .handleErrorWith {
              case _: StreamTooLarge =>
                IO.pure(
                  Left((Status.PayloadTooLarge, "UPLOAD_CHUNK_TOO_LARGE", "chunk exceeded declared size"))
                )
              case e =>
                logger
                  .warn(s"chunk write failed: ${e.getMessage}")
                  .as(
                    Left((Status.InternalServerError, "UPLOAD_IO_ERROR", s"chunk write failed: ${e.getMessage}"))
                  )
            }
        }

  def sweepStaleStaging(nowMs: Long = System.currentTimeMillis()): IO[Int] =
    IO.blocking {
      val dir = stagingDir
      if !Files.isDirectory(dir) then 0
      else
        var removed = 0
        val stream = Files.list(dir)
        try
          stream.forEach { p =>
            try
              val mtime = Files.getLastModifiedTime(p).toMillis
              if Files.isRegularFile(p) && (nowMs - mtime) > StagingTtlMs then
                if Files.deleteIfExists(p) then removed += 1
            catch case _: Throwable => ()
          }
        finally stream.close()
        removed
    }.handleError(_ => 0)

  private def authenticateUpload(ctx: RestApiCtx, req: Request[IO]): IO[Either[Response[IO], OwnerAccess]] =
    OwnerAccess.authenticate(ctx, req, GatewayAuth.Rails.ApiFull).flatMap {
      case None =>
        errJson(Status.Unauthorized, "UPLOAD_AUTH_REQUIRED", "A valid account session is required").map(Left(_))
      case Some(access) if access.principal == GatewayOwnership.Unknown =>
        errJson(Status.Forbidden, "UPLOAD_AUTH_REQUIRED", "A valid account session is required").map(Left(_))
      case Some(access) =>
        IO.pure(Right(access))
    }

  def routes(ctx: RestApiCtx): HttpRoutes[IO] =
    HttpRoutes.of[IO] {
      case req @ POST -> Root / "uploads" / "single" =>
        authenticateUpload(ctx, req).flatMap {
          case Left(resp) => IO.pure(resp)
          case Right(access) =>
            val sessionId = req.params.getOrElse("sessionId", "").trim
            val rawName = req.params.getOrElse("name", "file").trim
            val mimeType = req.params.getOrElse("mimeType", "application/octet-stream").trim
            val expectedSha = req.params.get("sha256").map(_.trim.toLowerCase).filter(_.nonEmpty)
            val declared = req.contentLength.getOrElse(0L)
            AttachmentScope.segmentOf(sessionId) match
              case None =>
                errJson(Status.BadRequest, "UPLOAD_BAD_SESSION", "valid sessionId is required")
              case Some(_) if declared > MaxFileBytes =>
                errJson(
                  Status.PayloadTooLarge,
                  "UPLOAD_TOO_LARGE",
                  s"file exceeds ${MaxFileBytes / (1024 * 1024)} MB limit"
                )
              case Some(sid) =>
                val uploadId = s"up-${UUID.randomUUID().toString}"
                val temp = stagingDir.resolve(s"$uploadId.single")
                streamToFile(req.body, temp, MaxFileBytes)
                  .flatMap {
                    case Left("UPLOAD_TOO_LARGE") =>
                      errJson(
                        Status.PayloadTooLarge,
                        "UPLOAD_TOO_LARGE",
                        s"file exceeds ${MaxFileBytes / (1024 * 1024)} MB limit"
                      )
                    case Left(code) =>
                      errJson(Status.InternalServerError, code, "failed to stream upload")
                    case Right((size, sha256)) =>
                      if expectedSha.exists(_ != sha256) then
                        errJson(Status.BadRequest, "UPLOAD_SHA_MISMATCH", "uploaded file sha256 mismatch")
                      else
                        val key = buildResourceKey(rawName, sha256)
                        val root = uploadRootFor(sessionId)
                        Resource
                          .fromAutoCloseable(IO.blocking(new BufferedInputStream(Files.newInputStream(temp))))
                          .use { in =>
                            AttachmentCommitService.at(root).commit(access, key, s"$sid/${key.value}", in)
                          }
                          .flatMap { target =>
                            logger.info(s"single upload committed: sid=$sid name='$rawName' size=$size path=$target") *>
                              Ok(
                                Json.obj(
                                  "ok" -> true.asJson,
                                  "uploadId" -> uploadId.asJson,
                                  "path" -> target.toString.asJson,
                                  "resourceKey" -> key.value.asJson,
                                  "name" -> rawName.asJson,
                                  "mimeType" -> mimeType.asJson,
                                  "size" -> size.asJson,
                                  "sha256" -> sha256.asJson
                                )
                              )
                          }
                  }
                  .guarantee(IO.blocking(Files.deleteIfExists(temp)).void.handleError(_ => ()))
        }

      case req @ POST -> Root / "uploads" / "init" =>
        authenticateUpload(ctx, req).flatMap {
          case Left(resp) => IO.pure(resp)
          case Right(access) =>
            req.attemptAs[InitReq].value.flatMap {
              case Left(err) =>
                errJson(Status.BadRequest, "UPLOAD_BAD_REQUEST", s"invalid init payload: ${err.message}")
              case Right(init) =>
                val sidOpt = AttachmentScope.segmentOf(init.sessionId.trim)
                if sidOpt.isEmpty then errJson(Status.BadRequest, "UPLOAD_BAD_SESSION", "valid sessionId is required")
                else if init.size <= 0L || init.size > MaxFileBytes then
                  errJson(
                    Status.PayloadTooLarge,
                    "UPLOAD_TOO_LARGE",
                    s"file size must be between 1 and ${MaxFileBytes / (1024 * 1024)} MB"
                  )
                else
                  val sid = sidOpt.get
                  val chunkSize =
                    math.max(MinChunkSizeBytes, math.min(MaxChunkSizeBytes, init.chunkSize.getOrElse(ChunkSizeBytes)))
                  val totalChunks = ((init.size + chunkSize.toLong - 1L) / chunkSize.toLong).toInt
                  if init.totalChunks.exists(_ != totalChunks) then
                    errJson(Status.BadRequest, "UPLOAD_BAD_CHUNKS", s"expected totalChunks=$totalChunks")
                  else
                    val uploadId = s"up-${UUID.randomUUID().toString}"
                    val partFile = stagingDir.resolve(s"$uploadId.part")
                    val session = UploadSession(
                      uploadId = uploadId,
                      sessionId = init.sessionId.trim,
                      scopeSegment = sid,
                      owner = access.principal,
                      name = Option(init.name).map(_.trim).filter(_.nonEmpty).getOrElse("file"),
                      mimeType = init.mimeType.map(_.trim).filter(_.nonEmpty).getOrElse("application/octet-stream"),
                      size = init.size,
                      chunkSize = chunkSize,
                      totalChunks = totalChunks,
                      expectedSha256 = init.sha256.map(_.trim.toLowerCase).filter(_.nonEmpty),
                      partFile = partFile,
                      completedChunks = Set.empty,
                      createdAtMs = System.currentTimeMillis()
                    )
                    sessionsRef.update(_ + (uploadId -> session)) *>
                      sweepStaleStaging().start.void *>
                      Ok(
                        Json.obj(
                          "ok" -> true.asJson,
                          "uploadId" -> uploadId.asJson,
                          "chunkSize" -> chunkSize.asJson,
                          "totalChunks" -> totalChunks.asJson
                        )
                      )
            }
        }

      case req @ PUT -> Root / "uploads" / uploadId / "chunks" / IntVar(index) =>
        authenticateUpload(ctx, req).flatMap {
          case Left(resp) => IO.pure(resp)
          case Right(access) =>
            sessionsRef.get.map(_.get(uploadId)).flatMap {
              case None =>
                errJson(Status.NotFound, "UPLOAD_NOT_FOUND", s"unknown uploadId=$uploadId")
              case Some(s) if s.owner != access.principal =>
                errJson(Status.Forbidden, "UPLOAD_FORBIDDEN", "upload belongs to a different account")
              case Some(s) if index < 0 || index >= s.totalChunks =>
                errJson(Status.BadRequest, "UPLOAD_BAD_CHUNK_INDEX", s"chunk index $index out of [0, ${s.totalChunks})")
              case Some(s) =>
                val offset = index.toLong * s.chunkSize.toLong
                val expectedBytes = math.min(s.chunkSize.toLong, s.size - offset)
                val expectedChunkSha =
                  req.headers.get(CIString("X-Chunk-Sha256")).map(_.head.value.trim.toLowerCase).filter(_.nonEmpty)
                writeChunkAtOffset(req.body, s.partFile, offset, expectedBytes).flatMap {
                  case Left((st, code, msg)) => errJson(st, code, msg)
                  case Right((written, chunkSha)) =>
                    if expectedChunkSha.exists(_ != chunkSha) then
                      errJson(Status.BadRequest, "UPLOAD_CHUNK_SHA_MISMATCH", s"chunk $index sha256 mismatch")
                    else
                      sessionsRef.update { m =>
                        m.get(uploadId) match
                          case Some(cur) => m + (uploadId -> cur.copy(completedChunks = cur.completedChunks + index))
                          case None => m
                      } *>
                        Ok(
                          Json.obj(
                            "ok" -> true.asJson,
                            "uploadId" -> uploadId.asJson,
                            "index" -> index.asJson,
                            "receivedBytes" -> written.asJson,
                            "sha256" -> chunkSha.asJson
                          )
                        )
                }
            }
        }

      case req @ POST -> Root / "uploads" / uploadId / "complete" =>
        authenticateUpload(ctx, req).flatMap {
          case Left(resp) => IO.pure(resp)
          case Right(access) =>
            sessionsRef.get.map(_.get(uploadId)).flatMap {
              case None =>
                errJson(Status.NotFound, "UPLOAD_NOT_FOUND", s"unknown uploadId=$uploadId")
              case Some(s) if s.owner != access.principal =>
                errJson(Status.Forbidden, "UPLOAD_FORBIDDEN", "upload belongs to a different account")
              case Some(s) =>
                val missing = (0 until s.totalChunks).filterNot(s.completedChunks.contains).toList
                if missing.nonEmpty then
                  errJson(
                    Status.BadRequest,
                    "UPLOAD_INCOMPLETE",
                    s"missing ${missing.size} chunk(s): ${missing.take(10).mkString(",")}"
                  )
                else
                  req
                    .attemptAs[CompleteReq]
                    .value
                    .map(_.toOption.flatMap(_.sha256).map(_.trim.toLowerCase).filter(_.nonEmpty))
                    .flatMap { bodySha =>
                      val expectedSha = bodySha.orElse(s.expectedSha256)
                      IO.blocking(Files.size(s.partFile)).attempt.flatMap {
                        case Left(e) =>
                          errJson(
                            Status.InternalServerError,
                            "UPLOAD_IO_ERROR",
                            s"staged file unreadable: ${e.getMessage}"
                          )
                        case Right(actualSize) if actualSize != s.size =>
                          errJson(
                            Status.BadRequest,
                            "UPLOAD_SIZE_MISMATCH",
                            s"expected ${s.size} bytes, got $actualSize"
                          )
                        case Right(_) =>
                          (for
                            sha256 <- sha256OfFile(s.partFile)
                            resp <-
                              if expectedSha.exists(_ != sha256) then
                                errJson(Status.BadRequest, "UPLOAD_SHA_MISMATCH", "final file sha256 mismatch")
                              else
                                val key = buildResourceKey(s.name, sha256)
                                val root = uploadRootFor(s.sessionId)
                                Resource
                                  .fromAutoCloseable(
                                    IO.blocking(new BufferedInputStream(Files.newInputStream(s.partFile)))
                                  )
                                  .use { in =>
                                    AttachmentCommitService
                                      .at(root)
                                      .commit(access, key, s"${s.scopeSegment}/${key.value}", in)
                                  }
                                  .flatMap { target =>
                                    logger.info(
                                      s"chunked upload committed: sid=${s.sessionId} name='${s.name}' size=${s.size} chunks=${s.totalChunks} path=$target"
                                    ) *>
                                      Ok(
                                        Json.obj(
                                          "ok" -> true.asJson,
                                          "uploadId" -> uploadId.asJson,
                                          "path" -> target.toString.asJson,
                                          "resourceKey" -> key.value.asJson,
                                          "name" -> s.name.asJson,
                                          "mimeType" -> s.mimeType.asJson,
                                          "size" -> s.size.asJson,
                                          "sha256" -> sha256.asJson
                                        )
                                      )
                                  }
                          yield resp).guarantee(
                            sessionsRef.update(_ - uploadId) *>
                              IO.blocking(Files.deleteIfExists(s.partFile)).void.handleError(_ => ())
                          )
                      }
                    }
            }
        }
    }

end UploadRoutes
