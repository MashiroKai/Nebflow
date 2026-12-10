package nebflow.cli

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import nebflow.core.root.{AccountRoot, ActiveAccount}
import nebflow.shared.PathUtil

import java.nio.file.Files
import scala.collection.mutable.ListBuffer

/** 步骤 2 测试：`stand switch` 显式切号流程 + 后台任务拦截 + 每步失败回退到未登录层。 */
class SwitchCommandSpec extends munit.FunSuite:

  private val AcctA = ActiveAccount("sub-a", "a@example.com", "2026-12-02T00:00:00Z")
  private val AcctB = ActiveAccount("sub-b", "b@example.com", "2026-12-02T00:05:00Z")

  private def noopDeps(steps: ListBuffer[String]): SwitchCommand.SwitchDeps =
    SwitchCommand.SwitchDeps(
      isEngineRunning = () => IO { steps += "isEngineRunning"; true },
      checkTasks = () => IO { steps += "checkTasks"; Right(()) },
      logoutA = () => IO { steps += "logoutA"; Right(()) },
      stopEngine = () => IO { steps += "stopEngine"; Right(()) },
      startUnauthEngine = () => IO { steps += "startUnauthEngine"; Right(()) },
      stopUnauthEngine = () => IO { steps += "stopUnauthEngine" },
      loginBWeb = _ => IO { steps += "loginBWeb"; Right("b@example.com") },
      verifyPointerReady = () => IO { steps += "verifyPointerReady"; Right(AcctB) },
      startEngine = () => IO { steps += "startEngine"; Right(()) }
    )

  test("T1: CommandRegistry 注册 switch 命令且 CliRouter 归类为离线命令"):
    val cmd = CommandRegistry.get("switch")
    assert(cmd.isDefined, "switch 命令必须在 CommandRegistry 中注册")
    assert(cmd.get.subcommands.exists(_.name == "run"), "switch 必须有 run 子命令以支持裸 `stand switch`")
    val paramNames = cmd.get.subcommands.head.params.map(_.name)
    assert(paramNames.contains("force"), "必须支持 --force")
    assert(paramNames.contains("json"), "必须支持 --json")
    assert(CliRouter.isOfflineCommand("switch"), "switch 必须归类为离线命令（自行管理引擎生命周期）")

  test("T2: A 有在跑的后台任务且未传 --force ⇒ 默认拒绝并列出任务，零登出零停机"):
    val steps = ListBuffer.empty[String]
    val blocker = SwitchCommand.SwitchTaskBlocker(
      detail = "2 background task(s) still running: job-1:build-server, job-2:long-test",
      tasks = List("job-1:build-server", "job-2:long-test")
    )
    val deps = noopDeps(steps).copy(
      checkTasks = () => IO { steps += "checkTasks"; Left(blocker) }
    )
    val res = SwitchCommand.executeSwitch(Some("b@example.com"), force = false, json = false, deps).unsafeRunSync()
    res match
      case CliResult.Error(msg, code) =>
        assertEquals(code, 1)
        assert(msg.contains("job-1:build-server"), s"必须列出阻塞任务 job-1: $msg")
        assert(msg.contains("job-2:long-test"), s"必须列出阻塞任务 job-2: $msg")
        assert(msg.contains("--force"), s"必须提示 --force 出路: $msg")
      case other => fail(s"expected Error when tasks running, got $other")
    assertEquals(steps.toList, List("isEngineRunning", "checkTasks"), "被任务拦下时严禁执行登出/停机/登录")

  test("T3: 带 --force ⇒ 跳过任务阻塞检查，按 登出A → 停引擎 → 起未登录网关 → 网页登录B → 指针就位 → 停临时网关 → 重启引擎 顺序执行"):
    val steps = ListBuffer.empty[String]
    val deps = noopDeps(steps)
    val res = SwitchCommand.executeSwitch(Some("b@example.com"), force = true, json = false, deps).unsafeRunSync()
    res match
      case CliResult.Text(lines) =>
        val msg = lines.mkString("\n")
        assert(msg.contains("b@example.com"), s"成功消息应含目标账号: $msg")
      case other => fail(s"expected Text, got $other")
    assertEquals(
      steps.toList,
      List(
        "isEngineRunning",
        "logoutA",
        "stopEngine",
        "startUnauthEngine",
        "loginBWeb",
        "verifyPointerReady",
        "stopUnauthEngine",
        "startEngine"
      )
    )

  test("T4: Step 1 登出 A 失败 ⇒ 中止，不触发停引擎，明确告知引擎仍在运行且数据未动"):
    val steps = ListBuffer.empty[String]
    val deps = noopDeps(steps).copy(
      logoutA = () => IO { steps += "logoutA"; Left("logout failed: network timeout") }
    )
    val res = SwitchCommand.executeSwitch(Some("b@example.com"), force = false, json = false, deps).unsafeRunSync()
    res match
      case CliResult.Error(msg, code) =>
        assertEquals(code, 1)
        assert(msg.contains("logout failed"), msg)
        assert(!steps.contains("stopEngine"), "登出 A 失败后严禁停引擎")
        assert(!steps.contains("loginBWeb"), "登出 A 失败后严禁登录 B")
      case other => fail(s"expected Error, got $other")

  test("T5: Step 2 停引擎失败 ⇒ 明确停在未登录层，数据不动，不发起登录 B"):
    val steps = ListBuffer.empty[String]
    val deps = noopDeps(steps).copy(
      stopEngine = () => IO { steps += "stopEngine"; Left("refused by port owner") }
    )
    val res = SwitchCommand.executeSwitch(Some("b@example.com"), force = false, json = false, deps).unsafeRunSync()
    res match
      case CliResult.Error(msg, code) =>
        assertEquals(code, 1)
        assert(msg.contains("unauthenticated") || msg.contains("未登录"), s"应明确说明当前处于未登录层: $msg")
        assert(!steps.contains("loginBWeb"), "停引擎失败后严禁发起登录 B")
      case other => fail(s"expected Error, got $other")

  test("T6: Step 3 登录 B 失败 ⇒ 清理临时未登录网关，停在未登录层，指针保持为空且账号数据不动"):
    val prevMachine = PathUtil.machineRoot
    val temp = os.Path(Files.createTempDirectory("mt-switch-failb-"), os.pwd)
    try
      PathUtil.setMachineRoot(temp)
      val acctAData = temp / "accounts" / "sub-a" / "sessions"
      os.makeDir.all(acctAData)
      os.write(acctAData / "keep.txt", "a-data")
      val steps = ListBuffer.empty[String]
      val deps = noopDeps(steps).copy(
        loginBWeb = _ => IO { steps += "loginBWeb"; Left("web login cancelled or timed out") }
      )
      val res = SwitchCommand.executeSwitch(Some("b@example.com"), force = false, json = false, deps).unsafeRunSync()
      res match
        case CliResult.Error(msg, code) =>
          assertEquals(code, 1)
          assert(msg.contains("unauthenticated") || msg.contains("未登录"), s"应明确说明停在未登录层: $msg")
        case other => fail(s"expected Error, got $other")
      assert(steps.contains("stopUnauthEngine"), "登录 B 失败必须关闭临时未登录网关")
      assert(!steps.contains("startEngine"), "登录 B 失败不得启动引擎")
      assertEquals(AccountRoot.readPointer(temp), None, "最坏情况停在未登录层：指针必须为空")
      assertEquals(os.read(acctAData / "keep.txt"), "a-data", "账号 A 数据目录严禁被破坏")
    finally
      PathUtil.setMachineRoot(prevMachine)
      os.remove.all(temp)

  test("T7: Step 5 重启引擎失败 ⇒ 明确说明 B 已登录就位并提示 stand start"):
    val steps = ListBuffer.empty[String]
    val deps = noopDeps(steps).copy(
      startEngine = () => IO { steps += "startEngine"; Left("port 6138 bind error") }
    )
    val res = SwitchCommand.executeSwitch(Some("b@example.com"), force = false, json = false, deps).unsafeRunSync()
    res match
      case CliResult.Error(msg, code) =>
        assertEquals(code, 1)
        assert(msg.contains("stand start"), s"重启失败应提示运行 stand start: $msg")
        assert(msg.contains("b@example.com"), s"应指出 B 已就位: $msg")
      case other => fail(s"expected Error, got $other")

  private def fakeIdToken(sub: String, email: String): String =
    val hdr = java.util.Base64.getUrlEncoder.withoutPadding.encodeToString("""{"alg":"none"}""".getBytes("UTF-8"))
    val payload =
      java.util.Base64.getUrlEncoder.withoutPadding
        .encodeToString(s"""{"sub":"$sub","email":"$email"}""".getBytes("UTF-8"))
    s"$hdr.$payload.sig"

  test("T8: flat 根上 AccountStatus.render 识别真实登录态（layout=flat），未登录时仍为 None"):
    val temp = os.Path(Files.createTempDirectory("mt-flat-status-"), os.pwd)
    try
      os.makeDir.all(temp / "sessions")
      val unauth = nebflow.core.root.AccountStatus.render(temp)
      assertEquals(unauth.layer, "flat")
      assertEquals(unauth.accountSub, None)
      assert(unauth.ok)

      os.makeDir.all(temp / "neblink")
      val tok = fakeIdToken("sub-flat-1", "flat@example.com")
      os.write.over(
        temp / "neblink" / "device.json",
        s"""{"deviceId":"dev-1","logto":{"idToken":"$tok"}}"""
      )
      val signedIn = nebflow.core.root.AccountStatus.render(temp)
      assertEquals(signedIn.layer, "flat")
      assertEquals(signedIn.accountSub, Some("sub-flat-1"))
      assertEquals(signedIn.email, Some("flat@example.com"))
      assert(signedIn.ok)
    finally os.remove.all(temp)

  test("T9: flat 根上 checkSwitchLayout 提前拦截并给出 layout=flat 与 migrate/login 指引，不再 Step 4 假失败"):
    val temp = os.Path(Files.createTempDirectory("mt-flat-switch-guard-"), os.pwd)
    try
      os.makeDir.all(temp / "sessions")
      SwitchCommand.checkSwitchLayout(temp) match
        case Left(msg) =>
          assert(msg.contains("layout=flat"), msg)
          assert(msg.contains("stand account migrate"), msg)
          assert(msg.contains("stand logout") && msg.contains("stand login"), msg)
        case Right(()) => fail("expected flat layout to be rejected upfront before Step 1")
    finally os.remove.all(temp)

  test("T10: verifyPointerReadyFor 在 flat 根校验 neblink/device.json，在 accounts-v1 未登录根仍校验 active-account"):
    val flat = os.Path(Files.createTempDirectory("mt-flat-verify-"), os.pwd)
    val unauth = os.Path(Files.createTempDirectory("mt-unauth-verify-"), os.pwd)
    try
      os.makeDir.all(flat / "neblink")
      val tok = fakeIdToken("sub-flat-2", "b@example.com")
      os.write.over(
        flat / "neblink" / "device.json",
        s"""{"deviceId":"dev-2","logto":{"idToken":"$tok"}}"""
      )
      assertEquals(
        SwitchCommand.verifyPointerReadyFor(flat),
        Right(ActiveAccount("sub-flat-2", "b@example.com", ""))
      )

      os.write.over(unauth / "layout.json", """{"layout":"accounts-v1"}""")
      os.makeDir.all(unauth / "unauthenticated")
      assertEquals(
        SwitchCommand.verifyPointerReadyFor(unauth),
        Left("active-account pointer was not written after sign-in")
      )
    finally
      os.remove.all(flat)
      os.remove.all(unauth)
