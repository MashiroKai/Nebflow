package nebflow.core

import cats.effect.IO
import cats.syntax.all.*
import io.circe.*
import io.circe.generic.semiauto.*
import io.circe.parser.*
import io.circe.syntax.*
import nebflow.actor.{ActorRef, AgentCommand, AgentEvent}
import nebflow.shared.{ContentBlock, Message, MessageRole, NebflowLogger, PathUtil}

/**
 * ResumeHandoff —— **中断续跑的唯一交接单点**（无感恢复批 2026-11-07，作者令逐字：
 * 「参考一下我们之前的冻结和重启的恢复逻辑 现在是通过注入消息 之前我们是把那一轮的
 * 工具调用结果发过去 等于llm是无感恢复的」）。
 *
 * == 被替换的形态（缺陷本体）==
 * 改前六条恢复腿各自拼一条**人话提示**注入会话：
 *
 *   `[system] The engine process restarted while your task was in flight. Your work
 *    so far (N transcript messages) is loaded below — continue the task from where
 *    you left off.`（DelegateRevival.reviveImpl）
 *   `[frozen-wake] You were FROZEN at this point …`（DelegateWakeLeg /
 *   `nebflow.core.delegate.DelegateFreeze.wakeBanner`）
 *   `[system] Your previous turn was interrupted by a crash. Please continue …`
 *   （BackoffSupervisor.respawnBody）
 *   `[system] A supplement arrived while no live actor was holding this session …`
 *   （`nebflow.core.delegate.SessionResumption.resumeInPlace`）
 *
 * 后果（不是文案问题，是**协议结构**问题）：中断那一轮的 assistant 消息里带着
 * `tool_use`，而它**永远不会有 result**（进程死在工具批次中途），恢复腿再追加一条
 * 纯文本 user 消息 ⇒ 模型读到的是
 *
 *   `… assistant(tool_use X) → user("[system] the engine restarted …")`
 *
 * 即「我这个工具调用没人回答，然后有人插嘴说了句系统提示」。模型只能自己猜那次
 * 调用发生了什么（SubagentCrashRecovery 的 990bd848 笔记：「模型看不见任何失败
 * 事实，只能盲目重发同一调用（自毒根因）」），并**清楚地知道自己被中断过**。
 *
 * == 本件（无感形态）==
 * 把「那一轮的工具调用结果」按**原始结构**发回去：对断点处未完成的工具调用，生成
 * `user(tool_result …)` 块——
 *   - 已完成的调用：原样留在 transcript 里（本件**不碰**任何已配对的消息）；
 *   - 未完成的调用：补一条 `isError=true` 的结果，正文以机器可查 token
 *     [[InterruptedToken]] 开头，说明「这次调用在 X 时刻断在半路、没有产生结果、
 *     需要就重发一次，不需要就继续」。
 * 于是模型下一轮看到的最后一条消息是**工具边界**（tool_result），而不是一条系统
 * 提示——它可以接着调用链往下走，**察觉不到**中间断过。
 *
 * == 兼容（旧会话必须照读）==
 * 存量会话里已经躺着旧的注入文本（`[system] …` / `[frozen-wake] …`），形态是
 * `assistant(tool_use) → user(旧提示)`——工具调用**已经被一条 user 消息续过去了**。
 * 此时再补 tool_result 会违反「tool_result 必须紧随 tool_use」的协议约束，故
 * [[plan]] 在这种情况下**不动注入载荷、不补块**，逐字回落旧文案注入
 * （[[Plan.atToolBoundary]] = false，[[Plan.fallbackReason]] 记录原因）。
 * 判据是纯函数、无盘面副作用 ⇒ 存量会话读崩率为零。
 *
 * == 单点纪律（本批的核心交付）==
 * 六条腿（冻结唤醒、引擎重启 boot 复活、Mail/面板原位居续、supervisor 进程内
 * respawn、flow 上游失败重启、节点 L3 硬恢复）**一律**只问本件要
 * `(initialMessages, 注入载荷)`，禁止各自拼字符串。新增恢复腿必须复用本件。
 */
object ResumeHandoff:

  private val logger = NebflowLogger.forName("nebflow.agent.resume-handoff")

  /** 未完成工具调用的结果正文 token（机器可查；spec 判红锚）。 */
  val InterruptedToken: String = "[tool-call interrupted]"

  /** 注入源标记（审计/面板来源标签）。 */
  val Source: String = "resume"

  /** 中断原因分类（决定结果正文里「为什么没有结果」一句；词表即状态面）。 */
  enum Cause:
    /** supervisor 进程内 respawn（子会话崩溃 / 空烧）。 */
    case Crash

    /** 引擎进程重启后的 boot 复活。 */
    case EngineRestart

    /** 错误冻结后的唤醒。 */
    case Freeze

    /** 非冻结的续聊（Mail / 面板唤醒一个没有活体的会话）。 */
    case Continuation

    /** flow 节点的上游失败重启。 */
    case UpstreamFailure

    /** 项目节点的 L3 硬恢复（挂死会话断点续跑）。 */
    case NodeRecovery

  end Cause

  /** 原因 → 一句话（进 tool_result 正文；对模型说）。 */
  def causePhrase(c: Cause): String = c match
    case Cause.Crash => "the session crashed in the middle of this call"
    case Cause.EngineRestart =>
      "the engine process restarted in the middle of this call"
    case Cause.Freeze => "the session was frozen in the middle of this call"
    case Cause.Continuation =>
      "no live engine process was holding the session while this call was in flight"
    case Cause.UpstreamFailure =>
      "the upstream step failed and the session restarted in the middle of this call"
    case Cause.NodeRecovery =>
      "the session hung and was recovered from the disk breakpoint in the middle of this call"

  /** 原因 → 线值（审计/日志；短横线小写）。 */
  def causeWire(c: Cause): String = c match
    case Cause.Crash => "crash"
    case Cause.EngineRestart => "engine-restart"
    case Cause.Freeze => "freeze"
    case Cause.Continuation => "continuation"
    case Cause.UpstreamFailure => "upstream-failure"
    case Cause.NodeRecovery => "node-recovery"

  /** 一条未完成的工具调用。 */
  final case class PendingCall(toolName: String, toolUseId: String)

  /**
   * 交接单（[[plan]] 的产出；调用方只读，不自行拼注入文本）。
   *
   * @param transcript         交给 spawn 的 `initialMessages`（恒 = 入参 transcript，或
   *                           中段悬挂的就地修复形态；**已配对的消息一个字节都不改**）
   * @param pending            断点处（transcript 尾部）未完成的工具调用
   * @param injectBlocks       Some = 本次注入走**工具结果**（模型看到 tool_result 边界）；
   *                           None = 走纯文本（无悬挂调用 / 旧格式回落）
   * @param injectText         注入文本（人话；blocks 在场时只用于面板气泡与审计，
   *                           模型侧读的是 blocks）
   * @param atToolBoundary     true = 无感形态（工具边界续跑）
   * @param fallbackReason     回落原因（旧格式 / 无悬挂 —— 审计与 spec 读数）
   * @param repairedMidHistory 中段悬挂的修补条数（transcript 形态异常的旁证）
   */
  final case class Plan(
    transcript: List[Message],
    pending: List[PendingCall],
    injectBlocks: Option[List[ContentBlock]],
    injectText: String,
    atToolBoundary: Boolean,
    fallbackReason: Option[String],
    repairedMidHistory: Int,
    droppedCount: Int = 0,
    rollbackReason: Option[String] = None,
    rollbackSummary: Option[String] = None,
    rollbackResult: Option[RollbackResult] = None
  ):

    /** True when the rolled-back transcript ends at a User/ToolResult boundary and can re-issue the model call directly. */
    def continueFromBoundary: Boolean =
      injectBlocks.isEmpty && transcript.lastOption.exists(_.role == MessageRole.User)

  /** 正常边界回退结果（纯函数产出）。 */
  final case class RollbackResult(
    kept: List[Message],
    dropped: List[Message],
    reason: String,
    summary: String,
    boundaryIndex: Int,
    boundarySignature: String
  )

  /** 旁证记录单条（落盘 JSON）。 */
  final case class RollbackRecord(
    timestampMs: Long,
    cause: String,
    droppedCount: Int,
    reason: String,
    summary: String,
    boundaryIndex: Int,
    boundarySignature: String,
    attempt: Int
  )

  /** 单会话旁证与连续回退计数状态（落盘 JSON）。 */
  final case class RollbackEvidenceFile(
    sessionId: String,
    consecutiveCount: Int,
    lastBoundarySignature: String,
    lastUpdatedMs: Long,
    records: List[RollbackRecord]
  )

  /** 旁证落盘与有界重试判定结果。 */
  final case class RollbackOutcome(
    recorded: Boolean,
    attempt: Int,
    maxAttempts: Int,
    limitExceeded: Boolean,
    evidencePath: Option[os.Path]
  )

  private given Encoder[RollbackRecord] = deriveEncoder
  private given Decoder[RollbackRecord] = deriveDecoder
  private given Encoder[RollbackEvidenceFile] = deriveEncoder
  private given Decoder[RollbackEvidenceFile] = deriveDecoder

  val DefaultMaxConsecutiveRollbacks: Int = 3

  def maxConsecutiveRollbacks: Int =
    sys.props
      .getOrElse("nebflow.recovery.maxConsecutiveRollbacks", DefaultMaxConsecutiveRollbacks.toString)
      .toIntOption
      .filter(_ > 0)
      .getOrElse(DefaultMaxConsecutiveRollbacks)

  private def isTruncatedToolUse(u: ContentBlock.ToolUse): Boolean =
    u.id.trim.isEmpty ||
      u.name.trim.isEmpty ||
      u.input.contains("__truncated") ||
      u.input.contains("__incomplete") ||
      u.input.contains("_truncated") ||
      u.input.contains("parseError")

  private def isTruncatedToolText(raw: String): Boolean =
    val t = raw.trim
    (t.startsWith("{\"type\":\"tool_use\"") || t.startsWith("{\"tool_use\"")) && !t.endsWith("}") ||
    (t.startsWith("<tool_call>") && !t.endsWith("</tool_call>"))

  private def incompleteAssistantReason(msg: Message): Option[String] =
    if msg.role != MessageRole.Assistant then None
    else
      msg.content match
        case Left(text) =>
          if text.trim.isEmpty then Some("incomplete-assistant-message")
          else if isTruncatedToolText(text) then Some("truncated-tool-json")
          else None
        case Right(blocks) =>
          if blocks.isEmpty then Some("incomplete-assistant-message")
          else if blocks.exists {
              case u: ContentBlock.ToolUse => isTruncatedToolUse(u)
              case _ => false
            }
          then Some("truncated-tool-json")
          else if blocks.exists {
              case ContentBlock.Text(t) => isTruncatedToolText(t)
              case _ => false
            }
          then Some("truncated-tool-json")
          else
            val hasToolUse = blocks.exists(_.isInstanceOf[ContentBlock.ToolUse])
            val hasNonEmptyText = blocks.exists {
              case ContentBlock.Text(t) => t.trim.nonEmpty
              case _ => false
            }
            if !hasToolUse && !hasNonEmptyText then Some("incomplete-assistant-message")
            else None

  private def summarizeDropped(dropped: List[Message]): String =
    if dropped.isEmpty then ""
    else
      dropped
        .take(5)
        .map { m =>
          val detail = m.content match
            case Left(t) => s"text(${t.trim.take(30)})"
            case Right(bs) =>
              val parts = bs.map {
                case ContentBlock.ToolUse(id, name, _, _) => s"tool_use($name:$id)"
                case ContentBlock.ToolResult(id, _, err) => s"tool_result($id,err=${err.getOrElse(false)})"
                case ContentBlock.Text(t) => s"text(${t.trim.take(24)})"
                case ContentBlock.Thinking(_, _) => "thinking"
                case ContentBlock.Image(_, _) => "image"
              }
              parts.mkString(",")
          s"${m.role}:$detail"
        }
        .mkString("; ")
        .take(200)

  private def computeBoundarySignature(kept: List[Message]): String =
    val lastHash = kept.lastOption.map(m => s"${m.role}:${m.content.toString.hashCode}").getOrElse("empty")
    s"${kept.size}:$lastHash"

  /**
   * 回退到最近一次正常边界（纯函数）：
   * 正常边界 = 最后一轮其工具调用都已有结果，或一条完整的纯文本助手消息（或其前的 User 消息）。
   * 边界之后的不完整助手消息、截断的工具调用 JSON、悬空工具调用、部分完成的工具批一律去掉。
   */
  def rollbackToNormalBoundary(messages: List[Message]): RollbackResult =
    if messages.isEmpty then RollbackResult(Nil, Nil, "empty", "", -1, "empty:-1")
    else
      val n = messages.size
      var i = 0
      var lastNormalIdx = -1
      var failureReason: Option[String] = None
      var stopped = false

      while i < n && !stopped do
        val msg = messages(i)
        msg.role match
          case MessageRole.User | MessageRole.System =>
            lastNormalIdx = i
            i += 1
          case MessageRole.Assistant =>
            incompleteAssistantReason(msg) match
              case Some(reason) =>
                failureReason = Some(reason)
                stopped = true
              case None =>
                val toolUses = msg.content match
                  case Right(blocks) => blocks.collect { case u: ContentBlock.ToolUse => u }
                  case Left(_) => Nil
                if toolUses.isEmpty then
                  lastNormalIdx = i
                  i += 1
                else
                  val callIds = toolUses.map(_.id).toSet
                  var j = i + 1
                  val answered = scala.collection.mutable.Set.empty[String]
                  while j < n && messages(j).role != MessageRole.Assistant do
                    if messages(j).role == MessageRole.User then
                      messages(j).content match
                        case Right(blocks) =>
                          blocks.foreach {
                            case ContentBlock.ToolResult(id, _, _) if callIds.contains(id) =>
                              answered += id
                            case _ => ()
                          }
                        case Left(_) => ()
                    j += 1
                  if answered.size == callIds.size then
                    lastNormalIdx = j - 1
                    i = j
                  else
                    failureReason = Some(
                      if answered.isEmpty then "dangling-tool-call"
                      else "partial-tool-batch"
                    )
                    stopped = true
      end while

      val keepCount = if lastNormalIdx >= 0 then lastNormalIdx + 1 else 0
      val (kept, dropped) = messages.splitAt(keepCount)
      val reason =
        if dropped.isEmpty then "clean"
        else failureReason.getOrElse("incomplete-tail")
      RollbackResult(
        kept = kept,
        dropped = dropped,
        reason = reason,
        summary = summarizeDropped(dropped),
        boundaryIndex = lastNormalIdx,
        boundarySignature = computeBoundarySignature(kept)
      )
    end if
  end rollbackToNormalBoundary

  private def evidenceFileFor(sessionId: String): os.Path =
    val safe = sessionId.replaceAll("[^a-zA-Z0-9._-]", "_").take(120)
    PathUtil.dataRoot / "recovery-evidence" / s"$safe.rollback.json"

  /** 落旁证文件 + 写审计日志 + 统计同一边界连续回退次数（有界重试上限默认 3）。 */
  def recordRollbackEvidence(
    sessionId: String,
    rollback: RollbackResult,
    cause: Cause
  ): IO[RollbackOutcome] =
    val maxAttempts = maxConsecutiveRollbacks
    val file = evidenceFileFor(sessionId)
    if rollback.dropped.isEmpty then
      IO.blocking {
        if os.exists(file) then
          decode[RollbackEvidenceFile](os.read(file)).toOption.foreach { prev =>
            if prev.consecutiveCount != 0 then
              val reset = prev.copy(consecutiveCount = 0, lastUpdatedMs = System.currentTimeMillis())
              AtomicJson.writeSync(file, reset.asJson.spaces2)
          }
      }.handleErrorWith(_ => IO.unit)
        .as(
          RollbackOutcome(
            recorded = false,
            attempt = 0,
            maxAttempts = maxAttempts,
            limitExceeded = false,
            evidencePath = None
          )
        )
    else
      IO.blocking {
        val dir = file / os.up
        if !os.exists(dir) then os.makeDir.all(dir)
        val now = System.currentTimeMillis()
        val prevOpt =
          if os.exists(file) then decode[RollbackEvidenceFile](os.read(file)).toOption
          else None
        val attempt = prevOpt match
          case Some(prev) if prev.lastBoundarySignature == rollback.boundarySignature =>
            prev.consecutiveCount + 1
          case _ => 1
        val limitExceeded = attempt > maxAttempts
        val rec = RollbackRecord(
          timestampMs = now,
          cause = causeWire(cause),
          droppedCount = rollback.dropped.size,
          reason = rollback.reason,
          summary = rollback.summary,
          boundaryIndex = rollback.boundaryIndex,
          boundarySignature = rollback.boundarySignature,
          attempt = attempt
        )
        val updated = RollbackEvidenceFile(
          sessionId = sessionId,
          consecutiveCount = attempt,
          lastBoundarySignature = rollback.boundarySignature,
          lastUpdatedMs = now,
          records = (prevOpt.map(_.records).getOrElse(Nil) :+ rec).takeRight(20)
        )
        AtomicJson.writeSync(file, updated.asJson.spaces2)
        val msg =
          s"[recovery-rollback] session=$sessionId cause=${causeWire(cause)} " +
            s"dropped=${rollback.dropped.size} reason=${rollback.reason} " +
            s"boundary=${rollback.boundaryIndex} attempt=$attempt/$maxAttempts " +
            s"limitExceeded=$limitExceeded summary=${rollback.summary}"
        if limitExceeded then logger.warnSync(msg) else logger.infoSync(msg)
        RollbackOutcome(
          recorded = true,
          attempt = attempt,
          maxAttempts = maxAttempts,
          limitExceeded = limitExceeded,
          evidencePath = Some(file)
        )
      }
    end if
  end recordRollbackEvidence

  /** 已配对的 tool_use id 集（其后任何 user 消息里的 tool_result 都算配对）。 */
  private def answeredIds(messages: List[Message]): Set[String] =
    messages
      .collect { case Message(MessageRole.User, Right(blocks), _, _, _, _) =>
        blocks.collect { case ContentBlock.ToolResult(id, _, _) => id }
      }
      .flatten
      .toSet

  /** Recovery cannot infer whether an interrupted tool produced external effects. */
  def hasUnresolvedToolCalls(messages: List[Message]): Boolean =
    val answered = answeredIds(messages)
    messages.exists(m => danglingOf(m, answered).nonEmpty)

  private def danglingOf(msg: Message, answered: Set[String]): List[(ContentBlock.ToolUse, String)] =
    msg match
      case Message(MessageRole.Assistant, Right(blocks), _, _, _, _) =>
        blocks.collect { case u @ ContentBlock.ToolUse(id, name, _, _) if !answered.contains(id) => (u, name) }
      case _ => Nil

  /**
   * 未完成工具调用的结果正文。**逐字给定**（spec 判据锚）：token 领头 + 原因句 +
   * 处置指引。读者是模型——不写引擎内部黑话，也不写「system」字样（它不是提示，
   * 它是这次调用的结果）。
   */
  def interruptedResultText(c: Cause, toolName: String, toolUseId: String): String =
    s"$InterruptedToken The '$toolName' call (id $toolUseId) never produced a result: ${causePhrase(c)}. " +
      "Whatever it was doing is done or gone — treat this as the outcome of that call. " +
      "If the step is still needed, issue a fresh call; otherwise continue with the rest of the task."

  /** 中段悬挂的修补正文（transcript 形态异常；与 990bd848 的自毒修复同源）。 */
  def midHistoryRepairText(c: Cause, toolName: String, toolUseId: String): String =
    s"$InterruptedToken The '$toolName' call (id $toolUseId) never produced a result: ${causePhrase(c)}. " +
      "It was repaired while this session's history was restored; re-issue it if the step still matters."

  /**
   * **交接单生成单点**（纯函数；零 IO——transcript 由调用方读盘后传入）。
   *
   * 判定顺序（自上而下）：
   *   ① 无未配对工具调用 ⇒ 文本注入（[[Plan.atToolBoundary]]=false）——普通中断的
   *      既有语义逐字保留；
   *   ② 未配对调用位于 transcript **尾部**（最后一条 assistant 消息）⇒ **无感形态**：
   *      transcript 原样、注入块 = 逐条 tool_result（+ 指令文本块）；
   *   ③ 未配对调用位于**中段**（其后已有 user 消息 = 旧格式会话已被一条文本提示续过）
   *      ⇒ transcript 就地补一条 tool_result 消息（紧随该 assistant 消息；旧文本消息
   *      留原位，由 adapter 的同角色合并收进同一条 user 消息），注入走文本。
   *
   * @param instruction 调用方要给模型的**新指令正文**（Mail 正文 / 唤醒指令）；
   *                    空串 = 纯续跑。带上它时它作为 tool_result 之后的 Text 块
   *                    （工具边界优先，指令随后 —— 协议的块序要求）。
   * @param legacyText  无工具边界时的**回落文案**（各腿原有提示原文；由调用方给，
   *                    保证 ② 不成立时行为逐字不变）。
   */
  def plan(
    transcript: List[Message],
    cause: Cause,
    instruction: String = "",
    legacyText: String = ""
  ): Plan =
    val answered = answeredIds(transcript)
    val lastIdx = transcript.size - 1
    val danglingAll = transcript.zipWithIndex.flatMap { (m, i) => danglingOf(m, answered).map((i, _)) }
    val tailCalls = danglingAll.collect { case (i, (u, n)) if i == lastIdx => (u, n) }
    val midCalls = danglingAll.filter { case (i, _) => i != lastIdx }
    val instr = Option(instruction).getOrElse("").trim

    // 例外：尾部悬空全部是合法 AskHost 调用（批前已落盘、等待 AskHostLedger 人工审批），
    // 保留无感工具边界等待 resolveAskHost 填入审批结果。
    val pureAskHostTail =
      tailCalls.nonEmpty &&
        midCalls.isEmpty &&
        tailCalls.forall { case (u, n) => n == "AskHost" && !isTruncatedToolUse(u) }

    if pureAskHostTail then
      val results = tailCalls.map { case (u, n) =>
        ContentBlock.ToolResult(u.id, interruptedResultText(cause, n, u.id), Some(true))
      }
      val blocks = if instr.isEmpty then results else results :+ ContentBlock.Text(instr)
      Plan(
        transcript = transcript,
        pending = tailCalls.map { case (u, n) => PendingCall(n, u.id) },
        injectBlocks = Some(blocks),
        injectText = if instr.nonEmpty then instr else results.head.content,
        atToolBoundary = true,
        fallbackReason = None,
        repairedMidHistory = 0
      )
    else
      val rb = rollbackToNormalBoundary(transcript)
      if rb.dropped.nonEmpty then
        // 回退到最近一次正常边界：去掉异常尾部，不伪造 [tool-call interrupted] 结果。
        val textToInject =
          if instr.nonEmpty then instr
          else if rb.kept.lastOption.exists(_.role == MessageRole.User) then ""
          else legacyText
        Plan(
          transcript = rb.kept,
          pending = Nil,
          injectBlocks = None,
          injectText = textToInject,
          atToolBoundary = false,
          fallbackReason = Some(s"rolled back ${rb.dropped.size} message(s) to normal boundary (${rb.reason})"),
          repairedMidHistory = 0,
          droppedCount = rb.dropped.size,
          rollbackReason = Some(rb.reason),
          rollbackSummary = Some(rb.summary),
          rollbackResult = Some(rb)
        )
      else
        val textToInject =
          if instr.nonEmpty then instr
          else if rb.kept.lastOption.exists(_.role == MessageRole.User) && legacyText.isEmpty then ""
          else legacyText
        Plan(
          transcript = rb.kept,
          pending = Nil,
          injectBlocks = None,
          injectText = textToInject,
          atToolBoundary = false,
          fallbackReason = Some("no pending tool call — ordinary interruption, textual continuation"),
          repairedMidHistory = 0,
          droppedCount = 0,
          rollbackReason = None,
          rollbackSummary = None,
          rollbackResult = Some(rb)
        )
      end if
    end if
  end plan

  /** 中段悬挂就地修补（紧随该 assistant 消息插一条 tool_result 消息）。 */
  private def repairMidHistory(
    transcript: List[Message],
    midCalls: List[(Int, (ContentBlock.ToolUse, String))],
    cause: Cause
  ): (List[Message], Int) =
    if midCalls.isEmpty then (transcript, 0)
    else
      val byIdx = midCalls.groupBy(_._1).view.mapValues(_.map(_._2)).toMap
      val out = scala.collection.mutable.ListBuffer.empty[Message]
      var repaired = 0
      transcript.zipWithIndex.foreach { (m, i) =>
        out += m
        byIdx.get(i).foreach { calls =>
          repaired += calls.size
          out += Message(
            MessageRole.User,
            Right(calls.map { case (u, n) =>
              ContentBlock.ToolResult(u.id, midHistoryRepairText(cause, n, u.id), Some(true))
            }),
            source = Some(Source)
          )
        }
      }
      (out.toList, repaired)

  /**
   * 交接单 → `AgentCommand.UserInput`（注入载荷单点；各腿不得自行构造）。
   *
   * 无感形态下 `blocks` 在场：模型读到 tool_result（+ 指令文本块），`text` 只喂
   * 面板气泡/审计——**这就是「注入一条消息」被替换掉的地方**：投递路径没变，
   * 但模型读到的东西从「一条提示」变成了「那次调用的结果」。
   */
  /** Resolve persisted AskHost calls without generating a new request. */
  def resolveAskHost(sessionId: String, p: Plan): IO[Plan] =
    nebflow.core.tools.AskHostLedger.recover.flatMap { rows =>
      p.pending
        .filter(_.toolName == "AskHost")
        .traverse { call =>
          rows.filter(r => r.pending.workerSession == sessionId && r.pending.toolCallId == call.toolUseId) match
            case row :: Nil =>
              nebflow.core.tools.AskHostLedger
                .restoreWaiter(row.pending.correlationId)
                .flatMap(_.get)
                .map(call.toolUseId -> _)
            case _ =>
              IO.raiseError(
                new IllegalStateException(s"AskHost recovery requires one durable request for ${call.toolUseId}")
              )
        }
        .map { resolved =>
          val answers = resolved.toMap
          val blocks = p.injectBlocks.map(_.map {
            case r: ContentBlock.ToolResult if answers.contains(r.toolUseId) =>
              ContentBlock.ToolResult(r.toolUseId, answers(r.toolUseId), Some(false))
            case other => other
          })
          p.copy(injectBlocks = blocks)
        }
    }

  /** 检查点回退结果（作者 18:26 裁定：从最近一次已验证一致的位置切入恢复）。 */
  final case class CheckpointRollback(
    verifiedMessages: List[Message],
    droppedCount: Int,
    unresolvedTools: List[(String, String)],
    rolledBack: Boolean
  )

  /**
   * 回退到最近一个已验证一致的检查点（复用 [[rollbackToNormalBoundary]]：
   * 所有已发出 ToolUse 均已有对应 ToolResult 且无截断助手消息的最大前缀）。
   * 若不存在任何未决工具调用/不完整步骤，则原样返回（`rolledBack = false`）。
   */
  def rollbackToCheckpoint(messages: List[Message]): CheckpointRollback =
    val rb = rollbackToNormalBoundary(messages)
    if rb.dropped.isEmpty then
      CheckpointRollback(
        verifiedMessages = messages,
        droppedCount = 0,
        unresolvedTools = Nil,
        rolledBack = false
      )
    else
      val answered = answeredIds(messages)
      val unresolved = rb.dropped.flatMap(m => danglingOf(m, answered).map { case (u, name) => (name, u.id) })
      CheckpointRollback(
        verifiedMessages = rb.kept,
        droppedCount = rb.dropped.size,
        unresolvedTools = unresolved,
        rolledBack = true
      )

  /** 生成注入会话的检查点回退说明，告知未知工具步骤与现场核实要求。 */
  def formatCheckpointRollbackNotice(rollback: CheckpointRollback): String =
    if !rollback.rolledBack then ""
    else
      val toolsStr =
        if rollback.unresolvedTools.isEmpty then "（未知工具调用）"
        else rollback.unresolvedTools.map { case (name, id) => s"$name (id: $id)" }.mkString("、")
      s"""[恢复检查点回退通知]
         |上一次执行在工具调用中途被重启或崩溃中断，以下步骤的结果未知（视为未执行）：$toolsStr。
         |引擎已自动回退到最近一个已验证一致的检查点（保留前 ${rollback.verifiedMessages.size} 条已验证消息，丢弃其后 ${rollback.droppedCount} 条未完成步骤）。
         |请先通过只读检查核实现场状态（相关文件、进程、git 提交或工作区改动），确认上一步是否已产生副作用后再决定继续或重做。""".stripMargin

  def recoverableAskHostOnly(sessionId: String, transcript: List[Message]): IO[Boolean] =
    val p = plan(transcript, Cause.Crash)
    if !hasUnresolvedToolCalls(transcript) then IO.pure(true)
    else if !p.atToolBoundary || p.repairedMidHistory > 0 || p.pending.isEmpty || p.pending.exists(
        _.toolName != "AskHost"
      )
    then IO.pure(false)
    else
      nebflow.core.tools.AskHostLedger.recover.map { rows =>
        p.pending.forall(call =>
          rows.count(r => r.pending.workerSession == sessionId && r.pending.toolCallId == call.toolUseId) == 1
        )
      }

  def userInput(
    p: Plan,
    replyTo: Option[ActorRef[AgentEvent]] = None,
    clientMessageId: Option[String] = None,
    sender: Option[String] = None,
    eventType: Option[String] = None
  ): AgentCommand.UserInput =
    AgentCommand.UserInput(
      text = p.injectText,
      replyTo = replyTo,
      clientMessageId = clientMessageId,
      blocks = p.injectBlocks,
      source = Some(Source),
      sender = sender,
      eventType = eventType,
      fromUser = false
    )

  /**
   * 选择恢复投递命令：
   * 若已回退到 User / ToolResult 正常边界且无额外注入文本，直接发出 [[AgentCommand.ResumeFromBoundary]]，
   * 不追加多余的用户/系统提示；否则走 [[userInput]]。
   */
  def dispatchCommand(
    p: Plan,
    replyTo: Option[ActorRef[AgentEvent]] = None,
    clientMessageId: Option[String] = None,
    sender: Option[String] = None,
    eventType: Option[String] = None
  ): AgentCommand =
    if p.continueFromBoundary && p.injectText.trim.isEmpty then AgentCommand.ResumeFromBoundary(replyTo)
    else userInput(p, replyTo, clientMessageId, sender, eventType)

  /** 交接单的一行审计读数（日志/ChainStore；机械可核）。 */
  def describe(p: Plan, cause: Cause): String =
    val calls = p.pending.map(c => s"(${c.toolName}:${c.toolUseId})").mkString
    s"cause=${causeWire(cause)} atToolBoundary=${p.atToolBoundary} pendingToolCalls=${p.pending.size}" +
      (if calls.nonEmpty then s" $calls" else "") +
      s" repairedMidHistory=${p.repairedMidHistory} fallback=${p.fallbackReason.getOrElse("-")}"

  /** 审计一行（各腿在注入后调用；fail-soft——日志永不影响恢复本体）。 */
  def logPlan(sessionId: String, p: Plan, cause: Cause): Unit =
    logger.info(s"[resume-handoff] $sessionId ${describe(p, cause)}")

end ResumeHandoff
