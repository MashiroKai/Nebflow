package nebflow.net

/**
 * TCP socket 出站构造面（统一出站网络层 · 阶段 3 第三批收编，2026-12-02）。
 *
 * 出站闸（`scripts/check-outbound-net.mjs`）的落位点：`new Socket(...)` /
 * `SSLSocketFactory` / `createSocket` 语法命中只许出现在 `nebflow/net/` 层内。
 * 独立成件（不进 [[HttpFaces]]）：HTTP/WS 面与 raw socket 面是两种语法族，且
 * 并行批（组二 MailClient 裸 socket 腿）也在层内加面——分文件追加零冲突。
 *
 * 口径（裁定②同 [[HttpFaces]]）：只收构造点——`connect` 死线与 soTimeout 由腿
 * 传参（层不读腿侧策略常量，无反向依赖）；close／流消费／请求字节构造留腿。
 */

object SocketFaces:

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
    * ＋ startHandshake；任一步失败 close plain 后原样抛）。host 与 addr 分立入参＝
    * 「判 A 连 B」的 DNS 重绑定窗口不重开；requestBytes／readHead／readBody 与
    * socket.close 消费留腿。 */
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
