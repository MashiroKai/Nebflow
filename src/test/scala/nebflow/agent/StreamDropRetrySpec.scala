package nebflow.agent

import cats.effect.std.Dispatcher
import cats.effect.{IO, Ref}
import fs2.Stream
import io.circe.Json
import munit.CatsEffectSuite
import nebflow.actor.{ActorSystem, AgentCommand, AgentDef, AgentEvent}
import nebflow.core.compact.HistoryArchiver
import nebflow.core.task.FileTaskStore
import nebflow.core.tools.FileLockManager
import nebflow.core.{FileChangeTracker, RateLimiter, SessionStore}
import nebflow.llm.{Fallback, ModelCandidate, ProviderHealthMonitor, RecoverableAbort, StreamDropExhaustedException}
import nebflow.shared.*

import java.io.{EOFException, IOException}
import java.net.ConnectException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/**
 * 第二阶段「流中途断流就地重发」单测 + 集成验收 spec：
 *  1) 单测：Fallback.isStreamReadDrop 精确识别 READING_LENGTH / chunked / EOFException，
 *     明确排除 429 限流、ConnectException、StreamInactivityTimeout、RecoverableAbort；
 *  2) 集成1：断流一次后成功（丢弃内存半截输出、发 streamReset、不污染历史、无重复拼接）；
 *  3) 集成2：连续两次断流后第三次成功（2 次 streamReset、第 3 次完整落盘）；
 *  4) 集成3：连续三次重发仍断流 → 降级进入 ErrorFrozen(Network) / 报错并如实写明「重试 3 次仍断流」；
 *  5) 集成4：429 限流不误判进断流就地重发路径（零 streamReset）。
 */
class StreamDropRetrySpec extends CatsEffectSuite:

  override def munitIOTimeout: FiniteDuration = 60.seconds

  private val tempRoot: os.Path = os.pwd / "target" / "test-stream-drop-retry"
  private val originalRoot = PathUtil.dataRoot

  override def beforeAll(): Unit =
    os.remove.all(tempRoot)
    os.makeDir.all(tempRoot / "agents")
    os.write.over(tempRoot / Branding.configFileName, "{}")
    PathUtil.setDataRoot(tempRoot)
    AgentActor.testStreamDropBackoffMs = Some(10L)

  override def afterAll(): Unit =
    AgentActor.testStreamDropBackoffMs = None
    PathUtil.setDataRoot(originalRoot)
    os.remove.all(tempRoot)

  override def beforeEach(context: munit.BeforeEach): Unit =
    os.remove.all(tempRoot / "sessions")

  private def mkResources(system: ActorSystem, tmp: os.Path, llm: LlmHandle[IO]): IO[SharedResources] =
    for
      dispatcher <- Dispatcher.parallel[IO].allocated.map(_._1)
      rateLimiter <- RateLimiter.create()
      tracker <- FileChangeTracker.create(os.pwd.toString)
      fileLocks <- FileLockManager.create
      thinkingRef <- Ref.of[IO, ThinkingConfig](ThinkingConfig())
      modelOverrides <- Ref.of[IO, Map[String, ModelCandidate]](Map.empty)
      voiceMuted <- Ref.of[IO, Boolean](false)
    yield SharedResources(
      llm = llm,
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

  private def waitUntil(timeout: FiniteDuration, every: FiniteDuration = 25.millis)(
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

  private def dummyMeta(sid: String): LlmMeta =
    LlmMeta(sessionId = sid, agentId = "test", providerId = "test", model = "test", durationMs = 1L)

  // ============================================================
  // 单测：isStreamReadDrop 与 429 限流 / 网络不可达明确区分
  // ============================================================

  test("单测：Fallback.isStreamReadDrop 命中 READING_LENGTH / chunked / EOFException，排除 429 与 ConnectException") {
    val readingLength = new IOException("chunked transfer encoding, state: READING_LENGTH")
    val eof = new EOFException("Unexpected end of stream")
    val wrappedRead = new RuntimeException("stream failed", new IOException("Premature end of chunked stream"))

    assert(Fallback.isStreamReadDrop(readingLength), "READING_LENGTH must be classified as stream read drop")
    assert(Fallback.isStreamReadDrop(eof), "EOFException must be classified as stream read drop")
    assert(Fallback.isStreamReadDrop(wrappedRead), "wrapped chunked IOException must be classified as stream read drop")

    // 429 限流绝不能误判
    val http429 = sttp.client4.HttpError("Too Many Requests", sttp.model.StatusCode.TooManyRequests)
    val rateLimitMsg = new RuntimeException("429 rate limit exceeded")
    val exhausted429 = new FallbackExhaustedError(
      List(
        FallbackAttempt(
          "p",
          "m",
          Some(FailoverReason.RateLimit),
          Some(ErrorPermanence.Transient),
          429,
          1,
          "",
          Some("rate limit")
        )
      )
    )
    assert(!Fallback.isStreamReadDrop(http429), "HTTP 429 must NOT enter stream-drop retry")
    assert(!Fallback.isStreamReadDrop(rateLimitMsg), "rate limit message must NOT enter stream-drop retry")
    assert(!Fallback.isStreamReadDrop(exhausted429), "429 FallbackExhaustedError must NOT enter stream-drop retry")

    // ConnectException / StreamInactivityTimeout / RecoverableAbort 均不误判
    assert(!Fallback.isStreamReadDrop(new ConnectException("Connection refused")))
    assert(!Fallback.isStreamReadDrop(new StreamInactivityTimeout(60_000L, "reading-stream")))
    assert(!Fallback.isStreamReadDrop(new RecoverableAbort("sid")))

    // StreamDropExhaustedException 本身不再命中（防止二次重试），但底层仍可归类为 ConnectionReset
    val exhaustedDrop = new StreamDropExhaustedException("重试 3 次仍断流: READING_LENGTH", readingLength)
    assert(!Fallback.isStreamReadDrop(exhaustedDrop))
    assertEquals(Fallback.classifyError(exhaustedDrop).reason, FailoverReason.ConnectionReset)
  }

  // ============================================================
  // 集成1：断流一次后成功
  // ============================================================

  test("集成1：读流中途断流一次后就地重发成功 — 丢弃半截输出、发 streamReset、不污染历史") {
    val attempts = new AtomicInteger(0)
    val capturedReqs = new CopyOnWriteArrayList[LlmRequest]()
    val wsFrames = new CopyOnWriteArrayList[Json]()

    val llm = new LlmHandle[IO]:
      def send(req: LlmRequest): IO[LlmResponse] =
        IO.pure(LlmResponse("unused", Nil, None, dummyMeta("sd-1")))
      def sendStream(req: LlmRequest, onAttempt: Option[FallbackAttempt => IO[Unit]] = None): Stream[IO, StreamChunk] =
        Stream
          .eval(IO {
            capturedReqs.add(req)
            attempts.incrementAndGet()
          })
          .flatMap {
            case 1 =>
              Stream(
                StreamChunk.ThinkingDelta("half-thinking-1 "),
                StreamChunk.TextDelta("half-output-1 ")
              ) ++ Stream.raiseError[IO](new IOException("chunked transfer encoding, state: READING_LENGTH"))
            case _ =>
              Stream(
                StreamChunk.TextDelta("clean-final-reply"),
                StreamChunk.Done(Some("end_turn"), None)
              )
          }

    val prog = for
      system <- IO(ActorSystem("sd-int-1"))
      resources <- mkResources(system, tempRoot, llm)
      sid = "stream-drop-1"
      replyEvents = new CopyOnWriteArrayList[AgentEvent]()
      replyProbe <- system.spawn(
        {
          def loop: nebflow.actor.Behavior[AgentEvent] =
            nebflow.actor.Behaviors.receiveMessage[AgentEvent] { ev =>
              IO(replyEvents.add(ev)).as(loop)
            }
          loop
        },
        "reply-probe-1"
      )
      agent <- system.spawn(
        AgentActor(
          agentDef = AgentDef(name = "Nebula", description = "root", systemPrompt = "you are root"),
          resources = resources,
          wsSend = j => IO(wsFrames.add(j)).void,
          depth = 0,
          parentRef = None,
          sessionId = Some(sid),
          sessionName = Some("Nebula")
        ),
        s"agent-$sid"
      )
      _ <- agent ! AgentCommand.UserInput("hello", Some(replyProbe))
      _ <- waitUntil(10.seconds)(IO(replyEvents.asScala.exists(_.isInstanceOf[AgentEvent.Completed])))
      frames = wsFrames.asScala.toList
      types = frames.flatMap(_.hcursor.downField("type").as[String].toOption)
      _ = assertEquals(attempts.get(), 2, "must retry once and succeed on 2nd attempt")
      _ = assertEquals(
        capturedReqs.get(0).messages,
        capturedReqs.get(1).messages,
        "retry must re-send exact same boundary messages without partial output"
      )
      _ = assertEquals(types.count(_ == "streamReset"), 1, s"must emit 1 streamReset frame, got: $types")
      _ = assert(!types.contains("frozen"), s"must NOT freeze on recoverable 1st drop, got: $types")
      _ = assert(!types.contains("error"), s"must NOT emit error frame, got: $types")
      saved <- resources.sessionStore.loadMessagesForSession(sid)
      assistantTexts = saved.filter(_.role == MessageRole.Assistant).map(_.content.toString)
      _ = assert(
        assistantTexts.exists(_.contains("clean-final-reply")),
        s"saved history must contain clean final reply: $assistantTexts"
      )
      _ = assert(
        !assistantTexts.exists(_.contains("half-output-1")),
        s"saved history must NOT contain dropped partial text: $assistantTexts"
      )
      _ <- system.stopAll
    yield ()

    prog.unsafeRunSync()
  }

  // ============================================================
  // 集成2：连续两次断流后第三次成功
  // ============================================================

  test("集成2：连续两次读流断流后第三次重发成功 — 发 2 次 streamReset，无半截残留") {
    val attempts = new AtomicInteger(0)
    val wsFrames = new CopyOnWriteArrayList[Json]()

    val llm = new LlmHandle[IO]:
      def send(req: LlmRequest): IO[LlmResponse] =
        IO.pure(LlmResponse("unused", Nil, None, dummyMeta("sd-2")))
      def sendStream(req: LlmRequest, onAttempt: Option[FallbackAttempt => IO[Unit]] = None): Stream[IO, StreamChunk] =
        Stream.eval(IO(attempts.incrementAndGet())).flatMap {
          case 1 =>
            Stream(StreamChunk.TextDelta("drop-part-1 ")) ++
              Stream.raiseError[IO](new IOException("chunked transfer encoding, state: READING_LENGTH"))
          case 2 =>
            Stream(StreamChunk.TextDelta("drop-part-2 ")) ++
              Stream.raiseError[IO](new EOFException("Premature EOF"))
          case _ =>
            Stream(
              StreamChunk.TextDelta("third-attempt-success"),
              StreamChunk.Done(Some("end_turn"), None)
            )
        }

    val prog = for
      system <- IO(ActorSystem("sd-int-2"))
      resources <- mkResources(system, tempRoot, llm)
      sid = "stream-drop-2"
      replyEvents = new CopyOnWriteArrayList[AgentEvent]()
      replyProbe <- system.spawn(
        {
          def loop: nebflow.actor.Behavior[AgentEvent] =
            nebflow.actor.Behaviors.receiveMessage[AgentEvent](ev => IO(replyEvents.add(ev)).as(loop))
          loop
        },
        "reply-probe-2"
      )
      agent <- system.spawn(
        AgentActor(
          agentDef = AgentDef(name = "Nebula", description = "root", systemPrompt = "you are root"),
          resources = resources,
          wsSend = j => IO(wsFrames.add(j)).void,
          depth = 0,
          parentRef = None,
          sessionId = Some(sid),
          sessionName = Some("Nebula")
        ),
        s"agent-$sid"
      )
      _ <- agent ! AgentCommand.UserInput("hello", Some(replyProbe))
      _ <- waitUntil(10.seconds)(IO(replyEvents.asScala.exists(_.isInstanceOf[AgentEvent.Completed])))
      frames = wsFrames.asScala.toList
      resets = frames.filter(_.hcursor.downField("type").as[String].toOption.contains("streamReset"))
      _ = assertEquals(attempts.get(), 3, "must succeed on 3rd attempt (2 drops + 1 success)")
      _ = assertEquals(resets.size, 2, "must emit 2 streamReset frames")
      _ = assertEquals(resets.flatMap(_.hcursor.downField("attempt").as[Int].toOption), List(1, 2))
      saved <- resources.sessionStore.loadMessagesForSession(sid)
      assistantTexts = saved.filter(_.role == MessageRole.Assistant).map(_.content.toString)
      _ = assert(assistantTexts.exists(_.contains("third-attempt-success")))
      _ = assert(!assistantTexts.exists(t => t.contains("drop-part-1") || t.contains("drop-part-2")))
      _ <- system.stopAll
    yield ()

    prog.unsafeRunSync()
  }

  // ============================================================
  // 集成3：连续三次重发仍断流 → 降级冻结/报错并写明「重试 3 次仍断流」
  // ============================================================

  test("集成3：三次重发仍断流 → 走冻结路径并如实写明「重试 3 次仍断流」") {
    val attempts = new AtomicInteger(0)
    val wsFrames = new CopyOnWriteArrayList[Json]()

    val llm = new LlmHandle[IO]:
      def send(req: LlmRequest): IO[LlmResponse] =
        IO.pure(LlmResponse("unused", Nil, None, dummyMeta("sd-3")))
      def sendStream(req: LlmRequest, onAttempt: Option[FallbackAttempt => IO[Unit]] = None): Stream[IO, StreamChunk] =
        Stream.eval(IO(attempts.incrementAndGet())).flatMap { n =>
          Stream(StreamChunk.TextDelta(s"partial-$n ")) ++
            Stream.raiseError[IO](new IOException("chunked transfer encoding, state: READING_LENGTH"))
        }

    val prog = for
      system <- IO(ActorSystem("sd-int-3"))
      resources <- mkResources(system, tempRoot, llm)
      sid = "stream-drop-3"
      agent <- system.spawn(
        AgentActor(
          agentDef = AgentDef(name = "Nebula", description = "root", systemPrompt = "you are root"),
          resources = resources,
          wsSend = j => IO(wsFrames.add(j)).void,
          depth = 0,
          parentRef = None,
          sessionId = Some(sid),
          sessionName = Some("Nebula")
        ),
        s"agent-$sid"
      )
      _ <- agent ! AgentCommand.UserInput("hello", None)
      _ <- waitUntil(10.seconds)(IO {
        wsFrames.asScala.exists(_.hcursor.downField("type").as[String].toOption.contains("frozen"))
      })
      frames = wsFrames.asScala.toList
      resets = frames.filter(_.hcursor.downField("type").as[String].toOption.contains("streamReset"))
      frozenOpt = frames.find(_.hcursor.downField("type").as[String].toOption.contains("frozen"))
      _ = assertEquals(attempts.get(), 4, "1 initial + 3 retries = 4 total calls")
      _ = assertEquals(resets.size, 3, "must emit exactly 3 streamReset frames")
      frozen = frozenOpt.getOrElse(fail("expected agentFrozen frame after 3 exhausted retries"))
      detail = frozen.hcursor.downField("detail").as[String].getOrElse("")
      _ = assert(detail.contains("重试 3 次仍断流"), s"agentFrozen detail must state '重试 3 次仍断流', got: $detail")
      _ <- system.stopAll
    yield ()

    prog.unsafeRunSync()
  }

  // ============================================================
  // 集成4：429 限流不误判进断流重发路径
  // ============================================================

  test("集成4：429 限流不误判进断流就地重发路径 — 零 streamReset") {
    val attempts = new AtomicInteger(0)
    val wsFrames = new CopyOnWriteArrayList[Json]()

    val llm = new LlmHandle[IO]:
      def send(req: LlmRequest): IO[LlmResponse] =
        IO.pure(LlmResponse("unused", Nil, None, dummyMeta("sd-429")))
      def sendStream(req: LlmRequest, onAttempt: Option[FallbackAttempt => IO[Unit]] = None): Stream[IO, StreamChunk] =
        Stream.eval(IO(attempts.incrementAndGet())).flatMap { _ =>
          Stream.raiseError[IO](
            sttp.client4.HttpError("rate limit exceeded", sttp.model.StatusCode.TooManyRequests)
          )
        }

    val prog = for
      system <- IO(ActorSystem("sd-int-429"))
      resources <- mkResources(system, tempRoot, llm)
      sid = "stream-drop-429"
      agent <- system.spawn(
        AgentActor(
          agentDef = AgentDef(name = "Nebula", description = "root", systemPrompt = "you are root"),
          resources = resources,
          wsSend = j => IO(wsFrames.add(j)).void,
          depth = 0,
          parentRef = None,
          sessionId = Some(sid),
          sessionName = Some("Nebula")
        ),
        s"agent-$sid"
      )
      _ <- agent ! AgentCommand.UserInput("hello", None)
      // 429 走 OverloadRetryMax=1 (5s 退避) 后进 agentFrozen，等待超过 6s 观察完整路径
      _ <- waitUntil(15.seconds)(IO {
        wsFrames.asScala.exists(_.hcursor.downField("type").as[String].toOption.contains("frozen"))
      })
      frames = wsFrames.asScala.toList
      types = frames.flatMap(_.hcursor.downField("type").as[String].toOption)
      _ = assert(!types.contains("streamReset"), s"429 rate-limit must NEVER emit streamReset, got: $types")
      _ = assertEquals(attempts.get(), 2, "429 must follow OverloadRetryMax=1 (1 initial + 1 overload retry = 2)")
      _ <- system.stopAll
    yield ()

    prog.unsafeRunSync()
  }
