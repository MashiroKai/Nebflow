package nebflow.gateway

import cats.effect.{Deferred, IO}
import io.circe.syntax.*
import io.circe.{Encoder, Json}
import nebflow.gateway.ExternalOpenPolicy as P
import nebflow.gateway.ExternalOpenPolicy.Refusal
import nebflow.net.SocketFaces

import java.io.{BufferedInputStream, ByteArrayOutputStream, InputStream}
import java.net.{InetAddress, SocketTimeoutException, URI}
import java.nio.charset.{Charset, StandardCharsets}
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

import scala.util.matching.Regex

/**
 * Link Layer v0.1: server-side OG metadata unfurl service.
 *
 * Core anti-hallucination rule: the model only outputs URLs; title/description/
 * favicon/thumbnail are injected solely by server-side OG unfurling.
 *
 * Security & reliability:
 *   - Strict SSRF guard via [[ExternalOpenPolicy.gateUrl]] + [[SocketFaces.dialJudged]]
 *     (blocks loopback, private, link-local / cloud metadata, non-http(s) schemes,
 *     DNS rebinding, and re-gates every redirect hop).
 *   - Bounded body read (256 KiB) & bounded timeouts.
 *   - TTL cache + single-flight deduplication to prevent duplicate fetches & stampedes.
 *   - Honest degradation: 404 / timeout / SSRF-blocked / fetch error returns
 *     `status = "pending_verify"` ("待验证") while preserving the original URL.
 */
object LinkUnfurlService:

  val StatusOk: String = "ok"
  val StatusPendingVerify: String = "pending_verify"

  val MaxUnfurlBytes: Int = 256 * 1024
  val ConnectTimeoutMs: Int = 5000
  val ReadTimeoutMs: Int = 8000
  val TotalDeadlineMs: Long = 10000L
  val PositiveCacheTtlMs: Long = 15L * 60 * 1000
  val NegativeCacheTtlMs: Long = 2L * 60 * 1000
  val TransientNegativeCacheTtlMs: Long = 30L * 1000

  val TransientFailureReasons: Set[String] =
    Set("timeout", "fetch-failed", "http-429", "http-502", "http-503", "http-504")
  val MaxCacheEntries: Int = 1024

  final case class UnfurlResult(
    url: String,
    finalUrl: String,
    domain: String,
    status: String,
    reason: Option[String] = None,
    title: Option[String] = None,
    description: Option[String] = None,
    image: Option[String] = None,
    favicon: Option[String] = None,
    siteName: Option[String] = None,
    fetchedAt: Long = 0L
  )

  object UnfurlResult:

    given Encoder[UnfurlResult] = Encoder.instance { r =>
      Json.obj(
        "url" -> r.url.asJson,
        "finalUrl" -> r.finalUrl.asJson,
        "domain" -> r.domain.asJson,
        "status" -> r.status.asJson,
        "reason" -> r.reason.asJson,
        "title" -> r.title.asJson,
        "description" -> r.description.asJson,
        "image" -> r.image.asJson,
        "favicon" -> r.favicon.asJson,
        "siteName" -> r.siteName.asJson,
        "fetchedAt" -> r.fetchedAt.asJson
      )
    }

  private final case class CacheEntry(result: UnfurlResult, expiresAt: Long)

  private enum Hop:
    case Redirect(to: URI)
    case Done(finalUri: URI, status: Int, contentType: String, body: Array[Byte])

  final class Instance(
    resolve: String => List[InetAddress] = P.resolveHost,
    now: () => Long = () => System.currentTimeMillis(),
    gate: ExternalFetch.Gate = null
  ):
    private val cache = new ConcurrentHashMap[String, CacheEntry]()
    private val inFlight = new ConcurrentHashMap[String, Deferred[IO, UnfurlResult]]()

    def clearCache(): Unit = cache.clear()

    def unfurl(rawUrl: String): IO[UnfurlResult] = unfurl(rawUrl, refresh = false)

    def unfurl(rawUrl: String, refresh: Boolean): IO[UnfurlResult] =
      val normalized = Option(rawUrl).getOrElse("").trim
      val ts = now()
      val cachedOpt = if refresh then None else Option(cache.get(normalized))
      cachedOpt match
        case Some(entry) if entry.expiresAt > ts =>
          IO.pure(entry.result)
        case _ =>
          cache.remove(normalized)
          Deferred[IO, UnfurlResult].flatMap { fresh =>
            val existing = inFlight.putIfAbsent(normalized, fresh)
            if existing != null then existing.get
            else
              fetchAndParse(normalized).attempt
                .flatMap {
                  case Right(res) =>
                    putCache(normalized, res)
                    fresh.complete(res).attempt.void *> IO.delay(inFlight.remove(normalized, fresh)).void.as(res)
                  case Left(err) =>
                    val fallback = pendingResult(normalized, "fetch-failed", now())
                    putCache(normalized, fallback)
                    fresh
                      .complete(fallback)
                      .attempt
                      .void *> IO.delay(inFlight.remove(normalized, fresh)).void.as(fallback)
                }
          }

    private def putCache(key: String, res: UnfurlResult): Unit =
      if cache.size() >= MaxCacheEntries then
        val it = cache.entrySet().iterator()
        val t = now()
        var removed = 0
        while it.hasNext && removed < 128 do
          val e = it.next()
          if e.getValue.expiresAt <= t || removed < 32 then
            it.remove()
            removed += 1
      val ttl =
        if res.status == StatusOk then PositiveCacheTtlMs
        else if res.reason.exists(TransientFailureReasons.contains) then TransientNegativeCacheTtlMs
        else NegativeCacheTtlMs
      cache.put(key, CacheEntry(res, now() + ttl))

    private def fetchAndParse(rawUrl: String): IO[UnfurlResult] =
      val startUri: Either[Refusal, URI] =
        try Right(new URI(rawUrl))
        catch case _: Throwable => Left(Refusal(400, "url-malformed", "invalid URL"))

      startUri match
        case Left(ref) =>
          IO.pure(pendingResult(rawUrl, ref.reason, now()))
        case Right(uri) =>
          val gateFn: ExternalFetch.Gate =
            if gate != null then gate else u => P.gateUrl(u.toString, resolve)
          val deadline = now() + TotalDeadlineMs

          def hop(current: URI, hopsLeft: Int): IO[UnfurlResult] =
            gateFn(current) match
              case Left(refusal) =>
                val reason = if refusal.reason.startsWith("url-") then s"ssrf-${refusal.reason}" else refusal.reason
                IO.pure(pendingResult(rawUrl, reason, now()))
              case Right((judged, host, addrs)) =>
                IO.blocking(fetchWithAddressFallback(judged, host, addrs.take(3), deadline)).attempt.flatMap {
                  case Left(err) =>
                    val reason = err match
                      case _: SocketTimeoutException => "timeout"
                      case e if Option(e.getMessage).exists(_.contains("timeout")) => "timeout"
                      case _ => "fetch-failed"
                    IO.pure(pendingResult(rawUrl, reason, now()))
                  case Right(Hop.Redirect(to)) =>
                    if hopsLeft <= 0 then IO.pure(pendingResult(rawUrl, "too-many-redirects", now()))
                    else
                      val nextOpt =
                        try Some(if Option(to.getScheme).exists(_.nonEmpty) then to else current.resolve(to))
                        catch case _: Throwable => None
                      nextOpt match
                        case Some(nextUri) => hop(nextUri, hopsLeft - 1)
                        case None => IO.pure(pendingResult(rawUrl, "bad-redirect", now()))
                  case Right(Hop.Done(finalUri, status, contentType, body)) =>
                    if status < 200 || status >= 300 then IO.pure(pendingResult(rawUrl, s"http-$status", now()))
                    else resolveResultWithFaviconFallback(rawUrl, finalUri, contentType, body, gateFn, deadline)
                }

          hop(uri, P.MaxRedirects)

    /**
     * Favicon 3-tier chain:
     *   1. Site `<link rel>` icon (multi-icon >=32px preferred) or `/favicon.ico` (probed)
     *   2. Google S2 fallback (`https://www.google.com/s2/favicons?domain=<host>&sz=64`;
     *      301 -> `t3.gstatic.com/faviconV2`, both public hosts permitted by ExternalOpenPolicy)
     *      Note privacy trade-off: target domain is sent to Google when site lacks its own icon.
     *   3. Frontend `<img>` `onerror` letter fallback.
     */
    private def resolveResultWithFaviconFallback(
      rawUrl: String,
      finalUri: URI,
      contentType: String,
      body: Array[Byte],
      gateFn: ExternalFetch.Gate,
      deadline: Long
    ): IO[UnfurlResult] =
      val initial = buildSuccessResult(rawUrl, finalUri, contentType, body, now())
      if initial.favicon.isDefined then IO.pure(initial)
      else
        val defaultFav = defaultFaviconUrl(finalUri)
        val probeIo: IO[Option[String]] = defaultFav match
          case None => IO.pure(None)
          case Some(favUrl) =>
            probeFaviconExists(favUrl, gateFn, deadline).map(ok => if ok then Some(favUrl) else None)
        probeIo.map { probed =>
          val resolvedFav = probed.orElse(googleS2FaviconUrl(finalUri))
          initial.copy(favicon = resolvedFav)
        }

    private def probeFaviconExists(
      rawFavUrl: String,
      gateFn: ExternalFetch.Gate,
      deadline: Long
    ): IO[Boolean] =
      val startOpt =
        try Some(new URI(rawFavUrl))
        catch case _: Throwable => None
      startOpt match
        case None => IO.pure(false)
        case Some(uri) =>
          def hop(current: URI, hopsLeft: Int): IO[Boolean] =
            gateFn(current) match
              case Left(_) => IO.pure(false)
              case Right((judged, host, addrs)) =>
                IO.blocking(probeOnce(judged, host, addrs.head, deadline)).attempt.flatMap {
                  case Left(_) => IO.pure(false)
                  case Right(Left(to)) =>
                    if hopsLeft <= 0 then IO.pure(false)
                    else
                      val nextOpt =
                        try Some(if Option(to.getScheme).exists(_.nonEmpty) then to else current.resolve(to))
                        catch case _: Throwable => None
                      nextOpt match
                        case Some(nextUri) => hop(nextUri, hopsLeft - 1)
                        case None => IO.pure(false)
                  case Right(Right((status, ct))) =>
                    val lowerCt = ct.toLowerCase(Locale.ROOT)
                    val looksImage = lowerCt.startsWith("image/") || lowerCt.contains("octet-stream") || lowerCt.isEmpty
                    IO.pure(status >= 200 && status < 300 && looksImage)
                }
          hop(uri, P.MaxRedirects)

    private def probeOnce(
      uri: URI,
      host: String,
      addr: InetAddress,
      deadline: Long
    ): Either[URI, (Int, String)] =
      val scheme = Option(uri.getScheme).map(_.toLowerCase(Locale.ROOT)).getOrElse("http")
      val defaultPort = if scheme == "https" then 443 else 80
      val port = if uri.getPort > 0 then uri.getPort else defaultPort
      val remainingMs = math.max(500L, math.min(2500L, deadline - now())).toInt
      val socket =
        SocketFaces.dialJudged(scheme, host, addr, port, math.min(ConnectTimeoutMs, remainingMs), remainingMs)
      try
        val out = socket.getOutputStream
        val in = new BufferedInputStream(socket.getInputStream)
        out.write(requestBytes(uri, host, port, defaultPort))
        out.flush()
        val (status, headers) = readHead(in)
        if status >= 300 && status < 400 then
          headers.get("location").filter(_.nonEmpty) match
            case Some(loc) => Left(new URI(loc))
            case None => Right((status, ""))
        else Right((status, headers.getOrElse("content-type", "")))
      finally
        try socket.close()
        catch case _: Throwable => ()

    private def fetchWithAddressFallback(
      uri: URI,
      host: String,
      addrs: List[InetAddress],
      deadline: Long
    ): Hop =
      val candidates = if addrs.size == 1 then addrs ++ addrs else addrs
      @annotation.tailrec
      def loop(rem: List[InetAddress], lastErr: Option[Throwable]): Hop = rem match
        case Nil =>
          throw lastErr.getOrElse(new RuntimeException("no resolved address"))
        case addr :: tail =>
          lastErr match
            case Some(err) if deadline - now() <= 1500L => throw err
            case _ =>
              scala.util.Try(fetchOnce(uri, host, addr, deadline)) match
                case scala.util.Success(hop) => hop
                case scala.util.Failure(e) =>
                  if tail.isEmpty then throw e
                  else loop(tail, Some(e))
      loop(candidates, None)

    private def fetchOnce(
      uri: URI,
      host: String,
      addr: InetAddress,
      deadline: Long
    ): Hop =
      val scheme = Option(uri.getScheme).map(_.toLowerCase(Locale.ROOT)).getOrElse("http")
      val defaultPort = if scheme == "https" then 443 else 80
      val port = if uri.getPort > 0 then uri.getPort else defaultPort
      val remainingMs = math.max(500L, deadline - now()).toInt
      val readTimeout = math.min(ReadTimeoutMs, remainingMs)
      val socket = SocketFaces.dialJudged(scheme, host, addr, port, ConnectTimeoutMs, readTimeout)
      try
        val out = socket.getOutputStream
        val in = new BufferedInputStream(socket.getInputStream)
        out.write(requestBytes(uri, host, port, defaultPort))
        out.flush()
        val (status, headers) = readHead(in)
        if status >= 300 && status < 400 then
          headers.get("location").filter(_.nonEmpty) match
            case Some(loc) => Hop.Redirect(new URI(loc))
            case None => Hop.Done(uri, status, "", Array.emptyByteArray)
        else if status < 200 || status >= 300 then
          Hop.Done(uri, status, headers.getOrElse("content-type", ""), Array.emptyByteArray)
        else
          val ct = headers.getOrElse("content-type", "")
          val body =
            if isLikelyHtml(ct) then readBoundedBody(headers, in, MaxUnfurlBytes, deadline)
            else Array.emptyByteArray
          Hop.Done(uri, status, ct, body)
      finally
        try socket.close()
        catch case _: Throwable => ()

  end Instance

  val defaultInstance: Instance = new Instance()

  def unfurl(rawUrl: String): IO[UnfurlResult] = defaultInstance.unfurl(rawUrl)

  def unfurl(rawUrl: String, refresh: Boolean): IO[UnfurlResult] = defaultInstance.unfurl(rawUrl, refresh)

  private def pendingResult(rawUrl: String, reason: String, ts: Long): UnfurlResult =
    UnfurlResult(
      url = rawUrl,
      finalUrl = rawUrl,
      domain = extractDomain(rawUrl),
      status = StatusPendingVerify,
      reason = Some(reason),
      fetchedAt = ts
    )

  private def buildSuccessResult(
    rawUrl: String,
    finalUri: URI,
    contentType: String,
    body: Array[Byte],
    ts: Long
  ): UnfurlResult =
    val finalStr = finalUri.toString
    val domain = extractDomain(finalStr)
    if body.isEmpty || !isLikelyHtml(contentType) then
      val fallbackTitle = Option(finalUri.getPath).map(_.split('/').lastOption.getOrElse("")).filter(_.nonEmpty)
      UnfurlResult(
        url = rawUrl,
        finalUrl = finalStr,
        domain = domain,
        status = StatusOk,
        title = fallbackTitle.orElse(Some(domain)),
        favicon = None,
        fetchedAt = ts
      )
    else
      val charset = detectCharset(contentType, body)
      val html = new String(body, charset)
      val meta = parseHtmlMeta(html, finalUri)
      UnfurlResult(
        url = rawUrl,
        finalUrl = finalStr,
        domain = domain,
        status = StatusOk,
        title = meta.title.orElse(Some(domain)),
        description = meta.description,
        image = meta.image,
        favicon = meta.favicon,
        siteName = meta.siteName,
        fetchedAt = ts
      )

  private def isLikelyHtml(contentType: String): Boolean =
    val lower = contentType.toLowerCase(Locale.ROOT)
    lower.isEmpty || lower.contains("text/html") || lower.contains("application/xhtml+xml")

  private[gateway] def extractDomain(rawUrl: String): String =
    try
      val u = new URI(rawUrl.trim)
      val host = Option(u.getHost).getOrElse("").toLowerCase(Locale.ROOT)
      if host.startsWith("www.") && host.length > 4 then host.substring(4) else host
    catch case _: Throwable => ""

  private def defaultFaviconUrl(uri: URI): Option[String] =
    for
      scheme <- Option(uri.getScheme).map(_.toLowerCase(Locale.ROOT)) if scheme == "http" || scheme == "https"
      host <- Option(uri.getHost) if host.nonEmpty
    yield
      val portPart = if uri.getPort > 0 then s":${uri.getPort}" else ""
      s"$scheme://$host$portPart/favicon.ico"

  /**
   * Google S2 favicon service fallback (sz=64).
   * Note on privacy trade-off: when a site neither declares `<link rel=...icon>`
   * nor serves `/favicon.ico`, the target host is sent to `www.google.com`
   * (which 301-redirects to `t3.gstatic.com/faviconV2`, both allowed by
   * ExternalOpenPolicy / `/api/link/img`).
   */
  private[gateway] def googleS2FaviconUrl(uri: URI): Option[String] =
    Option(uri.getHost).map(_.trim).filter(_.nonEmpty).map { host =>
      val encoded = java.net.URLEncoder.encode(host, StandardCharsets.UTF_8)
      s"https://www.google.com/s2/favicons?domain=$encoded&sz=64"
    }

  // ── HTML <head> Metadata Parser ────────────────────────────────────────

  final case class ParsedMeta(
    title: Option[String],
    description: Option[String],
    image: Option[String],
    favicon: Option[String],
    siteName: Option[String]
  )

  private final case class IconCandidate(url: String, tier: Int, sizePx: Int, order: Int)

  private val ReMetaTag: Regex = "(?is)<meta\\b([^>]*)/?>".r
  private val ReLinkTag: Regex = "(?is)<link\\b([^>]*)/?>".r
  private val ReTitleTag: Regex = "(?is)<title\\b[^>]*>([\\s\\S]*?)</title>".r
  private val ReAttr: Regex = """(?is)([a-zA-Z_:.-]+)\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s"'=<>`]+))""".r
  private val ReCharsetHeader: Regex = """(?i)charset\s*=\s*"?([A-Za-z0-9._-]+)"?""".r
  private val ReMetaCharset: Regex = """(?is)<meta\b[^>]*charset\s*=\s*["']?([A-Za-z0-9._-]+)["']?""".r
  private val ReIconSize: Regex = """(\d+)x(\d+)""".r

  private def parseIconSizePx(sizesAttr: Option[String], typeAttr: Option[String]): (Boolean, Int) =
    val isSvg = typeAttr.exists(_.toLowerCase(Locale.ROOT).contains("image/svg+xml"))
    val sizesLower = sizesAttr.map(_.toLowerCase(Locale.ROOT).trim).getOrElse("")
    if sizesLower == "any" || isSvg then (true, 128)
    else
      val dims = ReIconSize
        .findAllMatchIn(sizesLower)
        .flatMap { m =>
          for
            w <- m.group(1).toIntOption
            h <- m.group(2).toIntOption
          yield math.max(w, h)
        }
        .toList
      if dims.nonEmpty then (true, dims.max)
      else (false, 0)

  private[gateway] def parseHtmlMeta(html: String, baseUri: URI): ParsedMeta =
    // Focus on <head> if present to avoid scanning huge body content
    val headEnd = html.toLowerCase(Locale.ROOT).indexOf("</head>")
    val headSlice = if headEnd > 0 then html.substring(0, math.min(headEnd + 7, html.length)) else html.take(65536)

    var ogTitle: Option[String] = None
    var twTitle: Option[String] = None
    var ogDesc: Option[String] = None
    var twDesc: Option[String] = None
    var metaDesc: Option[String] = None
    var ogImage: Option[String] = None
    var ogImageSecure: Option[String] = None
    var twImage: Option[String] = None
    var linkImageSrc: Option[String] = None
    var ogSiteName: Option[String] = None
    val iconCandidates = List.newBuilder[IconCandidate]
    var iconOrder = 0

    ReMetaTag.findAllMatchIn(headSlice).foreach { m =>
      val attrs = parseAttrs(m.group(1))
      val key = attrs.get("property").orElse(attrs.get("name")).map(_.toLowerCase(Locale.ROOT)).getOrElse("")
      val content = attrs.get("content").map(cleanText).filter(_.nonEmpty)
      (key, content) match
        case ("og:title", Some(v)) if ogTitle.isEmpty => ogTitle = Some(v)
        case ("twitter:title", Some(v)) if twTitle.isEmpty => twTitle = Some(v)
        case ("og:description", Some(v)) if ogDesc.isEmpty => ogDesc = Some(v)
        case ("twitter:description", Some(v)) if twDesc.isEmpty => twDesc = Some(v)
        case ("description", Some(v)) if metaDesc.isEmpty => metaDesc = Some(v)
        case ("og:image", Some(v)) if ogImage.isEmpty => ogImage = resolveHttpUrl(baseUri, v)
        case ("og:image:secure_url", Some(v)) if ogImageSecure.isEmpty => ogImageSecure = resolveHttpUrl(baseUri, v)
        case ("twitter:image", Some(v)) if twImage.isEmpty => twImage = resolveHttpUrl(baseUri, v)
        case ("og:site_name", Some(v)) if ogSiteName.isEmpty => ogSiteName = Some(v)
        case _ => ()
    }

    ReLinkTag.findAllMatchIn(headSlice).foreach { m =>
      val attrs = parseAttrs(m.group(1))
      val rel = attrs.get("rel").map(_.toLowerCase(Locale.ROOT)).getOrElse("")
      val tokens = rel.split("\\s+").toSet
      if tokens.contains("image_src") then
        attrs.get("href").map(cleanText).filter(_.nonEmpty).foreach { href =>
          if linkImageSrc.isEmpty then linkImageSrc = resolveHttpUrl(baseUri, href)
        }
      if tokens.contains("icon") || tokens.contains("apple-touch-icon") ||
        tokens.contains("apple-touch-icon-precomposed") || tokens.contains("fluid-icon")
      then
        attrs.get("href").map(cleanText).filter(_.nonEmpty).foreach { href =>
          resolveHttpUrl(baseUri, href).foreach { resolvedUrl =>
            val (hasExplicit, px) = parseIconSizePx(attrs.get("sizes"), attrs.get("type"))
            val isHighResRel = tokens.contains("fluid-icon") || tokens
              .contains("apple-touch-icon") || tokens.contains("apple-touch-icon-precomposed")
            // Tier preference (lower tier number = higher priority):
            //   0: explicit size >= 32px (or SVG / sizes="any")
            //   1: fluid-icon / apple-touch-icon without explicit < 32px
            //   2: unsized icon
            //   3: explicit size < 32px (e.g. 16x16)
            val tier =
              if hasExplicit && px >= 32 then 0
              else if isHighResRel && (!hasExplicit || px >= 32) then 1
              else if !hasExplicit then 2
              else 3
            iconCandidates += IconCandidate(resolvedUrl, tier, px, iconOrder)
            iconOrder += 1
          }
        }
    }

    val bestFavicon = iconCandidates
      .result()
      .sortBy(c => (c.tier, -c.sizePx, c.order))
      .headOption
      .map(_.url)

    val htmlTitle = ReTitleTag.findFirstMatchIn(headSlice).map(m => cleanText(m.group(1))).filter(_.nonEmpty)

    ParsedMeta(
      title = ogTitle.orElse(twTitle).orElse(htmlTitle).map(_.take(200)),
      description = ogDesc.orElse(twDesc).orElse(metaDesc).map(_.take(400)),
      image = ogImage.orElse(ogImageSecure).orElse(twImage).orElse(linkImageSrc),
      favicon = bestFavicon,
      siteName = ogSiteName.map(_.take(100))
    )

  private def parseAttrs(raw: String): Map[String, String] =
    val b = Map.newBuilder[String, String]
    ReAttr.findAllMatchIn(raw).foreach { m =>
      val k = m.group(1).toLowerCase(Locale.ROOT)
      val v = Option(m.group(2)).orElse(Option(m.group(3))).orElse(Option(m.group(4))).getOrElse("")
      b += (k -> v)
    }
    b.result()

  private def resolveHttpUrl(baseUri: URI, raw: String): Option[String] =
    try
      val resolved = baseUri.resolve(raw.trim)
      val scheme = Option(resolved.getScheme).map(_.toLowerCase(Locale.ROOT)).getOrElse("")
      if (scheme == "http" || scheme == "https") && Option(resolved.getHost).exists(_.nonEmpty) then
        Some(resolved.toString)
      else None
    catch case _: Throwable => None

  private def cleanText(s: String): String =
    decodeEntities(s).replaceAll("\\s+", " ").trim

  private def decodeEntities(s: String): String =
    val basic = s
      .replace("&amp;", "&")
      .replace("&lt;", "<")
      .replace("&gt;", ">")
      .replace("&quot;", "\"")
      .replace("&#39;", "'")
      .replace("&apos;", "'")
      .replace("&nbsp;", " ")
    val hexReplaced = """&#x([0-9a-fA-F]+);""".r.replaceAllIn(
      basic,
      m =>
        try
          val cp = Integer.parseInt(m.group(1), 16)
          java.util.regex.Matcher.quoteReplacement(new String(Character.toChars(cp)))
        catch case _: Throwable => m.matched
    )
    """&#(\d+);""".r.replaceAllIn(
      hexReplaced,
      m =>
        try
          val cp = Integer.parseInt(m.group(1), 10)
          java.util.regex.Matcher.quoteReplacement(new String(Character.toChars(cp)))
        catch case _: Throwable => m.matched
    )

  private def detectCharset(contentType: String, body: Array[Byte]): Charset =
    val fromHeader = ReCharsetHeader.findFirstMatchIn(contentType).map(_.group(1))
    val fromMeta =
      if fromHeader.isDefined then None
      else
        val probe = new String(body, 0, math.min(body.length, 4096), StandardCharsets.ISO_8859_1)
        ReMetaCharset.findFirstMatchIn(probe).map(_.group(1))
    fromHeader
      .orElse(fromMeta)
      .flatMap { name =>
        try Some(Charset.forName(name))
        catch case _: Throwable => None
      }
      .getOrElse(StandardCharsets.UTF_8)

  // ── Bounded HTTP/1.1 Reader ────────────────────────────────────────────

  private def requestBytes(uri: URI, host: String, port: Int, defaultPort: Int): Array[Byte] =
    val path = Option(uri.getRawPath).filter(_.nonEmpty).getOrElse("/")
    val query = Option(uri.getRawQuery).map(q => if q.isEmpty then "" else "?" + q).getOrElse("")
    val hostLiteral = if host.contains(":") then s"[$host]" else host
    val hostHeader = if port == defaultPort then hostLiteral else s"$hostLiteral:$port"
    val agent = s"Mozilla/5.0 (compatible; ${nebflow.shared.Branding.lowerName.capitalize}LinkUnfurl/1.0)"
    val text =
      s"GET $path$query HTTP/1.1\r\n" +
        s"Host: $hostHeader\r\n" +
        s"User-Agent: $agent\r\n" +
        "Accept: text/html,application/xhtml+xml;q=0.9,*/*;q=0.8\r\n" +
        "Accept-Language: en-US,en;q=0.9,zh-CN;q=0.8\r\n" +
        "Accept-Encoding: identity\r\n" +
        "Connection: close\r\n\r\n"
    text.getBytes(StandardCharsets.ISO_8859_1)

  private def readHead(input: InputStream): (Int, Map[String, String]) =
    val statusLine = readLine(input)
    val parts = statusLine.split(" ").filter(_.nonEmpty)
    val status = if parts.length >= 2 then parts(1).takeWhile(_.isDigit).toIntOption.getOrElse(0) else 0
    if status == 0 then throw new RuntimeException(s"malformed status line: $statusLine")
    var headers = Map.empty[String, String]
    var budget = statusLine.length
    var line = readLine(input)
    while line.nonEmpty do
      budget += line.length
      if budget > P.MaxHeaderBytes then throw new RuntimeException("headers too large")
      val idx = line.indexOf(':')
      if idx > 0 then
        val key = line.substring(0, idx).trim.toLowerCase(Locale.ROOT)
        if !headers.contains(key) then headers += key -> line.substring(idx + 1).trim
      line = readLine(input)
    (status, headers)

  private def readBoundedBody(
    headers: Map[String, String],
    input: InputStream,
    maxBytes: Int,
    deadline: Long
  ): Array[Byte] =
    val out = new ByteArrayOutputStream(math.min(maxBytes, 16384))
    var stop = false
    def append(chunk: Array[Byte], len: Int): Unit =
      if !stop && len > 0 then
        if System.currentTimeMillis() > deadline then throw new SocketTimeoutException("unfurl deadline exceeded")
        val room = maxBytes - out.size()
        if room > 0 then
          val take = math.min(room, len)
          out.write(chunk, 0, take)
          val snippet = new String(
            out.toByteArray,
            math.max(0, out.size() - 2048),
            math.min(out.size(), 2048),
            StandardCharsets.ISO_8859_1
          )
          if snippet.toLowerCase(Locale.ROOT).contains("</head>") || out.size() >= maxBytes then stop = true
        else stop = true

    val chunked = headers.get("transfer-encoding").exists(_.toLowerCase(Locale.ROOT).contains("chunked"))
    val declared = headers.get("content-length").flatMap(_.toLongOption).filter(_ >= 0)
    if chunked then readChunked(input, append, () => stop)
    else if declared.isDefined then readFixed(input, declared.get, append, () => stop)
    else readToEof(input, append, () => stop)
    out.toByteArray

  private def readChunked(input: InputStream, append: (Array[Byte], Int) => Unit, isDone: () => Boolean): Unit =
    val buf = new Array[Byte](16 * 1024)
    var more = true
    while more && !isDone() do
      val sizeLine = readLine(input)
      val hex = sizeLine.split(';').headOption.getOrElse("").trim
      val size =
        try if hex.isEmpty then -1L else java.lang.Long.parseLong(hex, 16)
        catch case _: Throwable => -1L
      if size < 0 then more = false
      else if size == 0 then more = false
      else
        var left = size
        while left > 0 && !isDone() do
          val want = math.min(left, buf.length.toLong).toInt
          val n = input.read(buf, 0, want)
          if n < 0 then
            left = 0
            more = false
          else
            append(buf, n)
            left -= n
        if more && !isDone() then readLine(input)

  private def readFixed(
    input: InputStream,
    declared: Long,
    append: (Array[Byte], Int) => Unit,
    isDone: () => Boolean
  ): Unit =
    val buf = new Array[Byte](16 * 1024)
    var left = declared
    while left > 0 && !isDone() do
      val want = math.min(left, buf.length.toLong).toInt
      val n = input.read(buf, 0, want)
      if n < 0 then left = 0
      else
        append(buf, n)
        left -= n

  private def readToEof(input: InputStream, append: (Array[Byte], Int) => Unit, isDone: () => Boolean): Unit =
    val buf = new Array[Byte](16 * 1024)
    var n = input.read(buf)
    while n >= 0 && !isDone() do
      append(buf, n)
      if !isDone() then n = input.read(buf)

  private def readLine(input: InputStream): String =
    val sb = new StringBuilder
    var b = input.read()
    while b >= 0 && b != 0x0a do
      if b != 0x0d then sb.append(b.toChar)
      b = input.read()
    if b < 0 && sb.isEmpty then throw new RuntimeException("unexpected EOF")
    sb.toString

end LinkUnfurlService
