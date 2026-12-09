#!/usr/bin/env node
// Real browser + stateful WebSocket stub: verifies Canvas Ask disconnect/unverified
// card layout, zero horizontal overflow, bounding-box containment, and button contrast
// across desktop & mobile (390px) in both dark & light themes.
import { chromium } from 'playwright';
import { createServer } from 'node:http';
import { mkdirSync, readFileSync } from 'node:fs';
import { extname, join, resolve } from 'node:path';
import { createHash } from 'node:crypto';
import { fileURLToPath } from 'node:url';
import assert from 'node:assert/strict';
import { installTicketMock } from './nf-ticket-mock.mjs';

const root = resolve(
  process.env.ASK_WEB_ROOT
    || resolve(fileURLToPath(new URL('..', import.meta.url)), 'src/main/resources/web'),
);
const shotsDir = process.env.ASK_DISCONNECT_SHOTS || '';
if (shotsDir) mkdirSync(shotsDir, { recursive: true });

const mime = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.json': 'application/json',
  '.png': 'image/png',
  '.woff2': 'font/woff2',
};

const server = createServer((req, res) => {
  let p = decodeURIComponent(new URL(req.url, 'http://localhost').pathname);
  if (p === '/') p = '/index.html';
  const f = join(root, p);
  try {
    const body = readFileSync(f);
    res.writeHead(200, { 'Content-Type': mime[extname(f)] || 'application/octet-stream' });
    res.end(body);
  } catch {
    res.writeHead(404);
    res.end();
  }
});

await new Promise((ok) => server.listen(0, '127.0.0.1', ok));
const baseUrl = `http://127.0.0.1:${server.address().port}/index.html`;

const scenarios = [
  { name: 'desktop-dark', viewport: { width: 1280, height: 800 }, mobile: false, theme: 'dark' },
  { name: 'desktop-light', viewport: { width: 1280, height: 800 }, mobile: false, theme: 'light' },
  { name: 'mobile-dark', viewport: { width: 390, height: 844 }, mobile: true, theme: 'dark' },
  { name: 'mobile-light', viewport: { width: 390, height: 844 }, mobile: true, theme: 'light' },
];

let browser;
let failed = 0;

try {
  browser = await chromium.launch();

  for (const sc of scenarios) {
    const ctx = await browser.newContext({
      viewport: sc.viewport,
      colorScheme: sc.theme,
      hasTouch: sc.mobile,
      isMobile: sc.mobile,
      deviceScaleFactor: sc.mobile ? 2 : 1,
      locale: 'zh-CN',
    });
    const page = await ctx.newPage();
    await page.clock.install();

    const events = [];
    let sock = null;
    const wake = [];
    const record = (e) => {
      events.push(e);
      for (const f of wake.splice(0)) f();
    };
    const waitEvent = async (pred) => {
      for (;;) {
        const e = events.find(pred);
        if (e) return e;
        await new Promise((ok, no) => {
          const t = setTimeout(() => no(Error('WS event timeout')), 10000);
          wake.push(() => { clearTimeout(t); ok(); });
        });
      }
    };

    await page.addInitScript((theme) => {
      localStorage.setItem('nebflow_token', 't');
      localStorage.setItem('neblink_token', 't');
      localStorage.setItem('nebflow_locale', 'zh-CN');
      localStorage.setItem('nebflow_theme', theme);
      localStorage.setItem('nebflow_canvas_tabs', JSON.stringify({ v: 2, tabs: [] }));
      localStorage.setItem('stand_sw', '0');
    }, sc.theme);

    await page.route('**/api/**', (r) => r.fulfill({ json: {} }));
    await installTicketMock(page);
    await page.routeWebSocket(/\/ws/, (s) => {
      sock = s;
      record({ type: 'connected' });
      s.onMessage((raw) => {
        let m;
        try { m = JSON.parse(raw); } catch { return; }
        record(m);
        if (m.type === 'askOpen') {
          const f = m.file.absPath;
          const id = 'ask-' + createHash('sha256').update(f).digest('hex').slice(0, 8);
          s.send(JSON.stringify({
            type: 'askState',
            sessionId: id,
            file: f,
            fileName: m.file.name,
            messages: [],
          }));
        }
        if (m.type === 'getHistory') {
          s.send(JSON.stringify({
            type: 'historyPage',
            sessionId: m.sessionId,
            messages: [],
            hasMore: false,
            offset: 0,
          }));
        }
      });
      s.send(JSON.stringify({
        type: 'configData',
        configured: true,
        onboarding: 'done',
        models: [],
        defaults: {},
      }));
      s.send(JSON.stringify({
        type: 'sessionList',
        sessions: [{ id: 'sess-1', agentName: 'Stand', title: 'T' }],
        activeId: 'sess-1',
        folders: [],
      }));
    });

    await page.goto(baseUrl);
    await page.waitForSelector('#activity-bar', { state: 'attached' });
    await page.evaluate((theme) => {
      document.documentElement.setAttribute('data-theme', theme);
    }, sc.theme);
    if (sc.mobile) {
      await page.waitForFunction(() => document.body.classList.contains('mobile-layer'), null, { timeout: 10000 });
    }

    const file = '/tmp/ask-disconnect-ui/report.md';
    await page.evaluate((f) => {
      window.dispatchEvent(new CustomEvent('workspace-open-item', {
        detail: {
          id: 'file:' + f,
          itemType: 'markdown',
          title: 'report.md',
          content: '# Stand 自动任务现状盘点\n\n测试文档正文内容。',
          absPath: f,
          pinned: true,
        },
      }));
    }, file);
    await page.locator('.canvas-tab-pane[data-tab-id^="file:"]').first().waitFor({ state: 'visible' });
    await page.click('.ask-fab');
    await waitEvent((e) => e.type === 'askOpen');

    await page.fill('.ask-dock textarea', 'Cron表达式是什么');
    await page.locator('.ask-dock .ask-send').click({ timeout: 8000 });
    const q = await waitEvent((e) => e.type === 'askQuestion');
    sock.send(JSON.stringify({ type: 'textDelta', sessionId: q.sessionId, delta: '正在思考…' }));
    await page.waitForFunction(() => /生成中/.test(document.querySelector('.ask-dock .ask-state-line')?.innerText || ''));

    // Disconnect while in-flight and advance clock so elapsed seconds render clearly.
    sock.close();
    await page.waitForFunction(async () => {
      const m = await import('/js/state.js');
      return m.default.connected === false;
    });
    await page.clock.runFor(43000);
    await page.waitForFunction(() => {
      const line = document.querySelector('.ask-dock .ask-state-line');
      return line && !line.hidden && /是否已执行还不知道/.test(line.innerText);
    });

    const metrics = await page.evaluate(() => {
      const dock = document.querySelector('.ask-dock');
      const line = dock.querySelector('.ask-state-line');
      const dockRect = dock.getBoundingClientRect();
      const lineRect = line.getBoundingClientRect();
      const children = [
        '.ask-state-head',
        '.ask-state-dot',
        '.ask-state-text',
        '.ask-state-next',
        '.ask-state-foot',
        '.ask-state-diag',
        '.ask-state-retry',
      ].map((sel) => {
        const el = line.querySelector(sel);
        if (!el || el.hidden) return null;
        const r = el.getBoundingClientRect();
        return {
          sel,
          left: r.left,
          right: r.right,
          width: r.width,
          height: r.height,
          scrollWidth: el.scrollWidth,
          clientWidth: el.clientWidth,
        };
      }).filter(Boolean);

      const retry = line.querySelector('.ask-state-retry');
      const textEl = line.querySelector('.ask-state-text');
      const lineCs = getComputedStyle(line);
      const retryCs = getComputedStyle(retry);
      const textCs = getComputedStyle(textEl);

      return {
        docOverflowX: Math.max(0, document.documentElement.scrollWidth - window.innerWidth),
        dockOverflowX: Math.max(0, dock.scrollWidth - dock.clientWidth),
        lineOverflowX: Math.max(0, line.scrollWidth - line.clientWidth),
        isCard: line.classList.contains('is-card'),
        isWarn: line.classList.contains('is-warn'),
        retryText: retry.textContent.trim(),
        dockRect: { left: dockRect.left, right: dockRect.right, width: dockRect.width },
        lineRect: { left: lineRect.left, right: lineRect.right, width: lineRect.width, height: lineRect.height },
        children,
        colors: {
          lineBg: lineCs.backgroundColor,
          textColor: textCs.color,
          retryBg: retryCs.backgroundColor,
          retryColor: retryCs.color,
        },
      };
    });

    try {
      assert.equal(metrics.isCard, true, `${sc.name}: expected .is-card`);
      assert.equal(metrics.isWarn, true, `${sc.name}: expected .is-warn`);
      assert.equal(metrics.retryText, '重新核对', `${sc.name}: retry button text`);
      assert.ok(metrics.docOverflowX <= 1, `${sc.name}: docOverflowX=${metrics.docOverflowX}`);
      assert.ok(metrics.dockOverflowX <= 1, `${sc.name}: dockOverflowX=${metrics.dockOverflowX}`);
      assert.ok(metrics.lineOverflowX <= 1, `${sc.name}: lineOverflowX=${metrics.lineOverflowX}`);
      assert.ok(
        metrics.lineRect.left >= metrics.dockRect.left - 1,
        `${sc.name}: lineRect.left (${metrics.lineRect.left}) < dockRect.left (${metrics.dockRect.left})`,
      );
      assert.ok(
        metrics.lineRect.right <= metrics.dockRect.right + 1,
        `${sc.name}: lineRect.right (${metrics.lineRect.right}) > dockRect.right (${metrics.dockRect.right})`,
      );
      for (const c of metrics.children) {
        assert.ok(
          c.left >= metrics.lineRect.left - 1 && c.right <= metrics.lineRect.right + 1,
          `${sc.name}: child ${c.sel} [${c.left}, ${c.right}] outside line [${metrics.lineRect.left}, ${metrics.lineRect.right}]`,
        );
      }
      assert.notEqual(metrics.colors.retryBg, metrics.colors.retryColor, `${sc.name}: retry button bg/fg identical`);
      assert.notEqual(metrics.colors.lineBg, metrics.colors.textColor, `${sc.name}: card bg/fg identical`);

      if (shotsDir) {
        await page.screenshot({ path: join(shotsDir, `${sc.name}-disconnect.png`) });
      }
      console.log(`PASS ${sc.name} (lineW=${Math.round(metrics.lineRect.width)}/${Math.round(metrics.dockRect.width)}, overflowX=${metrics.lineOverflowX})`);
    } catch (err) {
      failed++;
      console.error(`FAIL ${sc.name}: ${err.message}`);
    }

    await ctx.close();
  }
} finally {
  if (browser) await browser.close();
  server.close();
}

process.exit(failed ? 1 : 0);
