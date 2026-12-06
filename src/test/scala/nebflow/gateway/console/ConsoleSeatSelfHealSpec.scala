package nebflow.gateway.console

import cats.effect.{IO, Ref}
import cats.syntax.all.*
import io.circe.Json
import munit.CatsEffectSuite
import nebflow.gateway.*

import scala.concurrent.duration.DurationInt

/**
 * 控制台座位 · **自愈批**（2026-12-05 硬阻断报障「一直进不去控制台，点了刷新升级还是反复
 * 显示这张卡」；作者令：僵尸座位必须自愈、文案不许冤枉窗口）。
 *
 * 报障根因（`stand.log` 2026-12-05 14:10:36–14:11:44 逐行实证，本 spec 的 S1 是它的逐字
 * 复原）：
 * {{{
 * 14:10:36.191 instance XvFLKoP9 joined — no takeover (joining page carries no client id (legacy cache));
 *              owner instance 68fb20e7 untouched, recovery notice pushed to the joining page
 * 14:10:36.660 instance 68fb20e7 declared identity in-band — instance account migrated
 *              ← 加入页面就是 owner 自己（同一 clientId），提示已发、却再没有人收回
 * 14:10:46.909 / 14:11:05.612 / 14:11:36.746 / 14:11:44.482 — 每次刷新同样一条
 * }}}
 * 机制：门户腿握手丢 `clientId`（UA 也变成 JDK 默认值 ⇒ `end=-`），加入页面只能以**一次性
 * 的会话票据键**入账 ⇒ 与 owner 键不成同端 ⇒ `Undecidable`；owner 是这台设备的上一跳
 * （`conns` 非空、心跳新鲜）⇒ 不是「死座位」⇒ 向自己推 `consoleRecovery`；随后
 * `takeoverIdentify` 迁到 owner 键，`settle` 被 `cur.contains(key)` 跳过 ⇒ 卡片永不收回。
 *
 * 本 spec 钉死三条不可回退的判据：
 *   S1 提示必须能被收回（`consoleRecoveryClear`，at 相等）——「刷新无效」的直接补洞；
 *   S2/S3 僵尸座位无条件自愈（进程被杀 / 网络断）——不需要人点刷新；
 *   S4 负控：两个**真窗口**照旧被踢（且提示只在可证另有窗口时才指认窗口）。
 */
class ConsoleSeatSelfHealSpec extends CatsEffectSuite:

  private val logger = nebflow.shared.NebflowLogger.forName("test.console-takeover.seat-selfheal")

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

  private def atOf(json: Json): Option[Long] = json.hcursor.downField("at").as[Long].toOption

  private val sidOwner = "session-owner-0001"
  private val sidReload1 = "session-reload-1111"
  private val sidReload2 = "session-reload-2222"
  private val cidPhone = "client-phone-68fb20e7" // 报障现场那条稳定 clientId（脱敏同形）
  private val ownerKey = "c:" + cidPhone

  // ── S1 报障现场逐字复原：加入者其实就是 owner，提示必须被收回（不再挡屏） ──────────

  test(
    "S1 reload whose handshake carries no clientId gets a recovery notice, then a CLEAR as soon as identity proves it IS the owner"
  ):
    for
      (reg, sent) <- fixture()
      // owner 先就位（同一台设备的稳定 clientId）
      _ <- reg.onConnect(sidOwner, "conn-owner", Some(cidPhone))
      owner0 <- reg.owner
      // 第一次刷新：门户腿握手没有 clientId ⇒ 一次性会话票据键入账
      _ <- reg.onConnect(sidReload1, "conn-reload-1", None)
      owner1 <- reg.owner
      notices1 <- framesTo(sent, "conn-reload-1")
      notice <- IO(notices1.filter(_.hcursor.downField("type").as[String].toOption.contains("consoleRecovery")))
      // 身份在带到达 ⇒ 迁到 owner 键 ⇒ 提示必须当场收回
      holder1 <- reg.onIdentify(sidReload1, "conn-reload-1", Some(cidPhone))
      types1 <- typesTo(sent, "conn-reload-1")
      owner2 <- reg.owner
      cleared <- framesTo(sent, "conn-reload-1").map(
        _.filter(_.hcursor.downField("type").as[String].toOption.contains("consoleRecoveryClear"))
      )
      // 第二次刷新（作者说的「反复显示」）：同样必须收场为 clear，不能停在卡上
      _ <- reg.onConnect(sidReload2, "conn-reload-2", None)
      _ <- reg.onIdentify(sidReload2, "conn-reload-2", Some(cidPhone))
      types2 <- typesTo(sent, "conn-reload-2")
      owner3 <- reg.owner
    yield
      assertEquals(owner0, Some(ownerKey))
      // 身份未到时：如实发一条提示（不许静默零帧），owner 不动
      assertEquals(owner1, Some(ownerKey))
      assertEquals(notice.size, 1, s"expected exactly one recovery notice, got ${notices1.map(_.noSpaces)}")
      // `other=false`：身份不可证 ⇒ 前端禁用「另一个已打开的窗口」那句（不冤枉窗口）
      assertEquals(notice.head.hcursor.downField("other").as[Boolean].toOption, Some(false))
      assertEquals(holder1, Some(ownerKey))
      // 关键判据：确认 owner 之后必须收到回收帧，且 at 与提示帧相等（只收自己那张）
      assertEquals(cleared.size, 1, s"recovery notice was never retracted: $types1")
      assertEquals(atOf(cleared.head), atOf(notice.head))
      assertEquals(owner2, Some(ownerKey))
      // 「反复显示」不再可能：每一轮都以 clear 收场
      assert(types2.contains("consoleRecovery"), s"second reload lost its notice: $types2")
      assert(types2.contains("consoleRecoveryClear"), s"second reload was never retracted: $types2")
      assertEquals(owner3, Some(ownerKey))

  // ── S2 占座方进程被杀（连接出账）⇒ 后来者直接即位，零提示、零挡屏 ──────────────────

  test("S2 killed seat holder (connection gone) ⇒ the joining page claims silently, no prompt"):
    for
      (reg, sent) <- fixture()
      _ <- reg.onConnect(sidOwner, "conn-owner", Some(cidPhone))
      _ <- reg.onDisconnect("conn-owner") // 进程被杀 / 标签页关闭 ⇒ 连接出账
      _ <- reg.onConnect(sidReload1, "conn-reload-1", None)
      owner <- reg.owner
      types <- typesTo(sent, "conn-reload-1")
    yield
      assertEquals(owner, Some(sidReload1)) // 无身份也照常即位：座位已空
      assertEquals(types, Nil, "a vacant seat must not produce any card")

  // ── S3 网络断/半开 TCP：座位残龄超阈值 ⇒ 无条件接管（作者令的核心判据） ────────────

  test("S3 half-open seat (no inbound frame past the stale window) ⇒ unconditional takeover with no prompt"):
    for
      // 活动窗故意放宽 ⇒ 只有残龄腿能救人。挂起宽限窗同步压到 40ms：本用例要的是「残龄
      // 到期后的无条件接管」这一腿本身（座位误判批 2026-12-06 把身份可证的座位宽限到
      // SeatSuspendGraceMs，见 ConsoleTakeoverBackgroundResumeSpec R1/R5 的分工）。
      (reg, sent) <- fixture(seatStaleMs = 40L, seatSuspendMs = 40L, activityTtlMs = 600_000L)
      _ <- reg.onConnect(sidOwner, "conn-owner", Some(cidPhone))
      _ <- IO.sleep(80.millis) // 心跳（noteActivity）不再到达 ⇒ 座位残龄超过 40ms
      _ <- reg.onConnect(sidReload1, "conn-reload-1", None)
      owner <- reg.owner
      types <- typesTo(sent, "conn-reload-1")
      ownerFrames <- typesTo(sent, "conn-owner")
    yield
      assertEquals(owner, Some(sidReload1), "a stale seat must be taken over unconditionally")
      assertEquals(types, Nil, "no prompt and no blocking card on the joining page")
      assertEquals(ownerFrames, Nil, "a dead seat gets no takeover card either (nobody is there to read it)")

  // ── S4 负控：两个**真窗口**（两侧身份可证且不同）照旧被踢，且文案指认窗口 ──────────

  test(
    "S4 two provably different live ends ⇒ the incumbent is still kicked (the 'another window' wording stays justified)"
  ):
    for
      (reg, sent) <- fixture()
      _ <- reg.onConnect(sidOwner, "conn-desk", Some("client-desktop-1111"))
      _ <- reg.onConnect("session-phone-2222", "conn-phone", Some(cidPhone))
      owner <- reg.owner
      deskTypes <- typesTo(sent, "conn-desk")
      phoneTypes <- typesTo(sent, "conn-phone")
    yield
      assertEquals(owner, Some(ownerKey), "last writer wins for two real windows")
      assertEquals(deskTypes, List("takeover"), "the displaced real window is told to move")
      assertEquals(phoneTypes, Nil, "the joiner is not told anything: it got the seat")

  // ── S5 判据单测（单源函数，防两份拷贝漂移） ─────────────────────────────────────

  test("S5 seatVacant / provablyAnother criteria are single-sourced and directional"):
    val now = 1_000_000L
    def inst(lastActivity: Long, conns: Set[String] = Set("c1"), cid: Option[String] = Some("a")) =
      ConsoleTakeover.Instance("k", "s", cid, conns, lastActivity, lastActivity = lastActivity)
    assert(ConsoleTakeover.seatVacant(None, now, 90_000L), "no account at all ⇒ seat is vacant")
    assert(!ConsoleTakeover.seatVacant(Some(inst(now)), now, 90_000L), "a fresh heartbeat keeps the seat")
    assert(!ConsoleTakeover.seatVacant(Some(inst(now - 89_000L)), now, 90_000L))
    assert(ConsoleTakeover.seatVacant(Some(inst(now - 91_000L)), now, 90_000L))
    // 残龄窗 = 心跳 30s × 2 + 30s（作者口径），不得悄悄调大（调大 = 挡人的时间变长）
    assertEquals(ConsoleTakeover.SeatStaleMs, 90_000L)
    assert(ConsoleTakeover.provablyAnother(Some(inst(0, cid = Some("a"))), Some(inst(0, cid = Some("b")))))
    assert(!ConsoleTakeover.provablyAnother(Some(inst(0, cid = Some("a"))), Some(inst(0, cid = Some("a")))))
    assert(!ConsoleTakeover.provablyAnother(Some(inst(0, cid = None)), Some(inst(0, cid = Some("b")))))
