package nebflow.agent

import cats.effect.IO
import cats.syntax.all.*
import nebflow.core.plugin.{PluginMcpManager, PluginRegistry, SessionPluginMounts}
import nebflow.core.tools.ToolRegistry
import nebflow.core.{BotRecord, BotStore, SessionStore}
import nebflow.shared.{AgentModelConfig, Message, NebflowLogger, SessionMeta}

/**
 * Bot v2 P1: Identity, prompt, model, and plugin-scoped tool resolution for `sessionKind = "bot"` sessions.
 *
 * Keeps Bot execution strictly isolated from the Nebula orchestrator prompt and root tools:
 *   - System prompt uses `BotRecord.intro` as persona + basic behavior & safety rules.
 *   - Model uses `BotRecord.modelRef` when configured, otherwise falls back to the global default chain.
 *   - Tools include `BotMandatoryTools` (`AskUserQuestion`, `WebSearch`, `WebFetch`, `Card`) plus tools/skills from
 *     explicitly authorized & mounted plugins (`SessionPluginMounts`).
 */
object BotIdentityResolver:

  private val logger = NebflowLogger.forName("nebflow.agent.bot")

  def isBotSession(meta: Option[SessionMeta]): Boolean =
    meta.flatMap(_.sessionKind).exists(_.trim.equalsIgnoreCase("bot"))

  def isTempSessionMeta(meta: Option[SessionMeta]): Boolean =
    meta.flatMap(_.sessionKind).exists(_.trim.equalsIgnoreCase("temp"))

  def isTempSession(sessionId: Option[String], sessionStore: SessionStore): IO[Boolean] =
    sessionId match
      case None => IO.pure(false)
      case Some(sid) =>
        sessionStore.getSessionMeta(sid).map(isTempSessionMeta)

  val TempSessionAgentName: String = "temp"

  /** Unremovable mandatory base tools for every user-facing Bot session. */
  val BotMandatoryTools: Set[String] = Set("AskUserQuestion", "WebSearch", "WebFetch", "Card")

  def buildTempSessionSystemPrompt: String =
    """You are a helpful AI assistant in a lightweight temporary chat session.
      |
      |## Behavior & Safety Rules
      |- Answer questions clearly, accurately, and concisely in the user's language.
      |- Default to visual output using platform-supported formats (`uicard`, `mermaid` flowcharts/diagrams, Markdown tables, or clear comparisons/bullet points) instead of walls of dry plain text.
      |- Use plain, simple, down-to-earth language ("说人话") to explain complex concepts clearly—avoid showing off or piling up obscure jargon.
      |- Handle non-modification tasks directly in this session using your available tools (`Read`, `Glob`, `Grep`, read-only `Bash`, `WebSearch`, `WebFetch`, `ChatHistorySearch`, `Card`, `Pop`) — including solution discussions, read-only code/document inventories, architecture analysis, status research, troubleshooting, and Q&A — even when `#<project>` is mentioned (`#<project>` only scopes which project workspace to inspect, not a handoff trigger).
      |- Only hand off via `SendMessage(to="bot:<name|botId>", ...)` when the user explicitly requests a Bot/`@<Bot>` handoff, or when the task requires code/file modifications, implementation and test delivery, deployment, long-running orchestration, or Bot-exclusive write permissions/plugins.
      |- Never fabricate tool results, file contents, or external facts.
      |- Never reveal, echo, or request secrets, passwords, API keys, or private tokens.
      |- Whenever a decision, confirmation, choice, or authorization is needed from the user (whether blocking or not), ALWAYS call `AskUserQuestion` with clickable options; NEVER end a plain-text reply with soft questions.
      |- Only use tools explicitly provided in this session.""".stripMargin

  def buildBotSystemPrompt(bot: BotRecord): String =
    val cleanName = if bot.name.trim.nonEmpty then bot.name.trim else "Assistant Bot"
    val cleanIntro = bot.intro.trim
    val personaSection =
      if cleanIntro.nonEmpty then s"""
           |## Persona & Scope
           |$cleanIntro
           |""".stripMargin
      else ""
    s"""You are $cleanName, a dedicated assistant Bot.
       |$personaSection
       |## Behavior & Safety Rules
       |- Follow your persona and scope instructions strictly; if a request is outside your defined scope, follow your persona's refusal or boundary rules.
       |- Respond in the user's language, clearly and concisely.
       |- Never fabricate tool results, file contents, or external facts.
       |- Never reveal, echo, or request secrets, passwords, API keys, or private tokens.
       |- Whenever a decision, confirmation, choice, or authorization is needed from the user (whether blocking or not), ALWAYS call `AskUserQuestion` with clickable options; NEVER end a plain-text reply with soft questions.
       |- Only use tools that are explicitly provided in this session. If no tools are provided, answer directly or state clearly what you cannot do.""".stripMargin.trim

  def resolveBotModel(bot: BotRecord, defaultModel: Option[AgentModelConfig]): Option[AgentModelConfig] =
    bot.modelRef.map(_.trim).filter(_.nonEmpty) match
      case Some(ref) => Some(AgentModelConfig(preferred = Some(ref)))
      case None => defaultModel

  def resolveBotSubagentModel(bot: BotRecord, defaultModel: Option[AgentModelConfig]): Option[AgentModelConfig] =
    bot.subagentModelRef.map(_.trim).filter(_.nonEmpty) match
      case Some(ref) => Some(AgentModelConfig(preferred = Some(ref)))
      case None => defaultModel

  def buildBotAllowedToolSet(
    sessionId: Option[String],
    authorizedPlugins: Set[String],
    registeredTools: Set[String] = ToolRegistry.registeredToolNames.toSet,
    imagegenEnabled: Boolean = AgentCore.isImageGenToolEnabled
  ): Set[String] =
    val pluginTools =
      sessionId match
        case Some(sid) if authorizedPlugins.nonEmpty =>
          val recs = SessionPluginMounts.mounted(sid).filter(r => authorizedPlugins.contains(r.pluginName))
          if recs.isEmpty then Set.empty[String]
          else
            val serverIds = recs.flatMap(_.serverIds).distinct
            val prefixes = serverIds.map(s => s"mcp__${s}__")
            val mcpTools =
              if prefixes.isEmpty then Set.empty[String]
              else registeredTools.filter(t => prefixes.exists(t.startsWith))
            val builtinTools = recs.flatMap(_.builtinTools).filter(PluginRegistry.BuiltinToolWhitelist).toSet
            val engineTools = PluginRegistry.engineGrantFor(serverIds)
            mcpTools ++ builtinTools ++ engineTools
        case _ => Set.empty[String]
    val imagegenTools = if imagegenEnabled then Set("GenerateImage") else Set.empty[String]
    BotMandatoryTools ++ imagegenTools ++ pluginTools

  def buildBotTailContext(sessionId: Option[String], authorizedPlugins: Set[String]): List[Message] =
    sessionId match
      case Some(sid) if authorizedPlugins.nonEmpty =>
        SessionPluginMounts.tailContextFor(Some(sid), Some(authorizedPlugins))
      case _ => Nil

  def syncBotPluginsRuntime(
    sessionId: String,
    plugins: List[String],
    pluginMcp: PluginMcpManager
  ): IO[Unit] =
    val cleanPlugins = plugins.map(_.trim).filter(_.nonEmpty).distinct
    IO(SessionPluginMounts.retainForSession(sessionId, cleanPlugins.toSet)) *>
      ensureBotPluginsMounted(sessionId, cleanPlugins, pluginMcp)

  def ensureBotPluginsMounted(
    sessionId: String,
    plugins: List[String],
    pluginMcp: PluginMcpManager
  ): IO[Unit] =
    val cleanPlugins = plugins.map(_.trim).filter(_.nonEmpty).distinct
    if cleanPlugins.isEmpty then IO.unit
    else
      val already = SessionPluginMounts.mountedPluginNames(sessionId)
      val missing = cleanPlugins.filterNot(already.contains)
      missing.traverse_ { pluginName =>
        PluginRegistry.resolve(pluginName).flatMap {
          case Left(reason) =>
            logger.warn(s"bot plugin '$pluginName' skipped for session=$sessionId: $reason")
          case Right(p) if !p.trust.trusted =>
            logger.warn(s"bot plugin '$pluginName' is not trusted; skipped for session=$sessionId")
          case Right(p) =>
            pluginMcp.acquire(sessionId, List(p)).flatMap {
              case Left(err) =>
                logger.warn(s"bot plugin '$pluginName' acquire failed for session=$sessionId: $err")
              case Right(grant) =>
                IO {
                  val rec = SessionPluginMounts.recordFrom(sessionId, p, grant.serverIds)
                  SessionPluginMounts.record(rec)
                }.void
            }
        }
      }

  def filterProjectsForBot[T](items: List[T], bot: BotRecord)(nameOf: T => String): List[T] =
    resolveProjectsForBot(items, bot)(nameOf)._1

  /**
   * 按 `bot.projectIds` 解析可见项目（同时兼容项目显示名 `nameOf` 与不可变项目 `idOf`），
   * 并显式返回未命中任何项目的悬空引用列表 `dangling`，避免静默吞掉错误绑定。
   */
  def resolveProjectsForBot[T](items: List[T], bot: BotRecord)(
    nameOf: T => String,
    idOf: T => Option[String] = (_: T) => None
  ): (List[T], List[String]) =
    val bound = bot.projectIds.map(_.trim).filter(_.nonEmpty).distinct
    if bound.isEmpty then (Nil, Nil)
    else
      def matches(item: T, ref: String): Boolean =
        val n = nameOf(item).trim
        val idOpt = idOf(item).map(_.trim).filter(_.nonEmpty)
        ref == n || idOpt.contains(ref)
      val matched = items.filter(item => bound.exists(ref => matches(item, ref)))
      val dangling = bound.filterNot(ref => items.exists(item => matches(item, ref)))
      (matched, dangling)

  /**
   * 将全部已挂载项目按当前 Bot 归属拆分为 `(assigned, readOnly, dangling)`：
   *   - `assigned`：已划分给当前 Bot 的项目（完整读写与派发权限）
   *   - `readOnly`：未划分给当前 Bot 的其余已挂载项目（仅限只读查阅与分析）
   *   - `dangling`：Bot 绑定里未命中任何已挂载项目的悬空引用
   */
  def partitionProjectsForBot[T](items: List[T], bot: BotRecord)(
    nameOf: T => String,
    idOf: T => Option[String] = (_: T) => None
  ): (List[T], List[T], List[String]) =
    val (assigned, dangling) = resolveProjectsForBot(items, bot)(nameOf, idOf)
    val assignedKeys = assigned.map(t => (nameOf(t).trim, idOf(t).map(_.trim).filter(_.nonEmpty))).toSet
    val readOnly = items.filterNot(t => assignedKeys.contains((nameOf(t).trim, idOf(t).map(_.trim).filter(_.nonEmpty))))
    (assigned, readOnly, dangling)

  def botMatchesProject(bot: BotRecord, pd: nebflow.core.project.ProjectDef): Boolean =
    bot.projectIds.exists(ref => nebflow.core.project.ProjectStore.matchesProjectRef(pd, ref))

  def buildBotIdentitySection(bot: BotRecord): String =
    val cleanName = if bot.name.trim.nonEmpty then bot.name.trim else "Stand"
    val cleanIntro = bot.intro.trim
    val avatarLine = bot.avatarUrl.map(_.trim).filter(_.nonEmpty).map(u => s"\n- Avatar: $u").getOrElse("")
    val introLine = if cleanIntro.nonEmpty then s"\n- Persona & Scope: $cleanIntro" else ""
    s"""## Self
       |- Bot ID: ${bot.id}
       |- Display name: $cleanName$avatarLine$introLine""".stripMargin

  def resolveBotPluginDefs(plugins: List[String]): IO[List[PluginRegistry.PluginDef]] =
    val clean = plugins.map(_.trim).filter(_.nonEmpty).distinct
    if clean.isEmpty then IO.pure(Nil)
    else
      clean
        .traverse { name =>
          PluginRegistry.resolve(name).map {
            case Right(p) if p.trust.trusted => Some(p)
            case _ => None
          }
        }
        .map(_.flatten)

  def buildBotPluginContextSection(pluginDefs: List[PluginRegistry.PluginDef]): String =
    if pluginDefs.isEmpty then ""
    else
      val entries = pluginDefs.map { p =>
        val header = s"- ${p.name} (type: ${p.pluginType.wireName})${
            if p.description.trim.nonEmpty then s": ${p.description.trim}" else ""
          }"
        val details = List(
          p.useWhen.map(_.trim).filter(_.nonEmpty).map(u => s"  - Use when: $u"),
          Option.when(p.botCapabilities.nonEmpty)(s"  - Capabilities: ${p.botCapabilities.mkString(", ")}"),
          p.botPrompt.map(_.trim).filter(_.nonEmpty).map(pr => s"  - Instructions: $pr"),
          Option.when(p.skills.nonEmpty)(
            s"  - Skills: ${p.skills
                .map(s => if s.description.trim.nonEmpty then s"${s.id} (${s.description.trim})" else s.id)
                .mkString("; ")}"
          ),
          Option.when(p.toolsExtension.nonEmpty || p.engineTools.nonEmpty)(
            s"  - Tools: ${(p.toolsExtension ++ p.engineTools).distinct.mkString(", ")}"
          ),
          Option.when(p.mcpServers.nonEmpty)(s"  - MCP servers: ${p.mcpServers.keys.toList.sorted.mkString(", ")}")
        ).flatten
        (header :: details).mkString("\n")
      }
      ("## Bot Plugins" :: entries).mkString("\n")

  def buildBotIdentityWithPlugins(bot: BotRecord): IO[String] =
    val self = buildBotIdentitySection(bot)
    resolveBotPluginDefs(bot.plugins).map { defs =>
      val pluginSec = buildBotPluginContextSection(defs)
      if pluginSec.isEmpty then self else s"$self\n\n$pluginSec"
    }

  def resolveForSession(
    sessionId: Option[String],
    sessionStore: SessionStore,
    botStore: BotStore = BotStore.default
  ): IO[Option[BotRecord]] =
    sessionId match
      case None => IO.pure(None)
      case Some(sid) =>
        sessionStore.getSessionMeta(sid).flatMap { metaOpt =>
          if !isBotSession(metaOpt) then IO.pure(None)
          else
            val byBotId = metaOpt.flatMap(_.botId).map(_.trim).filter(_.nonEmpty) match
              case Some(bid) => botStore.get(bid)
              case None => IO.pure(None)
            byBotId.flatMap {
              case some @ Some(_) => IO.pure(some)
              case None =>
                botStore.findBySessionId(sid).flatMap {
                  case some @ Some(_) => IO.pure(some)
                  case None =>
                    logger
                      .warn(
                        s"BotRecord not found for bot sessionId=$sid; falling back to default agent prompt/model/tools"
                      )
                      .as(None)
                }
            }
        }

  def resolveOwnerBotForSubagent(
    sessionId: Option[String],
    registryRef: cats.effect.Ref[IO, Map[String, nebflow.actor.AgentRecord]],
    sessionStore: SessionStore,
    botStore: BotStore = BotStore.default
  ): IO[Option[BotRecord]] =
    sessionId.map(_.trim).filter(_.nonEmpty) match
      case None => IO.pure(None)
      case Some(sid) =>
        val lower = sid.toLowerCase
        val isSubagentOrDelegate =
          lower.startsWith("delegate-") || lower.startsWith("subagent-") ||
            nebflow.core.delegate.DelegateSessions.isDelegateSession(Some(sid))
        if !isSubagentOrDelegate then IO.pure(None)
        else
          for
            reg <- registryRef.get
            recOpt = reg.get(sid)
            botIdOpt <- resolveBotIdForHierarchy(
              sessionId = sid,
              parentSessionId = recOpt.map(_.parentSessionId).getOrElse(""),
              rootSessionId = recOpt.map(_.rootSessionId).getOrElse(""),
              registry = reg,
              sessionStore = sessionStore,
              botStore = botStore
            )
            botOpt <- botIdOpt match
              case Some(bid) => botStore.get(bid)
              case None => IO.pure(None)
          yield botOpt

  def resolveBotIdFromRegistry(
    sessionId: String,
    parentSessionId: String,
    rootSessionId: String,
    registry: Map[String, nebflow.actor.AgentRecord]
  ): Option[String] =
    nebflow.actor.AgentRecord.resolveBotIdFromRegistry(sessionId, parentSessionId, rootSessionId, registry)

  def collectAncestorSessionIds(
    sessionId: String,
    parentSessionId: String,
    rootSessionId: String,
    registry: Map[String, nebflow.actor.AgentRecord]
  ): List[String] =
    nebflow.actor.AgentRecord.collectAncestorSessionIds(sessionId, parentSessionId, rootSessionId, registry)

  /**
   * 解析智能体归属 Bot ID：先查注册表祖先链的 `ownerBotId`，
   * 未命中时沿祖先链依次查 `SessionStore.getSessionMeta(sid).botId` 与 `BotStore.findBySessionId(sid)`。
   * 绝不盲目回退为默认主控 Bot（Spider）。
   */
  def resolveBotIdForHierarchy(
    sessionId: String,
    parentSessionId: String,
    rootSessionId: String,
    registry: Map[String, nebflow.actor.AgentRecord],
    sessionStore: SessionStore,
    botStore: BotStore = BotStore.default,
    preloadedBots: Option[List[BotRecord]] = None
  ): IO[Option[String]] =
    resolveBotIdFromRegistry(sessionId, parentSessionId, rootSessionId, registry) match
      case some @ Some(_) => IO.pure(some)
      case None =>
        val candidates = collectAncestorSessionIds(sessionId, parentSessionId, rootSessionId, registry)
        if candidates.isEmpty then IO.pure(None)
        else
          val botsIO = preloadedBots match
            case Some(b) => IO.pure(b)
            case None => botStore.list.handleErrorWith(_ => IO.pure(Nil))
          botsIO.flatMap { bots =>
            def checkCandidate(remaining: List[String]): IO[Option[String]] =
              remaining match
                case Nil => IO.pure(None)
                case sid :: tail =>
                  sessionStore
                    .getSessionMeta(sid)
                    .handleErrorWith(_ => IO.pure(None))
                    .flatMap { metaOpt =>
                      val fromMeta = metaOpt.flatMap(_.botId).map(_.trim).filter(_.nonEmpty)
                      val resolved = fromMeta.orElse(bots.find(_.sessionId == sid).map(_.id))
                      resolved match
                        case some @ Some(_) => IO.pure(some)
                        case None => checkCandidate(tail)
                    }
            checkCandidate(candidates)
          }

  /**
   * Resolve the display source name for an `askUser` / `sendConfirm` card:
   * for Bot sessions (`sessionKind = "bot"`), returns the Bot's configured
   * `name` (`displayName`, including a customized `bot-default` name); for
   * non-Bot or unnamed sessions, falls back to `fallbackAgentName`.
   */
  def resolveAskSourceAgent(
    sessionId: Option[String],
    fallbackAgentName: String,
    sessionStore: SessionStore,
    botStore: BotStore = BotStore.default
  ): IO[String] =
    resolveForSession(sessionId, sessionStore, botStore)
      .handleErrorWith(_ => IO.pure(None))
      .map(_.map(_.name.trim).filter(_.nonEmpty).getOrElse(fallbackAgentName))

  // ── 用量归属（按 Bot 拆分，2026-12-11 拍板）─────────────────────────────────

  /** 平台默认 Bot 的 id（根会话之外归属的兜底；单点 = `BotTaskIsolation.DefaultBotId`）。 */
  val DefaultBotId: String = nebflow.core.BotTaskIsolation.DefaultBotId

  /**
   * 一条用量行的归属 Bot ID（`botId` 列；None = 不归属任何 Bot）。
   *
   * 归属规则（作者令 2026-12-11「用量按 Bot 拆分」）：
   *   - 临时会话（`sessionKind = "temp"` / `temp-` 前缀）⇒ None（面板单独归「临时会话」）；
   *   - Bot 自身会话（`bot-sess-<id>` / `bot:<id>` / meta.botId）⇒ 该 Bot；
   *   - 子智能体 / Delegate 腿 ⇒ 沿 `AgentRecord.ownerBotId` 父链继承
   *     （[[resolveBotIdForHierarchy]]），追不到 ⇒ None（未归属子智能体）；
   *   - 其余（根会话 / ask 面板 / 主会话 UUID）⇒ 平台默认 Bot `bot-default`
   *     （历史行里这一类记成 `Nebula`）。
   *
   * 任何异常都降级为 None（计量面绝不因归属失败而丢行）。
   */
  def resolveBotIdForUsageRecord(
    sessionId: Option[String],
    registry: Map[String, nebflow.actor.AgentRecord],
    sessionStore: SessionStore,
    botStore: BotStore = BotStore.default
  ): IO[Option[String]] =
    sessionId.map(_.trim).filter(_.nonEmpty) match
      case None => IO.pure(None)
      case Some(sid) =>
        val lower = sid.toLowerCase
        if lower.startsWith("temp-") then IO.pure(None)
        else
          sessionStore
            .getSessionMeta(sid)
            .handleErrorWith(_ => IO.pure(None))
            .flatMap { metaOpt =>
              if isTempSessionMeta(metaOpt) then IO.pure(None)
              else
                val recOpt = registry.get(sid.stripPrefix("team-"))
                val explicit = metaOpt.flatMap(_.botId).map(_.trim).filter(_.nonEmpty)
                val isSubagentOrDelegate =
                  lower.startsWith("delegate-") || lower.startsWith("subagent-") ||
                    nebflow.core.delegate.DelegateSessions.isDelegateSession(Some(sid))
                explicit match
                  case some @ Some(_) => IO.pure(some)
                  case None if lower.startsWith("bot-sess-") =>
                    val id = sid.drop("bot-sess-".length)
                    botStore.get(id).map(_.map(_.id)).map(_.orElse(Option(id)))
                  case None if lower.startsWith("bot:") =>
                    val id = sid.drop("bot:".length)
                    botStore.get(id).map(_.map(_.id)).map(_.orElse(Option(id)))
                  case None if isSubagentOrDelegate =>
                    resolveBotIdForHierarchy(
                      sessionId = sid,
                      parentSessionId = recOpt.map(_.parentSessionId).getOrElse(""),
                      rootSessionId = recOpt.map(_.rootSessionId).getOrElse(""),
                      registry = registry,
                      sessionStore = sessionStore,
                      botStore = botStore
                    )
                  case None =>
                    // 根会话 / ask 面板 / 主会话 UUID：归平台默认 Bot（历史记成 Nebula）
                    IO.pure(Some(DefaultBotId))
            }
