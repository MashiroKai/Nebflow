// history-pagination-protocol.spec.mjs — P0 deterministic regression tests for
// history pagination protocol: failure injection, timeout, A->B->A stale frames,
// cursor_stale reconcile, and no-progress/vacuum protection.
//
// Run: node tests/history-pagination-protocol.spec.mjs

import { chromium } from 'playwright';
import { readFileSync } from 'node:fs';
import { join, dirname, extname, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const WEB = process.env.WEB_ROOT
  ? normalize(process.env.WEB_ROOT)
  : join(HERE, '..', 'src', 'main', 'resources', 'web');

const MIME = {
  '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css',
  '.svg': 'image/svg+xml', '.png': 'image/png', '.ico': 'image/x-icon',
  '.json': 'application/json', '.woff2': 'font/woff2', '.woff': 'font/woff', '.ttf': 'font/ttf',
};

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
let failures = 0;
function ok(name, cond, extra = '') {
  if (!cond) failures++;
  console.log(`${cond ? 'PASS' : 'FAIL'}  ${name}${extra ? ' — ' + extra : ''}`);
}

function makeDataset(prefix, total = 120) {
  const T0 = 1_764_000_000_000;
  return Array.from({ length: total }, (_, i) => ({
    type: i % 2 === 0 ? 'user' : 'ai',
    text: `${prefix} msg #${i}`,
    timestamp: T0 + i * 60_000,
  }));
}

async function setupFixture(browser, sessions, handler) {
  const context = await browser.newContext({ viewport: { width: 1280, height: 800 } });
  const page = await context.newPage();

  await page.addInitScript(() => {
    localStorage.setItem('nebflow_token', 'e2e-token');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('stand_input_history', '[]');
    window.__NF_HISTORY_TIMEOUT_MS = 400;
    window.__NF_HISTORY_RETRY_DELAY_MS = 100;
    if (navigator.serviceWorker) {
      Object.defineProperty(navigator.serviceWorker, 'register', { value: () => Promise.resolve(), configurable: true });
    }
  });

  await page.route('**/*', async (route) => {
    const url = new URL(route.request().url());
    let p = decodeURIComponent(url.pathname);
    if (p === '/') p = '/index.html';
    if (p.startsWith('/api/')) {
      if (p === '/api/sessions') {
        return route.fulfill({
          status: 200,
          contentType: 'application/json',
          body: JSON.stringify({ sessions, activeId: sessions[0].id }),
        });
      }
      return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
    }
    const file = normalize(join(WEB, p));
    if (!file.startsWith(WEB)) return route.fulfill({ status: 403, body: 'forbidden' });
    try {
      const body = readFileSync(file);
      return route.fulfill({ status: 200, contentType: MIME[extname(file)] || 'application/octet-stream', body });
    } catch {
      return route.fulfill({ status: 404, body: 'not found' });
    }
  });

  await page.routeWebSocket(/\/ws/, (ws) => {
    ws.send(JSON.stringify({
      type: 'configData', config: '{"features":{}}', configured: true, onboarding: 'done', models: [], defaults: {},
    }));
    ws.send(JSON.stringify({
      type: 'sessionList', sessions, folders: [], activeId: sessions[0].id,
    }));
    ws.onMessage((raw) => {
      let m;
      try { m = JSON.parse(raw); } catch { return; }
      if (m.type === 'ping') { ws.send(JSON.stringify({ type: 'pong' })); return; }
      if (m.type === 'getConfig') {
        ws.send(JSON.stringify({
          type: 'configData', config: '{"features":{}}', configured: true, onboarding: 'done', models: [], defaults: {},
        }));
        return;
      }
      if (m.type === 'getSessions' || m.type === 'listSessions') {
        ws.send(JSON.stringify({ type: 'sessionList', sessions, folders: [], activeId: sessions[0].id }));
        return;
      }
      if (m.type === 'getHistory') {
        handler(ws, m);
      }
    });
  });

  await page.goto('http://stand-fixture.test/');
  await page.waitForSelector('#chat .row', { timeout: 20000 });
  return { context, page };
}

async function run() {
  const browser = await chromium.launch({ headless: true });
  try {
    // ── P1: Failure injection -> no false end, keeps rows, retries original cursor ──
    {
      const sid = 'err-inject-sid';
      const data = makeDataset('ERR', 120);
      const calls = [];
      let failOnce = true;

      const { context, page } = await setupFixture(browser, [{ id: sid, name: 'ErrInject', agentName: 'ErrInject' }], (ws, m) => {
        calls.push({ beforeIndex: m.beforeIndex ?? null, requestId: m.requestId });
        if (m.beforeIndex == null) {
          ws.send(JSON.stringify({
            type: 'historyPage', status: 'ok', sessionId: sid, requestId: m.requestId,
            messages: data.slice(90, 120), total: 120, offset: 90, hasMore: true, windowVersion: 1, trimVersion: 0,
          }));
        } else if (failOnce) {
          failOnce = false;
          ws.send(JSON.stringify({
            type: 'historyPageError', status: 'error', sessionId: sid, requestId: m.requestId,
            requestedBeforeIndex: m.beforeIndex, errorCode: 'retryable', retryable: true, message: 'simulated disk error',
          }));
        } else {
          const b = Number(m.beforeIndex);
          const off = Math.max(0, b - 30);
          ws.send(JSON.stringify({
            type: 'historyPage', status: 'ok', sessionId: sid, requestId: m.requestId,
            requestedBeforeIndex: b, messages: data.slice(off, b), total: 120, offset: off, hasMore: off > 0, windowVersion: 1, trimVersion: 0,
          }));
        }
      });

      await sleep(300);
      await page.evaluate(() => {
        const chat = document.getElementById('chat');
        chat.scrollTop = 0;
        chat.dispatchEvent(new Event('scroll'));
      });
      await sleep(700);

      const res = await page.evaluate(() => {
        const chat = document.getElementById('chat');
        const end = chat.querySelector('.history-end');
        return {
          rows: chat.querySelectorAll('.row').length,
          hasEnd: !!end && getComputedStyle(end).visibility !== 'hidden',
          hasOlder: (chat.textContent || '').includes('ERR msg #60'),
          hasLatest: (chat.textContent || '').includes('ERR msg #119'),
        };
      });
      const retriedSameCursor = calls.filter((c) => c.beforeIndex === 90).length >= 2;
      ok('P0-1: error frame does not show false history-end', !res.hasEnd);
      ok('P0-1: error frame preserves existing rows and retries original cursor=90', res.hasLatest && res.hasOlder && retriedSameCursor,
        JSON.stringify({ calls: calls.map((c) => c.beforeIndex), rows: res.rows }));
      await context.close();
    }

    // ── P2: Timeout -> releases loading, keeps rows, no false end, retries original cursor ──
    {
      const sid = 'timeout-sid';
      const data = makeDataset('TMO', 120);
      const calls = [];
      let dropOnce = true;

      const { context, page } = await setupFixture(browser, [{ id: sid, name: 'Timeout', agentName: 'Timeout' }], (ws, m) => {
        calls.push({ beforeIndex: m.beforeIndex ?? null, requestId: m.requestId });
        if (m.beforeIndex == null) {
          ws.send(JSON.stringify({
            type: 'historyPage', status: 'ok', sessionId: sid, requestId: m.requestId,
            messages: data.slice(90, 120), total: 120, offset: 90, hasMore: true, windowVersion: 1, trimVersion: 0,
          }));
        } else if (dropOnce) {
          dropOnce = false; // drop first pagination response -> trigger timeout
        } else {
          const b = Number(m.beforeIndex);
          const off = Math.max(0, b - 30);
          ws.send(JSON.stringify({
            type: 'historyPage', status: 'ok', sessionId: sid, requestId: m.requestId,
            requestedBeforeIndex: b, messages: data.slice(off, b), total: 120, offset: off, hasMore: off > 0, windowVersion: 1, trimVersion: 0,
          }));
        }
      });

      await sleep(300);
      await page.evaluate(() => {
        const chat = document.getElementById('chat');
        chat.scrollTop = 0;
        chat.dispatchEvent(new Event('scroll'));
      });
      await sleep(1000);

      const res = await page.evaluate(() => {
        const chat = document.getElementById('chat');
        return {
          hasOlder: (chat.textContent || '').includes('TMO msg #60'),
          hasEnd: !!chat.querySelector('.history-end'),
        };
      });
      ok('P0-2: timeout retries original cursor=90 and mounts older page without false end',
        res.hasOlder && !res.hasEnd && calls.filter((c) => c.beforeIndex === 90).length >= 2,
        JSON.stringify(calls.map((c) => c.beforeIndex)));
      await context.close();
    }

    // ── P3: Stale A -> B -> A frame rejection ──
    {
      const sidA = 'sess-A';
      const sidB = 'sess-B';
      const dataA = makeDataset('ALPHA', 60);
      const dataB = makeDataset('BETA', 10);
      let delayedReqIdA = null;
      let socketRef = null;

      const { context, page } = await setupFixture(
        browser,
        [
          { id: sidA, name: 'Session A', agentName: 'A' },
          { id: sidB, name: 'Session B', agentName: 'B' },
        ],
        (ws, m) => {
          socketRef = ws;
          if (m.sessionId === sidA && m.beforeIndex == null) {
            ws.send(JSON.stringify({
              type: 'historyPage', status: 'ok', sessionId: sidA, requestId: m.requestId,
              messages: dataA.slice(30, 60), total: 60, offset: 30, hasMore: true, windowVersion: 1, trimVersion: 0,
            }));
          } else if (m.sessionId === sidA && m.beforeIndex === 30) {
            // Hold the first pagination request for A to simulate late arrival after A->B->A
            if (!delayedReqIdA) delayedReqIdA = m.requestId;
          } else if (m.sessionId === sidB) {
            ws.send(JSON.stringify({
              type: 'historyPage', status: 'ok', sessionId: sidB, requestId: m.requestId,
              messages: dataB, total: 10, offset: 0, hasMore: false, windowVersion: 1, trimVersion: 0,
            }));
          }
        }
      );

      await sleep(300);
      // Trigger scroll-up on A (captures delayedReqIdA)
      await page.evaluate(() => {
        const chat = document.getElementById('chat');
        chat.scrollTop = 0;
        chat.dispatchEvent(new Event('scroll'));
      });
      await sleep(150);

      // Switch A -> B -> A
      await page.evaluate(async ([b, a]) => {
        const rows = [...document.querySelectorAll('.session-item')];
        const elB = rows.find((el) => el.dataset.id === b || el.textContent.includes('Session B'));
        const elA = rows.find((el) => el.dataset.id === a || el.textContent.includes('Session A'));
        if (elB) elB.click();
        await new Promise((r) => setTimeout(r, 150));
        if (elA) elA.click();
      }, [sidB, sidA]);
      await sleep(300);

      // Inject late stale frame with delayedReqIdA claiming offset=0, hasMore=false, empty messages!
      if (socketRef && delayedReqIdA) {
        socketRef.send(JSON.stringify({
          type: 'historyPage', status: 'ok', sessionId: sidA, requestId: delayedReqIdA,
          requestedBeforeIndex: 30, messages: [], total: 0, offset: 0, hasMore: false, windowVersion: 1, trimVersion: 0,
        }));
      }
      await sleep(250);

      const res = await page.evaluate(() => {
        const chat = document.getElementById('chat');
        const end = chat.querySelector('.history-end');
        return {
          hasAlpha: (chat.textContent || '').includes('ALPHA msg #59'),
          hasEnd: !!end && getComputedStyle(end).visibility !== 'hidden',
        };
      });
      ok('P0-3: stale A->B->A frame is rejected without wiping rows or showing false end',
        !!delayedReqIdA && res.hasAlpha && !res.hasEnd,
        JSON.stringify({ delayedReqIdA, ...res }));
      await context.close();
    }

    // ── P4: cursor_stale triggers reconcile without false end ──
    {
      const sid = 'stale-cursor-sid';
      const data = makeDataset('STALE', 80);
      const calls = [];
      let sentStale = false;

      const { context, page } = await setupFixture(browser, [{ id: sid, name: 'StaleCursor', agentName: 'StaleCursor' }], (ws, m) => {
        calls.push({ beforeIndex: m.beforeIndex ?? null, expectedTrimVersion: m.expectedTrimVersion ?? null });
        if (m.beforeIndex == null) {
          ws.send(JSON.stringify({
            type: 'historyPage', status: 'ok', sessionId: sid, requestId: m.requestId,
            messages: data.slice(50, 80), total: 80, offset: 50, hasMore: true, windowVersion: 2, trimVersion: sentStale ? 2 : 1,
          }));
        } else if (!sentStale) {
          sentStale = true;
          ws.send(JSON.stringify({
            type: 'historyPageError', status: 'error', sessionId: sid, requestId: m.requestId,
            requestedBeforeIndex: m.beforeIndex, errorCode: 'cursor_stale', retryable: true,
            currentTotal: 75, windowVersion: 3, trimVersion: 2, message: 'trimmed',
          }));
        }
      });

      await sleep(300);
      await page.evaluate(() => {
        const chat = document.getElementById('chat');
        chat.scrollTop = 0;
        chat.dispatchEvent(new Event('scroll'));
      });
      await sleep(400);

      const res = await page.evaluate(() => {
        const chat = document.getElementById('chat');
        return {
          hasEnd: !!chat.querySelector('.history-end'),
          hasLatest: (chat.textContent || '').includes('STALE msg #79'),
        };
      });
      const initialCalls = calls.filter((c) => c.beforeIndex === null).length;
      ok('P0-4: cursor_stale preserves rows, avoids false end, and triggers reconcile',
        res.hasLatest && !res.hasEnd && initialCalls >= 2,
        JSON.stringify(calls));
      await context.close();
    }
  } finally {
    await browser.close();
  }
  process.exit(failures > 0 ? 1 : 0);
}

run().catch((err) => {
  console.error(err);
  process.exit(1);
});
