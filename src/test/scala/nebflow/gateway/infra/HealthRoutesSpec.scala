package nebflow.gateway.infra

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import io.circe.Json
import munit.FunSuite
import nebflow.agent.SharedResources
import nebflow.core.compact.HistoryArchiver
import nebflow.core.task.FileTaskStore
import nebflow.core.tools.{BgTaskOutputDisk, BgTaskOutputStore, BgTaskRegistry, FileLockManager}
import nebflow.gateway.*
import nebflow.llm.ModelCandidate
import nebflow.neblink.core.*
import nebflow.shared.*
import org.http4s.*
import org.http4s.server.Router
import org.typelevel.ci.CIString
import scala.jdk.CollectionConverters.*

/**
 * 同机近路探测面（本地加速 M1 引擎侧批 ②/④；接口契约 = v2 §3.3 步骤1-2/5）：
 *
 *  - **deviceId 身份核对锚**：`GET /api/health` 在**环回腿**上并 `deviceId` 键
 *    （本机已铸身份时）；LAN/公网腿与未铸身份 = 默认载荷逐字节不变（键缺席）
 *    ——deviceId 不因本批变成 LAN 可枚举量，门户读不到 ⇒ 不切换（批 ④ 降级
 *    = 停留门户现状）。
 *  - **CORS 白名单**：只有「环回腿 ∧ Origin = 门户 origin（brand.conf
 *    portalUrl / 门户 env 覆盖）」的请求拿到 CORS 应答（回显 origin + PNA 预
 *    检头，nf-reach 同族）；其他 origin（含任意 localhost 端口页面与公网站点）
 *    零 CORS 头 ⇒ 浏览器读不到探测应答 ⇒ 近路判定不成立。`OPTIONS /health`
 *    预检腿同闸应答（此前落 404 ⇒ Chromium 私网预检必败）。
 *
 * 挂载形状 = 生产同款 `Router("/api" -> routes.routes)`（DeviceFaceHardeningRoutesSpec
 * 先例）；环回/非环回腿用 SpecRequests 的地址族驱动。
 */
class HealthRoutesSpec extends FunSuite:

  private val TestToken = "test-token-health-probe"
  private val tempRoot: os.Path = os.pwd / "target" / "test-health-nearpath"
  PathUtil.setDataRoot(tempRoot)
  os.remove.all(tempRoot)
  os.makeDir.all(tempRoot)

  private val NullBackend =
    null.asInstanceOf[sttp.client4.StreamBackend[IO, sttp.capabilities.fs2.Fs2Streams[IO]]]

  private def mkResources: SharedResources =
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
      historyArchiver = HistoryArchiver.fileSystem(os.temp.dir() / "health-nearpath-spec-archives"),
      fileLockManager = FileLockManager.create.unsafeRunSync(),
      sessionModelOverrides = cats.effect.Ref.unsafe[IO, Map[String, ModelCandidate]](Map.empty),
      providerRegistry = new nebflow.llm.ProviderRegistry(
        cats.effect.Ref
          .unsafe[IO, NebflowServiceConfig](NebflowServiceConfig(llm = ServiceLlmConfig(providers = Map.empty))),
        NullBackend
      ),
      healthMonitor = nebflow.llm.ProviderHealthMonitor(null),
      actorSystem = null,
      voiceMutedRef = cats.effect.Ref.unsafe[IO, Boolean](false),
      friendService = None
    )

  private val routes = new RestApiRoutes(
    tokenRef = cats.effect.Ref.unsafe[IO, String](TestToken),
    configRef = cats.effect.Ref.unsafe[IO, NebflowServiceConfig](
      NebflowServiceConfig(llm = ServiceLlmConfig(providers = Map.empty))
    ),
    sharedResources = mkResources,
    sessionStore = null,
    wsRoutes = null
  )

  /** 生产挂载形状：/api 前缀（health 域在级联首位）。 */
  private val app = Router("/api" -> routes.routes).orNotFound

  private def req(
    method: Method = Method.GET,
    path: String = "/api/health",
    origin: Option[String] = None,
    remote: Option[com.comcast.ip4s.SocketAddress[com.comcast.ip4s.IpAddress]] = Some(SpecRequests.LoopbackV4)
  ): Request[IO] =
    val base = Request[IO](method, Uri.unsafeFromString(path))
    val withO = origin.fold(base)(o => base.putHeaders(Header.Raw(CIString("Origin"), o)))
    SpecRequests.withRemote(withO, remote)

  private def serve(r: Request[IO]): Response[IO] = app(r).unsafeRunSync()

  private def bodyJson(r: Response[IO]): Json =
    io.circe.parser.parse(r.bodyText.compile.string.unsafeRunSync()).getOrElse(Json.Null)

  private def header(r: Response[IO], name: String): Option[String] =
    r.headers.headers.find(h => h.name.toString.equalsIgnoreCase(name)).map(_.value)

  // ── deviceId 身份核对锚（批 ②）──────────────────────────────────────────

  test("loopback leg + enrolled identity: the payload carries deviceId"):
    val id = nebflow.neblink.core.DeviceIdentity.loadOrCreate.unsafeRunSync()
    val resp = serve(req())
    assertEquals(resp.status, Status.Ok)
    val served = bodyJson(resp).hcursor.downField("deviceId").as[String].toOption
    assertEquals(served, Some(id.deviceId), "the loopback probe must carry the machine identity (v2 §3.3 step 2)")

  test("non-loopback leg: payload unchanged — no deviceId key (not LAN-enumerable)"):
    val _ = nebflow.neblink.core.DeviceIdentity.loadOrCreate.unsafeRunSync()
    val served = bodyJson(serve(req(remote = Some(SpecRequests.Lan))))
    assert(!served.hcursor.downField("deviceId").succeeded, "LAN leg must not learn the deviceId")

  test("loopback leg + NO identity on the data root: payload unchanged (unenrolled fallback = stay put)"):
    os.remove.all(tempRoot / "device.json")
    val served = bodyJson(serve(req()))
    assertEquals(served.hcursor.downField("status").as[String].toOption, Some("ok"))
    assert(!served.hcursor.downField("deviceId").succeeded, "unenrolled: the probe cannot confirm identity")

  // ── CORS 白名单（批 ② + ④ 降级语义）────────────────────────────────────

  private val PortalOrigin =
    HealthRoutes
      .canonicalOrigin(nebflow.shared.Branding.portalUrl)
      .getOrElse(sys.error("brand portalUrl must carry an origin"))

  test("loopback + portal origin: CORS echo + PNA answer (the near-path probe is browser-readable)"):
    val resp = serve(req(origin = Some(PortalOrigin)))
    assertEquals(resp.status, Status.Ok)
    assertEquals(header(resp, "Access-Control-Allow-Origin"), Some(PortalOrigin))
    assertEquals(header(resp, "Access-Control-Allow-Private-Network"), Some("true"))
    assertEquals(header(resp, "Vary"), Some("Origin"))

  test("loopback + foreign origin (evil site / other localhost port): NO CORS headers — browser cannot read"):
    for origin <- List("https://evil.example", "http://localhost:9999", "null") do
      val resp = serve(req(origin = Some(origin)))
      assertEquals(header(resp, "Access-Control-Allow-Origin"), None, s"origin=$origin must get no ACAO")
      assertEquals(header(resp, "Access-Control-Allow-Private-Network"), None, s"origin=$origin must get no PNA")

  test("non-loopback + portal origin: NO CORS headers (the probe face is loopback-only)"):
    val resp = serve(req(origin = Some(PortalOrigin), remote = Some(SpecRequests.Lan)))
    assertEquals(header(resp, "Access-Control-Allow-Origin"), None)

  test("no Origin header (server-side watchdog): response shape byte-stable — no CORS headers"):
    val resp = serve(req(origin = None))
    assertEquals(header(resp, "Access-Control-Allow-Origin"), None)
    assertEquals(bodyJson(resp).hcursor.downField("status").as[String].toOption, Some("ok"))

  test("OPTIONS preflight: whitelisted origin gets the full preflight answer; others get a bare 204"):
    val ok = serve(req(method = Method.OPTIONS, origin = Some(PortalOrigin)))
    assertEquals(ok.status, Status.NoContent)
    assertEquals(header(ok, "Access-Control-Allow-Origin"), Some(PortalOrigin))
    assertEquals(header(ok, "Access-Control-Allow-Methods"), Some("GET, OPTIONS"))
    assertEquals(header(ok, "Access-Control-Allow-Private-Network"), Some("true"))
    val bad = serve(req(method = Method.OPTIONS, origin = Some("https://evil.example")))
    assertEquals(bad.status, Status.NoContent)
    assertEquals(header(bad, "Access-Control-Allow-Origin"), None)

  test("canonicalOrigin: default ports collapse, case folds, junk refuses"):
    assertEquals(HealthRoutes.canonicalOrigin("https://Example.com:443/portal"), Some("https://example.com"))
    assertEquals(HealthRoutes.canonicalOrigin("http://example.com:80"), Some("http://example.com"))
    assertEquals(HealthRoutes.canonicalOrigin("https://example.com:8443"), Some("https://example.com:8443"))
    assertEquals(HealthRoutes.canonicalOrigin("about:blank"), None)
    assertEquals(HealthRoutes.canonicalOrigin("not a url"), None)
    // the whitelist itself must contain the brand portal origin
    assert(
      HealthRoutes.allowedProbeOrigins.contains(PortalOrigin),
      s"whitelist must hold the portal origin: ${HealthRoutes.allowedProbeOrigins}"
    )

  // ── 本机近路短路批（2026-10-22 诊断修复批「本地点大文件触发重连」）──────────
  //
  //  腿 A：端口锚端点 `GET /api/health/loopback-info`（withAuth 门）——控制台页
  //        经隧道加载时先拿本机端口，再去环回 /health 探测核对 deviceId；
  //  腿 B：CORS 白名单并入中继 origin（brand.conf serverUrl）——控制台页
  //        （托管在中继 origin 下）的环回探测由此可读；其余 origin 照旧零头。

  private val RelayOrigin =
    HealthRoutes
      .canonicalOrigin(nebflow.shared.Branding.serverUrl)
      .getOrElse(sys.error("brand serverUrl must carry an origin"))

  test("loopback-info: bearer token answers the gateway port; no credential 403s"):
    val authed = serve(
      req(path = "/api/health/loopback-info")
        .putHeaders(Header.Raw(CIString("Authorization"), s"Bearer $TestToken"))
    )
    assertEquals(authed.status, Status.Ok)
    assertEquals(
      bodyJson(authed).hcursor.downField("port").as[Int].toOption,
      // 端口缺省锚随 Defaults.GatewayPort 单一来源（8080→6138 让渡批已落档，
      // 见 Defaults.scala 块注释）——本用例钉「loopback-info 应答 ctx.gatewayPort
      // 缺省锚」的接线语义，不断言具体数字。
      Some(nebflow.shared.Defaults.GatewayPort),
      "the near-path switch needs the local port anchor"
    )
    val anon = serve(req(path = "/api/health/loopback-info"))
    assertEquals(anon.status, Status.Forbidden, "the port anchor is session-gated")

  test("CORS whitelist covers the relay origin (the console page probes loopback while served from the relay)"):
    assert(
      HealthRoutes.allowedProbeOrigins.contains(RelayOrigin),
      s"whitelist must hold the relay origin: ${HealthRoutes.allowedProbeOrigins}"
    )
    val resp = serve(req(origin = Some(RelayOrigin)))
    assertEquals(resp.status, Status.Ok)
    assertEquals(header(resp, "Access-Control-Allow-Origin"), Some(RelayOrigin))
    assertEquals(header(resp, "Access-Control-Allow-Private-Network"), Some("true"))

  test("relay-origin CORS stays loopback-only (a foreign host probing this box gets no probe face)"):
    val resp = serve(req(origin = Some(RelayOrigin), remote = Some(SpecRequests.Lan)))
    assertEquals(header(resp, "Access-Control-Allow-Origin"), None)
    assertEquals(header(resp, "Access-Control-Allow-Private-Network"), None)

  // ── /api/shutdown 停机门安全契约（环回 ∧ 本机 Host ∧ 无 Origin ∧ BearerFileOnly）──

  private val DefaultPort = nebflow.shared.Defaults.brandDefaultPort

  private def mkShutdownTarget: (SharedResources, HttpApp[IO]) =
    val res = mkResources
    val sessions = GatewaySessionStore.create().unsafeRunSync()
    val r = new RestApiRoutes(
      tokenRef = cats.effect.Ref.unsafe[IO, String](TestToken),
      sessions = sessions,
      configRef = cats.effect.Ref.unsafe[IO, NebflowServiceConfig](
        NebflowServiceConfig(llm = ServiceLlmConfig(providers = Map.empty))
      ),
      sharedResources = res,
      sessionStore = null,
      wsRoutes = null
    )
    (res, Router("/api" -> r.routes).orNotFound)

  private def shutdownReq(
    method: Method,
    path: String = "/api/shutdown",
    host: Option[String] = Some(s"127.0.0.1:$DefaultPort"),
    origin: Option[String] = None,
    bearer: Option[String] = None,
    cookie: Option[String] = None,
    remote: Option[com.comcast.ip4s.SocketAddress[com.comcast.ip4s.IpAddress]] = Some(SpecRequests.LoopbackV4)
  ): Request[IO] =
    val base = Request[IO](method, Uri.unsafeFromString(path))
    val withHost = host.fold(base)(h => base.putHeaders(Header.Raw(CIString("Host"), h)))
    val withOrigin = origin.fold(withHost)(o => withHost.putHeaders(Header.Raw(CIString("Origin"), o)))
    val withBearer =
      bearer.fold(withOrigin)(t => withOrigin.putHeaders(Header.Raw(CIString("Authorization"), s"Bearer $t")))
    val withCookie = cookie.fold(withBearer)(c => withBearer.addCookie(GatewaySessionStore.CookieName, c))
    SpecRequests.withRemote(withCookie, remote)

  test("POST /api/shutdown: unauthenticated or wrong bearer on loopback is 403 and does NOT trigger drain"):
    val (res, target) = mkShutdownTarget
    val anon = target(shutdownReq(Method.POST)).unsafeRunSync()
    assertEquals(anon.status, Status.Forbidden)
    assertEquals(res.gatewayShutdown.tryGet.unsafeRunSync(), None)

    val wrong = target(shutdownReq(Method.POST, bearer = Some("wrong-synthetic-token"))).unsafeRunSync()
    assertEquals(wrong.status, Status.Forbidden)
    assertEquals(res.gatewayShutdown.tryGet.unsafeRunSync(), None)

  test("POST /api/shutdown: session cookie is rejected (BearerFileOnly) without triggering drain"):
    val res = mkResources
    val sessions = GatewaySessionStore.create().unsafeRunSync()
    val sid = sessions.create("owner-sub", GatewaySessionStore.OriginLocalTicket, "net-1").unsafeRunSync().sessionId
    val r = new RestApiRoutes(
      tokenRef = cats.effect.Ref.unsafe[IO, String](TestToken),
      sessions = sessions,
      configRef = cats.effect.Ref.unsafe[IO, NebflowServiceConfig](
        NebflowServiceConfig(llm = ServiceLlmConfig(providers = Map.empty))
      ),
      sharedResources = res,
      sessionStore = null,
      wsRoutes = null
    )
    val target = Router("/api" -> r.routes).orNotFound
    val resp = target(shutdownReq(Method.POST, cookie = Some(sid))).unsafeRunSync()
    assertEquals(resp.status, Status.Forbidden)
    assertEquals(res.gatewayShutdown.tryGet.unsafeRunSync(), None)

  test("POST /api/shutdown: non-loopback, invalid Host, or Origin present are 403 even with valid Bearer"):
    val (res, target) = mkShutdownTarget
    val lan =
      target(shutdownReq(Method.POST, bearer = Some(TestToken), remote = Some(SpecRequests.Lan))).unsafeRunSync()
    assertEquals(lan.status, Status.Forbidden)

    val badHost = target(shutdownReq(Method.POST, host = Some(s"evil.example:$DefaultPort"), bearer = Some(TestToken)))
      .unsafeRunSync()
    assertEquals(badHost.status, Status.Forbidden)

    val missingHost = target(shutdownReq(Method.POST, host = None, bearer = Some(TestToken))).unsafeRunSync()
    assertEquals(missingHost.status, Status.Forbidden)

    val withOrigin =
      target(shutdownReq(Method.POST, origin = Some(RelayOrigin), bearer = Some(TestToken))).unsafeRunSync()
    assertEquals(withOrigin.status, Status.Forbidden)

    assertEquals(res.gatewayShutdown.tryGet.unsafeRunSync(), None)

  test("POST /api/shutdown: authorized loopback owner triggers drain and is idempotent"):
    val (res, target) = mkShutdownTarget
    val first =
      target(shutdownReq(Method.POST, host = Some(s"localhost:$DefaultPort"), bearer = Some(TestToken))).unsafeRunSync()
    assertEquals(first.status, Status.Accepted)
    val j1 = bodyJson(first)
    assertEquals(j1.hcursor.downField("draining").as[Boolean].toOption, Some(true))
    assertEquals(j1.hcursor.downField("already").as[Boolean].toOption, Some(false))
    assertEquals(res.gatewayShutdown.tryGet.unsafeRunSync(), Some(()))

    val second =
      target(shutdownReq(Method.POST, host = Some(s"127.0.0.1:$DefaultPort"), bearer = Some(TestToken))).unsafeRunSync()
    assertEquals(second.status, Status.Accepted)
    val j2 = bodyJson(second)
    assertEquals(j2.hcursor.downField("draining").as[Boolean].toOption, Some(true))
    assertEquals(j2.hcursor.downField("already").as[Boolean].toOption, Some(true))

  test("GET /api/shutdown: read-only probe on loopback; rejected on non-loopback, bad Host, or Origin"):
    val (_, target) = mkShutdownTarget
    val ok = target(shutdownReq(Method.GET)).unsafeRunSync()
    assertEquals(ok.status, Status.Ok)
    assertEquals(bodyJson(ok).hcursor.downField("door").as[String].toOption, Some("drain-exit"))
    assertEquals(bodyJson(ok).hcursor.downField("draining").as[Boolean].toOption, Some(false))

    assertEquals(
      target(shutdownReq(Method.GET, remote = Some(SpecRequests.Lan))).unsafeRunSync().status,
      Status.Forbidden
    )
    assertEquals(
      target(shutdownReq(Method.GET, host = Some("evil.example:6138"))).unsafeRunSync().status,
      Status.Forbidden
    )
    assertEquals(target(shutdownReq(Method.GET, origin = Some(RelayOrigin))).unsafeRunSync().status, Status.Forbidden)

  // ── 停机门 × 在跑后台任务（作者令 2026-11-29「热重启必须保护在跑后台任务」）──
  //
  // 病灶（红②基线）：门 = 直接 complete gatewayShutdown（HealthRoutes POST /shutdown）
  // ——**不做任何在飞判定** ⇒ ops/stand-restart.sh --hot 经门重启时，任何在跑后台
  // 任务（等待型/服务型）都被 JVM 关机钩子（shell.scala ShellSession 伴生对象，
  // unsafeRunAndForget 竞速）best-effort 强杀，或钩子输掉竞速时孤儿化——两态都
  // 无账、无接管、无列出。裁定：不能安全接管的活跃任务必须**阻止重启并列出原因**。
  // 修复语义：`?intent=restart`（脚本重启腿）在 BgTaskRegistry.restartBlockers
  // 非空时 fail-closed 409（脚本既有非 2xx ⇒ exit 4 不降级强停）；无 intent
  // （纯停机腿）保持 202 原语义（停机本意即结束进程，但补 WARN 列出将失联任务）。
  // 复验裁定 2026-11-29（#3441 FAIL①）：阻断集含 persistent **远端**——重启后本侧
  // 等待/取消/结果腿全失，「对端进程存活」≠「本侧可接管」，列名原因分开表述。

  test("RED② POST /api/shutdown?intent=restart must be 409 fail-closed while a background task runs"):
    val (res, target) = mkShutdownTarget
    BgTaskRegistry.register("job-door-red", "sess-door", "long build", "local").unsafeRunSync()
    try
      val resp = target(
        shutdownReq(Method.POST, path = "/api/shutdown?intent=restart", bearer = Some(TestToken))
      ).unsafeRunSync()
      assertEquals(
        resp.status,
        Status.Conflict,
        "restart-intent drain must refuse while a non-takeover-able task runs " +
          s"(got ${resp.status}; the shutdown hook would silently kill it)"
      )
      assertEquals(
        res.gatewayShutdown.tryGet.unsafeRunSync(),
        None,
        "the refusal must NOT trigger the drain Deferred (fail-closed)"
      )
      val detail = bodyJson(resp).hcursor.downField("detail").as[String].toOption.getOrElse("")
      assert(detail.contains("job-door-red"), s"the 409 body must LIST the blocking task; got: $detail")
      assert(detail.contains("no safe takeover"), "the 409 body must carry the no-takeover reason")
    finally BgTaskRegistry.unregister("job-door-red").unsafeRunSync()

  test("restart intent with a persistent LOCAL service task is 409 and lists the no-takeover reason"):
    val (res, target) = mkShutdownTarget
    BgTaskRegistry
      .register("job-door-svc", "sess-door", "dev server", "local", persistent = true)
      .unsafeRunSync()
    try
      val resp = target(
        shutdownReq(Method.POST, path = "/api/shutdown?intent=restart", bearer = Some(TestToken))
      ).unsafeRunSync()
      assertEquals(resp.status, Status.Conflict, "persistent local service task must block a restart-intent drain")
      val detail = bodyJson(resp).hcursor.downField("detail").as[String].toOption.getOrElse("")
      assert(detail.contains("job-door-svc"), s"service task must be listed: $detail")
      assert(detail.contains("killed/orphaned"), s"local service reason must be stated: $detail")
      assertEquals(res.gatewayShutdown.tryGet.unsafeRunSync(), None)
    finally BgTaskRegistry.unregister("job-door-svc").unsafeRunSync()

  test(
    "restart intent with a persistent REMOTE service task: 409 with jobId + no-takeover reason, task stays manageable, 202 when idle (#3441 FAIL①)"
  ):
    val (res, target) = mkShutdownTarget
    // 真实准入形状（RemoteExecutor.executeRemoteBackground 同参）：kind="remote" ∧
    // persistent=true 注册进统一在册账 + 在册即落账（Origin kind=remote）。测试 JVM
    // 内无可达对端设备 ⇒ 对端进程合成缺席（SYNTHETIC，明标）：门 / 在册账 / 盘账 /
    // 准入原语全部生产面，仅「对端进程」无真身。
    BgTaskOutputStore.enablePersistence(tempRoot / "door-remote-ledger")
    BgTaskRegistry
      .register("job-door-svc-r", "sess-door", "[peer-synthetic] dev server", "remote", persistent = true)
      .unsafeRunSync()
    BgTaskOutputStore
      .open(
        "job-door-svc-r",
        Some(
          BgTaskOutputStore.Origin(
            "remote",
            deviceName = "peer-synthetic",
            description = "[peer-synthetic] dev server",
            startedAtMs = 1L,
            sessionId = Some("sess-door")
          )
        )
      )
      .unsafeRunSync()
    try
      val resp = target(
        shutdownReq(Method.POST, path = "/api/shutdown?intent=restart", bearer = Some(TestToken))
      ).unsafeRunSync()
      assertEquals(resp.status, Status.Conflict, "persistent remote service task must block a restart-intent drain")
      val body = bodyJson(resp)
      assertEquals(body.hcursor.downField("busy").as[Boolean].toOption, Some(true))
      assertEquals(body.hcursor.downField("reason").as[String].toOption, Some("background-tasks-running"))
      val detail = body.hcursor.downField("detail").as[String].toOption.getOrElse("")
      assert(detail.contains("job-door-svc-r"), s"the 409 body must LIST the remote jobId: $detail")
      assert(detail.contains("remote service task(s)"), s"remote class must be named: $detail")
      assert(detail.contains("wait/cancel/result"), s"lost-legs reason must be stated: $detail")
      assert(
        detail.contains("peer process surviving is not takeover"),
        s"peer-alive ≠ takeover must be stated: $detail"
      )
      assertEquals(
        res.gatewayShutdown.tryGet.unsafeRunSync(),
        None,
        "refusal must stay fail-closed (no drain) for the remote class too"
      )
      // 仍可原实例管理：在册账里任务原样可查（阻断查询=门同源），盘账 start-meta
      // 仍 running——原实例继续持有等待/取消/结果腿。
      val rows = BgTaskRegistry.restartBlockers.unsafeRunSync()
      assert(rows.exists(_.jobId == "job-door-svc-r"), "the remote task must remain in the live registry (manageable)")
      val meta =
        BgTaskOutputDisk.readMeta(BgTaskOutputDisk.dir(tempRoot / "door-remote-ledger"), "job-door-svc-r")
      assertEquals(meta.map(_.status), Some("running"), "start-meta must stay running (instance still owns the task)")
      // 转闲（任务结束 + 注销）→ 同门 202 draining。
      BgTaskOutputStore.finalizeTask("job-door-svc-r", "completed", Some(0), None).unsafeRunSync()
      BgTaskRegistry.unregister("job-door-svc-r").unsafeRunSync()
      val ok = target(
        shutdownReq(Method.POST, path = "/api/shutdown?intent=restart", bearer = Some(TestToken))
      ).unsafeRunSync()
      assertEquals(ok.status, Status.Accepted, "once the remote task is gone, the same door proceeds (202 draining)")
      assertEquals(bodyJson(ok).hcursor.downField("draining").as[Boolean].toOption, Some(true))
    finally BgTaskRegistry.unregister("job-door-svc-r").unsafeRunSync()

  test("restart intent with NO background tasks proceeds (202 — the door gate is regression-free when idle)"):
    val (res, target) = mkShutdownTarget
    val resp = target(
      shutdownReq(Method.POST, path = "/api/shutdown?intent=restart", bearer = Some(TestToken))
    ).unsafeRunSync()
    assertEquals(resp.status, Status.Accepted, "idle engine: restart-intent drain proceeds as before")
    assertEquals(res.gatewayShutdown.tryGet.unsafeRunSync(), Some(()))

  test("plain stop (no intent) keeps 202 semantics even with a background task running"):
    val (res, target) = mkShutdownTarget
    BgTaskRegistry.register("job-door-stop", "sess-door", "dev server", "local", persistent = true).unsafeRunSync()
    try
      val resp =
        target(shutdownReq(Method.POST, bearer = Some(TestToken))).unsafeRunSync()
      assertEquals(resp.status, Status.Accepted, "plain app-stop keeps its drain semantics")
      assertEquals(res.gatewayShutdown.tryGet.unsafeRunSync(), Some(()))
    finally BgTaskRegistry.unregister("job-door-stop").unsafeRunSync()

  test(
    "POST /api/shutdown?intent=restart&dryRun=true: returns 409 + tasks when busy and 200 busy=false when idle, never triggering drain"
  ):
    val (res, target) = mkShutdownTarget
    BgTaskRegistry.register("job-dry-run", "sess-dry", "dry run task", "local", persistent = false).unsafeRunSync()
    try
      val busyResp = target(
        shutdownReq(Method.POST, path = "/api/shutdown?intent=restart&dryRun=true", bearer = Some(TestToken))
      ).unsafeRunSync()
      assertEquals(busyResp.status, Status.Conflict)
      val busyJson = bodyJson(busyResp)
      assertEquals(busyJson.hcursor.downField("busy").as[Boolean].toOption, Some(true))
      assert(
        busyJson.hcursor.downField("tasks").as[List[String]].getOrElse(Nil).exists(_.contains("job-dry-run")),
        s"tasks array must list running job: $busyJson"
      )
      assertEquals(res.gatewayShutdown.tryGet.unsafeRunSync(), None, "dryRun must never trigger drain")
    finally BgTaskRegistry.unregister("job-dry-run").unsafeRunSync()

    val freeResp = target(
      shutdownReq(Method.POST, path = "/api/shutdown?intent=restart&dryRun=true", bearer = Some(TestToken))
    ).unsafeRunSync()
    assertEquals(freeResp.status, Status.Ok)
    val freeJson = bodyJson(freeResp)
    assertEquals(freeJson.hcursor.downField("busy").as[Boolean].toOption, Some(false))
    assertEquals(res.gatewayShutdown.tryGet.unsafeRunSync(), None, "dryRun when idle must never trigger drain")

  // ── 客户端版本握手（去主机化 §6.1，作者令 2026-12-05 17:36「加版本握手，能提示升级」）
  //
  // 判据面（验收①–④的引擎半边）：
  //  · ① 带正确版本 ⇒ 服务端记录到版本（INFO 一行）+ 判定相容（upgrade=false）；
  //  · ② 伪装旧版本 ⇒ upgrade=true，且**照常 200**、既有键逐字不动（不硬拦、不 401）；
  //  · ③ 不发该头 ⇒ `readout` 恒空对象（deepMerge 恒等 ⇒ 载荷逐字节同基线）、
  //       零新增日志；空白头 = 缺头（同一条老客户端腿）；
  //  · ④ 版本串不可解析（`dev` / 乱串）⇒ 不提示（不假阳）。

  private def versionReq(version: Option[String]): Request[IO] =
    val r = req()
    version.fold(r)(v => r.putHeaders(Header.Raw(CIString(ClientVersionHandshake.HeaderName), v)))

  /** 该请求的握手读数（None = 老客户端腿：什么都不做）。 */
  private def compatOf(r: Request[IO]): Option[Json] =
    ClientVersionHandshake.reported(r).map(ClientVersionHandshake.compatJson)

  test("no version header: the handshake leg is a no-op (empty object ⇒ payload byte-identical)"):
    val bare = req()
    assertEquals(ClientVersionHandshake.reported(bare), None, "缺头 = 老客户端")
    assertEquals(ClientVersionHandshake.readout(bare).unsafeRunSync(), Json.obj(), "空对象 = deepMerge 恒等")
    // 空白/超长头同样是老客户端腿（不因空值改变任何字节）
    assertEquals(ClientVersionHandshake.reported(versionReq(Some("   "))), None)
    assertEquals(ClientVersionHandshake.reported(versionReq(Some("2" * 65))), None)

  test("no version header: the served payload is the base payload plus/exactly one key less (逐字 evidence)"):
    val bare = bodyJson(serve(req()))
    val withHeader = bodyJson(serve(versionReq(Some(nebflow.Version.string))))
    val bareKeys = bare.asObject.map(_.keys.toSet).getOrElse(Set.empty)
    val headerKeys = withHeader.asObject.map(_.keys.toSet).getOrElse(Set.empty)
    assertEquals(headerKeys -- bareKeys, Set(ClientVersionHandshake.Key), "带头请求只多这一个键")
    assertEquals(bareKeys -- headerKeys, Set.empty[String], "带头请求不得少任何既有键")
    assert(!bare.hcursor.downField(ClientVersionHandshake.Key).succeeded, "老客户端载荷里没有该键")
    for k <- bareKeys do
      assertEquals(bare.hcursor.downField(k).focus, withHeader.hcursor.downField(k).focus, s"既有键 $k 逐字不变")

  test("no version header: zero new log lines on the handshake logger (no WARN/ERROR either)"):
    val lbLogger = org.slf4j.LoggerFactory
      .getLogger("nebflow.gateway.ClientVersionHandshake")
      .asInstanceOf[ch.qos.logback.classic.Logger]
    val appender = new ch.qos.logback.core.read.ListAppender[ch.qos.logback.classic.spi.ILoggingEvent]
    appender.start()
    lbLogger.addAppender(appender)
    try
      assertEquals(serve(req()).status, Status.Ok)
      assertEquals(appender.list.size, 0, "老客户端腿一步日志都不该打")
    finally lbLogger.detachAppender(appender)

  test("current client version: recorded in ONE INFO line and judged compatible (验收①)"):
    val own = nebflow.Version.string
    val lbLogger = org.slf4j.LoggerFactory
      .getLogger("nebflow.gateway.ClientVersionHandshake")
      .asInstanceOf[ch.qos.logback.classic.Logger]
    val appender = new ch.qos.logback.core.read.ListAppender[ch.qos.logback.classic.spi.ILoggingEvent]
    appender.start()
    lbLogger.addAppender(appender)
    try
      val resp = serve(versionReq(Some(own)))
      assertEquals(resp.status, Status.Ok)
      val compat = bodyJson(resp).hcursor.downField(ClientVersionHandshake.Key)
      assertEquals(compat.downField("reported").as[String].toOption, Some(own))
      assertEquals(compat.downField("min").as[String].toOption, Some(own), "最低版本 = 本引擎包版本（单一真源）")
      assertEquals(compat.downField("upgrade").as[Boolean].toOption, Some(false), "同版本客户端不得被提示升级")
      val lines = appender.list.asScala.toList
      val hits = lines.filter(_.getLoggerName == "nebflow.gateway.ClientVersionHandshake")
      assertEquals(hits.size, 1, s"恰好一行记录，got=${hits.map(_.getFormattedMessage)}")
      val msg = hits.head.getFormattedMessage
      assert(msg.contains(s"reported=$own"), s"记录必须含上报版本: $msg")
      assert(msg.contains("verdict=ok"), s"记录必须含判定: $msg")
      assert(!lines.exists(_.getLevel.isGreaterOrEqual(ch.qos.logback.classic.Level.WARN)), "不得新增 WARN/ERROR")
    finally lbLogger.detachAppender(appender)

  test("faked old client: upgrade=true but the request is still served in full (兼容不硬拦，验收②)"):
    val resp = serve(versionReq(Some("2020.1.1")))
    assertEquals(resp.status, Status.Ok, "老客户端不许被拒（无 401/4xx）")
    val served = bodyJson(resp)
    assertEquals(served.hcursor.downField("status").as[String].toOption, Some("ok"), "既有键照旧")
    assertEquals(served.hcursor.downField("version").as[String].toOption, Some(nebflow.Version.string))
    val compat = served.hcursor.downField(ClientVersionHandshake.Key)
    assertEquals(compat.downField("reported").as[String].toOption, Some("2020.1.1"))
    assertEquals(compat.downField("min").as[String].toOption, Some(nebflow.Version.string))
    assertEquals(compat.downField("upgrade").as[Boolean].toOption, Some(true), "落后 ⇒ 提示升级")
    assert(served.hcursor.downField("providers").succeeded, "健康读数不因握手缺席/出现而变")

  test("unparseable or newer client version: never flagged (不假阳，验收④的服务端半边)"):
    for v <- List("dev", "garbage", "9999.9999.9") do
      val compat = compatOf(versionReq(Some(v))).getOrElse(fail(s"header must be read: $v"))
      assertEquals(
        compat.hcursor.downField("upgrade").as[Boolean].toOption,
        Some(false),
        s"version=$v must not be reported as old"
      )

  test("version ordering: pure comparator behind the verdict (单点序定义)"):
    // 主版本/段数：缺段 = 0
    assertEquals(nebflow.Version.compareVersions("2026.11.28", "2026.11.28"), Some(0))
    assertEquals(nebflow.Version.compareVersions("2026.11.28", "2026.11.28.0"), Some(0))
    assertEquals(nebflow.Version.compareVersions("2026.11.28", "2026.12.1"), Some(-1))
    assertEquals(nebflow.Version.compareVersions("2026.12.1", "2026.11.28"), Some(1))
    // 预发布序：同号预发布 < 正式版；预发布逐段比较
    assertEquals(nebflow.Version.compareVersions("2026.11.28-beta.1", "2026.11.28"), Some(-1))
    assertEquals(nebflow.Version.compareVersions("2026.11.28", "2026.11.28-beta.1"), Some(1))
    assertEquals(nebflow.Version.compareVersions("2026.11.28-beta.1", "2026.11.28-beta.2"), Some(-1))
    assertEquals(nebflow.Version.compareVersions("2026.11.28-beta.1", "2026.11.28-rc.1"), Some(-1))
    // 不可解析 ⇒ None（判定链据此不提示）
    assertEquals(nebflow.Version.compareVersions("dev", "2026.11.28"), None)
    assertEquals(nebflow.Version.compareVersions("2026.11.28", ""), None)
    assertEquals(nebflow.Version.compareVersions("1.2.x", "1.2.0"), None)
    // 现值形态自证：本引擎版本可解析（否则本批判定面形同虚设）
    assert(nebflow.Version.compareVersions(nebflow.Version.string, nebflow.Version.string).isDefined)

  test("root /health: GET and OPTIONS serve probeLocalEngine contract with loopback CORS + PNA"):
    val sessions = GatewaySessionStore.create().unsafeRunSync()
    val r = new RestApiRoutes(
      tokenRef = cats.effect.Ref.unsafe[IO, String](TestToken),
      sessions = sessions,
      configRef = cats.effect.Ref.unsafe[IO, NebflowServiceConfig](
        NebflowServiceConfig(llm = ServiceLlmConfig(providers = Map.empty))
      ),
      sharedResources = mkResources,
      sessionStore = null,
      wsRoutes = null
    )
    val app = Router("/api" -> r.routes, "/" -> HealthRoutes.rootHealthRoutes(r.restApiCtx)).orNotFound
    val getOk = app.run(req(path = "/health", origin = Some(PortalOrigin))).unsafeRunSync()
    assertEquals(getOk.status, Status.Ok)
    assertEquals(header(getOk, "Access-Control-Allow-Origin"), Some(PortalOrigin))
    assertEquals(header(getOk, "Access-Control-Allow-Private-Network"), Some("true"))
    assertEquals(header(getOk, "Vary"), Some("Origin"))
    assertEquals(bodyJson(getOk).hcursor.downField("status").as[String].toOption, Some("ok"))

    val optOk = app.run(req(method = Method.OPTIONS, path = "/health", origin = Some(PortalOrigin))).unsafeRunSync()
    assertEquals(optOk.status, Status.NoContent)
    assertEquals(header(optOk, "Access-Control-Allow-Origin"), Some(PortalOrigin))
    assertEquals(header(optOk, "Access-Control-Allow-Methods"), Some("GET, OPTIONS"))
    assertEquals(header(optOk, "Access-Control-Allow-Private-Network"), Some("true"))

    val getLan =
      app.run(req(path = "/health", origin = Some(PortalOrigin), remote = Some(SpecRequests.Lan))).unsafeRunSync()
    assertEquals(getLan.status, Status.Ok)
    assertEquals(header(getLan, "Access-Control-Allow-Origin"), None)

    val getEvil = app.run(req(path = "/health", origin = Some("https://evil.example"))).unsafeRunSync()
    assertEquals(getEvil.status, Status.Ok)
    assertEquals(header(getEvil, "Access-Control-Allow-Origin"), None)
end HealthRoutesSpec
