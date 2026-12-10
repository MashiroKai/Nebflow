package nebflow.gateway

import cats.effect.{IO, Ref}
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import munit.CatsEffectSuite
import nebflow.agent.{BotIdentityResolver, SharedResources}
import nebflow.core.{BotRecord, BotStore, SessionStore}
import nebflow.core.plugin.{PluginMcpManager, PluginRegistry, SessionPluginMounts}
import nebflow.llm.ModelCandidate
import nebflow.shared.{NebflowServiceConfig, PathUtil, ServiceLlmConfig}
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.headers.Authorization

class BotPluginTypeSpec extends CatsEffectSuite:
  private val previous = PathUtil.dataRoot
  private var root: os.Path = os.pwd
  private var dataDir: os.Path = os.pwd
  private var sessionStore: SessionStore = null
  private var currentResources: SharedResources = null
  private val token = "bot-plugin-type-test-token"

  override def beforeEach(context: BeforeEach): Unit =
    root = os.temp.dir(prefix = "bot-plugin-type-")
    dataDir = root / "data"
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

  private def routes =
    val api = new RestApiRoutes(
      tokenRef = Ref.unsafe[IO, String](token),
      configRef =
        Ref.unsafe[IO, NebflowServiceConfig](NebflowServiceConfig(llm = ServiceLlmConfig(providers = Map.empty))),
      sharedResources = currentResources,
      sessionStore = sessionStore,
      wsRoutes = null,
      wsHub = new WsHub
    )
    org.http4s.server
      .Router("/api" -> (PresenceRoutes.routes(null, api.restApiCtx) <+> api.routes))
      .orNotFound

  private def authed(req: Request[IO]): Request[IO] =
    req.putHeaders(Authorization(Credentials.Token(AuthScheme.Bearer, token)))

  private def writePlugin(
    name: String,
    pluginType: Option[String],
    withSkill: Boolean = true,
    botExt: Option[Json] = None
  ): os.Path =
    val dir = dataDir / "plugins" / name
    os.makeDir.all(dir)
    val base = scala.collection.mutable.ListBuffer[(String, Json)](
      "$schema" -> PluginRegistry.CanonicalSchema.asJson,
      "name" -> name.asJson,
      "version" -> "1.0.0".asJson,
      "description" -> s"Test plugin $name".asJson,
      "useWhen" -> s"When testing $name".asJson
    )
    pluginType.foreach(t => base += ("type" -> t.asJson))
    botExt.foreach(ext => base += ("extensions" -> Json.obj("org.nebflow/bot" -> ext)))
    os.write.over(dir / "plugin.json", Json.fromFields(base).spaces2)
    if withSkill then
      val skillDir = dir / "skills" / "main"
      os.makeDir.all(skillDir)
      os.write.over(
        skillDir / "SKILL.md",
        s"""---
           |name: main
           |description: Main skill for $name
           |---
           |# $name
           |Use this skill carefully.
           |""".stripMargin
      )
    dir

  test("PluginRegistry parses bot-type plugin and keeps legacy plugins as project type") {
    writePlugin("legacy-proj-plugin", pluginType = None, withSkill = true)
    writePlugin(
      "bot-persona-plugin",
      pluginType = Some("bot"),
      withSkill = false,
      botExt = Some(
        Json.obj(
          "prompt" -> "Always respond with structured checklists.".asJson,
          "capabilities" -> List("checklist", "triage").asJson
        )
      )
    )

    val (plugins, rejected) = PluginRegistry.listWithRejected().unsafeRunSync()
    assertEquals(rejected, Nil)
    val byName = plugins.map(p => p.name -> p).toMap

    val legacy = byName("legacy-proj-plugin")
    assertEquals(legacy.pluginType, PluginRegistry.PluginType.Project)
    assertEquals(PluginRegistry.approvalManifest(legacy).hcursor.downField("type").as[String], Right("project"))

    val botPlug = byName("bot-persona-plugin")
    assertEquals(botPlug.pluginType, PluginRegistry.PluginType.Bot)
    assertEquals(botPlug.botPrompt, Some("Always respond with structured checklists."))
    assertEquals(botPlug.botCapabilities, List("checklist", "triage"))
    val botJson = PluginRegistry.approvalManifest(botPlug)
    assertEquals(botJson.hcursor.downField("type").as[String], Right("bot"))
    assertEquals(
      botJson.hcursor.downField("bot").downField("capabilities").as[List[String]],
      Right(List("checklist", "triage"))
    )
  }

  test("GET /api/plugins supports ?type=bot, ?kind=bot, and ?type=project filtering") {
    writePlugin("proj-helper", pluginType = None, withSkill = true)
    writePlugin(
      "bot-helper",
      pluginType = Some("bot"),
      withSkill = true,
      botExt = Some(Json.obj("prompt" -> "Bot helper prompt".asJson))
    )

    val allResp = routes.run(authed(Request[IO](Method.GET, Uri.unsafeFromString("/api/plugins")))).unsafeRunSync()
    assertEquals(allResp.status, Status.Ok)
    val allNames = allResp
      .as[Json]
      .unsafeRunSync()
      .hcursor
      .downField("plugins")
      .as[List[Json]]
      .toOption
      .get
      .flatMap(_.hcursor.downField("name").as[String].toOption)
    assertEquals(allNames, List("bot-helper", "proj-helper"))

    val botResp =
      routes.run(authed(Request[IO](Method.GET, Uri.unsafeFromString("/api/plugins?type=bot")))).unsafeRunSync()
    assertEquals(botResp.status, Status.Ok)
    val botNames = botResp
      .as[Json]
      .unsafeRunSync()
      .hcursor
      .downField("plugins")
      .as[List[Json]]
      .toOption
      .get
      .flatMap(_.hcursor.downField("name").as[String].toOption)
    assertEquals(botNames, List("bot-helper"))

    val kindResp =
      routes.run(authed(Request[IO](Method.GET, Uri.unsafeFromString("/api/plugins?kind=bot")))).unsafeRunSync()
    assertEquals(kindResp.status, Status.Ok)
    val kindNames = kindResp
      .as[Json]
      .unsafeRunSync()
      .hcursor
      .downField("plugins")
      .as[List[Json]]
      .toOption
      .get
      .flatMap(_.hcursor.downField("name").as[String].toOption)
    assertEquals(kindNames, List("bot-helper"))

    val projResp =
      routes.run(authed(Request[IO](Method.GET, Uri.unsafeFromString("/api/plugins?type=project")))).unsafeRunSync()
    assertEquals(projResp.status, Status.Ok)
    val projNames = projResp
      .as[Json]
      .unsafeRunSync()
      .hcursor
      .downField("plugins")
      .as[List[Json]]
      .toOption
      .get
      .flatMap(_.hcursor.downField("name").as[String].toOption)
    assertEquals(projNames, List("proj-helper"))
  }

  test("POST and PUT /api/bots allow bot-type plugins and reject non-bot plugins") {
    writePlugin("proj-only", pluginType = None, withSkill = true)
    writePlugin(
      "bot-only",
      pluginType = Some("bot"),
      withSkill = true,
      botExt = Some(Json.obj("capabilities" -> List("support").asJson))
    )

    // Reject project-type plugin on POST
    val badCreate = routes
      .run(
        authed(
          Request[IO](Method.POST, Uri.unsafeFromString("/api/bots"))
            .withEntity(Json.obj("name" -> "BadBot".asJson, "botPluginIds" -> List("proj-only").asJson))
        )
      )
      .unsafeRunSync()
    assertEquals(badCreate.status, Status.BadRequest)

    // Allow bot-type plugin via botPluginIds on POST
    val okCreate = routes
      .run(
        authed(
          Request[IO](Method.POST, Uri.unsafeFromString("/api/bots"))
            .withEntity(Json.obj("name" -> "GoodBot".asJson, "botPluginIds" -> List("bot-only").asJson))
        )
      )
      .unsafeRunSync()
    assertEquals(okCreate.status, Status.Ok)
    val createdBot = okCreate.as[Json].unsafeRunSync().hcursor.downField("bot").as[BotRecord].toOption.get
    assertEquals(createdBot.plugins, List("bot-only"))

    // Reject project-type plugin on PUT
    val badUpdate = routes
      .run(
        authed(
          Request[IO](Method.PUT, Uri.unsafeFromString(s"/api/bots/${createdBot.id}"))
            .withEntity(Json.obj("plugins" -> List("proj-only").asJson))
        )
      )
      .unsafeRunSync()
    assertEquals(badUpdate.status, Status.BadRequest)

    // Legacy bot with existing plugins can still update unrelated fields without failing
    val legacyStore = BotStore.default
    val legacyBot = legacyStore.create(name = "LegacyBot", plugins = List("proj-only")).unsafeRunSync().toOption.get
    val okLegacyUpdate = routes
      .run(
        authed(
          Request[IO](Method.PUT, Uri.unsafeFromString(s"/api/bots/${legacyBot.id}"))
            .withEntity(Json.obj("name" -> "LegacyBotRenamed".asJson))
        )
      )
      .unsafeRunSync()
    assertEquals(okLegacyUpdate.status, Status.Ok)
  }

  test("BotIdentityResolver injects bot-type plugin declarations and skill tail context") {
    writePlugin(
      "bot-coder",
      pluginType = Some("bot"),
      withSkill = true,
      botExt = Some(
        Json.obj(
          "prompt" -> "Prefer small, verified diffs.".asJson,
          "capabilities" -> List("code-review", "refactoring").asJson
        )
      )
    )

    val bot = BotRecord(
      id = "bot-coder-1",
      name = "CoderBot",
      intro = "Helps with code tasks",
      plugins = List("bot-coder"),
      sessionId = "bot-sess-coder-1",
      createdAt = 1L,
      updatedAt = 1L
    )

    val identitySection = BotIdentityResolver.buildBotIdentityWithPlugins(bot).unsafeRunSync()
    assert(identitySection.contains("## Bot Plugins"))
    assert(identitySection.contains("bot-coder (type: bot)"))
    assert(identitySection.contains("Capabilities: code-review, refactoring"))
    assert(identitySection.contains("Instructions: Prefer small, verified diffs."))
    assert(identitySection.contains("bot-coder/main"))

    val mcpMgr = currentResources.pluginMcp
    try
      BotIdentityResolver.ensureBotPluginsMounted(bot.sessionId, bot.plugins, mcpMgr).unsafeRunSync()
      val tail = BotIdentityResolver.buildBotTailContext(Some(bot.sessionId), bot.plugins.toSet)
      assert(tail.nonEmpty, "expected tail context for mounted bot plugin skills")
      assert(tail.exists(_.content.left.exists(_.contains("bot-coder/main"))))
    finally mcpMgr.release(bot.sessionId).unsafeRunSync()
  }
