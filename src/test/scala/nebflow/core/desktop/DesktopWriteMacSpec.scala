package nebflow.core.desktop

import munit.FunSuite

/*
 * cu-stage2（2026-12-02）· macOS 写类执行体单测（**零真实点击/键入/窗口操纵**）。
 *
 * Mac（Mashiros-MacBook-Pro）当前离线：本套件全部是**纯函数＋脚本红线静态断言**——
 * osascript/Python 脚本是字符串产物，测试只断言它们的形状与纪律，绝不执行；
 * 执行体方法（osascript/子进程收编）不在本套件触达（与 PowerShellExecutor 同纪律）。
 * 实机验证（AX 树真实深度、key code 真实注入、坐标点击命中、TCC 授权弹窗）留待
 * Mac 上线后的另批，清单见深读文档。
 *
 * 钉死：
 *  1. AppleScript 引号纪律：模型来的 app/window/control/文本一律 asQuote（\ 与 " 转义）。
 *  2. 键名翻译（与 Windows translateKeys 同一输入语法）：命名键→key code；修饰键组合；
 *     未知多字符段拒绝（key 不是自由文本通道）；insert 无 macOS 键码（如实拒绝）。
 *  3. 密码框红线（macOS 对应物 = AXSecureTextField role）：type 前置 role 复查**先于**
 *     set value/keystroke；probe 与执行双层（与 Windows IsPassword 双保险同构）。
 *  4. 探针脚本只读红线：probeScript 不含 keystroke/click/key code/frontmost/set value/
 *     perform action 任何一个输入动词。
 *  5. CGEvent（候选 2）脚本红线：只含事件注入调用，无网络/无子进程/无求值；
 *     滚动方向符号约定（down=负 delta，up=正）。
 *  6. 探针输出解析（KEY=VALUE 协议）：全部密码框 → PASSWORD-FIELD 命中；混合 → 放行；
 *     NOTFOUND → None。
 *  7. 平台分派：mac → MacOsascriptExecutor；windows/其它 → PowerShellExecutor（Windows
 *     腿逐字不变）。
 */
class DesktopWriteMacSpec extends FunSuite:

  // ══════════ 1. AppleScript 引号纪律 ══════════

  test("asQuote：普通串原样加引号；反斜杠与双引号全量转义") {
    assertEquals(DesktopWriteMac.asQuote("notepad"), "\"notepad\"")
    assertEquals(DesktopWriteMac.asQuote("a\"b"), "\"a\\\"b\"")
    assertEquals(DesktopWriteMac.asQuote("a\\b"), "\"a\\\\b\"")
    assertEquals(DesktopWriteMac.asQuote("mix \\\" end"), "\"mix \\\\\\\" end\"")
  }

  test("脚本引号纪律：app/window/control/文本里的引号反斜杠都经 asQuote 进脚本") {
    val s = DesktopWriteMac.clickScript(app = Some("we\"ird"), window = None, control = "OK\\Button")
    assert(s.contains("\"we\\\"ird\""), "app 名双引号必须转义")
    assert(s.contains("\"OK\\\\Button\""), "control 名反斜杠必须转义")
    val t = DesktopWriteMac.typeScript(app = None, window = Some("w\"x"), text = "line \"q\"")
    assert(t.contains("\"w\\\"x\""), "window 名双引号必须转义")
  }

  // ══════════ 2. 键名翻译（macOS 形；与 Windows 同一输入语法）══════════

  test("translateKeysMac：命名键→key code；单字符→keystroke；修饰键组合 using {… down}") {
    assertEquals(DesktopWriteMac.translateKeysMac("Enter"), Right("key code 36"))
    assertEquals(DesktopWriteMac.translateKeysMac("Tab"), Right("key code 48"))
    assertEquals(DesktopWriteMac.translateKeysMac("Esc"), Right("key code 53"))
    assertEquals(DesktopWriteMac.translateKeysMac("a"), Right("keystroke \"a\""))
    assertEquals(DesktopWriteMac.translateKeysMac("A"), Right("keystroke \"a\""), "单字符小写规范化（keystroke 大写=Shift 语义）")
    assertEquals(DesktopWriteMac.translateKeysMac("+"), Right("keystroke \"+\""))
    assertEquals(DesktopWriteMac.translateKeysMac("Ctrl+C"), Right("keystroke \"c\" using {control down}"))
    assertEquals(DesktopWriteMac.translateKeysMac("Alt+F4"), Right("key code 118 using {option down}")) // F4=118
    assertEquals(DesktopWriteMac.translateKeysMac("Shift+Tab"), Right("key code 48 using {shift down}"))
    assertEquals(
      DesktopWriteMac.translateKeysMac("Ctrl+Shift+Esc"),
      Right("key code 53 using {control down, shift down}")
    )
    assertEquals(DesktopWriteMac.translateKeysMac("F1"), Right("key code 122"))
    assertEquals(DesktopWriteMac.translateKeysMac("F12"), Right("key code 111"))
  }

  test("translateKeysMac：自由文本/空串/纯修饰键拒绝（key 不是自由文本通道）") {
    assert(DesktopWriteMac.translateKeysMac("hello").isLeft, "free text must be refused")
    assert(DesktopWriteMac.translateKeysMac("").isLeft)
    assert(DesktopWriteMac.translateKeysMac("Ctrl").isLeft, "modifier alone must be refused")
    assert(DesktopWriteMac.translateKeysMac("password").isLeft, "bare word must be refused")
  }

  test("translateKeysMac：insert 无 macOS 键码 → 如实拒绝（不冒充）") {
    val r = DesktopWriteMac.translateKeysMac("Insert")
    assert(r.isLeft, "insert has no macOS key code — must refuse, not fake")
  }

  test("修饰键语义：ctrl→control down（字面映射，非 command 替身）；alt→option down") {
    val s = DesktopWriteMac.translateKeysMac("Ctrl+Alt+Delete").getOrElse("")
    assert(s.contains("control down") && s.contains("option down"), s)
    assert(!s.contains("command"), "v1 词表无 cmd——command 别名留待 Mac 实机批（深读文档记）")
  }

  // ══════════ 3. 密码框红线（AXSecureTextField 双层）══════════

  test("typeScript：AXSecureTextField 复查先于 set value 与 keystroke（顺序断言）") {
    val s = DesktopWriteMac.typeScript(app = Some("textedit"), window = None, text = "hi")
    val guardIdx = s.indexOf("AXSecureTextField")
    val setValueIdx = s.indexOf("set value of")
    val keystrokeIdx = s.indexOf("keystroke")
    assert(guardIdx >= 0, "type script must carry the secure-field role guard")
    assert(setValueIdx > guardIdx, "set value must come AFTER the guard")
    assert(keystrokeIdx > guardIdx, "keystroke must come AFTER the guard")
  }

  test("clickScript：AXSecureTextField 守卫先于 click（顺序断言）") {
    val s = DesktopWriteMac.clickScript(app = Some("safari"), window = Some("登录"), control = "go")
    val guardIdx = s.indexOf("AXSecureTextField")
    val clickIdx = s.indexOf("click ")
    assert(guardIdx >= 0 && clickIdx > guardIdx, s)
  }

  // ══════════ 4. 探针脚本只读红线 ══════════

  test("probeScript 只读红线：零输入动词（keystroke/click/key code/frontmost/set value/perform action）") {
    val s = DesktopWriteMac.probeScript(app = Some("textedit"), window = None)
    List("keystroke", "click", "key code", "frontmost", "set value", "perform action").foreach { verb =>
      assert(!s.contains(verb), s"probe script must not contain input verb `$verb`")
    }
    assert(s.contains("AXSecureTextField"), "probe must count secure fields")
    assert(s.contains("entire contents"), "probe walks the AX tree via entire contents")
  }

  test("probeScript 窗口/app 皆可缺省：两种单目标形状都能生成且引号纪律一致") {
    val a = DesktopWriteMac.probeScript(app = Some("finder"), window = None)
    val b = DesktopWriteMac.probeScript(app = None, window = Some("文档"))
    List(a, b).foreach { s =>
      assert(s.contains("PROBE=OK") && s.contains("PROBE=NOTFOUND"), "probe protocol lines must exist")
    }
  }

  // ══════════ 5. CGEvent（候选 2）脚本红线 ══════════

  test("clickPyScript：左/右键常量正确；零网络/零子进程/零求值") {
    val left = DesktopWriteMac.clickPyScript(10, 20, "left")
    val right = DesktopWriteMac.clickPyScript(10, 20, "right")
    assert(left.contains("kCGEventLeftMouseDown") && left.contains("kCGEventLeftMouseUp"))
    assert(right.contains("kCGEventRightMouseDown") && right.contains("kCGEventRightMouseUp"))
    List(left, right).foreach { s =>
      List("os.system", "subprocess", "eval(", "exec(", "open(", "__import__").foreach { bad =>
        assert(!s.contains(bad), s"CGEvent script must not contain `$bad`")
      }
    }
  }

  test("scrollPyScript：down=负 delta、up=正 delta；amount 等于循环次数") {
    val down = DesktopWriteMac.scrollPyScript("down", 3)
    val up = DesktopWriteMac.scrollPyScript("up", 2)
    assert(down.contains("-1") && !down.contains("+1)"), down)
    assert(up.contains("+1") || up.contains("1)"), up)
    assert(down.contains("range(3)"), down)
    assert(up.contains("range(2)"), up)
    assert(down.contains("CGEventCreateScrollWheelEvent") && down.contains("CGEventPost"), down)
  }

  // ══════════ 6. 探针输出解析（KEY=VALUE 协议）══════════

  private val probeOk =
    """PID=421
      |TITLE=未命名
      |RECT=0,0,800,600
      |PWD=0;2
      |PROBE=OK""".stripMargin

  test("parseProbeOutput：混合密码形状 → 放行（无命中）") {
    val r = DesktopWriteMac.parseProbeOutput(probeOk)
    assert(r.isDefined, "PROBE=OK sample must parse")
    val (info, hit) = r.get
    assertEquals(info.pid, Some(421L))
    assertEquals(info.title, "未命名")
    assertEquals(info.rect, Some((0, 0, 800, 600)))
    assert(hit.isEmpty, "mixed fields must not be a forbidden hit")
  }

  test("parseProbeOutput：全部密码框 → PASSWORD-FIELD 命中") {
    val all = probeOk.replace("PWD=0;2", "PWD=1;0")
    val r = DesktopWriteMac.parseProbeOutput(all)
    val hit = r.flatMap(_._2)
    assert(hit.isDefined, "all-secure window must be a forbidden hit")
    assertEquals(hit.get.code, DesktopWriteGate.CodePassword)
  }

  test("parseProbeOutput：NOTFOUND/缺协议行 → None") {
    assertEquals(DesktopWriteMac.parseProbeOutput("PROBE=NOTFOUND"), None)
    assertEquals(DesktopWriteMac.parseProbeOutput("garbage"), None)
  }

  // ══════════ 7. 平台分派 ══════════

  test("executorFor：mac → MacOsascriptExecutor；windows/其它 → PowerShellExecutor（Windows 腿逐字不变）") {
    // 三个执行体都是 object（引用等值即 equals），assertEquals 即身份断言。
    assertEquals(DesktopWrite.executorFor("mac os x"), DesktopWriteMac.MacOsascriptExecutor)
    assertEquals(DesktopWrite.executorFor("windows 11"), DesktopWrite.PowerShellExecutor)
    assertEquals(DesktopWrite.executorFor("linux"), DesktopWrite.PowerShellExecutor)
  }

end DesktopWriteMacSpec
