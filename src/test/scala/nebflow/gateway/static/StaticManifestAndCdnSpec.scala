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

  test("CDN config defaults and CSP header builder + disable switch") {
    assert(StaticRoutes.cdnEnabled, "CDN should be enabled by default")
    assert(StaticRoutes.cspEnabled, "CSP should be enabled by default")
    assertEquals(StaticRoutes.cdnBase, s"https://cdn.${Branding.lowerName}.ai/web")
    assert(
      StaticRoutes.assetCdnScriptTag.contains("window.__ASSET_CDN__="),
      StaticRoutes.assetCdnScriptTag
    )
    val csp = StaticRoutes.buildCspHeader(Some("https://cdn.stand.ai/web"))
    assert(csp.contains("'self'"))
    assert(csp.contains("https://cdn.stand.ai/web/"))
    assert(csp.contains("http://127.0.0.1:*"))
    assert(csp.contains("http://localhost:*"))
    assert(csp.contains("frame-src 'self' blob: data:"))
    assert(csp.contains("worker-src 'self' blob:"))
    assert(csp.contains("font-src 'self' data:"))
    assert(csp.contains("media-src 'self' blob: data:"))
    assert(csp.contains("object-src 'self' blob: data:"))

    val propKey = s"${Branding.lowerName}.console.csp.enabled"
    val prev = sys.props.get(propKey)
    try
      sys.props.put(propKey, "false")
      assert(!StaticRoutes.cspEnabled, "CSP must disable when stand.console.csp.enabled=false")
    finally
      prev match
        case Some(v) => sys.props.put(propKey, v)
        case None    => sys.props.remove(propKey)
  }
end StaticManifestAndCdnSpec
