package nebflow.gateway

import cats.effect.IO
import cats.effect.std.Dispatcher
import cats.effect.unsafe.implicits.global
import io.circe.Json
import io.circe.parser.parse
import io.circe.syntax.*
import munit.CatsEffectSuite
import nebflow.agent.SharedResources
import nebflow.core.compact.HistoryArchiver
import nebflow.core.device.{DeviceEntry, DeviceHmac, DeviceRegistry}
import nebflow.core.task.FileTaskStore
import nebflow.core.tools.{FileLockManager, RemoteShellLane, ShellSession}
import nebflow.llm.ModelCandidate
import nebflow.neblink.core.*
import nebflow.shared.*
import org.http4s.{Header, Headers, Method, Request, Status, Uri}
import org.typelevel.ci.CIString

import java.nio.file.Files

import scala.concurrent.duration.*

/**
 * **P2P `/api/neblink/remote-exec` 接收路径的 S1 车道、源隔离与权限合成断言。**
 *
 * 与 `DelegateProjectBindingRemoteLaneSpec`（覆盖 Relay 接收面）互补，直接驱动生产
 * [[NeblinkRoutes]] 的 `POST /api/neblink/remote-exec` 路由：
 *  - 默认从 `seatCwd`（含 `seatCwdMirror=true` + 镜像 `cwd`）起步并记住 `cd sub`；
 *  - 显式 `cwd = 项目根`（无 `seatCwdMirror`）再 `cd third` 不污染 `sub`（不以路径相等推断意图）；
 *  - 隔离范围绑定 `(已认证来源, 会话)`：不同 HMAC 认证对端即使传相同 `shellSession` 互不串目录，
 *    且不可碰撞本机 `"default"` / `"dispatcher-*"` / `"node-*"`；
 *  - `detachedExec = true` 照常出读数但不推进记账；
 *  - 未认证 / 坏签名（`deviceAuth=required`）与不可信 IP（`deviceAuth=off`）均被拒绝、零执行。
 */
class NeblinkRemoteExecLaneSpec extends CatsEffectSuite:

  override def munitIOTimeout: FiniteDuration = 300.seconds

  private val root: os.Path = os.pwd / "target" / "test-neblink-remote-exec-lane"
  private var savedRoot: os.Path = os.pwd
  private var tmp: os.Path = os.pwd

  private val PeerA = "peer-alpha"
  private val SecretA = "secret-alpha-123456"
  private val PeerB = "peer-beta"
  private val SecretB = "secret-beta-654321"

  override def beforeEach(context: BeforeEach): Unit =
    super.beforeEach(context)
    savedRoot = PathUtil.dataRoot
    tmp = os.Path(Files.createTempDirectory("nb-p2p-remote-exec"))
    PathUtil.setDataRoot(tmp)
    os.makeDir.all(root)
    DeviceRegistry.saveSync(
      List(
        DeviceEntry(PeerA, PeerA, SecretA, createdAt = 0L),
        DeviceEntry(PeerB, PeerB, SecretB, createdAt = 0L)
      )
    )
    ShellSession.destroySession("default").attempt.unsafeRunSync()
    ShellSession.destroySession("dispatcher-local").attempt.unsafeRunSync()

  override def afterEach(context: AfterEach): Unit =
    List(
      s"remote--p2p-dev-$PeerA--shared-s1",
      s"remote--p2p-dev-$PeerB--shared-s1",
      s"remote--p2p-dev-$PeerA--dispatcher-local",
      s"remote--p2p-dev-$PeerA--default",
      "default",
      "dispatcher-local"
    ).foreach(sid => ShellSession.destroySession(sid).attempt.unsafeRunSync())
    PathUtil.setDataRoot(savedRoot)
    try os.remove.all(tmp)
    catch case _: Exception => ()
    super.afterEach(context)

  private def mkResources(dispatcher: Dispatcher[IO]): SharedResources =
    SharedResources(
      llm = null,
      dispatcher = dispatcher,
      sessionStore = null,
      projectRoot = os.pwd,
      thinkingConfigRef = cats.effect.Ref.unsafe[IO, ThinkingConfig](ThinkingConfig()),
      rateLimiter = null,
      fileChangeTracker = null,
      contextWindow = 100_000,
      agentLibrary = null,
      taskStore = FileTaskStore,
      historyArchiver = HistoryArchiver.fileSystem(tmp / "archives"),
      fileLockManager = FileLockManager.create.unsafeRunSync(),
      sessionModelOverrides = cats.effect.Ref.unsafe[IO, Map[String, ModelCandidate]](Map.empty),
      providerRegistry = null,
      healthMonitor = null,
      actorSystem = null,
      voiceMutedRef = cats.effect.Ref.unsafe[IO, Boolean](false),
      friendService = None
    )

  private def withP2pRoutes(body: (NeblinkService, org.http4s.HttpRoutes[IO]) => IO[Unit]): IO[Unit] =
    Dispatcher.parallel[IO].use { dispatcher =>
      for
        ms <- NeblinkService.create(0, dispatcher)
        sessions <- GatewaySessionStore.create()
        api = new RestApiRoutes(
          tokenRef = cats.effect.Ref.unsafe[IO, String]("test-token-p2p-lane"),
          sessions = sessions,
          configRef = cats.effect.Ref.unsafe[IO, NebflowServiceConfig](
            NebflowServiceConfig(llm = ServiceLlmConfig(providers = Map.empty))
          ),
          sharedResources = mkResources(dispatcher),
          sessionStore = null,
          wsRoutes = null,
          neblinkService = Some(ms)
        )
        routes = org.http4s.server.Router("/api" -> NeblinkRoutes.routes(api.restApiCtx))
        _ <- body(ms, routes)
      yield ()
    }

  private def norm(p: String): String =
    val t = p.trim.replace('\\', '/')
    val withDrive = if t.matches("^/[A-Za-z]/.*") then s"${t.charAt(1)}:${t.drop(2)}" else t
    withDrive.replaceAll("/+", "/").stripSuffix("/").toLowerCase

  private def cmdLines(out: String): List[String] =
    out.linesIterator
      .map(_.trim)
      .filter(_.nonEmpty)
      .filterNot(l => l.startsWith("(cwd:") || l.startsWith("(exit "))
      .toList

  private def signedPost(
    routes: org.http4s.HttpRoutes[IO],
    deviceId: String,
    secret: String,
    params: io.circe.JsonObject,
    nonce: String
  ): IO[(Status, String, String)] =
    val bodyStr = Json
      .obj(
        "action" -> "Bash".asJson,
        "params" -> params.asJson,
        "projectRoot" -> root.toString.asJson
      )
      .noSpaces
    val ts = (System.currentTimeMillis() / 1000).toString
    val apiPath = "/api/neblink/remote-exec"
    val sig = DeviceHmac.sign(
      secret,
      DeviceHmac.canonical(deviceId, ts, nonce, "POST", apiPath, DeviceHmac.bodySha256(bodyStr))
    )
    val req = Request[IO](
      method = Method.POST,
      uri = Uri.unsafeFromString(apiPath),
      headers = Headers(
        Header.Raw(CIString(DeviceHeader), deviceId),
        Header.Raw(CIString(DeviceHmac.HeaderTs), ts),
        Header.Raw(CIString(DeviceHmac.HeaderNonce), nonce),
        Header.Raw(CIString(DeviceHmac.HeaderSignature), sig)
      )
    ).withEntity(bodyStr)
    routes.orNotFound.run(req).flatMap { resp =>
      resp.as[String].map { raw =>
        val parsed = parse(raw).toOption.flatMap(_.asObject)
        val out = parsed.flatMap(_("output").flatMap(_.asString)).getOrElse("")
        val err = parsed.flatMap(_("error").flatMap(_.asString)).getOrElse("")
        (resp.status, out, err)
      }
    }

  test("P2P remote-exec: S1 记住 cd sub，显式 cwd=项目根+cd third 不污染，且绑定已认证来源隔离") {
    os.write.over(tmp / nebflow.shared.Branding.configFileName, """{"deviceAuth": "required"}""", createFolders = true)
    val repoA = root / "p2p-a"
    val repoB = root / "p2p-b"
    os.makeDir.all(repoA / "sub")
    os.makeDir.all(repoA / "third")
    os.makeDir.all(repoA / "bgdir")
    os.makeDir.all(repoB)

    withP2pRoutes { (_, routes) =>
      for
        r1 <- signedPost(
          routes,
          PeerA,
          SecretA,
          io.circe.JsonObject(
            "command" -> "cd sub && pwd".asJson,
            RemoteShellLane.SeatCwdParam -> repoA.toString.asJson,
            RemoteShellLane.SeatMirrorParam -> true.asJson,
            "cwd" -> repoA.toString.asJson,
            RemoteShellLane.SessionParam -> "remote:shared-s1".asJson
          ),
          "n-p2p-1"
        )
        r2 <- signedPost(
          routes,
          PeerA,
          SecretA,
          io.circe.JsonObject(
            "command" -> "cd third && pwd".asJson,
            RemoteShellLane.SeatCwdParam -> repoA.toString.asJson,
            "cwd" -> repoA.toString.asJson,
            RemoteShellLane.SessionParam -> "remote:shared-s1".asJson
          ),
          "n-p2p-2"
        )
        r3 <- signedPost(
          routes,
          PeerA,
          SecretA,
          io.circe.JsonObject(
            "command" -> "pwd".asJson,
            RemoteShellLane.SeatCwdParam -> repoA.toString.asJson,
            RemoteShellLane.SeatMirrorParam -> true.asJson,
            "cwd" -> repoA.toString.asJson,
            RemoteShellLane.SessionParam -> "remote:shared-s1".asJson
          ),
          "n-p2p-3"
        )
        rBg <- signedPost(
          routes,
          PeerA,
          SecretA,
          io.circe.JsonObject(
            "command" -> "cd ../bgdir && pwd".asJson,
            RemoteShellLane.SeatCwdParam -> repoA.toString.asJson,
            RemoteShellLane.SeatMirrorParam -> true.asJson,
            "cwd" -> repoA.toString.asJson,
            RemoteShellLane.SessionParam -> "remote:shared-s1".asJson,
            RemoteShellLane.DetachedParam -> true.asJson
          ),
          "n-p2p-4"
        )
        rAfterBg <- signedPost(
          routes,
          PeerA,
          SecretA,
          io.circe.JsonObject(
            "command" -> "pwd".asJson,
            RemoteShellLane.SeatCwdParam -> repoA.toString.asJson,
            RemoteShellLane.SeatMirrorParam -> true.asJson,
            "cwd" -> repoA.toString.asJson,
            RemoteShellLane.SessionParam -> "remote:shared-s1".asJson
          ),
          "n-p2p-5"
        )
        rB <- signedPost(
          routes,
          PeerB,
          SecretB,
          io.circe.JsonObject(
            "command" -> "pwd".asJson,
            RemoteShellLane.SeatCwdParam -> repoB.toString.asJson,
            RemoteShellLane.SeatMirrorParam -> true.asJson,
            "cwd" -> repoB.toString.asJson,
            RemoteShellLane.SessionParam -> "remote:shared-s1".asJson
          ),
          "n-p2p-6"
        )
        _ <- signedPost(
          routes,
          PeerA,
          SecretA,
          io.circe.JsonObject(
            "command" -> "pwd".asJson,
            RemoteShellLane.SeatCwdParam -> repoA.toString.asJson,
            RemoteShellLane.SeatMirrorParam -> true.asJson,
            "cwd" -> repoA.toString.asJson,
            RemoteShellLane.SessionParam -> "dispatcher-local".asJson
          ),
          "n-p2p-7"
        )
        localDispatcherAfter <- ShellSession.peekSession("dispatcher-local")
        scopedDispatcherAfter <- ShellSession.peekSession(s"remote--p2p-dev-$PeerA--dispatcher-local")
      yield
        assertEquals(r1._1, Status.Ok)
        assertEquals(cmdLines(r1._2).headOption.map(norm), Some(norm((repoA / "sub").toString)))
        assertEquals(r2._1, Status.Ok)
        assertEquals(cmdLines(r2._2).headOption.map(norm), Some(norm((repoA / "third").toString)))
        assertEquals(r3._1, Status.Ok)
        assertEquals(cmdLines(r3._2).headOption.map(norm), Some(norm((repoA / "sub").toString)))
        assertEquals(rBg._1, Status.Ok)
        assertEquals(cmdLines(rBg._2).headOption.map(norm), Some(norm((repoA / "bgdir").toString)))
        assertEquals(rAfterBg._1, Status.Ok)
        assertEquals(cmdLines(rAfterBg._2).headOption.map(norm), Some(norm((repoA / "sub").toString)))
        assertEquals(rB._1, Status.Ok)
        assertEquals(cmdLines(rB._2).headOption.map(norm), Some(norm(repoB.toString)))
        assertEquals(
          localDispatcherAfter,
          None,
          "remote peer must never create or collide with local dispatcher session"
        )
        assert(scopedDispatcherAfter.isDefined, "remote peer session must be scoped under remote:<authSource>/")
    }
  }

  test("P2P remote-exec 权限负控：坏签名(required) 401 与不可信 IP(off) 403 均拒且零执行") {
    val probeDir = root / "p2p-neg"
    os.makeDir.all(probeDir)
    val marker = probeDir / "should-not-exist.txt"

    withP2pRoutes { (_, routes) =>
      for
        _ <- IO(
          os.write
            .over(tmp / nebflow.shared.Branding.configFileName, """{"deviceAuth": "required"}""", createFolders = true)
        )
        unauthResp <- signedPost(
          routes,
          PeerA,
          "wrong-secret",
          io.circe.JsonObject("command" -> s"touch ${marker.toString.replace('\\', '/')}".asJson),
          "n-neg-1"
        )
        _ <- IO(
          os.write.over(tmp / nebflow.shared.Branding.configFileName, """{"deviceAuth": "off"}""", createFolders = true)
        )
        untrustedReq = Request[IO](
          method = Method.POST,
          uri = Uri.unsafeFromString("/api/neblink/remote-exec")
        ).withEntity(
          Json
            .obj(
              "action" -> "Bash".asJson,
              "params" -> Json.obj("command" -> s"touch ${marker.toString.replace('\\', '/')}".asJson)
            )
            .noSpaces
        )
        forbiddenResp <- routes.orNotFound.run(untrustedReq)
      yield
        assertEquals(unauthResp._1, Status.Unauthorized)
        assertEquals(forbiddenResp.status, Status.Forbidden)
        assert(!os.exists(marker), "rejected P2P remote-exec must execute zero commands")
    }
  }

end NeblinkRemoteExecLaneSpec
