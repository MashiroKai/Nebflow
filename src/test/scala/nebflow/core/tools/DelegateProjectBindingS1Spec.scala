package nebflow.core.tools

import cats.effect.IO
import io.circe.JsonObject
import io.circe.syntax.*
import munit.CatsEffectSuite
import nebflow.core.delegate.DelegateRegistry
import nebflow.core.project.{
  ProjectBinding,
  ProjectDef,
  ProjectOrigin,
  ProjectRuntime,
  ProjectRuntimeRegistry,
  TargetEnvironment
}

import scala.concurrent.duration.*
import scala.util.Random

/**
 * **delegate 项目绑定 + S1 Shell cwd 批（2026-11-29）回归 —— 解析/授权/持久化/S1 面。**
 *
 * 逐条对齐任务书判据（本文件覆盖面；跨设备路由门与零误投见
 * `nebflow.agent.DelegateProjectBindingGateSpec`）：
 *
 *  - **S1-A②**：跨调用 `cd` 真的推进会话记账（改前「回读用旧目录」恒等旧值，`cd`
 *    永不生效）——读数一律取**生产链**（BashTool.call → ShellSession.execute →
 *    同 shell EXIT trap 侧信道），断言命令实际结束目录，不看模型自报；
 *  - **S1-A③**：显式单次 `cwd` 只作用于该条命令，**不**污染默认；
 *  - **S1-A④**：非零退出 / 后台 / 环境变量都不回写、不跨调用保留（退出码与 stdout/
 *    stderr 语义逐字不变，`(exit N)` 照旧出现）；
 *  - **S1-A⑤**：跨会话隔离（另一个 sessionId 从自己的起步目录开始）；
 *  - **绑定-B②**：绑定类型自身的判据面（本机根存在性 / 设备根只判形态 / 设备匹配 /
 *    环境行诚实降级）——纯函数，但它们是上面两条真路径被判的**同一份判据**；
 *  - **绑定-B③**：`revalidate` 对「卸载 / 换设备 / 换根」三条撤权形态逐条显式失败
 *    （授权面，消费点是 `executeToolInner` 的调用前闸）；
 *  - **绑定-B④**：delegate 记录落盘/读回逐字保真（续聊/复活腿复原同一绑定的载体）；
 *  - **绑定-B⑤**：`DelegateTool.resolveWorkspace` 生产解析腿真的产出绑定（项目名 +
 *    该设备上的项目根），设备腿在本机名册缺失时按登记 id 构造而不是落宿主。
 *
 * 🔴 零实例、零端口、零真实设备：只用一次性 `target/` 目录与短命令；不连生产项目。
 */
class DelegateProjectBindingS1Spec extends CatsEffectSuite:

  override def munitIOTimeout: FiniteDuration = 180.seconds

  private val root: os.Path = os.pwd / "target" / "test-delegate-binding-s1"

  // ── S1 读数面（与 NodeSeatCwdSpec 同款口径：工具自报的前缀行 + 命令行分离）──

  private def bashCall(input: JsonObject, ctx: ToolContext): IO[Either[String, String]] =
    BashTool.call(input, ctx).map(_.left.map(_.message))

  private def sid(tag: String): String = s"s1-binding-$tag-${Random.nextInt(1000000)}"

  /**
   * 路径比对面（**只用于断言，不参与产品判据**）：Windows 上有三种同义写法同时存在——
   * Java `os.Path` 给 `D:\a\b`、MINGW `pwd -W` 给 `D:/a/b`、MINGW `pwd` 给 `/d/a/b`。
   * 归一到 `d:/a/b`（小写、正斜杠、盘符 case）后逐字比较，避免让「同一个目录的三种
   * 写法」冒充行为差异。
   */
  private def norm(p: String): String =
    val t = p.trim.replace('\\', '/')
    val withDrive =
      if t.matches("^/[A-Za-z]/.*") then s"${t.charAt(1)}:${t.drop(2)}" else t
    withDrive.replaceAll("/+", "/").stripSuffix("/").toLowerCase

  private def lines(out: String): List[String] = out.linesIterator.map(_.trim).filter(_.nonEmpty).toList

  private def cwdStamp(out: String): String =
    lines(out)
      .find(_.startsWith("(cwd:"))
      .map(l => norm(l.stripPrefix("(cwd:").stripSuffix(")")))
      .getOrElse("")

  private def cmdLines(out: String): List[String] =
    lines(out).filterNot(l => l.startsWith("(cwd:") || l.startsWith("(exit "))

  private def seatCtx(seat: os.Path, session: String): ToolContext =
    ToolContext(projectRoot = seat.toString, sessionId = Some(session), sessionCwd = Some(seat.toString))

  // ─────────────────────────── S1：Shell cwd 语义 ───────────────────────────

  test("S1-A② 跨调用 cd 真的推进会话记账（生产链实测，不是再起 pwd 进程的旧值）") {
    val seat = root / "s1-cd"
    os.makeDir.all(seat / "sub")
    val ctx = seatCtx(seat, sid("cd"))
    for
      first <- bashCall(JsonObject("command" -> "cd sub".asJson), ctx)
      _ = assert(first.isRight, s"cd must succeed, got: ${first}")
      second <- bashCall(JsonObject("command" -> "pwd".asJson), ctx)
    yield
      val out = second.fold(e => fail(s"pwd must succeed, got: $e"), identity)
      assertEquals(
        norm(cmdLines(out).headOption.getOrElse("")),
        norm((seat / "sub").toString),
        s"`pwd` must be the directory the previous call cd'ed into; raw output:\n$out"
      )
      assertEquals(
        cwdStamp(out),
        norm((seat / "sub").toString),
        s"the tool's measured cwd stamp must advance too; raw output:\n$out"
      )
  }

  test("S1-A③ 显式单次 cwd 只作用于该条命令：读数是那个目录，默认位不污染") {
    val seat = root / "s1-oneshot"
    val other = root / "s1-oneshot-other"
    os.makeDir.all(seat)
    os.makeDir.all(other)
    val ctx = seatCtx(seat, sid("oneshot"))
    for
      withCwd <- bashCall(JsonObject("command" -> "pwd".asJson, "cwd" -> other.toString.asJson), ctx)
      after <- bashCall(JsonObject("command" -> "pwd".asJson), ctx)
    yield
      val one = withCwd.fold(e => fail(s"one-shot cwd must run, got: $e"), identity)
      assertEquals(
        norm(cmdLines(one).headOption.getOrElse("")),
        norm(other.toString),
        s"the one-shot call must run in the given dir; raw output:\n$one"
      )
      assertEquals(cwdStamp(one), norm(other.toString), "and its stamp must name that dir")
      val back = after.fold(e => fail(s"follow-up must run, got: $e"), identity)
      assertEquals(
        norm(cmdLines(back).headOption.getOrElse("")),
        norm(seat.toString),
        s"the session default must be untouched by the one-shot cwd; raw output:\n$back"
      )
  }

  test("S1-A④a 非零退出不回写默认位（读数如实、记账保持原值）") {
    val seat = root / "s1-exit"
    os.makeDir.all(seat / "gone")
    val ctx = seatCtx(seat, sid("exit"))
    for
      failed <- bashCall(JsonObject("command" -> "cd gone && false".asJson), ctx)
      after <- bashCall(JsonObject("command" -> "pwd".asJson), ctx)
    yield
      val f = failed.fold(e => fail(s"a non-zero exit is NOT a tool failure, got: $e"), identity)
      assert(lines(f).exists(_.startsWith("(exit ")), s"the exit status line must still be rendered; raw output:\n$f")
      assertEquals(
        cwdStamp(f),
        norm((seat / "gone").toString),
        s"the stamp reports where the command really ended; raw output:\n$f"
      )
      val out = after.fold(e => fail(s"follow-up must run, got: $e"), identity)
      assertEquals(
        norm(cmdLines(out).headOption.getOrElse("")),
        norm(seat.toString),
        s"a failed command must NOT move the session default; raw output:\n$out"
      )
  }

  test("S1-A④b 环境变量不跨调用保留（每条命令都是新 shell）") {
    val seat = root / "s1-env"
    os.makeDir.all(seat)
    val ctx = seatCtx(seat, sid("env"))
    for
      _ <- bashCall(JsonObject("command" -> "export STAND_S1_PROBE=7".asJson), ctx)
      after <- bashCall(JsonObject("command" -> "echo \"[${STAND_S1_PROBE:-absent}]\"; pwd".asJson), ctx)
    yield
      val out = after.fold(e => fail(s"echo must run, got: $e"), identity)
      assert(cmdLines(out).exists(_ == "[absent]"), s"env must not persist across calls; raw output:\n$out")
      assertEquals(
        norm(cmdLines(out).lastOption.getOrElse("")),
        norm(seat.toString),
        "and the cwd default is the seat (start of a fresh shell)"
      )
  }

  test("S1-A④c 后台（run_in_background）不回写会话默认 cwd") {
    val seat = root / "s1-bg"
    os.makeDir.all(seat / "bgdir")
    val ctx = seatCtx(seat, sid("bg"))
    for
      bg <- bashCall(JsonObject("command" -> "cd bgdir && echo bg-ok".asJson, "run_in_background" -> true.asJson), ctx)
      _ = assert(bg.isRight, s"background start must succeed, got: $bg")
      after <- bashCall(JsonObject("command" -> "pwd".asJson), ctx)
    yield
      val out = after.fold(e => fail(s"follow-up must run, got: $e"), identity)
      assertEquals(
        norm(cmdLines(out).headOption.getOrElse("")),
        norm(seat.toString),
        s"a backgrounded call must NOT move the session default; raw output:\n$out"
      )
  }

  test("S1-A⑤ 跨会话隔离：另一个会话从自己的起步目录开始，不吃别人的推进") {
    val seatA = root / "s1-iso-a"
    val seatB = root / "s1-iso-b"
    os.makeDir.all(seatA / "deep")
    os.makeDir.all(seatB)
    for
      moved <- bashCall(JsonObject("command" -> "cd deep".asJson), seatCtx(seatA, sid("iso-a")))
      _ = assert(moved.isRight, s"cd must succeed, got: $moved")
      other <- bashCall(JsonObject("command" -> "pwd".asJson), seatCtx(seatB, sid("iso-b")))
    yield
      val out = other.fold(e => fail(s"other session must run, got: $e"), identity)
      assertEquals(
        norm(cmdLines(out).headOption.getOrElse("")),
        norm(seatB.toString),
        s"会话记账必须按 sessionId 隔离; raw output:\n$out"
      )
      assert(!norm(out).contains(norm((seatA / "deep").toString)), s"no leak from the other session; raw output:\n$out")
  }

  // ─────────────────────── 绑定：类型判据 + 授权再校验 ───────────────────────

  test("绑定-B② 本机根判据 = 存在且是目录；设备根只判形态（绝不在宿主 stat）") {
    val live = root / "binding-live"
    os.makeDir.all(live)
    os.write.over(live / "a.txt", "x")

    assert(ProjectBinding.local("qa", "qa-host", live.toString).isRight, "an existing dir must bind")
    val missing = ProjectBinding.local("qa", "qa-host", (live / "nope").toString)
    assertEquals(missing.swap.toOption.map(_.code), Some(ProjectBinding.ProjectRootUnavailable))
    val notDir = ProjectBinding.local("qa", "qa-host", (live / "a.txt").toString)
    assertEquals(notDir.swap.toOption.map(_.code), Some(ProjectBinding.ProjectRootUnavailable))

    // 设备盘路径在宿主上**不存在**也必须能绑定：存在性由对端 shell 判定（fail-closed）。
    val deviceRoot = (root / "device-q" / "repo").toString
    assert(!os.exists(os.Path(deviceRoot)), "fixture precondition: the device-side path must not exist on this host")
    assert(ProjectBinding.forDevice("qa", "dev-q", "DEVQ", deviceRoot).isRight, "device path form is enough — no host stat")
    val relative = ProjectBinding.forDevice("qa", "dev-q", "DEVQ", "repo")
    assertEquals(relative.swap.toOption.map(_.code), Some(ProjectBinding.ProjectRootUnavailable))

    val b = ProjectBinding
      .forDevice("qa", "dev-q", "DEVQ", deviceRoot, TargetEnvironment("DEVQ", "macos", "Darwin 24", "bash 5.2"))
      .toOption
      .get
    assert(!b.isLocal, "an origin device other than self is not local")
    assert(b.matchesDevice("DEVQ") && b.matchesDevice("dev-q"), "the binding matches its own device name and id")
    assert(!b.matchesDevice("OTHER"), "explicit other device must not match")
  }

  test("绑定-B② 环境行：设备形态点名对端与「路径是那台机器的」；未测字段诚实降级") {
    val deviceRoot = (root / "device-q" / "repo").toString
    val measured = ProjectBinding
      .forDevice("qa", "dev-q", "DEVQ", deviceRoot, TargetEnvironment("DEVQ", "macos", "Darwin 24", "bash 5.2"))
      .toOption
      .get
    val line = ProjectBinding.renderEnvironmentLine(measured)
    assert(line.contains("'qa'"), s"the line must name the project: $line")
    assert(line.contains("DEVQ"), s"the line must name the device: $line")
    assert(line.contains(deviceRoot), s"the line must carry that device's root: $line")
    assert(line.contains("THAT device's absolute paths"), s"paths must be declared device-side: $line")
    assert(line.contains("bash 5.2") && line.contains("macos"), s"measured facts must be rendered: $line")

    val bare = ProjectBinding.forDevice("qa", "dev-q", "DEVQ", deviceRoot).toOption.get
    val bareLine = ProjectBinding.renderEnvironmentLine(bare)
    assert(
      bareLine.contains("OS/shell not measured yet"),
      s"absent measurements must say so, not guess the host: $bareLine"
    )
    assert(!bareLine.contains("platform="), s"no platform fact may be invented: $bareLine")
  }

  test("绑定-B③ revalidate：卸载 / 换设备 / 换根三条撤权形态逐条显式失败") {
    val wsA = root / "reval-a"
    val wsB = root / "reval-b"
    os.makeDir.all(wsA)
    os.makeDir.all(wsB)
    val selfDef = ProjectDef(name = "qa-reval", workspace = wsA.toString, agentFile = "", createdAt = 0L)
    val rtSelf = ProjectRuntime(project = selfDef, store = null, engine = null, system = null, resources = null)
    val localBinding = ProjectBinding.local("qa-reval", "qa-host", wsA.toString).toOption.get

    val deviceRoot = (root / "reval-device" / "repo").toString
    val deviceDef = selfDef.copy(name = "qa-reval-dev", origin = Some(ProjectOrigin("dev-q", deviceRoot)))
    val rtDevice = rtSelf.copy(project = deviceDef)
    val deviceBinding = ProjectBinding.forDevice("qa-reval-dev", "dev-q", "DEVQ", deviceRoot).toOption.get
    val otherDeviceBinding = ProjectBinding.forDevice("qa-reval-dev", "dev-r", "DEVR", deviceRoot).toOption.get

    val io = for
      _ <- ProjectRuntimeRegistry.clear
      _ <- ProjectRuntimeRegistry.register(rtSelf)
      ok <- ProjectBinding.revalidate(localBinding)
      _ <- ProjectRuntimeRegistry.unregister("qa-reval")
      gone <- ProjectBinding.revalidate(localBinding)
      _ <- ProjectRuntimeRegistry.register(rtSelf.copy(project = selfDef.copy(workspace = wsB.toString)))
      moved <- ProjectBinding.revalidate(localBinding)
      _ <- ProjectRuntimeRegistry.register(rtDevice)
      devOk <- ProjectBinding.revalidate(deviceBinding)
      devOther <- ProjectBinding.revalidate(otherDeviceBinding)
      _ <- ProjectRuntimeRegistry.clear
    yield (ok, gone, moved, devOk, devOther)

    io.map { case (ok, gone, moved, devOk, devOther) =>
      assertEquals(ok, Right(()), "a live, matching mount must validate")
      assertEquals(gone.left.map(_.code), Left(ProjectBinding.ProjectNotMounted), "unmounted = authorization gone")
      assertEquals(
        moved.left.map(_.code),
        Left(ProjectBinding.AuthorizationLost),
        "a moved project root = authorization changed"
      )
      assertEquals(devOk, Right(()), "a device binding matching the id card must validate")
      assertEquals(
        devOther.left.map(_.code),
        Left(ProjectBinding.AuthorizationLost),
        "another origin device = authorization changed"
      )
    }
  }

  test("绑定-B④ delegate 记录编解码逐字保真（续聊/复活腿复原同一绑定的载体）") {
    val deviceRoot = (root / "rec-device" / "repo").toString
    val binding = ProjectBinding
      .forDevice("qa-rec", "dev-q", "DEVQ", deviceRoot, TargetEnvironment("DEVQ", "linux", "Linux 6.1", "bash 5.1"))
      .toOption
      .get
    val rec = DelegateRegistry.Record(
      id = "delegate-qa-1a2b3c4d",
      executor = "builtin",
      cwd = deviceRoot,
      project = Some("qa-rec"),
      projectBinding = Some(binding),
      taskId = Some("42"),
      parentSessionId = "root-1",
      title = "binding round-trip",
      createdAt = 1L
    )
    val enc = io.circe.Encoder[DelegateRegistry.Record]
    val dec = io.circe.Decoder[DelegateRegistry.Record]
    val json = enc.apply(rec)
    assertEquals(
      dec.decodeJson(json).toOption.flatMap(_.projectBinding),
      Some(binding),
      s"the binding must survive the record codec; json=$json"
    )

    val dropped = io.circe.Json.fromJsonObject(json.asObject.get.remove("projectBinding"))
    assertEquals(
      dec.decodeJson(dropped).toOption.flatMap(_.projectBinding),
      None,
      "a key-less record must decode as None (old盘面 zero-migration), not disappear"
    )
  }

  test("绑定-B⑤ resolveWorkspace 生产解析腿真的产出绑定（本机项目 = 项目根 + 本机身份）") {
    val ws = root / "resolved-local"
    os.makeDir.all(ws)
    val defn = ProjectDef(name = "qa-resolve", workspace = ws.toString, agentFile = "", createdAt = 0L)
    val rt = ProjectRuntime(project = defn, store = null, engine = null, system = null, resources = null)
    val ctx = ToolContext(projectRoot = "")
    val io = for
      _ <- ProjectRuntimeRegistry.clear
      _ <- ProjectRuntimeRegistry.register(rt)
      res <- DelegateTool.resolveWorkspace(Some("qa-resolve"), ctx)
      _ <- ProjectRuntimeRegistry.clear
    yield res
    io.map { res =>
      res match
        case Right(DelegateTool.WorkspaceResolution.Local(_ws, Some("qa-resolve"), _, _, Some(binding))) =>
          assert(binding.isLocal, "a self-origin project binds to THIS machine")
          assertEquals(norm(binding.projectRoot), norm(ws.toString), "the binding root must be the project's real root")
          assertEquals(binding.project, "qa-resolve", "the binding must name the registered project")
        case other => fail(s"expected a Local resolution carrying a binding, got: $other")
    }
  }

  test("绑定-B⑤ 设备项目（本机名册缺失）= 按登记 id 构造绑定，不落宿主、不丢项目根") {
    val brain = root / "resolved-device-brain"
    os.makeDir.all(brain)
    val deviceRoot = (root / "resolved-device" / "repo").toString
    val defn = ProjectDef(
      name = "qa-resolve-dev",
      workspace = brain.toString,
      agentFile = "",
      createdAt = 0L,
      origin = Some(ProjectOrigin("dev-q", deviceRoot))
    )
    val rt = ProjectRuntime(project = defn, store = null, engine = null, system = null, resources = null)
    val ctx = ToolContext(projectRoot = "")
    val io = for
      _ <- ProjectRuntimeRegistry.clear
      _ <- ProjectRuntimeRegistry.register(rt)
      res <- DelegateTool.resolveWorkspace(Some("qa-resolve-dev"), ctx)
      _ <- ProjectRuntimeRegistry.clear
    yield res
    io.map { res =>
      res match
        case Right(
              DelegateTool.WorkspaceResolution.Local(
                _ws,
                Some("qa-resolve-dev"),
                sessionDevice,
                sessionDeviceWorkspace,
                Some(binding)
              )
            ) =>
          assert(!binding.isLocal, "a device-origin project must NOT bind to this machine")
          assertEquals(binding.deviceId, "dev-q", "the binding keeps the registered device id (no silent host fallback)")
          assertEquals(norm(binding.projectRoot), norm(deviceRoot), "the binding root is THAT device's path")
          assertEquals(sessionDevice, Some("dev-q"), "the session device context must be the same value (single source)")
          assertEquals(sessionDeviceWorkspace.map(norm), Some(norm(deviceRoot)))
        case other => fail(s"expected a Local resolution carrying a device binding, got: $other")
    }
  }
end DelegateProjectBindingS1Spec
