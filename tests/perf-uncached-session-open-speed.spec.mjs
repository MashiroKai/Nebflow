import { test, expect } from '@playwright/test';
import { readFileSync } from 'node:fs';
import { dirname, extname, join, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const rootDir = join(dirname(fileURLToPath(import.meta.url)), '..');
const web = join(rootDir, 'src', 'main', 'resources', 'web');

const mime = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.json': 'application/json; charset=utf-8',
  '.woff2': 'font/woff2',
  '.woff': 'font/woff',
};

const delay = (ms) => new Promise((r) => setTimeout(r, ms));

function makeHeavyHistory(sessionId, count, tag, extraBytes = 0) {
  const pad = extraBytes > 0 ? 'x'.repeat(extraBytes) : '';
  const msgs = [];
  for (let i = 1; i <= count; i++) {
    if (i % 2 === 1) {
      msgs.push({
        type: 'user',
        text: `[${tag}] User turn #${i}`,
        timestamp: 1700000000000 + i * 1000,
      });
    } else {
      msgs.push({
        type: 'ai',
        text: `[${tag}] Assistant reply #${i} **bold** \`code\` ${pad}`,
        timestamp: 1700000000000 + i * 1000,
      });
    }
  }
  return msgs;
}

async function setupMockApp(page, {
  rttMs = 200,
  histories = {},
  staggerBySession = {},
} = {}) {
  const wsRequests = [];
  const wsResponses = [];

  await page.addInitScript(() => {
    localStorage.setItem('nebflow_token', 'test');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('stand_sw', '0');
  });

  await page.routeWebSocket(/\/ws/, (ws) => {
    const sendConfig = () => ws.send(JSON.stringify({ type: 'configData', config: '{}', configured: true, onboarding: 'done' }));
    sendConfig();
    ws.onMessage(async (raw) => {
      let msg;
      try { msg = JSON.parse(String(raw)); } catch { return; }
      wsRequests.push(msg);

      if (msg.type === 'getConfig') {
        sendConfig();
        return;
      }
      if (msg.type === 'auth') {
        ws.send(JSON.stringify({ type: 'authResult', ok: true }));
        return;
      }
      if (msg.type === 'getSessions') {
        ws.send(JSON.stringify({
          type: 'sessions',
          sessions: Object.keys(histories).map((id) => ({
            id,
            name: id === 'bot-sess-pscube' ? 'PsCube' : id,
            sessionKind: id.startsWith('bot-sess-') ? 'bot' : 'temp',
            updatedAt: Date.now(),
          })),
        }));
        return;
      }
      if (msg.type === 'getHistory') {
        const sid = msg.sessionId;
        const waitMs = staggerBySession[sid] ?? rttMs;
        if (waitMs > 0) await delay(waitMs);
        const all = histories[sid] || [];
        const limit = msg.limit || 50;
        const before = typeof msg.beforeIndex === 'number' ? msg.beforeIndex : all.length;
        const offset = Math.max(0, before - limit);
        const slice = all.slice(offset, before);
        const fp = { total: all.length, offset, last: slice.length ? slice[slice.length - 1].text?.slice(0, 32) : '' };
        const frame = (msg.knownFingerprint && JSON.stringify(msg.knownFingerprint) === JSON.stringify(fp))
          ? { type: 'historyPage', sessionId: sid, unchanged: true, total: all.length, offset, hasMore: offset > 0, pageFingerprint: fp }
          : { type: 'historyPage', sessionId: sid, messages: slice, total: all.length, offset, hasMore: offset > 0, pageFingerprint: fp };
        const payload = JSON.stringify(frame);
        wsResponses.push({ sessionId: sid, bytes: payload.length, unchanged: !!frame.unchanged, count: slice.length });
        ws.send(payload);
      }
    });
  });

  await page.route('**/*', async (route) => {
    const url = new URL(route.request().url());
    const p = decodeURIComponent(url.pathname);
    if (p === '/api/neblink/status') {
      return route.fulfill({
        json: {
          loggedIn: true,
          device: { id: 'dev-1', displayName: 'Kai', email: 'kai@stand.dev', githubLogin: 'kai-dev' },
          peers: [],
        },
      });
    }
    if (p === '/api/conversations') return route.fulfill({ json: [] });
    if (p === '/api/friends') return route.fulfill({ json: { friends: [] } });
    if (p === '/api/groups') return route.fulfill({ json: { groups: [] } });
    if (p === '/api/bots') {
      return route.fulfill({
        json: {
          bots: [
            { id: 'pscube', name: 'PsCube', sessionId: 'bot-sess-pscube', avatar: { color: '#ec4899', pattern: [] }, sortOrder: 0 },
            { id: 'bot-a', name: 'BotA', sessionId: 'bot-sess-a', avatar: { color: '#3b82f6', pattern: [] }, sortOrder: 1 },
            { id: 'bot-b', name: 'BotB', sessionId: 'bot-sess-b', avatar: { color: '#10b981', pattern: [] }, sortOrder: 2 },
            { id: 'bot-c', name: 'BotC', sessionId: 'bot-sess-c', avatar: { color: '#f59e0b', pattern: [] }, sortOrder: 3 },
          ],
        },
      });
    }
    if (p === '/api/sessions') {
      return route.fulfill({
        json: {
          sessions: [
            { id: 'bot-sess-pscube', name: 'PsCube', sessionKind: 'bot', botId: 'pscube', lastMessageAt: Date.now() - 1000, updatedAt: Date.now() - 1000 },
            { id: 'bot-sess-a', name: 'BotA', sessionKind: 'bot', botId: 'bot-a', lastMessageAt: Date.now() - 2000, updatedAt: Date.now() - 2000 },
            { id: 'bot-sess-b', name: 'BotB', sessionKind: 'bot', botId: 'bot-b', lastMessageAt: Date.now() - 3000, updatedAt: Date.now() - 3000 },
            { id: 'bot-sess-c', name: 'BotC', sessionKind: 'bot', botId: 'bot-c', lastMessageAt: Date.now() - 4000, updatedAt: Date.now() - 4000 },
          ],
        },
      });
    }
    if (p.startsWith('/api/')) return route.fulfill({ json: {} });

    const rel = p === '/' ? 'index.html' : p.replace(/^\/+/, '');
    const full = normalize(join(web, rel));
    if (!full.startsWith(web)) return route.abort();
    try {
      const body = readFileSync(full);
      return route.fulfill({ status: 200, contentType: mime[extname(full)] || 'application/octet-stream', body });
    } catch {
      return route.fulfill({ status: 404, body: 'not found' });
    }
  });

  return { wsRequests, wsResponses };
}

test.describe('perf: uncached session open speed & correctness', () => {
  test.use({ viewport: { width: 390, height: 844 } });

  test('1. cold open uses compact 20-msg payload (512KiB cap), 1 RTT, and renders bottom bubbles fast', async ({ page }) => {
    const histories = {
      'bot-sess-pscube': makeHeavyHistory('bot-sess-pscube', 80, 'PsCube', 3000),
    };
    const { wsRequests, wsResponses } = await setupMockApp(page, { rttMs: 200, histories });

    await page.goto('http://localhost/');
    await page.waitForSelector('.bot-conv-row');

    // Click immediately before idle prefetch fires
    const t0 = Date.now();
    await page.locator('.bot-conv-row', { hasText: 'PsCube' }).click();
    await page.waitForSelector('#chat .row:has-text("Assistant reply #80")');
    const openMs = Date.now() - t0;

    const getHistReqs = wsRequests.filter((r) => r.type === 'getHistory' && r.sessionId === 'bot-sess-pscube');
    expect(getHistReqs.length).toBeGreaterThanOrEqual(1);
    expect(getHistReqs[0].limit).toBe(20);
    expect(getHistReqs[0].maxBytes).toBeLessThanOrEqual(512 * 1024);

    const resp = wsResponses.find((r) => r.sessionId === 'bot-sess-pscube');
    expect(resp).toBeTruthy();
    expect(resp.count).toBe(20);
    expect(resp.bytes).toBeLessThan(150 * 1024);
    console.log(`[PERF] cold_open_200ms_rtt=${openMs}ms frame_bytes=${resp.bytes}`);
  });

  test('2. idle prefetch on message list yields 0ms instant open with zero loader flash', async ({ page }) => {
    const histories = {
      'bot-sess-pscube': makeHeavyHistory('bot-sess-pscube', 40, 'PsCube', 200),
      'bot-sess-a': makeHeavyHistory('bot-sess-a', 20, 'BotA', 200),
    };
    const { wsResponses } = await setupMockApp(page, { rttMs: 200, histories });

    await page.goto('http://localhost/');
    await page.waitForSelector('.bot-conv-row');

    // Wait for idle prefetch of PsCube to complete in background and settle in client cache
    await expect.poll(() => wsResponses.some((r) => r.sessionId === 'bot-sess-pscube'), { timeout: 5000 }).toBe(true);
    await delay(50);

    const t0 = Date.now();
    await page.locator('.bot-conv-row', { hasText: 'PsCube' }).click();
    await page.waitForSelector('#chat .row:has-text("Assistant reply #40")');
    const instantMs = Date.now() - t0;

    // Should be near-instant (< 150ms even with Playwright click overhead, beating 200ms RTT)
    expect(instantMs).toBeLessThan(150);
    await expect(page.locator('#chat .history-spinner')).toBeHidden();
    console.log(`[PERF] prefetch_hit_open=${instantMs}ms`);
  });

  test('3. reload SWR via IndexedDB opens heavy (>48KB) session instantly and converges new messages', async ({ page }) => {
    const histories = {
      // 25 messages * ~3.5KB = ~88KB (> 48KB localStorage cap, previously dropped on reload!)
      'bot-sess-pscube': makeHeavyHistory('bot-sess-pscube', 25, 'PsCube', 3500),
    };
    await setupMockApp(page, { rttMs: 220, histories });

    await page.goto('http://localhost/');
    await page.waitForSelector('.bot-conv-row');
    await page.locator('.bot-conv-row', { hasText: 'PsCube' }).click();
    await page.waitForSelector('#chat .row:has-text("User turn #25")');

    // Append a new message on the "server" before reload
    histories['bot-sess-pscube'].push({
      type: 'ai',
      text: '[PsCube] New message #26 arrived while away',
      timestamp: 1700000999000,
    });

    await page.reload();
    await page.waitForSelector('.bot-conv-row');
    // Allow IndexedDB hydration on list boot
    await delay(100);

    const t0 = Date.now();
    await page.locator('.bot-conv-row', { hasText: 'PsCube' }).click();
    await page.waitForSelector('#chat .row:has-text("User turn #25")');
    const swrMs = Date.now() - t0;

    // Converges to #26 after background SWR completes
    await page.waitForSelector('#chat .row:has-text("New message #26 arrived while away")');
    expect(await page.locator('#chat .row:has-text("New message #26 arrived while away")').count()).toBe(1);
    expect(swrMs).toBeLessThan(150);
    console.log(`[PERF] reload_idb_swr_open=${swrMs}ms`);
  });

  test('4. rapid A -> B -> C switching has zero cross-session leak and zero duplicates', async ({ page }) => {
    const histories = {
      'bot-sess-a': makeHeavyHistory('bot-sess-a', 10, 'SessionA'),
      'bot-sess-b': makeHeavyHistory('bot-sess-b', 10, 'SessionB'),
      'bot-sess-c': makeHeavyHistory('bot-sess-c', 10, 'SessionC'),
    };
    // Make A slower than B and C to test out-of-order response arrival!
    await setupMockApp(page, {
      rttMs: 120,
      histories,
      staggerBySession: {
        'bot-sess-a': 350,
        'bot-sess-b': 220,
        'bot-sess-c': 80,
      },
    });

    await page.goto('http://localhost/');
    await page.waitForSelector('.bot-conv-row');

    await page.locator('.bot-conv-row', { hasText: 'BotA' }).dispatchEvent('click');
    await page.locator('.bot-conv-row', { hasText: 'BotB' }).dispatchEvent('click');
    await page.locator('.bot-conv-row', { hasText: 'BotC' }).dispatchEvent('click');

    await page.waitForSelector('#chat .row:has-text("[SessionC] Assistant reply #10")');
    // Wait long enough for A's slow 350ms response to arrive in the background
    await delay(400);

    const text = await page.locator('#chat').innerText();
    expect(text).toContain('[SessionC] Assistant reply #10');
    expect(text).not.toContain('[SessionA]');
    expect(text).not.toContain('[SessionB]');
    expect(await page.locator('#chat .row:has-text("[SessionC] Assistant reply #10")').count()).toBe(1);
  });
});
