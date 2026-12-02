package nebflow.gateway

import cats.effect.IO
import nebflow.neblink.core.{DeviceIdentity, NeblinkConfig, *}
import nebflow.net.HttpFaces
import nebflow.shared.{Branding, Defaults, NebflowLogger}

import java.net.{HttpURLConnection, URI, URLEncoder}
import java.nio.charset.StandardCharsets

import scala.concurrent.duration.*

/**
 * Browser entry resolution. The website portal is independent of the relay
 * server. Explicit portal overrides and local mode work on every device.
 */
object PortalUrl:

  /** env 名（全形，含 NEBFLOW_ 前缀；读取经 Branding.env 双前缀）。 */
  val PortalUrlEnv: String = "NEBFLOW_PORTAL_URL"
  val OpenUiEnv: String = "NEBFLOW_OPEN_UI"
  private val OpenUiLocalValue: String = "local"

  /** Default browser portal from brand.conf; never the relay server URL. */
  def defaultPortalUrl: String = Branding.portalUrl

  /** 纯判据：`NEBFLOW_OPEN_UI=local` ⇒ 逃生口开（回落 localhost）。 */
  def isOpenUiLocal(openUiEnv: Option[String]): Boolean =
    openUiEnv.exists(_.trim.equalsIgnoreCase(OpenUiLocalValue))

  /**
   * 纯解析核（env 注入式，可测）：`Some(url)` = 开门户；`None` = 调用方回落
   * localhost 现状。
   */
  def decide(
    portalUrlConfig: Option[String],
    portalEnv: Option[String],
    openUiEnv: Option[String],
    deviceId: Option[String]
  ): Option[String] =
    if isOpenUiLocal(openUiEnv) then None
    else
      val explicit = portalEnv.map(_.trim).filter(_.nonEmpty).orElse(portalUrlConfig.map(_.trim))
      explicit match
        case Some("") => None // config/env 显式空 = 关门户 → localhost（开发态）
        case Some(base) => Some(withDeviceParam(base, deviceId))
        case None => Some(withDeviceParam(defaultPortalUrl, deviceId))

  /**
   * base + `?device=<id>`（或 `&`，当 base 已带 query）；deviceId 空 ⇒ base 原样。
   * 编码口径同 RestApiCtx.encSeg 先例：URLEncoder 后把 `+` 归一 `%20`
   * （form-urlencoded 的 `+` 在通用 URL 解码面会碎）。
   */
  def withDeviceParam(base: String, deviceId: Option[String]): String =
    deviceId
      .map(_.trim)
      .filter(_.nonEmpty)
      .fold(base) { id =>
        val enc = URLEncoder.encode(id, StandardCharsets.UTF_8).replace("+", "%20")
        val sep = if base.contains("?") then "&" else "?"
        s"$base${sep}device=$enc"
      }

  // ── live 面（读真 env + 真 config）───────────────────────────────────────

  private def livePortalEnv: Option[String] = Branding.env(PortalUrlEnv.stripPrefix("NEBFLOW_"))
  private def liveOpenUiEnv: Option[String] = Branding.env(OpenUiEnv.stripPrefix("NEBFLOW_"))

  /** Live 解析：`Some(portalUrl)` = 开门户；None = 回落 localhost。 */
  def openUrl(deviceId: Option[String]): IO[Option[String]] =
    NeblinkConfig.load.map(c => decide(c.portalUrl, livePortalEnv, liveOpenUiEnv, deviceId))

  /**
   * Resolve the website portal, or establish a local browser session.
   * Configuration/identity read failures leave local access available.
   */
  def startupUrl(deviceId: IO[Option[String]], localUrl: String, authenticateLocal: Boolean = true): IO[String] =
    deviceId
      .flatMap(id => openUrl(id))
      .handleError { _ => None }
      .flatMap {
        case Some(portal) => IO.pure(portal)
        case None if authenticateLocal => LocalConsoleUrl.authenticated(localUrl)
        case None => IO.pure(localUrl)
      }

  private val logger = NebflowLogger.forName("nebflow.gateway.PortalUrl")

  /** Focus uses only the persisted identity; never mint an identity on relaunch. */
  def focusUrl(localUrl: String, authenticateLocal: Boolean = true): IO[String] =
    startupUrl(IO.blocking(DeviceIdentity.readDeviceIdOnly), localUrl, authenticateLocal)

  private[gateway] def isLoopbackUrl(url: String): Boolean =
    try
      val uri = URI.create(url)
      val host = Option(uri.getHost).map(_.toLowerCase)
      Option(uri.getScheme).exists(_.equalsIgnoreCase("http")) &&
      host.exists(h => h == "127.0.0.1" || h == "localhost" || h == "::1" || h == "[::1]")
    catch case _: IllegalArgumentException => false

  private[gateway] def probePortalReachable(portalUrl: String, timeoutMs: Int = 2500): IO[Boolean] =
    IO.blocking {
      val ms = timeoutMs.max(200)
      // 打开构造经统一出站网络层（阶段 3 第三批收编）：System 形（无参 openConnection）
      // ＋ms/ms 超时逐字承接；方法/重定向跟随/响应码消费留腿。
      val conn = HttpFaces
        .urlConnection(HttpFaces.UrlConnRequest(URI.create(portalUrl).toURL, Some(ms.millis), Some(ms.millis)))
        .asInstanceOf[HttpURLConnection]
      try
        conn.setRequestMethod("GET")
        conn.setInstanceFollowRedirects(true)
        val code = conn.getResponseCode
        code >= 200 && code < 400
      finally
        conn.disconnect()
    }.handleError(_ => false)

  /**
   * 本机打开控制台兜底解析：当 `localUrl` 为本机环回地址且门户探测失败（超时/不可达/4xx/5xx）时，
   * 自动回退到本地直达 URL（`http://127.0.0.1:<port>/?ticket=...`）。
   * 远端/手机端接入不经此方法，原有门户与隧道鉴权路径完全不变。
   */
  def startupUrlWithFallback(
    deviceId: IO[Option[String]],
    localUrl: String,
    authenticateLocal: Boolean = true,
    fallbackEnabled: Boolean = Defaults.LocalConsolePortalFallback,
    probePortal: String => IO[Boolean] = u => probePortalReachable(u)
  ): IO[String] =
    deviceId
      .flatMap(id => openUrl(id))
      .handleError { _ => None }
      .flatMap {
        case Some(portal) if fallbackEnabled && isLoopbackUrl(localUrl) =>
          probePortal(portal).flatMap {
            case true => IO.pure(portal)
            case false =>
              val portalHost = scala.util.Try(Option(URI.create(portal).getHost)).toOption.flatten.getOrElse("-")
              logger.warn(
                s"[door] portal unreachable for local launch (host=$portalHost); falling back to local console"
              ) *> (if authenticateLocal then LocalConsoleUrl.authenticated(localUrl) else IO.pure(localUrl))
          }
        case Some(portal) => IO.pure(portal)
        case None if authenticateLocal => LocalConsoleUrl.authenticated(localUrl)
        case None => IO.pure(localUrl)
      }

  /** Focus 入口同口径兜底：仅读已落盘身份，门户不可达时自动回退本地直达 URL。 */
  def focusUrlWithFallback(
    localUrl: String,
    authenticateLocal: Boolean = true,
    fallbackEnabled: Boolean = Defaults.LocalConsolePortalFallback,
    probePortal: String => IO[Boolean] = u => probePortalReachable(u)
  ): IO[String] =
    startupUrlWithFallback(
      IO.blocking(DeviceIdentity.readDeviceIdOnly),
      localUrl,
      authenticateLocal,
      fallbackEnabled,
      probePortal
    )

end PortalUrl
