package nebflow.gateway

import cats.effect.{IO, Ref}
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import munit.CatsEffectSuite
import nebflow.agent.SharedResources
import nebflow.core.SessionStore
import nebflow.core.jev.PluginCatalog
import nebflow.core.plugin.{PluginProjectScopePolicy, PluginRegistry}
import nebflow.llm.ModelCandidate
import nebflow.shared.{NebflowServiceConfig, PathUtil, ServiceLlmConfig}
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.headers.Authorization

class PluginProjectScopeSpec extends CatsEffectSuite:
  private val previous = PathUtil.dataRoot
  private var root: os.Path = os.pwd
  private var dataDir: os.Path = os.pwd
  private var sessionStore: SessionStore = null
  private var currentResources: SharedResources = null
  private val token = "plugin-project-scope-test-token"

  override def beforeEach(context: BeforeEach): Unit =
    root = os.temp.dir(prefix = "plugin-project-scope-")
    dataDir = root / "data"
    PathUtil.setDataRoot(dataDir)
    PluginRegistry.invalidateCache()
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
    PluginRegistry.invalidateCache()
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
    pluginType: Option[String] = None,
    projects: Option[List[String]] = None
  ): Unit =
    val dir = dataDir / "plugins" / name
    os.makeDir.all(dir)
    val fields = scala.collection.mutable.ListBuffer[(String, Json)](
      "$schema" -> PluginRegistry.CanonicalSchema.asJson,
      "name" -> name.asJson,
      "version" -> "1.0.0".asJson,
      "description" -> s"Plugin $name".asJson
    )
    pluginType.foreach(t => fields += ("type" -> t.asJson))
    projects.foreach(ps => fields += ("projects" -> ps.asJson))
    os.write.over(dir / "plugin.json", Json.fromFields(fields).spaces2)
    val skillDir = dir / "skills" / "main"
    os.makeDir.all(skillDir)
    os.write.over(
      skillDir / "SKILL.md",
      s"""---
         |name: main
         |description: Main skill for $name
         |---
         |# $name
         |""".stripMargin
    )
    PluginRegistry.invalidateCache()

  test(
    "general plugins are visible to all project allocators; project-scoped (>1) are filtered; bot plugins stay isolated"
  ) {
    writePlugin("general-plug", pluginType = None, projects = None)
    writePlugin("single-proj-plug", pluginType = None, projects = Some(List("alpha")))
    writePlugin("multi-proj-plug", pluginType = None, projects = Some(List("alpha", "beta")))
    writePlugin("bot-plug", pluginType = Some("bot"), projects = None)

    val forAlpha = PluginCatalog.entriesFor(Some("alpha")).unsafeRunSync().map(_.name)
    assertEquals(forAlpha, List("general-plug", "multi-proj-plug", "single-proj-plug"))

    val forBetaCaseInsensitive = PluginCatalog.entriesFor(Some("BETA")).unsafeRunSync().map(_.name)
    assertEquals(forBetaCaseInsensitive, List("general-plug", "multi-proj-plug"))

    val forGamma = PluginCatalog.entriesFor(Some("gamma")).unsafeRunSync().map(_.name)
    assertEquals(forGamma, List("general-plug"))

    val forNone = PluginCatalog.entriesFor(None).unsafeRunSync().map(_.name)
    assertEquals(forNone, List("general-plug"))

    val catalogAll = PluginRegistry.renderCatalog().unsafeRunSync()
    assert(!catalogAll.contains("bot-plug"))
    assert(catalogAll.contains("general-plug"))
  }

  test(
    "PUT /api/plugins/:name/projects persists multi-project scope, clears back to general, and rejects bot plugins"
  ) {
    writePlugin("general-plug", pluginType = None, projects = None)
    writePlugin("manifest-scoped", pluginType = None, projects = Some(List("alpha")))
    writePlugin("bot-plug", pluginType = Some("bot"), projects = None)

    // 1) Assign >1 projects to general-plug
    val putMulti = routes
      .run(
        authed(
          Request[IO](Method.PUT, Uri.unsafeFromString("/api/plugins/general-plug/projects"))
            .withEntity(Json.obj("projects" -> List("alpha", "gamma", "Alpha").asJson))
        )
      )
      .unsafeRunSync()
    assertEquals(putMulti.status, Status.Ok)
    val putJson = putMulti.as[Json].unsafeRunSync()
    assertEquals(putJson.hcursor.downField("scope").as[String], Right("project"))
    assertEquals(putJson.hcursor.downField("projects").as[List[String]], Right(List("alpha", "gamma")))

    // Verify allocator visibility reflects persisted change
    assertEquals(
      PluginCatalog.entriesFor(Some("gamma")).unsafeRunSync().map(_.name),
      List("general-plug")
    )
    assertEquals(
      PluginCatalog.entriesFor(Some("beta")).unsafeRunSync().map(_.name),
      Nil
    )

    // 2) Clear manifest-scoped back to general ([])
    val putClear = routes
      .run(
        authed(
          Request[IO](Method.PUT, Uri.unsafeFromString("/api/plugins/manifest-scoped/projects"))
            .withEntity(Json.obj("projects" -> List.empty[String].asJson))
        )
      )
      .unsafeRunSync()
    assertEquals(putClear.status, Status.Ok)
    val clearJson = putClear.as[Json].unsafeRunSync()
    assertEquals(clearJson.hcursor.downField("scope").as[String], Right("general"))
    assertEquals(clearJson.hcursor.downField("projects").as[List[String]], Right(Nil))

    assertEquals(
      PluginCatalog.entriesFor(Some("beta")).unsafeRunSync().map(_.name),
      List("manifest-scoped")
    )

    // 3) GET /api/plugins?scope=project & ?scope=general & ?scope=bot
    val scopedResp =
      routes.run(authed(Request[IO](Method.GET, Uri.unsafeFromString("/api/plugins?scope=project")))).unsafeRunSync()
    assertEquals(
      scopedResp
        .as[Json]
        .unsafeRunSync()
        .hcursor
        .downField("plugins")
        .as[List[Json]]
        .toOption
        .get
        .flatMap(_.hcursor.downField("name").as[String].toOption),
      List("general-plug")
    )

    // 4) Reject bot-type plugin
    val botPut = routes
      .run(
        authed(
          Request[IO](Method.PUT, Uri.unsafeFromString("/api/plugins/bot-plug/projects"))
            .withEntity(Json.obj("projects" -> List("alpha").asJson))
        )
      )
      .unsafeRunSync()
    assertEquals(botPut.status, Status.BadRequest)
  }
