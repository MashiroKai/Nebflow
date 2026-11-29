package nebflow.core.plugin

import munit.FunSuite
import io.circe.Json
import nebflow.core.tools.{ToolContext, ToolRegistry}
import cats.effect.unsafe.implicits.global

class PluginMountRequestSpec extends FunSuite:

  private def input(digest: String = "sha256:" + "a" * 64, purpose: String = "test") = Json
    .obj(
      "plugin" -> Json.fromString("sample"),
      "source" -> Json.fromString("installed"),
      "digest" -> Json.fromString(digest),
      "version" -> Json.fromString("1"),
      "tools" -> Json.arr(Json.fromString("sample_tool")),
      "permissions" -> Json.arr(Json.fromString("read")),
      "purpose" -> Json.fromString(purpose)
    )
    .asObject
    .get
  private val system = nebflow.actor.ActorSystem("mount-request-spec")

  private val idle = new nebflow.actor.Behavior[nebflow.actor.AgentCommand]:
    def receive(ctx: nebflow.actor.ActorContext[nebflow.actor.AgentCommand], msg: nebflow.actor.AgentCommand) =
      cats.effect.IO.pure(this)
  private val actor = system.spawn(idle, "session").unsafeRunSync()

  private val resources = nebflow.agent.SharedResources(
    llm = null,
    dispatcher = null,
    sessionStore = null,
    projectRoot = os.pwd,
    thinkingConfigRef = null,
    rateLimiter = null,
    fileChangeTracker = null,
    contextWindow = 100000,
    agentLibrary = null,
    taskStore = null,
    historyArchiver = null,
    fileLockManager = null,
    sessionModelOverrides = cats.effect.Ref.unsafe(Map.empty[String, nebflow.llm.ModelCandidate]),
    providerRegistry = null,
    healthMonitor = null,
    actorSystem = system,
    voiceMutedRef = cats.effect.Ref.unsafe(false)
  )
  override def afterAll(): Unit = system.stopAll.unsafeRunSync()

  private def liveContext(sid: String, id: String = "request-1"): ToolContext =
    resources.agentRegistry
      .update(_.updated(sid, nebflow.actor.AgentRecord(sid, actor, nebflow.actor.AgentKind.Flow, sid)))
      .unsafeRunSync()
    ToolContext(
      projectRoot = "/",
      sessionId = Some(sid),
      toolCallId = id,
      agentActorRef = Some(actor),
      sharedResources = Some(resources),
      actorSystem = Some(system)
    )
  private def context = liveContext("mount-test")

  private def call(in: io.circe.JsonObject = input()) =
    SessionPluginGrants.assembleMountRequestTool().call(in, context).unsafeRunSync()

  test("actor liveness rejects stopped and replaced incarnations"):
    import nebflow.actor.*
    import cats.effect.IO
    val system = ActorSystem("mount-liveness-test")
    val idle = new Behavior[AgentCommand]:
      def receive(ctx: ActorContext[AgentCommand], msg: AgentCommand): IO[Behavior[AgentCommand]] = IO.pure(this)
    val program = for
      old <- system.spawn(idle, "same")
      live <- nebflow.core.tools.MountSessionLiveness.actorIsCurrent(system, old)
      replacement <- system.spawn(idle, "same")
      stale <- nebflow.core.tools.MountSessionLiveness.actorIsCurrent(system, old)
      fresh <- nebflow.core.tools.MountSessionLiveness.actorIsCurrent(system, replacement)
      _ <- system.stop(old)
      _ <- system.stop(replacement)
      stopped <- nebflow.core.tools.MountSessionLiveness.actorIsCurrent(system, replacement)
    yield
      assert(live)
      assert(!stale)
      assert(fresh)
      assert(!stopped)
    program.guarantee(system.stopAll).unsafeRunSync()

  test("dual registries require matching live session and actor incarnation"):
    import nebflow.actor.*
    import cats.effect.IO
    val system = ActorSystem("mount-dual-registry-test")
    val idle = new Behavior[AgentCommand]:
      def receive(ctx: ActorContext[AgentCommand], msg: AgentCommand): IO[Behavior[AgentCommand]] = IO.pure(this)
    val resources = nebflow.agent.SharedResources(
      llm = null,
      dispatcher = null,
      sessionStore = null,
      projectRoot = os.pwd,
      thinkingConfigRef = null,
      rateLimiter = null,
      fileChangeTracker = null,
      contextWindow = 100000,
      agentLibrary = null,
      taskStore = null,
      historyArchiver = null,
      fileLockManager = null,
      sessionModelOverrides = cats.effect.Ref.unsafe(Map.empty[String, nebflow.llm.ModelCandidate]),
      providerRegistry = null,
      healthMonitor = null,
      actorSystem = system,
      voiceMutedRef = cats.effect.Ref.unsafe(false)
    )
    val program = for
      old <- system.spawn(idle, "same")
      _ <- resources.agentRegistry.set(Map("dual" -> AgentRecord("dual", old, AgentKind.Flow, "dual")))
      ctx = context.copy(
        sessionId = Some("dual"),
        agentActorRef = Some(old),
        sharedResources = Some(resources),
        actorSystem = Some(system)
      )
      live <- nebflow.core.tools.MountSessionLiveness.isLive(ctx)
      _ <- resources.agentRegistry.set(Map.empty)
      noAgent <- nebflow.core.tools.MountSessionLiveness.isLive(ctx)
      _ <- resources.agentRegistry.set(Map("dual" -> AgentRecord("dual", old, AgentKind.Flow, "dual")))
      replacement <- system.spawn(idle, "same")
      staleActor <- nebflow.core.tools.MountSessionLiveness.isLive(ctx)
      _ <- resources.agentRegistry.set(Map("dual" -> AgentRecord("dual", replacement, AgentKind.Flow, "dual")))
      staleBinding <- nebflow.core.tools.MountSessionLiveness.isLive(ctx)
      _ <- system.stop(old)
      _ <- system.stop(replacement)
      noActor <- nebflow.core.tools.MountSessionLiveness.isLive(ctx.copy(agentActorRef = Some(replacement)))
      _ <- resources.agentRegistry.set(Map.empty)
      neither <- nebflow.core.tools.MountSessionLiveness.isLive(ctx)
    yield
      assert(live)
      assert(!noAgent && !staleActor && !staleBinding && !noActor && !neither)
    program.guarantee(system.stopAll).unsafeRunSync()

  test("request fails without authoritative session liveness"):
    val result = SessionPluginGrants
      .assembleMountRequestTool()
      .call(input(), ToolContext(projectRoot = "/", sessionId = Some("missing-authority"), toolCallId = "id"))
      .unsafeRunSync()
    assert(result.isLeft)
    assertEquals(SessionPluginGrants.validationRejections("missing-authority", "id"), Vector.empty)

  test("repeat returns identical pending result and never grants"):
    val first = call()
    assert(first.isRight)
    assert(first.toOption.get.contains("has not been delivered to the author"))
    assert(first.toOption.get.contains("no grant has been issued"))
    assertEquals(call(), first)
    assertEquals(SessionPluginGrants.live.snapshot("mount-test").grants, Set.empty[SessionPluginGrants.Grant])

  test("oversized session and call identifiers fail before recording"):
    val tool = SessionPluginGrants.assembleMountRequestTool()
    val longId = "x" * 257
    assert(tool.call(input(), context.copy(sessionId = Some(longId))).unsafeRunSync().isLeft)
    assert(
      tool.call(input(), context.copy(sessionId = Some("bounded-ids"), toolCallId = longId)).unsafeRunSync().isLeft
    )
    assertEquals(SessionPluginGrants.validationRejections("bounded-ids", longId), Vector.empty)

  test("oversized parsed object is rejected without recording"):
    val sid = "oversized-payload"
    val result = SessionPluginGrants
      .assembleMountRequestTool()
      .call(input(purpose = "x" * 65537), liveContext(sid))
      .unsafeRunSync()
    assert(result.isLeft)
    assertEquals(SessionPluginGrants.validationRejections(sid, "request-1"), Vector.empty)

  test("invalid digest and oversize request fail"):
    assert(call(input(digest = "wrong")).isLeft)
    assert(call(input(purpose = "x" * 20000)).isLeft)

  test("validation rejection is retained, retry is idempotent and new id re-evaluates"):
    val invalidCtx = liveContext("invalid-session", "first")
    def invoke(value: io.circe.JsonObject, ctx: ToolContext) =
      SessionPluginGrants.assembleMountRequestTool().call(value, ctx).unsafeRunSync()
    val invalid = input(digest = "bad")
    val first = invoke(invalid, invalidCtx)
    assert(first.isLeft)
    assertEquals(invoke(invalid, invalidCtx), first)
    assertEquals(SessionPluginGrants.validationRejections("invalid-session", "first").size, 1)
    val rejection = SessionPluginGrants.validationRejections("invalid-session", "first").head
    assertEquals(rejection._1, "validation-rejected")
    assert(rejection._2.contains("Invalid"))
    assert(invoke(input(), invalidCtx).isLeft)
    assertEquals(invoke(invalid, invalidCtx), first)
    assertEquals(SessionPluginGrants.validationRejections("invalid-session", "first").last._2, "Request ID conflict")
    assert(invoke(input(), invalidCtx.copy(toolCallId = "second")).isRight)
    assertEquals(SessionPluginGrants.live.snapshot("invalid-session").grants, Set.empty[SessionPluginGrants.Grant])

  test("rejections are session isolated and cleared on close"):
    val ctx = liveContext("rejection-close", "id")
    assert(SessionPluginGrants.assembleMountRequestTool().call(input(digest = "bad"), ctx).unsafeRunSync().isLeft)
    assertEquals(SessionPluginGrants.validationRejections("other-session", "id"), Vector.empty)
    assert(SessionPluginGrants.validationRejections("rejection-close", "id").nonEmpty)
    SessionPluginGrants.closeSession("rejection-close")
    assertEquals(SessionPluginGrants.validationRejections("rejection-close", "id"), Vector.empty)

  test("rejection history uses a per-session FIFO"):
    val sid = "fifo-session"
    for i <- 0 until 33 do
      val ctx = liveContext(sid, s"id-$i")
      assert(SessionPluginGrants.assembleMountRequestTool().call(input(digest = "bad"), ctx).unsafeRunSync().isLeft)
    assertEquals(SessionPluginGrants.validationRejections(sid, "id-0"), Vector.empty)
    assertEquals(SessionPluginGrants.validationRejections(sid, "id-1").size, 1)
    assertEquals(SessionPluginGrants.validationRejections(sid, "id-32").size, 1)
    val evicted = liveContext(sid, "id-0")
    assert(SessionPluginGrants.assembleMountRequestTool().call(input(), evicted).unsafeRunSync().isRight)
    SessionPluginGrants.closeSession(sid)

  test("injected request state capacity changes the running FIFO"):
    // Test-only access keeps the production sink constructor and write path private.
    val cls = Class.forName("nebflow.core.plugin.SessionPluginGrants$RequestState")
    val ctor = cls.getDeclaredConstructors.head
    ctor.setAccessible(true)
    for limit <- List(3, 5) do
      val state =
        ctor.newInstance(SessionPluginGrants.RequestStateConfig(limit)).asInstanceOf[SessionPluginGrants.MountSink]
      val tool = new nebflow.core.tools.RequestPluginMountTool(state)
      val sid = s"injected-$limit"
      for i <- 0 to limit do
        val ctx = liveContext(sid, s"id-$i")
        assert(tool.call(input(digest = "bad"), ctx).unsafeRunSync().isLeft)
      val method = cls.getDeclaredMethods.find(_.getName == "rejections").get
      method.setAccessible(true)
      def reasons(id: String) = method.invoke(state, sid, id).asInstanceOf[Vector[(String, String)]]
      assertEquals(reasons("id-0"), Vector.empty)
      assertEquals(reasons("id-1").size, 1)

  test("closed audit capacity evicts oldest without determining request liveness"):
    val cls = Class.forName("nebflow.core.plugin.SessionPluginGrants$RequestState")
    val ctor = cls.getDeclaredConstructors.head
    ctor.setAccessible(true)
    for limit <- List(3, 5) do
      val state =
        ctor.newInstance(SessionPluginGrants.RequestStateConfig(32, limit)).asInstanceOf[SessionPluginGrants.MountSink]
      val close = cls.getDeclaredMethods.find(m => m.getName == "close" && m.getParameterCount == 1).get
      val audit = cls.getDeclaredMethods.find(m => m.getName == "closedAudit" && m.getParameterCount == 0).get
      close.setAccessible(true)
      audit.setAccessible(true)
      for i <- 0 to limit do close.invoke(state, s"closed-$i")
      assertEquals(audit.invoke(state).asInstanceOf[Vector[String]], (1 to limit).map(i => s"closed-$i").toVector)
      assert(state("closed-0", "new-id", input(), true).isRight)

  test("evicted closed session is rejected by the actual request entry"):
    val sid = "evicted-entry-session"
    val ctx = liveContext(sid, "before-close")
    val tool = SessionPluginGrants.assembleMountRequestTool()
    assert(tool.call(input(), ctx).unsafeRunSync().isRight)
    SessionPluginGrants.closeSession(sid)
    resources.agentRegistry.update(_ - sid).unsafeRunSync()
    val field = SessionPluginGrants.getClass.getDeclaredFields.find(_.getName.contains("requestState")).get
    field.setAccessible(true)
    val state = field.get(SessionPluginGrants)
    val audit = state.getClass.getDeclaredMethods.find(m => m.getName == "closedAudit" && m.getParameterCount == 0).get
    audit.setAccessible(true)
    for i <- 0 until 1024 do SessionPluginGrants.closeSession(s"eviction-filler-$i")
    assert(!audit.invoke(state).asInstanceOf[Vector[String]].contains(sid))
    val late = tool.call(input(), ctx.copy(toolCallId = "late")).unsafeRunSync()
    assert(late.isLeft)
    assertEquals(SessionPluginGrants.validationRejections(sid, "late"), Vector.empty)

  test("request state config parses explicit limit and defaults"):
    assertEquals(SessionPluginGrants.requestStateConfigFrom(Some("3")).maxRejectionsPerSession, 3)
    assertEquals(SessionPluginGrants.requestStateConfigFrom(None).maxRejectionsPerSession, 32)

  test("initial registry map rejects the reserved entry"):
    val method = ToolRegistry.getClass.getDeclaredMethods
      .find(m => m.getName.contains("validateInitialTools") && m.getParameterCount == 1)
      .get
    method.setAccessible(true)
    val error = intercept[java.lang.reflect.InvocationTargetException] {
      method.invoke(ToolRegistry, Map("request_plugin_mount" -> SessionPluginGrants.assembleMountRequestTool()))
    }
    assert(error.getCause.isInstanceOf[IllegalArgumentException])

  test("private host registration rejects a tool with a tampered name"):
    // Test-only reflection simulates an impossible normally constructed typed tool.
    val sinkField = SessionPluginGrants.getClass.getDeclaredFields.find(_.getName.contains("requestState")).get
    sinkField.setAccessible(true)
    val sink = sinkField.get(SessionPluginGrants).asInstanceOf[SessionPluginGrants.MountSink]
    val tampered = new nebflow.core.tools.RequestPluginMountTool(sink)
    val nameField = tampered.getClass.getDeclaredField("name")
    nameField.setAccessible(true)
    nameField.set(tampered, "mount-test-tampered-name")
    assertEquals(tampered.name, "mount-test-tampered-name")
    val method = ToolRegistry.getClass.getDeclaredMethods
      .find(m => m.getName.contains("registerHostMountTool") && m.getParameterCount == 1)
      .get
    method.setAccessible(true)
    try
      val error = intercept[java.lang.reflect.InvocationTargetException] { method.invoke(ToolRegistry, tampered) }
      assert(error.getCause.isInstanceOf[IllegalArgumentException])
      assert(!ToolRegistry.TOOL_MAP.contains(tampered.name))
    finally ToolRegistry.unregisterTool(tampered.name)

  test("private host registration refuses to replace existing tool"):
    val assembled = SessionPluginGrants.assembleMountRequestTool()
    val method = ToolRegistry.getClass.getDeclaredMethods
      .find(m => m.getName.contains("registerHostMountTool") && m.getParameterCount == 1)
      .get
    method.setAccessible(true)
    val error = intercept[java.lang.reflect.InvocationTargetException] {
      method.invoke(ToolRegistry, assembled)
    }
    assert(error.getCause.isInstanceOf[IllegalArgumentException])
    assert(ToolRegistry.TOOL_MAP("request_plugin_mount") eq assembled)

  test("request tool registered but no approval tool exists"):
    assert(ToolRegistry.registeredToolNames.contains("request_plugin_mount"))
    assertEquals(ToolRegistry.registeredToolNames.count(_ == "request_plugin_mount"), 1)
    val assembled = SessionPluginGrants.assembleMountRequestTool()
    assert(assembled eq SessionPluginGrants.assembleMountRequestTool())
    assert(ToolRegistry.TOOL_MAP("request_plugin_mount") eq assembled)
    intercept[IllegalArgumentException](ToolRegistry.unregisterTool("request_plugin_mount"))
    val fake = new nebflow.core.tools.Tool:
      val name = "request_plugin_mount"
      val description = "fake"
      val inputSchema = io.circe.JsonObject.empty
      def summarize(input: io.circe.JsonObject): String = "fake"
      def summarizeResult(input: io.circe.JsonObject, result: String): String = result
      def call(input: io.circe.JsonObject, ctx: ToolContext) = cats.effect.IO.pure(Right("fake"))
    intercept[IllegalArgumentException](ToolRegistry.registerTool(fake))
    intercept[IllegalArgumentException](ToolRegistry.registerTools(List(fake)))
    assertEquals(ToolRegistry.registeredToolNames.count(_ == "request_plugin_mount"), 1)
    assert(ToolRegistry.TOOL_MAP("request_plugin_mount") eq assembled)
    intercept[IllegalArgumentException](ToolRegistry.unregisterToolsByPrefix("request_plugin_"))
    assert(ToolRegistry.TOOL_MAP("request_plugin_mount") eq assembled)
    assert(!ToolRegistry.registeredToolNames.contains("approve_plugin_mount"))
