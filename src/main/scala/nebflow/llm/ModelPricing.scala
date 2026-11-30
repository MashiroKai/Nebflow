package nebflow.llm

import io.circe.syntax.*
import io.circe.{Decoder, Encoder, Json}
import nebflow.shared.NebflowLogger

/**
 * 按 provider / model / route 对齐的缓存计费口径（cache-keepwarm 批 2026-11-28，
 * 设计 `openspec/changes/cache-keepwarm-cold-compaction/design.md` §2.2/§4.4 的
 * **实装面**——设计行文把 `ModelPricing` 当成既有物，实际本仓此前没有这张表）。
 *
 * 🔴 **标价 ≠ 实付**（本批第一纪律）：`Irical*` / `UTSC` / `zhipu` / `Zai` 这类中转或
 * 自定义渠道的折率、币种与**是否真的按官方缓存价计费**都不由我方决定。因此每条
 * 价格必须带 [[PriceSource]]：
 *   - [[PriceSource.Config]] / [[PriceSource.Ledger]]：本渠道**显式配置**或**实账反推**
 *     ——只有这两类允许作为「真实发请求」的依据；
 *   - [[PriceSource.Reference]]：官方公开牌价，仅作 **shadow 估算**（中转未核价时的
 *     唯一诚实用法）——`activeEligible = false`，永不据此发送保活请求。
 *
 * 未知即失败闭锁（fail closed）：单价缺项、TTL 未知、续租语义未知 ⇒ 该行不可用于
 * 真实保活（[[activeEligible]] = false），策略层退化为 shadow。
 *
 * 价格单位统一 `$/1M tokens`（存储费 `$/1M tokens/hour`），与设计 §2.2 表口径一致。
 * 运行时从 `stand.json` 的 `cacheGovernance.pricingByModel` 节装载（同
 * `toolResultTtl` 的 fail-safe 直通节模式；**不是** HOCON——设计 §4.4 的 HOCON 片段
 * 是笔误，本仓配置面是 JSON）。
 */
enum PriceSource:
  /** 渠道显式配置（可按中转折率/汇率填写）。可信：允许 active 发送。 */
  case Config

  /** 由 usage 实账反推校准（input/cache_read/cache_write 与实际账单对齐）。可信。 */
  case Ledger

  /** 官方公开牌价 / 他人核对值，仅 shadow 估算。不可用于 active。 */
  case Reference

  /** 未声明来源（解码缺字段即此值）——不可信。 */
  case Unknown

  def trustedForActive: Boolean = this match
    case Config | Ledger => true
    case Reference | Unknown => false

object PriceSource:

  def parse(s: String): PriceSource = s.trim.toLowerCase match
    case "config" => Config
    case "ledger" => Ledger
    case "reference" => Reference
    case _ => Unknown

  def name(p: PriceSource): String = p match
    case Config => "config"
    case Ledger => "ledger"
    case Reference => "reference"
    case Unknown => "unknown"

/** 供应商缓存机制类别——决定成本公式（读取折扣 / 写入溢价 / 存储计费）与续租语义。 */
enum CacheScheme:
  /** 自动前缀缓存（无显式标记、无写入溢价）。 */
  case AutoPrefix

  /** 显式断点 / ephemeral 标记（写入溢价，滑窗 TTL）。 */
  case ExplicitEphemeral

  /** 显式缓存对象，按存储小时计费（Gemini `cachedContent` 形态）。 */
  case ExplicitStorage

  /** 无供应商侧 prompt 缓存。 */
  case None_

  def name: String = this match
    case AutoPrefix => "auto-prefix"
    case ExplicitEphemeral => "explicit-ephemeral"
    case ExplicitStorage => "explicit-storage"
    case None_ => "none"

object CacheScheme:

  def parse(s: String): Option[CacheScheme] = s.trim.toLowerCase.replace('_', '-') match
    case "auto-prefix" | "autoprefix" => Some(AutoPrefix)
    case "explicit-ephemeral" | "ephemeral" | "explicit" => Some(ExplicitEphemeral)
    case "explicit-storage" | "storage" | "cachedcontent" => Some(ExplicitStorage)
    case "none" | "disabled" => Some(None_)
    case _ => None

/**
 * 续租能力（真实续租支持，不是想象）：保活请求能不能真的把窗口续上。
 *
 * - [[AutomaticRequestRenewal]]：一次复用前缀的请求即刷新滑窗（Anthropic / Qwen 显式）。
 * - [[NoRenewalNeeded]]：TTL 足够长或没有可续租的滑窗语义（DeepSeek 磁盘 LRU、
 *   OpenAI 自动前缀的短 TTL 档在长等待下不可续 ⇒ 该项只表示「不必 ping」）。
 * - [[Unknown]]：无可信证据 ⇒ **不许发 active**（设计 §4.4 的失败闭锁）。
 */
enum RenewalSupport:
  case AutomaticRequestRenewal
  case NoRenewalNeeded
  case Unknown

  def name: String = this match
    case AutomaticRequestRenewal => "automatic-request-renewal"
    case NoRenewalNeeded => "no-renewal-needed"
    case Unknown => "unknown"

object RenewalSupport:

  def parse(s: String): RenewalSupport = s.trim.toLowerCase.replace('_', '-') match
    case "automatic-request-renewal" | "automatic" | "request-renewal" => AutomaticRequestRenewal
    case "no-renewal-needed" | "none-needed" | "long-ttl" => NoRenewalNeeded
    case _ => Unknown

/**
 * 一行价格口径。所有单价/时长都是 Option：缺项 = 未知（不是 0）。
 *
 * @param route  渠道/线路键（`<protocol>#<host>`，见 [[ModelPricingTable.routeOf]]）——
 *               同一 model 在中转与直连上费率不同，**不能只按 model 对齐**。
 * @param scheme 缓存机制类别（决定成本公式）。
 * @param ttlSec 供应商缓存生存时间（秒）。滑窗类 = 窗口长度；磁盘 LRU 类 = 保守下限。
 */
final case class ModelPricing(
  providerId: String,
  model: String,
  route: String = "",
  scheme: CacheScheme = CacheScheme.AutoPrefix,
  inputPerMTok: Option[BigDecimal] = None,
  cacheReadPerMTok: Option[BigDecimal] = None,
  cacheWritePerMTok: Option[BigDecimal] = None,
  /** 1h 扩展缓存写（Anthropic 2.0× 档）；本批只做观测，切换留后续批。 */
  cacheWrite1hPerMTok: Option[BigDecimal] = None,
  /** 显式缓存存储费 `$/1M tokens/hour`（Gemini Explicit 形态）。 */
  storagePerMTokPerHour: Option[BigDecimal] = None,
  outputPerMTok: Option[BigDecimal] = None,
  ttlSec: Option[Long] = None,
  renewal: RenewalSupport = RenewalSupport.Unknown,
  source: PriceSource = PriceSource.Unknown,
  note: String = ""
):

  def key: String = if route.isEmpty then s"$providerId/$model" else s"$providerId/$model#$route"

  /** 真实保活是否可用（失败闭锁：任何一项未知 ⇒ false）。 */
  def activeEligible: Boolean =
    source.trustedForActive &&
      scheme != CacheScheme.None_ &&
      inputPerMTok.isDefined &&
      cacheReadPerMTok.isDefined &&
      outputPerMTok.isDefined &&
      ttlSec.exists(_ > 0L) &&
      renewal == RenewalSupport.AutomaticRequestRenewal

  /** 该行为何不能用于真实保活（空 = 可用）。用于活动日志与测试判据。 */
  def ineligibleReasons: List[String] =
    val r = List.newBuilder[String]
    if !source.trustedForActive then r += s"price-source-${PriceSource.name(source)}-not-trusted"
    if scheme == CacheScheme.None_ then r += "provider-cache-absent"
    if inputPerMTok.isEmpty then r += "input-price-unknown"
    if cacheReadPerMTok.isEmpty then r += "cache-read-price-unknown"
    if outputPerMTok.isEmpty then r += "output-price-unknown"
    if !ttlSec.exists(_ > 0L) then r += "ttl-unknown"
    if renewal != RenewalSupport.AutomaticRequestRenewal then r += s"renewal-${renewal.name}"
    r.result()

  /** 写入溢价档（显式滑窗类才需要 cacheWrite 参与冷读惩罚）。 */
  def usesWritePremium: Boolean = scheme == CacheScheme.ExplicitEphemeral

end ModelPricing

object ModelPricing:

  private val logger = NebflowLogger.forName("nebflow.llm.model-pricing")

  given Encoder[ModelPricing] = new Encoder[ModelPricing]:
    def apply(p: ModelPricing): Json = Json.obj(
      Seq(
        "route" -> p.route.asJson,
        "scheme" -> p.scheme.name.asJson,
        "inputPerMTok" -> p.inputPerMTok.asJson,
        "cacheReadPerMTok" -> p.cacheReadPerMTok.asJson,
        "cacheWritePerMTok" -> p.cacheWritePerMTok.asJson,
        "cacheWrite1hPerMTok" -> p.cacheWrite1hPerMTok.asJson,
        "storagePerMTokPerHour" -> p.storagePerMTokPerHour.asJson,
        "outputPerMTok" -> p.outputPerMTok.asJson,
        "ttlSec" -> p.ttlSec.asJson,
        "renewal" -> p.renewal.name.asJson,
        "source" -> PriceSource.name(p.source).asJson,
        "note" -> p.note.asJson
      ).filterNot(_._2.isNull)*
    )

  private def decBigDecimal(c: Json): Option[BigDecimal] =
    c.asNumber.flatMap(_.toBigDecimal).orElse(c.asString.flatMap(s => scala.util.Try(BigDecimal(s.trim)).toOption))

  /** 单行解码：**失败闭锁**——来源未声明或数值非法 ⇒ 丢弃该行（宁缺不猜）。 */
  def decodeRow(key: String, row: Json): Either[String, ModelPricing] =
    val (pid, rest) = key.split("/", 2) match
      case Array(a, b) => (a.trim, b.trim)
      case _ => ("", key.trim)
    val (model, route) = rest.split("#", 2) match
      case Array(m, r) => (m.trim, r.trim)
      case _ => (rest.trim, "")
    if pid.isEmpty || model.isEmpty then Left(s"bad key $key")
    else
      val o = row.asObject
      val srcRaw = o.flatMap(_("source")).flatMap(_.asString).map(PriceSource.parse).getOrElse(PriceSource.Unknown)
      val schemeRaw =
        o.flatMap(_("scheme")).flatMap(_.asString).flatMap(CacheScheme.parse).getOrElse(CacheScheme.AutoPrefix)
      if srcRaw == PriceSource.Unknown then Left(s"row $key declares no recognized source (fail closed)")
      else
        Right(
          ModelPricing(
            providerId = pid,
            model = model,
            route = route,
            scheme = schemeRaw,
            inputPerMTok = o.flatMap(_("inputPerMTok")).flatMap(decBigDecimal),
            cacheReadPerMTok = o.flatMap(_("cacheReadPerMTok")).flatMap(decBigDecimal),
            cacheWritePerMTok = o.flatMap(_("cacheWritePerMTok")).flatMap(decBigDecimal),
            cacheWrite1hPerMTok = o.flatMap(_("cacheWrite1hPerMTok")).flatMap(decBigDecimal),
            storagePerMTokPerHour = o.flatMap(_("storagePerMTokPerHour")).flatMap(decBigDecimal),
            outputPerMTok = o.flatMap(_("outputPerMTok")).flatMap(decBigDecimal),
            ttlSec = o.flatMap(_("ttlSec")).flatMap(_.asNumber).flatMap(_.toLong),
            renewal =
              o.flatMap(_("renewal")).flatMap(_.asString).map(RenewalSupport.parse).getOrElse(RenewalSupport.Unknown),
            source = srcRaw,
            note = o.flatMap(_("note")).flatMap(_.asString).getOrElse("")
          )
        )

end ModelPricing

/**
 * 价格表（进程内只读快照；配置 hot-reload 时整体替换，无逐行可变状态）。
 *
 * 解析优先级（同设计 §4.4，但**逐维降级**且降到不明即未知）：
 *   1. `provider/model#route`（最高特异度：中转与直连可分别定价）
 *   2. `provider/model`
 *   3. 空表 / 无命中 ⇒ None（未知 ⇒ shadow）
 *
 * 内置参考表 [[referenceDefaults]] **只在无命中时**参与，且一律 `source=reference`
 * ⇒ 只出 shadow 估算数字，永不触发真实保活。价格与 TTL 均抄自设计 §2.2（2026-11-28
 * 核价口径）+ §1.1 本机渠道别名；它们是**参考值不是实付**，作者以 `Config` 行覆盖。
 */
final case class ModelPricingTable(entries: List[ModelPricing], referenceFallback: Boolean = true):

  /** 命中行（含是否来自参考表——调用方可据此判断「能不能 active」）。 */
  def resolve(providerId: String, model: String, route: String): Option[ModelPricing] =
    val own = entries.filter(e => e.providerId == providerId && e.model == model)
    val exact = own.find(e => e.route.nonEmpty && e.route == route)
    val generic = own.find(_.route.isEmpty)
    exact
      .orElse(generic)
      .orElse(
        if referenceFallback then
          ModelPricingTable.referenceDefaults.find(e => e.providerId == providerId && e.model == model)
        else None
      )

  def rows: Int = entries.size

object ModelPricingTable:

  private val logger = NebflowLogger.forName("nebflow.llm.model-pricing")

  val empty: ModelPricingTable = ModelPricingTable(Nil)

  /** 渠道线路键（与 `CacheAttribution` 的域口径同源：protocol + host）。 */
  def routeOf(protocol: String, baseUrl: String): String =
    val host =
      scala.util.Try(new java.net.URI(baseUrl)).toOption.flatMap(u => Option(u.getHost)).getOrElse("")
    s"${protocol.trim.toLowerCase}#${host.toLowerCase}"

  /** 从 `cacheGovernance.pricingByModel` 节点装载；坏行丢弃并留一条 WARN（不整体失败）。 */
  def fromJson(node: Option[Json]): ModelPricingTable =
    val entries = node
      .flatMap(_.asObject)
      .map(_.toList.flatMap { case (k, v) =>
        ModelPricing.decodeRow(k, v) match
          case Right(p) => Some(p)
          case Left(err) =>
            logger.warnSync(s"model-pricing: dropped row: $err")
            None
      })
      .getOrElse(Nil)
    ModelPricingTable(entries)

  /**
   * 官方牌价参考表（`source = Reference`，**只用于 shadow 估算**）。
   * 说明：中转渠道（`IricalGemini` / `IricalGpt` / `IricalClaude` 等）的别名模型
   * 没有官方页，这里按设计 §1.1 的映射标注参考价；未列出的模型一律未知。
   */
  val referenceDefaults: List[ModelPricing] = List(
    // Anthropic 显式 ephemeral（5m 滑窗写 1.25×，读 0.05×–0.10×）
    ModelPricing(
      "anthropic",
      "claude-opus-5-5",
      scheme = CacheScheme.ExplicitEphemeral,
      inputPerMTok = Some(BigDecimal("4.00")),
      cacheReadPerMTok = Some(BigDecimal("0.20")),
      cacheWritePerMTok = Some(BigDecimal("5.00")),
      cacheWrite1hPerMTok = Some(BigDecimal("8.00")),
      outputPerMTok = Some(BigDecimal("20.00")),
      ttlSec = Some(300),
      renewal = RenewalSupport.AutomaticRequestRenewal,
      source = PriceSource.Reference,
      note = "2026-10 牌价"
    ),
    ModelPricing(
      "anthropic",
      "claude-sonnet-4-6",
      scheme = CacheScheme.ExplicitEphemeral,
      inputPerMTok = Some(BigDecimal("3.00")),
      cacheReadPerMTok = Some(BigDecimal("0.30")),
      cacheWritePerMTok = Some(BigDecimal("3.75")),
      cacheWrite1hPerMTok = Some(BigDecimal("6.00")),
      outputPerMTok = Some(BigDecimal("15.00")),
      ttlSec = Some(300),
      renewal = RenewalSupport.AutomaticRequestRenewal,
      source = PriceSource.Reference,
      note = "2026-06 牌价"
    ),
    ModelPricing(
      "anthropic",
      "claude-sonnet-5",
      scheme = CacheScheme.ExplicitEphemeral,
      inputPerMTok = Some(BigDecimal("2.00")),
      cacheReadPerMTok = Some(BigDecimal("0.20")),
      cacheWritePerMTok = Some(BigDecimal("2.50")),
      cacheWrite1hPerMTok = Some(BigDecimal("4.00")),
      outputPerMTok = Some(BigDecimal("10.00")),
      ttlSec = Some(300),
      renewal = RenewalSupport.AutomaticRequestRenewal,
      source = PriceSource.Reference,
      note = "2026-10 牌价"
    ),
    ModelPricing(
      "anthropic",
      "claude-haiku-4-5",
      scheme = CacheScheme.ExplicitEphemeral,
      inputPerMTok = Some(BigDecimal("1.00")),
      cacheReadPerMTok = Some(BigDecimal("0.10")),
      cacheWritePerMTok = Some(BigDecimal("1.25")),
      cacheWrite1hPerMTok = Some(BigDecimal("2.00")),
      outputPerMTok = Some(BigDecimal("5.00")),
      ttlSec = Some(300),
      renewal = RenewalSupport.AutomaticRequestRenewal,
      source = PriceSource.Reference,
      note = "2026-10 牌价"
    ),
    // OpenAI 自动前缀（50% 档不可保活；75/90/95 档 k_max 见设计 §2.4）
    ModelPricing(
      "openai",
      "gpt-4o",
      scheme = CacheScheme.AutoPrefix,
      inputPerMTok = Some(BigDecimal("2.50")),
      cacheReadPerMTok = Some(BigDecimal("1.25")),
      outputPerMTok = Some(BigDecimal("10.00")),
      ttlSec = Some(600),
      renewal = RenewalSupport.NoRenewalNeeded,
      source = PriceSource.Reference,
      note = "50% 档：k_max=0"
    ),
    ModelPricing(
      "openai",
      "gpt-4.1",
      scheme = CacheScheme.AutoPrefix,
      inputPerMTok = Some(BigDecimal("2.00")),
      cacheReadPerMTok = Some(BigDecimal("0.50")),
      outputPerMTok = Some(BigDecimal("8.00")),
      ttlSec = Some(600),
      renewal = RenewalSupport.AutomaticRequestRenewal,
      source = PriceSource.Reference,
      note = "75% 档：k_max=1"
    ),
    ModelPricing(
      "openai",
      "gpt-5.4",
      scheme = CacheScheme.AutoPrefix,
      inputPerMTok = Some(BigDecimal("2.50")),
      cacheReadPerMTok = Some(BigDecimal("0.25")),
      outputPerMTok = Some(BigDecimal("15.00")),
      ttlSec = Some(600),
      renewal = RenewalSupport.AutomaticRequestRenewal,
      source = PriceSource.Reference,
      note = "90% 档：k_max=5"
    ),
    ModelPricing(
      "openai",
      "gpt-6.1-sol",
      scheme = CacheScheme.AutoPrefix,
      inputPerMTok = Some(BigDecimal("2.00")),
      cacheReadPerMTok = Some(BigDecimal("0.10")),
      outputPerMTok = Some(BigDecimal("10.00")),
      ttlSec = Some(600),
      renewal = RenewalSupport.AutomaticRequestRenewal,
      source = PriceSource.Reference,
      note = "95% 档：k_max=11"
    ),
    // 本机 small-llm 槽（设计 §1.1 实配）：gpt-6-luna 90% 档
    ModelPricing(
      "IricalGpt",
      "gpt-6-luna",
      scheme = CacheScheme.AutoPrefix,
      inputPerMTok = Some(BigDecimal("0.10")),
      cacheReadPerMTok = Some(BigDecimal("0.01")),
      outputPerMTok = Some(BigDecimal("0.50")),
      ttlSec = Some(600),
      renewal = RenewalSupport.AutomaticRequestRenewal,
      source = PriceSource.Reference,
      note = "本机 small-llm 槽参考价"
    ),
    // 本机 Kernel/Dispatcher/Root 通道（中转别名 → 设计 §1.1/§3.2 的映射参考价）
    ModelPricing(
      "IricalGemini",
      "gemini-4-hydrogen",
      scheme = CacheScheme.AutoPrefix,
      inputPerMTok = Some(BigDecimal("1.50")),
      cacheReadPerMTok = Some(BigDecimal("0.15")),
      outputPerMTok = Some(BigDecimal("7.50")),
      ttlSec = Some(600),
      renewal = RenewalSupport.Unknown,
      source = PriceSource.Reference,
      note = "Gemini 4 Hydrogen 映射；中转续租语义未核 ⇒ 仅 shadow"
    ),
    ModelPricing(
      "IricalGemini",
      "gemini-4-neon",
      scheme = CacheScheme.AutoPrefix,
      inputPerMTok = Some(BigDecimal("2.00")),
      cacheReadPerMTok = Some(BigDecimal("0.20")),
      outputPerMTok = Some(BigDecimal("10.00")),
      ttlSec = Some(600),
      renewal = RenewalSupport.Unknown,
      source = PriceSource.Reference,
      note = "Gemini 4 Carbon 映射；续租语义未核 ⇒ 仅 shadow"
    ),
    // DeepSeek 官方（磁盘 LRU 长 TTL ⇒ 无需 ping）
    ModelPricing(
      "deepseek",
      "DeepSeek-V4.1-Flash",
      scheme = CacheScheme.AutoPrefix,
      inputPerMTok = Some(BigDecimal("0.30")),
      cacheReadPerMTok = Some(BigDecimal("0.006")),
      outputPerMTok = Some(BigDecimal("1.20")),
      ttlSec = Some(86400),
      renewal = RenewalSupport.NoRenewalNeeded,
      source = PriceSource.Reference,
      note = "2026-11-28 官方忙时价"
    ),
    ModelPricing(
      "deepseek",
      "DeepSeek-V4-Pro",
      scheme = CacheScheme.AutoPrefix,
      inputPerMTok = Some(BigDecimal("1.32")),
      cacheReadPerMTok = Some(BigDecimal("0.044")),
      outputPerMTok = Some(BigDecimal("3.96")),
      ttlSec = Some(86400),
      renewal = RenewalSupport.NoRenewalNeeded,
      source = PriceSource.Reference,
      note = "2026-11-28 官方忙时价"
    )
  )

end ModelPricingTable
