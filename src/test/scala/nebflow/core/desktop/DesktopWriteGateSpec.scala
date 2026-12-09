package nebflow.core.desktop

import cats.effect.IO
import cats.syntax.all.*
import io.circe.JsonObject
import io.circe.syntax.*
import munit.CatsEffectSuite
import nebflow.core.tools.{
  DesktopClickTool,
  DesktopFocusTool,
  DesktopKeyTool,
  DesktopScrollTool,
  DesktopTypeTool,
  ToolContext
}

import scala.collection.mutable

/*
 * cu-write-gate（2026-12-02）· 写类门控状态流测试（**零真实点击/键入/窗口操纵**）。
 *
 * 钉死（设计稿 §四，作者 12-02 01:58 答卡全按推荐）：
 *  1. 判定顺序（图 3）：身份 → 全局开关（默认关→拒）→ 宿主永拒（先于卡）→ 管理面
 *     （先于卡）→ 凭据形状（先于卡）→ 运行时密码框探针 → 最高审确认卡。
 *  2. 熔断：每会话执行上限 3 次；连败 2 次停 10 分钟（注入时钟）；卡超时/用户拒绝
 *     同入连败；成功清零连败；会话终态 clear 零残留。
 *  3. 卡面派生：dangerLevel=2 横幅标签（桌面键入（desktop_type））；动作摘要脱敏
 *     （键入内容只有字符数，值本体永不上卡）；cardExtra 字段（第 N 次/上限/120s/scope）。
 *  4. key 动词白名单翻译：命名键→SendKeys 形；修饰键组合；未知多字符段拒绝
 *     （key 不是自由文本通道——防绕过凭据形状检查）；SendKeys 特殊字符全量转义。
 *  5. 工具面（假执行器注入）：开关关→拒；宿主→HOST-PROTECTED；凭据形状→拒；
 *     管理面→拒；放行路径→假执行器执行＋审计落账（内容永不落账）＋熔断记账。
 *  6. 审计行：denied/ok 行无内容字段（chars/keys 只计数）。
 */
class DesktopWriteGateSpec extends CatsEffectSuite:

  override def munitIOTimeout: scala.concurrent.duration.Duration =
    scala.concurrent.duration.Duration(1, "min")

  private val ctx = ToolContext(projectRoot = "/tmp", sessionId = Some("cu-write-gate-probe"))
  private val sid = "cu-write-gate-probe"

  // 每测前：熔断/时钟/执行器/审计/开关缝全复位（零跨测残留；开关默认钉开=放行路径，
  // 开关关的专测再改钉关——测试不依赖本机数据根配置）。
  override def beforeEach(context: munit.BeforeEach): Unit =
    DesktopWriteGate.DesktopWriteBreaker.reset()
    DesktopWriteGate.DesktopWriteBreaker.clockMillis = () => System.currentTimeMillis()
    DesktopWriteGate.switchOverride = Some(true)
    DesktopWriteGate.KillSwitch.reset()
    DesktopWriteGate.AllowAll.reset()
    DesktopWrite.reset()
    DesktopWrite.Audit.reset()

  private def inputOf(fields: (String, io.circe.Json)*): JsonObject = JsonObject(fields*)

  // ══════════ 1. 全局开关（缺省关）══════════

  test("开关读法：缺文件/缺键/类型不符 ⇒ false；desktop.write.enabled=true ⇒ true") {
    assertEquals(DesktopWriteGate.writeEnabledFromConfigText(None), false)
    assertEquals(DesktopWriteGate.writeEnabledFromConfigText(Some("{}")), false)
    assertEquals(DesktopWriteGate.writeEnabledFromConfigText(Some("""{"desktop":{"write":{}}}""")), false)
    assertEquals(
      DesktopWriteGate.writeEnabledFromConfigText(Some("""{"desktop":{"write":{"enabled":"yes"}}}""")),
      false
    )
    assertEquals(
      DesktopWriteGate.writeEnabledFromConfigText(Some("""{"desktop":{"write":{"enabled":false}}}""")),
      false
    )
    assertEquals(DesktopWriteGate.writeEnabledFromConfigText(Some("""{"desktop":{"write":{"enabled":true}}}""")), true)
  }

  test("开关关 → 全部拒绝（先于宿主/禁区判定；不出卡）") {
    val d = DesktopWriteGate.staticCheck(
      callerOk = true,
      switchOn = false,
      verb = "desktop_type",
      input = inputOf("app" -> "notepad".asJson, "text" -> "hi".asJson)
    )
    assertEquals(d.asInstanceOf[DesktopWriteGate.StaticDecision.Deny].code, DesktopWriteGate.CodeSwitchOff)
  }

  test("匿名直调 → 拒绝（身份闸最先）") {
    val d = DesktopWriteGate.staticCheck(
      callerOk = false,
      switchOn = true,
      verb = "desktop_focus",
      input = inputOf("app" -> "notepad".asJson)
    )
    assertEquals(d.asInstanceOf[DesktopWriteGate.StaticDecision.Deny].code, DesktopWriteGate.CodeCallerDenied)
  }

  // ══════════ 2. 宿主永拒（先于卡；负控：写类目标全变体 HOST-PROTECTED）══════════

  test("宿主永拒（写类静态面）：app 命中名单 → HOST-PROTECTED，先于卡，零例外") {
    val hosts = List("stand", "nebflow", "Nebula", "sbt", "java", "openjdk 21", "Stand Helper")
    hosts.foreach { h =>
      val d = DesktopWriteGate.staticCheck(
        callerOk = true,
        switchOn = true,
        verb = "desktop_click",
        input = inputOf("app" -> h.asJson, "x" -> 1.asJson, "y" -> 2.asJson)
      )
      assertEquals(d.asInstanceOf[DesktopWriteGate.StaticDecision.Deny].code, DesktopWriteGate.CodeHost, s"app=$h")
    }
  }

  test("宿主永拒（写类静态面）：window 标题命中名单同样拒绝") {
    val d = DesktopWriteGate.staticCheck(
      callerOk = true,
      switchOn = true,
      verb = "desktop_type",
      input = inputOf("app" -> "notepad".asJson, "window" -> "nebflow engine console".asJson, "text" -> "hi".asJson)
    )
    assertEquals(d.asInstanceOf[DesktopWriteGate.StaticDecision.Deny].code, DesktopWriteGate.CodeHost)
  }

  // ══════════ 3. 禁区（先于卡）══════════

  test("禁区：系统管理面（systemsettings/control/taskmgr/regedit/mmc）精确名拒绝；ControlCenter 不误伤") {
    List("SystemSettings", "control", "Taskmgr", "regedit", "mmc").foreach { a =>
      val d = DesktopWriteGate.staticCheck(
        callerOk = true,
        switchOn = true,
        verb = "desktop_focus",
        input = inputOf("app" -> a.asJson)
      )
      assertEquals(d.asInstanceOf[DesktopWriteGate.StaticDecision.Deny].code, DesktopWriteGate.CodeForbidden, s"app=$a")
    }
    val ok = DesktopWriteGate.staticCheck(
      callerOk = true,
      switchOn = true,
      verb = "desktop_focus",
      input = inputOf("app" -> "ControlCenter".asJson)
    )
    assert(!ok.isInstanceOf[DesktopWriteGate.StaticDecision.Deny], "ControlCenter must not be over-blocked")
  }

  test("禁区：凭据形状键入拒绝（password= / token= / api_key= / PEM 头）；secret: 引用放行") {
    val bads =
      List("password=hunter2", "Password : x", "api_key = abc", "Bearer xyz", "-----BEGIN RSA PRIVATE KEY-----")
    bads.foreach { t =>
      val d = DesktopWriteGate.staticCheck(
        callerOk = true,
        switchOn = true,
        verb = "desktop_type",
        input = inputOf("app" -> "notepad".asJson, "text" -> t.asJson)
      )
      assertEquals(
        d.asInstanceOf[DesktopWriteGate.StaticDecision.Deny].code,
        DesktopWriteGate.CodeForbidden,
        s"text=$t"
      )
    }
    val ref = DesktopWriteGate.staticCheck(
      callerOk = true,
      switchOn = true,
      verb = "desktop_type",
      input = inputOf("app" -> "notepad".asJson, "text" -> "secret:login-password".asJson)
    )
    assert(!ref.isInstanceOf[DesktopWriteGate.StaticDecision.Deny], "secret: ref must pass static face")
  }

  test("禁区：key 序列凭据形状同样拒绝") {
    val d = DesktopWriteGate.staticCheck(
      callerOk = true,
      switchOn = true,
      verb = "desktop_key",
      input = inputOf("keys" -> "password=1".asJson)
    )
    assertEquals(d.asInstanceOf[DesktopWriteGate.StaticDecision.Deny].code, DesktopWriteGate.CodeForbidden)
  }

  test("参数形状：click/type/scroll/focus 必须指名 app 或 window；app 非法形状拒绝；key 免目标") {
    List("desktop_click", "desktop_type", "desktop_scroll", "desktop_focus").foreach { v =>
      val d = DesktopWriteGate.staticCheck(callerOk = true, switchOn = true, verb = v, input = inputOf())
      assertEquals(
        d.asInstanceOf[DesktopWriteGate.StaticDecision.Deny].code,
        DesktopWriteGate.CodeInvalidParam,
        s"verb=$v"
      )
    }
    val badApp = DesktopWriteGate.staticCheck(
      callerOk = true,
      switchOn = true,
      verb = "desktop_focus",
      input = inputOf("app" -> "../etc".asJson)
    )
    assertEquals(badApp.asInstanceOf[DesktopWriteGate.StaticDecision.Deny].code, DesktopWriteGate.CodeInvalidParam)
    val key = DesktopWriteGate.staticCheck(
      callerOk = true,
      switchOn = true,
      verb = "desktop_key",
      input = inputOf("keys" -> "Enter".asJson)
    )
    assert(!key.isInstanceOf[DesktopWriteGate.StaticDecision.Deny], "key needs no target")
  }

  test("运行时禁区探针：密码框命中 → FORBIDDEN-TARGET（卡前拒绝）") {
    val hit = Some(DesktopWriteGate.ForbiddenHit(DesktopWriteGate.CodePassword, "目标窗内 2 个可编辑控件全部为密码框"))
    val (code, msg) = DesktopWriteGate.runtimeCheck(hit).get
    assertEquals(code, DesktopWriteGate.CodeForbidden)
    assert(msg.contains("FORBIDDEN-TARGET"))
    assertEquals(DesktopWriteGate.runtimeCheck(None), None)
  }

  // ══════════ 4. 熔断（注入时钟）══════════

  test("熔断：每会话执行上限 3 次（第 4 次检查即拒）；会话间互不影响") {
    DesktopWriteGate.DesktopWriteBreaker.clockMillis = () => 1_000_000L
    assertEquals(DesktopWriteGate.DesktopWriteBreaker.blockedCode(sid), None)
    (1 to 3).foreach { i =>
      DesktopWriteGate.DesktopWriteBreaker.recordApproved(sid)
      DesktopWriteGate.DesktopWriteBreaker.recordExecuted(sid, ok = true)
      assertEquals(DesktopWriteGate.DesktopWriteBreaker.snapshot(sid).approved, i)
    }
    assertEquals(DesktopWriteGate.DesktopWriteBreaker.blockedCode(sid), Some(DesktopWriteGate.CodeBreakerLimit))
    assertEquals(DesktopWriteGate.DesktopWriteBreaker.blockedCode("another-session"), None)
  }

  test("熔断：连败 2 次停 10 分钟（注入时钟钉死）；成功清零连败") {
    var now = 1_000_000L
    DesktopWriteGate.DesktopWriteBreaker.clockMillis = () => now
    DesktopWriteGate.DesktopWriteBreaker.recordFailure(sid)
    assertEquals(DesktopWriteGate.DesktopWriteBreaker.blockedCode(sid), None, "1 failure must not pause")
    DesktopWriteGate.DesktopWriteBreaker.recordFailure(sid)
    assertEquals(DesktopWriteGate.DesktopWriteBreaker.blockedCode(sid), Some(DesktopWriteGate.CodeBreakerPaused))
    assert(DesktopWriteGate.DesktopWriteBreaker.pauseRemainingSec(sid) <= 600)
    assert(DesktopWriteGate.DesktopWriteBreaker.pauseRemainingSec(sid) > 598)
    // 10 分钟后自动解封
    now += DesktopWriteGate.PauseMillis + 1_000L
    assertEquals(DesktopWriteGate.DesktopWriteBreaker.blockedCode(sid), None)
    // 成功清零连败：单败两次交错不触发
    DesktopWriteGate.DesktopWriteBreaker.recordApproved(sid)
    DesktopWriteGate.DesktopWriteBreaker.recordExecuted(sid, ok = true)
    DesktopWriteGate.DesktopWriteBreaker.recordFailure(sid)
    assertEquals(DesktopWriteGate.DesktopWriteBreaker.blockedCode(sid), None, "success must reset consecutive failures")
    DesktopWriteGate.DesktopWriteBreaker.recordFailure(sid)
    assertEquals(DesktopWriteGate.DesktopWriteBreaker.blockedCode(sid), Some(DesktopWriteGate.CodeBreakerPaused))
  }

  test("熔断：clear 会话终态零残留（幂等）") {
    DesktopWriteGate.DesktopWriteBreaker.recordApproved(sid)
    DesktopWriteGate.DesktopWriteBreaker.recordApproved(sid)
    DesktopWriteGate.DesktopWriteBreaker.clear(sid)
    assertEquals(DesktopWriteGate.DesktopWriteBreaker.snapshot(sid).approved, 0)
    DesktopWriteGate.DesktopWriteBreaker.clear(sid) // 幂等
    assertEquals(DesktopWriteGate.DesktopWriteBreaker.snapshot(sid).approved, 0)
  }

  // ══════════ 5. 卡面派生（写类投影）══════════

  test("卡面：写类动词 dangerLevel=2 + 横幅标签「桌面键入（desktop_type）」") {
    val call = nebflow.shared.ToolCall(
      id = "t1",
      name = "desktop_type",
      input = inputOf("app" -> "cubu-probe".asJson, "text" -> "cubu-probe".asJson),
      rawArguments = None
    )
    val level = nebflow.core.PermissionCardDetail.levelOf(call)
    assertEquals(level.value, 2)
    assertEquals(level.label, "桌面键入（desktop_type）")
    val text = nebflow.core.PermissionCardDetail.commandText(call)
    assert(text.startsWith("desktop_type"), text)
    assert(text.contains("chars   = （10 字符 · 摘要脱敏）"), text)
    assert(
      !text.contains("cubu-probe\n") || text.indexOf("cubu-probe") == text.indexOf("app"),
      "typed value must not appear outside the app/window lines"
    )
  }

  test("卡面：动作摘要脱敏——键入值本体零出现（app/window 除外），secret 引用如实标注") {
    val s = DesktopWriteGate.actionSummary(
      "desktop_type",
      inputOf("app" -> "cubu-probe".asJson, "window" -> "cubu-probe 测试窗".asJson, "text" -> "s3cr3t-VALUE".asJson)
    )
    assert(!s.contains("s3cr3t-VALUE"), s)
    assert(s.contains("12 字符"), s)
    val s2 = DesktopWriteGate.actionSummary(
      "desktop_type",
      inputOf("app" -> "x".asJson, "text" -> "secret:login-password".asJson)
    )
    assert(s2.contains("secret 引用"), s2)
    assert(!s2.contains("login-password"), s2)
  }

  test("卡面：cardExtra 字段（第 N 次/熔断上限/120s/single-action）") {
    DesktopWriteGate.DesktopWriteBreaker.recordApproved(sid)
    val extra = DesktopWriteGate.cardExtra(sid)
    assertEquals(extra("sessionCount").flatMap(_.asNumber).flatMap(_.toInt), Some(2))
    assertEquals(extra("breakerLimit").flatMap(_.asNumber).flatMap(_.toInt), Some(3))
    assertEquals(extra("timeoutSec").flatMap(_.asNumber).flatMap(_.toInt), Some(300))
    assertEquals(extra("scopeMode").flatMap(_.asString), Some("single-action"))
  }

  test("卡面：写类 permDetail.build 带 write 字段 + 门名/规则名固定标签") {
    val call = nebflow.shared.ToolCall(
      id = "t2",
      name = "desktop_click",
      input = inputOf("app" -> "notepad".asJson, "x" -> 5.asJson, "y" -> 6.asJson),
      rawArguments = None
    )
    val detail = nebflow.core.PermissionCardDetail.build(
      call,
      cwd = "/tmp",
      mode = nebflow.core.SafetyMode.AutoAll,
      reason = None,
      isRemoteExec = false,
      deviceName = "dev",
      diffPreview = None,
      writeExtra = Some(DesktopWriteGate.cardExtra(sid))
    )
    val reason = detail("reason").getOrElse(fail("no reason")).hcursor
    assertEquals(reason.downField("gate").as[String].toOption, Some("DesktopWriteGate"))
    assertEquals(reason.downField("ruleId").as[String].toOption, Some("desktop.write-needs-confirm"))
    assertEquals(reason.downField("label").as[String].toOption, Some("写类门控 · 逐条确认"))
    assert(detail("write").isDefined, "write extra must ride on permDetail")
  }

  // ══════════ 6. key 白名单翻译（key 不是自由文本通道）══════════

  test("key 翻译：命名键→SendKeys 形；修饰键组合；特殊字符全量转义") {
    assertEquals(DesktopWrite.translateKeys("Enter"), Right("{ENTER}"))
    assertEquals(DesktopWrite.translateKeys("Ctrl+C"), Right("^c"))
    assertEquals(DesktopWrite.translateKeys("Alt+F4"), Right("%{F4}"))
    assertEquals(DesktopWrite.translateKeys("Shift+Tab"), Right("+{TAB}"))
    assertEquals(DesktopWrite.translateKeys("Ctrl+Shift+Esc"), Right("^+{ESC}"))
    assertEquals(DesktopWrite.translateKeys("a"), Right("a"))
    assertEquals(DesktopWrite.translateKeys("+"), Right("{+}"))
  }

  test("key 翻译：未知多字符段与空串拒绝（自由文本通道结构性关闭）") {
    assert(DesktopWrite.translateKeys("hello").isLeft, "free text must be refused")
    assert(DesktopWrite.translateKeys("password").isLeft, "bare word must be refused")
    assert(DesktopWrite.translateKeys("").isLeft)
    assert(DesktopWrite.translateKeys("Ctrl").isLeft, "modifier alone must be refused")
  }

  // ══════════ 7. 工具面状态流（假执行器注入；零真实输入）══════════

  private val auditRows = mutable.ArrayBuffer[JsonObject]()

  private def installFakeExec(): Unit =
    DesktopWrite.install(new DesktopWrite.Executor:
      def focus(target: DesktopWrite.TargetSpec) = IO.pure(Right(DesktopWrite.ExecOutcome("uia", "")))
      def click(
        target: DesktopWrite.TargetSpec,
        x: Option[Int],
        y: Option[Int],
        control: Option[String],
        button: String
      ) =
        IO.pure(Right(DesktopWrite.ExecOutcome("uia", "control")))
      def typeText(target: DesktopWrite.TargetSpec, resolvedText: String) =
        IO.pure(Right(DesktopWrite.ExecOutcome("uia", s"${resolvedText.length} chars")))
      def keySequence(sendKeysForm: String) = IO.pure(Right(DesktopWrite.ExecOutcome("sendinput", "")))
      def scroll(target: DesktopWrite.TargetSpec, direction: String, amount: Int) =
        IO.pure(Right(DesktopWrite.ExecOutcome("sendinput", "")))
      def probeForbidden(spec: DesktopWrite.TargetSpec) =
        IO.pure(Some((DesktopWrite.TargetInfo(spec.app.getOrElse(""), Some(100L), "Test", None), None))))
    DesktopWrite.Audit.install(row => IO { auditRows += row })
    auditRows.clear()

  test("工具面：开关关 → 拒绝不出执行器（审计 denied 行落账）") {
    DesktopWriteGate.switchOverride = Some(false)
    installFakeExec()
    var executed = 0
    DesktopWrite.install(new DesktopWrite.Executor:
      def focus(t: DesktopWrite.TargetSpec) = IO { executed += 1; Right(DesktopWrite.ExecOutcome("uia", "")) }
      def click(t: DesktopWrite.TargetSpec, x: Option[Int], y: Option[Int], c: Option[String], b: String) =
        IO.pure(Left("unreachable"))
      def typeText(t: DesktopWrite.TargetSpec, r: String) = IO.pure(Left("unreachable"))
      def keySequence(s: String) = IO.pure(Left("unreachable"))
      def scroll(t: DesktopWrite.TargetSpec, d: String, a: Int) = IO.pure(Left("unreachable"))
      def probeForbidden(spec: DesktopWrite.TargetSpec) = IO.pure(None))
    DesktopTypeTool
      .call(inputOf("app" -> "notepad".asJson, "text" -> "cubu-probe".asJson), ctx)
      .map { r =>
        assert(r.isLeft, "write verb must be refused while switch is off")
        val row = auditRows.lastOption.getOrElse(fail("no audit row"))
        assertEquals(row("result").flatMap(_.asString), Some("denied"))
        assertEquals(row("code").flatMap(_.asString), Some(DesktopWriteGate.CodeSwitchOff))
        assertEquals(executed, 0, "executor must never run when denied")
      }
  }

  test("工具面：宿主目标 → HOST-PROTECTED 先于执行器（负控；假执行器可达也不许跑）") {
    installFakeExec()
    var executed = 0
    DesktopWrite.install(new DesktopWrite.Executor:
      def focus(t: DesktopWrite.TargetSpec) = IO { executed += 1; Right(DesktopWrite.ExecOutcome("uia", "")) }
      def click(t: DesktopWrite.TargetSpec, x: Option[Int], y: Option[Int], c: Option[String], b: String) =
        IO.pure(Left("unreachable"))
      def typeText(t: DesktopWrite.TargetSpec, r: String) = IO.pure(Left("unreachable"))
      def keySequence(s: String) = IO.pure(Left("unreachable"))
      def scroll(t: DesktopWrite.TargetSpec, d: String, a: Int) = IO.pure(Left("unreachable"))
      def probeForbidden(spec: DesktopWrite.TargetSpec) = IO.pure(None))
    DesktopFocusTool
      .call(inputOf("app" -> "sbt".asJson), ctx)
      .map { r =>
        val msg = r.left.toOption.getOrElse(fail("host target must be refused")).message
        assert(msg.contains("HOST-PROTECTED"), msg)
        assertEquals(executed, 0)
        val row = auditRows.lastOption.getOrElse(fail("no audit row"))
        assertEquals(row("result").flatMap(_.asString), Some("denied"))
        assertEquals(row("code").flatMap(_.asString), Some(DesktopWriteGate.CodeHost))
      }
  }

  test("工具面：凭据形状键入 → 先于执行器拒绝；值本体零落账") {
    installFakeExec()
    DesktopTypeTool
      .call(inputOf("app" -> "notepad".asJson, "text" -> "password=hunter2".asJson), ctx)
      .map { r =>
        assert(r.isLeft)
        val row = auditRows.lastOption.getOrElse(fail("no audit row"))
        assertEquals(row("code").flatMap(_.asString), Some(DesktopWriteGate.CodeForbidden))
        val target = row("target").getOrElse(fail("no target"))
        assertEquals(target.hcursor.downField("credentialShape").as[Boolean].toOption, Some(true))
        assertEquals(target.hcursor.downField("chars").as[Int].toOption, Some(16))
        assert(!row.asJson.noSpaces.contains("hunter2"), "payload value must never hit the audit log")
      }
  }

  test("工具面：放行路径 → 假执行器执行＋ok 审计＋熔断记账（第 1 次）") {
    installFakeExec()
    DesktopTypeTool
      .call(inputOf("app" -> "notepad".asJson, "text" -> "cubu-probe".asJson), ctx)
      .flatMap { r =>
        assert(r.isRight, s"expected success, got $r")
        val snap = DesktopWriteGate.DesktopWriteBreaker.snapshot(sid)
        assertEquals(snap.approved, 1)
        assertEquals(snap.consecFail, 0)
        val row = auditRows.lastOption.getOrElse(fail("no audit row"))
        assertEquals(row("result").flatMap(_.asString), Some("ok"))
        assertEquals(row("code").flatMap(_.asString), Some(DesktopWriteGate.CodeOk))
        assertEquals(row("sessionCount").flatMap(_.asNumber).flatMap(_.toInt), Some(1))
        IO.unit
      }
  }

  test("工具面：熔断上限生效——3 次放行后第 4 次拒绝（BLOCKER-SESSION-LIMIT，零执行）") {
    installFakeExec()
    val call = DesktopTypeTool.call(inputOf("app" -> "notepad".asJson, "text" -> "cubu-probe".asJson), ctx)
    List.fill(3)(call).sequence.flatMap { rs =>
      assert(rs.forall(_.isRight), s"first three must pass: $rs")
      call.flatMap { r4 =>
        assert(r4.isLeft, "4th write must hit the session limit")
        assert(r4.left.toOption.exists(_.message.contains("写类熔断")), r4.toString)
        DesktopTypeTool
          .call(inputOf("app" -> "notepad".asJson, "text" -> "cubu-probe".asJson), ctx)
          .map { r =>
            assert(r.isLeft)
            assert(auditRows.count(r => r("result").flatMap(_.asString) == Some("denied")) >= 1)
          }
      }
    }
  }

  test("审计行红线：ok 行的 type target 只有计数，值本体零出现") {
    installFakeExec()
    DesktopTypeTool
      .call(inputOf("app" -> "notepad".asJson, "text" -> "TOPSECRETVALUE".asJson), ctx)
      .flatMap { _ =>
        val all = auditRows.map(_.asJson.noSpaces).mkString("\n")
        assert(!all.contains("TOPSECRETVALUE"), s"content leaked: $all")
        IO.unit
      }
  }

  // ══════════ 8. 急停面（cu-stage2 P2：作者侧一键；卡之前、熔断之前）══════════

  test("急停全局：killAll → 全部会话 WRITE-KILL-ALL，且优先于熔断档") {
    installFakeExec()
    // 先把会话推到熔断上限（3 次放行）
    val call = DesktopTypeTool.call(inputOf("app" -> "notepad".asJson, "text" -> "cubu-probe".asJson), ctx)
    List.fill(3)(call).sequence.flatMap { rs =>
      assert(rs.forall(_.isRight))
      DesktopWriteGate.KillSwitch.stopAll()
      assertEquals(
        DesktopWriteGate.KillSwitch.blockedCode(sid),
        Some(DesktopWriteGate.KillSwitch.CodeKillAll),
        "kill-all must outrank the breaker"
      )
      call.map { r =>
        assert(r.isLeft, "write must be refused while kill-all is on")
        assert(r.left.toOption.exists(_.message.contains("WRITE-KILL-ALL")), r.toString)
        val row = auditRows.lastOption.getOrElse(fail("no audit row"))
        assertEquals(row("result").flatMap(_.asString), Some("denied"))
        assertEquals(row("code").flatMap(_.asString), Some(DesktopWriteGate.KillSwitch.CodeKillAll))
      }
    }
  }

  test("急停会话：stopSession 只冻结被点会话；解锁会话＝解除停手＋清熔断计数") {
    installFakeExec()
    val other = "cu-write-gate-other"
    DesktopWriteGate.KillSwitch.stopSession(sid)
    assertEquals(DesktopWriteGate.KillSwitch.blockedCode(sid), Some(DesktopWriteGate.KillSwitch.CodeKillSession))
    assertEquals(DesktopWriteGate.KillSwitch.blockedCode(other), None, "other sessions must be untouched")
    // 解锁：解除停手 + 清熔断（批准计数归零）
    DesktopWriteGate.DesktopWriteBreaker.recordApproved(sid)
    DesktopWriteGate.DesktopWriteBreaker.recordApproved(sid)
    DesktopWriteGate.KillSwitch.resumeSession(sid)
    DesktopWriteGate.DesktopWriteBreaker.clear(sid)
    assertEquals(DesktopWriteGate.KillSwitch.blockedCode(sid), None)
    assertEquals(DesktopWriteGate.DesktopWriteBreaker.snapshot(sid).approved, 0, "unlock must clear the breaker count")
    DesktopTypeTool
      .call(inputOf("app" -> "notepad".asJson, "text" -> "cubu-probe".asJson), ctx)
      .map(r => assert(r.isRight, "write must pass again after session unlock"))
  }

  test("急停解锁全局：resumeAll → 全部会话恢复（会话档未被点过时无残留）") {
    DesktopWriteGate.KillSwitch.stopAll()
    DesktopWriteGate.KillSwitch.stopSession("x1")
    DesktopWriteGate.KillSwitch.resumeAll()
    assertEquals(
      DesktopWriteGate.KillSwitch.blockedCode("x1"),
      Some(DesktopWriteGate.KillSwitch.CodeKillSession),
      "session stop must survive a global resume"
    )
    DesktopWriteGate.KillSwitch.resumeSession("x1")
    assertEquals(DesktopWriteGate.KillSwitch.blockedCode("x1"), None)
  }

  test("工具面：急停全局 → 拒绝零执行（假执行器不可达也不许跑）") {
    var executed = 0
    DesktopWrite.install(new DesktopWrite.Executor:
      def focus(t: DesktopWrite.TargetSpec) = IO { executed += 1; Right(DesktopWrite.ExecOutcome("uia", "")) }
      def click(t: DesktopWrite.TargetSpec, x: Option[Int], y: Option[Int], c: Option[String], b: String) =
        IO.pure(Left("unreachable"))
      def typeText(t: DesktopWrite.TargetSpec, r: String) = IO.pure(Left("unreachable"))
      def keySequence(s: String) = IO.pure(Left("unreachable"))
      def scroll(t: DesktopWrite.TargetSpec, d: String, a: Int) = IO.pure(Left("unreachable"))
      def probeForbidden(spec: DesktopWrite.TargetSpec) = IO.pure(None))
    DesktopWrite.Audit.install(row => IO { auditRows += row })
    auditRows.clear()
    DesktopWriteGate.KillSwitch.stopAll()
    DesktopFocusTool
      .call(inputOf("app" -> "notepad".asJson), ctx)
      .map { r =>
        assert(r.isLeft)
        assert(r.left.toOption.exists(_.message.contains("未出卡、未执行")), r.toString)
        assertEquals(executed, 0, "executor must never run under kill-all")
        val row = auditRows.lastOption.getOrElse(fail("no audit row"))
        assertEquals(row("code").flatMap(_.asString), Some(DesktopWriteGate.KillSwitch.CodeKillAll))
      }
  }

  test("面板聚合：snapshotAll 按会话排序返回双会话快照；stoppedSessions 列停手集") {
    DesktopWriteGate.DesktopWriteBreaker.recordApproved("b-session")
    DesktopWriteGate.DesktopWriteBreaker.recordApproved("a-session")
    DesktopWriteGate.DesktopWriteBreaker.recordApproved("a-session")
    DesktopWriteGate.DesktopWriteBreaker.recordExecuted("b-session", ok = false)
    DesktopWriteGate.KillSwitch.stopSession("b-session")
    val all = DesktopWriteGate.DesktopWriteBreaker.snapshotAll
    assertEquals(all.map(_._1), List("a-session", "b-session"), "sorted by session id")
    assertEquals(all.find(_._1 == "a-session").map(_._2.approved), Some(2))
    assertEquals(all.find(_._1 == "b-session").map(_._2.consecFail), Some(1))
    assertEquals(DesktopWriteGate.KillSwitch.stoppedSessions, List("b-session"))
  }

  // ══════════ 全部放行模式（cu-allow-all · 默认关；急停/宿主/开关优先；审计必写）══════════

  test("全部放行：默认关；enableAll/enableSession 两档作用域各自生效与复位") {
    assertEquals(DesktopWriteGate.AllowAll.isAll, false)
    assertEquals(DesktopWriteGate.AllowAll.isAllowed(sid), false)
    assertEquals(DesktopWriteGate.AllowAll.allowedSessionIds, Nil)

    DesktopWriteGate.AllowAll.enableSession(sid)
    assertEquals(DesktopWriteGate.AllowAll.isAll, false)
    assertEquals(DesktopWriteGate.AllowAll.isAllowed(sid), true)
    assertEquals(DesktopWriteGate.AllowAll.isAllowed("other-session"), false)
    assertEquals(DesktopWriteGate.AllowAll.allowedSessionIds, List(sid))

    DesktopWriteGate.AllowAll.enableAll()
    assertEquals(DesktopWriteGate.AllowAll.isAll, true)
    assertEquals(DesktopWriteGate.AllowAll.isAllowed("other-session"), true)

    DesktopWriteGate.AllowAll.disableSession(sid)
    assertEquals(DesktopWriteGate.AllowAll.isSessionAllowed(sid), false)
    assertEquals(DesktopWriteGate.AllowAll.isAllowed(sid), true, "global allow-all stays active")

    DesktopWriteGate.AllowAll.disableAll()
    assertEquals(DesktopWriteGate.AllowAll.isAll, false)
    assertEquals(DesktopWriteGate.AllowAll.isAllowed(sid), false)
  }

  test("全部放行关（默认）⇒ 卡前判定仍返回 Ask（弹确认卡）") {
    installFakeExec()
    DesktopWriteGate
      .preCardDecision(
        callerOk = true,
        verb = "desktop_type",
        input = inputOf("app" -> "notepad".asJson, "text" -> "hi".asJson),
        sessionId = sid
      )
      .map(res => assertEquals(res, DesktopWriteGate.PreCardOutcome.Ask))
  }

  test("全部放行开（全局 / 会话）⇒ 不弹卡直接放行（Allow），执行并写审计") {
    installFakeExec()
    DesktopWriteGate.AllowAll.enableSession(sid)
    for
      d1 <- DesktopWriteGate.preCardDecision(
        callerOk = true,
        verb = "desktop_type",
        input = inputOf("app" -> "notepad".asJson, "text" -> "hello".asJson),
        sessionId = sid
      )
      d2 <- DesktopWriteGate.preCardDecision(
        callerOk = true,
        verb = "desktop_type",
        input = inputOf("app" -> "notepad".asJson, "text" -> "hello".asJson),
        sessionId = "other-session"
      )
      execRes <- DesktopTypeTool.call(inputOf("app" -> "notepad".asJson, "text" -> "hello".asJson), ctx)
    yield
      assertEquals(d1, DesktopWriteGate.PreCardOutcome.Allow(DesktopWriteGate.CodeAllowAll))
      assertEquals(d2, DesktopWriteGate.PreCardOutcome.Ask, "session-scoped allow-all must not leak to other sessions")
      assert(execRes.isRight, s"expected execution ok, got $execRes")
      val row = auditRows.lastOption.getOrElse(fail("audit row must be written"))
      assertEquals(row("result").flatMap(_.asString), Some("ok"))
      assertEquals(row("code").flatMap(_.asString), Some(DesktopWriteGate.CodeOk))
  }

  test("定点负控：全部放行开 ＋ 急停中（全局/会话）⇒ 仍拒绝（急停优先于放行）") {
    installFakeExec()
    DesktopWriteGate.AllowAll.enableAll()
    DesktopWriteGate.KillSwitch.stopAll()
    for
      dAll <- DesktopWriteGate.preCardDecision(
        callerOk = true,
        verb = "desktop_click",
        input = inputOf("app" -> "notepad".asJson, "x" -> 1.asJson, "y" -> 2.asJson),
        sessionId = sid
      )
      _ = DesktopWriteGate.KillSwitch.resumeAll()
      _ = DesktopWriteGate.KillSwitch.stopSession(sid)
      dSess <- DesktopWriteGate.preCardDecision(
        callerOk = true,
        verb = "desktop_click",
        input = inputOf("app" -> "notepad".asJson, "x" -> 1.asJson, "y" -> 2.asJson),
        sessionId = sid
      )
    yield
      assertEquals(
        dAll.asInstanceOf[DesktopWriteGate.PreCardOutcome.Deny].code,
        DesktopWriteGate.KillSwitch.CodeKillAll
      )
      assertEquals(
        dSess.asInstanceOf[DesktopWriteGate.PreCardOutcome.Deny].code,
        DesktopWriteGate.KillSwitch.CodeKillSession
      )
  }

  test("定点负控：全部放行开 ＋ 宿主名单命中（静态与探针标题）⇒ 仍拒绝 HOST-PROTECTED") {
    DesktopWrite.install(new DesktopWrite.Executor:
      def focus(t: DesktopWrite.TargetSpec) = IO.pure(Left("unreachable"))
      def click(t: DesktopWrite.TargetSpec, x: Option[Int], y: Option[Int], c: Option[String], b: String) =
        IO.pure(Left("unreachable"))
      def typeText(t: DesktopWrite.TargetSpec, r: String) = IO.pure(Left("unreachable"))
      def keySequence(s: String) = IO.pure(Left("unreachable"))
      def scroll(t: DesktopWrite.TargetSpec, d: String, a: Int) = IO.pure(Left("unreachable"))
      def probeForbidden(spec: DesktopWrite.TargetSpec) =
        IO.pure(Some((DesktopWrite.TargetInfo("nebflow", Some(99L), "Stand Console", None), None))))
    DesktopWriteGate.AllowAll.enableAll()
    for
      dStatic <- DesktopWriteGate.preCardDecision(
        callerOk = true,
        verb = "desktop_click",
        input = inputOf("app" -> "stand".asJson, "x" -> 1.asJson, "y" -> 2.asJson),
        sessionId = sid
      )
      dProbe <- DesktopWriteGate.preCardDecision(
        callerOk = true,
        verb = "desktop_click",
        input = inputOf("app" -> "notepad".asJson, "x" -> 1.asJson, "y" -> 2.asJson),
        sessionId = sid
      )
    yield
      assertEquals(dStatic.asInstanceOf[DesktopWriteGate.PreCardOutcome.Deny].code, DesktopWriteGate.CodeHost)
      assertEquals(dProbe.asInstanceOf[DesktopWriteGate.PreCardOutcome.Deny].code, DesktopWriteGate.CodeHost)
  }

  test("定点负控：全部放行开 ＋ desktop.write.enabled=false ⇒ 仍拒绝 WRITE-SWITCH-OFF") {
    DesktopWriteGate.switchOverride = Some(false)
    DesktopWriteGate.AllowAll.enableAll()
    DesktopWriteGate
      .preCardDecision(
        callerOk = true,
        verb = "desktop_focus",
        input = inputOf("app" -> "notepad".asJson),
        sessionId = sid
      )
      .map(d => assertEquals(d.asInstanceOf[DesktopWriteGate.PreCardOutcome.Deny].code, DesktopWriteGate.CodeSwitchOff))
  }

  test("盾牌全局全部放行（safetyAutoAll=true）⇒ 写类动词（含 desktop_record）直接放行，急停/宿主仍拦") {
    installFakeExec()
    for
      dType <- DesktopWriteGate.preCardDecision(
        callerOk = true,
        verb = "desktop_type",
        input = inputOf("app" -> "notepad".asJson, "text" -> "hi".asJson),
        sessionId = sid,
        safetyAutoAll = true
      )
      dRec <- DesktopWriteGate.preCardDecision(
        callerOk = true,
        verb = "desktop_record",
        input = inputOf("frameMs" -> 1000.asJson),
        sessionId = sid,
        safetyAutoAll = true
      )
      _ = DesktopWriteGate.KillSwitch.stopAll()
      dKill <- DesktopWriteGate.preCardDecision(
        callerOk = true,
        verb = "desktop_click",
        input = inputOf("app" -> "notepad".asJson, "x" -> 1.asJson, "y" -> 2.asJson),
        sessionId = sid,
        safetyAutoAll = true
      )
    yield
      assertEquals(dType, DesktopWriteGate.PreCardOutcome.Allow(DesktopWriteGate.CodeAllowAll))
      assertEquals(dRec, DesktopWriteGate.PreCardOutcome.Allow(DesktopWriteGate.CodeAllowAll))
      assertEquals(
        dKill.asInstanceOf[DesktopWriteGate.PreCardOutcome.Deny].code,
        DesktopWriteGate.KillSwitch.CodeKillAll
      )
  }

end DesktopWriteGateSpec
