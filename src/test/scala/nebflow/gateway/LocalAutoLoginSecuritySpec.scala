package nebflow.gateway

import cats.effect.{IO, Ref}
import cats.effect.unsafe.implicits.global
import nebflow.shared.{NebflowServiceConfig, PathUtil}
import org.http4s.implicits.*
import munit.FunSuite
import org.http4s.*
import org.typelevel.ci.CIString

class LocalAutoLoginSecuritySpec extends FunSuite:
  // 测试内取的动态空闲端口（固定 6138 会被 test-hermetic 记为 fixed-port；本 spec 不绑定端口，
  // 端口只作为 Host/回调串与 gatewayPort 配置值参与判据）。
  private val specPort: Int =
    val s = new java.net.ServerSocket(0)
    try s.getLocalPort
    finally s.close()

  private def request(origin: String, host: String = s"127.0.0.1:$specPort"): Request[IO] =
    Request[IO]().putHeaders(Header.Raw(CIString("Origin"), origin), Header.Raw(CIString("Host"), host))

  test("only exact website origin and real loopback with exact host are accepted") {
    val good = request("https://mystand.space")
    assert(LocalAutoLoginRoutes.allowed(SpecRequests.withRemote(good, Some(SpecRequests.LoopbackV4)), specPort))
    assert(!LocalAutoLoginRoutes.allowed(SpecRequests.withRemote(good, Some(SpecRequests.Lan)), specPort))
    assert(!LocalAutoLoginRoutes.allowed(SpecRequests.withRemote(request("https://evil.example"), Some(SpecRequests.LoopbackV4)), specPort))
    assert(!LocalAutoLoginRoutes.allowed(SpecRequests.withRemote(request("https://mystand.space", s"evil.example:$specPort"), Some(SpecRequests.LoopbackV4)), specPort))
  }
  test("public status and CORS preflight work without gateway credentials") {
    val root = os.temp.dir(prefix = "auto-login-routes-")
    val old = PathUtil.dataRoot
    PathUtil.setDataRoot(root)
    try
      val routes = new RestApiRoutes(
        tokenRef = Ref.unsafe[IO, String]("private-token"),
        configRef = Ref.unsafe[IO, NebflowServiceConfig](NebflowServiceConfig()),
        sharedResources = null, sessionStore = null, wsRoutes = null, gatewayPort = specPort
      ).routes.orNotFound
      val req = Request[IO](Method.GET, uri"/neblink/local/auto-login/status")
        .putHeaders(Header.Raw(CIString("Origin"), "https://mystand.space"), Header.Raw(CIString("Host"), s"127.0.0.1:$specPort"))
      val response = routes.run(SpecRequests.withRemote(req, Some(SpecRequests.LoopbackV4))).unsafeRunSync()
      assertEquals(response.status, Status.Ok)
      assert(response.as[String].unsafeRunSync().contains("\"loggedIn\":false"))
      val preflight = routes.run(SpecRequests.withRemote(req.withMethod(Method.OPTIONS), Some(SpecRequests.LoopbackV4))).unsafeRunSync()
      assertEquals(preflight.status, Status.Ok)
      assert(preflight.headers.headers.exists(h => h.name == CIString("Access-Control-Allow-Private-Network") && h.value == "true"))
      val wrong = req.putHeaders(Header.Raw(CIString("Origin"), "https://evil.example"))
      assertEquals(routes.run(SpecRequests.withRemote(wrong, Some(SpecRequests.LoopbackV4))).unsafeRunSync().status, Status.Forbidden)
      val post = Request[IO](Method.POST, uri"/neblink/local/auto-login")
        .putHeaders(Header.Raw(CIString("Origin"), "https://mystand.space"), Header.Raw(CIString("Host"), s"127.0.0.1:$specPort"), Header.Raw(CIString("Content-Type"), "application/json"))
        .withEntity("{\"returnTo\":\"https://evil.example/\"}")
      val rejected = routes.run(SpecRequests.withRemote(post, Some(SpecRequests.LoopbackV4))).unsafeRunSync()
      assertEquals(rejected.status, Status.BadRequest)
      val hostilePost = post.putHeaders(Header.Raw(CIString("Origin"), "https://evil.example"))
      assertEquals(routes.run(SpecRequests.withRemote(hostilePost, Some(SpecRequests.LoopbackV4))).unsafeRunSync().status, Status.Forbidden)
      assertEquals(routes.run(SpecRequests.withRemote(post, Some(SpecRequests.Lan))).unsafeRunSync().status, Status.Forbidden)
    finally
      PathUtil.setDataRoot(old)
      os.remove.all(root)
  }
  test("auto authorization omits consent prompt while ordinary authorization retains it") {
    def url(auto: Boolean) = nebflow.neblink.logto.LogtoAuthCode.authorizeUrl(
      "https://issuer.example", "client", s"http://127.0.0.1:$specPort/auth/callback", "challenge", "state",
      prompt = AuthRoutes.loginPrompt(forceLogin = false, automatic = auto)
    )
    assert(!url(true).contains("prompt="))
    assert(url(false).contains("prompt=consent"))
  }
  test("return target cannot escape approved origins") {
    assert(LocalAutoLoginRoutes.validReturnTo("https://mystand.space/settings?x=1"))
    assert(!LocalAutoLoginRoutes.validReturnTo("https://mystand.space.evil.example/"))
    assert(!LocalAutoLoginRoutes.validReturnTo("https://mystand.space@evil.example/"))
  }
end LocalAutoLoginSecuritySpec
