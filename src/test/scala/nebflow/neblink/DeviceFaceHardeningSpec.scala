package nebflow.neblink

import nebflow.neblink.core.*
import nebflow.neblink.relay.*

import cats.effect.IO
import cats.effect.std.Dispatcher
import cats.effect.unsafe.implicits.global
import munit.FunSuite
import nebflow.core.CredentialFileAcl
import nebflow.shared.PathUtil

import java.nio.file.attribute.{PosixFilePermission, PosixFilePermissions}
import java.nio.file.{Files, Path}

import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/**
 * Device-face hardening batch (chain-devsec-bleed), neblink-side legs:
 *
 *  - **A1 second half** — the presence WS dial no longer puts our `deviceId` in
 *    the URL; it rides the handshake header (`nebflow.shared.DeviceHeader /* W1 shim: R6 moved the constant to shared (PeerModels) */`), the same
 *    channel the REST peer criterion already reads.
 *  - **A6** — the owner-only ACL is bound to the credential WRITE path
 *    (`DeviceIdentity.save` / `NeblinkConfig.save`), not applied out of band,
 *    plus the directory fallback.
 *
 * WHY the write path (A6): `AtomicJson` writes a temp file and `ATOMIC_MOVE`s it
 * over the target ⇒ every write is a NEW inode, so a chmod that is not part of
 * the write is discarded by the next write — which is exactly why the live root
 * `device.json` read back `0644` while its sibling (same writer shape PLUS a
 * `restrict` call, `DeviceCredentialStore.scala:379`) stayed `0600`. The rewrite
 * case below pins both halves: the inode DOES change AND the mode survives.
 *
 * Spec-FIRST note: these are the assertions that go RED on the pre-change tree
 * (see the batch report's 变异验红 readings — same tree with the write-path
 * binding and the URL-carried deviceId restored).
 */
class DeviceFaceHardeningSpec extends FunSuite:

  private var tmpDir: java.nio.file.Path = null
  private var savedRoot: os.Path = scala.compiletime.uninitialized

  override def beforeEach(context: BeforeEach): Unit =
    super.beforeEach(context)
    savedRoot = PathUtil.dataRoot
    tmpDir = Files.createTempDirectory("nb-devface-spec")
    PathUtil.setDataRoot(os.Path(tmpDir, os.pwd))
    // Give the directory fallback something to do: the OS hands out 0700 temp
    // dirs, so widen it first — otherwise "narrowed" would be vacuous.
    // Windows 无 POSIX 属性视图（setPosixFilePermissions → UOE，会炸掉每条用例的
    // beforeEach）；加宽只为让「收窄」断言非空洞，POSIX 读回断言用例各自有门。
    if !CredentialFileAcl.isWindows(CredentialFileAcl.currentOsName) then
      Files.setPosixFilePermissions(tmpDir, PosixFilePermissions.fromString("rwxr-xr-x"))

  override def afterEach(context: AfterEach): Unit =
    PathUtil.setDataRoot(savedRoot)
    try Files.setPosixFilePermissions(tmpDir, PosixFilePermissions.fromString("rwx------"))
    catch case _: Exception => ()
    try os.remove.all(os.Path(tmpDir, os.pwd))
    catch case _: Exception => ()
    super.afterEach(context)

  // ── helpers ────────────────────────────────────────────────────────────────

  private def mode(p: Path): String =
    PosixFilePermissions.toString(Files.getPosixFilePermissions(p))

  /**
   * POSIX 读回断言专用门（SecretsStoreSpec.posixOnly 同款惯例）：Windows 无
   * POSIX 属性视图，0600/收窄读回用例在 Windows 上跳过（Windows 臂归
   * DeviceCredentialAclSpec 的 ACL 读数）。
   */
  private def posixOnly(): Unit =
    assume(
      !CredentialFileAcl.isWindows(CredentialFileAcl.currentOsName),
      "POSIX-only ACL readback assertion"
    )

  /**
   * True when ANY group/other bit is still set (what "owner-only" forbids).
   *
   * Matching on the enum CONSTANT rather than on a name string: a Java enum's
   * only name accessor is `Enum.name()`, and `OWNER_*` is the exact set the
   * product allows, so the complement is what must be empty.
   */
  private def widerThanOwner(p: Path): Boolean =
    Files
      .getPosixFilePermissions(p)
      .asScala
      .exists(perm =>
        perm != PosixFilePermission.OWNER_READ &&
          perm != PosixFilePermission.OWNER_WRITE &&
          perm != PosixFilePermission.OWNER_EXECUTE
      )

  private val id = DeviceIdentity(deviceId = "dev-abc", deviceName = "Testbox", platform = "macos")

  private def withPresence[A](use: NeblinkPresenceService => A): A =
    Dispatcher
      .parallel[IO]
      .use { dispatcher =>
        NeblinkService.createForTest(0, dispatcher, 400.millis).map { ms =>
          use(new NeblinkPresenceService(ms, 8099)(dispatcher))
        }
      }
      .unsafeRunSync()

  // ── A1 second half ─────────────────────────────────────────────────────────

  test("A1②: buildWsUri drops deviceId from the URL; the id rides the handshake header") {
    withPresence { ps =>
      val uri = ps.buildWsUri("10.0.0.5", 8099, id)
      val headers = ps.presenceHandshakeHeaders(id)
      println(s"[A1-R1] presence dial URI = $uri")
      println(s"[A1-R2] handshake headers = $headers")
      assert(uri.startsWith("ws://10.0.0.5:8099/api/neblink/presence?"), s"unexpected dial URI: $uri")
      assert(
        !uri.contains("deviceId"),
        s"deviceId must NOT travel in the upgrade URL (it is the id the peer criterion trusts): $uri"
      )
      assert(uri.contains("deviceName="), s"peer display metadata stays on the URL: $uri")
      assertEquals(headers, List(nebflow.shared.DeviceHeader -> "dev-abc"))
      assertEquals(nebflow.shared.DeviceHeader, "X-Neblink-Device")
    }
  }

  // ── v6 拨号面（device-flap-and-ipv6-dial 批 2026-11-26）────────────────────

  /**
   * 野外件（诊断批 `device-seat-diagnosis__20261126_213354.md` §③）：客户端每 60 秒
   * 一条 `Presence dial failed … URI must contain a host`，对端是 IPv6 字面量端点。
   *
   * 根因就在 [[NeblinkPresenceService.buildWsUri]]：host 与 port 直接字符串相接，
   * v6 地址不加方括号 ⇒ `ws://2001:db8::1:6138/…`。这种串 `URI.create` **收得下**，
   * 但 authority 里冒号被当成端口分隔符 ⇒ `getHost == null` ⇒ JDK 的
   * `newWebSocketBuilder().buildAsync` 立刻抛 `URI must contain a host`（本 spec
   * 的下半段逐字复现了野外的这条消息，也就钉住了「改前红」的形态）。
   *
   * 判据（改后）：`ws://[2001:db8::1]:6138/…`，能被 URI 解析出 host+port。
   */
  test("v6①: 拨号 URI 必须给 IPv6 字面量加方括号（野外 'URI must contain a host' 的源头）") {
    withPresence { ps =>
      val uri = ps.buildWsUri("2001:db8::1", 6138, id)
      println(s"[V6-R1] presence dial URI = $uri")
      assert(
        uri.startsWith("ws://[2001:db8::1]:6138/api/neblink/presence?"),
        s"IPv6 literal must be bracketed in the dial URI: $uri"
      )
      val parsed = java.net.URI.create(uri)
      assertEquals(parsed.getHost, "[2001:db8::1]", "URI must parse to a real host (bracketed form)")
      assertEquals(parsed.getPort, 6138)

      // 改前形态的对照臂：裸 host ⇒ host 丢空；JDK 抛的就是野外那条消息。
      val legacy = java.net.URI.create("ws://2001:db8::1:6138/api/neblink/presence")
      assert(legacy.getHost == null, s"pre-fix shape parses into a host-less URI: $legacy")
      val thrown =
        try
          java.net.http.HttpClient
            .newHttpClient()
            .newWebSocketBuilder()
            .buildAsync(legacy, new java.net.http.WebSocket.Listener {})
            .get()
          None
        catch case e: Throwable => Some(e)
      assert(thrown.isDefined, "the host-less shape must fail before any handshake")
      var cur: Throwable = thrown.get
      var sawFieldMessage = false
      while cur != null && !sawFieldMessage do
        sawFieldMessage = Option(cur.getMessage).exists(_.contains("URI must contain a host"))
        cur = cur.getCause
      assert(sawFieldMessage, s"the field error must be reproduced (got $thrown)")
      println(s"[V6-R2] pre-fix shape error = ${thrown.get}")
    }
  }

  // ── deviceId-compat leg (2026-09-22, chain neblink-lifecycle-fix) ──────────

  import java.net.http.{HttpClient, HttpHeaders, HttpResponse, WebSocketHandshakeException}

  /** Minimal `HttpResponse` stub — same shape as `RelayTunnelDiagnosticsSpec`. */
  private def fakeResponse(code: Int, bodyText: String): HttpResponse[String] =
    new HttpResponse[String]:
      def statusCode(): Int = code
      def request(): java.net.http.HttpRequest = null
      def previousResponse(): java.util.Optional[HttpResponse[String]] = java.util.Optional.empty()
      def headers(): HttpHeaders = HttpHeaders.of(java.util.Map.of(), (_, _) => true)
      def body(): String = bodyText
      def sslSession(): java.util.Optional[javax.net.ssl.SSLSession] = java.util.Optional.empty()
      def uri(): java.net.URI = java.net.URI.create("ws://10.0.0.5:8099/api/neblink/presence")
      def version(): HttpClient.Version = HttpClient.Version.HTTP_1_1

  private def handshake(code: Int, bodyText: String): WebSocketHandshakeException =
    new WebSocketHandshakeException(fakeResponse(code, bodyText))

  test("compat①: the compat URI carries deviceId AND every A1 param; header contract unchanged") {
    withPresence { ps =>
      val compat = ps.buildCompatWsUri("10.0.0.5", 8099, id)
      println(s"[C1-R1] compat dial URI = $compat")
      assert(compat.startsWith("ws://10.0.0.5:8099/api/neblink/presence?"), s"unexpected compat URI: $compat")
      assert(
        compat.contains("deviceId=dev-abc"),
        s"compat URI must carry deviceId in the query (legacy listeners read the query ONLY): $compat"
      )
      assert(compat.contains("deviceName="), s"peer display metadata stays on the compat URL: $compat")
      // header contract is byte-identical on the compat path (header semantics unchanged)
      assertEquals(
        ps.presenceHandshakeHeaders(id),
        List(nebflow.shared.DeviceHeader /* W1 shim: R6 moved the constant to shared (PeerModels) */ -> "dev-abc")
      )
      // and the PRIMARY URI form stays clean (A1② above re-asserts it too)
      assert(!ps.buildWsUri("10.0.0.5", 8099, id).contains("deviceId"), "primary URI must stay free of deviceId")
    }
  }

  test("compat②: the retry trigger fires ONLY on an HTTP-400 upgrade rejection") {
    withPresence { ps =>
      // wrapped shapes, exactly as .get() surfaces them
      val wrapped400 = new java.util.concurrent.ExecutionException(handshake(400, """{"error":"Missing deviceId"}"""))
      val wrapped403 = new java.util.concurrent.ExecutionException(handshake(403, """{"error":"Not a trusted peer"}"""))
      val wrapped404 = new java.util.concurrent.ExecutionException(handshake(404, "not found"))
      val wrapped500 = new java.util.concurrent.ExecutionException(handshake(500, "boom"))
      println(
        s"[C2-R1] 400 wrapped=${ps.isLegacyMissingDeviceIdRejection(wrapped400)} " +
          s"403=${ps.isLegacyMissingDeviceIdRejection(wrapped403)} " +
          s"404=${ps.isLegacyMissingDeviceIdRejection(wrapped404)} " +
          s"500=${ps.isLegacyMissingDeviceIdRejection(wrapped500)}"
      )
      assert(ps.isLegacyMissingDeviceIdRejection(wrapped400), "400 on the upgrade = legacy missing-deviceId rejection")
      assert(!ps.isLegacyMissingDeviceIdRejection(wrapped403), "403 = trust gate — must NOT trigger the compat retry")
      assert(!ps.isLegacyMissingDeviceIdRejection(wrapped404), "404 = wrong path — must NOT trigger the compat retry")
      assert(!ps.isLegacyMissingDeviceIdRejection(wrapped500), "5xx = server-side failure — must NOT trigger the retry")
      // non-handshake failures keep their own classification
      assert(
        !ps.isLegacyMissingDeviceIdRejection(new java.net.ConnectException("refused")),
        "refusal is not a compat case"
      )
      assert(
        !ps.isLegacyMissingDeviceIdRejection(new java.util.concurrent.TimeoutException("budget")),
        "budget timeout is not a compat case"
      )
      assert(!ps.isLegacyMissingDeviceIdRejection(null), "null-safe: no crash, no trigger")
    }
  }

  // ── A6 ─────────────────────────────────────────────────────────────────────

  test("A6: DeviceIdentity.save writes 0600 AND narrows the data root") {
    posixOnly()
    DeviceIdentity.save(id).unsafeRunSync()
    val file = PathUtil.dataRoot / "device.json"
    println(s"[A6-R1] device.json mode = ${mode(file.toNIO)}   (pre-change tree: rw-r--r--)")
    println(s"[A6-R2] data root mode  = ${mode(tmpDir)}   (pre-change tree: rwxr-xr-x)")
    assert(os.exists(file), "device.json written")
    assert(!widerThanOwner(file.toNIO), s"device.json must be owner-only, got ${mode(file.toNIO)}")
    assert(!widerThanOwner(tmpDir), s"data root must be narrowed to owner-only, got ${mode(tmpDir)}")
  }

  test("A6: the mode survives the AtomicJson inode swap (repeat/overwrite write)") {
    posixOnly()
    val file = PathUtil.dataRoot / "device.json"
    DeviceIdentity.save(id).unsafeRunSync()
    val ino1 = Files.getAttribute(file.toNIO, "unix:ino")
    DeviceIdentity.save(id.copy(userDescription = "second write")).unsafeRunSync()
    val ino2 = Files.getAttribute(file.toNIO, "unix:ino")
    println(s"[A6-R3] inode before=$ino1 after=$ino2 (different ⇒ the swap a one-off chmod cannot survive)")
    println(s"[A6-R4] mode after the second write = ${mode(file.toNIO)}")
    assert(ino1 != ino2, "expected AtomicJson's tmp+ATOMIC_MOVE inode swap")
    assert(!widerThanOwner(file.toNIO), s"mode lost on rewrite: ${mode(file.toNIO)}")
    assert(!widerThanOwner(tmpDir), "directory narrowing must be idempotent, not one-shot")
  }

  test("A6: NeblinkConfig.save binds 0600 on neblink/config.json and narrows neblink/") {
    posixOnly()
    NeblinkConfig.save(NeblinkConfig()).unsafeRunSync()
    val dir = PathUtil.dataRoot / "neblink"
    val cfg = dir / "config.json"
    println(s"[A6-R5] config.json mode = ${mode(cfg.toNIO)} · neblink/ mode = ${mode(dir.toNIO)}")
    assert(os.exists(cfg), "config.json written")
    assert(!widerThanOwner(cfg.toNIO), s"config.json must be owner-only, got ${mode(cfg.toNIO)}")
    assert(!widerThanOwner(dir.toNIO), s"neblink/ must be owner-only, got ${mode(dir.toNIO)}")
  }

  test("A6: a failing ACL branch is non-fatal — the write survives, the failure is logged") {
    val file = PathUtil.dataRoot / "device.json"
    val failingPort = new CredentialFileAcl.Port:
      def ownerOnlyPosix(path: Path): Unit = throw new RuntimeException("no POSIX view on this FS")
      def ownerOnlyWindows(path: Path): Unit = throw new RuntimeException("no ACL view on this FS")
    DeviceIdentity.save(id).unsafeRunSync()
    val outcome = CredentialWriteAcl
      .bind(file, osName = "Mac OS X", port = failingPort)
      .attempt
      .unsafeRunSync()
    println(s"[A6-R6] bind with a failing port ⇒ $outcome")
    assert(outcome.isRight, "an ACL failure must never abort a credential write")
    assert(os.exists(file), "the credential is on disk either way")
    assert(os.read(file).contains("dev-abc"), "content intact")
  }
end DeviceFaceHardeningSpec
