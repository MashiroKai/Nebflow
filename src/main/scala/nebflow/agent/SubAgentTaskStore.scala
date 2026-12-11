package nebflow.agent

import cats.effect.IO
import cats.syntax.all.*
import io.circe.parser.decode
import io.circe.syntax.*
import io.circe.{Codec, Decoder, Encoder}
import nebflow.actor.status
import nebflow.core.SubAgentTaskStorePort
import nebflow.core.delegate.{DelegateRegistry, DelegateSessions}
import nebflow.neblink.sync.*
import nebflow.shared.{ChainLossMember, ChainLossSummary, NebflowLogger, PathUtil, SubAgentTask}

// 严格DAG第⑥步第三批A裁定(dwfq-5c7a31ea-1,R-G/M4):SubAgentTask 模型与伴生 codec 已剪出
// 下沉 nebflow.shared(新文件 shared/SubAgentTaskModels.scala,整块逐字);本文件 import 改指。
// 同裁定 R-A/M1:本类原地 extends core 的窄口 SubAgentTaskStorePort(签名镜像,零行为差)。

/**
 * File-based store for SubAgentTask records.
 *
 * Layout: `~/.nebflow/subagent-tasks/<parentSessionId>.json` — one file per
 * parent session, containing a list of tasks. Completed/failed tasks are
 * retained for a short period for audit, then pruned.
 */
class SubAgentTaskStore(val baseDir: os.Path) extends SubAgentTaskStorePort:

  private val logger = NebflowLogger.forName("nebflow.subagent-task.store")

  def installExecutionAuthority(authority: nebflow.core.ExecutionCommitPort): Unit =
    SubAgentTaskStore.installAuthority(baseDir, authority)

  def releaseExecutionAuthority(authority: nebflow.core.ExecutionCommitPort): Unit =
    SubAgentTaskStore.releaseAuthority(baseDir, authority)

  /**
   * 并发写锁（2026-08-18 11:08 重放实证）：多个 Delegate 并发 spawn 时
   * recordTask/updateStatus 同时 load→modify→save 同一文件——读-改-写竞态
   * 导致任务记录互相覆盖甚至被半写状态解析失败后写空（[]）。load-modify-save
   * 必须整体持锁串行化。ReentrantLock + IO.blocking：JVM 内进程级互斥，
   * 无创建点改动（SharedResources 默认参数 + 测试共用同一构造签名）。
   */
  private val lock = SubAgentTaskStore.processLock

  private def withLock[A](body: => A): IO[A] = IO.blocking {
    lock.lock()
    try body
    finally lock.unlock()
  }

  // ── 台账 #929（后台子智能体跨设备透明 · 2026-10-26）：写后外推钩 ────────────
  // 每次本 store 的记账写入（record/updateStatus/markRevived/remove/cancel 族）成功
  // 后，把受影响行交给钩（fire-and-forget：.start 派 fiber，绝不阻塞写路径——推送
  // 是跨设备网络面，写面等它 = 记账面被网络拖着走）。默认 null = no-op（单机形态
  // 零行为）；装配单点 = GatewayMain boot 的 AgentSessionSync.initialize（与
  // AgentIdentitySync 同缝同序）。结构防回声：远端收敛写入落在 neblink 投影仓
  // （RemoteAgentSessions），不经本 store ⇒ 本钩永不因远端帧而触发。
  @volatile private var writeHook: SubAgentTask => IO[Unit] = null

  private val storeVersion = new java.util.concurrent.atomic.AtomicLong(1L)
  @volatile private var cachedAllTasks: Option[(Long, List[SubAgentTask])] = None
  private val diskScanCount = new java.util.concurrent.atomic.AtomicLong(0L)
  private val diskBytesRead = new java.util.concurrent.atomic.AtomicLong(0L)

  def currentVersion: Long = storeVersion.get()
  def totalDiskScans: Long = diskScanCount.get()
  def totalDiskBytesRead: Long = diskBytesRead.get()

  def invalidateCache(): Unit =
    lock.lock()
    try
      cachedAllTasks = None
      storeVersion.incrementAndGet()
    finally lock.unlock()

  /** 装配写后外推钩（boot 单点调用；重复装配 = 后者胜，先例 = setSendDataFn）。 */
  def setWriteHook(fn: SubAgentTask => IO[Unit]): Unit =
    writeHook = fn

  /**
   * 钩触发（脱钩执行；钩异常只留日志，绝不回流写路径）。`.start` 必须处在
   * **运行位置**（flatMap 结果），包在 IO{} 纯块里只是被丢弃的描述——fiber 永不
   * 真正起（2026-10-26 自查修正）。
   */
  private def fireWriteHook(task: SubAgentTask): IO[Unit] =
    IO(Option(writeHook)).flatMap {
      case None => IO.unit
      case Some(fn) =>
        fn(task)
          .handleError(e => logger.warnSync(s"subagent-task write-hook failed for ${task.taskId}: ${e.getMessage}"))
          .start
          .void
    }

  private def sessionFile(parentSessionId: String): os.Path =
    // Guard: a blank parentSessionId (caller bug — e.g. an unsupervised
    // context with no session) must not silently write to ".json" where it
    // pollutes the directory and is never read back. Callers already wrap
    // store operations in handleErrorWith, so this degrades to a warn.
    if parentSessionId.isBlank then
      throw new IllegalArgumentException(
        s"subAgentTaskStore: blank parentSessionId refused (would write ${baseDir}/.json)"
      )
    baseDir / s"$parentSessionId.json"

  private def ensureBaseDirSync(): Unit =
    if !os.exists(baseDir) then os.makeDir.all(baseDir)

  private def readTasksSync(parentSessionId: String): List[SubAgentTask] =
    val f = sessionFile(parentSessionId)
    if !os.exists(f) then Nil
    else
      decode[List[SubAgentTask]](os.read(f)) match
        case Right(list) => list
        case Left(err) =>
          throw new IllegalStateException(s"Cannot read subagent tasks for $parentSessionId: ${err.getMessage}")

  private def writeTasksSync(parentSessionId: String, tasks: List[SubAgentTask]): Unit =
    ensureBaseDirSync()
    val target = sessionFile(parentSessionId)
    val temp = java.nio.file.Files.createTempFile(baseDir.toNIO, ".task-", ".tmp")
    try
      java.nio.file.Files.writeString(temp, tasks.asJson.noSpaces)
      val channel = java.nio.channels.FileChannel.open(temp, java.nio.file.StandardOpenOption.WRITE)
      try channel.force(true)
      finally channel.close()
      SubAgentTaskStore.moveAtomicWithRetry(temp, target.toNIO)
      cachedAllTasks = None
      storeVersion.incrementAndGet()
      // Directory fsync is unavailable on some filesystems; atomic visibility still holds.
      try
        val directory = java.nio.channels.FileChannel.open(baseDir.toNIO, java.nio.file.StandardOpenOption.READ)
        try directory.force(true)
        finally directory.close()
      catch case _: java.io.IOException | _: UnsupportedOperationException => ()
    finally java.nio.file.Files.deleteIfExists(temp)
    end try
  end writeTasksSync

  private val terminalExecutions = Set("finished", "failed", "cancelled", "interrupted")
  private val activeExecutions = Set("starting", "running", "waiting-input", "frozen", "restarting")

  private def nextRevision(task: SubAgentTask): Long =
    Math.addExact(task.committedRevision.getOrElse(0L), 1L)

  private def projectedStatus(execution: String): String = execution match
    case "finished" => "completed"
    case "interrupted" => "pending-recovery"
    case "starting" | "waiting-input" => "running"
    case other => other

  /** Explicit execution admission. Replaying the same identity never restarts it. */
  override def beginRun(
    task: SubAgentTask,
    runId: String,
    rootSessionId: String,
    executor: String
  ): IO[Either[String, SubAgentTask]] =
    withLock {
      require(runId.nonEmpty && rootSessionId.nonEmpty && executor.nonEmpty, "Run ownership must be nonempty")
      val rows = readTasksSync(task.parentSessionId)
      val existing = rows.find(_.taskId == task.taskId)
      existing match
        case Some(row) if row.runId.contains(runId) => Right((row, false))
        case Some(row) if row.notificationPending.contains(true) => Left("notification-pending")
        case Some(row) if row.runId.nonEmpty && !row.executionStatus.exists(terminalExecutions.contains) =>
          Left("active-run")
        case _ =>
          val now = System.currentTimeMillis()
          val row = task.copy(
            runId = Some(runId),
            committedRevision = Some(existing.fold(1L)(nextRevision)),
            rootSessionId = Some(rootSessionId),
            executor = Some(executor),
            status = "running",
            executionStatus = Some("starting"),
            statusAt = Some(now),
            completedAt = None,
            lastError = None,
            diagnostic = None,
            suspectedLostTerminal = None,
            activityAt = None,
            activityKind = None,
            activityLabel = None,
            resultRef = None,
            terminalReason = None,
            incomplete = None,
            notificationId = None,
            notificationPending = None,
            lossDeliveredAt = None,
            chainLoss = None
          )
          writeTasksSync(task.parentSessionId, rows.filterNot(_.taskId == task.taskId) :+ row)
          upgradeParentOrchestrationMode(task.parentSessionId)
          Right((row, true))
      end match
    }.flatMap(publishRunWrite)

  private def publishRunWrite(result: Either[String, (SubAgentTask, Boolean)]): IO[Either[String, SubAgentTask]] =
    result match
      case Left(reason) => IO.pure(Left(reason))
      case Right((row, changed)) => (if changed then fireWriteHook(row) else IO.unit).as(Right(row))

  private def mutateRun(parentSessionId: String, taskId: String, runId: String)(
    change: SubAgentTask => Either[String, SubAgentTask]
  ): IO[Either[String, SubAgentTask]] =
    withLock {
      val rows = readTasksSync(parentSessionId)
      rows.find(_.taskId == taskId) match
        case None => Left("task-not-found")
        case Some(row) if !row.runId.contains(runId) => Left("stale-run")
        case Some(row) =>
          change(row).map { updated =>
            if updated == row then (row, false)
            else
              val committed = updated.copy(committedRevision = Some(nextRevision(row)))
              writeTasksSync(parentSessionId, rows.map(t => if t.taskId == taskId then committed else t))
              (committed, true)
          }
    }.flatMap(publishRunWrite)

  /** Activity is a committed observation, not a synthetic liveness heartbeat. */
  override def updateRun(
    parentSessionId: String,
    taskId: String,
    runId: String,
    executionStatus: Option[String] = None,
    activityAt: Option[Long] = None,
    activityKind: Option[String] = None,
    activityLabel: Option[String] = None,
    diagnostic: Option[String] = None
  ): IO[Either[String, SubAgentTask]] =
    mutateRun(parentSessionId, taskId, runId) { row =>
      if row.executionStatus.exists(terminalExecutions.contains) then Left("terminal-run")
      else if executionStatus.exists(s => !activeExecutions.contains(s)) then Left("invalid-active-status")
      else if row.executionStatus.contains("running") && executionStatus.contains("starting") then
        Left("status-regression")
      else if activityAt.exists(at => row.activityAt.exists(_ > at)) then Left("stale-activity")
      else
        Right(
          row.copy(
            status = executionStatus.fold(row.status)(projectedStatus),
            executionStatus = executionStatus.orElse(row.executionStatus),
            statusAt =
              if executionStatus.exists(s => !row.executionStatus.contains(s)) then Some(System.currentTimeMillis())
              else row.statusAt,
            activityAt = activityAt.orElse(row.activityAt),
            activityKind = activityKind.orElse(row.activityKind),
            activityLabel = activityLabel.orElse(row.activityLabel),
            diagnostic = diagnostic.orElse(row.diagnostic)
          )
        )
    }

  /**
   * Re-open the existing run row after explicit protected recovery. The run id
   * stays unchanged; only the task projection revision advances.
   */
  def resumeRun(
    parentSessionId: String,
    taskId: String,
    runId: String,
    rootSessionId: String,
    executor: String
  ): IO[Either[String, SubAgentTask]] = withLock {
    require(runId.nonEmpty && rootSessionId.nonEmpty && executor.nonEmpty, "Run ownership must be nonempty")
    val rows = readTasksSync(parentSessionId)
    rows.find(_.taskId == taskId) match
      case None => Left("task-not-found")
      case Some(row) if !row.runId.contains(runId) => Left("stale-run")
      case Some(row) if Set("finished", "failed", "cancelled").contains(row.executionStatus.getOrElse("")) =>
        Left("terminal-run")
      case Some(row) if row.notificationPending.contains(true) => Left("notification-pending")
      case Some(row) =>
        val now = System.currentTimeMillis()
        val updated = row.copy(
          status = "running",
          executionStatus = Some("starting"),
          statusAt = Some(now),
          completedAt = None,
          terminalReason = None,
          lastError = None,
          incomplete = None,
          diagnostic = None,
          resultRef = None,
          notificationId = None,
          notificationPending = None,
          rootSessionId = Some(rootSessionId),
          executor = Some(executor),
          committedRevision = Some(nextRevision(row))
        )
        writeTasksSync(parentSessionId, rows.filterNot(_.taskId == taskId) :+ updated)
        Right(updated)
    end match
  }.flatMap {
    case Left(reason) => IO.pure(Left(reason))
    case Right(row) => fireWriteHook(row).as(Right(row))
  }

  /** A failed protected start retains its admission and shows recovery-required, never legacy failed. */
  def projectProtectedInterrupted(
    parentSessionId: String,
    taskId: String,
    runId: String,
    reason: String
  ): IO[Either[String, SubAgentTask]] = withLock {
    val rows = readTasksSync(parentSessionId)
    rows.find(_.taskId == taskId) match
      case None => Left("task-not-found")
      case Some(row) if !row.runId.contains(runId) => Left("stale-run")
      case Some(row) if row.executionStatus.contains("interrupted") => Right(row)
      case Some(row) if Set("finished", "failed", "cancelled").contains(row.executionStatus.getOrElse("")) =>
        Left("terminal-run")
      case Some(row) =>
        val now = System.currentTimeMillis()
        val updated = row.copy(
          status = "pending-recovery",
          executionStatus = Some("interrupted"),
          statusAt = Some(now),
          completedAt = None,
          terminalReason = Some(reason),
          lastError = None,
          incomplete = Some(true),
          resultRef = None,
          notificationId = None,
          notificationPending = Some(false),
          committedRevision = Some(nextRevision(row))
        )
        writeTasksSync(parentSessionId, rows.map(t => if t.taskId == taskId then updated else t))
        Right(updated)
    end match
  }.flatMap {
    case Left(reason) => IO.pure(Left(reason))
    case Right(row) => fireWriteHook(row).as(Right(row))
  }

  /**
   * Lock order is row lock → debtLock; CompletionDebtStore must never acquire a row lock.
   * Only current, active managed runs may persist their first completion evidence.
   */
  def recordManagedCompletionDebt(
    parent: String,
    task: String,
    run: String,
    messages: List[nebflow.shared.Message],
    turnFinal: Option[nebflow.shared.Message] = None
  ): IO[Boolean] = withLock {
    readTasksSync(parent).find(_.taskId == task) match
      case Some(row)
          if Set("subtask", "subagent").contains(row.source) && row.runId.contains(run) && row.status == "running" &&
            !row.executionStatus.exists(terminalExecutions.contains) =>
        nebflow.core.mail.CompletionDebtStore
          .recordManagedSync(
            nebflow.core.mail.CompletionDebtStore.ManagedDebt(parent, task, run, row.source, messages, turnFinal)
          )
      case _ => false
  }

  /** First terminal commit wins; a process exit never asserts business success. */
  override def completeRun(
    parentSessionId: String,
    taskId: String,
    runId: String,
    executionStatus: String,
    reason: Option[String] = None,
    resultRef: Option[String] = None,
    incomplete: Boolean = false,
    diagnostic: Option[String] = None,
    notificationId: Option[String] = None,
    notifyParent: Boolean = true
  ): IO[Either[String, SubAgentTask]] =
    val mutation = mutateRun(parentSessionId, taskId, runId) { row =>
      if !terminalExecutions.contains(executionStatus) then Left("invalid-terminal-status")
      else if row.executionStatus.exists(terminalExecutions.contains) then Left("terminal-run")
      else
        val now = System.currentTimeMillis()
        val computedChainLoss =
          if executionStatus == "finished" then readChainLossSync(taskId)
          else None
        Right(
          row.copy(
            status = projectedStatus(executionStatus),
            executionStatus = Some(executionStatus),
            statusAt = Some(now),
            completedAt = Some(now),
            terminalReason = reason,
            lastError = if executionStatus == "finished" then None else reason,
            resultRef = resultRef,
            incomplete = Some(incomplete),
            diagnostic = diagnostic.orElse(row.diagnostic),
            suspectedLostTerminal = None,
            notificationId =
              if executionStatus == "interrupted" || !notifyParent then None
              else Some(notificationId.getOrElse(s"$taskId#$runId")),
            notificationPending = Some(executionStatus != "interrupted" && notifyParent),
            lossDeliveredAt = None,
            chainLoss = computedChainLoss
          )
        )
    }
    IO(SubAgentTaskStore.authority(baseDir)).flatMap {
      case Some(authority) => authority.withUnprotectedSession(taskId)(mutation)
      case None if SubAgentTaskStore.retired(baseDir) =>
        IO.raiseError(new IllegalStateException("execution-authority-unavailable"))
      case None =>
        val executions = baseDir / os.up / "sessions" / taskId / "executions"
        IO.blocking(java.nio.file.Files.notExists(executions.toNIO, java.nio.file.LinkOption.NOFOLLOW_LINKS)).flatMap {
          case true => mutation
          case false => IO.raiseError(new IllegalStateException("execution-authority-unavailable"))
        }
    }

  end completeRun

  private[agent] def projectProtectedTerminalSync(
    parent: String,
    taskId: String,
    runId: String,
    resultRef: String
  ): Either[String, SubAgentTask] =
    lock.lock()
    try
      val rows = readTasksSync(parent)
      rows.find(_.taskId == taskId) match
        case None => Left("task-not-found")
        case Some(row) if !row.runId.contains(runId) => Left("stale-run")
        case Some(row) =>
          val notification = s"$taskId#$runId"
          val compatible = row.executionStatus.contains("finished") && row.resultRef.contains(resultRef) &&
            row.notificationId.contains(notification)
          if row.executionStatus.exists(terminalExecutions.contains) && !compatible then Left("terminal-run-conflict")
          else
            val now = System.currentTimeMillis()
            val updated =
              if compatible then row
              else
                val computedChainLoss = readChainLossSync(taskId)
                row.copy(
                  status = "completed",
                  executionStatus = Some("finished"),
                  statusAt = Some(now),
                  completedAt = Some(now),
                  terminalReason = None,
                  lastError = None,
                  resultRef = Some(resultRef),
                  incomplete = Some(false),
                  notificationId = Some(notification),
                  notificationPending = Some(true),
                  committedRevision = Some(nextRevision(row)),
                  lossDeliveredAt = None,
                  chainLoss = computedChainLoss
                )
            if !compatible then writeTasksSync(parent, rows.map(t => if t.taskId == taskId then updated else t))
            // File contents are already forced by writeTasksSync; directory fsync is
            // unavailable on Windows filesystems, where atomic visibility still holds.
            try
              val dir = java.nio.channels.FileChannel.open(baseDir.toNIO, java.nio.file.StandardOpenOption.READ)
              try dir.force(true)
              finally dir.close()
            catch case _: java.io.IOException | _: UnsupportedOperationException => ()
            Right(updated)
          end if
      end match
    finally lock.unlock()

    end try

  end projectProtectedTerminalSync

  /** Acknowledges durable mailbox enqueue, not recipient consumption. */
  override def acknowledgeNotification(
    parentSessionId: String,
    taskId: String,
    runId: String,
    notificationId: String
  ): IO[Either[String, SubAgentTask]] =
    mutateRun(parentSessionId, taskId, runId) { row =>
      if !row.notificationId.contains(notificationId) then Left("notification-mismatch")
      else Right(row.copy(notificationPending = Some(false)))
    }

  /** 陈旧待投递旗清除（见 [[SubAgentTaskStorePort.clearStalePendingNotification]]）。 */
  override def clearStalePendingNotification(
    parentSessionId: String,
    taskId: String,
    runId: String
  ): IO[Either[String, SubAgentTask]] =
    mutateRun(parentSessionId, taskId, runId) { row =>
      if row.notificationPending.contains(true) && Set("failed", "cancelled").contains(row.status) then
        Right(row.copy(notificationPending = Some(false)))
      else Left("not-stale-pending")
    }

  def loadTasks(parentSessionId: String): IO[List[SubAgentTask]] =
    withLock(readTasksSync(parentSessionId))

  /**
   * 星型子代理按父投影（delegate-ui 批 2026-10-08 · G3 查询面）：`GET /api/delegates/
   * :id/children` 的唯一数据源——本 store 本就按父分文件（`<parentSessionId>.json`），
   * 本投影 = 该文件的整表读（持锁纪律与 loadTasks 同缝）；条目自带 `source`
   * （subagent/subtask/delegate——嵌套 Delegate 也在本域；source 是**台账事实**，
   * 与已退役的 SubTask kind 无关），过滤归消费端。查无文件 =
   * Nil（子代理计数 0，绝不 404——空集是合法形态）。
   */
  def findByParent(parentSessionId: String): IO[List[SubAgentTask]] =
    withLock(readTasksSync(parentSessionId))

  /**
   * 全量任务行（#566 修复批：/api/chains 行投影的 taskStatus 权威读数——delegate
   * 终态（completed/failed/cancelled/ready-to-merge）的引擎侧唯一状态源）。
   * **单遍扫目录**（一次读全部父文件，不逐行 findByTaskId 全扫 N 遍——行投影
   * 每 refresh 一次，量级 = 活跃父会话文件数）。fail-soft：坏文件跳过。
   */
  override def findAllTasks(): IO[List[SubAgentTask]] =
    findAllTasksWithVersion().map(_._2)

  def findAllTasksWithVersion(): IO[(Long, List[SubAgentTask])] =
    withLock {
      val fastPath = nebflow.shared.SubscriptionReadFlags.snapshotFastPathEnabled
      cachedAllTasks match
        case Some(cached) if fastPath => cached
        case _ =>
          val ver = storeVersion.get()
          val list =
            if !os.exists(baseDir) then List.empty[SubAgentTask]
            else
              diskScanCount.incrementAndGet()
              os.list(baseDir)
                .filter(_.toString.endsWith(".json"))
                .flatMap { f =>
                  val raw = os.read.bytes(f)
                  diskBytesRead.addAndGet(raw.length.toLong)
                  decode[List[SubAgentTask]](new String(raw, java.nio.charset.StandardCharsets.UTF_8)).toOption
                    .getOrElse(List.empty[SubAgentTask])
                }
                .toList
          if fastPath then cachedAllTasks = Some((ver, list))
          (ver, list)
    }

  def saveTasks(parentSessionId: String, tasks: List[SubAgentTask]): IO[Unit] =
    withLock {
      val existing = readTasksSync(parentSessionId)
      require(
        !existing.exists(_.runId.nonEmpty) && !tasks.exists(_.runId.nonEmpty),
        "Managed tasks require run-fenced writes"
      )
      writeTasksSync(parentSessionId, tasks)
    }

  /** Record a new task at spawn time. */
  def recordTask(task: SubAgentTask): IO[Unit] =
    withLock {
      val existing = readTasksSync(task.parentSessionId)
      require(task.runId.isEmpty, "Managed tasks must be admitted with beginRun")
      require(!existing.exists(t => t.taskId == task.taskId && t.runId.nonEmpty), "Cannot replace a managed task")
      // Initialize legacy status timing without introducing execution identity.
      writeTasksSync(
        task.parentSessionId,
        readTasksSync(task.parentSessionId) :+ task.copy(statusAt = task.statusAt.orElse(Some(task.spawnedAt)))
      )
      upgradeParentOrchestrationMode(task.parentSessionId)
    } *> fireWriteHook(task.copy(statusAt = task.statusAt.orElse(Some(task.spawnedAt))))

  /**
   * G1 编排模式惰性升级挂钩（delegate-ui 批 2026-10-08，**单点**）：星型子代理记账
   * 动作（本 store recordTask）= 模式升级的唯一触发面——任何工具形（Subagent /
   * Subtask / 嵌套 Delegate）一经记账，父 delegate 的 orchestrationMode 升至
   * `subagent-star`（flow 结构由 ChainWrite 链登记成功点升 `agentflow`（tool-face-
   * agentflow-retire 批 2026-11-05 起该写点从已删的 AgentFlow 工具迁入
   * ChainWriteTool.upgradeOrchestrationModeOnRegister），值域顶、只上
   * 不下——见 [[DelegateRegistry.upgradeOrchestrationMode]] 的秩守卫）。双闸保守：
   * 前缀闸（`delegate-`）+ 记录闸（父确有 DelegateRegistry 记录）⇒ root/节点会话
   * 的同名记账零触碰；升级失败只 WARN，绝不影响记账主路径（fail-soft）。
   */
  private def upgradeParentOrchestrationMode(parentSessionId: String): Unit =
    if DelegateSessions.isDelegateSession(Some(parentSessionId)) then
      DelegateRegistry.upgradeOrchestrationMode(parentSessionId, DelegateRegistry.ModeSubagentStar) match
        case Right(()) => ()
        case Left(err) =>
          logger.warnSync(s"orchestrationMode upgrade skipped for '$parentSessionId': $err")

  /**
   * Update a task's status. #692：每次状态写入都刷新 statusAt = now——它是重启
   * 屏障 watchdog 的「当前状态已持续多久」判据输入（restarting 行超龄判读）。
   * 🔴 签名保持端口镜像逐字一致（defaulted 尾参扩展会复发前缀重载二义性——
   * 诊断通道走 [[setDiagnostic]] 专面，与 [[markRevived]] 同款纪律）。
   */
  def updateStatus(
    parentSessionId: String,
    taskId: String,
    status: String,
    retryCount: Option[Int] = None,
    lastError: Option[String] = None,
    completedAt: Option[Long] = None
  ): IO[Unit] =
    withLock {
      val now = System.currentTimeMillis()
      val current = readTasksSync(parentSessionId)
      // R1 缝隙 B 修（2026-10-28）：命中才写——行未命中 = 零落盘（不重写父文件、
      // 父文件缺失也绝不凭空建文件/造空行，「调用方以为写了」改由 miss 留痕出声）。
      val updated = current.find(t => t.taskId == taskId && t.runId.isEmpty).map { _ =>
        current.map { t =>
          if t.taskId == taskId then
            t.copy(
              status = status,
              retryCount = retryCount.getOrElse(t.retryCount),
              lastError = lastError.orElse(t.lastError),
              completedAt = completedAt.orElse(t.completedAt),
              statusAt = Some(now),
              committedRevision = Some(nextRevision(t))
            )
          else t
        }
      }
      updated.foreach(rows => writeTasksSync(parentSessionId, rows))
      updated.flatMap(_.find(_.taskId == taskId))
    }.flatMap {
      // 台账 #929：状态面有写 ⇒ 外推钩（行未命中 = 无此任务，零外推）。
      case Some(row) => fireWriteHook(row)
      case None =>
        // R1 缝隙 B 修（2026-10-28 实施批 · 报告二 §1.3）：行未命中（父文件缺失
        // ∨ 无此任务行）**不再静默 no-op**——WARN 告警 + 有界留痕（missTrace，
        // `recentStatusMisses` 诊断/测试断言面）。状态机零改动：未命中仍是不写
        // （绝不凭空造行）；改变的是「写了但什么都没发生」从不可见变为显式可见
        // ——取消意图全押任务行的时代，「调用方以为写了」必须出声。
        val note = s"parent=$parentSessionId taskId=$taskId status=$status (no row matched — write was a NO-OP)"
        IO(logger.warnSync(s"[task-status-miss] updateStatus missed: $note")) *> recordMiss(note)
    }

  /**
   * Silent-completion diagnostic channel (delegate empty-receipt governance): write
   * the structured terminal diagnostic onto the task row when the completed leg's
   * final assistant turn carried no usable text (`None` = no-op — the normal
   * completion path must stay zero-extra-work). Dedicated method rather than a
   * defaulted tail param on [[updateStatus]]: that would recreate the
   * prefix-overload ambiguity this store already avoided via [[markRevived]].
   * `lastError` deliberately stays None on completed rows, so the panel can tell
   * "worked silently" from "failed" at a glance. Same hit-only discipline as
   * [[updateStatus]]: a miss is a NO-OP write, loudly traced.
   */
  def setDiagnostic(parentSessionId: String, taskId: String, diagnostic: Option[String]): IO[Unit] =
    diagnostic match
      case None => IO.unit
      case Some(diag) =>
        withLock {
          val current = readTasksSync(parentSessionId)
          val updated = current.find(t => t.taskId == taskId && t.runId.isEmpty).map { _ =>
            current.map { t =>
              if t.taskId == taskId then t.copy(diagnostic = Some(diag), committedRevision = Some(nextRevision(t)))
              else t
            }
          }
          updated.foreach(rows => writeTasksSync(parentSessionId, rows))
          updated.flatMap(_.find(_.taskId == taskId))
        }.flatMap {
          case Some(_) => IO.unit
          case None =>
            val note =
              s"parent=$parentSessionId taskId=$taskId diagnostic=${diag.take(120)} (no row matched — write was a NO-OP)"
            IO(logger.warnSync(s"[task-status-miss] setDiagnostic missed: $note")) *> recordMiss(note)
        }

  /**
   * 状态写未命中留痕（R1-B 修）：有界环形（最近 [[MissTraceCap]] 条，进程内诊断
   * 面——台账文件是唯一真相，本留痕只为「谁在什么时候写丢了」可被问起）。
   */
  private val missTrace = new java.util.concurrent.ConcurrentLinkedDeque[String]
  private val MissTraceCap = 64

  private def recordMiss(note: String): IO[Unit] = IO.blocking {
    missTrace.addLast(note)
    while missTrace.size() > MissTraceCap do missTrace.pollFirst()
  }

  /** 最近的状态写未命中记录（诊断/测试断言面；新者在前）。 */
  def recentStatusMisses: List[String] =
    val it = missTrace.descendingIterator()
    val buf = List.newBuilder[String]
    while it.hasNext do buf += it.next()
    buf.result()

  /**
   * 监督链自动恢复批（2026-10-22）：**boot 复活记账**（专面专名——updateStatus
   * 签名零扩，避免 defaulted 参数前缀重载的二义性）。行翻 running + 复活预算
   * +1 + 复活时刻 + `clearLastError` 清掉旧错误（复活 = 新执行窗口，旧错不随行）。
   */
  override def markRevived(
    parentSessionId: String,
    taskId: String,
    revivalCount: Int,
    revivedAt: Long
  ): IO[Unit] =
    withLock {
      val now = System.currentTimeMillis()
      val updated = readTasksSync(parentSessionId).map { t =>
        if t.taskId == taskId && t.runId.isEmpty then
          t.copy(
            status = "running",
            revivalCount = Some(revivalCount),
            revivedAt = Some(revivedAt),
            lastError = None,
            completedAt = None,
            statusAt = Some(now)
          )
        else t
      }
      writeTasksSync(parentSessionId, updated)
      updated.find(_.taskId == taskId)
    }.flatMap {
      case Some(row) => fireWriteHook(row)
      case None => IO.unit
    }

  /** Manual disposal of a flagged orphan only; a resolved or unflagged row is refused. */
  def forceTerminalizeFlagged(parent: String, taskId: String, reason: String): IO[Either[String, SubAgentTask]] =
    withLock {
      val rows = readTasksSync(parent)
      rows.find(_.taskId == taskId) match
        case None => Left("task-not-found")
        case Some(row) if !row.suspectedLostTerminal.contains(true) => Left("not-flagged")
        case Some(row) if Set("completed", "failed", "cancelled").contains(row.status) => Left("already-terminal")
        case Some(row) =>
          val now = System.currentTimeMillis()
          val updated = row.copy(
            status = "failed",
            executionStatus = Some("failed"),
            lastError = Some(reason),
            terminalReason = Some(s"[manual force-terminalize] $reason"),
            incomplete = Some(true),
            completedAt = Some(now),
            statusAt = Some(now),
            committedRevision = Some(nextRevision(row))
          )
          writeTasksSync(parent, rows.map(t => if t.taskId == taskId then updated else t))
          Right(updated)
      end match
    }.flatMap {
      case Left(reason) => IO.pure(Left(reason))
      case Right(row) => fireWriteHook(row).as(Right(row))
    }

  /** Mark an invalid protected terminal projection without altering its execution outcome. */
  def markInvalidTerminalEnvelope(observed: SubAgentTask): IO[Boolean] = withLock {
    val rows = readTasksSync(observed.parentSessionId)
    rows.find(_.taskId == observed.taskId) match
      case Some(row)
          if row.runId == observed.runId && row.committedRevision == observed.committedRevision &&
            row.executionStatus.contains("finished") && !row.suspectedLostTerminal.contains(true) =>
        val updated = row.copy(suspectedLostTerminal = Some(true), committedRevision = Some(nextRevision(row)))
        writeTasksSync(row.parentSessionId, rows.map(t => if t.taskId == row.taskId then updated else t))
        Some(updated)
      case _ => None
  }.flatMap {
    case Some(row) => fireWriteHook(row).as(true)
    case None => IO.pure(false)
  }

  /** Mark only an unchanged unresolved execution; first mark emits the alert. */
  def markSuspectedLostTerminal(observed: SubAgentTask): IO[Boolean] = withLock {
    val rows = readTasksSync(observed.parentSessionId)
    rows.find(_.taskId == observed.taskId) match
      case Some(row)
          if row.runId == observed.runId && row.committedRevision == observed.committedRevision &&
            Set("running", "pending-recovery").contains(row.status) && !row.suspectedLostTerminal.contains(true) =>
        val updated = row.copy(suspectedLostTerminal = Some(true), committedRevision = Some(nextRevision(row)))
        writeTasksSync(row.parentSessionId, rows.map(t => if t.taskId == row.taskId then updated else t))
        Some(updated)
      case _ => None
  }.flatMap {
    case Some(row) => fireWriteHook(row).as(true)
    case None => IO.pure(false)
  }

  /** 将项目绑定已失效的运行中/待恢复/冻结任务转为明确可见的 failed 状态（幂等）。 */
  override def markBindingInvalid(observed: SubAgentTask, reason: String): IO[Boolean] = withLock {
    val rows = readTasksSync(observed.parentSessionId)
    rows.find(_.taskId == observed.taskId) match
      case Some(row)
          if row.runId == observed.runId &&
            Set("running", "restarting", "pending-recovery", "frozen").contains(row.status) =>
        val now = System.currentTimeMillis()
        val updated = row.copy(
          status = "failed",
          executionStatus = row.executionStatus.map(_ => "failed"),
          terminalReason = Some(reason),
          lastError = Some(reason),
          completedAt = Some(now),
          statusAt = Some(now),
          committedRevision = Some(nextRevision(row))
        )
        writeTasksSync(row.parentSessionId, rows.map(t => if t.taskId == row.taskId then updated else t))
        Some(updated)
      case _ => None
  }.flatMap {
    case Some(row) => fireWriteHook(row).as(true)
    case None => IO.pure(false)
  }

  /** Reconcile only the unchanged legacy row; never overwrite cancellation or another run. */
  def completeDeliveredLegacy(parent: String, taskId: String, toolCallId: String): IO[Boolean] =
    withLock {
      val rows = readTasksSync(parent)
      rows.find(_.taskId == taskId) match
        case Some(row)
            if row.source == "subagent" && row.runId.isEmpty &&
              Set("running", "pending-recovery").contains(row.status) && row.toolCallId.contains(toolCallId) =>
          val now = System.currentTimeMillis()
          val updated = row.copy(
            status = "completed",
            completedAt = Some(now),
            statusAt = Some(now),
            suspectedLostTerminal = None,
            committedRevision = Some(nextRevision(row))
          )
          writeTasksSync(parent, rows.map(t => if t.taskId == taskId then updated else t))
          Some(updated)
        case _ => None
      end match
    }.flatMap {
      case Some(row) => fireWriteHook(row).as(true)
      case None => IO.pure(false)
    }

  /** Remove a task (called after successful completion + grace period). */
  def removeTask(parentSessionId: String, taskId: String): IO[Unit] =
    withLock {
      val before = readTasksSync(parentSessionId)
      val removed = before.find(_.taskId == taskId)
      writeTasksSync(parentSessionId, before.filterNot(_.taskId == taskId))
      removed
    }.flatMap {
      // 台账 #929：原域剪行 = 显式墓碑外推（status="removed"）——对端据此退役该行
      // （LWW 戳 = 剪行时刻，必新于既有终态）。缺席不外推（无从构行）。
      case Some(row) =>
        fireWriteHook(
          row.copy(status = SubAgentTaskStore.StatusRemoved, statusAt = Some(System.currentTimeMillis()))
        )
      case None => IO.unit
    }

  // bg-lifecycle 批 B1（2026-12-01 作者裁定「一键清理已完成／已取消」）：服务端批量
  // 剪行值域 = 真终态三档；pending-recovery 保留——它是「待你恢复」的动作面，剪了就
  // 没得恢复。running/restarting 当然不碰（在飞红线）。
  private val ClearableTerminalStatuses = Set("completed", "cancelled", "failed")

  /**
   * 单遍剪行（本 store 内**唯一**的批量剪行实现；调用方给判据）——每父文件一次
   * 读-改-写（锁内串行：逐行 removeTask 是 N² 次全文件重写）。坏文件跳过（与
   * findAllTasks / findRunningTasks 同纪律）。返回被剪行（父 id → 行原文）。
   */
  private def pruneRowsSync(doomed: (String, SubAgentTask) => Boolean): IO[List[(String, SubAgentTask)]] =
    withLock {
      if !os.exists(baseDir) then List.empty[(String, SubAgentTask)]
      else
        val removed = scala.collection.mutable.ListBuffer.empty[(String, SubAgentTask)]
        os.list(baseDir)
          .filter(_.toString.endsWith(".json"))
          .foreach { f =>
            val parent = f.last.stripSuffix(".json")
            decode[List[SubAgentTask]](os.read(f)) match
              case Right(list) =>
                val doomedRows = list.filter(t => doomed(parent, t))
                if doomedRows.nonEmpty then
                  val doomedIds = doomedRows.map(_.taskId).toSet
                  writeTasksSync(parent, list.filterNot(t => doomedIds.contains(t.taskId)))
                  doomedRows.foreach(t => removed += (parent -> t))
              case Left(_) => () // 坏文件跳过，不拖垮整批清理
          }
        removed.toList
    }.flatMap { removed =>
      // 档案 #929：剪行 = 显式墓碑外推（与 removeTask 同形：LWW 戳 = 剪行时刻，
      // 对端据此退役该行——跨端收敛的唯一载体）。
      val now = System.currentTimeMillis()
      removed
        .traverse_ { case (_, row) =>
          fireWriteHook(row.copy(status = SubAgentTaskStore.StatusRemoved, statusAt = Some(now)))
        }
        .as(removed)
    }

  /**
   * 一键清理终态行（bg-lifecycle 批 B1）：把 completed / cancelled / failed 行剪除
   * （判据与实现单点 = [[pruneRowsSync]]）。`skipPinned` 由路由侧给（registry pinnedAt
   * 在场的行跳过——与 DelegateTerminalTtl「Pinned 永不清」同语义）。每剪一行外推
   * removed 墓碑（跨端收敛的唯一载体，台账 #929 同缝）。
   *
   * 返回被剪行（父 id → 行原文，供路由回执与墓碑构造）。
   */
  def clearTerminalRows(skipPinned: String => Boolean): IO[List[(String, SubAgentTask)]] =
    pruneRowsSync((_, t) => ClearableTerminalStatuses.contains(t.status) && !skipPinned(t.taskId))

  /**
   * 按 taskId 集合批量剪行（面板残行清理批 2026-12-05「清理全部已失效」）：判据由
   * 调用方给（已失效判定单点 = `DelegateStaleness`），本面只做单遍剪行 + 墓碑外推。
   * 空集合 = 零读盘（面板上没有已失效行时这条端点不产生 IO）。
   */
  def removeTaskIds(ids: Set[String]): IO[List[(String, SubAgentTask)]] =
    if ids.isEmpty then IO.pure(Nil)
    else pruneRowsSync((_, t) => ids.contains(t.taskId))

  /**
   * V1 (2026-09-03): mark every in-flight task of a parent session cancelled.
   * Called by deleteSession's cascade-stop — the parent (and its children with
   * it) is being deleted, so no result can ever be delivered; the terminal
   * record keeps the task store truthful AND keeps the V2 startup sweep from
   * later "recovering" tasks whose parent session no longer exists. Returns
   * the cancelled task ids (for the delete log).
   */
  def cancelRunningForParent(parentSessionId: String, reason: String): IO[List[String]] =
    withLock {
      val now = System.currentTimeMillis()
      val existing = readTasksSync(parentSessionId)
      val inFlight = existing.filter(t => t.status == "running" || t.status == "restarting")
      if inFlight.isEmpty then (Nil, Nil)
      else
        val updated = existing.map { t =>
          if t.status == "running" || t.status == "restarting" then
            t.copy(
              status = "cancelled",
              lastError = Some(reason),
              completedAt = Some(now),
              statusAt = Some(now),
              executionStatus = t.runId.map(_ => "cancelled").orElse(t.executionStatus),
              terminalReason = t.runId.map(_ => reason).orElse(t.terminalReason),
              committedRevision = Some(nextRevision(t))
            )
          else t
        }
        writeTasksSync(parentSessionId, updated)
        (inFlight.map(_.taskId), updated.filter(t => inFlight.exists(_.taskId == t.taskId)))
      end if
    }.flatMap { case (ids, rows) =>
      // 台账 #929：级联取消的每一行都外推（终态落账的远端对称面）。
      rows.traverse_(fireWriteHook).as(ids)
    }

  /**
   * Find all in-flight tasks ("running" ∪ "restarting" — #692 修批：restarting 行
   * 同样在飞，10-21 实测僵尸正是「respawn 半途引擎重启 → restarting 行既不在
   * running 清单里被启动清扫捞到、又无 actor 接管」卡死 7.5h)。消费方 = 启动
   * 恢复清扫（SubAgentStartupRecovery）与热重启在飞判定——两处都需要「还有没
   * 收尾的活」，restarting 理应同票。
   */
  def findRunningTasks: IO[List[SubAgentTask]] = withLock {
    if !os.exists(baseDir) then Nil
    else
      os.list(baseDir)
        .flatMap { f =>
          if f.toString.endsWith(".json") then
            decode[List[SubAgentTask]](os.read(f)) match
              case Right(list) => list.filter(t => t.status == "running" || t.status == "restarting")
              case Left(_) => Nil
          else Nil
        }
        .toList
  }
    .handleErrorWith(e => logger.warn(s"findRunningTasks failed: ${e.getMessage}").as(Nil))

  /**
   * AgentControl（spec §2 status 命令）：按 taskId 全目录反查任务记录——registry
   * 无记录时检测孤儿任务（task status=running 但 actor 已不存在），也用于
   * restart 前区分 ephemeral Delegate（有任务记录）与 persistent（无记录）。
   * 文件数 = 活跃父会话数（量小），线性扫描可接受。
   */
  def findByTaskId(taskId: String): IO[Option[SubAgentTask]] =
    withLock {
      if !os.exists(baseDir) then None
      else
        os.list(baseDir)
          .flatMap { f =>
            if f.toString.endsWith(".json") then
              decode[List[SubAgentTask]](os.read(f)) match
                case Right(list) => list.filter(_.taskId == taskId)
                case Left(_) => Nil
            else Nil
          }
          .headOption
    }
      .handleErrorWith(e => logger.warn(s"findByTaskId failed: ${e.getMessage}").as(None))

  override def findPendingLossTasks(parentSessionId: String): IO[List[SubAgentTask]] =
    if parentSessionId == null || parentSessionId.trim.isEmpty then IO.pure(Nil)
    else
      withLock {
        readTasksSync(parentSessionId).filter(SubAgentTaskStore.isPendingLossRow)
      }.handleErrorWith(e => logger.warn(s"findPendingLossTasks failed for $parentSessionId: ${e.getMessage}").as(Nil))

  override def markLossDelivered(parentSessionId: String, taskIds: List[String], deliveredAtMs: Long): IO[Int] =
    if parentSessionId == null || parentSessionId.trim.isEmpty || taskIds.isEmpty then IO.pure(0)
    else
      val targetIds = taskIds.toSet
      withLock {
        val rows = readTasksSync(parentSessionId)
        var updatedCount = 0
        val nextRows = rows.map { row =>
          if targetIds.contains(row.taskId) && SubAgentTaskStore.isPendingLossRow(row) then
            updatedCount += 1
            row.copy(lossDeliveredAt = Some(deliveredAtMs))
          else row
        }
        if updatedCount > 0 then writeTasksSync(parentSessionId, nextRows)
        updatedCount
      }.handleErrorWith(e => logger.warn(s"markLossDelivered failed for $parentSessionId: ${e.getMessage}").as(0))

  override def readChainLoss(delegateSessionId: String): IO[Option[ChainLossSummary]] =
    if delegateSessionId == null || delegateSessionId.trim.isEmpty then IO.pure(None)
    else
      withLock {
        readChainLossSync(delegateSessionId)
      }.handleErrorWith(e => logger.warn(s"readChainLoss failed for $delegateSessionId: ${e.getMessage}").as(None))

  private def readChainLossSync(delegateSessionId: String): Option[ChainLossSummary] =
    if delegateSessionId == null || delegateSessionId.trim.isEmpty then None
    else
      val children =
        try readTasksSync(delegateSessionId)
        catch case _: Throwable => Nil
      val lost = children.filter(SubAgentTaskStore.isLossTerminalRow)
      if lost.isEmpty then None
      else
        val members = lost.map { c =>
          ChainLossMember(
            taskId = c.taskId,
            description = c.description,
            status = c.executionStatus.getOrElse(c.status),
            lastErrorFirstLine = SubAgentTaskStore.firstErrorLine(c.lastError.orElse(c.terminalReason)),
            at = c.completedAt.orElse(c.statusAt)
          )
        }
        Some(ChainLossSummary(count = members.size, members = members))

end SubAgentTaskStore

object SubAgentTaskStore:
  // A process-wide lock also covers path aliases and stores opened before a directory exists.
  private val processLock = new java.util.concurrent.locks.ReentrantLock()
  private var authorities = Map.empty[os.Path, nebflow.core.ExecutionCommitPort]
  private var retiredAuthorities = Set.empty[os.Path]

  private def installAuthority(base: os.Path, port: nebflow.core.ExecutionCommitPort): Unit = synchronized {
    require(!authorities.contains(base), "task authority already installed")
    authorities += base -> port
    retiredAuthorities -= base
  }

  private def releaseAuthority(base: os.Path, port: nebflow.core.ExecutionCommitPort): Unit = synchronized {
    require(authorities.get(base).contains(port), "task authority mismatch")
    authorities -= base
    retiredAuthorities += base
  }

  private def retired(base: os.Path): Boolean = synchronized { retiredAuthorities.contains(base) }

  private def authority(base: os.Path): Option[nebflow.core.ExecutionCommitPort] = synchronized {
    authorities.get(base)
  }

  /** 剪行墓碑状态（#929：removeTask 外推专用值——对端退役行判据；不落盘）。 */
  val StatusRemoved: String = "removed"

  private val LossSources: Set[String] = Set("delegate", "subagent")
  private val LossStatuses: Set[String] = Set("failed", "interrupted")

  def isLossTerminalRow(task: SubAgentTask): Boolean =
    task.executionStatus.exists(LossStatuses.contains) || LossStatuses.contains(task.status)

  def isPendingLossRow(task: SubAgentTask): Boolean =
    LossSources.contains(task.source) && isLossTerminalRow(task) && task.lossDeliveredAt.isEmpty

  def firstErrorLine(raw: Option[String]): String =
    raw.flatMap(_.linesIterator.map(_.trim).find(_.nonEmpty)).getOrElse("")

  def formatChainLossReceipt(summary: ChainLossSummary): String =
    val header = s"\n[delegate-chain-loss] Completed with ${summary.count} lost child task(s) (已完成 · 有损耗):"
    val lines = summary.members.map { m =>
      val desc = if m.description.trim.nonEmpty then m.description.trim else m.taskId
      val err = if m.lastErrorFirstLine.nonEmpty then s" | reason: ${m.lastErrorFirstLine}" else ""
      s"- ${m.taskId} (${m.status}): $desc$err"
    }
    (header :: lines).mkString("\n")

  private val moveRetryDelaysMs: List[Long] = List(50L, 150L, 450L)

  /**
   * Bounded backoff retry for `Files.move(..., ATOMIC_MOVE, REPLACE_EXISTING)` on
   * transient `AccessDeniedException` (e.g. Windows reader without `FILE_SHARE_DELETE`).
   * Real/persistent denials rethrow unchanged after exhausting the budget; never
   * falls back to non-atomic overwrite.
   */
  private[agent] def moveAtomicWithRetry(
    temp: java.nio.file.Path,
    target: java.nio.file.Path,
    delaysMs: List[Long] = moveRetryDelaysMs
  ): Unit =
    @annotation.tailrec
    def attempt(remaining: List[Long]): Unit =
      val outcome =
        try
          java.nio.file.Files.move(
            temp,
            target,
            java.nio.file.StandardCopyOption.ATOMIC_MOVE,
            java.nio.file.StandardCopyOption.REPLACE_EXISTING
          )
          Right(())
        catch case e: java.nio.file.AccessDeniedException => Left(e)
      outcome match
        case Right(()) => ()
        case Left(e) =>
          remaining match
            case delayMs :: tail =>
              try Thread.sleep(delayMs)
              catch
                case _: InterruptedException =>
                  Thread.currentThread().interrupt()
                  throw e
              attempt(tail)
            case Nil => throw e
    attempt(delaysMs)

end SubAgentTaskStore
