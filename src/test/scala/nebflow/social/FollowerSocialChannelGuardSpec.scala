package nebflow.social

import cats.effect.{IO, Ref}
import io.circe.Json
import io.circe.syntax.*
import munit.CatsEffectSuite
import nebflow.bridge.{BridgeContext, BridgeManager, BridgePlugin}
import nebflow.shared.SessionMeta

import java.nio.file.{Files, Path}

/**
 * Isolated synthetic dual-instance defensive regression suite for
 * `InstanceRoleStore`, `SocialChannels.isEffectivelyEnabled`,
 * `SocialBridgeRoleSync`, `FeishuBridgePlugin`, and `WeixinIlinkBridgePlugin`.
 *
 * Scope:
 *   - Offline synthetic roots, synthetic device bindings, and recording
 *     send/inject seams only (zero real channels, zero real credentials, zero
 *     live Mac/Windows state touched).
 *   - Verifies local authority fail-closed semantics, dual-instance positive
 *     control (primary + follower => no dual-receive), demotion teardown +
 *     late-callback defense, config/secret/history preservation, NebLink
 *     non-interference, explicit promotion recovery without replay, and
 *     negative control (unregistered legacy root with copied channel config
 *     remains standalone).
 */
class FollowerSocialChannelGuardSpec extends CatsEffectSuite:

  private def tmpRoot(prefix: String = "nb-role-guard-"): os.Path =
    os.temp.dir(prefix = prefix)

  private def noOpRestrict(@annotation.unused p: Path): Unit = ()

  private def writeDevice(root: os.Path, deviceId: String): Unit =
    val p = root / "device.json"
    os.write.over(
      p,
      Json
        .obj(
          "deviceId" -> deviceId.asJson,
          "deviceName" -> s"synth-$deviceId".asJson,
          "platform" -> "linux".asJson,
          "deviceSecret" -> "synth-secret".asJson
        )
        .noSpaces
    )

  private def bindingFor(expectedRoot: os.Path, fp: String)(
    root: os.Path
  ): Either[String, InstanceRoleStore.DeviceBinding] =
    val devPath = root / "device.json"
    if !os.exists(devPath) then Left("missing device.json")
    else
      io.circe.parser
        .parse(os.read(devPath))
        .toOption
        .flatMap(_.hcursor.downField("deviceId").as[String].toOption) match
        case Some(id) if id.nonEmpty =>
          Right(InstanceRoleStore.DeviceBinding(id, Some(InstanceRoleStore.sha256Hex(fp))))
        case _ => Left("invalid device.json")

  private def seedBothChannels(root: os.Path): Unit =
    // Create secret files with dummy values and bypass OS-specific ACL checks in unit temp dirs
    val feishuBody = Json.obj(
      "enabled" -> true.asJson,
      "fields" -> Json.obj(
        "app_id" -> "cli_synth00000000001".asJson,
        "app_secret" -> "synth-app-secret".asJson,
        "region" -> "feishu".asJson
      )
    )
    val weixinBody = Json.obj(
      "enabled" -> true.asJson,
      "fields" -> Json.obj(
        "bot_token" -> "synth-bot-token".asJson,
        "ilink_bot_id" -> "synth-bot-id".asJson,
        "ilink_user_id" -> "synth-user-id".asJson,
        "sidecar_url" -> s"http://127.0.0.1:${scala.util.Using.resource(new java.net.ServerSocket(0))(_.getLocalPort)}".asJson
      )
    )
    assert(SocialChannels.save(root, "feishu", feishuBody).isRight)
    assert(SocialChannels.save(root, "weixin-ilink", weixinBody).isRight)

  private def makeContext(
    sessions: List[SessionMeta],
    injected: Ref[IO, List[(String, String, String)]]
  ): BridgeContext =
    new BridgeContext:
      def injectMessage(
        sessionId: String,
        content: String,
        senderId: Option[String],
        origin: Option[nebflow.bridge.BridgeOrigin]
      ): IO[Unit] =
        injected.update(_ :+ ((origin.map(_.channelId).getOrElse("unknown"), sessionId, content)))
      def interruptAgent(sessionId: String): IO[Unit] = IO.unit
      def listSessions: IO[List[SessionMeta]] = IO.pure(sessions)
      def sessionMeta(sessionId: String): IO[Option[SessionMeta]] = IO.pure(sessions.find(_.id == sessionId))
      def updateBridgeConfig(sessionId: String, platform: String, config: Option[Json]): IO[Unit] = IO.unit

  private def sessionWithBridges(id: String, chatId: String, ilinkUserId: String): SessionMeta =
    SessionMeta(
      id = id,
      name = "Synth Session",
      createdAt = 1L,
      updatedAt = 1L,
      hasUnread = false,
      bridges = Map(
        "feishu" -> Json.obj("chat_id" -> chatId.asJson),
        "weixin-ilink" -> Json.obj("ilink_user_id" -> ilinkUserId.asJson)
      )
    )

  test("InstanceRoleStore: unregistered is standalone, follower/migrating/corrupt/mismatch all fail closed") {
    val root = tmpRoot()
    writeDevice(root, "dev-a")
    val resolver = bindingFor(root, "fp-machine-a")

    // 1. Unregistered -> legacy standalone compatibility
    val unreg = InstanceRoleStore.resolve(root, resolver)
    assertEquals(unreg, InstanceRoleStore.RoleResolution.Unregistered)
    assert(unreg.socialChannelsAllowed)

    // 2. Registered primary -> allowed
    assert(
      InstanceRoleStore
        .setRole(root, InstanceRoleStore.InstanceRole.Primary, updatedBy = "test", ensureBinding = resolver)
        .isRight
    )
    assert(InstanceRoleStore.allowsSocialChannels(root, resolver))

    // 3. Registered follower -> blocked
    assert(
      InstanceRoleStore
        .setRole(root, InstanceRoleStore.InstanceRole.Follower, updatedBy = "test", ensureBinding = resolver)
        .isRight
    )
    assert(!InstanceRoleStore.allowsSocialChannels(root, resolver))

    // 4. Registered migrating -> blocked
    assert(
      InstanceRoleStore
        .setRole(root, InstanceRoleStore.InstanceRole.Migrating, updatedBy = "test", ensureBinding = resolver)
        .isRight
    )
    assert(!InstanceRoleStore.allowsSocialChannels(root, resolver))

    // 5. Device mismatch (copied role record to another deviceId or another machine fingerprint) -> fail closed
    assert(
      InstanceRoleStore
        .setRole(root, InstanceRoleStore.InstanceRole.Primary, updatedBy = "test", ensureBinding = resolver)
        .isRight
    )
    val otherMachine = bindingFor(root, "fp-machine-b")
    val fpMismatch = InstanceRoleStore.resolve(root, otherMachine)
    assertEquals(fpMismatch.statusWire, "device_mismatch")
    assert(!fpMismatch.socialChannelsAllowed)

    val otherRoot = tmpRoot("nb-role-copy-")
    writeDevice(otherRoot, "dev-b")
    os.copy.over(InstanceRoleStore.rolePath(root), InstanceRoleStore.rolePath(otherRoot))
    val idMismatch = InstanceRoleStore.resolve(otherRoot, bindingFor(otherRoot, "fp-machine-a"))
    assertEquals(idMismatch.statusWire, "device_mismatch")
    assert(!idMismatch.socialChannelsAllowed)

    // 6. Corrupt JSON or invalid role string -> fail closed (never falls back to standalone)
    os.write.over(InstanceRoleStore.rolePath(root), "{not-valid-json")
    val corrupt = InstanceRoleStore.resolve(root, resolver)
    assertEquals(corrupt.statusWire, "invalid")
    assert(!corrupt.socialChannelsAllowed)

    os.write.over(
      InstanceRoleStore.rolePath(root),
      Json.obj("version" -> 1.asJson, "role" -> "standby".asJson, "deviceId" -> "dev-a".asJson).noSpaces
    )
    val badRole = InstanceRoleStore.resolve(root, resolver)
    assertEquals(badRole.statusWire, "invalid")
    assert(!badRole.socialChannelsAllowed)
  }

  test(
    "Synthetic dual-instance positive control: primary active, follower closed, no dual-receive, NebLink unaffected"
  ) {
    val primaryRoot = tmpRoot("nb-primary-")
    val followerRoot = tmpRoot("nb-follower-")
    writeDevice(primaryRoot, "dev-win")
    writeDevice(followerRoot, "dev-mac")
    val primaryBind = bindingFor(primaryRoot, "fp-win")
    val followerBind = bindingFor(followerRoot, "fp-mac")

    seedBothChannels(primaryRoot)
    seedBothChannels(followerRoot)

    assert(InstanceRoleStore.setRole(primaryRoot, InstanceRoleStore.InstanceRole.Primary, "test", primaryBind).isRight)
    assert(
      InstanceRoleStore.setRole(followerRoot, InstanceRoleStore.InstanceRole.Follower, "test", followerBind).isRight
    )

    // Config preserved on follower even though effective enablement is false
    assert(SocialChannels.isEnabled(followerRoot, "feishu"))
    assert(SocialChannels.isEnabled(followerRoot, "weixin-ilink"))
    assert(!SocialChannels.isEffectivelyEnabled(followerRoot, "feishu", followerBind))
    assert(!SocialChannels.isEffectivelyEnabled(followerRoot, "weixin-ilink", followerBind))
    assert(SocialChannels.isEffectivelyEnabled(primaryRoot, "feishu", primaryBind))
    assert(SocialChannels.isEffectivelyEnabled(primaryRoot, "weixin-ilink", primaryBind))

    val channelsPayload = SocialChannels.channelsJson(followerRoot, Set.empty, followerBind)
    assertEquals(
      channelsPayload.hcursor.downField("channels").downField("feishu").downField("enabled").as[Boolean],
      Right(true)
    )
    assertEquals(
      channelsPayload.hcursor.downField("channels").downField("feishu").downField("effectiveEnabled").as[Boolean],
      Right(false)
    )

    val sessions = List(sessionWithBridges("s1", "oc_shared_group", "ilink_u1"))

    for
      primaryInjected <- Ref.of[IO, List[(String, String, String)]](Nil)
      followerInjected <- Ref.of[IO, List[(String, String, String)]](Nil)
      primarySent <- Ref.of[IO, List[(String, String)]](Nil)
      followerSent <- Ref.of[IO, List[(String, String)]](Nil)
      primaryCtx = makeContext(sessions, primaryInjected)
      followerCtx = makeContext(sessions, followerInjected)
      primaryMgr <- BridgeManager.create(primaryCtx)
      followerMgr <- BridgeManager.create(followerCtx)
      // Non-social NebLink-style plugin must remain unaffected on follower
      neblinkPlugin = new BridgePlugin:
        val name: String = "neblink-transfer"
        def start(ctx: BridgeContext): IO[Unit] = IO.unit
        val stop: IO[Unit] = IO.unit
        def onAgentEvent(sessionId: String, event: Json): IO[Unit] = IO.unit
        override def refreshRoutes: IO[Unit] = IO.unit
      _ <- followerMgr.register(neblinkPlugin)
      _ <- followerMgr.startOne("neblink-transfer")
      // Build offline plugins (using synthetic Weixin plugins and recording Feishu plugins)
      pFeishu = new FeishuBridgePlugin(
        primaryRoot,
        send = (_, _, _, chatId, text) =>
          primarySent
            .update(_ :+ ("feishu", s"$chatId:$text"))
            .as(FeishuChannel.SendResult(true, Some("fm-1"), 0, "ok", "", "chat_id")),
        pinnedCreds = Some(FeishuCredentials.Credential("cli_synth", "sec", "test")),
        readBinding = primaryBind,
        connectSeam = Some(() => ())
      )
      fFeishu = new FeishuBridgePlugin(
        followerRoot,
        send = (_, _, _, chatId, text) =>
          followerSent
            .update(_ :+ ("feishu", s"$chatId:$text"))
            .as(FeishuChannel.SendResult(true, Some("fm-2"), 0, "ok", "", "chat_id")),
        pinnedCreds = Some(FeishuCredentials.Credential("cli_synth", "sec", "test")),
        readBinding = followerBind,
        connectSeam = Some(() => ())
      )
      pWeixin = new WeixinIlinkBridgePlugin(
        primaryRoot,
        send = _ =>
          (to, text) =>
            primarySent
              .update(_ :+ ("weixin-ilink", s"$to:$text"))
              .as(WeixinOutboundAdapter.SendResult(true, true, Some("wm-1"), 0, "ok")),
        readBinding = primaryBind
      )
      fWeixin = new WeixinIlinkBridgePlugin(
        followerRoot,
        send = _ =>
          (to, text) =>
            followerSent
              .update(_ :+ ("weixin-ilink", s"$to:$text"))
              .as(WeixinOutboundAdapter.SendResult(true, true, Some("wm-2"), 0, "ok")),
        readBinding = followerBind
      )
      // Sync both managers via SocialBridgeRoleSync (using offline plugin factories)
      _ <- SocialBridgeRoleSync.syncAll(
        primaryMgr,
        primaryRoot,
        readBinding = primaryBind,
        feishuFactory = _ => pFeishu,
        weixinFactory = _ => pWeixin
      )
      _ <- SocialBridgeRoleSync.syncAll(
        followerMgr,
        followerRoot,
        readBinding = followerBind,
        feishuFactory = _ => fFeishu,
        weixinFactory = _ => fWeixin
      )
      pNames <- primaryMgr.registeredNames
      fNames <- followerMgr.registeredNames
      _ = assertEquals(pNames, Set("feishu", "weixin-ilink"))
      _ = assertEquals(fNames, Set("neblink-transfer"))
      // Verify follower refuses direct start() too
      _ <- fFeishu.start(followerCtx)
      _ <- fWeixin.start(followerCtx)
      _ = assert(!fWeixin.connected)
      // Simulate identical inbound event arriving on both instances
      feishuIn = FeishuMessage
        .inboundFrom(
          eventId = Some("evt_1"),
          messageId = Some("m1"),
          chatId = Some("oc_shared_group"),
          messageType = Some("text"),
          contentRaw = Some("""{"text":"hello"}"""),
          createTime = None
        )
        .toOption
        .get
      _ <- pFeishu.rebuildRoutes(primaryCtx)
      _ <- pFeishu.intake(primaryCtx, feishuIn)
      _ <- fFeishu.intake(followerCtx, feishuIn)
      weixinIn = WeixinIlinkBridgePlugin.Inbound(Some("ilink_u1"), Some("hi weixin"), Some("wm1"))
      _ <- pWeixin.rebuildRoutes(primaryCtx)
      vPrimary <- pWeixin.intake(primaryCtx, weixinIn)
      vFollower <- fWeixin.deliver(weixinIn)
      _ = assertEquals(vPrimary, WeixinIlinkBridgePlugin.Verdict.Injected("s1"))
      _ = assertEquals(vFollower, WeixinIlinkBridgePlugin.Verdict.Dropped("adapter-not-started"))
      vFollowerDirect <- fWeixin.intake(followerCtx, weixinIn)
      _ = assertEquals(vFollowerDirect, WeixinIlinkBridgePlugin.Verdict.Dropped("role-disabled"))
      pIn <- primaryInjected.get
      fIn <- followerInjected.get
      _ = assertEquals(pIn.size, 2)
      _ = assertEquals(fIn, Nil) // ZERO dual-receive on follower
      // Outbound: primary delivers, follower drops
      _ <- pFeishu.reply("s1", "reply-from-primary")
      _ <- fFeishu.reply("s1", "reply-from-follower")
      _ <- pWeixin.reply("s1", "wx-from-primary")
      _ <- fWeixin.reply("s1", "wx-from-follower")
      pOut <- primarySent.get
      fOut <- followerSent.get
      _ = assertEquals(pOut.size, 2)
      _ = assertEquals(fOut, Nil)
    yield ()
  }

  test(
    "Demotion immediately stops active bridges, drops late callbacks/outbound, preserves config, and explicit promotion re-enables without replay"
  ) {
    val root = tmpRoot("nb-demote-")
    writeDevice(root, "dev-switch")
    val bind = bindingFor(root, "fp-switch")
    seedBothChannels(root)
    assert(InstanceRoleStore.setRole(root, InstanceRoleStore.InstanceRole.Primary, "test", bind).isRight)

    val sessions = List(sessionWithBridges("s1", "oc_1", "wx_u1"))

    for
      injected <- Ref.of[IO, List[(String, String, String)]](Nil)
      sent <- Ref.of[IO, List[(String, String)]](Nil)
      ctx = makeContext(sessions, injected)
      mgr <- BridgeManager.create(ctx)
      feishu = new FeishuBridgePlugin(
        root,
        send = (_, _, _, chatId, text) =>
          sent
            .update(_ :+ ("feishu", s"$chatId:$text"))
            .as(FeishuChannel.SendResult(true, Some("fm-3"), 0, "ok", "", "chat_id")),
        pinnedCreds = Some(FeishuCredentials.Credential("cli_synth", "sec", "test")),
        readBinding = bind,
        connectSeam = Some(() => ())
      )
      weixin = new WeixinIlinkBridgePlugin(
        root,
        send = _ =>
          (to, text) =>
            sent
              .update(_ :+ ("weixin-ilink", s"$to:$text"))
              .as(WeixinOutboundAdapter.SendResult(true, true, Some("wm-3"), 0, "ok")),
        readBinding = bind
      )
      _ <- SocialBridgeRoleSync.syncAll(
        mgr,
        root,
        readBinding = bind,
        feishuFactory = _ => feishu,
        weixinFactory = _ => weixin
      )
      _ <- feishu.rebuildRoutes(ctx)
      _ <- weixin.rebuildRoutes(ctx)
      namesBefore <- mgr.registeredNames
      _ = assertEquals(namesBefore, Set("feishu", "weixin-ilink"))
      // Demote to follower -> immediate unregister & stop
      _ = assert(InstanceRoleStore.setRole(root, InstanceRoleStore.InstanceRole.Follower, "test", bind).isRight)
      _ <- SocialBridgeRoleSync.syncAll(
        mgr,
        root,
        readBinding = bind,
        feishuFactory = _ => feishu,
        weixinFactory = _ => weixin
      )
      namesAfter <- mgr.registeredNames
      _ = assertEquals(namesAfter, Set.empty[String])
      _ = assert(!weixin.connected)
      // Late inbound / card / outbound callbacks while demoted must be dropped
      _ <- feishu.intake(
        ctx,
        FeishuMessage
          .inboundFrom(
            eventId = Some("evt_late"),
            messageId = Some("m-late"),
            chatId = Some("oc_1"),
            messageType = Some("text"),
            contentRaw = Some("""{"text":"late"}"""),
            createTime = None
          )
          .toOption
          .get
      )
      cardResp <- feishu.handleCardAction(
        ctx,
        FeishuChannel.CardAction(Some("ou_1"), Some("oc_1"), None, Json.obj())
      )
      _ = assertEquals(cardResp.toast, Some(FeishuAskCard.ToastCannotHandle))
      vLateWx <- weixin.deliver(WeixinIlinkBridgePlugin.Inbound(Some("wx_u1"), Some("late wx"), Some("wm-late")))
      _ = assertEquals(vLateWx, WeixinIlinkBridgePlugin.Verdict.Dropped("adapter-not-started"))
      vLateWxDirect <- weixin.intake(
        ctx,
        WeixinIlinkBridgePlugin.Inbound(Some("wx_u1"), Some("late wx"), Some("wm-late"))
      )
      _ = assertEquals(vLateWxDirect, WeixinIlinkBridgePlugin.Verdict.Dropped("role-disabled"))
      _ <- feishu.reply("s1", "late-outbound-feishu")
      _ <- weixin.reply("s1", "late-outbound-weixin")
      // Hot-reload save while follower must keep bridges closed
      _ = assert(SocialChannels.save(root, "feishu", Json.obj("enabled" -> true.asJson), noOpRestrict).isRight)
      _ <- SocialBridgeRoleSync.syncAll(
        mgr,
        root,
        readBinding = bind,
        feishuFactory = _ => feishu,
        weixinFactory = _ => weixin
      )
      namesAfterHotReload <- mgr.registeredNames
      _ = assertEquals(namesAfterHotReload, Set.empty[String])
      inWhileDemoted <- injected.get
      outWhileDemoted <- sent.get
      _ = assertEquals(inWhileDemoted, Nil)
      _ = assertEquals(outWhileDemoted, Nil)
      // User config and secrets remain intact
      _ = assert(SocialChannels.isEnabled(root, "feishu"))
      _ = assert(SocialChannels.isEnabled(root, "weixin-ilink"))
      // Explicit promotion back to primary re-enables without replaying disabled-period messages
      _ = assert(InstanceRoleStore.setRole(root, InstanceRoleStore.InstanceRole.Primary, "test", bind).isRight)
      _ <- SocialBridgeRoleSync.syncAll(
        mgr,
        root,
        readBinding = bind,
        feishuFactory = _ =>
          new FeishuBridgePlugin(
            root,
            send = (_, _, _, chatId, text) =>
              sent
                .update(_ :+ ("feishu", s"$chatId:$text"))
                .as(FeishuChannel.SendResult(true, Some("fm-4"), 0, "ok", "", "chat_id")),
            pinnedCreds = Some(FeishuCredentials.Credential("cli_synth", "sec", "test")),
            readBinding = bind,
            connectSeam = Some(() => ())
          ),
        weixinFactory = _ =>
          new WeixinIlinkBridgePlugin(
            root,
            send = _ =>
              (to, text) =>
                sent
                  .update(_ :+ ("weixin-ilink", s"$to:$text"))
                  .as(WeixinOutboundAdapter.SendResult(true, true, Some("wm-4"), 0, "ok")),
            readBinding = bind
          )
      )
      namesAfterPromote <- mgr.registeredNames
      _ = assertEquals(namesAfterPromote, Set("feishu", "weixin-ilink"))
      inAfterPromote <- injected.get
      outAfterPromote <- sent.get
      _ = assertEquals(inAfterPromote, Nil) // no replay of disabled-period inbound
      _ = assertEquals(outAfterPromote, Nil) // no replay of disabled-period outbound
    yield ()
  }

  test("Negative control: unregistered legacy root with copied channel config stays standalone") {
    val legacyRoot = tmpRoot("nb-legacy-")
    seedBothChannels(legacyRoot)
    // No instance-role.json present -> unregistered legacy instance
    assertEquals(InstanceRoleStore.resolve(legacyRoot), InstanceRoleStore.RoleResolution.Unregistered)
    assert(SocialChannels.isEffectivelyEnabled(legacyRoot, "feishu"))
    assert(SocialChannels.isEffectivelyEnabled(legacyRoot, "weixin-ilink"))
  }

end FollowerSocialChannelGuardSpec
