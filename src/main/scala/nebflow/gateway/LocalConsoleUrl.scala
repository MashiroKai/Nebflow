package nebflow.gateway

import cats.effect.IO
import io.circe.parser.parse
import nebflow.cli.GatewayClient
import nebflow.net.HttpFaces

import java.net.{HttpURLConnection, URI, URLEncoder}
import java.nio.charset.StandardCharsets

import scala.concurrent.duration.*
import scala.util.Using

/**
 * Establish a browser session using the existing local credential, without
 * placing that long-lived credential in a URL or contacting a remote host.
 */
object LocalConsoleUrl:

  private[gateway] def issue(localUrl: String, token: String): Option[String] =
    val base = URI.create(localUrl)
    require(base.getScheme == "http" && Set("localhost", "127.0.0.1", "[::1]").contains(base.getHost))
    require(base.getRawUserInfo == null && base.getRawQuery == null && base.getRawFragment == null)
    // 打开构造经统一出站网络层（阶段 3 第三批收编）：NoProxy 显式恒直连＋1500/1500
    // 超时逐字承接（打开即设的调用序与第一批九腿同口径）；请求方法/头/流消费留腿。
    val conn = HttpFaces
      .urlConnection(
        HttpFaces.UrlConnRequest(
          base.resolve("/api/auth/console-ticket").toURL,
          Some(1500.millis),
          Some(1500.millis),
          HttpFaces.UrlProxyFace.NoProxy
        )
      )
      .asInstanceOf[HttpURLConnection]
    conn.setInstanceFollowRedirects(false)
    conn.setRequestMethod("POST")
    conn.setRequestProperty("Authorization", s"Bearer $token")
    conn.setRequestProperty("Content-Type", "application/json")
    conn.setDoOutput(true)
    try
      Using.resource(conn.getOutputStream)(_.write("{}".getBytes(StandardCharsets.UTF_8)))
      if conn.getResponseCode != 200 then None
      else
        val body = Using.resource(scala.io.Source.fromInputStream(conn.getInputStream, "UTF-8"))(_.mkString)
        parse(body).toOption
          .flatMap(_.hcursor.get[String]("ticket").toOption)
          .filter(_.nonEmpty)
          .map { ticket =>
            s"${base.resolve("/")}?ticket=${URLEncoder.encode(ticket, StandardCharsets.UTF_8)}"
          }
    finally conn.disconnect()

  end issue

  def authenticated(localUrl: String): IO[String] =
    GatewayClient.readToken
      .flatMap {
        case Some(token) => IO.blocking(issue(localUrl, token)).map(_.getOrElse(localUrl))
        case None => IO.pure(localUrl)
      }
      .handleError(_ => localUrl)
end LocalConsoleUrl
