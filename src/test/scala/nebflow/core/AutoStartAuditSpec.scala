package nebflow.core

import munit.FunSuite

/**
 * 宿主保护第一期（要做③ + 接手 r2 追加）：自启自检面纯解析矩阵。样张取自
 * 本机 2026-12-02 实采（`\NebflowAutoStart` 的 schtasks /query /xml 输出），
 * 提权样张按 Export-ScheduledTask 同形构造。零 IO —— 枚举/产品任务查询两条
 * 效应腿不在本 spec（Windows 实机验证走 `stand autostart audit` 实跑）。
 */
class AutoStartAuditSpec extends FunSuite:

  /** 本机实采（2026-12-02）：jar 形态、无 RunLevel（= Limited）、LogonTrigger、钉 home/port。 */
  private val liveProductXml =
    """<?xml version="1.0" encoding="UTF-16"?>
<Task version="1.2" xmlns="http://schemas.microsoft.com/windows/2004/02/mit/task">
  <RegistrationInfo>
    <URI>\NebflowAutoStart</URI>
  </RegistrationInfo>
  <Principals>
    <Principal id="Author">
      <UserId>S-1-5-21-844170542-3709848227-4026000949-1001</UserId>
      <LogonType>InteractiveToken</LogonType>
    </Principal>
  </Principals>
  <Settings>
    <DisallowStartIfOnBatteries>false</DisallowStartIfOnBatteries>
    <ExecutionTimeLimit>PT0S</ExecutionTimeLimit>
  </Settings>
  <Triggers>
    <LogonTrigger />
  </Triggers>
  <Actions Context="Author">
    <Exec>
      <Command>C:\Windows\System32\WindowsPowerShell\v1.0\powershell.exe</Command>
      <Arguments>-NoProfile -ExecutionPolicy Bypass -Command ""C:\Program Files\Eclipse Adoptium\jdk-21.0.13.10002-hotspot/bin/java.exe" --add-opens java.base/java.lang=ALL-UNNAMED -jar "C:\Users\admin\AppData\Local\stand\stand-assembly-2026.11.30.4.jar" start --no-browser --home "C:\Users\admin\.stand" --port 6138"</Arguments>
    </Exec>
  </Actions>
</Task>"""

  /** 蓝屏夜旁路任务 `\StandEngine` 的镜像形态（写死旧包 + 提权）。 */
  private val bypassElevatedXml =
    """<?xml version="1.0" encoding="UTF-16"?>
<Task version="1.2" xmlns="http://schemas.microsoft.com/windows/2004/02/mit/task">
  <Principals>
    <Principal id="Author">
      <UserId>S-1-5-21-844170542-3709848227-4026000949-1001</UserId>
      <LogonType>InteractiveToken</LogonType>
      <RunLevel>HighestAvailable</RunLevel>
    </Principal>
  </Principals>
  <Triggers>
    <LogonTrigger />
  </Triggers>
  <Actions Context="Author">
    <Exec>
      <Command>C:\Windows\System32\WindowsPowerShell\v1.0\powershell.exe</Command>
      <Arguments>-NoProfile -ExecutionPolicy Bypass -Command ""C:\Program Files\Eclipse Adoptium\jdk-21/bin/java.exe" --add-opens java.base/java.lang=ALL-UNNAMED -jar "D:\stand-tmp\start-dir\stand-assembly-2026.11.28-beta.1.jar" start"</Arguments>
    </Exec>
  </Actions>
</Task>"""

  // ── XML 解析 ───────────────────────────────────────────────────────────

  test("parseWindowsTaskXml: 实采样张 — jar 形态、无 RunLevel、LogonTrigger、SID") {
    val snap = AutoStartAudit.parseWindowsTaskXml(liveProductXml).getOrElse(fail("should parse"))
    assertEquals(snap.runLevel, None) // 无 RunLevel 元素 = 缺省 LeastPrivilege（非提权）
    assert(snap.logonTrigger)
    assertEquals(
      snap.command,
      "C:\\Windows\\System32\\WindowsPowerShell\\v1.0\\powershell.exe"
    )
    assertEquals(snap.principalSid, Some("S-1-5-21-844170542-3709848227-4026000949-1001"))
    assertEquals(
      AutoStartAudit.extractJarPath(snap.command, snap.arguments),
      Some("C:\\Users\\admin\\AppData\\Local\\stand\\stand-assembly-2026.11.30.4.jar")
    )
    val (home, port) = AutoStartAudit.extractHomePort(snap.arguments)
    assertEquals(home, Some("C:\\Users\\admin\\.stand"))
    assertEquals(port, Some(6138))
  }

  test("parseWindowsTaskXml: 提权样张 RunLevel=HighestAvailable 可读") {
    val snap = AutoStartAudit.parseWindowsTaskXml(bypassElevatedXml).getOrElse(fail("should parse"))
    assertEquals(snap.runLevel, Some("HighestAvailable"))
    assert(snap.logonTrigger)
  }

  test("parseWindowsTaskXml: 非任务 XML / 空串 ⇒ None") {
    assertEquals(AutoStartAudit.parseWindowsTaskXml("<html></html>"), None)
    assertEquals(AutoStartAudit.parseWindowsTaskXml(""), None)
  }

  test("xmlUnescape: 元素文本反转义（引号/尖括号/&)") {
    assertEquals(AutoStartAudit.xmlUnescape("a &amp; b &quot;c&quot; &lt;x&gt;"), "a & b \"c\" <x>")
  }

  // ── 形态判定 ───────────────────────────────────────────────────────────

  test("isLauncherForm: 品牌 .cmd/.ps1 命中；-jar 形态不命中") {
    assert(
      AutoStartAudit.isLauncherForm(
        "powershell.exe",
        "-Command \"& 'C:\\Users\\a\\AppData\\Local\\stand\\stand.cmd' start --no-browser\""
      )
    )
    assert(!AutoStartAudit.isLauncherForm("java.exe", "-jar \"C:\\dir\\stand-assembly-2026.11.30.4.jar\" start"))
  }

  test("looksEngineLike: java/-jar/品牌 jar 命中；Edge 更新命令不命中") {
    assert(
      AutoStartAudit.looksEngineLike("powershell.exe", "-Command \"java.exe -jar C:\\x\\stand-assembly-1.jar start\"")
    )
    assert(AutoStartAudit.looksEngineLike("cmd.exe", "/c stand.cmd start"))
    assert(
      !AutoStartAudit.looksEngineLike(
        "C:\\Program Files\\Microsoft\\EdgeUpdate\\MicrosoftEdgeUpdate.exe",
        "/installsource cronet"
      )
    )
  }

  // ── winsort 排名（诊断读数）────────────────────────────────────────────

  test("winsortRank: 前导零剥除陷阱 — 2026.10.5 压过 2026.9.19；beta.N 是当日序") {
    assertEquals(AutoStartAudit.winsortRank("stand-assembly-2026.10.5.jar"), Some((2026, 10, 5, 0)))
    assertEquals(AutoStartAudit.winsortRank("stand-assembly-2026.9.19.jar"), Some((2026, 9, 19, 0)))
    val oct = AutoStartAudit.winsortRank("stand-assembly-2026.10.5.jar").get
    val sep = AutoStartAudit.winsortRank("stand-assembly-2026.9.19.jar").get
    // 前导零剥除陷阱的位断言：月位 10 > 9（2026.10.5 必须压过 2026.9.19，名字序做不到）
    assert(oct._1 == sep._1 && oct._2 > sep._2)
    assertEquals(AutoStartAudit.winsortRank("stand-assembly-2026.11.28-beta.1.jar"), Some((2026, 11, 28, 1)))
    assertEquals(AutoStartAudit.winsortRank("stand-assembly-2026.11.28-beta.2.jar"), Some((2026, 11, 28, 2)))
    assertEquals(AutoStartAudit.winsortRank("scala-library.jar"), None)
  }

  test("newestJarName: 名单里选 winsort 最新；无合法形态 ⇒ None") {
    val names = List(
      "stand-assembly-2026.11.28-beta.1.jar",
      "stand-assembly-2026.11.30.4.jar",
      "stand-assembly-2026.9.19.jar",
      "scala-library.jar"
    )
    assertEquals(AutoStartAudit.newestJarName(names), Some("stand-assembly-2026.11.30.4.jar"))
    assertEquals(AutoStartAudit.newestJarName(List("readme.txt")), None)
  }

  // ── 分级矩阵 ───────────────────────────────────────────────────────────

  private val liveSnap = AutoStartAudit.parseWindowsTaskXml(liveProductXml).get
  private val bypassSnap = AutoStartAudit.parseWindowsTaskXml(bypassElevatedXml).get
  private val jarName = "stand-assembly-2026.11.30.4.jar"

  test("classify 产品任务: 登记包 = 在役包 ⇒ ok；安装目录有更新包 ⇒ info 建议重登记") {
    val dirPrefix =
      if scala.util.Properties.isWin then "C:\\Users\\admin\\AppData\\Local\\stand\\"
      else "/Users/admin/AppData/Local/stand/"
    val findings = AutoStartAudit.classify(
      "NebflowAutoStart",
      liveSnap,
      runningJar = Some(dirPrefix + jarName),
      installedDirNewest = Some("stand-assembly-2026.12.1.0.jar")
    )
    assert(findings.exists(f => f.severity == "ok" && f.message.contains(jarName)))
    assert(
      findings.exists(f =>
        f.severity == "info" && f.message.contains("stand-assembly-2026.12.1.0.jar") && f.message.contains("重登记")
      )
    )
    assert(!findings.exists(_.severity == "high"))
  }

  test("classify 产品任务: 登记包 ≠ 在役包 ⇒ high（boot 对账主判据）") {
    val dirPrefix = if scala.util.Properties.isWin then "C:\\x\\" else "/x/"
    val findings = AutoStartAudit.classify(
      "NebflowAutoStart",
      liveSnap,
      runningJar = Some(dirPrefix + "stand-assembly-2026.12.2.0.jar"),
      installedDirNewest = None
    )
    val high = findings.filter(_.severity == "high")
    assertEquals(high.size, 1)
    assert(high.head.message.contains("stand-assembly-2026.12.2.0.jar"))
    assert(high.head.message.contains("stand autostart enable"))
  }

  test("classify 产品任务: 提权 ⇒ high（独立于包对账）") {
    val findings = AutoStartAudit.classify("NebflowAutoStart", bypassSnap, None, None)
    assert(findings.exists(f => f.severity == "high" && f.message.contains("HighestAvailable")))
  }

  test("classify 旁路引擎任务: 非产品 + 引擎形态 + 提权 ⇒ 两条 high（\\StandEngine 镜像）") {
    val findings = AutoStartAudit.classify("StandEngine", bypassSnap, None, None)
    val highs = findings.filter(_.severity == "high")
    assertEquals(highs.size, 2)
    assert(highs.exists(_.message.contains("旁路拉起风险")))
    assert(highs.exists(f => f.message.contains("schtasks /Delete /TN StandEngine /F")))
  }

  test("classify 系统组件: 非产品 + SYSTEM + 非引擎 ⇒ 仅 info（防 Edge 更新误报引擎风险）") {
    val vendor = AutoStartAudit.TaskSnapshot(
      None,
      true,
      "C:\\Program Files\\Microsoft\\EdgeUpdate\\MicrosoftEdgeUpdate.exe",
      "/installsource logon",
      Some("S-1-5-18")
    )
    val findings = AutoStartAudit.classify("MicrosoftEdgeUpdateCore", vendor, None, None)
    assertEquals(findings.map(_.severity).distinct, List("info"))
  }

  test("classify 系统组件: SYSTEM + 提权 ⇒ 仍仅 info（实机踩过：系统任务 HighestAvailable 是常态，不报 high）") {
    val elevatedSystem = AutoStartAudit.TaskSnapshot(
      Some("HighestAvailable"),
      true,
      "C:\\Windows\\system32\\MiningService.exe",
      "",
      Some("S-1-5-18")
    )
    val findings = AutoStartAudit.classify("LicenseImdsIntegration", elevatedSystem, None, None)
    assert(!findings.exists(_.severity == "high"), "系统任务提权不得报 high")
  }

  test("classify 外来引擎任务: 提权 ⇒ 含 high 提权行（\\StandEngine 镜像的第三要件）") {
    val elevatedEngine = AutoStartAudit.TaskSnapshot(
      Some("HighestAvailable"),
      true,
      "java.exe",
      "-jar C:\\old\\nebflow-assembly-1.jar start",
      Some("S-1-5-21-1")
    )
    assert(
      AutoStartAudit
        .classify("MyOldEngine", elevatedEngine, None, None)
        .exists(f => f.severity == "high" && f.message.contains("HighestAvailable"))
    )
  }

  test("classify 非产品用户任务: 引擎形态 ⇒ high；普通用户任务 ⇒ info") {
    val engineLike = AutoStartAudit.TaskSnapshot(
      None,
      true,
      "java.exe",
      "-jar C:\\old\\nebflow-assembly-1.jar start",
      Some("S-1-5-21-1")
    )
    assert(AutoStartAudit.classify("MyOldEngine", engineLike, None, None).exists(_.severity == "high"))
    val plain = AutoStartAudit.TaskSnapshot(None, true, "C:\\tools\\sync.exe", "/quiet", Some("S-1-5-21-1"))
    assertEquals(AutoStartAudit.classify("FileSync", plain, None, None).map(_.severity), List("info"))
  }

  test("classify 产品任务 launcher 形态 ⇒ ok（去版本化，无包对账行）") {
    val launcher = AutoStartAudit.TaskSnapshot(
      None,
      true,
      "C:\\Windows\\System32\\WindowsPowerShell\\v1.0\\powershell.exe",
      "-NoProfile -ExecutionPolicy Bypass -Command \"& 'C:\\Users\\a\\AppData\\Local\\stand\\stand.cmd' start --no-browser --home 'C:\\Users\\a\\.stand' --port 6138\"",
      Some("S-1-5-21-1")
    )
    val findings = AutoStartAudit.classify("NebflowAutoStart", launcher, Some("C:\\dir\\whatever.jar"), None)
    assert(findings.exists(f => f.severity == "ok" && f.message.contains("launcher")))
    assert(!findings.exists(f => f.severity == "high"))
  }

  // ── 渲染 ───────────────────────────────────────────────────────────────

  test("render: high 排最前、重登记命令恒在尾行") {
    val findings = List(
      AutoStartAudit.Finding("info", "a", "信息"),
      AutoStartAudit.Finding("high", "b", "风险"),
      AutoStartAudit.Finding("ok", "c", "一致")
    )
    val lines = AutoStartAudit.render(findings, Nil)
    assert(lines.indexWhere(_.contains("风险")) < lines.indexWhere(_.contains("信息")))
    assert(lines.last.contains("stand autostart enable"))
  }

  test("render: notes 在首、空清单出「未发现风险项」") {
    val lines = AutoStartAudit.render(Nil, List("产品登记任务不存在"))
    assertEquals(lines.head, "- 产品登记任务不存在")
    assert(lines.exists(_.contains("未发现风险项")))
  }
