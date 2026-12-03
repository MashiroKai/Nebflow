package nebflow.core.browser

import io.circe.parser.parse
import munit.FunSuite

import java.nio.file.{Files, Path}
import java.util.Base64

import scala.util.Try

/*
 * BU P2 · 录制 WebM 契约（权威依据：vault 审计文档主线三（P2）「录制（可选）：CDP screencast
 * 转 WebM，任务回放存证用」；ZCode 对照「`tab.recording` 起停页签录像，产 WebM」；
 * 现状审计 §五#6 验证方法「任务回放产物」。）
 *
 * 钉死：
 *  1. 帧解析：screencastFrame 参数 → 帧；缺 data → None（心跳帧不产文件）。
 *  2. 画面流参数：jpeg/60/1280/1280/everyNth 1（与接管画面台同帽）。
 *  3. 编码参数：image2pipe mjpeg 入、libvpx、webm 出、标称帧率 4、realtime deadline。
 *  4. 补帧：恰 1 帧补 1（成 2 帧合法流）；0 帧不补（调用方显式报错，不产空视频）。
 *  5. 编码器解析：env 显式路径优先；PLAYWRIGHT_BROWSERS_PATH / %LOCALAPPDATA%/ms-playwright
 *     glob ffmpeg-*；缺命中回退 PATH `ffmpeg`（进程启动如实失败）。
 *  6. 帧文件名零填充；缓冲有界（超界=画面流窗口超限显式失败）。
 *  7. 惰性清扫：recordings 根下超 TTL 的崩溃残留目录在下次起录时清掉。
 *  8. 注册面：browser_record_* 两名进 TOOL_MAP/ALL_TOOLS/白名单，可信身份；动词面十六名。
 */
class BrowserRecordingSpec extends FunSuite:

  // E2E 含真实 Chrome 启动与 ffmpeg 编码，超出 munit 默认 30s；给全 spec 3 分钟上限（纯层用例毫秒级不受影响）。
  override def munitTimeout: scala.concurrent.duration.Duration = scala.concurrent.duration.Duration(3, "min")

  // ── 1. 帧解析 ──────────────────────────────────────────────────────

  test("帧解析：sessionId+data+metadata.timestamp 全参还原；缺 data 给 None；无 timestamp 给 None 刻") {
    val full = """{"sessionId":7,"data":"AAEC","metadata":{"timestamp":1234}}"""
    val f = BrowserRecording.parseScreencastFrame(parse(full).toOption.get)
    assertEquals(f.map(_.sessionId), Some(7))
    assertEquals(f.map(_.dataBase64), Some("AAEC"))
    assertEquals(f.flatMap(_.timestampMs), Some(1234L))
    assert(BrowserRecording.parseScreencastFrame(parse("""{"sessionId":7}""").toOption.get).isEmpty)
    assert(BrowserRecording.parseScreencastFrame(parse("""{"data":"AAEC"}""").toOption.get).isEmpty)
    val noTs = BrowserRecording.parseScreencastFrame(parse("""{"sessionId":1,"data":"AAEC"}""").toOption.get)
    assertEquals(noTs.flatMap(_.timestampMs), None)
  }

  // ── 2. 画面流参数 ──────────────────────────────────────────────────

  test("画面流参数：jpeg/60/1280/1280/everyNth1——与接管画面台同帽") {
    val c = BrowserRecording.startScreencastParams.hcursor
    assertEquals(c.get[String]("format").toOption, Some("jpeg"))
    assertEquals(c.get[Int]("quality").toOption, Some(60))
    assertEquals(c.get[Int]("maxWidth").toOption, Some(1280))
    assertEquals(c.get[Int]("maxHeight").toOption, Some(1280))
    assertEquals(c.get[Int]("everyNthFrame").toOption, Some(1))
  }

  // ── 3. 编码参数 ────────────────────────────────────────────────────

  test("编码参数：image2pipe mjpeg 入、libvpx、webm 出、标称帧率 4、输出路径在尾") {
    val args = BrowserRecording.ffmpegArgs(java.nio.file.Paths.get("o.webm"))
    def between(a: String, b: String): List[String] =
      args.dropWhile(_ != a).drop(1).takeWhile(_ != b)
    assertEquals(between("-i", "-c:v").headOption, Some("pipe:0"), "stdin image2pipe")
    assert(args.contains("libvpx"), args.mkString(" "))
    assert(args.contains("webm"), args.mkString(" "))
    assert(between("-framerate", "-c:v").headOption == Some("4"))
    assertEquals(args.last, "o.webm")
  }

  // ── 4. 补帧 ────────────────────────────────────────────────────────

  test("补帧：恰 1 帧补 1；0 帧不补（调用方显式报错不产空视频）；多帧不补") {
    assertEquals(BrowserRecording.padFrames(1), 1)
    assertEquals(BrowserRecording.padFrames(0), 0)
    assertEquals(BrowserRecording.padFrames(5), 0)
  }

  // ── 5. 编码器解析 ──────────────────────────────────────────────────

  test("编码器解析：env 显式路径优先；playwright 缓存 glob 命中；空目录回退 PATH ffmpeg") {
    val tmp = Files.createTempDirectory("brec-enc")
    val fake = tmp.resolve("ffmpeg-1234").resolve("ffmpeg-win64.exe")
    Files.createDirectories(fake.getParent)
    Files.writeString(fake, "x")
    try
      assertEquals(
        BrowserRecording
          .ffmpegExecutable(k => if k == "NEBFLOW_RECORDER_FFMPEG" then Some(fake.toString) else None, "Windows 11"),
        Some(fake),
        "env 显式路径最优先"
      )
      val viaCache =
        BrowserRecording.ffmpegExecutable(
          k => if k == "PLAYWRIGHT_BROWSERS_PATH" then Some(tmp.toString) else None,
          "Windows 11"
        )
      assertEquals(viaCache.map(_.toString), Some(fake.toString), "缓存 glob 命中")
      assertEquals(
        BrowserRecording.ffmpegExecutable(_ => None, "Windows 11").map(_.toString),
        Some("ffmpeg"),
        "无任何命中：回退 PATH 名"
      )
      val notAFile = tmp.resolve("nope.exe")
      assertEquals(
        BrowserRecording
          .ffmpegExecutable(k => if k == "NEBFLOW_RECORDER_FFMPEG" then Some(notAFile.toString) else None, "Linux")
          .map(_.toString),
        Some(notAFile.toString),
        "env 显式路径原样带出（存在性由 -version 探测如实报）"
      )
    finally BrowserRecording.deleteTree(tmp)
  }

  // ── 6. 帧文件名与缓冲 ──────────────────────────────────────────────

  test("帧文件名零填充；缓冲 offer/drainAll 保序；超界显式失败（画面流窗口超限）") {
    assertEquals(BrowserRecording.frameFileName(1), "frame000001.jpg")
    assertEquals(BrowserRecording.frameFileName(1234), "frame001234.jpg")
    val buf = new RecordingBuffer(bound = 2)
    buf.offer(1, "a")
    buf.offer(2, "b")
    intercept[IllegalStateException](buf.offer(3, "c"))
    assertEquals(buf.drainAll(), List(1 -> "a", 2 -> "b"))
    assertEquals(buf.size, 0)
    buf.offer(4, "d")
    assertEquals(buf.drainAll(), List(4 -> "d"), "排空后可复用")
  }

  // ── 7. 帧落盘 ──────────────────────────────────────────────────────

  test("帧落盘：合法 base64 写出对应字节；坏 base64 给 Left（不半写）") {
    val tmp = Files.createTempDirectory("brec-frame")
    try
      val b64 = Base64.getEncoder.encodeToString(Array[Byte](1, 2, 3))
      val p = BrowserRecording.writeFrame(tmp, 1, b64).fold(e => fail(e.toString), identity)
      assertEquals(Files.readAllBytes(p).toSeq, Seq[Byte](1, 2, 3))
      assert(BrowserRecording.writeFrame(tmp, 2, "!!!not-base64!!!").isLeft)
    finally BrowserRecording.deleteTree(tmp)
  }

  // ── 8. 惰性清扫 ────────────────────────────────────────────────────

  test("惰性清扫：超 TTL 残留目录删、新鲜目录留、非目录忽略") {
    val root = Files.createTempDirectory("brec-sweep")
    val oldDir = root.resolve("old-session")
    val newDir = root.resolve("new-session")
    Files.createDirectories(oldDir)
    Files.createDirectories(newDir)
    Files.writeString(root.resolve("stray.txt"), "x")
    Files.setLastModifiedTime(oldDir, java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis - 7200_000L))
    try
      BrowserRecording.sweepStale(root, System.currentTimeMillis(), 3600_000L)
      assert(!Files.exists(oldDir), "超 TTL 崩溃残留被清")
      assert(Files.exists(newDir), "新鲜目录保留")
      assert(Files.exists(root.resolve("stray.txt")), "非目录不动")
    finally BrowserRecording.deleteTree(root)
  }

  // ── 9. 回执 ────────────────────────────────────────────────────────

  test("回执：session/recording/frames/duration_ms/bytes/capped/note 字段齐") {
    val c = BrowserRecording.receipt("s", "C:/x/y.webm", 12, 3000L, 456L, capped = true, "note").hcursor
    assertEquals(c.get[String]("session").toOption, Some("s"))
    assertEquals(c.get[String]("recording").toOption, Some("C:/x/y.webm"))
    assertEquals(c.get[Int]("frames").toOption, Some(12))
    assertEquals(c.get[Long]("duration_ms").toOption, Some(3000L))
    assertEquals(c.get[Long]("bytes").toOption, Some(456L))
    assertEquals(c.get[Boolean]("capped").toOption, Some(true))
    assertEquals(c.get[String]("note").toOption, Some("note"))
  }

  // ── 10. 注册面 ─────────────────────────────────────────────────────

  test("注册面：browser_record_* 两名进 TOOL_MAP / ALL_TOOLS / 白名单，可信身份；动词面十六名") {
    import nebflow.core.tools.*
    List(nebflow.core.tools.BrowserRecordStartTool.Name, nebflow.core.tools.BrowserRecordStopTool.Name).foreach { n =>
      assert(ToolRegistry.TOOL_MAP.contains(n), s"$n in TOOL_MAP")
      assert(ToolRegistry.TOOL_MAP(n).requiresTrustedExecutionIdentity, s"$n trusted identity")
      assert(ToolRegistry.ALL_TOOLS.exists(_.name == n), s"$n in ALL_TOOLS")
      assert(nebflow.core.plugin.PluginRegistry.EngineToolWhitelist.contains(n), s"$n in engine whitelist")
    }
    assertEquals(BrowserVerbNames.All.size, 16, "动词面：九动词＋download_batch＋login＋tabs×3＋record×2 = 16")
  }

  // ── 11. 端到端（默认跳过；需 NEBFLOW_BROWSER_E2E=1 与本机 Chrome＋ffmpeg） ──

  test("E2E（需 nebflow.browser.e2e=1）：record_start → 画面变化 → record_stop → WebM 产物（EBML 头）") {
    assume(sys.props.contains("nebflow.browser.e2e"), "live Chrome e2e disabled (set -Dnebflow.browser.e2e=1)")
    val home = Files.createTempDirectory("brec-e2e")
    val html =
      "<html><head><title>brec</title></head><body>" +
        "<div id=d>0</div><script>let i=0;setInterval(()=>{document.getElementById('d').textContent=(i+=1)+''},120)</script></body></html>"
    val page = home.resolve("p.html")
    Files.writeString(page, html)
    try
      val opened = BrowserSessions.open("brec", Some(page.toUri.toString), home)
      assert(opened.contains("\"alive\" : true"), opened)
      val startReceipt = parse(BrowserSessions.recordStart("brec", home)).toOption.get.hcursor
      assertEquals(startReceipt.get[String]("state").toOption, Some("recording"))
      java.util.concurrent.locks.LockSupport.parkNanos(1_500_000_000L)
      val stopReceipt = parse(BrowserSessions.recordStop("brec", home)).toOption.get.hcursor
      val path =
        java.nio.file.Paths.get(stopReceipt.get[String]("recording").toOption.getOrElse(fail(stopReceipt.toString)))
      assert(Files.size(path) > 0, "产物非空")
      val head =
        val in = Files.newInputStream(path)
        try in.readNBytes(4)
        finally in.close()
      assertEquals(head.toList, List(0x1a.toByte, 0x45.toByte, 0xdf.toByte, 0xa3.toByte), "WebM=EBML 头")
      assert(stopReceipt.get[Int]("frames").toOption.exists(_ >= 1), stopReceipt.toString)
      BrowserSessions.close("brec", home)
    finally BrowserRecording.deleteTree(home)
  }

end BrowserRecordingSpec
