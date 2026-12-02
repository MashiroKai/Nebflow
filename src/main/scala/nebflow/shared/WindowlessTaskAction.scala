package nebflow.shared

import java.nio.charset.StandardCharsets

/**
 * Windows 计划任务与无交互子进程（fire-and-forget 控制台 helper）的**唯一无窗受控出口**。
 *
 * 背景（no-console-window 批 2026-12-02）：
 *   - Windows 计划任务以 `InteractiveToken` 直接运行 `powershell.exe` / `cmd.exe` / `java.exe` / `.cmd`
 *     时，每次触发都会分配真实可见控制台（例如 `\NebflowGuard` 每 2 分钟闪黑窗、`\NebflowAutoStart`
 *     登录闪窗、`StandApplyRestart` 托管重启闪窗）。
 *   - 引擎网关必须留在用户交互会话内（派生的 bash/node 子进程、door focus 均依赖交互会话），
 *     因此**禁止**改用 `S4U` / 非交互登录类型；只改「怎么起」，不改「起什么」。
 *
 * 版本策略与取舍（在登记时判定）：
 *   - **Win11 及以上（build >= 22000，含无法判定时的默认）**：通过系统自带
 *     `%SystemRoot%\System32\conhost.exe --headless <原命令> <原参数>` 启动。
 *     原生无头控制台宿主，零额外包装脚本、零可见窗口、完整保留 `InteractiveToken` 交互会话。
 *   - **更旧 Windows（build < 22000，如 Win10 早期 / Win8 / Win7）**：`conhost.exe --headless`
 *     在部分旧系统不可用，回退为 `powershell.exe -NoProfile -NonInteractive -WindowStyle Hidden`
 *     （若目标本身为 powershell 则直接注入 `-WindowStyle Hidden`，否则经 `Start-Process -WindowStyle Hidden -Wait`
 *     拉起）。**取舍**：该兜底不落额外 `.vbs` 包装文件，但在极旧系统上 PowerShell 自身启动瞬间仍可能
 *     有极短窗口分配；若需彻底零闪烁，需改用 `wscript.exe` 配合落盘 `.vbs` 包装器。
 *
 * 注意：需要从 stdout/stderr 管道解码文本的 `ProcessBuilder` 调用（如 `AutoStartAudit`、`DetachedApply.liveRun`）
 * 不得外包 `conhost.exe --headless`（ConPTY 会向 stdout 注入 VT100 控制序列），应经 `ChildProcOutput.decodeChildOutput`
 * 解码；本出口仅用于计划任务 `<Exec>` 动作及不读 stdout 的 fire-and-forget 控制台 helper。
 */
object WindowlessTaskAction:

  val Win11MinBuild: Int = 22000

  final case class TaskExecAction(command: String, arguments: String)

  def systemRoot(env: Map[String, String] = sys.env): String =
    env.get("SystemRoot").orElse(env.get("SYSTEMROOT")).filter(_.trim.nonEmpty).getOrElse("C:\\Windows")

  def conhostExe(env: Map[String, String] = sys.env): String =
    s"${systemRoot(env)}\\System32\\conhost.exe"

  def powershellExe(env: Map[String, String] = sys.env): String =
    s"${systemRoot(env)}\\System32\\WindowsPowerShell\\v1.0\\powershell.exe"

  /**
   * 登记时判定本机 Windows build 号（例如 Win11 24H2 为 `26300`）。
   * Java `os.version` 在 Win10/Win11 上均报告 `"10.0"`，故通过 `cmd.exe /c ver` 解析真实 build 号；
   * 非 Windows 或探测失败返回 `None`。
   */
  def detectWindowsBuild(): Option[Int] =
    val isWin = sys.props.getOrElse("os.name", "").toLowerCase.contains("win")
    if !isWin then None
    else
      try
        val pb = new java.lang.ProcessBuilder("cmd.exe", "/c", "ver")
        pb.redirectErrorStream(true)
        val p = pb.start()
        val raw =
          try p.getInputStream.readAllBytes()
          catch
            case e: Throwable =>
              p.destroyForcibly()
              throw e
        p.waitFor()
        parseWindowsBuildFromVer(ChildProcOutput.decodeChildOutput(raw))
      catch case _: Throwable => None

  /** 从 `cmd /c ver` 输出（例如 `Microsoft Windows [Version 10.0.26300.10075]` 或中文 `[版本 10.0.26300.10075]`）提取 build 号。 */
  def parseWindowsBuildFromVer(verOutput: String): Option[Int] =
    val verRegex = """(\d+)\.(\d+)\.(\d+)""".r
    verRegex.findFirstMatchIn(verOutput).flatMap { m =>
      val major = m.group(1).toIntOption.getOrElse(0)
      val build = m.group(3).toIntOption
      if major < 10 then Some(build.getOrElse(0).min(Win11MinBuild - 1))
      else build
    }

  /**
   * 将计划任务 `<Exec>` 动作统一包装为无窗执行形式。
   * 所有 Windows 计划任务 XML 渲染必须经由此方法，禁止绕过直写 `powershell.exe` / `cmd.exe` / `java.exe`。
   */
  def wrapTaskAction(
    command: String,
    arguments: String,
    osBuild: Option[Int] = detectWindowsBuild(),
    env: Map[String, String] = sys.env
  ): TaskExecAction =
    val trimmedCmd = command.trim
    val trimmedArgs = arguments.trim
    val lowerCmd = trimmedCmd.toLowerCase
    if lowerCmd.endsWith("conhost.exe") && trimmedArgs.startsWith("--headless") then
      TaskExecAction(trimmedCmd, trimmedArgs)
    else if osBuild.forall(_ >= Win11MinBuild) then
      val quotedCmd = quoteArgIfNeeded(trimmedCmd)
      val wrappedArgs =
        if trimmedArgs.isEmpty then s"--headless $quotedCmd"
        else s"--headless $quotedCmd $trimmedArgs"
      TaskExecAction(conhostExe(env), wrappedArgs)
    else
      // Pre-Win11 fallback: -WindowStyle Hidden (see ScalaDoc for tradeoff).
      if lowerCmd.endsWith("powershell.exe") || lowerCmd == "powershell" then
        val hiddenArgs =
          if trimmedArgs.toLowerCase.contains("-windowstyle") then trimmedArgs
          else if trimmedArgs.isEmpty then "-NoProfile -NonInteractive -WindowStyle Hidden"
          else s"-WindowStyle Hidden $trimmedArgs"
        TaskExecAction(trimmedCmd, hiddenArgs)
      else
        val psCmd =
          if trimmedArgs.isEmpty then
            s"Start-Process -FilePath '${escapePsSingle(trimmedCmd)}' -WindowStyle Hidden -Wait"
          else
            s"Start-Process -FilePath '${escapePsSingle(trimmedCmd)}' -ArgumentList '${escapePsSingle(trimmedArgs)}' -WindowStyle Hidden -Wait"
        TaskExecAction(
          powershellExe(env),
          s"""-NoProfile -NonInteractive -WindowStyle Hidden -Command "$psCmd""""
        )

  /**
   * 为不读取 stdout/stderr 的 fire-and-forget 控制台子进程（如 `RestartHelper.spawnRestart`）
   * 添加无窗宿主包装。
   */
  def wrapHeadlessProcess(
    cmd: Seq[String],
    osBuild: Option[Int] = detectWindowsBuild(),
    env: Map[String, String] = sys.env
  ): Seq[String] =
    if cmd.isEmpty then cmd
    else if cmd.head.toLowerCase.endsWith("conhost.exe") && cmd.drop(1).headOption.contains("--headless") then cmd
    else if osBuild.forall(_ >= Win11MinBuild) then Seq(conhostExe(env), "--headless") ++ cmd
    else cmd

  /** `schtasks /Create /XML` 仅认 UTF-16LE + BOM (`0xFF, 0xFE`)。 */
  def writeTaskXmlUtf16Le(path: os.Path, xml: String): Unit =
    val le = xml.getBytes(StandardCharsets.UTF_16LE)
    os.write.over(path, Array(0xff.toByte, 0xfe.toByte) ++ le, createFolders = true)

  def xmlEscape(s: String): String =
    s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

  private def quoteArgIfNeeded(arg: String): String =
    if arg.isEmpty then "\"\""
    else if (arg.startsWith("\"") && arg.endsWith("\"")) || !arg.exists(_.isWhitespace) then arg
    else s"\"$arg\""

  private def escapePsSingle(s: String): String =
    s.replace("'", "''")

end WindowlessTaskAction
