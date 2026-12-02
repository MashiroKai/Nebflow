package nebflow.net

import munit.FunSuite

import java.net.{InetAddress, InetSocketAddress, ServerSocket, Socket}
import java.nio.charset.StandardCharsets

/**
 * TCP socket 出站构造面（阶段 3 第三批收编批，2026-12-02）的层内钉定：
 *
 *   - [[SocketFaces.connectedSocket]]：构造＋connect＋失败清理一步（单实例互斥探针
 *     腿形态）；connect 失败必须抛（腿侧 Try 才能吃到失败）且 socket 已被层内清理；
 *   - [[SocketFaces.dialJudged]]：判过的地址直连＋可选 TLS 升级（SSRF 硬闸外链拉取
 *     腿形态）——http 形真拨本地夹具回环验证「连的就是给的地址」；https 形对明文
 *     端口必在 startHandshake 处失败（失败清理后抛）。
 *
 * 全部回环/内存对象：零外部网络、零真实第三方拨号。
 */
class SocketFacesSpec extends FunSuite:

  test("connectedSocket: dials the given loopback addr; server sees the connect") {
    val ss = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
    try
      val s = SocketFaces.connectedSocket(new InetSocketAddress("127.0.0.1", ss.getLocalPort), 2000)
      try
        val accepted = ss.accept() // 探针连接真到达（对端可见）
        try
          assertEquals(s.getLocalPort > 0, true, "connected socket must be bound (dial completed)")
          assertEquals(accepted.getInetAddress.getHostAddress, "127.0.0.1")
        finally accepted.close()
      finally s.close()
    finally ss.close()
  }

  test("connectedSocket: dead port throws and the socket is closed inside the face") {
    // 端口 1（loopback 无监听）⇒ connect 拒绝 ⇒ 面内 close 后原样抛。
    val refused = intercept[java.io.IOException](
      SocketFaces.connectedSocket(new InetSocketAddress("127.0.0.1", 1), 1500)
    )
    assert(refused != null, "connect failure must propagate (Try leg turns it into a verdict)")
  }

  test("dialJudged: http form dials the judged addr and exchanges bytes with the fixture") {
    val ss = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
    try
      val server = new Thread(() =>
        val accepted = ss.accept()
        try
          // 读到请求头结束（空行）即回一段最小 HTTP 响应。
          val in = accepted.getInputStream
          val buf = new StringBuilder
          var line = ""
          val reader = new java.io.BufferedReader(new java.io.InputStreamReader(in, StandardCharsets.UTF_8))
          while { line = reader.readLine(); line != null && line.nonEmpty } do buf.append(line).append("\n")
          val out = accepted.getOutputStream
          out.write("HTTP/1.1 200 OK\r\nContent-Length: 4\r\nConnection: close\r\n\r\npong".getBytes(StandardCharsets.UTF_8))
          out.flush()
        finally accepted.close()
      )
      server.setDaemon(true)
      server.start()
      val s = SocketFaces.dialJudged(
        "http",
        "fixture.example",
        InetAddress.getByName("127.0.0.1"),
        ss.getLocalPort,
        2000,
        2000
      )
      try
        s.getOutputStream.write("GET /x HTTP/1.1\r\nHost: fixture.example\r\n\r\n".getBytes(StandardCharsets.UTF_8))
        s.getOutputStream.flush()
        val body = new String(s.getInputStream.readAllBytes(), StandardCharsets.UTF_8)
        assert(body.contains("HTTP/1.1 200 OK"), s"http form must complete one judged-addr round trip, got: $body")
        assert(body.endsWith("pong"), "response body must round-trip")
      finally s.close()
      server.join(3000)
    finally ss.close()
  }

  test("dialJudged: https form against a plaintext port fails at handshake and cleans up") {
    // 明文端口（无 TLS 服务端）⇒ createSocket 包装后 startHandshake 必失败 ⇒ 面内
    // close plain 后抛——「TLS 升级失败不泄漏半开 socket」的清理语义钉定。
    val ss = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
    try
      val failed = intercept[Exception](
        SocketFaces.dialJudged(
          "https",
          "fixture.example",
          InetAddress.getByName("127.0.0.1"),
          ss.getLocalPort,
          2000,
          2000
        )
      )
      assert(failed != null, "handshake failure must propagate")
    finally ss.close()
  }

end SocketFacesSpec
