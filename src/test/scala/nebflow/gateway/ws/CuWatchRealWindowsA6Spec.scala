package nebflow.gateway.ws

import cats.effect.{IO, Ref}
import com.comcast.ip4s.*
import munit.CatsEffectSuite
import nebflow.agent.SharedResources
import nebflow.core.desktop.LiveCuWindowSource
import nebflow.core.task.FileTaskStore
import nebflow.core.{RateLimiter, SessionStore}
import nebflow.gateway.{GatewaySessionStore, OwnerIdentity, WebSocketRoutes, WsHub}
import nebflow.llm.ModelCandidate
import nebflow.neblink.identity.{DeviceCredential, LogtoRefresh}
import nebflow.shared.{NebflowServiceConfig, PathUtil, ServiceLlmConfig, ThinkingConfig}
import org.http4s.{HttpRoutes, MediaType, Response, StaticFile}
import org.http4s.dsl.io.*
import org.http4s.ember.server.EmberServerBuilder
import org.http4s.headers.`Content-Type`
import org.http4s.server.Router

import java.nio.charset.StandardCharsets
import java.util.Base64
import scala.concurrent.duration.*

/**
 * CU M2 真机两窗口 A6 隔离验证（隔离实例，不动 :6138）：
 *   1. 启动真实 Windows 测试窗口 A（深蓝底 "WINDOW A LIVE"）
 *   2. 真实 Canvas /ws/cu-watch 选定窗口 A 并接收实时帧
 *   3. 启动窗口 B（橙红底 "WINDOW B OCCLUDING"，TopMost 同坐标完全遮挡 A）
 *   4. 验证 Canvas 仍只显示窗口 A 内容、零窗口 B 像素串入
 *   5. 关闭窗口 A 并另开同名窗口 A2 → 验证立即转入 target_closed / TARGET_GONE、末帧灰置标非直播、不跟随 B 或 A2
 */
class CuWatchRealWindowsA6Spec extends CatsEffectSuite:

  override val munitIOTimeout: Duration = 120.seconds

  private def spawnTestWindow(title: String, bgHex: String, labelText: String, topMost: Boolean): Process =
    val tm = if topMost then "$true" else "$false"
    val ps =
      s"""Add-Type -AssemblyName System.Windows.Forms,System.Drawing;
         |$$f = New-Object System.Windows.Forms.Form;
         |$$f.Text = '$title';
         |$$f.StartPosition = 'Manual';
         |$$f.Location = New-Object System.Drawing.Point(120, 120);
         |$$f.Size = New-Object System.Drawing.Size(640, 480);
         |$$f.BackColor = [System.Drawing.ColorTranslator]::FromHtml('$bgHex');
         |$$f.TopMost = $tm;
         |$$lbl = New-Object System.Windows.Forms.Label;
         |$$lbl.Text = '$labelText';
         |$$lbl.Dock = 'Fill';
         |$$lbl.TextAlign = 'MiddleCenter';
         |$$lbl.ForeColor = [System.Drawing.Color]::White;
         |$$lbl.Font = New-Object System.Drawing.Font('Segoe UI', 28, [System.Drawing.FontStyle]::Bold);
         |$$f.Controls.Add($$lbl);
         |[System.Windows.Forms.Application]::Run($$f)""".stripMargin
    val b64 = Base64.getEncoder.encodeToString(ps.getBytes(StandardCharsets.UTF_16LE))
    new ProcessBuilder("powershell", "-NoProfile", "-NonInteractive", "-STA", "-EncodedCommand", b64).start()

  private def captureOsScreenRegion(outPng: os.Path): Unit =
    val p = outPng.toString.replace("'", "")
    val ps =
      s"""Add-Type -AssemblyName System.Drawing,System.Windows.Forms;
         |$$bmp = New-Object System.Drawing.Bitmap(680, 520);
         |$$g = [System.Drawing.Graphics]::FromImage($$bmp);
         |$$g.CopyFromScreen(100, 100, 0, 0, (New-Object System.Drawing.Size(680, 520)));
         |$$bmp.Save('$p', [System.Drawing.Imaging.ImageFormat]::Png);
         |$$g.Dispose(); $$bmp.Dispose()""".stripMargin
    val b64 = Base64.getEncoder.encodeToString(ps.getBytes(StandardCharsets.UTF_16LE))
    val proc = new ProcessBuilder("powershell", "-NoProfile", "-NonInteractive", "-EncodedCommand", b64).start()
    assertEquals(proc.waitFor(), 0)

  test("A6 真机两窗口隔离验证：遮挡零串入 + 销毁不跟随") {
    val enabled = sys.props.get("stand.cu.a6.real").contains("true")
    val onWin = Option(System.getProperty("os.name")).exists(_.toLowerCase.contains("windows"))
    assume(enabled && onWin, "set -Dstand.cu.a6.real=true on Windows to run real two-window A6 verification")

    val wtRoot = os.pwd
    val evidenceDir = wtRoot / os.up / os.up / "tmp" / "cu-m2-windows-readonly-watch-20261210" / "evidence"
    os.makeDir.all(evidenceDir)

    val root = os.temp.dir(prefix = "cu-a6-real-")
    val previous = PathUtil.dataRoot
    PathUtil.setDataRoot(root)
    OwnerIdentity.resetCache()
    def enc(s: String) = Base64.getUrlEncoder.withoutPadding().encodeToString(s.getBytes(StandardCharsets.UTF_8))
    val token = s"${enc("{}")}.${enc("""{"sub":"fixture-owner"}""")}.signature"
    val store = SessionStore(root / "sessions", root / "tasks")

    var winA: Process = null
    var winB: Process = null
    var winA2: Process = null

    (for
      _ <- DeviceCredential.save(
        DeviceCredential("https://example.invalid", "n", "d", "fixture", Some(LogtoRefresh("", 0L, Some(token))))
      )
      rate <- RateLimiter.create()
      resources = SharedResources(
        llm = null,
        dispatcher = null,
        sessionStore = store,
        projectRoot = root,
        thinkingConfigRef = Ref.unsafe[IO, ThinkingConfig](ThinkingConfig()),
        rateLimiter = rate,
        fileChangeTracker = null,
        contextWindow = 100000,
        agentLibrary = null,
        taskStore = FileTaskStore,
        historyArchiver = null,
        fileLockManager = null,
        sessionModelOverrides = Ref.unsafe[IO, Map[String, ModelCandidate]](Map.empty),
        providerRegistry = null,
        healthMonitor = null,
        actorSystem = null,
        voiceMutedRef = Ref.unsafe[IO, Boolean](false)
      )
      sessions = GatewaySessionStore.unsafeCreate()
      auth <- sessions.create("fixture-owner", "local-ticket", "fixture")
      mcp <- nebflow.core.mcp.McpManager.create
      staticRoutes = HttpRoutes.of[IO] { case req @ GET -> path =>
        val rel = path.segments.map(_.encoded).mkString("/")
        val file = (wtRoot / os.RelPath(rel)).toNIO
        if java.nio.file.Files.isRegularFile(file) then
          StaticFile.fromPath(fs2.io.file.Path.fromNioPath(file), Some(req)).getOrElseF(NotFound())
        else NotFound()
      }
      runner = EmberServerBuilder
        .default[IO]
        .withHost(ipv4"127.0.0.1")
        .withPort(port"0")
        .withHttpWebSocketApp { wsb =>
          val wsRoutes = new WebSocketRoutes(
            wsb = wsb,
            sessionService = new nebflow.service.SessionService(store),
            agentService = null,
            configService = nebflow.service.ConfigService,
            configRef =
              Ref.unsafe[IO, NebflowServiceConfig](NebflowServiceConfig(llm = ServiceLlmConfig(providers = Map.empty))),
            rateLimiter = rate,
            tokenRef = Ref.unsafe[IO, String]("fixture"),
            sessions = sessions,
            fileChangeTracker = null,
            sessionStore = store,
            wsHub = new WsHub,
            sharedResources = resources,
            mcpManager = mcp,
            cuWindowSource = LiveCuWindowSource
          )
          import cats.syntax.semigroupk.*
          Router("/" -> (wsRoutes.routes <+> staticRoutes)).orNotFound
        }
        .build
      _ <- runner.use { server =>
        IO.blocking {
          winA = spawnTestWindow("STAND-CU-A6-TEST-A", "#0055AA", "WINDOW A LIVE", topMost = false)
          Thread.sleep(1800L)

          val port = server.address.getPort.toString
          val script =
            s"""import { createRequire } from 'node:module';
               |const require = createRequire('${wtRoot.toString.replace("\\", "/")}/package.json');
               |const { chromium } = require('playwright');
               |import { writeFileSync, existsSync } from 'node:fs';
               |import assert from 'node:assert/strict';
               |const port = '${port}';
               |const cookieName = '${GatewaySessionStore.CookieName}';
               |const cookieVal = '${auth.sessionId}';
               |const evDir = '${evidenceDir.toString.replace("\\", "/")}';
               |const browser = await chromium.launch({ headless: true });
               |const ctx = await browser.newContext({ viewport: { width: 1440, height: 900 } });
               |await ctx.addCookies([{ name: cookieName, value: cookieVal, domain: '127.0.0.1', path: '/' }]);
               |const page = await ctx.newPage();
               |page.on('console', m => console.log('PAGE:', m.text()));
               |page.on('pageerror', e => console.log('PAGEERR:', e.message));
               |await page.goto('http://127.0.0.1:' + port + '/tests/fixtures/main-stream-render/harness.html');
               |await page.waitForFunction(() => window.__ready);
               |console.log('HARNESS_READY');
               |await page.evaluate(async () => {
               |  for (const href of ['/src/main/resources/web/css/sapphire.css', '/src/main/resources/web/css/ui-kit.css', '/src/main/resources/web/css/split.css']) {
               |    const l = document.createElement('link'); l.rel = 'stylesheet'; l.href = href; document.head.append(l);
               |  }
               |  const ls = document.createElement('script'); ls.src = '/src/main/resources/web/vendor/lucide.min.js'; document.head.append(ls);
               |  await new Promise(r => setTimeout(r, 400));
               |  const { connect, onMessage, sendWs } = await import('/src/main/resources/web/js/ws.js');
               |  const { initLiveSessions, openLiveSessionsPanel } = await import('/src/main/resources/web/js/main/liveSessions.js');
               |  initLiveSessions();
               |  window.__cuReady = false;
               |  onMessage('cuListWindowsResult', m => console.log('CU_LIST_RES:', JSON.stringify({ supported: m.supported, err: m.error, count: m.windows?.length, titles: (m.windows||[]).map(w=>w.title).slice(0,5) })));
               |  onMessage('cuSelectTargetResult', m => console.log('CU_SELECT_RES:', JSON.stringify(m)));
               |  onMessage('cuWatchTicketResult', async (msg) => {
               |    console.log('CU_TICKET_RES:', JSON.stringify({ err: msg.error, hasTicket: !!msg.ticket }));
               |    if (!msg.ticket) return;
               |    const pane = document.createElement('div');
               |    pane.id = 'a6-real-pane';
               |    pane.style.cssText = 'position:fixed;inset:0;z-index:950;background:var(--color-bg,#fff);';
               |    document.body.append(pane);
               |    const cuWatch = (await import('/src/main/resources/web/js/viewers/cuWatch.js')).default;
               |    cuWatch.render(pane, { itemType: 'cu-watch', ticket: msg.ticket, title: 'STAND-CU-A6-TEST-A' });
               |    window.__cuReady = true;
               |  });
               |  connect();
               |  await new Promise(r => setTimeout(r, 400));
               |  openLiveSessionsPanel({ preferCuPicker: true });
               |});
               |await page.waitForSelector('#live-sessions-sheet:not([hidden]) .cu-win-watch-btn');
               |console.log('CU_WIN_LIST_READY');
               |const idx = await page.evaluate(() => {
               |  const rows = [...document.querySelectorAll('#live-sessions-sheet .live-session-row')];
               |  for (const r of rows) {
               |    const t = r.querySelector('.live-session-title')?.textContent || '';
               |    const btn = r.querySelector('.cu-win-watch-btn');
               |    if (t.includes('STAND-CU-A6-TEST-A') && btn) { btn.click(); return true; }
               |  }
               |  return false;
               |});
               |console.log('CU_WIN_CLICKED=' + idx);
               |assert.equal(idx, true, 'must find STAND-CU-A6-TEST-A in cuListWindows');
               |await page.waitForFunction(() => {
               |  const img = document.querySelector('#a6-real-pane img.cu-watch-image');
               |  return img && img.src && img.src.startsWith('data:image/jpeg;base64,') && img.naturalWidth > 100;
               |}, { timeout: 15000 });
               |await page.screenshot({ path: evDir + '/a6-real-1-window-a-live.png' });
               |const frame1 = await page.evaluate(() => document.querySelector('#a6-real-pane img.cu-watch-image').src);
               |writeFileSync(evDir + '/a6-real-1b-window-a-frame.jpg', Buffer.from(frame1.split(',')[1], 'base64'));
               |console.log('STEP1_LIVE_A_OK');
               |// Wait for external signal file for Step 2 (B occluding A)
               |while (!existsSync(evDir + '/_step2_occlude.flag')) await new Promise(r => setTimeout(r, 150));
               |await new Promise(r => setTimeout(r, 1200));
               |await page.screenshot({ path: evDir + '/a6-real-3-canvas-still-a-occluded.png' });
               |const frame2 = await page.evaluate(() => document.querySelector('#a6-real-pane img.cu-watch-image').src);
               |writeFileSync(evDir + '/a6-real-3b-canvas-frame-occluded.jpg', Buffer.from(frame2.split(',')[1], 'base64'));
               |console.log('STEP2_OCCLUDED_OK');
               |while (!existsSync(evDir + '/_step3_close_a.flag')) await new Promise(r => setTimeout(r, 150));
               |await page.waitForSelector('#a6-real-pane .cu-window-closed:not([hidden])', { timeout: 10000 });
               |await page.screenshot({ path: evDir + '/a6-real-4-window-a-closed-last-frame.png' });
               |const closedText = await page.evaluate(() => document.querySelector('#a6-real-pane .cu-closed-badge')?.textContent || '');
               |assert(closedText.includes('非直播'), 'must show non-live closed badge');
               |console.log('STEP3_CLOSED_OK');
               |await browser.close();
               |""".stripMargin

          val scriptFile = root / "a6-driver.mjs"
          os.write(scriptFile, script)
          val proc = new ProcessBuilder("node", scriptFile.toString)
            .directory(wtRoot.toIO)
            .redirectErrorStream(true)
            .start()
          val outBuf = new StringBuilder
          val reader =
            new java.io.BufferedReader(new java.io.InputStreamReader(proc.getInputStream, StandardCharsets.UTF_8))

          def waitForMarker(marker: String): Unit =
            val deadline = System.currentTimeMillis() + 30000L
            while !outBuf.toString.contains(marker) && System.currentTimeMillis() < deadline do
              while reader.ready() do
                val l = reader.readLine()
                if l != null then outBuf.append(l).append('\n')
              Thread.sleep(100L)
            assert(outBuf.toString.contains(marker), s"Timed out waiting for $marker. Output:\n$outBuf")

          waitForMarker("STEP1_LIVE_A_OK")

          // Step 2: Launch Window B completely occluding Window A
          winB = spawnTestWindow("STAND-CU-A6-TEST-B", "#DD4400", "WINDOW B OCCLUDING", topMost = true)
          Thread.sleep(1800L)
          captureOsScreenRegion(evidenceDir / "a6-real-2-os-screen-b-occluding-a.png")
          os.write.over(evidenceDir / "_step2_occlude.flag", "1")
          waitForMarker("STEP2_OCCLUDED_OK")

          // Step 3: Kill Window A and open same-titled Window A2
          winA.destroyForcibly()
          winA2 = spawnTestWindow("STAND-CU-A6-TEST-A", "#008844", "WINDOW A2 NEW", topMost = false)
          Thread.sleep(800L)
          os.write.over(evidenceDir / "_step3_close_a.flag", "1")
          waitForMarker("STEP3_CLOSED_OK")

          assertEquals(proc.waitFor(), 0, s"Playwright A6 driver failed:\n$outBuf")

          // Programmatic pixel check: occluded Canvas frame must be predominantly blue (Window A), NOT orange/red (Window B)
          val img = javax.imageio.ImageIO.read((evidenceDir / "a6-real-3b-canvas-frame-occluded.jpg").toIO)
          val cx = img.getWidth / 2
          val cy = img.getHeight / 4
          val rgb = img.getRGB(cx, cy)
          val r = (rgb >> 16) & 0xff
          val g = (rgb >> 8) & 0xff
          val b = rgb & 0xff
          assert(
            b > r + 40,
            s"Expected Window A blue pixel (b > r + 40) at ($cx,$cy), got RGB=($r,$g,$b) — possible Window B leak!"
          )
        }.timeout(90.seconds)
      }
    yield ()).guarantee(IO {
      if winA != null then scala.util.Try(winA.destroyForcibly())
      if winB != null then scala.util.Try(winB.destroyForcibly())
      if winA2 != null then scala.util.Try(winA2.destroyForcibly())
      scala.util.Try(os.remove(evidenceDir / "_step2_occlude.flag"))
      scala.util.Try(os.remove(evidenceDir / "_step3_close_a.flag"))
      PathUtil.setDataRoot(previous)
      OwnerIdentity.resetCache()
      os.remove.all(root)
    })
  }

end CuWatchRealWindowsA6Spec
