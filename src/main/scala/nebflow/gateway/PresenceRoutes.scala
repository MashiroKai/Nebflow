/* 从 RestApiRoutes 迁出(行为保持重构,2026-09-24)。 */
package nebflow.gateway

import cats.effect.std.Queue
import cats.effect.unsafe.implicits.global
import cats.effect.{IO, Ref}
import cats.syntax.all.*
import fs2.{Pipe, Stream}
import io.circe.syntax.*
import io.circe.{Json, JsonObject, parser}
import nebflow.agent.{AgentCore, SharedResources}
import nebflow.core.*
import nebflow.core.daemon.*
import nebflow.core.entity.{AgentIdentityStore, EntityLoader, NodeRoute}
import nebflow.core.hotrestart.HealthPayload
import nebflow.core.project.*
import nebflow.core.schedule.FreezeSchedule.given
import nebflow.core.seed.SeedService
import nebflow.core.skill.SkillService
import nebflow.core.task.{FileTaskStore, TaskStore}
import nebflow.core.tools.NodeTools
import nebflow.llm.*
import nebflow.llm.imagegen.{ImageGenAdapters, ImageGenProbe}
import nebflow.llm.providers.ModelListFaces
import nebflow.neblink.core.*
import nebflow.neblink.core.FriendCodecs.given
import nebflow.neblink.misc.*
import nebflow.neblink.relay.*
import nebflow.neblink.sync.*
import nebflow.service.ConfigService
import nebflow.shared.{LlmProtocol, NebflowServiceConfig, PathUtil}
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.dsl.io.*
import org.http4s.headers.{Authorization, Location, `Content-Type`}
import org.http4s.server.websocket.WebSocketBuilder2
import org.http4s.websocket.WebSocketFrame
import org.typelevel.ci.{CIString, CIStringSyntax}

import scala.concurrent.duration.*

/**
 * 在线状态域(presence):原 RestApiRoutes.presenceWsRoutes 的全部 case 逐字迁入
 * (presence WS 受理臂 + teams/agents/plugins/social/team-rules/provider/daemons
 * 等 REST 臂),行为保持;经 RestApiRoutes.presenceWsRoutes 委托挂载,GatewayMain 零改动。
 */
private[gateway] object PresenceRoutes:

  /**
   * 批量星型子代理面（[[child-batch]]）单请求父数上限。
   * 面板一行最多显示几十个在册父，128 给足 3–4 轮余量；超过则要求调用方分批
   * （400，不退化成静默截断），保持「绝不悄悄丢一个父」的读面纪律。
   */
  private val MaxChildBatchIds = 128

  /**
   * 绑定即通批 (weixin bind-through, 2026-10-11): the per-channel
   * default-session whitelist — the two cards that carry a defaultSessionId
   * today (feishu since the C4 batch, weixin-ilink since the bind-through
   * batch). A new card joins by adding its channel id HERE — deliberately
   * explicit, never "any channel id".
   */
  private val DefaultSessionChannels = Set(
    nebflow.social.FeishuBridgePlugin.Name,
    nebflow.social.WeixinIlinkBridgePlugin.Name
  )

  // 每模型连接性测试（settings-panel 批 B 件）的单飞闸：同一时刻引擎侧只放行
  // 一个诊断调用（双击/多面板重复点击 → 409，前端钮在测试中本就禁用——这是
  // 服务侧的第二道闸，不是唯一闸）。
  private val modelTestGate = new ProviderModelProbe.Gate

  private val imagegenTestGate = new ImageGenProbe.Gate

  /**
   * Shared probe shell for POST /provider/test（fourfix 批 ②件起为存储配置腿
   * 与表单覆写腿两条共用）：单飞闸 → 一次最小真实调用 → 脱敏判决。
   * `sanitizePool` 覆盖一切可能被厂家错误回显的 key 材料（覆写腿的表单 key +
   * stored key；探测本体已对其入参 key 先做一轮）。
   */
  private def runProviderTest(
    protocol: LlmProtocol,
    baseUrl: String,
    apiKey: String,
    model: String,
    sanitizePool: List[String]
  ): IO[Response[IO]] =
    // worker-executor-only 批（作者令：从机禁探针/UI 模型调用）：门关闭 ⇒ 探测
    // 不出网（配置读写不受影响，只是「测试连接」这类模型面被拒）。
    if !nebflow.core.ExecutorRoleGate.allowed then
      Forbidden(
        Json.obj(
          "error" -> "executor_role_denied".asJson,
          "reason" -> s"this instance runs as a pure executor (${nebflow.core.ExecutorRoleGate.current.statusWire}); provider connectivity tests make real model calls and are refused".asJson
        )
      )
    else if !modelTestGate.tryAcquire() then
      Conflict(Json.obj("error" -> "a test for this provider is already in flight".asJson))
    else
      val verdict = IO.blocking(
        ProviderModelProbe.call(protocol, baseUrl, apiKey, model)
      )
      verdict
        .flatMap {
          case ProviderModelProbe.Verdict.Ok(latency, reply) =>
            val reply2 = sanitizePool.foldLeft(reply)((acc, k) => ProviderModelProbe.sanitize(acc, k))
            Ok(
              Json.obj(
                "ok" -> true.asJson,
                "latencyMs" -> latency.asJson,
                "reply" -> reply2.asJson
              )
            )
          case ProviderModelProbe.Verdict.Failed(detail) =>
            // 可诊断错误文本（服务侧脱敏后）——面板红 ✗ + 详情位的显示面。
            val detail2 = sanitizePool.foldLeft(detail)((acc, k) => ProviderModelProbe.sanitize(acc, k))
            Ok(Json.obj("ok" -> false.asJson, "error" -> detail2.asJson))
        }
        .guarantee(IO.blocking(modelTestGate.release()))

  // ── 远端尾拉单飞缓存（输出查看补全批 2026-10-25）────────────────────────
  //
  // remote-output 轮询的防叠加面：同 jobId 1.5s 内的重复拉取（多面板 / 双开卡）
  // 直接回放缓存读数——对端不被连续 tail 轰炸。失败读数同缓存（设备离线时
  // 前端 3s 轮询不至于每次都打满完整超时）。进程内存态（重启即空，无害）。
  private val subagentSnapshotCache =
    new java.util.concurrent.ConcurrentHashMap[String, (Long, Set[String], String, Json)]()

  private val remoteTailCache: Ref[IO, Map[String, (Long, Json)]] = Ref.unsafe(Map.empty)
  private val RemoteTailMinIntervalMs: Long = 1500L

  private def cachedRemoteTail(jobId: String, nowMs: Long): IO[Option[Json]] =
    remoteTailCache.get.map(_.get(jobId).collect { case (at, body) if nowMs - at < RemoteTailMinIntervalMs => body })

  private def putRemoteTailCache(jobId: String, nowMs: Long, body: Json): IO[Unit] =
    remoteTailCache.update(m => m.updated(jobId, (nowMs, body)))

  private def unavailableRemoteTail(
    jobId: String,
    deviceName: String,
    outputPath: String,
    reason: String,
    reasonKind: String
  ): Json =
    Json.obj(
      "taskId" -> jobId.asJson,
      "status" -> "running".asJson,
      "available" -> false.asJson,
      "reason" -> reason.asJson,
      "reasonKind" -> reasonKind.asJson,
      "deviceName" -> deviceName.asJson,
      "outputPath" -> outputPath.asJson
    )

  /**
   * presence WS 判死参数（conn-guard 僵尸会话回收批 · 台账 #950 旁支 2026-10-26；
   * #960 起改指共享真源 [[WsZombieGuard.Liveness]]，def 形态兼容既有构造点）。
   *
   *   - `tick`：心跳拍 = **既有** ping 节拍（原实现即 10s），判死检查只挂在同一
   *     拍上 —— 零新增 wall-clock 轮询（红线：不新增独立计时面）。
   *   - `deadAfter`：连续无入站帧判死阈值。生产默认 30s = 3 × tick：容忍连续
   *     两拍 pong 丢失（网络抖动），第三拍仍无任何入站帧才判死。所有本端点的
   *     合法对端（nebflow 引擎互联，[[nebflow.neblink.relay.NeblinkPresenceService]]
   *     监听器）对服务端 ping 必回 pong ⇒ 健康连接入站帧间隔 ≤ tick，永不误杀。
   */
  def PresenceWsLiveness(
    tick: FiniteDuration = 10.seconds,
    deadAfter: FiniteDuration = 30.seconds
  ): WsZombieGuard.Liveness =
    WsZombieGuard.Liveness(tick, deadAfter)

  /**
   * presence WS 会话的收发流（[[presenceWsStreams]] 产物，路由侧交 `wsb.build`）。
   *
   * `close`（per-device 顶替批 2026-10-28）：外部关闭会话的动作——内部直接完成
   * 该会话的 `deadSig`，双侧收口（send/receive 同 ember scope 终结）与判死回收
   * 同路径。幂等；被顶替的旧会话经 [[PresenceSessionRegistry]] 的 `finish`
   * 代际判定后跳过 removePeer。
   */
  final case class PresenceWsStreams(
    send: Stream[IO, WebSocketFrame],
    receive: Pipe[IO, WebSocketFrame, Unit],
    close: IO[Unit] = IO.unit
  )

  /**
   * presence WS 会话收发流装配单点（僵尸会话回收批 2026-10-26）。
   *
   * 泄漏法证（「客户端已断、服务端未回收」）：原实现服务端每 10s 发 ping，但
   * 收流侧对 pong 及一切入站帧零追踪（`case _ => IO.unit`）——half-open 僵尸
   * （对端消失且无 FIN/RST 到达，如休眠唤醒/组网抖动/重连风暴）的收流永不
   * 终结 ⇒ finalizer（removePeer / releaseWs）永不执行 ⇒ per-ip 槽位永久泄漏；
   * 64 槽灌满后 [[ConnGuard.checkWs]] 以 per-ip-cap 拒掉该 IP 的一切新连接
   * （即现场「presence WS upgrade rejected reason=per-ip-cap」的直接成因）。
   *
   * 修复三层：
   *
   *   1. 关闭帧 / TCP 层（结构保证）：acquire 移进**会话 fs2 scope**（升级完成
   *      后才计槽），release 与之配对在同一 scope —— 客户端 close/EOF/异常断开
   *      ⇒ 收流终结 ⇒ 回减必达。同时补掉 R-1b「入账在 build 前」留下的第三个
   *      幽灵洞：response 已产出而 upgrade 会话未起跑（101 写失败/客户端中途
   *      消失）时 finalizer 无处挂载 ⇒ 计数永久泄漏；现 acquire 未起跑即未发生。
   *   2. 判死回收（half-open 兜底）：入站活跃钟（任何入站帧即触碰，pong 亦然）
   *      + 既有心跳拍上判死（零新增计时面）——连续 `deadAfter` 无入站帧 ⇒
   *      `deadSig` 双侧直达：send 侧终结（ember 对 send 终结写 close 帧，对端
   *      同步收场）+ receive 侧自身 `interruptWhen` 中断 ⇒ 第 1 层的 finalizer
   *      回减与 removePeer 必达（不依赖 ember 装配的 concurrently 中断方向，
   *      fs2 3.11 实测：后台流终结不中断前台——见实现内 🔴 方向注记）。
   *   3. 对账面（计数 ↔ 实活 socket）：配对由结构保证（acquire/release 同
   *      scope，恰好一次）；每次判死回收经 `onZombieRecycle(silentMs)` 留审计
   *      行（ip/device/沉默时长），per-ip 槽位随回收立即复纳 —— 漂移在结构上
   *      不可再积累。
   */
  def presenceWsStreams(
    connGuard: ConnGuard,
    ip: String,
    deviceId: String,
    removePeer: String => IO[Unit],
    handleData: Json => IO[Unit],
    onZombieRecycle: Long => IO[Unit],
    liveness: WsZombieGuard.Liveness = PresenceWsLiveness()
  ): IO[PresenceWsStreams] =
    Queue.unbounded[IO, Option[WebSocketFrame]].flatMap { sendQueue =>
      // 僵尸回收装配收敛至共享核 [[WsZombieGuard]]（#960 console 面平移批）——
      // 入站活跃钟 + tick 拍判死 + deadSig 双侧直达 + acquire/release 会话 scope
      // 结构配对，presence/console 两面同一装配核，差异只在接线参数（本面：
      // tick 拍兼任既有服务端 ping 节拍；send 侧终结走 sendQueue None 终结符）。
      WsZombieGuard.open(liveness).map { zombie =>
        val pingFrame = WebSocketFrame.Text("""{"type":"ping"}""")

        // 心跳腿 = 既有 10s ping 拍；判死检查挂同一拍。判死 ⇒ 审计行（调用方
        // onZombieRecycle）+ 向出站队列投 None 终结符（queued ⇒ send 终结，ember
        // 对 send 终结的处置 = 写 close 帧——对端同步收场）+ deadSig 打点（receive
        // 侧直达中断，见下）⇒ 槽位凭据回减与 removePeer 必达。
        val heartbeat = zombie.heartbeat(Some(pingFrame)) { silentMs =>
          onZombieRecycle(silentMs).handleErrorWith(_ => IO.unit) *> sendQueue.offer(None)
        }

        val queued = Stream.fromQueueNoneTerminated(sendQueue)
        val send: Stream[IO, WebSocketFrame] = queued.merge(heartbeat)

        // 共享会话作用域收流装配：acquire/release 结构配对（恰好一次）+ 入站帧
        // 触碰活跃钟 + deadSig 直达中断（🔴 方向注记见 WsZombieGuard）。面内保留：
        // presence 线路协议（ping→pong / data）与 removePeer finalizer。
        val receive: Pipe[IO, WebSocketFrame, Unit] = zombie.guardedReceive(
          connGuard.acquireWs(ip),
          connGuard.releaseWs
        ) { frames =>
          frames
            .evalMap {
              case WebSocketFrame.Text(text, _) =>
                parser.parse(text).toOption match
                  case Some(json) =>
                    json.hcursor.downField("type").as[String].getOrElse("") match
                      case "ping" =>
                        sendQueue.offer(Some(WebSocketFrame.Text("""{"type":"pong"}""")))
                      case "data" =>
                        val payload = json.hcursor.downField("payload").focus.getOrElse(Json.Null)
                        handleData(payload)
                      case _ => IO.unit // pong 等：活跃钟已触碰，零语义处理
                  case None => IO.unit
              case _ => IO.unit
            }
            .onFinalize(removePeer(deviceId))
        }

        PresenceWsStreams(
          send,
          receive,
          close = zombie.deadSig.complete(()).void
        )
      }
    }
  end presenceWsStreams

  /**
   * 状态派生可见性词（阶段②：表态端点的回执读数单点；`active` / `history`）。
   * 纯读投影（[[nebflow.core.delegate.DelegateVisibility.readOf]]），读失败保守回落
   * `active`（宁可见勿隐藏）。
   */
  private def visibilityWord(id: String): String =
    try nebflow.core.delegate.DelegateVisibility.readOf(id).windowWord
    catch case _: Throwable => "active"

  /**
   * dynload-layer2 第二层挂载编排（`stand plugin mount` → POST /api/plugins/mount）。
   * 守门链 + **标准权限卡** + acquire + 账本记账 + 会话通知，全部显式失败
   * （fail-closed）：拒绝 / 超时 / acquire 失败 ⇒ 账本零写入。挂载语义与参数见路由
   * 注释与 [[nebflow.core.plugin.SessionPluginMounts]]。
   *
   * 2026-12-12 作者令（插件挂载审批统一）：「这个插件加载改为跟权限卡一样，如果全部
   * 放行之后，就应该不弹卡，然后处理逻辑也要和权限卡保持一致，包括超时等」。
   * 改前本编排自带一套询问语义（无条件出卡、CLI 私房 `waitSecs`、超时发
   * `CloseRequest` 销毁槽位、dangerLevel 写死 1）——同一件事两套机制，全部放行档也
   * 弹卡。现收敛到标准工具审批链的同一批单点，本文件不再自判档位、不自组卡帧、
   * 不自带计时器：
   *   ① 档位判定 = `ToolReversibility.askReason`（全部放行档 ⇒ None ⇒ **不弹卡**直接
   *      放行；其余档位 ⇒ 出卡）——与 `AgentSessionExecution` 的工具判定同一函数；
   *   ② 卡帧 = `PermissionCardDetail.frame`（与标准工具卡同一组装点）；
   *   ③ 有界等待 = `AgentCore.awaitPermissionDecisionBounded` +
   *      `AgentCore.permissionWaitTimeoutMs`（`NEBFLOW_PERMISSION_WAIT_TIMEOUT_SEC`）；
   *   ④ 超时撤卡 = `InteractionHub.markWaitTimedOut`（`TimeoutRequest`：槽位保留、
   *      卡片可迟到作答），且迟到「允许」仍会补做挂载（见 [[mountAfterCard]]）。
   */
  private def mountPluginIntoSession(
    session: String,
    plugin: String,
    sharedResources: nebflow.agent.SharedResources
  ): IO[Response[IO]] =
    val cfg = nebflow.core.DynamicToolLoadConfig.snapshot()
    if !cfg.agentLoad then
      BadRequest(Json.obj("error" -> "dynamic plugin loading is disabled (dynload.agentLoad.enabled=false)".asJson))
    else
      (for
        reg <- sharedResources.agentRegistry.get
        recordOpt = reg.get(session)
        isTemp <-
          if recordOpt.isDefined || sharedResources.sessionStore == null then IO.pure(false)
          else nebflow.agent.BotIdentityResolver.isTempSession(Some(session), sharedResources.sessionStore)
        sessionLive = recordOpt.isDefined || isTemp
        // 卡面与答复按 root 桶路由（sendPermissionRequest 同款回退：root 缺省 = 会话自身）。
        rootSessionId = recordOpt
          .map(_.rootSessionId)
          .filter(_.nonEmpty)
          .getOrElse(session)
        layer2Names = nebflow.core.plugin.SessionPluginMounts.mountedPluginNames(session)
        spawnIds = nebflow.core.plugin.DynLoadObservation.lastObservedServerIds(session)
        resolved =
          if !sessionLive then
            IO.pure(
              Left(s"unknown session '$session' — mount requires a live session (cross-session refusals are by design)")
            )
          else nebflow.core.plugin.PluginRegistry.resolve(plugin)
        res <- (for
          p <- resolved.flatMap {
            case Left(err) =>
              IO.raiseError[nebflow.core.plugin.PluginRegistry.PluginDef](new IllegalArgumentException(err))
            case Right(pok) => IO.pure(pok)
          }
          _ <- nebflow.core.plugin.SessionPluginMounts.guard(Right(p), agentLoadOn = cfg.agentLoad) match
            case Left(err) => IO.raiseError[Unit](new IllegalArgumentException(err))
            case Right(_) => IO.unit
          // 幂等面（R1/R2）：账本已挂 or spawn 静态授予已覆盖 ⇒ no-op 回执（不重复
          // acquire、不重复出卡、账本零变更）。
          pre <- IO(
            layer2Names.contains(p.name) || nebflow.core.plugin.SessionPluginMounts.isPluginCoveredBy(p, spawnIds)
          )
          _ <- IO(
            nebflow.core.plugin.SessionPluginMounts.audit(
              nebflow.core.plugin.DynLoadObservation.MountRequest,
              session,
              p.name,
              Map("source" -> "cli/rest")
            )
          )
          outcome <-
            if pre then
              IO.pure(
                Right(
                  Json.obj(
                    "status" -> "already-mounted".asJson,
                    "plugin" -> p.name.asJson,
                    "detail" -> "this plugin is already mounted for the session (idempotent no-op, ledger unchanged)".asJson
                  )
                )
              )
            else mountAfterCard(session, rootSessionId, p, recordOpt.map(_.ref), sharedResources)
        yield outcome)
          .flatMap {
            case Right(json) => Ok(json)
            case Left(err) => BadRequest(Json.obj("error" -> err.asJson))
          }
          .handleErrorWith { e =>
            // 守门腿的显式拒绝（guard Left / 未知会话）以 raiseError 走错误通道——
            // 收敛成可读 400 回执（CLI 的 Error 显示面同文），不外溢成 500。
            BadRequest(Json.obj("error" -> (if e.getMessage == null then "mount refused" else e.getMessage).asJson))
          }
      yield res
    )

  /**
   * 挂载的**审批腿**（标准权限卡机制的唯一接线处）：档位判定 ⇒ （全部放行档）直接
   * 挂载 /（其余档位）标准卡 ⇒ 同一有界等待 ⇒ 同一超时撤卡 ⇒ 挂载或失败关闭。
   * 零私房计时器、零自组帧、零自判档位。
   */
  private def mountAfterCard(
    session: String,
    rootSessionId: String,
    p: nebflow.core.plugin.PluginRegistry.PluginDef,
    agentRef: Option[nebflow.actor.ActorRef[nebflow.actor.AgentCommand]],
    sharedResources: nebflow.agent.SharedResources
  ): IO[Either[String, Json]] =
    sharedResources.effectiveSafetyModeFor(Some(session)).flatMap { mode =>
      val modeStr = nebflow.core.SafetyMode.toString(mode)
      val rid = nebflow.shared.InteractionRequestId.forPermission()
      val call = nebflow.shared.ToolCall(
        id = rid,
        name = nebflow.core.ToolReversibility.SessionPluginMountToolName,
        input = JsonObject("plugin" -> Json.fromString(p.name), "session" -> Json.fromString(session))
      )
      nebflow.core.ToolReversibility.askReason(call.name, call.input, mode) match
        case None =>
          // 全部放行档：与标准工具判定同一个函数给出的「不需要人工放行」⇒ 不弹卡。
          mountApproved(session, p, agentRef, sharedResources, approval = "auto-all（全部放行档，不弹卡）")
        case Some(gateReason) =>
          sharedResources.interactionHubRef.get.flatMap {
            case None =>
              // Hub 不在场（早期 boot / 特殊测试装配）⇒ fail-closed：确认卡不可达
              // = 需要人工放行的档位下挂载不可用，绝不静默放行（不自行放宽）。
              IO.pure(Left("interaction hub unavailable — the permission card cannot be shown; mount refused"))
            case Some(hub) =>
              // 理由 = 判定闸给的理由（闸名/规则 id 出自 ToolReversibility），人话标签
              // 由挂载侧按具体插件补全（卡面说清「挂哪个插件进哪个会话」）。
              val reason = gateReason.copy(label = s"把插件 ${p.name} 挂进会话（工具/技能/MCP 授权一并生效，下一轮起可用）")
              val permDetail = nebflow.core.PermissionCardDetail.build(
                call,
                cwd = "",
                mode = mode,
                reason = Some(reason),
                isRemoteExec = false,
                deviceName = "local",
                diffPreview = None
              )
              val permJson = nebflow.core.PermissionCardDetail.frame(
                call,
                mode,
                summary = s"Plugin mount: ${p.name} → session $session",
                permDetail
              )
              val deferred = cats.effect.Deferred.unsafe[IO, Boolean]
              // 卡面档位 = 会话「不再弹此卡」的判据所在：非全部放行档 ⇒ 前端按标准递进
              // 链给出「允许并全部放行」选项（chat.js 的同一处梯子），点了就把全局档位
              // 落成 auto-all ⇒ 后续挂载走上面的 None 腿，不再弹卡。
              // 等待上限与标准工具卡**同一个读点**（不再有 CLI `--wait-secs` 第二条时间轴）。
              val waitMs = AgentCore.permissionWaitTimeoutMs
              (hub ! nebflow.actor.InteractionHubCommand.Request(
                nebflow.actor.InteractionRequest(
                  requestId = rid,
                  kind = nebflow.actor.InteractionKind.Permission,
                  payload = permJson,
                  reply = nebflow.actor.InteractionReply.PermissionReply(deferred),
                  rootSessionId = rootSessionId,
                  sourceAgent = nebflow.core.ToolReversibility.SessionPluginMountToolName + " (host-synthesized)",
                  sourceSession = session
                )
              )) *>
                AgentCore
                  .awaitPermissionDecisionBounded(
                    deferred,
                    waitMs,
                    nebflow.agent.InteractionHub.markWaitTimedOut(Some(hub), Some(rid))
                  )
                  .flatMap {
                    case AgentCore.PermissionWaitOutcome.Answered(true) =>
                      mountApproved(session, p, agentRef, sharedResources, approval = s"card（$modeStr 档人工放行）")
                    case AgentCore.PermissionWaitOutcome.Answered(false) =>
                      IO(
                        nebflow.core.plugin.SessionPluginMounts.audit(
                          nebflow.core.plugin.DynLoadObservation.MountDenied,
                          session,
                          p.name,
                          Map("reason" -> "card-denied", "mode" -> modeStr)
                        )
                      ).as(
                        Left(
                          s"${AgentCore.denialMessage(call.name, 1)} — plugin '${p.name}' was not mounted"
                        )
                      )
                    case AgentCore.PermissionWaitOutcome.TimedOut(afterMs) =>
                      IO(
                        nebflow.core.plugin.SessionPluginMounts.audit(
                          nebflow.core.plugin.DynLoadObservation.MountDenied,
                          session,
                          p.name,
                          Map("reason" -> "card-timeout", "mode" -> modeStr)
                        )
                      ) *>
                        // 迟到批准仍生效（与标准工具卡同一契约：超时只标记、槽位与卡片保留，
                        // 用户之后点「允许」照样落地）。本次 HTTP 回执已按失败关闭收口，迟到
                        // 的放行由这条后台腿补做挂载并通知会话；迟到的「拒绝」= 无动作。
                        // 后台腿与 hub 槽位同寿（作答即结束；槽位随会话关闭回收，fiber 由
                        // 进程退出回收——一笔挂起 fiber 的代价，远小于「点了允许却什么都没发生」）。
                        deferred.get
                          .flatMap { approved =>
                            if approved then
                              mountApproved(
                                session,
                                p,
                                agentRef,
                                sharedResources,
                                approval = s"card-late（$modeStr 档迟到放行）"
                              ).void
                            else IO.unit
                          }
                          .start
                          .void
                          .as(
                            Left(
                              AgentCore.permissionWaitTimedOutMessage(
                                afterMs,
                                s"—— 插件 '${p.name}' 本次未挂载（卡片保留，迟到点「允许」会在后台补挂）"
                              )
                            )
                          )
                  }
          }
    }

  /**
   * 挂载的**执行腿**（审批通过后与全部放行档共用）：acquire 按需启动 MCP ＋ 账本
   * 记账（单调幂等）＋ ImmediateInput 会话通知 ＋ 审计。`approval` 只进审计（可归因）。
   */
  private def mountApproved(
    session: String,
    p: nebflow.core.plugin.PluginRegistry.PluginDef,
    agentRef: Option[nebflow.actor.ActorRef[nebflow.actor.AgentCommand]],
    sharedResources: nebflow.agent.SharedResources,
    approval: String
  ): IO[Either[String, Json]] =
    sharedResources.pluginMcp.acquire(session, List(p)).flatMap {
      case Left(err) =>
        IO(
          nebflow.core.plugin.SessionPluginMounts.audit(
            nebflow.core.plugin.DynLoadObservation.MountDenied,
            session,
            p.name,
            Map("reason" -> "acquire-failed", "detail" -> err.take(200), "approval" -> approval)
          )
        ).as(Left(s"plugin MCP acquire failed — nothing mounted: $err"))
      case Right(grant) =>
        val rec = nebflow.core.plugin.SessionPluginMounts.recordFrom(session, p, grant.serverIds)
        nebflow.core.plugin.SessionPluginMounts.record(rec) match
          case mounted: nebflow.core.plugin.SessionPluginMounts.Mounted =>
            // 会话通知（ImmediateInput：turn 边界注入，Idle 唤醒）——工具面下一腿
            // 装配生效（StaticWire 批量）。tell 串链（ActorRef.! 返回 IO，裸语句不投递）。
            agentRef
              .map { ref =>
                ref ! nebflow.actor.AgentCommand.ImmediateInput(
                  text =
                    s"<system-reminder>\nPlugin '${p.name}' was mounted into this session via `stand plugin mount`. " +
                      "Its tools are in your tools array from your next turn; use `stand plugin available` to review. " +
                      s"Skills: ${
                          if rec.skills.isEmpty then "none"
                          else rec.skills.map(_.id).mkString(", ")
                        }.\n</system-reminder>",
                  source = Some("dynload-mount"),
                  eventType = Some("plugin-mounted"),
                  fromUser = false
                )
              }
              .getOrElse(IO.unit) *>
              IO(
                nebflow.core.plugin.SessionPluginMounts.audit(
                  nebflow.core.plugin.DynLoadObservation.MountApproved,
                  session,
                  p.name,
                  Map(
                    "serverIds" -> grant.serverIds.mkString(","),
                    "tools" -> rec.toolNames.mkString(","),
                    "approval" -> approval
                  )
                )
              ).as(
                Right(
                  Json.obj(
                    "status" -> "mounted".asJson,
                    "plugin" -> p.name.asJson,
                    "serverIds" -> grant.serverIds.asJson,
                    "tools" -> rec.toolNames.asJson,
                    "skills" -> rec.skills.map(_.id).asJson,
                    "approval" -> approval.asJson,
                    "detail" -> "tools join the tools array on the session's next turn (batch load)".asJson
                  )
                )
              )
          case _: nebflow.core.plugin.SessionPluginMounts.AlreadyMounted =>
            IO.pure(
              Right(
                Json.obj(
                  "status" -> "already-mounted".asJson,
                  "plugin" -> p.name.asJson,
                  "detail" -> "concurrent mount already recorded (idempotent, ledger unchanged)".asJson
                )
              )
            )
    }

  def routes(wsb: WebSocketBuilder2[IO], ctx: RestApiCtx): HttpRoutes[IO] =
    import ctx.*

    /**
     * Feishu scan-bind session manager (feiscanbind batch, 2026-09-27): carries
     * the single-flight registry for POST …/scan-bind/begin and the read-only
     * status projection for GET …/scan-bind/status. The SDK leg stays behind
     * the production thunk; the activation leg is the ONE sync point
     * ([[nebflow.social.FeishuBridgePlugin.sync]]) — identical wiring to the
     * save endpoint's resync below, so runtime state is never assembled two
     * different ways.
     *
     * LAZY on purpose (two distinct reasons, both load-bearing):
     *   - construction reads `sharedResources.bridgeManager`, and the gateway
     *     route harnesses that only exercise the agents arms build a
     *     `RestApiRoutes` with `sharedResources = null` (the /agents and /model
     *     route specs, e.g. `AgentPanelConvergenceSpec` / `ModelChainRoutesSpec`).
     *     An eager val would NPE those arms the moment `presenceWsRoutes` is
     *     mounted — a spec-only de-registration, not a behavior change.
     *   - the single-flight registry must outlive a single request (one manager
     *     per mounted routes value, exactly the class-member lifetime it had
     *     before the domain split), so it cannot move inside the handler.
     */
    lazy val feishuScanBind = new nebflow.social.FeishuScanBind(
      PathUtil.dataRoot,
      registerFn = nebflow.social.FeishuScanBind.sdkRegister,
      activate =
        sharedResources.bridgeManager.fold(IO.unit)(m => nebflow.social.FeishuBridgePlugin.sync(m, PathUtil.dataRoot))
    )

    /**
     * Weixin scan-bind session manager (weixin-scanbind batch, 2026-10-03):
     * the SAME begin/status face the feishu card ships, keyed to the
     * weixin-ilink channel. The QR leg stays behind the production
     * [[nebflow.social.WeixinIlinkScanBind.sidecarLogin]] thunk (the official
     * plugin's side-car owns the login); the activation leg OPENS with the
     * ONE sync point ([[nebflow.social.WeixinIlinkBridgePlugin.sync]]) —
     * identical wiring to the weixin save endpoint's resync, so runtime state
     * is never assembled two different ways — and then appends the 绑定即通
     * follow-up legs (weixin bind-through batch, 2026-10-11: the
     * defaultSessionId write + the sidecar provision; bind-transactional 批,
     * 2026-10-20: the provision leg is retry+liveness-gated, and a provision
     * failure that survives every attempt ROLLS THE BINDING BACK — card
     * defaultSessionId cleared, bridge revoked, `bindError` written — before
     * the binding lands `Failed` with the failed steps: a half-bound state is
     * unreachable. The sync leg's raise semantics are unchanged). LAZY for the
     * same two reasons as [[feishuScanBind]] above (spec-only null manager +
     * one registry per mounted routes value).
     */
    lazy val weixinScanBind = new nebflow.social.WeixinIlinkScanBind(
      PathUtil.dataRoot,
      loginFn = nebflow.social.WeixinIlinkScanBind.sidecarLogin(PathUtil.dataRoot),
      ensureSidecar =
        nebflow.social.WeixinSidecarSupervisor.ProductionOps.ensureForBinding(PathUtil.dataRoot, Some(gatewayPort)),
      activate = nebflow.social.WeixinBindAutoWire.productionActivate(
        sharedResources.bridgeManager,
        PathUtil.dataRoot,
        listSessions = () => sessionStore.listSessions,
        gatewayPort = gatewayPort
      )
    )

    // ── Daemon config-panel helpers (daemonpanel Phase A) ──────────────────
    //
    // 以下三个助手随 daemonpanel 端点一波自 RestApiRoutes 类内迁入本域(形态为
    // **迁移**而非逐字搬运:原为类内 private def,直接取类字段 configRef / logger;
    // 此处为 routes 局部 def,层级不变地经 `import ctx.*` 取同两个成员,调用面仅
    // 三类 config-panel 端点 + GET /daemons 的 hasConfigPanel 旗)。

    /**
     * Read a `kind:"web"` panel's `htmlFile` so the HOST can carry the document
     * into `srcdoc` and inject the local `<meta CSP>` (F-7).
     *
     * Why the host carries it instead of pointing an iframe at a URL: the
     * browser-facing `/api/nf-file` whitelist deliberately omits `html`/`htm`,
     * so there is no URL that serves a panel document — and even if there were,
     * a cross-origin/standalone document cannot be given a `<meta CSP>` by its
     * embedder. Reading the bytes host-side is the only path on which the policy
     * can actually be attached.
     *
     * 🔴 ONE path judge, no second policy: each candidate is resolved to a
     * realpath and put through the SAME credential-namespace ladder as
     * `/api/nf-file` ([[nebflow.gateway.NfFilePolicy.nfVerdictForRealLayer]] —
     * the ladder that used to be reached as `WebSocketRoutes.*` before the
     * Phase-5 decoupling moved it into `NfFilePolicy`). Only the extension LEG
     * differs — that endpoint answers for browser-renderable asset types, while
     * a panel document is `html`/`htm`. Reading the refusing layer from the
     * single source (instead of re-implementing the ladder) is exactly the
     * pattern that function documents: a path refused for a
     * credential/namespace/inode reason is refused here too, and only a
     * `FileType` refusal may be re-judged against `PanelHtmlExtensions`.
     *
     * Candidate roots follow the two namespaces the endpoint can serve (the
     * design's "servable namespace" requirement): `<dataRoot>/<htmlFile>` and the
     * project's own `.nebflow/<htmlFile>`. A relative `htmlFile` cannot escape
     * either root lexically (`..` is rejected by the validator, and the realpath
     * ladder re-checks the result) — and a symlink out of an allowlisted subtree
     * is refused by the namespace layer, not followed.
     *
     * Fail-closed: every refusal is a `Left`, and an oversized document is refused
     * rather than truncated (truncation could drop the panel's own closing tags).
     */
    def readPanelHtml(htmlFile: String): IO[Either[String, String]] =
      IO.blocking {
        val policy = nebflow.gateway.NfFilePolicy.NfPathPolicy.current()
        val roots = List(
          java.nio.file.Paths.get(PathUtil.dataRoot.toString),
          java.nio.file.Paths.get(os.pwd.toString).resolve(".nebflow")
        )
        def extOf(p: java.nio.file.Path): String =
          val name = p.getFileName.toString
          val dot = name.lastIndexOf('.')
          if dot < 0 then "" else name.substring(dot + 1).toLowerCase

        // The first candidate that EXISTS decides: a denial is final, never
        // "shop the next root until one gets past the judge".
        val existing = roots.map(_.resolve(htmlFile).normalize()).find { p =>
          java.nio.file.Files.exists(p) && java.nio.file.Files.isRegularFile(p)
        }
        existing match
          case None => Left(s"panel file not found: $htmlFile")
          case Some(lexical) =>
            val real =
              try Right(lexical.toRealPath())
              catch case e: Throwable => Left(s"panel file could not be resolved: ${e.getMessage}")
            real match
              case Left(err) => Left(err)
              case Right(r) =>
                nebflow.gateway.NfFilePolicy.nfVerdictForRealLayer(r, policy) match
                  case Some((layer, denied)) if layer != nebflow.gateway.NfFilePolicy.NfDenyLayer.FileType =>
                    // Namespace / credential / credential-inode refusal is FINAL:
                    // `secrets/*.html`, a hard link to a credential file, or any
                    // path outside the servable namespaces never becomes a panel.
                    Left(s"panel file refused ($layer): ${denied.message}")
                  case _ =>
                    val name = r.getFileName.toString
                    val ext = extOf(r)
                    val size = java.nio.file.Files.size(r)
                    if !DaemonPanelSchema.PanelHtmlExtensions.contains(ext) then
                      Left(s"panel file must be .html/.htm (got '$name')")
                    else if size > DaemonPanelSchema.MaxPanelHtmlBytes then
                      Left(s"panel file is too large: $size bytes > ${DaemonPanelSchema.MaxPanelHtmlBytes}")
                    else Right(new String(java.nio.file.Files.readAllBytes(r), java.nio.charset.StandardCharsets.UTF_8))
            end match
        end match
      }.handleErrorWith(e => IO.pure(Left(s"panel file could not be read: ${e.getMessage}")))

    /**
     * Is this daemon's config panel actually usable right now?
     *
     * The single answer behind both `hasConfigPanel` (the row button, F1/C7) and
     * the config-panel endpoints (F-8 fail-closed): a declaration that does not
     * validate is hidden, and so is a `kind:"web"` + `htmlFile` declaration whose
     * file cannot be carried. Sharing one question is what keeps the button and
     * the endpoint from disagreeing (a button that always answers 409 is not a
     * fail-closed hidden entry).
     */
    def panelUsable(
      cfg: Option[DaemonConfig],
      svcCfg: NebflowServiceConfig
    ): IO[Option[DaemonPanelSchema.Declaration]] =
      cfg.flatMap(_.configPanel) match
        case None => IO.pure(None)
        case Some(raw) =>
          DaemonPanelSchema.validate(raw, DaemonPanelSchema.allowWeb(svcCfg.daemonPanel)) match
            case Left(_) => IO.pure(None)
            case Right(decl) =>
              decl.htmlFile match
                case None => IO.pure(Some(decl))
                case Some(f) => readPanelHtml(f).map(_.toOption.map(_ => decl))

    /**
     * Resolve a daemon id to its validated config-panel declaration.
     *
     * Shared by the three config-panel endpoints so their degradation is
     * uniform and mechanical:
     *   - daemon unknown                    -> 404
     *   - no `configPanel` key              -> 409 `no config panel`   (F-8)
     *   - declaration fails validation      -> 409 `no config panel`   (F-8,
     *     fail-closed: an invalid declaration is hidden, never partially used)
     *   - `kind:"web"` without the explicit  -> 409 `no config panel`   (F-5/F-9,
     *     nebflow.json switch                    default-closed escape hatch)
     *   - `kind:"web"`+`htmlFile` unreadable -> 409 `no config panel`   (F-7,
     *     fail-closed: an unusable panel document hides the entry too)
     */
    def daemonPanelContext(
      daemonId: String
    ): IO[Either[Response[IO], (DaemonPanelSchema.Declaration, DaemonConfig)]] =
      // Bare `Response` values (not the DSL constructors, which yield
      // `IO[Response[IO]]`) so callers can uniformly `IO.pure` the error branch.
      def jsonResponse(status: Status, body: Json): Response[IO] =
        Response[IO](status).withEntity(body)
      val noPanel: Response[IO] =
        jsonResponse(
          Status.Conflict,
          Json.obj("error" -> "no config panel".asJson, "id" -> daemonId.asJson)
        )
      new DaemonStore().load().flatMap { configs =>
        configs.find(_.id == daemonId) match
          case None =>
            IO.pure(Left(jsonResponse(Status.NotFound, Json.obj("error" -> s"Daemon '$daemonId' not found".asJson))))
          case Some(cfg) =>
            if cfg.configPanel.isEmpty then IO.pure(Left(noPanel))
            else
              configRef.get.flatMap { svcCfg =>
                // The SAME question behind `hasConfigPanel` (F1/C7) — so the row
                // button and these endpoints can never disagree: an unusable panel
                // is hidden from BOTH, never a button that always answers 409.
                panelUsable(Some(cfg), svcCfg).map {
                  case Some(decl) => Right((decl, cfg))
                  case None =>
                    logger.warn(s"Rejected configPanel declaration for daemon '$daemonId' (invalid or unusable)")
                    Left(noPanel)
                }
              }
      }
    end daemonPanelContext

    /**
     * 输出面 JSON 投影（delegate-ui 批 2026-10-08 抽出为**单一形状源**）：
     * `/delegates/:id/output` 增量臂与 G4 聚合单查（`GET /delegates/:id`）的 `output`
     * 头共用——两处形状漂移 = 第二权威，禁。
     */
    def externalOutputJson(o: nebflow.core.executor.ExternalOutputStore.ExternalOutput): Json =
      Json.obj(
        "taskId" -> o.taskId.asJson,
        "status" -> o.status.asJson,
        "totalBytes" -> o.totalBytes.asJson,
        "totalLines" -> o.totalLines.asJson,
        "truncated" -> o.truncated.asJson,
        "output" -> o.output.asJson,
        "nextOffset" -> o.nextOffset.asJson,
        "startedAtMs" -> o.startedAtMs.asJson,
        "finishedAtMs" -> o.finishedAtMs.asJson,
        "exitCode" -> o.exitCode.asJson,
        "errorHint" -> o.errorHint.asJson,
        "cliSessionId" -> o.cliSessionId.asJson,
        "mailboxDepth" -> o.mailboxDepth.asJson
      )

    // per-device 单会话顶替注册表（2026-10-28）：只服务下方 /neblink/presence
    // 接受面；生命周期 = 本 routes 值（与 feishuScanBind 同款「一次挂载一册」）。
    // 构造零外部依赖（不会像 sharedResources 惰性件那样 NPE 其它路由臂的 spec）。
    val presenceSessions = new PresenceSessionRegistry

    HttpRoutes.of[IO] {
      case req @ GET -> Root / "neblink" / "presence" =>
        neblinkService match
          case None => NotFound(Json.obj("error" -> "NebLink not enabled".asJson))
          case Some(ms) =>
            val remoteIp = req.remoteAddr.fold("")(a => a.toString)
            val peerDeviceId = presencePeerDeviceId(req)
            // Trust: IP list (primary) or device-ID network membership (fallback).
            // A1 (2026-09-20): the claiming id arrives in the handshake header
            // (see presencePeerDeviceId) — the legacy ?deviceId= query param is
            // still accepted for peers built before the change.
            (if ms.isTrustedPeer(remoteIp) then IO.pure(true)
             else isKnownNetworkDevice(ms, peerDeviceId, remoteIp)).flatMap {
              case false => Forbidden(Json.obj("error" -> "Not a trusted peer".asJson))
              case true =>
                if peerDeviceId.isEmpty then BadRequest(Json.obj("error" -> "Missing deviceId".asJson))
                else
                  // R-1b conn-guard：信任闸与 deviceId 校验之后、受理之前——
                  // per-IP WS 并发检查（拒 ⇒ 可见 429，不静默）。环回恒放行；
                  // NebLink 受信对端（如 100.x 组网）照常受 per-IP 上限约束
                  // （昨日灌表对端正是受信对端——信任闸不构成资源面防线）。
                  val wsIpNorm = ConnGuard.normalizeIp(req.remoteAddr)
                  connGuard.checkWs(wsIpNorm).flatMap {
                    case Some(reason) =>
                      logger.warn(s"conn-guard: presence WS upgrade rejected ip=$wsIpNorm reason=$reason") *>
                        TooManyRequests(
                          Json.obj("error" -> s"Connection guard: WebSocket limit reached ($reason)".asJson)
                        )
                    case None => // 大段受理体原缩进零改排（花括号区域经典解析）
                      val peerDeviceName = req.params.getOrElse("deviceName", "Unknown")
                      val peerPlatform = req.params.getOrElse("platform", "")
                      val peerPort = req.params
                        .getOrElse("port", nebflow.shared.Defaults.brandDefaultPort.toString)
                        .toIntOption
                        .getOrElse(nebflow.shared.Defaults.brandDefaultPort)
                      val capsStr = req.params.getOrElse("capabilities", "{}")
                      val capabilities = parser.decode[Map[String, String]](capsStr).getOrElse(Map.empty)
                      val info = nebflow.neblink.core.DeviceDiscoveryInfo(
                        peerDeviceId,
                        peerDeviceName,
                        peerPlatform,
                        capabilities
                      )
                      // Silent upsert — the HTTP /neblink/announce endpoint already handles logging.
                      // Calling handleAnnounce here too produces duplicate "Peer announced" logs.
                      val peer = nebflow.shared.PeerInfo(
                        peerDeviceId,
                        peerDeviceName,
                        peerPlatform,
                        EndpointPreference.urlOf(remoteIp, peerPort),
                        capabilities = capabilities
                      )
                      ms.upsertPeer(peer).flatMap { _ =>
                        // 僵尸会话回收批（台账 #950 旁支 2026-10-26）：收发流装配收敛至
                        // [[presenceWsStreams]] 单点 —— 入站活跃钟 + 既有拍上判死 + 会话
                        // 作用域内 acquire/release 结构配对（R-1b 注记的三洞一并封死：
                        // response 已产出而 upgrade 会话未起跑的幽灵计数）。回减与
                        // removePeer 同缝必达（close / 异常断开 / 判死回收三途同归）。
                        //
                        // per-device 顶替（console-reconnect-stability 批 2026-10-28）：
                        // 同 device 新会话受理即关闭旧会话（并存连接恒 ≤1，64/64 槽位
                        // 被同设备灌满 → per-ip-cap 拨号风暴的接受面根因）；旧会话
                        // finalizer 凭代际判定跳过 removePeer，不再拍掉新注册。
                        for
                          gen <- presenceSessions.nextGen
                          streams <- PresenceRoutes.presenceWsStreams(
                            connGuard = connGuard,
                            ip = wsIpNorm,
                            deviceId = peerDeviceId,
                            // rosterflag 批（2026-12-01 设备在线态口径修复 A2 · 入站腿）：会话
                            // 收尾钩子从 removePeer（出册）改为打 offline 旗标（applyServerPeerStatus
                            // 同语义：行保留、lastSeen=0、notify 照发）。同一抖动拓扑里 WS 双向都有
                            // （诊断报告 #3609 §7 实测对端→本机入站 ESTABLISHED），只修出站腿会让
                            // 入站收尾继续把行拍出名册。代际闸（finish）语义不变：被顶替的旧会话
                            // 不得动新注册。恢复 = 名册刷新 / 入站重连的 upsert（:577）天然翻回。
                            removePeer = id =>
                              presenceSessions.finish(id, gen).flatMap {
                                case true => ms.applyServerPeerStatus(id, online = false).handleErrorWith(_ => IO.unit)
                                case false => IO.unit // 被顶替的旧会话不得动新注册
                              },
                            handleData = ms.handleDataMessage,
                            onZombieRecycle = silentMs =>
                              logger.warn(
                                s"conn-guard: presence zombie recycled ip=$wsIpNorm device=$peerDeviceId " +
                                  s"silentMs=$silentMs — slot released (heartbeat dead-detection)"
                              )
                          )
                          previous <- presenceSessions.register(peerDeviceId, gen, streams.close)
                          _ <- previous.fold(IO.unit) { closePrevious =>
                            logger.info(
                              s"conn-guard: presence session superseded device=$peerDeviceId ip=$wsIpNorm — " +
                                "previous session closed (per-device single-session)"
                            ) *> closePrevious
                          }
                          resp <- wsb
                            .build(streams.send, streams.receive)
                            .onError(_ => presenceSessions.finish(peerDeviceId, gen).void)
                        yield resp
                      }
                    // end conn-guard case None
                  } // end conn-guard checkWs flatMap
            }

      // (2026-09-20 device-face hardening batch) POST /api/flow/event was RETIRED
      // here — the classify pass recorded it as 仓内零调用点 (no FE/CLI/BE caller)
      // and the 11-route takedown was authorised by the author.

      // (团队功能删除批 team-feature-deletion-20261104 阶段 2) GET /teams/mounted
      // 在此 RETIRED：它的数据源是团队会话登记表（listMountedTeams），只有团队树
      // actor 填充；阶段 1 断掉每会话无条件建树后该表恒空，读面只剩一条
      // 「awaitRestore 等一个永不到来的信号 → 返回 {"teams":[]}」的空壳。
      // 前端零调用点（grep src/main/resources/web/：仅 ws.js:1590 一条历史注释），
      // CLI/BE 亦零调用。判定依据见
      // reports-evidence/team-feature-deletion/stage2/README.md §B。
      // 随之删除的还有树注册表的恢复等待腿（awaitRestore / markRestoreStarted /
      // signalRestoreComplete / restoreStarted / restoreDone）—— 该腿的唯一生产者
      // 是树 actor setup，唯一消费者就是本路由。阶段 3 把该注册表与团队会话登记表
      // 的本体一并删除。

      // (2026-09-20 device-face hardening batch) 11-route takedown, authorised by
      // the author: GET /running-flows, GET /flow/dag/:name, GET /teams and
      // GET /teams/status/:sessionId were RETIRED here — each was 仓内零调用点 in
      // the classify pass (no FE/CLI/BE caller). The live siblings
      // (/teams/mailbox/*, /teams/def/*, /teams/mail-queue/*,
      // /team/rules/*) are untouched. (/teams/mounted left this list in the
      // team-feature-deletion stage 2 — see the tombstone above.)

      // GET /api/chains — per-task delegate 链**行投影**（N1 刀3 · A8 读面上半：
      // #1228 stub §四.3 唯一硬依赖 + §四.4 活性提示位 = agentRegistry 快照同面携带；
      // 真源 = DelegateRegistry 持久记录 × live × terminal-verdict 判词行——投影语义
      // 与 fail-soft 纪律见 nebflow.core.project.ChainsReadFace 头注）。
      // delegate-ui 批 2026-10-08（G6 历史窗）：`?archived=1` = 只出已归档（archivedAt
      // 在册）；缺省 = 在册窗（未归档）。两窗互补零重叠。
      // #566 修复批：行投影并挂 `taskStatus`（SubAgentTaskStore 全量单遍扫批量供给
      // ——delegate 终态行的 UI 权威读数；fail-soft 空表 = 旧投影）。
      // 任务列表行重启对账批 2026-10-22：全量任务原文行随投影下传（接续引用推导
      // continuationLinks 的文本源——`continuedBy` 键）。
      case req @ GET -> Root / "chains" =>
        withAuth(req) {
          val archived = req.params.get("archived").contains("1")
          sharedResources.agentRegistry.get.flatMap { reg =>
            sharedResources.subAgentTaskStore
              .findAllTasks()
              .map(tasks => tasks -> tasks.collect { case t if t.taskId.nonEmpty => t.taskId -> t.status }.toMap)
              .handleErrorWith(_ => IO.pure((Nil, Map.empty[String, String])))
              .flatMap { case (taskRows, statuses) =>
                nebflow.core.delegate.DelegateLiveness.adopted(sharedResources.actorSystem, reg).flatMap { adopted =>
                  ChainsReadFace.rowsJson(reg, archived, statuses, taskRows, adopted).flatMap { body =>
                    // M2 缓存语义小刀（v2 §3.1 ① · 链集合行）：ETag = 载荷内容寻址。
                    // 行投影由不可变事实流组成（DelegateRegistry 落盘记录 × 台账判词行 ×
                    // 任务状态读数）——`live` 只是 {status:"running"}|null 的活性提示位
                    // （ChainsReadFace delegateJson 同源），无逐秒漂移字段 ⇒ 内容 hash
                    // 稳定（服务端本无 gen 计数器——flowMapTab.bumpGen 是前端概念）。
                    HttpCache.conditionalOk(req, body, HttpCache.ofJson(body))
                  }
                }
              }
          }
        }

      // GET /api/chain-digests —— 批量链摘要面（重启重连风暴修复批 2026-11-21）。
      // 问题（作者手机端实测 01:38）：控制台重连时对每个行键各发一次
      // `GET /api/chains/:key`（N+1 重放，单窗上千条）⇒ tunnel guard 的
      // tunnel-per-ip-cap 整桶拒掉 691 条 429，面板永远加载不齐。修法 = 让客户端
      // 用**一次**请求拿到「全部链键变没变」，只对变了的键取详情。
      // 形状：{v, fingerprint, count, digests:{key: sha16}}；`?since=<上次 fingerprint>`
      // 未变 ⇒ {v, fingerprint, unchanged:true}（重连稳态零增量体）。
      // 内容摘要 = chains 目录逐文件 sha256 前 16 位（只做变更检测，读面权威仍是
      // /api/chains/:key）。独立路径（不挤在 /chains 下）以免与 :key 段互相遮蔽。
      case req @ GET -> Root / "chain-digests" =>
        withAuth(req) {
          val since = req.params.get("since").map(_.trim).filter(_.nonEmpty)
          ChainsReadFace.chainDigestsJson(since).flatMap { body =>
            HttpCache.conditionalOk(req, body, HttpCache.ofJson(body))
          }
        }

      // GET /api/chains/:key — per-task 链视图（A8 读面下半）：record = ChainStore
      // 三行族原样（前端既有 chainFromStoreRecord 适配层的直接输入——接口形状零改动）
      // + chain = delegate 作用域 FlowMap 衍生投影（已挂载现读 / 未挂载盘面探针 / 无
      // 目录 null 降级）。404 = 查无记录；400 = 键不合法（文件名白名单，防路径穿越）。
      case req @ GET -> Root / "chains" / key =>
        withAuth(req) {
          if !nebflow.core.delegate.ChainStore.validKey(key) then
            BadRequest(Json.obj("error" -> "invalid chain key".asJson))
          else
            sharedResources.agentRegistry.get.flatMap { reg =>
              nebflow.core.delegate.DelegateLiveness.adopted(sharedResources.actorSystem, reg).flatMap { adopted =>
                ChainsReadFace.chainJson(key, reg, adopted).flatMap {
                  case None => NotFound(Json.obj("error" -> s"no delegate chain on record for key '$key'".asJson))
                  case Some(body) => Ok(body)
                }
              }
            }
        }

      // ===== Flow Editor APIs =====

      // GET /bg-tasks/:jobId/output?offset=N — background task output view
      // (2026-09-09 author request: the bg-tasks panel rows open a detail card).
      // REST GET polling over WS push: stateless byte-offset cursor (line
      // granularity — returns every line whose start offset >= offset), auth via
      // the same withAuth middleware as /api/agents/:name/model, and no 256KB
      // payloads broadcast through WsHub to every connected client. Response:
      // status / totalBytes / totalLines / truncated (tail window dropped the
      // head) / output / nextOffset (+ finishedAtMs / exitCode / errorHint when
      // terminal). 404 = unknown jobId (remote tasks and evicted retention).
      // 输出查看补全批（作者令 2026-10-25）：响应补来源/落盘面（kind/deviceName/
      // outputPath/startedAtMs/description，缺省缺席）；留存区 miss 先落盘兜底
      // （bg-task-logs/ meta+log），淘汰/重启后的旧任务照样可回看。
      case req @ GET -> Root / "bg-tasks" / jobId / "output" =>
        withAuth(req) {
          val offset = req.uri.params.get("offset").flatMap(_.toLongOption).getOrElse(0L)
          nebflow.core.tools.BgTaskOutputStore.read(jobId, offset).flatMap {
            case None =>
              NotFound(Json.obj("error" -> s"Background task '$jobId' not found or output unavailable".asJson))
            case Some(o) =>
              Ok(
                Json.obj(
                  "taskId" -> o.taskId.asJson,
                  "status" -> o.status.asJson,
                  "totalBytes" -> o.totalBytes.asJson,
                  "totalLines" -> o.totalLines.asJson,
                  "truncated" -> o.truncated.asJson,
                  "output" -> o.output.asJson,
                  "nextOffset" -> o.nextOffset.asJson,
                  "finishedAtMs" -> o.finishedAtMs.asJson,
                  "exitCode" -> o.exitCode.asJson,
                  "errorHint" -> o.errorHint.asJson,
                  "kind" -> o.kind.asJson,
                  "sourceKind" -> (if o.kind.contains("remote") then "remote-retained" else "local").asJson,
                  "deviceName" -> o.deviceName.asJson,
                  "outputPath" -> o.outputPath.asJson,
                  "startedAtMs" -> o.startedAtMs.asJson,
                  "description" -> o.description.asJson
                )
              )
          }
        }

      // GET /bg-tasks/:jobId/remote-output — 远端后台任务的输出尾窗按需拉取
      // （输出查看补全批，作者令 2026-10-25「远端任务看不到」需求②）。
      //
      // 运行中的远端任务输出只存在于对端；本面按 job 记录的 outputPath（命令
      // 重定向解析，RemoteBgOutputLog）经既有设备通道拉尾（RemoteExecutor
      // .readBgLogTail —— 对端 Bash `tail -c 64K`，P2P/relay dispatch 与远端命令
      // 执行同一族，零新 wire、零新权限口子），无需实时流，前端 ~3s 轮询拉尾。
      // 响应：available=true → output=尾窗文本 / outputPath / deviceName /
      // tailBytes / truncated；available=false → reason（无重定向路径 / 设备不
      // 可达 / executor 未初始化——面板原样降级，不再用「暂不支持」搪塞）。
      // 404 = job 已终态（注销）或未知 → 前端转 /output 收口面取终态留存。
      // 单飞缓存：同 job 1.5s 内重复拉取回放缓存读数（多面板双开卡防对端被
      // 连续 tail 轰炸），进程内存态。
      case req @ GET -> Root / "bg-tasks" / jobId / "remote-output" =>
        withAuth(req) {
          nebflow.core.tools.BgTaskRegistry.find(jobId).flatMap {
            case None =>
              NotFound(Json.obj("error" -> s"Background task '$jobId' is not running (finished or unknown)".asJson))
            case Some(t) if t.kind != "remote" =>
              NotFound(Json.obj("error" -> s"Background task '$jobId' is not a remote task".asJson))
            case Some(t) if t.outputPath.isEmpty =>
              Ok(
                Json.obj(
                  "taskId" -> jobId.asJson,
                  "status" -> "running".asJson,
                  "available" -> false.asJson,
                  "reason" -> "no output file detected in the command (needs a redirect like `> run.log 2>&1`)".asJson,
                  // 机器可读的原因类别（前端停/续轮询判据：noOutputPath/noExecutor =
                  // 永久态停止轮询；pullFailed = 暂态——设备离线/执行失败，继续重试）。
                  "reasonKind" -> "noOutputPath".asJson,
                  "deviceName" -> t.deviceName.asJson,
                  "outputPath" -> "".asJson
                )
              )
            case Some(t) =>
              val nowMs = System.currentTimeMillis()
              val offsetOpt = req.uri.params.get("offset").flatMap(_.toLongOption)
              val genOpt = req.uri.params.get("generation").filter(_.nonEmpty)
              val maxBytes = req.uri.params
                .get("maxBytes")
                .flatMap(_.toIntOption)
                .map(m => math.max(1, math.min(m, nebflow.core.tools.RemoteBgOutputLog.TailMaxBytes.toInt)).toLong)
                .getOrElse(nebflow.core.tools.RemoteBgOutputLog.TailMaxBytes)

              def legacyFallback(): IO[Response[IO]] =
                cachedRemoteTail(jobId, nowMs).flatMap {
                  case Some(cached) => Ok(cached)
                  case None =>
                    nebflow.core.tools.RemoteExecutor.current match
                      case None =>
                        Ok(
                          unavailableRemoteTail(
                            jobId,
                            t.deviceName,
                            t.outputPath,
                            "remote executor not initialized (NebLink disabled?)",
                            "noExecutor"
                          )
                        )
                      case Some(re) =>
                        re.readBgLogTail(t.deviceName, t.outputPath).flatMap {
                          case Right(text) =>
                            val body = Json.obj(
                              "taskId" -> jobId.asJson,
                              "protocol" -> "legacy-tail".asJson,
                              "status" -> "running".asJson,
                              "available" -> true.asJson,
                              "output" -> text.asJson,
                              "tailBytes" -> text
                                .getBytes(java.nio.charset.StandardCharsets.UTF_8)
                                .length
                                .toLong
                                .asJson,
                              "truncated" -> (text
                                .getBytes(java.nio.charset.StandardCharsets.UTF_8)
                                .length
                                .toLong >= nebflow.core.tools.RemoteBgOutputLog.TailMaxBytes).asJson,
                              "deviceName" -> t.deviceName.asJson,
                              "outputPath" -> t.outputPath.asJson
                            )
                            putRemoteTailCache(jobId, nowMs, body) *> Ok(body)
                          case Left(reason) =>
                            val body = unavailableRemoteTail(jobId, t.deviceName, t.outputPath, reason, "pullFailed")
                            putRemoteTailCache(jobId, nowMs, body) *> Ok(body)
                        }
                }

              offsetOpt match
                case Some(clientOffset) if nebflow.shared.SubscriptionReadFlags.remoteLogStreamEnabled =>
                  nebflow.core.tools.RemoteExecutor.current match
                    case None =>
                      Ok(
                        unavailableRemoteTail(
                          jobId,
                          t.deviceName,
                          t.outputPath,
                          "remote executor not initialized (NebLink disabled?)",
                          "noExecutor"
                        )
                      )
                    case Some(re) =>
                      re.readBgLogChunk(t.deviceName, t.outputPath, genOpt, math.max(0L, clientOffset), maxBytes)
                        .flatMap {
                          case Right(Right(chunk)) if chunk.kind == "missing" =>
                            Ok(
                              unavailableRemoteTail(
                                jobId,
                                t.deviceName,
                                t.outputPath,
                                "remote log file not yet created",
                                "pullFailed"
                              )
                            )
                          case Right(Right(chunk)) =>
                            Ok(
                              Json.obj(
                                "taskId" -> jobId.asJson,
                                "protocol" -> "stream-v1".asJson,
                                "kind" -> chunk.kind.asJson,
                                "generation" -> chunk.generation.asJson,
                                "from" -> chunk.from.asJson,
                                "next" -> chunk.next.asJson,
                                "data" -> chunk.data.asJson,
                                "more" -> chunk.more.asJson,
                                "truncated" -> chunk.truncated.asJson,
                                "status" -> "running".asJson,
                                "available" -> true.asJson,
                                "deviceName" -> t.deviceName.asJson,
                                "outputPath" -> t.outputPath.asJson
                              )
                            )
                          case Right(Left(tailText)) =>
                            Ok(
                              Json.obj(
                                "taskId" -> jobId.asJson,
                                "protocol" -> "legacy-tail".asJson,
                                "status" -> "running".asJson,
                                "available" -> true.asJson,
                                "output" -> tailText.asJson,
                                "tailBytes" -> tailText
                                  .getBytes(java.nio.charset.StandardCharsets.UTF_8)
                                  .length
                                  .toLong
                                  .asJson,
                                "truncated" -> (tailText
                                  .getBytes(java.nio.charset.StandardCharsets.UTF_8)
                                  .length
                                  .toLong >= nebflow.core.tools.RemoteBgOutputLog.TailMaxBytes).asJson,
                                "deviceName" -> t.deviceName.asJson,
                                "outputPath" -> t.outputPath.asJson
                              )
                            )
                          case Left(reason) =>
                            Ok(unavailableRemoteTail(jobId, t.deviceName, t.outputPath, reason, "pullFailed"))
                        }
                case _ =>
                  legacyFallback()
              end match
          }
        }

      // ===== External delegate faces（external-executors 批 #1225）========

      // GET /delegates/:id/output?offset=N — 外部 delegate 进度输出面（原书：
      // 进度=适配流缓冲，REST 输出面仿 bg-tasks）。响应形态与 bg-tasks 输出
      // 同构 + 外部扩展字段（cliSessionId / mailboxDepth / startedAtMs）。
      // 404 = 无缓冲（进程从未在本实例跑过或留存已被淘汰——记录面仍在
      // DelegateRegistry，见 status 面）。
      case req @ GET -> Root / "delegates" / id / "output" =>
        withAuth(req) {
          val offset = req.uri.params.get("offset").flatMap(_.toLongOption).getOrElse(0L)
          if !nebflow.core.delegate.DelegateRegistry.validId(id) then
            BadRequest(Json.obj("error" -> "invalid delegate id".asJson))
          else
            nebflow.core.executor.ExternalOutputStore.read(id, offset).flatMap {
              case None =>
                NotFound(
                  Json.obj("error" -> s"External delegate '$id' has no output buffer (unknown or evicted)".asJson)
                )
              case Some(o) => Ok(externalOutputJson(o))
            }
        }

      case req @ GET -> Root / "delegates" / id / "recovery" =>
        withRecoveryPrincipal(req) { _ =>
          sharedResources.executionProtection(id).flatMap {
            case nebflow.shared.ExecutionProtection.Protected(List(run)) =>
              sharedResources.executionCommitPort.observeChain(id, run).flatMap {
                case nebflow.shared.ExecutionChainObservation.Verified(state) =>
                  Ok(
                    Json.obj(
                      "sessionId" -> id.asJson,
                      "runId" -> run.asJson,
                      "revision" -> state.ref.revision.asJson,
                      "recordHash" -> state.ref.recordHash.asJson,
                      "phase" -> state.phase.asJson,
                      "suspensionReason" -> state.suspensionReason.asJson,
                      "runnerStopped" -> state.runnerStopped.asJson
                    )
                  )
                case nebflow.shared.ExecutionChainObservation.ReviewRequired(_, reason) =>
                  Conflict(Json.obj("error" -> "review-required".asJson, "reason" -> reason.asJson))
              }
            case nebflow.shared.ExecutionProtection.Unprotected => NotFound()
            case _ => Conflict(Json.obj("error" -> "recovery-classification-unavailable".asJson))
          }
        }

      // POST /delegates/:id/recovery/resume — explicit protected same-run resume.
      // If-Match carries the exact observed record hash; Idempotency-Key carries the
      // stable request identity. No body identity is trusted.
      case req @ POST -> Root / "delegates" / id / "recovery" / "resume" =>
        withRecoveryPrincipal(req) { principal =>
          val observedHash =
            req.headers
              .get(CIString("If-Match"))
              .map(_.head.value.trim)
              .getOrElse("")
              .stripPrefix("W/")
              .stripPrefix("\"")
              .stripSuffix("\"")
          val requestId = req.headers.get(CIString("Idempotency-Key")).map(_.head.value.trim).getOrElse("")
          if !nebflow.core.delegate.DelegateRegistry.validId(id) then
            BadRequest(Json.obj("error" -> "invalid delegate id".asJson))
          else if !observedHash.matches("[0-9a-f]{64}") then
            BadRequest(Json.obj("error" -> "If-Match must carry the observed record hash".asJson))
          else if requestId.isEmpty || !requestId.forall(c => c.isLetterOrDigit || c == '-' || c == '_') then
            BadRequest(Json.obj("error" -> "Idempotency-Key must be a stable request id".asJson))
          else
            req.bodyText.compile.string.flatMap { raw =>
              val parsed = if raw.trim.isEmpty then Right(Json.obj()) else parser.parse(raw)
              parsed match
                case Left(_) => BadRequest(Json.obj("error" -> "invalid recovery body".asJson))
                case Right(body) =>
                  val inputField = body.hcursor.get[Json]("input").toOption
                  val input = inputField.flatMap(_.asString)
                  if inputField.nonEmpty && input.isEmpty then
                    BadRequest(Json.obj("error" -> "input must be a string".asJson))
                  else
                    sharedResources.executionProtection(id).flatMap {
                      case nebflow.shared.ExecutionProtection.Protected(List(run)) =>
                        sharedResources.executionCommitPort.observeChain(id, run).flatMap {
                          case nebflow.shared.ExecutionChainObservation.Verified(state) =>
                            sharedResources
                              .resumeProtectedExecution(
                                nebflow.shared.ProtectedRecoveryRequest(
                                  id,
                                  run,
                                  nebflow.shared.ExecutionCommitRef(state.ref.revision, observedHash),
                                  requestId,
                                  principal,
                                  input
                                )
                              )
                              .flatMap {
                                case Right(result) =>
                                  Ok(
                                    Json.obj(
                                      "sessionId" -> result.sessionId.asJson,
                                      "runId" -> result.executionId.asJson,
                                      "attemptId" -> result.attemptId.asJson,
                                      "incarnationId" -> result.incarnationId.asJson,
                                      "revision" -> result.ref.revision.asJson,
                                      "recordHash" -> result.ref.recordHash.asJson,
                                      "duplicate" -> result.duplicate.asJson
                                    )
                                  )
                                case Left("stale-observed-ref") =>
                                  PreconditionFailed(Json.obj("error" -> "stale-observed-ref".asJson))
                                case Left("unresolved-operation-review-required") =>
                                  Conflict(
                                    Json.obj(
                                      "error" -> "review-required".asJson,
                                      "reason" -> "unresolved-operation-review-required".asJson
                                    )
                                  )
                                case Left(reason) if reason.startsWith("review-required") =>
                                  Conflict(Json.obj("error" -> "review-required".asJson, "reason" -> reason.asJson))
                                case Left(reason) =>
                                  Conflict(Json.obj("error" -> "recovery-rejected".asJson, "reason" -> reason.asJson))
                              }
                          case nebflow.shared.ExecutionChainObservation.ReviewRequired(_, reason) =>
                            Conflict(Json.obj("error" -> "review-required".asJson, "reason" -> reason.asJson))
                        }
                      case nebflow.shared.ExecutionProtection.Protected(_) =>
                        Conflict(Json.obj("error" -> "ambiguous-protected-execution".asJson))
                      case nebflow.shared.ExecutionProtection.Unprotected => NotFound()
                      case _ => Conflict(Json.obj("error" -> "recovery-classification-unavailable".asJson))
                    }
                  end if
              end match
            }
          end if
        }

      // POST /delegates/restore — 手动恢复单个子代理会话（重启手动恢复批，作者令
      // 2026-11-06 20:36「由用户手动恢复，粒度可以是逐个点击」）：body
      // `{"taskId": "<delegate-id>"}` → [[nebflow.agent.ManualRevival.restoreOne]]
      // （同 id 续原转录；资格闸/墓碑/预算照守）。零向上通知——结果只回本响应，
      // 面板行状态随 revive 自身翻新。恢复依赖缺席（boot 装配前调用）⇒ 503。
      case req @ POST -> Root / "delegates" / "restore" =>
        withAuth(req) {
          // worker-executor-only 批（作者令：从机不恢复旧主控作业）：门关闭时
          // 恢复臂明确拒绝——从机上的旧主控 delegate 会话不被复活。
          if !nebflow.core.ExecutorRoleGate.allowed then
            IO(nebflow.core.ExecutorRoleGate.noteSkipped("route.delegates.restore")) *>
              Forbidden(
                Json.obj(
                  "error" -> "executor_role_denied".asJson,
                  "reason" -> s"this instance runs as a pure executor (${nebflow.core.ExecutorRoleGate.current.statusWire}); restoring old master-side delegate jobs is refused".asJson
                )
              )
          else
            nebflow.gateway.ManualRevivalHost.current match
              case None =>
                InternalServerError(Json.obj("error" -> "manual-revival deps not installed yet".asJson))
              case Some(deps) =>
                req.as[Json].flatMap { body =>
                  val taskId = body.hcursor.downField("taskId").as[String].getOrElse("").trim
                  if taskId.isEmpty then BadRequest(Json.obj("error" -> "missing taskId".asJson))
                  else
                    nebflow.agent.ManualRevival.restoreOne(deps, sharedResources.subAgentTaskStore, taskId).flatMap {
                      case Right(()) => Ok(Json.obj("ok" -> true.asJson, "taskId" -> taskId.asJson))
                      case Left(err) => BadRequest(Json.obj("error" -> err.asJson))
                    }
                }
        }

      // POST /delegates/restore-all — 一键全部恢复（同批作者令「也可以是子agent面板
      // 一键全部恢复」）：扫描 pending-recovery / frozen / 重启丢失行 → 资格过滤 →
      // 并发护栏批量复活。返回 {revived:[...], skipped:[[taskId, reason]...]}。
      case req @ POST -> Root / "delegates" / "restore-all" =>
        withAuth(req) {
          // worker-executor-only 批：同 restore 单恢复臂——门关闭时拒绝批量复活。
          if !nebflow.core.ExecutorRoleGate.allowed then
            IO(nebflow.core.ExecutorRoleGate.noteSkipped("route.delegates.restore-all")) *>
              Forbidden(
                Json.obj(
                  "error" -> "executor_role_denied".asJson,
                  "reason" -> s"this instance runs as a pure executor (${nebflow.core.ExecutorRoleGate.current.statusWire}); restoring old master-side delegate jobs is refused".asJson
                )
              )
          else
            nebflow.gateway.ManualRevivalHost.current match
              case None =>
                InternalServerError(Json.obj("error" -> "manual-revival deps not installed yet".asJson))
              case Some(deps) =>
                nebflow.agent.ManualRevival
                  .restoreAll(deps, sharedResources.subAgentTaskStore)
                  .flatMap { case (revived, skipped) =>
                    Ok(
                      Json.obj(
                        "ok" -> true.asJson,
                        "revived" -> revived.map(_.asJson).asJson,
                        "skipped" -> skipped.map { case (id, r) => Json.arr(id.asJson, r.asJson) }.asJson
                      )
                    )
                  }
        }

      // POST /delegates/abandon — 终态放弃入口（针对历史彻底缺失、无法回退检查点的僵尸行）：
      // body `{"taskId": "<delegate-id>", "reason": "..."}` → [[nebflow.agent.ManualRevival.abandonOne]]。
      case req @ POST -> Root / "delegates" / "abandon" =>
        withAuth(req) {
          if !nebflow.core.ExecutorRoleGate.allowed then
            IO(nebflow.core.ExecutorRoleGate.noteSkipped("route.delegates.abandon")) *>
              Forbidden(
                Json.obj(
                  "error" -> "executor_role_denied".asJson,
                  "reason" -> s"this instance runs as a pure executor (${nebflow.core.ExecutorRoleGate.current.statusWire}); abandoning old master-side delegate jobs is refused".asJson
                )
              )
          else
            req.as[Json].flatMap { body =>
              val c = body.hcursor
              val taskId = c.downField("taskId").as[String].getOrElse("").trim
              val reason = c.downField("reason").as[String].getOrElse("RECOVERY_UNVERIFIED: abandoned after restart")
              if taskId.isEmpty then BadRequest(Json.obj("error" -> "missing taskId".asJson))
              else
                nebflow.agent.ManualRevival
                  .abandonOne(sharedResources.subAgentTaskStore, taskId, reason)
                  .flatMap {
                    case Right(row) =>
                      Ok(Json.obj("ok" -> true.asJson, "taskId" -> row.taskId.asJson, "status" -> row.status.asJson))
                    case Left(err) => BadRequest(Json.obj("error" -> err.asJson))
                  }
            }
        }

      // POST /delegates/remove-task — 面板 ×（非运行行）升级为服务端动作（bg-lifecycle
      // 批 C1 · 2026-12-01 作者裁定「× 真删」；此前 × = 浏览器本地隐藏
      // `bg_history_hidden_v1`，跨端永不收敛——审计 §2.3 已证）。body
      // {"taskId": "..."} → [[SubAgentTaskStore.findByTaskId]] 定位父 →
      // [[SubAgentTaskStore.removeTask]] 剪行，removed 墓碑随 writeHook 外推
      // （跨端收敛载体，台账 #929 同缝）。幂等：行已不在（另一端已剪/从未存在）
      // ⇒ 200 removed=false——删的是视图事实，重复点击无害。
      // worker-executor-only 批同款门：从机拒剪旧主控台账。
      case req @ POST -> Root / "delegates" / "remove-task" =>
        withAuth(req) {
          if !nebflow.core.ExecutorRoleGate.allowed then
            IO(nebflow.core.ExecutorRoleGate.noteSkipped("route.delegates.remove-task")) *>
              Forbidden(
                Json.obj(
                  "error" -> "executor_role_denied".asJson,
                  "reason" -> s"this instance runs as a pure executor (${nebflow.core.ExecutorRoleGate.current.statusWire}); removing old master-side task rows is refused".asJson
                )
              )
          else
            req.as[Json].flatMap { body =>
              val taskId = body.hcursor.downField("taskId").as[String].getOrElse("").trim
              if taskId.isEmpty then BadRequest(Json.obj("error" -> "missing taskId".asJson))
              else if !nebflow.core.delegate.DelegateRegistry.validId(taskId) then
                BadRequest(Json.obj("error" -> "invalid task id".asJson))
              else
                // 面板残行清理批（2026-12-05 · 作者报障「清理了也不好使」）：× 现在是
                // **两层持久**清理，不是本地隐藏：
                //   ① 台账剪行（既有：subagent-tasks 行删除 + removed 墓碑外推 → 所有
                //      设备同步消失）；
                //   ② 已失效记录的退役（本批新增）：一条「没有终态 + 会话已不在活注册表」
                //      的行永远等不到收口，只剪台账行不够——记录仍在现役窗，读面会把它
                //      当活身份再投影出来。退役 = 非破坏性 `disposition=ignored`
                //      （[[DelegateRegistry.setDisposition]]，记录/转录/worktree 原样留存），
                //      与读面「已失效 ∧ 已表态 ⇒ 退现役窗」同一判据（
                //      [[nebflow.core.project.ChainsReadFace.rowsJson]]）。
                // 判据单点 [[nebflow.core.delegate.DelegateStaleness]]：只有**已失效**的
                // 记录才自动退役——活着的/待恢复的/已终态的行退役与否仍由用户其它动作说话。
                val retireStaleRecord: IO[Boolean] =
                  sharedResources.agentRegistry.get.flatMap { reg =>
                    nebflow.core.delegate.DelegateLiveness.adopted(sharedResources.actorSystem, reg).flatMap {
                      adopted =>
                        IO.blocking {
                          nebflow.core.delegate.DelegateRegistry.find(taskId).filter { rec =>
                            nebflow.core.delegate.DelegateStaleness.ofRecord(
                              rec,
                              liveRunning = nebflow.core.delegate.DelegateLiveness
                                .verdictOf(reg.get(rec.id), adopted.contains(rec.id))
                                .running
                            )
                          } match
                            case None => false
                            case Some(rec) =>
                              nebflow.core.delegate.DelegateRegistry.setDisposition(rec.id, "ignored") match
                                case Right(_) => true
                                case Left(err) =>
                                  nebflow.shared.NebflowLogger
                                    .forName("nebflow.gateway.presence")
                                    .warnSync(s"remove-task: retire '$taskId' failed: $err")
                                  false
                        }
                    }
                  }
                sharedResources.subAgentTaskStore
                  .findByTaskId(taskId)
                  .flatMap {
                    case None => IO.pure(false)
                    case Some(row) => sharedResources.subAgentTaskStore.removeTask(row.parentSessionId, taskId).as(true)
                  }
                  .flatMap { removed =>
                    retireStaleRecord.flatMap(retired =>
                      Ok(
                        Json.obj(
                          "ok" -> true.asJson,
                          "taskId" -> taskId.asJson,
                          "removed" -> removed.asJson,
                          "retired" -> retired.asJson
                        )
                      )
                    )
                  }
                  .handleErrorWith(e => InternalServerError(Json.obj("error" -> e.getMessage.asJson)))
            }
        }

      // POST /delegates/clear-terminal — 一键清理终态行（bg-lifecycle 批 B1 · 2026-12-01
      // 作者裁定「一键清理已完成／已取消」）：服务端批量剪行 → removed 墓碑外推 →
      // 跨端收敛。值域 = completed/cancelled/failed（pending-recovery 保留——待恢复
      // 动作面；running/restarting 在飞红线当然不碰）；registry pinned 行保留（与
      // DelegateTerminalTtl「Pinned 永不清」同语义）。单遍扫目录、每文件一次重写
      // （逐行 removeTask 是 N² 次全文件重写）。返回 {ok, removed:[taskId…], count}。
      case req @ POST -> Root / "delegates" / "clear-terminal" =>
        withAuth(req) {
          if !nebflow.core.ExecutorRoleGate.allowed then
            IO(nebflow.core.ExecutorRoleGate.noteSkipped("route.delegates.clear-terminal")) *>
              Forbidden(
                Json.obj(
                  "error" -> "executor_role_denied".asJson,
                  "reason" -> s"this instance runs as a pure executor (${nebflow.core.ExecutorRoleGate.current.statusWire}); clearing old master-side terminal rows is refused".asJson
                )
              )
          else
            sharedResources.subAgentTaskStore
              .clearTerminalRows(taskId => nebflow.core.delegate.DelegateRegistry.pinnedOf(taskId).isDefined)
              .flatMap { removed =>
                val ids = removed.map(_._2.taskId)
                Ok(
                  Json.obj(
                    "ok" -> true.asJson,
                    "removed" -> ids.map(_.asJson).asJson,
                    "count" -> ids.size.asJson
                  )
                )
              }
              .handleErrorWith(e => InternalServerError(Json.obj("error" -> e.getMessage.asJson)))
        }

      // POST /delegates/clear-stale — 一键清理**已失效（重启前会话）**行（面板残行清理批
      // 2026-12-05 · 作者报障「有一条 delegate 一直卡在后台智能体面板」的批量面）：
      // 现读全量记录 → 判据单点 [[nebflow.core.delegate.DelegateStaleness.ofRecord]]
      // 选出「无终态 + 无待办 + 会话不在活注册表」的行 → 一条路径清干净：
      //   ① 其台账行单遍剪除（[[SubAgentTaskStore.removeTaskIds]]，removed 墓碑外推）；
      //   ② 记录非破坏性退役（`disposition=ignored`，读面据「已失效 ∧ 已表态」退出现役窗）。
      // 与逐行 × 的 `remove-task` 同一判据同一落点（两档只是范围不同）。返回
      // {ok, cleared:[delegateId…], count}——`cleared` = 真正被判失效并退役的 id。
      // registry pinned 行保留（与 DelegateTerminalTtl「Pinned 永不清」同语义）。
      case req @ POST -> Root / "delegates" / "clear-stale" =>
        withAuth(req) {
          if !nebflow.core.ExecutorRoleGate.allowed then
            IO(nebflow.core.ExecutorRoleGate.noteSkipped("route.delegates.clear-stale")) *>
              Forbidden(
                Json.obj(
                  "error" -> "executor_role_denied".asJson,
                  "reason" -> s"this instance runs as a pure executor (${nebflow.core.ExecutorRoleGate.current.statusWire}); clearing old master-side stale rows is refused".asJson
                )
              )
          else
            sharedResources.agentRegistry.get
              .flatMap { reg =>
                nebflow.core.delegate.DelegateLiveness.adopted(sharedResources.actorSystem, reg).flatMap { adopted =>
                  IO.blocking(nebflow.core.delegate.DelegateRegistry.list()).flatMap { records =>
                    val stale: List[String] = records
                      .filter(rec =>
                        nebflow.core.delegate.DelegateRegistry.pinnedOf(rec.id).isEmpty &&
                          nebflow.core.delegate.DelegateStaleness.ofRecord(
                            rec,
                            liveRunning = nebflow.core.delegate.DelegateLiveness
                              .verdictOf(reg.get(rec.id), adopted.contains(rec.id))
                              .running
                          )
                      )
                      .map(_.id)
                    val retired: List[String] = stale.filter { id =>
                      nebflow.core.delegate.DelegateRegistry.setDisposition(id, "ignored") match
                        case Right(_) => true
                        case Left(err) =>
                          nebflow.shared.NebflowLogger
                            .forName("nebflow.gateway.presence")
                            .warnSync(s"clear-stale: retire '$id' failed: $err")
                          false
                    }
                    sharedResources.subAgentTaskStore.removeTaskIds(retired.toSet).flatMap { removed =>
                      Ok(
                        Json.obj(
                          "ok" -> true.asJson,
                          "cleared" -> retired.map(_.asJson).asJson,
                          "removed" -> removed.map(_._2.taskId).map(_.asJson).asJson,
                          "count" -> retired.size.asJson
                        )
                      )
                    }
                  }
                }
              }
              .handleErrorWith(e => InternalServerError(Json.obj("error" -> e.getMessage.asJson)))
        }

      // GET /delegates — delegate 列表读面（delegate 视图重设计实施批 2026-10-21 ·
      // 引擎 UI 最小集）：行投影与 /api/chains 同源同语义（rowsJson 单点——live/
      // verdict/taskStatus），
      // 加宽两面：`?project=` 列表过滤参数（G4 最小臂，精确匹配挂载项目名）＋ 行内
      // `topology` 子过程拓扑载荷（G5 批量面：children = 星扇全集（SubAgentTaskStore
      // .findByParent 注入）、steps = agentflow 链节点紧凑形）。`?archived=1` 历史
      // 窗语义沿 /api/chains。投影语义 = ChainsReadFace.delegatesJson（本路由只做
      // 参数解析与 store 注入，零投影逻辑）。ETag = 载荷内容寻址（/api/chains 同款）。
      // 任务列表行重启对账批 2026-10-22：全量任务原文行随投影下传（`continuedBy`
      // 接续引用推导的文本源——/api/chains 臂同款）。
      case req @ GET -> Root / "delegates" =>
        withAuth(req) {
          val archived = req.params.get("archived").contains("1")
          val project = req.params.get("project").map(_.trim).filter(_.nonEmpty)
          sharedResources.agentRegistry.get.flatMap { reg =>
            sharedResources.subAgentTaskStore
              .findAllTasks()
              .map(tasks => tasks -> tasks.collect { case t if t.taskId.nonEmpty => t.taskId -> t.status }.toMap)
              .handleErrorWith(_ => IO.pure((Nil, Map.empty[String, String])))
              .flatMap { case (taskRows, statuses) =>
                nebflow.core.delegate.DelegateLiveness.adopted(sharedResources.actorSystem, reg).flatMap { adopted =>
                  ChainsReadFace
                    .delegatesJson(
                      reg,
                      archived,
                      statuses,
                      project,
                      sharedResources.subAgentTaskStore.findByParent,
                      taskRows,
                      adopted
                    )
                    .flatMap(body => HttpCache.conditionalOk(req, body, HttpCache.ofJson(body)))
                }
              }
          }
        }

      // GET /delegates/:id — delegate 聚合单查（delegate-ui 批 2026-10-08 · G4，视图④
      // 详情首绘单缝）：record 全量 + live 活性提示 + verdict 最新判词 + task 台账全文 +
      // childrenCount（星型子代理计数 = SubAgentTaskStore.findByParent 整表读）+ output
      // 头（外部执行器留存首窗；内部执行器无缓冲 = null——增量面仍走 /output 臂）。
      // 投影语义 = ChainsReadFace.delegateJson（零新存储，全现读既有面）。
      // 404 = 查无记录；400 = 非法 id。
      case req @ GET -> Root / "delegates" / id =>
        withAuth(req) {
          if !nebflow.core.delegate.DelegateRegistry.validId(id) then
            BadRequest(Json.obj("error" -> "invalid delegate id".asJson))
          else
            sharedResources.agentRegistry.get.flatMap { reg =>
              sharedResources.subAgentTaskStore.findByParent(id).flatMap { children =>
                nebflow.core.delegate.DelegateLiveness.adopted(sharedResources.actorSystem, reg).flatMap { adopted =>
                  ChainsReadFace.delegateJson(id, reg, children.size, adopted).flatMap {
                    case None =>
                      NotFound(Json.obj("error" -> s"no delegate record for id '$id'".asJson))
                    case Some(core) =>
                      nebflow.core.executor.ExternalOutputStore.read(id, 0L).flatMap {
                        case None =>
                          HttpCache.conditionalOk(
                            req,
                            core.deepMerge(Json.obj("output" -> Json.Null)),
                            HttpCache.ofJson(core.deepMerge(Json.obj("output" -> Json.Null)))
                          )
                        case Some(o) =>
                          val body = core.deepMerge(Json.obj("output" -> externalOutputJson(o)))
                          // M2 缓存语义小刀（v2 §3.1 ① · 台账行）：ETag = 载荷内容寻址。
                          // 台账 = 不可变事实流（TaskLedger/ChainStore 条目只增不改；
                          // output 为留存首窗只增）⇒ 未追加时载荷逐字节稳定。`live` 同
                          // `/api/chains` 行（{status:"running"}|null，无逐秒漂移）。
                          HttpCache.conditionalOk(req, body, HttpCache.ofJson(body))
                      }
                  }
                }
              }
            }
        }

      // GET /delegates/:id/card — 引用卡数据面（delegate-ref-card 批片 1，2026-12-05 作者令
      // 「让我可以在消息里引用 delegate，点击就能看到那次 delegate 的任务具体内容与当前状态」）。
      //
      // 与 /delegates/:id（detail 首绘）的区别：那条是 record 全量 + live 提示，**不含**
      // 任务行（状态的唯一权威面之一）与 brief 全文；卡片要「状态不得撒谎」，故本臂把
      // 三面现读齐：record（[[DelegateRegistry]]）/ 任务行（SubAgentTaskStore.findByTaskId，
      // brief 原文 + 终态 + 完成时间 + lastError）/ agentRegistry 活性判词，状态判定单点 =
      // [[nebflow.core.delegate.DelegateCard.readingOf]]（前端只做文案映射，禁自行推导）。
      //
      // 404 = 记录已清理（前端渲染显式「引用未能解析」标记，绝不静默丢弃）；400 = 非法 id。
      // 零新存储、零缓存：卡片每次点开现读（状态快照不落盘 ⇒ 不可能陈旧）。
      case req @ GET -> Root / "delegates" / id / "card" =>
        withAuth(req) {
          if !nebflow.core.delegate.DelegateRegistry.validId(id) then
            BadRequest(Json.obj("error" -> "invalid delegate id".asJson))
          else
            sharedResources.agentRegistry.get.flatMap { reg =>
              nebflow.core.delegate.DelegateLiveness.adopted(sharedResources.actorSystem, reg).flatMap { adopted =>
                val recOpt = reg.get(id)
                val waitingIO = nebflow.core.tools.BgTaskRegistry.waitingBySession.map { bySession =>
                  if bySession.getOrElse(id, Nil).nonEmpty then Some("bg-task")
                  else if recOpt.exists(_.outstandingSubagents > 0) then Some("subagent")
                  else if recOpt.exists(_.status == nebflow.actor.AgentStatus.WaitingForUser) then Some("ask-host")
                  else if recOpt.exists(_.status == nebflow.actor.AgentStatus.Waiting) then Some("standby")
                  else None
                }
                nebflow.core.delegate.DelegateCard
                  .load(
                    id,
                    tid => sharedResources.subAgentTaskStore.findByTaskId(tid),
                    IO.pure(
                      nebflow.core.delegate.DelegateLiveness
                        .verdictOf(recOpt, adopted.contains(id))
                        .running
                    ),
                    usageSummary = sharedResources.usageRecordStore.sessionUsage(id),
                    liveWaiting = waitingIO
                  )
                  .flatMap {
                    case None =>
                      NotFound(
                        Json.obj(
                          "found" -> false.asJson,
                          "id" -> id.asJson,
                          "reason" -> "no-record".asJson
                        )
                      )
                    case Some(body) => Ok(body)
                  }
              }
            }
        }

      // GET /delegates/:id/card/digest — 卡片说明生成腿（delegate-ref-card 批片 2）。
      //
      // 输入 = 该 delegate 的 brief 原文（任务行现读）+ 执行器；输出 = 标题 + 一句话说明。
      // 生成器 = [[nebflow.llm.decision.DelegateCardDigest]]（复用 small-llm 槽，
      // 按 (id, briefHash) 落盘缓存，失败必降级为「brief 首行 + 执行器名」）。
      // 本臂是**唯一**会等模型的地方（≤6s），前端先画状态卡再异步补说明 ⇒ 状态面零等待。
      case req @ GET -> Root / "delegates" / id / "card" / "digest" =>
        withAuth(req) {
          if !nebflow.core.delegate.DelegateRegistry.validId(id) then
            BadRequest(Json.obj("error" -> "invalid delegate id".asJson))
          else
            IO.blocking(nebflow.core.delegate.DelegateRegistry.find(id)).flatMap {
              case None =>
                NotFound(Json.obj("found" -> false.asJson, "id" -> id.asJson, "reason" -> "no-record".asJson))
              case Some(rec) =>
                sharedResources.subAgentTaskStore.findByTaskId(id).flatMap { task =>
                  nebflow.llm.decision.DelegateCardDigest
                    .generate(
                      id,
                      task.map(_.prompt).getOrElse(""),
                      rec.executor,
                      sharedResources.providerRegistry
                    )
                    .flatMap(j => Ok(j))
                }
            }
        }

      // GET /delegates/:id/children — 星型子代理查询（delegate-ui 批 2026-10-08 · G3，
      // 视图②④星型区数据缝）：数据源 = SubAgentTaskStore.findByParent 单点（按父分
      // 文件整表读——条目 source 自带形态 subagent/subtask/delegate，过滤归消费端）。
      // agentflow 的 flow 子结构不走本面（= /api/chains/:key 的 chain.nodes 投影）。
      // 404 = 父无记录；400 = 非法 id；查无文件 = 空集（count 0）。
      case req @ GET -> Root / "delegates" / id / "children" =>
        withAuth(req) {
          if !nebflow.core.delegate.DelegateRegistry.validId(id) then
            BadRequest(Json.obj("error" -> "invalid delegate id".asJson))
          else
            IO.blocking(nebflow.core.delegate.DelegateRegistry.find(id)).flatMap {
              case None => NotFound(Json.obj("error" -> s"no delegate record for id '$id'".asJson))
              case Some(_) =>
                sharedResources.subAgentTaskStore.findByParent(id).flatMap { children =>
                  Ok(
                    Json.obj("delegateId" -> id.asJson, "count" -> children.size.asJson, "children" -> children.asJson)
                  )
                }
            }
        }

      // GET /api/child-batch —— 批量星型子代理面（手机面板卡顿修复批 2026-11-21）。
      //
      // 问题：面板每渲一轮 `bgDelegateGroups` Pass 3 都对**每个父**各发一条
      // `GET /api/delegates/<id>/children`（修前 156 个父 ⇒ 一拍 116+ 条），
      // 而每条的应答通常只有 1–3 个子条目。这条 N+1 正是诊断批实测的
      // 「5s 轮询风暴」的放大器（屏蔽该族请求后 9.9fps → 119.8fps）。
      // 修法 = 与 #2702「/api/chain-digests」**同一手法**：一次请求聚合全部父的
      // 子集，客户端逐父分配。义务边界与既有 children 腿逐字一致：
      //   · 父 id 白名单校验（非法/不存在 ⇒ 该键缺席，绝不臆造空集——前端据此
      //     保旧值，与单父腿的 404 语义同源）；
      //   · 每父 `findByParent` 单点读（`readTasksSync` 一次整表，**不**全盘扫目录）；
      //   · 条目投影逐字复用单父腿既有形（`SubAgentTask.asJson`）。
      // 请求形：`GET /api/child-batch?ids=a,b,c`（逗号分隔，**上限 [[MaxChildBatchIds]]**）。
      // 应答形：`{v:1, requested:N, count:M, children:{<id>: [...]}}`——只含查到的父；
      // 未在册的父**缺席**而非空数组（缺席 = 「无读数」，空数组 = 「确无子」）。
      // 超限 ⇒ 400（显式拒绝而不是静默截断：调用方必须自己分批，绝不偷偷丢父）。
      // 幂等 GET + ETag 条件协商（同 /subagent-tasks 与 /chains 族）。
      case req @ GET -> Root / "child-batch" =>
        withAuth(req) {
          val ids = req.params
            .get("ids")
            .map(_.split(',').toList.map(_.trim).filter(_.nonEmpty))
            .getOrElse(Nil)
            .distinct
          if ids.size > MaxChildBatchIds then
            BadRequest(
              Json.obj("error" -> s"too many ids (max $MaxChildBatchIds per request)".asJson)
            )
          else
            ids
              .traverse { id =>
                if !nebflow.core.delegate.DelegateRegistry.validId(id) then IO.pure(none[Json])
                else
                  IO.blocking(nebflow.core.delegate.DelegateRegistry.find(id)).flatMap {
                    case None => IO.pure(none[Json])
                    case Some(_) =>
                      sharedResources.subAgentTaskStore.findByParent(id).map(children => Some(children.asJson))
                  }
              }
              .flatMap { found =>
                val pairs = ids.zip(found).collect { case (id, Some(kids)) => (id, kids) }
                val body = Json.obj(
                  "v" -> 1.asJson,
                  "requested" -> ids.size.asJson,
                  "count" -> pairs.size.asJson,
                  "children" -> Json.fromFields(pairs)
                )
                HttpCache.conditionalOk(req, body, HttpCache.ofJson(body))
              }
        }

      // Authenticated console scope, with no private content broadcast through WsHub.
      //
      // 滚动面重验证批（2026-11-18，作者令「尽量节省资源」）：本端点是控制台
      // **最高频**的读面——`delegateChainProvider.js` 每 5s 一拍拉当前 root 的
      // 作用域任务行（每天约 17 280 次/开着的控制台），此前既无 ETag 也无
      // Cache-Control，前端恒 `cache:'no-store'` ⇒ **每拍都全量重发整个行集**。
      // 现在走 HttpCache 条件协商（同一实现面，与 /api/chains、/api/delegates
      // 同族）：载荷内容 ETag + `private, no-cache`，未变 ⇒ 304 零体。载荷字节
      // 与 200 腿逐字不变（投影/字段零改动），客户端拿到 304 时 `fetch` 自动
      // 复用已存体——语义等价，只省字节。
      case req @ GET -> Root / "subagent-tasks" / rootSessionId =>
        withAuth(req) {
          if !nebflow.core.delegate.DelegateRegistry.validId(rootSessionId) then
            BadRequest(Json.obj("error" -> "invalid session id".asJson))
          else
            val useWeak = nebflow.shared.SubscriptionReadFlags.snapshotWeakEtagEnabled
            val useFast = nebflow.shared.SubscriptionReadFlags.snapshotFastPathEnabled
            sharedResources.agentRegistry.get.flatMap { registry =>
              sharedResources.subAgentTaskStore.findAllTasksWithVersion().flatMap { case (storeVer, tasks) =>
                val liveIds = registry.keySet
                val cachedOpt =
                  if useFast then Option(subagentSnapshotCache.get(rootSessionId))
                  else None
                cachedOpt match
                  case Some((cVer, cLive, cEtag, cBody))
                      if cVer == storeVer && cLive == liveIds && cEtag.startsWith("W/") == useWeak =>
                    HttpCache.conditionalOk(req, cBody, cEtag)
                  case _ =>
                    val rows = ChainsReadFace.scopedTaskRows(rootSessionId, tasks, registry)
                    val body = Json.obj(
                      "rootSessionId" -> rootSessionId.asJson,
                      "tasks" -> rows
                        .map(t =>
                          ChainsReadFace.taskVisibilityJson(
                            t,
                            stale = nebflow.core.delegate.DelegateStaleness.ofStoreRow(
                              liveRunning = registry.contains(t.taskId),
                              status = t.status,
                              executionStatus = t.executionStatus
                            )
                          )
                        )
                        .asJson
                    )
                    val etag = if useWeak then HttpCache.ofWeakJson(body) else HttpCache.ofJson(body)
                    if useFast then subagentSnapshotCache.put(rootSessionId, (storeVer, liveIds, etag, body))
                    else subagentSnapshotCache.remove(rootSessionId)
                    HttpCache.conditionalOk(req, body, etag)
                end match
              }
            }
        }

      // Session-scoped hierarchy projection: never expose prompts or errors on this new read face.
      case req @ GET -> Root / "session-children" / id =>
        withAuth(req) {
          if !nebflow.core.delegate.DelegateRegistry.validId(id) ||
            !(id.startsWith("node-") || id.startsWith("dispatcher-"))
          then BadRequest(Json.obj("error" -> "invalid session id".asJson))
          else
            sharedResources.subAgentTaskStore.findByParent(id).flatMap { children =>
              val projected = children.map { c =>
                Json.obj(
                  "taskId" -> c.taskId.asJson,
                  "parentSessionId" -> c.parentSessionId.asJson,
                  "agentName" -> c.agentName.asJson,
                  "status" -> c.status.asJson,
                  "source" -> c.source.asJson,
                  "spawnedAt" -> c.spawnedAt.asJson,
                  "completedAt" -> c.completedAt.asJson,
                  "retryCount" -> c.retryCount.asJson
                )
              }
              Ok(Json.obj("children" -> projected.asJson))
            }
        }

      // POST /delegates/:id/disposition — **非破坏性确认/忽略旗**（delegate-lifecycle-reform
      // 阶段②：`POST /delegates/:id/archive` 与 `/unarchive` 两个手动归档入口**已整体退役**
      // ——存储式归档被状态派生可见性取代，两个旧端点不再存在，调用方得到干净的 404）。
      // body = {"value": "acknowledged" | "ignored" | ""}：
      //   - 非空值 = 表态（`disposition` + `dispositionAt` 双槽单写，幂等零删除）；
      //   - 空值   = 清除表态（行按状态派生可见性回活动窗）；
      // 400 = 非法 id / 非法 value / 坏 body；404 = 查无记录；200 = 回读
      // {id, disposition, dispositionAt, visibility}。零删除：记录/子代理记账/转录/
      // worktree/历史行原样留存。
      case req @ POST -> Root / "delegates" / id / "disposition" =>
        withAuth(req) {
          if !nebflow.core.delegate.DelegateRegistry.validId(id) then
            BadRequest(Json.obj("error" -> "invalid delegate id".asJson))
          else
            req.attemptAs[Json].value.flatMap {
              case Left(_) => BadRequest(Json.obj("error" -> "malformed JSON body".asJson))
              case Right(body) =>
                val value = body.hcursor.get[String]("value").toOption.getOrElse("").trim
                if value.isEmpty && nebflow.core.delegate.LegacySettledManifest.contains(id) then
                  Conflict(Json.obj("error" -> "disposition undo unavailable for hidden legacy record".asJson))
                else if value.isEmpty then
                  IO.blocking(nebflow.core.delegate.DelegateRegistry.clearDisposition(id)).flatMap {
                    case Left(err) => NotFound(Json.obj("error" -> err.asJson))
                    case Right(_) =>
                      Ok(
                        Json.obj(
                          "id" -> id.asJson,
                          "disposition" -> Json.Null,
                          "dispositionAt" -> Json.Null,
                          "visibility" -> visibilityWord(id).asJson
                        )
                      )
                  }
                else if !nebflow.core.delegate.DelegateRegistry.isDispositionWord(value) then
                  BadRequest(
                    Json.obj(
                      "error" -> s"unknown disposition '$value' (expected ${nebflow.core.delegate.DelegateRegistry.DispositionWords.toList.sorted.mkString(", ")} or an empty value to clear)".asJson
                    )
                  )
                else
                  IO.blocking(nebflow.core.delegate.DelegateRegistry.setDisposition(id, value)).flatMap {
                    case Left(err) => NotFound(Json.obj("error" -> err.asJson))
                    case Right(at) =>
                      Ok(
                        Json.obj(
                          "id" -> id.asJson,
                          "disposition" -> value.asJson,
                          "dispositionAt" -> at.asJson,
                          "visibility" -> visibilityWord(id).asJson
                        )
                      )
                  }
                end if
            }
        }

      // POST /delegates/:id/open-native — 「打开原软件」：在宿主上打开原 CLI 的
      // 原生终端并 resume（原书 AgentControl 面；macOS Terminal.app ＋resume、
      // Win/Linux 对应模板见 ExternalOpenNative）。fire-and-forget：进程启动即
      // 回，响应带回显命令行供面板确认。404 = 非外部记录；400 = 记录损坏。
      case req @ POST -> Root / "delegates" / id / "open-native" =>
        withAuth(req) {
          if !nebflow.core.delegate.DelegateRegistry.validId(id) then
            BadRequest(Json.obj("error" -> "invalid delegate id".asJson))
          else
            IO.blocking(nebflow.core.delegate.DelegateRegistry.find(id)).flatMap {
              case None => NotFound(Json.obj("error" -> s"No delegate '$id' on record".asJson))
              case Some(rec) if rec.executor == nebflow.core.executor.ExecutorRegistry.DefaultId =>
                NotFound(Json.obj("error" -> s"Delegate '$id' is the built-in executor — no native app to open".asJson))
              case Some(rec) =>
                val (bin, args) = nebflow.core.executor.ExternalOpenNative.templateFor(
                  osName = sys.props.getOrElse("os.name", "").toLowerCase,
                  cwd = rec.cwd,
                  executorId = rec.executor,
                  cliSessionId = rec.cliSessionId
                )
                val echo = (args :+ "").mkString(s"$bin ", " ", "").trim
                IO.blocking {
                  val pb = new java.lang.ProcessBuilder((bin +: args)*)
                  pb.directory(new java.io.File(rec.cwd))
                  pb.start()
                }.flatMap { p =>
                  // 不等窗口（Terminal.app / 终端模拟器起来即回）；后台 fiber
                  // 收尸防僵尸（xterm -e 形态存活到窗口关闭——fiber 挂着无害）。
                  IO.blocking(p.waitFor()).void.start.void *>
                    Ok(Json.obj("opened" -> true.asJson, "command" -> echo.asJson))
                }.handleErrorWith { e =>
                  BadRequest(
                    Json.obj("error" -> s"open-native failed: ${e.getMessage}".asJson, "command" -> echo.asJson)
                  )
                }
            }
        }

      // (2026-09-20 device-face hardening batch) 11-route takedown: GET /agents/list
      // was RETIRED here — 仓内零调用点 in the classify pass (its only in-repo
      // reference was the smoke-spec probe, updated in the same commit).
      // GET /agents/:name and /agents/:name/model below are the live faces.

      // GET /agents/:name — get agent detail (system.md + tools) — searches all three layers
      case req @ GET -> Root / "agents" / agentName =>
        withAuth(req) {
          if !isValidAgentName(agentName) then BadRequest(Json.obj("error" -> "Invalid agent name".asJson))
          else
            for
              agentOpt <- EntityLoader.findAgentByName(agentName)
              result <- agentOpt match
                case None => NotFound(Json.obj("error" -> s"Agent '$agentName' not found".asJson))
                case Some(defn) =>
                  Ok(
                    Json.obj(
                      "name" -> defn.name.asJson,
                      "description" -> defn.description.asJson,
                      "tools" -> defn.tools.asJson,
                      "category" -> defn.category.asJson,
                      "fixedTools" -> AgentCore.fixedToolsFor(defn).toList.asJson,
                      "systemPrompt" -> defn.systemPrompt.asJson,
                      "displayName" -> defn.displayName.getOrElse(defn.name).asJson,
                      "model" -> defn.model.asJson,
                      "skills" -> defn.skills.asJson,
                      "flows" -> defn.flows.asJson,
                      // builtin-def 批（2026-10-03 作者令①）：代码定义 agent 的
                      // 只读标记——面板据此关闭 prompt 编辑器与保存通道。
                      "builtin" -> nebflow.core.entity.BuiltinAgents.isBuiltin(defn.name).asJson,
                      // prompt-panel 面板批（2026-10-09）：builtin nebflow 的提示词
                      // 双面投影（delegate 默认页签 + node 第二页签）——仅两面确异时
                      // 非空，其余 agent 恒空数组（前端回落单 prompt 展示，响应形状
                      // 向后兼容）。判据单点 = BuiltinAgents.panelPromptFaces。
                      "promptFaces" -> nebflow.core.entity.BuiltinAgents
                        .panelPromptFaces(defn.name)
                        .map { case (face, prompt) =>
                          Json.obj("face" -> face.asJson, "systemPrompt" -> prompt.asJson)
                        }
                        .asJson
                    )
                  )
            yield result
        }

      // GET /agents/:name/model — the agent's model-chain read face (the /model
      // contract). mode = "explicit" when the slot carries a non-empty own
      // chain, "follow" otherwise; chain = the own stored chain (null when
      // following); effectiveChain = what the engine resolves (own chain >
      // Bot 默认模型链路 > seed chain); resolvedFrom names the resolution
      // source; current = the healthy head of the effective chain; settable =
      // whether PUT accepts writes for this agent.
      //
      // 🔴 槽名面（2026-12-11 拍板）：正式面 = `/agents/bot-default/model`。
      // 历史拼写 `/agents/Nebula/model`（模型类曾经住在根 agent 家里）与
      // `/agents/main/model`（三类收敛批的类别标识）是**兼容别名**——两条都经
      // `ModelRoles.canonicalSlotName` 归一到同一个规范目录 `agents/bot-default/`，
      // 读写照旧生效（老客户端/老脚本零改动，也不会写进没人读的旧目录）。
      // 选择别名而非拒绝的理由：`Nebula` 在 2026-12-11 之前是**正式**写面（设置页、
      // /model 面板、CLI 与多条 E2E 都在用），一次硬拒会静默打断已在跑的旧面；
      // 别名是纯向前兼容，规范落点仍单点（`agents/bot-default/agent.json`）。
      //
      // chain-face (modelcfg batch): this is the ONE shape the /model panel and
      // the CLI read (`web/js/modelPanel.js` keys on `effectiveChain` and
      // `resolvedFrom`; `cli/ModelCommand.scala` builds its write body from
      // `chain | effectiveChain`). The older flat shape it replaces (model /
      // preferred / fallbacks / default / preset) has no consumer left in the
      // tree, and its `resolvedFrom` vocabulary was a different one
      // ("preset"|"legacy-model"|…) — the chain face reports
      // own-chain|nebula-chain|seed, so merging the two would make the field
      // mean two things at once.
      case req @ GET -> Root / "agents" / agentName / "model" =>
        withAuth(req) {
          if !isValidAgentName(agentName) then BadRequest(Json.obj("error" -> "Invalid agent name".asJson))
          else
            // 槽名归一（wire 拼写 / 历史别名 / 槽目录名同点）：`agents/<槽>/agent.json`
            // 是唯一被引擎读取的位置——不归一 ⇒ `PUT /agents/Nebula/model` 静默写进
            // 没人读的 agents/Nebula/。
            val slotName = nebflow.core.ModelRoles.canonicalSlotName(agentName)
            for
              // 模型粒度批（2026-11-06 20:36 作者令五类槽）：kernel/node/subagent 是
              // **虚拟模型槽**（nebflow.core.ModelRoles——只有 model sidecar、不是完整
              // agent 实体），EntityLoader 查无此人是正常态 ⇒ 槽名跳过存在性闸，
              // 直接进解析面（own chain 现读 + follow 语义与实体 agent 完全一致）。
              exists <-
                if nebflow.core.ModelRoles.isVirtualSlot(slotName) then IO.pure(true)
                else EntityLoader.findAgentByName(slotName).map(_.isDefined)
              result <-
                if !exists then NotFound(Json.obj("error" -> s"Agent '$agentName' not found".asJson))
                else
                  val policy = nebflow.core.SchemePolicy
                  val own = policy.ownChainOf(slotName).filter(policy.hasChain)
                  val mode = if own.isDefined then "explicit" else "follow"
                  (for
                    resolved <- sharedResources.providerRegistry.resolveDisplayedModel(slotName, own)
                    (effective, resolvedFrom) = resolved
                    candidates <- sharedResources.providerRegistry.getCandidatesForAgent(Some(effective))
                    (healthy, _) <- sharedResources.healthMonitor.filterCandidates(candidates)
                    current = healthy.headOption.map(c => s"${c.providerId}/${c.model}")
                    // 时段闸可见性（model-schedule-unavailable 批，2026-10-29）：
                    // effectiveChain 逐 ref 的不可用窗口声明（active = 当前在窗内）
                    // ——/model 面板据此灰显 + 说明；`current` 经链出口过滤后天然
                    // 只反映未受限模型。
                    // fallback 废除批：窗口声明只覆盖 preferred（fallbacks 不再被
                    // 请求链读取，声明它们的窗口是死数据）。
                    scheduleRestricted <- sharedResources.providerRegistry.scheduleWindowsByRef(
                      effective.preferred.toList
                    )
                    runningCount <- sharedResources.runningSlotCount(slotName)
                    body <- Ok(
                      Json.obj(
                        // 规范槽名（别名请求回读到的也是规范名——单一真相，避免面板
                        // 把 `Nebula` 当成第二个槽维护）。
                        "name" -> slotName.asJson,
                        "requestedName" -> agentName.asJson,
                        "mode" -> mode.asJson,
                        "chain" -> own.asJson,
                        "effectiveChain" -> effective.asJson,
                        "resolvedFrom" -> resolvedFrom.asJson,
                        "current" -> current.asJson,
                        "settable" -> policy.isSettable(agentName).asJson,
                        "runningCount" -> runningCount.asJson,
                        "scheduleRestricted" -> scheduleRestricted.collect {
                          case (ref, windows, active) if windows.nonEmpty =>
                            Json.obj(
                              "ref" -> ref.asJson,
                              "windows" -> windows.asJson,
                              "active" -> active.asJson
                            )
                        }.asJson
                      )
                    )
                  yield body)
            yield result
            end for
        }

      // PUT /agents/:name/model — write the slot's own model chain (the /model
      // write face; gate = SchemePolicy.SettableAgents). Body:
      // {"model": {"preferred": "...", "fallbacks": ["...", ...]}} sets an own
      // chain (bot-default = the platform default chain, a follower write = a
      // fork); null model or an empty chain returns the slot to the follow
      // state (the key is removed). Takes effect on the next turn via the
      // per-turn def reload. 历史拼写 `Nebula` / `main` 与正式名
      // `bot-default` 都写进同一个规范目录（见 GET 段的别名说明）。
      case req @ PUT -> Root / "agents" / agentName / "model" =>
        withAuth(req) {
          // 写面同样归一到槽目录名（判定/落盘/热应用全用规范形；不归一 ⇒ wire
          // 拼写会就地建出没人读的 agents/main/ sidecar——静默空写）。
          val slotName = nebflow.core.ModelRoles.canonicalSlotName(agentName)
          if !isValidAgentName(agentName) then BadRequest(Json.obj("error" -> "Invalid agent name".asJson))
          else if !nebflow.core.SchemePolicy.isSettable(slotName) then
            BadRequest(
              Json.obj(
                "error" ->
                  (s"Agent '$agentName' does not accept a model chain: only "
                    + nebflow.core.SchemePolicy.SettableAgents.toList.sorted.mkString(", ")
                    + " are settable. Other agents follow the Bot default chain.").asJson
              )
            )
          else
            req.as[Json].flatMap { body =>
              val applyToRunning =
                body.asObject.flatMap(_.apply("applyToRunning")).flatMap(_.asBoolean).getOrElse(false)
              // Accept {"model": {...}|null}; a bare {preferred, fallbacks}
              // body (no "model" key) is decoded as the chain itself.
              val parsed: Either[String, Option[nebflow.shared.AgentModelConfig]] =
                body.asObject.flatMap(_.apply("model")) match
                  case Some(m) =>
                    m.as[Option[nebflow.shared.AgentModelConfig]]
                      .left
                      .map(e => s"Invalid model chain: ${e.getMessage}")
                  case None =>
                    io.circe.parser
                      .decode[nebflow.shared.AgentModelConfig](body.noSpaces)
                      .left
                      .map(e => s"Invalid model chain: ${e.getMessage}")
                      .map(Some(_))
              parsed match
                case Left(err) => BadRequest(Json.obj("error" -> err.asJson))
                case Right(chainOpt) =>
                  // An empty chain (no preferred, no fallbacks) means follow:
                  // normalize it to key removal so agent.json carries no dead data.
                  val own = chainOpt.filter(nebflow.core.SchemePolicy.hasChain)
                  for
                    dirOpt <- EntityLoader.findAgentDir(slotName)
                    // builtin-def 批（2026-10-03）：builtin 名的 agent.json 是纯
                    // model-chain sidecar——新 home 上不存在 ⇒ 就地建最小 sidecar
                    // （{"name": ...}），再走既有 merge 写。模型链是用户设置，
                    // 依旧可写（SchemePolicy.SettableAgents 闸不变）。
                    resolvedDirOpt <- dirOpt match
                      case Some(dir) => IO.pure(Some(dir))
                      case None if nebflow.core.SchemePolicy.isSettable(slotName) =>
                        IO.blocking {
                          val dir = nebflow.shared.PathUtil.dataRoot / "agents" / slotName
                          os.makeDir.all(dir)
                          val jsonPath = dir / "agent.json"
                          if !os.exists(jsonPath) then
                            AtomicJson.writeSync(
                              jsonPath,
                              io.circe.Json.obj("name" -> slotName.asJson).noSpaces
                            )
                          Some(dir)
                        }
                      case None => IO.pure(None)
                    result <- resolvedDirOpt match
                      case Some(dir) =>
                        IO.blocking {
                          val jsonPath = dir / "agent.json"
                          io.circe.parser.parse(os.read(jsonPath)) match
                            case Right(parsedJson) =>
                              val stripped = parsedJson.asObject
                                .map(obj => Json.fromFields(obj.toMap.removed("model")))
                                .getOrElse(parsedJson)
                              val updated = own match
                                case Some(c) => stripped.deepMerge(Json.obj("model" -> c.asJson))
                                case None => stripped
                              AtomicJson.writeSync(jsonPath, updated.noSpaces)
                              true
                            case Left(_) => false
                        }.flatMap {
                          case true =>
                            val (effective, resolvedFrom) = nebflow.core.SchemePolicy.resolveModel(slotName, own)
                            val mode = if own.isDefined then "explicit" else "follow"
                            // Followers read the slot on their next turn. Explicit session
                            // pins, both in memory and on disk, are never changed here.
                            locally {
                              val persistedLeg = IO.unit
                              // config-single-source batch (2026-11-05): the Nebula
                              // primary chain IS the global chain, and its single
                              // source is `llm.fallback` in the config file. Mirror the
                              // write there so the panel edit is visible/editable in
                              // `stand.json` and the engine (which reads the file
                              // first) never serves a stale order. Failure is loud but
                              // non-fatal for the sidecar write that already landed.
                              val configLeg =
                                if slotName != nebflow.core.SchemePolicy.BotDefaultName then IO.unit
                                else
                                  // fallback 废除批：镜像进 llm.fallback 的链只带 preferred
                                  // （该段已退役为「全局默认模型」面，fallbacks 不再被读——
                                  // 不再往盘上写死数据）。
                                  nebflow.service.ConfigService
                                    .setFallbackChain(own.map(c => c.copy(fallbacks = Nil)))
                                    .attempt
                                    .flatMap {
                                      case Right(_) =>
                                        sharedResources.providerRegistry.setGlobalModel(
                                          own.map(_.copy(fallbacks = Nil))
                                        )
                                      case Left(e) =>
                                        IO.delay(
                                          nebflow.shared.NebflowLogger
                                            .forName("nebflow.config.fallback")
                                            .warnSync(
                                              s"[fallback-chain] mirroring the Nebula chain into llm.fallback failed: ${e.getMessage}"
                                            )
                                        )
                                    }
                              val runPinUpdate =
                                if applyToRunning && slotName == nebflow.core.ModelRoles.canonicalSlotName(agentName)
                                then sharedResources.repinRunningSlot(slotName, own)
                                else IO.pure(0)
                              for
                                _ <- configLeg
                                _ <- persistedLeg
                                repinnedRunning <- runPinUpdate
                                res <- Ok(
                                  Json.obj(
                                    "updated" -> true.asJson,
                                    "mode" -> mode.asJson,
                                    "chain" -> own.asJson,
                                    "effectiveChain" -> effective.asJson,
                                    "resolvedFrom" -> resolvedFrom.asJson,
                                    "repinnedRunning" -> repinnedRunning.asJson
                                  )
                                )
                              yield res
                            }
                          case false =>
                            InternalServerError(Json.obj("error" -> "Failed to write agent.json".asJson))
                        }
                      case None =>
                        NotFound(Json.obj("error" -> s"Agent '$agentName' not found".asJson))
                  yield result
                  end for
              end match
            }
          end if
        }

      // PUT /agents/:name/model — SUPERSEDED by the chain-face arm above.
      //
      // This second PUT for the same path was dead code: the chain-face PUT is
      // mounted first, so this arm never ran (the compiler's
      // "-Werror Unreachable case" is what surfaced it). It carried the
      // pre-modelcfg shape, and its companions are gone from the merged tree —
      // the `PUT /agents/:name/preset` sibling and the `/presets` CRUD family
      // were both PR-side-only (absent from MAINPRE) and are removed with this
      // wave, as is `computeResolvedFrom`, this arm's GET-side twin, which had
      // no remaining caller at all. Two handlers for one path is a routing
      // hazard regardless of reachability (a future reorder silently flips the
      // write contract), so the wave removes the stale copy rather than leaving
      // the pair. No merged-tree functionality is lost: its shape has no live
      // consumer — `/model` panel (`web/js/modelPanel.js`) and the CLI
      // (`cli/ModelCommand.scala`) both read the chain face.

      // ===== Entity API (Team/Flow/Agent management) =====

      // PUT /agents/:name — RETIRED 2026-09-06 (tool-face batch): the skills/
      // flows write-back is closed. Loud 410 so any stale client sees the
      // retirement instead of assuming the edit landed. agent.json skills/flows
      // declarations are still PARSED (decision A① — legacy grants stay live
      // until stage 3); only this write path is retired.
      case req @ PUT -> Root / "agents" / agentName =>
        withAuth(req) {
          if !isValidAgentName(agentName) then BadRequest(Json.obj("error" -> "Invalid agent name".asJson))
          else
            logger.warn(
              s"Rejected PUT /agents/$agentName — skills/flows write-back is definition/plugin-managed"
            )
            Gone(
              Json.obj(
                "error" -> "agent skills/flows write-back is not supported: per-agent capability config is definition/plugin-managed; agent.json is not written from the panel".asJson
              )
            )
        }

      // ── Agent display face（2026-10-21 诊断批症状⑧「头像/名称跨设备不同步」）──────
      // profile 面板「名称回车即存 / 头像登录后随账号同步」承诺的落盘与同步腿。定位：
      // **display 面**，不在 2026-09-06 skills/flows 退役射程内——那次退役针对的是
      // 「面板写能力配置」（tools/skills/flows 由 definition/plugin 管理），本组只写
      // 展示面（displayName + 头像字节），能力字段本表仍一字不写。前端写穿点 =
      // agentProfile.js（内存先写 + 事件刷新照旧，此组是持久/跨设备同步腿）；读取侧
      // agentsData 行（handleListAgents 折叠 agent.json）与 rootName 探针（静态
      // agents/<name>/agent.json）同源 ⇒ 同引擎多端天然收敛。
      //
      // identity-sync 批（2026-10-23）：落盘单点收拢进 AgentIdentityStore（加
      // identityUpdatedAt LWW 戳），写成功后经 AgentIdentitySync 把身份态外推到全部
      // 已配对设备（presence/relay 双腿既有通道）——多机各跑一个引擎实例时的跨机收敛
      // 腿；Soul.md 自我认知段落盘也由该写面统一触发（落到智能体的记忆）。
      //
      // 🔴 出生即包鉴权闸（新路由禁裸奔过夜）：全部三面 withAuth（ApiFull 会话/Bearer），
      //    与 GET /agents/:name 同 rail；agentName 白名单校验（拒路径穿越形态）。

      // PUT /agents/:name/display-name —— {"displayName": "..."}（trim 后 1–64 字）。
      // 写 agents/<name>/agent.json 的 displayName（AgentIdentityStore 单点：根名沿用
      // OnboardingArtifacts.writeDisplayName 同款 name 键补底纪律，非 root 不补——其
      // agent.json 恒有 name 键）。空值不做「清名」：显示名缺失的合法形态 = 从未起名
      // （onboarding 语义），面板侧置空走「还原机制名」= 不写盘。
      case req @ PUT -> Root / "agents" / agentName / "display-name" =>
        withAuth(req) {
          if !isValidAgentName(agentName) then BadRequest(Json.obj("error" -> "Invalid agent name".asJson))
          else
            req.as[Json].attempt.map(_.getOrElse(Json.obj())).flatMap { body =>
              val next = body.hcursor.downField("displayName").as[String].toOption.getOrElse("").trim
              if next.isEmpty || next.length > 64 then
                BadRequest(Json.obj("error" -> "displayName must be 1-64 chars".asJson))
              else
                AgentIdentityStore
                  .writeDisplayName(agentName, next)
                  .flatTap(_ => fireIdentityWriteTail(agentName))
                  .flatMap(_ => Ok(Json.obj("saved" -> true.asJson, "displayName" -> next.asJson)))
              end if
            }
        }

      // PUT /agents/:name/avatar —— {"dataUrl": "data:image/(png|jpeg|jpg|webp);base64,…"}
      // （前端已 ≤256px 降采样；此处字节闸 ≤200KB）。落 agents/<name>/avatar（扩展名
      // 无关的内容文件——GET 回显带 X-Avatar-Content-Type）。
      case req @ PUT -> Root / "agents" / agentName / "avatar" =>
        withAuth(req) {
          if !isValidAgentName(agentName) then BadRequest(Json.obj("error" -> "Invalid agent name".asJson))
          else
            req.as[Json].attempt.map(_.getOrElse(Json.obj())).flatMap { body =>
              val dataUrl = body.hcursor.downField("dataUrl").as[String].toOption.getOrElse("")
              val Decoded = """^data:image/(png|jpeg|jpg|webp);base64,([A-Za-z0-9+/=]+)$""".r
              dataUrl match
                case Decoded(contentType, b64) =>
                  scala.util.Try(java.util.Base64.getDecoder.decode(b64)).toOption match
                    case Some(bytes) if bytes.nonEmpty && bytes.length <= 200_000 =>
                      AgentIdentityStore
                        .writeAvatar(agentName, bytes)
                        .flatTap(_ => fireIdentityWriteTail(agentName))
                        .flatMap(_ => Ok(Json.obj("saved" -> true.asJson, "bytes" -> bytes.length.asJson)))
                    case Some(_) =>
                      BadRequest(Json.obj("error" -> "avatar must be 1-200KB".asJson))
                    case None =>
                      BadRequest(Json.obj("error" -> "dataUrl is not valid base64".asJson))
                case _ =>
                  BadRequest(Json.obj("error" -> "dataUrl must be a base64 image data URL".asJson))
              end match
            }
        }

      // GET /agents/:name/avatar/meta —— 前端收敛探针（identity-sync 批 2026-10-23）：
      // 只回元数据（sha256 + LWW 戳），零字节——旧本地键遮住服务端新值的根因修复面
      // （本地有值也从不下拉字节 ⇒ 换 meta 探针对账，sha 异才拉一次字节回填）。
      case req @ GET -> Root / "agents" / agentName / "avatar" / "meta" =>
        withAuth(req) {
          if !isValidAgentName(agentName) then BadRequest(Json.obj("error" -> "Invalid agent name".asJson))
          else
            IO.blocking(AgentIdentityStore.readRec(agentName)).flatMap { rec =>
              rec.avatarSha256 match
                case None =>
                  NotFound(Json.obj("error" -> "no custom avatar".asJson)).map(
                    _.putHeaders(Header.Raw(CIString("Cache-Control"), "private, no-store"))
                  )
                case Some(sha) =>
                  Ok(
                    Json
                      .obj("sha256" -> sha.asJson, "updatedAt" -> rec.updatedAt.asJson)
                      .deepMerge(Json.obj("displayName" -> rec.displayName.asJson))
                  ).map(
                    _.putHeaders(
                      Header.Raw(CIString("Cache-Control"), "private, no-store"),
                      Header.Raw(CIString("Vary"), "Authorization, Cookie")
                    )
                  )
            }
        }

      // GET /agents/:name/avatar —— 字节回显（fs2.Stream 显式实体：裸 Ok(Array[Byte])
      // 会命中 circe byte 数组编码器——/neblink/avatar 同款教训）；强 ETag=内容 sha256 +
      // If-None-Match 304（零重传）+ Cache-Control private（会话门后面）。
      case req @ GET -> Root / "agents" / agentName / "avatar" =>
        withAuth(req) {
          if !isValidAgentName(agentName) then BadRequest(Json.obj("error" -> "Invalid agent name".asJson))
          else
            IO.blocking {
              val p = PathUtil.dataRoot / "agents" / agentName / "avatar"
              if os.exists(p) && os.isFile(p) then Some(os.read.bytes(p)) else None
            }.flatMap {
              case None => NotFound(Json.obj("error" -> "no custom avatar".asJson))
              case Some(bytes) =>
                val sha = nebflow.neblink.misc.AvatarProxy.sha256Hex(bytes)
                val etag = "\"" + sha + "\""
                val inm = req.headers.get(CIString("If-None-Match")).map(_.head.value.trim).getOrElse("")
                if inm.nonEmpty && inm.contains(sha) then
                  IO.pure(
                    Response[IO](Status.NotModified)
                      .withHeaders(Headers(Header.Raw(CIString("ETag"), etag)))
                  )
                else
                  IO.pure(
                    Response[IO](Status.Ok)
                      .withEntity(fs2.Stream.emits(bytes).covary[IO])
                      .withHeaders(
                        Headers(
                          Header.Raw(CIString("Content-Type"), "application/octet-stream"),
                          Header.Raw(CIString("X-Avatar-Sha256"), sha),
                          Header.Raw(CIString("X-Avatar-Content-Type"), "image/*"),
                          Header.Raw(CIString("ETag"), etag),
                          Header.Raw(CIString("Cache-Control"), "private, no-cache"),
                          Header.Raw(CIString("Vary"), "Authorization, Cookie")
                        )
                      )
                  )
                end if
            }
        }

      // DELETE /agents/:name/avatar —— reset 面（面板「还原默认」走这里 + 本地键清除）。
      // 幂等：无头像也 200。identity-sync 批：清除同样加 LWW 戳 + 外推——对端按戳
      // 收敛清掉自己的头像文件，前端 meta 探针 404 ⇒ 本地键清除（v1「另一端本地
      // 旧键仍优先」的已知限制就此闭合）。
      case req @ DELETE -> Root / "agents" / agentName / "avatar" =>
        withAuth(req) {
          if !isValidAgentName(agentName) then BadRequest(Json.obj("error" -> "Invalid agent name".asJson))
          else
            AgentIdentityStore
              .clearAvatar(agentName)
              .flatTap(_ => fireIdentityWriteTail(agentName))
              .flatMap(_ => Ok(Json.obj("cleared" -> true.asJson)))
        }

      // (2026-09-20 device-face hardening batch) 11-route takedown: GET /skills was
      // RETIRED here — 仓内零调用点 (the plugins page has asserted since the unified
      // plugin system that it must NOT call it: tests/sidebar-plugins.spec.mjs:396).

      // ── Plugins（阶段 2b §B.3：面板审批清单 + CLI 对等）─────────────

      // GET /plugins — 注册表全量（含已封禁项 / 拒载原因 + 清单数据；无审批批 2026-09-13
      // 后条目面无「待审」形态，受信与否 = 在位 ∧ 未被封禁）。
      // 审批清单区块（§B.3）：元信息 / skills 摘要（前 20 行）/ mcp（env 只出键名，
      // 值打码）/ org.nebflow/tools 申请 / 信任状态与 digest。
      case req @ GET -> Root / "plugins" =>
        withAuth(req) {
          val typeFilter = req.params
            .get("type")
            .orElse(req.params.get("kind"))
            .map(_.trim.toLowerCase)
            .filter(_.nonEmpty)
          val scopeFilter = req.params
            .get("scope")
            .map(_.trim.toLowerCase)
            .filter(_.nonEmpty)
          for
            (plugins, rejected) <- nebflow.core.plugin.PluginRegistry.listWithRejected()
            byType = typeFilter match
              case Some(t) => plugins.filter(_.pluginType.wireName.equalsIgnoreCase(t))
              case None => plugins
            filtered = scopeFilter match
              case Some(s) => byType.filter(p => nebflow.core.plugin.PluginRegistry.scopeOf(p).equalsIgnoreCase(s))
              case None => byType
            entries = filtered.sortBy(_.name).map(nebflow.core.plugin.PluginRegistry.approvalManifest)
            rejectedEntries = rejected.sortBy(_._1).map { case (n, r) =>
              Json.obj("name" -> n.asJson, "reason" -> r.asJson)
            }
            result <- Ok(Json.obj("plugins" -> entries.asJson, "rejected" -> rejectedEntries.asJson))
          yield result
        }

      // ── dynload-layer2 第二层：agent 自选插件挂载（作者令三连 02:22 两层 / 08:12
      // CLI / 08:27 插件为单位）─────────────────────────────────────────────

      // GET /plugins/available?session=<id> — 查询面：已安装 ∧ 派发许可内 ∧ 本会话
      // 未挂载的插件（名称/一句话描述/工具·技能·MCP 面/挂载态，--json 机读同构）。
      // 无会话 = 全局清单照列、每条 mountable:false（查询允许无会话；加载必须有
      // 会话——改令第 1 条）。agentLoad 开关关 ⇒ 400（全关=面不可用）。
      case req @ GET -> Root / "plugins" / "available" =>
        withAuth(req) {
          if !nebflow.core.DynamicToolLoadConfig.snapshot().agentLoad then
            BadRequest(
              Json.obj("error" -> "dynamic plugin loading is disabled (dynload.agentLoad.enabled=false)".asJson)
            )
          else
            val sessionOpt = req.params.get("session").map(_.trim).filter(_.nonEmpty)
            for
              defs <- nebflow.core.plugin.PluginRegistry.scan()
              reg <- sharedResources.agentRegistry.get
              isTemp <-
                if sharedResources.sessionStore == null then IO.pure(false)
                else nebflow.agent.BotIdentityResolver.isTempSession(sessionOpt, sharedResources.sessionStore)
              sessionKnown = sessionOpt.exists(reg.contains) || isTemp
              knownSessionOpt = sessionOpt.filter(_ => sessionKnown)
              spawnIds = knownSessionOpt
                .map(sid => nebflow.core.plugin.DynLoadObservation.lastObservedServerIds(sid))
                .getOrElse(Set.empty[String])
              layer2 = knownSessionOpt
                .map(sid => nebflow.core.plugin.SessionPluginMounts.mountedPluginNames(sid))
                .getOrElse(Set.empty[String])
              entries = nebflow.core.plugin.SessionPluginMounts.availableEntries(defs, spawnIds, layer2, sessionKnown)
              _ <- IO.blocking(
                knownSessionOpt.foreach { sid =>
                  val avail = entries.count(e => e.hcursor.downField("mountable").as[Boolean].getOrElse(false))
                  nebflow.core.plugin.DynLoadObservation
                    .event(nebflow.core.plugin.DynLoadObservation.Query, sid, Map("availableCount" -> avail.toString))
                }
              )
              result <- Ok(
                Json.obj(
                  "session" -> sessionOpt.asJson,
                  "sessionKnown" -> sessionKnown.asJson,
                  "available" -> entries.asJson
                )
              )
            yield result
        }

      // POST /plugins/mount {"session","plugin"} — 加载面：整插件挂载进当前会话。
      // 守门链（SessionPluginMounts.guard 单点）：开关 → 已安装受信 → 派发许可内（既有
      // 项目侧口径，不放宽）；随后**标准权限卡机制**（2026-12-12 统一批：档位判定 /
      // 卡帧 / 有界等待 / 超时撤卡全部复用工具审批链的单点 ⇒ 全部放行档不弹卡）。
      // 批准后：PluginMcpManager.acquire 按需启动 MCP ＋ 账本记账（单调幂等）＋
      // ImmediateInput 通知会话（工具下一腿 StaticWire 批量进 tools、技能知识进尾部）。
      // 拒绝/超时 = 账本零写入（fail-closed）。等待上限 = 标准权限等待超时
      // （`NEBFLOW_PERMISSION_WAIT_TIMEOUT_SEC`，缺省 10min），请求体不再带 `waitSecs`。
      case req @ POST -> Root / "plugins" / "mount" =>
        withAuth(req) {
          req.as[Json].attempt.flatMap {
            case Left(_) => BadRequest(Json.obj("error" -> "JSON body required: {session, plugin}".asJson))
            case Right(body) =>
              val sessionOpt = body.hcursor.downField("session").as[String].toOption.map(_.trim).filter(_.nonEmpty)
              val pluginName = body.hcursor.downField("plugin").as[String].toOption.map(_.trim).filter(_.nonEmpty)
              (sessionOpt, pluginName) match
                case (Some(session), Some(plugin)) if isValidAgentName(plugin) =>
                  mountPluginIntoSession(session, plugin, sharedResources)
                case _ =>
                  // 无会话标识（或会话/插件名缺失）⇒ 只许查询、拒绝加载（改令第 1 条）。
                  BadRequest(
                    Json.obj(
                      "error" -> "mount requires a session id (env STAND_SESSION_ID injected by Bash, or explicit --session) and a valid plugin name".asJson
                    )
                  )
          }
        }

      case req @ GET -> Root / "plugins" / "catalogs" =>
        withAuth(req) {
          Ok(Json.obj("catalogs" -> nebflow.core.plugin.PluginDistributionCatalog.configuredSourceIds.asJson))
        }

      case req @ GET -> Root / "plugins" / "install-link" / "resolve" =>
        withAuth(req) {
          import nebflow.core.plugin.PluginInstallLink
          req.params.get("link").toRight("link is required").flatMap(PluginInstallLink.parse) match
            case Left(err) => Ok(Json.obj("ok" -> false.asJson, "error" -> err.asJson))
            case Right(link) =>
              PluginInstallLink.resolveAcrossConfigured(link).flatMap {
                case Left(err) => Ok(Json.obj("ok" -> false.asJson, "error" -> err.asJson))
                case Right(m) =>
                  val p = m.resolved.pkg
                  val v = m.resolved.v
                  Ok(
                    Json.obj(
                      "ok" -> true.asJson,
                      "id" -> p.id.asJson,
                      "version" -> v.version.asJson,
                      "sha256" -> v.sha256.asJson,
                      "size" -> v.size.asJson,
                      "publisherKeyId" -> p.publisherKeyId.asJson,
                      "publisherClass" -> p.publisherClass.map(_.label).asJson,
                      "catalogSource" -> m.catalog.sourceId.asJson,
                      "yanked" -> v.yanked.asJson
                    )
                  )
              }
          end match
        }

      case req @ POST -> Root / "plugins" / "install-link" =>
        withAuth(req) {
          req.as[Json].attempt.flatMap { body =>
            body.toOption.flatMap(_.hcursor.get[String]("link").toOption) match
              case None => BadRequest(Json.obj("ok" -> false.asJson, "error" -> "link is required".asJson))
              case Some(link) =>
                nebflow.core.plugin.PluginSourceInstall.installFromLink(link).flatMap {
                  case Left(err) => BadRequest(Json.obj("ok" -> false.asJson, "error" -> err.asJson))
                  case Right(msg) => Ok(Json.obj("ok" -> true.asJson, "message" -> msg.asJson))
                }
          }
        }

      // GET /plugins/catalog — 分发器目录段同源（trusted only；前端调试/预览用）
      case req @ GET -> Root / "plugins" / "catalog" =>
        withAuth(req) {
          nebflow.core.plugin.PluginRegistry.renderCatalog().flatMap { catalog =>
            Ok(Json.obj("catalog" -> catalog.asJson))
          }
        }

      // GET /plugins/sources — 逐包安装来源（P2 源引用批：P1 provenance 账本的投影读面，
      // 远程发布源设计稿 §4.4 最小集）。**零网络**：只读本机账本（<dataRoot>/plugin-sources/），
      // 永不外呼（R4 零超时纪律——远端「有新版」检查面属 P3，且只挂用户驱动事件）。
      // official = via ∈ {official, seed}（官方身份的两条来路：官方源安装 / 随引擎分发）。
      case req @ GET -> Root / "plugins" / "sources" =>
        withAuth(req) {
          nebflow.core.plugin.PluginRegistry.scan().flatMap { plugins =>
            IO.blocking {
              val known = List.newBuilder[io.circe.Json]
              val unknown = List.newBuilder[io.circe.Json]
              plugins.sortBy(_.name).foreach { p =>
                import nebflow.core.plugin.PluginSourceLedger.*
                query(p.name) match
                  case Known(e) =>
                    val base = JsonObject.empty
                      .add("name", e.name.asJson)
                      .add("version", e.version.asJson)
                      .add("digest", e.digest.asJson)
                      .add("via", e.via.label.asJson)
                      .add("kind", e.kind.label.asJson)
                      .add("installedAt", e.installedAt.asJson)
                      .add("official", ((e.via == Via.Seed || e.via == Via.Official)).asJson)
                    // §12.1 分发信任面（additive 分轴投影；旧 via 基 official 字段保留——通道面）：
                    // officialBadge = 官方根键签名 ∧ publisherClass=official（A 期无目录签名 ⇒ 恒 false）；
                    // publisherClass/预留空值族缺席 ≠ null（§12.1）。
                    val distribution = JsonObject.empty
                      .add("origin", e.distribution.origin.label.asJson)
                      .add("trustLevel", e.distribution.trustLevel.label.asJson)
                      .add("distributionOwner", e.distribution.distributionOwner.label.asJson)
                    val distWithPublisher = e.distribution.publisherClass
                      .fold(distribution)(p => distribution.add("publisherClass", p.label.asJson))
                    val withDist = base
                      .add("distribution", Json.fromJsonObject(distWithPublisher))
                      .add("updatePolicy", e.updatePolicy.label.asJson)
                      .add("pinned", e.pinned.asJson)
                      .add(
                        "officialBadge",
                        nebflow.core.plugin.PluginDistributionTrust
                          .officialBadge(signedByOfficialRootKey = false, e.distribution.publisherClass)
                          .asJson
                      )
                    val withUrl = e.url.fold(withDist)(u => withDist.add("url", u.asJson))
                    val withPin = e.pin.fold(withUrl)(pin => withUrl.add("pin", pin.toJson))
                    known += Json.fromJsonObject(withPin)
                  case UnknownSource(reason) =>
                    unknown += Json.obj("name" -> p.name.asJson, "reason" -> reason.asJson)
                end match
              }
              Json.obj("sources" -> known.result().asJson, "unknownSources" -> unknown.result().asJson)
            }.flatMap(Ok(_))
          }
        }

      // GET /plugins/updates — **源化插件的更新面**（作者令 2026-11-01 22:55「运行时插件
      // 不是应该要能热更新吗，立即使用我们最新的版本」）。逐包（= 源声明表，
      // `nebflow.json → plugins.sources` ∪ 代码内建 [[PluginSourceCatalog.Builtins]]）
      // 给出安装版本 / 远端版本 / 状态。**用户驱动**：只在面板打开或点「检查更新」时跑
      // （每包一次 ls-remote + 一次浅克隆读版本号），无后台轮询、无定时器。
      // 远端不可达 ⇒ `state=unreachable` + 原因，**包照常可用**（本地那一份在位即信任）。
      case req @ GET -> Root / "plugins" / "updates" =>
        withAuth(req) {
          nebflow.core.plugin.PluginSourceSync.checkAll().flatMap { statuses =>
            val entries = statuses.map(nebflow.core.plugin.PluginSourceSync.statusJson)
            Ok(
              Json.obj(
                "sources" -> entries.asJson,
                "updatable" -> statuses.count(_.updateAvailable).asJson
              )
            )
          }
        }

      // POST /plugins/:name/source/update — **拉取更新并生效**（body 可选：
      // {"commit": "<40-hex>"} 钉到指定 commit，缺省跟声明分支 tip）。
      // 落盘语义 = 暂存拉取 → 布局/身份校验 → 备份旧版 → **原子换装** → 账本落 pin
      // → 审计行。零重启：装载读面是 mtime 缓存（PluginRegistry.snapshot），换装后
      // 下一条读命令即见新内容；已在飞节点保持其注入内容（新派发生效）。
      // 失败 ⇒ 400 + 人读原因（含稳定错误码），**在位版本零变化**（远端不可达不是事故，
      // 是「保持本地版本」的正常结局）。
      case req @ POST -> Root / "plugins" / name / "source" / "update" =>
        withAuth(req) {
          if !isValidAgentName(name) then BadRequest(Json.obj("error" -> "Invalid plugin name".asJson))
          else
            req.as[Json].attempt.map(_.getOrElse(Json.obj())).flatMap { body =>
              val commit = body.hcursor.downField("commit").as[String].toOption.map(_.trim).filter(_.nonEmpty)
              nebflow.core.plugin.PluginSourceSync.update(name, commit, "panel/rest").flatMap {
                case Right(r) =>
                  Ok(
                    ApiJson.okMessage(
                      s"Plugin '$name' updated: v${r.fromVersion} → v${r.toVersion} (commit ${r.commit.take(12)}…, " +
                        s"digest ${r.digest.take(12)}…, plan ${r.planId}). ${r.effective}" +
                        r.backupDir.fold("")(b => s" Previous version backed up at $b.")
                    )
                  )
                case Left(err) => BadRequest(Json.obj("error" -> err.asJson))
              }
            }
        }

      // GET /plugins/:name/source — 单包源状态（面板卡片的「来源 + 版本」行数据源）。
      case req @ GET -> Root / "plugins" / name / "source" =>
        withAuth(req) {
          if !isValidAgentName(name) then BadRequest(Json.obj("error" -> "Invalid plugin name".asJson))
          else
            nebflow.core.plugin.PluginSourceSync.check(name).flatMap { st =>
              Ok(Json.obj("source" -> nebflow.core.plugin.PluginSourceSync.statusJson(st)))
            }
        }

      // POST /plugins/:name/approve — **兼容保留**（无审批批 2026-09-13 起 UI 主线不再调用）：
      // 写一条审批审计记录（digest + 逐文件快照）到 `plugins.trust`。⚠️ 该记录**不再决定
      // 装载**（在位即信任），但它是 seed 覆盖的**仲裁基准**（`trustRecordDigest`）⇒ 手动
      // approve 一个用户改过的默认集包会让下次 boot 的种子镜像覆盖视为「干净」。
      // **堵口（安全批 2026-10-29 ④b）**：默认集包 ∧ runtime digest ≠ 种子 digest ⇒
      // **拒绝**（400 + 指引）—— approve 的基准前移会让下一次 boot 的 reconcile 判
      // 「runtime == trusted」⇒ 出厂镜像覆盖用户版（有备份，但用户意图被静默否决）。
      // 显式接受种子版的两条路：删目录让种子自愈装回（自动 approve 出厂 digest），或
      // 手动恢复种子内容后再 approve。非默认集包不受此闸（approve 只是审计记录）。
      // 名字段白名单校验（拒绝路径穿越形态）。
      case req @ POST -> Root / "plugins" / name / "approve" =>
        withAuth(req) {
          if !isValidAgentName(name) then BadRequest(Json.obj("error" -> "Invalid plugin name".asJson))
          else
            (for
              defs <- nebflow.core.plugin.PluginRegistry.scan()
              guard <- IO.blocking {
                defs.find(_.name == name) match
                  case None => Right(()) // 不在注册表 ⇒ 交给 approve 本身报 not found
                  case Some(p) =>
                    if SeedService.approveWouldRewriteDefaultBaseline(name, p.digest) then
                      Left(
                        s"Refused: '$name' is a default-set plugin and its on-disk content differs from the shipped seed " +
                          "(digest mismatch). Approving now would rewrite the reconcile baseline and let the next boot's " +
                          "seed mirror overwrite your copy (a pre-sync backup is kept, but your changes are rolled). " +
                          "Accept the seed version explicitly first: delete " + PathUtil.dataRoot / "plugins" / name +
                          " and let the seed reinstall it (auto-approved factory digest), then re-run approve if needed."
                      )
                    else Right(())
              }
              res <- guard match
                case Left(err) => IO.pure(Left(err): Either[String, String])
                case Right(()) => nebflow.core.plugin.PluginRegistry.approve(name)
            yield res).flatMap {
              case Right(msg) => Ok(ApiJson.okMessage(msg))
              case Left(err) => BadRequest(Json.obj("error" -> err.asJson))
            }
        }

      // POST /plugins/:name/revoke — **封禁**（deny-list；2026-09-13 无审批批语义变更）：
      // 写 `plugins.revoked.<name> = {at, by, reason}`（**独立命名空间**，不被任何 approve
      // 抹掉）⇒ ① 不进分发器目录 ② 闸 A/B/C/E 拒（resolve Left）③ 在飞 MCP 下个 30s
      // 重验 tick 停掉。路径名保留（零迁移），语义从「撤回审批」翻转为「点名封禁」。
      // body（可选）：{"reason": "…"}。**解封**走下方 /unblock。
      case req @ POST -> Root / "plugins" / name / "revoke" =>
        withAuth(req) {
          if !isValidAgentName(name) then BadRequest(Json.obj("error" -> "Invalid plugin name".asJson))
          else
            req.as[Json].attempt.map(_.getOrElse(Json.obj())).flatMap { body =>
              val reason = body.hcursor.downField("reason").as[String].toOption.getOrElse("")
              nebflow.core.plugin.PluginBlockPolicy.block(name, reason, "panel/rest").flatMap {
                case Right(_) =>
                  Ok(
                    ApiJson.okMessage(
                      s"Plugin '$name' is now BLOCKED (deny-list) — it leaves the catalog, is refused on " +
                        "new dispatches and at node start, and its in-flight MCP servers are stopped within 30s. " +
                        s"Unblock with POST /api/plugins/$name/unblock or CLI 'stand plugin unblock $name'."
                    )
                  )
                case Left(err) => BadRequest(Json.obj("error" -> err.asJson))
              }
            }
        }

      // POST /plugins/:name/unblock — **解封**（2026-09-13 新增）：删 `plugins.revoked.<name>`
      // ⇒ 回落「在位即信任」（目录/派发/装载恢复；已停的在飞 MCP 需重新派发才回来）。
      case req @ POST -> Root / "plugins" / name / "unblock" =>
        withAuth(req) {
          if !isValidAgentName(name) then BadRequest(Json.obj("error" -> "Invalid plugin name".asJson))
          else
            nebflow.core.plugin.PluginBlockPolicy.unblock(name, "panel/rest").flatMap {
              case Right(_) =>
                Ok(
                  ApiJson.okMessage(
                    s"Plugin '$name' unblocked — back to presence trust: it re-enters the catalog and is " +
                      "available for new dispatches on the next scan."
                  )
                )
              case Left(err) => BadRequest(Json.obj("error" -> err.asJson))
            }
        }

      // POST /plugins/:name/remove — **卸载**（2026-10-29 作者令「除了 toggle，我们
      // 应该还要多一个卸载」）：写 `plugins.removed.<name>`（出册，独立命名空间——
      // 与 revoke「封禁·可逆」语义分清）＋ 默认**删目录**；body（可选）：
      // {"deleteDir": false} = 仅停用腿（目录保留、出册不变）；{"reason": "…"}。
      // 成功后落插件存在台账 userRemoved 墓碑（SeedService.markUserRemoved）——
      // 默认集包不被种子自愈装回。出册 = 注册表面整体消失（目录/resolve/派发全拒；
      // 在飞 MCP 由既有 revalidate ≤30s 停）。重装（stand plugin add / 面板 add）
      // 显式清出册标记（PluginRemovePolicy.reinstate）。
      case req @ POST -> Root / "plugins" / name / "remove" =>
        withAuth(req) {
          if !isValidAgentName(name) then BadRequest(Json.obj("error" -> "Invalid plugin name".asJson))
          else
            req.as[Json].attempt.map(_.getOrElse(Json.obj())).flatMap { body =>
              val deleteDir = body.hcursor.downField("deleteDir").as[Boolean].toOption.getOrElse(true)
              val reason = body.hcursor.downField("reason").as[String].toOption.getOrElse("")
              nebflow.core.plugin.PluginRemovePolicy.remove(name, reason, "panel/rest", deleteDir).flatMap {
                case Right(msg) =>
                  SeedService.markUserRemoved(name).flatMap(_ => Ok(ApiJson.okMessage(msg)))
                case Left(err) => BadRequest(Json.obj("error" -> err.asJson))
              }
            }
        }

      // POST /plugins/:name/disable | /enable — **令 1 派发开关**（2026-09-12）：
      // 只写 `plugins.dispatch.<name>.authorEnabled`（durable 作者意图层）⇒ **只影响
      // 未来派发**：新节点拿不到该插件（闸 A 拒），已在飞/已派发节点**零影响**
      // （闸 B/C/E/D 只判内容面），已注入的 `<injected-plugins>` 提示词全文与审计
      // 留存不变。不放宽内容面（未受信的包此路依然无效）。
      case req @ POST -> Root / "plugins" / name / "disable" =>
        withAuth(req) {
          dispatchSwitch(name, enable = false)
        }
      case req @ POST -> Root / "plugins" / name / "enable" =>
        withAuth(req) {
          dispatchSwitch(name, enable = true)
        }

      // PUT /plugins/:name/projects — 配置非 Bot 插件的归属项目列表（支持 0 / 1 / >1 个；
      // 空数组即恢复为通用插件；Bot 型插件拒绝配置）。持久化落 nebflow.json → plugins.projects.<name>。
      case req @ PUT -> Root / "plugins" / name / "projects" =>
        withAuth(req) {
          if !isValidAgentName(name) then BadRequest(Json.obj("error" -> "Invalid plugin name".asJson))
          else
            req.as[Json].attempt.flatMap {
              case Left(_) =>
                BadRequest(Json.obj("error" -> "Invalid JSON body; expected {\"projects\": [...]}".asJson))
              case Right(body) =>
                body.hcursor.downField("projects").as[List[String]] match
                  case Left(_) =>
                    BadRequest(Json.obj("error" -> "Field 'projects' must be an array of strings".asJson))
                  case Right(rawProjects) =>
                    nebflow.core.plugin.PluginRegistry.listWithRejected().flatMap { case (plugins, _) =>
                      plugins.find(_.name == name) match
                        case None =>
                          NotFound(Json.obj("error" -> s"Plugin '$name' not found".asJson))
                        case Some(p) if p.pluginType == nebflow.core.plugin.PluginRegistry.PluginType.Bot =>
                          BadRequest(
                            Json.obj("error" -> s"Bot-type plugin '$name' cannot be assigned to projects".asJson)
                          )
                        case Some(_) =>
                          nebflow.core.plugin.PluginProjectScopePolicy
                            .setProjects(name, rawProjects, "panel/rest")
                            .flatMap {
                              case Left(err) => BadRequest(Json.obj("error" -> err.asJson))
                              case Right(normalized) =>
                                nebflow.core.plugin.PluginRegistry.listWithRejected().flatMap { case (updated, _) =>
                                  val manifestOpt = updated
                                    .find(_.name == name)
                                    .map(nebflow.core.plugin.PluginRegistry.approvalManifest)
                                  val scope = if normalized.nonEmpty then "project" else "general"
                                  Ok(
                                    Json.obj(
                                      "ok" -> true.asJson,
                                      "name" -> name.asJson,
                                      "projects" -> normalized.asJson,
                                      "scope" -> scope.asJson,
                                      "plugin" -> manifestOpt.getOrElse(Json.Null)
                                    )
                                  )
                                }
                            }
                    }
            }
        }

      // POST /plugins/:name/dispatch/grant — **过渡期临时派发授权**（设计 R8：
      // 过渡只能**放宽**、带 TTL 自动失效、不污染作者意图）。body（可选）：
      // {"ttlSecs": 1800, "refs": ["n-…"], "reason": "…"}。缺省 ttlSecs=1800。
      case req @ POST -> Root / "plugins" / name / "dispatch" / "grant" =>
        withAuth(req) {
          if !isValidAgentName(name) then BadRequest(Json.obj("error" -> "Invalid plugin name".asJson))
          else
            req.as[Json].attempt.map(_.getOrElse(Json.obj())).flatMap { body =>
              val c = body.hcursor
              val ttl = c.downField("ttlSecs").as[Long].toOption.getOrElse(1800L)
              val refs = c.downField("refs").as[List[String]].toOption.getOrElse(Nil)
              val reason = c.downField("reason").as[String].toOption.getOrElse("temporary dispatch grant via REST")
              nebflow.core.plugin.PluginDispatchPolicy.grantTransition(name, ttl, refs, reason, "rest").flatMap {
                case Right(_) =>
                  Ok(
                    ApiJson.okMessage(
                      s"Plugin '$name' temporary dispatch grant recorded (ttlSecs=$ttl, refs=${refs.mkString(",")}) — new dispatches may use it until it expires; the author's intent is untouched"
                    )
                  )
                case Left(err) => BadRequest(Json.obj("error" -> err.asJson))
              }
            }
        }

      // (2026-09-20 device-face hardening batch) 11-route takedown, authorised by
      // the author: POST /plugins/:name/dispatch/clear and GET /flows/list were
      // RETIRED here — both 仓内零调用点 in the classify pass. The sibling
      // POST /plugins/:name/dispatch/grant above stays (it has a BE caller).

      // ── Social interface channels (socpanel batch, 2026-09-19) ────────────
      // Design = `socremote-design` (n-5c95367d) arch §7.2/§7.3. Config lives in
      // the top-level `socialChannels` key of nebflow.json; a pasted credential
      // goes through the EXISTING core/CredentialFileAcl narrowing and the config
      // keeps only its path. 🔴 No response ever carries secret content — the
      // read side answers the mechanical triple `{exists, modeOk, readable}`.
      // All three endpoints sit behind the shared auth gate (withAuth).
      case req @ GET -> Root / "social" / "channels" =>
        withAuth(req) {
          // feishubridge: the LIVE adapter registration set (BridgeManager) feeds
          // the per-channel adapterRegistered flags; without a manager the
          // phase-1 answer (none registered) is served unchanged.
          val registered: IO[Set[String]] = sharedResources.bridgeManager match
            case Some(m) => m.registeredNames
            case None => IO.pure(Set.empty)
          registered.flatMap { set =>
            IO.blocking(nebflow.social.SocialChannels.channelsJson(PathUtil.dataRoot, set)).flatMap(json => Ok(json))
          }
        }

      // (C4) Feishu-only. All logic lives in `nebflow.social`, these cases only
      // compose it. 🔴 No response ever carries a secret — appId is an
      // identifier (displayable, same face as the scan-bind done payload);
      // secret material stays behind the `_ref` triple.
      case req @ GET -> Root / "social" / "channels" / "feishu" / "connection" =>
        withAuth(req) {
          val live: IO[Option[nebflow.social.FeishuBridgePlugin]] =
            sharedResources.bridgeManager match
              case Some(m) =>
                m.plugin(nebflow.social.FeishuBridgePlugin.Name)
                  .map(_.collect { case p: nebflow.social.FeishuBridgePlugin => p })
              case None => IO.pure(None)
          live.flatMap(p => Ok(nebflow.social.FeishuBridgePlugin.connectionJson(PathUtil.dataRoot, p)))
        }

      case req @ GET -> Root / "social" / "channels" / "feishu" / "bindings" =>
        withAuth(req) {
          sessionStore.listSessions.flatMap(metas => Ok(nebflow.social.FeishuBridgePlugin.bindingsJson(metas)))
        }

      // Body {"sessionId": "..."} sets (durable); {"sessionId": null} / a blank
      // value clears (unset = null again). Auto-bind only fires while a default
      // session is set (C4).
      case req @ PUT -> Root / "social" / "channels" / "feishu" / "default-session" =>
        withAuth(req) {
          req.as[Json].attempt.flatMap {
            case Left(_) =>
              BadRequest(
                Json.obj(
                  "error" -> "invalid_field".asJson,
                  "reason" -> "request body must be a JSON object".asJson
                )
              )
            case Right(body) =>
              val sid = body.hcursor
                .downField("sessionId")
                .as[Option[String]]
                .getOrElse(None)
                .map(_.trim)
                .filter(_.nonEmpty)
              IO.blocking(nebflow.social.SocialChannels.setDefaultSessionId(PathUtil.dataRoot, "feishu", sid))
                .flatMap {
                  case Right(_) => Ok(Json.obj("ok" -> true.asJson, "sessionId" -> sid.asJson))
                  case Left(err) => socialErrorResponse(err)
                }
          }
        }

      // The read leg of the pair above: the panel needs the current default
      // without a write, and `null` here means "unset" (not "unreadable").
      case req @ GET -> Root / "social" / "channels" / "feishu" / "default-session" =>
        withAuth(req) {
          IO.blocking(nebflow.social.SocialChannels.defaultSessionId(PathUtil.dataRoot, "feishu"))
            .flatMap(sid => Ok(Json.obj("sessionId" -> sid.asJson)))
        }

      // 绑定即通批 (weixin bind-through, 2026-10-11): the default-session face
      // grows a PER-CHANNEL spelling — PUT/GET /social/channels/{channel}/
      // default-session, whitelist {feishu, weixin-ilink}. The literal feishu
      // arms above still match first and keep their byte-identical behavior;
      // this pair serves the SAME set/clear/read contract for weixin-ilink
      // (the scan-bind auto-wire writes it; the REST face can read/backfill).
      // An off-whitelist channel answers the same `400 unknown_channel` shape
      // the social save face answers for an unknown card
      // (socialErrorResponse's UnknownChannel arm). Both arms sit behind the
      // same withAuth gate as the literal pair.
      case req @ PUT -> Root / "social" / "channels" / channel / "default-session" =>
        withAuth(req) {
          if !DefaultSessionChannels.contains(channel) then
            BadRequest(Json.obj("error" -> "unknown_channel".asJson, "channel" -> channel.asJson))
          else
            req.as[Json].attempt.flatMap {
              case Left(_) =>
                BadRequest(
                  Json.obj(
                    "error" -> "invalid_field".asJson,
                    "reason" -> "request body must be a JSON object".asJson
                  )
                )
              case Right(body) =>
                val sid = body.hcursor
                  .downField("sessionId")
                  .as[Option[String]]
                  .getOrElse(None)
                  .map(_.trim)
                  .filter(_.nonEmpty)
                IO.blocking(nebflow.social.SocialChannels.setDefaultSessionId(PathUtil.dataRoot, channel, sid))
                  .flatMap {
                    case Right(_) => Ok(Json.obj("ok" -> true.asJson, "sessionId" -> sid.asJson))
                    case Left(err) => socialErrorResponse(err)
                  }
            }
        }

      case req @ GET -> Root / "social" / "channels" / channel / "default-session" =>
        withAuth(req) {
          if !DefaultSessionChannels.contains(channel) then
            BadRequest(Json.obj("error" -> "unknown_channel".asJson, "channel" -> channel.asJson))
          else
            IO.blocking(nebflow.social.SocialChannels.defaultSessionId(PathUtil.dataRoot, channel))
              .flatMap(sid => Ok(Json.obj("sessionId" -> sid.asJson)))
        }

      // feiscanbind (2026-09-27): the scan-bind main path, on the same social
      // face and behind the same auth gate. `begin` starts a BACKGROUND fiber
      // (the SDK register call blocks — it must never sit inside the HTTP
      // response) and answers with a scanId at once; `status` is a read-only
      // registry projection (state / qrUrl / userCode / remainSec / appId /
      // error). 🔴 Neither response ever carries a secret — `done` surfaces only
      // the appId (cli_ prefix); the credential pair itself goes from the SDK
      // result through the EXISTING SocialChannels.save write path on the
      // background fiber, never through these responses or the logs.
      case req @ POST -> Root / "social" / "channels" / "feishu" / "scan-bind" / "begin" =>
        withAuth(req) {
          feishuScanBind.begin().flatMap(json => Ok(json))
        }

      case req @ GET -> Root / "social" / "channels" / "feishu" / "scan-bind" / "status" =>
        withAuth(req) {
          val scanId = req.params.getOrElse("scanId", "").trim
          if scanId.isEmpty then
            BadRequest(Json.obj("error" -> "invalid_field".asJson, "reason" -> "scanId is required".asJson))
          else
            feishuScanBind.status(scanId).flatMap {
              case Some(json) => Ok(json)
              case None => NotFound(Json.obj("error" -> "unknown_scan".asJson))
            }
        }

      // Same contract as the feishu pair: begin answers a scanId at once; the
      // status projection is read-only and never carries a credential (done
      // surfaces only the bot id; the token itself went through the EXISTING
      // SocialChannels.save write path on the background fiber).
      case req @ POST -> Root / "social" / "channels" / "weixin-ilink" / "scan-bind" / "begin" =>
        withAuth(req) {
          weixinScanBind.begin().flatMap(json => Ok(json))
        }

      case req @ GET -> Root / "social" / "channels" / "weixin-ilink" / "scan-bind" / "status" =>
        withAuth(req) {
          val scanId = req.params.getOrElse("scanId", "").trim
          if scanId.isEmpty then
            BadRequest(Json.obj("error" -> "invalid_field".asJson, "reason" -> "scanId is required".asJson))
          else
            weixinScanBind.status(scanId).flatMap {
              case Some(json) => Ok(json)
              case None => NotFound(Json.obj("error" -> "unknown_scan".asJson))
            }
        }

      // feishubridge: the session ↔ chat binding primitive. Upstream design
      // (socchannel-plan, the "which session receives a message" section):
      // bindings persist through SessionStore.updateSessionBridge and a UI
      // settings face manages them later — until that face exists this route is
      // the persistence primitive on the same social face. Body
      // {"sessionId": "...", "chatId": "oc_..."} binds; omitting chatId unbinds.
      case req @ POST -> Root / "social" / "channels" / "feishu" / "bind" =>
        withAuth(req) {
          req.as[Json].attempt.flatMap {
            case Left(_) =>
              BadRequest(
                Json.obj(
                  "error" -> "invalid_field".asJson,
                  "reason" -> "request body must be a JSON object".asJson
                )
              )
            case Right(body) =>
              val sessionId = body.hcursor.downField("sessionId").as[String].getOrElse("").trim
              val chatId = body.hcursor.downField("chatId").as[String].getOrElse("").trim
              if sessionId.isEmpty then
                BadRequest(
                  Json.obj(
                    "error" -> "invalid_field".asJson,
                    "reason" -> "sessionId is required".asJson
                  )
                )
              else
                val cfg = if chatId.isEmpty then None else Some(Json.obj("chat_id" -> chatId.asJson))
                sessionStore.updateSessionBridge(sessionId, "feishu", cfg) *>
                  // feishu-guard 批（#4023）：绑定写成功后就地重建一次路由表。
                  // 写持久面而不刷新运行面，等于「面板显示已绑定、进程仍按旧表路由」——
                  // 2026-12-04 18:04 起的那次静默正是这个形状（库里有/表里没有，
                  // 而 `BridgeManager.refreshRoutes` 当时全仓无调用点）。
                  sharedResources.bridgeManager.fold(IO.unit)(_.refreshRoutes) *>
                  Ok(
                    Json.obj(
                      "ok" -> true.asJson,
                      "sessionId" -> sessionId.asJson,
                      "chatId" -> chatId.asJson,
                      "bound" -> cfg.isDefined.asJson
                    )
                  )
              end if
          }
        }

      // wechat iLink batch: the ingest leg of the side-car seam. The official
      // ClawBot plugin (running attached to the host) posts ONE inbound message
      // here; the seam applies the sender gate (`allowed_ilink_user_ids`,
      // fail-closed) and injects into the bound/default session through the
      // existing `handleBridgeMessage` path. Nothing iLink-specific crosses this
      // face: no token, no cursor, no call back into the peer — the body is
      // {senderId|from_user_id, text, messageId}. Behind the same auth gate as
      // every other social arm, and the answer is the observable verdict
      // (injected + session / dropped + reason), never a secret.
      case req @ POST -> Root / "social" / "channels" / "weixin-ilink" / "ingress" =>
        // weixin-inbound batch (2026-10-07): the gate gains its track-2 (the
        // shim token, route-local — see withIngressAuth); track 1 (admin) is
        // the same checkAuth verdict withAuth would have used, unchanged.
        // Phase 3b: checkAuth is IO now — the verdict binds before the
        // by-name body, same evaluation order as before.
        checkAuth(req).flatMap(v =>
          withIngressAuth(req, v) {
            req.as[Json].attempt.flatMap {
              case Left(_) =>
                BadRequest(
                  Json.obj(
                    "error" -> "invalid_field".asJson,
                    "reason" -> "request body must be a JSON object".asJson
                  )
                )
              case Right(body) =>
                nebflow.social.WeixinIlinkBridgePlugin.parseInbound(body) match
                  case Left(reason) =>
                    BadRequest(Json.obj("error" -> "invalid_field".asJson, "reason" -> reason.asJson))
                  case Right(in) =>
                    val seam: IO[Option[nebflow.social.WeixinIlinkBridgePlugin]] =
                      sharedResources.bridgeManager match
                        case Some(m) =>
                          m.plugin(nebflow.social.WeixinIlinkBridgePlugin.Name)
                            .map(_.collect { case p: nebflow.social.WeixinIlinkBridgePlugin => p })
                        case None => IO.pure(None)
                    seam.flatMap {
                      case Some(p) => p.deliver(in).flatMap(v => Ok(v.json))
                      case None =>
                        Ok(
                          nebflow.social.WeixinIlinkBridgePlugin.Verdict
                            .Dropped(nebflow.social.WeixinIlinkBridgePlugin.ReasonNotStarted)
                            .json
                        )
                    }
            }
          }
        )

      case req @ POST -> Root / "social" / "channels" / channelId =>
        withAuth(req) {
          req.as[Json].attempt.flatMap {
            case Left(_) =>
              BadRequest(
                Json.obj(
                  "error" -> "invalid_field".asJson,
                  "reason" -> "request body must be a JSON object".asJson
                )
              )
            case Right(body) =>
              IO.blocking(nebflow.social.SocialChannels.save(PathUtil.dataRoot, channelId, body)).flatMap {
                case Right(json) =>
                  // feishubridge: the config→verify→activate closed loop fires on
                  // the save path — feishu only, every other channel's save is
                  // untouched. Background fiber: the adapter's WebSocket
                  // handshake must never sit inside the HTTP response; the
                  // panel's next probe re-read picks up the flipped flag.
                  // wechat iLink batch: the same closed loop for the
                  // weixin-ilink side-car seam — a save that enables the card
                  // (or fills `allowed_ilink_user_ids`, which re-arms the gate)
                  // takes effect at once, with no restart. Same background-fiber
                  // shape and same rejection of the "assembled two ways" state.
                  val resync =
                    if channelId == "feishu" then
                      sharedResources.bridgeManager match
                        case Some(m) => nebflow.social.FeishuBridgePlugin.sync(m, PathUtil.dataRoot)
                        case None => IO.unit
                    else if channelId == nebflow.social.WeixinIlinkBridgePlugin.Name then
                      sharedResources.bridgeManager match
                        case Some(m) => nebflow.social.WeixinIlinkBridgePlugin.sync(m, PathUtil.dataRoot)
                        case None => IO.unit
                    else IO.unit
                  resync.start.void *> Ok(json)
                case Left(err) => socialErrorResponse(err)
              }
          }
        }

      case req @ GET -> Root / "social" / "probe" =>
        withAuth(req) {
          val channelId = req.params.getOrElse("channel", "")
          val registered: IO[Set[String]] = sharedResources.bridgeManager match
            case Some(m) => m.registeredNames
            case None => IO.pure(Set.empty)
          registered.flatMap { set =>
            IO.blocking(nebflow.social.SocialChannels.probeJson(PathUtil.dataRoot, channelId, set)).flatMap {
              case Right(json) => Ok(json)
              case Left(err) => socialErrorResponse(err)
            }
          }
        }

      case req @ GET -> Root / "instance" / "role" =>
        withAuth(req) {
          IO.blocking(nebflow.social.InstanceRoleStore.statusJson(PathUtil.dataRoot)).flatMap(Ok(_))
        }

      case req @ PUT -> Root / "instance" / "role" =>
        withAuth(req) {
          // (#3408 role-by-owner ruling) Generic withAuth is NOT the owner
          // gate: any Bearer (file token / PAT) passes withAuth but carries an
          // Unknown ownership principal. Changing this machine's instance role
          // (including promotion that re-opens social channels) is an
          // owner-scoped write, so it requires the owner capability — the same
          // primitive as the owner-scoped attachment face: OwnerAccess
          // authenticate + principal = Account (portal relay-mint session or
          // local break-glass session).
          OwnerAccess.authenticate(ctx, req).flatMap {
            case Some(access) if access.principal != GatewayOwnership.Unknown =>
              val updatedBy = access.principal match
                case GatewayOwnership.Account(sub) => s"account:$sub"
                case _ => "owner-api" // unreachable above — kept defensive
              req.as[Json].attempt.flatMap {
                case Left(_) =>
                  BadRequest(
                    Json.obj(
                      "error" -> "invalid_field".asJson,
                      "reason" -> "request body must be a JSON object".asJson
                    )
                  )
                case Right(body) =>
                  val rawRole = body.hcursor.downField("role").as[String].getOrElse("").trim
                  nebflow.social.InstanceRoleStore.InstanceRole.fromWire(rawRole) match
                    case None =>
                      BadRequest(
                        Json.obj(
                          "error" -> "invalid_role".asJson,
                          "reason" -> s"role must be one of: standalone, primary, follower, migrating (got '$rawRole')".asJson
                        )
                      )
                    case Some(role) =>
                      IO.blocking(
                        nebflow.social.InstanceRoleStore.setRole(PathUtil.dataRoot, role, updatedBy = updatedBy)
                      ).flatMap {
                        case Left(err) =>
                          Conflict(Json.obj("error" -> "role_bind_failed".asJson, "reason" -> err.asJson))
                        case Right(_) =>
                          val syncIo = sharedResources.bridgeManager match
                            case Some(m) => nebflow.social.SocialBridgeRoleSync.syncAll(m, PathUtil.dataRoot)
                            case None => IO.pure(nebflow.social.SocialBridgeRoleSync.Outcome(drainsSettled = true))
                          if role.allowsSocialChannels then
                            // worker-executor-only 批：升格=重开引擎角色门（自主能力
                            // 恢复），审计走 install/refresh 事件。
                            IO(
                              nebflow.core.ExecutorRoleGate.openAs(role.wireName, PathUtil.dataRoot)
                            ) *> syncIo.start.void *> IO
                              .blocking(nebflow.social.InstanceRoleStore.statusJson(PathUtil.dataRoot))
                              .flatMap(Ok(_))
                          else
                            // (demotion-boundary batch, #3416 §2.5(b) 窄修) The role is persisted, but
                            // the CHANNEL face is only demoted once the bounded in-flight drain has
                            // settled: a timed-out drain means gate-past receive/send legs were still
                            // executing when stop returned — that shutdown must NOT be reported as
                            // success. The settled path keeps the pre-existing 200 + status shape
                            // byte-for-byte.
                            //
                            // (worker-executor-only 批，作者令 2026-11-29 20:38) 本地自主面
                            // 同契约：先关引擎角色门（新 LLM 调用立即被拒、重试不再出网），
                            // 再对 LLM 漏斗在飞计数做有界排水（2s，与 social 排水同界）。
                            // 未排净 = 明确 503 autonomous_drain_incomplete（绝不谎报降级
                            // 成功）；social 排水未净仍按既有 demotion_incomplete 形状逐字
                            // 保留（FollowerDemotionBoundarySpec 契约零破坏）。
                            WorkerAutonomyDrain
                              .closeAndDrain(
                                closeState = nebflow.core.ExecutorRoleGate.Closed(
                                  role.wireName,
                                  s"instance role '${role.wireName}' closes autonomous capability on this executor",
                                  System.currentTimeMillis()
                                ),
                                dataRoot = PathUtil.dataRoot
                              )
                              .flatMap { autonomySettled =>
                                syncIo.flatMap { outcome =>
                                  IO.blocking(nebflow.social.InstanceRoleStore.statusJson(PathUtil.dataRoot)).flatMap {
                                    st =>
                                      if !outcome.drainsSettled then
                                        ServiceUnavailable(
                                          Json.obj(
                                            "error" -> "demotion_incomplete".asJson,
                                            "reason" -> s"role '${role.wireName}' persisted, but the social bridge shutdown did not settle within the bounded drain window — in-flight receive/send leg(s) were still executing when stop returned; the channel face is not fully demoted yet (sends already handed upstream are not retracted; read the status again before migrating)".asJson,
                                            "status" -> st
                                          )
                                        )
                                      else if !autonomySettled then
                                        ServiceUnavailable(
                                          Json.obj(
                                            "error" -> "autonomous_drain_incomplete".asJson,
                                            "reason" -> s"role '${role.wireName}' persisted and the engine role gate is CLOSED (no new LLM/orchestration starts), but local in-flight LLM leg(s) were still running when the bounded drain window ended — the autonomous shutdown is not confirmed yet; read again or stop the residual session before treating this instance as demoted".asJson,
                                            "status" -> st
                                          )
                                        )
                                      else Ok(st)
                                  }
                                }
                              }
                      }
              }
            case _ =>
              Forbidden(
                Json.obj(
                  "error" -> "owner_required".asJson,
                  "reason" -> "instance role writes require an authenticated owner account session (portal login or local break-glass); bearer tokens carry no owner principal".asJson
                )
              )
          }
        }

      // (r3 merge 2026-09-21) GET /flows/list stays RETIRED per the main-side
      // device-face hardening takedown above — the branch-side copy carried into
      // this conflict from the pre-takedown base was dropped, not resurrected.

      // (2026-09-20 device-face hardening batch) 11-route takedown: GET /teams/:name
      // (team detail) was RETIRED here — 仓内零调用点 in the classify pass. The
      // /team/rules/:name pair below is the live face (FE caller).

      // 团队功能删除批（team-feature-deletion-20261104）阶段 3：GET/POST
      // /api/team/rules/:name 两条路由在此 RETIRED。
      //  · 阶段 2 曾判「端点保留」，理由是 rules.md 是盘上真配置文件、仍有非树读面
      //    （ContextRefresher 的团队目录注入 / Mail 的跨团队开关）与「活的前端写
      //    调用方 flowViewers.js:174」。阶段 3 现场复核推翻了后两条：跨团队 Mail
      //    开关随团队寻址面整体退役（`allow-cross-team-mail` 判据已删），团队目录
      //    注入随团队会话面删除（ContextRefresher 的团队归属恒 None），而
      //    flowViewers.js 的 `openRules` 在 `web/` 内**零调用点**（孤儿函数，随同批
      //    删除）⇒ 两条路由已零消费者，整体退役。
      //  · `EntityLoader.loadTeamRules` 本体保留（实体层通用读面，作者未裁定去留；
      //    本阶段只摘消费者）。

      // (2026-09-20 device-face hardening batch) 11-route takedown: GET /entity-agents
      // was RETIRED here — 仓内零调用点 in the classify pass. Live agent faces are
      // /agents/:name and /agents/:name/model.
      //
      // (chain-face take-down, W5 wave) The retired preset face is gone in full:
      // `PUT /agents/:name/preset` (the write face this note used to advertise)
      // together with the whole /presets CRUD family that used to be mounted
      // right here — GET /presets, POST /presets, PUT /presets/default,
      // PUT /presets/:name, DELETE /presets/:name and POST /presets/migrate-legacy.
      // Lineage and the zero-功能-loss argument are in the W5 batch report
      // (.nebflow/reports/20260928_pr48w5-impl-r2.md §退役面): the family and its
      // `PanelSchemeRoutesSpec` were retired by `0d714ef66` — a commit that is an
      // ancestor of MAINPRE — and came back only through the W1 reapply
      // (`ee1c8058c`) plus PR-side content pre-dating that retirement. The
      // per-role model chain (GET/PUT /agents/:name/model) is the live face.

      // ===== Provider model discovery =====

      // POST /provider/models — fetch a provider's model list (GET the endpoint
      // its protocol face declares, see `ModelListFaces`) so the settings dialog
      // can auto-populate model ids instead of hand-typing them. Body: {baseUrl,
      // apiKey?, protocol?, name?}. When apiKey is absent or the masked "***"
      // (edit dialog), the stored key of the matched provider is used. The face
      // comes from the body protocol when one is sent, else from the stored
      // provider matched by name or by baseUrl (the dialog posts {baseUrl,
      // apiKey} only), else anthropic — the dialog's own default.
      // Best-effort: any failure returns 502 + message; the frontend falls back to
      // manual entry (失败降级).
      case req @ POST -> Root / "provider" / "models" =>
        withAuth(req) {
          // worker-executor-only 批：模型列表发现=对 LLM 供应商的出站调用；门关闭
          // 时明确拒绝（从机设置面板不向供应商发任何请求）。
          if !nebflow.core.ExecutorRoleGate.allowed then
            Forbidden(
              Json.obj(
                "error" -> "executor_role_denied".asJson,
                "reason" -> s"this instance runs as a pure executor (${nebflow.core.ExecutorRoleGate.current.statusWire}); provider model discovery is an outbound provider call and is refused".asJson
              )
            )
          else
            req.as[Json].flatMap { body =>
              val baseUrl = body.hcursor.downField("baseUrl").as[String].getOrElse("").trim
              val protocol = body.hcursor.downField("protocol").as[String].getOrElse("").trim
              val name = body.hcursor.downField("name").as[String].toOption.filter(_.nonEmpty)
              if baseUrl.isEmpty then BadRequest(Json.obj("error" -> "Missing required field: baseUrl".asJson))
              else
                checkHttpBaseUrl(baseUrl) match
                  case Left(err) => BadRequest(Json.obj("error" -> err.asJson))
                  case Right(base) =>
                    configRef.get
                      .flatMap { cfg =>
                        val stored = name
                          .flatMap(n => cfg.llm.providers.get(n))
                          .orElse(cfg.llm.providers.values.find(_.baseUrl.replaceAll("/+$", "") == base))
                        val face =
                          if protocol == "openai" then LlmProtocol.OpenAI
                          else if protocol == "anthropic" then LlmProtocol.Anthropic
                          else stored.map(_.protocol).getOrElse(LlmProtocol.Anthropic)
                        val rawKey = body.hcursor.downField("apiKey").as[String].toOption.map(_.trim).getOrElse("")
                        val apiKey =
                          // Masked key from the edit dialog — fall back to the stored one.
                          if rawKey.nonEmpty && rawKey != "***" then rawKey
                          else
                            stored
                              .map(p =>
                                nebflow.core.secrets.ConfigCredentialStore
                                  .resolveManaged(nebflow.shared.PathUtil.dataRoot, p.apiKey, "provider-model-list")
                              )
                              .getOrElse("")
                        ModelListFaces.models(face, base) match
                          case Nil => BadGateway(Json.obj("error" -> ModelListFaces.noEndpointMessage(face).asJson))
                          case urls =>
                            ProviderProbe.fetchProviderModels(urls, apiKey, face.name).flatMap {
                              case Right(models) => Ok(Json.obj("models" -> models.asJson))
                              case Left(err) => BadGateway(Json.obj("error" -> err.asJson))
                            }
                      }
                      .handleErrorWith {
                        case e: IllegalStateException if e.getMessage == "Credential reference is missing" =>
                          BadRequest(Json.obj("error" -> "Credential reference is missing".asJson))
                        case e: IllegalStateException if e.getMessage == "Credential reference is unreadable" =>
                          BadRequest(Json.obj("error" -> "Credential reference is unreadable".asJson))
                        case e => IO.raiseError(e)
                      }
              end if
            }
        }

      // POST /provider/test — per-model connectivity test (settings-panel batch
      // 2026-10-28, author order B: 「在 provider 每一个模型旁边，加一个小按钮，
      // 用于连接性测试」; fourfix 批 ②件 2026-10-29 作者令「连接性测试按钮应放到
      // LLM provider 配置页面里」——测试钮迁入 provider 编辑弹窗后，被测对象是
      // **表单当前值**（可能未保存、provider 甚至尚未入库），故 body 增可选覆写
      // 键 baseUrl/apiKey/protocol：给出 baseUrl 即走覆写腿（stored provider 不
      // 必存在、stored model 校验跳过）；不给 = 存储配置腿（旧请求形状逐字兼容）。
      // Body: {name, model, baseUrl?, apiKey?, protocol?}. The engine issues ONE
      // minimal real call (1 max_tokens, "ping") with a BOUNDED 20s wait
      // (operator-facing diagnosis — explicitly bounded, unlike the
      // zero-timeout business-call discipline). Verdict shape:
      //   {ok:true, latencyMs, reply?} | {ok:false, error}
      // The error text is sanitized server-side (any occurrence of key material
      // — override AND stored — replaced with "***"; the header material never
      // enters it).
      // In-flight per provider is one-flight (double-click ⇒ 409). Overrides are
      // probe-local: this route persists nothing — persistence stays with the
      // config write faces alone.
      case req @ POST -> Root / "provider" / "test" =>
        withAuth(req) {
          req.as[Json].flatMap { body =>
            val name = body.hcursor.downField("name").as[String].toOption.map(_.trim).getOrElse("")
            val model = body.hcursor.downField("model").as[String].toOption.map(_.trim).getOrElse("")
            val baseUrlOv = body.hcursor.downField("baseUrl").as[String].toOption.map(_.trim).filter(_.nonEmpty)
            val apiKeyOv = body.hcursor.downField("apiKey").as[String].toOption.map(_.trim).filter(_.nonEmpty)
            val protocolOv = body.hcursor.downField("protocol").as[String].toOption.map(_.trim).filter(_.nonEmpty)
            val protocolDecoded: Either[String, Option[LlmProtocol]] = protocolOv match
              case None => Right(None)
              case Some(raw) =>
                parser.decode[LlmProtocol](s"\"$raw\"").left.map(_ => s"unknown protocol '$raw'").map(Some(_))
            if name.isEmpty || model.isEmpty then
              BadRequest(Json.obj("error" -> "Missing required fields: name, model".asJson))
            else if protocolDecoded.isLeft then
              BadRequest(Json.obj("error" -> protocolDecoded.swap.toOption.get.asJson))
            else
              configRef.get
                .flatMap { cfg =>
                  val stored = cfg.llm.providers.get(name).map { p =>
                    p.copy(apiKey =
                      nebflow.core.secrets.ConfigCredentialStore
                        .resolveManaged(nebflow.shared.PathUtil.dataRoot, p.apiKey, "provider-probe")
                    )
                  }
                  (baseUrlOv, stored) match
                    case (None, None) =>
                      NotFound(Json.obj("error" -> s"unknown provider '$name'".asJson))
                    case (None, Some(p)) =>
                      if !p.models.exists(_.id == model) then
                        NotFound(Json.obj("error" -> s"provider '$name' has no model '$model'".asJson))
                      else runProviderTest(p.protocol, p.baseUrl, p.apiKey, model, List(p.apiKey))
                    case (Some(base), _) =>
                      // 覆写腿（provider 配置页测试未保存表单值）：协议缺省 openai
                      // （编辑弹窗协议下拉的通用兜底同源）；stored key 并入脱敏池。
                      val proto = protocolDecoded.toOption.flatten.getOrElse(LlmProtocol.OpenAI)
                      val key = apiKeyOv.getOrElse(stored.map(_.apiKey).getOrElse(""))
                      runProviderTest(proto, base, key, model, List(key) ++ stored.map(_.apiKey).toList)
                }
                .handleErrorWith {
                  case e: IllegalStateException if e.getMessage == "Credential reference is missing" =>
                    BadRequest(Json.obj("error" -> "Credential reference is missing".asJson))
                  case e: IllegalStateException if e.getMessage == "Credential reference is unreadable" =>
                    BadRequest(Json.obj("error" -> "Credential reference is unreadable".asJson))
                  case e => IO.raiseError(e)
                }
            end if
          }
        }

      // ── 生图 provider 连接性测试（同批同令③件）——两级：轻探活（GET
      // {base}/models + 适配器鉴权头；401/403 = 死 key 状态码原样可见）与
      // 「实跑一次最小生成」（mode=generate：256x256/最低质量真 POST，产物落
      // os.TempDir，绝不进 <dataRoot>/imagegen 正式归档）。token 解析：表单
      // 覆写 > 存储 keyRef > 派生名（ImageGenProbe.resolveToken 单点）；缺
      // credential 属判决内容（ok:false）而非路由错误。零持久化——临时目录
      // 产物除外。
      case req @ POST -> Root / "imagegen" / "test" =>
        withAuth(req) {
          // worker-executor-only 批：生图探针同为模型族出站调用；门关闭时拒绝。
          if !nebflow.core.ExecutorRoleGate.allowed then
            Forbidden(
              Json.obj(
                "error" -> "executor_role_denied".asJson,
                "reason" -> s"this instance runs as a pure executor (${nebflow.core.ExecutorRoleGate.current.statusWire}); imagegen connectivity tests make real provider calls and are refused".asJson
              )
            )
          else if !ImageGenSeal.CompiledIn then NotFound(Json.obj("error" -> "imagegen face is not compiled in".asJson))
          else
            req.as[Json].flatMap { body =>
              val name = body.hcursor.downField("provider").as[String].toOption.map(_.trim).getOrElse("")
              val tpe = body.hcursor.downField("type").as[String].toOption.map(_.trim).getOrElse("")
              val model = body.hcursor.downField("model").as[String].toOption.map(_.trim).getOrElse("")
              val baseUrlOv = body.hcursor.downField("baseUrl").as[String].toOption.map(_.trim).filter(_.nonEmpty)
              val apiKeyOv = body.hcursor.downField("apiKey").as[String].toOption.map(_.trim).filter(_.nonEmpty)
              val generate = body.hcursor.downField("mode").as[String].toOption.map(_.trim).contains("generate")
              ImageGenAdapters.byType(tpe) match
                case None => BadRequest(Json.obj("error" -> s"unknown imagegen adapter type '$tpe'".asJson))
                case Some(adapter) =>
                  if name.isEmpty || model.isEmpty then
                    BadRequest(Json.obj("error" -> "Missing required fields: provider, model".asJson))
                  else
                    configRef.get.flatMap { cfg =>
                      val stored = cfg.imagegen.flatMap(_.providers).getOrElse(Map.empty).get(name)
                      val baseUrl = baseUrlOv.orElse(stored.flatMap(_.baseUrl)).getOrElse(adapter.defaultBaseUrl)
                      ImageGenProbe.resolveToken(apiKeyOv, stored.flatMap(_.keyRef), name) match
                        case Left(missing) =>
                          // key 在位性是探活判决的一部分（❌ + 待录入文案），不是路由错误。
                          Ok(Json.obj("ok" -> false.asJson, "error" -> missing.asJson))
                        case Right(token) =>
                          if !imagegenTestGate.tryAcquire() then
                            Conflict(Json.obj("error" -> "a test for this provider is already in flight".asJson))
                          else
                            val verdict = IO.blocking(
                              if generate then ImageGenProbe.generateCall(adapter, baseUrl, model, token)
                              else ImageGenProbe.lightCall(adapter, baseUrl, token)
                            )
                            verdict
                              .flatMap {
                                case ImageGenProbe.Verdict.Ok(latency, absent) =>
                                  val base = Json.obj(
                                    "ok" -> true.asJson,
                                    "mode" -> "probe".asJson,
                                    "latencyMs" -> latency.asJson
                                  )
                                  Ok(absent.fold(base)(c => base.deepMerge(Json.obj("modelsFaceAbsent" -> c.asJson))))
                                case ImageGenProbe.Verdict.Generated(latency, bytes, ext, path, dataUrl) =>
                                  val base = Json.obj(
                                    "ok" -> true.asJson,
                                    "mode" -> "generate".asJson,
                                    "latencyMs" -> latency.asJson,
                                    "bytes" -> bytes.asJson,
                                    "format" -> ext.asJson,
                                    "tempPath" -> path.asJson
                                  )
                                  Ok(dataUrl.fold(base)(u => base.deepMerge(Json.obj("thumbnail" -> u.asJson))))
                                case ImageGenProbe.Verdict.Failed(detail) =>
                                  Ok(Json.obj("ok" -> false.asJson, "error" -> detail.asJson))
                              }
                              .guarantee(IO.blocking(imagegenTestGate.release()))
                      end match
                    }
              end match
            }
        }

      // ===== Daemon Management =====

      // GET /daemons — list all daemons with runtime state
      case req @ GET -> Root / "daemons" =>
        withAuth(req) {
          sharedResources.daemonService match
            case None => Ok(Json.obj("daemons" -> List.empty[String].asJson))
            case Some(svc) =>
              val store = new DaemonStore()
              store.load().flatMap { allConfigs =>
                // perception-daemon 已收敛为引擎内置感知通道，不出现在可见心跳进程面板
                val configs = allConfigs.filterNot(_.id == PerceptionDaemonDock.EntryId)
                // Reconcile first: a daemons.json hot-edit (config removed /
                // changed under a running entry) must stop the stale process NOW,
                // not leave a ghost holding the port until the panel's stop can
                // no longer reach it (id changed/removed → 404).
                svc.reconcile(configs) *> svc.getStates(configs).flatMap { states =>
                  val cfgById = configs.map(c => c.id -> c).toMap
                  configRef.get.flatMap { svcCfg =>
                    // daemonpanel Phase A: publish the panel flag ONLY when the
                    // declaration is USABLE (validated, and for `htmlFile` panels
                    // actually carryable). A daemon without a usable panel keeps
                    // its response key set byte-for-byte identical to the baseline
                    // — that is the F1 / C7 zero-regression pin (an invalid
                    // declaration is rejected whole, so its entry is hidden rather
                    // than partially rendered).
                    val flags: IO[List[Boolean]] =
                      states.toList.traverse(st => panelUsable(cfgById.get(st.id), svcCfg).map(_.isDefined))
                    flags.flatMap { flagsByIndex =>
                      val statesJson: Json = states
                        .zip(flagsByIndex)
                        .map { case (st, hasPanel) =>
                          val cfg = cfgById.get(st.id)
                          val base: Json = Json.obj(
                            "autoStart" -> cfg.exists(_.autoStart).asJson,
                            "restartOnExit" -> cfg.exists(_.restartOnExit).asJson
                          )
                          val merged: Json =
                            if hasPanel then base.deepMerge(Json.obj("hasConfigPanel" -> true.asJson)) else base
                          st.asJson.deepMerge(merged)
                        }
                        .asJson
                      Ok(Json.obj("daemons" -> statesJson))
                    }
                  }
                }
              }
        }

      // PUT /daemons/:id — update daemon config (autoStart / restartOnExit)
      case req @ PUT -> Root / "daemons" / daemonId =>
        withAuth(req) {
          sharedResources.daemonService match
            case None => NotFound(Json.obj("error" -> "Daemon service not available".asJson))
            case Some(_) =>
              req.as[Json].flatMap { body =>
                val autoStartOpt = body.hcursor.downField("autoStart").as[Option[Boolean]].toOption.flatten
                val restartOnExitOpt = body.hcursor.downField("restartOnExit").as[Option[Boolean]].toOption.flatten
                if autoStartOpt.isEmpty && restartOnExitOpt.isEmpty then
                  BadRequest(
                    Json.obj("error" -> "No updatable fields provided (expected autoStart or restartOnExit)".asJson)
                  )
                else
                  val store = new DaemonStore()
                  store
                    .update(
                      daemonId,
                      cfg =>
                        cfg.copy(
                          autoStart = autoStartOpt.getOrElse(cfg.autoStart),
                          restartOnExit = restartOnExitOpt.getOrElse(cfg.restartOnExit)
                        )
                    )
                    .flatMap {
                      case None => NotFound(Json.obj("error" -> s"Daemon '$daemonId' not found".asJson))
                      case Some(updated) => Ok(updated.asJson)
                    }
                end if
              }
        }

      // POST /daemons — create a new daemon
      case req @ POST -> Root / "daemons" =>
        withAuth(req) {
          sharedResources.daemonService match
            case None => NotFound(Json.obj("error" -> "Daemon service not available".asJson))
            case Some(svc) =>
              req.as[Json].flatMap { body =>
                val id = body.hcursor.downField("id").as[String].getOrElse("")
                val name = body.hcursor.downField("name").as[String].getOrElse("")
                val command = body.hcursor.downField("command").as[List[String]].getOrElse(List.empty)
                val cwd = body.hcursor.downField("cwd").as[Option[String]].toOption.flatten
                val env = body.hcursor.downField("env").as[Map[String, String]].getOrElse(Map.empty)
                val autoStart = body.hcursor.downField("autoStart").as[Boolean].getOrElse(false)
                val restartOnExit = body.hcursor.downField("restartOnExit").as[Boolean].getOrElse(false)
                val port = body.hcursor.downField("port").as[Option[Int]].toOption.flatten

                if id.isEmpty || name.isEmpty || command.isEmpty then
                  BadRequest(Json.obj("error" -> "Missing required fields: id, name, command".asJson))
                else
                  val config = DaemonConfig(
                    id = id,
                    name = name,
                    command = command,
                    cwd = cwd,
                    env = env,
                    autoStart = autoStart,
                    restartOnExit = restartOnExit,
                    port = port
                  )
                  val store = new DaemonStore()
                  store.add(config).flatMap { updated =>
                    // Reconcile: adding with an existing id replaces the config —
                    // a running process of the OLD config must be stopped so the
                    // port is free for the new one.
                    svc.reconcile(updated) *> {
                      // Auto-start if requested
                      val startIO = if autoStart then svc.start(config).void.handleErrorWith(_ => IO.unit) else IO.unit
                      startIO *> svc.getState(id).flatMap {
                        case Some(state) => Ok(state.asJson)
                        case None => Ok(config.asJson)
                      }
                    }
                  }
                end if
              }
        }

      // DELETE /daemons/:id — remove a daemon (stops if running)
      case req @ DELETE -> Root / "daemons" / daemonId =>
        withAuth(req) {
          sharedResources.daemonService match
            case None => NotFound(Json.obj("error" -> "Daemon service not available".asJson))
            case Some(svc) =>
              // Decouple stop from remove: a failure OR hang while stopping the
              // process must NOT block removal of the config entry. doStop can
              // raise (fiber-cancel / kill edge case) or hang (readFiber blocked
              // on a stdout pipe held open by an orphaned grandchild process), so
              // we bound it with a timeout and recover any error. The user asked
              // to delete the daemon, so daemons.json is updated regardless —
              // otherwise the entry reappears on the next GET /daemons.
              val store = new DaemonStore()
              // svc.remove (not stop): also drops the entry so the takeover
              // fiber exits — stop alone would leave it probing and resurrect
              // the deleted daemon once the port freed.
              svc.remove(daemonId).timeout(15.seconds).handleErrorWith { e =>
                logger.warn(
                  s"Stop failed/timed out for daemon '$daemonId' during delete; removing config anyway: ${e.getMessage}"
                )
              } *> store.remove(daemonId) *> Ok(Json.obj("deleted" -> true.asJson))
        }

      // POST /daemons/:id/start — start a daemon
      case req @ POST -> Root / "daemons" / daemonId / "start" =>
        withAuth(req) {
          sharedResources.daemonService match
            case None => NotFound(Json.obj("error" -> "Daemon service not available".asJson))
            case Some(svc) =>
              val store = new DaemonStore()
              svc.startById(store, daemonId).flatMap {
                case Some(state) => Ok(state.asJson)
                case None => NotFound(Json.obj("error" -> s"Daemon '$daemonId' not found".asJson))
              }
        }

      // POST /daemons/:id/stop — stop a daemon
      case req @ POST -> Root / "daemons" / daemonId / "stop" =>
        withAuth(req) {
          sharedResources.daemonService match
            case None => NotFound(Json.obj("error" -> "Daemon service not available".asJson))
            case Some(svc) =>
              svc.stop(daemonId).flatMap {
                case Some(state) => Ok(state.asJson)
                case None => NotFound(Json.obj("error" -> s"Daemon '$daemonId' not found".asJson))
              }
        }

      // POST /daemons/:id/restart — restart a daemon
      case req @ POST -> Root / "daemons" / daemonId / "restart" =>
        withAuth(req) {
          sharedResources.daemonService match
            case None => NotFound(Json.obj("error" -> "Daemon service not available".asJson))
            case Some(svc) =>
              val store = new DaemonStore()
              svc.restart(store, daemonId).flatMap {
                case Some(state) => Ok(state.asJson)
                case None => NotFound(Json.obj("error" -> s"Daemon '$daemonId' not found".asJson))
              }
        }

      // ===== Daemon config panel (daemonpanel Phase A) =====
      //
      // Three endpoints, all `withAuth` (same discipline as the seven above).
      // The declaration is inline in daemons.json; values live outside it. A
      // declaration that fails validation hides the daemon's entry entirely
      // (fail-closed, never a partial render), and a daemon without a valid
      // declaration answers 409 `no config panel` — not 400 (F-8).
      //
      // E4 white-list note: a panel may reach ONLY {its own daemon origin} ∪
      // {these config-panel endpoints, relayed by the host}. The read-only probe
      // GET .../config-panel/credentials is the explicitly named second
      // read-only endpoint (F-9); `/api/config` and `/api/daemons` are NOT in
      // the panel white-list.

      // GET /daemons/:id/config-panel — declaration + current values (secrets masked)
      case req @ GET -> Root / "daemons" / daemonId / "config-panel" =>
        withAuth(req) {
          if daemonId == "credentials" then NotFound(Json.obj("error" -> "Daemon 'credentials' not found".asJson))
          else
            daemonPanelContext(daemonId).flatMap {
              case Left(resp) => IO.pure(resp)
              case Right((decl, _)) =>
                val store = new DaemonPanelStore()
                // F-7: a `kind:"web"` + `htmlFile` panel is carried HOST-SIDE into
                // `srcdoc` with the local <meta CSP> injected, because no URL can
                // serve an `.html` panel and a standalone document cannot be given
                // a meta by its embedder. A `url` panel stays a plain `src` (the
                // host cannot reach into a remote document at all).
                val carried: IO[Either[String, String]] =
                  decl.htmlFile.fold(IO.pure(Right("")): IO[Either[String, String]])(
                    readPanelHtml(_).map(_.map(DaemonPanelSchema.panelSrcdoc))
                  )
                carried.flatMap { carriedHtml =>
                  store.readMasked(decl, daemonId).flatMap { values =>
                    Ok(
                      Json.obj(
                        "id" -> daemonId.asJson,
                        "version" -> decl.version.asJson,
                        "kind" -> decl.kind.asJson,
                        "title" -> decl.title.asJson,
                        "fields" -> decl.fields
                          .map(f =>
                            Json
                              .obj(
                                "key" -> f.key.asJson,
                                "label" -> f.label.asJson,
                                "type" -> f.ftype.asJson,
                                "required" -> f.required.asJson
                              )
                              .deepMerge(f.min.fold(Json.obj())(m => Json.obj("min" -> m.asJson)))
                              .deepMerge(f.max.fold(Json.obj())(m => Json.obj("max" -> m.asJson)))
                              .deepMerge(
                                if f.options.nonEmpty then Json.obj("options" -> f.options.asJson) else Json.obj()
                              )
                          )
                          .asJson,
                        "values" -> values.asJson,
                        "sandbox" -> decl.sandboxTokens.asJson,
                        // Only ever a same-origin host-minted handle, NEVER a
                        // credential: the panel URL carries zero token=/ticket=.
                        "panelUrl" -> (if decl.isWeb then decl.url.getOrElse("") else "").asJson,
                        // The host-carried document with the injected local CSP.
                        // Empty unless the declaration is `kind:"web"`+`htmlFile`.
                        "srcdoc" -> carriedHtml.getOrElse("").asJson,
                        // Explicitly report whether the policy actually landed, so
                        // "the CSP is present" is an assertion on the wire rather
                        // than an inference from the client's markup.
                        "cspInjected" -> carriedHtml.exists(DaemonPanelSchema.hasPanelCsp).asJson
                      )
                    )
                  }
                }
            }
        }

      // GET /daemons/:id/config-panel/credentials — read-only credential probe
      case req @ GET -> Root / "daemons" / daemonId / "config-panel" / "credentials" =>
        withAuth(req) {
          daemonPanelContext(daemonId).flatMap {
            case Left(resp) => IO.pure(resp)
            case Right((decl, _)) =>
              val store = new DaemonPanelStore()
              store.credentialStates(decl, daemonId).flatMap { states =>
                Ok(
                  Json.obj(
                    "id" -> daemonId.asJson,
                    "credentials" -> states
                      .map(s =>
                        Json
                          .obj("key" -> s.key.asJson, "name" -> s.name.asJson, "state" -> s.state.asJson)
                          .deepMerge(s.mode.fold(Json.obj())(m => Json.obj("mode" -> m.asJson)))
                      )
                      .asJson
                  )
                )
              }
          }
        }

      // PUT /daemons/:id/config-panel — write values
      case req @ PUT -> Root / "daemons" / daemonId / "config-panel" =>
        withAuth(req) {
          daemonPanelContext(daemonId).flatMap {
            case Left(resp) => IO.pure(resp)
            case Right((decl, _)) =>
              req.as[Json].flatMap { body =>
                val raw = body.hcursor.downField("values").focus.getOrElse(body)
                raw.asObject match
                  case None => BadRequest(Json.obj("error" -> "invalid value: expected a 'values' object".asJson))
                  case Some(obj) =>
                    val store = new DaemonPanelStore()
                    val incoming = obj.toMap
                    store.writeValues(decl, daemonId, incoming).flatMap {
                      case Left(err) =>
                        // "unknown field"/"invalid value" are client errors; a
                        // credential-permission refusal is also 400 with a reason
                        // (never a silent success, never a 200 on a failed write).
                        if err.startsWith("unknown field") then
                          BadRequest(Json.obj("error" -> "unknown field".asJson, "detail" -> err.asJson))
                        else BadRequest(Json.obj("error" -> "invalid value".asJson, "detail" -> err.asJson))
                      case Right(_) =>
                        store.readMasked(decl, daemonId).flatMap { values =>
                          Ok(Json.obj("id" -> daemonId.asJson, "saved" -> true.asJson, "values" -> values.asJson))
                        }
                    }
                end match
              }
          }
        }
    }
  end routes

  // 以下助手(F 步 2026-09-24 自 RestApiRoutes 类内逐字迁入,调用面全部在本
  // object 的 routes 内):teams/plugins 校验与写回族 + social 渠道错误
  // 映射 + provider baseUrl SSRF 闸。可见性 private 原样(迁入 object 后仅本
  // 域可见,与原类内 private 等价)。

  // ── Preset helpers ── RETIRED with the preset face (chain-face take-down) ──
  //
  // The /presets CRUD family and the `PUT /agents/:name/preset` sibling are gone
  // (see the take-down note in `routes`), and their five helpers went with them:
  // `allAgentJsonFiles` / `scanAgentPresets` / `scrubPresetRefs` were reached
  // only by GET /presets and DELETE /presets/:name; `computeResolvedFrom` was the
  // flat /model read shape's resolution label with no caller left after the
  // chain-face GET replaced it; `migrateLegacyModels` was the body of
  // POST /presets/migrate-legacy. All five were PR-side-only — MAINPRE carries
  // no `nebflow.core.presets` package and no `/presets` arm at all (see the W5
  // batch report §退役面 for the four-tree readings) — so removing them is the
  // zero-功能-loss terminal disposition of the retired face, never a feature
  // removal. The live face is the per-role model chain
  // (GET/PUT /agents/:name/model), which reads agent.json directly through
  // `SchemePolicy`.

  // ── Flow editor helpers ──────────────────────────────────

  private def isValidFlowName(name: String): Boolean =
    name.nonEmpty && name.matches("^[a-zA-Z0-9][a-zA-Z0-9._-]*$") && !name.contains("..")

  private def isValidAgentName(name: String): Boolean =
    name.nonEmpty && name.matches("^[a-zA-Z0-9][a-zA-Z0-9._-]*$") && !name.contains("..")

  /**
   * 身份写面统一收尾（identity-sync 批 2026-10-23）：Soul.md 记忆腿 + 跨机外推，
   * fire-and-forget（响应不等它；失败只留元数据日志，头像字节不入日志）。
   */
  private def fireIdentityWriteTail(agentName: String): IO[Unit] =
    IO(nebflow.neblink.sync.AgentIdentitySync.afterLocalWrite(agentName).unsafeRunAndForget())

  /**
   * 令 1 派发开关的 REST 实现单点（`/plugins/:name/enable|disable`）。写 `plugins
   * .dispatch.<name>.authorEnabled`（作者意图层，durable）+ 一条 append-only 审计；
   * **不影响内容信任面** ⇒ 在飞节点零影响。
   */
  private def dispatchSwitch(name: String, enable: Boolean): IO[Response[IO]] =
    if !isValidAgentName(name) then BadRequest(Json.obj("error" -> "Invalid plugin name".asJson))
    else
      nebflow.core.plugin.PluginDispatchPolicy.setAuthorEnabled(name, enable, "panel/rest").flatMap {
        case Right(_) =>
          Ok(
            ApiJson.okMessage(
              s"Plugin '$name' dispatch ${if enable then "enabled" else "disabled"} — " +
                "affects FUTURE dispatches only; nodes already dispatched keep their plugin grant " +
                "(content trust is untouched; use /revoke to withdraw content trust)."
            )
          )
        case Left(err) => BadRequest(Json.obj("error" -> err.asJson))
      }

  /**
   * Error-code mapping for the social-channel endpoints (arch §7.3):
   * `400 invalid_field` / `400 unknown_channel` / `403 secret_mode` / `500 io`.
   * A credential-storage failure is a 403 with the field named — it is never
   * folded into a generic 500, and never reported as a success.
   *
   * Returns the response in effect (`IO`), not a bare value: the http4s dsl
   * constructors already produce `F[Response[F]]`, so wrapping them here and
   * de-wrapping at the call site would be a pointless round trip.
   */
  private def socialErrorResponse(err: nebflow.social.SocialChannels.Failure): IO[Response[IO]] =
    import nebflow.social.SocialChannels.Failure
    err match
      case Failure.UnknownChannel(id) =>
        BadRequest(Json.obj("error" -> "unknown_channel".asJson, "channel" -> id.asJson))
      case Failure.InvalidField(field, reason) =>
        BadRequest(Json.obj("error" -> "invalid_field".asJson, "field" -> field.asJson, "reason" -> reason.asJson))
      case Failure.SecretMode(field, reason) =>
        Forbidden(Json.obj("error" -> "secret_mode".asJson, "field" -> field.asJson, "reason" -> reason.asJson))
      case Failure.AppIdConflict(appId, conflictBotId, conflictBotName) =>
        Conflict(
          Json.obj(
            "error" -> "feishu_app_id_conflict".asJson,
            "appId" -> appId.asJson,
            "conflictBotId" -> conflictBotId.asJson,
            "conflictBotName" -> conflictBotName.asJson
          )
        )
      case Failure.Io(reason) =>
        InternalServerError(Json.obj("error" -> "io".asJson, "reason" -> reason.asJson))

  /**
   * weixin-inbound batch (2026-10-07), the ingest route's auth gate —
   * ROUTE-LOCAL to `POST /api/social/channels/weixin-ilink/ingress` on purpose.
   * Track 1 is the existing `checkAuth` (admin token, byte-for-byte unchanged —
   * `adminOk` is its verdict, evaluated by the caller); track 2 is the shim
   * token the engine minted at seam-up ([[nebflow.social.WeixinIngressToken]]).
   * The shim token never enters the global `checkAuth`/`withAuth`, so its
   * whole authority is this one route (least privilege by placement, report
   * §1.1). A total failure answers the SAME 403 body `withAuth` answers, so
   * the two tracks are indistinguishable from outside (no enumeration oracle).
   * by-name `f` keeps the gate-lazy evaluation shape of [[RestApiCtx.withAuth]].
   */
  private def withIngressAuth(req: Request[IO], adminOk: Boolean)(f: => IO[Response[IO]]): IO[Response[IO]] =
    if adminOk then f
    else
      val bearer = req.headers.get[Authorization].collectFirst {
        case Authorization(Credentials.Token(AuthScheme.Bearer, t)) => t
      }
      nebflow.social.WeixinIngressToken.accepts(PathUtil.dataRoot, bearer).flatMap {
        case true => f
        case false => Forbidden(Json.obj("error" -> "Unauthorized".asJson))
      }

  /**
   * SSRF guard for provider model discovery: only absolute http(s) URLs with a
   * non-empty host are fetchable. Blocks other schemes (file:, jar:, ftp:...)
   * and URLs the JDK client would resolve to something unexpected. Returns the
   * validated base URL with trailing slashes trimmed.
   *
   * The model-list PATH is deliberately NOT built here: `baseUrl` is a chat
   * prefix and the two protocol faces place the version segment differently, so
   * each face declares its own list endpoint (`ModelListFaces`, whose
   * declarations carry the measurements that pin the paths).
   */
  private def checkHttpBaseUrl(baseUrl: String): Either[String, String] =
    try
      val normalized = baseUrl.trim.replaceAll("/+$", "")
      val uri = java.net.URI.create(normalized)
      val scheme = Option(uri.getScheme).map(_.toLowerCase).getOrElse("")
      val host = Option(uri.getHost).map(_.trim).getOrElse("")
      if (scheme == "http" || scheme == "https") && host.nonEmpty then Right(normalized)
      else Left("baseUrl must be an absolute http(s) URL with a host")
    catch case _: Exception => Left("Invalid baseUrl")

end PresenceRoutes
