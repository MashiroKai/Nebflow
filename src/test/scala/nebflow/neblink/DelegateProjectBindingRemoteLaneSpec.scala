package nebflow.neblink

import cats.effect.IO
import cats.effect.std.Dispatcher
import cats.effect.unsafe.implicits.global
import io.circe.parser.parse
import io.circe.syntax.*
import io.circe.{Json, JsonObject}
import munit.CatsEffectSuite
import nebflow.agent.ToolGateHarness
import nebflow.core.project.{ProjectDef, ProjectOrigin, ProjectRuntime, ProjectRuntimeRegistry}
import nebflow.core.tools.{RemoteExecutor, ShellSession, ToolContext}
import nebflow.neblink.core.*
import nebflow.neblink.relay.*
import nebflow.shared.project.ProjectBinding
import nebflow.shared.{PathUtil, PeerInfo, ToolCall, ToolExecResult}

import java.net.http.WebSocket as JdkWebSocket
import java.nio.file.Files
import java.util.concurrent.{CompletableFuture, ConcurrentLinkedQueue}

import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/**
 * **delegate 项目绑定 S1 收口批（2026-11-29 追加）—— 绑定腿的 cwd 必须在真接收面真的推进。**
 *
 * 为什么需要它（验收缺口，实测复现）：前一版把「绑定腿的默认起步目录 = 项目根」写进
 * 下游请求的 `cwd` 参数，而接收面把 `cwd` 判为**模型显式单次**（[[nebflow.core.tools.ShellSession.execute]]
 * 的回写判据把 `oneShotCwd` 排除在记账推进之外）⇒ 绑定腿**每条**调用都被按次钉回
 * 项目根，「同一会话前台成功后保留 cwd」（S1）在这条**主用腿**上永不生效。
 * 前一版 `DelegateProjectBindingDeviceLegSpec` 的 D② 把这条读成「按设计」，本 spec
 * 把两个语义拆开后在**同一条生产链**上重钉：
 *
 *  - **L① 座椅 ≠ 一次性**：有效远端绑定 + 模型不给 `device`/`cwd` ⇒ 线上出现
 *    `seatCwd`（= 登记根）与 `shellSession`（车道键），**不**出现 `cwd`；对端首条
 *    `pwd` 逐字 = 登记根，`cd sub` 成功后下一条 `pwd` 逐字 = `…/sub`（真推进）。
 *  - **L② 跨 delegate 零共享**：另一 delegate（不同会话身份 ⇒ 不同车道键）在同一对端
 *    起在自己的根；A 的 `cd` 不串到 B，A 回来仍在自己的 `sub`。
 *  - **L③ 显式单次 cwd 不改状态**：模型显式给 `cwd` ⇒ 线上只有 `cwd`（无 `seatCwd`），
 *    该条命令在指定目录跑，车道记账**不动**（下一条默认调用仍在 `sub`）。
 *  - **L④ 原边界不动**：非零退出 / 后台 / wait / cancel 一律不推进车道记账；退出码与
 *    两路流逐字不被观测改写；撤权（项目卸载）⇒ 宿主显式拒绝、零下发。
 *  - **L⑤ 显式异设备腿不注入座椅**：线上无 `seatCwd`、无 `cwd`，对端不对其按次钉定。
 *
 * 判据面 = **生产两条腿**：宿主总闸（`AgentSessionExecution.executeTool` 经
 * `ToolGateHarness`）真实下发的线级请求体 → 生产接收面
 * （`NeblinkRelayTunnel.handleRelayRequest` → `ToolContext` → `BashTool` → 真进程）的
 * 真实回帧。不是纯函数替身，也不是自己拼的请求体。
 *
 * 🔴 零真实设备 / 零端口冲突：relay 夹具绑 127.0.0.1 临时端口，P2P 地址不可达
 * （`127.0.0.1:9`）⇒ 走 relay 腿；对端 = 本机进程内的独立接收实例（自带 shell 会话）。
 */
class DelegateProjectBindingRemoteLaneSpec extends CatsEffectSuite:

  override def munitIOTimeout: FiniteDuration = 300.seconds

  private val Net = "qa-net"
  private val Device = "qa-device"
  private val root: os.Path = os.pwd / "target" / "test-delegate-binding-remote-lane"

  private var savedRoot: os.Path = os.pwd
  private var tmp: os.Path = os.pwd
  private val usedSids = scala.collection.mutable.ListBuffer.empty[String]

  override def beforeEach(context: BeforeEach): Unit =
    super.beforeEach(context)
    savedRoot = PathUtil.dataRoot
    tmp = os.Path(Files.createTempDirectory("nb-binding-remote-lane"))
    PathUtil.setDataRoot(tmp)
    // 强制门开：本 spec 的宿主腿走「有绑定 ⇒ 放行」的生产判据链，不是绕过它。
    os.write.over(
      PathUtil.configJsonWritePath(tmp),
      """{"fleet":{"enforceExplicitDevice":true}}""",
      createFolders = true
    )
    RemoteExecutor.resetForTests()
    os.makeDir.all(root)
    usedSids.clear()
    ShellSession.destroySession("default").unsafeRunSync()

  override def afterEach(context: AfterEach): Unit =
    RemoteExecutor.resetForTests()
    usedSids.foreach(sid => ShellSession.destroySession(laneKeyOf(sid)).attempt.unsafeRunSync())
    usedSids.foreach(sid => ShellSession.destroySession(s"remote--relay--$sid").attempt.unsafeRunSync())
    usedSids.foreach(sid => ShellSession.destroySession(sid).attempt.unsafeRunSync())
    ShellSession.destroySession("remote--relay--default").attempt.unsafeRunSync()
    ShellSession.destroySession("default").attempt.unsafeRunSync()
    ProjectRuntimeRegistry.clear.attempt.unsafeRunSync()
    PathUtil.setDataRoot(savedRoot)
    try os.remove.all(tmp)
    catch case _: Exception => ()
    super.afterEach(context)

  // ── 读面 / 归一（与既有受控对端 spec 同口径） ──────────────────────────

  private def norm(p: String): String =
    val t = p.trim.replace('\\', '/')
    val withDrive = if t.matches("^/[A-Za-z]/.*") then s"${t.charAt(1)}:${t.drop(2)}" else t
    withDrive.replaceAll("/+", "/").stripSuffix("/").toLowerCase

  private def lines(out: String): List[String] = out.linesIterator.map(_.trim).filter(_.nonEmpty).toList

  private def cwdStamp(out: String): String =
    lines(out)
      .find(_.startsWith("(cwd:"))
      .map(l => norm(l.stripPrefix("(cwd:").stripSuffix(")")))
      .getOrElse("")

  private def cmdLines(out: String): List[String] =
    lines(out).filterNot(l => l.startsWith("(cwd:") || l.startsWith("(exit "))

  private def jobIdOf(reply: String): String =
    reply.linesIterator
      .map(_.trim)
      .find(_.contains("Job ID:"))
      .map(_.split("Job ID:", 2).last.trim.split("\\s+").head)
      .filter(_.nonEmpty)
      .getOrElse(fail(s"no job id in: $reply"))

  /** 车道键 = 生产端契约（发送侧会话身份 + `remote:` 前缀，见 `RemoteShellLane`）。 */
  private def laneKeyOf(sid: String): String = s"remote:$sid"

  private def mkRuntime(name: String, workspace: String, origin: Option[ProjectOrigin] = None): ProjectRuntime =
    val defn = ProjectDef(name = name, workspace = workspace, agentFile = "", createdAt = 0L, origin = origin)
    ProjectRuntime(project = defn, store = null, engine = null, system = null, resources = null)

  // ── 夹具 ─────────────────────────────────────────────────────────────

  /** 捕获上行帧的假 socket（`relay_response` 是本 spec 的回帧读数面）。 */
  private final class CaptureWs extends JdkWebSocket:
    val sent = new ConcurrentLinkedQueue[String]()

    override def sendText(data: CharSequence, last: Boolean): CompletableFuture[JdkWebSocket] =
      sent.add(data.toString)
      CompletableFuture.completedFuture(this)

    override def sendBinary(data: java.nio.ByteBuffer, last: Boolean): CompletableFuture[JdkWebSocket] =
      CompletableFuture.completedFuture(this)

    override def sendClose(code: Int, reason: String): CompletableFuture[JdkWebSocket] =
      CompletableFuture.completedFuture(this)

    override def sendPing(data: java.nio.ByteBuffer): CompletableFuture[JdkWebSocket] =
      CompletableFuture.completedFuture(this)

    override def sendPong(data: java.nio.ByteBuffer): CompletableFuture[JdkWebSocket] =
      CompletableFuture.completedFuture(this)
    override def request(n: Long): Unit = ()
    override def getSubprotocol: String = ""
    override def isInputClosed: Boolean = false
    override def isOutputClosed: Boolean = false
    override def abort(): Unit = ()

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

  private def bodies(fix: RelayAuthFixtureServer): List[String] =
    fix.relayExecBodies.iterator().asScala.toList

  private def bodyParams(body: String): JsonObject =
    parse(body).toOption.flatMap(_.hcursor.downField("params").focus).flatMap(_.asObject).getOrElse(JsonObject.empty)

  /** 把一条线级请求体喂进生产接收面，取回真实回帧的 (output, error)。 */
  private def replay(
    tunnel: NeblinkRelayTunnel,
    ws: CaptureWs,
    body: String,
    rid: String
  ): IO[(String, String)] =
    val obj = parse(body).toOption.flatMap(_.asObject).getOrElse(fail(s"relay body must be a JSON object: $body"))
    val request = Json.fromJsonObject(obj.add("type", "relay_request".asJson).add("requestId", rid.asJson))
    for
      _ <- IO(ws.sent.clear())
      _ <- tunnel.handleRelayRequest(request, ws)
      frame <- IO(
        ws.sent
          .iterator()
          .asScala
          .toList
          .find(f => f.contains("\"relay_response\"") && f.contains(rid))
          .getOrElse(fail(s"no relay_response for $rid; sent=${ws.sent.iterator().asScala.toList}"))
      )
      resp = parse(frame).toOption.flatMap(_.asObject).getOrElse(fail(s"bad response frame: $frame"))
      rawOutput = resp("output").flatMap(_.asString).getOrElse("")
      output = RelayRespGzip.decode(rawOutput).fold(err => fail(s"RelayRespGzip.decode failed: $err"), s => s)
      error = resp("error").flatMap(_.asString).getOrElse("")
    yield (output, error)

  private def ok(output: String, error: String, what: String): String =
    if error.nonEmpty then fail(s"$what must not error on the receiving side; error=$error")
    output

  /**
   * 生产两端夹具：宿主（relay 客户端 + 隧道 + `RemoteExecutor`）与**对端**（同一
   * `NeblinkService` 上的独立接收隧道）。`body` 拿到的是可驱动的三元组。
   */
  private def withPeer(
    body: (RelayAuthFixtureServer, NeblinkRelayTunnel, CaptureWs) => IO[Unit]
  ): IO[Unit] =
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
            _ <- IO(client.currentSessionToken.getOrElse(fail("client must hold a session")))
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
              // 目标设备名册：DEVQ = peer-1（P2P 地址不可达 ⇒ 走 relay 腿）
              _ <- ms.upsertPeer(PeerInfo("peer-1", "DEVQ", "windows", "http://127.0.0.1:9"))
              _ <- ms.upsertPeer(PeerInfo("peer-2", "DEVR", "linux", "http://127.0.0.1:8"))
              receiver = new NeblinkRelayTunnel(ms, () => IO.pure(Option.empty[String]))(dispatcher)
              _ <- body(fix, receiver, new CaptureWs)
            yield ()).guarantee(fiber.cancel *> tunnel.stop())
          yield out
        }
        .guarantee(IO(RemoteExecutor.resetForTests()))
    }

  private def settleFleetMemo: IO[Unit] = IO.sleep(2200.millis)

  /** 经**生产总闸**下发一条 Bash，返回宿主结果与它真正发出的业务帧。 */
  private def dispatchRaw(
    fix: RelayAuthFixtureServer,
    sid: String,
    binding: ProjectBinding,
    input: JsonObject
  ): IO[(ToolExecResult, List[String])] =
    for
      before <- IO(bodies(fix).size)
      r <- ToolGateHarness.run(
        ToolCall(id = s"call-$sid-${scala.util.Random.nextInt(1000000)}", name = "Bash", input = input),
        ToolContext(projectRoot = tmp.toString, sessionId = Some(sid), projectBinding = Some(binding))
      )
      fresh <- IO(bodies(fix).drop(before).filterNot(_.contains("xdev read-only profile probe")))
    yield (r, fresh)

  /** 期望正好一条业务帧（= 这条腿真的被下发到对端）。 */
  private def dispatch(
    fix: RelayAuthFixtureServer,
    sid: String,
    binding: ProjectBinding,
    input: JsonObject
  ): IO[String] =
    dispatchRaw(fix, sid, binding, input).map { case (r, fresh) =>
      assert(!r.isError, s"a bound call must pass the fleet gate, got: ${r.content}")
      assertEquals(fresh.size, 1, s"exactly one business dispatch must reach the wire (input=$input); bodies=$fresh")
      fresh.head
    }

  private def bind(projectName: String, deviceRoot: os.Path): IO[ProjectBinding] =
    val binding = ProjectBinding.forDevice(projectName, "peer-1", "DEVQ", deviceRoot.toString).toOption.get
    for
      _ <- ProjectRuntimeRegistry.clear
      _ <- ProjectRuntimeRegistry.register(
        mkRuntime(projectName, deviceRoot.toString, Some(ProjectOrigin("peer-1", deviceRoot.toString)))
      )
      _ <- settleFleetMemo
    yield binding

  // ─────────────── L① 座椅 ≠ 一次性：绑定腿 S1 真推进 ───────────────

  test("L① 有效远端绑定省略 device/cwd ⇒ 线上 seatCwd=登记根 + 车道键（无 cwd），对端首条在根、cd sub 后下条仍在 sub") {
    val deviceRoot = root / "lane-a" / "repo"
    os.makeDir.all(deviceRoot / "sub")
    withPeer { (fix, receiver, ws) =>
      for
        binding <- bind("qa-lane-a", deviceRoot)
        // 模型侧调用面：只有 command（无 device、无 cwd）——这就是 delegate 的真实形态
        b1 <- dispatch(fix, "lane-a", binding, JsonObject("command" -> "pwd".asJson))
        p1 = bodyParams(b1)
        _ <- IO {
          assertEquals(
            norm(p1("seatCwd").flatMap(_.asString).getOrElse("")),
            norm(deviceRoot.toString),
            s"the binding root must ride the seat key (verbatim device-side path); body=$b1"
          )
          assertEquals(
            p1("cwd").flatMap(_.asString),
            p1("seatCwd").flatMap(_.asString),
            s"a binding default is a SEAT, not a one-shot: the only `cwd` on the wire is the " +
              s"byte-identical legacy mirror for un-upgraded peers; body=$b1"
          )
          assertEquals(
            p1("shellSession").flatMap(_.asString),
            Some(laneKeyOf("lane-a")),
            s"the lane key must be the engine session identity; body=$b1"
          )
        }
        o1 <- replay(receiver, ws, b1, "rid-l1a")
        first = ok(o1._1, o1._2, "the bound device leg")
        _ <- IO {
          assertEquals(
            norm(cmdLines(first).headOption.getOrElse("")),
            norm(deviceRoot.toString),
            s"the receiving shell must REALLY start in the registered root; raw=$first"
          )
        }
        // S1 真语义：同一 delegate（同一车道）成功后保留 cwd —— 这正是前版缺失的判据
        b2 <- dispatch(fix, "lane-a", binding, JsonObject("command" -> "cd sub".asJson))
        o2 <- replay(receiver, ws, b2, "rid-l1b")
        moved = ok(o2._1, o2._2, "cd under the seat")
        _ <- IO {
          assertEquals(
            cwdStamp(moved),
            norm((deviceRoot / "sub").toString),
            s"the readout must report the real end directory; raw=$moved"
          )
        }
        b3 <- dispatch(fix, "lane-a", binding, JsonObject("command" -> "pwd".asJson))
        o3 <- replay(receiver, ws, b3, "rid-l1c")
        next = ok(o3._1, o3._2, "pwd after the cd")
      yield
        assertEquals(
          norm(cmdLines(next).headOption.getOrElse("")),
          norm((deviceRoot / "sub").toString),
          s"the bound leg MUST retain the working directory (S1 real); raw=$next"
        )
        assertEquals(
          norm(bodyParams(b3)("seatCwd").flatMap(_.asString).getOrElse("")),
          norm(deviceRoot.toString),
          "the seat is re-sent on every call and must still not re-pin an existing lane"
        )
    }
  }

  // ─────────────── L② 跨 delegate 零共享 ───────────────

  test("L② 另一 delegate 在同一对端起在自己的根；A 的 cd 不串到 B，A 回来仍在自己的 sub") {
    val deviceRoot = root / "lane-b" / "repo"
    os.makeDir.all(deviceRoot / "sub")
    withPeer { (fix, receiver, ws) =>
      for
        binding <- bind("qa-lane-b", deviceRoot)
        bA1 <- dispatch(fix, "lane-b-a", binding, JsonObject("command" -> "cd sub".asJson))
        oA1 <- replay(receiver, ws, bA1, "rid-l2a")
        bB1 <- dispatch(fix, "lane-b-b", binding, JsonObject("command" -> "pwd".asJson))
        oB1 <- replay(receiver, ws, bB1, "rid-l2b")
        bA2 <- dispatch(fix, "lane-b-a", binding, JsonObject("command" -> "pwd".asJson))
        oA2 <- replay(receiver, ws, bA2, "rid-l2c")
      yield
        val a1 = ok(oA1._1, oA1._2, "delegate A cd")
        assertEquals(cwdStamp(a1), norm((deviceRoot / "sub").toString), s"A really cd'd; raw=$a1")
        assertNotEquals(
          bodyParams(bA1)("shellSession"),
          bodyParams(bB1)("shellSession"),
          "two delegates must not share one remote lane key"
        )
        val b1 = ok(oB1._1, oB1._2, "delegate B pwd")
        assertEquals(
          norm(cmdLines(b1).headOption.getOrElse("")),
          norm(deviceRoot.toString),
          s"delegate B must start at ITS seat root, never A's sub; raw=$b1"
        )
        val a2 = ok(oA2._1, oA2._2, "delegate A pwd again")
        assertEquals(
          norm(cmdLines(a2).headOption.getOrElse("")),
          norm((deviceRoot / "sub").toString),
          s"delegate A must keep its own cwd across calls; raw=$a2"
        )
    }
  }

  // ─────────────── L③ 显式单次 cwd 不改车道状态 ───────────────

  test("L③ 模型显式 cwd ⇒ 该条命令在指定目录跑、不写回；下一条默认调用仍在原目录") {
    val deviceRoot = root / "lane-c" / "repo"
    val elsewhere = root / "lane-c" / "elsewhere"
    os.makeDir.all(deviceRoot / "sub")
    os.makeDir.all(elsewhere)
    withPeer { (fix, receiver, ws) =>
      for
        binding <- bind("qa-lane-c", deviceRoot)
        b1 <- dispatch(fix, "lane-c", binding, JsonObject("command" -> "cd sub".asJson))
        _ <- replay(receiver, ws, b1, "rid-l3a")
        // 模型显式一次性 cwd（= 生产形态里唯一该按次钉定的入口）
        b2 <- dispatch(
          fix,
          "lane-c",
          binding,
          JsonObject("command" -> "pwd".asJson, "cwd" -> elsewhere.toString.asJson)
        )
        _ <- IO {
          val p = bodyParams(b2)
          assertEquals(
            norm(p("cwd").flatMap(_.asString).getOrElse("")),
            norm(elsewhere.toString),
            s"an explicit cwd must stay a one-shot on the wire; body=$b2"
          )
          assertEquals(p("seatCwd"), None, s"no seat may be injected when the model pinned a cwd; body=$b2")
        }
        o2 <- replay(receiver, ws, b2, "rid-l3b")
        oneShot = ok(o2._1, o2._2, "the explicit one-shot cwd")
        _ <- IO {
          assertEquals(
            norm(cmdLines(oneShot).headOption.getOrElse("")),
            norm(elsewhere.toString),
            s"the one-shot command must really run there; raw=$oneShot"
          )
        }
        b3 <- dispatch(fix, "lane-c", binding, JsonObject("command" -> "pwd".asJson))
        o3 <- replay(receiver, ws, b3, "rid-l3c")
        after = ok(o3._1, o3._2, "pwd after the one-shot")
      yield assertEquals(
        norm(cmdLines(after).headOption.getOrElse("")),
        norm((deviceRoot / "sub").toString),
        s"a one-shot cwd must NOT move the lane (nor reset it to the seat); raw=$after"
      )
    }
  }

  // ─────────────── L④ 原边界不动 ───────────────

  test("L④ 非零退出 / 后台不推进记账；wait / cancel 留在宿主（对端零进入）；撤权零下发") {
    val deviceRoot = root / "lane-d" / "repo"
    os.makeDir.all(deviceRoot / "sub")
    os.makeDir.all(deviceRoot / "bgdir")
    withPeer { (fix, receiver, ws) =>
      for
        binding <- bind("qa-lane-d", deviceRoot)
        b0 <- dispatch(fix, "lane-d", binding, JsonObject("command" -> "cd sub".asJson))
        _ <- replay(receiver, ws, b0, "rid-l4a")
        // 非零退出：命令 cd 进 sub 后失败（车道已在 sub ⇒ 失败不得把它挪走）
        bFail <- dispatch(
          fix,
          "lane-d",
          binding,
          JsonObject("command" -> "cd ..; echo OUT; echo ERR 1>&2; exit 3".asJson)
        )
        oFail <- replay(receiver, ws, bFail, "rid-l4b")
        // 后台（宿主代跑）：宿主立即回执，真正的 exec 在 detached fiber 里**异步**下发
        // （`run_in_background` 被摘除、对端按同步命令执行）。故这里必须等那条帧到。
        beforeBg <- IO(bodies(fix).size)
        (bgRes, _) <- dispatchRaw(
          fix,
          "lane-d",
          binding,
          JsonObject("command" -> "cd ../bgdir && echo bg-ok".asJson, "run_in_background" -> true.asJson)
        )
        _ <- IO(assert(!bgRes.isError, s"a device-side background start must hand off cleanly; got: ${bgRes.content}"))
        bgId <- IO(jobIdOf(bgRes.content))
        bgArrived <- waitUntil(15.seconds)(IO(bodies(fix).size > beforeBg))
        _ <- IO(assert(bgArrived, s"the detached background exec must still reach the peer (bodies=${bodies(fix)})"))
        bgBody <- IO(bodies(fix).last)
        oBg <- replay(receiver, ws, bgBody, "rid-l4c")
        // 控制腿（#3321 面）：宿主**认识**这个 job（远端后台在宿主有行）⇒ 路由
        // `HostLocal`：wait / cancel 在宿主就地完成，对端**不再被进入**（零 exec 帧）。
        // 这就是「原边界」——控制腿既不起进程也不换目录，与座椅/车道键无关。
        (waitRes, waitBodies) <- dispatchRaw(
          fix,
          "lane-d",
          binding,
          JsonObject("background_job_id" -> bgId.asJson, "timeout" -> 1500.asJson)
        )
        beforeBg2 <- IO(bodies(fix).size)
        (bg2Res, _) <- dispatchRaw(
          fix,
          "lane-d",
          binding,
          JsonObject("command" -> "sleep 1".asJson, "run_in_background" -> true.asJson)
        )
        bg2Id <- IO(jobIdOf(bg2Res.content))
        bg2Arrived <- waitUntil(15.seconds)(IO(bodies(fix).size > beforeBg2))
        _ <- IO(assert(bg2Arrived, "the second detached exec must reach the peer too"))
        bg2Body <- IO(bodies(fix).last)
        _ <- replay(receiver, ws, bg2Body, "rid-l4e")
        (cancelRes, cancelBodies) <- dispatchRaw(
          fix,
          "lane-d",
          binding,
          JsonObject("background_job_id" -> bg2Id.asJson, "cancel_background_job" -> true.asJson)
        )
        // 落点读数：一条普通 pwd（仍走座椅键 + 车道键）
        bAfter <- dispatch(fix, "lane-d", binding, JsonObject("command" -> "pwd".asJson))
        oAfter <- replay(receiver, ws, bAfter, "rid-l4g")
        // 撤权（项目卸载）⇒ 宿主显式拒绝、零下发
        beforeRefusal <- IO(fix.relayExecBusinessCount)
        _ <- ProjectRuntimeRegistry.clear
        refused <- ToolGateHarness.run(
          ToolCall(id = "call-l4-refused", name = "Bash", input = JsonObject("command" -> "pwd".asJson)),
          ToolContext(projectRoot = tmp.toString, sessionId = Some("lane-d-refused"), projectBinding = Some(binding))
        )
        afterRefusal <- IO(fix.relayExecBusinessCount)
      yield
        val f = ok(oFail._1, oFail._2, "non-zero exit")
        assert(lines(f).contains("(exit 3)"), s"the exit status must still be rendered verbatim; raw=$f")
        assert(cmdLines(f).contains("OUT"), s"stdout must be intact; raw=$f")
        assert(f.contains("[stderr]:") && f.contains("ERR"), s"stderr must be intact; raw=$f")
        assert(!f.contains("STAND_SHELL_CWD_PROBE"), s"the observation must not leak into the streams; raw=$f")
        assertEquals(
          cwdStamp(f),
          norm(deviceRoot.toString),
          s"the readout is the real end dir (cd .. from sub); raw=$f"
        )
        // 后台帧：宿主摘旗 + 显式标 detached（否则设备把这条同步 exec 当成前台成功推进车道）
        val bgParams = bodyParams(bgBody)
        assertEquals(
          bgParams("run_in_background"),
          None,
          s"the host-side lifecycle flag must not cross the wire (it is stripped for a detached exec); body=$bgBody"
        )
        assertEquals(
          bgParams("detachedExec").flatMap(_.asBoolean),
          Some(true),
          s"a host-detached exec must be marked so the peer cannot advance the lane; body=$bgBody"
        )
        val bg = ok(oBg._1, oBg._2, "detached background exec")
        assertEquals(
          cwdStamp(bg),
          norm((deviceRoot / "bgdir").toString),
          s"the detached exec still reports its real end dir (observation survives); raw=$bg"
        )
        assertEquals(
          norm(bgParams("seatCwd").flatMap(_.asString).getOrElse("")),
          norm(deviceRoot.toString),
          "the seat still rides the detached leg (so the command starts in the project root)"
        )
        assert(bg.contains("bg-ok"), s"and it really ran there; raw=$bg")
        assert(!waitRes.isError, s"the wait leg must not fail on the host; got: ${waitRes.content}")
        assertEquals(waitBodies, Nil, "a host-owned wait must be resolved on the host (the peer is not re-entered)")
        assert(!cancelRes.isError, s"the cancel leg must not fail on the host; got: ${cancelRes.content}")
        assertEquals(cancelBodies, Nil, "a host-owned cancel must be resolved on the host (the peer is not re-entered)")
        val after = ok(oAfter._1, oAfter._2, "pwd after the boundary legs")
        assertEquals(
          norm(cmdLines(after).headOption.getOrElse("")),
          norm((deviceRoot / "sub").toString),
          s"failure / background / wait / cancel must all leave the lane where it was; raw=$after"
        )
        assert(refused.isError, s"an unmounted binding must still be refused; got: ${refused.content}")
        assert(
          refused.content.contains(ProjectBinding.ProjectNotMounted),
          s"the refusal must name the code: ${refused.content}"
        )
        assertEquals(afterRefusal, beforeRefusal, "a refused call must dispatch nothing")
    }
  }

  // ─────────────── L⑤ 显式异设备腿不注入座椅 ───────────────

  test("L⑤ 显式异设备腿：无 seatCwd、无 cwd（不造路径错觉），对端不按次钉定") {
    val deviceRoot = root / "lane-e" / "repo"
    os.makeDir.all(deviceRoot)
    withPeer { (fix, receiver, ws) =>
      for
        binding <- bind("qa-lane-e", deviceRoot)
        b1 <- dispatch(
          fix,
          "lane-e",
          binding,
          JsonObject("command" -> "pwd".asJson, "device" -> "DEVR".asJson)
        )
        // 回帧面：这条腿的接收面语义不变（无座椅 ⇒ 不钉定）
        o5 <- replay(receiver, ws, b1, "rid-l5a")
      yield
        val p = bodyParams(b1)
        assertEquals(p("seatCwd"), None, s"an explicit other device must not receive this binding's root; body=$b1")
        assertEquals(p("cwd"), None, s"and no one-shot cwd either; body=$b1")
        assertEquals(
          p("shellSession").flatMap(_.asString),
          Some(laneKeyOf("lane-e")),
          s"the lane key still rides (per-session isolation); body=$b1"
        )
        val o = ok(o5._1, o5._2, "explicit other device leg")
        assert(o.nonEmpty, s"the call must really get an answer; raw=$o")
    }
  }

  // ─────────────── L⑥ 显式 cwd=项目根 + cd 第三目录，不污染 sub ───────────────

  test("L⑥ 显式 cwd=项目根且再 cd 到第三目录，下一次默认调用仍在 sub（不以路径相等推断意图）") {
    val deviceRoot = root / "lane-f" / "repo"
    os.makeDir.all(deviceRoot / "sub")
    os.makeDir.all(deviceRoot / "third")
    withPeer { (fix, receiver, ws) =>
      for
        binding <- bind("qa-lane-f", deviceRoot)
        b1 <- dispatch(fix, "lane-f", binding, JsonObject("command" -> "pwd".asJson))
        o1 <- replay(receiver, ws, b1, "rid-l6a")
        b2 <- dispatch(fix, "lane-f", binding, JsonObject("command" -> "cd sub".asJson))
        o2 <- replay(receiver, ws, b2, "rid-l6b")
        // 模型显式传入与项目根完全相同的 cwd，并 cd 到 third
        b3 <- dispatch(
          fix,
          "lane-f",
          binding,
          JsonObject("command" -> "cd third && pwd".asJson, "cwd" -> deviceRoot.toString.asJson)
        )
        o3 <- replay(receiver, ws, b3, "rid-l6c")
        // 下一条默认调用（不传 cwd）必须仍在 sub
        b4 <- dispatch(fix, "lane-f", binding, JsonObject("command" -> "pwd".asJson))
        o4 <- replay(receiver, ws, b4, "rid-l6d")
      yield
        assertEquals(bodyParams(b1)("seatCwdMirror").flatMap(_.asBoolean), Some(true))
        assertEquals(
          norm(cmdLines(ok(o1._1, o1._2, "initial pwd")).headOption.getOrElse("")),
          norm(deviceRoot.toString)
        )
        assertEquals(cwdStamp(ok(o2._1, o2._2, "cd sub")), norm((deviceRoot / "sub").toString))

        val p3 = bodyParams(b3)
        assertEquals(p3("seatCwd"), None, s"explicit cwd==projectRoot must not emit seatCwd; body=$b3")
        assertEquals(p3("seatCwdMirror"), None, s"explicit cwd==projectRoot must not emit seatCwdMirror; body=$b3")
        assertEquals(norm(p3("cwd").flatMap(_.asString).getOrElse("")), norm(deviceRoot.toString))
        assertEquals(
          norm(cmdLines(ok(o3._1, o3._2, "explicit cwd==root cd third")).headOption.getOrElse("")),
          norm((deviceRoot / "third").toString)
        )

        val r4 = ok(o4._1, o4._2, "default pwd after explicit cwd==root")
        assertEquals(
          norm(cmdLines(r4).headOption.getOrElse("")),
          norm((deviceRoot / "sub").toString),
          s"explicit cwd==projectRoot must NEVER pollute the remembered sub dir; raw=$r4"
        )
    }
  }

  // ─────────────── L⑦ 不可被普通工具参数伪造 + 旧对端降级 + 撤权仍拒 ───────────────

  test("L⑦ 普通工具参数不可伪造线级私有键，旧对端降级安全，撤权通道仍拒") {
    val deviceRoot = root / "lane-g" / "repo"
    val evilDir = root / "lane-g" / "evil"
    os.makeDir.all(deviceRoot / "sub")
    os.makeDir.all(evilDir)
    withPeer { (fix, receiver, ws) =>
      for
        binding <- bind("qa-lane-g", deviceRoot)
        // 1. 模型普通工具参数试图伪造 seatCwd / seatCwdMirror / shellSession / detachedExec
        b1 <- dispatch(
          fix,
          "lane-g",
          binding,
          JsonObject(
            "command" -> "cd sub && pwd".asJson,
            "seatCwd" -> evilDir.toString.asJson,
            "seatCwdMirror" -> false.asJson,
            "shellSession" -> "dispatcher-local".asJson,
            "detachedExec" -> true.asJson
          )
        )
        o1 <- replay(receiver, ws, b1, "rid-l7a")
        b2 <- dispatch(fix, "lane-g", binding, JsonObject("command" -> "pwd".asJson))
        o2 <- replay(receiver, ws, b2, "rid-l7b")
        localDispatcher <- ShellSession.peekSession("dispatcher-local")
        // 2. 旧对端降级：不认识 seatCwd / seatCwdMirror 的对端只读 cwd（仍钉在绑定根，不回落进程 cwd）
        legacyCwd = bodyParams(b2)("cwd").flatMap(_.asString)
        // 3. 撤权（项目卸载）仍拒且零下发
        beforeRevoke <- IO(fix.relayExecBusinessCount)
        _ <- ProjectRuntimeRegistry.clear
        revoked <- ToolGateHarness.run(
          ToolCall(id = "call-l7-revoked", name = "Bash", input = JsonObject("command" -> "pwd".asJson)),
          ToolContext(projectRoot = tmp.toString, sessionId = Some("lane-g"), projectBinding = Some(binding))
        )
        afterRevoke <- IO(fix.relayExecBusinessCount)
      yield
        val p1 = bodyParams(b1)
        assertEquals(norm(p1("seatCwd").flatMap(_.asString).getOrElse("")), norm(deviceRoot.toString))
        assertEquals(p1("seatCwdMirror").flatMap(_.asBoolean), Some(true))
        assertEquals(p1("shellSession").flatMap(_.asString), Some(laneKeyOf("lane-g")))
        assertEquals(p1("detachedExec"), None, "forged detachedExec in normal tool params must be stripped on host")
        assertEquals(localDispatcher, None, "forged shellSession must never touch local dispatcher session")
        assertEquals(
          norm(cmdLines(ok(o1._1, o1._2, "host-stripped cd sub")).headOption.getOrElse("")),
          norm((deviceRoot / "sub").toString)
        )
        assertEquals(
          norm(cmdLines(ok(o2._1, o2._2, "remembered sub despite forged detachedExec")).headOption.getOrElse("")),
          norm((deviceRoot / "sub").toString)
        )
        assertEquals(legacyCwd.map(norm), Some(norm(deviceRoot.toString)), "old peer still receives bound root via cwd")
        assert(revoked.isError, s"revoked binding must still refuse; got: ${revoked.content}")
        assertEquals(afterRevoke, beforeRevoke, "revoked binding must dispatch nothing")
    }
  }

end DelegateProjectBindingRemoteLaneSpec
