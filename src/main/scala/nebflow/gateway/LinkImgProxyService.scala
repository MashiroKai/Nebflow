package nebflow.gateway

import cats.effect.{Deferred, IO}
import nebflow.gateway.ExternalOpenPolicy as P
import nebflow.gateway.ExternalOpenPolicy.Refusal
import nebflow.net.SocketFaces

import java.io.{BufferedInputStream, ByteArrayOutputStream, InputStream}
import java.net.{InetAddress, SocketTimeoutException, URI}
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

import scala.util.control.NoStackTrace

/**
 * Link Layer v0.1: same-origin image proxy (`/api/link/img?u=<encoded>`).
 *
 * Why proxy external favicons / `og:image` thumbnails instead of relaxing CSP:
 *   - Keeps console CSP `img-src 'self' ...` strict (zero CSP modification).
 *   - Enforces SSRF protection (loopback/private/metadata blocked, per-hop redirect
 *     re-gating, pre-judged IP dialing via [[SocketFaces.dialJudged]]).
 *   - Avoids hotlink/Referer failures, hides client IP from third-party origins,
 *     and works identically on relay / mobile clients.
 */
object LinkImgProxyService:

  val MaxImageBytes: Int = 2 * 1024 * 1024
  val ConnectTimeoutMs: Int = 5000
  val ReadTimeoutMs: Int = 8000
  val TotalDeadlineMs: Long = 10000L
  val PositiveCacheTtlMs: Long = 7L * 24 * 60 * 60 * 1000
  val NegativeCacheTtlMs: Long = 1L * 60 * 60 * 1000
  val MaxCacheEntries: Int = 512

  enum ImageResult:
    case Hit(contentType: String, bytes: Array[Byte], cachedAt: Long)
    case Miss(status: Int, reason: String, message: String, cachedAt: Long)

  private final case class CacheEntry(result: ImageResult, expiresAt: Long)

  private final case class TooLarge(limit: Int) extends NoStackTrace:
    override def getMessage: String = s"image exceeds $limit byte limit"

  private enum Hop:
    case Redirect(to: URI)
    case Done(finalUri: URI, status: Int, contentType: String, body: Array[Byte])

  /**
   * Image MIME whitelist: permits `image/svg+xml` as well because in `<img>` context
   * embedded SVG scripts are naturally inert in browsers.
   */
  private[gateway] def isAllowedImageContentType(raw: String): Option[String] =
    val mediaType = Option(raw).getOrElse("").split(';').headOption.getOrElse("").trim.toLowerCase(Locale.ROOT)
    if mediaType.startsWith("image/") && mediaType.length > "image/".length && !mediaType.exists(_.isWhitespace) then
      Some(mediaType)
    else None

  final class Instance(
    resolve: String => List[InetAddress] = P.resolveHost,
    now: () => Long = () => System.currentTimeMillis(),
    gate: ExternalFetch.Gate = null
  ):
    private val cache = new ConcurrentHashMap[String, CacheEntry]()
    private val inFlight = new ConcurrentHashMap[String, Deferred[IO, ImageResult]]()

    def clearCache(): Unit = cache.clear()

    def fetchImage(rawUrl: String): IO[ImageResult] =
      val normalized = Option(rawUrl).getOrElse("").trim
      val ts = now()
      Option(cache.get(normalized)) match
        case Some(entry) if entry.expiresAt > ts =>
          IO.pure(entry.result)
        case _ =>
          cache.remove(normalized)
          Deferred[IO, ImageResult].flatMap { fresh =>
            val existing = inFlight.putIfAbsent(normalized, fresh)
            if existing != null then existing.get
            else
              fetchInternal(normalized).attempt
                .flatMap {
                  case Right(res) =>
                    putCache(normalized, res)
                    fresh.complete(res).attempt.void *> IO.delay(inFlight.remove(normalized, fresh)).void.as(res)
                  case Left(_) =>
                    val miss = ImageResult.Miss(502, "fetch-failed", "image fetch failed", now())
                    putCache(normalized, miss)
                    fresh.complete(miss).attempt.void *> IO.delay(inFlight.remove(normalized, fresh)).void.as(miss)
                }
          }

    private def putCache(key: String, res: ImageResult): Unit =
      if cache.size() >= MaxCacheEntries then
        val it = cache.entrySet().iterator()
        val t = now()
        var removed = 0
        while it.hasNext && removed < 64 do
          val e = it.next()
          if e.getValue.expiresAt <= t || removed < 16 then
            it.remove()
            removed += 1
      val ttl = res match
        case _: ImageResult.Hit => PositiveCacheTtlMs
        case _: ImageResult.Miss => NegativeCacheTtlMs
      cache.put(key, CacheEntry(res, now() + ttl))

    private def fetchInternal(rawUrl: String): IO[ImageResult] =
      val startUri: Either[Refusal, URI] =
        try
          val u = new URI(rawUrl)
          val scheme = Option(u.getScheme).map(_.toLowerCase(Locale.ROOT)).getOrElse("")
          if (scheme == "http" || scheme == "https") && Option(u.getHost).exists(_.nonEmpty) then Right(u)
          else Left(Refusal(400, "url-invalid", "only http(s) URLs with host are allowed"))
        catch case _: Throwable => Left(Refusal(400, "url-malformed", "invalid URL"))

      startUri match
        case Left(ref) =>
          IO.pure(ImageResult.Miss(ref.status, ref.reason, ref.message, now()))
        case Right(uri) =>
          val gateFn: ExternalFetch.Gate =
            if gate != null then gate else u => P.gateUrl(u.toString, resolve)
          val deadline = now() + TotalDeadlineMs

          def hop(current: URI, hopsLeft: Int): IO[ImageResult] =
            gateFn(current) match
              case Left(refusal) =>
                val reason = if refusal.reason.startsWith("url-") then s"ssrf-${refusal.reason}" else refusal.reason
                IO.pure(ImageResult.Miss(refusal.status, reason, refusal.message, now()))
              case Right((judged, host, addrs)) =>
                IO.blocking(fetchOnce(judged, host, addrs.head, deadline)).attempt.flatMap {
                  case Left(_: TooLarge) =>
                    IO.pure(ImageResult.Miss(413, "too-large", s"image exceeds $MaxImageBytes bytes", now()))
                  case Left(err) =>
                    val isTimeout = err.isInstanceOf[SocketTimeoutException] ||
                      Option(err.getMessage).exists(_.contains("timeout"))
                    if isTimeout then IO.pure(ImageResult.Miss(504, "timeout", "image fetch timed out", now()))
                    else
                      IO.pure(
                        ImageResult.Miss(502, "fetch-failed", Option(err.getMessage).getOrElse("fetch failed"), now())
                      )
                  case Right(Hop.Redirect(to)) =>
                    if hopsLeft <= 0 then
                      IO.pure(ImageResult.Miss(502, "too-many-redirects", "too many redirects", now()))
                    else
                      val nextOpt =
                        try Some(if Option(to.getScheme).exists(_.nonEmpty) then to else current.resolve(to))
                        catch case _: Throwable => None
                      nextOpt match
                        case Some(nextUri) => hop(nextUri, hopsLeft - 1)
                        case None => IO.pure(ImageResult.Miss(502, "bad-redirect", "invalid redirect target", now()))
                  case Right(Hop.Done(_, status, contentType, body)) =>
                    if status == 404 then IO.pure(ImageResult.Miss(404, "http-404", "image not found", now()))
                    else if status < 200 || status >= 300 then
                      IO.pure(ImageResult.Miss(502, s"http-$status", s"origin answered HTTP $status", now()))
                    else
                      isAllowedImageContentType(contentType) match
                        case None =>
                          IO.pure(
                            ImageResult
                              .Miss(415, "unsupported-media-type", s"disallowed content-type: $contentType", now())
                          )
                        case Some(validCt) =>
                          if body.isEmpty then IO.pure(ImageResult.Miss(502, "empty-body", "empty image body", now()))
                          else IO.pure(ImageResult.Hit(validCt, body, now()))
                }

          hop(uri, P.MaxRedirects)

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
          if isAllowedImageContentType(ct).isEmpty then Hop.Done(uri, status, ct, Array.emptyByteArray)
          else
            val declared = headers.get("content-length").flatMap(_.toLongOption).filter(_ >= 0)
            if declared.exists(_ > MaxImageBytes.toLong) then throw TooLarge(MaxImageBytes)
            val body = readBoundedBody(headers, in, MaxImageBytes, deadline)
            Hop.Done(uri, status, ct, body)
      finally
        try socket.close()
        catch case _: Throwable => ()

  end Instance

  val defaultInstance: Instance = new Instance()

  def fetchImage(rawUrl: String): IO[ImageResult] = defaultInstance.fetchImage(rawUrl)

  private def requestBytes(uri: URI, host: String, port: Int, defaultPort: Int): Array[Byte] =
    val path = Option(uri.getRawPath).filter(_.nonEmpty).getOrElse("/")
    val query = Option(uri.getRawQuery).map(q => if q.isEmpty then "" else "?" + q).getOrElse("")
    val hostLiteral = if host.contains(":") then s"[$host]" else host
    val hostHeader = if port == defaultPort then hostLiteral else s"$hostLiteral:$port"
    val agent = s"${nebflow.shared.Branding.lowerName}-link-img"
    val text =
      s"GET $path$query HTTP/1.1\r\n" +
        s"Host: $hostHeader\r\n" +
        s"User-Agent: $agent\r\n" +
        "Accept: image/*,*/*;q=0.8\r\n" +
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
    def append(chunk: Array[Byte], len: Int): Unit =
      if len > 0 then
        if System.currentTimeMillis() > deadline then throw new SocketTimeoutException("image proxy deadline exceeded")
        if out.size() + len > maxBytes then throw TooLarge(maxBytes)
        out.write(chunk, 0, len)

    val chunked = headers.get("transfer-encoding").exists(_.toLowerCase(Locale.ROOT).contains("chunked"))
    val declared = headers.get("content-length").flatMap(_.toLongOption).filter(_ >= 0)
    if chunked then readChunked(input, append)
    else if declared.isDefined then readFixed(input, declared.get, append)
    else readToEof(input, append)
    out.toByteArray

  private def readChunked(input: InputStream, append: (Array[Byte], Int) => Unit): Unit =
    val buf = new Array[Byte](16 * 1024)
    var more = true
    while more do
      val sizeLine = readLine(input)
      val hex = sizeLine.split(';').headOption.getOrElse("").trim
      val size =
        try if hex.isEmpty then -1L else java.lang.Long.parseLong(hex, 16)
        catch case _: Throwable => -1L
      if size <= 0 then more = false
      else
        var left = size
        while left > 0 do
          val want = math.min(left, buf.length.toLong).toInt
          val n = input.read(buf, 0, want)
          if n < 0 then
            left = 0
            more = false
          else
            append(buf, n)
            left -= n
        if more then readLine(input)

  private def readFixed(input: InputStream, declared: Long, append: (Array[Byte], Int) => Unit): Unit =
    val buf = new Array[Byte](16 * 1024)
    var left = declared
    while left > 0 do
      val want = math.min(left, buf.length.toLong).toInt
      val n = input.read(buf, 0, want)
      if n < 0 then left = 0
      else
        append(buf, n)
        left -= n

  private def readToEof(input: InputStream, append: (Array[Byte], Int) => Unit): Unit =
    val buf = new Array[Byte](16 * 1024)
    var n = input.read(buf)
    while n >= 0 do
      append(buf, n)
      n = input.read(buf)

  private def readLine(input: InputStream): String =
    val sb = new StringBuilder
    var b = input.read()
    while b >= 0 && b != 0x0a do
      if b != 0x0d then sb.append(b.toChar)
      b = input.read()
    if b < 0 && sb.isEmpty then throw new RuntimeException("unexpected EOF")
    sb.toString

end LinkImgProxyService
