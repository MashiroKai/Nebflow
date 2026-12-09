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
import nebflow.shared.{PathUtil, PeerInfo, ToolCall}

import java.net.http.WebSocket as JdkWebSocket
import java.nio.file.Files
import java.util.concurrent.{CompletableFuture, ConcurrentLinkedQueue}

import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/**
 * **delegate 项目绑定 + S1 Shell cwd 批（2026-11-29）—— 受控隔离对端：真实接收 + 真实 shell 执行。**
 *
 * 为什么需要它（验收口径）：`DelegateProjectBindingGateSpec` 的跨设备面只断言**线上字节**
 * （`params.cwd` = 绑定根）。那条断言证明「发出了什么」，证明不了「对端收到后真的在哪儿
 * 执行」。本 spec 把**宿主真正下发的线级请求体**（`NeblinkClient.relayExec` 的信封，
 * 由 relay 夹具逐字节记录）原样喂进**生产接收面**
 * （`NeblinkRelayTunnel.handleRelayRequest` → `ToolContext(projectRoot, isRemoteExec,
 * sessionCwd = params.cwd)` → `BashTool.call` → 真进程），再从**真实回帧**读执行结果。
 * 对端 = 本机进程内的独立接收实例（自带 dataRoot、自带 shell 会话），不是真实生产设备、
 * 不连生产项目、零真实模型请求。
 *
 * 逐条对齐任务书判据（本文件覆盖面）：
 *  - **D①** 目标设备正确 + 首次 cwd = 登记根：宿主绑定腿下发恰好一次、对端实际起步目录
 *    逐字 = 登记根（读真 shell 的 `pwd`，不读请求体）；
 *  - **D②** 显式单次 `cwd`（本文件用它模拟「模型显式点名目录」那一路）在接收面是
 *    **按次钉定**（per-call）：它**不**改写对端会话记账，下一调用仍从会话记账目录起步
 *    ——同时 `(cwd: …)` 读数如实报出该命令真实结束目录（不假成功、不隐瞒）；
 *    ⚠ **绑定腿的座椅语义不在这里**（`seatCwd` 不按次钉定、S1 真推进）：那条判据在
 *    `DelegateProjectBindingRemoteLaneSpec` 的 L①（本文件只钉「一次性 cwd 不写回」）；
 *  - **D③** 无注入（显式异设备腿）时对端的**实测推进**真的生效，且随后的单次 `cwd` 腿
 *    不被该推进污染（一次 cwd / 异设备调用不串目录）；
 *  - **D④** 非零退出 / 后台 / wait / 观测失败（`exec` 取代 shell、命令自装 EXIT trap）
 *    一律**不**回写对端记账；退出码、stdout、stderr 逐字不被 cwd 观测改写；
 *  - **D⑤** 跨 delegate 隔离：两个绑定根不同的 delegate 在同一对端各自被钉在自己的根。
 *
 * 🔴 零端口冲突：只绑 127.0.0.1 临时端口（relay 夹具）与 `target/` 一次性目录。
 */
class DelegateProjectBindingDeviceLegSpec extends CatsEffectSuite:

  override def munitIOTimeout: FiniteDuration = 300.seconds

  private val Net = "qa-net"
  private val Device = "qa-device"
  private val root: os.Path = os.pwd / "target" / "test-delegate-binding-device-leg"

  private var savedRoot: os.Path = os.pwd
  private var tmp: os.Path = os.pwd

  override def beforeEach(context: BeforeEach): Unit =
    super.beforeEach(context)
    savedRoot = PathUtil.dataRoot
    tmp = os.Path(Files.createTempDirectory("nb-binding-device-leg"))
    PathUtil.setDataRoot(tmp)
    // 强制门开：本 spec 的宿主腿走「有绑定 ⇒ 放行」的生产判据链，不是绕过它。
    os.write.over(
      PathUtil.configJsonWritePath(tmp),
      """{"fleet":{"enforceExplicitDevice":true}}""",
      createFolders = true
    )
    RemoteExecutor.resetForTests()
    os.makeDir.all(root)
    // 接收面对端用自己的「默认」shell 会话（wire 上没有 session 身份）；每条用例从干净状态起。
    ShellSession.destroySession("default").unsafeRunSync()
    ShellSession.destroySession("remote--relay--default").unsafeRunSync()

  override def afterEach(context: AfterEach): Unit =
    RemoteExecutor.resetForTests()
    ShellSession.destroySession("default").attempt.unsafeRunSync()
    ShellSession.destroySession("remote--relay--default").attempt.unsafeRunSync()
    PathUtil.setDataRoot(savedRoot)
    try os.remove.all(tmp)
    catch case _: Exception => ()
    super.afterEach(context)

  // ── 夹具 ─────────────────────────────────────────────────────────────

  /** 捕获上行帧的假 socket（`relay_response` 是本 spec 的唯一读数面）。 */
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

  /** 生产接收面实例（未 connect()：本 spec 只吃 `handleRelayRequest` 这条入口）。 */
  private def withReceiver(body: (NeblinkRelayTunnel, CaptureWs) => IO[Unit]): IO[Unit] =
    Dispatcher.parallel[IO].use { dispatcher =>
      NeblinkService.create(0, dispatcher).flatMap { ms =>
        val tunnel = new NeblinkRelayTunnel(ms, () => IO.pure(Option.empty[String]))(dispatcher)
        body(tunnel, new CaptureWs)
      }
    }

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

  /** 宿主信封（`NeblinkClient.relayExec` 同形）：`{action, params, projectRoot}`。 */
  private def wireBody(params: (String, Json)*): String =
    Json
      .obj(
        "action" -> "Bash".asJson,
        "params" -> Json.fromJsonObject(JsonObject.fromIterable(params)),
        "projectRoot" -> root.toString.asJson
      )
      .noSpaces

  /** 把一条线级请求体喂进生产接收面，取回真实回帧的 (output, error)。 */
  private def replay(tunnel: NeblinkRelayTunnel, ws: CaptureWs, body: String, rid: String): IO[(String, String)] =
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
      output = RelayRespGzip.decode(rawOutput).getOrElse(fail(s"bad compressed output: $rawOutput"))
      error = resp("error").flatMap(_.asString).getOrElse("")
    yield (output, error)

  private def ok(output: String, error: String, what: String): String =
    if error.nonEmpty then fail(s"$what must not error on the receiving side; error=$error")
    output

  /** 后台受理回帧里的 job id（`[Background job started] Job ID: <id>`）。 */
  private def jobIdOf(reply: String): String =
    reply.linesIterator
      .map(_.trim)
      .find(_.contains("Job ID:"))
      .map(_.split("Job ID:", 2).last.trim.split("\\s+").head)
      .filter(_.nonEmpty)
      .getOrElse(fail(s"no job id in: $reply"))

  private def mkRuntime(name: String, workspace: String, origin: Option[ProjectOrigin] = None): ProjectRuntime =
    val defn = ProjectDef(name = name, workspace = workspace, agentFile = "", createdAt = 0L, origin = origin)
    // revalidate 的判据源只有 rt.project；engine/store/system 与本批判据无关。
    ProjectRuntime(project = defn, store = null, engine = null, system = null, resources = null)

  // ─────────────── D① 宿主下发 → 真实接收 → 真实 shell ───────────────

  test("D① 绑定腿下发恰好一次、对端真实起步目录逐字 = 登记根（读真 shell，不读请求体）") {
    val deviceRoot = root / "peer-disk" / "repo"
    val hostRoot = root / "host-brain"
    os.makeDir.all(deviceRoot / "sub")
    os.makeDir.all(hostRoot)
    val binding = ProjectBinding.forDevice("qa-e2e", "peer-1", "DEVQ", deviceRoot.toString).toOption.get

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
              _ <- waitUntil(5.seconds)(IO(tunnel.isAlive))
              _ <- IO(RemoteExecutor.initialize(ms, dispatcher, Some(client)))
              // 目标设备名册：DEVQ = peer-1（P2P 地址不可达 ⇒ 走 relay 腿）
              _ <- ms.upsertPeer(PeerInfo("peer-1", "DEVQ", "windows", "http://127.0.0.1:9"))
              _ <- ProjectRuntimeRegistry.clear
              _ <- ProjectRuntimeRegistry.register(
                mkRuntime("qa-e2e", hostRoot.toString, Some(ProjectOrigin("peer-1", deviceRoot.toString)))
              )
              _ <- IO.sleep(2200.millis) // 强制门 2s 热读 memo 的确定性窗口
              host <- ToolGateHarness.run(
                ToolCall(id = "call-e1", name = "Bash", input = JsonObject("command" -> "pwd".asJson)),
                ToolContext(projectRoot = tmp.toString, sessionId = Some("e1-host"), projectBinding = Some(binding))
              )
              _ <- IO(assert(!host.isError, s"a bound call must pass the fleet gate, got: ${host.content}"))
              bodies = fix.relayExecBodies.iterator().asScala.toList
              business = bodies.filterNot(_.contains("xdev read-only profile probe"))
              _ <- IO(
                assertEquals(business.size, 1, s"exactly one business dispatch to the bound device; bodies=$bodies")
              )
              wire = business.head
              wireCwd <- IO(
                parse(wire).toOption
                  .flatMap(_.hcursor.downField("params").downField("seatCwd").as[String].toOption)
                  .getOrElse(fail(s"the dispatch must carry the binding seat; wire=$wire"))
              )
              wireOneShot = parse(wire).toOption.flatMap(
                _.hcursor.downField("params").downField("cwd").as[String].toOption
              )
              wireLane = parse(wire).toOption.flatMap(
                _.hcursor.downField("params").downField("shellSession").as[String].toOption
              )
              // 接收面：把宿主真正发出的那条请求体原样执行（受控对端 = 本机进程内独立接收实例）
              recv <- replay(
                new NeblinkRelayTunnel(ms, () => IO.pure(Option.empty[String]))(dispatcher),
                new CaptureWs(),
                wire,
                "rid-e1"
              )
              (output, error) = recv
              _ <- ProjectRuntimeRegistry.clear
              _ <- ShellSession.destroySession("default")
            yield
              assertEquals(
                norm(wireCwd),
                norm(deviceRoot.toString),
                s"the wire seat must be the binding root; wire=$wire"
              )
              assertEquals(
                wireOneShot,
                Some(wireCwd),
                s"any `cwd` on a bound leg is only the seat's legacy mirror; wire=$wire"
              )
              assert(wireLane.exists(_.startsWith("remote:")), s"the dispatch must carry its lane key; wire=$wire")
              val o = ok(output, error, "the bound device leg")
              assertEquals(
                norm(cmdLines(o).headOption.getOrElse("")),
                norm(deviceRoot.toString),
                s"the receiving shell must REALLY start in the registered root; raw=$o"
              )
              assertEquals(cwdStamp(o), norm(deviceRoot.toString), s"and its readout must name that root; raw=$o")
            ).guarantee(fiber.cancel *> tunnel.stop())
          yield out
        }
        .guarantee(IO(RemoteExecutor.resetForTests()))
    }
  }

  // ─────────────── D② 按次钉定：不写回对端记账 ───────────────

  test("D② 显式单次 cwd 是按次钉定：cd 不残留到下一调用，读数如实报真实结束目录") {
    val deviceRoot = root / "pin" / "repo"
    os.makeDir.all(deviceRoot / "sub")
    withReceiver { (tunnel, ws) =>
      for
        // 对端会话由第一条**带**显式 cwd 的请求创建（模型显式点名目录这一路的形态）
        first <- replay(
          tunnel,
          ws,
          wireBody("command" -> "cd sub".asJson, "cwd" -> deviceRoot.toString.asJson),
          "rid-d2a"
        )
        second <- replay(
          tunnel,
          ws,
          wireBody("command" -> "pwd".asJson, "cwd" -> deviceRoot.toString.asJson),
          "rid-d2b"
        )
      yield
        val a = ok(first._1, first._2, "cd under a pinned cwd")
        assertEquals(
          cwdStamp(a),
          norm((deviceRoot / "sub").toString),
          s"the READOUT must report where the command really ended; raw=$a"
        )
        val b = ok(second._1, second._2, "pwd under a pinned cwd")
        assertEquals(
          norm(cmdLines(b).headOption.getOrElse("")),
          norm(deviceRoot.toString),
          s"a pinned call must NOT let the previous cd leak into the next call; raw=$b"
        )
    }
  }

  // ─────────────── D③ 无注入时实测推进，且不污染绑定腿 ───────────────

  test("D③ 异设备腿（无 cwd 注入）在对端实测推进；随后的单次 cwd 腿不受污染") {
    val deviceRoot = root / "drift" / "repo"
    val otherSeat = root / "other-seat"
    os.makeDir.all(deviceRoot / "sub")
    os.makeDir.all(otherSeat)
    withReceiver { (tunnel, ws) =>
      for
        seed <- replay(tunnel, ws, wireBody("command" -> "pwd".asJson, "cwd" -> deviceRoot.toString.asJson), "rid-d3a")
        // 无 cwd：模拟「显式点名另一台设备」那一路（宿主不注入绑定根）
        moved <- replay(tunnel, ws, wireBody("command" -> "cd sub".asJson), "rid-d3b")
        seen <- replay(tunnel, ws, wireBody("command" -> "pwd".asJson), "rid-d3c")
        // 再来一条**显式单次** cwd：仍逐字回到登记根（一次性不读会话记账）
        pinned <- replay(
          tunnel,
          ws,
          wireBody("command" -> "pwd".asJson, "cwd" -> deviceRoot.toString.asJson),
          "rid-d3d"
        )
      yield
        val s = ok(seed._1, seed._2, "seed")
        assertEquals(
          norm(cmdLines(s).headOption.getOrElse("")),
          norm(deviceRoot.toString),
          s"seed must run at the root; raw=$s"
        )
        val m = ok(moved._1, moved._2, "unpinned cd")
        assertEquals(cwdStamp(m), norm((deviceRoot / "sub").toString), s"the unpinned call really moved; raw=$m")
        val n = ok(seen._1, seen._2, "unpinned pwd")
        assertEquals(
          norm(cmdLines(n).headOption.getOrElse("")),
          norm((deviceRoot / "sub").toString),
          s"without injection the receiving side MUST advance (S1 real); raw=$n"
        )
        val p = ok(pinned._1, pinned._2, "pinned after drift")
        assertEquals(
          norm(cmdLines(p).headOption.getOrElse("")),
          norm(deviceRoot.toString),
          s"a one-shot cwd call must not be dragged by the drifted session; raw=$p"
        )
    }
  }

  // ─────────────── D④ 不回写 + 流/退出码不被观测改写 ───────────────

  test("D④ 非零退出 / 后台 / wait / 观测失败不写回；退出码与两路流逐字不被观测改写") {
    val seat = root / "exit" / "repo"
    os.makeDir.all(seat / "sub")
    os.makeDir.all(seat / "bgdir")
    withReceiver { (tunnel, ws) =>
      val zero = norm(seat.toString)
      for
        seed <- replay(tunnel, ws, wireBody("command" -> "pwd".asJson, "cwd" -> seat.toString.asJson), "rid-d4a")
        // 非零退出：无 cwd（写回面开启），命令 cd 进 sub 后失败
        failed <- replay(tunnel, ws, wireBody("command" -> "cd sub; echo OUT; echo ERR 1>&2; exit 3".asJson), "rid-d4b")
        afterFail <- replay(tunnel, ws, wireBody("command" -> "pwd".asJson), "rid-d4c")
        // 后台（run_in_background）：同样不写回
        bg <- replay(
          tunnel,
          ws,
          wireBody("command" -> "cd bgdir && echo bg-ok".asJson, "run_in_background" -> true.asJson),
          "rid-d4d"
        )
        bgId <- IO(jobIdOf(bg._1))
        afterBg <- replay(tunnel, ws, wireBody("command" -> "pwd".asJson), "rid-d4e")
        // wait（#3321 面）：wait 腿既不起进程也不换目录
        waited <- replay(tunnel, ws, wireBody("background_job_id" -> bgId.asJson, "timeout" -> 20000.asJson), "rid-d4f")
        // #3321 协调面（判据交叉点）：控制腿**不吃 cwd** —— 即使 wait 带着一条不存在的
        // cwd（绑定腿的生产形态：宿主对每条 Bash 都注入项目根），也必须照常工作。
        waitBogus <- replay(
          tunnel,
          ws,
          wireBody(
            "background_job_id" -> bgId.asJson,
            "cwd" -> (seat / "does-not-exist").toString.asJson,
            "timeout" -> 20000.asJson
          ),
          "rid-d4f2"
        )
        afterWait <- replay(tunnel, ws, wireBody("command" -> "pwd".asJson), "rid-d4g")
        // 观测失败 ①：exec 取代 shell（EXIT trap 不会跑）
        execd <- replay(
          tunnel,
          ws,
          wireBody("command" -> s"exec sh -c 'cd ${seat.toString.replace('\\', '/')} && echo via-exec'".asJson),
          "rid-d4h"
        )
        afterExec <- replay(tunnel, ws, wireBody("command" -> "pwd".asJson), "rid-d4i")
        // 观测失败 ②：命令自装 EXIT trap（覆盖观测 trap）
        own <- replay(
          tunnel,
          ws,
          wireBody("command" -> "trap 'echo own-trap' EXIT; cd sub; echo body".asJson),
          "rid-d4j"
        )
        afterOwn <- replay(tunnel, ws, wireBody("command" -> "pwd".asJson), "rid-d4k")
        // 取消（cancel 控制腿）：同样不吃 cwd、不动目录
        bg2 <- replay(
          tunnel,
          ws,
          wireBody("command" -> "sleep 5".asJson, "run_in_background" -> true.asJson),
          "rid-d4l"
        )
        bg2Id <- IO(jobIdOf(bg2._1))
        cancelled <- replay(
          tunnel,
          ws,
          wireBody(
            "background_job_id" -> bg2Id.asJson,
            "cancel_background_job" -> true.asJson,
            "cwd" -> (seat / "does-not-exist").toString.asJson
          ),
          "rid-d4m"
        )
        afterCancel <- replay(tunnel, ws, wireBody("command" -> "pwd".asJson), "rid-d4n")
      yield
        val s = ok(seed._1, seed._2, "seed")
        assertEquals(norm(cmdLines(s).headOption.getOrElse("")), zero, s"seed at the seat; raw=$s")

        val f = ok(failed._1, failed._2, "non-zero exit")
        assert(lines(f).contains("(exit 3)"), s"the exit status must still be rendered verbatim; raw=$f")
        assert(cmdLines(f).contains("OUT"), s"stdout must be intact; raw=$f")
        assert(f.contains("[stderr]:") && f.contains("ERR"), s"stderr must be intact; raw=$f")
        assert(!f.contains("STAND_SHELL_CWD_PROBE"), s"the observation must not leak into the streams; raw=$f")
        assertEquals(cwdStamp(f), norm((seat / "sub").toString), s"the readout is the real end dir; raw=$f")
        val a1 = ok(afterFail._1, afterFail._2, "pwd after non-zero")
        assertEquals(
          norm(cmdLines(a1).headOption.getOrElse("")),
          zero,
          s"a non-zero exit must NOT move the receiving session; raw=$a1"
        )

        assert(
          bg._1.contains("[Background job started]"),
          s"the background start must be acknowledged (its output goes to the ledger, not the reply); out=${bg._1} err=${bg._2}"
        )
        val a2 = ok(afterBg._1, afterBg._2, "pwd after background")
        assertEquals(
          norm(cmdLines(a2).headOption.getOrElse("")),
          zero,
          s"a backgrounded call must NOT move the receiving session; raw=$a2"
        )

        assert(waited._2.isEmpty, s"the wait leg must succeed; error=${waited._2}")
        assert(waited._1.contains("Background job"), s"the wait leg must report the job; raw=${waited._1}")
        assert(
          waitBogus._2.isEmpty,
          s"the control leg must NOT consume cwd (a bogus cwd may not fail a wait); error=${waitBogus._2}"
        )
        val a3 = ok(afterWait._1, afterWait._2, "pwd after wait")
        assertEquals(
          norm(cmdLines(a3).headOption.getOrElse("")),
          zero,
          s"a wait/cancel control leg must NOT move the directory; raw=$a3"
        )

        val e = ok(execd._1, execd._2, "exec-replaced shell")
        assert(cmdLines(e).contains("via-exec"), s"the command's own output must arrive; raw=$e")
        assert(!e.contains("STAND_SHELL_CWD_PROBE"), s"exec must not fake an observation; raw=$e")
        val a4 = ok(afterExec._1, afterExec._2, "pwd after exec")
        assertEquals(
          norm(cmdLines(a4).headOption.getOrElse("")),
          zero,
          s"an unobservable call must keep the old bookkeeping; raw=$a4"
        )

        val o = ok(own._1, own._2, "own EXIT trap")
        assert(cmdLines(o).contains("own-trap"), s"the command's own trap must still run; raw=$o")
        val a5 = ok(afterOwn._1, afterOwn._2, "pwd after own trap")
        assertEquals(
          norm(cmdLines(a5).headOption.getOrElse("")),
          zero,
          s"a command that overrode the probe trap must not advance the default; raw=$a5"
        )

        assert(
          cancelled._2.isEmpty,
          s"the cancel control leg must not error (a bogus cwd may not break a cancel); error=${cancelled._2}"
        )
        assert(
          cancelled._1.toLowerCase.contains("cancel"),
          s"the cancel leg must report an outcome; raw=${cancelled._1}"
        )
        val a6 = ok(afterCancel._1, afterCancel._2, "pwd after cancel")
        assertEquals(
          norm(cmdLines(a6).headOption.getOrElse("")),
          zero,
          s"a cancel control leg must NOT move the directory; raw=$a6"
        )
    }
  }

  // ─────────────── D⑤ 跨 delegate 隔离（同一对端） ───────────────

  test("D⑤ 两个绑定根不同的 delegate 在同一对端各自钉在自己的根（跨会话不串）") {
    val rootA = root / "deleg-a" / "repo"
    val rootB = root / "deleg-b" / "repo"
    os.makeDir.all(rootA / "sub")
    os.makeDir.all(rootB)
    withReceiver { (tunnel, ws) =>
      for
        a1 <- replay(tunnel, ws, wireBody("command" -> "cd sub".asJson, "cwd" -> rootA.toString.asJson), "rid-d5a")
        b1 <- replay(tunnel, ws, wireBody("command" -> "pwd".asJson, "cwd" -> rootB.toString.asJson), "rid-d5b")
        a2 <- replay(tunnel, ws, wireBody("command" -> "pwd".asJson, "cwd" -> rootA.toString.asJson), "rid-d5c")
      yield
        val x = ok(a1._1, a1._2, "delegate A cd")
        assertEquals(cwdStamp(x), norm((rootA / "sub").toString), s"A really cd'd; raw=$x")
        val y = ok(b1._1, b1._2, "delegate B pwd")
        assertEquals(
          norm(cmdLines(y).headOption.getOrElse("")),
          norm(rootB.toString),
          s"delegate B must see ITS root, never A's sub; raw=$y"
        )
        val z = ok(a2._1, a2._2, "delegate A pwd again")
        assertEquals(
          norm(cmdLines(z).headOption.getOrElse("")),
          norm(rootA.toString),
          s"delegate A must come back to ITS root (no cross-delegate drift); raw=$z"
        )
    }
  }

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

end DelegateProjectBindingDeviceLegSpec
