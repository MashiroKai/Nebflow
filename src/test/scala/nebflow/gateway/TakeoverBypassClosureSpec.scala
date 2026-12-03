package nebflow.gateway

import cats.effect.std.Dispatcher
import cats.effect.{IO, Ref}
import com.sun.net.httpserver.HttpServer
import io.circe.Json
import io.circe.syntax.*
import munit.CatsEffectSuite
import nebflow.core.root.{AccountProfile, AccountRoot, ActiveAccount, LoginGuard, RootLayer}
import nebflow.neblink.core.*
import nebflow.neblink.identity.*
import nebflow.shared.*
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.implicits.*

import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

/** 步骤 2 红测：封堵 takeover 绕过 + BootLoginLeg 接 LoginGuard。 */
class TakeoverBypassClosureSpec extends CatsEffectSuite:

  private val SubA = "sub-account-a"
  private val SubB = "sub-account-b"
  private val Ts = "2026-12-02T00:00:00Z"

  private def jwt(sub: String, email: String): String =
    val payload = java.util.Base64.getUrlEncoder.withoutPadding
      .encodeToString(s"""{"sub":"$sub","email":"$email"}""".getBytes("UTF-8"))
    s"header.$payload.signature"

  private def setupAccountMachine(temp: os.Path, sub: String, email: String): os.Path =
    AccountRoot.writeLayoutMarker(temp)
    val acctRoot = AccountRoot.ensureAccountDir(temp, sub)
    AccountRoot.writeProfile(acctRoot, AccountProfile(sub, email, Ts, None))
    AccountRoot.writePointer(temp, ActiveAccount(sub, email, Ts))
    acctRoot

  private def mkRoutes(ms: NeblinkService, port: Int): RestApiRoutes =
    new RestApiRoutes(
      tokenRef = Ref.unsafe[IO, String]("local-test"),
      configRef = Ref.unsafe[IO, NebflowServiceConfig](NebflowServiceConfig()),
      sharedResources = null,
      sessionStore = null,
      wsRoutes = null,
      neblinkService = Some(ms),
      gatewayPort = port
    )

  test("T1: accountCutoverRefusal 对异账号 + takeover=true 必须拒绝并给出 stand account switch / stand logout 出路"):
    val temp = os.Path(Files.createTempDirectory("mt-step2-cutover-"), os.pwd)
    try
      val acctA = setupAccountMachine(temp, SubA, "a@example.com")
      val layer = RootLayer.Account(temp, SubA, acctA)
      val refusal = NeblinkEnrollment.accountCutoverRefusal(layer, Some(SubB), explicit = true, takeover = true)
      assert(refusal.isDefined, s"takeover=true 不得放行异账号热写，got: $refusal")
      val msg = refusal.get
      assert(msg.startsWith("account-switch-requires-logout:"), s"unexpected code: $msg")
      assert(msg.contains(SubA), s"文案应点名当前运行账号 $SubA: $msg")
      assert(msg.contains("stand account switch"), s"文案应给出 stand account switch 出路: $msg")
      assert(msg.contains("stand logout"), s"文案应给出 stand logout 出路: $msg")
    finally os.remove.all(temp)

  test("T2: LoginGuard.checkLoginAllowed 被拒文案同时包含 stand account switch 与 stand logout 出路"):
    val prevData = PathUtil.dataRoot
    val prevMachine = PathUtil.machineRoot
    val temp = os.Path(Files.createTempDirectory("mt-step2-guard-"), os.pwd)
    try
      setupAccountMachine(temp, SubA, "a@example.com")
      PathUtil.setMachineRoot(temp)
      val sock = new java.net.ServerSocket(0)
      val port = sock.getLocalPort
      sock.close()
      GatewayConfig.setPort(port)
      val probe = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0)
      probe.createContext(
        "/api/health",
        ex =>
          val b = s"""{"ok":true,"product":"${Branding.productName}"}""".getBytes("UTF-8")
          ex.sendResponseHeaders(200, b.length.toLong)
          ex.getResponseBody.write(b)
          ex.close()
      )
      probe.start()
      try
        LoginGuard.checkLoginAllowed(SubB).unsafeRunSync() match
          case Left(refusal) =>
            assert(refusal.message.contains(SubA), refusal.message)
            assert(
              refusal.message.contains("stand account switch"),
              s"missing stand account switch: ${refusal.message}"
            )
            assert(refusal.message.contains("stand logout"), s"missing stand logout: ${refusal.message}")
          case Right(_) =>
            fail("A 活实例在跑时 B 登录必须被 LoginGuard 拒绝")
      finally probe.stop(0)
    finally
      PathUtil.setMachineRoot(prevMachine)
      PathUtil.setDataRoot(prevData)
      os.remove.all(temp)

  test("T3: AuthRoutes PKCE 回调即使 auth/start 带 takeover=true，A 进程内 B 登录必须 409 拒绝且零落盘"):
    val prevData = PathUtil.dataRoot
    val prevMachine = PathUtil.machineRoot
    val prevOverride = EnrollGuard.explicitAllowOverrideForTests
    val temp = os.Path(Files.createTempDirectory("mt-step2-pkce-"), os.pwd)
    val registerCalls = new AtomicInteger()
    val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    def jsonResp(ex: com.sun.net.httpserver.HttpExchange, body: String): Unit =
      ex.getRequestBody.transferTo(java.io.OutputStream.nullOutputStream())
      ex.getRequestBody.close()
      val b = body.getBytes("UTF-8")
      ex.getResponseHeaders.add("Content-Type", "application/json")
      ex.sendResponseHeaders(200, b.length.toLong)
      ex.getResponseBody.write(b)
      ex.close()
    server.createContext(
      "/oidc/token",
      ex => jsonResp(ex, s"""{"access_token":"tok-b","id_token":"${jwt(SubB, "b@example.com")}"}""")
    )
    server.createContext(
      "/api/device/register",
      ex =>
        registerCalls.incrementAndGet()
        jsonResp(ex, """{"deviceToken":"dev-b","networkId":"net"}""")
    )
    server.start()
    val url = s"http://127.0.0.1:${server.getAddress.getPort}"
    try
      val acctA = setupAccountMachine(temp, SubA, "a@example.com")
      PathUtil.setMachineRoot(temp)
      EnrollGuard.explicitAllowOverrideForTests = Some(false)
      val outcome = Dispatcher
        .parallel[IO]
        .use { dispatcher =>
          for
            ms <- NeblinkService.create(0, dispatcher)
            _ <- ms.updateConfig(
              _.copy(
                logto = Some(LogtoConfig(endpoint = url, clientId = "legacy", pkceClientId = Some("pkce"))),
                neblinkServer = Some(NeblinkServerConfig(url = url, networkId = "net", secret = "sec"))
              )
            )
            routes = mkRoutes(ms, 6138)
            apiApp = routes.routes.orNotFound
            cbApp = routes.authCallbackRoutes.orNotFound
            startResp <- apiApp.run(
              Request[IO](Method.POST, uri"/neblink/auth/start")
                .withHeaders(org.http4s.headers.Authorization(Credentials.Token(AuthScheme.Bearer, "local-test")))
                .withEntity(Json.obj("takeover" -> true.asJson))
            )
            startJson <- startResp.as[Json]
            authorizeUrl = startJson.hcursor
              .downField("authorizeUrl")
              .as[String]
              .toOption
              .getOrElse(fail(s"expected authorizeUrl, got ${startResp.status}: ${startJson.noSpaces}"))
            state = Uri.unsafeFromString(authorizeUrl).params.get("state").get
            cbResp <- cbApp.run(
              Request[IO](Method.GET, Uri.unsafeFromString(s"/callback?code=c1&state=$state"))
            )
            cbBody <- cbResp.bodyText.compile.string
          yield (cbResp.status, cbBody)
        }
        .unsafeRunSync()

      assertEquals(outcome._1, Status.Conflict, s"应 409 拒绝，实际: ${outcome._1} ${outcome._2}")
      assert(outcome._2.contains("stand account switch"), s"回调拒绝页应给出 stand account switch: ${outcome._2}")
      assert(outcome._2.contains("stand logout"), s"回调拒绝页应给出 stand logout: ${outcome._2}")
      assertEquals(registerCalls.get(), 0, "被拒时绝不调 register")
      assert(!os.exists(acctA / "neblink" / "device.json"), "绝不在 A 账号根内热写 B 凭据")
      assert(!os.exists(temp / "accounts" / AccountRoot.dirNameOf(SubB)), "不得建 B 账号目录")
      assertEquals(AccountRoot.readPointer(temp).map(_.accountSub), Some(SubA), "active-account 指针保持为 A")
    finally
      server.stop(0)
      EnrollGuard.explicitAllowOverrideForTests = prevOverride
      PathUtil.setMachineRoot(prevMachine)
      PathUtil.setDataRoot(prevData)
      os.remove.all(temp)

  test("T4: NeblinkRoutes auth/password 即使带 takeover=true，A 进程内 B 登录必须 409 拒绝且不注册不落盘"):
    val prevData = PathUtil.dataRoot
    val prevMachine = PathUtil.machineRoot
    val prevOverride = EnrollGuard.explicitAllowOverrideForTests
    val temp = os.Path(Files.createTempDirectory("mt-step2-pwd-"), os.pwd)
    val registerCalls = new AtomicInteger()
    val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    lazy val baseUrl = s"http://127.0.0.1:${server.getAddress.getPort}"
    def sendResp(ex: com.sun.net.httpserver.HttpExchange, status: Int, body: String): Unit =
      ex.getRequestBody.transferTo(java.io.OutputStream.nullOutputStream())
      ex.getRequestBody.close()
      val b = body.getBytes("UTF-8")
      ex.getResponseHeaders.add("Content-Type", "application/json")
      ex.sendResponseHeaders(status, b.length.toLong)
      ex.getResponseBody.write(b)
      ex.close()
    @volatile var lastState = ""
    server.createContext(
      "/oidc/auth",
      ex =>
        val q = Option(ex.getRequestURI.getRawQuery).getOrElse("")
        q.split("&").find(_.startsWith("state=")).foreach(s => lastState = s.stripPrefix("state="))
        ex.getResponseHeaders.add("Location", s"$baseUrl/sign-in")
        sendResp(ex, 303, "{}")
    )
    server.createContext(
      "/api/experience",
      ex =>
        val method = ex.getRequestMethod
        val path = ex.getRequestURI.getPath
        if method == "PUT" && path == "/api/experience" then sendResp(ex, 204, "")
        else if path == "/api/experience/verification/password" then sendResp(ex, 200, """{"verificationId":"ver-1"}""")
        else if path == "/api/experience/identification" then sendResp(ex, 204, "")
        else if path == "/api/experience/submit" then sendResp(ex, 200, s"""{"redirectTo":"$baseUrl/oidc/consent"}""")
        else sendResp(ex, 404, "{}")
    )
    server.createContext(
      "/oidc/consent",
      ex =>
        val cbPort = scala.util.Using.resource(new java.net.ServerSocket(0))(_.getLocalPort)
        val loc =
          if lastState.nonEmpty then s"http://127.0.0.1:$cbPort/auth/callback?code=pwd-code&state=$lastState"
          else s"http://127.0.0.1:$cbPort/auth/callback?code=pwd-code"
        ex.getResponseHeaders.add("Location", loc)
        sendResp(ex, 303, "{}")
    )
    server.createContext(
      "/oidc/token",
      ex => sendResp(ex, 200, s"""{"access_token":"tok-b","id_token":"${jwt(SubB, "b@example.com")}"}""")
    )
    server.createContext(
      "/api/device/register",
      ex =>
        registerCalls.incrementAndGet()
        sendResp(ex, 200, """{"deviceToken":"dev-b","networkId":"net"}""")
    )
    server.start()
    try
      val acctA = setupAccountMachine(temp, SubA, "a@example.com")
      PathUtil.setMachineRoot(temp)
      EnrollGuard.explicitAllowOverrideForTests = Some(false)
      val outcome = Dispatcher
        .parallel[IO]
        .use { dispatcher =>
          for
            ms <- NeblinkService.create(0, dispatcher)
            _ <- ms.updateConfig(
              _.copy(
                logto = Some(LogtoConfig(endpoint = baseUrl, clientId = "legacy", pkceClientId = Some("pkce"))),
                neblinkServer = Some(NeblinkServerConfig(url = baseUrl, networkId = "net", secret = "sec"))
              )
            )
            routes = mkRoutes(ms, 6138)
            apiApp = routes.routes.orNotFound
            resp <- apiApp.run(
              Request[IO](Method.POST, uri"/neblink/auth/password")
                .withHeaders(org.http4s.headers.Authorization(Credentials.Token(AuthScheme.Bearer, "local-test")))
                .withEntity(
                  Json.obj(
                    "account" -> "b@example.com".asJson,
                    "password" -> "secret123".asJson,
                    "takeover" -> true.asJson
                  )
                )
            )
            body <- resp.bodyText.compile.string
          yield (resp.status, body)
        }
        .unsafeRunSync()

      assertEquals(outcome._1, Status.Conflict, s"headless takeover 应 409 拒绝，实际: ${outcome._1} ${outcome._2}")
      assert(outcome._2.contains("stand account switch"), s"拒绝响应应含 stand account switch: ${outcome._2}")
      assertEquals(registerCalls.get(), 0, "被拒时绝不调 register")
      assert(!os.exists(acctA / "neblink" / "device.json"), "绝不在 A 账号根内热写 B 凭据")
    finally
      server.stop(0)
      EnrollGuard.explicitAllowOverrideForTests = prevOverride
      PathUtil.setMachineRoot(prevMachine)
      PathUtil.setDataRoot(prevData)
      os.remove.all(temp)

  test("T5: BootLoginLeg.launch 接 LoginGuard — 机器指针=A 且有活实例时即使 device.json 缺失也拒绝发起登录"):
    val prevData = PathUtil.dataRoot
    val prevMachine = PathUtil.machineRoot
    val prevOverride = EnrollGuard.explicitAllowOverrideForTests
    val temp = os.Path(Files.createTempDirectory("mt-step2-boot-"), os.pwd)
    val browserCalls = new AtomicInteger()
    try
      setupAccountMachine(temp, SubA, "a@example.com")
      PathUtil.setMachineRoot(temp)
      // 显式放行 EnrollGuard（且用非 prod URL），确保不会在 EnrollGuard 短路，真正打到 LoginGuard
      EnrollGuard.explicitAllowOverrideForTests = Some(true)
      val sock = new java.net.ServerSocket(0)
      val port = sock.getLocalPort
      sock.close()
      GatewayConfig.setPort(port)
      val probe = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0)
      probe.createContext(
        "/api/health",
        ex =>
          val b = s"""{"ok":true,"product":"${Branding.productName}"}""".getBytes("UTF-8")
          ex.sendResponseHeaders(200, b.length.toLong)
          ex.getResponseBody.write(b)
          ex.close()
      )
      probe.start()
      try
        val launched = Dispatcher
          .parallel[IO]
          .use { dispatcher =>
            for
              ms <- NeblinkService.create(0, dispatcher)
              _ <- ms.updateConfig(
                _.copy(
                  logto =
                    Some(LogtoConfig(endpoint = "https://auth.example.com", clientId = "c", pkceClientId = Some("p"))),
                  neblinkServer =
                    Some(NeblinkServerConfig(url = s"http://127.0.0.1:$port", networkId = "n", secret = "s"))
                )
              )
              routes = mkRoutes(ms, port)
              res <- BootLoginLeg.launch(
                ms,
                Some(routes.restApiCtx),
                _ => IO(browserCalls.incrementAndGet()).void
              )
            yield res
          }
          .unsafeRunSync()

        assert(!launched, "A 在跑时 BootLoginLeg 不得发起登录")
        assertEquals(browserCalls.get(), 0, "被 LoginGuard 拒绝后不得打开浏览器")
      finally probe.stop(0)
    finally
      EnrollGuard.explicitAllowOverrideForTests = prevOverride
      PathUtil.setMachineRoot(prevMachine)
      PathUtil.setDataRoot(prevData)
      os.remove.all(temp)

end TakeoverBypassClosureSpec
