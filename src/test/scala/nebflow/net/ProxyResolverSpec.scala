package nebflow.net

import munit.FunSuite

/**
 * 代理解析链（单一来源在层内，替代 `OutboundHttpClients.scala:99` 的
 * `ProxySelector.getDefault()` 死路）的钉子：
 *   优先级 = 显式配置 → 环境变量 HTTPS_PROXY/HTTP_PROXY → Windows 注册表
 *   （ProxyEnable/ProxyServer 显式读，不依赖 JVM 默认选择器）→ 无 ⇒ 直连。
 */
class ProxyResolverSpec extends FunSuite:

  private def noRegistry: String => Option[String] = _ => None

  test("显式配置键名：nebflow.neblink.relay.proxyUrl（同族 nebflow.* 前缀，裁定 2026-12-01 11:27 验收更名）") {
    assertEquals(ProxyResolver.ConfigKey, "nebflow.neblink.relay.proxyUrl")
  }

  test("解析链优先级：显式配置 > 环境变量 > 注册表；全无 ⇒ None（直连）") {
    val config = Some("http://10.0.0.1:8080")
    val env = Map("HTTPS_PROXY" -> "http://10.0.0.2:8080")
    val registry: String => Option[String] = k => if k == "ProxyServer" then Some("10.0.0.3:8080") else None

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

  test("注册表：ProxyServer 在场即可用；显式 ProxyEnable=0x0 才拒绝；ProxyServer 取 http= 段") {
    val on: String => Option[String] =
      case "ProxyEnable"  => Some("0x1")
      case "ProxyServer"  => Some("127.0.0.1:7897")
      case _              => None
    assertEquals(
      ProxyResolver.resolveChain(None, Map.empty, on),
      Some(ProxyEndpoint("127.0.0.1", 7897)),
      "bare host:port 直取"
    )
    val withSegments: String => Option[String] =
      case "ProxyEnable"  => Some("0x1")
      case "ProxyServer"  => Some("ftp=10.0.0.9:2121;http=10.0.0.7:8080;https=10.0.0.8:8443")
      case _              => None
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
      case "ProxyEnable"  => Some("0x1")
      case "ProxyServer"  => Some("ftp=10.0.0.9:2121;http=10.0.0.7:8080")
      case _              => None
    assertEquals(
      ProxyResolver.resolveChain(None, Map.empty, noHttpsSegment),
      Some(ProxyEndpoint("10.0.0.7", 8080)),
      "无 https= 段 ⇒ 默认 wss 目标互退到 http="
    )
    val withHttpsFirst: String => Option[String] =
      case "ProxyEnable"  => Some("0x1")
      case "ProxyServer"  => Some("ftp=10.0.0.9:2121;http=10.0.0.7:8080;https=10.0.0.8:8443")
      case _              => None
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
      case "ProxyEnable"  => Some("0x0")
      case "ProxyServer"  => Some("127.0.0.1:7897")
      case _              => None
    assertEquals(
      ProxyResolver.resolveChain(None, Map.empty, disabled),
      None,
      "ProxyEnable=0x0 ⇒ 系统代理未开 ⇒ 注册表不供数"
    )
  }

  test("parseProxyAuthority：http(s):// 前缀与 bare host:port 都解析；缺端口/垃圾输入 ⇒ None") {
    assertEquals(ProxyResolver.parseProxyAuthority("http://127.0.0.1:7897"), Some(ProxyEndpoint("127.0.0.1", 7897)))
    assertEquals(ProxyResolver.parseProxyAuthority("https://proxy.corp:3128"), Some(ProxyEndpoint("proxy.corp", 3128)))
    assertEquals(ProxyResolver.parseProxyAuthority("10.0.0.1:8080"), Some(ProxyEndpoint("10.0.0.1", 8080)))
    assertEquals(ProxyResolver.parseProxyAuthority("http://noport"), None, "缺端口 ⇒ None（代理无端口不可用）")
    assertEquals(ProxyResolver.parseProxyAuthority(""), None)
    assertEquals(ProxyResolver.parseProxyAuthority("not a url ://"), None)
  }

end ProxyResolverSpec
