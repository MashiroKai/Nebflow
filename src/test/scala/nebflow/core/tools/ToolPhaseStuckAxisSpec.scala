package nebflow.core.tools

import cats.effect.unsafe.implicits.global
import cats.effect.{IO, Ref}
import io.circe.Json
import munit.CatsEffectSuite
import nebflow.actor.{ActorRef, ActorSystem, AgentCommand, AgentKind, AgentRecord, AgentStatus, Behavior, Behaviors}
import nebflow.agent.SharedResources
import nebflow.core.processor.TaskStuckWatcher
import nebflow.gateway.WsHub
import nebflow.llm.{ModelCandidate, ProviderHealthMonitor}
import nebflow.shared.ThinkingConfig

import java.io.File

import scala.concurrent.duration.*

/**
 * 2026-09-10 卡死判据换轴 —— **验红用例**（取证
 * `20260910_130621_flow-node-activity-signal-forensics.md`）。
 *
 * 事故形态（n-5c69c793，2h50m 零告警）：一条前台常驻命令（dev server）
 * **持续输出为零**、进程 CPU 持续微动（实测 1.786 ms/s = 10ms 阈值的 5.4 倍），
 * agent 侧早已停摆（零 LLM turn、零 chunk）。旧实现里 BashTool 活动桥把这份
 * 「进程活性」写进 `AgentRecord.lastActivityMs`（agent 侧判据的唯一数据源）
 * ⇒ TaskStuckWatcher / SessionKick / AgentControl 全部失明。
 *
 * 本 spec 钉两条契约（两条都在「修复前」代码上实测为红，修复后为绿）：
 *   ① 写侧分离：前台命令的进程活性只写 `processActivityMs`，**绝不**写
 *      `lastActivityMs`（判据数据源）。用 sleep-like 命令（`sleep N`）驱动
 *      桥的 hasProgress 分支——确定性，且不依赖 CPU 采样（本沙箱 `/bin/ps`
 *      EPERM，CPU 采样恒 0，见结果正文「基线红归因」）。
 *   ② 换轴判据：agent 侧戳**新鲜**（进程还在动）但同一 turn 内单个工具调用
 *      已超阈（`Defaults.ToolPhaseStuckMs`，prop 缩短为 1.5s 复现窗口）且 turn
 *      未完成 ⇒ 判据必须**命中**（检出面 `stuck-detected` 一行）。现场含真实零
 *      输出长跑进程 + 真实活动桥（生产写点本体）。
 *
 * **wd-fix 批（2026-09-12 作者裁定「只做方向 A」）对本 spec 的语义变更（口径如实）**：
 *   用例 ② 的现场同时具备「agent 侧正信号新鲜」（真活动桥对 CPU 持续微动的进程写了
 *   `lastProgressSignalAt`）——按 wd-fix 第 i 刀（`TaskStuckWatcher#classify` 去掉
 *   `toolPhaseMs ≤ 有效阈值` 前置），该形态现在是**类② 假阳性、本拍零动作**：超授权的
 *   处置权交回工具自身授权超时 / 前台 no-progress ceiling（作者 2026-08-30 既有语义）。
 *   故 ② 的**开火面**断言（taskStuck 广播 / Stop）改由新增用例 **②b**（与 ② 同形态、
 *   唯一差异 = **零正信号**）承担——真卡死面（红线 1）由此继续被钉住，一处未松。
 */
class ToolPhaseStuckAxisSpec extends CatsEffectSuite:

  override def munitIOTimeout: Duration = 120.seconds

  // R8 方向①：本 spec 会驱动真实开火（TaskStuckWatcher.scan）⇒ 看门狗事件日志
  // （默认 <dataRoot>/logs/watchdog/）必须落到 spec 自己的临时目录，不得写进
  // 真实 ~/.nebflow（与 LlmLogWriter.setLogDirForTest 同款测试缝）。
  private val watchdogLogTmp = os.temp.dir(prefix = "stuck-axis-watchdog-events")

  override def beforeAll(): Unit =
    nebflow.core.processor.WatchdogEventLog.setLogDirForTest(watchdogLogTmp.toNIO)
  override def afterAll(): Unit = nebflow.core.processor.WatchdogEventLog.resetLogDirForTest()

  private val Sid = "node-phase-axis-0001"
  private val ToolPhaseProp = "nebflow.stuck.toolPhaseMs"

  // ── 夹具 ────────────────────────────────────────────────────────────────

  private def mkResources(
    registry: Ref[IO, Map[String, AgentRecord]],
    actorSystem: ActorSystem = ActorSystem("axis-watcher")
  ): SharedResources =
    SharedResources(
      llm = null,
      dispatcher = null,
      sessionStore = null,
      projectRoot = os.pwd,
      thinkingConfigRef = Ref.unsafe[IO, ThinkingConfig](ThinkingConfig()),
      rateLimiter = null,
      fileChangeTracker = null,
      contextWindow = 0,
      agentLibrary = null,
      taskStore = null,
      historyArchiver = null,
      fileLockManager = null,
      sessionModelOverrides = Ref.unsafe[IO, Map[String, ModelCandidate]](Map.empty),
      providerRegistry = null,
      healthMonitor = null.asInstanceOf[ProviderHealthMonitor],
      actorSystem = actorSystem,
      voiceMutedRef = Ref.unsafe[IO, Boolean](false),
      agentRegistry = registry
    )

  private def mkRecordingActor(record: Ref[IO, List[AgentCommand]]): Behavior[AgentCommand] =
    def loop: Behavior[AgentCommand] =
      Behaviors.receiveMessage[AgentCommand](cmd => record.update(_ :+ cmd).as(loop))
    loop

  /**
   * 起一个真实进程（前台长跑命令的进程本体）。
   *
   * C4 窄修（Gate F 批2 §五）：POSIX 臂经 `bash -c` 逐字保持；Windows 臂在调用位
   * 直派 argv 等价载体（无 bash、`nul` 替 `/dev/null`；python3/python/py 解析沿
   * BashActivityBridgeSpec 同款惯例）。断言逐字不动；探针 P2 实证
   * （evidence/FixtureCarrierProbe.out.txt）。
   */
  private def isWin: Boolean = sys.props.getOrElse("os.name", "").toLowerCase.contains("win")

  private def devNull: String = if isWin then "nul" else "/dev/null"

  /** python 解释器解析（Windows 无 python3 可执行名 ⇒ python/py 回退；Mac 恒 python3）。 */
  private lazy val pythonCmd: String =
    List("python3", "python", "py")
      .find { c =>
        try
          new ProcessBuilder(c, "--version").start().waitFor(5, java.util.concurrent.TimeUnit.SECONDS)
          true
        catch case _: Throwable => false
      }
      .getOrElse("python3")

  private def startProc(cmd: String): IO[Process] =
    IO.blocking {
      val pb = new ProcessBuilder("bash", "-c", cmd)
      pb.redirectInput(new File(devNull))
      pb.redirectOutput(ProcessBuilder.Redirect.DISCARD)
      pb.redirectError(ProcessBuilder.Redirect.DISCARD)
      pb.start()
    }

  /** Windows 臂的直派 argv 载体（无 bash；`nul` 替 `/dev/null`）。 */
  private def startProcWin(argv: List[String]): IO[Process] =
    IO.blocking {
      val pb = new ProcessBuilder(argv*)
      pb.redirectInput(new File(devNull))
      pb.redirectOutput(ProcessBuilder.Redirect.DISCARD)
      pb.redirectError(ProcessBuilder.Redirect.DISCARD)
      pb.start()
    }

  /** 真活动桥（生产写点：BashTool.startActivityBridge）跑 n 个 1s 采样窗。 */
  private def runBridge(
    proc: Process,
    ctx: ToolContext,
    sessionKey: String,
    command: String,
    ticks: Int
  ): IO[Unit] =
    for
      shell <- ShellSession.forSession(sessionKey)
      health <- IO {
        val h = new JobHealth()
        h.processRef.set(proc)
        h
      }
      fiber <- BashTool.startActivityBridge(shell, health, command, ctx, checkInterval = 1.second)
      _ <- IO.sleep((ticks + 1).seconds)
      _ <- fiber.cancel
      _ <- ShellSession.destroySession(sessionKey)
    yield ()

  private def recordOf(registry: Ref[IO, Map[String, AgentRecord]]): IO[AgentRecord] =
    registry.get.map(_.getOrElse(Sid, fail(s"registry lost $Sid")))

  /**
   * 读本 spec 的事件面（按 type 过滤）——供「检出面（stuck-detected）≠ 开火面
   * （taskStuck / stuck-fire）」的断言。日志目录由 `beforeAll` 重定向到 spec 临时目录。
   */
  private def eventsOfType(tpe: String): IO[List[Json]] =
    IO.blocking {
      val f = watchdogLogTmp / s"${java.time.LocalDate.now()}_events.jsonl"
      if !os.exists(f) then Nil
      else os.read.lines(f).toList.flatMap(l => io.circe.parser.parse(l).toOption)
    }.map(_.filter(_.hcursor.get[String]("type").toOption.contains(tpe)))

  /** 在测试期内覆盖 toolPhase 阈值 prop（Defaults 每次调用现读），退出时还原。 */
  private def withToolPhaseProp[A](ms: String)(body: IO[A]): IO[A] =
    IO {
      val prev = sys.props.get(ToolPhaseProp)
      sys.props.update(ToolPhaseProp, ms)
      prev
    }.flatMap { prev =>
      body.guarantee(IO {
        prev match
          case Some(v) => sys.props.update(ToolPhaseProp, v)
          case None => sys.props.remove(ToolPhaseProp)
      })
    }

  // ── ① 写侧分离 ──────────────────────────────────────────────────────────

  test("① 前台命令的进程活性只写 processActivityMs，绝不写 lastActivityMs（判据数据源）") {
    val sessionKey = "axis-write-side"
    for
      registry <- Ref.of[IO, Map[String, AgentRecord]](
        Map(
          Sid -> AgentRecord(
            sessionId = Sid,
            ref = null.asInstanceOf[ActorRef[AgentCommand]],
            kind = AgentKind.Flow,
            rootSessionId = "root-1",
            status = AgentStatus.Processing,
            lastActivityMs = 123456789L
          )
        )
      )
      resources = mkResources(registry)
      ctx = ToolContext(projectRoot = "/tmp", sessionId = Some(Sid), sharedResources = Some(resources))
      // sleep-like 前台命令：驱动桥的 hasProgress 分支（确定性，不依赖 CPU 采样）
      proc <-
        if isWin then startProcWin(List("ping", "-n", "31", "127.0.0.1")) // sleep 的 Windows 等价占位
        else startProc("sleep 30")
      _ <- runBridge(proc, ctx, sessionKey, "sleep 30", ticks = 2)
        .guarantee(IO(proc.destroyForcibly()))
      after <- recordOf(registry)
      _ <- IO(
        assert(
          after.lastActivityMs == 123456789L,
          s"进程活性不得写 agent 侧判据字段 lastActivityMs（换轴铁律）：${after.lastActivityMs}"
        )
      )
      _ <- IO(
        assert(
          after.processActivityMs != 0L,
          "前台进程有进展时必须落 processActivityMs（旁证字段）"
        )
      )
    yield ()
    end for
  }

  // ── ② 换轴判据（事故形态） ───────────────────────────────────────────────

  test("② 零输出长跑前台命令 + agent 侧正信号新鲜 + 工具相位超阈 → 判据命中但归**类② 假阳性**、本拍零动作（wd-fix 批 2026-09-12）") {
    val sessionKey = "axis-tool-phase"
    val system = ActorSystem("axis-tool-phase")
    withToolPhaseProp("1500") {
      for
        _ <- IO(system)
        registry <- Ref.of[IO, Map[String, AgentRecord]](Map.empty)
        received <- Ref.of[IO, List[AgentCommand]](Nil)
        agentRef <- system.spawn(mkRecordingActor(received), "axis-agent")
        resources = mkResources(registry, system)
        parentCmds <- Ref.of[IO, List[AgentCommand]](Nil)
        parentRef <- system.spawn(mkRecordingActor(parentCmds), "axis-parent")
        wsHub = new WsHub()
        wsEvents <- Ref.of[IO, List[Json]](Nil)
        _ <- wsHub.registerListener(json => wsEvents.update(_ :+ json))
        now = System.currentTimeMillis()
        // 事故现场字段状态：status=Processing、agent 侧戳新鲜（进程侧还在动）、
        // 同一 turn 内单个工具调用已超阈（prop 缩短为 1.5s）。
        // 说明：工具相位的生产写点是 AgentCore.pipeToolExecutions（写路径由
        // AgentActivityWritePathSpec 覆盖），此处按 TaskStuckWatcherSpec 的
        // 既有惯例直接构造 registry 快照。
        _ <- resources.agentRegistry.set(
          Map(
            Sid -> AgentRecord(
              sessionId = Sid,
              ref = agentRef,
              kind = AgentKind.Delegate,
              rootSessionId = "root-1",
              parentRef = Some(parentRef),
              startedAt = now - 20 * 60 * 1000L,
              status = AgentStatus.Processing,
              lastActivityMs = now,
              turnStartedAt = now - 3_000L,
              currentToolName = Some("Bash"),
              currentToolStartedAt = now - 3_000L
            )
          )
        )
        // 真进程：零输出、CPU 持续动（事故同象限：dev server 形态）
        proc <-
          if isWin then startProcWin(List(pythonCmd, "-c", "while True: pass"))
          else startProc("python3 -c 'while True: pass'")
        _ <- runBridge(
          proc,
          ctx = ToolContext(
            projectRoot = "/tmp",
            sessionId = Some(Sid),
            sharedResources = Some(resources)
          ),
          sessionKey,
          "python3 -c 'while True: pass'",
          ticks = 2
        )
          .guarantee(IO(proc.destroyForcibly()))
        liveAfterBridge <- recordOf(registry)
        // agent 侧判据轴（10min）刻意保持不动：只有换轴后的工具相位判据能命中
        _ <- TaskStuckWatcher.scan(resources, wsHub, thresholdMs = 10 * 60 * 1000L)
        _ <- IO.sleep(300.millis) // 等 tell 到达
        events <- wsEvents.get
        stopMsgs <- received.get
        detected <- eventsOfType(TaskStuckWatcher.StuckDetectedType)
      yield
        // 活动桥不得污染 agent 侧判据字段（测试进程 CPU 采样可能为 0，此处为
        // 契约断言；写侧红证据见用例 ①）
        assert(
          liveAfterBridge.lastActivityMs == now,
          s"活动桥必须保持 agent 侧判据字段不变：${liveAfterBridge.lastActivityMs} != $now"
        )
        // wd-fix ①（2026-09-12 方向 A 第 i 刀）：正信号新鲜（活动桥对该进程写了
        // `lastProgressSignalAt`）⇒ 类② 假阳性、**本拍零动作**——超授权的处置权
        // 交回工具自身授权超时 / 前台 no-progress ceiling。
        assert(
          liveAfterBridge.lastProgressSignalAt > 0L,
          s"前提：真活动桥必须已写正信号（否则本用例退化为 ②b 形态），实得 ${liveAfterBridge.lastProgressSignalAt}"
        )
        assert(events.isEmpty, s"类② 假阳性 ⇒ 不得广播 taskStuck，实得 ${events.size}: $events")
        assert(stopMsgs.isEmpty, s"类② 假阳性 ⇒ 不得发任何 AgentCommand（含 Stop），实得 $stopMsgs")
        // 检出面 ≠ 开火面：判据必须**命中**并留一行 stuck-detected（class=false-positive）
        val mine = detected.filter(_.hcursor.get[String]("sessionId").toOption.contains(Sid))
        assertEquals(mine.size, 1, s"判据命中必须留一行 stuck-detected，实得 ${mine.size}")
        assertEquals(mine.head.hcursor.get[String]("class").toOption, Some(TaskStuckWatcher.ClassFalsePositive))
        assertEquals(
          mine.head.hcursor.get[String]("branch").toOption,
          Some(TaskStuckWatcher.BranchToolOverdue),
          "本形态只命中工具相位轴（agent 侧戳新鲜）"
        )
        assertEquals(mine.head.hcursor.get[Boolean]("recoverable").toOption, Some(false))
        assertEquals(mine.head.hcursor.get[Boolean]("destructiveAllowed").toOption, Some(false))
    }.guarantee(system.stopAll.attempt.void)
  }

  test("②b 真卡死面未被削弱（红线 1）：**零正信号** + 工具相位超阈 ⇒ 仍判卡死并广播 taskStuck + 1 次 Stop") {
    val system = ActorSystem("axis-tool-phase-realstuck")
    withToolPhaseProp("1500") {
      for
        _ <- IO(system)
        registry <- Ref.of[IO, Map[String, AgentRecord]](Map.empty)
        received <- Ref.of[IO, List[AgentCommand]](Nil)
        agentRef <- system.spawn(mkRecordingActor(received), "axis-real-agent")
        resources = mkResources(registry, system)
        parentCmds <- Ref.of[IO, List[AgentCommand]](Nil)
        parentRef <- system.spawn(mkRecordingActor(parentCmds), "axis-real-parent")
        wsHub = new WsHub()
        wsEvents <- Ref.of[IO, List[Json]](Nil)
        _ <- wsHub.registerListener(json => wsEvents.update(_ :+ json))
        now = System.currentTimeMillis()
        // 与 ② **同形态**，唯一差异 = 零正信号（该工具从未报过任何进展证据：
        // `lastProgressSignalAt = 0`）⇒ 必须仍落类① 并走既有开火链。
        _ <- resources.agentRegistry.set(
          Map(
            Sid -> AgentRecord(
              sessionId = Sid,
              ref = agentRef,
              kind = AgentKind.Delegate,
              rootSessionId = "root-1",
              parentRef = Some(parentRef),
              startedAt = now - 20 * 60 * 1000L,
              status = AgentStatus.Processing,
              lastActivityMs = now,
              turnStartedAt = now - 3_000L,
              currentToolName = Some("Bash"),
              currentToolStartedAt = now - 3_000L,
              lastProgressSignalAt = 0L
            )
          )
        )
        _ <- TaskStuckWatcher.scan(resources, wsHub, thresholdMs = 10 * 60 * 1000L)
        _ <- IO.sleep(300.millis)
        events <- wsEvents.get
        stopMsgs <- received.get
      yield
        assertEquals(events.size, 1, s"零正信号 + 工具相位超阈 ⇒ 仍须判卡死并广播 taskStuck（红线 1），实得 ${events.size}: $events")
        val ev = events.head
        assertEquals(ev.hcursor.get[String]("type").toOption, Some("taskStuck"))
        assertEquals(ev.hcursor.get[String]("sessionId").toOption, Some(Sid))
        assertEquals(ev.hcursor.get[String]("kind").toOption, Some("Delegate"))
        assertEquals(ev.hcursor.get[String]("action").toOption, Some("restart"))
        assert(
          ev.hcursor.get[Long]("idleSecs").toOption.exists(_ >= 3L),
          s"idleSecs 必须反映工具已运行时长（≥3s），实得 ${ev.hcursor.get[Long]("idleSecs").toOption}"
        )
        assert(
          ev.hcursor.get[String]("reason").toOption.exists(r => r.contains("Bash") && r.contains("unfinished turn")),
          s"reason 必须指明工具相位判据（工具名 + turn 未完成），实得 ${ev.hcursor.get[String]("reason").toOption}"
        )
        assert(
          stopMsgs.count(_.isInstanceOf[AgentCommand.Stop]) == 1,
          s"子 agent 恢复动作保持：必须发 1 次 Stop，实得 $stopMsgs"
        )
    }.guarantee(system.stopAll.attempt.void)
  }

  // ── ③ 反向：阈值内不判（换轴不得引入新误杀） ─────────────────────────────

  test("③ 工具相位在阈值内（1.5s prop / 1.0s 已运行）→ 不判卡死，零广播") {
    val system = ActorSystem("axis-tool-phase-neg")
    withToolPhaseProp("1500") {
      for
        _ <- IO(system)
        registry <- Ref.of[IO, Map[String, AgentRecord]](Map.empty)
        received <- Ref.of[IO, List[AgentCommand]](Nil)
        agentRef <- system.spawn(mkRecordingActor(received), "axis-neg-agent")
        resources = mkResources(registry, system)
        parentCmds <- Ref.of[IO, List[AgentCommand]](Nil)
        parentRef <- system.spawn(mkRecordingActor(parentCmds), "axis-neg-parent")
        wsHub = new WsHub()
        wsEvents <- Ref.of[IO, List[Json]](Nil)
        _ <- wsHub.registerListener(json => wsEvents.update(_ :+ json))
        now = System.currentTimeMillis()
        _ <- resources.agentRegistry.set(
          Map(
            Sid -> AgentRecord(
              sessionId = Sid,
              ref = agentRef,
              kind = AgentKind.Delegate,
              rootSessionId = "root-1",
              parentRef = Some(parentRef),
              status = AgentStatus.Processing,
              lastActivityMs = now,
              currentToolName = Some("Bash"),
              currentToolStartedAt = now - 1_000L
            )
          )
        )
        _ <- TaskStuckWatcher.scan(resources, wsHub, thresholdMs = 10 * 60 * 1000L)
        _ <- IO.sleep(200.millis)
        events <- wsEvents.get
        stopMsgs <- received.get
      yield
        assert(events.isEmpty, s"阈值内不得广播 taskStuck：$events")
        assert(stopMsgs.isEmpty, s"阈值内不得发 Stop：$stopMsgs")
    }.guarantee(system.stopAll.attempt.void)
  }

end ToolPhaseStuckAxisSpec
