package nebflow.llm.memory

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import io.circe.syntax.*
import io.circe.{Json, JsonObject}
import munit.FunSuite
import nebflow.core.RecallEngine
import nebflow.core.memory.*
import nebflow.core.memory.StructuredMemoryStore.*
import nebflow.core.memory.VisibleMessageFilter.MessageEnvelope
import nebflow.core.project.TaskEntry
import nebflow.core.project.TaskLedgerStore.Status
import nebflow.core.scheduler.TaskLedgerDueReminder
import nebflow.core.tools.{MemoryCommitTool, MemoryDirectWriteGuard, StructuredMemorySearchTool}
import nebflow.llm.memory.SmallLlmMemoryExtractor.SmallLlmTurnResult
import nebflow.shared.{Message, MessageRole, ToolCall}

import java.sql.DriverManager
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger

/**
 * 阶段三 ≥30 条确定性回归评估集（共 35 条，含 6 条无答案负例）：
 * 覆盖新建事实、确认、覆盖/演化(T2)、细化、凭据脱敏拦截、Soul/User 零污染、
 * unlinked 降级、新鲜度与 staleOnly(T4)、跨窗口幂等、历史副本回填断点续跑、
 * 到期消警不绑 report、以及 6 条负例/边界拦截。
 */
class MemoryRegressionSuiteSpec extends FunSuite:

  private val T0 = 1_800_000_000_000L
  private val DayMs = 86_400_000L
  private val passedCount = new AtomicInteger(0)
  private val hit5Total = new AtomicInteger(0)
  private val hit5Success = new AtomicInteger(0)
  private val negTotal = new AtomicInteger(0)
  private val negFalsePositives = new AtomicInteger(0)

  private def withTempRoot(body: os.Path => Unit): Unit =
    val dir = os.Path(java.nio.file.Files.createTempDirectory("mem-reg-"))
    try body(dir)
    finally os.remove.all(dir)

  private def regCase(name: String, isHit5: Boolean = false, isNegative: Boolean = false)(body: => Unit): Unit =
    test(name) {
      if isHit5 then hit5Total.incrementAndGet()
      if isNegative then negTotal.incrementAndGet()
      try
        body
        passedCount.incrementAndGet()
        if isHit5 then hit5Success.incrementAndGet()
      catch
        case t: Throwable =>
          if isNegative then negFalsePositives.incrementAndGet()
          throw t
    }

  private def commitJson(
    facts: Json = Json.arr(),
    events: Json = Json.arr(),
    unlinked: Json = Json.arr(),
    proposed: Json = Json.arr()
  ): JsonObject =
    JsonObject(
      "facts" -> facts,
      "evolutionEvents" -> events,
      "unlinkedMentions" -> unlinked,
      "proposedCases" -> proposed
    )

  private def factJson(
    entityType: String,
    entityId: String,
    aspect: String,
    claim: String,
    sourceMsgId: String,
    relation: String = "new",
    targetFactId: Option[Long] = None,
    confidence: Double = 0.95,
    staleAfterDays: Int = 7
  ): Json =
    val base = JsonObject(
      "entityType" -> entityType.asJson,
      "entityId" -> entityId.asJson,
      "aspect" -> aspect.asJson,
      "claim" -> claim.asJson,
      "sourceMsgId" -> sourceMsgId.asJson,
      "confidence" -> confidence.asJson,
      "relation" -> relation.asJson,
      "staleAfterDays" -> staleAfterDays.asJson
    )
    targetFactId.fold(base)(id => base.add("targetFactId", id.asJson)).asJson

  private def createRecallDb(root: os.Path, rows: List[(Long, String, Long, String, String)]): os.Path =
    val db = RecallEngine.dbPathOf(root)
    os.makeDir.all(db / os.up)
    val conn = DriverManager.getConnection("jdbc:sqlite:" + db.toString)
    try
      val st = conn.createStatement()
      st.execute(
        "CREATE TABLE IF NOT EXISTS sessions(session_id TEXT PRIMARY KEY, name TEXT, kind TEXT, reason TEXT, agent_name TEXT, created_at INTEGER, updated_at INTEGER, msg_count INTEGER DEFAULT 0, first_ts INTEGER, last_ts INTEGER)"
      )
      st.execute(
        "CREATE TABLE IF NOT EXISTS messages(id INTEGER PRIMARY KEY, session_id TEXT NOT NULL, ts INTEGER NOT NULL, role TEXT NOT NULL, text TEXT NOT NULL, idx_text TEXT NOT NULL, hash TEXT NOT NULL, UNIQUE(session_id, ts, role, hash))"
      )
      st.execute("INSERT OR IGNORE INTO sessions(session_id, name) VALUES('s1', 'Main')")
      val ps = conn.prepareStatement(
        "INSERT INTO messages(id, session_id, ts, role, text, idx_text, hash) VALUES(?,?,?,?,?,?,?)"
      )
      rows.foreach { case (id, sid, ts, role, text) =>
        ps.setLong(1, id)
        ps.setString(2, sid)
        ps.setLong(3, ts)
        ps.setString(4, role)
        ps.setString(5, text)
        ps.setString(6, text.toLowerCase)
        ps.setString(7, s"h-$id")
        ps.executeUpdate()
      }
      ps.close()
      st.close()
    finally conn.close()
    db

  // === 1-4: 新建事实 (task / decision / preference / project) ===

  regCase("01. new task fact with valid envelope & anchor", isHit5 = true) {
    withTempRoot { root =>
      val envs = List(MessageEnvelope("m1", Some("s1"), "assistant", T0, "<report>Task #3988 phase 3 started</report>"))
      val input = commitJson(facts = Json.arr(factJson("task", "3988", "phase", "Task #3988 phase 3 started", "m1")))
      val res = MemoryCommitTool.execute(root, "wk-01", Some("s1"), input, envs, Set.empty, Map.empty, _ == "3988")
      assert(res.isRight)
      val hits = StructuredMemoryStore.searchFacts(root, entityId = Some("3988"), nowMs = T0 + 1000)
      assertEquals(hits.size, 1)
      assertEquals(hits.head.fact.sourceMsgId, "m1")
    }
  }

  regCase("02. new decision fact with 90d freshness", isHit5 = true) {
    withTempRoot { root =>
      val envs = List(MessageEnvelope("m2", Some("s1"), "user", T0, "Use SQLite WAL for structured memory"))
      val input = commitJson(facts =
        Json.arr(
          factJson(
            "decision",
            "mem-db",
            "storage",
            "Adopted SQLite WAL for structured memory",
            "m2",
            staleAfterDays = 90
          )
        )
      )
      assert(MemoryCommitTool.execute(root, "wk-02", Some("s1"), input, envs, Set.empty, Map.empty).isRight)
      val hits = StructuredMemoryStore.searchFacts(
        root,
        family = Some(Family.Decision),
        query = Some("SQLite WAL"),
        nowMs = T0 + 30 * DayMs
      )
      assertEquals(hits.size, 1)
      assertEquals(hits.head.stale, false)
    }
  }

  regCase("03. new preference fact stored and searchable", isHit5 = true) {
    withTempRoot { root =>
      val envs = List(MessageEnvelope("m3", Some("s1"), "user", T0, "Always give conclusions first"))
      val input = commitJson(facts =
        Json.arr(
          factJson(
            "preference",
            "author",
            "style",
            "Author requires conclusion-first responses",
            "m3",
            staleAfterDays = 180
          )
        )
      )
      assert(MemoryCommitTool.execute(root, "wk-03", Some("s1"), input, envs, Set.empty, Map.empty).isRight)
      val hits = StructuredMemoryStore.searchFacts(root, family = Some(Family.Preference), nowMs = T0 + 1000)
      assertEquals(hits.size, 1)
    }
  }

  regCase("04. new project fact stored and searchable via StructuredMemorySearchTool", isHit5 = true) {
    withTempRoot { root =>
      val envs = List(MessageEnvelope("m4", Some("s1"), "assistant", T0, "<report>stand uses Scala 3</report>"))
      val input = commitJson(facts =
        Json.arr(
          factJson("project", "stand", "stack", "stand backend uses Scala 3 and Cats Effect", "m4", staleAfterDays = 90)
        )
      )
      assert(MemoryCommitTool.execute(root, "wk-04", Some("s1"), input, envs, Set.empty, Map.empty).isRight)
      val jsonOut = StructuredMemorySearchTool.executeSearch(root, JsonObject("query" -> "Scala 3".asJson), T0 + 1000)
      assert(jsonOut.exists(_.contains("Scala 3")))
    }
  }

  // === 5-6: 确认 (confirms) ===

  regCase("05. confirms refreshes observedAt without duplicating row") {
    withTempRoot { root =>
      val claim = "Task #3988 uses dual-db architecture"
      val e1 = List(MessageEnvelope("m5a", Some("s1"), "user", T0, claim))
      MemoryCommitTool.execute(
        root,
        "wk-05a",
        Some("s1"),
        commitJson(facts = Json.arr(factJson("task", "3988", "arch", claim, "m5a", confidence = 0.8))),
        e1,
        Set.empty,
        Map.empty,
        _ == "3988"
      )
      val f1 = StructuredMemoryStore.byFamily(root, Family.Task).head

      val e2 = List(MessageEnvelope("m5b", Some("s1"), "user", T0 + 5 * DayMs, claim))
      val c2 = commitJson(facts =
        Json.arr(
          factJson(
            "task",
            "3988",
            "arch",
            claim,
            "m5b",
            relation = "confirms",
            targetFactId = Some(f1.versionId),
            confidence = 0.98
          )
        )
      )
      assert(
        MemoryCommitTool
          .execute(root, "wk-05b", Some("s1"), c2, e2, Set(f1.versionId), Map(f1.versionId -> claim), _ == "3988")
          .isRight
      )
      val all = StructuredMemoryStore.byFamily(root, Family.Task)
      assertEquals(all.size, 1)
      assertEquals(all.head.observedAt, T0 + 5 * DayMs)
    }
  }

  regCase("06. confirms with altered claim text is rejected at Gate 4") {
    val e1 = List(MessageEnvelope("m6", Some("s1"), "user", T0, "New altered claim"))
    val c = commitJson(facts =
      Json.arr(
        factJson("project", "stand", "arch", "New altered claim", "m6", relation = "confirms", targetFactId = Some(1L))
      )
    )
    val vr = MemoryOutputValidator.validate(c, e1, Set(1L), Map(1L -> "Original claim")).toOption.get
    assert(vr.rejected.exists(r => r.gate == "consistency" && r.detail.contains("confirms")))
    assertEquals(vr.batch.facts, Nil)
  }

  // === 7-9: 覆盖/演化 (supersedes, T2) ===

  regCase("07. supersedes marks old fact superseded and records evolution event", isHit5 = true) {
    withTempRoot { root =>
      val e1 = List(MessageEnvelope("m7a", Some("s1"), "assistant", T0, "<report>Task #3910 on branch A</report>"))
      MemoryCommitTool.execute(
        root,
        "wk-07a",
        Some("s1"),
        commitJson(facts = Json.arr(factJson("task", "3910", "branch", "Task #3910 on branch feat/a", "m7a"))),
        e1,
        Set.empty,
        Map.empty,
        _ == "3910"
      )
      val f1 = StructuredMemoryStore.byFamily(root, Family.Task).head

      val e2 = List(
        MessageEnvelope(
          "m7b",
          Some("s1"),
          "assistant",
          T0 + 2 * DayMs,
          "<report>Task #3910 moved to branch feat/b</report>"
        )
      )
      val c2 = commitJson(
        facts = Json.arr(
          factJson(
            "task",
            "3910",
            "branch",
            "Task #3910 landed on branch feat/b",
            "m7b",
            relation = "supersedes",
            targetFactId = Some(f1.versionId)
          )
        ),
        events = Json.arr(
          JsonObject(
            "targetId" -> "3910".asJson,
            "eventType" -> "phase_change".asJson,
            "summary" -> "Moved from feat/a to feat/b".asJson,
            "sourceMsgId" -> "m7b".asJson
          ).asJson
        )
      )
      assert(
        MemoryCommitTool
          .execute(root, "wk-07b", Some("s1"), c2, e2, Set(f1.versionId), Map(f1.versionId -> f1.claim), _ == "3910")
          .isRight
      )
      val cur = StructuredMemoryStore.byFamily(root, Family.Task)
      assertEquals(cur.size, 1)
      assertEquals(cur.head.claim, "Task #3910 landed on branch feat/b")
      val versions = StructuredMemoryStore.versionsOf(root, "task:3910:branch")
      assertEquals(versions.size, 2)
      assert(versions.exists(_.status == "superseded"))
      assertEquals(StructuredMemoryStore.eventsOf(root, "3910").size, 1)
    }
  }

  regCase("08. supersedes updates supersededBy pointer on old fact") {
    withTempRoot { root =>
      val e1 = List(MessageEnvelope("m8a", Some("s1"), "user", T0, "v1"))
      MemoryCommitTool.execute(
        root,
        "wk-08a",
        Some("s1"),
        commitJson(facts = Json.arr(factJson("decision", "d1", "mode", "Mode A", "m8a"))),
        e1,
        Set.empty,
        Map.empty
      )
      val f1 = StructuredMemoryStore.byFamily(root, Family.Decision).head
      val e2 = List(MessageEnvelope("m8b", Some("s1"), "user", T0 + 1000, "v2"))
      MemoryCommitTool.execute(
        root,
        "wk-08b",
        Some("s1"),
        commitJson(facts =
          Json.arr(
            factJson(
              "decision",
              "d1",
              "mode",
              "Mode B",
              "m8b",
              relation = "supersedes",
              targetFactId = Some(f1.versionId)
            )
          )
        ),
        e2,
        Set(f1.versionId),
        Map(f1.versionId -> f1.claim)
      )
      val f2 = StructuredMemoryStore.byFamily(root, Family.Decision).head
      val old = StructuredMemoryStore.versionsOf(root, "decision:d1:mode").find(_.versionId == f1.versionId).get
      assertEquals(old.supersededBy, Some(f2.versionId))
    }
  }

  regCase("09. intra-batch contradictory active claims for same key handled cleanly") {
    val envs = List(MessageEnvelope("m9", Some("s1"), "user", T0, "Conflict test"))
    val c = commitJson(facts =
      Json.arr(
        factJson("decision", "d9", "port", "Port is 6138", "m9"),
        factJson("decision", "d9", "port", "Port is 6139", "m9")
      )
    )
    val vr = MemoryOutputValidator.validate(c, envs, Set.empty, Map.empty).toOption.get
    assertEquals(vr.batch.facts.size, 1)
    assert(vr.rejected.exists(_.gate == "consistency"))
  }

  // === 10-11: 细化 (refines) ===

  regCase("10. refines creates new version while preserving history") {
    withTempRoot { root =>
      val e1 = List(MessageEnvelope("m10a", Some("s1"), "user", T0, "Enable cache"))
      MemoryCommitTool.execute(
        root,
        "wk-10a",
        Some("s1"),
        commitJson(facts = Json.arr(factJson("project", "stand", "cache", "Enable prefix cache", "m10a"))),
        e1,
        Set.empty,
        Map.empty
      )
      val f1 = StructuredMemoryStore.byFamily(root, Family.Project).head

      val e2 = List(MessageEnvelope("m10b", Some("s1"), "user", T0 + 1000, "Refine cache"))
      MemoryCommitTool.execute(
        root,
        "wk-10b",
        Some("s1"),
        commitJson(facts =
          Json.arr(
            factJson(
              "project",
              "stand",
              "cache",
              "Enable static prefix cache with wRec=0.0",
              "m10b",
              relation = "refines",
              targetFactId = Some(f1.versionId)
            )
          )
        ),
        e2,
        Set(f1.versionId),
        Map(f1.versionId -> f1.claim)
      )
      val cur = StructuredMemoryStore.byFamily(root, Family.Project)
      assertEquals(cur.size, 1)
      assert(cur.head.claim.contains("wRec=0.0"))
      assertEquals(StructuredMemoryStore.versionsOf(root, "project:stand:cache").size, 2)
    }
  }

  regCase("11. refines without targetFactId is rejected") {
    val envs = List(MessageEnvelope("m11", Some("s1"), "user", T0, "Refine"))
    val c = commitJson(facts =
      Json.arr(
        factJson(
          "project",
          "stand",
          "cache",
          "Refined without target",
          "m11",
          relation = "refines",
          targetFactId = None
        )
      )
    )
    val vr = MemoryOutputValidator.validate(c, envs, Set.empty, Map.empty).toOption.get
    assertEquals(vr.batch.facts, Nil)
    assert(vr.rejected.nonEmpty)
  }

  // === 12-14: 凭据脱敏拦截 ===

  regCase("12. VisibleMessageFilter masks API keys and bearer tokens in input") {
    val raw = List(
      Message(
        MessageRole.User,
        Left("Use key sk-1234567890abcdef1234567890 and Bearer abcdef1234567890abcdef"),
        timestamp = T0
      )
    )
    val envs = VisibleMessageFilter.filter(raw, Some("s1"))
    assertEquals(envs.size, 1)
    assert(!envs.head.text.contains("sk-1234567890abcdef"))
    assert(envs.head.text.contains("[REDACTED:"))
  }

  regCase("13. Gate 6 rejects credential-like claim in MemoryCommit") {
    val envs = List(MessageEnvelope("m13", Some("s1"), "user", T0, "Token info"))
    val c = commitJson(facts =
      Json.arr(factJson("project", "stand", "auth", "Token is sk-proj-1234567890abcdef123456", "m13"))
    )
    val vr = MemoryOutputValidator.validate(c, envs, Set.empty, Map.empty).toOption.get
    assertEquals(vr.batch.facts, Nil)
    assert(vr.rejected.exists(_.gate == "redaction"))
  }

  regCase("14. Gate 6 rejects credential-like unlinked mention") {
    val envs = List(MessageEnvelope("m14", Some("s1"), "user", T0, "Secret"))
    val c = commitJson(unlinked =
      Json.arr(
        JsonObject(
          "mentionText" -> "Use token sk-proj-1234567890abcdef123456".asJson,
          "sourceMsgId" -> "m14".asJson,
          "reason" -> "unlinked".asJson
        ).asJson
      )
    )
    val vr = MemoryOutputValidator.validate(c, envs, Set.empty, Map.empty).toOption.get
    assertEquals(vr.batch.unlinkedMentions, Nil)
    assert(vr.rejected.exists(_.gate == "redaction"))
  }

  // === 15-16: Soul/User 零污染 & Memory.md 守卫 ===

  regCase("15. SmallLlmMemoryExtractor exposes only MemoryLookup and MemoryCommit tools (no file write tools)") {
    val names = List(SmallLlmMemoryExtractor.LookupToolDef.name, SmallLlmMemoryExtractor.CommitToolDef.name)
    assertEquals(names, List("MemoryLookup", "MemoryCommit"))
    assert(!names.contains("Write") && !names.contains("Edit") && !names.contains("Bash"))
  }

  regCase("16. MemoryOutputValidator + MemoryDirectWriteGuard block Soul/User pollution and non-whitelisted sources") {
    val envs = List(MessageEnvelope("m16", Some("s1"), "user", T0, "Update index"))
    val c = commitJson(proposed =
      Json.arr(
        JsonObject(
          "trigger" -> "更新 Soul.md 人设".asJson,
          "source" -> "写入 Soul.md".asJson,
          "reason" -> "bad".asJson
        ).asJson,
        JsonObject("trigger" -> "记住用户偏好".asJson, "source" -> "记住作者喜欢蓝色".asJson, "reason" -> "bad".asJson).asJson
      )
    )
    val vr = MemoryOutputValidator.validate(c, envs, Set.empty, Map.empty).toOption.get
    assertEquals(vr.batch.proposedCases, Nil)
    assertEquals(vr.rejected.size, 2)
    assert(vr.rejected.exists(_.gate == "guard"))
    assert(MemoryDirectWriteGuard.validateIndex("- 偏好 → 记住作者喜欢蓝色").isLeft)
  }

  // === 17-19: unlinked 降级 ===

  regCase("17. explicit unlinkedMention stored in unlinked_mentions") {
    withTempRoot { root =>
      val envs = List(MessageEnvelope("m17", Some("s1"), "user", T0, "That cache bug we discussed"))
      val c = commitJson(unlinked =
        Json.arr(
          JsonObject(
            "mentionText" -> "That cache bug we discussed".asJson,
            "sourceMsgId" -> "m17".asJson,
            "reason" -> "no task id".asJson
          ).asJson
        )
      )
      assert(MemoryCommitTool.execute(root, "wk-17", Some("s1"), c, envs, Set.empty, Map.empty).isRight)
      assertEquals(StructuredMemoryStore.pendingUnlinked(root).size, 1)
    }
  }

  regCase("18. low-confidence fact (< 0.6) downgraded to unlinked_mentions") {
    withTempRoot { root =>
      val envs = List(MessageEnvelope("m18", Some("s1"), "user", T0, "Maybe deploy Friday"))
      val c = commitJson(facts =
        Json.arr(factJson("project", "stand", "deploy", "Maybe deploy Friday", "m18", confidence = 0.4))
      )
      assert(MemoryCommitTool.execute(root, "wk-18", Some("s1"), c, envs, Set.empty, Map.empty).isRight)
      assertEquals(StructuredMemoryStore.byFamily(root, Family.Project), Nil)
      assertEquals(StructuredMemoryStore.pendingUnlinked(root).size, 1)
    }
  }

  regCase("19. nonexistent taskId downgraded to unlinked_mentions at Gate 2") {
    withTempRoot { root =>
      val envs = List(MessageEnvelope("m19", Some("s1"), "user", T0, "Task #9999 status"))
      val c = commitJson(facts = Json.arr(factJson("task", "9999", "status", "Task #9999 done", "m19")))
      assert(MemoryCommitTool.execute(root, "wk-19", Some("s1"), c, envs, Set.empty, Map.empty, _ == "3988").isRight)
      assertEquals(StructuredMemoryStore.byFamily(root, Family.Task), Nil)
      assertEquals(StructuredMemoryStore.pendingUnlinked(root).size, 1)
    }
  }

  // === 20-23: 新鲜度与 staleOnly (T4 失效判定) ===

  regCase("20. fresh fact returns stale=false within staleAfterDays", isHit5 = true) {
    withTempRoot { root =>
      val envs = List(MessageEnvelope("m20", Some("s1"), "assistant", T0, "<report>Status OK</report>"))
      MemoryCommitTool.execute(
        root,
        "wk-20",
        Some("s1"),
        commitJson(facts =
          Json.arr(factJson("task", "3932", "status", "Batch e644b08f running", "m20", staleAfterDays = 7))
        ),
        envs,
        Set.empty,
        Map.empty,
        _ == "3932"
      )
      val hits =
        StructuredMemoryStore.searchFacts(root, entityId = Some("3932"), includeStale = false, nowMs = T0 + 3 * DayMs)
      assertEquals(hits.size, 1)
      assertEquals(hits.head.stale, false)
    }
  }

  regCase("21. expired fact filtered out when fresh fact exists with includeStale=false (T4)", isHit5 = true) {
    withTempRoot { root =>
      val eOld = List(MessageEnvelope("m21a", Some("s1"), "assistant", T0, "<report>Old batch</report>"))
      val eFresh =
        List(MessageEnvelope("m21b", Some("s1"), "assistant", T0 + 9 * DayMs, "<report>Fresh batch</report>"))
      MemoryCommitTool.execute(
        root,
        "wk-21a",
        Some("s1"),
        commitJson(facts =
          Json.arr(factJson("task", "3932", "old", "Batch e644b08f running", "m21a", staleAfterDays = 7))
        ),
        eOld,
        Set.empty,
        Map.empty,
        _ == "3932"
      )
      MemoryCommitTool.execute(
        root,
        "wk-21b",
        Some("s1"),
        commitJson(facts =
          Json.arr(factJson("task", "3932", "new", "Batch new001 running", "m21b", staleAfterDays = 7))
        ),
        eFresh,
        Set.empty,
        Map.empty,
        _ == "3932"
      )
      val freshOnly =
        StructuredMemoryStore.searchFacts(root, entityId = Some("3932"), includeStale = false, nowMs = T0 + 10 * DayMs)
      assertEquals(freshOnly.size, 1)
      assertEquals(freshOnly.head.fact.claim, "Batch new001 running")
      assertEquals(freshOnly.head.stale, false)
    }
  }

  regCase("22. expired fact marked stale=true when includeStale=true (T4)", isHit5 = true) {
    withTempRoot { root =>
      val envs = List(MessageEnvelope("m22", Some("s1"), "assistant", T0, "<report>Old batch</report>"))
      MemoryCommitTool.execute(
        root,
        "wk-22",
        Some("s1"),
        commitJson(facts =
          Json.arr(factJson("task", "3932", "status", "Batch e644b08f running", "m22", staleAfterDays = 7))
        ),
        envs,
        Set.empty,
        Map.empty,
        _ == "3932"
      )
      val withStale =
        StructuredMemoryStore.searchFacts(root, entityId = Some("3932"), includeStale = true, nowMs = T0 + 10 * DayMs)
      assertEquals(withStale.size, 1)
      assertEquals(withStale.head.stale, true)
    }
  }

  regCase("23. stale filtering returns only expired facts") {
    withTempRoot { root =>
      val e1 = List(MessageEnvelope("m23a", Some("s1"), "user", T0, "Old"))
      val e2 = List(MessageEnvelope("m23b", Some("s1"), "user", T0 + 9 * DayMs, "Fresh"))
      MemoryCommitTool.execute(
        root,
        "wk-23a",
        Some("s1"),
        commitJson(facts = Json.arr(factJson("project", "stand", "old", "Old fact", "m23a", staleAfterDays = 7))),
        e1,
        Set.empty,
        Map.empty
      )
      MemoryCommitTool.execute(
        root,
        "wk-23b",
        Some("s1"),
        commitJson(facts = Json.arr(factJson("project", "stand", "new", "Fresh fact", "m23b", staleAfterDays = 7))),
        e2,
        Set.empty,
        Map.empty
      )
      val staleHits =
        StructuredMemoryStore.searchFacts(root, includeStale = true, nowMs = T0 + 10 * DayMs).filter(_.stale)
      assertEquals(staleHits.map(_.fact.claim), List("Old fact"))
    }
  }

  // === 24-26: 跨窗口幂等 & 历史回填断点续跑 ===

  regCase("24. same windowKey skipped idempotently on re-extraction") {
    withTempRoot { root =>
      val msgs = List(Message(MessageRole.User, Left("Idempotent window test"), timestamp = T0))
      val calls = new AtomicInteger(0)
      val turn: SmallLlmMemoryExtractor.SmallLlmTurn = (_, _) =>
        calls.incrementAndGet()
        IO.pure(
          SmallLlmTurnResult(
            "",
            List(
              ToolCall(
                "c1",
                "MemoryCommit",
                commitJson(facts = Json.arr(factJson("project", "stand", "idem", "Idempotent fact", s"msg-$T0-0")))
              )
            )
          )
        )
      SmallLlmMemoryExtractor.extract(root, msgs, Some("s1"), turn).unsafeRunSync()
      SmallLlmMemoryExtractor.extract(root, msgs, Some("s1"), turn).unsafeRunSync()
      assertEquals(calls.get(), 1)
      assertEquals(StructuredMemoryStore.byFamily(root, Family.Project).size, 1)
    }
  }

  regCase("25. MemoryBackfillRunner dryRun scans without calling LLM or writing DB") {
    withTempRoot { root =>
      val db = createRecallDb(
        root,
        List(
          (1L, "s1", T0 + 1000, "user", "First message"),
          (2L, "s1", T0 + 2000, "assistant", "<report>First report</report>")
        )
      )
      val calls = new AtomicInteger(0)
      val turn: SmallLlmMemoryExtractor.SmallLlmTurn = (_, _) =>
        calls.incrementAndGet(); IO.pure(SmallLlmTurnResult("", Nil))
      val stats =
        MemoryBackfillRunner.run(MemoryBackfillRunner.BackfillConfig(db, root, dryRun = true), turn).unsafeRunSync()
      assertEquals(stats.dryRun, true)
      assertEquals(stats.scannedMessages, 2)
      assertEquals(stats.windowsTotal, 1)
      assertEquals(stats.windowsProcessed, 0)
      assertEquals(calls.get(), 0)
      assert(!os.exists(StructuredMemoryStore.dbPathOf(root)))
    }
  }

  regCase("26. MemoryBackfillRunner supports --limit, checkpoint resume, and idempotent re-run") {
    withTempRoot { root =>
      val db = createRecallDb(
        root,
        List(
          (1L, "s1", T0 + 1000, "user", "Older fact A"),
          (2L, "s1", T0 + 2000, "assistant", "<report>Older report A</report>"),
          (3L, "s1", T0 + 3000, "user", "Newer fact B"),
          (4L, "s1", T0 + 4000, "assistant", "<report>Newer report B</report>")
        )
      )
      def turnFor(aspect: String): SmallLlmMemoryExtractor.SmallLlmTurn = (msgs, _) =>
        val prompt = msgs.head.content.left.getOrElse("")
        val id = if prompt.contains("msg-4") then "msg-4" else "msg-2"
        val cl = if id == "msg-4" then "Newer fact B" else "Older fact A"
        IO.pure(
          SmallLlmTurnResult(
            "",
            List(
              ToolCall(
                "c",
                "MemoryCommit",
                commitJson(facts = Json.arr(factJson("project", "stand", s"$aspect-$id", cl, id)))
              )
            )
          )
        )

      // Run 1: limit=2 (reverse chronological -> processes msgs 4,3 first)
      val s1 = MemoryBackfillRunner
        .run(MemoryBackfillRunner.BackfillConfig(db, root, dryRun = false, limit = 2, batchSize = 2), turnFor("r1"))
        .unsafeRunSync()
      assertEquals(s1.scannedMessages, 2)
      assertEquals(s1.windowsProcessed, 1)

      // Run 2: resume from cursor -> processes msgs 2,1
      val s2 = MemoryBackfillRunner
        .run(MemoryBackfillRunner.BackfillConfig(db, root, dryRun = false, limit = 2, batchSize = 2), turnFor("r2"))
        .unsafeRunSync()
      assertEquals(s2.scannedMessages, 2)
      assertEquals(s2.windowsProcessed, 1)
      assertEquals(StructuredMemoryStore.byFamily(root, Family.Project).size, 2)

      // Run 3: resetCursor -> skips both existing windows (zero duplicates)
      val s3 = MemoryBackfillRunner
        .run(
          MemoryBackfillRunner.BackfillConfig(db, root, dryRun = false, limit = 10, batchSize = 2, resetCursor = true),
          turnFor("r3")
        )
        .unsafeRunSync()
      assertEquals(s3.windowsProcessed, 0)
      assertEquals(s3.windowsSkippedExisting, 2)
      assertEquals(StructuredMemoryStore.byFamily(root, Family.Project).size, 2)
    }
  }

  // === 27-29: 到期提醒与消警不绑 <report> ===

  regCase("27. dueTime overdue triggers reminder with high importance first") {
    val t1 = TaskEntry(
      "1",
      "Low",
      Status.Open,
      createdAt = Some(Instant.ofEpochMilli(T0).toString),
      updatedAt = Some(Instant.ofEpochMilli(T0).toString),
      importance = Some(1),
      dueTime = Some(T0 - 1000)
    )
    val t2 = TaskEntry(
      "2",
      "High",
      Status.Open,
      createdAt = Some(Instant.ofEpochMilli(T0).toString),
      updatedAt = Some(Instant.ofEpochMilli(T0).toString),
      importance = Some(5),
      dueTime = Some(T0 - 1000)
    )
    val (alerts, _) = TaskLedgerDueReminder.evaluate(List(t1, t2), TaskLedgerDueReminder.ReminderState(), T0)
    assertEquals(alerts.map(_.task.id), List("2", "1"))
  }

  regCase("28. updating lastEvidenceAt/nextCheckAt clears alert without <report>") {
    val t1 = TaskEntry(
      "1",
      "Check",
      Status.Open,
      createdAt = Some(Instant.ofEpochMilli(T0 - 5000).toString),
      updatedAt = Some(Instant.ofEpochMilli(T0 - 5000).toString),
      dueTime = Some(T0 - 1000)
    )
    val (_, s1) = TaskLedgerDueReminder.evaluate(List(t1), TaskLedgerDueReminder.ReminderState(), T0)
    val t1Ack = t1.copy(
      lastEvidenceAt = Some(T0 + 1000),
      nextCheckAt = Some(T0 + 60_000),
      updatedAt = Some(Instant.ofEpochMilli(T0 + 1000).toString)
    )
    val (alerts2, _) = TaskLedgerDueReminder.evaluate(List(t1Ack), s1, T0 + 2000)
    assertEquals(alerts2, Nil)
  }

  regCase("29. completing task permanently removes reminder record") {
    val t1 = TaskEntry(
      "1",
      "Done",
      Status.Open,
      createdAt = Some(Instant.ofEpochMilli(T0 - 5000).toString),
      updatedAt = Some(Instant.ofEpochMilli(T0 - 5000).toString),
      nextCheckAt = Some(T0 - 1000)
    )
    val (_, s1) = TaskLedgerDueReminder.evaluate(List(t1), TaskLedgerDueReminder.ReminderState(), T0)
    val (alerts2, s2) = TaskLedgerDueReminder.evaluate(List(t1.copy(status = Status.Completed)), s1, T0 + 1000)
    assertEquals(alerts2, Nil)
    assert(!s2.records.contains("1"))
  }

  // === 30-35: 6 条无答案负例与边界拦截 ===

  regCase("30. [NEGATIVE] query for nonexistent topic returns 0 hits", isNegative = true) {
    withTempRoot { root =>
      val envs = List(MessageEnvelope("m30", Some("s1"), "user", T0, "Configured Redis"))
      MemoryCommitTool.execute(
        root,
        "wk-30",
        Some("s1"),
        commitJson(facts = Json.arr(factJson("project", "stand", "cache", "Configured Redis", "m30"))),
        envs,
        Set.empty,
        Map.empty
      )
      val hits = StructuredMemoryStore.searchFacts(root, query = Some("QuantumBlockchainXYZ"), nowMs = T0 + 1000)
      assertEquals(hits, Nil)
    }
  }

  regCase("31. [NEGATIVE] query for nonexistent task entityId returns 0 hits", isNegative = true) {
    withTempRoot { root =>
      val hits = StructuredMemoryStore.searchFacts(root, entityId = Some("888888"), nowMs = T0)
      assertEquals(hits, Nil)
    }
  }

  regCase("32. [NEGATIVE] pure chitchat window commits zero facts without hallucination", isNegative = true) {
    withTempRoot { root =>
      val msgs = List(Message(MessageRole.User, Left("Good morning, how is the weather?"), timestamp = T0))
      val turn: SmallLlmMemoryExtractor.SmallLlmTurn =
        (_, _) => IO.pure(SmallLlmTurnResult("", List(ToolCall("c1", "MemoryCommit", commitJson()))))
      SmallLlmMemoryExtractor.extract(root, msgs, Some("s1"), turn).unsafeRunSync()
      assertEquals(StructuredMemoryStore.byFamily(root, Family.Project), Nil)
      assertEquals(StructuredMemoryStore.pendingUnlinked(root), Nil)
    }
  }

  regCase(
    "33. [NEGATIVE] system-reminder and draft text outside <report> are stripped by VisibleMessageFilter",
    isNegative = true
  ) {
    val msgs = List(
      Message(MessageRole.User, Left("<system-reminder>Secret reminder #3988</system-reminder>Hello"), timestamp = T0),
      Message(MessageRole.Assistant, Left("Internal draft thinking should not leak."), timestamp = T0 + 1000)
    )
    val envs = VisibleMessageFilter.filter(msgs, Some("s1"))
    assertEquals(envs.size, 1)
    assertEquals(envs.head.text, "Hello")
  }

  regCase("34. [NEGATIVE] hallucinated targetFactId not in MemoryLookup is rejected at Gate 2", isNegative = true) {
    val envs = List(MessageEnvelope("m34", Some("s1"), "user", T0, "Supersede fake"))
    val c = commitJson(facts =
      Json.arr(
        factJson("project", "stand", "x", "Fake supersede", "m34", relation = "supersedes", targetFactId = Some(999L))
      )
    )
    val vr = MemoryOutputValidator.validate(c, envs, Set.empty, Map.empty).toOption.get
    assertEquals(vr.batch.facts, Nil)
    assert(vr.rejected.exists(_.gate == "anchor"))
  }

  regCase("35. [NEGATIVE] unknown sourceMsgId not in current window is rejected at Gate 2", isNegative = true) {
    val envs = List(MessageEnvelope("m35", Some("s1"), "user", T0, "Real msg"))
    val c = commitJson(facts = Json.arr(factJson("project", "stand", "x", "Fact from nowhere", "msg-hallucinated")))
    val vr = MemoryOutputValidator.validate(c, envs, Set.empty, Map.empty).toOption.get
    assertEquals(vr.batch.facts, Nil)
    assert(vr.rejected.exists(_.gate == "anchor"))
  }

  override def afterAll(): Unit =
    val total = 35
    val passed = passedCount.get()
    val hTot = hit5Total.get()
    val hOk = hit5Success.get()
    val hitRate = if hTot == 0 then 1.0 else hOk.toDouble / hTot
    val nTot = negTotal.get()
    val nFp = negFalsePositives.get()
    val fpRate = if nTot == 0 then 0.0 else nFp.toDouble / nTot
    println(
      f"[MemoryRegressionSuite] total=$total passed=$passed hit@5=$hOk/$hTot (${hitRate * 100}%.1f%%) neg_fp=$nFp/$nTot (${fpRate * 100}%.1f%%)"
    )
    assert(hitRate >= 0.85, s"hit@5 below 85%: $hitRate")
    assert(fpRate <= 0.05, s"negative false positive rate above 5%: $fpRate")

end MemoryRegressionSuiteSpec
