package nebflow.core.desktop

import cats.effect.IO
import cats.syntax.all.*
import nebflow.core.desktop.DesktopWrite.ExecOutcome

/* ═══════════════════════════════════════════════════════════════════════════
 * cu-stage2（2026-12-02）· CU 写类执行器 macOS 腿（osascript + System Events）
 *
 * 选型（CU 能力审计 11-22 §六 主线二 P1 候选 1 起步 + 候选 2 备选）：
 *   语义面 = System Events（AX 树读取 / AXSecureTextField 密码判据 / click=AXPress /
 *            set value=AXValue 整写 / keystroke·key code 键码注入）；
 *   坐标面 = System Events **没有**全局坐标点击/滚轮命令 → Quartz CGEvent
 *            （python3 + PyObjC，候选 2 备选腿；不可导入 = QUARTZ-UNAVAILABLE 拒绝，
 *            不静默降级）。
 * 深读真源：vault「stand-cu-macos-write-deepread__20261202_113500」（每步调用什么系统
 * 接口的权威解释；本文件注释只留判据要点）。
 *
 * 纪律（与 Windows 腿 DesktopWrite 同构）：
 *  · focus 失败即中止该动作（FOCUS-MISMATCH 计熔断），不盲发键入；
 *  · 密码框双层红线：卡前探针数 AXSecureTextField（只读）+ 执行时角色复查（守卫
 *    先于 set value/keystroke/click——顺序由 DesktopWriteMacSpec 静态断言钉死）；
 *  · 引号纪律：模型来的 app/window/control/text 一律 asQuote（\ 与 " 全转义）；
 *  · 子进程收编复用 DesktopObserve.exec（15s 超时、失败不重试）；
 *  · 本批（Mac 离线）只做编译＋纯函数单测＋脚本红线静态断言——执行体方法不在测试里
 *    触达，实机验证项（AX 深度/键码/坐标/TCC）见深读文档 §九。
 * ═══════════════════════════════════════════════════════════════════════════ */
object DesktopWriteMac:

  // ── AppleScript 字符串引号纪律（对应 Windows 腿 psQuote）────────────────
  def asQuote(s: String): String = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

  /** set value 路径的加宽转义（\n \t 换成 AppleScript 字面转义，禁裸换行进字符串字面量）。 */
  private def asQuoteMultiline(s: String): String =
    asQuote(s.replace("\r\n", "\n").replace("\r", "\n").replace("\n", "\\n").replace("\t", "\\t"))

  // ── 键码表（macOS 虚拟键码；深读文档 §三 同源单点）──────────────────────
  val NamedKeyCodes: Map[String, Int] = Map(
    "enter" -> 36,
    "return" -> 36,
    "tab" -> 48,
    "esc" -> 53,
    "escape" -> 53,
    "space" -> 49,
    "backspace" -> 51,
    "delete" -> 117,
    "del" -> 117,
    "home" -> 115,
    "end" -> 119,
    "pageup" -> 116,
    "pagedown" -> 121,
    "up" -> 126,
    "down" -> 125,
    "left" -> 123,
    "right" -> 124
  ) ++
    (1 to 12).map { f =>
      // F1-F12 虚拟键码（122,120,99,118,96,97,98,100,101,109,103,111）
      val codes = Vector(122, 120, 99, 118, 96, 97, 98, 100, 101, 109, 103, 111)
      s"f$f" -> codes(f - 1)
    }

  /** 修饰键映射（v1 字面语义：ctrl≠command；cmd 别名留待 Mac 实机批裁定）。 */
  val MacModifiers: Map[String, String] = Map(
    "ctrl" -> "control down",
    "alt" -> "option down",
    "shift" -> "shift down"
  )

  private val ModOrder: Vector[String] = Vector("ctrl", "alt", "shift")

  /**
   * 键名序列 → osascript 键序段（纯函数）。输入语法与 [[DesktopWrite.translateKeys]]
   * 逐字同一（核心词表），输出 = AppleScript 键序语句（多段用换行连接）：
   *  · 命名键 → `key code <n> using {… down}`；单字符 → `keystroke "<c>"`；
   *  · 修饰键挂**首个**非修饰键 token（SendKeys `^ab` 只修饰首段，语义对齐）；
   *  · 多字符未知段 ⇒ Left（key 不是自由文本通道）；`insert` 无 macOS 键码 ⇒ Left
   *    （如实拒绝，不冒充）。
   */
  def translateKeysMac(keys: String): Either[String, String] =
    val trimmed = keys.trim
    if trimmed.isEmpty then Left("keys is empty")
    else if trimmed.length == 1 then
      // 单字符小写规范化（与 Windows 腿同纪律：keystroke "C" = 大写 C = Shift 语义）
      Right(s"keystroke ${asQuote(trimmed.toLowerCase)}")
    else
      val parts = trimmed.split('+').toList
      val modKeys = ModOrder.filter(m => parts.exists(_.trim.equalsIgnoreCase(m)))
      val rest = parts.filterNot(p => MacModifiers.contains(p.trim.toLowerCase))
      if rest.isEmpty then Left(s"keys needs a non-modifier token: `$keys`")
      else
        val segments = rest.traverse { p =>
          val t = p.trim
          val lc = t.toLowerCase
          if NamedKeyCodes.contains(lc) then Right(Left(NamedKeyCodes(lc))) // Left=键码
          else if t.length == 1 then Right(Right(lc)) // Right=单字符（小写规范化）
          else Left(s"unknown key token `$t` (macOS v1 whitelist: Enter/Tab/Esc/F1-12/…; insert has no macOS key code)")
        }
        segments.map { toks =>
          toks.zipWithIndex
            .map { case (tok, i) =>
              val suffix =
                if i == 0 && modKeys.nonEmpty then s" using {${modKeys.map(MacModifiers).mkString(", ")}}"
                else ""
              tok match
                case Left(code) => s"key code $code$suffix"
                case Right(ch) => s"keystroke ${asQuote(ch)}$suffix"
            }
            .mkString("\n")
        }

  end translateKeysMac

  /**
   * 键入文本拆段（keystroke 路径）：换行→`keystroke return`、制表→`keystroke tab`、
   * 其余整段 `keystroke "<…>"`——AppleScript 字符串字面量禁裸换行。
   */
  def typeSegments(text: String): String =
    val out = new StringBuilder
    val buf = new StringBuilder
    def flush(): Unit =
      if buf.nonEmpty then
        out.append(s"keystroke ${asQuote(buf.result())}\n")
        buf.clear()
    text.foreach {
      case '\n' => flush(); out.append("keystroke return\n")
      case '\t' => flush(); out.append("keystroke tab\n")
      case c => buf.append(c)
    }
    flush()
    out.result().trim

  end typeSegments

  // ── 脚本装配 ────────────────────────────────────────────────────────────

  /** 输出协议错误行（KEY=VALUE 协议；解析在 toOutcome）。 */
  private def errLine(code: String): String =
    s"""return "RESULT=ERROR" & linefeed & "CODE=$code""""

  private def okLine(level: String): String =
    s"""return "EXECLEVEL=$level" & linefeed & "RESULT=OK""""

  /**
   * 目标定位段（产出 p/w 变量；找不到 = TARGET-NOT-FOUND 即返）。形状：app+window /
   * 仅 app / 仅 window（跨前台进程反查）；window 用 contains（AppleScript 文本比较默认
   * 大小写不敏感，与 Windows -like 纪律同构）。
   */
  private def locateBlock(app: Option[String], window: Option[String]): String =
    val findWin = window match
      case Some(w) =>
        s"""set ws to (windows of p whose name contains ${asQuote(w)})
           |if ((count of ws) = 0) then ${errLine("TARGET-NOT-FOUND")}
           |set w to item 1 of ws""".stripMargin
      case None =>
        s"""if ((count of windows of p) = 0) then ${errLine("TARGET-NOT-FOUND")}
           |set w to window 1 of p""".stripMargin
    val located =
      app match
        case Some(a) =>
          s"""set ps to (every process whose name is ${asQuote(a)})
             |if ((count of ps) = 0) then ${errLine("TARGET-NOT-FOUND")}
             |set p to item 1 of ps
             |$findWin""".stripMargin
        case None =>
          s"""set ps to (every process whose background only is false)
             |set found to missing value
             |repeat with q in ps
             |  try
             |    set ws to (windows of q whose name contains ${asQuote(window.getOrElse(""))})
             |    if ((count of ws) > 0) then
             |      set p to q
             |      set w to item 1 of ws
             |      set found to true
             |      exit repeat
             |    end if
             |  end try
             |end repeat
             |if (found is missing value) then ${errLine("TARGET-NOT-FOUND")}""".stripMargin
    s"""set p to missing value
       |set w to missing value
       |$located""".stripMargin

  end locateBlock

  /** 带前台 + 对账段（frontmost 复核；失败 = FOCUS-MISMATCH 即返）。 */
  private val focusBlock: String =
    s"""set frontmost of p to true
       |delay 0.3
       |set fp to (first process whose frontmost is true)
       |if ((name of fp) is not (name of p)) then ${errLine("FOCUS-MISMATCH")}""".stripMargin

  /** desktop_focus 动词整脚本：定位 → 带前台对账 → OK。 */
  def focusScript(app: Option[String], window: Option[String]): String =
    s"""tell application "System Events"
       |${locateBlock(app, window)}
       |$focusBlock
       |  return "FOCUS=VERIFIED" & linefeed & "RESULT=OK"
       |end tell""".stripMargin

  /** focus 前缀（写类动作共通前置；产出 FOCUS=VERIFIED 行，不带 RESULT——调用方续接动作）。 */
  def resolveAndFocusPrefix(app: Option[String], window: Option[String]): String =
    s"""tell application "System Events"
       |${locateBlock(app, window)}
       |$focusBlock
       |  return "FOCUS=VERIFIED"
       |end tell""".stripMargin

  /** 语义点击整脚本：定位 → 带前台 → entire contents 找控件 → 密码守卫 → click（AXPress）。 */
  def clickScript(app: Option[String], window: Option[String], control: String): String =
    s"""tell application "System Events"
       |${locateBlock(app, window)}
       |$focusBlock
       |  set ctl to missing value
       |  repeat with e in (entire contents of w)
       |    try
       |      if ((name of e) is ${asQuote(control)}) then
       |        set ctl to e
       |        exit repeat
       |    end try
       |  end repeat
       |  if (ctl is missing value) then ${errLine("CONTROL-NOT-FOUND")}
       |  if ((role of ctl) is "AXSecureTextField") then ${errLine("PASSWORD-FIELD")}
       |  click ctl
       |  ${okLine("ax")}
       |end tell""".stripMargin

  /**
   * 键入整脚本：定位 → 带前台 → 焦点元素角色复查（AXSecureTextField ⇒ PASSWORD-FIELD，
   * 守卫先于任何写路径）→ 文本字段走 set value（AXValue 整写，EXECLEVEL=ax）→
   * 其余 keystroke 逐段（EXECLEVEL=keystroke）。
   */
  def typeScript(app: Option[String], window: Option[String], text: String): String =
    val segs = typeSegments(text)
    s"""tell application "System Events"
       |${locateBlock(app, window)}
       |$focusBlock
       |  set fe to (value of attribute "AXFocusedUIElement" of p)
       |  set fr to (role of fe)
       |  if (fr is "AXSecureTextField") then ${errLine("PASSWORD-FIELD")}
       |  if ((fr is "AXTextField") or (fr is "AXTextArea")) then
       |    try
       |      set value of fe to ${asQuoteMultiline(text)}
       |      return "EXECLEVEL=ax" & linefeed & "RESULT=OK"
       |    end try
       |  end if
       |$segs
       |  ${okLine("keystroke")}
       |end tell""".stripMargin

  /** 按键整脚本（免目标，走当前焦点；入参 = translateKeysMac 产物）。 */
  def keyScript(macForm: String): String =
    val level = if macForm.contains("key code") then "keycode" else "keystroke"
    s"""tell application "System Events"
       |$macForm
       |  ${okLine(level)}
       |end tell""".stripMargin

  // ── 只读禁区探针（卡之前；脚本红线：零输入动词——DesktopWriteMacSpec 静态断言钉死）──

  /** 探针定位段（同 locateBlock，NOTFOUND 出口换 PROBE=NOTFOUND——探针协议不带 RESULT）。 */
  private def probeLocateBlock(app: Option[String], window: Option[String]): String =
    locateBlock(app, window).replace(errLine("TARGET-NOT-FOUND"), "return \"PROBE=NOTFOUND\"")

  /**
   * 探针整脚本：定位（**不带前台**）→ 窗口元数据 → entire contents 数角色（try 包裹：
   * 计数失败按 0——卡照出、执行时角色复查兜底，与 Windows 双保险同构）。
   */
  def probeScript(app: Option[String], window: Option[String]): String =
    s"""tell application "System Events"
       |${probeLocateBlock(app, window)}
       |  set pidOut to ((unix id of p) as text)
       |  set tOut to (name of w)
       |  set {px, py} to position of w
       |  set {sw, sh} to size of w
       |  set secN to 0
       |  set editN to 0
       |  try
       |    repeat with e in (entire contents of w)
       |      try
       |        set r to (role of e)
       |        if (r is "AXSecureTextField") then
       |          set secN to secN + 1
       |        else if ((r is "AXTextField") or (r is "AXTextArea")) then
       |          set editN to editN + 1
       |        end if
       |      end try
       |    end repeat
       |  end try
       |  return "PID=" & pidOut & linefeed & "TITLE=" & tOut & linefeed & ("RECT=" & (px as text) & "," & (py as text) & "," & (sw as text) & "," & (sh as text)) & linefeed & ("PWD=" & (secN as text) & ";" & (editN as text)) & linefeed & "PROBE=OK"
       |end tell""".stripMargin

  // ── Quartz CGEvent 脚本（候选 2 备选腿；红线：零网络/零子进程/零求值）──────

  /** 坐标点击（python3 -c 单进程：移动→按下→抬起）。 */
  def clickPyScript(x: Int, y: Int, button: String): String =
    val (downName, upName, btn) =
      if button == "right" then ("kCGEventRightMouseDown", "kCGEventRightMouseUp", "1")
      else ("kCGEventLeftMouseDown", "kCGEventLeftMouseUp", "0")
    s"""import Quartz, time
       |pt = Quartz.CGPointMake($x, $y)
       |mv = Quartz.CGEventCreateMouseEvent(None, Quartz.kCGEventMouseMoved, pt, $btn)
       |Quartz.CGEventPost(Quartz.kCGHIDEventTap, mv)
       |time.sleep(0.12)
       |down = Quartz.CGEventCreateMouseEvent(None, Quartz.$downName, pt, $btn)
       |up = Quartz.CGEventCreateMouseEvent(None, Quartz.$upName, pt, $btn)
       |Quartz.CGEventPost(Quartz.kCGHIDEventTap, down)
       |Quartz.CGEventPost(Quartz.kCGHIDEventTap, up)
       |print("EXECLEVEL=cgevent")
       |print("RESULT=OK")""".stripMargin

  /** 滚轮逐格（python3；delta 符号约定 down=负、up=正）。 */
  def scrollPyScript(direction: String, amount: Int): String =
    val delta = if direction == "up" then "+1" else "-1"
    s"""import Quartz, time
       |for i in range($amount):
       |    ev = Quartz.CGEventCreateScrollWheelEvent(None, Quartz.kCGScrollEventUnitLine, 1, $delta)
       |    Quartz.CGEventPost(Quartz.kCGHIDEventTap, ev)
       |    time.sleep(0.05)
       |print("EXECLEVEL=cgevent")
       |print("RESULT=OK")""".stripMargin

  /** Quartz 可导入性被动探针（desktop-observe.sh 同款判据：import 退出码）。 */
  private def quartzProbe: Either[String, Unit] =
    DesktopObserve
      .exec(List("python3", "-c", "import Quartz"))
      .map(_ => ())
      .left
      .map(_ =>
        "QUARTZ-UNAVAILABLE: coordinate click/scroll needs Python Quartz (PyObjC) — not importable on this machine"
      )

  // ── 输出协议解析（与 Windows 腿 fieldOf/toOutcome 同构）──────────────────

  private def fieldOf(out: String, key: String): Option[String] =
    out.linesIterator
      .flatMap { l =>
        val idx = l.indexOf('=')
        if idx > 0 && l.take(idx) == key then Some(l.drop(idx + 1)) else None
      }
      .nextOption()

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

  /** focus 前缀收口：FOCUS=VERIFIED 缺席 = 对账失败。 */
  private def checkFocusPrefix(app: Option[String], window: Option[String]): Either[String, Unit] =
    runOsascript(resolveAndFocusPrefix(app, window)).flatMap { out =>
      if fieldOf(out, "FOCUS").contains("VERIFIED") then Right(())
      else Left("FOCUS-MISMATCH: focus precondition failed (target did not take foreground)")
    }

  /**
   * 探针输出解析（纯函数；单测钉死）：PROBE=OK ⇒ Some((TargetInfo, 命中))；
   * 全部密码框（sec>0 且 edit=0）⇒ PASSWORD-FIELD 命中（与 Windows PWD=pw;plain 同判据）；
   * PROBE=NOTFOUND / 缺协议行 ⇒ None。
   */
  def parseProbeOutput(
    out: String
  ): Option[(DesktopWrite.TargetInfo, Option[DesktopWriteGate.ForbiddenHit])] =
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
      val info = DesktopWrite.TargetInfo(app = "", pid = pid, title = title, rect = rect)
      val hit = fieldOf(out, "PWD").flatMap { s =>
        s.split(";") match
          case Array(pw, plain) =>
            for p <- pw.trim.toIntOption; pl <- plain.trim.toIntOption
            yield
              if p > 0 && pl == 0 then
                Some(
                  DesktopWriteGate.ForbiddenHit(
                    DesktopWriteGate.CodePassword,
                    s"目标窗内 ${p}个可编辑控件全部为密码框（AXSecureTextField）"
                  )
                )
              else None
          case _ => None
      }.flatten
      Some((info, hit))

  // ── 产线执行体（真实输入面——本批不在任何测试里触达）────────────────────

  private def runOsascript(script: String): Either[String, String] =
    DesktopObserve.exec(List("osascript", "-e", script))

  private def runPython(script: String): Either[String, String] =
    DesktopObserve.exec(List("python3", "-c", script))

  /** osascript 平台守卫：非 mac 直拒（分派在 DesktopWrite.executorFor 已保证，纵深防御）。 */
  private def requireMac: Either[String, Unit] =
    if DesktopObserve.isMac then Right(()) else Left("macOS write executor requires macOS")

  object MacOsascriptExecutor extends DesktopWrite.Executor:

    override def focus(target: DesktopWrite.TargetSpec): IO[Either[String, ExecOutcome]] =
      IO.blocking {
        requireMac.fold(e => Left(e), _ => toOutcome(runOsascript(focusScript(target.app, target.window))))
      }

    override def click(
      target: DesktopWrite.TargetSpec,
      x: Option[Int],
      y: Option[Int],
      control: Option[String],
      button: String
    ): IO[Either[String, ExecOutcome]] =
      IO.blocking {
        requireMac.fold(
          Left(_),
          _ =>
            control match
              case Some(c) => toOutcome(runOsascript(clickScript(target.app, target.window, c)))
              case None =>
                (x, y) match
                  case (Some(cx), Some(cy)) =>
                    val focusOk = for
                      _ <- quartzProbe
                      _ <- checkFocusPrefix(target.app, target.window)
                    yield ()
                    focusOk.flatMap(_ => toOutcome(runPython(clickPyScript(cx, cy, button))))
                  case _ => Left("INVALID-PARAM: needs `control` (AX name) or `x`,`y` (screen points)")
        )
      }

    override def typeText(target: DesktopWrite.TargetSpec, resolvedText: String): IO[Either[String, ExecOutcome]] =
      IO.blocking {
        requireMac.fold(
          e => Left(e),
          _ => toOutcome(runOsascript(typeScript(target.app, target.window, resolvedText)))
        )
      }

    override def keySequence(keys: String): IO[Either[String, ExecOutcome]] =
      IO.blocking {
        requireMac.fold(
          Left(_),
          _ =>
            translateKeysMac(keys).fold(
              Left(_),
              macForm => toOutcome(runOsascript(keyScript(macForm)))
            )
        )
      }

    override def scroll(
      target: DesktopWrite.TargetSpec,
      direction: String,
      amount: Int
    ): IO[Either[String, ExecOutcome]] =
      IO.blocking {
        requireMac.fold(
          Left(_),
          _ =>
            val focusOk = for
              _ <- quartzProbe
              _ <- checkFocusPrefix(target.app, target.window)
            yield ()
            focusOk.flatMap(_ => toOutcome(runPython(scrollPyScript(direction, amount))))
        )
      }

    override def probeForbidden(
      spec: DesktopWrite.TargetSpec
    ): IO[Option[(DesktopWrite.TargetInfo, Option[DesktopWriteGate.ForbiddenHit])]] =
      IO.blocking {
        if !DesktopObserve.isMac then None
        else
          runOsascript(probeScript(spec.app, spec.window)) match
            case Left(_) => None
            case Right(out) => parseProbeOutput(out)
      }

  end MacOsascriptExecutor

end DesktopWriteMac
