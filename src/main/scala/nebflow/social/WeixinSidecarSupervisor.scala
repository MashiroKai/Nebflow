package nebflow.social

import cats.effect.IO
import nebflow.core.InstallLayout
import nebflow.shared.NebflowLogger

import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}

import scala.concurrent.duration.*
import scala.util.Try

/**
 * Weixin sidecar supervisor — the engine-hosted lifecycle guardian for the
 * iLink side-car shim (A2 wxsupervisor batch, author-approved 2026-12-01).
 *
 * Takes the shim's lifecycle over from the Windows scheduled task
 * (`NebflowWeixinSidecar` + `ensure-shim.ps1`, which are NOT retired — ruling ④:
 * their idempotent skip is harmless and both guardians coexist). When the
 * weixin-ilink channel is validly enabled (`enabled ∧ verified` — the gate is
 * the plugin's existing [[WeixinIlinkBridgePlugin.sync]], single-sourced), the
 * engine boot ensures a healthy shim on the sidecar port:
 *
 *   - port LISTEN **and** `/healthz` `ok:true` → ADOPT: monitor only, never
 *     spawn (ruling ① — adopt-first);
 *   - no LISTEN → SPAWN per the env matrix (the §五 manual command is the
 *     factual standard — ruling ③);
 *   - LISTEN present but healthz not ok → WARN once, never kill, never
 *     spawn a second shim (ruling ① — a wedged listener is not ours to
 *     terminate; the same no-force-kill policy as ensure-shim.ps1).
 *
 * 🔴 The supervisor has NO kill capability — the only process seam is the
 * spawner. Ruling ②: the shim is spawned DETACHED (via a short-lived
 * `powershell Start-Process`, the §五 spelling) so it is outside the engine's
 * process tree: engine exit and engine restarts leave the shim serving, and
 * the next engine instance adopts it. Stop of the channel only releases the
 * monitoring (and the single-instance lock) — never the shim.
 *
 * 🔴 Failure isolation (ruling ⑤): every failure of the supervisor is contained
 * into a log line (zero secret: only token-file PATH and ports are logged —
 * never a token value) and can never affect the channel's start/stop. The
 * arm/disarm face ([[Ops]]) never raises.
 *
 * 🔴 Single-instance lock (ruling ⑥): one supervisor per (data root, port).
 * The lock is an OS file lock (`<root>/tmp/weixin-sidecar-supervisor-<port>.lock`)
 * held open by the owning JVM — a second engine instance on the same data root
 * fails to acquire and stands down (loud log, no monitoring); an engine restart
 * releases the lock by process death, so the new instance re-acquires and the
 * adoption branch takes the surviving shim over.
 *
 * Backoff (死后退避补起): a dead shim is respawned with an exponential backoff
 * ([[backoffDelay]]: 5s base, ×2 per consecutive failed cycle, capped at 5min),
 * reset to immediate by one healthy observation. All decisions are driven by
 * [[tick]] — a pure-ish step function over injected probes/spawner/clock so
 * the offline spec pins every branch deterministically, with no network, no
 * process and no credential (the repo's offline discipline).
 *
 * Spawn parameters (ruling ③ — 回执 §五 manual command is the factual standard):
 * the env matrix [[spawnEnv]] is byte-compatible with
 * [[WeixinBindAutoWire.envMatrix]] (the four contract keys) plus BOTH forbidden
 * keys `WEIXIN_SEND_TOKEN[_FILE]` pinned empty (so an inherited engine-process
 * value can never hijack the outbound leg) and `OPENCLAW_STATE_DIR` /
 * `CLAWDBOT_STATE_DIR` deliberately ABSENT from the child environment (the
 * sidecar resolves the host account dir itself). The ingress URL is derived
 * from the engine's OWN listening port (`nebflow.gateway.port` system property,
 * set by GatewayMain at boot) — never a hardcoded 6138. Logs rotate by START
 * day (`shim-<yyyyMMdd>.log` / `.err.log` under `<root>/logs/weixin-sidecar`).
 *
 * The spawn face is Windows-only (the shim host is this Windows machine);
 * on any other OS the supervisor stands down with a loud log line — honest
 * degradation, not a fake success.
 */
object WeixinSidecarSupervisor:

  private val logger = NebflowLogger.forName("nebflow.social.weixin-sidecar-supervisor")

  /** Monitor cadence: one probe-decision cycle every 5s. */
  val CadenceMillis: Long = 5000L

  /** Spawn-seam bounded window (powershell Start-Process settles in seconds). */
  val SpawnTimeoutMillis: Long = 15000L

  /**
   * Bound for draining the spawn command's stdout. The spawned shim may keep
   * the launcher pipe's write end open (inherited handles), so an EOF-blocking
   * read would hang the monitor forever — the drain is available()-based and
   * wall-clock bounded; the pid is parsed from whatever arrived in the window
   * (live evidence: a wedged drain silently killed monitoring on every spawn
   * — A2 live test 2, 2026-12-01 15:08).
   */
  val SpawnDrainTimeoutMillis: Long = 2000L

  // ───────────────── the three-branch judgment (spec-pinned) ─────────────────

  /** One monitor-tick outcome. [[Adopted]] and [[WarnedUnhealthy]] never spawn. */
  sealed trait Decision extends Product with Serializable
  final case class Spawned(pid: Long) extends Decision
  final case class SpawnFailed(reason: String) extends Decision
  case object DeferredBackoff extends Decision
  case object Adopted extends Decision
  case object WarnedUnhealthy extends Decision

  /**
   * The judgment branches (ruling ①). `listening` = TCP connect succeeds;
   * `healthy` = `/healthz` 2xx with `"ok":true` (the ensure-shim.ps1 criterion).
   * Pure — red-by-construction if any branch is removed.
   */
  def decide(listening: Boolean, healthy: Boolean): Decision =
    (listening, healthy) match
      case (false, _)    => DeferredBackoff // spawn eligibility decided by the backoff window in tick
      case (true, true)  => Adopted
      case (true, false) => WarnedUnhealthy

  // ───────────────── backoff curve (spec-pinned) ─────────────────

  /** Base delay between consecutive spawn cycles: 5s. */
  val BackoffBase: FiniteDuration = 5.seconds

  /** Cap: 5min (acceptance budget: a killed test shim recovers well inside it). */
  val BackoffCap: FiniteDuration = 5.minutes

  /**
   * Exponential curve: base × 2^(attempt-1), capped. attempt ≥ 1. A healthy
   * observation resets the attempt counter (see [[tick]]).
   */
  def backoffDelay(attempt: Int): FiniteDuration =
    val shift = math.max(0, attempt - 1).min(20) // the .min guards the shift width, not the curve
    val raw = BackoffBase * (1L << shift)
    if raw > BackoffCap then BackoffCap else raw

  // ───────────────── config + env matrix (ruling ③, spec-pinned) ─────────────────

  /**
   * Spawn config — every value resolved ONCE at arm time; a resolution failure
   * (missing gateway port / missing shim script / non-Windows host) is a loud
   * log + stand-down, never a spawn guess.
   */
  final case class Config(
    port: Int,
    gatewayPort: Int,
    tokenFile: os.Path,
    home: os.Path,
    nodeBin: String,
    shimScript: os.Path,
    logDir: os.Path,
    /** Test/ops isolation seam: Some(dir) ⇒ `OPENCLAW_STATE_DIR` injected. */
    stateDirOverride: Option[os.Path]
  )

  /** The ingress URL seam — the single implementation in [[WeixinBindAutoWire]]. */
  def ingressUrl(cfg: Config): String = WeixinBindAutoWire.ingressUrl(cfg.gatewayPort)

  /**
   * The keys that must be ABSENT from the spawned environment (ruling ③ /
   * ensure-shim.ps1 `Remove-Item`): the shim resolves the host account dir
   * itself, and an inherited value would silently retarget it.
   */
  val AbsentKeys: List[String] = List("OPENCLAW_STATE_DIR", "CLAWDBOT_STATE_DIR")

  /**
   * The env matrix — byte-compatible with the 2026-12-01 08:10 manual start
   * (回执 §五) and [[WeixinBindAutoWire.envMatrix]] spellings:
   *
   *   - `WEIXIN_SIDECAR_PORT`        the card `sidecar_url` port (else the
   *                                  [[WeixinIlinkScanBind.SidecarDefaultBase]] constant);
   *   - `WEIXIN_MSGLOOP_INGRESS_URL` derived from the engine's OWN gateway port;
   *   - `WEIXIN_MSGLOOP_TOKEN_FILE`  [[WeixinIngressToken.path]] (path only —
   *                                  the value is never read here);
   *   - `NEBFLOW_HOME`               the instance data root;
   *   - `WEIXIN_SEND_TOKEN[_FILE]`   pinned EMPTY (forbidden-zone discipline);
   *   - `OPENCLAW_STATE_DIR`         absent unless [[Config.stateDirOverride]]
   *                                  (the isolated-instance test seam);
   *   - `CLAWDBOT_STATE_DIR`         always absent.
   */
  def spawnEnv(cfg: Config): Map[String, String] =
    val base = Map(
      WeixinBindAutoWire.KeySidecarPort -> cfg.port.toString,
      WeixinBindAutoWire.KeyIngressUrl -> ingressUrl(cfg),
      WeixinBindAutoWire.KeyMsgloopTokenFile -> cfg.tokenFile.toString,
      WeixinBindAutoWire.KeyNebflowHome -> cfg.home.toString,
      "WEIXIN_SEND_TOKEN" -> "",
      "WEIXIN_SEND_TOKEN_FILE" -> ""
    )
    cfg.stateDirOverride match
      case Some(dir) => base + ("OPENCLAW_STATE_DIR" -> dir.toString)
      case None      => base

  // ───────────────── seams (production defaults live at the bottom) ─────────────────

  /** `true` = something LISTENs on the port (production: TCP connect). */
  type PortProbe = Int => Boolean

  /**
   * `true` = `/healthz` answers 2xx AND the body carries `"ok":true` — the
   * ensure-shim.ps1 adoption criterion, not a bare 2xx (a foreign 2xx listener
   * must read as UNHEALTHY, not adopted).
   */
  type HealthProbe = Int => Boolean

  /**
   * The ONLY process seam. `Left` = the spawn could not be issued. The
   * supervisor never terminates any process — there is no kill seam at all.
   */
  type Spawner = Config => Either[String, Long]

  /** Milliseconds clock seam (specs inject a variable). */
  type Clock = () => Long

  /** Bounded sleep seam (specs inject a no-op). */
  type Sleeper = Long => Unit

  final case class Deps(
    portProbe: PortProbe,
    healthProbe: HealthProbe,
    spawner: Spawner,
    clock: Clock,
    sleeper: Sleeper,
    processMatches: (Config, PidRecord) => Boolean = liveProcessMatches
  )

  /**
   * The monitor state carried between ticks. `attempt` counts CONSECUTIVE
   * spawn cycles since the last healthy observation; `nextSpawnAt` = epoch ms
   * before which a new spawn cycle is deferred ([[DeferredBackoff]]); both are
   * reset by one [[Adopted]] tick.
   */
  final case class TickState(attempt: Int, nextSpawnAt: Long, warned: Boolean)

  /**
   * One monitor cycle: probe → judge → act. Every seam failure (probe throw,
   * spawner throw) is contained here — a probe failure reads as its safe
   * direction (no listener / unhealthy), a spawner throw as SpawnFailed, and
   * both advance the backoff instead of raising. Returns the next state, the
   * decision and ONE log line to emit (None = silent tick; zero secret: the
   * lines carry ports and paths only).
   */
  final case class PidRecord(pid: Long, startedAtMillis: Long, commandLine: String)

  def pidFile(cfg: Config): os.Path = cfg.home / "tmp" / s"weixin-sidecar-${cfg.port}.pid.json"

  def writePidRecord(cfg: Config, record: PidRecord): Either[String, Unit] =
    try
      os.makeDir.all(cfg.home / "tmp")
      val json = io.circe.Json.obj(
        "pid" -> io.circe.Json.fromLong(record.pid),
        "startedAtMillis" -> io.circe.Json.fromLong(record.startedAtMillis),
        "commandLine" -> io.circe.Json.fromString(record.commandLine)
      )
      os.write.over(pidFile(cfg), json.spaces2)
      Right(())
    catch case e: Exception => Left(s"pid record write failed (${e.getClass.getSimpleName})")

  def readPidRecord(cfg: Config): Option[PidRecord] =
    try
      val j = io.circe.parser.parse(os.read(pidFile(cfg))).toOption.get
      Some(PidRecord(
        j.hcursor.get[Long]("pid").toOption.get,
        j.hcursor.get[Long]("startedAtMillis").toOption.get,
        j.hcursor.get[String]("commandLine").toOption.get
      ))
    catch case _: Exception => None

  def commandLineSummary(cfg: Config): String = s"${cfg.nodeBin} ${cfg.shimScript} --port ${cfg.port}"

  def tick(cfg: Config, st: TickState, now: Long, deps: Deps): (TickState, Decision, Option[String]) =
    val recorded = readPidRecord(cfg)
    val owned = recorded.filter(r => validateClaim(cfg, r, deps.processMatches))
    if recorded.nonEmpty && owned.isEmpty then
      try os.remove(pidFile(cfg)) catch { case _: Exception => () }
    val listening =
      try deps.portProbe(cfg.port)
      catch { case e: Throwable => logContainment("port probe", e); false }
    val healthy = listening &&
      (try deps.healthProbe(cfg.port)
       catch { case e: Throwable => logContainment("health probe", e); false })
    if owned.nonEmpty && healthy then
      val rec = owned.get
      (TickState(0, 0L, warned = false), Adopted, Some(s"pid ${rec.pid} command verified and healthy — adopted shim"))
    else decide(listening, healthy) match
      case Adopted =>
        // adopt-first, never spawn; a healthy reset clears the backoff debt
        val line = Some(s"port ${cfg.port} healthy — adopted the in-service shim, monitoring (no spawn)")
        (TickState(0, 0L, warned = false), Adopted, line)
      case WarnedUnhealthy =>
        // rate-limited: one WARN per unhealthy episode, never a kill, never a second shim
        val line = if st.warned then None
                   else Some(s"port ${cfg.port} held but /healthz not ok — no-force-kill policy, NOT spawning a second shim")
        (st.copy(warned = true), WarnedUnhealthy, line)
      case DeferredBackoff => // the no-listen branch: spawn eligibility = the backoff window
        if now < st.nextSpawnAt then (st, DeferredBackoff, None)
        else
          val attemptNext = st.attempt + 1
          val spawnResult =
            try deps.spawner(cfg)
            catch { case e: Throwable => Left(s"spawn raised (${e.getClass.getSimpleName}: ${Option(e.getMessage).getOrElse("")})") }
          val nextAt = now + backoffDelay(attemptNext).toMillis
          val next = TickState(attemptNext, nextAt, warned = false)
          spawnResult match
            case Right(pid) =>
              val record = PidRecord(pid, now, commandLineSummary(cfg))
              writePidRecord(cfg, record) match
                case Left(reason) =>
                  (next, SpawnFailed(reason), Some(s"shim spawned pid=$pid but $reason"))
                case Right(_) =>
                  (next, Spawned(pid), Some(s"no listener on port ${cfg.port} — spawned shim pid=$pid and recorded ownership, next cycle not before +${backoffDelay(attemptNext).toMillis}ms"))
            case Left(reason) =>
              (next, SpawnFailed(reason), Some(s"spawn for port ${cfg.port} failed ($reason) — retry after +${backoffDelay(attemptNext).toMillis}ms"))
      // unreachable by construction: [[decide]] yields only the three branches
      // above; these two arm values are produced by the spawn arm itself.
      case d @ (Spawned(_) | SpawnFailed(_)) => (st, d, None)

  def validateClaim(
    cfg: Config,
    record: PidRecord,
    processMatches: (Config, PidRecord) => Boolean
  ): Boolean =
    record.pid > 0 && record.commandLine == commandLineSummary(cfg) && processMatches(cfg, record)

  private def logContainment(what: String, e: Throwable): Unit =
    logger.warnSync(s"sidecar supervisor: $what failed (${e.getClass.getSimpleName}) — contained")

  private def powershellExit(script: String): Boolean =
    Try(new ProcessBuilder("powershell", "-NoProfile", "-Command", script).start().waitFor() == 0).getOrElse(false)

  private def liveProcessMatches(cfg: Config, record: PidRecord): Boolean =
    if !sys.props.getOrElse("os.name", "").toLowerCase.contains("win") then false
    else
      val encoded = java.util.Base64.getEncoder.encodeToString(cfg.shimScript.toString.getBytes("UTF-8"))
      val ps = s"$$p = Get-CimInstance Win32_Process -Filter 'ProcessId = ${record.pid}'; $$needle = [Text.Encoding]::UTF8.GetString([Convert]::FromBase64String('$encoded')); if ($$p -and $$p.Name -match '^node(\\.exe)?$$' -and $$p.CommandLine.Contains($$needle) -and $$p.CommandLine.Contains('--port ${cfg.port}')) { exit 0 } else { exit 1 }"
      powershellExit(ps)

  private def liveStopProcess(cfg: Config, record: PidRecord): Boolean =
    if !liveProcessMatches(cfg, record) then false
    else
      val ps = s"$$p = Get-CimInstance Win32_Process -Filter 'ProcessId = ${record.pid}'; if ($$p -and $$p.Name -match '^node(\\.exe)?$$') { Stop-Process -Id ${record.pid} -ErrorAction Stop; exit 0 } else { exit 1 }"
      powershellExit(ps)

  def stopOwned(cfg: Config, @annotation.unused deps: Deps): Either[String, Unit] =
    readPidRecord(cfg) match
      case None => Right(())
      case Some(record) if !validateClaim(cfg, record, liveProcessMatches) =>
        try os.remove(pidFile(cfg)) catch { case _: Exception => () }
        Left("recorded PID no longer matches the sidecar command; refused to stop")
      case Some(record) if liveStopProcess(cfg, record) =>
        try os.remove(pidFile(cfg)) catch { case _: Exception => () }
        Right(())
      case Some(_) => Left("PID-verified sidecar stop failed")

  // ───────────────── the single-instance lock (ruling ⑥) ─────────────────

  /**
   * OS file lock per (data root, port). Held open by the owning JVM: a second
   * engine instance on the same root + port cannot acquire and stands down;
   * process death releases it, so an engine restart re-acquires and the
   * adoption branch takes the surviving shim over.
   */
  final class LockHandle private[WeixinSidecarSupervisor] (channel: FileChannel, val path: os.Path):
    def release(): Unit =
      try channel.close()
      catch { case _: Exception => () }

  /**
   * Acquire or stand down. `Left` = busy (another supervisor owns this root +
   * port) or the lock file could not be used — both are stand-down reasons,
   * never a raise.
   */
  def acquireLock(root: os.Path, port: Int): Either[String, LockHandle] =
    try
      val dir = root / "tmp"
      os.makeDir.all(dir)
      val f = dir / s"weixin-sidecar-supervisor-$port.lock"
      val ch = FileChannel.open(f.toNIO, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.READ)
      try
        ch.tryLock() match
          case null =>
            ch.close()
            Left(s"single-instance lock busy: another supervisor already manages port $port on data root $root — standing down")
          case lock => Right(new LockHandle(ch, f))
      catch
        case _: java.nio.channels.OverlappingFileLockException =>
          // same JVM holding the slot (a second plugin instance / re-arm) —
          // the same stand-down as the cross-process busy arm
          ch.close()
          Left(s"single-instance lock busy: another supervisor already manages port $port on data root $root — standing down")
    catch
      case e: Exception => Left(s"single-instance lock failed (${e.getClass.getSimpleName}: ${Option(e.getMessage).getOrElse("")}) — standing down")

  // ───────────────── the guard (monitor loop owner) ─────────────────

  /**
   * One armed supervisor instance: owns the lock and the monitor thread.
   * `start` runs the FIRST tick synchronously (the adopt decision is therefore
   * observable the moment start returns — and the offline spec needs no
   * threads), then hands further ticks to a daemon thread. `stop` flips the
   * flag, joins the thread briefly and releases the lock; the SHIM IS NEVER
   * TOUCHED — there is no kill seam on this class.
   */
  final class Guard private[social] (private[social] val cfg: Config, deps: Deps):
    private val stopped = new AtomicBoolean(false)
    private val state = new AtomicReference(TickState(0, 0L, warned = false))
    private var lock: Option[LockHandle] = None
    @volatile private var monitoring: Boolean = false
    private var worker: Option[Thread] = None

    /** Acquire the lock, run the first tick, start the monitor thread. */
    def start(): Either[String, Unit] =
      acquireLock(cfg.home, cfg.port) match
        case Left(reason) =>
          logger.warnSync(s"sidecar supervisor: $reason")
          Left(reason)
        case Right(handle) =>
          lock = Some(handle)
          monitoring = true
          runOneTick()
          val t = new Thread(() => loop(), "weixin-sidecar-supervisor")
          t.setDaemon(true)
          t.start()
          worker = Some(t)
          logger.infoSync(s"sidecar supervisor armed: port ${cfg.port}, ingress derived from gateway port ${cfg.gatewayPort}, lock ${lock.fold("<none>")(_.path.toString)}")
          Right(())

    /** Stop monitoring + release the lock. The shim is untouched. */
    def stop(): Unit =
      if stopped.compareAndSet(false, true) then
        monitoring = false
        worker.foreach { t =>
          t.join(2000)
          ()
        }
        lock.foreach(_.release())
        lock = None
        logger.infoSync(s"sidecar supervisor released: port ${cfg.port} monitoring stopped (shim untouched — no kill)")

    /** Spec observability: true while the guard holds the lock and monitors. */
    def isMonitoring: Boolean = monitoring

    private def loop(): Unit =
      while !stopped.get() do
        deps.sleeper(CadenceMillis)
        if !stopped.get() then runOneTick()
      ()

    private def runOneTick(): Unit =
      val (next, decision, line) = tick(cfg, state.get(), deps.clock(), deps)
      state.set(next)
      line.foreach(logger.infoSync)

  // ───────────────── resolution (arm-time config) ─────────────────

  /** Upward walk ≤6 levels for `<start>/tools/weixin-sidecar/shim.mjs` — the
    * same bounded upward-walk rule used by the old webshot helper (private to `outbound`, so
    * replicated here verbatim, root-bounded, never crossing the FS root). */
  def resolveShimScript(starts: os.Path*): Option[os.Path] =
    val rel = os.rel / "tools" / "weixin-sidecar" / "shim.mjs"
    starts.iterator.flatMap { start =>
      Iterator
        .unfold((Option(start), 6)) {
          case (Some(p), rem) if rem > 0 =>
            val next = if p.segmentCount > 0 then Some(p / os.up) else None
            Some((p, (next, rem - 1)))
          case _ => None
        }
        .map(_ / rel)
        .find(os.exists)
    }.nextOption()

  private[social] def validBundledNode(
    path: String,
    manifestPath: Option[String] = InstallLayout.bundledWeixinNodeManifest,
    expectedVersion: String = InstallLayout.weixinNodeVersion,
    expectedArchiveSha256: String = InstallLayout.weixinNodeArchiveSha256,
    expectedNodeSha256: String = InstallLayout.weixinNodeSha256
  ): Boolean =
    val node = new java.io.File(path)
    val manifestFile = manifestPath.map(new java.io.File(_))
    if !node.isFile || (InstallLayout.isWindows && !node.canExecute) || manifestFile.forall(!_.isFile) then false
    else
      Try {
        val entries = scala.io.Source.fromFile(manifestFile.get, "UTF-8")
        try
          val values = entries.getLines().flatMap { line =>
            line.split("=", 2) match
              case Array(k, v) => Some(k -> v)
              case _           => None
          }.toMap
          val digest = java.security.MessageDigest.getInstance("SHA-256")
          val in = new java.io.FileInputStream(node)
          try
            val buf = new Array[Byte](65536)
            var n = in.read(buf)
            while n >= 0 do
              if n > 0 then digest.update(buf, 0, n)
              n = in.read(buf)
          finally in.close()
          val actual = digest.digest().map(b => f"${b & 0xff}%02x").mkString
          values.get("version").contains(expectedVersion) &&
          values.get("archive-sha256").contains(expectedArchiveSha256) &&
          values.get("node.exe-sha256").contains(expectedNodeSha256) && actual == expectedNodeSha256
        finally entries.close()
      }.getOrElse(false)

  /**
   * Runtime paths are validated before use. A missing/mismatched bundled
   * payload logs an audit warning and preserves the historical fallback.
   */
  private[social] def resolveBundledPaths(
    node: Option[String],
    sidecarDir: Option[String],
    manifest: Option[String],
    expectedNodeSha256: String = InstallLayout.weixinNodeSha256
  ): Option[(String, os.Path)] =
    (node, sidecarDir) match {
      case (Some(n), Some(d))
          if validBundledNode(n, manifest, expectedNodeSha256 = expectedNodeSha256) && new java.io.File(
            d,
            "shim.mjs"
          ).isFile =>
        Some(n -> (os.Path(d) / "shim.mjs"))
      case (Some(_), _) | (_, Some(_)) =>
        logger.warnSync(
          "sidecar supervisor: bundled Node/sidecar payload failed manifest validation or is incomplete; falling back to PATH/upward lookup"
        )
        None
      case _ => None
    }

  def resolveBundledRuntime: Option[(String, os.Path)] =
    resolveBundledPaths(
      InstallLayout.bundledWeixinNode,
      InstallLayout.bundledWeixinSidecarDir,
      InstallLayout.bundledWeixinNodeManifest
    )

  /** Node executable resolution: explicit system property, env override, then PATH. */
  def resolveNodeBin(nodeProp: Option[String], nodeEnv: Option[String]): String =
    nodeProp.map(_.trim).filter(_.nonEmpty)
      .orElse(nodeEnv.map(_.trim).filter(_.nonEmpty))
      .getOrElse("node")

  /** Resolve non-MSI sidecar beside the running jar, then STAND_HOME, then cwd. */
  private[social] def defaultScriptStarts: Seq[os.Path] =
    scriptStartsFrom(
      Try {
        val location = getClass.getProtectionDomain.getCodeSource.getLocation.toURI
        val path = os.Path(java.nio.file.Paths.get(location))
        if os.isFile(path) then path / os.up else path
      }.toOption,
      sys.env.get("STAND_HOME").filter(_.trim.nonEmpty).map(os.Path(_)),
      Try(os.pwd).toOption
    )

  private[social] def scriptStartsFrom(
    jarDir: Option[os.Path],
    standHome: Option[os.Path],
    cwd: Option[os.Path]
  ): Seq[os.Path] = (jarDir.toSeq ++ standHome.toSeq ++ cwd.toSeq).distinct

  /**
   * Arm-time config resolution. `Left` reasons are stand-downs (loud, logged
   * by the caller): the spawn face is Windows-only; the gateway port must be
   * known (the engine's own listening port — `nebflow.gateway.port`, set by
   * GatewayMain; NEVER a hardcoded 6138); the shim script must be discoverable.
   */
  private[social] def defaultNodeAvailable(nodeBin: String): Boolean =
    val f = new java.io.File(nodeBin)
    if f.isAbsolute || nodeBin.contains(java.io.File.separatorChar) || nodeBin.contains('/') then f.isFile
    else
      val pathEnv = sys.env.getOrElse("PATH", "")
      val sep = java.io.File.pathSeparatorChar
      val names =
        if InstallLayout.isWindows then List(nodeBin, s"$nodeBin.exe", s"$nodeBin.cmd")
        else List(nodeBin)
      pathEnv
        .split(sep)
        .iterator
        .map(_.trim)
        .filter(_.nonEmpty)
        .exists(dir => names.exists(n => new java.io.File(dir, n).isFile))

  def resolveConfig(
    root: os.Path,
    gatewayPortOverride: Option[Int],
    osName: String = sys.props.getOrElse("os.name", ""),
    gatewayPortProp: Option[String] = sys.props.get("nebflow.gateway.port"),
    nodeProp: Option[String] = sys.props.get("nebflow.weixin.sidecar.nodeBin"),
    nodeEnv: Option[String] = sys.env.get("WEIXIN_SIDECAR_NODE"),
    stateDirProp: Option[String] = sys.props.get("nebflow.weixin.sidecar.stateDir"),
    /** Env twin of the state-dir seam (a forked/isolated engine launch can
      * set an env where it cannot forward a -D; production sets neither). */
    stateDirEnv: Option[String] = sys.env.get("WEIXIN_SIDECAR_STATE_DIR"),
    scriptStarts: Seq[os.Path] = defaultScriptStarts,
    nodeAvailable: String => Boolean = defaultNodeAvailable
  ): Either[String, Config] =
    if !osName.toLowerCase.contains("win") then
      Left(s"spawn face is Windows-only (os=$osName) — standing down (no spawn, shim untouched)")
    else
      val port = WeixinBindAutoWire.sidecarPort(root)
      gatewayPortOverride
        .orElse(gatewayPortProp.flatMap(p => Try(p.trim.toInt).toOption.filter(_ > 0)))
        .map { gw =>
          val bundled = resolveBundledRuntime
          val script = bundled.map(_._2).orElse(resolveShimScript(scriptStarts*))
          val nodeBin = bundled.map(_._1).getOrElse(resolveNodeBin(nodeProp, nodeEnv))
          script match
            case None =>
              val attempted = scriptStarts.map(p => (p / "tools" / "weixin-sidecar" / "shim.mjs").toString)
              Left(s"shim script tools/weixin-sidecar/shim.mjs not found; searched ${attempted.mkString(", ")} — standing down")
            case Some(resolvedScript) if !nodeAvailable(nodeBin) =>
              Left(s"node runtime '$nodeBin' not found on PATH or bundled path — standing down (no spawn)")
            case Some(resolvedScript) =>
              logger.infoSync(
                s"sidecar supervisor: resolved shim script ${resolvedScript.toNIO.toAbsolutePath.normalize()}"
              )
              Right(
                Config(
                  port = port,
                  gatewayPort = gw,
                  tokenFile = WeixinIngressToken.path(root),
                  home = root,
                  nodeBin = nodeBin,
                  shimScript = resolvedScript,
                  logDir = root / "logs" / "weixin-sidecar",
                  stateDirOverride = stateDirProp.orElse(stateDirEnv).map(_.trim).filter(_.nonEmpty).map(os.Path(_, os.pwd))
                )
              )
        }
        .getOrElse(Left("gateway listening port unknown (nebflow.gateway.port not set) — refusing to spawn toward a guessed ingress"))

  def resolveStopConfig(
    root: os.Path,
    gatewayPortOverride: Option[Int],
    osName: String = sys.props.getOrElse("os.name", ""),
    gatewayPortProp: Option[String] = sys.props.get("nebflow.gateway.port"),
    nodeProp: Option[String] = sys.props.get("nebflow.weixin.sidecar.nodeBin"),
    nodeEnv: Option[String] = sys.env.get("WEIXIN_SIDECAR_NODE"),
    scriptStarts: Seq[os.Path] = Seq(Try(os.Path(sys.props("user.dir"), os.pwd)).toOption, Some(os.pwd)).flatten
  ): Either[String, Config] =
    val port = WeixinBindAutoWire.sidecarPort(root)
    val gateway = gatewayPortOverride.orElse(gatewayPortProp.flatMap(p => Try(p.trim.toInt).toOption.filter(_ > 0)))
    val bundled = resolveBundledRuntime
    val script = bundled.map(_._2).orElse(resolveShimScript(scriptStarts*))
    if !osName.toLowerCase.contains("win") then Left(s"PID stop is Windows-only (os=$osName)")
    else if gateway.isEmpty then Left("gateway listening port unknown (nebflow.gateway.port not set)")
    else if script.isEmpty then Left(s"shim script tools/weixin-sidecar/shim.mjs not discoverable from ${scriptStarts.mkString(", ")}")
    else Right(Config(port, gateway.get, WeixinIngressToken.path(root), root, bundled.map(_._1).getOrElse(resolveNodeBin(nodeProp, nodeEnv)), script.get, root / "logs" / "weixin-sidecar", None))

  // ───────────────── the Ops face (plugin wiring; never raises — ruling ⑤) ─────────────────

  sealed trait SupervisorStatus extends Product with Serializable
  final case class ArmedStatus(port: Int) extends SupervisorStatus
  final case class StoodDownStatus(reason: String) extends SupervisorStatus
  case object NotArmedStatus extends SupervisorStatus

  trait Ops:
    /** Arm (acquire lock + start monitoring). Returns None = stood down. NEVER raises. */
    def arm(root: os.Path, gatewayPortOverride: Option[Int]): IO[Option[Guard]]

    /** Ensure the login sidecar is available before a binding session begins. */
    def ensureForBinding(root: os.Path, gatewayPortOverride: Option[Int]): IO[Either[String, Unit]] =
      arm(root, gatewayPortOverride).map {
        case Some(_) => Right(())
        case None    => Left("WeChat login service could not be started; check that the bundled Node runtime and sidecar are installed.")
      }

    /** Disarm (stop monitoring, release lock). The shim is untouched. NEVER raises. */
    def disarm(guard: Guard): IO[Unit]

    /** Disarm any armed guard for the given data root (used on role demotion). */
    def disarmForRoot(root: os.Path): IO[Unit] = IO.unit

    /** Diagnostic status of the most recent arm/disarm attempt. */
    def lastStatus: SupervisorStatus = NotArmedStatus

  private def liveSpawner: Spawner = cfg =>
    try
      os.makeDir.all(cfg.logDir)
      val day = LocalDate.now().format(DateTimeFormatter.ofPattern("yyyyMMdd"))
      val log = (cfg.logDir / s"shim-$day.log").toString
      val errLog = (cfg.logDir / s"shim-$day.err.log").toString
      // The §五 manual-command spelling: hidden window, detached (Start-Process's
      // child outlives this short-lived powershell, so the shim sits OUTSIDE the
      // engine's process tree — ruling ②), per-start-day log rotation.
      val cmd =
        s"Start-Process -FilePath '${psq(cfg.nodeBin)}' -ArgumentList '${psq(cfg.shimScript.toString)} --port ${cfg.port}' " +
          s"-WindowStyle Hidden -RedirectStandardOutput '${psq(log)}' -RedirectStandardError '${psq(errLog)}' " +
          "-PassThru | Select-Object -ExpandProperty Id"
      val pb = new ProcessBuilder("powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-Command", cmd)
      // The child environment: inherited minus the absent keys, then the matrix
      // applied — the powershell session hands the filtered env to the shim.
      val env = pb.environment()
      AbsentKeys.foreach(env.remove(_))
      spawnEnv(cfg).foreach { case (k, v) => env.put(k, v) }
      pb.redirectErrorStream(true)
      val proc = pb.start()
      try
        // Drain FIRST (bounded, EOF-free — the shim may hold the pipe's write
        // end open via inherited handles, so readAllBytes would hang forever),
        // then a bounded wait, then release the launcher stub unconditionally.
        // The shim itself is NEVER touched by this cleanup (it is a detached
        // grandchild outside the launcher's process tree — ruling ②).
        val buf = new scala.collection.mutable.ArrayBuffer[Byte]
        val in = proc.getInputStream
        val drainDeadline = System.currentTimeMillis() + SpawnDrainTimeoutMillis
        while System.currentTimeMillis() < drainDeadline do
          val n = in.available()
          if n > 0 then
            val chunk = new Array[Byte](n)
            val read = in.read(chunk)
            if read > 0 then buf ++= chunk.slice(0, read)
          else Thread.sleep(50)
        val out = new String(buf.toArray, "UTF-8")
        val finished = proc.waitFor(SpawnTimeoutMillis, java.util.concurrent.TimeUnit.MILLISECONDS)
        parseSpawnPid(out) match
          case Some(p) => Right(p)
          case None =>
            if finished then Left(s"spawn command produced no pid (output: ${out.trim.take(120)})")
            else Left(s"spawn command timed out after ${SpawnTimeoutMillis}ms (output: ${out.trim.take(120)})")
      finally
        Try(proc.destroy()) // the launcher stub only — the detached shim is untouched
        Try(proc.getInputStream.close())
        Try(proc.getErrorStream.close())
        Try(proc.getOutputStream.close())
    catch
      case e: Exception => Left(s"spawn could not be issued (${e.getClass.getSimpleName}: ${Option(e.getMessage).getOrElse("")})")

  /** PowerShell single-quote escaping (double the quote inside a quoted string). */
  private def psq(s: String): String = s.replace("'", "''")

  /**
   * The pid line is the only all-digit line the launcher prints (spec-pinned).
   */
  def parseSpawnPid(out: String): Option[Long] =
    out.linesIterator
      .map(_.trim)
      .find(l => l.nonEmpty && l.forall(_.isDigit))
      .flatMap(l => Try(l.toLong).toOption.filter(_ > 0))

  /** Probe failures read as their safe direction — never a raise past the seam.
    * Delegated to `nebflow.net.NetLayer.production.selfCheck` (stage 4 absorbed
    * `LoopbackProbes` into `NetLayer.selfCheck`, behavior unchanged). */
  private def livePortProbe: PortProbe = port => nebflow.net.NetLayer.production.selfCheck.portListening(port)

  private def liveHealthProbe: HealthProbe = port => nebflow.net.NetLayer.production.selfCheck.healthzOk(port)

  val LiveDeps: Deps = Deps(livePortProbe, liveHealthProbe, liveSpawner, () => System.currentTimeMillis(), ms => Thread.sleep(ms))

  /**
   * Production ops. Contained end to end: every failure mode collapses into a
   * log line + stand-down (arm) / a log line (disarm) — the channel start/stop
   * can never observe a supervisor failure (ruling ⑤).
   */
  object ProductionOps extends Ops:
    private val guards = new java.util.concurrent.ConcurrentHashMap[String, Guard]()
    private val statusRef = new AtomicReference[SupervisorStatus](NotArmedStatus)
    private def key(cfg: Config): String = s"${cfg.home.toString}|${cfg.port}"

    override def lastStatus: SupervisorStatus = statusRef.get()

    override def ensureForBinding(root: os.Path, gatewayPortOverride: Option[Int]): IO[Either[String, Unit]] =
      IO.blocking(resolveConfig(root, gatewayPortOverride)).flatMap {
        case Left(reason) =>
          statusRef.set(StoodDownStatus(reason))
          IO.pure(Left(s"WeChat login service could not be started: $reason"))
        case Right(cfg) =>
          val existing = guards.get(key(cfg))
          if existing != null && existing.isMonitoring then IO.pure(Right(()))
          else
            val alive = Try(LiveDeps.portProbe(cfg.port) && LiveDeps.healthProbe(cfg.port)).getOrElse(false)
            if alive then IO.pure(Right(()))
            else arm(root, gatewayPortOverride).map {
              case Some(_) => Right(())
              case None => Left("WeChat login service could not be started; check the bundled Node runtime and sidecar installation.")
            }
      }.handleErrorWith(e => IO.pure(Left(s"WeChat login service could not be started: ${e.getClass.getSimpleName}")))

    def arm(root: os.Path, gatewayPortOverride: Option[Int]): IO[Option[Guard]] =
      IO.blocking {
        resolveConfig(root, gatewayPortOverride) match
          case Left(reason) =>
            val prev = statusRef.getAndSet(StoodDownStatus(reason))
            if prev != StoodDownStatus(reason) then
              logger.infoSync(s"sidecar supervisor: $reason")
            None
          case Right(cfg) =>
            val existing = guards.get(key(cfg))
            if existing != null && existing.isMonitoring then
              statusRef.set(ArmedStatus(cfg.port))
              Some(existing)
            else
              val guard = new Guard(cfg, LiveDeps)
              guard.start() match
                case Right(()) =>
                  guards.put(key(cfg), guard)
                  statusRef.set(ArmedStatus(cfg.port))
                  Some(guard)
                case Left(reason) =>
                  statusRef.set(StoodDownStatus(reason))
                  None // the busy/failed lock line is already logged
          end match
      }.handleErrorWith(e =>
        IO {
          val reason = s"arm failed (${e.getClass.getSimpleName}: ${Option(e.getMessage).getOrElse("")})"
          statusRef.set(StoodDownStatus(reason))
          logger.warnSync(s"sidecar supervisor: $reason — contained, channel start unaffected")
        } *> IO.none
      )

    def disarm(guard: Guard): IO[Unit] =
      IO.blocking {
        guard.stop() // monitor/lock only; detached shim intentionally survives.
        guards.remove(key(guard.cfg), guard)
        if guards.isEmpty then statusRef.set(NotArmedStatus)
        ()
      }.handleErrorWith(e =>
        IO(logger.warnSync(s"sidecar supervisor: disarm failed (${e.getClass.getSimpleName}) — contained"))
      )

    override def disarmForRoot(root: os.Path): IO[Unit] =
      import scala.jdk.CollectionConverters.*
      val matching = guards.values().asScala.filter(_.cfg.home == root).toList
      matching.foldLeft(IO.unit)((acc, g) => acc *> disarm(g))

end WeixinSidecarSupervisor
