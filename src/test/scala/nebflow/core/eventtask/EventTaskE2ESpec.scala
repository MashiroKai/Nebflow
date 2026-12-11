package nebflow.core.eventtask

import cats.effect.IO
import com.sun.net.httpserver.{HttpExchange, HttpHandler, HttpServer}
import io.circe.Json
import munit.CatsEffectSuite
import nebflow.actor.AgentCommand
import nebflow.core.SessionStorePort
import nebflow.core.tools.{EventTaskTool, ScheduleTool, ToolContext}
import nebflow.shared.{SessionMeta, UiMessage}

import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicReference
import scala.collection.mutable.ListBuffer

class EventTaskE2ESpec extends CatsEffectSuite:

  private def newTempDir(name: String): IO[os.Path] = IO.blocking {
    val dir = os.temp.dir(prefix = s"eventtask-e2e-$name-")
    dir
  }

  private def cleanupDir(dir: os.Path): IO[Unit] = IO.blocking {
    if os.exists(dir) then
      scala.util.Try {
        java.nio.file.Files.walk(dir.toNIO).forEach { p =>
          scala.util.Try(java.nio.file.Files.setAttribute(p, "dos:readonly", false))
        }
        os.remove.all(dir)
      }
      ()
  }

  private def fakeSessionStore(
    activeId: String = "s1",
    knownSessions: Set[String] = Set("s1", "s2")
  ): SessionStorePort =
    new SessionStorePort:
      def getSessionMeta(id: String): IO[Option[SessionMeta]] =
        if knownSessions.contains(id) then IO.pure(Some(SessionMeta(id, id, 0L, 0L, false)))
        else IO.pure(None)
      def getActiveId: IO[String] = IO.pure(activeId)
      def appendUiMessages(sessionId: String, msgs: List[UiMessage]): IO[Unit] = IO.unit
      def getFolderName(folderId: String): Option[String] = None
      def flushPendingUiWrites: IO[Unit] = IO.unit
      def flushPendingMessages: IO[Unit] = IO.unit
      def getUiMessages(sessionId: String, offset: Int, limit: Int): IO[(List[UiMessage], Int)] =
        IO.pure((Nil, 0))

  private def mkService(
    storeDir: os.Path,
    routed: ListBuffer[(String, AgentCommand.ExternalEvent)],
    clockRef: () => Long,
    bootAtMs: Long,
    sessionStore: SessionStorePort = fakeSessionStore()
  ): EventTaskService =
    val store = new EventTaskStore(storeDir)
    new EventTaskService(
      dispatcher = null,
      store = store,
      routeToAgent = (sid, ev) => IO.delay { routed += ((sid, ev)) }.void,
      broadcast = _ => IO.unit,
      sessionStore = sessionStore,
      clock = clockRef,
      bootAtMs = bootAtMs
    )

  test("E2E-1 定时: create -> engine injects [事件任务] -> restart does not re-fire"):
    var nowMs = 1_765_400_000_000L
    val routed = ListBuffer.empty[(String, AgentCommand.ExternalEvent)]
    for
      dir <- newTempDir("sched")
      store1 = new EventTaskStore(dir)
      svc1 = mkService(dir, routed, () => nowMs, bootAtMs = nowMs)
      task = EventTask.create(
        title = "每日站会提醒",
        content = "请同步今日进展",
        targetSessionId = "s1",
        kind = EventTaskKind.Scheduled,
        triggerSpec = EventTriggerSpec.Scheduled(nowMs - 1000L, repeat = None),
        now = nowMs - 5000L,
        id = "e2e-sched-1"
      )
      _ <- store1.create(task)
      _ <- svc1.fireDueTasks()
      _ = assertEquals(routed.size, 1)
      _ = assert(routed.head._2.payload.contains("[事件任务"), s"payload=${routed.head._2.payload}")
      _ = assert(routed.head._2.payload.contains("每日站会提醒"))
      // Restart: fresh store + fresh service on same disk dir
      _ = routed.clear()
      _ = nowMs += 60_000L
      svc2 = mkService(dir, routed, () => nowMs, bootAtMs = nowMs)
      _ <- svc2.fireDueTasks()
      reloaded <- new EventTaskStore(dir).findById("e2e-sched-1")
      _ <- cleanupDir(dir)
    yield
      assertEquals(routed.size, 0)
      assertEquals(reloaded, None)

  test("E2E-2 条件: sh sentinel exit code flips -> met injects; unmet re-checks and auto-PAUSED after TTL"):
    var nowMs = 1_765_400_000_000L
    val routed = ListBuffer.empty[(String, AgentCommand.ExternalEvent)]
    for
      dir <- newTempDir("cond")
      sentinel = dir / "sentinel.flag"
      store = new EventTaskStore(dir)
      svc = mkService(dir, routed, () => nowMs, bootAtMs = nowMs)
      probeCmd = s"test -f '${sentinel.toString.replace("\\", "/")}'"
      tFlip = EventTask.create(
        title = "哨兵文件监控",
        content = "哨兵就绪",
        targetSessionId = "s1",
        kind = EventTaskKind.Conditional,
        triggerSpec = EventTriggerSpec.Conditional(
          ConditionalProbeKind.ShellProbe,
          probeCmd,
          intervalMs = 10_000L,
          nextCheckAt = nowMs - 1000L
        ),
        now = nowMs - 5000L,
        id = "e2e-cond-flip"
      )
      tTtl = EventTask.create(
        title = "超时自动暂停监控",
        content = "永不满足",
        targetSessionId = "s1",
        kind = EventTaskKind.Conditional,
        triggerSpec = EventTriggerSpec.Conditional(
          ConditionalProbeKind.ShellProbe,
          "exit 1",
          intervalMs = 10_000L,
          nextCheckAt = nowMs - 1000L
        ),
        now = nowMs - 5000L,
        id = "e2e-cond-ttl"
      )
      _ <- store.create(tFlip)
      _ <- store.create(tTtl)
      // Tick 1: both unmet -> 0 fires, nextTriggerAt deferred
      _ <- svc.fireDueTasks()
      _ = assertEquals(routed.size, 0)
      deferredFlip <- store.findById("e2e-cond-flip")
      _ = assert(deferredFlip.flatMap(_.nextTriggerAt).exists(_ > nowMs))
      // Create sentinel file & advance past re-check interval -> tFlip fires, tTtl still unmet
      _ <- IO.blocking(os.write(sentinel, "ok"))
      _ = nowMs += 15_000L
      _ <- svc.fireDueTasks()
      _ = assertEquals(routed.size, 1)
      _ = assert(routed.head._2.payload.contains("哨兵文件监控"))
      // Advance past 24h TTL -> tTtl auto-PAUSED
      _ = routed.clear()
      _ = nowMs += 25L * 3_600_000L
      _ <- svc.fireDueTasks()
      ttlAfter <- store.findById("e2e-cond-ttl")
      _ <- cleanupDir(dir)
    yield
      assertEquals(routed.size, 0)
      assertEquals(ttlAfter.map(_.status), Some(EventTaskStatus.Paused))
      assert(ttlAfter.flatMap(_.lastResultSummary).exists(_.contains("24")))

  test("E2E-3 git-tip: real temp git repo tip move -> single fire -> restart preserves baseline"):
    var nowMs = 1_765_400_000_000L
    val routed = ListBuffer.empty[(String, AgentCommand.ExternalEvent)]
    def git(repo: os.Path, args: String*): String =
      os.proc("git" +: args).call(cwd = repo).out.trim()

    for
      dir <- newTempDir("gittip")
      repo = dir / "repo"
      _ <- IO.blocking {
        os.makeDir.all(repo)
        git(repo, "init")
        git(repo, "config", "user.email", "e2e@stand.local")
        git(repo, "config", "user.name", "E2E")
        os.write(repo / "README.md", "v1\n")
        git(repo, "add", ".")
        git(repo, "commit", "-m", "init")
      }
      sha1 <- IO.blocking(git(repo, "rev-parse", "HEAD"))
      store1 = new EventTaskStore(dir / "store")
      svc1 = mkService(dir / "store", routed, () => nowMs, bootAtMs = nowMs)
      task = EventTask.create(
        title = "仓库新提交哨兵",
        content = "检测到新 commit",
        targetSessionId = "s1",
        kind = EventTaskKind.Conditional,
        triggerSpec = EventTriggerSpec.Conditional(
          ConditionalProbeKind.GitTip,
          s"git-tip:${repo.toString}",
          intervalMs = 5_000L,
          nextCheckAt = nowMs - 1000L,
          repeat = Some("hourly")
        ),
        now = nowMs - 5000L,
        id = "e2e-gittip-1"
      )
      _ <- store1.create(task)
      // Eval 1: establishes baseline sha1, does NOT fire
      _ <- svc1.fireDueTasks()
      _ = assertEquals(routed.size, 0)
      afterBase <- store1.findById("e2e-gittip-1")
      _ = assertEquals(
        afterBase.map(_.triggerSpec).collect { case c: EventTriggerSpec.Conditional => c.conditionState }.flatten,
        Some(sha1)
      )
      // Make new commit sha2 and advance to next check
      _ <- IO.blocking {
        os.write.over(repo / "README.md", "v2\n")
        git(repo, "add", ".")
        git(repo, "commit", "-m", "second")
      }
      sha2 <- IO.blocking(git(repo, "rev-parse", "HEAD"))
      _ = assert(sha1 != sha2)
      _ = nowMs += 3_600_000L
      _ <- svc1.fireDueTasks()
      _ = assertEquals(routed.size, 1)
      _ = assert(routed.head._2.payload.contains("仓库新提交哨兵"))
      // Restart with new service on same store -> baseline is sha2, next hour with no commit does NOT fire
      _ = routed.clear()
      _ = nowMs += 3_600_000L
      svc2 = mkService(dir / "store", routed, () => nowMs, bootAtMs = nowMs)
      _ <- svc2.fireDueTasks()
      afterRestart <- new EventTaskStore(dir / "store").findById("e2e-gittip-1")
      _ <- cleanupDir(dir)
    yield
      assertEquals(routed.size, 0)
      assertEquals(
        afterRestart.map(_.triggerSpec).collect { case c: EventTriggerSpec.Conditional => c.conditionState }.flatten,
        Some(sha2)
      )

  test("E2E-4 合并触发: two due tasks in same session on same tick -> single merged injection"):
    var nowMs = 1_765_400_000_000L
    val routed = ListBuffer.empty[(String, AgentCommand.ExternalEvent)]
    for
      dir <- newTempDir("merge")
      store = new EventTaskStore(dir)
      svc = mkService(dir, routed, () => nowMs, bootAtMs = nowMs)
      t1 = EventTask.create(
        title = "合并任务甲",
        content = "内容甲",
        targetSessionId = "s1",
        kind = EventTaskKind.Scheduled,
        triggerSpec = EventTriggerSpec.Scheduled(nowMs - 2000L),
        now = nowMs - 5000L,
        id = "e2e-m1"
      )
      t2 = EventTask.create(
        title = "合并任务乙",
        content = "内容乙",
        targetSessionId = "s1",
        kind = EventTaskKind.Scheduled,
        triggerSpec = EventTriggerSpec.Scheduled(nowMs - 1000L),
        now = nowMs - 5000L,
        id = "e2e-m2"
      )
      _ <- store.create(t1)
      _ <- store.create(t2)
      _ <- svc.fireDueTasks()
      _ <- cleanupDir(dir)
    yield
      assertEquals(routed.size, 1)
      assertEquals(routed.head._2.eventType, "trigger-batch")
      assert(routed.head._2.payload.contains("合并触发"))
      assert(routed.head._2.payload.contains("合并任务甲"))
      assert(routed.head._2.payload.contains("合并任务乙"))

  test("E2E-5 停机补跑: shutdown across due time -> restart -> catchup fire with note"):
    val createdAt = 1_765_400_000_000L
    val scheduledAt = createdAt + 60_000L
    val rebootAt = createdAt + 180_000L
    val routed = ListBuffer.empty[(String, AgentCommand.ExternalEvent)]
    for
      dir <- newTempDir("catchup")
      store = new EventTaskStore(dir)
      t = EventTask.create(
        title = "停机补跑任务",
        content = "补跑执行",
        targetSessionId = "s1",
        kind = EventTaskKind.Scheduled,
        triggerSpec = EventTriggerSpec.Scheduled(scheduledAt, repeat = None),
        now = createdAt,
        id = "e2e-catchup-1"
      )
      _ <- store.create(t)
      // Engine restarts after scheduledAt (bootAtMs = rebootAt > scheduledAt)
      svc = mkService(dir, routed, () => rebootAt, bootAtMs = rebootAt)
      _ <- svc.fireDueTasks()
      _ <- cleanupDir(dir)
    yield
      assertEquals(routed.size, 1)
      assert(routed.head._2.payload.contains("补跑"), s"payload=${routed.head._2.payload}")

  test("E2E-6 空转降频: 3 fires with zero tool activity -> downfreq + reviewFlag"):
    var nowMs = 1_765_400_000_000L
    val routed = ListBuffer.empty[(String, AgentCommand.ExternalEvent)]
    for
      dir <- newTempDir("idle")
      _ <- SessionToolActivity.resetForSpec()
      // Record tool activity BEFORE the first fire so idleSince returns Some(true)
      _ <- SessionToolActivity.recordAt("s1", nowMs - 10_000L)
      store = new EventTaskStore(dir)
      svc = mkService(dir, routed, () => nowMs, bootAtMs = nowMs)
      t = EventTask.create(
        title = "每小时巡检",
        content = "巡检",
        targetSessionId = "s1",
        kind = EventTaskKind.Scheduled,
        triggerSpec = EventTriggerSpec.Scheduled(nowMs - 1000L, repeat = Some("hourly")),
        now = nowMs - 5000L,
        id = "e2e-idle-1"
      )
      _ <- store.create(t)
      // Fire 1 (lastFiredAt was None -> streak unchanged, sets lastFiredAt = nowMs)
      _ <- svc.fireDueTasks()
      // Fire 2 (+1h): idleSince(lastFiredAt) = true -> streak = 1
      _ = nowMs += 3_600_000L
      _ <- svc.fireDueTasks()
      // Fire 3 (+1h): streak = 2
      _ = nowMs += 3_600_000L
      _ <- svc.fireDueTasks()
      // Fire 4 (+1h): streak = 3 >= threshold -> downfreq hourly -> daily + reviewFlag = true
      _ = nowMs += 3_600_000L
      _ <- svc.fireDueTasks()
      finalTask <- store.findById("e2e-idle-1")
      _ <- SessionToolActivity.resetForSpec()
      _ <- cleanupDir(dir)
    yield
      assertEquals(finalTask.map(_.idleStreak), Some(3))
      assertEquals(finalTask.map(_.reviewFlag), Some(true))
      assertEquals(finalTask.flatMap(_.repeatPattern), Some("daily"))

  test("E2E-7 hook 增强: probe stdout injected with truncation + sh edge mode fires only on state transition"):
    var nowMs = 1_765_400_000_000L
    val routed = ListBuffer.empty[(String, AgentCommand.ExternalEvent)]
    for
      dir <- newTempDir("hook-enhance")
      flag = dir / "edge.flag"
      flagPath = flag.toString.replace("\\", "/")
      store = new EventTaskStore(dir)
      svc = mkService(dir, routed, () => nowMs, bootAtMs = nowMs)
      // 1) Payload delivery + truncation protection
      tPayload = EventTask.create(
        title = "探针载荷透传",
        content = "检查输出",
        targetSessionId = "s1",
        kind = EventTaskKind.Conditional,
        triggerSpec = EventTriggerSpec.Conditional(
          ConditionalProbeKind.ShellProbe,
          "printf 'CI_GREEN_BETA3_%01200d' 1",
          intervalMs = 5_000L,
          nextCheckAt = nowMs - 1000L
        ),
        now = nowMs - 5000L,
        id = "e2e-hook-payload"
      )
      _ <- store.create(tPayload)
      _ <- svc.fireDueTasks()
      _ = assertEquals(routed.size, 1)
      payloadMsg = routed.head._2.payload
      _ = assert(payloadMsg.contains("探针输出："), s"payload=$payloadMsg")
      _ = assert(payloadMsg.contains("CI_GREEN_BETA3_"), s"payload=$payloadMsg")
      _ = assert(payloadMsg.contains("...(truncated)"), s"expected truncation marker in $payloadMsg")
      _ <- store.cancel("e2e-hook-payload", nowMs)
      _ = routed.clear()
      // 2) sh edge mode: unmet -> met (fire 1) -> met (no fire) -> unmet (no fire) -> met (fire 2)
      tEdge = EventTask.create(
        title = "边沿触发哨兵",
        content = "状态跃迁通知",
        targetSessionId = "s1",
        kind = EventTaskKind.Conditional,
        triggerSpec = EventTriggerSpec.Conditional(
          ConditionalProbeKind.ShellProbe,
          s"test -f '$flagPath' && echo EDGE_UP",
          intervalMs = 5_000L,
          nextCheckAt = nowMs - 1000L,
          repeat = Some("hourly"),
          probeMode = Some("edge")
        ),
        now = nowMs - 5000L,
        id = "e2e-hook-edge"
      )
      _ <- store.create(tEdge)
      // Tick 1: flag absent -> unmet -> 0 fires, conditionState = Some("unmet")
      _ <- svc.fireDueTasks()
      _ = assertEquals(routed.size, 0)
      s1 <- store.findById("e2e-hook-edge")
      _ = assertEquals(
        s1.map(_.triggerSpec).collect { case c: EventTriggerSpec.Conditional => c.conditionState }.flatten,
        Some("unmet")
      )
      // Tick 2: flag created -> unmet -> met -> fires once with EDGE_UP stdout
      _ <- IO.blocking(os.write(flag, "1"))
      _ = nowMs += 3_600_000L
      _ <- svc.fireDueTasks()
      _ = assertEquals(routed.size, 1)
      _ = assert(routed.head._2.payload.contains("EDGE_UP"))
      s2 <- store.findById("e2e-hook-edge")
      _ = assertEquals(
        s2.map(_.triggerSpec).collect { case c: EventTriggerSpec.Conditional => c.conditionState }.flatten,
        Some("met")
      )
      // Tick 3: flag still present (met -> met) -> NO fire
      _ = routed.clear()
      _ = nowMs += 3_600_000L
      _ <- svc.fireDueTasks()
      _ = assertEquals(routed.size, 0)
      // Tick 4: flag removed (met -> unmet) -> NO fire, state resets to unmet
      _ <- IO.blocking(os.remove(flag))
      _ = nowMs += 3_600_000L
      _ <- svc.fireDueTasks()
      _ = assertEquals(routed.size, 0)
      s4 <- store.findById("e2e-hook-edge")
      _ = assertEquals(
        s4.map(_.triggerSpec).collect { case c: EventTriggerSpec.Conditional => c.conditionState }.flatten,
        Some("unmet")
      )
      // Tick 5: flag recreated (unmet -> met) -> fires once again!
      _ <- IO.blocking(os.write(flag, "2"))
      _ = nowMs += 3_600_000L
      _ <- svc.fireDueTasks()
      _ <- cleanupDir(dir)
    yield assertEquals(routed.size, 1)

  test("E2E-9 真实场景锚点: Beta3 CI local HTTP curl probe -> deferred while running, fires once on success"):
    var nowMs = 1_765_400_000_000L
    val routed = ListBuffer.empty[(String, AgentCommand.ExternalEvent)]
    val ciBody = new AtomicReference[String]("""{"status":"running","build":"beta3"}""")
    val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext(
      "/ci",
      new HttpHandler:
        override def handle(ex: HttpExchange): Unit =
          val bytes = ciBody.get().getBytes(StandardCharsets.UTF_8)
          ex.getResponseHeaders.add("Content-Type", "application/json")
          ex.sendResponseHeaders(200, bytes.length.toLong)
          val osOut = ex.getResponseBody
          osOut.write(bytes)
          osOut.close()
    )
    server.start()
    val port = server.getAddress.getPort
    val probeCmd =
      s"""curl -sf --noproxy 127.0.0.1 http://127.0.0.1:$port/ci | grep -q success"""

    val run =
      for
        dir <- newTempDir("beta3-ci")
        store = new EventTaskStore(dir)
        svc = mkService(dir, routed, () => nowMs, bootAtMs = nowMs)
        task = EventTask.create(
          title = "盯 Beta3 CI 构建",
          content = "Beta3 CI 通过，继续收尾",
          targetSessionId = "s1",
          kind = EventTaskKind.Conditional,
          triggerSpec = EventTriggerSpec.Conditional(
            ConditionalProbeKind.ShellProbe,
            probeCmd,
            intervalMs = 5_000L,
            nextCheckAt = nowMs - 1000L
          ),
          now = nowMs - 5000L,
          id = "e2e-beta3-ci"
        )
        _ <- store.create(task)
        // Poll 1: CI still running -> zero injection
        _ <- svc.fireDueTasks()
        _ = assertEquals(routed.size, 0)
        // CI turns green
        _ = ciBody.set("""{"status":"success","build":"beta3","sha":"abc1234"}""")
        _ = nowMs += 10_000L
        _ <- svc.fireDueTasks()
        after <- store.findById("e2e-beta3-ci")
        _ <- cleanupDir(dir)
      yield
        assertEquals(routed.size, 1)
        assert(routed.head._2.payload.contains("盯 Beta3 CI 构建"))
        assertEquals(after, None)

    run.guarantee(IO.blocking(server.stop(0)))

  test("E2E-10 删旧回归: ScheduleTool kind=todo explicit rejection"):
    for
      dir <- newTempDir("reject-todo")
      res <- ScheduleTool.call(
        io.circe.JsonObject(
          "action" -> Json.fromString("create"),
          "kind" -> Json.fromString("todo"),
          "content" -> Json.fromString("禁止创建待办")
        ),
        ToolContext(projectRoot = dir.toString, sessionId = Some("s1"))
      )
      _ <- cleanupDir(dir)
    yield assert(res.isLeft)

  test("E2E-11 cron-1: '* * * * *' fires every minute on virtual clock with zero duplicate"):
    val zone = java.time.ZoneId.systemDefault()
    val t0 = java.time.ZonedDateTime.of(2026, 12, 11, 10, 0, 0, 0, zone).toInstant.toEpochMilli
    var nowMs = t0 + 60_000L // 10:01:00
    val routed = ListBuffer.empty[(String, AgentCommand.ExternalEvent)]
    for
      dir <- newTempDir("cron-min")
      store = new EventTaskStore(dir)
      svc = mkService(dir, routed, () => nowMs, bootAtMs = t0)
      parsed = CronExpression.parse("* * * * *").toOption.get
      firstAt = parsed.nextFireAfter(t0, zone).get
      _ = assertEquals(firstAt, t0 + 60_000L)
      task = EventTask.create(
        title = "每分钟巡检",
        content = "cron 每分钟触发",
        targetSessionId = "s1",
        kind = EventTaskKind.Scheduled,
        triggerSpec = EventTriggerSpec.Scheduled(firstAt, repeat = None, cron = Some("* * * * *")),
        now = t0,
        id = "e2e-cron-1"
      )
      _ <- store.create(task)
      // Tick 1 at 10:01:00 -> fires once, advances nextTriggerAt to 10:02:00
      _ <- svc.fireDueTasks()
      _ = assertEquals(routed.size, 1)
      // Tick 2 at 10:01:30 -> zero duplicate
      _ = nowMs += 30_000L
      _ <- svc.fireDueTasks()
      _ = assertEquals(routed.size, 1)
      // Tick 3 at 10:02:00 -> fires second time
      _ = nowMs = t0 + 120_000L
      _ <- svc.fireDueTasks()
      after <- store.findById("e2e-cron-1")
      _ <- cleanupDir(dir)
    yield
      assertEquals(routed.size, 2)
      assertEquals(after.flatMap(_.nextTriggerAt), Some(t0 + 180_000L))
      assertEquals(after.map(_.status), Some(EventTaskStatus.Running))

  test("E2E-12 cron-2: parser supports */n, a-b, a,b, * and EventTaskTool rejects invalid cron"):
    val zone = java.time.ZoneId.of("UTC")
    val base = java.time.ZonedDateTime.of(2026, 12, 11, 8, 0, 0, 0, zone).toInstant.toEpochMilli
    val expr = CronExpression.parse("*/15 9-11 * * 1,3,5").toOption.get
    val fires = expr.nextNFires(base, 3, zone)
    val expected1 = java.time.ZonedDateTime.of(2026, 12, 11, 9, 0, 0, 0, zone).toInstant.toEpochMilli
    val expected2 = java.time.ZonedDateTime.of(2026, 12, 11, 9, 15, 0, 0, zone).toInstant.toEpochMilli
    val expected3 = java.time.ZonedDateTime.of(2026, 12, 11, 9, 30, 0, 0, zone).toInstant.toEpochMilli
    assertEquals(fires, List(expected1, expected2, expected3))
    assert(CronExpression.parse("invalid cron").isLeft)
    assert(CronExpression.parse("61 * * * *").isLeft)
    assert(CronExpression.parse("* * * * 8").isLeft)
    for
      dir <- newTempDir("cron-reject")
      store = new EventTaskStore(dir)
      sr: nebflow.core.AgentRuntimePort = new nebflow.core.AgentRuntimePort:
        override def eventTaskStore: EventTaskStore = store
        override def eventTaskService: Option[EventTaskService] = None
        def sessionStore: nebflow.core.SessionStore = ???
        def actorSystem: nebflow.actor.ActorSystem = ???
        def contextWindow: Int = 0
        def effectiveSafetyMode: IO[nebflow.core.SafetyMode] = ???
        def subAgentTaskStore: nebflow.core.SubAgentTaskStorePort = ???
        def pluginMcp: nebflow.core.plugin.PluginMcpManager = ???
        def neblinkService: Option[nebflow.core.NeblinkServicePort] = None
        def dropboxService: Option[nebflow.core.DropboxServicePort[?]] = None
        def friendService: Option[nebflow.core.FriendServicePort] = None
        def healthMonitor: nebflow.core.ProviderHealthPort = ???
        def interactionHubRef
          : cats.effect.Ref[IO, Option[nebflow.actor.ActorRef[nebflow.actor.InteractionHubCommand]]] = ???
        def spawnAgentActor(
          system: nebflow.actor.ActorSystem,
          p: nebflow.core.node.NodeRunner.SpawnParams
        ): IO[nebflow.actor.ActorRef[nebflow.actor.AgentCommand]] = ???
        def spawnSupervisedAdapter(
          system: nebflow.actor.ActorSystem,
          params: nebflow.core.node.NodeRunner.SpawnParams,
          childRef: nebflow.actor.ActorRef[nebflow.actor.AgentCommand],
          childName: String,
          description: String,
          agentName: String,
          subagentId: String,
          parentSessionId: String,
          initialPrompt: String,
          source: String,
          extraMetadata: io.circe.JsonObject = io.circe.JsonObject.empty,
          wsSend: Option[Json => IO[Unit]] = None
        ): IO[nebflow.actor.ActorRef[nebflow.actor.AgentEvent]] = ???
        def agentActorBehavior(
          agentDef: nebflow.actor.AgentDef,
          wsSend: Json => IO[Unit],
          depth: Int,
          parentRef: Option[nebflow.actor.ActorRef[nebflow.actor.AgentCommand]] = None,
          sessionId: Option[String] = None,
          sessionName: Option[String] = None,
          initialMessages: List[nebflow.shared.Message] = Nil,
          readTracker: Option[nebflow.shared.ReadTracker] = None,
          fileHistory: Option[nebflow.shared.FileHistory] = None,
          contextWindow: Int = nebflow.shared.Defaults.ContextWindow,
          projectRoot: Option[String] = None,
          rulesMd: Option[String] = None,
          agentsMd: Option[String] = None,
          folderId: Option[String] = None,
          safetyMode: String = "confirm-edits",
          gitBranch: Option[String] = None,
          expectsMail: Boolean = false,
          rootSessionId: String = "",
          freezeExempt: Boolean = false,
          isFlowNode: Boolean = false,
          userFacingNode: Boolean = false,
          flowNodeId: Option[String] = None,
          isDispatcher: Boolean = false,
          flowNodeRole: Option[String] = None,
          projectName: Option[String] = None,
          flowNodeName: Option[String] = None,
          flowChainId: Option[String] = None,
          sandboxEnabled: Boolean = false,
          sandboxRoot: Option[String] = None,
          sessionCwd: Option[String] = None,
          projectSession: Boolean = false,
          compactThresholdRatio: Option[Double] = None,
          sessionDevice: Option[String] = None,
          sessionDeviceWorkspace: Option[String] = None,
          projectBinding: Option[nebflow.shared.project.ProjectBinding] = None
        ): nebflow.actor.Behavior[nebflow.actor.AgentCommand] = ???
        def agentRegistry: cats.effect.Ref[IO, Map[String, nebflow.actor.AgentRecord]] = ???
        def processingSessionIds: IO[List[String]] = IO.pure(Nil)
      badRes <- EventTaskTool.call(
        io.circe.JsonObject(
          "action" -> Json.fromString("create"),
          "kind" -> Json.fromString("scheduled"),
          "content" -> Json.fromString("非法 cron"),
          "cron" -> Json.fromString("99 * * * *")
        ),
        ToolContext(projectRoot = dir.toString, sessionId = Some("s1"), sharedResources = Some(sr))
      )
      okRes <- EventTaskTool.call(
        io.circe.JsonObject(
          "action" -> Json.fromString("create"),
          "kind" -> Json.fromString("scheduled"),
          "content" -> Json.fromString("合法 cron"),
          "cron" -> Json.fromString("0 9 * * 1-5")
        ),
        ToolContext(projectRoot = dir.toString, sessionId = Some("s1"), sharedResources = Some(sr))
      )
      tasks <- store.listAll()
      _ <- cleanupDir(dir)
    yield
      assert(badRes.isLeft, s"Expected invalid cron rejection, got $badRes")
      assert(okRes.isRight, s"Expected valid cron acceptance, got $okRes")
      assertEquals(tasks.flatMap(_.cronExpression), List("0 9 * * 1-5"))

  test("E2E-13 cron-3: missed periods catch up once with note, and idle streak sets reviewFlag without altering cron"):
    val zone = java.time.ZoneId.systemDefault()
    val t0 = java.time.ZonedDateTime.of(2026, 12, 11, 10, 0, 0, 0, zone).toInstant.toEpochMilli
    val bootAt = t0 + 300_000L // booted 5 min later (10:05)
    var nowMs = bootAt
    val routed = ListBuffer.empty[(String, AgentCommand.ExternalEvent)]
    for
      dir <- newTempDir("cron-catchup")
      _ = SessionToolActivity.resetForSpec()
      store = new EventTaskStore(dir)
      svc = mkService(dir, routed, () => nowMs, bootAtMs = bootAt)
      task = EventTask.create(
        title = "补跑与空转测试",
        content = "cron 补跑",
        targetSessionId = "s-cron-idle",
        kind = EventTaskKind.Scheduled,
        triggerSpec = EventTriggerSpec.Scheduled(t0 + 60_000L, repeat = None, cron = Some("*/1 * * * *")),
        now = t0,
        id = "e2e-cron-3"
      )
      _ <- store.create(task)
      // Tick 1 at 10:05 -> fires once with catch-up note, nextTriggerAt = 10:06
      _ <- svc.fireDueTasks()
      _ = assertEquals(routed.size, 1)
      _ = assert(routed.head._2.payload.contains("补跑"), s"payload=${routed.head._2.payload}")
      // Simulate 3 more idle fires (record tool activity before t0 so idleSince returns Some(true))
      _ <- SessionToolActivity.recordAt("s-cron-idle", t0)
      _ =
        nowMs = bootAt + 60_000L; routed.clear()
      _ <- svc.fireDueTasks()
      _ =
        nowMs = bootAt + 120_000L; routed.clear()
      _ <- svc.fireDueTasks()
      _ =
        nowMs = bootAt + 180_000L; routed.clear()
      _ <- svc.fireDueTasks()
      finalTask <- store.findById("e2e-cron-3")
      _ <- cleanupDir(dir)
    yield
      assertEquals(finalTask.flatMap(_.cronExpression), Some("*/1 * * * *"))
      assertEquals(finalTask.map(_.reviewFlag), Some(true))
      assertEquals(finalTask.map(_.idleStreak), Some(3))

  test("E2E-14 ephemeral-1: one-shot task removed from store in same transaction on fire"):
    var nowMs = 1_765_400_000_000L
    val routed = ListBuffer.empty[(String, AgentCommand.ExternalEvent)]
    for
      dir <- newTempDir("ephemeral-oneshot")
      store = new EventTaskStore(dir)
      svc = mkService(dir, routed, () => nowMs, bootAtMs = nowMs)
      oneShot = EventTask.create(
        title = "一次性任务",
        content = "触发即焚",
        targetSessionId = "s1",
        kind = EventTaskKind.Scheduled,
        triggerSpec = EventTriggerSpec.Scheduled(nowMs - 1000L, repeat = None, cron = None),
        now = nowMs - 2000L,
        id = "e2e-oneshot"
      )
      recurring = EventTask.create(
        title = "每日任务",
        content = "保留",
        targetSessionId = "s1",
        kind = EventTaskKind.Scheduled,
        triggerSpec = EventTriggerSpec.Scheduled(nowMs - 1000L, repeat = Some("daily"), cron = None),
        now = nowMs - 2000L,
        id = "e2e-daily"
      )
      _ <- store.create(oneShot)
      _ <- store.create(recurring)
      _ <- svc.fireDueTasks()
      allAfter <- store.listAll()
      _ <- cleanupDir(dir)
    yield
      assertEquals(routed.size, 1) // coalesced batch for s1
      assert(!allAfter.exists(_.id == "e2e-oneshot"), "one-shot task must be removed immediately")
      assert(allAfter.exists(_.id == "e2e-daily"), "recurring task must remain")

  test("E2E-15 ephemeral-2: failed task is preserved across fireDueTasks and pruneCompleted until manual delete"):
    val nowMs = 1_765_400_000_000L
    val routed = ListBuffer.empty[(String, AgentCommand.ExternalEvent)]
    for
      dir <- newTempDir("ephemeral-failed")
      store = new EventTaskStore(dir)
      svc = mkService(dir, routed, () => nowMs, bootAtMs = nowMs)
      failedTask = EventTask
        .create(
          title = "失败任务",
          content = "需要人工处理",
          targetSessionId = "s1",
          kind = EventTaskKind.Scheduled,
          triggerSpec = EventTriggerSpec.Scheduled(nowMs - 1000L, repeat = None),
          now = nowMs - 2000L,
          id = "e2e-failed"
        )
        .copy(status = EventTaskStatus.Failed, lastError = Some("boom"))
      _ <- store.create(failedTask)
      _ <- svc.fireDueTasks()
      pruned <- store.pruneCompleted()
      afterPrune <- store.findById("e2e-failed")
      deleted <- store.delete("e2e-failed")
      afterDelete <- store.findById("e2e-failed")
      _ <- cleanupDir(dir)
    yield
      assertEquals(pruned, 0)
      assertEquals(afterPrune.map(_.status), Some(EventTaskStatus.Failed))
      assertEquals(deleted, true)
      assertEquals(afterDelete, None)

  test("E2E-16 ephemeral-3: EventTaskStore.pruneCompleted is idempotent and preserves running/paused/failed"):
    val nowMs = 1_765_400_000_000L
    for
      dir <- newTempDir("ephemeral-prune")
      store = new EventTaskStore(dir)
      mk = (id: String, st: EventTaskStatus) =>
        EventTask
          .create(
            title = id,
            content = id,
            targetSessionId = "s1",
            kind = EventTaskKind.Scheduled,
            triggerSpec = EventTriggerSpec.Scheduled(nowMs + 60_000L),
            now = nowMs,
            id = id
          )
          .copy(status = st)
      _ <- store.create(mk("t-run", EventTaskStatus.Running))
      _ <- store.create(mk("t-pause", EventTaskStatus.Paused))
      _ <- store.create(mk("t-fail", EventTaskStatus.Failed))
      _ <- store.create(mk("t-comp-1", EventTaskStatus.Completed))
      _ <- store.create(mk("t-comp-2", EventTaskStatus.Completed))
      firstPruned <- store.pruneCompleted()
      secondPruned <- store.pruneCompleted()
      remaining <- store.listAll()
      _ <- cleanupDir(dir)
    yield
      assertEquals(firstPruned, 2)
      assertEquals(secondPruned, 0)
      assertEquals(remaining.map(_.id).toSet, Set("t-run", "t-pause", "t-fail"))
