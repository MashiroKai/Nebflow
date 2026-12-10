package nebflow.core.memory

import io.circe.syntax.*
import io.circe.{Json, JsonObject}
import nebflow.core.memory.StructuredMemoryStore.*
import nebflow.core.memory.VisibleMessageFilter.MessageEnvelope
import nebflow.core.tools.MemoryDirectWriteGuard

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, StandardOpenOption}

/**
 * 阶段二小 LLM 输出校验关卡（设计件 §2.4 六道确定性关卡 + §2.2 Schema 单一来源 + 审核意见 8 脱敏关）。
 *
 * 关卡：
 *   ① Schema 关：必填、类型、封闭枚举、`additionalProperties: false`、`confidence ∈ [0,1]`、`staleAfterDays > 0`
 *   ② 锚点关：`sourceMsgId` 命中本窗口信封；`task` 实体存在账本（否则转 `unlinked`）；`targetFactId` 命中回灌集合
 *   ③ 时间关：由信封回填 `observedAt` / `ts`，断言 `ts <= maxWindowTs`
 *   ④ 一致关：同批同实体同方面不互斥；`claim` 非空且不复述 `mentionText`；`confirms` 不带新内容；`proposedCases` 过 `MemoryDirectWriteGuard`
 *   ⑤ 置信关：`confidence < minConfidence`（默认 0.6）转 `unlinked`
 *   ⑥ 脱敏关（审核意见 8）：`claim`/`summary`/`mentionText`/`trigger`/`source` 命中凭据形态即拒收；严禁污染 `Soul.md`/`User.md`
 */
object MemoryOutputValidator:

  val DefaultMinConfidence: Double = 0.6

  final case class RejectedItem(gate: String, itemType: String, detail: String)

  final case class ValidationResult(
    batch: CommitBatch,
    rejected: List[RejectedItem]
  )

  final case class SchemaFailure(errors: List[String])

  // ── §2.2 Schema 单一来源（同时供 MemoryCommit 工具入参 schema 与 Gate ① 校验使用）──────────

  private val AllowedTopKeys = Set("facts", "evolutionEvents", "unlinkedMentions", "proposedCases")

  private val AllowedFactKeys = Set(
    "entityType",
    "entityId",
    "aspect",
    "claim",
    "sourceMsgId",
    "confidence",
    "staleAfterDays",
    "relation",
    "targetFactId",
    "status",
    "secretRef"
  )
  private val RequiredFactKeys = Set("entityType", "entityId", "claim", "sourceMsgId", "confidence", "relation")
  private val AllowedEventKeys = Set("targetId", "eventType", "summary", "sourceMsgId")
  private val RequiredEventKeys = Set("targetId", "eventType", "summary", "sourceMsgId")
  private val AllowedUnlinkedKeys = Set("mentionText", "sourceMsgId", "reason")
  private val RequiredUnlinkedKeys = Set("mentionText", "sourceMsgId", "reason")
  private val AllowedProposedKeys = Set("trigger", "source", "reason")
  private val RequiredProposedKeys = Set("trigger", "source", "reason")

  val CommitJsonSchema: JsonObject = JsonObject(
    "type" -> "object".asJson,
    "additionalProperties" -> false.asJson,
    "required" -> Json.arr(
      "facts".asJson,
      "evolutionEvents".asJson,
      "unlinkedMentions".asJson,
      "proposedCases".asJson
    ),
    "properties" -> JsonObject(
      "facts" -> JsonObject(
        "type" -> "array".asJson,
        "items" -> JsonObject(
          "type" -> "object".asJson,
          "additionalProperties" -> false.asJson,
          "required" -> Json.arr(
            "entityType".asJson,
            "entityId".asJson,
            "claim".asJson,
            "sourceMsgId".asJson,
            "confidence".asJson,
            "relation".asJson
          ),
          "properties" -> JsonObject(
            "entityType" -> JsonObject(
              "type" -> "string".asJson,
              "enum" -> Json.arr("task".asJson, "decision".asJson, "project".asJson, "preference".asJson)
            ).asJson,
            "entityId" -> JsonObject("type" -> "string".asJson).asJson,
            "aspect" -> JsonObject(
              "type" -> "string".asJson,
              "description" -> "Optional aspect key, default 'general'.".asJson
            ).asJson,
            "claim" -> JsonObject("type" -> "string".asJson).asJson,
            "sourceMsgId" -> JsonObject("type" -> "string".asJson).asJson,
            "confidence" -> JsonObject(
              "type" -> "number".asJson,
              "minimum" -> 0.0.asJson,
              "maximum" -> 1.0.asJson
            ).asJson,
            "staleAfterDays" -> JsonObject(
              "type" -> "integer".asJson,
              "minimum" -> 1.asJson,
              "maximum" -> 3650.asJson
            ).asJson,
            "relation" -> JsonObject(
              "type" -> "string".asJson,
              "enum" -> Json.arr("new".asJson, "confirms".asJson, "supersedes".asJson, "refines".asJson)
            ).asJson,
            "targetFactId" -> JsonObject("type" -> "integer".asJson).asJson,
            "status" -> JsonObject(
              "type" -> "string".asJson,
              "enum" -> Json.arr("active".asJson, "superseded".asJson)
            ).asJson,
            "secretRef" -> JsonObject("type" -> "string".asJson).asJson
          ).asJson
        ).asJson
      ).asJson,
      "evolutionEvents" -> JsonObject(
        "type" -> "array".asJson,
        "items" -> JsonObject(
          "type" -> "object".asJson,
          "additionalProperties" -> false.asJson,
          "required" -> Json.arr("targetId".asJson, "eventType".asJson, "summary".asJson, "sourceMsgId".asJson),
          "properties" -> JsonObject(
            "targetId" -> JsonObject("type" -> "string".asJson).asJson,
            "eventType" -> JsonObject(
              "type" -> "string".asJson,
              "enum" -> Json.arr("phase_change".asJson, "decision_made".asJson, "blocker_cleared".asJson)
            ).asJson,
            "summary" -> JsonObject("type" -> "string".asJson).asJson,
            "sourceMsgId" -> JsonObject("type" -> "string".asJson).asJson
          ).asJson
        ).asJson
      ).asJson,
      "unlinkedMentions" -> JsonObject(
        "type" -> "array".asJson,
        "items" -> JsonObject(
          "type" -> "object".asJson,
          "additionalProperties" -> false.asJson,
          "required" -> Json.arr("mentionText".asJson, "sourceMsgId".asJson, "reason".asJson),
          "properties" -> JsonObject(
            "mentionText" -> JsonObject("type" -> "string".asJson).asJson,
            "sourceMsgId" -> JsonObject("type" -> "string".asJson).asJson,
            "reason" -> JsonObject("type" -> "string".asJson).asJson
          ).asJson
        ).asJson
      ).asJson,
      "proposedCases" -> JsonObject(
        "type" -> "array".asJson,
        "items" -> JsonObject(
          "type" -> "object".asJson,
          "additionalProperties" -> false.asJson,
          "required" -> Json.arr("trigger".asJson, "source".asJson, "reason".asJson),
          "properties" -> JsonObject(
            "trigger" -> JsonObject("type" -> "string".asJson).asJson,
            "source" -> JsonObject("type" -> "string".asJson).asJson,
            "reason" -> JsonObject("type" -> "string".asJson).asJson
          ).asJson
        ).asJson
      ).asJson
    ).asJson
  )

  def defaultStaleDays(f: Family): Int =
    f match
      case Family.Task => 7
      case Family.Decision => 90
      case Family.Project => 90
      case Family.Preference => 180

  private final case class ParsedFact(
    family: Family,
    entityId: String,
    aspect: String,
    claim: String,
    sourceMsgId: String,
    confidence: Double,
    staleAfterDays: Int,
    relation: Relation,
    targetFactId: Option[Long],
    secretRef: Option[String]
  )

  private final case class ParsedEvent(targetId: String, eventType: EventType, summary: String, sourceMsgId: String)
  private final case class ParsedUnlinked(mentionText: String, sourceMsgId: String, reason: String)
  private final case class ParsedProposed(trigger: String, source: String, reason: String)

  private final case class ParsedPayload(
    facts: List[ParsedFact],
    events: List[ParsedEvent],
    unlinked: List[ParsedUnlinked],
    proposed: List[ParsedProposed]
  )

  /**
   * 对小 LLM 提交的 `JsonObject` 执行 §2.4 六道确定性关卡校验。
   *   - Gate ① 失败返回 `Left(SchemaFailure)`（整批拒收）；
   *   - Gate ②-⑥ 单条失败则拒收或降级为 `unlinked`，并把拒绝明细放进 `ValidationResult.rejected`。
   */
  def validate(
    input: JsonObject,
    envelopes: List[MessageEnvelope],
    reinjectedFactIds: Set[Long],
    reinjectedFactClaims: Map[Long, String] = Map.empty,
    taskExists: String => Boolean = _ => true,
    minConfidence: Double = DefaultMinConfidence
  ): Either[SchemaFailure, ValidationResult] =
    parseGate1(input).map { parsed =>
      val envelopesById = envelopes.map(e => e.sourceMsgId -> e).toMap
      val maxWindowTs = if envelopes.isEmpty then 0L else envelopes.map(_.ts).max
      val rejected = scala.collection.mutable.ListBuffer.empty[RejectedItem]
      val acceptedFacts = scala.collection.mutable.ListBuffer.empty[CommitFact]
      val acceptedEvents = scala.collection.mutable.ListBuffer.empty[EvolutionEventEntry]
      val acceptedUnlinked = scala.collection.mutable.ListBuffer.empty[UnlinkedMentionEntry]
      val acceptedProposed = scala.collection.mutable.ListBuffer.empty[ProposedCaseEntry]

      val mentionTexts = parsed.unlinked.map(_.mentionText.trim).filter(_.nonEmpty).toSet
      val seenBatchKeys = scala.collection.mutable.Map.empty[String, String]

      // 1. 校验 unlinkedMentions（先校验以便后续 claim 去重对比）
      parsed.unlinked.zipWithIndex.foreach { (u, idx) =>
        envelopesById.get(u.sourceMsgId) match
          case None =>
            rejected += RejectedItem(
              "anchor",
              s"unlinked[$idx]",
              s"sourceMsgId '${u.sourceMsgId}' not in current window"
            )
          case Some(env) =>
            if env.ts <= 0L || env.ts > maxWindowTs then
              rejected += RejectedItem("time", s"unlinked[$idx]", s"ts ${env.ts} out of window bounds")
            else if Redaction.containsCredential(u.mentionText) || Redaction.containsCredential(u.reason) then
              rejected += RejectedItem(
                "redaction",
                s"unlinked[$idx]",
                "credential pattern detected in unlinked mention"
              )
            else if u.mentionText.trim.isEmpty || u.reason.trim.isEmpty then
              rejected += RejectedItem("consistency", s"unlinked[$idx]", "mentionText and reason must be non-empty")
            else
              acceptedUnlinked += UnlinkedMentionEntry(
                mentionText = u.mentionText.trim,
                ts = env.ts,
                sourceMsgId = env.sourceMsgId,
                reason = u.reason.trim,
                sessionId = env.sessionId
              )
      }

      // 2. 校验 facts（Gate ②③④⑤⑥）
      parsed.facts.zipWithIndex.foreach { (f, idx) =>
        val label = s"facts[$idx]"
        envelopesById.get(f.sourceMsgId) match
          case None =>
            rejected += RejectedItem("anchor", label, s"sourceMsgId '${f.sourceMsgId}' not in current window")
          case Some(env) =>
            if env.ts <= 0L || env.ts > maxWindowTs then
              rejected += RejectedItem("time", label, s"ts ${env.ts} out of window bounds")
            else if Redaction.containsCredential(f.claim) || f.secretRef.exists(Redaction.containsCredential) then
              rejected += RejectedItem("redaction", label, "credential pattern detected in fact")
            else if f.relation != Relation.Confirms && f.claim.trim.isEmpty then
              rejected += RejectedItem("consistency", label, "claim must be non-empty")
            else if f.relation != Relation.Confirms && mentionTexts.contains(f.claim.trim) then
              rejected += RejectedItem("consistency", label, "claim merely repeats unlinked mentionText")
            else if f.entityId.contains(':') || f.entityId.contains('\n') || f.aspect.contains(':') || f.aspect
                .contains('\n')
            then rejected += RejectedItem("consistency", label, "entityId/aspect must not contain ':' or newline")
            else if f.relation != Relation.New && !f.targetFactId.exists(reinjectedFactIds.contains) then
              rejected += RejectedItem(
                "anchor",
                label,
                s"targetFactId ${f.targetFactId} not in reinjected MemoryLookup set"
              )
            else if f.relation == Relation.Confirms && f.targetFactId
                .flatMap(reinjectedFactClaims.get)
                .exists(old => f.claim.trim.nonEmpty && f.claim.trim != old.trim)
            then
              rejected += RejectedItem("consistency", label, "confirms relation must not introduce new claim content")
            else if f.family == Family.Task && !taskExists(f.entityId) then
              // §2.4 锚点关：绑不上任务者转 unlinked 队列
              acceptedUnlinked += UnlinkedMentionEntry(
                mentionText = if f.claim.trim.nonEmpty then f.claim.trim else f.entityId,
                ts = env.ts,
                sourceMsgId = env.sourceMsgId,
                reason = s"task_not_found:${f.entityId}",
                sessionId = env.sessionId
              )
              rejected += RejectedItem(
                "anchor",
                label,
                s"task '${f.entityId}' not found in ledger; demoted to unlinked"
              )
            else if f.confidence < minConfidence then
              // §2.4 置信关：低置信度转 unlinked
              acceptedUnlinked += UnlinkedMentionEntry(
                mentionText = if f.claim.trim.nonEmpty then f.claim.trim else f"${f.family.wire}:${f.entityId}",
                ts = env.ts,
                sourceMsgId = env.sourceMsgId,
                reason = f"low_confidence:${f.confidence}",
                sessionId = env.sessionId
              )
              rejected += RejectedItem(
                "confidence",
                label,
                s"confidence ${f.confidence} < $minConfidence; demoted to unlinked"
              )
            else
              val logicalKey = s"${f.family.wire}:${f.entityId}:${f.aspect}"
              val effectiveClaim =
                if f.relation == Relation.Confirms && f.claim.trim.isEmpty then
                  f.targetFactId.flatMap(reinjectedFactClaims.get).getOrElse("confirmed")
                else f.claim.trim
              seenBatchKeys.get(logicalKey) match
                case Some(prevClaim) if prevClaim != effectiveClaim =>
                  rejected += RejectedItem("consistency", label, s"conflicting claim for $logicalKey in same batch")
                case _ =>
                  seenBatchKeys.put(logicalKey, effectiveClaim)
                  acceptedFacts += CommitFact(
                    entry = Entry(
                      family = f.family,
                      entityId = f.entityId,
                      aspect = f.aspect,
                      claim = effectiveClaim,
                      observedAt = env.ts,
                      sourceMsgId = env.sourceMsgId,
                      confidence = f.confidence,
                      staleAfterDays = f.staleAfterDays,
                      sessionId = env.sessionId,
                      secretRef = f.secretRef
                    ),
                    relation = f.relation,
                    targetFactId = f.targetFactId
                  )
      }

      // 3. 校验 evolutionEvents
      parsed.events.zipWithIndex.foreach { (ev, idx) =>
        val label = s"evolutionEvents[$idx]"
        envelopesById.get(ev.sourceMsgId) match
          case None =>
            rejected += RejectedItem("anchor", label, s"sourceMsgId '${ev.sourceMsgId}' not in current window")
          case Some(env) =>
            if env.ts <= 0L || env.ts > maxWindowTs then
              rejected += RejectedItem("time", label, s"ts ${env.ts} out of window bounds")
            else if Redaction.containsCredential(ev.summary) then
              rejected += RejectedItem("redaction", label, "credential pattern detected in evolutionEvent")
            else if ev.targetId.trim.isEmpty || ev.summary.trim.isEmpty then
              rejected += RejectedItem("consistency", label, "targetId and summary must be non-empty")
            else
              acceptedEvents += EvolutionEventEntry(
                targetId = ev.targetId.trim,
                eventType = ev.eventType,
                summary = ev.summary.trim,
                ts = env.ts,
                sourceMsgId = env.sourceMsgId,
                sessionId = env.sessionId
              )
      }

      // 4. 校验 proposedCases（禁止污染 Soul.md / User.md，且必须通过 MemoryDirectWriteGuard.validateIndex）
      parsed.proposed.zipWithIndex.foreach { (p, idx) =>
        val label = s"proposedCases[$idx]"
        val combined = s"${p.trigger} ${p.source} ${p.reason}".toLowerCase
        if Redaction.containsCredential(p.trigger) || Redaction.containsCredential(p.source) || Redaction
            .containsCredential(p.reason)
        then rejected += RejectedItem("redaction", label, "credential pattern detected in proposedCase")
        else if combined.contains("soul.md") || combined.contains("user.md") then
          rejected += RejectedItem("guard", label, "proposedCase must not target Soul.md or User.md")
        else
          val line = s"- ${p.trigger.trim} → ${p.source.trim}"
          MemoryDirectWriteGuard.validateIndex(line) match
            case Left(err) =>
              rejected += RejectedItem("consistency", label, s"proposedCase failed case syntax guard: $err")
            case Right(_) =>
              acceptedProposed += ProposedCaseEntry(p.trigger.trim, p.source.trim, p.reason.trim)
      }

      val maxEnvTs = envelopes.map(_.ts).maxOption
      val lastMid = envelopes.lastOption.map(_.sourceMsgId)
      ValidationResult(
        batch = CommitBatch(
          facts = acceptedFacts.toList,
          evolutionEvents = acceptedEvents.toList,
          unlinkedMentions = acceptedUnlinked.toList,
          proposedCases = acceptedProposed.toList,
          lastExtractedTs = maxEnvTs,
          lastMsgId = lastMid
        ),
        rejected = rejected.toList
      )
    }

  private def parseGate1(input: JsonObject): Either[SchemaFailure, ParsedPayload] =
    val errors = scala.collection.mutable.ListBuffer.empty[String]
    val keys = input.keys.toSet
    val unknownTop = keys -- AllowedTopKeys
    if unknownTop.nonEmpty then errors += s"unknown top-level keys: ${unknownTop.mkString(", ")}"
    AllowedTopKeys.diff(keys).foreach(k => errors += s"missing required top-level key: $k")

    def readArray(name: String): List[Json] =
      input(name) match
        case Some(j) =>
          j.asArray match
            case Some(arr) => arr.toList
            case None =>
              errors += s"$name must be an array"
              Nil
        case None => Nil

    val facts = readArray("facts").zipWithIndex.flatMap { (j, idx) =>
      j.asObject match
        case None =>
          errors += s"facts[$idx] must be an object"
          None
        case Some(obj) =>
          val ok = obj.keys.toSet
          val extra = ok -- AllowedFactKeys
          if extra.nonEmpty then errors += s"facts[$idx] unknown keys: ${extra.mkString(", ")}"
          RequiredFactKeys.diff(ok).foreach(k => errors += s"facts[$idx] missing required key: $k")

          val famOpt = obj("entityType").flatMap(_.asString).flatMap(Family.parse)
          if famOpt.isEmpty then errors += s"facts[$idx].entityType must be one of task|decision|project|preference"
          val eidOpt = obj("entityId").flatMap(_.asString).map(_.trim).filter(_.nonEmpty)
          if eidOpt.isEmpty then errors += s"facts[$idx].entityId must be a non-empty string"
          val aspect = obj("aspect").flatMap(_.asString).map(_.trim).filter(_.nonEmpty).getOrElse("general")
          val claimOpt = obj("claim").flatMap(_.asString)
          if claimOpt.isEmpty then errors += s"facts[$idx].claim must be a string"
          val msgIdOpt = obj("sourceMsgId").flatMap(_.asString).map(_.trim).filter(_.nonEmpty)
          if msgIdOpt.isEmpty then errors += s"facts[$idx].sourceMsgId must be a non-empty string"
          val confOpt =
            obj("confidence").flatMap(_.asNumber).map(_.toDouble).filter(d => !d.isNaN && d >= 0.0 && d <= 1.0)
          if confOpt.isEmpty then errors += s"facts[$idx].confidence must be a number in [0,1]"
          val relOpt = obj("relation").flatMap(_.asString).flatMap(Relation.parse)
          if relOpt.isEmpty then errors += s"facts[$idx].relation must be one of new|confirms|supersedes|refines"

          val staleOpt = obj("staleAfterDays") match
            case None => Some(famOpt.map(defaultStaleDays).getOrElse(7))
            case Some(v) if v.isNull => Some(famOpt.map(defaultStaleDays).getOrElse(7))
            case Some(v) =>
              val n = v.asNumber.flatMap(_.toInt).filter(x => x >= 1 && x <= 3650)
              if n.isEmpty then errors += s"facts[$idx].staleAfterDays must be integer in [1,3650]"
              n

          val targetIdOpt = obj("targetFactId") match
            case None => None
            case Some(v) if v.isNull => None
            case Some(v) =>
              val n = v.asNumber.flatMap(_.toLong)
              if n.isEmpty then errors += s"facts[$idx].targetFactId must be an integer"
              n

          val statusValid =
            obj("status").forall(v => v.isNull || v.asString.exists(s => s == "active" || s == "superseded"))
          if !statusValid then errors += s"facts[$idx].status must be active|superseded"
          val secretRef = obj("secretRef").flatMap(_.asString).map(_.trim).filter(_.nonEmpty)

          for
            fam <- famOpt
            eid <- eidOpt
            claim <- claimOpt
            mid <- msgIdOpt
            conf <- confOpt
            stale <- staleOpt
            rel <- relOpt
          yield ParsedFact(fam, eid, aspect, claim, mid, conf, stale, rel, targetIdOpt, secretRef)
    }

    val events = readArray("evolutionEvents").zipWithIndex.flatMap { (j, idx) =>
      j.asObject match
        case None =>
          errors += s"evolutionEvents[$idx] must be an object"
          None
        case Some(obj) =>
          val ok = obj.keys.toSet
          val extra = ok -- AllowedEventKeys
          if extra.nonEmpty then errors += s"evolutionEvents[$idx] unknown keys: ${extra.mkString(", ")}"
          RequiredEventKeys.diff(ok).foreach(k => errors += s"evolutionEvents[$idx] missing required key: $k")

          val tidOpt = obj("targetId").flatMap(_.asString).map(_.trim).filter(_.nonEmpty)
          if tidOpt.isEmpty then errors += s"evolutionEvents[$idx].targetId must be a non-empty string"
          val etOpt = obj("eventType").flatMap(_.asString).flatMap(EventType.parse)
          if etOpt.isEmpty then
            errors += s"evolutionEvents[$idx].eventType must be phase_change|decision_made|blocker_cleared"
          val sumOpt = obj("summary").flatMap(_.asString)
          if sumOpt.isEmpty then errors += s"evolutionEvents[$idx].summary must be a string"
          val midOpt = obj("sourceMsgId").flatMap(_.asString).map(_.trim).filter(_.nonEmpty)
          if midOpt.isEmpty then errors += s"evolutionEvents[$idx].sourceMsgId must be a non-empty string"

          for
            tid <- tidOpt
            et <- etOpt
            sum <- sumOpt
            mid <- midOpt
          yield ParsedEvent(tid, et, sum, mid)
    }

    val unlinked = readArray("unlinkedMentions").zipWithIndex.flatMap { (j, idx) =>
      j.asObject match
        case None =>
          errors += s"unlinkedMentions[$idx] must be an object"
          None
        case Some(obj) =>
          val ok = obj.keys.toSet
          val extra = ok -- AllowedUnlinkedKeys
          if extra.nonEmpty then errors += s"unlinkedMentions[$idx] unknown keys: ${extra.mkString(", ")}"
          RequiredUnlinkedKeys.diff(ok).foreach(k => errors += s"unlinkedMentions[$idx] missing required key: $k")

          val mtOpt = obj("mentionText").flatMap(_.asString)
          if mtOpt.isEmpty then errors += s"unlinkedMentions[$idx].mentionText must be a string"
          val midOpt = obj("sourceMsgId").flatMap(_.asString).map(_.trim).filter(_.nonEmpty)
          if midOpt.isEmpty then errors += s"unlinkedMentions[$idx].sourceMsgId must be a non-empty string"
          val reasonOpt = obj("reason").flatMap(_.asString)
          if reasonOpt.isEmpty then errors += s"unlinkedMentions[$idx].reason must be a string"

          for
            mt <- mtOpt
            mid <- midOpt
            r <- reasonOpt
          yield ParsedUnlinked(mt, mid, r)
    }

    val proposed = readArray("proposedCases").zipWithIndex.flatMap { (j, idx) =>
      j.asObject match
        case None =>
          errors += s"proposedCases[$idx] must be an object"
          None
        case Some(obj) =>
          val ok = obj.keys.toSet
          val extra = ok -- AllowedProposedKeys
          if extra.nonEmpty then errors += s"proposedCases[$idx] unknown keys: ${extra.mkString(", ")}"
          RequiredProposedKeys.diff(ok).foreach(k => errors += s"proposedCases[$idx] missing required key: $k")

          val trigOpt = obj("trigger").flatMap(_.asString).map(_.trim).filter(_.nonEmpty)
          if trigOpt.isEmpty then errors += s"proposedCases[$idx].trigger must be a non-empty string"
          val srcOpt = obj("source").flatMap(_.asString).map(_.trim).filter(_.nonEmpty)
          if srcOpt.isEmpty then errors += s"proposedCases[$idx].source must be a non-empty string"
          val rOpt = obj("reason").flatMap(_.asString).map(_.trim).filter(_.nonEmpty)
          if rOpt.isEmpty then errors += s"proposedCases[$idx].reason must be a non-empty string"

          for
            tr <- trigOpt
            sr <- srcOpt
            r <- rOpt
          yield ParsedProposed(tr, sr, r)
    }

    if errors.nonEmpty then Left(SchemaFailure(errors.toList))
    else Right(ParsedPayload(facts, events, unlinked, proposed))

  /** fail-closed 失败留痕：写入 `<dataRoot>/structured-memory/extraction-failures.jsonl`。 */
  def recordFailure(
    dataRoot: os.Path,
    windowKey: String,
    sessionId: Option[String],
    stage: String,
    errors: List[String],
    rawPayload: Option[String] = None
  ): Unit =
    val dir = StructuredMemoryStore.dirOf(dataRoot)
    os.makeDir.all(dir)
    val logFile = (dir / "extraction-failures.jsonl").toNIO
    val line = JsonObject(
      "ts" -> System.currentTimeMillis().asJson,
      "windowKey" -> windowKey.asJson,
      "sessionId" -> sessionId.asJson,
      "stage" -> stage.asJson,
      "errors" -> errors.asJson,
      "rawPayload" -> rawPayload.map(Redaction.mask).asJson
    ).asJson.noSpaces + "\n"
    Files.write(
      logFile,
      line.getBytes(StandardCharsets.UTF_8),
      StandardOpenOption.CREATE,
      StandardOpenOption.APPEND
    )

end MemoryOutputValidator
