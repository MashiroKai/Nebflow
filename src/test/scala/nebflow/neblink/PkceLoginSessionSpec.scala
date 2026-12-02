package nebflow.neblink

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import munit.FunSuite
import nebflow.neblink.identity.*
import nebflow.neblink.logto.*

/**
 * PKCE login slot state machine (登录架构批：单飞单槽 → 有界多槽，2026-12-02) +
 * DeviceCredential backward compatibility (stage 2, 2026-08-28).
 */
class PkceLoginSessionSpec extends FunSuite:

  private def statusName(s: PkceLoginSession.Status): String = s.name

  test("start → new slot pending; a stray state hits nobody (slot stays pending)") {
    val program = for
      session <- PkceLoginSession.make
      slotId <- session.start("ver-1", "st-1")
      p <- session.current.map(statusName)
      stray <- session.takeFlight("wrong") // 无主 state：不归属任何槽
      st <- session.statusJson
    yield (slotId, p, stray, st)
    val (slotId, pending, stray, json) = program.unsafeRunSync()
    assertEquals(pending, "pending")
    assertEquals(stray, None)
    // 多槽批（2026-12-02）：杂散回调不再把全局打成 error（修前单飞槽语义）——
    // 它不归属任何槽，pending 槽零感知；槽 id 加法字段照常在 wire 上。
    assertEquals(json.hcursor.downField("status").as[String], Right("pending"))
    assertEquals(json.hcursor.downField("slotId").as[String], Right(slotId))
  }

  test("automatic return target is bound to state and consumed only once (slot-scoped)") {
    val (first, second) = (for
      session <- PkceLoginSession.make
      _ <- session.start("v", "s", Some("https://mystand.space/settings"))
      first <- session.takeFlight("s")
      second <- session.takeFlight("s") // 已消费 state 的回放
    yield (first, second)).unsafeRunSync()
    assertEquals(first.map(_._2.returnTo), Some(Some("https://mystand.space/settings")))
    assertEquals(second, None)
  }

  test("takeFlight hit → (slotId, flight); replay while pending flips that slot to error") {
    val program = for
      session <- PkceLoginSession.make
      slotId <- session.start("ver-2", "st-2")
      taken <- session.takeFlight("st-2")
      // Consumed: a second take (browser replay) finds nothing and must NOT
      // clobber the flow while not pending.
      replay <- session.takeFlight("st-2")
      st <- session.statusJsonFor(Some(slotId))
    yield (slotId, taken, replay, st)
    val (slotId, taken, replay, json) = program.unsafeRunSync()
    assertEquals(taken.map(_._1), Some(slotId))
    assertEquals(taken.map(_._2.verifier), Some("ver-2"))
    assertEquals(replay, None)
    // 回放语义：槽还 Pending ⇒ 该槽翻 error（CallbackStateInvalid）。
    assertEquals(json.hcursor.downField("status").as[String], Right("error"))
    assertEquals(json.hcursor.downField("code").as[String], Right("callback-state-invalid"))
  }

  test("takeover flag rides the flight through takeFlight") {
    val taken = (for
      session <- PkceLoginSession.make
      _ <- session.start("v-tk", "st-tk", None, takeover = true)
      taken <- session.takeFlight("st-tk")
    yield taken.map(_._2.takeover)).unsafeRunSync()
    assertEquals(taken, Some(true))
  }

  test("fail is slot-scoped and sticky; a NEW slot starts pending without touching the old one") {
    val program = for
      session <- PkceLoginSession.make
      slotA <- session.start("ver-3", "st-3")
      _ <- session.takeFlight("st-3")
      _ <- session.fail(slotA, "token exchange failed: invalid_grant")
      errA <- session.statusJsonFor(Some(slotA))
      slotB <- session.start("ver-4", "st-4")
      pending <- session.statusJson // 无 slot = latest 槽（legacy 形状）
      errAAfterB <- session.statusJsonFor(Some(slotA))
    yield (slotA, slotB, errA, pending, errAAfterB)
    val (slotA, slotB, errA, pending, errAAfterB) = program.unsafeRunSync()
    assert(slotA != slotB, "each start mints a fresh slot id")
    // 缺陷 A：`fail` 兼容面 —— 自由串进**日志**留档，错误态带兜底分类码 + 三段式。
    assertEquals(errA.hcursor.downField("status").as[String], Right("error"))
    assertEquals(errA.hcursor.downField("code").as[String], Right("login-failed"))
    assert(
      errA.hcursor.downField("error").as[String].toOption.exists(_.contains("诊断码：login-failed")),
      s"error 串必须承载三段式: ${errA.hcursor.downField("error").focus}"
    )
    assertEquals(pending.hcursor.downField("status").as[String], Right("pending"))
    assertEquals(pending.hcursor.downField("slotId").as[String], Right(slotB))
    // 槽域粘性：新槽 start 不清旧槽的 error（修前单飞槽 = 新 start 顶掉旧结果）。
    assertEquals(errAAfterB.hcursor.downField("status").as[String], Right("error"))
    assertEquals(errAAfterB.hcursor.downField("slotId").as[String], Right(slotA))
  }

  test("expired attempt reads as state mismatch on its own slot (clean error, no verifier)") {
    val program = for
      session <- PkceLoginSession.make
      // Created 16 minutes ago — past the 15 min window.
      slotId <- session.startAt("ver-old", "st-old", System.currentTimeMillis() - (16 * 60 * 1000L))
      taken <- session.takeFlight("st-old")
      st <- session.statusJson
    yield (slotId, taken, st)
    val (slotId, taken, json) = program.unsafeRunSync()
    assertEquals(taken, None)
    assertEquals(json.hcursor.downField("status").as[String], Right("error"))
    assertEquals(json.hcursor.downField("slotId").as[String], Right(slotId))
  }

  test("stray callback with no attempt: idle stays idle (no phantom error)") {
    val program = for
      session <- PkceLoginSession.make
      stray <- session.takeFlight("anything")
      idle <- session.statusJson
    yield (stray, idle)
    val (stray, json) = program.unsafeRunSync()
    assertEquals(stray, None)
    assertEquals(json, Json.obj("status" -> "idle".asJson))
  }

  // ── 登录架构批新增：三入口并发 / 未知槽 / 淘汰 / 粘性回放（2026-12-02）───

  test("three concurrent entries (stand start / stand login / 官网自动登录) never clobber each other") {
    val program = for
      session <- PkceLoginSession.make
      // 三个入口各自 start（审计问题 #5 修前：共用一槽，后者顶前者）。
      slotStart <- session.start("v-start", "st-start")
      slotCli <- session.start("v-cli", "st-cli")
      slotWeb <- session.start("v-web", "st-web", Some("https://mystand.space/profile"))
      // 官网腿的回调先落（state 精确归位到自己的槽）。
      webHit <- session.takeFlight("st-web")
      // 另两腿互踩归零：stand start 的槽照常成功、CLI 槽照常失败。
      _ <- session.succeed(slotStart)
      _ <- session.failClassified(slotCli, CredentialFailure.TokenExchangeFailed, "raw")
      startSt <- session.statusJsonFor(Some(slotStart))
      cliSt <- session.statusJsonFor(Some(slotCli))
      webSt <- session.statusJsonFor(Some(slotWeb))
    yield (slotWeb, webHit, startSt, cliSt, webSt)
    val (slotWeb, webHit, startSt, cliSt, webSt) = program.unsafeRunSync()
    assertEquals(webHit.map(_._1), Some(slotWeb))
    assertEquals(webHit.map(_._2.verifier), Some("v-web"))
    assertEquals(startSt.hcursor.downField("status").as[String], Right("success"))
    assertEquals(cliSt.hcursor.downField("status").as[String], Right("error"))
    assertEquals(cliSt.hcursor.downField("code").as[String], Right("token-exchange-failed"))
    // 官网腿消费后、其余两腿完成前：它的槽仍粘着 Pending（不被别人的终态清场）。
    assertEquals(webSt.hcursor.downField("status").as[String], Right("pending"))
    assertEquals(webSt.hcursor.downField("slotId").as[String], Right(slotWeb))
  }

  test("unknown/pruned slot id answers the terminal superseded") {
    val program = for
      session <- PkceLoginSession.make
      st <- session.statusJsonFor(Some("no-such-slot"))
      withId <- session.statusJsonFor(None) // 无槽时 latest = idle
    yield (st, withId)
    val (st, idle) = program.unsafeRunSync()
    assertEquals(st, Json.obj("status" -> "superseded".asJson, "slotId" -> "no-such-slot".asJson))
    assertEquals(idle, Json.obj("status" -> "idle".asJson))
  }

  test("slot cap: the oldest slot is evicted by the next start beyond MaxSlots") {
    val program = for
      session <- PkceLoginSession.make
      oldest <- session.start("v-0", "st-0")
      // 再灌 MaxSlots 个 ⇒ 最旧者被逐出。
      rest <- (1 to PkceLoginSession.MaxSlots).toList.traverse(i => session.start(s"v-$i", s"st-$i"))
      evicted <- session.statusJsonFor(Some(oldest))
      fresh <- session.statusJsonFor(Some(rest.last))
      latest <- session.statusJson
    yield (oldest, evicted, fresh, latest)
    val (oldest, evicted, fresh, latest) = program.unsafeRunSync()
    assertEquals(evicted, Json.obj("status" -> "superseded".asJson, "slotId" -> oldest.asJson))
    assertEquals(fresh.hcursor.downField("status").as[String], Right("pending"))
    assertEquals(
      latest.hcursor.downField("slotId").as[String],
      Right(fresh.hcursor.downField("slotId").as[String].toOption.get)
    )
  }

  test("post-outcome replay never clobbers the sticky success/error the poller is about to read") {
    val program = for
      session <- PkceLoginSession.make
      slotId <- session.start("v-rp", "st-rp")
      _ <- session.takeFlight("st-rp")
      _ <- session.succeed(slotId)
      replay <- session.takeFlight("st-rp") // 成功落地后的浏览器重放
      st <- session.statusJsonFor(Some(slotId))
    yield (replay, st)
    val (replay, json) = program.unsafeRunSync()
    assertEquals(replay, None)
    // 粘性：重放不清 success（CLI 轮询方还能读到真实结局）。
    assertEquals(json.hcursor.downField("status").as[String], Right("success"))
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
