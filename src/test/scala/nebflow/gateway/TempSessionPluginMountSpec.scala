package nebflow.gateway

import cats.effect.{IO, Ref}
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import munit.CatsEffectSuite
import nebflow.actor.{ActorSystem, AgentDef, InteractionHubCommand}
import nebflow.agent.{BotIdentityResolver, ContextRefresher, PromptSections, SharedResources, TempSessionProbe}
import nebflow.core.SessionStore
import nebflow.core.ask.AskSessions
import nebflow.core.plugin.{PluginRegistry, SessionPluginMounts}
import nebflow.llm.ModelCandidate
import nebflow.shared.{NebflowServiceConfig, PathUtil, ServiceLlmConfig}
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.headers.Authorization

import scala.concurrent.duration.*

class TempSessionPluginMountSpec extends CatsEffectSuite:
  private val previous = PathUtil.dataRoot
  private var root: os.Path = os.pwd
  private var dataDir: os.Path = os.pwd
  private var sessionStore: SessionStore = null
  private var currentResources: SharedResources = null
  private val token = "temp-session-plugin-mount-test-token"
  private val trackedSessions = scala.collection.mutable.ListBuffer.empty[String]

  private def mkDef(name: String): AgentDef =
    AgentDef(name = name, description = s"test-$name", tools = Nil, systemPrompt = "")

  override def beforeEach(context: BeforeEach): Unit =
    root = os.temp.dir(prefix = "temp-plugin-mount-")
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
    trackedSessions.foreach { sid =>
      SessionPluginMounts.closeSession(sid)
      try currentResources.pluginMcp.release(sid).unsafeRunSync()
      catch case _: Throwable => ()
    }
    trackedSessions.clear()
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

  private def createTempSession(name: String = "Console Temp"): String =
    val meta = sessionStore.createSession(name, sessionKind = Some("temp")).unsafeRunSync()
    trackedSessions += meta.id
    meta.id

  private def writePlugin(
    name: String,
    pluginType: Option[String] = None,
    tools: List[String] = Nil,
    engineTools: Boolean = false,
    withSkill: Boolean = true,
    botExt: Option[Json] = None
  ): os.Path =
    val dir = dataDir / "plugins" / name
    os.makeDir.all(dir)
    val exts = scala.collection.mutable.ListBuffer.empty[(String, Json)]
    if engineTools then exts += ("org.nebflow/engine-tools" -> Json.obj())
    botExt.foreach(b => exts += ("org.nebflow/bot" -> b))

    val base = scala.collection.mutable.ListBuffer[(String, Json)](
      "$schema" -> PluginRegistry.CanonicalSchema.asJson,
      "name" -> name.asJson,
      "version" -> "1.0.0".asJson,
      "description" -> s"Test plugin $name".asJson,
      "useWhen" -> s"When testing $name".asJson
    )
    pluginType.foreach(t => base += ("type" -> t.asJson))
    if exts.nonEmpty then base += ("extensions" -> Json.fromFields(exts))
    os.write.over(dir / "plugin.json", Json.fromFields(base).spaces2)

    if tools.nonEmpty then
      val extDir = dir / "org.nebflow"
      os.makeDir.all(extDir)
      os.write.over(extDir / "tools.json", Json.obj("tools" -> tools.asJson).spaces2)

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
           |Skill instructions for $name.
           |""".stripMargin
      )
    dir

  private def withHub[A](rootIdToRegister: Option[String])(
    f: (nebflow.actor.ActorRef[InteractionHubCommand], Ref[IO, Vector[Json]]) => IO[A]
  ): IO[A] =
    val sys = ActorSystem("temp-mount-spec")
    (for
      hub <- sys.spawn(nebflow.agent.InteractionHub(), "interaction-hub")
      _ <- currentResources.interactionHubRef.set(Some(hub))
      delivered <- Ref.of[IO, Vector[Json]](Vector.empty)
      _ <- rootIdToRegister match
        case Some(rid) =>
          hub ! InteractionHubCommand.RegisterRoot(rid, j => delivered.update(_ :+ j))
        case None => IO.unit
      res <- f(hub, delivered)
    yield res).guarantee(sys.stopAll.attempt.void)

  private def answerPendingCard(
    hub: nebflow.actor.ActorRef[InteractionHubCommand],
    rootSessionId: String,
    approved: Boolean
  ): IO[Unit] =
    for
      list <- hub.?[List[Json]](reply => InteractionHubCommand.ListPendingAsks(rootSessionId, reply))
      _ <- list.headOption match
        case Some(snap) =>
          val rid = snap.hcursor.downField("requestId").as[String].getOrElse("")
          hub ! InteractionHubCommand.Answered(
            nebflow.actor.InteractionAnswered(
              requestId = rid,
              rootSessionId = rootSessionId,
              payload = Json.obj("approved" -> approved.asJson)
            )
          )
        case None => IO.sleep(25.millis) *> answerPendingCard(hub, rootSessionId, approved)
    yield ()

  private def approvePendingCard(
    hub: nebflow.actor.ActorRef[InteractionHubCommand],
    rootSessionId: String
  ): IO[Unit] = answerPendingCard(hub, rootSessionId, approved = true)

  private def denyPendingCard(
    hub: nebflow.actor.ActorRef[InteractionHubCommand],
    rootSessionId: String
  ): IO[Unit] = answerPendingCard(hub, rootSessionId, approved = false)

  test("temp session available returns sessionKnown=true and mountable=true, while unknown session stays false"):
    val tempSid = createTempSession()
    writePlugin("web-search-toolkit", tools = List("WebSearch", "WebFetch", "Curl"), withSkill = true)

    val tempResp = routes
      .run(authed(Request[IO](Method.GET, Uri.unsafeFromString(s"/api/plugins/available?session=$tempSid"))))
      .unsafeRunSync()
    assertEquals(tempResp.status, Status.Ok)
    val tempJson = tempResp.as[Json].unsafeRunSync()
    assertEquals(tempJson.hcursor.downField("sessionKnown").as[Boolean], Right(true))
    val entries = tempJson.hcursor.downField("available").as[List[Json]].toOption.get
    val toolkit = entries.find(_.hcursor.downField("name").as[String] == Right("web-search-toolkit")).get
    assertEquals(toolkit.hcursor.downField("mountable").as[Boolean], Right(true))
    assertEquals(toolkit.hcursor.downField("mounted").as[Boolean], Right(false))

    val unknownResp = routes
      .run(authed(Request[IO](Method.GET, Uri.unsafeFromString("/api/plugins/available?session=non-existent-sid"))))
      .unsafeRunSync()
    assertEquals(unknownResp.status, Status.Ok)
    val unknownJson = unknownResp.as[Json].unsafeRunSync()
    assertEquals(unknownJson.hcursor.downField("sessionKnown").as[Boolean], Right(false))
    val unknownEntries = unknownJson.hcursor.downField("available").as[List[Json]].toOption.get
    val unknownToolkit = unknownEntries.find(_.hcursor.downField("name").as[String] == Right("web-search-toolkit")).get
    assertEquals(unknownToolkit.hcursor.downField("mountable").as[Boolean], Right(false))

  test(
    "temp session mount delivers confirmation card to tempSid, populates buildToolPlan and tailContextFor, and updates available"
  ):
    val tempSid = createTempSession()
    writePlugin(
      "web-search-toolkit",
      tools = List("WebSearch", "WebFetch", "Curl"),
      withSkill = true
    )

    val (mountStatus, mountBody, deliveredFrames) = withHub(Some(tempSid)) { (hub, delivered) =>
      val app = routes
      val req = authed(
        Request[IO](Method.POST, Uri.unsafeFromString("/api/plugins/mount"))
          .withEntity(Json.obj("session" -> tempSid.asJson, "plugin" -> "web-search-toolkit".asJson))
      )
      for
        fiber <- app.run(req).start
        _ <- approvePendingCard(hub, tempSid)
        resp <- fiber.joinWithNever
        body <- resp.as[Json]
        frames <- delivered.get
      yield (resp.status, body, frames)
    }.unsafeRunSync()

    assertEquals(mountStatus, Status.Ok)
    assertEquals(mountBody.hcursor.downField("status").as[String], Right("mounted"))
    assertEquals(mountBody.hcursor.downField("plugin").as[String], Right("web-search-toolkit"))
    assert(
      deliveredFrames.exists(_.hcursor.downField("type").as[String] == Right("askPermission")),
      "confirmation card must be delivered via wsSend to the temp session root"
    )
    assert(
      deliveredFrames.exists(_.hcursor.downField("sessionId").as[String] == Right(tempSid)),
      "confirmation card must target rootSessionId=tempSid"
    )

    // Verify buildToolPlan & buildAllowedToolSet include mounted tools without orchestration leaks
    val tempDef = mkDef(BotIdentityResolver.TempSessionAgentName)
    val plan = TempSessionProbe.wirePlan(tempDef, tempSession = true, sessionId = Some(tempSid))
    val wireNames = plan.wireTools.map(_.name).toSet
    assert(wireNames.contains("WebSearch"), "mounted WebSearch must be in wireTools")
    assert(wireNames.contains("WebFetch"), "mounted WebFetch must be in wireTools")
    assert(wireNames.contains("Curl"), "mounted Curl must be in wireTools")
    Set("Delegate", "Mail", "TaskBoard", "NodeEdit", "ChainWrite").foreach { forbidden =>
      assert(!wireNames.contains(forbidden), s"tempSession must not leak orchestration tool $forbidden")
    }

    // Verify tailContextFor includes skill entry for temp session
    val tail = SessionPluginMounts.tailContextFor(Some(tempSid))
    assertEquals(tail.length, 1)
    val tailText = tail.head.content.left.getOrElse("")
    assert(tailText.contains("web-search-toolkit/main"))
    assert(tailText.contains("SKILL.md"))

    // Re-check available shows mounted=true, mountable=false
    val availAfter = routes
      .run(authed(Request[IO](Method.GET, Uri.unsafeFromString(s"/api/plugins/available?session=$tempSid"))))
      .unsafeRunSync()
    assertEquals(availAfter.status, Status.Ok)
    val entries = availAfter.as[Json].unsafeRunSync().hcursor.downField("available").as[List[Json]].toOption.get
    val toolkit = entries.find(_.hcursor.downField("name").as[String] == Right("web-search-toolkit")).get
    assertEquals(toolkit.hcursor.downField("mounted").as[Boolean], Right(true))
    assertEquals(toolkit.hcursor.downField("mountable").as[Boolean], Right(false))

  test("temp session mount fails closed when confirmation card is unreachable (hub=None) or denied"):
    val tempSid = createTempSession()
    writePlugin("web-search-toolkit", tools = List("WebSearch"), withSkill = true)

    // 1. Hub unavailable (None) -> fail-closed 400, zero ledger write
    val noHubResp = routes
      .run(
        authed(
          Request[IO](Method.POST, Uri.unsafeFromString("/api/plugins/mount"))
            .withEntity(Json.obj("session" -> tempSid.asJson, "plugin" -> "web-search-toolkit".asJson))
        )
      )
      .unsafeRunSync()
    assertEquals(noHubResp.status, Status.BadRequest)
    assert(
      noHubResp
        .as[Json]
        .unsafeRunSync()
        .hcursor
        .downField("error")
        .as[String]
        .getOrElse("")
        .contains("interaction hub unavailable"),
      "must report interaction hub unavailable"
    )
    assertEquals(SessionPluginMounts.mounted(tempSid), Nil)

    // 2. Card denied -> fail-closed 400, zero ledger write
    val (denyStatus, _) = withHub(Some(tempSid)) { (hub, _) =>
      val app = routes
      val req = authed(
        Request[IO](Method.POST, Uri.unsafeFromString("/api/plugins/mount"))
          .withEntity(Json.obj("session" -> tempSid.asJson, "plugin" -> "web-search-toolkit".asJson))
      )
      for
        fiber <- app.run(req).start
        _ <- denyPendingCard(hub, tempSid)
        resp <- fiber.joinWithNever
        body <- resp.as[Json]
      yield (resp.status, body)
    }.unsafeRunSync()
    assertEquals(denyStatus, Status.BadRequest)
    assertEquals(SessionPluginMounts.mounted(tempSid), Nil)

  test("bot-type plugin can be mounted into temp session but org.nebflow/bot prompt is NOT injected (G2 boundary)"):
    val tempSid = createTempSession()
    val secretMarker = "BOT_PERSONA_SECRET_MARKER_DO_NOT_INJECT"
    writePlugin(
      "bot-persona-pkg",
      pluginType = Some("bot"),
      tools = List("Curl"),
      withSkill = true,
      botExt = Some(Json.obj("prompt" -> secretMarker.asJson, "capabilities" -> List("triage").asJson))
    )

    val (mountStatus, mountBody) = withHub(Some(tempSid)) { (hub, _) =>
      val app = routes
      val req = authed(
        Request[IO](Method.POST, Uri.unsafeFromString("/api/plugins/mount"))
          .withEntity(Json.obj("session" -> tempSid.asJson, "plugin" -> "bot-persona-pkg".asJson))
      )
      for
        fiber <- app.run(req).start
        _ <- approvePendingCard(hub, tempSid)
        resp <- fiber.joinWithNever
        body <- resp.as[Json]
      yield (resp.status, body)
    }.unsafeRunSync()

    assertEquals(mountStatus, Status.Ok)
    assertEquals(mountBody.hcursor.downField("status").as[String], Right("mounted"))

    // G2 boundary: tailContextFor and PromptSections for temp session must NOT inject org.nebflow/bot prompt
    val tail = SessionPluginMounts.tailContextFor(Some(tempSid))
    val tailText = tail.flatMap(_.content.left.toOption).mkString("\n")
    assert(!tailText.contains(secretMarker), "bot prompt must not leak into tailContextFor")
    assert(tailText.contains("bot-persona-pkg/main"), "skill entry from mounted bot plugin is still listed")

    val tempDef = mkDef(BotIdentityResolver.TempSessionAgentName)
    val allowed = TempSessionProbe.allowed(tempDef, tempSession = true, sessionId = Some(tempSid))
    assert(allowed.contains("Curl"), "mounted tool from bot-type plugin is still granted")
    val rendered = PromptSections.buildConditionalBlocks(
      PromptSections.PromptContext(
        availableTools = allowed,
        agentName = BotIdentityResolver.TempSessionAgentName,
        isRootAgent = false,
        isTempSession = true
      )
    )
    assert(!rendered.contains(secretMarker), "bot prompt must not leak into temp session prompt sections")
    assert(
      !ContextRefresher.shouldInjectMemory(
        BotIdentityResolver.TempSessionAgentName,
        headless = false,
        isBot = false,
        isTempSession = true
      )
    )

  test(
    "guard denials (uninstalled, dispatch-disabled, agentLoad=false), idempotent already-mounted, and closeSession reset"
  ):
    val tempSid = createTempSession()
    writePlugin("good-plugin", tools = List("Curl"), withSkill = true)
    writePlugin("disabled-plugin", tools = List("WebSearch"), withSkill = true)

    // Write config.json disabling dispatch for disabled-plugin
    val cfgPath = PathUtil.configJsonReadPath(PathUtil.dataRoot)
    os.write.over(cfgPath, """{"plugins":{"dispatch":{"disabled-plugin":{"authorEnabled":false}}}}""")

    withHub(Some(tempSid)) { (hub, _) =>
      val app = routes
      for
        // 1. Uninstalled plugin -> 400
        rUninstalled <- app.run(
          authed(
            Request[IO](Method.POST, Uri.unsafeFromString("/api/plugins/mount"))
              .withEntity(Json.obj("session" -> tempSid.asJson, "plugin" -> "does-not-exist".asJson))
          )
        )
        _ = assertEquals(rUninstalled.status, Status.BadRequest)
        _ = assertEquals(SessionPluginMounts.mounted(tempSid), Nil)

        // 2. Dispatch-disabled plugin -> 400
        rDisabled <- app.run(
          authed(
            Request[IO](Method.POST, Uri.unsafeFromString("/api/plugins/mount"))
              .withEntity(Json.obj("session" -> tempSid.asJson, "plugin" -> "disabled-plugin".asJson))
          )
        )
        _ = assertEquals(rDisabled.status, Status.BadRequest)
        _ = assertEquals(SessionPluginMounts.mounted(tempSid), Nil)

        // 3. Mount good-plugin -> 200 mounted
        f1 <- app
          .run(
            authed(
              Request[IO](Method.POST, Uri.unsafeFromString("/api/plugins/mount"))
                .withEntity(Json.obj("session" -> tempSid.asJson, "plugin" -> "good-plugin".asJson))
            )
          )
          .start
        _ <- approvePendingCard(hub, tempSid)
        r1 <- f1.joinWithNever
        b1 <- r1.as[Json]
        _ = assertEquals(r1.status, Status.Ok)
        _ = assertEquals(b1.hcursor.downField("status").as[String], Right("mounted"))
        _ = assertEquals(SessionPluginMounts.mounted(tempSid).map(_.pluginName), List("good-plugin"))

        // 4. Idempotent re-mount -> 200 already-mounted without new card or duplicate ledger entry
        r2 <- app.run(
          authed(
            Request[IO](Method.POST, Uri.unsafeFromString("/api/plugins/mount"))
              .withEntity(Json.obj("session" -> tempSid.asJson, "plugin" -> "good-plugin".asJson))
          )
        )
        b2 <- r2.as[Json]
        _ = assertEquals(r2.status, Status.Ok)
        _ = assertEquals(b2.hcursor.downField("status").as[String], Right("already-mounted"))
        _ = assertEquals(SessionPluginMounts.mounted(tempSid).map(_.pluginName), List("good-plugin"))
      yield ()
    }.unsafeRunSync()

    // 5. dynload.agentLoad = false -> available and mount both return 400
    os.write.over(
      cfgPath,
      """{"dynload":{"agentLoad":{"enabled":false}},"plugins":{"dispatch":{"disabled-plugin":{"authorEnabled":false}}}}"""
    )
    val availOff = routes
      .run(authed(Request[IO](Method.GET, Uri.unsafeFromString(s"/api/plugins/available?session=$tempSid"))))
      .unsafeRunSync()
    assertEquals(availOff.status, Status.BadRequest)
    val mountOff = routes
      .run(
        authed(
          Request[IO](Method.POST, Uri.unsafeFromString("/api/plugins/mount"))
            .withEntity(Json.obj("session" -> tempSid.asJson, "plugin" -> "good-plugin".asJson))
        )
      )
      .unsafeRunSync()
    assertEquals(mountOff.status, Status.BadRequest)

    // 6. Engine restart / closeSession clears in-memory ledger; re-enabling agentLoad shows mountable=true again
    SessionPluginMounts.closeSession(tempSid)
    assertEquals(SessionPluginMounts.mounted(tempSid), Nil)
    os.write.over(cfgPath, """{"dynload":{"agentLoad":{"enabled":true}}}""")
    val availReset = routes
      .run(authed(Request[IO](Method.GET, Uri.unsafeFromString(s"/api/plugins/available?session=$tempSid"))))
      .unsafeRunSync()
    assertEquals(availReset.status, Status.Ok)
    val entries = availReset.as[Json].unsafeRunSync().hcursor.downField("available").as[List[Json]].toOption.get
    val good = entries.find(_.hcursor.downField("name").as[String] == Right("good-plugin")).get
    assertEquals(good.hcursor.downField("mounted").as[Boolean], Right(false))
    assertEquals(good.hcursor.downField("mountable").as[Boolean], Right(true))

  test("regression: tempSession=false (standalone/project/ask) behavior unchanged"):
    val tempDef = mkDef(BotIdentityResolver.TempSessionAgentName)
    assertEquals(
      TempSessionProbe.allowed(tempDef, tempSession = true, sessionId = None),
      AskSessions.TempSessionAllowedTools
    )
    val normalDef = mkDef("project-dispatcher")
    val normalAllowed = TempSessionProbe.allowed(normalDef, tempSession = false, sessionId = None)
    assert(normalAllowed.contains("request_plugin_mount"))
    assert(!normalAllowed.contains("Card"))
