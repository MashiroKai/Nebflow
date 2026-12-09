package nebflow.cli

import cats.effect.unsafe.implicits.global
import nebflow.core.root.AccountRoot
import nebflow.shared.PathUtil

import java.io.ByteArrayOutputStream
import java.nio.file.Files

/**
 * 命名收拢（cli-account-rename）契约测试：
 *  1. 新名 `stand account switch` / `stand account migrate` 可用且离线归类；
 *  2. 旧名 `stand switch` / `stand migrate` 仍可用且向 stderr 打印「已改名，请用 …」提示（负控：新名不打印）；
 *  3. `stand --help` 将跨机迁移（pack/apply）、本机账号（account）与弃用别名（switch/migrate）分列，不再混排。
 */
class AccountCommandSpec extends munit.FunSuite:

  private def captureAll(f: => Unit): (String, String) =
    val outBuf = new ByteArrayOutputStream()
    val errBuf = new ByteArrayOutputStream()
    val outPs = new java.io.PrintStream(outBuf, true, "UTF-8")
    val errPs = new java.io.PrintStream(errBuf, true, "UTF-8")
    scala.Console.withOut(outPs) {
      scala.Console.withErr(errPs) {
        val (oldOut, oldErr) = (System.out, System.err)
        try
          System.setOut(outPs)
          System.setErr(errPs)
          f
        finally
          outPs.flush()
          errPs.flush()
          System.setOut(oldOut)
          System.setErr(oldErr)
      }
    }
    (outBuf.toString("UTF-8"), errBuf.toString("UTF-8"))

  private def runRouter(args: String*): (String, String, Int) =
    var code = 0
    val (out, err) = captureAll {
      code = CliRouter.run(args.toList).unsafeRunSync().code
    }
    (out, err, code)

  private def sectionBetween(full: String, header: String, nextHeaders: List[String]): String =
    val startIdx = full.indexOf(header)
    assert(startIdx >= 0, s"missing section '$header' in:\n$full")
    val after = full.substring(startIdx + header.length)
    val endIdx = nextHeaders.flatMap(h => Option(after.indexOf(h)).filter(_ >= 0)).minOption.getOrElse(after.length)
    after.substring(0, endIdx)

  test("新名可用：CommandRegistry 注册 account 组（switch / migrate）且离线归类"):
    val cmdOpt = CommandRegistry.get("account")
    assert(cmdOpt.isDefined, "account 命令组必须在 CommandRegistry 中注册")
    val cmd = cmdOpt.get
    // P1（账号数据隔离批 2026-12-06）：新增只读的 status 子命令（当前账号 + 有效根 + 隔离自检）。
    assertEquals(cmd.subcommands.map(_.name), List("status", "switch", "migrate"))
    cmd.subcommands.foreach { sc =>
      val pNames = sc.params.map(_.name)
      assert(pNames.contains("json"), s"account ${sc.name} 必须支持 --json")
      if sc.name != "status" then assert(pNames.contains("force"), s"account ${sc.name} 必须支持 --force")
      assert(CliRouter.isOffline("account", sc.name), s"account ${sc.name} 必须归类为离线")
    }
    assert(
      cmd.subcommands.find(_.name == "migrate").exists(_.params.map(_.name).contains("dry-run")),
      "account migrate 必须支持 --dry-run 预演"
    )
    assert(CliRouter.isOfflineCommand("account"))

    val (helpOut, helpErr, helpCode) = runRouter("account", "--help")
    assertEquals(helpCode, 0)
    assert(helpOut.contains("account switch"), helpOut)
    assert(helpOut.contains("account migrate"), helpOut)
    assert(!helpOut.contains("deprecated"), s"新命令帮助不应带 deprecated 标记: $helpOut")
    assert(!helpErr.contains("已改名"), s"负控：新名 --help 不应输出改名提示: $helpErr")

  test("新名执行与负控：stand account migrate 可用且不打印弃用提示；旧名 stand migrate 仍可用且带提示"):
    val prevMachine = PathUtil.machineRoot
    val prevData = PathUtil.dataRoot
    val temp = os.Path(Files.createTempDirectory("cli-account-rename-spec-"), os.pwd)
    try
      PathUtil.setMachineRoot(temp)
      PathUtil.setDataRoot(temp)
      os.write(PathUtil.configJsonWritePath(temp), """{"port": 16138}""")
      AccountRoot.writeLayoutMarker(temp)

      // 新名：可用且无弃用提示（负控）
      val newRes = AccountCommand.subcommands
        .find(_.name == "migrate")
        .get
        .run(CliContext.offline(Map("json" -> "true")))
        .unsafeRunSync()
      newRes match
        case CliResult.Json(j) =>
          assertEquals(j.hcursor.downField("alreadyMigrated").as[Boolean], Right(true))
        case other => fail(s"expected Json, got $other")
      val (_, newErr, newCode) = runRouter("account", "migrate", "--json")
      assertEquals(newCode, 0, s"stand account migrate 应返回 0，实际 err=$newErr, direct=$newRes")
      assert(!newErr.contains("已改名"), s"负控：新名不得打印弃用提示，实际 stderr=$newErr")

      // 旧名：仍可用且打印一行「已改名，请用 stand account migrate」
      val (_, oldErr, oldCode) = runRouter("migrate", "--json")
      assertEquals(oldCode, 0, s"旧名 stand migrate 应仍可用并返回 0，实际 err=$oldErr")
      assert(oldErr.contains("已改名，请用 stand account migrate"), s"旧名必须打印改名提示到 stderr: $oldErr")
      val oldRes = MigrateCommand.subcommands.head.run(CliContext.offline(Map("json" -> "true"))).unsafeRunSync()
      oldRes match
        case CliResult.Json(j) =>
          assertEquals(j.hcursor.downField("alreadyMigrated").as[Boolean], Right(true))
        case other => fail(s"expected Json, got $other")
    finally
      PathUtil.setMachineRoot(prevMachine)
      PathUtil.setDataRoot(prevData)
      os.remove.all(temp)

  test("旧名 stand switch 仍打印「已改名，请用 stand account switch」且帮助标为弃用"):
    val (helpOut, _, helpCode) = runRouter("switch", "--help")
    assertEquals(helpCode, 0)
    assert(helpOut.contains("[deprecated"), s"stand switch --help 必须标为弃用: $helpOut")
    assert(helpOut.contains("stand account switch"), helpOut)

    val (migHelpOut, _, migHelpCode) = runRouter("migrate", "--help")
    assertEquals(migHelpCode, 0)
    assert(migHelpOut.contains("[deprecated"), s"stand migrate --help 必须标为弃用: $migHelpOut")
    assert(migHelpOut.contains("stand account migrate"), migHelpOut)

    // 验证 SwitchCommand.subcommands.head.run 会先打印弃用提示（必须隔离根，绝不触碰宿主 ~/.stand 或 :6138）
    val prevMachine = PathUtil.machineRoot
    val prevData = PathUtil.dataRoot
    val temp = os.Path(Files.createTempDirectory("cli-switch-deprecation-spec-"), os.pwd)
    try
      PathUtil.setMachineRoot(temp)
      PathUtil.setDataRoot(temp)
      GatewayClient.resetPort()
      val switchSub = SwitchCommand.subcommands.head
      val (_, err) = captureAll {
        switchSub.run(CliContext.offline()).unsafeRunSync() match
          case CliResult.Error(_, code) => assertEquals(code, 1)
          case other => fail(s"隔离根无端口配置应由 PortRefusal 拒绝退出: $other")
      }
      assert(err.contains("已改名，请用 stand account switch"), s"SwitchCommand.run 必须打印改名提示: $err")
    finally
      GatewayClient.resetPort()
      PathUtil.setMachineRoot(prevMachine)
      PathUtil.setDataRoot(prevData)
      os.remove.all(temp)

  test("帮助不混排（含负控）：stand --help 将跨机迁移、本机账号与弃用别名分列"):
    val (out, _, code) = runRouter("--help")
    assertEquals(code, 0)

    val hostSec = sectionBetween(
      out,
      "Host migration (cross-machine):",
      List("Local account (offline):", "System commands (offline):")
    )
    assert(hostSec.contains("pack"), hostSec)
    assert(hostSec.contains("apply"), hostSec)
    assert(!hostSec.contains("account"), s"负控：跨机迁移区不得混入 account:\n$hostSec")
    assert(!hostSec.contains("switch"), s"负控：跨机迁移区不得混入 switch:\n$hostSec")
    assert(!hostSec.contains("migrate"), s"负控：跨机迁移区不得混入 migrate:\n$hostSec")

    val localAcctSec = sectionBetween(
      out,
      "Local account (offline):",
      List("System commands (offline):", "Gateway commands:")
    )
    assert(localAcctSec.contains("account"), localAcctSec)
    assert(!localAcctSec.contains("pack"), s"负控：本机账号区不得混入 pack:\n$localAcctSec")
    assert(!localAcctSec.contains("apply"), s"负控：本机账号区不得混入 apply:\n$localAcctSec")
    assert(!localAcctSec.linesIterator.exists(_.trim.startsWith("switch ")), s"负控：本机账号区不得混入旧 switch:\n$localAcctSec")
    assert(!localAcctSec.linesIterator.exists(_.trim.startsWith("migrate ")), s"负控：本机账号区不得混入旧 migrate:\n$localAcctSec")

    val sysOfflineSec = sectionBetween(
      out,
      "System commands (offline):",
      List("Gateway commands:", "Deprecated aliases:")
    )
    def hasCmd(sec: String, name: String): Boolean =
      sec.linesIterator.exists(l => l.trim == name || l.trim.startsWith(s"$name "))
    assert(!hasCmd(sysOfflineSec, "pack"), s"负控：系统离线区不得再混入 pack:\n$sysOfflineSec")
    assert(!hasCmd(sysOfflineSec, "apply"), s"负控：系统离线区不得再混入 apply:\n$sysOfflineSec")
    assert(!hasCmd(sysOfflineSec, "account"), s"负控：系统离线区不得再混入 account:\n$sysOfflineSec")
    assert(!hasCmd(sysOfflineSec, "switch"), s"负控：系统离线区不得再混入 switch:\n$sysOfflineSec")
    assert(!hasCmd(sysOfflineSec, "migrate"), s"负控：系统离线区不得再混入 migrate:\n$sysOfflineSec")

    val depSec = sectionBetween(out, "Deprecated aliases:", List("Global flags:"))
    assert(depSec.contains("switch") && depSec.contains("[deprecated"), depSec)
    assert(depSec.contains("migrate") && depSec.contains("[deprecated"), depSec)

  test("隔离防回归：SwitchCommand.run 隔离根无端口拒绝（不回落 6138）且 GatewayClient.readToken 跟随 dataRoot"):
    val prevMachine = PathUtil.machineRoot
    val prevData = PathUtil.dataRoot
    val temp = os.Path(Files.createTempDirectory("cli-switch-isolation-guard-"), os.pwd)
    try
      PathUtil.setMachineRoot(temp)
      PathUtil.setDataRoot(temp)
      GatewayClient.resetPort()

      // 1) GatewayClient.readToken 必须跟随动态 dataRoot，绝不读宿主缓存 auth.json
      assertEquals(GatewayClient.readToken.unsafeRunSync(), None, "空隔离根不应读到宿主 auth.json")
      os.write.over(temp / "auth.json", "\"isolated-test-token\"")
      assertEquals(GatewayClient.readToken.unsafeRunSync(), Some("isolated-test-token"))

      // 2) SwitchCommand.run 在无端口声明的隔离根必须立即 PortRefusal 拒绝，绝不回落 6138 触发登出
      val switchSub = SwitchCommand.subcommands.head
      val (res, (_, err)) = {
        var r: CliResult = CliResult.ok
        val captured = captureAll {
          r = switchSub.run(CliContext.offline()).unsafeRunSync()
        }
        (r, captured)
      }
      res match
        case CliResult.Error(msg, code) =>
          assertEquals(code, 1)
          assert(msg.contains("6138") || msg.contains("--port"), s"应明确拒绝回落品牌缺省口: $msg")
        case other => fail(s"expected CliResult.Error(PortRefusal), got $other")
      assert(err.contains("已改名，请用 stand account switch"), err)
    finally
      GatewayClient.resetPort()
      PathUtil.setMachineRoot(prevMachine)
      PathUtil.setDataRoot(prevData)
      os.remove.all(temp)

end AccountCommandSpec
