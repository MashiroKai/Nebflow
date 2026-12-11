package nebflow.agent

import cats.effect.unsafe.implicits.global
import munit.FunSuite
import nebflow.core.{BotRecord, BotStore, SessionStore}
import nebflow.core.project.ProjectDef
import nebflow.shared.AgentModelConfig

class BotIdentityResolverSpec extends FunSuite:

  private val sampleBot = BotRecord(
    id = "bot-sched",
    name = "日程小助手",
    intro = "你是日程小助手，负责管理日程与相关项目",
    plugins = Nil,
    modelRef = Some("Irical/bot-model"),
    sessionId = "bot-sess-bot-sched",
    createdAt = 1000L,
    updatedAt = 1000L,
    isDefault = false,
    avatarUrl = Some("/api/bots/bot-sched/avatar"),
    projectIds = List("proj-alpha", "proj-beta")
  )

  test("Bot identity section renders display name, avatarUrl, and intro for unified PromptSections") {
    val section = BotIdentityResolver.buildBotIdentitySection(sampleBot)
    assert(section.contains("## Self"))
    assert(section.contains("bot-sched"))
    assert(section.contains("日程小助手"))
    assert(section.contains("/api/bots/bot-sched/avatar"))
    assert(section.contains("你是日程小助手，负责管理日程与相关项目"))
  }

  test("Bot model selection uses modelRef when configured and falls back to global default when absent") {
    val globalDefault = Some(AgentModelConfig(preferred = Some("Global/default-model"), fallbacks = List("Global/fb")))

    val configured = BotIdentityResolver.resolveBotModel(sampleBot, globalDefault)
    assertEquals(configured, Some(AgentModelConfig(preferred = Some("Irical/bot-model"))))

    val unconfigured = BotIdentityResolver.resolveBotModel(sampleBot.copy(modelRef = None), globalDefault)
    assertEquals(unconfigured, globalDefault)
  }

  test("filterProjectsForBot enforces M:N binding and excludes unbound projects") {
    val p1 = ProjectDef(name = "proj-alpha", workspace = "/tmp/a", agentFile = "agent.md", createdAt = 1L)
    val p2 = ProjectDef(name = "proj-beta", workspace = "/tmp/b", agentFile = "agent.md", createdAt = 2L)
    val p3 = ProjectDef(name = "proj-gamma", workspace = "/tmp/c", agentFile = "agent.md", createdAt = 3L)
    val all = List(p1, p2, p3)

    val botA = sampleBot.copy(id = "bot-a", projectIds = List("proj-alpha", "proj-beta"))
    val botB = sampleBot.copy(id = "bot-b", projectIds = List("proj-beta"))
    val botEmpty = sampleBot.copy(id = "bot-empty", projectIds = Nil)

    assertEquals(
      BotIdentityResolver.filterProjectsForBot(all, botA)(_.name).map(_.name),
      List("proj-alpha", "proj-beta")
    )
    assertEquals(BotIdentityResolver.filterProjectsForBot(all, botB)(_.name).map(_.name), List("proj-beta"))
    assertEquals(BotIdentityResolver.filterProjectsForBot(all, botEmpty)(_.name), Nil)
  }

  test(
    "resolveForSession resolves BotRecord for sessionKind=bot (via botId or sessionId) and returns None for non-bot session"
  ) {
    val dir = os.temp.dir()
    try
      val sessionStore = new SessionStore(dir / "sessions", dir / "tasks")
      val botStore = new BotStore(dir / "bots.json")
      val bot =
        botStore.create(name = "Helper", intro = "Helps", sessionId = Some("bot-sess-1")).unsafeRunSync().toOption.get

      sessionStore.getOrCreateSession(bot.sessionId, bot.name, sessionKind = Some("bot")).unsafeRunSync()
      sessionStore.getOrCreateSession("main-sess", "Main", sessionKind = None).unsafeRunSync()
      sessionStore.getOrCreateSession("bot-orphan", "Orphan", sessionKind = Some("bot")).unsafeRunSync()

      // Bot session with record -> Some(bot)
      val found = BotIdentityResolver.resolveForSession(Some(bot.sessionId), sessionStore, botStore).unsafeRunSync()
      assertEquals(found.map(_.id), Some(bot.id))

      // Promoted session with explicit botId -> Some(bot)
      sessionStore.promoteToBotSession("main-sess", bot.id).unsafeRunSync()
      val promoted = BotIdentityResolver.resolveForSession(Some("main-sess"), sessionStore, botStore).unsafeRunSync()
      assertEquals(promoted.map(_.id), Some(bot.id))

      // Bot session without BotRecord -> None
      val orphan = BotIdentityResolver.resolveForSession(Some("bot-orphan"), sessionStore, botStore).unsafeRunSync()
      assertEquals(orphan, None)
    finally os.remove.all(dir)
  }

  test(
    "buildBotAllowedToolSet always includes AskUserQuestion, WebSearch, WebFetch, Card even with empty plugins or no sessionId"
  ) {
    val expectedMandatory = Set("AskUserQuestion", "WebSearch", "WebFetch", "Card")
    assertEquals(BotIdentityResolver.BotMandatoryTools, expectedMandatory)

    val noSessionTools = BotIdentityResolver.buildBotAllowedToolSet(None, Set.empty)
    val emptyPluginTools = BotIdentityResolver.buildBotAllowedToolSet(Some("bot-sess-empty"), Set.empty)
    val unmountedPluginTools =
      BotIdentityResolver.buildBotAllowedToolSet(Some("bot-sess-unmounted"), Set("nonexistent-plugin"))

    List(noSessionTools, emptyPluginTools, unmountedPluginTools).foreach { tools =>
      expectedMandatory.foreach { req =>
        assert(tools.contains(req), s"expected mandatory tool '$req' in $tools")
      }
      Set("Pop", "Task", "Delegate", "Mail", "Project", "AgentControl").foreach { orch =>
        assert(
          !tools.contains(orch),
          s"orchestration tool '$orch' must not leak into BotMandatoryTools/buildBotAllowedToolSet"
        )
      }
    }

    val registeredNames = nebflow.core.tools.ToolRegistry.ALL_TOOLS.map(_.name).toSet
    assert(registeredNames.contains("WebSearch"), "ToolRegistry.ALL_TOOLS must contain WebSearch")
    assert(registeredNames.contains("WebFetch"), "ToolRegistry.ALL_TOOLS must contain WebFetch")

    assert(BotIdentityResolver.buildBotSystemPrompt(sampleBot).contains("AskUserQuestion"))
    val tempPrompt = BotIdentityResolver.buildTempSessionSystemPrompt
    assert(tempPrompt.contains("AskUserQuestion"))
    assert(tempPrompt.contains("SendMessage"))
    assert(!tempPrompt.contains("HandoffToBot"))
    assert(tempPrompt.contains("non-modification tasks"))
    assert(tempPrompt.contains("#<project>"))
    assert(!tempPrompt.contains("prioritize handing it off"))
    assert(tempPrompt.contains("uicard"))
    assert(tempPrompt.contains("mermaid"))
    assert(tempPrompt.contains("Markdown tables"))
    assert(tempPrompt.contains("plain, simple"))
    assert(tempPrompt.contains("说人话"))
  }

  test("buildBotAllowedToolSet includes GenerateImage when imagegenEnabled=true and omits it when false") {
    val enabled = BotIdentityResolver.buildBotAllowedToolSet(Some("bot-sess-1"), Set.empty, imagegenEnabled = true)
    val disabled = BotIdentityResolver.buildBotAllowedToolSet(Some("bot-sess-1"), Set.empty, imagegenEnabled = false)
    assert(enabled.contains("GenerateImage"), s"expected GenerateImage when enabled, got: $enabled")
    assert(!disabled.contains("GenerateImage"), s"expected no GenerateImage when disabled, got: $disabled")
  }

  test("partitionProjectsForBot splits assigned projects, unassigned read-only projects, and dangling refs") {
    val bot = BotRecord(
      id = "bot-partial",
      name = "PartialBot",
      sessionId = "bot-sess-partial",
      createdAt = 1L,
      updatedAt = 1L,
      projectIds = List("proj-a", "proj-b-id", "proj-missing")
    )
    val all = List(
      ("proj-a", Some("id-a")),
      ("proj-b", Some("proj-b-id")),
      ("proj-c", Some("id-c")),
      ("proj-d", Some("id-d"))
    )
    val (assigned, readOnly, dangling) = BotIdentityResolver.partitionProjectsForBot(all, bot)(_._1, _._2)
    assertEquals(assigned.map(_._1), List("proj-a", "proj-b"))
    assertEquals(readOnly.map(_._1), List("proj-c", "proj-d"))
    assertEquals(dangling, List("proj-missing"))

    val unbound = BotRecord(
      id = "bot-unbound",
      name = "UnboundBot",
      sessionId = "bot-sess-unbound",
      createdAt = 1L,
      updatedAt = 1L,
      projectIds = Nil
    )
    val (uAssigned, uReadOnly, uDangling) = BotIdentityResolver.partitionProjectsForBot(all, unbound)(_._1, _._2)
    assertEquals(uAssigned, Nil)
    assertEquals(uReadOnly.map(_._1), List("proj-a", "proj-b", "proj-c", "proj-d"))
    assertEquals(uDangling, Nil)
  }
