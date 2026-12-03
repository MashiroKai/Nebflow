package nebflow.net

import munit.FunSuite

/**
 * 代理解析链（单一来源在层内，替代 `OutboundHttpClients.scala:99` 的
 * `ProxySelector.getDefault()` 死路）的钉子：
 *   优先级 = 显式配置 → 环境变量 HTTPS_PROXY/HTTP_PROXY → Windows 注册表
 *   （ProxyEnable/ProxyServer 显式读，不依赖 JVM 默认选择器）→ 无 ⇒ 直连。
 */
class ProxyResolverSpec extends FunSuite:

  private lazy val proxyPort: Int = scala.util.Using.resource(new java.net.ServerSocket(0))(_.getLocalPort)
  private def noRegistry: String => Option[String] = _ => None

  test("显式配置键名：nebflow.neblink.relay.proxyUrl（同族 nebflow.* 前缀，裁定 2026-12-01 11:27 验收更名）") {
    assertEquals(ProxyResolver.ConfigKey, "nebflow.neblink.relay.proxyUrl")
  }

  test("解析链优先级：显式配置 > 环境变量 > 注册表；全无 ⇒ None（直连）") {
    val config = Some("http://10.0.0.1:8080")
    val env = Map("HTTPS_PROXY" -> "http://10.0.0.2:8080")
    // §2.6 收严后注册表腿要求 ProxyEnable=1 且 ProxyServer 在场（缺席 ⇒ 直连）。
    val registry: String => Option[String] =
      case "ProxyEnable" => Some("0x1")
      case "ProxyServer" => Some("10.0.0.3:8080")
      case _ => None

    assertEquals(
      ProxyResolver.resolveChain(config, env, registry),
      Some(ProxyEndpoint("10.0.0.1", 8080)),
      "显式配置最优先"
    )
    assertEquals(
      ProxyResolver.resolveChain(None, env, registry),
      Some(ProxyEndpoint("10.0.0.2", 8080)),
      "无配置 ⇒ 环境变量"
    )
    assertEquals(
      ProxyResolver.resolveChain(None, Map.empty, registry),
      Some(ProxyEndpoint("10.0.0.3", 8080)),
      "无配置无环境变量 ⇒ 注册表"
    )
    assertEquals(
      ProxyResolver.resolveChain(None, Map.empty, noRegistry),
      None,
      "全无 ⇒ 直连"
    )
  }

  test("环境变量大小写两式都认；HTTPS_PROXY 先于 HTTP_PROXY") {
    assertEquals(
      ProxyResolver.resolveChain(None, Map("https_proxy" -> "http://10.1.1.1:1080"), noRegistry),
      Some(ProxyEndpoint("10.1.1.1", 1080)),
      "小写变体同样合法（跨工具惯例）"
    )
    assertEquals(
      ProxyResolver.resolveChain(
        None,
        Map("HTTPS_PROXY" -> "http://10.1.1.2:1080", "http_proxy" -> "http://10.1.1.3:1080"),
        noRegistry
      ),
      Some(ProxyEndpoint("10.1.1.2", 1080)),
      "HTTPS 先于 HTTP"
    )
    assertEquals(
      ProxyResolver.resolveChain(None, Map("HTTP_PROXY" -> "http://10.1.1.3:1080"), noRegistry),
      Some(ProxyEndpoint("10.1.1.3", 1080)),
      "只有 HTTP_PROXY 时用它"
    )
  }

  test("注册表（§2.6 收严）：ProxyEnable=1 且 ProxyServer 在场才可用；0x0 拒绝；ProxyServer 取 http= 段") {
    val on: String => Option[String] =
      case "ProxyEnable" => Some("0x1")
      case "ProxyServer" => Some(s"127.0.0.1:$proxyPort")
      case _ => None
    assertEquals(
      ProxyResolver.resolveChain(None, Map.empty, on),
      Some(ProxyEndpoint("127.0.0.1", proxyPort)),
      "bare host:port 直取"
    )
    val withSegments: String => Option[String] =
      case "ProxyEnable" => Some("0x1")
      case "ProxyServer" => Some("ftp=10.0.0.9:2121;http=10.0.0.7:8080;https=10.0.0.8:8443")
      case _ => None
    assertEquals(
      ProxyResolver.resolveChain(None, Map.empty, withSegments),
      Some(ProxyEndpoint("10.0.0.8", 8443)),
      "relay 腿是 wss ⇒ https= 段优先（裁定 2026-12-01 11:05）"
    )
    assertEquals(
      ProxyResolver.resolveChain(None, Map.empty, withSegments, targetScheme = "ws"),
      Some(ProxyEndpoint("10.0.0.7", 8080)),
      "明文 ws 目标 ⇒ http= 段优先"
    )
    val noHttpsSegment: String => Option[String] =
      case "ProxyEnable" => Some("0x1")
      case "ProxyServer" => Some("ftp=10.0.0.9:2121;http=10.0.0.7:8080")
      case _ => None
    assertEquals(
      ProxyResolver.resolveChain(None, Map.empty, noHttpsSegment),
      Some(ProxyEndpoint("10.0.0.7", 8080)),
      "无 https= 段 ⇒ 默认 wss 目标互退到 http="
    )
    val withHttpsFirst: String => Option[String] =
      case "ProxyEnable" => Some("0x1")
      case "ProxyServer" => Some("ftp=10.0.0.9:2121;http=10.0.0.7:8080;https=10.0.0.8:8443")
      case _ => None
    assertEquals(
      ProxyResolver.resolveChain(None, Map.empty, withHttpsFirst),
      Some(ProxyEndpoint("10.0.0.8", 8443)),
      "relay 腿是 wss ⇒ https= 段优先（裁定 2026-12-01 11:05）"
    )
    assertEquals(
      ProxyResolver.resolveChain(None, Map.empty, withHttpsFirst, targetScheme = "ws"),
      Some(ProxyEndpoint("10.0.0.7", 8080)),
      "明文 ws 目标 ⇒ http= 段优先"
    )
    val disabled: String => Option[String] =
      case "ProxyEnable" => Some("0x0")
      case "ProxyServer" => Some(s"127.0.0.1:$proxyPort")
      case _ => None
    assertEquals(
      ProxyResolver.resolveChain(None, Map.empty, disabled),
      None,
      "ProxyEnable=0x0 ⇒ 系统代理未开 ⇒ 注册表不供数"
    )
  }

  test("parseProxyAuthority：http(s):// 前缀与 bare host:port 都解析；缺端口/垃圾输入 ⇒ None") {
    assertEquals(
      ProxyResolver.parseProxyAuthority(s"http://127.0.0.1:$proxyPort"),
      Some(ProxyEndpoint("127.0.0.1", proxyPort))
    )
    assertEquals(ProxyResolver.parseProxyAuthority("https://proxy.corp:3128"), Some(ProxyEndpoint("proxy.corp", 3128)))
    assertEquals(ProxyResolver.parseProxyAuthority("10.0.0.1:8080"), Some(ProxyEndpoint("10.0.0.1", 8080)))
    assertEquals(ProxyResolver.parseProxyAuthority("http://noport"), None, "缺端口 ⇒ None（代理无端口不可用）")
    assertEquals(ProxyResolver.parseProxyAuthority(""), None)
    assertEquals(ProxyResolver.parseProxyAuthority("not a url ://"), None)
  }

  // ===== §2.6 收严（net-layer-followups；作者裁定 2026-12-01 23:18：缺一项即不可用） =====

  test("§2.6 收严：ProxyEnable 键缺席＋ProxyServer 在场 ⇒ 直连（旧宽松口径会误用残留配置——本支红转绿的收严点）") {
    val staleResidue: String => Option[String] =
      case "ProxyServer" => Some(s"127.0.0.1:$proxyPort") // ProxyEnable 缺席：老工具残留的常见台账
      case _ => None
    assertEquals(
      ProxyResolver.resolveChain(None, Map.empty, staleResidue),
      None,
      "开关键缺席 ⇒ 系统代理可用性不明 ⇒ 不猜，直连"
    )
  }

  test("§2.6 收严：ProxyServer 缺席（ProxyEnable=0x1 在场）⇒ 直连") {
    val noServer: String => Option[String] =
      case "ProxyEnable" => Some("0x1")
      case _ => None
    assertEquals(
      ProxyResolver.resolveChain(None, Map.empty, noServer),
      None,
      "开关开了但没有服务器地址 ⇒ 直连"
    )
  }

  test("§2.6 收严：AutoConfigURL 在场＝PAC 模式 ⇒ 备腿不可用（§2.7 不做脚本求值；enable+server 全在场也一样）") {
    val pac: String => Option[String] =
      case "AutoConfigURL" => Some("http://wpad/wpad.dat")
      case "ProxyEnable" => Some("0x1")
      case "ProxyServer" => Some(s"127.0.0.1:$proxyPort")
      case _ => None
    assertEquals(
      ProxyResolver.resolveChain(None, Map.empty, pac),
      None,
      "PAC 模式静态代理不可判定 ⇒ 不猜，直连（如实上报落在诊断面，不在解析链）"
    )
  }

  test("§2.6 正控：ProxyEnable=0x1（十六进制/十进制两式）＋ProxyServer 在场 ⇒ 可用") {
    val hexOn: String => Option[String] =
      case "ProxyEnable" => Some("0x1")
      case "ProxyServer" => Some("10.9.9.9:3128")
      case _ => None
    assertEquals(ProxyResolver.resolveChain(None, Map.empty, hexOn), Some(ProxyEndpoint("10.9.9.9", 3128)))
    val decOn: String => Option[String] =
      case "ProxyEnable" => Some("1")
      case "ProxyServer" => Some("10.9.9.9:3128")
      case _ => None
    assertEquals(
      ProxyResolver.resolveChain(None, Map.empty, decOn),
      Some(ProxyEndpoint("10.9.9.9", 3128)),
      "十进制 1 同样认定开启"
    )
  }

  // ===== 生产解析器的显式配置注入面（neblink-client-tuning，2026-12-01） =====

  test("生产解析器：configUrl 注入即生效；TTL 过期后重读注入值（改配置无需重启；显式配置在场时注册表腿不被咨询）") {
    val reg: String => Option[String] = _ => None
    val regInvocations = new java.util.concurrent.atomic.AtomicInteger(0)
    var injected: Option[String] = Some("192.0.2.1:9") // 不可路由地址（对照纪律：只碰不可路由地址）
    val resolver = ProxyResolver.production(
      ttlMs = 50L,
      configUrl = injected,
      registryQuery = k =>
        regInvocations.incrementAndGet()
        reg(k)
    )
    assertEquals(
      resolver.resolve,
      Some(ProxyEndpoint("192.0.2.1", 9)),
      "显式配置键注入即生效（bare host:port 解析为端点）"
    )
    assertEquals(regInvocations.get, 0, "显式配置在场 ⇒ 解析链短路，注册表腿零咨询（确定性：不依赖机器注册表状态）")
    java.util.concurrent.locks.LockSupport.parkNanos(80_000_000L) // TTL(50ms) 过期
    injected = Some(s"127.0.0.1:$proxyPort")
    assertEquals(
      resolver.resolve,
      Some(ProxyEndpoint("127.0.0.1", proxyPort)),
      "TTL 过期后重读注入面：配置更换即生效（改配置无需重启）"
    )
    assertEquals(regInvocations.get, 0, "重读后显式配置仍在场 ⇒ 注册表腿依旧零咨询")
  }

end ProxyResolverSpec
