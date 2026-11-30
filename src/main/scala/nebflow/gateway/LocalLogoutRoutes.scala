package nebflow.gateway

import cats.effect.IO
import cats.syntax.all.*
import io.circe.syntax.*
import io.circe.{Json, JsonObject}
import nebflow.neblink.identity.DeviceCredential
import nebflow.neblink.logto.LogtoAuthCode
import nebflow.shared.PathUtil
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.dsl.io.*

/**
 * **回环退出端点** —— `POST /api/neblink/local/logout`（挂载在 `/api` 树下 ⇒ 公开
 * 路径即此；见 `RestApiRoutes.routes`）。
 *
 * 作者 2026-11-26 定稿：官网是**总设备管理**面，退出主路径 = **服务端按 `deviceId`
 * 吊销**（link-server 侧批）；本端点**降级为补充**，只用于「浏览器就跑在这台机器
 * 上」时让本机立刻生效（服务端吊销要等本机下一次心跳/重连才知道）。形状按作者
 * 冻结原文实现，不许改：
 *
 *   body: `{ "proof"?: "<Logto access token>", "accountSub"?: "<期望 sub>" }`
 *
 * 判据顺序（固定，任一不过即拒，且**本地零改动** —— 拒绝路径不碰凭据、不拆连接）：
 *   1. [[LocalLoopback.admit]]：真实回环 socket ＋ 严格 Host ＋ Origin 白名单；
 *   2. 有 `proof` ⇒ [[LocalProof]] 离线 JWKS 验签得 `sub`：
 *      · 验不过 ⇒ **401** `{"error":"invalid-proof"}`（fail-closed；见下方注）
 *      · 验过但 `sub` ≠ 请求体自报的 `accountSub`，或 ≠ **本机当前账号** ⇒
 *        **409** `{"error":"account-mismatch"}`（**本机不动**）
 *   3. 无 `proof` ⇒ 幂等撤销请求（与既有 v1 CORS 信任同级：白名单 Origin ＋ 回环
 *      腿本身就是那层信任；`accountSub` 此时只是自报值，不参与判定）。
 *
 * 行为 = **只清本机登录状态并拆掉 NebLink 连接**：唯一实现 =
 * [[AuthRoutes.performLocalLogout]]（清 `device.json`（含 refresh token）、停隧道/
 * presence、停客户端、清 peers、清账号指针与控制台会话、`neblink.enabled=false`）。
 * **不动 provider 的 SSO**：不发 Logto end-session，浏览器里的 Logto 会话照旧。
 * 成功 **200** `{"loggedOut":true,"accountSub":"…"}`（`accountSub` = 被清掉的那个
 * 账号，未知则不带该键）；重复调用幂等（第二次起 `accountSub` 通常不带，仍 200）。
 *
 * 关于 401 `invalid-proof`：作者冻结的码集（`account-mismatch` / `local-state-invalid`
 * / `exchange-failed` / `error`）覆盖的是**自动登录**面；「令牌验不过」在本面是
 * 一个**尚未被定义的**分支。本实现取 fail-closed 且**不冒充** `account-mismatch`
 * ——「验不过」与「是别人」是两件事，混报会让官网显示「账号不匹配」误导用户
 * （官网 `LocalLogout.tsx` 只把 409 当 mismatch，其余非 2xx 当 failed：语义正确）。
 */
private[gateway] object LocalLogoutRoutes:

  /** 公开路径（文档/测试读数单源）。 */
  val PublicPath: String = "/api/neblink/local/logout"

  /** 请求体（两个字段都可缺席；出现即必须是非空字符串）。 */
  final case class LogoutRequest(proof: Option[String], accountSub: Option[String])

  object LogoutRequest:

    /**
     * 严格解析：非对象 / 字段类型不对 ⇒ `None`（调用方回 400 `{"error":"error"}`，
     * 与回环自动登录面的坏 body 应答同形）。**未知键忽略**（前向兼容：官网以后
     * 加字段不应把退出打断）；空 body 视同 `{}`。
     */
    def parse(json: Json): Option[LogoutRequest] =
      val read =
        json.asObject match
          case Some(o) => Some(o)
          case None if json.isNull => Some(JsonObject.empty)
          case None => None
      read.flatMap { o =>
        def opt(key: String): Either[Unit, Option[String]] =
          o(key) match
            case None => Right(None)
            case Some(v) =>
              v.asString.map(_.trim).filter(_.nonEmpty) match
                case Some(s) => Right(Some(s))
                case None => Left(())
        (for
          proof <- opt("proof")
          accountSub <- opt("accountSub")
        yield LogoutRequest(proof, accountSub)).toOption
      }

  def routes(ctx: RestApiCtx, verifyProof: String => IO[Option[String]] = LocalProof.subOf): HttpRoutes[IO] =
    HttpRoutes.of[IO] {
      // 预检腿（跨源 JSON POST 必先 OPTIONS；PNA 私网预检同款）。守卫与 POST **逐条
      // 相同**：非回环 / 坏 Host / 非白名单 Origin ⇒ 403（裸拒，无 CORS 头 ⇒ 浏览器
      // 读不到 = 官网按 unreachable 降级）。
      case req @ OPTIONS -> Root / "neblink" / "local" / "logout" =>
        LocalLoopback.admit(req, ctx.gatewayPort) match
          case Right(admitted) => NoContent().map(_.putHeaders(LocalLoopback.corsHeaders(admitted.origin)*))
          case Left(rejection) => forbidden(ctx, rejection)

      case req @ POST -> Root / "neblink" / "local" / "logout" =>
        LocalLoopback.admit(req, ctx.gatewayPort) match
          case Left(rejection) => forbidden(ctx, rejection)
          case Right(admitted) => handle(ctx, req, admitted, verifyProof)
    }

  private def forbidden(ctx: RestApiCtx, rejection: LocalLoopback.Rejection): IO[Response[IO]] =
    val reason = LocalLoopback.Rejection.token(rejection)
    ctx.logger.warn(s"event=local_logout_rejected reason=$reason") *>
      Forbidden(Json.obj("error" -> "forbidden".asJson, "reason" -> reason.asJson))

  private def handle(
    ctx: RestApiCtx,
    req: Request[IO],
    admitted: LocalLoopback.Admitted,
    verifyProof: String => IO[Option[String]]
  ): IO[Response[IO]] =
    val cors = LocalLoopback.corsHeaders(admitted.origin)
    // 空 body 视同 `{}`（幂等撤销请求的最短形态）。
    req.attemptAs[Json].value.flatMap { parsed =>
      val body = parsed.getOrElse(Json.obj())
      LogoutRequest.parse(body) match
        case None =>
          ctx.logger.info("event=local_logout_rejected reason=bad-body") *>
            BadRequest(Json.obj("error" -> "error".asJson)).map(_.putHeaders(cors*))
        case Some(cmd) =>
          for
            localSub <- localAccountSub()
            verdict <- decide(cmd, localSub, verifyProof)
            resp <- verdict match
              case Left(kind) =>
                val (status, code) = kind match
                  case Decision.InvalidProof => (Status.Unauthorized, "invalid-proof")
                  case Decision.AccountMismatch => (Status.Conflict, "account-mismatch")
                ctx.logger.info(s"event=local_logout_rejected reason=$code") *>
                  IO.pure(Response[IO](status).withEntity(Json.obj("error" -> code.asJson)))
              case Right(accountSub) =>
                for
                  _ <- ctx.logger.info(
                    s"event=local_logout proof=${cmd.proof.isDefined} accountSub=${accountSub.getOrElse("-")} " +
                      "— clearing the local login state and tearing the NebLink connection (provider SSO untouched)"
                  )
                  _ <- teardown(ctx)
                yield Response[IO](Status.Ok).withEntity(
                  Json
                    .obj("loggedOut" -> true.asJson)
                    .deepMerge(accountSub.fold(Json.obj())(s => Json.obj("accountSub" -> s.asJson)))
                )
          yield resp.putHeaders(cors*)
    }

  /** 判定结果：`Left` = 拒绝（本地零改动）；`Right(accountSub)` = 放行 + 被清账号。 */
  private enum Decision:
    case InvalidProof
    case AccountMismatch

  /**
   * 判定（纯逻辑面，副作用只有 `verifyProof` 的离线验签）。
   *
   * `localSub` = **本机当前账号**（机器层 active-account 指针，或设备凭据 id_token
   * 的 `sub`）—— 这是本面真正要保护的东西：官网会话是 A、本机登录的是 B 时，
   * 不能用 A 的退出请求把 B 的登录清掉。
   */
  private def decide(
    cmd: LogoutRequest,
    localSub: Option[String],
    verifyProof: String => IO[Option[String]]
  ): IO[Either[Decision, Option[String]]] =
    cmd.proof match
      case None =>
        // 幂等撤销：无证明 = 与既有 v1 CORS 信任同级（回环 + 白名单 Origin 已过）。
        IO.pure(Right(localSub))
      case Some(proof) =>
        verifyProof(proof).map {
          case None => Left(Decision.InvalidProof)
          case Some(verified) =>
            val claimed = cmd.accountSub.exists(_ != verified)
            val local = localSub.exists(_ != verified)
            if claimed || local then Left(Decision.AccountMismatch)
            else Right(Some(verified))
        }

  /**
   * 本机当前账号 `sub`（只读，零写盘）：
   *  1. 机器层 `active-account` 指针（登录腿写入的权威承载面）；
   *  2. 设备凭据里的 id_token `sub`（只读 claim 解码，与 `NeblinkEnrollment`
   *     同一实现；指针缺失/平铺根时兜底）。
   * 都拿不到 ⇒ None（此时「无本机账号可比对」，有 proof 的路径只与请求体自报值比对）。
   */
  private[gateway] def localAccountSub(): IO[Option[String]] =
    IO.blocking(AccountRootPointer.sub).flatMap {
      case some @ Some(_) => IO.pure(some)
      case None =>
        DeviceCredential.load
          .map(
            _.flatMap(_.logto)
              .flatMap(_.idToken)
              .flatMap(t => LogtoAuthCode.decodeIdTokenClaims(t, Seq("sub")).get("sub"))
              .map(_.trim)
              .filter(_.nonEmpty)
          )
    }

  /** 机器层指针读面（抽出来只为测试可替换；生产恒读 `PathUtil.machineRoot`）。 */
  private[gateway] object AccountRootPointer:

    def sub: Option[String] =
      nebflow.core.root.AccountRoot
        .readPointer(PathUtil.machineRoot)
        .map(_.accountSub.trim)
        .filter(_.nonEmpty)

  /**
   * 拆除：**唯一实现** = [[AuthRoutes.performLocalLogout]]（禁第二份拆除逻辑）。
   *
   * `neblinkService` 未装配（极早期/测试构造）时才走降级腿：只删本机凭据文件
   * （登录状态的承载体）并留一行 WARN —— 此时不存在可拆的隧道/客户端，也无需
   * 改配置（没有 `NeblinkService` 就没有 `neblink.enabled` 的内存真值）。
   */
  private[gateway] def teardown(ctx: RestApiCtx): IO[Unit] =
    ctx.neblinkService match
      case Some(ms) => AuthRoutes.performLocalLogout(ms)(using ctx)
      case None =>
        ctx.logger.warn(
          "local logout: NeblinkService not wired — clearing the device credential only (no connection to tear down)"
        ) *> DeviceCredential.clearForLogout

end LocalLogoutRoutes
