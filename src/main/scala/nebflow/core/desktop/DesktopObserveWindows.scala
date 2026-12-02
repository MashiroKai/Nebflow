package nebflow.core.desktop

import cats.effect.IO
import nebflow.shared.PathUtil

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

end DesktopObserveWindows
