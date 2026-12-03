package nebflow.neblink.relay

import cats.effect.std.Dispatcher
import cats.effect.{Deferred, IO}
import cats.syntax.all.*
import munit.CatsEffectSuite
import nebflow.neblink.core.NeblinkService
import nebflow.neblink.portal.{PortalConnection, RelayFrameSender}

import java.net.http.WebSocket
import java.util.concurrent.CompletableFuture

/**
 * 假死座位批 2026-12-03 ⑤-a：中继 close **reason** 留痕（修前只记 code）。
 *
 * 红线：
 *   1. onClose 落两处读数——info 行 `Relay WS close code=N reason=…` + 隧道账
 *      `lastCloseCode` / `lastCloseReason`（conn-event down 行的 reasonDetail 槽）；
 *   2. reason **必过脱敏**（复用 `RelayTunnelDiagnostics.redact` 凭据口径）：
 *      类 JWT/token 形态的子串必须被打码，敏感面不回退；
 *   3. 空 reason 记 `<none>`（不落裸空串）。
 */
class RelayWsCloseReasonSpec extends CatsEffectSuite:

  private final class CaptureWs extends WebSocket:

    override def sendText(data: CharSequence, last: Boolean): CompletableFuture[WebSocket] =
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
    override def isInputClosed: Boolean = false
    override def isOutputClosed: Boolean = false
    override def abort(): Unit = ()

  test("onClose records the peer reason: tunnel ledger + redaction, empty reason lands <none>"):
    Dispatcher.parallel[IO].use { dispatcher =>
      for
        ms <- NeblinkService.create(0, dispatcher)
        tunnel = new NeblinkRelayTunnel(ms, () => IO.pure(Option.empty[String]))(dispatcher)
        closed <- Deferred[IO, Unit]
        listener = new RelayWsListener(tunnel, closed, dispatcher, new PortalConnection(dispatcher))
        // ① 带 reason 的 close（类生产踢断形态：idle timeout / missed pong）
        _ <- IO(listener.onClose(new CaptureWs, 1001, "tunnel idle timeout"))
        code1 <- IO(tunnel.lastCloseCode.get())
        reason1 <- IO(tunnel.lastCloseReason.get())
        closedDone1 <- closed.tryGet.map(_.isDefined)
        // ② reason 携带凭据形态子串 ⇒ 必须被打码（红线 2）
        secret = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ4In0.c2VjcmV0LXNpZ25hdHVyZS1wYXJ0"
        _ <- IO(listener.onClose(new CaptureWs, 1000, s"gone away token=$secret"))
        reason2 <- IO(tunnel.lastCloseReason.get())
        // ③ 空 reason ⇒ <none>
        _ <- IO(listener.onClose(new CaptureWs, 1000, ""))
        reason3 <- IO(tunnel.lastCloseReason.get())
        code3 <- IO(tunnel.lastCloseCode.get())
      yield
        assertEquals(code1, 1001, "lastCloseCode 记 close 码（既有读数不回退）")
        assertEquals(reason1, "tunnel idle timeout", "peer reason 原样入账（普通文案不误伤）")
        assert(closedDone1, "closed 闩照常完成（收尾面零变化）")
        assert(!reason2.contains(secret), s"凭据形态子串必须被打码，实际=$reason2")
        assert(reason2.contains("token="), "脱敏只打码凭据本体，上下文保留")
        assertEquals(reason3, "<none>", "空 reason 记 <none>，不落裸空串")
        assertEquals(code3, 1000, "第二次 close 的码覆盖入账")
      end for
    }

  test("lastCloseReason survives across redacted paths and clears with the code (no stale carry-over)"):
    Dispatcher.parallel[IO].use { dispatcher =>
      for
        ms <- NeblinkService.create(0, dispatcher)
        tunnel = new NeblinkRelayTunnel(ms, () => IO.pure(Option.empty[String]))(dispatcher)
        closed <- Deferred[IO, Unit]
        listener = new RelayWsListener(tunnel, closed, dispatcher, new PortalConnection(dispatcher))
        _ <- IO(listener.onClose(new CaptureWs, 1001, "missed pong timeout"))
        _ <- IO {
          // 消费面（down 行）取走后即清：getAndSet 语义，防陈旧 reason 带进下一连接
          val code = tunnel.lastCloseCode.getAndSet(0)
          val reason = tunnel.lastCloseReason.getAndSet("")
          assertEquals(code, 1001)
          assertEquals(reason, "missed pong timeout")
        }
        after <- IO((tunnel.lastCloseCode.get(), tunnel.lastCloseReason.get()))
      yield assertEquals(after, (0, ""), "取走即清（无陈旧残留）")
      end for
    }
end RelayWsCloseReasonSpec
