package nebflow.net

import sttp.client4.SyncBackend
import sttp.client4.httpclient.HttpClientSyncBackend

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
 * `OutboundHttpClients` 工厂（该 object 整体退役——`:99` 的「恒 NO_PROXY」探测与
 * `:107` 直连臂选择器随状态机出口一并退役：部署 JVM 无 `ProxySelector.setDefault`
 * 且未开 `useSystemProxies` ⇒ 默认选择器恒 NO_PROXY，旧直连臂的生产行为就是恒直连）。
 *
 * 口径（设计稿 §2.2/§五 + 裁定②）：**只收构造点**——消费面（`send`／`buildAsync`
 * 之后的 `.get` 超时纪律）留在腿；策略即构造参数（[[HttpPolicy]]），行为逐字节保持。
 * 本面是纯构造逻辑（无装配状态），object 形态；设计稿 §2.2 的 trait `http`/`sttp`
 * 成员形态在阶段 2（LLM 腿引入活回退案例）时升级。
 */

/** HTTP 出站面的代理形态：
  *   - [[Bypass]]：`ProxySelector.of(null)`——P2P/LAN/回环禁代理语义（行为=恒直连）；
  *   - [[JdkDefault]]：builder 不调 `.proxy()`——尊重 `http(s).proxyHost` /
  *     `useSystemProxies` 系统属性（provider 探测腿 SystemProxy10s 的既有语义承接）；
  *   - [[Explicit]]：`ProxySelector.of(InetSocketAddress)`——备腿显式代理
  *     （stream 面已解析地址的拨号面）。 */
enum HttpProxyFace:
  case Bypass
  case JdkDefault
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
  version: Option[HttpClient.Version] = Some(HttpClient.Version.HTTP_1_1)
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

  /** `OutboundHttpClients.Policy.SystemProxy10s` 的层内承接：HTTP/1.1 + JDK 缺省
    * 代理选择器 + 10s（provider 探测腿语义逐字节保持）。 */
  val outboundSystemProxy10s: HttpPolicy =
    HttpPolicy("outbound-system-proxy-10s", 10.seconds, HttpProxyFace.JdkDefault)

  private val httpClients = new ConcurrentHashMap[HttpPolicy, HttpClient]()
  private val sttpBackends = new ConcurrentHashMap[HttpPolicy, SyncBackend]()
  private val constructions = new AtomicLong(0L)

  /** 观测缝（spec 用；原 `OutboundHttpClients.constructedClients` 语义）：本面累计
    * 构造的 JDK client 数——memoized 策略每 policy 至多 1 次。 */
  def constructedClients: Long = constructions.get()

  /** 单一构造点：JDK client 的全部拨号形态从这里出（闸的层内白名单）。 */
  private[net] def buildClient(policy: HttpPolicy): HttpClient =
    constructions.incrementAndGet()
    val b = HttpClient.newBuilder()
    policy.version.foreach(v => b.version(v))
    policy.proxyFace match
      case HttpProxyFace.Bypass               => b.proxy(java.net.ProxySelector.of(null))
      case HttpProxyFace.JdkDefault           => () // builder 缺省选择器（尊重系统属性）
      case HttpProxyFace.Explicit(host, port) =>
        b.proxy(java.net.ProxySelector.of(new java.net.InetSocketAddress(host, port)))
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

  /** [[WsConnectRequest]] 的 client 构造（spec introspection 缝：proxy / version /
    * connectTimeout 读数）。每拨号新建——relay/presence/portal 三腿改前就是一个
    * WS 连接一只 client（隧道自有生命周期），不共享。 */
  private[net] def wsClientFor(req: WsConnectRequest): HttpClient =
    val face = req.viaProxy match
      case Some(p) => HttpProxyFace.Explicit(p.host, p.port)
      case None    => HttpProxyFace.Bypass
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

end HttpFaces
