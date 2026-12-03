package nebflow.social

import cats.effect.unsafe.implicits.global
import cats.effect.{Deferred, IO, Ref}
import io.circe.Json
import io.circe.syntax.*
import munit.CatsEffectSuite
import nebflow.bridge.{BridgeContext, BridgeManager}
import nebflow.shared.SessionMeta

import java.nio.file.{Files, Path}

/**
 * Scratch verification (merge-queue node, 2026-11-29, coexist tree
 * guard 8d94890c7 + video 24f9706ed): REPEATED demotion while the first
 * bounded drain is still unsettled must NOT answer success.
 *
 * This spec DEMONSTRATES the suspected defect shape: demote #1 times out on
 * the bounded drain (503 face, bridges already unregistered); a demote #2
 * issued while the residual leg is still in flight finds NO registered
 * instances, so `feishuInst.forall(...)` is vacuously true and the caller is
 * told the shutdown settled — while a send is still on the wire.
 *
 * The last assertion states the CORRECT semantics; its failure is the
 * evidence that blocks this combo. Synthetic only: no real channels, no
 * credentials, no ports, no bypass probes.
 */
class RepeatDemotionVacuousSuccessSpec extends CatsEffectSuite:

  private def tmpRoot(prefix: String = "nb-repeat-demote-"): os.Path =
    os.Path(Files.createTempDirectory(prefix))

  private def writeDevice(root: os.Path, deviceId: String): Unit =
    os.write.over(
      root / "device.json",
      Json
        .obj(
          "deviceId" -> deviceId.asJson,
          "deviceName" -> s"synth-$deviceId".asJson,
          "platform" -> "linux".asJson,
          "deviceSecret" -> "synth-secret".asJson
        )
        .noSpaces
    )

  private def bindingFor(fp: String)(root: os.Path): Either[String, InstanceRoleStore.DeviceBinding] =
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

  private def recordingInjectContext(
    sessions: List[SessionMeta],
    log: Ref[IO, List[String]]
  ): BridgeContext =
    new BridgeContext:
      def injectMessage(
        sessionId: String,
        content: String,
        senderId: Option[String],
        origin: Option[nebflow.bridge.BridgeOrigin]
      ): IO[Unit] = log.update(_ :+ s"injection-done:$sessionId")
      def interruptAgent(sessionId: String): IO[Unit] = IO.unit
      def listSessions: IO[List[SessionMeta]] = IO.pure(sessions)
      def sessionMeta(sessionId: String): IO[Option[SessionMeta]] = IO.pure(sessions.find(_.id == sessionId))
      def updateBridgeConfig(sessionId: String, platform: String, config: Option[Json]): IO[Unit] = IO.unit

  test("repeat demotion while first drain unsettled must not answer settled success"):
    val root = tmpRoot()
    writeDevice(root, "dev-repeat-demotion")
    val bind = bindingFor("fp-repeat-demotion")
    seedBothChannels(root)
    assert(InstanceRoleStore.setRole(root, InstanceRoleStore.InstanceRole.Primary, "test", bind).isRight)

    for
      entered <- Deferred[IO, Unit]
      release <- Deferred[IO, Unit]
      released <- Ref.of[IO, Boolean](false)
      log <- Ref.of[IO, List[String]](Nil)
      ctx = recordingInjectContext(List(sessionWithBridges("s1", "oc_1", "wx_u1")), log)
      mgr <- BridgeManager.create(ctx)
      weixin = new WeixinIlinkBridgePlugin(
        root,
        send = _ =>
          (to, text) =>
            entered.complete(()).void *> release.get *> released.set(true) *>
              IO.pure(WeixinOutboundAdapter.SendResult(true, true, Some("wm-r"), 0, "ok")),
        readBinding = bind,
        drainBoundMillis = 150L // tiny offline bound for the deterministic timeout
      )
      // Promote: both bridges registered.
      _ <- SocialBridgeRoleSync.syncAll(
        mgr,
        root,
        readBinding = bind,
        feishuFactory = _ => new FeishuBridgePlugin(root, readBinding = bind, connectSeam = Some(() => ())),
        weixinFactory = _ => weixin
      )
      _ <- weixin.rebuildRoutes(ctx)
      // One outbound leg enters the wire and BLOCKS in the send seam.
      leg <- weixin.reply("s1", "in-flight at demote").start
      _ <- entered.get
      // Demote #1: role persisted follower, then syncAll unregisters with a
      // bounded drain that must time out (leg still held).
      _ = assert(InstanceRoleStore.setRole(root, InstanceRoleStore.InstanceRole.Follower, "test", bind).isRight)
      o1 <- SocialBridgeRoleSync.syncAll(
        mgr,
        root,
        readBinding = bind,
        feishuFactory = _ => new FeishuBridgePlugin(root, readBinding = bind, connectSeam = Some(() => ())),
        weixinFactory = _ => weixin
      )
      _ = assert(!o1.drainsSettled, "demote #1 must honestly report the unsettled drain")
      namesAfter1 <- mgr.registeredNames
      _ = assertEquals(namesAfter1, Set.empty[String], "demote #1 unregistered both bridges")
      legStillInFlight <- released.get.map(released => !released)
      _ = assert(legStillInFlight, "precondition: residual leg is still on the wire")
      // Demote #2 (repeat) while the residual leg is STILL in flight.
      o2 <- SocialBridgeRoleSync.syncAll(
        mgr,
        root,
        readBinding = bind,
        feishuFactory = _ => new FeishuBridgePlugin(root, readBinding = bind, connectSeam = Some(() => ())),
        weixinFactory = _ => weixin
      )
      legStillInFlight2 <- released.get.map(released => !released)
      _ = assert(legStillInFlight2, "residual leg is still on the wire at demote #2")
      // Correct semantics: a leg is still owed, so the repeat must NOT answer
      // settled success. Failure of this assertion = the vacuous-success defect.
      _ = assert(
        !o2.drainsSettled,
        s"DEFECT CHECK: repeat demotion answered drainsSettled=${o2.drainsSettled} while a residual leg was still on the wire"
      )
      _ <- release.complete(())
      _ <- leg.joinWithNever
    yield ()

end RepeatDemotionVacuousSuccessSpec
