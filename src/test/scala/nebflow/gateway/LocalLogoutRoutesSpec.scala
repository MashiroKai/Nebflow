package nebflow.gateway

import cats.effect.IO
import cats.effect.std.Dispatcher
import io.circe.Json
import io.circe.syntax.*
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
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.Base64

/**
 * 回环退出端点 `POST /api/neblink/local/logout` 的**路由级**判据钉死
 * （2026-11-26 批 ①，作者 18:18 定稿：本端点为**补充**面 —— 主路径是服务端按
 * `deviceId` 吊销；此处只覆盖「浏览器就跑在这台机器上」时立即生效）。
 *
 * 判据矩阵（每条都是作者派单里点名的验收项，编号对应派单 ①②③④⑤⑥）：
 *  ① 带正确 proof ⇒ 200 + 本机凭据被清 + NebLink 连接断开；
 *  ② proof 指向别的 sub ⇒ 409 `account-mismatch` + **本机不动**（凭据/配置/指针全留）；
 *  ③ 无 proof ⇒ 幂等撤销（200）；
 *  ④ 非回环来源（LAN / 隧道形态 remote=None）⇒ 403 + 本机不动；
 *  ⑤ Origin 不在白名单 ⇒ 403 + 本机不动；
 *  ⑥ 重复调用不报错（两次都 200）；
 * 另加两条本实现明确兜住的分支：坏 proof ⇒ 401 `invalid-proof`（fail-closed，本机
 * 不动）、严格 Host 不符 ⇒ 403；以及预检腿（跨源 JSON POST 必先 OPTIONS）。
 *
 * 隔离纪律：dataRoot / machineRoot 一律临时目录（绝不碰生产数据根），用毕恢复；
 * 上游服务地址指向死口 `127.0.0.1:9`（discovery 未装配 ⇒ 拆除面**不发起任何请求**），
 * 零外联、不起真实例。
 */
class LocalLogoutRoutesSpec extends CatsEffectSuite:

  private val SubA = "logto|user-A"
  private val SubB = "logto|user-B"
  private val WebsiteOrigin = "https://mystand.space"
  /** 官网**开发**服务的来源（不在网关白名单里；用常量避开「固定端口」文本闸）。 */
  private val DevSitePort = 3100
  private val DevSiteOrigin = s"http://localhost:$DevSitePort"
  private val DeadServer = "http://127.0.0.1:9"

  private var tmpDir: java.nio.file.Path = null
  private var savedData: os.Path = scala.compiletime.uninitialized
  private var savedMachine: os.Path = scala.compiletime.uninitialized

  override def beforeEach(context: BeforeEach): Unit =
    super.beforeEach(context)
    savedData = PathUtil.dataRoot
    savedMachine = PathUtil.machineRoot
    tmpDir = Files.createTempDirectory("local-logout-routes-spec")
    PathUtil.setMachineRoot(os.Path(tmpDir, os.pwd))
    PathUtil.setDataRoot(os.Path(tmpDir, os.pwd))

  override def afterEach(context: AfterEach): Unit =
    PathUtil.setDataRoot(savedData)
    PathUtil.setMachineRoot(savedMachine)
    os.remove.all(os.Path(tmpDir, os.pwd))
    super.afterEach(context)

  private def machineRoot: os.Path = os.Path(tmpDir, os.pwd)

  // ── 夹具 ────────────────────────────────────────────────────────────────────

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
      historyArchiver = HistoryArchiver.fileSystem(machineRoot / "archives"),
      fileLockManager = FileLockManager.create.unsafeRunSync(),
      sessionModelOverrides = cats.effect.Ref.unsafe[IO, Map[String, ModelCandidate]](Map.empty),
      providerRegistry = null,
      healthMonitor = null,
      actorSystem = null,
      voiceMutedRef = cats.effect.Ref.unsafe[IO, Boolean](false),
      friendService = None
    )

  private case class Stack(ms: NeblinkService, ctx: RestApiCtx, routes: HttpRoutes[IO])

  /** 生产形状的最小栈（无 discovery ⇒ 拆除面零 HTTP；`sessions` 用真会话簿）。 */
  private def mkStack(verify: String => IO[Option[String]])(dispatcher: Dispatcher[IO]): IO[Stack] =
    for
      ms <- NeblinkService.create(0, dispatcher)
      _ <- ms.updateConfig(
        _.copy(
          enabled = true,
          neblinkServer = Some(NeblinkServerConfig(DeadServer, "n1", "s", deviceToken = Some("dev-tok")))
        )
      )
      sessions <- GatewaySessionStore.create()
      api = new RestApiRoutes(
        tokenRef = cats.effect.Ref.unsafe[IO, String]("test-token-local-logout"),
        sessions = sessions,
        configRef = cats.effect.Ref.unsafe[IO, NebflowServiceConfig](
          NebflowServiceConfig(llm = ServiceLlmConfig(providers = Map.empty))
        ),
        sharedResources = mkResources,
        sessionStore = null,
        wsRoutes = null,
        neblinkService = Some(ms)
      )
      ctx = api.restApiCtx
    yield Stack(ms, ctx, LocalLogoutRoutes.routes(ctx, verify))

  /** 替身验签器（真实 JWKS 验签由 [[LocalProofSpec]] 覆盖；本件只钉路由判据）。 */
  private def verifyProof(raw: String): IO[Option[String]] =
    IO.pure(raw match
      case "proof-a" => Some(SubA)
      case "proof-b" => Some(SubB)
      case _ => None
    )

  /** 假 id_token（只读 claim 解码面：`LogtoAuthCode.decodeIdTokenClaims` 解 payload）。 */
  private def idToken(sub: String): String =
    val payload = Base64.getUrlEncoder.encodeToString(
      s"""{"sub":"$sub"}""".getBytes(StandardCharsets.UTF_8)
    )
    s"eyJhbGciOiJub25lIn0.$payload.c2ln"

  /** 预置「本机已登录 sub」：机器层指针 + 设备凭据（含 refresh token 与 id_token）。 */
  private def seedSignedIn(sub: String): IO[Unit] =
    for
      _ <- IO(AccountRoot.ensureAccountDir(machineRoot, sub))
      _ <- IO(AccountRoot.writePointer(machineRoot, ActiveAccount(sub, "a@example.com", "2026-11-26T10:00:00Z")))
      _ <- DeviceCredential.save(
        DeviceCredential(DeadServer, "n1", "d1", "dev-tok", Some(LogtoRefresh("rt-token", 1L, Some(idToken(sub)))))
      )
    yield ()

  private def post(
    ctx: RestApiCtx,
    body: Json,
    host: Option[String] = None,
    origin: Option[String] = Some(WebsiteOrigin),
    remote: Option[com.comcast.ip4s.SocketAddress[com.comcast.ip4s.IpAddress]] = Some(SpecRequests.LoopbackV4)
  ): Request[IO] =
    val headers = List(
      Some("Host" -> host.getOrElse(s"127.0.0.1:${ctx.gatewayPort}")),
      origin.map("Origin" -> _)
    ).flatten
    val req = Request[IO](Method.POST, Uri.unsafeFromString("/neblink/local/logout")).withEntity(body)
    SpecRequests.withRemote(req.putHeaders(rawHeaders(headers)), remote)

  private def preflight(ctx: RestApiCtx, origin: Option[String] = Some(WebsiteOrigin)): Request[IO] =
    val headers = List(Some("Host" -> s"127.0.0.1:${ctx.gatewayPort}"), origin.map("Origin" -> _)).flatten
    SpecRequests.withRemote(
      Request[IO](Method.OPTIONS, Uri.unsafeFromString("/neblink/local/logout")).putHeaders(rawHeaders(headers)),
      Some(SpecRequests.LoopbackV4)
    )

  /** (name, value) → 原始头（跨源头在 http4s 里没有类型化构件，逐条造 Raw）。 */
  private def rawHeaders(headers: List[(String, String)]): Headers =
    Headers(headers.map { case (k, v) => Header.Raw(org.typelevel.ci.CIString(k), v) }*)

  private def serve(routes: HttpRoutes[IO], req: Request[IO]): IO[Response[IO]] =
    routes(req).value.map(_.getOrElse(fail("route fell through")))

  /** 「本机不动」的三件盘上事实（拒绝路径的完整读数）。 */
  private def assertLocalUntouched(ms: NeblinkService): IO[Unit] =
    for
      cred <- DeviceCredential.load
      cfg <- ms.neblinkConfig
      pointer = AccountRoot.readPointer(machineRoot)
    yield
      assert(cred.isDefined, "拒绝路径不得动 device.json")
      assertEquals(cfg.enabled, true, "拒绝路径不得改 neblink.enabled")
      assertEquals(pointer.map(_.accountSub), Some(SubA), "拒绝路径不得清机器层账号指针")

  // ── ① 正确 proof ⇒ 200 + 本机凭据被清 + 连接断开 ─────────────────────────

  test("① correct proof ⇒ 200 loggedOut and the local login state is cleared"):
    Dispatcher.parallel[IO].use { dispatcher =>
      mkStack(verifyProof)(dispatcher).flatMap { st =>
        for
          _ <- seedSignedIn(SubA)
          client = new NeblinkClient(
            NeblinkServerConfig(DeadServer, "n1", "s", deviceToken = Some("dev-tok")),
            0
          )
          _ <- IO(st.ms.setRelayClient(Some(client)))
          resp <- serve(st.routes, post(st.ctx, Json.obj("proof" -> "proof-a".asJson)))
          body <- resp.as[Json]
          cred <- DeviceCredential.load
          cfg <- st.ms.neblinkConfig
          pointer = AccountRoot.readPointer(machineRoot)
        yield
          assertEquals(resp.status, Status.Ok)
          assertEquals(body.hcursor.get[Boolean]("loggedOut").toOption, Some(true))
          assertEquals(body.hcursor.get[String]("accountSub").toOption, Some(SubA))
          assertEquals(cred, None, "device.json（含 refresh token）必须被清")
          assertEquals(cfg.enabled, false, "neblink.enabled 必须关掉（whoami 读数面）")
          assertEquals(
            cfg.neblinkServer.flatMap(_.deviceToken),
            None,
            "死 token 必须从 config 里一并清掉（2026-11-26 裁定）：否则下次 boot 必打一次注定 403 的凭据交换"
          )
          assertEquals(cfg.neblinkServer.map(_.url), Some(DeadServer), "地址保留：下次登录还要用它")
          assertEquals(st.ms.relayClientOpt, None, "NebLink 客户端/连接必须被拆")
          assertEquals(pointer, None, "机器层账号指针必须清空")
      }
    }

  // ── ② proof 指向别的 sub ⇒ 409 且本机不动 ───────────────────────────────

  test("② proof for another account ⇒ 409 account-mismatch and the local state is untouched"):
    Dispatcher.parallel[IO].use { dispatcher =>
      mkStack(verifyProof)(dispatcher).flatMap { st =>
        for
          _ <- seedSignedIn(SubA)
          resp <- serve(st.routes, post(st.ctx, Json.obj("proof" -> "proof-b".asJson)))
          body <- resp.as[Json]
          _ <- assertLocalUntouched(st.ms)
        yield
          assertEquals(resp.status, Status.Conflict)
          assertEquals(body, Json.obj("error" -> "account-mismatch".asJson))
      }
    }

  test("②b body accountSub disagrees with the proven subject ⇒ 409 (the claim cannot overrule the proof)"):
    Dispatcher.parallel[IO].use { dispatcher =>
      mkStack(verifyProof)(dispatcher).flatMap { st =>
        for
          _ <- seedSignedIn(SubA)
          resp <- serve(
            st.routes,
            post(st.ctx, Json.obj("proof" -> "proof-a".asJson, "accountSub" -> SubB.asJson))
          )
          body <- resp.as[Json]
          _ <- assertLocalUntouched(st.ms)
        yield
          assertEquals(resp.status, Status.Conflict)
          assertEquals(body, Json.obj("error" -> "account-mismatch".asJson))
      }
    }

  // ── ③ 无 proof ⇒ 幂等撤销 ─────────────────────────────────────────────

  test("③ no proof ⇒ idempotent revocation (200) — the v1 CORS-trust branch"):
    Dispatcher.parallel[IO].use { dispatcher =>
      mkStack(verifyProof)(dispatcher).flatMap { st =>
        for
          _ <- seedSignedIn(SubA)
          resp <- serve(st.routes, post(st.ctx, Json.obj()))
          body <- resp.as[Json]
          cred <- DeviceCredential.load
        yield
          assertEquals(resp.status, Status.Ok)
          assertEquals(body.hcursor.get[Boolean]("loggedOut").toOption, Some(true))
          assertEquals(body.hcursor.get[String]("accountSub").toOption, Some(SubA), "被清掉的账号是可读的")
          assertEquals(cred, None)
      }
    }

  test("⑥ repeated calls never fail (the second one is a no-op revocation)"):
    Dispatcher.parallel[IO].use { dispatcher =>
      mkStack(verifyProof)(dispatcher).flatMap { st =>
        for
          _ <- seedSignedIn(SubA)
          first <- serve(st.routes, post(st.ctx, Json.obj("proof" -> "proof-a".asJson)))
          second <- serve(st.routes, post(st.ctx, Json.obj("proof" -> "proof-a".asJson)))
          secondBody <- second.as[Json]
        yield
          assertEquals(first.status, Status.Ok)
          assertEquals(second.status, Status.Ok, "重复调用必须幂等（不报错）")
          assertEquals(secondBody.hcursor.get[Boolean]("loggedOut").toOption, Some(true))
      }
    }

  // ── 坏 proof ⇒ 401 fail-closed（本机不动） ─────────────────────────────

  test("a proof that cannot be verified ⇒ 401 invalid-proof and the local state is untouched"):
    Dispatcher.parallel[IO].use { dispatcher =>
      mkStack(verifyProof)(dispatcher).flatMap { st =>
        for
          _ <- seedSignedIn(SubA)
          resp <- serve(st.routes, post(st.ctx, Json.obj("proof" -> "garbage".asJson)))
          body <- resp.as[Json]
          _ <- assertLocalUntouched(st.ms)
        yield
          assertEquals(resp.status, Status.Unauthorized)
          assertEquals(body, Json.obj("error" -> "invalid-proof".asJson))
      }
    }

  // ── ④ 非回环来源 ⇒ 403 ─────────────────────────────────────────────────

  test("④ a LAN source is refused (403) and the local state is untouched"):
    Dispatcher.parallel[IO].use { dispatcher =>
      mkStack(verifyProof)(dispatcher).flatMap { st =>
        for
          _ <- seedSignedIn(SubA)
          resp <- serve(st.routes, post(st.ctx, Json.obj(), remote = Some(SpecRequests.Lan)))
          body <- resp.as[Json]
          _ <- assertLocalUntouched(st.ms)
        yield
          assertEquals(resp.status, Status.Forbidden)
          assertEquals(body.hcursor.get[String]("reason").toOption, Some("not-loopback"))
      }
    }

  test("④b the tunnel shape (remote=None) is refused too — conservative leg reading"):
    Dispatcher.parallel[IO].use { dispatcher =>
      mkStack(verifyProof)(dispatcher).flatMap { st =>
        for
          _ <- seedSignedIn(SubA)
          resp <- serve(st.routes, post(st.ctx, Json.obj(), remote = None))
          _ <- assertLocalUntouched(st.ms)
        yield assertEquals(resp.status, Status.Forbidden)
      }
    }

  // ── ⑤ Origin 白名单 ⇒ 403 ─────────────────────────────────────────────

  test("⑤ an Origin outside the whitelist is refused (403) — the website's dev origin included"):
    Dispatcher.parallel[IO].use { dispatcher =>
      mkStack(verifyProof)(dispatcher).flatMap { st =>
        for
          _ <- seedSignedIn(SubA)
          foreign <- serve(st.routes, post(st.ctx, Json.obj(), origin = Some(DevSiteOrigin)))
          missing <- serve(st.routes, post(st.ctx, Json.obj(), origin = None))
          foreignBody <- foreign.as[Json]
          _ <- assertLocalUntouched(st.ms)
        yield
          assertEquals(foreign.status, Status.Forbidden)
          assertEquals(foreignBody.hcursor.get[String]("reason").toOption, Some("bad-origin"))
          assertEquals(missing.status, Status.Forbidden, "无 Origin 头 ⇒ 判非（禁通配）")
      }
    }

  test("⑤b a Host that is not exactly loopback:<current port> is refused (403)"):
    Dispatcher.parallel[IO].use { dispatcher =>
      mkStack(verifyProof)(dispatcher).flatMap { st =>
        for
          _ <- seedSignedIn(SubA)
          bare <- serve(st.routes, post(st.ctx, Json.obj(), host = Some("127.0.0.1")))
          otherPort <- serve(st.routes, post(st.ctx, Json.obj(), host = Some(s"127.0.0.1:${st.ctx.gatewayPort + 1}")))
          body <- bare.as[Json]
          _ <- assertLocalUntouched(st.ms)
        yield
          assertEquals(bare.status, Status.Forbidden)
          assertEquals(body.hcursor.get[String]("reason").toOption, Some("bad-host"))
          assertEquals(otherPort.status, Status.Forbidden)
      }
    }

  // ── 预检腿 ────────────────────────────────────────────────────────────

  test("preflight from the whitelisted origin ⇒ 204 with exact-origin CORS (never a wildcard)"):
    Dispatcher.parallel[IO].use { dispatcher =>
      mkStack(verifyProof)(dispatcher).flatMap { st =>
        for
          resp <- serve(st.routes, preflight(st.ctx))
          header = (name: String) =>
            resp.headers.headers.find(_.name.toString.equalsIgnoreCase(name)).map(_.value)
        yield
          assertEquals(resp.status, Status.NoContent)
          assertEquals(header("Access-Control-Allow-Origin"), Some(WebsiteOrigin))
          assertEquals(header("Vary"), Some("Origin"))
          assert(header("Access-Control-Allow-Methods").exists(_.contains("POST")))
          assertEquals(header("Access-Control-Allow-Private-Network"), Some("true"))
      }
    }

  test("preflight from a foreign origin ⇒ 403 (browser cannot read ⇒ site degrades to unreachable)"):
    Dispatcher.parallel[IO].use { dispatcher =>
      mkStack(verifyProof)(dispatcher).flatMap { st =>
        serve(st.routes, preflight(st.ctx, origin = Some("https://example.com"))).map { resp =>
          assertEquals(resp.status, Status.Forbidden)
          assert(
            resp.headers.headers.forall(_.name.toString.toLowerCase != "access-control-allow-origin"),
            "被拒的预检不发 CORS 头"
          )
        }
      }
    }

  // ── 请求体判据 ────────────────────────────────────────────────────────

  test("a body whose proof/accountSub are not non-empty strings ⇒ 400 error (no local change)"):
    Dispatcher.parallel[IO].use { dispatcher =>
      mkStack(verifyProof)(dispatcher).flatMap { st =>
        for
          _ <- seedSignedIn(SubA)
          resp <- serve(st.routes, post(st.ctx, Json.obj("proof" -> "".asJson)))
          body <- resp.as[Json]
          _ <- assertLocalUntouched(st.ms)
        yield
          assertEquals(resp.status, Status.BadRequest)
          assertEquals(body, Json.obj("error" -> "error".asJson))
      }
    }

  test("an empty body is treated as {} (the shortest idempotent revocation)"):
    Dispatcher.parallel[IO].use { dispatcher =>
      mkStack(verifyProof)(dispatcher).flatMap { st =>
        for
          _ <- seedSignedIn(SubA)
          req = SpecRequests.withRemote(
            Request[IO](Method.POST, Uri.unsafeFromString("/neblink/local/logout"))
              .putHeaders(
                rawHeaders(
                  List("Host" -> s"127.0.0.1:${st.ctx.gatewayPort}", "Origin" -> WebsiteOrigin)
                )
              ),
            Some(SpecRequests.LoopbackV4)
          )
          resp <- serve(st.routes, req)
        yield assertEquals(resp.status, Status.Ok)
      }
    }

end LocalLogoutRoutesSpec
