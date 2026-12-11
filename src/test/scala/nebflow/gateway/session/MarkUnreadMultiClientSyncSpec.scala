package nebflow.gateway.session

import cats.effect.{IO, Ref}
import io.circe.Json
import io.circe.parser.decode
import io.circe.syntax.*
import munit.CatsEffectSuite
import nebflow.agent.SharedResources
import nebflow.core.SessionStore
import nebflow.gateway.{RestApiRoutes, WsHub}
import nebflow.llm.ModelCandidate
import nebflow.neblink.social.ConvManualUnreadStore
import nebflow.shared.{NebflowServiceConfig, PathUtil, ServiceLlmConfig}
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.headers.Authorization

class MarkUnreadMultiClientSyncSpec extends CatsEffectSuite:
  private val previous = PathUtil.dataRoot
  private var root: os.Path = os.pwd
  private var sessionStore: SessionStore = null
  private var currentResources: SharedResources = null
  private var wsHub: WsHub = null
  private val token = "mark-unread-sync-test-token"

  override def beforeEach(context: BeforeEach): Unit =
    root = os.temp.dir(prefix = "mark-unread-sync-")
    val dataDir = root / "data"
    PathUtil.setDataRoot(dataDir)
    sessionStore = new SessionStore(dataDir / "sessions", dataDir / "tasks")
    sessionStore.load.unsafeRunSync()
    wsHub = new WsHub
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
        wsHub = wsHub
      ).routes
    )
    .orNotFound

  private def authed(req: Request[IO]): Request[IO] =
    req.putHeaders(Authorization(Credentials.Token(AuthScheme.Bearer, token)))

  test("SessionStore.setSessionUnread persists hasUnread across restart reload") {
    val sessionsDir = PathUtil.dataRoot / "sessions"
    val tasksDir = PathUtil.dataRoot / "tasks"
    for
      meta <- sessionStore.createSession("Bot Alpha", sessionKind = Some("bot"))
      missing <- sessionStore.setSessionUnread("non-existent", unread = true)
      marked <- sessionStore.setSessionUnread(meta.id, unread = true)
      reloaded1 <- IO {
        val s2 = SessionStore(sessionsDir, tasksDir)
        s2.load.unsafeRunSync()
        s2
      }.flatMap(_.getSessionMeta(meta.id))
      cleared <- sessionStore.setSessionUnread(meta.id, unread = false)
      reloaded2 <- IO {
        val s3 = SessionStore(sessionsDir, tasksDir)
        s3.load.unsafeRunSync()
        s3
      }.flatMap(_.getSessionMeta(meta.id))
    yield
      assertEquals(missing, None)
      assertEquals(marked.map(_.hasUnread), Some(true))
      assertEquals(reloaded1.map(_.hasUnread), Some(true))
      assertEquals(cleared.map(_.hasUnread), Some(false))
      assertEquals(reloaded2.map(_.hasUnread), Some(false))
  }

  test("POST /api/sessions/:id/unread and /read persist hasUnread and broadcast sessionUnreadChanged") {
    val framesRef = Ref.unsafe[IO, List[Json]](Nil)
    val app = routes
    for
      _ <- wsHub.register((txt, _) =>
        IO(decode[Json](txt).toOption).flatMap {
          case Some(j) => framesRef.update(_ :+ j)
          case None => IO.unit
        }
      )
      meta <- sessionStore.createSession("Bot Sync", sessionKind = Some("bot"))
      respUnread <- app.run(authed(Request[IO](Method.POST, Uri.unsafeFromString(s"/api/sessions/${meta.id}/unread"))))
      bodyUnread <- respUnread.as[Json]
      afterUnread <- sessionStore.getSessionMeta(meta.id)
      respRead <- app.run(authed(Request[IO](Method.POST, Uri.unsafeFromString(s"/api/sessions/${meta.id}/read"))))
      bodyRead <- respRead.as[Json]
      afterRead <- sessionStore.getSessionMeta(meta.id)
      frames <- framesRef.get
    yield
      assertEquals(respUnread.status, Status.Ok)
      assertEquals(bodyUnread.hcursor.downField("hasUnread").as[Boolean], Right(true))
      assertEquals(afterUnread.map(_.hasUnread), Some(true))
      assertEquals(respRead.status, Status.Ok)
      assertEquals(bodyRead.hcursor.downField("hasUnread").as[Boolean], Right(false))
      assertEquals(afterRead.map(_.hasUnread), Some(false))
      val unreadFrames = frames.filter(_.hcursor.downField("type").as[String] == Right("sessionUnreadChanged"))
      assertEquals(unreadFrames.size, 2)
      assertEquals(unreadFrames(0).hcursor.downField("sessionId").as[String], Right(meta.id))
      assertEquals(unreadFrames(0).hcursor.downField("hasUnread").as[Boolean], Right(true))
      assertEquals(unreadFrames(1).hcursor.downField("sessionId").as[String], Right(meta.id))
      assertEquals(unreadFrames(1).hcursor.downField("hasUnread").as[Boolean], Right(false))
  }

  test("ConvManualUnreadStore & /api/conversations/manual-unread persist and broadcast conversationUnreadChanged") {
    val framesRef = Ref.unsafe[IO, List[Json]](Nil)
    val app = routes
    for
      _ <- wsHub.register((txt, _) =>
        IO(decode[Json](txt).toOption).flatMap {
          case Some(j) => framesRef.update(_ :+ j)
          case None => IO.unit
        }
      )
      initialResp <- app.run(authed(Request[IO](Method.GET, Uri.unsafeFromString("/api/conversations/manual-unread"))))
      initialBody <- initialResp.as[Json]
      putUnreadResp <- app.run(
        authed(Request[IO](Method.PUT, Uri.unsafeFromString("/api/conversations/manual-unread")))
          .withEntity(Json.obj("conversationId" -> "c-friend-1".asJson, "unread" -> true.asJson))
      )
      putGroupResp <- app.run(
        authed(Request[IO](Method.PUT, Uri.unsafeFromString("/api/conversations/manual-unread")))
          .withEntity(Json.obj("conversationId" -> "c-group-1".asJson, "unread" -> true.asJson))
      )
      listAfterMark <- app.run(
        authed(Request[IO](Method.GET, Uri.unsafeFromString("/api/conversations/manual-unread")))
      )
      listBody <- listAfterMark.as[Json]
      storedIds <- ConvManualUnreadStore.loadIds
      putClearResp <- app.run(
        authed(Request[IO](Method.PUT, Uri.unsafeFromString("/api/conversations/manual-unread")))
          .withEntity(Json.obj("conversationId" -> "c-friend-1".asJson, "unread" -> false.asJson))
      )
      storedAfterClear <- ConvManualUnreadStore.loadIds
      frames <- framesRef.get
    yield
      assertEquals(initialResp.status, Status.Ok)
      assertEquals(initialBody.hcursor.downField("conversationIds").as[List[String]], Right(Nil))
      assertEquals(putUnreadResp.status, Status.Ok)
      assertEquals(putGroupResp.status, Status.Ok)
      assertEquals(
        listBody.hcursor.downField("conversationIds").as[List[String]],
        Right(List("c-friend-1", "c-group-1"))
      )
      assertEquals(storedIds, Set("c-friend-1", "c-group-1"))
      assertEquals(putClearResp.status, Status.Ok)
      assertEquals(storedAfterClear, Set("c-group-1"))
      val convFrames = frames.filter(_.hcursor.downField("type").as[String] == Right("conversationUnreadChanged"))
      assertEquals(convFrames.size, 3)
      assertEquals(convFrames(0).hcursor.downField("conversationId").as[String], Right("c-friend-1"))
      assertEquals(convFrames(0).hcursor.downField("manualUnread").as[Boolean], Right(true))
      assertEquals(convFrames(1).hcursor.downField("conversationId").as[String], Right("c-group-1"))
      assertEquals(convFrames(1).hcursor.downField("manualUnread").as[Boolean], Right(true))
      assertEquals(convFrames(2).hcursor.downField("conversationId").as[String], Right("c-friend-1"))
      assertEquals(convFrames(2).hcursor.downField("manualUnread").as[Boolean], Right(false))
  }
