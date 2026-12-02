package nebflow.neblink

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import munit.FunSuite
import com.sun.net.httpserver.{HttpExchange, HttpServer}
import nebflow.neblink.core.*
import nebflow.shared.ConnectionEvent

import java.net.{InetAddress, InetSocketAddress, ServerSocket}
import java.util.concurrent.ConcurrentLinkedQueue

import scala.jdk.CollectionConverters.*

/**
 * relay-exec 观测面（第 2 阶段条目 5，作者裁定 2026-12-01「超时桶接进
 * conn-event/conn-summary，只加日志不改执行语义」）的钉子：
 *
 *   ① 一次真实传输失败 ⇒ 恰一条 `conn-event layer=link-server dir=out …
 *      event=retry reason=<bucket>`（重复风暴由 ConnectionEventLog 的 60s 窗聚合，
 *      本 spec 用注入 sink 直判，绕开进程级窗口的干扰）；
 *   ② 传输失败后 60s 内成功 ⇒ 恰一条 `event=up reason=transport-recovered`
 *      （恢复行；间隔超窗 ⇒ 不发，避免陈旧恢复刷屏）；
 *   ③ 返回值语义零变化（Left 文本与改前逐字节相同——已有 OutboundTransportPolicySpec
 *      钉过，此处不重复）。
 *
 * 现场素材（Mac 2026-12-01 11:09 掉线，见 progress）：`503 no_tunnel` 是**应用层**
 * 响应（有 HTTP 应答 = 传输面没死），不进本桶——桶面只收传输类失败；503 已由既有
 * WARN 行与 relay 派发腿的 Left 文本承载。
 */
class OutboundConnEventSpec extends FunSuite:

  private val events = new ConcurrentLinkedQueue[ConnectionEvent]()

  override def beforeEach(context: munit.BeforeEach): Unit =
    super.beforeEach(context)
    NeblinkClient.resetOutboundFailureCounters()
    events.clear()
    NeblinkClient.setConnEventSink(events.add)
    ()

  override def afterEach(context: munit.AfterEach): Unit =
    NeblinkClient.resetConnEventSink()
    super.afterEach(context)

  /** 触到真传输面的 probe（sendRequestTimed 是 protected）。 */
  private class Probe(config: NeblinkServerConfig) extends NeblinkClient(config, serverPort = 1):

    def rawSend(method: String, url: String, body: String, timeoutMs: Long): IO[Either[String, String]] =
      sendRequestTimed(
        method,
        url,
        body,
        None,
        scala.concurrent.duration.FiniteDuration(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
      )

  private def probe(url: String): Probe =
    new Probe(NeblinkServerConfig(url = url, networkId = "spec-net", secret = "s"))

  private def deadEndpoint(): String =
    val ss = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
    try s"http://127.0.0.1:${ss.getLocalPort}"
    finally ss.close()

  private def liveStub(): (HttpServer, String) =
    val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext(
      "/api/health",
      (ex: HttpExchange) =>
        ex.sendResponseHeaders(200, 2)
        ex.getResponseBody.write("ok".getBytes("UTF-8"))
        ex.close()
    )
    server.start()
    (server, s"http://127.0.0.1:${server.getAddress.getPort}")

  test("① 传输失败 ⇒ 恰一条 conn-event retry 行（layer=link-server reason=<bucket> detail=路径形状）") {
    val dead = deadEndpoint()
    val _ = probe(dead)
      .rawSend("POST", s"$dead/api/relay/12345/exec", """{"deviceToken":"SECRET-TOKEN"}""", 4000)
      .unsafeRunSync()
    val all = events.asScala.toList
    assertEquals(all.size, 1, s"恰一条 conn-event，got $all")
    val e = all.head
    assertEquals(e.layer, "link-server")
    assertEquals(e.dir, "out")
    assertEquals(e.event, "retry")
    assertEquals(e.reason, NeblinkClient.Bucket.Other)
    assertEquals(e.reasonDetail, "/api/relay/:id/exec", "detail = 路径形状（无 host/query/token）")
    assert(!e.reasonDetail.contains("SECRET-TOKEN"))
  }

  test("② 失败后 60s 内成功 ⇒ transport-recovered 恢复行；间隔超窗 ⇒ 不发") {
    val dead = deadEndpoint()
    val (server, live) = liveStub()
    try
      val _ = probe(dead).rawSend("GET", s"$dead/api/health", "", 4000).unsafeRunSync()
      val _ = probe(live).rawSend("GET", s"$live/api/health", "", 4000).unsafeRunSync()
      val ups = events.asScala.toList.filter(_.event == "up")
      assertEquals(ups.size, 1, s"恰一条恢复行，got $ups")
      assertEquals(ups.head.reason, "transport-recovered")
      assertEquals(ups.head.layer, "link-server")

      // 间隔超窗的对照臂：把失败时刻拨到 61s 前 ⇒ 下一次成功不再发恢复行
      NeblinkClient.ageLastOutboundFailureForSpec(61_000L)
      events.clear()
      val _ = probe(live).rawSend("GET", s"$live/api/health", "", 4000).unsafeRunSync()
      assertEquals(events.asScala.toList.filter(_.event == "up").size, 0, "超窗成功不发恢复行")
    finally server.stop(0)
  }

end OutboundConnEventSpec
