package nebflow.agent

import cats.effect.{Deferred, IO, Ref}
import cats.effect.unsafe.implicits.global
import fs2.Stream
import io.circe.{Json, JsonObject}
import io.circe.syntax.*
import munit.CatsEffectSuite
import nebflow.actor.{ActorRef, ActorSystem, AgentCommand, AgentDef, AgentEvent, AgentKind, AgentRecord}
import nebflow.core.delegate.ChainStore
import nebflow.core.mail.SessionMailbox
import nebflow.shared.*

import scala.concurrent.duration.*

/**
 * Regression & lifecycle verification for delegate empty-final-turn premature settlement
 * (stand.log:25319-25417):
 *  1. BackoffSupervisor.isEmptyBurnCompletion must inspect the latest Assistant turn output,
 *     never a trailing injected User message or an earlier turn's Assistant text.
 *  2. AgentFinishTurn.finishTurnCont continuation branches (boundaryEvents / immediateInputs /
 *     mailQueue) must NOT emit terminal AgentEvent.Completed before pipeLlmCall; they preserve
 *     owedCompletion until a true terminal returnToIdle, so continuation turns are not killed
 *     and true completion delivers exactly one receipt.
 *  3. Substantive thinking-only failure without continuation retries boundedly up to maxRestarts
 *     and settles as failed (never completed).
 *  4. Explicit cancellation and legitimate tool-using turns do not regress.
 */
class DelegateEmptyFinalLifecycleSpec extends CatsEffectSuite:

  override def munitIOTimeout: FiniteDuration = 120.seconds

  private val tempRoot: os.Path = os.pwd / "target" / "test-delegate-empty-final-lifecycle"
  private val originalRoot: os.Path = PathUtil.dataRoot

  override def afterAll(): Unit = PathUtil.setDataRoot(originalRoot)

  private class ScriptedLlm(streams: Ref[IO, List[Stream[IO, StreamChunk]]]) extends LlmHandle[IO]:
    val calls: Ref[IO, Int] = Ref.unsafe[IO, Int](0)
    def send(req: LlmRequest): IO[LlmResponse] = IO.raiseError(new RuntimeException("send not expected"))

    def sendStream(
      req: LlmRequest,
      onAttempt: Option[FallbackAttempt => IO[Unit]] = None
    ): Stream[IO, StreamChunk] =
      Stream.eval(calls.modify(n => (n + 1, n))).flatMap { n =>
        Stream.eval(streams.get).flatMap { ss =>
          ss.lift(n).getOrElse(Stream.raiseError[IO](new RuntimeException(s"unexpected stream call #$n")))
        }
      }

  private def thinkingOnly(thought: String = "reasoning only..."): Stream[IO, StreamChunk] =
    Stream(StreamChunk.ThinkingDelta(thought), StreamChunk.Done(None, None))

  private def textStream(s: String): Stream[IO, StreamChunk] =
    Stream(StreamChunk.TextDelta(s), StreamChunk.Done(None, None))

  private def waitUntil(timeout: FiniteDuration, every: FiniteDuration = 25.millis)(cond: IO[Boolean]): IO[Unit] =
    def go(deadline: Long): IO[Unit] =
      cond.flatMap {
        case true => IO.unit
        case false =>
          if System.currentTimeMillis() >= deadline then
            IO.raiseError(new AssertionError(s"waitUntil: condition not met within $timeout"))
          else IO.sleep(every) >> go(deadline)
      }
    go(System.currentTimeMillis() + timeout.toMillis)

  private def mkParentProbe(record: Ref[IO, List[AgentCommand]]): nebflow.actor.Behavior[AgentCommand] =
    def loop: nebflow.actor.Behavior[AgentCommand] =
      nebflow.actor.Behaviors.receiveMessage(cmd => record.update(_ :+ cmd).as(loop))
    loop

  private def setupEnv(name: String, llm: LlmHandle[IO]): IO[(ActorSystem, os.Path, SharedResources)] =
    val dir = tempRoot / name
    os.remove.all(dir)
    os.makeDir.all(dir)
    nebflow.core.LlmLogWriter.setEnabled(false)
    val dataDir = dir / "data"
    PathUtil.setDataRoot(dataDir)
    val system = ActorSystem(s"defl-$name-${scala.util.Random.nextInt(100000)}")
    for
      resources <- SpecResources.mkResources(system, dir / "res", llm)
      _ <- IO.blocking {
        os.write.over(
          PathUtil.configJsonWritePath(dataDir),
          """{"safety":{"defaultMode":"auto-all"}}""",
          createFolders = true
        )
        val workerDir = dir / "res" / "agents" / "Worker"
        os.makeDir.all(workerDir)
        os.write.over(
          workerDir / "agent.json",
          """{"name":"Worker","displayName":"Worker","description":"test worker","tools":["Read"]}"""
        )
      }
    yield (system, dir, resources)

  private def mkTask(parentSid: String, childSid: String): SubAgentTask =
    SubAgentTask(
      taskId = childSid,
      parentSessionId = parentSid,
      agentName = "Worker",
      prompt = "do supervised work",
      description = "delegate empty-final lifecycle test",
      status = "running",
      retryCount = 0,
      spawnedAt = System.currentTimeMillis(),
      completedAt = None,
      lastError = None,
      source = "delegate"
    )

  // ── 1. Pure guard tests ───────────────────────────────────────────────────

  test("isEmptyBurnCompletion ignores trailing injected User messages and inspects latest Assistant output") {
    // #3372 二次返修（2026-11-29，completion-turn-boundary 批）：判据不再按
    // role/source 切分轮次——turnFinal=None（无生产者事实的载荷）走保守尾部读法
    // （尾条 Assistant 才算本轮产出，绝不回扫旧终稿）；带生产者终稿的形态用
    // turnFinal=Some(...) 表达。真实 Completed 载荷的尾部恒为本轮追加的最终
    // Assistant（finishTurn 单点构造），system 记账注入不进完成载荷（它落在
    // 发信之后的 idle 底座），故「真实终稿+尾缀记账」的合法形态以 turnFinal
    // 携带表达。
    val thinkingThenInjectedUser = List(
      Message(MessageRole.User, Left("initial task")),
      Message(MessageRole.Assistant, Right(List(ContentBlock.Thinking("long thought", None)))),
      Message(MessageRole.User, Left("[background task finished: ok]")).copy(source = Some("external"))
    )
    assert(
      BackoffSupervisor.isEmptyBurnCompletion(thinkingThenInjectedUser, None),
      "thinking-only current output (payload tail is an injected User) must be detected as empty burn"
    )
    assert(
      BackoffSupervisor.isEmptyBurnCompletion(
        thinkingThenInjectedUser,
        Some(Message(MessageRole.Assistant, Right(List(ContentBlock.Thinking("long thought", None)))))
      ),
      "producer-carried thinking-only final draft is an empty burn regardless of trailing injections"
    )

    val oldTextThenThinkingThenUser = List(
      Message(MessageRole.User, Left("turn 1")),
      Message(MessageRole.Assistant, Left("old turn text")),
      Message(MessageRole.User, Left("turn 2")),
      Message(MessageRole.Assistant, Right(List(ContentBlock.Thinking("empty turn 2", None)))),
      Message(MessageRole.User, Left("injected event")).copy(source = Some("external"))
    )
    assert(
      BackoffSupervisor.isEmptyBurnCompletion(oldTextThenThinkingThenUser, None),
      "old turn Assistant text must not mask a thinking-only current turn (no backward scan)"
    )

    val userOnlyNoAssistant = List(Message(MessageRole.User, Left("prompt without assistant")))
    assert(
      BackoffSupervisor.isEmptyBurnCompletion(userOnlyNoAssistant, None),
      "payload tail with no Assistant output must be treated as empty burn (never take an older final)"
    )

    val realFinal = Message(MessageRole.Assistant, Left("real final answer"))
    val realTextThenSystemNote = List(
      Message(MessageRole.User, Left("task")),
      realFinal,
      Message(MessageRole.User, Left("bg accounting note")).copy(source = Some("system"))
    )
    assert(
      !BackoffSupervisor.isEmptyBurnCompletion(realTextThenSystemNote, Some(realFinal)),
      "producer-carried real final draft (trailing system accounting note in the payload) is NOT an empty burn"
    )
  }

  // ── 2. Boundary-event continuation after thinking-only turn ───────────────

  test("boundaryEvents continuation after thinking-only turn does NOT emit premature Completed or kill turn 2") {
    val gate = Deferred.unsafe[IO, Unit]
    val streams = Ref.unsafe[IO, List[Stream[IO, StreamChunk]]](
      List(
        Stream.eval(gate.get) >> thinkingOnly("thinking before boundary event"),
        textStream("CONTINUATION-FINAL-TEXT-OK")
      )
    )
    val llm = new ScriptedLlm(streams)
    val parentSid = "defl-parent-1"
    val childSid = "delegate-defl-1"
    val workerDef = AgentDef(name = "Worker", description = "test", tools = List("Read"), systemPrompt = "")

    for
      (system, _, resources) <- setupEnv("boundary-cont", llm)
      _ <- resources.sessionStore.getOrCreateSession(parentSid, "parent")
      _ <- resources.subAgentTaskStore.recordTask(mkTask(parentSid, childSid))
      parentCmds <- Ref.of[IO, List[AgentCommand]](Nil)
      parentRef <- system.spawn(mkParentProbe(parentCmds), "parent-probe-1")
      supVar <- Ref.of[IO, Option[ActorRef[AgentEvent]]](None)
      spawnActor = (sid: String) =>
        system.spawn(
          AgentActor(
            agentDef = workerDef,
            resources = resources,
            wsSend = (_: Json) => IO.unit,
            depth = 0,
            parentRef = None,
            sessionId = Some(sid),
            sessionName = Some("Worker"),
            safetyMode = "auto-all"
          ),
          s"$sid-${scala.util.Random.nextInt(100000)}"
        )
      firstChild <- spawnActor(childSid)
      sup <- system.spawn(
        BackoffSupervisor(
          childRef = firstChild,
          childSpawnFn = (_, _) => spawnActor(childSid),
          childName = childSid,
          parentRef = Some(parentRef),
          description = "boundary continuation test",
          agentName = "Worker",
          subagentId = childSid,
          parentSessionId = parentSid,
          resources = resources,
          initialPrompt = "run task",
          source = "delegate",
          minBackoff = 50.millis,
          maxBackoff = 100.millis,
          maxRestarts = 2
        ),
        "sup-1"
      )
      _ <- supVar.set(Some(sup))
      _ <- resources.agentRegistry.update(
        _ + (childSid -> AgentRecord(
          childSid,
          firstChild,
          AgentKind.Delegate,
          parentSid,
          Some(parentRef),
          supervisorRef = Some(sup)
        ))
      )
      _ <- firstChild ! AgentCommand.UserInput("start work", Some(sup), Some("msg-1"))
      // Wait until turn 1 is inside ScriptedLlm (blocked on gate), then inject an ExternalEvent
      _ <- waitUntil(10.seconds)(llm.calls.get.map(_ == 1))
      _ <- firstChild ! AgentCommand.ExternalEvent(
        source = "bash",
        eventType = "completed",
        payload = "background job output ready",
        correlationId = Some("bg-1")
      )
      _ <- IO.sleep(100.millis)
      _ <- gate.complete(())
      // Wait for parent mailbox receipt
      _ <- waitUntil(15.seconds)(SessionMailbox.scanPending(parentSid).map(_.nonEmpty))
      _ <- IO.sleep(200.millis)
      mailed <- SessionMailbox.scanPending(parentSid)
      llmCalls <- llm.calls.get
      tasks <- resources.subAgentTaskStore.loadTasks(parentSid)
      _ <- system.stopAll
    yield
      assertEquals(llmCalls, 2, "continuation turn 2 must execute without being killed or respawning")
      assertEquals(mailed.size, 1, s"exactly one terminal receipt expected, got: ${mailed.map(_.event.eventType)}")
      assertEquals(mailed.head.event.eventType, "completed")
      assert(
        mailed.head.event.payload.contains("CONTINUATION-FINAL-TEXT-OK"),
        s"receipt must carry turn 2 final text, got: ${mailed.head.event.payload}"
      )
      assert(
        !mailed.head.event.payload.contains("no-final-text"),
        s"receipt must NOT be a premature no-final-text settlement: ${mailed.head.event.payload}"
      )
      assertEquals(tasks.find(_.taskId == childSid).map(_.status), Some("completed"))
  }

  // ── 3. ImmediateInput continuation after thinking-only turn ───────────────

  test("immediateInput continuation after thinking-only turn preserves completion until turn 2 finishes") {
    val gate = Deferred.unsafe[IO, Unit]
    val streams = Ref.unsafe[IO, List[Stream[IO, StreamChunk]]](
      List(
        Stream.eval(gate.get) >> thinkingOnly("thinking before immediate input"),
        textStream("IMMEDIATE-CONT-FINAL-OK")
      )
    )
    val llm = new ScriptedLlm(streams)
    val parentSid = "defl-parent-2"
    val childSid = "delegate-defl-2"
    val workerDef = AgentDef(name = "Worker", description = "test", tools = List("Read"), systemPrompt = "")

    for
      (system, _, resources) <- setupEnv("immediate-cont", llm)
      _ <- resources.sessionStore.getOrCreateSession(parentSid, "parent")
      _ <- resources.subAgentTaskStore.recordTask(mkTask(parentSid, childSid))
      parentCmds <- Ref.of[IO, List[AgentCommand]](Nil)
      parentRef <- system.spawn(mkParentProbe(parentCmds), "parent-probe-2")
      spawnActor = (sid: String) =>
        system.spawn(
          AgentActor(
            agentDef = workerDef,
            resources = resources,
            wsSend = (_: Json) => IO.unit,
            depth = 0,
            parentRef = None,
            sessionId = Some(sid),
            sessionName = Some("Worker"),
            safetyMode = "auto-all"
          ),
          s"$sid-${scala.util.Random.nextInt(100000)}"
        )
      firstChild <- spawnActor(childSid)
      sup <- system.spawn(
        BackoffSupervisor(
          childRef = firstChild,
          childSpawnFn = (_, _) => spawnActor(childSid),
          childName = childSid,
          parentRef = Some(parentRef),
          description = "immediate continuation test",
          agentName = "Worker",
          subagentId = childSid,
          parentSessionId = parentSid,
          resources = resources,
          initialPrompt = "run task",
          source = "delegate",
          minBackoff = 50.millis,
          maxBackoff = 100.millis,
          maxRestarts = 2
        ),
        "sup-2"
      )
      _ <- resources.agentRegistry.update(
        _ + (childSid -> AgentRecord(
          childSid,
          firstChild,
          AgentKind.Delegate,
          parentSid,
          Some(parentRef),
          supervisorRef = Some(sup)
        ))
      )
      _ <- firstChild ! AgentCommand.UserInput("start work", Some(sup), Some("msg-1"))
      _ <- waitUntil(10.seconds)(llm.calls.get.map(_ == 1))
      _ <- firstChild ! AgentCommand.ImmediateInput("follow-up instruction", source = Some("mail"))
      _ <- IO.sleep(100.millis)
      _ <- gate.complete(())
      _ <- waitUntil(15.seconds)(SessionMailbox.scanPending(parentSid).map(_.nonEmpty))
      _ <- IO.sleep(200.millis)
      mailed <- SessionMailbox.scanPending(parentSid)
      llmCalls <- llm.calls.get
      _ <- system.stopAll
    yield
      assertEquals(llmCalls, 2, "immediate-input continuation turn 2 must execute")
      assertEquals(mailed.size, 1, s"exactly one receipt expected, got: ${mailed.map(_.event.eventType)}")
      assertEquals(mailed.head.event.eventType, "completed")
      assert(
        mailed.head.event.payload.contains("IMMEDIATE-CONT-FINAL-OK"),
        s"receipt must carry turn 2 text, got: ${mailed.head.event.payload}"
      )
  }

  // ── 4. Substantive thinking-only failure: bounded retries, never completed ──

  test(
    "substantive thinking-only failure without continuation retries boundedly and settles failed (never completed)"
  ) {
    val streams = Ref.unsafe[IO, List[Stream[IO, StreamChunk]]](
      List.fill(5)(thinkingOnly("stuck in thinking"))
    )
    val llm = new ScriptedLlm(streams)
    val parentSid = "defl-parent-3"
    val childSid = "delegate-defl-3"
    val workerDef = AgentDef(name = "Worker", description = "test", tools = List("Read"), systemPrompt = "")

    for
      (system, _, resources) <- setupEnv("bounded-fail", llm)
      _ <- resources.sessionStore.getOrCreateSession(parentSid, "parent")
      _ <- resources.subAgentTaskStore.recordTask(mkTask(parentSid, childSid))
      parentCmds <- Ref.of[IO, List[AgentCommand]](Nil)
      parentRef <- system.spawn(mkParentProbe(parentCmds), "parent-probe-3")
      spawnActor = (sid: String) =>
        system.spawn(
          AgentActor(
            agentDef = workerDef,
            resources = resources,
            wsSend = (_: Json) => IO.unit,
            depth = 0,
            parentRef = None,
            sessionId = Some(sid),
            sessionName = Some("Worker"),
            safetyMode = "auto-all"
          ),
          s"$sid-${scala.util.Random.nextInt(100000)}"
        )
      firstChild <- spawnActor(childSid)
      sup <- system.spawn(
        BackoffSupervisor(
          childRef = firstChild,
          childSpawnFn = (_, _) => spawnActor(childSid),
          childName = childSid,
          parentRef = Some(parentRef),
          description = "bounded empty burn fail test",
          agentName = "Worker",
          subagentId = childSid,
          parentSessionId = parentSid,
          resources = resources,
          initialPrompt = "run task",
          source = "delegate",
          minBackoff = 50.millis,
          maxBackoff = 100.millis,
          maxRestarts = 2
        ),
        "sup-3"
      )
      _ <- resources.agentRegistry.update(
        _ + (childSid -> AgentRecord(
          childSid,
          firstChild,
          AgentKind.Delegate,
          parentSid,
          Some(parentRef),
          supervisorRef = Some(sup)
        ))
      )
      _ <- firstChild ! AgentCommand.UserInput("start work", Some(sup), Some("msg-1"))
      _ <- waitUntil(20.seconds)(SessionMailbox.scanPending(parentSid).map(_.nonEmpty))
      _ <- IO.sleep(200.millis)
      mailed <- SessionMailbox.scanPending(parentSid)
      llmCalls <- llm.calls.get
      tasks <- resources.subAgentTaskStore.loadTasks(parentSid)
      _ <- system.stopAll
    yield
      assertEquals(llmCalls, 3, "1 initial + 2 retries = 3 bounded LLM calls")
      assertEquals(mailed.size, 1)
      assertEquals(mailed.head.event.eventType, "failed")
      assert(!mailed.exists(_.event.eventType == "completed"))
      assertEquals(tasks.find(_.taskId == childSid).map(_.status), Some("failed"))
  }

  // ── 5. Legitimate tool turn & explicit cancel do not regress ──────────────

  test("legitimate tool turn completes with exactly one receipt and explicit cancel settles cancelled") {
    // 5a: legitimate tool call followed by final text
    val dir = tempRoot / "tool-ok"
    os.makeDir.all(dir)
    val probeFile = dir / "probe.txt"
    os.write.over(probeFile, "hello-tool")
    val toolStreams = Ref.unsafe[IO, List[Stream[IO, StreamChunk]]](
      List(
        Stream(
          StreamChunk.ToolCallChunk(
            ToolCall("tc-read-1", "Read", JsonObject("file_path" -> probeFile.toString.asJson))
          ),
          StreamChunk.Done(None, None)
        ),
        textStream("TOOL-TURN-FINAL-OK")
      )
    )
    val toolLlm = new ScriptedLlm(toolStreams)
    val parentSidA = "defl-parent-4a"
    val childSidA = "delegate-defl-4a"
    val workerDef = AgentDef(name = "Worker", description = "test", tools = List("Read"), systemPrompt = "")

    val testTool = for
      (system, _, resources) <- setupEnv("tool-ok", toolLlm)
      _ <- resources.sessionStore.getOrCreateSession(parentSidA, "parent")
      _ <- resources.subAgentTaskStore.recordTask(mkTask(parentSidA, childSidA))
      parentCmds <- Ref.of[IO, List[AgentCommand]](Nil)
      parentRef <- system.spawn(mkParentProbe(parentCmds), "parent-probe-4a")
      spawnActor = (sid: String) =>
        system.spawn(
          AgentActor(
            agentDef = workerDef,
            resources = resources,
            wsSend = (_: Json) => IO.unit,
            depth = 0,
            parentRef = None,
            sessionId = Some(sid),
            sessionName = Some("Worker"),
            safetyMode = "auto-all"
          ),
          s"$sid-${scala.util.Random.nextInt(100000)}"
        )
      firstChild <- spawnActor(childSidA)
      sup <- system.spawn(
        BackoffSupervisor(
          childRef = firstChild,
          childSpawnFn = (_, _) => spawnActor(childSidA),
          childName = childSidA,
          parentRef = Some(parentRef),
          description = "tool turn test",
          agentName = "Worker",
          subagentId = childSidA,
          parentSessionId = parentSidA,
          resources = resources,
          initialPrompt = "read file",
          source = "delegate",
          minBackoff = 50.millis,
          maxBackoff = 100.millis,
          maxRestarts = 2
        ),
        "sup-4a"
      )
      _ <- resources.agentRegistry.update(
        _ + (childSidA -> AgentRecord(
          childSidA,
          firstChild,
          AgentKind.Delegate,
          parentSidA,
          Some(parentRef),
          supervisorRef = Some(sup)
        ))
      )
      _ <- firstChild ! AgentCommand.UserInput("read file", Some(sup), Some("msg-1"))
      _ <- waitUntil(15.seconds)(SessionMailbox.scanPending(parentSidA).map(_.nonEmpty))
      _ <- IO.sleep(150.millis)
      mailed <- SessionMailbox.scanPending(parentSidA)
      _ <- system.stopAll
    yield
      assertEquals(mailed.size, 1)
      assertEquals(mailed.head.event.eventType, "completed")
      assert(mailed.head.event.payload.contains("TOOL-TURN-FINAL-OK"))

    // 5b: explicit cancel
    val parentSidB = "defl-parent-4b"
    val childSidB = "delegate-defl-4b"
    val gateB = Deferred.unsafe[IO, Unit]
    val cancelLlm = new ScriptedLlm(
      Ref.unsafe[IO, List[Stream[IO, StreamChunk]]](List(Stream.eval(gateB.get) >> textStream("never")))
    )
    val testCancel = for
      (system, _, resources) <- setupEnv("cancel-ok", cancelLlm)
      _ <- resources.sessionStore.getOrCreateSession(parentSidB, "parent")
      _ <- resources.subAgentTaskStore.recordTask(mkTask(parentSidB, childSidB))
      parentCmds <- Ref.of[IO, List[AgentCommand]](Nil)
      parentRef <- system.spawn(mkParentProbe(parentCmds), "parent-probe-4b")
      spawnActor = (sid: String) =>
        system.spawn(
          AgentActor(
            agentDef = workerDef,
            resources = resources,
            wsSend = (_: Json) => IO.unit,
            depth = 0,
            parentRef = None,
            sessionId = Some(sid),
            sessionName = Some("Worker"),
            safetyMode = "auto-all"
          ),
          s"$sid-${scala.util.Random.nextInt(100000)}"
        )
      firstChild <- spawnActor(childSidB)
      sup <- system.spawn(
        BackoffSupervisor(
          childRef = firstChild,
          childSpawnFn = (_, _) => spawnActor(childSidB),
          childName = childSidB,
          parentRef = Some(parentRef),
          description = "cancel test",
          agentName = "Worker",
          subagentId = childSidB,
          parentSessionId = parentSidB,
          resources = resources,
          initialPrompt = "work",
          source = "delegate",
          minBackoff = 50.millis,
          maxBackoff = 100.millis,
          maxRestarts = 2
        ),
        "sup-4b"
      )
      _ <- sup ! AgentEvent.Cancelled(childSidB, "user requested cancel")
      _ <- waitUntil(10.seconds)(SessionMailbox.scanPending(parentSidB).map(_.nonEmpty))
      _ <- IO.sleep(150.millis)
      mailed <- SessionMailbox.scanPending(parentSidB)
      _ <- gateB.complete(()).attempt
      _ <- system.stopAll
    yield
      assertEquals(mailed.size, 1)
      assertEquals(mailed.head.event.eventType, "cancelled")

    testTool *> testCancel
  }
