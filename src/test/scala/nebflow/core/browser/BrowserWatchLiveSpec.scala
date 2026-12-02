package nebflow.core.browser

import cats.effect.IO
import io.circe.Json
import munit.CatsEffectSuite

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}

import scala.concurrent.duration.*

/**
 * BU 按需围观入口批 · 真实内容端到端（机制面收尾门槛，2026-12-02）。
 *
 * 既有真实腿：`BrowserVerbsSpec` 第 7 节 E2E（open→snapshot→fill→click→state→close，
 * 接管侧动词链）。本件补**围观链**的真实腿：真浏览器（仓内 Playwright Chromium——本机
 * Edge 进程不稳属环境面遗留，`NEBFLOW_BROWSER_USE_CHROME` 显式指向仓内 Chromium 完成机制
 * 面验证）→ 真 CDP → `BrowserWatchHub` 单泵（真 `Page.startScreencast`/screencastFrame/
 * Ack）→ 真帧到订户；归属登记 ∩ 在线 = `watchableSessionsOf`（快照行 `session=true` 的
 * 引擎读数）与票谓词 `isOwned` 同源命中；关签即断。
 *
 * 环境闸（缺一即整组跳过，同 BrowserVerbsSpec 第 7 节口径）：
 *   - `NEBFLOW_BROWSER_E2E=1`
 *   - `NEBFLOW_BROWSER_USE_CHROME` 指向浏览器可执行文件
 *   - `NEBFLOW_BROWSER_USE_HOME` 指向本批临时目录（登记面隔离；缺省落 ~/.nebflow）
 *
 * 断言面（L = live）：
 *   L1 真开 + 归属登记：`withCreator` 开真浏览器 ⇒ `watchableSessionsOf(owner)` 含该会话
 *      ∧ `takeoverRegistry.isOwned` 为真（票消费谓词的真实命中面）。
 *   L2 真泵真帧 + 单泵双订：hub 两订户经真泵都取到真实 JPEG 帧（SOI `FFD8FF`）——帧扇出
 *      与 Ack 单点在真 CDP 上的行为面。
 *   L3 票链：`issue("watch", agent, owned.head)` ⇒ `consume`（isOwned 谓词）命中同会话；
 *      野票不命中（None）。
 *   L4 关签即断：`close` ⇒ `watchableSessionsOf` 空 ∧ `isSessionLive` 假（在线读数回收，
 *      围观面「无活跃会话」禁用态的引擎事实）。
 *
 * Run（sbt 启动前导出 env；InProcess 组直接读 sbt JVM env）：
 *   NEBFLOW_BROWSER_E2E=1 \
 *   NEBFLOW_BROWSER_USE_CHROME='D:\stand-tmp\...\chromium-1248\chrome-win64\chrome.exe' \
 *   NEBFLOW_BROWSER_USE_HOME='D:\stand-tmp\...\bu-watch-live-home' \
 *   sbt -batch "testOnly nebflow.core.browser.BrowserWatchLiveSpec"
 */
class BrowserWatchLiveSpec extends CatsEffectSuite:

  private val agent = "bu-watch-live-agent"
  private val session = "bu-watch-live"

  private def liveLegEnabled: Boolean =
    sys.env.contains("NEBFLOW_BROWSER_E2E")
      && sys.env.get("NEBFLOW_BROWSER_USE_CHROME").exists(_.trim.nonEmpty)

  /** 帧轮询：订户缓冲取帧，超时即败（真泵真帧的机械读数；泵失败是终态，读数如实报）。 */
  private def awaitFrame(sub: BrowserWatchHub#Sub, timeout: FiniteDuration, failed: => Boolean): IO[String] =
    val deadline = System.currentTimeMillis() + timeout.toMillis
    def loop(): IO[String] = IO.blocking(sub.take()).flatMap {
      case Some(frame) => IO.pure(frame)
      case None =>
        if System.currentTimeMillis() >= deadline then
          IO.raiseError(new AssertionError(s"20s 内未收到真实 screencast 帧（pumpFailed=$failed）"))
        else IO.sleep(200.millis) *> loop()
    }
    loop()

  test("L1–L4 真实内容端到端：真 Chromium 开会话 → 归属登记 → 单泵真帧 → 票链 → 关签即断") {
    assume(liveLegEnabled, "live watch e2e disabled (set NEBFLOW_BROWSER_E2E=1 + NEBFLOW_BROWSER_USE_CHROME)")
    Files.createDirectories(BrowserSessions.homeRoot().resolve("sessions"))
    // 页面持续重绘（250ms 文本翻转）——screencast 在有 paint 时持续出帧。
    val html =
      "<html><head><title>bu-watch-live</title></head><body>" +
        "<div id=\"t\">0</div>" +
        "<script>setInterval(()=>{document.getElementById('t').textContent=String(Date.now())},250)</script>" +
        "</body></html>"
    val page = Files.createTempFile("bu-watch-live", ".html")
    Files.writeString(page, html, StandardCharsets.UTF_8)
    val url = page.toUri.toString
    val asserted = new AtomicReference[String]("")
    val pumpFailed = new AtomicBoolean(false)

    val chain = for
      // L1 真开 + 归属登记（creator 绑定 = 归属登记面，与工具执行路径同一缝）。
      _ <- IO.blocking(BrowserSessions.withCreator(Some(agent)) {
        BrowserSessions.open(session, Some(url)) // registry home = NEBFLOW_BROWSER_USE_HOME
      })
      owned <- IO.blocking(BrowserSessions.watchableSessionsOf(agent))
      _ <- IO {
        assert(owned.contains(session), s"watchableSessionsOf($agent) 缺真会话：$owned")
        assert(BrowserSessions.takeoverRegistry.isOwned(session), "登记面 isOwned 为假（票谓词不命中）")
      }
      // L2 真泵真帧：围观路径同款线（watchPage 归属闸 + PumpWire 双参）。
      // 首订建泵（Page.startScreencast）；次订复用同泵（单泵双订扇出面）。
      subs <- IO.blocking {
        val hub = new BrowserWatchHub
        val p = BrowserSessions.watchPage(session)
        val wire = PumpWire(
          (method, params) => { p.send(method, params); () },
          callback => p.subscribe("Page.screencastFrame")(callback)
        )
        val a = hub.subscribe(session, wire)
        val b = hub.subscribe(session, wire)
        a.setFailHandler(() => pumpFailed.set(true))
        b.setFailHandler(() => pumpFailed.set(true))
        (a, b)
      }
      fa <- awaitFrame(subs._1, 20.seconds, pumpFailed.get)
      _ <- IO(subs._1.close())
      fb <- awaitFrame(subs._2, 20.seconds, pumpFailed.get)
      _ <- IO.blocking { subs._2.close(); () }
      _ <- IO {
        // 真实 JPEG 帧面：base64 解出后以 SOI（FFD8FF）开头——不是合成桩。
        val decode = java.util.Base64.getDecoder
        for (tag, f) <- Seq("A" -> fa, "B" -> fb) do
          val js = io.circe.parser.parse(f).getOrElse(fail(s"帧非 JSON：${f.take(80)}"))
          val data = js.hcursor.get[String]("data").getOrElse("")
          val bytes = decode.decode(data)
          assert(bytes.length > 2 && bytes(0) == 0xFF.toByte && bytes(1) == 0xD8.toByte && bytes(2) == 0xFF.toByte,
            s"订户 $tag 帧非 JPEG（SOI 缺失，len=${bytes.length}）")
        asserted.set(s"frames A=${fa.length}ch B=${fb.length}ch")
      }
      // L3 票链（真登记上的真谓词）。
      _ <- IO.blocking {
        val tickets = new BrowserTakeoverTickets(() => System.currentTimeMillis(), 120000L)
        val token = tickets.issue("watch", agent, session)
        val hit = tickets.consume(token, b => BrowserSessions.takeoverRegistry.isOwned(b.session))
        assert(hit.exists(_.session == session), s"票消费未命中真会话：$hit")
        assert(tickets.consume("not-a-ticket", _ => true).isEmpty, "野票被消费（must None）")
        ()
      }
      // L4 关签即断：close 后在线读数回收（面板禁用态的引擎事实）。
      closed <- IO.blocking(BrowserSessions.close(session))
      after <- IO.blocking(BrowserSessions.watchableSessionsOf(agent))
      _ <- IO {
        assert(closed.contains("pid_gone=true") && closed.contains("port_listener=false"), closed)
        assert(after.isEmpty, s"关签后 watchableSessionsOf 未回收：$after")
        assert(!BrowserSessions.isSessionLive(session), "isSessionLive 未回收")
      }
    yield asserted.set("L1-L4 ok")

    chain.guarantee(IO.blocking(BrowserSessions.close(session)).attempt.void)
  }

end BrowserWatchLiveSpec
