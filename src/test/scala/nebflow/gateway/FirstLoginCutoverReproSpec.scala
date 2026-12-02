package nebflow.gateway

import cats.effect.std.Dispatcher
import cats.effect.{IO, Ref}
import com.sun.net.httpserver.HttpServer
import munit.CatsEffectSuite
import nebflow.core.root.{AccountRoot, RootLadder, RootLayer}
import nebflow.neblink.core.*
import nebflow.neblink.identity.*
import nebflow.shared.*
import org.http4s.*

import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

/**
 * 步骤 0 判词复现 spec（只读复现，不改生产源码）：
 * 验证全新安装（1. 空目录无 layout.json 无凭据；2. 未登录层有 layout.json 无凭据无指针）
 * 走今天并入的登录回调链（stand login 与 BootLoginLeg 共用的 PKCE 回调落盘链）能否成功晋升为账号层。
 */
class FirstLoginCutoverReproSpec extends CatsEffectSuite:

  private val specPort: Int =
    val s = new java.net.ServerSocket(0)
    try s.getLocalPort
    finally s.close()

  private def jwt(sub: String): String =
    val payload = java.util.Base64.getUrlEncoder.withoutPadding.encodeToString(s"""{"sub":"$sub"}""".getBytes("UTF-8"))
    s"header.$payload.signature"

  private def withMachineFixture[A](initLayout: Boolean)(
    f: (os.Path, RestApiRoutes, AtomicInteger, AtomicInteger) => IO[A]
  ): IO[A] =
    val prevData = PathUtil.dataRoot
    val prevMachine = PathUtil.machineRoot
    val temp = os.Path(Files.createTempDirectory("mt-step0-repro-"), os.pwd)
    if initLayout then
      AccountRoot.writeLayoutMarker(temp)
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
        tokenCalls.incrementAndGet()
        response(ex, s"""{"access_token":"test-access","id_token":"${jwt("user-new-1")}"}""")
    )
    server.createContext(
      "/api/device/register",
      ex =>
        registerCalls.incrementAndGet()
        response(ex, """{"deviceToken":"test-device","networkId":"test-network"}""")
    )
    server.start()
    val url = s"http://127.0.0.1:${server.getAddress.getPort}"
    // 模拟生产 Main.scala 启动序：只调用 setMachineRoot，由 RootLadder 自动解析层次
    PathUtil.setMachineRoot(temp)
    EnrollGuard.explicitAllowOverrideForTests = Some(false)
    val run = Dispatcher.parallel[IO].use { dispatcher =>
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
        result <- f(temp, routes, tokenCalls, registerCalls)
      yield result
    }
    run.guarantee(IO {
      EnrollGuard.explicitAllowOverrideForTests = None
      server.stop(0)
      PathUtil.setMachineRoot(prevMachine)
      PathUtil.setDataRoot(prevData)
      os.remove.all(temp)
    })

  private def callback(routes: RestApiRoutes, query: String): IO[Response[IO]] =
    routes.authCallbackRoutes.orNotFound.run(Request[IO](Method.GET, Uri.unsafeFromString(s"/callback?$query")))

  test("step0-repro-1: 未登录层(有layout.json无指针无凭据)首次登录应写active-account并晋升账号层"):
    withMachineFixture(initLayout = true) { (machineRoot, routes, _, _) =>
      assertEquals(RootLadder.current.name, RootLayer.UnauthenticatedName)
      for
        _ <- AuthRoutes.pkceLogin.start("test-verifier", "state-unauth", Some("https://mystand.space/profile"))
        resp <- callback(routes, "code=test-code&state=state-unauth")
        _ = assertEquals(resp.status, Status.Found)
        loc = resp.headers.headers.find(_.name.toString.equalsIgnoreCase("Location")).map(_.value).getOrElse("")
        _ = assert(loc.contains("bind=ok"), s"expected bind=ok, got Location=$loc")
        ptr = AccountRoot.readPointer(machineRoot)
        _ = assert(ptr.exists(_.accountSub == "user-new-1"), s"expected active-account pointer, got $ptr")
        afterRestart = RootLadder.resolve(machineRoot)
        _ = assertEquals(afterRestart.name, RootLayer.AccountName)
      yield ()
    }

  test("step0-repro-2: 全新空目录(无layout.json无指针无凭据)首次登录应写active-account并晋升账号层"):
    withMachineFixture(initLayout = false) { (machineRoot, routes, _, _) =>
      assertEquals(RootLadder.current.name, RootLayer.FlatName)
      for
        _ <- AuthRoutes.pkceLogin.start("test-verifier", "state-flat", Some("https://mystand.space/profile"))
        resp <- callback(routes, "code=test-code&state=state-flat")
        _ = assertEquals(resp.status, Status.Found)
        loc = resp.headers.headers.find(_.name.toString.equalsIgnoreCase("Location")).map(_.value).getOrElse("")
        _ = assert(loc.contains("bind=ok"), s"expected bind=ok, got Location=$loc")
        ptr = AccountRoot.readPointer(machineRoot)
        _ = assert(ptr.exists(_.accountSub == "user-new-1"), s"expected active-account pointer, got $ptr")
        afterRestart = RootLadder.resolve(machineRoot)
        _ = assertEquals(afterRestart.name, RootLayer.AccountName)
      yield ()
    }

end FirstLoginCutoverReproSpec
