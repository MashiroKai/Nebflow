package nebflow.social

import cats.effect.{Deferred, IO}
import cats.effect.unsafe.implicits.global
import com.lark.oapi.scene.registration.{QRCodeInfo, RegisterAppResult, UserInfo}
import io.circe.Json
import io.circe.syntax.*
import munit.FunSuite
import nebflow.bridge.{BridgeContext, BridgeManager}
import nebflow.core.{BotAvatar, BotRecord}
import nebflow.shared.SessionMeta

import java.nio.file.Files
import scala.collection.mutable.ArrayBuffer

class PerBotFeishuSpec extends FunSuite:

  private def withTempRoot[A](fn: os.Path => A): A =
    val dir = os.Path(Files.createTempDirectory("per-bot-feishu-spec"))
    try fn(dir)
    finally
      try os.remove.all(dir)
      catch case _: Exception => ()

  private def mkBot(id: String, name: String, sessionId: String, isDefault: Boolean = false): BotRecord =
    BotRecord(
      id = id,
      name = name,
      avatar = BotAvatar(),
      intro = "",
      plugins = Nil,
      modelRef = None,
      sessionId = sessionId,
      createdAt = 1000L,
      updatedAt = 1000L,
      isDefault = isDefault
    )

  private def allowAllRole: os.Path => Either[String, InstanceRoleStore.DeviceBinding] =
    _ => Right(InstanceRoleStore.DeviceBinding(deviceId = "dev-test", machineFingerprintHash = None))

  private def stubBridgeContext(
    sessions: List[SessionMeta],
    outboundCalls: ArrayBuffer[(String, String)] = ArrayBuffer.empty
  ): BridgeContext =
    new BridgeContext:
      def injectMessage(
        sessionId: String,
        content: String,
        senderId: Option[String],
        origin: Option[nebflow.bridge.BridgeOrigin]
      ): IO[Unit] =
        IO(outboundCalls += (sessionId -> s"in:$content"))
      def interruptAgent(sessionId: String): IO[Unit] = IO.unit
      def sessionMeta(sessionId: String): IO[Option[SessionMeta]] = IO.pure(sessions.find(_.id == sessionId))
      def listSessions: IO[List[SessionMeta]] = IO.pure(sessions)
      def updateBridgeConfig(sessionId: String, channelId: String, config: Option[Json]): IO[Unit] = IO.unit

  test("per-bot Feishu config persists safely without leaking plaintext secrets") {
    withTempRoot { root =>
      val botA = mkBot("bot-a", "AlphaBot", "bot-sess-a")
      val secretPlain = "sec_super_secret_value_12345"
      val body = Json.obj(
        "enabled" -> true.asJson,
        "fields" -> Json.obj(
          "app_id" -> "cli_aaaaaaaaaaaaaaaa".asJson,
          "app_secret" -> secretPlain.asJson,
          "region" -> "feishu".asJson,
          "allowed_open_ids" -> "ou_123,ou_456".asJson
        )
      )

      val res = SocialChannels.saveForBot(root, botA.id, botA.isDefault, body, List(botA))
      assert(res.isRight, s"expected saveForBot Right, got $res")
      assert(SocialChannels.isEnabledForBot(root, botA.id, botA.isDefault))
      assert(SocialChannels.verifiedForBot(root, botA.id, botA.isDefault))

      val json = SocialChannels.botFeishuJson(root, botA.id, botA.isDefault, Set(s"feishu:${botA.id}"), allowAllRole)
      val rendered = json.noSpaces
      assert(!rendered.contains(secretPlain), "botFeishuJson must never leak plaintext secret")
      assertEquals(json.hcursor.downField("appId").as[String].toOption, Some("cli_aaaaaaaaaaaaaaaa"))
      assertEquals(json.hcursor.downField("adapterRegistered").as[Boolean].toOption, Some(true))
      assertEquals(
        json.hcursor.downField("secrets").downField("app_secret").downField("exists").as[Boolean].toOption,
        Some(true)
      )

      val resolved = FeishuCredentials.resolveForBot(root, botA.id, botA.isDefault)
      assertEquals(resolved.map(_.appId), Right("cli_aaaaaaaaaaaaaaaa"))
      assertEquals(resolved.map(_.appSecret), Right(secretPlain))
    }
  }

  test("default bot falls back smoothly to legacy global feishu config and shadows on unbind") {
    withTempRoot { root =>
      val legacyBody = Json.obj(
        "enabled" -> true.asJson,
        "fields" -> Json.obj(
          "app_id" -> "cli_legacy1111111111".asJson,
          "app_secret" -> "legacy_secret_999".asJson,
          "region" -> "feishu".asJson
        )
      )
      assert(SocialChannels.save(root, "feishu", legacyBody).isRight)

      val defaultBot = mkBot("bot-default", "MainBot", "main", isDefault = true)
      val customBot = mkBot("bot-custom", "CustomBot", "bot-sess-custom", isDefault = false)

      assert(SocialChannels.isEnabledForBot(root, defaultBot.id, defaultBot.isDefault))
      assert(SocialChannels.verifiedForBot(root, defaultBot.id, defaultBot.isDefault))
      assert(!SocialChannels.isEnabledForBot(root, customBot.id, customBot.isDefault))

      val defaultJson = SocialChannels.botFeishuJson(root, defaultBot.id, defaultBot.isDefault, Set.empty, allowAllRole)
      assertEquals(defaultJson.hcursor.downField("isLegacyFallback").as[Boolean].toOption, Some(true))
      assertEquals(defaultJson.hcursor.downField("appId").as[String].toOption, Some("cli_legacy1111111111"))

      val resolved = FeishuCredentials.resolveForBot(root, defaultBot.id, defaultBot.isDefault)
      assertEquals(resolved.map(_.appId), Right("cli_legacy1111111111"))

      // Unbinding default bot shadows legacy config
      assert(SocialChannels.unbindForBot(root, defaultBot.id).isRight)
      assert(!SocialChannels.isEnabledForBot(root, defaultBot.id, defaultBot.isDefault))
      assert(!SocialChannels.verifiedForBot(root, defaultBot.id, defaultBot.isDefault))
    }
  }

  test("prevents binding the same app_id to two different bots and frees it on unbind") {
    withTempRoot { root =>
      val botA = mkBot("bot-a", "AlphaBot", "bot-sess-a")
      val botB = mkBot("bot-b", "BetaBot", "bot-sess-b")
      val bots = List(botA, botB)

      val bodyA = Json.obj(
        "enabled" -> true.asJson,
        "fields" -> Json.obj(
          "app_id" -> "cli_shared1234567890".asJson,
          "app_secret" -> "secret_a".asJson
        )
      )
      assert(SocialChannels.saveForBot(root, botA.id, botA.isDefault, bodyA, bots).isRight)

      val bodyB = Json.obj(
        "enabled" -> true.asJson,
        "fields" -> Json.obj(
          "app_id" -> "cli_shared1234567890".asJson,
          "app_secret" -> "secret_b".asJson
        )
      )
      val conflict = SocialChannels.saveForBot(root, botB.id, botB.isDefault, bodyB, bots)
      assertEquals(conflict, Left(SocialChannels.Failure.AppIdConflict("cli_shared1234567890", "bot-a", "AlphaBot")))

      // After unbinding botA, botB can bind the same app_id
      assert(SocialChannels.unbindForBot(root, botA.id).isRight)
      assert(SocialChannels.saveForBot(root, botB.id, botB.isDefault, bodyB, bots).isRight)
    }
  }

  test("multi-bot FeishuBridgePlugin instances isolate inbound/outbound routing by bot sessionId") {
    withTempRoot { root =>
      val botA = mkBot("bot-a", "AlphaBot", "bot-sess-a")
      val botB = mkBot("bot-b", "BetaBot", "bot-sess-b")

      val sentA = ArrayBuffer.empty[(String, String)]
      val sentB = ArrayBuffer.empty[(String, String)]

      val sessA = SessionMeta(
        id = botA.sessionId,
        name = botA.name,
        createdAt = 1L,
        updatedAt = 1L,
        hasUnread = false,
        bridges = Map("feishu:bot-a" -> Json.obj("chat_id" -> "oc_chat_a".asJson))
      )
      val sessB = SessionMeta(
        id = botB.sessionId,
        name = botB.name,
        createdAt = 1L,
        updatedAt = 1L,
        hasUnread = false,
        bridges = Map("feishu:bot-b" -> Json.obj("chat_id" -> "oc_chat_b".asJson))
      )
      val ctx = stubBridgeContext(List(sessA, sessB))

      val pluginA = new FeishuBridgePlugin(
        root,
        send = (_, _, _, chatId, text) =>
          IO {
            sentA += (chatId -> text);
            FeishuChannel.SendResult(
              ok = true,
              messageId = Some("m1"),
              code = 0,
              msg = "ok",
              sentAt = "now",
              receiveIdType = "chat_id"
            )
          },
        pinnedCreds = Some(FeishuCredentials.Credential("cli_aaaaaaaaaaaaaaaa", "sec_a", "test")),
        readBinding = allowAllRole,
        connectSeam = Some(() => ()),
        botIdOpt = Some(botA.id),
        targetSessionIdOpt = Some(botA.sessionId),
        isDefaultBot = false
      )
      val pluginB = new FeishuBridgePlugin(
        root,
        send = (_, _, _, chatId, text) =>
          IO {
            sentB += (chatId -> text);
            FeishuChannel.SendResult(
              ok = true,
              messageId = Some("m1"),
              code = 0,
              msg = "ok",
              sentAt = "now",
              receiveIdType = "chat_id"
            )
          },
        pinnedCreds = Some(FeishuCredentials.Credential("cli_bbbbbbbbbbbbbbbb", "sec_b", "test")),
        readBinding = allowAllRole,
        connectSeam = Some(() => ()),
        botIdOpt = Some(botB.id),
        targetSessionIdOpt = Some(botB.sessionId),
        isDefaultBot = false
      )

      val program = for
        mgr <- BridgeManager.create(ctx)
        _ <- mgr.register(pluginA)
        _ <- mgr.register(pluginB)
        _ <- mgr.startAll
        _ <- mgr.dispatchAgentEvent(
          botA.sessionId,
          Json.obj("type" -> "textDelta".asJson, "delta" -> "hello from A".asJson)
        )
        _ <- mgr.dispatchAgentEvent(botA.sessionId, Json.obj("type" -> "done".asJson))
        _ <- mgr.dispatchAgentEvent(
          botB.sessionId,
          Json.obj("type" -> "textDelta".asJson, "delta" -> "hello from B".asJson)
        )
        _ <- mgr.dispatchAgentEvent(botB.sessionId, Json.obj("type" -> "done".asJson))
        _ <- IO.sleep(scala.concurrent.duration.DurationInt(250).millis)
        _ <- mgr.stopAll
      yield ()

      program.unsafeRunSync()

      assertEquals(sentA.toList, List("oc_chat_a" -> "hello from A"))
      assertEquals(sentB.toList, List("oc_chat_b" -> "hello from B"))
    }
  }

  private def waitForScan(sb: FeishuScanBind, scanId: String)(pred: Json => Boolean): IO[Json] =
    (IO.sleep(scala.concurrent.duration.DurationInt(30).millis) *> sb.status(scanId).map(_.getOrElse(Json.obj())))
      .iterateUntil(pred)
      .timeout(scala.concurrent.duration.DurationInt(10).seconds)

  test("per-bot FeishuScanBind isolates QR scan-bind persistence per botId without cross-talk") {
    withTempRoot { root =>
      val botA = mkBot("bot-qr-a", "QrBotA", "bot-sess-qr-a")
      val botB = mkBot("bot-qr-b", "QrBotB", "bot-sess-qr-b")
      val bots = List(botA, botB)

      val gateA = Deferred.unsafe[IO, Unit]
      val gateB = Deferred.unsafe[IO, Unit]
      val activatedBots = ArrayBuffer.empty[String]

      val sbA = new FeishuScanBind(
        root = root,
        registerFn = opts =>
          Option(opts.getOnQRCode)
            .foreach(_.accept(new QRCodeInfo("https://accounts.feishu.cn/qr?user_code=AAAA-1111", 600)))
          gateA.get.unsafeRunSync()
          new RegisterAppResult("cli_qraaaaaaaaaaaaaaaa", "sec_qr_a", new UserInfo("ou_a", "feishu"))
        ,
        activate = IO(activatedBots += botA.id),
        persistFn =
          Some(body => IO.blocking(SocialChannels.saveForBot(root, botA.id, botA.isDefault, body, bots).map(_ => ())))
      )
      val sbB = new FeishuScanBind(
        root = root,
        registerFn = opts =>
          Option(opts.getOnQRCode)
            .foreach(_.accept(new QRCodeInfo("https://accounts.feishu.cn/qr?user_code=BBBB-2222", 600)))
          gateB.get.unsafeRunSync()
          new RegisterAppResult("cli_qrbbbbbbbbbbbbbbbb", "sec_qr_b", new UserInfo("ou_b", "feishu"))
        ,
        activate = IO(activatedBots += botB.id),
        persistFn =
          Some(body => IO.blocking(SocialChannels.saveForBot(root, botB.id, botB.isDefault, body, bots).map(_ => ())))
      )

      val program = for
        beginA <- sbA.begin()
        beginB <- sbB.begin()
        scanA = beginA.hcursor.downField("scanId").as[String].getOrElse("")
        scanB = beginB.hcursor.downField("scanId").as[String].getOrElse("")
        qrA <- waitForScan(sbA, scanA)(_.hcursor.downField("state").as[String].toOption.contains("qr_ready"))
        qrB <- waitForScan(sbB, scanB)(_.hcursor.downField("state").as[String].toOption.contains("qr_ready"))
        _ = assertEquals(qrA.hcursor.downField("userCode").as[String].toOption, Some("AAAA-1111"))
        _ = assertEquals(qrB.hcursor.downField("userCode").as[String].toOption, Some("BBBB-2222"))
        _ <- gateA.complete(())
        doneA <- waitForScan(sbA, scanA)(_.hcursor.downField("state").as[String].toOption.contains("done"))
        _ = assertEquals(doneA.hcursor.downField("appId").as[String].toOption, Some("cli_qraaaaaaaaaaaaaaaa"))
        // botB is still in qr_ready while botA is done
        stillB <- sbB.status(scanB).map(_.getOrElse(Json.obj()))
        _ = assertEquals(stillB.hcursor.downField("state").as[String].toOption, Some("qr_ready"))
        _ <- gateB.complete(())
        doneB <- waitForScan(sbB, scanB)(_.hcursor.downField("state").as[String].toOption.contains("done"))
        _ = assertEquals(doneB.hcursor.downField("appId").as[String].toOption, Some("cli_qrbbbbbbbbbbbbbbbb"))
      yield ()

      program.unsafeRunSync()

      assertEquals(activatedBots.toList, List(botA.id, botB.id))
      assertEquals(
        FeishuCredentials.resolveForBot(root, botA.id, botA.isDefault).map(_.appId),
        Right("cli_qraaaaaaaaaaaaaaaa")
      )
      assertEquals(
        FeishuCredentials.resolveForBot(root, botB.id, botB.isDefault).map(_.appId),
        Right("cli_qrbbbbbbbbbbbbbbbb")
      )
    }
  }

  test("per-bot FeishuScanBind rejects duplicate appId across bots via AppIdConflict") {
    withTempRoot { root =>
      val botA = mkBot("bot-qr-1", "BotOne", "bot-sess-1")
      val botB = mkBot("bot-qr-2", "BotTwo", "bot-sess-2")
      val bots = List(botA, botB)

      val sbA = new FeishuScanBind(
        root = root,
        registerFn = _ => new RegisterAppResult("cli_dupqr12345678901", "sec_1", new UserInfo("ou_1", "feishu")),
        activate = IO.unit,
        persistFn =
          Some(body => IO.blocking(SocialChannels.saveForBot(root, botA.id, botA.isDefault, body, bots).map(_ => ())))
      )
      val sbB = new FeishuScanBind(
        root = root,
        registerFn = _ => new RegisterAppResult("cli_dupqr12345678901", "sec_2", new UserInfo("ou_2", "feishu")),
        activate = IO.unit,
        persistFn =
          Some(body => IO.blocking(SocialChannels.saveForBot(root, botB.id, botB.isDefault, body, bots).map(_ => ())))
      )

      val program = for
        bA <- sbA.begin()
        sA = bA.hcursor.downField("scanId").as[String].getOrElse("")
        doneA <- waitForScan(sbA, sA)(_.hcursor.downField("state").as[String].toOption.contains("done"))
        _ = assertEquals(doneA.hcursor.downField("appId").as[String].toOption, Some("cli_dupqr12345678901"))
        bB <- sbB.begin()
        sB = bB.hcursor.downField("scanId").as[String].getOrElse("")
        failB <- waitForScan(sbB, sB)(_.hcursor.downField("state").as[String].toOption.contains("failed"))
        _ = assert(failB.hcursor.downField("error").as[String].getOrElse("").contains("already bound to BotOne"))
      yield ()

      program.unsafeRunSync()
    }
  }
