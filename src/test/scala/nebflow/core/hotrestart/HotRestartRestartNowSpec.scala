package nebflow.core.hotrestart

import cats.effect.{Deferred, IO, Ref}
import cats.syntax.all.*
import munit.CatsEffectSuite
import nebflow.agent.{AgentLibrary, SharedResources}
import nebflow.core.tools.BgTaskRegistry
import nebflow.core.{RateLimiter, SessionStore}
import nebflow.llm.{LlmInterface, ModelCandidate}
import nebflow.shared.{LlmHandle, PathUtil, ThinkingConfig}

import scala.concurrent.duration.*

/**
 * RestartNow 直接重启（热重启恢复批 2026-11-30）定向验收——进程内注入形态（fake
 * spawn，不 spawn 真实进程、不触碰端口；测试地基与 [[HotRestartSpec]] 同款）。
 *
 * 钉住三条：
 *  - '''EN1''' F5 硬拦：等待型 ∪ persistent 服务型 bg 任务 → 准入即拒绝且**列名**
 *    回报；无 intent、占位释放、准入未关、零广播帧。
 *  - '''EN2''' F1/F4 忙仍直启：在飞 LLM（F4）不排队不等待——秒级写 intent（若误走
 *    排空收敛环，drainDeadlineMs=5s 内绝无 intent，本断言即红）；全程无 draining
 *    帧、准入闸不关闭；后继 readyToBind 回执 → 优雅让渡照常完成。
 *  - '''EN3''' 空闲 RestartNow 同样跳过排空（无 draining 帧、无 15s 观察窗），
 *    成功链与既有语义一致（不销毁后继）。
 *
 * WS/CLI 触发面（waitIdle 缺省 false → RestartNow；`stand restart --hot`）不在
 * 此直测——编排器行为由本 spec 钉住，触发面只是参数映射（三行）。
 */
class HotRestartRestartNowSpec extends CatsEffectSuite:

  override def munitIOTimeout: FiniteDuration = 60.seconds

  private val tempRoot: os.Path = os.pwd / "target" / "test-hot-restart-restartnow"
  private val originalRoot = PathUtil.dataRoot

  PathUtil.setDataRoot(tempRoot)
  os.remove.all(tempRoot)
  os.makeDir.all(tempRoot / "sessions")

  override def afterAll(): Unit =
    PathUtil.setDataRoot(originalRoot)

  override def beforeEach(context: munit.BeforeEach): Unit =
    HotRestart.resetForTest.unsafeRunSync()(using cats.effect.unsafe.implicits.global)
    os.remove.all(tempRoot / "restart")

  override def afterEach(context: munit.AfterEach): Unit =
    HotRestart.resetForTest.unsafeRunSync()(using cats.effect.unsafe.implicits.global)
    LlmInterface.cancelAllInflight().unsafeRunSync()(using cats.effect.unsafe.implicits.global)
    os.remove.all(tempRoot / "restart")

  // ── 基建（与 HotRestartSpec 同款）──────────────────────────────────

  private def mkResources(gatewayShutdown: Deferred[IO, Unit]): IO[SharedResources] =
    for
      dispatcher <- cats.effect.std.Dispatcher.parallel[IO].allocated.map(_._1)
      rateLimiter <- RateLimiter.create()
      tracker <- nebflow.core.FileChangeTracker.create(os.pwd.toString)
      fileLocks <- nebflow.core.tools.FileLockManager.create
      thinkingRef <- Ref.of[IO, ThinkingConfig](ThinkingConfig())
      modelOverrides <- Ref.of[IO, Map[String, ModelCandidate]](Map.empty)
      voiceMuted <- Ref.of[IO, Boolean](false)
    yield SharedResources(
      llm = null.asInstanceOf[LlmHandle[IO]],
      dispatcher = dispatcher,
      sessionStore = SessionStore(tempRoot / "sessions", tempRoot / "tasks"),
      projectRoot = os.pwd,
      thinkingConfigRef = thinkingRef,
      rateLimiter = rateLimiter,
      fileChangeTracker = tracker,
      contextWindow = 100_000,
      agentLibrary = new AgentLibrary(tempRoot / "agents"),
      taskStore = nebflow.core.task.FileTaskStore,
      historyArchiver = null,
      fileLockManager = fileLocks,
      sessionModelOverrides = modelOverrides,
      providerRegistry = null,
      healthMonitor = null,
      actorSystem = null,
      voiceMutedRef = voiceMuted,
      gatewayShutdown = gatewayShutdown
    )

  private def tinyTiming: HotRestart.Timing = HotRestart.Timing(
    c1GraceMs = 50,
    c2DeadlineMs = 3000,
    observeWindowMs = 100,
    drainDeadlineMs = 5000,
    waitIdlePollMs = 50,
    drainPollMs = 20,
    cooldownMs = 5000,
    healthT1SuccessorAliveHoldMs = 50,
    healthT2DoorReceiptMs = 300,
    healthT3PortServingMs = 200,
    healthT4VersionMatchMs = 100,
    healthPollMs = 10
  )

  private def waitUntil(desc: String, timeoutMs: Long = 8000)(cond: IO[Boolean]): IO[Unit] =
    def loop: IO[Unit] = cond.flatMap(if _ then IO.unit else IO.sleep(40.millis) *> loop)
    loop
      .timeout(timeoutMs.millis)
      .handleErrorWith(_ => IO.raiseError(new AssertionError(s"timeout waiting for: $desc")))

  /** Fake spawn 注入：进程存亡/destroy 记账全在测试手中（不 spawn 真实进程）。 */
  private class FakeProcess(aliveAfterGrace: Boolean, destroyed: Ref[IO, Int]) extends HotRestart.SpawnedProcess:
    def pid: Long = 424242L
    def isAlive: IO[Boolean] = IO.pure(aliveAfterGrace)
    def destroy: IO[Unit] = destroyed.update(_ + 1)

  private def mkFakeSpawn(
    aliveAfterGrace: Boolean
  ): IO[(HotRestartIntent => IO[Either[String, HotRestart.SpawnedProcess]], Ref[IO, Int])] =
    Ref.of[IO, Int](0).map { destroyed =>
      val spawnFn: HotRestartIntent => IO[Either[String, HotRestart.SpawnedProcess]] =
        _ => IO.pure(Right(new FakeProcess(aliveAfterGrace, destroyed)))
      (spawnFn, destroyed)
    }

  private def mkBroadcastCapture: IO[(io.circe.Json => IO[Unit], Ref[IO, List[String]])] =
    Ref.of[IO, List[String]](Nil).map { frames =>
      val send: io.circe.Json => IO[Unit] =
        j => frames.update(_ :+ j.hcursor.downField("phase").as[String].getOrElse("?")).void
      (send, frames)
    }

  private def intentFile: os.Path = SuccessorGate.intentPath(tempRoot)

  private def readIntentPhase: IO[Option[String]] =
    SuccessorGate.readIntent(intentFile).map(_.map(_.phase))

  // ── EN1：F5 硬拦（准入即拒，列名回报）──────────────────────────────

  test("EN1: F5 hard-block at admission — waiting ∪ service named, no intent, claim released, zero frames") {
    val run: IO[Unit] =
      for
        shutdownD <- Deferred[IO, Unit]
        res <- mkResources(shutdownD)
        (broadcast, frames) <- mkBroadcastCapture
        hr = new HotRestart(res, res, res.sessionStore, res.gatewayShutdown, 8080, "0.0.0.0", broadcast, tinyTiming)
        _ <- BgTaskRegistry.register("job-en1-wait", "sess-en1", "waiting job", "local")
        _ <- BgTaskRegistry.register("job-en1-svc", "sess-en1", "service job", "local", persistent = true)
        result <- hr.requestRestart("cli", RestartMode.RestartNow)
        _ = assert(result.isLeft, s"F5 must hard-block restart-now: $result")
        _ = assert(result.left.toOption.get.contains("job-en1-wait"), result.left.toOption.get)
        _ = assert(result.left.toOption.get.contains("job-en1-svc"), result.left.toOption.get)
        intentExists <- IO(os.exists(intentFile))
        _ = assertEquals(intentExists, false, "F5 refuse must not write intent")
        claimReleased <- HotRestart.inProgressRef.get
        _ = assertEquals(claimReleased, false, "F5 refuse must release the in-progress claim")
        draining <- HotRestart.isDraining
        _ = assertEquals(draining, false, "F5 refuse must not close admission")
        broadcastFrames <- frames.get
        _ = assertEquals(broadcastFrames, Nil, "admission reject happens before any broadcast")
      yield ()
    run.guarantee(
      BgTaskRegistry.unregister("job-en1-wait") *> BgTaskRegistry.unregister("job-en1-svc")
    )
  }

  // ── EN2：F4 忙仍直启（不排队、不排空、准入不关、让渡照常）─────────

  test("EN2: F4 busy does not queue — intent in seconds, no draining frame, admission open, handover completes") {
    val run: IO[Unit] =
      for
        shutdownD <- Deferred[IO, Unit]
        res <- mkResources(shutdownD)
        (broadcast, frames) <- mkBroadcastCapture
        (spawnFn, _) <- mkFakeSpawn(aliveAfterGrace = true)
        hr = new HotRestart(
          res,
          res,
          res.sessionStore,
          res.gatewayShutdown,
          8080,
          "0.0.0.0",
          broadcast,
          tinyTiming,
          spawnFn
        )
        _ <- LlmInterface.registerInflight(None)
        accepted <- hr.requestRestart("web-ui", RestartMode.RestartNow)
        _ = assertEquals(accepted, Right(()), "restart-now accepts while F4 busy")
        // 直启判据：若误走排空收敛环，F4 恒忙 → drainDeadlineMs=5s 后中止且绝无
        // intent——2s 内见到 intent 即为「跳过排空」的铁证。
        _ <- waitUntil("intent written fast (no settle)", timeoutMs = 2000) {
          readIntentPhase.map(_.isDefined)
        }
        drainingDuring <- HotRestart.isDraining
        _ = assertEquals(drainingDuring, false, "restart-now must NOT close admission")
        phaseFrames <- frames.get
        _ = assert(!phaseFrames.contains("draining"), s"no draining frame in restart-now: $phaseFrames")
        _ = assert(phaseFrames.contains("spawning"), s"orchestration proceeds to spawn: $phaseFrames")
        // 后继回执 → 优雅让渡照常完成
        _ <- SuccessorGate.markPhase(intentFile, "readyToBind")
        _ <- shutdownD.get.timeout(15.seconds)
        drainingAfter <- HotRestart.isDraining
        _ = assertEquals(drainingAfter, false, "restart-now keeps admission open through handover (no settle)")
      yield ()
    run.guarantee(LlmInterface.cancelAllInflight())
  }

  // ── EN3：空闲 RestartNow 同样跳过排空，成功链不变 ──────────────────

  test("EN3: idle restart-now skips settle entirely — no draining frame, success chain intact") {
    for
      shutdownD <- Deferred[IO, Unit]
      res <- mkResources(shutdownD)
      (broadcast, frames) <- mkBroadcastCapture
      (spawnFn, destroyed) <- mkFakeSpawn(aliveAfterGrace = true)
      hr = new HotRestart(
        res,
        res,
        res.sessionStore,
        res.gatewayShutdown,
        8080,
        "0.0.0.0",
        broadcast,
        tinyTiming,
        spawnFn
      )
      accepted <- hr.requestRestart("cli", RestartMode.RestartNow)
      _ = assertEquals(accepted, Right(()))
      _ <- waitUntil("intent written") { readIntentPhase.map(_.isDefined) }
      _ <- SuccessorGate.markPhase(intentFile, "readyToBind")
      _ <- shutdownD.get.timeout(15.seconds)
      phaseFrames <- frames.get
      _ = assert(!phaseFrames.contains("draining"), s"idle restart-now still skips settle: $phaseFrames")
      _ = assert(phaseFrames.contains("spawning"), phaseFrames.toString)
      untouched <- destroyed.get
      _ = assertEquals(untouched, 0, "success path never destroys the successor")
    yield ()
  }

end HotRestartRestartNowSpec
