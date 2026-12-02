package nebflow.core

import cats.effect.IO
import nebflow.core.root.{RootLadder, RootLayer}
import nebflow.shared.{Branding, ChildProcOutput, PathUtil, WindowlessTaskAction}

import scala.sys.process.*

/**
 * Shared auto-start (start-on-login) logic for the `nebflow autostart` CLI
 * and the settings-panel WS toggle (F2). Extracted from cli/AutoStartCommand
 * so both entry points drive the exact same code path.
 *
 * Run-form detection: when the running JAR sits inside a jpackage app bundle
 * (macOS `.app/Contents`), the LaunchAgent plist must point at the bundle
 * executable directly (no `java -jar` wrapper — the bundle executable already
 * carries the launch config baked by jpackage). Otherwise the classic
 * `java --add-opens ... -jar <jar> start --no-browser` template applies.
 *
 * `supported=false` when no trustworthy packaged JAR can be located
 * (e.g. sbt run / test classpaths): writing a plist that points at a
 * classpath entry would fail silently at next login. See [[resolveRunJar]].
 */
object AutoStartService:

  /** Settings-panel / CLI view of auto-start state. */
  final case class Status(enabled: Boolean, supported: Boolean, reason: Option[String])

  /** One operation (enable/disable) outcome. */
  final case class OpResult(ok: Boolean, message: String, detail: List[String] = Nil)

  // ===== run-form resolution =====

  /**
   * Locate the running JAR, but only trust classpath entries that actually
   * look like a Stand distribution: a jar whose file name carries the brand
   * (`Branding.lowerName`, i.e. `stand-assembly-*.jar` today; legacy
   * `nebflow-assembly-*` checkouts dual-accepted — same contract as the
   * installers' dual-glob) or any jar inside a jpackage `.app/Contents`
   * bundle. RestartHelper.resolveJarPath's generic fallback (first jar on the
   * classpath) would return scala-library.jar under sbt run — that must be
   * filtered out here, not written into a plist.
   *
   * 重启窗热修批 2026-10-18: the bare `fileName.contains("nebflow")` filter
   * went blind under the stand artifact (stand-assembly-<v>.jar carries no
   * "nebflow") ⇒ packaged-mode detection missed and auto-start degraded.
   */
  def resolveRunJar(): Option[String] =
    RestartHelper.resolveJarPath().filter(isDistributionJar)

  /** Pure core of [[resolveRunJar]]'s distribution-shape filter (spec-facing). */
  def isDistributionJar(jarPath: String): Boolean =
    val fileName = jarPath.substring(math.max(jarPath.lastIndexOf('/'), jarPath.lastIndexOf('\\')) + 1).toLowerCase
    fileName.contains(Branding.lowerName.toLowerCase) || fileName.contains("nebflow") || jarPath.contains(
      ".app/Contents"
    )

  // ===== pure helpers (unit-testable) =====

  /** macOS jpackage app-bundle layout detector. */
  def isBundledApp(jarPath: String): Boolean = jarPath.contains(".app/Contents")

  /**
   * Bundle executable path for a jpackage layout: `<...>/<Name>.app/Contents/MacOS/<Name>`.
   * Returns None when the path does not sit inside an app bundle.
   */
  def bundleExecutable(jarPath: String): Option[String] =
    val idx = jarPath.indexOf(".app/Contents")
    if idx < 0 then None
    else
      val appRoot = jarPath.substring(0, idx + 4) // includes ".app"
      val appName = appRoot.substring(appRoot.lastIndexOf('/') + 1, appRoot.length - 4)
      Some(s"$appRoot/Contents/MacOS/$appName")

  /**
   * LaunchAgent ProgramArguments for the detected run form.
   * Bundled app: `[<bundle-executable>, start, --no-browser]`.
   * Jar form: `[<javaBin>, --add-opens, java.base/java.lang=ALL-UNNAMED, -jar, <jar>, start, --no-browser]`.
   *
   * 三层数据根批（B1，契约 `design-api.md` §8.2 / A12）：`accountHome = Some(<账号根>)` ⇒
   * **尾部追加** `--home <账号根>`（作者裁定逐字：autostart 启动命令带账号根）；`None` ⇒ 逐字节
   * 等于今日输出（老 plist / 未登录 autostart 一个字节都不变 —— `AutoStartServiceSpec` 的钉死
   * 断言不受本次加参影响）。`--home` 同时接受机器根与账号根，由阶梯第 0 档（`profile.json`
   * 在场）判别，故**不新增旗标**。
   */
  def programArguments(
    javaBin: String,
    jarPath: String,
    accountHome: Option[os.Path] = None,
    port: Option[Int] = None
  ): List[String] =
    val base = bundleExecutable(jarPath) match
      case Some(exe) => List(exe, "start", "--no-browser")
      case None =>
        List(
          javaBin,
          "--add-opens",
          "java.base/java.lang=ALL-UNNAMED",
          "-jar",
          jarPath,
          "start",
          "--no-browser"
        )
    val withHome = accountHome match
      case None => base
      case Some(home) => base ++ List("--home", home.toString)
    port match
      case None => withHome
      case Some(p) => withHome ++ List("--port", p.toString)

  end programArguments

  /** Render the macOS LaunchAgent plist (pure). */
  def renderPlist(label: String, args: List[String], logPath: String, workingDir: String): String =
    val argsXml = args.map(a => s"        <string>${xmlEscape(a)}</string>").mkString("\n")
    s"""<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
    <key>Label</key>
    <string>${xmlEscape(label)}</string>
    <key>ProgramArguments</key>
    <array>
$argsXml
    </array>
    <key>RunAtLoad</key>
    <true/>
    <key>StandardOutPath</key>
    <string>${xmlEscape(logPath)}</string>
    <key>StandardErrorPath</key>
    <string>${xmlEscape(logPath)}</string>
    <key>WorkingDirectory</key>
    <string>${xmlEscape(workingDir)}</string>
</dict>
</plist>
"""

  end renderPlist

  /**
   * Render the Linux XDG autostart .desktop entry (pure; jar form only).
   *
   * `accountHome = Some(<账号根>)` ⇒ `Exec=` 行尾部追加 `--home '<账号根>'`（契约 §8.2：三平台
   * 产物同规）；`None` ⇒ 逐字节等于今日（老产物 / 未登录 autostart 不变）。
   */
  def renderDesktopEntry(
    javaBin: String,
    jarPath: String,
    accountHome: Option[os.Path] = None,
    port: Option[Int] = None
  ): String =
    val execLine =
      s"Exec=${shellQuote(javaBin)} --add-opens java.base/java.lang=ALL-UNNAMED -jar ${shellQuote(jarPath)} start --no-browser" +
        accountHome.map(h => s" --home ${shellQuote(h.toString)}").getOrElse("") +
        port.map(p => s" --port $p").getOrElse("")
    s"""[Desktop Entry]
Type=Application
Name=${nebflow.shared.Branding.productName} Gateway
$execLine
Hidden=false
NoDisplay=false
X-GNOME-Autostart-enabled=true
"""

  end renderDesktopEntry

  /**
   * Render the Windows scheduled-task ACTION (pure): `(Command, Arguments)`.
   *
   * 自启 rc=1 事故批（2026-12-02，`\NebflowAutoStart` 登录自启失败 4h20m）：
   * 旧形经 powershell 包装 `-Command ""<带空格 java 路径>" …"`——powershell.exe
   * 对 -Command 的去引号规则把内层引号吃掉后 `C:\Program Files\…` 按空格裂开 ⇒
   * CommandNotFoundException ⇒ exit 1，java 从未执行（stand.log／daemon.out 零行、
   * 端口静默；真实计划任务复现 LastTaskResult=1，call 运算符修形 LastTaskResult=0，
   * 证据 `.stand/tmp/apply-fixes/evidence/repro-*.txt`）。本批起**去掉 powershell
   * 包装层**：任务动作直启 java（Command=javaBin 全路径，Arguments=纯参数串），
   * XML 文本节点逐字面保存引号（`/tr` 剥引号的 2026-11-21 缺陷④不回归——本面
   * 仍走 `schtasks /create /xml`），少一层进程、少一层解析、少一层失败面。
   */
  def renderWindowsTaskAction(
    javaBin: String,
    jarPath: String,
    accountHome: Option[os.Path] = None,
    port: Option[Int] = None
  ): (String, String) =
    val arguments =
      s"""--add-opens java.base/java.lang=ALL-UNNAMED -jar "$jarPath" start --no-browser""" +
        accountHome.map(h => s""" --home "${h.toString}"""").getOrElse("") +
        port.map(p => s" --port $p").getOrElse("")
    (javaBin, arguments)

  private def xmlEscape(s: String): String =
    s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

  private def shellQuote(s: String): String = s"'$s'"

  // ===== paths =====

  /**
   * 开机自启的诊断日志目录 —— **机器层**（契约 §8.2/§9.1：autostart.log 是生命周期日志，
   * 账号根不可解析时也必须可写）。平铺档下 `machineRoot == dataRoot` ⇒ 字节不变。
   */
  private def logsDir: os.Path = PathUtil.machineRoot / "logs"

  /** 账号档时 autostart 命令要带的 `--home <账号根>`；平铺/未登录档不追加（老产物不变）。 */
  private def accountHomeIfAny: Option[os.Path] =
    RootLadder.current match
      case RootLayer.Account(_, _, root) => Some(root)
      case _ => None

  /**
   * 开机自启必须钉死的两个事实（2026-11-21 跨机 E2E 缺陷 ⑤）：
   *
   * `accountHomeIfAny` 只覆盖**账号档**——平铺档/未登录档返回 `None`，于是隔离实例
   * （`--home <隔离根>` 起出来的引擎）执行 `stand autostart enable` 时生成的计划任务
   * **不带任何 home**，登录自启会静默去起**默认数据根**那一份。隔离实例最要紧的属性
   * 就是「绝不碰默认根」，这条腿恰好反过来。
   *
   * 故自启命令一律钉**本进程解析出的机器层根**（隔离实例 = 它的隔离根；默认实例 =
   * 默认根 ⇒ 与今日字节相同，不引入回归）与**本实例实际监听的端口**（同样不能靠
   * 缺省口回落：隔离实例的缺省口会被评成品牌缺省 6138，那正是生产口）。
   */
  private def autostartHome: Option[os.Path] = Some(PathUtil.machineRoot)

  /**
   * 端口：与 CLI `GatewayClient.readPort` / 网关 `GatewayConfig` 同一**单一实现**
   *  `InstanceScope.decide`（不另抄一份判定链）。隔离根拿不到合法端口（Refused）⇒
   *  `None`，命令里就不写 `--port`，由引擎自己按同一链再判一次（绝不猜缺省口）。
   */
  private def autostartPort: Option[Int] =
    nebflow.shared.InstanceScope.decide(
      nebflow.shared.InstanceScope.PortInputs(
        // 自启腿不接 CLI 的 `--port` 覆盖（该快照 private[cli]）：真正要钉住的是
        // 「这个 home 该用哪个口」，隔离实例把它写在 config 的 port 键里即可。
        cliPort = None,
        envPortName = s"${nebflow.shared.Branding.envPrefix}_GATEWAY_PORT",
        envPort = nebflow.shared.Branding.env("GATEWAY_PORT"),
        configPort = nebflow.shared.Config.configFilePort(),
        sourceName = nebflow.shared.Branding.configFileName,
        brandDefaultPort = nebflow.shared.Defaults.brandDefaultPort,
        root = PathUtil.dataRoot,
        overridden = nebflow.shared.InstanceScope.liveCaller.overridden
      )
    ) match
      case nebflow.shared.InstanceScope.PortVerdict.Resolved(p, _, _) => Some(p)
      case nebflow.shared.InstanceScope.PortVerdict.Refused(_) => None

  def launchAgentPlist: os.Path =
    os.home / "Library" / "LaunchAgents" / s"${RestartHelper.LaunchAgentLabel}.plist"

  // ── boot 对账改写权闸门（宿主保护第一期②补丁；12-02 实机事故驱动）────────
  //
  // 事故：演练隔离实例（guard-iso-home/39152）boot 时跑对账，见产品任务
  // \NebflowAutoStart「登记 2026.11.30.4 ≠ 在役 2026.11.28-beta.1」high——那对
  // 「登记/在役」差是**生产实例与演练 jar 之间**的差，与本演练实例无关；旧对账
  // 不问归属直接 enable()，把产品任务改写成演练 home/port 并连带装了 \NebflowGuard
  // （生产登记被劫持，靠演练前基线 XML 原样还原）。根因：改写权缺「这任务是我的吗」
  // 闸门。规则：登记的 --home/--port 与本进程将要写出的 (autostartHome, autostartPort)
  // 同实例才允许自动重登记；解析不出或不同 ⇒ 只告警不改写（改写权归该实例或人工）。

  /** Windows 路径同实例比较：大小写不敏感 + 尾分隔符不敏感（登记面与机器根的组合两处来源）。 */
  private[core] def sameHome(a: String, b: String): Boolean =
    def norm(s: String) = s.trim.stripSuffix("\\").stripSuffix("/")
    norm(a).equalsIgnoreCase(norm(b))

  /** 纯判定：登记 (home, port) 是否归属 (ownHome, ownPort)。任一解析不出 ⇒ 不归属。 */
  private[core] def ownsRegistration(
    regHome: Option[String],
    regPort: Option[Int],
    ownHome: Option[os.Path],
    ownPort: Option[Int]
  ): Boolean =
    (regHome, regPort, ownHome, ownPort) match
      case (Some(rh), Some(rp), Some(oh), Some(op)) => sameHome(rh, oh.toString) && rp == op
      case _ => false

  /**
   * 活查询版闸门（boot 对账专用；一次 schtasks 只读 + 本进程身份）。
   * 查询失败/任务缺失 ⇒ false（不动手，对账只告警）。
   */
  def bootReconcileOwnsRegistration(): Boolean =
    AutoStartAudit.productTaskSnapshot match
      case None => false
      case Some(snap) =>
        val (regHome, regPort) = AutoStartAudit.extractHomePort(snap.arguments)
        ownsRegistration(regHome, regPort, autostartHome, autostartPort)

  def linuxAutostartFile: os.Path = os.home / ".config" / "autostart" / "nebflow.desktop"

  private def osName: String =
    val n = sys.props.getOrElse("os.name", "").toLowerCase
    if n.contains("mac") then "mac"
    else if n.contains("win") then "win"
    else "linux"

  // ===== effects =====

  def status(): IO[Status] = IO.blocking {
    val runJar = resolveRunJar()
    val supported = runJar.isDefined
    val enabled = osName match
      case "mac" => os.exists(launchAgentPlist)
      case "win" => checkWindowsTask()
      case _ => os.exists(linuxAutostartFile)
    val reason =
      if supported then None
      else Some(s"Development mode (sbt run) — auto-start needs a packaged ${nebflow.shared.Branding.productName} JAR")
    Status(enabled, supported, reason)
  }

  def enable(): IO[OpResult] = IO.blocking {
    val runJar = resolveRunJar()
    runJar match
      case None =>
        OpResult(
          ok = false,
          s"Cannot determine ${nebflow.shared.Branding.productName} JAR path — auto-start is only available from a packaged instance"
        )
      case Some(jar) =>
        osName match
          case "mac" => enableMacOS(jar)
          case "win" => enableWindows(jar)
          case _ => enableLinux(jar)
  }

  def disable(): IO[OpResult] = IO.blocking {
    osName match
      case "mac" => disableMacOS()
      case "win" => disableWindows()
      case _ => disableLinux()
  }

  // ===== macOS =====

  private def enableMacOS(jar: String): OpResult =
    val javaBin = RestartHelper.resolveJavaBin()
    val dir = logsDir
    if !os.exists(dir) then os.makeDir.all(dir)
    val logPath = (dir / "autostart.log").toString
    val args = programArguments(javaBin, jar, autostartHome, autostartPort)
    val form = if isBundledApp(jar) then "app bundle executable" else "java -jar"
    val plist = renderPlist(RestartHelper.LaunchAgentLabel, args, logPath, sys.props("user.home"))
    val plistDir = launchAgentPlist / os.up
    if !os.exists(plistDir) then os.makeDir.all(plistDir)
    os.write.over(launchAgentPlist, plist)
    try s"launchctl unload ${launchAgentPlist}".!
    catch case _: Exception => ()
    try s"launchctl load ${launchAgentPlist}".!
    catch case _: Exception => ()
    OpResult(
      ok = true,
      "Auto-start enabled (macOS LaunchAgent)",
      List(
        s"  Plist: ${launchAgentPlist}",
        s"  Form: $form",
        s"  ${nebflow.shared.Branding.productName} will start automatically on login.",
        s"  Logs: $logPath"
      )
    )

  end enableMacOS

  private def disableMacOS(): OpResult =
    if os.exists(launchAgentPlist) then
      try s"launchctl unload ${launchAgentPlist}".!
      catch case _: Exception => ()
      os.remove(launchAgentPlist)
      OpResult(ok = true, "Auto-start disabled (LaunchAgent removed)")
    else OpResult(ok = true, "Auto-start was not enabled")

  // ===== Windows =====

  private def enableWindows(jar: String): OpResult =
    val javaBin = RestartHelper.resolveJavaBin()
    val dir = logsDir
    if !os.exists(dir) then os.makeDir.all(dir)
    // 拉起入口去版本化（宿主保护第一期②）：优先 launcher 形态——**直启 .cmd**：
    // Command=launcher 全路径（XML 文本节点存参，空格路径天然安全）、Arguments=纯
    // 参数串——与 feat/base 事故批 #5 直启哲学同构（零 shell、零 powershell 包装；
    // 12-02 02:53 包装引号裂路径事故整层除名）。实机验证：Task Scheduler 直启 .cmd
    // rc=0 引擎起 health=200（GuardLauncherDirectTest，2026-12-02）。launcher 解析
    // 不出（dev/sbt 形态等）回退 jar 形态（直启 java；自检面 stand autostart audit
    // 会照出「版本化登记」提示重登记）。
    val launcherOpt = RestartHelper.resolveLauncher(sys.env, PathUtil.machineRoot.toString, isWindows = true)
    val (actionCmd, actionArgs, formNote) = launcherOpt match
      case Some(l) =>
        val args = "start --no-browser" +
          autostartHome.map(h => s""" --home "${h.toString}"""").getOrElse("") +
          autostartPort.map(p => s" --port $p").getOrElse("")
        (l, args, "launcher form (winsort picks newest jar)")
      case None =>
        val (c, a) = renderWindowsTaskAction(javaBin, jar, autostartHome, autostartPort)
        (c, a, "jar form (launcher not found — version-bound)")
    // `/tr` 是**纯字符串**接口：命令行里给再多引号，schtasks 解析 /tr 时会剥掉一层，
    // 于是含空格的 java 路径（%ProgramFiles%\Eclipse Adoptium\…\java.exe —— 本机
    // Windows 的默认装法）被按空白切开 ⇒ 任务建不出来（实测 exit -2147467259 /
    // "SCHTASKS /CREATE /?"；2026-11-21 跨机 E2E 缺陷 ④）。detached-apply 面早已因
    // 同一根因改走 XML（DetachedApply.registerWindows 注释逐字写明「会剥掉内层引号
    // （带空格路径即碎）」），这里复用同一手法：XML 逐字面存参 + 显式关断电池闸。
    val xmlPath = dir / s"${RestartHelper.WinTaskName}.xml"
    val writeXml =
      try
        writeWindowsTaskXml(xmlPath, renderWindowsTaskXml(actionCmd, actionArgs))
        Right(())
      catch case e: Exception => Left(Option(e.getMessage).getOrElse(e.toString))
    writeXml match
      case Left(err) => OpResult(ok = false, s"Failed to write task XML (${xmlPath}): $err")
      case Right(_) =>
        val createCmd =
          Seq("schtasks", "/create", "/tn", RestartHelper.WinTaskName, "/xml", xmlPath.toString, "/f")
        val (exitCode, createOut) =
          try ChildProcOutput.runAndDecode(createCmd)
          catch case e: Exception => (1, Option(e.getMessage).getOrElse(e.toString))
        if exitCode == 0 then
          // 守护默认在岗（方案稿 4.2）：登录自启 enable 的同时安装守护任务
          // （guard.enabled=false 可关）。守护失败不连坐登记本身（detail 如实带出）。
          val guardLine = installGuardIfEnabled(launcherOpt, jar)
          OpResult(
            ok = true,
            "Auto-start enabled (Windows Scheduled Task)",
            List(
              s"  Task: ${RestartHelper.WinTaskName}",
              s"  Form: $formNote",
              s"  ${nebflow.shared.Branding.productName} will start automatically on login."
            ) ++ guardLine
          )
        else
          val detail = createOut.trim
          val suffix = if detail.nonEmpty then s": $detail" else ""
          OpResult(ok = false, s"Failed to create scheduled task (exit code: $exitCode)$suffix")

  end enableWindows

  /**
   * 守护安装腿（宿主保护第一期②）：launcher 在场且 `guard.enabled` 未关 ⇒ 写脚本 +
   * 登记非提权巡检任务（NebflowGuard）。返回追加进 OpResult.detail 的行。
   */
  private def installGuardIfEnabled(launcherOpt: Option[String], jar: String): List[String] =
    val cfg = nebflow.shared.Config.readConfigJson()
    if !GuardPlan.guardEnabledFromConfig(cfg) then
      List("  Guard: disabled by config (guard.enabled=false) — no watchdog task installed")
    else
      launcherOpt match
        case None =>
          List(
            "  Guard: NOT installed (launcher not found — the guard pulls up via the launcher; resolve it first)"
          )
        case Some(launcher) =>
          // 端口解析不出（隔离根 Refused 等）⇒ 守护无从探活，宁可缺位也不装一个
          // 探错口的守护（失败如实带出，不连坐登录自启登记本身）。
          autostartPort match
            case None =>
              List(
                "  Guard: NOT installed (this root has no resolvable port — register from a packaged, port-resolvable instance)"
              )
            case Some(port) =>
              GuardPlan.guardScriptFromClasspath() match
                case Left(err) => List(s"  Guard: NOT installed (script resource error: $err)")
                case Right(script) =>
                  val installDir = os.Path(launcher) / os.up
                  GuardPlan.install(
                    script,
                    installDir,
                    autostartHome.getOrElse(PathUtil.machineRoot),
                    port,
                    launcher
                  ) match
                    case Right(line) => List(s"  Guard: $line")
                    case Left(err) => List(s"  Guard: NOT installed ($err)")

  end installGuardIfEnabled

  /**
   * 计划任务 XML（`schtasks /create /xml`）—— 唯一能**逐字面**保存带空格命令行的
   * Windows 面（`/tr` 会剥引号）。UTF-16LE + BOM：schtasks 只认它自己写出的 LE 形态，
   * Java 的 `UTF_16` 默认 BE BOM ⇒ 直接判 malformed（同 DetachedApply 的实测结论）。
   *
   * 自启 rc=1 事故批（2026-12-02）：动作改为直启 java（见 [[renderWindowsTaskAction]]），
   * 本渲染只做「(Command, Arguments) → XML 文本节点」的逐字面保存，不再包 powershell。
   * 纯函数、平台无关 ⇒ 本机（macOS）也能直测动作面最易碎的那一段。
   */
  def renderWindowsTaskXml(
    command: String,
    arguments: String,
    osBuild: Option[Int] = WindowlessTaskAction.detectWindowsBuild()
  ): String =
    val wrapped = WindowlessTaskAction.wrapTaskAction(command, arguments, osBuild = osBuild)
    s"""<?xml version="1.0" encoding="UTF-16"?>
       |<Task version="1.2" xmlns="http://schemas.microsoft.com/windows/2004/02/mit/task">
       |  <Principals>
       |    <Principal id="Author">
       |      <LogonType>InteractiveToken</LogonType>
       |    </Principal>
       |  </Principals>
       |  <Settings>
       |    <DisallowStartIfOnBatteries>false</DisallowStartIfOnBatteries>
       |    <StopIfGoingOnBatteries>false</StopIfGoingOnBatteries>
       |    <MultipleInstancesPolicy>IgnoreNew</MultipleInstancesPolicy>
       |    <ExecutionTimeLimit>PT0S</ExecutionTimeLimit>
       |  </Settings>
       |  <Triggers>
       |    <LogonTrigger>
       |      <Enabled>true</Enabled>
       |    </LogonTrigger>
       |  </Triggers>
       |  <Actions Context="Author">
       |    <Exec>
       |      <Command>${xmlEscape(wrapped.command)}</Command>
       |      <Arguments>${xmlEscape(wrapped.arguments)}</Arguments>
       |    </Exec>
       |  </Actions>
       |</Task>
       |""".stripMargin

  /** 跑步点：XML 文件落位（UTF-16LE + BOM）。 */
  private def writeWindowsTaskXml(path: os.Path, xml: String): Unit =
    WindowlessTaskAction.writeTaskXmlUtf16Le(path, xml)

  private def disableWindows(): OpResult =
    // 守护与登录自启同装同卸（宿主保护第一期②）：disable 一并卸守护任务（幂等，
    // 任务不存在也算成功；失败只进 detail 不连坐主登记的卸载）。
    val guardRemoved =
      try GuardPlan.uninstall()
      catch case _: Exception => false
    val deleteCmd = Seq("schtasks", "/delete", "/tn", RestartHelper.WinTaskName, "/f")
    val exitCode =
      try ChildProcOutput.runAndDecode(deleteCmd)._1
      catch case _: Exception => 1
    if exitCode == 0 then
      OpResult(
        ok = true,
        "Auto-start disabled (scheduled task removed)",
        List(if guardRemoved then "  Guard task removed" else "  Guard task was not registered (or removal failed)")
      )
    else OpResult(ok = true, "Auto-start was not enabled")

  private def checkWindowsTask(): Boolean =
    try
      val (rc, out) = ChildProcOutput.runAndDecode(Seq("schtasks", "/query", "/tn", RestartHelper.WinTaskName))
      rc == 0 && out.nonEmpty
    catch case _: Exception => false

  // ===== Linux =====

  private def enableLinux(jar: String): OpResult =
    val javaBin = RestartHelper.resolveJavaBin()
    val desktop = renderDesktopEntry(javaBin, jar, autostartHome, autostartPort)
    val dir = linuxAutostartFile / os.up
    if !os.exists(dir) then os.makeDir.all(dir)
    os.write.over(linuxAutostartFile, desktop)
    OpResult(
      ok = true,
      "Auto-start enabled (XDG autostart)",
      List(
        s"  File: ${linuxAutostartFile}",
        s"  ${nebflow.shared.Branding.productName} will start automatically on login."
      )
    )

  private def disableLinux(): OpResult =
    if os.exists(linuxAutostartFile) then
      os.remove(linuxAutostartFile)
      OpResult(ok = true, "Auto-start disabled (autostart entry removed)")
    else OpResult(ok = true, "Auto-start was not enabled")

end AutoStartService
