package nebflow.cli

import cats.effect.IO
import nebflow.core.GuardPlan
import nebflow.gateway.StaleProcessGuard
import nebflow.shared.{InstanceScope, PathUtil}

import scala.collection.mutable.ListBuffer

object ProcessManager:
  /**
   * pid 台账 = **设备层**文件（账号数据隔离批 P5，2026-12-06）。
   *
   * 语义（本批钉死，勿再改回有效根）：一个设备根同一时刻只允许一个宿主进程，判据文件因此
   * 必须与账号无关 —— 落在有效根时，A/B 两账号各有各的 `.pid`，两个进程各写各的台账、
   * 互相看不见，单实例约束直接失效（这正是改前的形态）。落在 [[PathUtil.machineRoot]] 后：
   *  - 平铺档（今日生产）machineRoot == dataRoot ⇒ 磁盘路径逐字节不变；
   *  - 账号档 ⇒ 台账在机器层，切账号不丢、不双份，CLI 的探活口径与引擎的记账口径同源。
   */
  def pidPath: os.Path = nebflow.core.root.DeviceLedger.pidPath(PathUtil.machineRoot)

  private def pidFile: os.Path = pidPath

  /**
   * 单实例闸（P5 的可检验形式，I7）：设备根台账已被**另一个活进程**占着 ⇒ `Left`。
   *
   * 纯判定（`alive` 注入，spec 零真实信号）。放行三种情形：台账空 / 台账 pid 已退出 /
   * 台账 pid 就是自己（幂等重启臂）。拒绝文案带稳定码 `DEVICE-ROOT-BUSY` + 占用者 pid +
   * 设备根路径 —— 两个进程同时指向同一设备根时，第二个必须**显式报错退出**，不许两个都跑起来。
   */
  def claimDeviceInstance(selfPid: Long, alive: Long => Boolean): Either[String, Unit] =
    readPid() match
      case Some(other) if other != selfPid && alive(other) =>
        Left(
          s"DEVICE-ROOT-BUSY: this device root (${PathUtil.machineRoot}) is already served by pid $other; " +
            s"refusing to start a second instance (one machine = one instance = one active account). " +
            s"Run 'stand stop' first, or attach to the running instance."
        )
      case _ => Right(())

  def readPid(): Option[Long] = nebflow.core.root.DeviceLedger.readPid(PathUtil.machineRoot)

  def writePid(pid: Long): Unit =
    os.write.over(pidFile, pid.toString, createFolders = true)

  /**
   * Remove the pid file AND its ownership sidecar — the single cleanup point
   * covering stop, shutdown hooks, doctor --fix and stale clears (phase 2
   * daemon plan §2.2: one deletion path, no orphaned meta).
   */
  def removePid(): Unit =
    if os.exists(pidFile) then os.remove(pidFile)
    PidMeta.remove()

  /**
   * 归属校验的清账（pid-file 盲停批 2026-12-01 · #3606 阶段二）：只在 `.pid`
   * 记的是自己时才删。`.pid` 是每根单槽文件、writePid 无条件覆写——同根异口的
   * 第二实例 boot 可以覆写台账，随后它的退出 `guarantee(removePid)` 会把
   * **别人**的台账整条删掉（#3605 事故窗口 `.pid` 消失的候选机制）。退出面
   * 永不无条件删账：空账或他人账一律不动（留证据给 stop/status 的如实改口）。
   */
  def removePidIfSelf(selfPid: Long): Unit =
    readPid() match
      case Some(p) if p == selfPid => removePid()
      case _ => ()

  def isRunning(pid: Long): Boolean =
    java.lang.ProcessHandle.of(pid).map(_.isAlive).orElse(false)

  // ── 清账闸（2026-12-02 批）：isRunning 假阴性 ≠ 死 ─────────────────────

  /** OS 级 pid 存在性三态（清账闸批 2026-12-02）。 */
  sealed trait PidExistence

  object PidExistence:
    /** 句柄可开（isRunning 可信：true=活 / false=已退出）。 */
    case object Accessible extends PidExistence

    /** OS 进程表里有、句柄打不开 —— 多半是提权/受保护实例（12-01/12-02 事故形）。 */
    case object Inaccessible extends PidExistence

    /** OS 进程表里没有 —— 真死（允许清账）。 */
    case object Gone extends PidExistence

  /**
   * OS 进程表枚举腿（不需要句柄权限）：Windows = `tasklist /FI "PID eq X" /FO CSV /NH`
   * （所有进程可枚举，命中行必含带引号的 pid 字段；未命中打印本机语言 INFO 行、
   * 无 pid 字段 —— 判据与 UI 语言无关）；POSIX = `/proc/<pid>` 在场。
   * 探测本身失败 ⇒ Inaccessible（fail-closed：宁拒不删活账，不因探测坏了就清）。
   */
  def pidExistence(pid: Long): PidExistence =
    import scala.jdk.OptionConverters.*
    java.lang.ProcessHandle.of(pid).toScala.map(_.isAlive) match
      case Some(true) => PidExistence.Accessible
      case _ => if osProcessListed(pid) then PidExistence.Inaccessible else PidExistence.Gone

  private def osProcessListed(pid: Long): Boolean =
    val os = sys.props.getOrElse("os.name", "").toLowerCase
    try
      if os.contains("win") then
        val p = new ProcessBuilder("tasklist", "/FI", s"PID eq $pid", "/FO", "CSV", "/NH")
          .redirectErrorStream(true)
          .start()
        val out =
          try new String(p.getInputStream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
          finally p.waitFor(8, java.util.concurrent.TimeUnit.SECONDS)
        out.contains("\"" + pid + "\"")
      else java.nio.file.Files.exists(java.nio.file.Path.of("/proc", pid.toString))
    catch case _: Exception => true // 探测失败按「存在但打不开」处理（fail-closed）

  // ── hardened stop (phase 2 daemon plan §3.2) ───────────────────────────

  final case class StopOptions(force: Boolean = false, tree: Boolean = false, cause: String = "manual-stop")

  /**
   * Injection face for the stop specs (R2-8): every OS-touching probe is a
   * function so red cases (8080/8097 dev-host targets, foreign pids, sbt
   * trees) are constructible with zero real signals. The degraded-chain
   * probes (metaRead / startInstantMs / gatewayPortOverride) follow the same
   * discipline — specs inject all three instead of touching the real home
   * or a real process start instant.
   */
  final case class StopDeps(
    readCmd: Long => Option[String] = StaleProcessGuard.readCommandLine,
    listeningPortsOf: Long => List[Int] = StopSupport.pidListeningPorts,
    listenerAlive: Int => Boolean = port => SingleInstanceGuard.connectProbeAccepted(port),
    destroy: Long => Unit = pid => ProcessHandle.of(pid).ifPresent(_.destroy()),
    isRunning: Long => Boolean = ProcessManager.isRunning,
    graceTimeoutMs: Long = 5_000L,
    drainTimeoutMs: Long = SingleInstanceGuard.MaxDrainWaitMs,
    pollMs: Long = 100L,
    metaRead: () => Option[PidMeta.Meta] = () => PidMeta.read(),
    startInstantMs: Long => Option[Long] = ProcessManager.processStartInstantMs,
    gatewayPortOverride: Option[Int] = None,
    /**
     * 目标 pid 的 home 归属证明（隔离实例误伤批 2026-11-04 §1）—— 默认走
     * [[InstanceScope.proveHome]] 的四条腿：`--home`（引擎 daemon 子进程恒带）、
     * `-Duser.home`、命令行里出现本根路径、本根 `.pid` 记账。spec 注入即零真实信号。
     */
    homeProof: (Long, Option[String]) => InstanceScope.HomeProof = (pid, cmd) =>
      InstanceScope.proveHome(cmd, pid, PathUtil.dataRoot.toString, ProcessManager.readPid()),
    /**
     * 停后残留扫描（cli-lifecycle round2）：返回仍在跑、且归属本 home 的 stand jar
     * 进程 pid。默认走 [[sweepHomeJars]]；spec 注入即零真实进程依赖。
     */
    homeSweep: () => List[Long] = () => ProcessManager.sweepHomeJars(),
    /** 残留扫描的等待预算（进程退出可能滞后于 pid 死亡）。 */
    sweepWaitMs: Long = 5_000L,
    /**
     * 端口→监听 PID 反查（pid-file 盲停批 2026-12-01）：台账缺失/过期时按端口
     * 找在役实例的证据腿。生产默认走 [[StopSupport.pidListeningOn]]（Windows =
     * netstat -ano 反查，POSIX = lsof -t）；spec 注入即零真实进程依赖。
     */
    pidListeningOn: Int => Option[Long] = port => StopSupport.pidListeningOn(port),
    /**
     * 台账 pid 的 OS 级存在性（清账闸批 2026-12-02）：`isRunning` 假阴性时区分
     * 「打不开（多半提权实例）」与「真死」。生产默认 = [[ProcessManager.pidExistence]]；
     * spec 注入即零真实进程依赖。
     */
    pidExists: Long => PidExistence = ProcessManager.pidExistence,
    /**
     * 宿主进程树防自杀集合（2026-12-06 停机自杀事故修面）：返回当前 CLI 的
     * 所有严格祖先 PID 与 `STAND_HOST_PID` 环境变量记录的宿主 PID。目标或
     * `--tree` 杀伤集命中此集合 ⇒ 一律 `Refused(HOST-TREE-SUICIDE-REFUSED)`，
     * 零信号、`--force` 不可绕过。spec 可注入自定义集合测零信号边界。
     */
    hostedAncestors: () => Set[Long] = () => ProcessManager.currentHostedAncestors(),
    writeShutdownMarker: String => Unit = cause =>
      nebflow.core.RestartNotice.writeShutdownMarker(nebflow.shared.PathUtil.dataRoot, "cli-stop", cause)
  )

  /** 当前进程的宿主祖先集合：OS 严格父链（不含自身）∪ `STAND_HOST_PID`/`NEBFLOW_HOST_PID`。 */
  def currentHostedAncestors(): Set[Long] =
    val self = java.lang.ProcessHandle.current().pid()
    val ancestors = parentChain(self, maxDepth = 32).drop(1).toSet
    val envHost = nebflow.shared.Branding.env("HOST_PID").flatMap(_.trim.toLongOption).toSet
    ancestors ++ envHost

  /** 纯判定：目标集合命中宿主进程树 ⇒ 拒绝自杀，零信号。 */
  private[cli] def hostedSelfRefusal(targets: List[Long], hostedPids: Set[Long]): Option[String] =
    targets.find(hostedPids.contains).map { hit =>
      s"HOST-TREE-SUICIDE-REFUSED: refusing to stop pid $hit because this command is running inside its own " +
        "process tree (hosted agent/subshell). Stopping the host engine from within would terminate this session " +
        "mid-flight and leave the engine dead with no survivor to continue or restart. Run 'stand restart' " +
        "(OS-detached apply) instead, or run stop/migrate/switch from an external terminal outside the engine."
    }

  /**
   * 同 home 的 stand jar 进程（不含本 CLI 进程）。判据与 stop 的身份门同源：
   * 命令行含 nebflow 标记 + home 归属证明为 Same。读不到命令行的进程不计入
   * （无法证明归属 ⇒ 不报残留，也不杀）——残留清单只列能证明归属的进程。
   *
   * 性能优化（P0 止血 2026-12-09）：先用 ProcessHandle 内存枚举（~10ms），
   * 仅对缺 commandLine 的 java/stand 候选进程在 Windows 上执行**单次批量 CIM 查询**
   * （~340ms），彻底消灭原逐 PID 拉起 PowerShell CIM 的 78s 风暴。
   */
  def sweepHomeJars(): List[Long] =
    try
      import scala.jdk.CollectionConverters.*
      import scala.jdk.OptionConverters.*
      val self = ProcessHandle.current().pid()
      val root = PathUtil.dataRoot.toString
      val recorded = readPid()
      sweepHomeJarsWith(
        selfPid = self,
        root = root,
        recordedPid = recorded,
        processEntries = () =>
          ProcessHandle
            .allProcesses()
            .iterator()
            .asScala
            .map { ph =>
              val info = ph.info()
              (
                ph.pid(),
                info.commandLine().toScala.map(_.trim).filter(_.nonEmpty),
                info.command().toScala.map(_.trim).filter(_.nonEmpty)
              )
            }
            .toList,
        batchWindowsCmds = () =>
          if nebflow.shared.OsFamily.isWindows then StaleProcessGuard.javaProcessCommandLines()
          else Map.empty
      )
    catch case _: Exception => Nil

  private[cli] def isCandidateExecutable(cmd: String): Boolean =
    val norm = cmd.replace('\\', '/').toLowerCase
    val base = norm.lastIndexOf('/') match
      case -1 => norm
      case i => norm.substring(i + 1)
    base == "java" || base == "java.exe" || base == "javaw.exe" ||
    base == "stand" || base == "stand.exe" ||
    base == "nebflow" || base == "nebflow.exe"

  private[cli] def sweepHomeJarsWith(
    selfPid: Long,
    root: String,
    recordedPid: Option[Long],
    processEntries: () => List[(Long, Option[String], Option[String])],
    batchWindowsCmds: () => Map[Long, String]
  ): List[Long] =
    val entries = processEntries().filter(_._1 != selfPid)
    val matched = ListBuffer.empty[Long]
    val candidates = ListBuffer.empty[Long]

    def matchesHome(pid: Long, cmd: String): Boolean =
      StaleProcessGuard.isNebflowCommandLine(cmd) && (
        InstanceScope.proveHome(Some(cmd), pid, root, recordedPid) match
          case InstanceScope.HomeProof.Same(_, _) => true
          case _ => false
      )

    entries.foreach { case (pid, cmdLineOpt, cmdOpt) =>
      cmdLineOpt match
        case Some(cmd) =>
          if matchesHome(pid, cmd) then matched += pid
        case None =>
          if cmdOpt.forall(isCandidateExecutable) then candidates += pid
    }

    if candidates.nonEmpty then
      val batchCmds = batchWindowsCmds()
      candidates.foreach { pid =>
        batchCmds.get(pid).foreach { cmd =>
          if matchesHome(pid, cmd) then matched += pid
        }
      }

    matched.toList
  end sweepHomeJarsWith

  sealed trait StopOutcome

  object StopOutcome:
    case object NotRunning extends StopOutcome
    final case class Stopped(message: String) extends StopOutcome
    final case class Refused(reason: String) extends StopOutcome
    final case class Failed(reason: String) extends StopOutcome

  /**
   * Dev-host refusal markers (phase 2 daemon plan §3.2): command lines that
   * mark a LIVE listener on 8080/8097 as a dev host (sbt dev fork, an
   * assembly jar run straight from the repo's target/). Distinct from
   * [[StaleProcessGuard.NebflowMarkers]] (the "our instance, may manage"
   * face) — opposite semantics, two single authorities, never merged.
   * Deliberately conservative: it also catches `java -cp target/.../nebflow-
   * assembly-*.jar` runs, which are dev-plane by definition (product jars
   * install outside the repo).
   */
  val DevHostMarkers: List[String] = List("GatewayMain", "sbt-launch", "/target/")

  /** Ancestor-chain markers identifying an sbt-managed process tree. */
  val SbtMarkers: List[String] = List("sbt-launch", "xsbt", "/target/")

  private[cli] def isSbtCommandLine(cmdline: String): Boolean =
    SbtMarkers.exists(cmdline.contains)

  /** Hard gate ports — never stoppable through this CLI, not even with --force. */
  val ProtectedPorts: List[Int] = List(8080, 8097)

  /**
   * The hardened stop face — five pieces, in order:
   *   0. ledger verdict (pid-file 盲停批 2026-12-01 · #3606 阶段二)：台账缺失/
   *      过期不再静默报 NotRunning——按端口反查监听者：确认是本实例（命令行含
   *      nebflow.Main 且带对应 --port/根）⇒ 走既有温和停止链；端口被人占且
   *      无法证明归属 ⇒ 如实拒绝（fail-closed，零信号）；登记过期但端口仍被占
   *      ⇒ 拒绝清账（防 isRunning 假阴性误删活账）。登记缺失 + 端口无人监听
   *      才是真「没在跑」——两种「找不到实例」从此分开说。
   *   1. pid identity check (NebflowMarkers; anything else = refuse, zero
   *      signal) — EXCEPT the command-line-unreadable case, which now runs
   *      the degraded identity chain ([[DegradedIdentity]], 新设备首用批
   *      2026-10-22): Windows JDKs return an empty command line for every
   *      process the JVM did not spawn (the `stand start` daemon child is
   *      always one of those to a later `stand stop` JVM), so a plain
   *      refusal there meant the user's own legal instance could never be
   *      stopped. The chain only ever PASSES on pid-meta + start-time match
   *      or a same-source port-listener proof; a READABLE foreign command
   *      line still refuses exactly as before.
   *   +. 8080/8097 dev-host hard gate (above --force)
   *   2. ownership gate + optional tree handling (`--tree` unlocks non-launcher
   *      owners; when an sbt ancestor exists the whole chain from it dies,
   *      otherwise the stop degrades to the single pid with a declaration)
   *   3. port-release confirmation (ports reverse-looked-up from the TARGET
   *      pid, never from the caller's port view — F-3)
   *   4. non-zero exit on refusal/failure is the caller's mapping (StopCommand)
   */
  def stopHardened(opts: StopOptions, deps: StopDeps = StopDeps()): IO[StopOutcome] =
    resolveGatewayPort(deps).flatMap { portOpt =>
      IO
        .blocking {
          val recorded = readPid()
          val recordedAlive = recorded.exists(deps.isRunning)
          // 清账闸（2026-12-02 批）：只在「有账 + isRunning 假阴性」时才花一次
          // OS 进程表探测；活账快路径与空账保持零额外探测。
          val recordedExists =
            if recordedAlive || recorded.isEmpty then PidExistence.Accessible
            else deps.pidExists(recorded.get)
          // 端口反查只在台账缺失/过期时才跑（活的在途账保持零探测快路径）；
          // 排除调用方自身 pid（stop CLI 自己从不监听网关口，防御性过滤）。
          val listener =
            if recordedAlive then None
            else
              portOpt.flatMap { p =>
                deps.pidListeningOn(p).filter(_ != java.lang.ProcessHandle.current().pid())
              }
          val listenerCmd = listener.flatMap(deps.readCmd)
          // 显式期望类型：Right(pid)/Left(...) 各臂的 lub 会被 Scala 3 退化成
          // Either[Any, Any]（Right[Nothing, Long] ⊔ Left[StopOutcome, Nothing]），
          // 下游 `case Right(pid)` 的 pid 就成 Any——ascription 是单一修复点。
          val verdict: Either[StopOutcome, Long] = ledgerVerdict(
            recorded = recorded,
            recordedAlive = recordedAlive,
            port = portOpt,
            listener = listener,
            listenerCmd = listenerCmd,
            dataRoot = PathUtil.dataRoot.toString,
            recordedExists = recordedExists
          ) match
            case LedgerVerdict.Ours(pid) => Right(pid)
            case LedgerVerdict.CleanableStale(_) =>
              // Stale pid file — idempotent cleanup, still "not running" success.
              // （清账闸批：能到这里 = OS 进程表确认 pid 已不在场，清的是真死账。）
              removePid()
              // 手动停不拉起（宿主保护第一期② · 方案稿 §3.2 缺口三）：stop 成功路径
              // 落守护暂停旗标（TTL 2h 过期自动恢复巡检）——「没在跑还喊停」同样是
              // 停机意图，守护不得把实例拉起来。
              GuardPlan.touchPauseFlag(PathUtil.dataRoot)
              Left(StopOutcome.NotRunning)
            case LedgerVerdict.LedgerPidInaccessible(pid) =>
              // 12-01 00:35 / 12-02 01:20 事故的修面：打不开 ≠ 死。零信号、零清账，
              // 如实改口「实例以更高权限运行，请从提权终端停」。
              Left(
                StopOutcome.Refused(
                  s"recorded pid $pid still exists in the OS process table but cannot be inspected from this " +
                    "token (access denied - the instance likely runs ELEVATED). Nothing signaled, pid ledger " +
                    "untouched; stop it from an elevated terminal, or verify the pid is gone before cleanup."
                )
              )
            case LedgerVerdict.StaleButPortServed(pid, p) =>
              Left(
                StopOutcome.Failed(
                  s"recorded pid $pid is dead but port $p is still served by another process — pid ledger " +
                    s"cleanup refused; identify the listener first (netstat -ano | findstr :$p), then re-run"
                )
              )
            case LedgerVerdict.NoListener =>
              // 登记缺失 + 端口无人监听 = 真「没在跑」（幂等成功面，语义不变）。
              // 手动停不拉起：同 CleanableStale —— 落守护暂停旗标。
              GuardPlan.touchPauseFlag(PathUtil.dataRoot)
              Left(StopOutcome.NotRunning)
            case LedgerVerdict.ForeignListener(p, lpid, cmd) =>
              // ForeignListener 恒带可读命令行（不可证的外人走 UnverifiedListener）
              val detail = s"command: ${StaleProcessGuard.truncate(cmd)}"
              Left(
                StopOutcome.Refused(
                  s"the pid ledger (<root>/.pid) is missing but port $p is served by pid $lpid which is NOT a " +
                    s"verified ${nebflow.shared.Branding.productName} instance ($detail) — refusing, no signal"
                )
              )
            case LedgerVerdict.UnverifiedListener(p, lpid, why) =>
              Left(
                StopOutcome.Refused(
                  s"the pid ledger is missing and port $p is served by pid $lpid that cannot be verified as " +
                    s"this instance ($why) — refusing, no signal; restore the ledger or stop it from its own face"
                )
              )
          verdict
        }
        .flatMap {
          case Left(early) => IO.pure(early)
          case Right(pid) =>
            hostedSelfRefusal(List(pid), deps.hostedAncestors()) match
              case Some(refusal) => IO.pure(StopOutcome.Refused(refusal))
              case None =>
                deps.readCmd(pid) match
                  case Some(cmd) if StaleProcessGuard.isNebflowCommandLine(cmd) =>
                    homeGate(pid, Some(cmd), deps) match
                      case Some(refusal) => IO.pure(StopOutcome.Refused(refusal))
                      case None => IO.blocking(stopVerified(pid, cmd, opts, deps))
                  case Some(cmd) =>
                    IO.pure(StopOutcome.Refused(refusalLine(pid, Some(cmd))))
                  case None =>
                    // Command line unreadable on every leg (Windows foreign-pid
                    // shape, or a hardened sandbox) — degraded identity chain.
                    homeGate(pid, None, deps) match
                      case Some(refusal) => IO.pure(StopOutcome.Refused(refusal))
                      case None => degradedOutcome(pid, opts, deps)
        }
    }

  /**
   * 台账×端口反查的六态裁决（pid-file 盲停批 2026-12-01 · #3606 阶段二）。
   * 纯类型：六个分支一一对应 spec 的六条测试，也是「两种『没找到实例』」
   * 分开口径的单一来源——CleanableStale（登记过期、端口没人接盘）与
   * NoListener（登记缺失且端口无人监听）都是幂等 NotRunning，其余三态
   * （StaleButPortServed / ForeignListener / UnverifiedListener）一律零信号。
   */
  private[cli] sealed trait LedgerVerdict

  private[cli] object LedgerVerdict:
    /** 台账活账，或端口反查命中且归属可证 ⇒ 走既有温和停止链。 */
    final case class Ours(pid: Long) extends LedgerVerdict

    /** 登记过期、端口无人接盘 ⇒ 清账 + NotRunning（幂等，语义不变）。 */
    final case class CleanableStale(pid: Long) extends LedgerVerdict

    /**
     * 台账 pid 仍在 OS 进程表里但打不开（清账闸批 2026-12-02）⇒ 零信号、零清账、
     * 如实报「实例以更高权限运行」。12-01 00:35 / 12-02 01:20 事故的直接修面：
     * 受限令牌 CLI 对提权引擎 `isAlive` 假阴性 → 旧面把活账当过期删掉 → 之后
     * 只能拒停。凡 CleanableStale 之前都要过这道闸。
     */
    final case class LedgerPidInaccessible(pid: Long) extends LedgerVerdict

    /** 登记过期但端口仍被占 ⇒ 拒绝清账（防 isRunning 假阴性误删活账）。 */
    final case class StaleButPortServed(pid: Long, port: Int) extends LedgerVerdict

    /** 登记缺失 + 端口无人监听 = 真「没在跑」。 */
    case object NoListener extends LedgerVerdict

    /** 无账 + 端口被可读命令行的外人占着 ⇒ fail-closed 拒绝。 */
    final case class ForeignListener(port: Int, pid: Long, cmd: String) extends LedgerVerdict

    /** 无账 + 端口被占但归属无法证明（命令行读不到）⇒ fail-closed 拒绝。 */
    final case class UnverifiedListener(port: Int, pid: Long, why: String) extends LedgerVerdict

  /**
   * 六态分类的纯函数（零 IO，spec 直测）：输入全部来自 stopHardened 的注入面。
   * 判序：活账快路径 → 清账闸（recordedExists=Inaccessible ⇒ 第七态拒绝，绝不
   * 进清账分支）→ 端口证据（可证归属 ⇒ 兜底温和链；不可证 ⇒ 有账拒清、
   * 无账拒停）→ 端口空 ⇒ 有账清账、无账如实 NotRunning。listener 有值时
   * port 必有值（stopHardened 的反查只在 portOpt.flatMap 里发生）。
   * `recordedExists` 缺省 Accessible = 旧六态语义（既有 spec 断言零改动）；
   * 生产路径由 stopHardened 用 [[StopDeps.pidExists]] 真值注入。
   */
  private[cli] def ledgerVerdict(
    recorded: Option[Long],
    recordedAlive: Boolean,
    port: Option[Int],
    listener: Option[Long],
    listenerCmd: Option[String],
    dataRoot: String,
    recordedExists: PidExistence = PidExistence.Accessible
  ): LedgerVerdict =
    if recordedAlive then LedgerVerdict.Ours(recorded.get)
    else
      port match
        case None =>
          // 反查只在 stopHardened 的 portOpt.flatMap 里发生 ⇒ port=None 时
          // listener 必为 None；分穷尽式仍显式处理（构造不变式不进类型）。
          recorded match
            case Some(pid) =>
              if recordedExists == PidExistence.Inaccessible then LedgerVerdict.LedgerPidInaccessible(pid)
              else LedgerVerdict.CleanableStale(pid)
            case None => LedgerVerdict.NoListener
        case Some(p) =>
          listener match
            case Some(lpid) =>
              listenerCmd match
                case Some(cmd) if listenerVerifiedOurs(cmd, port, dataRoot) =>
                  LedgerVerdict.Ours(lpid)
                case Some(cmd) =>
                  recorded match
                    case Some(pid) => LedgerVerdict.StaleButPortServed(pid, p)
                    case None => LedgerVerdict.ForeignListener(p, lpid, cmd)
                case None =>
                  recorded match
                    case Some(pid) => LedgerVerdict.StaleButPortServed(pid, p)
                    case None =>
                      LedgerVerdict.UnverifiedListener(
                        p,
                        lpid,
                        "command line unreadable (Windows foreign-pid shape or hardened sandbox)"
                      )
            case None =>
              recorded match
                case Some(pid) =>
                  if recordedExists == PidExistence.Inaccessible then LedgerVerdict.LedgerPidInaccessible(pid)
                  else LedgerVerdict.CleanableStale(pid)
                case None => LedgerVerdict.NoListener

  /**
   * 端口反查命中者的归属谓词：命令行含 nebflow.Main 且带与端口对应的
   * `--port`（两种拼写）或出现本根路径。这只回答「值不值得走进温和停止链」
   * ——精确 home 归属仍由链上的 homeGate 负责。fail-closed：无端口上下文时
   * 只剩根路径腿；命令行读不到在 ledgerVerdict 里直接落 Unverified。
   */
  private[cli] def listenerVerifiedOurs(cmd: String, port: Option[Int], dataRoot: String): Boolean =
    val portMatches = port match
      case Some(p) => cmd.contains(s"--port $p") || cmd.contains(s"--port=$p")
      case None => false
    cmd.contains("nebflow.Main") && (portMatches || cmd.contains(dataRoot))

  /**
   * home 归属门（隔离实例误伤批 2026-11-04 §1）：目标 pid 的有效 home 必须先证明是
   * 本次调用的 home R，否则**拒绝且零信号**——这正是今日事故的形状（隔离 canary 把
   * 生产实例当成自家实例停掉）。判据单一来源 [[InstanceScope.homeRefusal]]；
   * home 不一致 / 无法判定都落到 Refused（fail-closed，`--force` 也不绕过：
   * 它不是「所有权」问题，是「这不是你的实例」）。
   */
  private def homeGate(pid: Long, cmd: Option[String], deps: StopDeps): Option[String] =
    InstanceScope.homeRefusal(deps.homeProof(pid, cmd), PathUtil.dataRoot.toString, failClosedWhenUnknown = true)

  /** The piece-1 refusal line — single spelling, reused by both branches. */
  private def refusalLine(pid: Long, cmd: Option[String]): String =
    val detail = cmd match
      case Some(c) => s"command: ${StaleProcessGuard.truncate(c)}"
      case None => "command line unreadable"
    s"pid $pid is not a verified ${nebflow.shared.Branding.productName} process ($detail) — refusing, no signal sent"

  // ── degraded identity chain (新设备首用批 2026-10-22) ─────────────────────

  /** Start time of `pid` in epoch ms (Windows-readable even when the command line is not). */
  def processStartInstantMs(pid: Long): Option[Long] =
    try
      import scala.jdk.OptionConverters.*
      ProcessHandle
        .of(pid)
        .toScala
        .flatMap(_.info.startInstant.toScala)
        .map(i => i.toEpochMilli)
    catch case _: Exception => None

  sealed trait DegradedIdentity

  /** A PASSING layer — carries the name surfaced in the stop declaration line. */
  sealed trait DegradedPass extends DegradedIdentity:
    def layer: String

  object DegradedIdentity:

    /** layer names surface in the stop declaration line. */
    val LayerMetaTime = "pid-meta + start-time match"
    val LayerPortSameSource = "port listener (same source as pid)"

    /** Layer A passed: launcher-written meta names this pid and its start time matches. */
    final case class MetaTime(layer: String = LayerMetaTime) extends DegradedPass

    /** Layer B passed: the pid listens on the CLI's own resolved gateway port, off the protected set. */
    final case class PortSameSource(layer: String = LayerPortSameSource) extends DegradedPass

    /** Every layer failed — stop stays refused (this is the safety floor). */
    final case class Refused(reason: String) extends DegradedIdentity

  end DegradedIdentity

  /**
   * Degraded identity chain for a pid whose command line is UNREADABLE.
   * Pure — every input is probed by the caller (spec-injectable).
   *
   * Layer A (meta + start time): `.pid.meta` was written BY our boot
   * machinery for exactly this pid, and the live process's start instant
   * matches the meta's `startedAt` (written seconds after spawn). A reused
   * pid has a start instant days/weeks after `startedAt` — rejected.
   * `startedBy` must be launcher / restart-script: instances our own
   * machinery spawned (never a dev host). A `sbt`/unknown owner NEVER
   * passes — the dev-host gate cannot read markers, so only spawn shapes
   * that cannot be dev hosts may proceed. With layer A the dev-host gate is
   * analytically satisfied (launcher children never carry dev-host markers),
   * so a default-port (Defaults.brandDefaultPort = 6138 (stand 构建), 端口对调批 2026-10-25)
   * instance is stoppable — the exact author case.
   *
   * Layer B (port same source): the pid listens on the gateway port the CLI
   * itself resolves (--port > GATEWAY_PORT > config "port" > Defaults.brandDefaultPort) — the port
   * and the pid
   * come from our own state, high confidence it is our instance. Refused
   * when the pid holds a PROTECTED port (8080/8097): there the dev-host
   * gate cannot be evaluated (no readable markers), and 8080 is precisely
   * where a dev fork may sit — those must go through the readable-cmdline
   * face or --tree.
   */
  private[cli] def degradedIdentity(
    pid: Long,
    meta: Option[PidMeta.Meta],
    startInstantMs: Option[Long],
    listeningPorts: List[Int],
    gatewayPort: Int,
    protectedPorts: List[Int] = ProtectedPorts
  ): DegradedIdentity =
    // ── layer A ─────────────────────────────────────────────────────────
    val metaOk = meta.exists { m =>
      val ownerOk =
        m.startedBy == PidMeta.StartedByLauncher || m.startedBy == PidMeta.StartedByRestartScript
      val pidOk = m.pid.contains(pid)
      val timeOk = (m.startedAt, startInstantMs) match
        case (Some(iso), Some(actualMs)) =>
          val tolerance = DegradedToleranceMs
          scala.util.Try(java.time.Instant.parse(iso)).toOption match
            case Some(writtenAt) => math.abs(actualMs - writtenAt.toEpochMilli) <= tolerance
            case None => false
        case _ => false
      ownerOk && pidOk && timeOk
    }
    if metaOk then DegradedIdentity.MetaTime()
    else
      // ── layer B ───────────────────────────────────────────────────────
      val holdsProtected = listeningPorts.exists(protectedPorts.contains)
      val portOk = listeningPorts.contains(gatewayPort) && !holdsProtected
      if portOk then DegradedIdentity.PortSameSource()
      else
        val why =
          if holdsProtected then
            s"no pid-meta/start-time identity and the process listens on a protected port " +
              s"(${listeningPorts.intersect(protectedPorts).sorted.mkString("/")}) where the " +
              "dev-host gate cannot be evaluated without a readable command line"
          else
            val metaState = meta match
              case None => "no .pid.meta"
              case Some(m) =>
                s".pid.meta startedBy=${m.startedBy}${
                    if m.pid.contains(pid) then "" else s" names pid ${m.pid.getOrElse("-")}"
                  }" +
                  s"${if m.startedAt.isEmpty then " without startedAt" else ""}"
            s"no pid-meta/start-time identity ($metaState) and the pid does not listen on the " +
              s"gateway port $gatewayPort (listening: ${
                  if listeningPorts.isEmpty then "none" else listeningPorts.sorted.mkString(",")
                })"
        DegradedIdentity.Refused(why)
      end if
    end if
  end degradedIdentity

  /** Start-time match tolerance: the meta is written seconds after spawn; 10 min absorbs slow boots. */
  private[cli] val DegradedToleranceMs: Long = 600_000L

  /**
   * The degraded face of piece 1: resolve the gateway port (same source as
   * every gateway-facing command), run [[degradedIdentity]], and on a pass
   * enter [[stopVerified]] with a declaration naming the layer. On a fail
   * the refusal carries the piece-1 line plus the chain's failure detail.
   */
  private def degradedOutcome(pid: Long, opts: StopOptions, deps: StopDeps): IO[StopOutcome] =
    resolveGatewayPort(deps).flatMap {
      case None =>
        // 隔离实例误伤批 2026-11-04 §2：本根的端口**无法确定**时绝不假装知道——
        // 旧面在这里回落品牌缺省口（6138/6140），隔离实例于是把生产实例的端口
        // 当成「自己的端口」取证（假的 same-source 证明）。fail-closed。
        IO.pure(
          StopOutcome.Refused(
            refusalLine(pid, None) +
              s" (degraded checks: cannot resolve the gateway port of this instance's home " +
              s"${PathUtil.dataRoot} — an isolated root must declare its port; the brand default " +
              "port is never assumed)"
          )
        )
      case Some(port) =>
        IO.blocking {
          val verdict = degradedIdentity(
            pid,
            deps.metaRead(),
            deps.startInstantMs(pid),
            deps.listeningPortsOf(pid),
            port
          )
          verdict match
            case refused: DegradedIdentity.Refused =>
              StopOutcome.Refused(refusalLine(pid, None) + s" (degraded checks: ${refused.reason})")
            case passed: DegradedPass =>
              // Synthetic marker-free command line: the dev-host gate inside
              // stopVerified must NOT pattern-match a fake string. It is safe
              // by construction here — MetaTime only passes for
              // launcher/restart-script children (never dev hosts) and
              // PortSameSource never passes on a protected port.
              stopVerified(pid, s"(identity via degraded chain: ${passed.layer})", opts, deps, Some(passed.layer))
        }
    }

  /**
   * Gateway port resolution — the SAME source the CLI's gateway-facing
   * commands use, now through the single caliber [[InstanceScope.decide]]:
   * `--port` > (default root only) `GATEWAY_PORT` > config `port` key >
   * (default root only) brand default port. **None** = the port of this
   * invocation's home cannot be determined (isolated root without a
   * declared port) — never silently the brand default (隔离实例误伤批
   * 2026-11-04 §2; the pre-batch code fell back to it, which is exactly how
   * an isolated caller got a fake "same source" identity proof on 6138).
   * Specs inject `gatewayPortOverride`; the live face resolves lazily.
   */
  private def resolveGatewayPort(deps: StopDeps): IO[Option[Int]] =
    deps.gatewayPortOverride match
      case Some(p) => IO.pure(Some(p))
      case None =>
        IO.blocking {
          val caller = InstanceScope.liveCaller
          InstanceScope.decide(
            InstanceScope.PortInputs(
              cliPort = GatewayClient.portOverrideSnapshot,
              envPortName = s"${nebflow.shared.Branding.envPrefix}_GATEWAY_PORT",
              envPort = nebflow.shared.Branding.env("GATEWAY_PORT"),
              configPort = nebflow.gateway.GatewayConfig.configFilePort(),
              sourceName = nebflow.shared.Branding.configFileName,
              brandDefaultPort = nebflow.shared.Defaults.brandDefaultPort,
              root = caller.root,
              overridden = caller.overridden
            )
          ) match
            case InstanceScope.PortVerdict.Resolved(p, _, _) => Some(p)
            case InstanceScope.PortVerdict.Refused(_) => None
        }

  private def stopVerified(
    pid: Long,
    cmd: String,
    opts: StopOptions,
    deps: StopDeps,
    degradedVia: Option[String] = None
  ): StopOutcome =
    // Hard gate: a dev-host-marked process listening on 8080/8097 is never
    // stoppable through this face — --force does not bypass it. The ports
    // come from the target pid's own listeners (F-3), never the caller's view.
    val ports = deps.listeningPortsOf(pid)
    val hardGate =
      ports.exists(ProtectedPorts.contains) && DevHostMarkers.exists(cmd.contains)
    if hardGate then
      StopOutcome.Refused(
        s"pid $pid listens on ${ports.intersect(ProtectedPorts).sorted.mkString("/")} with a dev-host " +
          s"command line (${StaleProcessGuard.truncate(cmd)}) — refusing; this gate is not bypassable " +
          "with --force (dev host instances are managed by their own session)"
      )
    else
      // Ownership gate (piece 2): only launcher-started instances are managed
      // by default; --force skips this gate only, --tree also unlocks it and
      // extends the kill set. Piece 1 and the hard gate are never bypassed.
      // Fallback (2026-12-10 Mac apply-restart fix A): if .pid.meta is missing
      // or unknown (e.g. legacy 2026.12.02-beta.2 or broken ownership sidecar),
      // a verified nebflow --daemon-child process that has ALREADY passed
      // homeGate (same dataRoot) and hardGate (not 8080/8097 dev-host) is
      // provably launcher-spawned — admit it instead of permanently wedging
      // `stand stop` / `apply-restart`. Explicit sbt / restart-script owners
      // and non-daemon unknown processes still require --tree or --force.
      val startedBy = PidMeta.read().map(_.startedBy).getOrElse(PidMeta.StartedByUnknown)
      val isVerifiedSameHomeDaemonChild =
        startedBy == PidMeta.StartedByUnknown &&
          cmd.contains("--daemon-child") &&
          StaleProcessGuard.isNebflowCommandLine(cmd)
      if startedBy != PidMeta.StartedByLauncher && !isVerifiedSameHomeDaemonChild && !opts.force && !opts.tree then
        val hint = startedBy match
          case PidMeta.StartedBySbt =>
            "instance was started by an sbt session — stop it there, or rerun with --tree (kills the sbt chain) or --force"
          case PidMeta.StartedByRestartScript =>
            "instance was started by nebflow-restart.sh — use that script to manage it, or rerun with --tree/--force"
          case _ =>
            "instance ownership is unknown — rerun with --tree or --force if you really own this process"
        StopOutcome.Refused(s"refusing to stop pid $pid: $hint")
      else
        val targetsEither =
          if opts.tree then treeTargets(pid, deps)
          else Right((List(pid), None))
        val checkedTargets =
          targetsEither.left
            .map(refusal => s"refusing tree stop of pid $pid: $refusal")
            .flatMap { case (targets, declaration) =>
              hostedSelfRefusal(targets, deps.hostedAncestors()).toLeft((targets, declaration))
            }
        checkedTargets match
          case Left(refusal) =>
            StopOutcome.Refused(refusal)
          case Right((targets, declaration)) =>
            // Restart/update safety: never escalate a graceful stop to SIGKILL.
            // A draining child may be doing user work; preserve the running service
            // and fail closed if it does not exit within the grace window.
            deps.writeShutdownMarker(opts.cause)
            targets.foreach(deps.destroy)
            val gracefulDied = waitUntil(deps, pid, deps.graceTimeoutMs)
            if !gracefulDied then StopOutcome.Failed(s"process $pid did not exit after graceful stop; left running")
            else
              // Piece 3: port-release confirmation from the TARGET pid's own
              // listener set. Empty after death (or lsof unavailable) = released /
              // fail-open — a broken probe never blocks a stop.
              val remaining = deps.listeningPortsOf(pid)
              val busy =
                if remaining.nonEmpty then
                  val deadline = System.currentTimeMillis() + deps.drainTimeoutMs
                  var active = remaining.filter(deps.listenerAlive)
                  while active.nonEmpty && System.currentTimeMillis() < deadline do
                    if deps.pollMs > 0 then Thread.sleep(deps.pollMs)
                    active = remaining.filter(deps.listenerAlive)
                  active
                else remaining
              if busy.nonEmpty then StopOutcome.Failed(s"ports still served after stop: ${busy.mkString(", ")}")
              else
                // Post-stop sweep (cli-lifecycle round2): the pid file names ONE process;
                // a same-home stand jar that is still alive keeps its jar locked and is
                // a residue, not a successful stop. Residue ⇒ Failed with the PIDs listed.
                val residue = waitSweep(deps)
                if residue.nonEmpty then
                  StopOutcome.Failed(
                    s"stopped pid $pid, but same-home ${nebflow.shared.Branding.productName} process(es) still running: " +
                      s"pids ${residue.mkString(", ")} (their jars stay locked; stop them and re-run)"
                  )
                else
                  removePid()
                  // 手动停不拉起（宿主保护第一期②）：停止成功即落守护暂停旗标——
                  // 守护在发现窗内不再把实例拉起；下次 `stand start` 成功路径清除。
                  GuardPlan.touchPauseFlag(PathUtil.dataRoot)
                  val base = declaration.getOrElse(s"${nebflow.shared.Branding.productName} stopped (pid $pid)")
                  StopOutcome.Stopped(degradedVia.fold(base)(via => s"$base — identity via degraded chain: $via"))
        end match

  end stopVerified

  /** Residue pids after the stop, polled up to `sweepWaitMs`; the CLI's own pid is never residue. */
  private def waitSweep(deps: StopDeps): List[Long] =
    val self = ProcessHandle.current().pid()
    val deadline = System.currentTimeMillis() + deps.sweepWaitMs
    var res = deps.homeSweep().filterNot(_ == self)
    while res.nonEmpty && System.currentTimeMillis() < deadline do
      if deps.pollMs > 0 then Thread.sleep(deps.pollMs)
      res = deps.homeSweep().filterNot(_ == self)
    res

  private def waitUntil(deps: StopDeps, pid: Long, timeoutMs: Long): Boolean =
    val deadline = System.currentTimeMillis() + timeoutMs
    var alive = deps.isRunning(pid)
    while alive && System.currentTimeMillis() < deadline do
      if deps.pollMs > 0 then Thread.sleep(deps.pollMs)
      alive = deps.isRunning(pid)
    !alive

  /** Parent chain of `pid`, pid-first, at most `maxDepth` hops, stopping before pid ≤ 1. */
  private def parentChain(pid: Long, maxDepth: Int = 16): List[Long] =
    val chain = ListBuffer.empty[Long]
    chain += pid
    var cur = ProcessHandle.of(pid).flatMap[ProcessHandle](_.parent).orElse(null)
    var depth = 0
    while cur != null && depth < maxDepth && cur.pid > 1 do
      chain += cur.pid
      cur = cur.parent.orElse(null)
      depth += 1
    chain.toList

  /**
   * Pure: the first member of `chain` (pid-first, upward) whose command line
   * carries an sbt marker — the root of a managed sbt tree.
   */
  private[cli] def sbtRootFromChain(
    chain: List[Long],
    readCmd: Long => Option[String]
  ): Option[Long] =
    // nearest sbt ancestor = closest to the target, i.e. first found walking up
    chain.find(pid => readCmd(pid).exists(isSbtCommandLine))

  /**
   * Pure: kill set for `--tree`. With `sbtRoot` inside the chain: the chain
   * from root down to pid plus every member's descendants — each verified
   * (stand or sbt marker) first; one unverifiable member refuses the whole
   * tree. With no sbt root: the single pid (degraded mode, R2-7) — `--tree`
   * on a daemon tree / orphan means "unlock + kill exactly the target".
   * Result ordered top-down (root side first).
   */
  private[cli] def treeKillSet(
    chain: List[Long],
    sbtRoot: Option[Long],
    descendantsOf: Long => List[Long],
    readCmd: Long => Option[String]
  ): Either[String, List[Long]] =
    sbtRoot match
      case Some(root) if chain.contains(root) =>
        val subchain = chain.take(chain.indexOf(root) + 1) // pid..root inclusive
        val members = (subchain ++ subchain.flatMap(descendantsOf)).distinct
        members
          .map { m =>
            readCmd(m) match
              case Some(c) if StaleProcessGuard.isNebflowCommandLine(c) || isSbtCommandLine(c) =>
                Right(m)
              case Some(c) =>
                Left(
                  s"member $m is not a verified ${nebflow.shared.Branding.productName}/sbt process: ${StaleProcessGuard.truncate(c)}"
                )
              case None =>
                Left(s"member $m command line unreadable — refusing the whole tree")
          }
          .collectFirst { case Left(e) => e }
          .toLeft(members.reverse) // top-down: root first, target last
      case _ =>
        Right(List(chain.head))

  private def treeTargets(pid: Long, deps: StopDeps): Either[String, (List[Long], Option[String])] =
    val chain = parentChain(pid)
    val root = sbtRootFromChain(chain, deps.readCmd)
    treeKillSet(chain, root, descendantsOfReal, deps.readCmd).map { targets =>
      if root.isDefined then (targets, Some(s"stopping sbt-managed tree: ${targets.mkString(", ")}"))
      else (targets, Some("no sbt ancestor in process chain; stopping single process"))
    }

  private def descendantsOfReal(pid: Long): List[Long] =
    try
      import scala.jdk.OptionConverters.*
      import scala.jdk.CollectionConverters.*
      ProcessHandle
        .of(pid)
        .toScala
        .map(_.descendants().iterator().asScala.map(_.pid).toList)
        .getOrElse(Nil)
    catch case _: Exception => Nil

end ProcessManager
