package nebflow.core.plugin

import munit.FunSuite
import nebflow.core.DynamicToolLoadConfig
import nebflow.shared.{Defaults, McpServerConfig, PathUtil}

import java.nio.file.Files

/**
 * dynload-layer2 阶段 2（agent 自选插件挂载：账本/守门/查询/尾部上下文/system
 * prefix 稳定）判据——作者 08:27 终版令：动态加载的单位是**插件**。
 *
 * 负控口径（两步红法）：`SessionPluginMounts`、`Defaults.DynamicPluginLoadRule`、
 * `DynamicToolLoadConfig.Snapshot.agentLoad` 在本批基点 `2ce1d21de` 上**不存在**
 * ——同一断言在基点上编译期红（符号缺失）。本 spec 全绿 = 阶段 2 纯函数面成立；
 * 红 = 账本幂等/守门不放宽/查询面/尾部上下文/system prefix 稳定判据被改坏。
 *
 * 隔离口径：账本是进程内全局可变态——每个用例用**独立 sessionId**，结束
 * `closeSession` 归零，互不串扰；派发许可面走临时数据根的 `plugins.dispatch`
 * 热读（真实读路径，不 mock）。
 */
class SessionPluginMountsSpec extends FunSuite:

  private def withTempDataRoot[A](body: => A): A =
    val temp = Files.createTempDirectory("dynload-mount-spec")
    val prev = PathUtil.dataRoot
    PathUtil.setDataRoot(os.Path(temp.toString))
    try body
    finally
      PathUtil.setDataRoot(prev)
      ()

  private def pdef(
    name: String,
    trust: PluginRegistry.TrustStatus = PluginRegistry.TrustStatus.Trusted(approvedAt = 0L, digest = "d"),
    engineTools: List[String] = Nil,
    mcpServers: Map[String, McpServerConfig] = Map.empty,
    skills: List[PluginRegistry.PluginSkill] = Nil,
    toolsExtension: List[String] = Nil
  ): PluginRegistry.PluginDef =
    PluginRegistry.PluginDef(
      name = name,
      version = "1.0.0",
      description = s"desc-$name",
      author = "spec",
      skills = skills,
      mcpServers = mcpServers,
      toolsExtension = toolsExtension,
      digest = "digest",
      fileCount = 1,
      warnings = Nil,
      trust = trust,
      dir = s"/plugins/$name",
      engineTools = engineTools
    )

  private val trusted: PluginRegistry.TrustStatus =
    PluginRegistry.TrustStatus.Trusted(approvedAt = 0L, digest = "d")

  private val blocked: PluginRegistry.TrustStatus =
    PluginRegistry.TrustStatus.Blocked(at = 0L, by = "spec", reason = "spec-blocked")

  // ── R1/R2：账本幂等单调（只增不减、重复记录零变更、会话终态清理）──────────

  test("record: 新名 = Mounted（插入序单调），同名重记 = AlreadyMounted 且返回**原记录**零变更"):
    val sid = "sess-spec-r1"
    val p = pdef("alpha", engineTools = List("browser_open"))
    try
      assertEquals(SessionPluginMounts.mounted(sid), Nil, "初始账本空")
      val rec = SessionPluginMounts.recordFrom(sid, p, List(s"plugin_alpha_engine"))
      SessionPluginMounts.record(rec) match
        case _: SessionPluginMounts.Mounted => ()
        case other => fail(s"首次记账必须是 Mounted，得 $other")
      assertEquals(SessionPluginMounts.mounted(sid).map(_.pluginName), List("alpha"))
      // 同名重记（哪怕 serverIds 不同——幂等以插件名为键）：AlreadyMounted + 原记录原样
      val rec2 = SessionPluginMounts.recordFrom(sid, p, List(s"plugin_alpha_engine", "plugin_alpha_mcp1"))
      SessionPluginMounts.record(rec2) match
        case am: SessionPluginMounts.AlreadyMounted =>
          assertEquals(am.record, rec, "幂等命中必须返回既有原记录（不是新记录）")
        case other => fail(s"重复记账必须是 AlreadyMounted，得 $other")
      assertEquals(SessionPluginMounts.mounted(sid).length, 1, "账本零变更（R2）")
      assertEquals(SessionPluginMounts.mounted(sid).head.serverIds, List("plugin_alpha_engine"), "原记录的 serverIds 未被覆盖")
      // 第二个插件：追加到尾（插入序 = 单调序）
      val pB = pdef("beta")
      SessionPluginMounts.record(SessionPluginMounts.recordFrom(sid, pB, Nil))
      assertEquals(SessionPluginMounts.mounted(sid).map(_.pluginName), List("alpha", "beta"), "单调递增序")
    finally SessionPluginMounts.closeSession(sid)

  test("closeSession: 会话终态清理（重启后账本清空=可重挂的进程内形态）"):
    val sid = "sess-spec-close"
    val p = pdef("gamma")
    SessionPluginMounts.record(SessionPluginMounts.recordFrom(sid, p, Nil))
    assert(SessionPluginMounts.mountedPluginNames(sid).contains("gamma"))
    SessionPluginMounts.closeSession(sid)
    assertEquals(SessionPluginMounts.mounted(sid), Nil, "closeSession 清空该会话账本")
    assertEquals(SessionPluginMounts.mountedPluginNames(sid), Set.empty)

  test("serverIdsFor/builtinToolsFor: 装配消费面——None 恒空；Some 汇总去重"):
    val sid = "sess-spec-consume"
    val pA = pdef("alpha", engineTools = List("browser_open"), toolsExtension = List("WebFetch", "NotWhitelisted"))
    try
      assertEquals(SessionPluginMounts.serverIdsFor(None), Nil, "无会话恒空")
      assertEquals(SessionPluginMounts.builtinToolsFor(None), Nil, "无会话恒空")
      val rec = SessionPluginMounts.recordFrom(sid, pA, List("plugin_alpha_engine", "plugin_alpha_m1"))
      SessionPluginMounts.record(rec)
      assertEquals(SessionPluginMounts.serverIdsFor(Some(sid)), List("plugin_alpha_engine", "plugin_alpha_m1"))
      // recordFrom 过白名单：builtinTools 只留 Whitelist 内名字（纵深防御同装配点）
      assertEquals(rec.builtinTools, List("WebFetch"), "toolsExtension 越白名单名被丢弃")
      assertEquals(SessionPluginMounts.builtinToolsFor(Some(sid)), List("WebFetch"))
    finally SessionPluginMounts.closeSession(sid)

  // ── 守门链（改令第 2 条：既有许可口径不放宽，显式失败）──────────────────

  test("guard: 开关关 ⇒ 拒（全关=逐字节回现行）"):
    val p = pdef("alpha")
    SessionPluginMounts.guard(Right(p), agentLoadOn = false) match
      case Left(err) => assert(err.contains("disabled"), s"拒绝原因应点名开关：$err")
      case Right(_) => fail("开关关必须拒绝")

  test("guard: 未安装（resolve Left）⇒ 拒；未受信 ⇒ 拒（在位即信任的反面=封禁面）"):
    withTempDataRoot {
      val p = pdef("alpha")
      SessionPluginMounts.guard(Left("not installed"), agentLoadOn = true) match
        case Left(_) => () // 原样透传（消息来自 resolve 面）
        case Right(_) => fail("未安装必须拒绝")
      val blockedP = pdef("alpha", trust = blocked)
      SessionPluginMounts.guard(Right(blockedP), agentLoadOn = true) match
        case Left(err) => assert(err.contains("not trusted"), s"拒绝原因应点名信任面：$err")
        case Right(_) => fail("未受信必须拒绝")
      // 对照：受信 + 无 dispatch 表（默认许可）⇒ 放行
      assert(SessionPluginMounts.guard(Right(p), agentLoadOn = true).isRight, "受信且派发许可内 ⇒ 放行")
    }

  test("guard: 派发许可外（plugins.dispatch authorEnabled=false）⇒ 拒——agent 挂载不放宽项目侧许可"):
    withTempDataRoot {
      val cfgPath = PathUtil.configJsonReadPath(PathUtil.dataRoot)
      os.write.over(
        cfgPath,
        """{"plugins":{"dispatch":{"spec-nodispatch":{"authorEnabled":false}}}}"""
      )
      val p = pdef("spec-nodispatch")
      SessionPluginMounts.guard(Right(p), agentLoadOn = true) match
        case Left(err) =>
          assert(err.contains("dispatchable"), s"拒绝原因应点名派发许可面：$err")
        case Right(_) => fail("派发许可外的插件必须拒绝挂载（不自行放宽）")
      // 同一根下：恢复许可（删键即缺省 true）⇒ 放行——判据只吃既有口径
      os.write.over(cfgPath, """{"plugins":{"dispatch":{}}}""")
      assert(SessionPluginMounts.guard(Right(p), agentLoadOn = true).isRight, "许可恢复 ⇒ 放行")
    }

  // ── 覆盖判据与查询面（改令第 1 条：查询命令列「已安装+项目允许+未挂载」）──

  test("isPluginCoveredBy: 精确 serverIdFor 匹配（引擎前缀/MCP 前缀），零解析不猜"):
    val p = pdef(
      "alpha",
      engineTools = List("browser_open"),
      mcpServers = Map("mcp1" -> McpServerConfig(command = Some("true")))
    )
    // 引擎前缀命中
    assert(SessionPluginMounts.isPluginCoveredBy(p, Set("plugin_alpha_engine")))
    // 任一 MCP 前缀命中
    assert(SessionPluginMounts.isPluginCoveredBy(p, Set("plugin_alpha_mcp1")))
    // 精确匹配：他插件前缀/部分串不命中（零字符串解析——不是 contains 前缀猜）
    assert(!SessionPluginMounts.isPluginCoveredBy(p, Set("plugin_alphabetic_engine")))
    assert(!SessionPluginMounts.isPluginCoveredBy(p, Set("plugin_beta_mcp1")))
    assert(!SessionPluginMounts.isPluginCoveredBy(p, Set.empty), "空基线不命中")
    // 无引擎工具且无 MCP 的纯技能插件：任何前缀都不覆盖（无能力面可授）
    val bare = pdef("bare")
    assert(!SessionPluginMounts.isPluginCoveredBy(bare, Set("plugin_bare_engine")))

  test("availableEntries: 只列受信∧派发许可内；mounted/mountable 标记如实；按名排序"):
    withTempDataRoot {
      val cfgPath = PathUtil.configJsonReadPath(PathUtil.dataRoot)
      os.write.over(cfgPath, """{"plugins":{"dispatch":{"c-disabled":{"authorEnabled":false}}}}""")
      val a = pdef("a-covered", engineTools = List("browser_open"))
      val b = pdef("b-fresh", mcpServers = Map("m1" -> McpServerConfig(command = Some("true"))))
      val c = pdef("c-disabled") // 受信但派发许可外 ⇒ 不列
      val d = pdef("d-blocked", trust = blocked) // 未受信 ⇒ 不列
      val entries = SessionPluginMounts.availableEntries(
        defs = List(d, c, b, a),
        sessionServerIds = Set("plugin_a-covered_engine"), // spawn 基线已覆盖 a
        layer2Names = Set("b-fresh"), // 第二层账本已挂 b
        sessionKnown = true
      )
      assertEquals(
        entries.map(_.hcursor.downField("name").as[String].getOrElse("?")),
        List("a-covered", "b-fresh"),
        "只列许可内+按名排序"
      )
      val ja = entries.head
      assertEquals(ja.hcursor.downField("mounted").as[Boolean].getOrElse(true), true, "spawn 基线覆盖 ⇒ mounted")
      assertEquals(ja.hcursor.downField("mountable").as[Boolean].getOrElse(true), false, "已挂 ⇒ 不可再挂（幂等面如实）")
      val jb = entries(1)
      assertEquals(jb.hcursor.downField("mounted").as[Boolean].getOrElse(false), true, "账本已挂 ⇒ mounted")
      assertEquals(jb.hcursor.downField("mountable").as[Boolean].getOrElse(false), false)
      assertEquals(jb.hcursor.downField("mcpServers").as[List[String]].getOrElse(Nil), List("m1"), "能力面如实列出")
    }

  test("availableEntries: 无会话查询（sessionKnown=false）照列全局清单但 mountable=false（无标识只许查询拒绝加载）"):
    withTempDataRoot {
      val a = pdef("a-unmounted")
      val entries = SessionPluginMounts.availableEntries(List(a), Set.empty, Set.empty, sessionKnown = false)
      assertEquals(entries.length, 1, "全局清单照列")
      assertEquals(entries.head.hcursor.downField("mounted").as[Boolean].getOrElse(true), false)
      assertEquals(
        entries.head.hcursor.downField("mountable").as[Boolean].getOrElse(true),
        false,
        "无会话 ⇒ mountable 恒 false"
      )
    }

  // ── 尾部上下文（改令第 3 条：技能知识进请求尾部，不改 system prefix）──────

  test("tailContextFor: 无会话/无挂载 ⇒ Nil（请求面逐字节不变）；有挂载 ⇒ User 尾块含技能入口与 SKILL.md 路径"):
    val sid = "sess-spec-tail"
    try
      assertEquals(SessionPluginMounts.tailContextFor(None), Nil, "无会话恒空")
      assertEquals(SessionPluginMounts.tailContextFor(Some(sid)), Nil, "有会话无挂载 ⇒ 请求面不变")
      val p = pdef(
        "alpha",
        engineTools = List("browser_open"),
        skills = List(
          PluginRegistry.PluginSkill(
            id = "alpha/skill1",
            name = "skill1",
            description = "does X",
            path = "/plugins/alpha/skills/skill1/SKILL.md"
          )
        )
      )
      SessionPluginMounts.record(SessionPluginMounts.recordFrom(sid, p, List("plugin_alpha_engine")))
      val tail = SessionPluginMounts.tailContextFor(Some(sid))
      assertEquals(tail.length, 1, "恰一条尾块")
      val msg = tail.head
      assertEquals(msg.role, nebflow.shared.MessageRole.User, "尾块走 User 角色（尾部上下文，非 system prefix）")
      val text = msg.content match
        case Left(s) => s
        case Right(_) => fail("尾块必须是纯文本")
      assert(text.startsWith("<system-reminder>"), "形态 = system-reminder 尾块")
      assert(text.contains("stand plugin mount"), "点名挂载来源命令")
      assert(text.contains("alpha/skill1"), "技能 id 在场")
      assert(text.contains("does X"), "技能一行描述在场")
      assert(text.contains("/plugins/alpha/skills/skill1/SKILL.md"), "SKILL.md 路径在场")
      assert(text.contains("browser_open"), "工具名在场")
    finally SessionPluginMounts.closeSession(sid)

  // ── system prefix 固定短说明（U7：所有会话同一份、逐字节稳定）────────────

  test("Defaults.DynamicPluginLoadRule: 固定常量——含两个命令名、教法齐全、无逐会话可变内容"):
    val rule = Defaults.DynamicPluginLoadRule
    assert(rule.nonEmpty)
    assert(rule.contains("stand plugin available"), "查询命令名在场（CLI 惯例名，教用法）")
    assert(rule.contains("stand plugin mount"), "挂载命令名在场")
    assert(rule.contains("NEXT turn"), "下一轮生效说明在场（工具下一腿批量进 tools）")
    assert(rule.contains("confirmation"), "确认卡机制说明在场（不静默放行）")
    // 逐字节稳定判据：val 常量两次取值同一实例（编译期定值，无时间戳/会话态插值）
    assert((Defaults.DynamicPluginLoadRule) eq rule, "同一常量实例（零运行期插值 ⇒ 所有会话逐字节同一份）")

  test("DynamicToolLoadConfig: agentLoad 键在快照面——LegacyOff=false / DefaultOn=true（全关=回现行）"):
    assert(!DynamicToolLoadConfig.LegacyOff.agentLoad, "显式旧行为快照：第二层关")
    assert(DynamicToolLoadConfig.DefaultOn.agentLoad, "默认新行为快照：第二层开")

end SessionPluginMountsSpec
