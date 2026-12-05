package nebflow.llm

import io.circe.Json
import io.circe.syntax.*
import nebflow.shared.{
  CandidateDisposition,
  CandidateSkipCause,
  FailoverReason,
  FallbackAttempt,
  FallbackExhaustedError,
  ModelScheduleRestrictedError,
  ProviderFailureDetail,
  StreamInactivityTimeout
}

/**
 * LlmFailureCard —— LLM 失败卡片的**非阻塞**运行时（卡片批 2026-11-21；聚合键改造 2026-11-21 第 3 轮）。
 *
 * 与 [[nebflow.core.model.ModelUnavailableCard]]（阻塞式 raiseAndAwait，等用户答复才
 * 放行）不同：本运行时**发帧即返回**，调用方（引擎重试 / 冻结）不等待用户。
 *
 * 聚合键 = **层级 + 模型**（作者第 3 轮裁定）：失败是模型层 / 层级级事件，不是代理级事件。
 * 同层级、同模型的多个代理失败只出**一张**卡，卡上列出受影响的代理。
 *   - 层级 `layer`：`root`（深度 0 的主代理）/ `team`（团队成员，无 replyTo、由父发消息驱动）/
 *     `subtask`（委派子任务）。
 *   - 模型 `modelRef`：链上首个候选（`providerId/model`）；无链信息时取代理自身的首选模型。
 *   - 失败 ⇒ `llmFailure` 帧（整组快照：层级 / 模型 / 受影响代理列表 / 最新摘要）。
 *   - 恢复：组内某代理下一次成功调用 ⇒ 从组内移除该代理；组仍有成员 ⇒ 再发一帧 `llmFailure`
 *     收窄代理列表；组清空 ⇒ `llmFailureRecovered` 帧收卡。
 *
 * 纯状态 + 帧构造，无 IO：WS 发送点（AgentProcessing）负责把帧送出去。
 */
object LlmFailureCard:

  /** 组内单个失败代理。 */
  final case class Member(
    agent: String,
    summary: String,
    failureClass: String,
    windowDesc: String = "",
    noAttempt: Boolean = false
  )

  private final case class Group(layer: String, modelRef: String, members: Vector[Member])

  private val lock = new Object
  // 键 = (layer, modelRef)
  private var groups: Map[(String, String), Group] = Map.empty

  /** 层级判定（单点）：深度 0 = 根；无 replyTo 且有父 = 团队成员；其余 = 子任务。 */
  def layerOf(depth: Int, teamMember: Boolean): String =
    if depth <= 0 then "root" else if teamMember then "team" else "subtask"

  /**
   * 模型判定（单点）：链穷尽且实际发起过请求时取链上首个候选；全跳过未发起（attempts 为空）
   * 不回退陈旧 preferred，给空串；时段窗受限取受限清单首个；否则取代理首选；都没有给空串。
   */
  def modelRefOf(error: Throwable, preferred: Option[String]): String = error match
    case f: FallbackExhaustedError =>
      f.attempts.headOption.map(a => s"${a.providerId}/${a.model}").getOrElse("")
    // 全灭闸（AllProvidersDownTimeout）= 一个候选都没发起请求的现网形态（interface.scala
    // 只在「全 skip」分支抛它）。带账本时一律按账本裁决：有尝试取首个尝试项，全跳过交空串
    // ——绝不再拿 agent.json 的 preferred 顶替（2026-12-05 08:34 现网实证：20 候选全 skip，
    // 卡头却挂 IricalClaude/claude-haiku-5-5，该模型本次调用一次都没参与）。
    case a: AllProvidersDownTimeout if a.disposition.isDefined =>
      a.disposition.flatMap(_.tried.headOption).getOrElse("")
    case s: ModelScheduleRestrictedError => s.restricted.headOption.getOrElse(preferred.getOrElse(""))
    case _ => preferred.getOrElse("")

  /** 是否属于「未实际发起任何候选请求（attempts 为空）」的链穷尽失败。 */
  def noAttemptOf(error: Throwable): Boolean = error match
    case f: FallbackExhaustedError => f.attempts.isEmpty
    case a: AllProvidersDownTimeout => a.disposition.exists(_.tried.isEmpty)
    case _ => false

  // ── 失败阶段与可证原因投影（作者令 2026-11-29 18:45）──────────────────────
  //
  // 作者报障：LLM 错误卡上错误原因显示不清楚（「我需要具体一点的报错。这个我
  // 分不清是什么原因」）。本段是**纯显示投影**：只改卡片摘要与分类线值，
  // 回退 / 重试 / 收卡语义零变化。归因事实复用既有契约——FallbackAttempt
  // （providerId/model/durationMs/reason/message）、CandidateDisposition
  // （tried/skipped 账本）、ProviderFailureDetail（脱敏单点）；跳过候选只写
  // 「未发起请求」，绝不写成调用失败；未知就照实写未知。

  /**
   * FailoverReason → 卡片失败分类线值（前端 FAILURE_CLASS 同键的类才映射；
   * Format / ModelNotFound / Unknown 无既有键，**原样透传**——诚实优于造词）。
   * 调用方：AgentProcessing 两条 recordFailure 腿
   * `failureClassOf(error, reasonCardClass(errCls.reason))`。
   */
  def reasonCardClass(reason: FailoverReason): String = reason match
    case FailoverReason.Auth => "llm-auth"
    case FailoverReason.RateLimit => "llm-ratelimit"
    case FailoverReason.Overloaded => "llm-overloaded"
    case FailoverReason.Timeout => "llm-timeout"
    case FailoverReason.NetworkUnreachable | FailoverReason.ConnectionReset => "llm-network"
    case FailoverReason.ServerError | FailoverReason.EmptyStream | FailoverReason.ProviderError =>
      "llm-transient"
    case other => other.toString

  /** 单条已尝试候选的一行可证事实：谁、试了多久、什么失败阶段、上游原话（脱敏截断）。 */
  private def attemptLine(a: FallbackAttempt): String =
    val stage = a.reason match
      case Some(FailoverReason.Timeout) => "等待响应超时"
      case Some(FailoverReason.NetworkUnreachable) => "网络不可达（请求未送达上游）"
      case Some(FailoverReason.ConnectionReset) => "连接被重置/中断"
      case Some(FailoverReason.Auth) => "上游拒绝：鉴权失败（401/403）"
      case Some(FailoverReason.RateLimit) => "上游限流或额度（429）"
      case Some(FailoverReason.Overloaded) => "上游过载（429/529）"
      case Some(FailoverReason.ServerError) => "上游服务错误（5xx）"
      case Some(FailoverReason.ModelNotFound) => "模型不存在（404）"
      case Some(FailoverReason.Format) => "请求形状被拒（400）"
      case Some(FailoverReason.EmptyStream) => "空响应（HTTP 200 无内容）"
      case Some(FailoverReason.ProviderError) => "上游错误"
      case Some(FailoverReason.Unknown) | None => "原因未知"
    val secs = math.round(a.durationMs / 100.0) / 10.0
    val tail =
      a.message.filter(_.trim.nonEmpty).map(m => s"：${ProviderFailureDetail.sanitize(m).take(80)}").getOrElse("")
    s"${a.providerId}/${a.model}（${secs}s，$stage$tail）"

  /** 跳过候选的原因短语（跳过 ≠ 调用失败——零请求事实，只能写「未发起请求」）。 */
  private def skipPhrase(c: CandidateSkipCause): String = c match
    case CandidateSkipCause.HealthDown(d) => s"健康面判死：$d"
    case CandidateSkipCause.SoftAvoid(ms, label) => s"软回避窗内（$label，约${math.max(1L, ms / 1000L)}s后回链）"
    case CandidateSkipCause.ProviderFull(inUse, cap) => s"provider并发已满（$inUse/$cap）"
    case CandidateSkipCause.ScheduleWindow(w) => s"时段窗受限（$w）"
    case CandidateSkipCause.NotConfigured(d) => s"未配置：$d"
    case CandidateSkipCause.SilentExclusion => "无原因记录（审计警报）"

  /**
   * 被跳过候选的展示序（作者令 2026-12-05 08:48「不是应该报实际在用然后无法使用的那个
   * 模型吗」）：**真正在役/刚失败的候选排最前**（软回避 = 刚超时掉出链的现役模型、健康面
   * 判死、provider 并发满、时段窗），「未配置」这类从未参与过本次调用的噪声垫底。摘要
   * 上限 300 字，先看到的必须是「实际在用的模型为什么没成」，不是一串 not-configured。
   * 组内保持账本原序（稳定、可复现）。
   */
  private def inPlayFirst(skips: List[(String, CandidateSkipCause)]): List[(String, CandidateSkipCause)] =
    val (noise, inPlay) = skips.partition {
      case (_, CandidateSkipCause.NotConfigured(_) | CandidateSkipCause.SilentExclusion) => true
      case _ => false
    }
    inPlay ++ noise

  /**
   * 链穷尽族摘要（单点投影，≤300 字符，与旧 take(300) 上限一致）：
   *   - 先写「已尝试 N 个候选全部失败」逐条（模型/服务商 + 耗时 + 失败阶段 + 脱敏上游原话）；
   *   - 有跳过候选再写「未发起请求即被跳过（不计入调用失败）」；全跳过（attempts 空）写
   *     「未发起任何请求……不是模型调用失败」，所跳候选按 [[inPlayFirst]] 排序（在役优先）；
   *   - 无账本时逐字回退 `fallbackMessage.take(300)`（老调用点零行为变化）。
   */
  private def exhaustedSummary(
    attempts: List[FallbackAttempt],
    disposition: Option[CandidateDisposition],
    fallbackMessage: Option[String]
  ): String =
    val parts = List.newBuilder[String]
    if attempts.nonEmpty then parts += s"已尝试 ${attempts.size} 个候选全部失败：${attempts.map(attemptLine).mkString("；")}"
    disposition.foreach { d =>
      val skips = inPlayFirst(d.skipped)
      if skips.nonEmpty then
        val head =
          if attempts.isEmpty then "未发起任何请求——候选全部被跳过（不是模型调用失败）"
          else s"另有 ${skips.size} 个候选未发起请求即被跳过（不计入调用失败）"
        parts += s"$head：${skips.map { case (ref, c) => s"$ref（${skipPhrase(c)}）" }.mkString("、")}"
    }
    val built = parts.result().mkString("；")
    val text = if built.isEmpty then fallbackMessage.getOrElse("unknown") else built
    text.replaceAll("\\s+", " ").trim.take(300)

  def summaryOf(error: Throwable): String =
    error match
      case f: FallbackExhaustedError => exhaustedSummary(f.attempts, f.disposition, Option(f.getMessage))
      // 全灭闸：账本在场就按「未发起任何请求 + 在役候选为何没成」写；账本缺省（老调用点）
      // 逐字回退 getMessage.take(300)，零行为变化。
      case a: AllProvidersDownTimeout => exhaustedSummary(Nil, a.disposition, Option(a.getMessage))
      case s: StreamInactivityTimeout =>
        val quoted = ProviderFailureDetail.sanitize(Option(s.message).getOrElse(""))
        s"流中断：上游输出停止（最后分片后 ${s.lastChunkAgeMs}ms 无新输出）：${quoted.take(160)}".take(300)
      case other => Option(other.getMessage).getOrElse("unknown").take(300)

  /** 时段窗受限卡的失败分类线值（前端 FAILURE_CLASS 同键；唯一真源在此）。 */
  val ScheduleWindowClass: String = "llm-schedule-window"

  /**
   * 失败分类线值（单点）：时段窗全受限 ⇒ [[ScheduleWindowClass]]（窗口受限·等待恢复型
   * ——前端据此渲染专用卡态：等窗口、不换模型）；其余 fallback 到调用方传入的分类。
   */
  def failureClassOf(error: Throwable, fallback: String): String = error match
    case _: ModelScheduleRestrictedError => ScheduleWindowClass
    case _ => fallback

  /** 时段窗受限的窗口描述串（帧 `windowDesc` 字段；非时段窗错误 = None）。 */
  def windowDescOf(error: Throwable): Option[String] = error match
    case s: ModelScheduleRestrictedError => Some(s.windowsDesc)
    case _ => None

  private def groupFrame(sessionId: String, g: Group): Json =
    val last = g.members.last
    Json.obj(
      "type" -> "llmFailure".asJson,
      "sessionId" -> sessionId.asJson,
      "layer" -> g.layer.asJson,
      "modelRef" -> g.modelRef.asJson,
      "noAttempt" -> last.noAttempt.asJson,
      "agents" -> g.members.map(_.agent).asJson,
      "summary" -> last.summary.asJson,
      "failureClass" -> last.failureClass.asJson,
      "windowDesc" -> last.windowDesc.asJson,
      "waitable" -> (last.failureClass != ScheduleWindowClass).asJson,
      "switchable" -> (last.failureClass != ScheduleWindowClass).asJson
    )

  /** 单代理视角的失败帧（组快照；便于单测直接断言）。 */
  def failureFrame(
    sessionId: String,
    agentName: String,
    summary: String,
    failureClass: String,
    layer: String = "root",
    modelRef: String = "",
    windowDesc: String = "",
    noAttempt: Boolean = false
  ): Json =
    groupFrame(
      sessionId,
      Group(layer, modelRef, Vector(Member(agentName, summary, failureClass, windowDesc, noAttempt)))
    )

  private def recoveredFrame(sessionId: String, layer: String, modelRef: String, agentName: String): Json =
    Json.obj(
      "type" -> "llmFailureRecovered".asJson,
      "sessionId" -> sessionId.asJson,
      "layer" -> layer.asJson,
      "modelRef" -> modelRef.asJson,
      "agentName" -> agentName.asJson
    )

  /** 登记一次 LLM 类失败并返回应发出的 `llmFailure` 组快照帧。 */
  def recordFailure(
    sessionId: String,
    agentName: String,
    summary: String,
    failureClass: String,
    layer: String = "root",
    modelRef: String = "",
    windowDesc: String = "",
    noAttempt: Boolean = false
  ): Json =
    lock.synchronized {
      val key = (layer, modelRef)
      val existing = groups.get(key).map(_.members.filterNot(_.agent == agentName)).getOrElse(Vector.empty)
      val g = Group(layer, modelRef, existing :+ Member(agentName, summary, failureClass, windowDesc, noAttempt))
      groups = groups.updated(key, g)
      groupFrame(sessionId, g)
    }

  /**
   * 同一代理成功调用后调用：若其在某组内 ⇒ 移出该组；组清空则返回 `llmFailureRecovered`
   * 收卡，组仍有成员则返回收窄后的 `llmFailure` 快照；不在任何组内 ⇒ None（不刷帧）。
   */
  def recordSuccess(sessionId: String, agentName: String): Option[Json] =
    lock.synchronized {
      groups.collectFirst { case (k, g) if g.members.exists(_.agent == agentName) => (k, g) }.map { case (k, g) =>
        val remaining = g.members.filterNot(_.agent == agentName)
        if remaining.isEmpty then
          groups = groups - k
          recoveredFrame(sessionId, g.layer, g.modelRef, agentName)
        else
          val ng = g.copy(members = remaining)
          groups = groups.updated(k, ng)
          groupFrame(sessionId, ng)
      }
    }

  /** 诊断用：当前处于失败态的代理名。 */
  def activeAgents: Set[String] =
    lock.synchronized(groups.values.flatMap(_.members.map(_.agent)).toSet)

end LlmFailureCard
