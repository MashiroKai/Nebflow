package nebflow.core.tools

import cats.effect.{Deferred, IO, Ref}
import cats.effect.unsafe.implicits.global
import cats.syntax.all.*
import munit.CatsEffectSuite
import nebflow.agent.{AgentLibrary, SharedResources}
import nebflow.core.{RateLimiter, SessionStore}
import nebflow.core.hotrestart.HotRestart
import nebflow.llm.ModelCandidate
import nebflow.shared.{LlmHandle, PathUtil, ThinkingConfig}

import scala.concurrent.duration.*

/**
 * 后台任务 × 热重启生存边界 spec（作者令 2026-11-29「热重启能保护在跑的后台任务
 * 不被中止吗？不能就补缺口」）。
 *
 * 红绿基线（先立证再修）——三条**缺口红**（对齐当前代码编译，断言**期望**行为，
 * 修复前必红）：
 *   - 红①：persistent=true 本地服务型任务**不在**热重启空闲判定里
 *     （BgTaskRegistry.waitingTasks 过滤 !persistent，BgTaskRegistry.scala:663）
 *     ⇒ quiesce 放行 ⇒ 关机钩子（shell.scala:1830）把它当普通会话进程树
 *     best-effort 强杀，无记账、无接管。裁定（作者既有）：不能安全接管的活跃
 *     任务必须**阻止重启并列出原因**。
 *   - 红③：本地后台任务 `open` 只建内存缓冲，**不落任何 start-meta**
 *     （BgTaskOutputDisk meta 只在 finalizeTask 写，BgTaskOutputStore.scala:304）
 *     ⇒ 引擎在任务运行中死亡（kill -9 / 断电 / 停机门强退）⇒ 盘上无账，
 *     REST 输出路由 readFromDisk 因缺 meta 返 None ⇒ 重启后连「曾有什么在跑」
 *     都无从对账。
 *
 * 绿面（修复后本文件补）：restartBlockers 语义矩阵、service 明细、recordPid、
 * 崩溃对账（reconcileInterruptedAtBoot）、门 409（HealthRoutesSpec 侧）。
 */
class BgTaskRestartSurvivalSpec extends CatsEffectSuite:

  override def munitIOTimeout: FiniteDuration = 60.seconds

  private val tempRoot: os.Path = os.pwd / "target" / "test-bg-restart-survival"
  private val originalRoot = PathUtil.dataRoot

  PathUtil.setDataRoot(tempRoot)
  os.remove.all(tempRoot)
  os.makeDir.all(tempRoot / "sessions")

  override def afterAll(): Unit =
    PathUtil.setDataRoot(originalRoot)

  override def afterEach(context: munit.AfterEach): Unit =
    // 全局注册表/落盘面清扫：本 spec 的行不许泄漏进其他 spec 的判定
    BgTaskRegistry.allActiveTasks
      .flatMap(ts => ts.traverse_(t => BgTaskRegistry.unregister(t.jobId)))
      .unsafeRunSync()
    BgTaskOutputStore.disablePersistenceForTest()

  // ── 基建（HotRestartSpec.mkResources 同款最小形态）─────────────────────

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

  // ── 红①：persistent 本地服务型任务必须阻止重启 ─────────────────────────

  test("RED① persistent local service task must make quiesce busy (today: excluded → restart crosses it)"):
    for
      shutdownD <- Deferred[IO, Unit]
      res <- mkResources(shutdownD)
      hr = new HotRestart(res, res, res.sessionStore, res.gatewayShutdown, 8080, "0.0.0.0", _ => IO.unit)
      q0 <- hr.quiesceReport
      _ = println(s"[RED1-diag] baseline: idle=${q0.isIdle} detail='${q0.detail}'")
      _ <- BgTaskRegistry.register("job-svc-red", "sess-red", "dev server", "local", persistent = true)
      q <- hr.quiesceReport
      _ = println(
        s"[RED1-diag] with persistent local: idle=${q.isIdle} waiting=${q.waitingBgTasks} " +
          s"nodes=${q.runningNodes} subtasks=${q.subtasks} turns=${q.activeTurns} llm=${q.inflightLlm}"
      )
      _ <- BgTaskRegistry.unregister("job-svc-red")
    yield assert(
      !q.isIdle,
      s"persistent local task cannot survive a restart (killed by the shutdown hook, no " +
        s"re-takeover) — it must block restart; got idle=true detail='${q.detail}'"
    )

  test("RED①b waiting local task still blocks (unchanged baseline)"):
    for
      shutdownD <- Deferred[IO, Unit]
      res <- mkResources(shutdownD)
      hr = new HotRestart(res, res, res.sessionStore, res.gatewayShutdown, 8080, "0.0.0.0", _ => IO.unit)
      _ <- BgTaskRegistry.register("job-wait-red", "sess-red", "long build", "local")
      q <- hr.quiesceReport
      _ <- BgTaskRegistry.unregister("job-wait-red")
    yield assert(!q.isIdle, s"waiting task must stay busy: ${q.detail}")

  // ── 红③：任务开启即落 start-meta（崩溃对账的账面基础）────────────────────

  test("RED③ opening a bg task must write a running start-meta (today: disk is empty until finalize)"):
    val dataDir = tempRoot / "data-bg-red"
    BgTaskOutputStore.enablePersistence(dataDir)
    val jobId = "job-meta-red"
    BgTaskOutputStore
      .open(
        jobId,
        Some(BgTaskOutputStore.Origin("local", description = "long build", startedAtMs = 123L))
      )
      .unsafeRunSync()
    val dir = BgTaskOutputDisk.dir(dataDir)
    val meta = BgTaskOutputDisk.readMeta(dir, jobId)
    assert(
      meta.exists(_.status == "running"),
      s"a running task must leave a disk ledger so a dead engine's successor can account " +
        s"for it; got: $meta"
    )

  // ── 绿面（修复后语义，逐条对齐作者裁定）──────────────────────────────────

  test("GREEN① restartBlockers matrix: waiting(local+remote) and persistent(local+remote) all block"):
    val ids = List("rb-wait-l", "rb-wait-r", "rb-svc-l", "rb-svc-r")
    for
      _ <- BgTaskRegistry.register("rb-wait-l", "s1", "build", "local")
      _ <- BgTaskRegistry.register("rb-wait-r", "s1", "remote build", "remote")
      _ <- BgTaskRegistry.register("rb-svc-l", "s1", "dev server", "local", persistent = true)
      _ <- BgTaskRegistry.register("rb-svc-r", "s1", "remote server", "remote", persistent = true)
      rows <- BgTaskRegistry.restartBlockers
      _ <- ids.traverse_(BgTaskRegistry.unregister)
    yield assertEquals(
      rows.map(_.jobId).toSet,
      Set("rb-wait-l", "rb-wait-r", "rb-svc-l", "rb-svc-r"),
      "blockers = waiting(local+remote) ∪ persistent(local+remote): after a restart the local side loses " +
        "its wait/cancel/result legs to the remote task — peer-alive is not takeover (#3441 FAIL① ruling)"
    )

  test(
    "GREEN③ start-meta lifecycle: open→running; recordPid patches; finalize flips terminal and keeps pid; late recordPid cannot downgrade"
  ):
    val dataDir = tempRoot / "data-green"
    BgTaskOutputStore.enablePersistence(dataDir)
    val dir = BgTaskOutputDisk.dir(dataDir)
    val jobId = "job-green"
    BgTaskOutputStore
      .open(
        jobId,
        Some(
          BgTaskOutputStore.Origin(
            "local",
            description = "long build",
            startedAtMs = 555L,
            sessionId = Some("sess-green")
          )
        )
      )
      .unsafeRunSync()
    BgTaskOutputStore.recordPid(jobId, 4242L)
    val running = BgTaskOutputDisk.readMeta(dir, jobId)
    assertEquals(running.flatMap(_.pid), Some(4242L), "spawn-landed pid must be patched into the start-meta")
    assertEquals(running.flatMap(_.sessionId), Some("sess-green"))
    assertEquals(running.map(_.status), Some("running"))
    BgTaskOutputStore.finalizeTask(jobId, "completed", Some(0), None).unsafeRunSync()
    val done = BgTaskOutputDisk.readMeta(dir, jobId)
    assertEquals(done.map(_.status), Some("completed"))
    assertEquals(done.flatMap(_.pid), Some(4242L), "terminal meta must keep the recorded pid (crash-accounting trail)")
    BgTaskOutputStore.recordPid(jobId, 5L)
    assertEquals(
      BgTaskOutputDisk.readMeta(dir, jobId).map(_.status),
      Some("completed"),
      "a late pid patch must never downgrade a terminal meta back to running"
    )

  test(
    "GREEN④ boot crash accounting: alive orphan → session ledger + summary; dead/unknown classified; future rows excluded"
  ):
    val dataDir = tempRoot / "data-reconcile"
    BgTaskOutputStore.enablePersistence(dataDir)
    val dir = BgTaskOutputDisk.dir(dataDir)

    def writeStartMeta(
      jobId: String,
      pid: Option[Long],
      sessionId: Option[String],
      desc: String,
      startedAtMs: Long = 1000L
    ): Unit =
      BgTaskOutputDisk.writeMeta(
        dir,
        BgTaskOutputDisk.Meta(
          jobId = jobId,
          status = "running",
          startedAtMs = Some(startedAtMs),
          description = Some(desc),
          kind = Some("local"),
          pid = pid,
          sessionId = sessionId
        )
      )

    // 真实 OS 进程：alive 腿 = ping 自身 ~30s（Windows 无 sleep；destroy 收尾）；
    // dead 腿 = 已退出的 ping 进程 pid。
    val (aliveProc, deadProc) =
      if scala.util.Properties.isWin then
        (
          new ProcessBuilder("cmd", "/c", "ping", "-n", "30", "127.0.0.1").start(),
          new ProcessBuilder("cmd", "/c", "ping", "-n", "1", "127.0.0.1").start()
        )
      else
        (
          new ProcessBuilder("sleep", "30").start(),
          new ProcessBuilder("true").start()
        )
    try
      deadProc.waitFor()
      os.write.over(BgTaskOutputDisk.logPath(dir, "job-alive"), "line-1\nline-2\n", createFolders = true)
      writeStartMeta("job-alive", pid = Some(aliveProc.pid()), sessionId = Some("sess-orph"), desc = "dev server")
      writeStartMeta("job-dead", pid = Some(deadProc.pid()), sessionId = Some("sess-orph2"), desc = "old build")
      writeStartMeta("job-unknown", pid = None, sessionId = Some("sess-orph"), desc = "early task")
      // 本 boot 守卫：startedAtMs 在未来的行 = 本 boot 新任务，不入账
      writeStartMeta(
        "job-future",
        pid = Some(aliveProc.pid()),
        sessionId = Some("sess-orph"),
        desc = "just started",
        startedAtMs = Long.MaxValue / 2
      )

      BgTaskOutputStore.reconcileInterruptedAtBoot.unsafeRunSync()

      val sessOrph = BgTaskLedger.pending("sess-orph").unsafeRunSync()
      val aliveEntry = sessOrph.find(_.jobId == "job-alive")
      assert(
        aliveEntry.exists(_.kind == "orphan"),
        s"alive orphan must land in the owning session ledger; got: $sessOrph"
      )
      assert(
        aliveEntry.flatMap(_.tailSnapshot).exists(_.contains("line-2")),
        s"orphan entry carries the last-known output tail — entry=$aliveEntry all=${sessOrph
            .map(e => (e.jobId, e.tailSnapshot))}"
      )
      assert(sessOrph.exists(_.jobId == "job-unknown"), "unknown-pid orphan is ledgered too (honest unknown)")
      assert(!sessOrph.exists(_.jobId == "job-future"), "this-boot guard excludes future-started rows")

      val summary = io.circe.parser.parse(os.read(dir / "reconcile-latest.json")).getOrElse(io.circe.Json.Null)
      val verdictOf = (id: String) =>
        summary.hcursor
          .downField("tasks")
          .values
          .toList
          .flatten
          .find(_.hcursor.downField("jobId").as[String].toOption.contains(id))
          .flatMap(_.hcursor.downField("verdict").as[String].toOption)
      assertEquals(verdictOf("job-alive"), Some("orphan-alive"))
      assertEquals(verdictOf("job-dead"), Some("died-with-engine"))
      assertEquals(verdictOf("job-unknown"), Some("unknown-pid"))
      assert(verdictOf("job-future").isEmpty, "future row must not be accounted")
      // 幂等：重复对账不翻倍（markOrphaned 按 jobId 原位覆盖）
      BgTaskOutputStore.reconcileInterruptedAtBoot.unsafeRunSync()
      val again = BgTaskLedger.pending("sess-orph").unsafeRunSync()
      assertEquals(again.count(_.jobId == "job-alive"), 1, "repeated boot accounting must not duplicate ledger entries")
    finally
      aliveProc.destroy()
      aliveProc.waitFor()
      ()
    end try
end BgTaskRestartSurvivalSpec
