package nebflow.llm

import io.circe.Json
import io.circe.syntax.*
import nebflow.core.compact.ColdPreCompactConfig
import nebflow.shared.NebflowLogger

/**
 * `cacheGovernance` 配置节（cache-keepwarm 批 2026-11-28）——**JSON 节**，
 * 与 `toolResultTtl` / `daemonPanel` 同形态：`NebflowServiceConfig` 里原样透传
 * `Option[Json]`，本对象 fail-safe 解析（缺项 / 非法 ⇒ 缺省）。
 *
 * 🔴 **默认不发任何保活请求**：`keepWarm.mode` 缺省 `shadow`（只算账、只记指标），
 * `coldPreCompact.enabled` 缺省 `false`（受控开关）。设计 §4.4 片段里
 * `coldPreCompact.enabled = true` 的默认值被否决——与「受控开关默认关闭」冲突。
 *
 * 设计件写的是 HOCON `nebflow.cacheGovernance { ... }`；本仓配置面是 `stand.json`，
 * 故此节落在 `stand.json` 顶层 `cacheGovernance`（见批报告「更正 C1」）。
 *
 * 保温设置页裁定（作者 2026-12-03）：开关只切换 keepWarm.mode，不联动 coldPreCompact。
 * 冷压是另一条可能调用 LLM 的链路，必须由作者单独 opt-in；开保温不应扩大授权范围。
 * 会话失败冷却默认 10 分钟，指数退避最高 1 小时；10 分钟窗跨会话 5 次失败
 * 暂停 30 分钟。闭锁仅存内存、重启清零；这是实现裁定，作者可推翻。
 */
enum KeepWarmMode:
  case Off
  case Shadow
  case Active

  def name: String = this match
    case Off => "off"
    case Shadow => "shadow"
    case Active => "active"

object KeepWarmMode:
  given io.circe.Encoder[KeepWarmMode] = io.circe.Encoder.encodeString.contramap(_.name)

  given io.circe.Decoder[KeepWarmMode] =
    io.circe.Decoder.decodeString.emap(s => parse(s).toRight(s"unknown keepWarm mode: $s"))

  def parse(s: String): Option[KeepWarmMode] = s.trim.toLowerCase match
    case "off" | "disabled" | "false" => Some(Off)
    case "shadow" | "observe" | "dry-run" => Some(Shadow)
    case "active" | "on" | "true" => Some(Active)
    case _ => None

/** 保温调度配置（`cacheGovernance.keepWarm`）。全字段可选，缺省 = 保守值。 */
final case class KeepWarmConfig(
  mode: KeepWarmMode = KeepWarmMode.Shadow,
  safetyMargin: Double = 0.5,
  guardWindowSec: Long = 30L,
  maxWarmsPerSession: Int = 4,
  sessionBudgetUsd: BigDecimal = BigDecimal("0.25"),
  /** 显式列入的持久 Bot / 定时任务身份（未列入 ⇒ 空闲不保活）。 */
  botAllowlist: List[String] = Nil,
  /** 调度节拍（ms）：只在 active 模式下真的发请求。 */
  tickMs: Long = 15_000L,
  /**
   * 条件唤醒收益概率的**缺省注入值**（请求侧登记时无据可用时的保守估计）。
   * 🔴 这是作者的策略参数，不是测量值：active 模式启用前应由作者按角色给出
   * （设计 §2.3.4 的 $p_{\text{wake}}$）。缺省 0.5 = 「一半概率白花钱」的悲观侧。
   */
  defaultWakeProbability: Double = 0.5,
  failureCooldownMs: Long = 600_000L,
  globalFailureWindowMs: Long = 600_000L,
  globalFailureThreshold: Int = 5,
  globalFailureCooldownMs: Long = 1_800_000L
)

object KeepWarmConfig:

  given io.circe.Decoder[KeepWarmConfig] = io.circe.Decoder.instance { c =>
    for
      mode <- c.downField("mode").as[Option[String]].map(_.flatMap(KeepWarmMode.parse).getOrElse(KeepWarmMode.Shadow))
      margin <- c.downField("safetyMargin").as[Option[Double]].map(_.getOrElse(0.5))
      guard <- c.downField("guardWindowSec").as[Option[Long]].map(_.getOrElse(30L))
      maxWarms <- c.downField("maxWarmsPerSession").as[Option[Int]].map(_.getOrElse(4))
      budget <- c.downField("sessionBudgetUsd").as[Option[BigDecimal]].map(_.getOrElse(BigDecimal("0.25")))
      allow <- c.downField("botAllowlist").as[Option[List[String]]].map(_.getOrElse(Nil))
      tick <- c.downField("tickMs").as[Option[Long]].map(_.getOrElse(15_000L))
      wake <- c.downField("defaultWakeProbability").as[Option[Double]].map(_.getOrElse(0.5))
      failureCooldown <- c.downField("failureCooldownMs").as[Option[Long]].map(_.getOrElse(600_000L))
      globalWindow <- c.downField("globalFailureWindowMs").as[Option[Long]].map(_.getOrElse(600_000L))
      globalThreshold <- c.downField("globalFailureThreshold").as[Option[Int]].map(_.getOrElse(5))
      globalCooldown <- c.downField("globalFailureCooldownMs").as[Option[Long]].map(_.getOrElse(1_800_000L))
    yield KeepWarmConfig(
      mode,
      margin,
      guard,
      maxWarms,
      budget,
      allow,
      tick,
      wake,
      failureCooldown,
      globalWindow,
      globalThreshold,
      globalCooldown
    )
  }

  given io.circe.Encoder[KeepWarmConfig] = io.circe.generic.semiauto.deriveEncoder

  /** 归一（越界值夹到安全区间；`maxWarmsPerSession` ≤ 0 = 显式禁保温）。 */
  def sanitized(c: KeepWarmConfig): KeepWarmConfig =
    c.copy(
      safetyMargin = math.max(0.0, math.min(c.safetyMargin, 10.0)),
      guardWindowSec = math.max(0L, math.min(c.guardWindowSec, 3600L)),
      maxWarmsPerSession = math.max(0, math.min(c.maxWarmsPerSession, 200)),
      sessionBudgetUsd = c.sessionBudgetUsd.max(BigDecimal(0)),
      tickMs = math.max(1_000L, math.min(c.tickMs, 600_000L)),
      defaultWakeProbability = math.max(0.0, math.min(c.defaultWakeProbability, 1.0)),
      failureCooldownMs = math.max(1_000L, math.min(c.failureCooldownMs, 3_600_000L)),
      globalFailureWindowMs = math.max(1_000L, math.min(c.globalFailureWindowMs, 3_600_000L)),
      globalFailureThreshold = math.max(1, math.min(c.globalFailureThreshold, 100)),
      globalFailureCooldownMs = math.max(1_000L, math.min(c.globalFailureCooldownMs, 3_600_000L))
    )

final case class CacheGovernanceConfig(
  pricing: ModelPricingTable = ModelPricingTable.empty,
  keepWarm: KeepWarmConfig = KeepWarmConfig(),
  coldPreCompact: ColdPreCompactConfig = ColdPreCompactConfig()
):

  /** 真实保活是否被配置启用（**唯一**发送开关）。 */
  def keepWarmSendsEnabled: Boolean = keepWarm.mode == KeepWarmMode.Active && keepWarm.maxWarmsPerSession > 0

  def observeOnly: Boolean = keepWarm.mode == KeepWarmMode.Shadow

object CacheGovernanceConfig:

  private val logger = NebflowLogger.forName("nebflow.llm.cache-governance")

  val default: CacheGovernanceConfig = CacheGovernanceConfig()

  /**
   * fail-safe 装载：缺节 / 非对象 / 字段非法 ⇒ 缺省（关 + shadow）。整体不抛异常
   * （配置坏了不许让引擎起不来，与 `ToolResultTtlConfig.load` 同纪律）。
   */
  def load(json: Option[Json]): CacheGovernanceConfig =
    json match
      case None => default
      case Some(node) =>
        node.asObject match
          case None =>
            logger.warnSync("cacheGovernance: node is not an object — using defaults (shadow/off)")
            default
          case Some(_) =>
            val pricing = ModelPricingTable.fromJson(node.hcursor.downField("pricingByModel").focus)
            val keep =
              node.hcursor
                .downField("keepWarm")
                .as[KeepWarmConfig]
                .map(KeepWarmConfig.sanitized)
                .getOrElse(KeepWarmConfig())
            val cold =
              ColdPreCompactConfig.load(node.hcursor.downField("coldPreCompact").focus)
            CacheGovernanceConfig(pricing, keep, cold)

  def toJson(cfg: CacheGovernanceConfig): Json = Json.obj(
    "pricingByModel" -> Json.fromValues(cfg.pricing.entries.map(e => Json.obj(e.key -> e.asJson))),
    "keepWarm" -> cfg.keepWarm.asJson,
    "coldPreCompact" -> ColdPreCompactConfig.toJson(cfg.coldPreCompact)
  )

end CacheGovernanceConfig
