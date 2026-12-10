package nebflow.core.tools

import cats.effect.IO
import io.circe.syntax.*
import io.circe.{Json, JsonObject}
import nebflow.core.memory.StructuredMemoryStore
import nebflow.core.memory.StructuredMemoryStore.{EvolutionEvent, Family, SearchHit}
import nebflow.shared.PathUtil

/**
 * 阶段二主代理只读结构化记忆检索工具（设计件 §1.2 / §2.3 / 审核意见 6）。
 *
 * 返回结果必带 `sourceMsgId`、`sessionId`、`ts`（`observedAt`）原话回溯锚点与 `stale` 新鲜度标记。
 */
object StructuredMemorySearchTool extends Tool:

  private val DefaultLimit = 10
  private val MaxLimit = 50
  private val MaxOutputChars = 12000

  override def name: String = "StructuredMemorySearch"

  override def description: String =
    "Search structured long-term memory (facts, decisions, preferences, project rules, and evolution events). " +
      "Returns facts with freshness markers (stale: true/false) and sourceMsgId/sessionId/ts anchors for tracing back to ConversationSearch."

  override def inputSchema: JsonObject = JsonObject(
    "type" -> "object".asJson,
    "properties" -> JsonObject(
      "query" -> JsonObject(
        "type" -> "string".asJson,
        "description" -> "Optional keyword query across claim, aspect, and entityId".asJson
      ).asJson,
      "entityType" -> JsonObject(
        "type" -> "string".asJson,
        "enum" -> Json.arr("task".asJson, "decision".asJson, "project".asJson, "preference".asJson),
        "description" -> "Optional entity family filter".asJson
      ).asJson,
      "entityId" -> JsonObject(
        "type" -> "string".asJson,
        "description" -> "Optional exact entityId (e.g. taskId or project name)".asJson
      ).asJson,
      "includeStale" -> JsonObject(
        "type" -> "boolean".asJson,
        "description" -> "Include stale facts (default false; stale-only matches are still returned with stale=true)".asJson
      ).asJson,
      "includeEvents" -> JsonObject(
        "type" -> "boolean".asJson,
        "description" -> "Include evolutionEvents for entityId (default false)".asJson
      ).asJson,
      "limit" -> JsonObject(
        "type" -> "integer".asJson,
        "minimum" -> 1.asJson,
        "maximum" -> MaxLimit.asJson,
        "description" -> s"Max hits to return (default $DefaultLimit, max $MaxLimit)".asJson
      ).asJson
    ).asJson,
    "required" -> Json.arr()
  )

  override def summarize(input: JsonObject): String =
    val q = input("query").flatMap(_.asString).getOrElse("")
    val eid = input("entityId").flatMap(_.asString).getOrElse("")
    s"StructuredMemorySearch(${Seq(eid, q).filter(_.nonEmpty).mkString(" ")})"

  override def summarizeResult(input: JsonObject, result: String): String =
    s"StructuredMemorySearch(${result.length} chars)"

  override def call(input: JsonObject, ctx: ToolContext): IO[Either[ToolError, String]] =
    if !ctx.isNebulaRoot then
      IO.pure(
        Left(
          ToolError("StructuredMemorySearch is restricted to the Nebula root agent. STRUCTURED_MEMORY_SEARCH_FORBIDDEN")
        )
      )
    else
      IO.blocking {
        executeSearch(PathUtil.dataRoot, input)
      }.handleErrorWith(e => IO.pure(Left(ToolError(s"StructuredMemorySearch failed: ${e.getMessage}"))))

  /** 可测试的纯查询执行入口（支持显式传入 `dataRoot`）。 */
  def executeSearch(
    dataRoot: os.Path,
    input: JsonObject,
    nowMs: Long = System.currentTimeMillis()
  ): Either[ToolError, String] =
    val query = input("query").flatMap(_.asString).map(_.trim).filter(_.nonEmpty)
    val entityId = input("entityId").flatMap(_.asString).map(_.trim).filter(_.nonEmpty)
    val entityTypeRaw = input("entityType").flatMap(_.asString).map(_.trim).filter(_.nonEmpty)
    val familyOpt = entityTypeRaw match
      case None => Right(None)
      case Some(w) =>
        Family.parse(w) match
          case Some(f) => Right(Some(f))
          case None => Left(ToolError(s"StructuredMemorySearch: invalid entityType '$w'"))

    familyOpt.map { fam =>
      val includeStale = input("includeStale").flatMap(_.asBoolean).getOrElse(false)
      val includeEvents = input("includeEvents").flatMap(_.asBoolean).getOrElse(false)
      val limit = input("limit").flatMap(_.asNumber).flatMap(_.toInt).getOrElse(DefaultLimit).max(1).min(MaxLimit)

      val hits = StructuredMemoryStore.searchFacts(
        dataRoot = dataRoot,
        query = query,
        family = fam,
        entityId = entityId,
        includeStale = includeStale,
        limit = limit,
        nowMs = nowMs
      )
      val events =
        if includeEvents then
          entityId.map(eid => StructuredMemoryStore.eventsOf(dataRoot, eid, limit = limit)).getOrElse(Nil)
        else Nil

      val rendered = renderJson(hits, events).spaces2
      if rendered.length <= MaxOutputChars then rendered
      else rendered.take(MaxOutputChars) + s"\n[truncated: $MaxOutputChars characters shown]"
    }

  private def renderJson(hits: List[SearchHit], events: List[EvolutionEvent]): Json =
    val staleOnly = hits.nonEmpty && hits.forall(_.stale)
    JsonObject(
      "count" -> hits.size.asJson,
      "staleOnly" -> staleOnly.asJson,
      "hits" -> Json.fromValues(hits.map { h =>
        val f = h.fact
        JsonObject(
          "versionId" -> f.versionId.asJson,
          "entityType" -> f.family.wire.asJson,
          "entityId" -> f.entityId.asJson,
          "aspect" -> f.aspect.asJson,
          "claim" -> f.claim.asJson,
          "observedAt" -> f.observedAt.asJson,
          "ts" -> f.observedAt.asJson,
          "staleAfterDays" -> f.staleAfterDays.asJson,
          "stale" -> h.stale.asJson,
          "confidence" -> f.confidence.asJson,
          "sourceMsgId" -> f.sourceMsgId.asJson,
          "sessionId" -> f.sessionId.asJson,
          "status" -> f.status.asJson
        ).asJson
      }),
      "evolutionEvents" -> Json.fromValues(events.map { ev =>
        JsonObject(
          "eventId" -> ev.eventId.asJson,
          "targetId" -> ev.targetId.asJson,
          "eventType" -> ev.eventType.wire.asJson,
          "summary" -> ev.summary.asJson,
          "ts" -> ev.ts.asJson,
          "sourceMsgId" -> ev.sourceMsgId.asJson,
          "sessionId" -> ev.sessionId.asJson
        ).asJson
      })
    ).asJson

end StructuredMemorySearchTool
