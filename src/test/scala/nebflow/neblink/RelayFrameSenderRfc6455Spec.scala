package nebflow.neblink

import cats.effect.{IO, Resource}
import cats.syntax.all.*
import io.circe.parser.parse
import munit.CatsEffectSuite
import nebflow.neblink.portal.{PortalTunnelBridge, PortalWireCodec, RelayFrameSender}

import java.io.{BufferedInputStream, EOFException, InputStream, OutputStream}
import java.net.{InetAddress, ServerSocket, Socket}
import java.net.http.{HttpClient, WebSocket}
import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CompletionStage
import java.util.concurrent.atomic.AtomicBoolean
import scala.collection.mutable.ListBuffer
import scala.concurrent.duration.*

/**
 * 2026-12-04 P0 手机控制台回归钉（真实 JDK WebSocket + 严格 RFC 6455 帧序列解析器）：
 *
 * 线上根因（2026-12-04 18:06:53）：`RelayFrameSender` 旧实现在 `sendText(part, false)`
 * 与 `sendText(part, true)` 之间释放公平锁，允许 `pong`/`ping`/小帧在未闭合的
 * `TEXT(FIN=0)` 分片中间通过 `sendText(..., true)` 插队；JDK `WebSocket` 将插队帧作为
 * `CONTINUATION(FIN=1)` 拼进前一片尾部，导致中转侧收到半截 JSON（`unknown variant
 * body_frame` / `invalid type: integer 6` / `seq violation`）并丢弃整条响应周期。
 *
 * 本用例使用真实 `java.net.http.WebSocket` 与原生 `ServerSocket` 按 RFC 6455 §5.4
 * 逐帧解析 opcode/FIN/CONTINUATION 状态机，验证并发发送大帧、`pong` 与小帧时：
 *   1. 线上帧序列严格符合 RFC 6455（无未闭合分片插入、无孤立 CONTINUATION）；
 *   2. 收到的每条 TEXT 消息都是合法完整 JSON，零损坏、零丢帧。
 */
class RelayFrameSenderRfc6455Spec extends CatsEffectSuite:

  private val WsGuid = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

  private final case class WireResult(
    messages: List[String],
    violations: List[String]
  )

  private def readExactly(in: InputStream, n: Int): Array[Byte] =
    val buf = new Array[Byte](n)
    var off = 0
    while off < n do
      val r = in.read(buf, off, n - off)
      if r < 0 then throw new EOFException("unexpected EOF in WS frame")
      off += r
    buf

  private def startStrictRfc6455Server(expectedMessages: Int): Resource[IO, (Int, IO[WireResult])] =
    Resource
      .make(IO.blocking(new ServerSocket(0, 1, InetAddress.getLoopbackAddress)))(ss =>
        IO.blocking(ss.close()).attempt.void
      )
      .flatMap { ss =>
        val port = ss.getLocalPort
        val closed = new AtomicBoolean(false)
        val acceptAndParse: IO[WireResult] = IO.blocking {
          val sock: Socket = ss.accept()
          try
            sock.setSoTimeout(10_000)
            val in = new BufferedInputStream(sock.getInputStream)
            val out: OutputStream = sock.getOutputStream
            // Read HTTP Upgrade request headers
            val headerBuf = new StringBuilder
            var prev = 0
            var doneHdr = false
            while !doneHdr do
              val b = in.read()
              if b < 0 then throw new EOFException("EOF during WS handshake")
              headerBuf.append(b.toChar)
              val len = headerBuf.length
              if len >= 4 && headerBuf.substring(len - 4) == "\r\n\r\n" then doneHdr = true
              prev = b
            val keyLine = headerBuf.toString
              .split("\r\n")
              .find(_.toLowerCase.startsWith("sec-websocket-key:"))
              .getOrElse(throw new IllegalStateException("missing Sec-WebSocket-Key"))
            val key = keyLine.split(":", 2)(1).trim
            val acceptBytes = MessageDigest.getInstance("SHA-1").digest((key + WsGuid).getBytes(UTF_8))
            val accept = Base64.getEncoder.encodeToString(acceptBytes)
            val resp =
              s"HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: $accept\r\n\r\n"
            out.write(resp.getBytes(UTF_8))
            out.flush()

            val messages = ListBuffer.empty[String]
            val violations = ListBuffer.empty[String]
            val fragBuf = new java.io.ByteArrayOutputStream()
            var inFragmentedText = false

            while !closed.get() && messages.size < expectedMessages do
              val b0 = in.read()
              if b0 < 0 then throw new EOFException("EOF waiting for frame")
              val b1 = in.read()
              if b1 < 0 then throw new EOFException("EOF reading frame len")
              val fin = (b0 & 0x80) != 0
              val opcode = b0 & 0x0f
              val masked = (b1 & 0x80) != 0
              val len7 = b1 & 0x7f
              val payloadLen: Long =
                if len7 < 126 then len7.toLong
                else if len7 == 126 then
                  val ext = readExactly(in, 2)
                  ((ext(0) & 0xff) << 8) | (ext(1) & 0xff)
                else
                  val ext = readExactly(in, 8)
                  var v = 0L
                  var i = 0
                  while i < 8 do
                    v = (v << 8) | (ext(i) & 0xff).toLong
                    i += 1
                  v
              val mask = if masked then readExactly(in, 4) else Array.emptyByteArray
              val payload = readExactly(in, payloadLen.toInt)
              if masked then
                var i = 0
                while i < payload.length do
                  payload(i) = (payload(i) ^ mask(i & 3)).toByte
                  i += 1

              opcode match
                case 0x8 => // Close
                  closed.set(true)
                case 0x9 | 0xa => // Ping / Pong control frames (valid anywhere)
                  ()
                case 0x1 => // TEXT
                  if inFragmentedText then
                    violations += s"RFC6455 violation: TEXT frame (fin=$fin, len=${payload.length}) arrived while fragmented TEXT message was open"
                    fragBuf.reset()
                  if fin then
                    messages += new String(payload, UTF_8)
                    inFragmentedText = false
                  else
                    fragBuf.reset()
                    fragBuf.write(payload)
                    inFragmentedText = true
                case 0x0 => // CONTINUATION
                  if !inFragmentedText then
                    violations += s"RFC6455 violation: unexpected CONTINUATION frame (fin=$fin, len=${payload.length})"
                  else
                    fragBuf.write(payload)
                    if fin then
                      messages += new String(fragBuf.toByteArray, UTF_8)
                      fragBuf.reset()
                      inFragmentedText = false
                case other =>
                  violations += s"unexpected opcode=$other fin=$fin"
            end while
            WireResult(messages.toList, violations.toList)
          finally sock.close()
        }
        Resource.eval(acceptAndParse.start).map(fib => (port, fib.joinWithNever))
      }

  test("真实 JDK WebSocket 并发发送大帧 + pong + 小帧：严格 RFC 6455 零违规、JSON 零损坏"):
    // 8 轮并发：每轮 1 条 >64KiB JSON 大帧 + 1 条 pong + 1 条 http_response 小帧 = 24 条消息
    val rounds = 8
    val expectedTotal = rounds * 3
    val bigPayload = "A" * (120 * 1024)
    startStrictRfc6455Server(expectedTotal).use { case (port, serverResultIO) =>
      val client = HttpClient.newHttpClient()
      val wsIO = IO.fromCompletableFuture(
        IO(
          client
            .newWebSocketBuilder()
            .buildAsync(
              java.net.URI.create(s"ws://127.0.0.1:$port/ws"),
              new WebSocket.Listener:
                override def onText(webSocket: WebSocket, data: CharSequence, last: Boolean): CompletionStage[?] =
                  webSocket.request(1)
                  null
            )
        )
      )
      for
        ws <- wsIO
        sender = new RelayFrameSender(ws, sendTimeoutSec = 10, pendingRetryMillis = 5)
        _ <- (0 until rounds).toList.traverse_ { r =>
          val bigJson = s"""{"type":"body_frame","requestId":"req-$r","seq":$r,"more":true,"data":"$bigPayload"}"""
          val smallJson = s"""{"type":"http_response","requestId":"req-$r","status":200,"headers":{}}"""
          (
            sender.send(bigJson),
            IO.blocking(sender.sendControlBlocking("""{"type":"pong"}""")),
            sender.send(smallJson)
          ).parTupled.void
        }
        result <- serverResultIO.timeout(15.seconds)
        _ <- IO.blocking(ws.abort()).attempt
      yield
        assertEquals(result.violations, Nil, s"发现 RFC 6455 违规: ${result.violations}")
        assertEquals(result.messages.size, expectedTotal, "所有并发帧必须完整到达")
        val badJson = result.messages.filter(m => parse(m).isLeft)
        assertEquals(badJson.map(_.take(80)), Nil, "存在损坏的 JSON 帧")
    }

  /**
   * 阶段 3（中继通路分离 C 批 2026-12-05）——**自适应切片尺寸下的片界插队**：
   * 本用例把 [[PortalTunnelBridge.encodeWsUplink]] 的切片尺寸设到自适应带的两个
   * 端点（8 KiB 下界 / 60 KiB 上界），每片出线时并发挤进一条控制帧 pong，用同一套
   * 严格 RFC 6455 帧序列解析器验：
   *   1. 零违规（无未闭合分片插入、无孤立 CONTINUATION）——`2989f33ee` 的修复不被
   *      尺寸变化推翻：60 KiB 上界的片 base64 后 ≈81.9K 字符 > `FragmentChars`
   *      (64K)，必然走发送端 WS 分片路径，正是那条修复的独占场景；
   *   2. 同一消息的分片在接收侧按 seq 0..n-1 **单调连续、无乱序无缺口**；
   *   3. 重组字节与原载荷字节级一致（尺寸变了，载荷不变）。
   */
  test("自适应切片尺寸（8 KiB 下界 / 60 KiB 上界）片界插 pong：RFC 6455 零违规 + seq 单调连续"):
    val shardSizes = List(8 * 1024, 60 * 1024)
    val payloadLen = 160 * 1024
    val rnd = new java.util.Random(20261205L)
    val payload = new Array[Byte](payloadLen)
    rnd.nextBytes(payload)
    val rid = "3f0a1b2c-4d5e-4f60-8a9b-0c1d2e3f4a5b"
    val perSize =
      shardSizes.map(s => (s, PortalTunnelBridge.encodeWsUplink(portalV2 = true, rid, "binary", payload, s)))
    // 每条消息的片数 + 每片一条 pong。
    val expectedTotal = perSize.map { case (_, frames) => frames.length * 2 }.sum
    startStrictRfc6455Server(expectedTotal).use { case (port, serverResultIO) =>
      val client = HttpClient.newHttpClient()
      val wsIO = IO.fromCompletableFuture(
        IO(
          client
            .newWebSocketBuilder()
            .buildAsync(
              java.net.URI.create(s"ws://127.0.0.1:$port/ws"),
              new WebSocket.Listener:
                override def onText(webSocket: WebSocket, data: CharSequence, last: Boolean): CompletionStage[?] =
                  webSocket.request(1)
                  null
            )
        )
      )
      for
        ws <- wsIO
        sender = new RelayFrameSender(ws, sendTimeoutSec = 10, pendingRetryMillis = 5)
        _ <- perSize.traverse_ { case (_, frames) =>
          frames.traverse_(shard =>
            (sender.send(shard), IO.blocking(sender.sendControlBlocking("""{"type":"pong"}"""))).parTupled.void
          )
        }
        result <- serverResultIO.timeout(30.seconds)
        _ <- IO.blocking(ws.abort()).attempt
      yield
        assertEquals(result.violations, Nil, s"发现 RFC 6455 违规: ${result.violations}")
        assertEquals(result.messages.size, expectedTotal, "所有分片帧必须完整到达（含插队的 pong）")
        val dataFrames = result.messages.filter(_.contains("\"ws_data_frame\"")).flatMap { text =>
          PortalWireCodec.decode(text) match
            case Right(f: PortalWireCodec.WsDataFrame) => Some(f)
            case other => fail(s"期望 ws_data_frame，实到: $other")
        }
        val expectedFrames = perSize.map(_._2.length).sum
        assertEquals(dataFrames.size, expectedFrames, "ws_data_frame 总数必须与切片计划一致")
        // 按到达序切回两条消息，逐条验 seq 单调连续、末片 more=false、字节级还原。
        var offset = 0
        perSize.foreach { case (size, frames) =>
          val got = dataFrames.slice(offset, offset + frames.length)
          offset += frames.length
          assertEquals(
            got.map(_.seq).toList,
            (0 until frames.length).toList,
            s"size=$size：接收侧 seq 必须 0..${frames.length - 1} 单调连续无缺口"
          )
          assertEquals(got.last.more, false, s"size=$size：末片必须 more=false")
          val rebuilt = new java.io.ByteArrayOutputStream()
          got.foreach(f => rebuilt.write(f.data))
          assert(
            java.util.Arrays.equals(rebuilt.toByteArray, payload),
            s"size=$size：重组字节必须与原载荷字节级一致"
          )
        }
    }

  test("PortalTunnelBridge 应用层分片与控制车道阈值对齐：44KiB body_frame/ws_data_frame 落 bulk 且单帧 <64KiB"):
    IO {
      assert(PortalTunnelBridge.BodyChunkBytes <= 48 * 1024, "BodyChunkBytes 应保持 <=48KiB 以让 pong 在帧边界插队")
      assert(PortalTunnelBridge.WsShardBytes <= 48 * 1024, "WsShardBytes 默认应 <=48KiB 以让 pong 在帧边界插队")
      val sampleBodyChars = (PortalTunnelBridge.BodyChunkBytes * 4) / 3 + 150
      assert(
        !RelayFrameSender.isControlSized("x" * sampleBodyChars),
        s"body_frame (~$sampleBodyChars chars) 必须落 bulk 车道 (> ControlLaneMaxChars=${RelayFrameSender.ControlLaneMaxChars})"
      )
    }
end RelayFrameSenderRfc6455Spec
