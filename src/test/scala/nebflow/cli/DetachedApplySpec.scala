package nebflow.cli

import cats.effect.IO
import munit.CatsEffectSuite
import nebflow.core.hotrestart.InstallPointer
import nebflow.shared.PathUtil

import java.nio.file.{Files, StandardCopyOption}

/**
 * 台账 #916 detached apply 面 spec：脚本渲染（事实注入齐全、两平台同构）、
 * 注册决策矩阵、状态相 reconcile、two-phase update 的 stage/promote/回滚
 * 原子性。全部文件面落在临时沙箱，零真实进程、零真实端口。
 */
class DetachedApplySpec extends CatsEffectSuite:

  private def sandbox(): os.Path =
    val d = os.temp.dir()
    d

  private def planIn(root: os.Path, kind: DetachedApply.Kind = DetachedApply.Kind.Restart): DetachedApply.Plan =
    DetachedApply.Plan(
      kind = kind,
      dataRoot = root / "data",
      installDir = root / "bin",
      launcher = (root / "bin" / "stand").toString,
      port = 6138,
      layout = DetachedApply.Layout.Pointer,
      targetVersion = if kind == DetachedApply.Kind.Update then Some("2026.10.27-beta.1") else None,
      oldPid = Some(1234L),
      generation = 1698300000123L
    )

  // ── 渲染面：事实注入齐全（今天事故的教训——脚本不能瞎）────────────────

  test("bash script carries all injected facts (port, launcher, log, health url, deadlines)") {
    val p = planIn(sandbox())
    val s = DetachedApply.renderBash(p)
    val mustContain = List(
      "PORT='6138'",
      s"LAUNCHER='${p.launcher}'",
      s"APPLY_DIR='${DetachedApply.applyDir(p.dataRoot)}'",
      "http://127.0.0.1:${PORT}/api/health",
      "STOP_DEADLINE=90",
      "HEALTH_DEADLINE=180",
      "kind=restart",
      "set_phase running",
      "set_phase stopped",
      "set_phase done",
      "stop leg:",
      "start leg:",
      "state.json",
      s"STATE=\"$${APPLY_DIR}/state.json\"",
      "export STAND_HOME=",
      "export STAND_GATEWAY_PORT='6138'"
    )
    mustContain.foreach(fragment => assert(s.contains(fragment), s"missing '$fragment' in bash script"))
    // 隔离实例误伤批 2026-11-04 §2：停/起两腿（含 rollback 腿）把端口**显式**交出去，
    // 不靠继承 env —— launcher 新法则里隔离根的继承端口不算显式，靠 env 会静默打错口。
    // 修法⑦（12-02 E2E 实证）：根锚同理显式化 —— --home 也随腿显式交，隔离根的
    // env STAND_HOME 继承不足以把继承口转正（GatewayConfig PortRefusal 实证）。
    for leg <- List("stop", "start") do
      val frag = "\"$LAUNCHER\" " + leg + " --home \"$DATA_ROOT\" --port \"$PORT\""
      assert(s.contains(frag), s"missing explicit-home/port $leg leg: $frag")
    // 转义纪律：s-三引号串会处理转义——生成脚本必须拿到**字面**反斜杠序列
    // （printf 的 \n、tr 的 \t\r\n），不能被 Scala 提前变成真实控制字符。
    assert(s.contains("printf '%s apply: %s\\n'"), "printf format must carry a literal backslash-n")
    assert(s.contains("tr -d '\\t\\r\\n'"), "tr set must carry literal backslash escapes")
  }

  test(
    "bash script executes from an isolated data root and creates log parent before first log write".tag(
      munit.Tag("host-smoke")
    )
  ) {
    assume(sys.env.get("STAND_HOST_SMOKE").contains("1"), "absolute launchctl path cannot be safely stubbed")
    val root = sandbox()
    // Execution fixture must never address the protected gateway or a real PID.
    val p = planIn(root).copy(port = 49152, oldPid = None)
    val script = DetachedApply.renderBash(p)
    val tools = root / "tools"
    os.makeDir.all(tools)
    val launcher = root / "bin" / "stand"
    os.makeDir.all(launcher / os.up)
    os.write.over(launcher, "#!/bin/sh\nexit 0\n")
    os.perms.set(launcher, "rwxr-xr-x")
    os.write.over(tools / "lsof", "#!/bin/sh\nexit 0\n")
    os.write.over(tools / "curl", "#!/bin/sh\nprintf '{\\\"status\\\":\\\"ok\\\"}'\n")
    os.write.over(tools / "launchctl", "#!/bin/sh\nexit 0\n")
    os.write.over(tools / "uname", "#!/bin/sh\necho Linux\n")
    List("lsof", "curl", "launchctl", "uname").foreach(n => os.perms.set(tools / n, "rwxr-xr-x"))
    val scriptPath = p.dataRoot / "apply" / DetachedApply.ScriptNameBash
    os.makeDir.all(scriptPath / os.up)
    os.write.over(scriptPath, script)
    os.perms.set(scriptPath, "rwxr-xr-x")
    val builder = new ProcessBuilder("/bin/bash", scriptPath.toString).redirectErrorStream(true)
    builder.environment().put("PATH", tools.toString + ":/usr/bin:/bin")
    val process = builder.start()
    val output = scala.io.Source.fromInputStream(process.getInputStream).mkString
    val code = process.waitFor()
    assertEquals(code, 0, output)
    assert(os.exists(DetachedApply.logPath(p.dataRoot)), "first log write must create its parent")
    assert(os.read(DetachedApply.statePath(p.dataRoot)).contains("\"phase\":\"done\""))
  }

  test("bash update script asserts target version and has rollback leg") {
    val p = planIn(sandbox(), DetachedApply.Kind.Update)
    val s = DetachedApply.renderBash(p)
    assert(s.contains("TARGET_VERSION='2026.10.27-beta.1'"))
    assert(s.contains("ROLLBACK:"))
    assert(s.contains("set_phase rolled-back"))
    assert(s.contains("set_phase failed"))
    // 指针布局回滚 = previous-version 切回 current-version
    assert(s.contains("current-version"))
    assert(s.contains("previous-version"))
  }

  test("bash winsort rollback quarantines the staged jar instead of pointer flip") {
    val p = planIn(sandbox(), DetachedApply.Kind.Update)
      .copy(layout = DetachedApply.Layout.WinsortFlat)
    val s = DetachedApply.renderBash(p)
    assert(s.contains("quarantined staged jar"))
    assert(s.contains("bak-"))
  }

  test("bash script paths with single quotes survive (sh quoting)") {
    val root = sandbox()
    val p = planIn(root).copy(launcher = "/Users/o'neill/.stand/bin/stand")
    val s = DetachedApply.renderBash(p)
    assert(s.contains("'\\''"), "single-quoted escape expected")
  }

  test("windows script mirrors the bash semantics (stop/start/health/rollback/self-delete)") {
    val p = planIn(sandbox(), DetachedApply.Kind.Update)
    val s = DetachedApply.renderPowerShell(p)
    List(
      "$Port = 6138",
      "$TargetVersion = '2026.10.27-beta.1'",
      "function StopOld",
      "function StartNew",
      "function HealthOk",
      "function Rollback",
      "schtasks /Delete /F /TN",
      "SetPhase 'done' ''",
      "Invoke-RestMethod",
      "'logs\\apply-restart.log'",
      "$env:STAND_HOME = "
    ).foreach(fragment => assert(s.contains(fragment), s"missing '$fragment' in ps1 script"))
    // PowerShell 双引号串内 `$var:` 会被解析成 drive-qualified 变量 ⇒ 整脚本 ParserError 起不来
    // （`$env:` 合法、`${x}:` 已定界——两者都放行）
    assert(
      !s.matches("(?s).*\\$(?!env:)(?!\\{)[A-Za-z_][A-Za-z0-9_]*:.*"),
      "ps1 must not contain bare $var: interpolation"
    )
    assert(s.contains("${label}: health OK"), "interpolation must be ${label}-delimited")
  }

  test("windows task xml: battery gates off, ps1 path quoted, trigger set") {
    val p = planIn(sandbox())
    val cmds = scala.collection.mutable.ListBuffer.empty[List[String]]
    val fakeRun: DetachedApply.Run = c => IO { cmds += c; Right("ok") }
    for
      // forcePosix = Some(false) 强制 Windows 分支：本批新增（存量红清欠批 2026-10-30）——
      // 原调用未注力 ⇒ 宿主 OS（macOS CI/开发机）走上 launchd 腿，fakeRun 的 "ok"
      // 无数字段 ⇒ "cannot resolve uid" 红；两臂均须宿主无关（posix 臂已用 Some(true) 先例）。
      // psParse 注 None-恒过：本用例测注册命令序列，不拉真 powershell（解析闸另有专测）。
      r <- DetachedApply.register(p, fakeRun, forcePosix = Some(false), psParse = _ => IO.pure(None))
      _ = assert(r.isRight, s"registration expected to succeed, got $r")
      xml <- IO.blocking(
        new String(os.read.bytes(p.dataRoot / "apply" / s"${p.winTask}.xml"), java.nio.charset.StandardCharsets.UTF_16)
      )
      _ = assert(xml.contains("<DisallowStartIfOnBatteries>false</DisallowStartIfOnBatteries>"), xml)
      _ = assert(xml.contains("<StopIfGoingOnBatteries>false</StopIfGoingOnBatteries>"), xml)
      _ = assert(
        xml.contains("\\WindowsPowerShell\\v1.0\\powershell.exe"),
        "Full powershell path must be preserved inside the windowless task action (bare name unresolvable in TS service context)"
      )
      _ = assert(
        xml.contains("\\System32\\conhost.exe</Command>") || xml.contains("-WindowStyle Hidden"),
        "Task action must route through WindowlessTaskAction (conhost.exe --headless or -WindowStyle Hidden)"
      )
      _ = assert(xml.contains("-File \""), "ps1 path must stay quoted inside Arguments")
      _ = assert(!xml.contains("/TR"), "legacy /TR face must be gone")
      _ = assert(cmds.exists(c => c.contains("/XML")), "schtasks /Create /XML expected")
    yield ()
    end for
  }

  // ── 编码契约＋解析闸（apply 通道编码事故批 2026-12-02）───────────────────

  test("ps1 template is pure ASCII (PS 5.1 ANSI-read contract; em-dash 事故根因面)") {
    // 12-02 01:10 事故：模板带中文注释 + 无 BOM ⇒ PS 5.1 按 ANSI(GBK) 读 ⇒ 语法错
    // ⇒ 任务 exit 1 零动作。渲染面契约 = 纯 ASCII（含 em-dash 一并禁绝——12-01
    // 日志里 `鈥?` 乱码即 em-dash 落 GBK 日志的实锤）。
    val restart = DetachedApply.renderPowerShell(planIn(sandbox()))
    val update = DetachedApply.renderPowerShell(planIn(sandbox(), DetachedApply.Kind.Update))
    List(restart, update).foreach { s =>
      assert(DetachedApply.isPureAscii(s), s"ps1 render must be pure ASCII; offenders: ${nonAsciiSamples(s)}")
    }
  }

  test("ps1Bytes: ASCII stays BOM-free; non-ASCII gains UTF-8 BOM on Windows only") {
    val ascii = "Line1\r\nLine2"
    val cjk = "中文注释 # 注解"
    // ASCII：任何平台都无 BOM
    assertEquals(DetachedApply.ps1Bytes(ascii, isWindows = true).take(3).toList, "Lin".getBytes.toList)
    // 非 ASCII + Windows ⇒ 必带 UTF-8 BOM（EF BB BF）+ 内容 UTF-8
    val bommed = DetachedApply.ps1Bytes(cjk, isWindows = true)
    assertEquals(bommed.take(3).toList, List(0xef.toByte, 0xbb.toByte, 0xbf.toByte))
    assertEquals(
      new String(bommed.drop(3), java.nio.charset.StandardCharsets.UTF_8),
      cjk,
      "BOM 之后必须是原样 UTF-8 内容"
    )
    // 非 Windows（bash 面）不加 BOM
    assertEquals(
      DetachedApply.ps1Bytes(cjk, isWindows = false).toSeq,
      cjk.getBytes(java.nio.charset.StandardCharsets.UTF_8).toSeq
    )
  }

  test("parse gate: errors>0 ⇒ zero schtasks calls, FATAL log line, failed state, Left cause") {
    val p = planIn(sandbox())
    val cmds = scala.collection.mutable.ListBuffer.empty[List[String]]
    val fakeRun: DetachedApply.Run = c => IO { cmds += c; Right("ok") }
    val fakeParse: os.Path => IO[Option[String]] = _ => IO.pure(Some("line 71: unexpected token"))
    for
      r <- DetachedApply.register(p, fakeRun, forcePosix = Some(false), psParse = fakeParse)
      _ = assert(r.isLeft, s"parse errors must refuse registration, got $r")
      _ = assert(r.left.exists(_.contains("parse gate")), s"cause must name the gate: $r")
      _ = assert(cmds.isEmpty, s"schtasks must never be called on a failed gate, got $cmds")
      logTxt <- IO.blocking(os.read(DetachedApply.logPath(p.dataRoot)))
      _ = assert(logTxt.contains("FATAL"), "FATAL line must land in the apply log")
      _ = assert(logTxt.contains("parse gate"), "FATAL line must carry the cause")
      state <- IO.blocking(os.read(DetachedApply.statePath(p.dataRoot)))
      _ = assert(state.contains("\"phase\":\"failed\""), "terminal failed phase recorded")
      _ = assert(state.contains("parse gate"), "state cause carries the gate failure")
    yield ()
    end for
  }

  test("parse gate: clean pass ⇒ create+run issued (registration flow unchanged)") {
    val p = planIn(sandbox())
    val cmds = scala.collection.mutable.ListBuffer.empty[List[String]]
    val fakeRun: DetachedApply.Run = c => IO { cmds += c; Right("ok") }
    for
      r <- DetachedApply.register(p, fakeRun, forcePosix = Some(false), psParse = _ => IO.pure(None))
      _ = assert(r.isRight, s"clean parse must register, got $r")
      _ = assert(cmds.count(_.headOption.contains("schtasks")) == 2, s"create+run expected, got $cmds")
      state <- IO.blocking(os.read(DetachedApply.statePath(p.dataRoot)))
      _ = assert(state.contains("\"phase\":\"registered\""), "registered phase recorded")
    yield ()
    end for
  }

  test("restart legs pin --home/--port explicitly; task XML runs HighestAvailable (修法⑥⑦)") {
    // E2E 实证（12-02 10:02）：ps1 只靠 env STAND_HOME/STAND_GATEWAY_PORT 传锚，
    // 但隔离根拒绝把继承的 env 口当显式（GatewayConfig PortRefusal 文案）⇒ start 腿
    // 在隔离根必拒；管理员档引擎提权 ⇒ 默认 LeastPrivilege 任务的 Stop-Process
    // 必遭拒绝访问，兜底腿形同虚设。契约：launcher 调用显式带 --home（及 start 面
    // --port）；任务 XML 钉 RunLevel HighestAvailable（非管理员账户 = 普通令牌）。
    val p = planIn(sandbox())
    val fakeRun: DetachedApply.Run = _ => IO.pure(Right("ok"))
    for
      r <- DetachedApply.register(p, fakeRun, forcePosix = Some(false), psParse = _ => IO.pure(None))
      _ = assert(r.isRight, s"register must succeed, got $r")
      ps1 = os.read(p.dataRoot / "apply" / DetachedApply.ScriptNamePs1)
      _ = assert(ps1.contains("stop --home $DataRoot"), "stop leg must pin --home explicitly")
      _ = assert(ps1.contains("start --home $DataRoot --port $Port"), "start leg must pin --home/--port explicitly")
      // XML 落盘是 UTF-16LE+BOM（schtasks 解析契约）；os.read 按 UTF-8 解必乱码——按 LE 解
      xml = new String(
        os.read.bytes(p.dataRoot / "apply" / s"${p.winTask}.xml"),
        java.nio.charset.StandardCharsets.UTF_16LE
      )
      _ = assert(xml.contains("<RunLevel>HighestAvailable</RunLevel>"), "task XML must run HighestAvailable")
    yield ()
    end for
  }

  test(
    "livePsParse real leg (Windows): rendered ps1 parses clean; a broken ps1 reports its line".tag(
      munit.Tag("windows-real")
    )
  ) {
    // Windows 实机腿（只读 ParseFile）；非 Windows 无 PS 5.1 ⇒ assume 如实 SKIP，不假绿。
    assume(
      sys.props.getOrElse("os.name", "").toLowerCase.contains("win"),
      "requires a real PowerShell 5.1 Parser::ParseFile face"
    )
    val good = sandbox() / "apply" / "good.ps1"
    os.makeDir.all(good / os.up)
    os.write.over(good, DetachedApply.renderPowerShell(planIn(sandbox())))
    val bad = sandbox() / "apply" / "bad.ps1"
    os.makeDir.all(bad / os.up)
    os.write.over(bad, "# broken\nfunction Nope {\n  Write-Output 'unclosed'\n")
    for
      goodVerdict <- DetachedApply.livePsParse(good)
      _ = assertEquals(goodVerdict, None, "rendered ps1 must parse clean on PS 5.1")
      badVerdict <- DetachedApply.livePsParse(bad)
      _ = assert(badVerdict.nonEmpty, "a syntactically broken ps1 must be reported")
      _ = assert(badVerdict.exists(_.contains("line")), s"report should name a line: $badVerdict")
    yield ()
    end for
  }

  private def nonAsciiSamples(s: String): String =
    s.linesIterator.filterNot(DetachedApply.isPureAscii).take(5).mkString(" | ")

  test("state json renderer escapes cause quotes") {
    val s = DetachedApply.renderStateJson("update", "failed", 6138, Some("v1"), Some("boom \"quoted\""), "t")
    assert(s.contains("\"cause\":\"boom \\\"quoted\\\"\""))
  }

  // ── 注册面：OS 命令注入口（零真实 schtasks/launchctl）───────────────────

  test("windows registration issues create+run with the generated ps1 path") {
    val p = planIn(sandbox())
    val cmds = scala.collection.mutable.ListBuffer.empty[List[String]]
    val fakeRun: DetachedApply.Run = c => IO { cmds += c; Right("ok") }
    for
      // 同 windows-task-xml 用例：forcePosix = Some(false) 强制 Windows 分支（宿主无关）；
      // psParse 注 None-恒过（解析闸另有专测）。
      r <- DetachedApply.register(p, fakeRun, forcePosix = Some(false), psParse = _ => IO.pure(None))
      _ = assert(r.isRight, s"registration expected to succeed, got $r")
      _ = assert(
        cmds.exists(c => c.headOption.contains("schtasks") && c.contains("/Create")),
        "schtasks /Create expected"
      )
      _ = assert(cmds.exists(c => c.headOption.contains("schtasks") && c.contains("/Run")), "schtasks /Run expected")
      state <- IO.blocking(os.read(DetachedApply.statePath(p.dataRoot)))
      _ = assert(state.contains("\"phase\":\"registered\""), "registered phase recorded")
    yield ()
  }

  test("posix registration resolves uid first, then bootstraps and kickstarts launchd") {
    val p = planIn(sandbox())
    val cmds = scala.collection.mutable.ListBuffer.empty[List[String]]
    val fakeRun: DetachedApply.Run = c =>
      IO {
        cmds += c
        if c.take(2) == List("id", "-u") then Right("501")
        else Right("ok")
      }
    // forcePosix 注入：任何宿主 OS 上都验证 launchd 面的注册命令序列
    for
      r <- DetachedApply.register(p, fakeRun, forcePosix = Some(true))
      _ = assert(r.isRight, s"registration expected to succeed, got $r")
      _ = assert(cmds.exists(_ == List("id", "-u")), "uid resolved first (no $(id -u) through argv)")
      _ = assert(cmds.exists(c => c.take(2) == List("/bin/launchctl", "bootstrap")))
      _ = assert(
        cmds.exists(c =>
          c.take(2) == List("/bin/launchctl", "kickstart") && c.last.endsWith("gui/501/" + DetachedApply.macLabel(p))
        )
      )
      _ = assert(os.exists(DetachedApply.macPlist(p)), "plist written")
    yield ()
  }

  test("registration refuses to inject an unsafe version literal") {
    val p = planIn(sandbox(), DetachedApply.Kind.Update)
      .copy(targetVersion = Some("x'; rm -rf ~; '1"))
    val cmds = scala.collection.mutable.ListBuffer.empty[List[String]]
    for
      r <- DetachedApply.register(p, c => IO { cmds += c; Right("ok") })
      _ = assert(r.isLeft, "unsafe plan must be refused")
      _ = assert(cmds.isEmpty, "no OS command may run for an unsafe plan")
    yield ()
  }

  // ── 状态相 reconcile（中断安全证据链）────────────────────────────────────

  test("reconcileOnBoot rewrites an in-flight phase to interrupted and reports a warn line") {
    val root = sandbox()
    val p = planIn(root, DetachedApply.Kind.Update)
    os.makeDir.all(DetachedApply.applyDir(p.dataRoot))
    os.write.over(
      DetachedApply.statePath(p.dataRoot),
      DetachedApply.renderStateJson("update", "starting", 6138, Some("2026.10.27-beta.1"), None, "t")
    )
    for
      line <- DetachedApply.reconcileOnBoot(p.dataRoot)
      _ = assert(line.isDefined, "warn line expected for an in-flight phase")
      _ = assert(os.read(DetachedApply.statePath(p.dataRoot)).contains("\"phase\":\"interrupted\""))
    yield ()
  }

  test("reconcileOnBoot is silent for terminal phases and missing files") {
    val root = sandbox()
    val p = planIn(root)
    for
      none <- DetachedApply.reconcileOnBoot(root / "nope")
      _ = assert(none.isEmpty, "missing state file → no reconcile line")
      _ <- IO.blocking {
        os.makeDir.all(DetachedApply.applyDir(p.dataRoot))
        os.write.over(
          DetachedApply.statePath(p.dataRoot),
          DetachedApply.renderStateJson("restart", "done", 6138, None, None, "t")
        )
      }
      terminal <- DetachedApply.reconcileOnBoot(p.dataRoot)
      _ = assert(terminal.isEmpty, "terminal phase → silent")
    yield ()
  }

  // ── two-phase update：Phase1 staging 契约 ────────────────────────────────

  test("stage: version parsed from jar name, sha recorded, copy lands atomically") {
    val root = sandbox()
    val bin = root / "bin"
    os.makeDir.all(bin)
    val jar = root / "stand-assembly-2026.10.27-beta.1.jar"
    os.write.over(jar, "JARBYTES-1")
    val res = UpdateStage.stage(jar, bin, DetachedApply.Layout.Pointer)
    res.map {
      case Left(e) => fail(s"expected staged, got: $e")
      case Right(s) =>
        assertEquals(s.version, "2026.10.27-beta.1")
        assertEquals(s.idempotentHit, false)
        assert(os.exists(os.Path(s.stagedPath)))
        assert(
          !os.exists(os.Path(s.stagedPath) / os.up / s"${s.jarName}.part"),
          "no .part residue in the selection face"
        )
    }
  }

  test("stage: same version same content = idempotent hit (zero rewrite); different content refused") {
    val root = sandbox()
    val bin = root / "bin"
    val jar = root / "stand-assembly-2026.10.27-beta.1.jar"
    os.write.over(jar, "JARBYTES-1")
    for
      first <- UpdateStage.stage(jar, bin, DetachedApply.Layout.Pointer)
      _ = assert(first.isRight, s"first stage expected ok: ${first.swap.toOption.getOrElse("")}")
      second <- UpdateStage.stage(jar, bin, DetachedApply.Layout.Pointer)
      _ = second match
        case Right(s) => assertEquals(s.idempotentHit, true)
        case Left(e) => fail(e)
      _ <- IO.blocking(os.write.over(jar, "JARBYTES-2"))
      third <- UpdateStage.stage(jar, bin, DetachedApply.Layout.Pointer)
      _ = third match
        case Left(e) => assert(e.contains("DIFFERENT content"))
        case Right(s) => fail(s"expected refusal, got $s")
    yield ()
  }

  test("stage: winsort layout rejects a non-winsort-parseable version (dead jar would sit in the scan face)") {
    val root = sandbox()
    val bin = root / "bin"
    val jar = root / "stand-assembly-2026.10.27-dev.38b81eb4f.jar"
    os.write.over(jar, "JARBYTES")
    for
      refused <- UpdateStage.stage(jar, bin, DetachedApply.Layout.WinsortFlat)
      _ = refused match
        case Left(e) => assert(e.contains("not winsort-selectable"))
        case Right(s) => fail(s"expected refusal, got $s")
      // 指针布局接受该形状（指针直名，不依赖排序）
      ok <- UpdateStage.stage(jar, bin, DetachedApply.Layout.Pointer)
      _ = assert(ok.isRight, s"pointer layout accepts dev-shaped versions: ${ok.swap.toOption.getOrElse("")}")
    yield ()
  }

  // ── two-phase update：Phase2 指针晋升契约 ────────────────────────────────

  test("promote: flips current+previous atomically; refuses a version with no jar on disk") {
    val root = sandbox()
    val bin = root / "bin"
    val vd = InstallPointer.versionDir(bin, "2026.10.27-beta.1")
    os.makeDir.all(vd)
    os.write.over(vd / "stand-assembly-2026.10.27-beta.1.jar", "NEW")
    os.makeDir.all(InstallPointer.versionDir(bin, "2026.10.26-beta.1"))
    os.write.over(InstallPointer.versionDir(bin, "2026.10.26-beta.1") / "stand-assembly-2026.10.26-beta.1.jar", "OLD")

    for
      _ <- DetachedApplySpecAccess.writeTrimmedIO(InstallPointer.currentPath(bin), "2026.10.26-beta.1")
      promoted <- InstallPointer.promote(bin, "2026.10.27-beta.1")
      _ = promoted match
        case Left(e) => fail(e)
        case Right((cur, prev)) =>
          assertEquals(cur, "2026.10.27-beta.1")
          assertEquals(prev, "2026.10.26-beta.1")
          assertEquals(os.read(InstallPointer.currentPath(bin)).trim, "2026.10.27-beta.1")
          assertEquals(os.read(InstallPointer.previousPath(bin)).trim, "2026.10.26-beta.1")
      // 无包版本拒绝晋升，指针零改动
      refused <- InstallPointer.promote(bin, "2026.10.28-beta.1")
      _ = refused match
        case Left(e) =>
          assert(e.contains("refusing to promote"))
          assertEquals(os.read(InstallPointer.currentPath(bin)).trim, "2026.10.27-beta.1")
        case Right(_) => fail("expected refusal for a jarless version")
    yield ()
    end for
  }

  test("update registration failure restores the pre-promote pointers") {
    val root = sandbox()
    val bin = root / "bin"
    val vd = InstallPointer.versionDir(bin, "2026.10.27-beta.1")
    os.makeDir.all(vd)
    os.write.over(vd / "stand-assembly-2026.10.27-beta.1.jar", "NEW")
    // 用两个阶段重演 twoPhaseLocal 的 promote→register-fail→restore 腿
    for
      _ <- DetachedApplySpecAccess.writeTrimmedIO(InstallPointer.currentPath(bin), "2026.10.26-beta.1")
      _ <- DetachedApplySpecAccess.writeTrimmedIO(InstallPointer.previousPath(bin), "2026.10.21-beta.2")
      preCur <- InstallPointer.readCurrent(bin)
      prePrev <- InstallPointer.readPrevious(bin)
      _ <- InstallPointer.promote(bin, "2026.10.27-beta.1")
      // 注册失败注入：register 恒 Left
      restored <- IO
        .pure(Left("schtasks unavailable"): Either[String, String])
        .flatMap {
          case Right(_) => IO.raiseError[Unit](new AssertionError("expected registration failure"))
          case Left(_) =>
            InstallPointer.writePointers(bin, preCur.getOrElse(""), prePrev).as(())
        }
      _ = assert(restored == ())
      cur = os.read(InstallPointer.currentPath(bin)).trim
      prev = os.read(InstallPointer.previousPath(bin)).trim
      _ = assertEquals(cur, "2026.10.26-beta.1")
      _ = assertEquals(prev, "2026.10.21-beta.2")
    yield ()
    end for
  }

  // ── launcher 解析 ────────────────────────────────────────────────────────

  test("resolveLauncher honours the STAND_LAUNCHER override before platform defaults") {
    val got =
      nebflow.core.RestartHelper.resolveLauncher(Map("STAND_LAUNCHER" -> "/opt/x/stand"), "/tmp/u", isWindows = false)
    assertEquals(got, Some("/opt/x/stand"))
  }

  test("缺陷⑥: resolveLauncher honours INSTALL_DIR so an isolated install can still update") {
    // 2026-11-21 跨机 E2E 实测：隔离实例装在 C:\stand-e2e\bin（INSTALL_DIR 给的就是它），
    // 而 resolveLauncher 只认 STAND_LAUNCHER 与平台缺省 ⇒ `stand update --from <jar>`
    // 直接报 "stand launcher not found"。装得下却更新不了 = 安装面验收不成立。
    val root = sandbox()
    val bin = root / "custom-install-dir"
    os.makeDir.all(bin)
    os.write.over(bin / "stand", "#!/bin/sh\n") // posix launcher 名 = 品牌 lowerName
    val got = nebflow.core.RestartHelper.resolveLauncher(
      Map("INSTALL_DIR" -> bin.toString),
      "/tmp/u",
      isWindows = false
    )
    assertEquals(got, Some((bin / "stand").toString))

    // 负控：INSTALL_DIR 指向没有 launcher 的目录 ⇒ 不静默接受，继续落到平台缺省判定
    val empty = root / "no-launcher-here"
    os.makeDir.all(empty)
    val fallback =
      nebflow.core.RestartHelper.resolveLauncher(Map("INSTALL_DIR" -> empty.toString), "/tmp/u", isWindows = false)
    assert(!fallback.exists(_.startsWith(empty.toString)), s"空目录不得被当成安装根：$fallback")

    // STAND_LAUNCHER 仍然最优先（既有契约不被这条补丁改动）
    assertEquals(
      nebflow.core.RestartHelper.resolveLauncher(
        Map("STAND_LAUNCHER" -> "/opt/x/stand", "INSTALL_DIR" -> bin.toString),
        "/tmp/u",
        isWindows = false
      ),
      Some("/opt/x/stand")
    )
  }

  test("defaultPlan wires layout detection from the launcher directory") {
    val root = sandbox()
    val bin = root / "bin"
    os.makeDir.all(bin)
    os.write.over(bin / "current-version", "2026.10.26-beta.1\n")
    val plan = DetachedApply.Plan(
      kind = DetachedApply.Kind.Update,
      dataRoot = root / "data",
      installDir = bin,
      launcher = (bin / "stand").toString,
      port = 6138,
      layout = DetachedApply.detectLayout(bin),
      targetVersion = Some("2026.10.27-beta.1")
    )
    assertEquals(plan.layout, DetachedApply.Layout.Pointer)
  }

  // ── C1 子进程输出解码 + rc 权威（GBK 控制台批 2026-12-01 · #3606 阶段二）──

  private val isWin: Boolean = sys.props.getOrElse("os.name", "").toLowerCase.contains("win")

  test("decodeChildOutput: GBK console bytes (schtasks 中文文案) decode correctly") {
    // #3605 事故缺陷一：中文 Windows 的 schtasks 控制台输出是 GBK 字节，旧实现
    // 按 UTF-8 严格解码抛 MalformedInputException，把 rc=0 的成功误判成注册失败。
    val text = "成功: 计划任务 \"StandApplyRestart\" 已创建。"
    val gbk = text.getBytes("GBK")
    // 前置：这批字节不是合法严格 UTF-8（否则用例测不到 fall-through 腿）
    assert(!java.util.Arrays.equals(gbk, text.getBytes(java.nio.charset.StandardCharsets.UTF_8)))
    assertEquals(nebflow.shared.ChildProcOutput.decodeChildOutput(gbk), text)
  }

  test("decodeChildOutput: REAL captured schtasks console bytes (chcp 936) decode via the GBK leg") {
    // 实机捕获 evidence/schtasks-raw.bin（2026-12-01，chcp=936）前 64 字节；
    // PowerShell 严格 UTF-8 解码实证抛异常（evidence/strict-utf8-throw.out.txt）。
    val hex =
      "0d0acec4bcfebcd03a205c0d0ad6f7bb" +
        "fac3fb3a202020202020204445534b54" +
        "4f502d535045335544410d0ac8cecef1" +
        "c3fb3a202020202020205c5374616e64"
    val bytes = hex.grouped(2).map(Integer.parseInt(_, 16).toByte).toArray
    assertEquals(bytes.length, 64)
    assertEquals(
      nebflow.shared.ChildProcOutput.decodeChildOutput(bytes),
      "\r\n文件夹: \\\r\n主机名:       DESKTOP-SPE3UDA\r\n任务名:       \\Stand"
    )
  }

  test("decodeChildOutput: strict UTF-8 round-trips byte-exact; empty ⇒ empty; garbage never throws") {
    val text = "stand update ok — 中文版本 2026.12.01"
    assertEquals(
      nebflow.shared.ChildProcOutput.decodeChildOutput(text.getBytes(java.nio.charset.StandardCharsets.UTF_8)),
      text
    )
    assertEquals(nebflow.shared.ChildProcOutput.decodeChildOutput(Array.emptyByteArray), "")
    // 永不抛（ISO-8859-1 兜底腿）：任意非法字节序列都有答案
    val _ = nebflow.shared.ChildProcOutput.decodeChildOutput(Array[Byte](0xff.toByte, 0x81.toByte))
  }

  test("liveRun: exit code is the sole authority — rc=0 with noisy output ⇒ Right") {
    val cmd = if isWin then List("cmd", "/c", "echo ok") else List("sh", "-c", "echo ok")
    for
      r <- DetachedApply.liveRun(cmd)
      _ = r match
        case Right(out) => assert(out.contains("ok"), out)
        case Left(e) => fail(s"rc=0 must be Right, got: $e")
    yield ()
  }

  test("liveRun: rc≠0 ⇒ Left carrying the exit code AND the raw output fragment") {
    val cmd = if isWin then List("cmd", "/c", "echo boom & exit /b 1") else List("sh", "-c", "echo boom; exit 1")
    for
      r <- DetachedApply.liveRun(cmd)
      _ = r match
        case Left(e) =>
          assert(e.contains("rc=1"), s"error text must carry the exit code: $e")
          assert(e.contains("boom"), s"error text must carry the raw output fragment: $e")
        case Right(out) => fail(s"rc=1 must be Left, got: $out")
    yield ()
  }

  // ── C3 回滚版本门（#3605 事故缺陷三）+ 归属删任务（残留任务批）─────────

  test("ps1: rollback version rides the plan and gates BOTH legs (start=Target, rollback=Rollback)") {
    val p = planIn(sandbox(), DetachedApply.Kind.Update)
      .copy(targetVersion = Some("2026.10.27-beta.1"), rollbackVersion = Some("2026.10.26-beta.1"))
    val s = DetachedApply.renderPowerShell(p)
    assert(s.contains("$RollbackVersion = '2026.10.26-beta.1'"), "rollback version literal must be injected")
    assert(
      s.contains("WaitHealth $HealthDeadlineSec 'rollback leg' $RollbackVersion"),
      "rollback leg health gate must assert the ROLLBACK version"
    )
    assert(
      s.contains("WaitHealth $HealthDeadlineSec 'start leg' $TargetVersion"),
      "start leg health gate must assert the TARGET version"
    )
    assert(s.contains("rollback version gate:"), "the gate line must name which version it asserted")
  }

  test("ps1: no rollback version ⇒ status-only gate (never fabricates a version)") {
    val p = planIn(sandbox(), DetachedApply.Kind.Update)
    val s = DetachedApply.renderPowerShell(p)
    assert(s.contains("$RollbackVersion = $null"), "absence must render an explicit null")
    assert(s.contains("'status-only'"), "health gate degrades to status-only, never invents a version")
  }

  test("bash mirrors the rollback version gate (expect-version arg on health_ok/wait_health)") {
    val p = planIn(sandbox(), DetachedApply.Kind.Update).copy(rollbackVersion = Some("2026.10.26-beta.1"))
    val s = DetachedApply.renderBash(p)
    assert(s.contains("ROLLBACK_VERSION='2026.10.26-beta.1'"))
    assert(s.contains("\"$LAUNCHER\" start --port \"$PORT\""), "bash mirror: explicit-port start leg")
    assert(s.contains("wait_health \"$HEALTH_DEADLINE\" \"rollback leg\" \"$ROLLBACK_VERSION\""))
    assert(s.contains("wait_health \"$HEALTH_DEADLINE\" \"start leg\" \"$TARGET_VERSION\""))
    assert(s.contains("if health_ok \"$3\""), "health gate reads the expect-version argument")
  }

  test("ps1: update failure paths delete ONLY an owned task (path-guard before /Delete)") {
    val p = planIn(sandbox(), DetachedApply.Kind.Update)
    val s = DetachedApply.renderPowerShell(p)
    assert(s.contains("function Remove-TaskIfOurs"), "owned-guard cleanup function must exist")
    assert(s.contains("Join-Path $ApplyDir 'apply-restart.ps1'"), "ownership = Exec path of THIS apply script")
    assert(s.contains("$xml.Contains($ownPath)"), "query result must match the owner path before deleting")
    assert(s.contains("schtasks /Query /TN $TaskName /XML"), "ownership proof comes from the /XML query")
    // 两条 update 失败腿先清自己的任务再退出（残留任务批 2026-12-01）
    assert(s.contains("Remove-TaskIfOurs; exit 3"), "stop-leg failure path must clean the owned task")
    assert(s.contains("Remove-TaskIfOurs; exit 4"), "health-gate failure path must clean the owned task")
    // restart 腿仍是无条件删（本 apply 的任务本来就是自己注册的，语义不变）
    assert(s.contains("schtasks /Delete /F /TN"))
  }

  test("registration refuses an unsafe rollback version literal (zero OS commands)") {
    val p = planIn(sandbox(), DetachedApply.Kind.Update).copy(rollbackVersion = Some("bad'; rm -rf ~"))
    val cmds = scala.collection.mutable.ListBuffer.empty[List[String]]
    for
      r <- DetachedApply.register(p, c => IO { cmds += c; Right("ok") })
      _ = assert(r.isLeft, "unsafe rollback version must be refused")
      _ = assert(r.swap.toOption.getOrElse("").contains("invalid rollback version literal"), r)
      _ = assert(cmds.isEmpty, "no OS command may run for an unsafe plan")
    yield ()
  }

  test("twoPhaseLocal: health version snapshot rides the registered plan as rollbackVersion") {
    // defaultPlan 经显式注入属性解析 launcher（不读宿主 env）⇒ 装配臂只在已注入
    // stand.launcher 的宿主上跑；宿主无关的契约由上面渲染/注册面用例覆盖。
    val injectedEnv = sys.props.get("stand.launcher").map("STAND_LAUNCHER" -> _).toMap
    val launcherOpt =
      nebflow.core.RestartHelper.resolveLauncher(injectedEnv, sys.props.getOrElse("user.home", ""), isWin)
    assume(launcherOpt.isDefined, "no stand.launcher sys prop set — assembly arm not runnable on this host")
    val root = sandbox()
    val bin = root / "bin"
    os.makeDir.all(bin)
    val jar = root / "stand-assembly-2026.12.01-beta.1.jar"
    os.write.over(jar, "JARBYTES-TPL")
    var captured: Option[DetachedApply.Plan] = None
    val original = PathUtil.dataRoot
    val io = for
      _ <- IO {
        PathUtil.setDataRoot(root / "data")
        // 引擎在跑的形状：台账记着自己（活 pid）——快路径，零端口探测
        os.write.over(
          root / "data" / ".pid",
          s"${java.lang.ProcessHandle.current().pid()}\n",
          createFolders = true
        )
        // 沙箱配置端口 61899：connectProbeAccepted 落在沙箱口，绝不碰 6138
        os.write.over(
          nebflow.shared.PathUtil.configJsonWritePath(root / "data"),
          """{"port":61899}""",
          createFolders = true
        )
      }
      staged = UpdateStage.Staged(
        version = "2026.12.01-beta.1",
        sha256 = "abc123",
        jarName = "stand-assembly-2026.12.01-beta.1.jar",
        stagedPath = (bin / "stand-assembly-2026.12.01-beta.1.jar").toString,
        layout = DetachedApply.Layout.WinsortFlat,
        idempotentHit = false
      )
      outcome <- UpdateCommand.UpdateRun.twoPhaseLocal(
        jar,
        stageOnly = false,
        resolveL = () => Some((bin / "stand.cmd").toString), // 沙箱安装根（无 current-version ⇒ winsort ⇒ promote 无写面）
        doStage = (_, _, _) => IO.pure(Right(staged)),
        doRegister = p => IO { captured = Some(p); Right("registered") },
        fetchHealthVersion = IO.pure(Some("2026.10.26-beta.1"))
      )
      _ = assert(captured.isDefined, "doRegister was never called — engineRunning arm did not fire")
      plan = captured.get
      _ = assertEquals(plan.rollbackVersion, Some("2026.10.26-beta.1"))
      _ = assertEquals(plan.port, 61899)
      _ = assertEquals(plan.targetVersion, Some("2026.12.01-beta.1"))
      _ = outcome match
        case CliResult.Text(lines) => assert(lines.mkString("\n").contains("detached apply registered"), lines)
        case CliResult.Error(msg, _) => fail(s"expected success face, got error: $msg")
        case other => fail(s"unexpected CliResult: $other")
    yield ()
    io.guarantee(IO { PathUtil.setDataRoot(original) })
  }

  test("launchd plist sets AbandonProcessGroup=true to prevent cleanup from killing daemon child") {
    val root = sandbox()
    val plist = DetachedApply.renderPlist("space.mystand.stand-apply-1", root / "apply" / "apply-restart.sh")
    assert(plist.contains("<key>AbandonProcessGroup</key><true/>"), plist)
  }

  test("bash script captures stop leg error and retries --force for verified same-home listener") {
    val p = planIn(sandbox())
    val s = DetachedApply.renderBash(p)
    assert(s.contains("is_verified_same_home_listener"), "missing same-home listener check")
    assert(s.contains("--force"), "missing --force fallback for verified same-home listener")
    assert(s.contains("STOP_ERROR="), "missing STOP_ERROR capture")
    assert(s.contains("set_phase failed \"$__stop_cause\""), "missing failed phase cause propagation")
  }

  test("readState & formatFailureNotice expose failed apply cause and recovery guidance") {
    val root = sandbox()
    val dataRoot = root / "data"
    os.makeDir.all(DetachedApply.applyDir(dataRoot))
    val failedJson = DetachedApply.renderStateJson(
      kind = "restart",
      phase = "failed",
      port = 6138,
      targetVersion = None,
      cause = Some("stop leg rc=1: instance ownership is unknown"),
      ts = "2026-12-10 10:49:00"
    )
    os.write.over(DetachedApply.statePath(dataRoot), failedJson)
    for
      stOpt <- DetachedApply.readState(dataRoot)
      _ = assert(stOpt.isDefined)
      notice = stOpt.flatMap(DetachedApply.formatFailureNotice(_, dataRoot))
      _ = assert(notice.exists(_.contains("stop leg rc=1: instance ownership is unknown")), notice.toString)
      _ = assert(notice.exists(_.contains("recovery:")), notice.toString)
      _ = assert(
        DetachedApply.formatFailureNotice(stOpt.get.copy(phase = "done"), dataRoot).isEmpty,
        "done phase must not emit failure notice"
      )
    yield ()
  }

end DetachedApplySpec

/** writeTrimmed 是 private——spec 经公开包裹使用（测试面单独放行）。 */
object DetachedApplySpecAccess:

  def writeTrimmedIO(path: os.Path, value: String): IO[Unit] =
    IO.blocking {
      os.makeDir.all(path / os.up)
      val tmp = path / os.up / s".${path.last}.spec-tmp"
      os.write.over(tmp, value.trim + "\n", createFolders = true)
      Files.move(
        tmp.toNIO,
        path.toNIO,
        StandardCopyOption.REPLACE_EXISTING,
        StandardCopyOption.ATOMIC_MOVE
      )
    }
