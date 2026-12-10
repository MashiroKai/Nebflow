package nebflow.llm.memory

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import io.circe.{Json, JsonObject}
import io.circe.syntax.*
import java.util.concurrent.atomic.AtomicInteger
import munit.FunSuite
import nebflow.core.RecallEngine
import nebflow.core.compact.RootMemoryHook
import nebflow.core.memory.StructuredMemoryStore
import nebflow.core.memory.StructuredMemoryStore.Family
import nebflow.llm.memory.SmallLlmMemoryExtractor.SmallLlmTurnResult
import nebflow.shared.{Message, MessageRole, ToolCall}

class SmallLlmMemoryExtractorSpec extends FunSuite:

  private val T0 = 1796376900000L
  private var tmpRoot: os.Path = scala.compiletime.uninitialized

  override def beforeEach(context: BeforeEach): Unit =
    tmpRoot = os.temp.dir(prefix = "small-llm-extract-")

  override def afterEach(context: AfterEach): Unit =
    if tmpRoot != null && os.exists(tmpRoot) then os.remove.all(tmpRoot)

  private def mk20Messages(baseTs: Long): List[Message] =
    (1 to 18).toList.map { i =>
      Message(
        MessageRole.Assistant,
        Left(s"internal draft $i"),
        timestamp = baseTs + i * 100L,
        messageId = Some(s"draft-$i")
      )
    } ++ List(
      Message(
        MessageRole.User,
        Left("Task #3988 decided to use structured-memory.db"),
        timestamp = baseTs + 2000L,
        messageId = Some("u-1")
      ),
      Message(
        MessageRole.Assistant,
        Left("<report>Confirmed #3988 uses structured-memory.db.</report>"),
        timestamp = baseTs + 3000L,
        messageId = Some("a-1")
      )
    )

  test("RootMemoryHook compaction trigger runs MemoryLookup -> MemoryCommit and keeps Soul.md/User.md untouched"):
    val soulFile = tmpRoot / "Soul.md"
    val userFile = tmpRoot / "User.md"
    os.write(soulFile, "original soul")
    os.write(userFile, "original user")

    val turnCount = new AtomicInteger(0)
    val mockTurn: SmallLlmMemoryExtractor.SmallLlmTurn = (_, _) =>
      IO {
        turnCount.incrementAndGet() match
          case 1 =>
            SmallLlmTurnResult(
              "Checking existing facts for 3988",
              List(ToolCall("c1", "MemoryLookup", JsonObject("taskIds" -> Json.arr("3988".asJson))))
            )
          case _ =>
            SmallLlmTurnResult(
              "",
              List(
                ToolCall(
                  "c2",
                  "MemoryCommit",
                  JsonObject(
                    "facts" -> Json.arr(
                      JsonObject(
                        "entityType" -> "decision".asJson,
                        "entityId" -> "3988".asJson,
                        "aspect" -> "storage".asJson,
                        "claim" -> "Task #3988 uses structured-memory.db".asJson,
                        "sourceMsgId" -> "a-1".asJson,
                        "confidence" -> 0.95.asJson,
                        "relation" -> "new".asJson
                      ).asJson
                    ),
                    "evolutionEvents" -> Json.arr(),
                    "unlinkedMentions" -> Json.arr(),
                    "proposedCases" -> Json.arr()
                  )
                )
              )
            )
      }

    val hook = RootMemoryHook.withExtractor(
      Some((msgs, sid) => SmallLlmMemoryExtractor.extract(tmpRoot, msgs, sid, mockTurn, taskExists = _ == "3988"))
    )
    hook.run(mk20Messages(T0), "Nebula", Some("sess-hook"), None).unsafeRunSync()

    assertEquals(turnCount.get(), 2)
    val facts = StructuredMemoryStore.byFamily(tmpRoot, Family.Decision)
    assertEquals(facts.size, 1)
    assertEquals(facts.head.claim, "Task #3988 uses structured-memory.db")
    assertEquals(os.read(soulFile), "original soul")
    assertEquals(os.read(userFile), "original user")

  test("Gate 1 schema failure retries once, then writes extraction-failures.jsonl on exhaustion"):
    val calls = new AtomicInteger(0)
    val badTurn: SmallLlmMemoryExtractor.SmallLlmTurn = (_, _) =>
      IO {
        calls.incrementAndGet()
        SmallLlmTurnResult(
          "",
          List(
            ToolCall(
              "c1",
              "MemoryCommit",
              JsonObject("facts" -> Json.arr(), "extra" -> "invalid".asJson)
            )
          )
        )
      }

    SmallLlmMemoryExtractor.extract(tmpRoot, mk20Messages(T0), Some("sess-fail"), badTurn).unsafeRunSync()
    assertEquals(calls.get(), 2) // 1 initial + 1 retry
    val failLog = StructuredMemoryStore.dirOf(tmpRoot) / "extraction-failures.jsonl"
    assert(os.isFile(failLog))
    assert(os.read(failLog).contains("schema_retry_exhausted"))

  test("Small LLM exception degrades silently without blocking compaction"):
    val failingTurn: SmallLlmMemoryExtractor.SmallLlmTurn =
      (_, _) => IO.raiseError(new RuntimeException("provider 503"))

    val hook = RootMemoryHook.withExtractor(
      Some((msgs, sid) => SmallLlmMemoryExtractor.extract(tmpRoot, msgs, sid, failingTurn))
    )
    // Must complete without throwing
    hook.run(mk20Messages(T0), "Nebula", Some("sess-err"), None).unsafeRunSync()
    val failLog = StructuredMemoryStore.dirOf(tmpRoot) / "extraction-failures.jsonl"
    assert(os.isFile(failLog))
    assert(os.read(failLog).contains("llm_error"))

  test("recoverUnextractedFromRecall backfills unextracted windows from memory.db idempotently"):
    // Write raw conversation into memory.db via RecallEngine
    val recallDb = RecallEngine.dbPathOf(tmpRoot)
    os.makeDir.all(recallDb / os.up)
    val conn = java.sql.DriverManager.getConnection("jdbc:sqlite:" + recallDb.toString)
    try
      val st = conn.createStatement()
      st.execute(
        "CREATE TABLE IF NOT EXISTS sessions(session_id TEXT PRIMARY KEY, name TEXT, kind TEXT, reason TEXT, agent_name TEXT, created_at INTEGER, updated_at INTEGER, msg_count INTEGER DEFAULT 0, first_ts INTEGER, last_ts INTEGER)"
      )
      st.execute(
        "CREATE TABLE IF NOT EXISTS messages(id INTEGER PRIMARY KEY, session_id TEXT NOT NULL, ts INTEGER NOT NULL, role TEXT NOT NULL, text TEXT NOT NULL, idx_text TEXT NOT NULL, hash TEXT NOT NULL, UNIQUE(session_id, ts, role, hash))"
      )
      st.execute("INSERT INTO sessions(session_id, name) VALUES('s-rec', 'Recovery')")
      st.execute(
        s"INSERT INTO messages(id, session_id, ts, role, text, idx_text, hash) VALUES(101, 's-rec', ${T0 + 1000}, 'user', 'Decided on SQLite WAL mode', 'sqlite wal', 'h1')"
      )
      st.execute(
        s"INSERT INTO messages(id, session_id, ts, role, text, idx_text, hash) VALUES(102, 's-rec', ${T0 + 2000}, 'assistant', '<report>SQLite WAL mode enabled.</report>', 'sqlite wal', 'h2')"
      )
      st.close()
    finally conn.close()

    val mockTurn: SmallLlmMemoryExtractor.SmallLlmTurn = (_, _) =>
      IO.pure(
        SmallLlmTurnResult(
          "",
          List(
            ToolCall(
              "c1",
              "MemoryCommit",
              JsonObject(
                "facts" -> Json.arr(
                  JsonObject(
                    "entityType" -> "project".asJson,
                    "entityId" -> "stand".asJson,
                    "aspect" -> "db".asJson,
                    "claim" -> "SQLite WAL mode enabled".asJson,
                    "sourceMsgId" -> "msg-102".asJson,
                    "confidence" -> 0.92.asJson,
                    "relation" -> "new".asJson
                  ).asJson
                ),
                "evolutionEvents" -> Json.arr(),
                "unlinkedMentions" -> Json.arr(),
                "proposedCases" -> Json.arr()
              )
            )
          )
        )
      )

    val count1 = SmallLlmMemoryExtractor.recoverUnextractedFromRecall(tmpRoot, mockTurn).unsafeRunSync()
    assertEquals(count1, 1)
    assertEquals(StructuredMemoryStore.byFamily(tmpRoot, Family.Project).size, 1)

    // Second run skips already-extracted watermark/window
    val count2 = SmallLlmMemoryExtractor.recoverUnextractedFromRecall(tmpRoot, mockTurn).unsafeRunSync()
    assertEquals(count2, 0)

end SmallLlmMemoryExtractorSpec
