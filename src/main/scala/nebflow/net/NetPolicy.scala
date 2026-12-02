package nebflow.net

import scala.concurrent.duration.*

/**
 * 统一网络层 · 策略类型（种子子集，接口草案 v1 `D:/stand-tmp/stand-net-layer/核心接口草案__20261201_102058.md`
 * 的逐字切片；草案评审后可能改名改形，本文件以行为与测试为准）。
 *
 * 按腿声明是本层的第一原则：路由（直连→代理→备腿）是 `Leg` 的属性，不是全局开关——
 * P2P 腿 `Route.Direct`（禁代理，LAN 语义，有意差异保留）与 relay 腿 `Route.Auto`
 * （可代理回退）并存，一刀切不存在。业务协议（LLM 消息体、relay 帧格式）不进层。
 */

/** 代理解析单一来源（层内实现）：显式配置 → 环境变量 → 系统代理（注册表直读）→ 直连。 */
enum Route:
  /** 禁代理（P2P/LAN 语义，有意差异保留）。 */
  case Direct

  /** 必须走代理（只做备腿；解析器无代理 ⇒ 该腿不可用）。 */
  case ProxyOnly

  /** 优先直连，失败 `fallback.threshold` 次 → 代理备腿，`fallback.cooldown` 后回直连。 */
  case Auto(fallback: Option[Fallback] = Some(Fallback()))

final case class Fallback(threshold: Int = 2, cooldown: FiniteDuration = 5.minutes)

final case class Backoff(
  initial: FiniteDuration = 1.second,
  max: FiniteDuration = 30.seconds,
  factor: Double = 2.0,
  resetAfter: FiniteDuration = 30.seconds,
  giveUpAfter: Option[Int] = None
)

enum LegKind:
  case Ws, Tcp

final case class Leg(
  name: String,
  kind: LegKind,
  route: Route = Route.Direct,
  connectTimeout: FiniteDuration = 10.seconds,
  dialBudget: Option[FiniteDuration] = None
)

/**
 * 长连接策略：腿按优先级排列（[0] = 主腿，**不得**为 `ProxyOnly`——ProxyOnly 只做
 * 备腿；守卫在构造处）。种子版 `backoff`/`pingTimeout` 为声明面（业务腿仍用既有
 * 梯子；v2 收编时生效），行为面 = 腿选择（[[DefaultNetLayer.stream]]）。
 */
final case class StreamPolicy(
  name: String,
  legs: List[Leg],
  backoff: Backoff = Backoff(),
  pingTimeout: FiniteDuration = 30.seconds
):
  require(legs.nonEmpty, s"StreamPolicy('$name'): at least one leg required")

  require(
    !legs.head.route.isInstanceOf[Route.ProxyOnly.type],
    s"StreamPolicy('$name'): primary leg must not be ProxyOnly (proxy is a backup, not a primary)"
  )
