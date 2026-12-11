package nebflow.gateway.session

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import cats.syntax.all.*
import munit.CatsEffectSuite
import nebflow.core.SessionStore
import nebflow.gateway.*
import nebflow.shared.UiMessage

import java.nio.file.{Files, Path}

import scala.jdk.CollectionConverters.*

/**
 * Tests for SessionStore UI message history performance optimizations:
 *   - getHistoryPage: single-read pagination (replaces double getUiMessages calls)
 *   - UI message in-memory cache correctness
 */
class SessionStoreHistorySpec extends CatsEffectSuite:

  private def withStore(test: SessionStore => IO[Unit]): Unit =
    val tmp = Files.createTempDirectory("nebflow-history-test")
    val sessionsDir = os.Path(tmp.resolve("sessions"))
    val tasksDir = os.Path(tmp.resolve("tasks"))
    try
      val store = SessionStore(sessionsDir, tasksDir)
      store.load.unsafeRunSync()
      test(store).unsafeRunSync()
    finally
      if Files.exists(tmp) then
        Files.walk(tmp).sorted(java.util.Comparator.reverseOrder()).iterator().asScala.foreach(Files.deleteIfExists)

  private def aiMsg(n: Int): UiMessage.Ai = UiMessage.Ai(s"AI message $n")

  private def userMsg(n: Int): UiMessage.User = UiMessage.User(s"User message $n")

  private def userText(m: UiMessage): String = m.asInstanceOf[UiMessage.User].text

  private def aiText(m: UiMessage): String = m.asInstanceOf[UiMessage.Ai].text

  test("measure isolated cold and warm history pagination") {
    val tmp = Files.createTempDirectory("nebflow-history-measure")
    val sessions = os.Path(tmp.resolve("sessions"))
    val tasks = os.Path(tmp.resolve("tasks"))
    try
      for size <- List(1200, 5000) do
        val sid = s"measure-$size"
        val payload = "synthetic history message " * 20
        val messages: List[UiMessage] = (1 to size).map(i => UiMessage.User(s"$i $payload")).toList
        // Write the synthetic transcript directly: the ordinary append path applies
        // the configured retention cap (normally 1600), which would skew 5000.
        import io.circe.syntax.*
        os.makeDir.all(sessions)
        os.write.over(sessions / s"$sid.ui.json", messages.asJson.noSpaces, createFolders = true)
        for sample <- 1 to 3 do
          // No load(): its asynchronous boot migration truncates oversized fixtures.
          // getHistoryPage only needs the isolated sessions directory and fresh cache.
          val reader = SessionStore(sessions, tasks)
          def timed(label: String): Unit =
            val start = System.nanoTime()
            val (page, total, offset, _) = reader.getHistoryPage(sid, 50, Some(size - 50)).unsafeRunSync()
            val elapsed = (System.nanoTime() - start) / 1000000.0
            assertEquals(total, size)
            assertEquals(page.size, 50)
            assertEquals(offset, size - 100)
            println(f"HISTORY_MEASURE size=$size sample=$sample path=$label ms=$elapsed%.3f")
          timed("cold")
          timed("warm")
    finally
      if Files.exists(tmp) then
        val walk = Files.walk(tmp)
        try walk.sorted(java.util.Comparator.reverseOrder()).iterator().asScala.foreach(Files.deleteIfExists)
        finally walk.close()
    end try
  }

  // ===== getHistoryPage — initial load (beforeIndex = None) =====

  test("getHistoryPage returns latest messages when total > limit") {
    withStore { store =>
      val sid = "hist-page-1"
      val msgs = (1 to 30).map(i => userMsg(i)).toList
      for
        _ <- store.createSession("Test 1")
        _ <- store.appendUiMessages(sid, msgs)
        (page, total, offset, hasMore) <- store.getHistoryPage(sid, limit = 10, beforeIndex = None)
      yield
        assertEquals(total, 30, "Total should be 30")
        assertEquals(page.length, 10, "Should return last 10 messages")
        assertEquals(offset, 20, "Offset should be 20")
        assert(hasMore, "Should have more messages")
        assertEquals(userText(page.head), "User message 21", "First returned should be message 21")
        assertEquals(userText(page.last), "User message 30", "Last returned should be message 30")
    }
  }

  test("getHistoryPage returns all when total <= limit") {
    withStore { store =>
      val sid = "hist-page-2"
      val msgs = (1 to 5).map(i => aiMsg(i)).toList
      for
        _ <- store.createSession("Test 2")
        _ <- store.appendUiMessages(sid, msgs)
        (page, total, offset, hasMore) <- store.getHistoryPage(sid, limit = 50, beforeIndex = None)
      yield
        assertEquals(total, 5)
        assertEquals(page.length, 5)
        assertEquals(offset, 0)
        assert(!hasMore, "Should not have more")
    }
  }

  test("getHistoryPage handles empty session") {
    withStore { store =>
      val sid = "hist-page-empty"
      for
        _ <- store.createSession("Empty")
        (page, total, offset, hasMore) <- store.getHistoryPage(sid, limit = 50, beforeIndex = None)
      yield
        assertEquals(total, 0)
        assertEquals(page.length, 0)
        assertEquals(offset, 0)
        assert(!hasMore)
    }
  }

  // ===== getHistoryPage — scroll-up pagination (beforeIndex = Some(n)) =====

  test("getHistoryPage returns older messages for scroll-up pagination") {
    withStore { store =>
      val sid = "hist-page-scroll"
      val msgs = (1 to 30).map(i => userMsg(i)).toList
      for
        _ <- store.createSession("Scroll Test")
        _ <- store.appendUiMessages(sid, msgs)
        // Simulate scroll-up: user has seen up to index 20, wants 10 before that
        (page, total, offset, hasMore) <- store.getHistoryPage(sid, limit = 10, beforeIndex = Some(20))
      yield
        assertEquals(total, 30)
        assertEquals(page.length, 10)
        assertEquals(offset, 10, "Offset should be 10")
        assert(hasMore, "Should have more (20 > 10)")
        assertEquals(userText(page.head), "User message 11")
        assertEquals(userText(page.last), "User message 20")
    }
  }

  test("getHistoryPage scroll-up clamps when before < limit") {
    withStore { store =>
      val sid = "hist-page-clamp"
      val msgs = (1 to 20).map(i => userMsg(i)).toList
      for
        _ <- store.createSession("Clamp Test")
        _ <- store.appendUiMessages(sid, msgs)
        // before=3, limit=10 → should return 3 messages (indices 0..2)
        (page, total, offset, hasMore) <- store.getHistoryPage(sid, limit = 10, beforeIndex = Some(3))
      yield
        assertEquals(total, 20)
        assertEquals(page.length, 3, "Should return min(limit, before) = 3 messages")
        assertEquals(offset, 0)
        assert(!hasMore, "3 is not > 10")
    }
  }

  // ===== UI Message Cache correctness =====

  test("getHistoryPage reflects newly appended messages (cache coherence)") {
    withStore { store =>
      val sid = "cache-coherence"
      for
        _ <- store.createSession("Cache Test")
        _ <- store.appendUiMessages(sid, List(userMsg(1), userMsg(2)))
        (page1, total1, _, _) <- store.getHistoryPage(sid, limit = 50, beforeIndex = None)
        _ <- store.appendUiMessages(sid, List(userMsg(3), userMsg(4)))
        (page2, total2, _, _) <- store.getHistoryPage(sid, limit = 50, beforeIndex = None)
      yield
        assertEquals(total1, 2)
        assertEquals(total2, 4, "Cache should reflect newly appended messages")
        assertEquals(page2.length, 4)
        assertEquals(userText(page2.last), "User message 4")
    }
  }

  test("cache is cleared on session deletion") {
    withStore { store =>
      val sid = "cache-delete"
      for
        _ <- store.createSession("Delete Cache Test")
        _ <- store.appendUiMessages(sid, List(userMsg(1), userMsg(2), userMsg(3)))
        (page1, total1, _, _) <- store.getHistoryPage(sid, limit = 50, beforeIndex = None)
        _ <- store.deleteSession(sid)
        (page2, total2, _, _) <- store.getHistoryPage(sid, limit = 50, beforeIndex = None)
      yield
        assertEquals(total1, 3, "Before deletion should have 3 messages")
        assertEquals(total2, 0, "After deletion should have 0 messages")
        assertEquals(page2.length, 0)
    }
  }

  test("setSessionFromCloud updates cache") {
    withStore { store =>
      val sid = "cache-cloud"
      val cloudUiMsgs = (1 to 5).map(i => aiMsg(i)).toList
      for
        _ <- store.createSession("Cloud Cache Test")
        _ <- store.appendUiMessages(sid, List(userMsg(1)))
        (_, total1) <- store.getUiMessages(sid, 0, 0)
        _ <- store.setSessionFromCloud(sid, Nil, cloudUiMsgs)
        (page2, total2, _, _) <- store.getHistoryPage(sid, limit = 50, beforeIndex = None)
      yield
        assertEquals(total1, 1, "Initially 1 message")
        assertEquals(total2, 5, "After cloud sync should have 5 messages (cache replaced)")
        assertEquals(aiText(page2.head), "AI message 1")
    }
  }

  test("multiple sessions have independent caches") {
    withStore { store =>
      val sid1 = "cache-multi-1"
      val sid2 = "cache-multi-2"
      for
        _ <- store.createSession("Session 1")
        _ <- store.createSession("Session 2")
        _ <- store.appendUiMessages(sid1, List(userMsg(1), userMsg(2)))
        _ <- store.appendUiMessages(sid2, List(aiMsg(1), aiMsg(2), aiMsg(3)))
        (page1, total1, _, _) <- store.getHistoryPage(sid1, limit = 50, beforeIndex = None)
        (page2, total2, _, _) <- store.getHistoryPage(sid2, limit = 50, beforeIndex = None)
        // Append to sid1, sid2 cache should be unaffected
        _ <- store.appendUiMessages(sid1, List(userMsg(3)))
        (page2b, total2b, _, _) <- store.getHistoryPage(sid2, limit = 50, beforeIndex = None)
      yield
        assertEquals(total1, 2)
        assertEquals(total2, 3)
        assertEquals(total2b, 3, "sid2 cache should be unaffected by sid1 append")
        assertEquals(page2b.length, 3)
      end for
    }
  }

  test("getHistoryPage and getUiMessages return consistent results after append") {
    withStore { store =>
      val sid = "consistency-test"
      val msgs = (1 to 15).map(i => userMsg(i)).toList
      for
        _ <- store.createSession("Consistency Test")
        _ <- store.appendUiMessages(sid, msgs)
        (historyPage, histTotal, histOffset, _) <- store.getHistoryPage(sid, limit = 10, beforeIndex = None)
        (getPage, getTotal) <- store.getUiMessages(sid, histOffset, 10)
      yield
        assertEquals(histTotal, getTotal, "Both methods should report same total")
        assertEquals(historyPage.length, getPage.length, "Both should return same number of messages")
        assertEquals(historyPage.map(userText), getPage.map(userText), "Both should return same messages")
    }
  }

  // ===== Tool content truncation on append (Fix 1) =====

  private def toolMsg(content: String): UiMessage.Tool =
    UiMessage.Tool(label = "Bash", summary = "ran cmd", content = content, isError = false, input = "{}")

  private def toolContent(m: UiMessage): String = m.asInstanceOf[UiMessage.Tool].content

  test("appendUiMessages truncates oversized non-card tool content") {
    withStore { store =>
      val sid = "truncate-tool"
      // 100k chars — well above the 50k cap
      val big = "x" * 100000
      for
        _ <- store.createSession("Truncate Test")
        _ <- store.appendUiMessages(sid, List(toolMsg(big)))
        _ <- store.flushPendingUiWrites
        (page, total, _, _) <- store.getHistoryPage(sid, limit = 50, beforeIndex = None)
        stored = toolContent(page.head)
      yield
        assertEquals(total, 1)
        assert(stored.length < big.length, "Stored content must be shorter than original")
        assert(stored.contains("[...truncated"), "Stored content should carry the truncation marker")
    }
  }

  test("appendUiMessages preserves card marker content untruncated") {
    withStore { store =>
      val sid = "truncate-card"
      // A large card payload — the ___CARD_HTML___ marker must make it exempt
      val cardPayload =
        """___CARD_HTML___{"html":"<div>""" + ("y" * 100000) + """</div>","title":"big"}"""
      for
        _ <- store.createSession("Card Truncate Test")
        _ <- store.appendUiMessages(sid, List(toolMsg(cardPayload)))
        _ <- store.flushPendingUiWrites
        (page, _, _, _) <- store.getHistoryPage(sid, limit = 50, beforeIndex = None)
        stored = toolContent(page.head)
      yield
        // Must round-trip exactly so the frontend's JSON.parse of the payload works.
        assertEquals(stored, cardPayload, "Card content must be stored verbatim")
    }
  }

  test("appendUiMessages leaves small tool content untouched") {
    withStore { store =>
      val sid = "truncate-small"
      val small = "x" * 1000
      for
        _ <- store.createSession("Small Tool Test")
        _ <- store.appendUiMessages(sid, List(toolMsg(small)))
        _ <- store.flushPendingUiWrites
        (page, _, _, _) <- store.getHistoryPage(sid, limit = 50, beforeIndex = None)
      yield assertEquals(toolContent(page.head), small, "Content under the cap must be unchanged")
    }
  }

  // ===== Debounced write: cache coherence vs disk persistence (Fix 3) =====

  test("appendUiMessages is visible via getHistoryPage before flush (cache eager)") {
    withStore { store =>
      val sid = "debounce-cache"
      for
        _ <- store.createSession("Debounce Cache Test")
        _ <- store.appendUiMessages(sid, List(userMsg(1), userMsg(2)))
        // No flush — read straight from cache.
        (page, total, _, _) <- store.getHistoryPage(sid, limit = 50, beforeIndex = None)
      yield
        assertEquals(total, 2, "Cache must reflect appended messages immediately")
        assertEquals(page.length, 2)
    }
  }

  test("flushPendingUiWrites persists cache to disk") {
    // Use the underlying sessions dir so a second store can reload from disk
    // and prove the debounced write actually reached the file.
    val tmp = Files.createTempDirectory("nebflow-flush-test")
    val sessionsDir = os.Path(tmp.resolve("sessions"))
    val tasksDir = os.Path(tmp.resolve("tasks"))
    try
      val sid = "debounce-flush"
      val store1 = SessionStore(sessionsDir, tasksDir)
      store1.load.unsafeRunSync()
      val setup = for
        _ <- store1.createSession("Debounce Flush Test")
        _ <- store1.appendUiMessages(sid, List(userMsg(1), userMsg(2)))
        _ <- store1.flushPendingUiWrites
      yield ()
      setup.unsafeRunSync()

      // Fresh store instance — its cache is empty, so it must read the .ui.json
      // we just wrote to disk.
      val store2 = SessionStore(sessionsDir, tasksDir)
      store2.load.unsafeRunSync()
      val (page, total, _, _) =
        store2.getHistoryPage(sid, limit = 50, beforeIndex = None).unsafeRunSync()
      assertEquals(total, 2, "Flushed messages must be readable from disk by a fresh store")
      assertEquals(page.length, 2)
    finally
      if Files.exists(tmp) then
        Files.walk(tmp).sorted(java.util.Comparator.reverseOrder()).iterator().asScala.foreach(Files.deleteIfExists)
    end try
  }

  // ===== Message retention cap (Fix 5) =====

  test("appendUiMessages trims to retention cap, keeping the newest messages") {
    withStore { store =>
      val sid = "trim-cap"
      // Append beyond the cap in small batches so the trim runs repeatedly.
      // MaxStoredUiMessages is private; verify behavior by observing that the
      // total reported by getHistoryPage never exceeds the cap, and the newest
      // messages are the ones retained.
      for
        _ <- store.createSession("Trim Cap Test")
        _ <- (1 to 2400).toList.traverse_(i => store.appendUiMessages(sid, List(userMsg(i))))
        _ <- store.flushPendingUiWrites
        (page, total, offset, _) <- store.getHistoryPage(sid, limit = 50, beforeIndex = None)
      yield
        // Cap is 1600 (SessionStore.MaxStoredUiMessages): the search-coverage
        // batch (commit 30ce1e108, author complaint "search does not cover all
        // content") raised the default from 800 to 1600 and added the
        // -Dnebflow.session.maxStoredUiMessages escape hatch, because the FTS
        // index and the history replay read only from .ui.json — the trim was
        // the second "search doesn't find old messages" mechanism. The strict
        // equality is the regression guard for the duplication bug class: a
        // dirty-drain double-write (cached + persisted copies both surviving)
        // would land at exactly 2x the cap, never at the cap.
        assertEquals(total, 1600, "Retained message count must equal the cap exactly (not 2x — no double-write)")
        assertEquals(page.length, 50)
        // offset = total - limit = 1550, and the newest message is #2400.
        assertEquals(offset, 1550)
        assertEquals(userText(page.last), "User message 2400", "Newest message must be retained")
        assertEquals(userText(page.head), "User message 2351", "Page shows the newest 50 of the retained window")
      end for
    }
  }

  test("sessions under the retention cap are never trimmed") {
    withStore { store =>
      val sid = "trim-below-cap"
      for
        _ <- store.createSession("Below Cap Test")
        _ <- store.appendUiMessages(sid, (1 to 100).map(i => userMsg(i)).toList)
        _ <- store.flushPendingUiWrites
        (_, total, _, _) <- store.getHistoryPage(sid, limit = 50, beforeIndex = None)
      yield assertEquals(total, 100, "Sessions under the cap keep all messages")
    }
  }

  test("scanJsonArrayTailRanges handles empty, nested strings/brackets, and malformed JSON") {
    withStore { store =>
      IO {
        val utf8 = java.nio.charset.StandardCharsets.UTF_8
        assertEquals(store.scanJsonArrayTailRanges("[]".getBytes(utf8), 10).map(_._2), Some(0))
        assertEquals(store.scanJsonArrayTailRanges("  [ ] ".getBytes(utf8), 10).map(_._2), Some(0))
        val nested = """[{"t":"a,b}][\"c"},{"t":"x}"},{"t":"y"}]""".getBytes(utf8)
        val scanned = store.scanJsonArrayTailRanges(nested, 2)
        assert(scanned.isDefined)
        val (ranges, total) = scanned.get
        assertEquals(total, 3)
        assertEquals(ranges.length, 2)
        assertEquals(new String(nested, ranges(0)._1, ranges(0)._2 - ranges(0)._1, utf8), """{"t":"x}"}""")
        assertEquals(new String(nested, ranges(1)._1, ranges(1)._2 - ranges(1)._1, utf8), """{"t":"y"}""")
        assertEquals(store.scanJsonArrayTailRanges("""{"not":"array"}""".getBytes(utf8), 5), None)
        assertEquals(store.scanJsonArrayTailRanges("""[{"a":1},""".getBytes(utf8), 5), None)
      }
    }
  }

  test("cold tail-read getHistoryPage matches full load and bumps uiCacheRevision") {
    val tmp = Files.createTempDirectory("nebflow-tail-parity")
    val sessionsDir = os.Path(tmp.resolve("sessions"))
    val tasksDir = os.Path(tmp.resolve("tasks"))
    try
      val sid = "cold-tail-parity"
      val store1 = SessionStore(sessionsDir, tasksDir)
      store1.load.unsafeRunSync()
      store1.createSession("Tail Parity").unsafeRunSync()
      val msgs = (1 to 120).map { i =>
        UiMessage.User(s"""msg #$i with "quotes" and [brackets] {braces} \\ slash""")
      }.toList
      store1.appendUiMessages(sid, msgs).unsafeRunSync()
      store1.flushPendingUiWrites.unsafeRunSync()

      // Fresh store with empty in-memory cache
      val store2 = SessionStore(sessionsDir, tasksDir)
      store2.load.unsafeRunSync()
      val revBefore = store2.uiCacheRevision(sid).unsafeRunSync()
      assertEquals(revBefore, 0L)

      val (tailPage, tailTotal, tailOffset, tailHasMore) =
        store2.getHistoryPage(sid, limit = 20, beforeIndex = None).unsafeRunSync()
      val revAfter = store2.uiCacheRevision(sid).unsafeRunSync()
      assert(revAfter > 0L, "tail-read must establish a non-zero uiCacheRevision for WS frame caching")
      assertEquals(tailTotal, 120)
      assertEquals(tailOffset, 100)
      assertEquals(tailHasMore, true)
      assertEquals(tailPage.length, 20)
      assertEquals(userText(tailPage.head), userText(msgs(100)))
      assertEquals(userText(tailPage.last), userText(msgs(119)))

      // Scroll-up pagination after tail-read still returns exact older messages
      val (olderPage, olderTotal, olderOffset, olderHasMore) =
        store2.getHistoryPage(sid, limit = 20, beforeIndex = Some(tailOffset)).unsafeRunSync()
      assertEquals(olderTotal, 120)
      assertEquals(olderOffset, 80)
      assertEquals(olderHasMore, true)
      assertEquals(userText(olderPage.head), userText(msgs(80)))
      assertEquals(userText(olderPage.last), userText(msgs(99)))
    finally
      if Files.exists(tmp) then
        Files.walk(tmp).sorted(java.util.Comparator.reverseOrder()).iterator().asScala.foreach(Files.deleteIfExists)
  }

  test("continuous backward pagination with mixed tool/large messages reaches index 0 without false end") {
    withStore { store =>
      val sid = "continuous-backward-paging"
      val bigPayload = "X" * 8000
      val msgs: List[UiMessage] = (0 until 135).toList.map { i =>
        if i % 3 == 1 then UiMessage.Tool("Bash", s"tool-$i", s"out-$i-$bigPayload", isError = false)
        else if i % 3 == 2 then UiMessage.Ai(s"ai-$i")
        else UiMessage.User(s"user-$i")
      }
      for
        _ <- store.createSession("Continuous Paging")
        _ <- store.appendUiMessages(sid, msgs)
        collected <-
          def loop(before: Option[Int], acc: List[UiMessage], steps: Int): IO[(List[UiMessage], Int)] =
            assert(steps < 50, "Pagination loop exceeded safety bound")
            store.getHistoryPage(sid, limit = 25, beforeIndex = before, maxBytes = Some(30 * 1024)).flatMap {
              case (page, total, offset, hasMore) =>
                assertEquals(total, 135)
                assertEquals(hasMore, offset > 0, s"hasMore must equal offset > 0 (offset=$offset)")
                val nextAcc = page ++ acc
                if hasMore then loop(Some(offset), nextAcc, steps + 1)
                else IO.pure((nextAcc, offset))
            }
          loop(None, Nil, 0)
      yield
        val (allCollected, finalOffset) = collected
        assertEquals(finalOffset, 0)
        assertEquals(allCollected.size, 135, "All 135 messages must be collected without gaps or duplicates")
        assertEquals(allCollected.head, msgs.head)
        assertEquals(allCollected.last, msgs.last)
    }
  }

  test("beforeIndex > total clamps cleanly without falsely reporting hasMore=true on empty slice") {
    withStore { store =>
      val sid = "clamp-before-total"
      val msgs = (1 to 12).map(i => userMsg(i)).toList
      for
        _ <- store.createSession("Clamp Before")
        _ <- store.appendUiMessages(sid, msgs)
        (page, total, offset, hasMore) <- store.getHistoryPage(sid, limit = 50, beforeIndex = Some(100))
        (page1, _, offset1, hasMore1) <- store.getHistoryPage(sid, limit = 50, beforeIndex = Some(1))
        (page0, _, offset0, hasMore0) <- store.getHistoryPage(sid, limit = 50, beforeIndex = Some(0))
      yield
        assertEquals(total, 12)
        assertEquals(page.size, 12)
        assertEquals(offset, 0)
        assertEquals(hasMore, false)
        assertEquals(page1.size, 1)
        assertEquals(offset1, 0)
        assertEquals(hasMore1, false)
        assertEquals(page0.size, 0)
        assertEquals(offset0, 0)
        assertEquals(hasMore0, false)
    }
  }

  test("pagination over pages packed with tool/system/compaction messages keeps hasMore=true and advances cursor") {
    withStore { store =>
      val sid = "packed-invisible-page"
      val olderMsgs = (1 to 30).map(i => userMsg(i)).toList
      val invisiblePage = (31 to 80).map { i =>
        if i % 3 == 0 then
          UiMessage.System(
            "",
            Some("chat.compacted"),
            Some(io.circe.Json.obj("tokens" -> io.circe.Json.fromString(s"$i")))
          )
        else if i % 3 == 1 then
          UiMessage.System(
            "",
            Some("slash.skillActivated"),
            Some(io.circe.Json.obj("skillName" -> io.circe.Json.fromString(s"sk-$i")))
          )
        else UiMessage.Tool(s"Read($i)", s"read $i", s"content-$i", isError = false)
      }.toList
      val recentMsgs = (81 to 110).map(i => aiMsg(i)).toList
      val allMsgs = olderMsgs ++ invisiblePage ++ recentMsgs
      for
        _ <- store.createSession("Invisible Page")
        _ <- store.appendUiMessages(sid, allMsgs)
        collected <-
          def loop(before: Option[Int], acc: List[UiMessage], steps: Int): IO[(List[UiMessage], Int)] =
            assert(steps < 20, "Pagination loop exceeded safety bound")
            store.getHistoryPage(sid, limit = 30, beforeIndex = before).flatMap { case (page, total, offset, hasMore) =>
              assertEquals(total, 110)
              assertEquals(hasMore, offset > 0, s"hasMore must equal offset > 0 (offset=$offset)")
              before.foreach(b => assert(offset < b, s"offset ($offset) must strictly advance below before ($b)"))
              val nextAcc = page ++ acc
              if hasMore then loop(Some(offset), nextAcc, steps + 1)
              else IO.pure((nextAcc, offset))
            }
          loop(None, Nil, 0)
      yield
        val (allCollected, finalOffset) = collected
        assertEquals(finalOffset, 0)
        assertEquals(allCollected.size, 110)
        assertEquals(allCollected.head, allMsgs.head)
        assertEquals(allCollected.last, allMsgs.last)
    }
  }
end SessionStoreHistorySpec
