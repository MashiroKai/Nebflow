package nebflow.core.project

import cats.effect.{IO, Ref}
import cats.syntax.all.*
import io.circe.Json
import nebflow.actor.ActorSystem
import nebflow.core.AgentRuntimePort
import nebflow.core.tools.RemoteExecutor
import nebflow.shared.{NebflowLogger, PeerInfo}

import scala.concurrent.duration.*

/**
 * DeferredDeviceMounts —— 设备项目启动挂载竞态的延迟补挂面（fix3616，2026-12-01）。
 *
 * == 缺陷正体 ==
 * 2026-12-01 04:44 引擎启动时设备全离线：设备项目 DOSTEL 在启动挂载被
 * [[DeviceProjectMount.prepare]] 名册解析腿拒绝（`device is offline or unknown`），
 * mountAll 的 #46 fail-soft 只记 WARN 跳过；04:46:44 设备上线后**没有任何补挂腿**
 * ——项目静默失挂，绑定它的批被拒 `PROJECT_BINDING_NOT_MOUNTED`，直到人工
 * `Project remount`。上线事件（[[nebflow.neblink.core.NeblinkService]] peer 变更
 * 回调）本来就在场，缺的只是消费者。
 *
 * == 语义（任务书 fix3616 §2，作者 2026-12-01 07:31 派修）==
 * 启动时因「设备离线」被拒的设备项目登记为**待补挂**；收到该设备的上线事件后走
 * **与 remount 相同的挂载面**（`ProjectRuntimeRegistry.mount` → DeviceProjectMount
 * 全预检——存在性校验照旧经设备通道核实，绝不放宽）。
 *
 *   - **幂等**：claim 原子摘除（重复/并发上线事件只补挂一次）+ 挂载面自身幂等
 *     （已挂载返回既有 runtime）双保险；已挂载（如人工 remount 抢先）的待补挂
 *     条目被摘除，不再触发挂载面。
 *   - **不轮询、不忙等**：唯一触发源 = peer 变更事件（notifyPeersChanged →
 *     GatewayMain 注册的回调腿）。设备始终不在线 = 待补挂条目原样保持，零定时器。
 *   - **上线后工作区不存在 = 保持拒绝**：重试走真实挂载面，deviceRefusal 文案
 *     （指明设备与路径）原样进 WARN；条目保持待补挂（此后每次该设备的上线事件
 *     再试——事件驱动、次数有界）。
 *   - **显式 unmount / archived 不补挂**：登记源 `ProjectStore.list()` 源头过滤
 *     （带标记项目根本进不了启动挂载）；重试腿**再读盘**复核（登记与重试之间
 *     状态可能变化）——带标记即摘除条目、挂载面零触碰。补挂**永不摘**
 *     unmount 标记（那是对 ProjectRemount 的越权）。
 *
 * == 装配 ==
 * `GatewayMain` 在**启动设备挂载之前** `wire(...)`（依赖：actorSystem /
 * sharedResourcesWithBridge（neblinkService 在场）/ bootRoot.id / wsHub 广播）并
 * `neblinkService.addPeerChangeCallback(onPeersChanged)`。wire 缺省挂载面 =
 * `ProjectRuntimeRegistry.mount(pd, system, resources, wsSend, rootSessionId)`
 * ——与 ProjectRemount 步③逐字同款（spec 源文本钉住）。登记路径自带**一轮即时
 * 补扫**：若设备在「启动挂载失败」与「登记」之间已上线（peer 变更事件已错过），
 * 立即补一轮，仍然只此一轮、零轮询。
 *
 * == 零写盘红线 ==
 * 本对象不写 project.json、不写工作区：写盘面只有审计 append
 * （[[FlowMapEventLog.append]]，brain 根 `.nebflow/`，createFolders 自建）——
 * 挂载本身的写盘归挂载面（DeviceProjectMount 既有纪律）。
 */
object DeferredDeviceMounts:

  private val logger = NebflowLogger.forName("nebflow.project.deferred-mount")

  /** 审计事件类型（flow-map-events.jsonl）：延迟补挂动作本体的一行留痕。 */
  val AuditTypeDeferredMounted: String = "project-mounted"

  /** 待补挂条目：deviceId（origin.device 稳定标识）+ 原始拒绝理由 + 登记时刻。 */
  final case class Pending(deviceId: String, reason: String, registeredAtMs: Long)

  /**
   * 装配态。`mountFace` = 补挂走的挂载面（生产缺省 = remount 同款真实面；spec 注入
   * 假面——BootDispatcherWake.trigger 同形接缝）；`rosterPeers` = 名册现读（gate：
   * 只在目标设备已在名册时才试挂，避免无关设备的上线事件触发无谓拒绝轮）。
   */
  private final case class Wiring(
    system: ActorSystem,
    resources: AgentRuntimePort,
    rootSessionId: String,
    wsSend: Option[Json => IO[Unit]],
    mountFace: ProjectDef => IO[Unit],
    rosterPeers: IO[List[PeerInfo]],
    nowMs: () => Long
  )

  private val wiringRef: Ref[IO, Option[Wiring]] = Ref.unsafe[IO, Option[Wiring]](None)
  private val pendingRef: Ref[IO, Map[String, Pending]] = Ref.unsafe[IO, Map[String, Pending]](Map.empty)

  /** 测试复位（RemoteExecutor.resetForTests 同缝：全局态跨套件串扰自足化）。 */
  def resetForTests(): Unit =
    wiringRef.set(None).unsafeRunSync()(using cats.effect.unsafe.implicits.global)
    pendingRef.set(Map.empty).unsafeRunSync()(using cats.effect.unsafe.implicits.global)

  /**
   * boot 单点装配（GatewayMain，先于启动设备挂载）。第二参数表缺省即生产形态：
   * mountFace = `ProjectRuntimeRegistry.mount`（remount 步③同款——幂等 + 全预检）；
   * rosterPeers = `resources.neblinkService.peers`（名册现读）。
   */
  def wire(
    system: ActorSystem,
    resources: AgentRuntimePort,
    rootSessionId: String,
    wsSend: Option[Json => IO[Unit]]
  )(
    mountFace: ProjectDef => IO[Unit] =
      (pd: ProjectDef) => ProjectRuntimeRegistry.mount(pd, system, resources, wsSend, rootSessionId).void,
    rosterPeers: IO[List[PeerInfo]] =
      resources.neblinkService.fold(IO.pure(Nil: List[PeerInfo]))(_.peers),
    nowMs: () => Long = () => System.currentTimeMillis
  ): IO[Unit] =
    // M1-b 同款守卫（freshinstall-rootsessionid 批，作者 09-14 裁定 (b)）：空 root
    // 与启动挂载同判据拒绝——wire 拒绝 ⇒ wiring 保持 None ⇒ 补扫恒零动作（本 boot
    // 延迟补挂整体停用，🔴 绝不把空串当 rootSessionId 挂载）。
    if rootSessionId.trim.isEmpty then
      logger.error(
        "[deferred-mount] wire refused: bootRoot id is EMPTY — same guard as the startup mount " +
          "(refusing to mount with an empty rootSessionId); deferred mount stays disabled this boot"
      )
    else
      wiringRef.set(
        Some(Wiring(system, resources, rootSessionId, wsSend, mountFace, rosterPeers, nowMs))
      )

  /** 待补挂读数（诊断/spec 断言面）。 */
  def pendingSnapshot: IO[Map[String, Pending]] = pendingRef.get

  /**
   * mountAll fail-soft 钩子（ProjectActor 唯一调用点）：仅「设备离线/未知」这一
   * 可自愈原因登记待补挂；其余失败（工作区不存在、执行器缺位等）零登记——
   * #46 fail-soft 现状逐字节。
   */
  def onMountRefused(pd: ProjectDef, e: Throwable): IO[Unit] =
    e match
      case _: DeviceProjectMount.DeviceOfflineRefusal => register(pd, e.getMessage)
      case _ => IO.unit

  /**
   * 登记待补挂。仅设备项目（origin 绑对端）有意义；本机项目不存在「设备离线」
   * 形态，零登记。登记即带一轮即时补扫（收口「设备先上线、后失败登记」的事件
   * 错过窗——仍是一轮、非轮询）。
   */
  def register(pd: ProjectDef, reason: String): IO[Unit] =
    ProjectStore.deviceOrigin(pd) match
      case None => IO.unit
      case Some(origin) =>
        val entry = Pending(origin.device, reason, System.currentTimeMillis())
        pendingRef.update(m => m + (pd.name -> entry)) *>
          logger.warn(
            s"[deferred-mount] project '${pd.name}' registered for deferred mount (device " +
              s"'${origin.device}' was offline at startup; auto re-mount fires on its next online " +
              "event; workspace existence still verified through the device channel at retry time)"
          ) *>
          sweep
            .handleErrorWith(e =>
              logger.warn(s"[deferred-mount] immediate post-register sweep failed: ${e.getMessage}")
            )

  /**
   * peer 变更回调腿（GatewayMain `addPeerChangeCallback` 注册；事件驱动，非定时器）。
   * 自身恒 fail-soft——绝不打断同回调链的其他腿（peerListChanged 帧 / fleet 哨兵）。
   */
  def onPeersChanged(): IO[Unit] =
    sweep.handleErrorWith(e => logger.warn(s"[deferred-mount] peer-change sweep failed: ${e.getMessage}"))

  // ---- 内部：补扫（gate → claim → 逐项目重试） ---------------------------------

  /** 一轮补扫。空表 / 名册读失败 / 目标设备不在名册 = 零动作（不轮询的机械承担点）。 */
  private def sweep: IO[Unit] =
    wiringRef.get.flatMap {
      case None => IO.unit // 未装配（单测/本地挂载腿）= 零动作
      case Some(w) =>
        pendingRef.get.flatMap {
          case p if p.isEmpty => IO.unit
          case pending =>
            w.rosterPeers.attempt.flatMap {
              case Left(e) =>
                logger.warn(s"[deferred-mount] roster read failed (stays pending): ${e.getMessage}")
              case Right(peers) =>
                val resolvable = pending.view.filter((_, p) => deviceInRoster(p.deviceId, peers)).toMap
                if resolvable.isEmpty then IO.unit
                else
                  // claim 原子摘除：并发/重复事件只有一个赢家真正试挂（幂等第一道）。
                  // 🔴 claimed 必须是「modify 时点上 m 里真实在场并被摘走」的子集——
                  // 两个并发 sweep 都可能在对方 claim 前读到同一份 pending，返回
                  // 预捕快照会让双方都以为自己拿到了条目（全量套件并发负载下实测
                  // 双挂：obtained List("dostel","dostel")，DeferredDeviceMountsSpec ③）。
                  pendingRef
                    .modify { m =>
                      val claimed = resolvable.filter { case (k, _) => m.contains(k) }
                      (m -- claimed.keySet, claimed)
                    }
                    .flatMap { claimed =>
                      claimed.toList.traverse_ { case (name, p) => retryOne(w, name, p) }
                    }
            }
        }
    }

  /** gate 判据：与 DeviceProjectMount.prepare 的名册解析同判据（deviceId 精确优先，回落按名解析）。 */
  private def deviceInRoster(deviceId: String, peers: List[PeerInfo]): Boolean =
    peers.exists(_.deviceId == deviceId) || RemoteExecutor.resolvePeer(deviceId, peers).isRight

  /**
   * 单项目重试。重读**落盘**定义复核边界（登记与重试之间 archived/unmounted 可能
   * 变化）；挂载面失败 = 理由沿用 + 条目回登记（该设备下一次上线事件再试）。
   */
  private def retryOne(w: Wiring, name: String, pending: Pending): IO[Unit] =
    ProjectStore.listAll().flatMap { defs =>
      defs.find(_.name.equalsIgnoreCase(name)) match
        case None =>
          logger.info(s"[deferred-mount] project '$name' no longer on disk — pending entry dropped").void
        case Some(pd) if pd.archived.contains(true) =>
          logger
            .info(
              s"[deferred-mount] project '$name' is archived — pending entry dropped " +
                "(deferred mount never revives archived projects)"
            )
            .void
        case Some(pd) if pd.unmounted.contains(true) =>
          logger
            .info(
              s"[deferred-mount] project '$name' carries an explicit unmount marker — pending entry " +
                "dropped (deferred mount never revives an explicit unmount)"
            )
            .void
        case Some(pd) =>
          ProjectRuntimeRegistry.get(pd.name).flatMap {
            case Some(_) =>
              // 幂等第二道：人工 remount 抢先等场景——零重复挂，条目摘除。
              logger
                .info(s"[deferred-mount] project '$name' is already mounted — pending entry dropped (idempotent)")
                .void
            case None =>
              w.mountFace(pd).attempt.flatMap {
                case Right(_) =>
                  val at = w.nowMs()
                  logger
                    .info(
                      s"[deferred-mount] project '$name' mounted after device '${pending.deviceId}' came " +
                        s"online (deferred ${at - pending.registeredAtMs}ms; original refusal: " +
                        s"${pending.reason.take(160)})"
                    ) *>
                    // 帧复用 remount 单点（row 与 GET /api/projects 同构——前端定点恢复卡片）。
                    w.wsSend
                      .fold(IO.unit)(send =>
                        send(ProjectActor.projectRemountedFrame(pd, at)).handleErrorWith(e =>
                          logger.warn(s"[deferred-mount] '$name' projectRemounted broadcast failed: ${e.getMessage}")
                        )
                      ) *>
                    // 审计一行留痕（谁/何时/为何延挂——best-effort，失败只 WARN）。
                    FlowMapEventLog
                      .append(
                        ProjectStore.brainWorkspace(pd),
                        pd.name,
                        "",
                        AuditTypeDeferredMounted,
                        s"deferred mount completed after device '${pending.deviceId}' came online " +
                          s"(registered at ${pending.registeredAtMs} after offline startup refusal; " +
                          "workspace existence verified through the device channel at mount time)"
                      )
                      .handleErrorWith(e =>
                        logger.warn(s"[deferred-mount] '$name' audit append failed: ${e.getMessage}")
                      )
                case Left(e) =>
                  logger.warn(
                    s"[deferred-mount] project '$name' retry still refused by the mount face (stays " +
                      s"pending for its device's next online event): ${e.getMessage}"
                  ) *>
                    pendingRef.update(m => m + (pd.name -> pending))
              }
          }
    }

end DeferredDeviceMounts
