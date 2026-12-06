package nebflow.gateway.console

import cats.effect.{IO, Ref}
import cats.syntax.all.*
import io.circe.Json
import munit.CatsEffectSuite
import nebflow.gateway.ConsoleTakeover

import scala.concurrent.duration.*

/**
 * 控制台单实例 · **后台挂起不是座位丢失**（座位误判批 2026-12-06）。
 *
 * 作者报障（2026-12-06 09:12 逐字）：「我们控制台的被挤掉的 重新接管的这个判断逻辑的设计
 * 应该还有问题 我没有在其他设备上接管 就是在手机浏览器上看 可能我切到其他app了 然后回来
 * 就显示 要重新接管」。要点：**没有第二端来抢**，只是一部手机切后台再回前台。
 *
 * 生产实证（`stand.log` 2026-12-06）：
 * ```
 * 08:49:06 seat takeover: stale=116s — instance 1ywxhv2l took the seat unconditionally
 *          (owner 68fb20e7 has sent nothing for 116s > 90s)      ← 一次普通的「切后台两分钟」
 * 09:09:53 instance c28fb1f2 took over from 68fb20e7 — takeover pushed to 0 known conn(s);
 *          notice pending until ack                               ← 自动化页顶掉后台挂起的手机
 * 09:10:13 instance 1ywxhv2l claimed from a dead seat (68fb20e7 has no live console: conns=0)
 * 09:10:13 (identity migrated) → 补推那张 pending 的 takeover 卡   ← 手机回前台看到「被挤掉」
 * 09:10:16 http retake ok (client=68fb20e7)                        ← 作者点了【重新接管】
 * ```
 * 结构成因：手机 hidden 期本页一个 ping 都不发（`web/js/ws.js` HB 腿跳过整拍 + 浏览器掐定时器），
 * 服务端只看到「入站帧静默」；而 `seatVacant`(90s) / `incumbentDead`(120s) 都把静默当「座位空出 /
 * 持有者死了」，两个窗都在一次普通后台行程之内 ⇒ 必误判。
 *
 * 本 spec 钉死（作者令：座位是否丢失以「是否存在另一个 clientId 实际持有」为准，不是心跳静默；
 * **且不许用「一律不弹卡」或「一律延长超时」糊过去——负控腿必须证明真接管仍能报出来**）：
 *   R1 宽限窗内身份可证的座位不算空出、不算死座位（后台挂起被正确归因）；
 *   R2 负控：同一个宽限窗内，**另一个 clientId** 真实接管 ⇒ 照旧弹卡，且文案 reason=other-device；
 *   R3 负控续：自动化页在宽限窗内**不得**顶掉一个后台挂起的人类端（只落观察位）；
 *   R4 宽限窗只针对身份可证的座位：身份不可证的旧缓存座位仍按 90s 残龄无条件接管（不挡人）；
 *   R5 宽限窗确实会到期：超过 SeatSuspendGraceMs ⇒ 仍无条件接管（不是「一律不接管」）；
 *   R6 回前台续租（带声明腿 + hiddenMs）：零弹卡、零 takeover 帧，只定向收回一张可能已上屏的卡；
 *   R7 负控：座位真的在别人手里时，回前台续租**不收回**那张卡（该弹的照弹）。
 */
class ConsoleTakeoverBackgroundResumeSpec extends CatsEffectSuite:

  private val logger = nebflow.shared.NebflowLogger.forName("test.console-takeover.background-resume")

  /** 另一台设备（桌面 Safari）：端指纹与手机不同 ⇒ 身份可证是另一个端。 */
  private val uaDesk =
    "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.0 Safari/605.1.15"

  private val uaPhone =
    "Mozilla/5.0 (iPhone; CPU iPhone OS 18_7 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.0 Mobile/15E148 Safari/604.1"
  private val uaHeadless =
    "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) HeadlessChrome/131.0.0.0 Safari/537.36"

  // 报障现场的 clientId 形态（作者手机 c:68fb20e7 / 顶它的自动化页 c28fb1f2）。
  private val cidPhone = "68fb20e7-1111-2222-3333-444455556666"
  private val cidOther = "c28fb1f2-1111-2222-3333-444455556666"
  private val sidPhone = "DZm4M-KS-session"

  private def fixture(
    seatStaleMs: Long = ConsoleTakeover.SeatStaleMs,
    seatSuspendMs: Long = ConsoleTakeover.SeatSuspendGraceMs,
    activityTtlMs: Long = ConsoleTakeover.ActivityTtlMs
  ): IO[(ConsoleTakeover, Ref[IO, List[(String, Json)]])] =
    for
      sent <- Ref.of[IO, List[(String, Json)]](Nil)
      reg = new ConsoleTakeover(
        (connId, json) => sent.update(_.prepended((connId, json))),
        logger,
        enabled = true,
        activityTtlMs = activityTtlMs,
        seatStaleMs = seatStaleMs,
        seatSuspendMs = seatSuspendMs
      )
    yield (reg, sent)

  private def framesTo(sent: Ref[IO, List[(String, Json)]], connId: String): IO[List[Json]] =
    sent.get.map(_.reverse.collect { case (c, j) if c == connId => j })

  private def typesTo(sent: Ref[IO, List[(String, Json)]], connId: String): IO[List[String]] =
    framesTo(sent, connId).map(_.map(_.hcursor.downField("type").as[String].getOrElse("?")))

  private def reasonOf(json: Json): Option[String] =
    json.hcursor.downField("reason").as[String].toOption

  private def meta(
    cid: Option[String],
    ua: String = uaPhone,
    hiddenMs: Long = 0L
  ): ConsoleTakeover.ClientMeta =
    ConsoleTakeover.ClientMeta(clientId = cid, ua = Some(ua), ip = Some("192.168.1.20"), hiddenMs = hiddenMs)

  // 宽限窗的短形态（spec 用毫秒级）：残龄 40ms / 挂起宽限 5s。
  private val shortStale = 40L
  private val shortGrace = 5_000L

  // ── R1 宽限窗内：身份可证的座位不算空出 ─────────────────────────────────────

  test("R1 a background-suspended identity-known seat is NOT reclaimed while inside the grace window"):
    for
      (reg, sent) <- fixture(seatStaleMs = shortStale, seatSuspendMs = shortGrace, activityTtlMs = 600_000L)
      _ <- reg.onConnect(sidPhone, "conn-phone", meta(Some(cidPhone)))
      _ <- IO.sleep(80.millis) // 心跳静默 80ms > 残龄 40ms，但远小于挂起宽限 5s（= 手机切后台）
      // 同一个 clientId 从后台回来（带声明腿，hiddenMs 申报）
      _ <- reg.onIdentifyDeclared(sidPhone, "conn-phone", Some(meta(Some(cidPhone), hiddenMs = 80L)))
      owner <- reg.owner
      phoneFrames <- typesTo(sent, "conn-phone")
    yield
      assertEquals(owner, Some("c:".concat(cidPhone)), "座位还是那部手机的：静默 ≠ 座位丢失")
      assert(!phoneFrames.contains("takeover"), s"回前台续租绝不许收「被挤掉」：$phoneFrames")
      assertEquals(phoneFrames, List("takeoverClear"), "只定向收回一张可能已上屏的卡，其余零帧")

  // ── R2 负控：真接管仍在同一宽限窗内被报出来 ────────────────────────────────

  test("R2 negative control — a genuinely different clientId still takes over and is reported (other-device)"):
    for
      (reg, sent) <- fixture(seatStaleMs = shortStale, seatSuspendMs = shortGrace, activityTtlMs = 600_000L)
      _ <- reg.onConnect(sidPhone, "conn-phone", meta(Some(cidPhone)))
      _ <- IO.sleep(80.millis) // 手机在后台
      // 另一台设备（不同 UA ⇒ 端指纹可证不同）+ 不同 clientId ⇒ 真接管。
      _ <- reg.onConnect("sid-other", "conn-other", meta(Some(cidOther), ua = uaDesk))
      owner <- reg.owner
      phoneFrames <- framesTo(sent, "conn-phone")
    yield
      assertEquals(owner, Some("c:".concat(cidOther)), "另一个 clientId 实际持有 ⇒ 座位真的易主")
      assertEquals(
        phoneFrames.map(f => f.hcursor.downField("type").as[String].toOption),
        List(Some("takeover")),
        "修法不是「一律不弹卡」：真接管照旧弹"
      )
      assertEquals(phoneFrames.flatMap(reasonOf), List(ConsoleTakeover.TakeoverReasonOtherDevice),
        "文案理由必须可证「另一台设备接管」")

  // ── R3 负控续：自动化页不得顶掉后台挂起的人类端 ─────────────────────────────

  test("R3 an automated page never displaces a background-suspended human console (spectator instead)"):
    for
      // 活动窗/残龄都设成 40ms，挂起宽限 5s：模拟「手机切后台 80ms」= 一个人已经越过活动窗、
      // 但仍在挂起宽限内。旧口径下 prevHumanLive=false ⇒ 自动化页按 Conflict 顶掉手机（报障成因）。
      (reg, sent) <- fixture(seatStaleMs = shortStale, seatSuspendMs = shortGrace, activityTtlMs = 40L)
      _ <- reg.onConnect(sidPhone, "conn-phone", meta(Some(cidPhone)))
      _ <- IO.sleep(80.millis)
      _ <- reg.onConnect("sid-auto", "conn-auto", meta(Some("auto-cid-9"), ua = uaHeadless))
      owner <- reg.owner
      autoFrames <- typesTo(sent, "conn-auto")
      phoneFrames <- typesTo(sent, "conn-phone")
    yield
      assertEquals(owner, Some("c:".concat(cidPhone)),
        "自动化端只落观察位：后台挂起的人仍是「活着的人」（`stand.log` 09:09:53 的误踢在这一腿被挡住）")
      assertEquals(autoFrames, List("consoleRecovery"), "观察位给一条自愈提示（不许静默空页）")
      assertEquals(phoneFrames, Nil, "手机端一条帧都不收：它没有被挤掉")

  // ── R4 宽限窗只给身份可证的座位：旧缓存座位仍按 90s 残龄接管 ────────────────

  test("R4 an identity-less (legacy cache) seat keeps the 90s residual-age takeover — no one is blocked"):
    for
      (reg, sent) <- fixture(seatStaleMs = shortStale, seatSuspendMs = shortGrace)
      // 门户腿/老缓存页：握手不带 clientId ⇒ 座位键 = 会话 id
      _ <- reg.onConnect(sidPhone, "conn-legacy", ConsoleTakeover.ClientMeta(None, Some(uaPhone), Some("192.168.1.20")))
      _ <- IO.sleep(80.millis)
      _ <- reg.onConnect("sid-fresh", "conn-fresh", ConsoleTakeover.ClientMeta(None, Some(uaPhone), None))
      owner <- reg.owner
      freshFrames <- typesTo(sent, "conn-fresh")
    yield
      assertEquals(owner, Some("sid-fresh"), "身份不可证的静默无法归因为挂起 ⇒ 仍按残龄无条件接管")
      assertEquals(freshFrames, Nil, "无条件接管：零弹卡、零挡屏")

  // ── R5 宽限窗会到期（不是「一律不接管」）──────────────────────────────────

  test("R5 the grace window does expire — past it the seat is taken over unconditionally"):
    for
      (reg, sent) <- fixture(seatStaleMs = shortStale, seatSuspendMs = 60L)
      _ <- reg.onConnect(sidPhone, "conn-phone", meta(Some(cidPhone)))
      _ <- IO.sleep(120.millis) // 超过 60ms 挂起宽限
      _ <- reg.onConnect("sid-other", "conn-other", meta(Some(cidOther), ua = uaDesk))
      owner <- reg.owner
      phoneFrames <- typesTo(sent, "conn-phone")
    yield
      assertEquals(owner, Some("c:".concat(cidOther)), "宽限到期 ⇒ 残龄腿照旧无条件接管")
      assertEquals(phoneFrames, Nil, "残龄接管不弹卡（没有人需要被问）")

  // ── R6 回前台续租：零弹卡、零 takeover 帧，只定向收回一张卡 ────────────────

  test("R6 returning from background with the same clientId renews silently (clear-only, zero takeover)"):
    for
      (reg, sent) <- fixture(seatStaleMs = shortStale, seatSuspendMs = shortGrace)
      _ <- reg.onConnect(sidPhone, "conn-phone", meta(Some(cidPhone)))
      _ <- IO.sleep(80.millis)
      // 手机回前台：握手腿不带 clientId（门户腿），先在会话退路键上入账 ⇒ 身份随后在带到达
      _ <- reg.onConnect(sidPhone, "conn-back", ConsoleTakeover.ClientMeta(None, Some(uaPhone), Some("192.168.1.20")))
      _ <- reg.onIdentifyDeclared(sidPhone, "conn-back", Some(meta(Some(cidPhone), hiddenMs = 118_000L)))
      owner <- reg.owner
      backFrames <- typesTo(sent, "conn-back")
    yield
      assertEquals(owner, Some("c:".concat(cidPhone)), "座位未变：续租不是让位")
      assert(!backFrames.contains("takeover"), s"回前台绝不许收「被挤掉」：${backFrames}")
      assertEquals(backFrames.count(_ == "takeoverClear"), 1,
        "定向收回一张可能已上屏的卡（一次且只一次）")

  // ── R7 负控：座位在别人手里时，续租不收回那张卡 ────────────────────────────

  test("R7 negative control — resume does NOT retract the card when another clientId holds the seat"):
    for
      (reg, sent) <- fixture(seatStaleMs = shortStale, seatSuspendMs = shortGrace)
      _ <- reg.onConnect(sidPhone, "conn-phone", meta(Some(cidPhone)))                       // 手机先占
      _ <- reg.onConnect("sid-desk", "conn-desk", meta(Some(cidOther), ua = uaDesk))         // 另一台设备真接管
      before <- reg.owner
      // 手机这时候才带着「我在后台」的申报回来（门户腿先到会话键，身份随后在带）
      _ <- reg.onConnect(sidPhone, "conn-back", ConsoleTakeover.ClientMeta(None, Some(uaPhone), Some("192.168.1.20")))
      _ <- reg.onIdentifyDeclared(sidPhone, "conn-back", Some(meta(Some(cidPhone), hiddenMs = 300_000L)))
      after <- reg.owner
      backFrames <- typesTo(sent, "conn-back")
      reasons <- framesTo(sent, "conn-back").map(_.flatMap(reasonOf))
    yield
      assertEquals(before, Some("c:".concat(cidOther)))
      assertEquals(after, Some("c:".concat(cidOther)), "座位不属于它 ⇒ 续租不夺位（旧主回连不反抢）")
      assert(backFrames.contains("takeover"), s"该弹的卡照弹：${backFrames}")
      assert(!backFrames.contains("takeoverClear"), s"别人的座位不许被续租收回：${backFrames}")
      assert(reasons.contains(ConsoleTakeover.TakeoverReasonOtherDevice),
        s"可证另一台设备接管 ⇒ 文案走 other-device 腿：$reasons")

  // ── R8 判据单测（单源函数，防两份拷贝漂移）────────────────────────────────

  test("R8 sameClientId / takeoverReason are single-sourced and directional"):
    def inst(cid: Option[String]) = ConsoleTakeover.Instance(
      holder = "k",
      sessionId = "s",
      clientId = cid,
      conns = Set("c1"),
      lastSeen = 0L,
      lastActivity = 0L
    )
    assert(ConsoleTakeover.sameClientId(Some(inst(Some("a"))), Some(inst(Some("a")))))
    assert(!ConsoleTakeover.sameClientId(Some(inst(Some("a"))), Some(inst(Some("b")))))
    assert(!ConsoleTakeover.sameClientId(Some(inst(None)), Some(inst(None))), "身份缺席 ≠ 同一个端（不猜）")
    assertEquals(ConsoleTakeover.SeatSuspendGraceMs, 600_000L, "挂起宽限窗 = 10 分钟（与陈旧账清扫窗同量级）")
    assertEquals(ConsoleTakeover.SeatStaleMs, 90_000L, "身份不可证的残龄窗不动：90s")
    assertEquals(
      ConsoleTakeover.takeoverReason(Some(inst(Some("a"))), Some(inst(Some("b")))),
      ConsoleTakeover.TakeoverReasonOtherDevice
    )
    assertEquals(
      ConsoleTakeover.takeoverReason(Some(inst(Some("a"))), Some(inst(None))),
      ConsoleTakeover.TakeoverReasonInterrupted
    )
    // 文案两腿必须是两条不同的句子（作者令：不许共用一句）
    assertEquals(ConsoleTakeover.TakeoverReasonOtherDevice == ConsoleTakeover.TakeoverReasonInterrupted, false)
