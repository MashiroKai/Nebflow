package nebflow.cli

import cats.effect.unsafe.implicits.global
import munit.FunSuite
import nebflow.shared.PathUtil

import scala.collection.mutable.ListBuffer

/**
 * The hardened stop face (phase 2 daemon plan §5, ProcessManagerSpec) —
 * driven entirely through injected StopDeps: every readCmd / port lookup /
 * destroy is a stub, so red cases (foreign pids, dev-host 8080/8097 targets,
 * sbt-owned instances) are constructed with ZERO real signals.
 *
 * Real-process surface used: the test JVM's own pid (alive) and one
 * spec-owned already-exited process (dead pid fixture); the destroy stub
 * records calls instead of signalling anything.
 */
class ProcessManagerSpec extends FunSuite:

  // A verified nebflow command line for the identity check (NebflowMarkers).
  private val NebCmd = "java -cp /opt/nebflow/bin/nebflow-assembly-1.0.jar nebflow.Main start"
  // Dev-host forms (DevHostMarkers): sbt dev fork + assembly jar from target/.
  private val SbtDevCmd = "java -cp /repo/target/scala-3.5.2/classes nebflow.gateway.GatewayMain"

  private val TargetJarCmd =
    "java -cp /repo/target/scala-3.5.2/nebflow-assembly-1.0.jar nebflow.Main start"

  private def withTempRoot(f: => Unit): Unit =
    val original = PathUtil.dataRoot
    val tmp = os.temp.dir(prefix = "stop-spec-")
    try
      PathUtil.setDataRoot(tmp)
      f
    finally
      PathUtil.setDataRoot(original)
      os.remove.all(tmp)

  /**
   * C4 窄修（Gate F 批2 §五）：「死 pid」夹具的占位进程 —— POSIX `true` 逐字保持，
   * Windows 臂 `cmd /c exit 0`（即刻退出码 0；探针 P3 实证，evidence/
   * FixtureCarrierProbe.out.txt）。被测语义 = 死 pid 的记账，载体可换。
   */
  private def deadPid(): Long =
    val p =
      if sys.props.getOrElse("os.name", "").toLowerCase.contains("win") then
        new ProcessBuilder("cmd", "/c", "exit", "0").start()
      else new ProcessBuilder("true").start()
    p.waitFor()
    p.pid()

  /** Records every signal and probe; `dead` pids flip on destroy (graceful leg). */
  private final class Recorder:
    val destroyed = ListBuffer[Long]()
    val probedPorts = ListBuffer[Int]()
    var deadPids = Set[Long]()

  /**
   * Build stub deps + its recorder: destroy RECORDS and flips death (never
   * signals); every port probe is recorded; `isAliveOverride` shapes stubborn
   * targets.
   */
  /**
   * home 归属证明探针（隔离实例误伤批 2026-11-04 §1）：默认给「本家」
   * （spec 的 pid 都是 spec 自己造的符号，真实 home 归属无从谈起），个别用例
   * 注入 `Other`/`Unknown` 造事故形状。零真实进程依赖。
   */
  private def sameHomeProof(pid: Long, cmd: Option[String]): nebflow.shared.InstanceScope.HomeProof =
    nebflow.shared.InstanceScope.HomeProof.Same(PathUtil.dataRoot.toString, "spec default")

  private def stubDeps(
    readCmd: Long => Option[String] = _ => Some(NebCmd),
    portsOf: Long => List[Int] = _ => Nil,
    listenerAliveResult: Boolean = false,
    isAliveOverride: Option[Long => Boolean] = None,
    metaRead: () => Option[PidMeta.Meta] = () => None,
    startInstantMs: Long => Option[Long] = _ => None,
    gatewayPortOverride: Option[Int] = Some(18108),
    homeProof: (Long, Option[String]) => nebflow.shared.InstanceScope.HomeProof = sameHomeProof,
    homeSweep: () => List[Long] = () => Nil,
    sweepWaitMs: Long = 0L,
    pidListeningOn: Int => Option[Long] = _ => None,
    pidExistsOverride: Option[Long => ProcessManager.PidExistence] = None,
    hostedAncestors: () => Set[Long] = () => ProcessManager.currentHostedAncestors()
  ): (ProcessManager.StopDeps, Recorder) =
    val rec = new Recorder
    val deps = ProcessManager.StopDeps(
      readCmd = readCmd,
      listeningPortsOf = portsOf,
      listenerAlive = port =>
        rec.probedPorts += port; listenerAliveResult
      ,
      destroy = pid =>
        rec.destroyed += pid; rec.deadPids += pid
      ,
      isRunning = isAliveOverride.getOrElse(pid => !rec.deadPids.contains(pid) && ProcessManager.isRunning(pid)),
      graceTimeoutMs = 0L,
      drainTimeoutMs = 200L,
      pollMs = 0L,
      metaRead = metaRead,
      startInstantMs = startInstantMs,
      gatewayPortOverride = gatewayPortOverride,
      homeProof = homeProof,
      homeSweep = homeSweep,
      sweepWaitMs = sweepWaitMs,
      pidListeningOn = pidListeningOn,
      pidExists = pidExistsOverride.getOrElse(pid => ProcessManager.pidExistence(pid)),
      hostedAncestors = hostedAncestors
    )
    (deps, rec)

  end stubDeps

  private def runStop(
    opts: ProcessManager.StopOptions,
    deps: ProcessManager.StopDeps
  ): ProcessManager.StopOutcome =
    ProcessManager.stopHardened(opts, deps).unsafeRunSync()

  private def selfPid(): Long = java.lang.ProcessHandle.current().pid()

  // ── post-stop sweep (cli-lifecycle round2): same-home stand jars ──────────

  private def launcherOwned(pid: Long): Unit =
    ProcessManager.writePid(pid)
    PidMeta.writeFreshFor(PidMeta.StartedByLauncher, PidMeta.ModeDaemon, pid)

  test("sweep: target stopped but a same-home stand jar survives ⇒ Failed naming its pid, not Stopped") {
    withTempRoot {
      launcherOwned(selfPid())
      val (deps, _) = stubDeps(homeSweep = () => List(4242L))
      runStop(ProcessManager.StopOptions(), deps) match
        case ProcessManager.StopOutcome.Failed(reason) =>
          assert(reason.contains("4242"), reason)
          assert(reason.contains("still running"), reason)
        case other => fail(s"expected Failed with residue pid, got $other")
      assert(os.exists(PathUtil.dataRoot / ".pid"), "residue must preserve the pid file")
      assert(os.exists(PathUtil.dataRoot / ".pid.meta"), "residue must preserve pid metadata")
    }
  }

  test("sweep: nothing left after the stop ⇒ Stopped (unchanged success face)") {
    withTempRoot {
      launcherOwned(selfPid())
      val (deps, _) = stubDeps(homeSweep = () => Nil)
      runStop(ProcessManager.StopOptions(), deps) match
        case ProcessManager.StopOutcome.Stopped(_) => ()
        case other => fail(s"expected Stopped, got $other")
    }
  }

  test("sweep: the stop CLI's own pid is never reported as residue") {
    withTempRoot {
      launcherOwned(selfPid())
      val (deps, _) = stubDeps(homeSweep = () => List(selfPid()))
      runStop(ProcessManager.StopOptions(), deps) match
        case ProcessManager.StopOutcome.Stopped(_) => ()
        case other => fail(s"expected Stopped (self excluded), got $other")
    }
  }

  test("sweep: a jar that exits within the wait budget ⇒ Stopped (poll, not one-shot)") {
    withTempRoot {
      launcherOwned(selfPid())
      var calls = 0
      val (deps, _) = stubDeps(
        homeSweep = () =>
          calls += 1; if calls == 1 then List(4242L) else Nil
        ,
        sweepWaitMs = 2000L
      )
      runStop(ProcessManager.StopOptions(), deps) match
        case ProcessManager.StopOutcome.Stopped(_) => assert(calls >= 2, s"calls=$calls")
        case other => fail(s"expected Stopped after poll, got $other")
    }
  }

  // ── piece 1: identity ──────────────────────────────────────────────────

  test("not running: no pid file ⇒ NotRunning (idempotent, exit 0 face)") {
    withTempRoot {
      val (deps, rec) = stubDeps()
      assertEquals(runStop(ProcessManager.StopOptions(), deps), ProcessManager.StopOutcome.NotRunning)
      assert(rec.destroyed.isEmpty)
    }
  }

  test("not running: stale pid file is cleaned and still NotRunning") {
    withTempRoot {
      ProcessManager.writePid(deadPid())
      val (deps, rec) = stubDeps()
      assertEquals(runStop(ProcessManager.StopOptions(), deps), ProcessManager.StopOutcome.NotRunning)
      assert(!os.exists(PathUtil.dataRoot / ".pid"))
      assert(rec.destroyed.isEmpty)
    }
  }

  // ── pid ledger × port fallback (pid-file 盲停批 2026-12-01 · #3606 阶段二) ──

  test("removePidIfSelf: ledger recording SELF is deleted") {
    withTempRoot {
      ProcessManager.writePid(selfPid())
      ProcessManager.removePidIfSelf(selfPid())
      assert(!os.exists(PathUtil.dataRoot / ".pid"))
    }
  }

  test("removePidIfSelf: FOREIGN or missing ledger is never touched") {
    withTempRoot {
      val foreign = deadPid()
      ProcessManager.writePid(foreign)
      ProcessManager.removePidIfSelf(selfPid())
      assert(os.exists(PathUtil.dataRoot / ".pid"), "foreign record must survive")
      assertEquals(ProcessManager.readPid(), Some(foreign))
    }
  }

  test("ledger verdict: stale record + port served by an unverified listener ⇒ Failed, ledger preserved") {
    withTempRoot {
      ProcessManager.writePid(deadPid())
      val (deps, rec) = stubDeps(
        readCmd = _ => Some("svchost.exe -k netsvcs -p 65001"),
        pidListeningOn = _ => Some(770004L)
      )
      runStop(ProcessManager.StopOptions(), deps) match
        case ProcessManager.StopOutcome.Failed(reason) =>
          assert(reason.contains("18108"), reason)
          assert(reason.contains("cleanup refused"), reason)
          assert(reason.contains("netstat -ano | findstr :18108"), reason)
        case other => fail(s"expected Failed (cleanup refused), got $other")
      assert(os.exists(PathUtil.dataRoot / ".pid"), "live-port suspicion must preserve the ledger")
      assert(rec.destroyed.isEmpty, "no signal on a refused ledger cleanup")
    }
  }

  test("ledger verdict: missing ledger + port listener proves itself ours ⇒ fallback gentle chain stops it") {
    withTempRoot {
      // 台账缺失（.pid 不写），端口反查命中 770003，命令行含 nebflow.Main +
      // 对应 --port ⇒ 兜底 Ours，走既有温和停止链（--force 解未知 owner 门）。
      val (deps, rec) = stubDeps(
        readCmd = _ => Some("java -cp app.jar nebflow.Main start --port 18108"),
        pidListeningOn = _ => Some(770003L)
      )
      runStop(ProcessManager.StopOptions(force = true), deps) match
        case ProcessManager.StopOutcome.Stopped(msg) => assert(msg.contains("770003"), msg)
        case other => fail(s"expected Stopped via port fallback, got $other")
      assert(rec.destroyed.contains(770003L), s"fallback target must be destroyed, got ${rec.destroyed}")
    }
  }

  test("ledger verdict: missing ledger + FOREIGN listener (svchost) ⇒ Refused naming port/pid/ledger, zero destroy") {
    withTempRoot {
      val (deps, rec) = stubDeps(
        readCmd = _ => Some("svchost.exe -k netsvcs -p 65001"),
        pidListeningOn = _ => Some(770001L)
      )
      runStop(ProcessManager.StopOptions(), deps) match
        case ProcessManager.StopOutcome.Refused(reason) =>
          assert(reason.contains("18108"), reason)
          assert(reason.contains("770001"), reason)
          assert(reason.contains("65001"), reason)
          assert(reason.contains("ledger"), reason)
          assert(reason.contains("refusing"), reason)
        case other => fail(s"expected Refused (foreign listener), got $other")
      assert(rec.destroyed.isEmpty, "zero signal against a foreign listener")
    }
  }

  test("ledger verdict: missing ledger + unreadable listener cmdline ⇒ Refused fail-closed, zero destroy") {
    withTempRoot {
      val (deps, rec) = stubDeps(
        readCmd = _ => None,
        pidListeningOn = _ => Some(770002L)
      )
      runStop(ProcessManager.StopOptions(), deps) match
        case ProcessManager.StopOutcome.Refused(reason) =>
          assert(reason.contains("18108"), reason)
          assert(reason.contains("770002"), reason)
          assert(reason.contains("cannot be verified"), reason)
        case other => fail(s"expected Refused (unverifiable listener), got $other")
      assert(rec.destroyed.isEmpty, "fail-closed: no signal when identity cannot be proven")
    }
  }

  test("ledgerVerdict: the six states classify purely") {
    import ProcessManager.LedgerVerdict
    // alive ledger ⇒ Ours (recorded)
    assertEquals(ProcessManager.ledgerVerdict(Some(10L), true, Some(6138), None, None, "r"), LedgerVerdict.Ours(10L))
    // stale + no listener ⇒ CleanableStale
    assertEquals(
      ProcessManager.ledgerVerdict(Some(10L), false, Some(6138), None, None, "r"),
      LedgerVerdict.CleanableStale(10L)
    )
    // stale + foreign listener ⇒ StaleButPortServed (cleanup refused)
    assertEquals(
      ProcessManager.ledgerVerdict(Some(10L), false, Some(6138), Some(11L), Some("svchost.exe"), "r"),
      LedgerVerdict.StaleButPortServed(10L, 6138)
    )
    // stale + verified-ours listener ⇒ Ours(listener)
    assertEquals(
      ProcessManager.ledgerVerdict(Some(10L), false, Some(6138), Some(11L), Some("nebflow.Main --port 6138"), "r"),
      LedgerVerdict.Ours(11L)
    )
    // missing ledger + no listener ⇒ NoListener (真「没在跑」)
    assertEquals(ProcessManager.ledgerVerdict(None, false, Some(6138), None, None, "r"), LedgerVerdict.NoListener)
    // missing ledger + foreign listener ⇒ ForeignListener
    assertEquals(
      ProcessManager.ledgerVerdict(None, false, Some(6138), Some(11L), Some("svchost.exe"), "r"),
      LedgerVerdict.ForeignListener(6138, 11L, "svchost.exe")
    )
    // missing ledger + unreadable listener ⇒ UnverifiedListener
    assertEquals(
      ProcessManager.ledgerVerdict(None, false, Some(6138), Some(11L), None, "r"),
      LedgerVerdict.UnverifiedListener(
        6138,
        11L,
        "command line unreadable (Windows foreign-pid shape or hardened sandbox)"
      )
    )
  }

  // ── 清账闸（2026-12-02 批）：isRunning 假阴性 ≠ 死 ──────────────────────

  test("ledgerVerdict: inaccessible recorded pid (both port shapes) ⇒ LedgerPidInaccessible; Gone/缺省 keeps six-state") {
    import ProcessManager.LedgerVerdict
    // port=None + Inaccessible ⇒ 第七态（12-01/12-02 事故形：受限令牌 + 提权实例）
    assertEquals(
      ProcessManager.ledgerVerdict(Some(10L), false, None, None, None, "r", ProcessManager.PidExistence.Inaccessible),
      LedgerVerdict.LedgerPidInaccessible(10L)
    )
    // listener=None + Inaccessible ⇒ 同样拒绝清账
    assertEquals(
      ProcessManager.ledgerVerdict(
        Some(10L),
        false,
        Some(6138),
        None,
        None,
        "r",
        ProcessManager.PidExistence.Inaccessible
      ),
      LedgerVerdict.LedgerPidInaccessible(10L)
    )
    // Gone（OS 进程表确认不在场）⇒ 旧六态语义保持：清账
    assertEquals(
      ProcessManager.ledgerVerdict(Some(10L), false, Some(6138), None, None, "r", ProcessManager.PidExistence.Gone),
      LedgerVerdict.CleanableStale(10L)
    )
    // 缺省（Accessible）＝ 旧六态语义（既有断言零改动）
    assertEquals(
      ProcessManager.ledgerVerdict(Some(10L), false, Some(6138), None, None, "r"),
      LedgerVerdict.CleanableStale(10L)
    )
  }

  test("clear gate: inaccessible pid ⇒ Refused with elevated message, ledger preserved, zero signal") {
    withTempRoot {
      val pid = deadPid() // 真死 pid；注入面伪造「OS 进程表里有、句柄打不开」
      ProcessManager.writePid(pid)
      val (deps, rec) = stubDeps(
        isAliveOverride = Some(_ => false), // isRunning 假阴性（受限令牌形状）
        pidExistsOverride = Some(_ => ProcessManager.PidExistence.Inaccessible)
      )
      runStop(ProcessManager.StopOptions(), deps) match
        case ProcessManager.StopOutcome.Refused(reason) =>
          assert(reason.contains(pid.toString), reason)
          assert(reason.contains("ELEVATED"), reason)
          assert(reason.contains("ledger"), reason)
        case other => fail(s"expected Refused (elevated), got $other")
      assert(os.exists(PathUtil.dataRoot / ".pid"), "live-but-uninspectable pid must PRESERVE the ledger")
      assert(rec.destroyed.isEmpty, "zero signal on an inaccessible pid")
    }
  }

  test("clear gate: port context missing + inaccessible pid ⇒ Refused (old face deleted the live ledger here)") {
    withTempRoot {
      ProcessManager.writePid(deadPid())
      val (deps, rec) = stubDeps(
        isAliveOverride = Some(_ => false),
        pidExistsOverride = Some(_ => ProcessManager.PidExistence.Inaccessible),
        gatewayPortOverride = None // 端口上下文缺失（旧面在此落 CleanableStale ⇒ 删活账）
      )
      runStop(ProcessManager.StopOptions(), deps) match
        case ProcessManager.StopOutcome.Refused(reason) =>
          assert(reason.contains("ELEVATED"), reason)
        case other => fail(s"expected Refused (elevated, port=None), got $other")
      assert(os.exists(PathUtil.dataRoot / ".pid"), "ledger must survive when the pid cannot be inspected")
      assert(rec.destroyed.isEmpty)
    }
  }

  test("clear gate: provably-dead pid still cleans (Gone ⇒ NotRunning, semantics unchanged)") {
    withTempRoot {
      ProcessManager.writePid(deadPid())
      val (deps, rec) = stubDeps(
        isAliveOverride = Some(_ => false),
        pidExistsOverride = Some(_ => ProcessManager.PidExistence.Gone)
      )
      assertEquals(runStop(ProcessManager.StopOptions(), deps), ProcessManager.StopOutcome.NotRunning)
      assert(!os.exists(PathUtil.dataRoot / ".pid"), "provably dead ⇒ cleanup as before")
      assert(rec.destroyed.isEmpty)
    }
  }

  test("pidExistence real leg: self pid = Accessible; self-spawned exited pid = Gone; pid 4 never Gone") {
    // Windows 实机腿（只读探测：tasklist / /proc）；非 Windows 无 /proc（mac）⇒
    // 如实 SKIP，不假绿。macOS 上 /proc/<pid> 恒不存在 ⇒ Gone 判定不可信。
    assume(
      sys.props.getOrElse("os.name", "").toLowerCase.contains("win") ||
        java.nio.file.Files.exists(java.nio.file.Path.of("/proc")),
      "requires a real OS process probe face (Windows tasklist or Linux /proc)"
    )
    import ProcessManager.PidExistence
    assertEquals(ProcessManager.pidExistence(selfPid()), PidExistence.Accessible, "self pid is alive and openable")
    val gone = deadPid()
    assertEquals(ProcessManager.pidExistence(gone), PidExistence.Gone, "exited pid must be Gone (cleanable)")
    if sys.props.getOrElse("os.name", "").toLowerCase.contains("win") then
      assert(ProcessManager.pidExistence(4L) != PidExistence.Gone, "pid 4 (System) must never be classified Gone")
  }

  test("listenerVerifiedOurs: nebflow.Main + --port spelling or root path verifies; bare/foreign does not") {
    val root = "C:/some/stand-root"
    val p = scala.util.Using.resource(new java.net.ServerSocket(0))(_.getLocalPort)
    val base = "java -cp app.jar nebflow.Main start"
    assert(ProcessManager.listenerVerifiedOurs(s"$base --port $p", Some(p), root))
    assert(ProcessManager.listenerVerifiedOurs(s"$base --port=$p", Some(p), root))
    assert(ProcessManager.listenerVerifiedOurs(s"java -Duser.home=$root -cp app.jar nebflow.Main", Some(p), root))
    assert(!ProcessManager.listenerVerifiedOurs(base, Some(p), root), "no port, no root ⇒ unproven")
    assert(!ProcessManager.listenerVerifiedOurs("svchost.exe -k netsvcs --port 6138", Some(6138), root))
    // 无端口上下文时只剩根路径腿（fail-closed：不因端口缺失而放开 --port 腿）
    assert(!ProcessManager.listenerVerifiedOurs(base, None, root))
  }

  test("foreign pid (sleep-like cmdline) ⇒ Refused with zero destroy") {
    withTempRoot {
      ProcessManager.writePid(selfPid())
      val (deps, rec) = stubDeps(readCmd = _ => Some("sleep 9876"))
      runStop(ProcessManager.StopOptions(), deps) match
        case ProcessManager.StopOutcome.Refused(reason) =>
          assert(reason.contains(s"not a verified ${nebflow.shared.Branding.productName} process"), reason)
          assert(reason.contains("sleep 9876"), reason)
        case other => fail(s"expected Refused, got $other")
      assert(rec.destroyed.isEmpty)
      assert(os.exists(PathUtil.dataRoot / ".pid")) // refused ⇒ nothing cleaned
    }
  }

  test("unreadable command line ⇒ degraded chain runs; no identity proof ⇒ Refused, zero destroy") {
    withTempRoot {
      ProcessManager.writePid(selfPid())
      // stubDeps defaults: no meta, no start instant, no listeners ⇒ every
      // degraded layer fails — the refusal now carries the chain's detail.
      val (deps, rec) = stubDeps(readCmd = _ => None)
      runStop(ProcessManager.StopOptions(), deps) match
        case ProcessManager.StopOutcome.Refused(reason) =>
          assert(reason.contains("command line unreadable"), reason)
          assert(reason.contains("degraded checks"), reason)
        case other => fail(s"expected Refused, got $other")
      assert(rec.destroyed.isEmpty)
    }
  }

  // ── 8080/8097 hard gate (above --force) ────────────────────────────────

  test("dev-host target on 8080 (GatewayMain cmdline) ⇒ Refused, --force does not bypass, zero destroy") {
    withTempRoot {
      ProcessManager.writePid(selfPid())
      var sweeps = 0
      val (deps, rec) = stubDeps(
        readCmd = _ => Some(SbtDevCmd),
        portsOf = _ => List(8080),
        homeSweep = () =>
          sweeps += 1; Nil
      )
      runStop(ProcessManager.StopOptions(force = true), deps) match
        case ProcessManager.StopOutcome.Refused(reason) =>
          assert(reason.contains("8080"), reason)
          assert(reason.contains("not bypassable"), reason)
        case other => fail(s"expected Refused, got $other")
      assert(rec.destroyed.isEmpty)
      assertEquals(sweeps, 0, "hard gate must skip the post-stop sweep")
      assert(os.exists(PathUtil.dataRoot / ".pid"), "hard gate must retain the pid file")
    }
  }

  test("dev-host target on 8097 (assembly jar from /target/) ⇒ Refused even with --force --tree") {
    withTempRoot {
      ProcessManager.writePid(selfPid())
      val (deps, rec) = stubDeps(readCmd = _ => Some(TargetJarCmd), portsOf = _ => List(8097))
      val out = runStop(ProcessManager.StopOptions(force = true, tree = true), deps)
      assert(out.isInstanceOf[ProcessManager.StopOutcome.Refused])
      assert(rec.destroyed.isEmpty)
    }
  }

  // ── hard-gate boundary pins (plan §3.2 R2-5 ruling — review 2026-10-10) ─
  //
  // The gate is DOUBLE-conditioned by design (spec §4.4 :227 / plan R2-5):
  // protected port ∧ dev-host command line. The two pins below make the
  // ruled tradeoff executable instead of silent — they are boundary
  // documentation, not an endorsement; the absolute-red-line question
  // ("never stop ANY nebflow on 8080/8097") is an upper-layer ruling,
  // because absolute gating would permanently brick `nebflow stop` for the
  // legitimate bare-jar default-port install form (GatewayConfig default
  // port IS 8080; `java -jar nebflow.jar start` is an install form listed
  // in StaleProcessGuard's compatibility table).

  test("boundary pin: product-form instance on 8080 without dev-host markers is not hard-gated") {
    withTempRoot {
      val pid = selfPid()
      ProcessManager.writePid(pid)
      PidMeta.writeFreshFor(PidMeta.StartedByLauncher, PidMeta.ModeDaemon, pid)
      val productCmd = "java -jar /Users/x/.local/bin/nebflow.jar start --port 8080" // no /target/, no GatewayMain
      val (deps, rec) = stubDeps(readCmd = _ => Some(productCmd), portsOf = _ => List(8080))
      val out = runStop(ProcessManager.StopOptions(), deps)
      assert(out.isInstanceOf[ProcessManager.StopOutcome.Stopped], out.toString)
      assert(rec.destroyed.toList == List(pid))
    }
  }

  test("boundary pin: lsof unavailable (port probe fails open) does not block a dev-host-form stop") {
    withTempRoot {
      val pid = selfPid()
      ProcessManager.writePid(pid)
      PidMeta.writeFreshFor(PidMeta.StartedByLauncher, PidMeta.ModeDaemon, pid)
      val (deps, rec) = stubDeps(readCmd = _ => Some(SbtDevCmd), portsOf = _ => Nil) // lsof missing ⇒ Nil
      val out = runStop(ProcessManager.StopOptions(), deps)
      assert(out.isInstanceOf[ProcessManager.StopOutcome.Stopped], out.toString)
      assert(rec.destroyed.toList == List(pid))
    }
  }

  test("same dev-host cmdline on an isolated port is NOT hard-gated (double condition)") {
    withTempRoot {
      val pid = selfPid()
      ProcessManager.writePid(pid)
      PidMeta.writeFreshFor(PidMeta.StartedByLauncher, PidMeta.ModeDaemon, pid)
      val (deps, rec) = stubDeps(readCmd = _ => Some(TargetJarCmd), portsOf = _ => List(8110))
      val out = runStop(ProcessManager.StopOptions(), deps)
      assert(out.isInstanceOf[ProcessManager.StopOutcome.Stopped], out.toString)
      assert(rec.destroyed.toList == List(pid))
    }
  }

  // ── piece 2: ownership gate ────────────────────────────────────────────

  test("meta=sbt ⇒ default Refused (sbt owns the process)") {
    withTempRoot {
      ProcessManager.writePid(selfPid())
      os.write.over(PathUtil.dataRoot / ".pid.meta", """{"startedBy":"sbt","mode":"foreground"}""")
      val (deps, rec) = stubDeps()
      runStop(ProcessManager.StopOptions(), deps) match
        case ProcessManager.StopOutcome.Refused(reason) =>
          assert(reason.contains("sbt"), reason)
          assert(reason.contains("--tree"), reason)
        case other => fail(s"expected Refused, got $other")
      assert(rec.destroyed.isEmpty)
    }
  }

  test("meta=restart-script ⇒ default Refused") {
    withTempRoot {
      ProcessManager.writePid(selfPid())
      os.write.over(PathUtil.dataRoot / ".pid.meta", """{"startedBy":"restart-script"}""")
      val (deps, rec) = stubDeps()
      val out = runStop(ProcessManager.StopOptions(), deps)
      assert(out.isInstanceOf[ProcessManager.StopOutcome.Refused])
      assert(rec.destroyed.isEmpty)
    }
  }

  test("no meta ⇒ unknown owner ⇒ default Refused; --force unlocks the stop") {
    withTempRoot {
      val pid = selfPid()
      ProcessManager.writePid(pid)
      val (deps, rec) = stubDeps()
      assert(runStop(ProcessManager.StopOptions(), deps).isInstanceOf[ProcessManager.StopOutcome.Refused])
      assert(rec.destroyed.isEmpty)
      // --force skips ONLY the ownership gate — the stop now proceeds
      val (deps2, rec2) = stubDeps()
      assert(runStop(ProcessManager.StopOptions(force = true), deps2).isInstanceOf[ProcessManager.StopOutcome.Stopped])
      assert(rec2.destroyed.toList == List(pid))
    }
  }

  // ── happy path (launcher-owned) ────────────────────────────────────────

  test("launcher-owned instance stops cleanly and .pid + .pid.meta are both removed") {
    withTempRoot {
      val pid = selfPid()
      ProcessManager.writePid(pid)
      PidMeta.writeFreshFor(PidMeta.StartedByLauncher, PidMeta.ModeDaemon, pid)
      val (deps, rec) = stubDeps()
      runStop(ProcessManager.StopOptions(), deps) match
        case ProcessManager.StopOutcome.Stopped(msg) =>
          assert(msg.contains("stopped"), msg)
        case other => fail(s"expected Stopped, got $other")
      assertEquals(rec.destroyed.toList, List(pid))
      assert(!os.exists(PathUtil.dataRoot / ".pid"))
      assert(!os.exists(PathUtil.dataRoot / ".pid.meta"))
    }
  }

  test("process not exiting after graceful stop ⇒ Failed and remains untouched by force escalation") {
    withTempRoot {
      val pid = selfPid()
      ProcessManager.writePid(pid)
      PidMeta.writeFreshFor(PidMeta.StartedByLauncher, PidMeta.ModeDaemon, pid)
      var portReads = 0
      var sweeps = 0
      val (deps, rec) = stubDeps(
        isAliveOverride = Some(_ => true),
        portsOf = _ =>
          portReads += 1; Nil
        ,
        homeSweep = () =>
          sweeps += 1; Nil
      )
      runStop(ProcessManager.StopOptions(), deps) match
        case ProcessManager.StopOutcome.Failed(reason) => assert(reason.contains("did not exit"), reason)
        case other => fail(s"expected Failed, got $other")
      assertEquals(rec.destroyed.toList, List(pid))
      assertEquals(portReads, 1, "failed stop must skip post-stop port confirmation")
      assertEquals(sweeps, 0, "failed stop must skip residue sweep")
      assert(os.exists(PathUtil.dataRoot / ".pid"))
      assert(os.exists(PathUtil.dataRoot / ".pid.meta"))
    }
  }

  // ── piece 3: port source = target pid's own listeners (F-3) ────────────

  test("port confirmation polls the TARGET's ports (8110), never the caller's 8080") {
    withTempRoot {
      val pid = selfPid()
      ProcessManager.writePid(pid)
      PidMeta.writeFreshFor(PidMeta.StartedByLauncher, PidMeta.ModeDaemon, pid)
      // ports still reported after death (stub) ⇒ piece 3 must poll THEM
      val (deps, rec) = stubDeps(portsOf = _ => List(8110))
      val out = runStop(ProcessManager.StopOptions(), deps)
      assert(out.isInstanceOf[ProcessManager.StopOutcome.Stopped], out.toString)
      assert(rec.probedPorts.nonEmpty && rec.probedPorts.forall(_ == 8110), rec.probedPorts.toString)
      assert(!rec.probedPorts.contains(8080))
    }
  }

  test("port still served after death past the drain budget ⇒ Failed") {
    withTempRoot {
      val pid = selfPid()
      ProcessManager.writePid(pid)
      PidMeta.writeFreshFor(PidMeta.StartedByLauncher, PidMeta.ModeDaemon, pid)
      var sweeps = 0
      val (deps, rec) = stubDeps(
        portsOf = _ => List(8110),
        listenerAliveResult = true, // never releases
        homeSweep = () =>
          sweeps += 1; Nil
      )
      val out = runStop(ProcessManager.StopOptions(), deps.copy(drainTimeoutMs = 0L))
      assert(out.isInstanceOf[ProcessManager.StopOutcome.Failed], out.toString)
      assert(rec.probedPorts.contains(8110))
      assertEquals(sweeps, 0, "busy port must skip residue sweep")
      assert(os.exists(PathUtil.dataRoot / ".pid"))
      assert(os.exists(PathUtil.dataRoot / ".pid.meta"))
    }
  }

  // ── degraded identity chain (新设备首用批 2026-10-22 §1b) ──────────────
  //
  // Windows JDKs return an EMPTY command line for every process the JVM did
  // not spawn (measured: Temurin 21 on the author's Windows machine — the
  // `stand start` daemon child is always such a process to a later
  // `stand stop` JVM). The chain only passes on (A) pid-meta + start-time
  // match or (B) a same-source port-listener proof; a READABLE foreign
  // command line still refuses exactly as before (spec above).

  test("degraded layer A: launcher meta + start-time match ⇒ Stopped, layer named") {
    withTempRoot {
      val pid = selfPid()
      ProcessManager.writePid(pid)
      // Real meta on disk (startedAt = now, pid = pid, startedBy = launcher);
      // metaRead points at the real file (the default stub ignores disk).
      PidMeta.writeFreshFor(PidMeta.StartedByLauncher, PidMeta.ModeDaemon, pid)
      val (deps, rec) = stubDeps(
        readCmd = _ => None,
        startInstantMs = _ => Some(System.currentTimeMillis()), // matches meta.startedAt
        metaRead = () => PidMeta.read()
      )
      runStop(ProcessManager.StopOptions(), deps) match
        case ProcessManager.StopOutcome.Stopped(msg) =>
          assert(msg.contains("identity via degraded chain"), msg)
          assert(msg.contains("pid-meta + start-time match"), msg)
        case other => fail(s"expected Stopped, got $other")
      assertEquals(rec.destroyed.toList, List(pid))
      assert(!os.exists(PathUtil.dataRoot / ".pid"))
      assert(!os.exists(PathUtil.dataRoot / ".pid.meta"))
    }
  }

  test("degraded layer B: port-only proof does NOT unlock the ownership gate; --force completes") {
    withTempRoot {
      val pid = selfPid()
      ProcessManager.writePid(pid)
      val (deps, rec) = stubDeps(
        readCmd = _ => None,
        portsOf = _ => List(18108), // stub's gatewayPortOverride default
        metaRead = () => None
      )
      // Default: layer B passes identity, but the ownership gate (real meta
      // absent ⇒ unknown owner) still refuses — B is weaker evidence than A
      // (no launcher-written meta backing), by-design conservative.
      runStop(ProcessManager.StopOptions(), deps) match
        case ProcessManager.StopOutcome.Refused(reason) =>
          assert(reason.contains("ownership is unknown"), reason)
        case other => fail(s"expected Refused, got $other")
      assert(rec.destroyed.isEmpty)
      // --force skips ONLY the ownership gate — the stop now completes and
      // the declaration names the port layer.
      val (deps2, rec2) = stubDeps(
        readCmd = _ => None,
        portsOf = _ => List(18108),
        metaRead = () => None
      )
      runStop(ProcessManager.StopOptions(force = true), deps2) match
        case ProcessManager.StopOutcome.Stopped(msg) =>
          assert(msg.contains("identity via degraded chain"), msg)
          assert(msg.contains("port listener (same source as pid)"), msg)
        case other => fail(s"expected Stopped, got $other")
      assertEquals(rec2.destroyed.toList, List(pid))
    }
  }

  test("degraded layer A refuses on pid mismatch; no port proof ⇒ Refused with detail, zero destroy") {
    withTempRoot {
      ProcessManager.writePid(selfPid())
      val nowIso = java.time.Instant.ofEpochMilli(System.currentTimeMillis()).toString
      val (deps, rec) = stubDeps(
        readCmd = _ => None,
        metaRead = () =>
          Some(
            PidMeta.Meta(
              startedBy = PidMeta.StartedByLauncher,
              mode = Some(PidMeta.ModeDaemon),
              startedAt = Some(nowIso),
              pid = Some(999999L), // names ANOTHER pid
              cmdlineSha256 = None,
              cmdline = None
            )
          ),
        startInstantMs = _ => Some(System.currentTimeMillis()),
        portsOf = _ => Nil
      )
      runStop(ProcessManager.StopOptions(), deps) match
        case ProcessManager.StopOutcome.Refused(reason) =>
          assert(reason.contains("names pid 999999"), reason)
          assert(reason.contains("degraded checks"), reason)
        case other => fail(s"expected Refused, got $other")
      assert(rec.destroyed.isEmpty)
    }
  }

  test("degraded layer A refuses on start-time skew (pid reuse); layer B needs the port ⇒ Refused") {
    withTempRoot {
      val pid = selfPid()
      ProcessManager.writePid(pid)
      val twoHoursAgo = java.time.Instant.ofEpochMilli(System.currentTimeMillis() - 7_200_000L).toString
      val (deps, rec) = stubDeps(
        readCmd = _ => None,
        metaRead = () =>
          Some(
            PidMeta.Meta(
              startedBy = PidMeta.StartedByLauncher,
              mode = Some(PidMeta.ModeDaemon),
              startedAt = Some(twoHoursAgo), // meta written ≫ 10 min before the live start instant
              pid = Some(pid),
              cmdlineSha256 = None,
              cmdline = None
            )
          ),
        startInstantMs = _ => Some(System.currentTimeMillis()),
        portsOf = _ => Nil
      )
      runStop(ProcessManager.StopOptions(), deps) match
        case ProcessManager.StopOutcome.Refused(reason) =>
          assert(reason.contains("no pid-meta/start-time identity"), reason)
        case other => fail(s"expected Refused, got $other")
      assert(rec.destroyed.isEmpty)
    }
  }

  test("degraded: meta=sbt NEVER passes layer A even with matching pid+time ⇒ Refused") {
    withTempRoot {
      val pid = selfPid()
      ProcessManager.writePid(pid)
      val nowIso = java.time.Instant.ofEpochMilli(System.currentTimeMillis()).toString
      val (deps, rec) = stubDeps(
        readCmd = _ => None,
        metaRead = () =>
          Some(
            PidMeta.Meta(
              startedBy = PidMeta.StartedBySbt,
              mode = Some(PidMeta.ModeForeground),
              startedAt = Some(nowIso),
              pid = Some(pid),
              cmdlineSha256 = None,
              cmdline = None
            )
          ),
        startInstantMs = _ => Some(System.currentTimeMillis()),
        portsOf = _ => Nil
      )
      runStop(ProcessManager.StopOptions(), deps) match
        case ProcessManager.StopOutcome.Refused(reason) =>
          assert(reason.contains("startedBy=sbt"), reason)
          assert(reason.contains("degraded checks"), reason)
        case other => fail(s"expected Refused, got $other")
      assert(rec.destroyed.isEmpty)
    }
  }

  test("degraded layer B refuses a protected port (8080): dev-host gate unevaluable ⇒ Refused") {
    withTempRoot {
      val pid = selfPid()
      ProcessManager.writePid(pid)
      val (deps, rec) = stubDeps(
        readCmd = _ => None,
        portsOf = _ => List(8080),
        metaRead = () => None,
        gatewayPortOverride = Some(8080)
      )
      runStop(ProcessManager.StopOptions(), deps) match
        case ProcessManager.StopOutcome.Refused(reason) =>
          assert(reason.contains("protected port (8080)"), reason)
          assert(reason.contains("dev-host gate cannot be evaluated"), reason)
        case other => fail(s"expected Refused, got $other")
      assert(rec.destroyed.isEmpty)
    }
  }

  test("degraded layer A pass does NOT unlock the ownership gate (restart-script meta ⇒ still Refused)") {
    withTempRoot {
      val pid = selfPid()
      ProcessManager.writePid(pid)
      PidMeta.writeFreshFor(PidMeta.StartedByRestartScript, PidMeta.ModeDaemon, pid)
      val (deps, rec) = stubDeps(
        readCmd = _ => None,
        startInstantMs = _ => Some(System.currentTimeMillis()),
        metaRead = () => PidMeta.read()
      )
      runStop(ProcessManager.StopOptions(), deps) match
        case ProcessManager.StopOutcome.Refused(reason) =>
          assert(reason.contains("restart.sh"), reason) // piece 2 hint, unchanged face
        case other => fail(s"expected Refused, got $other")
      assert(rec.destroyed.isEmpty)
    }
  }

  // ── --tree (R2-7) ──────────────────────────────────────────────────────

  test("--tree with no sbt ancestor degrades to a single-process stop with declaration") {
    withTempRoot {
      val pid = selfPid()
      ProcessManager.writePid(pid)
      os.write.over(PathUtil.dataRoot / ".pid.meta", """{"startedBy":"sbt"}""")
      // readCmd: nebflow cmdline for EVERY pid — no sbt marker in the chain
      val (deps, rec) = stubDeps()
      runStop(ProcessManager.StopOptions(tree = true), deps) match
        case ProcessManager.StopOutcome.Stopped(msg) =>
          assert(msg.contains("no sbt ancestor"), msg)
          assert(msg.contains("single process"), msg)
        case other => fail(s"expected Stopped, got $other")
      assertEquals(rec.destroyed.toList, List(pid)) // exactly the single pid
    }
  }

  test("treeKillSet: sbt root found ⇒ chain + descendants, verified, top-down") {
    val chain = List(100L, 90L, 80L) // pid-first upward
    val readCmd: Long => Option[String] = {
      case 90 => Some("java -jar sbt-launch.jar run")
      case 80 => Some("zsh -l")
      case 100 => Some(NebCmd)
      case 101 => Some(NebCmd)
      case 91 => Some("java -jar sbt-launch.jar")
      case 92 => Some(NebCmd)
    }
    val descendants: Long => List[Long] = {
      case 100 => List(101L)
      case 90 => List(91L, 92L)
      case _ => Nil
    }
    assertEquals(ProcessManager.sbtRootFromChain(chain, readCmd), Some(90L))
    ProcessManager.treeKillSet(chain, Some(90L), descendants, readCmd) match
      case Right(targets) =>
        // subchain pid..root = [100, 90]; members + descendants = 100, 90, 101, 91, 92
        // (80 sits ABOVE the sbt root — outside the managed tree)
        assertEquals(targets.toSet, Set(90L, 91L, 92L, 100L, 101L))
        // top-down: root side first (90 before its child 100)
        assert(targets.indexOf(90L) < targets.indexOf(100L), targets.toString)
      case Left(e) => fail(s"unexpected refusal: $e")
  }

  test("treeKillSet: unverified member refuses the whole tree") {
    val chain = List(100L, 90L)
    val readCmd: Long => Option[String] = {
      case 90 => Some("java -jar sbt-launch.jar")
      case 100 => Some(NebCmd)
      case 91 => Some("python3 -m http.server") // foreign descendant
    }
    ProcessManager.treeKillSet(chain, Some(90L), _ => List(91L), readCmd) match
      case Left(refusal) => assert(refusal.contains("91"), refusal)
      case Right(ts) => fail(s"expected refusal, got $ts")
  }

  test("treeKillSet: no sbt root ⇒ single pid") {
    val readCmd: Long => Option[String] = _ => Some(NebCmd)
    assertEquals(
      ProcessManager.treeKillSet(List(100L, 90L), None, _ => Nil, readCmd),
      Right(List(100L))
    )
  }

  // ── hosted-tree suicide guard (2026-12-06 crash fix) ───────────────────

  test(
    "hosted-tree suicide guard: target pid is an ancestor of current process ⇒ Refused, zero signals, .pid & watchdog-paused untouched"
  ) {
    import scala.jdk.OptionConverters.*
    val ancestorPid = java.lang.ProcessHandle.current().parent().toScala.map(_.pid()).getOrElse {
      fail("expected current test JVM to have a parent process")
    }
    withTempRoot {
      launcherOwned(ancestorPid)
      val (deps, rec) = stubDeps()
      runStop(ProcessManager.StopOptions(force = true), deps) match
        case ProcessManager.StopOutcome.Refused(reason) =>
          assert(reason.contains("HOST-TREE-SUICIDE-REFUSED"), reason)
          assert(reason.contains(ancestorPid.toString), reason)
        case other => fail(s"expected Refused(HOST-TREE-SUICIDE-REFUSED), got $other")
      assertEquals(rec.destroyed.toList, Nil)
      assert(os.exists(PathUtil.dataRoot / ".pid"), ".pid must remain untouched on refusal")
      assert(
        !os.exists(nebflow.core.GuardPlan.pauseFlagPath(PathUtil.dataRoot)),
        "watchdog-paused must NOT be created on refusal"
      )
    }
  }

  test(
    "hosted-tree suicide guard: injected STAND_HOST_PID / hostedAncestors refuses even with --force and unread cmdline"
  ) {
    withTempRoot {
      launcherOwned(selfPid())
      val (deps, rec) = stubDeps(
        readCmd = _ => None,
        metaRead = () => PidMeta.read(),
        startInstantMs = pid => ProcessManager.processStartInstantMs(pid),
        hostedAncestors = () => Set(selfPid())
      )
      runStop(ProcessManager.StopOptions(force = true, tree = true), deps) match
        case ProcessManager.StopOutcome.Refused(reason) =>
          assert(reason.contains("HOST-TREE-SUICIDE-REFUSED"), reason)
          assert(reason.contains("stand restart"), reason)
        case other => fail(s"expected Refused(HOST-TREE-SUICIDE-REFUSED), got $other")
      assertEquals(rec.destroyed.toList, Nil)
      assert(os.exists(PathUtil.dataRoot / ".pid"), ".pid must remain untouched")
      assert(!os.exists(nebflow.core.GuardPlan.pauseFlagPath(PathUtil.dataRoot)), "watchdog-paused must NOT be created")
    }
  }

  test("hostedSelfRefusal: catches any tree member hitting hostedPids and passes disjoint targets") {
    val hit = ProcessManager.hostedSelfRefusal(List(100L, 200L, 300L), Set(200L))
    assert(hit.exists(_.contains("200")), s"expected refusal naming 200, got $hit")
    assertEquals(ProcessManager.hostedSelfRefusal(List(100L, 300L), Set(200L)), None)
  }

  test("hosted-tree suicide guard: disjoint target pid (e.g. isolated canary) proceeds normally") {
    withTempRoot {
      launcherOwned(selfPid())
      val (deps, rec) = stubDeps(hostedAncestors = () => Set(99999999L))
      runStop(ProcessManager.StopOptions(), deps) match
        case ProcessManager.StopOutcome.Stopped(_) => ()
        case other => fail(s"expected Stopped for disjoint target, got $other")
      assertEquals(rec.destroyed.toList, List(selfPid()))
    }
  }

  // ── unknown ownership fallback for verified same-home --daemon-child ───

  test("no meta (unknown owner) + same-home --daemon-child cmdline ⇒ Stopped without --force") {
    withTempRoot {
      val pid = selfPid()
      ProcessManager.writePid(pid)
      val daemonCmd =
        s"java -cp /opt/stand/bin/stand-assembly-2026.12.02-beta.2.jar nebflow.Main --home ${PathUtil.dataRoot} --port 6138 --daemon-child"
      val (deps, rec) = stubDeps(readCmd = _ => Some(daemonCmd))
      runStop(ProcessManager.StopOptions(), deps) match
        case ProcessManager.StopOutcome.Stopped(_) => ()
        case other => fail(s"expected Stopped for verified same-home --daemon-child, got $other")
      assertEquals(rec.destroyed.toList, List(pid))
    }
  }

  test("meta=sbt + --daemon-child cmdline ⇒ still Refused without --force/--tree") {
    withTempRoot {
      val pid = selfPid()
      ProcessManager.writePid(pid)
      os.write.over(PathUtil.dataRoot / ".pid.meta", """{"startedBy":"sbt","mode":"foreground"}""")
      val daemonCmd =
        s"java -cp /opt/stand/bin/stand-assembly-2026.12.02-beta.2.jar nebflow.Main --home ${PathUtil.dataRoot} --port 6138 --daemon-child"
      val (deps, rec) = stubDeps(readCmd = _ => Some(daemonCmd))
      val out = runStop(ProcessManager.StopOptions(), deps)
      assert(out.isInstanceOf[ProcessManager.StopOutcome.Refused], out.toString)
      assert(rec.destroyed.isEmpty)
    }
  }

end ProcessManagerSpec
