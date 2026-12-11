package nebflow.gateway

import cats.effect.IO
import cats.syntax.all.*
import nebflow.agent.SharedResources
import nebflow.core.SessionStore
import nebflow.neblink.core.{NeblinkService, *}
import nebflow.neblink.portal.{PortalHostFaces, *}
import nebflow.neblink.relay.*
import nebflow.shared.{NebflowServiceConfig, PeerInfo}
import org.http4s.server.websocket.WebSocketBuilder2
import org.http4s.{HttpRoutes, Request}

/**
 * REST API routes for CLI consumption.
 * These endpoints mirror the WebSocket message handlers but over HTTP.
 *
 * F 步(2026-09-24)起本类收敛为**编排器**:routes 巨型 match 已全部按域迁出
 * (HealthRoutes / SessionRoutes / ConfigRoutes / ProjectsRoutes / RegistryRoutes /
 * NeblinkRoutes / SocialRoutes,PresenceRoutes 经 presenceWsRoutes,AuthRoutes 经
 * authCallbackRoutes),级联顺序 = 原 case 目录顺序(唯一重排:PATCH /config 随
 * config 域整体前移到 /projects 域之前,两域首段路径字面量互不重叠 ⇒ 匹配行为
 * 逐字不变);跨域共用助手实现单点在 RestApiCtx,presence 域专属助手在
 * PresenceRoutes。
 */
class RestApiRoutes(
  /**
   * Phase 3b: LIVE file token (Ref, not a boot snapshot) — rotate swaps it
   * and the old value dies on this running gateway immediately.
   */
  tokenRef: cats.effect.Ref[IO, String],
  /** Phase 3b: the console session store (ApiFull session rail + AuthAdmin face). */
  sessions: GatewaySessionStore = GatewaySessionStore.unsafeCreate(),
  /** Phase 3b: the portal faces holder (AuthAdmin's break-glass mint port). */
  faces: PortalHostFaces = new PortalHostFaces(nebflow.shared.Defaults.brandDefaultPort),
  configRef: cats.effect.Ref[IO, NebflowServiceConfig],
  sharedResources: SharedResources,
  sessionStore: SessionStore,
  wsRoutes: WebSocketRoutes,
  neblinkService: Option[NeblinkService] = None,
  ttsService: Option[TtsService] = None,
  neblinkDiscovery: Option[nebflow.neblink.relay.NeblinkDiscovery] = None,
  gatewayPort: Int = nebflow.shared.Defaults.brandDefaultPort,
  wsHub: WsHub = new WsHub,
  /**
   * R-1b conn-guard：presence WS 受理面 per-IP 看护 + /health/conn 读数源。
   * 缺省 = 全放行实例（既有测试构造点零改动）；生产由 GatewayMain 注入实配。
   */
  connGuard: ConnGuard = ConnGuard.disabled,
  canvasTakeover: ConsoleTakeover =
    new ConsoleTakeover((_, _) => IO.unit, nebflow.shared.NebflowLogger.forName("nebflow.canvas-writer")),
  readinessPhase: Option[IO[String]] = None
):
  private val logger = nebflow.shared.NebflowLogger.forName("nebflow.rest-api")

  /**
   * REST 域分发上下文(B 步起,仿 WebSocketRoutes.wsDispatchContext 先例):把各
   * 域 routes 所需的构造参数与 logger 打包给各域(引用展开,构建零副作用)。
   * F 步起跨域共用助手实现整体迁入 RestApiCtx(单一定义),本 ctx 构造不再接
   * 线方法引用;presence 域专属助手随调用方在 PresenceRoutes。
   */
  private val ctx: RestApiCtx =
    RestApiCtx(
      tokenRef = tokenRef,
      sessions = sessions,
      faces = faces,
      configRef = configRef,
      sharedResources = sharedResources,
      sessionStore = sessionStore,
      wsRoutes = wsRoutes,
      neblinkService = neblinkService,
      ttsService = ttsService,
      neblinkDiscovery = neblinkDiscovery,
      gatewayPort = gatewayPort,
      wsHub = wsHub,
      connGuard = connGuard,
      canvasTakeover = canvasTakeover,
      logger = logger,
      readinessPhase = readinessPhase
    )

  /** 登录回调域(AuthRoutes)成员 (using ctx: RestApiCtx) 的解析锚点(恒等于上面的 ctx)。 */
  private given RestApiCtx = ctx

  /**
   * 装配层取同一份 ctx（2026-11-26 批 ③）：服务端吊销自清钩子必须复用**同一套**
   * 拆除依赖（会话簿 / discovery / 端口 / logger），而 `RestApiCtx` 只由本类构造
   * ⇒ 暴露只读访问面，禁装配层另造第二份 ctx。
   */
  private[gateway] def restApiCtx: RestApiCtx = ctx

  def routes: HttpRoutes[IO] =
    HealthRoutes.routes(ctx) <+> SessionRoutes.routes(ctx) <+>
      BotRoutes.routes(ctx) <+>
      // datalayer-spec 批 2026-10-30：聊天检索索引查询面（/api/search/chat，
      // 与旧全扫路径并行存在——设计稿 §4.6 R4；/api/search 前缀与既有域互不重叠）。
      ChatSearchRoutes.routes(ctx) <+> AskUserCancelRoutes.routes(ctx) <+>
      // askuser-dragdrop 实施批（2026-10-19，批 #551）：卡片作用域答复附件上传域
      // （/api/askuser/attachments —— 与 cancel 域同族挂载）。
      AskUserAttachmentRoutes.routes(ctx) <+>
      // 二进制分块/流式附件上传域（/api/uploads/*）
      UploadRoutes.routes(ctx) <+>
      // PDF note/ask 批（2026-11-18）：/api/pdf/*（open / note / ask / page）。
      // 唯一触发解析的是 `ask`（= 发一条提问消息）；open 与 note 恒不解析。
      PdfRoutes.routes(ctx) <+>
      // Link Layer v0.1：/api/link/unfurl（OG 元数据抓取 + SSRF 防护 + 缓存）
      LinkUnfurlRoutes.routes(ctx) <+>
      ConfigRoutes.routes(ctx) <+>
      MigrationRoutes.routes(ctx) <+>
      // cu-stage2（2026-12-02）：CU 写类管理面（急停/解锁/会话计数，/api/desktop-write/*，
      // 与既有域互不重叠）。
      DesktopWriteAdminRoutes.routes(ctx) <+>
      ProjectsRoutes.routes(ctx) <+> WikiRoutes.routes(ctx) <+> RegistryRoutes.routes(ctx) <+>
      // canvas-reveal-in-finder 批（2026-11-19，作者令「电脑端的canvas标签页右键，
      // 多一个选项，在访达/文件浏览器打开」）：GET = 平台能力（前端据它挑文案），
      // POST = 动作 / dryRun 探测。同族先例 = projects/<name>/open-in-app。
      RevealPathRoutes.routes(ctx) <+>
      NeblinkRoutes.routes(ctx) <+>
      // 回环本机面（2026-11-26 批 ①/②）：`POST /api/neblink/local/logout`。
      // 守卫三层（真实回环 socket + 严格 Host + Origin 白名单）全在
      // [[LocalLoopback]] 单点；本面**不过**网关鉴权门（官网拿不到会话凭据，
      // 身份证明走 proof 离线验签），也不读网站 cookie。
      LocalLogoutRoutes.routes(ctx) <+>
      // 热更新地基（台账 #919 2026-10-27）：asset stamp 指纹单点——前端
      // hotStamp.js 轮询自愈的数据源（与 StaticRoutes.indexResponse 三静态面同源）。
      AssetStampRoutes.routes(ctx) <+>
      // 文档收藏引擎侧存储（2026-11-23 项 5）：两端同一份收藏，不依赖 origin 的 localStorage。
      CanvasFavoritesRoutes.routes(ctx) <+>
      // Canvas 阅读面统一做笔记（PDF / Markdown / HTML 荧光高亮与批注）：侧车 JSON 独立持久化。
      CanvasNotesRoutes.routes(ctx) <+>
      // Canvas `url` 页签内置浏览器流受控路由：/api/canvas/browser-open / browser-close
      Option(wsRoutes)
        .map(ws => CanvasBrowserRoutes.routes(ctx, ws.browserTakeoverTickets))
        .getOrElse(HttpRoutes.empty[IO]) <+>
      // 账号级同步面（去主机化 · 期 3-A）：/api/account/sync 读/写 + 历史。账号级数据
      // （收藏 / 密钥密文条目 / 面板配置）的跨设备轮询通道；`/account/*` 前缀与既有域互不重叠。
      AccountSyncRoutes.routes(ctx) <+>
      AccountCloudSyncRoutes.routes(ctx) <+>
      // 静态资产批量打包面（console-fastpath 批 2026-10-23·腿②请求打包）：
      // 路径 /api/console-assets 与既有域互不重叠，公开静态字节、无鉴权门
      // （与静态树同访问语义）。
      ConsoleAssetBatchRoutes.routes <+>
      // imagegen 双层批（2026-10-24，调试状态）：腿②插件 MCP 的本机阻塞面——
      // 编译期 seal 门控（release 构建 = HttpRoutes.empty，零痕迹可验证）。
      (if nebflow.core.ImageGenSeal.CompiledIn then ImageGenRoutes.routes(ctx) else HttpRoutes.empty[IO]) <+>
      SocialRoutes.routes(ctx) <+> SecretsRoutes.routes(ctx) <+>
      // 统一 daemon 批（2026-10-29）：引擎侧 ingest 三腿（deliver/broadcast/llm，
      // token 门）——必须在感知代理腿之前（/api/perception/internal/* 与面板
      // 路径同前缀，先到先得；代理腿对 internal 路径本身不代理，双保险）。
      PerceptionIngestRoutes.routes(ctx) <+>
      // 感知域（统一 daemon 批 2026-10-29 起为代理腿；权威实现 = daemon 进程
      // PerceptionPanelRoutes）：面板条目 / 两问配置 / OTP 消费 / 草稿与发送——
      // `/api/perception` 前缀与既有域互不重叠；preset 保持引擎本地。
      LocalAutoLoginRoutes.routes(ctx) <+>
      PerceptionRoutes.routes(ctx) <+>
      // 全设备统一更新（fleet 批 2026-11-01）：/api/update/fleet 四端点（计划/发起/
      // 中断/重试）+ /events 重连面。与既有 /api/update* 面互不重叠（本域前缀带
      // `/update/fleet` 字面量），全部经既有 withAuth 门、零新增凭据。
      FleetUpdateRoutes.routes(ctx) <+>
      // Phase 3b: the AuthAdmin face (break-glass ticket / token rotate /
      // sessions list+revoke), file-token Bearer ONLY (R1-1) — appended last:
      // its /api/auth/* paths are disjoint from every sibling above.
      AuthAdminRoutes.routes(tokenRef, sessions, faces, logger)

  // ===== WebSocket Presence Server Endpoint =====

  /**
   * Accepts incoming WS presence connections from NebLink peers.
   *
   * The peer's device info arrives as handshake headers and/or query params on
   * the WS upgrade request (A1, 2026-09-20: deviceId moved to the header; see
   * [[RestApiCtx.presencePeerDeviceId]]).
   * Once the WS is established:
   *   - Server sends heartbeat pings every 10s.
   *   - Server responds to client pings with pongs.
   *   - On disconnect, the peer is removed from the peer list.
   *
   * This is a separate HttpRoutes value because it needs WebSocketBuilder2,
   * which is only available inside `withHttpWebSocketApp` in GatewayMain.
   */
  def presenceWsRoutes(wsb: WebSocketBuilder2[IO]): HttpRoutes[IO] = PresenceRoutes.routes(wsb, ctx)

  // 登录回调域已整体迁至 gateway/AuthRoutes.scala(行为保持重构,2026-09-24):
  // PKCE/切换标记状态与 GET /callback、GET /logged-out 的实现都在那边;本类保留
  // 同名挂载委托,GatewayMain 的 /auth 挂载面零改动。
  def authCallbackRoutes: HttpRoutes[IO] = AuthRoutes.callbackRoutes(ctx)

  // 测试面(DeviceFaceHardeningRoutesSpec)直取的三个判据成员:实现已随 F 步迁至
  // RestApiCtx(单一定义),此处保留同名委托 def,签名与修饰符原样。
  private[gateway] def presencePeerDeviceId(req: Request[IO]): String = ctx.presencePeerDeviceId(req)
  private[gateway] def isPrivateLanIp(rawIp: String): Boolean = ctx.isPrivateLanIp(rawIp)

  private[gateway] def isFreshKnownPeer(
    peers: List[PeerInfo],
    claimedDeviceId: String,
    nowMs: Long,
    syncIntervalSec: Int
  ): Boolean = ctx.isFreshKnownPeer(peers, claimedDeviceId, nowMs, syncIntervalSec)

end RestApiRoutes
