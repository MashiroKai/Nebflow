package nebflow.net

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

end SocketFaces
