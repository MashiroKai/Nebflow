package nebflow.shared

import munit.FunSuite
import nebflow.cli.DetachedApply
import nebflow.core.{AutoStartAudit, AutoStartService, GuardPlan}

import java.nio.ByteBuffer
import java.nio.charset.{Charset, CodingErrorAction, MalformedInputException}

class WindowlessTaskActionSpec extends FunSuite:

  test("parseWindowsBuildFromVer: extracts build on Win11 / Win10 / Win7 (EN & ZH)") {
    assertEquals(
      WindowlessTaskAction.parseWindowsBuildFromVer("Microsoft Windows [Version 10.0.26300.10075]"),
      Some(26300)
    )
    assertEquals(
      WindowlessTaskAction.parseWindowsBuildFromVer("Microsoft Windows [版本 10.0.22631.4460]"),
      Some(22631)
    )
    assertEquals(
      WindowlessTaskAction.parseWindowsBuildFromVer("Microsoft Windows [Version 10.0.19045.3803]"),
      Some(19045)
    )
    assertEquals(
      WindowlessTaskAction.parseWindowsBuildFromVer("Microsoft Windows [Version 6.1.7601]"),
      Some(7601)
    )
  }

  test("wrapTaskAction (Win11 build >= 22000): uses conhost.exe --headless and preserves command/args") {
    val env = Map("SystemRoot" -> "C:\\Windows")
    val wrapped = WindowlessTaskAction.wrapTaskAction(
      "C:\\Windows\\System32\\WindowsPowerShell\\v1.0\\powershell.exe",
      "-NoProfile -File \"C:\\h\\guard.ps1\"",
      osBuild = Some(26300),
      env = env
    )
    assertEquals(wrapped.command, "C:\\Windows\\System32\\conhost.exe")
    assertEquals(
      wrapped.arguments,
      "--headless C:\\Windows\\System32\\WindowsPowerShell\\v1.0\\powershell.exe -NoProfile -File \"C:\\h\\guard.ps1\""
    )
    // Idempotent when already wrapped
    assertEquals(
      WindowlessTaskAction.wrapTaskAction(wrapped.command, wrapped.arguments, osBuild = Some(26300), env = env),
      wrapped
    )
    // Quotes command path containing spaces
    val spaced = WindowlessTaskAction.wrapTaskAction(
      "C:\\Program Files\\stand\\stand.cmd",
      "start --no-browser",
      osBuild = Some(26300),
      env = env
    )
    assertEquals(spaced.arguments, "--headless \"C:\\Program Files\\stand\\stand.cmd\" start --no-browser")
  }

  test("wrapTaskAction (pre-Win11 build < 22000): falls back to -WindowStyle Hidden") {
    val env = Map("SystemRoot" -> "C:\\Windows")
    val psWrapped = WindowlessTaskAction.wrapTaskAction(
      "C:\\Windows\\System32\\WindowsPowerShell\\v1.0\\powershell.exe",
      "-NoProfile -File \"C:\\h\\guard.ps1\"",
      osBuild = Some(19045),
      env = env
    )
    assertEquals(psWrapped.command, "C:\\Windows\\System32\\WindowsPowerShell\\v1.0\\powershell.exe")
    assert(psWrapped.arguments.startsWith("-WindowStyle Hidden -NoProfile"))

    val cmdWrapped = WindowlessTaskAction.wrapTaskAction(
      "C:\\stand\\stand.cmd",
      "start --no-browser",
      osBuild = Some(19045),
      env = env
    )
    assertEquals(cmdWrapped.command, "C:\\Windows\\System32\\WindowsPowerShell\\v1.0\\powershell.exe")
    assert(cmdWrapped.arguments.contains("-WindowStyle Hidden"))
    assert(cmdWrapped.arguments.contains("Start-Process"))
  }

  test("wrapHeadlessProcess: prepends conhost.exe --headless on Win11 and is idempotent") {
    val env = Map("SystemRoot" -> "C:\\Windows")
    val wrapped = WindowlessTaskAction.wrapHeadlessProcess(
      Seq("cmd", "/c", "echo ok"),
      osBuild = Some(26300),
      env = env
    )
    assertEquals(wrapped, Seq("C:\\Windows\\System32\\conhost.exe", "--headless", "cmd", "/c", "echo ok"))
    assertEquals(WindowlessTaskAction.wrapHeadlessProcess(wrapped, osBuild = Some(26300), env = env), wrapped)
  }

  test("All three product task XML renderers route through WindowlessTaskAction and keep InteractiveToken") {
    val guardXml = GuardPlan.renderWindowsTaskXml(
      "-NoProfile -File \"C:\\i\\nebflow-watchdog.win.ps1\" -EngineHome \"C:\\h\" -Port 6138",
      osBuild = Some(26300)
    )
    assert(guardXml.contains("conhost.exe</Command>"))
    assert(guardXml.contains("<Arguments>--headless "))
    assert(guardXml.contains("<LogonType>InteractiveToken</LogonType>"))

    val autoStartXml = AutoStartService.renderWindowsTaskXml(
      "C:\\Users\\admin\\AppData\\Local\\stand\\stand.cmd",
      "start --no-browser --home C:\\h --port 6138",
      osBuild = Some(26300)
    )
    assert(autoStartXml.contains("conhost.exe</Command>"))
    assert(autoStartXml.contains("<Arguments>--headless "))
    assert(autoStartXml.contains("<LogonType>InteractiveToken</LogonType>"))

    // AutoStartAudit compatibility on wrapped XML
    val snap = AutoStartAudit.parseWindowsTaskXml(autoStartXml).getOrElse(fail("parseWindowsTaskXml returned None"))
    assert(AutoStartAudit.isLauncherForm(snap.command, snap.arguments))
    assert(AutoStartAudit.looksEngineLike(snap.command, snap.arguments))
    assertEquals(AutoStartAudit.extractHomePort(snap.arguments), (Some("C:\\h"), Some(6138)))

    val applyXml = DetachedApply.renderWindowsTaskXml(
      "D:\\stand-data\\apply\\apply-restart.ps1",
      "2026-12-02T17:30:00",
      osBuild = Some(26300)
    )
    assert(applyXml.contains("conhost.exe</Command>"))
    assert(applyXml.contains("<Arguments>--headless "))
    assert(applyXml.contains("<LogonType>InteractiveToken</LogonType>"))
  }

  test(
    "ChildProcOutput: GBK schtasks output triggers MalformedInputException under strict UTF-8, decodes cleanly via decodeChildOutput"
  ) {
    val gbkMsg = "成功: 成功创建计划任务 \"StandApplyRestart\"。"
    val gbkBytes = gbkMsg.getBytes(Charset.forName("GBK"))

    // Red control: strict UTF-8 decoder (like scala.sys.process..!! under JDK 21) throws MalformedInputException
    intercept[MalformedInputException] {
      Charset
        .forName("UTF-8")
        .newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(gbkBytes))
    }

    // Green fix: ChildProcOutput.decodeChildOutput decodes without throwing
    assertEquals(ChildProcOutput.decodeChildOutput(gbkBytes), gbkMsg)
  }

end WindowlessTaskActionSpec
