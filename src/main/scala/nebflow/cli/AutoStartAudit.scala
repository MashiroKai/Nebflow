package nebflow.cli

import cats.syntax.all.*
import nebflow.core.{AutoStartService, RestartHelper}
import nebflow.shared.Branding

import scala.sys.process.*

/**
 * `stand autostart audit` —— 自启登记自检面（宿主保护第一期 · 任务书要做③；
 * 接手批 r2 追加：非产品登录自启任务告警）。**纯读**：只跑 `schtasks /query`
 * / PowerShell `Get-ScheduledTask`（只读枚举）、只读本机文件与进程表；不增删改
 * 任何计划任务、不碰任何进程。
 *
 * 事故镜像（12-02 00:20 蓝屏后）：旁路任务 `\StandEngine`（手工登记、写死
 * 2026.11.28-beta.1、RunLevel 提权）把旧包拉起、产品任务 `\NebflowAutoStart`
 * 同刻竞争失败——本面要在**下一次**事故前把这几件事都照出来：
 *  ① 登记指向的包 ≠ 在役包（boot 对账同源判据，防「蓝屏后回旧包」）；
 *  ② 登记形态写死 jar（版本化）vs 指向 launcher（winsort 永远最新，去版本化）；
 *  ③ 非产品的登录自启任务（名字不在产品名单，或 RunLevel 提权）。
 *
 * 分级（防把 Edge 更新这类系统组件也写成「引擎风险」）：
 *  - `high`：非产品名单 + 命令形态像引擎（java.exe / -jar / 品牌 launcher）——
 *    `\StandEngine` 形态，逐条一行告警；
 *  - `info`：其余非产品 / 提权的登录自启任务——自检面逐条列出（中性措辞）。
 *
 * 派发席口径：本面的输出是**建议命令**（删除旁路任务 / 重登记），真正的增删
 * 由派发席逐条执行 —— 本面绝不自行动手（「自检面」与「操作面」分离）。
 *
 * 落位说明：纯解析+效应面放 cli（与 [[AutoStartCommand]] 同包；字符集判定复用
 * [[DetachedApply.decodeChildOutput]] 的 UTF-8→GBK→ISO-8859-1 链，schtasks/
 * PowerShell 子进程输出都走它）；gateway 侧（守护批的 boot 对账）有 gateway→cli
 * 既有先例（GatewayMain 引 DetachedApply）可消费本面。
 */
object AutoStartAudit:

  /** 产品自会在登录触发面注册的任务名单（大小写不敏感比较）。 */
  val ProductLogonTaskNames: Set[String] = Set(
    RestartHelper.WinTaskName, // NebflowAutoStart
    "NebflowGuard" // feat/hostprotect-guard 的守护巡检任务（先行占名，防本面漏判）
  )

  /** 系统级账户 SID（机器档任务，非用户登录面；第三方系统组件如 Edge 更新）。 */
  val SystemSids: Set[String] = Set("S-1-5-18", "S-1-5-19", "S-1-5-20")

  /** 一次审计的单条发现。`severity`: high / info / ok。 */
  final case class Finding(severity: String, taskName: String, message: String, command: Option[String] = None)

  /** 从 schtasks/Export-ScheduledTask XML 提取的审计所需快照（纯）。 */
  final case class TaskSnapshot(
    runLevel: Option[String], // HighestAvailable / LeastPrivilege（缺省 = LeastPrivilege）
    logonTrigger: Boolean,
    command: String,
    arguments: String,
    principalSid: Option[String]
  )

  // ── 纯解析（spec 直测）────────────────────────────────────────────────

  /** schtasks 生成物的元素文本反逃逸（&lt; &gt; &amp; &quot;）。 */
  def xmlUnescape(s: String): String =
    s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&amp;", "&")

  private def firstElement(xml: String, tag: String): Option[String] =
    val m = java.util.regex.Pattern
      .compile("<" + tag + ">(.*?)</" + tag + ">", java.util.regex.Pattern.DOTALL)
      .matcher(xml)
    if m.find() then Some(xmlUnescape(m.group(1).trim)) else None

  /**
   * 解析任务 XML（schtasks /query /tn X /xml 与 Export-ScheduledTask 同形，
   * 机器生成、块序稳定 —— 逐元素正则提取，不引 XML 库）。非任务 XML ⇒ None。
   */
  def parseWindowsTaskXml(xml: String): Option[TaskSnapshot] =
    if xml == null || !(xml.contains("<Task ") || xml.contains("<Task>")) then None
    else
      val command = firstElement(xml, "Command").getOrElse("")
      val arguments = firstElement(xml, "Arguments").getOrElse("")
      if command.isEmpty && arguments.isEmpty then None
      else
        Some(
          TaskSnapshot(
            runLevel = firstElement(xml, "RunLevel"),
            logonTrigger = xml.contains("<LogonTrigger"),
            command = command,
            arguments = arguments,
            principalSid = firstElement(xml, "UserId")
          )
        )

  /** 登记命令是否写死 jar（`-jar <path>.jar` 形态）——版本化登记。 */
  def extractJarPath(command: String, arguments: String): Option[String] =
    val whole = command + " " + arguments
    val m = java.util.regex.Pattern.compile("-jar\\s+\"?([^\"\\s]+\\.jar)\"?").matcher(whole)
    if m.find() then Some(m.group(1)) else None

  /** 登记命令是否指向品牌 launcher（`<lower>.cmd` / `<lower>.ps1`）——去版本化形态。 */
  def isLauncherForm(command: String, arguments: String): Boolean =
    val lower = Branding.lowerName.toLowerCase
    val whole = (command + " " + arguments).toLowerCase
    whole.contains(lower + ".cmd") || whole.contains(lower + ".ps1")

  /** 登记命令里的 `--home` / `--port` 钉住值（隔离实例对账要用）。 */
  def extractHomePort(arguments: String): (Option[String], Option[Int]) =
    val homeM = java.util.regex.Pattern.compile("--home\\s+\"?([^\"\\s]+)\"?").matcher(arguments)
    val home = if homeM.find() then Some(homeM.group(1)) else None
    val portM = java.util.regex.Pattern.compile("--port\\s+(\\d+)").matcher(arguments)
    val port = if portM.find() then Some(portM.group(1).toInt) else None
    (home, port)

  /** 命令形态是否「像引擎」（java / -jar / 品牌 launcher / 品牌 jar 名）。 */
  def looksEngineLike(command: String, arguments: String): Boolean =
    val whole = (command + " " + arguments).toLowerCase
    whole.contains("java.exe") || whole.contains("-jar") ||
    whole.contains(Branding.lowerName.toLowerCase + ".cmd") ||
    whole.contains("nebflow-assembly") || whole.contains(Branding.lowerName.toLowerCase + "-assembly") ||
    whole.contains("nebflow.main")

  /**
   * winsort 排名键（纯诊断读数 —— 与安装 launcher 的 WINSORT v1 同一契约：
   * 日期主版本 + 当日序（`.N` 四段 / `-beta.N` 尾同字段）；前导零剥除 ⇒
   * 2026.10.5 必须压过 2026.9.19）。只用于对账诊断，**不是拉起路径** ——
   * 拉起永远经 launcher。
   */
  def winsortRank(name: String): Option[(Int, Int, Int, Int)] =
    val dateVer = java.util.regex.Pattern
      .compile("-assembly-(\\d{4})\\.(\\d{1,2})\\.(\\d{1,2})(?:\\.(\\d+))?(?:-beta\\.(\\d+))?\\.jar$")
      .matcher(name)
    val legacyVer = java.util.regex.Pattern
      .compile("-assembly-(\\d+)\\.(\\d+)\\.(\\d+)(?:\\.(\\d+))?(?:-beta\\.(\\d+))?\\.jar$")
      .matcher(name)
    val hit =
      if dateVer.find() then dateVer
      else if legacyVer.find() then legacyVer
      else null
    if hit == null then None
    else
      def g(i: Int): Int = if hit.group(i) == null then 0 else hit.group(i).toInt
      Some((g(1), g(2), g(3), math.max(g(4), g(5))))

  /** 名单里的 winsort 最新 jar 名（诊断对账用；无合法形态 ⇒ None）。 */
  def newestJarName(names: List[String]): Option[String] =
    names
      .map(n => n -> winsortRank(n))
      .collect { case (n, Some(k)) => n -> k }
      .maxByOption(_._2)
      .map(_._1)

  /**
   * 单任务分级（纯）。`sidOpt` = Principal UserId（系统档任务降为 info 的依据）；
   * `runningJar` / `installedDirNewest` = 在役包与安装目录最新包名（None = 不可知，
   * 如 dev/sbt 形态 —— 对账行如实降为「无法对账」，绝不硬猜）。
   */
  def classify(
    taskName: String,
    snap: TaskSnapshot,
    runningJar: Option[String],
    installedDirNewest: Option[String]
  ): List[Finding] =
    val bareName = taskName.trim.stripPrefix("\\").split("\\\\").last
    val inProduct = ProductLogonTaskNames.exists(_.equalsIgnoreCase(bareName))
    val elevated = snap.runLevel.exists(_.equalsIgnoreCase("HighestAvailable"))
    val systemLevel = snap.principalSid.exists(sid => SystemSids.exists(_.equalsIgnoreCase(sid)))
    val engineLike = looksEngineLike(snap.command, snap.arguments)
    val buf = scala.collection.mutable.ListBuffer.empty[Finding]

    if !inProduct then
      if engineLike && !systemLevel then
        buf += Finding(
          "high",
          bareName,
          "非产品名单的登录自启任务，命令形态像引擎（旁路拉起风险）——核对后删除：schtasks /Delete /TN " + bareName + " /F",
          Some(snap.command + " " + snap.arguments)
        )
      else if systemLevel then
        buf += Finding("info", bareName, "系统级（SYSTEM）登录触发任务（第三方/系统组件），仅列出", None)
      else buf += Finding("info", bareName, "非产品名单的登录自启任务，仅列出", None)
    // 提权判据只管产品任务与「像引擎」的外来任务：Windows 系统组件（Edge 更新等）
    // 用 HighestAvailable 是常态，照成 high 会把自检面淹成噪音（实机踩过：9 个
    // 系统任务全部误报 high）。产品登记必须是 Limited（提权实例让非提权 CLI 的
    // 存活探针假阴性）；`\StandEngine` 形态（外来 + 引擎形态 + 提权）才是事故镜像。
    if elevated && (inProduct || (engineLike && !systemLevel)) then
      buf += Finding(
        "high",
        bareName,
        "RunLevel=HighestAvailable（提权）——产品登记应是非提权（Limited）；提权实例还会让非提权 CLI 的存活探针假阴性",
        None
      )
    // 产品登记的 boot 对账（登记指向的包 vs 在役包；launcher 形态永远选最新 ⇒ 天然一致）
    if inProduct then
      extractJarPath(snap.command, snap.arguments) match
        case Some(jar) =>
          val jarName = jar.substring(math.max(jar.lastIndexOf('/'), jar.lastIndexOf('\\')) + 1)
          runningJar match
            case Some(run) if os.Path(run).last != jarName =>
              buf += Finding(
                "high",
                bareName,
                "登记指向 " + jarName + " ≠ 在役 " + os.Path(run).last +
                  " —— 重登记：stand autostart enable（防「蓝屏后回旧包」）",
                None
              )
            case Some(_) => buf += Finding("ok", bareName, "登记指向 " + jarName + " = 在役包", None)
            case None =>
              buf += Finding("info", bareName, "登记指向 " + jarName + "；在役 jar 不可知（dev/sbt 形态），无法对账", None)
          installedDirNewest match
            case Some(newest) if newest != jarName =>
              buf += Finding(
                "info",
                bareName,
                "安装目录已有更新包 " + newest + "，登记仍写死 " + jarName +
                  "（版本化登记）——建议重登记为 launcher 形态：stand autostart enable",
                None
              )
            case _ => ()
        case None =>
          if isLauncherForm(snap.command, snap.arguments) then
            buf += Finding("ok", bareName, "登记指向品牌 launcher（winsort 永远最新，去版本化）", None)
          else buf += Finding("info", bareName, "登记命令既非 -jar 也非品牌 launcher，人工核对", None)
    buf.toList
  end classify

  // ── 效应面（Windows 只读查询）──────────────────────────────────────────

  private def readChild(p: java.lang.Process): String =
    val bytes = p.getInputStream.readAllBytes()
    p.waitFor()
    DetachedApply.decodeChildOutput(bytes).trim

  private def powershellExe: String =
    sys.env.get("SystemRoot").orElse(sys.env.get("SYSTEMROOT")).getOrElse("C:\\Windows") +
      "\\System32\\WindowsPowerShell\\v1.0\\powershell.exe"

  /**
   * 登录触发任务枚举（PowerShell Get-ScheduledTask 单次 CIM 查询 +
   * Export-ScheduledTask 取 XML）。PowerShell 不可用/失败 ⇒ None（判据不可用，
   * 如实上浮，绝不编造空清单）。
   *
   * 两处编码钉死（实测：重定向管道下 powershell.exe 的输出编码不定——UTF-16LE
   * 管道输出会被 decodeChildOutput 的 UTF-8→GBK 链解成乱码、TASK:: 标记丢失）：
   *  ① 命令首句强制 `[Console]::OutputEncoding=UTF8` ⇒ 输出走 UTF-8，探针命中；
   *  ② `-EncodedCommand`（UTF-16LE base64）传整个脚本 —— 零 shell 解析、零引号
   *     剥层（schtasks XML 同一教训的 PowerShell 面）。
   */
  def enumerateLogonTasks: Option[List[(String, TaskSnapshot)]] =
    try
      val ps =
        "[Console]::OutputEncoding=[System.Text.Encoding]::UTF8; " +
          "Get-ScheduledTask | Where-Object { $_.Triggers | Where-Object { $_.CimClass.CimClassName -eq 'MSFT_TaskLogonTrigger' } } | " +
          "ForEach-Object { \"TASK::\" + $_.TaskName + \"::\" + (Export-ScheduledTask -TaskName $_.TaskName -TaskPath $_.TaskPath) }"
      val encoded =
        java.util.Base64.getEncoder.encodeToString(ps.getBytes(java.nio.charset.StandardCharsets.UTF_16LE))
      val pb = new java.lang.ProcessBuilder(powershellExe, "-NoProfile", "-NonInteractive", "-EncodedCommand", encoded)
      pb.redirectErrorStream(true)
      val p = pb.start()
      val out = readChild(p)
      if p.exitValue() != 0 && !out.contains("TASK::") then None
      else
        // PowerShell 管道对多对象逐个渲染：TASK::<名>::<多行 XML> 串接。
        val parts = out.split("TASK::").toList.filter(_.trim.nonEmpty)
        parts.flatMap { seg =>
          seg.split("::", 2) match
            case Array(name, xml) => parseWindowsTaskXml(xml).map(s => name.trim -> s)
            case _                => None
        }.some
    catch case _: Throwable => None

  /** 产品登记任务快照（schtasks /query /tn <名> /xml；不存在/失败 ⇒ None）。 */
  def productTaskSnapshot: Option[TaskSnapshot] =
    try
      val pb = new java.lang.ProcessBuilder("schtasks", "/query", "/tn", RestartHelper.WinTaskName, "/xml")
      pb.redirectErrorStream(true)
      val p = pb.start()
      val out = readChild(p)
      if p.exitValue() != 0 then None else parseWindowsTaskXml(out)
    catch case _: Throwable => None

  /** 在役 jar（打包形态）；sbt/dev 形态 ⇒ None。 */
  def runningJar: Option[String] = RestartHelper.resolveJarPath().filter(AutoStartService.isDistributionJar)

  /** 安装目录（在役 jar 所在目录）里 winsort 最新的 jar 名。 */
  def installedDirNewest: Option[String] =
    runningJar.flatMap { jar =>
      val dir = os.Path(jar) / os.up
      if !os.exists(dir) then None
      else
        val names =
          try os.list(dir).collect { case p if p.last.toLowerCase.endsWith(".jar") => p.last }.toList
          catch case _: Throwable => Nil
        newestJarName(names)
    }

  /** 一次完整审计（效应面）：全部发现 + 查询可用性注记。 */
  def run(): (List[Finding], List[String]) =
    val notes = scala.collection.mutable.ListBuffer.empty[String]
    val findings = scala.collection.mutable.ListBuffer.empty[Finding]
    productTaskSnapshot match
      case None =>
        notes +=
          "产品登记任务 \\" + RestartHelper.WinTaskName + " 不存在或不可读 —— 开机自启未启用（重登记：stand autostart enable）"
      case Some(snap) =>
        findings ++= classify(RestartHelper.WinTaskName, snap, runningJar, installedDirNewest)
    enumerateLogonTasks match
      case None =>
        notes += "登录自启任务枚举不可用（PowerShell/Get-ScheduledTask 失败）——非产品任务面本轮不可判"
      case Some(tasks) =>
        tasks.foreach { case (name, snap) =>
          val bare = name.trim.stripPrefix("\\").split("\\\\").last
          if !ProductLogonTaskNames.exists(_.equalsIgnoreCase(bare)) then
            findings ++= classify(name, snap, runningJar, installedDirNewest)
        }
    (findings.toList, notes.toList)

  /** 渲染成面向人的行（text 面；JSON 面另出）。 */
  def render(findings: List[Finding], notes: List[String]): List[String] =
    val lines = scala.collection.mutable.ListBuffer.empty[String]
    notes.foreach(n => lines += "- " + n)
    if findings.isEmpty then lines += "未发现风险项（登记一致、无非产品/提权登录自启任务）"
    else
      val order = Map("high" -> 0, "info" -> 1, "ok" -> 2)
      findings.sortBy(f => order.getOrElse(f.severity, 3)).foreach {
        case Finding("high", name, msg, cmd) =>
          lines += "⚠ [" + name + "] " + msg
          cmd.foreach(c => lines += "    命令: " + c)
        case Finding("info", name, msg, _) => lines += "· [" + name + "] " + msg
        case Finding("ok", name, msg, _)   => lines += "✓ [" + name + "] " + msg
        case Finding(_, name, msg, _)      => lines += "  [" + name + "] " + msg
      }
    lines += "重登记命令：stand autostart enable（写 launcher 形态 = 永远最新包；只写登记，不碰任何现有任务）"
    lines.toList
end AutoStartAudit
