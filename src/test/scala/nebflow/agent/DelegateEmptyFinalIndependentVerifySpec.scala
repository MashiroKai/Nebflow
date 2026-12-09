package nebflow.agent

import cats.effect.unsafe.implicits.global
import cats.effect.{Deferred, IO, Ref}
import fs2.Stream
import io.circe.syntax.*
import io.circe.{Json, JsonObject}
import munit.CatsEffectSuite
import nebflow.actor.{ActorRef, ActorSystem, AgentCommand, AgentDef, AgentEvent, AgentKind, AgentRecord, Behaviors}
import nebflow.core.flow.MailQueueStore
import nebflow.core.mail.SessionMailbox
import nebflow.shared.*

import scala.concurrent.duration.*

/**
 * Independent verification suite for #3372 (bug/delegate-empty-final-lifecycle@449930535).
 * Covers:
 *  1. isEmptyBurnCompletion current-turn / current-generation boundary:
 *     - No Assistant message in current turn even when previous turn had final text
 *     - Trailing User/Mail injection vs trailing system bg-accounting note
 *     - Thinking-only, real final text, paired ToolUse+ToolResult + final text
 *  2. All three AgentFinishTurn.finishTurnCont continuation branches (including mailQueue)
 *  3. Multi-hop continuation: no premature Completed, single terminal settlement,
 *     completionTargets preserved without loss or duplication, no tool replay
 *  4. Ordinary provider empty response (Done with no text/thinking) settles failed, not completed
 */
class DelegateEmptyFinalIndependentVerifySpec extends CatsEffectSuite:

  override def munitIOTimeout: FiniteDuration = 120.seconds

  private val tempRoot: os.Path = os.pwd / "target" / "test-defl-independent-verify"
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

  private def emptyDone(): Stream[IO, StreamChunk] =
    Stream(StreamChunk.Done(None, None))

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
      Behaviors.receiveMessage(cmd => record.update(_ :+ cmd).as(loop))
    loop

  private def mkCompletionSpy(
    forwardTo: ActorRef[AgentEvent],
    seen: Ref[IO, List[AgentEvent]]
  ): nebflow.actor.Behavior[AgentEvent] =
    def loop: nebflow.actor.Behavior[AgentEvent] =
      Behaviors.receiveMessage { ev =>
        seen.update(_ :+ ev) *> (forwardTo ! ev).as(loop)
      }
    loop

  private def setupEnv(name: String, llm: LlmHandle[IO]): IO[(ActorSystem, os.Path, SharedResources)] =
    val dir = tempRoot / name
    os.remove.all(dir)
    os.makeDir.all(dir)
    nebflow.core.LlmLogWriter.setEnabled(false)
    val dataDir = dir / "data"
    PathUtil.setDataRoot(dataDir)
    val system = ActorSystem(s"defl-ind-$name-${scala.util.Random.nextInt(100000)}")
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
      description = "independent verify test",
      status = "running",
      retryCount = 0,
      spawnedAt = System.currentTimeMillis(),
      completedAt = None,
      lastError = None,
      source = "delegate"
    )

  // ── 1. Current-turn / current-generation Assistant guard ──────────────────

  test(
    "isEmptyBurnCompletion: current turn with NO Assistant message after a previous turn's final text MUST be empty burn"
  ) {
    val prevTurnFinalThenNewUser = List(
      Message(MessageRole.User, Left("turn 1 prompt")),
      Message(MessageRole.Assistant, Left("turn 1 final answer")),
      Message(MessageRole.User, Left("turn 2 prompt"))
    )
    assert(
      BackoffSupervisor.isEmptyBurnCompletion(prevTurnFinalThenNewUser, None),
      "turn 2 has NO Assistant output at the payload tail; previous turn's Assistant text must NOT satisfy turn 2"
    )

    val prevTurnFinalThenMail = List(
      Message(MessageRole.User, Left("turn 1 prompt")),
      Message(MessageRole.Assistant, Left("turn 1 final answer")),
      Message(MessageRole.User, Left("turn 2 mail")).copy(source = Some("mail"))
    )
    assert(
      BackoffSupervisor.isEmptyBurnCompletion(prevTurnFinalThenMail, None),
      "turn 2 mail with NO Assistant output must NOT be shielded by turn 1's Assistant text"
    )

    // 生产者事实面：同一载荷若由带真实终稿的回合发出（turnFinal 在场）⇒ 非空烧。
    assert(
      !BackoffSupervisor.isEmptyBurnCompletion(
        prevTurnFinalThenMail,
        Some(Message(MessageRole.Assistant, Left("turn 2 real output")))
      ),
      "producer-carried turn-final disambiguates a same-payload continuation tail from an empty new turn"
    )
  }

  test("isEmptyBurnCompletion: paired ToolUse+ToolResult+finalText, thinking-only, producer-carried final") {
    val pairedToolAndFinal = List(
      Message(MessageRole.User, Left("read file")),
      Message(MessageRole.Assistant, Right(List(ContentBlock.ToolUse("t1", "Read", JsonObject.empty)))),
      Message(MessageRole.User, Right(List(ContentBlock.ToolResult("t1", "content")))),
      Message(MessageRole.Assistant, Left("final summary after tool"))
    )
    assert(!BackoffSupervisor.isEmptyBurnCompletion(pairedToolAndFinal, None))
    assert(
      !BackoffSupervisor.isEmptyBurnCompletion(
        pairedToolAndFinal,
        Some(Message(MessageRole.Assistant, Left("final summary after tool")))
      ),
      "producer-carried final with real text is not an empty burn"
    )

    val thinkingThenMailQueue = List(
      Message(MessageRole.User, Left("task")),
      Message(MessageRole.Assistant, Right(List(ContentBlock.Thinking("only thinking", None)))),
      Message(MessageRole.User, Left("queued mail")).copy(source = Some("mail-queue"))
    )
    assert(BackoffSupervisor.isEmptyBurnCompletion(thinkingThenMailQueue, None))
    assert(
      BackoffSupervisor.isEmptyBurnCompletion(
        thinkingThenMailQueue,
        Some(Message(MessageRole.Assistant, Right(List(ContentBlock.Thinking("only thinking", None)))))
      ),
      "producer-carried thinking-only final is an empty burn even with trailing injections"
    )

    val finalThenSystemNote = List(
      Message(MessageRole.User, Left("task")),
      Message(MessageRole.Assistant, Left("done")),
      Message(MessageRole.User, Left("bg accounting note")).copy(source = Some("system"))
    )
    assert(
      !BackoffSupervisor.isEmptyBurnCompletion(finalThenSystemNote, Some(Message(MessageRole.Assistant, Left("done")))),
      "producer-carried final draft wins over a trailing system accounting note"
    )
    assert(
      BackoffSupervisor.isEmptyBurnCompletion(finalThenSystemNote, None),
      "WITHOUT a producer fact, a payload tail that is not an Assistant output is conservatively empty (never scan back)"
    )

    // #3372 二次返修（completion-turn-boundary 批）边界可区分性：同轮尾部注入
    // （生产者带本轮终稿）与真正新轮无输出（无终稿、载荷尾非产出）必须可区分——
    // 区分载体是生产者显式携带的 turnFinal，不是 role/source 序列切分
    // （上一轮返修的 currentTurnMessages 反推已废除）。
    val sameListTwoFacts = List(
      Message(MessageRole.User, Left("turn 1 prompt")),
      Message(MessageRole.Assistant, Left("turn 1 final answer")),
      Message(MessageRole.User, Left("trailing injection")).copy(source = Some("mail"))
    )
    assert(!BackoffSupervisor.isEmptyBurnCompletion(sameListTwoFacts, Some(sameListTwoFacts(1))))
    assert(BackoffSupervisor.isEmptyBurnCompletion(sameListTwoFacts, None))
  }

  // ── 2. Third continuation branch: pendingMailQueueCount > 0 ─────────────

  test("mailQueue continuation after thinking-only turn does NOT emit premature Completed") {
    val gate = Deferred.unsafe[IO, Unit]
    val streams = Ref.unsafe[IO, List[Stream[IO, StreamChunk]]](
      List(
        Stream.eval(gate.get) >> thinkingOnly("thinking before mailQueue drain"),
        textStream("MAIL-QUEUE-CONT-FINAL-OK")
      )
    )
    val llm = new ScriptedLlm(streams)
    val parentSid = "defl-ind-parent-mq"
    val childSid = "delegate-defl-ind-mq"
    val workerDef = AgentDef(name = "Worker", description = "test", tools = List("Read"), systemPrompt = "")

    for
      (system, _, resources) <- setupEnv("mail-queue-cont", llm)
      _ <- resources.sessionStore.getOrCreateSession(parentSid, "parent")
      _ <- resources.subAgentTaskStore.recordTask(mkTask(parentSid, childSid))
      parentCmds <- Ref.of[IO, List[AgentCommand]](Nil)
      parentRef <- system.spawn(mkParentProbe(parentCmds), "parent-probe-mq")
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
          description = "mailQueue continuation test",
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
        "sup-mq"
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
      item = MailQueueItem(
        id = "mq-1",
        from = "parent",
        fromSession = parentSid,
        message = "queued mail follow-up",
        `type` = "INFO",
        timestamp = System.currentTimeMillis()
      )
      _ <- MailQueueStore.append(childSid, item)
      _ <- firstChild ! AgentCommand.MailQueued(item, childSid)
      _ <- IO.sleep(100.millis)
      _ <- gate.complete(())
      _ <- waitUntil(15.seconds)(SessionMailbox.scanPending(parentSid).map(_.nonEmpty))
      _ <- IO.sleep(200.millis)
      mailed <- SessionMailbox.scanPending(parentSid)
      llmCalls <- llm.calls.get
      _ <- system.stopAll
    yield
      assertEquals(llmCalls, 2, "mailQueue continuation turn 2 must execute")
      assertEquals(mailed.size, 1)
      assertEquals(mailed.head.event.eventType, "completed")
      assert(mailed.head.event.payload.contains("MAIL-QUEUE-CONT-FINAL-OK"))
  }

  // ── 3. Multi-hop across all 3 branches + target dedup + no tool replay ────

  test(
    "multi-hop continuation preserves completionTargets without loss/dup, emits Completed once, and does not replay tools"
  ) {
    val dir = tempRoot / "multi-hop"
    os.makeDir.all(dir)
    val probeFile = dir / "probe.txt"
    os.write.over(probeFile, "probe-content")

    val gate1 = Deferred.unsafe[IO, Unit]
    val gate2 = Deferred.unsafe[IO, Unit]
    val gate3 = Deferred.unsafe[IO, Unit]
    val streams = Ref.unsafe[IO, List[Stream[IO, StreamChunk]]](
      List(
        // Call 1: legitimate Read tool call
        Stream(
          StreamChunk.ToolCallChunk(
            ToolCall("tc-read-once", "Read", JsonObject("file_path" -> probeFile.toString.asJson))
          ),
          StreamChunk.Done(None, None)
        ),
        // Call 2: after tool result, thinking-only -> boundaryEvents continuation
        Stream.eval(gate1.get) >> thinkingOnly("thinking 1 -> boundaryEvents"),
        // Call 3: thinking-only -> immediateInput continuation (with same replyTo!)
        Stream.eval(gate2.get) >> thinkingOnly("thinking 2 -> immediateInput"),
        // Call 4: thinking-only -> mailQueue continuation
        Stream.eval(gate3.get) >> thinkingOnly("thinking 3 -> mailQueue"),
        // Call 5: real final text
        textStream("MULTI-HOP-ALL-3-BRANCHES-OK")
      )
    )
    val llm = new ScriptedLlm(streams)
    val parentSid = "defl-ind-parent-mh"
    val childSid = "delegate-defl-ind-mh"
    val workerDef = AgentDef(name = "Worker", description = "test", tools = List("Read"), systemPrompt = "")

    for
      (system, _, resources) <- setupEnv("multi-hop", llm)
      _ <- resources.sessionStore.getOrCreateSession(parentSid, "parent")
      _ <- resources.subAgentTaskStore.recordTask(mkTask(parentSid, childSid))
      parentCmds <- Ref.of[IO, List[AgentCommand]](Nil)
      parentRef <- system.spawn(mkParentProbe(parentCmds), "parent-probe-mh")
      supEvents <- Ref.of[IO, List[AgentEvent]](Nil)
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
          description = "multi-hop test",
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
        "sup-mh"
      )
      supSpy <- system.spawn(mkCompletionSpy(sup, supEvents), "sup-spy-mh")
      _ <- resources.agentRegistry.update(
        _ + (childSid -> AgentRecord(
          childSid,
          firstChild,
          AgentKind.Delegate,
          parentSid,
          Some(parentRef),
          supervisorRef = Some(supSpy)
        ))
      )
      _ <- firstChild ! AgentCommand.UserInput("start work", Some(supSpy), Some("msg-1"))
      // Wait for call 2 (after Read tool executed)
      _ <- waitUntil(10.seconds)(llm.calls.get.map(_ == 2))
      _ <- firstChild ! AgentCommand.ExternalEvent("bash", "completed", "bg done", correlationId = Some("bg-mh"))
      _ <- IO.sleep(80.millis)
      eventsBeforeGate1 <- supEvents.get
      _ <- gate1.complete(())
      // Wait for call 3 (boundaryEvents continuation)
      _ <- waitUntil(10.seconds)(llm.calls.get.map(_ == 3))
      _ <- firstChild ! AgentCommand.ImmediateInput("follow-up", source = Some("mail"))
      _ <- IO.sleep(80.millis)
      eventsBeforeGate2 <- supEvents.get
      _ <- gate2.complete(())
      // Wait for call 4 (immediateInput continuation)
      _ <- waitUntil(10.seconds)(llm.calls.get.map(_ == 4))
      mqItem = MailQueueItem("mq-mh", "parent", parentSid, "mail-q", "INFO", System.currentTimeMillis())
      _ <- MailQueueStore.append(childSid, mqItem)
      _ <- firstChild ! AgentCommand.MailQueued(mqItem, childSid)
      _ <- IO.sleep(80.millis)
      eventsBeforeGate3 <- supEvents.get
      _ <- gate3.complete(())
      _ <- waitUntil(15.seconds)(SessionMailbox.scanPending(parentSid).map(_.nonEmpty))
      _ <- IO.sleep(200.millis)
      allSupEvents <- supEvents.get
      mailed <- SessionMailbox.scanPending(parentSid)
      llmCalls <- llm.calls.get
      _ <- system.stopAll
    yield
      assertEquals(eventsBeforeGate1.count(_.isInstanceOf[AgentEvent.Completed]), 0, "no Completed before gate1")
      assertEquals(eventsBeforeGate2.count(_.isInstanceOf[AgentEvent.Completed]), 0, "no Completed before gate2")
      assertEquals(eventsBeforeGate3.count(_.isInstanceOf[AgentEvent.Completed]), 0, "no Completed before gate3")
      assertEquals(
        allSupEvents.count(_.isInstanceOf[AgentEvent.Completed]),
        1,
        s"Completed must be emitted exactly once, got: $allSupEvents"
      )
      assertEquals(llmCalls, 5, "1 tool call + 3 thinking continuations + 1 final = 5 calls (no tool replay)")
      assertEquals(mailed.size, 1)
      assertEquals(mailed.head.event.eventType, "completed")
      assert(mailed.head.event.payload.contains("MULTI-HOP-ALL-3-BRANCHES-OK"))
  }

  // ── 4. Ordinary provider empty response settles failed, not completed ─────

  test(
    "ordinary provider empty Done stream without continuation retries boundedly and settles failed (never completed)"
  ) {
    val streams = Ref.unsafe[IO, List[Stream[IO, StreamChunk]]](
      List.fill(20)(emptyDone())
    )
    val llm = new ScriptedLlm(streams)
    val parentSid = "defl-ind-parent-empty"
    val childSid = "delegate-defl-ind-empty"
    val workerDef = AgentDef(name = "Worker", description = "test", tools = List("Read"), systemPrompt = "")

    for
      (system, _, resources) <- setupEnv("provider-empty", llm)
      _ <- resources.sessionStore.getOrCreateSession(parentSid, "parent")
      _ <- resources.subAgentTaskStore.recordTask(mkTask(parentSid, childSid))
      parentCmds <- Ref.of[IO, List[AgentCommand]](Nil)
      parentRef <- system.spawn(mkParentProbe(parentCmds), "parent-probe-empty")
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
          description = "provider empty stream test",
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
        "sup-empty"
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
      _ <- waitUntil(20.seconds)(
        resources.subAgentTaskStore
          .loadTasks(parentSid)
          .map(_.find(_.taskId == childSid).exists(_.status == nebflow.core.delegate.DelegateFreeze.TaskStatus))
      )
      _ <- IO.sleep(200.millis)
      mailed <- SessionMailbox.scanPending(parentSid)
      llmCalls <- llm.calls.get
      tasks <- resources.subAgentTaskStore.loadTasks(parentSid)
      _ <- system.stopAll
    yield
      assert(llmCalls >= 3, s"expected bounded retries on empty provider stream, got $llmCalls")
      assertEquals(mailed, Nil)
      assertEquals(
        tasks.find(_.taskId == childSid).map(_.status),
        Some(nebflow.core.delegate.DelegateFreeze.TaskStatus)
      )
  }

  test("BackoffSupervisor: Completed with NO Assistant message in turn 2 must NOT settle completed with turn 1 text") {
    val llm = new ScriptedLlm(Ref.unsafe[IO, List[Stream[IO, StreamChunk]]](List(textStream("retry-ok"))))
    val parentSid = "defl-ind-parent-noasst"
    val childSid = "delegate-defl-ind-noasst"
    val workerDef = AgentDef(name = "Worker", description = "test", tools = List("Read"), systemPrompt = "")
    val staleHistory = List(
      Message(MessageRole.User, Left("turn 1")),
      Message(MessageRole.Assistant, Left("TURN-1-STALE-FINAL-TEXT")),
      Message(MessageRole.User, Left("turn 2 prompt"))
    )

    for
      (system, _, resources) <- setupEnv("no-asst-turn2", llm)
      _ <- resources.sessionStore.getOrCreateSession(parentSid, "parent")
      _ <- resources.subAgentTaskStore.recordTask(mkTask(parentSid, childSid))
      parentCmds <- Ref.of[IO, List[AgentCommand]](Nil)
      parentRef <- system.spawn(mkParentProbe(parentCmds), "parent-probe-noasst")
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
          description = "no assistant in turn 2 test",
          agentName = "Worker",
          subagentId = childSid,
          parentSessionId = parentSid,
          resources = resources,
          initialPrompt = "run task",
          source = "delegate",
          minBackoff = 50.millis,
          maxBackoff = 100.millis,
          maxRestarts = 0
        ),
        "sup-noasst"
      )
      _ <- sup ! AgentEvent.Completed(childSid, staleHistory)
      _ <- waitUntil(10.seconds)(SessionMailbox.scanPending(parentSid).map(_.nonEmpty))
      _ <- IO.sleep(150.millis)
      mailed <- SessionMailbox.scanPending(parentSid)
      _ <- system.stopAll
    yield
      assertEquals(mailed.size, 1)
      assert(
        mailed.head.event.eventType != "completed" && !mailed.head.event.payload.contains("TURN-1-STALE-FINAL-TEXT"),
        s"must NOT settle completed with turn 1's stale text! got eventType=${mailed.head.event.eventType}, payload=${mailed.head.event.payload}"
      )
  }
