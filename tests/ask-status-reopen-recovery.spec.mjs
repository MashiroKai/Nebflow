#!/usr/bin/env node
// Zero-port static harness: tests Canvas Ask status reopen (running / completed / failed / cancelled),
// disconnect/reconnect reconciliation, and captures desktop + mobile light/dark screenshots.
import { chromium } from 'playwright';
import { createServer } from 'node:http';
import { mkdirSync, readFileSync } from 'node:fs';
import { extname, join, resolve } from 'node:path';
import { createHash } from 'node:crypto';
import { fileURLToPath } from 'node:url';
import assert from 'node:assert/strict';
import { installTicketMock } from './nf-ticket-mock.mjs';

const root = resolve(fileURLToPath(new URL('..', import.meta.url)), 'src/main/resources/web');
const mime = {
  '.html': 'text/html',
  '.js': 'text/javascript',
  '.css': 'text/css',
  '.svg': 'image/svg+xml',
  '.json': 'application/json',
  '.png': 'image/png',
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
const shotsDir = process.env.ASK_SHOTS || 'D:/stand-tmp/stand-canvas-ask-status-20261204';
mkdirSync(shotsDir, { recursive: true });

function sidFor(absPath) {
  return 'ask-' + createHash('sha256').update(absPath).digest('hex').slice(0, 8);
}

let browser;
let failed = 0;

async function test(name, fn) {
  try {
    await fn();
    console.log('PASS ' + name);
  } catch (e) {
    failed++;
    console.error('FAIL ' + name + ': ' + (e?.stack || e?.message || e));
  }
}

async function setupContext({ width, height, mobile, colorScheme }) {
  const context = await browser.newContext({
    viewport: { width, height },
    hasTouch: !!mobile,
    isMobile: !!mobile,
    colorScheme,
  });
  const page = await context.newPage();
  await page.clock.install();
  await page.addInitScript((theme) => {
    localStorage.setItem('nebflow_token', 't');
    localStorage.setItem('neblink_token', 't');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('nebflow_canvas_tabs', JSON.stringify({ v: 2, tabs: [] }));
    document.addEventListener('DOMContentLoaded', () => {
      document.documentElement.setAttribute('data-theme', theme);
    });
  }, colorScheme);
  await page.route('**/api/**', (r) => r.fulfill({ json: {} }));
  await installTicketMock(page);
  return { context, page };
}

async function openFileAndDock(page, file, waitEvent) {
  await page.evaluate(
    (f) =>
      window.dispatchEvent(
        new CustomEvent('workspace-open-item', {
          detail: {
            id: 'file:' + f,
            itemType: 'markdown',
            title: f.split('/').pop(),
            content: '# ' + f,
            absPath: f,
            pinned: true,
          },
        }),
      ),
    file,
  );
  await page.locator(`.canvas-tab-pane[data-tab-id="file:${file}"]`).waitFor({ state: 'visible' });
  await page.click('.ask-fab');
  await waitEvent((e) => e.type === 'askOpen' && e.file?.absPath === file);
}

try {
  browser = await chromium.launch();

  // ── 1. Desktop light + dark: running / completed / failed / cancelled / reconnect ──
  {
    const { context, page } = await setupContext({
      width: 1280,
      height: 800,
      mobile: false,
      colorScheme: 'light',
    });

    const events = [];
    const wake = [];
    let sock = null;
    const statusBySid = new Map();
    const msgsBySid = new Map();

    const record = (e) => {
      events.push(e);
      for (const f of wake.splice(0)) f();
    };
    async function waitEvent(pred, timeoutMs = 10000) {
      for (;;) {
        const e = events.find(pred);
        if (e) return e;
        await new Promise((ok, no) => {
          const t = setTimeout(() => no(Error('WS event timeout')), timeoutMs);
          wake.push(() => {
            clearTimeout(t);
            ok();
          });
        });
      }
    }

    await page.routeWebSocket(/\/ws/, (s) => {
      sock = s;
      record({ type: 'connected' });
      s.onMessage((raw) => {
        let m;
        try {
          m = JSON.parse(raw);
        } catch {
          return;
        }
        record(m);
        if (m.type === 'askOpen') {
          const f = m.file.absPath;
          const sid = sidFor(f);
          const askStatus = statusBySid.get(sid) || {
            type: 'askStatus',
            sessionId: sid,
            exists: true,
            status: 'idle',
            running: false,
          };
          s.send(
            JSON.stringify({
              type: 'askState',
              requestId: m.requestId,
              sessionId: sid,
              file: f,
              fileName: m.file.name,
              messages: msgsBySid.get(sid) || [],
              askStatus,
            }),
          );
        } else if (m.type === 'askStatusGet') {
          const st = statusBySid.get(m.sessionId) || {
            type: 'askStatus',
            sessionId: m.sessionId,
            exists: true,
            status: 'idle',
            running: false,
          };
          s.send(JSON.stringify({ ...st, requestId: m.requestId }));
        } else if (m.type === 'getHistory') {
          s.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0 }));
        }
      });
      s.send(JSON.stringify({ type: 'configData', configured: true, onboarding: 'done', models: [], defaults: {} }));
      s.send(
        JSON.stringify({
          type: 'sessionList',
          sessions: [{ id: 'sess-1', agentName: 'Stand', title: 'Main' }],
          activeId: 'sess-1',
          folders: [],
        }),
      );
    });

    await page.goto(baseUrl);
    await page.waitForSelector('#activity-bar', { state: 'attached' });
    await page.evaluate(() => document.documentElement.setAttribute('data-theme', 'light'));

    // Scenario A: Reopen while running
    const fRun = '/tmp/ask-status/running.md';
    const sidRun = sidFor(fRun);
    const now = Date.now();
    statusBySid.set(sidRun, {
      type: 'askStatus',
      sessionId: sidRun,
      exists: true,
      status: 'running',
      running: true,
      startedAt: now - 3000,
      lastActivityAt: now - 500,
      activity: 'Read',
      round: 2,
    });
    msgsBySid.set(sidRun, [{ role: 'user', text: 'Explain this file' }]);

    await openFileAndDock(page, fRun, waitEvent);
    await test('运行中重开：恢复运行态与工具活动 Read', async () => {
      await page.locator('.ask-dock .ask-state-line').waitFor({ state: 'visible' });
      const text = await page.locator('.ask-dock .ask-state-line').innerText();
      assert.match(text, /Read/);
      assert.equal(await page.locator('.ask-dock .ask-stop').isVisible(), true);
    });
    await page.screenshot({ path: join(shotsDir, 'desktop-light-running.png') });

    // Close dock and test Scenario B: Reopen after completed (sticky + resultPreview)
    await page.click('.ask-fab');
    const fDone = '/tmp/ask-status/completed.md';
    const sidDone = sidFor(fDone);
    statusBySid.set(sidDone, {
      type: 'askStatus',
      sessionId: sidDone,
      exists: true,
      status: 'completed',
      running: false,
      endedAt: Date.now() - 1000,
      resultPreview: 'Analysis finished cleanly',
    });
    msgsBySid.set(sidDone, [
      { role: 'user', text: 'Summarize doc' },
      { role: 'ai', text: 'Analysis finished cleanly' },
    ]);

    await openFileAndDock(page, fDone, waitEvent);
    await test('完成后重开：DONE 态状态行静默隐藏且零占位，转交栏/已转交缝行恒隐', async () => {
      const stateLine = page.locator('.ask-dock .ask-state-line');
      assert.equal(await stateLine.isVisible(), false);
      assert.equal(await stateLine.evaluate((el) => el.hidden && el.getBoundingClientRect().height === 0), true);
      assert.equal(await page.locator('.ask-dock [data-ask-bot-bar]').isVisible(), false);
      assert.equal(await page.locator('.ask-dock [data-ask-handoff]').isVisible(), false);
      await page.clock.fastForward(12000);
      assert.equal(await stateLine.isVisible(), false);
      // Typing a draft transitions from quiet DONE to DRAFT
      await page.fill('.ask-dock textarea', 'follow up');
      const draftText = await stateLine.innerText();
      assert.match(draftText, /待发送/);
      await page.fill('.ask-dock textarea', '');
    });
    await page.screenshot({ path: join(shotsDir, 'desktop-light-completed.png') });

    // Switch to dark theme for failed + cancelled screenshots
    await page.evaluate(() => document.documentElement.setAttribute('data-theme', 'dark'));

    // Scenario C: Reopen after failed with explicit reason
    await page.click('.ask-fab');
    const fFail = '/tmp/ask-status/failed.md';
    const sidFail = sidFor(fFail);
    statusBySid.set(sidFail, {
      type: 'askStatus',
      sessionId: sidFail,
      exists: true,
      status: 'failed',
      running: false,
      reason: 'Model rate limit exceeded',
      endedAt: Date.now() - 2000,
    });
    msgsBySid.set(sidFail, [{ role: 'user', text: 'Check API limits' }]);

    await openFileAndDock(page, fFail, waitEvent);
    await test('失败重开：展示失败状态与显式原因', async () => {
      const text = await page.locator('.ask-dock .ask-state-line').innerText();
      assert.match(text, /模型侧报错|限流|失败/);
      assert.equal(await page.locator('.ask-dock .ask-state-diag').isVisible(), true);
      assert.match(await page.locator('.ask-dock .ask-state-diag').innerText(), /Model rate limit exceeded/);
    });
    await page.screenshot({ path: join(shotsDir, 'desktop-dark-failed.png') });

    // Scenario D: Reopen after cancelled
    await page.click('.ask-fab');
    const fCancel = '/tmp/ask-status/cancelled.md';
    const sidCancel = sidFor(fCancel);
    statusBySid.set(sidCancel, {
      type: 'askStatus',
      sessionId: sidCancel,
      exists: true,
      status: 'cancelled',
      running: false,
      endedAt: Date.now() - 2000,
    });
    msgsBySid.set(sidCancel, [{ role: 'user', text: 'Long running task' }]);

    await openFileAndDock(page, fCancel, waitEvent);
    await test('取消重开：展示已中止且不误报失败', async () => {
      const text = await page.locator('.ask-dock .ask-state-line').innerText();
      assert.match(text, /已中止/);
      assert.doesNotMatch(text, /失败/);
      await page.clock.fastForward(12000);
      assert.match(await page.locator('.ask-dock .ask-state-line').innerText(), /已中止/);
    });
    await page.screenshot({ path: join(shotsDir, 'desktop-dark-cancelled.png') });

    // Scenario E: Disconnect & reconnect reconciliation
    await page.click('.ask-fab');
    const fReconn = '/tmp/ask-status/reconnect.md';
    const sidReconn = sidFor(fReconn);
    statusBySid.set(sidReconn, {
      type: 'askStatus',
      sessionId: sidReconn,
      exists: true,
      status: 'idle',
      running: false,
    });
    await openFileAndDock(page, fReconn, waitEvent);
    await page.fill('.ask-dock textarea', 'hello reconnect');
    await page.click('.ask-dock .ask-send');
    await waitEvent((e) => e.type === 'askQuestion');

    // Simulate backend completing while client is disconnected
    statusBySid.set(sidReconn, {
      type: 'askStatus',
      sessionId: sidReconn,
      exists: true,
      status: 'completed',
      running: false,
      endedAt: Date.now(),
      resultPreview: 'Reconciled after reconnect',
    });
    msgsBySid.set(sidReconn, [
      { role: 'user', text: 'hello reconnect' },
      { role: 'ai', text: 'Reconciled after reconnect' },
    ]);

    const prevStatusGets = events.filter((e) => e.type === 'askStatusGet').length;
    sock.close();
    await page.waitForFunction(async () => {
      const m = await import('/js/state.js');
      return m.default.connected === false;
    });
    await test('断线期间显示连接中断', async () => {
      const text = await page.locator('.ask-dock .ask-state-line').innerText();
      assert.match(text, /连接断了|连接中断/);
    });

    await page.clock.fastForward(40000);
    await page.waitForFunction(async () => {
      const m = await import('/js/state.js');
      return m.default.connected === true;
    });
    await waitEvent((e) => e.type === 'askStatusGet' && events.filter((x) => x.type === 'askStatusGet').length > prevStatusGets);
    await test('断线重连：自动拉取 askStatusGet 并对账为已完成（静默零占位），不重复提问', async () => {
      await page.waitForTimeout(100);
      const stateLine = page.locator('.ask-dock .ask-state-line');
      assert.equal(await stateLine.isVisible(), false);
      assert.equal(await stateLine.evaluate((el) => el.hidden && el.getBoundingClientRect().height === 0), true);
      assert.equal(events.filter((e) => e.type === 'askQuestion').length, 1);
    });

    await context.close();
  }

  // ── 2. Mobile light (running) + Mobile dark (failed) screenshots ──
  for (const cfg of [
    { theme: 'light', file: '/tmp/ask-status/m-run.md', shot: 'mobile-light-running.png', mode: 'running' },
    { theme: 'dark', file: '/tmp/ask-status/m-fail.md', shot: 'mobile-dark-failed.png', mode: 'failed' },
  ]) {
    const { context, page } = await setupContext({
      width: 390,
      height: 844,
      mobile: true,
      colorScheme: cfg.theme,
    });
    const events = [];
    const wake = [];
    const record = (e) => {
      events.push(e);
      for (const f of wake.splice(0)) f();
    };
    async function waitEvent(pred) {
      for (;;) {
        const e = events.find(pred);
        if (e) return e;
        await new Promise((ok, no) => {
          const t = setTimeout(() => no(Error('WS event timeout')), 10000);
          wake.push(() => {
            clearTimeout(t);
            ok();
          });
        });
      }
    }
    const sid = sidFor(cfg.file);
    const askStatus =
      cfg.mode === 'running'
        ? {
            type: 'askStatus',
            sessionId: sid,
            exists: true,
            status: 'running',
            running: true,
            startedAt: Date.now() - 4000,
            lastActivityAt: Date.now() - 300,
            activity: 'Grep',
            round: 1,
          }
        : {
            type: 'askStatus',
            sessionId: sid,
            exists: true,
            status: 'failed',
            running: false,
            reason: 'Provider timeout (504)',
            endedAt: Date.now() - 1000,
          };

    await page.routeWebSocket(/\/ws/, (s) => {
      s.onMessage((raw) => {
        let m;
        try {
          m = JSON.parse(raw);
        } catch {
          return;
        }
        record(m);
        if (m.type === 'askOpen') {
          s.send(
            JSON.stringify({
              type: 'askState',
              requestId: m.requestId,
              sessionId: sid,
              file: m.file.absPath,
              fileName: m.file.name,
              messages: [{ role: 'user', text: 'Mobile status check' }],
              askStatus,
            }),
          );
        } else if (m.type === 'askStatusGet') {
          s.send(JSON.stringify({ ...askStatus, requestId: m.requestId }));
        } else if (m.type === 'getHistory') {
          s.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0 }));
        }
      });
      s.send(JSON.stringify({ type: 'configData', configured: true, onboarding: 'done', models: [], defaults: {} }));
      s.send(
        JSON.stringify({
          type: 'sessionList',
          sessions: [{ id: 'sess-1', agentName: 'Stand', title: 'Main' }],
          activeId: 'sess-1',
          folders: [],
        }),
      );
    });

    await page.goto(baseUrl);
    await page.waitForSelector('#activity-bar', { state: 'attached' });
    await page.evaluate((t) => document.documentElement.setAttribute('data-theme', t), cfg.theme);
    await openFileAndDock(page, cfg.file, waitEvent);
    await page.locator('.ask-dock .ask-state-line').waitFor({ state: 'visible' });
    await page.screenshot({ path: join(shotsDir, cfg.shot) });
    await test(`手机端 ${cfg.theme} ${cfg.mode} 截图与状态行可见`, async () => {
      const text = await page.locator('.ask-dock .ask-state-line').innerText();
      assert.ok(text.trim().length > 0);
    });
    await context.close();
  }
} finally {
  if (browser) await browser.close();
  await new Promise((ok) => server.close(ok));
}

if (failed) process.exitCode = 1;
