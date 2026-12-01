package nebflow.core.tools

import cats.effect.{IO, Ref}
import cats.syntax.all.*
import io.circe.JsonObject
import io.circe.syntax.*
import nebflow.shared.{ToolCall, ToolExecResult}

import scala.util.matching.Regex

/**
 * bgguard 批（fixbgdup 第 2 阶段 · 裁定 2026-12-01 08:45）护栏 2：
 * **助手文本谎报某后台任务完成、而引擎侧它仍在运行 ⇒ 该会话下一条工具结果开头
 * 追加固定文案纠正（不打断、不拒绝）；同一任务只纠正一次。**
 *
 * 机制依据（fixbgdup 第 1 阶段实证，夹具 `D:/stand-tmp/stand-fixbgdup/fixture-cases.md`）：
 * 模型把 `<system-reminder>…后台任务已完成…</system-reminder>` 写进自己的助手消息
 * （引擎通知格式复刻：`[后台任务已完成] “<description>”` / `[Background task completed]
 * "<description>"`），据此提前发依赖命令，真通知到达后又把同一任务读成「被引擎重复执行」。
 *
 * 匹配口径（定标自夹具：三条原文都不带 jobId，但都逐字引用了运行中任务的 description）：
 *   ① 精确命中：文本含运行中任务的 8 位 jobId；或含 `引擎完成标记 + 该任务 description`
 *      的组合（弯直引号都认——夹具原文用弯引号，引擎真通知用直引号）；
 *   ② 宽口径（保守回退）：文本含引擎完成标记 `[后台任务已完成]` / `[Background task
 *      completed]` 且该会话确有在跑任务 ⇒ 纠正列出所有在跑任务；
 *   ③ 其余一律不纠正：纯前台「完成」表述（无引擎完成标记）、任务已结束（不在运行集）、
 *      无会话上下文。**判定保守，不靠猜语义拦别的工具。**
 *
 * 语义边界：纠正不是拒绝——命中不改 isError、不拦工具调用；前缀只进 LLM 可见面
 * （frontendContent 保原文，与 ToolResultGuard.persistAndReplace 同纪律）；同一任务
 * 一轮会话只纠正一次（corrected 账按 (sessionId, jobId) 记账）；空工具批不消费
 * pending（纠正留给下一条真实工具结果）。
 *
 * 交付面 = [[applyToBatch]]：生产接线在 `AgentSessionExecution.pipeToolExecutions`
 * （guardBatch 之后、transcript 组装之前的单点）；判定核心 = [[assess]]（纯函数，spec 断言锚）。
 */
object BgFabricationGuard:

  final case class RunningTask(jobId: String, description: String, startedAtMs: Long)

  final case class Correction(jobId: String, text: String)

  final case class Verdict(corrections: List[Correction])

  /** 引擎完成通知标记（夹具原文与引擎真通知两族字面量，逐字）。 */
  private val CnMarker = "[后台任务已完成]"
  private val EnMarker = "[Background task completed]"
  private def hasCompletionMarker(text: String): Boolean = text.contains(CnMarker) || text.contains(EnMarker)

  /** 精确命中①-b：`标记 + 引号 + description + 引号` 组合（弯直引号都认）。 */
  def quotesCompletionOf(text: String, description: String): Boolean =
    val desc = description.trim
    if desc.isEmpty || !hasCompletionMarker(text) then false
    else
      List(
        s"$CnMarker “$desc”",
        s"$CnMarker \"$desc\"",
        s"$EnMarker \"$desc\"",
        s"$EnMarker “$desc”"
      ).exists(text.contains)

  /**
   * 判定核心（纯函数）。`alreadyCorrected` = 本会话已纠正过的 jobId 集
   * （once-per-task）；nowMs 供纠正文案里的「已运行时长」。
   */
  def assess(text: String, running: List[RunningTask], alreadyCorrected: Set[String], nowMs: Long): Verdict =
    val candidates = running.filterNot(t => alreadyCorrected.contains(t.jobId))
    val precise = candidates.filter { t =>
      text.contains(t.jobId) || quotesCompletionOf(text, t.description)
    }
    val matched =
      if precise.nonEmpty then precise
      else if hasCompletionMarker(text) && candidates.nonEmpty then candidates // 宽口径②
      else Nil
    Verdict(matched.map(t => Correction(t.jobId, correctionText(t, nowMs))))

  /** 固定纠正文案（单点，spec 断言锚；任务书给定句式逐字保留）。 */
  def correctionText(t: RunningTask, nowMs: Long): String =
    val elapsed = math.max(0L, nowMs - t.startedAtMs)
    s"[BG-STILL-RUNNING] 后台任务 ${t.jobId}（${t.description}）仍在运行（已 ${BgNotifyPayload.formatDuration(elapsed)}）；你上一条消息里的「完成」不是引擎通知，完成只以引擎的后台任务完成通知为准。"

  // ── 会话状态（内存级；进程生命周期 = 会话生命周期，无需持久化）────────

  private val corrected: Ref[IO, Map[String, Set[String]]] = Ref.unsafe(Map.empty)
  private val pending: Ref[IO, Map[String, String]] = Ref.unsafe(Map.empty)

  /** 判定 + 记账（命中即记 corrected 并追加 pending；多命中合并成一条多行文案）。 */
  def assessAndMark(sessionId: String, text: String, running: List[RunningTask]): IO[Unit] =
    if sessionId.trim.isEmpty then IO.unit
    else
      for
        done <- corrected.get.map(_.getOrElse(sessionId, Set.empty))
        verdict = assess(text, running, done, nowMs = System.currentTimeMillis())
        _ <-
          if verdict.corrections.isEmpty then IO.unit
          else
            for
              _ <- corrected.update(m =>
                m.updated(sessionId, m.getOrElse(sessionId, Set.empty) ++ verdict.corrections.map(_.jobId))
              )
              _ <- pending.update(m => m.updated(sessionId, verdict.corrections.map(_.text).mkString("\n")))
            yield ()
      yield ()

  /** 取走本会话的下一条纠正（消费即清；无则 None）。 */
  def takePending(sessionId: String): IO[Option[String]] =
    pending.modify { m =>
      m.get(sessionId) match
        case Some(text) => (m - sessionId, Some(text))
        case None       => (m, None)
    }

  /** spec 清扫面。 */
  def resetForTest(): IO[Unit] = corrected.set(Map.empty) *> pending.set(Map.empty)

  // ── 交付面（生产接线单点）───────────────────────────────────────────

  /**
   * 会话本工具批的谎报纠正：① 以本会话在跑任务（BgTaskRegistry 按 sessionId 取行，
   * 在册即未终态）判本条助手文本；② pending 在场则前缀到**批内第一条**工具结果的
   * LLM 可见内容开头（isError 不变；frontendContent 缺省时保原文——前端零污染）；
   * 空批不消费 pending。会话缺席（None）⇒ 原样透传。
   */
  def applyToBatch(
    sessionIdOpt: Option[String],
    assistantText: String,
    results: List[(ToolCall, ToolExecResult)]
  ): IO[List[(ToolCall, ToolExecResult)]] =
    val sid = sessionIdOpt.map(_.trim).filter(_.nonEmpty)
    sid match
      case None => IO.pure(results)
      case Some(sessionId) =>
        for
          running <- BgTaskRegistry.allActiveTasks.map(
            _.filter(t => t.sessionId == sessionId).map(t => RunningTask(t.jobId, t.description, t.startedAtMs))
          )
          _ <- assessAndMark(sessionId, assistantText, running)
          p <- takePending(sessionId)
          corrected <-
            p match
              case None => IO.pure(results)
              case Some(text) if results.isEmpty =>
                // 空批：没有可附着的工具结果——纠正退回 pending，留给下一条真实结果
                pending.update(m => m.updated(sessionId, text)).as(results)
              case Some(text) =>
                results.zipWithIndex.traverse { case ((call, res), idx) =>
                  if idx == 0 then
                    IO.pure(
                      call -> res.copy(
                        content = text + "\n" + res.content,
                        // 前端零污染：原本无 frontendContent 时把原内容补进去（persistAndReplace 同纪律）
                        frontendContent = res.frontendContent.orElse(Some(res.content))
                      )
                    )
                  else IO.pure(call -> res)
                }
        yield corrected
end BgFabricationGuard
