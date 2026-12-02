package nebflow.neblink

import cats.effect.IO
import cats.effect.std.Dispatcher
import cats.effect.unsafe.implicits.global
import com.sun.net.httpserver.{HttpExchange, HttpServer}
import io.circe.JsonObject
import io.circe.parser.parse
import io.circe.syntax.*
import munit.CatsEffectSuite
import nebflow.core.tools.{
  P2pPathDecision,
  P2pProbePolicy,
  P2pReachability,
  RelayExecAudit,
  RemoteExecutor,
  ToolContext
}
import nebflow.neblink.core.*
import nebflow.shared.{PathUtil, PeerInfo}

import java.net.{InetAddress, InetSocketAddress, ServerSocket}
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.{ConcurrentLinkedQueue, Executors}

import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/**
 * F1（2026-09-11 砂箱收口批）——**p2p 审计接线点**（`RemoteExecutor.scala:431`
 * `auditDispatch(peer, toolName, params, projectRoot, "p2p") *> attempt(0)`）的回归网。
 *
 * WHY 要有它：T4 交付的 relay/P2P 审计只有 **relay 一半**被钉死——
 * `RemoteExecutorAuditSpec` 是 relay E2E（peer 地址写死死端点 `127.0.0.1:9`，走的是
 * relay 隧道），全测试树里唯一的 `via=p2p` 断言是 `RelayExecAuditSpec:152`，而它调的是
 * `RelayExecAudit.record(...)`（`:126`）——**审计模块自身**，不是接线点。后果：摘掉
 * `:431` 那行后全套 spec 仍全绿（上游独立复核实证 `01-红绿表与验红实证.md:70` / `:116` F1）。
 *
 * 本 spec 做了什么（真驱动，非降级形态）：
 *   - `NeblinkService.create(...)` + `setRelayClient(None)` ⇒ `executeViaBestPath` 落到
 *     「无 relay ⇒ P2P only」分支（`RemoteExecutor.scala:484-490`）⇒ 真调
 *     `p2pExecuteWithRetry` ⇒ 真发 HTTP `POST /api/neblink/remote-exec` 到 **in-process
 *     stub 对端**（`HttpServer`，127.0.0.1 ephemeral 端口，无外网、无真实设备）。
 *   - 断言对象 = **接线点产出**（该次下发后审计文件里恰 1 行、`via=p2p`、字段合契约），
 *     不是审计模块内部（redact 矩阵另有 `nebflow.core.RelayExecAuditSpec`）。
 *   - 两条关键语义：①一次逻辑下发**恰 1 行**（含真重试 4 次的下发，重试不重复记行）；
 *     ②**下发失败也记行**（`RemoteExecutor.scala:429-431` 注释口径：「审计关心试图驱动了
 *     哪台设备」）。
 *
 * 契约（沿用既有实现，**不改生产契约**）：审计行落 `PathUtil.dataRoot/logs/relay-exec-audit.jsonl`
 * （本 spec 把 dataRoot 钉到临时目录），字段 `deviceId`(来源=本机 Neblink 身份) /
 * `targetDeviceId`(对端) / `via` / `action` / `command`(redact 后) / `projectRoot` / `cwd`。
 *
 * 实现细节：`RemoteExecutor.initialize` 写的是进程内全局实例（与既有
 * `RemoteExecutorAuditSpec` / `RemoteExecutorClientConvergenceSpec` 同款用法；`Test /
 * parallelExecution := false` 保证串行，无跨 suite 竞态）。
 */
class RemoteExecutorP2pAuditSpec extends CatsEffectSuite:

  private var tmpDir: java.nio.file.Path = null
  private var savedRoot: os.Path = scala.compiletime.uninitialized

  override def beforeEach(context: BeforeEach): Unit =
    super.beforeEach(context)
    savedRoot = PathUtil.dataRoot
    tmpDir = Files.createTempDirectory("nb-p2p-audit-spec")
    PathUtil.setDataRoot(os.Path(tmpDir, os.pwd))

  override def afterEach(context: AfterEach): Unit =
    PathUtil.setDataRoot(savedRoot)
    os.remove.all(os.Path(tmpDir, os.pwd))
    super.afterEach(context)

  private def auditLines: List[String] =
    val p = RelayExecAudit.auditFile
    if !Files.exists(p) then Nil else Files.readAllLines(p).asScala.toList

  /**
   * 对端设备 stub：只实现 p2p 下发的落点 `POST /api/neblink/remote-exec`
   * （返回 `{"output":…,"error":""}`，`RemoteExecutor.p2pExecute` 的应答契约）。
   * 记录每次收到的 (path, X-Neblink-Device 头, body) —— 「p2p 路径真被走」的旁证。
   */
  private final class StubPeerServer:
    private val pool = Executors.newFixedThreadPool(2)
    private val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    val requests = new ConcurrentLinkedQueue[(String, String, String)]()

    server.setExecutor(pool)

    server.createContext(
      "/api/neblink/remote-exec",
      (ex: HttpExchange) =>
        val body = new String(ex.getRequestBody.readAllBytes(), StandardCharsets.UTF_8)
        val dev = Option(ex.getRequestHeaders.getFirst(nebflow.shared.DeviceHeader)).getOrElse("")
        requests.add((ex.getRequestURI.getPath, dev, body))
        val bytes = """{"output":"p2p-ok","error":""}""".getBytes(StandardCharsets.UTF_8)
        ex.getResponseHeaders.add("Content-Type", "application/json")
        ex.sendResponseHeaders(200, bytes.length.toLong)
        ex.getResponseBody.write(bytes)
        ex.close()
    )
    server.start()

    /** `PeerInfo.address` 形态（RemoteExecutor 直接拼 `${address}/api/neblink/remote-exec`）。 */
    def address: String = s"http://127.0.0.1:${server.getAddress.getPort}"

    def close(): Unit =
      server.stop(0)
      pool.shutdownNow()
      ()

  end StubPeerServer

  /** 刚释放的本机端口（绑定即关闭）⇒ 连接必被拒（`isTransientError` 的可重试类失败）。 */
  private def freeTcpPort(): Int =
    val s = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
    try s.getLocalPort
    finally s.close()

  // ── ① 真 p2p 下发（成功）⇒ 接线点恰 1 行 via=p2p ──────────────────────────

  test("p2p 真下发：接线点恰落 1 行 via=p2p 审计（来源/对端/redact 命令/projectRoot）") {
    val secret = "sk-live-P2PSECRETVALUE123456"
    val cmd = s"export API_TOKEN=$secret; ssh user@10.1.1.7 uptime"
    IO.blocking(new StubPeerServer())
      .flatMap { stub =>
        Dispatcher
          .parallel[IO]
          .use { dispatcher =>
            for
              ms <- NeblinkService.create(0, dispatcher)
              // 无 relay client ⇒ executeViaBestPath 走「P2P only」⇒ 真驱动 p2pExecuteWithRetry
              _ = ms.setRelayClient(None)
              _ <- IO(RemoteExecutor.initialize(ms, dispatcher, None))
              // 对端地址指向 in-process stub：无真实设备、无外网、无 relay 隧道
              _ <- ms.upsertPeer(PeerInfo("peer-1", "peer-one", "macos", stub.address))
              srcId <- ms.identity.map(_.deviceId)
              res <- RemoteExecutor.current.get
                .execute(
                  "peer-one",
                  "Bash",
                  JsonObject("command" -> cmd.asJson),
                  Some(ToolContext(projectRoot = "/tmp/qa-p2p-proj"))
                )
              reqs <- IO.blocking(stub.requests.asScala.toList)
              lines <- IO.blocking(auditLines)
            yield (res, reqs, lines, srcId)
          }
          .guarantee(IO.blocking(stub.close()))
      }
      .map { out =>
        val (result, reqs, lines, srcId) = out
        // —— 先证「真走了 p2p」：stub 对端真收到那次下发 ——
        assertEquals(result, Right("p2p-ok"), s"p2p 下发必须由 stub 对端应答: $result")
        // xdev 批（2026-09-15）：execute 首触新增**只读画像探针**（kind=probe）⇒
        // stub 收到 2 次下发：探针（探测命令）+ 业务命令。顺序 = 探针先（ensureProfile
        // 完成后才下发业务）。
        assertEquals(reqs.length, 2, s"stub 对端恰收 2 次 p2p 下发（探针+业务）: $reqs")
        val (probeReq, bizReq) = (reqs(0), reqs(1))
        // —— 再断言接线点产出：恰 2 行（探针 kind=probe 1 行 + 业务 1 行）、字段合契约 ——
        assertEquals(lines.length, 2, s"探针 1 行 + 业务 1 行，恰 2 行审计: $lines")
        val rows = lines.map(l => parse(l).fold(e => fail(s"invalid JSONL: $e"), x => x).hcursor)
        val probeRows = rows.filter(_.downField("kind").as[String].toOption.contains("probe"))
        val bizRows = rows.filterNot(_.downField("kind").as[String].toOption.contains("probe"))
        assertEquals(probeRows.length, 1, "探针行恰 1（重试/审计语义与业务下发同源）")
        assertEquals(bizRows.length, 1, "业务行恰 1")
        val bizRow = bizRows.head
        assertEquals(bizRow.downField("via").as[String].toOption, Some("p2p"), "审计行必须来自 p2p 接线点")
        assertEquals(bizRow.downField("deviceId").as[String].toOption, Some(srcId), "来源 = 本机 NebLink 身份")
        assertEquals(bizRow.downField("targetDeviceId").as[String].toOption, Some("peer-1"))
        assertEquals(bizRow.downField("action").as[String].toOption, Some("Bash"))
        assertEquals(bizRow.downField("projectRoot").as[String].toOption, Some("/tmp/qa-p2p-proj"))
        val shown = bizRow.downField("command").as[String].toOption.getOrElse(fail("command missing"))
        assert(!shown.contains(secret), s"明文密钥落盘: $shown")
        assert(!shown.contains("P2PSECRET"), s"明文密钥落盘: $shown")
        assert(shown.contains("API_TOKEN=[redacted"), s"密钥位已遮蔽: $shown")
        assert(shown.contains("ssh user@10.1.1.7"), s"非密钥部分保留可读: $shown")
        // —— 探针行正控（xdev 批新增）：kind=probe、只读命令、同样记对端 ——
        assertEquals(probeRows.head.downField("targetDeviceId").as[String].toOption, Some("peer-1"))
        assertEquals(probeRows.head.downField("action").as[String].toOption, Some("Bash"))
        val probeCmd = probeRows.head.downField("command").as[String].toOption.getOrElse(fail("probe command missing"))
        assert(probeCmd.contains("cwd="), s"探针行携带探测命令（可审计）: $probeCmd")
        assert(!probeReq._2.isEmpty, "探针下发同样携带本机 deviceId 头")
        assertEquals(bizReq._2, srcId, "业务下发携带本机 deviceId 头")
      }
  }

  // ── ② 真 p2p 下发（失败 + 真重试）⇒ 仍恰 1 行 via=p2p ────────────────────

  test("p2p 下发失败且真重试 4 次：接线点仍恰 1 行 via=p2p（失败也记、重试不重复记行）") {
    val deadPort = freeTcpPort()
    Dispatcher
      .parallel[IO]
      .use { dispatcher =>
        for
          ms <- NeblinkService.create(0, dispatcher)
          _ = ms.setRelayClient(None)
          _ <- IO(RemoteExecutor.initialize(ms, dispatcher, None))
          // 死端点：连接必被拒 ⇒ 「Cannot reach …」= isTransientError ⇒ 走满 3 次重试（1+2+3s）
          _ <- ms.upsertPeer(PeerInfo("peer-1", "peer-one", "macos", s"http://127.0.0.1:$deadPort"))
          t0 <- IO.monotonic
          res <- RemoteExecutor.current.get
            .execute(
              "peer-one",
              "Bash",
              JsonObject("command" -> "uname -a".asJson),
              Some(ToolContext(projectRoot = "/tmp/qa-p2p-proj"))
            )
          elapsed <- IO.monotonic.map(_ - t0)
          lines <- IO.blocking(auditLines)
        yield (res, elapsed, lines)
      }
      .map { out =>
        val (result, elapsed, lines) = out
        val msg = result.fold(e => e.message, ok => s"unexpected success: $ok")
        assert(msg.startsWith("Cannot reach"), s"期望可重试类连接失败: $result")
        // 重试 3 次（1s+2s+3s 退避）⇒ 4 次网络尝试；耗时下界证明重试链真的跑了
        // （xdev 批：探针先行也走同一条重试链 ⇒ elapsed 覆盖「探针 + 业务」两轮）。
        assert(elapsed >= 5.seconds, s"重试必须真的发生（退避 1+2+3s）: elapsed=$elapsed")
        // xdev 批：2 行 = 探针（kind=probe，失败也记）+ 业务（失败也记）；重试均不重复记行。
        assertEquals(lines.length, 2, s"探针 + 业务各恰 1 行审计: $lines")
        val rows = lines.map(l => parse(l).fold(e => fail(s"invalid JSONL: $e"), x => x).hcursor)
        val bizRows = rows.filterNot(_.downField("kind").as[String].toOption.contains("probe"))
        assertEquals(bizRows.length, 1, "业务行恰 1（探针行另有 kind=probe 标记）")
        val c = bizRows.head
        assertEquals(c.downField("via").as[String].toOption, Some("p2p"), "审计行必须来自 p2p 接线点")
        assertEquals(c.downField("targetDeviceId").as[String].toOption, Some("peer-1"))
        assertEquals(c.downField("action").as[String].toOption, Some("Bash"))
        assertEquals(c.downField("projectRoot").as[String].toOption, Some("/tmp/qa-p2p-proj"))
      }
  }

  // ── ③ F4/F5（direct-leg-recovery 批 2026-12-01）：审计行 attempted/skipReason 口径 ──
  // 口径唯一性：attempted=true ⇔ 该行是真实直连拨号的记录；attempted=false + skipReason
  // ⇔ 该派发未在直连上（旁路/中继）。直连占比据此反映真实拨号（诊断 E5：修前每个 relay
  // 派发都先写一条 p2p 行，旁路被数成了直连，占比 49.5% vs 真实 ≈91%）。

  private def parsedRows(lines: List[String]) =
    lines.map(l => parse(l).fold(e => fail(s"invalid JSONL: $e"), x => x).hcursor)

  test("F4:负缓存旁路派发 ⇒ p2p 行 attempted=false 且 skipReason 有值（negative-cache/probe-unreachable）") {
    val deadPort = freeTcpPort()
    Dispatcher
      .parallel[IO]
      .use { dispatcher =>
        for
          ms <- NeblinkService.create(0, dispatcher)
          _ = ms.setRelayClient(None)
          _ <- IO(RemoteExecutor.initialize(ms, dispatcher, None))
          _ <- ms.upsertPeer(PeerInfo("peer-1", "peer-one", "macos", s"http://127.0.0.1:$deadPort"))
          // 第一发：账本空 ⇒ 真探测（refused，毫秒级）⇒ 全败写负缓存 ⇒ 探针行 = probe-unreachable
          _ <- RemoteExecutor.current.get
            .execute(
              "peer-one",
              "Bash",
              JsonObject("command" -> "uname -a".asJson),
              Some(ToolContext(projectRoot = "/tmp/qa-p2p-proj"))
            )
          // 第二发：负缓存命中 ⇒ 0ms 旁路 ⇒ 行 = negative-cache
          _ <- RemoteExecutor.current.get
            .execute(
              "peer-one",
              "Bash",
              JsonObject("command" -> "uname -a".asJson),
              Some(ToolContext(projectRoot = "/tmp/qa-p2p-proj"))
            )
          lines <- IO.blocking(auditLines)
        yield lines
      }
      .map { lines =>
        val rows = parsedRows(lines)
        assert(rows.nonEmpty, "至少一条审计行")
        // 全部行都是旁路：attempted=false 且 skipReason 有值
        rows.foreach { c =>
          assertEquals(
            c.downField("attempted").as[Boolean].toOption,
            Some(false),
            s"旁路派发行必须 attempted=false: via=${c.downField("via").as[String].toOption}"
          )
          val reason = c.downField("skipReason").as[String].toOption.getOrElse(fail("旁路行必须有 skipReason"))
          assert(
            reason == "negative-cache" || reason == "probe-unreachable",
            s"skipReason 值域（negative-cache|probe-unreachable）: $reason"
          )
        }
        // 第二发的行恒 negative-cache（负缓存命中 ⇒ 0ms 旁路，不付探测）
        assertEquals(
          rows.last.downField("skipReason").as[String].toOption,
          Some("negative-cache"),
          "第二发必须命中负缓存旁路"
        )
      }
  }

  test("F4:直连派发 ⇒ p2p 行 attempted=true 且不落 skipReason 键") {
    IO.blocking(new StubPeerServer())
      .flatMap { stub =>
        Dispatcher
          .parallel[IO]
          .use { dispatcher =>
            for
              ms <- NeblinkService.create(0, dispatcher)
              _ = ms.setRelayClient(None)
              _ <- IO(RemoteExecutor.initialize(ms, dispatcher, None))
              _ <- ms.upsertPeer(PeerInfo("peer-1", "peer-one", "macos", stub.address))
              // 清干净进程级账本残留，保证这发走真探测 ⇒ 直连
              _ <- IO(P2pReachability.current.invalidate("peer-1"))
              res <- RemoteExecutor.current.get
                .execute(
                  "peer-one",
                  "Bash",
                  JsonObject("command" -> "echo hi".asJson),
                  Some(ToolContext(projectRoot = "/tmp/qa-p2p-proj"))
                )
              lines <- IO.blocking(auditLines)
            yield (res, lines)
          }
          .guarantee(IO.blocking(stub.close()))
      }
      .map { case (res, lines) =>
        assert(res.isRight, s"直连必须成功: $res")
        val bizRows = parsedRows(lines).filterNot(_.downField("kind").as[String].toOption.contains("probe"))
        assert(bizRows.nonEmpty, "业务行必须存在")
        val c = bizRows.head
        assertEquals(c.downField("via").as[String].toOption, Some("p2p"))
        assertEquals(c.downField("attempted").as[Boolean].toOption, Some(true), "直连派发行必须 attempted=true")
        assertEquals(
          c.downField("skipReason").as[String].toOption,
          None,
          "attempted=true 行不落 skipReason 键（缺省即旧行为）"
        )
      }
  }

  test("F5:候选全被无路由压制 ⇒ p2p 行 skipReason=no-route-suppressed 且不写负缓存") {
    val deadPort = freeTcpPort()
    Dispatcher
      .parallel[IO]
      .use { dispatcher =>
        for
          ms <- NeblinkService.create(0, dispatcher)
          _ = ms.setRelayClient(None)
          _ <- IO(RemoteExecutor.initialize(ms, dispatcher, None))
          _ <- ms.upsertPeer(PeerInfo("peer-1", "peer-one", "macos", s"http://127.0.0.1:$deadPort"))
          // 唯一候选被无路由压制（TTL 300s 内；suppressNoRoute 内部按 host:port 归一键）
          _ <- IO(P2pReachability.current.suppressNoRoute(s"http://127.0.0.1:$deadPort", System.currentTimeMillis()))
          _ <- RemoteExecutor.current.get
            .execute(
              "peer-one",
              "Bash",
              JsonObject("command" -> "uname -a".asJson),
              Some(ToolContext(projectRoot = "/tmp/qa-p2p-proj"))
            )
          lines <- IO.blocking(auditLines)
          stillClean <- IO(
            P2pReachability.current
              .shouldSkip(
                "peer-1",
                P2pPathDecision.addressKey(PeerInfo("peer-1", "peer-one", "macos", s"http://127.0.0.1:$deadPort")),
                System.currentTimeMillis()
              )
          )
        yield (lines, stillClean)
      }
      .map { case (lines, stillClean) =>
        val rows = parsedRows(lines)
        assert(rows.nonEmpty, "至少一条审计行")
        assertEquals(
          rows.last.downField("skipReason").as[String].toOption,
          Some("no-route-suppressed"),
          "全压制派发行必须标 no-route-suppressed"
        )
        assertEquals(rows.last.downField("attempted").as[Boolean].toOption, Some(false))
        assertEquals(
          stillClean,
          false,
          "全压制派发不得写负缓存（诊断要求：不再计入失败与拨号时间；300s 后自然复评）"
        )
      }
  }

end RemoteExecutorP2pAuditSpec
