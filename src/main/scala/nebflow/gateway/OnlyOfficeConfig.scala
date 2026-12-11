package nebflow.gateway

import io.circe.syntax.*
import io.circe.{Json, parser}
import nebflow.shared.{Branding, Config}

import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.{MessageDigest, SecureRandom}
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Local OnlyOffice Document Server configuration, origin/SSRF guards,
 * HS256 JWT helpers, and short-lived HMAC-signed file/callback tokens.
 *
 * Security invariants:
 *   1. OnlyOffice origin is strictly restricted to local loopback hosts
 *      (`127.0.0.1`, `localhost`, `[::1]`) — external domains are never
 *      probed or whitelisted in `StaticRoutes` CSP.
 *   2. `/api/nf-office/onlyoffice/file` and `/callback` never accept raw
 *      filesystem paths from query params; paths come exclusively from
 *      HMAC-signed tokens bound to `(realPath, purpose, expMs)` AND are
 *      re-checked against [[NfFilePolicy.nfFileVerdictTolerant]].
 *   3. Callback download URLs are restricted to the configured local
 *      OnlyOffice origin or local/Docker-bridge loopback hosts.
 */
object OnlyOfficeConfig:

  val DefaultPort: Int = 8080
  val DefaultUrl: String = s"http://127.0.0.1:$DefaultPort"
  val DefaultTokenTtlMs: Long = 2L * 60L * 60L * 1000L // 2 hours

  private val LoopbackHosts: Set[String] = Set("127.0.0.1", "localhost", "::1", "[::1]")
  private val AllowedDownloadHosts: Set[String] = LoopbackHosts + "host.docker.internal"

  final case class Settings(
    enabled: Boolean,
    configuredOrigin: Option[String],
    effectiveOrigin: String,
    jwtSecret: Option[String],
    callbackBaseUrl: Option[String],
    rawConfiguredUrlInvalid: Boolean = false
  )

  private def propOrEnv(propSuffix: String, envSuffix: String): Option[String] =
    sys.props
      .get(s"${Branding.lowerName}.$propSuffix")
      .orElse(sys.props.get(s"nebflow.$propSuffix"))
      .orElse(Branding.env(envSuffix))
      .orElse(sys.env.get(s"NEBFLOW_$envSuffix"))
      .map(_.trim)
      .filter(_.nonEmpty)

  private def parseBool(raw: String): Option[Boolean] =
    raw.trim.toLowerCase match
      case "1" | "true" | "yes" | "on" => Some(true)
      case "0" | "false" | "no" | "off" => Some(false)
      case _ => None

  /** Strictly validate and normalize a local loopback origin (`http(s)://127.0.0.1|localhost|[::1][:port]`). */
  def sanitizeLocalOrigin(raw: String): Option[String] =
    val trimmed = raw.trim
    if trimmed.isEmpty then None
    else
      try
        val uri = URI.create(trimmed)
        val scheme = Option(uri.getScheme).map(_.toLowerCase).getOrElse("")
        val host = Option(uri.getHost).map(_.toLowerCase).getOrElse("")
        val path = Option(uri.getRawPath).getOrElse("")
        val hasExtra = uri.getRawUserInfo != null || uri.getRawQuery != null || uri.getRawFragment != null
        if !Set("http", "https").contains(scheme) then None
        else if !LoopbackHosts.contains(host) then None
        else if hasExtra || (path.nonEmpty && path != "/") then None
        else
          val formattedHost = if host == "::1" then "[::1]" else host
          val portPart = if uri.getPort > 0 then s":${uri.getPort}" else ""
          Some(s"$scheme://$formattedHost$portPart")
      catch case _: Throwable => None

  /** Validate callback download URL against configured origin + local/Docker-bridge hosts (anti-SSRF). */
  def isAllowedDownloadUrl(raw: String, effectiveOrigin: String): Boolean =
    val trimmed = raw.trim
    if trimmed.isEmpty then false
    else
      try
        val uri = URI.create(trimmed)
        val scheme = Option(uri.getScheme).map(_.toLowerCase).getOrElse("")
        val host = Option(uri.getHost).map(_.toLowerCase).getOrElse("")
        if !Set("http", "https").contains(scheme) || host.isEmpty then false
        else if uri.getRawUserInfo != null then false
        else
          val formattedHost = if host == "::1" then "[::1]" else host
          val portPart = if uri.getPort > 0 then s":${uri.getPort}" else ""
          val origin = s"$scheme://$formattedHost$portPart"
          origin == effectiveOrigin || AllowedDownloadHosts.contains(host)
      catch case _: Throwable => false

  private def readFromConfigJson(): (Option[Boolean], Option[String], Option[Int], Option[String], Option[String]) =
    try
      Config.readConfigJson() match
        case None => (None, None, None, None, None)
        case Some(json) =>
          val oo = json.hcursor.downField("onlyoffice")
          val enabled = oo
            .get[Boolean]("enabled")
            .toOption
            .orElse(oo.get[String]("enabled").toOption.flatMap(parseBool))
          val url = oo.get[String]("url").toOption.map(_.trim).filter(_.nonEmpty)
          val port = oo.get[Int]("port").toOption.filter(p => p > 0 && p <= 65535)
          val jwtSecret = oo.get[String]("jwtSecret").toOption.map(_.trim).filter(_.nonEmpty)
          val callbackBase = oo.get[String]("callbackBaseUrl").toOption.map(_.trim).filter(_.nonEmpty)
          (enabled, url, port, jwtSecret, callbackBase)
    catch case _: Throwable => (None, None, None, None, None)

  /** Load current OnlyOffice settings (props/env override `nebflow.json`). */
  def current(): Settings =
    val (cfgEnabled, cfgUrl, cfgPort, cfgJwt, cfgCbBase) = readFromConfigJson()

    val enabled = propOrEnv("onlyoffice.enabled", "ONLYOFFICE_ENABLED")
      .flatMap(parseBool)
      .orElse(cfgEnabled)
      .getOrElse(true)

    val rawUrlOpt = propOrEnv("onlyoffice.url", "ONLYOFFICE_URL")
      .orElse(cfgUrl)
      .orElse(
        propOrEnv("onlyoffice.port", "ONLYOFFICE_PORT")
          .flatMap(s => scala.util.Try(s.toInt).toOption)
          .orElse(cfgPort)
          .filter(p => p > 0 && p <= 65535)
          .map(p => s"http://127.0.0.1:$p")
      )

    val sanitizedOpt = rawUrlOpt.flatMap(sanitizeLocalOrigin)
    val rawInvalid = rawUrlOpt.isDefined && sanitizedOpt.isEmpty

    val jwtSecret = propOrEnv("onlyoffice.jwtSecret", "ONLYOFFICE_JWT_SECRET").orElse(cfgJwt)
    val callbackBase = propOrEnv("onlyoffice.callbackBaseUrl", "ONLYOFFICE_CALLBACK_BASE_URL").orElse(cfgCbBase)

    Settings(
      enabled = enabled,
      configuredOrigin = sanitizedOpt,
      effectiveOrigin = sanitizedOpt.getOrElse(DefaultUrl),
      jwtSecret = jwtSecret,
      callbackBaseUrl = callbackBase.map(_.stripSuffix("/")),
      rawConfiguredUrlInvalid = rawInvalid
    )

  /**
   * Local OnlyOffice origin to allow in `StaticRoutes` CSP (`frame-src` / `script-src`).
   * Returns `None` unless OnlyOffice is enabled AND explicitly configured with a valid local origin.
   */
  def configuredCspOrigin: Option[String] =
    val s = current()
    if s.enabled then s.configuredOrigin else None

  // ── HS256 JWT & Signed File/Callback Token ──────────────────────────────

  private val b64Enc = Base64.getUrlEncoder.withoutPadding()
  private val b64Dec = Base64.getUrlDecoder

  private def hmacSha256(key: Array[Byte], data: Array[Byte]): Array[Byte] =
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(new SecretKeySpec(key, "HmacSHA256"))
    mac.doFinal(data)

  private def b64UrlEncode(bytes: Array[Byte]): String = b64Enc.encodeToString(bytes)
  private def b64UrlEncodeStr(s: String): String = b64UrlEncode(s.getBytes(StandardCharsets.UTF_8))

  private def b64UrlDecodeStr(s: String): Either[String, String] =
    try Right(new String(b64Dec.decode(s), StandardCharsets.UTF_8))
    catch case _: Throwable => Left("invalid-base64")

  object Jwt:
    private val HeaderB64: String = b64UrlEncodeStr("""{"alg":"HS256","typ":"JWT"}""")

    def sign(payload: Json, secret: String): String =
      val payloadB64 = b64UrlEncodeStr(payload.noSpaces)
      val signingInput = s"$HeaderB64.$payloadB64"
      val sig = hmacSha256(secret.getBytes(StandardCharsets.UTF_8), signingInput.getBytes(StandardCharsets.UTF_8))
      s"$signingInput.${b64UrlEncode(sig)}"

    def verify(token: String, secret: String): Either[String, Json] =
      val parts = token.trim.split("\\.")
      if parts.length != 3 then Left("malformed-jwt")
      else
        val signingInput = s"${parts(0)}.${parts(1)}"
        val expectedSig =
          hmacSha256(secret.getBytes(StandardCharsets.UTF_8), signingInput.getBytes(StandardCharsets.UTF_8))
        val actualSigTry = scala.util.Try(b64Dec.decode(parts(2))).toEither
        actualSigTry match
          case Left(_) => Left("invalid-jwt-signature")
          case Right(actualSig) =>
            if !MessageDigest.isEqual(expectedSig, actualSig) then Left("invalid-jwt-signature")
            else
              b64UrlDecodeStr(parts(1)).flatMap { rawJson =>
                parser.parse(rawJson).left.map(_ => "invalid-jwt-payload")
              }

  final class TokenSigner(secretBytes: Array[Byte]):

    def issue(
      realPath: String,
      purpose: String,
      ttlMs: Long = DefaultTokenTtlMs,
      nowMs: Long = System.currentTimeMillis()
    ): String =
      val expMs = nowMs + math.max(1000L, ttlMs)
      val nonce =
        val buf = new Array[Byte](12)
        TokenSigner.rng.nextBytes(buf)
        b64UrlEncode(buf)
      val payload = Json.obj(
        "p" := realPath,
        "u" := purpose,
        "e" := expMs,
        "n" := nonce
      )
      val payloadB64 = b64UrlEncodeStr(payload.noSpaces)
      val sig = hmacSha256(secretBytes, payloadB64.getBytes(StandardCharsets.UTF_8))
      s"$payloadB64.${b64UrlEncode(sig)}"

    def verify(
      token: String,
      expectedPurpose: String,
      nowMs: Long = System.currentTimeMillis()
    ): Either[String, String] =
      val parts = token.trim.split("\\.")
      if parts.length != 2 then Left("invalid-token")
      else
        val payloadB64 = parts(0)
        val expectedSig = hmacSha256(secretBytes, payloadB64.getBytes(StandardCharsets.UTF_8))
        val actualSigTry = scala.util.Try(b64Dec.decode(parts(1))).toEither
        actualSigTry match
          case Left(_) => Left("invalid-token")
          case Right(actualSig) =>
            if !MessageDigest.isEqual(expectedSig, actualSig) then Left("invalid-token")
            else
              b64UrlDecodeStr(payloadB64)
                .flatMap(raw => parser.parse(raw).left.map(_ => "invalid-token"))
                .flatMap { json =>
                  val c = json.hcursor
                  for
                    path <- c.get[String]("p").left.map(_ => "invalid-token")
                    purpose <- c.get[String]("u").left.map(_ => "invalid-token")
                    expMs <- c.get[Long]("e").left.map(_ => "invalid-token")
                    _ <- Either.cond(purpose == expectedPurpose, (), "purpose-mismatch")
                    _ <- Either.cond(nowMs < expMs, (), "expired-token")
                  yield path
                }

  object TokenSigner:
    private val rng = new SecureRandom()

    def ephemeral(): TokenSigner =
      val key = new Array[Byte](32)
      rng.nextBytes(key)
      new TokenSigner(key)

  /** Process-wide ephemeral signer for OnlyOffice file/callback tokens. */
  lazy val defaultSigner: TokenSigner = TokenSigner.ephemeral()

end OnlyOfficeConfig
