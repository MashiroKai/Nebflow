package nebflow.gateway.static

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import munit.FunSuite
import nebflow.gateway.*
import nebflow.shared.Branding
import org.http4s.*
import org.typelevel.ci.CIString

class StaticManifestAndCdnSpec extends FunSuite:

  private def allowedOrigin: String = s"https://${Branding.domain}"

  private def withDiskDist[A](f: os.Path => A): A =
    val tmp = os.temp.dir(prefix = "nf-static-manifest-spec-")
    try
      os.makeDir.all(tmp / "assets")
      val appBytes = "console.log('app-v1');".getBytes(java.nio.charset.StandardCharsets.UTF_8)
      os.write.over(tmp / "assets" / "app.12345678.js", appBytes)
      os.write.over(
        tmp / "assets" / "manifest.json",
        """{"version":"test","webFingerprint":"abcd1234","files":{"assets/app.12345678.js":{"sha256":"deadbeef","sri":"sha384-test","size":22}}}"""
      )
      f(tmp)
    finally os.remove.all(tmp)

  test("/api/static-manifest returns 200 with no-cache + ETag and 304 on If-None-Match") {
    withDiskDist { dir =>
      val routes = StaticRoutes.staticManifestRoutesFor(StaticRoutes.StaticSource.DiskDist(dir))
      val req1 = SpecRequests.withRemote(
        Request[IO](Method.GET, Uri.unsafeFromString("/api/static-manifest"))
          .putHeaders(Header.Raw(CIString("Origin"), allowedOrigin)),
        Some(SpecRequests.LoopbackV4)
      )
      val resp1 = routes(req1).value.unsafeRunSync().getOrElse(fail("expected response"))
      assertEquals(resp1.status, Status.Ok)
      assertEquals(
        resp1.headers.get(CIString("Cache-Control")).map(_.head.value),
        Some("no-cache")
      )
      val etag = resp1.headers.get(CIString("ETag")).map(_.head.value).getOrElse(fail("missing ETag"))
      assertEquals(
        resp1.headers.get(CIString("Access-Control-Allow-Origin")).map(_.head.value),
        Some(allowedOrigin)
      )
      assertEquals(
        resp1.headers.get(CIString("Access-Control-Allow-Private-Network")).map(_.head.value),
        Some("true")
      )

      val req2 = SpecRequests.withRemote(
        Request[IO](Method.GET, Uri.unsafeFromString("/api/static-manifest"))
          .putHeaders(Header.Raw(CIString("If-None-Match"), etag)),
        Some(SpecRequests.LoopbackV4)
      )
      val resp2 = routes(req2).value.unsafeRunSync().getOrElse(fail("expected 304"))
      assertEquals(resp2.status, Status.NotModified)
    }
  }

  test("/api/static-manifest OPTIONS enforces probeCorsHeaders whitelist") {
    withDiskDist { dir =>
      val routes = StaticRoutes.staticManifestRoutesFor(StaticRoutes.StaticSource.DiskDist(dir))
      val allowed = SpecRequests.withRemote(
        Request[IO](Method.OPTIONS, Uri.unsafeFromString("/api/static-manifest"))
          .putHeaders(Header.Raw(CIString("Origin"), allowedOrigin)),
        Some(SpecRequests.LoopbackV4)
      )
      val respOk = routes(allowed).value.unsafeRunSync().get
      assertEquals(respOk.status, Status.Ok)
      assertEquals(
        respOk.headers.get(CIString("Access-Control-Allow-Private-Network")).map(_.head.value),
        Some("true")
      )

      val evil = SpecRequests.withRemote(
        Request[IO](Method.OPTIONS, Uri.unsafeFromString("/api/static-manifest"))
          .putHeaders(Header.Raw(CIString("Origin"), "https://evil.example")),
        Some(SpecRequests.LoopbackV4)
      )
      val respForbidden = routes(evil).value.unsafeRunSync().get
      assertEquals(respForbidden.status, Status.Forbidden)
    }
  }

  test("/assets/** serves hashed asset with CORS+PNA on loopback allowed origin and 204 on OPTIONS") {
    withDiskDist { dir =>
      val routes = StaticRoutes.assetsRoutesFor(StaticRoutes.StaticSource.DiskDist(dir))
      val optReq = SpecRequests.withRemote(
        Request[IO](Method.OPTIONS, Uri.unsafeFromString("/assets/app.12345678.js"))
          .putHeaders(Header.Raw(CIString("Origin"), allowedOrigin)),
        Some(SpecRequests.LoopbackV4)
      )
      val optResp = routes(optReq).value.unsafeRunSync().get
      assertEquals(optResp.status, Status.NoContent)
      assertEquals(
        optResp.headers.get(CIString("Access-Control-Allow-Private-Network")).map(_.head.value),
        Some("true")
      )

      val getReq = SpecRequests.withRemote(
        Request[IO](Method.GET, Uri.unsafeFromString("/assets/app.12345678.js"))
          .putHeaders(Header.Raw(CIString("Origin"), allowedOrigin)),
        Some(SpecRequests.LoopbackV4)
      )
      val getResp = routes(getReq).value.unsafeRunSync().get
      assertEquals(getResp.status, Status.Ok)
      assertEquals(
        getResp.headers.get(CIString("Cache-Control")).map(_.head.value),
        Some("public, max-age=31536000, immutable")
      )
      assertEquals(
        getResp.headers.get(CIString("Access-Control-Allow-Origin")).map(_.head.value),
        Some(allowedOrigin)
      )
    }
  }

  test("CDN is disabled by default, enabled only with explicit base, and CSP tightens object-src and connect-src") {
    val baseProp = s"${Branding.lowerName}.console.cdn.base"
    val enabledProp = s"${Branding.lowerName}.console.cdn.enabled"
    val cspProp = s"${Branding.lowerName}.console.csp.enabled"
    val prevBase = sys.props.get(baseProp)
    val prevEnabled = sys.props.get(enabledProp)
    val prevCsp = sys.props.get(cspProp)
    try
      sys.props.remove(baseProp)
      sys.props.remove(enabledProp)
      sys.props.remove(cspProp)

      assert(!StaticRoutes.cdnEnabled, "CDN must be disabled by default")
      assertEquals(StaticRoutes.cdnBase, "")
      assert(StaticRoutes.cspEnabled, "CSP should be enabled by default")
      val expectedPort = nebflow.gateway.GatewayConfig.effectiveLocalPort
      assert(
        StaticRoutes.assetCdnScriptTag.contains(s""""enabled":false,"base":"","localPort":$expectedPort"""),
        StaticRoutes.assetCdnScriptTag
      )

      val defaultCsp = StaticRoutes.currentCspHeader
      assert(!defaultCsp.contains("cdn."), s"default CSP must not contain any cdn. origin: $defaultCsp")
      assert(defaultCsp.contains("'self'"), defaultCsp)
      assert(defaultCsp.contains("http://127.0.0.1:*"), defaultCsp)
      assert(defaultCsp.contains("http://localhost:*"), defaultCsp)
      assert(defaultCsp.contains("frame-src 'self' blob: data:"), defaultCsp)
      assert(defaultCsp.contains("worker-src 'self' blob:"), defaultCsp)
      assert(defaultCsp.contains("font-src 'self' data:"), defaultCsp)
      assert(defaultCsp.contains("media-src 'self' blob: data:"), defaultCsp)
      assert(defaultCsp.contains("object-src 'none';"), defaultCsp)
      assert(!defaultCsp.contains("ws:") && !defaultCsp.contains("wss:"), defaultCsp)
      assert(defaultCsp.contains("script-src 'self' 'unsafe-inline' blob:"), defaultCsp)
      assert(defaultCsp.contains("connect-src 'self' blob: http://127.0.0.1:* http://localhost:*;"), defaultCsp)

      // Explicit stand.console.cdn.base enables CDN and derives the exact CSP origin
      sys.props.put(baseProp, "https://cdn.mystand.space/web")
      assert(StaticRoutes.cdnEnabled, "CDN must enable when stand.console.cdn.base is set")
      assertEquals(StaticRoutes.cdnBase, "https://cdn.mystand.space/web")
      val configuredCsp = StaticRoutes.currentCspHeader
      assert(configuredCsp.contains("https://cdn.mystand.space/web/"), configuredCsp)
      assert(!configuredCsp.contains("cdn.stand.ai"), configuredCsp)
      val cdnMatches = """cdn\.[a-z0-9.-]+""".r.findAllIn(configuredCsp).toSet
      assertEquals(cdnMatches, Set("cdn.mystand.space"))

      // Explicit disable overrides configured base
      sys.props.put(enabledProp, "false")
      assert(!StaticRoutes.cdnEnabled)
      assert(!StaticRoutes.currentCspHeader.contains("cdn."))

      // CSP disable switch
      sys.props.put(cspProp, "false")
      assert(!StaticRoutes.cspEnabled, "CSP must disable when stand.console.csp.enabled=false")
    finally
      prevBase.fold(sys.props.remove(baseProp))(v => sys.props.put(baseProp, v))
      prevEnabled.fold(sys.props.remove(enabledProp))(v => sys.props.put(enabledProp, v))
      prevCsp.fold(sys.props.remove(cspProp))(v => sys.props.put(cspProp, v))
  }

  test("CSP dynamically allows only configured local OnlyOffice origin and rejects external origins") {
    val ooUrlProp = s"${Branding.lowerName}.onlyoffice.url"
    val prevOoUrl = sys.props.get(ooUrlProp)
    try
      sys.props.put(ooUrlProp, "http://127.0.0.1:8080")
      val localCsp = StaticRoutes.currentCspHeader
      assert(localCsp.contains("frame-src 'self' blob: data: http://127.0.0.1:8080;"), localCsp)
      assert(
        localCsp.contains("script-src 'self' 'unsafe-inline' blob:") && localCsp.contains("http://127.0.0.1:8080"),
        localCsp
      )

      // External origin must be rejected and never appear in frame-src or script-src
      sys.props.put(ooUrlProp, "https://evil.example.com:8080")
      val rejectedCsp = StaticRoutes.currentCspHeader
      assert(!rejectedCsp.contains("evil.example.com"), rejectedCsp)
      assert(rejectedCsp.contains("frame-src 'self' blob: data:;"), rejectedCsp)
    finally prevOoUrl.fold(sys.props.remove(ooUrlProp))(v => sys.props.put(ooUrlProp, v))
  }
end StaticManifestAndCdnSpec
