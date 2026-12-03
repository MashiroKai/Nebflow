package nebflow.gateway

import org.http4s.Headers
import org.http4s.headers.`User-Agent`
import munit.FunSuite

/**
 * 假死座位批 2026-12-03 ⑤-b：`/ws` 升级被拒时的脱敏头摘要（WsHandshakeDiagnostics）。
 *
 * 红线：
 *   1. **凭据头永不漏值**——Cookie / Authorization / 任何非白名单头只渲染
 *      `name<present:len>`，值一个字符都不落；
 *   2. 白名单头记值（UA/Origin/Referer/转发链/WS 协商）——定位「哪条腿」所需最小集；
 *   3. 头清单封顶 12；空表记 `<none>`。
 */
class WsHandshakeDiagnosticsSpec extends FunSuite:

  private def raw(k: String, v: String) = org.http4s.Header.Raw(org.typelevel.ci.CIString(k), v)

  test("credential headers are never logged with values (red line)"):
    val cookieVal = "nf_session=SECRETSESSIONVALUE; other=x"
    val authVal = "Bearer SUPERSECRETBEARERTOKEN"
    val h = Headers(
      raw("Cookie", cookieVal),
      raw("Authorization", authVal),
      raw("X-Api-Key", "SOMEAPIKEY"),
      raw("User-Agent", "Mozilla/5.0 (iPhone; CPU iPhone OS 18_7)")
    )
    val out = WsHandshakeDiagnostics.sanitizedHeaders(h)
    assert(!out.contains("SECRETSESSIONVALUE"), s"Cookie 值必须不落日志，实际=$out")
    assert(!out.contains("SUPERSECRETBEARERTOKEN"), s"Authorization 值必须不落日志，实际=$out")
    assert(!out.contains("SOMEAPIKEY"), s"非白名单头值必须不落日志，实际=$out")
    assert(out.contains(s"cookie<present:${cookieVal.length}>"), s"Cookie 渲染 = 名字+长度，实际=$out")
    assert(out.contains(s"authorization<present:${authVal.length}>"), s"Authorization 渲染 = 名字+长度，实际=$out")
    assert(out.contains("user-agent=Mozilla/5.0 (iPhone; CPU iPhone OS 18_7)"), s"白名单头记值，实际=$out")

  test("whitelist values are logged; list is capped; empty headers render <none>"):
    val many = Headers((1 to 20).map(i => raw(s"x-hdr-$i", s"v$i"))*)
    val capped = WsHandshakeDiagnostics.sanitizedHeaders(many)
    assertEquals(capped.split("; ").length, 12, "头清单封顶 12")
    assertEquals(WsHandshakeDiagnostics.sanitizedHeaders(Headers.empty), "<none>", "空表记 <none>")
    val friendly = Headers(raw("Origin", "https://mystand.space"), raw("Sec-WebSocket-Version", "13"))
    val out = WsHandshakeDiagnostics.sanitizedHeaders(friendly)
    assert(out.contains("origin=https://mystand.space"), s"白名单记值，实际=$out")
    assert(out.contains("sec-websocket-version=13"), s"WS 协商头记值，实际=$out")

  test("valueLoggedFor is case-insensitive and matches the render path"):
    assert(WsHandshakeDiagnostics.valueLoggedFor("User-Agent"), "大小写不敏感")
    assert(WsHandshakeDiagnostics.valueLoggedFor("X-Forwarded-For"))
    assert(!WsHandshakeDiagnostics.valueLoggedFor("cookie"))
    assert(!WsHandshakeDiagnostics.valueLoggedFor("authorization"))
end WsHandshakeDiagnosticsSpec
