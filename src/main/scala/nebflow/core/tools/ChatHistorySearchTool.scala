package nebflow.core.tools

import cats.effect.IO
import cats.syntax.all.*
import io.circe.syntax.*
import io.circe.{Json, JsonObject}
import nebflow.core.{BotRecord, BotStore, RecallEngine}
import nebflow.core.ask.AskSessions
import nebflow.shared.{PathUtil, SessionScope}

import java.time.{Instant, LocalDate, LocalDateTime, ZoneId}
import java.time.format.DateTimeFormatter

/**
 * Unified public chat history search across Bot, Friend, and Group conversations.
 * Exposed to Bot sessions, Temp sessions, and Canvas Ask sessions.
 */
object ChatHistorySearchTool extends Tool:
  val Name = "ChatHistorySearch"
  val DefaultLimit = 20
  val MaxLimit = 50
  val MaxQueryChars = 512

  private val ValidScopes = Set("all", "bot", "friend", "group")

  override def name: String = Name

  override def description: String =
    "Search chat history across Bot conversations, Friend DMs, and Group chats (read-only). " +
      "Supports scope ('all' | 'bot' | 'friend' | 'group'), optional targetId/targetName, since/until time bounds, and limit."

  override def inputSchema: JsonObject = JsonObject(
    "type" -> "object".asJson,
    "properties" -> Json.obj(
      "query" -> Json.obj(
        "type" -> "string".asJson,
        "description" -> "Search keywords or natural-language query. Required.".asJson
      ),
      "scope" -> Json.obj(
        "type" -> "string".asJson,
        "enum" -> Json.arr("all".asJson, "bot".asJson, "friend".asJson, "group".asJson),
        "description" -> "Conversation scope to search: 'all' (default), 'bot', 'friend', or 'group'.".asJson
      ),
      "targetId" -> Json.obj(
        "type" -> "string".asJson,
        "description" -> "Optional target botId, sessionId, friend userId, conversationId, or groupId.".asJson
      ),
      "targetName" -> Json.obj(
        "type" -> "string".asJson,
        "description" -> "Optional target Bot name, Friend name, or Group title (case-insensitive substring match).".asJson
      ),
      "since" -> Json.obj(
        "type" -> "string".asJson,
        "description" -> "Optional start time (ISO-8601, 'YYYY-MM-DD', or 'YYYY-MM-DD HH:MM').".asJson
      ),
      "until" -> Json.obj(
        "type" -> "string".asJson,
        "description" -> "Optional end time (ISO-8601, 'YYYY-MM-DD', or 'YYYY-MM-DD HH:MM').".asJson
      ),
      "limit" -> Json.obj(
        "type" -> "integer".asJson,
        "description" -> s"Max results to return (1..$MaxLimit, default $DefaultLimit).".asJson
      )
    ),
    "required" -> Json.arr("query".asJson),
    "additionalProperties" -> false.asJson
  )

  override def summarize(input: JsonObject): String =
    val scope = input("scope").flatMap(_.asString).getOrElse("all")
    val q = input("query").flatMap(_.asString).getOrElse("").take(60)
    s"ChatHistorySearch(scope=$scope, $q)"

  override def summarizeResult(input: JsonObject, result: String): String =
    if result.length > 200 then result.take(197) + "..." else result

  final case class UnifiedHit(
    scope: String,
    sourceId: String,
    sourceName: String,
    sender: String,
    timestamp: Long,
    snippet: String,
    messageId: String
  )

  private[tools] def parseTimeBound(raw: String, isEnd: Boolean): Either[String, Long] =
    val s = raw.trim
    if s.isEmpty then Left("empty time bound")
    else if s.forall(_.isDigit) then
      scala.util.Try(s.toLong).toEither.left.map(_ => s"invalid epoch timestamp: $raw")
    else
      scala.util
        .Try(Instant.parse(s).toEpochMilli)
        .orElse(
          scala.util.Try {
            val ldt = LocalDateTime.parse(s, DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
            ldt.atZone(ZoneId.systemDefault()).toInstant.toEpochMilli
          }
        )
        .orElse(
          scala.util.Try {
            val ld = LocalDate.parse(s, DateTimeFormatter.ISO_LOCAL_DATE)
            val ldt = if isEnd then ld.atTime(23, 59, 59, 999_000_000) else ld.atStartOfDay()
            ldt.atZone(ZoneId.systemDefault()).toInstant.toEpochMilli
          }
        )
        .toEither
        .left
        .map(_ => s"invalid time format '$raw' (use ISO-8601, 'YYYY-MM-DD', or 'YYYY-MM-DD HH:MM')")

  private def isAuthorizedSession(ctx: ToolContext): Boolean =
    ctx.isNebulaRoot ||
      AskSessions.isAskSession(ctx.sessionId) ||
      ctx.sessionId.exists(SessionScope.isMainSession)

  override def call(input: JsonObject, ctx: ToolContext): IO[Either[ToolError, String]] =
    if !isAuthorizedSession(ctx) then
      IO.pure(
        Left(
          ToolError(
            "ChatHistorySearch is only available in Bot, Temp, and Canvas Ask sessions. (CHAT_HISTORY_SEARCH_FORBIDDEN)"
          )
        )
      )
    else
      val query = input("query").flatMap(_.asString).map(_.trim).getOrElse("")
      val scope = input("scope").flatMap(_.asString).map(_.trim.toLowerCase).filter(_.nonEmpty).getOrElse("all")
      val targetId = input("targetId").flatMap(_.asString).map(_.trim).filter(_.nonEmpty)
      val targetName = input("targetName").flatMap(_.asString).map(_.trim).filter(_.nonEmpty)
      val sinceRaw = input("since").flatMap(_.asString).map(_.trim).filter(_.nonEmpty)
      val untilRaw = input("until").flatMap(_.asString).map(_.trim).filter(_.nonEmpty)
      val limit = input("limit").flatMap(_.asNumber).flatMap(_.toInt).getOrElse(DefaultLimit).max(1).min(MaxLimit)

      if query.isEmpty then
        IO.pure(Left(ToolError("ChatHistorySearch: 'query' must be non-empty. (INVALID_QUERY)")))
      else if query.length > MaxQueryChars then
        IO.pure(
          Left(ToolError(s"ChatHistorySearch: 'query' exceeds $MaxQueryChars characters. (INVALID_QUERY)"))
        )
      else if !ValidScopes.contains(scope) then
        IO.pure(
          Left(
            ToolError(
              s"ChatHistorySearch: invalid scope '$scope' (expected one of: all, bot, friend, group). (INVALID_SCOPE)"
            )
          )
        )
      else
        val sinceParsed = sinceRaw.traverse(s => parseTimeBound(s, isEnd = false))
        val untilParsed = untilRaw.traverse(s => parseTimeBound(s, isEnd = true))
        (sinceParsed, untilParsed) match
          case (Left(err), _) => IO.pure(Left(ToolError(s"ChatHistorySearch: $err (INVALID_TIME_BOUND)")))
          case (_, Left(err)) => IO.pure(Left(ToolError(s"ChatHistorySearch: $err (INVALID_TIME_BOUND)")))
          case (Right(sinceMs), Right(untilMs)) =>
            executeSearch(query, scope, targetId, targetName, sinceMs, untilMs, limit, ctx)

  private[tools] def executeSearch(
    query: String,
    scope: String,
    targetId: Option[String],
    targetName: Option[String],
    sinceMs: Option[Long],
    untilMs: Option[Long],
    limit: Int,
    ctx: ToolContext,
    dataRootOverride: Option[os.Path] = None,
    botStoreOverride: Option[BotStore] = None
  ): IO[Either[ToolError, String]] =
    val dataRoot = dataRootOverride.getOrElse(PathUtil.dataRoot)
    val botStore = botStoreOverride.getOrElse(BotStore.default)
    val needBot = scope == "all" || scope == "bot"
    val needSocial = scope == "all" || scope == "friend" || scope == "group"

    val botLegIo: IO[(List[UnifiedHit], Option[String])] =
      if !needBot then IO.pure((Nil, None))
      else
        for
          bots <- botStore.list.handleError(_ => Nil)
          botsBySid = bots.map(b => b.sessionId -> b).toMap
          matchedBotOpt = (targetId, targetName) match
            case (Some(tid), _) =>
              bots.find(b => b.id == tid || b.sessionId == tid)
            case (None, Some(tname)) =>
              val lower = tname.toLowerCase
              bots.find(b => b.name.toLowerCase == lower).orElse(bots.find(b => b.name.toLowerCase.contains(lower)))
            case _ => None
          sidFilter = matchedBotOpt.map(_.sessionId).orElse(targetId)
          botResult <-
            if targetId.isDefined && matchedBotOpt.isEmpty && targetId.exists(_.startsWith("bot-")) && !targetId.exists(
                _.startsWith("bot-sess-")
              )
            then IO.pure((Nil, None))
            else if targetName.isDefined && matchedBotOpt.isEmpty && scope == "bot" && bots.nonEmpty then
              IO.pure((Nil, None))
            else
              IO.blocking {
                RecallEngine.queryChatSearch(
                  dataRoot = dataRoot,
                  q = query,
                  kinds = Nil,
                  sid = sidFilter,
                  since = sinceMs,
                  until = untilMs,
                  limit = limit
                )
              }.map {
                case Left(err) => (Nil, Some(err))
                case Right(qr) =>
                  val hits = qr.hits.flatMap { h =>
                    val botOpt = botsBySid.get(h.sid)
                    val sourceId = botOpt.map(_.id).getOrElse(h.sid)
                    val sourceName = botOpt.map(_.name).getOrElse(h.sid)
                    val nameOk = targetName.forall { tn =>
                      val lower = tn.toLowerCase
                      sourceName.toLowerCase.contains(lower) || h.sid.toLowerCase.contains(lower)
                    }
                    if !nameOk then None
                    else
                      Some(
                        UnifiedHit(
                          scope = "bot",
                          sourceId = sourceId,
                          sourceName = sourceName,
                          sender = h.kind,
                          timestamp = h.ts,
                          snippet = h.snippet,
                          messageId = if h.stableId.nonEmpty then h.stableId else s"${h.sid}:${h.ord}"
                        )
                      )
                  }
                  (hits, None)
              }
        yield botResult

    val socialLegIo: IO[(List[UnifiedHit], Boolean, Option[String])] =
      if !needSocial then IO.pure((Nil, false, None))
      else
        ctx.sharedResources.flatMap(_.friendService) match
          case None => IO.pure((Nil, false, Some("NebLink friend service unavailable")))
          case Some(fs) =>
            fs.searchSocialByScope(query, scope, targetId, targetName).map {
              case Left(err) => (Nil, false, Some(err))
              case Right(outcome) =>
                val filtered = outcome.hits.filter { h =>
                  sinceMs.forall(h.createdAt >= _) && untilMs.forall(h.createdAt <= _)
                }
                val mapped = filtered.map { h =>
                  UnifiedHit(
                    scope = h.scope,
                    sourceId = h.conversationId,
                    sourceName = if h.sourceName.nonEmpty then h.sourceName else h.conversationId,
                    sender = h.senderId,
                    timestamp = h.createdAt,
                    snippet = h.body,
                    messageId = h.messageId.toString
                  )
                }
                (mapped, outcome.truncated, if outcome.failed then Some("social search partial failure") else None)
            }

    for
      (botHits, botNote) <- botLegIo
      (socialHits, socialTruncated, socialNote) <- socialLegIo
      res <-
        if scope != "all" && scope != "bot" && socialHits.isEmpty && socialNote.isDefined && botHits.isEmpty then
          IO.pure(Left(ToolError(s"ChatHistorySearch ($scope): ${socialNote.get} (SOCIAL_SEARCH_UNAVAILABLE)")))
        else
          val merged = (botHits ++ socialHits).sortBy(-_.timestamp).take(limit)
          val jsonHits = merged.map { h =>
            Json.obj(
              "scope" -> h.scope.asJson,
              "sourceId" -> h.sourceId.asJson,
              "sourceName" -> h.sourceName.asJson,
              "sender" -> h.sender.asJson,
              "timestamp" -> h.timestamp.asJson,
              "snippet" -> h.snippet.asJson,
              "messageId" -> h.messageId.asJson
            )
          }
          val baseObj = JsonObject(
            "query" -> query.asJson,
            "scope" -> scope.asJson,
            "total" -> merged.size.asJson,
            "results" -> jsonHits.asJson,
            "truncated" -> socialTruncated.asJson
          )
          val withNotes = List(
            botNote.map("botNote" -> _.asJson),
            socialNote.map("socialNote" -> _.asJson)
          ).flatten.foldLeft(baseObj) { case (acc, (k, v)) => acc.add(k, v) }
          IO.pure(Right(Json.fromJsonObject(withNotes).spaces2))
    yield res
end ChatHistorySearchTool
