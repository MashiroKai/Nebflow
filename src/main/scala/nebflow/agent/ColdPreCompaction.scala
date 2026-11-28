package nebflow.agent

import cats.effect.IO
import nebflow.core.compact.{ColdPreCompact, ColdPreCompactConfig}
import nebflow.llm.{CacheGovernanceConfig, CacheGovernanceMetrics, ModelPricing, ModelPricingTable}
import nebflow.shared.Message

/**
 * 冷态预压缩的**生产装配点**（cache-keepwarm 批 2026-11-28）。
 *
 * 这一层只做「把配置/价格/模型引用翻译成 [[ColdPreCompact.assess]] 的入参，执行，记账」
 * ——判定与保真逻辑全在 [[ColdPreCompact]]（纯函数 + 单一网络缝），因此全部判据都能用
 * 假小模型（`callSmall` 返回定值/延迟/异常）在虚拟时钟上验证，不需要真实 provider。
 *
 * 失败闭锁三条（与设计一致，缺一即不压）：
 *   1. `coldPreCompact.enabled` 未开 ⇒ 直接返回（零估算、零调用）；
 *   2. 主模型/小模型任一侧价格未知 ⇒ 经济门拒（[[ColdPreCompact.economicsGate]]）；
 *   3. 小模型引用与主模型相同（`SchemePolicy.smallLlmModel()` 未配置时会回落到主模型）
 *      ⇒ 无损回退，不产生「用主模型给自己做冷压」的负优化。
 */
object ColdPreCompaction:

  /** `"provider/model"` 引用拆解；格式不合法 ⇒ None（未知 ⇒ 不压）。 */
  def splitRef(ref: Option[String]): Option[(String, String)] =
    ref.flatMap { r =>
      r.split("/", 2) match
        case Array(p, m) if p.nonEmpty && m.nonEmpty => Some((p.trim, m.trim))
        case _ => None
    }

  def pricingOf(table: ModelPricingTable, ref: Option[String]): Option[ModelPricing] =
    splitRef(ref).flatMap { case (p, m) => table.resolve(p, m, route = "") }

  /** 冷态阈值：供应商 TTL 已知且更短时用它（含 guard），否则用实测衰减口径的缺省。 */
  def coldAfterMs(pricing: Option[ModelPricing], guardMs: Long): Long =
    pricing.flatMap(_.ttlSec).filter(_ > 0L) match
      case Some(ttl) => math.max(1_000L, math.min(ttl * 1000L - guardMs, ColdPreCompact.DefaultColdAfterMs))
      case None => ColdPreCompact.DefaultColdAfterMs

  /** 由两侧价格行构造经济参数（缺项保留 None ⇒ 经济门拒）。 */
  def economics(
    main: Option[ModelPricing],
    small: Option[ModelPricing],
    cfg: ColdPreCompactConfig
  ): ColdPreCompact.Economics =
    ColdPreCompact.Economics(
      mainInputPerMTok = main.flatMap(_.inputPerMTok),
      smallInputPerMTok = small.flatMap(_.inputPerMTok),
      smallOutputPerMTok = small.flatMap(_.outputPerMTok),
      summaryRatio = cfg.summaryRatio,
      minSavingsRatio = cfg.minSavingsRatio,
      minSavingsUsd = cfg.minSavingsUsd
    )

  /**
   * 生产入口：判定 + 执行 + 记账。返回 `Some(outcome)` 仅当**消息列表真的变了**
   * （L0 剥离或 L1 摘要），调用方据此替换会话历史；`None` = 一字未动。
   */
  def run(
    messages: List[Message],
    nowMs: Long,
    cfg: CacheGovernanceConfig,
    mainRef: Option[String],
    smallRef: Option[String],
    callSmall: ColdPreCompact.SmallLlmCall
  ): IO[Option[ColdPreCompact.Outcome]] =
    val cpc = cfg.coldPreCompact
    if !cpc.enabled || messages.isEmpty then IO.pure(None)
    else if mainRef.nonEmpty && mainRef == smallRef then
      // 小模型未配置 ⇒ SchemePolicy 回落主模型：不压（负优化闸）
      record(ColdPreCompact.Unchanged("small-model-same-as-main", messages)) *> IO.pure(None)
    else
      val main = pricingOf(cfg.pricing, mainRef)
      val small = pricingOf(cfg.pricing, smallRef)
      val econ = economics(main, small, cpc)
      val lastAssistantTs =
        messages.collect {
          case m if m.role == nebflow.shared.MessageRole.Assistant && m.timestamp > 0 => m.timestamp
        }.maxOption
      val assessment = ColdPreCompact.assess(
        messages = messages,
        lastAssistantTs = lastAssistantTs,
        nowMs = nowMs,
        cfg = cpc,
        econ = econ,
        coldAfterMs = coldAfterMs(main, cfg.keepWarm.guardWindowSec * 1000L)
      )
      ColdPreCompact.execute(assessment, cpc, callSmall).flatMap { outcome =>
        val changed = outcome.messages ne messages
        record(outcome) *> IO.pure(Option.when(changed)(outcome))
      }

  private def record(outcome: ColdPreCompact.Outcome): IO[Unit] =
    IO {
      val saved = outcome match
        case ColdPreCompact.Compacted(_, _, s) => s
        case ColdPreCompact.MicroCompacted(_, _, s) => s
        case ColdPreCompact.Unchanged(_, _) => 0L
      CacheGovernanceMetrics.recordColdPreCompact(
        s"${outcome.getClass.getSimpleName.toLowerCase}:${outcome.reason}",
        saved
      )
    }

end ColdPreCompaction
