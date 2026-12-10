package nebflow.core.tools

import cats.effect.IO
import io.circe.JsonObject
import io.circe.parser.parse
import io.circe.syntax.*
import munit.CatsEffectSuite
import nebflow.FriendsSealKit
import nebflow.core.{BotRecord, BotStore, HandoffToBotPort}

class UnifiedSendMessageSpec extends CatsEffectSuite:

  test("parseToKind recognizes bot:, friend:, group:, device:, and local"):
    assertEquals(FriendMessageTool.parseToKind("bot:Coder"), Right(FriendMessageTool.ToKind.Bot("Coder")))
    assertEquals(FriendMessageTool.parseToKind("BOT:bot-123"), Right(FriendMessageTool.ToKind.Bot("bot-123")))
    assertEquals(FriendMessageTool.parseToKind("friend:alice"), Right(FriendMessageTool.ToKind.Friend("alice")))
    assertEquals(FriendMessageTool.parseToKind("group:grp-1"), Right(FriendMessageTool.ToKind.Group("grp-1")))
    assertEquals(FriendMessageTool.parseToKind("device:my-pc"), Right(FriendMessageTool.ToKind.Device("my-pc")))
    assertEquals(FriendMessageTool.parseToKind("local"), Right(FriendMessageTool.ToKind.Local))
    assert(FriendMessageTool.parseToKind("bot:   ").isLeft)

  test("SendMessage(to=bot:...) resolves by name or id, delivers, and returns unified receipt"):
    val tmpDir = os.temp.dir(prefix = "unified-send-")
    val store = new BotStore(tmpDir / "bots.json")
    @volatile var deliveredTo: Option[HandoffToBotPort.Request] = None
    val ctx = ToolContext(projectRoot = tmpDir.toString, sessionId = Some("main"))

    HandoffToBotPort.install { req =>
      deliveredTo = Some(req)
      IO.pure(Right("ok"))
    }
    (for
      created <- store.create("Alpha Helper", intro = "Helps with tasks")
      bot = created.toOption.get
      resByName <- HandoffToBotTool.executeHandoffByQuery(
        query = "Alpha Helper",
        taskTitle = "Check build",
        taskDetail = "Please check the build logs",
        contextRefs = Nil,
        ctx = ctx,
        botStoreOverride = Some(store)
      )
      resById <- HandoffToBotTool.executeHandoffByQuery(
        query = bot.id,
        taskTitle = "Check build 2",
        taskDetail = "Second check",
        contextRefs = Nil,
        ctx = ctx,
        botStoreOverride = Some(store)
      )
    yield
      assert(resByName.isRight, s"expected right, got $resByName")
      val raw1 = resByName.toOption.get
      assert(raw1.startsWith(HandoffToBotTool.ReceiptSentinel))
      val json1 = parse(raw1.stripPrefix(HandoffToBotTool.ReceiptSentinel)).toOption.get
      val rcpt1 = json1.hcursor.downField("handoffReceipt")
      assertEquals(rcpt1.downField("targetKind").as[String].toOption, Some("bot"))
      assertEquals(rcpt1.downField("targetId").as[String].toOption, Some(bot.id))
      assertEquals(rcpt1.downField("targetName").as[String].toOption, Some("Alpha Helper"))
      assertEquals(rcpt1.downField("botId").as[String].toOption, Some(bot.id))
      assertEquals(rcpt1.downField("botSessionId").as[String].toOption, Some(bot.sessionId))
      assertEquals(deliveredTo.map(_.targetSessionId), Some(bot.sessionId))

      assert(resById.isRight, s"expected right by id, got $resById")
      val raw2 = resById.toOption.get
      assert(raw2.startsWith(HandoffToBotTool.ReceiptSentinel))
    ).guarantee(IO {
      HandoffToBotPort.clear()
      os.remove.all(tmpDir)
    })

  test("SendMessage(to=bot:...) forbids unauthorized subagent session"):
    val ctx = ToolContext(projectRoot = "/tmp", sessionId = Some("delegate-12345678"))
    FriendMessageTool
      .call(JsonObject("to" -> "bot:Alpha".asJson, "message" -> "hi".asJson), ctx)
      .map {
        case Left(err) => assert(err.message.contains("HANDOFF_TO_BOT_FORBIDDEN"), err.message)
        case Right(v) => fail(s"expected forbidden, got $v")
      }

  test("forced seal: SendMessage(to=bot:...) is NOT blocked by FRIENDS_SEALED"):
    val ctx = ToolContext(projectRoot = "/tmp", sessionId = Some("main"))
    FriendsSealKit.withForceSealed(IO.defer {
      FriendMessageTool
        .call(JsonObject("to" -> "bot:NonExistentBot999".asJson, "message" -> "hi".asJson), ctx)
        .map {
          case Left(err) =>
            assert(
              !err.message.contains(FriendMessageTool.ErrFriendsSealed),
              s"bot: must not be sealed, got: ${err.message}"
            )
            assert(err.message.contains("TARGET_BOT_NOT_FOUND"), s"expected TARGET_BOT_NOT_FOUND, got: ${err.message}")
          case Right(v) => fail(s"expected TARGET_BOT_NOT_FOUND, got $v")
        }
    })

  test("model tool surface exposes ONLY SendMessage; HandoffToBot stays compat-callable via lookupTool"):
    assert(ToolRegistry.ALL_TOOLS.exists(_.name == "SendMessage"))
    assert(!ToolRegistry.ALL_TOOLS.exists(_.name == "HandoffToBot"))
    assert(!ToolRegistry.builtinToolNames.contains("HandoffToBot"))
    assertEquals(ToolRegistry.lookupTool("HandoffToBot"), Some(HandoffToBotTool))
    assert(nebflow.core.ask.AskSessions.TempSessionAllowedTools.contains("SendMessage"))
    assert(!nebflow.core.ask.AskSessions.TempSessionAllowedTools.contains("HandoffToBot"))
    assert(nebflow.core.ask.AskSessions.AllowedTools.contains("SendMessage"))
    assert(!nebflow.core.ask.AskSessions.AllowedTools.contains("HandoffToBot"))
