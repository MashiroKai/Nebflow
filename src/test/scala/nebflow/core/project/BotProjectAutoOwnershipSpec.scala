package nebflow.core.project

import cats.effect.unsafe.implicits.global
import cats.effect.{Deferred, IO, Ref}
import io.circe.Json
import munit.CatsEffectSuite
import nebflow.actor.{
  ActorRef,
  ActorSystem,
  AgentCommand,
  Behavior,
  Behaviors,
  InteractionAnswered,
  InteractionHubCommand,
  InteractionKind,
  InteractionReply,
  InteractionRequest
}
import nebflow.agent.{InteractionHub, SharedResources}
import nebflow.core.{BotStore, SessionStore}
import nebflow.core.tools.{ProjectTool, ToolContext}
import nebflow.llm.ModelCandidate
import nebflow.shared.{PathUtil, ThinkingConfig}

import scala.concurrent.duration.*

class BotProjectAutoOwnershipSpec extends CatsEffectSuite:

  override def munitIOTimeout: FiniteDuration = 60.seconds

  private val tempRoot: os.Path = os.pwd / "target" / "test-bot-project-auto-ownership"
  private val originalRoot = PathUtil.dataRoot

  override def beforeAll(): Unit =
    PathUtil.setDataRoot(tempRoot)
    os.remove.all(tempRoot)
    os.makeDir.all(tempRoot)

  override def afterAll(): Unit =
    PathUtil.setDataRoot(originalRoot)

  override def beforeEach(context: munit.BeforeEach): Unit =
    PathUtil.setDataRoot(tempRoot)
    ProjectRuntimeRegistry.clear

  override def afterEach(context: munit.AfterEach): Unit =
    ProjectRuntimeRegistry.clear

  private def testResources(projectRoot: os.Path, sessionStore: SessionStore = null): SharedResources =
    new SharedResources(
      llm = null,
      dispatcher = null,
      sessionStore = sessionStore,
      projectRoot = projectRoot,
      thinkingConfigRef = Ref.unsafe[IO, ThinkingConfig](ThinkingConfig()),
      rateLimiter = null,
      fileChangeTracker = null,
      contextWindow = 100_000,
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

  test("BotStore.bindProject is idempotent and deduplicates projectIds") {
    val store = BotStore(tempRoot / "bots-unit")
    for
      created <- store.create("AlphaBot", projectIds = List("existing-proj"))
      bot = created.toOption.get
      b1 <- store.bindProject(bot.id, "proj-a")
      b2 <- store.bindProject(bot.id, "proj-a")
      b3 <- store.bindProjects(List(bot.id, bot.id, "missing-bot"), "proj-b")
      reloaded <- store.get(bot.id)
    yield
      assertEquals(b1.toOption.get.projectIds, List("existing-proj", "proj-a"))
      assertEquals(b2.toOption.get.projectIds, List("existing-proj", "proj-a"))
      assertEquals(b3.map(_.id), List(bot.id))
      assertEquals(reloaded.get.projectIds, List("existing-proj", "proj-a", "proj-b"))
  }

  test("ProjectTool direct create from Bot session auto-binds project to creator Bot and emits WS frames") {
    val ws = tempRoot / "ws-direct-bot-proj"
    os.makeDir.all(ws)
    val system = ActorSystem(s"bot-proj-direct-${scala.util.Random.nextInt(100000)}")
    val res = testResources(ws)
    for
      botRes <- BotStore.default.create("BuilderBot")
      bot = botRes.toOption.get
      framesRef <- Ref.of[IO, List[Json]](Nil)
      input = Json
        .obj(
          "name" -> Json.fromString("direct-bot-proj"),
          "workspace" -> Json.fromString(ws.toString),
          "description" -> Json.fromString("Created directly by bot")
        )
        .asObject
        .get
      ctx = ToolContext(
        projectRoot = ws.toString,
        sessionId = Some(bot.sessionId),
        rootSessionId = Some(bot.sessionId),
        sharedResources = Some(res),
        actorSystem = Some(system),
        wsSend = Some(j => framesRef.update(_ :+ j)),
        botId = Some(bot.id)
      )
      result <- ProjectTool.call(input, ctx)
      reloadedBot <- BotStore.default.get(bot.id)
      frames <- framesRef.get
      _ <- ProjectRuntimeRegistry.unregister("direct-bot-proj")
      _ <- system.stopAll.handleErrorWith(_ => IO.unit)
    yield
      assert(result.isRight, result.toString)
      assert(reloadedBot.exists(_.projectIds.contains("direct-bot-proj")), s"Expected project bound to bot: $reloadedBot")
      val createdFrame = frames.find(_.hcursor.downField("type").as[String].toOption.contains("projectCreated"))
      assert(createdFrame.isDefined, s"Expected projectCreated frame in $frames")
      val rowBotIds = createdFrame.get.hcursor.downField("row").downField("botIds").as[List[String]].getOrElse(Nil)
      assertEquals(rowBotIds, List(bot.id))
      val botUpdatedFrame = frames.find(_.hcursor.downField("type").as[String].toOption.contains("botUpdated"))
      assert(botUpdatedFrame.isDefined, s"Expected botUpdated frame in $frames")
      assertEquals(botUpdatedFrame.get.hcursor.downField("botId").as[String].toOption, Some(bot.id))
  }

  test("ProjectTool interactive pathPanel create from Bot session auto-binds project to creator Bot") {
    val ws = tempRoot / "ws-panel-bot-proj"
    os.makeDir.all(ws)
    val system = ActorSystem(s"bot-proj-panel-${scala.util.Random.nextInt(100000)}")
    val res = testResources(ws)
    val requestSeen = Deferred.unsafe[IO, String]

    for
      botRes <- BotStore.default.create("PickerBot")
      bot = botRes.toOption.get
      hubRef <- system.spawn(InteractionHub(), "interaction-hub")
      _ <- hubRef ! InteractionHubCommand.RegisterRoot(bot.sessionId, (_: Json) => IO.unit)
      stubAgent <- system.spawn(
        {
          lazy val behavior: Behavior[AgentCommand] = Behaviors.receiveMessage[AgentCommand] {
            case AgentCommand.AskUser(reqId, items, replyToOpt, _, _) =>
              requestSeen.complete(reqId).void *>
                (hubRef ! InteractionHubCommand.Request(
                  InteractionRequest(
                    requestId = reqId,
                    kind = InteractionKind.AskUser,
                    payload = Json.obj("question" -> Json.fromString(items.headOption.map(_.question).getOrElse(""))),
                    reply = InteractionReply.AskUserReply(replyToOpt),
                    rootSessionId = bot.sessionId,
                    sourceAgent = bot.name,
                    sourceSession = bot.sessionId
                  )
                )).as(behavior)
            case _ => IO.pure(behavior)
          }
          behavior
        },
        s"bot-agent-${bot.id}"
      )
      ctx = ToolContext(
        projectRoot = ws.toString,
        sessionId = Some(bot.sessionId),
        rootSessionId = Some(bot.sessionId),
        sharedResources = Some(res),
        actorSystem = Some(system),
        agentActorRef = Some(stubAgent),
        botId = Some(bot.id)
      )
      input = Json.obj("name" -> Json.fromString("panel-bot-proj")).asObject.get
      fiber <- ProjectTool.call(input, ctx).start
      reqId <- requestSeen.get
      _ <- hubRef ! InteractionHubCommand.Answered(
        InteractionAnswered(
          requestId = reqId,
          rootSessionId = bot.sessionId,
          payload = Json.obj("answers" -> Json.arr(Json.fromString(ws.toString)))
        )
      )
      outcome <- fiber.joinWithNever
      reloadedBot <- BotStore.default.get(bot.id)
      _ <- ProjectRuntimeRegistry.unregister("panel-bot-proj")
      _ <- system.stopAll.handleErrorWith(_ => IO.unit)
    yield
      assert(outcome.isRight, outcome.toString)
      assert(reloadedBot.exists(_.projectIds.contains("panel-bot-proj")), s"Expected panel project bound to bot: $reloadedBot")
  }

  test("ProjectCreateService merges and deduplicates creator session Bot with explicit botIds") {
    val ws = tempRoot / "ws-merge-bot-proj"
    os.makeDir.all(ws)
    val sessionStore = SessionStore(tempRoot / "sessions-merge", tempRoot / "tasks-merge")
    val system = ActorSystem(s"bot-proj-merge-${scala.util.Random.nextInt(100000)}")
    val res = testResources(ws, sessionStore = sessionStore)
    for
      b1Res <- BotStore.default.create("CreatorBot")
      b2Res <- BotStore.default.create("PartnerBot")
      b1 = b1Res.toOption.get
      b2 = b2Res.toOption.get
      _ <- sessionStore.promoteToBotSession(b1.sessionId, b1.id, Some(b1.name))
      outcome <- ProjectCreateService.create(
        nameOpt = Some("merged-bot-proj"),
        workspace = ws.toString,
        description = Some("merged"),
        identity = ProjectCreateService.CreateIdentity(
          actorSystem = Some(system),
          sharedResources = Some(res),
          rootSessionId = Some(b1.sessionId),
          sessionId = Some(b1.sessionId),
          wsSend = None,
          botIds = List(b1.id, b2.id, b2.id)
        )
      )
      reloaded1 <- BotStore.default.get(b1.id)
      reloaded2 <- BotStore.default.get(b2.id)
      _ <- ProjectRuntimeRegistry.unregister("merged-bot-proj")
      _ <- system.stopAll.handleErrorWith(_ => IO.unit)
    yield
      assert(outcome.isRight, outcome.toString)
      assertEquals(reloaded1.get.projectIds.count(_ == "merged-bot-proj"), 1)
      assertEquals(reloaded2.get.projectIds.count(_ == "merged-bot-proj"), 1)
  }
