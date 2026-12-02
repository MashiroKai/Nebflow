package nebflow.core.browser

import cats.effect.IO
import io.circe.Json
import io.circe.syntax.*
import munit.CatsEffectSuite

import scala.jdk.CollectionConverters.*
import scala.concurrent.duration.*

/**
 * BU 按需围观入口批 · 支1（2026-12-02）：单泵多订核 [[BrowserWatchHub]] 的并发用例
 * （设计稿 §十一 支1 测试清单：「多订一泵、Ack 只结算一次」）。
 *
 * 驱动方式：`CdpConnection` 构造私有不可直建 → 经 [[PumpWire]] 注入收集函数
 * （生产路由侧同缝）。CDP 帧回调在测试线程内联调用（fanOut 同步可见）；Ack
 * drain 在泵的单线程 executor 上异步跑 → 用有界轮询等结算（不 sleep 定长）。
 */
class BrowserWatchHubSpec extends CatsEffectSuite:

  private final case class Wire(
    sendLog: java.util.List[(String, Json)],
    frameCallbacks: java.util.List[Json => Unit],
    acksFail: Boolean
  ):

    def wire: PumpWire = PumpWire(
      (method, params) =>
        if acksFail && method == "Page.screencastFrameAck" then throw new IllegalStateException("ack boom")
        else sendLog.add((method, params)),
      callback =>
        frameCallbacks.add(callback)
        () => frameCallbacks.remove(callback)
    )
    def methods: List[String] = sendLog.asScala.map(_._1).toList

  private def newWire(acksFail: Boolean = false): Wire =
    Wire(
      java.util.Collections.synchronizedList(new java.util.ArrayList[(String, Json)]()),
      java.util.Collections.synchronizedList(new java.util.ArrayList[Json => Unit]()),
      acksFail
    )

  /** CDP 帧事件（与真实 `Page.screencastFrame` 事件同形）。 */
  private def frameEvent(id: Int, data: String): Json =
    Json.obj("sessionId" -> id.asJson, "data" -> data.asJson, "metadata" -> Json.obj("pageScaleFactor" -> 1.asJson))

  /** 有界轮询：等谓词为真（异步 drain 结算用），超时显式失败。IO 睡眠（hermetic：无 Thread.sleep）。 */
  private def await(predicate: => Boolean): IO[Unit] =
    fs2.Stream
      .awakeEvery[IO](10.millis)
      .evalMap(_ => IO(predicate))
      .find(identity)
      .compile
      .lastOrError
      .timeout(5.seconds)
      .void

  private def ackedCount(wire: Wire): Int =
    wire.sendLog.asScala.count(_._1 == "Page.screencastFrameAck")

  test("多订一泵：同会话两条订阅共用一条 Page.screencast 订阅、一次 startScreencast") {
    val hub = new BrowserWatchHub
    val w1 = newWire()
    val w2 = newWire()
    val s1 = hub.subscribe("sess-a", w1.wire)
    val s2 = hub.subscribe("sess-a", w2.wire)
    // 泵只建一次：页面订阅一份、start 一份；第二个订户的 wire 不再接线。
    assertEquals(w1.methods, List("Page.startScreencast"))
    assertEquals(w1.frameCallbacks.size, 1)
    assertEquals(w2.methods, Nil)
    assertEquals(w2.frameCallbacks.size, 0)
    assert(s1 ne s2)
    // 单帧经唯一回调扇出：两订户各得一份，互不消费。
    w1.frameCallbacks.get(0)(frameEvent(7, "abc"))
    assertEquals(
      s1.take().map(j => io.circe.parser.parse(j).toOption.get.hcursor.get[String]("data").toOption.get),
      Some("abc")
    )
    assertEquals(
      s2.take().map(j => io.circe.parser.parse(j).toOption.get.hcursor.get[String]("data").toOption.get),
      Some("abc")
    )
    assertEquals(s1.take(), None)
    assertEquals(s2.take(), None)
  }

  test("Ack 只结算一次：一帧恰好一条 screencastFrameAck，由泵单点回") {
    val hub = new BrowserWatchHub
    val w = newWire()
    val s1 = hub.subscribe("sess-ack", w.wire)
    val _ = hub.subscribe("sess-ack", w.wire)
    w.frameCallbacks.get(0)(frameEvent(42, "f1"))
    // 第二帧在首个 drain 落地前后到都行：Ack 只按帧 id 各结算一次。
    w.frameCallbacks.get(0)(frameEvent(43, "f2"))
    await(ackedCount(w) >= 2).unsafeRunSync()
    assertEquals(ackedCount(w), 2)
    assertEquals(w.sendLog.asScala.count(_._1 == "Page.startScreencast"), 1)
    val _ = s1
  }

  test("尾订停泵：全订户退订 → stopScreencast + 页面退订；再订重建新泵") {
    val hub = new BrowserWatchHub
    val w1 = newWire()
    val s1 = hub.subscribe("sess-stop", w1.wire)
    val w2 = newWire()
    val s2 = hub.subscribe("sess-stop", w2.wire)
    s1.close()
    assertEquals(w1.methods.count(_ == "Page.stopScreencast"), 0) // 还有订户，泵不停
    s2.close()
    await(w1.methods.contains("Page.stopScreencast")).unsafeRunSync()
    assertEquals(w1.methods.count(_ == "Page.stopScreencast"), 1)
    assertEquals(w1.frameCallbacks.size, 0) // 页面退订已执行
    // 坏泵出册后新订 = 重建：新页面订阅 + 新 start。
    val w3 = newWire()
    val s3 = hub.subscribe("sess-stop", w3.wire)
    assertEquals(w3.methods, List("Page.startScreencast"))
    s3.close()
    await(w3.methods.contains("Page.stopScreencast")).unsafeRunSync()
  }

  test("泵失败是终态：在场订户全部标记失败；后订立即继承；close 幂等") {
    val hub = new BrowserWatchHub
    val w = newWire(acksFail = true) // Ack 抛 → drain fail → onFailure → failAll
    val s1 = hub.subscribe("sess-fail", w.wire)
    w.frameCallbacks.get(0)(frameEvent(9, "f"))
    await(s1.isFailed).unsafeRunSync()
    val s2 = hub.subscribe("sess-fail", w.wire)
    assert(s2.isFailed) // 坏泵在场时新订户立即继承失败标记
    var s1Noted = 0
    var s2Noted = 0
    s1.setFailHandler(() => s1Noted += 1) // 失败已先发生 → 立即补调
    s2.setFailHandler(() => s2Noted += 1)
    assertEquals(s1Noted, 1)
    assertEquals(s2Noted, 1)
    s1.close()
    s1.close() // 幂等
    s2.close()
    await(w.methods.contains("Page.stopScreencast")).unsafeRunSync()
  }

  test("close 幂等且不误伤：死泵上的 close 无害，跨会话泵互不影响") {
    val hub = new BrowserWatchHub
    val wa = newWire()
    val wb = newWire()
    val sa = hub.subscribe("sess-x", wa.wire)
    val sb = hub.subscribe("sess-y", wb.wire)
    sa.close()
    sa.close()
    assertEquals(wa.methods.count(_ == "Page.stopScreencast"), 1)
    assertEquals(wb.methods.count(_ == "Page.stopScreencast"), 0) // 异会话泵不受牵连
    sb.close()
    await(wb.methods.contains("Page.stopScreencast")).unsafeRunSync()
  }

  test("同会话跨 tabId 独立建泵与停泵：互不串帧、互不牵连") {
    val hub = new BrowserWatchHub
    val w1 = newWire()
    val w2 = newWire()
    val s1 = hub.subscribe("sess-multi", Some("tab-1"), w1.wire)
    val s2 = hub.subscribe("sess-multi", Some("tab-2"), w2.wire)
    assertEquals(w1.methods, List("Page.startScreencast"))
    assertEquals(w2.methods, List("Page.startScreencast"))
    assertEquals(w1.frameCallbacks.size, 1)
    assertEquals(w2.frameCallbacks.size, 1)

    w1.frameCallbacks.get(0)(frameEvent(101, "from-tab-1"))
    w2.frameCallbacks.get(0)(frameEvent(202, "from-tab-2"))

    assertEquals(
      s1.take().map(j => io.circe.parser.parse(j).toOption.get.hcursor.get[String]("data").toOption.get),
      Some("from-tab-1")
    )
    assertEquals(s1.take(), None)
    assertEquals(
      s2.take().map(j => io.circe.parser.parse(j).toOption.get.hcursor.get[String]("data").toOption.get),
      Some("from-tab-2")
    )
    assertEquals(s2.take(), None)

    s1.close()
    await(w1.methods.contains("Page.stopScreencast")).unsafeRunSync()
    assertEquals(w2.methods.count(_ == "Page.stopScreencast"), 0)

    s2.close()
    await(w2.methods.contains("Page.stopScreencast")).unsafeRunSync()
  }

end BrowserWatchHubSpec
