package nebflow.core.compact

import cats.effect.IO
import io.circe.Json
import io.circe.syntax.*
import nebflow.shared.{ContentBlock, Message, MessageRole, NebflowLogger}

import scala.concurrent.duration.*

/**
 * 冷态小 LLM 预压缩（cache-keepwarm 批 2026-11-28，设计
 * `openspec/changes/cache-keepwarm-cold-compaction/design.md` §3 = L0/L1 的**实装面**）。
 *
 * 定位（与既有机制的分工，不新增第二套压缩器）：
 *   · **L0** = [[FastMicroCompact]]（零 LLM，剥离旧 tool_result）——本类**调用**它，
 *     不复制其规则；
 *   · **L1** = 本类：过成本门后用**小模型**把 L0 之后仍过大的冷态历史压成结构化摘要；
 *   · **L2** = 既有 `AgentSessionExecution.startDirectCompaction`（热态触限，主模型
 *     内联压缩）——本类不碰。
 *
 * 三条硬约束（作者令 2026-11-28）：
 *   1. **受控开关，默认关闭**（[[ColdPreCompactConfig.enabled]] = false）；
 *   2. **冷态且过成本门才压**：冷态由「距上一条 assistant 消息的空闲 vs 供应商 TTL」
 *      判定；`主模型节省 − 小模型成本 − 摘要重算成本` 须同时过净节省率门与绝对金额门；
 *   3. **无损回退**：超时 / 保真校验失败 / 小模型不比主模型便宜 ⇒ 回退到 L0 结果
 *      （不再多丢一个字节），并把原因记账。
 *
 * 保真面（作者令逐项）：
 *   · 保留**最新用户指令**：尾部 = 最近 N 条消息，且强制包含最后一条真人用户文本
 *     消息（边界即取在该消息处，天然是 User 文本 ⇒ 不切断配对）；
 *   · 保留**未完成任务**：摘要提示词强制段落（[[SummaryInstruction]] 第 1 段）；
 *   · 保留**完整工具调用/结果配对**：[[pairingIntact]] 机械校验，边界选择
 *     [[tailBoundary]] 不切在配对数中间；校验不过 ⇒ 回退。
 *
 * 成本模型（设计 §3.2，按**实际 T** 算，不用闭式门槛）：
 *   `ΔC(T) = T·P_main_in − [(T+T_sys)·P_small_in + T'·P_small_out + T'·P_main_in]`，
 *   `T' = max(ηT, O_min)`。设计 §3.2 的 `T_compact,min` 闭式把 `max()` 两分支混写在
 *   一个式子里（大 T 分支多算 O_min 项 ⇒ 过度保守），故本类**直接算 ΔC 与净节省率**
 *   并以绝对金额门兜底（见批报告「更正 C5」）。
 */
object ColdPreCompact:

  private val logger = NebflowLogger.forName("nebflow.compact.cold-pre-compact")

  /** 摘要请求的固定系统开销估算（tokens，设计 §3.2 的 T_sys≈1000）。 */
  val SummarySystemTokens: Long = 1_000L

  /** 摘要最小输出估算（tokens，设计 §3.2 的 O_min≈500）。 */
  val MinSummaryTokens: Long = 500L

  /** 冷态默认阈值（供应商 TTL 未知时）：与 [[FastMicroCompact.DefaultColdAfterMs]] 同源。 */
  val DefaultColdAfterMs: Long = FastMicroCompact.DefaultColdAfterMs

  // ── 成本模型（纯函数；价格未知 ⇒ None，绝不当 0） ─────────────────────

  /** 冷态预压缩经济参数（主/小模型同口径 $/1M tokens）。 */
  final case class Economics(
    mainInputPerMTok: Option[BigDecimal],
    smallInputPerMTok: Option[BigDecimal],
    smallOutputPerMTok: Option[BigDecimal],
    /** 压缩比 T'/T 的规划值（设计取 0.15；实际摘要长度以保真校验为准）。 */
    summaryRatio: Double = 0.15,
    /** 最小净节省率（设计 §3.2 的 r_min，默认 0.30）。 */
    minSavingsRatio: Double = 0.30,
    /** 绝对金额地板（$）：小上下文下比率再高也不值得冒保真风险。 */
    minSavingsUsd: BigDecimal = BigDecimal("0.01")
  )

  /** 压缩后摘要的规划长度（tokens）：`max(ηT, O_min)`。 */
  def plannedSummaryTokens(tokens: Long, econ: Economics): Long =
    math.max((tokens.toDouble * econ.summaryRatio).toLong, MinSummaryTokens)

  /**
   * 冷态预压缩净节省（$，可负）。价格任一未知 ⇒ None。
   * 公式见类注释；`T` = L0 之后仍需压缩的 token。
   */
  def netSavingsUsd(tokens: Long, econ: Economics): Option[BigDecimal] =
    for
      mainIn <- econ.mainInputPerMTok
      smallIn <- econ.smallInputPerMTok
      smallOut <- econ.smallOutputPerMTok
    yield
      val t = BigDecimal(tokens)
      val tOut = BigDecimal(plannedSummaryTokens(tokens, econ))
      val mainColdRead = t / 1_000_000 * mainIn
      val smallCost = (t + BigDecimal(SummarySystemTokens)) / 1_000_000 * smallIn
      val smallOutCost = tOut / 1_000_000 * smallOut
      val mainRecompute = tOut / 1_000_000 * mainIn
      mainColdRead - (smallCost + smallOutCost + mainRecompute)

  /** 净节省率（相对主模型冷读原价）。 */
  def netSavingsRatio(tokens: Long, econ: Economics): Option[Double] =
    for
      saved <- netSavingsUsd(tokens, econ)
      mainIn <- econ.mainInputPerMTok
      if tokens > 0 && mainIn > 0
    yield
      val mainColdRead = BigDecimal(tokens) / 1_000_000 * mainIn
      (saved / mainColdRead).toDouble

  /** 经济门（同价 / 小模型更贵 ⇒ 数学上不可能达标，直接拒）。返回 None = 通过。 */
  def economicsGate(tokens: Long, econ: Economics): Option[String] =
    (econ.mainInputPerMTok, econ.smallInputPerMTok, econ.smallOutputPerMTok) match
      case (None, _, _) => Some("main-model-price-unknown")
      case (_, None, _) => Some("small-model-input-price-unknown")
      case (_, _, None) => Some("small-model-output-price-unknown")
      case (Some(m), Some(si), _) if si >= m => Some("small-model-not-cheaper-than-main")
      case _ =>
        netSavingsUsd(tokens, econ) match
          case None => Some("prices-unknown")
          case Some(saved) if saved < econ.minSavingsUsd => Some("absolute-savings-below-floor")
          case Some(_) =>
            netSavingsRatio(tokens, econ) match
              case Some(r) if r < econ.minSavingsRatio => Some("savings-ratio-below-threshold")
              case _ => None

  // ── 结构保真工具（纯函数） ───────────────────────────────────────────

  /** 全部工具调用/结果配对是否完整（双向：无孤儿 result，无未回填 use）。 */
  def pairingIntact(messages: List[Message]): Boolean =
    val useIds = messages.flatMap {
      case Message(MessageRole.Assistant, Right(blocks), _, _, _, _) =>
        blocks.collect { case ContentBlock.ToolUse(id, _, _, _) => id }
      case _ => Nil
    }
    val resultIds = messages.flatMap {
      case Message(MessageRole.User, Right(blocks), _, _, _, _) =>
        blocks.collect { case ContentBlock.ToolResult(id, _, _) => id }
      case _ => Nil
    }
    useIds.toSet == resultIds.toSet &&
      useIds.size == useIds.distinct.size &&
      resultIds.size == resultIds.distinct.size

  /**
   * 尾部起点（保留段从 messages(idx) 开始）。规则：
   *   1. 至少保留 `keepRecentMessages` 条；
   *   2. **必须**含最后一条真人用户文本消息（`source` 为空或 "user"、内容为纯文本）——
   *      「保留最新用户指令」；
   *   3. 起点必须让**保留段自身的工具配对完整**（[[pairingIntact]]）——向后最多回退
   *      4 条找一个合法点；找不到 ⇒ None（宁可不压，也不切坏配对）。
   * 返回 None = 整段都要保留（无可压部分）。
   */
  def tailBoundary(messages: List[Message], keepRecentMessages: Int): Option[Int] =
    if messages.isEmpty then None
    else
      val minKeep = math.max(1, keepRecentMessages)
      val byCount = messages.size - minKeep
      val lastHumanIdx = messages.lastIndexWhere {
        case Message(MessageRole.User, Left(_), _, src, _, _) => src.isEmpty || src.contains("user")
        case _ => false
      }
      val upper = if lastHumanIdx >= 0 then math.min(byCount, lastHumanIdx) else byCount
      if upper <= 0 then None
      else
        (0 to 3).iterator
          .map(off => upper - off)
          .find(idx => idx > 0 && pairingIntact(messages.drop(idx)))

  /** 摘要正文的最小/最大字符窗（保真闸：太短=丢信息，太长=没压动）。 */
  def summaryCharsBounds(sourceChars: Int, cfg: ColdPreCompactConfig): (Int, Int) =
    val min = math.max(cfg.minSummaryChars, 0)
    val max = math.max(min + 1, (sourceChars.toDouble * cfg.maxSummaryRatio).toInt)
    (min, max)

  // ── 判定 ─────────────────────────────────────────────────────────────

  /** 判定结果。`messagesAfterL0` 是唯一合法的执行基底（`l0Applied` = 是否真的变了）。 */
  final case class Assessment(
    idleMs: Long,
    coldAfterMs: Long,
    tokensBefore: Long,
    tokensAfterL0: Long,
    l0Applied: Boolean,
    messagesAfterL0: List[Message],
    tailFrom: Option[Int],
    l1Wanted: Boolean,
    l1SkipReason: Option[String],
    netSavingsUsd: Option[BigDecimal],
    netSavingsRatio: Option[Double]
  ):
    def cold: Boolean = idleMs >= coldAfterMs

  /**
   * 冷态 + 成本门判定。**纯函数**（`nowMs` 注入；不碰网络、不写状态）。
   *
   * @param lastAssistantTs 上一条 assistant 消息时间戳（None = 无据 ⇒ 视为冷，同
   *                        FastMicroCompact 的 timestamp==0 语义）
   * @param coldAfterMs     冷态阈值：供应商 TTL 已知且更短时由调用方传入
   */
  def assess(
    messages: List[Message],
    lastAssistantTs: Option[Long],
    nowMs: Long,
    cfg: ColdPreCompactConfig,
    econ: Economics,
    coldAfterMs: Long = DefaultColdAfterMs
  ): Assessment =
    val idle = lastAssistantTs.map(ts => math.max(0L, nowMs - ts)).getOrElse(Long.MaxValue)
    val tokensBefore = TokenEstimator.estimate(messages).toLong
    val cold = idle >= coldAfterMs
    val l0 =
      if cfg.enabled && cold && tokensBefore > cfg.thresholdTokens then FastMicroCompact.compactForced(messages)
      else None
    val afterL0 = l0.getOrElse(messages)
    val tokensAfterL0 = if l0.isDefined then TokenEstimator.estimate(afterL0).toLong else tokensBefore
    val tail = tailBoundary(afterL0, cfg.keepRecentMessages)
    val gateReason: Option[String] =
      if !cfg.enabled then Some("disabled")
      else if !cold then Some("cache-still-hot")
      else if tokensAfterL0 <= cfg.thresholdTokens then Some("below-threshold-after-l0")
      else if tail.isEmpty then Some("no-compactable-prefix")
      else
        economicsGate(
          tokensAfterL0,
          econ.copy(
            summaryRatio = cfg.summaryRatio,
            minSavingsRatio = cfg.minSavingsRatio,
            minSavingsUsd = cfg.minSavingsUsd
          )
        )
    Assessment(
      idleMs = idle,
      coldAfterMs = coldAfterMs,
      tokensBefore = tokensBefore,
      tokensAfterL0 = tokensAfterL0,
      l0Applied = l0.isDefined,
      messagesAfterL0 = afterL0,
      tailFrom = tail,
      l1Wanted = gateReason.isEmpty,
      l1SkipReason = gateReason,
      netSavingsUsd = netSavingsUsd(tokensAfterL0, econ.copy(summaryRatio = cfg.summaryRatio)),
      netSavingsRatio = netSavingsRatio(tokensAfterL0, econ.copy(summaryRatio = cfg.summaryRatio))
    )

  // ── 执行（唯一网络面；失败一律无损回退） ────────────────────────────

  /** 小模型调用缝（生产 = `LlmKernel.run` 的 `CandidateSource.SmallLlmModel` 腿）。 */
  type SmallLlmCall = List[Message] => IO[Option[String]]

  sealed trait Outcome:
    def reason: String
    def messages: List[Message]

  /** L1 成功：`messages` = 摘要 + 保留尾部。 */
  final case class Compacted(reason: String, messages: List[Message], tokensSaved: Long) extends Outcome

  /** 只做了 L0（或 L0 也没动）：基底与 L0 结果逐字相同。 */
  final case class MicroCompacted(reason: String, messages: List[Message], tokensSaved: Long) extends Outcome

  /** 完全不动（原样返回输入）。 */
  final case class Unchanged(reason: String, messages: List[Message]) extends Outcome

  /** 摘要提示词（结构化：必须段 = 未完成任务 / 约束 / 事实 / 状态）。 */
  val SummaryInstruction: String =
    """Summarize the conversation ABOVE into a compact continuation brief.
      |Keep, in this order, and do not invent anything:
      |1. UNFINISHED WORK — every task still in progress, pending decision or blocked item, with its exact next step.
      |2. CONSTRAINTS — explicit user instructions, rulings and prohibitions that still apply (quote them verbatim when short).
      |3. DECISIONS & FACTS — what was established, with file paths / line numbers / identifiers needed to resume.
      |4. STATE — what has already been done and verified, and what was reverted or is inconclusive.
      |Omit process narration, tool echoes and superseded plans. Output plain text only, no tool calls.""".stripMargin

  /** 待摘要前缀的请求体（小模型输入单点构造；尾部不重复喂）。 */
  def buildSummaryMessages(prefix: List[Message]): List[Message] =
    prefix :+ Message(MessageRole.User, Left(SummaryInstruction))

  /**
   * 执行 L1（带超时与保真校验）。`callSmall` 返回 None / 超时 / 保真不过 ⇒ 回退到
   * L0 基底（[[MicroCompacted]] / [[Unchanged]]），绝不把半成品写进历史。
   */
  def execute(
    a: Assessment,
    cfg: ColdPreCompactConfig,
    callSmall: SmallLlmCall
  ): IO[Outcome] =
    def l0Result(reason: String): Outcome =
      if a.l0Applied then
        MicroCompacted(reason, a.messagesAfterL0, math.max(0L, a.tokensBefore - a.tokensAfterL0))
      else Unchanged(reason, a.messagesAfterL0)

    if !a.l1Wanted then IO.pure(l0Result(a.l1SkipReason.getOrElse("l1-not-wanted")))
    else
      a.tailFrom match
        case None => IO.pure(l0Result("no-compactable-prefix"))
        case Some(tailFrom) =>
          val prefix = a.messagesAfterL0.take(tailFrom)
          val tail = a.messagesAfterL0.drop(tailFrom)
          val sourceChars = prefix.map(textLen).sum
          val (minChars, maxChars) = summaryCharsBounds(sourceChars, cfg)
          callSmall(buildSummaryMessages(prefix))
            .timeout(cfg.timeoutMs.millis)
            .attempt
            .map {
              case Left(_: java.util.concurrent.TimeoutException) => l0Result("l1-timeout-fallback")
              case Left(err) => l0Result(s"l1-error-fallback:${err.getClass.getSimpleName}")
              case Right(None) => l0Result("l1-empty-reply-fallback")
              case Right(Some(raw)) =>
                val summary = raw.trim
                if summary.length < minChars then l0Result("l1-summary-too-short-fallback")
                else if summary.length > maxChars then l0Result("l1-summary-too-long-fallback")
                else if !pairingIntact(tail) then l0Result("l1-tail-pairing-broken-fallback")
                else
                  val merged = Message(MessageRole.User, Left(SummaryMarker + summary)) :: tail
                  if !pairingIntact(merged) then l0Result("l1-merged-pairing-broken-fallback")
                  else
                    val saved = math.max(0L, a.tokensAfterL0 - TokenEstimator.estimate(merged).toLong)
                    Compacted("l1-cold-precompact", merged, saved)
            }
            .handleError { case err =>
              logger.warnSync(s"cold-precompact: unexpected failure, falling back: ${err.getMessage}")
              l0Result("l1-unexpected-fallback")
            }

  private def textLen(m: Message): Int = m.content match
    case Left(t) => t.length
    case Right(blocks) =>
      blocks.map {
        case ContentBlock.Text(t) => t.length
        case ContentBlock.ToolResult(_, c, _) => c.length
        case ContentBlock.ToolUse(_, n, i, _) => n.length + i.toString.length
        case ContentBlock.Thinking(t, _) => t.length
        case ContentBlock.Image(_, _) => 0
      }.sum

  /** 摘要消息的固定标记（下游可据此识别「这是压缩摘要，不是用户新指令」）。 */
  val SummaryMarker: String = "[cold-pre-compact summary — earlier turns condensed]\n\n"

end ColdPreCompact

/**
 * `cacheGovernance.coldPreCompact` 节（JSON fail-safe 直通，同 `ToolResultTtlConfig`）。
 * **默认关闭**：受控开关，作者显式启用才生效。
 */
final case class ColdPreCompactConfig(
  enabled: Boolean = false,
  /** L0 之后仍超此 token 数才考虑小模型压缩。 */
  thresholdTokens: Int = 20_000,
  /** 净节省率门（设计 r_min）。 */
  minSavingsRatio: Double = 0.30,
  /** 绝对净节省地板（$）。 */
  minSavingsUsd: BigDecimal = BigDecimal("0.01"),
  /** 小模型调用超时（ms）：超时即无损回退。 */
  timeoutMs: Long = 120_000L,
  /** 保留尾部消息条数（含最后一条真人指令）。 */
  keepRecentMessages: Int = 6,
  /** 规划压缩比 T'/T。 */
  summaryRatio: Double = 0.15,
  /** 摘要最小字符数（保真闸）。 */
  minSummaryChars: Int = 200,
  /** 摘要最大字符数相对待压缩前缀字符数的比例（超了视为没压动）。 */
  maxSummaryRatio: Double = 0.30
):

  def sanitized: ColdPreCompactConfig =
    copy(
      thresholdTokens = math.max(1_000, math.min(thresholdTokens, 2_000_000)),
      minSavingsRatio = math.max(0.0, math.min(minSavingsRatio, 0.99)),
      minSavingsUsd = minSavingsUsd.max(BigDecimal(0)),
      timeoutMs = math.max(1_000L, math.min(timeoutMs, 600_000L)),
      keepRecentMessages = math.max(1, math.min(keepRecentMessages, 200)),
      summaryRatio = math.max(0.01, math.min(summaryRatio, 0.9)),
      minSummaryChars = math.max(0, math.min(minSummaryChars, 200_000)),
      maxSummaryRatio = math.max(0.05, math.min(maxSummaryRatio, 1.0))
    )

object ColdPreCompactConfig:

  given io.circe.Decoder[ColdPreCompactConfig] = io.circe.Decoder.instance { c =>
    for
      enabled <- c.downField("enabled").as[Option[Boolean]].map(_.getOrElse(false))
      threshold <- c.downField("thresholdTokens").as[Option[Int]].map(_.getOrElse(20_000))
      ratio <- c.downField("minSavingsRatio").as[Option[Double]].map(_.getOrElse(0.30))
      minUsd <- c.downField("minSavingsUsd").as[Option[BigDecimal]].map(_.getOrElse(BigDecimal("0.01")))
      timeout <- c.downField("timeoutMs").as[Option[Long]].map(_.getOrElse(120_000L))
      keep <- c.downField("keepRecentMessages").as[Option[Int]].map(_.getOrElse(6))
      eta <- c.downField("summaryRatio").as[Option[Double]].map(_.getOrElse(0.15))
      minChars <- c.downField("minSummaryChars").as[Option[Int]].map(_.getOrElse(200))
      maxRatio <- c.downField("maxSummaryRatio").as[Option[Double]].map(_.getOrElse(0.30))
    yield ColdPreCompactConfig(enabled, threshold, ratio, minUsd, timeout, keep, eta, minChars, maxRatio)
  }

  /** fail-safe：缺节 / 非对象 / 非法 ⇒ 关闭缺省（不抛）。 */
  def load(json: Option[Json]): ColdPreCompactConfig =
    json
      .flatMap(_.as[ColdPreCompactConfig].toOption)
      .map(_.sanitized)
      .getOrElse(ColdPreCompactConfig())

  def toJson(cfg: ColdPreCompactConfig): Json = Json.obj(
    "enabled" -> cfg.enabled.asJson,
    "thresholdTokens" -> cfg.thresholdTokens.asJson,
    "minSavingsRatio" -> cfg.minSavingsRatio.asJson,
    "minSavingsUsd" -> cfg.minSavingsUsd.asJson,
    "timeoutMs" -> cfg.timeoutMs.asJson,
    "keepRecentMessages" -> cfg.keepRecentMessages.asJson,
    "summaryRatio" -> cfg.summaryRatio.asJson,
    "minSummaryChars" -> cfg.minSummaryChars.asJson,
    "maxSummaryRatio" -> cfg.maxSummaryRatio.asJson
  )
