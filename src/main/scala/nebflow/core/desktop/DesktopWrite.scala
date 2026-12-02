package nebflow.core.desktop

import cats.effect.IO
import cats.syntax.all.*
import io.circe.JsonObject
import io.circe.syntax.*
import nebflow.shared.PathUtil

import java.nio.charset.StandardCharsets
import java.util.Base64

/* ═══════════════════════════════════════════════════════════════════════════
 * cu-write-gate（2026-12-02）· CU 写类执行器（Windows 腿 PowerShell + .NET UIA；
 * cu-stage2 起入口分派：mac → DesktopWriteMac.MacOsascriptExecutor，见 executorFor）
 *
 * 选型（设计稿 §三，作者 12-02 01:58 全按推荐点头）：**语义级优先，SendInput 坐标兜底**——
 *   desktop_click  = UIA InvokePattern（控件名命中）→ SendInput 坐标兜底（点前 FromPoint 复探 IsPassword）
 *   desktop_type   = UIA ValuePattern（当前焦点控件）→ SendKeys（STA，特殊字符全量转义）兜底
 *   desktop_key    = 键名白名单翻译成 SendKeys 序列（STA）——白名单外一律拒（key 不是自由文本通道）
 *   desktop_scroll = UIA ScrollPattern（SmallIncrement 逐格）→ SendInput 滚轮兜底
 *   desktop_focus  = UIA SetFocus + 前台进程号对账（写类前置：focus 失败即中止该动作）
 *
 * 纪律（设计稿 §八）：
 *  · focus 失败即中止该动作，不盲发键入（前台锁：后台进程抢前台可能被系统拒）。
 *  · 每个动作执行前重探 IsPassword（红线双保险：卡前探针只读，执行时再探一次）；
 *    命中密码框 → PASSWORD-FIELD 拒绝并落账（熔断计数）。
 *  · 子进程收编与观测腿同构：-EncodedCommand（UTF-16LE）+ UTF-8 控制台前缀，
 *    15s 超时、失败不重试。
 *  · 单测纪律：本批零真实点击/键入/窗口操纵——测试走 [[Executor]] 注入缝（install），
 *    PowerShell 腿只做静态断言（翻译白名单、脚本红线、编码纪律）。
 * ═══════════════════════════════════════════════════════════════════════════ */
object DesktopWrite:

  /** 执行级（审计字段 execLevel：UIA 语义 / SendInput 兜底 / 未执行）。 */
  final case class ExecOutcome(level: String, detail: String)

  /** 目标解析结果（探针产出，卡面/审计共用）。 */
  final case class TargetInfo(app: String, pid: Option[Long], title: String, rect: Option[(Int, Int, Int, Int)])

  /**
   * 执行器缝：产线 = PowerShellExecutor；单测 = 注入假执行器（零真实输入）。
   * 全部方法 Left(错误串)（含 DesktopWriteGate.Code* 判定码），Right(执行级+细节)。
   */
  trait Executor:
    /** 前置动词：目标窗带前台并对账。 */
    def focus(target: TargetSpec): IO[Either[String, ExecOutcome]]

    def click(
      target: TargetSpec,
      x: Option[Int],
      y: Option[Int],
      control: Option[String],
      button: String
    ): IO[Either[String, ExecOutcome]]

    /** 键入：`secret:` 引用由调用方在进程内解析后传入明文（明文不落账、不上卡）。 */
    def typeText(target: TargetSpec, resolvedText: String): IO[Either[String, ExecOutcome]]

    /**
     * 按键：入参 = 白名单 tokens **原文**（如 `Ctrl+C`；非翻译产物）——平台翻译在
     * 各执行体内（Windows=SendKeys 形 translateKeys；macOS=key code/keystroke 形
     * DesktopWriteMac.translateKeysMac）。工具面先用 translateKeys 做语法校验
     * （两平台同词表，Left=INVALID-PARAM 拒绝），再原文下发。
     */
    def keySequence(keys: String): IO[Either[String, ExecOutcome]]
    def scroll(target: TargetSpec, direction: String, amount: Int): IO[Either[String, ExecOutcome]]

    /**
     * 只读禁区探针（卡之前）：解析目标窗 + 密码框形状。
     * 返回 None = 目标不可解析（TARGET-NOT-FOUND）；Some((info, passwordHit))。
     */
    def probeForbidden(spec: TargetSpec): IO[Option[(TargetInfo, Option[DesktopWriteGate.ForbiddenHit])]]

  end Executor

  /** 目标描述（app 进程名与/或 window 标题子串；key 动词免目标）。 */
  final case class TargetSpec(app: Option[String], window: Option[String])

  object TargetSpec:

    def fromInput(verb: String, input: JsonObject): TargetSpec =
      def s(k: String): Option[String] = input(k).flatMap(_.asString).map(_.trim).filter(_.nonEmpty)
      if verb == "desktop_key" then TargetSpec(None, None)
      else TargetSpec(s("app"), s("window"))

  // ── 键名白名单翻译（纯函数；key 动词防自由文本通道）────────────────────
  private val NamedKeys: Map[String, String] = Map(
    "enter" -> "{ENTER}",
    "return" -> "{ENTER}",
    "tab" -> "{TAB}",
    "esc" -> "{ESC}",
    "escape" -> "{ESC}",
    "space" -> " ",
    "backspace" -> "{BS}",
    "delete" -> "{DEL}",
    "del" -> "{DEL}",
    "insert" -> "{INS}",
    "home" -> "{HOME}",
    "end" -> "{END}",
    "pageup" -> "{PGUP}",
    "pagedown" -> "{PGDN}",
    "up" -> "{UP}",
    "down" -> "{DOWN}",
    "left" -> "{LEFT}",
    "right" -> "{RIGHT}"
  ) ++
    (1 to 12).map(f => s"f$f" -> s"{F$f}")

  private val Modifiers: Map[String, String] = Map("ctrl" -> "^", "alt" -> "%", "shift" -> "+")

  /**
   * 键名序列 → SendKeys 形。规则：
   *  · `+` 分段；段命中命名键/修饰键白名单 ⇒ 翻译；单字符（字母/数字/常见符号）⇒ 原样
   *    （SendKeys 特殊字符 +^%~(){} 全量转义成 {x} 形）；
   *  · 多字符未知段 ⇒ Left（key 动词不是自由文本通道——防绕过凭据形状检查）。
   * 例：`Ctrl+C` → `^c`；`Enter` → `{ENTER}`；`Alt+F4` → `%{F4}`。
   */
  def translateKeys(keys: String): Either[String, String] =
    val trimmed = keys.trim
    if trimmed.isEmpty then Left("keys is empty")
    else if trimmed.length == 1 then
      // 单字符直通（"+" 等特殊键被 split 吃成空段——先于分段处理；SendKeys 特殊字符转义 {x} 形）
      val c = trimmed.head
      Right(if "+^%~(){}".contains(c) then s"{$c}" else c.toString.toLowerCase)
    else
      val parts = trimmed.split('+').toList
      val modKeys = parts.filter(p => Modifiers.contains(p.trim.toLowerCase))
      val mods = if modKeys.isEmpty then None else Some(modKeys.map(p => Modifiers(p.trim.toLowerCase)).mkString)
      val rest = parts.filterNot(p => Modifiers.contains(p.trim.toLowerCase))
      if rest.isEmpty then Left(s"keys needs a non-modifier token: `$keys`")
      else
        val translated = rest.traverse { p =>
          val t = p.trim
          val lc = t.toLowerCase
          if NamedKeys.contains(lc) then Right(NamedKeys(lc))
          else if t.length == 1 then
            t.head match
              case c if "+^%~(){}".contains(c) => Right(s"{$c}")
              case c => Right(c.toString.toLowerCase) // 单字母小写规范化：SendKeys 大写=Shift，Ctrl+C 必须落 "^c"
          else Left(s"unknown key token `$t` (whitelist: Enter/Tab/Esc/F1-12/…, Ctrl/Alt/Shift+key)")
        }
        translated.map { toks =>
          val body = toks.mkString
          mods.map(m => s"$m$body").getOrElse(body)
        }

  end translateKeys

  // ── 执行器装配缝（模式同 ExecForm.install）──────────────────────────────
  /**
   * 平台分派单点（cu-stage2）：mac → DesktopWriteMac.MacOsascriptExecutor（System
   * Events 腿），其余 → PowerShellExecutor（Windows 腿逐字不变；Linux 无桌面写腿，
   * 与分派前一致走 PowerShell 腿在执行时报平台错）。纯函数便于单测钉死分派。
   */
  def executorFor(osNameLower: String): Executor =
    if osNameLower.contains("mac") then DesktopWriteMac.MacOsascriptExecutor else PowerShellExecutor

  @volatile private var current: Executor =
    executorFor(Option(sys.props("os.name")).getOrElse("").toLowerCase)

  def executor: Executor = current

  /** 测试装配点（假执行器；零真实输入）。 */
  def install(f: Executor): Unit = current = f

  def reset(): Unit = current = PowerShellExecutor

  // ── 审计落盘缝（JSONL；sink 可换装为测试内存收集）────────────────────────
  object Audit:
    /** 数据根 events/desktop-write.jsonl（设计稿 §四③）。 */
    val FilePath: os.Path = PathUtil.dataRoot / "events" / "desktop-write.jsonl"

    @volatile private var currentSink: JsonObject => IO[Unit] = defaultSink

    private val defaultSink: JsonObject => IO[Unit] = row =>
      IO.blocking {
        os.makeDir.all(FilePath / os.up)
        os.write.append(FilePath, row.asJson.noSpaces + "\n")
      }.handleErrorWith(_ => IO.unit) // best-effort：审计失败绝不改变判定

    /** 测试装配点。 */
    def install(f: JsonObject => IO[Unit]): Unit = currentSink = f

    def reset(): Unit = currentSink = defaultSink

    def write(row: JsonObject): IO[Unit] = currentSink(row)

  end Audit

  // ══════════ PowerShell 产线执行器 ══════════

  /** PS 字符串安全注入：单引号串内 ' 翻倍（app/window/control/文本来自模型）。 */
  def psQuote(s: String): String = "'" + s.replace("'", "''") + "'"

  /** 公共前奏：编码纪律 + 程序集 + Win32 互操作（写类腿专用）。 */
  val WritePreamble: String =
    """[Console]::OutputEncoding=[System.Text.Encoding]::UTF8; $ErrorActionPreference='Stop';
      |Add-Type -AssemblyName UIAutomationClient,UIAutomationTypes;
      |Add-Type -AssemblyName System.Windows.Forms;
      |if (-not ('CUWin' -as [type])) {
      |Add-Type -TypeDefinition 'using System; using System.Runtime.InteropServices;
      |public static class CUWin {
      |  [DllImport("user32.dll")] public static extern bool SetCursorPos(int x, int y);
      |  [DllImport("user32.dll")] public static extern IntPtr GetForegroundWindow();
      |  [DllImport("user32.dll")] public static extern uint GetWindowThreadProcessId(IntPtr hWnd, out uint lpdwProcessId);
      |  [StructLayout(LayoutKind.Sequential)] public struct MOUSEINPUT { public int dx; public int dy; public uint mouseData; public uint dwFlags; public uint time; public IntPtr dwExtraInfo; }
      |  [StructLayout(LayoutKind.Sequential)] public struct INPUT { public uint type; public MOUSEINPUT mi; }
      |  [DllImport("user32.dll", SetLastError=true)] public static extern uint SendInput(uint n, INPUT[] p, int size);
      |  public const uint LEFTDOWN = 0x0002; public const uint LEFTUP = 0x0004;
      |  public const uint RIGHTDOWN = 0x0008; public const uint RIGHTUP = 0x0010;
      |  public const uint WHEEL = 0x0800;
      |  public static uint SendMouse(uint flags, uint data) {
      |    var inp = new INPUT[1]; inp[0].type = 0; inp[0].mi.dwFlags = flags; inp[0].mi.mouseData = data;
      |    return SendInput(1, inp, Marshal.SizeOf(typeof(INPUT)));
      |  }
      |}';
      |}""".stripMargin

  /** 目标解析 + 焦点前置 + 前台对账（写类共通段）。 */
  private def resolveAndFocus(app: Option[String], window: Option[String]): String =
    val appOk = app.map(a => s"$$appN -eq ${psQuote(a.toLowerCase)}").getOrElse("$$true")
    val winOk = window.map(w => psQuote("*" + w.toLowerCase + "*")).map(p => s"$$tN -like $p").getOrElse("$$true")
    s"""${WritePreamble}
       |$$root=[Windows.Automation.AutomationElement]::RootElement;
       |$$cond=New-Object Windows.Automation.PropertyCondition([Windows.Automation.AutomationElement]::ControlTypeProperty,[Windows.Automation.ControlType]::Window);
       |$$ws=$$root.FindAll([Windows.Automation.TreeScope]::Children,$$cond);
       |$$target=$$null; $$targetPid=[uint32]0;
       |foreach($$w in $$ws){ $$c=$$w.Current;
       |  $$p=Get-Process -Id $$c.ProcessId; $$appN=if($$p){ $$p.ProcessName.ToLower() } else { '' };
       |  $$tN=$$c.Name.ToLower();
       |  if(($appOk) -and ($winOk)){ $$target=$$w; $$targetPid=$$c.ProcessId; break } }
       |if ($$target -eq $$null) { Write-Output 'RESULT=ERROR'; Write-Output 'CODE=TARGET-NOT-FOUND'; exit 3 }
       |$$target.SetFocus(); Start-Sleep -Milliseconds 300;
       |$$fh=[CUWin]::GetForegroundWindow(); $$fgPid=[uint32]0; [CUWin]::GetWindowThreadProcessId($$fh,[ref]$$fgPid) | Out-Null;
       |if ($$fgPid -ne $$targetPid) { Write-Output 'RESULT=ERROR'; Write-Output 'CODE=FOCUS-MISMATCH'; exit 3 }
       |Write-Output 'FOCUS=VERIFIED'""".stripMargin

  end resolveAndFocus

  /** 从输出行取 KEY=VALUE。 */
  private def fieldOf(out: String, key: String): Option[String] =
    out.linesIterator
      .flatMap { l =>
        val idx = l.indexOf('=')
        if idx > 0 && l.take(idx) == key then Some(l.drop(idx + 1)) else None
      }
      .nextOption()

  private def commandLine(script: String, sta: Boolean): List[String] =
    val base = List("powershell", "-NoProfile", "-NonInteractive")
    (if sta then base :+ "-STA" else base) :+ "-EncodedCommand" :+
      Base64.getEncoder.encodeToString(script.getBytes(StandardCharsets.UTF_16LE))

  private def runScript(script: String, sta: Boolean): Either[String, String] =
    DesktopObserve.exec(commandLine(script, sta))

  /** 统一收口：脚本输出 → ExecOutcome / 错误串。 */
  private def toOutcome(res: Either[String, String]): Either[String, ExecOutcome] =
    res match
      case Left(e) => Left(e)
      case Right(out) =>
        val result = fieldOf(out, "RESULT").getOrElse("OK")
        val code = fieldOf(out, "CODE").getOrElse("")
        val level = fieldOf(out, "EXECLEVEL").getOrElse("none")
        val detail = fieldOf(out, "DETAIL").getOrElse("")
        if result == "OK" then Right(ExecOutcome(level, detail))
        else Left(if code.isEmpty then detail else s"$code: $detail")

  /** UIA 找命名控件（目标窗内 Name 精确匹配，只读）；找不到即错。 */
  private def findControlScript(control: String): String =
    s"""$$ctl=$$null;
       |$$nc=New-Object Windows.Automation.PropertyCondition([Windows.Automation.AutomationElement]::NameProperty, ${psQuote(
        control
      )});
       |$$ctl=$$target.FindFirst([Windows.Automation.TreeScope]::Descendants,$$nc);
       |if ($$ctl -eq $$null) { Write-Output 'RESULT=ERROR'; Write-Output 'CODE=CONTROL-NOT-FOUND'; exit 3 }""".stripMargin

  /** 产线执行器（真实输入注入面——本批不在任何测试里触达）。 */
  object PowerShellExecutor extends Executor:

    private def focusPre(target: TargetSpec): String = resolveAndFocus(target.app, target.window)

    override def focus(target: TargetSpec): IO[Either[String, ExecOutcome]] =
      IO.blocking(toOutcome(runScript(focusPre(target) + "\nWrite-Output 'RESULT=OK'", sta = false)))

    override def click(
      target: TargetSpec,
      x: Option[Int],
      y: Option[Int],
      control: Option[String],
      button: String
    ): IO[Either[String, ExecOutcome]] =
      IO.blocking {
        val down = if button == "right" then "[CUWin]::RIGHTDOWN" else "[CUWin]::LEFTDOWN"
        val up = if button == "right" then "[CUWin]::RIGHTUP" else "[CUWin]::LEFTUP"
        val semantic = control match
          case Some(c) =>
            s"""${findControlScript(c)}
               |if ($$ctl.Current.IsPassword) { Write-Output 'RESULT=ERROR'; Write-Output 'CODE=PASSWORD-FIELD'; exit 3 }
               |$$inv=$$null;
               |if ($$ctl.TryGetCurrentPattern([Windows.Automation.InvokePattern]::Pattern,[ref]$$inv)) {
               |  $$inv.Invoke(); Write-Output 'EXECLEVEL=uia'; Write-Output 'RESULT=OK'
               |} else { Write-Output 'RESULT=ERROR'; Write-Output 'CODE=NO-INVOKE-PATTERN'; exit 3 }""".stripMargin
          case None =>
            (x, y) match
              case (Some(cx), Some(cy)) =>
                s"""$$pt=New-Object Windows.Automation.Point($cx,$cy);
                   |$$hit=[Windows.Automation.AutomationElement]::FromPoint($$pt);
                   |if ($$hit -ne $$null -and $$hit.Current.IsPassword) { Write-Output 'RESULT=ERROR'; Write-Output 'CODE=PASSWORD-FIELD'; exit 3 }
                   |[CUWin]::SetCursorPos($cx,$cy) | Out-Null; Start-Sleep -Milliseconds 120;
                   |[CUWin]::SendMouse($down,0) | Out-Null; [CUWin]::SendMouse($up,0) | Out-Null;
                   |Write-Output 'EXECLEVEL=sendinput'; Write-Output 'RESULT=OK'""".stripMargin
              case _ =>
                "Write-Output 'RESULT=ERROR'; Write-Output 'CODE=INVALID-PARAM'; exit 3"
        toOutcome(runScript(focusPre(target) + "\n" + semantic, sta = false))
      }

    override def typeText(target: TargetSpec, resolvedText: String): IO[Either[String, ExecOutcome]] =
      IO.blocking {
        val text = psQuote(resolvedText)
        val body =
          s"""$$f=$$root.GetFocusedElement();
             |if ($$f.Current.IsPassword) { Write-Output 'RESULT=ERROR'; Write-Output 'CODE=PASSWORD-FIELD'; exit 3 }
             |$$vp=$$null;
             |if ($$f.TryGetCurrentPattern([Windows.Automation.ValuePattern]::Pattern,[ref]$$vp)) {
             |  $$vp.SetValue($text); Write-Output 'EXECLEVEL=uia'; Write-Output 'RESULT=OK'
             |} else {
             |  $$esc=($text -replace '([+^%~(){}\\[\\]])','{$$1}');
             |  [System.Windows.Forms.SendKeys]::SendWait($$esc);
             |  Write-Output 'EXECLEVEL=sendinput'; Write-Output 'RESULT=OK'
             |}""".stripMargin
        toOutcome(runScript(focusPre(target) + "\n" + body, sta = true))
      }

    override def keySequence(keys: String): IO[Either[String, ExecOutcome]] =
      IO.blocking {
        // 入参 = 白名单 tokens 原文；翻译（SendKeys 形）在本执行体内完成。
        translateKeys(keys) match
          case Left(why) => Left(s"INVALID-PARAM: $why")
          case Right(sendKeysForm) =>
            val body =
              s"""[System.Windows.Forms.SendKeys]::SendWait(${psQuote(sendKeysForm)});
                 |Write-Output 'EXECLEVEL=sendinput'; Write-Output 'RESULT=OK'""".stripMargin
            // key 动词走当前焦点（无目标解析；自由文本通道结构性关闭）。
            toOutcome(runScript(WritePreamble + "\n" + body, sta = true))
      }

    override def scroll(target: TargetSpec, direction: String, amount: Int): IO[Either[String, ExecOutcome]] =
      IO.blocking {
        val wheel = if direction == "up" then "120" else "4294967176" // -120 的 uint 形
        val step = if direction == "up" then "SmallIncrement" else "SmallDecrement"
        val semantic =
          s"""$$sc=$$null;
             |if ($$target.TryGetCurrentPattern([Windows.Automation.ScrollPattern]::Pattern,[ref]$$sc)) {
             |  for($$i=0; $$i -lt $amount; $$i++) { $$sc.Scroll([Windows.Automation.ScrollAmount]::$step) }
             |  Write-Output 'EXECLEVEL=uia'; Write-Output 'RESULT=OK'
             |} else {
             |  $$c=$$target.Current.BoundingRectangle;
             |  [CUWin]::SetCursorPos([int]($$c.X+$$c.Width/2),[int]($$c.Y+$$c.Height/2)) | Out-Null;
             |  for($$i=0; $$i -lt $amount; $$i++) { [CUWin]::SendMouse([CUWin]::WHEEL,$wheel) | Out-Null; Start-Sleep -Milliseconds 60 }
             |  Write-Output 'EXECLEVEL=sendinput'; Write-Output 'RESULT=OK'
             |}""".stripMargin
        toOutcome(runScript(focusPre(target) + "\n" + semantic, sta = false))
      }

    override def probeForbidden(spec: TargetSpec): IO[Option[(TargetInfo, Option[DesktopWriteGate.ForbiddenHit])]] =
      IO.blocking {
        // 只读探针：解析目标窗 + 统计窗口内 Edit/Document 控件的密码形状（不做任何输入）。
        val appOk = spec.app.map(a => s"$$appN -eq ${psQuote(a.toLowerCase)}").getOrElse("$true")
        val winOk =
          spec.window.map(w => psQuote("*" + w.toLowerCase + "*")).map(p => s"$$tN -like $p").getOrElse("$true")
        val script =
          s"""${WritePreamble}
             |$$root=[Windows.Automation.AutomationElement]::RootElement;
             |$$cond=New-Object Windows.Automation.PropertyCondition([Windows.Automation.AutomationElement]::ControlTypeProperty,[Windows.Automation.ControlType]::Window);
             |$$ws=$$root.FindAll([Windows.Automation.TreeScope]::Children,$$cond);
             |$$target=$$null; $$targetPid=[uint32]0;
             |foreach($$w in $$ws){ $$c=$$w.Current;
             |  $$p=Get-Process -Id $$c.ProcessId; $$appN=if($$p){ $$p.ProcessName.ToLower() } else { '' };
             |  $$tN=$$c.Name.ToLower();
             |  if(($appOk) -and ($winOk)){ $$target=$$w; $$targetPid=$$c.ProcessId; break } }
             |if ($$target -eq $$null) { Write-Output 'PROBE=NOTFOUND'; exit 0 }
             |$$c=$$target.Current; $$r=$$c.BoundingRectangle;
             |Write-Output ('PID=' + $$targetPid);
             |Write-Output ('TITLE=' + $$c.Name);
             |Write-Output ('RECT=' + [int]$$r.X + ',' + [int]$$r.Y + ',' + [int]$$r.Width + ',' + [int]$$r.Height);
             |$$pw=0; $$plain=0;
             |$$et=[Windows.Automation.ControlType]::Edit; $$dt=[Windows.Automation.ControlType]::Document;
             |$$c2=New-Object Windows.Automation.PropertyCondition([Windows.Automation.AutomationElement]::ControlTypeProperty,$$et);
             |$$c3=New-Object Windows.Automation.PropertyCondition([Windows.Automation.AutomationElement]::ControlTypeProperty,$$dt);
             |$$or=New-Object Windows.Automation.OrCondition($$c2,$$c3);
             |$$els=$$target.FindAll([Windows.Automation.TreeScope]::Descendants,$$or);
             |foreach($$e in $$els){ if($$e.Current.IsPassword){ $$pw++ } else { $$plain++ } }
             |Write-Output ('PWD=' + $$pw + ';' + $$plain);
             |Write-Output 'PROBE=OK'; exit 0""".stripMargin
        runScript(script, sta = false) match
          case Left(_) => None
          case Right(out) =>
            if !fieldOf(out, "PROBE").contains("OK") then None
            else
              val pid = fieldOf(out, "PID").flatMap(_.toLongOption)
              val title = fieldOf(out, "TITLE").getOrElse("")
              val rect = fieldOf(out, "RECT").flatMap { s =>
                s.split(",") match
                  case Array(xs, ys, ws, hs) =>
                    for
                      x <- xs.trim.toIntOption; y <- ys.trim.toIntOption
                      w <- ws.trim.toIntOption; h <- hs.trim.toIntOption
                    yield (x, y, w, h)
                  case _ => None
              }
              val info = TargetInfo(spec.app.getOrElse(""), pid, title, rect)
              val hit = fieldOf(out, "PWD").flatMap { s =>
                s.split(";") match
                  case Array(pw, plain) =>
                    for p <- pw.trim.toIntOption; pl <- plain.trim.toIntOption
                    yield
                      if p > 0 && pl == 0 then
                        Some(
                          DesktopWriteGate.ForbiddenHit(
                            DesktopWriteGate.CodePassword,
                            s"目标窗内 ${p}个可编辑控件全部为密码框（IsPassword=true）"
                          )
                        )
                      else None
                  case _ => None
              }.flatten
              Some((info, hit))
      }

  end PowerShellExecutor

end DesktopWrite
