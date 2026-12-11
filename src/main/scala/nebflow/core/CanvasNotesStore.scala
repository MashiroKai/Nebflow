package nebflow.core

import io.circe.*
import io.circe.syntax.*
import nebflow.shared.PathUtil

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock

/**
 * Canvas 阅读面统一笔记（PDF / Markdown / HTML）侧车 JSON 独立持久化核。
 *
 * 存储位置：`<dataRoot>/notes/<docKey>.json`（`docKey` 为规范文档路径的 SHA-256 前 32 位十六进制），
 * 原文档零侵入、不污染 Git diff。
 */
object CanvasNotesStore:

  val ValidColors: Set[String] = Set("yellow", "green", "blue", "pink", "purple")
  val MaxNotesPerDoc: Int = 500
  val MaxNoteLen: Int = 8000
  val MaxQuoteLen: Int = 4000

  final case class NoteQuote(
    exact: String,
    prefix: String,
    suffix: String,
    page: Option[Int],
    heading: Option[String],
    selector: Option[String]
  )

  final case class CanvasNote(
    id: String,
    color: String,
    quote: NoteQuote,
    note: Option[String],
    createdAt: Long,
    updatedAt: Long
  )

  enum StoreError(val code: String, val message: String):
    case InvalidPath(msg: String) extends StoreError("invalid-path", msg)
    case ForbiddenPath(msg: String) extends StoreError("forbidden-path", msg)
    case InvalidColor(msg: String) extends StoreError("invalid-color", msg)
    case InvalidQuote(msg: String) extends StoreError("invalid-quote", msg)
    case NotFound(msg: String) extends StoreError("not-found", msg)

  given Encoder[NoteQuote] = q =>
    val fields = Vector(
      Some("exact" -> q.exact.asJson),
      Some("prefix" -> q.prefix.asJson),
      Some("suffix" -> q.suffix.asJson),
      q.page.map(p => "page" -> p.asJson),
      q.heading.filter(_.nonEmpty).map(h => "heading" -> h.asJson),
      q.selector.filter(_.nonEmpty).map(s => "selector" -> s.asJson)
    ).flatten
    Json.obj(fields*)

  given Decoder[NoteQuote] = c =>
    for
      exact <- c.downField("exact").as[String]
      prefix <- c.downField("prefix").as[Option[String]].map(_.getOrElse(""))
      suffix <- c.downField("suffix").as[Option[String]].map(_.getOrElse(""))
      page <- c.downField("page").as[Option[Int]]
      heading <- c.downField("heading").as[Option[String]]
      selector <- c.downField("selector").as[Option[String]]
    yield NoteQuote(exact, prefix, suffix, page, heading, selector)

  given Encoder[CanvasNote] = n =>
    val fields = Vector(
      Some("id" -> n.id.asJson),
      Some("color" -> n.color.asJson),
      Some("quote" -> n.quote.asJson),
      n.note.filter(_.nonEmpty).map(txt => "note" -> txt.asJson),
      Some("createdAt" -> n.createdAt.asJson),
      Some("updatedAt" -> n.updatedAt.asJson)
    ).flatten
    Json.obj(fields*)

  given Decoder[CanvasNote] = c =>
    for
      id <- c.downField("id").as[String]
      color <- c.downField("color").as[String]
      quote <- c.downField("quote").as[NoteQuote]
      note <- c.downField("note").as[Option[String]]
      createdAt <- c.downField("createdAt").as[Long]
      updatedAt <- c.downField("updatedAt").as[Long]
    yield CanvasNote(id, color, quote, note, createdAt, updatedAt)

  private val docLocks = Array.fill(64)(new ReentrantLock())

  private def lockFor(docKey: String): ReentrantLock =
    val h = docKey.hashCode
    docLocks(((h % 64) + 64) % 64)

  private val CredentialSegmentPattern =
    """(?i)^(\.ssh|\.gnupg|\.aws|\.kube|secrets|credentials|\.env(\..*)?|auth\.json|id_rsa.*|id_ed25519.*)$""".r

  private def isAcceptedAbsolutePath(p: String): Boolean =
    val s = p.trim
    (s.startsWith("/") && !s.startsWith("//")) ||
    s.matches("""(?i)[a-z]:[/\\].+""") ||
    s.matches("""(?i)(?:\\\\\?\\|//\?/)(?:[a-z]:[/\\].+|unc[/\\][^/\\]+[/\\][^/\\].*)""") ||
    (!s.startsWith("\\\\?\\") && !s.startsWith("//?/") && s.matches("""\\\\[^/\\]+[/\\][^/\\]+(?:[/\\].*)?"""))

  private def canonicalDocPath(raw: String): String =
    var s = raw.trim
    val extUnc = """(?i)^(?:\\\\\?\\|//\?/)UNC[\\/](.*)$""".r
    val extDrive = """(?i)^(?:\\\\\?\\|//\?/)([a-z]:[\\/].*)$""".r
    s = s match
      case extUnc(rest) => "\\\\" + rest
      case extDrive(rest) => rest
      case _ => s
    if s.matches("""(?i)^[a-z]:[/\\].*""") then s.replace('\\', '/').toLowerCase
    else if s.matches("""^\\\\[^\\/]+[\\/][^\\/]+.*""") then s.replace('\\', '/').toLowerCase
    else s

  def validateDocPath(rawPath: String): Either[StoreError, String] =
    val trimmed = Option(rawPath).map(_.trim).getOrElse("")
    if trimmed.isEmpty then Left(StoreError.InvalidPath("path is required"))
    else if trimmed.contains('\u0000') then Left(StoreError.InvalidPath("null byte in path"))
    else
      val segments = trimmed.split("[/\\\\]")
      if segments.exists(seg => seg == ".." || seg == ".") then
        Left(StoreError.InvalidPath("path traversal segments are not allowed"))
      else if !isAcceptedAbsolutePath(trimmed) then Left(StoreError.InvalidPath("path must be an absolute path"))
      else if segments.exists(seg => CredentialSegmentPattern.matches(seg)) then
        Left(StoreError.ForbiddenPath("credential path is forbidden"))
      else Right(trimmed)

  def docKeyFor(normalizedPath: String): String =
    val canonical = canonicalDocPath(normalizedPath)
    val digest = MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8))
    digest.take(16).map("%02x".format(_)).mkString

  def sidecarFile(docKey: String): os.Path =
    PathUtil.dataRoot / "notes" / s"$docKey.json"

  private def readNotesUnlocked(file: os.Path): Vector[CanvasNote] =
    if !os.isFile(file) then Vector.empty
    else
      io.circe.parser
        .parse(os.read(file))
        .toOption
        .flatMap(_.hcursor.downField("notes").as[Vector[CanvasNote]].toOption)
        .getOrElse(Vector.empty)

  private def writeNotesUnlocked(file: os.Path, docPath: String, notes: Vector[CanvasNote]): Unit =
    val payload = Json.obj(
      "version" -> 1.asJson,
      "docPath" -> docPath.asJson,
      "updatedAt" -> System.currentTimeMillis().asJson,
      "notes" -> notes.asJson
    )
    AtomicJson.writeSync(file, payload.spaces2)

  def list(rawPath: String): Either[StoreError, (String, Vector[CanvasNote])] =
    validateDocPath(rawPath).map { cleanPath =>
      val key = docKeyFor(cleanPath)
      val lock = lockFor(key)
      lock.lock()
      try (cleanPath, readNotesUnlocked(sidecarFile(key)))
      finally lock.unlock()
    }

  def create(
    rawPath: String,
    color: String,
    quote: NoteQuote,
    noteText: Option[String]
  ): Either[StoreError, (CanvasNote, Vector[CanvasNote])] =
    for
      cleanPath <- validateDocPath(rawPath)
      cleanColor <- Either.cond(
        ValidColors.contains(color.trim.toLowerCase),
        color.trim.toLowerCase,
        StoreError.InvalidColor(s"unsupported highlight color: $color")
      )
      cleanExact <- Either.cond(
        quote.exact.trim.nonEmpty,
        quote.exact.take(MaxQuoteLen),
        StoreError.InvalidQuote("quote.exact must not be empty")
      )
    yield
      val key = docKeyFor(cleanPath)
      val file = sidecarFile(key)
      val now = System.currentTimeMillis()
      val cleanNote = noteText.map(_.trim).filter(_.nonEmpty).map(_.take(MaxNoteLen))
      val created = CanvasNote(
        id = s"cn-${UUID.randomUUID().toString.take(12)}",
        color = cleanColor,
        quote = quote.copy(
          exact = cleanExact,
          prefix = quote.prefix.takeRight(120),
          suffix = quote.suffix.take(120)
        ),
        note = cleanNote,
        createdAt = now,
        updatedAt = now
      )
      val lock = lockFor(key)
      lock.lock()
      try
        val existing = readNotesUnlocked(file)
        val updated = (created +: existing).take(MaxNotesPerDoc)
        writeNotesUnlocked(file, cleanPath, updated)
        (created, updated)
      finally lock.unlock()

  def update(
    rawPath: String,
    id: String,
    colorOpt: Option[String],
    noteOpt: Option[String]
  ): Either[StoreError, (CanvasNote, Vector[CanvasNote])] =
    for
      cleanPath <- validateDocPath(rawPath)
      validColorOpt <- colorOpt match
        case Some(c) =>
          val norm = c.trim.toLowerCase
          Either.cond(
            ValidColors.contains(norm),
            Some(norm),
            StoreError.InvalidColor(s"unsupported highlight color: $c")
          )
        case None => Right(None)
      res <-
        val key = docKeyFor(cleanPath)
        val file = sidecarFile(key)
        val lock = lockFor(key)
        lock.lock()
        try
          val existing = readNotesUnlocked(file)
          existing.indexWhere(_.id == id) match
            case -1 => Left(StoreError.NotFound(s"note not found: $id"))
            case idx =>
              val cur = existing(idx)
              val nextNote = noteOpt match
                case Some(txt) =>
                  val t = txt.trim
                  if t.isEmpty then None else Some(t.take(MaxNoteLen))
                case None => cur.note
              val next = cur.copy(
                color = validColorOpt.getOrElse(cur.color),
                note = nextNote,
                updatedAt = System.currentTimeMillis()
              )
              val updated = existing.updated(idx, next)
              writeNotesUnlocked(file, cleanPath, updated)
              Right((next, updated))
        finally lock.unlock()
    yield res

  def delete(rawPath: String, id: String): Either[StoreError, Vector[CanvasNote]] =
    validateDocPath(rawPath).flatMap { cleanPath =>
      val key = docKeyFor(cleanPath)
      val file = sidecarFile(key)
      val lock = lockFor(key)
      lock.lock()
      try
        val existing = readNotesUnlocked(file)
        if !existing.exists(_.id == id) then Left(StoreError.NotFound(s"note not found: $id"))
        else
          val remaining = existing.filterNot(_.id == id)
          if remaining.isEmpty then
            if os.isFile(file) then os.remove(file)
          else writeNotesUnlocked(file, cleanPath, remaining)
          Right(remaining)
      finally lock.unlock()
    }
