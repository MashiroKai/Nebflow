package nebflow.core.browser

import cats.effect.IO
import io.circe.syntax.*
import io.circe.{Json, JsonObject}
import munit.CatsEffectSuite
import nebflow.actor.AgentDef
import nebflow.agent.{AgentCore, SharedResources}
import nebflow.core.tools.*

import java.nio.file.Files

/**
 * browser-verbs-p0 契约（P0 一等工具面）。
 *
 * 钉死：
 *  1. 纯策略：会话名 / ref 形状 / 身份判据 / URL 脱敏 / 页面状态分类（含反爬误报回归）/
 *     填充守卫（凭据红线）/ Chrome 候选路径。
 *  2. 无障碍树：解析 + 渲染（ref 只挂在有 DOM 后端的节点；忽略节点下钻；截断；循环保护）。
 *  3. 注册面：九动词登记于 TOOL_MAP（执行查表）、eq 同实例、requiresTrustedExecutionIdentity；
 *     **不在** builtins 语义面（builtinToolNames 不含）、不在 RootExclusiveTools。
 *  4. 授权面（插件分发裁定，作者 2026-11-22）：挂载态 engineGrantFor ⇒ 九动词；未挂载态 ⇒ 空集；
 *     插件声明越界名字被白名单拒（EngineToolWhitelist）；remoteableTools 仍不含。
 *  5. 调用面：守卫只留身份基本校验（Nebula 根 / 非空 sessionId）；匿名直调 fail-closed；凭据守卫先于会话查找。
 *  6. 注册表文件：与种子 sessions/<name>.json 形状互通；不存在的会话 state=NONE、close 无副作用。
 *  7. 端到端（默认跳过；需设 NEBFLOW_BROWSER_E2E=1 且本机有 Chrome）：open → snapshot → fill → click → state → close。
 */
class BrowserVerbsSpec extends CatsEffectSuite:

  private val verbNames = BrowserVerbNames.All.toSet

  test("element query returns data only for the active input lease") {
    val registry = new BrowserTakeoverRegistry
    var calls = 0
    val result = Json.arr(
      Json.obj(
        "x" -> 10.asJson,
        "y" -> 20.asJson,
        "w" -> 30.asJson,
        "h" -> 40.asJson,
        "label" -> "button".asJson,
        "role" -> "button".asJson
      )
    )
    def query(session: String): Json =
      calls += 1; assertEquals(session, "work"); result
    assert(BrowserSessions.takeoverElementsWith(registry, "work", "req")(query).isLeft)
    assertEquals(calls, 0)
    registry.created("work", "worker")
    assertEquals(registry.begin("work", "worker", "req"), Right(()))
    assertEquals(BrowserSessions.takeoverElementsWith(registry, "work", "req")(query), Right(result))
    assertEquals(calls, 1)
    registry.finish("req")
    assert(BrowserSessions.takeoverElementsWith(registry, "work", "req")(query).isLeft)
    assertEquals(calls, 1)
  }

  test("takeover registry rejects unowned and wrong-owner sessions and prevents duplicate leases") {
    val registry = new BrowserTakeoverRegistry
    assertEquals(registry.begin("old", "agent-a", "req-1"), Left("该浏览器会话没有归属记录"))
    registry.created("work", "agent-a")
    registry.created("work", "agent-b")
    assert(registry.begin("work", "agent-b", "req-1").isLeft)
    assertEquals(registry.begin("work", "agent-a", "req-1"), Right(()))
    assert(registry.begin("work", "agent-a", "req-2").isLeft)
    assert(registry.isTakingOver("work"))
    registry.finish("req-1")
    assert(!registry.isTakingOver("work"))
  }

  test("takeover ticket is single-use, expires, and checks live request and ownership") {
    var now = 1000L
    val tickets = new BrowserTakeoverTickets(() => now, 120000L)
    val a = tickets.issue("req-a", "agent-a", "browser-a")
    assert(tickets.consume(a, _ => false).isEmpty)
    assert(tickets.consume(a, _ => true).isDefined)
    assert(tickets.consume(a, _ => true).isEmpty)
    val b = tickets.issue("req-b", "agent-b", "browser-b")
    now += 120001L
    assert(tickets.consume(b, _ => true).isEmpty)
    val c = tickets.issue("req-c", "agent-c", "browser-c")
    assert(tickets.consume(c, t => t.agent == "different-owner").isEmpty)
  }

  test("screencast lifecycle sends start, acknowledges frames asynchronously and stops once") {
    val calls = scala.collection.mutable.ListBuffer.empty[(String, Json)]
    val ack = new java.util.concurrent.CountDownLatch(1)
    val stream = new BrowserScreencast((method, params) =>
      calls.synchronized {
        calls += ((method, params)); if method == "Page.screencastFrameAck" then ack.countDown(); ()
      }
    )
    stream.start()
    stream.frame(Json.obj("sessionId" -> 7.asJson, "data" -> "frame".asJson))
    assert(ack.await(2, java.util.concurrent.TimeUnit.SECONDS))
    stream.close()
    stream.close()
    assertEquals(calls.toList.map(_._1), List("Page.startScreencast", "Page.screencastFrameAck", "Page.stopScreencast"))
    assertEquals(calls(1)._2.hcursor.get[Int]("sessionId").toOption, Some(7))
    assertEquals(
      stream.take().flatMap(io.circe.parser.parse(_).toOption).flatMap(_.hcursor.get[String]("data").toOption),
      Some("frame")
    )
  }

  test("takeover viewport conversion uses remote viewport rather than screenshot pixels") {
    assertEquals(BrowserTakeoverInput.viewportPoint(640.0, 320.0, 1280.0, 640.0, 1400.0, 700.0), (700.0, 350.0))
  }

  test("takeover input translates only validated actions to CDP methods") {
    val calls = scala.collection.mutable.ListBuffer.empty[String]
    val stream = new BrowserScreencast((method, _) =>
      calls += method; ()
    )
    stream.input(Json.obj("type" -> "insertText".asJson, "text" -> "a".asJson))
    stream.input(Json.obj("type" -> "keyDown".asJson, "key" -> "Enter".asJson))
    intercept[IllegalArgumentException](stream.input(Json.obj("type" -> "Runtime.evaluate".asJson)))
    assertEquals(calls.toList, List("Input.insertText", "Input.dispatchKeyEvent"))
  }

  test("takeover input protocol admits only bounded mouse keyboard and wheel events") {
    assert(BrowserTakeoverInput.valid(Json.obj("type" -> "mouseMoved".asJson, "x" -> 12.asJson, "y" -> 20.asJson)))
    assert(!BrowserTakeoverInput.valid(Json.obj("type" -> "Runtime.evaluate".asJson)))
    assert(!BrowserTakeoverInput.valid(Json.obj("type" -> "mouseMoved".asJson, "x" -> (-1).asJson, "y" -> 1.asJson)))
    assert(!BrowserTakeoverInput.valid(Json.obj("type" -> "insertText".asJson, "text" -> ("x" * 4097).asJson)))
  }

  test("ACK failure signals without allowing callback exceptions to escape") {
    val signalled = new java.util.concurrent.CountDownLatch(1)
    val stream = new BrowserScreencast(
      (method, _) => if method == "Page.screencastFrameAck" then throw new RuntimeException("ack"),
      () =>
        signalled.countDown(); throw new RuntimeException("callback")
    )
    stream.frame(Json.obj("sessionId" -> 1.asJson, "data" -> "frame".asJson))
    assert(signalled.await(2, java.util.concurrent.TimeUnit.SECONDS))
    stream.close()
  }

  test("failure notification is retained when wakeup is unavailable") {
    val signal = new BrowserFailureSignal
    assert(!signal.failed)
    assert(signal.fail())
    assert(signal.failed)
    assert(!signal.fail())
    assert(signal.claim())
    assert(!signal.claim())
  }

  test("failure before registration is observed at registration and cleanup runs once") {
    val lifecycle = new BrowserFailureLatch
    var cleanups = 0
    lifecycle.fail()
    lifecycle.register(() => cleanups += 1)
    lifecycle.finish()
    assertEquals(cleanups, 1)
  }

  test("failure after registration and during cleanup still cleans exactly once") {
    val lifecycle = new BrowserFailureLatch
    var cleanups = 0
    lifecycle.register(() =>
      cleanups += 1; lifecycle.fail()
    )
    lifecycle.fail()
    lifecycle.finish()
    assertEquals(cleanups, 1)
  }

  test("frame pump bounded under sustained overload and retains newest frame") {
    val queue = new BrowserFramePump
    (1 to 8).foreach(i => queue.offer(i, i.toString))
    assert(queue.pendingCount <= 8)
    assertEquals(queue.takeFrame(), Some("8"))
    assertEquals((1 to 8).flatMap(_ => queue.nextAck()), 1 to 8)
    intercept[IllegalStateException] { (1 to 9).foreach(i => queue.offer(i, i.toString)) }
  }

  test("screencast acknowledgements are bounded while retaining the newest image") {
    val queue = new BrowserFramePump
    assert(queue.offer(1, "first"))
    assert(!queue.offer(2, "second"))
    assertEquals(queue.nextAck(), Some(1))
    assertEquals(queue.takeFrame(), Some("second"))
    assertEquals(queue.nextAck(), Some(2))
    assertEquals(queue.nextAck(), None)
  }

  test("screencast frames acknowledge every received frame and retain only the newest") {
    val acknowledgements = scala.collection.mutable.ListBuffer.empty[Int]
    val frames = new BrowserFrameBuffer(id => acknowledgements += id)
    frames.receive(1, "first")
    frames.receive(2, "second")
    assertEquals(acknowledgements.toList, List(1, 2))
    assertEquals(frames.take(), Some("second"))
    assertEquals(frames.take(), None)
  }

  test("CDP event subscribers receive only their event and can unsubscribe") {
    val events = new CdpEventSubscriptions
    var received = List.empty[Int]
    val cancel = events.subscribe(
      "Page.screencastFrame",
      json => received = received :+ json.hcursor.get[Int]("sessionId").toOption.get
    )
    events.dispatch("Other", Json.obj("sessionId" -> 1.asJson))
    events.dispatch("Page.screencastFrame", Json.obj("sessionId" -> 2.asJson))
    cancel()
    events.dispatch("Page.screencastFrame", Json.obj("sessionId" -> 3.asJson))
    assertEquals(received, List(2))
  }

  test("external and pre-restart unowned sessions refuse takeover but permit ordinary verbs") {
    for scenario <- List("external", "pre-restart") do
      val registry = new BrowserTakeoverRegistry
      assertEquals(registry.begin(scenario, "agent-a", "req"), Left("该浏览器会话没有归属记录"))
      assertEquals(registry.withVerb(scenario)("normal verb ran"), "normal verb ran")
  }

  test("input gate accepts only active request and rejects it after finish") {
    val registry = new BrowserTakeoverRegistry
    registry.created("work", "agent")
    assert(registry.withInput("work", "req")("event").isLeft)
    assertEquals(registry.begin("work", "agent", "req"), Right(()))
    assertEquals(registry.withInput("work", "req")("event"), Right("event"))
    assert(registry.withInput("work", "other")("event").isLeft)
    registry.disableInput("req")
    assert(registry.withInput("work", "req")("event").isLeft)
    registry.finish("req")
    assert(registry.withInput("work", "req")("event").isLeft)
  }

  test("takeover blocks normal browser verbs until completion") {
    val registry = new BrowserTakeoverRegistry
    registry.created("work", "agent-a")
    assertEquals(registry.begin("work", "agent-a", "req"), Right(()))
    assertEquals(intercept[IllegalStateException](registry.withVerb("work")("wrong")).getMessage, "作者正在接管")
    registry.finish("req")
    assertEquals(registry.withVerb("work")("ok"), "ok")
  }

  test("new screenshot file is owner read-write only on POSIX") {
    val dir = Files.createTempDirectory("bu-private-shot")
    val file = dir.resolve("shot.png")
    try
      if Files.getFileStore(dir).supportsFileAttributeView("posix") then
        BrowserSessions.writePrivateScreenshot(file, Array[Byte](1, 2, 3))
        import scala.jdk.CollectionConverters.*
        import java.nio.file.attribute.PosixFilePermission.*
        assertEquals(Files.getPosixFilePermissions(file).asScala.toSet, Set(OWNER_READ, OWNER_WRITE))
        assertEquals(Files.readAllBytes(file).toList, List[Byte](1, 2, 3))
    finally
      Files.deleteIfExists(file)
      Files.deleteIfExists(dir)
  }

  // ══════════ 1. 纯策略 ══════════

  test("会话名：小写字母数字连字符下划线，1–40 位，禁路径字符") {
    assert(BrowserPolicy.validSessionName("sep-server_1"))
    assert(!BrowserPolicy.validSessionName("../etc"))
    assert(!BrowserPolicy.validSessionName("Upper"))
    assert(!BrowserPolicy.validSessionName(""))
    assert(!BrowserPolicy.validSessionName("a" * 41))
  }

  test("ref 形状：仅 e + 数字") {
    assertEquals(BrowserPolicy.parseRef("e12"), Some("e12"))
    assertEquals(BrowserPolicy.parseRef("e"), None)
    assertEquals(BrowserPolicy.parseRef("#submit"), None)
    assertEquals(BrowserPolicy.parseRef("e1 "), None)
  }

  test("身份基本校验（插件分发裁定）：Nebula 根或带会话身份即过；匿名直调 fail-closed") {
    assert(BrowserPolicy.callerAllowed(isNebulaRoot = true, sessionId = None))
    assert(BrowserPolicy.callerAllowed(isNebulaRoot = false, sessionId = Some("delegate-abc")))
    assert(BrowserPolicy.callerAllowed(isNebulaRoot = false, sessionId = Some("node-7")))
    assert(!BrowserPolicy.callerAllowed(isNebulaRoot = false, sessionId = Some("   ")))
    assert(!BrowserPolicy.callerAllowed(isNebulaRoot = false, sessionId = None))
  }

  test("URL 脱敏：查询串整段替换，无查询串原样") {
    assertEquals(BrowserPolicy.redactUrl("https://a.example/x?token=abc"), "https://a.example/x?…")
    assertEquals(BrowserPolicy.redactUrl("https://a.example/x"), "https://a.example/x")
  }

  test("页面状态分类：拦截 / 登录 / 验证码 / 正常；探针 marker 在正文充实时不误报（回归）") {
    assertEquals(
      BrowserPolicy.classify(List("cloudflare"), 80, hasPassword = false, "https://x/a", hasCaptcha = false),
      "ANTIBOT"
    )
    assertEquals(BrowserPolicy.classify(Nil, 3000, hasPassword = true, "https://x/a", hasCaptcha = false), "LOGIN")
    assertEquals(
      BrowserPolicy.classify(Nil, 3000, hasPassword = false, "https://x/login?next=1", hasCaptcha = false),
      "LOGIN"
    )
    assertEquals(BrowserPolicy.classify(Nil, 3000, hasPassword = false, "https://x/a", hasCaptcha = true), "CAPTCHA")
    // 文章页内嵌 PerimeterX 探针但正文充实：marker 只随报告，不改变状态（与种子 pageState 同口径）
    assertEquals(
      BrowserPolicy.classify(List("perimeterx"), 3000, hasPassword = false, "https://x/a", hasCaptcha = false),
      "OK"
    )
    assertEquals(
      BrowserPolicy.classify(List("challenge-text"), 9000, hasPassword = false, "https://x/a", hasCaptcha = false),
      "ANTIBOT"
    )
    assertEquals(BrowserPolicy.classify(Nil, 3000, hasPassword = false, "https://x/a", hasCaptcha = false), "OK")
  }

  test("凭据守卫：secret: 保留语法拒绝，且拒绝文案不回显输入") {
    val refused = BrowserPolicy.fillRefusal("secret:github-pat")
    assert(refused.isDefined)
    assert(!refused.get.contains("github-pat"), "拒绝文案不得回显输入")
    assertEquals(BrowserPolicy.fillRefusal("hello world"), None)
  }

  test("Chrome 候选：环境变量覆盖优先；mac / linux 内置位置") {
    val none: String => Option[String] = _ => None
    assertEquals(
      BrowserPolicy.chromeCandidates(none, "Mac OS X").head,
      "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome"
    )
    assertEquals(BrowserPolicy.chromeCandidates(none, "Linux").head, "/usr/bin/google-chrome")
    val ov: String => Option[String] = k => if k == "NEBFLOW_BROWSER_USE_CHROME" then Some("/x/chrome") else None
    assertEquals(BrowserPolicy.chromeCandidates(ov, "Mac OS X").head, "/x/chrome")
  }

  // ══════════ 2. 无障碍树 ══════════

  private def axNode(
    id: String,
    role: String,
    name: String,
    bid: Option[Int],
    children: List[String],
    ignored: Boolean = false
  ): Json =
    Json.obj(
      "nodeId" -> id.asJson,
      "ignored" -> ignored.asJson,
      "role" -> Json.obj("type" -> "role".asJson, "value" -> role.asJson),
      "name" -> Json.obj("type" -> "computedString".asJson, "value" -> name.asJson),
      "backendDOMNodeId" -> bid.fold(Json.Null)(_.asJson),
      "childIds" -> children.asJson
    )

  private val sampleTree: List[Json] = List(
    axNode("1", "RootWebArea", "Demo", Some(10), List("2", "3", "4")),
    axNode("2", "generic", "", None, List("5")),
    axNode("3", "button", "Login", Some(20), Nil),
    axNode("4", "group", "hidden", Some(25), List("6"), ignored = true),
    axNode("5", "link", "Docs", Some(30), Nil),
    axNode("6", "textbox", "Email", Some(40), Nil)
  )

  test("AX 解析：字段拍平（role/name 取 value，backendDOMNodeId 可缺）") {
    val parsed = BrowserPolicy.parseAx(sampleTree)
    assertEquals(
      parsed.head,
      BrowserPolicy.AxNode("1", ignored = false, "RootWebArea", "Demo", Some(10), List("2", "3", "4"))
    )
    assertEquals(parsed(1).backendId, None)
  }

  test("AX 渲染：ref 仅挂 DOM 后端节点；结构节点与忽略节点只下钻不出行；DFS 编号") {
    val r = BrowserPolicy.renderAx(BrowserPolicy.parseAx(sampleTree), 50)
    assertEquals(
      r.text.linesIterator.toList,
      List(
        "- RootWebArea \"Demo\" [ref=e1]",
        "  - link \"Docs\" [ref=e2]",
        "  - button \"Login\" [ref=e3]",
        "  - textbox \"Email\" [ref=e4]"
      )
    )
    assertEquals(r.refs, Map("e1" -> 10, "e2" -> 30, "e3" -> 20, "e4" -> 40))
    assert(!r.truncated)
  }

  test("AX 渲染：达到 maxNodes 即截断并注明；refs 不超上限") {
    val r = BrowserPolicy.renderAx(BrowserPolicy.parseAx(sampleTree), 2)
    assert(r.truncated)
    assertEquals(r.refs.size, 2)
    assert(r.text.contains("truncated at 2 nodes"))
  }

  test("AX 渲染：循环引用由 seen 兜住（不死循环）；空树有显式文案") {
    val cyc = BrowserPolicy.parseAx(List(axNode("1", "group", "x", Some(1), List("1"))))
    assertEquals(BrowserPolicy.renderAx(cyc, 10).text, "- group \"x\" [ref=e1]")
    assertEquals(BrowserPolicy.renderAx(Nil, 10).text, "(empty accessibility tree)")
  }

  // ══════════ 3. 注册面 ══════════

  test("注册面：浏览器动词（现十四名）进 TOOL_MAP，eq 同实例，ALL_TOOLS 暴露 schema，均要求可信执行身份") {
    assertEquals(verbNames.size, 14)
    verbNames.foreach { n =>
      assert(ToolRegistry.TOOL_MAP.contains(n), s"$n must be registered")
      assert(ToolRegistry.TOOL_MAP(n).requiresTrustedExecutionIdentity, s"$n requires trusted identity")
      assert(ToolRegistry.ALL_TOOLS.exists(_.name == n), s"$n must expose schema")
    }
    assert(ToolRegistry.TOOL_MAP("browser_click") eq BrowserClickTool)
    assert(ToolRegistry.TOOL_MAP("browser_close") eq BrowserCloseTool)
  }

  test("schema：fill 必填 ref+text；snapshot 可选 max_nodes；每个动词都带 session 参数") {
    val fill = BrowserFillTool.inputSchema
    assertEquals(fill("required").flatMap(_.asArray).map(_.toList.flatMap(_.asString)), Some(List("ref", "text")))
    val snap = BrowserSnapshotTool.inputSchema
    assert(snap("properties").flatMap(_.asObject).exists(_.contains("max_nodes")))
    verbNames.foreach { n =>
      val t = ToolRegistry.TOOL_MAP(n)
      assert(
        t.inputSchema("properties").flatMap(_.asObject).exists(_.contains("session")),
        s"$n must accept session"
      )
    }
  }

  // ══════════ 4. 授权面 ══════════

  test("授权（默认面）：九动词不在 RootExclusiveTools、不在 builtins 清单，任何身份默认面无名字") {
    assert(verbNames.intersect(AgentCore.RootExclusiveTools).isEmpty, "不得再经防声明逃逸集授能")
    assert(verbNames.intersect(ToolRegistry.builtinToolNames.toSet).isEmpty, "builtins 清单不得含浏览器动词")
    assert(!nebflow.core.plugin.PluginRegistry.BuiltinToolWhitelist.exists(verbNames.contains))
    assert(RemoteExecutor.remoteableTools.intersect(verbNames).isEmpty, "remoteableTools 不得含浏览器动词")
  }

  test("授权（挂载态）：挂载 browser-use（plugin_browser-use_engine 前缀来源）⇒ 九动词全授予") {
    val granted = nebflow.core.plugin.PluginRegistry.engineGrantFor(List("plugin_browser-use_engine"))
    assertEquals(granted, verbNames)
  }

  test("授权（分域，回灌 8f3521b6a）：未登记插件的 _engine 前缀不串授浏览器九动词") {
    // 旧实现对任一 `_engine` 前缀授予整张白名单；分域后，未登记插件一个不授。
    assertEquals(
      nebflow.core.plugin.PluginRegistry.engineGrantFor(List("plugin_other-plugin_engine")),
      Set.empty[String]
    )
    assertEquals(nebflow.core.plugin.PluginRegistry.EngineToolsByPlugin("browser-use"), verbNames)
  }

  test("授权（未挂载态）：无引擎前缀来源 ⇒ 空集；他插件 MCP 前缀不误判为引擎挂载") {
    assertEquals(nebflow.core.plugin.PluginRegistry.engineGrantFor(Nil), Set.empty[String])
    assertEquals(
      nebflow.core.plugin.PluginRegistry.engineGrantFor(List("plugin_x_playwright", "agent-Nebula_s")),
      Set.empty[String]
    )
  }

  test("授权（声明白名单）：插件声明越界名字被 EngineToolWhitelist 排除，Delegate 等编排名永不可授") {
    val declared = List("browser_open", "Delegate", "Bash")
    val kept = declared.filter(nebflow.core.plugin.PluginRegistry.EngineToolWhitelist.contains)
    assertEquals(kept, List("browser_open"))
  }

  test("授权（纵深）：挂载态授予的九动词对非引擎身份守卫仍只留身份基本校验（匿名拒）") {
    assert(!BrowserPolicy.callerAllowed(isNebulaRoot = false, sessionId = None))
  }

  // ══════════ 5. 调用面 fail-closed ══════════

  private def ctxOf(agentName: Option[String], sessionId: Option[String]): ToolContext =
    ToolContext(
      projectRoot = "/tmp",
      sessionId = sessionId,
      agentDef = agentName.map(n => AgentDef(name = n, description = "", tools = Nil))
    )

  test("调用面：匿名直调（无会话身份且非 Nebula 根）→ BROWSER_FORBIDDEN，不触碰浏览器") {
    BrowserClickTool.call(JsonObject("ref" -> "e1".asJson), ctxOf(Some("general"), None)).map { res =>
      assert(res.isLeft)
      assert(res.left.toOption.get.message.contains("BROWSER_FORBIDDEN"))
    }
  }

  test("调用面：会话名非法 → 显式拒绝（路径字符不得进入注册表文件名）") {
    BrowserStateTool.call(JsonObject("session" -> "../x".asJson), ctxOf(Some("Nebula"), None)).map { res =>
      assert(res.isLeft)
      assert(res.left.toOption.get.message.contains("invalid session name"))
    }
  }

  test("凭据守卫先于会话查找：fill 输入不存在的 secret 引用即刻统一拒绝，不回显、不尝试连接浏览器") {
    // 名称必须确定不存在（用户真实 secrets 库里若有同名项，本用例会误触发会话路径）。
    BrowserFillTool
      .call(
        JsonObject("ref" -> "e1".asJson, "text" -> "secret:cubu-no-such-secret-xyz".asJson),
        ctxOf(Some("Nebula"), None)
      )
      .map { res =>
        assert(res.isLeft)
        val msg = res.left.toOption.get.message
        assert(msg.contains("secret:"), msg)
        assert(!msg.contains("cubu-no-such-secret-xyz"), "错误文案不得回显输入")
      }
  }

  // ══════════ 6. 注册表文件与离线态 ══════════

  test("注册表：记录往返；兼容种子 sessions/<name>.json 形状") {
    val home = Files.createTempDirectory("bv-home")
    val rec = BrowserRecord("sep", 9333, Some(4242L), "/chrome", "/p/sep", "2026-11-22T00:00:00Z")
    BrowserSessions.writeRecord(home, rec)
    assertEquals(BrowserSessions.readRecord(home, "sep"), Some(rec))
    Files.writeString(
      home.resolve("sessions").resolve("seedy.json"),
      """{"name":"seedy","port":9222,"pid":1,"chromePath":"/c","userDataDir":"/u","startedAt":"x"}"""
    )
    assertEquals(BrowserSessions.readRecord(home, "seedy").map(_.port), Some(9222))
    assertEquals(BrowserSessions.readRecord(home, "missing"), None)
  }

  test("离线态：无记录 → state=NONE；close 不存在的会话无副作用") {
    val home = Files.createTempDirectory("bv-empty")
    assert(BrowserSessions.state("nope", home).contains("\"NONE\""))
    assert(BrowserSessions.close("nope", home).contains("nothing to close"))
  }

  // ══════════ 7. 端到端（默认跳过） ══════════

  test("E2E（需 NEBFLOW_BROWSER_E2E=1 与本机 Chrome）：open → snapshot → fill → click → state → close") {
    assume(sys.env.contains("NEBFLOW_BROWSER_E2E"), "live Chrome e2e disabled (set NEBFLOW_BROWSER_E2E=1)")
    val home = Files.createTempDirectory("bv-e2e")
    val html =
      "<html><head><title>bv-e2e</title></head><body>" +
        "<label>Name <input type=\"text\" id=\"n\"></label>" +
        "<button onclick=\"document.title='clicked'\">Go</button></body></html>"
    val page = home.resolve("p.html")
    Files.writeString(page, html)
    val url = page.toUri.toString
    val refRe = """\[ref=(e\d+)\]""".r
    def refOf(snap: String, role: String): String =
      snap.linesIterator
        .find(_.contains(s"- $role"))
        .flatMap(line => refRe.findFirstMatchIn(line).map(_.group(1)))
        .getOrElse("")
    for
      _ <- IO.blocking(BrowserSessions.open("e2e", Some(url), home))
      snap <- IO.blocking(BrowserSessions.snapshot("e2e", 50, home))
      _ <- IO.blocking(BrowserSessions.fill("e2e", refOf(snap, "textbox"), "hello", home))
      _ <- IO.blocking(BrowserSessions.click("e2e", refOf(snap, "button"), home))
      st <- IO.blocking(BrowserSessions.state("e2e", home))
      closed <- IO.blocking(BrowserSessions.close("e2e", home))
    yield
      assert(refOf(snap, "textbox").nonEmpty && refOf(snap, "button").nonEmpty, snap)
      assert(st.contains("\"alive\" : true"), st)
      assert(closed.contains("pid_gone=true") && closed.contains("port_listener=false"), closed)
  }

end BrowserVerbsSpec
