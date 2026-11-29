package nebflow.agent

import cats.effect.{Deferred, IO, Ref}
import cats.effect.unsafe.implicits.global
import fs2.Stream
import io.circe.{Json, JsonObject}
import io.circe.syntax.*
import munit.CatsEffectSuite
import nebflow.actor.{ActorSystem, AgentCommand, AgentDef, AgentEvent, AgentKind, AgentRecord, Behaviors}
import nebflow.core.flow.MailQueueStore
import nebflow.core.mail.{CompletionDebtStore, SessionMailbox}
import nebflow.shared.*
import nebflow.shared.given

import scala.concurrent.duration.*

/**
 * #3372 二次返修（completion-turn-boundary 批 2026-11-29）独立验收套件。
 *
 * 判据换轨：本轮输出边界不再按 role/source 字符串切分消息序列（上一轮返修的
 * `currentTurnMessages` 已废除）——生产者在完成信号单点（finishTurn `messages
 * :+ Assistant`）显式携带**本轮终稿**（`AgentEvent.Completed.turnFinal`），随两债面
 * （CompletionDebtStore / recordManagedCompletionDebt）落盘，迟到结算（监督者重建
 * 债重放）沿债同字段回流。
 *
 * 验收性质（返修令六条）：
 *  1. 同轮尾部注入 vs 真正新轮无输出可区分（生产者事实载体，非序列反推）；
 *  2. 多跳续跑后合法终稿不丢；
 *  3. 迟到结算不串轮（债重放只认最新一轮终稿，旧轮终稿绝不冒领）；
 *  4. 无输出绝不取旧终稿（含 turnFinal=None 的保守尾部读法）；
 *  5. 只结算一次；
 *  6. 不重放未决工具。
 *
 * 可达性纪律：actor 端到端用例走真 AgentActor + 真 BackoffSupervisor + 真持久邮箱 /
 * 债面（脚本化 LLM 流），不以人工消息列表为唯一证据；纯函数面只作边界矩阵补充
 * （见 DelegateEmptyFinalIndependentVerifySpec / DelegateEmptyFinalLifecycleSpec /
 * BackoffSupervisorEmptyBurnSpec）。
 */
class DelegateCompletionTurnBoundarySpec extends CatsEffectSuite:

  override def munitIOTimeout: FiniteDuration = 120.seconds

  private val tempRoot: os.Path = os.pwd / "target" / "test-delegate-completion-turn-boundary"
  private val originalRoot: os.Path = PathUtil.dataRoot

  override def afterAll(): Unit = PathUtil.setDataRoot(originalRoot)

  // ── harness（与候选独立验证套件同形：真 actor + 脚本化 LLM 流）────────────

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

  private def thinkingOnly(thought: String): Stream[IO, StreamChunk] =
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
      Behaviors.receiveMessage(cmd => record.update(_ :+ cmd).as(loop))
    loop

  private def mkCompletionSpy(
    forwardTo: nebflow.actor.ActorRef[AgentEvent],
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
    val system = ActorSystem(s"dctb-$name-${scala.util.Random.nextInt(100000)}")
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
      description = "completion turn boundary test",
      status = "running",
      retryCount = 0,
      spawnedAt = System.currentTimeMillis(),
      completedAt = None,
      lastError = None,
      source = "delegate"
    )

  private def spawnWorker(
    system: ActorSystem,
    resources: SharedResources,
    sid: String
  ): IO[nebflow.actor.ActorRef[AgentCommand]] =
    system.spawn(
      AgentActor(
        agentDef = AgentDef(name = "Worker", description = "test", tools = List("Read"), systemPrompt = ""),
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

  private def spawnSupervisor(
    system: ActorSystem,
    resources: SharedResources,
    firstChild: nebflow.actor.ActorRef[AgentCommand],
    parentRef: nebflow.actor.ActorRef[AgentCommand],
    parentSid: String,
    childSid: String,
    llm: LlmHandle[IO],
    maxRestarts: Int = 2
  ): IO[nebflow.actor.ActorRef[AgentEvent]] =
    system.spawn(
      BackoffSupervisor(
        childRef = firstChild,
        childSpawnFn = (_, _) => spawnWorker(system, resources, sid = childSid),
        childName = childSid,
        parentRef = Some(parentRef),
        description = "completion turn boundary test",
        agentName = "Worker",
        subagentId = childSid,
        parentSessionId = parentSid,
        resources = resources,
        initialPrompt = "run task",
        source = "delegate",
        minBackoff = 50.millis,
        maxBackoff = 100.millis,
        maxRestarts = maxRestarts
      ),
      s"sup-$childSid-${scala.util.Random.nextInt(100000)}"
    )

  // ── 1. 债面往返与旧格式兼容 ─────────────────────────────────────────────

  test("debt roundtrip carries the producer-carried turn final; legacy debt JSON decodes with turnFinal=None") {
    val llm = new ScriptedLlm(Ref.unsafe[IO, List[Stream[IO, StreamChunk]]](Nil))
    val owner = "dctb-debt-owner"
    val recipient = "dctb-debt-parent"
    for
      (system, _, _) <- setupEnv("debt-roundtrip", llm)
      finalMsg = Message(MessageRole.Assistant, Left("ROUND-AUTHORITATIVE-FINAL"))
      transcript = List(
        Message(MessageRole.User, Left("round input")),
        finalMsg
      )
      ok <- CompletionDebtStore.record(owner, recipient, transcript, turnFinal = Some(finalMsg))
      pending <- CompletionDebtStore.pending(owner)
      // 旧格式（无 turnFinal 字段）解码兼容
      legacyPath = PathUtil.dataRoot / "sessions" / SessionMailbox.safeId(owner) / "completion-debt.json"
      _ <- IO.blocking {
        os.write.over(
          legacyPath,
          Json
            .obj(
              "ownerSessionId" -> owner.asJson,
              "recipientSessionId" -> recipient.asJson,
              "messages" -> List(Message(MessageRole.Assistant, Left("legacy tail final"))).asJson,
              "phase" -> "deliverable".asJson,
              "generation" -> "legacy-gen".asJson
            )
            .noSpaces
        )
      }
      legacy <- CompletionDebtStore.pending(owner)
      _ <- system.stopAll
    yield
      assert(ok, "debt record must succeed")
      pending match
        case Right(Some(debt)) =>
          assertEquals(debt.turnFinal, Some(finalMsg), "turn final must roundtrip through the debt row")
          assertEquals(debt.messages, transcript)
        case other => fail(s"pending debt expected, got $other")
      legacy match
        case Right(Some(debt)) =>
          assertEquals(debt.turnFinal, None, "legacy debt (no turnFinal field) must decode as None")
          assertEquals(debt.messages.head.textContent, "legacy tail final")
        case other => fail(s"legacy debt expected, got $other")
  }

  // ── 2. 续跑面：mail 注入后同轮区分 + 无输出绝不取旧终稿 ─────────────────

  test("mail continuation with a REAL turn-2 output settles completed with turn-2's own final (producer fact wins)") {
    val gate = Deferred.unsafe[IO, Unit]
    val streams = Ref.unsafe[IO, List[Stream[IO, StreamChunk]]](
      List(
        Stream.eval(gate.get) >> textStream("TURN-1-REAL-FINAL"),
        textStream("TURN-2-REAL-OUTPUT-OK")
      )
    )
    val llm = new ScriptedLlm(streams)
    val parentSid = "dctb-parent-real2"
    val childSid = "delegate-dctb-real2"
    for
      (system, _, resources) <- setupEnv("mail-real-turn2", llm)
      _ <- resources.sessionStore.getOrCreateSession(parentSid, "parent")
      _ <- resources.subAgentTaskStore.recordTask(mkTask(parentSid, childSid))
      parentCmds <- Ref.of[IO, List[AgentCommand]](Nil)
      parentRef <- system.spawn(mkParentProbe(parentCmds), "parent-real2")
      firstChild <- spawnWorker(system, resources, childSid)
      sup <- spawnSupervisor(system, resources, firstChild, parentRef, parentSid, childSid, llm)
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
        id = "mq-real2",
        from = "parent",
        fromSession = parentSid,
        message = "mail follow-up",
        `type` = "INFO",
        timestamp = System.currentTimeMillis()
      )
      _ <- MailQueueStore.append(childSid, item)
      _ <- firstChild ! AgentCommand.MailQueued(item, childSid)
      _ <- IO.sleep(80.millis)
      _ <- gate.complete(())
      _ <- waitUntil(15.seconds)(SessionMailbox.scanPending(parentSid).map(_.nonEmpty))
      _ <- IO.sleep(150.millis)
      mailed <- SessionMailbox.scanPending(parentSid)
      llmCalls <- llm.calls.get
      _ <- system.stopAll
    yield
      assertEquals(llmCalls, 2, "mail continuation turn 2 must execute (drain leg emits no Completed)")
      assertEquals(mailed.size, 1, "exactly one terminal receipt")
      assertEquals(mailed.head.event.eventType, "completed")
      assert(
        mailed.head.event.payload.contains("TURN-2-REAL-OUTPUT-OK"),
        s"receipt must carry turn 2's own final (producer-carried), got: ${mailed.head.event.payload}"
      )
      assert(
        !mailed.head.event.payload.contains("TURN-1-REAL-FINAL"),
        "turn 1's text must never ride turn 2's settlement"
      )
  }

  test(
    "mail continuation into an EMPTY turn-2 NEVER settles with turn-1's final: retry nudge lands turn-2's honest output"
  ) {
    val gate1 = Deferred.unsafe[IO, Unit]
    val gate2 = Deferred.unsafe[IO, Unit]
    val streams = Ref.unsafe[IO, List[Stream[IO, StreamChunk]]](
      List(
        Stream.eval(gate1.get) >> textStream("TURN-1-REAL-FINAL-NEVER-REUSE"),
        Stream.eval(gate2.get) >> thinkingOnly("empty burn on the continuation turn"),
        textStream("TURN-2-RETRY-HONEST-OK")
      )
    )
    val llm = new ScriptedLlm(streams)
    val parentSid = "dctb-parent-empty2"
    val childSid = "delegate-dctb-empty2"
    for
      (system, _, resources) <- setupEnv("mail-empty-turn2", llm)
      _ <- resources.sessionStore.getOrCreateSession(parentSid, "parent")
      _ <- resources.subAgentTaskStore.recordTask(mkTask(parentSid, childSid))
      parentCmds <- Ref.of[IO, List[AgentCommand]](Nil)
      parentRef <- system.spawn(mkParentProbe(parentCmds), "parent-empty2")
      firstChild <- spawnWorker(system, resources, childSid)
      sup <- spawnSupervisor(system, resources, firstChild, parentRef, parentSid, childSid, llm)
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
        id = "mq-empty2",
        from = "parent",
        fromSession = parentSid,
        message = "mail follow-up",
        `type` = "INFO",
        timestamp = System.currentTimeMillis()
      )
      _ <- MailQueueStore.append(childSid, item)
      _ <- firstChild ! AgentCommand.MailQueued(item, childSid)
      _ <- IO.sleep(80.millis)
      _ <- gate1.complete(()) // turn 1 ends → mail drain leg → turn 2 starts
      _ <- waitUntil(10.seconds)(llm.calls.get.map(_ == 2))
      _ <- gate2.complete(()) // turn 2 ends EMPTY → empty burn → retry nudge → turn 3
      _ <- waitUntil(15.seconds)(SessionMailbox.scanPending(parentSid).map(_.nonEmpty))
      _ <- IO.sleep(150.millis)
      mailed <- SessionMailbox.scanPending(parentSid)
      llmCalls <- llm.calls.get
      _ <- system.stopAll
    yield
      assertEquals(llmCalls, 3, "turn1 + empty turn2 + retry-nudge turn3 (no tool/output replay)")
      assertEquals(mailed.size, 1, "exactly one terminal receipt")
      assertEquals(mailed.head.event.eventType, "completed")
      assert(
        mailed.head.event.payload.contains("TURN-2-RETRY-HONEST-OK"),
        s"settlement must carry the post-retry honest output, got: ${mailed.head.event.payload}"
      )
      assert(
        !mailed.head.event.payload.contains("TURN-1-REAL-FINAL-NEVER-REUSE"),
        "NO OUTPUT must never take the previous turn's final (the #3372 incident shape)"
      )
  }

  // ── 3. 多跳续跑：合法终稿不丢 + 只结算一次 + 不重放未决工具 ─────────────

  test(
    "multi-hop across boundaryEvents/immediate/mailQueue keeps exactly one settlement carrying the legal final, no tool replay"
  ) {
    val dir = tempRoot / "mh-boundary"
    os.makeDir.all(dir)
    val probeFile = dir / "probe.txt"
    os.write.over(probeFile, "probe-content")

    val gate1 = Deferred.unsafe[IO, Unit]
    val gate2 = Deferred.unsafe[IO, Unit]
    val gate3 = Deferred.unsafe[IO, Unit]
    val streams = Ref.unsafe[IO, List[Stream[IO, StreamChunk]]](
      List(
        Stream(
          StreamChunk.ToolCallChunk(
            ToolCall("tc-mh", "Read", JsonObject("file_path" -> probeFile.toString.asJson))
          ),
          StreamChunk.Done(None, None)
        ),
        Stream.eval(gate1.get) >> thinkingOnly("thinking 1 -> boundaryEvents"),
        Stream.eval(gate2.get) >> thinkingOnly("thinking 2 -> immediateInput"),
        Stream.eval(gate3.get) >> thinkingOnly("thinking 3 -> mailQueue"),
        textStream("MH-LEGAL-FINAL-OK")
      )
    )
    val llm = new ScriptedLlm(streams)
    val parentSid = "dctb-parent-mh"
    val childSid = "delegate-dctb-mh"
    for
      (system, _, resources) <- setupEnv("mh-boundary", llm)
      _ <- resources.sessionStore.getOrCreateSession(parentSid, "parent")
      _ <- resources.subAgentTaskStore.recordTask(mkTask(parentSid, childSid))
      parentCmds <- Ref.of[IO, List[AgentCommand]](Nil)
      parentRef <- system.spawn(mkParentProbe(parentCmds), "parent-mh")
      supEvents <- Ref.of[IO, List[AgentEvent]](Nil)
      firstChild <- spawnWorker(system, resources, childSid)
      sup <- spawnSupervisor(system, resources, firstChild, parentRef, parentSid, childSid, llm)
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
      _ <- waitUntil(10.seconds)(llm.calls.get.map(_ == 2))
      _ <- firstChild ! AgentCommand.ExternalEvent("bash", "completed", "bg done", correlationId = Some("bg-mh"))
      _ <- IO.sleep(80.millis)
      before1 <- supEvents.get
      _ <- gate1.complete(())
      _ <- waitUntil(10.seconds)(llm.calls.get.map(_ == 3))
      _ <- firstChild ! AgentCommand.ImmediateInput("follow-up", source = Some("mail"))
      _ <- IO.sleep(80.millis)
      before2 <- supEvents.get
      _ <- gate2.complete(())
      _ <- waitUntil(10.seconds)(llm.calls.get.map(_ == 4))
      mqItem = MailQueueItem("mq-mh", "parent", parentSid, "mail-q", "INFO", System.currentTimeMillis())
      _ <- MailQueueStore.append(childSid, mqItem)
      _ <- firstChild ! AgentCommand.MailQueued(mqItem, childSid)
      _ <- IO.sleep(80.millis)
      before3 <- supEvents.get
      _ <- gate3.complete(())
      _ <- waitUntil(15.seconds)(SessionMailbox.scanPending(parentSid).map(_.nonEmpty))
      _ <- IO.sleep(150.millis)
      allEvents <- supEvents.get
      mailed <- SessionMailbox.scanPending(parentSid)
      llmCalls <- llm.calls.get
      _ <- system.stopAll
    yield
      assertEquals(before1.count(_.isInstanceOf[AgentEvent.Completed]), 0, "no Completed before hop 1")
      assertEquals(before2.count(_.isInstanceOf[AgentEvent.Completed]), 0, "no Completed before hop 2")
      assertEquals(before3.count(_.isInstanceOf[AgentEvent.Completed]), 0, "no Completed before hop 3")
      assertEquals(
        allEvents.count(_.isInstanceOf[AgentEvent.Completed]),
        1,
        s"exactly one settlement across three continuation hops, got: $allEvents"
      )
      assertEquals(llmCalls, 5, "1 tool + 3 thinking continuations + 1 final (no pending-tool replay)")
      assertEquals(mailed.size, 1)
      assertEquals(mailed.head.event.eventType, "completed")
      assert(mailed.head.event.payload.contains("MH-LEGAL-FINAL-OK"))
  }

  // ── 4. 迟到结算不串轮：债重放只认最新一轮终稿 ───────────────────────────

  test("late settlement (supervisor-restart debt replay) never settles a round-B empty burn with round-A's final") {
    val llm = new ScriptedLlm(
      Ref.unsafe[IO, List[Stream[IO, StreamChunk]]](List(textStream("ROUND-C-POST-REPLAY-OK")))
    )
    val parentSid = "dctb-parent-late"
    val childSid = "delegate-dctb-late"
    val roundATranscript = List(
      Message(MessageRole.User, Left("round a input")),
      Message(MessageRole.Assistant, Left("ROUND-A-STALE-FINAL"))
    )
    val roundBTranscript = List(
      Message(MessageRole.User, Left("round a input")),
      Message(MessageRole.Assistant, Left("ROUND-A-STALE-FINAL")),
      Message(MessageRole.User, Left("round b input")),
      Message(MessageRole.Assistant, Right(List(ContentBlock.Thinking("round b empty burn", None))))
    )
    for
      (system, _, resources) <- setupEnv("late-replay", llm)
      _ <- resources.sessionStore.getOrCreateSession(parentSid, "parent")
      _ <- resources.subAgentTaskStore.recordTask(mkTask(parentSid, childSid))
      // 轮 A 债（真实终稿）→ 轮 B 债覆写（空烧轮终稿 = thinking-only Assistant）：
      // 最新代只认轮 B 的事实。
      _ <- CompletionDebtStore.record(
        childSid,
        parentSid,
        roundATranscript,
        turnFinal = Some(Message(MessageRole.Assistant, Left("ROUND-A-STALE-FINAL")))
      )
      aDebt <- CompletionDebtStore.pending(childSid)
      _ <- CompletionDebtStore.record(
        childSid,
        parentSid,
        roundBTranscript,
        turnFinal = Some(Message(MessageRole.Assistant, Right(List(ContentBlock.Thinking("round b empty burn", None)))))
      )
      bDebt <- CompletionDebtStore.pending(childSid)
      parentCmds <- Ref.of[IO, List[AgentCommand]](Nil)
      parentRef <- system.spawn(mkParentProbe(parentCmds), "parent-late")
      firstChild <- spawnWorker(system, resources, childSid)
      // 监督者重建（模拟监督者重启）：setup 债重放 ⇒ 空烧判据 ⇒ retry ⇒ nudge 轮
      sup <- spawnSupervisor(system, resources, firstChild, parentRef, parentSid, childSid, llm)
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
      _ <- waitUntil(20.seconds)(SessionMailbox.scanPending(parentSid).map(_.nonEmpty))
      _ <- IO.sleep(150.millis)
      mailed <- SessionMailbox.scanPending(parentSid)
      llmCalls <- llm.calls.get
      _ <- system.stopAll
    yield
      aDebt match
        case Right(Some(d)) => assertEquals(d.turnFinal.map(_.textContent), Some("ROUND-A-STALE-FINAL"))
        case other => fail(s"round A debt expected, got $other")
      bDebt match
        case Right(Some(d)) =>
          assert(
            d.generation != aDebt.toOption.flatten.map(_.generation).getOrElse(""),
            "round B must mint a new generation"
          )
          assert(
            d.turnFinal.exists(m => m.role == MessageRole.Assistant && m.textContent.trim.isEmpty),
            "round B's carried final must be the empty burn (thinking-only), not round A's text"
          )
        case other => fail(s"round B debt expected, got $other")
      assertEquals(llmCalls, 1, "replay judges round B empty ⇒ retry nudge turn runs once")
      assertEquals(mailed.size, 1, "exactly one settlement")
      assertEquals(mailed.head.event.eventType, "completed")
      assert(
        mailed.head.event.payload.contains("ROUND-C-POST-REPLAY-OK"),
        s"late settlement must land the post-replay honest output, got: ${mailed.head.event.payload}"
      )
      assert(
        !mailed.head.event.payload.contains("ROUND-A-STALE-FINAL"),
        "late settlement must NEVER carry a previous round's final (no cross-round pickup)"
      )
  }

  test("late settlement delivers a real debt-carried final (legal terminal not lost across supervision restart)") {
    val llm = new ScriptedLlm(Ref.unsafe[IO, List[Stream[IO, StreamChunk]]](Nil))
    val parentSid = "dctb-parent-late-ok"
    val childSid = "delegate-dctb-late-ok"
    val transcript = List(
      Message(MessageRole.User, Left("round input")),
      Message(MessageRole.Assistant, Left("ROUND-REAL-FINAL-DELIVERED"))
    )
    for
      (system, _, resources) <- setupEnv("late-replay-real", llm)
      _ <- resources.sessionStore.getOrCreateSession(parentSid, "parent")
      _ <- resources.subAgentTaskStore.recordTask(mkTask(parentSid, childSid))
      _ <- CompletionDebtStore.record(
        childSid,
        parentSid,
        transcript,
        turnFinal = Some(Message(MessageRole.Assistant, Left("ROUND-REAL-FINAL-DELIVERED")))
      )
      parentCmds <- Ref.of[IO, List[AgentCommand]](Nil)
      parentRef <- system.spawn(mkParentProbe(parentCmds), "parent-late-ok")
      firstChild <- spawnWorker(system, resources, childSid)
      sup <- spawnSupervisor(system, resources, firstChild, parentRef, parentSid, childSid, llm)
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
      _ <- waitUntil(15.seconds)(SessionMailbox.scanPending(parentSid).map(_.nonEmpty))
      _ <- IO.sleep(150.millis)
      mailed <- SessionMailbox.scanPending(parentSid)
      llmCalls <- llm.calls.get
      _ <- system.stopAll
    yield
      assertEquals(llmCalls, 0, "a real-final debt replays to settlement without any new LLM call")
      assertEquals(mailed.size, 1)
      assertEquals(mailed.head.event.eventType, "completed")
      assert(
        mailed.head.event.payload.contains("ROUND-REAL-FINAL-DELIVERED"),
        s"the debt-carried legal final must be delivered, got: ${mailed.head.event.payload}"
      )
  }

end DelegateCompletionTurnBoundarySpec
