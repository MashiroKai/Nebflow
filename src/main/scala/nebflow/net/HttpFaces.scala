package nebflow.net

import cats.effect.IO
import cats.effect.std.Dispatcher
import sttp.capabilities.fs2.Fs2Streams
import sttp.client4.httpclient.HttpClientSyncBackend
import sttp.client4.httpclient.fs2.HttpClientFs2Backend
import sttp.client4.{StreamBackend, SyncBackend}

import java.net.http.{HttpClient, WebSocket}
import java.time.Duration
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.{CompletableFuture, ConcurrentHashMap}

import scala.concurrent.duration.*

/**
 * HTTP/WS 出站构造面（统一出站网络层 · 阶段 1 收编，2026-12-02）。
 *
 * 出站闸（`scripts/check-outbound-net.mjs`）的落位点：`HttpClient.newBuilder` /
 * `newHttpClient` / `newWebSocketBuilder` / `ProxySelector` 构造的语法命中只许出现在
 * `nebflow/net/` 层内。阶段 1 把六处腿内构造收进本文件：NeblinkClient 单例、
 * NeblinkService 的 P2P sttp backend、relay／presence／portal 三腿的 WS 拨号、
 * `OutboundHttpClients` 工厂（该 object 整体退役——恒 NO_PROXY 探测与旧直连臂
 * 选择器随状态机出口一并退役：部署 JVM 无 `ProxySelector.setDefault`
 * 且未开 `useSystemProxies` ⇒ 默认选择器恒 NO_PROXY，旧直连臂的生产行为就是恒直连）。
 *
 * 口径（设计稿 §2.2/§五 + 裁定②）：**只收构造点**——消费面（`send`／`buildAsync`
 * 之后的 `.get` 超时纪律）留在腿；策略即构造参数（[[HttpPolicy]]），行为逐字节保持。
 * 本面是纯构造逻辑（无装配状态），object 形态；设计稿 §2.2 的 trait `http`/`sttp`
 * 成员形态在阶段 2（LLM 腿引入活回退案例）时升级。
 *
 * 阶段 2 收编批（2026-12-02）新增：[[sttpStream]] 流式构造面（LLM 补全腿两处
 * `newBuilder`＋`HttpClientFs2Backend.usingClient` 进层；每调用新建，腿持
 * abort/close 生命周期）、[[HttpProxyFace.Selector]]（腿装配好的选择器挂装）与
 * [[HttpProxyFace.JdkDefaultSelector]]（SharedBackend 显式钉定形态）、
 * [[HttpPolicy.followRedirects]]（SharedBackend NORMAL 重定向）、[[sharedToolsSync]]
 * 策略（LLM 腿三个 SharedBackend.instance 消费点改走层内 memoized 单例）。
 *
 * 阶段 3 第一批（2026-12-02）新增：[[urlConnection]]（`URL.openConnection` 九腿构造点
 * 进层——hotupdate×3／plugin×4／seed／hotrestart；消费面留腿）、[[bareClient]]
 * （dropbox P2P 两腿的裸 builder 每调用新建形态）、[[sttpSyncBare]]（远程 MCP 的
 * 无参 `HttpClientSyncBackend()` 承接）；EmbeddingService 经既有 [[sttpSync]]·
 * [[sharedToolsSync]] 单例收编（SharedBackend 单池合一仍在 shared/http.scala
 * 退役时点——组三 tools 三消费点迁完才动）。
 *
 * 阶段 3 第三批（2026-12-02）新增（追加件）：[[freshClient]]（每调用新建完整策略
 * client——BrowserCdp／PatAuth 的 object 单例字段与 Stt/TtsService 每实例字段的
 * 「一处字段一只 client」形态承接，不经 memoize）、[[wsBuilderOn]]（既有 client
 * 上的 WS upgrade 构造——BrowserCdp 单例 client 兼担 HTTP 发现与 WS upgrade，
 * 连接池语义保持）；socket 面独立成件见 [[SocketFaces]]。GatewayClient 的
 * `DefaultSyncBackend()` 经既有 [[sttpSyncBare]] 承接（字节码证据：
 * `DefaultSyncBackend.apply = HttpClientSyncBackend(BackendOptions.Default,
 * identity, empty)`，与无参 `HttpClientSyncBackend()` 同参等价）。
 */

/**
 * HTTP 出站面的代理形态：
 *   - [[Bypass]]：`ProxySelector.of(null)`——P2P/LAN/回环禁代理语义（行为=恒直连）；
 *   - [[JdkDefault]]：builder 不调 `.proxy()`——尊重 `http(s).proxyHost` /
 *     `useSystemProxies` 系统属性（provider 探测腿 SystemProxy10s 与 LLM 腿
 *     选择器缺席形态的既有语义承接）；
 *   - [[Selector]]：挂装腿 companion 装配好的已解析选择器（阶段 2：LLM 直连批的
 *     `LlmProxyRouting` 选择器——装配在腿、`.proxy(sel)` 挂装在层，构造期读数）；
 *   - [[JdkDefaultSelector]]：显式绑定 `ProxySelector.getDefault()`——SharedBackend
 *     的 P1 显式钉定形态逐字承接（运行期与 [[JdkDefault]] 同一选择器对象，差异只在
 *     构造调用序列显式在场；setDefault 在 build 后换装的假设场景两者都不受影响——
 *     JDK 在 build 期捕获）。
 */
enum HttpProxyFace:
  case Bypass
  case JdkDefault
  case Selector(sel: java.net.ProxySelector)
  case JdkDefaultSelector
  case Explicit(host: String, port: Int)

/**
 * HTTP/WS 出站策略（设计稿 §2.2 HttpPolicy 的阶段 1 子集：只承载构造收编）。
 *
 * [[version]] 缺省 = HTTP/1.1（`OutboundHttpClients` 两档与 relay/portal 三腿中
 * 四处的既有钉定）；`None` = JDK 缺省偏好（presence 腿与 NeblinkService P2P 面
 * 改前就不设 `.version()`——行为不变性要求保留这个差异，不悄悄统一）。
 */
final case class HttpPolicy(
  name: String,
  connectTimeout: FiniteDuration,
  proxyFace: HttpProxyFace = HttpProxyFace.Bypass,
  version: Option[HttpClient.Version] = Some(HttpClient.Version.HTTP_1_1),
  followRedirects: Option[HttpClient.Redirect] = None
)

/**
 * 一次 WS 拨号的构造请求（腿声明 + 握手材料；腿不再自带 HttpClient）。
 *
 * [[viaProxy]]：`Some` = 备腿显式代理（stream 面已解析地址）；`None` = 直连
 * （`of(null)`——含 relay 直连臂：旧 `directOrFallbackProxySelector` 的生产行为
 * 就是恒直连，收编后语义显式化）。
 *
 * [[version]]：`Some(HTTP_1_1)` = relay/portal 的既有钉定；`None` = presence 的
 * JDK 缺省偏好（改前无 `.version()` 调用——逐字节保持）。
 */
final case class WsConnectRequest(
  uri: java.net.URI,
  listener: WebSocket.Listener,
  headers: List[(String, String)] = Nil,
  subprotocol: Option[String] = None,
  viaProxy: Option[ProxyEndpoint] = None,
  connectTimeout: FiniteDuration = 15.seconds,
  version: Option[HttpClient.Version] = None
)

object HttpFaces:

  /** `OutboundHttpClients.Policy.Direct15s` 的层内承接：HTTP/1.1 + 直连 + 15s。 */
  val outboundDirect15s: HttpPolicy = HttpPolicy("outbound-direct-15s", 15.seconds)

  /**
   * `OutboundHttpClients.Policy.SystemProxy10s` 的层内承接：HTTP/1.1 + JDK 缺省
   * 代理选择器 + 10s（provider 探测腿语义逐字节保持）。
   */
  val outboundSystemProxy10s: HttpPolicy =
    HttpPolicy("outbound-system-proxy-10s", 10.seconds, HttpProxyFace.JdkDefault)

  /**
   * SharedBackend（`nebflow/shared/http.scala`，阶段 3 在册豁免）构造参数的层内
   * 逐字承接（阶段 2 收编批，2026-12-02）：LLM 腿三个消费点（ImageGenService /
   * ImageGenProbe / SearchProviderResolver）改走本策略的 [[sttpSync]] memoized
   * 单例——连接超时 10s＋NORMAL 重定向＋显式 getDefault 绑定＋version=None
   * （改前无 `.version()` 调用，JDK 缺省 h2 偏好保留）。其余消费点（web 工具等
   * 阶段 3 在册）继续用 SharedBackend 原单例：两边构造参数逐字相同，连接池按
   * 腿分置（请求级 wire 行为不变；合并回单池＝阶段 3 shared/http.scala 收编时点）。
   */
  val sharedToolsSync: HttpPolicy = HttpPolicy(
    "shared-tools",
    10.seconds,
    HttpProxyFace.JdkDefaultSelector,
    version = None,
    followRedirects = Some(HttpClient.Redirect.NORMAL)
  )

  private val httpClients = new ConcurrentHashMap[HttpPolicy, HttpClient]()
  private val sttpBackends = new ConcurrentHashMap[HttpPolicy, SyncBackend]()
  private val registeredPolicies = new ConcurrentHashMap[String, HttpPolicy]()
  private val constructions = new AtomicLong(0L)
  private val httpLegStats = new ConcurrentHashMap[String, HttpLegStats]()

  private final class HttpLegStats:
    val directSuccess = new AtomicLong(0L)
    val directFailure = new AtomicLong(0L)
    val proxySuccess = new AtomicLong(0L)
    val proxyFailure = new AtomicLong(0L)
    @volatile var currentLeg: String = "direct"
    @volatile var lastSwitch: String = "-"
    @volatile var streak: Int = 0
    @volatile var proxyStreak: Int = 0
    @volatile var directCooldownUntilMs: Long = 0L
    @volatile var proxyCircuitUntilMs: Long = 0L
    @volatile var proxyAvailable: Boolean = false

  private val neblinkDirectPolicy = HttpPolicy("neblink-link-client", 15.seconds)
  private val neblinkProxyPolicy = HttpPolicy("neblink-link-client-proxy", 2.seconds, HttpProxyFace.Bypass)

  private def proxyPolicy(endpoint: ProxyEndpoint): HttpPolicy =
    HttpPolicy(
      "neblink-link-client-proxy",
      2.seconds,
      HttpProxyFace.Explicit(endpoint.host, endpoint.port)
    )
  private val httpFacesLogger = nebflow.shared.NebflowLogger.forName("nebflow.net")
  private def statsFor(name: String): HttpLegStats = httpLegStats.computeIfAbsent(name, _ => new HttpLegStats)

  private def connectionFailure(e: Throwable): Boolean = e match
    case _: java.net.http.HttpConnectTimeoutException | _: java.net.ConnectException => true
    case _ => false

  private def withTimeout(request: java.net.http.HttpRequest, ms: Long): java.net.http.HttpRequest =
    java.net.http.HttpRequest.newBuilder(request, (k, v) => true).timeout(Duration.ofMillis(ms)).build()

  private[net] type RestTransport =
    (
      HttpClient,
      java.net.http.HttpRequest,
      java.net.http.HttpResponse.BodyHandler[String]
    ) => java.net.http.HttpResponse[String]

  /** 直连优先、可用时 2s 建连预算；整个 REST 请求共享 10s deadline。 */
  def neblinkRestSend(
    request: java.net.http.HttpRequest,
    handler: java.net.http.HttpResponse.BodyHandler[String],
    totalTimeoutMs: Long,
    idempotent: Boolean,
    clockMs: () => Long = () => System.currentTimeMillis(),
    transport: RestTransport = (client, req, bodyHandler) => client.send(req, bodyHandler),
    resolver: () => Option[ProxyEndpoint] = () => nebflow.net.ProxyResolver.production().resolve
  ): java.net.http.HttpResponse[String] =
    val stats = statsFor(neblinkDirectPolicy.name)
    val started = clockMs()
    val proxyEndpoint = resolver()
    val hasProxy = proxyEndpoint.isDefined
    stats.proxyAvailable = hasProxy
    val inCooldown = stats.directCooldownUntilMs > clockMs()
    val proxyCircuitExpired =
      stats.proxyStreak >= 2 && stats.proxyCircuitUntilMs > 0L && stats.proxyCircuitUntilMs <= clockMs()
    val probeCooldownExpired = stats.directCooldownUntilMs > 0L && stats.directCooldownUntilMs <= clockMs()
    val directBudget = if hasProxy then 2000L else 15000L
    def elapsedMs = math.max(0L, clockMs() - started)
    def remaining = math.max(0L, totalTimeoutMs - elapsedMs)
    def run(client: HttpClient, budget: Long) =
      val allowed = math.min(remaining, budget)
      if allowed <= 0 then throw new java.net.http.HttpTimeoutException("NebLink REST total deadline exceeded")
      transport(client, withTimeout(request, allowed), handler)
    def recordProxyFailure(e: Exception): Unit =
      stats.proxyFailure.incrementAndGet()
      stats.proxyStreak += 1
      if stats.proxyStreak >= 2 then
        stats.proxyCircuitUntilMs = clockMs() + 300000L
        stats.lastSwitch = s"proxy-circuit-open:${e.getClass.getSimpleName}"
      httpFacesLogger.warn(
        s"[net-layer] channel=neblink-link-client leg=proxy phase=connect error=${e.getClass.getSimpleName} elapsedMs=${elapsedMs} switched=false reason=proxy-failure"
      )
    def runProxy(allowProbe: Boolean = false, halfOpenProbe: Boolean = false): java.net.http.HttpResponse[String] =
      if remaining <= 0 then throw new java.net.http.HttpTimeoutException("NebLink REST total deadline exceeded")
      if stats.proxyStreak >= 2 && stats.proxyCircuitUntilMs > clockMs() then
        throw new java.io.IOException("NebLink REST proxy backup circuit open")
      if stats.proxyStreak >= 2 && stats.proxyCircuitUntilMs <= clockMs() && !allowProbe then
        throw new java.io.IOException("NebLink REST proxy backup circuit half-open probe pending")
      if halfOpenProbe then stats.proxyStreak = 1
      try
        val endpoint = proxyEndpoint.getOrElse(throw new java.io.IOException("NebLink REST proxy unavailable"))
        val response = run(httpClient(proxyPolicy(endpoint)), 2000L)
        stats.proxySuccess.incrementAndGet()
        stats.proxyStreak = 0
        stats.proxyCircuitUntilMs = 0L
        stats.currentLeg = "proxy"
        response
      catch
        case e: Exception =>
          recordProxyFailure(e)
          throw e
    def runDirect(): java.net.http.HttpResponse[String] =
      try
        val response = run(httpClient(neblinkDirectPolicy), directBudget)
        stats.directSuccess.incrementAndGet()
        stats.streak = 0
        if inCooldown || probeCooldownExpired then
          stats.currentLeg = "direct"
          stats.lastSwitch = "direct-probe-success"
          stats.directCooldownUntilMs = 0L
          httpFacesLogger.info(
            "[net-layer] channel=neblink-link-client switched=direct reason=probe-recovered elapsedMs=" + elapsedMs
          )
        else stats.currentLeg = "direct"
        response
      catch
        case e: Exception =>
          if connectionFailure(e) then
            stats.directFailure.incrementAndGet()
            stats.streak += 1
            if stats.streak >= 2 && hasProxy then
              httpFacesLogger.warn(
                s"[net-layer] channel=neblink-link-client leg=direct phase=connect error=${e.getClass.getSimpleName} elapsedMs=${elapsedMs} switched=true reason=direct-connect-failure"
              )
              stats.lastSwitch = s"direct-connect-failure:${e.getClass.getSimpleName}"
              stats.directCooldownUntilMs = clockMs() + 300000L
              if probeCooldownExpired then stats.lastSwitch = "direct-probe-failed-proxy-fallback"
              runProxy()
            else if (inCooldown || probeCooldownExpired) && hasProxy then
              stats.streak = 0
              stats.directCooldownUntilMs = 0L
              stats.lastSwitch = "direct-probe-failed-proxy-fallback"
              runProxy()
            else throw e
          else if idempotent && hasProxy && remaining > 0 then runProxy()
          else if !idempotent then
            throw new java.io.IOException("NebLink REST non-idempotent request failed after send; not replayed", e)
          else throw new java.io.IOException("NebLink REST request failed on direct and proxy legs", e)
    if proxyCircuitExpired && !probeCooldownExpired then runProxy(allowProbe = true, halfOpenProbe = true)
    else if probeCooldownExpired && hasProxy then
      try runDirect()
      catch case e: Exception if connectionFailure(e) => runProxy(allowProbe = true)
    else if inCooldown then
      try runDirect()
      catch case e: Exception if connectionFailure(e) && hasProxy => runProxy()
    else runDirect()

  /** NetLayer 诊断行。 */
  private[net] def resetNeblinkRestStateForSpec(): Unit =
    val s = statsFor(neblinkDirectPolicy.name)
    s.directSuccess.set(0L); s.directFailure.set(0L); s.proxySuccess.set(0L); s.proxyFailure.set(0L)
    s.streak = 0
    s.proxyStreak = 0
    s.directCooldownUntilMs = 0L
    s.proxyCircuitUntilMs = 0L
    s.currentLeg = "direct"
    s.lastSwitch = "-"

  def neblinkRestLegFact: NetLayerDiagnostics.LegFact =
    val s = statsFor(neblinkDirectPolicy.name)
    NetLayerDiagnostics.LegFact(
      policy = neblinkDirectPolicy.name,
      legs = s"direct(bypass),proxy(${if s.proxyAvailable then "available" else "unavailable"})",
      currentLeg = s.currentLeg,
      viaProxy = if s.currentLeg == "proxy" then "configured-proxy" else "-",
      fallback =
        if s.directCooldownUntilMs > System.currentTimeMillis() || s.proxyCircuitUntilMs > System.currentTimeMillis()
        then "active"
        else "idle",
      streak = s.streak + s.proxyStreak,
      directSuccess = s.directSuccess.get(),
      directFailure = s.directFailure.get(),
      proxySuccess = s.proxySuccess.get(),
      proxyFailure = s.proxyFailure.get(),
      lastSwitch = s.lastSwitch
    )

  def neblinkRestLastSwitch: String = statsFor(neblinkDirectPolicy.name).lastSwitch

  def neblinkRestSuccessCounts: (Long, Long) =
    val s = statsFor(neblinkDirectPolicy.name)
    (s.directSuccess.get(), s.proxySuccess.get())

  def neblinkRestFailureCounts: (Long, Long) =
    val s = statsFor(neblinkDirectPolicy.name)
    (s.directFailure.get(), s.proxyFailure.get())

  private def proxyFaceShape(face: HttpProxyFace): String = face match
    case HttpProxyFace.Bypass => "bypass"
    case HttpProxyFace.JdkDefault => "jdk-default"
    case HttpProxyFace.Selector(_) => "selector"
    case HttpProxyFace.JdkDefaultSelector => "jdk-default-selector"
    case HttpProxyFace.Explicit(h, p) => s"explicit($h:$p)"

  /** 各腿 LegFact 快照（阶段 4 收口：所有经 [[buildClient]] 构造的策略腿并入 [[NetLayerDiagnostics]]）。 */
  def legFacts: List[NetLayerDiagnostics.LegFact] =
    import scala.jdk.CollectionConverters.*
    registeredPolicies
      .values()
      .asScala
      .toList
      .map { p =>
        val via = p.proxyFace match
          case HttpProxyFace.Explicit(h, port) => s"$h:$port"
          case _ => "-"
        NetLayerDiagnostics.LegFact(
          policy = p.name,
          legs = s"http(${proxyFaceShape(p.proxyFace)})",
          currentLeg = "http",
          viaProxy = via,
          fallback = "idle",
          streak = 0
        )
      }
      .filterNot(_.policy == neblinkDirectPolicy.name)
      .prepended(neblinkRestLegFact)
      .sortBy(_.policy)

  /**
   * 观测缝（spec 用；原 `OutboundHttpClients.constructedClients` 语义）：本面累计
   * 构造的 JDK client 数——memoized 策略每 policy 至多 1 次。
   */
  def constructedClients: Long = constructions.get()

  /**
   * 代理形态 → builder 挂装（[[buildClient]] 与 [[bareClient]] 共用；各形语义见
   * [[HttpProxyFace]] 枚举注——JdkDefault 的「不调 `.proxy()`」即返回原 builder）。
   */
  private def applyProxyFace(b: HttpClient.Builder, face: HttpProxyFace): HttpClient.Builder =
    face match
      case HttpProxyFace.Bypass => b.proxy(java.net.ProxySelector.of(null))
      case HttpProxyFace.JdkDefault => b
      case HttpProxyFace.Selector(sel) => b.proxy(sel)
      case HttpProxyFace.JdkDefaultSelector => b.proxy(java.net.ProxySelector.getDefault())
      case HttpProxyFace.Explicit(host, port) =>
        b.proxy(java.net.ProxySelector.of(new java.net.InetSocketAddress(host, port)))

  /** 单一构造点：JDK client 的全部拨号形态从这里出（闸的层内白名单）。 */
  private[net] def buildClient(policy: HttpPolicy): HttpClient =
    constructions.incrementAndGet()
    registeredPolicies.putIfAbsent(policy.name, policy)
    val b = HttpClient.newBuilder()
    policy.version.foreach(v => b.version(v))
    policy.followRedirects.foreach(r => b.followRedirects(r))
    applyProxyFace(b, policy.proxyFace)
    b.connectTimeout(Duration.ofMillis(policy.connectTimeout.toMillis)).build()

  /**
   * JDK HttpClient 构造（每策略一实例，memoized——`OutboundHttpClients.client` 的
   * per-policy 单例语义与 NeblinkClient 的 `private val` 单例同形）。消费面（`send`）
   * 留在腿，裁定②同口径。
   */
  def httpClient(policy: HttpPolicy): HttpClient =
    httpClients.computeIfAbsent(policy, buildClient)

  /**
   * sttp 同步面（同口径：只收构造点——`HttpClientSyncBackend.usingClient` 的 client
   * 来自 [[httpClient]]，backend 每策略 memoized；NeblinkService 的 P2P `lazy val`
   * 单例语义同形）。
   */
  def sttpSync(policy: HttpPolicy): SyncBackend =
    sttpBackends.computeIfAbsent(policy, p => HttpClientSyncBackend.usingClient(httpClient(p)))

  /**
   * sttp 流式面（阶段 2 收编批，2026-12-02；设计稿 §2.2 sttpStream + 裁定②）：
   * LLM 补全腿的 fs2 流 backend 构造点进层——`HttpClientFs2Backend.usingClient` 的
   * 语法命中随本面迁入层内白名单。**每调用新建**（非 memoized）：per-attempt 传输
   * 改前就是每请求一只 client（独立 shutdownNow abort 原语，interface.scala 的 D1/D5
   * 注释钉死该形态），shared boot 期一次；腿持 [[SttpStreamGrant]] 保留全生命周期
   * （abort/close 释放纪律与 `PreFirstByteRetryBackend` 包装都留在腿）。
   *
   * 构造参数（改前两处 `newBuilder` 链逐字承接）：version 钉 HTTP/1.1（D1——对端
   * 证据未证伪前不翻转）、connectTimeout 由腿现读 `Defaults.LlmConnectTimeoutSec`
   * 传入（属性当場生效语义保留）、proxyFace 由腿 companion 装配期读数给入
   * （`Selector` 在场挂装 / `JdkDefault` 缺席不调 `.proxy`——与改前
   * `withProviderProxy` 的构造期读取逐字节一致）。dispatcher 透传给 fs2 backend。
   */
  final case class SttpStreamRequest(
    name: String,
    connectTimeout: FiniteDuration,
    proxyFace: HttpProxyFace = HttpProxyFace.JdkDefault,
    version: Option[HttpClient.Version] = Some(HttpClient.Version.HTTP_1_1),
    dispatcher: Dispatcher[IO]
  )

  /**
   * [[sttpStream]] 的产物：raw client（腿的 abort/close 原语继续用它——
   * `shutdownNow` 反射调用是 LLM 腿的 abort 纪律，不进层）＋ fs2 流 backend
   * （腿侧再包重试档案/发请求）。
   */
  final case class SttpStreamGrant(
    client: HttpClient,
    backend: StreamBackend[IO, Fs2Streams[IO]]
  )

  def sttpStream(req: SttpStreamRequest): SttpStreamGrant =
    val client = buildClient(HttpPolicy(req.name, req.connectTimeout, req.proxyFace, req.version))
    SttpStreamGrant(client, HttpClientFs2Backend.usingClient[IO](client, req.dispatcher))

  // —— 阶段 3 第一批：URLConnection 打开构造面（`URL.openConnection` 腿收编，2026-12-02）——

  /**
   * URLConnection 打开的代理形态（与 [[HttpProxyFace]] 分立：URLConnection 的直连语义
   * 是 `openConnection(Proxy)` 重载而非 Selector 构造，两者不是同一语法面）：
   *   - `System`：无参 `openConnection()`——`ProxySelector.getDefault()` 语义
   *     （部署 JVM 无 `setDefault` ⇒ 恒直连；装桩时吃桩——hotupdate/plugin/seed 的
   *     http(s) 腿与 jar:/file: 资源枚举腿的既有形态，九处）；
   *   - `NoProxy`：`openConnection(java.net.Proxy.NO_PROXY)`——显式恒直连
   *     （HealthHttp 探针既有语义：本地代理会吞 loopback 慢失败）。
   */
  enum UrlProxyFace:
    case System
    case NoProxy

  /**
   * 一次 URLConnection 打开的构造请求（策略即构造参数；消费面留腿——请求方法/头/
   * 响应码/流读取/instanceFollowRedirects 全在腿，行为逐字节保持）。
   *
   * connectTimeout/readTimeout：`Some` = 打开后随即 `setConnectTimeout` /
   * `setReadTimeout`（与改前腿内 openConnection 之后立刻设的两行调用序逐字节同）；
   * `None` = 不设（jar: 资源枚举两腿改前就没设——差异保留，不悄悄补齐）。
   */
  final case class UrlConnRequest(
    url: java.net.URL,
    connectTimeout: Option[FiniteDuration] = None,
    readTimeout: Option[FiniteDuration] = None,
    proxyFace: UrlProxyFace = UrlProxyFace.System
  )

  /**
   * 裸 JDK client（阶段 3 第一批收编面，2026-12-02）：`newBuilder().proxy(...).build()`
   * ——**不设 version / connectTimeout / followRedirects**（dropbox P2P 三处改前链上
   * 就没有这三环：死线走请求级 `.timeout(...)` 留腿、JDK 缺省 h2 偏好保留——不悄悄
   * 统一）。每调用新建（改前就是每 put/probe 一只 client，从不 close 也不共享——
   * memoize 会改连接池资源语义），构造计数并入 [[constructedClients]] 观测缝。
   */
  def bareClient(proxyFace: HttpProxyFace): HttpClient =
    constructions.incrementAndGet()
    applyProxyFace(HttpClient.newBuilder(), proxyFace).build()

  /**
   * 按策略**每调用新建**的 JDK client（阶段 3 第二批收编面，2026-12-02）：
   * [[buildClient]] 的非 memoized 形——策略即构造参数（version/followRedirects/
   * proxyFace/connectTimeout 全部显式在场），与 [[httpClient]] 的 per-policy 单例
   * 相对。承接改前「每调用一只、参数含运行期变量」的腿（FeishuChannel.rawHttpLive：
   * connectTimeout(timeoutMs)＋followRedirects(NEVER)＋无 `.proxy()`＝JdkDefault＋
   * 无 `.version()`＝JdkDefault 偏好——请求级 wire 形态留腿）。构造计数在
   * [[buildClient]] 内并入 [[constructedClients]] 观测缝。
   */
  def dialClient(policy: HttpPolicy): HttpClient =
    buildClient(policy)

  /**
   * [[UrlConnRequest]] 的层内单一打开点（闸的层内白名单：`.openConnection` 语法命中
   * 只许在 nebflow/net/）。返回未连接的 URLConnection——`connect()`/流消费时序留腿
   * （打开即设超时的调用序与改前腿内逐字节同，见 [[UrlConnRequest]]）。
   */
  def urlConnection(req: UrlConnRequest): java.net.URLConnection =
    val conn = req.proxyFace match
      case UrlProxyFace.System => req.url.openConnection()
      case UrlProxyFace.NoProxy => req.url.openConnection(java.net.Proxy.NO_PROXY)
    req.connectTimeout.foreach(d => conn.setConnectTimeout(d.toMillis.toInt))
    req.readTimeout.foreach(d => conn.setReadTimeout(d.toMillis.toInt))
    conn

  /**
   * 无参 `HttpClientSyncBackend()` 的层内承接（阶段 3 第一批：远程 MCP HTTP 传输）：
   * 每调用新建——每传输实例一只 backend，`close()` 释放纪律留腿；builder 缺省 =
   * JDK 缺省选择器、无 connectTimeout、无 version 钉定（改前无参形态逐字承接；
   * 不并入 [[constructedClients]] 计数——本面不经 [[buildClient]]）。
   */
  def sttpSyncBare(): SyncBackend = HttpClientSyncBackend()

  /**
   * [[WsConnectRequest]] 的 client 构造（spec introspection 缝：proxy / version /
   * connectTimeout 读数）。每拨号新建——relay/presence/portal 三腿改前就是一个
   * WS 连接一只 client（隧道自有生命周期），不共享。
   */
  private[net] def wsClientFor(req: WsConnectRequest): HttpClient =
    val face = req.viaProxy match
      case Some(p) => HttpProxyFace.Explicit(p.host, p.port)
      case None => HttpProxyFace.Bypass
    buildClient(HttpPolicy(s"ws-dial:${req.uri.getHost}", req.connectTimeout, face, req.version))

  /**
   * WS 拨号构造 + 发起：构造 client 与 builder 并发起 upgrade，返回
   * `CompletableFuture`——**`.get` 超时纪律留在腿**（relay 10s 死线 / presence
   * 逐拨 budget / portal 的 `IO.fromCompletableFuture` 各自保留）。
   */
  def wsConnect(req: WsConnectRequest): CompletableFuture[WebSocket] =
    val b = wsClientFor(req).newWebSocketBuilder()
    req.headers.foreach { case (k, v) => b.header(k, v); () }
    req.subprotocol.foreach(b.subprotocols(_))
    b.buildAsync(req.uri, req.listener)

  // —— 阶段 3 第三批：每调用新建的完整策略 client 与既有 client 的 WS upgrade 构造（2026-12-02）——

  /**
   * 每调用新建一只完整 [[HttpPolicy]] 的 JDK client（[[buildClient]] 直通——闸的层内
   * 白名单对腿侧公开的唯一「非 memoized」构造面）。与 [[httpClient]] 的差异：无
   * per-policy 单例缓存——BrowserCdp／PatAuth 的 object 单例字段、Stt/TtsService 的
   * 每实例字段改前就是「一处字段一只 client」，memoize 会让本不共享连接池的腿共享
   * 资源语义（不悄悄统一）。构造计数并入 [[constructedClients]] 观测缝。
   */
  def freshClient(policy: HttpPolicy): HttpClient = buildClient(policy)

  /**
   * 既有 client 上的 WS upgrade 构造（阶段 3 第三批：BrowserCdp 腿——单例 client
   * 同时承担 HTTP 发现接口与 WS upgrade，连接池语义保持；`newWebSocketBuilder` 语法
   * 命中随本面进层白名单）。headers／subprotocol 可选；`buildAsync` 发起与 `.get`
   * 超时纪律留腿（[[wsConnect]] 的「每拨号新建 client」形态不适用该腿，故分立成面）。
   */
  def wsBuilderOn(
    client: HttpClient,
    headers: List[(String, String)] = Nil,
    subprotocol: Option[String] = None
  ): WebSocket.Builder =
    val b = client.newWebSocketBuilder()
    headers.foreach { case (k, v) => b.header(k, v); () }
    subprotocol.foreach(b.subprotocols(_))
    b

end HttpFaces
