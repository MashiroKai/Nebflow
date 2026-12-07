package nebflow.gateway

import io.circe.Json
import io.circe.syntax.*
import munit.FunSuite
import nebflow.shared.UiMessage

import java.nio.charset.StandardCharsets.UTF_8

class WsHistoryPageCapSpec extends FunSuite:

  private val PortalMaxWsBytes = 4 * 1024 * 1024

  test("8.2MB fileChanges on UiMessage.User (pscube repro) compacts below 1 MiB while preserving text & file paths"):
    val hugeDiff = "a" * (8 * 1024 * 1024 + 200 * 1024)
    val fc = Json.obj(
      "nodeId" -> "node-1".asJson,
      "generatedAt" -> 1796633316642L.asJson,
      "root" -> "D:\\DOSTEL".asJson,
      "files" -> Json.arr(
        Json.obj(
          "path" -> "src/main/Detector.cc".asJson,
          "changeType" -> "modified".asJson,
          "added" -> 120.asJson,
          "removed" -> 5.asJson,
          "diff" -> hugeDiff.asJson
        )
      )
    )
    val msg: UiMessage = UiMessage.User(
      text = "请完成条型塑闪 Veto 间隙对比仿真研究",
      timestamp = 1796633316642L,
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
    assert(outBytes < WsSessionChatHandlers.MaxHistorySingleMessageBytes, s"expected <1MiB, got $outBytes")
    assert(outBytes < PortalMaxWsBytes, s"must stay below 4MiB Portal cap, got $outBytes")

    val cursor = compactedJson.head.hcursor
    assertEquals(cursor.get[String]("text").toOption, Some("请完成条型塑闪 Veto 间隙对比仿真研究"))
    val files = cursor.downField("fileChanges").downField("files").values.get.toList
    assertEquals(files.size, 1)
    assertEquals(files.head.hcursor.get[String]("path").toOption, Some("src/main/Detector.cc"))
    assertEquals(files.head.hcursor.get[Boolean]("diffTruncated").toOption, Some(true))
    assert(files.head.hcursor.downField("diff").focus.isEmpty)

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
