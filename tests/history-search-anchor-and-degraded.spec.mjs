// history-search-anchor-and-degraded.spec.mjs — P1 deterministic E2E tests for:
// 1. 1-shot locateHistoryAnchor jump (<=1 WS request instead of 40 serial getHistory)
// 2. locateHistoryAnchor found=false (archived) stops immediately without 40-page walk
// 3. chatSearch.js degraded=true with 0 hits renders degraded+retry notice, never false 0-hit
// 4. chatSearch.js 503 + fallback failure renders error+retry, never false 0-hit
//
// Run: node tests/history-search-anchor-and-degraded.spec.mjs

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

const T0 = 1_764_000_000_000;
function makeDataset(total = 200) {
  return Array.from({ length: total }, (_, i) => ({
    type: i % 2 === 0 ? 'user' : 'ai',
    text: i === 25 ? `anchor-needle-025 target message` : `msg #${i} filler text`,
    timestamp: T0 + i * 60_000,
  }));
}

async function setupFixture(browser, sessions, httpHandler, wsHandler) {
  const context = await browser.newContext({ viewport: { width: 1280, height: 800 } });
  const page = await context.newPage();

  await page.addInitScript(() => {
    localStorage.setItem('nebflow_token', 'e2e-token');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('stand_input_history', '[]');
    if (navigator.serviceWorker) {
      Object.defineProperty(navigator.serviceWorker, 'register', { value: () => Promise.resolve(), configurable: true });
    }
  });

  await page.route('**/*', async (route) => {
    const url = new URL(route.request().url());
    const p = decodeURIComponent(url.pathname);
    if (p.startsWith('/api/')) {
      if (p === '/api/sessions') {
        return route.fulfill({
          status: 200,
          contentType: 'application/json',
          body: JSON.stringify({ sessions, activeId: sessions[0].id }),
        });
      }
      const handled = await httpHandler(route, url, p);
      if (handled) return;
      return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
    }
    const rel = p === '/' ? '/index.html' : p;
    const file = normalize(join(WEB, rel));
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
      let msg;
      try { msg = JSON.parse(raw); } catch { return; }
      if (msg.type === 'ping') { ws.send(JSON.stringify({ type: 'pong' })); return; }
      if (msg.type === 'getConfig') {
        ws.send(JSON.stringify({
          type: 'configData', config: '{"features":{}}', configured: true, onboarding: 'done', models: [], defaults: {},
        }));
        return;
      }
      if (msg.type === 'getSessions' || msg.type === 'listSessions') {
        ws.send(JSON.stringify({ type: 'sessionList', sessions, folders: [], activeId: sessions[0].id }));
        return;
      }
      wsHandler(ws, msg);
    });
  });

  await page.goto('http://stand-fixture.test/');
  await page.waitForSelector('#chat .row', { timeout: 20000 });
  return { context, page };
}

async function run() {
  const browser = await chromium.launch({ headless: true });
  const sessions = [{ id: 's1', name: 'Main Session', agentName: 'Nebula', createdAt: T0, updatedAt: T0 + 200 * 60_000 }];
  const dataset = makeDataset(200);

  // Test 1 & 2: locateHistoryAnchor 1-shot jump + archived stop
  {
    const wsLog = [];
    let searchMode = 'anchor';
    const { context, page } = await setupFixture(
      browser,
      sessions,
      async (route, url, p) => {
        if (p === '/api/search/chat') {
          if (searchMode === 'anchor') {
            await route.fulfill({
              status: 200,
              contentType: 'application/json',
              headers: { ETag: '"etag-1"' },
              body: JSON.stringify({
                hits: [{
                  sid: 's1', ord: 25, kind: 'message', ts: T0 + 25 * 60_000,
                  snippet: 'anchor-needle-025 target message',
                  stableId: 's1:25',
                  extra: { role: 'ai' },
                }],
                total: 1,
                degraded: false,
                indexGeneration: 'gen-1',
              }),
            });
            return true;
          } else {
            await route.fulfill({
              status: 200,
              contentType: 'application/json',
              headers: { ETag: '"etag-2"' },
              body: JSON.stringify({
                hits: [{
                  sid: 's1', ord: 1, kind: 'message', ts: T0 + 1000,
                  snippet: 'archived-only-needle',
                  stableId: 's1:arch',
                  extra: { role: 'user', origin: 'archive' },
                }],
                total: 1,
                degraded: false,
                indexGeneration: 'gen-1',
              }),
            });
            return true;
          }
        }
        return false;
      },
      (ws, msg) => {
        wsLog.push(msg);
        if (msg.type === 'getHistory') {
          const before = msg.beforeIndex ?? dataset.length;
          const limit = msg.limit || 50;
          const offset = Math.max(0, before - limit);
          ws.send(JSON.stringify({
            type: 'historyPage',
            sessionId: msg.sessionId,
            requestId: msg.requestId,
            requestedBeforeIndex: msg.beforeIndex ?? null,
            messages: dataset.slice(offset, before),
            offset,
            total: dataset.length,
            hasMore: offset > 0,
            status: 'ok',
          }));
        } else if (msg.type === 'locateHistoryAnchor') {
          if (msg.textPrefix && msg.textPrefix.includes('archived-only-needle')) {
            ws.send(JSON.stringify({
              type: 'historyAnchorResult',
              sessionId: msg.sessionId,
              requestId: msg.requestId,
              found: false,
            }));
          } else {
            ws.send(JSON.stringify({
              type: 'historyAnchorResult',
              sessionId: msg.sessionId,
              requestId: msg.requestId,
              found: true,
              index: 25,
              total: dataset.length,
              replace: true,
              page: {
                type: 'historyPage',
                sessionId: msg.sessionId,
                messages: dataset.slice(0, 50),
                offset: 0,
                total: dataset.length,
                hasMore: false,
                status: 'ok',
              },
            }));
          }
        }
      }
    );

    // Open search modal, search anchor-needle-025, click result
    await page.click('#search-btn');
    await page.fill('#search-keyword', 'anchor-needle-025');
    await page.click('#search-go');
    await page.waitForSelector('.search-result', { timeout: 5000 });
    const getHistoryBeforeClick = wsLog.filter(m => m.type === 'getHistory').length;
    await page.click('.search-result');
    await page.waitForSelector('.search-hit-flash', { state: 'attached', timeout: 5000 });

    const locateCount = wsLog.filter(m => m.type === 'locateHistoryAnchor').length;
    const getHistoryAfterClick = wsLog.filter(m => m.type === 'getHistory').length - getHistoryBeforeClick;
    const flashedText = await page.locator('.search-hit-flash').first().textContent();
    ok('1-shot locateHistoryAnchor flashes target without 40 getHistory calls',
      locateCount === 1 && getHistoryAfterClick === 0 && (flashedText || '').includes('anchor-needle-025'),
      `locate=${locateCount}, extraGetHistory=${getHistoryAfterClick}`);

    await context.close();
  }

  // Test 2: archived hit -> found=false stops immediately with 0 extra getHistory
  {
    const wsLog = [];
    const { context, page } = await setupFixture(
      browser,
      sessions,
      async (route, url, p) => {
        if (p === '/api/search/chat') {
          await route.fulfill({
            status: 200,
            contentType: 'application/json',
            headers: { ETag: '"etag-2"' },
            body: JSON.stringify({
              hits: [{
                sid: 's1', ord: 1, kind: 'message', ts: T0 + 1000,
                snippet: 'archived-only-needle',
                stableId: 's1:arch',
                extra: { role: 'user', origin: 'archive' },
              }],
              total: 1,
              degraded: false,
              indexGeneration: 'gen-1',
            }),
          });
          return true;
        }
        return false;
      },
      (ws, msg) => {
        wsLog.push(msg);
        if (msg.type === 'getHistory') {
          const before = msg.beforeIndex ?? dataset.length;
          const limit = msg.limit || 50;
          const offset = Math.max(0, before - limit);
          ws.send(JSON.stringify({
            type: 'historyPage',
            sessionId: msg.sessionId,
            requestId: msg.requestId,
            requestedBeforeIndex: msg.beforeIndex ?? null,
            messages: dataset.slice(offset, before),
            offset,
            total: dataset.length,
            hasMore: offset > 0,
            status: 'ok',
          }));
        } else if (msg.type === 'locateHistoryAnchor') {
          ws.send(JSON.stringify({
            type: 'historyAnchorResult',
            sessionId: msg.sessionId,
            requestId: msg.requestId,
            found: false,
          }));
        }
      }
    );

    await page.click('#search-btn');
    await page.fill('#search-keyword', 'archived-only-needle');
    await page.click('#search-go');
    await page.waitForSelector('.search-result', { timeout: 5000 });
    const ghBeforeArch = wsLog.filter(m => m.type === 'getHistory').length;
    await page.click('.search-result');
    await sleep(600);
    const ghAfterArch = wsLog.filter(m => m.type === 'getHistory').length - ghBeforeArch;
    const locateArchCount = wsLog.filter(m => m.type === 'locateHistoryAnchor').length;
    ok('archived hit stops on locateHistoryAnchor found=false with 0 extra getHistory',
      locateArchCount === 1 && ghAfterArch === 0,
      `locateCount=${locateArchCount}, extraGetHistory=${ghAfterArch}`);

    await context.close();
  }

  // Test 3 & 4: degraded=true 0-hit & 503+fallback error
  {
    let mode = 'degraded';
    const { context, page } = await setupFixture(
      browser,
      sessions,
      async (route, url, p) => {
        if (p === '/api/search/chat') {
          if (mode === 'degraded') {
            await route.fulfill({
              status: 200,
              contentType: 'application/json',
              body: JSON.stringify({ hits: [], total: 0, degraded: true, indexGeneration: 'g1' }),
            });
            return true;
          }
          await route.fulfill({ status: 503, contentType: 'application/json', body: '{"error":"unavailable"}' });
          return true;
        }
        if (p.includes('/history')) {
          await route.fulfill({ status: 502, contentType: 'application/json', body: '{"error":"gateway down"}' });
          return true;
        }
        return false;
      },
      (ws, msg) => {
        if (msg.type === 'getHistory') {
          ws.send(JSON.stringify({
            type: 'historyPage',
            sessionId: msg.sessionId,
            requestId: msg.requestId,
            messages: dataset.slice(150, 200),
            offset: 150,
            total: dataset.length,
            hasMore: true,
            status: 'ok',
          }));
        }
      }
    );

    await page.click('#search-btn');
    await page.fill('#search-keyword', 'missing-while-degraded');
    await page.click('#search-go');
    await page.waitForSelector('.search-hint-degraded', { timeout: 5000 });
    const degradedText = await page.locator('.search-hint-degraded').textContent();
    const hasRetryBtn = await page.locator('.search-hint-degraded button').count();
    ok('degraded=true with 0 hits shows degraded+retry hint instead of clean 0-hit',
      hasRetryBtn === 1 && (degradedText || '').includes('未覆盖'),
      `text="${degradedText}"`);

    mode = 'error503';
    await page.fill('#search-keyword', 'fail-503-502');
    await page.click('#search-go');
    await page.waitForSelector('#search-status button', { timeout: 5000 });
    const statusText = await page.locator('#search-status').textContent();
    ok('503 + fallback 502 shows error + retry button instead of clean 0-hit',
      (statusText || '').includes('HTTP 502') || (statusText || '').includes('失败'),
      `status="${statusText}"`);

    await context.close();
  }

  await browser.close();
  if (failures > 0) {
    console.error(`\n${failures} test(s) failed`);
    process.exit(1);
  }
  console.log('\nAll 4 P1 E2E tests passed');
}

run().catch((e) => {
  console.error(e);
  process.exit(1);
});
