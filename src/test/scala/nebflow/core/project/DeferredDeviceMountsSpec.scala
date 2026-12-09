package nebflow.core.project

import cats.effect.std.Dispatcher
import cats.effect.{IO, Ref}
import cats.syntax.all.*
import io.circe.{Json, JsonObject}
import munit.CatsEffectSuite
import nebflow.actor.*
import nebflow.core.*
import nebflow.core.node.NodeRunner
import nebflow.core.plugin.PluginMcpManager
import nebflow.core.scheduler.{ScheduledTaskService, ScheduledTaskStore}
import nebflow.core.tools.RemoteExecutor
import nebflow.llm.ModelCandidate
import nebflow.agent.SharedResources
import nebflow.shared.*

import java.nio.file.Files

import scala.concurrent.duration.*

/**
 * fix3616 · 设备项目启动挂载竞态（设备离线即跳过、上线不补挂）——延迟补挂钉：
 *
 *   1. **离线启动 → 登记待补挂**：[[ProjectRuntimeRegistry.mountAll]] 的 fail-soft
 *      腿对「设备离线/未知」（[[DeviceProjectMount.DeviceOfflineRefusal]]）这一可自愈
 *      原因登记待补挂（本机项目 / 不可自愈的其他失败零登记）。
 *   2. **上线事件 → 与 remount 同面补挂**：peer 变更事件触发（事件驱动，非轮询），
 *      挂载面（生产缺省 = `ProjectRuntimeRegistry.mount`，含设备通道存在性校验）
 *      成功 ⇒ 摘除待补挂 + 帧 + 审计；仍拒 ⇒ 理由沿用、保持待补挂。
 *   3. **幂等**：重复上线事件 / 并发事件只补挂一次（claim 原子摘除 + 挂载面自身幂等）。
 *   4. **边界**：显式 unmount / archived / 定义消失 / 已挂载 一律不补挂（摘除待补挂，
 *      挂载面零触碰）。
 *   5. **装配序**（源文本钉，[[ProjectStartupMountSpec]] 同法）：GatewayMain 在启动
 *      设备挂载之前 wire 延迟补挂面并注册 peer 变更回调；生产挂载面 = remount 同款。
 *
 * 挂载面经 wire 注入（生产缺省 = 真实面，spec 注入假面）——与 BootDispatcherWake 的
 * `trigger` 接缝同形；「生产缺省 = remount 同面」由 ⑦ 源文本钉逐字钉住。
 */
class DeferredDeviceMountsSpec extends CatsEffectSuite:

  override def munitIOTimeout: FiniteDuration = 60.seconds

  private var savedRoot: os.Path = null
  private var tmp: os.Path = null

  override def beforeEach(context: munit.BeforeEach): Unit =
    savedRoot = PathUtil.dataRoot
    tmp = os.Path(Files.createTempDirectory("nb-deferred-mount"))
    PathUtil.setDataRoot(tmp)
    // 全局单例自足化（DeviceProjectMountSpec 同纪律）：他套件可能写过
    // RemoteExecutor/本对象的全局态，必须显式清回。
    RemoteExecutor.resetForTests()
    DeferredDeviceMounts.resetForTests()

  override def afterEach(context: munit.AfterEach): Unit =
    DeferredDeviceMounts.resetForTests()
    RemoteExecutor.resetForTests()
    PathUtil.setDataRoot(savedRoot)
    os.remove.all(tmp)

  private val winPath = """C:\Users\Kai\dostel"""

  private def devicePd(name: String, deviceId: String): ProjectDef =
    ProjectDef(
      name = name,
      description = None,
      workspace = winPath,
      agentFile = s"$winPath\\AGENTS.md",
      createdAt = 1L,
      origin = Some(ProjectOrigin(deviceId, winPath))
    )

  /** 设备项目的**落盘定义**（origin 在场 ⇒ retry 腿读盘可见，brainWorkspace 归 projects/<n>/brain）。 */
  private def writeDeviceDef(name: String, deviceId: String): IO[Unit] = IO.blocking {
    val dir = tmp / "projects" / name
    os.makeDir.all(dir)
    // Windows 路径进 JSON 必须双反斜杠转义（\U 是非法 JSON 转义——不转义即整条解码失败）。
    val wsJson = winPath.replace("\\", "\\\\")
    val agentsJson = s"$winPath\\AGENTS.md".replace("\\", "\\\\")
    os.write(
      dir / "project.json",
      s"""{"name":"$name","description":null,"workspace":"$wsJson","agentFile":"$agentsJson","createdAt":1,"origin":{"device":"$deviceId","path":"$wsJson"}}"""
    )
  }

  // ---- stubs（任何其他成员被触到即炸——被测路径不得触碰运行时） ----------------

  private def boom: Throwable =
    new IllegalStateException("test path must not touch runtime resources")

  /** 名册 stub：peers 由 Ref 驱动（「设备上线」= 换成非空名册）；其余成员 = 炸。 */
  private def rosterNeblink(peersRef: Ref[IO, List[PeerInfo]]): NeblinkServicePort =
    new NeblinkServicePort:
      def identity: IO[DeviceIdentityView] = throw boom
      def peers: IO[List[PeerInfo]] = peersRef.get
      def scanNow: IO[List[PeerInfo]] = peersRef.get
      def addDataHandler(handler: Json => IO[Unit]): IO[Unit] = throw boom
      def sendData(deviceId: String, channel: String, payload: Json): IO[Boolean] = throw boom
      def relayClientOpt: Option[NeblinkClientPort] = None
      private[nebflow] def httpBackend: sttp.client4.SyncBackend = throw boom
      def relayTunnelOpt: Option[RelayTunnelPort] = None
      def presenceServiceOpt: Option[PresenceServicePort] = None
      def syncIntervalSec: IO[Int] = IO.pure(45) // rosterflag 批 A1 端口成员：stub 与谓词无关，给中性窗口（合入批补齐 mergepres 在 feat/base 侧新增的端口面）
    end new
  end rosterNeblink

  /** KAI 在线名册（补挂成功腿 / gate 判定用）。 */
  private val kaiPeers: List[PeerInfo] =
    List(PeerInfo(deviceId = "kai-device-id", deviceName = "KAI", platform = "windows", address = ""))

  /** 空名册 = 「设备全离线」（2026-12-01 04:44 启动形态）。 */
  private def emptyNeblink: IO[NeblinkServicePort] = Ref[IO].of(Nil: List[PeerInfo]).map(rosterNeblink)

  private def resourcesWith(neblink: Option[NeblinkServicePort]): AgentRuntimePort =
    new AgentRuntimePort:
      def sessionStore: SessionStore = throw boom
      def actorSystem: ActorSystem = throw boom
      def contextWindow: Int = throw boom
      def effectiveSafetyMode: IO[SafetyMode] = throw boom
      def subAgentTaskStore: SubAgentTaskStorePort = throw boom
      def pluginMcp: PluginMcpManager = throw boom
      def scheduledTaskStore: ScheduledTaskStore = throw boom
      def scheduledTaskService: Option[ScheduledTaskService] = throw boom
      def neblinkService: Option[NeblinkServicePort] = neblink
      def dropboxService: Option[DropboxServicePort[?]] = throw boom
      def friendService: Option[FriendServicePort] = throw boom
      def healthMonitor: ProviderHealthPort = throw boom
      def interactionHubRef: Ref[IO, Option[ActorRef[InteractionHubCommand]]] = throw boom
      def spawnAgentActor(system: ActorSystem, p: NodeRunner.SpawnParams): IO[ActorRef[AgentCommand]] =
        throw boom
      def spawnSupervisedAdapter(
        system: ActorSystem,
        params: NodeRunner.SpawnParams,
        childRef: ActorRef[AgentCommand],
        childName: String,
        description: String,
        agentName: String,
        subagentId: String,
        parentSessionId: String,
        initialPrompt: String,
        source: String,
        extraMetadata: JsonObject = JsonObject.empty,
        wsSend: Option[Json => IO[Unit]] = None
      ): IO[ActorRef[AgentEvent]] = throw boom
      def agentActorBehavior(
        agentDef: AgentDef,
        wsSend: io.circe.Json => IO[Unit],
        depth: Int,
        parentRef: Option[ActorRef[AgentCommand]] = None,
        sessionId: Option[String] = None,
        sessionName: Option[String] = None,
        initialMessages: List[Message] = Nil,
        readTracker: Option[ReadTracker] = None,
        fileHistory: Option[FileHistory] = None,
        contextWindow: Int = Defaults.ContextWindow,
        projectRoot: Option[String] = None,
        rulesMd: Option[String] = None,
        agentsMd: Option[String] = None,
        folderId: Option[String] = None,
        safetyMode: String = "confirm-edits",
        gitBranch: Option[String] = None,
        expectsMail: Boolean = false,
        rootSessionId: String = "",
        freezeExempt: Boolean = false,
        isFlowNode: Boolean = false,
        userFacingNode: Boolean = false,
        flowNodeId: Option[String] = None,
        isDispatcher: Boolean = false,
        flowNodeRole: Option[String] = None,
        projectName: Option[String] = None,
        flowNodeName: Option[String] = None,
        flowChainId: Option[String] = None,
        sandboxEnabled: Boolean = false,
        sandboxRoot: Option[String] = None,
        sessionCwd: Option[String] = None,
        projectSession: Boolean = false,
        compactThresholdRatio: Option[Double] = None,
        sessionDevice: Option[String] = None,
        sessionDeviceWorkspace: Option[String] = None,
        projectBinding: Option[nebflow.shared.project.ProjectBinding] = None
      ): Behavior[AgentCommand] = throw boom
      def agentRegistry: Ref[IO, Map[String, AgentRecord]] = throw boom
      def processingSessionIds: IO[List[String]] = throw boom
    end new
  end resourcesWith

  /** 设备执行器在场（prepare 走到名册解析腿的最小前提），用毕随 Dispatcher 释放。 */
  private def withExecutor[A](neblink: NeblinkServicePort)(body: IO[A]): IO[A] =
    Dispatcher.parallel[IO].use { disp =>
      IO(RemoteExecutor.initialize(neblink, disp)).flatMap(_ => body)
    }

  /** 测试装配：假挂载面 + Ref 驱动名册。 */
  private def wired(
    mountFace: ProjectDef => IO[Unit],
    peersRef: Ref[IO, List[PeerInfo]]
  ): IO[Unit] =
    IO(ActorSystem(s"dm-${scala.util.Random.nextInt(100000)}")).flatMap { system =>
      DeferredDeviceMounts
        .wire(
          system,
          resourcesWith(None),
          "nebula-root",
          None
        )(
          mountFace = mountFace,
          rosterPeers = peersRef.get
        )
    }

  private def recordingFace(
    calls: Ref[IO, List[String]],
    outcome: ProjectDef => IO[Unit]
  ): ProjectDef => IO[Unit] = pd => calls.update(_ :+ pd.name) *> outcome(pd)

  private def readAudit(project: String): IO[String] =
    IO.blocking {
      val p = tmp / "projects" / project / "brain" / ".nebflow" / "flow-map-events.jsonl"
      if os.exists(p) then os.read(p) else ""
    }

  // ---- ① 离线启动 → 登记待补挂 -------------------------------------------------

  test("① 离线启动：mountAll 对设备项目的离线拒绝登记待补挂；本机项目失败不登记") {
    for
      emptyRoster <- emptyNeblink
      pending <- withExecutor(emptyRoster) {
        // 本机失败腿（workspace 不可建：祖先为普通文件——挂载面必抛，且全程零真实
        // 盘面触碰；自包含于 tmp，ProjectStartupMountSpec fail-soft 用例同法）。
        val blocker = tmp / "local-blocker"
        os.write(blocker, "not a directory")
        val blockedWs = (blocker / "sub").toString
        val localBad = ProjectDef(
          name = "local-bad",
          description = None,
          workspace = blockedWs,
          agentFile = s"$blockedWs/AGENTS.md",
          createdAt = 1L
        )
        IO(ActorSystem(s"dm1-${scala.util.Random.nextInt(100000)}")).flatMap { system =>
          for
            // 设备项目（origin 绑 KAI，名册空 = 离线）——真实走 mount → prepare。
            _ <- ProjectRuntimeRegistry.mountAll(
              List(devicePd("dostel", "kai-device-id")),
              "nebula-root",
              system,
              resourcesWith(Some(emptyRoster))
            )
            // 本机项目失败腿——不得进待补挂。
            _ <- ProjectRuntimeRegistry.mountAll(
              List(localBad),
              "nebula-root",
              system,
              resourcesWith(Some(emptyRoster))
            )
            pending <- DeferredDeviceMounts.pendingSnapshot
            _ <- ProjectRuntimeRegistry.clear
            _ <- system.stopAll.handleErrorWith(_ => IO.unit)
          yield pending
        }
      }
    yield
      assertEquals(pending.keySet, Set("dostel"), "offline device project must register for deferred mount")
      assertEquals(pending("dostel").deviceId, "kai-device-id")
      assert(
        clue(pending("dostel").reason).contains("device is offline or unknown"),
        "pending entry must carry the original refusal"
      )
  }

  test("①b 不可自愈失败（执行器缺位）：不登记待补挂") {
    for
      kaiRoster <- Ref[IO].of(kaiPeers)
      pending <- IO(ActorSystem(s"dm1b-${scala.util.Random.nextInt(100000)}")).flatMap { system =>
        for
          // executor 未初始化 ⇒ prepare 报 "device executor is not initialized"（非离线拒绝）。
          _ <- ProjectRuntimeRegistry.mountAll(
            List(devicePd("dostel-b", "kai-device-id")),
            "nebula-root",
            system,
            resourcesWith(Some(rosterNeblink(kaiRoster)))
          )
          pending <- DeferredDeviceMounts.pendingSnapshot
          _ <- ProjectRuntimeRegistry.clear
          _ <- system.stopAll.handleErrorWith(_ => IO.unit)
        yield pending
      }
    yield assertEquals(pending.keySet, Set.empty[String], "non-self-healing refusals must not register")
  }

  // ---- ② 上线事件 → 同面补挂；③ 幂等；④ 上线仍拒 -----------------------------

  test("② 上线事件：与 remount 同面补挂（挂载面收到项目）、登记摘除、帧+审计落盘") {
    for
      peersRef <- Ref[IO].of(Nil: List[PeerInfo])
      calls <- Ref[IO].of(Nil: List[String])
      frames <- Ref[IO].of(Nil: List[Json])
      system <- IO(ActorSystem(s"dm2-${scala.util.Random.nextInt(100000)}"))
      _ <- DeferredDeviceMounts.wire(
        system,
        resourcesWith(None),
        "nebula-root",
        Some(json => frames.update(_ :+ json))
      )(
        mountFace = recordingFace(calls, _ => IO.unit),
        rosterPeers = peersRef.get
      )
      _ <- writeDeviceDef("dostel", "kai-device-id")
      // 离线时登记（名册空 ⇒ 登记路径自带的即时补扫不动作）。
      _ <- DeferredDeviceMounts.register(devicePd("dostel", "kai-device-id"), "offline refusal")
      pre <- DeferredDeviceMounts.pendingSnapshot
      // 设备上线 + 事件触发。
      _ <- peersRef.set(kaiPeers)
      _ <- DeferredDeviceMounts.onPeersChanged()
      post <- DeferredDeviceMounts.pendingSnapshot
      invoked <- calls.get
      sent <- frames.get
      events <- readAudit("dostel")
      _ <- system.stopAll.handleErrorWith(_ => IO.unit)
    yield
      assertEquals(pre.keySet, Set("dostel"), "registered while offline")
      assertEquals(post.keySet, Set.empty[String], "pending entry cleared after successful mount")
      assertEquals(invoked, List("dostel"), "mount face invoked exactly once")
      assert(clue(events).contains("project-mounted"), "audit line must land in flow-map-events.jsonl")
      assert(
        clue(sent).count(_.hcursor.downField("type").as[String].toOption.contains("projectRemounted")) == 1,
        "remount-shaped frame broadcast exactly once"
      )
  }

  test("③ 幂等：重复上线事件与并发事件只补挂一次") {
    for
      peersRef <- Ref[IO].of(Nil: List[PeerInfo])
      calls <- Ref[IO].of(Nil: List[String])
      _ <- wired(recordingFace(calls, _ => IO.sleep(50.millis)), peersRef)
      _ <- writeDeviceDef("dostel", "kai-device-id")
      _ <- DeferredDeviceMounts.register(devicePd("dostel", "kai-device-id"), "offline refusal")
      _ <- peersRef.set(kaiPeers)
      // 并发两枪 + 再补一枪：claim 原子摘除 ⇒ 恰一次。
      fired <- DeferredDeviceMounts.onPeersChanged().start.flatMap(f =>
        DeferredDeviceMounts.onPeersChanged().as(f)
      )
      _ <- fired.join
      _ <- DeferredDeviceMounts.onPeersChanged()
      invoked <- calls.get
    yield assertEquals(invoked, List("dostel"), "duplicate online events must not double-mount")
  }

  test("④ 上线但工作区不存在：仍走挂载面并保持拒绝（理由沿用、保持待补挂）") {
    val refusal =
      "Mount refused: workspace 'C:\\Users\\Kai\\dostel' could not be verified on device 'KAI' — " +
        "path exists but is not a directory. The workspace must really exist on the declared device."
    for
      peersRef <- Ref[IO].of(kaiPeers)
      calls <- Ref[IO].of(Nil: List[String])
      _ <- wired(recordingFace(calls, _ => IO.raiseError(new RuntimeException(refusal))), peersRef)
      _ <- writeDeviceDef("dostel", "kai-device-id")
      // 名册已有 KAI（在线），登记路径的即时补扫立刻试一轮 → 仍拒。
      _ <- DeferredDeviceMounts.register(devicePd("dostel", "kai-device-id"), "offline refusal")
      _ <- DeferredDeviceMounts.onPeersChanged()
      pending <- DeferredDeviceMounts.pendingSnapshot
      invoked <- calls.get
    yield
      assertEquals(invoked, List("dostel", "dostel"), "mount face retried on the online event")
      assertEquals(pending.keySet, Set("dostel"), "workspace-missing stays pending (device events may retry)")
    end for
  }

  // ---- ⑤ 显式 unmount / archived / 已挂载 / 定义消失：不补挂 -------------------

  test("⑤a 显式 unmount：登记后定义带 unmounted 标记 ⇒ 挂载面零触碰、待补挂摘除") {
    val ws = tmp / "unmount-ws"
    os.makeDir.all(ws)
    for
      peersRef <- Ref[IO].of(Nil: List[PeerInfo])
      calls <- Ref[IO].of(Nil: List[String])
      _ <- wired(recordingFace(calls, _ => IO.unit), peersRef)
      _ <- ProjectStore.create("dostel-u", ws.toString, None, "# u")
      // 登记时项目还不带标记（启动形态）；随后显式卸载。
      _ <- DeferredDeviceMounts.register(devicePd("dostel-u", "kai-device-id"), "offline refusal")
      _ <- ProjectStore.markUnmounted("dostel-u")
      _ <- peersRef.set(kaiPeers)
      _ <- DeferredDeviceMounts.onPeersChanged()
      pending <- DeferredDeviceMounts.pendingSnapshot
      invoked <- calls.get
      _ <- ProjectRuntimeRegistry.clear
    yield
      assertEquals(invoked, Nil, "explicit unmount must never be revived by deferred mount")
      assertEquals(pending.keySet, Set.empty[String], "pending entry dropped")
  }

  test("⑤b archived：不补挂、待补挂摘除") {
    val ws = tmp / "arch-ws"
    os.makeDir.all(ws)
    for
      peersRef <- Ref[IO].of(Nil: List[PeerInfo])
      calls <- Ref[IO].of(Nil: List[String])
      _ <- wired(recordingFace(calls, _ => IO.unit), peersRef)
      _ <- ProjectStore.create("dostel-a", ws.toString, None, "# a")
      _ <- DeferredDeviceMounts.register(devicePd("dostel-a", "kai-device-id"), "offline refusal")
      _ <- ProjectStore.archive("dostel-a")
      _ <- peersRef.set(kaiPeers)
      _ <- DeferredDeviceMounts.onPeersChanged()
      pending <- DeferredDeviceMounts.pendingSnapshot
      invoked <- calls.get
    yield
      assertEquals(invoked, Nil, "archived projects are not revived")
      assertEquals(pending.keySet, Set.empty[String])
  }

  test("⑤c 已挂载（如人工 remount 抢先）：不重复挂、待补挂摘除") {
    val ws = tmp / "mounted-ws"
    os.makeDir.all(ws)
    for
      peersRef <- Ref[IO].of(Nil: List[PeerInfo])
      calls <- Ref[IO].of(Nil: List[String])
      _ <- wired(recordingFace(calls, _ => IO.unit), peersRef)
      _ <- ProjectStore.create("dostel-m", ws.toString, None, "# m")
      _ <- DeferredDeviceMounts.register(devicePd("dostel-m", "kai-device-id"), "offline refusal")
      // 人工 remount 抢先：真实挂载面把项目挂上（本机定义，真实 store/engine）。
      system <- IO(ActorSystem(s"dm5c-${scala.util.Random.nextInt(100000)}"))
      fresh <- ProjectStore.listAll().map(_.find(_.name == "dostel-m")).map(_.getOrElse(sys.error("def missing")))
      _ <- ProjectRuntimeRegistry.mountAll(List(fresh), "nebula-root", system, testResources(ws))
      mounted <- ProjectRuntimeRegistry.get("dostel-m")
      _ <- peersRef.set(kaiPeers)
      _ <- DeferredDeviceMounts.onPeersChanged()
      pending <- DeferredDeviceMounts.pendingSnapshot
      invoked <- calls.get
      _ <- ProjectRuntimeRegistry.clear
      _ <- system.stopAll.handleErrorWith(_ => IO.unit)
    yield
      assert(clue(mounted).isDefined, "pre-mount must succeed (fixture sanity)")
      assertEquals(invoked, Nil, "already-mounted project must not be mounted again")
      assertEquals(pending.keySet, Set.empty[String])
  }

  test("⑤d 定义消失：不补挂、待补挂摘除") {
    for
      peersRef <- Ref[IO].of(kaiPeers)
      calls <- Ref[IO].of(Nil: List[String])
      _ <- wired(recordingFace(calls, _ => IO.unit), peersRef)
      // 名册已有 KAI：登记路径的即时补扫直接读盘 → 定义不存在 → 摘除、零触碰。
      _ <- DeferredDeviceMounts.register(devicePd("ghost-d", "kai-device-id"), "offline refusal")
      _ <- DeferredDeviceMounts.onPeersChanged()
      pending <- DeferredDeviceMounts.pendingSnapshot
      invoked <- calls.get
    yield
      assertEquals(invoked, Nil)
      assertEquals(pending.keySet, Set.empty[String])
  }

  // ---- ⑥ 设备不在线：不轮询、不忙等（事件驱动面零动作） -----------------------

  test("⑥ 设备始终不在线：事件触发零动作（无轮询面），登记保持") {
    for
      peersRef <- Ref[IO].of(Nil: List[PeerInfo])
      calls <- Ref[IO].of(Nil: List[String])
      _ <- wired(recordingFace(calls, _ => IO.unit), peersRef)
      _ <- DeferredDeviceMounts.register(devicePd("dostel", "kai-device-id"), "offline refusal")
      // 多轮「无关设备」的 peer 变更事件：名册里没有 KAI ⇒ 零尝试。
      _ <- peersRef.set(List(PeerInfo(deviceId = "other-dev", deviceName = "KAI2", platform = "macos", address = "")))
      _ <- DeferredDeviceMounts.onPeersChanged()
      _ <- DeferredDeviceMounts.onPeersChanged()
      pending <- DeferredDeviceMounts.pendingSnapshot
      invoked <- calls.get
    yield
      assertEquals(invoked, Nil, "offline device must not be attempted (no polling)")
      assertEquals(pending.keySet, Set("dostel"), "registration kept until the device's own online event")
  }

  // ---- ⑦ 装配序（源文本钉，ProjectStartupMountSpec 同法） ---------------------

  test("⑦ GatewayMain 装配序：延迟补挂 wire + peer 变更回调先于启动设备挂载") {
    val source = os.read(os.pwd / "src/main/scala/nebflow/gateway/GatewayMain.scala")
    val flat = source.replaceAll("\\s+", " ").replaceAll("\\(\\s+", "(").replaceAll("\\s+\\)", ")")
    val wiredIdx = flat.indexOf("DeferredDeviceMounts.wire(")
    val callbackLeg = flat.indexOf("DeferredDeviceMounts.onPeersChanged()")
    val remoteMount = flat.indexOf("mountStartupProjects(sharedResourcesWithBridge, remote = true)")
    assert(wiredIdx >= 0, "GatewayMain must wire the deferred-mount face")
    assert(callbackLeg > wiredIdx, "peer-change callback registered right after wiring")
    assert(remoteMount > callbackLeg, "deferred-mount face must be wired BEFORE the startup remote mount")
    // 生产挂载面 = remount 同款（DeferredDeviceMounts 源内单点）。
    val dmSource = os.read(os.pwd / "src/main/scala/nebflow/core/project/DeferredDeviceMounts.scala")
    val dmFlat = dmSource.replaceAll("\\s+", " ")
    assert(
      dmFlat.contains("ProjectRuntimeRegistry.mount(pd, system, resources, wsSend, rootSessionId)"),
      "production mount face must be the same face remount uses"
    )
    assert(dmFlat.contains("unmounted.contains(true)"), "explicit unmount must be re-checked at retry time")
    assert(dmFlat.contains("archived.contains(true)"), "archived must be re-checked at retry time")
  }

  test("S1: migrated project from old host (origin=None, device=oldId) triggers DeviceOfflineRefusal and deferred mount") {
    val system = ActorSystem(s"dm-s1-${scala.util.Random.nextInt(100000)}")
    val oldHostProj = ProjectDef(
      name = "old-host-proj",
      workspace = "C:\\Users\\OldUser\\old-host-proj",
      agentFile = "C:\\Users\\OldUser\\old-host-proj\\AGENTS.md",
      createdAt = 1L,
      origin = None,
      device = Some("old-host-device-id")
    )
    (IO {
      ProjectStore.selfDeviceIdProvider = () => Some("new-host-device-id")
    } *> (for
      emptyRoster <- emptyNeblink
      pending <- withExecutor(emptyRoster) {
        ProjectRuntimeRegistry.mountAll(
          List(oldHostProj),
          "root-s1",
          system,
          resourcesWith(Some(emptyRoster))
        ) *> DeferredDeviceMounts.pendingSnapshot
      }
    yield assertEquals(
      pending.get("old-host-proj").map(_.deviceId),
      Some("old-host-device-id"),
      "migrated project with origin=None and device=oldId must register for deferred mount"
    ))).guarantee(IO {
      ProjectStore.selfDeviceIdProvider = () => None
    })
  }

  // ---- helpers ----------------------------------------------------------------

  private def testResources(projectRoot: os.Path): SharedResources =
    new SharedResources(
      llm = null,
      dispatcher = null,
      sessionStore = null,
      projectRoot = projectRoot,
      thinkingConfigRef = Ref.unsafe[IO, ThinkingConfig](ThinkingConfig()),
      rateLimiter = null,
      fileChangeTracker = null,
      contextWindow = 100_000,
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

end DeferredDeviceMountsSpec
