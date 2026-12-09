// history-scroll-down-continuity.spec.mjs — Regression test for scroll-up then
// scroll-down continuity across desktop (1280x800) and mobile (390x844),
// pendingReconcile + scroll-up race protection, live WS push while scrolled up,
// and scroll-to-bottom pill return without truncation or horizontal overflow.
//
// Run: node tests/history-scroll-down-continuity.spec.mjs
// Exit code 0 = all assertions pass.

import { chromium } from 'playwright';
import { readFileSync, mkdirSync } from 'node:fs';
import { join, dirname, extname, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const WEB = process.env.WEB_ROOT
  ? normalize(process.env.WEB_ROOT)
  : join(HERE, '..', 'src', 'main', 'resources', 'web');
const EVIDENCE_DIR = process.env.EVIDENCE_DIR || '';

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

function makeDataset(total = 150) {
  const rows = [];
  for (let i = 0; i < total; i++) {
    const ts = T0 + i * 60_000;
    if (i % 2 === 0) {
      rows.push({ type: 'user', text: `User msg #${i} — continuity marker`, timestamp: ts });
    } else {
      rows.push({ type: 'ai', text: `<report>\nAssistant msg #${i}\n\nDetail paragraph for #${i}.\n</report>`, timestamp: ts });
    }
  }
  return rows;
}

async function setupHarness(browser, { viewport, sessions, datasets, initialCount = 30, pageSize = 30, reconcileDelayMs = 20 }) {
  const context = await browser.newContext({ viewport });
  const page = await context.newPage();
  let activeSid = sessions[0].id;
  let wsRef = null;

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
          body: JSON.stringify({ sessions, activeId: activeSid }),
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
    wsRef = ws;
    const sendConfig = () => ws.send(JSON.stringify({
      type: 'configData', config: '{"features":{}}', configured: true, onboarding: 'done', models: [], defaults: {},
    }));
    const sendAgents = () => ws.send(JSON.stringify({
      type: 'agentList', agents: [{ name: 'TestBot', displayName: 'TestBot' }],
    }));
    const sendSessions = () => ws.send(JSON.stringify({
      type: 'sessionList', sessions, folders: [], activeId: activeSid,
    }));
    sendConfig();
    sendAgents();
    sendSessions();
    ws.onMessage((raw) => {
      let m;
      try { m = JSON.parse(raw); } catch { return; }
      if (m.type === 'ping') { ws.send(JSON.stringify({ type: 'pong' })); return; }
      if (m.type === 'getConfig') return sendConfig();
      if (m.type === 'getSessions' || m.type === 'listSessions') return sendSessions();
      if (m.type === 'switchSession' && m.sessionId) { activeSid = m.sessionId; return sendSessions(); }
      if (m.type === 'getHistory') {
        const ds = datasets[m.sessionId] || [];
        const isInitial = m.beforeIndex === undefined || m.beforeIndex === null;
        const size = isInitial ? initialCount : pageSize;
        const before = isInitial ? ds.length : Number(m.beforeIndex) || 0;
        const offset = Math.max(0, before - size);
        const slice = ds.slice(offset, before);
        const hasMore = offset > 0;
        const delay = isInitial ? reconcileDelayMs : 15;
        setTimeout(() => {
          ws.send(JSON.stringify({
            type: 'historyPage',
            sessionId: m.sessionId,
            requestId: m.requestId,
            ...(isInitial ? {} : { requestedBeforeIndex: before }),
            messages: slice,
            total: ds.length,
            offset,
            hasMore,
            pageFingerprint: {
              total: ds.length,
              offset,
              pageLen: slice.length,
              last: offset + slice.length - 1,
            },
          }));
        }, delay);
      }
    });
  });

  await page.goto('http://localhost:6138/');
  await page.waitForSelector('#chat .row', { timeout: 10000 });
  await sleep(200);
  return { context, page, getWs: () => wsRef };
}

async function scrollUpAllPages(page, expectedFirstText) {
  for (let step = 0; step < 30; step++) {
    const reachedStart = await page.evaluate((needle) => {
      const chat = document.getElementById('chat');
      const hasFirst = chat.textContent.includes(needle);
      const hasEnd = !!chat.querySelector('.history-end');
      return hasFirst && hasEnd;
    }, expectedFirstText);
    if (reachedStart) return true;
    await page.evaluate(() => {
      const chat = document.getElementById('chat');
      chat.scrollTop = 0;
      chat.dispatchEvent(new Event('scroll'));
    });
    await sleep(160);
  }
  return await page.evaluate((needle) => document.getElementById('chat').textContent.includes(needle), expectedFirstText);
}

async function scrollDownStepByStep(page) {
  return await page.evaluate(async () => {
    const chat = document.getElementById('chat');
    const stepPx = Math.max(240, Math.floor(chat.clientHeight * 0.75));
    let safety = 0;
    while (chat.scrollTop + chat.clientHeight < chat.scrollHeight - 2 && safety < 200) {
      const prev = chat.scrollTop;
      chat.scrollTop = Math.min(chat.scrollHeight - chat.clientHeight, prev + stepPx);
      chat.dispatchEvent(new Event('scroll'));
      await new Promise((r) => setTimeout(r, 25));
      if (chat.scrollTop === prev) break;
      safety++;
    }
    return {
      scrollTop: chat.scrollTop,
      scrollHeight: chat.scrollHeight,
      clientHeight: chat.clientHeight,
      distFromBottom: chat.scrollHeight - chat.scrollTop - chat.clientHeight,
      overflowX: document.documentElement.scrollWidth - document.documentElement.clientWidth,
      chatOverflowX: chat.scrollWidth - chat.clientWidth,
    };
  });
}

async function runViewportScenario(browser, label, viewport, shotName) {
  const sid = `sess-${label}`;
  const dataset = makeDataset(150);
  const { context, page, getWs } = await setupHarness(browser, {
    viewport,
    sessions: [{ id: sid, name: 'TestBot', agentName: 'TestBot' }],
    datasets: { [sid]: dataset },
    initialCount: 30,
    pageSize: 30,
    reconcileDelayMs: 20,
  });

  try {
    if (viewport.width <= 768) {
      await page.evaluate(async () => {
        const { pushPage } = await import('/js/mobile/navController.js');
        pushPage('chat');
      });
      await sleep(250);
    }
    const upOk = await scrollUpAllPages(page, 'User msg #0');
    ok(`${label}: scrolled up all 5 pages to msg #0`, upOk);

    const downStats = await scrollDownStepByStep(page);
    ok(`${label}: scrolled down continuously to bottom`, downStats.distFromBottom <= 4,
      `dist=${downStats.distFromBottom.toFixed(1)}px`);
    ok(`${label}: zero horizontal overflow`, downStats.overflowX <= 0 && downStats.chatOverflowX <= 0,
      `docOverflow=${downStats.overflowX} chatOverflow=${downStats.chatOverflowX}`);

    const latestVisible = await page.evaluate(() => {
      const chat = document.getElementById('chat');
      const rows = [...chat.querySelectorAll('.row')];
      const last = rows[rows.length - 1];
      if (!last) return { found: false };
      const cRect = chat.getBoundingClientRect();
      const lRect = last.getBoundingClientRect();
      return {
        found: last.textContent.includes('Assistant msg #149'),
        text: last.textContent.slice(0, 40),
        visible: lRect.bottom <= cRect.bottom + 8 && lRect.top >= cRect.top - 8,
        rowCount: rows.length,
      };
    });
    ok(`${label}: latest message #149 present & visible at bottom`, latestVisible.found && latestVisible.visible,
      `rows=${latestVisible.rowCount} text=${latestVisible.text}`);

    // Scroll up again, push a live WS message, and click scroll-to-bottom pill
    await page.evaluate(() => {
      const chat = document.getElementById('chat');
      chat.scrollTop = 200;
      chat.dispatchEvent(new Event('scroll'));
    });
    await sleep(120);

    const ws = getWs();
    ws.send(JSON.stringify({ type: 'textDelta', sessionId: sid, delta: '<report>\nLive pushed reply #150\n</report>' }));
    ws.send(JSON.stringify({ type: 'textDone', sessionId: sid }));
    ws.send(JSON.stringify({ type: 'done', sessionId: sid }));
    await sleep(250);

    const pillClicked = await page.evaluate(() => {
      const pill = document.querySelector('.scroll-new-pill:not(.hidden)');
      if (!pill) return false;
      pill.click();
      return true;
    });
    ok(`${label}: scroll-to-bottom pill appeared & clicked on live WS push`, pillClicked);
    await page.waitForFunction(() => {
      const chat = document.getElementById('chat');
      return chat && (chat.scrollHeight - chat.scrollTop - chat.clientHeight) <= 8;
    }, { timeout: 3000 }).catch(() => {});

    const afterPill = await page.evaluate(() => {
      const chat = document.getElementById('chat');
      const rows = [...chat.querySelectorAll('.row')];
      const last = rows[rows.length - 1];
      return {
        distFromBottom: chat.scrollHeight - chat.scrollTop - chat.clientHeight,
        hasLiveMsg: last ? last.textContent.includes('Live pushed reply #150') : false,
        has149: chat.textContent.includes('Assistant msg #149'),
        overflowX: document.documentElement.scrollWidth - document.documentElement.clientWidth,
      };
    });
    ok(`${label}: after pill click, landed at bottom with #149 and live #150`,
      afterPill.distFromBottom <= 8 && afterPill.hasLiveMsg && afterPill.has149 && afterPill.overflowX <= 0,
      JSON.stringify(afterPill));

    if (EVIDENCE_DIR && shotName) {
      mkdirSync(EVIDENCE_DIR, { recursive: true });
      await page.screenshot({ path: join(EVIDENCE_DIR, shotName) });
    }
  } finally {
    await context.close();
  }
}

async function runPendingReconcileRaceScenario(browser) {
  const sidA = 'sess-a';
  const sidB = 'sess-b';
  const dsA = makeDataset(20);
  const dsB = makeDataset(150);
  const { context, page } = await setupHarness(browser, {
    viewport: { width: 1280, height: 800 },
    sessions: [
      { id: sidB, name: 'SessionB', agentName: 'TestBot' },
      { id: sidA, name: 'SessionA', agentName: 'TestBot' },
    ],
    datasets: { [sidA]: dsA, [sidB]: dsB },
    initialCount: 30,
    pageSize: 30,
    reconcileDelayMs: 250, // simulate slow reconcile RTT when switching back to cached SessionB
  });

  try {
    // Switch to SessionA, then switch back to cached SessionB and immediately scroll up
    const switchedA = await page.evaluate(async (s) => {
      const { switchToSession } = await import('/js/sidebar.js');
      switchToSession(s);
      return true;
    }, sidA);
    await sleep(350);
    const switchedB = await page.evaluate(async (s) => {
      const { switchToSession } = await import('/js/sidebar.js');
      switchToSession(s);
      return true;
    }, sidB);
    ok('race: switched A -> cached B', switchedA && switchedB);
    await sleep(10); // while pendingReconcile (250ms RTT) is in flight
    // Immediately trigger scroll-up while pendingReconcile is still in flight
    await page.evaluate(() => {
      const chat = document.getElementById('chat');
      chat.scrollTop = 0;
      chat.dispatchEvent(new Event('scroll'));
    });
    await sleep(500);

    const upOk = await scrollUpAllPages(page, 'User msg #0');
    ok('race: scrolled up all pages after cached switch', upOk);

    const downStats = await scrollDownStepByStep(page);
    const hasLatest = await page.evaluate(() => document.getElementById('chat').textContent.includes('Assistant msg #149'));
    ok('race: scrolling down still reaches latest #149 (no truncated tail)',
      hasLatest && downStats.distFromBottom <= 4,
      `hasLatest=${hasLatest} dist=${downStats.distFromBottom.toFixed(1)}px`);
  } finally {
    await context.close();
  }
}

const browser = await chromium.launch();
try {
  await runPendingReconcileRaceScenario(browser);
  await runViewportScenario(browser, 'desktop', { width: 1280, height: 800 }, 'desktop-bottom-after-scroll.png');
  await runViewportScenario(browser, 'mobile', { width: 390, height: 844 }, 'mobile-bottom-after-scroll.png');
} finally {
  await browser.close();
}

process.exit(failures > 0 ? 1 : 0);
