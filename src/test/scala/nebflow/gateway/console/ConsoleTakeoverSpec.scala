package nebflow.gateway.console

import cats.effect.{IO, Ref}
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import munit.CatsEffectSuite
import nebflow.gateway.*

/**
 * 控制台单实例 · 接管注册表 spec（2026-10-27 批，设计稿
 * `reports/20261027_231456_console-single-instance/DESIGN.md` §10 A1–A8）。
 *
 * 驱动**真实注册表**（假发送缝收帧账），钉六条验收红线：
 * 二进一踢 / 刷新不自杀 / 断线宽限不误踢（含僵尸回收零帧）/ 重新接管反向踢 /
 * 僵尸回收不触发提示 / 总闸关闭=零漂移；另钉 Bearer 直通与帧形。
 */
class ConsoleTakeoverSpec extends CatsEffectSuite:

  private val logger = nebflow.shared.NebflowLogger.forName("test.console-takeover")

  /** 假发送缝：connId → 已收帧列表（序即送达序）。 */
  private def fixture(enabled: Boolean = true): IO[(ConsoleTakeover, Ref[IO, List[(String, Json)]])] =
    for
      sent <- Ref.of[IO, List[(String, Json)]](Nil)
      reg = new ConsoleTakeover(
        (connId, json) => sent.update(_.prepended((connId, json))),
        logger,
        enabled = enabled
      )
    yield (reg, sent)

  /** 假死座位批：注入活动窗（负值 = 入账即「超窗零入站」，钉死座位判据，不靠 sleep）。 */
  private def fixtureWithActivityTtl(
    ttl: Long
  ): IO[(ConsoleTakeover, Ref[IO, List[(String, Json)]])] =
    for
      sent <- Ref.of[IO, List[(String, Json)]](Nil)
      reg = new ConsoleTakeover(
        (connId, json) => sent.update(_.prepended((connId, json))),
        logger,
        enabled = true,
        activityTtlMs = ttl
      )
    yield (reg, sent)

  private def typesOf(sent: Ref[IO, List[(String, Json)]]): IO[List[(String, String)]] =
    sent.get.map(_.reverse.map { case (c, j) => c -> j.hcursor.downField("type").as[String].getOrElse("?") })

  private def framesTo(sent: Ref[IO, List[(String, Json)]], connId: String): IO[List[Json]] =
    sent.get.map(_.reverse.collect { case (c, j) if c == connId => j })

  private val sidA = "session-aaaa-1111"
  private val sidB = "session-bbbb-2222"
  private val sidC = "session-cccc-3333"
  // 浏览器实例身份（误报根修批：真抢占必须「双方身份都可证且不同」才成立，
  // 故 A1/A4/A5/A9/A10/B1/B5 这些真抢占用例一律显式声明不同 clientId）。
  private val cidA = "client-aaaa-1111"
  private val cidB = "client-bbbb-2222"
  private val cidC = "client-cccc-3333"
  private val hA = "c:" + cidA
  private val hB = "c:" + cidB
  // 端指纹：两个**不同**物理端（S5 负控要「双方身份与端指纹都可证且不同」）。
  private val uaA = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) Safari/605.1.15"
  private val uaB = "Mozilla/5.0 (iPhone; CPU iPhone OS 18_7 like Mac OS X) Mobile/15E148"

  // ── A1 二进一踢：B fresh claim ⇒ owner 翻位 + A 活跃连接收 takeover 帧 ──

  test("A1 second fresh session takes over: owner flips, old owner's live conns get takeover frame"):
    for
      (reg, sent) <- fixture()
      _ <- reg.onConnect(sidA, "conn-a1", Some(cidA))
      _ <- reg.onConnect(sidB, "conn-b1", Some(cidB))
      ownerNow <- reg.owner
      aFrames <- framesTo(sent, "conn-a1")
      types <- typesOf(sent)
    yield
      assertEquals(ownerNow, Some(hB), "fresh claim 必胜（互斥权最后写入者胜）")
      assertEquals(aFrames.map(_.hcursor.downField("type").as[String].getOrElse("?")), List("takeover"))
      assert(aFrames.head.hcursor.downField("at").as[Long].isRight, "takeover 帧带 at 戳")
      assertEquals(types, List(("conn-a1", "takeover")), "唯一一帧 = 推给旧主连接；新实例侧零帧（它是接管方，不被踢）")

  // ── A2 刷新不自杀：同会话重连静默续位，零帧 ──

  test("A2 same-session reconnect (refresh) silently resumes: no frame, owner unchanged"):
    for
      (reg, sent) <- fixture()
      _ <- reg.onConnect(sidA, "conn-a1", Some(cidA))
      _ <- reg.onConnect(sidA, "conn-a2", Some(cidA)) // 刷新后新连接（旧连接未及离场也无妨）
      ownerNow <- reg.owner
      types <- typesOf(sent)
    yield
      assertEquals(ownerNow, Some(hA))
      assertEquals(types, Nil, "同会话新连接 = 静默续位，任何方向都零帧")

  // ── A3 断线宽限不误踢：owner 掉线不摘位；同会话重连零帧 ──

  test("A3 owner drop never yields: disconnect keeps ownership, resume is silent"):
    for
      (reg, sent) <- fixture()
      _ <- reg.onConnect(sidA, "conn-a1", Some(cidA))
      _ <- reg.onDisconnect("conn-a1") // 掉线（含 #960 判死回收路径）
      ownerAfterDrop <- reg.owner
      typesAfterDrop <- typesOf(sent)
      _ <- reg.onConnect(sidA, "conn-a2", Some(cidA)) // 宽限内重连（同实例）
      ownerAfterResume <- reg.owner
      typesAfterResume <- typesOf(sent)
    yield
      assertEquals(ownerAfterDrop, Some(hA), "掉线 ≠ 让位：owner 按实例持久")
      assertEquals(typesAfterDrop, Nil, "断线路径零出帧（僵尸回收不触发提示）")
      assertEquals(ownerAfterResume, Some(hA))
      assertEquals(typesAfterResume, Nil, "同会话重连静默续位——抖动误踢结构上不可表达")

  // ── A3b 连接账按键隔离（接管必达批 2026-11-01 作者令①的账本面根因回归钉）：
  // 任一会话断连只摘自己的键，其他会话的连接账原样保留（旧实现 m.collect 把
  // 未命中键整键丢弃 ⇒ 反向踢读空集 ⇒ 旧端无感继续看 =「重新接管不一定生效」）。

  test("A3b a session's disconnect must not wipe other sessions' conn ledger (reverse-kick targets survive)"):
    for
      (reg, _) <- fixture()
      _ <- reg.onConnect(sidA, "conn-a1", Some(cidA))
      _ <- reg.onConnect(sidB, "conn-b1", Some(cidB))
      _ <- reg.onDisconnect("conn-a1") // A 掉线（其键应整键摘除）
      bConns <- reg.connCount(sidB)
      aConns <- reg.connCount(sidA)
    yield
      assertEquals(bConns, 1, "B 的连接账不受 A 断连影响（反向踢目标必须存活）")
      assertEquals(aConns, 0, "A 自身键照常摘净")

  // ── A4 重新接管反向踢 ──

  test("A4 retake flips ownership back and reverse-kicks the new owner"):
    for
      (reg, sent) <- fixture()
      _ <- reg.onConnect(sidA, "conn-a1", Some(cidA))
      _ <- reg.onConnect(sidB, "conn-b1", Some(cidB)) // B 接管，A 落 superseded
      replies <- Ref.of[IO, List[Json]](Nil)
      _ <- reg.handleRetake("conn-a1", j => replies.update(_.prepended(j)))
      ownerNow <- reg.owner
      replyList <- replies.get.map(_.reverse)
      bFrames <- framesTo(sent, "conn-b1")
    yield
      assertEquals(ownerNow, Some(hA), "retake ⇒ owner 翻回")
      assertEquals(
        replyList.map(_.hcursor.downField("ok").as[Boolean].getOrElse(false)),
        List(true),
        "takeoverResult ok=true"
      )
      assertEquals(
        bFrames.map(_.hcursor.downField("type").as[String].getOrElse("?")),
        List("takeover"),
        "反向踢：B 的活跃连接收 takeover 帧"
      )

  // ── A5 旧主回连不反抢：pastOwner 重连落 superseded（本连接收帧，owner 不动）──

  test("A5 past-owner reconnect does NOT auto-reclaim: it lands superseded, owner untouched"):
    for
      (reg, sent) <- fixture()
      _ <- reg.onConnect(sidA, "conn-a1", Some(cidA))
      _ <- reg.onConnect(sidB, "conn-b1", Some(cidB)) // B 接管
      _ <- reg.onDisconnect("conn-a1")
      _ <- reg.onConnect(sidA, "conn-a2", Some(cidA)) // A 旧主回连（机器自动重连，无用户意图）
      ownerNow <- reg.owner
      a2Frames <- framesTo(sent, "conn-a2")
      b1Frames <- framesTo(sent, "conn-b1")
      _ <- reg.handleRetake("conn-a2", _ => IO.unit) // 回连方 retake 即回 active（被踢面的出路）
      ownerAfterRetake <- reg.owner
    yield
      assertEquals(ownerNow, Some(hB), "回连不反抢：B 的所有权不动（防后台标签隐身夺权）")
      assertEquals(
        a2Frames.map(_.hcursor.downField("type").as[String].getOrElse("?")),
        List("takeover"),
        "回连方本连接收 superseded 通知（被踢面，一键 retake）"
      )
      assertEquals(b1Frames.map(_.hcursor.downField("type").as[String].getOrElse("?")), Nil, "B 零打扰")
      assertEquals(ownerAfterRetake, Some(hA))

  // ── A6 僵尸回收不触发提示：回收只摘连接账、无任何帧 ──

  test("A6 zombie recycle (disconnect of every conn) emits zero frames and keeps ownership"):
    for
      (reg, sent) <- fixture()
      _ <- reg.onConnect(sidA, "conn-a1", Some(cidA))
      _ <- reg.onConnect(sidA, "conn-a2", Some(cidA))
      _ <- reg.onDisconnect("conn-a1") *> reg.onDisconnect("conn-a2") // 判死回收全场连接
      ownerNow <- reg.owner
      types <- typesOf(sent)
      count <- reg.connCount(sidA)
    yield
      assertEquals(ownerNow, Some(hA), "全场掉线 owner 仍持久（takeover 唯一发射点 = claim/retake）")
      assertEquals(types, Nil)
      assertEquals(count, 0, "连接账已摘净")

  // ── A4b HTTP 腿（接管必达批 2026-11-01 作者令①）：retakeBySession 同核翻位+反向踢 ──

  test("A4b http-leg retakeBySession flips ownership and reverse-kicks (same core as ws leg)"):
    for
      (reg, sent) <- fixture()
      _ <- reg.onConnect(sidA, "conn-a1", Some(cidA))
      _ <- reg.onConnect(sidB, "conn-b1", Some(cidB)) // B 接管，A 落 superseded
      outcome <- reg.retakeBySession(sidA, Some(cidA))
      ownerNow <- reg.owner
      bFrames <- framesTo(sent, "conn-b1")
    yield
      assert(outcome == ConsoleTakeover.RetakeOutcome.Ok(1), s"ok 且反向踢送达 1 连接（实际 $outcome）")
      assertEquals(ownerNow, Some(hA), "HTTP 腿与 ws 腿同核：owner 翻回")
      assertEquals(
        bFrames.map(_.hcursor.downField("type").as[String].getOrElse("?")),
        List("takeover"),
        "反向踢：B 的活跃连接收 takeover 帧"
      )

  // ── A4c HTTP 腿必达语义：本会话零活连接（ws 死/僵尸/重连窗）照样夺回 ──

  test("A4c http-leg retake lands even with NO live conn for the retaking session"):
    for
      (reg, sent) <- fixture()
      _ <- reg.onConnect(sidA, "conn-a1", Some(cidA))
      _ <- reg.onConnect(sidB, "conn-b1", Some(cidB)) // B 接管
      _ <- reg.onDisconnect("conn-a1") // A 的 ws 死了（后台标签/僵尸回收）
      outcome <- reg.retakeBySession(sidA, Some(cidA)) // 页面还在（HTTP 同源可达）⇒ 必达
      ownerNow <- reg.owner
      bFrames <- framesTo(sent, "conn-b1")
    yield
      assert(outcome == ConsoleTakeover.RetakeOutcome.Ok(1), s"ok（实际 $outcome）")
      assertEquals(ownerNow, Some(hA), "ws 死 ≠ 夺不回：所有权翻回（帧腿结构性缺口的本修）")
      assertEquals(
        bFrames.map(_.hcursor.downField("type").as[String].getOrElse("?")),
        List("takeover"),
        "旧主活连接照常被反向踢"
      )

  // ── A4d already-owner 竞态腿：幂等成功零帧 ──

  test("A4d http-leg retake when already owner is idempotent Ok(0) with zero frames"):
    for
      (reg, sent) <- fixture()
      _ <- reg.onConnect(sidA, "conn-a1", Some(cidA)) // A 即 owner
      outcome <- reg.retakeBySession(sidA, Some(cidA))
      ownerNow <- reg.owner
      types <- typesOf(sent)
    yield
      assert(outcome == ConsoleTakeover.RetakeOutcome.Ok(0), s"幂等 ok、零踢（实际 $outcome）")
      assertEquals(ownerNow, Some(hA))
      assertEquals(types, Nil, "already-owner：零帧")

  // ── A7 总闸关闭 = 现行为零漂移 ──

  test("A7 master switch off: registry is a full no-op (no claims, no frames)"):
    for
      (reg, sent) <- fixture(enabled = false)
      _ <- reg.onConnect(sidA, "conn-a1", Some(cidA))
      _ <- reg.onConnect(sidB, "conn-b1", Some(cidB))
      replies <- Ref.of[IO, List[Json]](Nil)
      _ <- reg.handleRetake("conn-a1", j => replies.update(_.prepended(j)))
      ownerNow <- reg.owner
      types <- typesOf(sent)
      replyList <- replies.get
      // HTTP 腿同闸：Disabled 裁决、零记账零帧。
      httpOutcome <- reg.retakeBySession(sidA, Some(cidA))
      httpOwner <- reg.owner
      httpTypes <- typesOf(sent)
    yield
      assertEquals(ownerNow, None, "总闸关闭不记账")
      assertEquals(types, Nil, "零帧")
      assertEquals(replyList, Nil, "retake 亦 no-op（路由侧关闭时根本不拦截，双保险）")
      assertEquals(
        httpOutcome,
        ConsoleTakeover.RetakeOutcome.Disabled: ConsoleTakeover.RetakeOutcome,
        "总闸关闭 ⇒ HTTP 腿 Disabled"
      )
      assertEquals(httpOwner, None)
      assertEquals(httpTypes, Nil, "HTTP 腿零帧零记账")

  // ── A8 Bearer 直通 + 帧形/判别函数钉 ──

  test("A8 unregistered conn (bearer rail bypass) retake is refused; frame shapes pinned"):
    for
      (reg, sent) <- fixture()
      _ <- reg.onConnect(sidA, "conn-a1", Some(cidA))
      replies <- Ref.of[IO, List[Json]](Nil)
      _ <- reg.handleRetake("conn-ghost", j => replies.update(_.prepended(j))) // 未注册连接
      replyList <- replies.get.map(_.reverse)
    yield
      assertEquals(
        replyList.map(_.hcursor.downField("ok").as[Boolean].getOrElse(true)),
        List(false),
        "未注册连接 retake ⇒ ok:false"
      )
      // 帧形钉（协议面，前端/老客户端兼容面）
      val takeover = ConsoleTakeover.takeoverFrame(1234L)
      assertEquals(takeover.hcursor.downField("type").as[String].getOrElse("?"), "takeover")
      assertEquals(takeover.hcursor.downField("at").as[Long].getOrElse(0L), 1234L)
      val ok = ConsoleTakeover.resultFrame(ok = true)
      assertEquals(ok.hcursor.downField("type").as[String].getOrElse("?"), "takeoverResult")
      assertEquals(ok.hcursor.downField("ok").as[Boolean].getOrElse(false), true)
      // 判别函数：正型/异型/非 JSON
      assert(ConsoleTakeover.isRetakeFrame("""{"type":"takeoverRetake"}"""))
      assert(!ConsoleTakeover.isRetakeFrame("""{"type":"ping"}"""))
      assert(!ConsoleTakeover.isRetakeFrame("not-json"))

  // ── A9 fresh claim 对无活连接的旧主必胜（旧主不在场 = 推送尽力而为）──

  test("A9 fresh claim wins even when the incumbent has no live conn (best-effort push)"):
    for
      (reg, sent) <- fixture()
      _ <- reg.onConnect(sidA, "conn-a1", Some(cidA))
      _ <- reg.onDisconnect("conn-a1") // 旧主已死（休眠/回收）
      _ <- reg.onConnect(sidC, "conn-c1", Some(cidC)) // 第三台进入
      ownerNow <- reg.owner
      types <- typesOf(sent)
    yield
      assertEquals(ownerNow, Some("c:" + cidC), "入口不被旧主僵尸挡住（第二台先弹「已在别处打开」= 语义反了）")
      assertEquals(types, Nil, "无活连接 ⇒ 零帧，旧主下次重连按 pastOwners 落被踢面（最终一致）")

  // ── A10 多标签同会话集体被踢 + retake 面向全会话广播 ──

  test("A10 takeover pushes reach every live conn of the displaced session"):
    for
      (reg, sent) <- fixture()
      _ <- reg.onConnect(sidA, "conn-a1", Some(cidA))
      _ <- reg.onConnect(sidA, "conn-a2", Some(cidA)) // 同浏览器第二标签
      _ <- reg.onConnect(sidB, "conn-b1", Some(cidB))
      aFrames <- framesTo(sent, "conn-a1")
      a2Frames <- framesTo(sent, "conn-a2")
    yield
      assertEquals(aFrames.map(_.hcursor.downField("type").as[String].getOrElse("?")), List("takeover"))
      assertEquals(
        a2Frames.map(_.hcursor.downField("type").as[String].getOrElse("?")),
        List("takeover"),
        "同会话全部活跃连接都收接管帧（模态在两个标签都弹）"
      )

  // ── B1 内容帧闸（2026-10-29 作者令四修 · 隐私面）：superseded 会话断喂内容帧 ──

  test("B1 content gate: superseded session stops receiving data frames; takeover protocol still passes"):
    for
      (reg, _) <- fixture()
      _ <- reg.onConnect(sidA, "conn-a1", Some(cidA))
      _ <- reg.onConnect(sidB, "conn-b1", Some(cidB)) // B 接管，A 落 superseded
      msgOk <- reg.gateFrame(hA, """{"type":"message","text":"hi"}""")
      deltaOk <- reg.gateFrame(hA, """{"type":"textDelta","text":"hi"}""")
      listOk <- reg.gateFrame(hA, """{"type":"sessionList","sessions":[]}""")
      takeOk <- reg.gateFrame(hA, """{"type":"takeover","at":1}""")
      resOk <- reg.gateFrame(hA, """{"type":"takeoverResult","ok":true}""")
      badOk <- reg.gateFrame(hA, "not-json")
    yield
      assert(!msgOk && !deltaOk && !listOk, "superseded：消息/流式/数据面帧一律断喂（隐私面）")
      assert(takeOk && resOk, "接管协议帧放行（重弹 superseded / retake 裁决回执）")
      assert(!badOk, "不可解析帧 fail-closed（隐私面宁断不放）")

  test("B2 content gate: owner session passes every frame"):
    for
      (reg, _) <- fixture()
      _ <- reg.onConnect(sidA, "conn-a1", Some(cidA))
      _ <- reg.onConnect(sidB, "conn-b1", Some(cidB)) // B 接管，但 A 仍问 B 自己的帧
      bMsg <- reg.gateFrame(hB, """{"type":"textDelta","text":"hi"}""")
    yield assert(bMsg, "owner 会话全放行（热路径零解析）")

  test("B3 content gate: master switch off is identity (zero drift)"):
    for
      (reg, _) <- fixture(enabled = false)
      gated <- reg.gateFrame(sidA, """{"type":"textDelta","text":"hi"}""")
    yield assert(gated, "总闸关闭 ⇒ 恒放行（未连接/未注册亦同）")

  test("B4 content gate: owner-unset connect window passes bootstrap frames"):
    for
      (reg, _) <- fixture()
      gated <- reg.gateFrame(sidA, """{"type":"serverConfig","version":"x"}""")
    yield assert(gated, "owner 未定（claim 前引导窗）⇒ 放行——首实例就位前不饿引导帧")

  // ── B5 真实 WsHub 装配语义（WebSocketRoutes 注册同款：广播面逐连接套 gateFrame）──

  test("B5 real WsHub wiring: broadcast stops feeding superseded conns; retake reopens the gate"):
    for
      (reg, _) <- fixture()
      hub = new WsHub()
      aInbox <- Ref.of[IO, List[String]](Nil)
      bInbox <- Ref.of[IO, List[String]](Nil)
      // = WebSocketRoutes 的 gatedWsSend：session 轨连接逐连接套 gateFrame。
      gated = (sid: String, inbox: Ref[IO, List[String]]) =>
        (text: String, isStream: Boolean) =>
          reg.gateFrame(sid, text).flatMap {
            case true => inbox.update(_ :+ text)
            case false => IO.unit
          }
      _ <- reg.onConnect(sidA, "conn-a1", Some(cidA))
      _ <- reg.onConnect(sidB, "conn-b1", Some(cidB)) // B fresh claim ⇒ A superseded
      connA <- hub.register(gated(hA, aInbox))
      connB <- hub.register(gated(hB, bInbox))
      _ <- hub.broadcast(Json.obj("type" -> "textDelta".asJson, "text" -> "secret-1".asJson))
      _ <- hub.sendTo(connA, ConsoleTakeover.takeoverFrame(1L)) // 反向踢/重弹必须可达
      a1 <- aInbox.get
      b1 <- bInbox.get
      // A 重新接管 ⇒ owner 翻回 A：A 的闸放开，B 落 superseded。
      _ <- reg.handleRetake("conn-a1", _ => IO.unit)
      _ <- hub.broadcast(Json.obj("type" -> "textDelta".asJson, "text" -> "secret-2".asJson))
      a2 <- aInbox.get
      b2 <- bInbox.get
    yield
      assertEquals(
        a1.map(io.circe.parser.parse(_).flatMap(_.hcursor.downField("type").as[String]).getOrElse("?")),
        List("takeover"),
        "superseded：内容帧断喂，唯 takeover 帧可达"
      )
      assertEquals(b1.length, 1, "owner（B）照常收到内容帧")
      assert(a2.exists(_.contains("secret-2")), "retake 后 owner 闸自动放开（A 收到新内容帧）")
      assert(b2.length == 1, "B 被反向踢后断喂（第二帧未达 B）")

  // ═══════════════════════════════════════════════════════════════════════
  // 接管误报根修批（2026-11-02 作者报障「没人挤我，也显示被挤」）
  // 日志实证链：同一台设备同一账号，会话过期/静默重座 ⇒ 新 sessionId ⇒ 旧口径
  // 把「自己的新连接」当第二实例，连续 19 次 `took over from <上一次自己> —
  // takeover pushed to 0 conn(s)`（stand.2026-11-02.0.log 12:29–12:53）。
  // 修法 = 实例身份改为浏览器 clientId（会话仅作退路）+ 陈旧账及时清扫。
  // 下列 A11–A16 逐条钉死「宁可少提示，不可误报」。
  // ═══════════════════════════════════════════════════════════════════════

  test("A11 single instance never sees a takeover frame (no self-conflict)"):
    for
      (reg, sent) <- fixture()
      _ <- reg.onConnect(sidA, "conn-a1", Some(cidA))
      ownerNow <- reg.owner
      types <- typesOf(sent)
    yield
      assertEquals(ownerNow, Some("c:" + cidA), "实例键 = clientId（带 c: 前缀）")
      assertEquals(types, Nil, "单实例零帧——不提示")

  // ── A12 静默重座：同 clientId + **新会话 id** ⇒ 静默续位（旧口径的误报主链）──

  test("A12 silent reseat (same clientId, NEW session id) resumes silently — the false-positive root"):
    for
      (reg, sent) <- fixture()
      _ <- reg.onConnect(sidA, "conn-a1", Some(cidA))
      // 会话过期 ⇒ ws.js remintHostSessionAndReload ⇒ 新会话兑换 ⇒ 同一浏览器新连接
      _ <- reg.onDisconnect("conn-a1")
      _ <- reg.onConnect(sidB, "conn-a2", Some(cidA))
      ownerNow <- reg.owner
      types <- typesOf(sent)
    yield
      assertEquals(ownerNow, Some("c:" + cidA), "同 clientId ⇒ 同一实例，owner 不动")
      assertEquals(types, Nil, "换会话不弹提示（旧口径在此连续自踢 19 次）")

  // ── A13 后台恢复/刷新：同 clientId 重连、旧连接尚未离场 ⇒ 零帧 ──

  test("A13 background resume / refresh: same clientId reconnect with stale conn alive stays silent"):
    for
      (reg, sent) <- fixture()
      _ <- reg.onConnect(sidA, "conn-a1", Some(cidA))
      _ <- reg.onConnect(sidA, "conn-a2", Some(cidA)) // 旧连接未及离场（刷新竞态窗）
      ownerNow <- reg.owner
      types <- typesOf(sent)
      n <- reg.connCount(sidA)
    yield
      assertEquals(ownerNow, Some("c:" + cidA))
      assertEquals(types, Nil, "多标签/刷新竞态窗零帧")
      assertEquals(n, 2, "两条连接都在账上（同会话求和）")

  // ── A14 真抢占：两个可证不同的 clientId ⇒ 必须提示，且让出的是**旧的**那个 ──

  test("A14 genuine takeover: two distinct clientIds ⇒ takeover frame to the OLD client only"):
    for
      (reg, sent) <- fixture()
      _ <- reg.onConnect(sidA, "conn-a1", Some(cidA))
      _ <- reg.onConnect(sidB, "conn-b1", Some(cidB)) // 另一台浏览器
      ownerNow <- reg.owner
      aFrames <- framesTo(sent, "conn-a1")
      bFrames <- framesTo(sent, "conn-b1")
    yield
      assertEquals(ownerNow, Some("c:" + cidB), "最后写入者胜")
      assertEquals(
        aFrames.map(_.hcursor.downField("type").as[String].getOrElse("?")),
        List("takeover"),
        "被让出的是旧客户端（A 收 takeover 帧）"
      )
      assertEquals(bFrames, Nil, "接管方零帧（它不是被踢的一方）")

  // ── A15 身份不可证 ⇒ 不提示不踢（假阴性可接受，假阳性不可接受）──

  test("A15 undecidable identity (either side without clientId) never prompts and never kicks"):
    for
      (reg, sent) <- fixture()
      // ① 新任一方无 clientId（老缓存页）
      _ <- reg.onConnect(sidA, "conn-a1", Some(cidA))
      _ <- reg.onConnect(sidB, "conn-b1", None)
      ownerAfterLegacyJoiner <- reg.owner
      frames1 <- framesTo(sent, "conn-a1")
      // ② 旧任一方无 clientId（升级前就在位的页）
      (reg2, sent2) <- fixture()
      _ <- reg2.onConnect(sidA, "conn-a1", None)
      _ <- reg2.onConnect(sidB, "conn-b1", Some(cidB))
      ownerAfterLegacyIncumbent <- reg2.owner
      frames2 <- framesTo(sent2, "conn-a1")
    yield
      assertEquals(ownerAfterLegacyJoiner, Some("c:" + cidA), "身份不可证 ⇒ owner 不动（不误踢）")
      assertEquals(frames1, Nil, "身份不可证 ⇒ 零提示")
      assertEquals(ownerAfterLegacyIncumbent, Some(sidA), "旧任无身份 ⇒ 同样不翻位")
      assertEquals(frames2, Nil, "零提示")

  // ── A16 陈旧账清理：零连接 + 超窗 ⇒ 摘账并清 owner（下一个连接零提示即位）──

  test("A16 stale instance is swept on next connect: owner cleared, zero takeover frame"):
    // staleTtlMs = -1 ⇒ 「任何零连接的实例在下一次入账时即被清扫」，与时钟粒度无关
    // （判据形态不变：零活连接 + 超窗；这里把窗压到 0 以下只为让用例确定）。
    val staleLogger = nebflow.shared.NebflowLogger.forName("test.console-takeover.stale")
    for
      sent <- Ref.of[IO, List[(String, Json)]](Nil)
      reg = new ConsoleTakeover(
        (connId, json) => sent.update(_.prepended((connId, json))),
        staleLogger,
        enabled = true,
        staleTtlMs = -1L
      )
      _ <- reg.onConnect(sidA, "conn-a1", Some(cidA))
      _ <- reg.onDisconnect("conn-a1") // 零活连接
      // 下一位客户端入账时先清扫 ⇒ 旧 owner 已不存在 ⇒ fresh claim（零帧）
      _ <- reg.onConnect(sidB, "conn-b1", Some(cidB))
      ownerNow <- reg.owner
      types <- sent.get.map(_.reverse.map { case (c, j) => c -> j.hcursor.downField("type").as[String].getOrElse("?") })
    yield
      assertEquals(ownerNow, Some("c:" + cidB), "清扫后 owner 是新的首位实例")
      assertEquals(types, Nil, "向一个已不存在的持有者接管 = 零帧零提示（旧口径会把僵尸当活人）")

  // ── A17 内容帧闸跟身份走：可证不同才断喂；不可证照常放行 ──

  test("A17 content gate follows identity: proven-different gated, unprovable passes"):
    for
      (reg, _) <- fixture()
      _ <- reg.onConnect(sidA, "conn-a1", Some(cidA))
      _ <- reg.onConnect(sidB, "conn-b1", Some(cidB)) // B 接管，A superseded（可证不同）
      aMsg <- reg.gateFrame("c:" + cidA, """{"type":"textDelta","text":"hi"}""")
      aTake <- reg.gateFrame("c:" + cidA, """{"type":"takeover","at":1}""")
      bMsg <- reg.gateFrame("c:" + cidB, """{"type":"textDelta","text":"hi"}""")
      // 身份不可证的一端（老缓存页）不得被「无提示但全白」掐死。两种不可证形态
      // 各造一次：owner 无身份（A 有身份）/ 本端无身份（owner 有身份）。
      legacy1 <- fixture().map(_._1)
      _ <- legacy1.onConnect(sidA, "conn-a1", Some(cidA))
      _ <- legacy1.onConnect(sidB, "conn-b1", None) // owner 换成了无身份实例
      legacyOwnerNoId <- legacy1.gateFrame("c:" + cidA, """{"type":"textDelta","text":"hi"}""")
      legacy2 <- fixture().map(_._1)
      _ <- legacy2.onConnect(sidA, "conn-a1", Some(cidA))
      _ <- legacy2.onConnect(sidA, "conn-legacy", None) // 本端无身份、owner 是有身份的同会话
      legacySelfNoId <- legacy2.gateFrame(sidA, """{"type":"textDelta","text":"hi"}""")
    yield
      assert(!aMsg, "可证不同的被顶出端断喂内容帧（隐私面保持）")
      assert(aTake, "接管协议帧放行（重弹/回执可达）")
      assert(bMsg, "owner 全放行")
      assert(legacyOwnerNoId, "owner 无身份 ⇒ 放行（不可证不同就不判 superseded）")
      assert(legacySelfNoId, "本端无身份 ⇒ 放行（宁可少断喂，不可把同一个人误判成闯入者）")

  // ── S1 假死座位：先占位的连接已无活连接 ⇒ 新票据即位，正常下发帧（不零帧） ──
  //
  // 根因实证：作者 2026-12-03 06:48–07:04 iPhone 经官网隧道进控制台，旧连接被中继
  // close-1001 掐断、新连接换新票据进来，verdict 落 `Undecidable("incumbent carries no
  // client id (legacy cache)")` ⇒ `zero frames` ⇒ 页面永久空壳。

  test("S1 dead incumbent (no live conns) + joining page without client id ⇒ takeover instead of zero frames"):
    for
      (reg, sent) <- fixture()
      _ <- reg.onConnect(sidA, "conn-a1", None) // 先占位（老缓存页形态：无 clientId）
      _ <- reg.onDisconnect("conn-a1") // 中继 close-1001 / 僵尸回收：连接已离场
      _ <- reg.onConnect(sidB, "conn-b1", Some(cidB)) // 作者换新票据重连（新身份）
      ownerNow <- reg.owner
      bFrames <- framesTo(sent, "conn-b1")
      gateOpen <- reg.gateFrame(hB, """{"type":"textDelta","text":"hi"}""")
    yield
      assertEquals(ownerNow, Some(hB), "死座位让位：新连接即位，不被旧账钉死在 Undecidable")
      assertEquals(bFrames, Nil, "死座位上没有可推送的连接 ⇒ 任何方向零帧（即位本身不弹窗）")
      assert(gateOpen, "即位后内容帧照常下发（页面不再空壳）")

  // ── S2 假死座位：旧连接还挂着但活动窗外零入站（半开 TCP / 上游未回传断连） ──

  test("S2 dead incumbent (live conn, silent past the activity window) ⇒ takeover"):
    for
      (reg, sent) <- fixtureWithActivityTtl(-1L) // 活动窗为负 ⇒ 入账即视为「超窗无入站」
      _ <- reg.onConnect(sidA, "conn-a1", None) // 先占位，连接还挂着（假死形态）
      _ <- reg.onConnect(sidB, "conn-b1", Some(cidB))
      ownerNow <- reg.owner
      aFrames <- framesTo(sent, "conn-a1")
    yield
      assertEquals(ownerNow, Some(hB), "活动窗外零入站 ⇒ 判死座位，新连接即位")
      assertEquals(aFrames, Nil, "死座位不推 takeover（推给收不到帧的连接只留噪音）")

  // ── S3 负控：旧主仍健康（窗口内有心跳）且身份不可证 ⇒ 新连接**不得**顶掉 ──

  test("S3 negative control: a healthy incumbent with a fresh heartbeat is never displaced by a new ticket"):
    for
      (reg, sent) <- fixture()
      _ <- reg.onConnect(sidA, "conn-a1", None) // 老缓存页形态，只有 session 退路键
      _ <- reg.noteActivity("conn-a1") // 心跳刚拍过（窗口内）
      _ <- reg.onConnect(sidB, "conn-b1", Some(cidB)) // 新票据持有者进入
      ownerNow <- reg.owner
      bFrames <- framesTo(sent, "conn-b1")
      types <- typesOf(sent)
    yield
      assertEquals(ownerNow, Some(sidA), "活座位不许被顶：原有接管规则保持不变")
      assertEquals(
        bFrames.map(_.hcursor.downField("type").as[String].getOrElse("?")),
        List("consoleRecovery"),
        "不可证且旧主活着 ⇒ 只发一条自愈提示帧（绝不许静默零帧）"
      )
      assertEquals(types.map(_._1), List("conn-b1"), "提示帧只发给加入者；旧主零出帧")

  // ── S4 自愈提示帧形 / 协议帧放行 / 旧主退场后恢复 ──

  test("S4 recovery notice: frame shape, protocol-gate pass, and frames resume after the seat frees"):
    for
      (reg, sent) <- fixture()
      _ <- reg.onConnect(sidA, "conn-a1", None)
      _ <- reg.noteActivity("conn-a1")
      _ <- reg.onConnect(sidB, "conn-b1", Some(cidB))
      frame <- framesTo(sent, "conn-b1").map(_.headOption)
      passGate <- reg.gateFrame(hB, """{"type":"consoleRecovery","at":1,"reason":"x"}""")
      // 旧主退场 ⇒ 座位空出来 ⇒ 下一次入账即位，内容恢复
      _ <- reg.onDisconnect("conn-a1")
      _ <- reg.onConnect(sidC, "conn-c1", Some(cidC))
      ownerNow <- reg.owner
      gateAfter <- reg.gateFrame("c:" + cidC, """{"type":"textDelta","text":"hi"}""")
    yield
      val cur = frame.getOrElse(fail("加入者必须收到自愈提示帧"))
      assertEquals(cur.hcursor.downField("type").as[String], Right("consoleRecovery"))
      assertEquals(cur.hcursor.downField("hint").as[String], Right("refresh-or-upgrade"))
      assert(cur.hcursor.downField("at").as[Long].isRight, "提示帧带 at 戳（前端回执消音用）")
      assert(cur.hcursor.downField("reason").as[String].isRight, "提示帧带原因（日志/前端文案同源）")
      assert(passGate, "自愈提示帧属接管协议族，永不被内容闸掐死")
      assertEquals(ownerNow, Some("c:" + cidC), "旧主真正退场后，下一次入账即位")
      assert(gateAfter, "即位后内容恢复")

  // ── S5 负控：活座位 + 双方身份**可证不同** ⇒ 走原有 Conflict 规则，提示帧不放宽内容闸 ──
  //
  // 反面必须同时钉住：自愈提示只给出路，不等于把内容喂给闯入者，也不等于改写既有
  // 冲突规则。双方 clientId 与端指纹都可证且不同 ⇒ 仍是既有 Conflict：新端即位、
  // 旧端收 takeover、被顶出端的内容帧照旧断喂。

  test("S5 negative control: a LIVE seat with provably different identities still follows the Conflict rule"):
    for
      (reg, sent) <- fixture()
      _ <- reg.onConnect(sidA, "conn-a1", ConsoleTakeover.ClientMeta(Some(cidA), Some(uaA), Some("10.0.0.1")))
      _ <- reg.noteActivity("conn-a1")
      _ <- reg.onConnect(sidB, "conn-b1", ConsoleTakeover.ClientMeta(Some(cidB), Some(uaB), Some("10.0.0.2")))
      ownerNow <- reg.owner
      displacedBody <- reg.gateFrame(hA, """{"type":"textDelta","text":"hi"}""")
      displacedProto <- reg.gateFrame(hA, """{"type":"consoleRecovery","at":1}""")
      ownerBody <- reg.gateFrame(hB, """{"type":"textDelta","text":"hi"}""")
      aFrames <- framesTo(sent, "conn-a1")
      bFrames <- framesTo(sent, "conn-b1")
    yield
      assertEquals(ownerNow, Some(hB), "真冲突（可证不同）照旧由新端即位")
      assert(!displacedBody, "被顶出端的内容帧照旧断喂（隐私面不回退）")
      assert(displacedProto, "接管协议族帧可达（重弹/自愈提示不被掐）")
      assert(ownerBody, "新端内容放行")
      assertEquals(
        aFrames.map(_.hcursor.downField("type").as[String].getOrElse("?")),
        List("takeover"),
        "真冲突仍向旧主推 takeover（原有接管规则零漂移）"
      )

  // ── S6 死座位负控补一：活座位 + 自动化端占位 + 不可证真人页进入 ⇒ 真人即位 ──

  test("S6 human page outranks an automated seat even when identity is unprovable"):
    for
      (reg, sent) <- fixture()
      _ <- reg.onConnect(sidA, "conn-a1", ConsoleTakeover.ClientMeta(Some(cidA), Some(uaA), automatedDeclared = true))
      _ <- reg.noteActivity("conn-a1") // 自动化座位活着（正收发）
      _ <- reg.onConnect(sidB, "conn-b1", None) // 老缓存真人页（无 clientId 可证）
      ownerNow <- reg.owner
      bFrames <- framesTo(sent, "conn-b1")
    yield
      assertEquals(ownerNow, Some(sidB), "真人页即位（批 C 同方向：自动化不夺人 ⇒ 人优先于自动化座位）")
      assertEquals(bFrames, Nil, "自动化座位被顶不推 takeover 帧（自动化页不消费提示）")

  // ── S7 负控补二：自动化加入者 + 活座位（不可证）⇒ 批 C 观察位（不夺权）+ 一条自愈提示 ──

  test("S7 automated joiner on a live unprovable seat stays spectator — never a silent page"):
    for
      (reg, sent) <- fixture()
      _ <- reg.onConnect(sidA, "conn-a1", None)
      _ <- reg.noteActivity("conn-a1") // 旧主是不可证页但活着（孤儿浏览器场景：连接在、心跳在）
      _ <- reg.onConnect(sidB, "conn-b1", ConsoleTakeover.ClientMeta(Some(cidB), Some(uaB), automatedDeclared = true))
      ownerNow <- reg.owner
      bFrames <- framesTo(sent, "conn-b1")
      gateOpen <- reg.gateFrame("c:" + cidB, """{"type":"textDelta","text":"hi"}""")
    yield
      // 批 C（同端判据批 2026-11-01）：自动化页不夺活人控制台，落观察位、内容照喂。
      // 插件协议修复批（2026-12-03 作者裁定④）：观察位此前是唯一零帧的加入路径；当那个
      // 「活人」其实是孤儿浏览器时，新页面既非 owner 又无提示 = 无声空页。现在观察位
      // 必须收到恰好一条 consoleRecovery（提示卡），且**仍然零 takeover 帧**（不夺权）。
      assertEquals(ownerNow, Some(sidA), "自动化加入者不顶活座位（批 C）")
      assertEquals(
        bFrames.map(_.hcursor.downField("type").as[String].toOption),
        List(Some("consoleRecovery")),
        "观察位收到且只收到一条自愈提示帧（绝不允许无声空页）"
      )
      assert(gateOpen, "观察位内容闸放行（自动化要看得见内容）")

end ConsoleTakeoverSpec
