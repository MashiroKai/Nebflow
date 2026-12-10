package nebflow.social

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import nebflow.bridge.*
import nebflow.neblink.core.*
import nebflow.shared.{NebflowLogger, SessionMeta}
import nebflow.social.outbound.*

import java.util.concurrent.atomic.{AtomicBoolean, AtomicLong}

import scala.concurrent.duration.*
import scala.util.Try

/**
 * Feishu bridge adapter (feishubridge batch, 2026-09-25) — the consumer side the
 * upstream plan card (`20260925_195206_socchannel-plan2`, §3/§4) names
 * `FeishuBridgePlugin`: a thin wrapper that connects the existing live half
 * ([[FeishuChannel]], feishu-chan) to the bridge skeleton that was already on
 * main ([[BridgePlugin]] / [[BridgeManager]] / the `handleBridgeMessage`
 * injection path). No new mechanism is invented anywhere:
 *
 *   - inbound:  Feishu `im.message.receive_v1` → member-allowlist gate → the
 *     session bound to the chat ([[nebflow.shared.SessionMeta.bridges]] key
 *     `feishu` → `{"chat_id": ...}`) → `ctx.injectMessage`, which is the
 *     existing rate-limited `handleBridgeMessage` path (UiMessage record +
 *     `bridgeUser` broadcast + ExternalEvent injection);
 *   - outbound: root-agent `textDelta` events are accumulated per session and
 *     flushed as ONE text message on `done` — a chat reply is a message, not a
 *     delta stream. `interrupted` / `retryStatus` clear the buffer (a torn turn
 *     is never a reply); send failures are logged, never raised.
 *
 * 🔴 Zero-secret discipline (inherited from the feishu-chan batch): the
 * credential pair is resolved through [[FeishuCredentials]] and never logged,
 * never rendered, never written — only masked readings leave this class.
 *
 * 🔒 Security boundary (must be stated on every deliverable of this batch):
 * Feishu is a TENANT model. The long connection only ever speaks to the tenant
 * the app belongs to, so there is no public inbound — but EVERY member of that
 * tenant can reach the bound session while the allowlist field
 * (`allowed_open_ids`) is empty, which is the shipped default. Filling the
 * field turns the gate fail-closed (sender open_id must be on the list; a
 * message with no usable sender identity is dropped). Enabling it is the
 * author's call; this batch ships the slot, not the decision.
 *
 * Architecture note (actors vs cats-effect): this plugin is pure IO
 * orchestration — the SDK callback thread is bridged into IO in exactly one
 * place ([[intake]] via `unsafeRunSync`, error-contained upstream by
 * [[FeishuChannel]]'s dispatcher), which is the explicit-boundary shape the
 * repo's architecture rule prescribes.
 */
final class FeishuBridgePlugin(
  root: os.Path,
  /**
   * Outbound send seam (production = [[FeishuBridgePlugin.defaultSend]]); the
   * offline spec injects a recording function so no test touches the network.
   */
  send: FeishuBridgePlugin.Send = FeishuBridgePlugin.defaultSend,
  /**
   * Test seam for the allowlist: None = read from the stored card config at
   * start (production), Some(list) = pinned (offline spec).
   */
  pinnedAllowedOpenIds: Option[List[String]] = None,
  /**
   * Test seam for the credential pair: None = resolve from disk at start
   * (production), Some(c) = pinned (offline spec; the recording send never
   * sees the values — its signature keeps them only for the SDK path).
   */
  pinnedCreds: Option[FeishuCredentials.Credential] = None,
  /**
   * The auto-bind default session (feishu-bind batch, C4). Production re-reads
   * the stored config at each unbound-chat intake — a REST PUT can flip it
   * while the bridge runs, and the auto-bind path is cold (once per new chat),
   * so a fresh read is both always-correct and free. The offline spec pins a
   * function to stay off the real config.
   */
  readDefaultSession: os.Path => Option[String] = root =>
    SocialChannels.defaultSessionId(root, FeishuBridgePlugin.Name),
  /**
   * Rich-content factory seam (richcontent main-link batch, soc483). Production
   * builds the live adapter from the credential resolved for THIS chat; the
   * offline spec injects a recording adapter whose four outbound seams are
   * fakes, so no test ever opens a socket or reads a credential (R-2).
   */
  buildRichAdapter: (FeishuCredentials.Credential, String, String) => RichFeishuAdapter =
    FeishuBridgePlugin.defaultRichAdapter,
  /**
   * The document extension authority handed to [[RichKind.of]] — the endpoint
   * table reached through the existing same-package adapter
   * ([[FeishuOutboundAdapter.defaultTable]]), so no second table exists.
   */
  documentExtensions: Set[String] = FeishuBridgePlugin.defaultDocumentExtensions,
  /**
   * Interactive-card send seam (askuser-remote P1, A-3 拍板: the static 1.0
   * two-button card). Same shape as the text [[send]] seam — production =
   * [[FeishuBridgePlugin.defaultSendCard]] ([[FeishuChannel.sendInteractive]],
   * the 2026-10-01 A9 seam, first caller this batch); the offline spec
   * injects a recorder so no test touches the network.
   */
  sendCard: FeishuBridgePlugin.SendCard = FeishuBridgePlugin.defaultSendCard,
  /**
   * Inbound message-resource fetch seam (feishu-inbound-image batch 2026-10-11;
   * re-shaped by the feishu-image-endpoint batch 2026-11-07):
   * `ResourceRequest(appId, appSecret, region, messageId, fileKey, resourceType)`
   * → bytes | reason. Production = [[FeishuBridgePlugin.defaultFetchResource]] —
   * the bot credential face ([[FeishuChannel.getInboundResource]]:
   * `im/v1/messages/:message_id/resources/:file_key?type=…`, with the legacy
   * `im/v1/images/:image_key` leg kept ONLY as a controlled fallback for an event
   * that carries no message_id), the SAME stored pair the listener connects with,
   * read through [[FeishuCredentials]]; the SecretsStore storage structure is
   * untouched (a read, never a write). The offline spec injects a fake, so no test
   * opens a socket. A `Left(reason)` names why the bytes could not be obtained
   * AND which leg was ridden — the arm turns it into an honest session-visible
   * failure line, never a silent drop.
   */
  fetchResource: FeishuBridgePlugin.FetchResource = FeishuBridgePlugin.defaultFetchResource,
  /**
   * Root-session scope seam for the report face (author ruling 2026-11-20:
   * the visibility rule is root-only). The bridge remembers the source flag
   * carried by each event and asks this seam per outbound flush; `false` =
   * NOT root ⇒ full text (the previous behavior for every other session).
   * Production default reads that remembered flag; specs inject a constant.
   * 微信腿同款缝，同一实现源 [[OutputBlock.extractGated]]。
   */
  rootSessionGate: Option[String => Boolean] = None,
  /**
   * 出站有界退避缝（社交出站 P0 批 2026-11-21，作者令③「排队出站按有界退避
   * 重试排空，不许一次失败就放弃」）。
   *
   * 默认 [[nebflow.social.outbound.RetryPolicy.Single]] = **恰好一次尝试**：
   * 所有既有钉子（单次调用面、`FeishuBridgePluginSpec` 的 `calls.size` /
   * `got.size` 计数、`attempts=1` 语义）逐字保持，本批一处不碰。生产装配点
   * （[[FeishuBridgePlugin.sync]] 的工厂）显式传
   * [[nebflow.social.outbound.RetryPolicy.Bounded]] 才启用退避重试——判别式
   * 装配，与两条桥既有的 `rootSessionGate` / `send` 缝同一形状，不是新机制。
   *
   * 重试只吃**确定性未送达**的分类（[[FeishuBridgePlugin.retryableFailure]]）：
   * 鉴权/参数/目标不存在一类的确定性拒绝立刻停手（重试同一条只是拖时间），
   * 5xx / 限流一类才吃名额。次数与单次间隔都封顶 ⇒ 总等待有界。
   */
  retryPolicy: RetryPolicy = RetryPolicy.Single,
  readBinding: os.Path => Either[String, InstanceRoleStore.DeviceBinding] = InstanceRoleStore.defaultReadBinding,
  connectSeam: Option[() => Unit] = None,
  /**
   * (demotion-boundary batch) Bounded drain window for [[stop]]: after the
   * close flags flip, stop waits at most this long for true-arm legs that
   * already entered (past the arm re-entry check) to finish, so a leg admitted
   * before the flip can never still be running when stop — and therefore the
   * instance-role demotion return — completes. Production default; offline
   * specs pin a small value for a deterministic timeout arm.
   */
  drainBoundMillis: Long = FeishuBridgePlugin.DrainBoundMillis,
  /**
   * (feishu-guard 批, #4023) 长连接健康探测节拍（毫秒）。生产 = 5 分钟；
   * 离线 spec 钉成十几毫秒以便在测试里直接观测到重建动作。
   */
  healthProbeIntervalMillis: Long = FeishuBridgePlugin.HealthProbeIntervalMillis,
  /**
   * (feishu-guard 批, #4023) 「静默即半死」阈值（毫秒）：`long connection up`
   * 之后连续这么久没有任何入站事件 ⇒ 判定 ws 半死并重建连接。生产 = 30 分钟；
   * spec 钉 0 让「静默」立即可判。
   */
  healthProbeSilenceMillis: Long = FeishuBridgePlugin.SilenceReconnectMillis,
  private[social] val botIdOpt: Option[String] = None,
  private[social] val targetSessionIdOpt: Option[String] = None,
  private[social] val isDefaultBot: Boolean = false
) extends BridgePlugin:

  private val logger = NebflowLogger.forName("nebflow.social.feishu-bridge")

  import FeishuBridgePlugin.*

  def name: String = botIdOpt.fold(FeishuBridgePlugin.Name)(FeishuBridgePlugin.pluginNameFor)

  private def resolveCreds(): Either[FeishuCredentials.Failure, FeishuCredentials.Credential] =
    botIdOpt.fold(FeishuCredentials.resolve(root))(id => FeishuCredentials.resolveForBot(root, id, isDefaultBot))

  private def resolveCallbackCreds(): FeishuCredentials.CallbackCredentials =
    botIdOpt.fold(FeishuCredentials.resolveCallbackCredentials(root))(id =>
      FeishuCredentials.resolveCallbackCredentialsForBot(root, id, isDefaultBot)
    )

  private def loadChannelConfig(): ChannelConfig =
    botIdOpt.fold(FeishuBridgePlugin.readChannelConfig(root))(id =>
      FeishuBridgePlugin.readChannelConfigForBot(root, id, isDefaultBot)
    )

  // ── runtime state (all mutation behind IO; one start/stop cycle at a time) ──
  /** chat_id → session id, the routing table rebuilt from SessionMeta.bridges. */
  private[social] val routesRef =
    cats.effect.Ref.unsafe[IO, Map[String, String]](Map.empty)

  /** session id → accumulated delta text for the turn in flight. */
  private[social] val pendingRef =
    cats.effect.Ref.unsafe[IO, Map[String, String]](Map.empty)

  /**
   * session id → EVERY rich product observed in the turn in flight, in toolEnd
   * order (richcontent main-link batch, soc483; accumulated-list form from the
   * pop multi-group batch, 2026-10-09).
   *
   * The turn's text (`textDelta`) and its artifacts (`toolEnd`) are DIFFERENT
   * root events, and only `toolEnd` carries `content`; so the rich decision has
   * to be remembered between the two. Kept per session and cleared exactly like
   * the buffer — `done` reads + removes it, `interrupted`/`retryStatus` drop it
   * (a torn turn is never a reply). `Nil` means "no rich product this turn",
   * which is the pure-text path and must stay byte-identical.
   *
   * 🔴 Why a LIST (pop multi-group fix): the previous single-slot memory held
   * only the LAST product, so a turn that popped a multi-image group and then
   * any further Pop lost every earlier group's artifacts on the social legs
   * (the desktop stacked cards all rendered; 飞书/微信 zero arrival for the
   * dropped groups — incident 2026-10-09 22:2x). Each Pop call is one 组卡 and
   * every one of them is delivered, in the order the tool results arrived.
   */
  private[social] val richRef =
    cats.effect.Ref.unsafe[IO, Map[String, List[RichProduct]]](Map.empty)

  /**
   * 逐段即时推送批（2026-10-10）：段级推送的节流队列。桌面端一个文本段提交
   * （[[nebflow.gateway.SessionRecorder]] 的 `toolStart` | `roundComplete` |
   * `done` flush 点）即推一条独立渠道消息；段与段之间至少隔 1s、严格按序出网。
   * done 腿 await 自己的排队任务 ⇒ 先于它的段必然全部出网（结构保证轮终不重发）。
   */
  private[social] val pacer = nebflow.social.outbound.SegmentPacer.unsafe()

  /** Source identity carried by this session's frames (stamped by the emitting actor). */
  private[social] val sourceRootRef = cats.effect.Ref.unsafe[IO, Map[String, Boolean]](Map.empty)

  private[social] def isRootSource(sessionId: String): IO[Boolean] =
    rootSessionGate match
      case Some(injected) => IO.pure(injected(sessionId))
      case None => sourceRootRef.get.map(_.getOrElse(sessionId, false))

  /**
   * 逐段即时推送批：失败段的「注明」闸——sessionId 已注明 ⇒ true。同一段
   * 连续失败只注明一次（一条提示消息），任一次发送成功即复位（下一段失败
   * 再注明）。轮终尾段的失败保持既有语义（仅 WARN，不加注——成功用例
   * FB-R9 的单次调用面不变）。
   */
  private[social] val segmentFailNoted =
    cats.effect.Ref.unsafe[IO, Set[String]](Set.empty)

  /**
   * 轮尾静默丢失面（社交出站 P0 批，2026-11-21）的两个 per-session 记账：
   *
   *   - [[turnTextRef]]：本轮原文**字符数**（`textDelta` 累加）。缓冲会被段级
   *     flush 逐段消费，所以 `done` 手里的 `text` 只是「最后一个段边界之后的
   *     尾巴」——光看尾巴无法判断「本轮到底有没有过可投递的文本」。
   *   - [[turnOutboundRef]]：本轮**是否真的向飞书发起过出站**（任一段或尾段
   *     交给了 pacer 即为真）。
   *
   * `done` 据此回答作者实证的那个问题：本轮有文本、却一次出站都没发起 ⇒
   * 这条回复被 `<report>` 块闸整条吃掉且不打一行日志——**这就是 2026-11-21
   * 重启后飞书腿「零出站日志、零报错、消息全无」的静默丢失点**。现在它落一条
   * ERROR + 一条面板可见的健康 strike，而不是消失。
   *
   * 两本账都在 `done` 读后即清（`interrupted`/`retryStatus`/`stop` 同清）：
   * 撕裂的一轮从来不是一条回复。
   */
  private[social] val turnTextRef = cats.effect.Ref.unsafe[IO, Map[String, Int]](Map.empty)
  private[social] val turnOutboundRef = cats.effect.Ref.unsafe[IO, Set[String]](Set.empty)

  /**
   * 本轮出站已发起——段级/尾段在**入队时刻**记账（异步 runner 完成时刻太晚，
   * `done` 会读到 0 并误报）。
   */
  private def markTurnOutbound(sessionId: String): IO[Unit] =
    turnOutboundRef.update(_ + sessionId)

  /**
   * The member allowlist in force; empty = unrestricted (shipped default).
   * The pinned value is the INITIAL state so the gate is armed from
   * construction; start() re-reads the stored card config over it.
   */
  private[social] val allowedRef =
    cats.effect.Ref.unsafe[IO, List[String]](pinnedAllowedOpenIds.getOrElse(Nil))

  /**
   * askuser-remote P1 (A-5 拍板, the ONLY local ask state): requestId → the
   * chat the card was sent to — a routing CACHE, never a second ledger. The
   * ask AUTHORITY is the hub (`listPendingAsks`): an answered/closed/restarted
   * ask simply is not in the hub snapshot any more, so a stale click reads
   * 「已失效」 without this bridge holding a second copy of that truth. The
   * cache exists for one purpose only — the chat-mismatch judge needs the
   * chat the card was SENT to; after a bridge restart the cache is empty and
   * a callback for a still-open hub ask is answered with the judge skipped
   * (documented degrade: the allowlist gate still rules the clicker).
   * Cleared on stop: a torn ask is never answered from a stale cache.
   */
  private[social] val askChatRef =
    cats.effect.Ref.unsafe[IO, Map[String, String]](Map.empty)

  private[social] case class PermissionRoute(
    root: String,
    kind: nebflow.actor.InteractionKind,
    chat: String,
    message: String
  )
  private[social] val permissionRoutes = cats.effect.Ref.unsafe[IO, Map[String, PermissionRoute]](Map.empty)

  /**
   * Package-visible for the LIVE rig probe (FeishuAskLiveProbe): the rig must
   * arm the context WITHOUT start() — start would open a SECOND long
   * connection alongside the rig's own listener. Visibility only; production
   * arms it in start exactly as before.
   */
  private[social] val ctxRef = cats.effect.Ref.unsafe[IO, Option[BridgeContext]](None)
  @volatile private var listener: Option[FeishuChannel.Listener] = None
  @volatile private var creds: Option[FeishuCredentials.Credential] = pinnedCreds

  /**
   * (feishu-guard 批, #4023) 最近一次 [[FeishuBridgePlugin.sync]] 触发的指纹守卫
   * 判定词 —— `match` / `mismatch` / `unknown`，由 [[FeishuBridgePlugin.guardFingerprint]]
   * 在执行期写下（不含任何凭据值，只留判定词）。
   *
   * 它是「守卫看到了什么」的唯一落点：2026-12-04 的现场缺陷正是启动期急求值给出
   * `unknown`、而运行期探针面答 `match` —— 没有这个字段，守卫的时机只能靠翻日志。
   */
  @volatile private[social] var guardVerdict: Option[String] = None

  /**
   * (feishu-guard 批, #4023) 长连接健康面的时钟：`connUpSince` = 当前这条 ws 是
   * 何时建立/重建的，`lastInboundAt` = 最近一次入站回调的时间（任何入站都算，
   * 包括被 allowlist/路由丢掉的 —— 「连上了但一条都没来」才是半死的判据）。
   */
  @volatile private var connUpSince: Long = 0L
  @volatile private var lastInboundAt: Long = 0L

  /** 健康探测 fiber 的取消动作（start 起来，stop 取走并执行）。 */
  private val watchdog =
    new java.util.concurrent.atomic.AtomicReference[Option[IO[Unit]]](None)
  @volatile private var region: String = "feishu" // hardcoded default (lark hidden, author 2026-09-25 ④)
  /**
   * Double-start guard: boot-time sync AND `startAll` both call start — the
   * second call must be a no-op, or two WebSocket listeners would open.
   */
  private val starting = new AtomicBoolean(false)
  private val stopped = new AtomicBoolean(false)
  private val generation = new AtomicLong(0L)

  /**
   * (demotion-boundary batch, #3416 §2.5(b) 窄修) True-arm accounting: the
   * counter every ACT side (receive injection, card answer, outbound send)
   * holds from its re-entry check to its completion. [[stop]] flips the close
   * flags, then waits (bounded, [[drainBoundMillis]]) for this counter to
   * reach zero BEFORE it tears the refs down and returns — so any leg admitted
   * before the flip finishes before stop returns, and the demotion caller's
   * success return linearizes after the last admitted act. A leg that reaches
   * its true arm after the flip fails the re-entry check, rolls the count
   * back, and takes the same closed arm as a post-stop caller. Entries are
   * counted on every true arm of this plugin ([[intake]], [[onAgentEvent]],
   * [[handleCardAction]], [[deliverRichAll]], [[reply]]), so the pacer-runner
   * and card-callback legs are covered by the same drain.
   */
  private val inFlight = new java.util.concurrent.atomic.AtomicInteger(0)

  /** True-arm entry: count FIRST, then re-read the close flag; a failed check rolls the count back. */
  private def armEnter(): Boolean =
    inFlight.incrementAndGet()
    if stopped.get() then
      inFlight.decrementAndGet()
      false
    else true

  private def armExit(): Unit =
    inFlight.decrementAndGet()
    ()

  /**
   * Post-stop drain postcondition ([[BridgePlugin.drainSettled]]): true when
   * no admitted leg is still executing. The instance-role demotion caller
   * reads this after unregister to distinguish "stop settled" from "bounded
   * drain timed out" and refuses to report success in the latter case.
   */
  override def drainSettled: Boolean = inFlight.get() == 0

  private def roleAllows: Boolean =
    !stopped.get() && InstanceRoleStore.allowsSocialChannels(root, readBinding)

  // ───────────────────────────── lifecycle ─────────────────────────────
  def start(ctx: BridgeContext): IO[Unit] =
    IO.blocking(InstanceRoleStore.resolve(root, readBinding)).flatMap { roleRes =>
      if !roleRes.socialChannelsAllowed then
        logger.warn(
          s"feishu bridge: start refused by instance role (${roleRes.statusWire}: ${roleRes.reasonOpt.getOrElse("blocked")})"
        )
      else if !starting.compareAndSet(false, true) then IO.unit
      else
        stopped.set(false)
        val gen = generation.incrementAndGet()
        val body =
          for
            _ <- ctxRef.set(Some(ctx))
            cfg <- IO.blocking(loadChannelConfig())
            _ = region = cfg.region
            _ <- allowedRef.set(pinnedAllowedOpenIds.getOrElse(cfg.allowedOpenIds))
            _ <- rebuildRoutes(ctx)
            resolved <- IO.blocking(resolveCreds())
            _ <- resolved match
              case Right(c) =>
                if stopped
                    .get() || generation.get() != gen || !InstanceRoleStore.allowsSocialChannels(root, readBinding)
                then logger.info("feishu bridge: start aborted after demotion/stop before listener open")
                // feishu-guard 批（#4023）：seam 臂=「握手成功的替身」，凭据与
                // openListener 的成功臂同样在此刻发布到 `creds` 面 —— 否则离线 spec
                // 里「凭据只在 start 期间才就绪」这一现场条件无法复现，守卫的时机
                // 缺陷也就无从判红。
                else
                  IO(connectSeam.fold(openListener(ctx, c, gen)) { f =>
                    creds = Some(c)
                    connUpSince = System.currentTimeMillis()
                    f()
                  })
              case Left(reason) =>
                logger.error(
                  s"feishu bridge: no usable credential — registered but unconnected ($reason)"
                )
            // (feishu-guard 批, #4023) 健康探测腿：起一个后台节拍，见 [[healthTick]]。
            _ <- startWatchdog
          yield ()
        body.handleErrorWith(e => logger.error(s"feishu bridge: start failed: ${e.getClass.getSimpleName}")) *>
          IO(if listener.isEmpty then starting.set(false)) // failed start ⇒ a later sync may retry
    }

  // ─────────────── long-connection health probe (feishu-guard 批, #4023) ───────────────
  /**
   * 起健康探测 fiber：每 [[healthProbeIntervalMillis]] 判一次「连上了但一条事件都没来」。
   *
   * 2026-12-04 现场：`18:06:46` 的连接报 `long connection up`，此后 5 小时 30 分
   * 零入站事件（连一条 `late/demoted inbound callback dropped` 都没有 ⇒ SDK 根本没回调）；
   * `23:38:23` 引擎重启重建 ws 后，`00:24` 的事件立刻到达并 autoBind 成功。同一个
   * app_id、同一份凭据、同一个会话 —— 变量只有「连接是不是新开的」。半死 ws 不会
   * 自己报错，唯一可观测事实是事件缺席，所以判据只能是静默时长，动作只能是重建。
   */
  private def startWatchdog: IO[Unit] =
    (IO.sleep(healthProbeIntervalMillis.millis) *> IO.defer(healthTick)).foreverM.start
      .flatMap(f => IO(watchdog.set(Some(f.cancel))))

  /** 一次健康探测。生产由 [[startWatchdog]] 驱动；spec 直接调用以获得确定性。 */
  private[social] def healthTick: IO[Unit] =
    IO {
      if stopped.get() || connUpSince <= 0L then None
      else
        val silent = System.currentTimeMillis() - math.max(connUpSince, lastInboundAt)
        if silent >= healthProbeSilenceMillis then Some(silent) else None
    }.flatMap {
      case Some(silent) => rebuildSilent(silent)
      case None => IO.unit
    }

  private def rebuildSilent(silentMillis: Long): IO[Unit] =
    logger.warn(
      s"feishu bridge: long connection silent for ${silentMillis / 1000L}s after 'up' — rebuilding (a ws that answers 'up' but delivers no events is half-dead; 2026-12-04 field shape)"
    ) *> reconnect

  /**
   * 丢旧 socket、重新解析凭据、重开一条连接。**不**占用 generation（不是 stop，
   * 旧连接上已在飞的入站回调仍按同一代作数）；时钟在重开前先重置，因此一次失败
   * 的重开只会在下一个阈值后再试一次，不会每个节拍都刷日志/刷握手。
   */
  private def reconnect: IO[Unit] =
    ctxRef.get.flatMap {
      case None => IO.unit // never started: nothing to judge
      case Some(ctx) =>
        for
          _ <- IO {
            try listener.foreach(_.stop())
            catch case _: Exception => () // Listener.stop is idempotent and contained
            listener = None
            connUpSince = System.currentTimeMillis()
            lastInboundAt = 0L
          }
          resolved <- IO.blocking(resolveCreds())
          _ <- resolved match
            case Right(c) =>
              IO(connectSeam.fold(openListener(ctx, c, generation.get())) { f =>
                creds = Some(c)
                f()
              })
            case Left(reason) =>
              logger.error(s"feishu bridge: reconnect skipped — no usable credential ($reason)")
        yield ()
    }

  /**
   * (demotion-boundary batch) The bounded wait between the close flags and the
   * ref teardown. Returns with the counter at zero whenever every admitted leg
   * finished inside the window; on timeout it leaves the stragglers counted
   * ([[drainSettled]] answers false), logs loudly, and returns — the demotion
   * route reports the shutdown as INCOMPLETE, never as success.
   */
  private def drainInFlight: IO[Unit] =
    IO.blocking {
      val deadline = System.currentTimeMillis() + drainBoundMillis
      while inFlight.get() != 0 && System.currentTimeMillis() < deadline do
        Thread.sleep(FeishuBridgePlugin.DrainPollMillis)
      inFlight.get()
    }.flatMap { outstanding =>
      if outstanding > 0 then
        logger.warn(
          s"feishu bridge: stop drain timed out after $drainBoundMillis ms — $outstanding in-flight social leg(s) still outstanding; shutdown incomplete (drainSettled=false)"
        )
      else IO.unit
    }

  /**
   * Idempotent teardown — the single exit path (D-2②: the caller owns the
   * exit; here that means the BridgeManager, and stop is safe to call twice).
   *
   * (demotion-boundary batch) Ordering: close flags → bounded drain → ref
   * teardown. The drain runs BEFORE the refs are cleared so an admitted leg
   * keeps a valid ctx/routes view while it finishes — a gate-past act is never
   * torn mid-run by its own teardown; and stop cannot return while one is
   * still executing (short of the bounded timeout, which is reported, never
   * reported as success).
   */
  val stop: IO[Unit] =
    // (feishu-guard 批, #4023) 先摘健康探测 fiber：它读 connUpSince/listener，
    // 必须在关停动作之前停住，否则重建可能与 stop 抢同一条 socket。
    IO(watchdog.getAndSet(None)).flatMap(_.fold(IO.unit)(identity)) *> IO {
      stopped.set(true)
      generation.incrementAndGet()
      listener.foreach { l =>
        try l.stop()
        catch case _: Exception => () // Listener.stop is itself idempotent and contained
      }
      listener = None
      creds = pinnedCreds
      connUpSince = 0L
      lastInboundAt = 0L
      starting.set(false)
    } *> drainInFlight
      *> ctxRef.set(None)
      *> pendingRef.set(Map.empty) // a torn turn is never a reply, also across restarts
      *> richRef.set(Map.empty) // …and neither is a rich product from a torn turn
      *> turnTextRef.set(Map.empty) // …nor a half-counted turn (the loss face reads these)
      *> turnOutboundRef.set(Set.empty)
      *> askChatRef.set(Map.empty) // askuser-remote P1: a torn ask's routing cache dies with the bridge
      *> permissionRoutes.set(Map.empty)

  // ───────────────────────────── inbound ─────────────────────────────
  /**
   * The ONE sync→IO boundary: runs on the SDK's receive thread. Exceptions are
   * contained by the dispatcher in [[FeishuChannel]] (they only mark
   * `lastError`), so a throwing injection cannot kill the socket.
   */
  private def runIntake(ctx: BridgeContext, in: FeishuMessage.Inbound, gen: Long): Unit =
    // (feishu-guard 批, #4023) 健康面的「事件到了」戳：先盖戳再看丢弃判据 —— 半死
    // 判据要的是「ws 上有没有东西进来」，被 allowlist/路由丢掉的入站同样是活证据。
    lastInboundAt = System.currentTimeMillis()
    if stopped.get() || generation.get() != gen || !InstanceRoleStore.allowsSocialChannels(root, readBinding) then
      logger.infoSync("feishu bridge: late/demoted inbound callback dropped")
    else intake(ctx, in).unsafeRunSync()

  private[social] def intake(ctx: BridgeContext, in: FeishuMessage.Inbound): IO[Unit] =
    IO.blocking(roleAllows).flatMap {
      case false =>
        logger.info("feishu bridge: inbound dropped — instance role closes social channels or bridge stopped")
      case true =>
        // (demotion-boundary batch) true-arm entry under the in-flight drain.
        if !armEnter() then logger.info("feishu bridge: inbound dropped — stop closed the bridge at true-arm entry")
        else intakeWhenAllowed(ctx, in).guarantee(IO(armExit()))
    }

  private def intakeWhenAllowed(ctx: BridgeContext, in: FeishuMessage.Inbound): IO[Unit] =
    for
      allowed <- allowedRef.get
      routes <- routesRef.get
      // inbound-parse batch (2026-10-01): the third element is the RENDERED
      // body, not `in.text`. `text` is only ever set for `message_type=text`, so
      // routing on it silently dropped every post/image/file message. `parsed`
      // carries the readable body for every inbound class that HAS a readable
      // body, and a genuinely unknown type still produces the explicit
      // unrecognised-type placeholder instead of vanishing.
      // feishu-inbound-image batch (2026-10-11): `image` left the placeholder
      // class — the parse layer answers `None` for it and the fourth selector
      // element routes it to the IMAGE ARM (fetch the message's own resource →
      // land under uploads → inject the media line), ahead of the no-body drop.
      // feishu-image-endpoint 批（2026-11-07）: 那次取用走的是
      // `im/v1/messages/:message_id/resources/:file_key?type=image`,不再是
      // 只认机器人自传图的 `im/v1/images/:image_key`。
      // feishu-inbound-file 批（2026-11-30）: 第四元素从 image 布尔升级为媒体臂
      // 分型（[[FeishuBridgePlugin.mediaArmKindOf]]）——`file` 同样离开占位类，
      // 路由到专属 FILE ARM（同一条 messages/resources 下载腿、`type=file`）。
      // 2026-11-30 09:17 本案：file 事件此前落文本臂、降级为
      // `[未识别的消息类型：file]` 占位，下载腿对 file 结构不可达。
      body = renderedBody(in)
      kind = FeishuBridgePlugin.mediaArmKindOf(in.messageType)
      _ <- (
        allowed.isEmpty || in.senderId.exists(allowed.contains),
        routes.get(in.chatId),
        body,
        kind
      ) match
        case (false, _, _, _) =>
          // Fail-closed when the list is non-empty: an absent/unresolvable
          // sender identity is as good as a non-member. Ordered FIRST so the
          // allowlist also rules the auto-bind arm below (C6: only a listed
          // member can mint a binding).
          //
          // 社交出站 P0 批（2026-11-21）：原 `IO(logger.warn(...))` 是
          // IO[IO[Unit]] 死日志（内层永不执行）——本批把 social 面整片死日志
          // 清掉（`scripts/check-dead-logging.sh` 归零），否则「入站被拒」这类
          // 事实同样只存在于源码里。
          logger.warn("feishu bridge: message dropped — sender is not on the member allowlist")
        case (_, None, _, _) =>
          autoBind(ctx, in)
        case (_, Some(sessionId), None, Some("image")) =>
          // The IMAGE ARM (bound chat): the download → land → inject leg. The
          // unrecognised-type placeholder is unreachable here by construction —
          // every outcome is either the landed-file media line or an honest
          // failure line (never silence, never a fabricated body).
          imageArm(ctx, in, sessionId)
        case (_, Some(sessionId), None, Some("file")) =>
          // The FILE ARM（feishu-inbound-file 批，bound chat）：与图片臂同一契约
          // 的下载 → 落盘 → 注入腿，走 `type=file`、保留原始文件名。占位在本臂
          // 同样结构性不可达——每个结局要么是落盘媒体线，要么是诚实失败线。
          fileArm(ctx, in, sessionId)
        case (_, _, None, _) =>
          logger.info("feishu bridge: message has no readable body — nothing injected")
        case (_, Some(sessionId), Some(text), _) =>
          // askucancel 批（2026-10-08）：取消关键字臂（精确匹配，先于注入）——
          // 在册零问 ⇒ 照旧注入（B-2 聊天透传，关键字不拦截不吞）；恰一问 ⇒ 按
          // requestId 精确取消；多问 ⇒ 可读拒绝线（绝不猜）。
          if text.trim == WeixinAskLeg.CancelKeyword then keywordCancel(ctx, sessionId, text, in)
          else
            // askuser-media-split 批：问句文本作答臂（编号 / 问.编 / 0他前缀 /
            // 精确选项 label）——消费则不再注入；非作答形态照旧注入，逐字节不变。
            matchTextAnswer(ctx, sessionId, text).flatMap {
              case true => IO.unit // consumed: an answer forwarded, or a refusal line answered
              case false =>
                logger.info("feishu bridge: inbound message routed") *>
                  ctx.injectMessage(sessionId, text, in.senderId, originOf(in))
            }
    yield ()

  /**
   * The ask TEXT answer arm (askuser-media-split batch): a text that answers
   * THIS session's open ask is consumed and forwarded to the hub — the SAME
   * convergence the card click ([[handleCardAction]]) and the weixin text
   * leg ([[WeixinIlinkBridgePlugin.askLegs]]) use. Rules, in order:
   *
   *   · the hub snapshot is the open-ask AUTHORITY: `askUser` frames whose
   *     `sessionId` is this session (mcp cards never match);
   *   · exactly ONE open ask → [[WeixinAskLeg.parseReply]] judges (bare
   *     numbers, `问.编`, the `0`/`他` prefix, and the exact-option-label arm
   *     with case/whitespace tolerance); a validated answer forwards; a
   *     number-shaped refusal answers ONE readable line and is NOT injected
   *     (「超界拒不钳制」);
   *   · SEVERAL open asks (cards coexist per rid — the card protocol is
   *     rid-addressed, so parallel asks are a legal shape here, unlike
   *     weixin's B-3 single slot) → a text that would answer ANY of them is
   *     refused with the ambiguous line pointing back at the buttons (never
   *     guessed, never swallowed); a text that answers NONE is chat;
   *   · ZERO open asks → chat, byte-identical to the pre-arm path.
   *
   * `true` = the text was consumed (an answer or a refusal went out instead
   * of the injection); `false` = fall through to the chat injection.
   */
  private[social] def matchTextAnswer(ctx: BridgeContext, sessionId: String, text: String): IO[Boolean] =
    ctx.listPendingAsks.flatMap { frames =>
      val mine = frames.flatMap { f =>
        val isAsk = f.hcursor.downField("type").as[String].toOption.contains("askUser")
        val inWindow = f.hcursor.downField("sessionId").as[String].toOption.contains(sessionId)
        if isAsk && inWindow then Some(f) else None
      }
      mine match
        case Nil => IO.pure(false)
        case frame :: Nil =>
          val rid = frame.hcursor.downField("requestId").as[String].toOption.map(_.trim).filter(_.nonEmpty)
          val flat = AskPromptCodec.flatten(
            AskPromptCodec.viewsFromItemsJson(frame.hcursor.downField("items").as[List[Json]].toOption.getOrElse(Nil))
          )
          (rid, flat.views) match
            case (Some(r), vs) if vs.nonEmpty =>
              WeixinAskLeg.parseReply(text, vs) match
                case Right(None) => IO.pure(false) // not ask-shaped at all — chat (B-2 拍板)
                case Right(Some(actions)) =>
                  forwardTextAnswer(ctx, r, sessionId, flat, actions).as(true)
                case Left(reject) =>
                  logger.info(
                    "feishu bridge: ask text reply refused"
                  ) *>
                    reply(sessionId, reject.line).as(true)
            case _ => IO.pure(false) // a frame without a usable rid/question set is not answerable by text
        case many =>
          // 多问歧义定义：对任何一个在册问集构成作答形态（编号/label 命中）⇒ 拒绝线
          // 指回按钮；对全部问集都是聊天 ⇒ 透传注入。
          val answerShaped = many.exists { f =>
            val views = AskPromptCodec
              .flatten(
                AskPromptCodec.viewsFromItemsJson(f.hcursor.downField("items").as[List[Json]].toOption.getOrElse(Nil))
              )
              .views
            WeixinAskLeg.parseReply(text, views) match
              case Right(None) => false
              case _ => true
          }
          if answerShaped then
            logger.info(
              s"feishu bridge: ask text reply ambiguous — ${many.size} open asks, refusing"
            ) *>
              reply(sessionId, WeixinAskLeg.answerAmbiguousLine(many.size)).as(true)
          else IO.pure(false)
      end match
    }

  /**
   * The text-answer slot machinery — the SAME flatten → answers → expand chain
   * the card click runs ([[answerFromFrame]]), so a numbered/labelled text
   * reply and a button click land at the hub as byte-identical payloads.
   * `parseReply` has already range-checked against the same views, so the
   * validate guard below is belt-and-braces (a failure logs and forwards
   * nothing — never a guessed payload).
   */
  private def forwardTextAnswer(
    ctx: BridgeContext,
    rid: String,
    rootSid: String,
    flat: AskPromptCodec.FlatSet,
    actions: List[PromptAction]
  ): IO[Unit] =
    AskPromptCodec.validate(flat.views, actions) match
      case Left(why) =>
        logger.warn("feishu bridge: text answer failed validation — refused, nothing forwarded")
      case Right(_) =>
        val kept = AskPromptCodec.answers(flat.views, actions)
        val answers = flat.expandAnswerSlots(kept)
        // answer-landing 实施批：回执反向通道登记（微信文本腿同款——失败出口经它
        // 把「问题已作废+原因」显式送回本渠道；发送闭包 contained）。
        AskAnswerReceipt.record(
          rid,
          AskAnswerReceipt.Entry(
            channel = Name,
            routeKey = rootSid,
            send = line => reply(rootSid, line)
          )
        ) *>
          ctx.forwardInteractionAnswer(rid, rootSid, Json.obj("answers" -> answers.asJson)) *>
          logger.info(s"feishu bridge: text answer forwarded answers=${answers.size}")

  /**
   * The keyword-cancel leg (askucancel 批)：hub 全局快照过滤出**本会话窗口**的
   * askUser 卡（frames 的 sessionId = rootSessionId；type="askUser" 排除
   * mcpPermission 卡）→ 恰一问则精确取消 + 回执行；多问则拒绝线；零问则回退
   * 普通注入（与改前逐字节同路径）。
   */
  private[social] def keywordCancel(
    ctx: BridgeContext,
    sessionId: String,
    text: String,
    in: FeishuMessage.Inbound
  ): IO[Unit] =
    ctx.listPendingAsks.flatMap { frames =>
      val mine = frames.flatMap { f =>
        val isAsk = f.hcursor.downField("type").as[String].toOption.contains("askUser")
        val inWindow = f.hcursor.downField("sessionId").as[String].toOption.contains(sessionId)
        if isAsk && inWindow then f.hcursor.downField("requestId").as[String].toOption else None
      }
      mine match
        case rid :: Nil =>
          ctx.cancelInteractionRequest(rid, "channel-cancel-keyword", FeishuBridgePlugin.Name) *>
            // answer-landing 批：问题退役 ⇒ 回执反向通道随撤（幂等）。
            AskAnswerReceipt.drop(rid) *>
            logger.info("feishu bridge: ask cancelled by keyword") *>
            reply(sessionId, WeixinAskLeg.CancelledLine)
        case Nil =>
          // 在册零问：取消关键字按聊天透传（B-2 既有裁定），路径与改前逐字节一致。
          logger.info("feishu bridge: inbound message routed") *>
            ctx.injectMessage(sessionId, text, in.senderId, originOf(in))
        case many =>
          logger.info(
            s"feishu bridge: cancel keyword ambiguous — ${many.size} open asks, refusing"
          ) *>
            reply(sessionId, WeixinAskLeg.cancelAmbiguousLine(many.size))
      end match
    }

  // ───────── feishu-inbound-image batch (2026-10-11): the image arm (intake 前置臂) ─────────

  /**
   * The IMAGE ARM: a `message_type=image` event fetches its bytes by the
   * message's own resource key through the [[fetchResource]] seam (production =
   * the bot credential face [[FeishuChannel.getInboundResource]] →
   * `im/v1/messages/:message_id/resources/:file_key?type=image`; the SecretsStore
   * storage structure is untouched — a read through [[FeishuCredentials]] only),
   * lands them under `<root>/uploads/<sessionId>/`, and injects the SAME one-line
   * form the weixin leg's media arm injects
   * ([[WeixinIlinkBridgePlugin.mediaLine]] — one authority, never a second
   * wording; the agent Reads the file itself, exactly like the weixin arm).
   *
   * 🔴 feishu-image-endpoint 批（2026-11-07）: the request carries the message id
   * and the resource type, because an inbound `image_key` is a key INTO a specific
   * message — the old key-only shape (`im/v1/images/:image_key`) downloads only
   * images the bot itself uploaded and answered `234001 Invalid request param` for
   * every user-sent photo (the author's report).
   *
   * Every failure has an HONEST session-visible face — the line names what
   * failed (including which download leg was ridden), the message id and the
   * truncated resource key — plus a WARN log line:
   *
   *   · no credential resolved  → 「渠道凭据未就绪」
   *   · no resource key on the wire → 「事件未携带 image_key」
   *   · the fetch failed         → 「下载失败（leg=… http=… code=… msg=…）」
   *   · over [[FeishuBridgePlugin.MaxInboundImageBytes]] → 「大小超限」，not landed
   *
   * The unrecognised-type placeholder is unreachable for image by construction
   * (the parse layer answers `None` for `image`): a failed download is never
   * silently swallowed, and never disguised as an unknown type.
   */
  private[social] def imageArm(ctx: BridgeContext, in: FeishuMessage.Inbound, sessionId: String): IO[Unit] =
    val inject: String => IO[Unit] = line => ctx.injectMessage(sessionId, line, in.senderId, originOf(in))
    val mid = in.messageId
    creds match
      case None =>
        logger.warn("feishu bridge: image not fetched — no credential resolved") *>
          inject("[图片未取得] 渠道凭据未就绪")
      case Some(c) =>
        FeishuBridgePlugin.resourceKeyOf(in.messageType, in.contentRaw) match
          case None =>
            logger.warn("feishu bridge: image carries no image_key — nothing to fetch") *>
              inject("[图片未取得] 事件未携带 image_key")
          case Some(key) =>
            val req = FeishuBridgePlugin.ResourceRequest(
              c.appId,
              c.appSecret,
              region,
              mid,
              key,
              FeishuBridgePlugin.resourceTypeOf(in.messageType)
            )
            fetchResource(req).flatMap {
              case Left(_) =>
                logger.warn("feishu bridge: image download failed") *>
                  inject("[图片未取得] 下载失败")
              case Right(bytes) =>
                if bytes.length.toLong > FeishuBridgePlugin.MaxInboundImageBytes then
                  logger.warn(
                    s"feishu bridge: image over the inbound cap " +
                      s"(${bytes.length} > ${FeishuBridgePlugin.MaxInboundImageBytes} bytes) — not landed"
                  ) *>
                    inject(
                      s"[图片未保存] 大小超限（${bytes.length} 字节 > 上限 ${FeishuBridgePlugin.MaxInboundImageBytes} 字节）"
                    )
                else
                  IO.blocking(FeishuBridgePlugin.landInboundImage(root, sessionId, mid, bytes)).flatMap { path =>
                    logger.info(s"feishu bridge: image landed (${bytes.length} bytes)") *>
                      inject(WeixinIlinkBridgePlugin.mediaLine(path.toString, Some("image"), None))
                  }
            }
    end match
  end imageArm

  // ───────── feishu-inbound-file 批（2026-11-30）: the file arm（intake 前置臂） ─────────

  /**
   * The FILE ARM: a `message_type=file` event fetches its bytes by the
   * message's own resource key through the SAME [[fetchResource]] seam the
   * image arm rides (production = the bot credential face
   * [[FeishuChannel.getInboundResource]] →
   * `im/v1/messages/:message_id/resources/:file_key?type=file` — the `type=file`
   * query value the seam already serves; [[FeishuChannel.ResourceKind]] had
   * mapped `file` since the feishu-image-endpoint batch, but the only caller was
   * inside [[imageArm]], structurally unreachable for a `file` message — the
   * 2026-11-30 09:17 incident: the event degraded to the
   * `[未识别的消息类型：file]` placeholder and NO download ever fired), lands
   * them under `<root>/uploads/<sessionId>/feishu-<messageId>-<清洗后原始文件名>`
   * （原始文件名来自事件 `file_name`，清洗见 [[FeishuBridgePlugin.sanitizeFileName]]，
   * 扩展名跟随原文件名——pptx/docx 的魔数是 ZIP，按字节猜扩展名必然撒谎），and
   * injects the SAME one-line form the image arm injects
   * ([[WeixinIlinkBridgePlugin.mediaLine]] with the original file name), through
   * the unified media seam ([[BridgeContext.injectMessageWithMedia]] — the
   * `(path, name, mime)` pointer rides the same registration/vision pipeline the
   * weixin leg uses; that seam's default degrade is exactly the plain media
   * line, so a spec context without the override sees the same wording).
   *
   * Every failure has the image arm's HONEST session-visible face — the line
   * NAMES the failure, and carries neither identifiers nor upstream text — plus
   * a WARN log line (no key, no content, no credential, no URL — the fetch
   * reason is upstream-derived, so it is dropped, never echoed):
   *
   *   · no credential resolved  → 「渠道凭据未就绪」
   *   · no resource key on the wire → 「事件未携带 file_key」
   *   · the fetch failed         → 「下载失败」
   *   · over [[FeishuBridgePlugin.MaxInboundFileBytes]] → 「大小超限」，not landed
   *
   * A failed download lands NOTHING (no half file). The unrecognised-type
   * placeholder is unreachable for file by construction (the parse layer answers
   * `None` for `file` since the feishu-inbound-file batch).
   */
  private[social] def fileArm(ctx: BridgeContext, in: FeishuMessage.Inbound, sessionId: String): IO[Unit] =
    val inject: String => IO[Unit] = line => ctx.injectMessage(sessionId, line, in.senderId, originOf(in))
    val mid = in.messageId
    creds match
      case None =>
        logger.warn("feishu bridge: file not fetched — no credential resolved") *>
          inject("[文件未取得] 渠道凭据未就绪")
      case Some(c) =>
        FeishuBridgePlugin.resourceKeyOf(in.messageType, in.contentRaw) match
          case None =>
            logger.warn("feishu bridge: file carries no file_key — nothing to fetch") *>
              inject("[文件未取得] 事件未携带 file_key")
          case Some(key) =>
            val name = FeishuBridgePlugin.fileNameOf(in.contentRaw)
            val req = FeishuBridgePlugin.ResourceRequest(
              c.appId,
              c.appSecret,
              region,
              mid,
              key,
              FeishuBridgePlugin.resourceTypeOf(in.messageType)
            )
            fetchResource(req).flatMap {
              case Left(_) =>
                logger.warn("feishu bridge: file download failed") *>
                  inject("[文件未取得] 下载失败")
              case Right(bytes) =>
                if bytes.length.toLong > FeishuBridgePlugin.MaxInboundFileBytes then
                  logger.warn(
                    s"feishu bridge: file over the inbound cap " +
                      s"(${bytes.length} > ${FeishuBridgePlugin.MaxInboundFileBytes} bytes) — not landed"
                  ) *>
                    inject(
                      s"[文件未保存] 大小超限（${bytes.length} 字节 > 上限 ${FeishuBridgePlugin.MaxInboundFileBytes} 字节）"
                    )
                else
                  IO.blocking(FeishuBridgePlugin.landInboundFile(root, sessionId, mid, name, bytes)).flatMap { path =>
                    logger.info(s"feishu bridge: file landed (${bytes.length} bytes)") *>
                      ctx.injectMessageWithMedia(
                        sessionId,
                        WeixinIlinkBridgePlugin.mediaLine(path.toString, Some("file"), name),
                        in.senderId,
                        originOf(in),
                        List(nebflow.bridge.BridgeAttachment(path.toString, name, None))
                      )
                  }
            }
    end match
  end fileArm

  /**
   * The bridge-side readable body: quote段 then body, in the composition order
   * the design card fixes (§10.4). The source-marker block is NOT prepended
   * here — that belongs to the unified injection point, which is the only place
   * that knows the channel identity.
   */
  private[social] def renderedBody(in: FeishuMessage.Inbound): Option[String] =
    InboundParse.compose(
      quote = InboundParse.quoteSection(in.quotedMessageId, quotedSender = None, quotedText = None),
      body = in.parsed
    )

  /**
   * The channel-agnostic origin descriptor this bridge contributes. The channel
   * id is the bridge's own stable name and the display name is the human label;
   * the chat is the conversation reference. Pure data — the template lives on
   * the channel-agnostic side ([[nebflow.bridge.BridgeOrigin]]).
   */
  private def originOf(in: FeishuMessage.Inbound): Option[nebflow.bridge.BridgeOrigin] =
    Some(
      nebflow.bridge.BridgeOrigin(
        channelId = FeishuBridgePlugin.Name,
        channelDisplay = FeishuBridgePlugin.ChannelDisplay,
        chatRef = Option(in.chatId).map(_.trim).filter(_.nonEmpty)
      )
    )

  /**
   * P1 auto-bind (feishu-bind batch, 2026-09-27): the first message from a
   * not-yet-bound chat binds that chat to the configured default session and
   * injects the message there — zero commands, the lightweight equivalent of a
   * /bind command for the single-user trust model (the 2026-09-27 diagnosis:
   * the repo had ZERO bindings, so even a correctly-connected bridge dropped
   * every first message). The binding persists through
   * [[BridgeContext.updateBridgeConfig]] (SessionMeta.bridges, key `feishu`)
   * carrying `source=auto` + `boundAt`, so the bindings face can tell
   * auto-bindings from manual ones and the mapping survives a restart. The
   * local routes table is updated in the same step so the turn in flight can
   * already be replied to. No default session configured ⇒ the pre-existing
   * behaviour, unchanged: drop + log.
   */
  private def autoBind(ctx: BridgeContext, in: FeishuMessage.Inbound): IO[Unit] =
    IO.blocking(targetSessionIdOpt.orElse(readDefaultSession(root))).flatMap {
      case Some(sessionId) =>
        val cfg = Json.obj(
          "chat_id" -> in.chatId.asJson,
          "source" -> "auto".asJson,
          "boundAt" -> System.currentTimeMillis().asJson
        )
        ctx.updateBridgeConfig(sessionId, name, Some(cfg)) *>
          routesRef.update(_ + (in.chatId -> sessionId)) *>
          logger.info("feishu bridge: chat auto-bound to default session") *>
          // feishu-inbound-image batch: the bind tail grew the image arm (the
          // weixin C4 form — a first image BINDS exactly like a first text, and
          // what gets injected is the landed-file media line, never a
          // placeholder, never silence).
          (renderedBody(in) match
            case Some(text) => ctx.injectMessage(sessionId, text, in.senderId, originOf(in))
            case None if in.messageType == "image" => imageArm(ctx, in, sessionId)
            // feishu-inbound-file 批：首件文件同权绑定（与上方图片批同形——
            // 首个文件也绑定、注入落盘媒体线，绝不静默消失）。
            case None if in.messageType == "file" => fileArm(ctx, in, sessionId)
            case None => IO.unit)
      case None =>
        logger.info("feishu bridge: no bound or default session — message dropped")
    }

  // ───────────────── panel probe face (feishu-bind batch, C1) ─────────────────
  /** Whether the long connection is currently up. */
  def connected: Boolean = listener.isDefined

  /**
   * The app_id the bridge ACTUALLY resolved and connected with, if any. This
   * is an identifier, not a credential (same face as the scan-bind done
   * payload) — the secret never leaves this class. This is the half of the
   * fingerprint verdict the stored config cannot answer.
   */
  def liveAppId: Option[String] = creds.map(_.appId)

  private def openListener(ctx: BridgeContext, c: FeishuCredentials.Credential, gen: Long): Unit =
    // askuser-remote P1: the callback credential pair rides the SAME
    // zero-leak resolution face; the VALUES go into the SDK builder only.
    val cb = resolveCallbackCreds()
    val l = new FeishuChannel.Listener(
      c.appId,
      c.appSecret,
      region = region,
      verificationToken = cb.verificationToken.getOrElse(""),
      encryptKey = cb.encryptKey.getOrElse(""),
      handler = in => runIntake(ctx, in, gen),
      cardHandler = a => runCardAction(ctx, a, gen)
    )
    val res = l.start()
    if res.ok then
      creds = Some(c)
      listener = Some(l)
      // (feishu-guard 批, #4023) 健康探测的零点：这条 ws 从此刻起被观察「有没有事件」。
      connUpSince = System.currentTimeMillis()
      // 社交出站 P0 批（2026-11-21）：原文是**裸** `logger.info(...)` ——
      // NebflowLogger.info 返回 IO[Unit]，本方法返回 Unit，返回的 IO 被直接
      // 丢弃、内层 logback 永不执行（死日志门禁「已知边界」里的 Unit 语境
      // 形态，同款病根）。结果：连接建立与否的事实从来没落过盘——「长连接
      // 到底连上没连上」在日志面全盲。*Sync 变体：在这里才有真实输出。
      logger.infoSync(
        s"feishu bridge: long connection up region=$region app=${FeishuCredentials.redacted(c.appId)}"
      )
    else
      l.stop() // a failed handshake still owns a socket attempt — never leak it
      // 同上：原文裸 warn，永不执行。握手失败 = 出站整腿不可用（注册但未连接）
      // ⇒ 按作者铁律②升级 ERROR，并把 SDK 给的 detail 带出来。
      logger.errorSync(
        s"feishu bridge: handshake failed — registered but unconnected region=$region " +
          s"detail=${Option(res.detail).getOrElse("")}"
      )
    end if

  end openListener

  // ───────────────────────────── routing ─────────────────────────────
  override def refreshRoutes: IO[Unit] =
    ctxRef.get.flatMap {
      case Some(ctx) => rebuildRoutes(ctx)
      case None => IO.unit
    }

  private[social] def rebuildRoutes(ctx: BridgeContext): IO[Unit] =
    ctx.listSessions.flatMap { metas =>
      val filtered = targetSessionIdOpt match
        case Some(targetSid) => metas.filter(_.id == targetSid)
        case None => metas
      val pairs = filtered.flatMap { s =>
        val bridgeObj =
          s.bridges
            .get(name)
            .orElse(if isDefaultBot then s.bridges.get(FeishuBridgePlugin.Name) else None)
        bridgeObj
          .flatMap(b => b.hcursor.downField("chat_id").as[String].toOption.map(_.trim).filter(_.nonEmpty))
          .map(_ -> s.id)
      }
      val bound = pairs.toMap // duplicate chat ids: last session wins
      val dupes = pairs.groupBy(_._1).count((_, v) => v.sizeIs > 1)
      val warn =
        if dupes > 0 then
          logger.warn(s"feishu bridge ($name): $dupes chat(s) bound to more than one session — the last binding wins")
        else IO.unit
      warn *> routesRef.set(bound) *>
        logger.info(s"feishu bridge ($name): routing table rebuilt — ${bound.size} chat(s) bound to sessions")
    }

  // ───────────────────────────── outbound ─────────────────────────────
  /**
   * The outbound decision (richcontent main-link batch, soc483).
   *
   * Three event kinds matter here, and they arrive as SEPARATE root events:
   *
   *   - `textDelta` — the turn's text, accumulated per session (unchanged);
   *   - `toolEnd`   — the ONLY root event that carries the tool `content`, and
   *     therefore the only place a rich product (a card payload or an artifact
   *     path) can be observed. A rich product is remembered for the turn; any
   *     other tool result leaves the memory as it was;
   *   - `done`      — the turn closed. With a rich product remembered, the reply
   *     goes down the rich leg ([[RichKind.of]] classification → the injected
   *     [[RichFeishuAdapter]], which plans/renders/delivers and degrades to text
   *     on every failure). With none, the reply is the accumulated text, through
   *     the EXISTING [[reply]] path, byte-for-byte as before.
   *
   * 🔴 The rich leg is ADDITIVE by construction: it never suppresses the text
   * reply (the accumulated text is still sent), and the no-product path never
   * touches the rich code at all. `interrupted` / `retryStatus` clear both the
   * buffer and the rich memory (a torn turn is never a reply).
   *
   * 逐段即时推送批（2026-10-10）：`toolStart` / `roundComplete` 不再是无名
   * 直落臂——它们正是桌面端一个文本段提交（一条气泡）的边界
   * （[[nebflow.gateway.SessionRecorder]] 同点 flush textBuf），渠道腿接同一
   * 源：边界即把该会话缓冲段作为一条独立消息推出（[[flushSegment]]，节流队列
   * 后台跑）。`done` 由此只补发最后一段尾巴——整轮聚合重发取消（去重本体），
   * rich 腿进同一队列、排在尾段之前（媒体先行、正文殿后保持）。
   */
  def onAgentEvent(sessionId: String, event: Json): IO[Unit] =
    IO.blocking(roleAllows).flatMap {
      case false => IO.unit
      case true =>
        // (demotion-boundary batch) true-arm entry under the in-flight drain —
        // the buffering/pacer-enqueue act is part of the turn the drain owes.
        if !armEnter() then IO.unit
        else onAgentEventWhenAllowed(sessionId, event).guarantee(IO(armExit()))
    }

  private def onAgentEventWhenAllowed(sessionId: String, event: Json): IO[Unit] =
    if targetSessionIdOpt.exists(_ != sessionId) then IO.unit
    else onAgentEventForTarget(sessionId, event)

  private def onAgentEventForTarget(sessionId: String, event: Json): IO[Unit] =
    val c = event.hcursor
    val rememberSource =
      c.downField("isRoot")
        .as[Boolean]
        .toOption
        .fold(IO.unit)(root =>
          sourceRootRef.update(m => if m.get(sessionId).contains(root) then m else m.updated(sessionId, root))
        )
    rememberSource *> (c.downField("type").as[String].getOrElse("") match
      case "textDelta" =>
        c.downField("delta").as[String].getOrElse("") match
          case "" => IO.unit
          case delta =>
            pendingRef.update(m => m.updated(sessionId, m.getOrElse(sessionId, "") + delta)) *>
              // 轮尾静默丢失面的记账（见 [[turnTextRef]]）：本轮有没有过文本。
              turnTextRef.update(m => m.updated(sessionId, m.getOrElse(sessionId, 0) + delta.length))
      case "toolEnd" =>
        // A tool result is only a rich product when it was NOT an error; an
        // errored tool's content is an error string, never an artifact.
        if c.downField("isError").as[Boolean].getOrElse(false) then IO.unit
        else
          RichProduct.of(
            content = c.downField("content").as[String].getOrElse(""),
            input = c.downField("input").focus,
            label = c.downField("label").as[String].getOrElse(""),
            documentExtensions = documentExtensions
          ) match
            case None => IO.unit
            // pop multi-group fix: APPEND — one turn may carry several Pop 组卡,
            // and every one of them is delivered (the old single-slot memory
            // let a later Pop silently replace an earlier group on the wire).
            case Some(rich) =>
              richRef.update(m => m.updated(sessionId, m.getOrElse(sessionId, Nil) :+ rich))
      case "done" =>
        (
          pendingRef.modify { m => (m - sessionId, m.getOrElse(sessionId, "")) },
          richRef.modify { m => (m - sessionId, m.getOrElse(sessionId, Nil)) }
        ).tupled.flatMap { case (text, richs) =>
          // One pacer slot for the WHOLE rich leg: every remembered 组卡 is
          // delivered inside it, group order = toolEnd order, items in payload
          // order — then the text tail. Media first, 正文殿后 is preserved.
          val richLeg = richs match
            case Nil => IO.unit
            case rs => pacer.enqueue(deliverRichAll(sessionId, rs))
          // output 块纪律渠道接线批（2026-11-01，作者令「飞书端收到的消息也要
          // 做 output 块剥离，只显示 output 块内部的内容」）：轮尾只吃单一提取
          // 源 [[OutputBlock.extractGated]]（output-block-gate 批起闸感知——闸开
          // =提取，闸关=原文直通）的块内拼接——块外叙述不出站；无块/散标签
          // 轮 ⇒ 无可投递文本，文字腿熄灭（**不回退成发全文**）。
          isRootSource(sessionId).flatMap { root =>
            val verdict = OutputBlock.extractGated(text, root)
            val tail = verdict match
              case OutputBlock.Extracted(inner) => inner
              case _ => ""
            val textLeg =
              if tail.trim.isEmpty then IO.unit
              else markTurnOutbound(sessionId) *> pacer.enqueue(reply(sessionId, tail))
            // 轮尾静默丢失面（社交出站 P0 批 2026-11-21）：本轮**有过文本**却
            // 一次出站都没发起 ⇒ 被 `<report>` 块闸整条吃掉。线上行为不变
            // （不回退成发全文），但这条丢失必须落 ERROR + 面板 strike——否则
            // 就是作者实证的「等了一小时，引擎日志零出站零报错」。
            //
            // 空块（`<report></report>`）不算丢失：那是作者自己的选择（控制台
            // 同样什么都不渲染），报 ERROR 只是噪音。
            val lossFace =
              turnTextRef.getAndUpdate(_ - sessionId).flatMap { chars =>
                turnOutboundRef.getAndUpdate(_ - sessionId).flatMap { sent =>
                  val had = chars.getOrElse(sessionId, 0)
                  if !root || had <= 0 || sent.contains(sessionId) then IO.unit
                  else
                    verdict match
                      case OutputBlock.Extracted(_) => IO.unit // 空块 ⇒ 无话可说，不是丢失
                      case v => noteTurnSuppressed(sessionId, v, had)
                }
              }
            richLeg *> textLeg *> lossFace
          }
        }
      // 逐段即时批：分段提交边界——缓冲段即推即清（空段不推），后台排队不
      // 阻塞流式事件面。
      case "toolStart" | "roundComplete" => flushSegment(sessionId)
      // A retried or interrupted turn re-streams its text; the partial buffer
      // must never flush as a duplicated/garbled reply.
      case "interrupted" | "retryStatus" =>
        pendingRef.update(_ - sessionId) *> richRef.update(_ - sessionId) *>
          turnTextRef.update(_ - sessionId) *> turnOutboundRef.update(_ - sessionId)
      // askuser-remote P1 (L0, D-2 拍板: each bridge grows its own branch —
      // no second mechanism). The frame reached this bridge already (hub
      // render → rootWsSend → wsHub broadcast); it simply had no arm before.
      case "askUser" => onAskUserFrame(sessionId, c)
      case "askPermission" => onPermissionFrame(sessionId, c, nebflow.actor.InteractionKind.Permission)
      case "mcpPermission" => onPermissionFrame(sessionId, c, nebflow.actor.InteractionKind.McpPermission)
      case "askUserClosed" =>
        // 撤卡/台账清除 (P1 form): the hub slot is gone (withdraw / cleanup /
        // restart), so the routing cache entry dies with it. A later click on
        // the stale card then reads "no open prompt" → 「已失效」 — the 30-day
        // / zombie closure the design pins, with zero extra API calls (a
        // PATCH-based disable is a P2 candidate, not taken here).
        val rid = c.downField("requestId").as[String].toOption.map(_.trim).filter(_.nonEmpty)
        rid.fold(IO.unit)(r => askChatRef.update(_ - r) *> permissionRoutes.update(_ - r))
      case _ => IO.unit)
  end onAgentEventForTarget

  private[social] def onPermissionFrame(
    sessionId: String,
    c: io.circe.HCursor,
    kind: nebflow.actor.InteractionKind
  ): IO[Unit] =
    (allowedRef.get, routesRef.get).tupled.flatMap { (allowed, routes) =>
      val rid = c.downField("requestId").as[String].toOption.map(_.trim).filter(_.nonEmpty)
      val chat = routes.collectFirst { case (id, sid) if sid == sessionId => id }
      (allowed.filter(_.trim.nonEmpty), rid, chat, creds) match
        case (Nil, _, _, _) => logger.warn("feishu bridge: remote permission disabled: empty approver allowlist")
        case (_, Some(id), Some(cid), Some(cr)) =>
          sendCard(cr.appId, cr.appSecret, region, cid, FeishuPermissionCard.card(id)).flatMap { result =>
            result.messageId.filter(_ => result.ok).filter(_.nonEmpty) match
              case Some(mid) => permissionRoutes.update(_ + (id -> PermissionRoute(sessionId, kind, cid, mid)))
              case None => logger.warn("feishu bridge: permission card delivery not confirmed")
          }
        case _ => IO.unit
    }

  private def permissionAction(ctx: BridgeContext, a: FeishuChannel.CardAction): IO[FeishuChannel.CardActionResponse] =
    val c = a.value.hcursor
    val id = c.downField("requestId").as[String].toOption.filter(_.nonEmpty)
    val decision = c.downField("decision").as[String].toOption.flatMap {
      case "allow" => Some(true)
      case "deny" => Some(false)
      case _ => None
    }
    val refused = FeishuChannel.CardActionResponse(Some("审批不可用或已失效"), None)
    (allowedRef.get, permissionRoutes.get, routesRef.get).tupled.flatMap { (allowed, bindings, routes) =>
      (id, decision, a.openId, a.chatId, a.messageId) match
        case (Some(rid), Some(approved), Some(operator), Some(chat), Some(message))
            if allowed.exists(x => x.nonEmpty && x == operator) =>
          bindings.get(rid) match
            case Some(binding)
                if binding.chat == chat && binding.message == message && routes.get(chat).contains(binding.root) =>
              ctx.decidePermission(rid, binding.root, binding.kind, approved).attempt.flatMap {
                case Right(true) =>
                  permissionRoutes
                    .update(_ - rid)
                    .as(FeishuChannel.CardActionResponse(None, Some(FeishuPermissionCard.card(rid, Some(approved)))))
                case _ => IO.pure(refused)
              }
            case _ => IO.pure(refused)
        case _ => IO.pure(refused)
    }
  end permissionAction

  // ───────────── askuser-remote P1: the askUser frame leg ─────────────

  /**
   * The outbound ask leg: hub `askUser` frame → flatten (D-1) → attachments
   * ride the MEDIA leg FIRST (askuser-media-split batch: 媒体先单独发出，卡片
   * 只带问题) → render → send. Degradations, in the frozen chain's order: a
   * question needing a local-panel affordance sends the NUMBERED TEXT card
   * instead (LocalOnly); a card the transport rejects sends the numbered text
   * card instead (SendRejected); a session with no feishu binding has no
   * addressee and the frame passes through untouched (the text leg's own
   * rule). Attachments the media leg did NOT deliver keep their 附件路径
   * lines in the card / degrade text.
   */
  private[social] def onAskUserFrame(sessionId: String, c: io.circe.HCursor): IO[Unit] =
    routesRef.get.flatMap { routes =>
      routes.collectFirst { case (chatId, sid) if sid == sessionId => chatId } match
        case None => IO.unit // not a feishu-bound session — other events simply pass through
        case Some(chatId) =>
          val requestId = c.downField("requestId").as[String].toOption.map(_.trim).filter(_.nonEmpty)
          val items = c.downField("items").as[List[Json]].toOption.getOrElse(Nil)
          val attachments =
            c.downField("attachments").as[List[String]].toOption.getOrElse(Nil).map(_.trim).filter(_.nonEmpty)
          // answer-landing 实施批（表1 ★）：卡头批名 = 提问载荷归因（project 优先，
          // 回落 nodeName）；文本降级形态同款（静态卡不动——按钮按 rid 消歧不受影响）。
          val batch =
            c.downField("project")
              .as[String]
              .toOption
              .map(_.trim)
              .filter(_.nonEmpty)
              .orElse(c.downField("nodeName").as[String].toOption.map(_.trim).filter(_.nonEmpty))
              .getOrElse("")
          val allViews = AskPromptCodec.viewsFromItemsJson(items)
          (requestId, allViews) match
            case (None, _) =>
              logger.warn(
                s"feishu bridge: askUser frame without requestId — dropped (no answer could ever be routed)"
              )
            case (_, Nil) =>
              logger.warn(s"feishu bridge: askUser frame without a usable question — dropped")
            case (Some(rid), views) =>
              // D-1 拍板: flatten ONCE — one AskUser = one question set sent in
              // one pass; a question whose dependsOn cannot name a surviving
              // sibling is not sent. Answer slots stay aligned with the FULL
              // original set via the FlatSet (the callback side flattens the
              // SAME frame items the same way, so the indices always agree).
              val flat = AskPromptCodec.flatten(views)
              askChatRef.update(_ + (rid -> chatId)).flatMap { _ =>
                creds match
                  case None =>
                    logger.warn("feishu bridge: ask card dropped — no credential resolved")
                  case Some(cr) =>
                    deliverAskMedia(cr, chatId, attachments).flatMap { undelivered =>
                      if FeishuAskCard.needsTextFallback(flat.views) then
                        sendTextFallback(
                          cr,
                          chatId,
                          flat.views,
                          FeishuAskCard.fallbackReason(PromptFallback.LocalOnly(localOnlyReason(flat.views))),
                          undelivered,
                          batch = batch
                        )
                      else sendAskCards(cr, chatId, rid, flat.views, undelivered, batch = batch)
                    }
              }
          end match
    }

  /**
   * WHICH local affordance forced the text fallback — the fact, named (S-5
   * interpolates it; the tokens are the field names, not new copy).
   */
  private def localOnlyReason(views: List[PromptView]): String =
    val reasons = List.newBuilder[String]
    if views.exists(_.dirPicker) then reasons += "dirPicker"
    if views.exists(_.canvas.nonEmpty) then reasons += "canvas"
    if views.exists(_.options.exists(_.hasPreview)) then reasons += "preview"
    reasons.result().mkString("/")

  /**
   * The card send leg (A-3: static 1.0 two-button cards) with the
   * SendRejected fallback: every card goes through the interactive seam; if
   * the transport rejected ALL of them, the whole set degrades to ONE
   * numbered text card. A partial failure (some cards out, some rejected) is
   * logged — the answers that DO arrive still route, and a second full text
   * card would duplicate the questions the user can already see.
   */
  private def sendAskCards(
    cr: FeishuCredentials.Credential,
    chatId: String,
    rid: String,
    views: List[PromptView],
    attachments: List[String],
    batch: String = ""
  ): IO[Unit] =
    val cards = FeishuAskCard.renderFull(views, rid, attachments)
    cards
      .foldLeft(IO.pure(List.empty[FeishuChannel.SendResult])) { (acc, card) =>
        acc.flatMap(rs => sendCard(cr.appId, cr.appSecret, region, chatId, card).map(rs :+ _))
      }
      .flatMap { results =>
        val rejected = results.count(!_.ok)
        if rejected == 0 then logger.info(s"feishu bridge: ask card(s) delivered (cards=${results.size})")
        else if rejected == results.size then
          sendTextFallback(
            cr,
            chatId,
            views,
            FeishuAskCard.fallbackReason(PromptFallback.SendRejected(results.head.code, "远端拒绝")),
            batch = batch
          )
        else
          logger.warn(
            s"feishu bridge: ask cards PARTIALLY delivered " +
              s"(ok=${results.size - rejected} rejected=$rejected) — no duplicate text card sent"
          )
        end if
      }

  end sendAskCards

  /**
   * The ask-attachment MEDIA leg (askuser-media-split batch): each attachment
   * is classified through the SAME authority the rich leg uses
   * ([[RichKind.of]]) and delivered through the SAME injected adapter face
   * ([[buildRichAdapter]] — image/file upload+send with the adapter's own
   * fail-closed degrades). Returns the UNDELIVERED paths: a path missing on
   * disk, of no carriable kind, or whose delivery failed keeps its 附件路径
   * line in the card / degrade text — the line is the visible fallback, no
   * extra notice is sent on top of it. Sequential in list order; the tool
   * schema caps the list at 9.
   */
  private def deliverAskMedia(
    cr: FeishuCredentials.Credential,
    chatId: String,
    attachments: List[String]
  ): IO[List[String]] =
    val adapter = buildRichAdapter(cr, region, chatId)
    attachments.foldLeft(IO.pure(List.empty[String])) { (acc, raw) =>
      acc.flatMap { failed =>
        val p = raw.trim
        val path = Try(os.Path(p, os.pwd)).toOption
        val exists = path.exists(os.isFile)
        RichKind.of(content = "", path = Some(p), exists = exists, documentExtensions = documentExtensions) match
          case RichKind.Image | RichKind.Document =>
            adapter
              .deliver(
                RichKind.of(content = "", path = Some(p), exists = exists, documentExtensions = documentExtensions),
                path
              )
              .flatMap { results =>
                // "delivered" means the MEDIA call carried it (upload+send) — a
                // degrade TEXT result (size gate / channel refusal) does not
                // count: the path line must stay so the recipient can reach the
                // file some other way.
                val delivered = results.exists(r =>
                  r.ok && (r.call match
                    case RichCall.SendText(_) => false
                    case _ => true)
                )
                if delivered then IO(failed)
                else
                  logger
                    .warn(
                      s"feishu bridge: ask attachment media leg did not deliver (${results.count(_.ok)}/${results.size} calls ok) — keeping the path line"
                    )
                    .as(failed :+ p)
              }
          case RichKind.Unknown(reason) =>
            logger
              .warn(
                "feishu bridge: ask attachment not carriable by the media leg — keeping the path line"
              )
              .as(failed :+ p)
          case other =>
            // Card cannot occur on an ask attachment (the classification reads
            // an empty content here) — this arm is the total-function backstop.
            logger
              .warn(
                "feishu bridge: ask attachment not delivered — keeping the path line"
              )
              .as(failed :+ p)
        end match
      }
    }

  end deliverAskMedia

  /**
   * The text fallback leg (S-5/S-6 frozen copy, the same slot machinery).
   * `attachments` carries the UNDELIVERED paths only (media-split contract);
   * `Nil` keeps every pre-P1 render byte-identical.
   *
   * answer-landing 实施批（映射规则推荐表 表1 ★）：`batch` 非空 ⇒ 卡头前置一行
   * 批名标注（`AskPromptCodec.batchHeaderLine` 单一来源模板，微信文本卡同款）；
   * 空 ⇒ 与改前逐字节一致。
   */
  private def sendTextFallback(
    cr: FeishuCredentials.Credential,
    chatId: String,
    views: List[PromptView],
    reason: String,
    attachments: List[String] = Nil,
    batch: String = ""
  ): IO[Unit] =
    val header = nebflow.social.outbound.AskPromptCodec.batchHeaderLine(batch)
    val body =
      (if header.isEmpty then "" else header + "\n") +
        FeishuAskCard.renderText(views, reason, attachments)
    send(cr.appId, cr.appSecret, region, chatId, body).flatMap { res =>
      if res.ok then logger.info("feishu bridge: ask TEXT fallback delivered")
      else logger.warn(s"feishu bridge: ask TEXT fallback rejected too code=${res.code}")
    }
  end sendTextFallback

  // ───────────── askuser-remote P1: the card.action.trigger leg ─────────────

  /**
   * The SDK-thread boundary — the intake shape ([[runIntake]]): the card
   * callback handler runs on the SDK's dispatch thread and must answer the
   * response synchronously (the 3-second window), so the whole chain runs
   * through one `unsafeRunSync` here, error-contained upstream by
   * [[FeishuChannel]]'s dispatcher.
   */
  private def runCardAction(
    ctx: BridgeContext,
    a: FeishuChannel.CardAction,
    gen: Long
  ): FeishuChannel.CardActionResponse =
    if stopped.get() || generation.get() != gen || !InstanceRoleStore.allowsSocialChannels(root, readBinding) then
      logger.infoSync("feishu bridge: late/demoted card callback dropped")
      FeishuChannel.CardActionResponse(toast = Some(FeishuAskCard.ToastCannotHandle), card = None)
    else handleCardAction(ctx, a).unsafeRunSync()

  /**
   * The callback chain (A-4/A-5 拍板): allowlist gate → hub snapshot (the
   * open-ask AUTHORITY — no second ledger) → [[FeishuAskCard.parse]] →
   * answers → `forwardInteractionAnswer` (the bridge answer leg) → the A4
   * updated card in the response. Every refusal is a NAMED toast (S-7/8/9),
   * never silence.
   */
  private[social] def handleCardAction(
    ctx: BridgeContext,
    a: FeishuChannel.CardAction
  ): IO[FeishuChannel.CardActionResponse] =
    IO.blocking(roleAllows).flatMap {
      case false =>
        IO.pure(FeishuChannel.CardActionResponse(toast = Some(FeishuAskCard.ToastCannotHandle), card = None))
      case true =>
        // (demotion-boundary batch) true-arm entry under the in-flight drain.
        if !armEnter() then
          IO.pure(FeishuChannel.CardActionResponse(toast = Some(FeishuAskCard.ToastCannotHandle), card = None))
        else
          (
            if a.value.hcursor.downField("nf").as[String].toOption.contains(FeishuPermissionCard.namespace) then
              permissionAction(ctx, a)
            else handleAskCardAction(ctx, a)
          ).guarantee(IO(armExit()))
    }

  private def handleAskCardAction(
    ctx: BridgeContext,
    a: FeishuChannel.CardAction
  ): IO[FeishuChannel.CardActionResponse] =
    val refuse: String => IO[FeishuChannel.CardActionResponse] =
      toast => IO.pure(FeishuChannel.CardActionResponse(toast = Some(toast), card = None))
    allowedRef.get.flatMap { allowed =>
      val gateOpen = allowed.isEmpty || a.openId.exists(allowed.contains)
      if !gateOpen then
        // Fail-closed, same judge as the text intake: a click from a sender we
        // cannot place on the member list is refused (and logged), never answered.
        logger.warn(
          "feishu bridge: card click refused — not on the member allowlist"
        ) *>
          refuse(FeishuAskCard.ToastCannotHandle)
      else
        ctx.listPendingAsks.flatMap { frames =>
          val byRid = frames.flatMap(f => f.hcursor.downField("requestId").as[String].toOption.map(_ -> f)).toMap
          val known = byRid.keySet
          val ridRaw =
            a.value.hcursor.downField(FeishuAskCard.PayloadRequestId).as[String].toOption.map(_.trim).filter(_.nonEmpty)
          askChatRef.get.flatMap { cache =>
            val expected = ridRaw.flatMap(cache.get)
            FeishuAskCard.parse(
              a.value,
              knownRequestIds = known,
              expectedChatId = expected,
              callbackChatId = a.chatId,
              alreadyAnswered = Set.empty
            ) match
              case Left(reject) =>
                // chat-mismatch / expired / duplicate / malformed — each its own toast.
                logger.info("feishu bridge: card click refused") *>
                  refuse(FeishuAskCard.toastFor(reject))
              case Right(action) =>
                val rid = ridRaw.getOrElse("")
                byRid.get(rid) match
                  case None =>
                    // parse accepted the rid (it was in the snapshot) — this arm is
                    // belt-and-braces against a torn frame.
                    refuse(FeishuAskCard.ToastExpired)
                  case Some(frame) =>
                    answerFromFrame(ctx, frame, rid, action, a).flatMap {
                      case None => refuse(FeishuAskCard.ToastCannotHandle)
                      case Some(cardBody) =>
                        // The click's chat re-pins the cache when a restart had
                        // emptied it (documented degrade: first click after a
                        // restart pins the chat; the allowlist gate still ruled it).
                        a.chatId
                          .traverse_(cid => askChatRef.update(_.updated(rid, cid)))
                          .as(FeishuChannel.CardActionResponse(toast = None, card = Some(cardBody)))
                    }
                end match
            end match
          }
        }
      end if
    }

  end handleAskCardAction

  /**
   * The happy path: frame items → the SAME flatten as the send leg → slots →
   * forward → A4 answered card. `None` = the frame could not be re-reduced
   * (items mutated under us — refuse rather than guess).
   */
  private def answerFromFrame(
    ctx: BridgeContext,
    frame: Json,
    rid: String,
    action: PromptAction,
    a: FeishuChannel.CardAction
  ): IO[Option[String]] =
    val rootSid = frame.hcursor.downField("sessionId").as[String].toOption.map(_.trim).filter(_.nonEmpty).getOrElse("")
    val items = frame.hcursor.downField("items").as[List[Json]].toOption.getOrElse(Nil)
    val attachments =
      frame.hcursor.downField("attachments").as[List[String]].toOption.getOrElse(Nil).map(_.trim).filter(_.nonEmpty)
    val flat = AskPromptCodec.flatten(AskPromptCodec.viewsFromItemsJson(items))
    if flat.views.isEmpty || rootSid.isEmpty then IO.pure(None)
    else
      AskPromptCodec.validate(flat.views, List(action)) match
        case Left(why) =>
          logger.warn("feishu bridge: card click produced an invalid action — refused") *> IO.pure(None)
        case Right(_) =>
          val kept = AskPromptCodec.answers(flat.views, List(action))
          val answers = flat.expandAnswerSlots(kept)
          val display = action match
            case PromptAction.Pick(qi, oi) =>
              flat.views
                .find(_.idx == qi)
                .flatMap(_.options.lift(oi))
                .map(_.label)
                .getOrElse(FeishuAskCard.OtherCopy)
            case PromptAction.Other(_, text) =>
              if text.isEmpty then FeishuAskCard.OtherCopy else text
          // answer-landing 实施批：回执反向通道登记（文本腿同款；卡片点击腿同一
          // requestId 键——后登记覆盖前登记，幂等）。
          AskAnswerReceipt.record(
            rid,
            AskAnswerReceipt.Entry(
              channel = Name,
              routeKey = rootSid,
              send = line => reply(rootSid, line)
            )
          ) *>
            ctx.forwardInteractionAnswer(rid, rootSid, Json.obj("answers" -> answers.asJson)) *>
            logger.info(s"feishu bridge: card answer forwarded answers=${answers.size}") *>
            IO.pure(
              Some(
                FeishuAskCard.answeredCard(
                  flat.views,
                  rid,
                  Map(action match
                    case PromptAction.Pick(qi, _) => qi -> display
                    case PromptAction.Other(qi, _) => qi -> display),
                  attachments
                )
              )
            )

    end if

  end answerFromFrame

  /**
   * The rich leg: classify the remembered product and deliver it through the
   * injected adapter, degrading to text on every failure (the adapter's own
   * contract — see [[RichFeishuAdapter.deliver]]).
   *
   * Batch carrying (pop batch-media fix, 2026-10-08): a Pop of N artifacts is
   * remembered as N media items, and this leg delivers ALL of them, in list
   * order, each through the SAME classify → adapter face the single-product
   * read used. The per-item failure contract is the adapter's own (a refused
   * upload / oversize file / unknown kind becomes that item's visible degrade
   * line) — the loop moves on to the next item regardless, so ONE bad artifact
   * degrades on its own and never swallows the rest of the batch.
   *
   * 🔴 pop multi-group fix (2026-10-09): the per-item loop is now ALSO
   * raise-contained at this layer — an unexpected throw inside one item's
   * delivery (e.g. a filesystem error surfacing from the size gate's blocking
   * read) degrades THAT item to one visible `[未送达]` line through the bridge's
   * own text seam and the loop moves on. Before this, a raise escaped the fold,
   * killed the remaining items AND the text leg behind them
   * (`richLeg *> textLeg`) — one bad item silenced the whole turn tail.
   *
   * A CARD product is the `content` itself (no per-item media): delivered once,
   * exactly as the main-link batch shipped.
   *
   * 🔴 Zero-secret: the credential is resolved ONLY here, through the existing
   * [[FeishuCredentials.resolve]] path the text leg already uses, and is handed
   * straight to the adapter factory. It is never logged, echoed, or stored.
   */
  private[social] def deliverRich(sessionId: String, rich: RichProduct): IO[Unit] =
    routesRef.get.flatMap { routes =>
      routes.collectFirst { case (chatId, sid) if sid == sessionId => chatId } match
        case None => IO.unit // not a feishu-bound session — pass through, exactly as the text leg does
        case Some(chatId) =>
          creds match
            case None =>
              // 直落 IO（IO[IO[Unit]] 死日志修正，同 reply 腿）。
              logger.warn("feishu bridge: rich reply dropped — no credential resolved")
            case Some(c) =>
              val adapter = buildRichAdapter(c, region, chatId)
              // 🔴 The adapter is called for EVERY classified item, `Unknown`
              // included: something WAS observed as a product this turn, so the
              // recipient must be told what happened to it（文件类 md/html →
              // 单张长图 PNG + 原件路径伴行注、去重防轰炸；转不动 → `[未转图]`
              // 文本卡 / `[未送达]` 友好一行 —— pop-social-files batch
              // 2026-10-20 作者令，接管 social-webshot 的 2026-10-09 面，
              // 机制词汇只进日志）— a silent return here would be
              // exactly the drop this batch forbids.
              // 🔴 pop multi-group fix: one item's RAISE is contained to that
              // item (visible line + WARN), the remaining items keep going.
              def deliverOne(p: os.Path): IO[List[nebflow.social.outbound.RichCallResult]] =
                val kind = RichKind.of(
                  content = "",
                  path = Some(p.toString),
                  exists = Try(os.isFile(p)).getOrElse(false),
                  documentExtensions = documentExtensions
                )
                adapter
                  .deliver(kind, Some(p), "")
                  .handleErrorWith { e =>
                    val line =
                      s"[未送达] ${p.last} — 这一项发送时出现异常，其余内容照常（原件在桌面端：$p）"
                    logger.warn(
                      s"feishu bridge: rich item delivery raised (${e.getClass.getSimpleName}) — degrading to a visible line"
                    ) *> sendVisibleLine(sessionId, c, chatId, line)
                      .as(
                        List(
                          nebflow.social.outbound.RichLedger.of(
                            nebflow.social.outbound.RichCall.SendText(line),
                            ok = false,
                            -1,
                            None,
                            s"item delivery raised: ${e.getClass.getSimpleName}"
                          )
                        )
                      )
                  }
              end deliverOne
              val legs =
                if RichKind.isCardContent(rich.content) then
                  adapter
                    .deliver(RichKind.Card, None, rich.content)
                    .handleErrorWith(e =>
                      // 直落 IO 语法（同 weixin 腿的 IO[IO[Unit]] 死日志修正）：
                      // `IO(logger.warn(...))` 的内层永不执行。
                      logger
                        .warn(
                          s"feishu bridge: rich card delivery raised (${e.getClass.getSimpleName})"
                        )
                        .as(Nil)
                    )
                else
                  rich.media.foldLeft(IO.pure(List.empty[nebflow.social.outbound.RichCallResult])) { (acc, p) =>
                    acc.flatMap(rs => deliverOne(p).map(rs ++ _))
                  }
              legs.flatMap { results =>
                if results.isEmpty then
                  logger.warn(
                    "feishu bridge: rich reply carried no deliverable media this time " +
                      "(convertible md/html items may have been suppressed as same-bytes duplicates) — " +
                      "the text reply carries the turn"
                  )
                else
                  val failed = results.count(!_.ok)
                  logger.info(
                    s"feishu bridge: rich reply items=${rich.media.size} " +
                      s"calls=${results.size} failed=$failed"
                  )
              }
    }

  /**
   * pop multi-group fix (2026-10-09): deliver EVERY 组卡 the turn remembered,
   * in toolEnd order — one pacer slot for the whole list, so the text tail
   * still follows all media. Group boundaries stay visible in the per-group
   * logs of [[deliverRich]]; a raise inside one group is contained by that
   * group's own per-item guards, never by re-raising here.
   */
  private def deliverRichAll(sessionId: String, richs: List[RichProduct]): IO[Unit] =
    IO.blocking(roleAllows).flatMap {
      case false => IO.unit
      case true =>
        // (demotion-boundary batch) true-arm entry under the in-flight drain.
        if !armEnter() then IO.unit
        else
          richs
            .foldLeft(IO.unit)((acc, rich) => acc *> deliverRich(sessionId, rich))
            .guarantee(IO(armExit()))
    }

  /**
   * pop multi-group fix: the raise-containment degrade face — one visible line
   * through the SAME text seam [[reply]] uses (zero-secret: the credential only
   * reaches the seam). Contained: a failing notice degrades to a WARN.
   */
  private def sendVisibleLine(
    sessionId: String,
    c: FeishuCredentials.Credential,
    chatId: String,
    line: String
  ): IO[Unit] =
    send(c.appId, c.appSecret, region, chatId, line).flatMap { res =>
      if res.ok then IO.unit
      // 社交出站 P0 批（2026-11-21）：降级提示本身也是一次出站发送，失败同样
      // 绝不静默——按作者铁律②落 ERROR（带渠道/to/code），并记健康 strike。
      else noteOutboundFailure(sessionId, chatId, res.code, "rich-degrade-line-rejected", 1)
    }

  /**
   * 逐段即时推送批：把该会话当前缓冲的文本段作为一条独立渠道消息推出。
   * 空段（纯工具过程、无正文）不推；推送经 [[pacer]] 排队（段间 ≥1s 按序发）
   * 且 `.start` 后台跑——绝不阻塞流式事件面（wsHub 广播监听是内联执行）。
   *
   * output 块纪律渠道接线批（2026-11-01）：段文本先过单一提取源
   * [[OutputBlock.extractGated]]（闸感知；闸关 = 原文直通，HOLD 旁路）——
   * Extracted ⇒ 只推块内拼接（块外叙述不出站，空块
   * 消费不推）；NoBlocks ⇒ 消费不推（整段无块 ⇒ 无可投递文本，**不回退成发
   * 全文**）；Unbalanced（`<output>` 开而未闭的流式中间态/散标签）⇒ **HOLD**：
   * 不消费不推——块可能在后续 delta 里闭合成形，此刻弹出即永远丢失（控制台
   * 流式纪律「不炸不吞」的渠道面）。判定在 modify 内原子完成。微信腿同款
   * 语义，同一实现源。
   */
  private def flushSegment(sessionId: String): IO[Unit] =
    isRootSource(sessionId).flatMap(root =>
      pendingRef.modify { m =>
        val text = m.getOrElse(sessionId, "")
        OutputBlock.extractGated(text, root) match
          case OutputBlock.Unbalanced => (m, IO.unit)
          case OutputBlock.NoBlocks => (m - sessionId, IO.unit)
          case OutputBlock.Extracted(inner) =>
            (
              m - sessionId,
              if inner.trim.isEmpty then IO.unit
              else markTurnOutbound(sessionId) *> pacer.enqueueAsync(reply(sessionId, inner, isSegment = true))
            )
      }.flatten
    )

  /**
   * 逐段即时推送批：段级失败的「注明」腿——失败的段不补发（超时可能已送达，
   * WeixinOutbound 的重发边界同源），也不静默：一条一行提示经同一队列按序
   * 出网。同一会话连续失败只注明一次（[[segmentFailNoted]] 闸），任一次发送
   * 成功即复位。提示必在其主题段（失败那条）的发送尝试之后；它从失败段的
   * 后台 runner 里注册，相对其后注册段的插队位置不保证（失败检测是异步的）。
   * 提示自身走 `isSegment = false` 的 [[reply]]：再失败只有 WARN，无提示链
   * 级联。
   */
  private def noteSegmentFailure(sessionId: String, line: String): IO[Unit] =
    segmentFailNoted.modify { s =>
      if s.contains(sessionId) then (s, IO.unit)
      else (s + sessionId, pacer.enqueueAsync(reply(sessionId, line)))
    }.flatten

  // ────────── 出站失败可见面（社交出站 P0 批，2026-11-21，作者铁律②）──────────
  //
  // 实证（2026-11-21 01:26-01:34 canary 重启之后）：飞书腿「出站发送零日志、
  // 零报错」，作者一条回复都没收到，而引擎日志只有 inbound routed。病根是三个
  // 静默面叠在一起：(a) 轮尾 `<report>` 块闸把无块的主会话回复整条吃掉且不打
  // 一行日志（[[onAgentEvent]] 的 done 腿）；(b) 发送失败只有一句不带渠道/to
  // 的 WARN；(c) 连接态/握手失败的日志本身是死日志（[[openListener]]）。
  //
  // 下面两个方法就是 (b) 的堵口：一次失败 = 一条 **ERROR**（渠道/to/码/原因/
  // 第几次尝试）+ 一条通道健康 strike（`<root>/tmp/social-health/feishu.json`
  // → 面板 `channels[].health` 标红）。成功一次即清该会话的 strike（回绿）。
  //
  // 🔴 零泄漏纪律不变：`SendResult.msg` 可能携带被拒内容的回显（`FeishuBridgePluginSpec`
  // 的 SENTINEL 钉子钉住了这一点），所以这里只写 `code` 与稳定标签，**永不写 msg**。

  /** 一次失败的可见面（ERROR 日志 + 健康 strike）。`reason` 只吃稳定标签。 */
  private def noteOutboundFailure(
    sessionId: String,
    chatId: String,
    code: Int,
    reason: String,
    attempt: Int,
    stem: String = OutboundSendStem
  ): IO[Unit] =
    logger.error(
      s"$stem channel=${FeishuBridgePlugin.Name} to=${maskTarget(chatId)} code=$code " +
        s"reason=$reason attempt=$attempt/${retryPolicy.maxAttempts}"
    ) *> writeOutboundStrike(sessionId, chatId, code, reason)

  /**
   * 轮尾静默丢失面（见 [[turnTextRef]]）：本轮有文本、却一次出站都没发起 ⇒
   * 这条回复**被 `<report>` 块闸整条吃掉**。线上面不做任何回退（作者令
   * 「不要回退成发全文」逐字有效），但这条丢失必须可见——否则就是 2026-11-21
   * 实证那次的复查：作者等了一小时，日志里一行都没有。
   */
  private[social] def noteTurnSuppressed(
    sessionId: String,
    verdict: OutputBlock.Verdict,
    chars: Int
  ): IO[Unit] =
    routesRef.get.flatMap { routes =>
      routes.collectFirst { case (chatId, sid) if sid == sessionId => chatId } match
        case None => IO.unit // 不是飞书流量：本就无所欠
        case Some(chatId) =>
          val label = verdict match
            case OutputBlock.NoBlocks => "no-report-block"
            case OutputBlock.Unbalanced => "unbalanced-report-block"
            case _ => "empty-report-block"
          noteOutboundFailure(
            sessionId,
            chatId,
            0,
            s"turn-suppressed:$label chars=$chars",
            1,
            SuppressedStem
          )
    }

  /**
   * 通道健康面的一次读-改-写（strike 按 `sessionId` + reason 归并计数，重复
   * 失败只累加不清零）。TOTAL：写不进去只是降级 WARN，绝不影响发送语义。
   */
  private def writeOutboundStrike(sessionId: String, chatId: String, code: Int, reason: String): IO[Unit] =
    IO.blocking {
      val now = System.currentTimeMillis()
      val previous = strikes()
      val (matching, rest) = previous.partition(isOutboundStrike(sessionId, _))
      val count = matching.headOption.flatMap(_.hcursor.downField("count").as[Long].toOption).getOrElse(0L) + 1L
      val firstAt = matching.headOption.flatMap(_.hcursor.downField("firstAt").as[Long].toOption).getOrElse(now)
      val strike = Json.obj(
        "reason" -> ReasonOutboundSend.asJson,
        "sessionId" -> sessionId.asJson,
        "to" -> chatId.asJson,
        "code" -> code.asJson,
        "detail" -> reason.asJson,
        "count" -> count.asJson,
        "firstAt" -> firstAt.asJson,
        "lastAt" -> now.asJson
      )
      val payload = Json.obj(
        "channel" -> name.asJson,
        "updatedAt" -> now.asJson,
        "strikes" -> (strike :: rest).asJson
      )
      botIdOpt.fold(SocialChannels.writeChannelHealth(root, FeishuBridgePlugin.Name, payload))(id =>
        SocialChannels.writeBotChannelHealth(root, id, payload)
      )
    }.handleError(_ => false)
      .flatMap {
        case true => IO.unit
        case false => logger.warn("feishu bridge: health strike could not be written (face degraded)")
      }

  /** 该会话的出站 strike 清除（一次成功即回绿）。无可清除项 ⇒ 零写。 */
  private def clearOutboundStrike(sessionId: String): IO[Unit] =
    IO.blocking {
      val previous = strikes()
      val rest = previous.filterNot(isOutboundStrike(sessionId, _))
      if rest == previous then false // nothing to clear — no write
      else
        val payload = Json.obj(
          "channel" -> name.asJson,
          "updatedAt" -> System.currentTimeMillis().asJson,
          "strikes" -> rest.asJson
        )
        botIdOpt.fold(SocialChannels.writeChannelHealth(root, FeishuBridgePlugin.Name, payload))(id =>
          SocialChannels.writeBotChannelHealth(root, id, payload)
        )
    }.handleError(_ => false)
      .as(())

  private def strikes(): List[Json] =
    botIdOpt
      .fold(SocialChannels.channelHealth(root, FeishuBridgePlugin.Name))(id =>
        SocialChannels.botChannelHealth(root, id)
      )
      .flatMap(_.hcursor.downField("strikes").as[List[Json]].toOption)
      .getOrElse(Nil)

  private def isOutboundStrike(sessionId: String, s: Json): Boolean =
    s.hcursor.downField("sessionId").as[String].toOption.contains(sessionId) &&
      s.hcursor.downField("reason").as[String].toOption.contains(ReasonOutboundSend)

  private[social] def reply(sessionId: String, text: String, isSegment: Boolean = false): IO[Unit] =
    IO.blocking(roleAllows).flatMap {
      case false => IO.unit
      case true =>
        // (demotion-boundary batch) true-arm entry under the in-flight drain —
        // the pacer-runner executes its queued sends through this gate, so the
        // drain covers queued sends whose execution is mid-flight at stop.
        if !armEnter() then IO.unit
        else replyWhenAllowed(sessionId, text, isSegment).guarantee(IO(armExit()))
    }

  private def replyWhenAllowed(sessionId: String, text: String, isSegment: Boolean): IO[Unit] =
    routesRef.get.flatMap { routes =>
      routes.collectFirst { case (chatId, sid) if sid == sessionId => chatId } match
        case None => IO.unit // not a feishu-bound session — other events simply pass through
        case Some(chatId) =>
          creds match
            // 出站失败绝不静默（作者铁律②）：一个**已绑定**的会话却没有可用
            // 凭据 ⇒ 这条回复注定送不出去。原文是一句不带渠道/to 的 WARN。
            case None => noteOutboundFailure(sessionId, chatId, -1, "no-credential-resolved", 1)
            case Some(c) =>
              // Channel-adapter-side text conversion (socoutbound batch, author
              // ruling #299): the OUTBOUND copy is de-marked-up so Feishu shows
              // no bare markdown syntax and keeps links alive as bare URLs. The
              // in-session original above is never rewritten — only this copy is.
              val outbound = nebflow.social.outbound.OutboundText.toPlain(FeishuTableText.render(text))
              // 有界退避（作者令③）：`retryPolicy` 默认 Single ⇒ 既有单次调用面
              // 逐字不变；生产装配点传 Bounded ⇒ 一次失败不再等于放弃。判定只认
              // 确定性未送达（[[FeishuBridgePlugin.retryableFailure]]）。
              OutboundRetry
                .run(retryPolicy) { attempt =>
                  send(c.appId, c.appSecret, region, chatId, outbound).flatTap { res =>
                    // 每一次失败都落一条 ERROR（不是只有最后一次）——作者铁律②
                    // 要的是「每次发送失败」，不是「最终失败」。
                    if res.ok then IO.unit
                    else noteOutboundFailure(sessionId, chatId, res.code, "send-rejected", attempt)
                  }
                }(ok = _.ok, retryable = res => FeishuBridgePlugin.retryableFailure(res.code))
                .flatMap { res =>
                  if res.ok then
                    segmentFailNoted.update(_ - sessionId) *> clearOutboundStrike(sessionId) *>
                      logger.info("feishu bridge: reply delivered", "to" -> chatId)
                  else if isSegment then noteSegmentFailure(sessionId, s"[上一条推送失败 code=${res.code}]")
                  else IO.unit
                }
    }

end FeishuBridgePlugin

object FeishuBridgePlugin:

  /** BridgePlugin.name — also the platform key in SessionMeta.bridges. */
  val Name = "feishu"

  /** (demotion-boundary batch) Production bound for the stop drain wait (§ stop). */
  val DrainBoundMillis: Long = 2000L

  private val DrainPollMillis: Long = 20L

  /**
   * (feishu-guard 批, #4023) 长连接健康探测的默认节拍。现场要求：够快发现半死，
   * 又不至于让一个安静的（没人发消息的）桥被误判——阈值远大于节拍，见下。
   */
  val HealthProbeIntervalMillis: Long = 5L * 60L * 1000L

  /**
   * (feishu-guard 批, #4023) 「长连接静默超时」阈值：`long connection up` 之后
   * 连续这么久**一条入站事件都没收到**，即判定 ws 半死并重建连接。
   *
   * 为什么需要它（2026-12-04 现场）：18:06:46 的连接报 `long connection up`，
   * 之后 5 小时 30 分零入站事件；23:38:23 引擎重启重建 ws 后，00:24 的事件立刻
   * 到达并 `auto-bound to default session`。同一个 app_id、同一份凭据、同一个
   * 会话 —— 差别只在「连接是不是新开的」。半死 ws 自己不会报错，只有事件缺席
   * 这一条可观测事实，所以判据只能是「静默时长」。
   *
   * 取值：30 分钟。夜间无人对话的时段可能更久没有消息，因此**重建是幂等的**
   * （多重建一次只损失一条 socket，不会丢消息——事件重投由飞书侧负责），宁可
   * 偏向重建，不可偏向静默。
   */
  val SilenceReconnectMillis: Long = 30L * 60L * 1000L

  /** 通道健康面 strike 的稳定 reason 词（出站没送出去的统一键）。 */
  val ReasonOutboundSend = "outbound-send-failed"

  /** 出站失败 ERROR 行的词头（含 `send rejected`，既有日志钉子逐字保持）。 */
  val OutboundSendStem = "feishu bridge: send rejected"

  /** 轮尾「有文本、零出站」的 ERROR 词头（与发送失败区分开，便于检索）。 */
  val SuppressedStem = "feishu bridge: turn text suppressed — nothing sent"

  /**
   * 生产装配的出站退避策略（社交出站 P0 批 2026-11-21，作者令③）：
   * [[RetryPolicy.Bounded]] = 3 次、0.5s 起、封顶 8s。[[sync]] 的工厂默认值用它；
   * 构造函数默认仍是 [[RetryPolicy.Single]]（既有钉子逐字保持）。
   */
  val DefaultRetryPolicy: RetryPolicy = RetryPolicy.Bounded

  /**
   * 投递目标在日志里的形态（社交出站 P0 批 2026-11-21）。
   *
   * 作者铁律②要求 ERROR 行带 `to=`；但本桥**不把 chat_id 原样写进日志**——
   * `FeishuBridgePluginSpec` 的 SENTINEL 钉子（「sensitive transport errors and
   * identifiers do not reach bridge logs」）把 chat_id 本身当作敏感标识钉住了
   * 一条既有边界，本批不放宽它。折中形态：**首 6 + 尾 4**（与
   * [[FeishuCredentials.redacted]] 同一纪律，留足可辨识度：一个 chat_id 的前缀
   * 与后 4 位足以在同一条通道内唯一对上，面板里有完整值）。
   */
  def maskTarget(chatId: String): String =
    if chatId.length <= 10 then chatId
    else s"${chatId.take(6)}…${chatId.takeRight(4)}"

  /**
   * 一次发送失败的**确定性未送达**分类（社交出站 P0 批 2026-11-21，作者令③
   * 的重试闸）：只有「再试一次可能就成」的失败才吃重试名额。
   *
   *   - 5xx（500–599：网关/飞书侧抖动）⇒ 可重试。
   *   - 429 与 99991400（飞书 im 限流的两个公开读数）⇒ 可重试：退避正是它的解法。
   *   - 其余（1xx/2xx-未送达、4xx、飞书业务码如 230002「chat 不存在」、`-1` =
   *     未拿到读数）⇒ **不重试**：那是确定性拒绝，重发只是把同一份拒绝多写两行
   *     ERROR。业务码不能按「数字大就是 5xx」推断——230002 > 500 但它是终态。
   *
   * 纯函数、零 IO（[[nebflow.social.OutboundRetrySpec]] 钉死判定表）。
   */
  def retryableFailure(code: Int): Boolean =
    (code >= 500 && code <= 599) || code == 429 || code == 99991400

  /**
   * Rich-content plumbing of the main link (richcontent main-link batch,
   * soc483) — PROMOTED to the channel-agnostic layer (weixin-media batch,
   * 2026-10-08): [[nebflow.social.outbound.RichProduct]] is now the single
   * definition (the weixin leg's toolEnd memory parses the same payloads
   * through it), and these aliases keep the historical spelling
   * (`FeishuBridgePlugin.RichProduct`, incl. the `PopSentinel` mirror guard the
   * offline spec pins) alive for its readers — the `val` carries the companion
   * (term positions), the `type` the type positions. Zero behaviour change on
   * the feishu path.
   */
  type RichProduct = nebflow.social.outbound.RichProduct
  val RichProduct: nebflow.social.outbound.RichProduct.type = nebflow.social.outbound.RichProduct

  /**
   * The human-readable label this channel announces in the source-marker block
   * (source-marker batch, 2026-10-01). Data only: the template lives on the
   * channel-agnostic side ([[nebflow.bridge.BridgeOrigin.marker]]), so a second
   * channel reuses it by supplying its own label — never by copying the text.
   */
  val ChannelDisplay = "飞书"

  /**
   * Production rich-adapter factory: the live adapter assembled from the
   * credential THIS bridge already resolved and the bound chat id. The
   * credential value is handed to the SDK seams only — never logged, echoed or
   * stored ([[RichFeishuAdapter]]'s own zero-secret contract).
   */
  def defaultRichAdapter(cred: FeishuCredentials.Credential, region: String, chatId: String): RichFeishuAdapter =
    RichFeishuAdapter.live(cred, region, "chat_id", chatId)

  /**
   * The document extension authority for the main link: the endpoint table the
   * existing same-package adapter already owns ([[FeishuOutboundAdapter.defaultTable]],
   * itself welded to `NfFilePolicy.NfFileAllowedExt` by `FileRefsWhitelistSpec`
   * A14). Referenced through that adapter rather than importing the gateway
   * package here, so the `social` package gains no new upward edge.
   */
  def defaultDocumentExtensions: Set[String] = FeishuOutboundAdapter.defaultTable

  /** Companion-side logger (the sync/guard legs live here, outside any instance). */
  private val log = NebflowLogger.forName("nebflow.social.feishu-bridge")

  /**
   * Outbound send seam. appId/appSecret are handed to the SDK only — they must
   * never be logged (the implementations inherit the zero-secret discipline).
   */
  type Send = (String, String, String, String, String) => IO[FeishuChannel.SendResult]

  def defaultSend(
    appId: String,
    appSecret: String,
    region: String,
    receiveId: String,
    text: String
  ): IO[FeishuChannel.SendResult] =
    IO.blocking(FeishuChannel.sendText(appId, appSecret, region, "chat_id", receiveId, text))

  /**
   * Interactive-card send seam (askuser-remote P1, A-3): the same shape with
   * the card JSON as the payload — production =
   * [[FeishuChannel.sendInteractive]] (the 2026-10-01 A9 seam, first caller
   * this batch); the offline spec injects a recorder.
   */
  type SendCard = (String, String, String, String, String) => IO[FeishuChannel.SendResult]

  def defaultSendCard(
    appId: String,
    appSecret: String,
    region: String,
    receiveId: String,
    cardJson: String
  ): IO[FeishuChannel.SendResult] =
    IO.blocking(FeishuChannel.sendInteractive(appId, appSecret, region, "chat_id", receiveId, cardJson))

  // ───────── feishu-inbound-image batch (2026-10-11): the image arm's pure face ─────────

  /**
   * 一次入站消息资源下载请求（feishu-image-endpoint 批，2026-11-07）：
   * `messageId` 是该资源所属的消息（官方「获取消息中的资源文件」要求 message_id
   * 与 file_key 匹配），`resourceType` 是官方 `type` 查询参数（image | file），
   * `fileKey` 是事件内容里的 image_key/file_key。凭据对随请求走，绝不进日志。
   */
  final case class ResourceRequest(
    appId: String,
    appSecret: String,
    region: String,
    messageId: String,
    fileKey: String,
    resourceType: String
  )

  /**
   * The inbound message-resource fetch seam. `Left(reason)` = the bytes could
   * not be obtained — the reason is mechanism detail for the log, and the arm
   * renders the honest session-visible line from it (the secret never enters
   * either: the pair feeds the transport only). The reason always carries the
   * `leg=` marker the production seam stamps ([[defaultFetchResource]]).
   */
  type FetchResource = ResourceRequest => IO[Either[String, Array[Byte]]]

  /**
   * Production fetch — [[FeishuChannel.getInboundResource]]：默认腿是
   * `im/v1/messages/:message_id/resources/:file_key?type=…`（入站消息资源的
   * 正确接口），`im/v1/images/:image_key` 只在事件无 message_id 时受控回退。
   *
   * 2026-11-07 根因（作者报障 code=234001）：入站图片一直走的是「下载图片」
   * 腿，而那条腿官方限定「只能下载由当前机器人上传的图片」——拿它取用户发的
   * 图，参数天然不匹配。改腿是本批的实质修复；`leg=` 标记进读数，故障复盘能
   * 直接看出走的是哪条腿。
   */
  def defaultFetchResource(req: ResourceRequest): IO[Either[String, Array[Byte]]] =
    IO.blocking(
      FeishuChannel
        .getInboundResource(req.appId, req.appSecret, req.region, req.messageId, req.fileKey, req.resourceType)
    ).map { r =>
      if r.ok then r.bytes.map(Right(_)).getOrElse(Left(s"code=${r.code} msg=${r.msg}"))
      else Left(s"code=${r.code} msg=${r.msg}")
    }

  /**
   * 资源类型（官方 `type` 查询参数）：图片消息 = image，文件/语音/视频消息 =
   * file。未知类型退回 image —— 调用点（图片臂/文件臂）的触发条件本身限定
   * message_type ∈ {image, file}，这里只做显式化，不引入第二种猜测。
   */
  def resourceTypeOf(messageType: String): String =
    FeishuChannel.ResourceKind.ofMessageType(messageType).getOrElse(FeishuChannel.ResourceKind.Image)

  /**
   * The `file_key` of a non-image media message's content (`{"file_key": …}`).
   * Absent, blank or a non-JSON payload ⇒ `None`.
   */
  def fileKeyOf(contentRaw: String): Option[String] =
    io.circe.parser
      .parse(contentRaw)
      .toOption
      .flatMap(_.hcursor.downField("file_key").as[String].toOption)
      .map(_.trim)
      .filter(_.nonEmpty)

  /**
   * 一条入站媒体消息的资源 key：图片消息取 `image_key`，其余媒体消息取
   * `file_key`（再退回 `image_key`，兼容历史上把图片放在非 image 类型里的
   * 形状）。都没有 ⇒ None，臂据此说「事件未携带 image_key」而不是空拉一次。
   */
  def resourceKeyOf(messageType: String, contentRaw: String): Option[String] =
    if messageType == "image" then imageKeyOf(contentRaw)
    else fileKeyOf(contentRaw).orElse(imageKeyOf(contentRaw))

  /**
   * The `image_key` of an image event's content (`{"image_key": …}`). Absent,
   * blank or a non-JSON payload ⇒ `None` — the arm then says so out loud
   * instead of fetching nothing.
   */
  def imageKeyOf(contentRaw: String): Option[String] =
    io.circe.parser
      .parse(contentRaw)
      .toOption
      .flatMap(_.hcursor.downField("image_key").as[String].toOption)
      .map(_.trim)
      .filter(_.nonEmpty)

  /**
   * The single-inbound-image budget (feishu-inbound-image batch): 32 MiB,
   * comfortably above any legitimate chat screenshot (Feishu's own message
   * image upload cap is ~10 MB) and far below disk-abuse territory. An
   * over-budget download is NOT landed — the session reads the over-limit
   * line instead. Tunable here and nowhere else.
   */
  val MaxInboundImageBytes: Long = 32L * 1024 * 1024

  /**
   * feishu-inbound-file 批（2026-11-30）：入站媒体臂分型——`image` 走图片臂
   * （[[imageArm]]），`file` 走文件臂（[[fileArm]]），其余类型无臂（照旧走
   * 占位/文本臂）。纯函数，intake 第四选择器元素的本体。
   */
  def mediaArmKindOf(messageType: String): Option[String] =
    messageType match
      case "image" => Some("image")
      case "file" => Some("file")
      case _ => None

  /**
   * A `file` message's original file name (`{"file_name": …}`). Absent, blank
   * or a non-JSON payload ⇒ `None` — the arm then lands under the message-id
   * stem alone and the injected media line carries no name clause.
   */
  def fileNameOf(contentRaw: String): Option[String] =
    io.circe.parser
      .parse(contentRaw)
      .toOption
      .flatMap(_.hcursor.downField("file_name").as[String].toOption)
      .map(_.trim)
      .filter(_.nonEmpty)

  /**
   * 文件名清洗（feishu-inbound-file 批，落盘名唯一出口）：落地名永不携带路径
   * 结构或宿主文件系统不认的字节——`/` `\` 与 Windows 保留字符、控制字符一律
   * 换 `_`（路径穿越在分隔符处即死，`..` 残文不再是路径）；首尾点/空格剥掉
   * （隐藏文件、Windows 尾点/尾空格非法）；超长截断但保留最后一个扩展名
   * （agent 的 Read 按扩展名映射 MIME，落地名不得在类型上撒谎）。清洗后为空
   * ⇒ `file`。纯函数。
   */
  def sanitizeFileName(raw: String): String =
    val cleaned = raw.replaceAll("[\\\\/:*?\"<>|\\u0000-\\u001f]", "_")
    val noEdge = cleaned.replaceAll("^[. ]+", "").replaceAll("[. ]+$", "").trim
    val safe = if noEdge.isEmpty then "file" else noEdge
    if safe.length <= 120 then safe
    else
      val dot = safe.lastIndexOf('.')
      val ext = if dot > 0 && dot >= safe.length - 16 then safe.substring(dot) else ""
      val stem = if ext.isEmpty then safe else safe.substring(0, dot)
      stem.take(math.max(1, 120 - ext.length)) + ext
  end sanitizeFileName

  /**
   * The single-inbound-file budget (feishu-inbound-file 批): 100 MiB，独立于
   * [[MaxInboundImageBytes]] 的 32 MiB 图片帽——文件消息的合法体积远大于截图
   * （作者本案实测最大 4.44 MB；飞书文件消息自身口径 100 MB 级）。下载先全量
   * 进内存再判——与图片腿同一执行模型，预算即内存上界。超预算不落盘。Tunable
   * here and nowhere else.
   */
  val MaxInboundFileBytes: Long = 100L * 1024 * 1024

  /**
   * The inbound-image landing directory: the data root's uploads face,
   * session-scoped — the same face the web leg's paste-save writes
   * (`uploads/<sid>/…`, WebSocketRoutes) and the uploads serve route reads
   * (StaticRoutes.uploadsRoutes), and the whole tree the egress whitelist
   * already covers ([[nebflow.core.xfer.EgressWhitelist.uploadsRoot]]).
   */
  def uploadsDir(root: os.Path, sessionId: String): os.Path = root / "uploads" / sessionId

  /**
   * Land one inbound image. The filename traces to the Feishu message id
   * (redelivery of the same event overwrites the same path = idempotent),
   * and the extension comes from the actual magic bytes — the agent's Read
   * maps MIME by extension (the WebSocketRoutes paste-save batch's own
   * note), so the landed name must not lie about the bytes.
   */
  def landInboundImage(root: os.Path, sessionId: String, messageId: String, bytes: Array[Byte]): os.Path =
    val dir = uploadsDir(root, sessionId)
    os.makeDir.all(dir)
    val stem = s"feishu-${messageId.replaceAll("[^A-Za-z0-9._-]", "_")}"
    val file = dir / s"$stem${imageExtOf(bytes)}"
    os.write.over(file, bytes)
    file

  /**
   * Land one inbound file（feishu-inbound-file 批）。落盘名形如
   * `feishu-<message_id>-<清洗后原始文件名>`：message-id 前缀与图片腿同构
   * （同一事件重推覆盖同一路径 = 幂等，前缀也结构性地排除了 Windows 保留设备
   * 名与空名）；扩展名跟随原始文件名（pptx/docx 的魔数是 ZIP——按字节猜扩展
   * 名必然撒谎，名字才不撒谎）；清洗唯一出口是 [[sanitizeFileName]]。
   * `originalName` 缺失/清洗后为空 ⇒ 退 `file`。
   */
  def landInboundFile(
    root: os.Path,
    sessionId: String,
    messageId: String,
    originalName: Option[String],
    bytes: Array[Byte]
  ): os.Path =
    val dir = uploadsDir(root, sessionId)
    os.makeDir.all(dir)
    val mid = messageId.replaceAll("[^A-Za-z0-9._-]", "_")
    val name = originalName.map(sanitizeFileName).filter(_.nonEmpty).getOrElse("file")
    val file = dir / s"feishu-$mid-$name"
    os.write.over(file, bytes)
    file

  /**
   * Extension by magic bytes. Unrecognised magic falls back to `.jpg`:
   * Feishu message images are stored as JPEG, and a wrong-guess extension
   * still opens — a missing one would not.
   */
  def imageExtOf(bytes: Array[Byte]): String =
    val has = (i: Int, v: Int) => bytes.length > i && (bytes(i) & 0xff) == v
    if has(0, 0xff) && has(1, 0xd8) then ".jpg" // FFD8 — JPEG
    else if has(0, 0x89) && has(1, 0x50) then ".png" // 89 50 4E 47
    else if has(0, 0x47) && has(1, 0x49) && has(2, 0x46) then ".gif" // GIF8
    else if has(0, 0x52) && has(1, 0x49) && has(2, 0x46) && has(8, 0x57) then ".webp" // RIFF…WEBP
    else if has(0, 0x42) && has(1, 0x4d) then ".bmp" // BM
    else ".jpg"

  end imageExtOf

  final case class ChannelConfig(region: String, allowedOpenIds: List[String])

  /**
   * The feishu card's stored fields, with the shipped defaults filled in:
   * region `feishu` (hardcoded default — the lark option is hidden, not
   * deleted), allowlist empty = unrestricted.
   */
  def readChannelConfig(root: os.Path): ChannelConfig =
    val fields = SocialChannels
      .readChannels(root)
      .hcursor
      .downField("channels")
      .downField(Name)
      .downField("fields")
      .focus
      .getOrElse(Json.obj())
    val region = fields.hcursor
      .downField("region")
      .as[String]
      .toOption
      .map(_.trim)
      .filter(_.nonEmpty)
      .getOrElse("feishu")
    val allowed = fields.hcursor
      .downField("allowed_open_ids")
      .as[String]
      .toOption
      .getOrElse("")
      .split("[,;\\s]+")
      .map(_.trim)
      .filter(_.nonEmpty)
      .toList
    ChannelConfig(region, allowed)

  end readChannelConfig

  /** Never leaks a value — the Failure cases carry reasons and paths only. */
  private def render(f: FeishuCredentials.Failure): String = f match
    case FeishuCredentials.Failure.Missing(r) => s"missing: $r"
    case FeishuCredentials.Failure.Unreadable(r) => s"unreadable: $r"
    case FeishuCredentials.Failure.Incomplete(r) => s"incomplete: $r"

  /**
   * The ONE activation point of the config→verify→activate closed loop (plan
   * card v2 §4): `enabled ∧ verified ⇒ the adapter is registered (and started);
   * otherwise ⇒ it is not`. Boot (GatewayMain) and the save endpoint
   * (RestApiRoutes) both route through here, so runtime state can never be
   * assembled two different ways. Restart-on-every-save is deliberate: the
   * saved fields may BE the credentials, and [[FeishuChannel.Listener.stop]] is
   * an idempotent teardown. `factory` is the offline spec's seam (recording
   * fake instead of a real socket-opening plugin).
   *
   * feishu-bind batch (P0-2): after the adapter (re)started, the
   * [[guardFingerprint]] leg runs ONCE on the same instance — what the bridge
   * actually connected with must match what was just persisted (C2), and any
   * divergence is logged loudly AND answered by the connection probe face
   * (`fingerprintMatch != match`) instead of a green light.
   */
  def sync(
    manager: BridgeManager,
    root: os.Path,
    // 社交出站 P0 批（2026-11-21，作者令③）：**生产装配点**显式装有界退避
    // （3 次、0.5s 起、封顶 8s）。构造函数默认仍是 Single ⇒ 每一个直接 `new
    // FeishuBridgePlugin(...)` 的测试实例保持单次调用面；重试只在生产启用。
    factory: os.Path => BridgePlugin = (r => new FeishuBridgePlugin(r, retryPolicy = DefaultRetryPolicy)),
    readBinding: os.Path => Either[String, InstanceRoleStore.DeviceBinding] = InstanceRoleStore.defaultReadBinding
  ): IO[Unit] =
    val want = IO.blocking(
      SocialChannels.isEffectivelyEnabled(root, Name, readBinding) && SocialChannels.verified(root, Name)
    )
    want.flatMap {
      case true =>
        val plugin = factory(root)
        manager.unregister(Name) *> manager.register(plugin) *> manager.startOne(Name) *> {
          plugin match
            case fb: FeishuBridgePlugin =>
              // feishu-guard 批（#4023, 2026-12-04 现场）：原实现是 `guardFingerprint(fb, root)`
              // 直接当 `*>` 的实参 —— 方法体里的 `val stored` / `val verdict` 在**构造 IO 链
              // 时**就被急求值，而 `startOne` 还没执行 ⇒ 读到的 `fb.liveAppId` 恒为 None
              // （`creds` 只在 start → openListener 握手成功后才赋值）。
              // 现场证据：每次启动都记 `liveFp=-` / `fingerprintMatch=unknown`，而同一进程
              // 运行期 `GET /social/channels/feishu/connection` 答 `match`（liveAppIdFp=bc04d7b08932）。
              // 守卫必须**在连接与凭据就绪之后**才下判断 ⇒ 整个判断进 IO.defer。
              IO.defer(guardFingerprint(fb, root))
            case _ => IO.unit // foreign plugin (offline spec fakes): nothing to guard
        } *>
          // 路由刷新腿（#4023）：桥接启动/重绑完成后，从持久面重建一次路由表。
          // 本批之前 `BridgeManager.refreshRoutes` **全仓无调用点**（除自身定义），
          // 于是「绑定在运行期被写掉」之后路由表永远停在 0，只能等第一条入站消息走
          // autoBind 自愈 —— 而首条消息若连入站回调都进不来（2026-12-04 18:04 起的
          // 静默现场），autoBind 也救不了，静默就永久化。写入口的三个时机各刷一次：
          // 启动/sync 完成（此处）、bind API 成功后（PresenceRoutes 的 feishu/bind 路由）、
          // 以及 autoBind 自身（它已就地更新 routesRef）。
          manager.refreshRoutes
      case false =>
        manager.unregister(Name) *> manager.refreshRoutes
    }
  end sync

  // ───────────────── fingerprint guard + panel faces (feishu-bind batch) ─────────────────

  /** The schema's stored app_id — the inventory side of the verdict (C1). */
  def storedAppId(root: os.Path): Option[String] =
    SocialChannels
      .readChannels(root)
      .hcursor
      .downField("channels")
      .downField(Name)
      .downField("fields")
      .downField("app_id")
      .as[String]
      .toOption
      .map(_.trim)
      .filter(_.nonEmpty)

  /**
   * C1/C2 verdict: does the live connection's app match the stored app_id?
   * `match` / `mismatch` / `unknown` (either side absent). Compared through
   * [[FeishuCredentials.fingerprint]] (stable, non-invertible), so the verdict
   * is safe to log and to surface — and no value ever needs to be written
   * down.
   */
  def fingerprintVerdict(storedAppId: Option[String], liveAppId: Option[String]): String =
    (storedAppId.map(_.trim).filter(_.nonEmpty), liveAppId.map(_.trim).filter(_.nonEmpty)) match
      case (Some(s), Some(l)) =>
        if FeishuCredentials.fingerprint(s) == FeishuCredentials.fingerprint(l) then "match" else "mismatch"
      case _ => "unknown"

  /**
   * P0-2 (feishu-bind batch): the live-connection fingerprint guard, fired by
   * [[sync]] AFTER the adapter (re)started. The credential the bridge actually
   * resolved must fingerprint-match the app_id just persisted in the schema;
   * any other outcome is said out loud here and answered by the connection
   * probe face with `fingerprintMatch != "match"` — killing the "stored A,
   * connected B, panel green" lie the 2026-09-27 diagnosis nailed. A
   * non-match verdict warns and moves on (never throws): a dead bridge helps
   * nobody, the thing that must stop is the green light, not the bridge.
   */
  private[social] def guardFingerprint(fb: FeishuBridgePlugin, root: os.Path): IO[Unit] =
    // 全身惰性（#4023）：storedAppId 读盘、liveAppId 读 `creds`、fingerprint 计算
    // 三处都不能在 IO 构造期发生 —— 它们必须落在执行期（即 startOne 之后）。
    IO.defer {
      val stored = fb.botIdOpt.fold(storedAppId(root))(id => storedAppIdForBot(root, id, fb.isDefaultBot))
      val verdict = fingerprintVerdict(stored, fb.liveAppId)
      fb.guardVerdict = Some(verdict)
      verdict match
        case "match" =>
          log.info(
            s"feishu bridge: fingerprint guard ok — the live connection matches the stored app_id (fp=${FeishuCredentials.fingerprint(stored.getOrElse(""))})"
          )
        case other =>
          log.warn(
            s"feishu bridge: FINGERPRINT GUARD $other — the live connection's app does not correspond to the stored app_id " +
              s"(storedFp=${stored.map(FeishuCredentials.fingerprint).getOrElse("-")} " +
              s"liveFp=${fb.liveAppId.map(FeishuCredentials.fingerprint).getOrElse("-")}); " +
              s"the connection face answers fingerprintMatch=$other"
          )
    }

  end guardFingerprint

  /**
   * The C1 connection payload (GET /api/social/channels/feishu/connection):
   * bridge enabled state, adapter registration, live connection + connected
   * app, stored app_id, and the fingerprint verdict (C2: `mismatch` ⇒ the
   * panel renders a Failed/warn state, never a green light). `liveAppName` is
   * null today — no stored state carries an app display name (the SDK
   * registration result exposes none); the key exists so the contract is
   * stable when a source appears. Identifiers only: no secret ever enters
   * this payload.
   */
  def connectionJson(root: os.Path, plugin: Option[FeishuBridgePlugin]): Json =
    val stored = storedAppId(root)
    val liveId = plugin.flatMap(_.liveAppId)
    Json.obj(
      "channel" -> Name.asJson,
      "enabled" -> SocialChannels.isEnabled(root, Name).asJson,
      "adapterRegistered" -> plugin.isDefined.asJson,
      "connected" -> plugin.exists(_.connected).asJson,
      "liveAppId" -> liveId.asJson,
      "liveAppIdFp" -> liveId.map(FeishuCredentials.fingerprint).asJson,
      "liveAppName" -> Json.Null,
      "storedAppId" -> stored.asJson,
      "storedAppIdFp" -> stored.map(FeishuCredentials.fingerprint).asJson,
      "fingerprintMatch" -> fingerprintVerdict(stored, liveId).asJson
    )

  end connectionJson

  /** One chat→session binding for the C3 face. */
  final case class Binding(
    sessionId: String,
    sessionName: String,
    chatId: String,
    source: String,
    boundAt: Option[Long]
  )

  /**
   * The chat→session bindings (C3), read off the session metas: one entry per
   * session carrying a feishu bridge config with a chat_id. `source` is
   * `auto` only when the binding says so ([[FeishuBridgePlugin.autoBind]]
   * writes it); everything else — REST bind-route writes, pre-auto-bind
   * bindings, hand-edited configs — reads `manual`.
   */
  def bindingsOf(metas: List[SessionMeta]): List[Binding] =
    metas.flatMap { s =>
      s.bridges.get(Name).flatMap { b =>
        b.hcursor.downField("chat_id").as[String].toOption.map(_.trim).filter(_.nonEmpty).map { chatId =>
          val source = b.hcursor
            .downField("source")
            .as[String]
            .toOption
            .map(_.trim)
            .filter(_ == "auto")
            .getOrElse("manual")
          Binding(s.id, s.name, chatId, source, b.hcursor.downField("boundAt").as[Long].toOption)
        }
      }
    }

  /** The C3 payload (GET /api/social/channels/feishu/bindings). */
  def bindingsJson(metas: List[SessionMeta]): Json =
    Json.obj("bindings" -> bindingsOf(metas).map { b =>
      Json.obj(
        "sessionId" -> b.sessionId.asJson,
        "sessionName" -> b.sessionName.asJson,
        "chatId" -> b.chatId.asJson,
        "source" -> b.source.asJson,
        "boundAt" -> b.boundAt.asJson
      )
    }.asJson)

  // ───────────────── per-bot feishu lifecycle (per-bot-feishu batch) ─────────────────

  def pluginNameFor(botId: String): String = s"$Name:$botId"

  def readChannelConfigForBot(root: os.Path, botId: String, isDefault: Boolean): ChannelConfig =
    val fields = SocialChannels.effectiveFeishuFields(root, botId, isDefault)
    val region = fields.hcursor
      .downField("region")
      .as[String]
      .toOption
      .map(_.trim)
      .filter(_.nonEmpty)
      .getOrElse("feishu")
    val allowed = fields.hcursor
      .downField("allowed_open_ids")
      .as[String]
      .toOption
      .getOrElse("")
      .split("[,;\\s]+")
      .map(_.trim)
      .filter(_.nonEmpty)
      .toList
    ChannelConfig(region, allowed)

  def storedAppIdForBot(root: os.Path, botId: String, isDefault: Boolean): Option[String] =
    SocialChannels
      .effectiveFeishuFields(root, botId, isDefault)
      .hcursor
      .downField("app_id")
      .as[String]
      .toOption
      .map(_.trim)
      .filter(_.nonEmpty)

  def connectionJsonForBot(
    root: os.Path,
    botId: String,
    isDefault: Boolean,
    plugin: Option[FeishuBridgePlugin]
  ): Json =
    val stored = storedAppIdForBot(root, botId, isDefault)
    val liveId = plugin.flatMap(_.liveAppId)
    Json.obj(
      "channel" -> pluginNameFor(botId).asJson,
      "botId" -> botId.asJson,
      "enabled" -> SocialChannels.isEnabledForBot(root, botId, isDefault).asJson,
      "adapterRegistered" -> plugin.isDefined.asJson,
      "connected" -> plugin.exists(_.connected).asJson,
      "liveAppId" -> liveId.asJson,
      "liveAppIdFp" -> liveId.map(FeishuCredentials.fingerprint).asJson,
      "liveAppName" -> Json.Null,
      "storedAppId" -> stored.asJson,
      "storedAppIdFp" -> stored.map(FeishuCredentials.fingerprint).asJson,
      "fingerprintMatch" -> fingerprintVerdict(stored, liveId).asJson
    )

  def unregisterBot(manager: BridgeManager, botId: String): IO[Unit] =
    manager.unregister(pluginNameFor(botId)) *> manager.refreshRoutes

  def syncBot(
    manager: BridgeManager,
    root: os.Path,
    bot: nebflow.core.BotRecord,
    readBinding: os.Path => Either[String, InstanceRoleStore.DeviceBinding] = InstanceRoleStore.defaultReadBinding,
    factory: (os.Path, nebflow.core.BotRecord) => BridgePlugin = (r, b) =>
      new FeishuBridgePlugin(
        r,
        retryPolicy = DefaultRetryPolicy,
        readBinding = InstanceRoleStore.defaultReadBinding,
        botIdOpt = Some(b.id),
        targetSessionIdOpt = Some(b.sessionId),
        isDefaultBot = b.isDefault
      )
  ): IO[Unit] =
    val pName = pluginNameFor(bot.id)
    val want = IO.blocking(
      SocialChannels.isEffectivelyEnabledForBot(root, bot.id, bot.isDefault, readBinding) &&
        SocialChannels.verifiedForBot(root, bot.id, bot.isDefault)
    )
    want.flatMap {
      case true =>
        val plugin = factory(root, bot)
        val clearLegacy = if bot.isDefault then manager.unregister(Name) else IO.unit
        clearLegacy *> manager.unregister(pName) *> manager.register(plugin) *> manager.startOne(pName) *> {
          plugin match
            case fb: FeishuBridgePlugin => IO.defer(guardFingerprint(fb, root))
            case _ => IO.unit
        } *> manager.refreshRoutes
      case false =>
        val clearLegacy = if bot.isDefault then manager.unregister(Name) else IO.unit
        clearLegacy *> manager.unregister(pName) *> manager.refreshRoutes
    }

  def syncAll(
    manager: BridgeManager,
    root: os.Path,
    botStore: nebflow.core.BotStore = nebflow.core.BotStore.default,
    readBinding: os.Path => Either[String, InstanceRoleStore.DeviceBinding] = InstanceRoleStore.defaultReadBinding
  ): IO[Unit] =
    botStore.list.flatMap { bots =>
      if bots.isEmpty then sync(manager, root, readBinding = readBinding)
      else
        import cats.syntax.all.*
        manager.unregister(Name) *> bots.traverse_(b => syncBot(manager, root, b, readBinding))
    }

end FeishuBridgePlugin
