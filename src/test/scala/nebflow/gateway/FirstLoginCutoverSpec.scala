package nebflow.gateway

import cats.effect.std.Dispatcher
import cats.effect.{IO, Ref}
import com.sun.net.httpserver.HttpServer
import munit.CatsEffectSuite
import nebflow.core.root.*
import nebflow.neblink.core.*
import nebflow.neblink.identity.*
import nebflow.shared.*
import org.http4s.*

import java.net.InetSocketAddress
import java.nio.file.Files

/**
 * 步骤 1（首次登录切根与崩溃回滚）单元 + 集成 + 定点负控测试：
 *  1. 状态机各阶段前置/动作/失败回退/幂等恢复（Prepared -> IdentityMinted -> RegisteredAndPersisted -> Committed）
 *  2. 崩溃后未提交残留不被 RootLadder 认作权威，源根保持可用
 *  3. 负控：有业务数据的 Flat 根不触发隐式切根（不写 layout.json、不写指针）
 *  4. 负控：未登录层自动路径（explicit=false）仍被 enroll-refused-no-account-root 拒绝
 *  5. 负控：未登录层首次登录在 register 返回 409/502 时完整回滚账号目录与 journal
 */
class FirstLoginCutoverSpec extends CatsEffectSuite:

  private val specPort: Int =
    val s = new java.net.ServerSocket(0)
    try s.getLocalPort
    finally s.close()

  private def jwt(sub: String, email: String = "new@example.com"): String =
    val payload = java.util.Base64.getUrlEncoder.withoutPadding
      .encodeToString(s"""{"sub":"$sub","email":"$email"}""".getBytes("UTF-8"))
    s"header.$payload.signature"

  test("cutover state machine: stages advance, commit writes layout+pointer last, and cleans journal"):
    val root = os.Path(Files.createTempDirectory("mt-cutover-sm-"))
    try
      val sub = "logto|user-sm-1"
      val (j0, acctDir) = FirstLoginCutover.prepare(root, sub, "sm1@example.com", "2026-12-02T10:00:00Z")
      assertEquals(j0.stage, FirstLoginCutover.Stage.Prepared)
      assert(os.isFile(FirstLoginCutover.journalPath(root, sub)))
      assert(os.isFile(acctDir / "profile.json"))
      assert(!os.exists(AccountRoot.layoutMarkerPath(root)), "prepare must not write layout.json")
      assertEquals(AccountRoot.readPointer(root), None)
      assertEquals(RootLadder.resolve(root).name, RootLayer.FlatName)

      val j1 = FirstLoginCutover.markIdentityMinted(root, j0, "2026-12-02T10:00:01Z")
      assertEquals(j1.stage, FirstLoginCutover.Stage.IdentityMinted)

      val j2 = FirstLoginCutover.markRegisteredAndPersisted(root, j1, "2026-12-02T10:00:02Z")
      assertEquals(j2.stage, FirstLoginCutover.Stage.RegisteredAndPersisted)
      // 尚未 commit 时新根不被认作权威
      assertEquals(RootLadder.resolve(root).name, RootLayer.FlatName)

      val committed = FirstLoginCutover.commit(
        root,
        j2,
        ActiveAccount(sub, "sm1@example.com", "2026-12-02T10:00:03Z")
      )
      assertEquals(committed, acctDir)
      assert(!os.exists(FirstLoginCutover.journalPath(root, sub)), "journal must be deleted on commit")
      assert(os.exists(AccountRoot.layoutMarkerPath(root)))
      assertEquals(AccountRoot.readPointer(root).map(_.accountSub), Some(sub))
      assertEquals(RootLadder.resolve(root).name, RootLayer.AccountName)
    finally os.remove.all(root)

  test(
    "cutover crash recovery & idempotent retry: uncommitted journal leaves source root authoritative and cleans on retry"
  ):
    val root = os.Path(Files.createTempDirectory("mt-cutover-crash-"))
    try
      AccountRoot.writeLayoutMarker(root)
      val sub = "logto|user-crash-1"
      val (j0, acctDir) = FirstLoginCutover.prepare(root, sub, "crash@example.com", "2026-12-02T10:00:00Z")
      val j1 = FirstLoginCutover.markIdentityMinted(root, j0, "2026-12-02T10:00:01Z")
      FirstLoginCutover.markRegisteredAndPersisted(root, j1, "2026-12-02T10:00:02Z")
      os.write.over(acctDir / "stale-half-file.txt", "partial")

      // 模拟崩溃后重启：未写 active-account，源根仍为 Unauthenticated，新根不被认作权威
      assertEquals(RootLadder.resolve(root).name, RootLayer.UnauthenticatedName)
      assertEquals(AccountRoot.readPointer(root), None)

      // 同 sub 重试（同幂等键）：prepare 自动清理未提交残留并重建干净目录
      val (jRetry, acctRetry) = FirstLoginCutover.prepare(root, sub, "crash@example.com", "2026-12-02T10:01:00Z")
      assertEquals(jRetry.stage, FirstLoginCutover.Stage.Prepared)
      assert(!os.exists(acctRetry / "stale-half-file.txt"), "stale uncommitted files must be cleaned on retry")
      assert(os.exists(AccountRoot.layoutMarkerPath(root)), "pre-existing layout.json must be preserved")
    finally os.remove.all(root)

  test("cutover rollback on writePointer failure: restores pre-existing layout state and removes new account dir"):
    val root = os.Path(Files.createTempDirectory("mt-cutover-rb-"))
    try
      val sub = "logto|user-rb-1"
      val (j0, acctDir) = FirstLoginCutover.prepare(root, sub, "rb@example.com", "2026-12-02T10:00:00Z")
      val j1 = FirstLoginCutover.markIdentityMinted(root, j0, "2026-12-02T10:00:01Z")
      val j2 = FirstLoginCutover.markRegisteredAndPersisted(root, j1, "2026-12-02T10:00:02Z")

      intercept[RuntimeException] {
        FirstLoginCutover.commit(
          root,
          j2,
          ActiveAccount(sub, "rb@example.com", "2026-12-02T10:00:03Z"),
          writePointer = (_, _) => throw new RuntimeException("simulated disk full")
        )
      }

      assertEquals(AccountRoot.readPointer(root), None)
      assert(!os.exists(AccountRoot.layoutMarkerPath(root)), "newly created layout.json must be removed on rollback")
      assert(!os.exists(acctDir), "newly created account dir must be removed on rollback")
      assert(!os.exists(FirstLoginCutover.journalPath(root, sub)))
      assertEquals(RootLadder.resolve(root).name, RootLayer.FlatName)
    finally os.remove.all(root)

  private def withMockLoginServer[A](
    initLayout: Boolean,
    registerStatus: Int = 200,
    registerBody: String = """{"deviceToken":"test-device","networkId":"test-network"}""",
    seedBusinessData: os.Path => Unit = _ => ()
  )(f: (os.Path, RestApiRoutes, NeblinkService) => IO[A]): IO[A] =
    val prevData = PathUtil.dataRoot
    val prevMachine = PathUtil.machineRoot
    val temp = os.Path(Files.createTempDirectory("mt-cutover-e2e-"), os.pwd)
    if initLayout then AccountRoot.writeLayoutMarker(temp)
    seedBusinessData(temp)

    val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    def send(ex: com.sun.net.httpserver.HttpExchange, status: Int, body: String): Unit =
      ex.getRequestBody.transferTo(java.io.OutputStream.nullOutputStream())
      ex.getRequestBody.close()
      val b = body.getBytes("UTF-8")
      ex.getResponseHeaders.add("Content-Type", "application/json")
      ex.sendResponseHeaders(status, b.length.toLong)
      ex.getResponseBody.write(b)
      ex.close()

    server.createContext(
      "/oidc/token",
      ex => send(ex, 200, s"""{"access_token":"test-access","id_token":"${jwt("user-e2e-1")}"}""")
    )
    server.createContext("/api/device/register", ex => send(ex, registerStatus, registerBody))
    server.start()
    val url = s"http://127.0.0.1:${server.getAddress.getPort}"
    PathUtil.setMachineRoot(temp)
    EnrollGuard.explicitAllowOverrideForTests = Some(false)

    Dispatcher
      .parallel[IO]
      .use { dispatcher =>
        for
          ms <- NeblinkService.create(0, dispatcher)
          _ <- ms.updateConfig(
            _.copy(
              logto = Some(LogtoConfig(endpoint = url, clientId = "legacy", pkceClientId = Some("pkce"))),
              neblinkServer = Some(NeblinkServerConfig(url = url, networkId = "test-network", secret = "test-secret"))
            )
          )
          routes = new RestApiRoutes(
            tokenRef = Ref.unsafe[IO, String]("local-test"),
            configRef = Ref.unsafe[IO, NebflowServiceConfig](NebflowServiceConfig()),
            sharedResources = null,
            sessionStore = null,
            wsRoutes = null,
            neblinkService = Some(ms),
            gatewayPort = specPort
          )
          res <- f(temp, routes, ms)
        yield res
      }
      .guarantee(IO {
        EnrollGuard.explicitAllowOverrideForTests = None
        server.stop(0)
        PathUtil.setMachineRoot(prevMachine)
        PathUtil.setDataRoot(prevData)
        os.remove.all(temp)
      })

  test("negative control: non-empty Flat root stays Flat on login (no layout.json, no active-account, data untouched)"):
    withMockLoginServer(
      initLayout = false,
      seedBusinessData = mr =>
        os.makeDir.all(mr / "projects" / "legacy-proj")
        os.write.over(mr / "projects" / "legacy-proj" / "project.json", """{"name":"legacy-proj"}""")
    ) { (machineRoot, routes, _) =>
      assertEquals(RootLadder.current.name, RootLayer.FlatName)
      assert(!FirstLoginCutover.isEmptyDataRoot(machineRoot))
      for
        _ <- AuthRoutes.pkceLogin.start("test-verifier", "state-nonempty-flat", None)
        resp <- routes.authCallbackRoutes.orNotFound
          .run(Request[IO](Method.GET, Uri.unsafeFromString("/callback?code=c&state=state-nonempty-flat")))
        _ = assertEquals(resp.status, Status.Ok)
        _ = assert(!os.exists(AccountRoot.layoutMarkerPath(machineRoot)), "non-empty Flat must not write layout.json")
        _ = assertEquals(AccountRoot.readPointer(machineRoot), None)
        _ = assertEquals(RootLadder.resolve(machineRoot).name, RootLayer.FlatName)
        _ = assertEquals(
          os.read(machineRoot / "projects" / "legacy-proj" / "project.json"),
          """{"name":"legacy-proj"}"""
        )
      yield ()
    }

  test(
    "negative control: Unauthenticated automatic path (explicit=false) is still refused by enroll-refused-no-account-root"
  ):
    withMockLoginServer(initLayout = true) { (machineRoot, _, ms) =>
      assertEquals(RootLadder.current.name, RootLayer.UnauthenticatedName)
      val unusedPort = scala.util.Using.resource(new java.net.ServerSocket(0))(_.getLocalPort)
      for
        res <- NeblinkEnrollment.persist(
          ms,
          s"http://127.0.0.1:$unusedPort",
          io.circe.Json
            .obj("deviceToken" -> io.circe.Json.fromString("tok"), "networkId" -> io.circe.Json.fromString("n")),
          logtoRefresh = None,
          discovery = None,
          gatewayPort = specPort,
          reloginHook = None,
          logtoIdToken = Some(jwt("user-auto-1")),
          explicitUserAction = false
        )
        _ = assert(res.left.exists(_.startsWith("enroll-refused-no-account-root:")), s"expected refusal, got $res")
        _ = assertEquals(AccountRoot.readPointer(machineRoot), None)
        _ = assertEquals(RootLadder.resolve(machineRoot).name, RootLayer.UnauthenticatedName)
      yield ()
    }

  test("negative control: register failure during Unauthenticated first-login rolls back account dir and journal"):
    withMockLoginServer(
      initLayout = true,
      registerStatus = 409,
      registerBody = """{"error":"device_already_logged_in","message":"already logged in"}"""
    ) { (machineRoot, routes, _) =>
      assertEquals(RootLadder.current.name, RootLayer.UnauthenticatedName)
      for
        _ <- AuthRoutes.pkceLogin.start("test-verifier", "state-reg-fail", None)
        resp <- routes.authCallbackRoutes.orNotFound
          .run(Request[IO](Method.GET, Uri.unsafeFromString("/callback?code=c&state=state-reg-fail")))
        _ = assertEquals(resp.status, Status.BadGateway)
        _ = assertEquals(AccountRoot.readPointer(machineRoot), None)
        _ = assert(!os.exists(AccountRoot.accountRoot(machineRoot, "user-e2e-1")), "account dir must be rolled back")
        _ = assert(!os.exists(FirstLoginCutover.journalPath(machineRoot, "user-e2e-1")), "journal must be cleaned")
        _ = assertEquals(RootLadder.resolve(machineRoot).name, RootLayer.UnauthenticatedName)
      yield ()
    }

end FirstLoginCutoverSpec
