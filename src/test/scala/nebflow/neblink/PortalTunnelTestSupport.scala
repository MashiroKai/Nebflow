package nebflow.neblink

import cats.effect.IO
import cats.effect.std.Dispatcher
import nebflow.neblink.core.DeviceIdentity
import nebflow.neblink.portal.*
import nebflow.neblink.portal.PortalWireCodec.{WsFrame, WsOpen, WsOpenResult}

import java.net.http.WebSocket
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets.UTF_8
import java.util.Base64
import java.util.concurrent.{CompletableFuture, ConcurrentLinkedQueue}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

private[nebflow] object PortalTunnelTestSupport:

  private final class RecordingRelaySocket extends WebSocket:
    val sent = new ConcurrentLinkedQueue[String]()
    override def request(n: Long): Unit = ()

    override def sendText(data: CharSequence, last: Boolean): CompletableFuture[WebSocket] =
      sent.add(data.toString)
      CompletableFuture.completedFuture(this)

    override def sendBinary(data: ByteBuffer, last: Boolean): CompletableFuture[WebSocket] =
      CompletableFuture.completedFuture(this)

    override def sendPing(message: ByteBuffer): CompletableFuture[WebSocket] =
      CompletableFuture.completedFuture(this)

    override def sendPong(message: ByteBuffer): CompletableFuture[WebSocket] =
      CompletableFuture.completedFuture(this)

    override def sendClose(statusCode: Int, reason: String): CompletableFuture[WebSocket] =
      CompletableFuture.completedFuture(this)
    override def abort(): Unit = ()
    override def getSubprotocol: String = ""
    override def isOutputClosed: Boolean = false
    override def isInputClosed: Boolean = false

  private def decodeOpenResult(sock: RecordingRelaySocket, rid: String): Option[WsOpenResult] =
    sock.sent.asScala.toList.flatMap { raw =>
      io.circe.parser.parse(raw).toOption.flatMap { json =>
        val c = json.hcursor
        if c.get[String]("type").toOption.contains("ws_open_result") &&
          c.get[String]("requestId").toOption.contains(rid)
        then
          for
            accepted <- c.get[Boolean]("accepted").toOption
            status <- c.get[Int]("status").toOption
          yield WsOpenResult(rid, accepted, status)
        else None
      }
    }.headOption

  private def decodeTextFrames(sock: RecordingRelaySocket, rid: String): List[String] =
    sock.sent.asScala.toList.flatMap { raw =>
      io.circe.parser.parse(raw).toOption.flatMap { json =>
        val c = json.hcursor
        if c.get[String]("type").toOption.contains("ws_frame") &&
          c.get[String]("requestId").toOption.contains(rid) &&
          c.get[String]("kind").toOption.contains("text")
        then
          c.get[String]("data").toOption.map { b64 =>
            new String(Base64.getDecoder.decode(b64), UTF_8)
          }
        else None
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

  def openViaTunnel(
    port: Int,
    path: String,
    headers: Vector[(String, String)],
    framesToSend: List[String] = Nil,
    expectedReplyCount: Int = 0,
    waitUntilFrames: List[String] => Boolean = _ => true
  ): IO[(WsOpenResult, List[String])] =
    Dispatcher.parallel[IO].use { _ =>
      val faces = new PortalHostFaces(gatewayPort = port)
      val deps = new PortalTunnelDeps(
        faces,
        ConsoleTicketStore.unsafeCreate(),
        PortalBindingState.unsafeCreate(),
        IO.pure(DeviceIdentity("qa-device", "qa-host", "windows")),
        IO.pure(0)
      )
      val fake = new RecordingRelaySocket
      val bridge = new PortalTunnelBridge(deps, new RelayFrameSender(fake))
      val rid = s"r-${java.util.UUID.randomUUID().toString.take(8)}"
      for
        fiber <- bridge.run.start
        _ = bridge.enqueueFrame(WsOpen(rid, path, None, Some(headers)))
        opened <- waitUntil(10.seconds)(IO(decodeOpenResult(fake, rid).isDefined))
        _ = if !opened then throw new AssertionError(s"no ws_open_result for $path; sent=${fake.sent.asScala.toList}")
        res = decodeOpenResult(fake, rid).get
        _ = if res.accepted then
          framesToSend.foreach(msg => bridge.enqueueFrame(WsFrame(rid, "text", msg.getBytes(UTF_8), fin = true)))
        _ <-
          if res.accepted && expectedReplyCount > 0 then
            waitUntil(5.seconds)(IO {
              val frames = decodeTextFrames(fake, rid)
              frames.size >= expectedReplyCount && waitUntilFrames(frames)
            }).void
          else IO.unit
        _ <- fiber.cancel *> bridge.teardown()
        textFrames = decodeTextFrames(fake, rid)
      yield (res, textFrames)
    }
