package nebflow.neblink.logto

import cats.effect.IO
import cats.syntax.all.*
import io.circe.{Json, parser}
import io.circe.syntax.*
import nebflow.neblink.core.OutboundHttpClients
import nebflow.shared.NebflowLogger

import java.net.URI
import java.net.URLEncoder
import java.net.http.{HttpRequest, HttpResponse}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.duration.*

/**
 * Google 绑定真值通路（作者裁定 2026-11-21：复用全权 M2M 凭据，服务端进程内使用）。
 *
 * 数据链：本机 id_token 的 `sub` → Logto Management API `GET /api/users/<sub>` →
 * `identities.google` 是否存在（绑定身份 = `details.email` / `details.name`）。
 *
 * 凭据纪律（作者令，逐条硬约束）：
 *   · 凭据文件 `~/.stand/logto-m2m-sync.env` 只在本进程内解析；值只存在于内存变量。
 *   · 本对象**不打印、不写日志、不落盘、不进任何 JSON**；日志只记「状态码」元信息。
 *   · 只向 status 响应输出 `{bound, account}` 或 null（未知）；`sub` 与凭据永不外露。
 *
 * 缓存（仅内存）：成功结果 5 分钟；失败/无凭据 30 秒（避免每次打开资料页都打 Logto）。
 * 失败语义：任何异常/非 200 ⇒ `None`（前端回退「未知」），绝不抛到 status 路由。
 */
object LogtoIdentityReader:

  private val logger = NebflowLogger.forName("nebflow.neblink.logto-identity")

  /** 绑定读数：Bound(account) = 已绑定（account 可能为空串，前端用「已绑定」占位）；Unbound = 确认未绑定。 */
  enum GoogleReading:
    case Bound(account: String)
    case Unbound

  /** 进程内凭据（值只在内存；toString 不暴露）。 */
  final class M2M(val endpoint: String, val clientId: String, val clientSecret: String, val resource: String):
    override def toString: String = "M2M(<redacted>)"

  val DefaultEnvPath: Path = Paths.get(System.getProperty("user.home"), ".stand", "logto-m2m-sync.env")
  val OkTtlMs: Long = 5L * 60L * 1000L
  val FailTtlMs: Long = 30L * 1000L
  private val TokenSkewMs: Long = 60L * 1000L

  /** 纯函数：KEY=VALUE 行解析（忽略空行与 # 注释；剥可选引号与 export 前缀）。 */
  def parseEnv(text: String): Map[String, String] =
    text.linesIterator
      .map(_.trim)
      .filter(l => l.nonEmpty && !l.startsWith("#") && l.contains("="))
      .map { l =>
        val i = l.indexOf('=')
        val k = l.substring(0, i).trim.stripPrefix("export ").trim
        val v = l
          .substring(i + 1)
          .trim
          .stripPrefix("\"")
          .stripSuffix("\"")
          .stripPrefix("'")
          .stripSuffix("'")
        k -> v
      }
      .toMap

  /** 读取凭据文件；缺件/缺键 ⇒ None（不报具体值）。 */
  def loadM2M(path: Path = DefaultEnvPath): Option[M2M] =
    try
      if !Files.isRegularFile(path) then None
      else
        val env = parseEnv(new String(Files.readAllBytes(path), StandardCharsets.UTF_8))
        for
          ep <- env.get("LOGTO_ENDPOINT").filter(_.nonEmpty)
          id <- env.get("LOGTO_M2M_CLIENT_ID").filter(_.nonEmpty)
          sec <- env.get("LOGTO_M2M_CLIENT_SECRET").filter(_.nonEmpty)
          res <- env.get("LOGTO_MANAGEMENT_RESOURCE").filter(_.nonEmpty)
        yield M2M(ep, id, sec, res)
    catch case _: java.io.IOException => None

  /** 纯函数：解析 `GET /api/users/<sub>` 的响应体。非 JSON ⇒ None。 */
  def parseGoogle(body: String): Option[GoogleReading] =
    parser.parse(body).toOption.flatMap { j =>
      j.hcursor.downField("identities").focus.flatMap(_.asObject).map { obj =>
        obj.toMap.get("google") match
          case None => GoogleReading.Unbound
          case Some(g) =>
            val d = g.hcursor.downField("details")
            val account = d
              .downField("email")
              .as[String]
              .toOption
              .orElse(d.downField("name").as[String].toOption)
              .map(_.trim)
              .getOrElse("")
            GoogleReading.Bound(account)
      }
    }

  /** status 响应的 `device.google` 字段：Bound/Unbound → 对象；未知 → null（由调用方给）。 */
  def toStatusJson(r: GoogleReading): Json = r match
    case GoogleReading.Bound(a) => Json.obj("bound" -> Json.True, "account" -> a.asJson)
    case GoogleReading.Unbound => Json.obj("bound" -> Json.False)

  /** Status never waits indefinitely on an optional upstream reading. */
  def boundedReading(read: IO[Option[GoogleReading]], limit: FiniteDuration = 500.millis): IO[Option[GoogleReading]] =
    read.handleError(_ => None).timeoutTo(limit, IO.pure(None))

  private val tokenRef = new AtomicReference[Option[(String, Long)]](None)
  private val userCache = new ConcurrentHashMap[String, (Option[GoogleReading], Long)]()

  /**
   * 读某账号的 Google 绑定。`sub` 来自本机 id_token（不出本进程）。
   * 返回 None = 未知（无凭据 / 调用失败 / 非 200）。
   */
  def googleReading(sub: String): IO[Option[GoogleReading]] =
    val now = System.currentTimeMillis()
    Option(userCache.get(sub)).filter(_._2 > now) match
      case Some((v, _)) => IO.pure(v)
      case None =>
        val lookup: IO[Option[GoogleReading]] = IO.interruptible(loadM2M()).flatMap {
          case None => IO.pure(None)
          case Some(m) =>
            fetchToken(m).flatMap {
              case None => IO.pure(None)
              case Some(tok) => fetchGoogle(m, tok, sub)
            }
        }
        lookup.flatMap { r =>
          IO.delay {
            val ttl = if r.isDefined then OkTtlMs else FailTtlMs
            userCache.put(sub, (r, System.currentTimeMillis() + ttl))
          }.as(r)
        }

  /** client_credentials 取 token；内存缓存至过期前 60 秒。只记状态码。 */
  private def fetchToken(m: M2M): IO[Option[String]] =
    val now = System.currentTimeMillis()
    tokenRef.get() match
      case Some((t, exp)) if exp > now => IO.pure(Some(t))
      case _ =>
        val form = LogtoTransport.formEncode(
          "grant_type" -> "client_credentials",
          "client_id" -> m.clientId,
          "client_secret" -> m.clientSecret,
          "resource" -> m.resource,
          "scope" -> "all"
        )
        http(
          "POST",
          s"${m.endpoint.stripSuffix("/")}/oidc/token",
          Some(form -> "application/x-www-form-urlencoded"),
          None
        ).flatMap { case (code, body) =>
          if code != 200 then logger.warn("logto m2m token: not ok", "status" -> code.toString).as(None)
          else
            val parsed = parser.parse(body).toOption.map(_.hcursor)
            val tok = parsed.flatMap(_.downField("access_token").as[String].toOption).filter(_.nonEmpty)
            val expiresIn = parsed.flatMap(_.downField("expires_in").as[Long].toOption).getOrElse(300L)
            tok match
              case Some(t) =>
                IO.delay(tokenRef.set(Some((t, System.currentTimeMillis() + expiresIn * 1000L - TokenSkewMs))))
                  .as(Some(t))
              case None => logger.warn("logto m2m token: no access_token").as(None)
        }

  def googleHttpResult(code: Int, body: String): Option[GoogleReading] =
    if code == 200 then parseGoogle(body) else None

  private def fetchGoogle(m: M2M, tok: String, sub: String): IO[Option[GoogleReading]] =
    val url = s"${m.endpoint.stripSuffix("/")}/api/users/${URLEncoder.encode(sub, "UTF-8")}"
    http("GET", url, None, Some(tok)).flatMap { case (code, body) =>
      if code != 200 then logger.warn("logto identities: user read not ok", "status" -> code.toString).as(None)
      else
        googleHttpResult(code, body) match
          case None => logger.warn("logto identities: body not parseable").as(None)
          case some => IO.pure(some)
    }

  /** 共享出站客户端；失败 ⇒ (0, "")，错误文本不外泄。 */
  private def http(
    method: String,
    url: String,
    body: Option[(String, String)],
    bearer: Option[String]
  ): IO[(Int, String)] =
    IO.interruptibleMany {
      val client = OutboundHttpClients.client(OutboundHttpClients.Policy.Direct15s)
      val b = HttpRequest.newBuilder().uri(URI.create(url)).timeout(java.time.Duration.ofSeconds(15))
      body match
        case Some((payload, ct)) =>
          b.header("Content-Type", ct)
          b.method(method, HttpRequest.BodyPublishers.ofString(payload))
        case None =>
          b.method(method, HttpRequest.BodyPublishers.noBody())
      bearer.foreach(t => b.header("Authorization", s"Bearer $t"))
      val r = client.send(b.build(), HttpResponse.BodyHandlers.ofString())
      (r.statusCode(), r.body())
    }.handleErrorWith(_ => IO.pure((0, "")))

end LogtoIdentityReader
