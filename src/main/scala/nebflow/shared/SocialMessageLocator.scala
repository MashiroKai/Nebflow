package nebflow.shared

import io.circe.*
import io.circe.syntax.*

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

/**
 * Canonical single-point message locator (`nfmsg://`) shared across backend and
 * frontend (`web/js/socialLocator.js`).
 *
 * Contract (MUST stay byte-for-byte consistent with `socialLocator.js`):
 *   - Valid `kind` values: `"friend"`, `"group"`, `"device"` (exact lowercase).
 *   - Structured fields:
 *     `{ kind, conversationId, messageId, createdAt?, senderId?, displayName? }`
 *     where `displayName` prefers local remark > displayName > username/title.
 *   - Canonical URI form:
 *     `nfmsg://<kind>/<encodeComponent(conversationId)>?m=<encodeComponent(messageId)>`
 *   - Superset of the legacy `(replyToConversationId, replyToMessageId)` pair:
 *     `fromReplyPair` upgrades it into a locator and `toReplyPair` projects it back.
 */
final case class SocialMessageLocator(
  kind: String,
  conversationId: String,
  messageId: String,
  createdAt: Option[Long] = None,
  senderId: Option[String] = None,
  displayName: Option[String] = None
):
  def uri: String = SocialMessageLocator.formatUri(kind, conversationId, messageId)

  def messageIdLong: Option[Long] = messageId.toLongOption.filter(_ > 0L)

  def toReplyPair: (String, Option[Long]) = (conversationId, messageIdLong)
end SocialMessageLocator

object SocialMessageLocator:
  val Scheme = "nfmsg"
  val Prefix = "nfmsg://"
  val ValidKinds: Set[String] = Set("friend", "group", "device")

  private val UnreservedBytes: Array[Boolean] =
    val arr = new Array[Boolean](128)
    val chars =
      "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_.!~*'()"
    chars.foreach(c => arr(c.toInt) = true)
    arr

  /** Matches JS `encodeURIComponent` byte-for-byte. */
  def encodeComponent(raw: String): String =
    val bytes = raw.getBytes(StandardCharsets.UTF_8)
    val sb = new StringBuilder(bytes.length * 2)
    var i = 0
    while i < bytes.length do
      val b = bytes(i) & 0xff
      if b < 128 && UnreservedBytes(b) then sb.append(b.toChar)
      else sb.append(f"%%$b%02X")
      i += 1
    sb.toString

  /** Matches JS `decodeURIComponent` and rejects malformed `%XX` sequences. */
  def decodeComponent(raw: String): Either[String, String] =
    val baos = new ByteArrayOutputStream(raw.length)
    var i = 0
    var err: Option[String] = None
    while i < raw.length && err.isEmpty do
      val c = raw.charAt(i)
      if c == '%' then
        if i + 2 >= raw.length then err = Some(s"Invalid percent-encoding in '$raw'")
        else
          val hi = Character.digit(raw.charAt(i + 1), 16)
          val lo = Character.digit(raw.charAt(i + 2), 16)
          if hi < 0 || lo < 0 then err = Some(s"Invalid percent-encoding in '$raw'")
          else
            baos.write((hi << 4) | lo)
            i += 3
      else
        val utf8 = c.toString.getBytes(StandardCharsets.UTF_8)
        baos.write(utf8, 0, utf8.length)
        i += 1
    err match
      case Some(e) => Left(e)
      case None    => Right(new String(baos.toByteArray, StandardCharsets.UTF_8))

  def formatUri(kind: String, conversationId: String, messageId: String): String =
    s"$Prefix$kind/${encodeComponent(conversationId)}?m=${encodeComponent(messageId)}"

  def build(
    kind: String,
    conversationId: String,
    messageId: String,
    createdAt: Option[Long] = None,
    senderId: Option[String] = None,
    displayName: Option[String] = None
  ): Either[String, SocialMessageLocator] =
    val normKind = Option(kind).map(_.trim).getOrElse("")
    val normConv = Option(conversationId).map(_.trim).getOrElse("")
    val normMsg = Option(messageId).map(_.trim).getOrElse("")
    if !ValidKinds.contains(normKind) then
      Left(s"Invalid locator kind '$normKind' (expected one of: friend, group, device).")
    else if normConv.isEmpty then Left("Invalid locator: conversationId must be non-empty.")
    else if normMsg.isEmpty then Left("Invalid locator: messageId must be non-empty.")
    else
      Right(
        SocialMessageLocator(
          kind = normKind,
          conversationId = normConv,
          messageId = normMsg,
          createdAt = createdAt.filter(_ >= 0L),
          senderId = senderId.flatMap(s => Option(s).map(_.trim).filter(_.nonEmpty)),
          displayName = displayName.flatMap(s => Option(s).map(_.trim).filter(_.nonEmpty))
        )
      )

  def parse(rawUri: String): Either[String, SocialMessageLocator] =
    val s = Option(rawUri).map(_.trim).getOrElse("")
    if s.isEmpty then Left("Invalid locator URI: empty string.")
    else if !s.startsWith(Prefix) then Left(s"Invalid locator URI: must start with '$Prefix'.")
    else if s.indexOf('#') >= 0 then Left("Invalid locator URI: fragment '#' is not allowed.")
    else
      val rest = s.drop(Prefix.length)
      val qIdx = rest.indexOf('?')
      if qIdx < 0 then Left("Invalid locator URI: missing '?m=<messageId>' query.")
      else
        val authAndPath = rest.take(qIdx)
        val query = rest.drop(qIdx + 1)
        if query.indexOf('?') >= 0 then Left("Invalid locator URI: unexpected '?' in query.")
        else
          val slashIdx = authAndPath.indexOf('/')
          if slashIdx <= 0 then Left("Invalid locator URI: missing '<kind>/<conversationId>'.")
          else
            val kind = authAndPath.take(slashIdx)
            val rawConv = authAndPath.drop(slashIdx + 1)
            if !ValidKinds.contains(kind) then
              Left(s"Invalid locator kind '$kind' (expected one of: friend, group, device).")
            else if rawConv.isEmpty || rawConv.indexOf('/') >= 0 then
              Left("Invalid locator URI: conversationId must be a single non-empty path segment.")
            else
              decodeComponent(rawConv).flatMap { convId =>
                val pairs = query.split("&", -1).toList
                if pairs.exists(_.isEmpty) then Left("Invalid locator URI: malformed query parameter.")
                else
                  val parsedPairs = pairs.map { pair =>
                    val eqIdx = pair.indexOf('=')
                    if eqIdx <= 0 then Left(s"Invalid locator URI: malformed query '$pair'.")
                    else
                      val k = pair.take(eqIdx)
                      val v = pair.drop(eqIdx + 1)
                      if k != "m" then Left(s"Invalid locator URI: unsupported query parameter '$k'.")
                      else if v.isEmpty then Left("Invalid locator URI: empty 'm' parameter.")
                      else decodeComponent(v)
                  }
                  parsedPairs match
                    case Right(msgId) :: Nil =>
                      build(kind, convId, msgId)
                    case Left(err) :: _ => Left(err)
                    case _              => Left("Invalid locator URI: expected exactly one 'm' query parameter.")
              }

  def fromReplyPair(
    kind: String,
    replyToConversationId: Option[String],
    replyToMessageId: Option[Long],
    createdAt: Option[Long] = None,
    senderId: Option[String] = None,
    displayName: Option[String] = None
  ): Either[String, SocialMessageLocator] =
    val conv = replyToConversationId.map(_.trim).filter(_.nonEmpty)
    val msg = replyToMessageId.filter(_ > 0L).map(_.toString)
    (conv, msg) match
      case (Some(c), Some(m)) => build(kind, c, m, createdAt, senderId, displayName)
      case (None, _)          => Left("Invalid reply pair: replyToConversationId is missing.")
      case (_, None)          => Left("Invalid reply pair: replyToMessageId must be > 0.")

  given Encoder[SocialMessageLocator] = Encoder.instance { loc =>
    val base = List(
      Some("kind" -> loc.kind.asJson),
      Some("conversationId" -> loc.conversationId.asJson),
      Some("messageId" -> loc.messageId.asJson),
      loc.createdAt.map("createdAt" -> _.asJson),
      loc.senderId.map("senderId" -> _.asJson),
      loc.displayName.map("displayName" -> _.asJson),
      Some("uri" -> loc.uri.asJson)
    ).flatten
    Json.obj(base*)
  }

  given Decoder[SocialMessageLocator] = Decoder.instance { c =>
    for
      kind <- c.get[String]("kind")
      convId <- c.get[String]("conversationId")
      msgId <- c.get[String]("messageId").orElse(c.get[Long]("messageId").map(_.toString))
      createdAt <- c.get[Option[Long]]("createdAt")
      senderId <- c.get[Option[String]]("senderId")
      displayName <- c.get[Option[String]]("displayName")
      loc <- build(kind, convId, msgId, createdAt, senderId, displayName).left.map(err =>
        DecodingFailure(err, c.history)
      )
    yield loc
  }
end SocialMessageLocator

/** Lightweight message DTO for `SocialReadTool` / `FriendServicePort` (strict DAG: zero neblink dependency). */
final case class SocialMessageEntry(
  id: Long,
  senderId: String,
  kind: String,
  body: String,
  createdAt: Long
)

/** Keyset-paginated message window returned by `SocialHistoryStore` and `FriendServicePort`. */
final case class SocialMessageWindow(
  messages: List[SocialMessageEntry],
  hasBefore: Boolean,
  hasAfter: Boolean
)

/** Lightweight conversation DTO for `SocialReadTool` / `FriendServicePort`. */
final case class SocialConversationEntry(
  conversationId: String,
  kind: String,
  displayName: String,
  remark: Option[String],
  peerId: String,
  unreadCount: Int,
  lastMessageId: Option[Long],
  lastMessageAt: Long,
  lastMessagePreview: Option[String]
)
