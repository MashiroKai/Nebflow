package nebflow.social

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import io.circe.Json
import munit.CatsEffectSuite
import nebflow.bridge.BridgeContext
import nebflow.core.InstallLayout
import nebflow.shared.SessionMeta

import java.nio.file.Files

import scala.concurrent.duration.*

/**
 * Offline regression spec for the weixin sidecar supervisor (A2 wxsupervisor
 * batch, 2026-12-01). Deliberately NO network, NO real process, NO credential:
 * the judgment/backoff/env/lock decisions are driven through injected seams
 * (the repo's offline discipline, same shape as WeixinIlinkBridgeSpec).
 *
 * RED-FIRST (task brief): the judgment seams below went red against a neutered
 * implementation (decide stubbed to always-Adopt, backoff collapsed to a
 * constant) before the real branches landed — the red witness lives in the
 * red commit on `feat/weixin-sidecar-supervisor`.
 *
 * Pinned here: the three-branch judgment (adopt/spawn/no-force-kill), the
 * backoff curve and its window + healthy reset, the single-instance lock
 * (per data root + port), the §五 env matrix (forbidden keys pinned empty,
 * OPENCLAW/CLAWDBOT absent, test-isolation override), the ingress URL derived
 * from the engine's OWN gateway port (never the 6138 literal), resolution
 * stand-downs, failure isolation, and the token-before-shim wiring order.
 */
class WeixinSidecarSupervisorSpec extends CatsEffectSuite:

  private def tmpRoot(): os.Path = os.temp.dir(prefix = "nb-weixin-sidecar-sup-")

  private def cfg(
    root: os.Path = tmpRoot(),
    port: Int = 18787,
    gatewayPort: Int = 16138,
    stateDirOverride: Option[os.Path] = None
  ): WeixinSidecarSupervisor.Config =
    WeixinSidecarSupervisor.Config(
      port = port,
      gatewayPort = gatewayPort,
      tokenFile = root / "secrets" / "weixin-ilink-ingress-token",
      home = root,
      nodeBin = "node",
      shimScript = root / "tools" / "weixin-sidecar" / "shim.mjs",
      logDir = root / "logs" / "weixin-sidecar",
      stateDirOverride = stateDirOverride
    )

  /** Recording deps: fixed probe answers, counted spawner, variable clock. */
  private final class RecDeps(
    listening: => Boolean,
    healthy: => Boolean,
    var nowMs: Long = 100000L
  ):

    val spawnCalls: scala.collection.mutable.ListBuffer[WeixinSidecarSupervisor.Config] =
      scala.collection.mutable.ListBuffer.empty
    var failSpawner: Option[String] = None

    val deps: WeixinSidecarSupervisor.Deps = WeixinSidecarSupervisor.Deps(
      portProbe = _ => listening,
      healthProbe = _ => healthy,
      spawner = c =>
        failSpawner match
          case Some(r) => Left(r)
          case None =>
            spawnCalls += c
            Right(4242L + spawnCalls.size)
      ,
      clock = () => nowMs,
      sleeper = _ => ()
    )

  private val fresh = WeixinSidecarSupervisor.TickState(0, 0L, warned = false)

  test("SC-PID1 valid PID record is reclaimed only when PID and command line both match") {
    val c = cfg()
    val rec = WeixinSidecarSupervisor.PidRecord(4242L, 1234L, WeixinSidecarSupervisor.commandLineSummary(c))
    assert(WeixinSidecarSupervisor.validateClaim(c, rec, (_, _) => true))
    assertEquals(WeixinSidecarSupervisor.writePidRecord(c, rec), Right(()))
    val d = RecDeps(listening = true, healthy = true)
    val (_, decision, _) = WeixinSidecarSupervisor.tick(c, fresh, 2000L, d.deps.copy(processMatches = (_, _) => true))
    assertEquals(decision, WeixinSidecarSupervisor.Adopted: WeixinSidecarSupervisor.Decision)
    assertEquals(d.spawnCalls.size, 0)
    assert(!WeixinSidecarSupervisor.validateClaim(c, rec.copy(pid = 0L), (_, _) => true))
    assert(!WeixinSidecarSupervisor.validateClaim(c, rec, (_, _) => false))
  }

  test("SC-PID2 dead recorded PID is discarded and a fresh shim is spawned") {
    val c = cfg()
    val rec = WeixinSidecarSupervisor.PidRecord(4242L, 1234L, WeixinSidecarSupervisor.commandLineSummary(c))
    assertEquals(WeixinSidecarSupervisor.writePidRecord(c, rec), Right(()))
    val d = RecDeps(listening = false, healthy = false)
    val deps = d.deps.copy(processMatches = (_, _) => false)
    val (_, decision, _) = WeixinSidecarSupervisor.tick(c, fresh, 1000L, deps)
    assertEquals(decision, WeixinSidecarSupervisor.Spawned(4243L): WeixinSidecarSupervisor.Decision)
    assertEquals(WeixinSidecarSupervisor.readPidRecord(c).map(_.pid), Some(4243L))
  }

  test("SC-PID3 reused PID with a different command is never claimed") {
    val c = cfg()
    val rec = WeixinSidecarSupervisor.PidRecord(4242L, 1234L, WeixinSidecarSupervisor.commandLineSummary(c))
    assert(!WeixinSidecarSupervisor.validateClaim(c, rec.copy(commandLine = "other.exe"), (_, _) => true))
    assertEquals(WeixinSidecarSupervisor.writePidRecord(c, rec), Right(()))
    val d = RecDeps(listening = false, healthy = false)
    val deps = d.deps.copy(processMatches = (_, _) => false)
    val (_, decision, _) = WeixinSidecarSupervisor.tick(c, fresh, 1000L, deps)
    assertEquals(decision, WeixinSidecarSupervisor.Spawned(4243L): WeixinSidecarSupervisor.Decision)
    assertEquals(WeixinSidecarSupervisor.readPidRecord(c).map(_.pid), Some(4243L))
  }

  // ───────────────── 判据三分支 (ruling ①) ─────────────────

  test("SC-D1 LISTEN + healthz ok ⇒ Adopted: monitor only, the spawner is never invoked") {
    val c = cfg()
    val d = RecDeps(listening = true, healthy = true)
    val (st2, dec, line) = WeixinSidecarSupervisor.tick(c, fresh, 1000L, d.deps)
    assertEquals(dec, WeixinSidecarSupervisor.Adopted: WeixinSidecarSupervisor.Decision)
    assertEquals(d.spawnCalls.size, 0) // adopt-first, never spawn
    assertEquals(st2, WeixinSidecarSupervisor.TickState(0, 0L, warned = false))
    assert(line.exists(_.contains("adopted")))
    assert(line.forall(!_.toLowerCase.contains("token value"))) // zero secret shape
  }

  test("SC-D2 no LISTEN ⇒ Spawned once per backoff window, attempt/nextSpawnAt advance") {
    val c = cfg()
    val d = RecDeps(listening = false, healthy = false)
    val (st2, dec, line) = WeixinSidecarSupervisor.tick(c, fresh, 1000L, d.deps)
    assertEquals(dec, WeixinSidecarSupervisor.Spawned(4243L): WeixinSidecarSupervisor.Decision)
    assertEquals(d.spawnCalls.size, 1)
    assertEquals(d.spawnCalls.head, c)
    assertEquals(st2.attempt, 1)
    assertEquals(st2.nextSpawnAt, 1000L + WeixinSidecarSupervisor.backoffDelay(1).toMillis)
    assert(line.exists(_.contains("spawned shim")))
  }

  test("SC-D3 LISTEN but healthz NOT ok ⇒ Warn once, NO spawn, NO kill (no-force-kill policy)") {
    val c = cfg()
    val d = RecDeps(listening = true, healthy = false)
    val (st2, dec, line) = WeixinSidecarSupervisor.tick(c, fresh, 1000L, d.deps)
    assertEquals(dec, WeixinSidecarSupervisor.WarnedUnhealthy: WeixinSidecarSupervisor.Decision)
    assertEquals(d.spawnCalls.size, 0) // a wedged listener is not ours to terminate
    assert(line.exists(_.contains("no-force-kill")))
    // rate-limited: the second tick of the same episode is silent
    val (st3, dec2, line2) = WeixinSidecarSupervisor.tick(c, st2, 6000L, d.deps)
    assertEquals(dec2, WeixinSidecarSupervisor.WarnedUnhealthy: WeixinSidecarSupervisor.Decision)
    assertEquals(line2, None)
    assertEquals(st3.warned, true)
  }

  // ───────────────── 退避曲线 (死后退避补起) ─────────────────

  test("SC-B1 backoff curve: 5s ×2 growth capped at 5min") {
    val expected = List(5L, 10L, 20L, 40L, 80L, 160L, 300L, 300L).map(_.seconds)
    val got = (1 to 8).map(a => WeixinSidecarSupervisor.backoffDelay(a))
    assertEquals(got.toList, expected.toList)
    assertEquals(WeixinSidecarSupervisor.backoffDelay(50), WeixinSidecarSupervisor.BackoffCap)
  }

  test("SC-B2 backoff window: a tick inside the window defers; past it a second spawn advances the curve") {
    val c = cfg()
    val d = RecDeps(listening = false, healthy = false)
    // t=1000: first spawn — attempt 1, window = 1000 + backoff(1)=5s → 6000
    val (st1, dec1, _) = WeixinSidecarSupervisor.tick(c, fresh, 1000L, d.deps)
    assertEquals(dec1, WeixinSidecarSupervisor.Spawned(4243L): WeixinSidecarSupervisor.Decision)
    // t=4000 < 6000: deferred, NO second spawn, no state change
    val (st2, dec2, line2) = WeixinSidecarSupervisor.tick(c, st1, 4000L, d.deps)
    assertEquals(dec2, WeixinSidecarSupervisor.DeferredBackoff: WeixinSidecarSupervisor.Decision)
    assertEquals(d.spawnCalls.size, 1)
    assertEquals(st2, st1)
    // t=6000 >= 6000: second spawn — attempt 2, window = +10s → 16000
    val (st3, dec3, _) = WeixinSidecarSupervisor.tick(c, st2, 6000L, d.deps)
    assertEquals(dec3, WeixinSidecarSupervisor.Spawned(4244L): WeixinSidecarSupervisor.Decision)
    assertEquals(st3.attempt, 2)
    assertEquals(st3.nextSpawnAt, 6000L + WeixinSidecarSupervisor.backoffDelay(2).toMillis)
    assertEquals(d.spawnCalls.size, 2)
    assert(line2.isEmpty)
  }

  test("SC-B3 one healthy observation resets the backoff debt (attempt=0, window open)") {
    val c = cfg()
    val d = RecDeps(listening = false, healthy = false)
    val (st1, _, _) = WeixinSidecarSupervisor.tick(c, fresh, 1000L, d.deps)
    assertEquals(st1.attempt, 1)
    val healthyDeps = RecDeps(listening = true, healthy = true)
    val (st2, dec, _) = WeixinSidecarSupervisor.tick(c, st1, 2000L, healthyDeps.deps)
    assertEquals(dec, WeixinSidecarSupervisor.Adopted: WeixinSidecarSupervisor.Decision)
    assertEquals(st2, fresh)
  }

  // ───────────────── 失败隔离 (ruling ⑤) ─────────────────

  test("SC-F1 a raising spawner is contained: SpawnFailed + backoff advance, never a throw") {
    val c = cfg()
    val d = RecDeps(listening = false, healthy = false)
    d.failSpawner = Some("powershell missing")
    val (st2, dec, line) = WeixinSidecarSupervisor.tick(c, fresh, 1000L, d.deps)
    assertEquals(dec, WeixinSidecarSupervisor.SpawnFailed("powershell missing"): WeixinSidecarSupervisor.Decision)
    assertEquals(st2.attempt, 1)
    assert(line.exists(_.contains("failed")))
  }

  test("SC-F2 a raising probe is contained: reads as its safe direction") {
    val c = cfg()
    val boom = WeixinSidecarSupervisor.Deps(
      portProbe = _ => throw new RuntimeException("probe boom"),
      healthProbe = _ => false,
      spawner = _ => Right(1L),
      clock = () => 0L,
      sleeper = _ => ()
    )
    // probe failure ⇒ treated as no listener ⇒ spawn branch runs (recording spawner answers Right)
    val (_, dec, _) = WeixinSidecarSupervisor.tick(c, fresh, 0L, boom)
    assertEquals(dec, WeixinSidecarSupervisor.Spawned(1L): WeixinSidecarSupervisor.Decision)
  }

  test("SC-PID4 disarming a guard releases monitoring only; it never stops the shim") {
    val root = tmpRoot()
    val c = cfg(root = root)
    val d = RecDeps(listening = true, healthy = true)
    val g = new WeixinSidecarSupervisor.Guard(c, d.deps)
    assertEquals(g.start().isRight, true)
    g.stop()
    assertEquals(g.isMonitoring, false)
  }

  // ───────────────── 单实例锁 (ruling ⑥) ─────────────────

  test("SC-L1 single-instance lock: same root+port second acquire stands down; release frees it") {
    val root = tmpRoot()
    val h1 = WeixinSidecarSupervisor.acquireLock(root, 18787)
    assertEquals(h1.isRight, true)
    val h2 = WeixinSidecarSupervisor.acquireLock(root, 18787)
    assertEquals(h2.isLeft, true)
    assert(h2.fold(identity, _ => "").contains("busy"))
    // a different port on the same root is a DIFFECT supervisor slot
    assertEquals(WeixinSidecarSupervisor.acquireLock(root, 18788).isRight, true)
    h1.fold(_ => (), _.release())
    assertEquals(WeixinSidecarSupervisor.acquireLock(root, 18787).isRight, true)
  }

  // ───────────────── env 矩阵 (ruling ③ — 回执 §五为事实标准) ─────────────────

  test("SC-E1 env matrix: four contract keys + both forbidden keys pinned EMPTY; OPENCLAW/CLAWDBOT absent") {
    val c = cfg()
    val env = WeixinSidecarSupervisor.spawnEnv(c)
    assertEquals(env.get("WEIXIN_SIDECAR_PORT"), Some("18787"))
    assertEquals(
      env.get("WEIXIN_MSGLOOP_INGRESS_URL"),
      Some(s"http://127.0.0.1:${c.gatewayPort}/api/social/channels/weixin-ilink/ingress")
    )
    assertEquals(env.get("WEIXIN_MSGLOOP_TOKEN_FILE"), Some(c.tokenFile.toString))
    assertEquals(env.get("NEBFLOW_HOME"), Some(c.home.toString))
    assertEquals(env.get("WEIXIN_SEND_TOKEN"), Some("")) // forbidden zone: hijack-proof
    assertEquals(env.get("WEIXIN_SEND_TOKEN_FILE"), Some(""))
    assertEquals(env.contains("OPENCLAW_STATE_DIR"), false) // production: absent
    assertEquals(env.contains("CLAWDBOT_STATE_DIR"), false)
  }

  test("SC-E2 test-isolation override: stateDirOverride ⇒ OPENCLAW_STATE_DIR injected, CLAWDBOT still absent") {
    val root = tmpRoot()
    val isolated = root / "isolated-empty-account-dir"
    val env = WeixinSidecarSupervisor.spawnEnv(cfg(stateDirOverride = Some(isolated)))
    assertEquals(env.get("OPENCLAW_STATE_DIR"), Some(isolated.toString))
    assertEquals(env.contains("CLAWDBOT_STATE_DIR"), false)
  }

  test("SC-U1 ingress URL derives from the engine's OWN gateway port — never the 6138 literal") {
    val gwPort = scala.util.Using.resource(new java.net.ServerSocket(0))(_.getLocalPort)
    val c = cfg(gatewayPort = gwPort)
    assert(WeixinSidecarSupervisor.ingressUrl(c).contains(s":$gwPort/"))
    assertEquals(
      WeixinSidecarSupervisor.ingressUrl(c),
      s"http://127.0.0.1:$gwPort/api/social/channels/weixin-ilink/ingress"
    )
  }

  // ───────────────── resolution stand-downs ─────────────────

  test("SC-R1 non-Windows host ⇒ stand down (honest degradation, no fake spawn)") {
    val res = WeixinSidecarSupervisor.resolveConfig(
      tmpRoot(),
      gatewayPortOverride = Some(16138),
      osName = "Mac OS X"
    )
    assert(res.isLeft)
    assert(res.fold(identity, _ => "").contains("Windows-only"))
  }

  test("SC-R2 unknown gateway port ⇒ stand down (never spawn toward a guessed ingress)") {
    val res = WeixinSidecarSupervisor.resolveConfig(
      tmpRoot(),
      gatewayPortOverride = None,
      osName = "Windows 11",
      gatewayPortProp = None
    )
    assert(res.isLeft)
    assert(res.fold(identity, _ => "").contains("gateway listening port unknown"))
  }

  test("SC-R3 happy resolution: card-default port 8787, override gateway port, node override, script found") {
    val root = tmpRoot()
    val script = root / "tools" / "weixin-sidecar" / "shim.mjs"
    Files.createDirectories(script.toNIO.getParent)
    Files.write(script.toNIO, "// fake shim".getBytes("UTF-8"))
    val res = WeixinSidecarSupervisor.resolveConfig(
      root,
      gatewayPortOverride = Some(16138),
      osName = "Windows 11",
      gatewayPortProp = None,
      nodeProp = Some("D:\\fake\\node.exe"),
      scriptStarts = Seq(root / "deep" / "nested" / "cwd"),
      nodeAvailable = _ => true
    )
    res match
      case Right(c) =>
        assertEquals(c.port, 8787) // WeixinBindAutoWire.sidecarPort default (no card on a fresh root)
        assertEquals(c.gatewayPort, 16138)
        assertEquals(c.nodeBin, "D:\\fake\\node.exe")
        assertEquals(c.shimScript, script)
        assertEquals(c.tokenFile, WeixinIngressToken.path(root))
      case Left(reason) => fail(s"expected Right, got Left($reason)")
  }

  test("SC-R4a resolves shim from jar directory irrespective of cwd") {
    val jarDir = tmpRoot()
    val cwd = tmpRoot()
    val expected = jarDir / "tools" / "weixin-sidecar" / "shim.mjs"
    Files.createDirectories(expected.toNIO.getParent)
    Files.write(expected.toNIO, Array.emptyByteArray)
    assertEquals(
      WeixinSidecarSupervisor.resolveShimScript(
        WeixinSidecarSupervisor.scriptStartsFrom(Some(jarDir), None, Some(cwd))*
      ),
      Some(expected)
    )
  }

  test("SC-R4b falls back to STAND_HOME when jar directory has no shim") {
    val jarDir = tmpRoot()
    val standHome = tmpRoot()
    val cwd = tmpRoot()
    val expected = standHome / "tools" / "weixin-sidecar" / "shim.mjs"
    Files.createDirectories(expected.toNIO.getParent)
    Files.write(expected.toNIO, Array.emptyByteArray)
    assertEquals(
      WeixinSidecarSupervisor.resolveShimScript(
        WeixinSidecarSupervisor.scriptStartsFrom(Some(jarDir), Some(standHome), Some(cwd))*
      ),
      Some(expected)
    )
  }

  test("SC-R4c falls back to cwd when jar directory and STAND_HOME have no shim") {
    val jarDir = tmpRoot()
    val cwd = tmpRoot()
    val expected = cwd / "tools" / "weixin-sidecar" / "shim.mjs"
    Files.createDirectories(expected.toNIO.getParent)
    Files.write(expected.toNIO, Array.emptyByteArray)
    assertEquals(
      WeixinSidecarSupervisor.resolveShimScript(
        WeixinSidecarSupervisor.scriptStartsFrom(Some(jarDir), None, Some(cwd))*
      ),
      Some(expected)
    )
  }

  test("SC-R4 default starts are ordered jar directory, STAND_HOME, cwd") {
    val base = if scala.util.Properties.isWin then "D:" else ""
    val starts = WeixinSidecarSupervisor.scriptStartsFrom(
      Some(os.Path(s"$base/jar")),
      Some(os.Path(s"$base/home")),
      Some(os.Path(s"$base/cwd"))
    )
    assertEquals(starts, Seq(os.Path(s"$base/jar"), os.Path(s"$base/home"), os.Path(s"$base/cwd")))
  }

  test("SC-R4d missing shim diagnosis lists absolute candidate paths") {
    val starts = Seq(tmpRoot(), tmpRoot())
    val result = WeixinSidecarSupervisor.resolveConfig(
      tmpRoot(),
      Some(16138),
      osName = "Windows 11",
      gatewayPortProp = None,
      scriptStarts = starts
    )
    val reason = result.fold(identity, _ => fail("expected missing shim resolution failure"))
    starts.foreach(p => assert(reason.contains((p / "tools" / "weixin-sidecar" / "shim.mjs").toString)))
  }

  test("SC-R4 shim script upward walk: found from a nested cwd, bounded at 6 levels") {
    val root = tmpRoot()
    val script = root / "tools" / "weixin-sidecar" / "shim.mjs"
    Files.createDirectories(script.toNIO.getParent)
    Files.write(script.toNIO, "// fake shim".getBytes("UTF-8"))
    val deep = root / "a" / "b" / "c" / "d" / "e" // 5 levels below root — inside the 6-level walk
    Files.createDirectories(deep.toNIO)
    assertEquals(WeixinSidecarSupervisor.resolveShimScript(deep), Some(script))
    val tooDeep = root / "x1" / "x2" / "x3" / "x4" / "x5" / "x6" / "x7" // 7 levels: out of reach
    Files.createDirectories(tooDeep.toNIO)
    assertEquals(WeixinSidecarSupervisor.resolveShimScript(tooDeep), None)
  }

  test("SC-R5 bundled runtime wins when app payload and version/hash manifest validate") {
    val root = tmpRoot()
    val node = root / "node.exe"
    val manifest = root / "node-manifest.txt"
    val sidecar = root / "sidecar"
    os.makeDir.all(root)
    os.makeDir.all(sidecar)
    val bytes = "valid pinned Node placeholder".getBytes("UTF-8")
    Files.write(node.toNIO, bytes)
    Files.write((sidecar / "shim.mjs").toNIO, "// shim".getBytes("UTF-8"))
    val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).map(b => f"${b & 0xff}%02x").mkString
    Files.write(
      manifest.toNIO,
      s"version=${InstallLayout.weixinNodeVersion}\narchive-sha256=${InstallLayout.weixinNodeArchiveSha256}\nnode.exe-sha256=$digest\n"
        .getBytes("UTF-8")
    )
    val resolved = WeixinSidecarSupervisor.resolveBundledPaths(
      Some(node.toString),
      Some(sidecar.toString),
      Some(manifest.toString),
      expectedNodeSha256 = digest
    )
    assertEquals(resolved, Some(node.toString -> (sidecar / "shim.mjs")))
    Files.write(manifest.toNIO, "version=v0\n".getBytes("UTF-8"))
    assertEquals(
      WeixinSidecarSupervisor.resolveBundledPaths(Some(node.toString), Some(sidecar.toString), Some(manifest.toString)),
      None
    )
  }

  test("SC-R6 missing app-layout payload preserves script-upward and node PATH fallbacks") {
    assertEquals(InstallLayout.bundledWeixinNode, None)
    assertEquals(InstallLayout.bundledWeixinSidecarDir, None)
    assertEquals(WeixinSidecarSupervisor.resolveNodeBin(None, None), "node")
  }

  test("SC-R5 node resolution: sysprop > env > plain node") {
    assertEquals(WeixinSidecarSupervisor.resolveNodeBin(Some("a.exe"), Some("b.exe")), "a.exe")
    assertEquals(WeixinSidecarSupervisor.resolveNodeBin(None, Some("b.exe")), "b.exe")
    assertEquals(WeixinSidecarSupervisor.resolveNodeBin(None, None), "node")
  }

  test("SC-P1 spawn pid parsing: the all-digit line wins; noise and junk rejected") {
    assertEquals(WeixinSidecarSupervisor.parseSpawnPid("4242"), Some(4242L))
    assertEquals(WeixinSidecarSupervisor.parseSpawnPid("\r\n 4242 \r\n"), Some(4242L))
    assertEquals(WeixinSidecarSupervisor.parseSpawnPid("log noise\n4242\nmore"), Some(4242L))
    assertEquals(WeixinSidecarSupervisor.parseSpawnPid(""), None)
    assertEquals(WeixinSidecarSupervisor.parseSpawnPid("no digits here"), None)
    assertEquals(WeixinSidecarSupervisor.parseSpawnPid("-1"), None) // negative is not a pid
    assertEquals(WeixinSidecarSupervisor.parseSpawnPid("12abc"), None)
  }

  // ───────────────── guard lifecycle: 收养不杀 / 通道停用不动作 ─────────────────

  test("SC-W1 guard adopts an in-service shim: zero spawns through start→stop (no kill seam exists)") {
    val root = tmpRoot()
    val c = cfg(root = root)
    val d = RecDeps(listening = true, healthy = true)
    val g = new WeixinSidecarSupervisor.Guard(c, d.deps)
    assertEquals(g.start().isRight, true)
    assertEquals(g.isMonitoring, true)
    g.stop()
    assertEquals(g.isMonitoring, false)
    assertEquals(d.spawnCalls.size, 0) // adopted, never spawned, never killed
  }

  test("SC-W2 guard on a busy lock stands down: isMonitoring false, zero spawns") {
    val root = tmpRoot()
    val c = cfg(root = root)
    val holder = WeixinSidecarSupervisor.acquireLock(root, c.port)
    assertEquals(holder.isRight, true)
    val d = RecDeps(listening = false, healthy = false)
    val g = new WeixinSidecarSupervisor.Guard(c, d.deps)
    assertEquals(g.start().isLeft, true)
    assertEquals(g.isMonitoring, false)
    assertEquals(d.spawnCalls.size, 0)
    holder.fold(_ => (), _.release())
  }

  // ───────────────── plugin wiring: token-before-shim + stop disarm ─────────────────

  private final class FakeCtx extends BridgeContext:

    def injectMessage(
      sessionId: String,
      content: String,
      senderId: Option[String],
      origin: Option[nebflow.bridge.BridgeOrigin] = None
    ): IO[Unit] = IO.unit
    def interruptAgent(sessionId: String): IO[Unit] = IO.unit
    def sessionMeta(sessionId: String): IO[Option[SessionMeta]] = IO.none
    def listSessions: IO[List[SessionMeta]] = IO.pure(Nil)
    def updateBridgeConfig(sessionId: String, platform: String, config: Option[Json]): IO[Unit] = IO.unit

  /**
   * Recording Ops: the arm face captures WHEN it ran (token file present?) —
   * the red-by-construction witness for the token-before-shim order.
   */
  private final class RecOps extends WeixinSidecarSupervisor.Ops:
    val armed = scala.collection.mutable.ListBuffer.empty[(os.Path, Option[Int], Boolean)]

    val disarmed: scala.collection.mutable.ListBuffer[WeixinSidecarSupervisor.Guard] =
      scala.collection.mutable.ListBuffer.empty

    val disarmedRoots: scala.collection.mutable.ListBuffer[os.Path] =
      scala.collection.mutable.ListBuffer.empty
    var failArm: Boolean = false
    var guard: Option[WeixinSidecarSupervisor.Guard] = None

    def arm(root: os.Path, gatewayPortOverride: Option[Int]): IO[Option[WeixinSidecarSupervisor.Guard]] =
      if failArm then IO.raiseError(new RuntimeException("arm boom"))
      else
        IO {
          val tokenFile = WeixinIngressToken.path(root)
          armed += ((root, gatewayPortOverride, Files.exists(tokenFile.toNIO)))
          guard
        }

    def disarm(g: WeixinSidecarSupervisor.Guard): IO[Unit] =
      IO {
        disarmed += g
        g.stop() // the contract: disarm releases monitoring + lock; the shim is untouched
      }

    override def disarmForRoot(root: os.Path): IO[Unit] =
      IO { disarmedRoots += root }

  test("SC-T1 supervisor arms AFTER the ingress token is minted, and stop disarms") {
    val root = tmpRoot()
    val ops = new RecOps
    // a REAL guard (the Ops contract hands back an already-started one): its
    // adopted state makes the no-kill face observable end to end.
    val gd = RecDeps(listening = true, healthy = true)
    val g = new WeixinSidecarSupervisor.Guard(cfg(root = root), gd.deps)
    g.start()
    ops.guard = Some(g)
    val p = new WeixinIlinkBridgePlugin(
      root,
      pinnedAllowedIlinkUserIds = Some(Nil),
      sidecarSupervisor = ops,
      gatewayPortOverride = Some(16138)
    )
    p.start(new FakeCtx).unsafeRunSync()
    assertEquals(ops.armed.size, 1)
    val (armedRoot, gw, tokenExisted) = ops.armed.head
    assertEquals(armedRoot, root)
    assertEquals(gw, Some(16138))
    assertEquals(tokenExisted, true) // 🔴 the token was minted BEFORE the supervisor armed
    assertEquals(Files.exists(WeixinIngressToken.path(root).toNIO), true)
    assertEquals(g.isMonitoring, true)
    p.stop.unsafeRunSync()
    assertEquals(ops.disarmed.size, 1)
    assertEquals(g.isMonitoring, false) // monitoring released…
    assertEquals(gd.spawnCalls.size, 0) // …and the adopted shim was never spawned/killed
  }

  test("SC-T2 a raising arm is contained: start completes, the seam is up (ruling ⑤)") {
    val root = tmpRoot()
    val ops = new RecOps
    ops.failArm = true
    val p = new WeixinIlinkBridgePlugin(
      root,
      pinnedAllowedIlinkUserIds = Some(Nil),
      sidecarSupervisor = ops,
      gatewayPortOverride = Some(16138)
    )
    p.start(new FakeCtx).unsafeRunSync() // must NOT raise
    assertEquals(p.connected, true)
    p.stop.unsafeRunSync()
    assertEquals(ops.armed.size, 0)
  }

  test("SC-T3 a bare root without the token mint still arms with tokenExisted=false recorded (red witness shape)") {
    // sanity for the RecOps recorder itself: the flag tracks reality
    val root = tmpRoot()
    val ops = new RecOps
    ops.guard = None
    val _ = ops.arm(root, Some(16138)).unsafeRunSync()
    assertEquals(ops.armed.head._3, false)
  }

  test("SC-NODE-MISSING missing node runtime degrades cleanly without spawning") {
    val root = tmpRoot()
    val shimDir = root / "tools" / "weixin-sidecar"
    os.makeDir.all(shimDir)
    os.write.over(shimDir / "shim.mjs", "// stub\n")
    val res = WeixinSidecarSupervisor.resolveConfig(
      root,
      gatewayPortOverride = Some(16138),
      osName = "Windows 11",
      scriptStarts = List(root),
      nodeAvailable = _ => false
    )
    assert(res.isLeft, s"expected stand-down Left when node runtime is missing, got $res")
    assert(res.left.exists(_.contains("node runtime")), s"unexpected reason: $res")
  }

  test("SC-DEFAULT-ON unconfigured root still ensures token and arms Weixin sidecar on boot sync") {
    val root = tmpRoot()
    val ops = new RecOps
    val manager = nebflow.bridge.BridgeManager.create(new FakeCtx).unsafeRunSync()
    WeixinIlinkBridgePlugin
      .sync(manager, root, sidecarSupervisor = ops, gatewayPortOverride = Some(16138))
      .unsafeRunSync()
    assertEquals(ops.armed.size, 1)
    assertEquals(ops.armed.head._1, root)
    assertEquals(ops.armed.head._2, Some(16138))
    assertEquals(ops.armed.head._3, true) // token-before-shim invariant holds on default-on boot
    assertEquals(manager.plugin(WeixinIlinkBridgePlugin.Name).unsafeRunSync(), None)
  }

  test("SC-FOLLOWER-DISARM follower role never arms sidecar and disarms root") {
    val root = tmpRoot()
    val ops = new RecOps
    val manager = nebflow.bridge.BridgeManager.create(new FakeCtx).unsafeRunSync()
    val followerBinding: os.Path => Either[String, InstanceRoleStore.DeviceBinding] =
      _ => Right(InstanceRoleStore.DeviceBinding("dev-follower", Some("fp")))
    assert(
      InstanceRoleStore
        .setRole(root, InstanceRoleStore.InstanceRole.Follower, "test", followerBinding)
        .isRight
    )
    WeixinIlinkBridgePlugin
      .sync(
        manager,
        root,
        readBinding = followerBinding,
        sidecarSupervisor = ops,
        gatewayPortOverride = Some(16138)
      )
      .unsafeRunSync()
    assertEquals(ops.armed.size, 0)
    assertEquals(ops.disarmedRoots.toList, List(root))
  }

end WeixinSidecarSupervisorSpec
