package nebflow.llm

import cats.effect.{IO, Temporal}
import cats.syntax.all.*
import nebflow.shared.{FallbackExhaustedError, *}

import scala.concurrent.duration.*
import scala.util.Random

/**
 * Raised when the all-Down gate ([[ProviderHealthMonitor.waitForAnyUp]]) timed
 * out waiting for any provider to recover. Deliberately NOT a
 * `java.util.concurrent.TimeoutException`: that type is classified Permanent
 * (stream-first-token timeouts skip retries by design, 0bf832c0), which would
 * kill the agent's llm-fail retry loop exactly when providers are recovering.
 * This error means "waited, none recovered yet" — the canonical transient
 * case, so [[Fallback.classifyError]] maps it to Transient and the 3-attempt
 * llm-fail-retry backstop fires.
 */
class AllProvidersDownTimeout(
  val waitedMs: Long,
  /**
   * 候选处置表（缺陷批 2026-11-05）：全灭等待结束时把「谁被跳了、为什么」一并
   * 带出——否则冻结通知只写「none recovered within 120000ms」，作者看不出链上
   * 到底有谁。缺省 None ⇒ 老文案逐字不变（既有单测零改动）。
   */
  detail: Option[String] = None,
  /**
   * 候选处置账本（作者令 2026-12-05 08:48 逐字「不是应该报实际在用然后无法使用的
   * 那个模型吗」）：本错误是「一个候选都没发起请求」的现网形态，失败卡必须据此
   * 判定 `noAttempt`，绝不能再拿 agent.json 的 `preferred` 顶替（现网实证
   * 2026-12-05 08:34：20 个候选全 skip，卡头却挂 `IricalClaude/claude-haiku-5-5`
   * ——它本次调用一次都没参与）。缺省 None ⇒ 老调用点/老单测行为逐字不变。
   */
  val disposition: Option[CandidateDisposition] = None
) extends RuntimeException(
      s"all providers down: none recovered within ${waitedMs}ms" + detail.map(d => s"\n$d").getOrElse("")
    )

/**
 * Raised when mid-flight stream read drops exhaust all in-place retry attempts
 * (StreamDropRetryMax = 3) at the current LLM boundary. Carries the explicit
 * "重试 3 次仍断流" detail for freeze/error reporting while preserving the
 * underlying cause for FailoverReason.ConnectionReset classification.
 */
class StreamDropExhaustedException(message: String, cause: Throwable) extends RuntimeException(message, cause)

/**
 * Raised when a single turn has already made [[Fallback.MaxTurnLlmCalls]]
 * failed-retry re-dispatches (plan C: normal tool-loop calls do NOT count).
 * Token incident (2026-08-18): retry amplification re-sends the full
 * ~250k-token context on every retry, so an unbounded retry storm can burn
 * hundreds of millions of tokens in minutes. This error is classified
 * Permanent — the agent's llm-fail retry loop must NOT fire again (that would
 * defeat the budget). The turn fails fast with an explicit reason instead of
 * silently looping.
 */
class TurnBudgetExceeded(val turnId: Long, val calls: Int)
    extends RuntimeException(
      s"turn LLM budget exceeded: $calls retry calls in turn $turnId (max ${Fallback.MaxTurnLlmCalls}) — failing fast to stop retry amplification"
    )

case class FallbackResult[T](
  data: T,
  attempts: List[FallbackAttempt],
  usedCandidate: ModelCandidate
)

object Fallback:
  private val JitterMinMs = 1000
  private val JitterMaxMs = 3000
  private val DefaultTimeoutMs = Defaults.LlmTimeoutMs
  val MaxRetries: Int = 1
  val InitialBackoffMs: Long = 1000L
  val MaxBackoffMs: Long = 10000L

  /**
   * 案①（LLM 硬杀波 · `chain-llmstall-fix`，2026-09-21 作者绿灯）——**全链失败轮次上限**：
   * 一次 `sendStream` 内，候选链最多被整体重投这么多轮；轮次耗尽 ⇒
   * `FallbackExhaustedError`（显式终局），不再回到 `attemptWithHealthCheck`。
   *
   * 动因（定谳报告 20260921_182544 §一.4）：全链 400（Format ⇒ `evict = false`，见
   * [[classifyError]]）时无人被 markDown ⇒ health-check 过滤返回**同一全链** ⇒
   * `tryCandidate ⇄ attemptWithHealthCheck` 无计数 / 无退避 / 无终态地闭环：流不产
   * chunk 也不抛错 ⇒ agent 无活动信号 ⇒ 600s 后看门狗硬杀。
   *
   * 取值 2 的依据（**回归共存硬约束**，非任意）：既有 `FormatErrorNoEvictSpec` T1
   * 断言「a/m1 命中恰好 1 次 + b 成功」——轮内语义只在「整链试完」时才推进轮次，
   * 上限 ≥ 2 保证「一次完整候选遍历 + 一次换轮重试」这条既有合法路径零变化。
   * 单测锚点：`AllCandidatesFormatLoopSpec`（全链 400 必须在该上限内终止）。
   */
  val MaxChainRounds: Int = 2

  /**
   * Per-turn LLM RETRY budget (2026-08-18 token incident, plan C): a single
   * turn may make at most this many failed-retry re-dispatches (incremented
   * only in the AgentActor LlmFailed retry branch). Normal tool-loop calls do
   * NOT count — tool-intensive agents (read → edit → compile → ...) are free
   * to call the LLM as often as their loop needs. Exceeding it raises
   * [[TurnBudgetExceeded]] (Permanent → no further retry): same-turn failures
   * still fail fast after ≤4 retry re-dispatches, so retry-amplification
   * protection (full ~250k-context re-sends) is preserved.
   */
  val MaxTurnLlmCalls: Int = 4

  /**
   * Overload-class failures (429 rate-limit / 529 overloaded) need a long
   *  backoff before retry — they mean the provider is saturated, not dead.
   *  gate-wedge 止损 (2026-08-20): raised 5s → 60s to match the standard
   *  rate-limit window (litellm-class resolvers refill per 60s). Retrying at
   *  the window edge just burns another 429 and re-sends the full context.
   */
  val OverloadBackoffMinMs: Long = 60_000L

  /**
   * 配额类上游错误码白名单（现读真源 `~/.nebflow/logs/nebflow.log`，2026-09-21）：
   *
   *   - `"1308"` = zhipu「已达到 5 小时的使用上限」（HTTP 429，17:54:58，当日最后
   *     一条 zhipu 事件；此后无 `recovered (UP)`）——**额度**语义，计划性。
   *   - `"1310"` = zhipu「您已达到每周/每月使用上限，您的限额将在 … 重置」
   *     （HTTP 429，2026-11-05 13:32 实测：`{"error":{"type":"rate_limit_error",
   *     "code":"1310", …}}`）——同属**计划性额度**（重置时刻是未来某日），
   *     60s 退避重试无意义，正确动作 = 立即换链 + 配额软回避窗。
   *
   * 同族码 `1302`（HTTP 429 ×16，16:58–17:54，「您的账户已达到速率限制，请您控制
   * 请求频率」/ `rate_limit_error`）经现读判读为**频率类**（60s 窗口自愈）⇒
   * **不并入**本白名单：频率类的正确动作是退避等待（`OverloadBackoffMinMs`），
   * 不是换链。判据级别 = 只增「确证是额度语义」的码，禁凭形状编造。
   *
   * 403 面只识别已知的显式额度提示，不能将权限拒绝一概视为配额，见 [[isQuotaError]]。
   */
  val QuotaUpstreamCodes: Set[String] = Set("1308", "1310")

  /**
   * 错误体是否携带某上游码：JSON 引号形（`"code":"1308"`）/ 上游 message 前缀形
   * （`[1308]`）。**不认裸数字文本**——request_id 等十六进制串可能偶然含该数字，
   * 裸匹配会凭空制造配额判定。private[llm]：AdaptiveThrottle 的账户级 429 判定
   * 同判据复用（429 反应式并发闸批，2026-10-29）。
   */
  private[llm] def carriesUpstreamCode(body: String, code: String): Boolean =
    body.contains(s""""code":"$code"""") || body.contains(s"[$code]")

  /**
   * 配额类判据（计划性额度耗尽）：
   *   - HTTP **403** 且消息明确包含已知的 `5-hour usage limit` 额度提示；其他 403 是权限错误；
   *   - HTTP **429** 且错误体带 [[QuotaUpstreamCodes]] 的码（zhipu 17:54 code 1308）；
   *   - 字符串路径（无结构化状态码）：只认码，不认裸数字。
   *
   * 判据来源 = 作者令 2026-09-21 19:16 腿 b（「配额类 403 / 429 且上游 code 1308」）
   * + providerwipe-arch 定谳 §2.1 的原始错误体。码集合的边界见 [[QuotaUpstreamCodes]]。
   */
  def isQuotaError(error: Throwable, body: String): Boolean =
    error match
      case e: sttp.client4.HttpError[?] =>
        val c = e.statusCode.code
        // A 403 alone does not prove quota: it may be an invalid credential or
        // missing permission. Recognise only the known explicit quota shape.
        val explicitQuota403 = c == 403 && body.toLowerCase(java.util.Locale.ROOT).contains("5-hour usage limit")
        explicitQuota403 || (c == 429 && QuotaUpstreamCodes.exists(code => carriesUpstreamCode(body, code)))
      case _ => QuotaUpstreamCodes.exists(code => carriesUpstreamCode(body, code))

  /**
   * 案① A4（chain-llmstall-fix）：**Format 类失败的终局语义单点定义**——结构化
   * 400（`HttpError` 分支）与 stringly 400（`invalid request` / `bad request` / `400`
   * 文本分支）共用本工厂。三元组逐字等于两条路径改造前的取值：
   * `reason = Format` / `permanence = Permanent` / `evict = false`（400 = provider 解析并
   * 拒绝了我们的请求 ⇒ 它活着 ⇒ 不驱逐，只跳本次请求）。
   *
   * **与案① A1/A2 的关系**：本工厂只定「分类」，不定「终局」——终局由 stream 层的
   * 轮次上限（`Fallback.MaxChainRounds`）给出（interface.scala `tryCandidate` 的
   * `case Nil` 出口）。两处 Format 路径都走同一个 `ErrorPermanence.Permanent` 分支 ⇒
   * 同受该上限约束，这就是 A4 要求的「两处同受约束」。
   */
  private[llm] def formatClassification(
    statusCode: Option[Int],
    message: Option[String]
  ): ErrorClassification =
    ErrorClassification(FailoverReason.Format, ErrorPermanence.Permanent, statusCode, message, evict = false)

  def classifyError(error: Throwable): ErrorClassification =
    val body = Option(error.getMessage).getOrElse("")
    val classified = classifyBase(error)
    // 配额类分层（令 2026-09-21 19:16 腿 b）：计划性额度耗尽 ⇒ **不可自愈**
    // （Permanent ⇒ 不做同 provider 的退避重试）+ 打配额标志（interface 侧据此走
    // 配额软回避窗，而非 markDown / 阻塞等待）。Fatal（上下文溢出 / StuckAbort /
    // RecoverableAbort / turn 预算）永不被改写——那些是多 provider 共性或有意中止。
    if classified.permanence != ErrorPermanence.Fatal && isQuotaError(error, body) then
      classified.copy(permanence = ErrorPermanence.Permanent, quota = true)
    else classified

  /**
   * #692（网络不可达退避等待修批，2026-10-21 作者令）：异常链上任一环是否为
   * **网络级不可达**——连接被拒 / DNS 解析失败 / 无路由 / 端口不可达 / 本机
   * "Network is unreachable" socket 错误 / 连接超时（SocketTimeoutException，
   * sttp 建连段的超时形态）。判据 = 类型化 JDK 异常沿 cause 链下钻（sttp 的
   * `SttpClientException.ConnectException` 等包装层如实携带 JDK 根因），**不是**
   * message 关键词——「等得来」的判定不允许凭文本形状编造。唯一例外 = 裸
   * SocketException 的 message 分流（"Connection reset" 是流中断 flap，不属
   * 不可达——见 [[socketUnreachableByMessage]] 分流注释）。
   *
   * 刻意**不含** `java.util.concurrent.TimeoutException`（cats-effect 请求级
   * 超时，保持既有 Permanent fail-fast 语义 0bf832c0）——它无法区分「网络断了」
   * 与「provider 挂了」；网络断的可等待性由 exhaustion 级判据
   * （[[isNetworkUnreachableExhaustion]]，看全链 attempt 形状）裁决，单 provider
   * 超时不在这里等待。
   */
  def isNetworkUnreachableThrowable(error: Throwable): Boolean =
    val sttpConnect = "sttp.client4.SttpClientException$ConnectException"
    // SocketException 双面性分流：message 带**不可达措辞**（"Network is
    // unreachable" / "Network is down" / "No route to host"）= 本机出网断（等待）；
    // 裸 "Connection reset" = 已建连接的流中断 flap（既有 10-30s 短冻结语义不变，
    // #692 不收编）。
    def socketUnreachableByMessage(t: Throwable): Boolean =
      val m = Option(t.getMessage).map(_.toLowerCase).getOrElse("")
      m.contains("network is unreachable") || m.contains("network is down") || m.contains("no route to host")
    def loop(t: Throwable, depth: Int): Boolean =
      if depth <= 0 then false
      else
        t match
          case _: java.net.ConnectException | _: java.net.UnknownHostException | _: java.net.NoRouteToHostException |
              _: java.net.PortUnreachableException | _: java.net.SocketTimeoutException =>
            true
          case e: java.net.SocketException => socketUnreachableByMessage(e)
          case _ =>
            t.getClass.getName == sttpConnect || {
              val cause = t.getCause
              cause != null && !((cause eq t)) && loop(cause, depth - 1)
            }
    loop(error, 6)

  end isNetworkUnreachableThrowable

  /**
   * #692 单 attempt 面：该次失败是否为「网络/链路类」——等一等可能自己好的形状。
   * 含：类型化网络不可达（[[isNetworkUnreachableThrowable]] 的分类产物）、连接
   * 被重置、请求级超时。未知瞬态不证明是网络错误，不能据此断言可等待。
   */
  private[llm] def isNetworkClassAttempt(a: FallbackAttempt): Boolean =
    a.reason.exists(r =>
      r == FailoverReason.NetworkUnreachable || r == FailoverReason.ConnectionReset || r == FailoverReason.Timeout
    )

  /**
   * #692 单 attempt 面：该次失败是否为**供应商明确拒绝**——等不来的形状（作者令：
   * 「401/403 配置错 = 真失败进 failed，这类等不来」）。含认证错误（401/403 含
   * 配额闸）、请求格式错误（400，provider 契约拒绝）、模型不存在（404）。混合链
   * 中任一 attempt 命中 ⇒ 整链不等（等不来的是配置，不是网络）。
   */
  private[llm] def isExplicitRejectionAttempt(a: FallbackAttempt): Boolean =
    a.reason.exists(r => r == FailoverReason.Auth || r == FailoverReason.Format || r == FailoverReason.ModelNotFound)

  /**
   * #692 核心判据（agent 层等待语义的单点来源）：本次 LLM 失败是否为**网络不可达
   * 型可等待失败**。判据（按序）：
   *   1. 类型化网络异常直抛（未进链穷尽包装的残余路径）⇒ 可等待；
   *   2. 链穷尽（FallbackExhaustedError）：所有 attempt 均有明确网络类证据；
   *      只要存在未知或明确拒绝，就不能将整链归为网络故障。
   *
   * 混合链 [Timeout, Auth] ⇒ **不可**等待（401 等不来）；全 overload 链 ⇒ 不可等待
   * （走既有 LlmTransient 冻结恢复，语义不变）；AllProvidersDownTimeout ⇒ 不经此
   * 判据（既有 ProviderDown 冻结恢复已覆盖全灭等待）。
   */
  def isNetworkUnreachableExhaustion(error: Throwable): Boolean =
    error match
      case e: FallbackExhaustedError =>
        e.attempts.nonEmpty && e.attempts.forall(isNetworkClassAttempt)
      case e => isNetworkUnreachableThrowable(e)

  /**
   * 5xx 归批单 attempt 面（2026-11-05）：该次失败是否为「上游暂时不可用」
   * （500/502/503/504/550，见 [[UpstreamUnavailable]]）。判据 = 分类产物
   * （reason=ServerError）且 Transient——不看状态码字面，保证 stringly 路径
   * （无结构化 HttpError）同样命中。
   */
  private[llm] def isUpstreamUnavailableAttempt(a: FallbackAttempt): Boolean =
    a.reason.contains(FailoverReason.ServerError) && a.permanence.contains(ErrorPermanence.Transient)

  /**
   * 5xx 归批（2026-11-05）的链穷尽判据：**全部** attempt 都是上游暂时不可用
   * ⇒ 这是「供应商此刻供不出服务」，按退避等待处置（等同 #692 网络不可达等待）：
   * 不进终态、不烧重试预算、不判失败。与 [[isNetworkUnreachableExhaustion]] 的
   * 分界：判据全在 5xx 面，且**不要求**排他（混合链 [5xx, 网络] 同样可等待——
   * 两者都是「等得来」）；但只要有一条**明确拒绝**（auth/format/model）就不等待
   * ——拒绝等不来，重投只会再被拒（沿用 #692 的作者令判词）。
   *
   * 对应作者令（2026-11-05 13:31）：「5xx 不升级为冻结理由」——全链 5xx ⇒ 面板标
   * 不可用 + 退避等待，不是失败判词。
   */
  def isUpstreamUnavailableExhaustion(error: Throwable): Boolean =
    error match
      case e: FallbackExhaustedError =>
        e.attempts.nonEmpty && e.attempts.exists(isUpstreamUnavailableAttempt) &&
        !e.attempts.exists(isExplicitRejectionAttempt) &&
        e.attempts.forall(a => isUpstreamUnavailableAttempt(a) || isNetworkClassAttempt(a))
      case _ => false

  /**
   * 网络不可达 + 上游不可用（5xx）的统一「可等待」判据——agent 层单一入口
   * （`AgentProcessing` 的 waiting-network 分支），两个面走同一套退避等待与同一
   * 个面板状态，避免「5xx 走冻结判死、网络走等待」这种按异常类型分裂的处置。
   */
  def isWaitingRetryableExhaustion(error: Throwable): Boolean =
    isNetworkUnreachableExhaustion(error) || isUpstreamUnavailableExhaustion(error)

  private val StreamReadDropMarkers: List[String] = List(
    "reading_length",
    "transfer encoding",
    "chunked",
    "invalid chunk",
    "unexpected eof",
    "premature eof",
    "connection reset",
    "econnreset",
    "broken pipe",
    "epipe",
    "socket hang up",
    "forcibly closed",
    "stream closed"
  )

  private def hasCause[T <: Throwable](error: Throwable)(using ct: scala.reflect.ClassTag[T]): Boolean =
    var cur: Throwable = error
    var depth = 0
    var found = false
    while cur != null && depth < 8 && !found do
      if ct.runtimeClass.isInstance(cur) then found = true
      else
        val next = cur.getCause
        cur = if next eq cur then null else next
        depth += 1
    found

  /**
   * 读流被掐断（mid-flight stream read drop，如 chunked READING_LENGTH / ReadException /
   * EOFException）单点判据：与 429 限流、529 过载、5xx、网络不可达（ConnectException 等）、
   * StreamInactivityTimeout、RecoverableAbort 明确隔离，仅命中读流中断一类。
   */
  def isStreamReadDrop(error: Throwable): Boolean =
    if error == null then false
    else
      error match
        case _: sttp.client4.HttpError[?] | _: StreamInactivityTimeout | _: RecoverableAbort | _: StuckAbort |
            _: TurnBudgetExceeded | _: AllProvidersDownTimeout | _: StreamDropExhaustedException =>
          false
        case e: FallbackExhaustedError =>
          e.attempts.nonEmpty &&
          e.attempts.forall(_.reason.contains(FailoverReason.ConnectionReset)) &&
          e.attempts.exists { a =>
            val m = a.message.map(_.toLowerCase(java.util.Locale.ROOT)).getOrElse("")
            StreamReadDropMarkers.exists(m.contains) || m.contains("readexception")
          }
        case _ =>
          if hasCause[sttp.client4.HttpError[?]](error) || hasCause[StreamInactivityTimeout](error) ||
            hasCause[RecoverableAbort](error) || isNetworkUnreachableThrowable(error)
          then false
          else
            val cls = classifyError(error)
            if cls.reason != FailoverReason.ConnectionReset || cls.permanence != ErrorPermanence.Transient then false
            else
              val msg = causeChainMessages(error)
              hasCause[sttp.client4.SttpClientException.ReadException](error) ||
              hasCause[java.io.EOFException](error) ||
              StreamReadDropMarkers.exists(msg.contains)

  /**
   * **驱逐判据单点**（「这次失败要不要把该 provider/model 记进健康 Down」）：回答
   * 「provider 本身是不是坏了」。
   *
   * | 形状 | evict | 理由 |
   * |---|---|---|
   * | 400 非 context-overflow | false | provider 秒回 400 恰证明它活着（请求形状问题）|
   * | 5xx（500/502/503/504/550）| false | 当下供不出服务，但下一发可能就好——走冷却窗，不走死亡判定 |
   * | **404 model_not_found** | **false** | provider 活着，**我们指的模型不存在/不属于该分组**（配置失效）|
   * | 其余（401/403/429/超时/连接）| true | 确证死亡 / 需要退避或换链 |
   *
   * 404 一格是 model-404-freeze 批（2026-11-07）新增：旧表单把 404 当「确证死亡」
   * ⇒ markDown ⇒ 下一次请求落进 120s 全灭闸 ⇒ `AllProvidersDownTimeout` ⇒ 冻结
   * `reason=provider-down`（可自动恢复）⇒ 无限重试同一个不存在的模型。
   * 纯函数、无 IO，判据可单测。
   */
  private[llm] def evictOnStatus(code: Int, reason: FailoverReason, isContextOverflow: Boolean): Boolean =
    if code == 400 && !isContextOverflow then false
    else if UpstreamUnavailable.isStatus(code) then false
    else if code == 404 || reason == FailoverReason.ModelNotFound then false
    else true

  private def classifyBase(error: Throwable): ErrorClassification =
    // Check for structured sttp4 HttpError first
    error match
      case e: sttp.client4.HttpError[?] =>
        val c = e.statusCode.code
        val reason = c match
          case 401 | 403 => FailoverReason.Auth
          case 404 => FailoverReason.ModelNotFound
          case 429 => FailoverReason.RateLimit
          case n if UpstreamUnavailable.isStatus(n) => FailoverReason.ServerError
          case 529 => FailoverReason.Overloaded
          case 400 => FailoverReason.Format
          case _ => FailoverReason.ProviderError
        // Context overflow affects all providers — abort immediately.
        // Other 400 errors are permanent for this provider but may not affect others.
        // 审计 20260903 子项②：400 Format 类 = 请求形状 vs 契约问题，provider
        // 本身健康（秒回 400 = 活着）——不参与驱逐（evict=false），只跳本次请求。
        // 上下文溢出仍 Fatal（影响所有 provider，保持现行为）。
        val msgLower = Option(e.getMessage).map(_.toLowerCase).getOrElse("")
        val isContextOverflow = msgLower.contains("context_length_exceeded")
          || msgLower.contains("maximum context length")
          || msgLower.contains("reduce the length of the messages")
        val permanence = c match
          case 400 if isContextOverflow => ErrorPermanence.Fatal
          case 401 | 403 | 404 | 400 => ErrorPermanence.Permanent
          case _ => ErrorPermanence.Transient
        // 5xx 归批（2026-11-05）：上游暂时可用性失败 ⇒ **不参与驱逐**（evict=false）。
        // 动因同 400（审计 20260903 子项②），但机理相反：5xx 的 provider 确实此刻
        // 供不出服务，可它**马上就要么好、要么继续坏**——markDown 进探测集后探测
        // 空历史「hi」秒成功 ⇒ 秒回 UP ⇒ 下一发再 5xx，DOWN/UP flap 风暴。正确动作
        // = provider 级**冷却窗 + 指数退避**（[[ProviderHealthMonitor.coolDown]]，
        // 窗到期自动半开试探），不进健康 Down 状态、不进探测集。归类表见
        // [[UpstreamUnavailable]]。
        //
        // 404 模型不存在（model-404-freeze 批 2026-11-07）⇒ 同样**不参与驱逐**：
        // 现场（`delegate-nebflow-5c905a1d` 12:38:51）`Irical/gpt-6.1-terra` 回
        // `404 model_not_found`，旧判据 evict=true ⇒ 该 (provider, model) 被
        // markDown ⇒ 下个请求走全灭闸等 120s ⇒ `AllProvidersDownTimeout` ⇒
        // `FreezeReason.ProviderDown`（面板「自动重试中（供应商不可用）」+ 无限
        // 自动重试）。真相是**我们指错了模型名**，provider 一直活着。
        // 判据统一收敛到 [[evictOnStatus]]（单点、可测）。
        val evict = evictOnStatus(c, reason, isContextOverflow)
        if c == 400 && !isContextOverflow then
          // 案① A4（chain-llmstall-fix）：结构化 400-Format 与下方 stringly 残余路径
          // **同源收口**——两者都经 [[formatClassification]]，终局语义（Format /
          // Permanent / evict=false）在树内只有一份定义，不会各自漂移。
          // 两处同受 stream 层案① A1/A2 的轮次上限约束：无论哪条路径产生 Permanent，
          // 都被 interface.scala `tryCandidate` 的同一 `round` 递归管辖（`case Nil`
          // 出口 = 唯一终局点），不再存在「跳完无人约束」的闭环。
          formatClassification(Some(c), Some(error.getMessage))
        else ErrorClassification(reason, permanence, Some(c), Some(error.getMessage), evict)
      case e: AllProvidersDownTimeout =>
        ErrorClassification(FailoverReason.Timeout, ErrorPermanence.Transient, message = Some(e.getMessage))
      case e if isNetworkUnreachableThrowable(e) =>
        // #692（网络不可达退避等待修批）：连接被拒 / DNS / 无路由等**本机出网失败**
        // ——类型化判定（非关键词）。Transient + evict=true（下游探测在恢复后自然
        // markUp）；agent 层据 [[isNetworkUnreachableExhaustion]] 据此进退避等待，
        // 不再终态判死。注意顺序：必须在关键词匹配器**之前**（"Network is
        // unreachable" 文本会落进 Unknown 兜底桶，丢掉可等待信号）。
        ErrorClassification(
          FailoverReason.NetworkUnreachable,
          ErrorPermanence.Transient,
          message = Option(e.getMessage).orElse(Some(e.toString))
        )
      case e: TurnBudgetExceeded =>
        // Turn LLM budget exhausted — the llm-fail retry loop must NOT fire
        // again (it would re-send the same full context and defeat the budget).
        ErrorClassification(FailoverReason.Unknown, ErrorPermanence.Permanent, message = Some(e.getMessage))
      case e: StuckAbort =>
        // gate-wedge P1-1: the WATCHER killed this request on purpose (agent
        // unresponsive to Stop). The provider is innocent — no markDown, no
        // same-provider retry, no next-provider fallback (that would re-send
        // the full context the watcher just tried to stop burning). Abort the
        // whole stream; the agent's bounded turn-retry loop takes over.
        ErrorClassification(FailoverReason.Unknown, ErrorPermanence.Fatal, message = Some(e.getMessage))
      case e: RecoverableAbort =>
        // Hard-recovery P6 (2026-09-07): the TRANSPORT of this request was
        // force-aborted (SessionKick / watcher L2) to unwedge a parked body
        // read. Stream-level semantics identical to StuckAbort — Fatal, no
        // provider fallback (partial content must never be stitched across
        // providers; the provider is innocent, no markDown/evict). The
        // DIFFERENCE lives at the agent layer: AgentActor.llmFailureRetryable
        // treats RecoverableAbort as retryable (re-send the whole turn within
        // the existing OverloadRetryMax/MaxTurnLlmCalls budget) or yields to
        // queued user input at the turn boundary — see 设计 §9 细化 1.
        ErrorClassification(
          FailoverReason.Unknown,
          ErrorPermanence.Fatal,
          message = Some(e.getMessage),
          evict = false
        )
      case e: StreamInactivityTimeout =>
        // Flow-node supervision P1 (2026-08-26): a phase-2 mid-stream stall is
        // upstream jitter, not a dead provider — Transient so the agent layer
        // can retry the turn from a clean checkpoint (within MaxTurnLlmCalls).
        // firstToken timeouts and the 600s whole-stream no-progress guard stay
        // Permanent (typed TimeoutException below) — those mean dead provider /
        // system-level hang, the strict fail-fast path is correct for them.
        ErrorClassification(FailoverReason.Timeout, ErrorPermanence.Transient, message = Some(e.getMessage))
      case _: java.util.concurrent.TimeoutException =>
        ErrorClassification(FailoverReason.Timeout, ErrorPermanence.Permanent, message = Some("timeout"))
      case _ =>
        val msg = causeChainMessages(error)
        if msg.contains("connection reset") || msg.contains("econnreset") || msg.contains("econnrefused") || msg
            .contains(
              "epipe"
            ) || msg.contains("broken pipe") || msg.contains("chunked") || msg.contains("invalid chunk") || msg
            .contains("transfer encoding") || msg.contains("reading_length") || msg.contains("unexpected eof")
        then
          ErrorClassification(
            FailoverReason.ConnectionReset,
            ErrorPermanence.Transient,
            message = Some(fullErrorSummary(error))
          )
        else if error
            .isInstanceOf[sttp.client4.SttpClientException.ReadException] || hasCause[java.io.EOFException](error)
        then
          ErrorClassification(
            FailoverReason.ConnectionReset,
            ErrorPermanence.Transient,
            message = Some(fullErrorSummary(error))
          )
        else if msg.contains("timeout") || msg.contains("timed out") then
          ErrorClassification(FailoverReason.Timeout, ErrorPermanence.Permanent, message = Some(error.getMessage))
        else if UpstreamUnavailable.isUpstreamUnavailableMessage(msg) then
          // 5xx 归批（2026-11-05）：无结构化状态码的残余路径（文本里带
          // `statusCode: 550` / `HTTP 550` 等）同样归「上游暂时不可用」——
          // 同族、同处置（可重试、换 provider、不驱逐、不冻结）。判据在
          // [[UpstreamUnavailable.isUpstreamUnavailableMessage]]，不认裸数字。
          ErrorClassification(
            FailoverReason.ServerError,
            ErrorPermanence.Transient,
            message = Some(error.getMessage),
            evict = false
          )
        else if msg.contains("auth") || msg.contains("unauthorized") || msg.contains("403") || msg.contains("401") then
          ErrorClassification(FailoverReason.Auth, ErrorPermanence.Permanent, message = Some(error.getMessage))
        else if msg.contains("rate limit") || msg.contains("429") then
          ErrorClassification(FailoverReason.RateLimit, ErrorPermanence.Transient, message = Some(error.getMessage))
        else if msg.contains("overloaded") || msg.contains("529") then
          ErrorClassification(FailoverReason.Overloaded, ErrorPermanence.Transient, message = Some(error.getMessage))
        else if msg.contains("server error") || msg.contains("500") || msg.contains("502") || msg.contains("503") then
          ErrorClassification(FailoverReason.ServerError, ErrorPermanence.Transient, message = Some(error.getMessage))
        else if msg.contains("model not found") || msg.contains("404") then
          ErrorClassification(FailoverReason.ModelNotFound, ErrorPermanence.Permanent, message = Some(error.getMessage))
        else if msg.contains("invalid request") || msg.contains("bad request") || msg.contains("400") then
          // 同上（子项②）：stringly 400 形状同样不驱逐（与非流式 adapter 结构化
          // HttpError 之外的残余路径保持一致语义）。案① A4：与结构化路径共用
          // [[formatClassification]] ⇒ 终局语义单点定义（先前是两份字面副本）。
          formatClassification(None, Some(error.getMessage))
        else if msg.contains("empty response") || msg.contains("no content") then
          ErrorClassification(
            FailoverReason.EmptyStream,
            if Defaults.LlmEmptyStreamRetries > 0 then ErrorPermanence.Transient else ErrorPermanence.Permanent,
            message = Some(error.getMessage)
          )
        else
          ErrorClassification(
            FailoverReason.Unknown,
            ErrorPermanence.Transient,
            message = Some(fullErrorSummary(error))
          )
        end if

  end classifyBase

  private def causeChainMessages(error: Throwable): String =
    val sb = new StringBuilder
    var cur: Throwable = error
    var depth = 0
    while cur != null && depth < 8 do
      Option(cur.getMessage).foreach { m =>
        if sb.nonEmpty then sb.append(" | ")
        sb.append(m.toLowerCase(java.util.Locale.ROOT))
      }
      val next = cur.getCause
      cur = if next eq cur then null else next
      depth += 1
    sb.toString

  private def fullErrorSummary(error: Throwable): String =
    val sb = new StringBuilder
    var cur: Throwable = error
    var depth = 0
    while cur != null && depth < 6 do
      val part = Option(cur.getMessage).filter(_.nonEmpty).getOrElse(cur.getClass.getSimpleName)
      if sb.nonEmpty then sb.append(" | ")
      sb.append(part)
      val next = cur.getCause
      cur = if next eq cur then null else next
      depth += 1
    sb.toString

  private def withTimeoutIO[A](ioa: IO[A], ms: Long): IO[A] =
    ioa.timeout(ms.millis)

  def sleepWithJitter(minMs: Int, maxMs: Int): IO[Unit] =
    val delay = minMs + java.util.concurrent.ThreadLocalRandom.current().nextInt(maxMs - minMs)
    IO.sleep(delay.millis)

  /**
   * Pure retry-delay decision (extracted for testability, 2026-08-18 token
   * incident): overload-class failures (429/529) always wait ≥
   * [[OverloadBackoffMinMs]] — the provider is saturated, a long backoff gives
   * it a chance to recover instead of hammering it. Other transients keep the
   * exponential ramp. `jitterMs` is caller-provided randomness (0..<2000).
   */
  def retryDelayMs(backoffMs: Long, reason: FailoverReason, jitterMs: Long): Long =
    val delay = math.min(backoffMs + jitterMs, MaxBackoffMs)
    val isOverload = reason == FailoverReason.Overloaded || reason == FailoverReason.RateLimit
    if isOverload then math.max(delay, OverloadBackoffMinMs) else delay

  def tryProviderWithFallback[T](
    candidates: List[ModelCandidate],
    action: ModelCandidate => IO[T],
    // irical-stability 批（2026-12-01）：非流面瞬时重试预算同流面——可配默认 4 次
    // / 500ms 起步 / 4s 封顶（Defaults 三旋钮）。旧常量 MaxRetries=1 / 1s/10s
    // 保留为**测试与显式覆盖**入口（spec 现网断言依赖 1 次语义的先逐字不动）。
    maxRetries: Int = Defaults.LlmTransientMaxRetries,
    initialBackoffMs: Long = Defaults.LlmTransientInitialBackoffMs,
    maxBackoffMs: Long = Defaults.LlmTransientMaxBackoffMs,
    onAttempt: Option[FallbackAttempt => IO[Unit]] = None,
    onProviderExhausted: Option[(ModelCandidate, ErrorClassification) => IO[Unit]] = None
  ): IO[FallbackResult[T]] =

    def tryWithRetry(
      candidate: ModelCandidate,
      retriesLeft: Int,
      backoffMs: Long,
      priorFailures: List[FallbackAttempt]
    )(fallback: List[FallbackAttempt] => IO[FallbackResult[T]]): IO[FallbackResult[T]] =
      val start = System.currentTimeMillis()
      withTimeoutIO(action(candidate), DefaultTimeoutMs).attempt.flatMap {
        case Right(result) =>
          val attempt = FallbackAttempt(
            candidate.providerId,
            candidate.model,
            None,
            None,
            System.currentTimeMillis() - start,
            maxRetries - retriesLeft,
            java.time.Instant.now().toString
          )
          val successNotify =
            if priorFailures.nonEmpty then
              onAttempt.traverse_(
                _.apply(
                  attempt.copy(
                    reason = Some(FailoverReason.Unknown),
                    message = Some(s"Switched to ${candidate.providerId}/${candidate.model} successfully")
                  )
                )
              )
            else IO.unit
          successNotify *> IO.pure(FallbackResult(result, priorFailures :+ attempt, candidate))
        case Left(error) =>
          val classification = classifyError(error)
          val durationMs = System.currentTimeMillis() - start
          val failAttempt = FallbackAttempt(
            candidate.providerId,
            candidate.model,
            Some(classification.reason),
            Some(classification.permanence),
            durationMs,
            maxRetries - retriesLeft,
            java.time.Instant.now().toString,
            classification.message.orElse(Option(error.getMessage))
          )
          onAttempt.traverse_(_.apply(failAttempt))
          val allFailures = priorFailures :+ failAttempt

          // 5xx 归批（2026-11-05）：回调带上分类——「5xx = 冷却，其余 = 驱逐」的
          // 分流由唯一调用点（interface.scala 的 onProviderExhausted）按 classification
          // 决定，本层不重复判定。
          val notifyExhausted = onProviderExhausted.traverse_(_.apply(candidate, classification))

          classification.permanence match
            case ErrorPermanence.Fatal =>
              // Error affects all providers (e.g. context overflow) — abort immediately
              notifyExhausted *> IO.raiseError(new FallbackExhaustedError(allFailures))
            case ErrorPermanence.Permanent =>
              notifyExhausted *> fallback(allFailures)
            case ErrorPermanence.Transient =>
              if retriesLeft > 0 then
                val jitter = java.util.concurrent.ThreadLocalRandom.current().nextLong(0, 2000)
                // Overload-class (429/529): provider is saturated — back off
                // ≥5s before retrying, never hammer it (token incident lesson).
                val effectiveDelay = retryDelayMs(backoffMs, classification.reason, jitter)
                IO.sleep(effectiveDelay.millis) *>
                  tryWithRetry(candidate, retriesLeft - 1, math.min(backoffMs * 2, maxBackoffMs), allFailures)(fallback)
              else notifyExhausted *> fallback(allFailures)
          end match
      }
    end tryWithRetry

    def loop(remaining: List[ModelCandidate], attempts: List[FallbackAttempt]): IO[FallbackResult[T]] =
      remaining match
        case Nil =>
          IO.raiseError(new FallbackExhaustedError(attempts))
        case candidate :: rest =>
          tryWithRetry(candidate, maxRetries, initialBackoffMs, attempts)(failures => loop(rest, failures))

    loop(candidates, Nil)
  end tryProviderWithFallback
end Fallback
