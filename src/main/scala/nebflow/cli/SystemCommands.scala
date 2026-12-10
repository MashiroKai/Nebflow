package nebflow.cli

import cats.effect.IO
import io.circe.Json
import io.circe.parser.*
import io.circe.syntax.*
import nebflow.core.RestartHelper
import nebflow.service.ConfigSnapshot

// ===== System Commands (Offline) =====

object HelpCommand extends CliCommand:
  def name = "help"
  def description = "Show help information"
  def subcommands = List(HelpShow)
  def examples = List("stand help", "stand help session")

  private object HelpShow extends CliSubcommand:
    def name = "show"
    def description = "Show help (default)"
    def params = Nil

    def run(ctx: CliContext): IO[CliResult] =
      // T7: the previous line said "Use 'stand' without arguments to show
      // help" — the opposite of the implementation (no arguments starts the
      // Gateway, Main.scala:47-50). Replaced with the pointer line that
      // printHelp already uses (no new wording).
      IO.pure(CliResult.text("Use 'stand <command> --help' for command details"))

end HelpCommand

object UpdateCommand extends CliCommand:
  def name = "update"
  def description = s"Update ${nebflow.shared.Branding.productName} to the latest version"
  def subcommands = List(UpdateRun)

  def examples =
    List(
      "stand update",
      "stand update --beta",
      "stand update --channel stable",
      "stand update --channel beta --dry-run",
      "stand update --device DESKTOP-IJBBEOT",
      "stand update --from <jar>"
    )

  // private[cli]（非 private）：twoPhaseLocal 的装配面 spec（DetachedApplySpec）
  // 直接调用——方法面早已 private[cli]，对象面的 private 会把测试口一并封死。
  private[cli] object UpdateRun extends CliSubcommand:
    def name = "run"
    def description =
      "Run update (--channel stable|beta, --beta, --dry-run, --from <jar> two-phase local, --device for remote)"

    def params = List(
      CliParam("beta", short = Some('b'), description = "Install latest beta version", isFlag = true),
      CliParam("stable", None, description = "Install latest stable version", isFlag = true),
      CliParam(
        "channel",
        short = Some('c'),
        description = "Target update channel (stable or beta; default: current installed channel)"
      ),
      CliParam(
        "dry-run",
        None,
        "Check target channel manifest and report available version without installing or restarting",
        isFlag = true
      ),
      CliParam("device", short = Some('d'), description = "Update a remote device (requires running gateway)"),
      CliParam(
        "from",
        None,
        "Two-phase update from a local jar: Phase1 stage+verify (engine untouched) → Phase2 pointer promote + OS-detached apply with health gate and auto-rollback"
      ),
      CliParam(
        "stage-only",
        None,
        "With --from: stop after Phase1 staging — no pointer change, no restart",
        isFlag = true
      )
    )

    private[cli] def resolveBetaFlag(
      args: Map[String, String],
      currentChannel: String = nebflow.Version.channel
    ): Either[String, Boolean] =
      args.get("channel").map(_.trim.toLowerCase) match
        case Some("beta") => Right(true)
        case Some("stable") => Right(false)
        case Some(other) =>
          Left(s"Invalid --channel '$other': expected 'stable' or 'beta'")
        case None =>
          if args.get("beta").contains("true") then Right(true)
          else if args.get("stable").contains("true") then Right(false)
          else Right(currentChannel == "beta")

    private[cli] def dryRunCheck(
      beta: Boolean,
      currentVer: String = nebflow.Version.string,
      fetchLatest: Boolean => IO[Option[String]] = b => nebflow.core.hotupdate.VersionCheck.fetchLatestVersion(b)
    ): IO[CliResult] =
      val channelWire = if beta then "beta" else "stable"
      val cleanCurrent = currentVer.stripPrefix("v")
      fetchLatest(beta).map {
        case None =>
          CliResult.Error(s"Update check failed for channel $channelWire: release pointer unreachable", 1)
        case Some(rawLatest) =>
          val cleanLatest = rawLatest.stripPrefix("v")
          val needsUpdate = nebflow.core.hotupdate.VersionCheck.hasUpdate(cleanCurrent, cleanLatest)
          if needsUpdate then
            CliResult.text(
              s"Update available [$channelWire]: $cleanCurrent -> $cleanLatest (dry-run, no changes made)"
            )
          else
            CliResult.text(
              s"Already up to date [$channelWire]: $cleanCurrent (dry-run, no changes made)"
            )
      }

    def run(ctx: CliContext): IO[CliResult] =
      resolveBetaFlag(ctx.args) match
        case Left(err) => IO.pure(CliResult.Error(err, 1))
        case Right(beta) =>
          if ctx.args.get("dry-run").contains("true") then dryRunCheck(beta)
          else
            ctx.args.get("device") match
              case Some(deviceName) if deviceName != "true" =>
                // Remote update — call the target device's /api/neblink/update via neblink
                remoteUpdate(deviceName, beta)
              case _ =>
                ctx.args.get("from") match
                  case Some(jar) if jar != "true" && jar.trim.nonEmpty =>
                    twoPhaseLocal(os.Path(jar.trim), stageOnly = ctx.args.get("stage-only").contains("true"))
                  case Some(_) =>
                    IO.pure(
                      CliResult.Error(
                        "--from requires the jar path: stand update --from <path>/stand-assembly-<version>.jar",
                        1
                      )
                    )
                  case None =>
                    // Local channel update: the installer is fetched to a temp file
                    // first and only then executed; a download failure and an installer
                    // failure are reported apart (see localChannelInstall).
                    IO.blocking(localChannelInstall(beta, isWindows))

    // ── two-phase local update（台账 #916）────────────────────────────────

    /**
     * Phase1 [[UpdateStage.stage]]（校验+staging，引擎/指针零触碰）→ 全就绪才
     * Phase2：pointer 布局 = [[nebflow.core.hotrestart.InstallPointer.promote]]
     * 原子切（previous←旧 current，回滚锚就位）；两种布局随后都注册 OS 托管
     * detached apply（stop→start→健康闸含版本断言→失败自动回滚旧版）。注册
     * 失败 → 指针原样放回（staged 包留在盘上无害）。引擎未在跑 → 不注册 apply，
     * 下一次 start 直接吃新指针/新包。
     */
    private[cli] def twoPhaseLocal(
      jar: os.Path,
      stageOnly: Boolean,
      resolveL: () => Option[String] = () =>
        RestartHelper.resolveLauncher(sys.env, sys.props.getOrElse("user.home", ""), isWindows),
      doStage: (os.Path, os.Path, DetachedApply.Layout) => IO[Either[String, UpdateStage.Staged]] = (j, dir, lay) =>
        UpdateStage.stage(j, dir, lay),
      doRegister: DetachedApply.Plan => IO[Either[String, String]] = p => DetachedApply.register(p),
      // 回滚锚腿（pid-file 盲停批 2026-12-01 · #3605 缺陷三）：注册前从在役引擎
      // 的 /api/health 读当前版本作为 Plan.rollbackVersion——停止腿动工前抓快照，
      // 之后 apply-restart.ps1 的回滚腿健康门才有可信的「期望版本」可断言。
      // create=None（引擎无 token/未监听）或读数失败一律 None ⇒ 健康门退化为
      // 仅断言健康（绝不编造版本）。
      fetchHealthVersion: IO[Option[String]] = GatewayClient.create.flatMap {
        case None => IO.pure(None)
        case Some(client) =>
          client
            .get("/api/health")
            .attempt
            .map {
              case Right(json) => json.hcursor.downField("version").as[String].toOption
              case Left(_) => None
            }
      }
    ): IO[CliResult] =
      IO.blocking(isWindows).flatMap { isWin =>
        resolveL() match
          case None =>
            IO.pure(
              CliResult.Error(
                "stand launcher not found (posix: ~/.stand/bin/stand; windows: %LOCALAPPDATA%\\stand\\stand.cmd; override: STAND_LAUNCHER)",
                1
              )
            )
          case Some(launcher) =>
            val installDir = DetachedApply.installDirOf(launcher)
            val layout = DetachedApply.detectLayout(installDir)
            doStage(jar, installDir, layout).flatMap {
              case Left(err) => IO.pure(CliResult.Error(s"phase1 stage failed (nothing promoted): $err", 1))
              case Right(staged) if stageOnly =>
                IO.pure(
                  CliResult.text(
                    s"phase1 staged: ${staged.jarName} → ${staged.stagedPath} (sha256 ${staged.sha256.take(16)}…${
                        if staged.idempotentHit then ", idempotent hit" else ""
                      })\n  pointer untouched, engine untouched — run without --stage-only to promote + restart"
                  )
                )
              case Right(staged) =>
                val promote = IO.blocking {
                  if layout == DetachedApply.Layout.Pointer then
                    for
                      preCur <- nebflow.core.hotrestart.InstallPointer.readCurrent(installDir)
                      prePrev <- nebflow.core.hotrestart.InstallPointer.readPrevious(installDir)
                      promoted <- nebflow.core.hotrestart.InstallPointer.promote(installDir, staged.version)
                    yield promoted
                      .map(_ => (preCur, prePrev): (Option[String], Option[String]))
                      .left
                      .map(_.toString)
                  else IO.pure(Right((None, None): (Option[String], Option[String])))
                }.flatten
                promote.flatMap {
                  case Left(err) =>
                    IO.pure(CliResult.Error(s"phase2 promote failed (pointer untouched): $err", 1))
                  case Right(pointersBefore) =>
                    val port = nebflow.gateway.GatewayConfig.load.map(_.port.value)
                    port.flatMap { p =>
                      val pidAlive = ProcessManager.readPid().exists(ProcessManager.isRunning)
                      val listener =
                        IO.blocking(SingleInstanceGuard.connectProbeAccepted(p))
                      listener.map(accepted => pidAlive || accepted).flatMap { engineRunning =>
                        if !engineRunning then
                          IO.pure(
                            CliResult.text(
                              s"phase2 done: staged ${staged.version} promoted (pointer/winsort selection face) — engine not running, next start runs ${staged.version}"
                            )
                          )
                        else
                          fetchHealthVersion.flatMap { rv =>
                            IO.blocking(
                              DetachedApply.defaultPlan(
                                DetachedApply.Kind.Update,
                                p,
                                Some(staged.version),
                                ProcessManager.readPid()
                              )
                            ).flatMap {
                              case Left(err) => restoreAndFail(installDir, layout, pointersBefore, err)
                              case Right(plan) =>
                                doRegister(plan.copy(rollbackVersion = rv)).flatMap {
                                  case Right(msg) =>
                                    IO.pure(
                                      CliResult.text(
                                        s"phase1 staged ${staged.version} (sha256 ${staged.sha256.take(16)}…) → phase2 promoted + detached apply registered\n  $msg\n  on health-gate failure the previous version is restored automatically (cause lands in the log)"
                                      )
                                    )
                                  case Left(err) =>
                                    restoreAndFail(installDir, layout, pointersBefore, err)
                                }
                            }
                          }
                      }
                    }
                }
            }
      }

    /** 注册失败 → 指针原样放回（staged 包留在盘上无害），报因退出。 */
    private def restoreAndFail(
      installDir: os.Path,
      layout: DetachedApply.Layout,
      pointersBefore: (Option[String], Option[String]),
      cause: String
    ): IO[CliResult] =
      if layout != DetachedApply.Layout.Pointer then
        IO.pure(CliResult.Error(s"apply registration failed (selection face unchanged): $cause", 1))
      else
        pointersBefore match
          case (Some(cur), prev) =>
            nebflow.core.hotrestart.InstallPointer
              .writePointers(installDir, cur, prev)
              .attempt
              .map { _ =>
                CliResult.Error(s"apply registration failed — pointers restored to $cur: $cause", 1)
              }
          case (None, _) =>
            IO.pure(CliResult.Error(s"apply registration failed (no pointer to restore — layout had none): $cause", 1))

    private def isWindows: Boolean = System.getProperty("os.name").toLowerCase.contains("win")

    private final case class Captured(exitCode: Int, output: String)

    /** Run a command, merged stdout+stderr. A missing binary is exit 127, never a throw. */
    private def runCapture(cmd: Seq[String], extraEnv: Map[String, String]): Captured =
      try
        val pb = new ProcessBuilder(cmd*)
        pb.redirectErrorStream(true)
        extraEnv.foreach((k, v) => pb.environment().put(k, v))
        val p = pb.start()
        val out = new String(p.getInputStream.readAllBytes(), "UTF-8")
        Captured(p.waitFor(), out)
      catch case e: java.io.IOException => Captured(127, e.getMessage)

    /** Last 15 non-blank output lines, for the failure message. */
    private def outputTail(out: String): String =
      val lines = out.linesIterator.map(_.trim).filter(_.nonEmpty).toList
      if lines.isEmpty then "" else "\n  installer output (tail):\n    " + lines.takeRight(15).mkString("\n    ")

    /**
     * Local channel update (stable or --beta). Two-step on purpose: the installer
     * is downloaded to a temp file (curl -f / Invoke-WebRequest -OutFile), checked
     * non-empty, then executed. The former `curl | sh` pipe reported "Update
     * completed" for an empty/failed download (sh exits 0 on empty input). Each
     * step has its own failure message; the temp file is always removed.
     */
    private[cli] def localChannelInstall(beta: Boolean, isWindows: Boolean): CliResult =
      val channelWire = if beta then "beta" else "stable"
      val url = if isWindows then nebflow.shared.Branding.installPs1Url else nebflow.shared.Branding.installUrl
      val tmp = java.nio.file.Files.createTempFile("stand-install-", if isWindows then ".ps1" else ".sh")
      try
        println(s"[1/4] Checking update channel [$channelWire] (current: ${nebflow.Version.string})...")
        println(s"[2/4] Downloading installer from $url...")
        val fetch =
          if isWindows then
            runCapture(
              Seq(
                "powershell",
                "-NoProfile",
                "-ExecutionPolicy",
                "Bypass",
                "-Command",
                s"Invoke-WebRequest -UseBasicParsing -Uri '$url' -OutFile '${tmp.toString}'"
              ),
              Map.empty
            )
          else runCapture(Seq("curl", "-fsSL", "-o", tmp.toString, url), Map.empty)
        if fetch.exitCode != 0 then
          CliResult.Error(
            s"Update failed at step [downloading]: could not download the installer from $url (download exit ${fetch.exitCode})${outputTail(fetch.output)}",
            fetch.exitCode
          )
        else if java.nio.file.Files.size(tmp) == 0L then
          CliResult.Error(
            s"Update failed at step [verifying]: the installer downloaded from $url is empty — nothing was run",
            1
          )
        else
          println(s"[3/4] Running installer [$channelWire] (staging & updating)...")
          val run =
            if isWindows then
              runCapture(
                Seq("powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", tmp.toString),
                if beta then Map("CHANNEL" -> "beta") else Map.empty
              )
            else runCapture(Seq("sh", tmp.toString) ++ (if beta then Seq("--beta") else Nil), Map.empty)
          if run.exitCode == 0 then CliResult.text(s"[4/4] Update completed [$channelWire]")
          else
            CliResult.Error(
              s"Update failed at step [staging]: the installer exited with code ${run.exitCode}${outputTail(run.output)}",
              run.exitCode
            )
      finally java.nio.file.Files.deleteIfExists(tmp)

    /** Trigger update on a remote device via the gateway (P2P first, relay fallback). */
    private def remoteUpdate(deviceName: String, beta: Boolean): IO[CliResult] =
      GatewayClient.create.flatMap {
        case None =>
          IO.pure(
            CliResult.Error("Gateway not running. Start with 'stand start' (local gateway needed for neblink status)")
          )
        case Some(client) =>
          val channelWire = if beta then "beta" else "stable"
          val clientRequestId = java.util.UUID.randomUUID().toString
          val payload = io.circe.Json.obj(
            "device" -> deviceName.asJson,
            "channel" -> channelWire.asJson,
            "beta" -> beta.asJson,
            "clientRequestId" -> clientRequestId.asJson
          )
          client
            .post("/api/neblink/remote-update", payload)
            .flatMap { resp =>
              val success = resp.hcursor.downField("success").as[Boolean].getOrElse(false)
              val msg = resp.hcursor
                .downField("message")
                .as[String]
                .orElse(resp.hcursor.downField("error").as[String])
                .getOrElse("Unknown error")
              if success then IO.pure(CliResult.text(s"Remote update on $deviceName: $msg"))
              else IO.pure(CliResult.Error(msg))
            }
            .handleErrorWith { e =>
              IO.pure(CliResult.Error(s"Gateway request failed: ${e.getMessage}"))
            }
      }

  end UpdateRun

end UpdateCommand

object UninstallCommand extends CliCommand:

  private[cli] def unixDownloadCommand(url: String, target: String): Seq[String] =
    Seq("curl", "-fsSL", "-o", target, url)

  private[cli] def unixExecuteCommand(target: String): Seq[String] = Seq("bash", target)

  private[cli] def createUnixTempScript(): java.nio.file.Path =
    val dir = java.nio.file.Files.createTempDirectory("stand-uninstall-")
    val path = dir.resolve("uninstall.sh")
    val view = java.nio.file.Files.getFileStore(dir).supportsFileAttributeView("posix")
    if view then
      java.nio.file.Files.createFile(
        path,
        java.nio.file.attribute.PosixFilePermissions
          .asFileAttribute(java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"))
      )
    else java.nio.file.Files.createFile(path)

  def name = "uninstall"
  def description = s"Uninstall ${nebflow.shared.Branding.productName}"
  def subcommands = List(UninstallRun)
  def examples = List("stand uninstall")

  private object UninstallRun extends CliSubcommand:
    def name = "run"
    def description = "Run uninstall"
    def params = Nil

    def run(ctx: CliContext): IO[CliResult] =
      IO.blocking {
        import sys.process.*
        val isWindows = System.getProperty("os.name").toLowerCase.contains("win")
        val url = if isWindows then nebflow.shared.Branding.uninstallPs1Url else nebflow.shared.Branding.uninstallUrl
        val exitCode =
          if isWindows then
            val script = """powershell -Command "& { iwr """ + url + """ | iex }" """
            script.!
          else
            val temp = createUnixTempScript()
            try
              val download = unixDownloadCommand(url, temp.toString)
              val curlCode = new java.lang.ProcessBuilder(download*).inheritIO().start().waitFor()
              if curlCode != 0 then
                System.err.println(
                  s"Uninstall download failed: ${download.mkString(" ")} (URL: $url, curl exit: $curlCode)"
                )
                curlCode
              else
                val execute = unixExecuteCommand(temp.toString)
                val code = new java.lang.ProcessBuilder(execute*).inheritIO().start().waitFor()
                if code != 0 then
                  System.err.println(s"Uninstall failed: ${execute.mkString(" ")} (URL: $url, curl exit: 0)")
                code
            finally
              java.nio.file.Files.deleteIfExists(temp)
              java.nio.file.Files.deleteIfExists(temp.getParent)
        exitCode match
          case 0 => CliResult.text("Uninstall completed")
          // 3 = partial (release/uninstall.ps1): the rest is removed; locked
          // leftovers are listed above and in the residue file. Not a failure.
          case 3 =>
            CliResult.text(
              "Uninstall partially completed: some files were still locked and are listed above (residue file in TEMP). Reboot and re-run 'stand uninstall', or delete them by hand."
            )
          case _ => CliResult.Error("Uninstall failed", exitCode)
      }

  end UninstallRun

end UninstallCommand

object VersionCommand extends CliCommand:
  def name = "version"
  def description = "Show version"
  def subcommands = List(VersionShow)
  def examples = List("stand version")

  private object VersionShow extends CliSubcommand:
    def name = "show"
    def description = "Display version number"
    def params = Nil

    def run(ctx: CliContext): IO[CliResult] =
      if ctx.json then IO.pure(CliResult.Json(io.circe.Json.obj("version" -> nebflow.Version.string.asJson)))
      else IO.pure(CliResult.text(s"${nebflow.shared.Branding.productName} ${nebflow.Version.string}"))

object StartCommand extends CliCommand:
  def name = "start"
  def description = "Start the Gateway server"
  def subcommands = List(StartRun)
  def examples = List("stand start")

  private object StartRun extends CliSubcommand:
    def name = "run"
    def description = "Start the Gateway"
    def params = Nil

    def run(ctx: CliContext): IO[CliResult] =
      // Delegated to Main.scala — this command triggers GatewayMain
      IO.pure(CliResult.Error("start is handled by Main.scala directly"))

object StopCommand extends CliCommand:
  def name = "stop"
  def description = "Stop the running Gateway"
  def subcommands = List(StopRun)
  def examples = List("stand stop", "stand stop --force", "stand stop --tree")

  private[cli] object StopRun extends CliSubcommand:
    def name = "run"
    def description = "Stop the Gateway (--force skips the ownership gate; --tree kills an sbt-managed chain)"

    def params = List(
      CliParam(
        "force",
        None,
        "Skip the ownership gate (identity check, port confirmation and the 8080/8097 dev-host gate always apply)",
        isFlag = true
      ),
      CliParam(
        "tree",
        None,
        "Stop the whole sbt-managed process chain; degrades to a single-process stop when no sbt ancestor exists",
        isFlag = true
      )
    )

    def run(ctx: CliContext): IO[CliResult] =
      runStop(stopOptions(ctx))

  end StopRun

  /**
   * StopOutcome → CliResult mapping (piece 4): Stopped/NotRunning exit 0
   * (not-running is idempotent success), Refused/Failed exit 1. Exposed for
   * the spec to drive with injected deps — zero real signals there.
   */
  private[cli] def runStop(
    opts: ProcessManager.StopOptions,
    deps: ProcessManager.StopDeps = ProcessManager.StopDeps()
  ): IO[CliResult] =
    ProcessManager.stopHardened(opts, deps).map {
      // 退出码统一（作者 15:32 批）：未运行 = 3（与 status 一致），不再按成功 0。
      case ProcessManager.StopOutcome.NotRunning =>
        CliResult.Exit(3, s"${nebflow.shared.Branding.productName} is not running")
      case ProcessManager.StopOutcome.Stopped(message) =>
        CliResult.Exit(0, message)
      case ProcessManager.StopOutcome.Refused(reason) =>
        CliResult.Error(reason, 1)
      case ProcessManager.StopOutcome.Failed(reason) =>
        CliResult.Error(reason, 1)
    }

  private[cli] def stopOptions(ctx: CliContext): ProcessManager.StopOptions =
    ProcessManager.StopOptions(
      force = ctx.args.get("force").contains("true"),
      tree = ctx.args.get("tree").contains("true")
    )

end StopCommand

object StatusCommand extends CliCommand:
  def name = "status"
  def description = "Check if Gateway is running"
  def subcommands = List(StatusCheck)
  def examples = List("stand status")

  private[cli] object StatusCheck extends CliSubcommand:
    def name = "check"
    def description = "Check Gateway status"
    def params = Nil

    def run(ctx: CliContext): IO[CliResult] =
      GatewayClient.readPort.flatMap { port =>
        DetachedApply.readState(nebflow.shared.PathUtil.dataRoot).flatMap { applyState =>
          IO.blocking {
          val pidOpt = nebflow.cli.ProcessManager.readPid()
          val pidRunning = pidOpt.exists(nebflow.cli.ProcessManager.isRunning)
          // A5: the pid file alone made `status` report "✗ Gateway not running"
          // while the gateway was actually serving (cross-home start, raced
          // cleanup, an older build that wrote no pid). Probe the port too:
          // an identity probe first (is the occupant ours?), then a plain TCP
          // connect to tell "someone else is on this port" from "free".
          val ours =
            if pidRunning then None
            else nebflow.cli.SingleInstanceGuard.checkPortBlocking("127.0.0.1", port)
          val foreign =
            if pidRunning || ours.isDefined then false
            else nebflow.cli.SingleInstanceGuard.connectProbeAccepted(port)
          val running = pidRunning || ours.isDefined

          // Phase 2 (§3.1): ownership sidecar fields — daemon true only for
          // launcher-started instances; no meta file → null (not false).
          val meta = PidMeta.read()
          val startedBy = meta.map(_.startedBy)
          val mode = meta.flatMap(_.mode)
          val daemon: Option[Boolean] = startedBy.map(_ == PidMeta.StartedByLauncher)
          val applyFailure = applyState.flatMap(s => DetachedApply.formatFailureNotice(s, nebflow.shared.PathUtil.dataRoot))

          // Exit codes: 0 running / 3 not running / 4 abnormal (foreign
          // occupant). CliResult.Exit keeps the text face prefix-free.
          val code = if running then 0 else if foreign then 4 else 3

          if ctx.json then
            val lastApplyJson = applyState.map { s =>
              io.circe.Json.obj(
                "kind" -> s.kind.asJson,
                "phase" -> s.phase.asJson,
                "port" -> s.port.asJson,
                "targetVersion" -> s.targetVersion.asJson,
                "cause" -> s.cause.asJson,
                "ts" -> s.ts.asJson,
                "log" -> DetachedApply.logPath(nebflow.shared.PathUtil.dataRoot).toString.asJson
              )
            }
            CliResult.Exit(
              code,
              io.circe.Json
                .obj(
                  "running" -> running.asJson,
                  "pid" -> pidOpt.asJson,
                  "port" -> port.asJson,
                  "version" -> nebflow.Version.string.asJson,
                  "daemon" -> daemon.asJson,
                  "startedBy" -> startedBy.asJson,
                  "mode" -> mode.asJson,
                  "lastApply" -> lastApplyJson.asJson
                )
                .spaces2
            )
          else
            val head =
              if pidRunning then s"✓ Gateway running (pid: ${pidOpt.get}, port: $port)"
              else if ours.isDefined then s"✓ Gateway running (port: $port, no pid file)"
              else if foreign then s"✗ Gateway not running (port $port is in use by another program)"
              else "✗ Gateway not running"
            val metaLines = startedBy match
              case Some(by) =>
                List(
                  s"  started-by: $by" +
                    mode.fold("")(m => s" ($m)") +
                    (if daemon.contains(true) then " [daemon]" else "")
                )
              case None => Nil
            val applyLines = applyFailure.toList
            CliResult.Exit(code, (head :: metaLines ++ applyLines).mkString("\n"))
          end if
          }
        }
      }

    end run

  end StatusCheck

end StatusCommand

object DoctorCommand extends CliCommand:
  def name = "doctor"
  def description = "Diagnose and fix environment issues"
  def subcommands = List(DoctorRun)
  def examples = List("stand doctor", "stand doctor --fix", "stand doctor --fix-seq-counter")

  private[cli] def runDiagnostics(ctx: CliContext): CliResult =
    DoctorRun.runSync(ctx)

  private object DoctorRun extends CliSubcommand:
    def name = "check"
    def description = "Run diagnostics (--fix to auto-repair)"

    def params = List(
      CliParam("fix", short = Some('f'), description = "Automatically fix detected issues", isFlag = true),
      CliParam(
        "fix-seq-counter",
        None,
        "Safely rebuild missing/corrupt db/seq/counter.json from maxExistingSeq + 1",
        isFlag = true
      )
    )

    def run(ctx: CliContext): IO[CliResult] =
      IO.blocking(runSync(ctx))

    def runSync(ctx: CliContext): CliResult = {
      val fix = ctx.args.get("fix").contains("true")
      val fixSeqCounter = fix || ctx.args.get("fix-seq-counter").contains("true")
        val osName = sys.props.getOrElse("os.name", "").toLowerCase
        val isWindows = osName.contains("win")
        val isMac = osName.contains("mac")
        val isLinux = osName.contains("linux")

        val checks = scala.collection.mutable.ListBuffer.empty[Diagnostic]
        val fixes = scala.collection.mutable.ListBuffer.empty[String]
        val configDir = ctx.configDir
        val configPath = nebflow.shared.PathUtil.configJsonReadPath(configDir)

        // --- 1. Java ---
        val javaVer = sys.props.getOrElse("java.version", "unknown")
        val javaMajor =
          try javaVer.takeWhile(_.isDigit).toInt
          catch case _ => 0
        val javaOk = javaMajor >= 21
        checks += Diagnostic(
          "Java",
          javaOk,
          javaVer,
          if !javaOk && fix then
            fixes += "Java 21+ required — please install or update JDK (https://adoptium.net/temurin/releases/?version=21)"
            "Java 21+ required — install JDK 21, then re-run 'stand doctor --fix'"
          else if !javaOk then
            "Java 21+ required — install JDK 21 (https://adoptium.net/temurin/releases/?version=21), then re-run 'stand doctor'"
          else ""
        )

        // --- 2. Config file ---
        val configExists = os.exists(configPath)
        val (configOk, configDetail, configFix) =
          if !configExists then
            if fix then
              os.write.over(configPath, "{}", createFolders = true)
              fixes += s"Created empty config: $configPath"
              (true, s"Created: $configPath", "")
            else (false, s"Not found: $configPath", "Run with --fix to create")
          else
            // Validate JSON
            val content =
              try os.read(configPath)
              catch case _ => ""
            parse(content) match
              case Right(json) =>
                // Check it's a valid object (not array or primitive)
                if json.isObject then (true, s"Valid JSON ($configPath)", "")
                else if fix then
                  val backupPath = configDir / (configPath.last + nebflow.shared.PathUtil.configMigrationBackupSuffix)
                  os.move.over(configPath, backupPath)
                  os.write.over(configPath, "{}")
                  fixes += s"Invalid JSON (was ${json.name}) — backed up to $backupPath, reset to {}"
                  (true, s"Reset to empty: $configPath", "")
                else (false, s"Invalid: expected JSON object, got ${json.name}", "Run with --fix to reset")
              case Left(err) =>
                // Try to restore from snapshot
                val snaps = ConfigSnapshot.snapshots()
                if fix then
                  snaps.headOption match
                    case Some(snap) =>
                      try
                        os.copy.over(snap, configPath, createFolders = true)
                        fixes += s"Restored config from snapshot: ${snap.last}"
                        (true, s"Restored from snapshot: ${snap.last}", "")
                      catch
                        case e: Exception =>
                          val backupPath =
                            configDir / (configPath.last + nebflow.shared.PathUtil.configMigrationBackupSuffix)
                          try os.move.over(configPath, backupPath)
                          catch case _ => ()
                          os.write.over(configPath, "{}")
                          fixes += s"Corrupt config (parse error at ${err.message}) — backed up, reset to {}"
                          (true, "Reset to empty", "")
                    case None =>
                      val backupPath =
                        configDir / (configPath.last + nebflow.shared.PathUtil.configMigrationBackupSuffix)
                      try os.move.over(configPath, backupPath)
                      catch case _ => ()
                      os.write.over(configPath, "{}")
                      fixes += s"Corrupt config (no snapshots) — backed up, reset to {}"
                      (true, "Reset to empty", "")
                else (false, s"Corrupt JSON: ${err.message}", "Run with --fix to restore from snapshot")
                end if
            end match
        checks += Diagnostic("Config", configOk, configDetail, configFix)

        // --- 3. Config snapshots ---
        val snaps = ConfigSnapshot.snapshots()
        if snaps.nonEmpty then
          checks += Diagnostic("Snapshots", true, s"${snaps.length} snapshot(s), latest: ${snaps.head.last}", "")
        else checks += Diagnostic("Snapshots", true, "No snapshots yet (created on next successful start)", "")

        // --- 4. Auth token ---
        val authPath = configDir / "auth.json"
        val authExists = os.exists(authPath)
        checks += Diagnostic(
          "Auth",
          authExists,
          if authExists then authPath.toString else s"Not found: $authPath",
          if !authExists then "Created automatically on next start" else ""
        )

        // --- 5. PID file / Gateway status ---
        val isDefaultRoot =
          nebflow.core.root.IsolationGuards.normalize(configDir) ==
            nebflow.core.root.IsolationGuards.normalize(nebflow.shared.PathUtil.dataRoot)
        val pidOpt =
          if isDefaultRoot then ProcessManager.readPid()
          else nebflow.core.root.DeviceLedger.readPid(configDir)
        val gatewayRunning = pidOpt.exists(ProcessManager.isRunning)
        val port = nebflow.shared.Branding
          .env("GATEWAY_PORT")
          .flatMap(_.toIntOption)
          .getOrElse(nebflow.shared.Defaults.brandDefaultPort)
        if gatewayRunning then checks += Diagnostic("Gateway", true, s"Running (pid=${pidOpt.get}, port=$port)", "")
        else
          // Stale PID file? 台账在设备层（账号数据隔离批 P5），探活与清账同源走 ProcessManager.pidPath
          val pidExists = os.exists(ProcessManager.pidPath)
          if pidExists && fix then
            ProcessManager.removePid()
            fixes += "Removed stale PID file"
            checks += Diagnostic(
              "Gateway",
              false,
              "Not running (cleaned stale PID file)",
              "Run 'stand start' to start"
            )
          else if pidExists then
            checks += Diagnostic(
              "Gateway",
              false,
              "Not running (stale PID file)",
              "Run with --fix to clean, or 'stand start'"
            )
          else checks += Diagnostic("Gateway", false, "Not running", "Run 'stand start'")
          end if
        end if

        // --- 6. Disk space ---
        val homeDir = java.io.File(sys.props("user.home"))
        val freeGB = homeDir.getUsableSpace / (1024 * 1024 * 1024)
        val totalGB = homeDir.getTotalSpace / (1024 * 1024 * 1024)
        val usagePercent = ((totalGB - freeGB) * 100 / Math.max(totalGB, 1))
        val diskOk = usagePercent < 90
        checks += Diagnostic(
          "Disk",
          diskOk,
          s"${freeGB}GB free / ${totalGB}GB total (${usagePercent}% used)",
          if !diskOk then "Free up disk space" else ""
        )

        // --- 7. Sessions directory ---
        val sessionsDir = configDir / "sessions"
        val sessionsOk = os.exists(sessionsDir)
        if !sessionsOk && fix then
          os.makeDir.all(sessionsDir)
          fixes += s"Created sessions directory: $sessionsDir"
          checks += Diagnostic("Sessions", true, s"Created: $sessionsDir", "")
        else
          checks += Diagnostic(
            "Sessions",
            sessionsOk,
            if sessionsOk then s"$sessionsDir" else "Not found",
            if !sessionsOk then "Run with --fix to create" else ""
          )

        // --- 8. Port availability (if gateway not running) ---
        if !gatewayRunning then
          try
            val serverSocket = new java.net.ServerSocket(port)
            serverSocket.close()
            checks += Diagnostic("Port", true, s"$port available", "")
          catch
            case _: java.net.BindException =>
              checks += Diagnostic(
                "Port",
                false,
                s"Port $port in use by another process",
                if isWindows then "Run 'netstat -ano | findstr :$port' to find the process"
                else s"Run 'lsof -i :$port' to find the process"
              )
            case _ =>
              checks += Diagnostic("Port", true, s"$port (check skipped)", "")
        end if

        // --- 9. Platform-specific checks ---
        if isWindows then
          // Check if running from a path with non-ASCII characters (common issue on Chinese Windows)
          val home = sys.props("user.home")
          val hasNonAscii = home.exists(c => c > 127)
          if hasNonAscii then
            checks += Diagnostic("Platform", true, s"Windows (home has non-ASCII chars — usually OK)", "")
          else checks += Diagnostic("Platform", true, "Windows", "")

          // Cross-drive check: warn if working directory and home are on different drives
          val pwd = sys.props("user.dir")
          val homeDrive = home.take(1).toUpperCase
          val pwdDrive = pwd.take(1).toUpperCase
          if homeDrive != pwdDrive then
            checks += Diagnostic(
              "Paths",
              true,
              s"Home=$homeDrive: drive, CWD=$pwdDrive: drive (cross-drive paths resolved automatically)",
              ""
            )
          else checks += Diagnostic("Paths", true, s"Home=$home CWD=$pwd", "")
        else
          // Unix: check write permission on config dir
          val canWrite = configDir.toIO.canWrite()
          checks += Diagnostic(
            "Permissions",
            canWrite,
            if canWrite then s"Write OK: $configDir" else s"Cannot write: $configDir",
            if !canWrite && fix then
              try
                configDir.toIO.setWritable(true)
                fixes += s"Fixed write permission: $configDir"
                "Fixed"
              catch case _ => "Run: chmod u+w " + configDir.toString
            else if !canWrite then "Run: chmod u+w " + configDir.toString
            else ""
          )
        end if

        // --- 10. Logs directory ---
        val logsDir = configDir / "logs"
        val logsOk = os.exists(logsDir)
        if !logsOk && fix then
          os.makeDir.all(logsDir)
          fixes += s"Created logs directory: $logsDir"
          checks += Diagnostic("Logs", true, s"Created: $logsDir", "")
        else
          checks += Diagnostic(
            "Logs",
            logsOk,
            if logsOk then s"$logsDir" else "Not found (auto-created on start)",
            if !logsOk then "" else ""
          )

        // --- 11. NebLink domain / legacy domain check ---
        checks += checkNeblinkDomain(configDir, fix, fixes)

        // --- 12. DB seq/counter.json integrity (design §3.6) ---
        checks += checkSeqCounter(configDir, gatewayRunning, fixSeqCounter, fixes)

        // --- Build output ---
        if ctx.json then
          CliResult.Json(
            Json.obj(
              "version" -> nebflow.Version.string.asJson,
              "checks" -> checks.toList.map { d =>
                Json.obj(
                  "name" -> d.name.asJson,
                  "ok" -> d.ok.asJson,
                  "detail" -> d.detail.asJson,
                  "hint" -> d.hint.asJson
                )
              }.asJson,
              "fixes" -> fixes.toList.asJson
            )
          )
        else
          val lines = scala.collection.mutable.ListBuffer.empty[String]
          lines += s"${nebflow.shared.Branding.productName} ${nebflow.Version.string} — diagnostics"
          lines += ""
          for d <- checks do
            val icon = if d.ok then "✓" else "✗"
            val line = s"  $icon ${d.name}: ${d.detail}"
            lines += line
            if d.hint.nonEmpty then lines += s"     → ${d.hint}"
          if fixes.nonEmpty then
            lines += ""
            lines += "Fixes applied:"
            fixes.foreach(f => lines += s"  ✓ $f")
          CliResult.Text(lines.toList)
        end if
      }

    private def extractHost(rawUrl: String): Option[String] =
      val trimmed = rawUrl.trim
      if trimmed.isEmpty then None
      else
        val normalized = if trimmed.contains("://") then trimmed else s"https://$trimmed"
        scala.util
          .Try(Option(java.net.URI.create(normalized).getHost))
          .toOption
          .flatten
          .map(_.trim.toLowerCase(java.util.Locale.ROOT))
          .filter(_.nonEmpty)

    private def isRetiredNebflowHost(host: String): Boolean =
      val h = host.trim.toLowerCase(java.util.Locale.ROOT)
      h == "nebflow.space" || h.endsWith(".nebflow.space")

    private def checkNeblinkDomain(
      configDir: os.Path,
      fix: Boolean,
      fixes: scala.collection.mutable.ListBuffer[String]
    ): Diagnostic =
      val cfgPath = configDir / "neblink" / "config.json"
      val defaultServerUrl = nebflow.shared.Branding.serverUrl
      val defaultServerHost = extractHost(defaultServerUrl).getOrElse("link.mystand.space")
      val defaultLogtoEndpoint = nebflow.neblink.core.LogtoConfig.embeddedDefault.endpoint
      val defaultPortalUrl = nebflow.shared.Branding.portalUrl

      if !os.exists(cfgPath) then
        Diagnostic("NebLinkDomain", true, s"Not configured (built-in default: $defaultServerUrl)", "")
      else
        val raw =
          try os.read(cfgPath)
          catch case _: Exception => ""
        parse(raw) match
          case Left(err) =>
            Diagnostic(
              "NebLinkDomain",
              false,
              s"Corrupt JSON: $cfgPath (${err.message})",
              s"Back up or fix $cfgPath, then re-run 'stand login'"
            )
          case Right(json) =>
            val c = json.hcursor
            val serverUrlOpt = c
              .downField("neblinkServer")
              .downField("url")
              .as[String]
              .toOption
              .orElse(c.downField("neblinkServer").downField("server").as[String].toOption)
              .map(_.trim)
              .filter(_.nonEmpty)
            val logtoEndpointOpt = c
              .downField("logto")
              .downField("endpoint")
              .as[String]
              .toOption
              .map(_.trim)
              .filter(_.nonEmpty)
            val portalUrlOpt = c.downField("portalUrl").as[String].toOption.map(_.trim).filter(_.nonEmpty)

            val deprecatedFindings = List(
              serverUrlOpt.flatMap(u => extractHost(u).filter(isRetiredNebflowHost).map(h => s"neblinkServer.url=$h")),
              logtoEndpointOpt.flatMap(u => extractHost(u).filter(isRetiredNebflowHost).map(h => s"logto.endpoint=$h")),
              portalUrlOpt.flatMap(u => extractHost(u).filter(isRetiredNebflowHost).map(h => s"portalUrl=$h"))
            ).flatten

            if deprecatedFindings.nonEmpty then
              if fix then
                json.as[nebflow.neblink.core.NeblinkConfig] match
                  case Right(cfg) =>
                    val updatedServer = cfg.neblinkServer.map { s =>
                      if extractHost(s.url).exists(isRetiredNebflowHost) then s.copy(url = defaultServerUrl) else s
                    }
                    val updatedLogto = cfg.logto.map { l =>
                      if extractHost(l.endpoint).exists(isRetiredNebflowHost) then l.copy(endpoint = defaultLogtoEndpoint)
                      else l
                    }
                    val updatedPortal = cfg.portalUrl.map { p =>
                      if extractHost(p).exists(isRetiredNebflowHost) then defaultPortalUrl else p
                    }
                    val updated =
                      cfg.copy(neblinkServer = updatedServer, logto = updatedLogto, portalUrl = updatedPortal)
                    nebflow.neblink.core.NeblinkConfig
                      .saveAt(configDir, updated)
                      .unsafeRunSync()(using cats.effect.unsafe.implicits.global)
                    fixes += s"Migrated deprecated NebLink domain(s) (${deprecatedFindings.mkString(", ")}) -> $defaultServerUrl in $cfgPath"
                    Diagnostic(
                      "NebLinkDomain",
                      true,
                      s"Migrated deprecated domain(s) (${deprecatedFindings.mkString(", ")}) -> $defaultServerUrl",
                      "Re-run 'stand logout && stand login' if tunnel session token was issued by the old domain"
                    )
                  case Left(decodeErr) =>
                    Diagnostic(
                      "NebLinkDomain",
                      false,
                      s"WARN [deprecated]: ${deprecatedFindings.mkString(", ")} (auto-fix decode failed: ${decodeErr.getMessage})",
                      s"Update $cfgPath to use $defaultServerUrl and re-run 'stand logout && stand login'"
                    )
              else
                Diagnostic(
                  "NebLinkDomain",
                  false,
                  s"WARN [deprecated]: ${deprecatedFindings.mkString(", ")} at $cfgPath (built-in default: $defaultServerUrl)",
                  s"Run 'stand doctor --fix' to migrate to $defaultServerUrl, then 'stand logout && stand login'"
                )
            else
              val serverHostOpt = serverUrlOpt.flatMap(extractHost)
              serverHostOpt match
                case Some(h) if h != defaultServerHost =>
                  Diagnostic(
                    "NebLinkDomain",
                    false,
                    s"WARN [drift]: neblinkServer.url host '$h' differs from built-in default '$defaultServerHost' ($defaultServerUrl) at $cfgPath",
                    s"If unintended, update $cfgPath to $defaultServerUrl and re-run 'stand logout && stand login'"
                  )
                case Some(h) =>
                  Diagnostic("NebLinkDomain", true, s"OK ($h)", "")
                case None =>
                  Diagnostic("NebLinkDomain", true, s"OK (default: $defaultServerUrl)", "")
              end match
        end match
      end if

    private def checkSeqCounter(
      configDir: os.Path,
      gatewayRunning: Boolean,
      fixSeqCounter: Boolean,
      fixes: scala.collection.mutable.ListBuffer[String]
    ): Diagnostic =
      nebflow.db.Db.inspectSeqCounter(configDir.toNIO) match
        case nebflow.db.SeqCounterStatus.Fresh(_) =>
          Diagnostic("SeqCounter", true, s"Uninitialized (no db data yet at ${configDir / "db"})", "")
        case nebflow.db.SeqCounterStatus.Healthy(file, next) =>
          Diagnostic("SeqCounter", true, s"OK (next=$next at $file)", "")
        case nebflow.db.SeqCounterStatus.MissingWithData(file) =>
          handleBadSeqCounter(file, "MISSING", gatewayRunning, fixSeqCounter, fixes)
        case nebflow.db.SeqCounterStatus.Corrupt(file, why) =>
          handleBadSeqCounter(file, s"CORRUPT ($why)", gatewayRunning, fixSeqCounter, fixes)

    private def handleBadSeqCounter(
      file: java.nio.file.Path,
      label: String,
      gatewayRunning: Boolean,
      fixSeqCounter: Boolean,
      fixes: scala.collection.mutable.ListBuffer[String]
    ): Diagnostic =
      if fixSeqCounter then
        if gatewayRunning then
          Diagnostic(
            "SeqCounter",
            false,
            s"seq counter $label at $file — cannot rebuild while gateway is running",
            "Stop gateway ('stand stop') then run 'stand doctor --fix-seq-counter'"
          )
        else
          nebflow.db.Db.recoverSeqCounter(file.getParent.getParent.getParent) match
            case Right(next) =>
              fixes += s"Rebuilt $file with next=$next (maxExistingSeq + 1, design §3.6)"
              Diagnostic("SeqCounter", true, s"Rebuilt: next=$next ($file)", "")
            case Left(err) =>
              Diagnostic(
                "SeqCounter",
                false,
                s"Failed to rebuild $file: $err",
                "Ensure no other stand process holds db lock and retry 'stand doctor --fix-seq-counter'"
              )
      else
        Diagnostic(
          "SeqCounter",
          false,
          s"seq counter $label at $file while db carries data (renumber-from-zero forbidden; design §3.6)",
          "Run 'stand doctor --fix-seq-counter' (with gateway stopped) to safely rebuild from maxExistingSeq + 1"
        )
  end DoctorRun

  private case class Diagnostic(name: String, ok: Boolean, detail: String, hint: String)
end DoctorCommand
