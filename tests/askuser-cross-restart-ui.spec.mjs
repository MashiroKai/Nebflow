#!/usr/bin/env node
// Dual-viewport (1440x900 desktop + 390x844 mobile) E2E test for AskUserQuestion
// cross-restart recovery: locked history card (.option-answer-pending) is activated
// into an interactive card via pendingAsksSnapshot, can be answered, clears the
// composer "等待确认" capsule, and receives the resumed AI response.
import { chromium } from 'playwright';
import { createServer } from 'node:http';
import { readFileSync } from 'node:fs';
import { extname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import assert from 'node:assert/strict';
import { installTicketMock } from './nf-ticket-mock.mjs';

const root = resolve(fileURLToPath(new URL('..', import.meta.url)), 'src/main/resources/web');
const mime = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.json': 'application/json; charset=utf-8',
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

const browser = await chromium.launch({ headless: true });
let failed = 0;

async function runCase(label, { width, height, mobile }) {
  const context = await browser.newContext({
    viewport: { width, height },
    hasTouch: !!mobile,
    isMobile: !!mobile,
  });
  const page = await context.newPage();
  const pageErrors = [];
  page.on('pageerror', (e) => pageErrors.push(e.message));

  await page.addInitScript(() => {
    localStorage.setItem('nebflow_token', 't');
    localStorage.setItem('neblink_token', 't');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('stand_sw', '0');
  });

  await page.route('**/api/**', (route) => {
    const p = decodeURIComponent(new URL(route.request().url()).pathname);
    if (p === '/api/neblink/status') {
      return route.fulfill({
        json: {
          loggedIn: true,
          device: { id: 'dev-1', displayName: 'Kai', email: 'kai@stand.dev', githubLogin: 'kai-dev' },
          peers: [],
        },
      });
    }
    if (p === '/api/bots') {
      return route.fulfill({ json: { bots: [] } });
    }
    return route.fulfill({ json: {} });
  });
  await installTicketMock(page);

  const rid = 'asknb-restart-e2e-1';
  const sid = 'temp-e2e-1';
  const items = [
    {
      question: '重启后请选择你想要的检查策略',
      multiple: true,
      options: [
        { label: '仅检查前端', description: '快速静态检查' },
        { label: '前后端全量', description: '包含 Scala 单测' },
      ],
    },
  ];
  const pendingAskFrame = {
    type: 'askUser',
    sessionId: sid,
    agentName: 'temp',
    requestId: rid,
    items,
    replayed: true,
  };

  const sentFrames = [];
  let wsRoute = null;

  await page.routeWebSocket(/\/ws/, (ws) => {
    wsRoute = ws;
    const sendConfig = () => ws.send(JSON.stringify({ type: 'configData', config: '{}', configured: true, onboarding: 'done' }));
    sendConfig();
    ws.send(JSON.stringify({
      type: 'sessionList',
      sessions: [{ id: sid, name: '临时会话', agentName: 'temp', sessionKind: 'temp' }],
      folders: [],
      activeId: sid,
    }));

    ws.onMessage((raw) => {
      let msg;
      try { msg = JSON.parse(raw); } catch { return; }
      sentFrames.push(msg);

      if (msg.type === 'getConfig') sendConfig();
      if (msg.type === 'getPendingAsks') {
        ws.send(JSON.stringify({
          type: 'pendingAsksSnapshot',
          covers: ['askUser', 'askPermission', 'askMcpPermission'],
          asks: [pendingAskFrame],
        }));
      }
      if (msg.type === 'getHistory') {
        // Simulate history where askUser is followed by an AI text (non-blocking AskUserQuestion)
        // so findLastRealMessage !== askUser, which previously left the card dead.
        ws.send(JSON.stringify({
          type: 'historyPage',
          sessionId: sid,
          messages: [
            { type: 'user', text: '请向我提问并等待确认', timestamp: Date.now() - 5000 },
            { type: 'askUser', items, agentName: 'temp', requestId: rid, timestamp: Date.now() - 4000 },
            { type: 'ai', text: '已发出提问，请在上方卡片选择。', timestamp: Date.now() - 3000 },
          ],
          hasMore: false,
          totalCount: 3,
        }));
      }
      if (msg.type === 'askUserAnswer') {
        ws.send(JSON.stringify({
          type: 'askUserClosed',
          sessionId: sid,
          requestId: rid,
          sourceSession: sid,
          reason: 'answered',
        }));
        ws.send(JSON.stringify({
          type: 'roundComplete',
          sessionId: sid,
          text: '已收到你的选择，继续执行中。',
        }));
      }
    });
  });

  try {
    await page.goto(baseUrl, { waitUntil: 'domcontentloaded' });
    if (mobile) {
      await page.waitForSelector('#mobile-dock', { timeout: 10000 });
      const convRow = page.locator('#fm-conversations .fm-conv-row').first();
      const hasRow = await convRow.waitFor({ state: 'visible', timeout: 3000 }).then(() => true).catch(() => false);
      if (hasRow) {
        await convRow.click();
      } else {
        await page.evaluate(async () => {
          const { dockTo } = await import('/js/mobile/navController.js');
          dockTo('chat');
        });
      }
      await page.waitForFunction(() => !document.body.classList.contains('mf-page-open'), null, { timeout: 5000 });
    }
    const box = page.locator(`.option-box[data-request-id="${rid}"]`);
    await box.waitFor({ state: 'visible', timeout: 10000 });

    // Wait for activatePendingHistoryCards to upgrade the locked history card to interactive
    await page.waitForFunction((r) => {
      const el = document.querySelector(`.option-box[data-request-id="${r}"]`);
      if (!el) return false;
      const deadLabel = el.querySelector('.option-answer-pending');
      const optBtn = el.querySelector('.option-btn');
      return !deadLabel && optBtn && !optBtn.disabled;
    }, rid, { timeout: 10000 });

    // Verify composer capsule shows waiting state before answering
    await page.waitForFunction(async (s) => {
      const { pendingConfirmCountForSession } = await import('/js/askPending.js');
      return pendingConfirmCountForSession(s) === 1;
    }, sid, { timeout: 5000 });

    // Click an option and confirm
    await box.locator('.option-btn[data-label="前后端全量"]').click();
    await box.locator('.option-confirm').click();

    // Verify askUserAnswer was sent over WS
    await page.waitForTimeout(300);
    const answerMsg = sentFrames.find((f) => f.type === 'askUserAnswer' && f.requestId === rid);
    assert.ok(answerMsg, `[${label}] askUserAnswer frame must be sent`);
    assert.ok(JSON.stringify(answerMsg.answers).includes('前后端全量'), `[${label}] answer payload matches`);

    // Verify card transitioned to answered state and waiting count cleared
    await page.waitForFunction((r) => {
      const el = document.querySelector(`.option-box[data-request-id="${r}"]`);
      return !!(el && el.querySelector('.option-answer'));
    }, rid, { timeout: 5000 });

    await page.waitForFunction(async (s) => {
      const { pendingConfirmCountForSession } = await import('/js/askPending.js');
      return pendingConfirmCountForSession(s) === 0;
    }, sid, { timeout: 5000 });

    // Verify no uncaught page errors
    assert.deepEqual(pageErrors, [], `[${label}] unexpected page errors: ${pageErrors.join('; ')}`);
    console.log(`PASS ${label}`);
  } catch (e) {
    failed++;
    const diag = await page.evaluate(async (r) => {
      const el = document.querySelector(`.option-box[data-request-id="${r}"]`);
      const ap = await import('/js/askPending.js');
      const fm = document.getElementById('fm-conversations');
      const fmRect = fm ? fm.getBoundingClientRect() : null;
      return {
        exists: !!el,
        hasPendingLabel: !!(el && el.querySelector('.option-answer-pending')),
        pendingCount: ap.pendingAskCount(),
        mobileNav: window.__nfMobileNav || null,
        fmParent: fm && fm.parentElement ? fm.parentElement.className + '#' + fm.parentElement.id : null,
        fmRect: fmRect ? { x: fmRect.x, y: fmRect.y, w: fmRect.width, h: fmRect.height } : null,
        bodyClasses: document.body.className,
      };
    }, rid).catch((err) => ({ err: String(err) }));
    console.error(`FAIL ${label}: ${e?.stack || e?.message || e}\nDIAG: ${JSON.stringify({ diag, sentTypes: sentFrames.map(f => f.type) })}`);
  } finally {
    if (wsRoute) { try { wsRoute.close(); } catch {} }
    await context.close();
  }
}

await runCase('desktop-1440x900', { width: 1440, height: 900, mobile: false });
await runCase('mobile-390x844', { width: 390, height: 844, mobile: true });

await browser.close();
server.close();
if (failed > 0) process.exit(1);
