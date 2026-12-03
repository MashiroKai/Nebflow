package nebflow.neblink

import cats.effect.IO
import cats.effect.std.Dispatcher
import cats.effect.unsafe.implicits.global
import cats.syntax.all.*
import munit.CatsEffectSuite
import nebflow.neblink.core.*
import nebflow.neblink.portal.*
import nebflow.neblink.portal.PortalWireCodec.*
import nebflow.shared.PathUtil
import org.http4s.{Header, Headers, HttpApp, Request, Response, Status}
import org.typelevel.ci.CIString

import java.net.http.WebSocket
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.util.concurrent.{CompletableFuture, ConcurrentLinkedQueue}
import java.util.zip.GZIPInputStream

import scala.concurrent.duration.*

/**
 * B2（压缩降流量方案 B 批 2026-12-02，契约 v1.4 §2.5/§2.15/§4）：HTTP 响应体
 * gzip 面。钉：
 *
 *  - 声明判定（[[PortalTunnelBridge.bodyEncDeclared]]）：`x-neblink-body-enc: gzip`
 *    在/缺/错值/大小写不敏感；
 *  - 类型与已压缩判定（[[PortalTunnelBridge.bodyCompressibleResponse]]）：契约 §4
 *    类型表 + content-encoding 非 identity 不压 + 缺 content-type 不压；
 *  - 整体变换（[[PortalTunnelBridge.encodeBodyUplink]]）：资格/小体/超帽/worth 门，
 *    gzip 严格更小才采用，enc 缺省＝原字节（逐字 v1.3 帧）；
 *  - 桥级混版矩阵：新↔新（v2∧声明∧可压 ⇒ enc=gzip 且重组=原体）、新发→旧收
 *    （非 v2 ⇒ 逐字 none）、旧发→新收（无声明 ⇒ 逐字 none）、超帽自动回落原样、
 *    不可压回落 none 原字节；
 *  - 下行 body_frame 带 enc=gzip＝契约漂移 ⇒ 丢整个周期（fail-closed，无请求体
 *    解码器）。
 *
 * 负控：本 spec 引用的 API 在基点不存在（编译失败红＝两步红法第一步）；绿后红控
 * 以 `NEBLINK_BODY_COMPRESS_MIN_BYTES` 翻面（阈值推到不可达 ⇒ 资格压缩面转红、
 * 类型/负控面保持绿——失败面恰为门依赖面），见批报告。
 */
class PortalBodyGzipSpec extends CatsEffectSuite:

  private val Rid = "0a1b2c3d-4e5f-4678-9abc-def012345678"

  private var tmpDir: java.nio.file.Path = null
  private var savedRoot: os.Path = scala.compiletime.uninitialized

  override def beforeEach(context: BeforeEach): Unit =
    super.beforeEach(context)
    savedRoot = PathUtil.dataRoot
    tmpDir = Files.createTempDirectory("nb-portal-body-gzip-spec")
    PathUtil.setDataRoot(os.Path(tmpDir, os.pwd))

  override def afterEach(context: AfterEach): Unit =
    PathUtil.setDataRoot(savedRoot)
    os.remove.all(os.Path(tmpDir, os.pwd))
    super.afterEach(context)

  // ── harness（与 PortalTunnelBridgeSpec 同构，第三参 portalV2 显式） ──

  private final class FakeWebSocket extends WebSocket:
    val sent = new ConcurrentLinkedQueue[(String, Boolean)]()
    @volatile var aborted = false

    override def sendText(data: CharSequence, last: Boolean): CompletableFuture[WebSocket] =
      sent.add((data.toString, last))
      CompletableFuture.completedFuture(this)

    override def sendBinary(data: java.nio.ByteBuffer, last: Boolean): CompletableFuture[WebSocket] =
      CompletableFuture.completedFuture(this)

    override def sendClose(code: Int, reason: String): CompletableFuture[WebSocket] =
      CompletableFuture.completedFuture(this)
    override def request(n: Long): Unit = ()

    override def sendPing(data: java.nio.ByteBuffer): CompletableFuture[WebSocket] =
      CompletableFuture.completedFuture(this)

    override def sendPong(data: java.nio.ByteBuffer): CompletableFuture[WebSocket] =
      CompletableFuture.completedFuture(this)
    override def getSubprotocol: String = ""
    override def isOutputClosed: Boolean = false
    override def isInputClosed: Boolean = false
    override def abort(): Unit = aborted = true

  end FakeWebSocket

  /**
   * 接收方语义读数（假死座位批 2026-12-03 ④ 起 sender 对业务大帧做 WS 文本分片）：
   * RFC 6455 分片重组是**接收方**的责任——按 last 边界拼回完整消息再交给帧解码，
   * 与真实接收方（relay 侧 tokio 自动重组 / 本机 RelayWsListener.FrameReassembler）
   * 同语义。片内字节逐字保留。
   */
  private def sentTexts(fake: FakeWebSocket): List[String] =
    val out = scala.collection.mutable.ListBuffer.empty[String]
    val buf = new scala.collection.mutable.StringBuilder
    fake.sent.forEach { case (part, last) =>
      buf.append(part)
      if last then
        out += buf.toString
        buf.clear()
    }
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

  /**
   * Stub lifted app: constant body with the given content-type (raw header 面，
   * 不经 withEntity 的自动 content-type——类型判定读的就是它）。
   */
  private def typedApp(body: String, contentType: String): HttpApp[IO] = HttpApp[IO] { _ =>
    IO(
      Response[IO](status = Status.Ok)
        .withHeaders(
          Headers(
            Header.Raw(CIString("content-type"), contentType),
            Header.Raw(CIString("content-length"), body.getBytes(UTF_8).length.toString)
          )
        )
        .withBodyStream(fs2.Stream.emits(body.getBytes(UTF_8)))
    )
  }

  private def mkDeps(faces: PortalHostFaces): PortalTunnelDeps =
    new PortalTunnelDeps(
      faces,
      ConsoleTicketStore.unsafeCreate(),
      PortalBindingState.unsafeCreate(),
      IO.pure(DeviceIdentity("qa-device", "qa-host", "macos")),
      IO(1)
    )

  private def withBridge[A](portalV2: Boolean, app: HttpApp[IO])(
    body: (PortalTunnelBridge, FakeWebSocket) => IO[A]
  ): IO[A] =
    Dispatcher.parallel[IO].use { _ =>
      for
        faces <- IO(new PortalHostFaces(gatewayPort = 1))
        _ = faces.bindHttpApp(app)
        deps = mkDeps(faces)
        fake = new FakeWebSocket
        bridge = new PortalTunnelBridge(deps, new RelayFrameSender(fake), portalV2)
        fiber <- bridge.run.start
        out <- body(bridge, fake).guarantee(bridge.teardown() *> fiber.cancel)
      yield out
    }

  private def decodeSent(fake: FakeWebSocket): List[PortalFrame] =
    sentTexts(fake).flatMap(t => PortalWireCodec.decode(t).toOption)

  private def bodyFrames(fake: FakeWebSocket, requestId: String): List[BodyFrame] =
    decodeSent(fake).collect { case f: BodyFrame if f.requestId == requestId => f }

  private def assembledBody(fake: FakeWebSocket, requestId: String): Array[Byte] =
    bodyFrames(fake, requestId).map(_.data).foldLeft(Array.emptyByteArray)(_ ++ _)

  private def gunzip(bytes: Array[Byte]): Array[Byte] =
    val in = new GZIPInputStream(new java.io.ByteArrayInputStream(bytes))
    val out = new java.io.ByteArrayOutputStream()
    in.transferTo(out)
    in.close()
    out.toByteArray

  private val bigJson: String =
    // ~8 KiB 可压 JSON（> 512B 阈值，gzip 后显著更小）
    val item = """{"name":"device","value":123456,"tags":["a","b","c"],"path":"/srv/work/demo/x"}"""
    "{" + List.fill(80)(item).mkString(",") + "}"

  // ── 声明判定 ──

  test("bodyEncDeclared: gzip declaration present / absent / wrong value / case-insensitive"):
    import PortalTunnelBridge.*
    assert(bodyEncDeclared(Vector(("x-neblink-body-enc", "gzip"))), "declared face must hold")
    assert(bodyEncDeclared(Vector(("X-Neblink-Body-Enc", "GZIP"))), "header/value case-insensitive")
    assert(!bodyEncDeclared(Vector.empty), "absent = never compress")
    assert(!bodyEncDeclared(Vector(("x-neblink-body-enc", "none"))), "value none is not a gzip declaration")
    assert(!bodyEncDeclared(Vector(("x-neblink-body-enc", "br"))), "other values are not declarations")

  // ── 类型与已压缩判定（契约 §4 类型表） ──

  test("bodyCompressibleResponse: type table + content-encoding + missing content-type"):
    import PortalTunnelBridge.*
    val ct = (v: String) => Vector(("content-type", v))
    assert(bodyCompressibleResponse(ct("application/json")), "json compressible")
    assert(bodyCompressibleResponse(ct("application/json; charset=utf-8")), "parameters stripped")
    assert(bodyCompressibleResponse(ct("text/html")), "text family compressible")
    assert(bodyCompressibleResponse(ct("text/plain")), "text/plain compressible")
    assert(bodyCompressibleResponse(ct("application/javascript")), "javascript compressible")
    assert(bodyCompressibleResponse(ct("image/svg+xml")), "svg compressible")
    assert(bodyCompressibleResponse(ct("application/vnd.api+json")), "+json suffix compressible")
    assert(bodyCompressibleResponse(ct("application/rss+xml")), "+xml suffix compressible")
    assert(!bodyCompressibleResponse(ct("image/png")), "binary image never")
    assert(!bodyCompressibleResponse(ct("video/mp4")), "video never")
    assert(!bodyCompressibleResponse(ct("audio/ogg")), "audio never")
    assert(!bodyCompressibleResponse(ct("font/woff2")), "font never")
    assert(!bodyCompressibleResponse(ct("application/zip")), "zip never")
    assert(!bodyCompressibleResponse(ct("application/gzip")), "gzip never")
    assert(!bodyCompressibleResponse(ct("application/octet-stream")), "opaque never")
    assert(!bodyCompressibleResponse(ct("application/pdf")), "pdf never")
    assert(
      !bodyCompressibleResponse(Vector(("content-type", "application/json"), ("content-encoding", "gzip"))),
      "already-compressed (content-encoding non-identity) never"
    )
    assert(
      !bodyCompressibleResponse(Vector(("content-type", "application/json"), ("content-encoding", "br"))),
      "br counts as already-compressed"
    )
    assert(
      bodyCompressibleResponse(Vector(("content-type", "application/json"), ("content-encoding", "identity"))),
      "explicit identity stays compressible"
    )
    assert(!bodyCompressibleResponse(Vector(("content-length", "10"))), "missing content-type = never")

  // ── 整体变换（worth 门 / 阈值 / 超帽） ──

  test("encodeBodyUplink: ineligible / small / over-cap / worth / compressible round-trip"):
    import PortalTunnelBridge.*
    // 资格关 ⇒ 原字节（enc 缺省）
    val raw = bigJson.getBytes(UTF_8)
    assertEquals(encodeBodyUplink(eligible = false, raw), (None, raw), "ineligible = raw bytes")
    // 小体（< 512B 阈值）⇒ 不压
    val small = "short".getBytes(UTF_8)
    assertEquals(encodeBodyUplink(eligible = true, small), (None, small), "small body never compressed")
    // 超帽（> 4 MiB）⇒ 不压（发送端资格上限＝接收端解压帽两面同钳）
    val huge = new Array[Byte](PortalTunnelBridge.BodyGzipMaxBytes + 1)
    assertEquals(encodeBodyUplink(eligible = true, huge), (None, huge), "over-cap body never compressed")
    // 可压 ⇒ gzip 且严格更小，解压回原
    val (enc, payload) = encodeBodyUplink(eligible = true, raw)
    assertEquals(enc, Some("gzip"), "compressible JSON takes the gzip face")
    assert(payload.length < raw.length, "worth gate: gzip strictly smaller")
    assertEquals(gunzip(payload).toSeq, raw.toSeq, "gzip round-trips to the original body")
    // 不可压（种子化伪随机，gzip ≥ raw）⇒ worth 门回 none 原字节
    val rnd = new java.util.Random(42)
    val noise = new Array[Byte](2048)
    rnd.nextBytes(noise)
    val (enc2, payload2) = encodeBodyUplink(eligible = true, noise)
    assertEquals(enc2, None, "incompressible payload stays none (worth gate)")
    assertEquals(payload2, noise, "worth-gate fallback carries the exact raw bytes")

  // ── 桥级混版矩阵 ──

  test("bridge v2+declared+json: gzip body cycle, reassembles to the original (新↔新)"):
    withBridge(portalV2 = true, typedApp(bigJson, "application/json")) { (bridge, fake) =>
      bridge.enqueueFrame(
        HttpRequest(Rid, "GET", "/api/data", Vector(("x-neblink-body-enc", "gzip"), ("accept", "application/json")))
      )
      for
        ok <- waitUntil(5.seconds)(IO(bodyFrames(fake, Rid).nonEmpty))
        _ = assert(ok, s"no body frames; sent=${sentTexts(fake).take(2)}")
        frames = bodyFrames(fake, Rid)
        _ = assert(frames.forall(_.enc.contains("gzip")), s"every frame pins enc=gzip: ${frames.map(_.enc)}")
        _ = assert(frames.map(_.more).dropRight(1).forall(x => x), "all but last carry more=true")
        _ = assert(!frames.last.more, "last frame is the terminator")
        _ = assertEquals(frames.map(_.seq).toList, (0 until frames.length).toList, "seq 0..n-1")
        _ = assertEquals(
          gunzip(assembledBody(fake, Rid)).toSeq,
          bigJson.getBytes(UTF_8).toSeq,
          "reassembles to the original body"
        )
      yield ()
    }

  test("bridge without v2: same declaration still raw bytes byte-identical (新发→旧收)"):
    withBridge(portalV2 = false, typedApp(bigJson, "application/json")) { (bridge, fake) =>
      bridge.enqueueFrame(HttpRequest(Rid, "GET", "/api/data", Vector(("x-neblink-body-enc", "gzip"))))
      for
        ok <- waitUntil(5.seconds)(IO(bodyFrames(fake, Rid).nonEmpty))
        _ = assert(ok, s"no body frames; sent=${sentTexts(fake).take(2)}")
        frames = bodyFrames(fake, Rid)
        _ = assert(frames.forall(_.enc.isEmpty), s"non-v2 tunnel never emits enc: ${frames.map(_.enc)}")
        _ = assertEquals(new String(assembledBody(fake, Rid), UTF_8), bigJson, "the body is the exact raw text")
      yield ()
    }

  test("bridge v2 without declaration: raw bytes (旧发→新收 face / 无声明不压)"):
    withBridge(portalV2 = true, typedApp(bigJson, "application/json")) { (bridge, fake) =>
      bridge.enqueueFrame(HttpRequest(Rid, "GET", "/api/data", Vector(("accept", "application/json"))))
      for
        ok <- waitUntil(5.seconds)(IO(bodyFrames(fake, Rid).nonEmpty))
        _ = assert(ok, s"no body frames; sent=${sentTexts(fake).take(2)}")
        frames = bodyFrames(fake, Rid)
        _ = assert(frames.forall(_.enc.isEmpty), "no declaration = enc absent everywhere")
        _ = assertEquals(new String(assembledBody(fake, Rid), UTF_8), bigJson, "raw body byte-exact")
      yield ()
    }

  test("bridge v2+declared but incompressible binary content-type: raw with enc absent"):
    // 图像类型（不可压表）⇒ 资格关 ⇒ 原样（类型门负控）
    withBridge(portalV2 = true, typedApp("pngblob" * 200, "image/png")) { (bridge, fake) =>
      bridge.enqueueFrame(HttpRequest(Rid, "GET", "/api/img", Vector(("x-neblink-body-enc", "gzip"))))
      for
        ok <- waitUntil(5.seconds)(IO(bodyFrames(fake, Rid).nonEmpty))
        _ = assert(ok, s"no body frames; sent=${sentTexts(fake).take(2)}")
        frames = bodyFrames(fake, Rid)
        _ = assert(frames.forall(_.enc.isEmpty), "incompressible type = enc absent")
      yield ()
    }

  test("bridge v2+declared but body over the gzip cap: streams raw (超帽回落原样，绝不压缩)"):
    val hugeJson = bigJson * 800 // ≈ 6.5 MB 可压 JSON，超 4 MiB 帽
    withBridge(portalV2 = true, typedApp(hugeJson, "application/json")) { (bridge, fake) =>
      bridge.enqueueFrame(HttpRequest(Rid, "GET", "/api/big", Vector(("x-neblink-body-enc", "gzip"))))
      for
        ok <- waitUntil(30.seconds)(IO(assembledBody(fake, Rid).length >= hugeJson.length))
        _ = assert(ok, s"body never completed; got ${assembledBody(fake, Rid).length}")
        frames = bodyFrames(fake, Rid)
        _ = assert(frames.forall(_.enc.isEmpty), s"over-cap cycle stays raw: ${frames.map(_.enc).distinct}")
        _ = assertEquals(assembledBody(fake, Rid).toSeq, hugeJson.getBytes(UTF_8).toSeq, "raw body byte-exact over cap")
      yield ()
    }

  test("downlink body_frame with enc=gzip is a contract-drift drop (fail-closed, no decoder on this face)"):
    // 下行请求体面无解压器：enc=gzip 的下行 body_frame 必须丢整个周期（echo app
    // 永远等不到请求体 ⇒ 周期不完成；无半截投递）。
    val echoApp = HttpApp[IO] { (req: Request[IO]) =>
      req.body.compile.toVector.flatMap(bytes =>
        IO(Response[IO](status = Status.Ok).withEntity(new String(bytes.toArray, UTF_8)))
      )
    }
    withBridge(portalV2 = true, echoApp) { (bridge, fake) =>
      bridge.enqueueFrame(HttpRequest(Rid, "POST", "/api/echo", Vector(("content-type", "application/json"))))
      bridge.enqueueFrame(BodyFrame(Rid, 0, more = false, enc = Some("gzip"), "junk".getBytes(UTF_8)))
      for
        _ <- IO.sleep(500.millis)
        _ = assert(
          bodyFrames(fake, Rid).isEmpty,
          s"a dropped cycle must not answer: ${sentTexts(fake).take(3)}"
        )
      yield ()
    }

end PortalBodyGzipSpec
