package nebflow.gateway.session

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import munit.FunSuite
import nebflow.core.{RecallEngine, SessionStore}
import nebflow.shared.UiMessage

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*

class HistorySidecarAndRecallP1Spec extends FunSuite:

  private def newStore(root: Path): SessionStore =
    val r = os.Path(root.toAbsolutePath.toString)
    SessionStore(r / "sessions", r / "tasks")

  private def withTempDir(fn: Path => Unit): Unit =
    val dir = Files.createTempDirectory("history-p1-spec-")
    try fn(dir)
    finally
      if Files.exists(dir) then
        Files.walk(dir).sorted(java.util.Comparator.reverseOrder()).iterator().asScala.foreach(Files.deleteIfExists)

  test("sidecar .ui.idx supports cold-cache paged seek with byte budget and heals corrupt sidecar"):
    withTempDir { root =>
      val sid = "sidecar-seek-sess"
      val store1 = newStore(root)
      val msgs = (0 until 250).toList.map { i =>
        if i % 5 == 0 then UiMessage.Tool("Bash", s"tool-$i", s"output-$i-" + ("Z" * 1024), isError = false)
        else UiMessage.User(s"msg-$i-anchor-token-${i * 7}", timestamp = 1700000000000L + i * 1000L)
      }
      store1.createSession("Sidecar Seek").unsafeRunSync()
      store1.appendUiMessages(sid, msgs).unsafeRunSync()
      store1.flushPendingUiWrites.unsafeRunSync()

      val idxPath = root.resolve("sessions").resolve(s"$sid.ui.idx")
      val uiPath = root.resolve("sessions").resolve(s"$sid.ui.json")
      assert(Files.exists(uiPath), "ui.json must exist after flush")

      // Cold store: first cold getHistoryPage builds or reads .ui.idx and returns exact tail page
      val store2 = newStore(root)
      val (tail, t1, off1, more1) =
        store2.getHistoryPage(sid, limit = 30, beforeIndex = None, maxBytes = Some(32 * 1024)).unsafeRunSync()
      assertEquals(t1, 250)
      assert(more1)
      assert(tail.nonEmpty && tail.size <= 30)
      assertEquals(tail.last, msgs.last)
      assert(Files.exists(idxPath), ".ui.idx sidecar must be created after cold scan")

      // Cold store3: uses existing .ui.idx sidecar directly for middle-page seek with byte cap
      val store3 = newStore(root)
      val (mid, t2, off2, more2) =
        store3.getHistoryPage(sid, limit = 40, beforeIndex = Some(off1), maxBytes = Some(16 * 1024)).unsafeRunSync()
      assertEquals(t2, 250)
      assertEquals(off2 + mid.size, off1)
      assert(more2)
      assertEquals(mid, msgs.slice(off2, off1))

      // Corrupt .ui.idx sidecar: cold store4 falls back cleanly without failing or losing rows
      Files.write(idxPath, "CORRUPT-SIDECAR-HEADER".getBytes(StandardCharsets.UTF_8))
      val store4 = newStore(root)
      val (fallbackPage, t3, off3, _) = store4.getHistoryPage(sid, limit = 25, beforeIndex = Some(100)).unsafeRunSync()
      assertEquals(t3, 250)
      assertEquals(off3, 75)
      assertEquals(fallbackPage, msgs.slice(75, 100))
    }

  test("locateUiMessageIndex finds middle, oldest, and missing messages accurately"):
    withTempDir { root =>
      val sid = "locate-anchor-sess"
      val store = newStore(root)
      val msgs = (0 until 180).toList.map { i =>
        if i % 2 == 0 then UiMessage.User(s"prompt-$i-unique-${i * 13}", timestamp = 1700001000000L + i * 100L)
        else UiMessage.Ai(s"reply-$i-body-${i * 17}", timestamp = 1700001000000L + i * 100L)
      }
      store.createSession("Locate Anchor").unsafeRunSync()
      store.appendUiMessages(sid, msgs).unsafeRunSync()

      val oldest =
        store.locateUiMessageIndex(sid, Some(1700001000000L), Some("user"), Some("prompt-0-unique-0")).unsafeRunSync()
      assertEquals(oldest, Some((0, 180)))

      val mid = store
        .locateUiMessageIndex(sid, Some(1700001000000L + 67 * 100L), Some("assistant"), Some("reply-67-body"))
        .unsafeRunSync()
      assertEquals(mid, Some((67, 180)))

      val byPrefixOnly = store.locateUiMessageIndex(sid, None, None, Some("prompt-120-unique-1560")).unsafeRunSync()
      assertEquals(byPrefixOnly, Some((120, 180)))

      val missing = store
        .locateUiMessageIndex(sid, Some(1700001000000L + 999999L), Some("user"), Some("nonexistent-archived-hit"))
        .unsafeRunSync()
      assertEquals(missing, None)
    }

  test("RecallEngine queryChatSearch pages >=200 same-timestamp messages without gaps or duplicates"):
    withTempDir { root =>
      val dataRoot = os.Path(root.toAbsolutePath.toString)
      val sessionsDir = dataRoot / "sessions"
      os.makeDir.all(sessionsDir)

      val sid = "11111111-2222-3333-4444-555555555599"
      val sharedTs = 1700005000000L
      val totalMsgs = 240
      val idxJson =
        s"""{"activeId":"$sid","sessions":[{"agentName":"Nebula","id":"$sid","name":"SameTs Session","createdAt":$sharedTs,"updatedAt":$sharedTs,"hasUnread":false}],"folders":[]}"""
      os.write(sessionsDir / "_index.json", idxJson)
      val rawMsgs = (0 until totalMsgs)
        .map { i =>
          f"""{"role":"user","content":"sametstoken $i%04d","timestamp":$sharedTs}"""
        }
        .mkString("[", ",", "]")
      os.write(sessionsDir / s"$sid.json", rawMsgs)

      // Initialize memory.db and upsert this session
      RecallEngine.update(dataRoot, rebuild = true)

      var cursor: Option[nebflow.core.search.SearchIndexService.Cursor] = None
      val seenIds = scala.collection.mutable.ArrayBuffer.empty[String]
      var pages = 0
      var reportedTotal = -1
      while
        val res = RecallEngine
          .queryChatSearch(
            dataRoot = dataRoot,
            q = "sametstoken",
            kinds = List("message"),
            sid = Some(sid),
            limit = 50,
            cursor = cursor
          )
          .toOption
          .getOrElse(fail("Expected Right(QueryResult)"))
        if reportedTotal < 0 then reportedTotal = res.total
        assertEquals(res.degraded, false)
        seenIds ++= res.hits.map(_.stableId)
        cursor = res.nextCursor
        pages += 1
        assert(pages <= 10, "Pagination exceeded expected page count")
        cursor.isDefined
      do ()

      assertEquals(reportedTotal, totalMsgs)
      assertEquals(seenIds.size, totalMsgs, "All 240 same-timestamp hits must be returned")
      assertEquals(seenIds.distinct.size, totalMsgs, "No duplicate hits across cursor pages")
    }

  test(
    "RecallEngine queryChatSearch reports degraded=true when global sessions exist but DB is empty and changes ETag on watermark"
  ):
    withTempDir { root =>
      val dataRoot = os.Path(root.toAbsolutePath.toString)
      val sessionsDir = dataRoot / "sessions"
      os.makeDir.all(sessionsDir)

      // Initialize empty memory.db first (empty _index.json)
      os.write(sessionsDir / "_index.json", """{"activeId":null,"sessions":[],"folders":[]}""")
      RecallEngine.update(dataRoot, rebuild = true)

      // Write a session on disk AFTER DB init (DB has 0 chat sessions)
      val sid = "22222222-3333-4444-5555-666666666601"
      val ts = 1700006000000L
      os.write.over(
        sessionsDir / "_index.json",
        s"""{"activeId":"$sid","sessions":[{"agentName":"Nebula","id":"$sid","name":"Uncovered Session","createdAt":$ts,"updatedAt":$ts,"hasUnread":false}],"folders":[]}"""
      )
      os.write(sessionsDir / s"$sid.json", s"""[{"role":"user","content":"uncoveredtoken","timestamp":$ts}]""")

      val resDegraded = RecallEngine
        .queryChatSearch(
          dataRoot = dataRoot,
          q = "uncoveredtoken",
          kinds = List("message"),
          sid = None,
          limit = 50
        )
        .toOption
        .getOrElse(fail("Expected Right(QueryResult)"))
      assertEquals(resDegraded.degraded, true, "Global search with uncovered disk sessions must set degraded=true")

      // Now sync into DB and verify degraded becomes false and ETag changes
      RecallEngine.upsertSession(dataRoot, sid)
      val resSynced = RecallEngine
        .queryChatSearch(
          dataRoot = dataRoot,
          q = "uncoveredtoken",
          kinds = List("message"),
          sid = None,
          limit = 50
        )
        .toOption
        .getOrElse(fail("Expected Right(QueryResult)"))
      assertEquals(resSynced.degraded, false)
      assertEquals(resSynced.hits.size, 1)
      assertNotEquals(resSynced.etag, resDegraded.etag, "ETag must invalidate when watermark/degraded changes")
    }

  test("benchmark 1k/5k 30-sample cold sidecar seek vs warm O(1) cache P50/P95"):
    def percentile(sorted: Vector[Double], p: Double): Double =
      if sorted.isEmpty then 0.0
      else
        val idx = math.min(sorted.size - 1, math.max(0, math.ceil(p * sorted.size).toInt - 1))
        sorted(idx)

    for size <- List(1200, 5000) do
      withTempDir { root =>
        val sid = s"bench-$size"
        val sessionsDir = root.resolve("sessions")
        Files.createDirectories(sessionsDir)
        val msgs = (0 until size).toList.map { i =>
          if i % 4 == 0 then UiMessage.Tool("Bash", s"tool-$i", s"payload-$i-" + ("A" * 512), isError = false)
          else UiMessage.User(s"bench-message-$i", timestamp = 1700010000000L + i * 1000L)
        }
        import io.circe.syntax.*
        val uiPath = sessionsDir.resolve(s"$sid.ui.json")
        Files.write(uiPath, msgs.asJson.noSpaces.getBytes(StandardCharsets.UTF_8))
        val uiBytes = Files.size(uiPath)

        // Prime .ui.idx once
        val primer = newStore(root)
        primer.getHistoryPage(sid, limit = 50, beforeIndex = None).unsafeRunSync()

        // 30 cold sidecar middle-page seeks (fresh SessionStore instance per sample)
        val coldMs = (1 to 30)
          .map { s =>
            val st = newStore(root)
            val before = math.max(50, size - (s * 20) % (size - 60))
            val t0 = System.nanoTime()
            val (pg, tot, _, _) = st
              .getHistoryPage(sid, limit = 50, beforeIndex = Some(before), maxBytes = Some(128 * 1024))
              .unsafeRunSync()
            val dt = (System.nanoTime() - t0) / 1e6
            assertEquals(tot, size)
            assert(pg.nonEmpty)
            dt
          }
          .toVector
          .sorted

        // 30 warm cache middle-page slices (same SessionStore instance)
        val warmStore = newStore(root)
        warmStore.getHistoryPage(sid, limit = 50, beforeIndex = None).unsafeRunSync()
        val warmMs = (1 to 30)
          .map { s =>
            val before = math.max(50, size - (s * 20) % (size - 60))
            val t0 = System.nanoTime()
            val (pg, tot, _, _) = warmStore
              .getHistoryPage(sid, limit = 50, beforeIndex = Some(before), maxBytes = Some(128 * 1024))
              .unsafeRunSync()
            val dt = (System.nanoTime() - t0) / 1e6
            assertEquals(tot, size)
            assert(pg.nonEmpty)
            dt
          }
          .toVector
          .sorted

        println(
          f"BENCH_P50_P95 size=$size uiBytes=$uiBytes samples=30 " +
            f"coldP50=${percentile(coldMs, 0.50)}%.3fms coldP95=${percentile(coldMs, 0.95)}%.3fms " +
            f"warmP50=${percentile(warmMs, 0.50)}%.3fms warmP95=${percentile(warmMs, 0.95)}%.3fms"
        )
      }
