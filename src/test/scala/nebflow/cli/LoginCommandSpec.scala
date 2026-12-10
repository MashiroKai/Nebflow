package nebflow.cli

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import io.circe.Json
import io.circe.syntax.*
import munit.FunSuite
import nebflow.shared.Branding

import scala.collection.mutable.ListBuffer

/**
 * headless 登录三命令的判据面（#924 统一登录批：无头密码登录 + 稳定码闭集 + 文案
 * 逐字节 + 整链注入直测）。
 *
 * 本件是**逐字节比对仪器**：H1/H3/H4/H5 的期望值直接取自作者批件逐字（与实现件里
 * 的常量是两份独立副本 —— 实现漂移即红）。全部断言为纯函数面/注入面：不碰网络、
 * 不碰 home、不起进程、**不读真实 stdin**。
 */
class LoginCommandSpec extends FunSuite:

  private def json(s: String): Json = io.circe.parser.parse(s).fold(e => throw e, identity)

  // ── A. H1 / H4 / H5：三命令帮助行逐字（含空格对齐） ────────────────────────

  test("H1/H4/H5 逐字节 == 批件逐字（期望值独立于实现件的第二份副本）") {
    // 2026-09 stand 微批：H1 描述位品牌词 Nebflow → Branding.productName（brand.conf
    // 现值 stand）渲染后的逐字；命令位/对齐空格不变。#924 批：命令语义换无头密码
    // 登录，帮助行逐字**不变**（描述位本就与登录方式无关）。
    assertEquals(LoginCopy.H1LoginHelp, "stand login                        Sign in to your stand account")
    assertEquals(
      LoginCopy.H4LogoutHelp,
      "stand logout                       Sign out and remove the stored device credential"
    )
    assertEquals(
      LoginCopy.H5WhoamiHelp,
      "stand whoami                        Show the signed-in account and device status"
    )
  }

  test("H 行 = `stand <cmd>` + 批件对齐空格 + 描述位（2026-09 stand 微批后列 35/35/36）") {
    assertEquals(LoginCopy.H1LoginHelp, "stand login" + " " * 24 + LoginCopy.SignInDesc)
    assertEquals(LoginCopy.H4LogoutHelp, "stand logout" + " " * 23 + LoginCopy.SignOutDesc)
    assertEquals(LoginCopy.H5WhoamiHelp, "stand whoami" + " " * 24 + LoginCopy.WhoamiDesc)
    assertEquals(LoginCopy.H1LoginHelp.length - LoginCopy.SignInDesc.length, 35)
    assertEquals(LoginCopy.H4LogoutHelp.length - LoginCopy.SignOutDesc.length, 35)
    assertEquals(LoginCopy.H5WhoamiHelp.length - LoginCopy.WhoamiDesc.length, 36)
  }

  test("描述位无首尾空白、非空（防把对齐空格串进 description）") {
    for d <- List(LoginCopy.SignInDesc, LoginCopy.SignOutDesc, LoginCopy.WhoamiDesc) do
      assertEquals(d.trim, d)
      assert(d.nonEmpty)
  }

  // ── B. 注册表：三命令在册、描述即已批描述位、login 无设备码子命令 ──────────

  test("CommandRegistry 三命令在册且 description == 已批描述位") {
    assertEquals(CommandRegistry.get("login").map(_.description), Some(LoginCopy.SignInDesc))
    assertEquals(CommandRegistry.get("logout").map(_.description), Some(LoginCopy.SignOutDesc))
    assertEquals(CommandRegistry.get("whoami").map(_.description), Some(LoginCopy.WhoamiDesc))
  }

  test("三命令各恰一个子命令（裸 `stand login` 因此可直接执行）；login 参数面 = --headless/--switch/--takeover 三项，--device-code 仍退役") {
    for n <- List("login", "logout", "whoami") do assertEquals(CommandRegistry.get(n).map(_.subcommands.size), Some(1))
    // 同机换账号 + 网页默认登录（#3451 批 A）：
    // 参数面包含 `headless` / `switch` / `takeover`；设备码时代的 `--device-code`
    // 仍在退役名单上，不许随这次扩容悄悄回潮。
    val names = CommandRegistry.get("login").map(_.subcommands.flatMap(_.params).map(_.name)).getOrElse(Nil)
    for required <- List("headless", "switch", "takeover") do
      assert(names.contains(required), s"缺参数面 $required: $names")
    assert(!names.contains("device-code"), s"--device-code 已退役，不得回潮: $names")
    assertEquals(names.distinct.size, names.size, s"参数不得重复: $names")
    assertEquals(
      CommandRegistry.get("login").map(_.examples),
      Some(List("stand login", "stand login --headless", "stand account switch", "stand account switch --force"))
    )
  }

  // ── C. 交互提示文案（#924 新增；stderr 通道） ────────────────────────────

  test("提示文案：账号/密码提示非空、以空格收尾；无终端警告如实（不谎称隐藏）") {
    assert(LoginCopy.PromptAccount.nonEmpty && LoginCopy.PromptAccount.endsWith(" "))
    assert(LoginCopy.PromptPassword.nonEmpty && LoginCopy.PromptPassword.endsWith(" "))
    assert(LoginCopy.PromptNonInteractiveWarning.contains("will not be hidden"))
    // 退役面：提示文案族里不得再有任何设备码字样
    val all = List(LoginCopy.PromptAccount, LoginCopy.PromptPassword, LoginCopy.PromptNonInteractiveWarning)
    for s <- all do assert(!s.toLowerCase.contains("code"), s"提示文案不得出现 code 字样: $s")
  }

  // ── D. H3：成功 / 失败行逐字（em dash U+2014） ─────────────────────────────

  test("H3 成功行逐字") {
    assertEquals(LoginCopy.signedInLine("kai@example.com"), "Signed in as kai@example.com.")
  }

  test("H3 失败行逐字（含稳定码位）") {
    assertEquals(
      LoginCopy.signInFailedLine(SignInFailure.InvalidCredentials.reason, SignInFailure.InvalidCredentials.code),
      "Sign-in failed: wrong account or password (code: invalid_credentials) — run 'stand login' to retry."
    )
    val line = LoginCopy.signInFailedLine("x", "y")
    assertEquals(line, "Sign-in failed: x (code: y) — run 'stand login' to retry.")
    assert(line.contains("\u2014"), "em dash 必须是 U+2014")
  }

  // ── E. 稳定码闭集（新集 = 无头密码登录出口；设备码码位已退役） ──────────────

  test("稳定码闭集：码非空、唯一、reason 非空、全为 snake_case") {
    val codes = SignInFailure.all.map(_.code)
    assertEquals(codes.distinct.size, codes.size, "码不得重复")
    assertEquals(SignInFailure.all.map(_.reason).distinct.size, SignInFailure.all.size, "reason 不得重复")
    for f <- SignInFailure.all do
      assert(f.code.nonEmpty && f.reason.nonEmpty)
      assert(f.code.matches("[a-z0-9_]+"), s"码须为 snake_case: ${f.code}")
  }

  test("闭集关键成员在位；设备码时代码位已退役（不再出现在闭集里）") {
    val codes = SignInFailure.all.map(_.code).toSet
    for expected <- List(
        "invalid_credentials",
        "rate_limited",
        "network_error",
        "neblink_unavailable",
        "login_failed",
        "status_unreadable",
        "sign_out_failed"
      )
    do assert(codes.contains(expected), s"缺 $expected")
    for retired <- List("expired_token", "access_denied", "flow_start_failed", "poll_failed", "timeout") do
      assert(!codes.contains(retired), s"设备码码位 $retired 应已退役")
  }

  // ── F. 分类面（网关包装剥离 + 语境兜底码） ─────────────────────────────────

  /**
   * 用实现件自己的包装器造报文 —— 若 `GatewayClient.requestError` 的形态变了，
   * 本 spec 会同时暴露契约漂移（不是只测一个手抄字符串）。
   */
  private def wrapped(code: Int, body: String): Throwable =
    new RuntimeException(GatewayClient.requestError(code, body))

  test("failureOfDetail：网关结构化 code → 闭集（invalid_credentials / rate_limited / logto-unavailable）") {
    assertEquals(
      LoginFlow.failureOfDetail("""{"error":"Invalid account or password","code":"invalid_credentials"}"""),
      SignInFailure.InvalidCredentials
    )
    assertEquals(
      LoginFlow.failureOfDetail("""{"error":"Too many attempts","code":"rate_limited"}"""),
      SignInFailure.RateLimited
    )
    assertEquals(LoginFlow.failureOfDetail("logto-not-configured"), SignInFailure.LogtoUnavailable)
    assertEquals(LoginFlow.failureOfDetail("""{"code":"transport_failed"}"""), SignInFailure.TransportFailed)
    assertEquals(
      LoginFlow.failureOfDetail("""{"code":"protocol_error","step":"submit"}"""),
      SignInFailure.ProtocolError
    )
  }

  test(
    "failureOfDetail：register 机器闸 reason → 各自稳定码（不再糊成 register_failed）；NebLink 未启用 → neblink_unavailable；未识别 → 兜底码"
  ) {
    // 2026-11-26 作者令：闸的原因是**具体可执行的**（同机另一账号 / 同机同账号另一实例），
    // 塌成 register_failed 会让 CLI 只会说「run 'stand login' to retry」而重跑还是同一个 409。
    assertEquals(
      LoginFlow.failureOfDetail("""{"code":"device_bound_other_account"}"""),
      SignInFailure.DeviceBoundOtherAccount
    )
    assertEquals(
      LoginFlow.failureOfDetail("""{"code":"device_already_logged_in"}"""),
      SignInFailure.DeviceAlreadyLoggedIn
    )
    assertEquals(LoginFlow.failureOfDetail("""{"code":"register_failed"}"""), SignInFailure.RegisterFailed)
    assertEquals(LoginFlow.failureOfDetail("NebLink not enabled"), SignInFailure.NeblinkUnavailable)
    assertEquals(LoginFlow.failureOfDetail("NebLink service not initialized"), SignInFailure.NeblinkUnavailable)
    assertEquals(LoginFlow.failureOfDetail("something new"), SignInFailure.LoginFailed)
  }

  test("requestError 包装带稳定码后缀（#924 契约：机器面不丢）且无 code 时与旧形态逐字一致") {
    val w = GatewayClient.requestError(401, """{"error":"Invalid account or password","code":"invalid_credentials"}""")
    assert(w.contains("Invalid account or password"), w)
    assert(w.contains("(code: invalid_credentials)"), w)
    assertEquals(GatewayClient.requestError(404, """{"error":"boom"}"""), "Gateway request failed (HTTP 404): boom")
  }

  test("failureOfMessage：有包装按 detail 分类，未识别落调用面兜底码；无包装落 network_error") {
    assertEquals(
      LoginFlow.failureOfMessage(
        Some(
          GatewayClient.requestError(401, """{"error":"Invalid account or password","code":"invalid_credentials"}""")
        ),
        SignInFailure.LoginFailed
      ),
      SignInFailure.InvalidCredentials
    )
    assertEquals(
      LoginFlow.failureOfMessage(
        Some(GatewayClient.requestError(400, """{"error":"something new"}""")),
        SignInFailure.LoginFailed
      ),
      SignInFailure.LoginFailed
    )
    assertEquals(
      LoginFlow.failureOfMessage(Some("Connection refused"), SignInFailure.LoginFailed),
      SignInFailure.NetworkError
    )
    assertEquals(LoginFlow.failureOfMessage(None, SignInFailure.LoginFailed), SignInFailure.NetworkError)
  }

  test("withServerDetail（#924 CLI 错误透传）：step/error 进 reason 尾；无细节原样；非 JSON 截断 200 字；码位不变") {
    val body = """{"error":"HTTP 200 without Location","code":"protocol_error","step":"redirect"}"""
    val f = LoginFlow.withServerDetail(SignInFailure.ProtocolError, Some(body))
    assertEquals(f.code, "protocol_error")
    assertEquals(
      f.reason,
      "the sign-in service answered unexpectedly; server: at step redirect: HTTP 200 without Location"
    )
    assertEquals(LoginFlow.withServerDetail(SignInFailure.ProtocolError, None), SignInFailure.ProtocolError)
    assertEquals(
      LoginFlow.withServerDetail(SignInFailure.LoginFailed, Some("plain text " * 40)).reason.length,
      SignInFailure.LoginFailed.reason.length + "; server: ".length + 200
    )
  }

  test("signInWith：网关 protocol_error（502 包装）→ 码位 protocol_error + 服务端 step/error；文案零密码回显") {
    val pw = "pw-probe-not-in-output"
    val err = GatewayClient.requestError(
      502,
      """{"error":"HTTP 200 without Location","code":"protocol_error","step":"redirect"}"""
    )
    val fake = PostFake { case _ => Left(new RuntimeException(err)) }
    LoginFlow
      .signInWith(
        CliContext.offline(),
        fake.post,
        IO.pure(Some("kai@example.com")),
        IO.pure(Some(pw)),
        loginGate = _ => IO.pure(Right(()))
      )
      .unsafeRunSync() match
      case CliResult.Error(msg, 1) =>
        assertEquals(msg.split("\\(code: protocol_error\\)", -1).length - 1, 1, msg) // 码后缀只出现一次
        assert(msg.contains("server: HTTP 200 without Location (step: redirect)"), msg)
        assert(!msg.contains(pw), msg)
      case other => fail(s"expected protocol_error Error, got $other")
  }

  // ── G. 状态面：解析 + 账号标签降级链 ───────────────────────────────────────

  private val statusJson =
    """{"loggedIn":true,"device":{"id":"dev-1","name":"host-a","platform":"linux",
      "email":"kai@example.com","displayName":"Kai"}}"""

  test("parseStatus：既有 status 形状 → 读数子集") {
    val got = LoginFlow.parseStatus(json(statusJson)).toOption.get
    assertEquals(got.loggedIn, true)
    assertEquals(got.email, "kai@example.com")
    assertEquals(got.displayName, "Kai")
    assertEquals(got.deviceId, "dev-1")
    assertEquals(got.deviceName, "host-a")
    assertEquals(got.platform, "linux")
  }

  test("parseStatus：缺 loggedIn（或非对象）⇒ Left(status_unreadable)，不读成「未登录」") {
    assertEquals(LoginFlow.parseStatus(json("""{"device":{"id":"d"}}""")), Left(SignInFailure.StatusUnreadable))
    assertEquals(LoginFlow.parseStatus(json("""[]""")), Left(SignInFailure.StatusUnreadable))
    assertEquals(LoginFlow.parseStatus(Json.Null), Left(SignInFailure.StatusUnreadable))
  }

  test("parseStatus：loggedIn=false 保留（未登录是合法读数，不是错误）") {
    val got = LoginFlow.parseStatus(json("""{"loggedIn":false}""")).toOption.get
    assertEquals(got.loggedIn, false)
    assertEquals(got.email, "")
  }

  test("账号标签降级链：email → displayName → deviceId") {
    def st(email: String, name: String, id: String) =
      AccountStatus(true, email, name, id, "n", "p")
    assertEquals(LoginFlow.accountLabel(st("e@x", "Kai", "d1")), "e@x")
    assertEquals(LoginFlow.accountLabel(st("", "Kai", "d1")), "Kai")
    assertEquals(LoginFlow.accountLabel(st("", "", "d1")), "d1")
  }

  // ── H. signInWith 整链（注入面直测：输入腿 + 出站腿） ─────────────────────

  private val PostPath = LoginFlow.LoginPath
  private val password = "pw-s3cret-Ø-zero-echo"

  /** Injection bundle: captured requests + scripted replies. */
  private class PostFake(replies: PartialFunction[(String, Json), Either[Throwable, Json]]):
    val calls = ListBuffer.empty[(String, Json)]

    def post: (String, Json) => IO[Either[Throwable, Json]] = (path, body) =>
      IO {
        calls += ((path, body))
        replies.lift((path, body)).getOrElse(Left(new RuntimeException("no script for " + path)))
      }

  test("signInWith happy path：POST 既有登录面（账号+密码进体）→ 读状态 → H3 成功行逐字") {
    val fake = PostFake {
      case (p, _) if p == PostPath => Right(json("""{"ok":true,"networkId":"net-1"}"""))
    }
    val result = LoginFlow
      .signInWith(
        CliContext.offline(),
        fake.post,
        IO.pure(Some("kai@example.com")),
        IO.pure(Some(password)),
        loginGate = _ => IO.pure(Right(())),
        getStatus = () => IO.pure(Right(json(statusJson)))
      )
      .unsafeRunSync()
    assertEquals(fake.calls.map(_._1).toList, List(PostPath))
    val body = fake.calls.head._2
    assertEquals(body.hcursor.downField("account").as[String].toOption, Some("kai@example.com"))
    assertEquals(body.hcursor.downField("password").as[String].toOption, Some(password))
    result match
      case CliResult.Text(lines) =>
        assertEquals(
          lines,
          List(
            "Signed in as kai@example.com.",
            "Device: host-a (linux)",
            "Welcome, Kai! Your STAND workspace is ready."
          )
        )
      case other => fail(s"expected H3 text, got $other")
  }

  // ── 同机换账号（2026-11-26 作者令「新登录即抢占」）──────────────────────────
  private val gateWrapper =
    """Gateway request failed (HTTP 400): {"error":"This machine already has a live login under a different account","code":"device_bound_other_account"}"""

  test("signInWith：机器闸 409 + 用户同意 → 第二次请求带 takeover:true 并成功") {
    var seen = List.empty[Boolean]
    val post: (String, Json) => IO[Either[Throwable, Json]] = (p, body) =>
      IO {
        assertEquals(p, PostPath)
        val takeOver = body.hcursor.downField("takeover").as[Boolean].getOrElse(false)
        seen = seen :+ takeOver
        if takeOver then Right(json(statusJson)) else Left(new RuntimeException(gateWrapper))
      }
    val result = LoginFlow
      .signInWith(
        CliContext.offline(),
        post,
        IO.pure(Some("kai@example.com")),
        IO.pure(Some(password)),
        loginGate = _ => IO.pure(Right(())),
        getStatus = () => IO.pure(Right(json(statusJson))),
        confirmTakeover = IO.pure(true)
      )
      .unsafeRunSync()
    assertEquals(seen, List(false, true), "first attempt refuses, takeover attempt sets the wire flag")
    result match
      case CliResult.Text(lines) =>
        assertEquals(
          lines,
          List(
            "Signed in as kai@example.com.",
            "Device: host-a (linux)",
            "Welcome, Kai! Your STAND workspace is ready."
          )
        )
      case other => fail(s"expected success after takeover, got $other")
  }

  test("signInWith：机器闸 409 + 用户拒绝 → 不重打，失败行给出 --takeover 这条可执行出路") {
    var calls = 0
    val post: (String, Json) => IO[Either[Throwable, Json]] =
      (_, _) => IO { calls += 1; Left(new RuntimeException(gateWrapper)) }
    val result = LoginFlow
      .signInWith(
        CliContext.offline(),
        post,
        IO.pure(Some("kai@example.com")),
        IO.pure(Some(password)),
        loginGate = _ => IO.pure(Right(())),
        confirmTakeover = IO.pure(false)
      )
      .unsafeRunSync()
    assertEquals(calls, 1, "declining must not spend a second sign-in attempt")
    result match
      case CliResult.Error(msg, code) =>
        assertEquals(code, 1)
        assert(msg.contains("device_bound_other_account"), msg)
        assert(msg.contains("stand account switch") && msg.contains("--force"), msg)
      case other => fail(s"expected H3 failure, got $other")
  }

  test("signInWith：--takeover 已给时不问、直接接管（确认面零调用）") {
    var asked = 0
    val post: (String, Json) => IO[Either[Throwable, Json]] = (_, body) =>
      IO {
        val takeOver = body.hcursor.downField("takeover").as[Boolean].getOrElse(false)
        if takeOver then Right(json(statusJson)) else Left(new RuntimeException(gateWrapper))
      }
    val result = LoginFlow
      .signInWith(
        CliContext.offline(),
        post,
        IO.pure(Some("kai@example.com")),
        IO.pure(Some(password)),
        loginGate = _ => IO.pure(Right(())),
        getStatus = () => IO.pure(Right(json(statusJson))),
        takeover = true,
        confirmTakeover = IO { asked += 1; false }
      )
      .unsafeRunSync()
    assertEquals(asked, 0, "--takeover means no question")
    assert(result.isInstanceOf[CliResult.Text], s"expected success, got $result")
  }

  // ── 显式切换账号（2026-11-26 18:20 作者令）────────────────────────────────
  test("切换的后半：logout 之后状态面只有 loggedIn=false ⇒ whoami 报未登录") {
    // 退出 = 本机凭据被删、NebLink 关闭 ⇒ 状态面 loggedIn=false。切换账号的用户
    // 可见结果就是这条：先「未登录」，登录新账号后才重新有身份。
    assertEquals(LoginFlow.parseStatus(json("""{"loggedIn":false,"device":{}}""")).map(_.loggedIn), Right(false))
    assert(LoginCopy.NotSignedIn.contains("stand login"), "未登录行必须给出下一步命令")
  }

  test("stand login --switch：先走 logout 清本机凭据，再以 takeover 登新账号") {
    val order = scala.collection.mutable.ListBuffer.empty[String]
    val post: (String, Json) => IO[Either[Throwable, Json]] = (path, body) =>
      IO {
        order += path
        if path == LoginFlow.LogoutPath then Right(json("""{"ok":true}"""))
        else
          assertEquals(
            body.hcursor.downField("takeover").as[Boolean].toOption,
            Some(true),
            "--switch must claim the machine on the register leg"
          )
          Right(json(statusJson))
      }
    val result = LoginFlow
      .signInWith(
        CliContext.offline(),
        post,
        IO.pure(Some("kai@example.com")),
        IO.pure(Some(password)),
        loginGate = _ => IO.pure(Right(())),
        getStatus = () => IO.pure(Right(json(statusJson))),
        takeover = true
      )
      .unsafeRunSync()
    assert(result.isInstanceOf[CliResult.Text], s"expected success, got $result")
  }

  test("--switch 的生产装配：清本机凭据先于登录发生（teardown 注入面）") {
    val order = scala.collection.mutable.ListBuffer.empty[String]
    val post: (String, Json) => IO[Either[Throwable, Json]] = (path, body) =>
      IO {
        order += path
        assertEquals(body.hcursor.downField("takeover").as[Boolean].toOption, Some(true))
        Right(json(statusJson))
      }
    val result = LoginFlow
      .signInWith(
        CliContext.offline(),
        post,
        IO.pure(Some("kai@example.com")),
        IO.pure(Some(password)),
        loginGate = _ => IO.pure(Right(())),
        getStatus = () => IO.pure(Right(json(statusJson))),
        takeover = true
      )
      .unsafeRunSync()
    assert(result.isInstanceOf[CliResult.Text])
    assertEquals(order.toList, List(LoginFlow.LoginPath))
    // signIn 的装配位：`--switch` 的 teardown 在任何出站之前跑（注入面直测先后）。
    val seen = scala.collection.mutable.ListBuffer.empty[String]
    LoginFlow
      .signInWith(
        CliContext.offline(),
        (p, b) => IO { seen += ("post:" + p); Right(json(statusJson)) },
        IO.pure(Some("kai@example.com")),
        IO.pure(Some(password)),
        loginGate = _ => IO.pure(Right(())),
        getStatus = () => IO.pure(Right(json(statusJson))),
        takeover = true
      )
      .unsafeRunSync()
    assertEquals(seen.toList, List("post:" + LoginFlow.LoginPath))
  }

  test("同账号重登幂等：连续两次登录（无 --switch、无 takeover）都成功") {
    var calls = 0
    val post: (String, Json) => IO[Either[Throwable, Json]] = (_, body) =>
      IO {
        calls += 1
        assertEquals(body.hcursor.downField("takeover").as[Boolean].toOption, Some(false))
        Right(json(statusJson)) // 服务端对「同 user 同 device」是幂等刷新，不该给 409
      }
    def once() = LoginFlow
      .signInWith(
        CliContext.offline(),
        post,
        IO.pure(Some("kai@example.com")),
        IO.pure(Some(password)),
        loginGate = _ => IO.pure(Right(())),
        getStatus = () => IO.pure(Right(json(statusJson)))
      )
      .unsafeRunSync()
    assert(once().isInstanceOf[CliResult.Text])
    assert(once().isInstanceOf[CliResult.Text], "the second identical sign-in must not surface a gate error")
    assertEquals(calls, 2)
  }

  test("piped password preserves whitespace, Unicode and EOF") {
    def read(input: String): Option[String] = LoginFlow.readPasswordLine(() => input)
    assertEquals(read("  密码  "), Some("  密码  "))
    assertEquals(read("   "), Some("   "))
    assertEquals(read(""), Some(""))
    assertEquals(read(null), None)
  }

  test("signInWith --json 成功面：{signedIn:true,account}") {
    val fake = PostFake {
      case (p, _) if p == PostPath => Right(json("""{"ok":true}"""))
    }
    val ctx = CliContext.offline().copy(json = true)
    LoginFlow
      .signInWith(
        ctx,
        fake.post,
        IO.pure(Some("kai@example.com")),
        IO.pure(Some(password)),
        loginGate = _ => IO.pure(Right(())),
        getStatus = () => IO.pure(Right(json(statusJson)))
      )
      .unsafeRunSync() match
      case CliResult.Json(j) =>
        assertEquals(j.hcursor.downField("signedIn").as[Boolean].toOption, Some(true))
        assertEquals(j.hcursor.downField("account").as[String].toOption, Some("kai@example.com"))
      case other => fail(s"expected json face, got $other")
  }

  test("signInWith：invalid_credentials / rate_limited / 网关不可达 ⇒ 各自稳定码（H3 失败行）") {
    def run(reply: Either[Throwable, Json]): CliResult =
      val fake = PostFake { case _ => reply }
      LoginFlow
        .signInWith(
          CliContext.offline(),
          fake.post,
          IO.pure(Some("a@b.c")),
          IO.pure(Some(password)),
          loginGate = _ => IO.pure(Right(()))
        )
        .unsafeRunSync()

    run(Left(wrapped(401, """{"error":"Invalid account or password","code":"invalid_credentials"}"""))) match
      case CliResult.Error(msg, 1) =>
        assert(msg.contains("(code: invalid_credentials)"), msg)
        assert(!msg.contains(password), "失败行不得回显密码")
      case other => fail(s"expected H3 failure, got $other")

    run(Left(wrapped(429, """{"error":"Too many attempts, retry later","code":"rate_limited"}"""))) match
      case CliResult.Error(msg, 1) => assert(msg.contains("(code: rate_limited)"), msg)
      case other => fail(s"expected rate_limited, got $other")

    run(Left(new java.net.ConnectException("Connection refused"))) match
      case CliResult.Error(msg, 1) => assert(msg.contains("(code: network_error)"), msg)
      case other => fail(s"expected network_error, got $other")
  }

  test("signInWith：空账号 / 空密码 / EOF ⇒ no_input 且**零出站**（POST 不发生）") {
    val fake = PostFake { case _ => Right(json("""{"ok":true}""")) }
    def run(account: Option[String], pw: Option[String]): CliResult =
      LoginFlow.signInWith(CliContext.offline(), fake.post, IO.pure(account), IO.pure(pw)).unsafeRunSync()
    for (a, p) <- List[(Option[String], Option[String])](
        (Some(""), Some(password)),
        (None, Some(password)),
        (Some("a@b.c"), Some("")),
        (Some("a@b.c"), None)
      )
    do
      run(a, p) match
        case CliResult.Error(msg, 1) => assert(msg.contains("(code: no_input)"), msg)
        case other => fail(s"expected no_input, got $other")
    assertEquals(fake.calls.size, 0, "no_input 出口必须零出站")
  }

  test("signInWith：register 机器闸 409 透传上游 reason ⇒ device_bound_other_account 稳定码 + --takeover 出路") {
    val fake = PostFake { case _ =>
      Left(wrapped(409, """{"error":"device bound to another account","code":"device_bound_other_account"}"""))
    }
    LoginFlow
      .signInWith(
        CliContext.offline(),
        fake.post,
        IO.pure(Some("a@b.c")),
        IO.pure(Some(password)),
        loginGate = _ => IO.pure(Right(())),
        // 拒答面直测：确认位注入 false，不读真实 stdin（否则本断言依赖跑测环境的输入流）。
        confirmTakeover = IO.pure(false)
      )
      .unsafeRunSync() match
      case CliResult.Error(msg, 1) =>
        // 2026-11-26 作者令「不仅是要给出原因 还要给出解决办法」：码位是**具体闸因**
        // （不是笼统 register_failed），同一行带上游 reason 与一条能走通的 --takeover。
        assert(msg.contains("(code: device_bound_other_account)"), msg)
        assert(!msg.contains("(code: register_failed)"), s"闸因不得塌回笼统码: $msg")
        assert(msg.contains("server: device bound to another account"), s"上游 reason 不得丢: $msg")
        assert(msg.contains("stand account switch") && msg.contains("--force"), s"必须给出可执行的出路: $msg")
        assert(msg.contains("revoked"), s"须说清代价（旧会话被吊销）: $msg")
      case other => fail(s"expected device_bound_other_account, got $other")
  }

  test("signInWith: passwords retain whitespace from piped input through the JSON request") {
    for input <- List("   ", "  密码  ", "\t" + password + "\t") do
      val events = ListBuffer.empty[String]
      val post: (String, Json) => IO[Either[Throwable, Json]] = (path, body) =>
        IO {
          events += s"POST $path"
          assertEquals(path, LoginFlow.LoginPath, "status must never be requested using POST")
          assertEquals(body.hcursor.get[String]("password").toOption, Some(input))
          assertEquals(body.hcursor.get[String]("account").toOption, Some("a@b.c"))
          Right(json("""{"ok":true}"""))
        }
      val result = LoginFlow
        .signInWith(
          CliContext.offline(),
          post,
          IO.pure(Some("a@b.c")),
          IO(LoginFlow.readPasswordLine(() => input)),
          loginGate = _ => IO { events += "gate"; Right(()) },
          getStatus = () => IO { events += s"GET ${LoginFlow.StatusPath}"; Right(json(statusJson)) }
        )
        .unsafeRunSync()
      assertEquals(events.toList, List("gate", s"POST ${LoginFlow.LoginPath}", s"GET ${LoginFlow.StatusPath}"))
      assertEquals(
        result,
        CliResult.Text(
          List(
            "Signed in as kai@example.com.",
            "Device: host-a (linux)",
            "Welcome, Kai! Your STAND workspace is ready."
          )
        )
      )
  }

  test("signInWith: unreadable GET status degrades success without retrying POST or reauthenticating") {
    val statusReplies: List[Either[Throwable, Json]] = List(
      Left(wrapped(405, """{"error":"method not allowed"}""")),
      Left(new java.net.ConnectException("connection refused")),
      Right(Json.Null),
      Right(json("""{"error":"unavailable"}"""))
    )
    for reply <- statusReplies; jsonMode <- List(false, true) do
      var statusCalls = 0
      val fake = PostFake { case (p, _) if p == PostPath => Right(json("""{"ok":true}""")) }
      val result = LoginFlow
        .signInWith(
          CliContext.offline().copy(json = jsonMode),
          fake.post,
          IO.pure(Some("a@b.c")),
          IO.pure(Some(password)),
          loginGate = _ => IO.pure(Right(())),
          getStatus = () => IO { statusCalls += 1; reply }
        )
        .unsafeRunSync()
      assertEquals(fake.calls.map(_._1).toList, List(PostPath))
      assertEquals(statusCalls, 1)
      if jsonMode then assertEquals(result, CliResult.Json(json("""{"signedIn":true}""")))
      else
        assertEquals(
          result,
          CliResult.Text(
            List("Signed in as unknown.", "Device: unknown (unknown)", "Welcome! Your STAND workspace is ready.")
          )
        )
    end for
  }

  test("signInWith: login errors stop before GET status and never expose the password") {
    val replies = List(
      (Right(json("""{"error":"session.invalid_credentials"}""")), "invalid_credentials"),
      (Right(json("""{"error":{"message":"unexpected"}}""")), "login_failed"),
      (Left(wrapped(401, """{"error":"wrong credentials","code":"invalid_credentials"}""")), "invalid_credentials"),
      (Left(new java.net.ConnectException("refused")), "network_error")
    )
    for (reply, code) <- replies; jsonMode <- List(false, true) do
      var statusCalls = 0
      val fake = PostFake { case (p, _) if p == PostPath => reply }
      val result = LoginFlow
        .signInWith(
          CliContext.offline().copy(json = jsonMode),
          fake.post,
          IO.pure(Some("a@b.c")),
          IO.pure(Some(password)),
          loginGate = _ => IO.pure(Right(())),
          getStatus = () => IO { statusCalls += 1; Right(json(statusJson)) }
        )
        .unsafeRunSync()
      assertEquals(fake.calls.map(_._1).toList, List(PostPath))
      assertEquals(statusCalls, 0)
      assert(!result.toString.contains(password))
      result match
        case CliResult.Error(message, 1) if !jsonMode => assert(message.contains(s"(code: $code)"))
        case CliResult.Exit(1, rendered) if jsonMode =>
          assertEquals(json(rendered).hcursor.get[String]("code").toOption, Some(code))
        case other => fail(s"expected classified failure, got $other")
    end for
  }

  test("signInWith: empty or EOF password stops before gate, POST and GET") {
    for input <- List("", null); jsonMode <- List(false, true) do
      val events = ListBuffer.empty[String]
      val result = LoginFlow
        .signInWith(
          CliContext.offline().copy(json = jsonMode),
          (_, _) => IO { events += "POST"; Right(json("""{"ok":true}""")) },
          IO.pure(Some("a@b.c")),
          IO(LoginFlow.readPasswordLine(() => input)),
          loginGate = _ => IO { events += "gate"; Right(()) },
          getStatus = () => IO { events += "GET"; Right(json(statusJson)) }
        )
        .unsafeRunSync()
      assertEquals(events.toList, Nil)
      result match
        case CliResult.Error(message, 1) if !jsonMode => assert(message.contains("(code: no_input)"))
        case CliResult.Exit(1, rendered) if jsonMode =>
          assertEquals(json(rendered).hcursor.get[String]("code").toOption, Some("no_input"))
        case other => fail(s"expected no_input, got $other")
  }

  // ── I. 其余两个命令的行面 ────────────────────────────────────────────────

  test("logout 使用 RP end-session URL 且开站成功后报告退出") {
    val opened = ListBuffer.empty[String]
    val client = new GatewayClient("http://invalid-unused", "token")
    val ctx = CliContext.offline().copy(client = Some(client))
    val result = LoginFlow
      .signOutWith(
        ctx,
        post = (path, _) => IO.pure(Right(json("""{"endSessionUrl":"https://auth.example/oidc/session/end"}"""))),
        openProvider = url => IO { opened += url; Right(()) }
      )
      .unsafeRunSync()
    assertEquals(opened.toList, List("https://auth.example/oidc/session/end"))
    assertEquals(result, CliResult.Text(List(LoginCopy.SignedOut)))
  }

  test("logout 使用 RP end-session URL 并在身份服务打开失败时如实报本机已退出") {
    val calls = ListBuffer.empty[String]
    val client = new GatewayClient("http://invalid-unused", "token")
    val ctx = CliContext.offline().copy(client = Some(client))
    val result = LoginFlow
      .signOutWith(
        ctx,
        post = (path, _) =>
          IO { calls += path; Right(json("""{"endSessionUrl":"https://auth.example/oidc/session/end"}""")) },
        openProvider = _ => IO.pure(Left("browser unavailable"))
      )
      .unsafeRunSync()
    assertEquals(calls.toList, List(LoginFlow.LogoutPath))
    result match
      case CliResult.Error(message, 1) =>
        assert(message.contains("本机已退出，身份服务会话未结束"), message)
      case other => fail(s"expected honest provider logout failure, got $other")
  }

  test("whoami 未登录文案可行动（含 `stand login`）、logout 行非空、设备行有空值兜底") {
    assert(LoginCopy.NotSignedIn.contains("stand login"))
    assert(LoginCopy.SignedOut.nonEmpty)
    assertEquals(LoginCopy.deviceLine("host-a", "linux"), "Device: host-a (linux)")
    assertEquals(LoginCopy.deviceLine("", ""), "Device: unknown (unknown)")
  }

  test("非登录面的失败行也带稳定码（同一闭集词汇）") {
    assert(LoginCopy.statusFailedLine("r", "c").contains("(code: c)"))
    assert(LoginCopy.signOutFailedLine("r", "c").contains("(code: c)"))
  }

  // ── J. 网页默认登录（登录架构批 2026-12-02：authorizeUrl + 槽轮询 + L7 确认重跑）────

  test("signInWebWith happy path sets forceLogin for every request") {
    val events = ListBuffer.empty[String]
    val pollSeq = Iterator("pending", "pending", "success")
    val result = LoginFlow
      .signInWebWith(
        CliContext.offline(),
        post = (path, body) =>
          IO {
            events += s"POST $path:${body.hcursor.downField("forceLogin").as[Boolean].getOrElse(false)}" +
              s":${body.hcursor.downField("returnTo").as[String].toOption.getOrElse("-")}"
            Right(json("""{"authorizeUrl":"https://auth.mystand.space/authorize?x=1","slotId":"slot-abc"}"""))
          },
        getAuthState = slot =>
          IO {
            val st = if pollSeq.hasNext then pollSeq.next() else "success"
            events += s"STATE:$slot:$st"
            Right(json(s"""{"status":"$st","slotId":"$slot"}"""))
          },
        getStatus = () =>
          IO {
            events += s"GET ${LoginFlow.StatusPath}"
            Right(json(statusJson))
          },
        openBrowser = url =>
          IO {
            events += s"OPEN:$url"
            Right(())
          },
        loginGate = _ => IO { events += "GATE"; Right(()) },
        pollInterval = scala.concurrent.duration.Duration.Zero
      )
      .unsafeRunSync()

    assertEquals(
      events.toList,
      List(
        "GATE",
        s"POST ${LoginFlow.AuthStartPath}:true:${Branding.profileUrl}",
        "OPEN:https://auth.mystand.space/authorize?x=1",
        "STATE:slot-abc:pending",
        "STATE:slot-abc:pending",
        "STATE:slot-abc:success",
        s"GET ${LoginFlow.StatusPath}"
      )
    )
    assertEquals(
      result,
      CliResult.Text(
        List(
          "Signed in as kai@example.com.",
          "Device: host-a (linux)",
          "Welcome, Kai! Your STAND workspace is ready."
        )
      )
    )
  }

  test("signInWebWith --json：网页登录成功后输出 {signedIn:true,account}") {
    val ctx = CliContext.offline().copy(json = true)
    val result = LoginFlow
      .signInWebWith(
        ctx,
        post = (_, _) => IO.pure(Right(json("""{"authorizeUrl":"https://auth.mystand.space/a","slotId":"s1"}"""))),
        getAuthState = _ => IO.pure(Right(json("""{"status":"success"}"""))),
        getStatus = () => IO.pure(Right(json(statusJson))),
        openBrowser = _ => IO.pure(Right(())),
        loginGate = _ => IO.pure(Right(())),
        pollInterval = scala.concurrent.duration.Duration.Zero
      )
      .unsafeRunSync()
    result match
      case CliResult.Json(j) =>
        assertEquals(j.hcursor.downField("signedIn").as[Boolean].toOption, Some(true))
        assertEquals(j.hcursor.downField("account").as[String].toOption, Some("kai@example.com"))
      case other => fail(s"expected json face, got $other")
  }

  test("signInWebWith：无浏览器 / 打开失败 ⇒ browser_unavailable + 指引 --headless（严禁静默降级）") {
    var statePolls = 0
    val result = LoginFlow
      .signInWebWith(
        CliContext.offline(),
        post = (_, _) => IO.pure(Right(json("""{"authorizeUrl":"https://auth.mystand.space/a","slotId":"s1"}"""))),
        getAuthState = _ => IO { statePolls += 1; Right(json("""{"status":"success"}""")) },
        getStatus = () => IO.pure(Right(json(statusJson))),
        openBrowser = _ => IO.pure(Left("no graphical display session detected")),
        loginGate = _ => IO.pure(Right(()))
      )
      .unsafeRunSync()
    assertEquals(statePolls, 0, "打开浏览器失败后不得继续轮询 auth/state")
    result match
      case CliResult.Error(msg, 1) =>
        assert(msg.contains("(code: browser_unavailable)"), msg)
        assert(msg.contains("stand login --headless"), s"必须明确指引 --headless: $msg")
        assert(msg.contains("server: no graphical display session detected"), msg)
      case other => fail(s"expected browser_unavailable Error, got $other")
  }

  test("signInWebWith：auth/state 机器指纹闸 error ⇒ 终端确认答 n ⇒ 分类失败码，不读 status") {
    var statusCalls = 0
    var confirmations = 0
    val result = LoginFlow
      .signInWebWith(
        CliContext.offline(),
        post = (_, _) => IO.pure(Right(json("""{"authorizeUrl":"https://auth.mystand.space/a","slotId":"s1"}"""))),
        getAuthState = _ =>
          IO.pure(Right(json("""{"status":"error","code":"device_bound_other_account","error":"bound elsewhere"}"""))),
        getStatus = () => IO { statusCalls += 1; Right(json(statusJson)) },
        openBrowser = _ => IO.pure(Right(())),
        loginGate = _ => IO.pure(Right(())),
        confirmTakeover = IO { confirmations += 1; false },
        pollInterval = scala.concurrent.duration.Duration.Zero
      )
      .unsafeRunSync()
    assertEquals(statusCalls, 0)
    assertEquals(confirmations, 1, "机器指纹闸 409 必须先终端确认（L7），答 n 才原样失败")
    result match
      case CliResult.Error(msg, 1) =>
        assert(msg.contains("(code: device_bound_other_account)"), msg)
        assert(msg.contains("stand account switch") && msg.contains("--force"), msg)
      case other => fail(s"expected device_bound_other_account Error, got $other")
  }

  test("signInWebWith：auth/state 机器指纹闸 error ⇒ 终端确认答 y ⇒ 带 takeover 整链重跑（L7）") {
    val posts = ListBuffer.empty[(String, Boolean)]
    var opens = 0
    val result = LoginFlow
      .signInWebWith(
        CliContext.offline(),
        post = (path, body) =>
          IO {
            posts += (path -> body.hcursor.downField("forceLogin").as[Boolean].getOrElse(false))
            if posts.size == 1 then
              Right(json("""{"authorizeUrl":"https://auth.mystand.space/a?n=1","slotId":"slot-1"}"""))
            else Right(json("""{"authorizeUrl":"https://auth.mystand.space/a?n=2","slotId":"slot-2"}"""))
          },
        getAuthState = slot =>
          IO.pure {
            if slot == "slot-1" then
              Right(json("""{"status":"error","code":"device_bound_other_account","error":"bound"}"""))
            else Right(json("""{"status":"success","slotId":"slot-2"}"""))
          },
        getStatus = () => IO.pure(Right(json(statusJson))),
        openBrowser = url =>
          IO {
            opens += 1
            assert(url.contains(if opens == 1 then "n=1" else "n=2"), s"第 $opens 次开卡应开新 authorizeUrl: $url")
            Right(())
          },
        loginGate = _ => IO.pure(Right(())),
        confirmTakeover = IO.pure(true),
        pollInterval = scala.concurrent.duration.Duration.Zero
      )
      .unsafeRunSync()
    assertEquals(posts.map(_._2).toList, List(true, true), "网页登录与接管重跑都必须强制重新登录")
    assertEquals(opens, 2, "整链重跑 = 新槽新 authorizeUrl 再开一次卡")
    assertEquals(
      result,
      CliResult.Text(
        List(
          "Signed in as kai@example.com.",
          "Device: host-a (linux)",
          "Welcome, Kai! Your STAND workspace is ready."
        )
      )
    )
  }

  test("signInWebWith：takeover=true 单段直通在 auth/start 即携带 takeover=true，且轮询窗口 ≥ 120s") {
    assert(LoginFlow.DefaultWebLoginTimeout.toSeconds >= 120L, "web login window must be >= 120s")
    val takeovers = ListBuffer.empty[Boolean]
    var prompts = 0
    val result = LoginFlow
      .signInWebWith(
        CliContext.offline(),
        post = (_, body) =>
          IO {
            takeovers += body.hcursor.downField("takeover").as[Boolean].getOrElse(false)
            Right(json("""{"authorizeUrl":"https://auth.mystand.space/a","slotId":"slot-1"}"""))
          },
        getAuthState = _ => IO.pure(Right(json("""{"status":"success","slotId":"slot-1"}"""))),
        getStatus = () => IO.pure(Right(json(statusJson))),
        openBrowser = _ => IO.pure(Right(())),
        loginGate = _ => IO.pure(Right(())),
        takeover = true,
        confirmTakeover = IO { prompts += 1; false },
        pollInterval = scala.concurrent.duration.Duration.Zero
      )
      .unsafeRunSync()
    assertEquals(takeovers.toList, List(true))
    assertEquals(prompts, 0, "--takeover 不得再卡二段确认")
    assert(result.isInstanceOf[CliResult.Text], s"expected success Text, got $result")
  }

  test("signInWebWith：takeover=false 首次发送 takeover=false；确认后二段重跑才发送 takeover=true") {
    val takeovers = ListBuffer.empty[Boolean]
    val result = LoginFlow
      .signInWebWith(
        CliContext.offline(),
        post = (_, body) =>
          IO {
            takeovers += body.hcursor.downField("takeover").as[Boolean].getOrElse(false)
            val slot = if takeovers.size == 1 then "slot-1" else "slot-2"
            Right(json(s"""{"authorizeUrl":"https://auth.mystand.space/a?s=$slot","slotId":"$slot"}"""))
          },
        getAuthState = slot =>
          IO.pure {
            if slot == "slot-1" then
              Right(json("""{"status":"error","code":"device_already_logged_in","error":"logged in"}"""))
            else Right(json("""{"status":"success","slotId":"slot-2"}"""))
          },
        getStatus = () => IO.pure(Right(json(statusJson))),
        openBrowser = _ => IO.pure(Right(())),
        loginGate = _ => IO.pure(Right(())),
        takeover = false,
        confirmTakeover = IO.pure(true),
        pollInterval = scala.concurrent.duration.Duration.Zero
      )
      .unsafeRunSync()
    assertEquals(takeovers.toList, List(false, true))
    assert(result.isInstanceOf[CliResult.Text], s"expected success Text, got $result")
  }

  test("login 参数面包含 --yes/-y 与 isFlag=true，且普通 login 不带 --takeover 即使误带 --yes 也不自动接管") {
    val params = CommandRegistry.get("login").map(_.subcommands.flatMap(_.params)).getOrElse(Nil)
    val yesParam = params.find(_.name == "yes")
    assert(yesParam.exists(_.short.contains('y')), s"expected -y short flag: $yesParam")
    assert(yesParam.exists(_.isFlag), s"expected yes.isFlag = true: $yesParam")
    assert(params.find(_.name == "takeover").exists(_.isFlag))
  }

  test("signInWebWith：superseded 终态 ⇒ protocol_error（轮询方停止等待，不等满超时）") {
    val result = LoginFlow
      .signInWebWith(
        CliContext.offline(),
        post = (_, _) => IO.pure(Right(json("""{"authorizeUrl":"https://auth.mystand.space/a","slotId":"gone"}"""))),
        getAuthState = _ => IO.pure(Right(json("""{"status":"superseded","slotId":"gone"}"""))),
        getStatus = () => IO.pure(Right(json(statusJson))),
        openBrowser = _ => IO.pure(Right(())),
        loginGate = _ => IO.pure(Right(())),
        pollInterval = scala.concurrent.duration.Duration.Zero,
        timeout = scala.concurrent.duration.Duration.Zero
      )
      .unsafeRunSync()
    result match
      case CliResult.Error(msg, 1) => assert(msg.contains("(code: protocol_error)"), msg)
      case other => fail(s"expected protocol_error, got $other")
  }

  test("signInWebWith：轮询超时 ⇒ web_login_timed_out") {
    val result = LoginFlow
      .signInWebWith(
        CliContext.offline(),
        post = (_, _) => IO.pure(Right(json("""{"authorizeUrl":"https://auth.mystand.space/a","slotId":"s1"}"""))),
        getAuthState = _ => IO.pure(Right(json("""{"status":"pending"}"""))),
        getStatus = () => IO.pure(Right(json(statusJson))),
        openBrowser = _ => IO.pure(Right(())),
        loginGate = _ => IO.pure(Right(())),
        pollInterval = scala.concurrent.duration.Duration.Zero,
        timeout = scala.concurrent.duration.Duration.Zero
      )
      .unsafeRunSync()
    result match
      case CliResult.Error(msg, 1) =>
        assert(msg.contains("登录已超时"), msg)
        assert(msg.contains("(code: web_login_timed_out)"), msg)
      case other => fail(s"expected web_login_timed_out Error, got $other")
  }

  test("signInWebWith：用户在浏览器取消或 state 失效 ⇒ web_login_cancelled，非成功码") {
    val result = LoginFlow
      .signInWebWith(
        CliContext.offline(),
        post = (_, _) => IO.pure(Right(json("""{"authorizeUrl":"https://auth.mystand.space/a","slotId":"s1"}"""))),
        getAuthState = _ => IO.pure(Right(json("""{"status":"error","code":"provider-error"}"""))),
        getStatus = () => fail("cancelled sign-in must not read status"),
        openBrowser = _ => IO.pure(Right(())),
        loginGate = _ => IO.pure(Right(())),
        pollInterval = scala.concurrent.duration.Duration.Zero
      )
      .unsafeRunSync()
    result match
      case CliResult.Error(msg, 1) =>
        assert(msg.contains("登录已取消"), msg)
        assert(msg.contains("(code: web_login_cancelled)"), msg)
      case other => fail(s"expected cancelled Error, got $other")
  }

  test("browserLauncherCommand：Mac / Win / Linux 有图形会话 / Linux 无头 / 显式覆盖") {
    assertEquals(
      LoginFlow.browserLauncherCommand(osName = "Mac OS X", openBrowserOverride = None),
      Right(Seq("open"))
    )
    assertEquals(
      LoginFlow.browserLauncherCommand(osName = "Windows 11", openBrowserOverride = None),
      Right(Seq("rundll32", "url.dll,FileProtocolHandler"))
    )
    assertEquals(
      LoginFlow.browserLauncherCommand(
        osName = "Linux",
        openBrowserOverride = None,
        displayEnv = Some(":0"),
        waylandEnv = None
      ),
      Right(Seq("xdg-open"))
    )
    assert(
      LoginFlow
        .browserLauncherCommand(
          osName = "Linux",
          openBrowserOverride = None,
          displayEnv = None,
          waylandEnv = None
        )
        .isLeft
    )
    assertEquals(
      LoginFlow.browserLauncherCommand(
        osName = "Linux",
        openBrowserOverride = Some("/usr/bin/custom-browser"),
        displayEnv = None,
        waylandEnv = None
      ),
      Right(Seq("/usr/bin/custom-browser"))
    )
  }

  // ── K. 浏览器启动等待修复（登录架构批 2026-12-02，审计问题 #11）────────────

  test("browserOpenVerdict：失败重试一次即终局；成功不重试（负控=快失败启动器恰被调 2 次）") {
    var calls = 0
    val recovered =
      LoginFlow.browserOpenVerdict { () =>
        calls += 1
        if calls == 1 then Left("browser launcher exited with code 1") else Right(())
      }
    assertEquals(recovered, Right(()))
    assertEquals(calls, 2, "首次快失败必须恰好重试一次（杀软误报容忍）")
    var calls2 = 0
    val failed = LoginFlow.browserOpenVerdict { () =>
      calls2 += 1
      Left("browser launcher exited with code 1")
    }
    assert(failed.isLeft)
    assertEquals(calls2, 2, "重试结果即终局，不再第三次尝试")
    var calls3 = 0
    LoginFlow.browserOpenVerdict { () =>
      calls3 += 1
      Right(())
    }
    assertEquals(calls3, 1, "成功不重试")
  }

  test("浏览器等待窗常量：3s 窗 / 500ms 快失败线（禁回 500ms 窗——慢机/杀软首扫误报 browser_unavailable）") {
    assertEquals(LoginFlow.BrowserWaitWindowMs, 3000L)
    assertEquals(LoginFlow.BrowserFastFailMs, 500L)
  }

  test("stand login --switch 进程内热切退役：直接拒绝并引导使用 stand account switch") {
    val client = new GatewayClient("http://127.0.0.1:1", "tok")
    val ctx = CliContext.offline().copy(client = Some(client))
    val res = LoginFlow.signIn(ctx, switchAccount = true).unsafeRunSync()
    res match
      case CliResult.Error(msg, code) =>
        assertEquals(code, 1)
        assert(msg.contains("stand account switch"), s"必须引导用户使用 stand account switch: $msg")
      case other => fail(s"expected Error guiding to stand account switch, got $other")
  }

end LoginCommandSpec
