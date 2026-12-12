package nebflow.gateway

import cats.effect.std.Dispatcher
import cats.effect.{IO, Ref}
import io.circe.Json
import io.circe.syntax.*
import munit.CatsEffectSuite
import nebflow.actor.{ActorSystem, AgentCommand, AgentKind, Behavior, Behaviors}
import nebflow.agent.{AgentLibrary, SharedResources, SubAgentTaskStore}
import nebflow.core.node.NodeRunner
import nebflow.core.task.FileTaskStore
import nebflow.core.tools.FileLockManager
import nebflow.core.{FileChangeTracker, LlmLogWriter, RateLimiter, SessionStore}
import nebflow.core.delegate.DelegateRegistry
import nebflow.llm.{ModelCandidate, ProviderHealthMonitor, ProviderRegistry}
import nebflow.shared.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.headers.Authorization
import org.http4s.server.websocket.WebSocketBuilder2
import org.http4s.{AuthScheme, Credentials, HttpRoutes, Method, Request, Response, Status, Uri}

import scala.concurrent.duration.*

/**
 * 2026-12-12 插件挂载审批统一批（作者令：「这个插件加载改为跟权限卡一样，如果全部放行
 * 之后，就应该不弹卡，然后处理逻辑也要和权限卡保持一致，包括超时等」）。
 *
 * 本 spec 钉的就是**这一条**：`stand plugin mount`（`POST /plugins/mount`）的审批面
 * 必须与标准工具权限卡同一套机制，逐条可验收：
 *   ① 全部放行档（auto-all）⇒ **零卡帧、零槽位**，直接挂载完成（改前：无条件出卡）；
 *   ② 非全部放行档（confirm-edits / auto-edits）⇒ 出**标准权限卡帧**（与
 *      `PermissionCardDetail.frame` 同形：type=askPermission / toolName / dangerLevel /
 *      safetyMode / permDetail，理由闸出自 `ToolReversibility`）；
 *   ③ 卡上「拒绝」⇒ 账本零写入 + 标准拒绝文案；
 *   ④ 等待超时与标准权限卡同一机制（`NEBFLOW_PERMISSION_WAIT_TIMEOUT_SEC` 同源读点 +
 *      `TimeoutRequest` 撤卡：**槽位保留**而非 `CloseRequest` 销毁），且迟到「允许」
 *      仍生效（后台补挂）——改前超时发 CloseRequest，卡凭空消失。
 *
 * 真件装配（无 mock）：真 InteractionHub actor + 真路由（`PresenceRoutes.routes`
 * 与 CLI 同一个 `POST /plugins/mount` 端点）+ 真注册表里的真插件目录。
 * 数据根钉在 sbt 进程隔离目录，绝不写主数据根。
 */
class PluginMountPermissionUnifySpec extends CatsEffectSuite:

  override def munitIOTimeout: FiniteDuration = 240.seconds

  private val originalRoot = PathUtil.dataRoot
  private var base: os.Path = os.pwd / "target" / "test-plugin-mount-perm-unify"
  private val TimeoutProp = "nebflow.permission.wait.timeoutSec"

  private val PluginName = "permfix"
  private val wsb: WebSocketBuilder2[IO] = null.asInstanceOf[WebSocketBuilder2[IO]]

  override def beforeAll(): Unit =
    base = os.temp.dir(prefix = "nb-plugin-mount-perm-unify-")
    PathUtil.setDataRoot(base / "data")
    LlmLogWriter.setEnabled(false)
    // 真插件：canonical plugin.json + 一个 SKILL.md（无 MCP server ⇒ acquire 走
    // 「engineIds/Nil」腿，不依赖 python 子进程 ⇒ 本 spec 判定面纯审批逻辑）。
    val d = PathUtil.dataRoot / "plugins" / PluginName
    os.makeDir.all(d / "skills" / "brief")
    os.write.over(
      d / "plugin.json",
      s"""{"$$schema":"https://agent-plugins.org/schemas/1.0.0/plugin.schema.json","name":"$PluginName",
         |"version":"1.0.0","description":"plugin mount permission unify fixture",
         |"useWhen":"when the spec exercises the mount approval path","author":{"name":"spec"}}""".stripMargin
    )
    os.write.over(
      d / "skills" / "brief" / "SKILL.md",
      """---
        |name: brief
        |description: a tiny skill so the mount has a visible capability
        |---
        |body""".stripMargin
    )

  override def afterAll(): Unit =
    sys.props.remove(TimeoutProp)
    LlmLogWriter.setEnabled(true)
    PathUtil.setDataRoot(originalRoot)
    try os.remove.all(base)
    catch case _: Throwable => ()

  /** 隔离配置：第二层开关显式开 + 指定全局档位（`safety.defaultMode`，热读）。 */
  private def writeConfig(safetyMode: String): Unit =
    val path = PathUtil.configJsonReadPath(PathUtil.dataRoot)
    val cfg = Json.obj(
      "safety" -> Json.obj("defaultMode" -> Json.fromString(safetyMode)),
      "dynload" -> Json.obj(
        "wireGrant" -> Json.obj("enabled" -> Json.True),
        "advertGuard" -> Json.obj("enabled" -> Json.True),
        "legCapabilityGate" -> Json.obj("enabled" -> Json.True),
        "agentLoad" -> Json.obj("enabled" -> Json.True)
      )
    )
    os.write.over(path, cfg.noSpaces, createFolders = true)

  private final case class Stack(
    resources: SharedResources,
    frames: Ref[IO, List[Json]],
    routes: HttpRoutes[IO],
    token: String
  )

  private def mkRecordingActor(record: Ref[IO, List[AgentCommand]]): Behavior[AgentCommand] =
    def loop: Behavior[AgentCommand] = Behaviors.receiveMessage(cmd => record.update(_ :+ cmd).as(loop))
    loop

  private def getResources(name: String, dispatcher: Dispatcher[IO]): IO[SharedResources] =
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
      system = ActorSystem(s"plugin-mount-perm-unify-$name")
    yield SharedResources(
      llm = null,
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
      // 本 spec 不触 LLM 腿（与 AgentLoadMountE2ESpec 的非真腿用例同款装配）。
      providerRegistry = null,
      healthMonitor = null,
      actorSystem = system,
      subAgentTaskStore = new SubAgentTaskStore(tmp / "subagent-tasks"),
      voiceMutedRef = voiceMuted
    )

  /** 装配栈：真 hub actor（卡帧落到本 spec 的录制 wsSend）+ 真 REST 路由。 */
  private def mkStack(
    name: String,
    dispatcher: Dispatcher[IO]
  ): IO[Stack] =
    for
      resources <- getResources(name, dispatcher)
      frames <- Ref.of[IO, List[Json]](Nil)
      hub <- resources.actorSystem.spawn(nebflow.agent.InteractionHub(), s"interaction-hub-$name")
      _ <- resources.interactionHubRef.set(Some(hub))
      sessions <- GatewaySessionStore.create()
      token = s"test-token-$name"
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
    yield Stack(resources, frames, routes, token)

  /** 会话注册（生产路径 `NodeRunner.registerAgent`）+ 根窗口 wsSend 录制（hub `RegisterRoot`）。 */
  private def registerSession(stack: Stack, sid: String, rootSid: String): IO[Unit] =
    val sessionSuffix = sid.takeRight(12)
    for
      rec <- Ref.of[IO, List[AgentCommand]](Nil)
      ref <- stack.resources.actorSystem.spawn(mkRecordingActor(rec), s"rec-$sessionSuffix")
      _ <- NodeRunner.registerAgent(
        stack.resources,
        id = sid,
        ref = ref,
        kind = AgentKind.Delegate,
        rootSessionId = rootSid,
        startedAt = System.currentTimeMillis()
      )
      hub <- stack.resources.interactionHubRef.get
      _ <- hub.fold(IO.raiseError[Unit](new AssertionError("interaction hub 未装配"))) { h =>
        (h ! nebflow.actor.InteractionHubCommand.RegisterRoot(rootSid, j => stack.frames.update(_ :+ j))).void
      }
    yield ()

  private def postMount(stack: Stack, session: String, plugin: String): IO[Json] =
    val req = Request[IO](Method.POST, Uri.unsafeFromString("/plugins/mount"))
      .putHeaders(Authorization(Credentials.Token(AuthScheme.Bearer, stack.token)))
      .withEntity(Json.obj("session" -> session.asJson, "plugin" -> plugin.asJson))
    stack.routes
      .run(req)
      .fold(Response[IO](Status.NotFound))(identity)
      .flatMap { resp =>
        val code = resp.status.code.asJson
        resp.as[Json].map(j => Json.obj("__status" -> code).deepMerge(j))
      }

  private def waitUntil(timeout: FiniteDuration, every: FiniteDuration = 100.millis)(cond: IO[Boolean]): IO[Unit] =
    def go(deadline: Long): IO[Unit] =
      cond.flatMap {
        case true => IO.unit
        case false =>
          if System.currentTimeMillis() >= deadline then IO.raiseError(new AssertionError("waitUntil: timeout"))
          else IO.sleep(every) >> go(deadline)
      }
    go(System.currentTimeMillis() + timeout.toMillis)

  private def cardFrames(stack: Stack): IO[List[Json]] =
    stack.frames.get.map(_.filter(_.hcursor.downField("type").as[String].toOption.contains("askPermission")))

  private def awaitCard(stack: Stack): IO[Json] =
    waitUntil(30.seconds)(cardFrames(stack).map(_.nonEmpty)) *> cardFrames(stack).map(_.last)

  private def pendingCards(stack: Stack): IO[List[Json]] =
    stack.resources.interactionHubRef.get.flatMap {
      case None => IO.pure(Nil)
      case Some(hub) =>
        hub.?[List[Json]](reply => nebflow.actor.InteractionHubCommand.ListAllPendingAsks(reply))
    }

  /** 作答（gateway `permissionAnswer` 的同一个 hub 入口：`Answered`，按 requestId 精确）。 */
  private def answer(stack: Stack, requestId: String, rootSid: String, approved: Boolean): IO[Unit] =
    stack.resources.interactionHubRef.get.flatMap {
      case None => IO.raiseError(new AssertionError("interaction hub 未装配"))
      case Some(hub) =>
        (hub ! nebflow.actor.InteractionHubCommand.Answered(
          nebflow.actor.InteractionAnswered(
            requestId = requestId,
            rootSessionId = rootSid,
            payload = Json.obj("approved" -> approved.asJson)
          )
        )).void
    }

  private def field(j: Json, key: String): String =
    j.hcursor.downField(key).as[String].getOrElse("")

  /** `postMount` 合并进来的 HTTP 状态码（数字，不能用字符串读点）。 */
  private def code(resp: Json): Int =
    resp.hcursor.downField("__status").as[Int].getOrElse(-1)

  private def nestedField(j: Json, path: List[String]): String =
    path.foldLeft(j.hcursor: io.circe.ACursor)((c, k) => c.downField(k)).focus.flatMap(_.asString).getOrElse("")

  private def closeSession(stack: Stack, sid: String): IO[Unit] =
    stack.resources.pluginMcp.release(sid).attempt.void *> IO(
      nebflow.core.plugin.SessionPluginMounts.closeSession(sid)
    )

  // ── ① 全部放行档：不弹卡，直接挂载 ────────────────────────────────────────

  test("全部放行档（auto-all）：插件挂载零卡帧、零槽位，直接完成挂载"):
    Dispatcher.parallel[IO].allocated.flatMap { case (dispatcher, _) =>
      val name = "autoall"
      for
        stack <- mkStack(name, dispatcher)
        sid = s"mount-perm-sess-$name"
        rootSid = s"mount-perm-root-$name"
        _ <- registerSession(stack, sid, rootSid)
        _ <- IO(writeConfig("auto-all"))
        resp <- postMount(stack, sid, PluginName)
        _ <- IO(println(s"[unify-$name] mount response: $resp"))
        _ <- IO {
          assertEquals(code(resp), 200, s"全部放行档必须直接挂载成功：$resp")
          assertEquals(field(resp, "status"), "mounted", s"全部放行档必须直接挂载成功：$resp")
          assert(field(resp, "approval").startsWith("auto-all"), s"审计可归因：本次未弹卡：$resp")
        }
        // 硬判据：hug 里一帧 askPermission 都没有（改前此处恒有卡），也没有残留槽位。
        cards <- cardFrames(stack)
        _ <- IO(assert(cards.isEmpty, s"全部放行档绝不出卡：$cards"))
        pending <- pendingCards(stack)
        _ <- IO(assert(pending.isEmpty, s"全部放行档绝不留槽位：$pending"))
        _ <- IO(
          assert(
            nebflow.core.plugin.SessionPluginMounts.mountedPluginNames(sid).contains(PluginName),
            "账本必须记录了这次免卡挂载"
          )
        )
        _ <- closeSession(stack, sid)
      yield ()
    }

  // ── ② 非全部放行档：标准权限卡（帧形状与工具审批卡同源）──────────────────

  test("非全部放行档（confirm-edits）：出标准权限卡帧（判定/帧形状与工具审批卡同源），允许后挂载"):
    Dispatcher.parallel[IO].allocated.flatMap { case (dispatcher, _) =>
      val name = "confirmedits"
      for
        stack <- mkStack(name, dispatcher)
        sid = s"mount-perm-sess-$name"
        rootSid = s"mount-perm-root-$name"
        _ <- registerSession(stack, sid, rootSid)
        _ <- IO(writeConfig("confirm-edits"))
        fiber <- postMount(stack, sid, PluginName).start
        card <- awaitCard(stack)
        _ <- IO(println(s"[unify-$name] card: $card"))
        _ <- IO {
          assertEquals(field(card, "toolName"), "stand plugin mount", s"卡面工具名：$card")
          assertEquals(field(card, "safetyMode"), "confirm-edits", s"卡面档位 = 有效档：$card")
          assertEquals(
            card.hcursor.downField("dangerLevel").as[Int].toOption,
            Some(1),
            s"dangerLevel 同源 levelOf（与标准工具卡同一投影）：$card"
          )
          assertEquals(field(card, "sessionId"), rootSid, s"卡面渲染在 root 桶：$card")
          // 理由闸 = ToolReversibility 的伪工具判定（不再是 PresenceRoutes 自造的闸名）。
          assertEquals(
            nestedField(card, List("permDetail", "reason", "gate")),
            "ToolReversibility.always-confirm",
            s"$card"
          )
          assertEquals(
            nestedField(card, List("permDetail", "reason", "ruleId")),
            "tool.session-action-needs-confirm",
            s"$card"
          )
          assertEquals(nestedField(card, List("permDetail", "reason", "safetyMode")), "confirm-edits", s"$card")
          assert(
            nestedField(card, List("permDetail", "reason", "label")).contains(PluginName),
            s"人话理由必须点名插件：$card"
          )
        }
        rid = field(card, "requestId")
        _ <- IO(assert(rid.startsWith("perm-"), s"requestId 走标准权限生成器：$rid"))
        _ <- answer(stack, rid, rootSid, approved = true)
        resp <- fiber.joinWithNever
        _ <- IO(println(s"[unify-$name] mount response: $resp"))
        _ <- IO {
          assertEquals(field(resp, "status"), "mounted", s"人工放行后必须挂载：$resp")
          assert(
            nebflow.core.plugin.SessionPluginMounts.mountedPluginNames(sid).contains(PluginName),
            "账本记录"
          )
        }
        _ <- closeSession(stack, sid)
      yield ()
    }

  // ── ③ 拒绝：账本零写入（fail-closed）+ 标准拒绝文案 ───────────────────────

  test("非全部放行档（auto-edits）：卡上拒绝 ⇒ 账本零写入 + 标准拒绝文案"):
    Dispatcher.parallel[IO].allocated.flatMap { case (dispatcher, _) =>
      val name = "denied"
      for
        stack <- mkStack(name, dispatcher)
        sid = s"mount-perm-sess-$name"
        rootSid = s"mount-perm-root-$name"
        _ <- registerSession(stack, sid, rootSid)
        _ <- IO(writeConfig("auto-edits"))
        fiber <- postMount(stack, sid, PluginName).start
        card <- awaitCard(stack)
        _ <- IO(assertEquals(field(card, "safetyMode"), "auto-edits", s"$card"))
        _ <- answer(stack, field(card, "requestId"), rootSid, approved = false)
        resp <- fiber.joinWithNever
        _ <- IO(println(s"[unify-$name] denied response: $resp"))
        _ <- IO {
          assertEquals(code(resp), 400, s"拒绝必须失败关闭：$resp")
          assert(
            field(resp, "error").startsWith("Permission denied by user"),
            s"拒绝文案与标准工具卡同源（AgentCore.denialMessage）：$resp"
          )
          assert(
            !nebflow.core.plugin.SessionPluginMounts.mountedPluginNames(sid).contains(PluginName),
            "拒绝 ⇒ 账本零写入"
          )
        }
        _ <- closeSession(stack, sid)
      yield ()
    }

  // ── ④ 超时：与标准权限卡同一机制（TimeoutRequest 槽位保留 + 迟到放行仍生效）──

  test("等待超时：与标准权限卡同一超时读点 + TimeoutRequest（槽位保留），迟到允许仍补挂"):
    Dispatcher.parallel[IO].allocated.flatMap { case (dispatcher, _) =>
      val name = "timeout"
      for
        stack <- mkStack(name, dispatcher)
        sid = s"mount-perm-sess-$name"
        rootSid = s"mount-perm-root-$name"
        _ <- registerSession(stack, sid, rootSid)
        _ <- IO(writeConfig("auto-edits"))
        // 与标准权限卡同一个读点（AgentCore.permissionWaitTimeoutMs）：进程内压到 1s。
        _ <- IO(sys.props.update(TimeoutProp, "1"))
        started = System.currentTimeMillis()
        resp <- postMount(stack, sid, PluginName)
        elapsed = System.currentTimeMillis() - started
        // 本用例只需要把「等待窗口」压到 1s：读到即撤，避免影响同 JVM 的其它 suite。
        _ <- IO(sys.props.remove(TimeoutProp))
        _ <- IO(println(s"[unify-$name] timeout response (${elapsed}ms): $resp"))
        _ <- IO {
          assertEquals(code(resp), 400, s"超时 = 失败关闭：$resp")
          val err = field(resp, "error")
          assert(err.contains("NEBFLOW_PERMISSION_WAIT_TIMEOUT_SEC"), s"超时结论必须给调参入口（标准文案）：$resp")
          assert(err.contains("权限等待超时"), s"超时结论必须复用标准文案：$resp")
          assert(err.contains("卡片保留"), s"超时结论必须写明卡片保留（迟到答复有效）：$resp")
          assert(elapsed < 30_000, s"超时读取的是 permissionWaitTimeoutMs（1s），不是任何私房时长：${elapsed}ms")
          assert(
            !nebflow.core.plugin.SessionPluginMounts.mountedPluginNames(sid).contains(PluginName),
            "超时 ⇒ 本次账本零写入"
          )
        }
        // 硬判据：槽位**保留**（TimeoutRequest）而非被 CloseRequest 销毁——这是与标准
        // 权限卡同一条超时语义，改前插件卡走 CloseRequest，卡在超时瞬间消失。
        card <- awaitCard(stack)
        rid = field(card, "requestId")
        _ <- waitUntil(10.seconds)(pendingCards(stack).map(_.exists(p => field(p, "requestId") == rid)))
        pending <- pendingCards(stack)
        _ <- IO {
          val mine = pending.find(p => field(p, "requestId") == rid).getOrElse(fail(s"槽位必须保留：$pending"))
          assert(
            mine.hcursor.downField("timedOut").as[Boolean].toOption.contains(true),
            s"槽位必须被标记 timedOut（TimeoutRequest）：$mine"
          )
        }
        // 迟到「允许」仍生效：后台腿补做挂载并通知会话（标准卡「迟到答复照常生效」同款）。
        _ <- answer(stack, rid, rootSid, approved = true)
        _ <- waitUntil(30.seconds)(
          IO(
            nebflow.core.plugin.SessionPluginMounts.mountedPluginNames(sid).contains(PluginName)
          )
        )
        _ <- IO(println(s"[unify-$name] late approval mounted the plugin"))
        _ <- closeSession(stack, sid)
      yield ()
    }

end PluginMountPermissionUnifySpec
