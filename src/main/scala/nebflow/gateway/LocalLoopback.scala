package nebflow.gateway

import org.http4s.{Header, Request}
import org.typelevel.ci.CIString

/**
 * 回环本机面的**单一守卫**（回环退出批 2026-11-26，作者 18:18 定稿）。
 *
 * 判据三层，顺序固定（作者冻结原文「校验顺序」）：
 *   ① 真实回环 socket —— [[LoopbackLeg]] 读 `remoteAddr`（机械事实，客户端不可
 *      伪造；隧道桥的进程内请求 `remoteAddr=None` ⇒ 判非）；
 *   ② 严格 Host —— **恰好一个** `Host` 头，且 `host:port` 逐字等于本机回环字面量
 *      ＋当前网关端口（`127.0.0.1:<port>` / `[::1]:<port>` / `localhost:<port>`）。
 *      端口必须显式出现：`127.0.0.1` 裸形（缺省 80）不是本网关；
 *   ③ Origin 白名单 —— **恰好一个** `Origin` 头，逐字等于官网正式/测试来源
 *      （`https://mystand.space` / `https://staging.mystand.space`，作者冻结）。
 *      通配 `*` 永不出现；不回读网站 cookie；`Vary: Origin` 必发。
 *
 * 为什么重复头一律拒：`Host`/`Origin` 取值判据靠「取第一个」时，夹带第二个头的
 * 请求会让不同中间层读出不同答案（经典 smuggling 面）。本守卫要求唯一 —
 * 多值即 `BadHost`/`BadOrigin`（fail-closed，与「判非」同级）。
 *
 * 零敏感面：本对象只判读请求头，不读凭据、不写盘、无副作用；同一请求多次求值
 * 结果恒等。
 */
private[gateway] object LocalLoopback:

  /** 官网 Origin 白名单（作者冻结原文：正式 + 测试两条，禁通配）。 */
  val WebsiteOrigins: Set[String] = Set("https://mystand.space", "https://staging.mystand.space")

  /** 拒绝原因（对调用方是可判读的**分类**，不含任何自申报值原文之外的细节）。 */
  enum Rejection:
    case NotLoopback
    case BadHost
    case BadOrigin

  object Rejection:

    /** 稳定 reason token（日志/响应体共用；跨批引用只认这些字面量）。 */
    def token(r: Rejection): String = r match
      case NotLoopback => "not-loopback"
      case BadHost => "bad-host"
      case BadOrigin => "bad-origin"

  /** 通过的三层判据的产物 = 唯一合法的自申报 Origin（回写 `Access-Control-Allow-Origin`）。 */
  final case class Admitted(origin: String)

  /** 唯一 `Host`/`Origin` 取值面（多值 ⇒ None ⇒ 调用方判拒）。 */
  private def single(req: Request[?], name: String): Option[String] =
    val values = req.headers.headers.filter(_.name == CIString(name)).map(_.value.trim)
    if values.size == 1 then values.headOption.filter(_.nonEmpty) else None

  /** 严格 Host 字面量集（回环名 + **当前**端口；端口必须显式）。 */
  private[gateway] def strictHosts(port: Int): Set[String] =
    Set(s"127.0.0.1:$port", s"[::1]:$port", s"localhost:$port")

  /** 三层判据。`Right` ⇒ 放行并给出回写 Origin；`Left` ⇒ 拒（caller 决定状态码）。 */
  def admit(req: Request[?], gatewayPort: Int): Either[Rejection, Admitted] =
    if !LoopbackLeg.isLoopback(req) then Left(Rejection.NotLoopback)
    else
      single(req, "Host") match
        case Some(h) if strictHosts(gatewayPort).contains(h) =>
          single(req, "Origin") match
            case Some(o) if WebsiteOrigins.contains(o) => Right(Admitted(o))
            case _ => Left(Rejection.BadOrigin)
        case _ => Left(Rejection.BadHost)

  /**
   * 放行应答的 CORS 头（**只**在 [[admit]] 通过时发）。
   *
   * 与 `HealthRoutes.probeCorsHeaders` 同族纪律（精确 Origin、`Vary: Origin`、
   * PNA 应答），差异只有两点且都是本面必需：
   *  - `Allow-Methods` 含 **POST**（退出是跨源 JSON POST；预检必问）；
   *  - `Allow-Headers` 给 `content-type`（跨源 JSON 的预检请求头）。
   * 不发明 `Allow-Credentials` 的必要性：官网侧 `credentials: "omit"`，本站也不
   * 使用 cookie；仍如实回 `true` 不改变任何判据（白名单精确 Origin 下无通配风险）。
   */
  def corsHeaders(origin: String): List[Header.ToRaw] =
    List(
      Header.Raw(CIString("Access-Control-Allow-Origin"), origin),
      Header.Raw(CIString("Vary"), "Origin"),
      Header.Raw(CIString("Access-Control-Allow-Methods"), "POST, OPTIONS"),
      Header.Raw(CIString("Access-Control-Allow-Headers"), "content-type"),
      Header.Raw(CIString("Access-Control-Allow-Credentials"), "true"),
      Header.Raw(CIString("Access-Control-Allow-Private-Network"), "true"),
      Header.Raw(CIString("Cache-Control"), "no-store")
    )

end LocalLoopback
