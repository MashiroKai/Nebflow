package nebflow.agent

import cats.effect.{IO, Ref}
import cats.effect.unsafe.implicits.global
import cats.syntax.all.*
import io.circe.JsonObject
import io.circe.syntax.*
import munit.CatsEffectSuite
import nebflow.actor.{ActorRef, AgentCommand, Behavior, Behaviors}
import nebflow.core.SessionStore
import nebflow.shared.{ContentBlock, Message, MessageRole, PathUtil}

import scala.concurrent.duration.*

/**
 * root 会话 boot 续跑腿 spec（热重启恢复批 2026-12-01，作者令 2026-11-30 22:57
 * 「回到 9.19 那套直接重启 + 断点续跑」；root「在飞」定义见 [[RootSessionRevival]]
 * 头注——转录末轮含未配对工具调用）。
 *
 * 用例：
 *  - R1（绿）：末轮悬挂工具调用 = 在飞（atToolBoundary、注入块 = InterruptedToken
 *    tool_result、transcript 零改——已配对消息一个字节不动）。
 *  - R2/R3/R4（不在飞零触碰）：末轮纯文本 assistant（回合已收尾）/ 末轮 user（回合
 *    未开始）/ 悬挂在中段（旧格式已被文本续过）⇒ 判 None。
 *  - R5（扫描面 + 注入面）：索引里的 Nebula root 会话才入扫；完成的 root / 非 Nebula
 *    会话 / 不在索引的裸转录（delegate 会话形态）都不入候选；命中的会话经注入面起
 *    活体 + 收 ResumeHandoff 载荷（source="resume"、blocks = tool_result 且
 *    InterruptedToken 领头）。
 *  - R6（闸面）：kill-switch（nebflow.root.resume.enabled=false）⇒ 零续跑；
 *    手动闸（nebflow.startup.recovery.manual=true）⇒ 零续跑（用户下一条消息续）。
 *  - R7（预算面）：年龄预算 0 ⇒ 全部按陈旧断点挡住；单 boot 上限 1 ⇒ 截到新者一条。
 */
class RootSessionRevivalSpec extends CatsEffectSuite:

  override def munitIOTimeout: FiniteDuration = 60.seconds

  private val originalRoot = PathUtil.dataRoot

  private val manualProp = "nebflow.startup.recovery.manual"
  private val killProp = "nebflow.root.resume.enabled"
  private val capProp = "nebflow.root.resume.bootCap"
  private val ageProp = "nebflow.root.resume.maxAgeMs"

  private def withProp(name: String, value: Option[String])(body: => Unit): Unit =
    val before = Option(System.getProperty(name))
    try
      value match
        case Some(v) => System.setProperty(name, v)
        case None => System.clearProperty(name)
      body
    finally
      before match
        case Some(v) => System.setProperty(name, v)
        case None => System.clearProperty(name)

  /** withProp 的 IO 版（夹在程序中段用）。 */
  private def withPropIO[A](name: String, value: Option[String])(prog: IO[A]): IO[A] =
    val before = Option(System.getProperty(name))
    IO {
      value match
        case Some(v) => System.setProperty(name, v)
        case None => System.clearProperty(name)
    } *> prog.guarantee(
      IO {
        before match
          case Some(v) => System.setProperty(name, v)
          case None => System.clearProperty(name)
      }
    )

  override def beforeEach(context: munit.BeforeEach): Unit =
    List(manualProp, killProp, capProp, ageProp).foreach(sys.props.remove)

  override def afterEach(context: munit.AfterEach): Unit =
    List(manualProp, killProp, capProp, ageProp).foreach(sys.props.remove)

  override def afterAll(): Unit = PathUtil.setDataRoot(originalRoot)

  /** 末轮悬挂工具调用的转录（引擎死在工具批次中途的盘上形态）。 */
  private def interruptedTranscript: List[Message] = List(
    Message(MessageRole.User, Left("please ask the author")),
    Message(
      MessageRole.Assistant,
      Right(
        List(
          ContentBlock.Text("asking now"),
          // 悬挂 = AskHost（recoverableAskHostOnly 的唯一自动续跑形态：作者等待者）。
          ContentBlock.ToolUse("call-1", "AskHost", JsonObject("question" -> "continue?".asJson))
        )
      )
    )
  )

  /** 给会话登记一条 pending AskHost 账本行（资格闸的对账凭据；journal = 追加 JSONL）。 */
  private def grantAskLedger(sessionId: String, callId: String = "call-1"): IO[Unit] = IO.blocking {
    os.makeDir.all(PathUtil.dataRoot / "askhost")
    os.write.append(
      PathUtil.dataRoot / "askhost" / "ledger.jsonl",
      s"""{"correlationId":"ask-$sessionId-$callId","workerSession":"$sessionId",""" +
        s""""rootSession":"root-x","sourceAgent":"Nebula","toolCallId":"$callId",""" +
        s""""status":"pending","question":"continue?"}\n"""
    )
  }

  /** capture 面：把收到的 AgentCommand 记下来的最小 actor system。 */
  private final case class Capture(
    system: nebflow.actor.ActorSystem,
    received: Ref[IO, List[AgentCommand]]
  )

  private def withCapture(name: String)(body: Capture => IO[Unit]): IO[Unit] =
    // 返回 IO 而非就地跑：调用方（withStore 的外层 lambda）要把它作为自己的 IO 结果
    // 回传——Unit 返回形态会让外层 lambda 退成 Unit（R5–R7 编译错根因）。
    // capture actor 生命周期挂 guarantee（成功失败都收）。
    val system = nebflow.actor.ActorSystem(s"root-resume-$name-${java.util.UUID.randomUUID().toString.take(6)}")
    Ref.of[IO, List[AgentCommand]](Nil).flatMap { received =>
      body(Capture(system, received)).guarantee(system.stopAll.attempt.void)
    }

  private def captureBehavior(capture: Capture): Behavior[AgentCommand] =
    Behaviors.receiveMessage[AgentCommand] { msg =>
      capture.received.update(_ :+ msg).as(captureBehavior(capture))
    }

  /** 注入面等待：tell 是入队即回（fire-and-forget），Ref 读数有竞态——有界轮询到 ≥min 条。 */
  private def waitForInjections(capture: Capture, min: Int): IO[List[AgentCommand.UserInput]] =
    def go(deadline: Long): IO[List[AgentCommand.UserInput]] =
      capture.received.get
        .map(_.collect { case u: AgentCommand.UserInput => u })
        .flatMap { ins =>
          if ins.size >= min || System.currentTimeMillis() >= deadline then IO.pure(ins)
          else IO.sleep(20.millis) *> go(deadline)
        }
    go(System.currentTimeMillis() + 5000L)

  /** 会话盘夹具：真实 SessionStore（临时根），落盘 flush 后可被 loadMessagesForSession 读回。 */
  private final case class StoreFx(store: SessionStore, tmp: os.Path)

  private def withStore(name: String)(body: StoreFx => IO[Unit]): Unit =
    val tmp = os.temp.dir(prefix = s"root-resume-$name")
    PathUtil.setDataRoot(tmp / "data")
    os.makeDir.all(tmp / "sessions")
    os.makeDir.all(tmp / "tasks")
    val io = body(StoreFx(SessionStore(tmp / "sessions", tmp / "tasks"), tmp))
    try io.unsafeRunSync()
    finally
      PathUtil.setDataRoot(originalRoot)
      os.remove.all(tmp)

  private def depsOf(store: SessionStore, capture: Capture): RootSessionRevival.Deps =
    RootSessionRevival.Deps(
      store,
      sid => capture.system.spawn(captureBehavior(capture), s"agent-$sid").asInstanceOf[IO[ActorRef[AgentCommand]]]
    )

  // ── R1：在飞判读（绿） ────────────────────────────────────────────────

  test(
    "R1: tail-unpaired tool call = in flight; injection blocks are InterruptedToken tool_results; transcript untouched"
  ) {
    val transcript = interruptedTranscript
    RootSessionRevival.inFlightPlan(transcript) match
      case None => fail("an interrupted tail tool call must be judged in-flight")
      case Some(plan) =>
        assertEquals(plan.atToolBoundary, true, "the dangling call sits at the transcript tail")
        assertEquals(plan.pending.map(_.toolUseId), List("call-1"), "the pending call is the dangling one")
        val blocks = plan.injectBlocks.getOrElse(Nil)
        assert(blocks.nonEmpty, "injection must ride the tool_result boundary")
        blocks.collectFirst { case r: ContentBlock.ToolResult => r } match
          case None => fail("injection blocks must contain a tool_result for the dangling call")
          case Some(r) =>
            assertEquals(r.toolUseId, "call-1")
            assertEquals(r.isError, Some(true), "the recovered call never produced a real result")
            assert(
              r.content.startsWith(nebflow.core.ResumeHandoff.InterruptedToken),
              s"result text must lead with the machine token, got: ${r.content.take(60)}"
            )
        assertEquals(
          plan.transcript.map(_.role),
          transcript.map(_.role),
          "transcript must pass through untouched (paired messages byte-identical)"
        )
  }

  // ── R2/R3/R4：不在飞零触碰 ────────────────────────────────────────────

  test("R2: completed turn (assistant text last) is not in flight") {
    val transcript = List(
      Message(MessageRole.User, Left("hi")),
      Message(MessageRole.Assistant, Left("all done."))
    )
    assertEquals(RootSessionRevival.inFlightPlan(transcript), None, "a finished turn is not resumed")
  }

  test("R3: turn never started (assistant text then a queued user message last) is not in flight") {
    val transcript = List(
      Message(MessageRole.User, Left("earlier completed ask")),
      Message(MessageRole.Assistant, Left("earlier completed answer")),
      Message(MessageRole.User, Left("queued right before the crash"))
    )
    assertEquals(
      RootSessionRevival.inFlightPlan(transcript),
      None,
      "a queued user message (turn never started) is out of scope this batch — documented open item"
    )
  }

  test("R4: mid-history dangling call (legacy session already continued past it) is not in flight") {
    val transcript = interruptedTranscript :+
      Message(MessageRole.User, Left("[system] The engine process restarted while your task was in flight."))
    assertEquals(
      RootSessionRevival.inFlightPlan(transcript),
      None,
      "a legacy-format session was already continued by a textual notice — no re-injection"
    )
  }

  // ── R5：扫描面 + 注入面 ───────────────────────────────────────────────

  test("R5: scan finds only the interrupted Nebula root session and hands it the ResumeHandoff payload") {
    withStore("scan") { fx =>
      withCapture("scan") { capture =>
        for
          hit <- fx.store.createSession("work session", agentName = Some("Nebula"))
          doneRoot <- fx.store.createSession("another root", agentName = Some("Nebula"))
          other <- fx.store.createSession("standalone non-Nebula", agentName = Some("general"))
          // 命中者：末轮悬挂工具调用。
          _ <- fx.store.saveMessagesForSession(hit.id, interruptedTranscript)
          // 完成 root：末轮已收尾（assistant 文本）。
          _ <- fx.store.saveMessagesForSession(
            doneRoot.id,
            List(
              Message(MessageRole.User, Left("hi")),
              Message(MessageRole.Assistant, Left("done."))
            )
          )
          // 非 Nebula：同形悬挂也不入扫。
          _ <- fx.store.saveMessagesForSession(other.id, interruptedTranscript)
          // 不在索引的裸转录（delegate 会话形态）：零视野。
          _ <- fx.store.saveMessagesForSession("delegate-nebflow-unindexed", interruptedTranscript)
          _ <- grantAskLedger(hit.id)
          _ <- fx.store.flushPendingMessages
          resumed <- RootSessionRevival.resumeAll(depsOf(fx.store, capture))
          _ = assertEquals(resumed, List(hit.id), s"only the interrupted Nebula root resumes; got ${resumed}")
          injections <- waitForInjections(capture, min = 1)
          _ = assertEquals(injections.size, 1, "exactly one resume injection")
          inj = injections.head
          _ = assertEquals(inj.source, Some(nebflow.core.ResumeHandoff.Source), "injection rides the resume source")
          _ = assertEquals(inj.fromUser, false, "not a human turn")
          blocks = inj.blocks.getOrElse(Nil)
          _ = assert(
            blocks.exists { case r: ContentBlock.ToolResult => r.toolUseId == "call-1"; case _ => false },
            "the dangling call gets its tool_result"
          )
        yield ()
      }
    }
  }

  // ── R6：闸面 ─────────────────────────────────────────────────────────

  test("R6: kill-switch off and the manual gate each stop the leg (zero resume)") {
    withStore("gates") { fx =>
      withCapture("gates") { capture =>
        for
          s <- fx.store.createSession("interrupted", agentName = Some("Nebula"))
          _ <- fx.store.saveMessagesForSession(s.id, interruptedTranscript)
          _ <- fx.store.flushPendingMessages
          off <- withPropIO(killProp, Some("false"))(RootSessionRevival.resumeAll(depsOf(fx.store, capture)))
          receivedAfterOff <- capture.received.get
          manual <- withPropIO(manualProp, Some("true"))(RootSessionRevival.resumeAll(depsOf(fx.store, capture)))
          receivedAfterManual <- capture.received.get
          _ = assertEquals(off, Nil, "kill-switch bypasses the whole leg")
          _ = assertEquals(receivedAfterOff, Nil, "no injection under the kill-switch")
          _ = assertEquals(manual, Nil, "manual gate leaves the resume to the user's next message")
          _ = assertEquals(receivedAfterManual, Nil, "no injection under the manual gate")
        yield ()
      }
    }
  }

  // ── R7：预算面 ───────────────────────────────────────────────────────

  test("R7: age budget 0 blocks all breakpoints; bootCap 1 truncates to a single (newest) resume") {
    withStore("budget") { fx =>
      withCapture("budget") { capture =>
        for
          a <- fx.store.createSession("interrupted a", agentName = Some("Nebula"))
          b <- fx.store.createSession("interrupted b", agentName = Some("Nebula"))
          _ <- fx.store.saveMessagesForSession(a.id, interruptedTranscript)
          _ <- fx.store.saveMessagesForSession(b.id, interruptedTranscript)
          _ <- grantAskLedger(a.id)
          _ <- grantAskLedger(b.id)
          _ <- fx.store.flushPendingMessages
          aged <- withPropIO(ageProp, Some("0"))(RootSessionRevival.resumeAll(depsOf(fx.store, capture)))
          receivedAfterAge <- capture.received.get
          capped <- withPropIO(capProp, Some("1"))(RootSessionRevival.resumeAll(depsOf(fx.store, capture)))
          receivedAfterCap <- waitForInjections(capture, min = 1)
          _ = assertEquals(aged, Nil, "age budget 0 = every breakpoint reads stale")
          _ = assertEquals(receivedAfterAge, Nil, "no injection under the age budget")
          _ = assertEquals(capped.size, 1, s"bootCap=1 truncates to one session; got ${capped}")
          _ = assertEquals(receivedAfterCap.size, 1, "exactly one injection under the cap")
        yield ()
      }
    }
  }

end RootSessionRevivalSpec
