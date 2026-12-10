package nebflow.core.memory

import cats.effect.unsafe.implicits.global
import io.circe.{Json, JsonObject}
import io.circe.parser.parse
import io.circe.syntax.*
import munit.FunSuite
import nebflow.core.memory.StructuredMemoryStore.*
import nebflow.core.memory.VisibleMessageFilter.MessageEnvelope
import nebflow.core.tools.{MemoryCommitTool, MemoryLookupTool, StructuredMemorySearchTool, ToolContext}
import nebflow.shared.{ContentBlock, Message, MessageRole}

class StructuredMemoryPhase2Spec extends FunSuite:

  private val T0 = 1796376900000L
  private var tmpRoot: os.Path = scala.compiletime.uninitialized

  override def beforeEach(context: BeforeEach): Unit =
    tmpRoot = os.temp.dir(prefix = "structured-mem-p2-")

  override def afterEach(context: AfterEach): Unit =
    if tmpRoot != null && os.exists(tmpRoot) then os.remove.all(tmpRoot)

  test("VisibleMessageFilter keeps user + <report> blocks, strips <system-reminder>, redacts credentials"):
    val msgs = List(
      Message(MessageRole.System, Left("system prompt"), timestamp = T0),
      Message(
        MessageRole.User,
        Left("<system-reminder>internal</system-reminder>\nPlease check task #3988 with sk-1234567890abcdefghijklmnop"),
        timestamp = T0 + 1000,
        messageId = Some("u-1")
      ),
      Message(
        MessageRole.User,
        Left("mail payload"),
        timestamp = T0 + 2000,
        source = Some("mail"),
        messageId = Some("u-mail")
      ),
      Message(
        MessageRole.Assistant,
        Right(
          List(
            ContentBlock.Thinking("hidden reasoning"),
            ContentBlock.ToolUse("t1", "Bash", JsonObject.empty),
            ContentBlock.Text(
              "draft noise outside report\n<report>Task #3988 phase moved to design-review.</report>\nmore draft"
            )
          )
        ),
        timestamp = T0 + 3000,
        messageId = Some("a-1")
      )
    )
    val envs = VisibleMessageFilter.filter(msgs, Some("sess-1"))
    assertEquals(envs.map(_.sourceMsgId), List("u-1", "a-1"))
    assert(!envs.head.text.contains("internal"))
    assert(!envs.head.text.contains("sk-1234567890abcdefghijklmnop"))
    assert(envs.head.text.contains("[REDACTED:key:"))
    assertEquals(envs(1).text, "Task #3988 phase moved to design-review.")
    assertEquals(envs(1).ts, T0 + 3000)

  test("MemoryOutputValidator enforces all 6 gates + Soul.md/User.md zero-pollution guard"):
    val envs = List(
      MessageEnvelope("u-1", Some("sess-1"), "user", T0 + 1000, "Update task 3988"),
      MessageEnvelope("a-1", Some("sess-1"), "assistant", T0 + 2000, "Confirmed design")
    )

    // Gate 1: unknown top-level key rejected
    val badSchema = JsonObject(
      "facts" -> Json.arr(),
      "evolutionEvents" -> Json.arr(),
      "unlinkedMentions" -> Json.arr(),
      "proposedCases" -> Json.arr(),
      "extra" -> "nope".asJson
    )
    assert(MemoryOutputValidator.validate(badSchema, envs, Set.empty).isLeft)

    // Gate 2, 4, 5, 6 + Soul.md guard
    val payload = JsonObject(
      "facts" -> Json.arr(
        // Valid decision fact
        JsonObject(
          "entityType" -> "decision".asJson,
          "entityId" -> "3988".asJson,
          "aspect" -> "storage".asJson,
          "claim" -> "Use structured-memory.db for Phase 2".asJson,
          "sourceMsgId" -> "a-1".asJson,
          "confidence" -> 0.95.asJson,
          "relation" -> "new".asJson
        ).asJson,
        // Unknown task -> demoted to unlinked (Gate 2)
        JsonObject(
          "entityType" -> "task".asJson,
          "entityId" -> "9999".asJson,
          "claim" -> "Unknown task 9999 progress".asJson,
          "sourceMsgId" -> "u-1".asJson,
          "confidence" -> 0.9.asJson,
          "relation" -> "new".asJson
        ).asJson,
        // Low confidence -> demoted to unlinked (Gate 5)
        JsonObject(
          "entityType" -> "project".asJson,
          "entityId" -> "stand".asJson,
          "claim" -> "Maybe refactor later".asJson,
          "sourceMsgId" -> "u-1".asJson,
          "confidence" -> 0.4.asJson,
          "relation" -> "new".asJson
        ).asJson,
        // Raw credential -> rejected (Gate 6)
        JsonObject(
          "entityType" -> "project".asJson,
          "entityId" -> "stand".asJson,
          "aspect" -> "token".asJson,
          "claim" -> "Token is sk-abcdefghijklmnopqrstuvwxyz1234".asJson,
          "sourceMsgId" -> "u-1".asJson,
          "confidence" -> 0.95.asJson,
          "relation" -> "new".asJson
        ).asJson,
        // Confirms with new claim -> rejected (Gate 4)
        JsonObject(
          "entityType" -> "decision".asJson,
          "entityId" -> "3988".asJson,
          "claim" -> "Different claim".asJson,
          "sourceMsgId" -> "a-1".asJson,
          "confidence" -> 0.9.asJson,
          "relation" -> "confirms".asJson,
          "targetFactId" -> 1L.asJson
        ).asJson
      ),
      "evolutionEvents" -> Json.arr(
        JsonObject(
          "targetId" -> "3988".asJson,
          "eventType" -> "decision_made".asJson,
          "summary" -> "Adopted dual-db separation".asJson,
          "sourceMsgId" -> "a-1".asJson
        ).asJson
      ),
      "unlinkedMentions" -> Json.arr(),
      "proposedCases" -> Json.arr(
        JsonObject(
          "trigger" -> "需要核对某任务的决策演化".asJson,
          "source" -> "StructuredMemorySearch 按 entityId 查".asJson,
          "reason" -> "补充结构化记忆路由".asJson
        ).asJson,
        JsonObject(
          "trigger" -> "更新 Soul.md 人设".asJson,
          "source" -> "写入 Soul.md".asJson,
          "reason" -> "should be blocked".asJson
        ).asJson
      )
    )

    val res = MemoryOutputValidator.validate(
      input = payload,
      envelopes = envs,
      reinjectedFactIds = Set(1L),
      reinjectedFactClaims = Map(1L -> "Old claim"),
      taskExists = _ == "3988"
    )
    val vr = res.fold(sf => fail(s"unexpected schema failure: ${sf.errors}"), identity)
    assertEquals(vr.batch.facts.size, 1)
    assertEquals(vr.batch.facts.head.entry.observedAt, T0 + 2000) // Gate 3 backfilled from envelope a-1
    assertEquals(vr.batch.evolutionEvents.size, 1)
    assertEquals(vr.batch.unlinkedMentions.size, 2) // task 9999 + low confidence
    assertEquals(vr.batch.proposedCases.size, 1) // Soul.md proposal blocked
    assert(vr.rejected.exists(_.gate == "redaction"))
    assert(vr.rejected.exists(_.gate == "guard"))
    assert(vr.rejected.exists(r => r.gate == "consistency" && r.detail.contains("confirms")))

  test("MemoryLookupTool + MemoryCommitTool + StructuredMemorySearchTool end-to-end with staleness"):
    val envs = List(MessageEnvelope("a-1", Some("sess-1"), "assistant", T0, "Design 3988 approved"))
    val wk1 = VisibleMessageFilter.computeWindowKey(Some("sess-1"), envs)
    val commit1 = JsonObject(
      "facts" -> Json.arr(
        JsonObject(
          "entityType" -> "task".asJson,
          "entityId" -> "3988".asJson,
          "aspect" -> "status".asJson,
          "claim" -> "Task 3988 phase 2 started".asJson,
          "sourceMsgId" -> "a-1".asJson,
          "confidence" -> 0.9.asJson,
          "staleAfterDays" -> 7.asJson,
          "relation" -> "new".asJson
        ).asJson
      ),
      "evolutionEvents" -> Json.arr(
        JsonObject(
          "targetId" -> "3988".asJson,
          "eventType" -> "phase_change".asJson,
          "summary" -> "Phase 1 -> Phase 2".asJson,
          "sourceMsgId" -> "a-1".asJson
        ).asJson
      ),
      "unlinkedMentions" -> Json.arr(),
      "proposedCases" -> Json.arr()
    )

    val r1 = MemoryCommitTool.execute(tmpRoot, wk1, Some("sess-1"), commit1, envs, Set.empty, taskExists = _ == "3988")
    assert(r1.isRight)
    assertEquals(r1.toOption.get.report.insertedFacts, 1)

    // Non-root caller rejected by StructuredMemorySearchTool
    val nonRootCtx = ToolContext(
      projectRoot = tmpRoot.toString,
      depth = 1,
      agentDef = Some(nebflow.actor.AgentDef(name = "worker", description = "worker"))
    )
    val forbidden = StructuredMemorySearchTool.call(JsonObject("entityId" -> "3988".asJson), nonRootCtx).unsafeRunSync()
    assert(forbidden.isLeft)
    assert(forbidden.left.toOption.get.message.contains("STRUCTURED_MEMORY_SEARCH_FORBIDDEN"))

    // Fresh query (within 7 days)
    val freshOut = StructuredMemorySearchTool
      .executeSearch(
        tmpRoot,
        JsonObject("entityId" -> "3988".asJson, "includeEvents" -> true.asJson),
        nowMs = T0 + 2L * 86400000L
      )
      .toOption
      .get
    val freshJson = parse(freshOut).toOption.get.hcursor
    assertEquals(freshJson.get[Int]("count").toOption, Some(1))
    assertEquals(freshJson.get[Boolean]("staleOnly").toOption, Some(false))
    assertEquals(freshJson.downField("evolutionEvents").values.map(_.size), Some(1))

    // Stale query (> 7 days) -> still returns stale hit with stale=true
    val staleOut = StructuredMemorySearchTool
      .executeSearch(
        tmpRoot,
        JsonObject("entityId" -> "3988".asJson),
        nowMs = T0 + 10L * 86400000L
      )
      .toOption
      .get
    val staleJson = parse(staleOut).toOption.get.hcursor
    assertEquals(staleJson.get[Boolean]("staleOnly").toOption, Some(true))
    assertEquals(staleJson.downField("hits").downArray.get[Boolean]("stale").toOption, Some(true))

    // MemoryLookup -> Supersedes
    val lookupOut = MemoryLookupTool
      .execute(
        tmpRoot,
        JsonObject("taskIds" -> Json.arr("3988".asJson)),
        ledgerLookup = id => Some(MemoryLookupTool.TaskSnapshot(id, "Memory Phase 2", Some("impl"), None, None)),
        nowMs = T0 + 1000L
      )
      .toOption
      .get
    assertEquals(lookupOut.reinjectedFactIds.size, 1)
    val oldId = lookupOut.reinjectedFactIds.head

    val envs2 = List(MessageEnvelope("a-2", Some("sess-1"), "assistant", T0 + 5000L, "Task 3988 phase 2 completed"))
    val wk2 = VisibleMessageFilter.computeWindowKey(Some("sess-1"), envs2)
    val commit2 = JsonObject(
      "facts" -> Json.arr(
        JsonObject(
          "entityType" -> "task".asJson,
          "entityId" -> "3988".asJson,
          "aspect" -> "status".asJson,
          "claim" -> "Task 3988 phase 2 completed".asJson,
          "sourceMsgId" -> "a-2".asJson,
          "confidence" -> 0.98.asJson,
          "relation" -> "supersedes".asJson,
          "targetFactId" -> oldId.asJson
        ).asJson
      ),
      "evolutionEvents" -> Json.arr(),
      "unlinkedMentions" -> Json.arr(),
      "proposedCases" -> Json.arr()
    )
    val r2 = MemoryCommitTool.execute(
      tmpRoot,
      wk2,
      Some("sess-1"),
      commit2,
      envs2,
      lookupOut.reinjectedFactIds,
      lookupOut.reinjectedFactClaims,
      taskExists = _ == "3988"
    )
    assertEquals(r2.toOption.get.report.supersededFacts, 1)
    assertEquals(r2.toOption.get.report.insertedFacts, 1)

    val versions = StructuredMemoryStore.versionsOf(tmpRoot, "task:3988:status")
    assertEquals(versions.size, 2)
    assertEquals(versions.head.status, "active")
    assertEquals(versions(1).status, "superseded")

end StructuredMemoryPhase2Spec
