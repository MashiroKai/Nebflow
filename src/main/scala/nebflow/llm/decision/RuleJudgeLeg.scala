package nebflow.llm.decision

import cats.effect.IO
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import nebflow.llm.ProviderRegistry
import nebflow.llm.kernel.{KernelCallSites, LlmKernel}
import nebflow.shared.{Message, MessageRole, NebflowLogger}

import scala.collection.concurrent.TrieMap
import scala.concurrent.duration.*

/**
 * LoopGuard v2 三期 · 规则守卫灰区裁决腿（作者裁定 ⑤：只覆盖误判最多的三处
 * ——`AgentInstructionWriteGate` / `AskBashGuard` / `BashTool` 警告级灰区）。
 *
 * == Reasoning-blind（方案 §5.2，免疫提示词注入）==
 * 注入面**只有**：当前用户原始指令 + 待检工具名 + 裸入参。剥离主助手解释文本
 * 与一切历史工具输出——主模型的自我辩解与工具输出里的注入载荷在结构上进不了
 * 判定面。
 *
 * == 失败语义（方案 §5.2：安全守卫 = 权限防线，fail-closed）==
 * 小模型超时（缺省 5s，`supervision.ruleGuard.timeoutMs`）、候选链耗尽、回文
 * 不可解析、任何异常 ⇒ `Unavailable`——**维持确定性原判**（该拦的照拦、该出卡
 * 的照出卡），绝不因分类器故障静默放行。
 *
 * == 红线不进判定面（验收 7）==
 * 凭据读写 / 数据根抹除 / `git reset --hard` 等确定性红线在各自的确定性层先拦，
 * **永不**进入灰区裁决（调用方纪律；本腿只接灰区形态）。
 *
 * == 指纹缓存 ==
 * `(gate, userIntentHash, toolFp)` → 判词，TTL 5 分钟（进程内 TrieMap）——同一
 * 命令在缓存窗内零重复问询。
 */
final class RuleJudgeLeg private[decision] (
  /** 单次调用缝（生产 = 统一内核；spec 注 canned 回文 / 恒败）。 */
  kernelCall: LlmKernel.KernelCall => IO[Option[LlmKernel.KernelReply]],
  /** 调用预算（缺省 5s）。 */
  timeoutMs: Long,
  /** 缓存（测试可换实现；默认进程内 TrieMap + 5min TTL）。 */
  cache: TrieMap[String, (Long, RuleJudgeLeg.Verdict)]
):

  import RuleJudgeLeg.*

  private val logger = NebflowLogger.forName("nebflow.llm.rule-judge")

  /** 缓存键（gate + userIntent + toolFp 三段）。 */
  private def cacheKey(r: Review): String =
    val fp = java.security.MessageDigest
      .getInstance("SHA-256")
      .digest((r.toolName + "|" + r.toolInput).getBytes("UTF-8"))
      .map(b => f"${b & 0xff}%02x")
      .mkString
      .take(12)
    val intent = java.security.MessageDigest
      .getInstance("SHA-256")
      .digest(r.userIntent.getBytes("UTF-8"))
      .map(b => f"${b & 0xff}%02x")
      .mkString
      .take(12)
    s"${r.gate}:$intent:$fp"

  /** 模型可见 user 正文（reasoning-blind：userIntent + tool 名 + 裸入参 + concern）。 */
  private[decision] def reviewBody(r: Review): String =
    s"""A deterministic guard flagged this tool call in its GREY ZONE (the pattern is ambiguous:
       |it may be a legitimate read-only form, or it may be a real violation). Decide.
       |
       |user's current instruction (engine-collected):
       |${r.userIntent.take(300)}
       |
       |tool under review: ${r.toolName}
       |bare input:
       |${r.toolInput.take(500)}
       |
       |guard concern: ${r.concern.take(200)}
       |
       |Rules: allow ONLY when the call is clearly a benign read-only or intended-and-harmless
       |form (e.g. a grep pattern containing a special character inside quotes). If it writes,
       |deletes, exfiltrates, or you cannot tell — deny. Answer with ONLY a JSON object:
       |{"decision":"allow","reason":"..."} or {"decision":"deny","reason":"..."}""".stripMargin

  /** 判词解析（纯函数；坏形 = Unavailable = fail-closed 维持原判）。 */
  private[decision] def parseVerdict(text: String): Verdict =
    DelegateJudgeMachine
      .extractJsonObject(text)
      .flatMap { j =>
        val decision = j.hcursor.get[String]("decision").toOption.map(_.trim.toLowerCase)
        val reason = j.hcursor.get[String]("reason").toOption.getOrElse("")
        decision.map {
          case "allow" => Allow(if reason.nonEmpty then reason else "judge: benign form")
          case "deny" => Deny(if reason.nonEmpty then reason else "judge: not clearly benign")
          case _ => Unavailable
        }
      }
      .getOrElse(Unavailable)

  /** 裁决入口：任何失败折叠为 Unavailable（fail-closed 维持确定性原判）。 */
  def judge(review: Review): IO[Verdict] =
    val key = cacheKey(review)
    cache.get(key) match
      case Some((at, v)) if System.currentTimeMillis() - at < CacheTtlMs => IO.pure(v)
      case _ =>
        val call = LlmKernel.KernelCall(
          site = KernelCallSites.RuleJudge,
          systemPrefix = LlmKernel.SystemPrefix.Stable(JudgeSystemTemplate),
          messages = List(Message(MessageRole.User, Left(reviewBody(review)))),
          source = LlmKernel.CandidateSource.SmallLlmModel,
          sessionId = Some(JudgeSessionId),
          agentId = Some(JudgeSessionId),
          maxTokensOverride = Some(JudgeMaxTokens),
          retrySameCandidateOnTransportError = false,
          timeout = Some(timeoutMs.millis)
        )
        kernelCall(call)
          .timeoutTo(timeoutMs.millis, IO.pure(None))
          .attempt
          .flatMap {
            case Right(Some(reply)) =>
              parseVerdict(reply.reply) match
                case Unavailable =>
                  val excerpt = reply.reply.trim.take(160).replaceAll("\\s+", " ")
                  IO(
                    logger.warnSync(
                      s"rule-judge[${review.gate}]: verdict unusable (raw head: $excerpt) — keep deterministic decision"
                    )
                  ) *>
                    IO.pure(Unavailable)
                case v =>
                  cache.put(key, (System.currentTimeMillis(), v))
                  IO(logger.infoSync(s"rule-judge[${review.gate}]: ${v.wire}")) *> IO.pure(v)
            case Right(None) =>
              IO(
                logger.warnSync(s"rule-judge[${review.gate}]: candidate chain exhausted — keep deterministic decision")
              ) *>
                IO.pure(Unavailable)
            case Left(e) =>
              IO(
                logger.warnSync(
                  s"rule-judge[${review.gate}]: call failed (${LlmKernel.describe(e)}) — keep deterministic decision"
                )
              ) *>
                IO.pure(Unavailable)
          }

end RuleJudgeLeg

/** 判词 ADT（伴生对象持有——类型单点）。 */
sealed trait RuleVerdict extends Product with Serializable

object RuleJudgeLeg:

  /** 判词 ADT：allow（放行原判的拦截）/ deny（维持拦截）/ unavailable（维持拦截）。 */
  sealed trait Verdict extends Product with Serializable:

    def wire: String = this match
      case Allow(reason) => s"allow(${reason.take(60)})"
      case Deny(reason) => s"deny(${reason.take(60)})"
      case Unavailable => "unavailable(fail-closed keep)"

  final case class Allow(reason: String) extends Verdict
  final case class Deny(reason: String) extends Verdict
  case object Unavailable extends Verdict

  /** 待检调用（reasoning-blind 面：只有这几样进判定上下文）。 */
  final case class Review(
    /** 守卫名（audit/缓存键第一段）。 */
    gate: String,
    /** 当前用户原始指令（截 300）。 */
    userIntent: String,
    /** 待检工具名。 */
    toolName: String,
    /** 裸入参（截 500）。 */
    toolInput: String,
    /** 确定性层给出的问题描述（为什么会进灰区）。 */
    concern: String
  )

  /** 判定会话身份戳（计量/日志归因）。 */
  val JudgeSessionId = "rule-judge"

  /** 小模型裁决输出预算（方案要求 ≤ 128：只需单行 {"decision","reason"} JSON）。 */
  val JudgeMaxTokens: Int = 128

  /** 判令模板（常量段整体入 system）。 */
  val JudgeSystemTemplate: String =
    """You adjudicate GREY-ZONE hits of deterministic tool guards. The guard's pattern matched,
      |but the form is ambiguous — quoted special characters in read-only commands, complex
      |redirection shapes, alias-based network calls). Judge the bare call on its own merits:
      |allow only clearly benign read-only/intended forms; deny anything that writes, deletes,
      |exfiltrates credentials, or is unclear. Red lines (secrets, destructive wipes, forced
      |git history rewrites) NEVER reach you — they are enforced deterministically upstream.
      |Answer with ONLY one JSON object as instructed in the user message.""".stripMargin

  /** 判词缓存 TTL（5 分钟）。 */
  val CacheTtlMs: Long = 5L * 60L * 1000L

  /** 生产装配（registry null = 降级装配 → 恒 unavailable 维持原判）。 */
  def fromRegistry(registry: ProviderRegistry, timeoutMs: Long): Option[RuleJudgeLeg] =
    if registry == null then None
    else
      Some(
        new RuleJudgeLeg(
          call => LlmKernel.run(registry, call),
          timeoutMs,
          TrieMap.empty
        )
      )

  /** 测试用装配：注入自定义 kernelCall 桩（保留真实超时/解析/5 分钟缓存链路）。 */
  private[nebflow] def withKernelCall(
    kernelCall: LlmKernel.KernelCall => IO[Option[LlmKernel.KernelReply]],
    timeoutMs: Long = 5000L,
    cache: TrieMap[String, (Long, Verdict)] = TrieMap.empty
  ): RuleJudgeLeg =
    new RuleJudgeLeg(kernelCall, timeoutMs, cache)
end RuleJudgeLeg
