package nebflow.net

import scala.util.Try

/**
 * 代理解析（单一来源在层内）——替代 `OutboundHttpClients.scala:99` 那条
 * 「`ProxySelector.getDefault()` 恒 NO_PROXY」的死路（部署 JVM 未开
 * `java.net.useSystemProxies` ⇒ 默认选择器永远看不到 Windows 系统代理，
 * 时间线归因表·代理面死路行的实锤）。
 *
 * 解析链优先级：**显式配置 → 环境变量 HTTPS_PROXY/HTTP_PROXY → Windows 注册表
 * （ProxyEnable/ProxyServer 显式读）→ 无 ⇒ 直连**。注册表用 `reg query` 显式读取，
 * 绝不依赖 JVM 的默认选择器。TTL 缓存避免每拍拨号都打注册表；总闸
 * （`nebflow.net.proxyFallback.enabled=false`）关闭时恒直连。
 */
final case class ProxyEndpoint(host: String, port: Int)

trait ProxyResolver:
  /** `None` = 无可用代理 ⇒ 直连。有 TTL 缓存；调用方只在备腿选择时咨询。 */
  def resolve: Option[ProxyEndpoint]

object ProxyResolver:

  /** 注册表/外部源的读取缝：变量名 → 原始值。生产 = `reg query`；spec = 注入桩。 */
  type RegistryQuery = String => Option[String]

  /**
   * 显式配置键（裁定 2026-12-01 验收更名：同族现有键都带 `nebflow.` 前缀——
   * `nebflow.neblink.directConnect` / `nebflow.neblink.proxyFallback` / 本层总闸
   * `nebflow.net.proxyFallback.enabled`）。未上线，不留旧键别名。
   */
  val ConfigKey: String = "nebflow.neblink.relay.proxyUrl"

  /** 总闸（作者令「配置项可整体关闭」）。 */
  def enabled: Boolean =
    sys.props.getOrElse("nebflow.net.proxyFallback.enabled", "true").toBoolean

  /**
   * 纯解析链（spec 直测）：显式配置 → 环境变量（HTTPS_PROXY 先于 HTTP_PROXY，
   * 大小写两式都认）→ 注册表（ProxyServer 取段按目标 scheme：wss/https ⇒ `https=`
   * 段优先、ws/http ⇒ `http=` 段优先，缺则互退再退 socks=，单条目格式不受影响；
   * §2.6 收严：ProxyEnable=1 且 ProxyServer 在场才可用，缺一项 ⇒ 直连；
   * AutoConfigURL 在场＝PAC 模式 ⇒ 静态代理不可判定，备腿不可用）→ None。
   * 任何一段解析失败降级到下一段，绝不抛出。
   */
  def resolveChain(
    configUrl: Option[String],
    env: Map[String, String],
    registry: RegistryQuery,
    targetScheme: String = "wss"
  ): Option[ProxyEndpoint] =
    // 1) 显式配置
    configUrl
      .flatMap(parseProxyAuthority)
      .orElse {
        // 2) 环境变量（大写优先，小写变体兜底——跨工具惯例）
        val candidates = Seq("HTTPS_PROXY", "https_proxy", "HTTP_PROXY", "http_proxy")
        candidates.view.map(env.get).flatten.flatMap(parseProxyAuthority).headOption
      }
      .orElse {
        // 3) Windows 注册表（显式读，§2.6 收严——作者裁定 2026-12-01 23:18）：仅当
        //    ProxyEnable=1 且 ProxyServer 在场才可用；缺一项（0x0、键缺席、Server 缺席）
        //    ⇒ 直连——键缺席不等于开启，绝不猜（旧口径「ProxyServer 在场即可用」会把
        //    残留配置误当活代理，基点红证据见本支 run-01）。AutoConfigURL 在场＝PAC
        //    模式：静态代理不可判定（§2.7 不做脚本求值）⇒ 备腿不可用，走直连。
        val pacMode = registry("AutoConfigURL").exists(_.trim.nonEmpty)
        if pacMode then None
        else
          for
            enableRaw <- registry("ProxyEnable")
            if parseRegistryEnabled(enableRaw)
            serverRaw <- registry("ProxyServer")
            ep <- parseRegistryProxyServer(serverRaw, targetScheme)
          yield ep
      }

  /** 注册表 ProxyEnable 值：`0x1`/`1` = 开。 */
  private def parseRegistryEnabled(raw: String): Boolean =
    val v = Option(raw).getOrElse("").trim.toLowerCase
    v == "0x1" || v == "1"

  /**
   * 代理地址解析：`http://host:port` / `https://host:port` / bare `host:port`。
   * 缺端口 ⇒ None（代理无端口不可用，宁可直连也不猜）。
   */
  def parseProxyAuthority(s: String): Option[ProxyEndpoint] =
    Option(s).map(_.trim).filter(_.nonEmpty).flatMap { trimmed =>
      Try {
        if trimmed.startsWith("http://") || trimmed.startsWith("https://") then
          val uri = new java.net.URI(trimmed)
          for
            h <- Option(uri.getHost).filter(_.nonEmpty)
            p <- if uri.getPort > 0 then Some(uri.getPort) else None
          yield ProxyEndpoint(h, p)
        else
          trimmed.lastIndexOf(':') match
            case -1 => None
            case i =>
              val host = trimmed.substring(0, i).trim
              val port = trimmed.substring(i + 1).trim
              if host.isEmpty || !port.forall(_.isDigit) || port.isEmpty then None
              else Some(ProxyEndpoint(host, port.toInt))
      }.toOption.flatten
    }

  /**
   * 注册表 ProxyServer 值：bare `host:port` 原样解析（单条目格式行为不变）；IE 式分段
   * `ftp=…;http=…;https=…` **按目标 scheme 取段**（裁定 2026-12-01 11:05）：relay 腿是
   * wss ⇒ `https=` 段优先，没有再互退到 `http=`，最后 `socks=`。
   */
  def parseRegistryProxyServer(raw: String, targetScheme: String = "wss"): Option[ProxyEndpoint] =
    val v = Option(raw).getOrElse("").trim
    if v.isEmpty then None
    else if !v.contains('=') then parseProxyAuthority(v)
    else
      val segments = v
        .split(';')
        .map(_.trim)
        .filter(_.nonEmpty)
        .map { seg =>
          val i = seg.indexOf('=')
          if i <= 0 then ("", seg) else (seg.substring(0, i).toLowerCase, seg.substring(i + 1))
        }
        .toMap
      // 目标 scheme → 段偏好序：加密 scheme（wss/https）先 https=，明文（ws/http）先 http=。
      val preference = targetScheme.toLowerCase match
        case "wss" | "https" => Seq("https", "http", "socks")
        case _ => Seq("http", "https", "socks")
      preference.flatMap(segments.get).flatMap(parseProxyAuthority).headOption

  /**
   * 生产实例：注册表腿 = `reg query HKCU\…\Internet Settings`（只读；非 Windows
   * 跳过）。TTL 缓存默认 30s；总闸关 ⇒ 恒 None。`configUrl` 惰性求值（每次缓存
   * 过期后重读 sys props，改配置无需重启即生效）。
   *
   * 注入面（neblink-client-tuning，2026-12-01）：`configUrl` / `registryQuery` 按
   * TTL 重读语义显式注入（缺省 = 既有 sys props + 硬编码注册表查询，行为不变）；
   * spec 端到端钉「配置键 → 解析链 → TTL 重读」，显式配置在场时注册表腿不被咨询
   * （确定性：不依赖机器注册表状态）。
   */
  def production(
    ttlMs: Long = 30_000L,
    configUrl: => Option[String] = sys.props.get(ConfigKey),
    registryQuery: RegistryQuery = windowsRegistryQuery
  ): ProxyResolver = new ProxyResolver:
    private val cache = new java.util.concurrent.atomic.AtomicLong(0L)
    private val cached = new java.util.concurrent.atomic.AtomicReference[Option[ProxyEndpoint]](None)

    def resolve: Option[ProxyEndpoint] =
      if !enabled then None
      else
        val now = System.currentTimeMillis()
        val stamp = cache.get()
        if stamp != 0L && now - stamp < ttlMs then cached.get()
        else
          val fresh = resolveChain(
            configUrl,
            sys.env,
            registryQuery
          )
          // 并发刷新的良性竞态：多算一次注册表读而已（TTL 窗口内收敛）。
          cached.set(fresh)
          cache.set(now)
          fresh

  /** 只读 `reg query`；非 Windows / reg 不在 / 键不存在 ⇒ None。绝不写注册表。 */
  private val windowsRegistryQuery: RegistryQuery = key =>
    if sys.props.getOrElse("os.name", "").toLowerCase.contains("windows") then
      Try {
        val stdout = scala.collection.mutable.ListBuffer.empty[String]
        val code = scala.sys.process
          .Process(
            Seq("reg", "query", "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Internet Settings", "/v", key)
          )
          .!(scala.sys.process.ProcessLogger(line => stdout += line, _ => ()))
        if code != 0 then None
        else
          // 末行形如 `    ProxyServer    REG_SZ    127.0.0.1:7897` ⇒ 取最后一个空格分隔段。
          stdout
            .filter(_.contains("REG_SZ"))
            .lastOption
            .flatMap(_.trim.split("\\s+").lastOption)
            .filter(_.nonEmpty)
      }.toOption.flatten
    else None

end ProxyResolver
