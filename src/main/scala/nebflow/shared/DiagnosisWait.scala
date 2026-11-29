package nebflow.shared

/**
 * DiagnosisWait —— 诊断探针自身等待上限的**唯一拼写与归因单点**（作者令
 * 2026-11-29 18:45：LLM 测试与错误卡上「timeout after 20000ms (bounded
 * diagnosis wait)」读不出原因，「这个我分不清是什么原因」）。
 *
 * 两类探针（[[nebflow.gateway.ProviderModelProbe]] 每模型连接性测试、
 * [[nebflow.llm.imagegen.ImageGenProbe]] 生图探活）都带**有界诊断等待**
 * （20s 档）：等待耗尽只证明「诊断自己等满了上限、期间没有任何响应」，
 * **不构成模型请求超时的证据**——上游可能慢、网络路径可能慢、对端可能不响应，
 * 诊断层无法区分。旧文案把这一形态写成 `timeout after ...ms (bounded diagnosis
 * wait)`（含 "timeout" 关键词），归因面（ModelUnavailableCard.FailureClass）
 * 又按 timeout 关键词把它归成模型请求超时——诊断等待冒充了模型侧超时判定。
 *
 * 修复纪律（零预算/零语义变化）：
 *   - 真实超时预算（探针 20s、调用链 LlmTimeoutMs 等）原值不动；本单点只产出
 *     **显示文案**与**机判令牌**；
 *   - 用户面首句 = 「诊断等待超过N秒，尚未确认模型请求失败原因」（要求句式），
 *     随后写明已证事实（请求已发出、整个等待期间无响应）与下一步；
 *   - [[Marker]] 是稳定 ASCII 令牌，随文案进错误面，供
 *     `ModelUnavailableCard.FailureClass.fromDetail/classify` 机判该形态——
 *     归为 diagnosis-wait-cap，绝不归为 timeout。
 */
object DiagnosisWait:

  /** 稳定机判令牌（ASCII；随文案进错误面，归因面据此识别，不做脆弱关键词匹配）。 */
  val Marker: String = "bounded-diagnosis-wait"

  /**
   * 现网旧文案（99635901a 实测原文片段）——识别面兼容：已出错的存量详情
   * （卡片/日志里已带旧串）同样不得被归因为模型请求超时。新探针文案不再
   * 产出该串（spec 钉死退场）。
   */
  val LegacyMarker: String = "bounded diagnosis wait"

  /** 该错误详情是否为「诊断等待上限」形态（新令牌或现网旧文案）。 */
  def isCapDetail(detail: String): Boolean = {
    val d = Option(detail).getOrElse("")
    d.contains(Marker) || d.contains(LegacyMarker)
  }

  /**
   * 诊断等待耗尽的用户面文案。`waitMs` = 本次诊断的实际等待上限（探针各自的
   * 有界预算原值透传，只做秒数换算显示；生产 20s，测试缝可为短值）。
   */
  def detail(waitMs: Long): String =
    val secs = math.max(1L, waitMs / 1000L)
    s"诊断等待超过${secs}秒，尚未确认模型请求失败原因。[$Marker] " +
      "这是诊断自身的等待上限，不是模型请求超时判定：请求已发出，整个等待期间未收到任何响应" +
      "（上游慢、网络路径慢或对端无响应均有可能）。下一步：稍后重测；若持续，检查该 provider 服务状态或本机网络。"
end DiagnosisWait
