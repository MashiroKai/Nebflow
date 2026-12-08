package nebflow.gateway.nf

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import cats.syntax.parallel.*
import com.sun.net.httpserver.{HttpExchange, HttpServer}
import nebflow.gateway.{ExternalOpenPolicy, LinkUnfurlService}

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
      val testGate: nebflow.gateway.ExternalFetch.Gate = uri =>
        Right((uri, "example.test", List(InetAddress.getLoopbackAddress)))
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
        if uri.getHost == "public.example" then
          Right((uri, "public.example", List(InetAddress.getLoopbackAddress)))
        else
          ExternalOpenPolicy.gateUrl(uri.toString)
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
      val testGate: nebflow.gateway.ExternalFetch.Gate = uri =>
        Right((uri, "example.test", List(InetAddress.getLoopbackAddress)))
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
