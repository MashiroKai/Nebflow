package nebflow.core.desktop

import cats.effect.IO
import nebflow.shared.PathUtil

import java.io.{BufferedReader, BufferedWriter, InputStreamReader, OutputStreamWriter}
import java.nio.charset.StandardCharsets
import java.util.Base64

/* ═══════════════════════════════════════════════════════════════════════════
 * cu-windows-observe（2026-12-02）· 桌面观测执行层 Windows 腿（只读）
 *
 * 选型（设计稿 §三，作者 12-02 01:58 全按推荐点头）：PowerShell 5.1 + .NET——
 *   list_apps    = Get-Process（有主窗口的进程：name+pid）
 *   list_windows = UIAutomationClient 根元素子树窗口枚举（Name/ProcessId/Rect）
 *   screenshot   = System.Drawing CopyFromScreen 区域拷贝（落 captures 目录）
 *   clipboard    = Get-Clipboard（-STA 单线程套间）
 *   open         = Start-Process（Windows 无 open -g 等价物，激活语义差异见工具描述）
 *   displays     = System.Windows.Forms.Screen.AllScreens
 *
 * 与 macOS 腿同构：子进程收编（DesktopObserve.exec，15s 超时、失败不重试）；
 * 输出格式与 DesktopPolicy 既有解析器逐字段同形（app\ttitle\tx\ty\tw\th / name\tpid），
 * 宿主名单剔除沿用同一 DesktopPolicy.isHostName 过滤。
 *
 * 编码纪律（设计稿 §八.4）：PowerShell 5.1 控制台重定向下中文可能乱码——每个脚本
 * 先设 [Console]::OutputEncoding=UTF8，命令行经 -EncodedCommand（UTF-16LE base64）
 * 传入，零引号转义面。
 *
 * 红线：本模块与 macOS 腿同款——不含任何写类输入（无点击/键入/窗口几何/AX 写）。
 * open 的 Start-Process 是观测面既有「唯一改变系统状态的动词」的 Windows 对应腿。
 * 宿主拒绝在工具层与执行体层双重前置不变。
 * ═══════════════════════════════════════════════════════════════════════════ */
object DesktopObserveWindows:

  /** PowerShell 编码纪律的公共前缀：UTF-8 控制台输出 + 静默非致命错误（只读查询的空结果不算故障）。 */
  val ScriptPreamble: String =
    "[Console]::OutputEncoding=[System.Text.Encoding]::UTF8; $ErrorActionPreference='SilentlyContinue'; "

  /** 脚本 → base64(UTF-16LE)，经 powershell -EncodedCommand 执行（无引号转义面）。 */
  def encodedCommand(script: String): String =
    Base64.getEncoder.encodeToString(script.getBytes(StandardCharsets.UTF_16LE))

  /** PowerShell 命令行（-NoProfile -NonInteractive；sta=true 加 -STA，剪贴板腿用）。 */
  def commandLine(script: String, sta: Boolean = false): List[String] =
    List("powershell", "-NoProfile", "-NonInteractive") ++
      (if sta then List("-STA") else Nil) ++
      List("-EncodedCommand", encodedCommand(ScriptPreamble + script))

  // ── 六动词脚本（全部只读；与 macOS 腿的 osascript 脚本同地位） ──────────────

  /** Get-Process 有主窗口进程：`name\tpid`（DesktopPolicy.parseAppLines 同形）。格式串用 PS 双引号（`t 展开）。 */
  val ListAppsScript: String =
    "Get-Process | Where-Object { $_.MainWindowHandle -ne 0 } | " +
      "ForEach-Object { \"{0}`t{1}\" -f $_.ProcessName, $_.Id }"

  /** UIA 根元素子树顶层窗口：`app\ttitle\tx\ty\tw\th`（DesktopPolicy.parseWindowLines 同形）。 */
  val ListWindowsScript: String =
    """Add-Type -AssemblyName UIAutomationClient,UIAutomationTypes;
      |$root=[Windows.Automation.AutomationElement]::RootElement;
      |$cond=New-Object Windows.Automation.PropertyCondition([Windows.Automation.AutomationElement]::ControlTypeProperty,[Windows.Automation.ControlType]::Window);
      |$ws=$root.FindAll([Windows.Automation.TreeScope]::Children,$cond);
      |foreach($w in $ws){ $c=$w.Current; $r=$c.BoundingRectangle;
      |  $p=Get-Process -Id $c.ProcessId;
      |  $app=if($p){ $p.ProcessName } else { '' };
      |  $title=($c.Name -replace "[`t`r`n]",' ');
      |  "{0}`t{1}`t{2}`t{3}`t{4}`t{5}" -f $app,$title,[int]$r.X,[int]$r.Y,[int]$r.Width,[int]$r.Height }""".stripMargin

  /** 区域截图（x,y,w,h 为引擎侧已校验整数；落 captures 目录）。PS 变量经 $$ 转义（s 插值）。 */
  def screenshotScript(x: Int, y: Int, w: Int, h: Int, out: String): String =
    s"""Add-Type -AssemblyName System.Drawing;
       |Add-Type -AssemblyName System.Windows.Forms;
       |$$bmp=New-Object System.Drawing.Bitmap($w,$h);
       |$$g=[System.Drawing.Graphics]::FromImage($$bmp);
       |$$g.CopyFromScreen($x,$y,0,0,(New-Object System.Drawing.Size($w,$h)));
       |$$bmp.Save('$out',[System.Drawing.Imaging.ImageFormat]::Png)""".stripMargin

  /** 显示器清单：`device\tWxH\tprimary`。格式串用 PS 双引号（`t 只在双引号串里展开）。 */
  val DisplaysScript: String =
    """Add-Type -AssemblyName System.Windows.Forms;
      |[System.Windows.Forms.Screen]::AllScreens | ForEach-Object {
      |  $b=$_.Bounds; "{0}`t{1}x{2}`t{3}" -f $_.DeviceName,$b.Width,$b.Height,$_.Primary }""".stripMargin

  /** 剪贴板读取（-STA；输出由 DesktopPolicy.capClipboard 截断）。 */
  val ClipboardScript: String = "Get-Clipboard -Raw"

  /** 后台启动近似（Start-Process；无 open -g 等价物，见 DesktopOpenTool 描述）。 */
  def openScript(app: String): String = s"Start-Process -FilePath '$app'"

  // ── 解析（纯函数，可单测）：与执行体层宿主剔除绑定在同一处 ────────────────

  /** 应用行解析 + 宿主剔除（与 macOS 腿 listApps 的过滤表达式逐字同款）。 */
  def parseApps(text: String): List[DesktopPolicy.AppRow] =
    DesktopPolicy.parseAppLines(text).filterNot(a => DesktopPolicy.isHostName(a.name))

  /** 窗口行解析 + 宿主剔除 + 应用过滤（与 macOS 腿 listWindows 的过滤链同款）。 */
  def parseWindows(text: String, appFilter: Option[String]): List[DesktopPolicy.WindowRow] =
    DesktopPolicy
      .parseWindowLines(text)
      .filterNot(w => DesktopPolicy.isHostName(w.app))
      .filter(w => appFilter.forall(f => w.app.equalsIgnoreCase(f)))

  /** 显示器行（device, WxH, primary）。 */
  final case class DisplayRow(device: String, resolution: String, primary: Boolean)

  /** 解析 DisplaysScript 输出；坏行跳过。 */
  def parseDisplays(text: String): List[DisplayRow] =
    text.linesIterator.flatMap { line =>
      line.split("\t", -1).toList match
        case List(dev, res, prim) if dev.trim.nonEmpty && res.trim.nonEmpty =>
          Some(DisplayRow(dev.trim, res.trim, prim.trim.equalsIgnoreCase("True")))
        case _ => None
    }.toList

  // ── 执行入口（IO 壳：exec + parse；与 DesktopObserve macOS 腿同构） ─────────

  private def execPs(
    script: String,
    sta: Boolean = false,
    timeoutSec: Long = DesktopObserve.CommandTimeoutSec
  ): IO[Either[String, String]] =
    IO.blocking(DesktopObserve.exec(commandLine(script, sta), timeoutSec))

  def listApps: IO[Either[String, List[DesktopPolicy.AppRow]]] =
    execPs(ListAppsScript).map(_.map(parseApps))

  def listWindows(appFilter: Option[String]): IO[Either[String, List[DesktopPolicy.WindowRow]]] =
    execPs(ListWindowsScript).map(_.map(parseWindows(_, appFilter)))

  /** 区域截图（落 captures 目录，同一落盘纪律）；返回 (文件路径, 字节数)。 */
  def screenshotRegion(x: Int, y: Int, w: Int, h: Int): IO[Either[String, (String, Long)]] =
    IO.blocking {
      val dir = DesktopObserve.captureDir
      os.makeDir.all(dir)
      val stamp =
        java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss_SSS"))
      val file = dir / s"desktop_$stamp.png"
      // 路径单引号包裹；captures 目录由引擎侧生成（无引号字符），此处防御性再替换。
      val outPath = file.toString.replace("'", "")
      DesktopObserve
        .exec(commandLine(screenshotScript(x, y, w, h, outPath)))
        .flatMap(_ => scala.util.Try(os.size(file)).toEither.left.map(_ => "CopyFromScreen produced no file"))
        .map(size => (file.toString, size))
    }

  def displays: IO[Either[String, String]] =
    execPs(DisplaysScript, timeoutSec = 30L).map(_.map { out =>
      parseDisplays(out)
        .map { d =>
          s"  - ${d.device} · ${d.resolution}${if d.primary then " · main" else ""}"
        }
        .mkString("\n")
    })

  def clipboardRead: IO[Either[String, (String, Boolean)]] =
    execPs(ClipboardScript, sta = true).map(_.map(DesktopPolicy.capClipboard))

  def openApp(app: String): IO[Either[String, String]] =
    execPs(openScript(app)).map(
      _.map(_ =>
        s"started `$app` (Windows Start-Process; no guaranteed background start — the app or shell may take focus)"
      )
    )

  // ── CU M2 (R2/R8/A6): R2 窗口枚举 + 身份校验 + PrintWindow 隔离捕获 ─────────

  private val Win32WindowHelperCSharp: String =
    """using System;
      |using System.Text;
      |using System.Runtime.InteropServices;
      |public static class StandCuWin32 {
      |  public delegate bool EnumWindowsProc(IntPtr hWnd, IntPtr lParam);
      |  [StructLayout(LayoutKind.Sequential)]
      |  public struct RECT { public int Left; public int Top; public int Right; public int Bottom; }
      |  [DllImport("user32.dll")] public static extern bool EnumWindows(EnumWindowsProc lpEnumFunc, IntPtr lParam);
      |  [DllImport("user32.dll")] public static extern bool IsWindow(IntPtr hWnd);
      |  [DllImport("user32.dll")] public static extern bool IsWindowVisible(IntPtr hWnd);
      |  [DllImport("user32.dll")] public static extern bool IsIconic(IntPtr hWnd);
      |  [DllImport("user32.dll", CharSet = CharSet.Unicode)] public static extern int GetWindowTextLengthW(IntPtr hWnd);
      |  [DllImport("user32.dll", CharSet = CharSet.Unicode)] public static extern int GetWindowTextW(IntPtr hWnd, StringBuilder lpString, int nMaxCount);
      |  [DllImport("user32.dll")] public static extern uint GetWindowThreadProcessId(IntPtr hWnd, out uint lpdwProcessId);
      |  [DllImport("user32.dll")] public static extern bool GetWindowRect(IntPtr hWnd, out RECT lpRect);
      |  [DllImport("user32.dll")] public static extern bool PrintWindow(IntPtr hWnd, IntPtr hdcBlt, uint nFlags);
      |  public static string GetTitle(IntPtr hWnd) {
      |    int len = GetWindowTextLengthW(hWnd);
      |    if (len <= 0) return "";
      |    var sb = new StringBuilder(len + 1);
      |    GetWindowTextW(hWnd, sb, sb.Capacity);
      |    return sb.ToString();
      |  }
      |  public static uint GetPid(IntPtr hWnd) {
      |    uint pid = 0;
      |    GetWindowThreadProcessId(hWnd, out pid);
      |    return pid;
      |  }
      |  public static IntPtr[] ListVisibleWindows() {
      |    var list = new System.Collections.Generic.List<IntPtr>();
      |    EnumWindows((h, l) => {
      |      if (IsWindowVisible(h) && GetWindowTextLengthW(h) > 0) list.Add(h);
      |      return true;
      |    }, IntPtr.Zero);
      |    return list.ToArray();
      |  }
      |}""".stripMargin

  /** R2 窗口枚举脚本：`app\ttitle\thwnd\tpid\tprocessStartTimeMs\tx\ty\tw\th`（仅可见、非零面积、有标题顶层窗口）。 */
  val ListWindowsWithIdScript: String =
    s"""Add-Type -TypeDefinition @'
       |$Win32WindowHelperCSharp
       |'@;
       |$$rows = New-Object System.Collections.Generic.List[string];
       |foreach ($$h in [StandCuWin32]::ListVisibleWindows()) {
       |  $$title = [StandCuWin32]::GetTitle($$h);
       |  if ([string]::IsNullOrWhiteSpace($$title)) { continue }
       |  $$r = New-Object StandCuWin32+RECT;
       |  if (-not [StandCuWin32]::GetWindowRect($$h, [ref]$$r)) { continue }
       |  $$w = $$r.Right - $$r.Left; $$hgt = $$r.Bottom - $$r.Top;
       |  if ($$w -le 0 -or $$hgt -le 0) { continue }
       |  $$wpid = [StandCuWin32]::GetPid($$h);
       |  if ($$wpid -eq 0) { continue }
       |  try {
       |    $$p = [System.Diagnostics.Process]::GetProcessById([int]$$wpid);
       |    $$startMs = ([DateTimeOffset]$$p.StartTime.ToUniversalTime()).ToUnixTimeMilliseconds();
       |    $$cleanTitle = ($$title -replace "[`t`r`n]", ' ').Trim();
       |    $$rows.Add(("{0}`t{1}`t{2}`t{3}`t{4}`t{5}`t{6}`t{7}`t{8}" -f $$p.ProcessName, $$cleanTitle, $$h.ToInt64(), $$wpid, $$startMs, $$r.Left, $$r.Top, $$w, $$hgt));
       |  } catch {}
       |};
       |$$rows -join "`n"""".stripMargin

  /** R2 窗口三元组存活探针脚本：输出 ALIVE 或 GONE。 */
  def probeWindowScript(hwnd: Long, pid: Long, processStartTimeMs: Long): String =
    s"""Add-Type -TypeDefinition @'
       |$Win32WindowHelperCSharp
       |'@;
       |$$h = [IntPtr]$hwnd;
       |if (-not [StandCuWin32]::IsWindow($$h)) { Write-Output 'GONE'; exit 0 }
       |$$actualPid = [StandCuWin32]::GetPid($$h);
       |if ($$actualPid -ne $pid) { Write-Output 'GONE'; exit 0 }
       |try {
       |  $$p = [System.Diagnostics.Process]::GetProcessById($pid);
       |  $$startMs = ([DateTimeOffset]$$p.StartTime.ToUniversalTime()).ToUnixTimeMilliseconds();
       |  if ($$startMs -eq $processStartTimeMs) { Write-Output 'ALIVE' } else { Write-Output 'GONE' }
       |} catch { Write-Output 'GONE' }""".stripMargin

  private val CaptureBodyPs: String =
    """function Invoke-CuCapture([long]$hwndVal, [long]$pidVal, [long]$startVal) {
      |  $h = [IntPtr]$hwndVal;
      |  if (-not [StandCuWin32]::IsWindow($h)) { return 'ERR:TARGET_GONE' }
      |  $actualPid = [StandCuWin32]::GetPid($h);
      |  if ($actualPid -ne $pidVal) { return 'ERR:GENERATION_MISMATCH' }
      |  try {
      |    $p = [System.Diagnostics.Process]::GetProcessById([int]$pidVal);
      |    $actualStart = ([DateTimeOffset]$p.StartTime.ToUniversalTime()).ToUnixTimeMilliseconds();
      |    if ($actualStart -ne $startVal) { return 'ERR:GENERATION_MISMATCH' }
      |  } catch { return 'ERR:TARGET_GONE' }
      |  if ([StandCuWin32]::IsIconic($h)) { return 'ERR:ISOLATED_CAPTURE_UNAVAILABLE' }
      |  $r = New-Object StandCuWin32+RECT;
      |  if (-not [StandCuWin32]::GetWindowRect($h, [ref]$r)) { return 'ERR:ISOLATED_CAPTURE_UNAVAILABLE' }
      |  $w = $r.Right - $r.Left; $hgt = $r.Bottom - $r.Top;
      |  if ($w -le 0 -or $hgt -le 0) { return 'ERR:ISOLATED_CAPTURE_UNAVAILABLE' }
      |  $bmp = New-Object System.Drawing.Bitmap($w, $hgt);
      |  $g = [System.Drawing.Graphics]::FromImage($bmp);
      |  $hdc = $g.GetHdc();
      |  $ok = $false;
      |  try {
      |    $ok = [StandCuWin32]::PrintWindow($h, $hdc, 2);
      |  } finally {
      |    $g.ReleaseHdc($hdc);
      |    $g.Dispose();
      |  }
      |  if (-not $ok) {
      |    $bmp.Dispose();
      |    return 'ERR:ISOLATED_CAPTURE_UNAVAILABLE'
      |  }
      |  $ms = New-Object System.IO.MemoryStream;
      |  try {
      |    $jpegCodec = [System.Drawing.Imaging.ImageCodecInfo]::GetImageEncoders() | Where-Object { $_.MimeType -eq 'image/jpeg' } | Select-Object -First 1;
      |    if ($jpegCodec) {
      |      $ep = New-Object System.Drawing.Imaging.EncoderParameters(1);
      |      $ep.Param[0] = New-Object System.Drawing.Imaging.EncoderParameter([System.Drawing.Imaging.Encoder]::Quality, [long]75);
      |      $bmp.Save($ms, $jpegCodec, $ep);
      |      $ep.Dispose();
      |    } else {
      |      $bmp.Save($ms, [System.Drawing.Imaging.ImageFormat]::Png);
      |    }
      |    $b64 = [Convert]::ToBase64String($ms.ToArray());
      |    return ("OK:{0}:{1}:{2}" -f $w, $hgt, $b64);
      |  } finally {
      |    $ms.Dispose();
      |    $bmp.Dispose();
      |  }
      |}""".stripMargin

  /** 单次窗口隔离捕获脚本（严格 PrintWindow，严禁回退 CopyFromScreen）。 */
  def captureWindowScript(hwnd: Long, pid: Long, processStartTimeMs: Long): String =
    s"""Add-Type -AssemblyName System.Drawing;
       |Add-Type -TypeDefinition @'
       |$Win32WindowHelperCSharp
       |'@;
       |$CaptureBodyPs
       |Write-Output (Invoke-CuCapture $hwnd $pid $processStartTimeMs)""".stripMargin

  /** 常驻窗口流采集脚本：从 stdin 读取 `hwnd pid startMs`，向 stdout 输出 `OK:w:h:b64` 或 `ERR:code`。 */
  val WindowStreamWorkerScript: String =
    s"""Add-Type -AssemblyName System.Drawing;
       |Add-Type -TypeDefinition @'
       |$Win32WindowHelperCSharp
       |'@;
       |$CaptureBodyPs
       |while ($$null -ne ($$line = [Console]::In.ReadLine())) {
       |  $$t = $$line.Trim();
       |  if ($$t -eq 'QUIT') { break }
       |  $$parts = $$t -split '\\s+';
       |  if ($$parts.Length -eq 3) {
       |    Write-Output (Invoke-CuCapture ([long]$$parts[0]) ([long]$$parts[1]) ([long]$$parts[2]));
       |    [Console]::Out.Flush();
       |  } else {
       |    Write-Output 'ERR:BAD_COMMAND';
       |    [Console]::Out.Flush();
       |  }
       |}""".stripMargin

  final case class CapturedWindowFrame(width: Int, height: Int, base64Jpeg: String, timestampMs: Long)

  trait WindowCaptureSession extends AutoCloseable:
    def capture(hwnd: Long, pid: Long, processStartTimeMs: Long): Either[String, CapturedWindowFrame]

  def parseWindowsWithId(text: String): List[DesktopPolicy.WindowIdentityRow] =
    DesktopPolicy.parseWindowIdentityLines(text).filterNot(w => DesktopPolicy.isHostName(w.app))

  private[desktop] def parseCaptureOutput(line: String, nowMs: Long): Either[String, CapturedWindowFrame] =
    val trimmed = line.trim
    if trimmed.startsWith("OK:") then
      trimmed.split(":", 4).toList match
        case List("OK", ws, hs, b64) if b64.nonEmpty =>
          (ws.toIntOption, hs.toIntOption) match
            case (Some(w), Some(h)) if w > 0 && h > 0 => Right(CapturedWindowFrame(w, h, b64, nowMs))
            case _ => Left("ISOLATED_CAPTURE_UNAVAILABLE")
        case _ => Left("ISOLATED_CAPTURE_UNAVAILABLE")
    else if trimmed.startsWith("ERR:") then Left(trimmed.stripPrefix("ERR:").trim)
    else Left("ISOLATED_CAPTURE_UNAVAILABLE")

  def listWindowsWithId: IO[Either[String, List[DesktopPolicy.WindowIdentityRow]]] =
    execPs(ListWindowsWithIdScript).map(_.map(parseWindowsWithId))

  def probeWindowAlive(hwnd: Long, pid: Long, processStartTimeMs: Long): IO[Either[String, Boolean]] =
    execPs(probeWindowScript(hwnd, pid, processStartTimeMs)).map(_.map(_.trim == "ALIVE"))

  def captureWindowOnce(hwnd: Long, pid: Long, processStartTimeMs: Long): IO[Either[String, CapturedWindowFrame]] =
    execPs(captureWindowScript(hwnd, pid, processStartTimeMs)).map(_.flatMap { out =>
      parseCaptureOutput(out, System.currentTimeMillis())
    })

  def openWindowCaptureSession(): WindowCaptureSession =
    val pb = new ProcessBuilder(commandLine(WindowStreamWorkerScript)*)
    pb.redirectErrorStream(false)
    val proc = pb.start()
    val writer = new BufferedWriter(new OutputStreamWriter(proc.getOutputStream, StandardCharsets.UTF_8))
    val reader = new BufferedReader(new InputStreamReader(proc.getInputStream, StandardCharsets.UTF_8))
    new WindowCaptureSession:
      private val lock = new Object
      @volatile private var closed = false
      override def capture(hwnd: Long, pid: Long, processStartTimeMs: Long): Either[String, CapturedWindowFrame] =
        lock.synchronized {
          if closed || !proc.isAlive then Left("ISOLATED_CAPTURE_UNAVAILABLE")
          else
            try
              writer.write(s"$hwnd $pid $processStartTimeMs\n")
              writer.flush()
              val line = reader.readLine()
              if line == null then Left("ISOLATED_CAPTURE_UNAVAILABLE")
              else parseCaptureOutput(line, System.currentTimeMillis())
            catch
              case _: Throwable => Left("ISOLATED_CAPTURE_UNAVAILABLE")
        }
      override def close(): Unit =
        lock.synchronized {
          if !closed then
            closed = true
            scala.util.Try { writer.write("QUIT\n"); writer.flush(); writer.close() }
            scala.util.Try(reader.close())
            scala.util.Try(proc.destroyForcibly())
        }

end DesktopObserveWindows
