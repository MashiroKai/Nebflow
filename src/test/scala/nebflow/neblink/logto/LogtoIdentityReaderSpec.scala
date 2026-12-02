package nebflow.neblink.logto

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import io.circe.Json
import munit.FunSuite

import java.nio.file.Files

import scala.concurrent.duration.*

/**
 * Google 绑定真值通路的纯函数面（不打网络）：凭据文件解析、identities 响应解析、
 * status 线上形态。网络腿（真实 Logto 调用）只做脱敏实拍，不进单测。
 */
class LogtoIdentityReaderSpec extends FunSuite:

  test("status 读取慢响应时限时回退未知"):
    val slow = IO.never[Option[LogtoIdentityReader.GoogleReading]]
    val reading = LogtoIdentityReader.boundedReading(slow, 100.millis).unsafeRunSync()
    assertEquals(reading, None)

  test("status 读取 HTTP 失败时回退未知"):
    val httpFailure = IO.pure(LogtoIdentityReader.googleHttpResult(503, "service unavailable"))
    val reading = LogtoIdentityReader.boundedReading(httpFailure, 100.millis).unsafeRunSync()
    assertEquals(reading, None)
    val exception = IO.raiseError[Option[LogtoIdentityReader.GoogleReading]](new java.io.IOException("fixture failure"))
    assertEquals(LogtoIdentityReader.boundedReading(exception, 100.millis).unsafeRunSync(), None)

  test("parseEnv 解析 KEY=VALUE，忽略注释/空行，剥引号与 export 前缀"):
    val text =
      """# comment
        |export LOGTO_ENDPOINT="https://auth.example"
        |
        |LOGTO_M2M_CLIENT_ID='abc'
        |LOGTO_M2M_CLIENT_SECRET=s3cr=t
        |""".stripMargin
    val env = LogtoIdentityReader.parseEnv(text)
    assertEquals(env.get("LOGTO_ENDPOINT"), Some("https://auth.example"))
    assertEquals(env.get("LOGTO_M2M_CLIENT_ID"), Some("abc"))
    assertEquals(env.get("LOGTO_M2M_CLIENT_SECRET"), Some("s3cr=t"))

  test("loadM2M 缺件 ⇒ None；四键齐 ⇒ Some；toString 不泄露值"):
    val dir = Files.createTempDirectory("ppc-m2m")
    val f = dir.resolve("m2m.env")
    assertEquals(LogtoIdentityReader.loadM2M(f).isDefined, false)
    Files.writeString(
      f,
      "LOGTO_ENDPOINT=https://auth.example\nLOGTO_M2M_CLIENT_ID=id1\nLOGTO_M2M_CLIENT_SECRET=sec1\nLOGTO_MANAGEMENT_RESOURCE=https://auth.example/api\n"
    )
    val m = LogtoIdentityReader.loadM2M(f)
    assert(m.isDefined)
    assert(!m.get.toString.contains("sec1"))
    assert(!m.get.toString.contains("id1"))
    Files.writeString(f, "LOGTO_ENDPOINT=https://auth.example\n")
    assertEquals(LogtoIdentityReader.loadM2M(f).isDefined, false)

  test("parseGoogle：identities.google 存在 ⇒ 已绑定（取 details.email）"):
    val body = """{"identities":{"google":{"userId":"u1","details":{"email":"a@b.c"}},"github":{"userId":"g"}}}"""
    assertEquals(LogtoIdentityReader.parseGoogle(body), Some(LogtoIdentityReader.GoogleReading.Bound("a@b.c")))

  test("parseGoogle：无 google 键 ⇒ 未绑定；无 email 时账号为空串"):
    assertEquals(
      LogtoIdentityReader.parseGoogle("""{"identities":{"github":{"userId":"g"}}}"""),
      Some(LogtoIdentityReader.GoogleReading.Unbound)
    )
    assertEquals(
      LogtoIdentityReader.parseGoogle("""{"identities":{"google":{"userId":"u"}}}"""),
      Some(LogtoIdentityReader.GoogleReading.Bound(""))
    )

  test("parseGoogle：非 JSON / 缺 identities ⇒ None（未知）"):
    assertEquals(LogtoIdentityReader.parseGoogle("not json"), None)
    assertEquals(LogtoIdentityReader.parseGoogle("""{"id":"x"}"""), None)

  test("toStatusJson 线上形态：绑定带 account，未绑定只有 bound=false"):
    assertEquals(
      LogtoIdentityReader.toStatusJson(LogtoIdentityReader.GoogleReading.Bound("a@b.c")),
      Json.obj("bound" -> Json.True, "account" -> Json.fromString("a@b.c"))
    )
    assertEquals(
      LogtoIdentityReader.toStatusJson(LogtoIdentityReader.GoogleReading.Unbound),
      Json.obj("bound" -> Json.False)
    )
