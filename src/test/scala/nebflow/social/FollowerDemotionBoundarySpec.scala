package nebflow.social

import cats.effect.unsafe.implicits.global
import cats.effect.{Deferred, IO, Ref}
import io.circe.Json
import io.circe.syntax.*
import munit.CatsEffectSuite
import nebflow.agent.SharedResources
import nebflow.bridge.{BridgeContext, BridgeManager}
import nebflow.core.compact.HistoryArchiver
import nebflow.core.task.FileTaskStore
import nebflow.core.tools.FileLockManager
import nebflow.gateway.{GatewaySessionStore, RestApiRoutes}
import nebflow.llm.ModelCandidate
import nebflow.shared.{NebflowServiceConfig, PathUtil, ServiceLlmConfig, SessionMeta, ThinkingConfig}
import org.http4s.circe.CirceEntityCodec.{circeEntityDecoder, circeEntityEncoder}
import org.http4s.server.websocket.WebSocketBuilder2
import org.http4s.{Headers, HttpRoutes, Method, Request, Response, Status, Uri}

import java.nio.file.{Files, Path}

/**
 * Follower demotion linearization boundary — offline deterministic
 * interleaving regression (typed synthetic identities only: synthetic
 * deviceId, synthetic fingerprint material, recording/blocking send/inject
 * seams; zero real channels, credentials, ports, exploits or gateway-bypass
 * probes).
 *
 * Closes the #3416 §2.5(b) recorded gap (fix = bug/follower-role-demotion-boundary):
 *
 *   1. Linearization (the boundary): a receive/send leg that passed its gate
 *      BEFORE `stop` completes BEFORE `stop` returns — the in-flight drain
 *      (count at true-arm entry, bounded wait in `stop`) makes the demotion
 *      success return linearize after the last admitted act. The pre-fix red
 *      evidence for exactly these interleavings (demonstration variant, run
 *      against the unfixed candidate `bug/follower-role-owner-gate@75c13079c`:
 *      `List(stop-done, injection-done:s1)` / `List(stop-done, send-done:oc_1)`)
 *      is recorded in the round's evidence directory
 *      (`demotion-boundary-prefix-red.log`).
 *   2. Bounded honesty: if the drain window times out, `stop` returns with the
 *      straggler honestly counted (`drainSettled=false`) and the demotion
 *      route answers `503 demotion_incomplete` carrying the persisted status —
 *      it never reports an unfinished shutdown as success. Sends already
 *      handed upstream are NOT retracted and upstream backlog is NOT promised
 *      cleared — only the local boundary is linearized.
 *   3. Admin-face honesty on a first registration refused for an unreadable
 *      machine fingerprint: the write face rejects with zero write and names
 *      no achieved role; the read face keeps the true unregistered-legacy
 *      status (role `standalone`, channels allowed) and claims neither
 *      "already follower" nor migratability.
 *
 * All interleavings are latch-driven and the asserted event orders hold under
 * ANY scheduler on the fixed code (the drain makes the violating order
 * unreachable), so the arms are deterministic offline.
 */
class FollowerDemotionBoundarySpec extends CatsEffectSuite:

  // 本 spec 的降级腿把进程级 ExecutorRoleGate 真实关到 follower（生产单例，无 spec
  // 内恢复）。不复位 ⇒ 同 JVM 后续 suite（nebflow.llm.* / scheduler fireDueTasks）
  // 全被 Closed 污染（基线 2026-12-03：40+ 处 ExecutorRoleDenied 连锁红）。
  // beforeEach + afterEach 双侧复位：既清上游残留，也保证本 spec 出口干净。
  override def beforeEach(context: munit.BeforeEach): Unit = nebflow.core.ExecutorRoleGate.resetForSpec()
  override def afterEach(context: munit.AfterEach): Unit = nebflow.core.ExecutorRoleGate.resetForSpec()

  private val SyntheticAccount = "account-demotion-synth"
  private val TestToken = "follower-demotion-boundary-token"
  private val wsb = null.asInstanceOf[WebSocketBuilder2[IO]]

  private def tmpRoot(prefix: String = "nb-demote-boundary-"): os.Path =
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

  private def bindingFor(fp: String)(root: os.Path): Either[String, InstanceRoleStore.DeviceBinding] =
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

  private def seedBothChannels(root: os.Path): Unit =
    val feishuBody = Json.obj(
      "enabled" -> true.asJson,
      "fields" -> Json.obj(
        "app_id" -> "cli_synth00000000001".asJson,
        "app_secret" -> "synth-app-secret".asJson,
        "region" -> "feishu".asJson
      )
    )
    val weixinBody = Json.obj(
      "enabled" -> true.asJson,
      "fields" -> Json.obj(
        "bot_token" -> "synth-bot-token".asJson,
        "ilink_bot_id" -> "synth-bot-id".asJson,
        "ilink_user_id" -> "synth-user-id".asJson,
        "sidecar_url" -> s"http://127.0.0.1:${scala.util.Using.resource(new java.net.ServerSocket(0))(_.getLocalPort)}".asJson
      )
    )
    assert(SocialChannels.save(root, "feishu", feishuBody).isRight)
    assert(SocialChannels.save(root, "weixin-ilink", weixinBody).isRight)

  private def sessionWithBridges(id: String, chatId: String, ilinkUserId: String): SessionMeta =
    SessionMeta(
      id = id,
      name = "Synth Session",
      createdAt = 1L,
      updatedAt = 1L,
      hasUnread = false,
      bridges = Map(
        "feishu" -> Json.obj("chat_id" -> chatId.asJson),
        "weixin-ilink" -> Json.obj("ilink_user_id" -> ilinkUserId.asJson)
      )
    )

  /** Context whose injection leg BLOCKS: signals `entered`, waits `release`, then records the completion. */
  private def blockingInjectContext(
    sessions: List[SessionMeta],
    entered: Deferred[IO, Unit],
    release: Deferred[IO, Unit],
    log: Ref[IO, List[String]]
  ): BridgeContext =
    new BridgeContext:
      def injectMessage(
        sessionId: String,
        content: String,
        senderId: Option[String],
        origin: Option[nebflow.bridge.BridgeOrigin]
      ): IO[Unit] =
        entered.complete(()).void *> release.get *> log.update(_ :+ s"injection-done:$sessionId")
      def interruptAgent(sessionId: String): IO[Unit] = IO.unit
      def listSessions: IO[List[SessionMeta]] = IO.pure(sessions)
      def sessionMeta(sessionId: String): IO[Option[SessionMeta]] = IO.pure(sessions.find(_.id == sessionId))
      def updateBridgeConfig(sessionId: String, platform: String, config: Option[Json]): IO[Unit] = IO.unit

  /** Plain recording context (no latches) — for arms where no leg must block. */
  private def recordingInjectContext(
    sessions: List[SessionMeta],
    log: Ref[IO, List[String]]
  ): BridgeContext =
    new BridgeContext:
      def injectMessage(
        sessionId: String,
        content: String,
        senderId: Option[String],
        origin: Option[nebflow.bridge.BridgeOrigin]
      ): IO[Unit] = log.update(_ :+ s"injection-done:$sessionId")
      def interruptAgent(sessionId: String): IO[Unit] = IO.unit
      def listSessions: IO[List[SessionMeta]] = IO.pure(sessions)
      def sessionMeta(sessionId: String): IO[Option[SessionMeta]] = IO.pure(sessions.find(_.id == sessionId))
      def updateBridgeConfig(sessionId: String, platform: String, config: Option[Json]): IO[Unit] = IO.unit

  // ── 1. The linearization boundary, per channel and per direction ──────────

  test("weixin boundary: an injection admitted before stop completes BEFORE stop returns"):
    val root = tmpRoot("nb-boundary-wx-")
    writeDevice(root, "dev-wx-boundary")
    val bind = bindingFor("fp-wx-boundary")
    seedBothChannels(root)
    assert(InstanceRoleStore.setRole(root, InstanceRoleStore.InstanceRole.Primary, "test", bind).isRight)

    for
      entered <- Deferred[IO, Unit]
      release <- Deferred[IO, Unit]
      log <- Ref.of[IO, List[String]](Nil)
      sessions = List(sessionWithBridges("s1", "oc_1", "wx_u1"))
      ctx = blockingInjectContext(sessions, entered, release, log)
      mgr <- BridgeManager.create(ctx)
      weixin = new WeixinIlinkBridgePlugin(
        root,
        send = _ => (to, text) => IO.pure(WeixinOutboundAdapter.SendResult(true, true, Some("wm-1"), 0, "ok")),
        readBinding = bind
      )
      _ <- SocialBridgeRoleSync.syncAll(
        mgr,
        root,
        readBinding = bind,
        feishuFactory = _ => new FeishuBridgePlugin(root, readBinding = bind, connectSeam = Some(() => ())),
        weixinFactory = _ => weixin
      )
      _ <- weixin.rebuildRoutes(ctx)
      // The receive leg passes the gate and blocks INSIDE the injection act.
      leg <- weixin
        .deliver(WeixinIlinkBridgePlugin.Inbound(Some("wx_u1"), Some("hi"), Some("wm1")))
        .start
      _ <- entered.get // deterministic: the act is in flight, past both gates
      stopFiber <- (weixin.stop *> log.update(_ :+ "stop-done")).start
      _ <- release.complete(()) // release under ANY interleaving — the drain owes this act
      verdict <- leg.joinWithNever
      _ <- stopFiber.join
      events <- log.get
      _ = assertEquals(verdict, WeixinIlinkBridgePlugin.Verdict.Injected("s1"))
      // The closed boundary: the admitted leg completes before stop returns.
      _ = assertEquals(events, List("injection-done:s1", "stop-done"), s"events=$events")
      _ = assert(weixin.drainSettled, "the drain must have settled")
      // Post-stop legs stay closed.
      late <- weixin.deliver(WeixinIlinkBridgePlugin.Inbound(Some("wx_u1"), Some("late"), Some("wm-late")))
      _ = assertEquals(late, WeixinIlinkBridgePlugin.Verdict.Dropped("adapter-not-started"))
    yield ()

  test("feishu boundary: a send admitted before stop completes BEFORE stop returns"):
    val root = tmpRoot("nb-boundary-fs-")
    writeDevice(root, "dev-fs-boundary")
    val bind = bindingFor("fp-fs-boundary")
    seedBothChannels(root)
    assert(InstanceRoleStore.setRole(root, InstanceRoleStore.InstanceRole.Primary, "test", bind).isRight)

    for
      entered <- Deferred[IO, Unit]
      release <- Deferred[IO, Unit]
      log <- Ref.of[IO, List[String]](Nil)
      sessions = List(sessionWithBridges("s1", "oc_1", "wx_u1"))
      ctx = blockingInjectContext(sessions, entered, release, log)
      mgr <- BridgeManager.create(ctx)
      feishu = new FeishuBridgePlugin(
        root,
        send = (_, _, _, chatId, text) =>
          entered.complete(()).void *> release.get *> log
            .update(_ :+ s"send-done:$chatId")
            .as(FeishuChannel.SendResult(true, Some("fm-1"), 0, "ok", "", "chat_id")),
        pinnedCreds = Some(FeishuCredentials.Credential("cli_synth", "sec", "test")),
        readBinding = bind,
        connectSeam = Some(() => ())
      )
      _ <- SocialBridgeRoleSync.syncAll(
        mgr,
        root,
        readBinding = bind,
        feishuFactory = _ => feishu,
        weixinFactory = _ => new WeixinIlinkBridgePlugin(root, readBinding = bind)
      )
      _ <- feishu.rebuildRoutes(ctx)
      leg <- feishu.reply("s1", "outbound-under-drain").start
      _ <- entered.get // deterministic: the send is in flight at the seam
      stopFiber <- (feishu.stop *> log.update(_ :+ "stop-done")).start
      _ <- release.complete(())
      _ <- leg.joinWithNever
      _ <- stopFiber.join
      events <- log.get
      _ = assertEquals(events, List("send-done:oc_1", "stop-done"), s"events=$events")
      _ = assert(feishu.drainSettled)
      // Post-stop sends stay closed (no new send after stop returned).
      _ <- feishu.reply("s1", "late-after-stop")
      events2 <- log.get
      _ = assertEquals(events2, List("send-done:oc_1", "stop-done"), s"events=$events2")
    yield ()

  test("feishu boundary: an intake-admitted injection completes BEFORE stop returns; post-stop intake stays closed"):
    val root = tmpRoot("nb-boundary-fsi-")
    writeDevice(root, "dev-fsi-boundary")
    val bind = bindingFor("fp-fsi-boundary")
    seedBothChannels(root)
    assert(InstanceRoleStore.setRole(root, InstanceRoleStore.InstanceRole.Primary, "test", bind).isRight)

    for
      entered <- Deferred[IO, Unit]
      release <- Deferred[IO, Unit]
      log <- Ref.of[IO, List[String]](Nil)
      sessions = List(sessionWithBridges("s1", "oc_1", "wx_u1"))
      ctx = blockingInjectContext(sessions, entered, release, log)
      mgr <- BridgeManager.create(ctx)
      feishu = new FeishuBridgePlugin(
        root,
        send = (_, _, _, chatId, text) => IO.pure(FeishuChannel.SendResult(true, Some("fm-2"), 0, "ok", "", "chat_id")),
        pinnedCreds = Some(FeishuCredentials.Credential("cli_synth", "sec", "test")),
        readBinding = bind,
        connectSeam = Some(() => ())
      )
      _ <- SocialBridgeRoleSync.syncAll(
        mgr,
        root,
        readBinding = bind,
        feishuFactory = _ => feishu,
        weixinFactory = _ => new WeixinIlinkBridgePlugin(root, readBinding = bind)
      )
      _ <- feishu.rebuildRoutes(ctx)
      feishuIn = FeishuMessage
        .inboundFrom(
          eventId = Some("evt_boundary"),
          messageId = Some("m-boundary"),
          chatId = Some("oc_1"),
          messageType = Some("text"),
          contentRaw = Some("""{"text":"hello"}"""),
          createTime = None
        )
        .toOption
        .get
      leg <- feishu.intake(ctx, feishuIn).start
      _ <- entered.get
      stopFiber <- (feishu.stop *> log.update(_ :+ "stop-done")).start
      _ <- release.complete(())
      _ <- leg.joinWithNever
      _ <- stopFiber.join
      events <- log.get
      _ = assertEquals(events, List("injection-done:s1", "stop-done"), s"events=$events")
      _ = assert(feishu.drainSettled)
      // Post-stop intake stays closed — the late callback arm, re-asserted.
      _ <- feishu.intake(ctx, feishuIn)
      events2 <- log.get
      _ = assertEquals(events2, List("injection-done:s1", "stop-done"), s"events=$events2")
    yield ()

  // ── 2. Bounded drain honesty: a timed-out drain is reported, never success ──

  test("weixin bounded drain: stop returns with the straggler honestly outstanding (drainSettled=false), then settles"):
    val root = tmpRoot("nb-boundary-timeout-")
    writeDevice(root, "dev-timeout-boundary")
    val bind = bindingFor("fp-timeout-boundary")
    seedBothChannels(root)
    assert(InstanceRoleStore.setRole(root, InstanceRoleStore.InstanceRole.Primary, "test", bind).isRight)

    for
      entered <- Deferred[IO, Unit]
      release <- Deferred[IO, Unit]
      log <- Ref.of[IO, List[String]](Nil)
      sessions = List(sessionWithBridges("s1", "oc_1", "wx_u1"))
      ctx = blockingInjectContext(sessions, entered, release, log)
      mgr <- BridgeManager.create(ctx)
      weixin = new WeixinIlinkBridgePlugin(
        root,
        send = _ =>
          (to, text) =>
            entered.complete(()).void *> release.get *> log
              .update(_ :+ s"send-done:$to")
              .as(WeixinOutboundAdapter.SendResult(true, true, Some("wm-3"), 0, "ok")),
        readBinding = bind,
        drainBoundMillis = 150L // tiny offline bound for the deterministic timeout
      )
      _ <- SocialBridgeRoleSync.syncAll(
        mgr,
        root,
        readBinding = bind,
        feishuFactory = _ => new FeishuBridgePlugin(root, readBinding = bind, connectSeam = Some(() => ())),
        weixinFactory = _ => weixin
      )
      _ <- weixin.rebuildRoutes(ctx)
      leg <- weixin.reply("s1", "still-on-the-wire").start
      _ <- entered.get
      stopDone <- Deferred[IO, Unit]
      stopFiber <- (weixin.stop *> log.update(_ :+ "stop-done") *> stopDone.complete(())).start
      _ <- stopDone.get // stop returned — the bounded window expired with the send outstanding
      _ = assert(!weixin.drainSettled, "the timed-out drain must answer false, never hide the straggler")
      events1 <- log.get
      _ = assertEquals(events1, List("stop-done"), s"events=$events1")
      _ <- release.complete(())
      _ <- leg.joinWithNever
      events2 <- log.get
      // The residual leg completes after stop — that is the bounded, honestly
      // reported residual (the demotion caller sees drainSettled=false and
      // must not report success; the send itself was already handed upstream).
      _ = assertEquals(events2, List("stop-done", "send-done:wx_u1"), s"events=$events2")
      _ <- stopFiber.join
      _ = assert(weixin.drainSettled, "the counter must settle once the straggler finishes")
    yield ()

  // ── 3. Route face: settled demote keeps 200+status; unsettled demote is 503 demotion_incomplete ──

  private val NullBackend = null.asInstanceOf[sttp.client4.StreamBackend[IO, sttp.capabilities.fs2.Fs2Streams[IO]]]

  private def mkResources(bridgeManager: Option[BridgeManager]): SharedResources =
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
      historyArchiver = HistoryArchiver.fileSystem(os.temp.dir() / "demote-boundary-archives"),
      fileLockManager = FileLockManager.create.unsafeRunSync(),
      sessionModelOverrides = cats.effect.Ref.unsafe[IO, Map[String, ModelCandidate]](Map.empty),
      providerRegistry = new nebflow.llm.ProviderRegistry(configRef, NullBackend),
      healthMonitor = nebflow.llm.ProviderHealthMonitor(null),
      actorSystem = null,
      voiceMutedRef = cats.effect.Ref.unsafe[IO, Boolean](false),
      friendService = None,
      bridgeManager = bridgeManager
    )

  private def mkRoutes(sessions: GatewaySessionStore, bridgeManager: Option[BridgeManager]): HttpRoutes[IO] =
    new RestApiRoutes(
      tokenRef = cats.effect.Ref.unsafe[IO, String](TestToken),
      sessions = sessions,
      configRef = cats.effect.Ref.unsafe[IO, NebflowServiceConfig](
        NebflowServiceConfig(llm = ServiceLlmConfig(providers = Map.empty))
      ),
      sharedResources = mkResources(bridgeManager),
      sessionStore = null,
      wsRoutes = null
    ).presenceWsRoutes(wsb)

  private def cookieReq(method: Method, sid: String, body: Option[Json]): Request[IO] =
    val r = Request[IO](method, Uri.unsafeFromString("/instance/role")).addCookie(GatewaySessionStore.CookieName, sid)
    body.map(r.withEntity).getOrElse(r)

  private def run(routes: HttpRoutes[IO], req: Request[IO]): IO[(Response[IO], Json)] =
    routes(req).value.flatMap {
      case None => IO(fail(s"${req.method} /instance/role fell through"))
      case Some(matched) => matched.as[Json].map(b => (matched, b))
    }

  private def withDataRoot[A](root: os.Path)(io: IO[A]): IO[A] =
    val original = PathUtil.dataRoot
    PathUtil.setDataRoot(root)
    io.guarantee(IO(PathUtil.setDataRoot(original)))

  test("route face: a settled demotion keeps the 200 + status shape; teardown unregisters both bridges"):
    val root = tmpRoot("nb-boundary-route-ok-")
    writeDevice(root, "dev-route-ok")
    val bind = bindingFor("fp-route-ok")
    seedBothChannels(root)
    assert(InstanceRoleStore.setRole(root, InstanceRoleStore.InstanceRole.Primary, "test", bind).isRight)

    withDataRoot(root) {
      for
        sessions <- GatewaySessionStore.create()
        record <- sessions.create(SyntheticAccount, GatewaySessionStore.OriginRelayMint, "test")
        log <- Ref.of[IO, List[String]](Nil)
        ctx = recordingInjectContext(List(sessionWithBridges("s1", "oc_1", "wx_u1")), log)
        mgr <- BridgeManager.create(ctx)
        weixin = new WeixinIlinkBridgePlugin(
          root,
          send = _ => (to, text) => IO.pure(WeixinOutboundAdapter.SendResult(true, true, Some("wm-4"), 0, "ok")),
          readBinding = bind
        )
        _ <- SocialBridgeRoleSync.syncAll(
          mgr,
          root,
          readBinding = bind,
          feishuFactory = _ => new FeishuBridgePlugin(root, readBinding = bind, connectSeam = Some(() => ())),
          weixinFactory = _ => weixin
        )
        namesBefore <- mgr.registeredNames
        _ = assertEquals(namesBefore, Set("feishu", "weixin-ilink"))
        routes = mkRoutes(sessions, Some(mgr))
        (resp, body) <- run(
          routes,
          cookieReq(Method.PUT, record.sessionId, Some(Json.obj("role" -> "follower".asJson)))
        )
        // Quiet plugins: the drain settles instantly — the pre-existing success shape.
        _ = assertEquals(resp.status, Status.Ok)
        _ = assertEquals(body.hcursor.downField("role").as[String], Right("follower"))
        _ = assertEquals(body.hcursor.downField("socialChannelsAllowed").as[Boolean], Right(false))
        namesAfter <- mgr.registeredNames
        _ = assertEquals(namesAfter, Set.empty[String])
      yield ()
    }

  test("route face: an unsettled demotion answers 503 demotion_incomplete with the persisted status — never success"):
    val root = tmpRoot("nb-boundary-route-503-")
    writeDevice(root, "dev-route-503")
    val bind = bindingFor("fp-route-503")
    seedBothChannels(root)
    assert(InstanceRoleStore.setRole(root, InstanceRoleStore.InstanceRole.Primary, "test", bind).isRight)

    withDataRoot(root) {
      for
        entered <- Deferred[IO, Unit]
        release <- Deferred[IO, Unit]
        log <- Ref.of[IO, List[String]](Nil)
        sessions <- GatewaySessionStore.create()
        record <- sessions.create(SyntheticAccount, GatewaySessionStore.OriginRelayMint, "test")
        ctx = blockingInjectContext(List(sessionWithBridges("s1", "oc_1", "wx_u1")), entered, release, log)
        mgr <- BridgeManager.create(ctx)
        weixin = new WeixinIlinkBridgePlugin(
          root,
          send = _ =>
            (to, text) =>
              entered.complete(()).void *> release.get *> log
                .update(_ :+ s"send-done:$to")
                .as(WeixinOutboundAdapter.SendResult(true, true, Some("wm-5"), 0, "ok")),
          readBinding = bind,
          drainBoundMillis = 200L
        )
        _ <- SocialBridgeRoleSync.syncAll(
          mgr,
          root,
          readBinding = bind,
          feishuFactory = _ => new FeishuBridgePlugin(root, readBinding = bind, connectSeam = Some(() => ())),
          weixinFactory = _ => weixin
        )
        _ <- weixin.rebuildRoutes(ctx)
        // A send is in flight at the seam when the demotion arrives.
        leg <- weixin.reply("s1", "in-flight-at-demotion").start
        _ <- entered.get
        routes = mkRoutes(sessions, Some(mgr))
        (resp, body) <- run(
          routes,
          cookieReq(Method.PUT, record.sessionId, Some(Json.obj("role" -> "follower".asJson)))
        )
        _ = assertEquals(resp.status, Status.ServiceUnavailable)
        _ = assertEquals(body.hcursor.downField("error").as[String], Right("demotion_incomplete"))
        // The body carries the PERSISTED status — honest about what did and did not finish.
        st = body.hcursor.downField("status")
        _ = assertEquals(st.downField("role").as[String], Right("follower"))
        _ = assertEquals(st.downField("socialChannelsAllowed").as[Boolean], Right(false))
        // Teardown happened regardless (the route says the DRAIN did not settle, not that teardown failed).
        names <- mgr.registeredNames
        _ = assertEquals(names, Set.empty[String])
        _ = assert(!weixin.drainSettled, "the route must not claim the shutdown completed")
        _ <- release.complete(())
        _ <- leg.joinWithNever
        _ = assert(weixin.drainSettled)
      yield ()
    }

  // ── 4. First registration refused for an unreadable fingerprint: the admin face claims neither follower nor migratability ──

  test(
    "fingerprint-unreadable refusal: write face rejects with zero write; read face stays true unregistered legacy, no role or migratability claim"
  ):
    val root = tmpRoot("nb-fpunreadable-reject-")
    writeDevice(root, "dev-a")
    val resolver = bindingFor("fp-machine-a")
    // The machine whose fingerprint cannot be read: a binding WITHOUT hash evidence.
    val unreadable = InstanceRoleStore.DeviceBinding("dev-a", None)

    val refused = InstanceRoleStore.setRole(
      root,
      InstanceRoleStore.InstanceRole.Follower,
      "test",
      _ => Right(unreadable)
    )
    // Write face: refused, with a reason that names the missing evidence and
    // claims NO achieved role and NO migratability.
    assert(refused.isLeft, "hash-less binding must be refused")
    val reason = refused.left.getOrElse("")
    assert(reason.contains("fingerprint"), s"reason must name the fingerprint: $reason")
    assert(reason.contains("fail-closed"), s"reason must name fail-closed: $reason")
    assert(!reason.contains("follower"), s"reason must not claim the target is follower: $reason")
    assert(!reason.toLowerCase.contains("migrat"), s"reason must not claim migratability: $reason")
    // Zero write: the instance stays TRULY unregistered legacy — not "follower pending", not "migrating".
    assert(!os.exists(InstanceRoleStore.rolePath(root)), "the refused registration must not write a role file")
    val res = InstanceRoleStore.resolve(root, resolver)
    assertEquals(res, InstanceRoleStore.RoleResolution.Unregistered)
    // Read face: the honest legacy status — standalone, channels allowed — and
    // no field anywhere claiming the target is a follower or is migratable.
    val st = InstanceRoleStore.statusJson(root, resolver)
    assertEquals(st.hcursor.downField("status").as[String], Right("unregistered"))
    assertEquals(st.hcursor.downField("role").as[String], Right("standalone"))
    assertEquals(st.hcursor.downField("socialChannelsAllowed").as[Boolean], Right(true))
    assert(!st.noSpaces.toLowerCase.contains("migrat"), s"status must not claim migratability: $st")

end FollowerDemotionBoundarySpec
