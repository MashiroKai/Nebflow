package nebflow.neblink.social

import cats.effect.IO
import io.circe.*
import io.circe.parser.*
import io.circe.syntax.*
import nebflow.core.SocialSearchMessageHit
import nebflow.neblink.core.*
import nebflow.neblink.core.FriendCodecs.given
import nebflow.shared.{FriendSummary, GroupSummary, PathUtil, SocialMessageEntry, SocialMessageWindow}
import org.slf4j.LoggerFactory
import org.sqlite.SQLiteConfig

import java.sql.{Connection, DriverManager, PreparedStatement, ResultSet, SQLException}
import java.util.Locale

final case class SocialStoreError(
  code: String,
  message: String,
  quarantinedPath: Option[String] = None
):

  def asStructuredJson: Json =
    Json.obj(
      "error" -> Json.fromString(code),
      "message" -> Json.fromString(message),
      "quarantinedPath" -> quarantinedPath.fold(Json.Null)(Json.fromString)
    )

final case class DeliveryState(
  conversationId: String,
  lastDeliveredId: Long,
  harvestedUpto: Long,
  harvestDone: Boolean,
  updatedAt: Long
)

final case class StoredMessageRecord(
  conversationId: String,
  message: MessageSummary,
  mediaPath: Option[String]
)

object SocialHistoryStore:
  val SchemaVersion: Int = 2 // 2 = 批5（2026-12-12）加性列 sender_bot（幂等 ALTER 补列）
  val CodeCorrupt: String = "SOCIAL_STORE_CORRUPT"
  val CodeUnavailable: String = "SOCIAL_STORE_UNAVAILABLE"

  val DefaultBudgetBytes: Long = 512L * 1024L * 1024L // 512 MiB conservative default
  val DefaultBackupKeepCount: Int = 5

  def dbDirOf(dataRoot: os.Path): os.Path = dataRoot / "social-db"
  def dbPathOf(dataRoot: os.Path): os.Path = dbDirOf(dataRoot) / "social.db"
  def mediaDirOf(dataRoot: os.Path): os.Path = dataRoot / "social-media"
  def backupDirOf(dataRoot: os.Path): os.Path = dataRoot / "social-backups"

  private val DdlStatements: List[String] = List(
    """CREATE TABLE IF NOT EXISTS meta (
      |  key TEXT PRIMARY KEY,
      |  value TEXT NOT NULL
      |)""".stripMargin,
    """CREATE TABLE IF NOT EXISTS conversations (
      |  conversation_id TEXT PRIMARY KEY,
      |  kind TEXT NOT NULL CHECK(kind IN ('friend','group','device')),
      |  peer_id TEXT NOT NULL,
      |  title TEXT NOT NULL,
      |  last_message_id INTEGER,
      |  last_message_at INTEGER,
      |  updated_at INTEGER NOT NULL
      |)""".stripMargin,
    """CREATE TABLE IF NOT EXISTS messages (
      |  conversation_id TEXT NOT NULL,
      |  message_id INTEGER NOT NULL,
      |  sender_id TEXT NOT NULL,
      |  kind TEXT NOT NULL,
      |  body TEXT NOT NULL,
      |  created_at INTEGER NOT NULL,
      |  origin TEXT,
      |  sender_device_id TEXT,
      |  sender_bot TEXT,
      |  attachments_json TEXT,
      |  media_path TEXT,
      |  PRIMARY KEY(conversation_id, message_id)
      |)""".stripMargin,
    "CREATE INDEX IF NOT EXISTS idx_messages_conv_created ON messages(conversation_id, created_at, message_id)",
    "CREATE INDEX IF NOT EXISTS idx_messages_created ON messages(created_at DESC, message_id DESC)",
    """CREATE TABLE IF NOT EXISTS delivery_state (
      |  conversation_id TEXT PRIMARY KEY,
      |  last_delivered_id INTEGER NOT NULL DEFAULT 0,
      |  harvested_upto INTEGER NOT NULL DEFAULT 0,
      |  harvest_done INTEGER NOT NULL DEFAULT 0,
      |  updated_at INTEGER NOT NULL
      |)""".stripMargin,
    """CREATE TABLE IF NOT EXISTS roster_friends (
      |  user_id TEXT PRIMARY KEY,
      |  username TEXT NOT NULL,
      |  display_name TEXT NOT NULL,
      |  blocked INTEGER NOT NULL DEFAULT 0,
      |  synced_at INTEGER NOT NULL
      |)""".stripMargin,
    """CREATE TABLE IF NOT EXISTS roster_groups (
      |  group_id TEXT PRIMARY KEY,
      |  title TEXT NOT NULL,
      |  synced_at INTEGER NOT NULL
      |)""".stripMargin,
    """CREATE TABLE IF NOT EXISTS roster_group_members (
      |  group_id TEXT NOT NULL,
      |  user_id TEXT NOT NULL,
      |  synced_at INTEGER NOT NULL,
      |  PRIMARY KEY(group_id, user_id)
      |)""".stripMargin
  )

  def parseMediaPaths(raw: Option[String]): Map[String, String] =
    raw.map(_.trim).filter(_.nonEmpty) match
      case None => Map.empty
      case Some(s) if s.startsWith("{") =>
        decode[Map[String, String]](s).getOrElse(Map.empty)
      case Some(single) =>
        Map("default" -> single)

  def encodeMediaPaths(paths: Map[String, String]): Option[String] =
    val clean = paths.filter { case (k, v) => k.trim.nonEmpty && v.trim.nonEmpty }
    if clean.isEmpty then None
    else if clean.size == 1 && clean.contains("default") then Some(clean("default"))
    else Some(clean.asJson.noSpaces)

  private def isCorruptionException(t: Throwable): Boolean =
    val msg = Option(t.getMessage).getOrElse("").toLowerCase(Locale.ROOT)
    t match
      case _: SQLException =>
        msg.contains("corrupt") ||
        msg.contains("not a database") ||
        msg.contains("file is not a database") ||
        msg.contains("malformed") ||
        msg.contains("sqlite_corrupt") ||
        msg.contains("sqlite_notadb") ||
        msg.contains("disk image is malformed")
      case _ =>
        msg.contains("corrupt") || msg.contains("not a database") || msg.contains("malformed")

  private def escapeLike(input: String): String =
    input
      .replace("\\", "\\\\")
      .replace("%", "\\%")
      .replace("_", "\\_")

final class SocialHistoryStore(dataRootProvider: () => os.Path = () => PathUtil.dataRoot):
  import SocialHistoryStore.*

  private val logger = LoggerFactory.getLogger(getClass)
  private val writeLock = new Object()
  private val lastCorruptionRef = new java.util.concurrent.atomic.AtomicReference[Option[SocialStoreError]](None)

  def currentDataRoot: os.Path = dataRootProvider()
  def currentDbPath: os.Path = dbPathOf(currentDataRoot)
  def currentMediaDir: os.Path = mediaDirOf(currentDataRoot)
  def currentBackupDir: os.Path = backupDirOf(currentDataRoot)

  def lastCorruptionNotice: Option[SocialStoreError] = lastCorruptionRef.get()
  def clearCorruptionNotice(): Unit = lastCorruptionRef.set(None)

  private def openReadOnly(db: os.Path): Connection =
    val cfg = new SQLiteConfig()
    cfg.setReadOnly(true)
    val conn = DriverManager.getConnection("jdbc:sqlite:" + db.toString, cfg.toProperties)
    setBusyTimeout(conn)
    conn

  private def openReadWrite(db: os.Path): Connection =
    os.makeDir.all(db / os.up)
    val conn = DriverManager.getConnection("jdbc:sqlite:" + db.toString)
    setJournalWal(conn)
    setBusyTimeout(conn)
    runDdl(conn)
    conn

  private def setJournalWal(conn: Connection): Unit =
    val st = conn.createStatement()
    try
      st.execute("PRAGMA journal_mode=WAL")
      st.execute("PRAGMA synchronous=NORMAL")
    finally st.close()

  private def setBusyTimeout(conn: Connection): Unit =
    val st = conn.createStatement()
    try st.execute("PRAGMA busy_timeout=10000")
    finally st.close()

  private def runDdl(conn: Connection): Unit =
    val st = conn.createStatement()
    try
      DdlStatements.foreach(st.execute)
      // 加性列（批5 2026-12-12）：既有库的 messages 表没有 `sender_bot` —— CREATE TABLE
      // IF NOT EXISTS 不会补列 ⇒ 这里幂等补一次（PRAGMA table_info 先判，缺才 ALTER）。
      // 旧库补列后既有行的值为 NULL ⇒ 反序列化为 None（= 无身份的普通消息，零迁移）。
      if !columnExists(st, "messages", "sender_bot") then st.execute("ALTER TABLE messages ADD COLUMN sender_bot TEXT")
    finally st.close()
    val ps = conn.prepareStatement("INSERT OR REPLACE INTO meta(key, value) VALUES('schema_version', ?)")
    try
      ps.setString(1, SchemaVersion.toString)
      ps.executeUpdate()
    finally ps.close()

  private def columnExists(st: java.sql.Statement, table: String, column: String): Boolean =
    val rs = st.executeQuery(s"PRAGMA table_info($table)")
    try
      var found = false
      while rs.next() && !found do found = rs.getString("name") == column
      found
    finally rs.close()

  private def withRead[A](f: Connection => A): IO[Either[SocialStoreError, Option[A]]] =
    IO.blocking {
      val db = currentDbPath
      if !os.isFile(db) then Right(None)
      else
        try
          val conn = openReadOnly(db)
          try Right(Some(f(conn)))
          finally conn.close()
        catch
          case t: Throwable =>
            val code = if isCorruptionException(t) then CodeCorrupt else CodeUnavailable
            Left(SocialStoreError(code, s"Failed to read social history store ($db): ${t.getMessage}"))
    }

  private def withWrite[A](f: Connection => A): IO[Either[SocialStoreError, A]] =
    IO.blocking {
      writeLock.synchronized {
        val db = currentDbPath
        try
          val conn = openReadWrite(db)
          try
            conn.setAutoCommit(false)
            val res = f(conn)
            conn.commit()
            Right(res)
          catch
            case t: Throwable =>
              try conn.rollback()
              catch case _: Throwable => ()
              throw t
          finally
            try conn.close()
            catch case _: Throwable => ()
        catch
          case t: Throwable =>
            val quarantined =
              if isCorruptionException(t) && os.exists(db) then quarantineCorruptLocked(db, t.getMessage)
              else None
            val code = if isCorruptionException(t) || quarantined.isDefined then CodeCorrupt else CodeUnavailable
            val err = SocialStoreError(
              code,
              s"Failed to write social history store ($db): ${t.getMessage}",
              quarantined
            )
            if quarantined.isDefined then lastCorruptionRef.set(Some(err))
            Left(err)
      }
    }

  private def quarantineCorruptLocked(db: os.Path, reason: String): Option[String] =
    try
      if !os.exists(db) then None
      else
        val ts = System.currentTimeMillis()
        val target = db / os.up / s"${db.last}.corrupt-$ts"
        os.move(db, target, replaceExisting = true)
        List("-wal", "-shm", "-journal").foreach { suffix =>
          val sidecar = db / os.up / s"${db.last}$suffix"
          if os.exists(sidecar) then
            try os.remove(sidecar)
            catch case _: Throwable => ()
        }
        logger.error(
          s"social_store_quarantined code=$CodeCorrupt path=$db quarantinedPath=$target reason=$reason"
        )
        Some(target.toString)
    catch
      case e: Throwable =>
        logger.error(s"social_store_quarantine_failed path=$db err=${e.getMessage}")
        None

  /**
   * Boot health check: if social.db exists and is corrupt/unreadable, quarantine it,
   * record the notice, and rebuild an empty database so live delivery continues working.
   */
  def initOrRecover(): IO[Either[SocialStoreError, Unit]] =
    IO.blocking {
      writeLock.synchronized {
        val db = currentDbPath
        if !os.isFile(db) then Right(())
        else
          val checkErr =
            try
              val conn = openReadOnly(db)
              try
                val st = conn.createStatement()
                try
                  val rs = st.executeQuery("PRAGMA quick_check(1)")
                  try
                    if rs.next() && rs.getString(1).equalsIgnoreCase("ok") then None
                    else Some("PRAGMA quick_check failed")
                  finally rs.close()
                finally st.close()
              finally conn.close()
            catch case t: Throwable => Some(Option(t.getMessage).getOrElse(t.getClass.getSimpleName))

          checkErr match
            case None => Right(())
            case Some(reason) =>
              val quarantined = quarantineCorruptLocked(db, reason)
              val err = SocialStoreError(
                CodeCorrupt,
                s"Corrupt social history store quarantined at boot: $reason",
                quarantined
              )
              lastCorruptionRef.set(Some(err))
              try
                val fresh = openReadWrite(db)
                fresh.close()
              catch case _: Throwable => ()
              Left(err)
      }
    }

  def upsertMessages(
    conversationId: String,
    kind: String,
    peerId: String,
    title: String,
    messages: List[MessageSummary],
    mediaPathsByMsgId: Map[Long, Map[String, String]] = Map.empty,
    advanceDeliveryWatermark: Boolean = true
  ): IO[Either[SocialStoreError, Int]] =
    if conversationId.trim.isEmpty || messages.isEmpty then IO.pure(Right(0))
    else
      val normKind = kind match
        case "group" | "device" | "friend" => kind
        case _ => "friend"
      val now = System.currentTimeMillis()
      withWrite { conn =>
        val validMsgs = messages.filter(_.id > 0L)
        if validMsgs.isEmpty then 0
        else
          val upsertMsgSql =
            """INSERT INTO messages(
              |  conversation_id, message_id, sender_id, kind, body, created_at,
              |  origin, sender_device_id, sender_bot, attachments_json, media_path
              |) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
              |ON CONFLICT(conversation_id, message_id) DO UPDATE SET
              |  sender_id = excluded.sender_id,
              |  kind = excluded.kind,
              |  body = excluded.body,
              |  created_at = excluded.created_at,
              |  origin = COALESCE(excluded.origin, messages.origin),
              |  sender_device_id = COALESCE(excluded.sender_device_id, messages.sender_device_id),
              |  sender_bot = COALESCE(excluded.sender_bot, messages.sender_bot),
              |  attachments_json = COALESCE(excluded.attachments_json, messages.attachments_json),
              |  media_path = COALESCE(excluded.media_path, messages.media_path)
              |""".stripMargin
          val ps = conn.prepareStatement(upsertMsgSql)
          try
            validMsgs.foreach { m =>
              ps.setString(1, conversationId)
              ps.setLong(2, m.id)
              ps.setString(3, m.senderId)
              ps.setString(4, m.kind)
              ps.setString(5, m.body)
              ps.setLong(6, m.createdAt)
              m.origin match
                case Some(o) => ps.setString(7, o)
                case None => ps.setNull(7, java.sql.Types.VARCHAR)
              m.senderDeviceId match
                case Some(sd) => ps.setString(8, sd)
                case None => ps.setNull(8, java.sql.Types.VARCHAR)
              m.senderBot match
                case Some(sb) => ps.setString(9, encodeSenderBotJson(sb))
                case None => ps.setNull(9, java.sql.Types.VARCHAR)
              m.attachments.filter(_.nonEmpty) match
                case Some(atts) => ps.setString(10, atts.asJson.noSpaces)
                case None => ps.setNull(10, java.sql.Types.VARCHAR)
              mediaPathsByMsgId.get(m.id).flatMap(encodeMediaPaths) match
                case Some(mp) => ps.setString(11, mp)
                case None => ps.setNull(11, java.sql.Types.VARCHAR)
              ps.addBatch()
            }
            ps.executeBatch()
          finally ps.close()

          val latest = validMsgs.maxBy(_.id)
          val upsertConvSql =
            """INSERT INTO conversations(
              |  conversation_id, kind, peer_id, title, last_message_id, last_message_at, updated_at
              |) VALUES(?, ?, ?, ?, ?, ?, ?)
              |ON CONFLICT(conversation_id) DO UPDATE SET
              |  kind = excluded.kind,
              |  peer_id = CASE WHEN excluded.peer_id <> '' THEN excluded.peer_id ELSE conversations.peer_id END,
              |  title = CASE WHEN excluded.title <> '' THEN excluded.title ELSE conversations.title END,
              |  last_message_id = CASE
              |    WHEN conversations.last_message_id IS NULL OR excluded.last_message_id >= conversations.last_message_id
              |    THEN excluded.last_message_id ELSE conversations.last_message_id END,
              |  last_message_at = CASE
              |    WHEN conversations.last_message_id IS NULL OR excluded.last_message_id >= conversations.last_message_id
              |    THEN excluded.last_message_at ELSE conversations.last_message_at END,
              |  updated_at = excluded.updated_at
              |""".stripMargin
          val cps = conn.prepareStatement(upsertConvSql)
          try
            cps.setString(1, conversationId)
            cps.setString(2, normKind)
            cps.setString(3, peerId)
            cps.setString(4, title)
            cps.setLong(5, latest.id)
            cps.setLong(6, latest.createdAt)
            cps.setLong(7, now)
            cps.executeUpdate()
          finally cps.close()

          if advanceDeliveryWatermark then
            val maxId = validMsgs.map(_.id).max
            val dsSql =
              """INSERT INTO delivery_state(conversation_id, last_delivered_id, harvested_upto, harvest_done, updated_at)
                |VALUES(?, ?, 0, 0, ?)
                |ON CONFLICT(conversation_id) DO UPDATE SET
                |  last_delivered_id = MAX(delivery_state.last_delivered_id, excluded.last_delivered_id),
                |  updated_at = excluded.updated_at
                |""".stripMargin
            val dps = conn.prepareStatement(dsSql)
            try
              dps.setString(1, conversationId)
              dps.setLong(2, maxId)
              dps.setLong(3, now)
              dps.executeUpdate()
            finally dps.close()

          validMsgs.size
      }

  def updateMediaPath(
    conversationId: String,
    messageId: Long,
    attachmentId: String,
    localPath: String
  ): IO[Either[SocialStoreError, Unit]] =
    withWrite { conn =>
      val sel = conn.prepareStatement("SELECT media_path FROM messages WHERE conversation_id = ? AND message_id = ?")
      val existingRaw =
        try
          sel.setString(1, conversationId)
          sel.setLong(2, messageId)
          val rs = sel.executeQuery()
          try if rs.next() then Option(rs.getString(1)) else None
          finally rs.close()
        finally sel.close()

      val updated = parseMediaPaths(existingRaw) + (attachmentId -> localPath)
      val encoded = encodeMediaPaths(updated).getOrElse(localPath)
      val upd = conn.prepareStatement("UPDATE messages SET media_path = ? WHERE conversation_id = ? AND message_id = ?")
      try
        upd.setString(1, encoded)
        upd.setString(2, conversationId)
        upd.setLong(3, messageId)
        upd.executeUpdate()
        ()
      finally upd.close()
    }

  def listMessages(
    conversationId: String,
    after: Long = 0L,
    limit: Int = 50
  ): IO[Either[SocialStoreError, List[MessageSummary]]] =
    listMessagesWithMedia(conversationId, after, limit).map(_.map(_.map(_.message)))

  /**
   * `sender_bot` 列编解码（单点）：列里存 `{"id":..,"name":..}` —— 与 wire codec 的
   *  `senderBot` 形状同源（`name` 缺席即省键）。损坏/空值 ⇒ None（不抛，历史行零风险）。
   */
  private def encodeSenderBotJson(sb: SenderBotIdentity): String =
    Json.fromFields(List("id" -> sb.id.asJson) ++ sb.name.map(n => "name" -> n.asJson)).noSpaces

  private def decodeSenderBotJson(raw: String): Option[SenderBotIdentity] =
    io.circe.parser.parse(raw).toOption.flatMap(_.asObject).flatMap { o =>
      o("id").flatMap(_.asString).map(_.trim).filter(_.nonEmpty).map { id =>
        SenderBotIdentity(id, o("name").flatMap(_.asString).map(_.trim).filter(_.nonEmpty))
      }
    }

  private def readStoredMessageRecord(conversationId: String, rs: java.sql.ResultSet): StoredMessageRecord =
    val atts = Option(rs.getString("attachments_json"))
      .filter(_.trim.nonEmpty)
      .flatMap(raw => decode[List[AttachmentSummary]](raw).toOption)
    val msg = MessageSummary(
      id = rs.getLong("message_id"),
      senderId = rs.getString("sender_id"),
      kind = rs.getString("kind"),
      body = rs.getString("body"),
      createdAt = rs.getLong("created_at"),
      attachments = atts,
      origin = Option(rs.getString("origin")).filter(_.nonEmpty),
      senderDeviceId = Option(rs.getString("sender_device_id")).filter(_.nonEmpty),
      senderBot = Option(rs.getString("sender_bot")).filter(_.trim.nonEmpty).flatMap(decodeSenderBotJson)
    )
    StoredMessageRecord(
      conversationId = conversationId,
      message = msg,
      mediaPath = Option(rs.getString("media_path")).filter(_.nonEmpty)
    )

  def listMessagesWithMedia(
    conversationId: String,
    after: Long = 0L,
    limit: Int = 50
  ): IO[Either[SocialStoreError, List[StoredMessageRecord]]] =
    val boundedLimit = math.max(1, math.min(limit, 500))
    withRead { conn =>
      val ps = conn.prepareStatement(
        """SELECT message_id, sender_id, kind, body, created_at, origin, sender_device_id, sender_bot, attachments_json, media_path
          |FROM messages
          |WHERE conversation_id = ? AND message_id > ?
          |ORDER BY message_id ASC
          |LIMIT ?
          |""".stripMargin
      )
      try
        ps.setString(1, conversationId)
        ps.setLong(2, after)
        ps.setInt(3, boundedLimit)
        val rs = ps.executeQuery()
        try
          val buf = List.newBuilder[StoredMessageRecord]
          while rs.next() do buf += readStoredMessageRecord(conversationId, rs)
          buf.result()
        finally rs.close()
      finally ps.close()
    }.map(_.map(_.getOrElse(Nil)))

  def listMessagesBeforeWithMedia(
    conversationId: String,
    before: Long,
    limit: Int = 50
  ): IO[Either[SocialStoreError, (List[StoredMessageRecord], Boolean)]] =
    val boundedLimit = math.max(1, math.min(limit, 500))
    withRead { conn =>
      val ps = conn.prepareStatement(
        """SELECT message_id, sender_id, kind, body, created_at, origin, sender_device_id, sender_bot, attachments_json, media_path
          |FROM messages
          |WHERE conversation_id = ? AND message_id < ?
          |ORDER BY message_id DESC
          |LIMIT ?
          |""".stripMargin
      )
      try
        ps.setString(1, conversationId)
        ps.setLong(2, before)
        ps.setInt(3, boundedLimit + 1)
        val rs = ps.executeQuery()
        try
          val buf = List.newBuilder[StoredMessageRecord]
          while rs.next() do buf += readStoredMessageRecord(conversationId, rs)
          val descRows = buf.result()
          val hasMore = descRows.size > boundedLimit
          val pageAsc = descRows.take(boundedLimit).reverse
          (pageAsc, hasMore)
        finally rs.close()
      finally ps.close()
    }.map(_.map(_.getOrElse((Nil, false))))

  /**
   * Keyset-paginated message window (`around` | `before` | `after` | latest).
   * Strictly uses `message_id` keyset predicates — zero `OFFSET`.
   */
  def listMessagesWindow(
    conversationId: String,
    around: Option[Long] = None,
    before: Option[Long] = None,
    after: Option[Long] = None,
    limit: Int = 50
  ): IO[Either[SocialStoreError, SocialMessageWindow]] =
    val boundedLimit = math.max(1, math.min(limit, 200))

    def readRow(rs: java.sql.ResultSet): SocialMessageEntry =
      SocialMessageEntry(
        id = rs.getLong("message_id"),
        senderId = rs.getString("sender_id"),
        kind = rs.getString("kind"),
        body = rs.getString("body"),
        createdAt = rs.getLong("created_at")
      )

    def queryDesc(
      conn: java.sql.Connection,
      sql: String,
      setup: java.sql.PreparedStatement => Unit
    ): List[SocialMessageEntry] =
      val ps = conn.prepareStatement(sql)
      try
        setup(ps)
        val rs = ps.executeQuery()
        try
          val buf = List.newBuilder[SocialMessageEntry]
          while rs.next() do buf += readRow(rs)
          buf.result()
        finally rs.close()
      finally ps.close()

    def existsMsg(conn: java.sql.Connection, sql: String, setup: java.sql.PreparedStatement => Unit): Boolean =
      val ps = conn.prepareStatement(sql)
      try
        setup(ps)
        val rs = ps.executeQuery()
        try rs.next()
        finally rs.close()
      finally ps.close()

    withRead { conn =>
      (around, before, after) match
        case (Some(anchorId), _, _) =>
          val beforeTarget = boundedLimit / 2
          val rawBefore =
            if beforeTarget > 0 then
              queryDesc(
                conn,
                """SELECT message_id, sender_id, kind, body, created_at, origin, sender_device_id, sender_bot, attachments_json
                  |FROM messages
                  |WHERE conversation_id = ? AND message_id < ?
                  |ORDER BY message_id DESC
                  |LIMIT ?
                  |""".stripMargin,
                ps =>
                  ps.setString(1, conversationId)
                  ps.setLong(2, anchorId)
                  ps.setInt(3, beforeTarget + 1)
              )
            else Nil
          val hasBefore =
            if beforeTarget > 0 then rawBefore.size > beforeTarget
            else
              existsMsg(
                conn,
                "SELECT 1 FROM messages WHERE conversation_id = ? AND message_id < ? LIMIT 1",
                ps =>
                  ps.setString(1, conversationId)
                  ps.setLong(2, anchorId)
              )
          val beforeMsgs = rawBefore.take(beforeTarget).reverse

          val anchorMsgs = queryDesc(
            conn,
            """SELECT message_id, sender_id, kind, body, created_at, origin, sender_device_id, sender_bot, attachments_json
              |FROM messages
              |WHERE conversation_id = ? AND message_id = ?
              |LIMIT 1
              |""".stripMargin,
            ps =>
              ps.setString(1, conversationId)
              ps.setLong(2, anchorId)
          )

          val afterTarget = math.max(0, boundedLimit - beforeMsgs.size - anchorMsgs.size)
          val rawAfter =
            if afterTarget > 0 then
              queryDesc(
                conn,
                """SELECT message_id, sender_id, kind, body, created_at, origin, sender_device_id, sender_bot, attachments_json
                  |FROM messages
                  |WHERE conversation_id = ? AND message_id > ?
                  |ORDER BY message_id ASC
                  |LIMIT ?
                  |""".stripMargin,
                ps =>
                  ps.setString(1, conversationId)
                  ps.setLong(2, anchorId)
                  ps.setInt(3, afterTarget + 1)
              )
            else Nil
          val hasAfter =
            if afterTarget > 0 then rawAfter.size > afterTarget
            else
              existsMsg(
                conn,
                "SELECT 1 FROM messages WHERE conversation_id = ? AND message_id > ? LIMIT 1",
                ps =>
                  ps.setString(1, conversationId)
                  ps.setLong(2, anchorId)
              )
          val afterMsgs = rawAfter.take(afterTarget)
          SocialMessageWindow(beforeMsgs ++ anchorMsgs ++ afterMsgs, hasBefore = hasBefore, hasAfter = hasAfter)

        case (None, Some(beforeId), _) =>
          val raw = queryDesc(
            conn,
            """SELECT message_id, sender_id, kind, body, created_at, origin, sender_device_id, sender_bot, attachments_json
              |FROM messages
              |WHERE conversation_id = ? AND message_id < ?
              |ORDER BY message_id DESC
              |LIMIT ?
              |""".stripMargin,
            ps =>
              ps.setString(1, conversationId)
              ps.setLong(2, beforeId)
              ps.setInt(3, boundedLimit + 1)
          )
          val hasBefore = raw.size > boundedLimit
          val hasAfter = existsMsg(
            conn,
            "SELECT 1 FROM messages WHERE conversation_id = ? AND message_id >= ? LIMIT 1",
            ps =>
              ps.setString(1, conversationId)
              ps.setLong(2, beforeId)
          )
          SocialMessageWindow(raw.take(boundedLimit).reverse, hasBefore = hasBefore, hasAfter = hasAfter)

        case (None, None, Some(afterId)) =>
          val raw = queryDesc(
            conn,
            """SELECT message_id, sender_id, kind, body, created_at, origin, sender_device_id, sender_bot, attachments_json
              |FROM messages
              |WHERE conversation_id = ? AND message_id > ?
              |ORDER BY message_id ASC
              |LIMIT ?
              |""".stripMargin,
            ps =>
              ps.setString(1, conversationId)
              ps.setLong(2, afterId)
              ps.setInt(3, boundedLimit + 1)
          )
          val hasAfter = raw.size > boundedLimit
          val hasBefore = existsMsg(
            conn,
            "SELECT 1 FROM messages WHERE conversation_id = ? AND message_id <= ? LIMIT 1",
            ps =>
              ps.setString(1, conversationId)
              ps.setLong(2, afterId)
          )
          SocialMessageWindow(raw.take(boundedLimit), hasBefore = hasBefore, hasAfter = hasAfter)

        case (None, None, None) =>
          val raw = queryDesc(
            conn,
            """SELECT message_id, sender_id, kind, body, created_at, origin, sender_device_id, sender_bot, attachments_json
              |FROM messages
              |WHERE conversation_id = ?
              |ORDER BY message_id DESC
              |LIMIT ?
              |""".stripMargin,
            ps =>
              ps.setString(1, conversationId)
              ps.setInt(2, boundedLimit + 1)
          )
          val hasBefore = raw.size > boundedLimit
          SocialMessageWindow(raw.take(boundedLimit).reverse, hasBefore = hasBefore, hasAfter = false)
    }.map(_.map(_.getOrElse(SocialMessageWindow(Nil, hasBefore = false, hasAfter = false))))

  def searchMessages(
    query: String,
    scope: String = "all",
    targetId: Option[String] = None,
    targetName: Option[String] = None,
    sinceMs: Option[Long] = None,
    untilMs: Option[Long] = None,
    limit: Int = 200
  ): IO[Either[SocialStoreError, List[SocialSearchMessageHit]]] =
    val q = query.trim.toLowerCase(Locale.ROOT)
    if q.isEmpty then IO.pure(Right(Nil))
    else
      val normScope = scope.trim.toLowerCase(Locale.ROOT)
      val tid = targetId.map(_.trim).filter(_.nonEmpty)
      val tname = targetName.map(_.trim.toLowerCase(Locale.ROOT)).filter(_.nonEmpty)
      val boundedLimit = if limit <= 0 then 500 else math.min(limit, 5000)

      withRead { conn =>
        val where = scala.collection.mutable.ListBuffer[String](
          "LOWER(m.body) LIKE ? ESCAPE '\\'"
        )
        val params = scala.collection.mutable.ListBuffer[Any](s"%${escapeLike(q)}%")

        normScope match
          case "friend" =>
            where += "COALESCE(c.kind, 'friend') = 'friend'"
          case "group" =>
            where += "COALESCE(c.kind, 'friend') = 'group'"
          case "device" =>
            where += "COALESCE(c.kind, 'friend') = 'device'"
          case _ => ()

        tid.foreach { id =>
          where += "(m.conversation_id = ? OR COALESCE(c.peer_id, '') = ?)"
          params += id
          params += id
        }
        sinceMs.foreach { s =>
          where += "m.created_at >= ?"
          params += s
        }
        untilMs.foreach { u =>
          where += "m.created_at <= ?"
          params += u
        }

        val sql =
          s"""SELECT m.conversation_id, m.message_id, m.sender_id, m.kind AS msg_kind, m.body, m.created_at,
             |       COALESCE(c.kind, 'friend') AS conv_kind,
             |       COALESCE(c.peer_id, '') AS peer_id,
             |       COALESCE(NULLIF(rg.title, ''), NULLIF(rf.display_name, ''), NULLIF(rf.username, ''), NULLIF(c.title, ''), m.conversation_id) AS source_name,
             |       COALESCE(rf.username, '') AS rf_username,
             |       COALESCE(rf.display_name, '') AS rf_display_name
             |FROM messages m
             |LEFT JOIN conversations c ON m.conversation_id = c.conversation_id
             |LEFT JOIN roster_friends rf ON c.peer_id = rf.user_id
             |LEFT JOIN roster_groups rg ON m.conversation_id = rg.group_id
             |WHERE ${where.mkString(" AND ")}
             |ORDER BY m.created_at DESC, m.message_id DESC
             |LIMIT ?
             |""".stripMargin

        val ps = conn.prepareStatement(sql)
        try
          params.zipWithIndex.foreach {
            case (s: String, idx) => ps.setString(idx + 1, s)
            case (l: Long, idx) => ps.setLong(idx + 1, l)
            case (other, idx) => ps.setString(idx + 1, other.toString)
          }
          ps.setInt(params.size + 1, boundedLimit)

          val rs = ps.executeQuery()
          try
            val buf = List.newBuilder[SocialSearchMessageHit]
            while rs.next() do
              val convId = rs.getString("conversation_id")
              val convKind = rs.getString("conv_kind")
              val srcName = rs.getString("source_name")
              val rfUser = rs.getString("rf_username")
              val rfDisp = rs.getString("rf_display_name")
              val nameOk = tname.forall { needle =>
                srcName.toLowerCase(Locale.ROOT).contains(needle) ||
                rfUser.toLowerCase(Locale.ROOT).contains(needle) ||
                rfDisp.toLowerCase(Locale.ROOT).contains(needle) ||
                convId.toLowerCase(Locale.ROOT).contains(needle)
              }
              if nameOk then
                buf += SocialSearchMessageHit(
                  conversationId = convId,
                  messageId = rs.getLong("message_id"),
                  senderId = rs.getString("sender_id"),
                  kind = rs.getString("msg_kind"),
                  body = rs.getString("body"),
                  createdAt = rs.getLong("created_at"),
                  scope = convKind,
                  sourceName = srcName,
                  peerId = Option(rs.getString("peer_id")).getOrElse("")
                )
            buf.result()
          finally rs.close()
        finally ps.close()
      }.map(_.map(_.getOrElse(Nil)))

  def getDeliveryState(conversationId: String): IO[Either[SocialStoreError, Option[DeliveryState]]] =
    withRead { conn =>
      val ps = conn.prepareStatement(
        "SELECT conversation_id, last_delivered_id, harvested_upto, harvest_done, updated_at FROM delivery_state WHERE conversation_id = ?"
      )
      try
        ps.setString(1, conversationId)
        val rs = ps.executeQuery()
        try
          if rs.next() then
            Some(
              DeliveryState(
                conversationId = rs.getString("conversation_id"),
                lastDeliveredId = rs.getLong("last_delivered_id"),
                harvestedUpto = rs.getLong("harvested_upto"),
                harvestDone = rs.getInt("harvest_done") != 0,
                updatedAt = rs.getLong("updated_at")
              )
            )
          else None
        finally rs.close()
      finally ps.close()
    }.map(_.map(_.flatten))

  def updateHarvestProgress(
    conversationId: String,
    harvestedUpto: Long,
    harvestDone: Boolean
  ): IO[Either[SocialStoreError, Unit]] =
    val now = System.currentTimeMillis()
    withWrite { conn =>
      val ps = conn.prepareStatement(
        """INSERT INTO delivery_state(conversation_id, last_delivered_id, harvested_upto, harvest_done, updated_at)
          |VALUES(?, 0, ?, ?, ?)
          |ON CONFLICT(conversation_id) DO UPDATE SET
          |  harvested_upto = MAX(delivery_state.harvested_upto, excluded.harvested_upto),
          |  harvest_done = MAX(delivery_state.harvest_done, excluded.harvest_done),
          |  updated_at = excluded.updated_at
          |""".stripMargin
      )
      try
        ps.setString(1, conversationId)
        ps.setLong(2, harvestedUpto)
        ps.setInt(3, if harvestDone then 1 else 0)
        ps.setLong(4, now)
        ps.executeUpdate()
        ()
      finally ps.close()
    }

  def isGlobalHarvestDone: IO[Either[SocialStoreError, Boolean]] =
    withRead { conn =>
      val ps = conn.prepareStatement("SELECT value FROM meta WHERE key = 'global_harvest_done'")
      try
        val rs = ps.executeQuery()
        try rs.next() && rs.getString(1) == "1"
        finally rs.close()
      finally ps.close()
    }.map(_.map(_.getOrElse(false)))

  def markGlobalHarvestDone(): IO[Either[SocialStoreError, Unit]] =
    withWrite { conn =>
      val ps = conn.prepareStatement("INSERT OR REPLACE INTO meta(key, value) VALUES('global_harvest_done', '1')")
      try
        ps.executeUpdate()
        ()
      finally ps.close()
    }

  def saveRosterFriends(
    friends: List[FriendSummary],
    syncedAt: Long = System.currentTimeMillis()
  ): IO[Either[SocialStoreError, Unit]] =
    withWrite { conn =>
      val del = conn.createStatement()
      try del.executeUpdate("DELETE FROM roster_friends")
      finally del.close()

      val ps = conn.prepareStatement(
        "INSERT INTO roster_friends(user_id, username, display_name, blocked, synced_at) VALUES(?, ?, ?, ?, ?)"
      )
      try
        friends.foreach { f =>
          ps.setString(1, f.userId)
          ps.setString(2, f.username)
          ps.setString(3, f.displayName)
          ps.setInt(4, if f.blocked.contains(true) then 1 else 0)
          ps.setLong(5, syncedAt)
          ps.addBatch()
        }
        ps.executeBatch()
        ()
      finally ps.close()
    }

  def listRosterFriends(): IO[Either[SocialStoreError, List[FriendSummary]]] =
    withRead { conn =>
      val ps = conn.prepareStatement(
        "SELECT user_id, username, display_name, blocked FROM roster_friends ORDER BY display_name ASC, username ASC"
      )
      try
        val rs = ps.executeQuery()
        try
          val buf = List.newBuilder[FriendSummary]
          while rs.next() do
            buf += FriendSummary(
              userId = rs.getString("user_id"),
              username = rs.getString("username"),
              displayName = rs.getString("display_name"),
              blocked = if rs.getInt("blocked") != 0 then Some(true) else None
            )
          buf.result()
        finally rs.close()
      finally ps.close()
    }.map(_.map(_.getOrElse(Nil)))

  def saveRosterGroups(
    groups: List[GroupSummary],
    syncedAt: Long = System.currentTimeMillis()
  ): IO[Either[SocialStoreError, Unit]] =
    withWrite { conn =>
      val del = conn.createStatement()
      try del.executeUpdate("DELETE FROM roster_groups")
      finally del.close()

      val ps = conn.prepareStatement("INSERT INTO roster_groups(group_id, title, synced_at) VALUES(?, ?, ?)")
      try
        groups.foreach { g =>
          ps.setString(1, g.groupId)
          ps.setString(2, g.title)
          ps.setLong(3, syncedAt)
          ps.addBatch()
        }
        ps.executeBatch()
        ()
      finally ps.close()
    }

  def listRosterGroups(): IO[Either[SocialStoreError, List[GroupSummary]]] =
    withRead { conn =>
      val ps = conn.prepareStatement("SELECT group_id, title FROM roster_groups ORDER BY title ASC")
      try
        val rs = ps.executeQuery()
        try
          val buf = List.newBuilder[GroupSummary]
          while rs.next() do
            buf += GroupSummary(
              groupId = rs.getString("group_id"),
              title = rs.getString("title")
            )
          buf.result()
        finally rs.close()
      finally ps.close()
    }.map(_.map(_.getOrElse(Nil)))

  def saveRosterGroupMembers(
    groupId: String,
    memberUserIds: List[String],
    syncedAt: Long = System.currentTimeMillis()
  ): IO[Either[SocialStoreError, Unit]] =
    withWrite { conn =>
      val del = conn.prepareStatement("DELETE FROM roster_group_members WHERE group_id = ?")
      try
        del.setString(1, groupId)
        del.executeUpdate()
      finally del.close()

      val ps = conn.prepareStatement(
        "INSERT OR REPLACE INTO roster_group_members(group_id, user_id, synced_at) VALUES(?, ?, ?)"
      )
      try
        memberUserIds.distinct.foreach { uid =>
          ps.setString(1, groupId)
          ps.setString(2, uid)
          ps.setLong(3, syncedAt)
          ps.addBatch()
        }
        ps.executeBatch()
        ()
      finally ps.close()
    }

  def listRosterGroupMembers(groupId: String): IO[Either[SocialStoreError, List[String]]] =
    withRead { conn =>
      val ps = conn.prepareStatement("SELECT user_id FROM roster_group_members WHERE group_id = ? ORDER BY user_id ASC")
      try
        ps.setString(1, groupId)
        val rs = ps.executeQuery()
        try
          val buf = List.newBuilder[String]
          while rs.next() do buf += rs.getString("user_id")
          buf.result()
        finally rs.close()
      finally ps.close()
    }.map(_.map(_.getOrElse(Nil)))

  def listOfflineConversations(): IO[Either[SocialStoreError, List[ConversationSummary]]] =
    withRead { conn =>
      val sql =
        """SELECT c.conversation_id, c.kind, c.peer_id, c.title, c.last_message_id, c.last_message_at,
          |       rf.username AS rf_username, rf.display_name AS rf_display_name, COALESCE(rf.blocked, 0) AS rf_blocked,
          |       rg.title AS rg_title,
          |       m.sender_id AS m_sender_id, m.kind AS m_kind, m.body AS m_body, m.created_at AS m_created_at,
          |       m.origin AS m_origin, m.sender_device_id AS m_sender_device_id
          |FROM conversations c
          |LEFT JOIN roster_friends rf ON c.peer_id = rf.user_id
          |LEFT JOIN roster_groups rg ON c.conversation_id = rg.group_id
          |LEFT JOIN messages m ON c.conversation_id = m.conversation_id AND c.last_message_id = m.message_id
          |ORDER BY COALESCE(c.last_message_at, c.updated_at) DESC
          |""".stripMargin
      val ps = conn.prepareStatement(sql)
      try
        val rs = ps.executeQuery()
        try
          val buf = List.newBuilder[ConversationSummary]
          while rs.next() do
            val convId = rs.getString("conversation_id")
            val convKind = rs.getString("kind")
            val peerId = rs.getString("peer_id")
            val convTitle = rs.getString("title")
            val rfUsername = Option(rs.getString("rf_username")).filter(_.nonEmpty).getOrElse(peerId)
            val rfDisp = Option(rs.getString("rf_display_name"))
              .filter(_.nonEmpty)
              .orElse(Option(rs.getString("rg_title")).filter(_.nonEmpty))
              .getOrElse(if convTitle.nonEmpty then convTitle else convId)
            val lastMsgId = rs.getLong("last_message_id")
            val lastMsg =
              if rs.wasNull() || lastMsgId <= 0L || Option(rs.getString("m_body")).isEmpty then None
              else
                Some(
                  MessageSummary(
                    id = lastMsgId,
                    senderId = Option(rs.getString("m_sender_id")).getOrElse(""),
                    kind = Option(rs.getString("m_kind")).getOrElse("text"),
                    body = Option(rs.getString("m_body")).getOrElse(""),
                    createdAt = rs.getLong("m_created_at"),
                    attachments = None,
                    origin = Option(rs.getString("m_origin")).filter(_.nonEmpty),
                    senderDeviceId = Option(rs.getString("m_sender_device_id")).filter(_.nonEmpty)
                  )
                )
            buf += ConversationSummary(
              conversationId = convId,
              friend = FriendSummary(
                userId = if peerId.nonEmpty then peerId else convId,
                username = rfUsername,
                displayName = rfDisp,
                blocked = if rs.getInt("rf_blocked") != 0 then Some(true) else None
              ),
              lastMessage = lastMsg,
              unreadCount = 0,
              kind = Some(convKind),
              deviceId = if convKind == "device" then Some(peerId).filter(_.nonEmpty) else None
            )
          buf.result()
        finally rs.close()
      finally ps.close()
    }.map(_.map(_.getOrElse(Nil)))

  /**
   * Local-authoritative deletion: clears conversation messages and conversation metadata
   * without any server round-trip. Keeps delivery_state watermark so already-acked messages
   * are not re-ingested on reconnect against an era-1 server.
   */
  def deleteConversationHistory(conversationId: String): IO[Either[SocialStoreError, Int]] =
    withWrite { conn =>
      val delMsgs = conn.prepareStatement("DELETE FROM messages WHERE conversation_id = ?")
      val deleted =
        try
          delMsgs.setString(1, conversationId)
          delMsgs.executeUpdate()
        finally delMsgs.close()

      val delConv = conn.prepareStatement("DELETE FROM conversations WHERE conversation_id = ?")
      try
        delConv.setString(1, conversationId)
        delConv.executeUpdate()
      finally delConv.close()

      deleted
    }

  def evictToBudget(
    budgetBytes: Long = DefaultBudgetBytes,
    unackedFloorByConv: Map[String, Long] = Map.empty,
    batchSizePerConv: Int = 50
  ): IO[Either[SocialStoreError, Int]] =
    if budgetBytes <= 0L then IO.pure(Right(0))
    else
      withWrite { conn =>
        val db = currentDbPath
        var totalDeleted = 0
        def currentSizeBytes: Long =
          val st = conn.createStatement()
          try
            val rs = st.executeQuery("PRAGMA page_count")
            val pages = if rs.next() then rs.getLong(1) else 0L
            rs.close()
            val rs2 = st.executeQuery("PRAGMA page_size")
            val pageSize = if rs2.next() then rs2.getLong(1) else 4096L
            rs2.close()
            math.max(if os.isFile(db) then os.size(db) else 0L, pages * pageSize)
          finally st.close()

        var continue = currentSizeBytes > budgetBytes
        while continue do
          val convIds = scala.collection.mutable.ListBuffer.empty[String]
          val st = conn.createStatement()
          try
            val rs = st.executeQuery("SELECT DISTINCT conversation_id FROM messages")
            try while rs.next() do convIds += rs.getString(1)
            finally rs.close()
          finally st.close()

          var deletedThisRound = 0
          convIds.foreach { cid =>
            val floor = unackedFloorByConv.get(cid)
            val delSql = floor match
              case Some(f) =>
                """DELETE FROM messages
                  |WHERE conversation_id = ?
                  |  AND message_id IN (
                  |    SELECT message_id FROM messages
                  |    WHERE conversation_id = ? AND message_id < ?
                  |    ORDER BY created_at ASC, message_id ASC
                  |    LIMIT ?
                  |  )""".stripMargin
              case None =>
                """DELETE FROM messages
                  |WHERE conversation_id = ?
                  |  AND message_id IN (
                  |    SELECT message_id FROM messages
                  |    WHERE conversation_id = ?
                  |    ORDER BY created_at ASC, message_id ASC
                  |    LIMIT ?
                  |  )""".stripMargin
            val ps = conn.prepareStatement(delSql)
            try
              ps.setString(1, cid)
              ps.setString(2, cid)
              floor match
                case Some(f) =>
                  ps.setLong(3, f)
                  ps.setInt(4, batchSizePerConv)
                case None =>
                  ps.setInt(3, batchSizePerConv)
              deletedThisRound += ps.executeUpdate()
            finally ps.close()
          }
          totalDeleted += deletedThisRound
          if deletedThisRound == 0 then continue = false
          else
            conn.commit()
            conn.setAutoCommit(false)
            // Re-check size after vacuuming freed pages when needed
            val vac = conn.createStatement()
            try
              conn.setAutoCommit(true)
              vac.execute("VACUUM")
              conn.setAutoCommit(false)
            finally vac.close()
            continue = currentSizeBytes > budgetBytes

        totalDeleted
      }

  def vacuum(): IO[Either[SocialStoreError, Unit]] =
    IO.blocking {
      writeLock.synchronized {
        val db = currentDbPath
        if !os.isFile(db) then Right(())
        else
          try
            val conn = openReadWrite(db)
            try
              val st = conn.createStatement()
              try st.execute("VACUUM")
              finally st.close()
              Right(())
            finally conn.close()
          catch
            case t: Throwable =>
              Left(SocialStoreError(CodeUnavailable, s"VACUUM failed: ${t.getMessage}"))
      }
    }

  def backupVacuumInto(
    targetDir: os.Path = currentBackupDir,
    keepCount: Int = DefaultBackupKeepCount
  ): IO[Either[SocialStoreError, os.Path]] =
    IO.blocking {
      writeLock.synchronized {
        val db = currentDbPath
        if !os.isFile(db) then Left(SocialStoreError(CodeUnavailable, "social.db does not exist yet"))
        else
          try
            os.makeDir.all(targetDir)
            val ts = java.time.format.DateTimeFormatter
              .ofPattern("yyyyMMdd-HHmmss-SSS")
              .withZone(java.time.ZoneOffset.UTC)
              .format(java.time.Instant.now())
            val tmpTarget = targetDir / s".social-$ts.db.tmp"
            val finalTarget = targetDir / s"social-$ts.db"
            if os.exists(tmpTarget) then os.remove(tmpTarget)
            val conn = openReadOnly(db)
            try
              val escaped = tmpTarget.toString.replace("'", "''")
              val st = conn.createStatement()
              try st.execute(s"VACUUM INTO '$escaped'")
              finally st.close()
            finally conn.close()
            os.move(tmpTarget, finalTarget, replaceExisting = true)

            val existing = os
              .list(targetDir)
              .filter(p => os.isFile(p) && p.last.startsWith("social-") && p.last.endsWith(".db"))
              .sortBy(_.last)
            if existing.size > keepCount then
              existing.dropRight(keepCount).foreach { old =>
                try os.remove(old)
                catch case _: Throwable => ()
              }
            Right(finalTarget)
          catch
            case t: Throwable =>
              Left(SocialStoreError(CodeUnavailable, s"Backup VACUUM INTO failed: ${t.getMessage}"))
      }
    }
end SocialHistoryStore
