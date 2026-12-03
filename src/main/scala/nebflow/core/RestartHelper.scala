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
   * 构造重启命令（纯函数，供单测直接断言）：
   * 优先走平台 launcher（Windows = `stand.cmd start --no-browser`，Unix = `stand start --no-browser`），
   * 由启动器自带的版本排序/指针选最新包，绝不复用旧 JAR 路径；
   * 仅当安装器 launcher 不存在（dev / sbt 形态）时，才回退到 `java -jar <jar> start --no-browser`。
   */
  def buildRestartCommand(
    delaySeconds: Int,
    isWindows: Boolean,
    launcherOpt: Option[String],
    javaBin: String,
    jarPathOpt: Option[String]
  ): Option[Seq[String]] =
    val addOpens = "--add-opens java.base/java.lang=ALL-UNNAMED"
    launcherOpt.map(_.trim).filter(_.nonEmpty) match
      case Some(launcher) =>
        if isWindows then
          val psLauncher = launcher.replace("'", "''")
          val psCmd = s"Start-Sleep -Seconds ${delaySeconds.max(0)}; & '$psLauncher' start --no-browser"
          Some(
            Seq(
              WindowlessTaskAction.powershellExe(sys.env),
              "-NoProfile",
              "-NonInteractive",
              "-WindowStyle",
              "Hidden",
              "-Command",
              psCmd
            )
          )
        else
          val singleQuoted = launcher.replace("'", "'\\''")
          Some(Seq("bash", "-c", s"sleep $delaySeconds && exec '$singleQuoted' start --no-browser"))
      case None =>
        jarPathOpt.map { jar =>
          if isWindows then
            val psJava = javaBin.replace("'", "''")
            val psJar = jar.replace("'", "''")
            val psCmd =
              s"Start-Sleep -Seconds ${delaySeconds.max(0)}; & '$psJava' $addOpens -jar '$psJar' start --no-browser"
            Seq(
              WindowlessTaskAction.powershellExe(sys.env),
              "-NoProfile",
              "-NonInteractive",
              "-WindowStyle",
              "Hidden",
              "-Command",
              psCmd
            )
          else
            val script = s"sleep $delaySeconds && exec '$javaBin' $addOpens -jar '$jar' start --no-browser"
            Seq("bash", "-c", script)
        }
    end match
  end buildRestartCommand

  /**
   * Spawn a detached process that waits, then starts Stand.
   * Call this BEFORE exiting the current JVM.
   *
   * @param delaySeconds how long to wait before starting (must be > shutdown time)
   */
  def spawnRestart(delaySeconds: Int = 3): Unit =
    val isWindows = sys.props.getOrElse("os.name", "").toLowerCase.contains("win")
    val home = sys.props.getOrElse("user.home", "")
    val launcherOpt = resolveLauncher(sys.env, home, isWindows)
    val javaBin = resolveJavaBin()
    val jarPath = if launcherOpt.isDefined then None else resolveJarPath()

    buildRestartCommand(delaySeconds, isWindows, launcherOpt, javaBin, jarPath) match
      case None => logger.warn("Cannot restart: neither platform launcher nor JAR path found")
      case Some(cmdParts) =>
        val mode = launcherOpt.fold("fallback-jar")(l => s"launcher=$l")
        logger.info(s"Spawning restart helper ($mode): ${cmdParts.mkString(" ")}")
        try
          val pb = new ProcessBuilder(cmdParts*)
          pb.directory(new File(home))
          ensureLogsDir()
          val logFile = new File(new File(PathUtil.dataRoot.toString, "logs"), "restart.log")
          pb.redirectOutput(logFile)
          pb.redirectError(logFile)
          pb.start()
        catch case e: Exception => logger.warn(s"Failed to spawn restart helper: ${e.getMessage}")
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
