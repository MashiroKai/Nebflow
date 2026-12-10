package nebflow.gateway

import cats.effect.IO
import cats.effect.std.Dispatcher
import io.circe.Json
import io.circe.syntax.*
import munit.CatsEffectSuite
import nebflow.agent.SharedResources
import nebflow.core.compact.HistoryArchiver
import nebflow.core.project.{ProjectDef, ProjectOrigin, ProjectStore}
import nebflow.core.task.FileTaskStore
import nebflow.core.tools.FileLockManager
import nebflow.llm.ModelCandidate
import nebflow.neblink.core.NeblinkService
import nebflow.shared.*
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.headers.Authorization

import java.nio.file.Files

/**
 * 远程 Git 图代理 + 本机设备判据回归测试（fix/remote-git-graph-20261206）。
 *
 * 覆盖：
 *   1. 本机项目（device 为空 / "self" / "local" / 本机 deviceId / 本机 deviceName）
 *      经 GET /projects/<name>/git-graph 返回 200 且含真实 git 图数据；
 *   2. 远端离线/不可达项目不再返回旧 409「Remote workspace git graph is not available on this device」，
 *      而是返回明确离线提示（code = device-offline）。
 */
class RemoteGitGraphSpec extends CatsEffectSuite:

  private val Token = "test-token-remote-git-graph"
  private var savedRoot: os.Path = null
  private var savedIdProvider: () => Option[String] = null
  private var savedNameProvider: () => Option[String] = null
  private var tmpDir: os.Path = null

  override def beforeEach(context: munit.BeforeEach): Unit =
    savedRoot = PathUtil.dataRoot
    savedIdProvider = ProjectStore.selfDeviceIdProvider
    savedNameProvider = ProjectStore.selfDeviceNameProvider
    tmpDir = os.Path(Files.createTempDirectory("nb-remote-git-graph"))
    PathUtil.setDataRoot(tmpDir)
    ProjectStore.selfDeviceIdProvider = () => Some("5c5118fd-503e-5e9c-b20e-2e17c048c58d")
    ProjectStore.selfDeviceNameProvider = () => Some("DESKTOP-SPE3UDA")

  override def afterEach(context: munit.AfterEach): Unit =
    ProjectStore.selfDeviceIdProvider = savedIdProvider
    ProjectStore.selfDeviceNameProvider = savedNameProvider
    PathUtil.setDataRoot(savedRoot)
    os.remove.all(tmpDir)

  private def initGitRepo(dir: os.Path): Unit =
    os.makeDir.all(dir)
    os.proc("git", "init").call(cwd = dir)
    os.proc("git", "config", "user.email", "test@example.com").call(cwd = dir)
    os.proc("git", "config", "user.name", "Test User").call(cwd = dir)
    os.write.over(dir / "README.md", "hello\n")
    os.proc("git", "add", "README.md").call(cwd = dir)
    os.proc("git", "commit", "-m", "init").call(cwd = dir)

  private def registerProject(
    name: String,
    ws: os.Path,
    device: Option[String],
    origin: Option[ProjectOrigin]
  ): IO[Unit] =
    val pd = ProjectDef(
      name = name,
      workspace = ws.toString,
      agentFile = (ws / "AGENTS.md").toString,
      createdAt = 1L,
      origin = origin,
      device = device
    )
    IO.blocking(os.write.over(ProjectStore.projectJsonPath(name), pd.asJson.noSpaces, createFolders = true))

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
      historyArchiver = HistoryArchiver.fileSystem(tmpDir / "archives"),
      fileLockManager = FileLockManager.create.unsafeRunSync(),
      sessionModelOverrides = cats.effect.Ref.unsafe[IO, Map[String, ModelCandidate]](Map.empty),
      providerRegistry = null,
      healthMonitor = null,
      actorSystem = null,
      voiceMutedRef = cats.effect.Ref.unsafe[IO, Boolean](false),
      friendService = None
    )

  private def mkRoutes(neblink: Option[NeblinkService])(dispatcher: Dispatcher[IO]): IO[HttpRoutes[IO]] =
    for sessions <- GatewaySessionStore.create()
    yield
      val api = new RestApiRoutes(
        tokenRef = cats.effect.Ref.unsafe[IO, String](Token),
        sessions = sessions,
        configRef = cats.effect.Ref.unsafe[IO, NebflowServiceConfig](
          NebflowServiceConfig(llm = ServiceLlmConfig(providers = Map.empty))
        ),
        sharedResources = mkResources,
        sessionStore = null,
        wsRoutes = null,
        neblinkService = neblink
      )
      ProjectsRoutes.routes(api.restApiCtx)

  private def getGitGraph(routes: HttpRoutes[IO], name: String): IO[Response[IO]] =
    val req = Request[IO](
      method = Method.GET,
      uri = Uri.unsafeFromString(s"/projects/$name/git-graph")
    ).putHeaders(Authorization(Credentials.Token(AuthScheme.Bearer, Token)))
    routes.orNotFound.run(req)

  test("本机项目：device 为空 / self / local / deviceId 返回 200 及真实图数据"):
    val repo = tmpDir / "local-repo"
    initGitRepo(repo)
    val cases = List(
      "local-none" -> None,
      "local-empty" -> Some(""),
      "local-self" -> Some("self"),
      "local-local" -> Some("local"),
      "local-id" -> Some("5c5118fd-503e-5e9c-b20e-2e17c048c58d")
    )
    Dispatcher.parallel[IO].use { d =>
      for
        routes <- mkRoutes(None)(d)
        _ <- cases.foldLeft(IO.unit) { case (acc, (name, dev)) =>
          acc *> registerProject(name, repo, dev, None) *> getGitGraph(routes, name).flatMap { resp =>
            resp.as[Json].map { body =>
              assertEquals(resp.status, Status.Ok, s"case=$name body=$body")
              assertEquals(body.hcursor.get[String]("state").toOption, Some("ok"), s"case=$name body=$body")
              val commits = body.hcursor.downField("commits").as[List[Json]].getOrElse(Nil)
              assert(commits.nonEmpty, s"case=$name expected commits, got $body")
            }
          }
        }
      yield ()
    }

  test("本机项目：device 为本机真实 deviceName 时不应误判为 remote，返回 200"):
    val repo = tmpDir / "local-name-repo"
    initGitRepo(repo)
    Dispatcher.parallel[IO].use { d =>
      for
        routes <- mkRoutes(None)(d)
        _ <- registerProject("local-name", repo, Some("DESKTOP-SPE3UDA"), None)
        resp <- getGitGraph(routes, "local-name")
        body <- resp.as[Json]
      yield
        assertEquals(resp.status, Status.Ok, s"body=$body")
        assertEquals(body.hcursor.get[String]("state").toOption, Some("ok"))
    }

  test("远端离线/不可达设备项目：不再返回旧 409 not available on this device，而是清晰离线错误"):
    val remoteWs = tmpDir / "remote-offline"
    val origin = ProjectOrigin("c8cb88f3-ba2a-56e1-82f8-c54f118f5e97", remoteWs.toString)
    Dispatcher.parallel[IO].use { d =>
      for
        ms <- NeblinkService.create(0, d)
        routes <- mkRoutes(Some(ms))(d)
        _ <- registerProject("dostel-offline", remoteWs, Some(origin.device), Some(origin))
        resp <- getGitGraph(routes, "dostel-offline")
        body <- resp.as[Json]
      yield
        assertNotEquals(resp.status, Status.Conflict, s"should not return legacy 409 Conflict: $body")
        val err = body.hcursor.get[String]("error").getOrElse("")
        assert(!err.contains("not available on this device"), s"legacy misleading error: $err")
        assertEquals(body.hcursor.get[String]("code").toOption, Some("device-offline"), s"body=$body")
    }

  test("远端在线设备项目：经设备通道代理 + GitGraphAction 白名单采集返回 200 及完整图数据"):
    val remoteRepo = tmpDir / "dostel-remote"
    initGitRepo(remoteRepo)
    val remotePeerId = "c8cb88f3-ba2a-56e1-82f8-c54f118f5e97"
    val peer = PeerInfo(
      deviceId = remotePeerId,
      deviceName = "DESKTOP-V7EUCHT",
      platform = "windows",
      address = "http://127.0.0.1:6138"
    )
    // 模拟远端设备注册表允许 remoteRepo（临时 dataRoot 模拟对端白名单）
    val remoteProject = ProjectDef(
      name = "DOSTEL",
      workspace = remoteRepo.toString,
      agentFile = (remoteRepo / "AGENTS.md").toString,
      createdAt = 1L,
      origin = Some(ProjectOrigin(remotePeerId, remoteRepo.toString)),
      device = Some(remotePeerId)
    )
    for
      // 先在当前临时 dataRoot 中登记为本地项目以验证对端白名单放行，再传入远端视图调用 remoteGitGraphWith
      _ <- registerProject("DOSTEL", remoteRepo, None, None)
      resp <- ProjectsRoutes.remoteGitGraphWith(
        project = remoteProject,
        limit = 100,
        lanes = 4,
        heatDays = 84,
        resolveTarget = _ => IO.pure(Right(Some(peer))),
        callPeer = (_, proj, ws, lim, ln, hd) =>
          nebflow.neblink.misc.GitGraphAction.handle(
            io.circe.JsonObject(
              "project" -> proj.asJson,
              "workspace" -> ws.asJson,
              "limit" -> lim.asJson,
              "lanes" -> ln.asJson,
              "heatDays" -> hd.asJson
            )
          )
      )
      body <- resp.as[Json]
    yield
      assertEquals(resp.status, Status.Ok, s"body=$body")
      assertEquals(body.hcursor.get[String]("state").toOption, Some("ok"), s"body=$body")
      val commits = body.hcursor.downField("commits").as[List[Json]].getOrElse(Nil)
      assert(commits.nonEmpty, s"expected commits from remote proxy, got $body")

  test("远端对端引擎过旧（Unknown tool: GitGraph）：返回 501 peer-too-old，与设备离线明确区分"):
    val remoteRepo = tmpDir / "old-peer-repo"
    val remotePeerId = "c8cb88f3-ba2a-56e1-82f8-c54f118f5e97"
    val peer = PeerInfo(
      deviceId = remotePeerId,
      deviceName = "DESKTOP-V7EUCHT",
      platform = "windows",
      address = "http://127.0.0.1:6138"
    )
    val remoteProject = ProjectDef(
      name = "DOSTEL",
      workspace = remoteRepo.toString,
      agentFile = (remoteRepo / "AGENTS.md").toString,
      createdAt = 1L,
      origin = Some(ProjectOrigin(remotePeerId, remoteRepo.toString)),
      device = Some(remotePeerId)
    )
    for
      resp <- ProjectsRoutes.remoteGitGraphWith(
        project = remoteProject,
        limit = 100,
        lanes = 4,
        heatDays = 84,
        resolveTarget = _ => IO.pure(Right(Some(peer))),
        callPeer = (_, _, _, _, _, _) => IO.pure(Left("Unknown tool: GitGraph"))
      )
      body <- resp.as[Json]
    yield
      assertEquals(resp.status, Status.NotImplemented, s"body=$body")
      assertEquals(body.hcursor.get[String]("code").toOption, Some("peer-too-old"), s"body=$body")

  test("GitGraphAction 安全边界：白名单之外路径一律拒绝，零执行"):
    val outside = tmpDir / "outside-secret-repo"
    initGitRepo(outside)
    for res <- nebflow.neblink.misc.GitGraphAction.handle(
        io.circe.JsonObject(
          "project" -> "evil".asJson,
          "workspace" -> outside.toString.asJson
        )
      )
    yield
      assert(res.isLeft, s"expected whitelist refusal, got $res")
      assert(res.swap.toOption.get.contains("outside the device share whitelist"), s"res=$res")
