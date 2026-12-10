package nebflow.core.desktop

import cats.effect.IO
import cats.syntax.all.*
import munit.FunSuite

import java.nio.charset.StandardCharsets
import java.util.Base64

/**
 * cu-windows-observe（2026-12-02）· Windows 观测腿契约。
 *
 * 钉死：
 *  1. 纯解析：Windows 腿输出行（app\ttitle\tx\ty\tw\th / name\tpid / device\tWxH\tprimary）
 *     经 DesktopPolicy 既有解析器 + 宿主剔除过滤（与 macOS 腿同款语义）——宿主剔除负控在
 *     Windows 腿同样生效（设计稿拆批 A 的负控项）。
 *  2. 红线（静态）：观测腿脚本不含任何写类原语（SendKeys/SendInput/mouse_event/SetCursorPos/
 *     Set-Clipboard/SendWait/SetForegroundWindow）；Start-Process 只出现在 open 腿。
 *  3. 编码纪律：-EncodedCommand = base64(UTF-16LE)，脚本带 UTF-8 控制台前缀（设计稿 §八.4）。
 *  4. 只读探针（本机 Windows，assume 门）：接口可加载、顶层窗口清单可列（设计稿批同款口径）。
 *     截图/剪贴板/启动属真实桌面访问，不进测试（留待实测批）。
 */
class DesktopObserveWindowsSpec extends FunSuite:

  // ══════════ 1. 纯解析 + 宿主剔除（两腿同款语义） ══════════

  test("Windows 应用行解析 + 宿主剔除：宿主进程行零泄漏（负控）") {
    val raw = "notepad\t101\njava\t202\nsbt\t303\nNebFlow Engine\t404\nchrome\t505\nbadline\nnopid\tx"
    val rows = DesktopObserveWindows.parseApps(raw)
    assertEquals(rows.map(_.name), List("notepad", "chrome"))
    assertEquals(rows.map(_.pid), List(101L, 505L))
  }

  test("Windows 窗口行解析 + 宿主剔除 + 应用过滤：坏行跳过，宿主窗口零泄漏") {
    val raw =
      "notepad\tDoc\t10\t20\t300\t400\n" +
        "java\tHost Console\t0\t0\t800\t600\n" +
        "mspaint\tuntitled\t-8\t-8\t100\t100\n" +
        "one\ttoo\tfew\n" +
        "chrome\tx\ty\t0\t0\tw" // 坏坐标整行跳过
    val rows = DesktopObserveWindows.parseWindows(raw, None)
    assertEquals(rows.map(_.app), List("notepad", "mspaint"))
    assertEquals(rows(1).x, -8)
    val filtered = DesktopObserveWindows.parseWindows(raw, Some("Notepad"))
    assertEquals(filtered.map(_.app), List("notepad"))
  }

  test("Windows 显示器行解析：主屏标记与坏行跳过") {
    val rows =
      DesktopObserveWindows.parseDisplays("\\\\.\\DISPLAY1\t1920x1080\tTrue\n\\\\.\\DISPLAY2\t1280x1024\tFalse\nbad")
    assertEquals(rows.size, 2)
    assert(rows.head.primary)
    assert(!rows(1).primary)
    assertEquals(rows.head.resolution, "1920x1080")
  }

  // ══════════ 2. 红线（静态）：观测腿脚本无写类原语 ══════════

  private val writePrimitives =
    List(
      "SendKeys",
      "SendInput",
      "SendWait",
      "mouse_event",
      "SetCursorPos",
      "Set-Clipboard",
      "SetForegroundWindow",
      "keybd_event"
    )

  test("红线：list_apps/list_windows/displays/clipboard 脚本不含任何写类原语") {
    val scripts = List(
      "ListAppsScript" -> DesktopObserveWindows.ListAppsScript,
      "ListWindowsScript" -> DesktopObserveWindows.ListWindowsScript,
      "DisplaysScript" -> DesktopObserveWindows.DisplaysScript,
      "ClipboardScript" -> DesktopObserveWindows.ClipboardScript
    )
    scripts.foreach { case (name, s) =>
      writePrimitives.foreach { p =>
        assert(!s.contains(p), s"$name script must not contain write primitive `$p`")
      }
    }
  }

  test("红线：Start-Process 只在 open 腿；截图脚本只含 CopyFromScreen 读取面") {
    assert(DesktopObserveWindows.openScript("calc").contains("Start-Process"))
    val shot = DesktopObserveWindows.screenshotScript(0, 0, 10, 10, "C:\\x\\y.png")
    writePrimitives.foreach { p =>
      assert(!shot.contains(p), s"screenshot script must not contain write primitive `$p`")
    }
    assert(!shot.contains("Start-Process"))
    assert(shot.contains("CopyFromScreen"))
  }

  // ══════════ 3. 编码纪律 ══════════

  test("EncodedCommand = base64(UTF-16LE)；脚本带 UTF-8 控制台前缀") {
    val enc = DesktopObserveWindows.encodedCommand("abc")
    assertEquals(
      new String(Base64.getDecoder.decode(enc), StandardCharsets.UTF_16LE),
      "abc"
    )
    val cmd = DesktopObserveWindows.commandLine("abc", sta = false)
    assertEquals(cmd.take(3), List("powershell", "-NoProfile", "-NonInteractive"))
    assert(cmd.contains("-EncodedCommand"))
    val decoded =
      new String(Base64.getDecoder.decode(cmd.last), StandardCharsets.UTF_16LE)
    assert(decoded.startsWith(DesktopObserveWindows.ScriptPreamble), "UTF-8 console preamble missing")
    assert(decoded.endsWith("abc"))
    val sta = DesktopObserveWindows.commandLine("abc", sta = true)
    assert(sta.contains("-STA"), "clipboard leg must run STA")
  }

  // ══════════ 4. 只读探针（本机 Windows；截图/剪贴板/启动不进测试） ══════════

  private lazy val onWindows: Boolean =
    sys.props("os.name") != null && sys.props("os.name").toLowerCase.contains("windows")

  test("平台分派：本机（Windows）六动词入口走 Windows 腿") {
    assume(onWindows, "platform dispatch probe needs Windows host")
    assert(DesktopObserve.isWindows)
    assert(!DesktopObserve.isMac)
  }

  test("只读探针：Get-Process 应用清单可列，宿主进程零泄漏") {
    assume(onWindows, "list_apps probe needs Windows host")
    DesktopObserve.listApps.map {
      case Left(e) => fail(s"listApps failed: $e")
      case Right(apps) =>
        val leak = apps.filter(a => DesktopPolicy.isHostName(a.name))
        assert(leak.isEmpty, s"host processes leaked: $leak")
    }
  }

  test("只读探针：UIA 程序集可加载、顶层窗口清单可列，宿主窗口零泄漏") {
    assume(onWindows, "list_windows probe needs Windows host")
    DesktopObserve.listWindows(None).map {
      case Left(e) => fail(s"listWindows failed: $e")
      case Right(ws) =>
        val leak = ws.filter(w => DesktopPolicy.isHostName(w.app))
        assert(leak.isEmpty, s"host windows leaked: $leak")
    }
  }

  test("只读探针：显示器清单可列") {
    assume(onWindows, "displays probe needs Windows host")
    DesktopObserve.displays.map {
      case Left(e) => fail(s"displays failed: $e")
      case Right(out) => assert(out.trim.nonEmpty, "no display rows parsed")
    }
  }

  // ══════════ 5. CU M2: R2 窗口身份 + PrintWindow 隔离捕获（零 CopyFromScreen） ══════════

  test("CU M2: parseWindowsWithId 解析 hwnd/pid/startTime 与 targetKey，并剔除宿主进程") {
    val raw =
      "notepad\tDoc A\t1048576\t1234\t1700000000000\t10\t20\t800\t600\n" +
        "java\tHost\t2097152\t5678\t1700000000001\t0\t0\t400\t300\n" +
        "stand\tStand UI\t3145728\t9999\t1700000000002\t0\t0\t400\t300\n" +
        "mspaint\tCanvas\t0\t123\t1700000000003\t0\t0\t100\t100\n" + // hwnd=0 跳过
        "calc\tCalculator\t4194304\t4321\t1700000000004\t50\t60\t0\t300\n" // w=0 跳过
    val rows = DesktopObserveWindows.parseWindowsWithId(raw)
    assertEquals(rows.size, 1)
    val r = rows.head
    assertEquals(r.app, "notepad")
    assertEquals(r.title, "Doc A")
    assertEquals(r.hwnd, 1048576L)
    assertEquals(r.pid, 1234L)
    assertEquals(r.processStartTimeMs, 1700000000000L)
    assertEquals(r.targetKey, "hwnd:100000:pid:1234:start:1700000000000")
  }

  test("CU M2 红线（R8）：窗口隔离捕获脚本严格使用 PrintWindow，绝不含 CopyFromScreen 或写原语") {
    val m2Scripts = List(
      "ListWindowsWithIdScript" -> DesktopObserveWindows.ListWindowsWithIdScript,
      "probeWindowScript" -> DesktopObserveWindows.probeWindowScript(100L, 200L, 300L),
      "captureWindowScript" -> DesktopObserveWindows.captureWindowScript(100L, 200L, 300L),
      "WindowStreamWorkerScript" -> DesktopObserveWindows.WindowStreamWorkerScript
    )
    m2Scripts.foreach { case (name, s) =>
      assert(!s.contains("CopyFromScreen"), s"$name must NEVER fall back to CopyFromScreen (R8)")
      writePrimitives.foreach { p =>
        assert(!s.contains(p), s"$name must not contain write primitive `$p`")
      }
    }
    assert(DesktopObserveWindows.captureWindowScript(100L, 200L, 300L).contains("PrintWindow"))
    assert(DesktopObserveWindows.WindowStreamWorkerScript.contains("PrintWindow"))
  }

  test("CU M2: parseCaptureOutput 解析成功帧与显式隔离失败码") {
    val ok = DesktopObserveWindows.parseCaptureOutput("OK:800:600:AQID", 12345L)
    assertEquals(ok, Right(DesktopObserveWindows.CapturedWindowFrame(800, 600, "AQID", 12345L)))
    assertEquals(
      DesktopObserveWindows.parseCaptureOutput("ERR:ISOLATED_CAPTURE_UNAVAILABLE", 1L),
      Left("ISOLATED_CAPTURE_UNAVAILABLE")
    )
    assertEquals(DesktopObserveWindows.parseCaptureOutput("ERR:TARGET_GONE", 1L), Left("TARGET_GONE"))
    assertEquals(DesktopObserveWindows.parseCaptureOutput("ERR:GENERATION_MISMATCH", 1L), Left("GENERATION_MISMATCH"))
    assertEquals(DesktopObserveWindows.parseCaptureOutput("garbage", 1L), Left("ISOLATED_CAPTURE_UNAVAILABLE"))
  }

  test("CU M2 探针：本机 Windows listWindowsWithId 可列，宿主进程零泄漏") {
    assume(onWindows, "listWindowsWithId probe needs Windows host")
    DesktopObserveWindows.listWindowsWithId.map {
      case Left(e) => fail(s"listWindowsWithId failed: $e")
      case Right(ws) =>
        val leak = ws.filter(w => DesktopPolicy.isHostName(w.app))
        assert(leak.isEmpty, s"host windows leaked: $leak")
        assert(ws.forall(w => w.hwnd != 0L && w.pid > 0L && w.processStartTimeMs > 0L))
    }
  }

end DesktopObserveWindowsSpec
