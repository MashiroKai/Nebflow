package nebflow.gateway

import nebflow.shared.Branding

import scala.collection.mutable.ListBuffer

/**
 * P0 2026-09-06 (09:07 host-kill incident) — identity check BEFORE any kill.
 *
 * Incident: a node script exec'd `java nebflow.gateway.GatewayMain --port 8097`;
 * GatewayMain never parsed argv, the port fell back to the default 8080, and
 * ensureSingleInstance then destroyed EVERY listener on 8080 — including the
 * user's live host instance — without ever checking who it was killing.
 *
 * This guard is the kill-side policy: a process found listening on the
 * gateway port may be destroyed ONLY when its command line verifiably marks
 * it as a Stand gateway (a stale instance left over from a restart).
 * Anything else — python/node http servers, dev tools, ANY unidentifiable
 * process — is foreign: refuse startup loudly, kill nothing.
 *
 * Restart-flow compatibility (must keep working — every launch shape that
 * legitimately owns the port carries a marker):
 *   java -cp … nebflow.Main start                      → "nebflow.Main"
 *   java … nebflow.gateway.GatewayMain (sbt run / dev) → "GatewayMain"
 *   java -jar …/stand-assembly-<v>.jar start           → "stand-assembly"
 *   java -jar ~/.local/bin/stand.jar start             → "stand.jar"
 *   /Applications/stand.app/Contents/MacOS/stand       → "stand.app/Contents/MacOS"
 * plus the pre-rename legacy spellings (nebflow-assembly / nebflow.jar /
 * Nebflow.app) — old-brand installs still legitimately own the port.
 * so `stop && start`, RestartHelper self-restart (`exec java -jar … start`)
 * and launchd/desktop auto-start still get their stale instance cleared.
 *
 * 重启窗热修批 2026-10-18：brand-derived 标记（assembly/jar/app 名）自
 * [[nebflow.shared.Branding]] 派生，不再裸拼；legacy 字面 = 兼容层，与
 * release/install.sh 的 archive_legacy_jars 双拼 glob 同判据。
 */
object StaleProcessGuard:

  /**
   * Command-line fragments that identify a Stand gateway process. A bare
   * "Main" would match foreign processes (`node main.js`, `SomeMain.py`) and
   * reintroduce the kill-anything hole — only full tokens qualify.
   */
  val NebflowMarkers: List[String] = List(
    "nebflow.Main", // classpath launches + jpackage exec form (package tree is NOT parameterized, D3)
    "GatewayMain", // nebflow.gateway.GatewayMain (sbt run / dev forks)
    s"${Branding.lowerName}-assembly", // java -jar …/stand-assembly-<version>.jar (current artifact)
    "nebflow-assembly", // legacy artifact spelling (pre-rename installs)
    s"${Branding.lowerName}.jar", // ~/.local/bin/stand.jar install form (Makefile install, current)
    "nebflow.jar", // legacy Makefile install spelling
    s"${Branding.productName}.app/Contents/MacOS", // macOS desktop launcher binary (jpackage --name = productName)
    "Nebflow.app/Contents/MacOS" // legacy macOS app-bundle spelling
  )

  def isNebflowCommandLine(cmdline: String): Boolean =
    NebflowMarkers.exists(cmdline.contains)

  /** Max length of an occupant command line in error output. */
  val CmdlineDetailLimit: Int = 200

  /**
   * **异品牌实例的路径根标记**（双实例并存批 2026-10-30）。
   *
   * 同机并存两个命令品牌：`stand`（数据根 `~/.stand`，jar 位 `~/.stand/bin`）与
   * legacy `nebflow`（数据根 `~/.nebflow`，jar 位 `~/.nebflow/bin`）。两者跑同一引擎、
   * 命令行都带 `*-assembly-*.jar` 标记 ⇒ [[NebflowMarkers]] 会把 legacy 实例判成
   * 「可安全 kill 的陈旧本家进程」。这在双实例世界里是**跨实例误杀**：stand 引擎若在
   * legacy 实例的口上走到本闸，就会 destroyForcibly 掉别人的实例。
   *
   * 判据只看**路径归属**（cmdline 里的品牌根目录），不看品牌词：命中一个「不是本实例
   * 数据根的已知品牌根」即判为异实例 ⇒ 拒启、零信号（同 foreign 语义）。
   * `ownDataRoot` 缺省（None）时本判据整体关闭 —— 纯分类 spec / 既有调用零行为变化。
   */
  val KnownBrandRoots: List[String] = List(".stand", ".nebflow")

  def otherInstanceRoot(cmdline: String, ownDataRoot: String): Option[String] =
    val own = ownDataRoot.replace('\\', '/')
    val cmd = cmdline.replace('\\', '/')
    KnownBrandRoots.find { root =>
      cmd.contains(s"/$root/") && !own.contains(s"/$root")
    }

  def truncate(s: String, limit: Int = CmdlineDetailLimit): String =
    if s.length <= limit then s else s.substring(0, limit) + "…(truncated)"

  /** A process on the gateway port that is NOT ours: refuse startup, never kill. */
  final case class ForeignOccupant(pid: Long, cmdline: String):
    def detail: String = s"pid $pid, command: ${truncate(cmdline)}"

  /**
   * Full command line of a pid. Legs in order:
   *   1. JDK ProcessHandle (sysctl on macOS / procfs on Linux — no binary
   *      exec, so it still works inside exec-restricted sandboxes that deny
   *      spawning `ps`); on Windows this leg is EMPTY for every process the
   *      current JVM did not spawn (measured: Temurin 21, foreign java pids
   *      — `commandLine: Optional.empty` while `command` reads) — which is
   *      exactly the `stand start` daemon child a later `stand stop` JVM
   *      must verify;
   *   2. Windows fallback: PowerShell CIM (`Get-CimInstance Win32_Process`),
   *      which reads the real command line of same-visibility processes;
   *   3. POSIX fallback: `ps -p`.
   * None when no leg can read it — an unreadable process is never killed and
   * never blocks startup on its own (the stop face's degraded identity chain
   * takes over for the stop decision).
   */
  def readCommandLine(pid: Long): Option[String] =
    viaProcessHandle(pid).orElse(viaPowershellCim(pid)).orElse(viaPs(pid))

  /** Windows-only CIM leg; no-op (None) elsewhere. */
  private def viaPowershellCim(pid: Long): Option[String] =
    WindowsProcs.commandLineViaCim(pid)

  /** Batch command lines of java/stand/nebflow processes on Windows (empty elsewhere). */
  def javaProcessCommandLines(): Map[Long, String] =
    WindowsProcs.javaProcessCommandLinesViaCim()

  private def viaProcessHandle(pid: Long): Option[String] =
    try
      import scala.jdk.OptionConverters.*
      ProcessHandle
        .of(pid)
        .toScala
        .flatMap(_.info.commandLine.toScala)
        .map(_.trim)
        .filter(_.nonEmpty)
    catch case _: Exception => None

  private def viaPs(pid: Long): Option[String] =
    try
      val pb = new ProcessBuilder("ps", "-p", pid.toString, "-o", "command=")
      // stderr DISCARD — ps diagnostics ("no such process") must never be
      // mistaken for a command line and classify a corpse as foreign.
      pb.redirectError(ProcessBuilder.Redirect.DISCARD)
      val p = pb.start()
      val out = new String(p.getInputStream.readAllBytes(), "UTF-8").trim
      p.waitFor()
      if out.isEmpty then None else Some(out)
    catch case _: Exception => None

  /**
   * Pids LISTENING on the port. POSIX: lsof. Windows: `netstat -ano -p tcp`
   * rows parsed by [[WindowsProcs.parseNetstatListenerPids]] (lsof is absent
   * there; the state column is always English). Empty on any failure — the
   * caller then boots and lets the bind surface a real error instead of
   * guessing.
   */
  def portListenerPids(port: Int): List[Long] =
    if WindowsProcs.isWindows then WindowsProcs.listenerPidsOf(port)
    else
      try
        val pb = new ProcessBuilder("lsof", "-i", s":$port", "-t", "-sTCP:LISTEN")
        val p = pb.redirectErrorStream(true).start()
        val out = new String(p.getInputStream.readAllBytes(), "UTF-8").trim
        p.waitFor()
        out.split("\\s+").filter(_.matches("\\d+")).map(_.toLong).toList
      catch case _: Exception => List.empty

  /**
   * The kill-side verdict for the processes listening on the gateway port.
   *
   * Right(stale)  — verified Stand pids (self excluded): safe to destroy.
   * Left(foreign) — at least one listener is NOT Stand: refuse startup and
   *                 destroy NOTHING (not even verified stale pids — mixed
   *                 occupants mean the port is contested; booting into it
   *                 half-killed is worse than failing loudly).
   *
   * Pids whose command line cannot be read (died in the race window) are
   * skipped: a corpse holds no port, and unverifiable is not killable.
   */
  def classify(
    occupants: List[Long],
    currentPid: Long,
    readCmd: Long => Option[String] = readCommandLine
  ): Either[ForeignOccupant, List[Long]] =
    val stale = ListBuffer.empty[Long]
    var foreign: Option[ForeignOccupant] = None
    val it = occupants.filter(_ != currentPid).iterator
    while foreign.isEmpty && it.hasNext do
      val pid = it.next()
      readCmd(pid) match
        case Some(cmd) if isNebflowCommandLine(cmd) => stale += pid
        case Some(cmd) => foreign = Some(ForeignOccupant(pid, cmd))
        case None => () // vanished between lsof and ps — skip
    foreign.toLeft(stale.toList)
  end classify

end StaleProcessGuard
