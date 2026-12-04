package nebflow.agent

import cats.effect.std.Dispatcher
import cats.effect.unsafe.implicits.global
import cats.effect.{IO, Ref}
import io.circe.parser.parse
import io.circe.syntax.*
import io.circe.{Json, JsonObject}
import munit.CatsEffectSuite
import nebflow.core.project.{ProjectDef, ProjectOrigin, ProjectRuntime, ProjectRuntimeRegistry}
import nebflow.core.tools.{RemoteExecutor, ToolContext}
import nebflow.neblink.RelayAuthFixtureServer
import nebflow.neblink.core.*
import nebflow.neblink.relay.*
import nebflow.shared.project.ProjectBinding
import nebflow.shared.{PathUtil, PeerInfo, ToolCall, ToolExecResult}

import java.nio.file.Files

import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/**
 * **delegate 项目绑定 + S1 Shell cwd 批（2026-11-29）回归 —— 引擎路由门面（生产调用路径）。**
 *
 * 被钉的**生产链**：`AgentSessionExecution.executeTool`（= 模型工具调用的唯一总闸）→
 * 项目绑定再校验 / fleet 显式设备门 → 目标裁决（绑定设备 / 显式 device / 本机）→
 * `RemoteExecutor.execute`（真下发，读数取 relay 夹具的**线级请求体**）或本机
 * `BashTool`（读数取 `(cwd: …)` 实测前缀）。不是纯函数替身：断言的对象就是模型
 * 真实拿到的 `ToolExecResult` 与线上字节。
 *
 * 逐条对齐任务书判据：
 *  - **C① 绑定 ⇒ 目标 = 绑定设备**（未带 `device` 也**满足** fleet 强制门——授权来自
 *    派发方绑定，不是放宽开关）；
 *  - **C② 默认 cwd = 绑定的项目根**（本机绑定 = 本机 shell 起步目录；设备绑定 = 下发
 *    注入的单次 cwd，且**只在目标就是绑定设备时**注入）；
 *  - **C③ 零回退 / 零误投**：绑定失效（卸载/换设备/换根）⇒ 显式失败、命令零执行、
 *    零下发；
 *  - **C④ 未绑定仍按旧门**：开关开 + 无绑定 + 无 `device` ⇒ 逐字拒绝、零执行；
 *  - **C⑤ 显式异设备不串**：显式点名另一台设备时**不**注入绑定项目根、**不**受该
 *    绑定授权面约束（绑定已失效也照跑），且不使用本机绑定根当 cwd。
 *
 * 🔴 零真实设备：relay 夹具（`RelayAuthFixtureServer`，本仓既有 harness）+ 127.0.0.1
 * 不可达 peer（P2P 失败 ⇒ relay 腿成功）；不连生产项目、不用真实凭据、无真实模型请求。
 */
class DelegateProjectBindingGateSpec extends CatsEffectSuite:

  override def munitIOTimeout: FiniteDuration = 240.seconds

  private val Net = "qa-net"
  private val Device = "qa-device"
  private val root: os.Path = os.pwd / "target" / "test-delegate-binding-gate"

  private var savedRoot: os.Path = os.pwd
  private var tmp: os.Path = os.pwd

  /**
   * 生产总闸的最小宿主：`executeTool` 是 `protected`，该 trait 无抽象成员 ⇒ 直接混入即得
   * 「和 AgentCore 同一条代码路径」的可调用面（不复制任何工具/路由逻辑）。
   */
  private object Gate extends AgentSessionExecution:
    def run(call: ToolCall, ctx: ToolContext): IO[ToolExecResult] = executeTool(call, ctx)

  override def beforeEach(context: BeforeEach): Unit =
    super.beforeEach(context)
    savedRoot = PathUtil.dataRoot
    tmp = os.Path(Files.createTempDirectory("nb-binding-gate"))
    PathUtil.setDataRoot(tmp)
    // fleet 强制门（旧门）：本 spec 全程开启——无绑定的调用必须逐字被拒，有绑定必须放行。
    os.write.over(
      PathUtil.configJsonWritePath(tmp),
      """{"fleet":{"enforceExplicitDevice":true}}""",
      createFolders = true
    )
    RemoteExecutor.resetForTests()
    os.makeDir.all(root)

  override def afterEach(context: AfterEach): Unit =
    RemoteExecutor.resetForTests()
    PathUtil.setDataRoot(savedRoot)
    try os.remove.all(tmp)
    catch case _: Exception => ()
    super.afterEach(context)

  // ── 夹具 helpers ────────────────────────────────────────────────────

  private def waitUntil(timeout: FiniteDuration)(cond: IO[Boolean]): IO[Boolean] =
    IO.monotonic.flatMap { start =>
      def loop: IO[Boolean] =
        cond.flatMap { ok =>
          if ok then IO.pure(true)
          else
            IO.monotonic.flatMap { now =>
              if now - start > timeout then IO.pure(false) else IO.sleep(50.millis) *> loop
            }
        }
      loop
    }

  /** 强制门 2s 热读 memo 的确定性窗口（配置写好后等它过期，读数才必然是本 spec 的值）。 */
  private def settleFleetMemo: IO[Unit] = IO.sleep(2200.millis)

  private def norm(p: String): String = p.trim.replace('\\', '/')

  private def mkRuntime(name: String, workspace: String, origin: Option[ProjectOrigin] = None): ProjectRuntime =
    val defn = ProjectDef(name = name, workspace = workspace, agentFile = "", createdAt = 0L, origin = origin)
    // 本 spec 只消费 rt.project（revalidate 的判据源）；engine/store/system 与本批判据无关。
    ProjectRuntime(project = defn, store = null, engine = null, system = null, resources = null)

  private def bashCall(command: String, extra: (String, Json) = "" -> Json.Null): ToolCall =
    val base = JsonObject("command" -> command.asJson)
    val input = if extra._2.isNull then base else base.add(extra._1, extra._2)
    ToolCall(id = s"call-${scala.util.Random.nextInt(1000000)}", name = "Bash", input = input)

  private def uniqueSid(tag: String): String = s"gate-$tag-${scala.util.Random.nextInt(1000000)}"

  private def bodies(fix: RelayAuthFixtureServer): List[String] =
    fix.relayExecBodies.iterator().asScala.toList

  /** 线上请求体的 `params`（只读断言面，不解析语义）。 */
  private def paramsOf(body: String): JsonObject =
    parse(body).toOption.flatMap(_.hcursor.downField("params").focus).flatMap(_.asObject).getOrElse(JsonObject.empty)

  // ── C④ 未绑定：旧门逐字拒绝（零执行） ───────────────────────────────

  test("C④ 未绑定 + 无 device + 强制开关开 ⇒ 逐字拒绝、命令零执行（旧门零变化）") {
    val marker = tmp / "unbound-marker"
    val ctx = ToolContext(projectRoot = tmp.toString, sessionId = Some(uniqueSid("unbound")))
    for
      _ <- settleFleetMemo
      r <- Gate.run(bashCall(s"mkdir -p '$marker'"), ctx)
    yield
      assert(r.isError, s"an unbound call without device must be refused, got: ${r.content}")
      assert(
        r.content.startsWith("Bash refused: missing required `device` parameter"),
        s"the refusal must be the fleet policy text (verbatim), got: ${r.content}"
      )
      assert(r.content.contains("fleet.enforceExplicitDevice is ON"), r.content)
      assert(!os.exists(marker), s"the command must NOT have run: ${r.content}")
  }

  // ── C①/C② 绑定满足强制门 + 默认 cwd = 项目根（本机绑定，生产总闸） ──

  test("C①/C② 本机绑定 + 无 device + 强制开关开 ⇒ 放行且 cwd 逐字 = 项目根") {
    val projectRoot = root / "host-project"
    os.makeDir.all(projectRoot)
    val binding = ProjectBinding.local("qa-host-proj", "", projectRoot.toString).toOption.get
    val ctx = ToolContext(
      projectRoot = tmp.toString,
      sessionId = Some(uniqueSid("host")),
      projectBinding = Some(binding)
    )
    for
      _ <- ProjectRuntimeRegistry.clear
      _ <- ProjectRuntimeRegistry.register(mkRuntime("qa-host-proj", projectRoot.toString))
      _ <- settleFleetMemo
      r <- Gate.run(bashCall("pwd"), ctx)
      _ <- ProjectRuntimeRegistry.clear
    yield
      assert(!r.isError, s"a bound call must pass the fleet gate, got: ${r.content}")
      assert(
        norm(r.content).contains(norm(projectRoot.toString)),
        s"the shell must start in the bound project root; got:\n${r.content}"
      )
      assert(!r.content.contains("refused"), s"no refusal may appear: ${r.content}")
  }

  // ── C③ 绑定失效：显式失败、零执行、零下发 ───────────────────────────

  test("C③ 绑定失效（项目已卸载）⇒ 显式失败并点名 PROJECT_BINDING_NOT_MOUNTED，命令零执行") {
    val projectRoot = root / "gone-project"
    os.makeDir.all(projectRoot)
    val marker = tmp / "gone-marker"
    val binding = ProjectBinding.local("qa-gone", "", projectRoot.toString).toOption.get
    val ctx = ToolContext(
      projectRoot = tmp.toString,
      sessionId = Some(uniqueSid("gone")),
      projectBinding = Some(binding)
    )
    for
      _ <- ProjectRuntimeRegistry.clear // 绑定的项目**未挂载** = 撤权形态
      _ <- settleFleetMemo
      r <- Gate.run(bashCall(s"mkdir -p '$marker'"), ctx)
    yield
      assert(r.isError, s"an invalid binding must fail loudly, got: ${r.content}")
      assert(r.content.contains(ProjectBinding.ProjectNotMounted), s"the code must be named: ${r.content}")
      assert(r.content.contains("No host fallback"), s"the message must state the no-fallback rule: ${r.content}")
      assert(!os.exists(marker), s"zero execution on an invalid binding: ${r.content}")
  }

  test("C③ 绑定失效（项目根已换）⇒ PROJECT_BINDING_AUTHORIZATION_LOST，命令零执行") {
    val rootA = root / "moved-a"
    val rootB = root / "moved-b"
    os.makeDir.all(rootA)
    os.makeDir.all(rootB)
    val marker = tmp / "moved-marker"
    val binding = ProjectBinding.local("qa-moved", "", rootA.toString).toOption.get
    val ctx = ToolContext(
      projectRoot = tmp.toString,
      sessionId = Some(uniqueSid("moved")),
      projectBinding = Some(binding)
    )
    for
      _ <- ProjectRuntimeRegistry.clear
      _ <- ProjectRuntimeRegistry.register(mkRuntime("qa-moved", rootB.toString))
      _ <- settleFleetMemo
      r <- Gate.run(bashCall(s"mkdir -p '$marker'"), ctx)
      _ <- ProjectRuntimeRegistry.clear
    yield
      assert(r.isError, s"a moved root must fail loudly, got: ${r.content}")
      assert(r.content.contains(ProjectBinding.AuthorizationLost), s"the code must be named: ${r.content}")
      assert(!os.exists(marker), s"zero execution when authorization changed: ${r.content}")
  }

  // ── 跨设备（relay 夹具）：目标 / cwd 注入 / 显式异设备不串 ─────────────

  /** relay harness（本仓既有 fixture 形态）：peer 的 P2P 地址不可达 ⇒ 走 relay 腿成功。 */
  private def withRelay(body: (RelayAuthFixtureServer, NeblinkService) => IO[Unit]): IO[Unit] =
    IO.blocking(new RelayAuthFixtureServer()).flatMap { fix =>
      Dispatcher
        .parallel[IO]
        .use { dispatcher =>
          for
            ms <- NeblinkService.create(0, dispatcher)
            client = new NeblinkClient(
              NeblinkServerConfig(url = fix.url, networkId = Net, secret = "qa-secret"),
              0,
              identity = Some(IO.pure(DeviceIdentity(Device, "qa-host", "windows")))
            )
            _ <- client.login(Device, "qa-host", "windows", Nil)
            _ <- IO(client.currentSessionToken.getOrElse(fail("client must have a session")))
            _ <- ms.updateConfig(
              _.copy(
                enabled = true,
                neblinkServer = Some(NeblinkServerConfig(url = fix.url, networkId = Net, secret = "qa-secret"))
              )
            )
            tunnel = new NeblinkRelayTunnel(ms, () => IO(client.currentSessionToken))(dispatcher)
            _ = ms.setRelayClient(Some(client))
            _ = ms.setRelayTunnel(tunnel)
            fiber <- tunnel.connect().start
            out <- (for
              up <- waitUntil(5.seconds)(IO(tunnel.isAlive))
              _ <- IO(assert(up, s"relay tunnel must be up (attempts=${fix.relayAttempts})"))
              _ <- IO(RemoteExecutor.initialize(ms, dispatcher, Some(client)))
              _ <- ms.upsertPeer(PeerInfo("peer-1", "DEVQ", "windows", "http://127.0.0.1:9"))
              _ <- ms.upsertPeer(PeerInfo("peer-2", "DEVR", "linux", "http://127.0.0.1:8"))
              _ <- body(fix, ms)
            yield ()).guarantee(fiber.cancel *> tunnel.stop())
          yield out
        }
        .guarantee(IO(RemoteExecutor.resetForTests()))
    }

  test("C①/C②/C⑤ 跨设备：绑定设备即目标（注入绑定根）；显式 local / 显式异设备不串") {
    val deviceRoot = (root / "device-q" / "repo").toString
    val hostRoot = root / "host-side-project"
    os.makeDir.all(hostRoot)
    val deviceBinding = ProjectBinding.forDevice("qa-dev", "peer-1", "DEVQ", deviceRoot).toOption.get

    withRelay { (fix, ms) =>
      for
        // 本机身份**现读**（DeviceIdentity.loadOrCreate 在临时 dataRoot 里造一个；用它的
        // deviceName 才是「引擎认得的本机名」——绑定里的本机名必须与名册自指一致）。
        self <- ms.identity.attempt.map(_.toOption)
        hostBinding = ProjectBinding
          .local(
            "qa-local-bind",
            self.map(_.deviceName).filter(_.nonEmpty).getOrElse(self.map(_.deviceId).getOrElse("local")),
            hostRoot.toString
          )
          .toOption
          .get
        _ <- settleFleetMemo
        _ <- ProjectRuntimeRegistry.clear
        _ <- ProjectRuntimeRegistry.register(
          mkRuntime("qa-dev", hostRoot.toString, Some(ProjectOrigin("peer-1", deviceRoot)))
        )
        _ <- ProjectRuntimeRegistry.register(mkRuntime("qa-local-bind", hostRoot.toString))
        // ① 绑定设备：未带 device ⇒ 必须投到 DEVQ，并下发绑定根作 cwd（「默认 cwd 为项目根」）。
        r1 <- Gate.run(
          bashCall("pwd"),
          ToolContext(
            projectRoot = tmp.toString,
            sessionId = Some(uniqueSid("dev")),
            projectBinding = Some(deviceBinding)
          )
        )
        bus1 = fix.relayExecBusinessCount
        biz1 = bodies(fix).lastOption.getOrElse(fail("the bound device leg must reach the wire"))
        // ② 本机绑定 + 同名设备身份 ⇒ 本机执行（不得投错机器），cwd = 本机项目根。
        r2 <- Gate.run(
          bashCall("pwd"),
          ToolContext(
            projectRoot = tmp.toString,
            sessionId = Some(uniqueSid("hostbind")),
            projectBinding = Some(hostBinding)
          )
        )
        bus2 = fix.relayExecBusinessCount
        // ③ 设备绑定 + 显式 device="local" ⇒ 本机逃生门：零下发，且不拿设备盘路径当 cwd。
        r3 <- Gate.run(
          bashCall("pwd", "device" -> "local".asJson),
          ToolContext(
            projectRoot = tmp.toString,
            sessionId = Some(uniqueSid("explocal")),
            projectBinding = Some(deviceBinding)
          )
        )
        bus3 = fix.relayExecBusinessCount
        // ④ 绑定已失效 + 显式异设备 ⇒ 仍下发（不受绑定授权面约束），且**不**注入绑定根。
        _ <- ProjectRuntimeRegistry.clear
        r4 <- Gate.run(
          bashCall("pwd", "device" -> "DEVR".asJson),
          ToolContext(
            projectRoot = tmp.toString,
            sessionId = Some(uniqueSid("otherdev")),
            projectBinding = Some(deviceBinding)
          )
        )
        bus4 = fix.relayExecBusinessCount
        biz4 = bodies(fix).lastOption.getOrElse(fail("the explicit-device leg must reach the wire"))
      yield
        // ① 绑定设备真的被驱动，且线上 `seatCwd` = 绑定的项目根（设备盘路径，宿主不存在）；
        //    该根是**座椅**（会话首位起点），不再冒充模型显式单次 `cwd`（S1 收口批：一次性
        //    cwd 会抑制会话记账推进 ⇒ 绑定腿的「保留 cwd」永不成立，见 RemoteShellLane）。
        //    线上若出现 `cwd`，只允许是**逐字等于座椅**的旧面镜像（给未升级对端）。
        assert(!r1.isError, s"a bound device call must pass the fleet gate, got: ${r1.content}")
        assert(r1.content.contains("remote-ok"), s"the bound device leg must really execute there, got: ${r1.content}")
        assertEquals(bus1, 1, "exactly one business dispatch for the bound-device call")
        assertEquals(
          paramsOf(biz1).apply("seatCwd").flatMap(_.asString).map(norm),
          Some(norm(deviceRoot)),
          s"the dispatched seatCwd must be the binding root (device-side path, never the host's); body=$biz1"
        )
        assertEquals(
          paramsOf(biz1).apply("cwd").flatMap(_.asString),
          paramsOf(biz1).apply("seatCwd").flatMap(_.asString),
          s"any `cwd` on a bound leg must be the byte-identical legacy mirror of the seat; body=$biz1"
        )

        // ② 本机绑定：零新增下发，cwd = 本机项目根。
        assert(!r2.isError, s"a host binding must pass the fleet gate, got: ${r2.content}")
        assertEquals(bus2, bus1, "a host binding must NOT dispatch anywhere (self is not a peer)")
        assert(
          norm(r2.content).contains(norm(hostRoot.toString)),
          s"host shell must start in the bound root; got:\n${r2.content}"
        )

        // ③ 显式 local：零新增下发，cwd 不是设备盘路径。
        assert(!r3.isError, s"explicit device=local is a legal escape hatch, got: ${r3.content}")
        assertEquals(bus3, bus2, "explicit local must stay local (zero dispatch)")
        assert(
          !norm(r3.content).contains(norm(deviceRoot)),
          s"a device-side path must never be used as a host cwd; got:\n${r3.content}"
        )

        // ④ 显式异设备：真的下发（绑定失效也不拦），且不注入绑定根。
        assert(!r4.isError, s"an explicit other device is the caller's own choice, got: ${r4.content}")
        assert(
          r4.content.contains("remote-ok"),
          s"the explicit-device leg must really execute there, got: ${r4.content}"
        )
        assertEquals(bus4, bus3 + 1, "one business dispatch for the explicit-device call")
        assertEquals(
          paramsOf(biz4).apply("cwd").flatMap(_.asString),
          None,
          s"an explicit other device must NOT receive this binding's project root; body=$biz4"
        )
        assertEquals(
          paramsOf(biz4).apply("seatCwd").flatMap(_.asString),
          None,
          s"nor as a seat (the path does not exist on that machine); body=$biz4"
        )
    }
  }

  test("C⑥ 绑定失效时未传 device 被拒，但显式传入绑定同名 device=<name> 或 device=local 可行且不注入失效根") {
    val deviceRoot = (root / "device-stale" / "repo").toString
    val localRoot = root / "stale-local-ws"
    os.makeDir.all(localRoot)
    val staleBinding = ProjectBinding.forDevice("qa-stale", "peer-1", "DEVQ", deviceRoot).toOption.get
    val ctx = ToolContext(
      projectRoot = tmp.toString,
      sessionId = Some(uniqueSid("stale")),
      projectBinding = Some(staleBinding)
    )
    withRelay { (fix, _) =>
      for
        // 项目变为本机归属，导致远端绑定失效（PROJECT_BINDING_AUTHORIZATION_LOST）
        _ <- ProjectRuntimeRegistry.clear
        _ <- ProjectRuntimeRegistry.register(mkRuntime("qa-stale", localRoot.toString, origin = None))
        _ <- settleFleetMemo
        // ① 未传 device ⇒ 仍应拒绝（PROJECT_BINDING_AUTHORIZATION_LOST）
        rNoDev <- Gate.run(bashCall("echo blocked"), ctx)
        // ② 显式传入绑定同名 device="DEVQ" ⇒ 错误提示里的出路必须可行，且不注入失效的 boundRoot
        rSameDev <- Gate.run(bashCall("echo oneoff", "device" -> "DEVQ".asJson), ctx)
        bizAfterSame <- IO(bodies(fix))
        // ③ 显式传入 device="local" ⇒ 本地执行成功
        rLocal <- Gate.run(bashCall("pwd", "device" -> "local".asJson), ctx)
        _ <- ProjectRuntimeRegistry.clear
      yield
        assert(rNoDev.isError, s"default call with invalid binding must fail: ${rNoDev.content}")
        assert(rNoDev.content.contains(ProjectBinding.AuthorizationLost), rNoDev.content)

        assert(!rSameDev.isError, s"explicit device=DEVQ must succeed as one-off call: ${rSameDev.content}")
        assert(rSameDev.content.contains("remote-ok"), rSameDev.content)
        val lastBiz = bizAfterSame.last
        assertEquals(
          paramsOf(lastBiz).apply("cwd").flatMap(_.asString),
          None,
          s"stale binding root must NOT be injected into explicit one-off call: $lastBiz"
        )
        assertEquals(
          paramsOf(lastBiz).apply("seatCwd").flatMap(_.asString),
          None,
          s"stale binding seatCwd must NOT be injected: $lastBiz"
        )

        assert(!rLocal.isError, s"explicit device=local must succeed: ${rLocal.content}")
    }
  }
end DelegateProjectBindingGateSpec
