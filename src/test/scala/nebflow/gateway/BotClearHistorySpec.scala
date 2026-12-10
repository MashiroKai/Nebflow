package nebflow.gateway

import cats.effect.{IO, Ref}
import io.circe.Json
import munit.CatsEffectSuite
import nebflow.agent.SharedResources
import nebflow.core.{BotAvatar, BotStore, SessionStore}
import nebflow.llm.ModelCandidate
import nebflow.shared.{MemoryStore, Message, MessageRole, NebflowServiceConfig, PathUtil, ServiceLlmConfig, UiMessage}
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.headers.Authorization

class BotClearHistorySpec extends CatsEffectSuite:
  private val previous = PathUtil.dataRoot
  private var root: os.Path = os.pwd
  private var sessionStore: SessionStore = null
  private var currentResources: SharedResources = null
  private val token = "bot-clear-history-test-token"

  override def beforeEach(context: BeforeEach): Unit =
    root = os.temp.dir(prefix = "bot-clear-history-")
    val dataDir = root / "data"
    PathUtil.setDataRoot(dataDir)
    sessionStore = new SessionStore(dataDir / "sessions", dataDir / "tasks")
    sessionStore.load.unsafeRunSync()
    currentResources = SharedResources(
      llm = null,
      dispatcher = null,
      sessionStore = sessionStore,
      projectRoot = root,
      thinkingConfigRef = null,
      rateLimiter = null,
      fileChangeTracker = null,
      contextWindow = 100000,
      agentLibrary = null,
      taskStore = null,
      historyArchiver = null,
      fileLockManager = null,
      sessionModelOverrides = Ref.unsafe[IO, Map[String, ModelCandidate]](Map.empty),
      providerRegistry = null,
      healthMonitor = null,
      actorSystem = null,
      voiceMutedRef = Ref.unsafe[IO, Boolean](false)
    )

  override def afterEach(context: AfterEach): Unit =
    PathUtil.setDataRoot(previous)
    os.remove.all(root)

  private def routes = org.http4s.server
    .Router(
      "/api" -> new RestApiRoutes(
        tokenRef = Ref.unsafe[IO, String](token),
        configRef =
          Ref.unsafe[IO, NebflowServiceConfig](NebflowServiceConfig(llm = ServiceLlmConfig(providers = Map.empty))),
        sharedResources = currentResources,
        sessionStore = sessionStore,
        wsRoutes = null,
        wsHub = new WsHub
      ).routes
    )
    .orNotFound

  private def authed(req: Request[IO]): Request[IO] =
    req.putHeaders(Authorization(Credentials.Token(AuthScheme.Bearer, token)))

  test("POST /api/bots/:id/clear-history clears messages & active context while preserving Bot config and Soul.md") {
    val botStore = BotStore.default
    val bot = botStore
      .create(
        name = "HelperBot",
        avatar = BotAvatar(color = "#3b82f6", pattern = List("spark")),
        intro = "Resident helper",
        projectIds = List("proj-1")
      )
      .unsafeRunSync()
      .toOption
      .get

    MemoryStore.saveBotSoulMemory(bot.id, "Keep this Soul intact.").unsafeRunSync()
    sessionStore.getOrCreateSession(bot.sessionId, bot.name, sessionKind = Some("bot")).unsafeRunSync()
    sessionStore.promoteToBotSession(bot.sessionId, bot.id, Some(bot.name)).unsafeRunSync()
    sessionStore.switchSession(bot.sessionId).unsafeRunSync()

    // Seed LLM messages + UI messages + unread flag
    sessionStore
      .setActiveMessages(
        List(Message(MessageRole.User, Left("hello bot")), Message(MessageRole.Assistant, Left("hi human")))
      )
      .unsafeRunSync()
    sessionStore
      .appendUiMessages(
        bot.sessionId,
        List(
          UiMessage.User(text = "hello bot", timestamp = 1000L),
          UiMessage.User(text = "hi human", timestamp = 2000L)
        )
      )
      .unsafeRunSync()
    sessionStore.markUnread(bot.sessionId).unsafeRunSync()

    val resp = routes
      .run(authed(Request[IO](Method.POST, Uri.unsafeFromString(s"/api/bots/${bot.id}/clear-history"))))
      .unsafeRunSync()
    assertEquals(resp.status, Status.Ok)
    val body = resp.as[Json].unsafeRunSync()
    assertEquals(body.hcursor.get[Boolean]("ok").toOption, Some(true))
    assertEquals(body.hcursor.get[String]("botId").toOption, Some(bot.id))
    assertEquals(body.hcursor.get[String]("sessionId").toOption, Some(bot.sessionId))

    // UI history and activeMessagesRef are cleared, and on-disk session file is removed
    val (uiMsgs, uiTotal) = sessionStore.getUiMessages(bot.sessionId, 0, 50).unsafeRunSync()
    assertEquals(uiTotal, 0)
    assertEquals(uiMsgs, Nil)
    val activeMsgs = sessionStore.getActiveMessages.unsafeRunSync()
    assertEquals(activeMsgs, Nil)
    assert(!os.exists(PathUtil.dataRoot / "sessions" / s"${bot.sessionId}.json"))

    // Bot config, Soul.md, projectIds, and SessionMeta remain intact
    val botAfter = botStore.get(bot.id).unsafeRunSync()
    assert(botAfter.isDefined)
    assertEquals(botAfter.get.name, "HelperBot")
    assertEquals(botAfter.get.projectIds, List("proj-1"))
    assertEquals(MemoryStore.loadBotSoulMemory(bot.id).getOrElse(""), "Keep this Soul intact.")

    val metaAfter = sessionStore.getSessionMeta(bot.sessionId).unsafeRunSync()
    assert(metaAfter.isDefined)
    assertEquals(metaAfter.get.sessionKind, Some("bot"))
    assertEquals(metaAfter.get.botId, Some(bot.id))
    assertEquals(metaAfter.get.hasUnread, false)
  }

  test("POST /api/bots/:id/clear-history returns 404 for unknown bot") {
    val resp = routes
      .run(authed(Request[IO](Method.POST, Uri.unsafeFromString("/api/bots/no-such-bot/clear-history"))))
      .unsafeRunSync()
    assertEquals(resp.status, Status.NotFound)
  }

  test("DELETE /api/sessions/:sid/messages clears messages without deleting session") {
    val meta = sessionStore.createSession("TempChat", sessionKind = Some("temp")).unsafeRunSync()
    sessionStore.saveMessagesForSession(meta.id, List(Message(MessageRole.User, Left("ping")))).unsafeRunSync()
    sessionStore.appendUiMessages(meta.id, List(UiMessage.User(text = "ping", timestamp = 1000L))).unsafeRunSync()

    val resp = routes
      .run(authed(Request[IO](Method.DELETE, Uri.unsafeFromString(s"/api/sessions/${meta.id}/messages"))))
      .unsafeRunSync()
    assertEquals(resp.status, Status.Ok)

    assertEquals(sessionStore.getUiMessages(meta.id, 0, 50).unsafeRunSync()._2, 0)
    assert(!os.exists(PathUtil.dataRoot / "sessions" / s"${meta.id}.json"))
    assert(sessionStore.getSessionMeta(meta.id).unsafeRunSync().isDefined)

    val notFound = routes
      .run(authed(Request[IO](Method.DELETE, Uri.unsafeFromString("/api/sessions/missing-sid/messages"))))
      .unsafeRunSync()
    assertEquals(notFound.status, Status.NotFound)
  }
