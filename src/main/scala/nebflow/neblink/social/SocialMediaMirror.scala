package nebflow.neblink.social

import cats.effect.IO
import nebflow.neblink.core.{AttachmentFetch, AttachmentSummary}

import java.security.MessageDigest
import java.util.Locale

sealed trait MirrorOutcome
object MirrorOutcome:
  final case class Mirrored(localPath: String, sha256: String) extends MirrorOutcome
  final case class Placeholder(reason: String) extends MirrorOutcome

sealed trait LocalMediaStatus
object LocalMediaStatus:
  final case class Available(localPath: os.Path) extends LocalMediaStatus
  final case class Missing(reason: String) extends LocalMediaStatus

object SocialMediaMirror:
  def sha256Hex(bytes: Array[Byte]): String =
    val md = MessageDigest.getInstance("SHA-256")
    md.digest(bytes).map("%02x".format(_)).mkString

  def sanitizeSegment(raw: String): String =
    val cleaned = Option(raw).getOrElse("").trim.replaceAll("[^A-Za-z0-9._-]", "_")
    if cleaned.isEmpty || cleaned == "." || cleaned == ".." then "unknown" else cleaned

  def sanitizeFileName(raw: String): String =
    val base = Option(raw).getOrElse("attachment").trim
    val leaf = base.split("[/\\\\]").lastOption.getOrElse("attachment")
    val cleaned = leaf.replaceAll("[\\p{Cntrl}<>:\"|?*]", "_")
    if cleaned.isEmpty || cleaned == "." || cleaned == ".." then "attachment" else cleaned

  def targetPath(mediaRoot: os.Path, conversationId: String, attachmentId: String, name: String): os.Path =
    mediaRoot / sanitizeSegment(conversationId) / s"${sanitizeSegment(attachmentId)}-${sanitizeFileName(name)}"

  /**
   * Seed the local media mirror directly from an already-staged upload file so subsequent
   * `pullConversation` / `mirrorAttachment` hits on self-sent attachments do not re-download
   * the bytes from neblink-server.
   */
  def seedFromLocalFile(
    mediaRoot: os.Path,
    conversationId: String,
    attachmentId: String,
    name: String,
    sourcePath: os.Path
  ): IO[Option[os.Path]] =
    IO.blocking {
      if !os.isFile(sourcePath) || conversationId.trim.isEmpty || attachmentId.trim.isEmpty then None
      else
        val dest = targetPath(mediaRoot, conversationId, attachmentId, name)
        os.makeDir.all(dest / os.up)
        try
          os.move(sourcePath, dest, replaceExisting = true)
        catch
          case _: Throwable =>
            val tmp = dest / os.up / s".${dest.last}.tmp"
            os.copy.over(sourcePath, tmp, createFolders = true)
            os.move(tmp, dest, replaceExisting = true)
            os.remove(sourcePath)
        Some(dest)
    }.handleError(_ => None)

  def mirrorAttachment(
    mediaRoot: os.Path,
    conversationId: String,
    att: AttachmentSummary,
    download: String => IO[Either[String, AttachmentFetch]]
  ): IO[MirrorOutcome] =
    val dest = targetPath(mediaRoot, conversationId, att.id, att.name)
    val expectedSha = Option(att.sha256).map(_.trim.toLowerCase(Locale.ROOT)).filter(_.nonEmpty)

    val checkExisting = IO.blocking {
      if os.isFile(dest) then
        val actual = sha256Hex(os.read.bytes(dest))
        expectedSha match
          case Some(exp) if !actual.equalsIgnoreCase(exp) => None
          case _                                          => Some(MirrorOutcome.Mirrored(dest.toString, actual))
      else None
    }.handleError(_ => None)

    checkExisting.flatMap {
      case Some(already) => IO.pure(already)
      case None =>
        download(att.id).flatMap {
          case Left(err) =>
            IO.pure(MirrorOutcome.Placeholder(s"download_failed: $err"))
          case Right(fetch) if fetch.status == 410 =>
            IO.pure(MirrorOutcome.Placeholder("attachment_expired"))
          case Right(fetch) if fetch.status == 404 =>
            IO.pure(MirrorOutcome.Placeholder("attachment_not_found"))
          case Right(fetch) if fetch.status < 200 || fetch.status >= 300 =>
            IO.pure(MirrorOutcome.Placeholder(s"download_http_${fetch.status}"))
          case Right(fetch) =>
            val actualSha = sha256Hex(fetch.bytes)
            expectedSha match
              case Some(exp) if !actualSha.equalsIgnoreCase(exp) =>
                IO.pure(MirrorOutcome.Placeholder(s"sha256_mismatch: expected=$exp actual=$actualSha"))
              case _ =>
                IO.blocking {
                  os.makeDir.all(dest / os.up)
                  val tmp = dest / os.up / s".${dest.last}.tmp"
                  os.write.over(tmp, fetch.bytes, createFolders = true)
                  os.move(tmp, dest, replaceExisting = true)
                  MirrorOutcome.Mirrored(dest.toString, actualSha): MirrorOutcome
                }.handleError(e => MirrorOutcome.Placeholder(s"write_failed: ${e.getMessage}"))
        }
    }

  def inspectLocalAttachment(
    storedMediaPath: Option[String],
    att: AttachmentSummary,
    mediaRoot: os.Path,
    conversationId: String
  ): LocalMediaStatus =
    val parsedMap = SocialHistoryStore.parseMediaPaths(storedMediaPath)
    val candidate = parsedMap
      .get(att.id)
      .orElse(parsedMap.get("default"))
      .map(os.Path(_, mediaRoot))
      .orElse {
        val fallback = targetPath(mediaRoot, conversationId, att.id, att.name)
        if os.isFile(fallback) then Some(fallback) else None
      }

    candidate match
      case Some(p) if os.isFile(p) =>
        LocalMediaStatus.Available(p)
      case Some(_) =>
        LocalMediaStatus.Missing("attachment_missing_on_disk")
      case None =>
        val reason =
          if att.state.startsWith("placeholder:") then att.state.stripPrefix("placeholder:")
          else if att.state.equalsIgnoreCase("expired") then "attachment_expired"
          else "attachment_not_mirrored"
        LocalMediaStatus.Missing(reason)

  def findMirroredFile(mediaRoot: os.Path, attachmentId: String): Option[os.Path] =
    if !os.isDir(mediaRoot) then None
    else
      val prefix = s"${sanitizeSegment(attachmentId)}-"
      os.walk(mediaRoot)
        .find(p => os.isFile(p) && p.last.startsWith(prefix))
end SocialMediaMirror
