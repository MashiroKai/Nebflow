package nebflow.agent

import cats.effect.{IO, Ref}
import io.circe.JsonObject
import munit.CatsEffectSuite
import nebflow.core.delegate.DelegateRegistry
import nebflow.core.{RestartNotice, SessionStore, WatchdogRestartNotice}
import nebflow.shared.{ContentBlock, Message, MessageRole, SubAgentTask}

class RestartRecoveryNoticeSpec extends CatsEffectSuite:

  private def mkTask(
    id: String,
    parent: String,
    status: String,
    rootSid: Option[String] = None,
    spawnedAt: Long = 1_700_000_000_000L
  ): SubAgentTask =
    SubAgentTask(
      taskId = id,
      parentSessionId = parent,
      agentName = "nebflow",
      prompt = "do work",
      description = s"task-$id",
      status = status,
      retryCount = 0,
      spawnedAt = spawnedAt,
      completedAt = None,
      lastError = None,
      source = "delegate",
      rootSessionId = rootSid
    )

  private def mkReg(
    id: String,
    parent: String,
    title: String,
    taskNumber: Option[String] = None
  ): DelegateRegistry.Record =
    DelegateRegistry.Record(
      id = id,
      executor = "nebflow",
      cwd = os.pwd.toString,
      project = None,
      taskId = taskNumber,
      parentSessionId = parent,
      title = title,
      createdAt = 1_700_000_000_000L
    )

  test(
    "notifyOnStartup emits one complete report with 3-way classification, truncated title, task number, and preserves row states"
  ) {
    val tmp = os.temp.dir(prefix = "restart-recovery-notice-1")
    try
      val dataRoot = tmp / "data"
      os.makeDir.all(dataRoot)
      val sessionStore = SessionStore(tmp / "sessions", tmp / "tasks")
      val taskStore = new SubAgentTaskStore(tmp / "subagent-tasks")
      val rootId = "root-owner-1"
      val nowMs = 1_700_000_120_000L
      val prevActiveMs = 1_700_000_000_000L
      val bootMs = 1_700_000_060_000L

      val idInPlace = "delegate-inplace-1"
      val idRollback = "delegate-rollback-2"
      val idMissing = "delegate-missing-3"

      val regMap = Map(
        idInPlace -> mkReg(idInPlace, rootId, "这是一个非常非常长的测试标题用于验证超过四十个字符之后会被正确截断并加省略号对不对呢啊", Some("3994")),
        idRollback -> mkReg(idRollback, rootId, "检查点回退测试任务", Some("3995")),
        idMissing -> mkReg(idMissing, rootId, "历史缺失僵尸任务", Some("3996"))
      )

      val program = for
        _ <- RestartNotice.writeInstanceActivity(
          dataRoot,
          RestartNotice.InstanceActivity(
            pid = 1001L,
            bootId = "old-boot",
            startedAtMs = prevActiveMs - 5000L,
            lastActiveAtMs = prevActiveMs
          )
        )
        _ <- sessionStore.saveMessagesForSession(
          rootId,
          List(
            Message(MessageRole.User, Left("hi")),
            Message(MessageRole.Assistant, Left("ok"))
          )
        )
        _ <- sessionStore.saveMessagesForSession(
          idInPlace,
          List(
            Message(MessageRole.User, Left("work")),
            Message(MessageRole.Assistant, Left("step 1"))
          )
        )
        _ <- sessionStore.saveMessagesForSession(
          idRollback,
          List(
            Message(MessageRole.User, Left("work")),
            Message(MessageRole.Assistant, Right(List(ContentBlock.ToolUse("call-bash-1", "Bash", JsonObject.empty))))
          )
        )
        _ <- taskStore.recordTask(mkTask(idInPlace, rootId, "pending-recovery", Some(rootId)))
        _ <- taskStore.recordTask(mkTask(idRollback, rootId, "pending-recovery", Some(rootId)))
        _ <- taskStore.recordTask(mkTask(idMissing, rootId, "frozen", Some(rootId)))
        delivered <- Ref.of[IO, List[(String, String)]](Nil)
        summary <- RestartRecoveryNotice.notifyOnStartup(
          dataRoot = dataRoot,
          store = taskStore,
          sessionStore = sessionStore,
          defaultRootSessionId = rootId,
          bootId = "new-boot",
          currentStartedAtMs = nowMs,
          actualNewPid = 2002L,
          osBootTimeMsIo = IO.pure(Some(bootMs)),
          registryLookup = regMap.get
        )((sid, msg) => delivered.update(_ :+ (sid, msg)))
        msgs <- delivered.get
        r1 <- taskStore.findByTaskId(idInPlace)
        r2 <- taskStore.findByTaskId(idRollback)
        r3 <- taskStore.findByTaskId(idMissing)
      yield (summary, msgs, r1, r2, r3)

      val (summary, msgs, r1, r2, r3) = program.unsafeRunSync()
      assertEquals(summary.notifiedRoots, List(rootId))
      assertEquals(msgs.size, 1)
      val body = msgs.head._2
      assert(body.contains("开机自启"), s"expected PostBoot cause, got:\n$body")
      assert(body.contains("可原地唤醒"), body)
      assert(body.contains("已支持检查点回退恢复"), body)
      assert(body.contains("无法恢复／需重派"), body)
      assert(body.contains("#3994"), body)
      assert(body.contains("#3995"), body)
      assert(body.contains("#3996"), body)
      assert(body.contains("Bash(call-bash-1)"), body)
      assert(body.contains("…"), s"expected truncated title with ellipsis, got:\n$body")
      // 绝不自动复活或修改状态
      assertEquals(r1.map(_.status), Some("pending-recovery"))
      assertEquals(r2.map(_.status), Some("pending-recovery"))
      assertEquals(r3.map(_.status), Some("frozen"))
    finally os.remove.all(tmp)
  }

  test("notifyOnStartup sends nothing when idle and no watchdog notice exists") {
    val tmp = os.temp.dir(prefix = "restart-recovery-notice-idle")
    try
      val dataRoot = tmp / "data"
      os.makeDir.all(dataRoot)
      val sessionStore = SessionStore(tmp / "sessions", tmp / "tasks")
      val taskStore = new SubAgentTaskStore(tmp / "subagent-tasks")
      val rootId = "root-idle"

      val program = for
        _ <- sessionStore.saveMessagesForSession(
          rootId,
          List(Message(MessageRole.User, Left("done?")), Message(MessageRole.Assistant, Left("done.")))
        )
        delivered <- Ref.of[IO, List[(String, String)]](Nil)
        summary <- RestartRecoveryNotice.notifyOnStartup(
          dataRoot = dataRoot,
          store = taskStore,
          sessionStore = sessionStore,
          defaultRootSessionId = rootId,
          bootId = "new-boot",
          currentStartedAtMs = 1_700_000_120_000L,
          actualNewPid = 2002L,
          osBootTimeMsIo = IO.pure(None),
          registryLookup = _ => None
        )((sid, msg) => delivered.update(_ :+ (sid, msg)))
        msgs <- delivered.get
      yield (summary, msgs)

      val (summary, msgs) = program.unsafeRunSync()
      assertEquals(summary.notifiedRoots, Nil)
      assertEquals(msgs, Nil)
    finally os.remove.all(tmp)
  }

  test("notifyOnStartup routes notifications separately per owner root session (including nested parent chain)") {
    val tmp = os.temp.dir(prefix = "restart-recovery-notice-multi")
    try
      val dataRoot = tmp / "data"
      os.makeDir.all(dataRoot)
      val sessionStore = SessionStore(tmp / "sessions", tmp / "tasks")
      val taskStore = new SubAgentTaskStore(tmp / "subagent-tasks")
      val rootA = "root-A"
      val rootB = "root-B"

      val program = for
        _ <- taskStore.recordTask(mkTask("delegate-a1", rootA, "pending-recovery", Some(rootA)))
        // 嵌套派发：delegate-b-child 的 parent 是 delegate-b-mid，根是 rootB
        _ <- taskStore.recordTask(mkTask("delegate-b-mid", rootB, "completed", Some(rootB)))
        _ <- taskStore.recordTask(mkTask("delegate-b-child", "delegate-b-mid", "pending-recovery", None))
        delivered <- Ref.of[IO, List[(String, String)]](Nil)
        summary <- RestartRecoveryNotice.notifyOnStartup(
          dataRoot = dataRoot,
          store = taskStore,
          sessionStore = sessionStore,
          defaultRootSessionId = rootA,
          bootId = "new-boot",
          currentStartedAtMs = 1_700_000_120_000L,
          actualNewPid = 2002L,
          osBootTimeMsIo = IO.pure(None),
          registryLookup = _ => None
        )((sid, msg) => delivered.update(_ :+ (sid, msg)))
        msgs <- delivered.get
      yield (summary, msgs)

      val (summary, msgs) = program.unsafeRunSync()
      assertEquals(summary.notifiedRoots.toSet, Set(rootA, rootB))
      assertEquals(msgs.size, 2)
      val byRoot = msgs.toMap
      assert(byRoot(rootA).contains("delegate-a1"))
      assert(!byRoot(rootA).contains("delegate-b-child"))
      assert(byRoot(rootB).contains("delegate-b-child"))
      assert(!byRoot(rootB).contains("delegate-a1"))
    finally os.remove.all(tmp)
  }

  test("notifyOnStartup merges watchdog notice into the single restart report and detects interrupted root turn") {
    val tmp = os.temp.dir(prefix = "restart-recovery-notice-wd")
    try
      val dataRoot = tmp / "data"
      val guardDir = dataRoot / "logs" / "guard"
      os.makeDir.all(guardDir)
      os.write(
        WatchdogRestartNotice.noticeFile(dataRoot),
        """{"schemaVersion":1,"triggeredAt":"2026-12-04T18:00:00+08:00","stage":"Stage1","failCount":2,"oldPid":3001,"newPid":null,"exitClue":"OOM","crashLogPath":null}"""
      )
      val sessionStore = SessionStore(tmp / "sessions", tmp / "tasks")
      val taskStore = new SubAgentTaskStore(tmp / "subagent-tasks")
      val rootId = "root-wd"

      val program = for
        // 根会话上一轮停在用户消息上（等待模型响应时被重启中断）
        _ <- sessionStore.saveMessagesForSession(rootId, List(Message(MessageRole.User, Left("please continue"))))
        _ <- taskStore.recordTask(mkTask("delegate-wd-1", rootId, "pending-recovery", Some(rootId)))
        delivered <- Ref.of[IO, List[(String, String)]](Nil)
        summary <- RestartRecoveryNotice.notifyOnStartup(
          dataRoot = dataRoot,
          store = taskStore,
          sessionStore = sessionStore,
          defaultRootSessionId = rootId,
          bootId = "new-boot",
          currentStartedAtMs = 1_700_000_120_000L,
          actualNewPid = 4002L,
          osBootTimeMsIo = IO.pure(None),
          registryLookup = _ => None
        )((sid, msg) => delivered.update(_ :+ (sid, msg)))
        msgs <- delivered.get
      yield (summary, msgs)

      val (summary, msgs) = program.unsafeRunSync()
      assertEquals(summary.notifiedRoots, List(rootId))
      assertEquals(msgs.size, 1) // 只发一条！
      val body = msgs.head._2
      assert(body.contains("看门狗自动拉起"), body)
      assert(body.contains("3001"), body)
      assert(body.contains("delegate-wd-1"), body)
      assert(body.contains("等待模型响应期间被中断"), body)
      assert(!os.exists(WatchdogRestartNotice.noticeFile(dataRoot)))
    finally os.remove.all(tmp)
  }

  test("ManualRevival.abandonOne settles unrecoverable pending-recovery row to failed so next boot stays quiet") {
    val tmp = os.temp.dir(prefix = "restart-recovery-abandon")
    try
      val dataRoot = tmp / "data"
      os.makeDir.all(dataRoot)
      val sessionStore = SessionStore(tmp / "sessions", tmp / "tasks")
      val taskStore = new SubAgentTaskStore(tmp / "subagent-tasks")
      val rootId = "root-abandon"

      val program = for
        _ <- taskStore.recordTask(mkTask("delegate-zombie", rootId, "pending-recovery", Some(rootId)))
        res <- ManualRevival.abandonOne(taskStore, "delegate-zombie", "RECOVERY_UNVERIFIED: corrupt transcript")
        delivered <- Ref.of[IO, List[(String, String)]](Nil)
        summary <- RestartRecoveryNotice.notifyOnStartup(
          dataRoot = dataRoot,
          store = taskStore,
          sessionStore = sessionStore,
          defaultRootSessionId = rootId,
          bootId = "new-boot",
          currentStartedAtMs = 1_700_000_120_000L,
          actualNewPid = 4002L,
          osBootTimeMsIo = IO.pure(None),
          registryLookup = _ => None
        )((sid, msg) => delivered.update(_ :+ (sid, msg)))
        msgs <- delivered.get
      yield (res, summary, msgs)

      val (res, summary, msgs) = program.unsafeRunSync()
      assert(res.isRight)
      assertEquals(res.toOption.get.status, "failed")
      assertEquals(summary.notifiedRoots, Nil)
      assertEquals(msgs, Nil)
    finally os.remove.all(tmp)
  }

end RestartRecoveryNoticeSpec
