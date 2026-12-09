#!/usr/bin/env node
// Regression test for Canvas Ask mid-sentence bubble split (e.g. "共 5" | "节")
// Covers:
//   1) Live streaming with Chinese + digits across chunks + mid-stream askStatus idle/completed polls
//   2) WS disconnect & reconnect mid-stream before `done`
//   3) Persisted split in localStorage healed by authoritative `askState` replay
//   4) Tool-call boundary preservation (two separate bubbles around toolStart/toolEnd)
import { chromium } from 'playwright';
import { createServer } from 'node:http';
import { mkdirSync, readFileSync } from 'node:fs';
import { extname, join, resolve } from 'node:path';
import { createHash } from 'node:crypto';
import { fileURLToPath } from 'node:url';
import assert from 'node:assert/strict';
import { installTicketMock } from './nf-ticket-mock.mjs';

const root = resolve(process.env.ASK_WEB_ROOT || resolve(fileURLToPath(new URL('..', import.meta.url)), 'src/main/resources/web'));
const mime = { '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.svg': 'image/svg+xml', '.json': 'application/json' };
const server = createServer((req, res) => {
  let p = decodeURIComponent(new URL(req.url, 'http://localhost').pathname);
  if (p === '/') p = '/index.html';
  const f = join(root, p);
  try {
    const body = readFileSync(f);
    res.writeHead(200, { 'Content-Type': mime[extname(f)] || 'application/octet-stream' });
    res.end(body);
  } catch {
    res.statusCode = 404;
    res.end();
  }
});

await new Promise((ok) => server.listen(0, '127.0.0.1', ok));
const shotsDir = process.env.ASK_SHOTS || '';
if (shotsDir) mkdirSync(shotsDir, { recursive: true });

let browser;
let failed = 0;

async function test(name, fn) {
  try {
    await fn();
    console.log('PASS ' + name);
  } catch (e) {
    failed++;
    console.error('FAIL ' + name + ': ' + (e && e.stack ? e.stack : e));
  }
}

try {
  browser = await chromium.launch();
  const baseUrl = 'http://127.0.0.1:' + server.address().port + '/index.html';

  // ── Part A: Desktop live stream + mid-stream askStatus + WS reconnect + tool boundary ──
  {
    const page = await browser.newPage({ viewport: { width: 1280, height: 840 } });
    await page.clock.install();
    const events = [];
    let sock;
    let wake = [];
    let serverMessages = [];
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
          wake.push(() => { clearTimeout(t); ok(); });
        });
      }
    }

    const file = '/tmp/ask-split/report.md';
    await page.addInitScript(() => {
      localStorage.setItem('nebflow_token', 't');
      localStorage.setItem('neblink_token', 't');
      localStorage.setItem('nebflow_locale', 'zh-CN');
      localStorage.setItem('nebflow_canvas_tabs', JSON.stringify({ v: 2, tabs: [] }));
    });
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
          s.send(JSON.stringify({ type: 'askState', sessionId: id, file: f, fileName: m.file.name, messages: serverMessages }));
        }
        if (m.type === 'getHistory') {
          s.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0 }));
        }
      });
      s.send(JSON.stringify({ type: 'configData', configured: true, onboarding: 'done', models: [], defaults: {} }));
      s.send(JSON.stringify({ type: 'sessionList', sessions: [{ id: 'sess-1', agentName: 'Stand', title: 'T' }], activeId: 'sess-1', folders: [] }));
    });

    await page.goto(baseUrl);
    await page.waitForSelector('#activity-bar', { state: 'attached' });
    await page.evaluate((f) => window.dispatchEvent(new CustomEvent('workspace-open-item', {
      detail: { id: 'file:' + f, itemType: 'markdown', title: 'report.md', content: '# Stand 自动任务现状盘点报告', absPath: f, pinned: true },
    })), file);
    await page.locator('.canvas-tab-pane[data-tab-id^="file:"]').first().waitFor({ state: 'visible' });
    await page.click('.ask-fab');
    await waitEvent((e) => e.type === 'askOpen');

    const sendAsk = async (text) => {
      await page.fill('.ask-dock textarea', text);
      await page.locator('.ask-dock .ask-send').click({ timeout: 8000 });
    };

    // 1) Live streaming split across digit + Chinese char with premature askStatus idle/completed
    await sendAsk('继续');
    const q1 = await waitEvent((e) => e.type === 'askQuestion');
    const sid = q1.sessionId;
    const part1 = '针对 `继续指令` ：当前问答窗口为新会话且不含主会话的最近对话历史，暂不确定你想从哪一处继续。\n\n已读到绑定的《Stand「自动任务」现状盘点报告》全文（共 5';
    const part2 = '节，内容已完整收尾），你可以直接告诉我接下来要围绕哪一部分继续：\n\n- 定位与现状（文件 一页速览 / §1-§2）：EventTask 与 ScheduledTask 双轨并行';

    sock.send(JSON.stringify({ type: 'textDelta', sessionId: sid, delta: part1 }));
    // Simulate askStatus poll returning idle/completed mid-stream
    sock.send(JSON.stringify({ type: 'askStatus', sessionId: sid, status: 'idle', running: false, queued: false }));
    sock.send(JSON.stringify({ type: 'askStatus', sessionId: sid, status: 'completed', running: false, queued: false }));
    sock.send(JSON.stringify({ type: 'textDelta', sessionId: sid, delta: part2 }));
    sock.send(JSON.stringify({ type: 'done', sessionId: sid }));
    serverMessages = [{ role: 'user', text: '继续' }, { role: 'ai', text: part1 + part2 }];

    await test('① 流式跨块(共 5 | 节) + 途中 askStatus idle/completed 轮询不拆气泡', async () => {
      await page.waitForFunction(() => document.querySelectorAll('.ask-dock .ask-bub.ai').length >= 1);
      const texts = await page.locator('.ask-dock .ask-bub.ai').allInnerTexts();
      assert.equal(texts.length, 1, 'Expected 1 AI bubble, got: ' + JSON.stringify(texts));
      assert.ok(texts[0].includes('（共 5节，内容已完整收尾）'), 'Merged text missing: ' + texts[0]);
    });
    if (shotsDir) await page.screenshot({ path: join(shotsDir, '01-live-single-bubble-desktop.png') });

    // 2) WS disconnect & reconnect mid-stream before `done`
    await sendAsk('继续2');
    const q2 = await waitEvent((e) => e.type === 'askQuestion' && e.content === '继续2');
    sock.send(JSON.stringify({ type: 'textDelta', sessionId: sid, delta: '前半段（共 5' }));
    sock.close();
    await page.waitForFunction(async () => { const m = await import('/js/state.js'); return m.default.connected === false; });
    await page.clock.fastForward(40000);
    await page.waitForFunction(async () => { const m = await import('/js/state.js'); return m.default.connected === true; });
    await waitEvent((e) => e.type === 'askOpen' && events.filter((x) => x.type === 'askOpen').length >= 2);
    sock.send(JSON.stringify({ type: 'textDelta', sessionId: sid, delta: '节，重连后继续）' }));
    sock.send(JSON.stringify({ type: 'done', sessionId: sid }));
    serverMessages = [...serverMessages, { role: 'user', text: '继续2' }, { role: 'ai', text: '前半段（共 5节，重连后继续）' }];

    await test('② 断连重连续传保留缓冲，合成为单个完整气泡', async () => {
      await page.waitForFunction(() => document.querySelectorAll('.ask-dock .ask-bub.ai').length >= 2);
      const texts = await page.locator('.ask-dock .ask-bub.ai').allInnerTexts();
      assert.equal(texts.length, 2, 'Expected 2 AI bubbles total, got: ' + JSON.stringify(texts));
      assert.ok(texts[1].includes('前半段（共 5节，重连后继续）'), 'Reconnect merged text missing: ' + texts[1]);
    });

    // 3) Tool-call boundary preservation
    await sendAsk('查一下');
    await waitEvent((e) => e.type === 'askQuestion' && e.content === '查一下');
    sock.send(JSON.stringify({ type: 'textDelta', sessionId: sid, delta: '正在读取文件' }));
    sock.send(JSON.stringify({ type: 'toolStart', sessionId: sid, label: 'Read' }));
    sock.send(JSON.stringify({ type: 'toolEnd', sessionId: sid, label: 'Read', content: 'ok' }));
    sock.send(JSON.stringify({ type: 'textDelta', sessionId: sid, delta: '已读完（共 5节）' }));
    sock.send(JSON.stringify({ type: 'done', sessionId: sid }));

    await test('④ 工具调用前后保持正确分段（两段独立气泡）', async () => {
      await page.waitForFunction(() => document.querySelectorAll('.ask-dock .ask-bub.ai').length >= 4);
      const texts = await page.locator('.ask-dock .ask-bub.ai').allInnerTexts();
      assert.equal(texts.length, 4, 'Expected 4 AI bubbles total, got: ' + JSON.stringify(texts));
      assert.equal(texts[2].trim(), '正在读取文件');
      assert.equal(texts[3].trim(), '已读完（共 5节）');
    });

    await page.close();
  }

  // ── Part B: Mobile reload / localStorage split healing via askState replay ──
  {
    const page = await browser.newPage({ viewport: { width: 390, height: 844 } });
    await page.addInitScript(() => {
      document.documentElement.classList.add('mobile');
    });
    const events = [];
    let wake = [];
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
          wake.push(() => { clearTimeout(t); ok(); });
        });
      }
    }

    const file = '/tmp/ask-split/mobile-report.md';
    const sid = 'ask-' + createHash('sha256').update(file).digest('hex').slice(0, 8);
    const fullPart1 = '针对 `继续指令` ：当前问答窗口为新会话且不含主会话的最近对话历史，暂不确定你想从哪一处继续。\n\n已读到绑定的《Stand「自动任务」现状盘点报告》全文（共 5';
    const fullPart2 = '节，内容已完整收尾），你可以直接告诉我接下来要围绕哪一部分继续：\n\n- 定位与现状（文件 一页速览 / §1-§2）：EventTask 与 ScheduledTask 双轨并行';

    await page.addInitScript(({ sid, fullPart1, fullPart2 }) => {
      localStorage.setItem('nebflow_token', 't');
      localStorage.setItem('neblink_token', 't');
      localStorage.setItem('nebflow_locale', 'zh-CN');
      localStorage.setItem('nebflow_canvas_tabs', JSON.stringify({ v: 2, tabs: [] }));
      localStorage.setItem('nebflow_ask:sess:' + sid, JSON.stringify({
        ts: Date.now(),
        msgs: [
          { role: 'user', text: '继续' },
          { role: 'ai', text: fullPart1 },
          { role: 'ai', text: fullPart2 },
        ],
      }));
    }, { sid, fullPart1, fullPart2 });
    await page.route('**/api/**', (r) => r.fulfill({ json: {} }));
    await installTicketMock(page);
    await page.routeWebSocket(/\/ws/, (s) => {
      record({ type: 'connected' });
      s.onMessage((raw) => {
        let m;
        try { m = JSON.parse(raw); } catch { return; }
        record(m);
        if (m.type === 'askOpen') {
          s.send(JSON.stringify({
            type: 'askState',
            sessionId: sid,
            file: m.file.absPath,
            fileName: m.file.name,
            messages: [
              { role: 'user', text: '继续' },
              { role: 'ai', text: fullPart1 + fullPart2 },
            ],
          }));
        }
        if (m.type === 'getHistory') {
          s.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0 }));
        }
      });
      s.send(JSON.stringify({ type: 'configData', configured: true, onboarding: 'done', models: [], defaults: {} }));
      s.send(JSON.stringify({ type: 'sessionList', sessions: [{ id: 'sess-1', agentName: 'Stand', title: 'T' }], activeId: 'sess-1', folders: [] }));
    });

    await page.goto(baseUrl);
    await page.waitForSelector('#activity-bar', { state: 'attached' });
    await page.evaluate((f) => window.dispatchEvent(new CustomEvent('workspace-open-item', {
      detail: { id: 'file:' + f, itemType: 'markdown', title: 'mobile-report.md', content: '# Stand 自动任务现状盘点报告\n\n一页速览', absPath: f, pinned: true },
    })), file);
    await page.locator('.canvas-tab-pane[data-tab-id^="file:"]').first().waitFor({ state: 'visible' });
    await page.click('.ask-fab');
    await waitEvent((e) => e.type === 'askOpen');

    await test('③ 刷新/历史回放：askState 权威快照自愈本地异常拆分的双气泡', async () => {
      await page.waitForFunction(() => document.querySelectorAll('.ask-dock .ask-bub.ai').length === 1);
      const texts = await page.locator('.ask-dock .ask-bub.ai').allInnerTexts();
      assert.equal(texts.length, 1, 'Expected healed single AI bubble, got: ' + JSON.stringify(texts));
      assert.ok(texts[0].includes('（共 5节，内容已完整收尾）'), 'Healed text missing: ' + texts[0]);
    });
    if (shotsDir) await page.screenshot({ path: join(shotsDir, '02-replay-healed-mobile.png') });
    await page.close();
  }
} finally {
  if (browser) await browser.close();
  await new Promise((ok) => server.close(ok));
}

if (failed) process.exitCode = 1;
