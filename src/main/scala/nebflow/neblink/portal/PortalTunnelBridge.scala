package nebflow.neblink.portal

import cats.effect.IO
import cats.effect.std.{Dispatcher, Queue}
import cats.effect.unsafe.implicits.global
import cats.syntax.all.*
import fs2.{Chunk, Pull, Stream}
import nebflow.neblink.relay.*
import nebflow.shared.{NebflowLogger, TunnelOriginMark}
import org.http4s.{Header, Headers, HttpApp, Method, Request, Response, Uri}
import org.typelevel.ci.CIString

import java.net.URI
import java.net.http.{HttpClient, WebSocket, WebSocketHandshakeException}
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.{
  CompletableFuture,
  CompletionStage,
  ConcurrentHashMap,
  ExecutionException,
  TimeUnit,
  TimeoutException
}

import scala.concurrent.duration.*

/**
 * Portal frame bridge for ONE relay WebSocket connection (phase 3a design
 * sections 3.1-3.5): consumes the downlink contract frames
 * (`http_request` / `body_frame` / `ws_open` / `ws_frame` / `ws_close` /
 * `ConsoleTicketMint` / `BindingControl`) and produces the uplink frames
 * (`http_response` + `body_frame` streaming, `ws_open_result`, `ws_frame`,
 * `ws_close`, `ConsoleTicketResult`) through [[PortalWireCodec]] — the single
 * canonical encoding point, always carrying `proto: 1`.
 *
 * Ordering model: every inbound frame is enqueued as an IO action into an
 * unbounded FIFO mailbox (offers happen on the single relay listener thread,
 * so submission order == wire order) and executed by ONE consumer fiber.
 * The mailbox actions themselves only do O(1) state work — channel
 * registration, seq checks, queue offers — so the consumer can never be
 * head-of-line-blocked by a slow socket. All blocking work lives in
 * dedicated fibers: the per-request HTTP cycle fiber, and the per-cycle WS
 * pump PAIR (downlink relay→local, uplink local→relay, design 3.3); every
 * relay-bound send goes through [[RelayFrameSender]]'s per-socket lock, and
 * per-stream order is preserved by construction (each stream is produced by
 * exactly one fiber / one FIFO pump).
 *
 * `keep actors out of cats-effect`: this whole face is plain cats-effect IO
 * driven straight off the WS listener thread (a plain queue offer) — no
 * actor crosses the boundary.
 *
 * HTTP face (design 3.2): in-process direct call into the lifted
 * `Router(...).orNotFound` slice (INCLUDING the gzip static tree, EXCLUDING
 * the outer `ConnGuard.requestTap` — requestTap is count-only there; the
 * bridge counts tunnel requests itself via the tunnel guard port, so keeping
 * it out avoids double counting). The request body is a lazy stream pulling
 * from a per-requestId bounded queue (never fully buffered); the response
 * body streams back as `body_frame`s sliced at [[BodyChunkBytes]].
 *
 * WS face (design 3.3): the local endpoint is reached over a real loopback
 * WebSocket (`ws://127.0.0.1:<gatewayPort><path>`; the path is forwarded
 * verbatim, query string included — stage A historically passed a token in
 * the query, a rail the stage D retirement removed). v1.1: a ws_open
 * `headers` object is injected into the loopback handshake (the browser
 * session cookie crosses the bridge; absent keeps the v1 shape). Frames pump
 * both ways with kind/fin mapped 1:1; `ws_close` propagates both ways.
 */
private[neblink] final class PortalTunnelBridge(
  deps: PortalTunnelDeps,
  sender: RelayFrameSender,
  /**
   * v1.3（契约 2.15）portal-v2 能力位：本连接隧道升级时 relay 是否 echo 了
   * `neblink.portal.v2`。true ⇒ 本连接所有 ws 周期的应用消息一律走
   * `ws_data_frame`（同帧族替代，契约 2.14）；false ⇒ v1 整帧面逐字不变。
   * 连接常量（升级时判定一次，与连接同生命周期）。
   */
  val portalV2: Boolean = false,
  /**
   * 压缩毒丸回退腿（压缩降流量方案 B 批 2026-12-01）：**解压失败**（坏 gzip 流）⇒
   * 桥在丢环之外触发本腿一次——隧道侧实现为「撕本连接（abort＋幂等闩补完）⇒ 既有
   * 重连梯子重连」，且粘性毒丸位已置 ⇒ 重连连接不 offer v2 ⇒ 回退不压缩。缺省
   * IO.unit（既有构造点/spec 零改动；单测用假 socket 断言被调）。只在毒丸 CAS 落位
   * 的那一次触发——重复坏流不再重复撕连接。
   */
  onCompressionPoison: IO[Unit] = IO.unit
):

  import PortalTunnelBridge.*

  private val logger = NebflowLogger.forName("nebflow.neblink.relay")

  /**
   * pong-reliability 批（2026-10-22）：隧道活性 pong 的上行口——包内唯一授权
   * 访问器，供 [[PortalConnection.sendControlText]] 把控制帧路由进与本业务
   * bulk 同一把单发位锁的发送器（Send pending 重试 + 预算）。
   */
  private[neblink] def controlSender: RelayFrameSender = sender

  /**
   * 阶段 3（中继通路分离 C 批，2026-12-05）——上行 WS 切片尺寸**自适应**控制器
   * （灰度，默认关；算法与常量表见 [[WsShardAdaptive]]）。
   *
   * 装配纪律：`None`（缺省）＝本连接**不**建控制器、不读任何计数、不取时间戳，
   * 切片尺寸恒为 [[PortalTunnelBridge.WsShardBytes]]（44 KiB 及
   * `NEBLINK_WS_SHARD_BYTES` 覆写——与今天逐字一致）；`Some` 只在
   * 「`portalV2`（本连接存在 v2 分片路径）且 `NEBLINK_WS_SHARD_ADAPTIVE` 打开」
   * 时构造 ⇒ v1 整帧面（`ws_frame`/`http_*`/`body_frame`）永不进入自适应。
   */
  private val shardAdaptive: Option[WsShardAdaptive.Controller] =
    if portalV2 && WsShardAdaptive.enabled then
      Some(
        new WsShardAdaptive.Controller(onDecision =
          d =>
            logger.infoSync(
              s"ws shard adaptive ${d.action}: ${d.fromBytes}B -> ${d.toBytes}B " +
                f"pressure=${d.pressure}%.3f (${d.reason})"
            )
        )
      )
    else None

  /**
   * 本连接当前生效的上行切片尺寸：灰度关闭 ⇒ 既有常量（逐字）；打开 ⇒ 控制器
   * 当前值（[8 KiB, 60 KiB] 内，见 [[WsShardAdaptive]] 的边界）。死信重放的重切
   * 判定与切片调用共用本单点，两处绝不各读一个值。
   */
  private[neblink] def currentWsShardBytes: Int =
    shardAdaptive.map(_.currentBytes).getOrElse(WsShardBytes)

  /** Per-connection state: HTTP body channels + local WS cycles, keyed by requestId. */
  private val bodyChannels = new ConcurrentHashMap[String, BodyChannel]

  /** Test seam (package-private): the self-safe-drop spec registers cycles here directly. */
  private[neblink] val wsCycles = new ConcurrentHashMap[String, WsCycle]

  /** First-body-frame backstop (test seam over [[PortalTunnelBridge.FirstBodyFrameTimeout]]). */
  @volatile private[neblink] var firstBodyFrameTimeout: scala.concurrent.duration.FiniteDuration =
    PortalTunnelBridge.FirstBodyFrameTimeout

  /**
   * Inbound mailbox. A plain JDK blocking queue (not a cats-effect Queue):
   * offers must land in CALLER order — the single relay listener thread is
   * the only producer for downlink frames, so a direct `offer` gives strict
   * wire order for free; dispatching each offer through the dispatcher pool
   * (the first cut) let two offers race and a body_frame overtake its own
   * http_request. Unbounded: the relay listener thread must never block on
   * queue pressure — backpressure here would stall ping/pong and get a live
   * tunnel killed by the 2-miss liveness check, the exact failure mode the
   * server-side design forbids on its own read loop.
   */
  private val mailbox = new java.util.concurrent.LinkedBlockingQueue[IO[Unit]]()

  /**
   * Consumer loop — started by the tunnel's connectOnce, cancelled at
   * teardown. `IO.interruptible` (not `IO.blocking`): the parked `take`
   * must respond to fiber cancellation — JDK blocking queues throw
   * InterruptedException on thread interrupt, which is what lets teardown's
   * `fiber.cancel` return instead of wedging a parked thread forever.
   */
  def run: IO[Unit] = IO.interruptible(mailbox.take()).flatten >> run

  /** Relay-listener entry: enqueue one decoded portal frame (FIFO, single consumer). */
  def enqueueFrame(frame: PortalWireCodec.PortalFrame): Unit =
    mailbox.offer(safeguard(actionFor(frame)))

  private def safeguard(action: IO[Unit]): IO[Unit] =
    action.handleErrorWith { e =>
      logger.warn(
        s"portal mailbox action failed: ${NeblinkRelayTunnel.describeErr(e)} " +
          "(the connection stays up; the affected cycle, if any, is dropped)"
      )
    }

  private def actionFor(frame: PortalWireCodec.PortalFrame): IO[Unit] =
    // The whole dispatch defers: several handlers perform their cycle-table
    // lookups/mutations EAGERLY while building the returned IO (feedBodyFrame,
    // feedWsFrame, handleWsClose). Evaluating them here — on the WS reader
    // thread, before the consumer has run the PREVIOUS frame's action — lets a
    // body_frame overtake its own http_request's registration whenever both
    // arrive in one read batch (exactly what the T-10 R1b stall was: the
    // server, post-R1, delivers http_request + body in the same millisecond).
    // Deferring puts every side effect back on the mailbox consumer fiber, in
    // wire order, which is the ordering the FIFO mailbox exists to provide.
    IO.defer {
      frame match
        case f: PortalWireCodec.HttpRequest => handleHttpRequest(f)
        case f: PortalWireCodec.BodyFrame => feedBodyFrame(f)
        case f: PortalWireCodec.WsOpen => handleWsOpen(f)
        case f: PortalWireCodec.WsFrame => feedWsFrame(f)
        case f: PortalWireCodec.WsDataFrame => feedWsDataFrame(f)
        case f: PortalWireCodec.WsClose => handleWsClose(f)
        case f: PortalWireCodec.ConsoleTicketMint => handleConsoleTicketMint(f)
        case f: PortalWireCodec.BindingControl => handleBindingControl(f)
        case f: PortalWireCodec.MigrationChunk =>
          // Explicit not-implemented case (design 3.1): the migration relay face
          // belongs to phase 5; the frame must not fall into the unknown-type
          // branch (that would read as contract drift).
          logger.warn("MigrationChunk frame dropped: migration relay face is not implemented in this phase")
        case other =>
          // Uplink frame types echoed back to the host (relay_response family:
          // http_response / ws_open_result / ConsoleTicketResult / relay_*).
          // Semantically no action; debug only so echoes stay distinguishable
          // from unknown types.
          logger.debug(s"portal frame of uplink type echoed back — ignored: ${other.getClass.getSimpleName}")
    }

  // ────────────────────────── HTTP face ──────────────────────────

  /**
   * Envelope IP: the single-value `x-forwarded-for` the ingress writes from
   * the trusted proxy-injected X-Real-IP (design 2.5). A client-supplied XFF
   * chain never survives the ingress strip, so the first (only) value IS the
   * caller address. Absent header (direct/dev shapes) = "unknown" bucket.
   */
  private def envelopeIpOf(frame: PortalWireCodec.HttpRequest): String =
    frame.headers
      .find(_._1.equalsIgnoreCase("x-forwarded-for"))
      .map(_._2.trim)
      .filter(_.nonEmpty)
      .getOrElse("unknown")

  private def handleHttpRequest(frame: PortalWireCodec.HttpRequest): IO[Unit] =
    val envelopeIp = envelopeIpOf(frame)
    // B2（契约 2.15 v1.4 扩展）：请求方的 gzip 解码声明在读帧处判一次、随后随周期
    // 传递；声明头在下方的 toRequestHeaders 处剥离（DropRequestHeaderNames），
    // 绝不进本地调用。无声明 ⇒ 响应体永不压缩（enc 缺省，逐字 v1.3 面）。
    val bodyEncWanted = PortalTunnelBridge.bodyEncDeclared(frame.headers)
    deps.faces.tunnelGuard match
      case Some(guard) =>
        guard.observe(envelopeIp, frame.path) *> guard.check(envelopeIp, frame.path).flatMap {
          case Some(reason) =>
            logger.warn(
              s"portal http_request rejected by the tunnel guard: requestId=${frame.requestId} " +
                s"envelopeIp=$envelopeIp method=${frame.method} path=${frame.path.takeWhile(_ != '?')} reason=$reason — answering 429"
            ) *>
              // One-shot answer (head + optional body): spawned OFF the mailbox —
              // the consumer never waits on the relay socket.
              respondStatus(
                frame.requestId,
                429,
                "application/json",
                s"""{"error":"rate_limited","reason":"$reason"}""",
                Vector("retry-after" -> guard.retryAfterSeconds.toString)
              ).start.void
          case None => startHttpCycle(frame, bodyEncWanted)
        }
      case None => startHttpCycle(frame, bodyEncWanted)

    end match

  end handleHttpRequest

  private def startHttpCycle(frame: PortalWireCodec.HttpRequest, bodyEncWanted: Boolean): IO[Unit] =
    deps.faces.httpApp match
      case None =>
        logger.warn(
          "portal http_request dropped: the lifted HTTP app is not bound " +
            "(bridge wired before gateway server assembly)"
        ) *>
          respondStatus(frame.requestId, 503, "text/plain", "portal bridge not wired").start.void
      case Some(app) =>
        (for
          method <- Method.fromString(frame.method)
          uri <- Uri.fromString(frame.path)
        yield (method, uri)) match
          case Left(err) =>
            logger.warn(
              s"portal http_request face unparseable locally (requestId=${frame.requestId}): $err"
            ) *>
              respondStatus(frame.requestId, 502, "text/plain", "unparseable http_request face").start.void
          case Right((method, uri)) =>
            // Per-requestId body channel: opened here, INSIDE the mailbox
            // action, so a body_frame arriving right behind the http_request
            // is guaranteed to find its cycle registered. Bodyless verbs
            // (design 3.2 "GET/no body: close the tail of the queue
            // immediately") get an empty body stream — no channel, no wait.
            val channelOpt =
              if PortalTunnelBridge.mayCarryBody(method) then Some(registerBodyChannel(frame.requestId)) else None
            val body: Stream[IO, Byte] =
              channelOpt.fold(Stream.empty: Stream[IO, Byte])(channelBodyStream)
            val req = Request[IO](
              method = method,
              uri = uri,
              headers = Headers(toRequestHeaders(frame.headers)),
              body = body
            )
            // Spawned OFF the mailbox (one slow app run must not head-of-line
            // block the other cycles). The fiber is registered on the channel
            // so a dropped cycle (seq disorder / queue overflow / teardown)
            // can CANCEL it — "drop the cycle" must mean no http_response
            // leaves a poisoned request, not a truncated-body 200.
            val spawn =
              runLocalRequest(frame.requestId, app, req, bodyEncWanted).start.flatMap { fiber =>
                IO(channelOpt.foreach(_.cycle.set(Some(fiber))))
              }.void
            // Empty-body backstop on bodyful verbs: the contract allows ZERO
            // body_frames for a request whose body is empty, which would leave
            // the channel open forever (no End signal — the handler parks on
            // queue.take and the cycle hangs server-side). The ingress is
            // expected to send a terminal frame for an empty body (its batch's
            // obligation); this deadline is the host-side defense. Non-contract
            // implementation constant (transport backfills belong to T-1/v1.1).
            channelOpt.fold(spawn)(ch => armFirstBodyDeadline(frame.requestId, ch) *> spawn)

  /**
   * First-body-frame deadline: if no body_frame at all arrived within the
   * window, end the channel (the handler proceeds with an empty body) and
   * drop the registration — late frames then hit the no-open-cycle path.
   * Idempotent and self-limiting: if the body started flowing (or the cycle
   * finished first), the guard condition simply fails and the fiber ends.
   */
  private def armFirstBodyDeadline(requestId: String, ch: BodyChannel): IO[Unit] =
    (IO.sleep(firstBodyFrameTimeout) *>
      IO {
        !ch.receivedAny.get() && bodyChannels.remove(requestId, ch)
      }.flatMap { fired =>
        IO.whenA(fired)(
          logger.warn(
            s"portal body backstop fired: no body_frame within ${firstBodyFrameTimeout.toSeconds}s " +
              s"(requestId=$requestId) — proceeding with an empty body"
          ) *> ch.queue.tryOffer(BodySignal.End).void
        )
      }).start.void

  /**
   * B2（契约 2.5/2.15 v1.4/§4）资格判定在响应就位处一次完成：v2 隧道（relay echo，
   * 连接常量）∧ 请求方声明（[[PortalTunnelBridge.bodyEncDeclared]]）∧ 响应头类型面
   * 可压（[[PortalTunnelBridge.bodyCompressibleResponse]]）。三面缺一 ⇒ 资格 false ⇒
   * 原样流（enc 缺省，逐字 v1.3 字节）。
   */
  private def runLocalRequest(
    requestId: String,
    app: HttpApp[IO],
    req: Request[IO],
    bodyEncWanted: Boolean
  ): IO[Unit] =
    val headSent = new java.util.concurrent.atomic.AtomicBoolean(false)
    (for
      resp <- app.run(req)
      (headers, setCookies) = toResponseFaces(resp)
      _ <- sender.send(
        PortalWireCodec.encode(
          PortalWireCodec.HttpResponse(requestId, resp.status.code, headers, setCookies)
        )
      )
      _ = headSent.set(true)
      bodyGzipEligible =
        portalV2 && bodyEncWanted && PortalTunnelBridge.bodyCompressibleResponse(headers)
      _ <- streamResponseBody(requestId, resp.body, bodyGzipEligible)
    yield ())
      .guarantee(IO { bodyChannels.remove(requestId); () })
      .handleErrorWith { e =>
        logger.warn(
          s"portal http cycle failed: requestId=$requestId error=${NeblinkRelayTunnel.describeErr(e)}"
        ) *>
          IO.whenA(!headSent.get())(
            respondStatus(requestId, 502, "text/plain", "portal http cycle failed")
          )
      }

  end runLocalRequest

  /**
   * Response body streaming: seq from 0 (+1 per frame), `more=false` only on the last chunk.
   * An EMPTY body still emits exactly one empty `more=false` terminator — the ingress
   * aggregator ends the browser's body stream only on a `more=false` frame, so a head-only
   * cycle (204/303/304) would otherwise park the browser until timeout (staging evidence
   * 2026-10-11: redemption 303 head arrived, body stream never closed).
   *
   * B2（契约 2.5/§4，v1.4）：`gzipEligible=false` ⇒ 原样流（下方 raw 面，逐字 v1.3）。
   * 资格成立 ⇒ 「资格缓冲（≤解压帽+1）→ worth 门 → 整体变换 → 切片」：缓冲打满
   * cap+1 ＝ 契约「发送端不压超帽体」⇒ 从缓冲前缀续原样流（绝不无界缓冲、绝不
   * 压缩超帽体——接收端解压帽两面同钳）；缓冲不足帽 ⇒ [[PortalTunnelBridge
   * .encodeBodyUplink]] 判 enc（worth 门：gzip 不严格更小 ⇒ none 原字节）。两种路径
   * 在 enc 缺省时的线字节与 raw 面逐字一致（同切片尺寸/同 seq/同 more）。
   */
  private def streamResponseBody(requestId: String, body: Stream[IO, Byte], gzipEligible: Boolean): IO[Unit] =
    if !gzipEligible then streamRawBody(requestId, body)
    else
      // 资格缓冲（≤解压帽+1）→ worth 门 → 整体变换 → 切片；取满帽+1 ＝ 契约
      // 「发送端不压超帽体」⇒ 从缓冲前缀续原样流（绝不无界缓冲、绝不压缩超帽体
      // ——接收端解压帽两面同钳）；帽内耗尽 ⇒ [[PortalTunnelBridge.encodeBodyUplink]]
      // 判 enc（worth 门：gzip 不严格更小 ⇒ none 原字节）。enc 缺省时线字节与
      // raw 面逐字一致（同切片尺寸/同 seq/同 more）。显式类型标注：unconsN 的
      // Option 解构需要标注让 head/rest 恢复 Chunk[Byte]/Stream[IO, Byte]
      // （fs2 3.11 的 pull.take 是「输出+余流」形状，不是取块面）。
      val capped: Pull[IO, Byte, Option[(Chunk[Byte], Stream[IO, Byte])]] =
        // 帽+1 在 Int 域内（帽 ≤ 64MiB）；unconsN 取块面即「拿到的字节」+ 余流。
        body.pull.unconsN(math.min(BodyGzipMaxBytes.toLong + 1L, Int.MaxValue.toLong).toInt, allowFewer = true)
      capped
        .flatMap {
          case Some((head, rest)) =>
            Pull.eval {
              if head.size > BodyGzipMaxBytes.toLong then
                logger.debug(
                  s"portal body over gzip cap: requestId=$requestId raw>=${head.size} — streaming uncompressed"
                )
                streamRawBody(requestId, Stream.chunk(head) ++ rest)
              else
                val (enc, payload) = PortalTunnelBridge.encodeBodyUplink(eligible = true, head.toArray)
                streamSlicedBody(requestId, enc, payload)
            }
          case None =>
            // 空体：单条空终结帧（enc 缺省），D6 面逐字。
            Pull.eval(streamSlicedBody(requestId, None, Array.emptyByteArray))
        }
        .stream
        .compile
        .drain

  /** 既有原样流面（enc 缺省；非资格周期与超帽回落的共同路径，字节逐字 v1.3）。 */
  private def streamRawBody(requestId: String, body: Stream[IO, Byte]): IO[Unit] =
    for
      seq <- cats.effect.Ref.of[IO, Int](0)
      _ <- body
        .chunkLimit(BodyChunkBytes)
        .zipWithNext
        .evalMap { (chunk, next) =>
          seq.getAndUpdate(_ + 1).flatMap { n =>
            sender.send(
              PortalWireCodec.encode(
                PortalWireCodec.BodyFrame(requestId, n, more = next.isDefined, enc = None, chunk.toArray)
              )
            )
          }
        }
        .compile
        .drain
      sent <- seq.get
      _ <- IO.whenA(sent == 0)(
        sender.send(
          PortalWireCodec.encode(
            PortalWireCodec.BodyFrame(requestId, 0, more = false, enc = None, Array.emptyByteArray)
          )
        )
      )
    yield ()

  /**
   * 已选定的 (enc, payload) 切片面（契约 2.5：切片是 raw-byte，边界与编码无关）：
   * seq 0..n-1、末片 more=false；空 payload = 单条空终结帧。enc 缺省 ⇒ 线字节与
   * raw 面逐字一致。
   */
  private def streamSlicedBody(requestId: String, enc: Option[String], payload: Array[Byte]): IO[Unit] =
    val n = math.max(1, (payload.length + BodyChunkBytes - 1) / BodyChunkBytes)
    Vector
      .tabulate(n) { i =>
        val from = i * BodyChunkBytes
        val to = math.min(from + BodyChunkBytes, payload.length)
        (i, java.util.Arrays.copyOfRange(payload, from, to))
      }
      .traverse_ { (i, slice) =>
        sender.send(
          PortalWireCodec.encode(PortalWireCodec.BodyFrame(requestId, i, more = i < n - 1, enc, slice))
        )
      }

  private def registerBodyChannel(requestId: String): BodyChannel =
    val previous = bodyChannels.put(requestId, new BodyChannel)
    if previous != null then
      logger.warn(s"portal body channel replaced: requestId=$requestId already had an open cycle (server bug?)")
    bodyChannels.get(requestId)

  private def channelBodyStream(ch: BodyChannel): Stream[IO, Byte] =
    Stream
      .repeatEval(ch.queue.take)
      .takeWhile(_ != BodySignal.End)
      .flatMap {
        case BodySignal.Data(bytes) => Stream.chunk(Chunk.array(bytes))
        case BodySignal.End => Stream.empty
      }

  private def feedBodyFrame(frame: PortalWireCodec.BodyFrame): IO[Unit] =
    Option(bodyChannels.get(frame.requestId)) match
      case None =>
        logger.warn(
          s"portal body_frame dropped: no open cycle requestId=${frame.requestId} seq=${frame.seq}"
        )
      case Some(ch) =>
        // B2（契约 2.5 v1.4 门控）：下行 body_frame 是请求体面——本批宿主桥在该面
        // 无解压器 ⇒ enc=gzip 下行＝契约漂移信号 ⇒ 丢整个周期（fail-closed，绝不把
        // gzip 字节当请求体喂本地 face；请求体压缩属后续对称批）。
        if frame.enc.contains(BodyEncGzip) then
          dropBodyCycle(
            frame.requestId,
            "downlink body_frame carries enc=gzip (contract drift: this face has no request-body decoder)"
          )
        else
          ch.nextSeq.modify { n => (n + 1, n) }.flatMap { expected =>
            if expected != frame.seq then
              dropBodyCycle(frame.requestId, s"seq out of order (expected=$expected got=${frame.seq})")
            else
              ch.receivedAny.set(true)
              ch.queue.tryOffer(BodySignal.Data(frame.data)).flatMap {
                case true =>
                  if !frame.more then
                    ch.queue.tryOffer(BodySignal.End).flatMap {
                      case true => IO.unit
                      case false => dropBodyCycle(frame.requestId, "body queue full at End")
                    }
                  else IO.unit
                case false => dropBodyCycle(frame.requestId, "body queue full")
              }
          }

  /**
   * Drop-cycle discipline (design 2.3 analog): WARN + CANCEL the app-run
   * fiber. The dropped cycle must not answer, so the handler must be
   * interrupted mid-flight — deliberately WITHOUT offering End first: a
   * terminal signal would let the fiber complete with a spliced body and
   * race its answer past the cancel.
   */
  private def dropBodyCycle(requestId: String, reason: String): IO[Unit] =
    logger.warn(s"portal body cycle dropped: requestId=$requestId reason=$reason")
    Option(bodyChannels.remove(requestId)) match
      case None => IO.unit
      case Some(ch) => cancelCycle(ch)

  private def cancelCycle(ch: BodyChannel): IO[Unit] =
    IO(ch.cycle.get()).flatMap {
      case None => IO.unit
      case Some(f) => f.cancel.void
    }

  private def toRequestHeaders(headers: PortalWireCodec.Headers): List[Header.Raw] =
    val client = headers.toList.collect {
      case (name, value) if !DropRequestHeaderNames.contains(name.toLowerCase(java.util.Locale.ROOT)) =>
        Header.Raw(CIString(name), value)
    }
    // Stage C belt-and-suspenders: the in-process request also carries the
    // process-self-signed tunnel mark ([[nebflow.shared.TunnelOriginMark]]) as
    // the SECOND origin signal next to remote = None. A client-supplied
    // same-named header is dropped first, so the request-side value is always
    // the bridge's own (or absent when the mark is not armed).
    TunnelOriginMark.injectHeader.fold(client) { case (name, v) =>
      client.filterNot(_.name.toString.equalsIgnoreCase(name)) :+ Header.Raw(CIString(name), v)
    }

  /**
   * Response head as the contract 2.4 faces: the `headers` object (lowercased
   * name -> single string value) plus the `setCookie` array.
   *
   * Set-Cookie is the one header that must NOT be comma-joined (RFC 6265
   * cookie attributes can carry commas, and the v1.1 contract forbids joining
   * it into `headers`): each occurrence is relayed as its OWN `setCookie` array
   * element, in first-seen order, and never enters `headers` (v1.1 sender
   * obligation, contract 2.4 D8). Every OTHER multi-valued header keeps the
   * conservative comma-join (the v1 shape: one string per name). Hop-by-hop
   * artifacts of the in-process call are dropped.
   */
  private def toResponseFaces(resp: Response[IO]): (PortalWireCodec.Headers, Vector[String]) =
    val merged = new scala.collection.mutable.LinkedHashMap[String, String]()
    val setCookies = new scala.collection.mutable.ArrayBuffer[String]()
    resp.headers.headers.foreach { h =>
      val name = h.name.toString.toLowerCase(java.util.Locale.ROOT)
      if name == "set-cookie" then setCookies += h.value
      else if !DropResponseHeaderNames.contains(name) then
        merged.update(name, merged.get(name).map(prev => s"$prev, ${h.value}").getOrElse(h.value))
    }
    (merged.toVector, setCookies.toVector)

  /** Standalone status answer (429 / 502 / 503 shapes) with a one-frame plain body. */
  private def respondStatus(
    requestId: String,
    status: Int,
    contentType: String,
    body: String,
    extraHeaders: Vector[(String, String)] = Vector.empty
  ): IO[Unit] =
    sender.send(
      PortalWireCodec.encode(
        PortalWireCodec.HttpResponse(
          requestId,
          status,
          Vector("content-type" -> contentType) ++ extraHeaders,
          Vector.empty
        )
      )
    ) *>
      // Every cycle ends with a `more=false` frame — empty body included; the
      // ingress terminates the browser stream on that frame alone.
      sender.send(
        PortalWireCodec.encode(PortalWireCodec.BodyFrame(requestId, 0, more = false, enc = None, body.getBytes(UTF_8)))
      )

  // ────────────────────────── WS face ──────────────────────────

  /**
   * ws_open handling (design 3.3 "每周期 fiber 对"): connect the loopback WS,
   * register the cycle, start BOTH pump fibers, then queue the open result.
   * The whole body is spawned OFF the mailbox (connect can take up to the
   * connect timeout).
   *
   * v1.1 D9 consumption face (contract 2.6): a `headers` object on the frame
   * is injected into the loopback handshake request (the browser session
   * cookie crosses the bridge verbatim — `headers.cookie` hits the local
   * GatewayAuth session track). Absent `headers` keeps the exact v1 shape.
   *
   * ROLLOUT HARD ORDER (contract 2.6, freeze first then send): a host running
   * the pre-v1.1 codec accepts this frame but SILENTLY DROPS the `headers`
   * field (unknown extra keys), so the handshake proceeds WITHOUT the bridge
   * headers and session-cookie crossing silently degrades — the local auth
   * falls back to its remaining faces and the tunnel WS surface is not
   * promised available in that window. Tunnel WS sessionization goes live only
   * after both ends run v1.1 codecs.
   *
   * Uplink ordering without buffering: the local listener does NOT request
   * delivery in `onOpen`; the cycle is ACTIVATED only after the pumps are
   * running and the ws_open_result sits at the head of the uplink queue —
   * the JDK therefore delivers no local frame before that, so the relay sees
   * ws_open_result strictly before any ws_frame of the same cycle.
   */
  private def handleWsOpen(frame: PortalWireCodec.WsOpen): IO[Unit] =
    val requestId = frame.requestId
    val uri = s"ws://127.0.0.1:${deps.faces.gatewayPort}${frame.path}"
    val cycle = new WsCycle(requestId)
    connectLocalWs(uri, frame.subprotocol, frame.headers, cycle)
      .flatMap { local =>
        IO {
          cycle.local = local
          wsCycles.put(requestId, cycle)
        } *>
          startPumps(cycle) *>
          IO {
            cycle.queueOpenResult(accepted = true, status = 101)
            cycle.activate()
          }
      }
      .handleErrorWith { e =>
        val status = e match
          case hs: WebSocketHandshakeException => Option(hs.getResponse).map(_.statusCode()).getOrElse(0)
          case _ => 0
        logger.warn(
          s"portal ws_open failed: requestId=$requestId path=${frame.path} " +
            s"error=${NeblinkRelayTunnel.describeErr(e)} — answering accepted=false status=$status"
        ) *>
          // No cycle was registered, so nothing can follow this frame: a
          // direct send is safe (we are already off the mailbox).
          sender.send(
            PortalWireCodec.encode(PortalWireCodec.WsOpenResult(requestId, accepted = false, status = status))
          )
      }
      .start
      .void

  end handleWsOpen

  private def connectLocalWs(
    uri: String,
    subprotocol: Option[String],
    headers: Option[PortalWireCodec.Headers],
    cycle: WsCycle
  ): IO[WebSocket] =
    // 阶段 1 收编（2026-12-02）：HttpClient+WebSocketBuilder 构造进层
    // （`HttpFaces.wsConnect`——HTTP/1.1、回环直连 `of(null)`、LocalConnectTimeoutSec）。
    // 本类不再有任何拨号构造面；完成语义留腿（IO.fromCompletableFuture，无显式 .get）。
    IO(
      nebflow.net.HttpFaces.wsConnect(
        nebflow.net.WsConnectRequest(
          uri = URI.create(uri),
          listener = new LocalWsListener(cycle),
          subprotocol = subprotocol,
          // Stage C: self-signed tunnel-origin mark on the loopback handshake —
          // the WS face has no mechanical origin signal (the socket IS loopback),
          // so this header is the tunnel discriminator GatewayAuth consumes. A
          // client-supplied same-named header never survives wsHandshakeHeaders.
          headers = headers.toList.flatMap(wsHandshakeHeaders) ++ TunnelOriginMark.injectHeader.toList,
          connectTimeout = LocalConnectTimeoutSec.seconds,
          version = Some(HttpClient.Version.HTTP_1_1)
        )
      )
    ).flatMap(cf => IO.fromCompletableFuture(IO(cf)))

  private def startPumps(cycle: WsCycle): IO[Unit] =
    downPumpLoop(cycle).start.flatMap(f => IO(cycle.downPump.set(Some(f)))) *>
      upPumpLoop(cycle).start.flatMap(f => IO(cycle.upPump.set(Some(f))))

  /**
   * Downlink pump (relay → local): drains the cycle's bounded inbox into the
   * local WS, one bounded send at a time — a stalled local peer stalls ONLY
   * this cycle's pump (design 3.3 per-cycle fiber pair), never the mailbox.
   */
  private def downPumpLoop(cycle: WsCycle): IO[Unit] =
    IO.interruptible(cycle.toLocal.take()).flatMap {
      case WsCycle.DownlinkItem.Frame(frame) =>
        forwardToLocal(cycle, frame).flatMap { ok =>
          if ok then downPumpLoop(cycle) else IO.unit // forward failure dropped the cycle
        }
      case WsCycle.DownlinkItem.LocalClose(code, reason) =>
        // Server-initiated ws_close: drain-then-close — pending frames went
        // first, now close the local WS. Validate close code/reason per JDK
        // WebSocket.sendClose rules (1000 or 3000..4999, reason <= 123 UTF-8 bytes)
        // so invalid relay close codes don't throw IllegalArgumentException and
        // leave the local socket open; on any failure (or after sendClose),
        // abort if needed and signal Stop so upPump never leaks.
        val validCode = if code == 1000 || (code >= 3000 && code <= 4999) then code else 1000
        val safeReason = PortalTunnelBridge.truncateUtf8(Option(reason).getOrElse(""), 123)
        IO.blocking {
          try
            cycle.local.sendClose(validCode, safeReason).get(500, TimeUnit.MILLISECONDS)
            ()
          catch
            case _: Exception =>
              try cycle.local.abort()
              catch case _: Exception => ()
        } *> IO {
          cycle.offerControl(WsCycle.UplinkItem.Stop)
          cycle.uplinkSignal.release()
        }
      case WsCycle.DownlinkItem.LocalGone =>
        // The local endpoint died (onClose/onError): nothing more to forward.
        IO.unit
    }

  private def forwardToLocal(cycle: WsCycle, frame: PortalWireCodec.WsFrame): IO[Boolean] =
    val local = cycle.local
    if local == null then IO.pure(false)
    else
      val fut =
        if frame.kind == "text" then local.sendText(new String(frame.data, UTF_8), frame.fin)
        else local.sendBinary(java.nio.ByteBuffer.wrap(frame.data), frame.fin)
      IO.blocking(fut.get(LocalSendTimeoutSec.toLong, TimeUnit.SECONDS))
        .as(true)
        .handleErrorWith { e =>
          // We are ON the downlink pump's own stack: use the self-safe drop
          // (abort local first, cancel only the OTHER pump, never self).
          dropFromDownPump(cycle, s"local ws send failed (${NeblinkRelayTunnel.describeErr(e)})").as(false)
        }

  /**
   * Uplink pump (local → relay): drains the cycle's bounded inbox to the
   * relay socket (serialized through [[RelayFrameSender]]), preserving the
   * FIFO the local listener produced. Exits on the RelayClose tail marker
   * (close propagated up) or on a relay send failure (cycle dropped).
   *
   * 阶段 1（2026-12-05）：取件口改为**控制件优先**（[[takeUplinkItem]]），本周期
   * 数据件仍逐件保序；关闭帧仍在数据件之后（`nextUplinkForPump` 的保序纪律）。
   */
  private def upPumpLoop(cycle: WsCycle): IO[Unit] =
    takeUplinkItem(cycle).flatMap {
      case WsCycle.UplinkItem.OpenResult(accepted, status) =>
        sender
          .send(
            PortalWireCodec.encode(
              PortalWireCodec.WsOpenResult(cycle.requestId, accepted, status)
            )
          )
          .flatMap(_ => upPumpLoop(cycle))
          .handleErrorWith(e =>
            // We are ON the uplink pump's own stack: self-safe drop.
            dropFromUpPump(cycle, s"uplink open-result send failed (${NeblinkRelayTunnel.describeErr(e)})")
          )
      case WsCycle.UplinkItem.Frame(frame) =>
        sender
          .send(PortalWireCodec.encode(frame))
          .flatMap(_ => upPumpLoop(cycle))
          .handleErrorWith(e =>
            dropFromUpPump(cycle, s"uplink frame send failed (${NeblinkRelayTunnel.describeErr(e)})")
          )
      case WsCycle.UplinkItem.Sharded(kind, data) =>
        // v1.3（契约 2.14 同帧族替代）：portal-v2 周期的应用消息一律
        // ws_data_frame。Sharded 件由 listener 在 v2 能力下产生（消息级记账，
        // 压缩判定+切片都发生在发送位上——设计 §7）；本 pump 单 fiber 逐片等
        // 完成 ⇒ 线序 = seq 序，与既有 ws_frame 有序流同构。每片独立过
        // RelayFrameSender：不可压满片 256KiB raw → base64 ≈349K 字符 = bulk
        // 车道（与 body_frame 同档）；gzip 片更小，小片落控制车道 = 既有
        // 「尾片同口径」（设计 §7，ControlGrantCap 防洪）。
        //
        // 阶段 3（2026-12-05，灰度默认关）：切片尺寸由 [[observeShardSize]] 取——
        // 关闭态返回既有 [[WsShardBytes]]（逐字），打开态返回自适应控制器当前值。
        PortalTunnelBridge
          .encodeWsUplink(portalV2 = true, cycle.requestId, kind, data, observeShardSize(cycle))
          .traverse_(sender.send)
          .flatMap(_ => upPumpLoop(cycle))
          .handleErrorWith(e =>
            dropFromUpPump(cycle, s"uplink shard send failed (${NeblinkRelayTunnel.describeErr(e)})")
          )
      case WsCycle.UplinkItem.RelayClose(code, reason) =>
        sender
          .send(PortalWireCodec.encode(PortalWireCodec.WsClose(cycle.requestId, code, reason)))
          .flatMap(_ => cancelPump(cycle.downPump)) // tail: stop the other pump, this one returns
          .handleErrorWith(_ => IO.unit) // relay socket dying; teardown owns the rest
      case WsCycle.UplinkItem.Stop =>
        cancelPump(cycle.downPump)
    }

  /**
   * 阶段 1 取件口（2026-12-05，中继通路分离 C 批）：唤醒**只**由「入队」事件驱动
   * （`WsCycle.uplinkSignal`，数据与控制入队各释放一次），没有任何轮询节拍、没有
   * 墙钟判死——与 #949 的拍退避纪律同源（拍只用于等容量，不用于判死）。
   * 取件顺序由 [[PortalTunnelBridge.WsCycle.nextUplinkForPump]] 单点决定。
   */
  private def takeUplinkItem(cycle: WsCycle): IO[WsCycle.UplinkItem] =
    IO.interruptible(cycle.uplinkSignal.acquire()).flatMap { _ =>
      Option(cycle.nextUplinkForPump()) match
        case Some(item) => IO.pure(item)
        case None => takeUplinkItem(cycle) // 信号与件数瞬态失配：再取一拍（无自旋，信号已归零）
    }

  /**
   * 阶段 3（2026-12-05）观测点与切片尺寸取值单点：窗口内每发一条消息记一个批次
   * （[[WsShardAdaptive.Controller.observeShard]] 同时负责窗口到点的决策）。
   *
   * 灰度关闭（`shardAdaptive = None`）⇒ 直接返回既有 [[WsShardBytes]]，**不**读
   * 任何计数、不取时间戳——关闭态零行为变化也零新增开销。打开态只读四个既有
   * 只读累计量 + 两条上行队列的当前深度（`size()` 为 O(1)），无阻塞、无 IO。
   */
  private def observeShardSize(cycle: WsCycle): Int =
    shardAdaptive match
      case Some(sizer) =>
        sizer.observeShard(
          System.currentTimeMillis(),
          WsShardAdaptive.Signals(
            controlDeferredTotal = sender.controlDeferredCount,
            controlDroppedTotal = sender.controlDroppedCount,
            writeStallTotal = PortalRelayMetrics.writeStallCount,
            deadLetterTotal = PortalRelayMetrics.deadLetterEnqueuedCount,
            backlogDepth = cycle.uplink.size() + cycle.uplinkControl.size(),
            backlogCapacity = WsQueueSlots + UplinkControlSlots
          )
        )
      case None => WsShardBytes

  /** Mailbox action for ws_frame: a non-blocking inbox offer — never blocks the consumer. */
  private def feedWsFrame(frame: PortalWireCodec.WsFrame): IO[Unit] =
    Option(wsCycles.get(frame.requestId)) match
      case None =>
        logger.warn(s"portal ws_frame dropped: no open ws cycle requestId=${frame.requestId}")
      case Some(cycle) =>
        if !cycle.toLocal.offer(WsCycle.DownlinkItem.Frame(frame)) then
          dropWsCycle(cycle, "downlink inbox full (local peer stalled)")
        else IO.unit

  /**
   * v1.3 下行重组（契约 2.14）：`ws_data_frame` 喂进该 cycle 的重组槽；
   * `more=false` 到齐 ⇒ 组装原字节按既有 `DownlinkItem.Frame` 投递（本地转发
   * 面零变化，inbox 仍按**消息**记账——设计 §7）。violation（seq 违规 / 同消息
   * enc·kind 混值 / 累计超 cap）⇒ 丢**整个** cycle（契约 2.14 流级纪律，镜像
   * body_frame 丢环——有序流上「挖洞续流」比显式断环更伤）。重组无独立计时：
   * 终结帧缺席归 cycle 撕除面（teardown / 隧道重连摘除即随 cycle 对象消亡，
   * 设计 §4.4「无新增计时器」）。enc=gzip 消息在 more=false 到齐处**一次**解压
   * （契约 2.14「解压只发生在重组完成处，绝不逐帧」）；坏流（魔数/deflate/CRC/
   * 截断）或解压输出超 cap = violation ⇒ 丢整个 cycle——fail-closed 沿袭 B0
   * 占位语义，绝不把损坏字节或未钳制载荷投给本地 face。
   */
  private def feedWsDataFrame(frame: PortalWireCodec.WsDataFrame): IO[Unit] =
    Option(wsCycles.get(frame.requestId)) match
      case None =>
        logger.warn(
          s"portal ws_data_frame dropped: no open ws cycle requestId=${frame.requestId} seq=${frame.seq}"
        )
      case Some(cycle) =>
        cycle.reasm.feed(frame) match
          case Left(reason) =>
            // 毒丸面（压缩降流量方案 B 批）：解压失败 ⇒ 粘性回退位＋撕连接重连；
            // 其余 violation（seq/kind/enc 混值、超 cap）维持契约 2.14 丢环纪律。
            // 两者都丢整个 cycle——毒丸只是额外的隧道级回退腿。
            markCompressionPoison(reason) *> dropWsCycle(cycle, s"ws_data_frame reassembly violation: $reason")
          case Right(None) => IO.unit // 已缓冲，等后续分片
          case Right(Some((kind, bytes))) =>
            if !cycle.toLocal.offer(
                WsCycle.DownlinkItem.Frame(PortalWireCodec.WsFrame(frame.requestId, kind, bytes, fin = true))
              )
            then dropWsCycle(cycle, "downlink inbox full at reassembly completion (local peer stalled)")
            else IO.unit

  /**
   * 压缩毒丸判定与置位（压缩降流量方案 B 批）：violation 原因以
   * [[PortalTunnelBridge.GzipDecodeFailureMark]] 开头（[[PortalTunnelBridge.gunzipBytes]]
   * 的 decode-failure 面：非魔数/deflate 损坏/CRC 尾码错/截断）⇒ 解压失败＝对端
   * 压缩面已坏 ⇒ CAS 置粘性位 [[PortalTunnelBridge.compressionPoisoned]]；置位成功
   * 的那一次补显式 WARN 并触发 [[onCompressionPoison]]（隧道侧实现=撕本连接⇒既有
   * 重连梯子重连；粘性位 ⇒ 重连连接不 offer v2 ⇒ 回退到不压缩，直到进程重启）。
   * 位已置（重复坏流）只丢环、不重复撕连接；其它 violation 原因（seq/kind/enc 混
   * 值、解压/重组超 cap）非毒丸面——单流事故/攻击由契约 2.14 丢环纪律钳制，永久
   * 回退是把单帧事故放大成全程降级，不做。
   */
  private def markCompressionPoison(reason: String): IO[Unit] =
    if reason.startsWith(PortalTunnelBridge.GzipDecodeFailureMark)
      && PortalTunnelBridge.compressionPoisoned.compareAndSet(false, true)
    then
      logger.warn(
        s"portal compressed frame poison pill: $reason — sticky compression fallback engaged " +
          "(tunnel abort + reconnect without the portal-v2 offer)"
      ) *> onCompressionPoison.handleErrorWith { e =>
        logger.warn(s"compression poison leg errored (${NeblinkRelayTunnel.describeErr(e)})")
      }
    else IO.unit

  /** Mailbox action for ws_close: enqueue the drain-then-close marker — never blocks the consumer. */
  private def handleWsClose(frame: PortalWireCodec.WsClose): IO[Unit] =
    Option(wsCycles.remove(frame.requestId)) match
      case None =>
        logger.debug(s"portal ws_close for unknown cycle requestId=${frame.requestId} — ignored")
      case Some(cycle) =>
        cycle.relayClosed.set(true)
        logger.info(
          s"portal ws_close from relay: requestId=${frame.requestId} code=${frame.code} reason=${frame.reason}"
        ) *> (
          if !cycle.toLocal.offer(WsCycle.DownlinkItem.LocalClose(frame.code, frame.reason)) then
            dropWsCycle(cycle, "downlink inbox full at ws_close")
          else IO.unit
        )

  /**
   * EXTERNAL drop (mailbox consumer / teardown-adjacent paths — NOT on a pump
   * stack): unregister + abort the local WS first + cancel BOTH pumps. Safe
   * to cancel both because neither fiber is the caller.
   */
  private def dropWsCycle(cycle: WsCycle, reason: String): IO[Unit] =
    logger.warn(s"portal ws cycle dropped: requestId=${cycle.requestId} reason=$reason")
    IO { wsCycles.remove(cycle.requestId, cycle) } *> abortLocal(cycle) *> cancelPumps(cycle)

  /**
   * SELF-SAFE drop, called from a pump fiber's OWN failure path: a pump must
   * never cancel itself — CE3 self-cancel either suspends until the fiber's
   * own completion (everything sequenced after it in this chain would never
   * run) or terminates early, and either way the local socket would leak to
   * the gateway's idle timeout (the cycle is already out of the map, so the
   * connection teardown sweep cannot reach it either). Hence the order:
   * unregister → ABORT the local WS → cancel only the OTHER pump; the calling
   * pump then simply returns and its loop ends.
   */
  private[neblink] def dropFromDownPump(cycle: WsCycle, reason: String): IO[Unit] =
    logger.warn(s"portal ws cycle dropped: requestId=${cycle.requestId} reason=$reason")
    IO { wsCycles.remove(cycle.requestId, cycle) } *> abortLocal(cycle) *> cancelPump(cycle.upPump)

  private[neblink] def dropFromUpPump(cycle: WsCycle, reason: String): IO[Unit] =
    logger.warn(s"portal ws cycle dropped: requestId=${cycle.requestId} reason=$reason")
    IO { wsCycles.remove(cycle.requestId, cycle) } *> abortLocal(cycle) *> cancelPump(cycle.downPump)

  private def abortLocal(cycle: WsCycle): IO[Unit] =
    IO.blocking {
      val local = cycle.local
      if local != null then
        try local.abort()
        catch case _: Exception => ()
    }.void

  private def cancelPumps(cycle: WsCycle): IO[Unit] =
    IO {
      wsCycles.remove(cycle.requestId, cycle) // idempotent two-arg remove
      (cycle.downPump.getAndSet(None), cycle.upPump.getAndSet(None))
    }.flatMap { (down, up) =>
      down.fold(IO.unit)(_.cancel).void *> up.fold(IO.unit)(_.cancel).void
    }

  private def cancelPump(
    ref: java.util.concurrent.atomic.AtomicReference[Option[cats.effect.Fiber[IO, Throwable, Unit]]]
  ): IO[Unit] =
    IO(ref.getAndSet(None)).flatMap(_.fold(IO.unit)(_.cancel)).void

  /**
   * JDK listener for the LOCAL side of a ws_open cycle. Every callback only
   * OFFERS into the cycle's bounded inboxes (plain Java queue offers — no IO,
   * no dispatcher, no mailbox): ordering is the queue FIFO, and blocking work
   * lives in the per-cycle pump fibers, never on the caller.
   */
  private final class LocalWsListener(val cycle: WsCycle) extends WebSocket.Listener:
    private val requestId = cycle.requestId

    override def onOpen(ws: WebSocket): Unit =
      // Activation-gated delivery: do NOT request here. The cycle activates
      // (request(1)) only after the ws_open_result is queued, pinning the
      // uplink order result-then-frames without early-frame buffering.
      ()

    private val messages = new PortalWsMessageAssembler()
    @volatile private var failed = false

    private def received(ws: WebSocket, kind: String, result: Either[String, Option[Array[Byte]]]): Unit =
      result match
        case Right(Some(bytes)) =>
          // #949：offerUp 现在排队等容量（满则拍退避，不丢）——返回即「件已收下」。
          // request(1) 因此后置到收下之后：inbox 积压时本地 peer 在这里第一次被
          // 真实背压（JDK 停发 ⇒ 本地 app 慢下来），而不是「照常放行+丢件」。
          // v1.3（契约 2.14/2.15）：portal-v2 ⇒ 消息级 Sharded 件（切片在 uplink
          // pump 的发送位上，inbox 记账保持消息粒度）；非 v2 ⇒ 原 ws_frame 路
          // 径逐字不变（回落面 golden）。
          val item =
            if portalV2 then WsCycle.UplinkItem.Sharded(kind, bytes)
            else WsCycle.UplinkItem.Frame(PortalWireCodec.WsFrame(requestId, kind, bytes, fin = true))
          offerUp(item)
          ws.request(1)
        case Right(None) => ws.request(1)
        case Left(reason) =>
          failed = true
          messages.reset()
          wsCycles.remove(requestId, cycle)
          val code = if reason == "message-too-large" then 1009 else 1002
          logger.warnSync(
            s"portal local ws rejected frame: requestId=$requestId source=assembler-left code=$code reason=$reason"
          )
          offerUp(WsCycle.UplinkItem.RelayClose(code, reason))
          cycle.toLocal.offer(WsCycle.DownlinkItem.LocalGone)
          ws.abort()

    override def onText(ws: WebSocket, data: CharSequence, last: Boolean): CompletionStage[?] =
      if !failed && !cycle.relayClosed.get() then received(ws, "text", messages.text(data, last))
      null

    override def onBinary(ws: WebSocket, data: java.nio.ByteBuffer, last: Boolean): CompletionStage[?] =
      if !failed && !cycle.relayClosed.get() then received(ws, "binary", messages.binary(data, last))
      null

    override def onClose(ws: WebSocket, statusCode: Int, reason: String): CompletionStage[?] =
      messages.reset()
      if !failed then
        failed = true
        wsCycles.remove(requestId, cycle)
        if cycle.relayClosed.get() then
          logger.debugSync(
            s"portal local ws closed after relay ws_close: requestId=$requestId code=$statusCode reason=$reason"
          )
          offerUp(WsCycle.UplinkItem.Stop)
        else
          logger.infoSync(
            s"portal local ws closed: requestId=$requestId source=local-onClose code=$statusCode reason=$reason"
          )
          offerUp(WsCycle.UplinkItem.RelayClose(statusCode, reason))
        cycle.toLocal.offer(WsCycle.DownlinkItem.LocalGone)
      null

    override def onError(ws: WebSocket, error: Throwable): Unit =
      messages.reset()
      if !failed then
        failed = true
        wsCycles.remove(requestId, cycle)
        if cycle.relayClosed.get() then
          logger.debugSync(
            s"portal local ws ended after relay ws_close: requestId=$requestId err=${NeblinkRelayTunnel.describeErr(error)}"
          )
          offerUp(WsCycle.UplinkItem.Stop)
        else
          logger.warnSync(
            s"portal local ws error: requestId=$requestId source=local-onError code=1011 err=${NeblinkRelayTunnel.describeErr(error)}"
          )
          offerUp(WsCycle.UplinkItem.RelayClose(1011, error.getClass.getSimpleName))
        cycle.toLocal.offer(WsCycle.DownlinkItem.LocalGone)

    /** #949：uplink 满态处置核心在 [[offerUplinkAwaitCapacity]]（排队等容量，不丢件）。 */
    private def offerUp(item: WsCycle.UplinkItem): Unit =
      offerUplinkAwaitCapacity(cycle, item)
  end LocalWsListener

  /**
   * #949（2026-10-26）——修前这里「满了就丢 + 每次一条 WARN」：丢件=浏览器流
   * 永久缺帧，且固定 2-3 个 requestId 每秒数条刷了 2000 行（无退避无同因去重，
   * 死循环空烧 CPU）。修后 = **排队等容量**：拍退避（[[UplinkBackoff]]，翻倍
   * 封顶，零墙钟无放弃时限）等待 pump 腾位；同因 WARN 走 [[UplinkFullAlarm]]
   * 限频（首条 + 每 32 事件一条，状态变化即报）；本地 peer 由调用方的
   * `request(1)` 窗口第一次被真实背压。退出只有两个事件：拿到容量；周期死亡
   * （注册表摘除）——死亡件进 [[PortalUplinkDeadLetter]] 落盘补投，永不静默
   * 消失（#944「宁重勿丢」同款语义）。package-private：spec 直驱。
   */
  private[neblink] def offerUplinkAwaitCapacity(cycle: WsCycle, item: WsCycle.UplinkItem): Unit =
    if WsCycle.isControlItem(item) then
      // 阶段 1（中继通路分离 C 批 2026-12-05）：控制件（`relay_close` /
      // `ws_open_result`）走**独立队列**，不参与数据容量等待——它按件数记账
      // （容量 [[PortalTunnelBridge.UplinkControlSlots]]），永不因数据积压而死信。
      // 修前它与数据件共用这条 64 槽 FIFO：数据打满后控制件进 capacity-wait，
      // 周期一死就落死信（实测 `kind=relay_close bytes=0
      // source=uplink-wait-cycle-death`）。
      cycle.offerControl(item)
      cycle.uplinkSignal.release()
    else
      var accepted = cycle.uplink.offer(item)
      var waited = false
      while !accepted && !cycleDead(cycle) do
        waited = true
        PortalRelayMetrics.recordUplinkBackpressure()
        cycle.alarm
          .strike(cycle.uplink.size(), PortalTunnelBridge.WsQueueSlots, cycle.itemBytes(item))
          .foreach(logger.warnSync)
        // 拍退避：轮次 = 本回合已历满态事件数；若 sender 正处于写停顿态，额外加速退避减少无效自旋。
        val baseRound = cycle.alarm.strikeCount.toInt.max(1)
        val round = if sender.isWriteStalled then baseRound + 2 else baseRound
        UplinkBackoff.park(round = round)
        accepted = cycle.uplink.offer(item)
      if accepted then
        cycle.uplinkSignal.release() // 数据件同样由入队事件唤醒 pump（无轮询）
        if waited then cycle.alarm.recovered().foreach(logger.infoSync)
      else
        // 周期已死而件未走（pump 死亡/周期被摘）：死信落盘，状态变化即报。
        PortalUplinkDeadLetter.enqueueSync(
          cycle.requestId,
          PortalUplinkDeadLetter.SourceWaitCycleDeath,
          cycle.itemKind(item),
          PortalWireCodec.encode(cycle.itemFrame(item)),
          cycle.itemBytes(item),
          "cycle left the registry while the uplink inbox was full (pump dead / cycle dropped)",
          cycle.uid
        )
  end offerUplinkAwaitCapacity

  /** 周期死亡事件：注册表里已不是本周期（摘除即死——teardown/双 pump 失败路径都在此摘）。 */
  private def cycleDead(cycle: WsCycle): Boolean = wsCycles.get(cycle.requestId) ne cycle

  // ────────────────────────── console ticket mint ──────────────────────────

  /**
   * Policy chain lifted to [[PortalTunnelDeps.mintConsoleTicket]] (phase 3b,
   * plan §3.4 — single implementation, gate subset parameterized): the relay
   * mint point enforces the binding gate (unbound => `unbound`) plus the
   * shared budget (`rate_limited`); the local break-glass mint point shares
   * the SAME chain with the binding gate exempted. Success => ticket +
   * expiresInSec (90s TTL, plan §3.4).
   */
  private def handleConsoleTicketMint(frame: PortalWireCodec.ConsoleTicketMint): IO[Unit] =
    val result: IO[PortalWireCodec.ConsoleTicketResult] =
      deps
        .mintConsoleTicket(frame.accountSub, ConsoleTicketStore.OriginRelayMint, enforceBindingGate = true)
        .map {
          case Right(issued) =>
            PortalWireCodec.ConsoleTicketResult(
              requestId = frame.requestId,
              mintId = frame.mintId,
              ticket = Some(issued.token),
              expiresInSec = Some(issued.expiresInSec.toInt),
              error = None
            )
          case Left(err) => mintError(frame, err)
        }
    // One-shot answer: spawned OFF the mailbox (the consumer never waits on
    // the relay socket; a single result frame has no ordering dependency).
    result.flatMap(r => sender.send(PortalWireCodec.encode(r))).start.void

  end handleConsoleTicketMint

  private def mintError(frame: PortalWireCodec.ConsoleTicketMint, error: String): PortalWireCodec.ConsoleTicketResult =
    PortalWireCodec.ConsoleTicketResult(
      requestId = frame.requestId,
      mintId = frame.mintId,
      ticket = None,
      expiresInSec = None,
      error = Some(error)
    )

  // ────────────────────────── binding control ──────────────────────────

  /**
   * `revoked` (judgment-table row 1): terminal state + persist, invalidate
   * every console ticket, stop serving the relay tool face (enforced at the
   * tunnel's handleRelayRequest), short-circuit session self-heal, probe the
   * relay at low frequency until row 4 clears the state.
   *
   * Phase 3b (plan §5 row 1) fulfills the "full-session revocation" note:
   * the SAME signal additionally revokes every relay-mint gateway session
   * (via the bound faces port) and every nf path-read ticket (via the deps
   * port). `local-ticket` sessions survive ON PURPOSE — the break-glass
   * escape (v3 :290) — and cannot renew themselves (the AuthAdmin face is
   * file-token Bearer only).
   */
  private def handleBindingControl(frame: PortalWireCodec.BindingControl): IO[Unit] =
    frame.kind match
      case "revoked" =>
        deps.bindingState.markUnbound().flatMap { transitioned =>
          deps.consoleTickets.revokeAll().flatMap { dropped =>
            (
              deps.faces.sessionRevocation.getOrElse(IO.pure(0)),
              deps.faces.nfTicketRevocation.getOrElse(deps.revokeNfTickets)
            )
              .mapN((sessionsDropped, nfTicketsDropped) =>
                logger.warn(
                  "BindingControl revoked: host binding is TERMINAL — console tickets invalidated " +
                    s"(dropped=$dropped, transitioned=$transitioned, sessionsDropped=$sessionsDropped, " +
                    s"nfTicketsDropped=$nfTicketsDropped); the relay tool face stops serving " +
                    "and no session self-heal/re-login will be attempted"
                )
              )
          }
        }
      case other =>
        logger.warn(
          s"BindingControl kind=$other received — the quiesce/stand-down family is not implemented " +
            "in this phase (phase 5 migration face); frame dropped"
        )

  // ────────────────────────── teardown ──────────────────────────

  /**
   * Connection-end cleanup: cancel every open body cycle's app-run fiber,
   * stop every WS cycle's pump pair, and abort every local WS (its onClose
   * offers a final close marker whose uplink send will fail fast on the dead
   * relay socket — harmless).
   */
  def teardown(): IO[Unit] =
    IO {
      val channels = new java.util.ArrayList[BodyChannel]()
      bodyChannels.values.forEach(channels.add)
      bodyChannels.clear()
      val cycles = new java.util.ArrayList[WsCycle]()
      wsCycles.values.forEach(cycles.add)
      wsCycles.clear()
      (channels, cycles)
    }.flatMap { (channels, cycles) =>
      def drain[A](list: java.util.ArrayList[A]): List[A] =
        val out = scala.collection.mutable.ListBuffer.empty[A]
        list.forEach(out += _)
        out.toList
      drain(channels).traverse_(cancelCycle) *>
        drain(cycles).traverse_(cancelPumps) *>
        // #949 面二：连接收尾时仍在 uplink inbox 排队的件 ⇒ 死信落盘（带来源
        // 与 requestId），relay 恢复后按序补投——永不静默消失（#944 同款）。
        drain(cycles).traverse_(preservePendingUplink) *>
        IO {
          drain(cycles).foreach { c =>
            val local = c.local
            if local != null then
              try local.abort()
              catch case _: Exception => ()
          }
        }
    }

  /**
   * #949：一个周期的 uplink inbox 全量残件进死信区（同步核心，单件写失败不抛）。
   * 顺序 = 队列 FIFO（poll 序 == 入队序，死信文件名序保序补投）。
   *
   * 阶段 1（2026-12-05）起**两条队列都要收**：数据队列先落盘（远端按序补投时先见
   * 数据），控制队列随后——周期已死，其 `open_result`/`relay_close` 补投与否对
   * 远端都是「无此周期即丢」，落盘只为可审计、不为语义。
   */
  private def preservePendingUplink(c: WsCycle): IO[Unit] = IO {
    def drain(queue: java.util.concurrent.BlockingQueue[WsCycle.UplinkItem]): Unit =
      var item = queue.poll()
      while item != null do
        PortalUplinkDeadLetter.enqueueSync(
          c.requestId,
          PortalUplinkDeadLetter.SourceTeardown,
          c.itemKind(item),
          PortalWireCodec.encode(c.itemFrame(item)),
          c.itemBytes(item),
          "connection ended with the item still queued in the uplink inbox",
          c.uid
        )
        item = queue.poll()
    drain(c.uplink)
    drain(c.uplinkControl)
  }

  /**
   * #949 面二·补投腿：按入队序把死信区残件经**当前连接**的 sender 补投上去
   * （成功出队、失败留盘等下一轮重连；单件炸不拖垮其余）。由
   * [[PortalConnection.armLifecycle]] 在消费纤维起来后 fire-and-forget 驱动，
   * 零墙钟——触发只认「（重）连成功」这一事件，无重试节拍（#944 outboxDrain
   * 同款装配位）。
   */
  private[neblink] def replayDeadLetters: IO[Unit] =
    replayDeadLetters(
      batchSize = PortalTunnelBridge.DeadLetterReplayBatchSize,
      batchPause = PortalTunnelBridge.DeadLetterReplayBatchPause,
      maxEntries = PortalTunnelBridge.DeadLetterReplayMaxEntriesPerConn,
      maxBytes = PortalTunnelBridge.DeadLetterReplayMaxBytesPerConn
    )

  private[neblink] def replayDeadLetters(
    batchSize: Int,
    batchPause: scala.concurrent.duration.FiniteDuration,
    maxEntries: Int = PortalTunnelBridge.DeadLetterReplayMaxEntriesPerConn,
    maxBytes: Long = PortalTunnelBridge.DeadLetterReplayMaxBytesPerConn,
    maxAttempts: Int = PortalUplinkDeadLetter.DefaultMaxAttempts,
    retryBaseMs: Long = PortalUplinkDeadLetter.DefaultRetryBaseMs,
    retryCapMs: Long = PortalUplinkDeadLetter.DefaultRetryCapMs,
    nowMs: () => Long = () => System.currentTimeMillis()
  ): IO[Unit] =
    val sendEntry: PortalUplinkDeadLetter.Entry => IO[Unit] = entry =>
      if portalV2 && (entry.kind == "ws_data_frame" || entry.kind == "ws_frame") &&
        entry.bytes > currentWsShardBytes.toLong
      then
        PortalWireCodec.decode(entry.frameText) match
          case Right(f: PortalWireCodec.WsFrame) =>
            PortalTunnelBridge
              .encodeWsUplink(portalV2 = true, f.requestId, f.kind, f.data, currentWsShardBytes)
              .traverse_(sender.send)
          case _ =>
            sender.send(entry.frameText)
      else sender.send(entry.frameText)

    PortalUplinkDeadLetter
      .drainBatched(
        batchSize = batchSize,
        batchPause = batchPause,
        maxEntries = maxEntries,
        maxBytes = maxBytes,
        maxAttempts = maxAttempts,
        retryBaseMs = retryBaseMs,
        retryCapMs = retryCapMs,
        nowMs = nowMs,
        stopOnStall = true
      )(sendEntry)
      .flatMap {
        case PortalUplinkDeadLetter.DrainReport(Nil, Nil, Nil) => IO.unit
        case report =>
          IO(
            logger.infoSync(
              s"portal uplink dead-letter replay: replayed=${report.replayed.size} " +
                s"kept=${report.kept.size} dropped=${report.dropped.size}" +
                report.kept.take(3).map { (id, err) => s" [$id: $err]" }.mkString +
                report.dropped.take(3).map { (id, err) => s" [dropped $id: $err]" }.mkString
            )
          )
      }
      .handleErrorWith(e =>
        logger.warn(s"portal uplink dead-letter replay failed (entries kept on disk): ${e.getMessage}").void
      )

end PortalTunnelBridge

/**
 * Frames sent to the relay WS, serialized per socket (JDK sendText ordering
 * contract).
 *
 * portal-cycle 批（2026-10-15，复测 W1 两个失败面的修复件）——修前
 * `send` 只是「锁跨 `future.get(15s)`」，两个邻接失败面都出自该语义的盲区：
 *
 *  - **写停摆超时**（W1 `TimeoutException` ×5）：路径停摆时 future 在写预算内
 *    不完成 ⇒ 周期失败。但 `get` 超时**不取消** future——帧仍在写、JDK 单发位
 *    （`pendingTextOrBinary`）仍被它占着；修前丢掉了这个事实，下一帧
 *    `sendText` 撞位拿到已失败的 `IllegalStateException` future ⇒ 第二个健康
 *    周期被一个误导性错误连坐。修后：在飞 future 记账（[[inFlight]]），下一发
 *    **先排空**（有界）再入队——顺序由构造保证，路径在排空窗内恢复则周期存活。
 *  - **单发位瞬态碰撞**（W1 `ISE: Send pending` ×4）：心跳 ping/pong、ack、
 *    bind_confirm、relay_response 等**绕锁直发方**（控制面不得被 bulk 顶头
 *    阻塞，绕锁是有意的）恰在本方入队瞬间占位 ⇒ 修前一发拒接就整周期失败。
 *    修后：拒接（future 已失败携 `IllegalStateException` 且出向开）按瞬态
 *    处理——小额停等重试，有界；真写失败（IOException 族 / 出向已关的 ISE）
 *    照旧立即如实传播。
 *
 * 超时语义收紧为诚实三件：本周期失败携带**可读消息**的 `TimeoutException`；
 * **不 abort** socket（写仍可能完成——停摆不是会话死亡证据，撕会话不属于
 * sender 的权限）；在飞帧保持记账，不污染后续发送。
 *
 * 双车道让位（稳定性批 2026-10-26，作者 01:09「大文件传输→登录状态失效」归因
 * 修复腿①）——修前 `send` 只有「monitored 单锁 + 逐帧等写完」一个车道，
 * `synchronized` 是**非公平**监视器：5MB+ 传输的 bulk 泵逐帧释放后可立即重夺
 * 锁（barging），控制帧发送线程在锁上排队多久没有上界。被顶在队尾的控制帧族
 * 与后果（实测归因，见 reports/20261026_*_session-stability）：
 *   · 隧道活性 pong → relay 侧 2-miss liveness 判死撕隧道 → 骑隧道的浏览器
 *     WS + HTTP 周期全体塌方（传输中「登录状态失效」的第一现场）；
 *   · ws_frame（浏览器控制台 WS 的 pong）→ 前端 3-miss 自我逐出 → 重连风暴；
 *   · http_response 头 → ingress `PORTAL_RESP_HEADER_TIMEOUT`（15s）超窗回
 *     504 → 前端把传输拥堵误读成「中继平面凭据死」→ 重登引导链被拉动。
 * 修后：**小帧走控制车道**（[[RelayFrameSender.isControlSized]]：≤64KiB 字符
 * ——pong/ack/响应头/ws_frame 小消息同族；body_frame 256KiB→base64 ≈ 349K
 * 字符、readFile 大帧至 4MiB，全都进不了控制车道），控制车道在发送位排队序上
 * **越过 bulk 等待者**（[[controlWaiters]] 在拿锁前自增，bulk 在锁内让位等待）；
 * 等待上界从「无界（非公平监视器 + 洪峰泵）」收紧为「一个在飞帧的写完」。
 * bulk 饿死防线 = [[RelayFrameSender.ControlGrantCap]] 连续控制让位信用——超
 * 过后即使仍有控制等待者，下一个 bulk 也放行（控制帧小而稀，正常流远触不到）。
 * 车道决策只影响**不同流之间**的排队序：同一周期/流的帧仍由同一 fiber 顺序发
 * 出且逐帧等完成（http 头先于本体、body seq 单调、ws_frame 有序——构造不变），
 * 跨流重排与修前非公平监视器下的实际行为同权，不属契约面。
 */
private[neblink] final class RelayFrameSender(
  ws: WebSocket,
  sendTimeoutSec: Int = RelayFrameSender.SendTimeoutSec,
  pendingRetryMillis: Long = RelayFrameSender.PendingRetryMillis,
  /** 测试缝：连续控制让位信用上限（稳定性批 2026-10-26 双车道让位）。 */
  controlGrantCap: Int = RelayFrameSender.ControlGrantCap,
  /**
   * 大帧分片阈值（假死座位批 2026-12-03 ④第二层）：**业务**文本帧超过此长度改走
   * WS 文本分片（`sendText(part,false)…(part,true)`），每片一次独立车道获取。
   * 动机：JDK 单发位上「一个在飞帧的写完」是控制车道让位的时间上界——4MiB
   * readFile 帧 / 349K 字符 body_frame 在慢上行上单帧可写 10s+，pong/ping 在
   * 片界之前毫无插队机会 ⇒ relay 侧 3-miss 判死踢隧道（2026-12-03 07:00/08:43
   * 两轮 close-1001 的本机侧诱因）。分片后上界收紧为「一片的写完」（64KiB ≈
   * 慢链路 2s 内）。线面零变化：WS 分片对接收方（tokio 自动重组）透明，portal
   * JSON 载荷逐字不变；同一发送方逐片顺序发，片间跨流重排与既有让位语义同权。
   */
  fragmentChars: Int = RelayFrameSender.FragmentChars,
  /**
   * 阶段 2（中继通路分离 C 批 2026-12-05）：控制帧在「前驱帧仍占用单发位」时的
   * **可等预算**。修前这里有 1.5s 的硬预算（`ControlDrainTimeoutMs`），一过就抛
   * 异常丢帧——而一帧数据的在飞单元（44 KiB raw ≈60 K 字符 base64）在低速上行上
   * 写完就要 3s 起，于是「越忙越丢 pong、越丢越被服务端驱逐」。修后：等到预算
   * 上限为止一直重试（前驱释放的第一刻出线），预算只作为「真的救不回来」的止损。
   */
  controlWaitBudgetMs: Long = RelayFrameSender.ControlWaitBudgetMs,
  /** 阶段 2：控制节拍窗口触发线（距上次控制帧出线 ≥ 此值 ⇒ 控制面「过旧」）。 */
  controlWindowMs: Long = RelayFrameSender.ControlWindowAfterMs,
  /** 阶段 2：控制节拍窗口让位时长（数据帧主动让出发送位的一个窗口）。 */
  controlWindowParkMs: Long = RelayFrameSender.ControlWindowParkMs
):

  /**
   * 双车道让位锁（稳定性批 2026-10-26；替代修前的 `new Object` 监视器——非公平
   * 监视器允许 bulk 泵 barging，控制帧等待无上界，即「大传输饿死控制面」的
   * 机械根）。**公平模式**：锁等待 FIFO 化是车道让位的确定性基座（bulk 让位 =
   * 「取锁 → 见控制等待者 → await 重排队尾」，公平模式下让位轮转次数 = 排队
   * bulk 数，控制等待时间严格有界；非公平模式下规范无法钉出确定序列）。发送
   * 速率低（帧/百毫秒级），公平模式的吞吐代价可忽略；位置阶段（drainPrevious +
   * enqueueAndAwait）仍在锁内——与修前同构，JDK 单发位纪律零变化。
   */
  private val lock = new java.util.concurrent.locks.ReentrantLock(true)
  private val laneGate = lock.newCondition()

  /**
   * 正在等待发送位的**真正隧道控制帧**（pong / ping / ack / bind_confirm）计数。
   * 独占最高优先级车道：任何业务帧（含 ≤64 KiB 的 ws_frame 与死信重放）都不得排在它前面。
   */
  private val tunnelControlWaiters = new java.util.concurrent.atomic.AtomicInteger(0)

  /** 正在等待发送位的业务小帧（≤64 KiB）发送数。仅在无隧道控制帧等待时相对 bulk 让位。 */
  private val controlWaiters = new java.util.concurrent.atomic.AtomicInteger(0)

  /** 连续小帧让位计数（仅锁内读写）：小帧每放行一个 +1，bulk 放行即清零。 */
  private var bulkCredit: Int = 0

  /**
   * The last future this sender handed to `ws.sendText` that may still be in
   * flight — i.e. still holding the JDK single-send position. Guarded by
   * `lock`; null = position known free.
   */
  private var inFlight: CompletableFuture[WebSocket] = null
  @volatile private var stalledInFlight: Boolean = false
  private val lastStallAtMs = new java.util.concurrent.atomic.AtomicLong(0L)

  // ── 阶段 2（2026-12-05）：控制面欠帧与节拍窗口读数 ──────────────────────

  private val logger = NebflowLogger.forName("nebflow.neblink.relay")

  /** 最近一次**隧道控制帧**成功出线的时刻（0 = 本连接从未出线）。 */
  private val lastControlWriteAtMs = new java.util.concurrent.atomic.AtomicLong(0L)

  /** 最近一次给出「控制节拍窗口」的时刻（限频：每个窗口周期至多让位一次）。 */
  private val lastControlWindowAtMs = new java.util.concurrent.atomic.AtomicLong(0L)

  /** 控制帧因前驱占位而延后重试的次数（欠帧；出线后归零不再计入）。 */
  private val controlDeferred = new java.util.concurrent.atomic.AtomicLong(0L)

  /** 控制帧用尽可等预算仍未出线的次数（真丢弃；是告警面而非正常态）。 */
  private val controlDropped = new java.util.concurrent.atomic.AtomicLong(0L)

  private[neblink] def controlDeferredCount: Long = controlDeferred.get()

  private[neblink] def controlDroppedCount: Long = controlDropped.get()

  private[neblink] def lastTunnelControlWriteAt: Long = lastControlWriteAtMs.get()

  /** 最近一次写停顿后、或当前仍有停摆在飞帧占用单发位时返回 true（供背压与恢复决策读取，无锁）。 */
  private[neblink] def isWriteStalled: Boolean =
    stalledInFlight || {
      val t = lastStallAtMs.get()
      t > 0L && (System.currentTimeMillis() - t) <= sendTimeoutSec.toLong * 1000L
    }

  private[neblink] def lastWriteStallAt: Long = lastStallAtMs.get()

  /**
   * 真正的隧道控制帧（pong / ping / ack / bind_confirm）独占最高优先级发送口：
   * 任何业务帧（含 ≤64 KiB 的 ws_frame、死信重放、bulk）在锁内均让位于本车道。
   */
  def sendControl(text: String): IO[Unit] =
    sendWithLane(text, isTunnelControl = true)

  /**
   * Send one complete business text frame. The lock serializes ALL portal uplink
   * frames on this socket: `java.net.http.WebSocket.sendText` fails while the
   * previous text send has not completed, so concurrent fibers (mailbox
   * consumer + per-cycle streamers) must not race the position.
   */
  def send(text: String): IO[Unit] =
    sendWithLane(text, isTunnelControl = false)

  private def sendWithLane(text: String, isTunnelControl: Boolean): IO[Unit] =
    IO.blocking(sendWithLaneBlocking(text, isTunnelControl))

  /**
   * 隧道控制帧专用优先线程（假死座位批 2026-12-03 ④）的阻塞直写面：不经 CE
   * runtime（dispatcher 的 dispatch 本身要过被高负载拖慢的 io/compute 队列——
   * pong 还没起跑就已经迟到），锁与双车道纪律与 [[send]] 完全同一份。
   */
  private[neblink] def sendControlBlocking(text: String): Unit =
    sendWithLaneBlocking(text, isTunnelControl = true)

  /**
   * 车道体：每条业务/控制 JSON 帧始终整帧一次入线（`last = true`）。
   * 不可在 `sendText(part, false)` 与 `sendText(part, true)` 之间释放公平锁让其他
   * `sendText`（如 `pong`/`ping`/其他帧）插队：RFC 6455 与 JDK `WebSocket` 严禁在
   * 未闭合 `TEXT(FIN=0)` 分片中间插入另一条 `TEXT` 帧，否则会把插队帧拼进前一片并把
   * 下一片变成半截 JSON（2026-12-04 线上 `unknown variant body_frame` / `seq violation`
   * 根因）。片界让位由应用层 `BodyChunkBytes` / `WsShardBytes`（默认 44 KiB raw →
   * ~60 KiB JSON）保证。
   */
  private def sendWithLaneBlocking(text: String, isTunnelControl: Boolean): Unit =
    if isTunnelControl then sendControlWithDeferral(text)
    else sendSingleLane(text, isTunnelControl = false, last = true)

  /**
   * 阶段 2（中继通路分离 C 批 2026-12-05）——**欠帧不丢**：控制帧在前驱帧仍占用
   * 单发位时不再一次判死，而是在 `controlWaitBudgetMs` 内持续重试（25ms 一拍，
   * 与 `PendingRetryMillis` 同拍长），前驱一释放就抢位出线。修前这里 1.5s
   * （`ControlDrainTimeoutMs`）一到就抛 `previousStallTimeout` 把控制帧丢掉，
   * pong 的失败只落一条 debug ⇒ 静默丢拍 ⇒ relay 侧 3 拍无应答驱逐隧道。
   *
   * 只重试**可延期**异常（前驱占位 / 发送位未取到：这两种情形我们一字节都没写）。
   * 自身的写停摆（`writeStallTimeout`，那帧已交给 `sendText` 仍在飞）不重试——
   * 重发会写出重复帧。
   */
  /**
   * 控制帧可等预算的**生效值** = `min(controlWaitBudgetMs, sendTimeoutSec*1000)`。
   *
   * 控制预算大于帧预算的配置是无意义的：前驱帧自己最多等 `sendTimeoutSec` 就被判
   * 停摆、单发位随之释放或报死，控制帧再等更久只是空等（2026-12-05 作者裁定的加固
   * 点）。生产配比是 8s < 15s，取小值不改变生产行为；只有把 `sendTimeoutSec` 压到
   * 8s 以下的测试/极端配置才会被这条收敛。
   */
  private[neblink] val effectiveControlWaitBudgetMs: Long =
    math.max(0L, math.min(controlWaitBudgetMs, sendTimeoutSec.toLong * 1000L))

  private def sendControlWithDeferral(text: String): Unit =
    val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(effectiveControlWaitBudgetMs)
    var sent = false
    var firstAttempt = true
    while !sent do
      try
        // 帧尺寸读数只在首拍计一次：延期重试不是「又一帧」，重复计数会污染分桶读数。
        sendSingleLane(text, isTunnelControl = true, last = true, countFrame = firstAttempt)
        sent = true
      catch
        case d: RelayFrameSender.ControlDeferrable =>
          firstAttempt = false
          if System.nanoTime() >= deadlineNs then
            val n = controlDropped.incrementAndGet()
            if n % 8L == 1L then
              logger.warnSync(
                s"relay control frame dropped after a ${effectiveControlWaitBudgetMs}ms wait — the previous frame " +
                  s"still holds the single-send position (dropped=$n, deferred=${controlDeferred.get()}); " +
                  "the peer sees a missed pong"
              )
            throw d
          val _ = controlDeferred.incrementAndGet()
          parkBeforeRetry()
  end sendControlWithDeferral

  /**
   * 阶段 2——**控制节拍窗口**：控制面「过旧」（距上次控制帧出线 ≥ `controlWindowMs`，
   * 或本连接从未出线过控制帧）时，数据帧先让出发送位一个窗口，让随时可能到来的
   * 控制帧（服务端 3s 一拍 ping 的 pong）落在一个**空闲**的单发位上，而不是排在
   * 一个刚抢占位置的大帧之后。
   *
   * 限频：同一窗口周期内至多让位一次（`lastControlWindowAtMs`），最坏代价 =
   * 每 `controlWindowMs` 让出 `controlWindowParkMs`（默认 1.5s 内 100ms，约 6.7%
   * 占空比）。已有隧道控制等待者时不再额外让位——既有让位环本就把位置先给它。
   * 调用点必须持锁（`Condition.await` 要求）。
   */
  private def grantControlWindow(): Unit =
    if tunnelControlWaiters.get() == 0 then
      val now = System.currentTimeMillis()
      val lastWrite = lastControlWriteAtMs.get()
      val lastWindow = lastControlWindowAtMs.get()
      val stale = lastWrite == 0L || (now - lastWrite) >= controlWindowMs
      val windowFree = lastWindow == 0L || (now - lastWindow) >= controlWindowMs
      if stale && windowFree && controlWindowParkMs > 0L then
        lastControlWindowAtMs.set(now)
        laneGate.await(controlWindowParkMs, TimeUnit.MILLISECONDS)

  /** 一片（或整帧）的车道获取与发送：既有 2026-10-26 双车道让位体原样保留。 */
  private def sendSingleLane(text: String, isTunnelControl: Boolean, last: Boolean, countFrame: Boolean = true): Unit =
    if countFrame then PortalRelayMetrics.recordFrameChars(text.length)
    val smallBusiness = !isTunnelControl && RelayFrameSender.isControlSized(text)
    if isTunnelControl then tunnelControlWaiters.incrementAndGet()
    else if smallBusiness then controlWaiters.incrementAndGet()
    var waiterActive = isTunnelControl || smallBusiness
    try
      lock.lock()
      try
        if !isTunnelControl then
          // 阶段 2：控制面过旧时先让出一个窗口（数据帧不抢那一拍的位置）。
          grantControlWindow()
          if smallBusiness then
            // 业务小帧（含 ≤64 KiB ws_frame / 死信重放）也必须让位于真正的隧道控制帧。
            while tunnelControlWaiters.get() > 0 do laneGate.await(1, TimeUnit.SECONDS)
          else
            // bulk 让位环：优先让位于隧道控制帧，其次让位于小帧（受 controlGrantCap 上限约束）。
            while tunnelControlWaiters.get() > 0 || (controlWaiters.get() > 0 && bulkCredit < controlGrantCap) do
              laneGate.await(1, TimeUnit.SECONDS)
            bulkCredit = 0
        val nowNs = System.nanoTime()
        val positionDeadlineNs = nowNs + TimeUnit.SECONDS.toNanos(sendTimeoutSec.toLong)
        // 隧道控制帧（pong/ping）排空前驱使用短预算，避免被停摆 bulk 帧卡死 15s 锁而饿死心跳窗口。
        val drainDeadlineNs =
          if isTunnelControl then
            val capMs = math.max(50L, math.min(RelayFrameSender.ControlDrainTimeoutMs, sendTimeoutSec.toLong * 500L))
            nowNs + TimeUnit.MILLISECONDS.toNanos(capMs)
          else positionDeadlineNs
        drainPrevious(drainDeadlineNs)
        enqueueAndAwait(text, positionDeadlineNs, last)
        if isTunnelControl then lastControlWriteAtMs.set(System.currentTimeMillis())
        if smallBusiness then bulkCredit += 1
        ()
      finally
        // 先在锁内归零等待计数再 signalAll，避免被唤醒的业务线程看到陈旧计数再睡 1s。
        if waiterActive then
          if isTunnelControl then tunnelControlWaiters.decrementAndGet()
          else if smallBusiness then controlWaiters.decrementAndGet()
          waiterActive = false
        laneGate.signalAll()
        lock.unlock()
      end try
    finally
      if waiterActive then
        if isTunnelControl then tunnelControlWaiters.decrementAndGet()
        else if smallBusiness then controlWaiters.decrementAndGet()
  end sendSingleLane

  /**
   * A predecessor frame whose write budget expired (or that was interrupted
   * mid-await) may STILL be occupying the single-send position. Wait for it
   * (bounded by the remaining position budget) instead of letting our own
   * `sendText` bounce off the position with a misleading
   * IllegalStateException: if the stalled write completes, this send proceeds
   * and the cycle survives; if the budget exhausts, this send fails with an
   * honest stall error while the predecessor stays tracked for the next one.
   * A predecessor that completed EXCEPTIONALLY also frees the position — the
   * failure itself surfaces from our own send below (the socket is likely
   * broken; the tunnel liveness machinery owns that path).
   */
  private def drainPrevious(positionDeadlineNs: Long): Unit =
    val predecessor = inFlight
    inFlight = null
    if predecessor != null && !predecessor.isDone then
      val remainingNs = math.max(0L, positionDeadlineNs - System.nanoTime())
      try
        predecessor.get(remainingNs, TimeUnit.NANOSECONDS)
        stalledInFlight = false
      catch
        case _: TimeoutException =>
          // Still in flight ⇒ still holding the single-send position: keep the
          // accounting (the doc promise above) so the NEXT send drains it
          // instead of bouncing off the held position through the retry loop.
          inFlight = predecessor
          throw previousStallTimeout()
        case e: InterruptedException =>
          // Interrupted mid-drain: the predecessor was NOT cancelled and keeps
          // the position — same accounting as the timeout face.
          inFlight = predecessor
          Thread.currentThread().interrupt()
          throw e
        case _: ExecutionException =>
          stalledInFlight = false // position free either way; our send reports the socket honestly
      end try
    else stalledInFlight = false
    end if
  end drainPrevious

  /**
   * Enqueue behind the (now expected-free) single-send position and await the
   * wire write with a fresh full write budget. Transient position rejections
   * — an already-failed `IllegalStateException` future while the output is
   * open, i.e. a lock-BYPASSING control sender (heartbeat ping/pong, ack,
   * bind_confirm, relay_response) held the position at our instant — are
   * retried with a small park until the position budget runs out; they are
   * normal operation, never a cycle failure. Real write failures (IOException
   * family; ISE with the output already closed) propagate immediately.
   */
  private def enqueueAndAwait(text: String, positionDeadlineNs: Long, last: Boolean = true): Unit =
    var pendingRejection: Throwable = null
    var done = false
    while !done do
      if System.nanoTime() >= positionDeadlineNs then throw positionTimeout(pendingRejection)
      val fut: CompletableFuture[WebSocket] =
        try ws.sendText(text, last)
        catch
          // Defensive sync-throw face: the javadoc contract says
          // IllegalStateException when a previous send is pending (this JDK
          // returns a failed future instead — pinned by the pump-selfabort P1
          // real-socket fixture). Same verdict as the async face below: retry
          // while the output is open, real death otherwise.
          case e: IllegalStateException =>
            if ws.isOutputClosed() then throw e
            pendingRejection = e
            parkBeforeRetry()
            null
      if fut != null then
        inFlight = fut
        try
          // (InterruptedException propagates with `inFlight` still set on
          // purpose: the future was not cancelled and keeps the position —
          // the next send drains it, same accounting as drainPrevious.)
          fut.get(sendTimeoutSec.toLong, TimeUnit.SECONDS)
          inFlight = null
          done = true
        catch
          case e: ExecutionException =>
            inFlight = null
            e.getCause match
              case ise: IllegalStateException if !ws.isOutputClosed() =>
                pendingRejection = ise
                parkBeforeRetry()
              case c: Exception => throw c
              case c => throw new ExecutionException(c)
          case _: TimeoutException =>
            // Write budget exhausted while the frame is STILL in flight (`get`
            // with timeout does not cancel it — it keeps holding the single-send
            // position). Keep it tracked so the NEXT send drains instead of
            // bouncing off the position misleadingly; fail THIS cycle only and
            // never abort the socket: a stalled write is not a session death
            // verdict (the write may still complete once the path recovers).
            throw writeStallTimeout()

        end try

      end if

    end while

  end enqueueAndAwait

  private def parkBeforeRetry(): Unit =
    try Thread.sleep(pendingRetryMillis)
    catch case _: InterruptedException => Thread.currentThread().interrupt()

  private def writeStallTimeout(): TimeoutException =
    stalledInFlight = true
    val now = System.currentTimeMillis()
    lastStallAtMs.set(now)
    PortalRelayMetrics.recordWriteStall(now)
    new TimeoutException(
      s"relay frame write did not complete within ${sendTimeoutSec}s — relay write stalled (slow WAN / path stall?); " +
        "connection left intact, frame still in flight"
    )

  /**
   * 阶段 2（2026-12-05）：**可延期**的前驱占位超时——「我们这一帧一字节都还没
   * 写出去」。控制帧捕到它继续等（[[sendControlWithDeferral]]），业务帧照旧当
   * 失败处理（行为与修前的 `TimeoutException` 完全一致：子类，`catch` 面不变）。
   */
  private def previousStallTimeout(): RelayFrameSender.ControlDeferrable =
    stalledInFlight = true
    val now = System.currentTimeMillis()
    lastStallAtMs.set(now)
    PortalRelayMetrics.recordWriteStall(now)
    new RelayFrameSender.ControlDeferrable(
      s"previous relay frame still in flight after ${sendTimeoutSec}s — relay write stalled (slow WAN / path stall?); " +
        "connection left intact"
    )

  private def positionTimeout(lastRejection: Throwable): RelayFrameSender.ControlDeferrable =
    val cause =
      if lastRejection == null then ""
      else s" (last rejection: ${NeblinkRelayTunnel.describeErr(lastRejection)})"
    new RelayFrameSender.ControlDeferrable(
      s"relay send position not acquired within ${sendTimeoutSec}s$cause — connection left intact"
    )

end RelayFrameSender

object RelayFrameSender:
  /** Non-contract implementation constant (backpressure tuning belongs to T-1). */
  val SendTimeoutSec: Int = 15

  /** 隧道控制帧（pong/ping）排空前驱的短预算（ms）：避免被停摆 bulk 帧卡死 15s 锁而饿死心跳窗口。 */
  val ControlDrainTimeoutMs: Long = 1500L

  /**
   * 阶段 2（中继通路分离 C 批 2026-12-05）——控制帧「欠帧」可等预算。
   * 口径：服务端 liveness = 3s 一拍 × 3 拍无应答驱逐（`link-server/src/relay.rs`
   * `TUNNEL_PING_INTERVAL` / `TUNNEL_MAX_MISSED_PONGS`）。控制帧在前驱占位时的
   * 等待必须**跨得过一到两拍**才有意义（1.5s 的排空预算连一拍都跨不过，这就是
   * 「越忙越丢 pong」的机械因）；上界压在驱逐线内（8s < 9s），超过就老实丢帧让
   * 上层重连，而不是无限期排在一个已经死掉的 socket 上。
   */
  val ControlWaitBudgetMs: Long = 8000L

  /** 阶段 2：控制节拍窗口触发线（距上次控制帧出线 ≥1.5s 视为控制面「过旧」）。 */
  val ControlWindowAfterMs: Long = 1500L

  /** 阶段 2：控制节拍窗口让位时长（数据帧主动让出发送位；100ms ≈ 20 KiB/s 上 2 KiB）。 */
  val ControlWindowParkMs: Long = 100L

  /**
   * 「前驱帧仍占用单发位 / 发送位未取到」——我们这一帧**一字节都没写出去**，
   * 可安全重试。与 `writeStallTimeout` 的 `TimeoutException`（那帧已交给
   * `sendText`、仍在飞，重发会写出重复帧）刻意分型：控制帧只对前者重试。
   * 它是 `TimeoutException` 的子类，既有捕获面与语义零变化。
   */
  final class ControlDeferrable(msg: String) extends TimeoutException(msg)

  /** Non-contract implementation constant: park between position retries. */
  val PendingRetryMillis: Long = 25L

  /**
   * 控制车道尺寸阈值（稳定性批 2026-10-26，非契约实现常量）：≤64KiB 字符的帧
   * 走控制车道。口径两端留足余量——控制面帧（pong/ack/bind_confirm/响应头/
   * ws_open_result/小 ws_frame）最大也就几 KB；body_frame 的 256KiB chunk
   * base64 后 ≈ 349K 字符、ws 大帧上限 4MiB，都 5 倍开外进不了控制车道。
   * 语义余量：body 尾帧（<256KiB 的 more=false 终结帧）若落控制车道无害
   * （小帧插队只轻微延迟他流；同流顺序由单 fiber 逐帧等完成保证，见类注）。
   */
  val ControlLaneMaxChars: Int = 16 * 1024

  /**
   * 连续控制让位信用上限（非契约实现常量）：控制车道连续放行这么多个之后，
   * 即使仍有控制等待者，下一个 bulk 也放行——控制洪泛不饿死 bulk 的理论防线
   * （控制帧小而稀，正常流远触不到该值）。
   */
  val ControlGrantCap: Int = 16

  /**
   * 业务大帧分片阈值（假死座位批 2026-12-03 ④，非契约实现常量）：与控制车道
   * 阈值同值——超本长度的业务帧必须分片，让 pong/ping 在片界可插队。口径：
   * body_frame 256KiB→base64≈349K 字符 ⇒ ~6 片；readFile 4MiB→≈5.5M 字符 ⇒
   * ~85 片；WS 层分片对接收方透明（tokio 自动重组）。
   */
  val FragmentChars: Int = 64 * 1024

  /**
   * UTF-16 码点边界安全切分（假死座位批 2026-12-03 ④）：按 `maxChars` 切，
   * 边界落在代理对中间时回退一枚字符——JDK `sendText` 对每个分片独立做 UTF-8
   * 编码校验，劈开的代理对会让该片编码失败（IllegalArgumentException）。
   */
  private[neblink] def splitAtCodePointBoundary(text: String, maxChars: Int): Array[String] =
    val out = new scala.collection.mutable.ArrayBuffer[String]
    var start = 0
    while start < text.length do
      var end = math.min(start + maxChars, text.length)
      if end < text.length && Character.isHighSurrogate(text.charAt(end - 1)) && Character.isLowSurrogate(
          text.charAt(end)
        )
      then end -= 1
      out += text.substring(start, end)
      start = end
    out.toArray

  /** 车道判定单点（spec 钉）：小帧 = 控制面族。 */
  private[neblink] def isControlSized(text: String): Boolean =
    text.length <= ControlLaneMaxChars

end RelayFrameSender

/**
 * 隧道控制帧专用优先写出线程（假死座位批 2026-12-03 ④「pong 处理与中继写出走
 * 专用优先线程」）：pong/ping 这对**生命周期关键帧**彻底离开 CE runtime——旧路径
 * `dispatcher.unsafeRunAndForget(sendControl(...))` 的 dispatch 本身要过被长命令
 * 与子代理拖慢的 io/compute 队列（2026-12-03 07:00:41 `relay frame write stalled
 * 15s`、08:43–08:47 高负载两轮的本机侧诱因），高负载下 pong 还没起跑就已经迟到，
 * relay 侧 3s×3 无入向帧即踢（close-1001）。修后：单守护线程（MAX_PRIORITY）+
 * 有界队列（8，满则丢最旧并计数——车道堵到这个地步再排无益，下一拍 ping 会再
 * pong，而 relay 侧**任意入向帧**都重置 missed-pong 计数）；线程内直接走
 * [[RelayFrameSender.sendControlBlocking]]（同一把公平锁、同一让位纪律、同一
 * 15s 写预算），片界插队由大帧分片（[[RelayFrameSender.FragmentChars]]）保证。
 *
 * 队列语义即弃帧语义：`submit` 永不阻塞调用者（JDK listener 回调线程 / hb 节拍
 * 线程），溢出丢弃留痕。进程级单例（一条线程管全部连接时代——同一时刻至多一条
 * 在连 socket，wsRef 单槽）；重连竞态下的陈旧 job 打在已死 socket 上按 debug
 * 留痕失败，不撕新连接。
 */
private[neblink] object RelayPongWriter:

  private final case class Job(
    ws: WebSocket,
    text: String,
    sender: RelayFrameSender,
    onSent: () => Unit,
    onError: Throwable => Unit,
    label: String
  )

  private val queue = new java.util.concurrent.ArrayBlockingQueue[Job](8)
  private val dropped = new java.util.concurrent.atomic.AtomicLong(0)
  private val logger = nebflow.shared.NebflowLogger.forName("nebflow.neblink.relay")

  @volatile private var started = false
  private val startLock = new Object

  /** 非阻塞提交：满则丢最旧保新帧（新连接的 pong 比断连 socket 的旧 pong 值钱）。 */
  def submit(
    ws: WebSocket,
    text: String,
    sender: RelayFrameSender,
    label: String,
    onSent: () => Unit = () => (),
    onError: Throwable => Unit = null
  ): Unit =
    startOnce()
    val job =
      Job(
        ws,
        text,
        sender,
        onSent,
        if onError != null then onError
        else
          (e: Throwable) => logger.debugSync(s"relay control frame ($label) write failed: ${e.getClass.getSimpleName}")
        ,
        label
      )
    if !queue.offer(job) then
      queue.poll()
      val d = dropped.incrementAndGet()
      if d % 16L == 1L then
        logger.warnSync(s"relay control writer queue overflow — dropping oldest job (dropped=$d, label=$label)")
      queue.offer(job)
      ()

  private def startOnce(): Unit =
    if !started then
      startLock.synchronized {
        if !started then
          val t = new Thread(() => loop(), "relay-ctrl-writer")
          t.setDaemon(true)
          t.setPriority(Thread.MAX_PRIORITY)
          t.start()
          started = true
      }

  private def loop(): Unit =
    while true do
      val job = queue.take()
      try
        job.sender.sendControlBlocking(job.text)
        job.onSent()
      catch
        case e: Exception =>
          try job.onError(e)
          catch case _: Exception => ()
end RelayPongWriter

private[neblink] object PortalTunnelBridge:

  /** Non-contract implementation constants (contract section 4 values are placeholders pending T-1). */
  val BodyChunkBytes: Int = 44 * 1024
  val BodyQueueSlots: Int = 64
  val LocalConnectTimeoutSec: Int = 10
  val LocalSendTimeoutSec: Int = 5

  /**
   * Per-cycle WS pump inbox depth (downlink and uplink alike).
   * Ledger #949 §2 face-③ (author-approved 2026-10-26): 128 → 64 (conservative
   * end of the suggested 32–64 band) — a full 128-slot inbox only inflated the
   * queued backlog and the dead-letter volume on slow uplinks; true backpressure
   * is the request(n) flow-control delivered by the #949 batch.
   */
  val WsQueueSlots: Int = 64

  /**
   * 阶段 1（中继通路分离 C 批 2026-12-05）——per-cycle **控制件**队列深度。
   * 口径：单周期控制件只有 `ws_open_result` 与 `relay_close` 两件（onClose /
   * onError 各至多一条尾件），16 是「两件 × 若干并发入队路径」的宽裕上界；
   * 深度本身不参与背压决策（控制件永不等容量），只为异常重复入队留余量。
   */
  val UplinkControlSlots: Int = 16
  // Base64 plus envelope stays below the relay listener's 8 MiB frame cap.
  val MaxWsMessageBytes: Int = 4 * 1024 * 1024

  /** 死信重放防自激：每批最多补投条数、批间节流停顿、单连接重放条数/字节配额。 */
  val DeadLetterReplayBatchSize: Int = 5
  val DeadLetterReplayBatchPause: scala.concurrent.duration.FiniteDuration = 250.millis

  val DeadLetterReplayMaxEntriesPerConn: Int =
    val raw = sys.env.get("NEBLINK_DEADLETTER_REPLAY_MAX_ENTRIES").map(_.trim).filter(_.nonEmpty).flatMap(_.toIntOption)
    math.max(1, raw.getOrElse(20))

  val DeadLetterReplayMaxBytesPerConn: Long =
    val raw = sys.env.get("NEBLINK_DEADLETTER_REPLAY_MAX_BYTES").map(_.trim).filter(_.nonEmpty).flatMap(_.toLongOption)
    math.max(1024L, raw.getOrElse(64L * 1024L))

  /**
   * v1.3 WS 分片常量（契约 2.14）：上行单条 ws_data_frame 的 raw 载荷切片上限。
   * 默认 256 KiB，对齐 body_frame 既有口径（BodyChunkBytes / ingress
   * PORTAL_BODY_CHUNK_BYTES）；base64 后 ≈349K 字符，稳定落 bulk 车道（控制车道
   * 阈值 64KiB 字符——语义余量与 body_frame 同注）。env `NEBLINK_WS_SHARD_BYTES`
   * 可覆写，钳位 [1KiB, MaxWsMessageBytes]；契约 2.14：任意正切片尺寸均合规，
   * 该值是实现常量非契约值。
   */
  val WsShardBytes: Int =
    val raw = sys.env.get("NEBLINK_WS_SHARD_BYTES").map(_.trim).filter(_.nonEmpty).flatMap(_.toIntOption)
    val picked = raw.getOrElse(44 * 1024)
    math.max(1024, math.min(picked, MaxWsMessageBytes))

  /**
   * v1.3 WS 压缩阈值（B2 压缩批；契约 2.14：enc 选择是**发送端实现策略**非契约
   * 值）：raw 消息超过该值才尝试整消息 gzip；不超过 ⇒ enc=none 原样。
   * 默认 4 KiB：<= 4 KiB 的小帧（心跳/RPC ack/短文本流）gzip 头尾固定开销 ~18-23 B
   * 且每次触发 Deflater JNI/堆分配 CPU 成本，收益极微甚至反膨胀；>= 4 KiB 的
   * 结构化 JSON（sessionList/toolsList/configData 等）实测压缩率 70%-85%，单帧
   * 立省 >3 KiB。env `NEBLINK_WS_COMPRESS_MIN_BYTES` 可覆写，钳位 [1KiB, MaxWsMessageBytes]。
   * 附加 worth 门（[[encodeWsUplink]]）：gzip 流**严格**小于 raw 才采用——
   * 不可压载荷 wire 字节不增（「压缩不划算的不压」的字节级表述）。
   */
  val WsCompressMinBytes: Int =
    val raw = sys.env.get("NEBLINK_WS_COMPRESS_MIN_BYTES").map(_.trim).filter(_.nonEmpty).flatMap(_.toIntOption)
    val picked = raw.getOrElse(4 * 1024)
    math.max(1024, math.min(picked, MaxWsMessageBytes))

  /**
   * B2 压缩毒丸粘性回退位（压缩降流量方案 B 批 2026-12-01）。**解压失败**（坏 gzip
   * 流：非魔数/deflate 损坏/CRC 尾码错/截断——[[gunzipBytes]] 的 decode-failure
   * 面）＝对端压缩面已坏 ⇒ 进程级置位，[[portalV2OfferEnabled]] 从此恒 false：
   * 重连连接不再 offer v2 ⇒ relay 无从 echo ⇒ v1 整帧面（回退到不压缩），直到
   * 进程重启。语义对齐 LLM 请求体 gzip 的「415/400 自动**永久**回退」先例。
   *
   * 刻意**不含**：seq/kind/enc 违规与解压超 cap（压缩炸弹）——那些是单流事故/
   * 攻击面，契约 2.14 的丢环纪律（[[WsReasmBuffer]] Left ⇒ 丢整个 cycle）已足够
   * 钳制，永久回退是把单帧事故放大成全程降级，不划算。
   */
  private[neblink] val compressionPoisoned = new java.util.concurrent.atomic.AtomicBoolean(false)

  // ────────────────────────── B2：HTTP 响应体 gzip（契约 v1.4 §2.5/§2.15/§4） ──────────────────────────

  /**
   * 端消费者声明头（契约 2.15 v1.4 扩展）：http_request.headers 携带
   * `x-neblink-body-enc: gzip` ＝「响应体的最终消费者能解 body_frame gzip 循环」。
   * 桥在读帧处消费（[[bodyEncDeclared]]）并在注入本地调用前剥离
   * （DropRequestHeaderNames）。缺声明 ⇒ 该响应永不压缩。
   */
  val BodyEncDeclarationHeader: String = "x-neblink-body-enc"

  /** 声明/编码的唯一 v1.4 值（契约 2.5：zstd 为保留值，须后续 minor re-freeze）。 */
  val BodyEncGzip: String = "gzip"

  /**
   * B2 解压帽（契约 §4：4 MiB，与 §2.14 重组帽/loopback 消息帽取等）＝**发送端
   * 资格上限**（超帽不压，自动回原样流）与**接收端拒收面**两面同钳——契约 2.5
   * 「合法流永不失败合规接收端」。env `NEBLINK_BODY_GZIP_MAX_BYTES` 可覆写，
   * 钳位 [64KiB, 64MiB]。声明顺序先于 [[BodyCompressMinBytes]]（对象 val 依
   * 声明序初始化，前向引用会取到 0）。
   */
  val BodyGzipMaxBytes: Int =
    val raw = sys.env.get("NEBLINK_BODY_GZIP_MAX_BYTES").map(_.trim).filter(_.nonEmpty).flatMap(_.toIntOption)
    math.max(64 * 1024, math.min(raw.getOrElse(4 * 1024 * 1024), 64 * 1024 * 1024))

  /**
   * B2 小体不压阈值（契约 §4 参考值 512B，与 ws_data_frame 门控同理由：控制/心跳级
   * 载荷压缩反膨胀）。env `NEBLINK_BODY_COMPRESS_MIN_BYTES` 可覆写，钳位
   * [1, [[BodyGzipMaxBytes]]]。
   */
  val BodyCompressMinBytes: Int =
    val raw = sys.env.get("NEBLINK_BODY_COMPRESS_MIN_BYTES").map(_.trim).filter(_.nonEmpty).flatMap(_.toIntOption)
    math.max(1, math.min(raw.getOrElse(512), BodyGzipMaxBytes))

  /** 请求方声明判定（契约 2.15 v1.4）：headers 带 `x-neblink-body-enc: gzip`。 */
  private[neblink] def bodyEncDeclared(headers: PortalWireCodec.Headers): Boolean =
    headers.exists { (name, value) =>
      name.equalsIgnoreCase(BodyEncDeclarationHeader) && value.trim.equalsIgnoreCase(BodyEncGzip)
    }

  /**
   * 响应体可压判定（契约 §4 类型表）：缺省拒绝（default-deny）——只有可压类型表
   * 内且无已压缩标记（`content-encoding` 非 identity）的响应才可压。可压表：
   * `application/json`、`text/` 任意子类型、`application/javascript`、
   * `image/svg+xml`、`+json`/`+xml` 结构化后缀；「绝不压」族（image 非 svg、
   * video、audio、font、zip、gzip、octet-stream、pdf）由缺省拒绝自然覆盖。
   */
  private[neblink] def bodyCompressibleResponse(headers: PortalWireCodec.Headers): Boolean =
    def first(name: String): Option[String] =
      headers.find(_._1.equalsIgnoreCase(name)).map(_._2.trim).filter(_.nonEmpty)
    val alreadyEncoded = first("content-encoding").exists(!_.equalsIgnoreCase("identity"))
    if alreadyEncoded then false
    else
      first("content-type")
        .map { ct =>
          val mt = ct.takeWhile(_ != ';').trim.toLowerCase(java.util.Locale.ROOT)
          mt.startsWith("text/") || mt == "application/json" || mt == "application/javascript" ||
          mt == "image/svg+xml" || mt.endsWith("+json") || mt.endsWith("+xml")
        }
        .getOrElse(false)

  /**
   * B2 整体变换单点（契约 2.5「whole-message transform first, byte-slicing
   * second」；与 [[encodeWsUplink]] 同构）：eligible=false／小体（< 阈值）／超帽
   * ＝ enc 缺省原字节（缺省省略 ⇒ 逐字 v1.3 帧）；命中 ⇒ gzip 一次、worth 门
   * （gzip **严格**更小才采用——不可压载荷 wire 字节不增）。纯函数、spec 直测。
   */
  private[neblink] def encodeBodyUplink(eligible: Boolean, bytes: Array[Byte]): (Option[String], Array[Byte]) =
    if !eligible || bytes.length < BodyCompressMinBytes || bytes.length > BodyGzipMaxBytes then (None, bytes)
    else
      val gz = gzipBytes(bytes)
      if gz.length < bytes.length then (Some(BodyEncGzip), gz) else (None, bytes) // worth 门：不划算不压

  /** 测试复位缝：毒丸粘性位跨用例污染的复位点（仅测试面）。 */
  private[neblink] def resetCompressionPoison(): Unit = compressionPoisoned.set(false)

  /**
   * v1.3 能力协商 offer 总闸（契约 2.15；灰度回退面 = 「关 ⇒ 回整帧」）。三层门
   * 按序：
   *   1. 毒丸粘性位（[[compressionPoisoned]]，最高优先——回退不许被配置翻回来）；
   *   2. env `NEBLINK_PORTAL_V2` 置 0/false/off（大小写不敏感）⇒ 不 offer（既有
   *      运维回退面，逐字保留）；
   *   3. 原生配置 `nebflow.neblink.relay.frameGzip`（[[nebflow.shared.Defaults.RelayFrameGzipEnabled]]，
   *      缺省开）。
   * 全通过 ⇒ 隧道升级 offer subprotocol；任一关 ⇒ 不 offer ⇒ 对端无从 select ⇒
   * 全链 v1 整帧（逐字原路）。缺省开（契约 2.15 / 设计 §4.3 兼容矩阵：新引擎
   * offer，未 echo 即回落，协商失败不破链）。def 而非 val：每次连接现读，测试与
   * 运维在同一进程内可翻面。
   */
  private[neblink] def portalV2OfferEnabled: Boolean =
    !compressionPoisoned.get() && {
      sys.env.get("NEBLINK_PORTAL_V2").map(_.trim).filter(_.nonEmpty) match
        case Some(v) => !(v.equalsIgnoreCase("0") || v.equalsIgnoreCase("false") || v.equalsIgnoreCase("off"))
        case None => nebflow.shared.Defaults.RelayFrameGzipEnabled
    }

  /**
   * Backstop for a bodyful request that receives ZERO body_frames (contract
   * 2.3 allows "0..n"; an empty body with no terminal frame from the ingress
   * would otherwise park the handler on the channel forever). Generous vs
   * any legitimate first chunk (one ingress slice + one RTT). Non-contract
   * implementation constant; the ingress-side obligation (send a terminal
   * frame for an empty body) is registered with its batch.
   */
  val FirstBodyFrameTimeout: scala.concurrent.duration.FiniteDuration =
    scala.concurrent.duration.DurationInt(30).seconds

  private val DropRequestHeaderNames: Set[String] =
    // x-neblink-body-enc（契约 2.15 v1.4 扩展）：声明头在桥面消费，绝不进本地调用。
    Set("transfer-encoding", "connection", "keep-alive", "upgrade", BodyEncDeclarationHeader)

  private val DropResponseHeaderNames: Set[String] =
    Set("transfer-encoding", "connection", "keep-alive")

  /**
   * WS handshake injection discipline (contract 2.6 D9, same delivery face as
   * the HTTP bridge headers): hop-by-hop and upgrade-owned headers are never
   * injected — the JDK client owns the upgrade face (`upgrade` / `connection`
   * / the `sec-websocket-*` family; the subprotocol carrier is the ws_open
   * `subprotocol` field), and `host` / `content-length` / `origin` describe
   * the local loopback call, not the browser call being bridged. Everything
   * else — the `cookie` bridge head in particular — is forwarded verbatim.
   *
   * Stage C: the tunnel-mark header name is on the drop list too — a browser
   * supplied same-named header is discarded here, then the bridge injects the
   * genuine armed value after filtering (drop-then-inject keeps the mark
   * unforgeable and duplicate-free).
   */
  private val DropWsHandshakeHeaderNames: Set[String] =
    (DropRequestHeaderNames ++ Set(
      "host",
      "content-length",
      "origin",
      "sec-websocket-accept",
      "sec-websocket-extensions",
      "sec-websocket-key",
      "sec-websocket-permessage-deflate",
      "sec-websocket-protocol",
      "sec-websocket-version"
    )) + TunnelOriginMark.headerName

  /** Filter a ws_open frame's headers down to the injectable handshake face. */
  private[neblink] def wsHandshakeHeaders(headers: PortalWireCodec.Headers): Vector[(String, String)] =
    headers.filterNot(h => DropWsHandshakeHeaderNames.contains(h._1.toLowerCase(java.util.Locale.ROOT)))

  /**
   * Verbs that never carry a request body in the portal shape (the ingress
   * sends zero body_frames for them, so the host must not wait for any):
   * http4s 0.23 `Method` has no `hasBody` member — this is the local
   * equivalent, name-based and exhaustive over the bodyless RFC verbs.
   */
  private val BodylessMethodNames: Set[String] = Set("GET", "HEAD", "DELETE", "OPTIONS", "TRACE")

  private[neblink] def mayCarryBody(method: Method): Boolean =
    !BodylessMethodNames.contains(method.name)

  sealed trait BodySignal

  object BodySignal:
    final case class Data(bytes: Array[Byte]) extends BodySignal
    case object End extends BodySignal

  /**
   * Per-requestId request-body channel: a bounded queue plus the strictly
   * increasing seq tracker (contract 2.5: 0-based, +1 per direction per
   * requestId; the downlink direction is checked here, the uplink encoder
   * produces it).
   */
  private[neblink] final class BodyChannel:
    val queue: Queue[IO, BodySignal] = Queue.bounded[IO, BodySignal](BodyQueueSlots).unsafeRunSync()
    val nextSeq: cats.effect.Ref[IO, Int] = cats.effect.Ref.unsafe[IO, Int](0)

    /** The app-run fiber of this cycle (registered after spawn; cancel = drop the cycle). */
    val cycle = new java.util.concurrent.atomic.AtomicReference[Option[cats.effect.Fiber[IO, Throwable, Unit]]](None)

    /** Whether any body_frame arrived — gates the first-frame deadline backstop. */
    val receivedAny = new java.util.concurrent.atomic.AtomicBoolean(false)

  /**
   * One ws_open cycle (design 3.3 "每周期 fiber 对"): the loopback WebSocket
   * plus TWO bounded inboxes, each drained by its own pump fiber —
   * downlink (relay → local) and uplink (local → relay, also carrying the
   * ws_open_result head and the ws_close tail). A stalled endpoint on either
   * side stalls only this cycle's pump; the shared mailbox consumer never
   * waits on a socket.
   */
  private[neblink] final class WsCycle(val requestId: String):
    /**
     * 周期**实例**标识（2026-12-05 死信去重键裁定）：`requestId` 是线面 requestId，重连
     * 复用同一 requestId 时两个周期会产出逐字节相同的上行帧；死信区因此必须按实例区分
     * 「跨周期的同帧」（各留一件）与「同周期重投」（去重）。
     */
    val uid: String = java.util.UUID.randomUUID().toString
    val toLocal = new java.util.concurrent.LinkedBlockingQueue[WsCycle.DownlinkItem](WsQueueSlots)
    val uplink = new java.util.concurrent.LinkedBlockingQueue[WsCycle.UplinkItem](WsQueueSlots)

    /**
     * 阶段 1（中继通路分离 C 批 2026-12-05）——**控制件独立队列**。`ws_open_result`
     * 与 `relay_close` 从这里走，与数据件**不共用**任何容量：数据积压不会让控制件
     * 进 capacity-wait，周期中途死亡也不会把它挤进死信（修前两者共用一条 64 槽
     * FIFO，实测产出 `kind=relay_close bytes=0 source=uplink-wait-cycle-death`，
     * 紧接着浏览器侧 WS 周期失去关闭应答）。
     *
     * 容量 [[PortalTunnelBridge.UplinkControlSlots]] 远大于单周期控制件数（≤2）；
     * 满则丢最旧保新——控制件语义上「最新状态有效」。
     */
    val uplinkControl =
      new java.util.concurrent.LinkedBlockingQueue[WsCycle.UplinkItem](PortalTunnelBridge.UplinkControlSlots)

    /**
     * 上行取件唤醒信号：每成功入队一件（数据或控制）release 一次；pump 是唯一
     * 消费者。用它替代两条队列上的阻塞 take —— 在两条队列上各阻塞一次必然要么
     * 饿死控制要么饿死数据，而轮询会引入无谓节拍。
     */
    val uplinkSignal = new java.util.concurrent.Semaphore(0)

    /** 控制件入队（免容量等待；满则丢最旧保新）。 */
    def offerControl(item: WsCycle.UplinkItem): Unit =
      if !uplinkControl.offer(item) then
        uplinkControl.poll()
        uplinkControl.offer(item)
      ()

    /**
     * pump 取件选择（保序纪律，单点）：控制件优先；唯一例外是 `relay_close` ——
     * 本周期数据队列非空时必须先走数据。理由：关闭帧越过未发数据帧，远端会先关后
     * 收，尾部整段丢帧；而本地 peer 一旦 onClose/onError，listener 即置 failed 并
     * 停止入队，所以「数据排空 → close」是有限步、且不引入任何计时器。
     */
    private[neblink] def nextUplinkForPump(): WsCycle.UplinkItem =
      val head = uplinkControl.peek()
      val dataPending = !uplink.isEmpty
      if head != null && (!dataPending || !head.isInstanceOf[WsCycle.UplinkItem.RelayClose]) then uplinkControl.poll()
      else
        val data = uplink.poll()
        if data != null then data
        else if head != null then uplinkControl.poll() // 判定与取件之间数据被排空
        else null

    /**
     * v1.3（契约 2.14）下行重组槽：cap 与 loopback 消息 cap 取等（MaxWsMessageBytes）。
     * 只被 mailbox 单消费纤维喂入；随本 cycle 摘除整体回收（无独立计时器）。
     */
    val reasm = new PortalTunnelBridge.WsReasmBuffer(PortalTunnelBridge.MaxWsMessageBytes)

    val downPump =
      new java.util.concurrent.atomic.AtomicReference[Option[cats.effect.Fiber[IO, Throwable, Unit]]](None)

    val upPump =
      new java.util.concurrent.atomic.AtomicReference[Option[cats.effect.Fiber[IO, Throwable, Unit]]](None)
    private val activated = new java.util.concurrent.atomic.AtomicBoolean(false)
    val relayClosed = new java.util.concurrent.atomic.AtomicBoolean(false)

    /** #949 面一：同因「inbox full」限频报警器（每周期一个；本地 listener 单生产者）。 */
    val alarm = new UplinkFullAlarm(requestId)

    /** Filled once the loopback connect completes (before pumps start). */
    @volatile var local: WebSocket = null

    /**
     * Queue the open result at the head of the uplink **control** lane (before
     * activation). 阶段 1 起控制件走独立队列：`ws_open_result` 与数据件不再共用
     * 一条 FIFO，数据积压不再推迟 open 应答（修前它排在数据之后只是因为同在
     * 一条队列）。控制队列此刻为空 ⇒ 入队即队头，顺序语义与修前一致。
     */
    def queueOpenResult(accepted: Boolean, status: Int): Unit =
      offerControl(WsCycle.UplinkItem.OpenResult(accepted, status))
      uplinkSignal.release()

    /** Start delivering local frames (after the open result is queued). */
    def activate(): Unit =
      if activated.compareAndSet(false, true) then
        val w = local
        if w != null then w.request(1)

    // ── #949：uplink 件的死信投影（帧原文 / 族名 / 字节读数） ──

    def itemFrame(item: WsCycle.UplinkItem): PortalWireCodec.PortalFrame = item match
      case WsCycle.UplinkItem.OpenResult(accepted, status) =>
        PortalWireCodec.WsOpenResult(requestId, accepted, status)
      case WsCycle.UplinkItem.Frame(f) => f
      case WsCycle.UplinkItem.Sharded(kind, data) =>
        // v1.3 死信投影 = v1 整帧形：死信补投是「周期已死后的一次性尽力而为」
        // （周期已不在注册表 ⇒ 收端不可能有同周期 v2 分片流在飞 ⇒ 无两族混流
        // 风险）；投影到 v1 面让死信件与既有格式同形（replay 只认 frameText）。
        PortalWireCodec.WsFrame(requestId, kind, data, fin = true)
      case WsCycle.UplinkItem.RelayClose(code, reason) => PortalWireCodec.WsClose(requestId, code, reason)
      case WsCycle.UplinkItem.Stop => PortalWireCodec.WsClose(requestId, 1000, "")

    def itemKind(item: WsCycle.UplinkItem): String = item match
      case _: WsCycle.UplinkItem.OpenResult => "open_result"
      case _: WsCycle.UplinkItem.Frame => "ws_frame"
      case _: WsCycle.UplinkItem.Sharded => "ws_data_frame"
      case _: WsCycle.UplinkItem.RelayClose => "relay_close"
      case WsCycle.UplinkItem.Stop => "stop"

    def itemBytes(item: WsCycle.UplinkItem): Long = item match
      case WsCycle.UplinkItem.Frame(f) => f.data.length.toLong
      case WsCycle.UplinkItem.Sharded(_, data) => data.length.toLong
      case _ => 0L
  end WsCycle

  object WsCycle:
    sealed trait DownlinkItem

    object DownlinkItem:
      final case class Frame(frame: PortalWireCodec.WsFrame) extends DownlinkItem

      /** Server-initiated ws_close: drain pending frames, then close the local WS. */
      final case class LocalClose(code: Int, reason: String) extends DownlinkItem

      /** The local endpoint is gone; the downlink pump exits. */
      case object LocalGone extends DownlinkItem

    sealed trait UplinkItem

    object UplinkItem:
      /** Head item: the ws_open_result precedes any local frame by construction. */
      final case class OpenResult(accepted: Boolean, status: Int) extends UplinkItem
      final case class Frame(frame: PortalWireCodec.WsFrame) extends UplinkItem

      /**
       * v1.3（契约 2.14/2.15）：一条**完整**本地消息，portal-v2 周期专用。
       * inbox 记账保持**消息**粒度（设计 §7：分片使每消息帧数 ×N，但 cycle
       * inbox 与重组槽按消息数记账）；切片在 uplink pump 的发送位上逐片进行。
       */
      final case class Sharded(kind: String, data: Array[Byte]) extends UplinkItem

      /** Tail item: propagate the close up to the relay, then the pump exits. */
      final case class RelayClose(code: Int, reason: String) extends UplinkItem

      /** Silent stop: relay already closed the cycle, so exit upPump without echoing ws_close. */
      case object Stop extends UplinkItem

    /**
     * 阶段 1 分类单点（2026-12-05）：控制件 = 周期控制面（`ws_open_result` /
     * `relay_close`）。分类只影响**本机排队**（走哪条队列、是否参与数据容量
     * 等待），线面零变化。隧道级控制帧（ping/pong/ack/bind_confirm）不走这两条
     * 队列——它们由 `RelayPongWriter` + `RelayFrameSender.sendControl` 直接占发送
     * 位（2026-10/12 两批既有能力）。
     */
    def isControlItem(item: WsCycle.UplinkItem): Boolean = item match
      case _: WsCycle.UplinkItem.OpenResult => true
      case _: WsCycle.UplinkItem.RelayClose => true
      case WsCycle.UplinkItem.Stop => true
      case _ => false
  end WsCycle

  private[neblink] def truncateUtf8(s: String, maxBytes: Int): String =
    if s.isEmpty || maxBytes <= 0 then ""
    else if s.getBytes(UTF_8).length <= maxBytes then s
    else
      val encoder = UTF_8.newEncoder()
      val buf = java.nio.ByteBuffer.allocate(maxBytes)
      val cb = java.nio.CharBuffer.wrap(s)
      encoder.encode(cb, buf, true)
      encoder.flush(buf)
      new String(buf.array(), 0, buf.position(), UTF_8)

  /**
   * v1.3 上行改道单点（设计 §5.1）：portal-v2 ⇒ **先整消息压缩判定、后按 raw
   * 字节切片**（契约 2.14「whole-message transform first, byte-slicing
   * second」）：raw 超过 [[WsCompressMinBytes]] 且 gzip 流**严格更小** ⇒
   * enc=gzip（切片作用于 gzip 流，分片边界与编码边界无关）；小帧 / 不可压
   * （gzip ≥ raw）⇒ enc=none 原字节。帧文本序 seq 0..n-1、末片 more=false；
   * 空消息 = 单条空终结帧。非 v2 ⇒ 单条 v1 `ws_frame`（fin=true），字节级原路
   * （回落面 golden；ws_frame 族零压缩——契约 2.14「enc transform exists ONLY
   * inside this frame family」）。纯函数、spec 直测。
   */
  private[neblink] def encodeWsUplink(
    portalV2: Boolean,
    requestId: String,
    kind: String,
    bytes: Array[Byte],
    /**
     * 切片尺寸（阶段 3，2026-12-05）：缺省 = 既有 44 KiB 常量 ⇒ 现有调用点与
     * spec 逐字不变。灰度打开时由 [[observeShardSize]] 给出自适应值
     * （[8 KiB, 60 KiB]，见 [[WsShardAdaptive]]）；契约 2.14：任意正切片尺寸均合规，
     * 尺寸是实现常量非契约值。
     */
    shardBytes: Int = WsShardBytes
  ): Vector[String] =
    val shardCap = math.max(1, shardBytes)
    if !portalV2 then Vector(PortalWireCodec.encode(PortalWireCodec.WsFrame(requestId, kind, bytes, fin = true)))
    else
      val (enc, payload) =
        if bytes.length > WsCompressMinBytes then
          val gz = gzipBytes(bytes)
          if gz.length < bytes.length then ("gzip", gz) else ("none", bytes) // worth 门：不划算不压
        else ("none", bytes) // 小帧不压（阈值 = 设计稿 §2/§3.2 收益量级口径）
      val n = math.max(1, (payload.length + shardCap - 1) / shardCap)
      Vector.tabulate(n) { i =>
        val from = i * shardCap
        val to = math.min(from + shardCap, payload.length)
        PortalWireCodec.encode(
          PortalWireCodec.WsDataFrame(
            requestId,
            i,
            more = i < n - 1,
            kind,
            enc,
            java.util.Arrays.copyOfRange(payload, from, to)
          )
        )
      }

  /**
   * v1.3（契约 2.14）整消息 gzip（RFC 1952）：JDK GZIPOutputStream，零新依赖；
   * JDK 默认压缩级别（级别为实现常量非契约值）。仅在 [[encodeWsUplink]] 的
   * worth 判定处、单 pump fiber 内每消息调用一次（无共享可变状态）。
   */
  private[neblink] def gzipBytes(bytes: Array[Byte]): Array[Byte] =
    val out = new java.io.ByteArrayOutputStream(math.max(64, bytes.length / 4))
    val gz = new java.util.zip.GZIPOutputStream(out)
    gz.write(bytes)
    gz.close()
    out.toByteArray

  /**
   * v1.3（契约 2.14）gzip 解码：**只在重组完成处一次**（绝不逐帧解压）。任何
   * IOException（非 gzip 魔数 / deflate 损坏 / CRC 尾码错 / 流截断）⇒ Left =
   * 契约违规（调用方丢整个 cycle——fail-closed，绝不半投递）；解压输出超
   * maxBytes ⇒ Left（gzip 炸弹防线：wire 字节受重组 cap 钳制而解压字节不受，
   * 两面必须同钳——cap 与 loopback 消息 cap 取等，#955 配对）。
   */
  private[neblink] def gunzipBytes(bytes: Array[Byte], maxBytes: Int): Either[String, Array[Byte]] =
    try
      val in = new java.util.zip.GZIPInputStream(new java.io.ByteArrayInputStream(bytes))
      val out = new java.io.ByteArrayOutputStream(math.max(64, bytes.length * 2))
      val buf = new Array[Byte](16 * 1024)
      var total = 0L
      var over = false
      var eof = false
      while !eof && !over do
        val n = in.read(buf)
        if n < 0 then eof = true
        else
          total += n
          if total > maxBytes.toLong then over = true else out.write(buf, 0, n)
      in.close()
      if over then Left(s"gzip decompressed over cap (max=$maxBytes, wire=${bytes.length})")
      else Right(out.toByteArray)
    catch case e: java.io.IOException => Left(s"$GzipDecodeFailureMark (${e.getClass.getSimpleName})")

  /**
   * 解压失败的原因字面锚（压缩降流量方案 B 批）：[[gunzipBytes]] 的 decode-failure
   * 面唯一前缀，类内毒丸判定按它分判「毒丸 vs 普通丢环」——同文件单点常量，改字
   * 面必同步两处。
   */
  private[neblink] val GzipDecodeFailureMark = "gzip decode failed"

  /**
   * v1.3（契约 2.14）下行重组槽：一 cycle 一个（`WsCycle.reasm`），mailbox 单
   * 消费纤维喂入（零锁）。纪律：
   *   - seq 期望值**全周期单调**（契约 2.14：每方向每 requestId 严格 +1，
   *     more=false 是消息边界而非 seq 重置点——body_frame 2.5 同口径读到整周期）；
   *   - enc/kind 首片钉定，同消息后续帧不一致 = violation（契约 2.14 流级纪律）；
   *   - 累计字节 cap = [[MaxWsMessageBytes]]（与 loopback 消息 cap **取等**——
   *     #955 配对关系：一消息两 cap 夹逼会造成「relay 收齐了、引擎组装不下」的
   *     不对称丢环）；
   *   - 完成时交出 (kind, bytes) 并只重置字节/钉定面（seq 面保持到周期终）；
   *     enc=gzip 消息在该处**一次**解压（[[gunzipBytes]]，B2 起替换 B0 的
   *     fail-closed 占位）；坏流 / 解压超 cap ⇒ Left = violation 丢环。
   * 生命周期：随 WsCycle 消亡（teardown / dropWsCycle 摘除即整体回收）——
   * 设计 §4.4「无新增计时器」：终结帧缺席归 cycle 撕除面，不设半消息超时回收。
   */
  private[neblink] final class WsReasmBuffer(val maxBytes: Int):
    private var expectedSeq: Int = 0
    private var pinnedEnc: String = null
    private var pinnedKind: String = null
    private val out: java.io.ByteArrayOutputStream = new java.io.ByteArrayOutputStream()

    /**
     * 喂入一片：None = 已缓冲；Some((kind, bytes)) = 消息完成；Left = violation
     * （调用方丢整个 cycle）。
     */
    def feed(frame: PortalWireCodec.WsDataFrame): Either[String, Option[(String, Array[Byte])]] =
      if frame.seq != expectedSeq then Left(s"seq out of order (expected=$expectedSeq got=${frame.seq})")
      else if pinnedEnc != null && frame.enc != pinnedEnc then
        Left(s"enc mismatch within one message (pinned=$pinnedEnc got=${frame.enc})")
      else if pinnedKind != null && frame.kind != pinnedKind then
        Left(s"kind mismatch within one message (pinned=$pinnedKind got=${frame.kind})")
      else if out.size().toLong + frame.data.length.toLong > maxBytes.toLong then
        Left(s"reassembly over cap (max=$maxBytes, accumulated=${out.size()} at seq=${frame.seq})")
      else
        if pinnedEnc == null then
          pinnedEnc = frame.enc
          pinnedKind = frame.kind
        out.write(frame.data)
        expectedSeq += 1
        if frame.more then Right(None)
        else
          val enc = pinnedEnc
          val kind = pinnedKind
          val bytes = out.toByteArray
          out.reset()
          pinnedEnc = null
          pinnedKind = null
          if enc != "gzip" then Right(Some((kind, bytes)))
          else
            // v1.3 压缩批（B2）：只在重组完成处一次解压（契约 2.14），替换 B0
            // 的 fail-closed 占位。坏流 / 解压超 cap ⇒ Left（violation，调用方
            // 丢整个 cycle）——沿袭 fail-closed 纪律：损坏字节绝不投本地 face，
            // 不静默吞、不挖洞续流。
            gunzipBytes(bytes, maxBytes) match
              case Right(uncompressed) => Right(Some((kind, uncompressed)))
              case Left(reason) => Left(reason)
        end if
  end WsReasmBuffer

end PortalTunnelBridge

/**
 * ONE connection's portal face (staging fix, deterministic repro: after a
 * relay reconnect the tunnel-level mutable bridge field could hold a bridge
 * whose mailbox consumer was dead or not yet started — frames were offered
 * into it and vanished silently, and every answer went out through a stale
 * sender holding the closed socket: `java.io.IOException: Output closed`).
 *
 * This holder replaces the shared tunnel field:
 *  - the LISTENER carries its own connection's holder, so dispatch can never
 *    cross connections (a new session's frames reach the new bridge/sender
 *    by construction; the old connection's frames die with the old bridge);
 *  - the mailbox consumer's lifecycle does NOT hang off the connectOnce
 *    chain tail (which stalls across reconnect rounds when the chain runs as
 *    a dispatcher task — the repro showed the consumer starting seconds late
 *    on the first connection and never on the second). [[armLifecycle]]
 *    drives start + teardown through the dispatcher instead, the same
 *    mechanism every other listener-spawned effect already uses.
 */
private[neblink] final class PortalConnection(dispatcher: Dispatcher[IO]):

  private val logger = NebflowLogger.forName("nebflow.neblink.relay")

  private val bridgeRef = new java.util.concurrent.atomic.AtomicReference[Option[PortalTunnelBridge]](None)

  private val consumer =
    new java.util.concurrent.atomic.AtomicReference[Option[cats.effect.Fiber[IO, Throwable, Unit]]](None)

  /** Bind this connection's bridge (connectOnce setup, right after the upgrade). */
  def bind(bridge: PortalTunnelBridge): Unit = bridgeRef.set(Some(bridge))

  def hasBridge: Boolean = bridgeRef.get.isDefined

  /** Route one decoded frame into THIS connection's bridge (buffered until the consumer starts). */
  def dispatch(frame: PortalWireCodec.PortalFrame): Unit =
    bridgeRef.get.foreach(_.enqueueFrame(frame))

  /**
   * Self-driven lifecycle (called once from the connectOnce setup, on the
   * socket thread): start the mailbox consumer, then — when the connection's
   * `closed` latch completes — tear the bridge down and cancel the consumer.
   * Frames offered before the consumer starts are buffered by the unbounded
   * mailbox and processed as soon as it runs.
   */
  def armLifecycle(closed: cats.effect.Deferred[IO, Unit], readyToReplay: IO[Unit] = IO.unit): Unit =
    bridgeRef.get.foreach { bridge =>
      dispatcher.unsafeRunAndForget(
        for
          f <- bridge.run.start
          _ <- IO(consumer.set(Some(f)))
          // 台账 #949 + 2026-12-02 防自激：重连后先等首个 ping/pong 往返成功（readyToReplay），
          // 再按配额分批节流重放；断连时立即取消重放纤维并执行 teardown。
          replayFib <- (readyToReplay *> bridge.replayDeadLetters).start
          _ <- closed.get
          _ <- replayFib.cancel
          _ <- bridge.teardown()
          _ <- IO(consumer.getAndSet(None)).flatMap(_.fold(IO.unit)(_.cancel).void)
        yield ()
      )
    }

  /**
   * pong-reliability 批（2026-10-22「大传输触发重连」诊断修复批）：**隧道活性
   * pong 的可靠上行口**。
   * 2026-12-02：改走 [[RelayFrameSender.sendControl]] 独占最高优先级车道，
   * 任何业务帧（含 ≤64 KiB 的 ws_frame 与死信重放）都不得排在它前面。
   * 假死座位批 2026-12-03 ④：再改走 [[RelayPongWriter]] 专用优先线程——旧路径
   * 的 dispatch 要过被高负载拖慢的 io/compute 队列，pong 在起跑前就已迟到；
   * 现由调用者（JDK listener 线程，本就在 CE 之外）直接提交给专用守护线程，
   * 线程内走 [[RelayFrameSender.sendControlBlocking]]（同一锁、同一让位纪律）。
   */
  def sendControlText(text: String, ws: java.net.http.WebSocket): Unit =
    bridgeRef.get match
      case Some(bridge) =>
        RelayPongWriter.submit(ws, text, bridge.controlSender, label = "pong")
      case None =>
        // 桥未绑（upgrade 与首帧的竞态窗，此窗内不可能有 bulk 在飞）：修前裸发
        // 语义兜底——同步异常吞掉，与既有 case "ping" 面逐字同形。
        try
          ws.sendText(text, true); ()
        catch case _: Exception => ()

end PortalConnection
