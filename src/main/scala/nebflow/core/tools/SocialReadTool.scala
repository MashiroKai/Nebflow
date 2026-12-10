package nebflow.core.tools

import cats.effect.IO
import io.circe.*
import io.circe.syntax.*
import nebflow.core.ask.AskSessions
import nebflow.core.{DropboxServicePort, FriendServicePort, NeblinkServicePort}
import nebflow.shared.*

import java.util.Locale

/**
 * Read-only social conversation & message retrieval tool (`SocialRead`).
 *
 * Implements the `social_read` capability with three actions:
 *   - `list_conversations(kind?)` — list friend / group / device conversations
 *   - `read_messages(conversationId?, locator?, around?, before?, after?, limit?)` —
 *     keyset-paginated (`messageId`) context window around a message or `nfmsg://` locator
 *   - `search_messages(query, scope?, targetId?, targetName?, limit?)` —
 *     reuses `FriendServicePort.searchSocialByScope` (plus device history) with remark names & locators
 *
 * Every invocation writes a structured JSONL audit record via `SocialReadAudit`.
 */
object SocialReadTool extends Tool:
  val Name = "SocialRead"
  val DefaultLimit = 20
  val MaxReadLimit = 100
  val MaxSearchLimit = 50
  val MaxQueryChars = 512
  val MaxPreviewChars = 160

  private val ValidActions = Set("list_conversations", "read_messages", "search_messages")
  private val ValidKinds = Set("all", "friend", "group", "device")

  override def name: String = Name

  override def description: String =
    "Read-only social conversation & message retrieval across NebLink friends, groups, and devices. " +
      "Supports three actions: `list_conversations` (list friend/group/device conversations with remarks and last-message locators), " +
      "`read_messages` (keyset-paginated messageId window using `around`/`before`/`after` or an `nfmsg://` locator), and " +
      "`search_messages` (search social messages with remark names and `nfmsg://` locators). " +
      "Every call is audit-logged."

  override def inputSchema: JsonObject = JsonObject(
    "type" -> "object".asJson,
    "properties" -> Json.obj(
      "action" -> Json.obj(
        "type" -> "string".asJson,
        "enum" -> Json.arr("list_conversations".asJson, "read_messages".asJson, "search_messages".asJson),
        "description" -> "Action to execute: 'list_conversations', 'read_messages', or 'search_messages'.".asJson
      ),
      "kind" -> Json.obj(
        "type" -> "string".asJson,
        "enum" -> Json.arr("all".asJson, "friend".asJson, "group".asJson, "device".asJson),
        "description" -> "Conversation kind filter for list_conversations ('all'|'friend'|'group'|'device') or explicit kind hint for read_messages ('friend'|'group'|'device').".asJson
      ),
      "conversationId" -> Json.obj(
        "type" -> "string".asJson,
        "description" -> "Target conversationId (or peer deviceId for device conversations) for read_messages.".asJson
      ),
      "locator" -> Json.obj(
        "type" -> "string".asJson,
        "description" -> "Canonical message locator URI (`nfmsg://<kind>/<conversationId>?m=<messageId>`) for read_messages.".asJson
      ),
      "around" -> Json.obj(
        "type" -> "string".asJson,
        "description" -> "Keyset anchor messageId to fetch a centered +/-N context window.".asJson
      ),
      "before" -> Json.obj(
        "type" -> "string".asJson,
        "description" -> "Keyset cursor messageId to fetch older messages strictly before it.".asJson
      ),
      "after" -> Json.obj(
        "type" -> "string".asJson,
        "description" -> "Keyset cursor messageId to fetch newer messages strictly after it.".asJson
      ),
      "query" -> Json.obj(
        "type" -> "string".asJson,
        "description" -> "Search query string (required for search_messages).".asJson
      ),
      "scope" -> Json.obj(
        "type" -> "string".asJson,
        "enum" -> Json.arr("all".asJson, "friend".asJson, "group".asJson, "device".asJson),
        "description" -> "Search scope for search_messages: 'all' (default), 'friend', 'group', or 'device'.".asJson
      ),
      "targetId" -> Json.obj(
        "type" -> "string".asJson,
        "description" -> "Optional conversationId, friend userId, groupId, or deviceId filter for search_messages.".asJson
      ),
      "targetName" -> Json.obj(
        "type" -> "string".asJson,
        "description" -> "Optional remark/displayName/group title/device name substring filter for search_messages.".asJson
      ),
      "limit" -> Json.obj(
        "type" -> "integer".asJson,
        "description" -> "Max items to return (read_messages: 1..100, search_messages: 1..50, default 20).".asJson
      )
    ),
    "required" -> Json.arr("action".asJson),
    "additionalProperties" -> false.asJson
  )

  override def summarize(input: JsonObject): String =
    val action = input("action").flatMap(_.asString).getOrElse("?")
    action match
      case "list_conversations" =>
        val k = input("kind").flatMap(_.asString).getOrElse("all")
        s"SocialRead(list_conversations, kind=$k)"
      case "read_messages" =>
        val target =
          input("locator").flatMap(_.asString).orElse(input("conversationId").flatMap(_.asString)).getOrElse("?")
        s"SocialRead(read_messages, $target)"
      case "search_messages" =>
        val q = input("query").flatMap(_.asString).getOrElse("").take(40)
        s"SocialRead(search_messages, $q)"
      case _ => s"SocialRead($action)"

  override def summarizeResult(input: JsonObject, result: String): String =
    if result.length > 200 then result.take(197) + "..." else result

  private def isAuthorizedSession(ctx: ToolContext): Boolean =
    ctx.isNebulaRoot ||
      AskSessions.isAskSession(ctx.sessionId) ||
      ctx.sessionId.exists(SessionScope.isMainSession)

  private def previewBody(body: String): String =
    val s = body.trim.replaceAll("\\s+", " ")
    if s.length <= MaxPreviewChars then s else s.take(MaxPreviewChars - 3) + "..."

  private def stringField(input: JsonObject, key: String): Option[String] =
    input(key)
      .flatMap { j =>
        j.asString.orElse(j.asNumber.map(_.toString))
      }
      .map(_.trim)
      .filter(_.nonEmpty)

  private def auditAndReturn(
    ctx: ToolContext,
    action: String,
    target: Option[String],
    locator: Option[String],
    query: Option[String],
    dataRootOverride: Option[os.Path]
  )(res: Either[ToolError, (Json, Int)]): Either[ToolError, String] =
    res match
      case Left(err) =>
        SocialReadAudit.record(
          ctx = ctx,
          action = action,
          target = target,
          locator = locator,
          query = query,
          hitCount = 0,
          status = "error",
          error = Some(err.message),
          dataRootOverride = dataRootOverride
        )
        Left(err)
      case Right((json, count)) =>
        SocialReadAudit.record(
          ctx = ctx,
          action = action,
          target = target,
          locator = locator,
          query = query,
          hitCount = count,
          status = "ok",
          error = None,
          dataRootOverride = dataRootOverride
        )
        Right(json.spaces2)

  override def call(input: JsonObject, ctx: ToolContext): IO[Either[ToolError, String]] =
    executeCall(input, ctx)

  private[tools] def executeCall(
    input: JsonObject,
    ctx: ToolContext,
    dataRootOverride: Option[os.Path] = None
  ): IO[Either[ToolError, String]] =
    if !isAuthorizedSession(ctx) then
      IO.pure(
        Left(
          ToolError(
            "SocialRead is only available in Nebula root, Bot, Temp, and Canvas Ask sessions. (SOCIAL_READ_FORBIDDEN)"
          )
        )
      )
    else
      val action = input("action").flatMap(_.asString).map(_.trim.toLowerCase(Locale.ROOT)).getOrElse("")
      if !ValidActions.contains(action) then
        IO.pure(
          Left(
            ToolError(
              s"SocialRead: invalid action '$action' (expected one of: list_conversations, read_messages, search_messages). (INVALID_ACTION)"
            )
          )
        )
      else
        action match
          case "list_conversations" => handleListConversations(input, ctx, dataRootOverride)
          case "read_messages" => handleReadMessages(input, ctx, dataRootOverride)
          case "search_messages" => handleSearchMessages(input, ctx, dataRootOverride)

  private def handleListConversations(
    input: JsonObject,
    ctx: ToolContext,
    dataRootOverride: Option[os.Path]
  ): IO[Either[ToolError, String]] =
    val kind =
      input("kind").flatMap(_.asString).map(_.trim.toLowerCase(Locale.ROOT)).filter(_.nonEmpty).getOrElse("all")
    if !ValidKinds.contains(kind) then
      IO.pure(
        Left(ToolError(s"SocialRead: invalid kind '$kind' (expected: all, friend, group, device). (INVALID_KIND)"))
      )
    else
      val needSocial = kind == "all" || kind == "friend" || kind == "group"
      val needDevice = kind == "all" || kind == "device"
      val fsOpt = ctx.sharedResources.flatMap(_.friendService)
      val nsOpt = ctx.sharedResources.flatMap(_.neblinkService)
      val dbxOpt = ctx.sharedResources.flatMap(_.dropboxService)

      val socialIo: IO[(List[Json], Long => Long, Option[String])] =
        if !needSocial then IO.pure((Nil, identity, None))
        else
          fsOpt match
            case None => IO.pure((Nil, identity, Some("NebLink friend service unavailable")))
            case Some(fs) =>
              fs.listConversationEntries.map {
                case Left(err) => (Nil, identity, Some(err))
                case Right(convs) =>
                  val filtered = convs.filter(c => kind == "all" || c.kind == kind)
                  val items = filtered.map { c =>
                    val lastLoc =
                      c.lastMessageId.map(mid => SocialMessageLocator.formatUri(c.kind, c.conversationId, mid.toString))
                    Json.obj(
                      "conversationId" -> c.conversationId.asJson,
                      "kind" -> c.kind.asJson,
                      "displayName" -> c.displayName.asJson,
                      "remark" -> c.remark.filter(_.nonEmpty).asJson,
                      "peerId" -> Option(c.peerId).filter(_.nonEmpty).asJson,
                      "unreadCount" -> c.unreadCount.asJson,
                      "lastMessageAt" -> c.lastMessageAt.asJson,
                      "lastMessageId" -> c.lastMessageId.map(_.toString).asJson,
                      "lastMessagePreview" -> c.lastMessagePreview.map(previewBody).asJson,
                      "lastMessageLocator" -> lastLoc.asJson
                    )
                  }
                  (items, identity, None)
              }

      val deviceIo: IO[(List[Json], Option[String])] =
        if !needDevice then IO.pure((Nil, None))
        else
          (nsOpt, dbxOpt) match
            case (_, None) => IO.pure((Nil, Some("Dropbox device service unavailable")))
            case (nsMaybe, Some(dbx)) =>
              for
                peers <- nsMaybe.fold(IO.pure(List.empty[PeerInfo]))(_.peers.handleError(_ => Nil))
                histIds <- dbx.listDeviceIds.handleError(_ => Nil)
                peerMap = peers.map(p => p.deviceId -> p).toMap
                allIds = (peers.map(_.deviceId) ++ histIds).distinct
                rows <- cats.Traverse[List].traverse(allIds) { devId =>
                  dbx.getHistory(devId).map { msgs =>
                    val sorted = msgs.sortBy(m => (m.ts, m.msgId))
                    val lastOpt = sorted.lastOption
                    val disp = peerMap.get(devId).map(_.deviceName).filter(_.nonEmpty).getOrElse(devId)
                    val lastBody = lastOpt.map(m => if m.text.nonEmpty then m.text else m.fileName).getOrElse("")
                    val lastLoc = lastOpt.map(m => SocialMessageLocator.formatUri("device", devId, m.msgId))
                    val lastTs = lastOpt.map(_.ts).getOrElse(0L)
                    (
                      lastTs,
                      Json.obj(
                        "conversationId" -> devId.asJson,
                        "kind" -> "device".asJson,
                        "displayName" -> disp.asJson,
                        "remark" -> Json.Null,
                        "peerId" -> devId.asJson,
                        "unreadCount" -> 0.asJson,
                        "lastMessageAt" -> lastTs.asJson,
                        "lastMessageId" -> lastOpt.map(_.msgId).asJson,
                        "lastMessagePreview" -> lastOpt.map(_ => previewBody(lastBody)).asJson,
                        "lastMessageLocator" -> lastLoc.asJson
                      )
                    )
                  }
                }
              yield (rows.sortBy(-_._1).map(_._2), None)

      for
        (socialItems, _, socialNote) <- socialIo
        (deviceItems, deviceNote) <- deviceIo
      yield
        val result: Either[ToolError, (Json, Int)] =
          if kind != "all" && kind != "device" && socialItems.isEmpty && socialNote.isDefined then
            Left(ToolError(s"SocialRead (list_conversations/$kind): ${socialNote.get}"))
          else if kind == "device" && deviceItems.isEmpty && deviceNote.isDefined then
            Left(ToolError(s"SocialRead (list_conversations/device): ${deviceNote.get}"))
          else
            val merged = (socialItems ++ deviceItems).sortBy { j =>
              -j.hcursor.get[Long]("lastMessageAt").getOrElse(0L)
            }
            val notes = List(
              socialNote.map("socialNote" -> _.asJson),
              deviceNote.map("deviceNote" -> _.asJson)
            ).flatten
            val obj = JsonObject(
              "action" -> "list_conversations".asJson,
              "kind" -> kind.asJson,
              "total" -> merged.size.asJson,
              "conversations" -> merged.asJson
            )
            val finalJson = Json.fromJsonObject(notes.foldLeft(obj) { case (acc, (k, v)) => acc.add(k, v) })
            Right((finalJson, merged.size))
        auditAndReturn(ctx, "list_conversations", Some(kind), None, None, dataRootOverride)(result)

  private def handleReadMessages(
    input: JsonObject,
    ctx: ToolContext,
    dataRootOverride: Option[os.Path]
  ): IO[Either[ToolError, String]] =
    val locatorRaw = stringField(input, "locator")
    val convIdRaw = stringField(input, "conversationId")
    val kindHint = stringField(input, "kind").map(_.toLowerCase(Locale.ROOT))
    val aroundRaw = stringField(input, "around")
    val beforeRaw = stringField(input, "before")
    val afterRaw = stringField(input, "after")
    val limit = input("limit").flatMap(_.asNumber.flatMap(_.toInt)).getOrElse(DefaultLimit).max(1).min(MaxReadLimit)

    val cursorCount = List(aroundRaw, beforeRaw, afterRaw).count(_.isDefined)
    val parsedLocEither: Either[String, Option[SocialMessageLocator]] = locatorRaw match
      case None => Right(None)
      case Some(l) => SocialMessageLocator.parse(l).map(Some(_))

    val validated: Either[
      ToolError,
      (Option[SocialMessageLocator], String, Option[String], Option[String], Option[String], Option[String])
    ] =
      if cursorCount > 1 then
        Left(ToolError("SocialRead: `around`, `before`, and `after` are mutually exclusive. (INVALID_CURSOR)"))
      else if kindHint.exists(k => !SocialMessageLocator.ValidKinds.contains(k)) then
        Left(ToolError(s"SocialRead: invalid kind '${kindHint.get}' (expected: friend, group, device). (INVALID_KIND)"))
      else
        parsedLocEither match
          case Left(err) => Left(ToolError(s"SocialRead: $err (INVALID_LOCATOR)"))
          case Right(Some(loc)) =>
            if convIdRaw.exists(_ != loc.conversationId) then
              Left(
                ToolError(
                  s"SocialRead: conversationId '${convIdRaw.get}' does not match locator conversationId '${loc.conversationId}'. (LOCATOR_MISMATCH)"
                )
              )
            else if kindHint.exists(_ != loc.kind) then
              Left(
                ToolError(
                  s"SocialRead: kind '${kindHint.get}' does not match locator kind '${loc.kind}'. (LOCATOR_MISMATCH)"
                )
              )
            else
              val effectiveAround = if cursorCount == 0 then Some(loc.messageId) else aroundRaw
              Right((Some(loc), loc.conversationId, Some(loc.kind), effectiveAround, beforeRaw, afterRaw))
          case Right(None) =>
            convIdRaw match
              case None =>
                Left(ToolError("SocialRead: `read_messages` requires `conversationId` or `locator`. (MISSING_TARGET)"))
              case Some(cid) =>
                Right((None, cid, kindHint, aroundRaw, beforeRaw, afterRaw))

    validated match
      case Left(err) =>
        IO.pure(auditAndReturn(ctx, "read_messages", convIdRaw, locatorRaw, None, dataRootOverride)(Left(err)))
      case Right((locOpt, convId, explicitKindOpt, effAround, effBefore, effAfter)) =>
        val fsOpt = ctx.sharedResources.flatMap(_.friendService)
        val nsOpt = ctx.sharedResources.flatMap(_.neblinkService)
        val dbxOpt = ctx.sharedResources.flatMap(_.dropboxService)

        val resolveConvMetaIo: IO[(String, Option[String])] =
          explicitKindOpt match
            case Some("device") =>
              nsOpt.fold(IO.pure(("device", Some(convId))))(
                _.peers
                  .map(ps => ("device", ps.find(_.deviceId == convId).map(_.deviceName).orElse(Some(convId))))
                  .handleError(_ => ("device", Some(convId)))
              )
            case Some(k) =>
              fsOpt match
                case None => IO.pure((k, None))
                case Some(fs) =>
                  fs.listConversationEntries.map {
                    case Right(convs) =>
                      val dn = convs.find(_.conversationId == convId).map(_.displayName)
                      (k, dn)
                    case Left(_) => (k, None)
                  }
            case None =>
              for
                socialMatch <- fsOpt match
                  case None => IO.pure(None)
                  case Some(fs) =>
                    fs.listConversationEntries
                      .map {
                        case Right(convs) =>
                          convs.find(_.conversationId == convId).map(c => (c.kind, Some(c.displayName)))
                        case Left(_) => None
                      }
                      .handleError(_ => None)
                resolved <- socialMatch match
                  case Some(pair) => IO.pure(pair)
                  case None =>
                    dbxOpt match
                      case None => IO.pure(("friend", None))
                      case Some(dbx) =>
                        for
                          hist <- dbx.getHistory(convId).handleError(_ => Nil)
                          peers <- nsOpt.fold(IO.pure(List.empty[PeerInfo]))(_.peers.handleError(_ => Nil))
                          peerOpt = peers.find(_.deviceId == convId)
                        yield
                          if hist.nonEmpty || peerOpt.isDefined then
                            ("device", peerOpt.map(_.deviceName).orElse(Some(convId)))
                          else ("friend", None)
              yield resolved

        resolveConvMetaIo.flatMap { case (resolvedKind, convNameOpt) =>
          val readIo: IO[Either[ToolError, (Json, Int)]] =
            if resolvedKind == "device" then
              dbxOpt match
                case None =>
                  IO.pure(Left(ToolError("SocialRead: Dropbox device service unavailable.")))
                case Some(dbx) =>
                  dbx.getHistory(convId).map { msgs =>
                    val sorted = msgs.sortBy(m => (m.ts, m.msgId))
                    val (window, hasBefore, hasAfter) = sliceDeviceWindow(sorted, effAround, effBefore, effAfter, limit)
                    val disp = convNameOpt.getOrElse(convId)
                    val msgJsons = window.map { m =>
                      val body = if m.text.nonEmpty then m.text else s"[file: ${m.fileName}]"
                      val loc = SocialMessageLocator.formatUri("device", convId, m.msgId)
                      Json.obj(
                        "messageId" -> m.msgId.asJson,
                        "conversationId" -> convId.asJson,
                        "kind" -> "device".asJson,
                        "senderId" -> m.direction.asJson,
                        "displayName" -> disp.asJson,
                        "createdAt" -> m.ts.asJson,
                        "msgKind" -> m.kind.asJson,
                        "body" -> body.asJson,
                        "locator" -> loc.asJson
                      )
                    }
                    val json = Json.obj(
                      "action" -> "read_messages".asJson,
                      "conversationId" -> convId.asJson,
                      "kind" -> "device".asJson,
                      "displayName" -> disp.asJson,
                      "hasBefore" -> hasBefore.asJson,
                      "hasAfter" -> hasAfter.asJson,
                      "oldestMessageId" -> window.headOption.map(_.msgId).asJson,
                      "newestMessageId" -> window.lastOption.map(_.msgId).asJson,
                      "total" -> window.size.asJson,
                      "messages" -> msgJsons.asJson
                    )
                    Right((json, window.size))
                  }
            else
              fsOpt match
                case None =>
                  IO.pure(Left(ToolError("SocialRead: NebLink friend service unavailable.")))
                case Some(fs) =>
                  val parseLongCursor: (String, Option[String]) => Either[ToolError, Option[Long]] = {
                    case (_, None) => Right(None)
                    case (label, Some(raw)) =>
                      raw.toLongOption match
                        case Some(v) if v >= 0L => Right(Some(v))
                        case _ =>
                          Left(
                            ToolError(
                              s"SocialRead: `$label` must be a non-negative integer messageId for $resolvedKind conversations, got '$raw'. (INVALID_CURSOR)"
                            )
                          )
                  }
                  (
                    parseLongCursor("around", effAround),
                    parseLongCursor("before", effBefore),
                    parseLongCursor("after", effAfter)
                  ) match
                    case (Left(e), _, _) => IO.pure(Left(e))
                    case (_, Left(e), _) => IO.pure(Left(e))
                    case (_, _, Left(e)) => IO.pure(Left(e))
                    case (Right(aLong), Right(bLong), Right(afLong)) =>
                      fs.listMessagesWindow(convId, around = aLong, before = bLong, after = afLong, limit = limit).map {
                        case Left(err) => Left(ToolError(s"SocialRead (read_messages): $err"))
                        case Right(win) =>
                          val disp = convNameOpt.getOrElse(convId)
                          val msgJsons = win.messages.map { m =>
                            val loc = SocialMessageLocator.formatUri(resolvedKind, convId, m.id.toString)
                            Json.obj(
                              "messageId" -> m.id.toString.asJson,
                              "conversationId" -> convId.asJson,
                              "kind" -> resolvedKind.asJson,
                              "senderId" -> m.senderId.asJson,
                              "displayName" -> disp.asJson,
                              "createdAt" -> m.createdAt.asJson,
                              "msgKind" -> m.kind.asJson,
                              "body" -> m.body.asJson,
                              "locator" -> loc.asJson
                            )
                          }
                          val json = Json.obj(
                            "action" -> "read_messages".asJson,
                            "conversationId" -> convId.asJson,
                            "kind" -> resolvedKind.asJson,
                            "displayName" -> disp.asJson,
                            "hasBefore" -> win.hasBefore.asJson,
                            "hasAfter" -> win.hasAfter.asJson,
                            "oldestMessageId" -> win.messages.headOption.map(_.id.toString).asJson,
                            "newestMessageId" -> win.messages.lastOption.map(_.id.toString).asJson,
                            "total" -> win.messages.size.asJson,
                            "messages" -> msgJsons.asJson
                          )
                          Right((json, win.messages.size))
                      }

          readIo.map(
            auditAndReturn(
              ctx,
              "read_messages",
              Some(convId),
              locOpt.map(_.uri).orElse(locatorRaw),
              None,
              dataRootOverride
            )
          )
        }

  private def sliceDeviceWindow(
    sorted: List[DropboxMessage],
    around: Option[String],
    before: Option[String],
    after: Option[String],
    limit: Int
  ): (List[DropboxMessage], Boolean, Boolean) =
    if sorted.isEmpty then (Nil, false, false)
    else
      (around, before, after) match
        case (Some(anchorId), _, _) =>
          val idx = sorted.indexWhere(_.msgId == anchorId)
          if idx < 0 then (Nil, false, false)
          else
            val beforeTarget = limit / 2
            val start = math.max(0, idx - beforeTarget)
            val end = math.min(sorted.size, start + limit)
            (sorted.slice(start, end), start > 0, end < sorted.size)
        case (None, Some(beforeId), _) =>
          val idx = sorted.indexWhere(_.msgId == beforeId)
          if idx < 0 then (Nil, false, false)
          else
            val start = math.max(0, idx - limit)
            (sorted.slice(start, idx), start > 0, idx < sorted.size)
        case (None, None, Some(afterId)) =>
          val idx = sorted.indexWhere(_.msgId == afterId)
          if idx < 0 then (Nil, false, false)
          else
            val start = idx + 1
            val end = math.min(sorted.size, start + limit)
            (sorted.slice(start, end), start > 0, end < sorted.size)
        case (None, None, None) =>
          val start = math.max(0, sorted.size - limit)
          (sorted.drop(start), start > 0, false)

  private def handleSearchMessages(
    input: JsonObject,
    ctx: ToolContext,
    dataRootOverride: Option[os.Path]
  ): IO[Either[ToolError, String]] =
    val query = stringField(input, "query").getOrElse("")
    val scope = stringField(input, "scope").map(_.toLowerCase(Locale.ROOT)).getOrElse("all")
    val targetId = stringField(input, "targetId")
    val targetName = stringField(input, "targetName")
    val limit = input("limit").flatMap(_.asNumber.flatMap(_.toInt)).getOrElse(DefaultLimit).max(1).min(MaxSearchLimit)

    if query.isEmpty then
      val err = ToolError("SocialRead: `query` must be non-empty for search_messages. (INVALID_QUERY)")
      IO.pure(auditAndReturn(ctx, "search_messages", Some(scope), None, None, dataRootOverride)(Left(err)))
    else if query.length > MaxQueryChars then
      val err = ToolError(s"SocialRead: `query` exceeds $MaxQueryChars characters. (INVALID_QUERY)")
      IO.pure(auditAndReturn(ctx, "search_messages", Some(scope), None, Some(query), dataRootOverride)(Left(err)))
    else if !ValidKinds.contains(scope) then
      val err = ToolError(s"SocialRead: invalid scope '$scope' (expected: all, friend, group, device). (INVALID_SCOPE)")
      IO.pure(auditAndReturn(ctx, "search_messages", Some(scope), None, Some(query), dataRootOverride)(Left(err)))
    else
      val needSocial = scope == "all" || scope == "friend" || scope == "group"
      val needDevice = scope == "all" || scope == "device"
      val fsOpt = ctx.sharedResources.flatMap(_.friendService)
      val nsOpt = ctx.sharedResources.flatMap(_.neblinkService)
      val dbxOpt = ctx.sharedResources.flatMap(_.dropboxService)

      val socialIo: IO[(List[(Long, Json)], Boolean, Option[String])] =
        if !needSocial then IO.pure((Nil, false, None))
        else
          fsOpt match
            case None => IO.pure((Nil, false, Some("NebLink friend service unavailable")))
            case Some(fs) =>
              fs.searchSocialByScope(query, scope, targetId, targetName).map {
                case Left(err) => (Nil, false, Some(err))
                case Right(outcome) =>
                  val mapped = outcome.hits.map { h =>
                    val kind = if SocialMessageLocator.ValidKinds.contains(h.scope) then h.scope else "friend"
                    val disp = if h.sourceName.nonEmpty then h.sourceName else h.conversationId
                    val loc = SocialMessageLocator.formatUri(kind, h.conversationId, h.messageId.toString)
                    (
                      h.createdAt,
                      Json.obj(
                        "kind" -> kind.asJson,
                        "conversationId" -> h.conversationId.asJson,
                        "displayName" -> disp.asJson,
                        "senderId" -> h.senderId.asJson,
                        "messageId" -> h.messageId.toString.asJson,
                        "createdAt" -> h.createdAt.asJson,
                        "snippet" -> h.body.asJson,
                        "locator" -> loc.asJson
                      )
                    )
                  }
                  (mapped, outcome.truncated, if outcome.failed then Some("social search partial failure") else None)
              }

      val deviceIo: IO[(List[(Long, Json)], Option[String])] =
        if !needDevice then IO.pure((Nil, None))
        else
          dbxOpt match
            case None => IO.pure((Nil, Some("Dropbox device service unavailable")))
            case Some(dbx) =>
              val qLower = query.toLowerCase(Locale.ROOT)
              val tidFilter = targetId
              val tnameFilter = targetName.map(_.toLowerCase(Locale.ROOT))
              for
                peers <- nsOpt.fold(IO.pure(List.empty[PeerInfo]))(_.peers.handleError(_ => Nil))
                histIds <- dbx.listDeviceIds.handleError(_ => Nil)
                peerMap = peers.map(p => p.deviceId -> p).toMap
                allIds = (peers.map(_.deviceId) ++ histIds).distinct.filter(id => tidFilter.forall(_ == id))
                hits <- cats.Traverse[List].traverse(allIds) { devId =>
                  val disp = peerMap.get(devId).map(_.deviceName).filter(_.nonEmpty).getOrElse(devId)
                  val nameOk = tnameFilter.forall(n =>
                    disp.toLowerCase(Locale.ROOT).contains(n) || devId.toLowerCase(Locale.ROOT).contains(n)
                  )
                  if !nameOk then IO.pure(Nil)
                  else
                    dbx.getHistory(devId).map { msgs =>
                      msgs.flatMap { m =>
                        val body = if m.text.nonEmpty then m.text else m.fileName
                        if body.toLowerCase(Locale.ROOT).contains(qLower) then
                          val loc = SocialMessageLocator.formatUri("device", devId, m.msgId)
                          Some(
                            (
                              m.ts,
                              Json.obj(
                                "kind" -> "device".asJson,
                                "conversationId" -> devId.asJson,
                                "displayName" -> disp.asJson,
                                "senderId" -> m.direction.asJson,
                                "messageId" -> m.msgId.asJson,
                                "createdAt" -> m.ts.asJson,
                                "snippet" -> body.asJson,
                                "locator" -> loc.asJson
                              )
                            )
                          )
                        else None
                      }
                    }
                }
              yield (hits.flatten, None)

      for
        (socialHits, socialTruncated, socialNote) <- socialIo
        (deviceHits, deviceNote) <- deviceIo
      yield
        val result: Either[ToolError, (Json, Int)] =
          if scope != "all" && scope != "device" && socialHits.isEmpty && socialNote.isDefined then
            Left(ToolError(s"SocialRead (search_messages/$scope): ${socialNote.get}"))
          else if scope == "device" && deviceHits.isEmpty && deviceNote.isDefined then
            Left(ToolError(s"SocialRead (search_messages/device): ${deviceNote.get}"))
          else
            val merged = (socialHits ++ deviceHits).sortBy(-_._1).take(limit).map(_._2)
            val notes = List(
              socialNote.map("socialNote" -> _.asJson),
              deviceNote.map("deviceNote" -> _.asJson)
            ).flatten
            val obj = JsonObject(
              "action" -> "search_messages".asJson,
              "query" -> query.asJson,
              "scope" -> scope.asJson,
              "total" -> merged.size.asJson,
              "truncated" -> socialTruncated.asJson,
              "results" -> merged.asJson
            )
            val finalJson = Json.fromJsonObject(notes.foldLeft(obj) { case (acc, (k, v)) => acc.add(k, v) })
            Right((finalJson, merged.size))
        auditAndReturn(ctx, "search_messages", Some(scope), None, Some(query), dataRootOverride)(result)
end SocialReadTool
