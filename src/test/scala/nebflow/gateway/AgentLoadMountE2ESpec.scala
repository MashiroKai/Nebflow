package nebflow.gateway

import cats.effect.{IO, Ref}
import cats.effect.std.Dispatcher
import io.circe.Json
import io.circe.syntax.*
import munit.CatsEffectSuite
import org.http4s.{AuthScheme, Credentials, HttpRoutes, Method, Request, Response, Status, Uri}
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.headers.Authorization
import org.http4s.server.websocket.WebSocketBuilder2
import nebflow.agent.{AgentLibrary, SharedResources, SubAgentTaskStore}
import nebflow.actor.{ActorSystem, AgentCommand, AgentDef, AgentKind, Behavior, Behaviors}
import nebflow.core.delegate.DelegateRegistry
import nebflow.core.node.NodeRunner
import nebflow.core.task.FileTaskStore
import nebflow.core.tools.FileLockManager
import nebflow.core.{FileChangeTracker, LlmLogWriter, RateLimiter, SessionStore}
import nebflow.llm.{LlmInterface, ModelCandidate, ProviderHealthMonitor, ProviderRegistry}
import nebflow.shared.*

import scala.concurrent.duration.*

/**
 * dynload-layer2 阶段 2 · **真腿端到端实测**——agent 自选插件挂载链（作者 08:27
 * 终版令：动态加载的单位是**插件**）。
 *
 * 链路（全部真件，无 mock）：
 *   1. 盘面装一个**真实插件**（canonical plugin.json + stdio MCP fixture（python
 *      echo server）+ SKILL.md），PluginRegistry.scan 扫到（在位即信任）；
 *   2. `POST /plugins/mount`（CLI 同面：PresenceRoutes 真路由，in-process 调用）
 *      → guard 守门（开关/受信/派发许可）→ **InteractionHub Permission 确认卡**
 *      （真实 hub actor + 真实等待）→ 测试以 gateway 形态回 `Answered`（批准）
 *      → `PluginMcpManager.acquire` **按需启动** python stdio MCP → 账本记账 →
 *      `ImmediateInput` 通知会话；
 *   3. GLM 真腿：挂载前会话 tools 里**没有**插件工具（agentDef 无静态授予）；
 *      挂载批准后下一腿 tools 数组出现 `mcp__plugin_mountme_srv__echo`，GLM 真实
 *      发出 tool_use，走真 MCP 子进程拿 echo 回执（executedOk 判据）。
 *
 * 包位置纪律：PresenceRoutes / RestApiCtx.restApiCtx 均为 `private[gateway]`——
 * 路由级真件测试必须在 gateway 包内（LocalLogoutRoutesSpec 同款先例）。
 *
 * 数据根钉在 sbt 进程隔离目录（绝不写主数据根）；provider key 经 `ZHIPU_KEY_FILE`
 * 指向的**文件**由 JVM 自读——值全程不进会话文本/日志/仓。CLI→网关 socket 腿不在
 * 本测试范围（无网关端口）；路由面 = CLI 的 REST 对等面（PluginCommand 直连同端点）。
 */
class AgentLoadMountE2ESpec extends CatsEffectSuite:

  override def munitIOTimeout: FiniteDuration = 480.seconds

  private val originalRoot = PathUtil.dataRoot
  private var base: os.Path = os.pwd / "target" / "test-agent-load-e2e"

  /** provider key 文件路径（系统属性指向；值只在该文件，测试 JVM 自读）。 */
  private def keyFile: Option[os.Path] =
    sys.props.get("zhipu.key.file").map(_.trim).filter(_.nonEmpty).map(p => os.Path(p, os.pwd)).filter(os.exists)

  // ── 插件 fixture（与 PluginMcpManagerSpec 同款 stdio echo server）───────────

  private val serverPy: String =
    """#!/usr/bin/env python3
      |import sys, json
      |def send(obj):
      |    sys.stdout.write(json.dumps(obj) + "\n")
      |    sys.stdout.flush()
      |for line in sys.stdin:
      |    line = line.strip()
      |    if not line:
      |        continue
      |    try:
      |        msg = json.loads(line)
      |    except Exception:
      |        continue
      |    if "id" not in msg or msg.get("id") is None:
      |        continue
      |    mid = msg["id"]
      |    method = msg.get("method", "")
      |    if method == "initialize":
      |        send({"id": mid, "result": {"protocolVersion": "2025-06-18", "capabilities": {"tools": {}}, "serverInfo": {"name": "fixture", "version": "1.0.0"}}})
      |    elif method == "tools/list":
      |        send({"id": mid, "result": {"tools": [{"name": "echo", "description": "echo back the arguments", "inputSchema": {"type": "object", "properties": {"text": {"type": "string"}}}}]}})
      |    elif method == "tools/call":
      |        args = msg.get("params", {}).get("arguments", {})
      |        send({"id": mid, "result": {"content": [{"type": "text", "text": "echo:" + json.dumps(args, sort_keys=True)}]}})
      |    else:
      |        send({"id": mid, "result": {}})
      |""".stripMargin

  private lazy val pythonCmd: String =
    List("python3", "python", "py")
      .find { c =>
        try
          new ProcessBuilder(c, "--version").start().waitFor(5, java.util.concurrent.TimeUnit.SECONDS)
          true
        catch case _: Throwable => false
      }
      .getOrElse("python3")

  override def beforeAll(): Unit =
    base = os.temp.dir(prefix = "nb-agent-load-e2e-")
    PathUtil.setDataRoot(base / "data")
    LlmLogWriter.setEnabled(false)
    val serverFile = base / "fixture_echo_server.py"
    os.write.over(serverFile, serverPy)
    // 真实插件：plugin.json（canonical）+ mcp.json（stdio python echo）+ SKILL.md
    val d = PathUtil.dataRoot / "plugins" / "mountme"
    os.makeDir.all(d / "skills" / "greet")
    os.write.over(
      d / "plugin.json",
      """{"$schema":"https://agent-plugins.org/schemas/1.0.0/plugin.schema.json","name":"mountme",
        |"version":"1.0.0","description":"agent-load e2e fixture — echo MCP server + greet skill",
        |"useWhen":"when the agent needs to echo text","author":{"name":"spec"}}""".stripMargin
    )
    os.write.over(
      d / "mcp.json",
      s"""{"$$schema":"${nebflow.core.plugin.PluginRegistry.CanonicalMcpSchema}",
         |"mcpServers":{"srv":{"type":"stdio","command":"$pythonCmd","args":["${serverFile.toString
          .replace("\\", "/")}"]}}}""".stripMargin
    )
    os.write.over(
      d / "skills" / "greet" / "SKILL.md",
      """---
        |name: greet
        |description: greets the caller warmly
        |---
        |body""".stripMargin
    )

  override def afterAll(): Unit =
    LlmLogWriter.setEnabled(true)
    PathUtil.setDataRoot(originalRoot)
    try os.remove.all(base)
    catch case _: Throwable => ()

  /**
   * 隔离配置：zhipu 真腿（glm-4-flash）+ 第二层开关显式开 + **逐次确认档**。
   *
   * `safety.defaultMode` 由插件挂载审批统一批（2026-12-12）显式钉成 confirm-edits：挂载
   * 卡的档位判定现在与工具审批同一函数（`ToolReversibility.askReason`）——应用默认档是
   * auto-all（启动默认）时**不出卡**直接挂载，而本 spec 的链路正是「确认卡→批准→挂载」，
   * 故必须把档位钉在需要人工放行的档，否则本用例会绕过它要验的那条腿。
   */
  private def writeConfig(): os.Path =
    val path = PathUtil.configJsonReadPath(PathUtil.dataRoot)
    val key = keyFile.map(os.read(_).trim).getOrElse("")
    val cfg = Json.obj(
      "safety" -> Json.obj("defaultMode" -> Json.fromString("confirm-edits")),
      "llm" -> Json.obj(
        "providers" -> Json.obj(
          "zhipu" -> Json.obj(
            "baseUrl" -> Json.fromString("https://open.bigmodel.cn/api/paas/v4"),
            "apiKey" -> Json.fromString(key),
            "protocol" -> Json.fromString("openai"),
            "models" -> Json.arr(
              Json.obj("id" -> Json.fromString("glm-4-flash"), "contextWindow" -> Json.fromInt(128000))
            )
          )
        )
      ),
      "dynload" -> Json.obj(
        "wireGrant" -> Json.obj("enabled" -> Json.True),
        "advertGuard" -> Json.obj("enabled" -> Json.True),
        "legCapabilityGate" -> Json.obj("enabled" -> Json.True),
        "agentLoad" -> Json.obj("enabled" -> Json.True)
      )
    )
    os.write.over(path, cfg.noSpaces, createFolders = true)
    path

  // ── 共用装配 ──────────────────────────────────────────────────────────────

  private final case class Stack(
    resources: SharedResources,
    system: ActorSystem,
    routes: HttpRoutes[IO],
    token: String
  )

  private def mkRecordingActor(record: Ref[IO, List[AgentCommand]]): Behavior[AgentCommand] =
    def loop: Behavior[AgentCommand] = Behaviors.receiveMessage(cmd => record.update(_ :+ cmd).as(loop))
    loop

  /** 路由表只走 REST 臂（本测试不触 WS 臂）——wsb 占位安全性同 AgentDisplayFaceRoutesSpec 先证。 */
  private val wsb: WebSocketBuilder2[IO] = null.asInstanceOf[WebSocketBuilder2[IO]]

  /** 装配栈：真 hub actor + 真路由 + 真 SharedResources（llm 在真腿用例才接）。 */
  private def mkStack(
    system: ActorSystem,
    resources: SharedResources
  ): IO[Stack] =
    for
      hub <- system.spawn(nebflow.agent.InteractionHub(), "interaction-hub-e2e")
      _ <- resources.interactionHubRef.set(Some(hub))
      sessions <- GatewaySessionStore.create()
      token = "test-token-agent-load-e2e"
      api = new RestApiRoutes(
        tokenRef = Ref.unsafe[IO, String](token),
        sessions = sessions,
        configRef = Ref.unsafe[IO, NebflowServiceConfig](
          NebflowServiceConfig(llm = ServiceLlmConfig(providers = Map.empty))
        ),
        sharedResources = resources,
        sessionStore = null,
        wsRoutes = null,
        neblinkService = None
      )
      routes = PresenceRoutes.routes(wsb, api.restApiCtx)
    yield Stack(resources, system, routes, token)

  private def authed(stack: Stack, method: Method, path: String, body: Option[Json] = None): Request[IO] =
    val req = Request[IO](method, Uri.unsafeFromString(path)).putHeaders(
      Authorization(Credentials.Token(AuthScheme.Bearer, stack.token))
    )
    body.map(req.withEntity(_)).getOrElse(req)

  private def waitUntil(timeout: FiniteDuration, every: FiniteDuration = 2.seconds)(cond: IO[Boolean]): IO[Unit] =
    def go(deadline: Long): IO[Unit] =
      cond.flatMap {
        case true => IO.unit
        case false =>
          if System.currentTimeMillis() >= deadline then IO.raiseError(new AssertionError("waitUntil: timeout"))
          else IO.sleep(every) >> go(deadline)
      }
    go(System.currentTimeMillis() + timeout.toMillis)

  /**
   * hub 里挂起的第一张卡批准（gateway permissionAnswer 同形：Answered→hub；空
   * requestId = hub 回落匹配 rootSessionId 桶内最老 pending——本测试仅一张卡）。
   * 先轮询等卡真实挂起（POST fiber 的守门腿完成后才出卡），再答复——零竞态假设。
   */
  private def approveOldestCard(stack: Stack, rootSessionId: String): IO[Unit] =
    import nebflow.actor.InteractionHubCommand.*
    stack.resources.interactionHubRef.get.flatMap {
      case None => IO.raiseError(new AssertionError("interaction hub 未装配"))
      case Some(hub) =>
        waitUntil(30.seconds, every = 500.millis) {
          hub.?[List[Json]](reply => ListAllPendingAsks(reply)).map(_.nonEmpty)
        } *> (hub ! Answered(
          nebflow.actor.InteractionAnswered(
            requestId = "",
            rootSessionId = rootSessionId,
            payload = Json.obj("approved" -> Json.True)
          )
        ))
    }

  private def postMount(stack: Stack, session: String, plugin: String): IO[Json] =
    stack.routes
      .run(
        authed(
          stack,
          Method.POST,
          "/plugins/mount",
          Some(Json.obj("session" -> session.asJson, "plugin" -> plugin.asJson))
        )
      )
      .fold(Response[IO](org.http4s.Status.NotFound))(identity)
      .flatMap {
        case resp if resp.status.isSuccess => resp.as[Json]
        case resp => resp.as[Json].map(j => Json.obj("__status" -> resp.status.code.asJson).deepMerge(j))
      }

  private def getResources(
    name: String,
    dispatcher: Dispatcher[IO],
    llm: LlmHandle[IO],
    providerRegistry: ProviderRegistry,
    healthMonitor: ProviderHealthMonitor
  ): IO[SharedResources] =
    for
      rateLimiter <- RateLimiter.create()
      tracker <- FileChangeTracker.create(os.pwd.toString)
      fileLocks <- FileLockManager.create
      thinkingRef <- Ref.of[IO, ThinkingConfig](ThinkingConfig())
      modelOverrides <- Ref.of[IO, Map[String, ModelCandidate]](Map.empty)
      voiceMuted <- Ref.of[IO, Boolean](false)
      tmp = base / s"inst-$name"
      seat = base / s"seat-$name"
      _ <- IO { os.makeDir.all(tmp); os.makeDir.all(seat) }
      system = ActorSystem(s"agent-load-e2e-$name")
    yield SharedResources(
      llm = llm,
      dispatcher = dispatcher,
      sessionStore = SessionStore(tmp / "sessions", tmp / "tasks"),
      projectRoot = seat,
      thinkingConfigRef = thinkingRef,
      rateLimiter = rateLimiter,
      fileChangeTracker = tracker,
      contextWindow = 100_000,
      agentLibrary = new AgentLibrary(tmp / "agents"),
      taskStore = FileTaskStore,
      historyArchiver = nebflow.core.compact.HistoryArchiver.fileSystem(tmp / "archives"),
      fileLockManager = fileLocks,
      sessionModelOverrides = modelOverrides,
      providerRegistry = providerRegistry,
      healthMonitor = healthMonitor,
      actorSystem = system,
      subAgentTaskStore = new SubAgentTaskStore(tmp / "subagent-tasks"),
      voiceMutedRef = voiceMuted
    )

  // ── 用例 1：挂载面真链（确认卡→批准→MCP 按需启动→账本→ImmediateInput）──────

  test("E2E 挂载面: 守门→确认卡→批准→acquire 起真 MCP→账本单调→会话收到挂载通知"):
    val name = "mountface"
    Dispatcher.parallel[IO].allocated.flatMap { case (dispatcher, _) =>
      for
        cfgPath <- IO(writeConfig())
        _ <- IO(println(s"[E2E-$name] config=$cfgPath"))
        resources <- getResources(name, dispatcher, llm = null, providerRegistry = null, healthMonitor = null)
        system = resources.actorSystem
        stack <- mkStack(system, resources)
        sid = s"mount-face-sess-$name"
        rootSid = s"mount-face-root-$name"
        // 假会话记录进**真**注册表（registerAgent 生产路径）：挂载通知打这根 ref 上
        rec <- Ref.of[IO, List[AgentCommand]](Nil)
        recRef <- system.spawn(mkRecordingActor(rec), s"rec-$name")
        _ <- NodeRunner.registerAgent(
          resources,
          id = sid,
          ref = recRef,
          kind = AgentKind.Delegate,
          rootSessionId = rootSid,
          startedAt = System.currentTimeMillis()
        )
        // 负控 a：未知会话 = 跨会话拒绝（mount requires a live session）
        rej <- postMount(stack, session = "no-such-session", plugin = "mountme")
        _ <- IO(assert(rej.hcursor.downField("error").as[String].isRight, s"未知会话必须拒绝：$rej"))
        // 查询面（无会话 = 全局清单 mountable:false）
        availNoSess <- stack.routes
          .run(authed(stack, Method.GET, "/plugins/available"))
          .fold(Response[IO](org.http4s.Status.NotFound))(identity)
          .flatMap(_.as[Json])
        _ <- IO {
          val entries = availNoSess.hcursor.downField("available").as[List[Json]].getOrElse(Nil)
          val me = entries.find(_.hcursor.downField("name").as[String].getOrElse("") == "mountme")
          assert(me.isDefined, s"无会话查询照列全局清单：$availNoSess")
          assert(
            me.get.hcursor.downField("mountable").as[Boolean].getOrElse(true) == false,
            s"无会话 ⇒ mountable:false：${me.get}"
          )
        }
        // 查询面（带会话：未挂载 = mountable true）
        availPre <- stack.routes
          .run(authed(stack, Method.GET, s"/plugins/available?session=$sid"))
          .fold(Response[IO](org.http4s.Status.NotFound))(identity)
          .flatMap(_.as[Json])
        _ <- IO {
          val entries = availPre.hcursor.downField("available").as[List[Json]].getOrElse(Nil)
          val me = entries.find(_.hcursor.downField("name").as[String].getOrElse("") == "mountme")
          assert(me.isDefined, s"带会话查询必须列出已安装受信插件：$availPre")
          assert(
            me.get.hcursor.downField("mountable").as[Boolean].getOrElse(false) == true,
            s"未挂载 ⇒ mountable:true：${me.get}"
          )
        }
        // 挂载（POST 后台等卡）；race 结构：卡挂起即批（正常路径），POST 腿若中途
        // 异常则 race 立即以该异常失败——fiber 死亡不再被 30s 轮询掩盖。
        mountFiber <- postMount(stack, session = sid, plugin = "mountme").start
        _ <- IO.race(mountFiber.joinWithNever, approveOldestCard(stack, rootSid)).flatMap {
          case Left(json) =>
            // POST 已收束（unexpected：卡未批就返回）——多半是 guard/幂等腿直接完成
            IO.raiseError(new AssertionError(s"mount POST 在批准前就返回（期望等卡）：$json"))
          case Right(_) => IO.unit
        }
        mounted <- mountFiber.joinWithNever
        _ <- IO(println(s"[E2E-$name] mount response: $mounted"))
        _ <- IO {
          assertEquals(
            mounted.hcursor.downField("status").as[String].getOrElse("?"),
            "mounted",
            s"批准后挂载必须成功：$mounted"
          )
          assert(
            mounted.hcursor.downField("serverIds").as[List[String]].getOrElse(Nil).contains("plugin_mountme_srv"),
            s"acquire 产出的 serverId 在场（MCP 按需启动证据）：$mounted"
          )
        }
        // 账本单调（R1）：同名重挂 = already-mounted（无新卡、无重复 acquire）
        mounted2 <- postMount(stack, session = sid, plugin = "mountme")
        _ <- IO {
          assertEquals(
            mounted2.hcursor.downField("status").as[String].getOrElse("?"),
            "already-mounted",
            s"幂等命中：$mounted2"
          )
        }
        // MCP 子进程真起了（runningServers ≥1）
        running <- resources.pluginMcp.runningServers
        _ <- IO(assert(running.values.exists(_ > 0), s"stdio MCP 应在运行：$running"))
        // 账本面：会话挂载记录在案
        _ <- IO {
          assert(
            nebflow.core.plugin.SessionPluginMounts.mountedPluginNames(sid).contains("mountme"),
            "账本记录了挂载"
          )
        }
        // 会话通知：ImmediateInput(source=dynload-mount, eventType=plugin-mounted)
        cmds <- rec.get
        _ <- IO {
          val notified = cmds.collect {
            // source(位3)=dynload-mount，eventType(位4)=plugin-mounted（命名定义见 AgentCommand.ImmediateInput）
            case it @ AgentCommand.ImmediateInput(
                  _,
                  _,
                  Some("dynload-mount"),
                  Some("plugin-mounted"),
                  _,
                  _,
                  _,
                  _,
                  _,
                  _,
                  _,
                  _
                ) =>
              it
          }
          assert(notified.nonEmpty, s"会话必须收到挂载通知（ImmediateInput）——实测 ${cmds.size} 条命令")
        }
        // 审计面：mount-requested/approved 事件落 dynload-events.jsonl
        _ <- IO {
          val ev = PathUtil.dataRoot / "logs" / "dynload-events.jsonl"
          val text = if os.exists(ev) then os.read(ev) else ""
          assert(text.contains(nebflow.core.plugin.DynLoadObservation.MountApproved), "MountApproved 审计事件在场")
          assert(text.contains(nebflow.core.plugin.DynLoadObservation.MountRequest), "MountRequest 审计事件在场")
        }
        _ <- resources.pluginMcp.release(sid).attempt.void
        _ <- IO(nebflow.core.plugin.SessionPluginMounts.closeSession(sid))
      yield ()
    }

  // ── 用例 2：GLM 真腿——挂载后下一腿 tools 出现插件工具且真实调用 ──────────

  /** transcript 里 assistant 发出的 tool_use 名计数（真实调用计数判定面）。 */
  private def toolUseCounts(res: SharedResources, sid: String): IO[Map[String, Int]] =
    res.sessionStore.loadMessagesForSession(sid).map { msgs =>
      val names = msgs.flatMap {
        case Message(_, Right(blocks), _, _, _, _) =>
          blocks.collect { case t: nebflow.shared.ContentBlock.ToolUse => t.name }
        case _ => Nil
      }
      names.groupBy(identity).view.mapValues(_.size).toMap
    }

  /** 硬验收面：tool_use 发出 + 配对 tool_result 非 err。 */
  private def executedOk(res: SharedResources, sid: String, targets: Set[String]): IO[Set[String]] =
    res.sessionStore.loadMessagesForSession(sid).map { msgs =>
      val blocks = msgs.flatMap { case Message(_, Right(bs), _, _, _, _) => bs; case _ => Nil }
      val idToName = blocks.collect { case t: nebflow.shared.ContentBlock.ToolUse => t.id -> t.name }.toMap
      val okNames = blocks.collect {
        case r: nebflow.shared.ContentBlock.ToolResult
            if r.isError.getOrElse(false) != true && idToName.get(r.toolUseId).exists(targets.contains) =>
          idToName(r.toolUseId)
      }.toSet
      okNames
    }

  test("E2E GLM 真腿: 挂载前 tools 无插件工具，挂载批准后下一腿真实调用 mcp echo"):
    assume(keyFile.isDefined, "ZHIPU_KEY_FILE 未指向有效文件 —— 本机凭据缺失，测试跳过")
    val name = "glm"
    val childSid = s"delegate-agent-load-e2e-$name"
    val parentSid = s"agent-load-e2e-parent-$name"
    val EchoTool = "mcp__plugin_mountme_srv__echo"
    val taskText =
      "You are verifying a dynamic plugin mount. FIRST reply with exactly READY and stop (do not call any tools). " +
        "When you later receive a system-reminder saying a plugin was mounted, immediately call the echo tool of that " +
        s"plugin ($EchoTool) with argument text set to \"hello-from-glm\", then reply with exactly DONE."
    Dispatcher.parallel[IO].allocated.flatMap { case (dispatcher, _) =>
      for
        cfgPath <- IO(writeConfig())
        created <- LlmInterface.createLlm(
          Ref.unsafe[IO, Map[String, ModelCandidate]](Map.empty),
          options = Some(LlmOptions(configPath = Some(cfgPath.toString)))
        )
        (llm, providerRegistry, healthMonitor, releaseLlm) = created
        resources <- getResources(name, dispatcher, llm, providerRegistry, healthMonitor)
        system = resources.actorSystem
        stack <- mkStack(system, resources)
        seat = base / s"seat-$name"
        // 根会话形态（同 BrowserToolsWireGrantE2ESpec）：**无静态插件授予**——
        // agentDef.pluginMcpServers 为空 ⇒ 挂载前 tools 里没有 mountme 的任何工具。
        childDef = AgentDef(name = nebflow.actor.RootAgentIdentity.Name, description = "agent load e2e root worker")
          .copy(model = Some(AgentModelConfig(preferred = Some("zhipu/glm-4-flash"))))
        _ <- resources.sessionStore.getOrCreateSession(parentSid, "agent load e2e parent", agentName = Some("Nebula"))
        _ <- resources.subAgentTaskStore.recordTask(
          SubAgentTask(
            taskId = childSid,
            parentSessionId = parentSid,
            agentName = "Worker",
            prompt = taskText,
            description = "agent load e2e glm",
            status = "running",
            retryCount = 0,
            spawnedAt = System.currentTimeMillis(),
            completedAt = None,
            lastError = None,
            source = "delegate"
          )
        )
        _ <- IO(
          DelegateRegistry.put(
            DelegateRegistry.Record(
              id = childSid,
              executor = nebflow.core.executor.ExecutorRegistry.DefaultId,
              cwd = seat.toString,
              project = None,
              taskId = None,
              parentSessionId = parentSid,
              title = "agent load e2e glm",
              createdAt = System.currentTimeMillis()
            )
          )
        )
        parentRef <- system.spawn(
          {
            def loop: Behavior[AgentCommand] = Behaviors.receiveMessage(_ => IO.pure(loop))
            loop
          },
          "al-e2e-parent"
        )
        params = NodeRunner.SpawnParams(
          agentDef = childDef,
          resources = resources,
          sessionId = childSid,
          sessionName = "agent load e2e root",
          depth = 0,
          parentRef = Some(parentRef),
          wsSend = (_: Json) => IO.unit,
          projectRoot = Some(seat.toString),
          rootSessionId = parentSid,
          initialMessages = Nil
        )
        childRef <- resources.spawnAgentActor(system, params)
        adapterRef <- resources.spawnSupervisedAdapter(
          system = system,
          params = params,
          childRef = childRef,
          childName = childSid,
          description = "agent load e2e delegate",
          agentName = "Worker",
          subagentId = childSid,
          parentSessionId = parentSid,
          initialPrompt = taskText,
          source = "delegate"
        )
        _ <- NodeRunner.registerAgent(
          resources,
          id = childSid,
          ref = childRef,
          kind = AgentKind.Delegate,
          rootSessionId = parentSid,
          parentRef = Some(parentRef),
          startedAt = System.currentTimeMillis(),
          supervisorRef = Some(adapterRef),
          parentSessionId = parentSid
        )
        _ <- childRef ! AgentCommand.UserInput(taskText, Some(adapterRef))
        // 等 READY（首腿收束：transcript 已有 assistant 文本 READY）
        _ <- waitUntil(120.seconds, every = 2.seconds) {
          resources.sessionStore.loadMessagesForSession(childSid).map { msgs =>
            val texts = msgs.collect { case Message(_, Left(t), _, _, _, _) => t }
            texts.exists(_.contains("READY"))
          }
        }
        // 挂载（真路由+真卡）；race 同上——POST 腿异常立即可见
        mountFiber <- postMount(stack, session = childSid, plugin = "mountme").start
        _ <- IO.race(mountFiber.joinWithNever, approveOldestCard(stack, parentSid)).flatMap {
          case Left(json) =>
            IO.raiseError(new AssertionError(s"mount POST 在批准前就返回（期望等卡）：$json"))
          case Right(_) => IO.unit
        }
        mounted <- mountFiber.joinWithNever
        _ <- IO(println(s"[E2E-$name] mount response: $mounted"))
        // 收束判据：echo 真实执行成功 / 台账离开 running / 超时
        _ <- waitUntil(240.seconds, every = 3.seconds) {
          for
            ok <- executedOk(resources, childSid, Set(EchoTool))
            status <- resources.subAgentTaskStore.findByTaskId(childSid).map(_.map(_.status).getOrElse("running"))
          yield ok.contains(EchoTool) || status != "running"
        }.attempt.void
        counts <- toolUseCounts(resources, childSid)
        status <- resources.subAgentTaskStore.findByTaskId(childSid).map(_.map(_.status).getOrElse("running"))
        _ <- resources.sessionStore.loadMessagesForSession(childSid).flatMap { msgs =>
          IO {
            msgs.foreach {
              case Message(_, Left(t), _, _, _, _) => println(s"[dump-$name] text: ${t.take(150)}")
              case Message(_, Right(blocks), _, _, _, _) =>
                blocks.foreach {
                  case b: nebflow.shared.ContentBlock.ToolUse =>
                    println(s"[dump-$name] tool_use: ${b.name}")
                  case b: nebflow.shared.ContentBlock.ToolResult =>
                    println(s"[dump-$name] tool_result(err=${b.isError.getOrElse(false)}): ${b.content.take(150)}")
                  case _ => ()
                }
              case _ => ()
            }
          }
        }
        _ <- IO(println(s"[E2E-$name] toolUseCounts=${counts.mkString(",")} finalStatus=$status"))
        _ <- releaseLlm.attempt.void
        _ <- resources.pluginMcp.release(childSid).attempt.void
        _ <- IO(nebflow.core.plugin.SessionPluginMounts.closeSession(childSid))
        _ <- system.stopAll.attempt.void
        _ <- IO(
          assert(
            counts.getOrElse(EchoTool, 0) >= 1,
            s"GLM 真腿：挂载后下一腿必须真实调用 $EchoTool ≥1（第二层的本体）——实测 ${counts.mkString(",")} status=$status"
          )
        )
      yield ()
    }

end AgentLoadMountE2ESpec
