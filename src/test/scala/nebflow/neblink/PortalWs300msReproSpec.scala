package nebflow.neblink

import cats.effect.IO
import cats.effect.std.Queue
import fs2.Stream
import munit.CatsEffectSuite
import nebflow.neblink.core.*
import nebflow.neblink.portal.*
import nebflow.neblink.portal.PortalWireCodec.*
import nebflow.shared.{PathUtil, TunnelOriginMark}
import org.http4s.HttpRoutes
import org.http4s.dsl.io.*
import org.http4s.ember.server.EmberServerBuilder
import org.http4s.server.websocket.WebSocketBuilder2
import org.http4s.websocket.WebSocketFrame
import com.comcast.ip4s.{Host, Port}

import java.net.http.WebSocket
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.util.concurrent.{CompletableFuture, ConcurrentLinkedQueue}
import scala.concurrent.duration.*

class PortalWs300msReproSpec extends CatsEffectSuite:

  private var tmpDir: java.nio.file.Path = null
  private var savedRoot: os.Path = scala.compiletime.uninitialized

  override def beforeEach(context: BeforeEach): Unit =
    super.beforeEach(context)
    savedRoot = PathUtil.dataRoot
    tmpDir = Files.createTempDirectory("nb-portal-ws-repro")
    PathUtil.setDataRoot(os.Path(tmpDir, os.pwd))

  override def afterEach(context: AfterEach): Unit =
    PathUtil.setDataRoot(savedRoot)
    os.remove.all(os.Path(tmpDir, os.pwd))
    super.afterEach(context)

  private final class FakeWebSocket(delayMs: Long = 0L) extends WebSocket:
    val sent = new ConcurrentLinkedQueue[(String, Boolean)]()
    @volatile var aborted = false

    override def sendText(data: CharSequence, last: Boolean): CompletableFuture[WebSocket] =
      if delayMs > 0L then
        CompletableFuture.supplyAsync { () =>
          Thread.sleep(delayMs)
          sent.add((data.toString, last))
          this
        }
      else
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

  private def decodeSent(fake: FakeWebSocket): List[PortalFrame] =
    val out = scala.collection.mutable.ListBuffer.empty[PortalFrame]
    val buf = new scala.collection.mutable.StringBuilder
    fake.sent.forEach { case (part, last) =>
      buf.append(part)
      if last then
        PortalWireCodec.decode(buf.toString).foreach(out += _)
        buf.clear()
    }
    out.toList

  private def mkDeps(faces: PortalHostFaces): PortalTunnelDeps =
    new PortalTunnelDeps(
      faces,
      ConsoleTicketStore.unsafeCreate(),
      PortalBindingState.unsafeCreate(),
      IO.pure(DeviceIdentity("qa-device", "qa-host", "macos")),
      IO.pure(0)
    )

  test("ember WS server pushing 150KB + 44KB + 121KB + 58KB + 178KB incompressible + downlink + GC through PortalTunnelBridge (portalV2=true)"):
    TunnelOriginMark.arm()
    val rng = new scala.util.Random(42)
    def randStr(n: Int): String =
      val chars = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
      val sb = new StringBuilder(n)
      var i = 0
      while i < n do
        sb.append(chars.charAt(rng.nextInt(chars.length)))
        i += 1
      sb.toString

    val payloads = List(
      ("sessionList", 150 * 1024),
      ("configData", 44 * 1024),
      ("toolsList", 121 * 1024),
      ("scheduledTaskList", 58 * 1024),
      ("historyPage", 178 * 1024)
    ).map { case (kind, size) =>
      val body = randStr(size)
      s"""{"type":"$kind","data":"$body"}"""
    }

    def wsRoutes(wsb: WebSocketBuilder2[IO]): HttpRoutes[IO] =
      HttpRoutes.of[IO] { case GET -> Root / "ws" =>
        for
          q <- Queue.unbounded[IO, WebSocketFrame]
          _ <- payloads.map(p => q.offer(WebSocketFrame.Text(p))).foldLeft(IO.unit)(_ *> _)
          res <- wsb.build(
            send = Stream.fromQueueUnterminated(q),
            receive = _.evalMap(_ => IO.unit)
          )
        yield res
      }

    EmberServerBuilder
      .default[IO]
      .withHost(Host.fromString("127.0.0.1").get)
      .withPort(Port.fromInt(0).get)
      .withHttpWebSocketApp(wsb => wsRoutes(wsb).orNotFound)
      .build
      .use { server =>
        val port = server.address.getPort
        val faces = new PortalHostFaces(gatewayPort = port)
        val deps = mkDeps(faces)
        val fake = new FakeWebSocket(delayMs = 20L)
        val bridge = new PortalTunnelBridge(deps, new RelayFrameSender(fake), portalV2 = true)
        val rid = "11111111-2222-4333-8444-555555555555"
        for
          fiber <- bridge.run.start
          _ = bridge.enqueueFrame(WsOpen(rid, "/ws", None, None))
          opened <- IO
            .monotonic
            .flatMap { start =>
              def loop: IO[Boolean] =
                if decodeSent(fake).exists(_.isInstanceOf[WsOpenResult]) then IO.pure(true)
                else IO.monotonic.flatMap(now => if now - start > 5.seconds then IO.pure(false) else IO.sleep(20.millis) *> loop)
              loop
            }
          _ = assert(opened, "expected WsOpenResult")
          _ = (1 to 10).foreach(i =>
            bridge.enqueueFrame(WsFrame(rid, "text", s"""{"type":"ping","seq":$i}""".getBytes(UTF_8), fin = true))
          )
          done <- IO
            .monotonic
            .flatMap { start =>
              def loop: IO[Boolean] =
                if decodeSent(fake).count(_.isInstanceOf[WsDataFrame]) >= 12 then IO.pure(true)
                else IO.monotonic.flatMap(now => if now - start > 5.seconds then IO.pure(false) else IO.sleep(20.millis) *> loop)
              loop
            }
          _ = assert(done, "expected >= 12 WsDataFrames")
          frames = decodeSent(fake)
          closes = frames.collect { case c: WsClose => c }
          dataFrames = frames.collect { case d: WsDataFrame => d }
          _ <- bridge.teardown()
          _ <- fiber.cancel
        yield
          assertEquals(closes, Nil, s"unexpected WsClose: $closes")
          assert(dataFrames.size >= 12, s"expected >= 12 dataFrames, got ${dataFrames.size}")
      }
