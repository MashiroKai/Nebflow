package nebflow.gateway.nf

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import cats.syntax.parallel.*
import com.sun.net.httpserver.{HttpExchange, HttpServer}
import nebflow.gateway.{ExternalOpenPolicy, LinkImgProxyService, LinkUnfurlService}

import java.net.{InetAddress, InetSocketAddress, URI}
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger

final class LinkUnfurlServiceSpec extends munit.FunSuite:

  private def withLocalServer(handler: HttpExchange => Unit)(body: Int => Unit): Unit =
    val server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress, 0), 0)
    server.createContext("/", ex => handler(ex))
    server.start()
    try body(server.getAddress.getPort)
    finally server.stop(0)

  private def sendHtml(ex: HttpExchange, status: Int, html: String): Unit =
    val bytes = html.getBytes(StandardCharsets.UTF_8)
    ex.getResponseHeaders.set("Content-Type", "text/html; charset=utf-8")
    ex.sendResponseHeaders(status, bytes.length.toLong)
    val os = ex.getResponseBody
    os.write(bytes)
    os.close()

  test("parseHtmlMeta extracts OG tags, fallback title/desc, favicon, entities, and relative URLs"):
    val html =
      """<!doctype html>
        |<html><head>
        |<meta charset="utf-8">
        |<title>Fallback Title</title>
        |<meta property="og:title" content="ChatGPT Intelligent UI &amp; DIL">
        |<meta property="og:description" content="Streamed UI &quot;compiler&quot; architecture">
        |<meta property="og:image" content="/assets/cover.png">
        |<meta property="og:site_name" content="Xiaohu AI">
        |<link rel="shortcut icon" href="/favicon-32.png">
        |</head><body></body></html>""".stripMargin
    val meta = LinkUnfurlService.parseHtmlMeta(html, new URI("https://xiaohu.ai/article/chatgpt-intelligent-ui"))
    assertEquals(meta.title, Some("""ChatGPT Intelligent UI & DIL"""))
    assertEquals(meta.description, Some("""Streamed UI "compiler" architecture"""))
    assertEquals(meta.image, Some("https://xiaohu.ai/assets/cover.png"))
    assertEquals(meta.favicon, Some("https://xiaohu.ai/favicon-32.png"))
    assertEquals(meta.siteName, Some("Xiaohu AI"))

  test("SSRF guard blocks loopback, private, cloud metadata, and non-http(s) schemes"):
    val svc = new LinkUnfurlService.Instance()
    val blocked = List(
      "http://127.0.0.1:6138/api/health",
      "http://localhost:8080/",
      "http://[::1]:8080/",
      "http://10.0.0.1/secret",
      "http://172.16.5.4/internal",
      "http://192.168.1.1/router",
      "http://169.254.169.254/latest/meta-data/",
      "file:///etc/passwd",
      "ftp://example.com/file.txt"
    )
    blocked.foreach { url =>
      val res = svc.unfurl(url).unsafeRunSync()
      assertEquals(res.status, LinkUnfurlService.StatusPendingVerify, s"expected pending_verify for $url")
      assertEquals(res.url, url)
      assert(res.reason.exists(_.startsWith("ssrf-")), s"expected ssrf-* reason for $url, got ${res.reason}")
    }

  test("unfurl fetches OG metadata, caches hits, and deduplicates concurrent requests"):
    val hits = new AtomicInteger(0)
    withLocalServer { ex =>
      val n = hits.incrementAndGet()
      Thread.sleep(40)
      sendHtml(
        ex,
        200,
        s"""<html><head>
           |<meta property="og:title" content="Test Article #$n">
           |<meta property="og:description" content="Concise OG summary">
           |<link rel="icon" href="/icon.svg">
           |</head><body>hello</body></html>""".stripMargin
      )
    } { port =>
      // Test-only gate allowing loopback for local HttpServer
      val testGate: nebflow.gateway.ExternalFetch.Gate =
        uri => Right((uri, "example.test", List(InetAddress.getLoopbackAddress)))
      val svc = new LinkUnfurlService.Instance(gate = testGate)
      val url = s"http://example.test:$port/post/1"

      // Concurrent single-flight
      val (r1, r2) = (svc.unfurl(url), svc.unfurl(url)).parTupled.unsafeRunSync()
      assertEquals(r1.status, LinkUnfurlService.StatusOk)
      assertEquals(r1.title, Some("Test Article #1"))
      assertEquals(r1.description, Some("Concise OG summary"))
      assertEquals(r1.favicon, Some(s"http://example.test:$port/icon.svg"))
      assertEquals(r2.title, Some("Test Article #1"))
      assertEquals(hits.get(), 1)

      // Subsequent call hits cache
      val r3 = svc.unfurl(url).unsafeRunSync()
      assertEquals(r3.title, Some("Test Article #1"))
      assertEquals(hits.get(), 1)
    }

  test("redirect to private/metadata IP is blocked by per-hop SSRF gate"):
    withLocalServer { ex =>
      ex.getResponseHeaders.set("Location", "http://169.254.169.254/latest/meta-data/")
      ex.sendResponseHeaders(302, -1)
      ex.close()
    } { port =>
      val testGate: nebflow.gateway.ExternalFetch.Gate = uri =>
        if uri.getHost == "public.example" then Right((uri, "public.example", List(InetAddress.getLoopbackAddress)))
        else ExternalOpenPolicy.gateUrl(uri.toString)
      val svc = new LinkUnfurlService.Instance(gate = testGate)
      val url = s"http://public.example:$port/redirect"
      val res = svc.unfurl(url).unsafeRunSync()
      assertEquals(res.status, LinkUnfurlService.StatusPendingVerify)
      assertEquals(res.url, url)
      assert(res.reason.exists(_.startsWith("ssrf-")), s"expected ssrf-* reason, got ${res.reason}")
    }

  test("404 and malformed URLs honestly degrade to pending_verify with original URL"):
    withLocalServer { ex =>
      sendHtml(ex, 404, "<html><head><title>Not Found</title></head></html>")
    } { port =>
      val testGate: nebflow.gateway.ExternalFetch.Gate =
        uri => Right((uri, "example.test", List(InetAddress.getLoopbackAddress)))
      val svc = new LinkUnfurlService.Instance(gate = testGate)
      val url = s"http://example.test:$port/missing"
      val res = svc.unfurl(url).unsafeRunSync()
      assertEquals(res.status, LinkUnfurlService.StatusPendingVerify)
      assertEquals(res.url, url)
      assertEquals(res.reason, Some("http-404"))

      val bad = svc.unfurl("not a url").unsafeRunSync()
      assertEquals(bad.status, LinkUnfurlService.StatusPendingVerify)
      assertEquals(bad.url, "not a url")
    }

  test("unfurl falls back to Google S2 favicon when site has no <link> icon and /favicon.ico 404s"):
    withLocalServer { ex =>
      val path = ex.getRequestURI.getPath
      if path == "/favicon.ico" then sendHtml(ex, 404, "not found")
      else sendHtml(ex, 200, "<html><head><title>No Icon Site</title></head><body>ok</body></html>")
    } { port =>
      val testGate: nebflow.gateway.ExternalFetch.Gate =
        uri => Right((uri, "noicon.example", List(InetAddress.getLoopbackAddress)))
      val svc = new LinkUnfurlService.Instance(gate = testGate)
      val res = svc.unfurl(s"http://noicon.example:$port/page").unsafeRunSync()
      assertEquals(res.status, LinkUnfurlService.StatusOk)
      assertEquals(res.favicon, Some("https://www.google.com/s2/favicons?domain=noicon.example&sz=64"))
    }

  test("parseHtmlMeta og:image fallback chain: og:image > og:image:secure_url > twitter:image > link rel=image_src"):
    val base = new URI("https://example.com/post")

    val allHtml =
      """<html><head>
        |<meta property="og:image" content="/og.png">
        |<meta property="og:image:secure_url" content="/og-sec.png">
        |<meta name="twitter:image" content="/tw.png">
        |<link rel="image_src" href="/imgsrc.png">
        |</head></html>""".stripMargin
    assertEquals(LinkUnfurlService.parseHtmlMeta(allHtml, base).image, Some("https://example.com/og.png"))

    val secHtml =
      """<html><head>
        |<meta property="og:image:secure_url" content="/og-sec.png">
        |<meta name="twitter:image" content="/tw.png">
        |<link rel="image_src" href="/imgsrc.png">
        |</head></html>""".stripMargin
    assertEquals(LinkUnfurlService.parseHtmlMeta(secHtml, base).image, Some("https://example.com/og-sec.png"))

    val twHtml =
      """<html><head>
        |<meta name="twitter:image" content="/tw.png">
        |<link rel="image_src" href="/imgsrc.png">
        |</head></html>""".stripMargin
    assertEquals(LinkUnfurlService.parseHtmlMeta(twHtml, base).image, Some("https://example.com/tw.png"))

    val linkSrcHtml =
      """<html><head>
        |<link rel="image_src" href="/imgsrc.png">
        |</head></html>""".stripMargin
    assertEquals(LinkUnfurlService.parseHtmlMeta(linkSrcHtml, base).image, Some("https://example.com/imgsrc.png"))

  test("parseHtmlMeta prefers >=32px icon (e.g. fluidicon.png 128px) over 16px ico"):
    val base = new URI("https://github.com/octocat")
    val html1 =
      """<html><head>
        |<link rel="icon" sizes="16x16" href="/favicon-16.ico">
        |<link rel="icon" sizes="128x128" href="/fluidicon.png">
        |</head></html>""".stripMargin
    assertEquals(LinkUnfurlService.parseHtmlMeta(html1, base).favicon, Some("https://github.com/fluidicon.png"))

    val html2 =
      """<html><head>
        |<link rel="icon" sizes="16x16" href="/favicon-16.ico">
        |<link rel="fluid-icon" href="/fluidicon.png">
        |</head></html>""".stripMargin
    assertEquals(LinkUnfurlService.parseHtmlMeta(html2, base).favicon, Some("https://github.com/fluidicon.png"))

  test("LinkImgProxyService: happy path, positive cache hit, and SVG inert allowance"):
    val hits = new AtomicInteger(0)
    val icoBytes = Array[Byte](0, 0, 1, 0, 1, 0, 16, 16)
    withLocalServer { ex =>
      hits.incrementAndGet()
      val path = ex.getRequestURI.getPath
      if path == "/icon.svg" then
        val svg = "<svg xmlns=\"http://www.w3.org/2000/svg\"></svg>".getBytes(StandardCharsets.UTF_8)
        ex.getResponseHeaders.set("Content-Type", "image/svg+xml; charset=utf-8")
        ex.sendResponseHeaders(200, svg.length.toLong)
        ex.getResponseBody.write(svg)
        ex.getResponseBody.close()
      else
        ex.getResponseHeaders.set("Content-Type", "image/x-icon")
        ex.sendResponseHeaders(200, icoBytes.length.toLong)
        ex.getResponseBody.write(icoBytes)
        ex.getResponseBody.close()
    } { port =>
      val testGate: nebflow.gateway.ExternalFetch.Gate =
        uri => Right((uri, "img.example", List(InetAddress.getLoopbackAddress)))
      val proxy = new LinkImgProxyService.Instance(gate = testGate)

      val url = s"http://img.example:$port/favicon.ico"
      val r1 = proxy.fetchImage(url).unsafeRunSync()
      r1 match
        case LinkImgProxyService.ImageResult.Hit(ct, bytes, _) =>
          assertEquals(ct, "image/x-icon")
          assertEquals(bytes.toSeq, icoBytes.toSeq)
        case other => fail(s"expected Hit, got $other")

      // Positive cache hit
      val r2 = proxy.fetchImage(url).unsafeRunSync()
      assert(r2.isInstanceOf[LinkImgProxyService.ImageResult.Hit])
      assertEquals(hits.get(), 1)

      // image/svg+xml allowed
      val rSvg = proxy.fetchImage(s"http://img.example:$port/icon.svg").unsafeRunSync()
      rSvg match
        case LinkImgProxyService.ImageResult.Hit(ct, _, _) => assertEquals(ct, "image/svg+xml")
        case other => fail(s"expected SVG Hit, got $other")
    }

  test("LinkImgProxyService: rejects non-image content-type, >2MB body, SSRF, and caches negative hits"):
    val hits = new AtomicInteger(0)
    withLocalServer { ex =>
      hits.incrementAndGet()
      val path = ex.getRequestURI.getPath
      if path == "/html" then sendHtml(ex, 200, "<html><body>not an image</body></html>")
      else if path == "/huge.png" then
        val huge = new Array[Byte](LinkImgProxyService.MaxImageBytes + 1024)
        ex.getResponseHeaders.set("Content-Type", "image/png")
        ex.sendResponseHeaders(200, huge.length.toLong)
        ex.getResponseBody.write(huge)
        ex.getResponseBody.close()
      else sendHtml(ex, 404, "missing")
    } { port =>
      // 1. SSRF guard with default production gate
      val prodProxy = new LinkImgProxyService.Instance()
      val ssrfRes = prodProxy.fetchImage("http://127.0.0.1:6138/favicon.ico").unsafeRunSync()
      ssrfRes match
        case LinkImgProxyService.ImageResult.Miss(status, reason, _, _) =>
          assertEquals(status, 403)
          assert(reason.startsWith("ssrf-"), s"expected ssrf-*, got $reason")
        case other => fail(s"expected Miss for SSRF, got $other")

      // 2. Non-image content-type, >2MB, and negative cache
      val testGate: nebflow.gateway.ExternalFetch.Gate =
        uri => Right((uri, "img.example", List(InetAddress.getLoopbackAddress)))
      val proxy = new LinkImgProxyService.Instance(gate = testGate)

      val htmlRes = proxy.fetchImage(s"http://img.example:$port/html").unsafeRunSync()
      htmlRes match
        case LinkImgProxyService.ImageResult.Miss(status, reason, _, _) =>
          assertEquals(status, 415)
          assertEquals(reason, "unsupported-media-type")
        case other => fail(s"expected 415 Miss, got $other")

      val hugeRes = proxy.fetchImage(s"http://img.example:$port/huge.png").unsafeRunSync()
      hugeRes match
        case LinkImgProxyService.ImageResult.Miss(status, reason, _, _) =>
          assertEquals(status, 413)
          assertEquals(reason, "too-large")
        case other => fail(s"expected 413 Miss, got $other")

      // Negative cache hit for 404
      val missUrl = s"http://img.example:$port/404.png"
      val m1 = proxy.fetchImage(missUrl).unsafeRunSync()
      val m2 = proxy.fetchImage(missUrl).unsafeRunSync()
      assert(m1.isInstanceOf[LinkImgProxyService.ImageResult.Miss])
      assert(m2.isInstanceOf[LinkImgProxyService.ImageResult.Miss])
      assertEquals(hits.get(), 3) // 1 for /html, 1 for /huge.png (Content-Length fast reject), 1 for /404.png
    }

  test("transient failure uses shorter negative cache TTL and refresh=true bypasses negative cache"):
    val hits = new AtomicInteger(0)
    var clock = System.currentTimeMillis()
    withLocalServer { ex =>
      if ex.getRequestURI.getPath == "/repo" then
        val n = hits.incrementAndGet()
        if n == 1 then sendHtml(ex, 429, "rate limited")
        else sendHtml(ex, 200, "<html><head><title>Recovered</title></head></html>")
      else sendHtml(ex, 404, "no favicon")
    } { port =>
      val testGate: nebflow.gateway.ExternalFetch.Gate =
        uri => Right((uri, "retry.example", List(InetAddress.getLoopbackAddress)))
      val svc = new LinkUnfurlService.Instance(now = () => clock, gate = testGate)
      val url = s"http://retry.example:$port/repo"

      val r1 = svc.unfurl(url).unsafeRunSync()
      assertEquals(r1.status, LinkUnfurlService.StatusPendingVerify)
      assertEquals(r1.reason, Some("http-429"))
      assertEquals(hits.get(), 1)

      // Within 30s transient TTL -> cached
      clock += 10_000L
      val r2 = svc.unfurl(url).unsafeRunSync()
      assertEquals(r2.status, LinkUnfurlService.StatusPendingVerify)
      assertEquals(hits.get(), 1)

      // Past 30s transient TTL (well before 120s permanent TTL) -> retries and succeeds
      clock += 25_000L
      val r3 = svc.unfurl(url).unsafeRunSync()
      assertEquals(r3.status, LinkUnfurlService.StatusOk)
      assertEquals(r3.title, Some("Recovered"))
      assertEquals(hits.get(), 2)
    }

    // refresh=true bypasses negative cache immediately
    val hits2 = new AtomicInteger(0)
    withLocalServer { ex =>
      if ex.getRequestURI.getPath == "/" then
        val n = hits2.incrementAndGet()
        if n == 1 then sendHtml(ex, 503, "busy")
        else sendHtml(ex, 200, "<html><head><title>Fresh</title></head></html>")
      else sendHtml(ex, 404, "no favicon")
    } { port =>
      val testGate: nebflow.gateway.ExternalFetch.Gate =
        uri => Right((uri, "refresh.example", List(InetAddress.getLoopbackAddress)))
      val svc = new LinkUnfurlService.Instance(gate = testGate)
      val url = s"http://refresh.example:$port/"
      assertEquals(svc.unfurl(url).unsafeRunSync().status, LinkUnfurlService.StatusPendingVerify)
      val refreshed = svc.unfurl(url, refresh = true).unsafeRunSync()
      assertEquals(refreshed.status, LinkUnfurlService.StatusOk)
      assertEquals(refreshed.title, Some("Fresh"))
      assertEquals(hits2.get(), 2)
    }

  test("unfurl falls back to next resolved address on connect failure"):
    // Pick an unbound local port for the bad address? Instead use a 2nd ServerSocket closed immediately, or test multi-addr
    // by returning an address that refuses vs loopback: actually both hit loopback on `port`, so test with a non-routable
    // RFC5737 TEST-NET-1? Better: use a closed local server? No, port is in URI. Instead, test IPv6 ::1 (not bound by 127.0.0.1 server) + 127.0.0.1!
    withLocalServer { ex =>
      val ua = Option(ex.getRequestHeaders.getFirst("User-Agent")).getOrElse("")
      val csp = "default-src 'none'; " + ("img-src https://example.com; " * 80)
      ex.getResponseHeaders.set("Content-Security-Policy", csp)
      sendHtml(
        ex,
        200,
        s"""<html><head>
           |<meta property="og:site_name" content="GitHub">
           |<meta property="og:title" content="GitHub · Change is constant ($ua)">
           |<meta property="og:image" content="https://images.ctfassets.net/og.jpg">
           |<link rel="fluid-icon" href="/fluidicon.png">
           |</head><body>ok</body></html>""".stripMargin
      )
    } { port =>
      // 127.0.0.2 or ::1 may not be bound if HttpServer binds 127.0.0.1? LocalServer binds InetAddress.getLoopbackAddress() (127.0.0.1).
      // 127.0.0.2 refuses connection immediately on Windows/Linux? Wait: on Windows 127.0.0.2 connects to loopback too if bound to 0.0.0.0,
      // whereas InetAddress.getByName("::1") is not bound when bound to 127.0.0.1!
      val ipv6Loopback = InetAddress.getByName("::1")
      val ipv4Loopback = InetAddress.getByName("127.0.0.1")
      val testGate: nebflow.gateway.ExternalFetch.Gate =
        uri => Right((uri, "github.example", List(ipv6Loopback, ipv4Loopback)))
      val svc = new LinkUnfurlService.Instance(gate = testGate)
      val res = svc.unfurl(s"http://github.example:$port/").unsafeRunSync()
      assertEquals(res.status, LinkUnfurlService.StatusOk)
      assertEquals(res.siteName, Some("GitHub"))
      assert(res.title.exists(_.contains("LinkUnfurl/1.0")), s"expected compatible UA in title, got ${res.title}")
      assertEquals(res.image, Some("https://images.ctfassets.net/og.jpg"))
      assertEquals(res.favicon, Some(s"http://github.example:$port/fluidicon.png"))
    }
