package nebflow.llm.decision

import cats.effect.IO
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import nebflow.llm.ProviderRegistry
import nebflow.llm.kernel.{KernelCallSites, LlmKernel}
import nebflow.shared.{Defaults, Message, MessageRole, NebflowLogger}

import scala.concurrent.duration.*

/**
 * LoopGuard v2 二期 · 循环裁决腿（作者裁定 2026-12-03：守卫命中后不再直接动
 * 会话——由小模型判断会话是否真的陷入无意义循环）。
 *
 * == 判词三态（作者裁定 ①②）==
 *   - `Pass`        判「不是循环」→ 放行，**零回滚**（可选附一条温和提醒）；
 *   - `RewindInject` 判「真循环」→ 从最后一个无循环的正常边界起清理循环轮次，
 *                    注入一条换策略消息让会话继续任务（边界与副作用安全栏在
 *                    [[LoopJudgeLeg.validateRewind]]，回滚与注入都有审计行）；
 *   - `Escalate`    高风险跨副作用循环 / 拿不准 → 仍走人工冻结（唯一冻结路径）。
 *
 * == 失败语义（作者裁定 ②：超时或不可用 → 放行，不冻结）==
 * 小模型超时（缺省 15s，`supervision.loopJudge.timeoutMs`）、候选链耗尽、回文
 * 不可解析、任何异常 ⇒ `Unavailable`——挂载点放行当前轮次并注入强提醒，
 * **绝不冻结**。429/限流类瞬时错误同属 Unavailable，且不记录任何判词（下一轮
 * 确定性 Warn 阶梯照常推进）。
 *
 * == 接缝 ==
 * 生产 = 统一内核 `LlmKernel.run`（`CandidateSource.SmallLlmModel`，small-llm
 * 虚拟槽——SchemePolicy.smallLlmModel 候选链，平台最便宜档）；spec 注 canned
 * 回文（`kernelCall` 函数字段，LlmAllocator 同款缝）。负控 = 桩钉「恒循环 /
 * 恒放行」，对应用例必须翻红。
 */
final class LoopJudgeLeg private[decision] (
  /** 单次调用缝（生产 = 统一内核；spec 注 canned 回文 / 恒败）。 */
  kernelCall: LlmKernel.KernelCall => IO[Option[LlmKernel.KernelReply]],
  /** 调用预算（缺省 15s；None ⇒ 缺省）。 */
  timeoutMs: Long
):

  import LoopJudgeLeg.*

  private val logger = NebflowLogger.forName("nebflow.llm.loop-judge")

  /** 证据包 → 模型可见 user 正文（紧凑；错误原文截 400 字符）。 */
  private[decision] def evidenceBody(e: Evidence): String =
    val traceLines = e.trace
      .map { r =>
        s"  [${r.idx}] ${r.role}${if r.isError then " (failed)" else ""}: ${r.summary.take(120)}"
      }
      .mkString("\n")
    val sideEffects =
      if e.irreversibleSideEffectsInFocus.isEmpty then "none observed"
      else e.irreversibleSideEffectsInFocus.mkString("; ")
    s"""A session may be stuck in a loop. Decide whether it is truly spinning uselessly.
       |
       |session: ${e.sessionId} (depth=${e.depth})
       |task: ${e.taskSummary.take(300)}
       |messages: ${e.messageCount} total, current turn starts at index ${e.turnStartMessageIdx}
       |
       |recent rounds (index = message position; the loop fingerprint is ${e.focusFp}):
       |$traceLines
       |
       |repeat focus: tool=${e.focusTool.take(60)}
       |last error (repeat focus):
       |${e.focusError.take(400)}
       |
       |irreversible side effects inside the suspected loop range: $sideEffects
       |
       |Rules: a legitimate cross-turn wait on an external condition (offline device, pending
       |background job) is NOT a loop. Repeating an identical failing call with no change of
       |strategy IS a loop. Rewinding may never cross a user message or an irreversible side
       |effect; keep the boundary inside the current turn and within the last 20 messages.
       |
       |Answer with ONLY a JSON object:
       |{"decision":"pass","reason":"..."} or
       |{"decision":"rewind_and_inject","reason":"...","rewindToMessageIdx":<int>,"injectMessage":"..."} or
       |{"decision":"escalate_human","reason":"..."}""".stripMargin

  // ── 回文解析（纯函数——spec 判红锚） ──────────────────────────

  /** 判词解析：裸 JSON / ```json 围栏 / 混排皆容（判定机 extractJsonObject 同族）。 */
  private[decision] def parseVerdict(text: String, evidence: Evidence): LoopVerdict =
    DelegateJudgeMachine
      .extractJsonObject(text)
      .flatMap { j =>
        val decision = j.hcursor.get[String]("decision").toOption.map(_.trim.toLowerCase)
        val reason = j.hcursor.get[String]("reason").toOption.getOrElse("")
        decision.map {
          case "pass" => PassVerdict
          case "rewind_and_inject" =>
            val idxOpt = j.hcursor.get[Int]("rewindToMessageIdx").toOption
            val inject = j.hcursor.get[String]("injectMessage").toOption.getOrElse("")
            idxOpt match
              case None => Unavailable // 形不完整 = 不可用（fail-open 放行，绝不猜）
              case Some(idx) =>
                validateRewind(idx, evidence) match
                  case Right(ok) => ok
                  case Left(_) => PassVerdict // 越界/跨副作用 ⇒ 拒绝回滚，放行（带桩可断言）
          case "escalate_human" => EscalateVerdict(if reason.nonEmpty then reason else "judge: escalate")
          case _ => Unavailable
        }
      }
      .getOrElse(Unavailable)

  /**
   * 回滚安全栏（纯函数；作者裁定 ① 的边界）：
   *   - `idx ≥ turnStartMessageIdx`（不跨当前 turn 的用户消息）；
   *   - `idx ≥ messageCount - MaxRewindMessages`（最多回滚 20 条）；
   *   - `idx ≤ messageCount`；
   *   - 拟清理区间无已成功且不可逆的外部副作用。
   * 任一不满足 ⇒ Left(原因)——挂载点放行（pass 形），绝不静默回滚（验收 4）。
   */
  private[decision] def validateRewind(
    idx: Int,
    evidence: Evidence
  ): Either[String, RewindInjectVerdict] =
    if idx < evidence.turnStartMessageIdx then
      Left(s"boundary $idx crosses the turn start (${evidence.turnStartMessageIdx})")
    else if idx < math.max(0, evidence.messageCount - MaxRewindMessages) then
      Left(s"boundary $idx exceeds the ${MaxRewindMessages}-message rewind budget")
    else if idx > evidence.messageCount then Left(s"boundary $idx beyond the transcript end (${evidence.messageCount})")
    else if evidence.irreversibleSideEffectsInFocus.nonEmpty then
      Left(
        s"irreversible side effects inside the rewind range: ${evidence.irreversibleSideEffectsInFocus.mkString("; ")}"
      )
    else Right(RewindInjectVerdict(idx, InjectPrefix))

  // ── 生产调用（统一内核；超时即 Unavailable） ────────────────────

  /** 裁决入口：证据包 → 判词。任何失败都折叠为 Unavailable（fail-open）。 */
  def judge(evidence: Evidence): IO[LoopVerdict] =
    val call = LlmKernel.KernelCall(
      site = KernelCallSites.LoopJudge,
      systemPrefix = LlmKernel.SystemPrefix.Stable(JudgeSystemTemplate),
      messages = List(Message(MessageRole.User, Left(evidenceBody(evidence)))),
      source = LlmKernel.CandidateSource.SmallLlmModel,
      sessionId = Some(JudgeSessionId),
      agentId = Some(JudgeSessionId),
      maxTokensOverride = Some(Defaults.ProbeMaxTokens),
      retrySameCandidateOnTransportError = false,
      timeout = Some(timeoutMs.millis)
    )
    kernelCall(call)
      .timeoutTo(timeoutMs.millis, IO.pure(None))
      .attempt
      .flatMap {
        case Right(Some(reply)) =>
          parseVerdict(reply.reply, evidence) match
            case Unavailable =>
              val excerpt = reply.reply.trim.take(160).replaceAll("\\s+", " ")
              IO(logger.warnSync(s"loop-judge: verdict unusable (raw head: $excerpt) — fail-open release")) *>
                IO.pure(Unavailable)
            case v =>
              IO(logger.infoSync(s"loop-judge: verdict=${wire(v)} session=${evidence.sessionId}")) *> IO.pure(v)
        case Right(None) =>
          // 429/限流类瞬时错误在链遍历内已表现为候选失败——全链耗尽 = None，
          // 不记录判词（下一轮确定性阶梯照常），fail-open 放行（作者裁定②）。
          IO(
            logger.warnSync(
              "loop-judge: candidate chain exhausted (provider transient?) — fail-open release, no verdict recorded"
            )
          ) *>
            IO.pure(Unavailable)
        case Left(e) =>
          IO(logger.warnSync(s"loop-judge: call failed (${LlmKernel.describe(e)}) — fail-open release")) *>
            IO.pure(Unavailable)
      }

end LoopJudgeLeg

/** 判词 ADT（伴生对象持有——类型单点，class 内不重声明）。 */
sealed trait LoopVerdict extends Product with Serializable

object LoopJudgeLeg:

  // ── 证据包（纯函数拼装；上下文紧凑——小模型一轮内裁决） ──────────

  /** 每轮浓缩轨迹条目（挂载点从消息历史构造）。 */
  final case class RoundTrace(
    idx: Int, // AgentState.messages 下标（回滚边界的取值域）
    role: String,
    summary: String,
    isError: Boolean,
    atMs: Long
  )

  /** 一次 SuspectLoop 的证据包。 */
  final case class Evidence(
    sessionId: String,
    depth: Int,
    taskSummary: String,
    trace: List[RoundTrace],
    focusFp: String,
    focusTool: String,
    focusError: String,
    /** 触发判定的消息历史长度（回滚边界的上限）。 */
    messageCount: Int,
    /** 当前 turn 的起始消息下标（回滚不得越过）。 */
    turnStartMessageIdx: Int,
    /** 拟清理区间内已成功且不可逆的外部副作用标记（SendMessage/Mail 成功等）。 */
    irreversibleSideEffectsInFocus: List[String]
  )

  // ── 判词 ADT ──────────────────────────────────────────────────

  /** 放行：非循环（跨轮等待外部条件等），零回滚。 */
  case object PassVerdict extends LoopVerdict

  /** 真循环：回滚到 boundary（消息下标），注入 continueMessage。 */
  final case class RewindInjectVerdict(boundaryMessageIdx: Int, continueMessage: String) extends LoopVerdict

  /** 转人工：唯一仍冻结的路径。 */
  final case class EscalateVerdict(reason: String) extends LoopVerdict

  /** 小模型不可用（超时 / 链耗尽 / 回文坏 / 异常）→ 放行不冻结（裁定②）。 */
  case object Unavailable extends LoopVerdict

  /** 回滚深度硬限（消息条数）。 */
  val MaxRewindMessages: Int = 20

  /** 注入的继续消息前缀（挂载点原样以 user 消息追加；审计行同文）。 */
  val InjectPrefix: String =
    "<system-reminder>Loop judge: the previous rounds repeated the same failing call. Change strategy or report the blocker — do not repeat it.</system-reminder>"

  /** 判定会话身份戳（计量/日志归因）。 */
  val JudgeSessionId = "loop-judge"

  /** 判令模板（常量段整体入 system；证据包留 user）。 */
  val JudgeSystemTemplate: String =
    """You are a loop judge for an autonomous agent session. The loop detector flagged a
      |suspected useless loop. Decide: is the session genuinely spinning without progress
      |(pass nothing / rewind), or is it legitimately waiting on an external condition (pass)?
      |You may only rewind within the current turn, never across a user message, and never
      |across an irreversible side effect. If the risk is high or you cannot decide, escalate
      |to a human instead of guessing.
      |
      |Answer with ONLY one JSON object as instructed in the user message.""".stripMargin

  /** 判词的日志 wire 形（审计可读）。 */
  def wire(v: LoopVerdict): String = v match
    case PassVerdict => "pass"
    case r: RewindInjectVerdict => s"rewind_and_inject(to=${r.boundaryMessageIdx})"
    case e: EscalateVerdict => s"escalate_human(${e.reason.take(80)})"
    case Unavailable => "unavailable(fail-open release)"

  /** 生产装配（registry null = 降级装配 → 恒 Unavailable）。 */
  def fromRegistry(registry: ProviderRegistry, timeoutMs: Long): Option[LoopJudgeLeg] =
    if registry == null then None
    else Some(new LoopJudgeLeg(call => LlmKernel.run(registry, call), timeoutMs))

  /** 测试用装配：注入自定义 kernelCall 桩（保留真实超时/解析/安全栏链路）。 */
  private[nebflow] def withKernelCall(
    kernelCall: LlmKernel.KernelCall => IO[Option[LlmKernel.KernelReply]],
    timeoutMs: Long
  ): LoopJudgeLeg =
    new LoopJudgeLeg(kernelCall, timeoutMs)
end LoopJudgeLeg
