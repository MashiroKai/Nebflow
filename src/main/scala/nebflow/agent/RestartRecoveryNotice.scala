package nebflow.agent

import cats.effect.IO
import cats.syntax.all.*
import nebflow.core.delegate.{DelegateRegistry, SessionResumption}
import nebflow.core.{RestartNotice, ResumeHandoff, SessionStore, WatchdogRestartNotice}
import nebflow.shared.{Message, MessageRole, NebflowLogger, SubAgentTask}

/**
 * 引擎重启统一通报调度（restart-notice 批）：
 *   - 合并看门狗拉起通知（a089d0702）与通用重启/崩溃通报为单一通道，每次重启每 owner 根会话最多收到一条；
 *   - 仅当「在使用中」（pending-recovery / frozen 行 ≥ 1、或根会话上一轮被中断、或有被杀后台任务）
 *     或有看门狗拉起记录时触发；无在飞工作且非看门狗拉起时静默；
 *   - 严格只发消息通报，不自动复活任何会话、不改动 `pending-recovery` / `frozen` 行状态。
 */
object RestartRecoveryNotice:

  private val logger = NebflowLogger.forName("nebflow.agent.restart-notice")

  val MaxDisplayTitleChars: Int = 40

  enum RecoveryDisposition:
    case InPlaceReady
    case CheckpointRollback(unresolvedTools: List[(String, String)], keptMessages: Int, droppedSteps: Int)
    case Unrecoverable(reason: String)

  final case class PendingItem(
    task: SubAgentTask,
    ownerRootSessionId: String,
    displayTitle: String,
    ledgerTaskNumber: Option[String],
    disposition: RecoveryDisposition
  )

  final case class RootInterruptState(
    interrupted: Boolean,
    detail: String
  )

  final case class NoticeSummary(
    cause: RestartNotice.RestartCause,
    restartedAtMs: Long,
    prevLastActiveAtMs: Option[Long],
    notifiedRoots: List[String]
  )

  def truncateTitle(raw: String, maxChars: Int = MaxDisplayTitleChars): String =
    val clean = Option(raw).getOrElse("").replaceAll("\\s+", " ").trim
    if clean.length <= maxChars then clean
    else clean.take(maxChars - 1) + "…"

  /** 沿 parentSessionId 向上解析 owner 根会话 id（防环最多 16 跳）。 */
  def resolveOwnerRootSessionId(
    task: SubAgentTask,
    allTasksById: Map[String, SubAgentTask],
    defaultRootSessionId: String,
    registryLookup: String => Option[DelegateRegistry.Record] = id => DelegateRegistry.find(id)
  ): String =
    val direct = task.rootSessionId.map(_.trim).filter(_.nonEmpty)
    if direct.isDefined then direct.get
    else
      var current = task.parentSessionId.trim
      val visited = scala.collection.mutable.Set(task.taskId)
      var hops = 0
      var resolved: Option[String] = None
      while current.nonEmpty && hops < 16 && resolved.isEmpty do
        if visited.contains(current) then resolved = Some(defaultRootSessionId)
        else
          visited += current
          val fromTask = allTasksById.get(current)
          val fromReg = registryLookup(current)
          (fromTask, fromReg) match
            case (Some(parentTask), _) =>
              val r = parentTask.rootSessionId.map(_.trim).filter(_.nonEmpty)
              if r.isDefined then resolved = r
              else current = parentTask.parentSessionId.trim
            case (None, Some(parentRec)) =>
              current = parentRec.parentSessionId.trim
            case (None, None) =>
              resolved = Some(current)
        hops += 1
      resolved.filter(_.nonEmpty).getOrElse(defaultRootSessionId)

  def detectRootInterruption(messages: List[Message]): RootInterruptState =
    if messages.isEmpty then RootInterruptState(interrupted = false, detail = "无历史消息")
    else
      val rb = ResumeHandoff.rollbackToCheckpoint(messages)
      if rb.rolledBack then
        val toolsStr =
          if rb.unresolvedTools.isEmpty then "未知工具调用"
          else rb.unresolvedTools.map { case (n, id) => s"$n($id)" }.mkString("、")
        RootInterruptState(
          interrupted = true,
          detail = s"上一轮在工具调用中途被中断（未决工具：$toolsStr；已自动保留前 ${rb.verifiedMessages.size} 条已验证消息，可从检查点继续）"
        )
      else
        messages.lastOption match
          case Some(Message(MessageRole.User, _, _, _, _, _)) =>
            RootInterruptState(
              interrupted = true,
              detail = "上一轮在等待模型响应期间被中断（最后一条消息为用户/系统输入）"
            )
          case _ =>
            RootInterruptState(interrupted = false, detail = "上一轮已正常结束")

  def classifyTask(
    task: SubAgentTask,
    sessionStore: SessionStore,
    registryLookup: String => Option[DelegateRegistry.Record] = id => DelegateRegistry.find(id)
  ): IO[RecoveryDisposition] =
    val regOpt = registryLookup(task.taskId)
    if regOpt.exists(_.cancelRequestedAt.isDefined) then
      IO.pure(RecoveryDisposition.Unrecoverable("已存在取消墓碑（cancelRequestedAt），不可唤醒"))
    else
      sessionStore.loadMessagesForSession(task.taskId).attempt.flatMap {
        case Left(err) =>
          IO.pure(RecoveryDisposition.Unrecoverable(s"转录历史读盘失败（${err.getMessage}）"))
        case Right(msgs) if msgs.isEmpty =>
          IO.pure(RecoveryDisposition.Unrecoverable("转录历史缺失（0 条消息，无检查点可回退）"))
        case Right(msgs) =>
          val rb = ResumeHandoff.rollbackToCheckpoint(msgs)
          if !rb.rolledBack then IO.pure(RecoveryDisposition.InPlaceReady)
          else
            ResumeHandoff.recoverableAskHostOnly(task.taskId, msgs).map {
              case true => RecoveryDisposition.InPlaceReady
              case false if rb.verifiedMessages.isEmpty =>
                RecoveryDisposition.Unrecoverable("未决工具调用之前无已验证检查点，无法回退")
              case false =>
                RecoveryDisposition.CheckpointRollback(
                  unresolvedTools = rb.unresolvedTools,
                  keptMessages = rb.verifiedMessages.size,
                  droppedSteps = rb.droppedCount
                )
            }
      }

  def formatItemLine(item: PendingItem): String =
    val taskNoStr = item.ledgerTaskNumber.map(n => s" | 任务=#$n").getOrElse("")
    val dispDetail = item.disposition match
      case RecoveryDisposition.InPlaceReady => "可原地唤醒（历史完整）"
      case RecoveryDisposition.CheckpointRollback(tools, kept, dropped) =>
        val tStr =
          if tools.isEmpty then "未知步骤"
          else tools.map { case (n, id) => s"$n($id)" }.mkString("、")
        s"可从检查点恢复（未知工具：$tStr；可回退保留前 $kept 条、丢弃 $dropped 条）"
      case RecoveryDisposition.Unrecoverable(reason) =>
        s"需重派／无法恢复（$reason）"
    s"- `${item.task.taskId}` | ${item.displayTitle}$taskNoStr | 状态=${item.task.status} | $dispDetail"

  def formatNotification(
    cause: RestartNotice.RestartCause,
    restartedAtMs: Long,
    prevLastActiveAtMs: Option[Long],
    rootInterrupt: RootInterruptState,
    items: List[PendingItem],
    killedBgTasks: List[RestartNotice.BgTaskSnapshotEntry]
  ): String =
    val sb = new StringBuilder
    sb.append("[系统通知 · 引擎已重启]\n")
    sb.append(s"- 重启时刻：${RestartNotice.formatTs(restartedAtMs)}\n")
    sb.append(s"- 上一实例最后活动时刻：${prevLastActiveAtMs.map(RestartNotice.formatTs).getOrElse("未知")}\n")
    sb.append(s"- 重启原因：${cause.label}\n")
    sb.append(s"- 判定依据：${cause.evidence}\n")
    sb.append(s"- 根会话状态：${rootInterrupt.detail}\n")

    if killedBgTasks.nonEmpty then
      sb.append(s"\n### 上一实例被中断的后台任务（${killedBgTasks.size}）\n")
      killedBgTasks.foreach { bg =>
        val title = truncateTitle(bg.description)
        sb.append(s"- `${bg.jobId}` | $title | 类型=${bg.kind} | 所属会话=${bg.sessionId}\n")
      }

    val inPlace = items.filter(_.disposition == RecoveryDisposition.InPlaceReady)
    val rollbackable = items.collect { case i @ PendingItem(_, _, _, _, _: RecoveryDisposition.CheckpointRollback) =>
      i
    }
    val unrecoverable = items.collect { case i @ PendingItem(_, _, _, _, _: RecoveryDisposition.Unrecoverable) => i }

    if items.nonEmpty then
      sb.append(s"\n### 待恢复工作清单（共 ${items.size} 项）\n")
      if inPlace.nonEmpty then
        sb.append(s"\n#### 1. 可原地唤醒（${inPlace.size} 项，可通过 Mail 或面板恢复按钮继续）\n")
        inPlace.foreach(i => sb.append(formatItemLine(i)).append("\n"))
      if rollbackable.nonEmpty then
        sb.append(
          s"\n#### 2. 已支持检查点回退恢复（${rollbackable.size} 项，唤醒后将自动回退到最近正常边界并提示核实现场）\n"
        )
        rollbackable.foreach(i => sb.append(formatItemLine(i)).append("\n"))
      if unrecoverable.nonEmpty then
        sb.append(
          s"\n#### 3. 无法恢复／需重派（${unrecoverable.size} 项，历史缺失或已取消；重派后可用 AgentControl cancel 或 /api/delegates/abandon 收尾）\n"
        )
        unrecoverable.foreach(i => sb.append(formatItemLine(i)).append("\n"))

    sb.append("\n请向作者简要通报本次重启情况，并按清单恢复或重新安排受影响的工作。")
    sb.toString()

  /**
   * 入口：在 `subagentCrashSweep` 完成后调用。
   * 消费标记/活动戳/后台任务快照并检查中断清单，按 owner 根会话各发最多一条通报。
   */
  def notifyOnStartup(
    dataRoot: os.Path,
    store: SubAgentTaskStore,
    sessionStore: SessionStore,
    defaultRootSessionId: String,
    bootId: String,
    currentStartedAtMs: Long = System.currentTimeMillis(),
    actualNewPid: Long = ProcessHandle.current().pid(),
    hotRestartActive: Boolean = false,
    osBootTimeMsIo: IO[Option[Long]] = RestartNotice.currentOsBootTimeMs,
    registryLookup: String => Option[DelegateRegistry.Record] = id => DelegateRegistry.find(id)
  )(
    notifyRoot: (String, String) => IO[Unit]
  ): IO[NoticeSummary] =
    val recoverableStatuses = Set(SubAgentStartupRecovery.PendingRecoveryStatus, SubAgentStartupRecovery.FrozenStatus)
    for
      prevActivity <- RestartNotice.readPreviousActivity(dataRoot)
      shutdownMarker <- RestartNotice.consumeShutdownMarker(dataRoot, bootId)
      watchdogRecord <- RestartNotice.consumeWatchdogNotice(dataRoot)
      killedBgTasks <- RestartNotice.consumeKilledBgTasks(dataRoot, currentStartedAtMs)
      osBootTimeMs <- osBootTimeMsIo
      allTasks <- store.findAllTasks().handleError(_ => Nil)
      allTasksById = allTasks.map(t => t.taskId -> t).toMap
      pendingTasks = allTasks.filter(t => recoverableStatuses.contains(t.status))
      fallbackLastActiveMs = (
        allTasks.flatMap(t => List(t.activityAt, t.statusAt, Some(t.spawnedAt)).flatten) ++
          shutdownMarker.map(_.at).toList ++
          killedBgTasks.map(_.startedAtMs)
      ).filter(ts => ts > 0L && ts < currentStartedAtMs).maxOption
      prevLastActiveAtMs = prevActivity.map(_.lastActiveAtMs).filter(_ < currentStartedAtMs).orElse(fallbackLastActiveMs)
      cause = RestartNotice.determineCause(
        shutdownMarker = shutdownMarker,
        watchdogRecord = watchdogRecord,
        osBootTimeMs = osBootTimeMs,
        prevLastActiveAtMs = prevLastActiveAtMs,
        actualNewPid = actualNewPid,
        hotRestartActive = hotRestartActive
      )
      items <- pendingTasks.traverse { t =>
        val owner = resolveOwnerRootSessionId(t, allTasksById, defaultRootSessionId, registryLookup)
        val regOpt = registryLookup(t.taskId)
        val rawTitle = regOpt
          .map(SessionResumption.displayTitle)
          .getOrElse(SessionResumption.displayTitle(t.description, t.agentName))
        val taskNo = regOpt.flatMap(_.taskId).map(_.trim).filter(_.nonEmpty)
        classifyTask(t, sessionStore, registryLookup).map { disp =>
          PendingItem(
            task = t,
            ownerRootSessionId = owner,
            displayTitle = truncateTitle(rawTitle),
            ledgerTaskNumber = taskNo,
            disposition = disp
          )
        }
      }
      bgByOwner = killedBgTasks.groupBy { bg =>
        val r = bg.rootSessionId.trim
        if r.nonEmpty then r
        else if bg.sessionId.trim.nonEmpty && !bg.sessionId.startsWith("delegate-") then bg.sessionId.trim
        else defaultRootSessionId
      }
      itemsByOwner = items.groupBy(_.ownerRootSessionId)
      candidateRoots = (
        itemsByOwner.keySet ++
          bgByOwner.keySet ++
          Option(defaultRootSessionId).map(_.trim).filter(_.nonEmpty).toSet
      ).filter(_.nonEmpty)
      notified <- candidateRoots.toList.sorted.traverseFilter { rootSid =>
        for
          rootMsgs <- sessionStore.loadMessagesForSession(rootSid).handleError(_ => Nil)
          rootInterrupt = detectRootInterruption(rootMsgs)
          ownerItems = itemsByOwner.getOrElse(rootSid, Nil)
          ownerBg = bgByOwner.getOrElse(rootSid, Nil)
          inUse = ownerItems.nonEmpty || ownerBg.nonEmpty || rootInterrupt.interrupted
          watchdogFallback = (rootSid == defaultRootSessionId) && watchdogRecord.isDefined
          res <-
            if !(inUse || watchdogFallback) then IO.pure(None)
            else
              val msg = formatNotification(
                cause = cause,
                restartedAtMs = currentStartedAtMs,
                prevLastActiveAtMs = prevLastActiveAtMs,
                rootInterrupt = rootInterrupt,
                items = ownerItems,
                killedBgTasks = ownerBg
              )
              notifyRoot(rootSid, msg)
                .handleErrorWith(e =>
                  logger.warn(s"[restart-notice] failed to notify root $rootSid: ${e.getMessage}")
                )
                .as(Some(rootSid))
        yield res
      }
    yield NoticeSummary(
      cause = cause,
      restartedAtMs = currentStartedAtMs,
      prevLastActiveAtMs = prevLastActiveAtMs,
      notifiedRoots = notified
    )

end RestartRecoveryNotice
