package nebflow.core.tools

import cats.effect.IO
import cats.syntax.all.*
import nebflow.net.{HttpFaces, HttpPolicy, HttpProxyFace}

import java.net.URI

import scala.concurrent.duration.*

/**
 * P2P 候选端点可达性判据 —— 「砍探测税」实施批（作者令 2026-11-04 10:43）。
 *
 * == 病灶（审计已定案，见 `20261104_103020_local-acceleration-audit.md` §4.2） ==
 *
 * 改前每一次设备腿下发（`RemoteExecutor.p2pExecuteCandidates`）都**串行**挨个拨
 * 候选端点：Tailscale 网段一个、局域网一个，各付满一个 connect 超时
 * （实测 SYN 黑洞 ⇒ 3 000 ms + 1 500 ms = 4.5 s），拨完才回落 relay。而「负证据」
 * 只活 60 s（`P2pPathDecision.NegativeCacheTtlMs`）⇒ **每过一分钟就重付一次**。
 * 一个 5 MiB 文件的浏览取件腿有 1 次目录探针 + 10 块 = 11 次下发，本可付 11 次税。
 *
 * == 本文件的判据（两件事，都只做一次） ==
 *
 *   1. **并发探测 + 首胜即放行**（[[P2pReachability.probeConcurrently]]）：所有候选同时拨，
 *      第一个拨通的立即放行并取消其余 ⇒ 一次探测的总成本 = 单端点预算（有界），
 *      不是「候选数 × 预算」。
 *   2. **负缓存叠加式滚动续期**（F2，direct-leg-recovery 批 2026-12-01）：首败窗
 *      [[P2pProbePolicy.NegativeTtlBaseMs]]；**续败 = max(剩余窗, now) + 固定增量**（60s）——
 *      不再「续回满窗」（修前指数曲线被每次失败拨号重置 ⇒ 剩余窗钉死 15min、路径恢复不可
 *      发现，诊断 E3/E4 实锤）。剩余窗硬上界 = [[P2pProbePolicy.NegativeTtlMaxMs]]（兜底，
 *      值不动）。指数曲线 `negativeWindowMs` 本身保留，只服务 tailnet 探测器自身的负退避
 *      （`DirectRoute.CachedTailnetProbe`，独立规则面）。窗内另有**保底复探**（F3）：
 *      距上次真拨 ≥ [[P2pProbePolicy.NegativeCacheReprobeIntervalMs]] ⇒ 付一次有界探测，
 *      路径恢复后 ≤ 间隔 + 预算 回直连。
 *
 * == 失效条件（负证据不是永久判决） ==
 *
 *   - **地址集变化**：负证据按 `P2pPathDecision.addressKey(peer)` 记账，地址集一変
 *     ⇒ 判据不命中，下一次照常探测（与既有路径记忆同一条轴）。
 *   - **任何一次成功**：探测通 / 真实下发成功 ⇒ `noteSuccess` 立刻清账。
 *   - **显式作废**：`invalidate(deviceId)`（配对变更、设备重连等调用方主动清）。
 *
 * 零新协议、零新 wire 面：探测只用一次**有界的 HTTP GET**去既有只读端点 `/api/health`
 * （看到任何 HTTP 应答即算在线）——不是裸 TCP connect，理由是实测踩到的假阳性：
 * 本机透明代理会把任意地址的 TCP 连接就地「接通」，裸 connect 探针会把死端点判成活的
 * （详见 `httpReachable` 的注释）。
 */
object P2pProbePolicy:

  /** 负证据首窗（与既有 `P2pPathDecision.NegativeCacheTtlMs` 同值：改前是常量，改后是滚动增量）。 */
  val NegativeTtlBaseMs: Long = 60_000L

  /**
   * 负证据剩余窗硬上界。direct-leg-recovery 批（2026-12-01）后语义从「指数曲线的封顶窗长」
   * 收窄为「单条目剩余窗的兜底上界」：账本续期改叠加式后稳态滚动窗 = [[NegativeTtlBaseMs]]，
   * cap 只在时钟异常/并发边界兜底——**值不动**（既有闸不放宽）。
   */
  val NegativeTtlMaxMs: Long = 15L * 60 * 1000

  /**
   * 负缓存窗内保底复探间隔（F3，direct-leg-recovery 批 2026-12-01）。
   *
   * WHY 60s：与负缓存基窗同值 ⇒「失败 → 复探 → 失败」闭环周期一致；恢复时延硬界 =
   * 本间隔 + 探测预算 1.2s + 余量（修前窗内零复探 ⇒ 恢复最坏 15min 不可发现）。
   * **不做指数退避**——退避上限若超过恢复时延目标就违背本批目标（E4 教训）；失败面的
   * 「退避」由叠加续期（F2）吸收：失败只续窗，不放大间隔。
   */
  val NegativeCacheReprobeIntervalMs: Long = 60_000L

  /**
   * 无路由候选（本机没有对应出口，如无 v6 出口时的公网 v6 地址）的短窗压制 TTL（F5）。
   * 300s 与 presence 既有压制（`EvictionPolicy.suppressedTtlMs`）同值同源：误压刚配置的
   * 候选的最坏代价 = 5 分钟，到期自然复评。
   */
  val NoRouteSuppressTtlMs: Long = 300_000L

  /**
   * 单端点探测预算。取 1 200 ms 的理由：同网段 RTT 是 1 ms 量级、Tailscale 直连
   * 探活是 100 ms 量级，1 200 ms 足以覆盖「慢但在」的端点，同时把「不在就放弃」的
   * 成本钉在有界值（改前是 3 000 ms + 1 500 ms 串行累加）。
   */
  val ProbeConnectTimeoutMs: Int = 1_200

  /**
   * 连续失败 k 次的负证据窗口（纯函数，spec 直测）。
   *
   * `k = 1 ⇒ 60 s`，之后每次翻倍，封顶 15 min：1 → 2 → 4 → 8 → 15 → 15 min …
   * 语义：**偶发抖动**（失败 1–2 次）很快恢复探测；**长期不可达**（Tailscale 未起、
   * 对端不在同一网段）每小时只付 4 次探测 × 单端点预算。
   */
  def negativeWindowMs(consecutiveFailures: Int): Long =
    if consecutiveFailures <= 0 then 0L
    else
      val shift = math.min(consecutiveFailures - 1, 16)
      math.min(NegativeTtlBaseMs * (1L << shift), NegativeTtlMaxMs)

  /** 从端点字符串取探测目标 `host:port`（缺端口 ⇒ 与既有无端口地址同判 `6138`）。 */
  def probeTarget(endpoint: String): Either[String, (String, Int)] =
    if endpoint.trim.isEmpty then Left("empty endpoint")
    else
      val trimmed = endpoint.trim
      if trimmed.contains("://") then
        val uri = URI.create(trimmed)
        Option(uri.getHost).filter(_.nonEmpty) match
          case None => Left(s"endpoint has no host: $endpoint")
          case Some(h) => Right((h, if uri.getPort > 0 then uri.getPort else 6138))
      else
        // 裸形态（第 2 阶段条目 3，98202475a urlHost 口径补漏）：改前 `s"http://$endpoint"`
        // 对裸 v6 会拼出 `http://2001:db8::1:6138` —— URI 收下但 getHost == null ⇒
        // v6 候选的付费探测静默全败。现在按形态拆段后统一经
        // [[nebflow.neblink.core.EndpointPreference.url]] 归一化（v6 自动加方括号）。
        val (hostPart, portPart) =
          if trimmed.startsWith("[") then
            // 已带方括号：`[v6]` 或 `[v6]:port`
            val end = trimmed.indexOf(']')
            if end < 0 then (trimmed, "")
            else (trimmed.substring(0, end + 1), trimmed.substring(end + 1).stripPrefix(":"))
          else
            val colons = trimmed.count(_ == ':')
            if colons == 1 then
              // host:port（v4/域名）
              val i = trimmed.indexOf(':')
              (trimmed.substring(0, i), trimmed.substring(i + 1))
            else if colons >= 2 then
              // 「裸 v6 无端口」vs「v6 host:port（拼接形态，野外件正是它）」歧义判据：
              // 末段是合法端口 **且** 余下部分是真 v6 字面量 ⇒ host:port；否则整体按裸 v6。
              // （「2001:db8::1:6138」⇒ host:port；「2001:db8::1」/「2001:db8::6138」⇒ 裸 v6。）
              val i = trimmed.lastIndexOf(':')
              val maybeHost = trimmed.substring(0, i)
              val maybePort = trimmed.substring(i + 1)
              val asHostPort =
                for
                  p <- scala.util.Try(maybePort.toInt).toOption if p > 0
                  _ <- Option.when(isIPv6Literal(maybeHost))(())
                yield (maybeHost, p.toString)
              asHostPort.getOrElse((trimmed, ""))
            else (trimmed, "") // 0 = 域名/v4 无端口
        val portOpt =
          if portPart.isEmpty then Some(6138)
          else scala.util.Try(portPart.toInt).toOption.filter(p => p > 0)
        portOpt match
          case None => Left(s"endpoint has no host: $endpoint") // 尾段不是端口 ⇒ 显式错误（不再靠 URI 抛）
          case Some(port) =>
            val uri = URI.create(nebflow.neblink.core.EndpointPreference.url("http", hostPart, port))
            Option(uri.getHost).filter(_.nonEmpty) match
              case None => Left(s"endpoint has no host: $endpoint")
              case Some(h) => Right((h, port))
    end if

  end probeTarget

  /** v6 字面量判别（字面量直接解析，不触 DNS——含 ≥1 冒号才可能走到这里）。 */
  private def isIPv6Literal(s: String): Boolean =
    scala.util
      .Try(java.net.InetAddress.getByName(s))
      .toOption
      .exists(_.isInstanceOf[java.net.Inet6Address])

  /**
   * 「本机没有对应出口」的拨号失败分类（F5，direct-leg-recovery 批 2026-12-01）。
   *
   * 只认两段明确的 OS 错误文案——它们是**结构性必败**（本机无 v6 出口时拨公网 v6 地址，
   * 每拍必败、零信息量；诊断实测 ×65），把这类候选短窗压制。**从宽失败面里排除**：
   * `connection refused`（对端在，端口无服务）、`timed out`（可能瞬时抖动）、DNS 失败
   * （可能是临时故障）都不算无路由——宁可多拨一次，不误压可能恢复的候选。
   */
  def isNoRoute(msg: String): Boolean =
    val lower = Option(msg).getOrElse("").toLowerCase
    lower.contains("network is unreachable") || lower.contains("no route to host")

  /** 压制键：按 `host:port` 归一（`probeTarget` 同一解析），地址集顺序/形态变化不漏压。 */
  def suppressKey(endpoint: String): String =
    probeTarget(endpoint) match
      case Right((host, port)) => s"$host:$port"
      case Left(_) => endpoint.trim.toLowerCase

end P2pProbePolicy

object P2pReachability:

  /**
   * 负证据条目（F2 后的字段语义，direct-leg-recovery 批 2026-12-01）：
   *   - `atMs`：最近一次真实失败的时刻（读数面）；
   *   - `consecutive`：连续失败次数（读数/日志用；**窗口不再由它派生**——指数曲线只留
   *     给 tailnet 探测器的负退避）；
   *   - `untilMs`：**到期绝对时刻**（叠加式滚动：首败 = atMs+60s；续败 = max(until,now)+60s，
   *     硬上界 = 失败时刻+[[P2pProbePolicy.NegativeTtlMaxMs]]）；
   *   - `lastProbeMs`：最近一次**真实拨号**失败的时刻（exec 探测臂 / presence 全败 / 下发
   *     失败三条写面统一经 [[noteFailure]] 刷新）——F3 复探判定的时钟基准。
   */
  final case class Failure(atMs: Long, consecutive: Int, addressKey: String, untilMs: Long, lastProbeMs: Long)

  /**
   * 一次端点解析的结论（判据与读数一处出，禁两处漂移）：
   *
   *   - `endpoint`：本次可下发的端点（`None` ⇒ 无 P2P 可用，调用方直接走 relay）；
   *   - `probed`：本次真拨了几个候选（0 = 走了记忆/负缓存/压制，零成本）；
   *   - `probeMs`：探测实际耗时（0 = 没探）；
   *   - `negativeHit`：是否命中负缓存（日志/取数用）；
   *   - `probeFailed`：探了但全不通（本次写入了新的负证据）；
   *   - `skipReason`（F4，direct-leg-recovery 批 2026-12-01）：**空 = 本次真拨下发**
   *     （attempted=true）；非空 = 旁路原因（attempted=false）：`plan-empty` /
   *     `negative-cache` / `probe-unreachable` / `no-route-suppressed`。审计行口径由
   *     决策单点导出（attempted ≡ skipReason.isEmpty），禁两处漂移。
   */
  final case class Decision(
    endpoint: Option[String],
    probed: Int,
    probeMs: Long,
    negativeHit: Boolean,
    probeFailed: Boolean,
    skipReason: String = ""
  )

  object Decision:
    val none: Decision = Decision(None, 0, 0L, negativeHit = false, probeFailed = false)

  /** 探测单臂判决（F5 分类）：可达 / 拨了但不在 / 本机无路由（结构性必败 ⇒ 压制）。 */
  sealed trait ProbeVerdict

  object ProbeVerdict:
    case object Reachable extends ProbeVerdict
    case object NotResponding extends ProbeVerdict
    case object NoRoute extends ProbeVerdict

  end ProbeVerdict

  /**
   * 并发探测原语已随 direct-leg-recovery 批（2026-12-01）移入 [[P2pReachability]] 实例
   * （[[P2pReachability.probeConcurrently]]）：F5 的无路由压制账本与探测臂同生命周期
   * （实例内），伴生对象的静态版本不再保留——留下就会有人再调它，压制就漏了。
   */

  /**
   * 单端点在活性探测 = **一次有界的 HTTP GET**（`/api/health`，既有只读端点；看到任何
   * HTTP 应答即算在线，含 4xx —— 应答本身就证明对端在服务）。
   *
   * 🔴 为什么不是裸 TCP connect（本批实测教训，2026-11-04）：本机装了透明代理/TUN，
   * `java.net.Socket.connect` 对**任意**地址（含 RFC 5737 TEST-NET-3 与两台死端点）
   * 都在 0–12 ms 内返回「已连接」，而同一地址的 HTTP 请求要等到超时。裸 connect 在这种
   * 环境下是**假阳性机器**——按它判活会把死端点判成活的，税一分不少还多付一跳。
   * 应用层探针（HTTP）把「TCP 被本机代理接走」与「对端真的在服务」分开，代价是一次
   * 小请求（`/api/health` 应答 2.7 KB）。
   *
   * F5（direct-leg-recovery 批 2026-12-01）：失败三分类——[[ProbeVerdict.NoRoute]]
   * （本机无对应出口，结构性必败 ⇒ 候选短窗压制）与 [[ProbeVerdict.NotResponding]]
   * （拨了但不在 ⇒ 正常负证据）分开，分类依据见 [[P2pProbePolicy.isNoRoute]]。
   */
  /**
   * 探针 client 构造经统一出站网络层（阶段 3 第三批收编）：层内 [[HttpFaces.httpClient]]
   * 按 policy memoize——policy 其余字段恒定（Bypass＋NEVER＋version 无钉定），桶键就是
   * 归一化超时值，与改前按超时 ms 分桶的 map 语义等价（bypass proxy for LAN/Tailscale
   * P2P probes 逐字保持）。
   */
  private[nebflow] def probeHttpClient(timeoutMs: Int): java.net.http.HttpClient =
    HttpFaces.httpClient(
      HttpPolicy(
        "p2p-probe",
        math.max(1, timeoutMs).millis,
        HttpProxyFace.Bypass,
        version = None,
        followRedirects = Some(java.net.http.HttpClient.Redirect.NEVER)
      )
    )

  // ---- 进程内单例账本（与 `RemoteExecutor` 的路径记忆同生命周期：进程重启即清） ----
  private val ledger = new P2pReachability

  /** 进程内账本（`RemoteExecutor` 消费；spec 可 new 独立实例直测）。 */
  def current: P2pReachability = ledger

  /**
   * 在线证据打断的**探测臂**钩子：`RemoteExecutor` 构造时装配（按名册查端点 →
   * 一次有界付费探测 → 胜则写路径记忆、负则重建负证据，各一行日志）。缺省 = no-op：
   * 未装配（测试/非网关装配）时打断只清账本，下一次派发按既有门控自然付费探测——
   * 语义仍对，只是少一次主动探。
   */
  private var interruptHandler: String => IO[Unit] = _ => IO.unit

  /** 装配探测臂（RemoteExecutor 构造时调用；spec 注入记录桩；可重复装配＝后写覆盖）。 */
  def registerInterruptHandler(h: String => IO[Unit]): Unit = interruptHandler = h

  /**
   * 同步语境守门（WS listener 线程 / 名册回调直调）：清账本是普通并发 map 读，
   * **常态（无负证据）零开销**；仅当确有清账才返回探测臂 IO——同步语境的调用方
   * 自行 fire-and-forget（如 `dispatcher.unsafeRunAndForget`）。
   */
  def interruptIfNegative(deviceId: String): Option[IO[Unit]] =
    if current.interruptWithOnlineEvidence(deviceId) then Some(interruptHandler(deviceId)) else None

  /**
   * IO 语境组合面（三个证据点共用）：清账本 +（仅当确有清账）触发探测臂。
   * 探测臂错误绝不外抛——证据通路不能反过来给调用方（relay 成功回包 / 名册推送）
   * 制造失败。
   */
  def onlineEvidenceInterrupt(deviceId: String): IO[Unit] =
    IO(interruptIfNegative(deviceId)).flatMap {
      case Some(h) => h.handleErrorWith(_ => IO.unit)
      case None => IO.unit
    }

end P2pReachability

/**
 * 负证据账本（设备 × 地址集 → 失败计数与滚动窗口）。线程安全：`ConcurrentHashMap` +
 * `compute`，读写都在一次原子操作里完成（禁「读-改-写」三拍）。
 */
final class P2pReachability:

  // F5 判决类型在伴生对象（与 Decision/Failure 同处）——类体内裸名引用经此 import。
  import P2pReachability.ProbeVerdict

  private val failures = new java.util.concurrent.ConcurrentHashMap[String, P2pReachability.Failure]()
  private val probeCount = new java.util.concurrent.atomic.AtomicLong(0L)
  private val skipCount = new java.util.concurrent.atomic.AtomicLong(0L)
  private val interrupts = new java.util.concurrent.atomic.AtomicLong(0L)

  /** F5：无路由候选压制账本（`suppressKey(endpoint)` → 到期时刻）。 */
  private val noRouteSuppress = new java.util.concurrent.ConcurrentHashMap[String, Long]()

  // ---- 观测出线（阶段 0b 观测收口，2026-12-02）：台账转移 → conn-event 结构化行 ----
  //
  // 设计稿 §4.3「P2P 负缓存台账接进 conn-event」：记入（down）/命中旁路（retry）/
  // 清账（up：可达证据 / 在线证据）三类转移各发一条 `conn-event layer=p2p …`。
  // 纯观测：判据（键=deviceId×addressKey）、TTL（60s 滚动叠加）、失效条件一字不动；
  // 风暴刷屏由宿主 ConnectionEventLog 的 60s 聚合窗承担。出口缝与
  // NeblinkClient.connEventSink 同款（默认 = ConnectionEventLog 单例 → nebflow.conn
  // 结构化日志；spec 注入记录桩保证确定性）。观测绝不外抛、绝不反噬调用方。

  /** conn-event 出口缝（默认 = ConnectionEventLog 单例；spec 注入记录桩）。 */
  @volatile private var eventSink: nebflow.shared.ConnectionEvent => Unit =
    e => nebflow.shared.ConnectionEventLog.current.logEvent(e)

  /** spec 缝：注入记录桩（保证确定性）；[[resetEventSink]] 恢复默认出口。 */
  private[tools] def setEventSink(s: nebflow.shared.ConnectionEvent => Unit): Unit = eventSink = s

  private[tools] def resetEventSink(): Unit =
    eventSink = e => nebflow.shared.ConnectionEventLog.current.logEvent(e)

  /** 台账转移 → 一条 conn-event（layer=p2p；观测面，吞异常——观测不能改变行为）。 */
  private def emit(
    deviceId: String,
    event: String,
    reason: String,
    reasonDetail: String,
    backoffMs: Long
  ): Unit =
    try
      eventSink(
        nebflow.shared.ConnectionEvent(
          layer = "p2p",
          dir = "out",
          peer = deviceId,
          linkId = deviceId.take(8),
          attempt = -1,
          event = event,
          reason = reason,
          reasonDetail = reasonDetail,
          heldMs = -1L,
          backoffMs = backoffMs
        )
      )
    catch case _: Throwable => ()

  /** 负证据剩余窗口（ms）；`None` = 无负证据或已过期（\>0 才旁路）。 */
  def negativeRemainingMs(deviceId: String, addressKey: String, nowMs: Long): Option[Long] =
    Option(failures.get(deviceId)) match
      case Some(f) if f.addressKey == addressKey =>
        // F2：到期时刻 = 条目上的 untilMs（叠加式滚动续期），不再由指数曲线派生。
        val left = f.untilMs - nowMs
        // 到期即清（半开探测前先落账，避免「过期条目」被反复读成命中）。
        if left > 0 then Some(left)
        else
          failures.remove(deviceId, f)
          None
      case Some(f) =>
        // 地址集变了 ⇒ 旧判决失效（负证据不可跨地址集复用）。
        failures.remove(deviceId, f)
        None
      case None => None

  /** 是否应当旁路 P2P（零成本走 relay）。纯判据，无副作用（计数走 [[noteSkip]]）。 */
  def shouldSkip(deviceId: String, addressKey: String, nowMs: Long): Boolean =
    negativeRemainingMs(deviceId, addressKey, nowMs).isDefined

  /**
   * F3 保底复探判定：负缓存在册 **且** 距最近一次真实拨号 ≥
   * [[P2pProbePolicy.NegativeCacheReprobeIntervalMs]] ⇒ 本拍不再 0ms 旁路，付一次有界
   * 探测（调用方落既有探测臂）。**直接读条目、不经 [[negativeRemainingMs]]**（后者过期
   * 即删——窗恰好到期的拍会被它删掉条目 ⇒ 读不到 lastProbeMs）；无负缓存 ⇒ false（正常
   * 探测路径，与本判定无关；调用方契约 = 只在 [[shouldSkip]] 为 true 的拍上询问）。
   */
  def dueForReprobe(deviceId: String, addressKey: String, nowMs: Long): Boolean =
    Option(failures.get(deviceId)) match
      case Some(f) if f.addressKey == addressKey =>
        nowMs - f.lastProbeMs >= P2pProbePolicy.NegativeCacheReprobeIntervalMs
      case _ => false

  /**
   * 记一次旁路（读数面）。阶段 0b：命中旁路拍发 `conn-event retry/negative-cache`
   * （剩余窗与「直接走 relay」随行——「选了哪条腿」的观测面）；调用方（决策单点
   * `RemoteExecutor.resolveP2pEndpoint`）在 `shouldSkip` 判真后传本拍实读三样。
   */
  def noteSkip(deviceId: String, addressKey: String, remainingMs: Long): Unit =
    skipCount.incrementAndGet()
    emit(
      deviceId,
      event = "retry",
      reason = "negative-cache",
      reasonDetail = s"addr=$addressKey relay",
      backoffMs = math.max(0L, remainingMs)
    )

  /**
   * 记一次真实失败（exec 探测全败 / presence 真拨全败 / 连接级下发失败）；返回累计连续
   * 失败次数。
   *
   * F2（direct-leg-recovery 批 2026-12-01）：续期改**滚动重置**——`untilMs = nowMs + 60s`。
   * 修前是 `atMs=now + 指数曲线(n+1)`，每次失败拨号把窗「续回满窗」（剩余窗随失败不减反
   * 增、钉死 15min 封顶 ⇒ 执行侧全天零探测、路径恢复不可发现，诊断 E3/E4）；修后失败只
   * 把窗重置回一个基窗（60s），**密集失败不再累加窗长**（5 连败也是 60s 窗，修前形态
   * 15min 满窗），剩余窗单调有界，恢复时延 = 复探间隔（F3）+ 探测预算 1.2s。
   * `NegativeTtlMaxMs`（15min）不再参与续期——它保留给 tailnet 探测器的负退避曲线
   * （`DirectRoute.CachedTailnetProbe`，独立规则面）；「剩余窗 ≤15min」对本账本平凡成立。
   */
  def noteFailure(deviceId: String, addressKey: String, nowMs: Long): Int =
    val entry: P2pReachability.Failure = failures.compute(
      deviceId,
      (_, prev) =>
        Option(prev) match
          case Some(f) if f.addressKey == addressKey =>
            P2pReachability
              .Failure(nowMs, f.consecutive + 1, addressKey, nowMs + P2pProbePolicy.NegativeTtlBaseMs, nowMs)
          case _ =>
            P2pReachability.Failure(nowMs, 1, addressKey, nowMs + P2pProbePolicy.NegativeTtlBaseMs, nowMs)
    )
    // 阶段 0b 观测出线：记入/续期 ⇒ `conn-event down/negative-cache`（窗口=滚动基窗）。
    emit(
      deviceId,
      event = "down",
      reason = "negative-cache",
      reasonDetail = s"addr=$addressKey n=${entry.consecutive}",
      backoffMs = P2pProbePolicy.NegativeTtlBaseMs
    )
    entry.consecutive

  // ---- F5：无路由候选压制（本机没有对应出口的候选短窗免拨，TTL 到期自然复评）----

  /**
   * 压制一个无路由候选至 `nowMs + NoRouteSuppressTtlMs`。参数传原始端点串即可——
   * 内部经 [[P2pProbePolicy.suppressKey]] 归一（幂等），与 [[suppressFilter]] 同键。
   */
  def suppressNoRoute(endpoint: String, nowMs: Long): Unit =
    noRouteSuppress.put(P2pProbePolicy.suppressKey(endpoint), nowMs + P2pProbePolicy.NoRouteSuppressTtlMs); ()

  /**
   * 过滤被压制的候选：返回 `(可用候选, 被压制数)`。过期条目顺手清（复评）。
   * 全部被压制 ⇒ 可用为空，调用方零拨号走 relay 且**不写负缓存**（结构性必败不计入
   * 失败证据——压制到期后自然重评，诊断 E5/×65 形态）。
   */
  def suppressFilter(endpoints: List[String], nowMs: Long): (List[String], Int) =
    val usable = endpoints.flatMap { ep =>
      val key = P2pProbePolicy.suppressKey(ep)
      Option(noRouteSuppress.get(key)) match
        case Some(until) if until > nowMs => None
        case Some(until) =>
          noRouteSuppress.remove(key, until)
          Some(ep)
        case None => Some(ep)
    }
    (usable, endpoints.size - usable.size)

  /** 读数面：当前压制中的无路由候选数（报告取数用）。 */
  def suppressedCount: Int = noRouteSuppress.size()

  /**
   * 单端点活性探测 = 一次有界 HTTP GET（`/api/health`）的三分类判决（F5）。
   * 任何 HTTP 应答（含 4xx）⇒ Reachable；失败按 [[P2pProbePolicy.isNoRoute]] 分为
   * NoRoute（本机无出口 ⇒ 压制）与 NotResponding（正常负证据）。探针为什么是 HTTP 而
   * 不是裸 TCP connect 的理由见伴生对象文档（透明代理假阳性，2026-11-04 实测）。
   */
  private def probeVerdict(endpoint: String, timeoutMs: Int): IO[ProbeVerdict] =
    IO.blocking {
      P2pProbePolicy.probeTarget(endpoint) match
        case Left(_) => ProbeVerdict.NotResponding
        case Right((host, port)) =>
          val client = P2pReachability.probeHttpClient(timeoutMs)
          try
            val req = java.net.http.HttpRequest
              .newBuilder(
                java.net.URI.create(nebflow.neblink.core.EndpointPreference.url("http", host, port, "/api/health"))
              )
              .timeout(java.time.Duration.ofMillis(timeoutMs.toLong))
              .GET()
              .build()
            val resp = client.send(req, java.net.http.HttpResponse.BodyHandlers.discarding())
            // 任何 HTTP 状态码都算「端点在服务」。
            if resp.statusCode() > 0 then ProbeVerdict.Reachable else ProbeVerdict.NotResponding
          catch
            case e: Throwable =>
              if P2pProbePolicy.isNoRoute(e.getMessage) then ProbeVerdict.NoRoute else ProbeVerdict.NotResponding
    }.handleError(_ => ProbeVerdict.NotResponding)

  /**
   * 并发探测（2026-11-04 批原语，2026-12-01 移入实例）：**所有候选同时拨，第一个拨通
   * 者即放行**，其余立刻取消。成本上界 = 单端点预算（不是候选数 × 预算）；最坏情况
   * （全不通）= 一次 `perEndpointTimeoutMs`。空候选 ⇒ `None`。
   *
   * F5：单臂判 [[ProbeVerdict.NoRoute]] ⇒ 该候选写压制账本（不再每拍必败空耗），其余
   * 臂照跑；`Reachable` ⇒ 首胜放行；`NotResponding` ⇒ 静默败（正常负证据路径）。
   */
  def probeConcurrently(endpoints: List[String], perEndpointTimeoutMs: Int): IO[Option[String]] =
    val eps = endpoints.map(_.trim).filter(_.nonEmpty).distinct
    if eps.isEmpty then IO.pure(None)
    else
      val budget = math.max(1, perEndpointTimeoutMs)
      IO.deferred[String].flatMap { won =>
        def racer(ep: String): IO[Unit] =
          probeVerdict(ep, budget).flatMap {
            case ProbeVerdict.Reachable => won.complete(ep).void
            case ProbeVerdict.NoRoute => IO(suppressNoRoute(ep, System.currentTimeMillis()))
            case ProbeVerdict.NotResponding => IO.unit
          }
        // 全部同时拨：`parTraverse_` 在「全部结束」或「首个成功者取消其余」时收口。
        //
        // 两臂都必须以 `won.tryGet` 收口——这是本判据唯一一个「同刻竞争」的坑：
        // 最后一个探测者「先填 won、再返回」与「全部结束」几乎同时发生，若把
        // 「全部结束」臂无条件读成 `None`，一次**成功**的探测会被读成「全不通」
        // （实测踩到：stub 对端可达却连重试 4 轮）。带 `tryGet` 兜底后两臂同义。
        val allProbes = eps.parTraverse_(racer)
        val firstWin = won.get.map(Some(_))
        val allDone = allProbes.flatMap(_ => won.tryGet)
        IO.race(firstWin, allDone).map(_.merge)
      }

    end if

  end probeConcurrently

  /**
   * 记一次成功（探测通 / 真实下发成功）：立刻清账。阶段 0b：确有负证据被清 ⇒
   * `conn-event up/reachable`；无条目的常态成功零事件（不刷屏）。
   */
  def noteSuccess(deviceId: String): Unit =
    if Option(failures.remove(deviceId)).isDefined then
      emit(deviceId, event = "up", reason = "reachable", reasonDetail = "", backoffMs = -1L)

  /** 显式作废（配对变更、设备重连、手动刷新）。 */
  def invalidate(deviceId: String): Unit =
    failures.remove(deviceId)
    ()

  /**
   * 在线证据打断（第 2 阶段条目 1，作者裁定 2026-12-01）：任何来自该对端的新鲜在线证据
   * （presence 入站帧 / relay 命令成功回包 / 名册在线翻转）⇒ **立即清掉该设备的负缓存**。
   *
   * 门控不放宽：只清账本，叠加续期（F2）/复探间隔（F3）/[[shouldSkip]] 判据一字不动——
   * 打断的唯一语义是「确凿的在线证据压过历史的失败证据」；清掉后下一次派发照既有门控
   * 重新付费探测（或由接线点经 [[P2pReachability.onlineEvidenceInterrupt]] 主动付一次）。
   *
   * 返回 true = 确有负证据被清（调用方据此触发付费探测并打一行日志）；常态（无负证据）
   * = 一次 map 读，零开销、零日志、零探测。
   */
  def interruptWithOnlineEvidence(deviceId: String): Boolean =
    val cleared = Option(failures.remove(deviceId)).isDefined
    if cleared then
      interrupts.incrementAndGet()
      // 阶段 0b 观测出线：确有清账 ⇒ `conn-event up/online-evidence`（可达证据压过失败证据）。
      emit(deviceId, event = "up", reason = "online-evidence", reasonDetail = "", backoffMs = -1L)
    cleared

  /** 读数面：累计「确有清账」的打断次数（报告取数用；空打断不计）。 */
  def interruptCount: Long = interrupts.get()

  /** 读数面（报告取数用）：当前负证据条目数 / 累计探测次数 / 累计旁路次数。 */
  def stats: (Int, Long, Long) = (failures.size, probeCount.get(), skipCount.get())

  /**
   * 读数面（阶段 0b 诊断查询）：当前负证据条目快照（deviceId → 条目原样）。
   * 剩余窗由查询方按查询时刻对 `untilMs` 现算——快照不带时刻，不伪造读数。
   */
  def entries: List[(String, P2pReachability.Failure)] =
    import scala.jdk.CollectionConverters.*
    failures.asScala.view.map((k, v) => (k, v)).toList

  /** 记一次探测（供读数面；`RemoteExecutor` 每次真拨前调用）。 */
  def noteProbeAttempt(): Unit =
    probeCount.incrementAndGet(); ()
end P2pReachability
