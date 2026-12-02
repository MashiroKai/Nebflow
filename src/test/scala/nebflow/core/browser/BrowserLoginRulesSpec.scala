package nebflow.core.browser

import munit.FunSuite

import java.nio.file.{Files, Path}

/*
 * BU P1 · login-rules 接 daemon 契约（权威依据：vault 审计文档主线二 P1「会话健康探针：
 * 任务起跑先探页面状态（守卫/有密码框/有验证码，读数已有）；判定需登录即转人在环登录
 * （login.mjs 已有），登录回执后放行任务」；现状审计 §五#5 验证方法「登录墙任务自动转
 * 登录回执放行」）。
 *
 * 钉死（判据体系与 seed lib.mjs 同形同优先序；不跑真实登录、不读真实密钥）：
 *  1. 规则装载：<config>/login-rules.json 的 {rules:[{name?,hostPattern,successUrl?,successSelector?}]}；
 *     缺文件/坏 JSON → 空（seed catch→[] 同口径）；hostPattern 非法正则的条目丢弃、其余保留。
 *  2. 按主机匹配：URL host 对 hostPattern 正则，第一条命中即用（seed 同序）；坏 URL → None。
 *  3. 判据优先序：显式旗标 > 按站规则 > 启发式；显式 success_url 非法正则 → 显式报错。
 *  4. 判据求值：url 正则命中即成；否则 selector 在场读数；都未设 → 启发式 state==OK
 *     （ANTIBOT/CAPTCHA/LOGIN 天然非 OK，blocked 不放行）。
 *  5. 注册面：browser_login 进 TOOL_MAP/白名单，要求可信执行身份；动词面十一名。
 */
class BrowserLoginRulesSpec extends FunSuite:

  private def withConfig(content: String): Path =
    val dir = Files.createTempDirectory("bu-login-config")
    if content != null then
      Files.createDirectories(dir)
      Files.writeString(dir.resolve("login-rules.json"), content)
    dir

  private val goodConfig =
    """{"rules":[
      |{"name":"sep","hostPattern":"sep\\.example\\.com","successUrl":"https://sep\\.example\\.com/home"},
      |{"hostPattern":"example\\.org","successSelector":"#logout"}""".stripMargin + "]}"

  // ── 1. 装载 ────────────────────────────────────────────────────────

  test("规则装载：合法文件解析；缺文件/坏 JSON → 空；坏 hostPattern 条目丢弃其余保留") {
    val dir = withConfig(goodConfig)
    val rules = BrowserLoginRules.loadRules(dir)
    assertEquals(rules.size, 2)
    assertEquals(rules(0).name, Some("sep"))
    assertEquals(rules(0).successSelector, None)
    assertEquals(rules(1).successSelector, Some("#logout"))
    assertEquals(BrowserLoginRules.loadRules(dir.getParent), Nil, "缺文件 → 空")
    val bad = withConfig("{\"rules\":[not json}")
    assertEquals(BrowserLoginRules.loadRules(bad), Nil, "坏 JSON → 空")
    val mixed = withConfig(
      """{"rules":[{"hostPattern":"("},{"hostPattern":"ok\\.example","successUrl":"https://ok/"}]}"""
    )
    val kept = BrowserLoginRules.loadRules(mixed)
    assertEquals(kept.size, 1, "坏正则条目丢弃")
    assertEquals(kept(0).hostPattern, "ok\\.example")
  }

  // ── 2. 按主机匹配 ──────────────────────────────────────────────────

  test("按主机匹配：第一条命中即用；不匹配与坏 URL → None") {
    val dir = withConfig(goodConfig)
    val rules = BrowserLoginRules.loadRules(dir)
    assertEquals(
      BrowserLoginRules.matchRule("https://sep.example.com/login?next=/x", rules).map(_.name),
      Some(Some("sep"))
    )
    assertEquals(
      BrowserLoginRules.matchRule("https://example.org/page", rules).map(_.successSelector),
      Some(Some("#logout"))
    )
    assertEquals(BrowserLoginRules.matchRule("https://other.example/path", rules), None)
    assertEquals(BrowserLoginRules.matchRule("not a url", rules), None)
  }

  // ── 3. 优先序 ──────────────────────────────────────────────────────

  test("判据优先序：显式 > 规则 > 启发式；显式坏正则显式报错") {
    val dir = withConfig(goodConfig)
    val rules = BrowserLoginRules.loadRules(dir)
    val c1 = BrowserLoginRules
      .criteriaFor(
        "https://sep.example.com/login",
        Some("https://x/home"),
        Some("#ok"),
        rules
      )
      .toOption
      .get
    assertEquals(c1.source, "explicit")
    val c2 = BrowserLoginRules.criteriaFor("https://sep.example.com/login", None, None, rules).toOption.get
    assert(c2.source.startsWith("login-rules.json:"), c2.source)
    assertEquals(c2.successUrl.map(_.toString), Some("https://sep\\.example\\.com/home"))
    val c3 = BrowserLoginRules.criteriaFor("https://nowhere.example/a", None, None, rules).toOption.get
    assertEquals(c3.source, "heuristic")
    assert(c3.successUrl.isEmpty && c3.successSelector.isEmpty)
    assert(BrowserLoginRules.criteriaFor("https://a/b", Some("("), None, rules).isLeft)
  }

  // ── 4. 判据求值 ────────────────────────────────────────────────────

  test("判据求值：url 正则命中即成；否则 selector 在场；启发式仅 state==OK") {
    val c = BrowserLoginRules.Criteria("explicit", Some("https://x/home".r), Some("#logout"))
    assert(BrowserLoginRules.met(c, BrowserLoginRules.LoginProbe("https://x/home?a=1", "LOGIN", None)), "url 命中即成")
    assert(
      BrowserLoginRules.met(c, BrowserLoginRules.LoginProbe("https://x/login", "LOGIN", Some(true))),
      "selector 在场即成"
    )
    assert(!BrowserLoginRules.met(c, BrowserLoginRules.LoginProbe("https://x/login", "LOGIN", Some(false))))
    val h = BrowserLoginRules.Criteria("heuristic", None, None)
    assert(BrowserLoginRules.met(h, BrowserLoginRules.LoginProbe("https://x/a", "OK", None)))
    assert(!BrowserLoginRules.met(h, BrowserLoginRules.LoginProbe("https://x/a", "LOGIN", None)))
    assert(!BrowserLoginRules.met(h, BrowserLoginRules.LoginProbe("https://x/a", "ANTIBOT", None)))
  }

  // ── 5. 注册面 ──────────────────────────────────────────────────────

  test("注册面：browser_login 进 TOOL_MAP/白名单，可信身份；动词面十六名") {
    import nebflow.core.tools.*
    val n = BrowserLoginTool.Name
    assert(ToolRegistry.TOOL_MAP.contains(n))
    assert(ToolRegistry.TOOL_MAP(n).requiresTrustedExecutionIdentity)
    assert(ToolRegistry.ALL_TOOLS.exists(_.name == n))
    assert(nebflow.core.plugin.PluginRegistry.EngineToolWhitelist.contains(n))
    assert(BrowserVerbNames.All.size == 16)
    val schema = ToolRegistry.TOOL_MAP(n).inputSchema
    assert(schema("properties").flatMap(_.asObject).exists(p => p.contains("wait_ms") && p.contains("success_url")))
  }

end BrowserLoginRulesSpec
