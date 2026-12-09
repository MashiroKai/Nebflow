package nebflow.gateway

import cats.effect.std.Dispatcher
import cats.effect.{IO, Ref}
import cats.syntax.all.*
import com.sun.net.httpserver.HttpServer
import munit.CatsEffectSuite
import nebflow.neblink.core.*
import nebflow.neblink.identity.*
import nebflow.shared.*
import org.http4s.*
import org.typelevel.ci.CIString

import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

class AutoLoginCallbackIntegrationSpec extends CatsEffectSuite:
  private val target = "https://mystand.space/settings?x=1"

  // 测试内取的动态空闲端口（固定 6138 会被 test-hermetic 记为 fixed-port；本 spec 不绑定它，
  // 端口只作为 gatewayPort 配置值与 Host 判据的一部分）。
  private val specPort: Int =
    val s = new java.net.ServerSocket(0)
    try s.getLocalPort
    finally s.close()

  private def jwt(sub: String): String =
    val payload = java.util.Base64.getUrlEncoder.withoutPadding.encodeToString(s"{\"sub\":\"$sub\"}".getBytes("UTF-8"))
    s"header.$payload.signature"

  private def withFixture[A](
    existingSub: Option[String] = None,
    configureServer: Boolean = true,
    badToken: Boolean = false
  )(
    f: (RestApiRoutes, AtomicInteger, AtomicInteger, String) => IO[A]
  ): IO[A] =
    val data = PathUtil.dataRoot
    val machine = PathUtil.machineRoot
    val temp = os.Path(Files.createTempDirectory("auto-login-callback"), os.pwd)
    val tokenCalls = new AtomicInteger()
    val registerCalls = new AtomicInteger()
    val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    def response(ex: com.sun.net.httpserver.HttpExchange, body: String): Unit =
      ex.getRequestBody.transferTo(java.io.OutputStream.nullOutputStream())
      ex.getRequestBody.close()
      val b = body.getBytes("UTF-8")
      ex.getResponseHeaders.add("Content-Type", "application/json")
      ex.sendResponseHeaders(200, b.length.toLong)
      ex.getResponseBody.write(b)
      ex.close()
    server.createContext(
      "/oidc/token",
      ex =>
        tokenCalls.incrementAndGet();
        response(ex, if badToken then "{}" else s"""{"access_token":"test-access","id_token":"${jwt("user-B")}"}""")
    )
    server.createContext(
      "/api/device/register",
      ex =>
        registerCalls.incrementAndGet(); response(ex, """{"deviceToken":"test-device","networkId":"test-network"}""")
    )
    server.start()
    val url = s"http://127.0.0.1:${server.getAddress.getPort}"
    PathUtil.setMachineRoot(temp)
    PathUtil.setDataRoot(temp)
    // 环境闸封缝（见 EnrollGuard.explicitAllowOverrideForTests）：本机 User/Machine 级
    // NEBFLOW_ALLOW_PROD_ENROLL=1 会穿透测试 JVM，令案 b① 的隔离闸恒放行 —— 修前
    // 「isolated root without configured target」一例真打了一次生产 register（403 拒）。
    EnrollGuard.explicitAllowOverrideForTests = Some(false)
    val run = Dispatcher.parallel[IO].use { dispatcher =>
      for
        ms <- NeblinkService.create(0, dispatcher)
        _ <- ms.updateConfig(
          _.copy(
            logto = Some(LogtoConfig(endpoint = url, clientId = "legacy", pkceClientId = Some("pkce"))),
            neblinkServer = Option
              .when(configureServer)(NeblinkServerConfig(url = url, networkId = "test-network", secret = "test-secret"))
          )
        )
        _ <- existingSub.traverse_(sub =>
          DeviceCredential.save(
            DeviceCredential(url, "test-network", "old-device", "old-token", Some(LogtoRefresh("", 0L, Some(jwt(sub)))))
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
        result <- f(routes, tokenCalls, registerCalls, url)
      yield result
    }
    run.guarantee(IO {
      EnrollGuard.explicitAllowOverrideForTests = None
      server.stop(0); PathUtil.setDataRoot(data); PathUtil.setMachineRoot(machine); os.remove.all(temp)
    })

  private def callback(routes: RestApiRoutes, query: String): IO[Response[IO]] =
    routes.authCallbackRoutes.orNotFound.run(Request[IO](Method.GET, Uri.unsafeFromString(s"/callback?$query")))

  test("successful callback registers and persists before returning success") {
    withFixture() { (routes, tokens, registrations, _) =>
      for
        _ <- AuthRoutes.pkceLogin.start("test-verifier", "state-success", Some(target))
        resp <- callback(routes, "code=test-code&state=state-success")
        cred <- DeviceCredential.load.map(_.orElse {
          val p = nebflow.core.root.AccountRoot.accountRoot(PathUtil.machineRoot, "user-B") / "neblink" / "device.json"
          if os.isFile(p) then io.circe.parser.decode[DeviceCredential](os.read(p)).toOption else None
        })
        _ = assertEquals(resp.status, Status.Found)
        _ = assert(
          resp.headers.headers.exists(h =>
            h.name.toString.equalsIgnoreCase("Location") && h.value == target + "&bind=ok"
          )
        )
        _ = assertEquals(tokens.get, 1)
        _ = assertEquals(registrations.get, 1)
        _ = assert(cred.exists(_.logto.flatMap(_.idToken).contains(jwt("user-B"))))
      yield ()
    }
  }

  test("other account is rejected before any registration side effect") {
    withFixture(Some("user-A")) { (routes, tokens, registrations, _) =>
      for
        before <- DeviceCredential.readAccountSubOnly
        _ <- AuthRoutes.pkceLogin.start("test-verifier", "state-mismatch", Some(target))
        resp <- callback(routes, "code=test-code&state=state-mismatch")
        after <- DeviceCredential.readAccountSubOnly
        _ = assertEquals(resp.status, Status.Found)
        _ = assert(
          resp.headers.headers.exists(h =>
            h.name.toString.equalsIgnoreCase("Location") && h.value.endsWith("&bind=failed&reason=account-mismatch")
          )
        )
        _ = assertEquals(tokens.get, 1)
        _ = assertEquals(registrations.get, 0)
        _ = assertEquals(after, before)
      yield ()
    }
  }

  test("isolated root without configured target refuses before token exchange") {
    withFixture(configureServer = false) { (routes, tokens, registrations, _) =>
      for
        _ <- AuthRoutes.pkceLogin.start("test-verifier", "state-isolated", Some(target))
        resp <- callback(routes, "code=test-code&state=state-isolated")
        _ = assertEquals(resp.status, Status.Found)
        _ = assert(
          resp.headers.headers.exists(h =>
            h.name.toString.equalsIgnoreCase("Location") && h.value.endsWith("&bind=failed&reason=error")
          )
        )
        _ = assertEquals(tokens.get, 0)
        _ = assertEquals(registrations.get, 0)
      yield ()
    }
  }

  test("isolated root rejects auto-login even with a configured local target") {
    withFixture() { (routes, tokens, registrations, _) =>
      val req = Request[IO](Method.POST, Uri.unsafeFromString("/neblink/local/auto-login"))
        .putHeaders(
          Header.Raw(CIString("Origin"), "https://mystand.space"),
          Header.Raw(CIString("Host"), s"127.0.0.1:$specPort"),
          Header.Raw(CIString("Content-Type"), "application/json")
        )
        .withEntity("{}")
      for
        resp <- routes.routes.orNotFound.run(SpecRequests.withRemote(req, Some(SpecRequests.LoopbackV4)))
        _ = assertEquals(resp.status, Status.BadRequest)
        _ = assertEquals(tokens.get, 0)
        _ = assertEquals(registrations.get, 0)
      yield ()
    }
  }

  test("token exchange error returns the contract error code without registration") {
    withFixture(badToken = true) { (routes, tokens, registrations, _) =>
      for
        _ <- AuthRoutes.pkceLogin.start("test-verifier", "state-exchange-error", Some(target))
        resp <- callback(routes, "code=test-code&state=state-exchange-error")
        _ = assertEquals(resp.status, Status.Found)
        _ = assert(
          resp.headers.headers.exists(h =>
            h.name.toString.equalsIgnoreCase("Location") && h.value.endsWith("&bind=failed&reason=exchange-failed")
          )
        )
        _ = assertEquals(tokens.get, 1)
        _ = assertEquals(registrations.get, 0)
      yield ()
    }
  }

  test("cancel returns safely once; replay cannot reuse return target") {
    withFixture() { (routes, _, _, _) =>
      for
        _ <- AuthRoutes.pkceLogin.start("test-verifier", "state-cancel", Some(target))
        resp <- callback(routes, "error=access_denied&state=state-cancel")
        replay <- callback(routes, "error=access_denied&state=state-cancel")
        _ = assertEquals(resp.status, Status.Found)
        _ = assert(
          resp.headers.headers.exists(h =>
            h.name.toString.equalsIgnoreCase("Location") && h.value == target + "&bind=cancelled"
          )
        )
        _ = assertEquals(replay.status, Status.BadRequest)
      yield ()
    }
  }
end AutoLoginCallbackIntegrationSpec
