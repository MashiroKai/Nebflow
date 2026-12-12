package nebflow.agent

import cats.effect.std.Dispatcher
import cats.effect.{IO, Ref}
import cats.syntax.all.*
import fs2.Stream
import munit.CatsEffectSuite
import nebflow.actor.{ActorSystem, AgentCommand, AgentEvent, AgentKind, AgentRecord, Behavior, Behaviors}
import nebflow.core.compact.HistoryArchiver
import nebflow.core.delegate.{ChainStore, DelegateJudge}
import nebflow.core.mail.SessionMailbox
import nebflow.core.task.FileTaskStore
import nebflow.core.tools.FileLockManager
import nebflow.core.{FileChangeTracker, RateLimiter, SessionStore}
import nebflow.llm.{ModelCandidate, ProviderHealthMonitor}
import nebflow.shared.*

import scala.concurrent.duration.*

/**
 * 四修①（2026-10-07 修复令「空轮≠完成」）判读——worker 会话 turn-ended-empty
 * 且全会话零工具调用（尤其 stopReason=max_tokens 空烧形态）不再等于完成：
 *
 *  - 判据纯函数（回合级，2026-11-22 语义修复）：`sessionToolCalls`（全会话 tool_use
 *    计数，仅诊断用）＋ `isEmptyBurnCompletion`（**末轮**零 tool_use ∧（终文空 ∨
 *    max_tokens 空烧 stub））——之前回合有过工具调用不再豁免末轮空烧；
 *  - 两级处置：有重启预算 → respawn 续推（fresh LLM 调用，指数退避，continue nudge
 *    注入）；预算耗尽 → **显式失败**（delegate 与 subtask 同形：failed 终态、
 *    retryable、lastError = `empty-final-turn (…)` 可读原因），绝不静默 completed。
 *  - 边界：末轮带工具调用的空文本回合是正常中间态（原样走完成闸，诊断行随行，见
 *    「worked silently」用例）。
 *
 * 现场回归：鹦鹉骑自行车 delegate——thinking-only 空烧，supervisor 把
 * "(no text output)" 当完成报父，假 completed。本件钉死：空烧不再报**干净**完成
 * ——要么续推，要么显式标注的完成回执（诊断行随行、零 silent completion）。
 */
class BackoffSupervisorEmptyBurnSpec extends CatsEffectSuite:

  override def munitIOTimeout: FiniteDuration = 60.seconds

  private val fakeLlm = new LlmHandle[IO]:
    def send(req: LlmRequest): IO[LlmResponse] =
      IO.raiseError(new RuntimeException("fake llm not expected here"))
    def sendStream(
      req: LlmRequest,
      onAttempt: Option[FallbackAttempt => IO[Unit]] = None
    ): Stream[IO, StreamChunk] =
      Stream.raiseError[IO](new RuntimeException("fake llm not expected here"))

  private val tempRoot: os.Path = os.pwd / "target" / "test-bsup-emptyburn"
  private val originalRoot = PathUtil.dataRoot

  PathUtil.setDataRoot(tempRoot)
  os.remove.all(tempRoot)
  os.makeDir.all(tempRoot)

  override def afterAll(): Unit = PathUtil.setDataRoot(originalRoot)

  override def beforeEach(context: munit.BeforeEach): Unit =
    os.remove.all(tempRoot / "chains")
    DelegateJudge.DelegateJudgePort.clear()

  /** 记录命令的 child probe：respawn 链会向新 child 注入 UserInput。 */
  private def mkRecordingChild(record: Ref[IO, List[AgentCommand]]): Behavior[AgentCommand] =
    def loop: Behavior[AgentCommand] = Behaviors.receiveMessage(cmd => record.update(_ :+ cmd).as(loop))
    loop

  private def mkParentRecorder(record: Ref[IO, List[AgentCommand]]): Behavior[AgentCommand] =
    def loop: Behavior[AgentCommand] = Behaviors.receiveMessage(cmd => record.update(_ :+ cmd).as(loop))
    loop

  private def mkResources(system: ActorSystem, tmp: os.Path): IO[SharedResources] =
    for
      dispatcher <- Dispatcher.parallel[IO].allocated.map(_._1)
      rateLimiter <- RateLimiter.create()
      tracker <- FileChangeTracker.create(os.pwd.toString)
      fileLocks <- FileLockManager.create
      thinkingRef <- Ref.of[IO, ThinkingConfig](ThinkingConfig())
      modelOverrides <- Ref.of[IO, Map[String, ModelCandidate]](Map.empty)
      voiceMuted <- Ref.of[IO, Boolean](false)
    yield SharedResources(
      llm = fakeLlm,
      dispatcher = dispatcher,
      sessionStore = SessionStore(tmp / "sessions", tmp / "tasks"),
      projectRoot = os.pwd,
      thinkingConfigRef = thinkingRef,
      rateLimiter = rateLimiter,
      fileChangeTracker = tracker,
      contextWindow = 100_000,
      agentLibrary = new AgentLibrary(tmp / "agents"),
      taskStore = FileTaskStore,
      historyArchiver = HistoryArchiver.fileSystem(tmp / "archives"),
      fileLockManager = fileLocks,
      sessionModelOverrides = modelOverrides,
      providerRegistry = null,
      healthMonitor = ProviderHealthMonitor(null),
      actorSystem = system,
      subAgentTaskStore = new SubAgentTaskStore(tmp / "subagent-tasks"),
      voiceMutedRef = voiceMuted
    )

  private def mkTask(parentSid: String, childSid: String, source: String): SubAgentTask =
    SubAgentTask(
      taskId = childSid,
      parentSessionId = parentSid,
      agentName = "Worker",
      prompt = "画一个「鹦鹉骑自行车」的循环动画",
      description = "parrot bicycle loop",
      status = "running",
      retryCount = 0,
      spawnedAt = System.currentTimeMillis(),
      completedAt = None,
      lastError = None,
      source = source
    )

  private def waitUntil(timeout: FiniteDuration, every: FiniteDuration = 50.millis)(
    cond: IO[Boolean]
  ): IO[Unit] =
    def go(deadline: Long): IO[Unit] =
      cond.flatMap {
        case true => IO.unit
        case false =>
          if System.currentTimeMillis() >= deadline then
            IO.raiseError(new AssertionError("waitUntil: condition not met in time"))
          else IO.sleep(every) >> go(deadline)
      }
    go(System.currentTimeMillis() + timeout.toMillis)

  // ── 空烧消息面构造 ─────────────────────────────────────────────────────

  /** thinking-only 空轮（turn-ended-empty 形态）：终文空、零工具。 */
  private def thinkingOnlyMessages: List[Message] = List(
    Message(MessageRole.User, Left("draw it")),
    Message(MessageRole.Assistant, Right(List(ContentBlock.Thinking("…" * 500, None))))
  )

  /** max_tokens 空烧 stub 形态：终文 = 截断 stub、零工具（现场同款）。 */
  private def stubMessages: List[Message] = List(
    Message(MessageRole.User, Left("draw it")),
    Message(MessageRole.Assistant, Left(Defaults.MaxTokensStubText))
  )

  // ── 判据纯函数 ─────────────────────────────────────────────────────────

  test("sessionToolCalls counts tool_use blocks across the whole session") {
    val msgs = List(
      Message(MessageRole.User, Left("go")),
      Message(MessageRole.Assistant, Right(List(ContentBlock.ToolUse("t1", "Bash", io.circe.JsonObject.empty)))),
      Message(MessageRole.User, Right(List(ContentBlock.ToolResult("t1", "ok")))),
      Message(
        MessageRole.Assistant,
        Right(List(ContentBlock.Text("partial"), ContentBlock.ToolUse("t2", "Read", io.circe.JsonObject.empty)))
      )
    )
    assertEquals(BackoffSupervisor.sessionToolCalls(msgs), 2)
    assertEquals(BackoffSupervisor.sessionToolCalls(thinkingOnlyMessages), 0)
    assertEquals(BackoffSupervisor.sessionToolCalls(Nil), 0)
  }

  test("silent completion diagnostic includes counts and marks an empty run; normal text is untouched") {
    val silent = BackoffSupervisor.completionDiagnosticText(3, 0, "0", "0", emptyRun = true)
    assert(silent.contains("no-final-text"), silent)
    assert(silent.contains("turns=3"), silent)
    assert(silent.contains("toolCalls=0"), silent)
    assert(silent.contains("commits=0"), silent)
    assert(silent.contains("empty-run"), silent)
    val workedSilently = BackoffSupervisor.completionDiagnosticText(4, 2, "1", "3", emptyRun = false)
    assert(workedSilently.contains("toolCalls=2") && !workedSilently.contains("empty-run"), workedSilently)
  }

  test(
    "isEmptyBurnCompletion (turn-level): final turn zero tools + (no text | stub) = true; real text or final-turn tool = false"
  ) {
    assert(BackoffSupervisor.isEmptyBurnCompletion(Nil, None), "no output at all is an empty final turn")
    assert(
      BackoffSupervisor.isEmptyBurnCompletion(thinkingOnlyMessages, None),
      "thinking-only turn-ended-empty is an empty final turn"
    )
    assert(
      BackoffSupervisor.isEmptyBurnCompletion(stubMessages, None),
      "the max_tokens stub is NOT real output (the incident form)"
    )
    assert(
      !BackoffSupervisor.isEmptyBurnCompletion(List(Message(MessageRole.Assistant, Left("did the work"))), None),
      "real text output is the judge's input, not an empty final turn"
    )
    assert(
      !BackoffSupervisor.isEmptyBurnCompletion(
        thinkingOnlyMessages :+ Message(
          MessageRole.Assistant,
          Right(List(ContentBlock.ToolUse("t9", "Bash", io.circe.JsonObject.empty)))
        ),
        None
      ),
      "a tool call in the final turn is a normal intermediate state, not an empty final turn"
    )
  }

  test(
    "isEmptyBurnCompletion: 17-case form — heavy multi-tool session + thinking-only final turn IS an empty final turn"
  ) {
    // 现场形态：会话里早已有大量工具调用（7–167 次），末轮只剩 reasoning、text 空、零工具。
    // 旧全会话判据在此被守卫放过（toolCalls>0 ⇒ 非空烧）；回合级判据必须判真。
    val heavySession = List(
      Message(MessageRole.User, Left("refactor everything")),
      Message(MessageRole.Assistant, Right(List(ContentBlock.ToolUse("h1", "Edit", io.circe.JsonObject.empty)))),
      Message(MessageRole.User, Right(List(ContentBlock.ToolResult("h1", "ok")))),
      Message(MessageRole.Assistant, Right(List(ContentBlock.ToolUse("h2", "Bash", io.circe.JsonObject.empty)))),
      Message(MessageRole.User, Right(List(ContentBlock.ToolResult("h2", "ok")))),
      Message(MessageRole.Assistant, Right(List(ContentBlock.Thinking("…" * 300, None))))
    )
    assertEquals(BackoffSupervisor.sessionToolCalls(heavySession), 2)
    assert(
      BackoffSupervisor.isEmptyBurnCompletion(heavySession, None),
      "earlier tool calls must NOT shield a thinking-only final turn (the 17-case root cause)"
    )
    // 反例：同一重会话若末轮给出真实终文 ⇒ 正常完成，不触发空终轮。
    assert(
      !BackoffSupervisor.isEmptyBurnCompletion(
        heavySession :+ Message(MessageRole.Assistant, Left("all done, tests green")),
        None
      ),
      "a real final text after tool work is a normal completion"
    )
  }

  // ── 行为面：delegate 轨两级处置 ─────────────────────────────────────────

  test(
    "delegate track: empty final turn restarts (nudge injected, restarting status); retry budget exhausted ⇒ EXPLICIT failed terminal (retryable, lastError = empty-final-turn reason) — never a silent completed"
  ) {
    val system = ActorSystem(s"bsup-eb-1-${scala.util.Random.nextInt(100000)}")
    val tmp = os.temp.dir(prefix = "nb-bsup-eb-")
    val parentSid = "eb-parent-1"
    val childSid = "delegate-eb-1"
    val stubBrief = "画一个「鹦鹉骑自行车」的循环动画"
    // 待命提醒关（确定性——caretaker 的 10s 首催与本轮断言无关；IdleNudge 注入
    // 形态由 DelegateStandbyCareSpec 钉）。
    val prevNudge = sys.props.put("nebflow.delegate.standby.nudgeEnabled", "false")
    for
      resources <- mkResources(system, tmp)
      // P2 邮箱化：父会话登记在场（MailboxProducer.deliver 父在场守卫）。
      _ <- resources.sessionStore.getOrCreateSession(parentSid, "empty-burn test parent")
      _ <- resources.subAgentTaskStore.recordTask(mkTask(parentSid, childSid, "delegate"))
      // 预存会话消息 ⇒ respawn 走 recovered 分支（nudge 注入可见）
      _ <- resources.sessionStore.saveMessagesForSession(childSid, thinkingOnlyMessages)
      parentEvents <- Ref.of[IO, List[AgentCommand]](Nil)
      parentRef <- system.spawn(mkParentRecorder(parentEvents), "eb-parent-rec-1")
      childCmds <- Ref.of[IO, List[AgentCommand]](Nil)
      spawned <- Ref.of[IO, Int](0)
      firstChild <- system.spawn(mkRecordingChild(childCmds), "eb-child-0")
      _ <- resources.agentRegistry.update(
        _ + (childSid -> AgentRecord(childSid, firstChild, AgentKind.Delegate, parentSid, Some(parentRef)))
      )
      supervisor <- system.spawn(
        BackoffSupervisor(
          childRef = firstChild,
          childSpawnFn = (_, _) =>
            spawned.update(_ + 1) *> system
              .spawn(mkRecordingChild(childCmds), s"eb-child-${scala.util.Random.nextInt(100000)}"),
          childName = childSid,
          parentRef = Some(parentRef),
          description = "parrot bicycle loop",
          agentName = "Worker",
          subagentId = childSid,
          parentSessionId = parentSid,
          resources = resources,
          initialPrompt = stubBrief,
          source = "delegate",
          minBackoff = 50.millis,
          maxBackoff = 100.millis
        ),
        "eb-supervisor-1"
      )
      // 空烧 ×3：第 1/2 次吃掉重启预算，第 3 次预算耗尽 → 显式标注的完成交付
      // （第二波：空回执显式非静默）
      _ <- supervisor ! AgentEvent.Completed(childSid, thinkingOnlyMessages)
      _ <- waitUntil(10.seconds)(spawned.get.map(_ == 1))
      _ <- supervisor ! AgentEvent.Completed(childSid, stubMessages)
      _ <- waitUntil(10.seconds)(spawned.get.map(_ == 2))
      _ <- supervisor ! AgentEvent.Completed(childSid, stubMessages)
      _ <- waitUntil(10.seconds)(
        SessionMailbox.scanPending(parentSid).map(_.exists(_.event.eventType == "failed"))
      )
      _ <- IO.sleep(300.millis) // 任务行写沉降
      mailed <- SessionMailbox.scanPending(parentSid)
      refEvents <- parentEvents.get
      cmds <- childCmds.get
      tasks <- resources.subAgentTaskStore.loadTasks(parentSid)
      chainLines = ChainStore.listSync().flatMap(_.entries).filter(_.kind == "terminal-verdict")
      _ <- system.stopAll
      _ <- IO {
        prevNudge.fold(sys.props.remove("nebflow.delegate.standby.nudgeEnabled"))(v =>
          sys.props.put("nebflow.delegate.standby.nudgeEnabled", v)
        )
        ()
      }
    yield
      // 两次续推：新 child 各收到一次「空烧 nudge」（非旧 completed 报文）
      val nudges = cmds
        .collect { case u: AgentCommand.UserInput => u.text }
        .filter(_.contains("NO output and NO tool calls"))
      // 口径钉死（门禁修稳 #4022，作者批「爆炸半径 0」要在 spec 里被钉住）：
      // 空烧续推必须发**带 nudge 的 UserInput**；零文本 `ResumeFromBoundary`（静默续跑）
      // 一律不许出现。原因是这条链路真有洞口：空烧现场历史末尾是 thinking-only 助手消息
      // ⇒ `ResumeHandoff.rollbackToNormalBoundary` 判 incomplete 剥掉 ⇒ 停在 User 边界
      // ⇒ `plan` 的回落分支在该边界**刻意**抑制 legacyText（`ResumeHandoffSpec` A1 钉死
      // 「重启提示不污染 User 边界」）⇒ 若 nudge 只走 legacyText 就会退化成零文本续跑，
      // 模型完全不知道自己白烧了一轮。故 nudge 必须走 `instruction`（本轮指令）。
      // 反向爆炸半径：崩溃腿仍走 legacyText，`RecoveryRollbackIntegrationSpec` 钉
      // 「crash 提示不进 User 边界」——两条腿语义互不侵占。
      assertEquals(
        cmds.count(_.isInstanceOf[AgentCommand.ResumeFromBoundary]),
        0,
        s"an empty-burn restart must never resume silently; got: ${cmds.mkString(", ")}"
      )
      assertEquals(nudges.size, 2, s"each empty-burn restart must inject the nudge, got: $nudges")
      // 预算耗尽腿（2026-11-22 语义修复）：空终轮 ⇒ **显式失败**终态（retryable），
      // 绝不静默 completed。payload 带可读原因 `empty-final-turn (...)`。
      val ext = mailed.collect { case e if e.event.eventType == "failed" => e }
      assertEquals(
        ext.size,
        1,
        s"exactly one terminal failure receipt expected, got: ${mailed.map(e => e.event.eventType)}"
      )
      assert(
        !mailed.exists(_.event.eventType == "completed"),
        s"an empty final turn must NEVER be delivered as completed, got: ${mailed.map(e => e.event.eventType)}"
      )
      val payload = ext.head.event.payload
      assert(
        payload.contains("empty-final-turn (provider stream empty after 2 retries)"),
        s"the failure must name the readable reason, got: ${payload.take(300)}"
      )
      // 判词行（引擎终态记录）：failed 终态只允许 verdict=failed 的诚实记录，绝不 completed。
      assert(
        chainLines.forall(_.payload.hcursor.get[String]("verdict").toOption.contains("failed")),
        s"terminal-verdict lines may only record failed, got: $chainLines"
      )
      // 红线（双发=事故）：ref 消息流零 ExternalEvent。
      assertEquals(
        refEvents.collect { case e: AgentCommand.ExternalEvent => e }.size,
        0,
        s"delegate terminal MUST NOT ride the legacy push chain, got: $refEvents"
      )
      // 任务行：failed + lastError = 可读原因（失败事实落盘，面板可见）。
      val task = tasks.find(_.taskId == childSid).get
      assertEquals(task.retryCount, 2, "two empty-final-turn restarts must be counted")
      assertEquals(task.status, "failed", "the exhausted empty final turn settles FAILED, never completed")
      assert(
        task.lastError.exists(_.contains("empty-final-turn")),
        s"lastError must carry the readable empty-final-turn reason, got: ${task.lastError}"
      )
    end for
  }

  test("subtask track: empty burn with exhausted budget ⇒ honest failed terminal (failureType=empty-burn)") {
    val system = ActorSystem(s"bsup-eb-2-${scala.util.Random.nextInt(100000)}")
    val tmp = os.temp.dir(prefix = "nb-bsup-eb2-")
    val parentSid = "eb-parent-2"
    val childSid = "subtask-eb-2"
    for
      resources <- mkResources(system, tmp)
      _ <- resources.subAgentTaskStore.recordTask(mkTask(parentSid, childSid, "subtask"))
      parentEvents <- Ref.of[IO, List[AgentCommand]](Nil)
      parentRef <- system.spawn(mkParentRecorder(parentEvents), "eb-parent-rec-2")
      childCmds <- Ref.of[IO, List[AgentCommand]](Nil)
      spawned <- Ref.of[IO, Int](0)
      firstChild <- system.spawn(mkRecordingChild(childCmds), "eb2-child-0")
      supervisor <- system.spawn(
        BackoffSupervisor(
          childRef = firstChild,
          childSpawnFn = (_, _) =>
            spawned.update(_ + 1) *> system
              .spawn(mkRecordingChild(childCmds), s"eb2-child-${scala.util.Random.nextInt(100000)}"),
          childName = childSid,
          parentRef = Some(parentRef),
          description = "subtask empty burn",
          agentName = "Worker",
          subagentId = childSid,
          parentSessionId = parentSid,
          resources = resources,
          initialPrompt = "do it",
          source = "subtask",
          minBackoff = 50.millis,
          maxBackoff = 100.millis
        ),
        "eb-supervisor-2"
      )
      _ <- supervisor ! AgentEvent.Completed(childSid, thinkingOnlyMessages)
      _ <- waitUntil(10.seconds)(spawned.get.map(_ == 1))
      _ <- supervisor ! AgentEvent.Completed(childSid, thinkingOnlyMessages)
      _ <- waitUntil(10.seconds)(spawned.get.map(_ == 2))
      _ <- supervisor ! AgentEvent.Completed(childSid, thinkingOnlyMessages)
      _ <- waitUntil(10.seconds)(
        parentEvents.get.map(_.exists {
          case e: AgentCommand.ExternalEvent => e.eventType == "failed"
          case _ => false
        })
      )
      _ <- IO.sleep(300.millis)
      events <- parentEvents.get
      tasks <- resources.subAgentTaskStore.loadTasks(parentSid)
      _ <- system.stopAll
    yield
      val ext = events.collect { case e: AgentCommand.ExternalEvent => e }
      assertEquals(ext.size, 1, s"exactly one terminal notification, got: $events")
      assertEquals(ext.head.eventType, "failed", "an unresolvable empty burn is NOT reported as completed")
      assertEquals(ext.head.metadata("failureType").flatMap(_.asString), Some("empty-burn"))
      assert(ext.head.payload.contains("empty burn"), s"the payload names the burn: ${ext.head.payload}")
      assert(
        ext.head.payload.contains("empty-final-turn (provider stream empty after 2 retries)"),
        s"the payload carries the readable empty-final-turn reason: ${ext.head.payload}"
      )
      val task = tasks.find(_.taskId == childSid).get
      assertEquals(task.status, "failed")
      assertEquals(task.retryCount, 2)
    end for
  }

  test(
    "17-case form (multi-tool heavy session + thinking-only final turn) on delegate track: retried, then EXPLICIT failed — never a silent completed"
  ) {
    val system = ActorSystem(s"bsup-eb-4-${scala.util.Random.nextInt(100000)}")
    val tmp = os.temp.dir(prefix = "nb-bsup-eb4-")
    val parentSid = "eb-parent-4"
    val childSid = "delegate-eb-4"
    val heavySession = List(
      Message(MessageRole.User, Left("refactor everything")),
      Message(MessageRole.Assistant, Right(List(ContentBlock.ToolUse("h1", "Edit", io.circe.JsonObject.empty)))),
      Message(MessageRole.User, Right(List(ContentBlock.ToolResult("h1", "ok")))),
      Message(MessageRole.Assistant, Right(List(ContentBlock.ToolUse("h2", "Bash", io.circe.JsonObject.empty)))),
      Message(MessageRole.User, Right(List(ContentBlock.ToolResult("h2", "ok")))),
      Message(MessageRole.Assistant, Right(List(ContentBlock.Thinking("…" * 300, None))))
    )
    for
      resources <- mkResources(system, tmp)
      _ <- resources.sessionStore.getOrCreateSession(parentSid, "heavy-empty parent")
      _ <- resources.subAgentTaskStore.recordTask(mkTask(parentSid, childSid, "delegate"))
      parentEvents <- Ref.of[IO, List[AgentCommand]](Nil)
      parentRef <- system.spawn(mkParentRecorder(parentEvents), "eb-parent-rec-4")
      childCmds <- Ref.of[IO, List[AgentCommand]](Nil)
      spawned <- Ref.of[IO, Int](0)
      firstChild <- system.spawn(mkRecordingChild(childCmds), "eb4-child-0")
      supervisor <- system.spawn(
        BackoffSupervisor(
          childRef = firstChild,
          childSpawnFn = (_, _) =>
            spawned.update(_ + 1) *> system
              .spawn(mkRecordingChild(childCmds), s"eb4-child-${scala.util.Random.nextInt(100000)}"),
          childName = childSid,
          parentRef = Some(parentRef),
          description = "heavy refactor",
          agentName = "Worker",
          subagentId = childSid,
          parentSessionId = parentSid,
          resources = resources,
          initialPrompt = "refactor everything",
          source = "delegate",
          minBackoff = 50.millis,
          maxBackoff = 100.millis
        ),
        "eb-supervisor-4"
      )
      _ <- supervisor ! AgentEvent.Completed(childSid, heavySession)
      _ <- waitUntil(10.seconds)(spawned.get.map(_ == 1))
      _ <- supervisor ! AgentEvent.Completed(childSid, heavySession)
      _ <- waitUntil(10.seconds)(spawned.get.map(_ == 2))
      _ <- supervisor ! AgentEvent.Completed(childSid, heavySession)
      _ <- waitUntil(10.seconds)(
        SessionMailbox.scanPending(parentSid).map(_.exists(_.event.eventType == "failed"))
      )
      _ <- IO.sleep(300.millis)
      mailed <- SessionMailbox.scanPending(parentSid)
      tasks <- resources.subAgentTaskStore.loadTasks(parentSid)
      _ <- system.stopAll
    yield
      assert(
        !mailed.exists(_.event.eventType == "completed"),
        s"the 17-case form must never settle completed, got: ${mailed.map(_.event.eventType)}"
      )
      assertEquals(mailed.count(_.event.eventType == "failed"), 1, "exactly one explicit failure receipt")
      val task = tasks.find(_.taskId == childSid).get
      assertEquals(task.status, "failed")
      assert(task.lastError.exists(_.contains("empty-final-turn")), s"readable reason: ${task.lastError}")
    end for
  }

  // ── P5 第二波：静默完成（干活没说话）显式化 + 终态链兜底 ────────────────

  test(
    "delegate works via tools but produces NO final text ⇒ completion receipt carries the explicit diagnostic (mailbox + store row), toolCalls counted, NO empty-run marking, lastError None — never a bare clean completion"
  ) {
    val system = ActorSystem(s"bsup-eb-3-${scala.util.Random.nextInt(100000)}")
    val tmp = os.temp.dir(prefix = "nb-bsup-eb3-")
    val parentSid = "eb-parent-3"
    val childSid = "delegate-eb-3"
    // 干了活但终文不可用（末位 assistant 无文本块）：非空烧（tools>0）⇒ 完成腿
    // 直接交付，诊断行必须随行（P5 第二波显式化）。
    val workedSilentlyMessages = List(
      Message(MessageRole.User, Left("refactor the module")),
      Message(MessageRole.Assistant, Right(List(ContentBlock.ToolUse("t1", "Edit", io.circe.JsonObject.empty)))),
      Message(MessageRole.User, Right(List(ContentBlock.ToolResult("t1", "ok")))),
      Message(MessageRole.Assistant, Right(List(ContentBlock.ToolUse("t2", "Read", io.circe.JsonObject.empty))))
    )
    for
      resources <- mkResources(system, tmp)
      _ <- resources.sessionStore.getOrCreateSession(parentSid, "silent-worker parent")
      _ <- resources.subAgentTaskStore.recordTask(mkTask(parentSid, childSid, "delegate"))
      parentEvents <- Ref.of[IO, List[AgentCommand]](Nil)
      parentRef <- system.spawn(mkParentRecorder(parentEvents), "eb-parent-rec-3")
      childCmds <- Ref.of[IO, List[AgentCommand]](Nil)
      firstChild <- system.spawn(mkRecordingChild(childCmds), "eb3-child-0")
      supervisor <- system.spawn(
        BackoffSupervisor(
          childRef = firstChild,
          childSpawnFn =
            (_, _) => system.spawn(mkRecordingChild(childCmds), s"eb3-child-${scala.util.Random.nextInt(100000)}"),
          childName = childSid,
          parentRef = Some(parentRef),
          description = "silent refactor",
          agentName = "Worker",
          subagentId = childSid,
          parentSessionId = parentSid,
          resources = resources,
          initialPrompt = "refactor the module",
          source = "delegate",
          minBackoff = 50.millis,
          maxBackoff = 100.millis
        ),
        "eb-supervisor-3"
      )
      _ <- supervisor ! AgentEvent.Completed(childSid, workedSilentlyMessages)
      _ <- waitUntil(10.seconds)(
        SessionMailbox.scanPending(parentSid).map(_.exists(_.event.eventType == "completed"))
      )
      _ <- IO.sleep(300.millis) // 诊断写沉降
      mailed <- SessionMailbox.scanPending(parentSid)
      tasks <- resources.subAgentTaskStore.loadTasks(parentSid)
      _ <- system.stopAll
    yield
      val ext = mailed.collect { case e if e.event.eventType == "completed" => e }
      assertEquals(ext.size, 1, s"exactly one terminal receipt, got: ${mailed.map(e => e.event.eventType)}")
      val payload = ext.head.event.payload
      assert(payload.contains("(no text output)"), s"trim-guard face survives, got: ${payload.take(200)}")
      assert(
        payload.contains("[delegate-diagnostic] no-final-text"),
        s"a textless completion must carry the structured diagnostic, got: ${payload.take(300)}"
      )
      assert(
        payload.contains("toolCalls=2"),
        s"tool work must be counted in the diagnostic, got: ${payload.take(300)}"
      )
      assert(
        !payload.contains("empty-run"),
        s"any tool call disqualifies the empty-run marking, got: ${payload.take(300)}"
      )
      val task = tasks.find(_.taskId == childSid).get
      assertEquals(task.status, "completed")
      assertEquals(task.lastError, None, "worked-silently must not read as failed")
      assert(
        task.diagnostic.exists(d =>
          d.contains("no-final-text") && d.contains("toolCalls=2") && !d.contains("empty-run")
        ),
        s"store row diagnostic must be explicit, got: ${task.diagnostic}"
      )
    end for
  }

  test(
    "terminalChainFallback (completion-must-report last resort): chain escape ⇒ loud ERROR + best-effort terminal row write; never raises, storage fault swallows"
  ) {
    val tmp = os.temp.dir(prefix = "nb-bsup-fb-")
    val parentSid = "fb-parent"
    val childSid = "delegate-fb-1"
    val store = new SubAgentTaskStore(tmp / "subagent-tasks")
    // 哑存储：baseDir 指向普通文件 ⇒ 行写必故障（读未命中恒 no-op / 写必炸）——
    // 兜底必须吞掉而不外抛。
    os.write.over(tmp / "poison-file", "not a dir", createFolders = true)
    val poison = new SubAgentTaskStore(tmp / "poison-file")
    for
      _ <- store.recordTask(mkTask(parentSid, childSid, "delegate"))
      // completed 腿逃逸：兜底补终态行（lastError 恒 None——完成 ≠ 失败）
      _ <- BackoffSupervisor.terminalChainFallback(
        store,
        parentSid,
        childSid,
        "completed",
        "\"task\": done (no text output)",
        new RuntimeException("mailbox exploded")
      )
      rows1 <- store.loadTasks(parentSid)
      // failed 腿逃逸：兜底行写 lastError = payload（失败事实不丢）
      _ <- BackoffSupervisor.terminalChainFallback(
        store,
        parentSid,
        childSid,
        "failed",
        "\"task\": boom mid-notify",
        new RuntimeException("notify exploded")
      )
      rows2 <- store.loadTasks(parentSid)
      // 存储面二次故障：兜底绝不 raise（哑存储不拖垮 actor 收停）
      _ <- BackoffSupervisor.terminalChainFallback(
        poison,
        parentSid,
        childSid,
        "completed",
        "x",
        new RuntimeException("boom")
      )
      rows3 <- store.loadTasks(parentSid)
    yield
      val r1 = rows1.find(_.taskId == childSid).get
      assertEquals(r1.status, "completed", "fallback must settle the row even when the notify leg escaped")
      assert(r1.completedAt.isDefined, "fallback must stamp completedAt")
      assertEquals(r1.lastError, None, "a completed fallback must never write lastError")
      val r2 = rows2.find(_.taskId == childSid).get
      assertEquals(r2.status, "failed")
      assertEquals(r2.lastError, Some("\"task\": boom mid-notify"), "a failed fallback must keep the failure fact")
      assertEquals(
        rows3.find(_.taskId == childSid).get.status,
        "failed",
        "the poison store must not corrupt the good row"
      )
    end for
  }

  // ══════════════════════════════════════════════════════════════════════
  // P0-2 / P1（2026-12-12 作者令）：压缩失败轮**绝不结算 completed**
  //
  // 现场（delegate-nebflow-d0383a1d）：轮内压缩失败后引擎把失败文案当普通终稿
  // ⇒ 任务行 completed + 台账「结果已回投派发会话」，lastError 恒空、台账 state
  // 仍 open。本用例钉死修后行为：先按 checkpoint 续跑（有限预算），预算耗尽 ⇒
  // 显式 failed 终态且 lastError/failureType 带 `compact_failed` 原因码。
  // ══════════════════════════════════════════════════════════════════════

  test(
    "compaction-failure terminal: resumed from the persisted checkpoint on budget, then EXPLICIT failed with lastError naming compact_failed — never a completed"
  ) {
    val system = ActorSystem(s"bsup-cf-${scala.util.Random.nextInt(100000)}")
    val tmp = os.temp.dir(prefix = "nb-bsup-cf-")
    val parentSid = "cf-parent-1"
    val childSid = "delegate-cf-1"
    val failureText = CompactionTerminal.failureText(
      "Compact phase returned no text (thinking-only response) — the summary must be written as text, not reasoning"
    )
    // 生产形态：历史 + 本轮失败终稿（本轮 run 的产物）。
    val compactFailedTurn = List(
      Message(MessageRole.User, Left("按 v4 脚本拍摄 7 个镜头")),
      Message(MessageRole.Assistant, Left("shot v02-projects.png saved")),
      Message(MessageRole.Assistant, Left(failureText))
    )
    val prevNudge = sys.props.put("nebflow.delegate.standby.nudgeEnabled", "false")
    for
      resources <- mkResources(system, tmp)
      // 父会话登记在场（MailboxProducer.deliver 父在场守卫）。
      _ <- resources.sessionStore.getOrCreateSession(parentSid, "compact-failed test parent")
      _ <- resources.subAgentTaskStore.recordTask(mkTask(parentSid, childSid, "delegate"))
      // checkpoint 在位：失败轮之前的转录已落盘 ⇒ 恢复腿有素材可续。
      _ <- resources.sessionStore.saveMessagesForSession(childSid, compactFailedTurn)
      parentEvents <- Ref.of[IO, List[AgentCommand]](Nil)
      parentRef <- system.spawn(mkParentRecorder(parentEvents), "cf-parent-rec-1")
      childCmds <- Ref.of[IO, List[AgentCommand]](Nil)
      spawned <- Ref.of[IO, Int](0)
      firstChild <- system.spawn(mkRecordingChild(childCmds), "cf-child-0")
      _ <- resources.agentRegistry.update(
        _ + (childSid -> AgentRecord(childSid, firstChild, AgentKind.Delegate, parentSid, Some(parentRef)))
      )
      supervisor <- system.spawn(
        BackoffSupervisor(
          childRef = firstChild,
          childSpawnFn = (_, _) =>
            spawned.update(_ + 1) *> system
              .spawn(mkRecordingChild(childCmds), s"cf-child-${scala.util.Random.nextInt(100000)}"),
          childName = childSid,
          parentRef = Some(parentRef),
          description = "v4 演示拍摄",
          agentName = "Worker",
          subagentId = childSid,
          parentSessionId = parentSid,
          resources = resources,
          initialPrompt = "按 v4 脚本拍摄 7 个镜头",
          source = "delegate",
          minBackoff = 50.millis,
          maxBackoff = 100.millis
        ),
        "cf-supervisor-1"
      )
      // 压缩失败 ×3：前两次吃掉重启预算（续跑），第三次预算耗尽 ⇒ 显式 failed。
      _ <- supervisor ! AgentEvent.Completed(childSid, compactFailedTurn)
      _ <- waitUntil(10.seconds)(spawned.get.map(_ == 1))
      _ <- supervisor ! AgentEvent.Completed(childSid, compactFailedTurn)
      _ <- waitUntil(10.seconds)(spawned.get.map(_ == 2))
      _ <- supervisor ! AgentEvent.Completed(childSid, compactFailedTurn)
      _ <- waitUntil(10.seconds)(
        SessionMailbox.scanPending(parentSid).map(_.exists(_.event.eventType == "failed"))
      )
      _ <- IO.sleep(300.millis) // 任务行写沉降
      mailed <- SessionMailbox.scanPending(parentSid)
      cmds <- childCmds.get
      tasks <- resources.subAgentTaskStore.loadTasks(parentSid)
      _ <- system.stopAll
      _ <- IO {
        prevNudge.fold(sys.props.remove("nebflow.delegate.standby.nudgeEnabled"))(v =>
          sys.props.put("nebflow.delegate.standby.nudgeEnabled", v)
        )
        ()
      }
    yield
      assert(
        !mailed.exists(_.event.eventType == "completed"),
        s"a compaction failure must NEVER be delivered as completed: ${mailed.map(_.event.eventType)}"
      )
      val failed = mailed.find(_.event.eventType == "failed").getOrElse(fail("no failed terminal delivered"))
      assertEquals(
        failed.event.metadata("failureType").flatMap(_.asString),
        Some(CompactionTerminal.ReasonCode),
        "the terminal metadata must carry the compact_failed reason code"
      )
      assert(
        failed.event.payload.contains(CompactionTerminal.ReasonCode),
        s"the delivered payload must name compact_failed: ${failed.event.payload}"
      )
      // P1：失败轮从 checkpoint 续跑（新 child 收到了恢复指令），不是静默收停。
      assert(cmds.nonEmpty, s"the failed turn must be resumed from its checkpoint, got cmds=$cmds")
      // P0-2：任务行如实结算——failed + 非空 lastError 带原因码。
      val task = tasks.find(_.taskId == childSid).getOrElse(fail("task row missing"))
      assertNotEquals(task.status, "completed", "the task row must not settle completed on a compaction failure")
      assertEquals(task.status, "failed")
      assert(
        task.lastError.exists(_.contains(CompactionTerminal.ReasonCode)),
        s"lastError must be non-empty and name compact_failed, got: ${task.lastError}"
      )
    end for
  }

end BackoffSupervisorEmptyBurnSpec
