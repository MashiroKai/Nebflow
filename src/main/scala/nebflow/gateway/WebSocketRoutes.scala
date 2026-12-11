package nebflow.gateway

import cats.effect.std.{Dispatcher, Queue}
import cats.effect.{Deferred, IO, Ref}
import cats.syntax.all.*
import fs2.{Pipe, Stream}
import io.circe.parser.parse
import io.circe.syntax.*
import io.circe.{Json, JsonObject}
import nebflow.actor.{ActorSystem as RootActorSystem, *}
import nebflow.agent.*
import nebflow.core.*
import nebflow.core.entity.EntityLoader
import nebflow.core.mcp.McpManager
import nebflow.core.project.{CancelSource as ChainCancelSource, *}
import nebflow.core.schedule.FreezeSchedule.given
import nebflow.core.skill.SkillService
import nebflow.core.tools.*
import nebflow.gateway.NfFilePolicy.*
import nebflow.gateway.WsDispatch.parsedJson
import nebflow.llm.*
import nebflow.service.*
import nebflow.shared.{NebflowLogger, *}
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.dsl.io.*
import org.http4s.headers.`Content-Type`
import org.http4s.server.websocket.WebSocketBuilder2
import org.http4s.websocket.WebSocketFrame
import org.typelevel.ci.CIString

import scala.concurrent.duration.*
import scala.io.Source

object BrowserTakeoverQueryFixture:

  enum Lease:
    case Missing, Ended
    case Valid(request: String, session: String, owner: String, expiresAtMillis: Long)

  trait LeaseView:
    def current: IO[Lease]

  trait Elements:
    def query(session: String, request: String): IO[Either[String, Json]]
  final case class Dependencies(lease: LeaseView, elements: Elements)

class WebSocketRoutes(
  wsb: WebSocketBuilder2[IO],
  sessionService: SessionService,
  agentService: AgentService,
  configService: ConfigService.type,
  configRef: Ref[IO, NebflowServiceConfig],
  rateLimiter: RateLimiter,
  /**
   * Phase 3b: the LIVE file token (Ref, not a boot snapshot) — a rotation
   * swaps it and the old value dies on this running gateway immediately
   * (criterion 7), while live sessions keep authenticating.
   */
  tokenRef: Ref[IO, String],
  /** Phase 3b: the console session store (session rail on the WS-face routes). */
  sessions: GatewaySessionStore,
  fileChangeTracker: FileChangeTracker,
  sessionStore: SessionStore,
  wsHub: WsHub,
  contextWindow: Int = Defaults.ContextWindow,
  sharedResources: SharedResources,
  mcpManager: McpManager,
  sttService: Option[SttService] = None,
  /**
   * C2-6: the `/api/nf-file` ticket store, created (TTL from
   * `nebflow.json`) and injected by GatewayMain. The default keeps every
   * existing construction site (specs, tooling) compiling.
   */
  nfTicketStore: NfTicketStore = NfTicketStore.unsafeDefault(),
  /**
   * 按对象复用批（2026-11-18）：`GET /api/nf-obj/<cid>/<name>` 的内容寻址索引。
   * 铸票面（nfTicketRoutes）与取字节面（nfObjRoutes）必须共享同一个实例，否则
   * 铸票时注册的 cid 在取数面查不到。缺省 = memoized 单例（既有构造点零改动）。
   */
  nfObjStore: NfObjStore = NfObjStore.memoized,
  /**
   * C1-5 injection seam: the credential-namespace policy the read and the
   * signing endpoints share. Memoized so the R2 inode scan is a one-off.
   */
  nfPathPolicy: NfPathPolicy = NfPathPolicy.memoized(),
  /**
   * R-1b conn-guard：per-IP WS 看护（升级面准入 + 计数）。缺省 = 全放行
   * 实例（既有测试构造点零改动）；生产由 GatewayMain 注入实配。
   */
  connGuard: ConnGuard = ConnGuard.disabled,
  /**
   * 控制台单实例接管注册表（2026-10-27 批，设计稿
   * reports/20261027_231456_console-single-instance/DESIGN.md）。缺省 =
   * [[ConsoleTakeover.disabled]]（全 no-op 缺省缝，connGuard 同款——既有测试
   * 构造点零改动）；生产由 GatewayMain 注入（sendTo=wsHub.sendTo + 总闸读数）。
   */
  takeover: ConsoleTakeover = ConsoleTakeover.disabled,
  browserTakeoverQueryFixture: Option[BrowserTakeoverQueryFixture.Dependencies] = None,
  cuWindowSource: nebflow.core.desktop.CuWindowSource = nebflow.core.desktop.LiveCuWindowSource
):
  private val logger = NebflowLogger.forName("nebflow.ws")
  private val attachmentOwnerStore = OwnerStore.forDataRoot(PathUtil.dataRoot.toNIO)

  val browserTakeoverTickets =
    new nebflow.core.browser.BrowserTakeoverTickets(() => System.currentTimeMillis(), 120000L)

  private val cuWatchHub = new nebflow.core.desktop.CuWatchHub(() => cuWindowSource.openCaptureSession())

  private val cuWatchTickets =
    new nebflow.core.browser.BrowserTakeoverTickets(() => System.currentTimeMillis(), 120000L)

  /**
   * BU 按需围观入口批 · 支1（2026-12-02）：同会话**单泵多订**画面扇出核——接管与
   * 围观连接的 `BrowserFrameSource` 都从这里出（一条 `Page.screencast` 订阅、Ack 由
   * 泵单点回）。进程内单实例，与票族同款生命周期。
   */
  private val browserWatchHub = new nebflow.core.browser.BrowserWatchHub

  /** 围观票族（与接管票同形态：一次性、120 秒、只驻内存；两族互不通用）。 */
  private val browserWatchTickets =
    new nebflow.core.browser.BrowserTakeoverTickets(() => System.currentTimeMillis(), 120000L)

  /**
   * #295 热更：setSttConfig 写配置后重建服务并替换此 Ref——transcribe 立即
   * 走新配置，无需重启。构造参数保留为初始值（GatewayMain 启动时装载）。
   */
  private val sttServiceRef: Ref[IO, Option[SttService]] = Ref.unsafe(sttService)
  private val rootSystem = sharedResources.actorSystem

  /** Map of sessionId -> root AgentActor ref. Concurrent-safe via Ref. */
  private val rootAgents: Ref[IO, Map[String, nebflow.actor.ActorRef[AgentCommand]]] =
    Ref.unsafe(Map.empty)

  /**
   * In-flight root-agent spawns (sessionId -> completion). WS connect now
   * eagerly spawns the root agent (⑦ team restore), so concurrent first-use
   * paths (connect + user message) must not double-spawn — the self-cloned
   * actor registry would end up with two live fibers for one session.
   */
  private val rootSpawnInFlight: Ref[IO, Map[String, Deferred[IO, Unit]]] =
    Ref.unsafe(Map.empty)

  /** Resolve agent definition: global agent → flow agent from disk → Nebula fallback. */
  private def resolveAgentDef(
    sessionId: String,
    metaOpt: Option[nebflow.shared.SessionMeta],
    sharedResources: SharedResources
  ): IO[AgentDef] =
    // Canvas ask mode（2026-10-28 实施批）：ask 会话身份优先——绑定面给文件，
    // 提示词 = §6 分身章 + 组装上下文（缓存缺席现场组装一次，幂等）。
    if nebflow.core.ask.AskSessions.isAskSession(sessionId) then
      nebflow.core.ask.AskGatewayServices.instance match
        case Some(svc) => svc.agentDefFor(sessionId)
        case None =>
          IO.raiseError(new RuntimeException(s"ask session $sessionId: ask services unavailable"))
    else if nebflow.agent.BotIdentityResolver.isTempSessionMeta(metaOpt) then
      sharedResources.agentLibrary.get(RootAgentIdentity.Name).flatMap {
        case Some(d) =>
          IO.pure(
            d.copy(
              name = nebflow.agent.BotIdentityResolver.TempSessionAgentName,
              displayName = None,
              skills = Nil,
              systemPrompt = nebflow.agent.BotIdentityResolver.buildTempSessionSystemPrompt
            )
          )
        case None => IO.raiseError(new RuntimeException("No default agent available"))
      }
    else
      metaOpt.flatMap(_.agentName) match
        case Some(agentName) =>
          sharedResources.agentLibrary.get(agentName).flatMap {
            case Some(defn) => IO.pure(defn)
            // 团队类型面删除批阶段 B2（作者裁定 Q2：teams/ 盘上遗留直接丢弃）：
            // 原 flowName → EntityLoader.loadTeamAgent 的团队局部定义查找腿删除，
            // 全局 agent 库缺席时直接走 Nebula 兜底（不再读 teams/<flowName>/agents/）。
            case None => rootFallback(agentName)
          }
        case None =>
          sharedResources.agentLibrary.get(RootAgentIdentity.Name).flatMap {
            case Some(d) => IO.pure(d)
            case None => IO.raiseError(new RuntimeException("No default agent available"))
          }

  private def rootFallback(agentName: String): IO[AgentDef] =
    sharedResources.agentLibrary.get(RootAgentIdentity.Name).flatMap {
      case Some(d) => IO.pure(d)
      case None => IO.raiseError(new RuntimeException(s"Agent not found: $agentName, and no default agent"))
    }

  /** Get or create a root AgentActor for the given session. Idempotent. */
  private def ensureRootAgent(sessionId: String): IO[nebflow.actor.ActorRef[AgentCommand]] =
    rootAgents.get.flatMap { agents =>
      agents.get(sessionId) match
        case Some(ref) => IO.pure(ref)
        case None =>
          // Single-flight: WS connect + user message can race on first use.
          // The claimer spawns and completes the Deferred; joiners wait and
          // re-read the registry.
          rootSpawnInFlight
            .modify { inFlight =>
              inFlight.get(sessionId) match
                case Some(done) => (inFlight, Right(done))
                case None =>
                  val done = Deferred.unsafe[IO, Unit]
                  (inFlight + (sessionId -> done), Left(done))
            }
            .flatMap {
              case Right(done) =>
                done.get *> rootAgents.get.map(_.get(sessionId)).flatMap {
                  case Some(ref) => IO.pure(ref)
                  case None =>
                    // Claimer failed before registering — retry once.
                    rootSpawnInFlight.update(_ - sessionId) *> ensureRootAgent(sessionId)
                }
              case Left(done) =>
                doSpawnRootAgent(sessionId)
                  .guaranteeCase {
                    case cats.effect.Outcome.Succeeded(_) =>
                      rootSpawnInFlight.update(_ - sessionId) *>
                        done.complete(()).void.handleErrorWith(_ => IO.unit)
                    case _ =>
                      rootSpawnInFlight.update(_ - sessionId) *>
                        done.complete(()).void.handleErrorWith(_ => IO.unit)
                  }
            }
    }

  // ── root 会话 boot 续跑腿（热重启恢复批 2026-12-01，作者令 2026-11-30 22:57
  //    「回到 9.19 那套直接重启 + 断点续跑」）────────────────────────────────
  // 引擎重启后，末轮停在工具调用中途的 Nebula root 会话由 [[RootSessionRevival]]
  // 从盘上断点续跑：同一 spawn 点（[[ensureRootAgent]]，单飞）起活体 + 注入
  // [[ResumeHandoff]] 的 tool_result 载荷（source="resume"；模型看到的是那次调用的
  // 结果，不是一条系统提示）。装配点 = GatewayMain 的 gateway-listening 之后（此刻
  // LLM/插件/注册表已就绪）；本进程恰跑一次（rootResumeDone 单飞闸）。

  /** 每实例恰一次闸（boot 装配点 + 未来任何显式触发面共用，幂等）。 */
  private val rootResumeDone: Ref[IO, Boolean] = Ref.unsafe(false)

  /**
   * root 会话 boot 续跑（GatewayMain 装配点调用）。返回已续跑的会话 id（boot 汇总读数；
   * 第二次调用恒 Nil）。失败只 WARN 不抛——续跑腿绝不阻塞 boot（delegate sweep 同款纪律）。
   */
  def bootResumeInterruptedRootSessions(): IO[List[String]] =
    rootResumeDone
      .modify:
        case false => (true, true)
        case true => (true, false)
      .flatMap:
        case false => IO.pure(Nil)
        case true =>
          RootSessionRevival
            .resumeAll(RootSessionRevival.Deps(sessionStore, ensureRootAgent))
            .attempt
            .flatMap:
              case Right(resumed) => logger.info(RootSessionRevival.summary(resumed)).as(resumed)
              case Left(e) =>
                logger.warn(s"root resume sweep failed (non-blocking): ${e.getMessage}").as(Nil)

  /** The actual spawn half of ensureRootAgent (single-flight). */
  private def doSpawnRootAgent(sessionId: String): IO[nebflow.actor.ActorRef[AgentCommand]] =
    val broadcastWsSend = (json: io.circe.Json) => wsHub.broadcast(json)
    val recordingWsSend = makeRecordingWsSend(sessionId, broadcastWsSend)
    val agentIo = for
      rawHistory <- sharedResources.sessionStore.loadMessagesForSession(sessionId)
      rb = nebflow.core.ResumeHandoff.rollbackToNormalBoundary(rawHistory)
      _ <-
        if rb.dropped.nonEmpty then
          nebflow.core.ResumeHandoff
            .recordRollbackEvidence(sessionId, rb, nebflow.core.ResumeHandoff.Cause.EngineRestart)
            .handleErrorWith(_ => IO.unit) *>
            sharedResources.sessionStore
              .saveMessagesForSession(sessionId, rb.kept)
              .handleErrorWith(_ => IO.unit)
        else IO.unit
      history = rb.kept
      metaOpt <- sharedResources.sessionStore.getSessionMeta(sessionId)
      agentDef <- resolveAgentDef(sessionId, metaOpt, sharedResources)
      modelOverrides <- sharedResources.sessionModelOverrides.get
      contextWindow = modelOverrides.get(sessionId).map(_.contextWindow).getOrElse(sharedResources.contextWindow)
      // ── ctxthresh 批（2026-09-15 方案 A，作者卡答「按方案A实施」）─────────────
      // 🔴 **本行是全仓唯一的阈值覆盖注入点**（口径③「仅 Nebula 窗口」的**结构性**
      // 保证，不是口号）：depth=0 的 WS 根会话 spawn 是全仓唯一的 root spawn 点，
      // 非 root spawn（`NodeRunner` / `MailTool`）一律不传该实参 ⇒ SessionContext.compactThresholdRatio = None
      // ⇒ 走 CompactThreshold 现值函数（口径②）。
      //
      // 优先级链：内存 Ref（本进程内已热更的权威值）＞ 盘上 SessionMeta（跨重启
      // 保留值，设计 §9-O4(a)）＞ 无覆盖。Ref 在启动时为空 ⇒ 重启后由 meta 恢复。
      thresholdOverrides <- sharedResources.sessionCompactThreshold.get
      compactThresholdRatio =
        thresholdOverrides.get(sessionId).orElse(metaOpt.flatMap(_.compactThresholdRatio))
      // ─────────────────────────────────────────────────────────────────────
      // Resolve folder-level projectRoot and inherited rules
      folderId = metaOpt.flatMap(_.folderId)
      resolvedProjectRoot <- sharedResources.sessionStore.resolveProjectRoot(folderId)
      agentName = metaOpt.flatMap(_.agentName).getOrElse(RootAgentIdentity.Name)
      // Compute effective projectRoot: folder setting → unified ~/.nebflow/projects
      effectiveProjectRoot <- resolvedProjectRoot match
        case Some(pr) => IO.pure(Some(pr))
        case None =>
          val projectsDir = PathUtil.dataRoot / "projects"
          IO.blocking {
            if !os.exists(projectsDir) then os.makeDir.all(projectsDir)
          }.as(Some(projectsDir.toString))
      // Ask uses the same initial-directory selection as other WebSocket sessions.
      sessionCwd = Option.empty[String]
      // 2026-09-13（permshield S1）权限档位 = **应用级持久值**：agent 参数取唯一有效
      // 档位（`SharedResources.effectiveSafetyMode` ⇒ `nebflow.json` 的
      // `safety.defaultMode`）。这里既不消费 `SessionMeta.safetyMode`（盘上遗留值，
      // 非权威），也没有"本会话覆盖"可保留——档位对**所有**会话一致（作者 09-13
      // 「落全局持久，重启后仍生效」）。
      effectiveMode <- sharedResources.effectiveSafetyMode
      // Resolve inherited rules from folder chain
      resolvedRules = folderId.map { fid =>
        nebflow.shared.RulesStore.resolveInheritedRules(
          fid,
          id => sharedResources.sessionStore.getFolderParentId(id)
        )
      }.flatten
      // 阶段 A（G1 收口）：root 创建改经唯一入口 spawnAgentActor；旧直连的全部差异以
      // 等价旋钮声明（rulesMd/folderId/gitBranch/compactThresholdRatio/contextWindow 覆盖、
      // sessionName 缺 meta ⇒ None、actorName=agent-<sid>；不占 provider 坑、不过准入闸、不过 kernel 闸）。
      ref <- sharedResources.spawnAgentActor(
        rootSystem,
        nebflow.core.node.NodeRunner.SpawnParams(
          agentDef = agentDef,
          resources = sharedResources,
          sessionId = sessionId,
          sessionName = metaOpt.map(_.name).getOrElse(""),
          sessionNameAbsent = metaOpt.isEmpty,
          depth = 0,
          parentRef = None,
          wsSend = recordingWsSend,
          initialMessages = history,
          contextWindowOverride = Some(contextWindow),
          projectRoot = effectiveProjectRoot,
          sessionCwd = sessionCwd,
          rulesMd = resolvedRules,
          folderId = folderId,
          safetyMode = nebflow.core.SafetyMode.toString(effectiveMode),
          gitBranch = metaOpt.flatMap(_.gitBranch),
          rootSessionId = sessionId,
          // Nebula 会话沙箱启用（2026-09-05 作者裁定 13:09）：写根=~/.nebflow
          // 数据根（root 特判在 AgentCore，按 SandboxPolicy.isNebulaRootSession
          // 取 PathUtil.dataRoot）。判定基准=WS 根会话 ∧ agent==Nebula——此处
          // 是 depth=0 全仓唯一 spawn 点，agentDef.name 是 agent 身份权威
          // （metaOpt.agentName 是可缺省的会话元数据）。其余 WS 根会话
          // （standalone 非 Nebula 聊天 / team Manager / flow 入口）保持
          // sandboxEnabled=false 现状零变化；沙箱 root 推导仍归 AgentCore。
          sandboxEnabled = agentDef.name == RootAgentIdentity.Name,
          // ctxthresh 批：会话级压缩阈值比例覆盖（仅本 root spawn 注入，见上方注释）。
          compactThresholdRatio = compactThresholdRatio,
          actorName = s"agent-$sessionId",
          ruleKind = nebflow.actor.AgentKind.Root,
          pinProvider = false,
          admissionGuard = false,
          kernelGate = false
        )
      )
      pr = effectiveProjectRoot.getOrElse("")
      safetyMode = nebflow.core.SafetyMode.toString(effectiveMode)
    yield (ref, pr, safetyMode)
    agentIo.flatMap { case (ref, pr, safetyMode) =>
      val hookCtx = nebflow.core.hooks.HookContext(
        sessionId = Some(sessionId),
        projectRoot = pr,
        cwd = pr
      )
      sharedResources.hookEngine
        .onSessionStart(hookCtx)
        .handleErrorWith { e =>
          nebflow.shared.NebflowLogger
            .forName("nebflow.hooks")
            .warn(s"SessionStart hook failed: ${e.getMessage}")
            .as(nebflow.core.hooks.HookResult.allow)
        }
        .void *>
        rootAgents.update(_ + (sessionId -> ref)) *>
        nebflow.agent.BotIdentityResolver
          .resolveBotIdForHierarchy(
            sessionId = sessionId,
            parentSessionId = "",
            rootSessionId = sessionId,
            registry = Map.empty,
            sessionStore = sessionStore
          )
          .flatMap { rootOwnerBotId =>
            sharedResources.agentRegistry.update(
              _ + (
                sessionId -> AgentRecord(
                  sessionId = sessionId,
                  ref = ref,
                  kind = AgentKind.Root,
                  rootSessionId = sessionId,
                  parentRef = None,
                  ownerBotId = rootOwnerBotId
                )
              )
            )
          } *>
        // P2: register this root session as the InteractionHub render
        // target (cards/questions appear in the Nebula window).
        //
        // 2026-09-13（permshield S1）：**没有任何按会话的权限桶可播种**——档位只有
        // 一个来源（应用级 `safety.defaultMode`，见 SharedResources）。此前每建立
        // 一次连接就用盘上 meta 值写桶的路径（2026-09-12 前）以及"内存覆盖"路径
        // （2026-09-12–09-13）都已随覆盖层删除。
        // 团队功能删除批（team-feature-deletion-20261104）阶段 1：此处原为
        // `initFlowTree(...)` —— 每个 root 会话 spawn 就无条件建一棵「团队树」actor
        // 并注册进树注册表。阶段 1 断掉该无条件路径，阶段 2 摘掉惰性入口
        // （Load 工具的 team 分支），阶段 3 把类型本体与注册表一并删除 ——
        // 至此「连接即建树」的生产者、入口、类型三层全无。
        registerRootInteraction(sessionId, recordingWsSend).as(ref)
    }

  end doSpawnRootAgent

  // ── D1 后台通知·目标会话激活面（steward 批 2026-10-23；作者裁定 09:46
  //    「目标会话死了就激活发送，不用发给root」）────────────────────────────

  /**
   * 激活（复活）已死的目标会话并把完成通知投给它。复活机制与引擎重启后的会话
   * 恢复**同源**：[[doSpawnRootAgent]] 持久化恢复 spawn（SessionStore 水合
   * transcript + spawn 即 `RecoverPersistedQueues` 注入队重放）——WS connect 恢复
   * 同款，通知经重放落进目标会话新回合。
   *
   * 家族分派：
   *   - registry 行已活（判活→激活竞态合拢）⇒ 直接投该会话（新鲜 ref）；
   *   - 会话已删（SessionStore 无行）⇒ `UnknownSession`（不落盘、不激活、审计收口）；
   *   - Delegate/SubTask ⇒ `Deferred`（复活归监督者 respawn /
   *     boot sweep 既有恢复腿所有，不越权重挂——持久标记等自然复活重放补投）；
   *   - Root/Team/Flow ⇒ 先把标记写进**目标会话**注入队（correlationId 幂等，
   *     BgInboxBackstop 会话存在守卫双保险），再走恢复 spawn ⇒ 重放交付。
   */
  def activateSession(
    sessionId: String,
    pendingEvent: AgentCommand.ExternalEvent
  ): IO[BgSessionActivator.ActivationResult] =
    sessionStore.getSessionMeta(sessionId).flatMap {
      case None => IO.pure(BgSessionActivator.UnknownSession) // 已删：无处激活、无处落盘
      case Some(_) =>
        sharedResources.agentRegistry.get.flatMap { reg =>
          reg.get(sessionId) match
            case Some(rec) =>
              rootSystem.isAlive(rec.ref.path).flatMap {
                case true =>
                  // 激活竞态：判活到激活之间已被别人复活 ⇒ 直投新鲜 ref（零重复落盘）。
                  (rec.ref ! pendingEvent)
                    .as(BgSessionActivator.Activated: BgSessionActivator.ActivationResult)
                case false => activateDeadSession(sessionId, rec.kind, pendingEvent)
              }
            case None => activateDeadSession(sessionId, AgentKind.Root, pendingEvent)
        }
    }

  private def activateDeadSession(
    sessionId: String,
    kind: AgentKind,
    pendingEvent: AgentCommand.ExternalEvent
  ): IO[BgSessionActivator.ActivationResult] =
    kind match
      case AgentKind.Delegate =>
        IO.pure(
          BgSessionActivator.Deferred(
            s"session family $kind revival is owned by its supervisor respawn / boot-sweep legs"
          )
        )
      case _ =>
        // Root | Team | Flow：标记先行（spawn 重放载体），恢复 spawn 同源激活。
        BgInboxPort.append(sessionId, pendingEvent) *>
          ensureRootAgent(sessionId)
            .as(BgSessionActivator.Activated: BgSessionActivator.ActivationResult)
            .handleErrorWith(e => IO.pure(BgSessionActivator.Deferred(e.getMessage)))

  // 装配（构造一次；install 幂等覆盖）。bg 完成通知的目标会话死亡 ⇒ 激活目标本身。
  BgSessionActivator.install((sid, ev) => activateSession(sid, ev))

  /**
   * P2: register a root session's recording wsSend with the InteractionHub so
   * permission/AskUser cards render in the Nebula window and persist to the
   * root session's ui.json.
   */
  private def registerRootInteraction(sessionId: String, wsSend: io.circe.Json => IO[Unit]): IO[Unit] =
    sharedResources.interactionHubRef.get.flatMap {
      case Some(hub) => (hub ! nebflow.actor.InteractionHubCommand.RegisterRoot(sessionId, wsSend)).void
      case None => IO.unit
    }

  private def unregisterRootInteraction(sessionId: String): IO[Unit] =
    sharedResources.interactionHubRef.get.flatMap {
      case Some(hub) => (hub ! nebflow.actor.InteractionHubCommand.UnregisterRoot(sessionId)).void
      case None => IO.unit
    }

  /**
   * 刷新存活 (2026-09-03): re-send a root session's still-pending AskUser
   * cards to THIS connection. Called after the initial historyPage of a
   * session (re)subscribe — see the getHistory hook. Resolves the root
   * session id first (team/flow node sessions have no hub slots of their
   * own; their asks live under the root), then snapshots via the hub and
   * re-renders each card byte-identical to the first send plus
   * `replayed: true` (the frontend dedup key). Failure-tolerant: a hub
   * hiccup degrades to "no replay", the history restore chain still applies.
   */
  private def replayPendingAsks(sessionId: String, wsSend: io.circe.Json => IO[Unit]): IO[Unit] =
    sharedResources.interactionHubRef.get.flatMap {
      case None => IO.unit
      case Some(hub) =>
        resolveRootSessionId(sessionId).flatMap { rootSid =>
          hub
            .?[List[io.circe.Json]](reply => nebflow.actor.InteractionHubCommand.ListPendingAsks(rootSid, reply))
            .flatMap(_.traverse_(frame => wsSend(frame)))
            .handleErrorWith { e =>
              logger.warn(s"Pending-ask replay failed for session $sessionId: ${e.getMessage}")
            }
        }
    }

  /**
   * 多 AskUser 并发批（#250 第③项，2026-09-13 作者裁定「6 项全补」）：
   * 全库 pending-AskUser 快照 → 本连接（`pendingAsksSnapshot{asks:[…]}`，单帧，
   * 与 `ListPendingAsks` 的重放帧逐字节同构，含 `replayed: true`）。
   *
   * 与 `replayPendingAsks` 的分工：那条**渲染卡片进聊天流**（按会话订阅触发，职责
   * 不变），本条只**重建待办条/badge 的本地镜像**——所以它是「一次性全局」，与
   * 当前活动会话无关。前端消费点 = `askPending.applyPendingAskSnapshot`。
   *
   * hub 未装配（早期 boot / 测试）⇒ 回空快照：这是确定性结论（无 hub ⇒ 无槽位），
   * 比「不回帧、前端镜像悬空」少一条静默路径。查询失败 ⇒ 回失败帧（不带 asks），
   * 前端据此保留本地镜像并给可见提示——把「同步失败」与「确实没有 pending」区分开。
   */
  private def listAllPendingAsks(wsSend: io.circe.Json => IO[Unit]): IO[Unit] =
    sharedResources.interactionHubRef.get.flatMap {
      case None =>
        wsSend(
          io.circe.Json.obj(
            "type" -> "pendingAsksSnapshot".asJson,
            "covers" -> nebflow.agent.InteractionHub.snapshotCovers.asJson,
            "asks" -> List.empty[io.circe.Json].asJson
          )
        )
      case Some(hub) =>
        hub
          .?[List[io.circe.Json]](reply => nebflow.actor.InteractionHubCommand.ListAllPendingAsks(reply))
          .flatMap(asks =>
            wsSend(
              io.circe.Json.obj(
                "type" -> "pendingAsksSnapshot".asJson,
                // permcard 批（#3619）：快照策略自描述标（InteractionHub.snapshotCovers
                // 单点）——前端凭它在「权威已覆盖 Permission kind ⇒ 缺席即已收口，可
                // 补锁终态」与「旧引擎不快照 Permission ⇒ 权限卡保持既有行为」之间
                // 不猜地二分（升级不劣化线）。
                "covers" -> nebflow.agent.InteractionHub.snapshotCovers.asJson,
                "asks" -> asks.asJson
              )
            )
          )
          .handleErrorWith { e =>
            logger.warn(s"Pending-ask global snapshot failed: ${e.getMessage}") *>
              wsSend(
                io.circe.Json.obj(
                  "type" -> "pendingAsksSnapshot".asJson,
                  "failed" -> true.asJson,
                  "error" -> s"pending-ask snapshot failed: ${e.getMessage}".asJson
                )
              ).handleErrorWith(_ => IO.unit)
          }
    }

  /**
   * 递进式放行链 (2026-08-30)：把确认卡上选定的升级档**落为全局持久档位**。
   *
   * permshield S1（2026-09-13，作者重裁「保留递进链路…落全局持久，跟盾牌走同一条
   * 路，重启后仍生效」）：递进链**保留**，但写入目标由"本会话内存覆盖"改为
   * `nebflow.json` 的 `safety.defaultMode` —— 与 WS 盾牌 / REST
   * `PUT /api/safety/mode` 共用同一个持久函数（`ConfigService.setSafetyDefaultMode`
   * 内 `writeLocked` 串行），因此升级立即对所有会话生效且**重启后仍生效**。
   *
   * 顺序契约：落盘（权威源）→ 广播 `configUpdated`。判定侧每次热读该键，故下一次
   * 工具判定即看到新档位；无需（也没有）向 agent 发状态通知。
   */
  private def applyPermissionUpgrade(sessionId: String, mode: nebflow.core.SafetyMode): IO[Unit] =
    val modeStr = nebflow.core.SafetyMode.toString(mode)
    val persistAsk =
      if nebflow.core.ask.AskSessions.isAskSession(sessionId) then
        nebflow.core.ask.AskGatewayServices.instance
          .map(_.registry.updateSessionSafetyMode(sessionId, Some(mode)))
          .getOrElse(IO.unit)
      else IO.unit
    for
      _ <- sessionStore.updateSessionSafetyMode(sessionId, Some(mode))
      _ <- persistAsk
      _ <- sharedResources.sessionSafetyOverrides.update(_ + (sessionId -> mode))
      _ <- wsHub.broadcast(
        io.circe.Json.obj(
          "type" -> "sessionSafetyModeSet".asJson,
          "sessionId" -> sessionId.asJson,
          "safetyMode" -> modeStr.asJson,
          "safetyModeOverride" -> modeStr.asJson,
          "source" -> "override".asJson
        )
      )
      _ <- logger.info(
        s"Permission upgrade (session $sessionId): session safety mode → $modeStr (persisted per-session)"
      )
    yield ()

  /**
   * 全局档位的**单一持久写入口**（permshield S1）：WS 盾牌 `setSafetyMode` /
   * 老客户端 `setBypass` / 确认卡递进升级三处共用，与 REST `PUT /api/safety/mode`
   * 落在同一个函数（`ConfigService.setSafetyDefaultMode`，`writeLocked` 串行）
   * ⇒ 一条持久路径，零第二介质。
   *
   * 顺序契约：**先落盘**（权威源），**再广播** `configUpdated`（各客户端同步）。
   * 落盘失败**上浮** —— 调用方回 error 帧，绝不出现"界面已切、盘上没写"（重启即
   * 回弹，用户可见的坏形态）。
   */
  private def persistGlobalSafetyMode(mode: String): IO[Unit] =
    ConfigService.setSafetyDefaultMode(mode) *>
      wsHub.broadcast(io.circe.Json.obj("type" -> "configUpdated".asJson, "success" -> true.asJson))

  // 团队功能删除批（team-feature-deletion-20261104）阶段 1：`initFlowTree`
  // （原 :490-517）整段删除 —— 它是「每次 root 会话 spawn 就无条件建一棵团队树」
  // 的唯一定义面（markRestoreStarted + spawn 树 actor + 注册进树注册表）。
  // 阶段 2（同一批）：注释里那条「树仍可经惰性入口 getOrCreate（LoadTool 腿）按需
  // 建立」的腿也已摘掉（Load 工具的 team 分支删除）。
  // 阶段 3（同一批）：树 actor / 树注册表 / 树命令三套类型本体与其
  // `unregister` 清理腿一并删除（上面的 removeRootAgent 只剩 agentRegistry 一条）。

  /** Stop and remove the root AgentActor for a session. */
  private def removeRootAgent(sessionId: String): IO[Unit] =
    sharedResources.agentRegistry.update(_ - sessionId) *>
      unregisterRootInteraction(sessionId) *>
      // 2026-09-13（permshield S1）：此处原为"清该会话的内存覆盖条目"。覆盖层删除后
      // 档位是应用级的，删除会话**不得**（也不能）改动它——故本清理点整体移除。
      rootAgents.modify { agents =>
        agents.get(sessionId) match
          case Some(ref) =>
            (
              agents - sessionId,
              ref ! AgentCommand.Stop(s"session $sessionId deleted")
            )
          case None => (agents, IO.unit)
      }.flatten

  // ═══ 团队功能删除批（team-feature-deletion-20261104）阶段 3：团队成员删除闭环退役
  // 本文件原有的 `stopTeamSessionActors`（#38 Layer C 2026-09-01）做两件事：
  // ① 从团队会话登记表的 actorMap 取成员 actor 并 Stop；② 清该登记表的三处映射
  // （actorMap / AgentRegistry / sessionMap）。团队会话登记表本体删除后本腿零对象
  // （actorMap 自 P1 dual-write 起就与 agentRegistry 同源，成员 actor 的停止由
  // `removeRootAgent` + `stopChildDelegateActors`（SessionChildCascade）覆盖），
  // 故整段删除，`WsDispatchCtx` 的接线字段一并摘除。

  /**
   * V1 (2026-09-03): Delegate/SubTask/Ephemeral 子代理级联停止——实现抽在
   * SessionChildCascade（deleteSession/batchDelete 两条路径与单测共用同一实现），
   * 取舍理由见该对象 doc。
   */
  private def stopChildDelegateActors(sessionId: String): IO[Unit] =
    SessionChildCascade.stopChildDelegateActors(sharedResources, sessionId).void

  /**
   * P2: translate a frontend interaction answer (permissionAnswer/askUserAnswer)
   * into an InteractionAnswered for the hub. New frontends attach requestId →
   * the hub matches exactly (multi-slot). Old frontends omit requestId → the
   * hub falls back to the oldest pending request for the resolved root session
   * (incremental compatibility; the card is always rendered at sessionId =
   * rootSessionId). Answers never touch routeToAgent, so no ghost agent can
   * ever be created by an answer (D2).
   */
  private def forwardInteractionAnswer(requestId: String, sessionId: String, payload: io.circe.Json): IO[Unit] =
    if sessionId.nonEmpty then
      sharedResources.interactionHubRef.get.flatMap {
        case Some(hub) =>
          for
            rootSid <- resolveRootSessionId(sessionId)
            _ <- (hub ! nebflow.actor.InteractionHubCommand.Answered(
              nebflow.actor.InteractionAnswered(requestId, rootSid, payload)
            )).void
          yield ()
        case None =>
          logger.warn("Interaction answer dropped: InteractionHub not spawned") *> IO.unit
      }
    else logger.warn("Dropping interaction answer: no sessionId provided") *> IO.unit

  /**
   * askuser-remote P1 (2026-10-07): the BRIDGE answer leg — social bridges
   * (a feishu card click, a weixin numbered reply) enter the SAME Answered
   * convergence through this DEDICATED public method instead of the private
   * frontend one, so bridge-sourced answers stay attributable (their own log
   * line) and can never be confused with a frontend WS answer. Same
   * primitives, same ghost-agent D2 guarantee: the hub is told, never
   * routeToAgent.
   */
  def forwardBridgeInteractionAnswer(requestId: String, sessionId: String, payload: io.circe.Json): IO[Unit] =
    if sessionId.nonEmpty then
      sharedResources.interactionHubRef.get.flatMap {
        case Some(hub) =>
          for
            rootSid <- resolveRootSessionId(sessionId)
            _ <- logger.info(
              s"bridge interaction answer: requestId=$requestId root=$rootSid keys=${payload.asObject.map(_.keys.toList.mkString(",")).getOrElse("-")}"
            )
            // askuser-remote P1 反射补口（2026-10-09，feishu-answer-card-flip）：
            // 桥面作答此前只进 hub + 会话注入，桌面端两面都收不到（.ui.json 无作答行
            // ⇒ 刷新后历史卡永远「未答」；无关卡帧 ⇒ 活卡不翻面——2026-10-09 12:36
            // 用户报单根因）。web 腿（handleAskUserAnswer）两面都做，此处对齐：
            // 落库行（同款单一构造点）+ askUserAnsweredRemote 翻面帧。两面 best-effort
            // （与取消落盘同款降级：失败只 WARN，作答照常进 hub）；askUser 形闸由
            // BridgeAnswerReflection 单点把持（许可类载荷 ⇒ 双跳过，改前行为不变）。
            // 秘密槽判据走 hub 只读查询（SecretSlotsOf，与 web 腿 secretSlotsFor 同一
            // 权威同一形态；查询失败 ⇒ 空集，hub 侧守卫兜底拒收明文回流）。
            secretIdxs <- hub
              .?[Option[List[nebflow.actor.SecretSlotSpec]]](reply =>
                nebflow.actor.InteractionHubCommand.SecretSlotsOf(requestId, reply)
              )
              .map(_.getOrElse(Nil).map(_.idx).toSet)
              .handleErrorWith(_ => IO.pure(Set.empty[Int]))
            // 作答落库归属批（2026-11-03）：桥腿与 web 腿同一裁决单点（作者报障
            // 「回答后台智能体的提问泄漏进主会话」）——子代理 / 节点提问 ⇒ 脱敏全文
            // 只落提问会话，根会话（rootSid）只留不含内容的代答痕迹行；根自问 /
            // 归属读数缺席 ⇒ 改前路径逐字不变。连接件在 [[AskAnswerPlacement]]。
            _ <- BridgeAnswerReflection.rowFor(requestId, payload, secretIdxs).traverse_ { row =>
              AskAnswerPlacement
                .originOf(sharedResources, requestId)
                .flatMap { origin =>
                  val plan = AskAnswerPlacement.plan(origin, rootSid, row.text, requestId, row.timestamp)
                  AskAnswerPlacement.persist(sharedResources.sessionStore, requestId, plan)
                }
                .handleErrorWith(e =>
                  logger.warn(
                    s"bridge answer ui-row append failed requestId=$requestId root=$rootSid: ${e.getMessage}"
                  )
                )
            }
            _ <- BridgeAnswerReflection.frame(rootSid, requestId, payload, secretIdxs).traverse_ { f =>
              wsHub
                .broadcast(f)
                .handleErrorWith(e =>
                  logger
                    .warn(s"bridge answer flip broadcast failed requestId=$requestId root=$rootSid: ${e.getMessage}")
                )
            }
            _ <- (hub ! nebflow.actor.InteractionHubCommand.Answered(
              nebflow.actor.InteractionAnswered(requestId, rootSid, payload)
            )).void
          yield ()
        case None =>
          logger.warn("Bridge interaction answer dropped: InteractionHub not spawned") *> IO.unit
      }
    else logger.warn("Dropping bridge interaction answer: no sessionId provided") *> IO.unit

  /** Resolve the permission-policy bucket (root session) of a sessionId. */
  private def resolveRootSessionId(sessionId: String): IO[String] =
    sharedResources.agentRegistry.get
      .map(_.get(sessionId).map(_.rootSessionId).filter(_.nonEmpty).getOrElse(sessionId))

  /**
   * Route a message to a registered agent — **lookup only, never spawns**.
   * Interaction answers (permissionAnswer / askUserAnswer) must use this so an
   * unregistered sessionId cannot create a ghost agent (D2). If the session is
   * not in the unified AgentRegistry the message is logged and dropped.
   */
  private def routeToAgent(sessionId: String)(f: nebflow.actor.ActorRef[AgentCommand] => IO[Unit]): IO[Unit] =
    if sessionId.nonEmpty then
      sharedResources.agentRegistry.get.flatMap { registry =>
        registry.get(sessionId) match
          case Some(record) =>
            f(record.ref).handleErrorWith { e =>
              logger.warn(s"Failed to route message to agent $sessionId: ${e.getMessage}")
            }
          case None =>
            logger.warn(s"Dropping message to unregistered agent session $sessionId (no ghost spawn)") *> IO.unit
      }
    else logger.warn("Dropping message: no sessionId provided") *> IO.unit

  /**
   * Route a message to an agent, activating the root agent when the session is a
   * real persisted root session (user messages / plan / interrupt). Never spawns
   * a ghost for unknown sessionIds — such messages are logged and dropped.
   */
  /**
   * ctxthresh 批：会话的**有效上下文窗口**（只读回显用）——会话级模型覆盖优先，
   * 否则预设派生的全局值。与 `doSpawnRootAgent` 内同一表达式同源。
   */
  private def effectiveContextWindowOf(sessionId: String): IO[Int] =
    sharedResources.sessionModelOverrides.get.map(
      _.get(sessionId).map(_.contextWindow).getOrElse(sharedResources.contextWindow)
    )

  /**
   * ctxthresh 批：会话的阈值覆盖现值——内存 Ref（本进程内已热更的权威值）→
   * 盘上 `SessionMeta.compactThresholdRatio`（跨重启保留值）→ None（无覆盖）。
   */
  private def compactThresholdOverrideOf(sessionId: String): IO[Option[Double]] =
    sharedResources.sessionCompactThreshold.get.flatMap { m =>
      m.get(sessionId) match
        case some @ Some(_) => IO.pure(some)
        case None => sessionStore.getSessionMeta(sessionId).map(_.flatMap(_.compactThresholdRatio))
    }

  /**
   * ctxthresh 批：**身份面判据**（作用域闸的第 ① 条，独立成函数便于判读）——
   * 会话的**有效 agent 名**必须是 `"Nebula"`。
   *
   * 口径来源 = 作者卡答「仅 root 会话」＋「其他的还是使用我们预设中规定的」，与既有
   * 「Nebula 会话集」判据逐字同款（`SessionStore.listSessionsByAgent` :604-613
   * 「Sessions without agentName match "Nebula"」= `agentName.getOrElse("Nebula")`；
   * 客户端同款 `s.agentName || 'Nebula'`，main.js:1553）；先例 = 会话沙箱根的
   * `SandboxPolicy.isNebulaRootSession` 用 `agentName == "Nebula"` 把 standalone 非
   * Nebula 聊天 / team Manager / flow 入口等**其余 root 会话**一并排除（双保险）。
   *
   * 🔴 **判据取「声明的名字」而非 spawn 期解析出的 `AgentDef.name`**：`resolveAgentDef`
   * 对库里不存在的名字会 `rootFallback` 回落成 Nebula（本文件 :98-102）⇒ 用解析结果
   * 判会让 `agentName="general"` 这类会话**误判成 Nebula**（复核位探针的第 1 例正是它）。
   * spawn 期身份另有 `agentDef.name == "Nebula"`（:216 `sandboxEnabled`），二者不冲突。
   *
   * 无 `SessionMeta` 的 id（`node-*` / `dag-*` / 已删会话等幽灵 id）⇒ **身份不可立
   * ⇒ 拒**（fail-closed；它们既不在会话索引里，也不该有阈值覆盖可写）。
   */
  private def isRootIdentitySession(sessionId: String): IO[Boolean] =
    sessionStore.getSessionMeta(sessionId).map {
      case Some(meta) => meta.agentName.getOrElse(RootAgentIdentity.Name) == RootAgentIdentity.Name
      case None => false
    }

  /**
   * ctxthresh 批：**作用域闸**（口径①/③；静态泄漏判据见
   * `.nebflow/tools/20260915_ctxthresh_leak-check.sh`）——本功能**仅对 Nebula 的
   * root 会话开放**。判据 = 下列合取（全部为真才放行）：
   *
   *   ① **身份面**：`isRootIdentitySession`（上）——排除主窗口切过去的 standalone
   *      非 Nebula 会话 / 节点形态 id。
   *   ② **注册面**：已注册活体 agent 的会话，`AgentRecord.kind` 必须 == `Root`
   *      （`kind = Root` 的唯一置位点 = `doSpawnRootAgent`，本文件 :246）。节点 /
   *      链路 / 委托会话 kind ≠ Root ⇒ 一律拒。
   *   ③ **未注册 ⇒ fail-closed**：唯一例外 = **本次 WS 的根会话**（= store 的活跃会话，
   *      取法与 WS 连接面 :827 同源）。留这一格的实证理由：`switchSession`
   *      （`SessionStore.scala:657-683`）**只动 index / 消息、不 spawn root agent**，
   *      用户切到另一个 Nebula 会话后、发首条消息前它不在 registry 里——一律拒会
   *      误伤这条合法面（切会话后调阈值）。除活跃会话外的未注册 id 一律拒。
   *
   * 🔴 **2026-09-15 返工（复核位判词 fail）**：原实现未注册 ⇒ `case None => true`
   * **fail-open** ⇒ 未注册的 `agentName="general"` 会话 / 节点形态 id 全部被放行，
   * 真机读数（复核位独立实例 8098，`ev_scope_probe.txt`）= 四例全 ACCEPT 且
   * `_index.json` 落盘 `compactThresholdRatio=0.5`；且原实现只有 kind 闸，主窗口
   * 切到 general agent 会话时点环即写进该会话并持久化（违反作者逐字口径③）。
   * 现改为 fail-closed + Nebula 身份门（返工探针见
   * `.nebflow/tools/20260915_ctxthresh_scope-recheck.mjs`）。
   */
  private def isRootScopeSession(sessionId: String): IO[Boolean] =
    if sessionId.isEmpty then IO.pure(false)
    else
      isRootIdentitySession(sessionId).flatMap { isRoot =>
        if !isRoot then IO.pure(false)
        else
          sharedResources.agentRegistry.get.flatMap { registry =>
            registry.get(sessionId) match
              case Some(rec) => IO.pure(rec.kind == AgentKind.Root)
              case None => sessionStore.getActiveMeta.map(_.exists(_.id == sessionId))
          }
      }

  /**
   * ctxthresh 批：阈值面板的**权威回显载荷**（面板打开 / 设值成功 / 恢复默认后
   * 共用同一数据源——前端不回算、不自造值，「生效绝对 token 回显」由此保证与
   * 引擎判定面同源）。
   */
  private def compactThresholdInfo(sessionId: String): IO[Json] =
    for
      ratioOpt <- compactThresholdOverrideOf(sessionId)
      window <- effectiveContextWindowOf(sessionId)
    yield
      val effective = CompactThresholdOverride.effectiveThreshold(window, ratioOpt)
      val default = nebflow.shared.CompactThreshold.threshold(window)
      Json.obj(
        "type" -> Json.fromString("compactThresholdInfo"),
        "sessionId" -> Json.fromString(sessionId),
        "ratio" -> ratioOpt.fold(Json.Null)(Json.fromDoubleOrNull),
        "contextWindow" -> Json.fromInt(window),
        "effectiveThreshold" -> Json.fromInt(effective),
        "effectiveRatio" -> Json.fromDoubleOrNull(effective.toDouble / window),
        "defaultThreshold" -> Json.fromInt(default),
        "defaultRatio" -> Json.fromDoubleOrNull(default.toDouble / window),
        "minRatio" -> Json.fromDoubleOrNull(CompactThresholdOverride.minRatioFor(0.0)),
        "maxRatio" -> Json.fromDoubleOrNull(CompactThresholdOverride.MaxRatio)
      )

  private def ensureAgent(sessionId: String)(f: nebflow.actor.ActorRef[AgentCommand] => IO[Unit]): IO[Unit] =
    def spawnForMissingSession: IO[Unit] =
      if nebflow.core.ask.AskSessions.isAskSession(sessionId) then
        nebflow.core.ask.AskGatewayServices.instance match
          case Some(svc) =>
            svc.registry.byId(sessionId).flatMap {
              case Some(_) =>
                ensureRootAgent(sessionId).flatMap(f).handleErrorWith { e =>
                  logger.warn(s"Failed to route message to agent for ask session $sessionId: ${e.getMessage}")
                }
              case None =>
                logger.warn(s"Dropping message to unbound ask session $sessionId (no file binding)") *> IO.unit
            }
          case None =>
            logger.warn(s"Dropping message to ask session $sessionId (ask services unavailable)") *> IO.unit
      else
        sessionStore.getSessionMeta(sessionId).flatMap {
          case Some(_) =>
            ensureRootAgent(sessionId).flatMap(f).handleErrorWith { e =>
              logger.warn(s"Failed to route message to agent for session $sessionId: ${e.getMessage}")
            }
          case None =>
            logger.warn(s"Dropping message to unknown session $sessionId (not a real session)") *> IO.unit
        }
    if sessionId.nonEmpty then
      sharedResources.agentRegistry.get.flatMap { registry =>
        registry.get(sessionId) match
          case Some(record) =>
            nebflow.core.delegate.DelegateLiveness.isRefLive(rootSystem, record.ref).flatMap {
              case true =>
                f(record.ref).handleErrorWith { e =>
                  logger.warn(s"Failed to route message to agent $sessionId: ${e.getMessage}")
                }
              case false =>
                logger.warn(s"Pruning stale dead registry entry for $sessionId (kind=${record.kind}) in ensureAgent") *>
                  sharedResources.agentRegistry.update(_ - sessionId) *>
                  (if record.kind == AgentKind.Root || nebflow.core.ask.AskSessions.isAskSession(sessionId) then
                     spawnForMissingSession
                   else
                     logger.warn(
                       s"Dropping command to dead non-root session $sessionId (kind=${record.kind}); use AgentControl cancel/restart"
                     ))
            }
          case None =>
            spawnForMissingSession
      }
    else logger.warn("Dropping message: no sessionId provided") *> IO.unit

  /**
   * 跨重启 AskUser 迟到答复投递用：只对既有的持久化会话（Nebula root / 自定义 Bot /
   * temp / ask 会话）返回或唤醒其 AgentActor；未知会话返回 None，绝不创建幽灵会话。
   */
  def ensureSessionActor(sessionId: String): IO[Option[nebflow.actor.ActorRef[AgentCommand]]] =
    def spawnOpt: IO[Option[nebflow.actor.ActorRef[AgentCommand]]] =
      if nebflow.core.ask.AskSessions.isAskSession(sessionId) then
        nebflow.core.ask.AskGatewayServices.instance match
          case Some(svc) =>
            svc.registry.byId(sessionId).flatMap {
              case Some(_) =>
                ensureRootAgent(sessionId)
                  .map(Some(_))
                  .handleErrorWith(e =>
                    logger.warn(s"ensureSessionActor failed for ask session $sessionId: ${e.getMessage}").as(None)
                  )
              case None => IO.pure(None)
            }
          case None => IO.pure(None)
      else
        sessionStore.getSessionMeta(sessionId).flatMap {
          case Some(_) =>
            ensureRootAgent(sessionId)
              .map(Some(_))
              .handleErrorWith(e =>
                logger.warn(s"ensureSessionActor failed for session $sessionId: ${e.getMessage}").as(None)
              )
          case None => IO.pure(None)
        }
    if sessionId.isEmpty then IO.pure(None)
    else
      sharedResources.agentRegistry.get.flatMap { registry =>
        registry.get(sessionId) match
          case Some(record) =>
            nebflow.core.delegate.DelegateLiveness.isRefLive(rootSystem, record.ref).flatMap {
              case true => IO.pure(Some(record.ref))
              case false =>
                sharedResources.agentRegistry.update(_ - sessionId) *>
                  (if record.kind == AgentKind.Root || nebflow.core.ask.AskSessions.isAskSession(sessionId) then
                     spawnOpt
                   else IO.pure(None))
            }
          case None => spawnOpt
      }

  /**
   * Hard-recovery P4 SessionKick (设计 §2.5, 2026-09-07): a user message or
   * interrupt arriving for a session whose turn is WEDGED must be able to
   * break in. Queueing alone never helps — the turn never ends, so queued
   * input is never injected (production: 11:09:39 message queued, still
   * waiting 22 minutes later). When the session is Processing with no
   * activity for > SessionKickIdleSec (default 150s — deliberately above the
   * 120s per-provider inactivity watchdog: only kick when that watchdog has
   * provably failed to surface its error), force-abort the session's in-flight
   * LLM request at the TRANSPORT level (the only primitive that unwedges a
   * parked body read). The turn then fails with RecoverableAbort and the
   * agent's normal machinery takes over: queued input batch-injects (缺陷⑥)
   * or a bounded whole-turn retry (VPN flap). Fire-and-forget — the user's
   * message was already routed/queued by the caller; the kick runs alongside.
   * Verification (设计 P2) is the watcher's next scans (TaskStuckWatcher L2/L3
   * escalate if the kick didn't take) plus a warn log here for diagnosis.
   */
  private def maybeSessionKick(sessionId: String, trigger: String): IO[Unit] =
    if sessionId.isEmpty || !nebflow.shared.Defaults.HardRecoveryEnabled then IO.unit
    else
      sharedResources.agentRegistry.get.flatMap { registry =>
        registry.get(sessionId) match
          case Some(rec) if isKickCandidate(rec, System.currentTimeMillis()) =>
            val idleMs = System.currentTimeMillis() - rec.lastActivityMs
            logger.info(
              s"SessionKick ($trigger): session $sessionId Processing with no agent-side activity for " +
                s"${idleMs / 1000}s — force-aborting in-flight LLM transport"
            ) *>
              nebflow.llm.LlmInterface
                .transportAbortFor(sessionId)
                .flatMap { n =>
                  logger.info(s"SessionKick ($trigger): aborted $n in-flight LLM request(s) of $sessionId")
                }
                .handleErrorWith(e =>
                  logger.warn(s"SessionKick ($trigger) transport abort failed for $sessionId: ${e.getMessage}")
                )
          case _ => IO.unit
      }

  /**
   * **口径如实（wd-fix 批 2026-09-12 实读订正）**：本函数**不调用**
   * `TaskStuckWatcher.assess` / `#classify` —— 它是同一组不等式的**第二份内联副本**，
   * 与 [TaskStuckWatcher] 头注旧文所称的「三处同源」**不符**：
   *   - **阈值不同**：本处 `Defaults.SessionKickIdleSec` = **150s**（设计 D-3），
   *     watcher 的 `Defaults.StuckThresholdMs` = **600s**；
   *   - **多一条护栏**：`toolInFlight`（本处独有，watcher 在 `classify` 里做根因分流）。
   * ⇒ 判据源实为 2 同源（watcher 扫描 + `AgentControlTool`）+ 1 副本（本处）。
   * 副本改走 `assess`/`classify` 属**行为变更**（阈值/护栏/分级语义全变），
   * **不在 wd-fix 批范围内**（建议另立条目）。
   *
   * 2026-09-10 卡死判据换轴：kick 判据与 lastActivityMs 一并收紧为 **agent 侧**
   * 信号，并加一条工具相位护栏（与 TaskStuckWatcher.assess 同轴）：
   *
   *   - lastActivityMs 现在只由 agent 侧事件写（BashTool 活动桥 / RemoteExecutor
   *     心跳改写 processActivityMs）——旧判据「idle > 150s 就 kick」在长前台
   *     命令期间读到的是**进程**活性，kick 语义（「LLM transport 被楔死」）错位。
   *   - 护栏：**有工具正在执行**（0 < 工具已持续时间 ≤ ToolPhaseStuckMs）时不 kick
   *     ——工具执行相位本就没有在飞 LLM 请求（上一轮流已结束），transport abort
   *     是 no-op；且这条护栏避免了「新半径」：长前台命令（>150s）不再因为 agent 侧
   *     戳停摆而被每次用户消息踢一脚。
   *   - 工具相位**自己**超时（> ToolPhaseStuckMs）时护栏解除：让 TaskStuckWatcher
   *     的换轴判据成为唯一接管者（此时 kick 命中 0 在飞请求，无副作用）。
   */
  private def isKickCandidate(rec: nebflow.actor.AgentRecord, now: Long): Boolean =
    val kickIdleMs = nebflow.shared.Defaults.SessionKickIdleSec * 1000L
    val agentIdleMs = if rec.lastActivityMs > 0 then now - rec.lastActivityMs else 0L
    val toolPhaseMs = if rec.currentToolStartedAt > 0 then now - rec.currentToolStartedAt else 0L
    val toolInFlight = toolPhaseMs > 0 && toolPhaseMs <= nebflow.shared.Defaults.ToolPhaseStuckMs
    rec.status == nebflow.actor.AgentStatus.Processing &&
    rec.lastActivityMs > 0 &&
    agentIdleMs > kickIdleMs &&
    !toolInFlight

  /**
   * Public API for external sources (e.g. bridge plugins) to inject a user message
   * into a session's agent. Reuses the same logic as WebSocket user messages:
   * rate limiting, UiMessage recording, agent routing.
   *
   * 社交通道入站媒体统一适配批（2026-10-20）：`attachments`（(path,name,mime)
   * 指针）在场 ⇒ 三同一登记/渲染/构块，判据 = **控制台 uploads 管线同款**
   * （`nebflow.bridge.UnifiedMedia` 单点）：
   *   - 登记同一：attJson=[{name,type,path}]（mime `image/` 前缀 ⇒ image，否则
   *     file——console :1770 同式）随 `UiMessage.User` 落盘；指针登记，字节留 media 根。
   *   - 显示同一：`bridgeUser` 帧增加性 `attachments` 键，前端既有媒体气泡面接管
   *     （文本面 = `content` 随文，纯媒体 = ""，与控制台纯图发送同形）。
   *   - 读取同一：image ⇒ `ImageInject.prepareImage` 管线 ⇒ `ContentBlock.Image`
   *     随 ExternalEvent.blocks 直入 LLM；file ⇒ 标签线文本（ReadTool 同面）。
   * 模型面文本 = faces(origin, senderId, 标签线 + 随文)，marker 块照旧只进模型面；
   * 构块失败（超帽/读失败）⇒ 块缺省、文本线仍送达（fail-closed 降级）。
   * 缺省形参 = 全部既有调用点（纯文本注入）逐字现状。
   */
  def handleBridgeMessage(
    sessionId: String,
    content: String,
    senderId: Option[String] = None,
    origin: Option[nebflow.bridge.BridgeOrigin] = None,
    attachments: List[nebflow.bridge.BridgeAttachment] = Nil
  ): IO[Unit] =
    if (content.isEmpty && attachments.isEmpty) || sessionId.isEmpty then IO.unit
    else
      rateLimiter.check("bridge").flatMap { allowed =>
        if !allowed then logger.warn("Bridge rate limit exceeded")
        else
          // Source marker relocation (source-marker batch, 2026-10-01): this is
          // the ONE bridge→session injection point, so it is also the one place
          // that splits an inbound message into the faces it is allowed to appear
          // on. 🔴 THE MARKER IS MODEL-FACE ONLY: it reaches the agent's context
          // (`ExternalEvent.payload`) and is structurally absent from the session
          // display face (the recorded `.ui.json` row and the `bridgeUser`
          // broadcast both take `faces.sessionDisplay`, which is the bare content
          // by construction). The template still lives channel-agnostically on
          // [[nebflow.bridge.BridgeOrigin]]; `origin = None` (the default, and
          // every pre-existing caller) leaves every face byte-identical to the
          // pre-batch behaviour.
          val media = attachments.filter(_.path.trim.nonEmpty)
          // 媒体统一适配批：标签线（控制台逐字同款）+ 随文 = 模型面的 content；
          // 纯文本注入（media 空）⇒ content 原样（逐字现状）；显示面 = 随文
          // （纯媒体 = ""，媒体卡接管聊天流——控制台纯图发送同形）。
          val modelContent =
            if media.isEmpty then content
            else
              val labels = nebflow.bridge.UnifiedMedia.labelLinesOf(media)
              if content.trim.isEmpty then labels else labels + "\n" + content
          val faces = nebflow.bridge.BridgeOrigin.faces(origin, senderId, modelContent)
          val source = senderId.map(id => s"[via bridge:$id]").getOrElse("[via bridge]")
          // The log line is diagnostic, not a display face: it may quote the
          // labelled model payload. The log file is never rendered as a chat
          // stream and never read back as a `UiMessage`.
          logger.info(s"Bridge message for session $sessionId: ${faces.modelPayload.take(60)}... $source") *>
            // 媒体统一适配批：vision 块先构（控制台 images 同管线；失败 ⇒ Nil，
            // 文本线仍送达）。逐件构块按序拼合（微信腿恒单件）。
            media.traverse(a => nebflow.bridge.UnifiedMedia.imageBlocksOf(a)).flatMap { perItem =>
              val imageBlocks = perItem.flatten
              // 媒体指针的 attJson（控制台同形 [{name,type,path}]）；纯文本注入 = Nil 逐字现状。
              val attJson = nebflow.bridge.UnifiedMedia.attJsonOf(media)
              val displayText = if media.isEmpty then faces.sessionDisplay else content
              // Record as UiMessage — DISPLAY face: bare content, no marker.
              // 媒体统一适配批：attJson 随行落盘（控制台同位），历史/缓存恢复走
              // 既有媒体行渲染面。
              sharedResources.sessionStore
                .appendUiMessages(
                  sessionId,
                  List(UiMessage.User(displayText, attJson, timestamp = System.currentTimeMillis()))
                )
                .handleErrorWith(e => logger.warn(s"Failed to record bridge UiMessage: ${e.getMessage}")) *>
                // Push to frontend in real-time so it shows without switching sessions
                // — DISPLAY face: bare content, no marker.
                // 媒体统一适配批：`attachments` 键增加性并帧（旧前端忽略未知键 =
                // 纯文本回落，协议零破坏）。
                wsHub.broadcast(
                  {
                    val base = io.circe.Json.obj(
                      "type" -> "bridgeUser".asJson,
                      "sessionId" -> sessionId.asJson,
                      "text" -> displayText.asJson
                    )
                    if attJson.isEmpty then base
                    else base.deepMerge(io.circe.Json.obj("attachments" -> attJson.asJson))
                  }
                ) *>
                // Use ExternalEvent instead of UserInput so the message is queued in
                // pendingEvents and can be injected at the next ToolsComplete gap —
                // avoids being stashed until the entire turn finishes.
                // MODEL face: the payload KEEPS the marker block (the model must stay
                // able to tell a bridged message from a local one); the structured
                // origin rides along in `metadata` for later consumers.
                // 媒体统一适配批：vision 块随 `blocks` 读取同管线直入 LLM 上下文。
                ensureAgent(sessionId)(ref =>
                  ref ! AgentCommand.ExternalEvent(
                    source = "bridge",
                    eventType = "user-message",
                    payload = faces.modelPayload,
                    metadata = faces.metadata,
                    correlationId = None,
                    blocks = Option(imageBlocks).filter(_.nonEmpty)
                  )
                )
            }
      }

  /**
   * Public API for bridge card-action callbacks to send specific AgentCommands
   * (e.g. Interrupt) to a session's agent.
   */
  def handleBridgeAgentCommand(sessionId: String, command: AgentCommand): IO[Unit] =
    if sessionId.isEmpty then IO.unit
    else ensureAgent(sessionId)(ref => ref ! command)

  /**
   * Canvas ask mode（2026-10-28 实施批）：AskHandoffPort 注册面。唯一能装的面
   * （ensureAgent 私有）——生产 boot 由 GatewayMain 在构造后显式调用；spec 构造
   * 不装 ⇒ 端口保持未注册 fail-closed（转交显式报错，不静默）。
   * 投递 = ensureAgent(绑定主会话) ! ExternalEvent(source="ask") ⇒ injected
   * 气泡 + 来源行引擎呈现链（emitInjectedUserEvent），metadata 携 askSession/
   * file/leg（回问芯片与反查消费）。
   */
  def installAskHandoffFace(): Unit =
    nebflow.core.AskHandoffPort.install { req =>
      val deliver = for
        bindingOpt <- nebflow.core.ask.AskGatewayServices.instance match
          case Some(svc) => svc.registry.byId(req.askSessionId)
          case None => IO.pure(None)
        bots <- nebflow.core.BotStore.default.list.handleError(_ => Nil)
        projBots <-
          if req.targetBotId.exists(_.trim.nonEmpty) then IO.pure(Nil)
          else nebflow.core.ask.AskSessions.resolveProjectBotsForFile(req.file).map(_.boundBots).handleError(_ => Nil)
        targetRes: Either[nebflow.core.tools.ToolError, (String, Option[nebflow.core.BotRecord])] =
          req.targetBotId.map(_.trim).filter(_.nonEmpty) match
            case Some(tid) =>
              bots.find(b => b.id == tid || b.sessionId == tid) match
                case Some(bot) => Right((bot.sessionId, Some(bot)))
                case None =>
                  Left(nebflow.core.tools.ToolError(s"转交目标 Bot 未找到: $tid（ASK_HANDOFF_BOT_NOT_FOUND）。"))
            case None =>
              if projBots.size == 1 then Right((projBots.head.sessionId, Some(projBots.head)))
              else
                bindingOpt.flatMap(b => Option(b.mainSessionId).map(_.trim).filter(_.nonEmpty)) match
                  case Some(mainSid) =>
                    val matchedBot = bots.find(b => b.sessionId == mainSid || b.id == mainSid)
                    Right((mainSid, matchedBot))
                  case None =>
                    bots.find(_.isDefault) match
                      case Some(defBot) => Right((defBot.sessionId, Some(defBot)))
                      case None => Left(nebflow.core.tools.ToolError("转交目标 Bot 会话未就绪（ASK_HANDOFF_NO_TARGET）。"))
        result <- targetRes match
          case Left(err) => IO.pure(Left(err))
          case Right((targetSid, botOpt)) =>
            val mailAddress =
              nebflow.core.delegate.MailAddress.AskPrefix + req.askSessionId
            val handoff = nebflow.core.ask.AskHandoffWire.of(req)
            val rendered = nebflow.core.ask.AskHandoffWire.injectedBody(handoff, mailAddress)
            val metadata = io.circe.JsonObject(
              "askSession" -> req.askSessionId.asJson,
              "file" -> req.file.asJson,
              "fileName" -> req.fileName.asJson,
              "leg" -> req.leg.asJson,
              "contextRefs" -> Json.fromValues(req.contextRefs).asJson,
              "askMailAddress" -> mailAddress.asJson,
              "targetBotId" -> botOpt.map(_.id).asJson,
              "targetBotName" -> botOpt.map(_.name).asJson,
              "handoff" -> nebflow.core.ask.AskHandoffWire.json(handoff)
            )
            handleBridgeAgentCommand(
              targetSid,
              AgentCommand.ExternalEvent("ask", "inject", rendered, metadata, None)
            ).map(_ => Right(s"delivered to $targetSid"))
      yield result
      deliver.handleErrorWith(e => IO.pure(Left(nebflow.core.tools.ToolError(s"转交失败: ${e.getMessage}"))))
    }
    nebflow.core.HandoffToBotPort.install { req =>
      val (rendered, metadata) = nebflow.core.tools.HandoffToBotTool.renderHandoffEnvelope(req)
      handleBridgeAgentCommand(
        req.targetSessionId,
        AgentCommand.ExternalEvent("handoff", "inject", rendered, metadata, None)
      )
        .map(_ => Right(s"delivered to ${req.targetSessionId}"))
        .handleErrorWith(e => IO.pure(Left(nebflow.core.tools.ToolError(s"Bot handoff failed: ${e.getMessage}"))))
    }
  end installAskHandoffFace

  def routes: HttpRoutes[IO] =
    StaticRoutes.uploadsRoutes(
      tokenRef,
      sessions
    ) <+> StaticRoutes.jsRoutes <+> StaticRoutes.assetsRoutes <+> StaticRoutes.staticManifestRoutes <+> NfFileRoutes
      .nfFileRoutes(
        nfTicketStore,
        nfPathPolicy
      ) <+> NfFileRoutes.nfTicketRoutes(
      tokenRef,
      nfTicketStore,
      nfPathPolicy,
      sessions,
      objects = nfObjStore
    ) <+> NfFileRoutes
      .nfObjRoutes(
        tokenRef,
        nfObjStore,
        sessions
      ) <+> NfFileRoutes
      .nfAuthcheckRoutes(
        tokenRef,
        sessions
      ) <+> NfFileRoutes.nfCacheDescribeRoutes(
      tokenRef,
      nfPathPolicy,
      sessions,
      objects = nfObjStore
    ) <+> NfFileRoutes.nfCacheMetricsRoutes <+> new LocalPrivateCacheRoutes().routes <+> ExternalOpenRoutes
      .externalOpenRoutes(tokenRef, sessions, nfPathPolicy) <+> NfOfficeRoutes
      .officeRoutes(nfTicketStore, nfPathPolicy) <+> NfFileRoutes.nfReachRoutes <+> HttpRoutes
      .of[IO] {
        case req @ GET -> Root / "ws" / "browser-takeover" =>
          val origin = req.headers.headers.find(_.name.toString.equalsIgnoreCase("Origin")).map(_.value)
          val host = req.headers.headers.find(_.name.toString.equalsIgnoreCase("Host")).map(_.value).getOrElse("")
          (
            tokenRef.get.flatMap(t => GatewayAuth.authenticate(req, t, sessions, GatewayAuth.Rails.WsAuth)),
            OwnerIdentity.localAnchor
          ).tupled.flatMap { (cred, anchor) =>
            val subject = cred.collect { case Credential.ViaSession(record) => record.accountSub }
            if !BrowserTakeoverAuth.allowed(subject, anchor.map(_.sub)) || !BrowserTakeoverAuth.validOrigin(
                origin,
                host,
                HealthRoutes.allowedProbeOrigins
              )
            then Forbidden("接管未授权")
            else
              for
                outbound <- Queue.bounded[IO, WebSocketFrame](16)
                started <- Ref.of[IO, Boolean](false)
                tabIdRef <- Ref.of[IO, Option[String]](None)
                directModeRef <- Ref.of[IO, Boolean](false)
                pageRef <- Ref.of[IO, Option[nebflow.core.browser.CdpConnection]](None)
                navUrlRef = new java.util.concurrent.atomic.AtomicReference[Option[String]](None)
                send = (j: Json) => outbound.offer(WebSocketFrame.Text(j.noSpaces))
                settler = new TakeoverSettler.Settler[IO](
                  { case (_, _, stream, unsubscribe) =>
                    IO(unsubscribe()).attempt.void *>
                      IO.blocking(stream.close()).attempt.void *>
                      tabIdRef.get.flatMap(
                        _.traverse_(tid => IO(nebflow.core.browser.BrowserSessions.unmarkCanvasTabBusy(tid)))
                      )
                  },
                  id => IO(nebflow.core.browser.BrowserSessions.takeoverRegistry.finish(id)).void,
                  id =>
                    directModeRef.get.flatMap { isDirect =>
                      if isDirect then IO.unit else AskHostLedger.recordTakeoverStreamFailure(id)
                    },
                  (id, session) =>
                    directModeRef.get.flatMap { isDirect =>
                      if isDirect then
                        tabIdRef.get.flatMap(
                          _.traverse_(tid => IO(nebflow.core.browser.BrowserSessions.unmarkCanvasTabBusy(tid)))
                        )
                      else
                        // BU P2 支3（2026-12-02）：认领后的迟答一律走 outbox 排空单点——认领行
                        // 内嵌 decision 载荷（认领＝入箱原子写），排空三判在 drain（已投递幂等
                        // 结箱/未投递投递成功才结箱/Left 留箱由启动扫重投）。直接调
                        // deliverLateReply 的旧路废弃（认领后投递前崩溃丢通知＋与 root 常规
                        // 迟答并发双投两处声明局限由 outbox 化闭环）。
                        AskHostLedger
                          .finishTakeover(id, session, nebflow.core.browser.BrowserSessions.takeoverRegistry)
                          .flatMap { result =>
                            if result == AskHostLedger.TakeoverFinish.LateClaimed then
                              AskHostReplyTool
                                .drainOutboxedTakeoverReply(
                                  sharedResources,
                                  ToolContext(projectRoot = os.pwd.toString, sharedResources = Some(sharedResources)),
                                  id
                                )
                                .void
                            else IO.unit
                          }
                    },
                  send,
                  5.seconds,
                  (msg, error) => logger.warn(s"$msg: ${error.getMessage}")
                )
                receive: Pipe[IO, WebSocketFrame, Unit] = incoming =>
                  incoming
                    .evalMap {
                      case WebSocketFrame.Text(text, _) if text.length <= 16384 =>
                        val message = parsedJson(text)
                        message.hcursor.get[String]("type").getOrElse("") match
                          case "start" =>
                            val ticket = message.hcursor.get[String]("ticket").getOrElse("")
                            val binding = browserTakeoverTickets.inspect(ticket)
                            started.get.flatMap { already =>
                              if already then send(Json.obj("type" -> "status".asJson, "error" -> "此连接已启动接管".asJson))
                              else
                                binding match
                                  case None => send(Json.obj("type" -> "status".asJson, "error" -> "接管票无效或已过期".asJson))
                                  case Some(b) =>
                                    val admitAndTimedOutIO: IO[Either[String, Boolean]] =
                                      if !b.askHost then
                                        IO(
                                          nebflow.core.browser.BrowserSessions.takeoverRegistry
                                            .beginDirect(b.session, b.agent, b.request)
                                        ).map(_.map(_ => false))
                                      else
                                        AskHostLedger.requestState(b.request).flatMap {
                                          case None => IO.pure(Left("请求不存在"))
                                          case Some(snapshot) =>
                                            AskHostLedger
                                              .admitTakeoverCurrent(
                                                b.request,
                                                snapshot.pending.rootSession,
                                                b.session,
                                                nebflow.core.browser.BrowserSessions.takeoverRegistry
                                              )
                                              .map(_.map(_ => snapshot.terminal.isDefined))
                                        }
                                    admitAndTimedOutIO.flatMap {
                                      case Left(error) =>
                                        send(Json.obj("type" -> "status".asJson, "error" -> error.asJson))
                                      case Right(_) if browserTakeoverTickets.consume(ticket, _ => true).isEmpty =>
                                        IO(
                                          nebflow.core.browser.BrowserSessions.takeoverRegistry.finish(b.request)
                                        ) *>
                                          send(Json.obj("type" -> "status".asJson, "error" -> "接管票已使用或过期".asJson))
                                      case Right(timedOutFlag) =>
                                        IO.uncancelable { _ =>
                                          IO.blocking {
                                            if !b.askHost then
                                              b.tabId.foreach(nebflow.core.browser.BrowserSessions.markCanvasTabBusy)
                                            val page =
                                              nebflow.core.browser.BrowserSessions.takeoverPage(
                                                b.session,
                                                b.tabId
                                              )
                                            val unsubNav =
                                              if !b.askHost then
                                                page.subscribe("Page.frameNavigated") { params =>
                                                  val frame = params.hcursor.downField("frame")
                                                  val isTop = frame.downField("parentId").focus.forall(_.isNull)
                                                  if isTop then
                                                    frame.get[String]("url").toOption.filter(_.nonEmpty).foreach { u =>
                                                      navUrlRef.set(Some(u))
                                                    }
                                                }
                                              else () => ()
                                            val sub = browserWatchHub.subscribe(
                                              b.session,
                                              b.tabId,
                                              nebflow.core.browser.PumpWire(
                                                (method, params) =>
                                                  page.send(method, params);
                                                  ()
                                                ,
                                                callback => page.subscribe("Page.screencastFrame")(callback)
                                              )
                                            )
                                            sub.setFailHandler(() => settler.markFailed(sub))
                                            val stream: nebflow.core.browser.BrowserFrameSource = sub
                                            ((b.request, b.session, stream, unsubNav), page)
                                          }.attempt
                                            .flatMap {
                                              case Left(_) =>
                                                IO(
                                                  b.tabId.foreach(
                                                    nebflow.core.browser.BrowserSessions.unmarkCanvasTabBusy
                                                  )
                                                ) *>
                                                  IO(
                                                    nebflow.core.browser.BrowserSessions.takeoverRegistry
                                                      .finish(b.request)
                                                  ) *> send(
                                                    Json.obj(
                                                      "type" -> "status".asJson,
                                                      "error" -> "画面流启动失败；可在运行 stand 的机器前操作真实浏览器窗口".asJson
                                                    )
                                                  )
                                              case Right((active, page)) =>
                                                directModeRef.set(!b.askHost) *>
                                                  pageRef.set(Some(page)) *>
                                                  tabIdRef.set(b.tabId) *> settler
                                                    .register(active) *> started.set(true) *>
                                                  settler.current.flatMap {
                                                    case Some(_) =>
                                                      send(
                                                        Json.obj(
                                                          "type" -> "status".asJson,
                                                          "ready" -> true.asJson,
                                                          "timedOut" -> timedOutFlag.asJson
                                                        )
                                                      )
                                                    case None => IO.unit
                                                  }
                                            }
                                        }
                                    }
                            }
                          case "input" =>
                            settler.current.flatMap(_.traverse_ { case (id, session, stream, _) =>
                              (
                                OwnerIdentity.localAnchor,
                                tokenRef.get.flatMap(t =>
                                  GatewayAuth.authenticate(req, t, sessions, GatewayAuth.Rails.WsAuth)
                                )
                              ).tupled.flatMap { (currentOwner, currentCred) =>
                                val currentSubject =
                                  currentCred.collect { case Credential.ViaSession(record) => record.accountSub }
                                if BrowserTakeoverAuth.allowed(currentSubject, currentOwner.map(_.sub)) &&
                                  BrowserTakeoverAuth.validOrigin(origin, host, HealthRoutes.allowedProbeOrigins)
                                then
                                  message.hcursor.downField("event").focus.traverse_ { event =>
                                    IO.blocking(
                                      nebflow.core.browser.BrowserSessions.takeoverRegistry
                                        .withInput(session, id)(stream.input(event))
                                    ).attempt
                                      .flatMap {
                                        case Right(Right(_)) => IO.unit
                                        case _ => send(Json.obj("type" -> "status".asJson, "error" -> "接管输入未授权".asJson))
                                      }
                                  }
                                else send(Json.obj("type" -> "status".asJson, "error" -> "接管输入未授权".asJson))
                              }
                            })
                          case "elements" if browserTakeoverQueryFixture.isDefined =>
                            val fixture = browserTakeoverQueryFixture.get
                            fixture.lease.current.flatMap {
                              case BrowserTakeoverQueryFixture.Lease.Valid(id, session, owner, expires) =>
                                (
                                  OwnerIdentity.localAnchor,
                                  tokenRef.get.flatMap(t =>
                                    GatewayAuth.authenticate(req, t, sessions, GatewayAuth.Rails.WsAuth)
                                  )
                                ).tupled.flatMap { (anchor, credential) =>
                                  val subject = credential.collect { case Credential.ViaSession(record) =>
                                    record.accountSub
                                  }
                                  if subject
                                      .contains(owner) && BrowserTakeoverAuth.allowed(subject, anchor.map(_.sub)) &&
                                    BrowserTakeoverAuth.validOrigin(
                                      origin,
                                      host,
                                      HealthRoutes.allowedProbeOrigins
                                    ) && System.currentTimeMillis() < expires
                                  then
                                    fixture.elements.query(session, id).flatMap {
                                      case Right(list) => send(Json.obj("type" -> "elements".asJson, "list" -> list))
                                      case Left(_) =>
                                        send(Json.obj("type" -> "status".asJson, "error" -> "接管查询未授权".asJson))
                                    }
                                  else send(Json.obj("type" -> "status".asJson, "error" -> "接管查询未授权".asJson))
                                }
                              case _ => send(Json.obj("type" -> "status".asJson, "error" -> "接管租约不存在".asJson))
                            }
                          case "elements" =>
                            settler.current.flatMap {
                              case None => send(Json.obj("type" -> "status".asJson, "error" -> "接管租约不存在".asJson))
                              case Some((id, session, _, _)) =>
                                (
                                  OwnerIdentity.localAnchor,
                                  tokenRef.get.flatMap(t =>
                                    GatewayAuth.authenticate(req, t, sessions, GatewayAuth.Rails.WsAuth)
                                  )
                                ).tupled.flatMap { (currentOwner, currentCred) =>
                                  val currentSubject = currentCred.collect { case Credential.ViaSession(record) =>
                                    record.accountSub
                                  }
                                  if BrowserTakeoverAuth.allowed(
                                      currentSubject,
                                      currentOwner.map(_.sub)
                                    ) && BrowserTakeoverAuth.validOrigin(origin, host, HealthRoutes.allowedProbeOrigins)
                                  then
                                    tabIdRef.get.flatMap { currentTabId =>
                                      IO.blocking(
                                        nebflow.core.browser.BrowserSessions.takeoverElements(session, id, currentTabId)
                                      ).attempt
                                        .flatMap {
                                          case Right(Right(list)) =>
                                            send(Json.obj("type" -> "elements".asJson, "list" -> list))
                                          case _ =>
                                            send(Json.obj("type" -> "status".asJson, "error" -> "接管查询未授权".asJson))
                                        }
                                    }
                                  else send(Json.obj("type" -> "status".asJson, "error" -> "接管查询未授权".asJson))
                                }
                            }
                          case "nav" =>
                            settler.current.flatMap(_.traverse_ { case (id, session, _, _) =>
                              (
                                OwnerIdentity.localAnchor,
                                tokenRef.get.flatMap(t =>
                                  GatewayAuth.authenticate(req, t, sessions, GatewayAuth.Rails.WsAuth)
                                )
                              ).tupled.flatMap { (currentOwner, currentCred) =>
                                val currentSubject =
                                  currentCred.collect { case Credential.ViaSession(record) => record.accountSub }
                                if BrowserTakeoverAuth.allowed(currentSubject, currentOwner.map(_.sub)) &&
                                  BrowserTakeoverAuth.validOrigin(origin, host, HealthRoutes.allowedProbeOrigins) &&
                                  nebflow.core.browser.BrowserSessions.takeoverRegistry.holds(session, id)
                                then
                                  val action = message.hcursor.get[String]("action").getOrElse("")
                                  pageRef.get.flatMap(_.traverse_ { page =>
                                    IO.blocking {
                                      action match
                                        case "reload" =>
                                          page.send("Page.reload", Json.obj(), 10.seconds)
                                        case "back" | "forward" =>
                                          val hist = page.send("Page.getNavigationHistory", Json.obj(), 10.seconds)
                                          val cur = hist.hcursor.get[Int]("currentIndex").getOrElse(0)
                                          val entries = hist.hcursor.get[List[Json]]("entries").getOrElse(Nil)
                                          val targetIdx = if action == "back" then cur - 1 else cur + 1
                                          if targetIdx >= 0 && targetIdx < entries.size then
                                            entries(targetIdx).hcursor.get[Int]("id").toOption.foreach { entryId =>
                                              page.send(
                                                "Page.navigateToHistoryEntry",
                                                Json.obj("entryId" -> entryId.asJson),
                                                10.seconds
                                              )
                                            }
                                        case _ => ()
                                      val histAfter = page.send("Page.getNavigationHistory", Json.obj(), 10.seconds)
                                      val curAfter = histAfter.hcursor.get[Int]("currentIndex").getOrElse(0)
                                      val entriesAfter = histAfter.hcursor.get[List[Json]]("entries").getOrElse(Nil)
                                      val curUrl = entriesAfter
                                        .lift(curAfter)
                                        .flatMap(_.hcursor.get[String]("url").toOption)
                                        .getOrElse("")
                                      (curUrl, curAfter > 0, curAfter + 1 < entriesAfter.size)
                                    }.attempt
                                      .flatMap {
                                        case Right((curUrl, canBack, canFwd)) if curUrl.nonEmpty =>
                                          send(
                                            Json.obj(
                                              "type" -> "url".asJson,
                                              "url" -> curUrl.asJson,
                                              "canGoBack" -> canBack.asJson,
                                              "canGoForward" -> canFwd.asJson
                                            )
                                          )
                                        case _ => IO.unit
                                      }
                                  })
                                else send(Json.obj("type" -> "status".asJson, "error" -> "接管导航未授权".asJson))
                              }
                            })
                          case "finish" =>
                            settler.finish.flatMap {
                              case TakeoverSettler.Outcome.NothingToSettle =>
                                send(Json.obj("type" -> "status".asJson, "error" -> "接管租约不存在".asJson))
                              case TakeoverSettler.Outcome.SettledAsFailure => IO.unit
                              case TakeoverSettler.Outcome.SettledNormally => send(Json.obj("type" -> "finish".asJson))
                            }
                          case _ => IO.unit
                      case _ => IO.unit
                    }
                    .onFinalize(settler.finalizer)
                frames = TakeoverSettler
                  .framePump(settler, 200.millis) { case (_, _, stream, _) =>
                    IO(Option(navUrlRef.getAndSet(None))).flatMap {
                      case Some(u) => send(Json.obj("type" -> "url".asJson, "url" -> u.asJson))
                      case None => IO.unit
                    } *> IO(stream.take())
                  }
                  .map(data =>
                    WebSocketFrame.Text(
                      Json
                        .obj("type" -> "frame".asJson, "frame" -> io.circe.parser.parse(data).getOrElse(Json.obj()))
                        .noSpaces
                    )
                  )
                response <- wsb.build(Stream.fromQueueUnterminated(outbound).merge(frames), receive)
              yield response
          }
        case req @ GET -> Root / "ws" / "browser-watch" =>
          // BU 按需围观入口批 · 支1（2026-12-02）：只读围观订阅面（设计稿 §三/§六/§十一支1）。
          // 闸全取自已上线的接管面：owner 锚 + 可信 Origin（同款判定，零新闸）；票 = 一次性
          // 120 秒只驻内存（与接管票同形态、两族互不通用）；画面 = 单泵 hub 的围观订户。
          // 本路由**没有** input／elements 分支：任何输入一律回错误状态（A4 服务端半）——
          // 围观永远「人点才开、关签即断」，输入只走接管链。
          val origin = req.headers.headers.find(_.name.toString.equalsIgnoreCase("Origin")).map(_.value)
          val host = req.headers.headers.find(_.name.toString.equalsIgnoreCase("Host")).map(_.value).getOrElse("")
          (
            tokenRef.get.flatMap(t => GatewayAuth.authenticate(req, t, sessions, GatewayAuth.Rails.WsAuth)),
            OwnerIdentity.localAnchor
          ).tupled.flatMap { (cred, anchor) =>
            val subject = cred.collect { case Credential.ViaSession(record) => record.accountSub }
            if !BrowserTakeoverAuth.allowed(subject, anchor.map(_.sub)) || !BrowserTakeoverAuth.validOrigin(
                origin,
                host,
                HealthRoutes.allowedProbeOrigins
              )
            then Forbidden("围观未授权")
            else
              for
                outbound <- Queue.bounded[IO, WebSocketFrame](16)
                started <- Ref.of[IO, Boolean](false)
                send = (j: Json) => outbound.offer(WebSocketFrame.Text(j.noSpaces))
                subRef <- Ref.of[IO, Option[browserWatchHub.Sub]](None)
                receive: Pipe[IO, WebSocketFrame, Unit] = incoming =>
                  incoming
                    .evalMap {
                      case WebSocketFrame.Text(text, _) if text.length <= 16384 =>
                        val message = parsedJson(text)
                        message.hcursor.get[String]("type").getOrElse("") match
                          case "start" =>
                            started.get.flatMap { already =>
                              if already then send(Json.obj("type" -> "status".asJson, "error" -> "此连接已启动围观".asJson))
                              else
                                val ticket = message.hcursor.get[String]("ticket").getOrElse("")
                                // 消费谓词 = 可信归属登记在场（无主会话拒围观）；谓词不过 =
                                // 失败不消耗票（同接管票语义，重开卡面即可重铸）。
                                browserWatchTickets
                                  .consume(
                                    ticket,
                                    b => nebflow.core.browser.BrowserSessions.takeoverRegistry.isOwned(b.session)
                                  ) match
                                  case None =>
                                    send(Json.obj("type" -> "status".asJson, "error" -> "围观票无效或已过期".asJson))
                                  case Some(b) =>
                                    IO.uncancelable { _ =>
                                      IO.blocking {
                                        val page = nebflow.core.browser.BrowserSessions.watchPage(b.session, b.tabId)
                                        browserWatchHub.subscribe(
                                          b.session,
                                          b.tabId,
                                          nebflow.core.browser.PumpWire(
                                            (method, params) =>
                                              page.send(method, params);
                                              ()
                                            ,
                                            callback => page.subscribe("Page.screencastFrame")(callback)
                                          )
                                        )
                                      }.attempt
                                        .flatMap {
                                          case Left(_) =>
                                            send(
                                              Json.obj(
                                                "type" -> "status".asJson,
                                                "error" -> "画面流启动失败；可稍后从面板重开围观".asJson
                                              )
                                            )
                                          case Right(sub) =>
                                            subRef.set(Some(sub)) *> started.set(true) *>
                                              send(Json.obj("type" -> "status".asJson, "ready" -> true.asJson))
                                        }
                                    }
                            }
                          // A4 服务端半：input／elements 一律拒（围观的语义分界——不提供输入路径）
                          case "input" | "elements" =>
                            send(Json.obj("type" -> "status".asJson, "error" -> "围观连接不接受输入；如需操作请走接管".asJson))
                          case _ => IO.unit
                      case _ => IO.unit
                    }
                    .onFinalize(subRef.get.flatMap {
                      // 关签即断：退订本订户；尾订停泵（Page.stopScreencast）。
                      case Some(sub) => IO(sub.close()).attempt.void
                      case None => IO.unit
                    })
                // 帧泵：200ms 取走本订户最新帧（订户间互不消费）。失败信令走订户
                // `isFailed` 读数（泵失败是终态）——终态帧由本 fiber 发送，CDP 线程
                // 零 IO（与接管 settler 的 tick 结算同款线程纪律）。
                frames = fs2.Stream
                  .awakeEvery[IO](200.millis)
                  .evalMap { _ =>
                    subRef.get.flatMap {
                      case Some(sub) =>
                        if sub.isFailed then
                          send(Json.obj("type" -> "status".asJson, "error" -> "画面流故障，围观已停止".asJson)) *>
                            IO(sub.close()).attempt.void *> subRef.set(None).as(None)
                        else
                          IO(sub.take()).map {
                            case Some(data) =>
                              Some(
                                WebSocketFrame.Text(
                                  Json
                                    .obj(
                                      "type" -> "frame".asJson,
                                      "frame" -> io.circe.parser.parse(data).getOrElse(Json.obj())
                                    )
                                    .noSpaces
                                )
                              )
                            case None => None
                          }
                      case None => IO.pure(None)
                    }
                  }
                  .collect { case Some(frame) => frame }
                response <- wsb.build(Stream.fromQueueUnterminated(outbound).merge(frames), receive)
              yield response
          }
        case req @ GET -> Root / "ws" / "cu-watch" =>
          // CU M2（2026-12-10）：Windows 指定窗口只读观察流（R2/R3/R8/A6）。
          // 严禁暴露人工输入入口：任何 input/elements/mouse/key/focus 帧立即拒绝 READONLY_OBSERVER。
          val origin = req.headers.headers.find(_.name.toString.equalsIgnoreCase("Origin")).map(_.value)
          val host = req.headers.headers.find(_.name.toString.equalsIgnoreCase("Host")).map(_.value).getOrElse("")
          (
            tokenRef.get.flatMap(t => GatewayAuth.authenticate(req, t, sessions, GatewayAuth.Rails.WsAuth)),
            OwnerIdentity.localAnchor
          ).tupled.flatMap { (cred, anchor) =>
            val subject = cred.collect { case Credential.ViaSession(record) => record.accountSub }
            if !BrowserTakeoverAuth.allowed(subject, anchor.map(_.sub)) || !BrowserTakeoverAuth.validOrigin(
                origin,
                host,
                HealthRoutes.allowedProbeOrigins
              )
            then Forbidden("CU 观察未授权")
            else
              val ownerKey = anchor.map(_.sub).orElse(subject).getOrElse("local")
              for
                outbound <- Queue.bounded[IO, WebSocketFrame](16)
                started <- Ref.of[IO, Boolean](false)
                send = (j: Json) => outbound.offer(WebSocketFrame.Text(j.noSpaces))
                subRef <- Ref.of[IO, Option[(cuWatchHub.Sub, String, String, String)]](None)
                parseCuBinding = (b: cuWatchTickets.Binding) =>
                  b.request.split(":", 4).toList match
                    case List(gs, hs, ps, ss) =>
                      for
                        g <- gs.toLongOption
                        h <- hs.toLongOption
                        p <- ps.toLongOption
                        s <- ss.toLongOption
                        tk <- b.tabId if tk.nonEmpty
                      yield (g, h, p, s, tk)
                    case _ => None
                receive: Pipe[IO, WebSocketFrame, Unit] = incoming =>
                  incoming
                    .evalMap {
                      case WebSocketFrame.Text(text, _) if text.length <= 16384 =>
                        val message = parsedJson(text)
                        message.hcursor.get[String]("type").getOrElse("") match
                          case "start" =>
                            started.get.flatMap { already =>
                              if already then
                                send(
                                  Json.obj(
                                    "type" -> "status".asJson,
                                    "errorCode" -> "ALREADY_STARTED".asJson,
                                    "error" -> "此连接已启动 CU 观察".asJson
                                  )
                                )
                              else
                                val ticket = message.hcursor.get[String]("ticket").getOrElse("")
                                cuWatchTickets.consume(
                                  ticket,
                                  b =>
                                    parseCuBinding(b).exists { case (gen, _, _, _, tk) =>
                                      nebflow.core.livesession.LiveSessions.registry
                                        .authorizeObserver(
                                          ownerKey,
                                          nebflow.core.livesession.LiveKind.Cu,
                                          b.agent,
                                          b.session,
                                          tk,
                                          Some(gen)
                                        )
                                        .isRight
                                    }
                                ) match
                                  case None =>
                                    send(
                                      Json.obj(
                                        "type" -> "status".asJson,
                                        "errorCode" -> "UNAUTHORIZED".asJson,
                                        "error" -> "CU 观察票无效、已过期或无权访问".asJson
                                      )
                                    )
                                  case Some(b) =>
                                    parseCuBinding(b) match
                                      case None =>
                                        send(
                                          Json.obj(
                                            "type" -> "status".asJson,
                                            "errorCode" -> "TARGET_GONE".asJson,
                                            "error" -> "CU 票据目标绑定无效".asJson
                                          )
                                        )
                                      case Some((gen, hwnd, pid, startMs, tk)) =>
                                        IO.blocking(
                                          cuWatchHub.subscribe(b.agent, b.session, tk, gen, hwnd, pid, startMs)
                                        ).attempt
                                          .flatMap {
                                            case Left(_) =>
                                              send(
                                                Json.obj(
                                                  "type" -> "status".asJson,
                                                  "errorCode" -> "ISOLATED_CAPTURE_UNAVAILABLE".asJson,
                                                  "error" -> "CU 窗口观察流启动失败".asJson
                                                )
                                              )
                                            case Right(sub) =>
                                              subRef.set(Some((sub, b.agent, b.session, tk))) *>
                                                started.set(true) *>
                                                send(
                                                  Json.obj(
                                                    "type" -> "status".asJson,
                                                    "ready" -> true.asJson,
                                                    "kind" -> "cu".asJson,
                                                    "readonly" -> true.asJson,
                                                    "generation" -> gen.asJson
                                                  )
                                                )
                                          }
                            }
                          case "input" | "elements" | "mouse" | "key" | "focus" =>
                            subRef.get.flatMap {
                              case Some((_, sid, dev, tk)) =>
                                IO(
                                  nebflow.core.livesession.LiveSessions.registry.auditInputRejected(
                                    nebflow.core.livesession.LiveKind.Cu,
                                    sid,
                                    dev,
                                    tk,
                                    nebflow.core.livesession.TakeoverRejectReason.ReadonlyObserver.code
                                  )
                                )
                              case None => IO.unit
                            } *>
                              send(
                                Json.obj(
                                  "type" -> "status".asJson,
                                  "errorCode" -> nebflow.core.livesession.TakeoverRejectReason.ReadonlyObserver.code.asJson,
                                  "error" -> nebflow.core.livesession.TakeoverRejectReason.ReadonlyObserver.message.asJson
                                )
                              )
                          case _ => IO.unit
                      case _ => IO.unit
                    }
                    .onFinalize(subRef.get.flatMap {
                      case Some((sub, _, _, _)) => IO(sub.close()).attempt.void
                      case None => IO.unit
                    })
                frames = fs2.Stream
                  .awakeEvery[IO](200.millis)
                  .evalMap { _ =>
                    subRef.get.flatMap {
                      case Some((sub, _, _, _)) =>
                        sub.terminalState match
                          case Some(reasonCode) =>
                            send(
                              Json.obj(
                                "type" -> "status".asJson,
                                "state" -> "target_closed".asJson,
                                "reasonCode" -> reasonCode.asJson,
                                "lastFrameAvailable" -> true.asJson
                              )
                            ) *> IO(sub.close()).attempt.void *> subRef.set(None).as(None)
                          case None =>
                            val errIo = sub.takeError() match
                              case Some(errCode) =>
                                send(
                                  Json.obj(
                                    "type" -> "status".asJson,
                                    "errorCode" -> errCode.asJson,
                                    "error" -> "窗口隔离捕获不可用（不回退整屏）".asJson
                                  )
                                )
                              case None => IO.unit
                            errIo *> IO(sub.takeFrame()).map {
                              case Some(data) =>
                                val parsed = io.circe.parser.parse(data).getOrElse(Json.obj())
                                val c = parsed.hcursor
                                Some(
                                  WebSocketFrame.Text(
                                    Json
                                      .obj(
                                        "type" -> "frame".asJson,
                                        "data" -> c.get[Json]("data").getOrElse(Json.Null),
                                        "metadata" -> c.get[Json]("metadata").getOrElse(Json.obj())
                                      )
                                      .noSpaces
                                  )
                                )
                              case None => None
                            }
                      case None => IO.pure(None)
                    }
                  }
                  .collect { case Some(frame) => frame }
                response <- wsb.build(Stream.fromQueueUnterminated(outbound).merge(frames), receive)
              yield response
          }
        case req @ GET -> Root / "ws" =>
          // Phase 3b: the unified GatewayAuth criterion under WsAuth — session
          // cookie first, then Bearer (file token; a WsAuth registration note:
          // browsers cannot send Authorization on a WS handshake, so this leg
          // only ever fires for non-browser clients such as CLI/script callers).
          // Stage D retired the two file-token-in-request-target rails (the
          // legacy `nebflow_token` cookie and the token query param) — the
          // handshake is session-cookie driven; a presented-but-invalid high
          // rail still falls through instead of rejecting (see GatewayAuth).
          tokenRef.get
            .flatMap(t => GatewayAuth.authenticate(req, t, sessions, GatewayAuth.Rails.WsAuth))
            .flatMap {
              case None =>
                // 假死座位批 2026-12-03 ⑤：修后只记来源 IP——08:43:42 的
                // `WebSocket auth failed from 127.0.0.1` 无法定位是哪条腿、带了什么
                // （portal 隧道腿? CLI Bearer 腿? 过期 cookie?）。现补**脱敏头摘要**：
                // 白名单头记值（UA/Origin/Referer/转发链/WS 协商），凭据类头只记
                // 「在场 + 长度」（Cookie/Authorization 的值永不落日志），清单封顶。
                logger.warn(
                  s"WebSocket auth failed from ${req.remoteAddr.getOrElse("unknown")}" +
                    s" headers=${WsHandshakeDiagnostics.sanitizedHeaders(req.headers)}"
                ) *>
                  Forbidden("Invalid token")
              case Some(cred) =>
                // 控制台单实例批（2026-10-27）：实例身份 = 门户会话。仅 session-rail
                // 连接参与接管注册表；Bearer rail（CLI/脚本/headless）不注册、不被
                // 通知、不参与竞选——非浏览器客户端没有「实例」语义，零触碰零漂移。
                val takeoverSession: Option[String] = cred match
                  case Credential.ViaSession(record) => Some(record.sessionId)
                  case _ => None
                // 接管误报根修批（2026-11-02）：浏览器稳定身份（`deviceIdentity.js` 的
                // localStorage clientId，随 `/ws?clientId=` 带上）。会话 id 会变（过期/
                // 重座/换浏览器），clientId 不会——接管身份必须以 clientId 为准，会话只
                // 作退路（老缓存页不带参时的既有行为）。无鉴权含义：鉴权仍由上面
                // GatewayAuth 的会话 cookie 决定，伪造 clientId 最坏只是不弹提示。
                val takeoverClient: Option[String] =
                  req.params.get("clientId").map(_.trim).filter(id => id.nonEmpty && id.length <= 128)
                // 同端判据批（2026-11-07 作者报障「手机端反复弹已被其他位置打开」）：接管的
                // 实例身份除 clientId 外还带**端指纹素材**（握手 UA）+ 来源 IP——
                // clientId 是 per-origin/per-profile 的随机 UUID（设备清存储、换入口、
                // 每次 Playwright 临时 profile 都会重新生成），单凭它判「另一处」必然误报。
                // UA 只做端指纹与日志证据位，不参与鉴权（安全边界同 clientId 声明）。
                val wsUa: Option[String] =
                  req.headers.get(CIString("User-Agent")).map(_.head.value.take(256)).filter(_.nonEmpty)
                // 门户身份透传批（方案 A1，2026-10-28）：会话身份快照——session 轨
                // 连接把 SessionRecord 投影（accountSub/origin/sessionId）随接管入账
                // 一起穿进收流管（下方 receivePipe 同一闭包作用域）；Bearer 轨连接恒
                // None ⇒ 消息面行为逐字节不变（takeover 先例同点，同一信任锚：
                // 会话记录 ← 票链 ← link-server AT 验证 + owner 核对）。
                val sessionIdentity: Option[nebflow.bridge.SessionIdentity] = cred match
                  case Credential.ViaSession(record) =>
                    Some(nebflow.bridge.SessionIdentity(record.accountSub, record.origin, record.sessionId))
                  case _ => None
                // R-1b conn-guard：升级受理即 per-IP 检查（拒 ⇒ 可见 429，不静默；
                // 环回恒放行）。入账延后到收流管起跑（下方 guardedReceive 会话
                // scope bracket——升级会话未起跑即未发生，零幽灵计数），回减同
                // scope 配对（releaseWs 凭据 + close/EOF/异常/判死四途同归）。
                // 括号包裹 = 保持原 for 缩进不动（大段受理体零改排）。
                val wsIp = ConnGuard.normalizeIp(req.remoteAddr)
                connGuard.checkWs(wsIp).flatMap {
                  case Some(reason) =>
                    logger.warn(
                      s"conn-guard: WS upgrade rejected ip=$wsIp reason=$reason caps=${connGuard.config.wsPerIpCap}/${connGuard.config.wsTotalCap}"
                    ) *>
                      // conn-event reject（linkdiag 第 1 阶段 2026-12-01）：升级被拒的机器可读行。
                      nebflow.shared.ConnectionEventLog.stateChange(
                        nebflow.shared.ConnectionEvent(
                          "console",
                          "in",
                          wsIp,
                          "-",
                          -1,
                          "reject",
                          reason,
                          "",
                          -1L,
                          -1L
                        )
                      ) *>
                      TooManyRequests(
                        s"Connection guard: WebSocket limit reached ($reason); retry later or contact the operator"
                      )
                  case None => (
                    for
                      // R-960（僵尸会话回收批 · #954 presence 同款平移）：共享装配核
                      // [[WsZombieGuard]]——入站活跃钟 + 10s 判死拍 + deadSig 双侧直达。
                      // console 口径（[[WsZombieGuard.ConsoleLiveness]]）：deadAfter=90s
                      // = 3 × 客户端自 ping 间隔（ws.js HB_INTERVAL_MS=30s，服务端 pong
                      // 应答在 WsSystemHandlers.handlePing）——容忍两拍丢失；后台标签页
                      // 静默回收由 ws.js 唤醒腿（forceReconnect/wake-probe）接住。
                      zombie <- WsZombieGuard.open(WsZombieGuard.ConsoleLiveness)
                      // ── A2 (perf-481): bounded outbound queue ────────────────────
                      // Was `Queue.unbounded`: a slow/stalled subscriber never
                      // applied backpressure, so its queue grew without bound while
                      // the event loop kept paying "serialize + offer" for it.
                      //
                      // The bounded FIFO retains the classification supplied by WsHub.
                      // Only the oldest stream entry may be evicted; control entries
                      // are never removed by an overflow. Full without a candidate
                      // closes through the existing overflow signal.
                      outbound <- WsOutboundBuffer.create(OutboundQueueCapacity)
                      outboundOverflowClosed <- Deferred[IO, Unit]
                      logConnId = java.util.UUID.randomUUID().toString.take(8)
                      overflowDrops = new java.util.concurrent.atomic.AtomicLong(0L)
                      overflowCloses = new java.util.concurrent.atomic.AtomicLong(0L)
                      // console-reconnect-stability（2026-10-28）：pong 旁路队列——
                      // 大帧阵发时心跳应答不再排在本连接 bulk FIFO 之后（机制见
                      // [[ConsolePongLane]]）。有界 16；道满回落既有 FIFO。
                      pongLane <- Queue.bounded[IO, WebSocketFrame](ConsolePongLane.Capacity)

                      perConnWsSend = (text: String, isStream: Boolean) =>
                        outbound.enqueue(WebSocketFrame.Text(text), isStream).flatMap {
                          case WsOutboundBuffer.Accepted => IO.unit
                          case WsOutboundBuffer.Evicted =>
                            IO { overflowDrops.incrementAndGet(); wsHub.noteOverflowDrop() }
                          case WsOutboundBuffer.Full =>
                            IO { overflowCloses.incrementAndGet(); wsHub.noteOverflowClose() } *>
                              outboundOverflowClosed.complete(()).void
                        }
                      // 在带身份声明（握手 query 不可靠批 2026-11-03）：本连接的实例
                      // 键读数——初值 = 握手腿（query 可用时已是身份键；隧道脸无 query
                      // = 会话退路键）。identify 帧到达后经 onIdentify 迁移并写回，
                      // 内容闸随读数换轨（None = Bearer 轨/总闸关，直通）。
                      takeoverHolderRef = new java.util.concurrent.atomic.AtomicReference[Option[String]](
                        takeoverSession.map(sid => ConsoleTakeover.holderOf(sid, takeoverClient))
                      )
                      // 单实例四修批（2026-10-29 作者令 · 隐私面）：被顶出连接的
                      // 内容帧闸——ConsoleTakeover.gateFrame 按**实例**裁决（owner 非本
                      // 实例 ⇒ 只放行 takeover/takeoverResult 接管协议帧，对话内容帧
                      // 断喂）。误报根修批（2026-11-02）：闸键与入账键同为 holder
                      // （clientId 优先），否则同浏览器换会话后自己的新连接会被自己掐死。
                      // Bearer 轨（takeoverSession=None）与总闸关闭 ⇒ 恒放行（零漂移）。
                      // 心跳面不受影响：pong 走 perConnJsonSend 旁路，不经本闸。
                      // 在带声明批：闸键改读本连接实例键（握手腿初值 / identify 换轨）。
                      gatedWsSend = (text: String, isStream: Boolean) =>
                        takeoverHolderRef.get match
                          case None => perConnWsSend(text, isStream)
                          case Some(holder) =>
                            takeover.gateFrame(holder, text).flatMap {
                              case true => perConnWsSend(text, isStream)
                              case false => IO.unit
                            }
                      hubConnId <- wsHub.register(gatedWsSend)

                      // A1: the hub now hands connections pre-serialized text. The
                      // handlers below (message dispatch, session list, the explorer
                      // watch table) still reason in Json, so they get an adapter that
                      // serializes on the way in — the point of A1 is that the *fan-out*
                      // no longer re-serializes per connection, not that Json is banned.
                      perConnJsonSend = (json: io.circe.Json) =>
                        // pong 走旁路（[[ConsolePongLane]]）：道满才回落既有 FIFO
                        // （overflow 政策同其余控制帧），其余帧路径逐字不变。
                        if ConsolePongLane.isPong(json) then
                          pongLane.tryOffer(WebSocketFrame.Text(json.noSpaces)).flatMap {
                            case true => IO.unit
                            case false => perConnWsSend(json.noSpaces, false)
                          }
                        else perConnWsSend(json.noSpaces, WsHub.isStreamFrame(json))

                      // 可见活动闸（同端判据批 B）：本连接的最近入站时刻（最密 5s 一次写，
                      // 节流在客户端侧同款纪律）——「被顶的端是不是真的还在看」只认这个证据，
                      // 不认「连接还挂在账上」（僵尸连接不算在看）。
                      lastNoteMs = new java.util.concurrent.atomic.AtomicLong(0L)
                      noteConsoleActivity: IO[Unit] =
                        if takeoverSession.isEmpty then IO.unit
                        else
                          IO {
                            val now = System.currentTimeMillis()
                            if now - lastNoteMs.get() >= 5000L then
                              lastNoteMs.set(now)
                              true
                            else false
                          }.flatMap(fire => if fire then takeover.noteActivity(hubConnId) else IO.unit)

                      // explorer-rt (chain-n-1981ce87): one watch-subscription table per
                      // connection. Chained into the finalizer below — a dropped
                      // connection releases every WatchService it registered.
                      watchSession = new ExplorerWatchSession(perConnJsonSend, logger)

                      // R-960：收流管装配走共享核 guardedReceive——acquire 进会话 fs2
                      // scope（收流管起跑 = 升级会话起跑才计槽，R-1b 升级期幽灵洞结构
                      // 封死；入账时点从「build 前」后移到「会话起跑」，与 #954 presence
                      // 同款）；release 同 scope 配对恰好一次；任何入站帧（含 ping/pong
                      // 与未知帧型）先触碰活跃钟再进协议分发。面内保留：消息分发与
                      // unregister/watchSession.close finalizer。
                      receivePipe: Pipe[IO, WebSocketFrame, Unit] = zombie.guardedReceive(
                        connGuard.acquireWs(wsIp),
                        connGuard.releaseWs
                      )(
                        _.evalMap {
                          case WebSocketFrame.Text(text, _) =>
                            // 控制台在用判据（2026-11-05）：页面上有任何交互流量 ⇒ 作者
                            // 此刻就在用控制台（比「连接还在」更硬——僵尸连接不算在用）。
                            // 节流写（最密 5s 一次），绝不失败、绝不拦帧。
                            ConsoleActivity.touch("ws-frame") *> noteConsoleActivity *> {
                              // 控制台单实例批：retake 帧前置拦截——连接身份（connId→session）
                              // 只在本管上有（WsDispatchCtx 不携带），故不走 WsDispatch 注册表。
                              // 总闸关闭时 isRetakeFrame 恒 false 侧不成立，故显式以
                              // takeover.enabled 判：关闭 ⇒ 帧走既有未知类型回退（零漂移）。
                              // 在带身份声明（握手 query 不可靠批 2026-11-03）：握手腿与
                              // 声明腿同键（holderOf）⇒ 闭包三态经下方识别后归还本管、
                              // 后续帧照常进常规分派（takeoverIdentify 不是常规帧型）。
                              val handled =
                                if takeover.enabled && ConsoleTakeover.isRetakeFrame(text) then
                                  takeover.handleRetake(hubConnId, perConnJsonSend)
                                else if takeover.enabled && ConsoleTakeover.isAckFrame(text) then
                                  // 接管通知确认（补推账清账）：客户端渲染后回 at，服务端只认同 at。
                                  ConsoleTakeover.ackAt(text).fold(IO.unit)(at => takeover.ackNotice(hubConnId, at))
                                else if takeover.enabled && ConsoleTakeover.isRecoveryAckFrame(text) then
                                  // 假死座位批（2026-12-03）自愈提示回执：纯消音面（服务端
                                  // 未对 recovery 记账，帧收下即 done）——独立型避免与
                                  // takeoverAck 的接管补推账互相误清。
                                  IO.unit
                                else if ConsoleTakeover.isIdentifyFrame(text) then
                                  val record = io.circe.parser.parse(text).toOption.fold(IO.unit) { frame =>
                                    new nebflow.core.scheduler.DeviceZoneReports(nebflow.shared.PathUtil.dataRoot)
                                      .recordIdentify(frame, authenticated = true, System.currentTimeMillis())
                                  }
                                  record *> (if !takeover.enabled then IO.unit
                                             else
                                               (ConsoleTakeover.declaredClientId(text), takeoverSession) match
                                                 case (Some(cid), Some(sid)) =>
                                                   val meta = ConsoleTakeover.ClientMeta(
                                                     clientId = Some(cid),
                                                     ua = wsUa,
                                                     ip = Some(wsIp),
                                                     automatedDeclared = ConsoleTakeover.declaredAutomated(text),
                                                     // 座位误判批（2026-12-06）：回前台的续租申报
                                                     // （客户端实测后台时长）随身份帧上行；0 = 普通接入。
                                                     hiddenMs = ConsoleTakeover.declaredHiddenMs(text)
                                                   )
                                                   takeover.onIdentifyDeclared(sid, hubConnId, Some(meta)).flatMap {
                                                     h =>
                                                       IO(takeoverHolderRef.set(h))
                                                   }
                                                 case _ => IO.unit)
                                // 门户身份透传批（方案 A1）：本连接的会话身份随帧进消息
                                // 分发（两处消费点：typeless 腿 + immediateInput 腿——
                                // 后者经 wsDispatchContext 闭包）。Bearer 轨恒 None。
                                else if parsedJson(text).hcursor
                                    .get[String]("type")
                                    .toOption
                                    .contains("browserTakeoverTicket")
                                then
                                  val origin =
                                    req.headers.headers.find(_.name.toString.equalsIgnoreCase("Origin")).map(_.value)
                                  val host = req.headers.headers
                                    .find(_.name.toString.equalsIgnoreCase("Host"))
                                    .map(_.value)
                                    .getOrElse("")
                                  val requestId =
                                    parsedJson(text).hcursor.get[String]("correlationId").toOption.getOrElse("")
                                  (OwnerIdentity.localAnchor, AskHostLedger.requestState(requestId)).tupled.flatMap {
                                    (anchor, state) =>
                                      val owner = BrowserTakeoverAuth
                                        .allowed(sessionIdentity.map(_.accountSub), anchor.map(_.sub))
                                      val allowedOrigin =
                                        BrowserTakeoverAuth.validOrigin(origin, host, HealthRoutes.allowedProbeOrigins)
                                      val eligible = state
                                        .filter(s =>
                                          (s.terminal.isEmpty || s.terminal.exists(
                                            _.isInstanceOf[AskHostLedger.Terminal.TimedOut]
                                          )) && s.lateReplies.isEmpty
                                        )
                                        .flatMap(s =>
                                          AskHostTool.takeoverSession(s.question).map(session => (s, session))
                                        )
                                        .filter { case (s, session) =>
                                          nebflow.core.browser.BrowserSessions.takeoverRegistry
                                            .ownedBy(session, s.pending.workerSession)
                                        }
                                      if !owner || !allowedOrigin || eligible.isEmpty then
                                        perConnJsonSend(
                                          Json.obj(
                                            "type" -> "browserTakeoverTicketResult".asJson,
                                            "correlationId" -> requestId.asJson,
                                            "error" -> "接管请求未授权或不可用".asJson
                                          )
                                        )
                                      else
                                        val (s, session) = eligible.get
                                        val tabId = AskHostTool.takeoverTab(s.question)
                                        val ticket = browserTakeoverTickets
                                          .issue(s.pending.correlationId, s.pending.workerSession, session, tabId)
                                        val regName = nebflow.core.delegate.DelegateRegistry
                                          .find(s.pending.workerSession)
                                          .flatMap(_.name)
                                          .map(_.trim)
                                          .filter(_.nonEmpty)
                                        val agentNameIO = regName match
                                          case Some(n) => IO.pure(Some(n))
                                          case None =>
                                            sessionStore
                                              .getSessionMeta(s.pending.workerSession)
                                              .map(_.flatMap(m => m.agentName.orElse(Some(m.name))).filter(_.nonEmpty))
                                        agentNameIO.flatMap { agentNameOpt =>
                                          perConnJsonSend(
                                            Json.obj(
                                              "type" -> "browserTakeoverTicketResult".asJson,
                                              "correlationId" -> requestId.asJson,
                                              "ticket" -> ticket.asJson,
                                              "session" -> session.asJson,
                                              "tabId" -> tabId.asJson,
                                              "agentSessionId" -> s.pending.workerSession.asJson,
                                              "agentName" -> agentNameOpt.asJson
                                            )
                                          )
                                        }
                                  }
                                // BU 按需围观入口批 · 支1（2026-12-02）：围观票发放——面板行
                                // 围观钮点击时前端索票（一次一票、120 秒、只驻内存）。闸与接管
                                // 索票同款：owner 锚 + 可信 Origin；会话判据 = 该 agent 名下有
                                // 在线浏览器会话（归属登记 ∩ 在线，无主/掉线一律不可围观）。
                                else if parsedJson(text).hcursor
                                    .get[String]("type")
                                    .toOption
                                    .contains("browserWatchTicket")
                                then
                                  val origin =
                                    req.headers.headers.find(_.name.toString.equalsIgnoreCase("Origin")).map(_.value)
                                  val host = req.headers.headers
                                    .find(_.name.toString.equalsIgnoreCase("Host"))
                                    .map(_.value)
                                    .getOrElse("")
                                  val reqCursor = parsedJson(text).hcursor
                                  val agentSessionId = reqCursor.get[String]("agentSessionId").toOption.getOrElse("")
                                  val reqSession =
                                    reqCursor.get[String]("session").toOption.map(_.trim).filter(_.nonEmpty)
                                  val reqTabId = reqCursor.get[String]("tabId").toOption.map(_.trim).filter(_.nonEmpty)
                                  OwnerIdentity.localAnchor.flatMap { anchor =>
                                    val owner = BrowserTakeoverAuth
                                      .allowed(sessionIdentity.map(_.accountSub), anchor.map(_.sub))
                                    val allowedOrigin =
                                      BrowserTakeoverAuth.validOrigin(origin, host, HealthRoutes.allowedProbeOrigins)
                                    val sessionsOwned =
                                      if owner && allowedOrigin then
                                        try nebflow.core.browser.BrowserSessions.watchableSessionsOf(agentSessionId)
                                        catch case _: Exception => Nil
                                      else Nil
                                    val targetSessionOpt = reqSession match
                                      case Some(rs) => sessionsOwned.find(_ == rs)
                                      case None => sessionsOwned.headOption
                                    targetSessionOpt match
                                      case None =>
                                        perConnJsonSend(
                                          Json.obj(
                                            "type" -> "browserWatchTicketResult".asJson,
                                            "agentSessionId" -> agentSessionId.asJson,
                                            "error" -> "暂无活跃浏览器会话".asJson
                                          )
                                        )
                                      case Some(targetSession) =>
                                        val resolvedTabId = reqTabId.orElse {
                                          try
                                            nebflow.core.browser.BrowserSessions
                                              .livePageTargets(targetSession)
                                              .lastOption
                                              .map(_.id)
                                              .filter(_.nonEmpty)
                                          catch case _: Exception => None
                                        }
                                        val ticket =
                                          browserWatchTickets
                                            .issue("watch", agentSessionId, targetSession, resolvedTabId)
                                        perConnJsonSend(
                                          Json.obj(
                                            "type" -> "browserWatchTicketResult".asJson,
                                            "agentSessionId" -> agentSessionId.asJson,
                                            "session" -> targetSession.asJson,
                                            "tabId" -> resolvedTabId.asJson,
                                            "ticket" -> ticket.asJson
                                          )
                                        )
                                  }
                                // BU 按需围观入口批 · 支4：AskHost 接管请求 Pop 卡的状态查询
                                // ——卡面状态行（等待中/已超时）的单一权威读数。设计稿 §五：
                                // 「超时后卡面状态行如实翻面」；引擎在 30 分钟等待窗耗尽时**不推送**
                                // （core → gateway 推送会造反向分层边），前端在可见期轻轮询本查询，
                                // 账本就是唯一真相。只读：correlationId 是卡面已持有的锚，回执只有
                                // 状态词（无正文、无凭据、无票）。
                                else if parsedJson(text).hcursor
                                    .get[String]("type")
                                    .toOption
                                    .contains("askhostState")
                                then
                                  val correlationId =
                                    parsedJson(text).hcursor.get[String]("correlationId").toOption.getOrElse("")
                                  AskHostLedger.requestState(correlationId).flatMap { state =>
                                    perConnJsonSend(
                                      Json.obj(
                                        "type" -> "askhostStateResult".asJson,
                                        "correlationId" -> correlationId.asJson,
                                        "state" -> WebSocketRoutes.askhostCardState(state).asJson
                                      )
                                    )
                                  }
                                else if parsedJson(text).hcursor
                                    .get[String]("type")
                                    .toOption
                                    .contains("liveSessions")
                                then
                                  val origin =
                                    req.headers.headers.find(_.name.toString.equalsIgnoreCase("Origin")).map(_.value)
                                  val host = req.headers.headers
                                    .find(_.name.toString.equalsIgnoreCase("Host"))
                                    .map(_.value)
                                    .getOrElse("")
                                  val reqCursor = parsedJson(text).hcursor
                                  val filterAgentSid =
                                    reqCursor.get[String]("agentSessionId").toOption.map(_.trim).filter(_.nonEmpty)
                                  OwnerIdentity.localAnchor.flatMap { anchor =>
                                    val ownerOk = BrowserTakeoverAuth
                                      .allowed(sessionIdentity.map(_.accountSub), anchor.map(_.sub))
                                    val originOk =
                                      BrowserTakeoverAuth.validOrigin(origin, host, HealthRoutes.allowedProbeOrigins)
                                    if !ownerOk || !originOk then
                                      perConnJsonSend(
                                        Json.obj(
                                          "type" -> "liveSessionsResult".asJson,
                                          "sessions" -> Json.arr(),
                                          "error" -> "未授权".asJson
                                        )
                                      )
                                    else
                                      IO.blocking {
                                        val ownerKey =
                                          anchor.map(_.sub).orElse(sessionIdentity.map(_.accountSub)).getOrElse("local")
                                        val activeSids = filterAgentSid match
                                          case Some(sid) => List(sid)
                                          case None =>
                                            nebflow.core.browser.BrowserSessions.takeoverRegistry.activeOwners()
                                        activeSids.foreach { sid =>
                                          val agentName = nebflow.core.delegate.DelegateRegistry
                                            .find(sid)
                                            .flatMap(_.name)
                                            .map(_.trim)
                                            .filter(_.nonEmpty)
                                          val liveSessions =
                                            nebflow.core.browser.BrowserSessions.watchableSessionsOf(sid)
                                          liveSessions.foreach { bSession =>
                                            val targets = nebflow.core.browser.BrowserSessions.livePageTargets(bSession)
                                            targets.foreach { t =>
                                              val pending =
                                                nebflow.core.tools.AskHostLedger.pendingTakeoverId(bSession, Some(t.id))
                                              nebflow.core.livesession.LiveSessions.registry.registerTarget(
                                                owner = ownerKey,
                                                taskSessionId = sid,
                                                kind = nebflow.core.livesession.LiveKind.Bu,
                                                deviceId = "local",
                                                targetKey = s"$bSession:${t.id}",
                                                agentName = agentName,
                                                title = t.title,
                                                redactedUrl = Some(nebflow.core.browser.BrowserPolicy.redactUrl(t.url)),
                                                pendingAskHostId = pending,
                                                canObserve = true,
                                                canTakeover = pending.isDefined
                                              )
                                            }
                                          }
                                        }
                                        val list = nebflow.core.livesession.LiveSessions.registry.listForOwner(
                                          ownerKey,
                                          filterAgentSid.map(Set(_))
                                        )
                                        Json.obj(
                                          "type" -> "liveSessionsResult".asJson,
                                          "sessions" -> list.asJson,
                                          "capabilities" -> Json.obj(
                                            "bu" -> Json.obj("observe" -> true.asJson, "takeover" -> true.asJson),
                                            "cu" -> Json.obj(
                                              "observe" -> cuWindowSource.isWindowsPlatform.asJson,
                                              "takeover" -> false.asJson,
                                              "platform" -> cuWindowSource.platformName.asJson,
                                              "reason" -> (if cuWindowSource.isWindowsPlatform then Json.Null
                                                           else "当前平台未验证 CU 实时窗口观察，默认不开放".asJson)
                                            )
                                          )
                                        )
                                      }.flatMap(perConnJsonSend)
                                  }
                                else if parsedJson(text).hcursor
                                    .get[String]("type")
                                    .toOption
                                    .contains("cuListWindows")
                                then
                                  val origin =
                                    req.headers.headers.find(_.name.toString.equalsIgnoreCase("Origin")).map(_.value)
                                  val host = req.headers.headers
                                    .find(_.name.toString.equalsIgnoreCase("Host"))
                                    .map(_.value)
                                    .getOrElse("")
                                  val reqCursor = parsedJson(text).hcursor
                                  val deviceId =
                                    reqCursor
                                      .get[String]("deviceId")
                                      .toOption
                                      .map(_.trim)
                                      .filter(_.nonEmpty)
                                      .getOrElse("local")
                                  OwnerIdentity.localAnchor.flatMap { anchor =>
                                    val ownerOk = BrowserTakeoverAuth
                                      .allowed(sessionIdentity.map(_.accountSub), anchor.map(_.sub))
                                    val originOk =
                                      BrowserTakeoverAuth.validOrigin(origin, host, HealthRoutes.allowedProbeOrigins)
                                    if !ownerOk || !originOk then
                                      perConnJsonSend(
                                        Json.obj(
                                          "type" -> "cuListWindowsResult".asJson,
                                          "deviceId" -> deviceId.asJson,
                                          "platform" -> cuWindowSource.platformName.asJson,
                                          "supported" -> false.asJson,
                                          "unsupportedReason" -> "UNAUTHORIZED".asJson,
                                          "error" -> "未授权".asJson,
                                          "windows" -> Json.arr()
                                        )
                                      )
                                    else if !cuWindowSource.isWindowsPlatform then
                                      perConnJsonSend(
                                        Json.obj(
                                          "type" -> "cuListWindowsResult".asJson,
                                          "deviceId" -> deviceId.asJson,
                                          "platform" -> cuWindowSource.platformName.asJson,
                                          "supported" -> false.asJson,
                                          "unsupportedReason" -> "UNSUPPORTED_PLATFORM".asJson,
                                          "error" -> "当前平台未验证 CU 实时窗口观察，默认不开放".asJson,
                                          "windows" -> Json.arr()
                                        )
                                      )
                                    else
                                      cuWindowSource.listWindows.flatMap {
                                        case Left(err) =>
                                          perConnJsonSend(
                                            Json.obj(
                                              "type" -> "cuListWindowsResult".asJson,
                                              "deviceId" -> deviceId.asJson,
                                              "platform" -> cuWindowSource.platformName.asJson,
                                              "supported" -> true.asJson,
                                              "error" -> err.asJson,
                                              "windows" -> Json.arr()
                                            )
                                          )
                                        case Right(rows) =>
                                          val winsJson = rows.map { w =>
                                            Json.obj(
                                              "targetKey" -> w.targetKey.asJson,
                                              "app" -> w.app.asJson,
                                              "title" -> w.title.asJson,
                                              "hwnd" -> w.hwnd.asJson,
                                              "pid" -> w.pid.asJson,
                                              "processStartTimeMs" -> w.processStartTimeMs.asJson,
                                              "rect" -> Json.obj(
                                                "x" -> w.x.asJson,
                                                "y" -> w.y.asJson,
                                                "w" -> w.w.asJson,
                                                "h" -> w.h.asJson
                                              )
                                            )
                                          }
                                          perConnJsonSend(
                                            Json.obj(
                                              "type" -> "cuListWindowsResult".asJson,
                                              "deviceId" -> deviceId.asJson,
                                              "platform" -> cuWindowSource.platformName.asJson,
                                              "supported" -> true.asJson,
                                              "windows" -> winsJson.asJson
                                            )
                                          )
                                      }
                                  }
                                else if parsedJson(text).hcursor
                                    .get[String]("type")
                                    .toOption
                                    .contains("cuSelectTarget")
                                then
                                  val origin =
                                    req.headers.headers.find(_.name.toString.equalsIgnoreCase("Origin")).map(_.value)
                                  val host = req.headers.headers
                                    .find(_.name.toString.equalsIgnoreCase("Host"))
                                    .map(_.value)
                                    .getOrElse("")
                                  val c = parsedJson(text).hcursor
                                  val sid = c
                                    .get[String]("taskSessionId")
                                    .toOption
                                    .map(_.trim)
                                    .filter(_.nonEmpty)
                                    .getOrElse("local")
                                  val dev =
                                    c.get[String]("deviceId").toOption.map(_.trim).filter(_.nonEmpty).getOrElse("local")
                                  val app = c.get[String]("app").toOption.map(_.trim).getOrElse("")
                                  val title = c.get[String]("title").toOption.map(_.trim).getOrElse(app)
                                  val hwndOpt = c.get[Long]("hwnd").toOption.filter(_ != 0L)
                                  val pidOpt = c.get[Long]("pid").toOption.filter(_ > 0L)
                                  val startOpt = c.get[Long]("processStartTimeMs").toOption.filter(_ > 0L)
                                  OwnerIdentity.localAnchor.flatMap { anchor =>
                                    val ownerOk = BrowserTakeoverAuth
                                      .allowed(sessionIdentity.map(_.accountSub), anchor.map(_.sub))
                                    val originOk =
                                      BrowserTakeoverAuth.validOrigin(origin, host, HealthRoutes.allowedProbeOrigins)
                                    if !ownerOk || !originOk then
                                      perConnJsonSend(
                                        Json.obj(
                                          "type" -> "cuSelectTargetResult".asJson,
                                          "errorCode" -> "UNAUTHORIZED".asJson,
                                          "error" -> "未授权".asJson
                                        )
                                      )
                                    else if !cuWindowSource.isWindowsPlatform then
                                      perConnJsonSend(
                                        Json.obj(
                                          "type" -> "cuSelectTargetResult".asJson,
                                          "errorCode" -> "UNSUPPORTED_PLATFORM".asJson,
                                          "error" -> "当前平台未验证 CU 实时窗口观察，默认不开放".asJson
                                        )
                                      )
                                    else if nebflow.core.desktop.DesktopPolicy.isHostName(app) then
                                      perConnJsonSend(
                                        Json.obj(
                                          "type" -> "cuSelectTargetResult".asJson,
                                          "errorCode" -> "HOST_PROTECTED".asJson,
                                          "error" -> "宿主进程受保护，禁止观察".asJson
                                        )
                                      )
                                    else
                                      (hwndOpt, pidOpt, startOpt) match
                                        case (Some(hwnd), Some(pid), Some(startMs)) =>
                                          cuWindowSource.probeWindowAlive(hwnd, pid, startMs).flatMap {
                                            case Right(true) =>
                                              val ownerKey = anchor
                                                .map(_.sub)
                                                .orElse(sessionIdentity.map(_.accountSub))
                                                .getOrElse("local")
                                              val targetKey =
                                                s"hwnd:${java.lang.Long.toHexString(hwnd)}:pid:$pid:start:$startMs"
                                              val agentName = nebflow.core.delegate.DelegateRegistry
                                                .find(sid)
                                                .flatMap(_.name)
                                                .map(_.trim)
                                                .filter(_.nonEmpty)
                                              val id = nebflow.core.livesession.LiveSessions.registry.registerTarget(
                                                owner = ownerKey,
                                                taskSessionId = sid,
                                                kind = nebflow.core.livesession.LiveKind.Cu,
                                                deviceId = dev,
                                                targetKey = targetKey,
                                                agentName = agentName,
                                                title = if title.nonEmpty then title else app,
                                                canObserve = true,
                                                canTakeover = false,
                                                agentActive = true
                                              )
                                              nebflow.core.livesession.LiveSessions.registry
                                                .authorizeObserver(
                                                  ownerKey,
                                                  nebflow.core.livesession.LiveKind.Cu,
                                                  sid,
                                                  dev,
                                                  targetKey,
                                                  Some(id.generation)
                                                ) match
                                                case Right(summary) =>
                                                  perConnJsonSend(
                                                    Json.obj(
                                                      "type" -> "cuSelectTargetResult".asJson,
                                                      "summary" -> summary.asJson
                                                    )
                                                  )
                                                case Left(err) =>
                                                  perConnJsonSend(
                                                    Json.obj(
                                                      "type" -> "cuSelectTargetResult".asJson,
                                                      "errorCode" -> err.code.asJson,
                                                      "error" -> err.message.asJson
                                                    )
                                                  )
                                            case _ =>
                                              perConnJsonSend(
                                                Json.obj(
                                                  "type" -> "cuSelectTargetResult".asJson,
                                                  "errorCode" -> "TARGET_GONE".asJson,
                                                  "error" -> "目标窗口已关闭或不存在".asJson
                                                )
                                              )
                                          }
                                        case _ =>
                                          perConnJsonSend(
                                            Json.obj(
                                              "type" -> "cuSelectTargetResult".asJson,
                                              "errorCode" -> "TARGET_GONE".asJson,
                                              "error" -> "缺少有效的窗口身份三元组 (hwnd/pid/processStartTimeMs)".asJson
                                            )
                                          )
                                  }
                                else if parsedJson(text).hcursor
                                    .get[String]("type")
                                    .toOption
                                    .contains("cuWatchTicket")
                                then
                                  val origin =
                                    req.headers.headers.find(_.name.toString.equalsIgnoreCase("Origin")).map(_.value)
                                  val host = req.headers.headers
                                    .find(_.name.toString.equalsIgnoreCase("Host"))
                                    .map(_.value)
                                    .getOrElse("")
                                  val c = parsedJson(text).hcursor
                                  val sid = c
                                    .get[String]("taskSessionId")
                                    .toOption
                                    .map(_.trim)
                                    .filter(_.nonEmpty)
                                    .getOrElse("local")
                                  val dev =
                                    c.get[String]("deviceId").toOption.map(_.trim).filter(_.nonEmpty).getOrElse("local")
                                  val targetKey = c.get[String]("targetKey").toOption.map(_.trim).getOrElse("")
                                  val genOpt = c.get[Long]("generation").toOption
                                  def parseTargetKey(tk: String): Option[(Long, Long, Long)] =
                                    tk.split(":", -1).toList match
                                      case List("hwnd", hex, "pid", pidS, "start", startS) =>
                                        for
                                          hwnd <- scala.util.Try(java.lang.Long.parseUnsignedLong(hex, 16)).toOption
                                          pid <- pidS.toLongOption
                                          startMs <- startS.toLongOption
                                        yield (hwnd, pid, startMs)
                                      case _ => None
                                  OwnerIdentity.localAnchor.flatMap { anchor =>
                                    val ownerOk = BrowserTakeoverAuth
                                      .allowed(sessionIdentity.map(_.accountSub), anchor.map(_.sub))
                                    val originOk =
                                      BrowserTakeoverAuth.validOrigin(origin, host, HealthRoutes.allowedProbeOrigins)
                                    if !ownerOk || !originOk then
                                      perConnJsonSend(
                                        Json.obj(
                                          "type" -> "cuWatchTicketResult".asJson,
                                          "errorCode" -> "UNAUTHORIZED".asJson,
                                          "error" -> "未授权".asJson
                                        )
                                      )
                                    else if !cuWindowSource.isWindowsPlatform then
                                      perConnJsonSend(
                                        Json.obj(
                                          "type" -> "cuWatchTicketResult".asJson,
                                          "errorCode" -> "UNSUPPORTED_PLATFORM".asJson,
                                          "error" -> "当前平台未验证 CU 实时窗口观察，默认不开放".asJson
                                        )
                                      )
                                    else
                                      val ownerKey =
                                        anchor.map(_.sub).orElse(sessionIdentity.map(_.accountSub)).getOrElse("local")
                                      (
                                        nebflow.core.livesession.LiveSessions.registry.authorizeObserver(
                                          ownerKey,
                                          nebflow.core.livesession.LiveKind.Cu,
                                          sid,
                                          dev,
                                          targetKey,
                                          genOpt
                                        ),
                                        parseTargetKey(targetKey)
                                      ) match
                                        case (Left(reason), _) =>
                                          perConnJsonSend(
                                            Json.obj(
                                              "type" -> "cuWatchTicketResult".asJson,
                                              "errorCode" -> reason.code.asJson,
                                              "error" -> reason.message.asJson
                                            )
                                          )
                                        case (Right(_), None) =>
                                          perConnJsonSend(
                                            Json.obj(
                                              "type" -> "cuWatchTicketResult".asJson,
                                              "errorCode" -> "TARGET_GONE".asJson,
                                              "error" -> "目标窗口标识无效".asJson
                                            )
                                          )
                                        case (Right(summary), Some((hwnd, pid, startMs))) =>
                                          cuWindowSource.probeWindowAlive(hwnd, pid, startMs).flatMap {
                                            case Right(true) =>
                                              val ticket = cuWatchTickets.issue(
                                                s"${summary.identity.generation}:$hwnd:$pid:$startMs",
                                                sid,
                                                dev,
                                                Some(targetKey)
                                              )
                                              perConnJsonSend(
                                                Json.obj(
                                                  "type" -> "cuWatchTicketResult".asJson,
                                                  "taskSessionId" -> sid.asJson,
                                                  "deviceId" -> dev.asJson,
                                                  "targetKey" -> targetKey.asJson,
                                                  "stableId" -> summary.identity.stableId.asJson,
                                                  "generation" -> summary.identity.generation.asJson,
                                                  "kind" -> "cu".asJson,
                                                  "readonly" -> true.asJson,
                                                  "ticket" -> ticket.asJson
                                                )
                                              )
                                            case _ =>
                                              nebflow.core.livesession.LiveSessions.registry.invalidateTarget(
                                                nebflow.core.livesession.LiveKind.Cu,
                                                sid,
                                                dev,
                                                targetKey,
                                                "TARGET_GONE"
                                              )
                                              perConnJsonSend(
                                                Json.obj(
                                                  "type" -> "cuWatchTicketResult".asJson,
                                                  "errorCode" -> "TARGET_GONE".asJson,
                                                  "error" -> "目标窗口已关闭或不存在".asJson
                                                )
                                              )
                                          }
                                  }
                                else if parsedJson(text).hcursor
                                    .get[String]("type")
                                    .toOption
                                    .contains("cuTakeoverRequest")
                                then
                                  perConnJsonSend(
                                    Json.obj(
                                      "type" -> "cuTakeoverRequestResult".asJson,
                                      "errorCode" -> nebflow.core.livesession.TakeoverRejectReason.TakeoverDisabledM2.code.asJson,
                                      "error" -> nebflow.core.livesession.TakeoverRejectReason.TakeoverDisabledM2.message.asJson
                                    )
                                  )
                                else handleMessage(text, perConnJsonSend, watchSession, sessionIdentity, Some(cred))
                              handled.handleErrorWith { e =>
                                logger.error(s"WebSocket message handler error: ${e.getMessage}", e)
                                IO.unit
                              }
                            }
                          case _ => IO.unit
                        }.onFinalize(
                          wsHub.unregister(hubConnId) *> watchSession.close() *>
                            // 控制台单实例批：连接出账（只摘连接账——掉线 ≠ 让位，owner
                            // 不动、零出帧；#960 判死回收经本 finalizer 同样不触发提示）。
                            takeover.onDisconnect(hubConnId) *>
                            IO((overflowDrops.get(), overflowCloses.get())).flatMap { case (drops, closes) =>
                              if drops + closes == 0 then IO.unit
                              else
                                logger.warn(
                                  s"WebSocket outbound overflow conn=$logConnId capacity=$OutboundQueueCapacity " +
                                    s"evicted=$drops full=$closes"
                                )
                            }
                        )
                      )

                      // sendStream: read from outbound queue, send via WebSocket.
                      // Client disconnects are expected (browser tab close, network change) and
                      // produce IOException during write. Catch and swallow gracefully.
                      //
                      // A2: the stream races the queue against the overflow signal, so a
                      // control frame hitting a full queue actually ENDS the stream
                      // (the socket closes and the client reconnects + resyncs) instead
                      // of the frame being silently discarded. `interruptWhen` cancels
                      // the queue side on completion, and the server's own WebSocket
                      // close handling runs the receive pipe's finalizer.
                      //
                      // R-960：拆线道收敛至共享核 guardedSend——既有 overflow 中断之上
                      // 叠判死中断（send 侧直达 ⇒ ember 写 close 帧）并把 10s 判死腿挂
                      // 同一会话作用域（连接在则拍在，连接亡则拍亡）。
                      sendStream = zombie.guardedSend(
                        ConsolePongLane.prioritized(
                          data = Stream
                            .repeatEval(outbound.take)
                            .handleErrorWith { e =>
                              Stream.eval(logger.debug(s"WebSocket send stream closed: ${e.getMessage}")).drain
                            },
                          control = Stream.fromQueueUnterminated(pongLane)
                        ),
                        outboundOverflowClosed
                      )(onDead =
                        silentMs =>
                          // 与 presence 面同格式审计行（conn-guard: … recycled … slot released）。
                          logger.warn(
                            s"conn-guard: console zombie recycled ip=$wsIp silentMs=$silentMs — " +
                              s"slot released (heartbeat dead-detection)"
                          ) *>
                            // conn-event down：心跳判死（silentMs = 入向沉默毫秒）。
                            nebflow.shared.ConnectionEventLog.stateChange(
                              nebflow.shared.ConnectionEvent(
                                "console",
                                "in",
                                wsIp,
                                logConnId,
                                -1,
                                "down",
                                "heartbeat-dead",
                                s"$silentMs",
                                -1L,
                                -1L
                              )
                            )
                      )
                      _ <- logger.info(s"WebSocket client connected conn=$logConnId") *>
                        // conn-event up：控制台/网页会话建立（linkId=connId）。
                        nebflow.shared.ConnectionEventLog.stateChange(
                          nebflow.shared.ConnectionEvent(
                            "console",
                            "in",
                            wsIp,
                            logConnId,
                            -1,
                            "up",
                            "open",
                            "",
                            -1L,
                            -1L
                          )
                        )
                      // 控制台在用判据（工作过程中开新标签页批 2026-11-05）：连接建立
                      // = 「控制台真的在用」的服务端事实之一，落一笔标记件（节流写，
                      // 绝不失败）——boot/focus 两条开门腿据此抑制自动开门。
                      _ <- ConsoleActivity.touch("ws-connect")
                      thinkingCfg <- sharedResources.thinkingConfigRef.get
                      workScheduleCfg <- sharedResources.freezeScheduleRef.get
                      skipUntil <- sharedResources.freezeSkipUntilRef.get
                      sttSvc <- sttServiceRef.get
                      // 统一更新收敛闭环（M3 ③④）：连接初始态即携带更新状态快照
                      // （自报版本/构建/通道 + 最近挂账与决策）——面板更新卡纯订阅 +
                      // 快照，零轮询。未装配 ⇒ 空对象，帧形零变化。
                      updateSnapshot <- sharedResources.updateConvergence
                        .traverse(_.stateJson)
                        .map(_.flatten)
                      // 全设备统一更新（fleet 批 2026-11-01）：连接初始态并「fleetUpdate」
                      // 快照——状态卡纯订阅 + 快照，刷新/重连/换设备后自动接续，零轮询。
                      // 未装配 ⇒ 空对象，帧形零变化（与上面 updateSnapshot 同纪律）。
                      fleetSnapshot <- sharedResources.fleetUpdate
                        .traverse(_.snapshot)
                        .map(_.getOrElse(io.circe.Json.obj()))
                      mcpServers <- mcpManager.listServers.map(_.map { case (id, enabled) =>
                        io.circe.Json.obj("id" -> id.asJson, "enabled" -> enabled.asJson)
                      })
                      sttNode <- SttService.serverConfigNode(sttSvc)
                      localDeviceJson <- LocalDeviceReport.json
                      _ <- perConnWsSend(
                        io.circe.Json
                          .obj(
                            "type" -> "serverConfig".asJson,
                            "streamTimeoutMs" -> (Defaults.StreamTimeoutSec.toLong * 1000).asJson,
                            "version" -> nebflow.Version.string.asJson,
                            "channel" -> nebflow.Version.channel.asJson,
                            // 陈旧 SPA 指纹提示批（方案 B 小刀③，2026-10-28）：前端
                            // 资源指纹随连接初始态/广播帧下行；ws/main 面与本页被
                            // serve 时注入的 window.__WEB_FINGERPRINT__ 比对，不等
                            // ⇒ 顶栏提示刷新（治 B1 陈旧标签页续命——B3 双轨标记与
                            // 页内自升级都依赖新版前端半边在跑）。空串 = 计算失败
                            // （客户端真值守卫静默跳过）。
                            "webFingerprint" -> StaticRoutes.webFingerprint.asJson,
                            "thinking" -> thinkingCfg.asJson,
                            "workSchedule" -> workScheduleCfg.asJson,
                            // 现象 2 契约（2026-08-30）：连接初始态即携带全局冻结状态——
                            // 页面加载时若已在冻结窗口（且无活跃 agent 产生 frozen 事件），
                            // 前端输入栏禁用状态机必须能直接读到当前冻结态。
                            "freezeState" -> nebflow.core.schedule.FreezeSchedule
                              .freezeStateNode(
                                workScheduleCfg,
                                skipUntil,
                                System.currentTimeMillis()
                              )
                              .asJson,
                            "stt" -> sttNode,
                            // A4: the tool list is served on demand (`getToolsList`),
                            // not on every connect + config broadcast — see the note
                            // above `toolsListJson`.
                            "mcpServers" -> mcpServers.asJson
                          )
                          // M3 ④：update 快照 additive 挂载（未装配 = 空对象 = 不出现键）
                          // fleet 批：fleetUpdate 快照同款 additive 挂载（`fleetUpdate`
                          // 键——状态卡刷新/重连后一帧接续）。
                          .deepMerge(
                            updateSnapshot.map(u => io.circe.Json.obj("update" -> u)).getOrElse(io.circe.Json.obj())
                          )
                          .deepMerge(
                            if fleetSnapshot.isObject && fleetSnapshot.asObject.exists(!_.isEmpty) then
                              io.circe.Json.obj("fleetUpdate" -> fleetSnapshot)
                            else io.circe.Json.obj()
                          )
                          .deepMerge(localDeviceJson)
                          .noSpaces,
                        false
                      )
                      activeMeta <- sessionStore.getActiveMeta
                      agentName = activeMeta.flatMap(_.agentName).getOrElse(RootAgentIdentity.Name)
                      // ⑦ (2026-08-24) 的「WS connect 即恢复已挂团队」腿已随团队面删除
                      // （团队功能删除批阶段 1），此处**只保留** root agent 的确保
                      // （ensureRootAgent 幂等，冷启 spawn / 热路径原样返回）。
                      _ <- activeMeta.traverse_(meta =>
                        ensureRootAgent(meta.id).void.handleErrorWith(e =>
                          logger.warn(s"WS-connect root agent ensure failed for session ${meta.id}: ${e.getMessage}")
                        )
                      )
                      _ <- sessionService.sendSessionList(perConnJsonSend, agentName)
                      // 控制台单实例批（2026-10-27）：接管注册表入账 + claim 裁决——
                      // hubConnId 已注册（推往旧主的帧走 wsHub；推往本连接的 superseded
                      // 通知经 outbound 队列缓冲，随 serverConfig 同批送达）。Bearer 连接
                      // takeoverSession=None 直通。事件面只有 fresh-claim 翻位与旧主回连
                      // superseded 通知；断线/判死回收路径（onFinalize ⇒ onDisconnect）
                      // 零出帧——掉线 ≠ 让位（设计稿 §7 边界）。
                      _ <- takeoverSession.traverse_(sid =>
                        takeover.onConnect(
                          sid,
                          hubConnId,
                          ConsoleTakeover.ClientMeta(
                            clientId = takeoverClient,
                            ua = wsUa,
                            ip = Some(wsIp),
                            // 握手腿无法自带 webdriver（那是页面事实，见在带声明腿）；
                            // 这里只有 UA 兜底判据（headless UA）。
                            automatedDeclared = false
                          )
                        )
                      )
                      // R-960：入账/回减已移入收流管会话 scope（上方 guardedReceive）——
                      // build 前不再预占槽位；升级会话未起跑 ⇒ 计数未发生（幽灵洞封死）。
                      ws <- wsb.build(sendStream, receivePipe)
                    yield ws
                  )
                }
            }

        // --- Callback endpoint (外→内) ---
        // POST /api/callbacks/inject — agent-centric, authenticated through the
        // unified GatewayAuth criterion (WsAuth: session cookie > Bearer).
        case req @ POST -> Root / "api" / "callbacks" / "inject" =>
          tokenRef.get
            .flatMap(t => GatewayAuth.authenticate(req, t, sessions, GatewayAuth.Rails.WsAuth))
            .flatMap {
              case None => Forbidden("Invalid token")
              case Some(_) => handleInject(req)
            }

        // GET /api/nf-file — local file serving for card iframes moved to the
        // companion as nfFileRoutes(token) (standalone, unit-testable, same
        // pattern as uploadsRoutes/jsRoutes); mounted ahead of this match above.
        // 2026-09-03 Canvas interactive-HTML fix: the whitelist (NfFileAllowedExt)
        // now also covers the text asset types (js/css/json) a multi-file HTML
        // deliverable references from the Canvas HTML viewer.
        case req @ GET -> Root =>
          // W1 single switch point (mobile-quickwins 2026-10-20; supersedes the
          // P1 classpath-only probe): the entry dispatches on
          // StaticRoutes.staticSource — bundled classpath dist (jar), FRESH
          // disk dist (build/web-dist under the engine working dir; the
          // freshness fence is what keeps `sbt run` hot-edit serving the dev
          // tree the moment a web/ source is newer than the dist), or the dev
          // source tree. Everything else the dist index references is either
          // under /assets (assetsRoutes) or a byte-identical passthrough
          // (vendor, fonts, icons) served by the existing web/ routes — no
          // fallback logic, the entry and its hashed deps come from one
          // atomic build-web.mjs run.
          //
          // L1 rebrand: every branch goes through the brand injection before
          // the closing head tag. The served body therefore differs from the
          // source bytes, which is why this route does not use StaticFile's
          // conditional-request handling (a jar-entry Last-Modified must not
          // vouch for content we mutated) — the validator is the served-bytes
          // WEAK ETag computed by StaticRoutes.brandInjectedResponse
          // (静态面重验证批 2026-11-18: no-cache + If-None-Match ⇒ 304).
          // console-fastpath 批 2026-10-23·腿②：隧道脸（TunnelOriginMark）分发到
          // 首开内联打包面（[[StaticRoutes.indexResponseFor]]），直连脸逐字原应答。
          StaticRoutes.indexResponseFor(req)

        case req @ HEAD -> Root =>
          // Headers-only parity with the pre-rebrand StaticFile route (curl -I,
          // health/link checkers). The GET case above does not match HEAD
          // requests, and the body-stripped variant must go through the same
          // content generation so validators never diverge between the verbs.
          StaticRoutes.indexResponseFor(req).map(_.withBodyStream(Stream.empty))

        // 卡窗白屏修复批（2026-10-22）：/index.html 入口别名 —— 与 `/` 同一
        // brand 注入应答。独立卡窗（UI 批⑧）曾以 `/index.html?card-window=1`
        // 开窗：本路由只派 `/`，该 URL 落根文件白名单（sw.js/favicon 族）之外
        // ⇒ 404 空 Content-Length 体 ⇒ 独立窗整页空白（作者实测根因）。别名让
        // 一切历史/深链入口落在真应用而非空白体；现役打开链已改 `/`
        // （canvas.js popoutCardWindow），别名是兜底面。query 原样保留
        // （http4s 只按 path 匹配），card-window 参数不丢。
        case req @ GET -> Root / "index.html" =>
          StaticRoutes.indexResponseFor(req)

        case req @ HEAD -> Root / "index.html" =>
          StaticRoutes.indexResponseFor(req).map(_.withBodyStream(Stream.empty))

        case req @ GET -> Root / "css" / file =>
          StaticFile
            .fromResource(s"web/css/$file", Some(req))
            .map(_.putHeaders("Cache-Control" -> StaticRoutes.assetCacheControl(req)))
            .getOrElseF(NotFound())

        // /js/** (any depth) is served by StaticRoutes.jsRoutes — see its
        // scaladoc for why the DSL single-segment routes (and the
        // per-directory cases they grew over time) were replaced.

        case req @ GET -> _ if req.uri.path.renderString.startsWith("/vendor/monaco/") =>
          // Serve monaco editor files from bundled resources (supports nested paths).
          // Uses manual path parsing because http4s DSL only matches single path segments.
          val segs = req.uri.path.segments.map(_.encoded).toList
          if segs.sizeIs < 3 then NotFound()
          else
            val relParts = segs.drop(2) // drop "vendor" and "monaco"
            // Block path traversal
            if relParts.exists(s => s == ".." || s.contains("\\")) then NotFound()
            else
              val path = relParts.mkString("/")
              StaticFile
                .fromResource(s"web/vendor/monaco/$path", Some(req))
                .map(_.putHeaders("Cache-Control" -> StaticRoutes.assetCacheControl(req)))
                .getOrElseF(NotFound())
          end if

        case req @ GET -> _ if req.uri.path.renderString.startsWith("/vendor/pdfjs/") =>
          // Serve pdfjs viewer files (pdf.min.js / pdf.worker.min.js) from bundled
          // resources. The single-segment vendor case below cannot match this
          // two-level path (/vendor/pdfjs/pdf.min.js), and the fonts/monaco cases
          // are directory-specific — without this case every pdfjs file 404s and
          // the PDF viewer fails to boot (pdfjsLib undefined). Same guard pattern
          // as the monaco case above (manual path parsing, traversal blocked).
          val segs = req.uri.path.segments.map(_.encoded).toList
          if segs.sizeIs < 3 then NotFound()
          else
            val relParts = segs.drop(2) // drop "vendor" and "pdfjs"
            // Block path traversal
            if relParts.exists(s => s == ".." || s.contains("\\")) then NotFound()
            else
              val path = relParts.mkString("/")
              StaticFile
                .fromResource(s"web/vendor/pdfjs/$path", Some(req))
                .map(_.putHeaders("Cache-Control" -> StaticRoutes.assetCacheControl(req)))
                .getOrElseF(NotFound())
          end if

        case req @ GET -> Root / "vendor" / file =>
          // 缓存击穿批 2026-10-25：单段 vendor 此前**无任何 Cache-Control**（浏览器
          // 按启发式新鲜度缓存，旧 vendor 库可滞留数日）——统一走 assetCacheControl：
          // 版本化请求 immutable 长效，裸请求显式 no-cache（杀启发式滞留）。
          StaticFile
            .fromResource(s"web/vendor/$file", Some(req))
            .map(_.putHeaders("Cache-Control" -> StaticRoutes.assetCacheControl(req)))
            .getOrElseF(NotFound())

        case req @ GET -> Root / "vendor" / "fonts" / file =>
          StaticFile
            .fromResource(s"web/vendor/fonts/$file", Some(req))
            .map(_.putHeaders("Cache-Control" -> StaticRoutes.assetCacheControl(req)))
            .getOrElseF(NotFound())

        case req @ GET -> _ if req.uri.path.renderString.startsWith("/vendor/") =>
          // Vendor SUBTREE passthrough (canvas-office-render-fix batch,
          // 2026-10-06): the depth ≥ 2 shapes the monaco/pdfjs/fonts and
          // single-segment cases above cannot match — the pptx-preview MVP's
          // vendored /vendor/pptx-renderer/* answered 404 here and the renderer
          // never loaded (real-instance reading). Third occurrence of the
          // per-directory outage class on /vendor (monaco → pdfjs →
          // pptx-renderer) — the jsRoutes lesson applied to the vendor tree:
          // served by the standalone gap-filler, unit-pinned by
          // VendorSubtreeRoutesSpec (see StaticRoutes.vendorSubtree scaladoc).
          // This case sits AFTER the directory-specific cases, so their
          // behavior is byte-identical; this only fills the 404ing gap.
          StaticRoutes.vendorSubtree(req)

        case req @ GET -> _ if req.uri.path.renderString.startsWith("/brand/") =>
          // Brand asset subtree (stand-logo-slotting batch, 2026-10-15): serves
          // web/brand/** at any depth so the optional __BRAND__ logoUrl /
          // logoDarkUrl reference slots can point at the slotted stand kit
          // (/brand/stand/…) on switch day without moving the incumbent
          // /css/logo-* files. Same gap-filler shape as the /vendor/ subtree
          // case above — /brand/* was previously unrouted (404) and nothing
          // referenced it, so default behavior is byte-identical; guards are
          // the vendorSubtree precedent, pinned by BrandSubtreeRoutesSpec.
          StaticRoutes.brandSubtree(req)

        case req @ GET -> Root / fileName =>
          val allowed =
            Set(
              "style.css",
              "app.js",
              "sw.js", // console-load-perf 批 2026-10-21: 温访问秒开 SW（根 scope 注册要求根路径脚本；no-cache 保证 SW 更新即时可见）
              "favicon-32.png",
              "favicon-16.png",
              "favicon.svg",
              "favicon.ico",
              "favicon-180.png",
              "favicon-192.png",
              "favicon-512.png"
            )
          if allowed.contains(fileName) then
            StaticFile
              .fromResource(s"web/$fileName", Some(req))
              // 缓存击穿批 2026-10-25：favicon 族引用自带内容 digest（?v=…，换 logo
              // 即变）⇒ 版本化请求 immutable 长效；sw.js 等根文件引用不带 v ⇒ 仍
              // no-cache（SW 更新即时可见语义不动）。
              .map(_.putHeaders("Cache-Control" -> StaticRoutes.assetCacheControl(req)))
              .getOrElseF(NotFound())
          else NotFound()

        case req @ GET -> Root / "agents" / "manifest.json" =>
          sharedResources.agentLibrary.loadAll().flatMap { agents =>
            val json = io.circe.Json.obj(
              "agents" -> agents.values.toList.map { a =>
                io.circe.Json.obj(
                  "name" -> a.name.asJson,
                  "description" -> a.description.asJson,
                  "displayName" -> a.displayName.getOrElse(a.name).asJson,
                  "avatar" -> a.avatar.asJson
                )
              }.asJson
            )
            Ok(json.noSpaces, org.http4s.headers.`Content-Type`(org.http4s.MediaType.application.json))
          }

        case req @ GET -> _ if req.uri.path.renderString.startsWith("/agents/") =>
          // Serve static files under agent directory (supports nested paths)
          // Uses manual path parsing because http4s DSL only matches single path segments
          val segs = req.uri.path.segments.map(_.encoded).toList
          if segs.sizeIs < 3 then NotFound()
          else
            val agentName = segs(1)
            // Block path traversal: agentName must be a simple name (no .., /, \)
            if agentName.contains("..") || agentName.contains("/") || agentName.contains("\\") then NotFound()
            else
              val agentDir = AgentLibrary.defaultDir / agentName
              val relParts = segs.drop(2)
              // Block path traversal in relative parts
              val safeRel = relParts.filter(s => s != ".." && !s.contains("\\"))
              if safeRel.length != relParts.length then NotFound()
              else
                val filePath = agentDir / os.RelPath(safeRel.mkString("/"))
                // Final defense: resolve and verify the path stays under agentDir
                if filePath.startsWith(agentDir) && os.exists(filePath) && os.isFile(filePath) then
                  StaticFile.fromPath(fs2.io.file.Path(filePath.toString), Some(req)).getOrElseF(NotFound())
                else NotFound()
          end if

        case req @ GET -> _ if req.uri.path.renderString.startsWith("/voice-models/") =>
          // Serve pre-downloaded voice model files from ~/.nebflow/voice-models/
          // Allows offline Whisper inference without CDN dependency.
          val segs = req.uri.path.segments.map(_.encoded).toList
          if segs.sizeIs < 2 then NotFound()
          else
            val relParts = segs.drop(1) // drop "voice-models"
            // Block path traversal
            if relParts.exists(s => s == ".." || s.contains("\\")) then NotFound()
            else
              val modelBase = PathUtil.dataRoot / "voice-models"
              val filePath = modelBase / os.RelPath(relParts.mkString("/"))
              if filePath.startsWith(modelBase) && os.exists(filePath) && os.isFile(filePath) then
                StaticFile.fromPath(fs2.io.file.Path(filePath.toString), Some(req)).getOrElseF(NotFound())
              else NotFound()
      }

  private val inputHistoryPath = PathUtil.dataRoot / "input_history.jsonl"

  private def logInputHistory(
    content: String,
    attachments: List[io.circe.Json],
    sessionId: String,
    sessionName: String,
    agentName: String
  ): IO[Unit] =
    val filtered = content.trim.toLowerCase
    if (filtered == "quit" || filtered == "exit") && attachments.isEmpty then IO.unit
    else if content.trim.isEmpty && attachments.isEmpty then IO.unit
    else
      IO.blocking {
        val entry = InputHistory.buildEntry(
          content,
          attachments,
          sessionId,
          sessionName,
          agentName,
          java.time.LocalDateTime.now()
        )
        os.write.append(inputHistoryPath, entry.noSpaces + "\n", createFolders = true)
      }

    end if

  end logInputHistory

  /**
   * A4 (perf-481): the full tool-description list, exposed as its OWN message
   * instead of riding every `serverConfig` frame.
   *
   * Why: `serverConfig` carries five small config nodes, but the tool list alone
   * is ~93.5 KB of tool descriptions. Embedding it made EVERY config broadcast —
   * and every WS connect — a ~93.5 KB frame to every connection, for a payload
   * the frontend never reads: `state.availableTools` is only ever WRITTEN
   * (`main.js:2701`) and has ZERO read sites across `web/` (measured by grep
   * over `src/main/resources/web/`, and re-confirmed by the DOM/e2e probe leg
   * before this change).
   *
   * On-demand (plan OD-2 default) rather than deleted: the field is the only
   * provider of `state.availableTools`, so dropping it outright would silently
   * break any future consumer. `getToolsList` serves it on request, and the
   * frontend asks once per connection — so the cost moves from "every config
   * broadcast × every connection" to "once per connect".
   */
  private def toolsListJson: io.circe.Json =
    ToolRegistry.ALL_TOOLS
      .map(t => io.circe.Json.obj("name" -> t.name.asJson, "description" -> t.description.asJson))
      .asJson

  /** A4: the on-demand face of the tool list (`getToolsList` → this frame). */
  private def sendToolsList(wsSend: io.circe.Json => IO[Unit]): IO[Unit] =
    wsSend(io.circe.Json.obj("type" -> "toolsList".asJson, "tools" -> toolsListJson))

  private def broadcastServerConfig: IO[Unit] =
    for
      thinkingCfg <- sharedResources.thinkingConfigRef.get
      workScheduleCfg <- sharedResources.freezeScheduleRef.get
      skipUntil <- sharedResources.freezeSkipUntilRef.get
      sttSvc <- sttServiceRef.get
      mcpServers <- mcpManager.listServers.map(_.map { case (id, enabled) =>
        io.circe.Json.obj("id" -> id.asJson, "enabled" -> enabled.asJson)
      })
      sttNode <- SttService.serverConfigNode(sttSvc)
      localDeviceJson <- LocalDeviceReport.json
      _ <- wsHub.broadcast(
        io.circe.Json
          .obj(
            "type" -> "serverConfig".asJson,
            "streamTimeoutMs" -> (Defaults.StreamTimeoutSec.toLong * 1000).asJson,
            "version" -> nebflow.Version.string.asJson,
            "channel" -> nebflow.Version.channel.asJson,
            "thinking" -> thinkingCfg.asJson,
            "workSchedule" -> workScheduleCfg.asJson,
            // 现象 2 契约（2026-08-30）：全局冻结态节点（enabled/frozen/skipped/
            // nextChangeAt）——WS 连接初始态、配置热更、skipFreeze 后均随广播刷新，
            // 前端输入栏禁用状态机以此为准（含 skip 语义，避免按 workSchedule 自行
            // 推算时误判被跳过的窗口仍冻结）。
            "freezeState" -> nebflow.core.schedule.FreezeSchedule
              .freezeStateNode(
                workScheduleCfg,
                skipUntil,
                System.currentTimeMillis()
              )
              .asJson,
            "stt" -> sttNode,
            // A4: `tools` intentionally NOT here — see the note above the helper
            // (it was ~93.5 KB on every broadcast; now served by `getToolsList`).
            "mcpServers" -> mcpServers.asJson
          )
          .deepMerge(localDeviceJson)
      )
    yield ()

    end for

  end broadcastServerConfig

  /**
   * Persist thinking config to nebflow.json — targeted field update.
   * 冻结修复（2026-08-27）：不再吞写盘错误——失败必须上浮给调用方回执
   * configUpdateFailed，否则用户看到「已保存」而重启后配置回滚（off 假成功）。
   * 调用方负责 writeLocked 串行化。
   */
  private def persistThinkingConfig(tc: ThinkingConfig): IO[Unit] =
    IO.blocking {
      // Read through the dual-read path (legacy fallback), write the brand
      // name — reads may still be served from the legacy file, writes never are.
      val existing =
        if os.exists(nebflow.shared.Config.DefaultConfigPath) then os.read(nebflow.shared.Config.DefaultConfigPath)
        else "{}"
      val path = PathUtil.configJsonWritePath(PathUtil.dataRoot)
      parse(existing).foreach { json =>
        val updated = json.mapObject { obj =>
          obj.add("thinkingConfig", tc.asJson)
        }
        // Restricted form (keyaudit-quickfix ①): the config file carries provider
        // apiKeys — the file lands 0600 instead of the umask default 0644.
        AtomicJson.writeSyncRestricted(path, updated.spaces2)
      }
    }

  /**
   * Persist freeze schedule to the config file — targeted top-level write (照抄
   * persistThinkingConfig 的 read-merge-write 语义，merge 纯函数在
   * FreezeSchedule.mergeIntoConfig 便于 B9 测试）。JSON 键名保留 "workSchedule"（前端契约）。
   * 冻结修复（2026-08-27）：错误上浮不吞——调用方持锁调用并负责失败回执。
   */
  private def persistWorkSchedule(cfg: nebflow.core.schedule.FreezeScheduleConfig): IO[Unit] =
    IO.blocking {
      val existing =
        if os.exists(nebflow.shared.Config.DefaultConfigPath) then os.read(nebflow.shared.Config.DefaultConfigPath)
        else "{}"
      val path = PathUtil.configJsonWritePath(PathUtil.dataRoot)
      parse(existing).foreach { json =>
        val updated = nebflow.core.schedule.FreezeSchedule.mergeIntoConfig(json, cfg)
        // Restricted form (keyaudit-quickfix ①) — same rationale as persistThinkingConfig.
        AtomicJson.writeSyncRestricted(path, updated.spaces2)
      }
    }

  /**
   * Persist MCP server enabled state to the config file — targeted field update.
   * 冻结修复（2026-08-27）：错误上浮不吞（同族 fail-loud）。调用方持锁。
   */
  private def persistMcpServerEnabled(serverId: String, enabled: Boolean): IO[Unit] =
    IO.blocking {
      // Read through the dual-read path (legacy fallback), write the brand
      // name — reads may still be served from the legacy file, writes never are.
      val existing =
        if os.exists(nebflow.shared.Config.DefaultConfigPath) then os.read(nebflow.shared.Config.DefaultConfigPath)
        else "{}"
      val path = PathUtil.configJsonWritePath(PathUtil.dataRoot)
      parse(existing).foreach { json =>
        val updated = json.mapObject { obj =>
          val mcpObj = obj("mcpServers").flatMap(_.asObject).getOrElse(JsonObject.empty)
          val serverObj = mcpObj(serverId).flatMap(_.asObject).getOrElse(JsonObject.empty)
          val updatedServer = Json.fromJsonObject(serverObj.add("enabled", enabled.asJson))
          val updatedMcp = Json.fromJsonObject(mcpObj.add(serverId, updatedServer))
          obj.add("mcpServers", updatedMcp)
        }
        // Restricted form (keyaudit-quickfix ①) — same rationale as persistThinkingConfig.
        AtomicJson.writeSyncRestricted(path, updated.spaces2)
      }
    }

  /** Broadcast current MCP server list to all connected clients. */
  private def broadcastMcpServersUpdate: IO[Unit] =
    mcpManager.listServers.flatMap { servers =>
      val mcpJson = servers.map { case (id, enabled) =>
        io.circe.Json.obj("id" -> id.asJson, "enabled" -> enabled.asJson)
      }
      wsHub.broadcast(
        io.circe.Json.obj(
          "type" -> "mcpServersUpdate".asJson,
          "mcpServers" -> mcpJson.asJson
        )
      )
    }

  /** Send unified session list by looking up the session's agent name (for agentName field only). */
  private def sendAgentSessionList(wsSend: io.circe.Json => IO[Unit], sessionId: String): IO[Unit] =
    sessionStore.getSessionMeta(sessionId).flatMap { metaOpt =>
      val agentName = metaOpt.flatMap(_.agentName).getOrElse(RootAgentIdentity.Name)
      sendAgentSessionListByName(wsSend, agentName)
    }

  /** Send unified session list (all agents) — keeps sessions isolated from filtering issues. */
  private def sendAgentSessionListByName(wsSend: io.circe.Json => IO[Unit], agentName: String): IO[Unit] =
    (sessionStore.listSessions, sessionStore.listAllFolders).flatMapN { (sessions, folders) =>
      val rulesFolderIds = folders.filter(f => nebflow.shared.RulesStore.exists(f.id)).map(_.id)
      // 出口 overlay（设计 §13 #9）：列表里的逐会话 `safetyMode` = **有效档位**
      // （覆盖 ?? 全局），不再输出盘上遗留值——前端 `state.bypassSessions`
      // 由此只含"有效档位 = 全部放行"的会话（A-14）。
      sharedResources.overlaySessionList(sessions).flatMap { sessionsJson =>
        wsSend(
          io.circe.Json.obj(
            "type" -> "agentSessionList".asJson,
            "agentName" -> agentName.asJson,
            "sessions" -> sessionsJson,
            "folders" -> folders.asJson,
            "foldersWithRules" -> rulesFolderIds.asJson
          )
        )
      }
    }

  /** Push memory status for the current session to the frontend. */
  private def sendMemoryStatus(wsSend: io.circe.Json => IO[Unit], sessionId: String): IO[Unit] =
    sessionStore.getSessionMeta(sessionId).flatMap { metaOpt =>
      val agentName = metaOpt.flatMap(_.agentName).getOrElse(RootAgentIdentity.Name)
      wsSend(
        io.circe.Json.obj(
          "type" -> "memoryStatus".asJson,
          "user" -> io.circe.Json.obj(
            "exists" -> MemoryStore.userExists.asJson,
            "preview" -> MemoryStore.userPreview.asJson
          ),
          "agent" -> io.circe.Json.obj(
            "exists" -> MemoryStore.agentExists(agentName).asJson,
            "preview" -> MemoryStore.agentPreview(agentName).asJson
          )
        )
      )
    }

  /**
   * '~' 前缀展开（仅前缀语义；非 ~ 开头原样返回）——wsBrowse 路径入参用。
   * 委托 PathUtil.expandTilde：统一支持 `~` / `~/` / `~\`（Windows 分隔符形态），
   * 并在 Windows 上做分隔符归一（os-lib 拒绝混合分隔符段）。
   */
  private def expandTilde(path: String): String = PathUtil.expandTilde(path)

  /**
   * 应用内工作区浏览器（Route C 兜底）的目录列表响应帧。
   * home 供前端把 home 前缀折叠为「主目录」面包屑；err 非 null → 前端在弹窗
   * 内联展示错误（路径非法/不可读）。
   */
  private def wsBrowseEvent(
    evType: String,
    path: String,
    parent: Option[String],
    entries: List[String],
    err: Option[String]
  ): Json =
    val fields = scala.collection.mutable.ListBuffer(
      "type" -> Json.fromString(evType),
      "path" -> Json.fromString(path),
      "home" -> Json.fromString(sys.props("user.home")),
      "entries" -> Json.arr(entries.map(Json.fromString)*)
    )
    parent.foreach(p => fields += "parent" -> Json.fromString(p))
    err.foreach(e => fields += "error" -> Json.fromString(e))
    Json.obj(fields.toList*)
  end wsBrowseEvent

  /**
   * picker-trunc (2026-09-22 author ruling, A+B+C in ONE batch) — the
   * `browsePath` frame builders. Body lives in the companion object (pure core,
   * spec-callable — `deletePathsSafely` precedent), these are the seam the
   * handler uses.
   */
  private[gateway] def browseResultFrame(dir: os.Path, displayPath: String, query: String, cap: Int): Json =
    WebSocketRoutes.browseFrame(dir, displayPath, query, cap)

  // attach-split 批（2026-10-24 现场事故：作者 22 张图 + 文字一条帧 ≈11MB > 旧 10MB
  // 上限 ⇒ 整帧被静默丢弃、文字同丢、前端已渲乐观气泡 = 假成功）：上限提到 64MB。
  // 栈内无更低帧级 cap（http4s-core 0.23.30 FrameTranscoder 无 size 限制，已核实
  // 缓存 jar）⇒ 22 图级体积（前端 1920px/q0.8 压缩后 ~30-40MB 上限）单帧可达。
  // 64MB 之上仍超限的帧走 :1719 的「有声拒绝」（messageTooLarge 错误帧），不再静默。
  private val MaxMessageSize = 64 * 1024 * 1024 // 64MB (base64 image batches; see attach-split batch note)

  /**
   * 多选引用批（2026-11-22）：单条用户帧可携带的被引消息快照上限 —— 与前端
   *  引用态上限 `MAX_PENDING_QUOTES`（js/msgQuote.js）同值，作为**服务端**兜底：
   *  失控/恶意帧不能把 refs 无限写进 `.ui.json` 与注入 prompt。
   */
  private val MaxPendingQuotes = 8

  /**
   * A2 (perf-481): per-connection outbound queue capacity, in frames.
   *
   * Sized as a bounded spill buffer for a transiently slow reader, NOT as a
   * stream buffer: the largest frame the server emits is the ~21 KB
   * `serverConfig`/`configData` family (A4 shrinks the tool-list one further),
   * so 1024 frames bounds one connection's pending bytes to the low tens of MB
   * even in the worst case, while a healthy reader drains far faster than the
   * server enqueues. A reader that stays behind for this many frames is stalled
   * by definition and gets the OD-1 policy applied (drop-oldest for stream
   * increments, connection teardown for control frames).
   */
  private[gateway] val OutboundQueueCapacity = 1024

  /**
   * Text-stream engine behind the `textWindow` / `textIndex` / `textSearch` /
   * `textCancel` legs — state + methods live in [[TextStreamSearch]] (one
   * instance per routes, identical lifecycle to the inline Refs it replaced).
   * The open-path size gate it shares with `pop.readFile` is
   * `TextStreamSearch.MaxPopReadFileBytes`.
   */
  private val textSearch = new TextStreamSearch

  /**
   * explorer-rt: shared explorer root resolution (listDir + watchSubscribe
   * same judgment by construction). `overrideRoot` wins verbatim; otherwise
   * session project root, falling back to the default projects dir — byte
   * -for-byte the resolution listDir has always used; the canonical-path
   * escape guard stays at the call sites (it guards a resolved subpath, not
   * the root itself).
   */
  private def resolveExplorerBaseRoot(sessionId: String, overrideRoot: Option[String]): IO[String] =
    overrideRoot match
      case Some(root) => IO.pure(root)
      case None =>
        for
          metaOpt <- sessionStore.getSessionMeta(sessionId)
          folderId = metaOpt.flatMap(_.folderId)
          prOpt <- sessionStore.resolveProjectRoot(folderId)
        yield prOpt.getOrElse((PathUtil.dataRoot / "projects").toString)

  /** Public facade for REST API to call into the same message handler. */
  def handleMessagePublic(text: String, wsSend: io.circe.Json => IO[Unit]): IO[Unit] =
    // Non-live watch session: explorer-rt subscriptions need a real WS
    // connection (lifecycle-tied); a REST-invoked handler answers fileOpError
    // for watch frames instead of silently leaking a WatchService.
    // 会话身份：REST headless 轨无 WS 连接作用域 ⇒ None（门户身份透传批——
    // REST 工作型路径行为逐字节不变）。
    handleMessage(text, wsSend, new ExplorerWatchSession(wsSend, logger, live = false))

  private def handleMessage(
    text: String,
    wsSend: io.circe.Json => IO[Unit],
    watchSession: ExplorerWatchSession,
    sessionIdentity: Option[nebflow.bridge.SessionIdentity] = None,
    handshakeCredential: Option[Credential] = None
  ): IO[Unit] =
    // attach-split 批（2026-10-24）：超限帧不再只留一行服务器 warn（现场事故 =
    // 22 图整帧静默丢、文字同丢、前端乐观气泡假成功、「引擎日志零痕迹」体感）。
    // 尽力解析 sessionId/clientMessageId 回发 `messageTooLarge` 错误帧（超限有声）——
    // 客户端据此给出用户可见错误并收掉幻影 busy；旧前端收到未知帧型 = 无害 no-op。
    if text.length > MaxMessageSize then
      val overJson = parsedJson(text)
      val overSid = overJson.hcursor.downField("sessionId").as[String].getOrElse("")
      val overCmid = overJson.hcursor.downField("clientMessageId").as[Option[String]].getOrElse(None)
      logger.warn(
        s"Dropping oversized WebSocket message (${text.length} bytes > $MaxMessageSize limit, " +
          s"sessionId='$overSid', clientMessageId=${overCmid.getOrElse("")}) — messageTooLarge receipt sent"
      ) *>
        wsSend(
          io.circe.Json.obj(
            "type" -> "messageTooLarge".asJson,
            "sessionId" -> overSid.asJson,
            "clientMessageId" -> overCmid.asJson,
            "sizeBytes" -> text.length.asJson,
            "limitBytes" -> MaxMessageSize.asJson
          )
        )
    else
      val parsed = parsedJson(text)
      // 未走信封助手:parsed 绑定同时供 type 等多字段使用(全文件「先绑定 json/hcursor
      // 再取多字段」的 sessionId 站点均按此边界保持原样,2026-09-24)
      val sessionIdForTracking = parsed.hcursor.downField("sessionId").as[String].toOption.getOrElse("")
      val msgType = parsed.hcursor.downField("type").as[String].getOrElse("")
      for
        _ <- sharedResources.lastWsActivity.set(System.currentTimeMillis())
        _ <- nebflow.core.UsageTracker.record("ws_message", sessionIdForTracking)
        _ <- WsDispatch.handlers.get(msgType) match
          case Some(handle) =>
            handle(
              wsDispatchContext(
                sessionIdentity,
                handshakeCredential.collect { case Credential.ViaSession(record) =>
                  OwnerAccess.fromAuthenticatedSession(record, attachmentOwnerStore)
                }
              ),
              text,
              wsSend,
              watchSession
            )

          case None =>
            val json = parsedJson(text)
            val content = json.hcursor.downField("content").as[String].getOrElse("")
            val attachments = json.hcursor.downField("attachments").as[List[io.circe.Json]].getOrElse(Nil)
            val clientMessageId = json.hcursor.downField("clientMessageId").as[Option[String]].getOrElse(None)
            val msgSessionId = json.hcursor.downField("sessionId").as[String].getOrElse("")
            val chatWidth = json.hcursor.downField("chatWidth").as[Int].getOrElse(0)

            if content.nonEmpty || attachments.nonEmpty then
              rateLimiter.check("ws").flatMap { allowed =>
                if !allowed then
                  logger.warn("Rate limit exceeded") *>
                    wsSend(
                      io.circe.Json.obj(
                        "type" -> "error".asJson,
                        "message" -> NebflowError.toUserMessage(NebflowError.RateLimited("websocket")).asJson,
                        "sessionId" -> (if msgSessionId.nonEmpty then msgSessionId.asJson else io.circe.Json.Null)
                      )
                    )
                else
                  // P1 2026-08-27: user-message handling must survive a client
                  // disconnect. The receive pipe evalMap cancels in-flight
                  // handlers when the WebSocket closes (user refresh after
                  // seeing no response). Attachment resolution (fs walk +
                  // Spotlight) can take 5-30s, during which a refresh cancels
                  // the chain *after* the upload file is saved but *before*
                  // history/dispatch run — the message is then silently lost
                  // (observed: uploads/<sid>/pasted-text-*.txt written, no
                  // input_history entry, no LLM turn). Uncancelable guarantees
                  // the persist+dispatch tail completes; clientMessageId dedup
                  // in AgentActor makes a client resend idempotent.
                  IO.uncancelable(_ =>
                    // Resolve projectRoot for local file search before processing attachments
                    // device-provenance 批：帧 `device` 键解析（缺席 ⇒ None ⇒ 下方
                    // 构块/派发逐字节不变；解析面 fail-open，绝不阻塞消息本身）。
                    // 门户身份透传批（方案 A3）：会话身份同行（owner 等值 ⇒ 已认证
                    // 级标记）；None（Bearer 轨/CLI/REST headless）⇒ 现状逐字节。
                    deviceProvenanceOf(json, sessionIdentity).flatMap { deviceResolved =>
                      (for
                        metaOpt <- sessionStore.getSessionMeta(msgSessionId)
                        folderId = metaOpt.flatMap(_.folderId)
                        projectRoot <- sessionStore.resolveProjectRoot(folderId)
                      yield (metaOpt, projectRoot)).flatMap { (metaOpt, projectRoot) =>
                        val blocks = scala.collection.mutable.ListBuffer.empty[ContentBlock]
                        if content.nonEmpty then blocks += ContentBlock.Text(content)

                        // Map attachment index → saved/local path (only non-image files get entries)
                        val savedPaths = scala.collection.mutable.Map.empty[Int, String]
                        val ownerAccess = handshakeCredential.collect { case Credential.ViaSession(record) =>
                          OwnerAccess.fromAuthenticatedSession(record, attachmentOwnerStore)
                        }
                        // attachment-persistence 批（2026-11-18，P0「已发送的文件过一会失效」）：
                        // 落盘身份必须与**读取面**（StaticRoutes.uploadsRoutes 的
                        // `ownsResource("attachment", "<sid>/<file>")`）同一把钥匙。
                        // 修前两处错：① 准入用 `access.ownsSession(msgSessionId)` 拿**聊天会话
                        // id**去查 owner 台账的 `session:<id>` 行 —— 那些行按**网关会话 id**
                        // （GatewaySessionStore.newSessionId()，32B base64url，例
                        // `1lau2fyJhwUO_C0UMypAVqHwFLKOx7YteP0-uzocQjo`）注册，而 msgSessionId 是
                        // 会话 UUID（例 `1b3416b2-09df-44a8-b8b3-d15aa75dfa98`），两个 id 空间从不
                        // 相交 ⇒ 恒 false ⇒ 附件永不落盘；② 落盘登记用 2 参 commit（resourceId
                        // = 裸文件名），而读取面要的是 `<sid>/<file>` ⇒ 即使落了盘也 403（2 参
                        // commit 见 AttachmentCommitService.commit(access,key,content)）。
                        // 现在：准入 = 已认证会话主体（ownerAccess 在场；Bearer/未知主体由
                        // OwnerStore.createResource 的 fail-closed 拦下），落盘登记一律用
                        // **URL 形状**的 resourceId —— 读取面的按账号授权因此真正生效。
                        val attachmentScope: Option[String] = AttachmentScope.segmentOf(msgSessionId)
                        val uploadRoot = Config.NebflowHome.toNIO.resolve("uploads").resolve(msgSessionId)
                        val attachmentWrites = attachments.zipWithIndex.traverse_ { case (att, attIdx) =>
                          val mimeType = att.hcursor.downField("mimeType").as[String].getOrElse("")
                          val data = att.hcursor.downField("data").as[String].getOrElse("")
                          val name = att.hcursor.downField("name").as[String].getOrElse("")
                          val hash = att.hcursor.downField("hash").as[String].getOrElse("")
                          val fileSize = att.hcursor.downField("size").as[Long].getOrElse(0L)
                          val uploadPath = att.hcursor
                            .downField("path")
                            .as[String]
                            .orElse(att.hcursor.downField("uploadPath").as[String])
                            .getOrElse("")
                            .trim
                          val resolvedUploadIO: IO[Option[java.nio.file.Path]] =
                            if uploadPath.nonEmpty && data.isEmpty then
                              IO.blocking {
                                val candidate = java.nio.file.Paths.get(uploadPath)
                                if !java.nio.file.Files.isDirectory(uploadRoot) ||
                                  java.nio.file.Files.isSymbolicLink(candidate) ||
                                  !java.nio.file.Files.isRegularFile(candidate)
                                then None
                                else
                                  val realRoot = uploadRoot.toRealPath()
                                  val realTarget = candidate.toRealPath()
                                  if realTarget.getParent == realRoot && realTarget.startsWith(realRoot) then
                                    Some(realTarget)
                                  else None
                              }.handleError(_ => None)
                                .flatMap {
                                  case Some(realTarget) =>
                                    (ownerAccess, attachmentScope) match
                                      case (Some(access), Some(sid)) =>
                                        access
                                          .ownsResource("attachment", s"$sid/${realTarget.getFileName.toString}")
                                          .map {
                                            case true => Some(realTarget)
                                            case false => None
                                          }
                                      case _ => IO.pure(Some(realTarget))
                                  case None => IO.pure(None)
                                }
                            else IO.pure(None)

                          resolvedUploadIO.flatMap {
                            case Some(preUploaded) =>
                              IO.blocking {
                                savedPaths(attIdx) = preUploaded.toString
                                if mimeType.startsWith("image/") then
                                  val size = java.nio.file.Files.size(preUploaded)
                                  if size > 0 && size <= 20L * 1024 * 1024 then
                                    val b64 = java.util.Base64.getEncoder
                                      .encodeToString(java.nio.file.Files.readAllBytes(preUploaded))
                                    blocks += ContentBlock.Image(b64, mimeType)
                                  blocks += ContentBlock.Text(s"[用户附加图片: $preUploaded]")
                                else blocks += ContentBlock.Text(s"[用户附加文件: $preUploaded]")
                              } *> logger.info(s"Resolved pre-uploaded attachment '$name' at $preUploaded")
                            case None =>
                              val warnPreUploadMissing: IO[Unit] =
                                if uploadPath.nonEmpty && data.isEmpty then
                                  logger.warn(
                                    s"Pre-uploaded attachment '$name' could not be resolved (uploadPath='$uploadPath', sid='$msgSessionId')"
                                  )
                                else IO.unit
                              warnPreUploadMissing *> {
                                if mimeType.startsWith("image/") && data.nonEmpty then
                                  val ext =
                                    if mimeType.contains("png") then "png"
                                    else if mimeType.contains("webp") then "webp"
                                    else "jpg"
                                  val stem = name.replaceAll("\\.[a-zA-Z0-9]+$", "").replaceAll("[^A-Za-z0-9._-]", "_")
                                  val keyResult = ResourceKey.from(s"${System.nanoTime()}_$stem.$ext")
                                  val decoded = scala.util.Try(java.util.Base64.getDecoder.decode(data)).toOption
                                  (ownerAccess, attachmentScope, decoded, keyResult.toOption) match
                                    case (Some(access), Some(sid), Some(bytes), Some(key)) =>
                                      AttachmentCommitService
                                        .at(uploadRoot)
                                        .commit(
                                          access,
                                          key,
                                          s"$sid/${key.value}",
                                          new java.io.ByteArrayInputStream(bytes)
                                        )
                                        .attempt
                                        // flatMap（不是 map）：分支体必须**产出** IO 而不是被
                                        // 顺手当成值丢掉。修前用 `.map { … logger.info(…) }`，
                                        // 分支末表达式是 IO[Unit] ⇒ 整个 map 变成 IO[IO[Unit]]，
                                        // 内层 IO 永不被执行 ⇒ "Saved image/not persisted" 两条
                                        // 日志在落盘腿静默消失（本 P0 因此 9 天不可见）。
                                        .flatMap {
                                          case Right(path) =>
                                            IO {
                                              savedPaths(attIdx) = path.toString
                                              blocks += ContentBlock.Image(data, mimeType)
                                              blocks += ContentBlock.Text(s"[用户附加图片: $path]")
                                            } *> logger.info(s"Saved image '$name' to $path")
                                          case Left(error) =>
                                            IO(blocks += ContentBlock.Image(data, mimeType)) *>
                                              logger.warn(s"Image '$name' was not persisted: ${error.getMessage}")
                                        }
                                    case _ =>
                                      blocks += ContentBlock.Image(data, mimeType)
                                      logger.warn(
                                        s"Image '$name' was not persisted: owner access unavailable or invalid data"
                                      )
                                  end match
                                else if mimeType.startsWith("image/") then
                                  // Image without data — cannot process
                                  blocks += ContentBlock.Text(s"[image: $name (无数据)]")
                                  IO.unit
                                else
                                  // Non-image: try to find the file locally by name + size + hash
                                  // Search priority: project root → common user dirs → full home → Spotlight
                                  // P1 2026-08-27: attachments generated in-memory by the frontend
                                  // (large paste → pasted-text-*.txt, input.js paste handler) never
                                  // exist on disk — the fs walk + Spotlight search below is a
                                  // guaranteed miss costing 5-30s of silent processing. Skip
                                  // straight to the data-save branch when base64 data is in hand.
                                  val isFrontendBlob = name.startsWith("pasted-text-") && data.nonEmpty
                                  val home = os.home.toString
                                  val commonDirs = List("Downloads", "Desktop", "Documents")
                                    .map(d => s"$home/$d")
                                    .filter(d => java.nio.file.Files.isDirectory(java.nio.file.Path.of(d)))
                                  val searchPaths = projectRoot.toList ::: commonDirs ::: List(home)
                                  val localPath =
                                    if !isFrontendBlob && hash.nonEmpty && fileSize > 0 then
                                      findLocalFile(name, hash, fileSize, searchPaths)
                                    else None
                                  // Fallback: macOS Spotlight (finds files in Library, Containers, etc.)
                                  val spotlightPath = localPath match
                                    case Some(_) => localPath
                                    case None if !isFrontendBlob && hash.nonEmpty && fileSize > 0 =>
                                      spotlightSearch(name, hash, fileSize)
                                    case None => None
                                  spotlightPath match
                                    case Some(path) =>
                                      IO {
                                        savedPaths(attIdx) = path
                                        blocks += ContentBlock.Text(s"[用户附加文件: $path]")
                                        logger.info(s"Attachment '$name' resolved to local file: $path")
                                      }
                                    case None if data.nonEmpty =>
                                      val safeName = name.replaceAll("[/\\\\]", "_").replace("..", "_")
                                      val keyResult = ResourceKey.from(s"${System.nanoTime()}_$safeName")
                                      val decoded = scala.util.Try(java.util.Base64.getDecoder.decode(data)).toOption
                                      (ownerAccess, attachmentScope, decoded, keyResult.toOption) match
                                        case (Some(access), Some(sid), Some(bytes), Some(key)) =>
                                          AttachmentCommitService
                                            .at(uploadRoot)
                                            .commit(
                                              access,
                                              key,
                                              s"$sid/${key.value}",
                                              new java.io.ByteArrayInputStream(bytes)
                                            )
                                            .attempt
                                            .flatMap {
                                              case Right(path) =>
                                                IO {
                                                  savedPaths(attIdx) = path.toString
                                                  blocks += ContentBlock.Text(s"[用户附加文件: $path]")
                                                } *> logger.info(s"Saved attachment '$name' to $path")
                                              case Left(error) =>
                                                logger.warn(s"Failed to save attachment '$name': ${error.getMessage}")
                                            }
                                        case _ =>
                                          logger.warn(
                                            s"Attachment '$name' was not persisted: owner access unavailable or invalid data"
                                          )
                                      end match
                                    case None =>
                                      IO {
                                        logger
                                          .warn(s"Attachment '$name' not found locally (hash=$hash, size=$fileSize)")
                                        blocks += ContentBlock.Text(s"[用户附加文件: $name (未找到本地路径，请用工具搜索)]")
                                      }
                                  end match
                                end if
                              }
                          }
                        }

                        // IO.defer：本块**必须**在 attachmentWrites 跑完之后才求值。
                        // `*>` 的右参数是 by-value 的 IO（cats-effect `def *>[B](that: IO[B])`），
                        // 直接写 `attachmentWrites *> { … val attJson = … savedPaths … }` 会在
                        // **构造**期就 eager 求值整块 —— 那时 savedPaths 还是空 Map，attJson
                        // 落 path:null，即使落盘成功也照样断裂。这正是本 P0 的第二处根因
                        // （第一处是上面的 owner 身份错配）；defer 之后读盘与写盘才同序。
                        attachmentWrites *> IO.defer {
                          val sessionName = metaOpt.map(_.name).getOrElse("-")
                          val agentName = metaOpt.flatMap(_.agentName).getOrElse("")
                          logger.info(s"${logger.hl(sessionName)} User message: ${content
                              .take(60)}${if content.length > 60 then "..." else ""}") *>
                            logInputHistory(content, attachments, msgSessionId, sessionName, agentName) *>
                            // Record user message as UiMessage for history
                            (if msgSessionId.nonEmpty then
                               val attJson = attachments.zipWithIndex.map { case (att, idx) =>
                                 val name = att.hcursor.downField("name").as[String].getOrElse("")
                                 val mimeType = att.hcursor.downField("mimeType").as[String].getOrElse("")
                                 val savedPath = savedPaths.getOrElse(idx, "")
                                 io.circe.Json.obj(
                                   "name" -> name.asJson,
                                   "type" -> (if mimeType.startsWith("image/") then "image" else "file").asJson,
                                   "path" -> (if savedPath.nonEmpty then savedPath.asJson else Json.Null)
                                 )
                               }
                               // quote-message 一期（2026-10-09，spec §3.3）：帧 refs 里
                               // refType==='chat-message' 的快照落盘。多选引用批
                               // （2026-11-22）起**全量有序**产出：
                               //   · quote  = 首条（旧读法/旧前端逐字可用，单条行字节形态不变）
                               //   · quotes = ≥2 条时的全量有序数组（新前端逐条渲染）
                               // 缺席 ⇒ 两个键都不落 ⇒ 无引用行字节形态与旧 .ui.json 逐字相同。
                               val quoteSnaps = quotesFromRefs(json)
                               val quoteJson = quoteSnaps.headOption
                               val quotesJson =
                                 if quoteSnaps.sizeIs >= 2 then Some(io.circe.Json.fromValues(quoteSnaps))
                                 else None
                               val injected = json.hcursor.downField("injected").as[Boolean].getOrElse(false)
                               // tool-card-leak-on-reload 批（2026-11-02）：与
                               // dispatchUserText 同一落盘判据——回合进行中送来的输入
                               // 落 midTurn=true（回放折叠段边界的数据面依据；注入行
                               // 由 injected 自辨，本键只对真人输入有意义）。
                               midTurnAtPersist(msgSessionId).flatMap { midTurn =>
                                 sharedResources.sessionStore
                                   .appendUiMessages(
                                     msgSessionId,
                                     List(
                                       UiMessage.User(
                                         content,
                                         attJson,
                                         injected,
                                         timestamp = System.currentTimeMillis(),
                                         quote = quoteJson,
                                         quotes = quotesJson,
                                         midTurn = if injected then None else midTurn
                                       )
                                     )
                                   )
                                   .handleErrorWith(e =>
                                     logger.warn(s"Failed to record user UiMessage: ${e.getMessage}")
                                   )
                               }
                               // attachmentsSaved（用户附件点击统一批 2026-10-08）：live 渲染腿
                               // 前端只有 data/preview、没有落盘 path —— Pop 面的点击开 Canvas
                               // 依赖 item.path（popArtifacts.openMediaItemClick / buildFileCard
                               // 的 `if (item.path)` 闸）。把与 ui.json 同形的 [{name,type,path}]
                               // 回传请求方连接，前端据此原位重渲用户媒体行。纯文本帧（无附件）
                               // 不发；旧前端未知帧类型 = handlers 无登记 = no-op，协议零破坏。
                                 *> (if attJson.nonEmpty then
                                       wsSend(
                                         io.circe.Json.obj(
                                           "type" -> "attachmentsSaved".asJson,
                                           "sessionId" -> msgSessionId.asJson,
                                           "attachments" -> attJson.asJson
                                         )
                                       )
                                     else IO.unit)
                             else IO.unit) *> {
                              // 任务工具重做（2026-08-30）：打回语义退役——
                              // taskRefs/refs(refType=task) 的 processTaskReturns
                              // 路径整体移除。#303 D1: resolve non-task refs
                              // (file/document/html-element) into [引用: …]
                              // injection blocks; refType=task fail-open 跳过。
                              processRefs(json, blocks, msgSessionId).flatMap { _ =>
                                resolveConsoleUserInput(msgSessionId, content)
                                  .flatMap { resolvedContent =>
                                    if content.nonEmpty then blocks.update(0, ContentBlock.Text(resolvedContent))
                                    // device-provenance 批：标记块前插为首块（正文块逐字不动；
                                    // 会话显示面已在上方 appendUiMessages 落裸正文）。None =
                                    // 未声明设备 ⇒ 逐字节现状。
                                    val blocksList = deviceResolved.fold(blocks.toList)(
                                      nebflow.bridge.DeviceProvenance.prependMarker(_, blocks.toList)
                                    )
                                    // 输入框直通退役（2026-09-14 作者令）：typeless 帧不再探
                                    // hub 的 pending AskUser 槽位 —— 文本一律按普通消息投
                                    // AgentCommand.UserInput（= 引入直通之前的既有通道）。
                                    // 曾以直通覆盖的「刷新后 busy 标志丢失」窗口（#43-domain）
                                    // 随之回到功能前口径：pending 卡保持 pending、须点卡作答。
                                    // ref/附件携带帧本就只走本通道，形态逐字节不变。
                                    val isUserOrigin = !json.hcursor.downField("injected").as[Boolean].getOrElse(false)
                                    val titleSourceText =
                                      if resolvedContent.trim.nonEmpty then resolvedContent
                                      else
                                        attachments.headOption
                                          .flatMap(_.hcursor.downField("name").as[String].toOption)
                                          .map(_.trim)
                                          .filter(_.nonEmpty)
                                          .getOrElse("")
                                    ensureAgent(msgSessionId)(ref =>
                                      ref ! AgentCommand
                                        .UserInput(
                                          content,
                                          None,
                                          clientMessageId,
                                          Some(blocksList).filter(_.nonEmpty),
                                          chatWidth,
                                          deviceZone = nebflow.core.scheduler.TodoDue.deviceZoneFromFrame(json)
                                        )
                                    ) *>
                                      (if isUserOrigin && msgSessionId.nonEmpty && titleSourceText.nonEmpty then
                                         nebflow.llm.decision.SessionAutoTitleLeg
                                           .autoTitleFromUserText(
                                             sharedResources.sessionStore,
                                             sharedResources.providerRegistry,
                                             wsHub.broadcast,
                                             msgSessionId,
                                             titleSourceText
                                           )
                                           .void
                                           .handleErrorWith(_ => IO.unit)
                                           .start
                                           .void
                                       else IO.unit)
                                  }
                              }
                            }
                        }
                      }
                    } // end deviceResolved flatMap (device-provenance 批)
                  ) // end IO.uncancelable
              }
            else
              // fwdguard-impl (2026-09-17): 本准入谓词只数 `content`/`attachments`，
              // 而转发腿的载荷只走 `refs`（前端 input.js:672-673 又把 ref 剔出
              // attachments）⇒「转发后不附言直接发送」的帧在此被判为空帧丢弃。
              // 与 handleUserText 的 EMPTY 内容 WARN（:4309-4312）同族：那条只覆盖
              // immediateInput / userMessage 两条腿，本 typeless 腿此前**全静默**
              // （零日志零 turn，而前端已乐观置 busy ⇒ 会话永久转圈，且用户消息在
              // 所有台账里都不留痕）。此处只补**可观测性**：🔴 准入谓词与投递腿一字
              // 不改（作者 2026-09-17 Q1 取向：闸住前端，不放宽网关）。
              val frameHasRefsKey = json.hcursor.downField("refs").focus.isDefined
              logger.warn(
                "handleMessage(typeless): dropped frame with no content and no attachments " +
                  s"for session '$msgSessionId' — nothing dispatched " +
                  s"(frame was sent but carried no text; refs=$frameHasRefsKey, " +
                  s"clientMessageId=${clientMessageId.getOrElse("")})"
              ) *> IO.unit
            end if
      yield ()
      end for
    end if
  end handleMessage

  /**
   * F 步分发上下文:按帧把迁出臂所需的本类私有依赖打包给各域 handler
   * (引用与 eta 展开,构建零副作用)。
   */
  private def wsDispatchContext(
    sessionIdentity: Option[nebflow.bridge.SessionIdentity] = None,
    askOwner: Option[OwnerAccess] = None
  ): WsDispatchCtx =
    WsDispatchCtx(
      logger = logger,
      sessionService = sessionService,
      agentService = agentService,
      configService = configService,
      configRef = configRef,
      sessionStore = sessionStore,
      sharedResources = sharedResources,
      mcpManager = mcpManager,
      sttServiceRef = sttServiceRef,
      textSearch = textSearch,
      sessionTextBuffers = sessionTextBuffers,
      sessionThinkingBuffers = sessionThinkingBuffers,
      sessionTurnStarts = sessionTurnStarts,
      replayPendingAsksImpl = replayPendingAsks,
      listAllPendingAsksImpl = listAllPendingAsks,
      applyPermissionUpgradeImpl = applyPermissionUpgrade,
      persistGlobalSafetyModeImpl = persistGlobalSafetyMode,
      removeRootAgentImpl = removeRootAgent,
      stopChildDelegateActorsImpl = stopChildDelegateActors,
      forwardInteractionAnswerImpl = forwardInteractionAnswer,
      isRootScopeSessionImpl = isRootScopeSession,
      compactThresholdInfoImpl = compactThresholdInfo,
      ensureAgentImpl = ensureAgent,
      maybeSessionKickImpl = maybeSessionKick,
      broadcastServerConfigImpl = () => broadcastServerConfig,
      persistThinkingConfigImpl = persistThinkingConfig,
      persistWorkScheduleImpl = persistWorkSchedule,
      persistMcpServerEnabledImpl = persistMcpServerEnabled,
      broadcastMcpServersUpdateImpl = () => broadcastMcpServersUpdate,
      sendAgentSessionListImpl = sendAgentSessionList,
      sendAgentSessionListByNameImpl = sendAgentSessionListByName,
      sendMemoryStatusImpl = sendMemoryStatus,
      sendToolsListImpl = sendToolsList,
      expandTildeImpl = expandTilde,
      wsBrowseEventImpl = wsBrowseEvent,
      browseResultFrameImpl = WebSocketRoutes.browseFrame,
      browseErrorFrameImpl = WebSocketRoutes.browseErrorFrame,
      browseEntryCapImpl = WebSocketRoutes.BrowseEntryCap,
      resolveExplorerBaseRootImpl = resolveExplorerBaseRoot,
      admitWorkOrRefuseImpl = admitWorkOrRefuse,
      handleUserTextImpl = handleUserText,
      // 门户身份透传批（方案 A1）：immediateInput 腿的解析缝按本连接的会话身份
      // 闭包（None = Bearer 轨/REST headless ⇒ 解析面现状逐字节）。
      deviceProvenanceImpl = (json: io.circe.Json) => deviceProvenanceOf(json, sessionIdentity),
      skipCurrentFreezeWindowImpl = () => skipCurrentFreezeWindow,
      executeAskImpl = executeAsk,
      executeSkillImpl = executeSkill,
      resolveRootSessionIdImpl = resolveRootSessionId,
      projectCreateBroadcastImpl = (json: io.circe.Json) => wsHub.broadcast(json),
      // canvas ask 附图批：附图提问腿 + 已认证主体（落盘登记所有权）。
      handleAskUserTextImpl = handleAskUserText,
      askOwnerAccess = askOwner
    )
  end wsDispatchContext

  // ─────────── 来源设备标记（device-provenance 批，2026-10-23 作者令）───────────
  //
  // 作者令：消息来源标记从渠道级（微信/飞书）细化到设备级——「让你能知道是哪台
  // 设备来的，是否为我们设备列表里的设备」。本类是控制台腿的**唯一注入点**：
  //
  //   - 无 type 帧（输入框/队列/插件卡直投）与 `immediateInput` 帧（队列「立即
  //     发送」）两条腿在派发前经 [[deviceProvenanceOf]] 解析帧 `device` 键；
  //   - 标记只进模型面（`UserInput` blocks 首块 / `ImmediateInput` text 前缀），
  //     会话显示面（`.ui.json` 行、气泡）保持裸正文——source-marker relocation
  //     批（2026-10-01）的两 face 分离原样适用；
  //   - 帧不带 `device`（CLI `userMessage` / REST headless / 旧前端）⇒ None ⇒
  //     全部 face 逐字节不变（不声明不标注，不猜）。
  //
  // 纯函数面（解码/解析/渲染）在 [[nebflow.bridge.DeviceProvenance]]；本类只做
  // 花名册取数（neblink self + peers，Ref 读内存价）与接线。

  /** 花名册读数：self 身份 + peers 列表，映射为纯结构行。取数失败降级空册（未登记兜底，绝不冒认已登记）。 */
  private def deviceRosterEntries
    : IO[(Option[nebflow.bridge.DeviceRosterEntry], List[nebflow.bridge.DeviceRosterEntry])] =
    sharedResources.neblinkService match
      case None => IO.pure((None, Nil))
      case Some(svc) =>
        (
          svc.identity.map(i => Some(nebflow.bridge.DeviceRosterEntry(i.deviceId, i.deviceName))).attempt,
          svc.peers
            .map(ps => ps.map(p => nebflow.bridge.DeviceRosterEntry(p.deviceId, p.deviceName)))
            .attempt
        ).mapN((self, peers) =>
          (
            self.toOption.flatten,
            peers.getOrElse(Nil)
          )
        )

  /**
   * 帧的来源设备解析：`device` 键缺席/无 clientId ⇒ None（不标注——不声明不标注，
   * 不猜）；在场 ⇒ 对照花名册 + 会话身份出 [[ResolvedDevice]]。任何花名册/凭据
   * 异常都 fail-open（未登记/无锚），绝不影响消息本身的派发。
   *
   * 门户身份透传批（方案 A2/A3，2026-10-28）：`sessionIdentity` 在场时才读本机
   * owner 锚（OwnerIdentity.localAnchor——Bearer 轨/CLI 帧零文件 IO），owner
   * 等值命中 ⇒ 「已认证」级标记；缺席/不等 ⇒ 默认名兜底逐字。
   */
  private def deviceProvenanceOf(
    json: io.circe.Json,
    sessionIdentity: Option[nebflow.bridge.SessionIdentity] = None
  ): IO[Option[nebflow.bridge.ResolvedDevice]] =
    nebflow.bridge.ClientDevice.fromFrame(json) match
      case None => IO.pure(None)
      case Some(client) =>
        // owner 锚按需读：仅会话轨连接付一次凭据文件读（token 键控缓存）；Bearer
        // 轨/CLI 帧零 IO（行为逐字节不变）。
        val anchorIO: IO[Option[nebflow.bridge.OwnerAnchor]] =
          if sessionIdentity.isDefined then OwnerIdentity.localAnchor else IO.pure(None)
        // flatMapN：判词日志必须绑进链——mapN 纯函数块里裸 logger.info 是孤儿
        // IO（构造即丢弃，永不执行；与 ConsoleTicketRoutes 兑换日志同款坑）。
        (deviceRosterEntries, anchorIO).flatMapN { case ((self, peers), anchor) =>
          val resolved =
            nebflow.bridge.DeviceProvenance.resolve(client, self, peers, sessionIdentity, anchor)
          logger
            .info(
              s"Device provenance: '${resolved.display}' (enrolled=${resolved.enrolled}, " +
                s"authenticated=${resolved.sessionAuthenticated}) clientId=${client.clientId.take(8)}…"
            )
            .as(Some(resolved))
        }

  /**
   * 热重启 draining 工作准入闸（hot-restart 批设计 §3.3，WS 侧 choke 点）：包裹
   * 工作型消息入口（userMessage / immediateInput——REST 的 handleMessagePublic
   * 同走本 handleMessage，故 REST 工作型路径一并覆盖）。draining 置位期间拒绝
   * 并回 workRefused 帧（503 + retryAfter 语义）；遗漏准入点的兜底 = 崩溃恢复
   * sweep（设计 R2）。非 draining 期间零开销旁路（行为与既有完全一致）。
   */
  private def admitWorkOrRefuse(wsSend: io.circe.Json => IO[Unit])(cont: IO[Unit]): IO[Unit] =
    nebflow.core.hotrestart.HotRestart.admissionGate.flatMap {
      case Right(()) => cont
      case Left(reason) =>
        logger.warn(s"[hot-restart] work refused during draining: $reason") *>
          wsSend(
            io.circe.Json.obj(
              "type" -> "workRefused".asJson,
              "reason" -> reason.asJson,
              "retryAfterMs" -> 5000.asJson
            )
          )
    }

  /**
   * Shared body for the user-text input cases ("immediateInput" from the
   * frontend, "userMessage" from the CLI). Persists the user message as a
   * UiMessage bubble, then dispatches ImmediateInput to the session's agent.
   * The headless turn endpoint (POST /api/sessions/:id/turn) mirrors this
   * same sequence via [dispatchUserText] — keep the two in sync.
   *
   * 2026-08-25 22:28 裁定（覆盖同日 14:40 的「用户消息=全局跳过」）：发送
   * 文字消息**不再**触发全局解冻——冻结态下解冻的唯一入口 = skipFreeze 命令
   * （前端「跳过本次」按钮）或冻结段自然结束。消息到达 Frozen agent 后由
   * dispatch gate 拦截排队（B5 系统输入排队语义），不唤醒不解冻。前端在
   * 冻结态禁用输入栏，此处不再调 skipCurrentFreezeWindow 保持语义干净。
   */
  /**
   * @param fromUser
   *   ② (2026-09-11, queue-direct-pass diagnosis §2): is this text a real
   *   human message? Required (no default) so every entry point states its
   *   origin. 真人口径（Nebula 代裁，可被作者推翻）= WS 直投（浏览器
   *   `immediateInput` / 无 type 帧）+ CLI `userMessage`；REST headless
   *   (`rest-turn`) 算程序 ⇒ false。The flag is threaded into
   *   [[dispatchUserText]] → `AgentCommand.ImmediateInput(fromUser = …)` so the
   *   idle judgement (`clientMessageId.isDefined || fromUser`) keeps the
   *   human turn free of an injection source.
   * @param device
   *   来源设备解析读数（device-provenance 批，2026-10-23）：帧 `device` 键对照
   *   花名册的读数；`None`（默认）= 客户端未声明 ⇒ 全部 face 逐字节不变。在场时
   *   标记只进模型面（ImmediateInput text 前缀），UiMessage 行保持裸正文。
   */
  private def handleUserText(
    sessionId: String,
    content: String,
    source: String,
    fromUser: Boolean,
    device: Option[nebflow.bridge.ResolvedDevice] = None,
    // P3 磁盘邮箱批：客户端幂等键透传（见 dispatchUserText 同名参数）。
    clientMessageId: Option[String] = None,
    deviceZone: Option[String] = None
  ): IO[Unit] =
    if sessionId.nonEmpty && content.nonEmpty then
      // 输入框直通退役（2026-09-14 作者令）：输入框文本一律按普通消息投递 ——
      // 不再探 hub 的 pending AskUser 槽位，文本也不再成为卡片答案
      // （[[dispatchUserText]] = 唯一入队路径）。pending 卡保持 pending，
      // 只能在卡片上作答；headless REST (`rest-turn`) 与输入框同腿，形态不变。
      dispatchUserText(sessionId, content, source, fromUser, device, clientMessageId, deviceZone = deviceZone)
    else
      // P1 2026-08-27 (frontend c1d57710): the queue "send-now" branch emitted an
      // empty-content frame (attachments dropped), which reached this path and was
      // silently dropped here — the defining feature of the incident was ZERO logs /
      // zero user feedback. An empty payload is not a dispatchable turn, but it must
      // leave a trace so a lost user message is diagnosable instead of invisible.
      // (Note: the default no-type frame path tolerates content-empty + attachments
      // payloads; this text-only path has no attachments to fall back on.)
      logger.warn(
        s"handleUserText($source): dropped EMPTY content for session '$sessionId' — no turn dispatched (frame was sent but carried no text)"
      ) *> IO.unit
  end handleUserText

  /**
   * canvas ask 附图批：附图提问腿。与 handleUserText 同一落盘/派发腿（dispatchUserText），
   * 区别只在于允许「图+无正文」（有图不算空）并携带 UI 行件与模型侧块。
   */
  private def handleAskUserText(
    sessionId: String,
    content: String,
    attachments: List[io.circe.Json],
    blocks: List[ContentBlock]
  ): IO[Unit] =
    if sessionId.nonEmpty && (content.nonEmpty || blocks.nonEmpty) then
      val clearAndPush =
        if nebflow.core.ask.AskSessions.isAskSession(sessionId) then
          val now = System.currentTimeMillis()
          nebflow.core.ask.AskGatewayServices.instance.traverse_(_.registry.clearTerminal(sessionId)) *>
            wsHub
              .broadcast(
                WsAskHandlers.askStatusJson(
                  sessionId,
                  status = "running",
                  running = true,
                  startedAt = now,
                  lastActivityAt = now
                )
              )
              .handleError(_ => ())
        else IO.unit
      clearAndPush *>
        dispatchUserText(
          sessionId,
          content,
          "ask-dock",
          fromUser = true,
          attachments = attachments,
          mediaBlocks = blocks
        )
    else IO.unit

  /**
   * Normal message dispatch: user bubble + immediate injection into the
   * agent's turn pipeline. The ONLY path that enqueues user text — the
   * input-box AskUser passthrough that used to bypass it was retired
   * 2026-09-14 (作者令「把 AskUserQuestion 通过输入框回答的功能关了」).
   *
   * ② (2026-09-11): `fromUser` rides along onto the ImmediateInput so the
   * agent can tell 真人文本 (WS immediateInput / CLI userMessage) apart from
   * server-side injections — without it the text lands in the
   * `clientMessageId=None ⇒ source="tool"` fallback (idle conversion) and
   * renders as a bogus TOOL card. `fromUser` is a required parameter so no
   * caller can silently inherit the wrong origin.
   */
  private def dispatchUserText(
    sessionId: String,
    content: String,
    source: String,
    fromUser: Boolean,
    device: Option[nebflow.bridge.ResolvedDevice] = None,
    // P3 磁盘邮箱批（作者 2026-11-05 10:46）：把 WS 边界 `:2005` 已解析出的客户端
    // 幂等键**穿到 ImmediateInput**——改前它在 Gateway→agent 转换处蒸发，真人文字
    // 主腿因此没有任何幂等面（重发同一帧 = 可能双跑）。加性尾参，缺席逐字现状。
    clientMessageId: Option[String] = None,
    // canvas ask 附图批：UI 行件（UiMessage.User.attachments）与模型侧附加块
    // （vision 块 + 标签线；正文块由本函数按解析后的 content 前置）。缺席 = Nil ⇒ 逐字现状。
    attachments: List[io.circe.Json] = Nil,
    mediaBlocks: List[ContentBlock] = Nil,
    deviceZone: Option[String] = None
  ): IO[Unit] =
    logger.info(s"User text ($source) for session $sessionId (${content.length} chars)") *>
      // tool-card-leak-on-reload 批（2026-11-02）：回合内插话判定在**落盘这一瞬**
      // 取（注册表 Processing = 引擎回合在跑），随行落 `midTurn=true`。这是回放
      // 折叠段边界判据的数据面依据 —— 回合中插话不再把同一回合劈成两段。
      midTurnAtPersist(sessionId).flatMap { midTurn =>
        sessionStore.appendUiMessages(
          sessionId,
          List(UiMessage.User(content, attachments, timestamp = System.currentTimeMillis(), midTurn = midTurn))
        )
      } *>
      // Hard-recovery P4: if the target turn is wedged (Processing + idle >
      // SessionKickIdleSec), break it BEFORE queueing — the queued message
      // injects at the turn boundary the kick creates (user intent first).
      maybeSessionKick(sessionId, s"userMessage:$source") *>
      // device-provenance 批：标记只进模型面（text 前缀，BridgeOrigin.compose 同序
      // ——标记块、空行、正文）；上方 UiMessage 行保持裸正文（两 face 分离原律）。
      (if fromUser then resolveConsoleUserInput(sessionId, content)
       else IO.pure(content)).flatMap { resolvedContent =>
        // 附图批：带媒体块时块即整条模型输入（AgentIdle 以 blocks 为准、text 只作
        // 无块回退），故正文块前置于附加块；无媒体 ⇒ blocks=None 逐字现状。
        val inputBlocks =
          if mediaBlocks.isEmpty then None
          else Some((if resolvedContent.nonEmpty then List(ContentBlock.Text(resolvedContent)) else Nil) ++ mediaBlocks)
        ensureAgent(sessionId)(ref =>
          ref ! AgentCommand.ImmediateInput(
            device.fold(resolvedContent)(nebflow.bridge.DeviceProvenance.compose(_, resolvedContent)),
            blocks = inputBlocks,
            fromUser = fromUser,
            clientMessageId = clientMessageId,
            deviceZone = deviceZone
          )
        ) *>
          (if fromUser && sessionId.nonEmpty && resolvedContent.nonEmpty then
             nebflow.llm.decision.SessionAutoTitleLeg
               .autoTitleFromUserText(
                 sharedResources.sessionStore,
                 sharedResources.providerRegistry,
                 wsHub.broadcast,
                 sessionId,
                 resolvedContent
               )
               .void
               .handleErrorWith(_ => IO.unit)
               .start
               .void
           else IO.unit)
      }

  /**
   * 冻结「跳过本次」唯一入口（2026-08-25 22:28 裁定）：前端冻结按钮发
   * skipFreeze 命令 → 置 freezeSkipUntilRef = 窗口结束时刻（eval 的
   * nextChangeAt；全天冻结兜底下一午夜）并立即 FreezeScheduler.scan——所有
   * Frozen agent 收到 CheckFreezeGate 重评估 → evalWithSkip 视为段外 →
   * 恢复工作（drain 冻结期间排队的消息）。窗口结束后 skip 自然过期，下一
   * 冻结段照常冻结（跳过非永久）。用户文字消息**不再**触发本函数（22:28
   * 裁定，见 handleUserText）。
   */
  private def skipCurrentFreezeWindow: IO[Unit] =
    for
      cfg <- sharedResources.freezeScheduleRef.get
      existingSkip <- sharedResources.freezeSkipUntilRef.get
      now = System.currentTimeMillis()
      window = nebflow.core.schedule.FreezeSchedule.evalWithSkip(cfg, existingSkip, now)
      _ <-
        if window.frozen then
          val until = nebflow.core.schedule.FreezeSchedule.skipUntilFor(window, now)
          logger.info(
            s"Freeze window skipped (skipFreeze; skipUntil=${until.map(u => new java.util.Date(u).toString).getOrElse("none")})"
          ) *>
            sharedResources.freezeSkipUntilRef.set(until) *>
            // P0（2026-08-30）：skip 持久化——重启/刷新后重连仍可见 skipped=true
            // （此前仅内存 Ref，后端进程重启即丢 → 输入框重新冻结）。best-effort：
            // 写盘失败不阻塞解冻（scan/broadcast 照常），warn 留痕。
            nebflow.core.schedule.FreezeSchedule
              .persistSkip(nebflow.shared.PathUtil.dataRoot, until)
              .handleErrorWith(e => logger.warn(s"Failed to persist freeze skip: ${e.getMessage}")) *>
            nebflow.core.processor.FreezeScheduler.scan(sharedResources) *>
            // 现象 2 契约（2026-08-30）：跳过 → 立即广播全局冻结态——前端输入栏
            // 状态机从 serverConfig.freezeState 读 frozen=false，不等任何 agent
            // 的 resumed 事件（无活跃 agent 时也要即时解除禁用）。
            broadcastServerConfig
        else IO.unit
    yield ()
  end skipCurrentFreezeWindow

  /**
   * Headless turn entry (P0 benchmark): dispatch a user text into a session
   * exactly like the WS "immediateInput"/"userMessage" cases do. Exposed for
   * RestApiRoutes' synchronous turn endpoint. Named distinctly from the WS
   * dispatch (QC nit, 2026-08-30): no overload shadowing, and the name says
   * REST-deterministic — this path and the WS input box share the same leg
   * ([[dispatchUserText]]); the AskUser passthrough probe they used to differ
   * on was retired 2026-09-14.
   */
  def dispatchHeadlessTurn(sessionId: String, content: String): IO[Unit] =
    // ② 口径（Nebula 代裁，可被作者推翻）：REST headless 是「程序」在投文本
    // （P0 benchmark / 外部脚本），不是人 ⇒ 显式 fromUser = false，保持既有
    // 注入来源标注（rest-turn 与输入框同腿：直落 dispatchUserText；输入框直通
    // 已于 2026-09-14 退役，此处不再有来源分叉）。
    handleUserText(sessionId, content, source = "rest-turn", fromUser = false)

  // ============================================================
  // Local file search for smart attachment resolution
  // ============================================================

  /** Directories to skip during filesystem search — build artifacts, caches, system dirs. */
  private val skipDirs = Set(
    "node_modules",
    ".git",
    "build",
    "target",
    "dist",
    ".cache",
    "__pycache__",
    ".gradle",
    ".idea",
    ".vscode",
    ".nebflow",
    // L3 rebrand compat: the brand data dir name must be ignored too
    // (identical to ".nebflow" today; duplicate entries are harmless here)
    Branding.homeDirName,
    "Library",
    "Applications",
    "Trash",
    ".Trash",
    ".npm",
    ".yarn",
    ".pnpm-store",
    ".cargo",
    ".rustup",
    ".conda",
    ".venv",
    "venv",
    "DerivedData",
    ".m2",
    ".ivy2",
    ".sbt",
    ".coursier",
    "Pods",
    "vendor",
    "bower_components",
    "Movies"
  )

  private def resolveConsoleUserInput(sessionId: String, content: String): IO[String] =
    for
      resolved <- ConsoleQuoteResolver.resolve(content, sharedResources.scheduledTaskStore, sharedResources.msgTokens)
      isTemp <-
        if sessionId.nonEmpty && (resolved.contains("#") || resolved.contains("@")) then
          nebflow.agent.BotIdentityResolver.isTempSession(Some(sessionId), sharedResources.sessionStore)
        else IO.pure(false)
      out <-
        if isTemp then
          (
            nebflow.core.project.ProjectStore.list(),
            nebflow.core.BotStore.default.list.handleError(_ => Nil),
            nebflow.agent.MountedProjectList.rosterDeviceInfo.handleError(_ => Map.empty)
          ).parMapN { (projects, bots, devInfoMap) =>
            ConsoleQuoteResolver.expandTempProjectMentions(
              text = resolved,
              projects = projects,
              bots = bots,
              deviceInfo = devInfoMap,
              selfDeviceId = nebflow.core.project.ProjectStore.currentSelfDeviceId,
              includeContextDetails = true
            )
          }
        else IO.pure(resolved)
    yield out

  /**
   * #303 D1/D5: resolve unified refs (refType ≠ task) into [引用: …]
   * injection blocks appended to the user message (spec §2.3 ③). Pointer
   * semantics — source + anchor only, never content (D5, ≤ ~100 token).
   * refType=task refs are gone (任务工具重做 2026-08-30, 打回退役) — they
   * fall through as unknown and are skipped fail-open (never block the
   * message or the other refs).
   */
  private def processRefs(
    frame: io.circe.Json,
    blocks: scala.collection.mutable.ListBuffer[ContentBlock],
    sessionId: String
  ): IO[Unit] =
    val refs = frame.hcursor.downField("refs").as[List[io.circe.Json]].getOrElse(Nil)
    refs.traverse_ { ref =>
      val refType = ref.hcursor.downField("refType").as[String].getOrElse("")
      if refType == "chat-message" then
        ConsoleQuoteResolver
          .structured(ref, sessionId, sharedResources.msgTokens)
          .map(block => blocks += ContentBlock.Text(block))
          .void
      else
        IO { if refType != "task" then RefResolver.resolve(ref).foreach(block => blocks += ContentBlock.Text(block)) }
    }

  end processRefs

  /**
   * quote-message 一期（2026-10-09，spec §3.3）：帧 refs 里 refType==='chat-message'
   * 的首条 → 落盘 quote 快照 Json（UiMessage.User.quote）。形状（引擎不解释内部
   * 字段，原样落盘原样下发）：
   *   { refMessageId, excerpt ≤80, senderRole, senderName?, ts?, attachments? }
   * 无 chat-message ref / 形态不合 ⇒ None（编码器缺席不落键，旧行字节形态不变）。
   * excerpt 一律过 RefResolver.sanitize 再截 80（引用块快照的防伪同源）。
   * attachments（附件批 2026-10-31 作者令「引用要支持你发的文件 图片等」）：
   * content.attachments 的**白名单**拷贝 —— 每项只留 type（image|video|file）/
   * name/path（sanitize + 截长，cap 8），前端 preview（data: 内联字节）不落盘。
   *
   * 叠卡单张引用（2026-11-02 作者令「让叠卡的图片可以分开引用」）：content 可带
   * itemIndex（0 基，≤99）/itemTotal（该组张数，≤99）——两张量都是**位置标注**，
   * 引用目标仍是 refMessageId（寻址/降级矩阵不变）。缺失/非法 ⇒ 不落键（旧载荷
   * 落盘字节形态逐字不变，旧行渲染零变化）。
   *
   * 🔴 多选引用批（2026-11-22 作者令逐字「还有支持 多选引用 现在引用两个还做不到」）：
   * 旧实现 `refs.find(...)` 只取**首条** chat-message ref —— 这是「一条回复只带一条
   * 引用」在**落盘/历史重放**侧的唯一断点（投递侧 `processRefs` 经 `refs.traverse_`
   * 本来就逐条注入，前端 refs 数组也一直是全量）。现改为按 refs 顺序**逐条**产出
   * 快照数组（顺序 = 前端选择顺序 = 注入顺序），调用方据此落 `quote`（首条，旧读法
   * 逐字可用）+ `quotes`（≥2 条时的全量有序数组，新读法逐条渲染）。条数 cap =
   * MAX_PENDING_QUOTES（与前端引用态上限同值，防失控帧）。
   */
  private def quotesFromRefs(frame: io.circe.Json): List[io.circe.Json] =
    val refs = frame.hcursor.downField("refs").as[List[io.circe.Json]].getOrElse(Nil)
    refs
      .filter { r =>
        val rt = r.hcursor.downField("refType").as[String].getOrElse("")
        rt == "chat-message" || rt == "friend-message"
      }
      .take(MaxPendingQuotes)
      .flatMap { ref =>
        val c = ref.hcursor
        val rt = c.downField("refType").as[String].getOrElse("")
        val src = c.downField("source")
        val mid = RefResolver.sanitize(src.downField("messageId").as[String].getOrElse(""))
        if mid.isEmpty then None
        else if rt == "friend-message" then
          val rawExcerpt = c.downField("content").downField("preview").as[String].getOrElse("") match
            case "" => c.downField("content").downField("fullText").as[String].getOrElse("")
            case s => s
          val excerpt = RefResolver.sanitize(rawExcerpt).take(80)
          val senderName = List(
            src.downField("conversationName").as[String].getOrElse(""),
            src.downField("friendName").as[String].getOrElse("")
          ).map(RefResolver.sanitize).find(_.nonEmpty).getOrElse("")
          val base = scala.collection.mutable.LinkedHashMap[String, io.circe.Json](
            "refMessageId" -> mid.asJson,
            "excerpt" -> excerpt.asJson,
            "senderRole" -> "social".asJson
          )
          if senderName.nonEmpty then base("senderName") = senderName.asJson
          Some(io.circe.Json.fromFields(base))
        else
          val excerpt = RefResolver
            .sanitize(c.downField("content").downField("excerpt").as[String].getOrElse(""))
            .take(80)
          val role = RefResolver.sanitize(src.downField("senderRole").as[String].getOrElse("user"))
          val base = scala.collection.mutable.LinkedHashMap[String, io.circe.Json](
            "refMessageId" -> mid.asJson,
            "excerpt" -> excerpt.asJson,
            "senderRole" -> role.asJson
          )
          src
            .downField("senderName")
            .as[String]
            .toOption
            .map(RefResolver.sanitize)
            .filter(_.nonEmpty)
            .foreach(n => base("senderName") = n.asJson)
          c.downField("meta")
            .downField("ts")
            .as[Long]
            .toOption
            .filter(_ > 0)
            .foreach(ts => base("ts") = ts.asJson)
          val atts = c
            .downField("content")
            .downField("attachments")
            .as[List[io.circe.Json]]
            .getOrElse(Nil)
            .take(8)
            .flatMap { a =>
              val tpe = a.hcursor.downField("type").as[String].getOrElse("file") match
                case "image" => "image"
                case "video" => "video"
                case _ => "file"
              val name = RefResolver.sanitize(a.hcursor.downField("name").as[String].getOrElse("")).take(200)
              val path = RefResolver.sanitize(a.hcursor.downField("path").as[String].getOrElse("")).take(600)
              if name.isEmpty && path.isEmpty then None
              else
                Some(
                  io.circe.Json.obj(
                    "type" -> tpe.asJson,
                    "name" -> name.asJson,
                    "path" -> (if path.nonEmpty then path.asJson else Json.Null)
                  )
                )
            }
          if atts.nonEmpty then base("attachments") = io.circe.Json.fromValues(atts)
          // 叠卡单张引用（2026-11-02）：「第 N 张」位置标注。itemIndex 0 基、≤99；
          // itemTotal 只在 > itemIndex 且 ≤99 时落（组张数，展示「第 N/M 张」）。
          // 两者都缺席/非法 ⇒ 不落键 ⇒ 旧载荷的快照字节形态逐字不变。
          val itemIndex = c.downField("content").downField("itemIndex").as[Int].toOption.filter(i => i >= 0 && i <= 99)
          itemIndex.foreach { i =>
            base("itemIndex") = i.asJson
            c.downField("content")
              .downField("itemTotal")
              .as[Int]
              .toOption
              .filter(n => n > i && n <= 99)
              .foreach(n => base("itemTotal") = n.asJson)
          }
          Some(io.circe.Json.fromJsonObject(io.circe.JsonObject.fromIterable(base)))
        end if
      }

  end quotesFromRefs

  /**
   * Search for a file by name and verify its SHA-256 hash matches.
   * Searches directories in priority order. Does NOT follow symlinks.
   * First matches by filename + size (cheap), then verifies by SHA-256 (expensive).
   *
   * @param name filename to search for
   * @param expectedHash SHA-256 hex hash of the uploaded file
   * @param expectedSize file size in bytes (used for fast pre-filtering)
   * @param searchPaths directories to search in priority order
   * @return absolute path of a matching local file, or None
   */
  private def findLocalFile(
    name: String,
    expectedHash: String,
    expectedSize: Long,
    searchPaths: List[String]
  ): Option[String] =
    import java.nio.file.{FileVisitResult, Files, Path, SimpleFileVisitor}
    import java.security.MessageDigest

    val targetName = name.replaceAll("[/\\\\]", "_").replace("..", "_")
    if targetName.isEmpty then None
    else
      val candidates = scala.collection.mutable.ListBuffer.empty[(Path, Long, Long)] // (path, mtime, size)

      for searchRoot <- searchPaths if candidates.isEmpty do
        val rootPath = Path.of(searchRoot)
        if Files.isDirectory(rootPath) then
          try
            // No FOLLOW_LINKS — avoids symlink loops on macOS bundles (.fcpcache etc.)
            Files.walkFileTree(
              rootPath,
              java.util.EnumSet.noneOf(classOf[java.nio.file.FileVisitOption]),
              Integer.MAX_VALUE,
              new SimpleFileVisitor[Path]:
                override def preVisitDirectory(
                  dir: Path,
                  attrs: java.nio.file.attribute.BasicFileAttributes
                ): FileVisitResult =
                  if skipDirs.contains(dir.getFileName.toString) then FileVisitResult.SKIP_SUBTREE
                  else FileVisitResult.CONTINUE

                override def visitFile(
                  file: Path,
                  attrs: java.nio.file.attribute.BasicFileAttributes
                ): FileVisitResult =
                  // Fast filter: match filename + size before expensive hash computation
                  if file.getFileName.toString == targetName && attrs.isRegularFile && attrs.size == expectedSize then
                    candidates += ((file, attrs.lastModifiedTime.toMillis, attrs.size))
                  FileVisitResult.CONTINUE

                override def visitFileFailed(file: Path, exc: java.io.IOException): FileVisitResult =
                  FileVisitResult.CONTINUE
            )
          catch
            case _: Exception => // skip inaccessible directories
        end if
      end for
      if candidates.isEmpty then None
      else
        // Verify SHA-256 for each candidate (already pre-filtered by name + size)
        val hashMatches = candidates.toList.filter { (path, _, _) =>
          try
            val bytes = Files.readAllBytes(path)
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            val hex = digest.map(b => String.format("%02x", b)).mkString
            hex == expectedHash
          catch case _: Exception => false
        }

        hashMatches match
          case Nil => None
          case (p, _, _) :: Nil => Some(p.toString)
          case multiple =>
            // Multiple identical copies: pick the most recently modified with shortest path
            val sorted = multiple.sortBy { (path, mtime, _) =>
              (-mtime, path.toString.length)
            }
            val chosen = sorted.head._1.toString
            logger.info(s"Attachment '$name': ${multiple.size} local copies with same hash, chose: $chosen")
            Some(chosen)
      end if
    end if
  end findLocalFile

  /**
   * macOS Spotlight fallback — finds files that the filesystem walk misses
   *  (e.g. files inside ~/Library/Containers for WeChat, Telegram, etc.).
   */
  private def spotlightSearch(
    name: String,
    expectedHash: String,
    expectedSize: Long
  ): Option[String] =
    import java.security.MessageDigest
    val safeName = name.replaceAll("[/\\\\]", "_").replace("..", "_")
    try
      val cmd = Seq("mdfind", "-name", safeName)
      // Platform gate (P13): `mdfind` ships on macOS only — off macOS the
      // Spotlight fallback is a bounded no-op instead of a failing spawn.
      val output =
        if sys.props.getOrElse("os.name", "").toLowerCase.contains("mac") then scala.sys.process.Process(cmd).!!
        else ""
      val lines = output.trim.split("\n").iterator.filter(_.nonEmpty)
      // Filter by size (cheap), then verify hash (expensive)
      lines.find { line =>
        val file = java.nio.file.Path.of(line)
        java.nio.file.Files.exists(file) &&
        java.nio.file.Files.isRegularFile(file) &&
        java.nio.file.Files.size(file) == expectedSize && {
          try
            val bytes = java.nio.file.Files.readAllBytes(file)
            val hex = MessageDigest
              .getInstance("SHA-256")
              .digest(bytes)
              .map(b => String.format("%02x", b))
              .mkString
            hex == expectedHash
          catch case _: Exception => false
        }
      }
    catch case _: Exception => None
    end try
  end spotlightSearch

  // ============================================================
  // UI Message recording — wraps wsSend to persist frontend-renderable history
  // ============================================================
  // process-recorder 批（2026-11-01）：本包装自此只承载 **root 帧族**（textDelta /
  // thinking / toolStart / roundComplete / done / toolEnd / askUser / …，按 ctor
  // `sessionId` 落盘）。agent* 帧族（按帧内 nodeSessionId 落盘）已整体移交
  // `ProcessRecorder`（wsHub.registerListener 监听者位，单写者）——见下方 P1 注记。
  // 下述三缓冲的键自此只有 root sessionId（node-* 键的缓冲在 recorder，含孤儿扫）。

  /** Per-session accumulator for text deltas (emitted one-by-one, saved on textDone). Root-frame family only — node-* keys live in ProcessRecorder. */
  private val sessionTextBuffers: Ref[IO, Map[String, String]] =
    Ref.unsafe[IO, Map[String, String]](Map.empty)

  /** Per-session accumulator for thinking deltas. Root-frame family only. */
  private val sessionThinkingBuffers: Ref[IO, Map[String, String]] =
    Ref.unsafe[IO, Map[String, String]](Map.empty)

  /** Per-session turn start time — set on first streaming event, consumed on done. Root-frame family only. */
  private val sessionTurnStarts: Ref[IO, Map[String, Long]] =
    Ref.unsafe[IO, Map[String, Long]](Map.empty)

  // `private[gateway]`：Test seam（ProcessRecorderSpec S5 root 零漂移行为钉直调；
  // 类外无生产调用点——生产仅本类 :183/:498 两处自用）。
  private[gateway] def makeRecordingWsSend(
    sessionId: String,
    underlying: io.circe.Json => IO[Unit]
  ): io.circe.Json => IO[Unit] = json =>
    val hc = json.hcursor
    val eventType = hc.downField("type").as[String].getOrElse("")
    val record = eventType match
      case "thinkingDelta" =>
        val delta = hc.downField("delta").as[String].getOrElse("")
        if delta.nonEmpty then
          sessionTurnStarts
            .update(m => if m.contains(sessionId) then m else m.updated(sessionId, System.currentTimeMillis())) *>
            sessionThinkingBuffers.update(m => m.updatedWith(sessionId)(_.map(_ + delta).orElse(Some(delta))))
        else IO.unit

      case "thinking" =>
        sessionTurnStarts
          .update(m => if m.contains(sessionId) then m else m.updated(sessionId, System.currentTimeMillis()))

      case "textDelta" =>
        // Accumulate text for this session
        val delta = hc.downField("delta").as[String].getOrElse("")
        if delta.nonEmpty then
          sessionTurnStarts
            .update(m => if m.contains(sessionId) then m else m.updated(sessionId, System.currentTimeMillis())) *>
            sessionTextBuffers.update(m => m.updatedWith(sessionId)(_.map(_ + delta).orElse(Some(delta))))
        else IO.unit

      case "streamReset" =>
        sessionTextBuffers.update(_ - sessionId) *>
          sessionThinkingBuffers.update(_ - sessionId)

      case "toolStart" =>
        val toolLabel = hc.downField("label").as[String].getOrElse("")
        val pushToolStatus =
          if nebflow.core.ask.AskSessions.isAskSession(sessionId) then
            val now = System.currentTimeMillis()
            underlying(
              WsAskHandlers.askStatusJson(
                sessionId,
                status = "running",
                running = true,
                lastActivityAt = now,
                activity = toolLabel
              )
            ).handleError(_ => ())
          else IO.unit
        sessionTurnStarts
          .update(m => if m.contains(sessionId) then m else m.updated(sessionId, System.currentTimeMillis()))
        // Flush accumulated text + thinking before tool execution, matching frontend finishAi() behavior.
        // Without this, text output before a tool call stays in the in-memory buffer and is lost
        // when the user switches sessions before the final "done" event.
          *> sessionTextBuffers
            .modify { m =>
              val text = m.getOrElse(sessionId, "")
              (m - sessionId, text)
            }
            .flatMap { text =>
              if text.nonEmpty then
                sessionThinkingBuffers
                  .modify { m =>
                    val thinking = m.getOrElse(sessionId, "")
                    (m - sessionId, thinking)
                  }
                  .flatMap { thinking =>
                    sharedResources.sessionStore.appendUiMessages(
                      sessionId,
                      List(
                        UiMessage
                          .Ai(
                            text,
                            None,
                            None,
                            Option.when(thinking.nonEmpty)(thinking),
                            System.currentTimeMillis(),
                            isRoot = hc.get[Boolean]("isRoot").toOption
                          )
                      )
                    )
                  }
              else
                sessionThinkingBuffers.update(_ - sessionId)
                IO.unit
            } *> pushToolStatus

      case "roundComplete" =>
        // Flush accumulated text + thinking for the current round (same as toolStart).
        // The backend is about to start a new LLM round via pipeLlmCall.
        sessionTextBuffers
          .modify { m =>
            val text = m.getOrElse(sessionId, "")
            (m - sessionId, text)
          }
          .flatMap { text =>
            if text.nonEmpty then
              sessionThinkingBuffers
                .modify { m =>
                  val thinking = m.getOrElse(sessionId, "")
                  (m - sessionId, thinking)
                }
                .flatMap { thinking =>
                  sharedResources.sessionStore.appendUiMessages(
                    sessionId,
                    List(
                      UiMessage
                        .Ai(
                          text,
                          None,
                          None,
                          Option.when(thinking.nonEmpty)(thinking),
                          System.currentTimeMillis(),
                          isRoot = hc.get[Boolean]("isRoot").toOption
                        )
                    )
                  )
                }
            else
              sessionThinkingBuffers.update(_ - sessionId)
              IO.unit
          }

      case "done" =>
        val model = hc.downField("model").as[Option[String]].getOrElse(None)
        sessionTurnStarts
          .modify { m =>
            val start = m.getOrElse(sessionId, 0L)
            (m - sessionId, start)
          }
          .flatMap { startTime =>
            val durationMs = if startTime > 0 then Some(System.currentTimeMillis() - startTime) else None
            sessionTextBuffers
              .modify { m =>
                val text = m.getOrElse(sessionId, "")
                (m - sessionId, text)
              }
              .flatMap { text =>
                sessionThinkingBuffers
                  .modify { m =>
                    val thinking = m.getOrElse(sessionId, "")
                    (m - sessionId, thinking)
                  }
                  .flatMap { thinking =>
                    val thinkingOpt = Option.when(thinking.nonEmpty)(thinking)
                    val recordEffect =
                      if text.nonEmpty || thinkingOpt.isDefined then
                        sharedResources.sessionStore.appendUiMessages(
                          sessionId,
                          // replay-terminal 批（2026-10-28，案一「A 根治」）：done =
                          // 轮终态事实本身——terminal=true 与 durationMs 同批落盘，
                          // 回放折叠不再靠渲染期徽章启发式反推（裸面 1/2/5 根治）。
                          List(
                            UiMessage
                              .Ai(
                                text,
                                durationMs,
                                model,
                                thinkingOpt,
                                System.currentTimeMillis(),
                                terminal = Some(true),
                                isRoot = hc.get[Boolean]("isRoot").toOption
                              )
                          )
                        )
                      else if durationMs.isDefined then
                        // No text to flush (already flushed at roundComplete/toolStart),
                        // but we have a duration — backfill onto the round's last carrier.
                        // replay-terminal 批：回填批盖 terminal=true（markTerminal 显式传位）。
                        // 卫生批（2026-10-28，残余①根治）：改走**段感知**的
                        // markRoundTerminal——段内有 ai 行照旧回填；段内零 ai 行的退化
                        // 全工具轮把 terminal 盖到段内最后一行 Tool 行（等价终态面），
                        // 不再把新时值越段盖到上一轮的行上。
                        sharedResources.sessionStore.markRoundTerminal(
                          sessionId,
                          durationMs,
                          model,
                          System.currentTimeMillis()
                        )
                      else IO.unit
                      end if
                    val askTerminalEffect =
                      if nebflow.core.ask.AskSessions.isAskSession(sessionId) then
                        val now = System.currentTimeMillis()
                        val preview = text.trim.take(160)
                        nebflow.core.ask.AskGatewayServices.instance.traverse_(
                          _.registry.recordTerminal(
                            sessionId,
                            nebflow.core.ask.AskTerminalStatus.Completed,
                            endedAt = now,
                            resultPreview = preview
                          )
                        ) *>
                          underlying(
                            WsAskHandlers.askStatusJson(
                              sessionId,
                              status = "completed",
                              endedAt = now,
                              resultPreview = preview
                            )
                          ).handleError(_ => ())
                      else IO.unit
                    recordEffect *> askTerminalEffect
                  }
              }
          }

      case "interrupted" =>
        if nebflow.core.ask.AskSessions.isAskSession(sessionId) then
          val now = System.currentTimeMillis()
          nebflow.core.ask.AskGatewayServices.instance.traverse_(
            _.registry.recordTerminal(
              sessionId,
              nebflow.core.ask.AskTerminalStatus.Cancelled,
              endedAt = now
            )
          ) *>
            underlying(
              WsAskHandlers.askStatusJson(
                sessionId,
                status = "cancelled",
                endedAt = now
              )
            ).handleError(_ => ())
        else IO.unit

      case "error" =>
        if nebflow.core.ask.AskSessions.isAskSession(sessionId) then
          val now = System.currentTimeMillis()
          val reason = hc.downField("message").as[String].getOrElse("")
          nebflow.core.ask.AskGatewayServices.instance.traverse_(
            _.registry.recordTerminal(
              sessionId,
              nebflow.core.ask.AskTerminalStatus.Failed,
              reason = reason,
              endedAt = now
            )
          ) *>
            underlying(
              WsAskHandlers.askStatusJson(
                sessionId,
                status = "failed",
                reason = reason,
                endedAt = now
              )
            ).handleError(_ => ())
        else IO.unit

      case "toolEnd" =>
        val label = hc.downField("label").as[String].getOrElse("")
        val summary = hc.downField("summary").as[String].getOrElse("")
        val content = hc.downField("content").as[String].getOrElse("")
        val isError = hc.downField("isError").as[Boolean].getOrElse(false)
        val input = hc.downField("input").as[io.circe.Json].getOrElse(io.circe.Json.Null).noSpaces
        sharedResources.sessionStore.appendUiMessages(
          sessionId,
          List(UiMessage.Tool(label, summary, content, isError, input))
        )

      case "agentEnd" =>
        val agentId = hc.downField("agentId").as[String].getOrElse("")
        // Sub-agent text is streamed as agentTextDelta — we need to capture it.
        // For now, agentEnd without accumulated text is a no-op.
        // Agent text is typically short and embedded in the main AI bubble on the frontend.
        // We'll record a minimal agent entry for history if needed.
        IO.unit

      // ── Flow agent session persistence：已整体移交 ProcessRecorder ─────────
      // process-recorder 批（2026-11-01，设计稿
      // docs/design/20261101_192000_process-recorder-design）：agent* 四分支
      // （agentTextDelta / agentThinking / agentToolEnd / agentDone）的落盘语义
      // 逐字迁入 `ProcessRecorder`（挂 wsHub.registerListener 的进程级录制），
      // 本 wrapper **不再**持有 agent* 分支——单写者移交，禁共存（共存 = 同一帧
      // 落两次 ⇒ 面板双气泡）。agent* 帧经本包装的 underlying 广播进 hub 后由
      // recorder 接住，行为严格超集（有录制腿零损失，无录制腿④⑤⑥开始有录制）。
      // 🔴 P1 防复活钉：本 match 内禁再现 `case "agentTextDelta"` 等四个 agent*
      // 分支（回潮 = 双写复活；ProcessRecorderSpec 钉红）。

      case "askUser" =>
        // 案 B（双开缺陷批 2026-09-21，chain-askuserdup）：随行落盘 requestId ⇒ 历史
        // 恢复出的卡可 id 寻址（重放腿按 id 替换、askUserClosed 关卡可达）。旧行缺席
        // ⇒ None ⇒ 前端回落形态兜底去重腿（`chat.js sameAskCards` ②）。
        // 附件（askUser 历史恢复批 2026-10-02，chain-askuser-histattach）：帧
        // `attachments` 随行落盘 ⇒ 历史恢复腿读回后在卡上还原附件行（与 live 腿
        // `renderAskUser` 同构、单点位于 `.option-box`）。帧 → 落盘行的取键形态
        // = 伴生对象纯函数 `askUserRowFromFrame`（缺席 / 形态不合 / 空白 / 空列表
        // 一律回落 None ⇒ 旧载荷逐字节不变）。
        sharedResources.sessionStore.appendUiMessages(
          sessionId,
          List(WebSocketRoutes.askUserRowFromFrame(json))
        )

      case "askPermission" =>
        val toolName = hc.downField("toolName").as[String].getOrElse("")
        val summary = hc.downField("summary").as[String].getOrElse("")
        val permInput = hc.downField("input").as[io.circe.Json].getOrElse(io.circe.Json.Null).noSpaces
        // 三要素载荷（报障批 2026-11-19）：随卡落盘 ⇒ 重开/刷新后卡上的
        // 「命令正文 + 为什么危险 + 作用域」仍在（缺席 ⇒ None ⇒ 旧行形态不变）。
        val permDetail = hc.downField("permDetail").as[Option[io.circe.Json]].toOption.flatten
        // permcard 批（2026-12-01，#3619）：审批请求 id 随行落盘 ⇒ 历史恢复出的权限卡
        // 可 id 寻址（重放腿按 id 替换、超时对账/点击闸按 rid 判活）——askUser 行案 B
        // 同款形态。缺席/空白 ⇒ None ⇒ 旧行形态不变。
        val permRequestId = hc.downField("requestId").as[String].toOption.map(_.trim).filter(_.nonEmpty)
        if toolName.nonEmpty then
          sharedResources.sessionStore.appendUiMessages(
            sessionId,
            List(
              UiMessage.AskPermission(toolName, summary, permInput, permDetail = permDetail, requestId = permRequestId)
            )
          )
        else IO.unit

      case "user" =>
        // bluebubble 批（2026-09-12）：注入行（injected:true）的落盘**已上收到唯一
        // 发射点** `AgentActor#emitInjectedUserEvent` —— 本层不再按帧嗅探重复落盘
        // （同一行会被写两次）。理由：本层只在 wsSend 恰为**录制 send** 时生效，
        // 而启动挂载的项目 engine.wsSendFn = 裸 wsHub.broadcast（GatewayMain.startupMount）
        // ⇒ 分发器/节点会话的注入气泡永不落盘（作者 2026-09-12 19:42「任务分发器看不到
        // 蓝气泡」的根因之一）。普通用户消息本就不经此处（WS message handler 单独落盘）。
        IO.unit

      case "system" =>
        val content = hc.downField("content").as[String].getOrElse("")
        if content.nonEmpty then
          sharedResources.sessionStore.appendUiMessages(sessionId, List(UiMessage.System(content)))
        else IO.unit

      case "compactStart" =>
        val mode = hc.downField("mode").as[String].getOrElse("full")
        sharedResources.sessionStore.appendUiMessages(
          sessionId,
          List(UiMessage.System(s"Compacting context ($mode)...", Some("chat.compacting")))
        )

      case "compactComplete" =>
        // 刀二（2026-10-28 无感压缩批）：emergency 标记随帧落盘（缺席即不落键，
        // answerOf/quote 兼容先例）——前端重放腿据 params.emergency 保留 0.95 硬
        // 守卫安全阀卡的渲染；常规压缩完成记录照常留账（数据面零削减）。
        // 帧取键形态 = 伴生对象纯函数 compactCompleteRowFromFrame（askUserRowFromFrame
        // 同款先例：缺席/形态不合 ⇒ 回落缺省 ⇒ 旧载荷逐字节不变）。
        sharedResources.sessionStore.appendUiMessages(
          sessionId,
          List(WebSocketRoutes.compactCompleteRowFromFrame(json))
        )

      case "compactFailed" =>
        val attempt = hc.downField("attempt").as[Int].getOrElse(0)
        val maxAttempts = hc.downField("maxAttempts").as[Int].getOrElse(0)
        sharedResources.sessionStore.appendUiMessages(
          sessionId,
          List(
            UiMessage.System(
              s"Context compaction failed (attempt $attempt/$maxAttempts)",
              Some("chat.compactFailed"),
              Some(io.circe.Json.obj("attempt" -> attempt.asJson, "maxAttempts" -> maxAttempts.asJson))
            )
          )
        )

      case _ => IO.unit

    record.handleErrorWith(e =>
      logger.warn(s"Failed to record UI message for session $sessionId: ${e.getMessage}")
    ) *> underlying(json).handleErrorWith(e =>
      logger.warn(s"Failed to broadcast message for session $sessionId: ${e.getMessage}")
    )

  // ============================================================
  // /ask — isolated LLM Q&A (does not affect agent context)
  // ============================================================

  private def executeAsk(
    sessionId: String,
    question: String,
    wsSend: io.circe.Json => IO[Unit]
  ): IO[Unit] =
    // Route /ask to the agent actor — it handles inline via pipeLlmCall with askMode
    ensureAgent(sessionId)(ref => ref ! AgentCommand.AskQuestion(question, sessionId))

  private def executeSkill(
    skillName: String,
    input: String,
    sessionId: String,
    wsSend: io.circe.Json => IO[Unit]
  ): IO[Unit] =
    // Flow-name routing removed 2026-09-06 (tool-face batch): flows are no
    // longer triggerable from skill activation (FlowTrigger retired). Names
    // resolve through the skill catalog only.
    SkillService.listSkills().flatMap { skills =>
      skills.find(_.name == skillName) match
        case Some(skillInfo) =>
          SkillService.loadSkill(skillInfo.filePath).flatMap {
            case Some(content) =>
              ensureAgent(sessionId) { ref =>
                ref ! AgentCommand.SkillActivate(
                  skillName,
                  input,
                  sessionId,
                  content.content,
                  content.baseDir
                )
              }
            case None =>
              wsSend(
                io.circe.Json.obj(
                  "type" -> "skillError".asJson,
                  "sessionId" -> sessionId.asJson,
                  "message" -> s"Skill '$skillName' content not found".asJson
                )
              )
          }
        case None =>
          wsSend(
            io.circe.Json.obj(
              "type" -> "skillError".asJson,
              "sessionId" -> sessionId.asJson,
              "message" -> s"Skill '$skillName' not found".asJson
            )
          )
    }

  // ============================================================
  // Callback helpers
  // ============================================================

  /**
   * POST /api/callbacks/inject
   *
   * Body: { "agent": "Nebula", "session?": "abc123", "message": "text" }
   *
   * - agent is required
   * - session is optional; if missing, create a new session for the agent
   * - message is required
   */
  private def handleInject(req: org.http4s.Request[IO]): IO[org.http4s.Response[IO]] =
    req.bodyText.compile.string
      .flatMap { text =>
        // 未走信封助手:REST 注入体的 Option 匹配(parse 失败显式回 BadRequest),非 Null 回退同形,保持原样(2026-09-24)
        parse(text).toOption match
          case None => BadRequest("Invalid JSON body")
          case Some(json) =>
            val cursor = json.hcursor
            val agentName = cursor.downField("agent").as[String].getOrElse("")
            val sessionIdOpt = cursor.downField("session").as[Option[String]].getOrElse(None)
            val message = cursor.downField("message").as[String].getOrElse("")
            val source = cursor.downField("source").as[String].getOrElse("callback")
            val metadata = cursor.downField("metadata").as[JsonObject].getOrElse(JsonObject.empty)
            val correlationId = cursor.downField("correlationId").as[Option[String]].getOrElse(None)

            if agentName.isEmpty then BadRequest(Json.obj("error" -> "Missing 'agent' field".asJson))
            else if message.isEmpty then BadRequest(Json.obj("error" -> "Missing 'message' field".asJson))
            else
              resolveSession(agentName, sessionIdOpt).flatMap { sessionId =>
                val event = AgentCommand.ExternalEvent(source, "inject", message, metadata, correlationId)
                handleBridgeAgentCommand(sessionId, event) *>
                  Ok(
                    Json.obj(
                      "status" -> "ok".asJson,
                      "sessionId" -> sessionId.asJson,
                      "agent" -> agentName.asJson
                    )
                  )
              }
      }
      .handleErrorWith {
        case e: RuntimeException => NotFound(Json.obj("error" -> e.getMessage.asJson))
        case e => InternalServerError(Json.obj("error" -> e.getMessage.asJson))
      }

  /**
   * 落盘判据（tool-card-leak-on-reload 批 2026-11-02）：**此刻**该会话是否有一个
   * 引擎回合在跑。与 `sessionBusyStates`（getSessionBusy 的权威忙判据）同源
   * （`AgentStatus.Processing`），差别只在取数时刻是**落盘这一瞬**：
   *
   *   true  ⇒ 这条 user 行是回合内插话 → `UiMessage.User.midTurn=Some(true)`，
   *           回放折叠的段边界判据（turnGroup.isNonInjectedUserRow）据此**不**把
   *           它当轮起点，同一个引擎回合仍是一段（一枚 turn-header 收全部工具卡）；
   *   false ⇒ 普通开轮用户行（缺席即不落键，字节形态与本批前逐字相同）。
   *
   * 判据失效的忠实降级：注册表里没有该会话（未激活的冷会话）⇒ None ⇒ 按老口径
   * 落成开轮行；旧存量 `.ui.json` 行同样没有本键，由前端时间戳蕴含推断回落。
   */
  private def midTurnAtPersist(sessionId: String): IO[Option[Boolean]] =
    if sessionId.isEmpty then IO.pure(None)
    else
      sharedResources.agentRegistry.get
        .map(reg => Option.when(reg.get(sessionId).exists(_.status == AgentStatus.Processing))(true))
        .handleErrorWith(_ => IO.pure(None))

  /** Resolve a session: use provided ID, or create a new one for the agent. */
  private def resolveSession(agentName: String, sessionIdOpt: Option[String]): IO[String] =
    sessionIdOpt match
      case Some(sid) =>
        sessionStore.getSessionMeta(sid).flatMap {
          case Some(_) => IO.pure(sid)
          case None => IO.raiseError(new RuntimeException(s"Session not found: $sid"))
        }
      case None =>
        sessionService
          .createSession(
            name = s"$agentName-callback",
            agentName = Some(agentName)
          )
          .map(_.id)

end WebSocketRoutes

object WebSocketRoutes:

  /**
   * getSessionBusy 的纯映射：仅 Processing 是 composer「回复中/工具执行中」。
   * Idle（含后台任务等待）/ WaitingForUser / 未知会话均为 false；未知项显式保留
   * 在返回 Map 中，前端才能用权威 false 清掉断连前的幻影 busy，而非继续猜测。
   */
  def sessionBusyStates(
    registry: Map[String, AgentRecord],
    sessionIds: List[String]
  ): Map[String, Boolean] =
    sessionIds.distinct.map { sid =>
      sid -> registry.get(sid).exists(_.status == AgentStatus.Processing)
    }.toMap

  def sessionFrozenStates(
    registry: Map[String, AgentRecord],
    sessionIds: List[String]
  ): Map[String, Boolean] =
    sessionIds.distinct.map { sid =>
      sid -> registry.get(sid).exists(_.status == AgentStatus.Frozen)
    }.toMap

  def sessionErrorStates(
    registry: Map[String, AgentRecord],
    sessionIds: List[String]
  ): Map[String, Boolean] =
    sessionIds.distinct.map { sid =>
      sid -> registry.get(sid).exists { r =>
        r.status match
          case AgentStatus.Error(_) => true
          case _ => false
      }
    }.toMap

  /**
   * Which AgentRegistry entries getActiveAgents should report as running.
   *
   * **本函数交付的是「在册行」，不是「在跑行」**（方案 A 批 2026-11-18 更正旧注释）：
   * 它按 kind 全量导出注册表条目，**没有第二个判据**——行集一字不动（刷新复原、复原
   * 入口、唤醒徽标都靠它）。「在册即飞」只对短命子代理成立；delegate 后来长出长命停靠态
   * （待命 / 错误冻结 / 重启中断），行内 `status` 又只是 turn 相位 ⇒ 活性位必须另给：
   * 每行随帧出 [[panelRowActivity]] 的 `active` / `activeState`，呈现面照读、不许自造第二权威。
   *
   * Team agents are LONG-LIVED: activateAgent registers them on the first
   * Mail and they stay in the registry while idle, waiting for the next
   * Mail. "In the registry" says nothing about running.
   *
   * 团队功能删除批（team-feature-deletion-20261104）阶段 3：原有第二条腿「Team
   * 记录按 busyMap 过滤」随 busy 标记面整体退役（busyMap 的唯一读者就是它，而
   * Team 记录的唯一生产者是以团队会话登记表为底座的冷激活腿 ⇒ 两侧
   * 同时失去数据源）。呈现面因此零变化：本仓再也产生不出 Team 记录。
   *
   * Standalone (zero class deps) so it is directly unit-testable
   * (ActiveAgentsFilterSpec).
   */
  def filterActiveAgents(registry: Map[String, AgentRecord]): IO[List[AgentRecord]] =
    // B5：SubTask kind 已删（子代理会话在 B3 换标为 Delegate）；Team 亦然。
    val taskKinds = Set(AgentKind.Delegate, AgentKind.Flow)
    IO.pure(registry.values.toList.filter(r => taskKinds.contains(r.kind)))

  /**
   * 面板行活性档（方案 A 批 2026-11-18 · 作者令「行集一字不动，只加一个权威活性位」）：
   * 后台智能体面板**每一行**「此刻是否真在跑」的落点分类。`active` 是本仓唯一的活性布尔位，
   * `wire` 是同一判据的分类线值（取证 / 前端读词用）。
   */
  enum PanelActivity(val wire: String, val active: Boolean):
    case Running extends PanelActivity("running", true)
    case Standby extends PanelActivity("standby", false)
    case Frozen extends PanelActivity("frozen", false)
    case PendingRecovery extends PanelActivity("pending-recovery", false)
    case Idle extends PanelActivity("idle", false)

  /**
   * 面板行「权威活性位」的**唯一判据**（根因见
   * `<数据根>/projects/stand/.stand/docs/agent-panel-active-source__20261118_163504.md`）。
   *
   * 为什么必须由引擎给：[[filterActiveAgents]] 按 kind 全量导出内存注册表条目——它是
   * **行集导入器**，不是活性判据；行内既有的 `status` 是 **turn 相位**
   * （Idle/Processing/Waiting/Frozen…），也不是「是否在跑」。两条进料（注册表快照 ∪
   * 落盘任务行）都不带活性位，前端只能对未知值走保守侧（一律折成 active）——长命停靠态
   * （待命 / 错误冻结 / 重启中断）于是被画成「进行中」并挂上运行时钟。
   *
   * 判据（与 [[sessionBusyStates]] 同一条单点，再叠「停靠 / 冻结 / 重启中断」分类）：
   *   - 停靠事实（待命槽 / 冻结槽 / 重启中断行）优先 ⇒ 对应非活跃档——注册表相位与落盘槽
   *     打架时取保守侧（「不在跑」比「在跑」代价小：错了只是少挂一枚时钟，反过来是幽灵行）；
   *   - 否则 `status == Processing` ⇒ [[PanelActivity.Running]]（active = true）；
   *   - 其余（Idle / Waiting / WaitingForUser / Error…）⇒ [[PanelActivity.Idle]]（非活跃）。
   *
   * 只读投影：纯函数、零 IO、零类依赖，不改行集、不改注册表生命周期、不动唤醒/恢复入口。
   */
  def panelRowActivity(
    status: AgentStatus,
    standbySince: Option[Long] = None,
    frozen: Boolean = false,
    pendingRecovery: Boolean = false
  ): PanelActivity =
    if pendingRecovery then PanelActivity.PendingRecovery
    else if frozen then PanelActivity.Frozen
    else if standbySince.exists(_ > 0) then PanelActivity.Standby
    else if status == AgentStatus.Processing then PanelActivity.Running
    else PanelActivity.Idle

  /**
   * 显示名契约批（2026-10-22 · 子智能体面板行显示名修复）：activeAgents 快照面
   * 的 delegate/SubTask 行名解析链——**DelegateRegistry.Record.title（主源，spawn
   * 落盘、跨重启存活）→ SubAgentTask.description（任务记录回填源）→ None**。
   *
   * 背景（作者实测批）：面板行「先长名后收缩成 session id」的根因 = 恢复脸
   * （`activeAgentEntryJson`）对 delegate 会话既不查 meta（delegate 从不过
   * createSession，index 恒无条目）也不查 displayName（注册点不设）⇒ 直落
   * sessionId 兜底；而 live 脸 agentId == sessionId，同 key 合并「快照为准」
   * 每次都把 live 长名行覆盖成短 id。两处持久面（DelegateRegistry / SubAgentTaskStore）
   * 本就持有批次标题，此处对齐为单一解析缝。
   *
   * - `AgentKind.Delegate`：registryTitle 优先（跨重启权威），storeDescription 回填。
   * - 子代理会话（B3 换标后 kind=Delegate，DelegateRegistry 无记录）：registryTitle 为
   *   None ⇒ 走 storeDescription。
   * - 其余 kind：None（既有三档链逐字不动）。
   *
   * 纯函数、零类依赖（`handleGetActiveAgents` 薄调用；IO 包装在调用方）。
   * Standalone（zero class deps）so the chain is directly unit-testable.
   */
  def delegateDisplayTitle(
    kind: AgentKind,
    registryTitle: Option[String],
    storeDescription: Option[String]
  ): Option[String] =
    val store = storeDescription.filter(_.trim.nonEmpty)
    // B5：SubTask 分支删除（子代理会话是 Delegate；DelegateRegistry 只装真 delegate ⇒
    // registryTitle 对它为 None，`.orElse(store)` 已承担原 SubTask 分支的全部效果）。
    if kind == AgentKind.Delegate then registryTitle.filter(_.trim.nonEmpty).orElse(store)
    else None

  /**
   * 陈旧后台代理面板批（2026-11-08）：子代理**任务记录的终态词表**——面板行的
   * 「已结束」硬事实来源。
   *
   * 病灶（面板滞留 + 荒谬时长）：`filterActiveAgents` 只按 `kind` 过滤注册表
   * （Delegate/Flow/SubTask），**不看这一行背后是否早就干完了**——任务记录已
   * `completed` 而注册表行仍在册（收殓腿失败 / 重启竞态 / 长尾）时，快照照旧把它
   * 当「在飞」下发；前端行仍在 `!terminal` 分支 ⇒ 运行时长 `now - startedAt` 无上界
   * 地走表（作者实证：一行挂着 690h）。本词表把「任务记录已终态」这一**硬事实**
   * 随快照出帧，前端据此冻结为「已结束 + 真实时长」。
   *
   * 只收 SubAgentTask.status 的终态词（见 `SubAgentTaskModels`）——`running` /
   * `restarting` / `ready-to-merge` / `removed` 都不是「干完了」，一律不标。
   */
  val TerminalTaskStatuses: Set[String] = Set("completed", "failed", "cancelled")

  /**
   * 时长合理性上界（面板「拒绝荒谬时长」的唯一尺子）：7 天（604800000 ms）。超过即
   * 视为不可信读数（时钟漂移 / 时间戳错配 / 陈旧行）——面板一律**不渲染时长**，而不是
   * 显示一个荒谬值（作者实证的 690h = 28.75 天正是本尺子要拦下的形态）。
   * 前端同一把尺子：`bgAgents.js` 的 `BG_DURATION_MAX_MS`（同值同理由）。
   */
  val MaxPlausibleDurationMs: Long = 7L * 24L * 60L * 60L * 1000L

  /**
   * 面板行的「真实时长」单一推导缝（纯函数，可直接单测）：
   * 需要逐字满足 THEN 条件才出值——起点已知（>0）、终点已知、终点不早于起点、
   * 且时长不超过 [[MaxPlausibleDurationMs]]；任一不满足 ⇒ None（前端零渲染，
   * 绝不显示负数 / null / 荒谬时长）。
   */
  def endedDurationMs(startedAt: Long, endedAt: Option[Long]): Option[Long] =
    endedAt.flatMap { end =>
      if startedAt <= 0L || end < startedAt then None
      else
        val dur = end - startedAt
        if dur > MaxPlausibleDurationMs then None else Some(dur)
    }

  /**
   * BU 按需围观入口批 · 支4（2026-12-02）：AskHost 接管请求 Pop 卡的状态词单点
   * （纯函数，直接单测）。账本 [[nebflow.core.tools.AskHostLedger.RequestState]]
   * 读数 → 卡面状态词：missing（无此请求）/ pending（等待中）/ timedOut（等待窗
   * 耗尽——卡面翻超时文案）/ answered / unavailable / delivered（其余终态）。
   * 卡面按设计稿 §五只区分「等待中/已超时」两态：只有 timedOut 翻面，其余词前端
   * 保持等待中（不发明第三态词）。
   */
  def askhostCardState(state: Option[nebflow.core.tools.AskHostLedger.RequestState]): String =
    state match
      case None => "missing"
      case Some(s) =>
        s.terminal match
          case None => "pending"
          case Some(t) =>
            t match
              case nebflow.core.tools.AskHostLedger.Terminal.TimedOut(_, _) => "timedOut"
              case nebflow.core.tools.AskHostLedger.Terminal.Unavailable(_) => "unavailable"
              case nebflow.core.tools.AskHostLedger.Terminal.Answered(_) => "answered"
              case nebflow.core.tools.AskHostLedger.Terminal.Delivered(_) => "delivered"

  /**
   * BU 按需围观入口批 · 支1（2026-12-02）：快照行 `browserWatch` 三态块——引擎单点
   * 投影、面板零推导（地址 chip 同款惯例，设计稿 §二）。`available` = 本行挂载了
   * browser-use 插件（delegate 盘面 `plugins` 挂载记录；其余 kind 无逐行挂载记录
   * ⇒ false——引擎不诚实投影的字段前端就不渲染钮）；`session` = 本行名下有在线
   * 浏览器会话（归属登记 ∩ 在线探测）；`takingOver` = 名下会话在场接管租约。
   * standalone 纯值，[[ActiveAgentsEntrySpec]] 可直接断言。
   *
   * 支3（2026-12-02）：`pendingRequest` = 名下浏览器会话的**在途**接管请求关联号
   * （最旧优先；`AskHostLedger.pendingTakeoverId` 单点读数）——围观签「接入接管」
   * 桥的在场判据（设计稿 §三：桥仅在途请求在场时渲染）。缺省 None = 旧调用方
   * 逐字节兼容（JSON null = 前端 falsy 契约，桥不渲染）。
   */
  final case class WindowSummary(
    session: String,
    tabId: String,
    title: String,
    url: String,
    takingOver: Boolean,
    pendingRequest: Option[String] = scala.None
  ):

    def json: Json = Json.obj(
      "session" -> session.asJson,
      "tabId" -> tabId.asJson,
      "title" -> title.asJson,
      "url" -> url.asJson,
      "takingOver" -> takingOver.asJson,
      "pendingRequest" -> pendingRequest.asJson
    )

  final case class BrowserWatchRow(
    available: Boolean,
    session: Boolean,
    takingOver: Boolean,
    pendingRequest: Option[String] = scala.None,
    windows: List[WindowSummary] = Nil
  ):

    def json: Json = Json.obj(
      "available" -> available.asJson,
      "session" -> session.asJson,
      "takingOver" -> takingOver.asJson,
      "pendingRequest" -> pendingRequest.asJson,
      "windows" -> windows.map(_.json).asJson
    )

  object BrowserWatchRow:
    /** 未投影缺省（旧调用方逐字节兼容）：三 false = 前端 falsy，不渲染围观钮。 */
    val None: BrowserWatchRow = BrowserWatchRow(false, false, false)

    /**
     * 投影聚合单点（纯函数，可直接单测）：挂载读数 + 名下浏览器会话的
     * (在线, 接管中) 读数列表 → 行三态。三态判据相互独立、不互推。
     * `pendingRequest` 由调用方按名下会话预算（缺省 None = 旧调用方逐字节兼容）。
     */
    def of(
      mounted: Boolean,
      sessions: List[(Boolean, Boolean)],
      pendingRequest: Option[String] = scala.None,
      windows: List[WindowSummary] = Nil
    ): BrowserWatchRow =
      BrowserWatchRow(
        available = mounted,
        session = sessions.exists(_._1),
        takingOver = sessions.exists { case (live, taking) => live && taking },
        pendingRequest = pendingRequest,
        windows = windows
      )

  /**
   * One entry of the getActiveAgents ("activeAgents") restore reply.
   *
   * Contract: agentId == sessionId. The frontend keys its bg-agent map by
   * the agentId of BOTH this restore reply and live agentStart events —
   * a mismatch files two running rows for one session (the Teams panel
   * double-entry ghost). Live events carry ctx.self.path.name, so every
   * subagent spawn path must name its actor by the session id (Mail /
   * Delegate / SubTask / DAG alike). `task` mirrors the live agentStart's
   * taskDescription (= the session display name, e.g. "team/agent" for
   * mounted team sessions) so restored rows render with the same team
   * attribution as live ones.
   *
   * `delegateTitle`（显示名契约批 2026-10-22）：delegate/SubTask 恢复行的
   * 批次标题（由调用方经 [[delegateDisplayTitle]] 解析）；注入 agentName 链的
   * sessionId 兜底**之前**——delegate 会话的 meta/displayName 恒缺席，无此档则
   * 面板恢复行退化成 sessionId（作者「收缩」症状）。缺省 None = 行为与旧版逐字节
   * 一致（向后兼容；node/team 域不受影响——其 meta/displayName 优先于本档）。
   *
   * Standalone (zero class deps) so the contract is directly unit-testable
   * (ActiveAgentsEntrySpec).
   */
  def activeAgentEntryJson(
    rec: AgentRecord,
    meta: Option[SessionMeta],
    retryCount: Option[Int] = None,
    taskTitle: Option[String] = None, // taskbadge batch (main-side): title resolved by the caller via the ledger
    delegateTitle: Option[String] = None, // 显示名契约批 2026-10-22: delegate/SubTask 行批次标题（delegateDisplayTitle 解析）
    delegateName: Option[String] = None, // 面板命名批 2026-10-31: 批次短名（DelegateRegistry.Record.name，≤12 字）——行首扫读名
    bgWaiting: List[(String, String, Long, String, String)] =
      Nil, // #752: (jobId, description, startedAtMs, health, ownerName) — the session's own waiting-type bg tasks; ownerName = 开启会话的 delegate 批次短名（归属批 2026-10-31，空 = 非 delegate/无名）
    standbySince: Option[Long] =
      None, // 案A 待命批 2026-10-31（状态矩阵批收编）: delegate 待命停靠时刻（DelegateRegistry.standbySince）——快照行「待命」徽标数据源；None = 非待命（缺省，旧调用方逐字节兼容）
    frozenSince: Option[Long] =
      None, // 错误冻结批 2026-11-01: 冻结时刻（DelegateRegistry.frozenSince）——快照行「已冻结」徽标数据源（与 standby 的「待命」显式区分）；None = 非冻结
    frozenReason: Option[String] = None, // 错误冻结批 2026-11-01: 冻结原因线值（`delegate-frozen:<reason>`）——徽标 tooltip / 详情卡原因行
    wakeAddress: Option[String] = None, // 错误冻结批 2026-11-01: 唤醒地址（`delegate:<id>`）——详情卡「唤醒」按钮的动作载荷
    // name/address 批（2026-11-05）：本行的 Mail 续传地址——MailAddress 单点推导
    // （delegate:<id> / kernel:<id> / node:<节点名>），与 AgentControl list/status 同源。
    // 面板行的地址 chip 只**读**它（前端零推导：地址是「可原样粘进 Mail」的令牌，
    // 两个推导点就是两种形态的温床）。None = 本 kind 无 Mail 面 ⇒ 空串（falsy 契约）。
    mailAddress: Option[String] = None,
    freezeTruth: Option[nebflow.actor.FreezeTruth] =
      None, // 冻结状态两套真相批 2026-11-05: 调用方预算的单一真相（缺省 = 本函数按 rec + 落盘槽自算，逐字节兼容旧调用方）
    // 陈旧后台代理面板批（2026-11-08）：**底层任务记录的终态硬事实**。任务记录
    // （SubAgentTaskStore）已终态而注册表行仍在册 = 这一行其实早就干完了；面板据此
    // 「显式结束 + 真实时长」而不是让运行时长无上界地走表（作者实证 690h 滞留行）。
    // 缺省 None = 无任务记录（node-/dispatcher- 等 Flow 行从不落任务记录）/ 旧调用方
    // ⇒ ended=false，行为与旧版逐字节一致（向后兼容）。
    //
    // 同一字段亦为面板行活性位批（2026-11-18 · 方案 A）的载体：重启中断标记
    // （`pending-recovery`）据此把「执行已停、等人工恢复」的行判成非活跃（见下方
    // [[panelRowActivity]] 调用）。两批对 `taskStatus` 的读法互不冲突（读法 = 词表
    // 判终态 / 等值判 `pending-recovery`），故单字段双用途保留。
    taskStatus: Option[String] = None,
    taskEndedAt: Option[Long] = None,
    // BU 按需围观入口批 · 支1（2026-12-02）：快照行 `browserWatch` 三态块——调用方
    // （handleGetActiveAgents）逐行预算后传入（挂载记录 + 归属登记 ∩ 在线 + 接管租约）。
    // 缺省 [[BrowserWatchRow.None]] = 未投影（旧调用方逐字节兼容，前端不渲染钮）。
    browserWatch: BrowserWatchRow = BrowserWatchRow.None,
    ownerBotId: Option[String] = None,
    ownerBotName: Option[String] = None
  ): Json =
    // 冻结态诚实呈现批（2026-11-05）：快照行的**呈现分类**随快照出帧——与线包
    // （AgentStreamEvent.Frozen）/ 工具面（AgentControl status）同判定单点
    // FreezeDisplay。刷新后控制台仍能分辨「自动重试中（无按钮）」与「需人工（给
    // 恢复按钮）」，不必从 status 字符串猜（猜错的样子就是本轮报障：一行写着
    // Frozen、没有按钮、作者不知道自己什么时候冻的）。
    //
    // 冻结状态两套真相批（2026-11-05 10:42 报障「显示需要我唤醒，我点了唤醒又弹
    // frozenReason=none」）：快照行原先**同屏读两个写点**——`frozenSince/frozenReason`
    // 来自 delegate 落盘槽，`frozenKind/needsHuman/freezeReasonWire` 来自统一注册表
    // 记录，两者可以一个说冻结、一个说已清。本批统一走 [[nebflow.actor.FreezeTruth]]
    // （并集派生 + 一份分类），`frozen` 块是权威面，旧扁平字段全部由同一份读数派生
    // （保留键名只为旧前端兼容，值不再能自相矛盾）。
    val truth: nebflow.actor.FreezeTruth =
      freezeTruth.getOrElse(
        nebflow.actor.FreezeTruth.of(Some(rec), frozenReason, frozenSince, System.currentTimeMillis())
      )
    val freezeOf =
      if truth.frozen then
        Some(nebflow.actor.FreezeDisplay.ofWire(truth.reasonWire, truth.since, System.currentTimeMillis()))
      else None
    // 面板行活性位批（2026-11-18 · 方案 A · 作者令「行集一字不动，只加一个权威活性位」）：
    // 本行的「此刻是否真在跑」由 [[panelRowActivity]] 单点给（与 sessionBusyStates 同一条
    // 轴：`status == Processing`），再叠停靠/冻结/重启中断分类——三者任一在场即非活跃。
    // 行集、既有字段、待命/冻结徽标与恢复/唤醒入口一律不动：本轮**只加位**。
    val activity: PanelActivity = panelRowActivity(
      rec.status,
      standbySince = standbySince,
      frozen = truth.frozen,
      pendingRecovery = taskStatus.contains(SubAgentStartupRecovery.PendingRecoveryStatus)
    )
    // 陈旧后台代理面板批（2026-11-08）：终态硬事实（任务记录终态 ⇒ 行其实已结束），单点判定。
    // 与上面的活性位**正交共存**：activity 答「此刻是否真在跑」，isEnded 答「底层任务记录
    // 是否已终态」（冻结/停靠的未终态行两个读数都为真，互不覆盖）。
    val isEnded: Boolean =
      taskStatus.map(s => TerminalTaskStatuses.contains(s.trim.toLowerCase)).getOrElse(false)
    Json.obj(
      "sessionId" -> rec.sessionId.asJson,
      "agentId" -> rec.sessionId.asJson,
      // agentName 四档链（显示名契约批 2026-10-22 扩为四档）：indexed meta（team/主会话既有
      // 归属）→ AgentRecord.displayName（Project 域注册点写入的 Flow Map 节点名 /
      // "dispatcher/<project>"——node-/dispatcher- 会话从不过 SessionStore.createSession，
      // index 恒无条目，缺此档刷新后 subagent 面板行回退 sessionId「node-xx 默认名」）
      // → delegateTitle（delegate/SubTask 恢复行的批次标题——DelegateRegistry.Record.title
      // 主源 / SubAgentTask.description 回填；修前此处直落 sessionId，面板行「收缩」根因）
      // → sessionId 兜底（既有行为）。
      "agentName" -> meta
        .flatMap(_.agentName)
        .orElse(rec.displayName)
        .orElse(delegateTitle)
        .getOrElse(rec.sessionId)
        .asJson,
      "rootSessionId" -> rec.rootSessionId.asJson,
      // 面板树批（2026-10-29 · 后台智能体面板三修①）：父会话归属随快照出帧——
      // 前端按 parentSessionId 建派生树（delegate 组头 + 缩进子行）；父已终态/
      // 不可见时前端降级为「孤儿提升顶层 + 来源标注」。AgentRecord.parentSessionId
      // 在 Delegate/SubTask/BlockingSubagent/FlowDag(dag-)/dispatcher-/node-（本批
      // 面板代际层级批 2026-11-06 补齐：分发器 = 挂载 root、节点/loop worker/verify
      // = 在册分发器，兜底 rootSessionId——写点 ProjectActor.spawnDispatcher /
      // NodeStarter.startNode / NodeLoopRunner.spawnLoopSession）注册点均有值；
      // 缺省 "" = 无归属（前端 falsy，零徽标零认领——与 project/taskId 同契约）。
      "parentSessionId" -> rec.parentSessionId.asJson,
      // 面板命名批（2026-10-31 · 作者令②）：批次短名随快照出帧（live 面由
      // routeWsSend 在 agentStart 同键注入）——前端行首扫读名数据源；空串 = 无名
      // 旧数据（前端回落既有截断式标题显示，falsy 契约同 project/taskId）。
      "delegateName" -> delegateName.getOrElse("").asJson,
      // name/address 批（2026-11-05）：Mail 续传地址随快照出帧（与 AgentControl
      // list/status 同一推导点 MailAddress）——后台代理面板行渲染地址 chip。
      // 空串 = 本 kind 无 Mail 面（falsy 契约同 project/taskId）。
      "mailAddress" -> mailAddress.getOrElse("").asJson,
      "kind" -> rec.kind.toString.asJson,
      "task" -> meta.map(_.name).getOrElse("").asJson,
      // 2026-08-22 缺口 2：快照自带可刷新恢复三字段（向后兼容——旧字段不动，
      // 旧前端无感）。status=AgentStatus toString（Idle/Processing/.../Error）；
      // startedAt epoch ms（0=unknown）；retryCount 来自 taskStore（缺省 0——
      // Ephemeral 不落 taskStore）。不加 agentStatus 变更广播（改动面大，裁定
      // 不做——快照轮询由前端按需刷新）。
      "status" -> rec.status.toString.asJson,
      // 面板行活性位批（2026-11-18 · 方案 A）：**权威活性位**随行出帧——`active` 是唯一的
      // 「是否在跑」布尔位（判据单点 [[panelRowActivity]]，与 sessionBusyStates 同轴），
      // `activeState` 是同一判据的分类线值（running / standby / frozen / pending-recovery /
      // idle）供取证与前端读词。与上面 `status`（turn 相位）显式分家：相位说「actor 在哪个
      // 阶段」，活性位说「它此刻是不是真在跑」——呈现面只许读这位，不许再从相位猜
      // （猜错的样子就是作者报障：29 天龄待恢复行标着「进行中」+ 690h 时钟）。
      // 缺省调用方（旧测试）不传 taskStatus ⇒ 仍得一位（非停靠行 = status==Processing），
      // 故本键**恒在**，前端「未提供」只对旧后端成立。
      "active" -> activity.active.asJson,
      "activeState" -> activity.wire.asJson,
      "startedAt" -> rec.startedAt.asJson,
      "retryCount" -> retryCount.getOrElse(0).asJson,
      // ── 陈旧后台代理面板批（2026-11-08）：终态硬事实 + 真实时长 ──────────────
      // taskStatus = 底层 SubAgentTask.status 原样（"" = 无任务记录，falsy 契约同
      // project/taskId）；ended = 该 status ∈ TerminalTaskStatuses（任务记录说「干完了」
      // ——注册表行滞留不再冒充在飞）；endedAt = 任务记录的 completedAt；
      // durationMs = 由 endedDurationMs 单点推导的真实时长（起点/终点/上界任一不合
      // ⇒ null = 「荒谬时长」被拒收，前端零渲染）。
      "taskStatus" -> taskStatus.getOrElse("").asJson,
      "ended" -> isEnded.asJson,
      "endedAt" -> (if isEnded then taskEndedAt else None).asJson,
      "durationMs" -> (if isEnded then endedDurationMs(rec.startedAt, taskEndedAt) else None).asJson,
      // 案A 待命批 2026-10-31（状态矩阵批收编）：delegate 待命停靠时刻（epoch ms；
      // null = 非待命）。快照行的「待命」徽标数据源——delegateWaiting 实时帧
      // （mode=standby）在浏览器刷新后靠本字段复原（delegateTitle 同款读面一次
      // lookup 带出）。
      "standbySince" -> standbySince.asJson,
      // 错误冻结批（2026-11-01）：冻结三字段随快照出帧——`frozenSince`（epoch ms，
      // null = 非冻结）驱动行徽标「已冻结」，`frozenReason`（线值）给徽标 tooltip /
      // 详情卡原因行，`wakeAddress` 是详情卡「唤醒」按钮的投递地址。三者缺省 None
      // ⇒ 旧调用方逐字节兼容（null = falsy，前端零徽标）。
      //
      // 冻结状态两套真相批（2026-11-05）：三字段一律由 `truth` 派生——**冻结就说冻结、
      // 清掉就说清**（旧实现里 `wakeAddress` 跟着落盘槽走、`frozenKind` 跟着内存态走，
      // 于是「面板给按钮、后端拒绝」的同屏矛盾有了土壤）。
      "frozenSince" -> (if truth.frozen then truth.since else None).asJson,
      "frozenReason" -> (if truth.frozen then Option(truth.reasonWire).filter(_.nonEmpty) else None).asJson,
      // 唤醒地址 = 可操作性本身：只有「冻结且需人」才给地址（自动恢复族给地址 =
      // 教用户去做一件引擎正在自己做的事）。
      "wakeAddress" -> (if truth.wakeable then Some(s"delegate:${rec.sessionId}") else None).asJson,
      // 冻结态诚实呈现批（2026-11-05）：呈现分类三字段 + registry 侧冻结原因线值。
      // `frozenReasonWire` 与上面的 `frozenReason`（DelegateRegistry 冻结槽，仅
      // delegate 错误冻结族）分工：本字段是 **AgentRecord** 的原因线值（schedule /
      // loop / llm-transient / delegate-frozen:* 全族），供徽标 tooltip 与「谁停的」
      // 说明。空串 = 非冻结（falsy 契约同 project/taskId）。
      "frozenKind" -> truth.kindWire.asJson,
      "needsHuman" -> truth.needsHuman.asJson,
      "autoRecoverable" -> truth.autoRecoverable.asJson,
      "freezeReasonWire" -> truth.reasonWire.asJson,
      // 冻结状态两套真相批（2026-11-05）：**权威面**——面板可操作性与唤醒闸读同一份
      // 读数（`wakeable`），并按 `asOf` 定序合并（旧的「快照缺席就保留本地值」单调
      // 合并在冻结面上会把一次唤醒永久吞掉）。
      "freeze" -> truth.json,
      // #752 空闲细分（快照恢复路径的数据源；live 行由实时帧写 currentTool，快照
      // 字段合并时不降级实时值——前端 merge 规则）。currentTool = 在飞/最后工具名
      // （最近动作摘要）、lastActivityMs = agent 侧最近活动戳（长空闲徽标判据）。
      "currentTool" -> rec.currentToolName.getOrElse("").asJson,
      "lastActivityMs" -> rec.lastActivityMs.asJson,
      // Project attribution (2026-09-06 author ruling): Flow rows carry the
      // owning project's name next to the kind chip — muted plain text,
      // visually subordinate to the chip, never competing with the node name.
      // Absent (Root/direct delegates) → no badge at all.
      "project" -> rec.project.getOrElse("").asJson,
      // taskbadge batch 2026-09-27: sub-agents panel task attribution on the
      // snapshot face; taskId = the registration-time snapshot (dispatcher slot /
      // NodeDef), taskTitle = resolved by the caller via the unified ledger.
      // Empty string = no badge rendered (falsy contract, same as `project`).
      "taskId" -> rec.taskId.getOrElse("").asJson,
      "taskTitle" -> taskTitle.getOrElse("").asJson,
      // held-receipt 投递可靠性批（2026-10-21 · fix 3 可见化快照面）：pendingEventCount
      // = 被 HOLD 的已产出回执数（actor 权威快照）、unreadReceiptCount = 催注穷尽后
      // 的未读终态数（HeldDeliveryWatchdog 独占写）。空 = 0 → 前端 falsy 不渲染
      // （同 project/taskId 徽标契约）。
      "heldReceipts" -> rec.pendingEventCount.asJson,
      "unreadReceipts" -> rec.unreadReceiptCount.asJson,
      // #752 空闲细分：「等子代理」判据的另一半——barrier 上的 spawn 计数
      // （issue #31 Fix D 幻影屏障可见化的既有快照字段，随批补进快照出帧）。
      "outstandingSubagents" -> rec.outstandingSubagents.asJson,
      // #752 空闲细分：「等后台任务」——会话自有等待型任务（BgTaskRegistry
      // waitingBySession，调用方一次全表扫描传入）。[{taskId, description,
      // startedAt, health}]；空数组 = 无（前端 falsy 判 length）。启动戳毫秒，
      // 前端算时长；health = 行内健康字段派生（BgHealth.of），面板健康色同源。
      // bgWaitingCount（修复批 2026-10-24 spec ①「状态面可见任务数断言」）：在飞
      // 任务数的显式字段——面板与取证直接读数，不必从数组长度反推（数组空 =
      // 0，两字段恒一致）。
      "bgWaitingCount" -> bgWaiting.size.asJson,
      "bgWaiting" -> bgWaiting.map { case (jobId, description, startedAtMs, health, ownerName) =>
        Json.obj(
          "taskId" -> jobId.asJson,
          "description" -> description.asJson,
          "startedAt" -> startedAtMs.asJson,
          // P0 面板投影批（设计稿 §3.4）：健康色随行——值 = 行内健康字段经
          // BgHealth.of 派生（调用方从 registry 行直取，快照与实时帧同源）；
          // 非法值在写缝已归一，此处逐字透传（前端兜底容错）。
          "health" -> health.asJson,
          // 后台任务归属批（2026-10-31）：等待任务的归属短名随行（行内
          // ownerName 直取；空 = 非 delegate/无名 ⇒ 前端回退现显示）。
          "ownerName" -> ownerName.asJson
        )
      }.asJson,
      // BU 按需围观入口批 · 支1：围观钮三态块随行出帧（引擎单点投影，前端零推导）。
      "browserWatch" -> browserWatch.json,
      // 归属 Bot 标识与名称：沿父链追溯至根归属 Bot，空串 = 未归属（前端不得盲目回退 Spider）。
      "ownerBotId" -> ownerBotId.orElse(rec.ownerBotId).getOrElse("").asJson,
      "ownerBotName" -> ownerBotName.getOrElse("").asJson
    )
  end activeAgentEntryJson

  // ============================================================
  // picker-trunc batch (main-side 2026-09-22): the browsePath frame
  // builders — pure core, owned by this object so `PickerBrowseFrameSpec`
  // can call them directly. The WS `browsePath` command wiring (the call
  // site that emits these frames) lives in WsFileOpsHandlers.handleBrowsePath,
  // which reaches them through the class-level seams (browseResultFrame /
  // browseErrorFrame / BrowseEntryCap).
  // ============================================================

  /**
   * How many entries a `browsePath` frame carries before `truncated` turns on —
   * the ONE ruler for that leg (was a literal `take(200)`).
   */
  private[gateway] val BrowseEntryCap: Int = 2000

  /**
   * picker-trunc (2026-09-22 author ruling, A+B+C in ONE batch) — the
   * `browsePath` success frame. Pure core: the spec calls it directly.
   *
   * A. **No silent truncation**: `total` is the full FILTERED entry count and
   *    `truncated` says whether the cap cut it.
   * B. `query` filters SERVER-side (case-insensitive substring on the entry
   *    name) BEFORE the cap; `query` is echoed back so the frontend can
   *    discard a frame that answers a stale filter string.
   */
  private[gateway] def browseFrame(dir: os.Path, displayPath: String, query: String, cap: Int): Json =
    val q = query.trim.toLowerCase
    // ONE listing pass: lexical order (pre-existing), then filter, then cap.
    val all = os
      .list(dir)
      .filter(os.isDir)
      .map(_.last)
      .toList
      .sorted
    val matched = if q.isEmpty then all else all.filter(_.toLowerCase.contains(q))
    val shown = matched.take(cap)
    Json.obj(
      "type" -> "browseResult".asJson,
      "path" -> displayPath.asJson,
      "entries" -> shown
        .map(n => Json.obj("name" -> n.asJson, "path" -> (dir / n).toString.asJson))
        .asJson,
      "total" -> matched.size.asJson,
      "truncated" -> (matched.size > shown.size).asJson,
      "query" -> query.asJson
    )

  end browseFrame

  /**
   * The `browsePath` failure frame (C): same shape, empty `entries`, plus a
   * typed `errorKind` (`invalid-path` / `not-a-directory` / `unreadable`).
   */
  private[gateway] def browseErrorFrame(displayPath: String, kind: String, msg: String, query: String): Json =
    Json.obj(
      "type" -> "browseResult".asJson,
      "path" -> displayPath.asJson,
      "entries" -> Json.arr(),
      "total" -> 0.asJson,
      "truncated" -> false.asJson,
      "query" -> query.asJson,
      "errorKind" -> kind.asJson,
      "error" -> msg.asJson
    )

  // ============================================================
  // askUser 历史恢复批 (2026-10-02, chain-askuser-histattach): the
  // `askUser` frame → persisted-row builder — pure core, owned by this
  // object so the paired spec can feed raw frame JSON. The WS
  // recording leg (`WebSocketRoutes#makeRecordingWsSend`, `case "askUser"`)
  // calls it exactly once, so the frame→row shape has ONE construction
  // point (the persistence leg) and stays disjoint from the restoral leg
  // (`WsSessionChatHandlers.handleGetHistory` → `SessionStore.getHistoryPage`
  // → `given Encoder[UiMessage]`).
  // ============================================================

  /**
   * `askUser` frame → the row written to `.ui.json`.
   *
   * Key-reading shape is the SAME loose fallback as the decoder
   * (`UiMessage`'s `case "askUser"`): absent / malformed ⇒ `None`;
   * blank `requestId` ⇒ `None`; empty `attachments` ⇒ `None` (dual of the
   * encoder's "emit only in presence, empty ⇒ no key" rule — an absent or
   * blank frame must produce byte-identical legacy rows).
   */
  private[gateway] def askUserRowFromFrame(frame: Json): UiMessage.AskUser =
    val hc = frame.hcursor
    val items = hc.downField("items").as[List[Json]].getOrElse(Nil)
    val askRid = hc.downField("requestId").as[String].toOption.filter(_.nonEmpty)
    val attachments = hc
      .downField("attachments")
      .as[Option[List[String]]]
      .toOption
      .flatten
      .filter(_.nonEmpty)
    def optStr(field: String): Option[String] =
      hc.downField(field).as[Option[String]].toOption.flatten.map(_.trim).filter(_.nonEmpty)
    UiMessage.AskUser(
      items,
      askRid,
      attachments,
      optStr("agentName"),
      optStr("project"),
      optStr("nodeName"),
      optStr("ownerName")
    )

  /**
   * 刀二（2026-10-28 无感压缩批）：`compactComplete` 帧 → ui.json 落盘行的纯函数
   * 单点（askUserRowFromFrame 同款可测性先例）。数据面零削减：i18nKey/before/after
   * 与旧载荷逐字节不变；`emergency` 仅在帧携带 true 时落键（0.95 硬守卫安全阀的
   * 重放腿判据，前端 restoreCompactCardRow 按 params.emergency 放行该卡渲染）。
   */
  private[gateway] def compactCompleteRowFromFrame(frame: Json): UiMessage.System =
    val hc = frame.hcursor
    val before = hc.downField("before").as[Int].getOrElse(0)
    val after = hc.downField("after").as[Int].getOrElse(0)
    val emergency = hc.downField("emergency").as[Boolean].getOrElse(false)
    val params = io.circe.Json
      .obj("before" -> before.asJson, "after" -> after.asJson)
      .deepMerge(if emergency then io.circe.Json.obj("emergency" -> io.circe.Json.True) else io.circe.Json.obj())
    UiMessage.System(
      s"Context compacted: $before → $after messages",
      Some("chat.compacted"),
      Some(params)
    )
end WebSocketRoutes
