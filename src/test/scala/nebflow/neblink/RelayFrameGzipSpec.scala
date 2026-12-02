package nebflow.neblink

import cats.effect.IO
import cats.effect.std.Dispatcher
import cats.effect.unsafe.implicits.global
import cats.syntax.all.*
import munit.CatsEffectSuite
import nebflow.neblink.core.*
import nebflow.neblink.portal.*
import nebflow.neblink.portal.PortalWireCodec.*
import nebflow.neblink.relay.*
import nebflow.shared.PathUtil

import java.io.BufferedInputStream
import java.net.{InetAddress, ServerSocket, Socket}
import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import java.util.{Arrays, Base64}
import java.util.concurrent.ConcurrentLinkedQueue

import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/**
 * 压缩降流量方案 B 批（2026-12-01）spec —— 中继腿应用层压缩帧的**门控/毒丸/线上
 * 字节**判据面。压缩机械本体（encodeWsUplink 阈值+worth 门、WsReasmBuffer 重组+
 * 一次解压+解压帽、两端口 round-trip）由 PortalWsShardSpec 钉死，本 spec 不重复；
 * 这里钉的是本批增量：
 *
 *  1. 配置门组：`nebflow.neblink.relay.frameGzip` 原生配置（缺省开）三层次序——
 *     prop 关 ⇒ offer 关（负控核心面）；毒丸粘性位压过一切（回退不许被配置翻回来）。
 *  2. 代表帧线上字节组：ping/pong 黄金字面（心跳豁免，零 enc 字样）；relay_request/
 *     body_frame 编码 canonical 往返逐字节稳定＋零 enc 位（契约 2.14「enc transform
 *     只存在于 ws_data_frame 族」——门控对这两族零影响）；ws 文本大帧 gate=on 走
 *     enc=gzip 且 wire 严格更小（压缩收益面）、gate=off 单条 v1 整帧逐字节（负控面）；
 *     15B 心跳 gzip 必膨胀（阈值的「小帧不压」量级锚）；各代表载荷 gzip 比率打印为
 *     收益估算的实测输入。
 *  3. 桥面毒丸组：解压失败（坏 gzip 流）⇒ 丢环 **且** 毒丸粘性置位＋onCompressionPoison
 *     触发**恰一次**＋offer 门锁死＋mailbox 存活（不卡死）；对照：解压超 cap（炸弹）
 *     与 seq 违规丢环但**不**触发毒丸（契约 2.14 丢环纪律足够，单流事故不放大成全程
 *     降级）。
 *  4. 隧道级组（真重连回退，`RelayAuthFixtureServer` 真 socket）：echo v2 的假中继＋
 *     真 NeblinkRelayTunnel——cycle 内上行大消息出**真实线上 gzip 帧**（fixture 记录
 *     的帧原文即 wire 字节）；下行坏 gzip 帧 ⇒ 连接被撕 ⇒ 既有重连梯子出**第二个
 *     101**，且该次升级 **offer 为空**（「断连重连并回退到不压缩」的线上证据）；负控：
 *     原生配置关 ⇒ 升级零 offer（v1 面），隧道照常存活。
 *
 * fixture 全程 127.0.0.1 临时端口；不触碰生产 VPS、不起连真实中继、不碰数据根
 * （PathUtil 重定向到临时目录后恢复，NeblinkRelayTunnelZombieHealSpec 同款）。
 */
class RelayFrameGzipSpec extends CatsEffectSuite:

  private val Rid = "0a1b2c3d-4e5f-4678-9abc-def012345678"
  private val Rid2 = "0b1b2c3d-4e5f-4678-9abc-def012345678"
  private val MintId = "1f2e3d4c-5b6a-4978-8877-6a5b4c3d2e1f"
  private val FrameGzipProp = "nebflow.neblink.relay.frameGzip"

  override def munitIOTimeout: FiniteDuration = 3.minutes

  // 毒丸粘性位与系统属性都是**进程级**状态：每个用例前后复位，杜绝跨用例污染。
  override def beforeEach(context: BeforeEach): Unit =
    super.beforeEach(context)
    PortalTunnelBridge.resetCompressionPoison()
    savedProp = Option(System.getProperty(FrameGzipProp))
    savedRoot = PathUtil.dataRoot
    tmpDir = java.nio.file.Files.createTempDirectory("nb-relay-frame-gzip-spec")
    PathUtil.setDataRoot(os.Path(tmpDir, os.pwd))

  override def afterEach(context: AfterEach): Unit =
    savedProp match
      case Some(v) => System.setProperty(FrameGzipProp, v)
      case None => System.clearProperty(FrameGzipProp)
    PathUtil.setDataRoot(savedRoot)
    os.remove.all(os.Path(tmpDir, os.pwd))
    PortalTunnelBridge.resetCompressionPoison()
    super.afterEach(context)

  private var savedProp: Option[String] = null
  private var savedRoot: os.Path = scala.compiletime.uninitialized
  private var tmpDir: java.nio.file.Path = null

  /** 确定性伪随机小写字母文本（合法 UTF-8；gzip ≈0.6×——保守压缩收益判据载荷）。 */
  private def randomLetters(n: Int, seed: Long = 7): Array[Byte] =
    val rnd = new java.util.Random(seed)
    val out = new Array[Byte](n)
    var i = 0
    while i < n do
      out(i) = ('a' + rnd.nextInt(26)).toByte
      i += 1
    out

  /** 确定性伪随机高熵字节（不可压——worth 门/负收益判据载荷）。 */
  private def randomBytes(n: Int, seed: Long = 42): Array[Byte] =
    val rnd = new java.util.Random(seed)
    val out = new Array[Byte](n)
    rnd.nextBytes(out)
    out

  /** wire 字节 = 帧文本的 UTF-8 长度（隧道上文本消息的应用层字节；WS 帧头/TLS 恒定开销两侧同减）。 */
  private def wireBytes(text: String): Long = text.getBytes(UTF_8).length.toLong

  private def wireOf(frames: Vector[String]): Long = frames.map(wireBytes).sum

  // ────────────────────────── 1. 配置门组 ──────────────────────────

  test("config gate: default (prop absent) ⇒ offer enabled"):
    System.clearProperty(FrameGzipProp)
    assert(PortalTunnelBridge.portalV2OfferEnabled, "缺省（无 prop）必须 offer（默认开）")

  test("config gate: prop=false ⇒ offer disabled (the negative-control face: no offer ⇒ v1 whole-frame wire)"):
    System.setProperty(FrameGzipProp, "false")
    assert(!PortalTunnelBridge.portalV2OfferEnabled, "prop=false ⇒ 不 offer ⇒ 全链 v1 整帧")

  test("config gate: prop=true ⇒ offer enabled"):
    System.setProperty(FrameGzipProp, "true")
    assert(PortalTunnelBridge.portalV2OfferEnabled, "prop=true ⇒ offer（默认开的显式形态）")

  test("poison overrides every gate: sticky flag ⇒ offer disabled even with prop=true"):
    System.setProperty(FrameGzipProp, "true")
    assert(PortalTunnelBridge.portalV2OfferEnabled, "前置：毒丸前 offer 开")
    PortalTunnelBridge.compressionPoisoned.set(true)
    assert(!PortalTunnelBridge.portalV2OfferEnabled, "毒丸粘性位 ⇒ offer 恒关（回退不许被配置翻回来）")

  // ────────────────────────── 2. 代表帧线上字节组 ──────────────────────────

  /** 分布报告①口径的代表性 list 响应（~200 项 × ~150B 的元数据 JSON）。 */
  private def listLikeJson(items: Int = 200): Array[Byte] =
    val sb = new StringBuilder(64 * 1024)
    sb.append("{\"action\":\"list\",\"entries\":[")
    var i = 0
    while i < items do
      if i > 0 then sb.append(",")
      sb.append(s"""{"name":"doc-$i.md","type":"file","size":${1000 + i * 7},"mtime":1764576000,"broken":false}""")
      i += 1
    sb.append("]}")
    sb.toString.getBytes(UTF_8)

  test(
    "wire bytes gate-invariant: relay_request/body_frame canonical-stable, zero enc key; ws-cycle heartbeat-literal stays enc=none"
  ):
    // relay_request / body_frame：单一编码点（PortalWireCodec.encode），canonical
    // 往返必须逐字节稳定；零 enc 位（契约 2.14：压缩边界只在 ws_data_frame 族）。
    val listPayload = listLikeJson()
    val relayReq = PortalWireCodec.encode(
      RelayRequest(
        Rid,
        "list",
        io.circe.JsonObject.fromIterable(
          List("direction" -> io.circe.Json.fromString("list"))
        ),
        None
      )
    )
    val chunk = randomLetters(PortalTunnelBridge.BodyChunkBytes) // 256KiB 切片形态
    val bodyFrame = PortalWireCodec.encode(BodyFrame(Rid, 0, more = true, enc = None, chunk))
    for (name, text) <- List(("relay_request", relayReq), ("body_frame", bodyFrame)) do
      PortalWireCodec.decode(text) match
        case Right(frame) =>
          val again = PortalWireCodec.encode(frame)
          assertEquals(again, text, s"$name canonical 往返必须逐字节稳定（门控零影响）")
        case other => fail(s"$name 必须可解码：$other")
      assert(!text.contains("\"enc\""), s"$name 的 wire 帧不得携带 enc 位")
      ()
    // 心跳字面若误入 ws 周期也只是普通应用消息——真正的豁免面 = 心跳走隧道控制帧。
    val wsFaces = PortalTunnelBridge.encodeWsUplink(portalV2 = true, Rid, "text", """{"type":"ping"}""".getBytes(UTF_8))
    assert(
      wsFaces.forall(t => PortalWireCodec.decode(t).toOption.exists(_.isInstanceOf[WsDataFrame])),
      "ws 周期里的心跳字面 = 普通应用消息（小帧 ⇒ enc=none）"
    )
    // 量级锚：15B 心跳压缩必膨胀（「小帧不压」的阈值依据）。
    assert(
      PortalTunnelBridge.gzipBytes("""{"type":"ping"}""".getBytes(UTF_8)).length > 15,
      "15B 心跳 gzip 后更大（小帧不压的量级依据）"
    )
    // 信息面（估算输入）：两族若压，收益量级（本批不压——契约冻结；打印供估算）。
    val reqGz = PortalTunnelBridge.gzipBytes(listPayload)
    val bodyGz = PortalTunnelBridge.gzipBytes(chunk)
    println(
      f"[relay-frame-gzip] relay_request list载荷 raw=${listPayload.length}B gzip=${reqGz.length}B 比率=${reqGz.length.toDouble / listPayload.length}%.4f（若契约 v1.4 加 enc 位可省 ${(1 - reqGz.length.toDouble / listPayload.length) * 100}%.0f%%）"
    )
    println(
      f"[relay-frame-gzip] body_frame 256KiB切片 raw=${chunk.length}B gzip=${bodyGz.length}B 比率=${bodyGz.length.toDouble / chunk.length}%.4f（同上，估算输入）"
    )
    assert(reqGz.length < listPayload.length / 2, "list 形态 JSON gzip 至少 2×（估算面 sanity）")
    // 均匀随机字母的熵上限 ≈ log2(26)≈4.7bit ⇒ gzip ≈0.6×（<0.75 口径）。
    assert(bodyGz.length < chunk.length * 3 / 4, "字母文本 256KiB gzip 至少 1.33×（估算面 sanity）")

  test(
    "wire bytes compressed face: large ws text gate=on leaves enc=gzip shards strictly smaller than gate=off whole frame"
  ):
    val bytes = randomLetters(PortalTunnelBridge.WsCompressMinBytes + 64 * 1024) // 320KiB > 阈值
    // gate off（= 配置关/未协商的线上形态）：单条 v1 ws_frame，字节级原路（黄金 =
    // 逐字独立的 v1 编码构造）。
    val off = PortalTunnelBridge.encodeWsUplink(portalV2 = false, Rid, "text", bytes)
    assertEquals(off.length, 1, "gate off = 单条整帧")
    assert(off.head.contains("ws_frame") && !off.head.contains("ws_data_frame"), "gate off 的 wire 面零 ws_data_frame 字样")
    val offWire = wireOf(off)
    assertEquals(
      offWire,
      wireBytes(PortalWireCodec.encode(WsFrame(Rid, "text", bytes, fin = true))),
      "gate off 线上字节 = v1 整帧逐字节（负控面：与本批启用前完全一致）"
    )
    // gate on（echo 协商成功的线上形态）：整消息 gzip + raw 切片。
    val on = PortalTunnelBridge.encodeWsUplink(portalV2 = true, Rid, "text", bytes)
    val frames = on.map(t => PortalWireCodec.decode(t).toOption.get.asInstanceOf[WsDataFrame])
    assert(frames.forall(_.enc == "gzip"), "超阈值可压消息 ⇒ enc=gzip")
    assert(frames.forall(_.kind == "text"), "只压文本族（kind=text 判据面）")
    val onWire = wireOf(on)
    val concat = frames.foldLeft(Array.emptyByteArray)(_ ++ _.data)
    assert(
      Arrays.equals(PortalTunnelBridge.gunzipBytes(concat, PortalTunnelBridge.MaxWsMessageBytes).toOption.get, bytes),
      "压缩往返字节级还原"
    )
    println(
      f"[relay-frame-gzip] ws文本${bytes.length}B gate=off wire=$offWire B gate=on wire=$onWire B 压缩比=${offWire.toDouble / onWire}%.3f（省 ${(1 - onWire.toDouble / offWire) * 100}%.1f%%）"
    )
    assert(onWire < offWire, "压缩收益面：gate=on 的线上字节必须严格更小")
    // 不可压对照：高熵载荷 worth 门保持 none——wire 不增。
    val incompressible = randomBytes(PortalTunnelBridge.WsCompressMinBytes + 1024)
    val onInc = PortalTunnelBridge.encodeWsUplink(portalV2 = true, Rid, "binary", incompressible)
    assert(
      onInc.map(t => PortalWireCodec.decode(t).toOption.get.asInstanceOf[WsDataFrame]).forall(_.enc == "none"),
      "不可压载荷 worth 门保持 enc=none（wire 字节不增）"
    )

  test("WsCompressMinBytes defaults to 4 KiB: 6 KiB text compresses while <= 4 KiB small frames stay enc=none"):
    assertEquals(PortalTunnelBridge.WsCompressMinBytes, 4 * 1024)
    val midText = randomLetters(6 * 1024)
    val midOn = PortalTunnelBridge.encodeWsUplink(portalV2 = true, Rid, "text", midText)
    val midFrames = midOn.map(t => PortalWireCodec.decode(t).toOption.get.asInstanceOf[WsDataFrame])
    assert(midFrames.forall(_.enc == "gzip"), "6 KiB compressible text > 4 KiB threshold must compress")
    assert(wireOf(midOn) < wireOf(PortalTunnelBridge.encodeWsUplink(portalV2 = false, Rid, "text", midText)))

    val atThreshold = Array.fill[Byte](4 * 1024)('a'.toByte)
    val atOn = PortalTunnelBridge.encodeWsUplink(portalV2 = true, Rid, "text", atThreshold)
    assert(
      atOn.map(t => PortalWireCodec.decode(t).toOption.get.asInstanceOf[WsDataFrame]).forall(_.enc == "none"),
      "exact 4 KiB payload (strict >) must stay enc=none"
    )

    val smallFrame = Array.fill[Byte](512)('a'.toByte)
    val smallOn = PortalTunnelBridge.encodeWsUplink(portalV2 = true, Rid, "text", smallFrame)
    assert(
      smallOn.map(t => PortalWireCodec.decode(t).toOption.get.asInstanceOf[WsDataFrame]).forall(_.enc == "none"),
      "512 B small frame must bypass gzip CPU/framing overhead"
    )

  // ────────────────────────── 3. 桥面毒丸组（loopback socket） ──────────────────────────

  /** 真 socket 假 gateway（ws_open 的 loopback 面）：101 握手＋记录收到的消息＋可推送大文本。 */
  private final class LoopbackAcceptor extends AutoCloseable:
    val received = new ConcurrentLinkedQueue[String]()
    private val server = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    private val sockets = new ConcurrentLinkedQueue[Socket]()
    @volatile private var stopped = false
    @volatile private var liveOut: java.io.OutputStream = null

    private val acceptor = new Thread(() =>
      while !stopped do
        try
          val sock = server.accept()
          sockets.add(sock)
          new Thread(() => serve(sock)).start()
        catch case _: Exception => ()
    )
    acceptor.setDaemon(true)
    acceptor.start()

    def port: Int = server.getLocalPort

    private def serve(sock: Socket): Unit =
      try
        liveOut = sock.getOutputStream
        val reader = new BufferedInputStream(sock.getInputStream)
        val head = scala.collection.mutable.ListBuffer.empty[String]
        var line = readLine(reader)
        while line != null && line.nonEmpty do
          head += line
          line = readLine(reader)
        val key = head
          .collectFirst {
            case l if l.toLowerCase(java.util.Locale.ROOT).startsWith("sec-websocket-key:") =>
              l.dropWhile(_ != ':').drop(1).trim
          }
          .getOrElse("")
        val accept = Base64.getEncoder.encodeToString(
          MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(UTF_8))
        )
        val out = sock.getOutputStream
        val resp =
          "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
            s"Sec-WebSocket-Accept: $accept\r\n\r\n"
        out.write(resp.getBytes(UTF_8))
        out.flush()
        while !stopped do
          readFrame(reader) match
            case None => ()
            case Some((op, payload)) =>
              if (op & 0x0f) == 0x1 then received.add(new String(payload, UTF_8))
      catch case _: Exception => ()

    /** 服务端→客户端非掩码文本帧（RFC 6455 完整长度编码）。 */
    def pushText(text: String): Unit =
      val out = liveOut
      if out != null then
        val bytes = text.getBytes(UTF_8)
        out.write((0x81).toByte)
        if bytes.length <= 125 then out.write(bytes.length.toByte)
        else if bytes.length <= 0xffff then
          out.write(126.toByte)
          out.write((bytes.length >>> 8) & 0xff)
          out.write(bytes.length & 0xff)
        else
          out.write(127.toByte)
          var i = 7
          while i >= 0 do
            out.write(((bytes.length.toLong >>> (8 * i)) & 0xffL).toByte)
            i -= 1
        out.write(bytes)
        out.flush()

    private def readLine(in: BufferedInputStream): String = scala.util.boundary:
      val sb = new StringBuilder
      var prev = -1
      var b = in.read()
      while b >= 0 do
        if prev == 13 && b == 10 then scala.util.boundary.break(sb.dropRight(1).toString)
        sb.append(b.toChar)
        prev = b
        b = in.read()
      if sb.isEmpty then null else sb.toString

    private def readFrame(in: BufferedInputStream): Option[(Int, Array[Byte])] = scala.util.boundary:
      val h = in.readNBytes(2)
      if h.length < 2 then None
      else
        val first = h(0) & 0xff
        val masked = (h(1) & 0x80) != 0
        var len = (h(1) & 0x7f).toLong
        if len == 126L then
          val e = in.readNBytes(2)
          if e.length < 2 then scala.util.boundary.break(None)
          len = ((e(0) & 0xff) << 8 | (e(1) & 0xff)).toLong
        else if len == 127L then
          val e = in.readNBytes(8)
          if e.length < 8 then scala.util.boundary.break(None)
          len = (0 until 8).foldLeft(0L)((acc, i) => (acc << 8) | (e(i) & 0xff).toLong)
        val mask = if masked then in.readNBytes(4) else Array.emptyByteArray
        val payload = if len > 0 then in.readNBytes(len.toInt) else Array.emptyByteArray
        if payload.length < len then None
        else
          if masked && mask.length == 4 then
            var i = 0
            while i < payload.length do
              payload(i) = (payload(i) ^ mask(i % 4)).toByte
              i += 1
          Some((first, payload))

      end if

    end readFrame

    def close(): Unit =
      stopped = true
      try server.close()
      catch case _: Exception => ()
      sockets.forEach(s =>
        try s.close()
        catch case _: Exception => ()
      )
  end LoopbackAcceptor

  /** 记录上行帧文本的假隧道 socket（桥面用；毒丸触发以旗计数观测）。 */
  private final class CaptureSocket extends java.net.http.WebSocket:
    val sent = new ConcurrentLinkedQueue[String]()

    override def sendText(data: CharSequence, last: Boolean) =
      sent.add(data.toString); java.util.concurrent.CompletableFuture.completedFuture(this)

    override def sendBinary(data: java.nio.ByteBuffer, last: Boolean) =
      java.util.concurrent.CompletableFuture.completedFuture(this)
    override def sendClose(code: Int, reason: String) = java.util.concurrent.CompletableFuture.completedFuture(this)
    override def request(n: Long): Unit = ()
    override def sendPing(data: java.nio.ByteBuffer) = java.util.concurrent.CompletableFuture.completedFuture(this)
    override def sendPong(data: java.nio.ByteBuffer) = java.util.concurrent.CompletableFuture.completedFuture(this)
    override def getSubprotocol: String = ""
    override def isOutputClosed: Boolean = false
    override def isInputClosed: Boolean = false
    override def abort(): Unit = ()

  private def sentTexts(fake: CaptureSocket): List[String] =
    val out = scala.collection.mutable.ListBuffer.empty[String]
    fake.sent.forEach(out += _)
    out.toList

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

  private def mkDeps(gatewayPort: Int): PortalTunnelDeps =
    new PortalTunnelDeps(
      new PortalHostFaces(gatewayPort = gatewayPort),
      ConsoleTicketStore.unsafeCreate(),
      PortalBindingState.unsafeCreate(),
      IO.pure(DeviceIdentity("qa-device", "qa-host", "macos")),
      IO.pure(0)
    )

  /** 桥面装配：cycle 建好后进入 body；毒丸腿每次触发对 ref 计数 +1。 */
  private def withBridge[A](portalV2: Boolean)(
    body: (PortalTunnelBridge, CaptureSocket, LoopbackAcceptor, cats.effect.Ref[IO, Int]) => IO[A]
  ): IO[A] =
    val acceptor = new LoopbackAcceptor
    val fake = new CaptureSocket
    (for
      poisonRef <- IO.ref[Int](0)
      bridge = new PortalTunnelBridge(
        mkDeps(acceptor.port),
        new RelayFrameSender(fake),
        portalV2,
        poisonRef.update(_ + 1)
      )
      fiber <- bridge.run.start
      _ = bridge.enqueueFrame(WsOpen(Rid, "/ws", None, None))
      opened <- waitUntil(10.seconds)(IO(sentTexts(fake).exists(_.contains("ws_open_result"))))
      _ = assert(opened, "loopback 升级必须成功（cycle 已建）")
      out <- body(bridge, fake, acceptor, poisonRef).guarantee(bridge.teardown() *> fiber.cancel)
    yield out).guarantee(IO(acceptor.close()))

  private def pushCorruptGzip(bridge: PortalTunnelBridge, rid: String): Unit =
    bridge.enqueueFrame(WsDataFrame(rid, 0, more = false, "text", "gzip", "not gzip at all".getBytes(UTF_8)))

  test(
    "poison pill (bridge): corrupt gzip ⇒ cycle dropped, poison fired EXACTLY ONCE, offer gate locked off, mailbox alive"
  ):
    withBridge(portalV2 = true) { (bridge, fake, acceptor, poisonRef) =>
      for
        _ <- IO.unit
        _ = assert(PortalTunnelBridge.portalV2OfferEnabled, "前置：毒丸前 offer 开")
        _ = pushCorruptGzip(bridge, Rid)
        fired <- waitUntil(10.seconds)(poisonRef.get.map(_ == 1))
        _ = assert(fired, "毒丸腿必须恰好触发一次（onCompressionPoison）")
        _ = assert(PortalTunnelBridge.compressionPoisoned.get(), "粘性毒丸位必须置位")
        _ = assert(!PortalTunnelBridge.portalV2OfferEnabled, "毒丸后 offer 门恒关（回退面）")
        _ = assert(acceptor.received.isEmpty, s"violation 不得投递任何部分消息；got=${acceptor.received.asScala.toList}")
        // 不卡死：丢环后 mailbox 必须照常服务无关帧族。
        _ = bridge.enqueueFrame(ConsoleTicketMint(MintId, MintId, "logto|u", "portal"))
        alive <- waitUntil(10.seconds)(IO(sentTexts(fake).exists(_.contains("ConsoleTicketResult"))))
        _ = assert(alive, "毒丸丢环后 mailbox 必须保持存活（不许卡死）")
        // 重复毒丸面（位已置）：第二个 cycle 的坏流只丢环，毒丸腿不再触发。
        _ = bridge.enqueueFrame(WsOpen(Rid2, "/ws", None, None))
        opened2 <- waitUntil(10.seconds)(
          IO(sentTexts(fake).exists(t => t.contains("ws_open_result") && t.contains(Rid2)))
        )
        _ = assert(opened2, "第二个 cycle 必须建好（mailbox 存活的又一证据）")
        _ = pushCorruptGzip(bridge, Rid2)
        _ <- IO.sleep(800.millis)
        count <- poisonRef.get
        _ = assertEquals(count, 1, "重复坏流不得重复触发毒丸腿（CAS 置位一次语义）")
        _ = assert(PortalTunnelBridge.compressionPoisoned.get(), "毒丸位保持")
      yield ()
    }

  test("poison discrimination: gzip bomb over cap and seq violation drop the cycle but NEVER poison"):
    withBridge(portalV2 = true) { (bridge, fake, acceptor, poisonRef) =>
      for
        // ① 炸弹：~8KB wire 解压出 8MiB > 4MiB 解压帽 —— 丢环但非毒丸面。
        bomb <- IO.pure(PortalTunnelBridge.gzipBytes(Array.fill[Byte](8 * 1024 * 1024)(0)))
        _ = assert(bomb.length < PortalTunnelBridge.MaxWsMessageBytes, "bomb wire 必须小于重组 cap（wire 与解压两帽夹逼的判据前提）")
        _ = bridge.enqueueFrame(WsDataFrame(Rid, 0, more = false, "text", "gzip", bomb))
        _ <- IO.sleep(800.millis)
        _ = assert(!PortalTunnelBridge.compressionPoisoned.get(), "解压超 cap ≠ 毒丸（单流攻击面由丢环钳制）")
        count0 <- poisonRef.get
        _ = assertEquals(count0, 0, "解压超 cap 不触发毒丸腿")
        _ = assert(acceptor.received.isEmpty, "超帽消息零部分投递")
        // ② seq 违规：新 cycle，跳片 —— 丢环但非毒丸面。
        _ = bridge.enqueueFrame(WsOpen(Rid2, "/ws", None, None))
        opened <- waitUntil(10.seconds)(
          IO(sentTexts(fake).exists(t => t.contains("ws_open_result") && t.contains(Rid2)))
        )
        _ = assert(opened, "第二个 cycle 必须建好")
        _ = bridge.enqueueFrame(WsDataFrame(Rid2, 2, more = false, "text", "none", "xx".getBytes(UTF_8)))
        _ <- IO.sleep(800.millis)
        _ = assert(!PortalTunnelBridge.compressionPoisoned.get(), "seq 违规 ≠ 毒丸（契约 2.14 丢环纪律足够）")
        count1 <- poisonRef.get
        _ = assertEquals(count1, 0, "seq 违规不触发毒丸腿")
        _ = assert(acceptor.received.isEmpty, "违规流零部分投递")
        // ③ 丢环后桥照常服务（不卡死的反面基线）。
        _ = bridge.enqueueFrame(ConsoleTicketMint(MintId, MintId, "logto|u", "portal"))
        alive <- waitUntil(10.seconds)(IO(sentTexts(fake).exists(_.contains("ConsoleTicketResult"))))
        _ = assert(alive, "违规丢环后 mailbox 必须保持存活")
      yield ()
    }

  // ────────────────────────── 4. 隧道级组（真重连回退，假中继真 socket） ──────────────────────────

  private val Net = "qa-net"
  private val Device = "qa-device"

  /**
   * 与 ZombieHealSpec.withStack 同款最小栈，外加 portalHost（毒丸腿需要真桥）。
   *
   * 与其差异（有意）：**不经 `client.login` HTTP 腿**——sbt 跨 spec 类并行时，
   * 多个 spec 竞态全局 `PathUtil.dataRoot`（各自 beforeEach 重定向/afterEach
   * 还原），HTTP login 腿会安静地 Left（token 拿不到 ⇒ 隧道空转）。本 spec 用
   * fixture 的 `loginAs` 直接铸造活会话 token 并经 tokenGetter 直发——判据面
   * （offer/echo/毒丸回退/压缩帧）与 token 的取得方式无关。
   */
  private def withStack[A](fix: RelayAuthFixtureServer, loopback: LoopbackAcceptor)(
    body: (NeblinkService, NeblinkRelayTunnel) => IO[A]
  ): IO[A] =
    Dispatcher.parallel[IO].use { dispatcher =>
      for
        ms <- NeblinkService.create(0, dispatcher)
        token = fix.loginAs(Device, Net)
        tunnel = new NeblinkRelayTunnel(
          ms,
          () => IO.pure(Some(token)),
          portalHost = Some(new PortalHostFaces(gatewayPort = loopback.port))
        )(dispatcher)
        _ = ms.setRelayTunnel(tunnel)
        _ <- ms.setRelayTunnelStarter(tunnel.ensure())
        _ <- ms.updateConfig(
          _.copy(
            enabled = true,
            neblinkServer = Some(NeblinkServerConfig(url = fix.url, networkId = Net, secret = "qa-secret"))
          )
        )
        out <- body(ms, tunnel).guarantee(tunnel.stop())
      yield out
    }

  /** 契约面 ws_open / ws_data_frame 下行帧文本（fixture 推送给真隧道）。 */
  private def wsOpenFrame(rid: String): String = PortalWireCodec.encode(WsOpen(rid, "/ws", None, None))

  private def corruptGzipFrame(rid: String): String =
    PortalWireCodec.encode(WsDataFrame(rid, 0, more = false, "text", "gzip", "not gzip at all".getBytes(UTF_8)))

  test(
    "tunnel poison pill: corrupt gzip ⇒ connection torn, reconnect ladder fires, SECOND upgrade offers NOTHING (sticky fallback)"
  ):
    // 夹具生命周期必须在 IO 内管理：普通 test 体返回的是 IO 描述，suite 的 transform
    // 在体求值（含 finally）之后才运行它——finally 若在此关套接字，IO 跑起来必然 REFUSED。
    for
      fix <- IO(new RelayAuthFixtureServer())
      loopback <- IO(new LoopbackAcceptor)
      _ <- IO {
        fix.relayMode = RelayAuthFixtureServer.RelayMode.AcceptIfLive
        fix.pongReplies = true // 健康心跳：重连后隧道保持存活
        fix.recordClientFrames = true
        fix.echoPortalV2 = true // 假中继 echo v2（真服务端放行形态）
      }
      _ <- withStack(fix, loopback) { (ms, tunnel) =>
        for
          // 取证探针：夹具可达性（HTTP /api/health）＋隧道配置的拨号 URL。
          probe <- IO.blocking {
            val s = new java.net.Socket("127.0.0.1", fix.port)
            s.getOutputStream.write(
              "GET /api/health HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n".getBytes(UTF_8)
            )
            val buf = new Array[Byte](128)
            val n = new java.io.DataInputStream(s.getInputStream).read(buf)
            s.close()
            if n <= 0 then "<no response>" else new String(buf, 0, n, UTF_8).linesIterator.next()
          }.attempt
          _ = println(s"[relay-frame-gzip] fixture port=${fix.port} loopback port=${loopback.port} probe=$probe")
          cfg <- ms.neblinkConfig
          _ = println(s"[relay-frame-gzip] tunnel dial url=${cfg.neblinkServer.map(_.url)} enabled=${cfg.enabled}")
          _ <- tunnel.connect()
          first <- waitUntil(20.seconds)(IO(fix.attemptCount(101) >= 1))
          _ = assert(first, s"基线连接失败：${fix.relayAttempts}")
          _ <- waitUntil(10.seconds)(IO(fix.offeredSubprotocols.size() >= 1))
          _ = assert(fix.offeredV2Count >= 1, "毒丸前必须 offer 了 v2 token")
          // 心跳豁免的线上证据：真隧道上 15B 控制帧逐字原样（两种门态同断言）。
          hb <- waitUntil(10.seconds)(IO(fix.clientFrames.contains("""{"type":"ping"}""")))
          _ = assert(hb, "心跳帧原文必须在线上逐字不变（心跳豁免：小控制帧不进压缩面）")
          // 建 cycle：下行 ws_open（真桥接 loopback acceptor）。
          _ = assert(fix.sendTextToRelayBig(wsOpenFrame(Rid)) >= 1, "下行 ws_open 必须已上线")
          opened <- waitUntil(15.seconds)(
            IO(fix.clientFrames.exists(t => t.contains("ws_open_result") && t.contains("\"accepted\":true")))
          )
          _ = assert(opened, "cycle 必须建好（ws_open_result=true）；got=" + fix.clientFrames.take(3).toString)
          // cycle 内上行大消息：loopback（=本地应用面）推 320KiB 文本 ⇒ 上行 enc=gzip
          // 分片——真实线上的压缩帧（fixture 记录的帧原文就是 wire 字节）。
          bigBytes <- IO.pure(randomLetters(PortalTunnelBridge.WsCompressMinBytes + 64 * 1024))
          big = new String(bigBytes, UTF_8)
          _ = loopback.pushText(big)
          uplink <- waitUntil(20.seconds)(
            IO(fix.clientFrames.exists(t => t.contains("ws_data_frame") && t.contains("\"enc\":\"gzip\"")))
          )
          _ = assert(uplink, "上行压缩帧必须到达假中继（真线上 gzip 帧原文）")
          gzFrames = fix.clientFrames.filter(t => t.contains("ws_data_frame") && t.contains("\"enc\":\"gzip\""))
          gzWire = gzFrames.map(t => wireBytes(t)).sum
          _ = println(
            f"[relay-frame-gzip] 隧道级上行 ${bigBytes.length}B 文本：真实线上 gzip 帧合计=$gzWire B（帧文本压缩比=${gzWire.toDouble / bigBytes.length}%.4f）"
          )
          _ = assert(gzWire < bigBytes.length.toLong, "压缩帧 wire 合计必须小于原消息")
          // 毒丸：下行坏 gzip 帧 ⇒ 撕连接重连；第二次升级 offer 为空。
          _ = assert(fix.sendTextToRelayBig(corruptGzipFrame(Rid)) >= 1, "毒丸帧必须已上线")
          second <- waitUntil(60.seconds)(IO(fix.attemptCount(101) >= 2))
          _ = assert(second, s"毒丸后必须在 ≤60s 内出现第二个 101（got ${fix.attemptCount(101)}）")
          offers = fix.offeredSubprotocols.asScala.toList
          _ = assert(offers.size >= 2, s"两次升级的 offer 读数必须齐：$offers")
          _ = assertEquals(offers(1), "", s"毒丸后的第二次升级不得 offer 任何子协议（粘性回退）：$offers")
          _ = assert(PortalTunnelBridge.compressionPoisoned.get(), "毒丸粘性位必须在真隧道上置位")
          alive <- waitUntil(10.seconds)(IO(tunnel.isAlive))
          _ = assert(alive, "重连后隧道必须存活（回退≠断链）")
        yield ()
        end for
      }.guarantee(IO {
        PortalTunnelBridge.resetCompressionPoison()
        fix.close()
        loopback.close()
      })
    yield ()

  test(
    "tunnel fallback wire: with the gate closed the SAME tunnel upgrade offers NOTHING (negative control on the real relay)"
  ):
    // 同毒丸用例：夹具生命周期全部在 IO 内（finally 会早于 IO 运行执行，见上）。
    for
      fix <- IO(new RelayAuthFixtureServer())
      loopback <- IO(new LoopbackAcceptor)
      _ <- IO {
        fix.relayMode = RelayAuthFixtureServer.RelayMode.AcceptIfLive
        fix.pongReplies = true
        fix.recordClientFrames = true
        fix.echoPortalV2 = true // echo 旋钮开着也无从 echo：客户端根本不 offer
        System.setProperty(FrameGzipProp, "false") // 负控：原生配置关
      }
      _ <- withStack(fix, loopback) { (_, tunnel) =>
        for
          _ <- tunnel.connect()
          first <- waitUntil(20.seconds)(IO(fix.attemptCount(101) >= 1))
          _ = assert(first, s"基线连接失败：${fix.relayAttempts}")
          _ <- waitUntil(10.seconds)(IO(fix.offeredSubprotocols.size() >= 1))
          offers = fix.offeredSubprotocols.asScala.toList
          _ = assertEquals(offers.head, "", s"配置关 ⇒ 升级零 offer（v1 整帧面）：$offers")
          _ = assert(fix.offeredV2Count == 0, "配置关 ⇒ 零 v2 offer")
          hb <- waitUntil(10.seconds)(IO(fix.clientFrames.contains("""{"type":"ping"}""")))
          _ = assert(hb, "配置关下心跳帧原文同样逐字不变（心跳豁免两门态对照）")
          _ = assert(tunnel.isAlive, "配置关只降级压缩面，隧道必须照常存活")
        yield ()
        end for
      }.guarantee(IO {
        System.clearProperty(FrameGzipProp)
        PortalTunnelBridge.resetCompressionPoison()
        fix.close()
        loopback.close()
      })
    yield ()

end RelayFrameGzipSpec
