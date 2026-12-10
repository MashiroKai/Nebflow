import { chromium } from 'playwright';
import { createServer } from 'node:http';
import { readFile, mkdir } from 'node:fs/promises';
import { resolve, extname } from 'node:path';
import assert from 'node:assert/strict';

const root = resolve(import.meta.dirname, '..');
const evidenceDir = resolve(root, '../../tmp/cu-m2-windows-readonly-watch-20261210/evidence');
await mkdir(evidenceDir, { recursive: true });

const server = createServer(async (req, res) => {
  try {
    const reqPath = new URL(req.url, 'http://local').pathname;
    const name = resolve(root, '.' + reqPath);
    if (!name.startsWith(root)) throw Error('path');
    const type = {
      '.js': 'text/javascript; charset=utf-8',
      '.html': 'text/html; charset=utf-8',
      '.css': 'text/css; charset=utf-8',
      '.svg': 'image/svg+xml',
      '.png': 'image/png',
    }[extname(name)] || 'application/octet-stream';
    const data = await readFile(name);
    res.writeHead(200, { 'Content-Type': type });
    res.end(data);
  } catch {
    res.writeHead(404);
    res.end();
  }
});

await new Promise(r => server.listen(0, '127.0.0.1', r));
const port = server.address().port;

let browser;
try {
  browser = await chromium.launch({ headless: true });

  const viewports = [
    ['desktop-light', { width: 1440, height: 900 }, false, 'light'],
    ['desktop-dark', { width: 1440, height: 900 }, false, 'dark'],
    ['mobile-light', { width: 390, height: 844 }, true, 'light'],
  ];

  for (const [label, viewport, hasTouch, theme] of viewports) {
    const page = await browser.newPage({ viewport, hasTouch });
    await page.goto(`http://127.0.0.1:${port}/tests/fixtures/main-stream-render/harness.html`);
    await page.waitForFunction(() => window.__ready);

    // Load production CSS + lucide + set theme + mock WebSocket for cu-watch
    await page.evaluate(async t => {
      document.documentElement.dataset.theme = t;
      document.body.style.background = t === 'dark' ? '#111214' : '#f7f7f8';
      for (const href of ['/src/main/resources/web/css/sapphire.css', '/src/main/resources/web/css/ui-kit.css', '/src/main/resources/web/css/split.css']) {
        const css = document.createElement('link');
        css.rel = 'stylesheet';
        css.href = href;
        document.head.append(css);
        await new Promise(r => { css.onload = r; css.onerror = r; setTimeout(r, 300); });
      }
      const lucideScript = document.createElement('script');
      lucideScript.src = '/src/main/resources/web/vendor/lucide.min.js';
      document.head.append(lucideScript);
      await new Promise(r => { lucideScript.onload = r; lucideScript.onerror = r; setTimeout(r, 500); });

      window.__wsSent = [];
      window.WebSocket = class {
        static OPEN = 1;
        readyState = 1;
        constructor(url) {
          this.url = url;
          window.__mainWs = this;
          queueMicrotask(() => this.onopen?.());
        }
        send(raw) {
          const msg = JSON.parse(raw);
          window.__wsSent.push(msg);
          if (msg.type === 'liveSessions') {
            queueMicrotask(() => this.onmessage?.({ data: JSON.stringify({
              type: 'liveSessionsResult',
              sessions: [
                {
                  stableId: 'bu:sess-1:local:b1:tab-1@1',
                  kind: 'bu',
                  taskSessionId: 'sess-1',
                  deviceId: 'local',
                  targetKey: 'b1:tab-1',
                  generation: 1,
                  agentName: 'BrowserAgent',
                  title: 'Test Page A',
                  connection: 'live',
                  controller: 'agent',
                  canObserve: true,
                  canTakeover: false,
                },
                {
                  stableId: 'cu:local:local:hwnd:100:pid:200:start:300@2',
                  kind: 'cu',
                  taskSessionId: 'local',
                  deviceId: 'local',
                  targetKey: 'hwnd:100:pid:200:start:300',
                  generation: 2,
                  agentName: 'LocalWindow',
                  title: 'STAND-CU-A6-TEST-A',
                  connection: 'live',
                  controller: 'agent',
                  canObserve: true,
                  canTakeover: false,
                },
              ],
              capabilities: {
                bu: { observe: true, takeover: true },
                cu: { observe: true, takeover: false, platform: 'windows' },
              },
            }) }));
          } else if (msg.type === 'cuListWindows') {
            queueMicrotask(() => this.onmessage?.({ data: JSON.stringify({
              type: 'cuListWindowsResult',
              deviceId: 'local',
              platform: 'windows',
              supported: true,
              windows: [
                {
                  targetKey: 'hwnd:100:pid:200:start:300',
                  app: 'powershell',
                  title: 'STAND-CU-A6-TEST-A',
                  hwnd: 256,
                  pid: 200,
                  processStartTimeMs: 300,
                  rect: { x: 100, y: 100, w: 640, h: 480 },
                },
              ],
            }) }));
          }
        }
        close() {}
      };
      const { connect } = await import('/src/main/resources/web/js/ws.js');
      connect();

      const { initLiveSessions, openLiveSessionsPanel } = await import('/src/main/resources/web/js/main/liveSessions.js');
      initLiveSessions();
      openLiveSessionsPanel({ preferCuPicker: true });
    }, theme);

    await page.waitForSelector('#live-sessions-sheet:not([hidden]) .live-session-row');

    // Verify computer/monitor icon is used and NO eye icon is present
    const iconCheck = await page.evaluate(() => {
      const sheet = document.querySelector('#live-sessions-sheet');
      const btns = [...sheet.querySelectorAll('.bg-watch-btn')];
      const allMonitor = btns.length >= 2 && btns.every(b => b.getAttribute('data-nf-ic') === 'monitor' && (b.querySelector('svg') || b.querySelector('[data-lucide="monitor"]')));
      const anyEye = !!sheet.querySelector('[data-lucide="eye"], [data-nf-ic="eye"]');
      const anyTakeover = !!sheet.querySelector('.takeover-finish, [data-cu-takeover]');
      const overflow = document.documentElement.scrollWidth > window.innerWidth;
      return { count: btns.length, allMonitor, anyEye, anyTakeover, overflow };
    });
    assert.equal(iconCheck.allMonitor, true, `${label}: all watch buttons must use monitor icon`);
    assert.equal(iconCheck.anyEye, false, `${label}: must NOT use eye icon`);
    assert.equal(iconCheck.anyTakeover, false, `${label}: must NOT expose CU takeover`);
    assert.equal(iconCheck.overflow, false, `${label}: zero horizontal overflow`);

    await page.screenshot({ path: resolve(evidenceDir, `ux-live-sessions-${label}.png`) });

    // Now test cu-watch viewer (live -> closed state)
    await page.evaluate(async () => {
      document.querySelector('#live-sessions-sheet').hidden = true;
      window.WebSocket = class {
        static OPEN = 1;
        readyState = 1;
        constructor() {
          window.__cuSocket = this;
          queueMicrotask(() => this.onopen?.());
        }
        send() {}
        close() {}
      };
      const pane = document.createElement('div');
      pane.id = 'cu-watch-test-pane';
      pane.style.cssText = 'position:fixed;inset:0;z-index:800;background:var(--color-bg, #fff);';
      document.body.append(pane);
      const cuWatch = (await import('/src/main/resources/web/js/viewers/cuWatch.js')).default;
      cuWatch.render(pane, { itemType: 'cu-watch', ticket: 't-1', title: 'STAND-CU-A6-TEST-A' });
      window.__cuSocket.onmessage({ data: JSON.stringify({ type: 'status', ready: true, kind: 'cu', readonly: true }) });
      // 1x1 PNG/JPEG dummy frame
      window.__cuSocket.onmessage({
        data: JSON.stringify({
          type: 'frame',
          data: 'iVBORw0KGgoAAAANSUhEUgAAAAoAAAAKCAYAAACNMs+9AAAAFUlEQVR42mNk+M9Qz0AEYBxVSF+FAAhKDveksOjmAAAAAElFTkSuQmCC',
          metadata: { width: 640, height: 480, timestampMs: 1000, generation: 1 },
        }),
      });
    });

    const liveViewerCheck = await page.evaluate(() => {
      const pane = document.querySelector('#cu-watch-test-pane');
      const inputs = pane.querySelectorAll('input, textarea, .takeover-finish, .takeover-keyboard, .takeover-pan, .takeover-select');
      const bannerText = pane.querySelector('.cu-banner-text')?.textContent || '';
      const overflow = document.documentElement.scrollWidth > window.innerWidth;
      return { inputCount: inputs.length, bannerText, overflow };
    });
    assert.equal(liveViewerCheck.inputCount, 0, `${label}: zero input/takeover controls in cu-watch`);
    assert(liveViewerCheck.bannerText.includes('只读观察'), `${label}: banner must state readonly`);
    assert.equal(liveViewerCheck.overflow, false, `${label}: zero horizontal overflow in cu-watch`);

    await page.screenshot({ path: resolve(evidenceDir, `ux-cu-watch-live-${label}.png`) });

    // Trigger target_closed
    await page.evaluate(() => {
      window.__cuSocket.onmessage({
        data: JSON.stringify({ type: 'status', state: 'target_closed', reasonCode: 'TARGET_GONE', lastFrameAvailable: true }),
      });
    });

    const closedCheck = await page.evaluate(() => {
      const pane = document.querySelector('#cu-watch-test-pane');
      const overlay = pane.querySelector('.cu-window-closed');
      const dupCloseBtn = pane.querySelector('.bu-window-closed-btn');
      const reselectBtn = pane.querySelector('.cu-reselect-btn');
      const lockedImg = pane.querySelector('img.cu-last-frame-locked');
      const badge = pane.querySelector('.cu-closed-badge')?.textContent || '';
      return {
        overlayVisible: overlay && !overlay.hidden,
        hasDupCloseBtn: !!dupCloseBtn,
        hasReselectBtn: !!reselectBtn,
        hasLockedImg: !!lockedImg,
        badge,
      };
    });
    assert.equal(closedCheck.overlayVisible, true, `${label}: closed overlay visible`);
    assert.equal(closedCheck.hasDupCloseBtn, false, `${label}: zero duplicate close button`);
    assert.equal(closedCheck.hasReselectBtn, true, `${label}: unique reselect button present`);
    assert.equal(closedCheck.hasLockedImg, true, `${label}: last frame grayscale-locked`);
    assert(closedCheck.badge.includes('非直播'), `${label}: badge clearly states non-live`);

    await page.screenshot({ path: resolve(evidenceDir, `ux-cu-watch-closed-${label}.png`) });
    await page.close();
  }

  console.log('Playwright CU M2 UX dual-viewport light/dark regression: ALL PASS');
} finally {
  if (browser) await browser.close();
  server.close();
}
