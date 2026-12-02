package nebflow.net

// scalafix:off Disable
/**
 * 裸套接字出站构造面（统一出站网络层 · 阶段 3 第二批收编，2026-12-02）。
 *
 * 出站闸（`scripts/check-outbound-net.mjs`）的落位点：`SocketChannel.open` /
 * `SSLSocketFactory` / `createSocket(` / 裸 `Socket(` 的语法命中只许出现在
 * `nebflow/net/` 层内。本面承载组二两腿的裸套接字构造：
 *   - `core/daemon/DaemonService.probePort` 的端口可达性探测（[[channelConnect]]——
 *     SocketChannel 真握手渠道不可换：macOS＋JDK 23 裸 `Socket` 对 `::1` 有
 *     phantom connect（无完成握手也报成功），该腿 2026-08-24 根治注释钉死）；
 *   - `perception/MailClient` 的 IMAP／SMTP 拨号三形态（[[dial]] 隐式 TLS／明文
 *     ＋[[startTls]] STARTTLS 升级）。
 *
 * 口径（阶段 1/2/3a 同款裁定②「只收构造点」）：打开＋soTimeout/connect 超时
 * 注入进层；协议读写（IMAP greeting/transact、SMTP 会话、关闭时序）、失败折返
 * （try/catch 分类文案）留在腿。TLS 工厂＝默认信任库（改前 MailClient 腿内
 * `private lazy val tlsFactory` 逐字：`SSLContext("TLS")`＋缺省算法
 * TrustManagerFactory＋`ctx.getSocketFactory`；lazy 单例同形）。
 *
 * 阶段 3 第三批（2026-12-02）追加两构造面（与组二面独立共存）：
 *   - [[connectedSocket]]：单实例互斥探针腿（cli/SingleInstanceGuard）的无参
 *     `new Socket()` ＋ `connect(addr, timeoutMs)` 一步（失败 close 后抛＝改前
 *     finally-close 清理语义）；
 *   - [[dialJudged]]：SSRF 硬闸外链拉取腿（gateway/ExternalFetch）的「判过的地址
 *     直连＋可选 TLS 升级」构造序列原体——host 与 addr 分立入参＝「判 A 连 B」的
 *     DNS 重绑定窗口不重开（该腿**不走** [[dial]] 的 host 直拨形态：判据需要
 *     连接目标钉在已解析地址上）。
 */
object SocketFaces:

  /** MailClient.tlsFactory 的层内承接（默认信任库逐字；lazy——改前 lazy val 同形）。 */
  private lazy val tlsFactory: javax.net.ssl.SSLSocketFactory =
    val ctx = javax.net.ssl.SSLContext.getInstance("TLS")
    val tmf = javax.net.ssl.TrustManagerFactory.getInstance(
      javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm
    )
    tmf.init(null.asInstanceOf[java.security.KeyStore])
    ctx.init(null, tmf.getTrustManagers, new java.security.SecureRandom())
    ctx.getSocketFactory

  /**
   * 拨号形态（MailClient 两腿）：
   *   - [[ImplicitTls]]＝`tlsFactory.createSocket()`——SSLSocket 直建（IMAP 收件
   *     与 SMTP implicit-TLS 发件的既有形态）；
   *   - [[Plain]]＝`new Socket()`——明文直连（SMTP STARTTLS 前段既有形态）。
   */
  enum DialFace:
    case ImplicitTls
    case Plain

  /**
   * 一次裸套接字拨号的构造请求（策略即构造参数）。[[soTimeoutMs]] 在 connect
   * **之前**设——改前两腿 `createSocket/new Socket → setSoTimeout → connect`
   * 调用序逐字。
   */
  final case class DialRequest(
    host: String,
    port: Int,
    connectTimeoutMs: Int,
    soTimeoutMs: Int,
    face: DialFace = DialFace.Plain
  )

  /**
   * 裸套接字单一构造点（闸的层内白名单）：create（TLS/Plain）→ setSoTimeout →
   * connect。失败外抛（IOException 家族）——腿内 try/catch 折返语义原样
   * （连接失败读作腿自己的错误分类，不进层）。
   */
  def dial(req: DialRequest): java.net.Socket =
    val socket = req.face match
      case DialFace.ImplicitTls => tlsFactory.createSocket()
      case DialFace.Plain => new java.net.Socket()
    socket.setSoTimeout(req.soTimeoutMs)
    socket.connect(new java.net.InetSocketAddress(req.host, req.port), req.connectTimeoutMs)
    socket

  /**
   * SMTP STARTTLS 明文升级（MailClient 改前 :706 逐字）：既有明文 socket 升级为
   * SSLSocket（`createSocket(base, host, port, autoClose=true)`——host/port 用于
   * 证书校验与会话标识）＋重设 soTimeout。腿持返回值替换原 socket 引用
   * （改前 `socket = ssl` 变量重绑同形）；升级失败外抛留腿折返。
   */
  def startTls(base: java.net.Socket, host: String, port: Int, soTimeoutMs: Int): javax.net.ssl.SSLSocket =
    val ssl = tlsFactory.createSocket(base, host, port, true).asInstanceOf[javax.net.ssl.SSLSocket]
    ssl.setSoTimeout(soTimeoutMs)
    ssl

  /**
   * 端口可达性探测（DaemonService.probePort 的 tryConnect 逐字）：SocketChannel
   * open→connect(timeout)→close，任何异常（含拒绝/超时）读 `false`。
   * **渠道不可换**：SocketChannel 做真握手，裸 `Socket` 在 macOS＋JDK 23 对
   * `::1` 有 phantom connect（无完成握手也报成功）——2026-08-24 根治注释钉死。
   */
  def channelConnect(host: String, port: Int, timeoutMs: Int): Boolean =
    val channel = java.nio.channels.SocketChannel.open()
    try
      channel.socket().connect(new java.net.InetSocketAddress(host, port), timeoutMs)
      true
    catch case _: Exception => false
    finally
      try channel.close()
      catch case _: Exception => ()

  // —— 阶段 3 第三批追加：判过地址直连＋可选 TLS 升级（ExternalFetch 腿）与探针一步连接 ——
  // 与 [[dial]] 的分工：dial 以 host 直拨（DNS 在 connect 内解析）；本两面的连接
  // 目标由腿侧判据先解析后传入（addr 即「判过的那一个」）。

  /** 已连接的 TCP socket（单实例互斥探针腿，阶段 3 第三批）：无参 `new Socket()` ＋
    * `connect(addr, timeoutMs)` 一步进层；connect 失败时 close 后原样抛（改前
    * finally-close 清理语义逐字保持）；close 纪律留腿。 */
  def connectedSocket(addr: java.net.InetSocketAddress, connectTimeoutMs: Int): java.net.Socket =
    val s = new java.net.Socket()
    try s.connect(addr, connectTimeoutMs)
    catch
      case e: Throwable =>
        try s.close()
        catch case _: Throwable => ()
        throw e
    s

  /** 「判过的地址直连＋可选 TLS 升级」拨号构造（SSRF 硬闸外链拉取腿，阶段 3 第三批：
    * 原 openSocket 体逐字进层——plain connect＋soTimeout；https 时
    * `createSocket(plain, host, port, true)`（peerHost＝域名 ⇒ SNI 与证书校验按域名、
    * 连接目标钉在判过的地址）＋ endpointIdentificationAlgorithm="HTTPS" ＋ SNI 挂装
    * ＋ startHandshake；任一步失败 close plain 后原样抛）。TLS 工厂＝默认
    * SSLSocketFactory（改前 `SSLSocketFactory.getDefault` 逐字——与 [[tlsFactory]]
    * 的自建 SSLContext 形分立，各自承接各自腿的改前形态，不悄悄统一）。
    * requestBytes／readHead／readBody 与 socket.close 消费留腿。 */
  def dialJudged(
    scheme: String,
    host: String,
    addr: java.net.InetAddress,
    port: Int,
    connectTimeoutMs: Int,
    readTimeoutMs: Int
  ): java.net.Socket =
    val plain = new java.net.Socket()
    try
      plain.connect(new java.net.InetSocketAddress(addr, port), connectTimeoutMs)
      plain.setSoTimeout(readTimeoutMs)
      if scheme == "https" then
        // `createSocket(plain, host, port, true)`：peerHost = 域名 ⇒ SNI 与证书校验
        // 都按域名走，只有**连接目标**被钉在判过的地址上。
        val factory = javax.net.ssl.SSLSocketFactory.getDefault.asInstanceOf[javax.net.ssl.SSLSocketFactory]
        val ssl = factory.createSocket(plain, host, port, true).asInstanceOf[javax.net.ssl.SSLSocket]
        val params = ssl.getSSLParameters
        params.setEndpointIdentificationAlgorithm("HTTPS")
        try params.setServerNames(java.util.List.of(new javax.net.ssl.SNIHostName(host)))
        catch case _: Throwable => () // 非 ASCII 域名等：SNI 缺席不削弱证书校验
        ssl.setSSLParameters(params)
        ssl.startHandshake()
        ssl
      else plain
    catch
      case e: Throwable =>
        try plain.close()
        catch case _: Throwable => ()
        throw e

end SocketFaces
