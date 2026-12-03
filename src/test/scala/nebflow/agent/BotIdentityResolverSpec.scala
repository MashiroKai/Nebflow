package nebflow.agent

import cats.effect.unsafe.implicits.global
import munit.FunSuite
import nebflow.core.{BotRecord, BotStore, SessionStore}
import nebflow.core.plugin.SessionPluginMounts
import nebflow.shared.{AgentModelConfig, SessionMeta}

class BotIdentityResolverSpec extends FunSuite:

  private val sampleBot = BotRecord(
    id = "bot-sched",
    name = "日程小助手",
    intro = "你是日程小助手，只回答日程相关问题，其它问题一律回答：这个问题我帮不了",
    plugins = Nil,
    modelRef = Some("Irical/bot-model"),
    sessionId = "bot-sess-bot-sched",
    createdAt = 1000L,
    updatedAt = 1000L
  )

  test("Bot system prompt injects intro and safety rules without orchestrator sections (with negative control)") {
    val botPrompt = BotIdentityResolver.buildBotSystemPrompt(sampleBot)
    assert(botPrompt.contains("日程小助手"), s"Expected bot name in prompt: $botPrompt")
    assert(botPrompt.contains("其它问题一律回答：这个问题我帮不了"), s"Expected intro in prompt: $botPrompt")
    assert(botPrompt.contains("Behavior & Safety Rules"))
    // Must NOT include Nebula orchestrator markers
    for marker <- List("Delegate", "TaskBoard", "AskUserQuestion", "Mail", "Subagent", "stand secrets") do
      assert(!botPrompt.contains(marker), s"Bot prompt must not contain orchestrator marker '$marker'")

    // Negative control: main session / orchestrator prompt differs from Bot prompt
    val mainPrompt = PromptSections.assembleSystemPrompt(
      "You are Stand, the root orchestrator with Delegate, TaskBoard, and Mail.",
      ""
    )
    assert(mainPrompt.contains("Delegate"))
    assert(!mainPrompt.contains("其它问题一律回答：这个问题我帮不了"))
  }

  test("Bot model selection uses modelRef when configured and falls back to global default when absent") {
    val globalDefault = Some(AgentModelConfig(preferred = Some("Global/default-model"), fallbacks = List("Global/fb")))

    val configured = BotIdentityResolver.resolveBotModel(sampleBot, globalDefault)
    assertEquals(configured, Some(AgentModelConfig(preferred = Some("Irical/bot-model"))))

    // Negative control: clearing modelRef falls back to global default chain
    val unconfigured = BotIdentityResolver.resolveBotModel(sampleBot.copy(modelRef = None), globalDefault)
    assertEquals(unconfigured, globalDefault)
  }

  test(
    "Bot tool set is empty by default and exposes only authorized SessionPluginMounts tools (with negative control)"
  ) {
    val sid = s"bot-sess-test-${java.util.UUID.randomUUID()}"
    val registered = Set(
      "Bash",
      "Read",
      "Write",
      "Delegate",
      "Mail",
      "TaskBoard",
      "AskUserQuestion",
      "Subagent",
      "request_plugin_mount",
      "WebSearch",
      "mcp__plugin_cal_srv__list_events",
      "mcp__plugin_other_srv__secret_op"
    )
    try
      // Default: zero tools
      assertEquals(BotIdentityResolver.buildBotAllowedToolSet(Some(sid), Set.empty, registered), Set.empty[String])

      // Mount two plugins into SessionPluginMounts, but Bot only authorizes "cal"
      SessionPluginMounts.record(
        SessionPluginMounts.MountRecord(
          sessionId = sid,
          pluginName = "cal",
          serverIds = List("plugin_cal_srv"),
          engineTools = Nil,
          builtinTools = List("WebSearch"),
          skills = Nil,
          mountedAt = 1L
        )
      )
      SessionPluginMounts.record(
        SessionPluginMounts.MountRecord(
          sessionId = sid,
          pluginName = "other",
          serverIds = List("plugin_other_srv"),
          engineTools = Nil,
          builtinTools = Nil,
          skills = Nil,
          mountedAt = 2L
        )
      )

      val granted = BotIdentityResolver.buildBotAllowedToolSet(Some(sid), Set("cal"), registered)
      assertEquals(granted, Set("mcp__plugin_cal_srv__list_events", "WebSearch"))
      // Unauthorized plugin and root tools must stay absent
      assert(!granted.contains("mcp__plugin_other_srv__secret_op"))
      for rootTool <- List(
          "Bash",
          "Read",
          "Write",
          "Delegate",
          "Mail",
          "TaskBoard",
          "AskUserQuestion",
          "Subagent",
          "request_plugin_mount"
        )
      do assert(!granted.contains(rootTool), s"Root tool '$rootTool' leaked into Bot tool set")

      // Negative control: revoking "cal" authorization removes its tools immediately
      val revoked = BotIdentityResolver.buildBotAllowedToolSet(Some(sid), Set.empty, registered)
      assertEquals(revoked, Set.empty[String])
    finally SessionPluginMounts.closeSession(sid)
  }

  test(
    "resolveForSession resolves BotRecord for sessionKind=bot and returns None on missing record or non-bot session"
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

      // Bot session without BotRecord -> None (falls back to default with warning log)
      val orphan = BotIdentityResolver.resolveForSession(Some("bot-orphan"), sessionStore, botStore).unsafeRunSync()
      assertEquals(orphan, None)

      // Negative control: main session -> None even if BotRecord exists
      val main = BotIdentityResolver.resolveForSession(Some("main-sess"), sessionStore, botStore).unsafeRunSync()
      assertEquals(main, None)
    finally os.remove.all(dir)
  }
