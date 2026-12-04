package nebflow.social

import cats.effect.{IO, Ref}
import io.circe.Json
import munit.CatsEffectSuite
import nebflow.bridge.BridgeContext
import nebflow.shared.SessionMeta

import scala.concurrent.duration.DurationInt

/**
 * Offline regression spec for the Feishu bridge adapter (feishubridge batch,
 * 2026-09-25).
 *
 * Deliberately NO network and NO credential (same discipline as
 * [[FeishuChannelSpec]]): the outbound send is a constructor-injected recording
 * function, the allowlist is pinned through the constructor seam, and the SDK
 * receive thread is never started. What is pinned is every routing / gating /
 * accumulation decision the adapter makes; each guard below is
 * red-by-construction if someone removes it (the drop arms of [[FeishuBridgePlugin.intake]],
 * the buffer clearing on interrupted turns, the bound-session filter on the
 * outbound path).
 */
class FeishuBridgePluginSpec extends CatsEffectSuite:

  private def tmpRoot(): os.Path = os.temp.dir(prefix = "nb-feishu-bridge-")

  private def inbound(
    chatId: String,
    text: Option[String],
    sender: Option[String] = None,
    messageType: String = "text",
    contentRaw: String = "",
    mentions: List[FeishuMessage.InboundMention] = Nil,
    parentId: Option[String] = None,
    rootId: Option[String] = None
  ): FeishuMessage.Inbound =
    val raw =
      if contentRaw.nonEmpty then contentRaw
      else text.map(t => Json.obj("text" -> Json.fromString(t)).noSpaces).getOrElse("")
    FeishuMessage
      .inboundFrom(
        eventId = Some("evt_1"),
        messageId = Some("om_1"),
        chatId = Some(chatId),
        messageType = Some(messageType),
        contentRaw = Some(raw),
        createTime = None,
        senderId = sender,
        parentId = parentId,
        rootId = rootId,
        mentions = mentions
      )
      .toOption
      .getOrElse(throw new AssertionError(s"spec fixture could not build an Inbound for $chatId"))

  end inbound

  private def meta(id: String, chatId: Option[String]): SessionMeta =
    SessionMeta(
      id = id,
      name = id,
      createdAt = 0L,
      updatedAt = 0L,
      hasUnread = false,
      bridges = chatId.map(c => Map("feishu" -> Json.obj("chat_id" -> Json.fromString(c)))).getOrElse(Map.empty)
    )

  /**
   * Recording BridgeContext: captures injections, serves a fixed session list,
   * and records updateBridgeConfig calls (the auto-bind persistence leg).
   * feishu-inbound-file 批（2026-11-30）: `injectMessageWithMedia` is OVERRIDDEN
   * to record the media pointer separately (production overrides the same seam
   * in GatewayMain); the text still rides `injectMessage` so every pre-existing
   * injection assertion stays untouched.
   */
  private final class RecordingCtx(sessions: Ref[IO, List[SessionMeta]]) extends BridgeContext:

    val injected: Ref[IO, List[(String, String, Option[String], Option[nebflow.bridge.BridgeOrigin])]] =
      Ref.unsafe[IO, List[(String, String, Option[String], Option[nebflow.bridge.BridgeOrigin])]](Nil)

    val mediaInjections: Ref[IO, List[(String, String, List[nebflow.bridge.BridgeAttachment])]] =
      Ref.unsafe[IO, List[(String, String, List[nebflow.bridge.BridgeAttachment])]](Nil)

    val bound: Ref[IO, List[(String, String, Option[Json])]] =
      Ref.unsafe[IO, List[(String, String, Option[Json])]](Nil)

    def injectMessage(
      sessionId: String,
      content: String,
      senderId: Option[String],
      origin: Option[nebflow.bridge.BridgeOrigin] = None
    ): IO[Unit] =
      injected.update(_ :+ ((sessionId, content, senderId, origin)))

    override def injectMessageWithMedia(
      sessionId: String,
      content: String,
      senderId: Option[String],
      origin: Option[nebflow.bridge.BridgeOrigin] = None,
      attachments: List[nebflow.bridge.BridgeAttachment] = Nil
    ): IO[Unit] =
      mediaInjections.update(_ :+ ((sessionId, content, attachments))) *>
        injectMessage(sessionId, content, senderId, origin)

    def interruptAgent(sessionId: String): IO[Unit] = IO.unit
    def sessionMeta(sessionId: String): IO[Option[SessionMeta]] = IO.none
    def listSessions: IO[List[SessionMeta]] = sessions.get

    def updateBridgeConfig(sessionId: String, platform: String, config: Option[Json]): IO[Unit] =
      bound.update(_ :+ ((sessionId, platform, config)))

  end RecordingCtx

  private def newCtx(
    sessions: List[SessionMeta]
  ): (RecordingCtx, Ref[IO, List[(String, String, Option[String], Option[nebflow.bridge.BridgeOrigin])]]) =
    val ctx = RecordingCtx(Ref.unsafe[IO, List[SessionMeta]](sessions))
    (ctx, ctx.injected)

  /** Recording outbound seam — the spec never touches the network. */
  private final class RecordingSend(ok: Boolean = true):
    val calls: Ref[IO, List[(String, String)]] = Ref.unsafe[IO, List[(String, String)]](Nil)

    val fn: FeishuBridgePlugin.Send = (appId, appSecret, region, receiveId, text) =>
      calls
        .update(_ :+ ((receiveId, text)))
        .map(_ =>
          FeishuChannel.SendResult(
            ok,
            Some("om_out"),
            if ok then 0 else 230001,
            if ok then "ok" else "rejected",
            "2026-09-25T00:00:00Z",
            "chat_id"
          )
        )

  end RecordingSend

  /**
   * Recording fetch seam (feishu-inbound-image batch) — the spec never touches
   * the network. Records `(messageId, fileKey, resourceType)` per call (the
   * secret is never recorded — same zero-secret discipline as production logs)
   * and answers with the behavior seeded per resource key.
   *
   * feishu-image-endpoint 批（2026-11-07）: the recorded triple IS the fix's
   * assertion surface — an inbound resource must be requested WITH its message
   * id and its resource type (`im/v1/messages/:message_id/resources/:file_key`
   * shape), never by the bare key.
   */
  private final class FakeFetch(behavior: String => Either[String, Array[Byte]]):
    val calls: Ref[IO, List[(String, String, String)]] = Ref.unsafe[IO, List[(String, String, String)]](Nil)

    val fn: FeishuBridgePlugin.FetchResource = req =>
      calls.update(_ :+ ((req.messageId, req.fileKey, req.resourceType))).as(behavior(req.fileKey))

  object FakeFetch:
    /** The default for specs that exercise no image: any accidental fetch fails loudly. */
    val never: FeishuBridgePlugin.FetchResource = _ => IO.pure(Left("spec: no fetch expected"))
  end FakeFetch

  private def plugin(
    send: FeishuBridgePlugin.Send,
    allowed: Option[List[String]] = None,
    fetch: FeishuBridgePlugin.FetchResource = FakeFetch.never
  ): FeishuBridgePlugin =
    new FeishuBridgePlugin(
      tmpRoot(),
      send = send,
      pinnedAllowedOpenIds = allowed,
      pinnedCreds = Some(FeishuCredentials.Credential("test-app", "test-secret", "spec")),
      rootSessionGate = Some(_ => true), // 根会话范围缝：钉住剥离行为（与机器配置解耦）
      fetchResource = fetch
    )

  private def delta(sessionId: String, text: String): Json =
    Json.obj(
      "type" -> Json.fromString("textDelta"),
      "sessionId" -> Json.fromString(sessionId),
      "delta" -> Json.fromString(text)
    )

  private def done(sessionId: String): Json =
    Json.obj("type" -> Json.fromString("done"), "sessionId" -> Json.fromString(sessionId))

  /**
   * The (session, text, sender) triple of a recorded injection — the shape the
   * pre-source-marker assertions were written against. The fourth element
   * (the origin descriptor) is asserted separately where it matters.
   */
  private type Injection = (String, String, Option[String], Option[nebflow.bridge.BridgeOrigin])

  private def triples(rs: List[Injection]): List[(String, String, Option[String])] =
    rs.map { case (s, t, snd, _) => (s, t, snd) }

  /** The channel-agnostic origin this bridge announces for a given chat. */
  private def originFor(chatId: String): Option[nebflow.bridge.BridgeOrigin] =
    Some(nebflow.bridge.BridgeOrigin("feishu", FeishuBridgePlugin.ChannelDisplay, Some(chatId)))

  // ───────────────────────────── inbound routing ─────────────────────────────

  test("sensitive transport errors and identifiers do not reach bridge logs or failure responses") {
    val secret = "SENTINEL_PRIVATE_TRANSPORT_7531"
    val logger = org.slf4j.LoggerFactory
      .getLogger("nebflow.social.feishu-bridge")
      .asInstanceOf[ch.qos.logback.classic.Logger]
    val appender = new ch.qos.logback.core.read.ListAppender[ch.qos.logback.classic.spi.ILoggingEvent]
    val (ctx, injected) = newCtx(Nil)
    val p = plugin(
      (_, _, _, _, _) => IO.pure(FeishuChannel.SendResult(false, None, 42, secret, "", "chat_id")),
      fetch = _ => IO.pure(Left(secret))
    )
    import scala.jdk.CollectionConverters.*
    IO { appender.start(); logger.addAppender(appender) }.bracket { _ =>
      for
        _ <- p.routesRef.set(Map(secret -> "s1"))
        _ <- p.intake(ctx, inbound(secret, Some("private body")))
        _ <- p.reply("s1", secret)
        _ <- p.imageArm(ctx, inbound(secret, None, messageType = "image", contentRaw = "{\"image_key\":\"key\"}"), "s1")
        lines <- injected.get
        messages = appender.list.asScala.toList.map(_.getFormattedMessage)
      yield
        assert(messages.exists(_.contains("send rejected")))
        assert(messages.exists(_.contains("image download failed")))
        assert(messages.forall(m => !m.contains(secret) && !m.contains("private body")))
        assert(lines.exists(_._2 == "[图片未取得] 下载失败"))
        assert(lines.forall(x => !x._2.contains(secret)))
    }(_ => IO { logger.detachAppender(appender); appender.stop() })
  }

  test("FB-R1 inbound text from a bound chat injects into the bound session") {
    val (ctx, injected) = newCtx(List(meta("s1", Some("oc_bound"))))
    val p = plugin(RecordingSend().fn)
    for
      _ <- p.rebuildRoutes(ctx)
      _ <- p.intake(ctx, inbound("oc_bound", Some("hello")))
      got <- injected.get
    yield assertEquals(triples(got), List(("s1", "hello", None)))
  }

  test("FB-R2 a chat with no bound session is dropped (no injection, no error)") {
    val (ctx, injected) = newCtx(List(meta("s1", Some("oc_other"))))
    val p = plugin(RecordingSend().fn)
    for
      _ <- p.rebuildRoutes(ctx)
      _ <- p.intake(ctx, inbound("oc_unknown", Some("hello")))
      got <- injected.get
    yield assertEquals(got, List.empty)
  }

  // 🔴 FB-R3 was REWRITTEN by the feishu-inbound-image batch (2026-10-11), not
  // merely renumbered — the same move the inbound-parse batch made. Its old
  // form asserted that an `image` message injects the unrecognised-type
  // placeholder — which was exactly the defect this batch removes (the
  // 2026-10-09 22:3x incident: a Feishu photo reached the session as
  // 「[未识别的消息类型：image] message_id=om_…」). Under the new contract the
  // image arm fetches the bytes by `image_key` (bot credential face, mocked
  // here), lands them under `uploads/<sid>/`, and injects the SAME one-line
  // form the weixin leg's media arm injects — the placeholder is no longer
  // reachable for image at all.
  test("FB-R3 an image message is fetched by image_key, lands under uploads, and injects the media line") {
    val (ctx, injected) = newCtx(List(meta("s1", Some("oc_bound"))))
    val root = tmpRoot()
    val bytes = Array[Byte](0xff.toByte, 0xd8.toByte, 0xff.toByte, 1, 2, 3) // JPEG magic — extension must follow
    val fetch = FakeFetch(_ => Right(bytes))
    val p = new FeishuBridgePlugin(
      root,
      send = RecordingSend().fn,
      pinnedCreds = Some(FeishuCredentials.Credential("test-app", "test-secret", "spec")),
      rootSessionGate = Some(_ => true), // 根会话范围缝：钉住剥离行为（与机器配置解耦）
      fetchResource = fetch.fn
    )
    val image = inbound("oc_bound", None, messageType = "image", contentRaw = """{"image_key":"img_v3_abc"}""")
    for
      _ <- p.rebuildRoutes(ctx)
      _ <- p.intake(ctx, image)
      got <- injected.get
      calls <- fetch.calls.get
    yield
      assertEquals(
        calls,
        List(("om_1", "img_v3_abc", "image")),
        "the fetch rode the pinned credential face AND carried the message id + resource type (messages/resources leg)"
      )
      assertEquals(got.map(_._1), List("s1"), "the message reaches the bound session")
      val body = got.head._2
      assert(
        body == WeixinIlinkBridgePlugin.mediaLine(
          (root / "uploads" / "s1" / "feishu-om_1.jpg").toString,
          Some("image"),
          None
        ),
        s"the injection is the weixin media arm's exact line, at the landed path:\n$body"
      )
      assert(!body.contains("未识别的消息类型"), s"the placeholder is no longer reachable for image:\n$body")
      val landed = root / "uploads" / "s1" / "feishu-om_1.jpg"
      assert(os.exists(landed), s"the image is on disk under the session's uploads dir:\n$landed")
      assertEquals(os.read.bytes(landed).toList, bytes.toList, "the landed bytes are the fetched bytes, untouched")
    end for
  }

  test("FB-R3b a failed download injects the honest failure line — no file, no placeholder, no silence") {
    val (ctx, injected) = newCtx(List(meta("s1", Some("oc_bound"))))
    val root = tmpRoot()
    val fetch = FakeFetch(_ => Left("code=230001 msg=forbidden"))
    val p = new FeishuBridgePlugin(
      root,
      send = RecordingSend().fn,
      pinnedCreds = Some(FeishuCredentials.Credential("test-app", "test-secret", "spec")),
      rootSessionGate = Some(_ => true), // 根会话范围缝：钉住剥离行为（与机器配置解耦）
      fetchResource = fetch.fn
    )
    for
      _ <- p.rebuildRoutes(ctx)
      _ <- p.intake(
        ctx,
        inbound("oc_bound", None, messageType = "image", contentRaw = """{"image_key":"img_v3_bad"}""")
      )
      got <- injected.get
    yield
      assertEquals(got.map(_._1), List("s1"), "the failure is still SESSION-VISIBLE — never a silent drop")
      val body = got.head._2
      assert(body.contains("[图片未取得]"), s"the failure line NAMES the failure:\n$body")
      assert(!body.contains("forbidden"), "upstream text must not enter the response")
      assert(!body.contains("om_1") && !body.contains("img_v3_bad"), "identifiers must not enter the response")
      assert(!body.contains("未识别的消息类型"), "the placeholder is not the failure face")
      assert(
        !os.exists(root / "uploads" / "s1"),
        "a failed download lands nothing — no half-broken file"
      )
    end for
  }

  test("FB-R3f an over-budget image is NOT landed; the session reads the over-limit line") {
    val (ctx, injected) = newCtx(List(meta("s1", Some("oc_bound"))))
    val root = tmpRoot()
    val big = new Array[Byte]((FeishuBridgePlugin.MaxInboundImageBytes + 1).toInt)
    val fetch = FakeFetch(_ => Right(big))
    val p = new FeishuBridgePlugin(
      root,
      send = RecordingSend().fn,
      pinnedCreds = Some(FeishuCredentials.Credential("test-app", "test-secret", "spec")),
      rootSessionGate = Some(_ => true), // 根会话范围缝：钉住剥离行为（与机器配置解耦）
      fetchResource = fetch.fn
    )
    for
      _ <- p.rebuildRoutes(ctx)
      _ <- p.intake(
        ctx,
        inbound("oc_bound", None, messageType = "image", contentRaw = """{"image_key":"img_v3_big"}""")
      )
      got <- injected.get
    yield
      val body = got.head._2
      assert(body.contains("[图片未保存]"), s"the over-limit line is session-visible:\n$body")
      assert(body.contains("大小超限"), s"the line says what and why:\n$body")
      assert(!body.contains("om_1") && !body.contains("img_v3_big"), "identifiers must not enter the response")
      assert(!os.exists(root / "uploads" / "s1"), "an over-budget image lands nothing")
  }

  test("FB-R3g an image event with no image_key names the miss instead of fetching nothing") {
    val (ctx, injected) = newCtx(List(meta("s1", Some("oc_bound"))))
    val root = tmpRoot()
    val fetch = FakeFetch(_ => Right(Array[Byte](1)))
    val p = new FeishuBridgePlugin(
      root,
      send = RecordingSend().fn,
      pinnedCreds = Some(FeishuCredentials.Credential("test-app", "test-secret", "spec")),
      rootSessionGate = Some(_ => true), // 根会话范围缝：钉住剥离行为（与机器配置解耦）
      fetchResource = fetch.fn
    )
    for
      _ <- p.rebuildRoutes(ctx)
      _ <- p.intake(ctx, inbound("oc_bound", None, messageType = "image", contentRaw = """{"text":"no key here"}"""))
      got <- injected.get
      calls <- fetch.calls.get
    yield
      assertEquals(calls, List.empty, "nothing is fetched without a key")
      val body = got.head._2
      assert(body.contains("[图片未取得]"), s"the miss is named:\n$body")
      assert(body.contains("事件未携带 image_key"), s"the reason is readable:\n$body")
  }

  // ───────── feishu-inbound-file 批（2026-11-30）: the file arm ─────────
  // 与 FB-R3 家族同一锚定：夹具全部合成（file_key + file_name + message_id），
  // 下载走 FakeFetch 录制缝——网络与凭据永不触碰。断言面：
  //   · 下载请求 = (message_id, file_key, "file")——本案结构性不可达的 type=file
  //     腿被真正骑上（2026-11-30 09:17：file 事件降级占位、下载从未发起）；
  //   · 落盘在 uploads/<sid>/、原始文件名清洗后保留扩展名；
  //   · 注入 = 微信腿同一 mediaLine（带原始文件名），媒体指针随统一缝走；
  //   · 四类失败（无凭据/无 file_key/下载失败/超限）逐路会话可见、零落盘残留。

  test("FB-FL1 a file message rides the type=file leg, lands with its original name, and injects the media line") {
    val (ctx, injected) = newCtx(List(meta("s1", Some("oc_bound"))))
    val root = tmpRoot()
    val bytes = Array[Byte](0x50.toByte, 0x4b.toByte, 3, 4, 1, 2) // PK — the pptx/docx container shape
    val fetch = FakeFetch(_ => Right(bytes))
    val p = new FeishuBridgePlugin(
      root,
      send = RecordingSend().fn,
      pinnedCreds = Some(FeishuCredentials.Credential("test-app", "test-secret", "spec")),
      rootSessionGate = Some(_ => true), // 根会话范围缝：钉住剥离行为（与机器配置解耦）
      fetchResource = fetch.fn
    )
    val name = "面向空间载人任务的快中子能谱监测仪（PS-Cube）.pptx"
    val doc = inbound(
      "oc_bound",
      None,
      messageType = "file",
      contentRaw = """{"file_key":"file_v3_0017u","file_name":"面向空间载人任务的快中子能谱监测仪（PS-Cube）.pptx"}"""
    )
    for
      _ <- p.rebuildRoutes(ctx)
      _ <- p.intake(ctx, doc)
      got <- injected.get
      media <- ctx.mediaInjections.get
      calls <- fetch.calls.get
    yield
      assertEquals(
        calls,
        List(("om_1", "file_v3_0017u", "file")),
        "the fetch rode the message-resources leg WITH type=file — the leg the incident proved unreachable"
      )
      assertEquals(got.map(_._1), List("s1"), "the file reaches the bound session")
      val body = got.head._2
      val landed = root / "uploads" / "s1" / s"feishu-om_1-$name"
      assertEquals(
        body,
        WeixinIlinkBridgePlugin.mediaLine(landed.toString, Some("file"), Some(name)),
        s"the injection is the weixin media arm's exact line, with the original name, at the landed path:\n$body"
      )
      assert(!body.contains("未识别的消息类型"), s"the placeholder is unreachable for file:\n$body")
      assert(!body.contains("file_v3_0017u"), "the resource key must not enter the response")
      assert(os.exists(landed), s"the file is on disk under the session's uploads dir:\n$landed")
      assertEquals(os.read.bytes(landed).toList, bytes.toList, "the landed bytes are the fetched bytes, untouched")
      // 统一媒体缝：指针 (path, name) 随 injectMessageWithMedia 走（生产装配在
      // GatewayMain——登记/attJson/vision 构块全在网关唯一注入点完成）。
      assertEquals(media.map(_._1), List("s1"), "the media pointer rides the unified seam to the same session")
      assertEquals(
        media.head._3,
        List(nebflow.bridge.BridgeAttachment(landed.toString, Some(name), None)),
        "the pointer carries the landed path and the original name; mime stays unset (the gateway classifies)"
      )
    end for
  }

  test("FB-FL1b a hostile original name is sanitized: no separators, no traversal, extension kept") {
    val (ctx, injected) = newCtx(List(meta("s1", Some("oc_bound"))))
    val root = tmpRoot()
    val bytes = Array[Byte](1, 2, 3)
    val fetch = FakeFetch(_ => Right(bytes))
    val p = new FeishuBridgePlugin(
      root,
      send = RecordingSend().fn,
      pinnedCreds = Some(FeishuCredentials.Credential("test-app", "test-secret", "spec")),
      rootSessionGate = Some(_ => true),
      fetchResource = fetch.fn
    )
    // JSON 形态的穿越名（\\ 是 JSON 转义）：..\..\lib <1>?.exe
    val doc = inbound(
      "oc_bound",
      None,
      messageType = "file",
      contentRaw = """{"file_key":"file_v3_ev","file_name":"..\\..\\lib <1>?.exe"}"""
    )
    for
      _ <- p.rebuildRoutes(ctx)
      _ <- p.intake(ctx, doc)
      got <- injected.get
      landedFiles <- IO.blocking(os.list(root / "uploads" / "s1")).attempt
    yield
      val body = got.head._2
      assert(os.exists(root / "uploads" / "s1"), "the file still lands (the name, not the landing, is sanitized)")
      val landedName = landedFiles match
        case Right(files) => files.map(_.last).map(_.toString).filter(_.startsWith("feishu-om_1-"))
        case Left(_) => Nil
      assertEquals(landedName.size, 1, "exactly one file landed")
      val n = landedName.head
      assert(!n.contains("\\") && !n.contains("/"), s"no path separator survives in the landed name:\n$n")
      assert(!n.contains("<") && !n.contains(">") && !n.contains("?"), s"hostile bytes are replaced:\n$n")
      assert(n.startsWith("feishu-om_1-"), s"the message-id prefix keeps the name anchored:\n$n")
      assert(n.endsWith(".exe"), s"the original extension survives (Read maps MIME by extension):\n$n")
      assert(body.contains(n), s"the injected line points at the sanitized landed name:\n$body")
    end for
  }

  test("FB-FL2 a failed file download injects the honest failure line — no file, no placeholder, no silence") {
    val (ctx, injected) = newCtx(List(meta("s1", Some("oc_bound"))))
    val root = tmpRoot()
    val fetch = FakeFetch(_ => Left("code=230001 msg=forbidden"))
    val p = new FeishuBridgePlugin(
      root,
      send = RecordingSend().fn,
      pinnedCreds = Some(FeishuCredentials.Credential("test-app", "test-secret", "spec")),
      rootSessionGate = Some(_ => true),
      fetchResource = fetch.fn
    )
    for
      _ <- p.rebuildRoutes(ctx)
      _ <- p.intake(
        ctx,
        inbound(
          "oc_bound",
          None,
          messageType = "file",
          contentRaw = """{"file_key":"file_v3_bad","file_name":"x.pptx"}"""
        )
      )
      got <- injected.get
    yield
      assertEquals(got.map(_._1), List("s1"), "the failure is still SESSION-VISIBLE — never a silent drop")
      val body = got.head._2
      assert(body.contains("[文件未取得]"), s"the failure line NAMES the failure:\n$body")
      assert(body.contains("下载失败"), s"the line says what failed:\n$body")
      assert(!body.contains("forbidden"), "upstream text must not enter the response")
      assert(!body.contains("om_1") && !body.contains("file_v3_bad"), "identifiers must not enter the response")
      assert(!body.contains("未识别的消息类型"), "the placeholder is not the failure face")
      assert(
        !os.exists(root / "uploads" / "s1"),
        "a failed download lands nothing — no half-broken file"
      )
    end for
  }

  test("FB-FL3 an over-budget file is NOT landed; the session reads the over-limit line") {
    val (ctx, injected) = newCtx(List(meta("s1", Some("oc_bound"))))
    val root = tmpRoot()
    val big = new Array[Byte]((FeishuBridgePlugin.MaxInboundFileBytes + 1).toInt) // ~100 MiB + 1
    val fetch = FakeFetch(_ => Right(big))
    val p = new FeishuBridgePlugin(
      root,
      send = RecordingSend().fn,
      pinnedCreds = Some(FeishuCredentials.Credential("test-app", "test-secret", "spec")),
      rootSessionGate = Some(_ => true),
      fetchResource = fetch.fn
    )
    for
      _ <- p.rebuildRoutes(ctx)
      _ <- p.intake(
        ctx,
        inbound(
          "oc_bound",
          None,
          messageType = "file",
          contentRaw = """{"file_key":"file_v3_big","file_name":"huge.zip"}"""
        )
      )
      got <- injected.get
    yield
      val body = got.head._2
      assert(body.contains("[文件未保存]"), s"the over-limit line is session-visible:\n$body")
      assert(body.contains("大小超限"), s"the line says what and why:\n$body")
      assert(!body.contains("om_1") && !body.contains("file_v3_big"), "identifiers must not enter the response")
      assert(!os.exists(root / "uploads" / "s1"), "an over-budget file lands nothing")
  }

  test("FB-FL4 a file event with no file_key names the miss instead of fetching nothing") {
    val (ctx, injected) = newCtx(List(meta("s1", Some("oc_bound"))))
    val root = tmpRoot()
    val fetch = FakeFetch(_ => Right(Array[Byte](1)))
    val p = new FeishuBridgePlugin(
      root,
      send = RecordingSend().fn,
      pinnedCreds = Some(FeishuCredentials.Credential("test-app", "test-secret", "spec")),
      rootSessionGate = Some(_ => true),
      fetchResource = fetch.fn
    )
    for
      _ <- p.rebuildRoutes(ctx)
      _ <- p.intake(ctx, inbound("oc_bound", None, messageType = "file", contentRaw = """{"text":"no key here"}"""))
      got <- injected.get
      calls <- fetch.calls.get
    yield
      assertEquals(calls, List.empty, "nothing is fetched without a key")
      val body = got.head._2
      assert(body.contains("[文件未取得]"), s"the miss is named:\n$body")
      assert(body.contains("事件未携带 file_key"), s"the reason is readable:\n$body")
  }

  test("FB-FL5 a file event with no resolved credential names it — nothing fetched, nothing landed") {
    val (ctx, injected) = newCtx(List(meta("s1", Some("oc_bound"))))
    val root = tmpRoot()
    val fetch = FakeFetch(_ => Right(Array[Byte](1)))
    // pinnedCreds 缺省 None ⇒ 未 start() 的 creds = None（生产里 start 失败同态）。
    val p = new FeishuBridgePlugin(
      root,
      send = RecordingSend().fn,
      rootSessionGate = Some(_ => true),
      fetchResource = fetch.fn
    )
    for
      _ <- p.rebuildRoutes(ctx)
      _ <- p.intake(
        ctx,
        inbound(
          "oc_bound",
          None,
          messageType = "file",
          contentRaw = """{"file_key":"file_v3_k","file_name":"a.docx"}"""
        )
      )
      got <- injected.get
      calls <- fetch.calls.get
    yield
      assertEquals(calls, List.empty, "no credential ⇒ no fetch attempt")
      val body = got.head._2
      assert(body.contains("[文件未取得]"), s"the miss is named:\n$body")
      assert(body.contains("渠道凭据未就绪"), s"the reason is readable:\n$body")
      assert(!os.exists(root / "uploads" / "s1"), "a credential-less download lands nothing")
  }

  test("FB-R3h a genuinely unknown type still gets the placeholder (the fallback class is unchanged)") {
    val (ctx, injected) = newCtx(List(meta("s1", Some("oc_bound"))))
    val p = plugin(RecordingSend().fn)
    val share = inbound("oc_bound", None, messageType = "share_chat", contentRaw = """{"chat_id":"oc_x"}""")
    for
      _ <- p.rebuildRoutes(ctx)
      _ <- p.intake(ctx, share)
      got <- injected.get
    yield
      assertEquals(got.map(_._1), List("s1"))
      assert(
        got.head._2.contains("[未识别的消息类型：share_chat]"),
        s"the placeholder remains for types with no dedicated arm:\n${got.head._2}"
      )
  }

  test("FB-R3c a quoted reply produces the quoted block AHEAD of the body, and announces its origin") {
    val (ctx, injected) = newCtx(List(meta("s1", Some("oc_bound"))))
    val p = plugin(RecordingSend().fn)
    val reply = inbound("oc_bound", Some("同意"), messageType = "text", parentId = Some("om_q"))
    for
      _ <- p.rebuildRoutes(ctx)
      _ <- p.intake(ctx, reply)
      got <- injected.get
    yield
      val body = got.head._2
      // The bridge composes the quoted段 + body; the source marker belongs to
      // the unified injection point (which is where the channel identity is
      // applied) and is therefore asserted there, not here.
      assert(body.startsWith("[引用的消息]"), s"the quoted block leads:\n$body")
      assert(
        body.contains("原文：未取得（message_id=om_q）"),
        s"an unfetched original NAMES the id it could not read (branch B):\n$body"
      )
      val iQuote = body.indexOf("[/引用的消息]")
      val iBody = body.indexOf("同意")
      assert(iQuote < iBody, s"order must be quoted block → body:\n$body")
      // the origin the bridge announces is the channel-agnostic descriptor
      assertEquals(got.head._4, originFor("oc_bound"))
    end for
  }

  test("FB-R3c2 a non-reply message carries no quoted block at all") {
    val (ctx, injected) = newCtx(List(meta("s1", Some("oc_bound"))))
    val p = plugin(RecordingSend().fn)
    for
      _ <- p.rebuildRoutes(ctx)
      _ <- p.intake(ctx, inbound("oc_bound", Some("plain")))
      got <- injected.get
    yield assertEquals(got.head._2, "plain", "no reply ⇒ no quote block, and the body is untouched")
  }

  test("FB-R3d a post message injects the degraded rich text verbatim as the body") {
    val (ctx, injected) = newCtx(List(meta("s1", Some("oc_bound"))))
    val p = plugin(RecordingSend().fn)
    val postRaw =
      """{"title":"发布说明","content":[[{"tag":"text","text":"版本 "},{"tag":"a","text":"v2","href":"https://x/y"}],[{"tag":"at","user_id":"ou_1","user_name":"张三"},{"tag":"text","text":" 请看 "},{"tag":"img","image_key":"img_v2_k"}]]}"""
    val post = inbound("oc_bound", None, messageType = "post", contentRaw = postRaw)
    for
      _ <- p.rebuildRoutes(ctx)
      _ <- p.intake(ctx, post)
      got <- injected.get
    yield
      val body = got.head._2
      assert(
        body.endsWith("发布说明\n版本 v2(https://x/y)\n@张三 请看 [图片 image_key=img_v2_k]"),
        s"the body段 must be the design card's verbatim fixture result:\n$body"
      )
  }

  test("FB-R3e a text message with mentions replaces the placeholders and keeps no raw @_user_N") {
    val (ctx, injected) = newCtx(List(meta("s1", Some("oc_bound"))))
    val p = plugin(RecordingSend().fn)
    val msg = inbound(
      "oc_bound",
      None,
      messageType = "text",
      contentRaw = """{"text":"@_user_1 你好"}""",
      mentions = List(FeishuMessage.InboundMention("_user_1", Some("张三"), Some("ou_1")))
    )
    for
      _ <- p.rebuildRoutes(ctx)
      _ <- p.intake(ctx, msg)
      got <- injected.get
    yield
      val body = got.head._2
      assert(body.contains("@张三 你好"), s"the placeholder resolves to the name:\n$body")
      assert(!body.contains("@_user_1"), s"no raw placeholder survives:\n$body")
  }

  // ───────────────────────────── member allowlist ─────────────────────────────

  test("FB-R4 empty allowlist (shipped default) passes a senderless message") {
    // Feishu is a tenant model: with the slot unfilled every tenant member can
    // reach the gateway, and an event without a usable sender id is not a crime.
    val (ctx, injected) = newCtx(List(meta("s1", Some("oc_bound"))))
    val p = plugin(RecordingSend().fn, allowed = Some(Nil))
    for
      _ <- p.rebuildRoutes(ctx)
      _ <- p.intake(ctx, inbound("oc_bound", Some("hi"), sender = None))
      got <- injected.get
    yield assertEquals(triples(got), List(("s1", "hi", None)))
  }

  test("FB-R5 a non-empty allowlist is fail-closed: member passes, stranger and senderless drop") {
    val (ctxOk, injOk) = newCtx(List(meta("s1", Some("oc_bound"))))
    val (ctxStranger, injStranger) = newCtx(List(meta("s1", Some("oc_bound"))))
    val (ctxBlank, injBlank) = newCtx(List(meta("s1", Some("oc_bound"))))
    val p = plugin(RecordingSend().fn, allowed = Some(List("ou_member")))
    for
      _ <- p.rebuildRoutes(ctxOk) *> p.rebuildRoutes(ctxStranger) *> p.rebuildRoutes(ctxBlank)
      _ <- p.intake(ctxOk, inbound("oc_bound", Some("hi"), sender = Some("ou_member")))
      _ <- p.intake(ctxStranger, inbound("oc_bound", Some("hi"), sender = Some("ou_stranger")))
      _ <- p.intake(ctxBlank, inbound("oc_bound", Some("hi"), sender = None))
      ok <- injOk.get
      stranger <- injStranger.get
      blank <- injBlank.get
    yield
      assertEquals(triples(ok), List(("s1", "hi", Some("ou_member"))), "listed member passes with its identity")
      assertEquals(stranger, List.empty, "an unlisted sender is dropped")
      assertEquals(blank, List.empty, "an absent sender id is dropped when the gate is armed")
  }

  // ───────────────────────────── outbound reply ─────────────────────────────

  test("FB-R6 deltas accumulate and flush exactly once on done, to the bound chat") {
    val send = RecordingSend()
    val (ctx, _) = newCtx(List(meta("s1", Some("oc_bound"))))
    val p = plugin(send.fn)
    for
      _ <- p.rebuildRoutes(ctx)
      _ <- p.onAgentEvent("s1", delta("s1", "<report>he"))
      _ <- p.onAgentEvent("s1", delta("s1", "llo</report>"))
      _ <- p.onAgentEvent("s1", done("s1"))
      _ <- p.onAgentEvent("s1", done("s1")) // a second done must not re-send
      got <- send.calls.get
    yield assertEquals(got, List(("oc_bound", "hello")))
  }

  test(
    "FB-R6b a message reference card is removed at Feishu egress without disturbing line breaks or surrounding text"
  ) {
    val send = RecordingSend()
    val (ctx, _) = newCtx(List(meta("s1", Some("oc_bound"))))
    val p = plugin(send.fn)
    for
      _ <- p.rebuildRoutes(ctx)
      _ <- p.onAgentEvent("s1", delta("s1", "<report>上文 {{msg:abcd1234-000001|输入统一令}} 下文 {{not_a_token}}</report>"))
      _ <- p.onAgentEvent("s1", done("s1"))
      got <- send.calls.get
    yield
      assertEquals(got, List(("oc_bound", "上文  下文 {{not_a_token}}")))
      assert(
        !got.head._2.contains("{{msg:") && !got.head._2.contains("输入统一令}}"),
        "the full msg reference marker, including its braces, does not reach Feishu"
      )
  }

  test("FB-R7 an interrupted turn clears the buffer: no torn reply is ever sent") {
    val send = RecordingSend()
    val (ctx, _) = newCtx(List(meta("s1", Some("oc_bound"))))
    val p = plugin(send.fn)
    val interrupted = Json.obj("type" -> Json.fromString("interrupted"), "sessionId" -> Json.fromString("s1"))
    for
      _ <- p.rebuildRoutes(ctx)
      _ <- p.onAgentEvent("s1", delta("s1", "partial "))
      _ <- p.onAgentEvent("s1", interrupted)
      _ <- p.onAgentEvent("s1", done("s1"))
      got <- send.calls.get
    yield assertEquals(got, List.empty)
  }

  test("FB-R8 a session that is not feishu-bound never triggers a send") {
    val send = RecordingSend()
    val (ctx, _) = newCtx(List(meta("s1", Some("oc_bound"))))
    val p = plugin(send.fn)
    for
      _ <- p.rebuildRoutes(ctx)
      _ <- p.onAgentEvent("s_other", delta("s_other", "text"))
      _ <- p.onAgentEvent("s_other", done("s_other"))
      got <- send.calls.get
    yield assertEquals(got, List.empty)
  }

  test("FB-R9 a rejected send is contained: no raise, the call is still recorded") {
    val send = RecordingSend(ok = false)
    val (ctx, _) = newCtx(List(meta("s1", Some("oc_bound"))))
    val p = plugin(send.fn)
    for
      _ <- p.rebuildRoutes(ctx)
      _ <- p.onAgentEvent("s1", delta("s1", "<report>hello</report>"))
      _ <- p.onAgentEvent("s1", done("s1"))
      got <- send.calls.get
    yield assertEquals(got, List(("oc_bound", "hello")))
  }

  // ─────────────── 逐段即时推送批（2026-10-10）：出站段级断言 ───────────────
  //
  // 分段提交源 = 桌面端一条气泡的落点（SessionRecorder 在 `toolStart` |
  // `roundComplete` | `done` 帧 flush textBuf）——桥接腿接同一源：一条消息对应
  // 一条渠道消息，一条一条即时推送（作者 2026-10-09 原话）。
  //
  // output 块纪律渠道接线批（2026-11-01）：渠道出站只投 `<report>` 块内拼接
  // （作者令「不要回退成发全文」）——本节夹具的段文本一律裹块，块内内容即
  // 断言值；裸叙述夹具在改后是零出站，钉不住推送/节流机器。

  private val fbToolStart = Json.obj("type" -> Json.fromString("toolStart"))
  private val fbRoundComplete = Json.obj("type" -> Json.fromString("roundComplete"))

  test("FB-SG1 three committed segments → THREE in-order immediate sends; done resends nothing") {
    val send = RecordingSend()
    val (ctx, _) = newCtx(List(meta("s1", Some("oc_bound"))))
    val p = plugin(send.fn)
    for
      _ <- p.rebuildRoutes(ctx)
      _ <- p.onAgentEvent("s1", delta("s1", "<report>第一段"))
      _ <- p.onAgentEvent("s1", delta("s1", "①</report>"))
      _ <- p.onAgentEvent("s1", fbToolStart) // 分段提交边界 1：第一段即推
      _ <- p.onAgentEvent("s1", delta("s1", "<report>第二段</report>"))
      _ <- p.onAgentEvent("s1", fbRoundComplete) // 分段提交边界 2：第二段即推
      _ <- p.onAgentEvent("s1", delta("s1", "<report>第三段</report>"))
      _ <- p.onAgentEvent("s1", done("s1")) // 只补发尾段
      got <- send.calls.get
      after <- p.pendingRef.get
    yield
      assertEquals(
        got,
        List(("oc_bound", "第一段①"), ("oc_bound", "第二段"), ("oc_bound", "第三段")),
        "each committed segment is ONE immediate message, in order; the whole-turn aggregate is gone"
      )
      assertEquals(after.get("s1"), None, "done drains only the tail segment — no whole-turn resend")
    end for
  }

  test("FB-SG2 the throttle paces adjacent segments: send N starts ≥1s after send N-1 started") {
    val stamps = Ref.unsafe[IO, List[Long]](Nil)
    val sendFn: FeishuBridgePlugin.Send = (_, _, _, _, _) =>
      IO.monotonic
        .flatMap(d => stamps.update(_ :+ d.toMillis))
        .as(
          FeishuChannel.SendResult(true, Some("om_out"), 0, "ok", "t", "chat_id")
        )
    val (ctx, _) = newCtx(List(meta("s1", Some("oc_bound"))))
    val p = plugin(sendFn)
    for
      _ <- p.rebuildRoutes(ctx)
      _ <- p.onAgentEvent("s1", delta("s1", "<report>seg one</report>"))
      _ <- p.onAgentEvent("s1", fbToolStart)
      _ <- p.onAgentEvent("s1", delta("s1", "<report>seg two</report>"))
      _ <- p.onAgentEvent("s1", done("s1"))
      ss <- stamps.get
    yield
      assertEquals(ss.size, 2, "two segments → two paced sends")
      assert(
        ss(1) - ss(0) >= 950L,
        s"the second send must start ≥1s (start-to-start) after the first, got ${ss(1) - ss(0)}ms"
      )
    end for
  }

  test("FB-SG3 an empty boundary commits nothing: a pure-tool stretch pushes no message") {
    val send = RecordingSend()
    val (ctx, _) = newCtx(List(meta("s1", Some("oc_bound"))))
    val p = plugin(send.fn)
    for
      _ <- p.rebuildRoutes(ctx)
      _ <- p.onAgentEvent("s1", delta("s1", "<report>第一段</report>"))
      _ <- p.onAgentEvent("s1", fbToolStart)
      _ <- p.onAgentEvent("s1", fbToolStart) // 空缓冲：纯工具过程不推
      _ <- p.onAgentEvent("s1", fbRoundComplete) // 仍空：不推
      _ <- p.onAgentEvent("s1", delta("s1", "<report>尾段</report>"))
      _ <- p.onAgentEvent("s1", done("s1"))
      got <- send.calls.get
    yield assertEquals(
      got,
      List(("oc_bound", "第一段"), ("oc_bound", "尾段")),
      "empty boundaries are silent; only committed text and the tail reach the wire"
    )
    end for
  }

  /**
   * Bounded wait for the recorder to observe `count` calls — the failure note
   * rides a background fiber (`.start`), which done's await cannot cover.
   */
  private def awaitCalls(ref: Ref[IO, List[(String, String)]], count: Int): IO[List[(String, String)]] =
    IO.sleep(50.millis) *> ref.get.flatMap { l =>
      if l.size >= count then IO.pure(l) else awaitCalls(ref, count)
    }

  test("FB-SG4 a failed segment is noted, exactly once per failure run; the note rides the same pacer") {
    val send = RecordingSend(ok = false)
    val (ctx, _) = newCtx(List(meta("s1", Some("oc_bound"))))
    val p = plugin(send.fn)
    for
      _ <- p.rebuildRoutes(ctx)
      _ <- p.onAgentEvent("s1", delta("s1", "<report>段一</report>"))
      _ <- p.onAgentEvent("s1", fbToolStart) // 段一失败 → 注明 #1
      _ <- p.onAgentEvent("s1", delta("s1", "<report>段二</report>"))
      _ <- p.onAgentEvent("s1", fbRoundComplete) // 段二失败 → 连续失败只注明一次
      _ <- p.onAgentEvent("s1", done("s1")) // 尾失败：轮终腿保持既有仅 WARN
      got <- awaitCalls(send.calls, 3).timeout(10.seconds)
    yield
      assertEquals(got.size, 3, "two failed segments + tail = 3 attempts, plus exactly ONE note")
      assertEquals(
        got.count(_._2.contains("上一条推送失败")),
        1,
        "contiguous failed segments note ONCE; failed segments are never re-sent"
      )
    end for
  }

  // ───────────────────────────── routing table rebuild ─────────────────────────────

  test("FB-R10 refresh rebuilds chat→session routes from SessionMeta.bridges; duplicate chat binds last-wins") {
    val (ctx, _) = newCtx(
      List(
        meta("s1", Some("oc_1")),
        meta("s2", Some("oc_2")),
        meta("s3", Some("oc_1")), // duplicate binding: the last one wins
        meta("s4", None) // no feishu bridge entry: not routed
      )
    )
    val p = plugin(RecordingSend().fn)
    for
      _ <- p.rebuildRoutes(ctx)
      routes <- p.routesRef.get
    yield
      assertEquals(routes.get("oc_1"), Some("s3"))
      assertEquals(routes.get("oc_2"), Some("s2"))
      assertEquals(routes.size, 2)
  }

  test("FB-R10b a blank chat_id in a bridge binding is not routable") {
    val (ctx, _) = newCtx(
      List(
        SessionMeta(
          id = "s1",
          name = "s1",
          createdAt = 0L,
          updatedAt = 0L,
          hasUnread = false,
          bridges = Map("feishu" -> Json.obj("chat_id" -> Json.fromString("  ")))
        )
      )
    )
    val p = plugin(RecordingSend().fn)
    for
      _ <- p.rebuildRoutes(ctx)
      routes <- p.routesRef.get
    yield assertEquals(routes, Map.empty)
  }

  // ───────────────── auto-bind (feishu-bind batch, 2026-09-27, P1) ─────────────────

  test("FB-A1 the first message from an unbound chat auto-binds to the default session and injects there") {
    val (ctx, injected) = newCtx(List(meta("s1", Some("oc_other"))))
    val p = new FeishuBridgePlugin(
      tmpRoot(),
      send = RecordingSend().fn,
      pinnedCreds = Some(FeishuCredentials.Credential("test-app", "test-secret", "spec")),
      rootSessionGate = Some(_ => true), // 根会话范围缝：钉住剥离行为（与机器配置解耦）
      readDefaultSession = _ => Some("s_default")
    )
    for
      _ <- p.rebuildRoutes(ctx)
      _ <- p.intake(ctx, inbound("oc_new", Some("hello")))
      got <- injected.get
      routes <- p.routesRef.get
      binds <- ctx.bound.get
    yield
      assertEquals(triples(got), List(("s_default", "hello", None)), "the message lands in the default session")
      assertEquals(routes.get("oc_new"), Some("s_default"), "the routing table knows the new chat at once")
      assertEquals(binds.map { case (sid, plat, _) => (sid, plat) }, List(("s_default", "feishu")))
      assert(
        binds.headOption.flatMap(_._3).exists(_.hcursor.downField("chat_id").as[String].toOption == Some("oc_new"))
      )
      assert(
        binds.headOption.flatMap(_._3).exists(_.hcursor.downField("source").as[String].toOption == Some("auto")),
        "the persisted binding carries source=auto"
      )
      assert(
        binds.headOption.flatMap(_._3).exists(_.hcursor.downField("boundAt").as[Long].isRight),
        "the persisted binding carries a boundAt timestamp"
      )
    end for
  }

  test("FB-A2 no default session configured keeps the pre-existing drop (the branch this batch must not break)") {
    val (ctx, injected) = newCtx(List(meta("s1", Some("oc_other"))))
    val p = new FeishuBridgePlugin(
      tmpRoot(),
      send = RecordingSend().fn,
      pinnedCreds = Some(FeishuCredentials.Credential("test-app", "test-secret", "spec")),
      rootSessionGate = Some(_ => true), // 根会话范围缝：钉住剥离行为（与机器配置解耦）
      readDefaultSession = _ => None
    )
    for
      _ <- p.rebuildRoutes(ctx)
      _ <- p.intake(ctx, inbound("oc_new", Some("hello")))
      got <- injected.get
      routes <- p.routesRef.get
      binds <- ctx.bound.get
    yield
      assertEquals(got, List.empty, "no default session ⇒ drop, exactly as before this batch")
      assertEquals(routes.get("oc_new"), None, "no binding minted")
      assertEquals(binds, List.empty, "nothing persisted")
  }

  test("FB-A3 allowlist armed (C6): a listed member CAN mint an auto-binding, a stranger CANNOT") {
    val p = new FeishuBridgePlugin(
      tmpRoot(),
      send = RecordingSend().fn,
      pinnedAllowedOpenIds = Some(List("ou_member")),
      pinnedCreds = Some(FeishuCredentials.Credential("test-app", "test-secret", "spec")),
      rootSessionGate = Some(_ => true), // 根会话范围缝：钉住剥离行为（与机器配置解耦）
      readDefaultSession = _ => Some("s_default")
    )
    val (ctxMember, injMember) = newCtx(Nil)
    val (ctxStranger, injStranger) = newCtx(Nil)
    for
      _ <- p.rebuildRoutes(ctxMember) *> p.rebuildRoutes(ctxStranger)
      _ <- p.intake(ctxStranger, inbound("oc_stranger", Some("hi"), sender = Some("ou_stranger")))
      _ <- p.intake(ctxMember, inbound("oc_member", Some("hi"), sender = Some("ou_member")))
      gotStranger <- injStranger.get
      bindsStranger <- ctxStranger.bound.get
      gotMember <- injMember.get
      bindsMember <- ctxMember.bound.get
    yield
      assertEquals(gotStranger, List.empty, "an unlisted sender cannot trigger auto-bind")
      assertEquals(bindsStranger, List.empty, "an unlisted sender cannot mint a binding")
      assertEquals(triples(gotMember), List(("s_default", "hi", Some("ou_member"))))
      assertEquals(bindsMember.map(_._1), List("s_default"), "a listed member's first message binds the chat")
  }

  // 🔴 FB-A4 was REWRITTEN by the feishu-inbound-image batch (2026-10-11): its
  // old form asserted the auto-bound image injects the unrecognised-type
  // placeholder. Under the new contract the auto-bind tail grew the image arm
  // (the weixin C4 form: the binding is minted, THEN the media line injects) —
  // an image from a brand-new chat binds the chat AND lands + injects the media
  // line, never the placeholder.
  test("FB-A4 an auto-bound image message binds the chat AND lands + injects the media line") {
    val (ctx, injected) = newCtx(Nil)
    val root = tmpRoot()
    val bytes = Array[Byte](0x89.toByte, 0x50.toByte, 0x4e.toByte, 0x47.toByte) // PNG magic
    val fetch = FakeFetch(_ => Right(bytes))
    val p = new FeishuBridgePlugin(
      root,
      send = RecordingSend().fn,
      pinnedCreds = Some(FeishuCredentials.Credential("test-app", "test-secret", "spec")),
      rootSessionGate = Some(_ => true), // 根会话范围缝：钉住剥离行为（与机器配置解耦）
      readDefaultSession = _ => Some("s_default"),
      fetchResource = fetch.fn
    )
    for
      _ <- p.rebuildRoutes(ctx)
      _ <- p.intake(ctx, inbound("oc_new", None, messageType = "image", contentRaw = """{"image_key":"k"}"""))
      got <- injected.get
      binds <- ctx.bound.get
      routes <- p.routesRef.get
    yield
      assertEquals(got.map(_._1), List("s_default"), "the message lands in the default session")
      assert(
        got.head._2.contains("[图片] 已存至"),
        s"the media line injects, not the placeholder:\n${got.head._2}"
      )
      assert(!got.head._2.contains("未识别的消息类型"), "the placeholder is no longer reachable for image")
      val landed = root / "uploads" / "s_default" / "feishu-om_1.png"
      assert(os.exists(landed), s"the PNG-magic image landed under the default session's uploads dir:\n$landed")
      assertEquals(routes.get("oc_new"), Some("s_default"), "the chat itself is bound for the next text message")
      assertEquals(binds.map(_._1), List("s_default"), "the binding is minted exactly as for a first text")
    end for
  }

  // feishu-inbound-file 批（2026-11-30）: the auto-bind tail grew the file arm
  // the same way FB-A4 grew the image arm — a FIRST file from a brand-new chat
  // binds the chat AND lands + injects the media line, never the placeholder,
  // never silence (the incident's chat was already bound, but a new chat's
  // first file must not vanish either).
  test("FB-A5 an auto-bound file message binds the chat AND lands + injects the media line") {
    val (ctx, injected) = newCtx(Nil)
    val root = tmpRoot()
    val bytes = Array[Byte](0x50.toByte, 0x4b.toByte, 3, 4)
    val fetch = FakeFetch(_ => Right(bytes))
    val p = new FeishuBridgePlugin(
      root,
      send = RecordingSend().fn,
      pinnedCreds = Some(FeishuCredentials.Credential("test-app", "test-secret", "spec")),
      rootSessionGate = Some(_ => true), // 根会话范围缝：钉住剥离行为（与机器配置解耦）
      readDefaultSession = _ => Some("s_default"),
      fetchResource = fetch.fn
    )
    for
      _ <- p.rebuildRoutes(ctx)
      _ <- p.intake(
        ctx,
        inbound(
          "oc_new",
          None,
          messageType = "file",
          contentRaw = """{"file_key":"file_v3_new","file_name":"建议-基于塑闪.docx"}"""
        )
      )
      got <- injected.get
      binds <- ctx.bound.get
      routes <- p.routesRef.get
    yield
      assertEquals(got.map(_._1), List("s_default"), "the message lands in the default session")
      assert(
        got.head._2.contains("[文件] 已存至"),
        s"the media line injects, not the placeholder:\n${got.head._2}"
      )
      assert(!got.head._2.contains("未识别的消息类型"), "the placeholder is no longer reachable for file")
      val landed = root / "uploads" / "s_default" / "feishu-om_1-建议-基于塑闪.docx"
      assert(os.exists(landed), s"the file landed under the default session's uploads dir:\n$landed")
      assertEquals(routes.get("oc_new"), Some("s_default"), "the chat itself is bound for the next text message")
      assertEquals(binds.map(_._1), List("s_default"), "the binding is minted exactly as for a first text")
    end for
  }

  test("FB-R12 a message with genuinely no body is still dropped (the residual None arm)") {
    // The `None` arm of `intake` is not dead code: an empty text payload really
    // has nothing to show, and inventing a body for it would be a fabrication.
    val (ctx, injected) = newCtx(List(meta("s1", Some("oc_bound"))))
    val p = plugin(RecordingSend().fn)
    val empty = inbound("oc_bound", Some(""), messageType = "text", contentRaw = """{"text":""}""")
    for
      _ <- p.rebuildRoutes(ctx)
      _ <- p.intake(ctx, empty)
      got <- injected.get
    yield assertEquals(got, List.empty, "an empty body injects nothing rather than an empty bubble")
  }

  // ───────── feishu-inbound-image batch: the image arm's pure face ─────────

  test("FB-IP1 imageKeyOf: the content's image_key; absent / blank / non-JSON answer None") {
    assertEquals(FeishuBridgePlugin.imageKeyOf("""{"image_key":"img_v3_x"}"""), Some("img_v3_x"))
    assertEquals(FeishuBridgePlugin.imageKeyOf("""{"image_key":"  "}"""), None)
    assertEquals(FeishuBridgePlugin.imageKeyOf("{}"), None)
    assertEquals(FeishuBridgePlugin.imageKeyOf("not-json"), None)
    assertEquals(FeishuBridgePlugin.imageKeyOf(""), None)
  }

  // feishu-image-endpoint 批（2026-11-07）: the official `type` query param and the
  // resource-key extraction that feed the messages/resources leg.
  test("FB-IP1b resourceTypeOf: image → image, file/audio/video → file, unknown rides the arm's own default") {
    assertEquals(FeishuBridgePlugin.resourceTypeOf("image"), "image")
    assertEquals(FeishuBridgePlugin.resourceTypeOf("file"), "file")
    assertEquals(FeishuBridgePlugin.resourceTypeOf("audio"), "file")
    assertEquals(FeishuBridgePlugin.resourceTypeOf("media"), "file")
    assertEquals(FeishuBridgePlugin.resourceTypeOf("share_chat"), "image", "unknown types never invent a third kind")
  }

  test("FB-IP1c resourceKeyOf: image messages read image_key, other media read file_key, absent answers None") {
    assertEquals(FeishuBridgePlugin.resourceKeyOf("image", """{"image_key":"img_v3_x"}"""), Some("img_v3_x"))
    assertEquals(FeishuBridgePlugin.resourceKeyOf("file", """{"file_key":"file_v3_y"}"""), Some("file_v3_y"))
    assertEquals(
      FeishuBridgePlugin.resourceKeyOf("audio", """{"image_key":"img_v3_z"}"""),
      Some("img_v3_z"),
      "a media message carrying an image_key is still fetchable"
    )
    assertEquals(FeishuBridgePlugin.resourceKeyOf("file", "{}"), None)
    assertEquals(FeishuBridgePlugin.resourceKeyOf("image", "not-json"), None)
  }

  test("FB-IP2 imageExtOf: magic bytes decide the extension; unknown falls back to .jpg") {
    assertEquals(FeishuBridgePlugin.imageExtOf(Array[Byte](0xff.toByte, 0xd8.toByte, 0xff.toByte)), ".jpg")
    assertEquals(FeishuBridgePlugin.imageExtOf(Array[Byte](0x89.toByte, 0x50.toByte, 0x4e.toByte, 0x47.toByte)), ".png")
    assertEquals(FeishuBridgePlugin.imageExtOf(Array[Byte](0x47.toByte, 0x49.toByte, 0x46.toByte, 0x38.toByte)), ".gif")
    assertEquals(
      FeishuBridgePlugin.imageExtOf(
        Array[Byte](0x52.toByte, 0x49.toByte, 0x46.toByte, 0x46.toByte, 0, 0, 0, 0, 0x57.toByte)
      ),
      ".webp"
    )
    assertEquals(FeishuBridgePlugin.imageExtOf(Array[Byte](0x42.toByte, 0x4d.toByte)), ".bmp")
    assertEquals(FeishuBridgePlugin.imageExtOf(Array[Byte](0x00, 0x01)), ".jpg", "unknown magic falls back to .jpg")
    assertEquals(FeishuBridgePlugin.imageExtOf(Array.empty), ".jpg", "empty bytes fall back too")
  }

  // ───────── feishu-inbound-file 批（2026-11-30）: the file arm's pure face ─────────

  test("FB-IP1d mediaArmKindOf: image → image, file → file, everything else has no arm") {
    assertEquals(FeishuBridgePlugin.mediaArmKindOf("image"), Some("image"))
    assertEquals(FeishuBridgePlugin.mediaArmKindOf("file"), Some("file"))
    assertEquals(FeishuBridgePlugin.mediaArmKindOf("text"), None)
    assertEquals(FeishuBridgePlugin.mediaArmKindOf("audio"), None, "audio/media stay out of this batch's scope")
    assertEquals(FeishuBridgePlugin.mediaArmKindOf("share_chat"), None)
    assertEquals(FeishuBridgePlugin.mediaArmKindOf(""), None)
  }

  test("FB-IP1e fileNameOf: the content's file_name; absent / blank / non-JSON answer None") {
    assertEquals(
      FeishuBridgePlugin.fileNameOf("""{"file_key":"k","file_name":"建议.docx"}"""),
      Some("建议.docx")
    )
    assertEquals(FeishuBridgePlugin.fileNameOf("""{"file_key":"k","file_name":"   "}"""), None)
    assertEquals(FeishuBridgePlugin.fileNameOf("""{"file_key":"k"}"""), None)
    assertEquals(FeishuBridgePlugin.fileNameOf("not-json"), None)
    assertEquals(FeishuBridgePlugin.fileNameOf(""), None)
  }

  test("FB-IP1f sanitizeFileName: separators/hostile bytes die, edge dots strip, extension survives a long name") {
    // 平常名原样保留（含中文与全角括号——都不是路径或保留字符）
    assertEquals(FeishuBridgePlugin.sanitizeFileName("报告 v1（PS-Cube）.pptx"), "报告 v1（PS-Cube）.pptx")
    // 路径分隔符与 Windows 保留字符 → _（穿越在分隔符处即死）
    assertEquals(FeishuBridgePlugin.sanitizeFileName("a/b\\c:d*e?f\"g<h>i|j.txt"), "a_b_c_d_e_f_g_h_i_j.txt")
    // 穿越名：分隔符死后残余的 .. 不再是路径；首部点剥掉
    assertEquals(FeishuBridgePlugin.sanitizeFileName("..\\..\\x.exe"), "_.._x.exe")
    // 空名 / 全空白 / 全点 ⇒ 固定兜底名
    assertEquals(FeishuBridgePlugin.sanitizeFileName(""), "file")
    assertEquals(FeishuBridgePlugin.sanitizeFileName("   "), "file")
    assertEquals(FeishuBridgePlugin.sanitizeFileName(".."), "file")
    // 控制字符不落地
    assertEquals(FeishuBridgePlugin.sanitizeFileName("a\u0000b\u0007c.bin"), "a_b_c.bin")
    // 超长截断但保留最后一个扩展名（Read 按扩展名映射 MIME）
    val out = FeishuBridgePlugin.sanitizeFileName("长" * 130 + ".pptx")
    assertEquals(out.length, 120)
    assert(out.endsWith(".pptx"), s"the extension survives a truncating rename:\n$out")
    // 尾点/尾空格剥掉（Windows 目录项非法）
    assertEquals(FeishuBridgePlugin.sanitizeFileName("x.pptx. "), "x.pptx")
  }

  test("FB-IP1g landInboundFile: feishu-<mid>-<name> under uploads/<sid>, bytes untouched, redelivery overwrites") {
    val root = os.temp.dir(prefix = "nb-feishu-land-")
    val bytes = Array[Byte](0x50.toByte, 0x4b.toByte, 3, 4)
    val p1 = FeishuBridgePlugin.landInboundFile(root, "s1", "om_9", Some("报告 v1.pptx"), bytes)
    assertEquals(p1, root / "uploads" / "s1" / "feishu-om_9-报告 v1.pptx")
    assertEquals(os.read.bytes(p1).toList, bytes.toList, "the landed bytes are the fetched bytes, untouched")
    // 同一事件重推覆盖同一路径 = 幂等
    FeishuBridgePlugin.landInboundFile(root, "s1", "om_9", Some("报告 v1.pptx"), Array[Byte](9))
    assertEquals(os.read.bytes(p1).toList, List[Byte](9), "redelivery overwrites the same path (idempotent)")
    // 名字缺失/清洗为空 ⇒ 固定兜底名
    assertEquals(
      FeishuBridgePlugin.landInboundFile(root, "s1", "om_10", None, bytes),
      root / "uploads" / "s1" / "feishu-om_10-file"
    )
    assertEquals(
      FeishuBridgePlugin.landInboundFile(root, "s1", "om_11", Some("   "), bytes),
      root / "uploads" / "s1" / "feishu-om_11-file"
    )
    // 落盘名永不携带分隔符（穿越在清洗处已死）
    assertEquals(
      FeishuBridgePlugin.landInboundFile(root, "s1", "om_12", Some("..\\..\\x.exe"), bytes),
      root / "uploads" / "s1" / "feishu-om_12-_.._x.exe",
      "the hostile name lands in its sanitized form — no separator, extension kept"
    )
  }

  // ───────────────── fingerprint guard + connection face (feishu-bind batch, P0-2, C1/C2) ───────────

  test("FB-F1 fingerprintVerdict: match / mismatch / unknown (pure)") {
    assertEquals(
      FeishuBridgePlugin.fingerprintVerdict(Some("cli_storedapp0000001"), Some("cli_storedapp0000001")),
      "match"
    )
    assertEquals(
      FeishuBridgePlugin.fingerprintVerdict(Some("cli_storedapp0000001"), Some("cli_otherapp0000001")),
      "mismatch"
    )
    assertEquals(FeishuBridgePlugin.fingerprintVerdict(Some("cli_storedapp0000001"), None), "unknown")
    assertEquals(FeishuBridgePlugin.fingerprintVerdict(None, Some("cli_storedapp0000001")), "unknown")
    assertEquals(FeishuBridgePlugin.fingerprintVerdict(None, None), "unknown")
    // blank values are as absent as None
    assertEquals(FeishuBridgePlugin.fingerprintVerdict(Some("  "), Some("cli_storedapp0000001")), "unknown")
    assertEquals(FeishuBridgePlugin.fingerprintVerdict(Some("cli_storedapp0000001"), Some("")), "unknown")
  }

  test("FB-F2 connection face: the stored-A-connected-B world reads mismatch, never green (P0-2)") {
    // The 2026-09-27 incident as a unit: the schema stores app A while the
    // bridge actually resolved app B (pinned credential; the plugin is never
    // started — no socket, fully offline).
    val root = tmpRoot()
    os.write(
      root / nebflow.shared.Branding.configFileName,
      """{"socialChannels":{"channels":{"feishu":{"enabled":true,"fields":{"app_id":"cli_storedapp0000001","region":"feishu"}}}}}"""
    )
    val p = new FeishuBridgePlugin(
      root,
      pinnedCreds = Some(FeishuCredentials.Credential("cli_liveapp0000001", "test-secret", "spec"))
    )
    val json = FeishuBridgePlugin.connectionJson(root, Some(p))
    assertEquals(
      json.hcursor.downField("fingerprintMatch").as[String].toOption,
      Some("mismatch"),
      "a stored-A-connected-B world must read mismatch (C2)"
    )
    assertEquals(json.hcursor.downField("liveAppId").as[String].toOption, Some("cli_liveapp0000001"))
    assertEquals(json.hcursor.downField("storedAppId").as[String].toOption, Some("cli_storedapp0000001"))
    assertEquals(json.hcursor.downField("enabled").as[Boolean].toOption, Some(true))
    assertEquals(
      json.hcursor.downField("connected").as[Boolean].toOption,
      Some(false),
      "the plugin was never started — the reading is honest about it"
    )
    assertEquals(json.hcursor.downField("adapterRegistered").as[Boolean].toOption, Some(true))
    assert(!json.noSpaces.contains("test-secret"), "the connection face must never carry a secret")
  }

  test("FB-F3 connection face: matching worlds read match; no adapter reads unknown") {
    val root = tmpRoot()
    os.write(
      root / nebflow.shared.Branding.configFileName,
      """{"socialChannels":{"channels":{"feishu":{"enabled":true,"fields":{"app_id":"cli_sameapp00000001","region":"feishu"}}}}}"""
    )
    val p = new FeishuBridgePlugin(
      root,
      pinnedCreds = Some(FeishuCredentials.Credential("cli_sameapp00000001", "test-secret", "spec"))
    )
    val matchJson = FeishuBridgePlugin.connectionJson(root, Some(p))
    assertEquals(matchJson.hcursor.downField("fingerprintMatch").as[String].toOption, Some("match"))
    val noneJson = FeishuBridgePlugin.connectionJson(root, None)
    assertEquals(noneJson.hcursor.downField("adapterRegistered").as[Boolean].toOption, Some(false))
    assertEquals(noneJson.hcursor.downField("fingerprintMatch").as[String].toOption, Some("unknown"))
    assertEquals(noneJson.hcursor.downField("liveAppId").focus, Some(io.circe.Json.Null))
    assertEquals(
      noneJson.hcursor.downField("enabled").as[Boolean].toOption,
      Some(true),
      "the enabled state comes from the stored config, not from the adapter"
    )
  }

  // ─────────── bindings face (feishu-bind batch, C3) ───────────

  test("FB-B1 bindings face: auto bindings carry source=auto+boundAt; everything else reads manual (C3)") {
    val metas = List(
      meta("s1", Some("oc_legacy")), // meta() writes only chat_id — the pre-auto-bind shape
      SessionMeta(
        id = "s2",
        name = "s2",
        createdAt = 0L,
        updatedAt = 0L,
        hasUnread = false,
        bridges = Map(
          "feishu" -> Json.obj(
            "chat_id" -> Json.fromString("oc_manual"),
            "source" -> Json.fromString("manual"),
            "boundAt" -> Json.fromLong(1700000000000L)
          )
        )
      ),
      SessionMeta(
        id = "s3",
        name = "s3",
        createdAt = 0L,
        updatedAt = 0L,
        hasUnread = false,
        bridges = Map(
          "feishu" -> Json.obj(
            "chat_id" -> Json.fromString("oc_a"),
            "source" -> Json.fromString("auto"),
            "boundAt" -> Json.fromLong(1700000001000L)
          )
        )
      ),
      meta("s4", None) // no feishu entry: not listed
    )
    val json = FeishuBridgePlugin.bindingsJson(metas)
    val bindings = json.hcursor.downField("bindings").as[List[Json]].getOrElse(Nil)
    assertEquals(bindings.size, 3, "one entry per feishu-bound session")
    val bySession: Map[String, Json] = bindings.flatMap { j =>
      j.hcursor.downField("sessionId").as[String].toOption.map(_ -> j)
    }.toMap
    assertEquals(
      bySession("s1").hcursor.downField("source").as[String].toOption,
      Some("manual"),
      "a binding without a source key (pre-auto-bind) reads manual"
    )
    assertEquals(bySession("s1").hcursor.downField("boundAt").focus, Some(Json.Null))
    assertEquals(bySession("s1").hcursor.downField("chatId").as[String].toOption, Some("oc_legacy"))
    assertEquals(bySession("s2").hcursor.downField("source").as[String].toOption, Some("manual"))
    assertEquals(bySession("s2").hcursor.downField("boundAt").as[Long].toOption, Some(1700000000000L))
    assertEquals(bySession("s3").hcursor.downField("source").as[String].toOption, Some("auto"))
    assertEquals(bySession("s3").hcursor.downField("boundAt").as[Long].toOption, Some(1700000001000L))
    assertEquals(bySession("s3").hcursor.downField("chatId").as[String].toOption, Some("oc_a"))
    assertEquals(bySession("s3").hcursor.downField("sessionName").as[String].toOption, Some("s3"))
    assert(!bySession.contains("s4"), "a session with no feishu entry is not listed")
  }

  // ───────────────────────────── lifecycle containment ─────────────────────────────

  test("FB-R11 start without any credential fails soft; stop is idempotent and safe to call twice") {
    val (ctx, _) = newCtx(Nil)
    val p = plugin(RecordingSend().fn)
    for
      _ <- p.start(ctx) // no credentials under tmpRoot: warn + registered-but-unconnected, never a throw
      _ <- p.stop
      _ <- p.stop
    yield ()
  }
end FeishuBridgePluginSpec
