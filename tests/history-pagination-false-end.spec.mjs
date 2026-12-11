// history-pagination-false-end.spec.mjs — Regression test for multi-page upward
// history pagination, premature "— 没有更多消息 —" prevention, tool-row key
// deduplication safety, scroll anchor stability, and short-initial-page auto-fill.
//
// Run: node tests/history-pagination-false-end.spec.mjs
// Exit code 0 = all assertions pass.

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

function makeMultiPageDataset(total = 120) {
  const rows = [];
  for (let i = 0; i < total; i++) {
    const ts = T0 + i * 60_000;
    if (i % 3 === 1) {
      // Repeated identical summary tool messages without timestamps,
      // distinguished by label/input.
      rows.push({
        type: 'tool',
        label: `Bash(echo step-${i})`,
        summary: 'Bash',
        content: `output-${i}`,
        isError: false,
        input: JSON.stringify({ command: `echo step-${i}` }),
      });
    } else if (i % 3 === 2) {
      rows.push({ type: 'ai', text: `Assistant reply #${i}\n\nLine 2 of reply #${i}.`, timestamp: ts });
    } else {
      rows.push({ type: 'user', text: `User message #${i}`, timestamp: ts });
    }
  }
  return rows;
}

async function setupBrowserPage(browser, sid, dataset, initialCount) {
  const context = await browser.newContext({ viewport: { width: 1280, height: 800 } });
  const page = await context.newPage();
  const wsLog = { getHistory: [], historyPage: [] };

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
    let p = decodeURIComponent(url.pathname);
    if (p === '/') p = '/index.html';
    if (p.startsWith('/api/')) {
      if (p === '/api/sessions') {
        return route.fulfill({
          status: 200,
          contentType: 'application/json',
          body: JSON.stringify({ sessions: [{ id: sid, name: 'PsCube', agentName: 'PsCube' }], activeId: sid }),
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
    const sendConfig = () => ws.send(JSON.stringify({
      type: 'configData', config: '{"features":{}}', configured: true, onboarding: 'done', models: [], defaults: {},
    }));
    const sendSessions = () => ws.send(JSON.stringify({
      type: 'sessionList', sessions: [{ id: sid, name: 'PsCube', agentName: 'PsCube' }], folders: [], activeId: sid,
    }));
    sendConfig();
    sendSessions();
    ws.onMessage((raw) => {
      let m;
      try { m = JSON.parse(raw); } catch { return; }
      if (m.type === 'ping') { ws.send(JSON.stringify({ type: 'pong' })); return; }
      if (m.type === 'getConfig') return sendConfig();
      if (m.type === 'getSessions' || m.type === 'listSessions') return sendSessions();
      if (m.type === 'getHistory') {
        const isInitial = m.beforeIndex === undefined || m.beforeIndex === null;
        const pageSize = isInitial ? initialCount : 30;
        const before = isInitial ? dataset.length : Number(m.beforeIndex) || 0;
        const offset = Math.max(0, before - pageSize);
        const slice = dataset.slice(offset, before);
        const hasMore = offset > 0;
        wsLog.getHistory.push({ before, isInitial });
        wsLog.historyPage.push({ offset, hasMore, count: slice.length });
        setTimeout(() => {
          ws.send(JSON.stringify({
            type: 'historyPage',
            status: 'ok',
            sessionId: sid,
            messages: slice,
            hasMore,
            offset,
            total: dataset.length,
            ...(m.requestId ? { requestId: m.requestId } : {}),
            ...(m.beforeIndex != null ? { requestedBeforeIndex: m.beforeIndex } : {}),
          }));
        }, 60);
      }
    });
  });

  await page.goto('http://stand-fixture.test/');
  await page.waitForSelector('#chat .row', { timeout: 20000 });
  return { context, page, wsLog };
}

async function run() {
  const browser = await chromium.launch({ headless: true });
  try {
    // ── Scenario 1: Multi-page scroll-up with repeated tool rows & anchor check ──
    {
      const dataset = makeMultiPageDataset(120);
      const { context, page, wsLog } = await setupBrowserPage(browser, 'multi-page-sid', dataset, 30);
      await sleep(500);

      const initialEndVisible = await page.evaluate(() => {
        const end = document.querySelector('#chat .history-end');
        return !!end && getComputedStyle(end).visibility !== 'hidden';
      });
      ok('S1: initial load (offset=90, hasMore=true) does NOT show history-end', !initialEndVisible);

      // Scroll up step by step and verify anchor + no premature history-end
      let safety = 0;
      let maxDrift = 0;
      while (safety++ < 10) {
        const hasEndBefore = await page.evaluate(() => {
          const end = document.querySelector('#chat .history-end');
          return !!end && getComputedStyle(end).visibility !== 'hidden';
        });
        if (hasEndBefore) break;

        const prevPages = wsLog.historyPage.length;
        const anchorBefore = await page.evaluate(() => {
          const chat = document.getElementById('chat');
          chat.scrollTop = 0;
          const bounds = chat.getBoundingClientRect();
          const rows = [...chat.querySelectorAll('.row')];
          const vis = rows.find((r) => {
            const rect = r.getBoundingClientRect();
            return rect.bottom > bounds.top && rect.top < bounds.bottom && r.textContent && r.textContent.includes('User message #');
          });
          const anchorText = vis ? vis.textContent.trim() : null;
          const anchorTop = vis ? vis.getBoundingClientRect().top : null;
          chat.dispatchEvent(new Event('scroll'));
          return { anchorText, anchorTop };
        });

        // Wait for next page if one was triggered
        const t0 = Date.now();
        while (Date.now() - t0 < 5000 && wsLog.historyPage.length === prevPages) {
          await sleep(50);
        }
        await sleep(350);

        if (anchorBefore.anchorText && anchorBefore.anchorTop !== null) {
          const afterTop = await page.evaluate((txt) => {
            const rows = [...document.querySelectorAll('#chat .row')];
            const match = rows.find((r) => r.textContent && r.textContent.trim() === txt);
            return match ? match.getBoundingClientRect().top : null;
          }, anchorBefore.anchorText);
          if (afterTop !== null) {
            const drift = Math.abs(afterTop - anchorBefore.anchorTop);
            if (drift > maxDrift) maxDrift = drift;
          }
        }
      }

      const finalState = await page.evaluate(() => {
        const chat = document.getElementById('chat');
        const end = chat.querySelector('.history-end');
        const text = chat.textContent || '';
        return {
          endText: end ? end.textContent.trim() : null,
          hasFirst: text.includes('User message #0'),
          hasMid1: text.includes('User message #30'),
          hasMid2: text.includes('User message #60'),
          hasLast: text.includes('User message #117'),
          toolCount: chat.querySelectorAll('.tool-card').length,
        };
      });

      ok('S1: reached real start (User message #0 present)', finalState.hasFirst);
      ok('S1: middle pages mounted (#30 and #60)', finalState.hasMid1 && finalState.hasMid2);
      ok('S1: all 40 tool cards preserved without key collision', finalState.toolCount === 40, `toolCount=${finalState.toolCount}`);
      ok('S1: history-end shown at true start', finalState.endText === '— 没有更多消息 —', `endText=${finalState.endText}`);
      ok('S1: scroll anchor drift <= 2px on prepend', maxDrift <= 2, `maxDrift=${maxDrift.toFixed(2)}px`);
      ok('S1: fetched all 4 pages monotonically', wsLog.historyPage.length === 4 && wsLog.historyPage[3].offset === 0,
        JSON.stringify(wsLog.historyPage));

      await context.close();
    }

    // ── Scenario 2: Short initial page (no scrollbar, hasMore=true) auto-loads older history ──
    {
      const dataset = makeMultiPageDataset(40);
      const { context, page, wsLog } = await setupBrowserPage(browser, 'short-init-sid', dataset, 3);
      // Wait for auto-fill pagination to settle
      const t0 = Date.now();
      while (Date.now() - t0 < 8000) {
        const done = await page.evaluate(() => {
          const end = document.querySelector('#chat .history-end');
          return !!end && getComputedStyle(end).visibility !== 'hidden';
        });
        if (done) break;
        await sleep(100);
      }
      await sleep(250);

      const s2 = await page.evaluate(() => {
        const chat = document.getElementById('chat');
        const end = chat.querySelector('.history-end');
        return {
          hasFirst: (chat.textContent || '').includes('User message #0'),
          endText: end ? end.textContent.trim() : null,
        };
      });
      ok('S2: short initial page with hasMore=true auto-loads older pages', wsLog.historyPage.length >= 2 && s2.hasFirst,
        `pages=${wsLog.historyPage.length}`);
      ok('S2: shows history-end only after reaching offset=0', s2.endText === '— 没有更多消息 —', `endText=${s2.endText}`);

      await context.close();
    }

    // ── Scenario 3: Middle page packed with invisible/compacted system rows does not false-end ──
    {
      const older = makeMultiPageDataset(30); // indices 0..29 (contains User message #0)
      const invisibleMiddle = Array.from({ length: 30 }, (_, i) => ({
        type: 'system',
        i18nKey: i % 2 === 0 ? 'chat.compacted' : 'slash.skillActivated',
        params: { skillName: `sk-${i}` },
      }));
      const recent = makeMultiPageDataset(30).map((m, idx) =>
        m.type === 'user' ? { ...m, text: `Recent user #${idx}`, timestamp: T0 + (60 + idx) * 60_000 }
          : m.type === 'ai' ? { ...m, text: `Recent AI #${idx}`, timestamp: T0 + (60 + idx) * 60_000 }
          : m
      );
      const dataset = [...older, ...invisibleMiddle, ...recent]; // 90 total, middle 30 produce 0 DOM rows
      const { context, page, wsLog } = await setupBrowserPage(browser, 'invisible-mid-sid', dataset, 30);

      // Scroll to top to trigger loading the invisible middle page (offset 30..59)
      for (let round = 0; round < 4; round++) {
        const hasEnd = await page.evaluate(() => {
          const end = document.querySelector('#chat .history-end');
          return !!end && getComputedStyle(end).visibility !== 'hidden';
        });
        if (hasEnd) break;
        const prevPages = wsLog.historyPage.length;
        await page.evaluate(() => {
          const chat = document.getElementById('chat');
          chat.scrollTop = 0;
          chat.dispatchEvent(new Event('scroll'));
        });
        const t0 = Date.now();
        while (Date.now() - t0 < 4000 && wsLog.historyPage.length === prevPages) {
          await sleep(50);
        }
        await sleep(300);
      }

      const s3 = await page.evaluate(() => {
        const chat = document.getElementById('chat');
        const end = chat.querySelector('.history-end');
        return {
          hasFirst: (chat.textContent || '').includes('User message #0'),
          endText: end ? end.textContent.trim() : null,
        };
      });
      ok('S3: invisible middle page advances to real start (User message #0 present)', s3.hasFirst);
      ok('S3: shows history-end only after passing invisible middle page to offset=0',
        s3.endText === '— 没有更多消息 —' && wsLog.historyPage.some(p => p.offset === 30 && p.hasMore === true) && wsLog.historyPage.some(p => p.offset === 0 && p.hasMore === false),
        JSON.stringify(wsLog.historyPage));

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
