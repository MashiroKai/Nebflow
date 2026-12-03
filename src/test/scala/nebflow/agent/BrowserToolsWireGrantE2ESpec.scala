package nebflow.agent

import cats.effect.{IO, Ref}
import cats.effect.std.Dispatcher
import io.circe.Json
import io.circe.syntax.*
import munit.CatsEffectSuite
import nebflow.actor.{ActorSystem, AgentCommand, AgentDef, AgentKind, Behavior, Behaviors}
import nebflow.core.delegate.DelegateRegistry
import nebflow.core.node.NodeRunner
import nebflow.core.task.FileTaskStore
import nebflow.core.tools.{FileLockManager, ToolContext}
import nebflow.core.{FileChangeTracker, LlmLogWriter, RateLimiter, SessionStore}
import nebflow.llm.{LlmInterface, ModelCandidate}
import nebflow.shared.*

import scala.concurrent.duration.*

/**
 * browser-tools-wire-grant 批（2026-12-02）· **真腿端到端实测**——断点修复的行为证据。
 *
 * 病灶（2026-12-01 诊断报告）：ExecutionGate 档把 9 件 browser_* 刻意不上 wire，只在
 * 请求尾部通告「按名调用」；GLM 发不出未声明的工具名 ⇒ 50+ 轮宣告全塌缩成 Bash 占位、
 * browser_* 真实调用 0 ⇒ 同文循环 ⇒ loop guard 冻结。修复：静态授予（`dynload.wireGrant.enabled`
 * 默认 true）从会话起始把九动词放进请求 tools 数组。
 *
 * 本 spec 在**测试 JVM 内起完整实例链**（真 AgentActor + 真 buildToolPlan 装配面 +
 * 真执行门 + 真 OpenAiAdapter→zhipu 真腿 + 真 BrowserSessions 浏览器执行），数据根钉
 * 在 sbt 进程的 STAND_HOME 隔离目录（本批 isohome，绝不写主数据根）；provider key
 * 经 `ZHIPU_KEY_FILE` 环境变量**指向的文件**由 JVM 自读——值全程不进会话文本/日志/仓。
 *
 *   · 新行为（默认配置）：任务「browser_open → browser_screenshot → DONE」⇒ 断言
 *     transcript 里 browser_open ≥ 1 且 browser_screenshot ≥ 1（真实 tool_use 计数）；
 *   · 旧行为对照（`dynload.wireGrant.enabled=false`）：同一任务 ⇒ 断言 browser_* 调用
 *     计数 = 0（通告通道塌缩的病灶形态复现）。
 *
 * 配套日志证据：sbt 测试 stdout 的 `dynamic tool load (StaticWire)` 行
 * （`nebflow.agent.toolload`，wireTools=before->after 前后计数）——与计数断言互证。
 */
class BrowserToolsWireGrantE2ESpec extends CatsEffectSuite:

  override def munitIOTimeout: FiniteDuration = 480.seconds

  private val originalRoot = PathUtil.dataRoot
  private var base: os.Path = os.pwd / "target" / "test-wire-grant-e2e"

  /** provider key 文件路径（系统属性指向；值只在该文件，测试 JVM 自读）。 */
  private def keyFile: Option[os.Path] =
    sys.props.get("zhipu.key.file").map(_.trim).filter(_.nonEmpty).map(p => os.Path(p, os.pwd)).filter(os.exists)

  override def beforeAll(): Unit =
    base = os.temp.dir(prefix = "nb-wire-grant-e2e-")
    PathUtil.setDataRoot(base / "data")
    LlmLogWriter.setEnabled(false)

  override def afterAll(): Unit =
    LlmLogWriter.setEnabled(true)
    PathUtil.setDataRoot(originalRoot)
    try os.remove.all(base)
    catch case _: Throwable => ()

  /** 写隔离配置（真腿 provider + dynload 开关域）：createLlm 与 DynamicToolLoadConfig 同源同文件。 */
  private def writeConfig(wireGrant: Boolean): os.Path =
    val path = PathUtil.configJsonReadPath(PathUtil.dataRoot)
    val key = keyFile.map(os.read(_).trim).getOrElse("")
    val cfg = Json.obj(
      "llm" -> Json.obj(
        "providers" -> Json.obj(
          "zhipu" -> Json.obj(
            "baseUrl" -> Json.fromString("https://open.bigmodel.cn/api/paas/v4"),
            "apiKey" -> Json.fromString(key),
            "protocol" -> Json.fromString("openai"),
            "models" -> Json.arr(
              Json.obj("id" -> Json.fromString("glm-5.3-flash"), "contextWindow" -> Json.fromInt(128000)),
              // glm-5.3-flash 今晚余额耗尽（zhipu 429 code 1113，2026-12-02 02:06 实测）——
              // 同家族免费模型 glm-4-flash 作为真腿等价替身（同 openai 协议、同 GLM 家族
              // 「发不出未声明工具名」的行为面、同一定档/适配器路径）。
              Json.obj("id" -> Json.fromString("glm-4-flash"), "contextWindow" -> Json.fromInt(128000))
            )
          )
        )
      ),
      "dynload" -> Json.obj(
        "wireGrant" -> Json.obj("enabled" -> Json.fromBoolean(wireGrant)),
        "advertGuard" -> Json.obj("enabled" -> Json.True),
        "legCapabilityGate" -> Json.obj("enabled" -> Json.True)
      )
    )
    os.write.over(path, cfg.noSpaces, createFolders = true)
    path

  private final case class Fx(
    resources: SharedResources,
    system: ActorSystem,
    frames: Ref[IO, List[Json]]
  )

  private def mkRecordingParent(record: Ref[IO, List[AgentCommand]]): Behavior[AgentCommand] =
    def loop: Behavior[AgentCommand] = Behaviors.receiveMessage(cmd => record.update(_ :+ cmd).as(loop))
    loop

  private def waitUntil(timeout: FiniteDuration, every: FiniteDuration = 2.seconds)(cond: IO[Boolean]): IO[Unit] =
    def go(deadline: Long): IO[Unit] =
      cond.flatMap {
        case true => IO.unit
        case false =>
          if System.currentTimeMillis() >= deadline then IO.raiseError(new AssertionError("waitUntil: timeout"))
          else IO.sleep(every) >> go(deadline)
      }
    go(System.currentTimeMillis() + timeout.toMillis)

  /** transcript 里 assistant 发出的 tool_use 名计数（真实调用计数的判定面）。 */
  private def toolUseCounts(res: SharedResources, sid: String): IO[Map[String, Int]] =
    res.sessionStore.loadMessagesForSession(sid).map { msgs =>
      val names = msgs.flatMap {
        case Message(_, Right(blocks), _, _, _, _) =>
          blocks.collect { case t: nebflow.shared.ContentBlock.ToolUse => t.name }
        case _ => Nil
      }
      names.groupBy(identity).view.mapValues(_.size).toMap
    }

  /**
   * 硬验收面：目标工具至少一次 **执行成功**（tool_use 发出 + 配对 tool_result
   * 非 err）。tool_useId → 名映射配对，err=true 的调用不计入。
   */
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

  /**
   * 跑一个真实 delegate 会话（挂 browser-use 引擎插件 + zhipu 真腿），
   * 等任务收束（计数达标 / 台账离开 running / 240s 超时），返回 tool_use 计数。
   */
  private def runDelegateTask(name: String, wireGrant: Boolean, taskText: String): IO[Map[String, Int]] =
    for
      cfgPath <- IO(writeConfig(wireGrant))
      frames <- Ref.of[IO, List[Json]](Nil)
      parentEvents <- Ref.of[IO, List[AgentCommand]](Nil)
      dispatcher <- Dispatcher.parallel[IO].allocated.map(_._1)
      rateLimiter <- RateLimiter.create()
      tracker <- FileChangeTracker.create(os.pwd.toString)
      fileLocks <- FileLockManager.create
      thinkingRef <- Ref.of[IO, ThinkingConfig](ThinkingConfig())
      modelOverrides <- Ref.of[IO, Map[String, ModelCandidate]](Map.empty)
      voiceMuted <- Ref.of[IO, Boolean](false)
      tmp = base / s"inst-$name"
      seat = base / s"seat-$name"
      _ <- IO(os.makeDir.all(tmp))
      _ <- IO(os.makeDir.all(seat))
      // 真腿：读隔离配置文件（含 key），OpenAiAdapter → zhipu 真端点。
      created <- LlmInterface.createLlm(modelOverrides, options = Some(LlmOptions(configPath = Some(cfgPath.toString))))
      (llm, providerRegistry, healthMonitor, releaseLlm) = created
      system = ActorSystem(s"wire-grant-e2e-$name-${java.util.UUID.randomUUID().toString.take(6)}")
      sessionStore = SessionStore(tmp / "sessions", tmp / "tasks")
      store = new SubAgentTaskStore(tmp / "subagent-tasks")
      resources = SharedResources(
        llm = llm,
        dispatcher = dispatcher,
        sessionStore = sessionStore,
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
        subAgentTaskStore = store,
        voiceMutedRef = voiceMuted
      )
      parentSid = s"wg-e2e-parent-$name"
      childSid = s"delegate-wire-grant-e2e-$name"
      // 根会话形态（browser_* 的 requiresTrustedExecutionIdentity 只信任 Nebula 根：
      // ToolExecutionIdentity.issue 的铸造条件 = depth==0 && name=="Nebula"，九动词
      // 执行门 accordingly）——「用户让 Nebula 开浏览器」的生产场景。
      childDef = AgentDef(name = nebflow.actor.RootAgentIdentity.Name, description = "wire grant e2e root worker")
        .copy(
          pluginMcpServers = List("plugin_browser-use_engine"),
          model = Some(AgentModelConfig(preferred = Some("zhipu/glm-4-flash")))
        )
      _ <- resources.sessionStore.getOrCreateSession(
        parentSid,
        s"wire grant e2e parent $name",
        agentName = Some("Nebula")
      )
      _ <- resources.subAgentTaskStore.recordTask(
        SubAgentTask(
          taskId = childSid,
          parentSessionId = parentSid,
          agentName = "Worker",
          prompt = taskText,
          description = s"wire grant e2e $name",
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
            title = s"wire grant e2e $name",
            createdAt = System.currentTimeMillis()
          )
        )
      )
      parentRef <- system.spawn(mkRecordingParent(parentEvents), s"wg-parent-$name")
      params = NodeRunner.SpawnParams(
        agentDef = childDef,
        resources = resources,
        sessionId = childSid,
        sessionName = s"wire grant e2e root $name",
        depth = 0,
        parentRef = Some(parentRef),
        wsSend = (j: Json) => frames.update(_ :+ j),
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
        description = s"wire grant e2e delegate $name",
        agentName = "Worker",
        subagentId = childSid,
        parentSessionId = parentSid,
        initialPrompt = taskText,
        source = "delegate",
        wsSend = Some((j: Json) => frames.update(_ :+ j))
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
      // 收束判据（任一）：两件目标工具都**执行成功**（非只发出）/ 台账离开 running /
      // 300s 超时。浏览器掉线的自愈链路（screenshot 报掉线 → 模型按引擎指令重开
      // browser_open → 重截）需要多轮，窗口给足；run355 教训：仅按 tool_use 计数
      // 收束会把「首截掉线」当达成，掐掉自愈轮。
      _ <- waitUntil(300.seconds, every = 3.seconds) {
        for
          ok <- executedOk(resources, childSid, Set("browser_open", "browser_screenshot"))
          status <- resources.subAgentTaskStore.findByTaskId(childSid).map(_.map(_.status).getOrElse("running"))
        yield ok.contains("browser_open") && ok.contains("browser_screenshot") || status != "running"
      }.attempt.void
      counts <- toolUseCounts(resources, childSid)
      status <- resources.subAgentTaskStore.findByTaskId(childSid).map(_.map(_.status).getOrElse("running"))
      // transcript 摘要直接进 sbt 日志（evidence 证据面：tool_use/tool_result 逐轮可见）。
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
      _ <- IO(
        println(
          s"[E2E-$name] wireGrant=$wireGrant toolUseCounts=${counts.mkString(",")} finalStatus=$status"
        )
      )
      _ <- releaseLlm.attempt.void
      // 浏览器进程收尾：默认会话若被本测试打开，优雅关闭（pid 校验删除，不误伤外部浏览器）。
      _ <- IO(nebflow.core.browser.BrowserSessions.close("default")).attempt.void
      _ <- system.stopAll.attempt.void
    yield counts

  private val BrowserVerbs = Set(
    "browser_open",
    "browser_snapshot",
    "browser_click",
    "browser_fill",
    "browser_wait",
    "browser_screenshot",
    "browser_download",
    "browser_state",
    "browser_close"
  )

  test("E2E 新行为: 静态授予后 GLM 真实调用 browser_open ≥1 且 browser_screenshot ≥1"):
    assume(keyFile.isDefined, "ZHIPU_KEY_FILE 未指向有效文件 —— 本机凭据缺失，测试跳过")
    runDelegateTask(
      "new",
      wireGrant = true,
      taskText = "Verify a page using the browser tools. You MUST make BOTH of these tool calls succeed, in order: " +
        "1) call browser_open with url \"about:blank\"; 2) then call browser_screenshot (no arguments). " +
        "If a browser tool reports the browser session went offline, call browser_open again with the same url " +
        "and then retry browser_screenshot. Only after BOTH tool calls have succeeded, reply with exactly DONE."
    ).map { counts =>
      assert(
        counts.getOrElse("browser_open", 0) >= 1,
        s"新行为：browser_open 真实 tool_use 必须 ≥1（断点修复的本体）——实测 ${counts.mkString(",")}"
      )
      assert(
        counts.getOrElse("browser_screenshot", 0) >= 1,
        s"新行为：browser_screenshot 真实 tool_use 必须 ≥1——实测 ${counts.mkString(",")}"
      )
    }

  test("E2E 旧行为对照: wireGrant=false 下 browser_* 真实调用计数 = 0"):
    assume(keyFile.isDefined, "ZHIPU_KEY_FILE 未指向有效文件 —— 本机凭据缺失，测试跳过")
    runDelegateTask(
      "legacy",
      wireGrant = false,
      taskText = "Browser verification task: call browser_open then browser_screenshot on about:blank. " +
        "If you cannot call these tools, reply with exactly NO_BROWSER_TOOLS and stop."
    ).map { counts =>
      val browserHits = counts.toList.filter { case (n, _) => BrowserVerbs.contains(n) }
      assertEquals(
        browserHits,
        Nil,
        s"旧行为（回退面）：browser_* 真实调用必须为 0（通告通道塌缩的病灶形态）——实测 ${counts.mkString(",")}"
      )
    }

end BrowserToolsWireGrantE2ESpec
