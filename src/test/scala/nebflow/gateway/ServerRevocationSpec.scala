package nebflow.gateway

import cats.effect.IO
import cats.effect.std.Dispatcher
import com.sun.net.httpserver.{HttpExchange, HttpServer}
import munit.CatsEffectSuite
import nebflow.agent.SharedResources
import nebflow.core.compact.HistoryArchiver
import nebflow.core.root.{AccountRoot, ActiveAccount}
import nebflow.core.task.FileTaskStore
import nebflow.core.tools.FileLockManager
import nebflow.llm.ModelCandidate
import nebflow.neblink.core.*
import nebflow.neblink.identity.{DeviceCredential, LogtoRefresh}
import nebflow.shared.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.*

import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

/**
 * **服务端吊销 ⇒ 本机自清、不得复活**（2026-11-26 批 ③，作者 18:18 定稿）。
 *
 * 作者场景（原话）：「官网是总设备管理、退出按每台设备……本机收到『服务端已吊销』的
 * 信号后必须自清本地凭据并断开 NebLink，**不得用 refresh token 自动复活**——否则
 * 官网点了退出，本机一会儿又活过来，作者会当成 bug」。
 *
 * 本件钉死状态转移的四段（对应派单 ①②③④）：
 *  ① 服务端不再认这份凭据（模拟 `POST /api/device/session` 回凭据族拒收）⇒ 本机
 *     清 `neblink/device.json`（含 `logto.refreshToken`）⇒ 状态面（`/api/neblink/
 *     status` 的 `enabled` 真值）变未登录；
 *  ② 正在跑的连接被拆（relay 客户端指针清空、隧道停摆）；
 *  ③ 重连/重登不得复活：重启后的自动登录腿在停摆门上**零请求**即返回，且盘上已
 *     没有 refresh token 可用 ⇒ 不再 `register` 重建设备行；
 *  ④ 反向判据（防误杀）：凭据**仍然有效**（交换 200）⇒ 只停摆、**不清**凭据；
 *     本进程刚铸过会话（kick-on-re-enroll 自己）⇒ 连证明交换都不发。
 *
 * 隔离纪律：dataRoot / machineRoot = 临时目录；上游 = 本机 mock HTTP（`HttpServer`，
 * 端口 0 自选，用毕即停）；零外联、不碰 6138。
 */
class ServerRevocationSpec extends CatsEffectSuite:

  private val SubA = "logto|user-A"
  private val DeviceToken = "dev-tok-1"

  private var tmpDir: java.nio.file.Path = null
  private var savedData: os.Path = scala.compiletime.uninitialized
  private var savedMachine: os.Path = scala.compiletime.uninitialized

  override def beforeEach(context: BeforeEach): Unit =
    super.beforeEach(context)
    savedData = PathUtil.dataRoot
    savedMachine = PathUtil.machineRoot
    tmpDir = Files.createTempDirectory("server-revocation-spec")
    PathUtil.setMachineRoot(os.Path(tmpDir, os.pwd))
    PathUtil.setDataRoot(os.Path(tmpDir, os.pwd))

  override def afterEach(context: AfterEach): Unit =
    PathUtil.setDataRoot(savedData)
    PathUtil.setMachineRoot(savedMachine)
    os.remove.all(os.Path(tmpDir, os.pwd))
    super.afterEach(context)

  private def machineRoot: os.Path = os.Path(tmpDir, os.pwd)

  // ── mock 上游（会话交换 + 设备登出） ────────────────────────────────────

  private final case class Mock(sessionStatus: Int, sessionBody: String):
    /** 可切换的应答（真机往返场景需要「先 200 铸会话，再 403 吊销」）。 */
    val status: AtomicInteger = new AtomicInteger(sessionStatus)
    val sessionCalls: AtomicInteger = new AtomicInteger(0)
    val legacyCalls: AtomicInteger = new AtomicInteger(0)
    val logoutCalls: AtomicInteger = new AtomicInteger(0)

  private def withMock[A](sessionStatus: Int, sessionBody: String)(inner: (Mock, String) => IO[A]): IO[A] =
    IO.blocking {
      val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
      val mock = Mock(sessionStatus, sessionBody)
      def respond(ex: HttpExchange, status: Int, body: String): Unit =
        ex.getRequestBody.transferTo(java.io.OutputStream.nullOutputStream())
        ex.getRequestBody.close()
        val bytes = body.getBytes(java.nio.charset.StandardCharsets.UTF_8)
        ex.getResponseHeaders.add("Content-Type", "application/json")
        ex.sendResponseHeaders(status, bytes.length.toLong)
        val out = ex.getResponseBody
        try out.write(bytes)
        finally
          out.close()
          ex.close()
      server.createContext(
        "/api/device/session",
        ex =>
          mock.sessionCalls.incrementAndGet()
          respond(ex, mock.status.get(), mock.sessionBody)
      )
      server.createContext(
        "/api/device/login",
        ex =>
          mock.legacyCalls.incrementAndGet()
          respond(ex, 200, """{"token":"legacy-1","networkId":"n1","deviceId":"d1","peers":[]}""")
      )
      server.createContext(
        "/api/device/logout",
        ex =>
          mock.logoutCalls.incrementAndGet()
          respond(ex, 200, """{"ok":true}""")
      )
      server.start()
      (server, mock, s"http://127.0.0.1:${server.getAddress.getPort}")
    }.flatMap { case (server, mock, url) => inner(mock, url).guarantee(IO.blocking(server.stop(0))) }

  // ── 夹具 ────────────────────────────────────────────────────────────────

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
      historyArchiver = HistoryArchiver.fileSystem(os.Path(tmpDir, os.pwd) / "archives"),
      fileLockManager = FileLockManager.create.unsafeRunSync(),
      sessionModelOverrides = cats.effect.Ref.unsafe[IO, Map[String, ModelCandidate]](Map.empty),
      providerRegistry = null,
      healthMonitor = null,
      actorSystem = null,
      voiceMutedRef = cats.effect.Ref.unsafe[IO, Boolean](false),
      friendService = None
    )

  /** 预置「本机已登录、连接在跑」：指针 + 凭据（含 refresh token）+ 活的 relay 客户端。 */
  private def seedSignedIn(serverUrl: String): IO[NeblinkClient] =
    for
      _ <- IO(AccountRoot.ensureAccountDir(machineRoot, SubA))
      _ <- IO(AccountRoot.writePointer(machineRoot, ActiveAccount(SubA, "a@example.com", "2026-11-26T10:00:00Z")))
      _ <- DeviceCredential.save(
        DeviceCredential(serverUrl, "n1", "d1", DeviceToken, Some(LogtoRefresh("rt-token", 1L, None)))
      )
    yield new NeblinkClient(
      NeblinkServerConfig(serverUrl, "n1", "s", deviceToken = Some(DeviceToken)),
      0
    )

  private def mkService(dispatcher: Dispatcher[IO], serverUrl: String): IO[NeblinkService] =
    for
      ms <- NeblinkService.create(0, dispatcher)
      _ <- ms.updateConfig(
        _.copy(
          enabled = true,
          neblinkServer = Some(NeblinkServerConfig(serverUrl, "n1", "s", deviceToken = Some(DeviceToken)))
        )
      )
    yield ms

  /** 生产装配点同款的吊销钩（唯一拆除实现 = `AuthRoutes.performLocalLogout`）。 */
  private def wireRevocationHook(ms: NeblinkService): IO[Unit] =
    for
      sessions <- GatewaySessionStore.create()
      api = new RestApiRoutes(
        tokenRef = cats.effect.Ref.unsafe[IO, String]("test-token-revocation"),
        sessions = sessions,
        configRef = cats.effect.Ref.unsafe[IO, NebflowServiceConfig](
          NebflowServiceConfig(llm = ServiceLlmConfig(providers = Map.empty))
        ),
        sharedResources = mkResources,
        sessionStore = null,
        wsRoutes = null,
        neblinkService = Some(ms)
      )
    yield ms.setRevocationHook(AuthRoutes.performLocalLogout(ms)(using api.restApiCtx))

  // ── ① ② ③：吊销 ⇒ 自清 + 拆连接 + 不复活 ───────────────────────────────

  test("① ② ③ server revocation ⇒ credential cleared, connection torn, and a restart cannot resurrect"):
    Dispatcher.parallel[IO].use { dispatcher =>
      withMock(403, """{"error":"Invalid device credential"}""") { (mock, url) =>
        for
          ms <- mkService(dispatcher, url)
          client <- seedSignedIn(url)
          _ <- IO(ms.setRelayClient(Some(client)))
          _ <- wireRevocationHook(ms)
          _ <- ms.reportServerDisconnect()
          revoked = ms.serverRevoked
          parked = ms.kickParked
          cred <- DeviceCredential.load
          cfg <- ms.neblinkConfig
          pointer = AccountRoot.readPointer(machineRoot)
          relayClient = ms.relayClientOpt
          probeCalls = mock.sessionCalls.get()
          // ③ 「再启不复活」：重启后的自动登录腿 = 带停摆门的客户端 + 盘上凭据（此刻已无）
          bootToken <- DeviceCredential.load.map(_.map(_.deviceToken))
          bootClient = new NeblinkClient(
            NeblinkServerConfig(url, "n1", "s", deviceToken = bootToken),
            0,
            autoLoginParked = IO(ms.kickParked)
          )
          boot <- bootClient.login("d1", "dev", "macos", Nil)
          callsAfterBoot = mock.sessionCalls.get()
        yield
          assert(revoked, "服务端不再认这份凭据 ⇒ 必须判定为吊销")
          assert(parked, "连接必须停摆（不再自动重连/重注册）")
          assertEquals(cred, None, "① device.json（含 logto.refreshToken）必须被清")
          assertEquals(cfg.enabled, false, "① 状态面（/api/neblink/status 的 enabled）必须变未登录")
          assertEquals(pointer, None, "账号面必须同步拆除（机器层指针清空）")
          assertEquals(relayClient, None, "② NebLink 客户端/连接必须被拆")
          assertEquals(probeCalls, 1, "吊销判定恰好一次证明交换（有界，不注册）")
          assertEquals(
            boot.swap.toOption,
            Some(NeblinkClient.KickParkedAutoLoginRefusal),
            "③ 重启后的自动登录腿原地拒绝"
          )
          assertEquals(callsAfterBoot, probeCalls, "③ 停摆门上零请求 ⇒ 不会 register 重建设备行")
          assertEquals(
            DeviceCredential.load.unsafeRunSync(),
            None,
            "③ 盘上没有 refresh token，重启也没有『复活』的材料"
          )
      }
    }

  // ── ④ 反向判据：凭据仍有效 ⇒ 只停摆、不清 ──────────────────────────────

  test("④ a credential the server still accepts ⇒ park only, the credential survives (no false revocation)"):
    Dispatcher.parallel[IO].use { dispatcher =>
      withMock(200, """{"token":"tok-1","networkId":"n1","deviceId":"d1","peers":[]}""") { (mock, url) =>
        for
          ms <- mkService(dispatcher, url)
          client <- seedSignedIn(url)
          _ <- IO(ms.setRelayClient(Some(client)))
          _ <- wireRevocationHook(ms)
          _ <- ms.reportServerDisconnect()
          cred <- DeviceCredential.load
          cfg <- ms.neblinkConfig
        yield
          assertEquals(ms.serverRevoked, false, "交换还成功 ⇒ 不是吊销")
          assert(ms.kickParked, "但停摆语义照旧（既有 r2 行为零改动）")
          assert(cred.isDefined, "凭据必须留着（误删会让本机莫名掉线）")
          assertEquals(cfg.enabled, true)
          assertEquals(mock.sessionCalls.get(), 1)
      }
    }

  test("④b a session minted moments ago (kick-on-re-enroll of our own) ⇒ no probe at all"):
    Dispatcher.parallel[IO].use { dispatcher =>
      withMock(403, """{"error":"Invalid device credential"}""") { (mock, url) =>
        for
          ms <- mkService(dispatcher, url)
          client <- seedSignedIn(url)
          _ <- IO(ms.setRelayClient(Some(client)))
          _ <- wireRevocationHook(ms)
          _ <- IO(ms.noteLocalSessionMinted())
          _ <- ms.reportServerDisconnect()
          cred <- DeviceCredential.load
        yield
          assertEquals(mock.sessionCalls.get(), 0, "自铸窗口内不发证明交换（避免把新会话的隧道再拆一次）")
          assertEquals(ms.serverRevoked, false, "不误判吊销")
          assert(cred.isDefined, "刚铸的凭据绝不能被自己删掉（kick-on-re-enroll 的红线）")
      }
    }

  test("no hook installed ⇒ the latch still parks and warns, but never loses the credential"):
    Dispatcher.parallel[IO].use { dispatcher =>
      withMock(403, """{"error":"Invalid device credential"}""") { (_, url) =>
        for
          ms <- mkService(dispatcher, url)
          client <- seedSignedIn(url)
          _ <- IO(ms.setRelayClient(Some(client)))
          first <- ms.markServerRevoked("test-no-hook")
          second <- ms.markServerRevoked("test-no-hook")
          cred <- DeviceCredential.load
        yield
          assert(first, "第一次置位")
          assertEquals(second, false, "幂等：每进程只跑一次")
          assert(ms.kickParked)
          assert(cred.isDefined, "没有钩子 ⇒ 不清凭据（诚实降级，而不是半吊子删除）")
      }
    }

  test("a legacy shared-secret device (no deviceToken) is never declared revoked by a disconnect"):
    Dispatcher.parallel[IO].use { dispatcher =>
      withMock(403, """{"error":"Invalid device credential"}""") { (mock, url) =>
        for
          ms <- mkService(dispatcher, url)
          legacy = new NeblinkClient(NeblinkServerConfig(url, "n1", "s"), 0)
          _ <- IO(ms.setRelayClient(Some(legacy)))
          _ <- wireRevocationHook(ms)
          _ <- ms.reportServerDisconnect()
        yield
          assertEquals(ms.serverRevoked, false, "没有 deviceToken ⇒ 没有可证明的凭据 ⇒ 保守判非")
          assertEquals(mock.sessionCalls.get(), 0)
      }
    }

  // ── 真机往返补丁（2026-11-26 生产实测）：吊销只给 403，不给 disconnect 帧 ──

  test("a credential-family rejection is REPORTED to the service (the seam the real server needs)"):
    Dispatcher.parallel[IO].use { dispatcher =>
      withMock(403, """{"error":"Invalid device credential"}""") { (mock, url) =>
        val reported = new AtomicInteger(0)
        for
          _ <- mkService(dispatcher, url)
          client = new NeblinkClient(
            NeblinkServerConfig(url, "n1", "s", deviceToken = Some(DeviceToken)),
            0,
            onCredentialRejected = Some(IO(reported.incrementAndGet()).void)
          )
          out <- client.login("d1", "probe", "macos", Nil)
        yield
          assert(out.isLeft, "凭据被拒 ⇒ 登录腿返回失败（既有语义不变）")
          assertEquals(reported.get(), 1, "拒收必须上报一次（生产吊销后这是唯一接缝）")
          assertEquals(mock.sessionCalls.get(), 1)
      }
    }

  test("real-server chain: mint a session, then the same credential 403s ⇒ clear + park (no disconnect frame)"):
    Dispatcher.parallel[IO].use { dispatcher =>
      withMock(200, """{"token":"tok-2","networkId":"n1","deviceId":"d1","peers":[]}""") { (mock, url) =>
        for
          ms <- mkService(dispatcher, url)
          _ <- wireRevocationHook(ms)
          client = new NeblinkClient(
            NeblinkServerConfig(url, "n1", "s", deviceToken = Some(DeviceToken)),
            0,
            onCredentialRejected = Some(ms.reportCredentialRejected())
          )
          _ <- IO(ms.setRelayClient(Some(client)))
          first <- client.login("d1", "probe", "macos", Nil)
          _ <- IO(DeviceCredential.save(DeviceCredential(url, "n1", "d1", DeviceToken)))
          // 服务端吊销：此后的凭据交换一律 403（真机行为，无 disconnect 帧）
          _ <- IO(mock.status.set(403))
          second <- client.login("d1", "probe", "macos", Nil)
          cred <- DeviceCredential.load
        yield
          assert(first.isRight, "第一次交换成功（会话已铸）")
          assert(second.isLeft, "吊销后同一凭据被拒")
          assertEquals(ms.serverRevoked, true, "3 次 403 交换 ⇒ 判真吊销")
          assert(ms.kickParked, "停摆：自动腿不再请求")
          assertEquals(cred, None, "清凭据（含 refresh token / id token）")
      }
    }


  // ── 「顺手清死 token」后的两条 boot 形状（2026-11-26 作者裁定）───────────────

  test("post-logout config carries no device credential ⇒ boot uses the legacy leg, never the credential leg"):
    Dispatcher.parallel[IO].use { dispatcher =>
      withMock(200, """{"token":"tok-2","networkId":"n1","deviceId":"d1","peers":[]}""") { (mock, url) =>
        for
          ms <- mkService(dispatcher, url)
          // 拆除后的形状：地址还在、凭据位已空（performLocalLogout 的新语义）
          _ <- ms.updateConfig(
            _.copy(
              enabled = false,
              neblinkServer = Some(NeblinkServerConfig(url, "n1", "s", deviceToken = None))
            )
          )
          cfg <- ms.neblinkConfig
          client = new NeblinkClient(cfg.neblinkServer.get, 0)
          _ <- IO(ms.setRelayClient(Some(client)))
          _ <- client.login("d1", "probe", "macos", Nil)
          after <- ms.reportCredentialRejected()
        yield
          assertEquals(cfg.neblinkServer.flatMap(_.deviceToken), None, "拆除后 config 不再带死 token")
          assertEquals(mock.sessionCalls.get(), 0, "凭据腿一次都不发（没有可交换的凭据）")
          assertEquals(mock.legacyCalls.get(), 1, "改走既有的 legacy 登录腿：不崩、不新增协议面")
          assertEquals(ms.serverRevoked, false, "无可证明凭据 ⇒ 不谎报吊销")
          assert(ms.kickParked, "拒收仍然停摆（自动腿不再请求），只是不动凭据")
      }
    }

  test("post-logout boot shape (enabled=false, no deviceToken) makes ZERO requests and never throws"):
    Dispatcher.parallel[IO].use { dispatcher =>
      withMock(403, """{"error":"Invalid device credential"}""") { (mock, url) =>
        for
          ms <- mkService(dispatcher, url)
          _ <- ms.updateConfig(
            _.copy(
              enabled = false,
              neblinkServer = Some(NeblinkServerConfig(url, "n1", "s", deviceToken = None))
            )
          )
          cfg <- ms.neblinkConfig
          client = new NeblinkClient(cfg.neblinkServer.get, 0)
          _ <- IO(ms.setRelayClient(Some(client)))
          // 两个吊销入口在 boot 形状下都必须是零请求的 no-op
          ran <- ms.reportCredentialRejected().attempt
          _ <- ms.reportServerDisconnect().attempt
          cred <- DeviceCredential.load
        yield
          assert(ran.isRight, "不抛")
          assertEquals(mock.sessionCalls.get(), 0, "零凭据交换（boot 不会多打一次 403）")
          assertEquals(mock.legacyCalls.get(), 0, "也没人要求 legacy 登录")
          assertEquals(cred, None, "无凭据 ⇒ 状态面（whoami）读数是未登录")
          assertEquals(cfg.enabled, false, "boot 形状：enabled 已是 false")
          assertEquals(ms.serverRevoked, false)
      }
    }

end ServerRevocationSpec
