package nebflow.core

import nebflow.shared.{Branding, NebflowLogger, PathUtil, WindowlessTaskAction}

import java.io.File

/**
 * Cross-platform restart helper for remote updates.
 *
 * When triggered, spawns a detached background process that:
 * 1. Waits `delaySeconds` for the current JVM to exit
 * 2. Starts a fresh Stand instance with the updated JAR
 *
 * The current JVM should call `scheduleExit()` immediately after,
 * so the old instance shuts down cleanly before the new one starts.
 */
object RestartHelper:
  private val logger = NebflowLogger.forName("nebflow.restart")

  /** Label / task name used by auto-start configuration. */
  val LaunchAgentLabel = "com.nebflow.gateway"
  val WinTaskName = "NebflowAutoStart"

  /**
   * Spawn a detached process that waits, then starts Stand.
   * Call this BEFORE exiting the current JVM.
   *
   * @param delaySeconds how long to wait before starting (must be > shutdown time)
   */
  def spawnRestart(delaySeconds: Int = 3): Unit =
    val isWindows = sys.props.getOrElse("os.name", "").toLowerCase.contains("win")
    val javaBin = resolveJavaBin()
    val jarPath = resolveJarPath()
    val addOpens = "--add-opens java.base/java.lang=ALL-UNNAMED"

    jarPath match
      case None => logger.warn("Cannot restart: JAR path not found")
      case Some(jar) =>
        if isWindows then
          // Windows: cmd /c "timeout & java -jar ..."
          val cmd =
            s"""cmd /c "timeout /t $delaySeconds /nobreak >NUL & \\"$javaBin\\" $addOpens -jar \\"$jar\\" start --no-browser" """
          logger.info(s"Spawning restart helper: $cmd")
          try
            val wrappedCmd = WindowlessTaskAction.wrapHeadlessProcess(
              Seq(
                "cmd",
                "/c",
                s"timeout /t $delaySeconds /nobreak >NUL & \"$javaBin\" $addOpens -jar \"$jar\" start --no-browser"
              )
            )
            val pb = new ProcessBuilder(wrappedCmd*)
            pb.directory(new File(sys.props("user.home")))
            ensureLogsDir()
            val logFile = new File(new File(PathUtil.dataRoot.toString, "logs"), "restart.log")
            pb.redirectOutput(logFile)
            pb.redirectError(logFile)
            pb.start()
          catch case e: Exception => logger.warn(s"Failed to spawn restart helper: ${e.getMessage}")
        else
          // Unix: bash -c "sleep N && exec java -jar ..."
          val script = s"sleep $delaySeconds && exec '$javaBin' $addOpens -jar '$jar' start --no-browser"
          logger.info(s"Spawning restart helper: bash -c '$script'")
          try
            val pb = new ProcessBuilder("bash", "-c", script)
            pb.directory(new File(sys.props("user.home")))
            ensureLogsDir()
            val logFile = new File(new File(PathUtil.dataRoot.toString, "logs"), "restart.log")
            pb.redirectOutput(logFile)
            pb.redirectError(logFile)
            pb.start()
          catch case e: Exception => logger.warn(s"Failed to spawn restart helper: ${e.getMessage}")
        end if
    end match
  end spawnRestart

  /** Resolve the absolute path to the java executable. */
  def resolveJavaBin(): String =
    val isWindows = sys.props.getOrElse("os.name", "").toLowerCase.contains("win")
    val javaHome = sys.props.getOrElse("java.home", "")
    val exe = if isWindows then "java.exe" else "java"
    val path = s"$javaHome/bin/$exe"
    if new File(path).exists() then path
    else "java" // fallback to PATH

  /** Resolve the absolute path to the running JAR (from java.class.path). */
  def resolveJarPath(): Option[String] =
    resolveJarPathFrom(sys.props.getOrElse("java.class.path", "")).map(p => new File(p).getAbsolutePath)

  /**
   * Pure core of [[resolveJarPath]] (parameterized for the spec). The packaged
   * run form is recognized by brand: the fat jar name carries
   * `Branding.lowerName` (`stand-assembly-*.jar` today) — legacy
   * `nebflow-assembly-*` checkouts are still accepted (dual read, same
   * contract as the installers' dual-glob). 重启窗热修批 2026-10-18: the bare
   * `contains("nebflow")` probe went blind under the stand artifact, so the
   * generic first-jar fallback could win and point restart spawns at a random
   * classpath jar.
   */
  def resolveJarPathFrom(classPath: String): Option[String] =
    val cp = classPath
    val lowerName = Branding.lowerName.toLowerCase
    cp.split(File.pathSeparatorChar)
      .find { p =>
        p.endsWith(".jar") && (p.toLowerCase.contains(lowerName) || p.toLowerCase.contains("nebflow"))
      }
      .orElse(cp.split(File.pathSeparatorChar).find(_.endsWith(".jar")))

  /**
   * 平台 launcher 解析。候选链（先命中先赢）：
   *   1. `STAND_LAUNCHER` 显式覆盖；
   *   2. `INSTALL_DIR` —— 安装器自己的安装根旋钮（隔离安装正是这么装的）；
   *   3. **本进程正在跑的那个 jar 所在目录** —— 唯一不靠假设的证词：launcher
   *      就躺在它启动的 jar 旁边（2026-11-21 跨机 E2E 缺陷 ⑥）；
   *   4. 平台缺省（posix `~/.stand/bin/stand`；windows `%LOCALAPPDATA%\stand\stand.cmd`）。
   *
   * 为什么补 2/3：原先只有 1/4 ⇒ **隔离安装后 `stand update --from <jar>` 必然失败**
   * （实测：`stand launcher not found (posix: ~/.stand/bin/stand; windows:
   * %LOCALAPPDATA%\stand\stand.cmd)`，而该实例装在 `C:\stand-e2e\bin`）。
   * `update`/`restart` 是隔离实例验收的核心面，装得下却更新不了不算装成功。
   *
   * static-layers-fix 批（2026-12-02）自 cli.DetachedApply 挪入 core：core/AutoStartService
   * 的 enableWindows（登录自启登记）同走这条候选链——cli 不是 core 的合法上游，
   * 单源落 core（cli→core 方向合法）。
   */
  def resolveLauncher(env: Map[String, String], home: String, isWindows: Boolean): Option[String] =
    val launcherName = if isWindows then s"${Branding.lowerName}.cmd" else Branding.lowerName
    def at(dir: os.Path): Option[String] =
      Some((dir / launcherName).toString).filter(p => os.exists(os.Path(p)))
    env
      .get("STAND_LAUNCHER")
      .map(_.trim)
      .filter(_.nonEmpty)
      .orElse(env.get("INSTALL_DIR").map(_.trim).filter(_.nonEmpty).flatMap(d => at(os.Path(d))))
      .orElse(launcherBesideRunningJar(isWindows).flatMap(dir => at(dir)))
      .orElse(
        if isWindows then
          env.get("LOCALAPPDATA").map(l => os.Path(l) / "stand" / "stand.cmd").filter(os.exists).map(_.toString)
        else
          Some((os.Path(home) / Branding.homeDirName / "bin" / "stand").toString)
            .filter(p => os.exists(os.Path(p)))
      )

  /**
   * 正在运行的 jar 所在目录（= 安装根）。打包形态下 `java.class.path` 就是那个 fat jar
   * 的绝对路径；sbt/dev 形态解析不出 ⇒ None（各腿自然落到下一候选，绝不猜）。
   */
  private def launcherBesideRunningJar(isWindows: Boolean): Option[os.Path] =
    nebflow.core.RestartHelper.resolveJarPath().flatMap { jar =>
      val p = os.Path(jar, os.pwd)
      if os.exists(p) then Some(p / os.up) else None
    }

  private def ensureLogsDir(): Unit =
    val logsDir = new File(PathUtil.dataRoot.toString, "logs")
    if !logsDir.exists() then logsDir.mkdirs()

end RestartHelper
