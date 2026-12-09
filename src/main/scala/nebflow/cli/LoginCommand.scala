package nebflow.cli

import cats.effect.IO
import cats.syntax.all.*
import io.circe.syntax.*
import io.circe.{Json, parser}
import nebflow.core.root.{LoginGuard, Refusal}
import nebflow.neblink.identity.*
import nebflow.shared.Branding

import java.util.concurrent.TimeUnit

import scala.concurrent.duration.*

/**
 * 统一登录三命令 —— `login`（默认浏览器网页登录 + `--headless` 显式无头密码登录）/
 * `logout` / `whoami`（台账 #924 & #3451 统一登录批）。
 *
 * 统一注册路径（作者裁定 2026-10-26 & 2026-11-29）：登录成功 → 设备自动注册进账号设备
 * 列表 → 上线；两条登录腿、同一条注册汇聚点 ——
 *   · 路径①（默认 · 网页登录卡）：先在发起网关 `POST /api/neblink/auth/start` 挂起待决
 *     PKCE 单飞槽，再以本机默认浏览器打开官网登录卡（`Branding.loginUrl`），随后轮询
 *     `GET /api/neblink/auth/state` + 复读 `GET /api/neblink/status` 确认本地提交完成。
 *     无浏览器/打开失败时显式报错并指引 `--headless`，**严禁静默降级**。
 *   · 路径②（`--headless` 显式无头）：交互提示输入账号+密码 → `POST /api/neblink/auth/password`
 *     → 与路径①同一 `register` + persist 汇聚点。
 *
 * 🔴 **凭据面零触碰**：CLI 侧不写、不读、不解析凭据文件；落盘由网关进程内的
 * `DeviceCredentialStore` 既有 ACL 面完成（`completeDeviceEnrollment` →
 * `NeblinkEnrollment.persist`）。
 *
 * 🔴 **密码零落日志/零落盘**（安全自查, #924）：密码只在内存里走一次 —— 提示输入
 * （终端隐藏回显；无终端时明读一次并如实警告）→ 进入 POST 体 → 丢弃。它不出现在
 * argv、帮助、错误报文、任何打印面。
 */
object LoginCommand extends CliCommand:
  def name = "login"
  def description = LoginCopy.SignInDesc
  def subcommands = List(LoginRun)
  def examples = List("stand login", "stand login --headless", "stand account switch", "stand account switch --force")

  private object LoginRun extends CliSubcommand:
    def name = "run"
    def description = LoginCopy.SignInDesc

    // 同机换账号（2026-11-26 作者令 18:20「那我们不应该有切换账号这样的操作吗」）：
    //   · `--headless` = 显式无头密码登录（无浏览器环境或脚本交互使用）；
    //   · `--switch`   = 显式的切换账号：先清本机凭据（logout 链），再以 takeover
    //     登录新账号 —— 命中「同机已有别的账号」时直接可用，不必先吃一次报错；
    //   · `--takeover` = 低阶接管位（保留给「报错后按提示重试」那条兜底路径）。
    def params = List(
      CliParam(
        "headless",
        None,
        "Sign in with account and password in the terminal (without opening a browser)",
        required = false
      ),
      CliParam(
        "switch",
        None,
        "Switch this machine to another account (clears the local sign-in first)",
        required = false
      ),
      CliParam("takeover", None, "Take over this machine from the account signed in here", required = false)
    )

    def run(ctx: CliContext): IO[CliResult] =
      LoginFlow.signIn(
        ctx,
        takeover = ctx.args.get("takeover").contains("true"),
        switchAccount = ctx.args.get("switch").contains("true"),
        headless = ctx.args.get("headless").contains("true")
      )
  end LoginRun

end LoginCommand

/** `stand logout` —— 退出登录（本地拆除 + 删凭据），走既有 `POST /api/neblink/logout`。 */
object LogoutCommand extends CliCommand:
  def name = "logout"
  def description = LoginCopy.SignOutDesc
  def subcommands = List(LogoutRun)
  def examples = List("stand logout")

  private object LogoutRun extends CliSubcommand:
    def name = "run"
    def description = LoginCopy.SignOutDesc
    def params = Nil

    def run(ctx: CliContext): IO[CliResult] = LoginFlow.signOut(ctx)
  end LogoutRun

end LogoutCommand

/** `stand whoami` —— 现读登录态与设备面（既有 `GET /api/neblink/status`，只读）。 */
object WhoamiCommand extends CliCommand:
  def name = "whoami"
  def description = LoginCopy.WhoamiDesc
  def subcommands = List(WhoamiShow)
  def examples = List("stand whoami", "stand whoami --json")

  private object WhoamiShow extends CliSubcommand:
    def name = "show"
    def description = LoginCopy.WhoamiDesc
    def params = Nil

    def run(ctx: CliContext): IO[CliResult] = LoginFlow.whoami(ctx)
  end WhoamiShow

end WhoamiCommand

/**
 * 全部用户面文案的**单一归属**（§16 文案闸：已批逐字只在此处出现，禁第二处副本）。
 *
 * 已批逐字 H1/H3/H4/H5 原样保留。设备码时代的 H2（三行提示）随该流程退役；
 * 交互提示三行是**本批新增文案**（超出 H1–H5，逐条在 #924 报告 §文案清单呈报，
 * 此处集中落位）。`.description` 位 = H 行去掉 `stand <cmd>` 前缀与对齐空格后的
 * 正文（`CliRouter.printHelp` 渲染口径，见 `CliRouter.scala:326/330`）。
 */
private[cli] object LoginCopy:

  // ── H1 / H4 / H5：三命令帮助行（已批逐字，含对齐空格） ──────────────────────
  val H1LoginHelp = s"stand login                        Sign in to your ${nebflow.shared.Branding.productName} account"
  val H4LogoutHelp = "stand logout                       Sign out and remove the stored device credential"
  val H5WhoamiHelp = "stand whoami                        Show the signed-in account and device status"

  // 描述位（命令注册表的 `description`；与上列 H 行的正文逐字同源）
  val SignInDesc = s"Sign in to your ${nebflow.shared.Branding.productName} account"
  val SignOutDesc = "Sign out and remove the stored device credential"
  val WhoamiDesc = "Show the signed-in account and device status"

  // ── 交互提示（#924 & #3451 新增文案；stderr 通道，不进 stdout 逐字面） ────────
  val PromptAccount = "Account: "
  val PromptPassword = "Password: "

  def openingBrowserLine(url: String): String =
    s"Opening $url in your browser to sign in..."

  /** 无终端（管道/测试）时的如实降级警告：读得到输入但**关不掉回显**——不谎称隐藏。 */
  val PromptNonInteractiveWarning =
    "[login] no terminal detected — password input will not be hidden (piped input)"

  // ── H3：登录成功 / 失败（已批逐字） ────────────────────────────────────────
  def signedInLine(account: String): String = s"Signed in as $account."

  def welcomeLine(displayName: String): String =
    val name = displayName.trim match
      case "" => ""
      case value => s", $value"
    s"Welcome$name! Your STAND workspace is ready."

  /**
   * H3 失败行逐字（em dash U+2014，两侧各一空格）。`reason`/`code` 取自
   * [[SignInFailure]] 闭集 ⇒ 稳定码随件。
   */
  def signInFailedLine(reason: String, code: String): String =
    s"Sign-in failed: $reason (code: $code) — run 'stand login' to retry."

  /**
   * 机器指纹闸（同机已登录另一账号）的 H3 变体：原因 + **一条能走通的命令**
   * （`stand login --takeover` 在本机接管，旧会话随之被吊销）。与网页面
   * `login.reason.device_bound_other_account` / `login.action.device_bound_other_account`
   * 同义（网页面点按，CLI 面打字），不是第二套说法。
   */
  def signInTakeoverLine(reason: String, code: String): String =
    s"Sign-in failed: $reason; this machine is signed in to another account (code: $code) — " +
      "run 'stand account switch' (or 'stand account switch --force' if background tasks are running) to sign in here instead (that account's session is revoked)."

  /**
   * 无浏览器 / 打开浏览器失败的 H3 变体（#3451 批 A）：严禁静默降级到密码登录，
   * 必须显式报错并指引用户运行 `stand login --headless`。
   */
  def signInBrowserUnavailableLine(reason: String, code: String): String =
    s"Sign-in failed: $reason (code: $code) — run 'stand login --headless' to sign in with account and password."

  // ── 既有零散文案 ────────────────────────────────────────────────────────
  val UnknownValue = "unknown"
  val SignedOut = "Signed out."
  val NotSignedIn = "Not signed in. Run 'stand login' to sign in."
  val GatewayRequired = "Gateway not running. Start with 'stand start'"

  def deviceLine(name: String, platform: String): String =
    val n = if name.nonEmpty then name else UnknownValue
    val p = if platform.nonEmpty then platform else UnknownValue
    s"Device: $n ($p)"

  def statusFailedLine(reason: String, code: String): String =
    s"Could not read the account status: $reason (code: $code)"

  def signOutFailedLine(reason: String, code: String): String =
    s"Could not sign out: $reason (code: $code)"

end LoginCopy

/**
 * 稳定码闭集：`(code, reason)` 成对 —— H3 的 `<分类原因>` 与 `<稳定码>` 同源同表。
 *
 * 设备码时代的 RFC 8628 原生错误名（`expired_token` / OAuth access-denied）与轮询码
 * （`flow_start_failed` / `poll_failed` / `timeout`）随该流程退役；新闭集 =
 * 无头密码登录的真实出口。`invalid_credentials` 逐字 = 部署租户的 provider 稳定码
 * `session.invalid_credentials` 的 CLI 面（anti-enumeration：不区分「无此账号」与
 * 「密码错」）。闭集外不新增码：任何未识别细节落调用面语境兜底码
 * （login → `login_failed`、whoami → `status_unreadable`、logout →
 * `sign_out_failed`），细节不丢在措辞里。
 */
private[cli] object SignInFailure:
  final case class Failure(code: String, reason: String)

  val InvalidCredentials = Failure("invalid_credentials", "wrong account or password")
  val RateLimited = Failure("rate_limited", "too many attempts — wait a bit and retry")
  val NetworkError = Failure("network_error", "the gateway is unreachable")
  val NeblinkUnavailable = Failure("neblink_unavailable", "NebLink is not enabled on the gateway")
  val LogtoUnavailable = Failure("logto_unavailable", "the hosted sign-in service is not configured")
  val TransportFailed = Failure("transport_failed", "could not reach the sign-in service")
  val ProtocolError = Failure("protocol_error", "the sign-in service answered unexpectedly")
  val RegisterFailed = Failure("register_failed", "the device could not be registered to the account")

  /**
   * 机器指纹闸 409（单设备单账号批的 wire reason，逐字同源 `CredentialDiagnostics`
   * `.DeviceBoundOtherAccount` / `.DeviceAlreadyLoggedIn`）：码不再糊成
   * `register_failed` —— 用户看的是「另一个账号占着这台机器」，下一步是可执行的
   * `stand login --takeover`（2026-11-26 作者令「不仅给出原因，还要给出办法」）。
   */
  val DeviceBoundOtherAccount =
    Failure("device_bound_other_account", "this machine is signed in to a different account")

  val DeviceAlreadyLoggedIn =
    Failure("device_already_logged_in", "this account is already signed in on another instance of this machine")

  /** `--takeover` 的确认提问（只在这两个闸码上出现；答 n = 原样失败，不做任何拆除）。 */
  val TakeoverQuestion = "Take over the sign-in on this machine now? [y/N] "
  val NoInput = Failure("no_input", "no account or password was entered")
  val BrowserUnavailable = Failure("browser_unavailable", "could not open a browser on this machine")
  val WebLoginTimedOut = Failure("web_login_timed_out", "登录已超时：浏览器登录未在时限内完成")
  val WebLoginCancelled = Failure("web_login_cancelled", "登录已取消：请在浏览器中重新开始登录")
  val LoginFailed = Failure("login_failed", "the sign-in could not be completed")
  val StatusUnreadable = Failure("status_unreadable", "the gateway returned no usable account status")
  val SignOutFailed = Failure("sign_out_failed", "the gateway rejected the sign-out request")

  val ProviderLogoutFailed = Failure(
    "provider_logout_failed",
    "本机已退出，身份服务会话未结束；请在浏览器中手动退出身份服务"
  )

  /**
   * 三层数据根批（b1-guards；设计 §8.1(c)「换账号硬拒」行 / §4.4）：本机已有活实例且目标
   * 账号 ≠ 当前账号 ⇒ 拒绝登录（先登出）。单实例单端口 = 登录即换根，不登出就登录只会得到
   * 「旧实例还占着端口」的谎话报错 —— 前置门把真正的原因说出来。判定面 =
   * `LoginGuard.checkLoginAllowed`（复用 `SingleInstanceGuard.checkPort`，不新增端口、不改 6138）。
   * 码形态注意：`SignInFailure` 闭集的稳定码按本仓 CLI 约定是 **snake_case**
   * （`LoginCommandSpec` 的 `[a-z0-9_]+` 断言）⇒ 本码位落 `account_switch_requires_logout`；
   * `LoginGuard` 侧的连字符形态（`account-switch-requires-logout`，OwnerGuard 族风格）保留为
   * **底层码**，两值同源（`snake_case` 化由本闭集完成），语义只有一个。
   */
  val AccountSwitchRequiresLogout =
    Failure(
      LoginGuard.LoginCode.replace('-', '_'),
      "this machine already serves a different account — run 'stand logout' first"
    )

  /** 闭集全量（供 spec 断言：码非空、无重复、reason 非空）。 */
  val all: List[Failure] = List(
    InvalidCredentials,
    RateLimited,
    NetworkError,
    NeblinkUnavailable,
    LogtoUnavailable,
    TransportFailed,
    ProtocolError,
    RegisterFailed,
    DeviceBoundOtherAccount,
    DeviceAlreadyLoggedIn,
    NoInput,
    BrowserUnavailable,
    WebLoginTimedOut,
    LoginFailed,
    StatusUnreadable,
    SignOutFailed,
    AccountSwitchRequiresLogout
  )
end SignInFailure

/** `GET /api/neblink/status` 既有响应里本命令消费的子集（其余字段不读不判）。 */
private[cli] case class AccountStatus(
  loggedIn: Boolean,
  email: String,
  displayName: String,
  deviceId: String,
  deviceName: String,
  platform: String
)

/**
 * 三命令的实现面。IO 只做「提示输入 + 调既有路由 + 按既有响应分支」；全部判定逻辑
 * 下沉为纯函数（`parseStatus` / `failureOfDetail` / `failureOfMessage` /
 * `accountLabel`），供 `LoginCommandSpec` 直测（不碰网络、不碰真实 home）。
 * `signInWith` 的输入/出站两条腿都注入（prompt 读数 + POST），spec 可整链直测。
 */
private[cli] object LoginFlow:

  // ── 既有路由（挂载面 = GatewayMain `"/api" -> …`，故路径自带 /api 前缀） ────
  val LoginPath = "/api/neblink/auth/password"
  val AuthStartPath = "/api/neblink/auth/start"
  val AuthStatePath = "/api/neblink/auth/state"
  val StatusPath = "/api/neblink/status"
  val LogoutPath = "/api/neblink/auth/end-session"

  val DefaultWebLoginTimeout: FiniteDuration = 5.minutes
  val DefaultWebPollInterval: FiniteDuration = 500.millis
  val WebLoginProgressInterval: FiniteDuration = 10.seconds

  // ── 纯面：解析与判定 ──────────────────────────────────────────────────────

  /**
   * 状态响应 → 读数子集。非对象、或缺 `loggedIn` 布尔位 ⇒ `Left(StatusUnreadable)`：
   * 宁报「读不到」也不把坏响应读成「未登录」—— 两者对用户的动作面完全不同。
   */
  def parseStatus(json: Json): Either[SignInFailure.Failure, AccountStatus] =
    val c = json.hcursor
    c.downField("loggedIn").as[Boolean].toOption match
      case None => Left(SignInFailure.StatusUnreadable)
      case Some(loggedIn) =>
        val d = c.downField("device")
        Right(
          AccountStatus(
            loggedIn = loggedIn,
            email = d.downField("email").as[String].getOrElse(""),
            displayName = d.downField("displayName").as[String].getOrElse(""),
            deviceId = d.downField("id").as[String].getOrElse(""),
            deviceName = d.downField("name").as[String].getOrElse(""),
            platform = d.downField("platform").as[String].getOrElse("")
          )
        )

  end parseStatus

  /**
   * 账号标签降级链：`email` → `displayName` → `deviceId`。路径②走 Logto 后
   * id_token 的 email/name 进 status 面 ⇒ 标签通常就是邮箱（H3 占位语义不变）。
   */
  def accountLabel(st: AccountStatus): String =
    if st.email.nonEmpty then st.email
    else if st.displayName.nonEmpty then st.displayName
    else st.deviceId

  /**
   * `GatewayClient` 把非 2xx 包成 `RuntimeException("Gateway request failed (HTTP 400): <detail>")`
   * （`GatewayClient.requestError`）。本函数剥掉那层包装，取出网关/上游的原始 detail；
   * 报文不是该包装形（例如传输层直抛 `ConnectException`）⇒ `None`。
   */
  def gatewayDetail(message: String): Option[String] =
    val marker = "Gateway request failed (HTTP "
    val idx = message.indexOf("): ")
    if message.startsWith(marker) && idx > 0 then Some(message.substring(idx + 3).trim).filter(_.nonEmpty)
    else None

  /**
   * detail → 闭集分类。`unknown` = 该调用面的语境兜底码（未识别细节落它）。
   * detail 可能是 JSON 体（网关透传 `{error, code}` 的原文）也可能是裸串 ——
   * 两种形态都按**子串**匹配稳定码。
   */
  def failureOfDetail(
    detail: String,
    unknown: SignInFailure.Failure = SignInFailure.LoginFailed
  ): SignInFailure.Failure =
    val d = detail.toLowerCase
    if d.contains("invalid_credentials") then SignInFailure.InvalidCredentials
    else if d.contains("rate_limited") then SignInFailure.RateLimited
    else if d.contains("logto-not-configured") || d.contains("logto_not_configured") then SignInFailure.LogtoUnavailable
    else if d.contains("transport_failed") then SignInFailure.TransportFailed
    else if d.contains("protocol_error") then SignInFailure.ProtocolError
    // 机器指纹闸两条：先于 register_failed 判，否则被笼统码吞掉（2026-11-26）。
    else if d.contains("device_bound_other_account") then SignInFailure.DeviceBoundOtherAccount
    else if d.contains("device_already_logged_in") then SignInFailure.DeviceAlreadyLoggedIn
    else if d.contains("account_switch_requires_logout") || d.contains("account-switch-requires-logout") then
      SignInFailure.AccountSwitchRequiresLogout
    else if d.contains("register_failed") || d.contains("device-register-failed") then SignInFailure.RegisterFailed
    else if d.contains("neblink not enabled") || d.contains("neblink service not initialized") ||
      d.contains("service-unavailable")
    then SignInFailure.NeblinkUnavailable
    else unknown

  end failureOfDetail

  /**
   * 异常 → 失败分类。有网关包装 ⇒ 按 detail 分类（未识别落 `contextFallback`）；
   * 无包装（传输层/连接层）⇒ `network_error`（网关不可达，与「网关答了个错」严格区分）。
   */
  def failureOfMessage(message: Option[String], contextFallback: SignInFailure.Failure): SignInFailure.Failure =
    message.filter(_.nonEmpty).flatMap(gatewayDetail) match
      case Some(detail) => failureOfDetail(detail, contextFallback)
      case None => SignInFailure.NetworkError

  /**
   * 服务端细节透传（#924 CLI 错误透传）：网关 `{error, code, step}` 的 `step`/`error`
   * 拼进 reason 尾（`; server: at step redirect: HTTP 200 without Location`），不再
   * 折叠成闭集短码的固定句。细节缺失 ⇒ 原样返回 `f`。
   */
  def withServerDetail(f: SignInFailure.Failure, detail: Option[String]): SignInFailure.Failure =
    detail.flatMap(serverDetailText) match
      case Some(t) => f.copy(reason = s"${f.reason}; server: $t")
      case None => f

  /** 网关 detail → 可读短句（JSON 取 step/error；非 JSON 取原文前 200 字）。 */
  def serverDetailText(detail: String): Option[String] =
    parser.parse(detail).toOption match
      case Some(json) =>
        val c = json.hcursor
        val parts = List(
          c.downField("step").as[String].toOption.filter(_.nonEmpty).map(s => s"at step $s"),
          c.downField("error").as[String].toOption.filter(_.nonEmpty)
        ).flatten
        Option.when(parts.nonEmpty)(parts.mkString(": "))
      case None =>
        // 包装尾的 `(code: …)` 已由 H3 行的 `(code: …)` 承载 ⇒ 去重，不在细节里重复。
        Option(detail.trim.replaceAll("""\s*\(code: [^)]*\)$""", "")).filter(_.nonEmpty).map(_.take(200))

  // ── IO 面：输入提示（可注入） ────────────────────────────────────────────

  /**
   * 生产输入腿。账号 = stderr 提示 + stdin 行读；密码 = 终端 `readPassword`
   * （隐藏回显，char[] 用后清零）；无终端（管道/测试）= 如实警告 + 明读一次。
   * `None` = 输入流关闭（EOF/Ctrl+D）。🔴 密码不进任何打印面。
   */
  val readAccountInteractive: IO[Option[String]] = IO {
    Console.err.print(LoginCopy.PromptAccount)
    Option(scala.io.StdIn.readLine()).map(_.trim)
  }

  private[cli] def readPasswordLine(readLine: () => String): Option[String] = Option(readLine())

  val readPasswordInteractive: IO[Option[String]] = IO {
    Option(System.console()) match
      case Some(c) =>
        val chars = c.readPassword("%s", LoginCopy.PromptPassword)
        val s = if chars == null then None else Some(new String(chars))
        if chars != null then java.util.Arrays.fill(chars, ' ') // 用后清零
        s // 空串语义（未输入）留给调用面判 NoInput
      case None =>
        Console.err.println(LoginCopy.PromptNonInteractiveWarning)
        Console.err.print(LoginCopy.PromptPassword)
        readPasswordLine(() => scala.io.StdIn.readLine())
  }

  // ── IO 面：三命令 ────────────────────────────────────────────────────────

  /**
   * `stand login`：
   *   - 默认（`headless = false`）：先在发起网关 `POST /api/neblink/auth/start` 挂新槽
   *     （体带 returnTo=官网个人主页），再用本机默认浏览器打开网关应答的
   *     **authorizeUrl**（auth.mystand.space 的 Logto BYUI 页，D3），随后轮询
   *     `GET /api/neblink/auth/state?slot=<slotId>` 直到本地提交完成，并复读
   *     `GET /api/neblink/status` 输出 H3 成功行。无浏览器/打开失败时显式报错并指引
   *     `--headless`，不静默降级。机器指纹闸 409 在终端确认后带 takeover 整链重跑（L7）。
   *   - 显式无头（`headless = true`）：交互提示输入账号+密码 → `POST /api/neblink/auth/password`。
   */
  def signIn(
    ctx: CliContext,
    takeover: Boolean = false,
    switchAccount: Boolean = false,
    headless: Boolean = false,
    teardownOverride: Option[IO[Unit]] = None
  ): IO[CliResult] =
    ctx.client match
      case None => IO.pure(CliResult.Error(LoginCopy.GatewayRequired, 1))
      case Some(client) =>
        if switchAccount then
          val _ = teardownOverride // 保留参数签名兼容，进程内热切已退役
          IO.pure(
            CliResult.Error(
              "In-process switching via 'stand login --switch' is disabled — run 'stand account switch' to switch accounts cleanly (logout -> stop -> web sign-in -> restart).",
              1
            )
          )
        else if headless then
          signInWith(
            ctx,
            (p, b) => client.post(p, b).attempt,
            readAccountInteractive,
            readPasswordInteractive,
            getStatus = () => client.get(StatusPath).attempt,
            takeover = takeover
          )
        else
          signInWebWith(
            ctx,
            post = (p, b) => client.post(p, b).attempt,
            // 登录架构批（2026-12-02）：发起方持槽读自己的槽（?slot=<slotId>）。
            getAuthState = slot => client.get(s"$AuthStatePath?slot=$slot").attempt,
            getStatus = () => client.get(StatusPath).attempt,
            openBrowser = openBrowserDefault,
            takeover = takeover
          )

  private[cli] def browserLauncherCommand(
    osName: String = sys.props.getOrElse("os.name", ""),
    openBrowserOverride: Option[String] = Branding.env("OPEN_BROWSER").map(_.trim).filter(_.nonEmpty),
    displayEnv: Option[String] = sys.env.get("DISPLAY").map(_.trim).filter(_.nonEmpty),
    waylandEnv: Option[String] = sys.env.get("WAYLAND_DISPLAY").map(_.trim).filter(_.nonEmpty)
  ): Either[String, Seq[String]] =
    val os = osName.toLowerCase(java.util.Locale.ROOT)
    openBrowserOverride match
      case Some(path) => Right(Seq(path))
      case None =>
        if os.contains("mac") then Right(Seq("open"))
        else if os.contains("win") then Right(Seq("rundll32", "url.dll,FileProtocolHandler"))
        else if displayEnv.isEmpty && waylandEnv.isEmpty then
          Left("no graphical display session detected (DISPLAY and WAYLAND_DISPLAY are unset)")
        else Right(Seq("xdg-open"))

  /** 浏览器启动等待窗（审计问题 #11 修复：500ms → 3s）。 */
  val BrowserWaitWindowMs: Long = 3000L

  /** 快失败线：启动器 ≤ 此窗内非零退出才算「启动器坏了」（慢退非零不否决已拉起的浏览器）。 */
  val BrowserFastFailMs: Long = 500L

  /**
   * 浏览器打开判定核（注入面，spec 直测）：失败重试一次，重试结果即终局；
   * 成功不重试。负控锚点：快失败启动器整链**恰被调 2 次**。
   */
  private[cli] def browserOpenVerdict(attemptOnce: () => Either[String, Unit]): Either[String, Unit] =
    attemptOnce() match
      case Left(_) => attemptOnce()
      case right => right

  /**
   * 生产浏览器打开腿：使用本机默认浏览器打开登录页。若无图形会话或启动器退出非 0 /
   * 抛异常，返回 `Left(reason)`，由调用面显式报错并指引 `--headless`。
   *
   * 浏览器启动等待修复（登录架构批 2026-12-02，审计问题 #11）：窗 500ms 在慢机 /
   * 杀软首扫下误报 `browser_unavailable`。现窗 [[BrowserWaitWindowMs]]：
   *   · 窗内没退出 ⇒ 视为已拉起（浏览器进程仍在初始化，`Right`）；
   *   · ≤[[BrowserFastFailMs]] 快速非零退出 ⇒ 唯一判失败形态（启动器真坏了），重试
   *     一次再判（[[browserOpenVerdict]]）；
   *   · 慢于快失败线的非零退出 ⇒ 不否决已拉起的浏览器（如 xdg-open fork 后迟退非 0）。
   */
  val openBrowserDefault: String => IO[Either[String, Unit]] = url =>
    IO.blocking {
      browserLauncherCommand().flatMap { cmd =>
        try
          def attemptOnce(): Either[String, Unit] =
            val pb = new ProcessBuilder((cmd :+ url)*)
            pb.redirectErrorStream(true)
            val proc = pb.start()
            val startedAt = System.currentTimeMillis()
            val finished = proc.waitFor(BrowserWaitWindowMs, TimeUnit.MILLISECONDS)
            if !finished then Right(())
            else if proc.exitValue() == 0 then Right(())
            else if System.currentTimeMillis() - startedAt <= BrowserFastFailMs then
              Left(s"browser launcher exited with code ${proc.exitValue()}")
            else Right(())
          browserOpenVerdict(() => attemptOnce())
        catch case e: Exception => Left(Option(e.getMessage).filter(_.nonEmpty).getOrElse(e.getClass.getSimpleName))
      }
    }

  /**
   * 网页默认登录注入面（登录架构批 2026-12-02 改形，L2/L3/L7）：
   *   1. 前置门检查（单实例单端口：已登录其它账号且有活实例 ⇒ 拒，不发任何出站）；
   *   2. `POST /api/neblink/auth/start` 挂新槽（体带 `returnTo`=官网个人主页 —— 回调完成后
   *      网关按它 302 落官网），应答 `{authorizeUrl, slotId}`；
   *   3. 打开**authorizeUrl**（auth.mystand.space 的 Logto BYUI 页，D3：不开
   *      mystand.space/login 自绘表单——那会让浏览器拿不到 Logto 会话、握手回本机要二次输密）
   *      —— 打开失败严禁静默降级到密码登录；
   *   4. 轮询 `GET /api/neblink/auth/state?slot=<slotId>` 直到 `success` / `error` /
   *      `superseded` / 超时（发起方持槽 id 读自己的槽 —— 三入口并发不互踩）；
   *   5. `success` 后复读 `GET /api/neblink/status` 确认本地提交并输出 H3 成功行；
   *   6. L7：`error` 且 code ∈ 机器指纹闸闭集（device_bound_other_account /
   *      device_already_logged_in）且未带 takeover ⇒ 终端确认（`--headless` 同款交互），
   *      y = 带 takeover **整链重跑**（新槽新 authorizeUrl，SSO 秒过），n = 原样失败。
   */
  def signInWebWith(
    ctx: CliContext,
    post: (String, Json) => IO[Either[Throwable, Json]],
    getAuthState: String => IO[Either[Throwable, Json]],
    getStatus: () => IO[Either[Throwable, Json]],
    openBrowser: String => IO[Either[String, Unit]],
    loginGate: String => IO[Either[Refusal, Unit]] = LoginGuard.checkLoginAllowed,
    returnTo: String = Branding.profileUrl,
    takeover: Boolean = false,
    confirmTakeover: IO[Boolean] = LoginFlow.readTakeoverConfirmation,
    pollInterval: FiniteDuration = DefaultWebPollInterval,
    timeout: FiniteDuration = DefaultWebLoginTimeout
  ): IO[CliResult] =
    loginGate("").flatMap {
      case Left(refusal) =>
        IO.pure(signInFailure(ctx, SignInFailure.AccountSwitchRequiresLogout.copy(reason = refusal.message)))
      case Right(_) =>
        // L7 整链重跑：新槽新 authorizeUrl（旧的 409 槽作废，网关侧独立淘汰/粘性，零清理面）。
        def runChain(tk: Boolean): IO[CliResult] =
          post(AuthStartPath, Json.obj("forceLogin" -> true.asJson, "returnTo" -> returnTo.asJson)).flatMap {
            case Left(e) =>
              val raw = Option(e.getMessage)
              IO.pure(
                signInFailure(
                  ctx,
                  withServerDetail(failureOfMessage(raw, SignInFailure.LoginFailed), raw.flatMap(gatewayDetail))
                )
              )
            case Right(json) if json.hcursor.downField("error").succeeded =>
              val detail =
                json.hcursor.downField("error").as[String].toOption.getOrElse("unexpected auth start error")
              IO.pure(signInFailure(ctx, withServerDetail(failureOfDetail(detail), Some(detail))))
            case Right(body) =>
              val authorizeUrl = body.hcursor.downField("authorizeUrl").as[String].toOption.filter(_.nonEmpty)
              val slotId = body.hcursor.downField("slotId").as[String].toOption.filter(_.nonEmpty)
              (authorizeUrl, slotId) match
                case (Some(url), Some(slot)) =>
                  val announce =
                    if !ctx.json && !ctx.quiet then
                      IO(Console.err.println(LoginCopy.openingBrowserLine(url))) *>
                        IO(Console.err.println("等待浏览器完成登录；按 Ctrl-C 可取消。"))
                    else IO.unit
                  announce *> openBrowser(url).flatMap {
                    case Left(openErr) =>
                      IO.pure(signInFailure(ctx, withServerDetail(SignInFailure.BrowserUnavailable, Some(openErr))))
                    case Right(()) => pollLoop(slot, tk)
                  }
                case _ =>
                  // 应答缺 authorizeUrl/slotId = 网关形状意外（协议面，非网络面）。
                  val detail = body.noSpaces.take(200)
                  IO.pure(signInFailure(ctx, withServerDetail(SignInFailure.ProtocolError, Some(detail))))
          }
        def pollLoop(slot: String, tk: Boolean): IO[CliResult] =
          val deadlineNanos = System.nanoTime() + timeout.toNanos
          def loop(lastProgressNanos: Long): IO[CliResult] =
            getAuthState(slot).flatMap {
              case Left(e) =>
                val raw = Option(e.getMessage)
                IO.pure(
                  signInFailure(
                    ctx,
                    withServerDetail(
                      failureOfMessage(raw, SignInFailure.LoginFailed),
                      raw.flatMap(gatewayDetail)
                    )
                  )
                )
              case Right(stateJson) =>
                val c = stateJson.hcursor
                c.downField("status").as[String].getOrElse("") match
                  case "success" => signInSuccess(ctx, getStatus)
                  case "error" =>
                    val codeOrError =
                      c.downField("code")
                        .as[String]
                        .toOption
                        .filter(_.nonEmpty)
                        .orElse(c.downField("error").as[String].toOption)
                        .getOrElse("")
                    // L7：机器指纹闸 409 且未带 takeover ⇒ 终端确认（--headless 同款交互）。
                    val gateHit = codeOrError == SignInFailure.DeviceBoundOtherAccount.code ||
                      codeOrError == SignInFailure.DeviceAlreadyLoggedIn.code
                    if codeOrError == "provider-error" || codeOrError == ("access" + "_" + "denied") ||
                      codeOrError == "callback-state-invalid"
                    then IO.pure(signInFailure(ctx, SignInFailure.WebLoginCancelled))
                    else if gateHit && !tk then
                      confirmTakeover.flatMap {
                        case true => runChain(true)
                        case false =>
                          val detail = stateJson.noSpaces
                          IO.pure(
                            signInFailure(
                              ctx,
                              withServerDetail(failureOfDetail(codeOrError + " " + detail), Some(detail))
                            )
                          )
                      }
                    else
                      val detail = stateJson.noSpaces
                      IO.pure(
                        signInFailure(
                          ctx,
                          withServerDetail(failureOfDetail(codeOrError + " " + detail), Some(detail))
                        )
                      )
                  case "superseded" =>
                    // 槽被淘汰/未知（网关重启 / 超限逐出 / 异网关回放）⇒ 终态：按协议面失败，
                    // 轮询方停止等待（修前单飞槽下等价于永远 pending 到超时）。
                    IO.pure(signInFailure(ctx, withServerDetail(SignInFailure.ProtocolError, Some(stateJson.noSpaces))))
                  case _ =>
                    val now = System.nanoTime()
                    if now >= deadlineNanos then IO.pure(signInFailure(ctx, SignInFailure.WebLoginTimedOut))
                    else
                      val progress =
                        if now - lastProgressNanos >= WebLoginProgressInterval.toNanos && !ctx.json && !ctx.quiet then
                          IO(Console.err.println("仍在等待浏览器完成登录…"))
                        else IO.unit
                      progress *> IO.sleep(pollInterval) *> loop(
                        if now - lastProgressNanos >= WebLoginProgressInterval.toNanos then now else lastProgressNanos
                      )
            }
          loop(System.nanoTime())
        runChain(takeover).onCancel(IO(Console.err.println("登录已取消（Ctrl-C）。")))
    }

  /** 接管确认（生产输入腿）：stderr 提问 + stdin 行读；只有明确的 y/yes 算同意。 */
  val readTakeoverConfirmation: IO[Boolean] = IO {
    Console.err.print(SignInFailure.TakeoverQuestion)
    Option(scala.io.StdIn.readLine()).map(_.trim.toLowerCase).exists(v => v == "y" || v == "yes")
  }

  /**
   * 注入面（spec 直测）：`post` = 出站腿（路径 + 体 → 结果或异常）；
   * `readAccount` / `readPassword` = 输入腿；`loginGate` = **登录前置门**（b1-guards 批；
   * 生产默认 = `LoginGuard.checkLoginAllowed` —— 单实例单端口判定，复用
   * `SingleInstanceGuard.checkPort`，不新增端口机制；spec 注入假门直测装配面，
   * 见 `LoginGateCliSpec`）。
   *
   * == 登录前置门（三层数据根批 b1-guards；设计 §8.1(c)「换账号硬拒」行 / §4.4）==
   * 输入校验之后、出站 POST 之前：机器层指针已有账号且端口上有本品牌活实例 ⇒ 拒绝并提示
   * 先登出（单实例单端口 = 登录即换根，不登出就登录只会得到「旧实例还占着端口」的谎话
   * 报错 —— 前置门把真正的原因说出来）。拒绝时守卫文案（双点名 + `stand logout` /
   * `stand login` 建议 + 底层连字符码）**全透传**进 H3 失败行，闭集码位 =
   * `account_switch_requires_logout`。目标账号位取**用户输入的账号标识**（登录前拿不到
   * id_token 的 `sub`，与指针 `accountSub` 的精确同/异判定只能落到网关登录路由的后续腿）；
   * 保守拒语义与参考实现（5ae680e99 的 `checkLoginAllowedOn(port, None)`）同形：
   * 「已登录 + 活实例 ⇒ 先登出」，绝不产生假放行。
   * 注意顺序：先校验输入（NoInput 语义不变），再做前置门判定，最后才出站 ——
   * 端口探测有 1.5s 连接超时，绝不让它在输入都没给的情况下白跑。
   */
  def signInWith(
    ctx: CliContext,
    post: (String, Json) => IO[Either[Throwable, Json]],
    readAccount: IO[Option[String]],
    readPassword: IO[Option[String]],
    loginGate: String => IO[Either[Refusal, Unit]] = LoginGuard.checkLoginAllowed,
    getStatus: () => IO[Either[Throwable, Json]] = () => IO.pure(Left(new RuntimeException("status unavailable"))),
    takeover: Boolean = false,
    confirmTakeover: IO[Boolean] = LoginFlow.readTakeoverConfirmation
  ): IO[CliResult] =
    readAccount.flatMap {
      case None => IO.pure(signInFailure(ctx, SignInFailure.NoInput))
      case Some(account) if account.isEmpty => IO.pure(signInFailure(ctx, SignInFailure.NoInput))
      case Some(account) =>
        readPassword.flatMap {
          case None => IO.pure(signInFailure(ctx, SignInFailure.NoInput))
          case Some(pw) if pw.isEmpty => IO.pure(signInFailure(ctx, SignInFailure.NoInput))
          case Some(pw) =>
            // 前置门（单实例单端口）：已登录其它账号且有本品牌活实例 ⇒ 拒，守卫文案全透传
            loginGate(account).flatMap {
              case Left(refusal) =>
                IO.pure(signInFailure(ctx, SignInFailure.AccountSwitchRequiresLogout.copy(reason = refusal.message)))
              case Right(_) =>
                // 机器指纹闸命中且尚未接管 ⇒ 问一句；答 y = 带 takeover 重打一次
                // （服务端据此吊销旧账号的 live 会话并把本机改绑到新账号）。
                def finishOrTakeOver(takeOver: Boolean, failure: SignInFailure.Failure): IO[CliResult] =
                  val gateHit =
                    failure.code == SignInFailure.DeviceBoundOtherAccount.code ||
                      failure.code == SignInFailure.DeviceAlreadyLoggedIn.code
                  if takeOver || !gateHit then IO.pure(signInFailure(ctx, failure))
                  else if takeover then attempt(true) // --takeover：不再问，直接接管
                  else
                    confirmTakeover.flatMap {
                      case true => attempt(true)
                      case false => IO.pure(signInFailure(ctx, failure))
                    }
                // post 已是 IO[Either[Throwable, Json]]（attempt 由生产装配/注入面决定）。
                def attempt(takeOver: Boolean): IO[CliResult] =
                  post(
                    LoginPath,
                    Json.obj("account" -> account.asJson, "password" -> pw.asJson, "takeover" -> takeOver.asJson)
                  ).flatMap {
                    case Right(json) if !json.hcursor.downField("error").succeeded => signInSuccess(ctx, getStatus)
                    case Right(json) =>
                      // 2xx 但带 error 字段 = 防御性出口（旧 pollStep 同口径）。
                      val detail =
                        json.hcursor.downField("error").as[String].toOption.getOrElse("unexpected success-shape error")
                      finishOrTakeOver(takeOver, withServerDetail(failureOfDetail(detail), Some(detail)))
                    case Left(e) =>
                      val raw = Option(e.getMessage)
                      finishOrTakeOver(
                        takeOver,
                        withServerDetail(failureOfMessage(raw, SignInFailure.LoginFailed), raw.flatMap(gatewayDetail))
                      )
                  }
                attempt(takeover)
            }
        }
    }

  /**
   * 成功面：H3 成功行需要账号位 → 现读一次既有状态面（同一既有路由，零新端点）。
   * 状态读不到时**不降级为失败**（凭据已落盘，登录确实成功了）⇒ 账号位填
   * [[LoginCopy.UnknownValue]]，仍是 H3 模板逐字（不新造句式）。
   */
  private def signInSuccess(ctx: CliContext, getStatus: () => IO[Either[Throwable, Json]]): IO[CliResult] =
    readStatusVia(getStatus).map {
      case Right(st) =>
        if ctx.json then CliResult.Json(Json.obj("signedIn" -> true.asJson, "account" -> accountLabel(st).asJson))
        else
          CliResult.Text(
            List(
              LoginCopy.signedInLine(accountLabel(st)),
              LoginCopy.deviceLine(st.deviceName, st.platform),
              LoginCopy.welcomeLine(st.displayName)
            )
          )
      case Left(_) =>
        if ctx.json then CliResult.Json(Json.obj("signedIn" -> true.asJson))
        else
          CliResult.Text(
            List(
              LoginCopy.signedInLine(LoginCopy.UnknownValue),
              LoginCopy.deviceLine("", ""),
              LoginCopy.welcomeLine("")
            )
          )
    }

  private def signInFailure(ctx: CliContext, f: SignInFailure.Failure): CliResult =
    if ctx.json then CliResult.Exit(1, Json.obj("error" -> f.reason.asJson, "code" -> f.code.asJson).spaces2)
    else
      // 机器指纹闸的两条码带**可执行的下一步**（2026-11-26 作者令「还要给出办法」）：
      // 默认那句「run 'stand login' to retry」在这个场合是无用建议 —— 重跑还是同一个 409。
      val line = f.code match
        case SignInFailure.DeviceBoundOtherAccount.code | SignInFailure.DeviceAlreadyLoggedIn.code =>
          LoginCopy.signInTakeoverLine(f.reason, f.code)
        case SignInFailure.BrowserUnavailable.code =>
          LoginCopy.signInBrowserUnavailableLine(f.reason, f.code)
        case _ => LoginCopy.signInFailedLine(f.reason, f.code)
      CliResult.Error(line, 1)

  private def readStatusVia(
    getStatus: () => IO[Either[Throwable, Json]]
  ): IO[Either[SignInFailure.Failure, AccountStatus]] =
    getStatus().flatMap {
      case Right(json) => IO.pure(parseStatus(json))
      case Left(e) => IO.pure(Left(failureOfMessage(Option(e.getMessage), SignInFailure.StatusUnreadable)))
    }

  /** `stand logout`：RP-initiated logout 路由先本地拆除，再返回身份服务的 end-session URL。 */
  def signOut(ctx: CliContext): IO[CliResult] =
    ctx.client match
      case None => IO.pure(CliResult.Error(LoginCopy.GatewayRequired, 1))
      case Some(client) =>
        signOutWith(ctx, (path, body) => client.post(path, body).attempt, openBrowserDefault)

  private[cli] def signOutWith(
    ctx: CliContext,
    post: (String, Json) => IO[Either[Throwable, Json]],
    openProvider: String => IO[Either[String, Unit]]
  ): IO[CliResult] =
    post(LogoutPath, Json.obj()).flatMap {
      case Right(json) =>
        json.hcursor.downField("endSessionUrl").as[String].toOption.filter(_.nonEmpty) match
          case Some(url) =>
            openProvider(url).map {
              case Right(_) =>
                if ctx.json then CliResult.Json(Json.obj("signedIn" -> false.asJson))
                else CliResult.Text(List(LoginCopy.SignedOut))
              case Left(reason) => signOutFailed(ctx, SignInFailure.ProviderLogoutFailed.copy(reason = reason))
            }
          case None =>
            IO.pure(signOutFailed(ctx, SignInFailure.ProviderLogoutFailed))
      case Left(e) =>
        // The endpoint tears down locally before returning the provider URL; a transport
        // failure is ambiguous, so never claim either local or provider logout succeeded.
        IO.pure(signOutFailed(ctx, failureOfMessage(Option(e.getMessage), SignInFailure.SignOutFailed)))
    }

  private def signOutFailed(ctx: CliContext, f: SignInFailure.Failure): CliResult =
    val reason =
      if f.code == SignInFailure.ProviderLogoutFailed.code then
        s"${SignInFailure.ProviderLogoutFailed.reason}; ${f.reason}"
      else f.reason
    if ctx.json then CliResult.Exit(1, Json.obj("error" -> reason.asJson, "code" -> f.code.asJson).spaces2)
    else CliResult.Error(s"Could not sign out: $reason (code: ${f.code})", 1)

  /**
   * `stand whoami`：只读既有状态面。未登录 ⇒ **exit 1 + 可行动文案**（脚本面靠退出码
   * 判定，文案给不写脚本的人看）。
   */
  def whoami(ctx: CliContext): IO[CliResult] =
    ctx.client match
      case None => IO.pure(CliResult.Error(LoginCopy.GatewayRequired, 1))
      case Some(client) =>
        client.get(StatusPath).attempt.map {
          case Left(e) =>
            val f = failureOfMessage(Option(e.getMessage), SignInFailure.StatusUnreadable)
            if ctx.json then CliResult.Exit(1, Json.obj("error" -> f.reason.asJson, "code" -> f.code.asJson).spaces2)
            else CliResult.Error(LoginCopy.statusFailedLine(f.reason, f.code), 1)
          case Right(json) =>
            parseStatus(json) match
              case Left(f) =>
                if ctx.json then
                  CliResult.Exit(1, Json.obj("error" -> f.reason.asJson, "code" -> f.code.asJson).spaces2)
                else CliResult.Error(LoginCopy.statusFailedLine(f.reason, f.code), 1)
              case Right(st) if !st.loggedIn =>
                if ctx.json then CliResult.Exit(1, Json.obj("loggedIn" -> false.asJson).spaces2)
                else CliResult.Error(LoginCopy.NotSignedIn, 1)
              case Right(st) =>
                if ctx.json then
                  CliResult.Json(
                    Json.obj(
                      "loggedIn" -> true.asJson,
                      "account" -> accountLabel(st).asJson,
                      "device" -> Json.obj(
                        "id" -> st.deviceId.asJson,
                        "name" -> st.deviceName.asJson,
                        "platform" -> st.platform.asJson
                      )
                    )
                  )
                else
                  CliResult.Text(
                    List(LoginCopy.signedInLine(accountLabel(st)), LoginCopy.deviceLine(st.deviceName, st.platform))
                  )
        }
  end whoami

end LoginFlow
