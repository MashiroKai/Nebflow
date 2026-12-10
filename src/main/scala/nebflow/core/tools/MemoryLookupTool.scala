package nebflow.core.tools

import io.circe.syntax.*
import io.circe.{Json, JsonObject}
import nebflow.core.memory.StructuredMemoryStore
import nebflow.core.memory.StructuredMemoryStore.{EvolutionEvent, Family, SearchHit}
import nebflow.core.project.TaskLedgerStore

/**
 * 阶段二小 LLM 专用只读检索工具（设计件 §2.5「先翻记忆」）。
 *
 * 仅在压缩边界提炼轮暴露给小 LLM（不进入主代理 `RootOrchestrationTools`），
 * 多路检索返回现有有效条目（含 `versionId` 与 `stale` 标记）、演化事件与账本快照。
 */
object MemoryLookupTool:

  val ToolName: String = "MemoryLookup"

  final case class TaskSnapshot(
    taskId: String,
    title: String,
    phase: Option[String],
    blocker: Option[String],
    dueTime: Option[Long]
  )

  final case class LookupOutcome(
    jsonText: String,
    reinjectedFactIds: Set[Long],
    reinjectedFactClaims: Map[Long, String]
  )

  val InputSchema: JsonObject = JsonObject(
    "type" -> "object".asJson,
    "additionalProperties" -> false.asJson,
    "properties" -> JsonObject(
      "taskIds" -> JsonObject(
        "type" -> "array".asJson,
        "items" -> JsonObject("type" -> "string".asJson).asJson,
        "description" -> "Task IDs mentioned in the window".asJson
      ).asJson,
      "keywords" -> JsonObject(
        "type" -> "array".asJson,
        "items" -> JsonObject("type" -> "string".asJson).asJson,
        "description" -> "Project names, decision topics, or keywords".asJson
      ).asJson,
      "entityType" -> JsonObject(
        "type" -> "string".asJson,
        "enum" -> Json.arr("task".asJson, "decision".asJson, "project".asJson, "preference".asJson)
      ).asJson,
      "limit" -> JsonObject("type" -> "integer".asJson, "minimum" -> 1.asJson, "maximum" -> 30.asJson).asJson
    ).asJson,
    "required" -> Json.arr()
  )

  def execute(
    dataRoot: os.Path,
    input: JsonObject,
    ledgerLookup: String => Option[TaskSnapshot] = defaultLedgerLookup,
    nowMs: Long = System.currentTimeMillis()
  ): Either[String, LookupOutcome] =
    val taskIds = input("taskIds")
      .flatMap(_.asArray)
      .map(_.flatMap(_.asString).map(_.trim).filter(_.nonEmpty).toList)
      .getOrElse(Nil)
    val keywords = input("keywords")
      .flatMap(_.asArray)
      .map(_.flatMap(_.asString).map(_.trim).filter(_.nonEmpty).toList)
      .getOrElse(Nil)
    val entityTypeRaw = input("entityType").flatMap(_.asString).map(_.trim).filter(_.nonEmpty)
    val familyEither = entityTypeRaw match
      case None => Right(None)
      case Some(w) =>
        Family.parse(w) match
          case Some(f) => Right(Some(f))
          case None => Left(s"invalid entityType: $w")

    familyEither.map { fam =>
      val limit = input("limit").flatMap(_.asNumber).flatMap(_.toInt).getOrElse(15).max(1).min(30)
      val (hits, events) = StructuredMemoryStore.lookupForSmallLlm(
        dataRoot = dataRoot,
        taskIds = taskIds,
        keywords = keywords,
        entityType = fam,
        limit = limit,
        nowMs = nowMs
      )
      val snapshots = taskIds.distinct.flatMap(tid => ledgerLookup(tid))
      val reinjectedIds = hits.map(_.fact.versionId).toSet
      val reinjectedClaims = hits.map(h => h.fact.versionId -> h.fact.claim).toMap
      val jsonText = renderJson(hits, events, snapshots).spaces2
      LookupOutcome(jsonText, reinjectedIds, reinjectedClaims)
    }

  def defaultLedgerLookup(taskId: String): Option[TaskSnapshot] =
    scala.util
      .Try(TaskLedgerStore.open().findSync(taskId))
      .toOption
      .flatten
      .map(t => TaskSnapshot(t.id, t.title, t.phase, t.blocker, t.dueTime))

  private def renderJson(
    hits: List[SearchHit],
    events: List[EvolutionEvent],
    snapshots: List[TaskSnapshot]
  ): Json =
    JsonObject(
      "facts" -> Json.fromValues(hits.map { h =>
        val f = h.fact
        JsonObject(
          "factId" -> f.versionId.asJson,
          "entityType" -> f.family.wire.asJson,
          "entityId" -> f.entityId.asJson,
          "aspect" -> f.aspect.asJson,
          "claim" -> f.claim.asJson,
          "observedAt" -> f.observedAt.asJson,
          "stale" -> h.stale.asJson,
          "confidence" -> f.confidence.asJson,
          "sourceMsgId" -> f.sourceMsgId.asJson
        ).asJson
      }),
      "evolutionEvents" -> Json.fromValues(events.map { ev =>
        JsonObject(
          "targetId" -> ev.targetId.asJson,
          "eventType" -> ev.eventType.wire.asJson,
          "summary" -> ev.summary.asJson,
          "ts" -> ev.ts.asJson
        ).asJson
      }),
      "ledgerSnapshots" -> Json.fromValues(snapshots.map { s =>
        JsonObject(
          "taskId" -> s.taskId.asJson,
          "title" -> s.title.asJson,
          "phase" -> s.phase.asJson,
          "blocker" -> s.blocker.asJson,
          "dueTime" -> s.dueTime.asJson
        ).asJson
      })
    ).asJson

end MemoryLookupTool
