package nebflow.core

import io.circe.Json
import nebflow.shared.{ChildProcOutput, WindowlessTaskAction}

/**
 * 守护计划任务面（宿主保护第一期 · 方案稿 4.2/P1-4；分支 feat/hostprotect-guard）：
 * 系统计划任务承载的**非提权**巡检 —— 每 120 秒跑一次 `nebflow-watchdog.win.ps1`
 * （五态鉴别 + 限速 + 冷却 + 暂停旗标，语义照抄 ops/bin/nebflow-watchdog.sh v3；
 * 脚本本体作为 jar 资源随包分发，登记面把脚本写到 launcher 所在安装目录）。
 *
 * 「守护默认在岗」的落法：`stand autostart enable` 在登记登录自启的**同时**安装
 * 守护任务（`guard.enabled=false` 可关，方案稿 4.5 机器层键）；`stand autostart
 * disable` 一并卸载。隔离实例的 enable（隔离 home + 非生产端口）生成的守护任务
 * 只巡检它自己的根 —— 与登录自启同一套钉住纪律（AutoStartService.autostartHome/Port）。
 *
 * 拉起入口去版本化：守护脚本收 `-Launcher <stand.cmd>` 参数，拉起永远经品牌
 * launcher（winsort 数值序选最新包，安装面 install.ps1 的 WINSORT v1 同一契约），
 * 绝不写死 jar 路径 —— 12-02 00:20 事故的「旁路任务写死旧包提权拉起」从此在
 * 产品登记面上没有对应形态。
 *
 * 「手动停不拉起」旗标（方案稿 §3.2 缺口三）：`stand stop` 成功路径与 apply 窗
 * 落 `<home>/logs/watchdog-paused`（沿用 v3 旗标名与 2h TTL 语义），`stand start`
 * 成功路径清除；旗标过期自动恢复巡检是防「停完忘了清」的既有安全网。本对象是
 * 这条旗标腿的唯一读写点（巡检脚本只读）。
 */
object GuardPlan:

  /** 守护计划任务名（产品名单成员，AutoStartAudit.ProductLogonTaskNames 同步占名）。 */
  val WinGuardTaskName = "NebflowGuard"

  /** 巡检脚本资源路径（jar 内）与安装目录里的落位名。 */
  val GuardScriptResource = "/nebflow-watchdog.win.ps1"
  val GuardScriptName = "nebflow-watchdog.win.ps1"

  // ── v3 常量（ops/bin/nebflow-watchdog.sh:85-92 同值；语义照抄不另造曲线）────
  /** 调度节拍（schtasks Repetition Interval）。 */
  val ScheduleIntervalSec = 120

  /** 连续失败阈值 ⇒ 发现窗 ≈ 120s × 3 ≈ 6 分钟。 */
  val FailThreshold = 3
  val ProbeTimeoutSec = 10

  /** Stage1 限速：每小时最多 2 次拉起。 */
  val S1PerHour = 2

  /** 拉起失败冷却 6h（镜像 v3 S2_COOLDOWN=21600）。 */
  val CooldownSec = 21600

  /** 暂停旗标 TTL 2h。 */
  val PauseTtlSec = 7200

  /** 失聪鉴别日志新鲜窗 600s。 */
  val DeafLogFreshSecs = 600

  /** 防重叠锁陈旧阈值 45min（v3 LOCK_STALE）。 */
  val LockStaleSec = 2700

  // ── 纯渲染（spec 直测）────────────────────────────────────────────────

  /**
   * 巡检脚本的命令行参数串（纯）：`-NoProfile … -File "<script>" -EngineHome "<home>"
   * -Port <p> -Launcher "<launcher>" …`。隔离演练的阈值/节拍经显式参传入；
   * 生产缺省 = v3 常量（参数串里省略同值键，脚本侧缺省即生效）。
   */
  def scriptArgs(
    scriptPath: String,
    home: String,
    port: Int,
    launcher: String,
    failThreshold: Int = FailThreshold,
    probeTimeoutSec: Int = ProbeTimeoutSec,
    s1PerHour: Int = S1PerHour,
    cooldownSec: Int = CooldownSec,
    pauseTtlSec: Int = PauseTtlSec,
    deafLogFreshSecs: Int = DeafLogFreshSecs
  ): String =
    val sb = new StringBuilder
    sb ++= "-NoProfile -ExecutionPolicy Bypass -File \"" + scriptPath + "\""
    sb ++= " -EngineHome \"" + home + "\""
    sb ++= " -Port " + port
    if launcher.trim.nonEmpty then sb ++= " -Launcher \"" + launcher + "\""
    if failThreshold != FailThreshold then sb ++= " -FailThreshold " + failThreshold
    if probeTimeoutSec != ProbeTimeoutSec then sb ++= " -ProbeTimeoutSec " + probeTimeoutSec
    if s1PerHour != S1PerHour then sb ++= " -S1PerHour " + s1PerHour
    if cooldownSec != CooldownSec then sb ++= " -CooldownSec " + cooldownSec
    if pauseTtlSec != PauseTtlSec then sb ++= " -PauseTtlSec " + pauseTtlSec
    if deafLogFreshSecs != DeafLogFreshSecs then sb ++= " -DeafLogFreshSecs " + deafLogFreshSecs
    sb.result()
  end scriptArgs

  /**
   * 守护任务 XML（纯）。与登录自启/apply 任务同一套 schtasks XML 纪律：
   * InteractiveToken（非提权）、显式 `LeastPrivilege`（自检面可读出「非提权」）、
   * 电池闸关断、IgnoreNew；触发 = LogonTrigger + Repetition(Interval=节拍) ——
   * 登录即起巡 + 死了也能被周期拉起（开机后引擎没起来 = 同一 DEAD 路径）。
   * 单次执行限时 10 分钟（`stand start` 等就绪最长 120s + 探针，绰绰有余）。
   */
  def renderWindowsTaskXml(
    args: String,
    intervalSec: Int = ScheduleIntervalSec,
    osBuild: Option[Int] = WindowlessTaskAction.detectWindowsBuild()
  ): String =
    val psFull = WindowlessTaskAction.powershellExe()
    val wrapped = WindowlessTaskAction.wrapTaskAction(psFull, args, osBuild = osBuild)
    val cmdEscaped = WindowlessTaskAction.xmlEscape(wrapped.command)
    val argsEscaped = WindowlessTaskAction.xmlEscape(wrapped.arguments)
    s"""<?xml version="1.0" encoding="UTF-16"?>
       |<Task version="1.2" xmlns="http://schemas.microsoft.com/windows/2004/02/mit/task">
       |  <Principals>
       |    <Principal id="Author">
       |      <LogonType>InteractiveToken</LogonType>
       |      <RunLevel>LeastPrivilege</RunLevel>
       |    </Principal>
       |  </Principals>
       |  <Settings>
       |    <DisallowStartIfOnBatteries>false</DisallowStartIfOnBatteries>
       |    <StopIfGoingOnBatteries>false</StopIfGoingOnBatteries>
       |    <MultipleInstancesPolicy>IgnoreNew</MultipleInstancesPolicy>
       |    <ExecutionTimeLimit>PT10M</ExecutionTimeLimit>
       |  </Settings>
       |  <Triggers>
       |    <LogonTrigger>
       |      <Enabled>true</Enabled>
       |      <Repetition>
       |        <Interval>PT${intervalSec}S</Interval>
       |        <StopAtDurationEnd>false</StopAtDurationEnd>
       |      </Repetition>
       |    </LogonTrigger>
       |  </Triggers>
       |  <Actions Context="Author">
       |    <Exec>
       |      <Command>$cmdEscaped</Command>
       |      <Arguments>$argsEscaped</Arguments>
       |    </Exec>
       |  </Actions>
       |</Task>
       |""".stripMargin
  end renderWindowsTaskXml

  /** 巡检脚本随包读取（资源缺失/读失败 = Left，如实上报）。 */
  def guardScriptFromClasspath(): Either[String, String] =
    try
      val stream = getClass.getResourceAsStream(GuardScriptResource)
      if stream == null then Left(s"guard script resource missing: $GuardScriptResource")
      else
        val content = new String(stream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
        Right(content)
    catch case e: Throwable => Left(Option(e.getMessage).getOrElse(e.toString))

  // ── 「手动停不拉起」旗标（唯一读写点；巡检脚本只读）──────────────────────

  def pauseFlagPath(home: os.Path): os.Path = home / "logs" / "watchdog-paused"

  /** `stand stop` 成功路径 / apply 窗落旗标（尽力而为：失败只告警不挡停机）。 */
  def touchPauseFlag(home: os.Path): Unit =
    try os.write.over(pauseFlagPath(home), Array.emptyByteArray, createFolders = true)
    catch
      case e: Throwable =>
        System.err.println(
          s"[guard] watchdog-paused touch failed (best-effort): ${Option(e.getMessage).getOrElse(e.toString)}"
        )

  /** `stand start` 成功路径清旗标（恢复巡检；旗标不存在 = 幂等成功）。 */
  def clearPauseFlag(home: os.Path): Unit =
    try if os.exists(pauseFlagPath(home)) then os.remove(pauseFlagPath(home))
    catch
      case e: Throwable =>
        System.err.println(
          s"[guard] watchdog-paused clear failed (best-effort): ${Option(e.getMessage).getOrElse(e.toString)}"
        )

  // ── 效应面（Windows）──────────────────────────────────────────────────

  /** 守护任务是否已登记（schtasks /query 只读）。 */
  def isRegistered(): Boolean =
    try
      val pb = new java.lang.ProcessBuilder("schtasks", "/query", "/tn", WinGuardTaskName)
      pb.redirectErrorStream(true)
      val p = pb.start()
      p.getInputStream.readAllBytes()
      p.waitFor()
      p.exitValue() == 0
    catch case _: Throwable => false

  /**
   * 安装：脚本落位安装目录 → XML 落数据根 → `schtasks /create /f`。
   * 返回可读结果（成功行 / 失败原因），登记面（AutoStartService）拼进 OpResult。
   */
  def install(
    scriptContent: String,
    installDir: os.Path,
    home: os.Path,
    port: Int,
    launcher: String
  ): Either[String, String] =
    try
      val scriptPath = installDir / GuardScriptName
      os.write.over(scriptPath, scriptContent, createFolders = true)
      val xmlPath = home / "logs" / s"$WinGuardTaskName.xml"
      val xml = renderWindowsTaskXml(
        scriptArgs(scriptPath.toString, home.toString, port, launcher)
      )
      WindowlessTaskAction.writeTaskXmlUtf16Le(xmlPath, xml)
      val create = List("schtasks", "/create", "/f", "/tn", WinGuardTaskName, "/xml", xmlPath.toString)
      val (rc, out) = ChildProcOutput.runAndDecode(create)
      if rc == 0 then
        Right(
          s"guard task registered ($WinGuardTaskName, non-elevated, every ${ScheduleIntervalSec}s; script: $scriptPath)"
        )
      else
        val detail = out.trim
        val suffix = if detail.nonEmpty then s": $detail" else ""
        Left(s"schtasks create failed for $WinGuardTaskName (exit code: $rc)$suffix")
    catch case e: Throwable => Left(Option(e.getMessage).getOrElse(e.toString))

  /** 卸载（幂等：任务不存在也算成功）。 */
  def uninstall(): Boolean =
    try
      val (rc, _) = ChildProcOutput.runAndDecode(List("schtasks", "/delete", "/f", "/tn", WinGuardTaskName))
      rc == 0
    catch case _: Throwable => false

  /** `guard.enabled` 配置读（缺 true；与 JvmHeapPlan 同一套容错读纪律）。 */
  def guardEnabledFromConfig(json: Option[Json]): Boolean =
    json
      .flatMap(_.hcursor.downField("guard").downField("enabled").as[Boolean].toOption)
      .getOrElse(true)
end GuardPlan
