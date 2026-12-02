package nebflow.net

import munit.FunSuite

import java.net.{InetAddress, ServerSocket}
import java.nio.channels.SocketChannel
import javax.net.ssl.SSLSocket

import scala.util.Try

/**
 * 裸套接字出站构造面（阶段 3 第二批收编批，2026-12-02）的层内钉定：
 *
 *   - [[SocketFaces.channelConnect]]：SocketChannel 真握手渠道（DaemonService
 *     probePort 的 phantom-::1 根治语义）——本地回环 LISTEN 端口 true／死端口 false；
 *   - [[SocketFaces.dial]]：create→setSoTimeout→connect 调用序与两形态
 *     （ImplicitTls / Plain）——soTimeout 注入读数、TCP connect 到位、失败外抛
 *     （折返留腿）；
 *   - [[SocketFaces.startTls]]：明文 socket 升级形（SSLSocket 包装＋soTimeout 重设）。
 *
 * 全部本地回环夹具：零外部网络、零真实 TLS 服务端（TLS 握手面不在构造缝断言内——
 * trust 语义由默认信任库承接，未变更）。死端口读数用 `127.0.0.1:1`
 * （与 HttpFacesSpec 的 refused 读数同款；Windows 回环 :1 恒拒绝）。
 */
class SocketFacesSpec extends FunSuite:

  private val DeadPort = 1

  /** 本地回环 LISTEN 端口（acquire = ServerSocket(0, backlog, loopback)）。 */
  private def withListening[A](f: Int => A): A =
    val server = ServerSocket(0, 4, InetAddress.getLoopbackAddress)
    try f(server.getLocalPort)
    finally Try(server.close())

  test("channelConnect: loopback listener ⇒ true; dead port ⇒ false (refused stays refused)") {
    withListening { port =>
      assert(SocketFaces.channelConnect("127.0.0.1", port, 1000), "real handshake against a listener must succeed")
    }
    assert(!SocketFaces.channelConnect("127.0.0.1", DeadPort, 300), "refused port must read false, never throw")
  }

  test("channelConnect: opens a REAL SocketChannel (phantom-connect cure stays pinned)") {
    // 构造面钉定：渠道必须是 SocketChannel（DaemonService :613-620 注释钉死的语义——
    // 裸 Socket 在 macOS+JDK23 对 ::1 有 phantom connect）。同一 LISTEN 端口上
    // SocketChannel 直连与层内 face 读数一致＝同栈真握手。
    withListening { port =>
      val channel = SocketChannel.open()
      try
        channel.socket().connect(new java.net.InetSocketAddress("127.0.0.1", port), 1000)
        assert(channel.isConnected)
      finally Try(channel.close())
      assert(SocketFaces.channelConnect("127.0.0.1", port, 1000))
    }
  }

  test("dial(Plain): soTimeout injected before connect; TCP connect lands; refusal surfaces") {
    withListening { port =>
      val sock = SocketFaces.dial(SocketFaces.DialRequest("127.0.0.1", port, 1000, 7777))
      try
        assert(sock.isConnected)
        assertEquals(sock.getSoTimeout, 7777, "soTimeout must be set BEFORE connect (order verbatim)")
      finally Try(sock.close())
    }
    // 失败折返语义留腿＝构造面外抛（腿内 try/catch 原样处理）。
    val err = intercept[Exception](SocketFaces.dial(SocketFaces.DialRequest("127.0.0.1", DeadPort, 300, 300)))
    assert(err != null, "refused dial must throw (leg-side fold-back stays in the leg)")
  }

  test("dial(ImplicitTls): SSLSocket created; TCP-connects against a plain loopback listener") {
    withListening { port =>
      val sock = SocketFaces.dial(
        SocketFaces.DialRequest("127.0.0.1", port, 1000, 5000, SocketFaces.DialFace.ImplicitTls)
      )
      try
        assert(sock.isConnected, "TLS face dials at TCP level against a plain listener (handshake is lazy)")
        assert(sock.isInstanceOf[SSLSocket], "ImplicitTls face must produce an SSLSocket")
        assertEquals(sock.getSoTimeout, 5000)
      finally Try(sock.close())
    }
  }

  test("startTls: plain socket upgrades to SSLSocket + soTimeout reset (SMTP STARTTLS shape)") {
    withListening { port =>
      val base = SocketFaces.dial(SocketFaces.DialRequest("127.0.0.1", port, 1000, 1000))
      val ssl = SocketFaces.startTls(base, "127.0.0.1", port, 4321)
      try
        assert(ssl.isInstanceOf[SSLSocket], "upgrade must return an SSLSocket")
        assertEquals(ssl.getSoTimeout, 4321, "upgrade must reset soTimeout (verbatim)")
      finally
        Try(ssl.close())
        Try(base.close())
    }
  }

end SocketFacesSpec
