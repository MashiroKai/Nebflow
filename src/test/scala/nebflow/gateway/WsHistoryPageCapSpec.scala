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
        page <- store.getHistoryPage("bot-sess-pscube", limit = 50, beforeIndex = None, maxBytes = Some(2 * 1024 * 1024))
        (compacted, _, _) = WsSessionChatHandlers.compactHistoryMessagesForWs(page._1, page._3)
        _ = assert(
          compacted.head.hcursor.downField("fileChanges").downField("files").downN(0).downField("diffText").focus.isEmpty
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
