package nebflow.agent

import cats.effect.{IO, Ref}
import cats.effect.std.Dispatcher
import cats.syntax.all.*
import fs2.Stream
import munit.CatsEffectSuite
import nebflow.actor.{
  ActorRef,
  ActorSystem,
  AgentCommand,
  AgentError,
  AgentErrorType,
  AgentEvent,
  AgentKind,
  AgentRecord,
  Behavior,
  Behaviors
}
import nebflow.core.FileChangeTracker
import nebflow.core.compact.HistoryArchiver
import nebflow.core.delegate.{DelegateFreeze, DelegateJudge, DelegateRegistry, FreezeNotice}
import nebflow.core.mail.SessionMailbox
import nebflow.core.task.FileTaskStore
import nebflow.core.tools.FileLockManager
import nebflow.core.{RateLimiter, SessionStore}
import nebflow.llm.{ModelCandidate, ProviderHealthMonitor}
import nebflow.shared.*

import scala.concurrent.duration.*

/**
 * 监督回执批（2026-11-29 · actor-freeze-supervision-receipt）判红锚 —— 作者令逐字：
 *
 *   「三个会话都已冻结。 这种静默失败 没通知你的是不可接受的，不满足我们的actor设计思想」
 *
 * == 本批钉死的硬门（冻结转移 ⇒ 结构化回执必达发起/监督 Actor）==
 *
 *   ② **冻结转移分族投递**（llm-silent-recovery 批 2026-12-02 作者设计令 00:43 · 设计
 *      差距表 #4 收口第二刀，再收窄 11-29「必达（含静默族）」口径）：Escalate 族
 *      （tool-failure / engine-fault 确定性缺陷）照旧**必达**一条结构化回执进父会话
 *      持久邮箱（needsHuman 标注；不依赖子 Actor 活着、不要求父恰好活跃——邮箱在盘，
 *      W1/W3/W4/W5 任一唤醒点必扫出）；Silent 族（llm-failure / cancelled-by-quota
 *      provider 可恢复族）**零向上**——投递点直闸（转移腿 / 欠账补投腿 / 迟到补投口
 *      三处同闸），义务台账照旧挂 registry（恢复腿清槽），呈现面 = 面板 digest 帧 +
 *      LLM 失败卡 + `AgentControl status <id>`；
 *   ③ **同事件重试不刷屏**：同一冻结事件（`frozen-<id>-<frozenAt>` 凭据外可核去重
 *      标识）重投 ⇒ 邮箱仍只有一条；
 *   ④ **新冻结独立回执**：同一 delegate 再冻（新 frozenAt）⇒ 第二条独立回执；
 *   ⑤ **监督席空闲即收**：投递挂门铃（MailboxArrived 到父 ref）——父 idle 无需任何人
 *      发消息即被唤醒扫箱（W5 既有面，此处钉门铃在投递后必响）；
 *   ⑥ **暂不可达/故障后补投**：冻结落盘但投递未达 ⇒ 30s 扫描腿按 registry 持久义务
 *      **补投**（registry = 义务台账）；
 *   ⑥' **已结算旧轮绝不补投**（#3444 姊妹批同门）：冻结标记属已结算/已被新轮推进的
 *      旧轮（`DelegateFreeze.frozenMarkerStale`，基线已合读面过滤同判据）⇒ 补投腿
 *      跳过——避免对旧已结算轮补通知刷屏；未结算的真实冻结照常补投；
 *   ⑦ **受监督恢复后补投 + 事件时态**：冻结→（父始终没收到）→已唤醒恢复 ⇒ 补投的
 *      回执必须带 `eventTense=resolved` 与 `[freeze-resolved]` 时态前缀——绝不能把
 *      已恢复显示成当前故障；
 *   ⑧ **blocked 非终报**：回执 eventType=`frozen`，绝不产生 failed/completed/
 *      cancelled 终态件、不结算任务行（status 留 frozen）；
 *   ⑨ **最小知情面**：回执正文不暴露工具参数/密钥（detail 经
 *      `ProviderFailureDetail.sanitize`），至少含任务/会话、实际原因（或 unknown）、
 *      needsHuman 状态。
 *
 * == 与 #3444（候选 254dba34b）的分工与依赖（作者令：区分故障分组与监督回执）==
 *
 *   - **故障分组（归因/写面判读）归 #3444**：loop-detected 工具回环 ⇒ engine-fault
 *     的写面判读、transport 可证呈现、服务商卡读面过滤都在其候选里；**本批零改
 *     `DelegateFreeze.classify`**（不重造分类）。现网实证（#3447：b8852763 /
 *     bc6d2c4b 两条 Bash 回环被旧写面记成 llm-failure）的**归因修正**由 254dba34b
 *     落；本批不在此钉归因断言。
 *   - **监督回执归本批**：回执面对循环冻结**按盘面如实投递**——无论其落哪一族，
 *     冻结转移都必达一条回执（254dba34b 落地前 llm-failure 误组 ⇒ 回执 needsHuman=
 *     false 照发（静默已被本批终结）；落地后 engine-fault ⇒ needsHuman=true + 聚合
 *     告警照常）。本批用例对循环夹具只钉「回执必达 + metadata 与盘面一致」，不钉
 *     具体原因码。
 *   - **文件级依赖**：`DelegateFreeze.scala` 同文件不同节——本批只追加监督回执节
 *     （构建/投递口/身份/唤醒补投腿）与 receiptText 脱敏，不触 classify；
 *     254dba34b 的 classify 腿与本批新节文本零重叠，git 可自动合并；语义零耦合
 *     （回执面不依赖具体原因码）。合入走唯一写手，先后落皆不冲突。
 */
class FreezeSupervisionReceiptSpec extends CatsEffectSuite:

  override def munitIOTimeout: FiniteDuration = 120.seconds

  private val fakeLlm = new LlmHandle[IO]:
    def send(req: LlmRequest): IO[LlmResponse] =
      IO.raiseError(new RuntimeException("fake llm not expected here"))
    def sendStream(
      req: LlmRequest,
      onAttempt: Option[FallbackAttempt => IO[Unit]] = None
    ): Stream[IO, StreamChunk] =
      Stream.raiseError[IO](new RuntimeException("fake llm not expected here"))

  private val originalRoot = PathUtil.dataRoot
  private var base: os.Path = os.pwd / "target" / "test-freeze-receipt"

  private val props = List(
    "nebflow.delegate.freeze.enabled",
    "nebflow.delegate.freeze.silence",
    "nebflow.delegate.freeze.autoResume",
    "nebflow.delegate.freeze.autoResumeAfterMs",
    "nebflow.delegate.freeze.autoResumeMax",
    "nebflow.delegate.freeze.escalateAfterMs",
    "nebflow.delegate.freeze.alertReArmMs"
  )

  override def beforeAll(): Unit =
    base = os.temp.dir(prefix = "nb-freeze-receipt-")
    PathUtil.setDataRoot(base / "data")

  override def afterAll(): Unit =
    PathUtil.setDataRoot(originalRoot)
    try os.remove.all(base)
    catch case _: Throwable => ()

  override def beforeEach(context: munit.BeforeEach): Unit =
    DelegateJudge.DelegateJudgePort.clear()
    props.foreach(p => sys.props.remove(p))
    FreezeNotice.resetLedger()
    FreezeAlertSweep.resetForTest()
    try os.remove.all(PathUtil.dataRoot / "delegates")
    catch case _: Throwable => ()

  override def afterEach(context: munit.AfterEach): Unit =
    props.foreach(p => sys.props.remove(p))
    FreezeNotice.resetLedger()
    FreezeAlertSweep.resetForTest()

  // ── 夹具（与 FreezeSilenceSpec 同一监督者真实 Failed 腿）────────────────────

  private def mkRecordingChild(record: Ref[IO, List[AgentCommand]]): Behavior[AgentCommand] =
    def loop: Behavior[AgentCommand] = Behaviors.receiveMessage(cmd => record.update(_ :+ cmd).as(loop))
    loop

  private def mkResources(system: ActorSystem, tmp: os.Path): IO[SharedResources] =
    for
      dispatcher <- Dispatcher.parallel[IO].allocated.map(_._1)
      rateLimiter <- RateLimiter.create()
      tracker <- FileChangeTracker.create(os.pwd.toString)
      fileLocks <- FileLockManager.create
      thinkingRef <- Ref.of[IO, ThinkingConfig](ThinkingConfig())
      modelOverrides <- Ref.of[IO, Map[String, ModelCandidate]](Map.empty)
      voiceMuted <- Ref.of[IO, Boolean](false)
    yield SharedResources(
      llm = fakeLlm,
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
      healthMonitor = new ProviderHealthMonitor(null),
      actorSystem = system,
      subAgentTaskStore = new SubAgentTaskStore(tmp / "subagent-tasks"),
      voiceMutedRef = voiceMuted
    )

  private def mkTask(parentSid: String, childSid: String): SubAgentTask =
    SubAgentTask(
      taskId = childSid,
      parentSessionId = parentSid,
      agentName = "Worker",
      prompt = "do the work",
      description = "do the work",
      status = "running",
      retryCount = 0,
      spawnedAt = System.currentTimeMillis(),
      completedAt = None,
      lastError = None,
      source = "delegate"
    )

  private def mkRecord(id: String, parentSid: String): DelegateRegistry.Record =
    DelegateRegistry.Record(
      id = id,
      executor = "nebflow",
      cwd = os.pwd.toString,
      project = None,
      projectBinding = None,
      taskId = None,
      parentSessionId = parentSid,
      title = s"supervision receipt spec $id",
      createdAt = System.currentTimeMillis()
    )

  private def waitUntil(timeout: FiniteDuration, every: FiniteDuration = 50.millis)(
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

  private def mailboxEvents(parentSid: String): IO[List[AgentCommand.ExternalEvent]] =
    for
      pending <- SessionMailbox.scanPending(parentSid)
      taken <- SessionMailbox.scanTaken(parentSid)
    yield (pending ++ taken).map(_.event)

  /** 现网同形消息：LoopGuard 掐死工具回环后升级到监督者的 Failed 事件（#3447 实证）。 */
  val LoopTerminationMessage: String =
    "loop-detected: tool 'Bash' has now been called 10 times in a row with identical arguments — " +
      "turn terminated to avoid spinning. Change the approach; for long-running work use " +
      "run_in_background instead of repeating the same call."

  /** 现网同形消息：监督者 respawn 链故障（#3366 / 4bc2dd85 实证）。 */
  val RespawnFaultMessage: String =
    "supervisor respawn failed mid-restart (crashed): task.tmp -> task.json"

  /**
   * 冻结一条 delegate（经监督者 Failed 腿，与生产同一条路）。
   * 返回 (冻结时刻, 监督者 ref——同一 delegate 再冻用同一个监督者重发 Failed)。
   */
  private def freezeDelegate(
    resources: SharedResources,
    system: ActorSystem,
    parentSid: String,
    childSid: String,
    errorType: AgentErrorType,
    message: String,
    childCmds: Ref[IO, List[AgentCommand]],
    parentRef: Ref[IO, List[AgentCommand]]
  ): IO[(Long, ActorRef[AgentEvent])] =
    for
      parentActor <- system.spawn(mkRecordingChild(parentRef), s"parent-$childSid")
      child <- system.spawn(mkRecordingChild(childCmds), s"child-$childSid")
      sup <- system.spawn(
        BackoffSupervisor(
          childRef = child,
          childSpawnFn = (_, _) => system.spawn(mkRecordingChild(childCmds), s"child2-$childSid"),
          childName = childSid,
          parentRef = Some(parentActor),
          description = s"$childSid work",
          agentName = "Worker",
          subagentId = childSid,
          parentSessionId = parentSid,
          resources = resources,
          initialPrompt = "go",
          source = "delegate",
          minBackoff = 50.millis,
          maxBackoff = 100.millis
        ),
        s"sup-$childSid"
      )
      _ <- IO(DelegateRegistry.put(mkRecord(childSid, parentSid)))
      _ <- resources.sessionStore.getOrCreateSession(childSid, s"$childSid work", agentName = Some("Worker"))
      _ <- resources.sessionStore.saveMessagesForSession(
        childSid,
        List(
          Message(MessageRole.User, Left("go")),
          Message(MessageRole.Assistant, Left("ack — partial work recorded before the freeze"))
        )
      )
      _ <- resources.subAgentTaskStore.recordTask(mkTask(parentSid, childSid))
      // 父监督者也注册（门铃面：MailboxProducer.deliver 投递后 ring `MailboxArrived`
      // ——父 idle 无需任何人发消息即被 W5 扫箱注入）。
      _ <- resources.agentRegistry.update(
             _ + (parentSid -> AgentRecord(parentSid, parentActor, AgentKind.Root, parentSid, None)) +
               (childSid -> AgentRecord(childSid, child, AgentKind.Delegate, parentSid, Some(parentActor)))
           )
      _ <- sup ! AgentEvent.Failed(childSid, AgentError(childSid, "Worker", 1, errorType, message))
      _ <- waitUntil(20.seconds)(
        resources.subAgentTaskStore
          .loadTasks(parentSid)
          .map(_.find(_.taskId == childSid).exists(_.status == DelegateFreeze.TaskStatus))
      )
      _ <- IO.sleep(300.millis)
      since <- IO(DelegateRegistry.find(childSid).flatMap(_.frozenSince).getOrElse(0L))
    yield (since, sup)

  // ── ②+⑤ 静默族零向上（投递点闸；Escalate 族的必达+门铃面由 ②/②b/③④ 载）────

  test("②⑤ a silent-family (llm-failure) freeze stays OFF the parent mailbox — no receipt, no doorbell, obligation persists") {
    val system = ActorSystem(s"fsr-1-${scala.util.Random.nextInt(100000)}")
    val tmp = os.temp.dir(prefix = "nb-fsr1-")
    val parentSid = "fsr-parent-1"
    val childSid = "delegate-fsr-1"
    for
      resources <- mkResources(system, tmp)
      _ <- resources.sessionStore.getOrCreateSession(parentSid, "receipt parent", agentName = Some("Nebula"))
      childCmds <- Ref.of[IO, List[AgentCommand]](Nil)
      parentRef <- Ref.of[IO, List[AgentCommand]](Nil)
      (_, _) <- freezeDelegate(
        resources,
        system,
        parentSid,
        childSid,
        AgentErrorType.LlmFailed,
        "provider anthropic/claude-x: 401 unauthorized - invalid_api_key (rejected by the provider)",
        childCmds,
        parentRef
      )
      events <- mailboxEvents(parentSid)
      pushed <- parentRef.get
      rec <- IO(DelegateRegistry.find(childSid).get)
      _ <- system.stopAll
    yield
      assert(rec.frozenSince.isDefined, "the freeze is persisted (registry = the obligation ledger)")
      // 静默族零向上（llm-silent-recovery 批 2026-12-02 作者设计令 00:43 · 设计差距表
      // #4 收口第二刀）：投递点直闸——主会话邮箱零 frozen 件；义务台账照旧挂 registry
      //（真在冻，恢复腿清槽），呈现面 = 面板 digest 帧 + LLM 失败卡 + AgentControl。
      assertEquals(
        events.filter(e => e.source == "delegate" && e.eventType == "frozen").map(_.eventType),
        Nil,
        s"a silent-family (llm-failure) receipt must not reach the parent mailbox, got ${events.map(_.eventType)}"
      )
      // 门铃不挂：被闸掉的回执不 ring MailboxArrived（父零打扰）。
      assert(
        !pushed.exists { case AgentCommand.MailboxArrived => true; case _ => false },
        s"no doorbell for a suppressed receipt, got ${pushed.map(_.getClass.getSimpleName)}"
      )
      // blocked 非终报：无任何终态件。
      assertEquals(
        events.filter(e => Set("failed", "completed", "cancelled").contains(e.eventType)).map(_.eventType),
        Nil,
        s"a frozen delegate is never a terminal, got ${events.map(_.eventType)}"
      )
    end for
  }

  /**
   * 循环冻结的回执面（分组归 #3444）：无论 loop-detected 落哪一族，回执必达且
   * metadata 与盘面一致（needsHuman 跟随盘面原因族的呈现面分类，不钉具体码）。
   */
  test("② a tool-loop freeze delivers exactly ONE receipt whose metadata matches the persisted record") {
    val system = ActorSystem(s"fsr-2-${scala.util.Random.nextInt(100000)}")
    val tmp = os.temp.dir(prefix = "nb-fsr2-")
    val parentSid = "fsr-parent-2"
    val childSid = "delegate-fsr-2"
    for
      resources <- mkResources(system, tmp)
      _ <- resources.sessionStore.getOrCreateSession(parentSid, "receipt parent", agentName = Some("Nebula"))
      childCmds <- Ref.of[IO, List[AgentCommand]](Nil)
      parentRef <- Ref.of[IO, List[AgentCommand]](Nil)
      _ <- freezeDelegate(
        resources,
        system,
        parentSid,
        childSid,
        AgentErrorType.LlmFailed,
        LoopTerminationMessage,
        childCmds,
        parentRef
      )
      rec <- IO(DelegateRegistry.find(childSid).get)
      events <- mailboxEvents(parentSid)
      row <- resources.subAgentTaskStore.findByTaskId(childSid)
      _ <- system.stopAll
    yield
      val receipts = events.filter(e => e.eventType == "frozen")
      assertEquals(
        receipts.size,
        1,
        s"a loop freeze must NEVER be silent — one receipt at the transition, got ${events.map(_.eventType)}"
      )
      val persistedWire = rec.frozenReason.flatMap(DelegateFreeze.parse).map(DelegateFreeze.wire)
      assertEquals(
        receipts.head.metadata("frozenReason").flatMap(_.asString),
        persistedWire,
        s"receipt reason mirrors the persisted record (classification owner = #3444), record=${rec.frozenReason}"
      )
      val expectNeedsHuman = persistedWire
        .map(w => FreezeNotice.tierOfLine(s"${DelegateFreeze.WirePrefix}:$w") == FreezeNotice.Tier.Escalate)
        .getOrElse(true)
      assertEquals(
        receipts.head.metadata("needsHuman").flatMap(_.asBoolean),
        Some(expectNeedsHuman),
        "needsHuman follows the presentation classification of the persisted reason"
      )
      assert(receipts.head.payload.contains("loop-detected"), "the WHY line carries the real trigger verbatim")
      // blocked 非终报：任务行留 frozen，无终态件。
      assertEquals(row.map(_.status), Some("frozen"))
      assertEquals(
        events.filter(e => Set("failed", "completed", "cancelled").contains(e.eventType)).map(_.eventType),
        Nil
      )
    end for
  }

  test("②b an engine/respawn fault freeze delivers a needsHuman receipt AND the aggregate defect alert fires exactly once") {
    val system = ActorSystem(s"fsr-2b-${scala.util.Random.nextInt(100000)}")
    val tmp = os.temp.dir(prefix = "nb-fsr2b-")
    val parentSid = "fsr-parent-2b"
    val childSid = "delegate-fsr-2b"
    for
      resources <- mkResources(system, tmp)
      _ <- resources.sessionStore.getOrCreateSession(parentSid, "receipt parent", agentName = Some("Nebula"))
      childCmds <- Ref.of[IO, List[AgentCommand]](Nil)
      parentRef <- Ref.of[IO, List[AgentCommand]](Nil)
      _ <- freezeDelegate(
        resources,
        system,
        parentSid,
        childSid,
        AgentErrorType.Unknown,
        RespawnFaultMessage,
        childCmds,
        parentRef
      )
      rec <- IO(DelegateRegistry.find(childSid).get)
      events <- mailboxEvents(parentSid)
      _ <- FreezeAlertSweep.alertTick(resources)
      afterFirst <- mailboxEvents(parentSid)
      _ <- FreezeAlertSweep.alertTick(resources)
      afterSecond <- mailboxEvents(parentSid)
      _ <- system.stopAll
    yield
      assert(
        rec.frozenReason.exists(_.startsWith("delegate-frozen:engine-fault")),
        s"an engine fault persists as engine-fault, got ${rec.frozenReason}"
      )
      val receipts = events.filter(e => e.eventType == "frozen")
      assertEquals(receipts.size, 1, s"one supervision receipt at the freeze transition, got ${events.map(_.eventType)}")
      assertEquals(
        receipts.head.metadata("needsHuman").flatMap(_.asBoolean),
        Some(true),
        "an engine/respawn fault needs human/parent decision"
      )
      // 聚合告警照常（同批一条；新拍不重发——同一冻结事件不刷屏）。
      assertEquals(afterFirst.count(_.eventType == "freeze-alert"), 1, "one aggregated defect alert")
      assertEquals(afterSecond.count(_.eventType == "freeze-alert"), 1, "the next tick must not repeat it")
    end for
  }

  // ── ③ 同事件重试不刷屏 + ④ 新冻结独立回执（载体 = engine-fault：Escalate 族照旧
  //    投递，静默族的零向上由 ②⑤ 专测；本测的去重/独立身份机械需要必达族作载体）──

  test("③④ same-event retries dedup on the verifiable identity; a NEW freeze gets its own independent receipt") {
    val system = ActorSystem(s"fsr-3-${scala.util.Random.nextInt(100000)}")
    val tmp = os.temp.dir(prefix = "nb-fsr3-")
    val parentSid = "fsr-parent-3"
    val childSid = "delegate-fsr-3"
    for
      resources <- mkResources(system, tmp)
      _ <- resources.sessionStore.getOrCreateSession(parentSid, "receipt parent", agentName = Some("Nebula"))
      childCmds <- Ref.of[IO, List[AgentCommand]](Nil)
      parentRef <- Ref.of[IO, List[AgentCommand]](Nil)
      (since1, sup) <- freezeDelegate(
        resources,
        system,
        parentSid,
        childSid,
        AgentErrorType.Unknown,
        RespawnFaultMessage,
        childCmds,
        parentRef
      )
      events1 <- mailboxEvents(parentSid)
      // 同一冻结事件重投三次（监督扫描重试面同形：同 identity 再入箱）。
      rec <- IO(DelegateRegistry.find(childSid).get)
      ev = DelegateFreeze.receiptEvent(
              delegateId = childSid,
              description = Option(rec.title).getOrElse(""),
              reason = DelegateFreeze.parse(rec.frozenReason.getOrElse("")),
              detail = rec.frozenDetail.getOrElse(""),
              workspace = rec.worktree.getOrElse(rec.cwd),
              frozenAt = since1,
              parentSessionId = parentSid
            )
      r2 <- DelegateFreeze.deliverSupervisionReceipt(parentSid, ev, DelegateFreeze.receiptIdentity(childSid, since1))
      r3 <- DelegateFreeze.deliverSupervisionReceipt(parentSid, ev, DelegateFreeze.receiptIdentity(childSid, since1))
      events2 <- mailboxEvents(parentSid)
      // 同一 delegate 新冻结（同一个监督者再吃一次 Failed ⇒ 新 frozenAt）。
      _ <- sup ! AgentEvent.Failed(childSid, AgentError(childSid, "Worker", 2, AgentErrorType.Unknown, s"$RespawnFaultMessage (again for the spec)"))
      _ <- waitUntil(20.seconds)(
        IO(DelegateRegistry.find(childSid).flatMap(_.frozenSince)).map {
          case Some(at) => at > since1
          case None     => false
        }
      )
      since2 <- IO(DelegateRegistry.find(childSid).flatMap(_.frozenSince).getOrElse(0L))
      _ <- IO.sleep(300.millis)
      events3 <- mailboxEvents(parentSid)
      _ <- system.stopAll
    yield
      assert(since2 > since1, "the second freeze is a later event")
      assertEquals(events1.count(_.eventType == "frozen"), 1)
      // 重投被去重（同 identity + 同载荷指纹）——邮箱仍只有一条。
      assertEquals(
        events2.count(_.eventType == "frozen"),
        1,
        s"same-event retries must not spam, got ${events2.count(_.eventType == "frozen")}"
      )
      assert(
        List(r2, r3).exists {
          case SessionMailbox.MailResult.AlreadyPresent => true
          case _                                        => false
        },
        s"the retry reports the dedup verdict honestly, got $r2 / $r3"
      )
      // 新冻结 = 新事件 = 独立第二条回执。
      assertEquals(
        events3.count(_.eventType == "frozen"),
        2,
        s"a NEW freeze carries an independent receipt, got ${events3.count(_.eventType == "frozen")}"
      )
    end for
  }

  // ── ⑥/⑥' 补投：真实冻结必达、已结算旧轮绝不补投 ──────────────────────────

  test("⑥ a freeze persisted while the parent was unreachable is back-delivered by the sweep once the parent exists") {
    val system = ActorSystem(s"fsr-4-${scala.util.Random.nextInt(100000)}")
    val tmp = os.temp.dir(prefix = "nb-fsr4-")
    val parentSid = "fsr-parent-4"
    val childSid = "delegate-fsr-4"
    for
      resources <- mkResources(system, tmp)
      // 直接落一条冻结记录（模拟「冻结已落盘、投递腿故障」的盘面：邮箱空、父会话不存在）。
      now <- IO(System.currentTimeMillis())
      _ <- IO(
               DelegateRegistry.put(
                 mkRecord(childSid, parentSid).copy(
                   frozenSince = Some(now),
                   frozenReason = Some(DelegateFreeze.wireValue(DelegateFreeze.Reason.EngineFault)),
                   frozenDetail = Some(
                     "trigger=respawn-failed; errorType=AccessDeniedException; supervisor respawn failed mid-restart (crashed)"
                   )
                 )
               )
             )
      eventsBefore <- mailboxEvents(parentSid)
      // 父会话尚不存在 ⇒ 生产者在场判定判死 ⇒ 显式 Failed、条目**不在盘上**——
      // 义务留在 registry（持久投递义务台账），绝不静默吞、也绝不造无人读的垃圾文件。
      _ <- FreezeAlertSweep.receiptTick(resources)
      eventsUnreachable <- mailboxEvents(parentSid)
      // 父会话出现（进程恢复）⇒ 扫描补投腿必达。
      _ <- resources.sessionStore.getOrCreateSession(parentSid, "receipt parent", agentName = Some("Nebula"))
      _ <- FreezeAlertSweep.receiptTick(resources)
      eventsAfter <- mailboxEvents(parentSid)
      _ <- FreezeAlertSweep.receiptTick(resources)
      eventsAfter2 <- mailboxEvents(parentSid)
      _ <- system.stopAll
    yield
      assertEquals(eventsBefore, Nil, "precondition: no mailbox entry (delivery was unreachable)")
      assertEquals(
        eventsUnreachable,
        Nil,
        "unreachable parent ⇒ nothing on disk; the delivery obligation stays in the registry (never silently dropped)"
      )
      val receipts = eventsAfter.filter(e => e.eventType == "frozen")
      assertEquals(
        receipts.size,
        1,
        s"the sweep MUST back-deliver the persisted obligation, got ${eventsAfter.map(_.eventType)}"
      )
      assertEquals(receipts.head.metadata("frozenReason").flatMap(_.asString), Some("engine-fault"))
      assertEquals(receipts.head.metadata("needsHuman").flatMap(_.asBoolean), Some(true))
      assertEquals(
        receipts.head.metadata("frozenAt").flatMap(_.asNumber.flatMap(_.toLong)),
        Some(now),
        "the back-delivered receipt anchors the SAME per-event identity (id × frozenAt)"
      )
      // #3455 时点验收：补投件明示自己是旧事件欠账（backlog 横幅 + deliveryMode），绝不
      // 显示成本次新故障。
      assert(receipts.head.payload.contains("[freeze-backlog]"), s"back-delivery banner present: ${receipts.head.payload.take(300)}")
      assertEquals(
        receipts.head.metadata("deliveryMode").flatMap(_.asString),
        Some("backlog"),
        "back-delivery marked as backlog (not a transition-time receipt)"
      )
      // 补投幂等：再扫一遍不重复。
      assertEquals(eventsAfter2.count(_.eventType == "frozen"), 1, "the back-delivery is idempotent (no spam)")
    end for
  }

  test("⑥' settled OLD rounds are NEVER back-notified (anti-stale guard) while genuinely frozen ones still are") {
    val system = ActorSystem(s"fsr-4b-${scala.util.Random.nextInt(100000)}")
    val tmp = os.temp.dir(prefix = "nb-fsr4b-")
    val parentSid = "fsr-parent-4b"
    val staleId = "delegate-fsr-stale"
    val liveId = "delegate-fsr-live"
    for
      resources <- mkResources(system, tmp)
      now <- IO(System.currentTimeMillis())
      // 脏盘面同形：已结算旧轮的冻结四槽残留。载体用 engine-fault（Escalate 族）：
      // 结算闸必须与静默闸（llm 族零向上，②⑤ 专测）隔离——否则负面断言 Nil 会因
      // 错误的原因变绿。
      _ <- IO(
               DelegateRegistry.put(
                 mkRecord(staleId, parentSid).copy(
                   frozenSince = Some(now - 3600_000L),
                   frozenReason = Some(DelegateFreeze.wireValue(DelegateFreeze.Reason.EngineFault)),
                   frozenDetail = Some("stale residue of a settled round")
                 )
               )
             )
      _ <- IO(nebflow.core.delegate.DelegateRoundLedger.settleRound(staleId, 1, "stale-round", "completed", Nil, None))
      // 真在冻的对照行（当前轮未结算）。
      _ <- IO(
               DelegateRegistry.put(
                 mkRecord(liveId, parentSid).copy(
                   frozenSince = Some(now),
                   frozenReason = Some(DelegateFreeze.wireValue(DelegateFreeze.Reason.EngineFault)),
                   frozenDetail = Some("genuinely frozen now")
                 )
               )
             )
      _ <- resources.sessionStore.getOrCreateSession(parentSid, "receipt parent", agentName = Some("Nebula"))
      _ <- FreezeAlertSweep.receiptTick(resources)
      events <- mailboxEvents(parentSid)
      _ <- system.stopAll
    yield
      // 已结算旧轮：绝不补通知（避免刷屏）。
      assertEquals(
        events.filter(e => e.metadata("frozenDelegateId").flatMap(_.asString).contains(staleId)).map(_.eventType),
        Nil,
        "a settled old round must never be back-notified"
      )
      // 真在冻的：照常补投。
      val live = events.filter(e => e.metadata("frozenDelegateId").flatMap(_.asString).contains(liveId))
      assertEquals(live.map(_.eventType), List("frozen"), "a genuinely frozen delegate IS back-delivered")
    end for
  }

  // ── ⑦ 受监督恢复后补投 + 事件时态 ─────────────────────────────────────────

  test("⑦ recovery back-delivery carries the resolved tense — a recovered freeze is never shown as a current fault") {
    val system = ActorSystem(s"fsr-5-${scala.util.Random.nextInt(100000)}")
    val tmp = os.temp.dir(prefix = "nb-fsr5-")
    val parentSid = "fsr-parent-5"
    val childSid = "delegate-fsr-5"
    for
      resources <- mkResources(system, tmp)
      _ <- resources.sessionStore.getOrCreateSession(parentSid, "receipt parent", agentName = Some("Nebula"))
      childCmds <- Ref.of[IO, List[AgentCommand]](Nil)
      parentRef <- Ref.of[IO, List[AgentCommand]](Nil)
      _ <- freezeDelegate(
        resources,
        system,
        parentSid,
        childSid,
        AgentErrorType.Unknown,
        RespawnFaultMessage,
        childCmds,
        parentRef
      )
      // 回执先未达：清掉邮箱（模拟父暂不可达窗口内投递失败）。载体 = engine-fault
      //（Escalate 族照旧补投；静默族的恢复补投同闸由 ⑦c 专测）。
      _ <- SessionMailbox.clearAll(parentSid)
      // 受监督方恢复（唤醒）⇒ onWoken 补投，且必须带 resolved 时态。
      _ <- DelegateFreeze.onWoken(resources, childSid, "spec-wake", None)
      events <- mailboxEvents(parentSid)
      // 注入面时态调和（另一条腿）：即使盘上是 frozen 时态，注入前也按 registry 真相改判。
      stale = events
                .filter(e => e.eventType == "frozen")
                .headOption
                .map(e => e.copy(metadata = e.metadata.add("eventTense", io.circe.Json.fromString("frozen"))))
                .toList
      after <- FreezeNotice.reconcileReceiptTense(stale)
      _ <- system.stopAll
    yield
      val receipts = events.filter(e => e.eventType == "frozen")
      assertEquals(
        receipts.size,
        1,
        s"exactly ONE late receipt back-delivered on recovery, got ${events.map(_.eventType)}"
      )
      val r = receipts.head
      assertEquals(r.metadata("eventTense").flatMap(_.asString), Some("resolved"), "late + recovered ⇒ resolved tense")
      assert(r.payload.contains("[freeze-resolved]"), "the payload states the recovery up front")
      // 注入面调和：盘面 frozen 时态 + registry 已清 ⇒ 改判 resolved（不把已恢复当当前故障）。
      assertEquals(after.head.metadata("eventTense").flatMap(_.asString), Some("resolved"), "inject-time reconcile")
    end for
  }

  test("⑦b a still-frozen receipt keeps the frozen tense at inject-time reconcile (no false 'resolved')") {
    val system = ActorSystem(s"fsr-5b-${scala.util.Random.nextInt(100000)}")
    val tmp = os.temp.dir(prefix = "nb-fsr5b-")
    val parentSid = "fsr-parent-5b"
    val childSid = "delegate-fsr-5b"
    for
      resources <- mkResources(system, tmp)
      _ <- resources.sessionStore.getOrCreateSession(parentSid, "receipt parent", agentName = Some("Nebula"))
      childCmds <- Ref.of[IO, List[AgentCommand]](Nil)
      parentRef <- Ref.of[IO, List[AgentCommand]](Nil)
      (since, _) <- freezeDelegate(
        resources,
        system,
        parentSid,
        childSid,
        AgentErrorType.Unknown,
        RespawnFaultMessage,
        childCmds,
        parentRef
      )
      rec <- IO(DelegateRegistry.find(childSid).get)
      // 盘面 frozen 时态 + registry 仍在冻同一事件 ⇒ 调和保持 frozen（真当前故障不误改判）。
      ev = DelegateFreeze.receiptEvent(
              delegateId = childSid,
              description = Option(rec.title).getOrElse(""),
              reason = DelegateFreeze.parse(rec.frozenReason.getOrElse("")),
              detail = rec.frozenDetail.getOrElse(""),
              workspace = rec.worktree.getOrElse(rec.cwd),
              frozenAt = since,
              parentSessionId = parentSid
            )
      after <- FreezeNotice.reconcileReceiptTense(List(ev))
      _ <- system.stopAll
    yield
      assertEquals(after.head.metadata("eventTense").flatMap(_.asString), Some("frozen"), "still frozen stays frozen")
      assert(!after.head.payload.contains("[freeze-resolved]"), "no resolved marker for a current fault")
    end for
  }

  // ── ⑦c 静默族的恢复补投同闸（llm-silent-recovery 批 2026-12-02 · #4 收口第二刀）──

  test("⑦c a silent-family recovery back-delivery is suppressed too — the resolved receipt stays off the parent") {
    val system = ActorSystem(s"fsr-5c-${scala.util.Random.nextInt(100000)}")
    val tmp = os.temp.dir(prefix = "nb-fsr5c-")
    val parentSid = "fsr-parent-5c"
    val childSid = "delegate-fsr-5c"
    for
      resources <- mkResources(system, tmp)
      _ <- resources.sessionStore.getOrCreateSession(parentSid, "receipt parent", agentName = Some("Nebula"))
      childCmds <- Ref.of[IO, List[AgentCommand]](Nil)
      parentRef <- Ref.of[IO, List[AgentCommand]](Nil)
      _ <- freezeDelegate(
        resources,
        system,
        parentSid,
        childSid,
        AgentErrorType.LlmFailed,
        "provider anthropic/claude-x: 401 unauthorized - invalid_api_key",
        childCmds,
        parentRef
      )
      _ <- SessionMailbox.clearAll(parentSid)
      // 静默自恢复（唤醒）⇒ onWoken 的迟到补投口同样被闸：零 frozen 件（恢复本身
      // 对主会话不可见；呈现面 = 面板 digest 帧 + AgentControl）。
      _ <- DelegateFreeze.onWoken(resources, childSid, "spec-wake", None)
      events <- mailboxEvents(parentSid)
      _ <- system.stopAll
    yield
      assertEquals(
        events.filter(_.eventType == "frozen").map(_.eventType),
        Nil,
        s"no resolved receipt for the silent family, got ${events.map(_.eventType)}"
      )
      assertEquals(
        events.filter(e => Set("failed", "completed", "cancelled").contains(e.eventType)).map(_.eventType),
        Nil,
        "a recovery is never a terminal either"
      )
    end for
  }

  // ── ⑨ 最小知情面：回执不暴露工具参数/密钥 ─────────────────────────────────

  test("⑨ the receipt payload redacts credential shapes before delivery") {
    val ev = DelegateFreeze.receiptEvent(
      delegateId = "delegate-fsr-sec",
      description = "secret leak probe",
      reason = Some(DelegateFreeze.Reason.LlmFailure),
      detail =
        "trigger=failed-event; errorType=LlmFailed; provider x: 401 for api_key=sk-abc123DEF456ghi and Bearer eyJhazdj",
      workspace = "/w",
      frozenAt = 123L,
      parentSessionId = "fsr-parent-sec"
    )
    assert(!ev.payload.contains("sk-abc123DEF456ghi"), s"api key redacted, got: ${ev.payload.take(400)}")
    assert(!ev.payload.contains("eyJhazdj"), "bearer token redacted")
    assert(ev.payload.contains("[redacted]"), "the redaction marker is visible instead")
  }

end FreezeSupervisionReceiptSpec
