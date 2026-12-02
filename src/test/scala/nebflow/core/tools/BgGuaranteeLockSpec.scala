package nebflow.core.tools

import cats.effect.{IO, Ref}
import cats.syntax.all.*
import munit.CatsEffectSuite
import nebflow.actor.AgentCommand
import nebflow.agent.{AgentLibrary, CompactionQueueStore, SharedResources}
import nebflow.core.task.FileTaskStore
import nebflow.core.{FileChangeTracker, RateLimiter, SessionStore}
import nebflow.core.compact.HistoryArchiver
import nebflow.llm.{ModelCandidate, ProviderHealthMonitor}
import nebflow.shared.{FallbackAttempt, LlmHandle, LlmRequest, LlmResponse, PathUtil, StreamChunk, ThinkingConfig}

import scala.concurrent.duration.*

/**
 * bgguard 批（fixbgdup 第 2 阶段 · 裁定 2026-12-01 08:45）· 三条**既有保证的锁定绿测**。
 *
 * 第 1 阶段实证（`D:/stand-tmp/stand-fixbgdup/fixture-cases.md` + 引擎日志取证）：
 * 引擎对后台命令从来就是 1:1 执行、单次通知、恢复只记账不复跑。本文件不改产品
 * 代码，把这三条保证钉成显式回归面：
 *
 *   - lock-1 **恰一次完成通知**：一次真实进程终态 ⇒ on_complete 回调恰好一次；
 *   - lock-2 **补投幂等**：同一 correlationId 的补投标记重复落箱 ⇒ 持久注入队只有一条；
 *   - lock-3 **resume 不重放**：引擎死亡遗留的 running 起步账 ⇒ boot 对账只落账面
 *     （BgTaskLedger.markOrphaned ＋汇总），绝不重新执行任何命令（注册表无新任务）。
 */
class BgGuaranteeLockSpec extends CatsEffectSuite:

  override def munitIOTimeout: FiniteDuration = 90.seconds

  private val tempRoot: os.Path = os.pwd / "target" / "test-bg-guarantee-lock"
  private val originalRoot = PathUtil.dataRoot

  PathUtil.setDataRoot(tempRoot)

  override def afterAll(): Unit = PathUtil.setDataRoot(originalRoot)

  override def beforeEach(context: munit.BeforeEach): Unit =
    os.remove.all(tempRoot / "sessions")
    os.remove.all(tempRoot / "bg-task-logs")
    BgTaskOutputStore.disablePersistenceForTest()

  override def afterEach(context: munit.AfterEach): Unit =
    BgTaskRegistry.allActiveTasks
      .flatMap(ts => ts.traverse_(t => BgTaskRegistry.unregister(t.jobId)))
      .unsafeRunSync()
    BgTaskOutputStore.disablePersistenceForTest()

  /** 每 200ms 轮询后台任务健康直至不在跑（真实进程终态），上限 20s。 */
  private def waitUntilDone(shell: ShellSession, jobId: String, budgetMs: Long = 20000): IO[Boolean] =
    IO.sleep(200.millis) *> shell.getBackgroundJobHealth(jobId).flatMap {
      case Some(h) if !h.isAlive => IO.pure(true)
      case _ if budgetMs <= 200  => IO.pure(false)
      case _                     => waitUntilDone(shell, jobId, budgetMs - 200)
    }

  // ── lock-1：恰一次完成通知 ───────────────────────────────────────────

  test("lock-1: 一次真实终态 ⇒ on_complete 恰好回调一次；消费结果不二次触发") {
    val sid = "bg-lock-1"
    for
      counted <- Ref.of[IO, Int](0)
      shell <- ShellSession.forSession(sid)
      _ <- shell.executeBackground(
        "sleep 1",
        jobIdOverride = Some("lock-1-job"),
        description = Some("lock-1 恰一次通知"),
        on_complete = Some(_ => counted.update(_ + 1))
      )
      done <- waitUntilDone(shell, "lock-1-job")
      _ <- IO.sleep(800.millis) // 静置观察是否有第二次回调
      n <- counted.get
      // 消费路径（getBackgroundResult 取走式）也不产生第二次回调
      _ <- shell.getBackgroundResult("lock-1-job").attempt.void
      _ <- IO.sleep(200.millis)
      n2 <- counted.get
      _ <- ShellSession.destroySession(sid).attempt.void
    yield
      assert(done, "the job must complete within the poll budget")
      assertEquals(n, 1, s"completion callback must fire EXACTLY once (got $n)")
      assertEquals(n2, 1, "result consumption must not re-fire the callback")
  }

  // ── lock-2：补投幂等（correlationId 重放不重复投递）──────────────────

  private def fakeLlm: LlmHandle[IO] = new LlmHandle[IO]:
    def send(req: LlmRequest): IO[LlmResponse] = IO.raiseError(new RuntimeException("not expected"))
    def sendStream(
      req: LlmRequest,
      onAttempt: Option[FallbackAttempt => IO[Unit]] = None
    ): fs2.Stream[IO, StreamChunk] =
      fs2.Stream.raiseError[IO](new RuntimeException("not expected"))

  private def mkResources: IO[SharedResources] =
    for
      dispatcher <- cats.effect.std.Dispatcher.parallel[IO].allocated.map(_._1)
      rateLimiter <- RateLimiter.create()
      tracker <- FileChangeTracker.create(os.pwd.toString)
      fileLocks <- FileLockManager.create
      thinkingRef <- Ref.of[IO, ThinkingConfig](ThinkingConfig())
      modelOverrides <- Ref.of[IO, Map[String, ModelCandidate]](Map.empty)
      voiceMuted <- Ref.of[IO, Boolean](false)
      tmp <- IO(os.temp.dir())
    yield SharedResources(
      llm = fakeLlm,
      dispatcher = dispatcher,
      sessionStore = SessionStore(tempRoot / "sessions", tempRoot / "tasks"),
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
      actorSystem = null,
      voiceMutedRef = voiceMuted
    )

  test("lock-2: 同一 correlationId 补投三遍 ⇒ 注入队恰一条；不同 id 各自成行") {
    for
      resources <- mkResources
      meta <- resources.sessionStore.createSession("bg-lock-2")
      evt = AgentCommand.ExternalEvent(
        source = "background-task",
        eventType = "completed",
        payload = "[Background task completed] \"lock-2\":\nTAIL",
        metadata = io.circe.JsonObject("bgTaskId" -> io.circe.Json.fromString("lock-2-job")),
        correlationId = Some("bg-redelivery-lock-2-job")
      )
      evtOther = evt.copy(correlationId = Some("bg-redelivery-lock-2-job-2"))
      // 幂等面 = SharedResources 构造时安装的 BgInboxBackstop.face（生产写点）
      _ <- BgInboxPort.append(meta.id, evt)
      _ <- BgInboxPort.append(meta.id, evt) // 重放（crash-between-steps 形态）
      _ <- BgInboxPort.append(meta.id, evt) // 三重重放仍一条
      _ <- BgInboxPort.append(meta.id, evtOther)
      persisted <- CompactionQueueStore.load(meta.id)
    yield
      val ids = persisted.map(_.events).getOrElse(Nil).flatMap(_.correlationId)
      assertEquals(
        ids.count(_ == "bg-redelivery-lock-2-job"),
        1,
        "replaying the same correlationId must NOT duplicate the inbox row"
      )
      assertEquals(ids.count(_ == "bg-redelivery-lock-2-job-2"), 1, "a different correlationId gets its own row")
  }

  // ── lock-3：resume 不重放（boot 对账只记账）──────────────────────────

  test("lock-3: 引擎死亡遗留的 running 起步账 ⇒ 对账落账面，不重新执行任何命令") {
    val sid = "bg-lock-3"
    val dir = BgTaskOutputDisk.dir(tempRoot)
    os.makeDir.all(dir)
    // 两行「死亡时仍在跑」的起步账：一行无 pid（unknown-pid），一行死 pid（died-with-engine）
    BgTaskOutputDisk.writeMeta(
      dir,
      BgTaskOutputDisk.Meta(
        jobId = "lock3-a",
        status = "running",
        description = Some("崩溃时在跑的 check:static"),
        startedAtMs = Some(System.currentTimeMillis() - 600000L),
        kind = Some("local"),
        sessionId = Some(sid)
      )
    )
    BgTaskOutputDisk.writeMeta(
      dir,
      BgTaskOutputDisk.Meta(
        jobId = "lock3-b",
        status = "running",
        description = Some("崩溃时在跑的 npm ci"),
        startedAtMs = Some(System.currentTimeMillis() - 300000L),
        pid = Some(999999L),
        kind = Some("local"),
        sessionId = Some(sid)
      )
    )
    for
      _ <- IO { BgTaskOutputStore.enablePersistence(tempRoot) }
      _ <- BgTaskOutputStore.reconcileInterruptedAtBoot
      snap <- BgTaskLedger.snapshot(sid)
      summaryExists <- IO(os.exists(dir / "reconcile-latest.json"))
      activeAfter <- BgTaskRegistry.allActiveTasks
    yield
      val orphans = snap.entries.filter(e => e.jobId == "lock3-a" || e.jobId == "lock3-b")
      assertEquals(
        orphans.map(_.kind).toSet,
        Set("orphan"),
        s"both crashed-running rows must be accounted as orphan entries in the session ledger (got: ${snap.entries})"
      )
      assertEquals(orphans.size, 2, "each crashed-running task gets its own orphan row")
      assert(summaryExists, "reconcile summary must be written")
      assert(
        !activeAfter.exists(t => t.jobId == "lock3-a" || t.jobId == "lock3-b"),
        "reconciliation must NEVER re-execute/re-register a crashed task's command (resume 不重放)"
      )
  }
end BgGuaranteeLockSpec
