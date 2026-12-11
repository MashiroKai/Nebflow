package nebflow.core.tools

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import io.circe.syntax.*
import io.circe.{Json, JsonObject}
import nebflow.core.*
import nebflow.core.ask.AskSessions
import nebflow.shared.*
import nebflow.neblink.core.SenderBotIdentity

import java.lang.reflect.{InvocationHandler, Method, Proxy}
import java.nio.file.Files

final class BotPhase3ToolsSpec extends munit.FunSuite:

  private val PascalCasePattern = "^[A-Z][A-Za-z0-9]*$".r

  test("Phase 3 tool naming: ChatHistorySearch, SendMessage, Card are registered; HandoffToBot is compat-only"):
    Set("ChatHistorySearch", "SendMessage", "Card").foreach { name =>
      assert(PascalCasePattern.matches(name), s"tool name '$name' must be PascalCase")
      assert(ToolRegistry.TOOL_MAP.contains(name), s"tool '$name' must be registered")
    }
    assert(!ToolRegistry.ALL_TOOLS.exists(_.name == "HandoffToBot"), "HandoffToBot must not be exposed in ALL_TOOLS")
    assert(!ToolRegistry.builtinToolNames.contains("HandoffToBot"), "HandoffToBot must not be in builtinToolNames")
    assertEquals(ToolRegistry.lookupTool("HandoffToBot"), Some(HandoffToBotTool))

  test(
    "Temp and Canvas Ask allowlists carry kernel base + ChatHistorySearch + SendMessage + Card with Pop on Temp only"
  ):
    val expectedBase = Set("Read", "Glob", "Grep", "Write", "Edit", "Bash")
    val expectedShared =
      expectedBase ++ Set("WebSearch", "WebFetch", "ChatHistorySearch", "SocialRead", "SendMessage", "Card")
    assertEquals(AskSessions.TempSessionAllowedTools, expectedShared ++ Set("AskUserQuestion", "Pop"))
    assert(AskSessions.TempSessionAllowedTools.contains("Card"), "Card must be in TempSessionAllowedTools")
    assert(AskSessions.TempSessionAllowedTools.contains("Pop"), "Pop must stay in TempSessionAllowedTools")
    assert(expectedShared.subsetOf(AskSessions.AllowedTools))
    assert(!AskSessions.AllowedTools.contains("AskUserQuestion"))
    assert(!AskSessions.AllowedTools.contains("Pop"), "Pop must not be in AskSessions.AllowedTools")

    val forbiddenOrchestration = Set("Delegate", "Mail", "Task", "Project", "AgentControl")
    forbiddenOrchestration.foreach { name =>
      assert(!AskSessions.TempSessionAllowedTools.contains(name), s"$name must not be in TempSessionAllowedTools")
      assert(!AskSessions.AllowedTools.contains(name), s"$name must not be in AskSessions.AllowedTools")
    }

  test("ChatHistorySearchTool refuses unauthorized sessions"):
    val ctx = ToolContext(projectRoot = "/tmp", sessionId = Some("delegate-12345678"))
    val res = ChatHistorySearchTool
      .call(JsonObject("query" -> "hello".asJson), ctx)
      .unsafeRunSync()
    assert(res.isLeft)
    assert(res.left.toOption.exists(_.message.contains("CHAT_HISTORY_SEARCH_FORBIDDEN")))

  test("ChatHistorySearchTool searches friend and group scopes via FriendServicePort"):
    val fakeFriendService = new FriendServicePort:
      override def searchUser(q: String): IO[Either[String, Json]] = IO.pure(Right(Json.Null))
      override def sendAsAgent(
        friendUserId: String,
        body: String,
        attachments: List[os.Path],
        senderBot: Option[SenderBotIdentity]
      ): IO[Either[String, String]] =
        IO.pure(Right("ok"))
      override def refreshFriends(): IO[FriendListResponse] = IO.pure(FriendListResponse(Nil, Nil, Nil))
      override def listGroups: IO[Either[String, List[GroupSummary]]] = IO.pure(Right(Nil))
      override def sendGroupAsAgent(
        groupId: String,
        body: String,
        senderBot: Option[SenderBotIdentity]
      ): IO[Either[String, String]] = IO.pure(Right("ok"))
      override def listFriends: IO[Either[String, FriendListResponse]] =
        IO.pure(Right(FriendListResponse(Nil, Nil, Nil)))
      override def searchSocialByScope(
        query: String,
        scope: String,
        targetId: Option[String],
        targetName: Option[String]
      ): IO[Either[String, SocialSearchScanOutcome]] =
        val allHits = List(
          SocialSearchMessageHit(
            conversationId = "conv-1",
            messageId = 1L,
            senderId = "alice",
            kind = "text",
            body = "hello friend alice",
            createdAt = 2000L,
            scope = "friend",
            sourceName = "Alice"
          ),
          SocialSearchMessageHit(
            conversationId = "grp-1",
            messageId = 2L,
            senderId = "bob",
            kind = "text",
            body = "hello group dev",
            createdAt = 3000L,
            scope = "group",
            sourceName = "DevGroup"
          )
        )
        val filtered = allHits.filter(h => scope == "all" || h.scope == scope)
        IO.pure(Right(SocialSearchScanOutcome(filtered, pages = 1, truncated = false, failed = false)))

    val runtimeStub = Proxy
      .newProxyInstance(
        classOf[AgentRuntimePort].getClassLoader,
        Array(classOf[AgentRuntimePort]),
        new InvocationHandler:
          override def invoke(proxy: Any, method: Method, args: Array[AnyRef]): AnyRef =
            if method.getName == "friendService" then Some(fakeFriendService)
            else null
      )
      .asInstanceOf[AgentRuntimePort]

    val ctx = ToolContext(
      projectRoot = "/tmp",
      sessionId = Some("3f2b0c1a-1111-2222-3333-444455556666"),
      sharedResources = Some(runtimeStub)
    )

    val friendRes = ChatHistorySearchTool
      .executeSearch("hello", "friend", None, None, None, None, 10, ctx)
      .unsafeRunSync()
    assert(friendRes.isRight, clue(friendRes))
    val friendJson = io.circe.parser.parse(friendRes.toOption.get).toOption.get
    val friendHits = friendJson.hcursor.downField("results").as[List[Json]].toOption.get
    assertEquals(friendHits.size, 1)
    assertEquals(friendHits.head.hcursor.downField("scope").as[String].toOption, Some("friend"))
    assertEquals(friendHits.head.hcursor.downField("sourceName").as[String].toOption, Some("Alice"))

    val groupRes = ChatHistorySearchTool
      .executeSearch("hello", "group", None, None, None, None, 10, ctx)
      .unsafeRunSync()
    assert(groupRes.isRight, clue(groupRes))
    val groupJson = io.circe.parser.parse(groupRes.toOption.get).toOption.get
    val groupHits = groupJson.hcursor.downField("results").as[List[Json]].toOption.get
    assertEquals(groupHits.size, 1)
    assertEquals(groupHits.head.hcursor.downField("scope").as[String].toOption, Some("group"))
    assertEquals(groupHits.head.hcursor.downField("sourceName").as[String].toOption, Some("DevGroup"))

  test("HandoffToBotTool delivers to explicit Bot and emits receipt sentinel, and handles Canvas Ask M:N"):
    val tmpDir = os.Path(Files.createTempDirectory("bot-phase3-handoff-"))
    try
      val botStore = new BotStore(tmpDir / "bots.json")
      val b1 = botStore
        .create("AlphaBot", intro = "Alpha", projectIds = List("proj-a"))
        .unsafeRunSync()
        .toOption
        .get
      val b2 = botStore
        .create("BetaBot", intro = "Beta", projectIds = List("proj-b"))
        .unsafeRunSync()
        .toOption
        .get

      var deliveredTo: List[HandoffToBotPort.Request] = Nil
      HandoffToBotPort.install { req =>
        deliveredTo = deliveredTo :+ req
        IO.pure(Right(s"delivered to ${req.targetSessionId}"))
      }

      val askCtx = ToolContext(projectRoot = "/tmp", sessionId = Some("ask-12345678"))

      // 1. Explicit targetBotId
      val res1 = HandoffToBotTool
        .executeHandoff(
          targetBotId = Some(b1.id),
          targetBotName = None,
          taskTitle = "Fix build",
          taskDetail = "Check sbt compile",
          contextRefs = List("src/Main.scala".asJson),
          ctx = askCtx,
          botStoreOverride = Some(botStore)
        )
        .unsafeRunSync()
      assert(res1.isRight, clue(res1))
      val out1 = res1.toOption.get
      assert(out1.startsWith(HandoffToBotTool.ReceiptSentinel))
      val json1 = io.circe.parser.parse(out1.stripPrefix(HandoffToBotTool.ReceiptSentinel)).toOption.get
      assertEquals(json1.hcursor.downField("status").as[String].toOption, Some("delivered"))
      assertEquals(
        json1.hcursor.downField("handoffReceipt").downField("botId").as[String].toOption,
        Some(b1.id)
      )
      assertEquals(deliveredTo.size, 1)
      assertEquals(deliveredTo.head.targetSessionId, b1.sessionId)

      // 2. Canvas Ask auto-resolves single project-bound Bot when target omitted
      val resAuto = HandoffToBotTool
        .executeHandoff(
          targetBotId = None,
          targetBotName = None,
          taskTitle = "Auto handoff",
          taskDetail = "Single bound bot",
          contextRefs = Nil,
          ctx = askCtx,
          botStoreOverride = Some(botStore),
          projectBotsOverride = Some(IO.pure(AskSessions.ProjectBotResolution(Some("proj-b"), List(b2))))
        )
        .unsafeRunSync()
      assert(resAuto.isRight, clue(resAuto))
      assertEquals(deliveredTo.size, 2)
      assertEquals(deliveredTo.last.targetBotId, b2.id)

      // 3. Multiple bound Bots -> selection_required with candidates
      val resMulti = HandoffToBotTool
        .executeHandoff(
          targetBotId = None,
          targetBotName = None,
          taskTitle = "Ambiguous handoff",
          taskDetail = "Pick one",
          contextRefs = Nil,
          ctx = askCtx,
          botStoreOverride = Some(botStore),
          projectBotsOverride = Some(IO.pure(AskSessions.ProjectBotResolution(Some("proj-m"), List(b1, b2))))
        )
        .unsafeRunSync()
      assert(resMulti.isRight, clue(resMulti))
      val jsonMulti = io.circe.parser.parse(resMulti.toOption.get).toOption.get
      assertEquals(jsonMulti.hcursor.downField("status").as[String].toOption, Some("selection_required"))
      val candidates = jsonMulti.hcursor.downField("availableBots").as[List[Json]].toOption.get
      assertEquals(candidates.size, 2)
      val handoffId = jsonMulti.hcursor.downField("handoffId").as[String].toOption.getOrElse("")
      assert(handoffId.nonEmpty, clue(jsonMulti))
    finally
      HandoffToBotPort.clear()
      os.remove.all(tmpDir)

  test("HandoffToBotTool.confirmSelection is one-shot idempotent and persists consumed state"):
    val tmpDir = os.temp.dir(prefix = "handoff-oneshot-spec-")
    val botStore = new BotStore(tmpDir / "bots.json")
    val delivered = scala.collection.mutable.ListBuffer.empty[HandoffToBotPort.Request]
    val uiMessagesRef = new java.util.concurrent.atomic.AtomicReference[List[nebflow.shared.UiMessage]](Nil)
    val stubStore = new nebflow.core.SessionStorePort:
      override def getSessionMeta(id: String): IO[Option[nebflow.shared.SessionMeta]] = IO.pure(None)
      override def getActiveId: IO[String] = IO.pure("sess-main")
      override def appendUiMessages(sessionId: String, msgs: List[nebflow.shared.UiMessage]): IO[Unit] =
        IO(uiMessagesRef.updateAndGet(_ ++ msgs)).void
      override def getFolderName(folderId: String): Option[String] = None
      override def flushPendingUiWrites: IO[Unit] = IO.unit
      override def flushPendingMessages: IO[Unit] = IO.unit
      override def getUiMessages(
        sessionId: String,
        offset: Int,
        limit: Int
      ): IO[(List[nebflow.shared.UiMessage], Int)] =
        IO(uiMessagesRef.get()).map(l => (l, l.size))
      override def updateToolUiMessage(
        sessionId: String,
        matcher: nebflow.shared.UiMessage.Tool => Boolean,
        updater: nebflow.shared.UiMessage.Tool => nebflow.shared.UiMessage.Tool
      ): IO[Boolean] =
        IO {
          var changed = false
          uiMessagesRef.updateAndGet { list =>
            val idx = list.lastIndexWhere {
              case t: nebflow.shared.UiMessage.Tool => matcher(t)
              case _ => false
            }
            if idx < 0 then list
            else
              list(idx) match
                case t: nebflow.shared.UiMessage.Tool =>
                  changed = true
                  list.updated(idx, updater(t))
                case _ => list
          }
          changed
        }

    try
      val b1 = botStore.create(name = "AlphaBot", intro = "Alpha").unsafeRunSync().toOption.get
      val b2 = botStore.create(name = "BetaBot", intro = "Beta").unsafeRunSync().toOption.get
      val hid1 = "handoff-test-001"
      val selPayload = Json.obj(
        "status" -> "selection_required".asJson,
        "handoffId" -> hid1.asJson,
        "taskTitle" -> "Test task".asJson,
        "taskDetail" -> "Detail with {{msg:3b24d4b8-000001|转发指令}}".asJson,
        "contextRefs" -> Json.arr().asJson,
        "availableBots" -> Json.arr().asJson
      )
      stubStore
        .appendUiMessages(
          "sess-1",
          List(nebflow.shared.UiMessage.Tool("HandoffToBot", "select", selPayload.spaces2))
        )
        .unsafeRunSync()

      val deliverFn: HandoffToBotPort.Request => IO[Either[ToolError, String]] =
        req => IO { delivered += req; Right("ok") }

      val first = HandoffToBotTool
        .confirmSelection(
          sessionId = "sess-1",
          handoffId = hid1,
          targetBotId = b1.id,
          taskTitle = "Test task",
          taskDetail = "Detail",
          contextRefs = Nil,
          sessionStore = stubStore,
          botStore = botStore,
          deliverOverride = Some(deliverFn)
        )
        .unsafeRunSync()
      assert(first.isInstanceOf[HandoffToBotTool.SelectionOutcome.Delivered], clue(first))
      assertEquals(delivered.size, 1)
      assertEquals(delivered.head.targetBotId, b1.id)

      // Persisted tool message is marked consumed with selectedBotId, plus receipt appended
      val msgsAfter = uiMessagesRef.get()
      assertEquals(msgsAfter.size, 2)
      val updatedTool = msgsAfter.head.asInstanceOf[nebflow.shared.UiMessage.Tool]
      val updatedJson = io.circe.parser.parse(updatedTool.content).toOption.get
      assertEquals(updatedJson.hcursor.downField("consumed").as[Boolean].toOption, Some(true))
      assertEquals(updatedJson.hcursor.downField("selectedBotId").as[String].toOption, Some(b1.id))
      assert(
        msgsAfter(1).asInstanceOf[nebflow.shared.UiMessage.Tool].content.startsWith(HandoffToBotTool.ReceiptSentinel)
      )

      // Second call (duplicate click / replay) is rejected without calling deliver again
      val second = HandoffToBotTool
        .confirmSelection(
          sessionId = "sess-1",
          handoffId = hid1,
          targetBotId = b2.id,
          taskTitle = "Test task",
          taskDetail = "Detail",
          contextRefs = Nil,
          sessionStore = stubStore,
          botStore = botStore,
          deliverOverride = Some(deliverFn)
        )
        .unsafeRunSync()
      assert(second.isInstanceOf[HandoffToBotTool.SelectionOutcome.AlreadyConsumed], clue(second))
      assertEquals(delivered.size, 1)

      // Persisted consumed state (e.g. after server restart with fresh handoffId) also blocks replay
      val hid2 = "handoff-persisted-002"
      val preConsumed = selPayload.deepMerge(
        Json.obj("handoffId" -> hid2.asJson, "consumed" -> true.asJson, "selectedBotId" -> b2.id.asJson)
      )
      stubStore
        .appendUiMessages(
          "sess-1",
          List(nebflow.shared.UiMessage.Tool("HandoffToBot", "select", preConsumed.spaces2))
        )
        .unsafeRunSync()
      val third = HandoffToBotTool
        .confirmSelection(
          sessionId = "sess-1",
          handoffId = hid2,
          targetBotId = b1.id,
          taskTitle = "Test task",
          taskDetail = "Detail",
          contextRefs = Nil,
          sessionStore = stubStore,
          botStore = botStore,
          deliverOverride = Some(deliverFn)
        )
        .unsafeRunSync()
      assert(third.isInstanceOf[HandoffToBotTool.SelectionOutcome.AlreadyConsumed], clue(third))
      assertEquals(delivered.size, 1)
    finally os.remove.all(tmpDir)

  test("Temp session is authorized for HandoffToBotTool and delivers to custom Bot and default Bot"):
    val tmpDir = os.Path(Files.createTempDirectory("temp-handoff-"))
    try
      val botStore = new BotStore(tmpDir / "bots.json")
      val defaultBot = botStore
        .create("Stand", intro = "Master", isDefault = true)
        .unsafeRunSync()
        .toOption
        .get
      val psCube = botStore
        .create("PsCube", intro = "Cube specialist", projectIds = List("PsCubeProj"))
        .unsafeRunSync()
        .toOption
        .get

      val delivered = scala.collection.mutable.ListBuffer.empty[HandoffToBotPort.Request]
      HandoffToBotPort.install { req =>
        IO {
          delivered += req
          Right(s"delivered to ${req.targetSessionId}")
        }
      }

      // Temp session: non-NebulaRoot, normal sessionId (not delegate-/node- background prefix)
      val tempCtx = ToolContext(
        projectRoot = "/tmp",
        sessionId = Some("temp-sess-999"),
        agentDef = None
      )
      assert(!tempCtx.isNebulaRoot, "temp session must not be treated as Nebula root")

      val callCheck = HandoffToBotTool
        .call(
          JsonObject(
            "targetBotId" -> "missing-bot".asJson,
            "taskTitle" -> "Auth check".asJson,
            "taskDetail" -> "Verify temp session passes isAuthorizedSession".asJson
          ),
          tempCtx
        )
        .unsafeRunSync()
      assert(
        callCheck.left.exists(_.message.contains("TARGET_BOT_NOT_FOUND")),
        s"temp session must pass HANDOFF_TO_BOT_FORBIDDEN gate: $callCheck"
      )

      val resCustom = HandoffToBotTool
        .executeHandoff(
          targetBotId = Some(psCube.id),
          targetBotName = None,
          taskTitle = "Fix PsCubeProj build",
          taskDetail = "Check build error in PsCubeProj",
          contextRefs = Nil,
          ctx = tempCtx,
          botStoreOverride = Some(botStore)
        )
        .unsafeRunSync()
      assert(resCustom.isRight, clue(resCustom))
      assert(resCustom.toOption.get.startsWith(HandoffToBotTool.ReceiptSentinel))

      val resDefault = HandoffToBotTool
        .executeHandoff(
          targetBotId = None,
          targetBotName = Some("Stand"),
          taskTitle = "General task",
          taskDetail = "Handle in default Bot",
          contextRefs = Nil,
          ctx = tempCtx,
          botStoreOverride = Some(botStore)
        )
        .unsafeRunSync()
      assert(resDefault.isRight, clue(resDefault))
      assertEquals(delivered.map(_.targetSessionId).toList, List(psCube.sessionId, defaultBot.sessionId))
    finally os.remove.all(tmpDir)

  test("HandoffToBot description documents delivered semantics, reply obligation, and Mail nudge"):
    val desc = HandoffToBotTool.description
    assert(desc.contains("delivered"), desc)
    assert(desc.contains("回执义务"), desc)
    assert(desc.contains("Mail(address=botSessionId)"), desc)

  test(
    "BOT-HANDOFF-BIDIRECTIONAL-01: HandoffToBot envelope carries replyTo and reply line while preserving legacy format"
  ):
    val tmpDir = os.temp.dir(prefix = "bot-handoff-bidir-")
    try
      val botStore = new BotStore(tmpDir / "bots.json")
      val spider = botStore
        .create("Spider", intro = "Web research bot")
        .unsafeRunSync()
        .toOption
        .get

      val captured = scala.collection.mutable.ListBuffer.empty[HandoffToBotPort.Request]
      HandoffToBotPort.install { req =>
        captured += req
        IO.pure(Right("ok"))
      }

      val sourceSid = "fdd5764c-07db-4d15-8b9d-358322f72321"
      val ctx = ToolContext(
        projectRoot = "/tmp",
        sessionId = Some(sourceSid),
        agentDef = Some(nebflow.actor.AgentDef(name = "Nebula", description = "", tools = Nil))
      )

      val res = HandoffToBotTool
        .executeHandoff(
          targetBotId = Some(spider.id),
          targetBotName = None,
          taskTitle = "调研双向交接",
          taskDetail = "核查回执地址与投递链路",
          contextRefs = List("docs/spec.md".asJson),
          ctx = ctx,
          botStoreOverride = Some(botStore)
        )
        .unsafeRunSync()

      assert(res.isRight, clue(res))
      val raw = res.toOption.get
      assert(raw.startsWith(HandoffToBotTool.ReceiptSentinel))
      val receiptJson = io.circe.parser.parse(raw.stripPrefix(HandoffToBotTool.ReceiptSentinel)).toOption.get
      val receiptCursor = receiptJson.hcursor.downField("handoffReceipt")
      assertEquals(receiptCursor.downField("replyTo").as[String].toOption, Some(sourceSid))
      assertEquals(receiptCursor.downField("botId").as[String].toOption, Some(spider.id))
      assertEquals(receiptCursor.downField("botSessionId").as[String].toOption, Some(spider.sessionId))
      assertEquals(receiptCursor.downField("taskTitle").as[String].toOption, Some("调研双向交接"))

      assertEquals(captured.size, 1)
      val req = captured.head
      assertEquals(req.replyTo, sourceSid)
      val (rendered, metadata) = HandoffToBotTool.renderHandoffEnvelope(req)
      assert(rendered.startsWith(s"来自会话转交（$sourceSid）"), rendered)
      assert(rendered.contains("【任务】调研双向交接"), rendered)
      assert(rendered.contains("· 详情：核查回执地址与投递链路"), rendered)
      assert(rendered.contains(s"""回报地址：Mail(address="$sourceSid")"""), rendered)
      assertEquals(metadata("replyTo").flatMap(_.asString), Some(sourceSid))
      assertEquals(metadata("sourceSessionId").flatMap(_.asString), Some(sourceSid))
    finally
      HandoffToBotPort.clear()
      os.remove.all(tmpDir)
end BotPhase3ToolsSpec
