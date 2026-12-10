package nebflow.gateway

import cats.effect.{IO, Ref}
import io.circe.Json
import io.circe.syntax.*
import munit.CatsEffectSuite
import nebflow.agent.{BotIdentityResolver, ContextRefresher, MountedProjectList, SharedResources}
import nebflow.core.{BotRecord, BotStore, SessionStore}
import nebflow.core.project.{ProjectDef, ProjectStore}
import nebflow.llm.ModelCandidate
import nebflow.shared.{MemoryStore, NebflowServiceConfig, PathUtil, ServiceLlmConfig}
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.headers.Authorization

import java.util.Base64

class BotUnifyRoutesAndScopeSpec extends CatsEffectSuite:
  private val previous = PathUtil.dataRoot
  private var root: os.Path = os.pwd
  private var sessionStore: SessionStore = null
  private var currentResources: SharedResources = null
  private val token = "bot-unify-test-token"

  override def beforeEach(context: BeforeEach): Unit =
    root = os.temp.dir(prefix = "bot-unify-routes-")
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

  test("Multi-bot independent Soul.md and shared User.md via MemoryStore, ContextRefresher, and BotRoutes") {
    val botStore = BotStore.default
    val botA = botStore.create(name = "AlphaBot").unsafeRunSync().toOption.get
    val botB = botStore.create(name = "BetaBot").unsafeRunSync().toOption.get

    // Shared User.md
    MemoryStore.saveUserMemory("User prefers concise Chinese replies.").unsafeRunSync()

    // Independent Soul.md per bot via BotRoutes PUT /api/bots/:id/profile
    val putA = routes
      .run(
        authed(
          Request[IO](Method.PUT, Uri.unsafeFromString(s"/api/bots/${botA.id}/profile"))
            .withEntity(Json.obj("name" -> "AlphaRenamed".asJson, "soul" -> "I am Alpha Soul.".asJson))
        )
      )
      .unsafeRunSync()
    assertEquals(putA.status, Status.Ok)

    val putB = routes
      .run(
        authed(
          Request[IO](Method.PUT, Uri.unsafeFromString(s"/api/bots/${botB.id}/profile"))
            .withEntity(Json.obj("soul" -> "I am Beta Soul.".asJson))
        )
      )
      .unsafeRunSync()
    assertEquals(putB.status, Status.Ok)

    // Verify independent Souls & no User/Memory mixed into /profile
    val profA = routes
      .run(authed(Request[IO](Method.GET, Uri.unsafeFromString(s"/api/bots/${botA.id}/profile"))))
      .unsafeRunSync()
      .as[Json]
      .unsafeRunSync()
    assertEquals(profA.hcursor.downField("bot").downField("name").as[String], Right("AlphaRenamed"))
    assertEquals(profA.hcursor.downField("soul").as[String], Right("I am Alpha Soul."))
    assert(!profA.spaces2.contains("User prefers concise Chinese replies."))

    val profB = routes
      .run(authed(Request[IO](Method.GET, Uri.unsafeFromString(s"/api/bots/${botB.id}/profile"))))
      .unsafeRunSync()
      .as[Json]
      .unsafeRunSync()
    assertEquals(profB.hcursor.downField("soul").as[String], Right("I am Beta Soul."))

    // Verify ContextRefresher.buildMemoryBlockForBot injects each Bot's own Soul + shared User
    val memA = ContextRefresher.buildMemoryBlockForBot(botA.id)
    val memB = ContextRefresher.buildMemoryBlockForBot(botB.id)
    assert(memA.contains("I am Alpha Soul."))
    assert(!memA.contains("I am Beta Soul."))
    assert(memA.contains("User prefers concise Chinese replies."))

    assert(memB.contains("I am Beta Soul."))
    assert(!memB.contains("I am Alpha Soul."))
    assert(memB.contains("User prefers concise Chinese replies."))

    // Avatar upload & retrieval
    val pngHeader = Base64.getEncoder.encodeToString(Array[Byte](0x89.toByte, 0x50, 0x4e, 0x47, 1, 2))
    val putAvatar = routes
      .run(
        authed(
          Request[IO](Method.PUT, Uri.unsafeFromString(s"/api/bots/${botA.id}/avatar"))
            .withEntity(Json.obj("dataUrl" -> s"data:image/png;base64,$pngHeader".asJson))
        )
      )
      .unsafeRunSync()
    assertEquals(putAvatar.status, Status.Ok)
    val getAvatar = routes
      .run(Request[IO](Method.GET, Uri.unsafeFromString(s"/api/bots/${botA.id}/avatar")))
      .unsafeRunSync()
    assertEquals(getAvatar.status, Status.Ok)
    assertEquals(getAvatar.contentType.map(_.mediaType), Some(MediaType.image.png))
    val bodyBytes = getAvatar.body.compile.to(Array).unsafeRunSync()
    assertEquals(bodyBytes.toSeq, Seq[Byte](0x89.toByte, 0x50, 0x4e, 0x47, 1, 2))
  }

  test("M:N project <-> bot binding filters # Mounted Projects and enriches GET /api/projects with botNames") {
    // Create 3 projects in isolated dataRoot
    val p1 = ProjectDef(
      name = "proj-one",
      workspace = (root / "ws1").toString,
      agentFile = "agent.md",
      description = Some("First"),
      createdAt = 1L
    )
    val p2 = ProjectDef(
      name = "proj-two",
      workspace = (root / "ws2").toString,
      agentFile = "agent.md",
      description = Some("Second"),
      createdAt = 2L
    )
    val p3 = ProjectDef(
      name = "proj-unbound",
      workspace = (root / "ws3").toString,
      agentFile = "agent.md",
      description = Some("Unbound"),
      createdAt = 3L
    )
    List(p1, p2, p3).foreach { p =>
      val f = PathUtil.dataRoot / "projects" / p.name / "project.json"
      os.write.over(f, p.asJson.spaces2, createFolders = true)
    }

    // Create Bot A (proj-one, proj-two) and Bot B (proj-two) via POST /api/bots (no plugins required)
    val resA = routes
      .run(
        authed(
          Request[IO](Method.POST, Uri.unsafeFromString("/api/bots"))
            .withEntity(Json.obj("name" -> "PlannerBot".asJson, "projectIds" -> List("proj-one", "proj-two").asJson))
        )
      )
      .unsafeRunSync()
    assertEquals(resA.status, Status.Ok)
    val botA = resA.as[Json].unsafeRunSync().hcursor.downField("bot").as[BotRecord].toOption.get

    val resB = routes
      .run(
        authed(
          Request[IO](Method.POST, Uri.unsafeFromString("/api/bots"))
            .withEntity(Json.obj("name" -> "CoderBot".asJson, "projectIds" -> List("proj-two").asJson))
        )
      )
      .unsafeRunSync()
    assertEquals(resB.status, Status.Ok)
    val botB = resB.as[Json].unsafeRunSync().hcursor.downField("bot").as[BotRecord].toOption.get

    val botC = BotStore.default.create(name = "IdleBot", projectIds = Nil).unsafeRunSync().toOption.get

    // Verify # Mounted Projects filtering per Bot
    val allProjects = List(p1, p2, p3)
    val linesA = MountedProjectList.renderLines(
      BotIdentityResolver.filterProjectsForBot(allProjects, botA)(_.name).map(p => (p.name, p.description))
    )
    assert(linesA.contains("proj-one"))
    assert(linesA.contains("proj-two"))
    assert(!linesA.contains("proj-unbound"))

    val linesB = MountedProjectList.renderLines(
      BotIdentityResolver.filterProjectsForBot(allProjects, botB)(_.name).map(p => (p.name, p.description))
    )
    assert(!linesB.contains("proj-one"))
    assert(linesB.contains("proj-two"))
    assert(!linesB.contains("proj-unbound"))

    val linesC = MountedProjectList.renderLines(
      BotIdentityResolver.filterProjectsForBot(allProjects, botC)(_.name).map(p => (p.name, p.description))
    )
    assertEquals(linesC, MountedProjectList.EmptyText)

    // Verify GET /api/projects includes botNames & botIds for M:N
    val projResp = routes
      .run(authed(Request[IO](Method.GET, Uri.unsafeFromString("/api/projects"))))
      .unsafeRunSync()
    assertEquals(projResp.status, Status.Ok)
    val projRows = projResp.as[Json].unsafeRunSync().hcursor.downField("projects").as[List[Json]].toOption.get

    def botNamesOf(name: String): Set[String] =
      projRows
        .find(_.hcursor.downField("name").as[String] == Right(name))
        .flatMap(_.hcursor.downField("botNames").as[List[String]].toOption)
        .getOrElse(Nil)
        .toSet

    assertEquals(botNamesOf("proj-one"), Set("PlannerBot"))
    assertEquals(botNamesOf("proj-two"), Set("PlannerBot", "CoderBot"))
    assertEquals(botNamesOf("proj-unbound"), Set.empty[String])
  }

  test(
    "PUT/PATCH /api/bots/:id and PUT /api/bots/:id/profile persist projectIds/intro/modelRef and sync runtime plugins"
  ) {
    val botStore = BotStore.default
    val bot = botStore.create(name = "ConfigBot", projectIds = List("proj-a")).unsafeRunSync().toOption.get

    // 1. PUT /api/bots/:id/profile updates name, intro, projectIds, modelRef, soul
    val putProfile = routes
      .run(
        authed(
          Request[IO](Method.PUT, Uri.unsafeFromString(s"/api/bots/${bot.id}/profile"))
            .withEntity(
              Json.obj(
                "name" -> "ConfigBotUpdated".asJson,
                "intro" -> "Updated intro".asJson,
                "projectIds" -> List("proj-a", "proj-b").asJson,
                "modelRef" -> "mock/model-x".asJson,
                "soul" -> "Updated soul content".asJson
              )
            )
        )
      )
      .unsafeRunSync()
    assertEquals(putProfile.status, Status.Ok)
    val profJson = putProfile.as[Json].unsafeRunSync()
    val updated1 = profJson.hcursor.downField("bot").as[BotRecord].toOption.get
    assertEquals(updated1.name, "ConfigBotUpdated")
    assertEquals(updated1.intro, "Updated intro")
    assertEquals(updated1.projectIds, List("proj-a", "proj-b"))
    assertEquals(updated1.modelRef, Some("mock/model-x"))
    assertEquals(profJson.hcursor.downField("soul").as[String], Right("Updated soul content"))

    // 2. PATCH /api/bots/:id updates projectIds & clears modelRef
    val patchBot = routes
      .run(
        authed(
          Request[IO](Method.PATCH, Uri.unsafeFromString(s"/api/bots/${bot.id}"))
            .withEntity(
              Json.obj(
                "projectIds" -> List("proj-c").asJson,
                "modelRef" -> Json.Null
              )
            )
        )
      )
      .unsafeRunSync()
    assertEquals(patchBot.status, Status.Ok)
    val updated2 = patchBot.as[Json].unsafeRunSync().hcursor.downField("bot").as[BotRecord].toOption.get
    assertEquals(updated2.projectIds, List("proj-c"))
    assertEquals(updated2.modelRef, None)

    // 3. Runtime plugin mount pruning when authorized plugins change
    val sid = bot.sessionId
    nebflow.core.plugin.SessionPluginMounts.closeSession(sid)
    nebflow.core.plugin.SessionPluginMounts.record(
      nebflow.core.plugin.SessionPluginMounts.MountRecord(
        sessionId = sid,
        pluginName = "plug-keep",
        serverIds = List("plugin_plug-keep_engine"),
        engineTools = List("KeepTool"),
        builtinTools = Nil,
        skills = List(nebflow.core.plugin.SessionPluginMounts.SkillEntry("sk1", "Keep", "desc", "/tmp/k/SKILL.md")),
        mountedAt = 1L
      )
    )
    nebflow.core.plugin.SessionPluginMounts.record(
      nebflow.core.plugin.SessionPluginMounts.MountRecord(
        sessionId = sid,
        pluginName = "plug-drop",
        serverIds = List("plugin_plug-drop_engine"),
        engineTools = List("DropTool"),
        builtinTools = Nil,
        skills = List(nebflow.core.plugin.SessionPluginMounts.SkillEntry("sk2", "Drop", "desc", "/tmp/d/SKILL.md")),
        mountedAt = 2L
      )
    )
    BotIdentityResolver
      .syncBotPluginsRuntime(sid, List("plug-keep"), currentResources.pluginMcp)
      .unsafeRunSync()
    assertEquals(nebflow.core.plugin.SessionPluginMounts.mountedPluginNames(sid), Set("plug-keep"))
    val tail = BotIdentityResolver.buildBotTailContext(Some(sid), Set("plug-keep"))
    assertEquals(tail.size, 1)
    assert(tail.head.content.left.exists(_.contains("plug-keep")))
    assert(tail.head.content.left.exists(!_.contains("plug-drop")))
    nebflow.core.plugin.SessionPluginMounts.closeSession(sid)
  }

  test("DELETE /api/bots/:id deletes custom bot, cleans botDir, and rejects default bot with 403") {
    val botStore = BotStore.default
    val defaultBot = botStore.create(name = "Spider", isDefault = true).unsafeRunSync().toOption.get
    val customBot = botStore.create(name = "TempHelper").unsafeRunSync().toOption.get
    botStore.writeBotAvatar(customBot.id, Array[Byte](1, 2, 3)).unsafeRunSync()
    assert(os.exists(botStore.botDir(customBot.id)))

    val delDefault = routes
      .run(authed(Request[IO](Method.DELETE, Uri.unsafeFromString(s"/api/bots/${defaultBot.id}"))))
      .unsafeRunSync()
    assertEquals(delDefault.status, Status.Forbidden)
    assert(botStore.get(defaultBot.id).unsafeRunSync().isDefined)

    val delMissing = routes
      .run(authed(Request[IO](Method.DELETE, Uri.unsafeFromString("/api/bots/nonexistent-bot"))))
      .unsafeRunSync()
    assertEquals(delMissing.status, Status.NotFound)

    val delCustom = routes
      .run(authed(Request[IO](Method.DELETE, Uri.unsafeFromString(s"/api/bots/${customBot.id}"))))
      .unsafeRunSync()
    assertEquals(delCustom.status, Status.Ok)
    assertEquals(botStore.get(customBot.id).unsafeRunSync(), None)
    assert(!os.exists(botStore.botDir(customBot.id)))
  }

  test("POST /api/bots and PUT /api/bots/:id persist avatarDataUrl and reject invalid dataUrl") {
    val botStore = BotStore.default
    val pngBytes = Array[Byte](0x89.toByte, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 1, 2, 3, 4)
    val pngDataUrl = "data:image/png;base64," + java.util.Base64.getEncoder.encodeToString(pngBytes)

    // 1. Invalid avatarDataUrl is rejected with 400 and does not create bot
    val beforeCount = botStore.list.unsafeRunSync().size
    val badResp = routes
      .run(
        authed(
          Request[IO](Method.POST, Uri.unsafeFromString("/api/bots"))
            .withEntity(Json.obj("name" -> "BadAvatarBot".asJson, "avatarDataUrl" -> "not-a-data-url".asJson))
        )
      )
      .unsafeRunSync()
    assertEquals(badResp.status, Status.BadRequest)
    assertEquals(botStore.list.unsafeRunSync().size, beforeCount)

    // 2. Valid avatarDataUrl on POST /api/bots persists avatar file and sets avatarUrl
    val createResp = routes
      .run(
        authed(
          Request[IO](Method.POST, Uri.unsafeFromString("/api/bots"))
            .withEntity(Json.obj("name" -> "PixelBot".asJson, "avatarDataUrl" -> pngDataUrl.asJson))
        )
      )
      .unsafeRunSync()
    assertEquals(createResp.status, Status.Ok)
    val createdJson = createResp.as[Json].unsafeRunSync()
    val botId = createdJson.hcursor.downField("bot").downField("id").as[String].toOption.get
    val avatarUrl = createdJson.hcursor.downField("bot").downField("avatarUrl").as[Option[String]].toOption.flatten
    assertEquals(avatarUrl, Some(s"/api/bots/$botId/avatar"))

    val getAvatarResp = routes
      .run(Request[IO](Method.GET, Uri.unsafeFromString(s"/api/bots/$botId/avatar")))
      .unsafeRunSync()
    assertEquals(getAvatarResp.status, Status.Ok)
    assertEquals(getAvatarResp.body.compile.toList.unsafeRunSync(), pngBytes.toList)

    // 3. PUT /api/bots/:id with new avatarDataUrl updates stored avatar bytes
    val pngBytes2 = Array[Byte](0x89.toByte, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 9, 8, 7, 6)
    val pngDataUrl2 = "data:image/png;base64," + java.util.Base64.getEncoder.encodeToString(pngBytes2)
    val putResp = routes
      .run(
        authed(
          Request[IO](Method.PUT, Uri.unsafeFromString(s"/api/bots/$botId"))
            .withEntity(Json.obj("avatarDataUrl" -> pngDataUrl2.asJson))
        )
      )
      .unsafeRunSync()
    assertEquals(putResp.status, Status.Ok)
    val getAvatarResp2 = routes
      .run(Request[IO](Method.GET, Uri.unsafeFromString(s"/api/bots/$botId/avatar")))
      .unsafeRunSync()
    assertEquals(getAvatarResp2.status, Status.Ok)
    assertEquals(getAvatarResp2.body.compile.toList.unsafeRunSync(), pngBytes2.toList)
  }
