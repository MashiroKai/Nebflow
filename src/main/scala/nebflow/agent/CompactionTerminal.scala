package nebflow.agent

import io.circe.{JsonObject}
import io.circe.syntax.*
import nebflow.shared.*

/**
 * 压缩失败终局的**单点事实源**（2026-12-12 作者令：压缩失败被误标 completed）。
 *
 * 缺陷画像（`delegate-nebflow-d0383a1d` 实证）：轮内压缩失败后，生产者把失败
 * 文案当作**普通终稿文本**交给 `finishTurn`，监督者按「终稿非空」判为非空终态 ⇒
 * 任务行结算 `completed` + 台账写「结果已回投派发会话」，而 `lastError` 恒空、
 * 台账 state 仍 `open`——终态与事实自相矛盾，监督面无任何失败信号。
 *
 * 本对象是「压缩失败轮」的机器可识别身份，三件事实一处定义、三处消费：
 *   1. [[Marker]] / [[failureText]]：生产者的**失败终稿文本**（本轮终稿的诚实文案
 *      + 可机读锚；与 [[nebflow.shared.Defaults.MaxTokensStubText]] 同族——空烧/
 *      失败类终稿一律由单点常量表达，禁字面量散落）；
 *   2. [[failureReason]]：监督者判据（本轮终稿是不是压缩失败终稿，纯函数）；
 *   3. [[settlementPayload]] / [[failureMetadata]]：失败结算的载荷与元数据
 *      （`lastError` 与终态事件正文必含 [[ReasonCode]]，监督面/stuck 面据此出信号）。
 *
 * 判据只认**本轮终稿**（`turnFinal` 在场）或**载荷尾部**（旧格式债重放）；绝不
 * 向前回扫历史——上一轮的失败文案不得替本轮收据（与
 * [[BackoffSupervisor.isEmptyBurnCompletion]] 同一纪律，#3372）。
 */
object CompactionTerminal:

  /** 原因码：任务行 `lastError` / 终态事件载荷 / 台账注记共用（禁字面量散落）。 */
  val ReasonCode: String = "compact_failed"

  /**
   * 失败终稿的机器可识别锚（行首）。监督者据此把「压缩失败轮」与「真终稿」
   * 分开——不含本锚的任何终稿都按既有完成闸处理（零行为漂移）。
   */
  val Marker: String = "[compact_failed]"

  /** R3：失败终稿文案（生产者单点；replyTo 腿的 finishTurn 文本）。 */
  def failureText(err: String): String =
    val detail = Option(err).map(_.trim).filter(_.nonEmpty).getOrElse("unknown compaction error")
    s"$Marker Context compaction failed: $detail — this turn produced no usable result " +
      s"(reason code: $ReasonCode). The session can be resumed from its checkpoint."

  /** 该文本是不是压缩失败终稿（纯判据，容忍前导空白）。 */
  def isFailureText(text: String): Boolean =
    Option(text).map(_.trim).exists(_.startsWith(Marker))

  /**
   * 本轮终稿里的压缩失败原因（None = 不是压缩失败轮）。
   *
   * 判据来源与 [[BackoffSupervisor.isEmptyBurnCompletion]] 同口径：`turnFinal`
   * 在场即**只看它**（生产者显式携带的本轮终稿，零序列反推）；`None`（旧格式债
   * 重放 / cap 强制终判的 transcript 重载件）⇒ 只有载荷末条是 Assistant 时才认，
   * 且**绝不向前回扫**。
   */
  def failureReason(messages: List[Message], turnFinal: Option[Message]): Option[String] =
    val candidate = turnFinal.orElse(messages.lastOption.filter(_.role == MessageRole.Assistant))
    candidate.map(_.textContent).filter(isFailureText)

  /** R3：失败结算载荷（`lastError` / 终态事件正文——原因码逐字在场）。 */
  def settlementPayload(description: String, reason: String): String =
    val head = Option(reason).map(_.trim).filter(_.nonEmpty).getOrElse(failureText("unknown"))
    val body =
      if isFailureText(head) then head
      else s"$Marker $head"
    if Option(description).exists(_.trim.nonEmpty) then s""""$description": $body""" else body

  /** 失败终态元数据（监督面/面板按 `failureType` 直接出信号，禁字符串反推）。 */
  def failureMetadata: JsonObject =
    JsonObject(
      "failureType" -> ReasonCode.asJson,
      "retryable" -> true.asJson
    )

  // ============================================================
  // P2 · 监督告警模式：『压缩失败却标 completed』
  // ============================================================

  /** 告警模式名（监督面可读标识；同一自相矛盾形态的对外称谓）。 */
  val FalseCompletePattern: String = "compaction-false-complete"

  /**
   * P2 判据（纯函数）：**`completed` 终态与失败证据并存** = 自相矛盾终态。
   *
   * 两个触发面（任一命中即告警，绝不放行成静默成功）：
   *   - 载荷 / 注记正文里写着压缩失败原因码（[[ReasonCode]]）却标 `completed`；
   *   - `completed` 行带非空 `lastError`（`completed` 行的失败面按契约必须为空）。
   *
   * 返回 `Some(告警正文)`；`None` = 一致（零噪声：非 completed 行一律不告警）。
   */
  def falseCompleteAlarm(status: String, payload: String, lastError: Option[String]): Option[String] =
    val st = Option(status).map(_.trim.toLowerCase).getOrElse("")
    if st != "completed" then None
    else
      val claimed = Option(payload).exists(_.contains(ReasonCode))
      val residue = lastError.map(_.trim).exists(_.nonEmpty)
      if !claimed && !residue then None
      else
        val why =
          if claimed && residue then s"payload names '$ReasonCode' AND lastError is non-empty"
          else if claimed then s"payload names '$ReasonCode'"
          else "lastError is non-empty on a completed row"
        Some(
          s"supervision alarm '$FalseCompletePattern': task settled 'completed' while failure evidence is present " +
            s"($why) — a compaction failure must settle as failed with lastError, never as completed"
        )
