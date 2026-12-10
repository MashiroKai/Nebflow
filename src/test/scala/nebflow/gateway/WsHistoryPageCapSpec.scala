package nebflow.gateway

import cats.effect.IO
import io.circe.Json
import io.circe.syntax.*
import munit.CatsEffectSuite
import nebflow.core.{InjectionChannel, SessionStore}
import nebflow.shared.{PathUtil, UiMessage}

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files

class WsHistoryPageCapSpec extends CatsEffectSuite:

  private val PortalMaxWsBytes = 4 * 1024 * 1024

  test("8.2MB fileChanges diffText on UiMessage.User (pscube repro) strips diffText and stays lightweight"):
    val hugeDiff = "a" * (8 * 1024 * 1024 + 200 * 1024)
    val fc = Json.obj(
      "nodeId" -> "delegate-nebflow-6a743036".asJson,
      "generatedAt" -> 1796634750110L.asJson,
      "root" -> "D:\\projects\\PsCube".asJson,
      "files" -> Json.arr(
        Json.obj(
          "path" -> "01_数据输入/spectra-orbit.txt".asJson,
          "changeType" -> "added".asJson,
          "added" -> 1516.asJson,
          "removed" -> 0.asJson,
          "source" -> "git".asJson,
          "diffText" -> hugeDiff.asJson
        )
      )
    )
    val msg: UiMessage = UiMessage.User(
      text = "请完成条型塑闪 Veto 间隙对比仿真研究",
      timestamp = 1796634750110L,
      injected = true,
      fileChanges = Some(fc)
    )
    val rawBytes = msg.asJson.noSpaces.getBytes(UTF_8).length
    assert(rawBytes > 8 * 1024 * 1024, s"expected >8MB raw, got $rawBytes")

    val (compactedJson, keptMsgs, finalOffset) =
      WsSessionChatHandlers.compactHistoryMessagesForWs(List(msg), offset = 11)

    assertEquals(finalOffset, 11)
    assertEquals(keptMsgs.size, 1)
    assertEquals(compactedJson.size, 1)

    val outBytes = compactedJson.head.noSpaces.getBytes(UTF_8).length
    assert(outBytes < 4096, s"expected lightweight summary <4KB, got $outBytes")
    assert(outBytes < PortalMaxWsBytes, s"must stay below 4MiB Portal cap, got $outBytes")

    val cursor = compactedJson.head.hcursor
    assertEquals(cursor.get[String]("text").toOption, Some("请完成条型塑闪 Veto 间隙对比仿真研究"))
    assertEquals(cursor.downField("fileChanges").get[Boolean]("diffOmitted").toOption, Some(true))
    val files = cursor.downField("fileChanges").downField("files").values.get.toList
    assertEquals(files.size, 1)
    assertEquals(files.head.hcursor.get[String]("path").toOption, Some("01_数据输入/spectra-orbit.txt"))
    assertEquals(files.head.hcursor.get[Int]("added").toOption, Some(1516))
    assertEquals(files.head.hcursor.get[Boolean]("diffOmitted").toOption, Some(true))
    assert(files.head.hcursor.downField("diffText").focus.isEmpty)

  test("even small (<1MiB) fileChanges omits diffText by default on historyPage and InjectionChannel.frame"):
    val smallDiff = "@@ -1,2 +1,2 @@\n-old\n+new\n"
    val fc = Json.obj(
      "nodeId" -> "node-small".asJson,
      "generatedAt" -> 1796634750222L.asJson,
      "files" -> Json.arr(
        Json.obj(
          "path" -> "README.md".asJson,
          "changeType" -> "modified".asJson,
          "added" -> 1.asJson,
          "removed" -> 1.asJson,
          "diffText" -> smallDiff.asJson
        )
      )
    )
    val userRow = UiMessage.User(
      text = "done",
      timestamp = 1796634750222L,
      injected = true,
      fileChanges = Some(fc)
    )

    val (historyJson, _, _) = WsSessionChatHandlers.compactHistoryMessagesForWs(List(userRow), offset = 0)
    val hFiles = historyJson.head.hcursor.downField("fileChanges").downField("files").values.get.toList
    assert(hFiles.head.hcursor.downField("diffText").focus.isEmpty)
    assertEquals(hFiles.head.hcursor.get[Boolean]("diffOmitted").toOption, Some(true))

    val liveFrame = InjectionChannel.frame("sess-1", userRow)
    val lFiles = liveFrame.hcursor.downField("fileChanges").downField("files").values.get.toList
    assert(lFiles.head.hcursor.downField("diffText").focus.isEmpty)
    assertEquals(lFiles.head.hcursor.get[Boolean]("diffOmitted").toOption, Some(true))

  test("SessionRoutes.queryFileChanges fetches full diffText on demand from .ui.json and returns 404 when missing"):
    val savedRoot = PathUtil.dataRoot
    val tmpDir = Files.createTempDirectory("nb-fc-ondemand")
    PathUtil.setDataRoot(os.Path(tmpDir, os.pwd))
    try
      val fullDiff = "@@ -1,3 +1,4 @@\n line1\n+added-line\n line2\n"
      val fc = Json.obj(
        "nodeId" -> "delegate-nebflow-6a743036".asJson,
        "generatedAt" -> 1796634750110L.asJson,
        "root" -> "D:\\projects\\PsCube".asJson,
        "files" -> Json.arr(
          Json.obj(
            "path" -> "src/main.cc".asJson,
            "changeType" -> "modified".asJson,
            "added" -> 1.asJson,
            "removed" -> 0.asJson,
            "diffText" -> fullDiff.asJson
          )
        )
      )
      val userRow: UiMessage = UiMessage.User(
        text = "task done",
        timestamp = 1796634750110L,
        injected = true,
        fileChanges = Some(fc)
      )
      val root = os.Path(tmpDir, os.pwd)
      (for
        store <- IO(new SessionStore(root / "sessions", root / "tasks"))
        _ <- store.appendUiMessages("bot-sess-pscube", List(userRow))
        // Default historyPage strips diffText even though disk has it
        page <- store.getHistoryPage(
          "bot-sess-pscube",
          limit = 50,
          beforeIndex = None,
          maxBytes = Some(2 * 1024 * 1024)
        )
        (compacted, _, _) = WsSessionChatHandlers.compactHistoryMessagesForWs(page._1, page._3)
        _ = assert(
          compacted.head.hcursor
            .downField("fileChanges")
            .downField("files")
            .downN(0)
            .downField("diffText")
            .focus
            .isEmpty
        )
        // On-demand query returns full diffText
        found <- SessionRoutes.queryFileChanges(
          store,
          "bot-sess-pscube",
          pathOpt = Some("src/main.cc"),
          nodeIdOpt = Some("delegate-nebflow-6a743036"),
          generatedAtOpt = Some(1796634750110L),
          timestampOpt = Some(1796634750110L)
        )
        _ = assert(found.isRight, s"expected Right, got $found")
        _ = assertEquals(
          found.toOption.get.hcursor.downField("file").get[String]("diffText").toOption,
          Some(fullDiff)
        )
        // Missing file returns clear Left error
        missingFile <- SessionRoutes.queryFileChanges(
          store,
          "bot-sess-pscube",
          pathOpt = Some("nonexistent.txt"),
          nodeIdOpt = Some("delegate-nebflow-6a743036"),
          generatedAtOpt = None,
          timestampOpt = None
        )
        _ = assert(missingFile.isLeft)
        _ = assertEquals(missingFile.left.toOption.get.hcursor.get[Boolean]("found").toOption, Some(false))
        // Missing session returns clear Left error
        missingSess <- SessionRoutes.queryFileChanges(
          store,
          "no-such-session",
          pathOpt = Some("src/main.cc"),
          nodeIdOpt = None,
          generatedAtOpt = None,
          timestampOpt = None
        )
        _ = assert(missingSess.isLeft)
        _ = assertEquals(missingSess.left.toOption.get.hcursor.get[Boolean]("found").toOption, Some(false))
      yield ())
    finally
      PathUtil.setDataRoot(savedRoot)
      os.remove.all(os.Path(tmpDir, os.pwd))

  test("oversized text message is safely truncated in UTF-8 below MaxHistorySingleMessageBytes"):
    val hugeText = "中" * (600 * 1024) // ~1.8 MB UTF-8
    val msg = UiMessage.Ai(text = hugeText, timestamp = 1796633316642L)
    val (compactedJson, _, _) = WsSessionChatHandlers.compactHistoryMessagesForWs(List(msg), offset = 0)
    val outBytes = compactedJson.head.noSpaces.getBytes(UTF_8).length
    assert(outBytes <= WsSessionChatHandlers.MaxHistorySingleMessageBytes, s"expected <=1MiB, got $outBytes")
    val txt = compactedJson.head.hcursor.get[String]("text").toOption.getOrElse("")
    assert(txt.endsWith("[truncated for WebSocket frame size]"))

  test("multi-message page exceeding MaxHistoryPageFrameBytes trims oldest and advances offset"):
    // 5 messages each ~800 KB -> 4 MB total > 3 MiB MaxHistoryPageFrameBytes
    val chunk = "x" * (800 * 1024)
    val msgs = (0 until 5).toList.map(i => UiMessage.Ai(text = s"$i:$chunk", timestamp = 1000L + i))
    val (compactedJson, keptMsgs, finalOffset) =
      WsSessionChatHandlers.compactHistoryMessagesForWs(msgs, offset = 10)
    assertEquals(keptMsgs.size, 3)
    assertEquals(compactedJson.size, 3)
    assertEquals(finalOffset, 12)
    val totalBytes = compactedJson.asJson.noSpaces.getBytes(UTF_8).length
    assert(totalBytes < PortalMaxWsBytes, s"expected <4MiB, got $totalBytes")

  test(
    "large 8.2MB .ui.json warm history cache hits in <20ms, supports knownFingerprint unchanged fast-path, and invalidates on append"
  ):
    val savedRoot = PathUtil.dataRoot
    val tmpDir = Files.createTempDirectory("nb-history-cache-perf")
    PathUtil.setDataRoot(os.Path(tmpDir, os.pwd))
    val hugeDiff = "d" * (8 * 1024 * 1024 + 200 * 1024)
    val fc = Json.obj(
      "nodeId" -> "delegate-pscube".asJson,
      "generatedAt" -> 1796634750110L.asJson,
      "files" -> Json.arr(
        Json.obj(
          "path" -> "01_data/orbit.txt".asJson,
          "changeType" -> "added".asJson,
          "added" -> 1500.asJson,
          "removed" -> 0.asJson,
          "diffText" -> hugeDiff.asJson
        )
      )
    )
    val bigUser = UiMessage.User("run sim", timestamp = 1796634750110L, injected = true, fileChanges = Some(fc))
    val tailMsgs = (1 to 49).toList.map(i => UiMessage.Ai(text = s"reply-$i", timestamp = 1796634750110L + i))
    val allMsgs = bigUser :: tailMsgs
    val root = os.Path(tmpDir, os.pwd)
    val sid = "bot-sess-pscube-perf"
    // Write 8.2MB+ .ui.json directly to disk so we test cold-read -> warm-cache transition
    os.makeDir.all(root / "sessions")
    os.write.over(root / "sessions" / s"$sid.ui.json", allMsgs.asJson.noSpaces)
    (for
      store <- IO(new SessionStore(root / "sessions", root / "tasks"))
      // Cold fetch (populates SessionStore uiCacheState + WsSessionChatHandlers wsHistoryPageCache)
      coldFrame <- WsSessionChatHandlers.fetchHistoryPageFrame(
        store,
        sid,
        limit = 50,
        beforeIndex = None,
        effectiveMaxBytes = 2 * 1024 * 1024,
        knownFingerprint = None
      )
      fp = coldFrame.hcursor.downField("pageFingerprint").focus.get
      _ = assertEquals(coldFrame.hcursor.get[Int]("total").toOption, Some(50))
      _ = assertEquals(coldFrame.hcursor.downField("messages").values.map(_.size), Some(50))

      // Warm fetch (without knownFingerprint) must hit cache in < 20ms
      t0 = System.nanoTime()
      warmFrame <- WsSessionChatHandlers.fetchHistoryPageFrame(
        store,
        sid,
        limit = 50,
        beforeIndex = None,
        effectiveMaxBytes = 2 * 1024 * 1024,
        knownFingerprint = None
      )
      warmMs = (System.nanoTime() - t0) / 1e6
      _ = assert(warmMs < 20.0, s"expected warm cache hit <20ms, got ${warmMs}ms")
      _ = assertEquals(warmFrame.hcursor.downField("pageFingerprint").focus, Some(fp))

      // Warm fetch WITH matching knownFingerprint returns tiny unchanged=true frame in < 20ms
      t1 = System.nanoTime()
      unchangedFrame <- WsSessionChatHandlers.fetchHistoryPageFrame(
        store,
        sid,
        limit = 50,
        beforeIndex = None,
        effectiveMaxBytes = 2 * 1024 * 1024,
        knownFingerprint = Some(fp)
      )
      unchangedMs = (System.nanoTime() - t1) / 1e6
      _ = assert(unchangedMs < 20.0, s"expected unchanged fast-path <20ms, got ${unchangedMs}ms")
      _ = assertEquals(unchangedFrame.hcursor.get[Boolean]("unchanged").toOption, Some(true))
      _ = assert(unchangedFrame.hcursor.downField("messages").focus.isEmpty)

      // Incremental append invalidates cache revision; old knownFingerprint must return full updated page
      _ <- store.appendUiMessages(sid, List(UiMessage.Ai("new-turn", timestamp = 1796634759999L)))
      afterAppend <- WsSessionChatHandlers.fetchHistoryPageFrame(
        store,
        sid,
        limit = 50,
        beforeIndex = None,
        effectiveMaxBytes = 2 * 1024 * 1024,
        knownFingerprint = Some(fp)
      )
      _ = assert(afterAppend.hcursor.get[Boolean]("unchanged").toOption.isEmpty)
      _ = assertEquals(afterAppend.hcursor.get[Int]("total").toOption, Some(51))
    yield ()).guarantee(IO.blocking {
      PathUtil.setDataRoot(savedRoot)
      os.remove.all(os.Path(tmpDir, os.pwd))
    })

  test("concurrent cold-read getHistoryPage shares singleflight load cleanly"):
    val savedRoot = PathUtil.dataRoot
    val tmpDir = Files.createTempDirectory("nb-history-singleflight")
    PathUtil.setDataRoot(os.Path(tmpDir, os.pwd))
    val root = os.Path(tmpDir, os.pwd)
    val sid = "cold-singleflight"
    val msgs: List[UiMessage] = (1 to 30).toList.map(i => UiMessage.Ai(text = s"msg-$i", timestamp = 1000L + i))
    os.makeDir.all(root / "sessions")
    os.write.over(root / "sessions" / s"$sid.ui.json", msgs.asJson.noSpaces)
    import cats.syntax.parallel.*
    (for
      store <- IO(new SessionStore(root / "sessions", root / "tasks"))
      pages <- (1 to 8).toList.parTraverse(_ => store.getHistoryPage(sid, limit = 50, beforeIndex = None))
      _ = pages.foreach { case (p, total, offset, hasMore) =>
        assertEquals(total, 30)
        assertEquals(offset, 0)
        assertEquals(hasMore, false)
        assertEquals(p.size, 30)
      }
      rev <- store.uiCacheRevision(sid)
      _ = assert(rev >= 1L)
    yield ()).guarantee(IO.blocking {
      PathUtil.setDataRoot(savedRoot)
      os.remove.all(os.Path(tmpDir, os.pwd))
    })

  test("bg-agent effectiveMaxBytes=80KiB compacts 500KiB tool output on historyPage WS projection"):
    val savedRoot = PathUtil.dataRoot
    val tmpDir = Files.createTempDirectory("nb-history-bgagent-cap")
    PathUtil.setDataRoot(os.Path(tmpDir, os.pwd))
    val root = os.Path(tmpDir, os.pwd)
    val sid = "delegate-bg-cap-test"
    val hugeToolOut = "line-payload-" * (40 * 1024) // ~520 KB
    val msgs: List[UiMessage] = List(
      UiMessage.User("dispatch brief", timestamp = 1000L, injected = true),
      UiMessage.Tool(
        label = "Bash(long.sh)",
        summary = "cat huge.log",
        content = hugeToolOut,
        isError = false,
        input = """{"command":"cat huge.log"}"""
      )
    )
    os.makeDir.all(root / "sessions")
    os.write.over(root / "sessions" / s"$sid.ui.json", msgs.asJson.noSpaces)
    (for
      store <- IO(new SessionStore(root / "sessions", root / "tasks"))
      frame <- WsSessionChatHandlers.fetchHistoryPageFrame(
        store,
        sid,
        limit = 30,
        beforeIndex = None,
        effectiveMaxBytes = 80 * 1024,
        knownFingerprint = None
      )
      frameBytes = frame.noSpaces.getBytes(UTF_8).length
      _ = assert(frameBytes <= 112 * 1024, s"expected <=112KiB WS frame, got $frameBytes")
      lastContent = frame.hcursor
        .downField("messages")
        .downArray
        .right
        .get[String]("content")
        .toOption
        .orElse(frame.hcursor.downField("messages").downArray.get[String]("content").toOption)
        .getOrElse("")
      _ = assert(
        lastContent.endsWith("[truncated for WebSocket frame size]"),
        s"expected truncated content suffix, got tail=${lastContent.takeRight(60)}"
      )
    yield ()).guarantee(IO.blocking {
      PathUtil.setDataRoot(savedRoot)
      os.remove.all(os.Path(tmpDir, os.pwd))
    })
