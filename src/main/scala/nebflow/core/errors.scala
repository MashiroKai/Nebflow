package nebflow.core

import nebflow.shared.{FallbackAttempt, FallbackExhaustedError, ImageCapabilityRejection}

enum NebflowError:
  case ToolFailed(toolName: String, message: String)
  case PathViolation(path: String, reason: String)

  /**
   * LLM 链失败。`imageRejectedModels` = 链上**明确拒绝接收图片**的 `provider/model`
   * 列表（flysin 收口批 2026-11-04）：非空 ⇒ 这是能力不匹配，不是抖动，文案必须
   * 点名模型并给出「换 vision 模型 / 去掉图片」两条动作。
   */
  case LlmFailed(
    summary: String,
    attempts: List[String],
    hadImage: Boolean = false,
    imageRejectedModels: List[String] = Nil
  )
  case AuthFailed(reason: String)
  case RateLimited(source: String)
  case Internal(message: String)

end NebflowError

object NebflowError:

  /**
   * 从链级 attempt 列表算出「拒绝收图的腿」（唯一判据来源 =
   * [[ImageCapabilityRejection]]）。
   */
  def imageRejections(attempts: List[FallbackAttempt]): List[String] =
    ImageCapabilityRejection.rejectingModels(attempts)

  /**
   * **链级失败 → 作者可见错误条目的唯一装配点**（flysin 收口批 2026-11-04）。
   *
   * 动因：`LlmFailed` 的字段组合过去由两条调用点各自拼（`AgentProcessing` 的
   * agent 面、`ChatRoutes` 的 REST/OpenAI 面）。能力不匹配的判据一旦散在调用点，
   * 迟早有一处忘了传 ⇒ 作者在那里重新看到「笼统 provider 失败」——正是本批要
   * 消除的失败面。现在判据与文案都收在这一个函数里，调用点只负责「本回合带没带
   * 图」这一件它们才知道的事。
   *
   * @param e        链穷尽错误（`attempts` 里带着每个候选的上游原话）
   * @param hadImage 本回合的请求是否真带了图（调用点判据 = `FallbackExhaustedError
   *                 .hadImage` 与会话消息 / 请求体任一为真）
   */
  def llmFailure(e: FallbackExhaustedError, hadImage: Boolean): NebflowError.LlmFailed =
    LlmFailed(
      e.getMessage,
      e.attempts.map { a =>
        val reason = a.reason.map(_.toString).getOrElse("unknown")
        val permanence = a.permanence.map(p => s" [$p]").getOrElse("")
        val detail = a.message.filter(_.nonEmpty).map(m => s" — $m").getOrElse("")
        s"${a.providerId}/${a.model}: $reason$permanence$detail"
      },
      hadImage = hadImage,
      imageRejectedModels = imageRejections(e.attempts)
    )

  def toUserMessage(err: NebflowError): String = err match
    case ToolFailed(tool, msg) => s"Tool '$tool' failed: $msg"
    case PathViolation(path, reason) => s"Path access denied ($path): $reason"
    case LlmFailed(summary, attempts, hadImage, imageRejectedModels) =>
      val lower = attempts.mkString(" ").toLowerCase
      val transient = lower.contains("timeout") || lower.contains("rate") ||
        lower.contains("overload") || lower.contains("server") || lower.contains("reset") ||
        lower.contains("transient") || lower.contains("socketexception") ||
        lower.contains("network") || lower.contains("broken pipe") || lower.contains("eof")
      // flysin 收口批（2026-11-04）：**能力不匹配排在 transient 之前**。
      // #3565 修复：只有当上游明确拒绝图片输入（imageRejectedModels 非空）时才给出
      // 拒图提示，绝不凭 `hadImage && !transient` 猜测模型不支持看图；同时保留
      // attempt 的 permanence / message 参与 transient 判定，避免 Connection reset /
      // SocketException 等被压成 Unknown 后误落入非瞬时分支。
      if imageRejectedModels.nonEmpty then ImageCapabilityRejection.userText(imageRejectedModels)
      else if lower.contains("auth") then "LLM 认证或权限失败，请检查凭据和模型权限"
      else if transient then "LLM 服务暂时不可用，请稍后重试"
      else s"AI request failed: $summary"
    case AuthFailed(reason) => s"Authentication failed: $reason"
    case RateLimited(source) => s"Rate limit exceeded ($source). Please wait and try again."
    case Internal(message) => s"Internal error: $message"
end NebflowError
