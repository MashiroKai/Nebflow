package nebflow.social

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import io.circe.Json
import io.circe.syntax.*
import munit.CatsEffectSuite
import nebflow.agent.SharedResources
import nebflow.core.compact.HistoryArchiver
import nebflow.core.task.FileTaskStore
import nebflow.core.tools.FileLockManager
import nebflow.gateway.{GatewaySessionStore, RestApiRoutes}
import nebflow.llm.ModelCandidate
import nebflow.shared.{NebflowServiceConfig, PathUtil, ServiceLlmConfig, ThinkingConfig}
import org.http4s.circe.CirceEntityCodec.{circeEntityDecoder, circeEntityEncoder}
import org.http4s.server.websocket.WebSocketBuilder2
import org.http4s.{Headers, HttpRoutes, Method, Request, Response, Status, Uri}

import java.nio.file.Files

/**
 * #3408 role-by-owner ruling — offline defensive regression suite, typed
 * synthetic identities only (synthetic account session, synthetic deviceId,
 * synthetic fingerprint hash material; zero real channels, credentials,
 * ports or network).
 *
 * Pins the three tightening arms on top of the candidate
 * `fix/follower-social-channel-guard`:
 *
 *   1. Route owner gate — `PUT /instance/role` requires the owner capability
 *      (OwnerAccess + principal = Account). A Bearer file token passes the
 *      generic `withAuth` but is NOT an owner and is refused with
 *      `owner_required` before any write; unauthenticated callers get the
 *      standard gateway 403. The account session writes carry the account
 *      subject into `updatedBy`.
 *   2. Persistence binding evidence — a registered role record without
 *      `machineFingerprintHash` (or against a machine whose fingerprint is
 *      unreadable) resolves `device_mismatch` fail-closed; `setRole` refuses
 *      to mint a hash-less record and leaves any previous record untouched.
 *   3. Compatibility — truly unregistered instances (no `instance-role.json`)
 *      keep the legacy standalone resolution unchanged.
 *
 * Read-face exposure is pinned as-is: the status JSON carries status/role/
 * socialChannelsAllowed/reason/deviceId/updatedAt/updatedBy (and recordedRole
 * on mismatch) and never the fingerprint hash or any device secret.
 */
class FollowerRoleOwnerGateSpec extends CatsEffectSuite:

  // 进程级 ExecutorRoleGate 复位（同 FollowerDemotionBoundarySpec：路由腿会真实
  // install/demote 全局门，出口不复位将污染同 JVM 后续 suite）。
  override def beforeEach(context: munit.BeforeEach): Unit = nebflow.core.ExecutorRoleGate.resetForSpec()
  override def afterEach(context: munit.AfterEach): Unit = nebflow.core.ExecutorRoleGate.resetForSpec()

  private val TestToken = "follower-role-owner-gate-token"
  private val wsb = null.asInstanceOf[WebSocketBuilder2[IO]]
  private val SyntheticAccount = "account-owner-synth"

  private def tmpRoot(prefix: String = "nb-role-owner-gate-"): os.Path =
    os.Path(Files.createTempDirectory(prefix))

  private def writeDevice(root: os.Path, deviceId: String): Unit =
    os.write.over(
      root / "device.json",
      Json
        .obj(
          "deviceId" -> deviceId.asJson,
          "deviceName" -> s"synth-$deviceId".asJson,
          "platform" -> "linux".asJson,
          "deviceSecret" -> "synth-secret".asJson
        )
        .noSpaces
    )

  private def bindingFor(expectedRoot: os.Path, fp: String)(
    root: os.Path
  ): Either[String, InstanceRoleStore.DeviceBinding] =
    val devPath = root / "device.json"
    if !os.exists(devPath) then Left("missing device.json")
    else
      io.circe.parser
        .parse(os.read(devPath))
        .toOption
        .flatMap(_.hcursor.downField("deviceId").as[String].toOption) match
        case Some(id) if id.nonEmpty =>
          Right(InstanceRoleStore.DeviceBinding(id, Some(InstanceRoleStore.sha256Hex(fp))))
        case _ => Left("invalid device.json")

  /** Hand-written typed record (no fingerprint evidence) — the only way a hash-less record can exist now. */
  private def writeHashlessRole(root: os.Path, role: String, deviceId: String): Unit =
    os.write.over(
      InstanceRoleStore.rolePath(root),
      Json
        .obj(
          "version" -> 1.asJson,
          "role" -> role.asJson,
          "deviceId" -> deviceId.asJson,
          "updatedAt" -> 1L.asJson,
          "updatedBy" -> "hand-written".asJson
        )
        .noSpaces
    )

  private def withDataRoot[A](root: os.Path)(io: IO[A]): IO[A] =
    val original = PathUtil.dataRoot
    PathUtil.setDataRoot(root)
    io.guarantee(IO(PathUtil.setDataRoot(original)))

  private val NullBackend = null.asInstanceOf[sttp.client4.StreamBackend[IO, sttp.capabilities.fs2.Fs2Streams[IO]]]

  private def mkResources(): SharedResources =
    val configRef = cats.effect.Ref.unsafe[IO, NebflowServiceConfig](
      NebflowServiceConfig(llm = ServiceLlmConfig(providers = Map.empty))
    )
    SharedResources(
      llm = null,
      dispatcher = null,
      sessionStore = null,
      projectRoot = os.pwd,
      thinkingConfigRef = cats.effect.Ref.unsafe[IO, ThinkingConfig](ThinkingConfig()),
      rateLimiter = null,
      fileChangeTracker = null,
      contextWindow = 100_000,
      agentLibrary = null,
      taskStore = FileTaskStore,
      historyArchiver = HistoryArchiver.fileSystem(os.temp.dir() / "role-owner-gate-archives"),
      fileLockManager = FileLockManager.create.unsafeRunSync(),
      sessionModelOverrides = cats.effect.Ref.unsafe[IO, Map[String, ModelCandidate]](Map.empty),
      providerRegistry = new nebflow.llm.ProviderRegistry(configRef, NullBackend),
      healthMonitor = nebflow.llm.ProviderHealthMonitor(null),
      actorSystem = null,
      voiceMutedRef = cats.effect.Ref.unsafe[IO, Boolean](false),
      friendService = None
    )

  private def mkRoutes(sessions: GatewaySessionStore): HttpRoutes[IO] =
    new RestApiRoutes(
      tokenRef = cats.effect.Ref.unsafe[IO, String](TestToken),
      sessions = sessions,
      configRef = cats.effect.Ref.unsafe[IO, NebflowServiceConfig](
        NebflowServiceConfig(llm = ServiceLlmConfig(providers = Map.empty))
      ),
      sharedResources = mkResources(),
      sessionStore = null,
      wsRoutes = null
    ).presenceWsRoutes(wsb)

  private def bearerReq(method: Method, body: Option[Json]): Request[IO] =
    val r = Request[IO](method, Uri.unsafeFromString("/instance/role"))
      .withHeaders(Headers("Authorization" -> s"Bearer $TestToken"))
    body.map(r.withEntity).getOrElse(r)

  private def cookieReq(method: Method, sid: String, body: Option[Json]): Request[IO] =
    val r = Request[IO](method, Uri.unsafeFromString("/instance/role")).addCookie(GatewaySessionStore.CookieName, sid)
    body.map(r.withEntity).getOrElse(r)

  private def run(routes: HttpRoutes[IO], req: Request[IO]): IO[(Response[IO], Json)] =
    routes(req).value.flatMap {
      case None => IO(fail(s"${req.method} /instance/role fell through"))
      case Some(matched) => matched.as[Json].map(b => (matched, b))
    }

  // ── 1. Route owner gate (#3408: generic withAuth ≠ owner) ─────────────────

  test(
    "PUT /instance/role refuses a bearer token with owner_required and writes nothing; GET read face stays withAuth"
  ):
    val root = tmpRoot()
    withDataRoot(root) {
      for
        sessions <- GatewaySessionStore.create()
        routes = mkRoutes(sessions)
        (resp, body) <- run(routes, bearerReq(Method.PUT, Some(Json.obj("role" -> "primary".asJson))))
        _ = assertEquals(resp.status, Status.Forbidden)
        _ = assertEquals(body.hcursor.downField("error").as[String], Right("owner_required"))
        _ = assert(!os.exists(InstanceRoleStore.rolePath(root)), "bearer caller must not write the role file")
        // The read face stays broadly authenticated (status only, no secrets).
        (getResp, getBody) <- run(routes, bearerReq(Method.GET, None))
        _ = assertEquals(getResp.status, Status.Ok)
        _ = assertEquals(getBody.hcursor.downField("status").as[String], Right("unregistered"))
        _ = assert(
          getBody.hcursor.downField("machineFingerprintHash").focus.isEmpty,
          "fingerprint hash must never be exposed"
        )
        _ = assert(getBody.hcursor.downField("deviceSecret").focus.isEmpty, "device secret must never be exposed")
      yield ()
    }

  test("PUT /instance/role with no credentials keeps the standard gateway 403"):
    val root = tmpRoot()
    withDataRoot(root) {
      for
        sessions <- GatewaySessionStore.create()
        routes = mkRoutes(sessions)
        (resp, body) <- run(routes, Request[IO](Method.PUT, Uri.unsafeFromString("/instance/role")))
        _ = assertEquals(resp.status, Status.Forbidden)
        _ = assertEquals(body.hcursor.downField("error").as[String], Right("Unauthorized"))
        _ = assert(!os.exists(InstanceRoleStore.rolePath(root)))
      yield ()
    }

  test("PUT /instance/role with an account session succeeds, attributes the account, and the record resolves"):
    val root = tmpRoot()
    // Typed synthetic device identity — the minting leg is bypassed by seeding
    // device.json; the fingerprint hash itself comes from the live local probe
    // (offline subprocess) and is hashed, never asserted.
    writeDevice(root, "dev-gate-synth")
    withDataRoot(root) {
      for
        sessions <- GatewaySessionStore.create()
        record <- sessions.create(SyntheticAccount, GatewaySessionStore.OriginRelayMint, "test")
        routes = mkRoutes(sessions)
        (resp, body) <- run(routes, cookieReq(Method.PUT, record.sessionId, Some(Json.obj("role" -> "primary".asJson))))
        _ = assertEquals(resp.status, Status.Ok)
        _ = assertEquals(body.hcursor.downField("status").as[String], Right("registered"))
        _ = assertEquals(body.hcursor.downField("role").as[String], Right("primary"))
        _ = assertEquals(body.hcursor.downField("updatedBy").as[String], Right(s"account:$SyntheticAccount"))
        onDisk = io.circe.parser.parse(os.read(InstanceRoleStore.rolePath(root)))
        diskJson = onDisk.getOrElse(fail(s"role file must parse: $onDisk"))
        _ = assertEquals(diskJson.hcursor.downField("updatedBy").as[String], Right(s"account:$SyntheticAccount"))
        _ = assert(
          diskJson.hcursor.downField("machineFingerprintHash").as[String].isRight,
          "the writer must bind fingerprint evidence"
        )
        // Read back through the same face: the account session sees its own record.
        (getResp, getBody) <- run(routes, cookieReq(Method.GET, record.sessionId, None))
        _ = assertEquals(getResp.status, Status.Ok)
        _ = assertEquals(getBody.hcursor.downField("socialChannelsAllowed").as[Boolean], Right(true))
      yield ()
    }

  test("owner-gated PUT still validates the role wire name (400 invalid_role)"):
    val root = tmpRoot()
    writeDevice(root, "dev-gate-synth")
    withDataRoot(root) {
      for
        sessions <- GatewaySessionStore.create()
        record <- sessions.create(SyntheticAccount, GatewaySessionStore.OriginRelayMint, "test")
        routes = mkRoutes(sessions)
        (resp, body) <- run(routes, cookieReq(Method.PUT, record.sessionId, Some(Json.obj("role" -> "emperor".asJson))))
        _ = assertEquals(resp.status, Status.BadRequest)
        _ = assertEquals(body.hcursor.downField("error").as[String], Right("invalid_role"))
      yield ()
    }

  // ── 2. Persistence binding evidence (#3408 fail-closed) ───────────────────

  test(
    "registered record without machineFingerprintHash resolves device_mismatch (fail-closed, no deviceId-only pass)"
  ):
    val root = tmpRoot("nb-hashless-")
    writeDevice(root, "dev-a")
    val resolver = bindingFor(root, "fp-machine-a")
    writeHashlessRole(root, "primary", "dev-a")
    val res = InstanceRoleStore.resolve(root, resolver)
    assertEquals(res.statusWire, "device_mismatch")
    assert(!res.socialChannelsAllowed, "deviceId alone must not open social channels")
    assert(
      res.reasonOpt.exists(_.contains("binding evidence")),
      s"reason must name the missing evidence: ${res.reasonOpt}"
    )

  test("record with hash against an unreadable local fingerprint resolves device_mismatch with the precise reason"):
    val root = tmpRoot("nb-fpunreadable-")
    writeDevice(root, "dev-a")
    val hashed = InstanceRoleStore.DeviceBinding("dev-a", Some(InstanceRoleStore.sha256Hex("fp-machine-a")))
    assert(InstanceRoleStore.setRole(root, InstanceRoleStore.InstanceRole.Primary, "test", _ => Right(hashed)).isRight)
    val localUnreadable = InstanceRoleStore.DeviceBinding("dev-a", None)
    val res = InstanceRoleStore.resolve(root, _ => Right(localUnreadable))
    assertEquals(res.statusWire, "device_mismatch")
    assert(!res.socialChannelsAllowed)
    assert(res.reasonOpt.exists(_.contains("fingerprint unavailable")), s"got: ${res.reasonOpt}")

  test("setRole refuses a hash-less binding, leaves the previous record untouched, and never mints a dead record"):
    val root = tmpRoot("nb-refuse-")
    writeDevice(root, "dev-a")
    val resolver = bindingFor(root, "fp-machine-a")
    assert(InstanceRoleStore.setRole(root, InstanceRoleStore.InstanceRole.Primary, "test", resolver).isRight)
    val before = os.read(InstanceRoleStore.rolePath(root))
    val refused =
      InstanceRoleStore.setRole(
        root,
        InstanceRoleStore.InstanceRole.Follower,
        "test",
        _ => Right(InstanceRoleStore.DeviceBinding("dev-a", None))
      )
    assert(refused.isLeft, "hash-less binding must not mint a record resolve would reject")
    assertEquals(os.read(InstanceRoleStore.rolePath(root)), before)
    // The untouched record still resolves registered.
    assertEquals(InstanceRoleStore.resolve(root, resolver).statusWire, "registered")

  // ── 3. Legacy compatibility (unchanged) ───────────────────────────────────

  test("truly unregistered instances stay legacy standalone even with hash-less or failing bindings"):
    val legacy = tmpRoot("nb-legacy-")
    assertEquals(InstanceRoleStore.resolve(legacy), InstanceRoleStore.RoleResolution.Unregistered)
    // binding never consulted on the unregistered path
    assertEquals(
      InstanceRoleStore.resolve(legacy, _ => Right(InstanceRoleStore.DeviceBinding("dev-x", None))),
      InstanceRoleStore.RoleResolution.Unregistered
    )
    assertEquals(
      InstanceRoleStore.resolve(legacy, _ => Left("missing device.json")),
      InstanceRoleStore.RoleResolution.Unregistered
    )
    assert(InstanceRoleStore.resolve(legacy).socialChannelsAllowed)

  // ── 4. Writer/reader round trip still verifies (demotion/promotion persistence) ──

  test("setRole/resolve round trip: primary opens, follower closes, promotion re-opens (persistence regression)"):
    val root = tmpRoot("nb-roundtrip-")
    writeDevice(root, "dev-a")
    val resolver = bindingFor(root, "fp-machine-a")
    assert(InstanceRoleStore.setRole(root, InstanceRoleStore.InstanceRole.Primary, "test", resolver).isRight)
    assertEquals(InstanceRoleStore.resolve(root, resolver).statusWire, "registered")
    assert(InstanceRoleStore.allowsSocialChannels(root, resolver))
    assert(InstanceRoleStore.setRole(root, InstanceRoleStore.InstanceRole.Follower, "test", resolver).isRight)
    assert(!InstanceRoleStore.allowsSocialChannels(root, resolver))
    assert(InstanceRoleStore.setRole(root, InstanceRoleStore.InstanceRole.Primary, "test", resolver).isRight)
    assert(InstanceRoleStore.allowsSocialChannels(root, resolver))

end FollowerRoleOwnerGateSpec
