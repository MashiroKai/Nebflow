package nebflow.core.tools

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import io.circe.syntax.*
import io.circe.{Json, JsonObject}
import nebflow.core.*
import nebflow.core.ask.AskSessions
import nebflow.shared.*

import java.lang.reflect.{InvocationHandler, Method, Proxy}
import java.nio.file.Files

final class BotPhase3ToolsSpec extends munit.FunSuite:

  private val PascalCasePattern = "^[A-Z][A-Za-z0-9]*$".r

  test("Phase 3 tool naming: ChatHistorySearch and HandoffToBot are strict Scala PascalCase and registered"):
    Set("ChatHistorySearch", "HandoffToBot", "Card").foreach { name =>
      assert(PascalCasePattern.matches(name), s"tool name '$name' must be PascalCase")
      assert(ToolRegistry.TOOL_MAP.contains(name), s"tool '$name' must be registered")
    }

  test(
    "Temp and Canvas Ask allowlists carry kernel base + ChatHistorySearch + HandoffToBot with Pop on Temp and Card on Ask"
  ):
    val expectedBase = Set("Read", "Glob", "Grep", "Write", "Edit", "Bash")
    val expectedShared = expectedBase ++ Set("WebSearch", "WebFetch", "ChatHistorySearch", "HandoffToBot")
    assertEquals(AskSessions.TempSessionAllowedTools, expectedShared ++ Set("AskUserQuestion", "Pop"))
    assert(!AskSessions.TempSessionAllowedTools.contains("Card"), "Card must not be in TempSessionAllowedTools")
    assert((expectedShared + "Card").subsetOf(AskSessions.AllowedTools))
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
        attachments: List[os.Path]
      ): IO[Either[String, String]] =
        IO.pure(Right("ok"))
      override def refreshFriends(): IO[FriendListResponse] = IO.pure(FriendListResponse(Nil, Nil, Nil))
      override def listGroups: IO[Either[String, List[GroupSummary]]] = IO.pure(Right(Nil))
      override def sendGroupAsAgent(groupId: String, body: String): IO[Either[String, String]] = IO.pure(Right("ok"))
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
    finally
      HandoffToBotPort.clear()
      os.remove.all(tmpDir)
end BotPhase3ToolsSpec
