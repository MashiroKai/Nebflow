package nebflow.neblink

import nebflow.neblink.identity.*
import nebflow.neblink.logto.*

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import io.circe.Json
import io.circe.syntax.*
import munit.FunSuite

/**
 * PKCE login single-flight state machine + DeviceCredential backward
 * compatibility (stage 2, 2026-08-28).
 */
class PkceLoginSessionSpec extends FunSuite:

  private def statusName(s: PkceLoginSession.Status): String = s.name

  test("start → pending; take with the wrong state → None + error status") {
    val program = for
      session <- PkceLoginSession.make
      _ <- session.start("ver-1", "st-1")
      p <- session.current.map(statusName)
      stolen <- session.take("wrong")
      st <- session.statusJson
    yield (p, stolen, st)
    val (pending, stolen, json) = program.unsafeRunSync()
    assertEquals(pending, "pending")
    assertEquals(stolen, None)
    // 🔴 缺陷 A（2026-09-18）· **刻意改判**（加法字段 → 契约面变化，故旧的全等断言迁移）：
    // `/auth/state` 的错误态不再只带自由串 `error` —— 它现在的形状是
    // `{status, error(三段式), code, reason, action}`（老消费方忽略未知键、继续读 `error`，
    // 而 `error` 也已经是「原因 + 下一步 + 诊断码」）。原判据（state 不匹配必须落到 error 态）
    // 逐字保留在下面两行，新增的是**分类码可二值判读**这一层（判据 G2）。
    assertEquals(json.hcursor.downField("status").as[String], Right("error"))
    assertEquals(json.hcursor.downField("code").as[String], Right("callback-state-invalid"))
    assert(
      json.hcursor.downField("error").as[String].toOption.exists(_.contains("诊断码：callback-state-invalid")),
      s"error 串必须承载三段式 + 稳定码: ${json.hcursor.downField("error").focus}"
    )
  }

  test("automatic return target is bound to state and consumed only once") {
    val (first, second) = (for
      session <- PkceLoginSession.make
      _ <- session.start("v", "s", Some("https://mystand.space/settings"))
      first <- session.takeFlight("s")
      second <- session.takeFlight("s")
    yield (first, second)).unsafeRunSync()
    assertEquals(first.flatMap(_.returnTo), Some("https://mystand.space/settings"))
    assertEquals(second, None)
  }

  test("take with the right state → verifier; then succeed → sticky success") {
    val program = for
      session <- PkceLoginSession.make
      _ <- session.start("ver-2", "st-2")
      taken <- session.take("st-2")
      // Consumed: a second take (browser replay) finds nothing and must NOT
      // clobber the flow while not pending.
      replay <- session.take("st-2")
      _ <- session.succeed
      st <- session.statusJson
    yield (taken, replay, st)
    val (taken, replay, json) = program.unsafeRunSync()
    assertEquals(taken, Some("ver-2"))
    assertEquals(replay, None)
    assertEquals(json, Json.obj("status" -> "success".asJson))
  }

  test("fail stores the message; next start resets to pending") {
    val program = for
      session <- PkceLoginSession.make
      _ <- session.start("ver-3", "st-3")
      _ <- session.take("st-3")
      _ <- session.fail("token exchange failed: invalid_grant")
      err <- session.statusJson
      _ <- session.start("ver-4", "st-4")
      pending <- session.statusJson
    yield (err, pending)
    val (err, pending) = program.unsafeRunSync()
    // 缺陷 A：`fail(message)` 兼容面 —— 该串进**日志**留档（不再上用户可见面），错误态
    // 带兜底分类码 + 三段式文案。原判据（fail 粘性：下一次 start 前一直可读）逐字保留。
    assertEquals(err.hcursor.downField("status").as[String], Right("error"))
    assertEquals(err.hcursor.downField("code").as[String], Right("login-failed"))
    assert(
      err.hcursor.downField("error").as[String].toOption.exists(_.contains("诊断码：login-failed")),
      s"error 串必须承载三段式: ${err.hcursor.downField("error").focus}"
    )
    assertEquals(pending, Json.obj("status" -> "pending".asJson))
  }

  test("expired attempt reads as state mismatch (clean error, no verifier)") {
    val program = for
      session <- PkceLoginSession.make
      // Created 16 minutes ago — past the 15 min window.
      _ <- session.startAt("ver-old", "st-old", System.currentTimeMillis() - (16 * 60 * 1000L))
      taken <- session.take("st-old")
      st <- session.statusJson
    yield (taken, st)
    val (taken, json) = program.unsafeRunSync()
    assertEquals(taken, None)
    assertEquals(json.hcursor.downField("status").as[String], Right("error"))
  }

  test("stray callback with no attempt: idle stays idle (no phantom error), error only while pending") {
    val program = for
      session <- PkceLoginSession.make
      stray <- session.take("anything")
      idle <- session.statusJson
    yield (stray, idle)
    val (stray, json) = program.unsafeRunSync()
    assertEquals(stray, None)
    assertEquals(json, Json.obj("status" -> "idle".asJson))
  }

  // ── DeviceCredential schema evolution (backward compatible) ────────────

  private val legacyJson =
    """{"serverUrl":"https://neblink.example","networkId":"n-1","deviceId":"d-1","deviceToken":"tok"}"""

  test("legacy device.json (no logto block) decodes with logto=None") {
    import io.circe.parser.decode
    val decoded = decode[DeviceCredential](legacyJson)
    assertEquals(
      decoded,
      Right(DeviceCredential("https://neblink.example", "n-1", "d-1", "tok", None))
    )
  }

  test("round-trip with a logto block keeps the refresh token") {
    import io.circe.syntax.*
    val cred = DeviceCredential(
      "https://neblink.example",
      "n-1",
      "d-1",
      "tok",
      Some(LogtoRefresh("rt-9", 1700000000000L))
    )
    val encoded = cred.asJson.spaces2
    assert(encoded.contains("\"refreshToken\""), "refresh token must serialize")
    assert(!encoded.contains("\"logto\":null"), "absent logto must be omitted, not null")
    val back = io.circe.parser.decode[DeviceCredential](encoded)
    // kaiauth 修法批 ②（2026-09-16）：`deviceToken` 已**停写**（写侧单源化 ⇒ 唯一权威
    // 来源 = config.json，见 `DeviceCredential` 的 DEPRECATED 注记）⇒ 编码串里不再有它，
    // 解码回来的该字段为空串。旧断言 `back == Right(cred)` 因被移除的副本必然不等，
    // 故迁移为**逐面**钉身份面 + refresh 半块（本测试的原判据）完整往返。
    assert(back.isRight, s"the re-encoded credential must decode: $back")
    assertEquals(
      back.toOption.map(c => (c.serverUrl, c.networkId, c.deviceId)),
      Some(("https://neblink.example", "n-1", "d-1"))
    )
    assertEquals(back.toOption.flatMap(_.logto), Some(LogtoRefresh("rt-9", 1700000000000L)))
    assertEquals(back.toOption.map(_.deviceToken), Some(""), "the retired copy must decode as absent")
  }

  test("legacy-shape encoding (logto=None) omits the block entirely") {
    import io.circe.syntax.*
    val encoded =
      DeviceCredential("https://neblink.example", "n-1", "d-1", "tok", None).asJson.spaces2
    // 期望串 = 旧 legacy 形态**减去被停写的 `deviceToken`**（kaiauth 修法批 ②，
    // 2026-09-16）。原判据（logto 缺席必须**省略**而非写成 null）逐字保留。
    assertEquals(
      encoded,
      io.circe.parser
        .parse("""{"serverUrl":"https://neblink.example","networkId":"n-1","deviceId":"d-1"}""")
        .toOption
        .get
        .spaces2
    )
    assert(!encoded.contains("\"deviceToken\""), "the retired deviceToken copy must not be re-encoded")
  }

end PkceLoginSessionSpec
