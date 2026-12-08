import { test, expect } from '@playwright/test';
import { readFileSync } from 'node:fs';
import { dirname, extname, join, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const rootDir = join(dirname(fileURLToPath(import.meta.url)), '..');
const web = join(rootDir, 'src', 'main', 'resources', 'web');
test.use({ hasTouch: true, isMobile: true, deviceScaleFactor: 2 });

const mime = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.json': 'application/json; charset=utf-8',
};

function createScenario() {
  const bots = [
    {
      id: 'bot-pscube',
      name: 'PsCube',
      intro: '几何与建模助手',
      sessionId: 'bot-sess-pscube',
      avatar: { color: '#3b82f6', pattern: [] },
      isDefault: false,
      projectIds: [],
      plugins: [],
      updatedAt: 1700000005000,
    },
  ];
  const friends = Array.from({ length: 16 }, (_, i) => ({
    userId: `u-friend-${i}`,
    neblinkId: `friend-${i}`,
    name: i === 0 ? 'Alice' : `联系人 ${i}`,
    avatarUrl: '',
    since: Date.now() - 86400e3 - i * 1000,
  }));
  const conversations = friends.map((f, i) => ({
    conversationId: `c-friend-${i}`,
    friend: f,
    lastMessage: {
      id: 100 + i,
      senderId: f.userId,
      kind: 'text',
      body: `消息预览 ${i}`,
      createdAt: Date.now() - (i + 1) * 60e3,
    },
    unreadCount: 0,
    pendingAskCount: 0,
  }));
  const messages = Object.fromEntries(
    conversations.map((c) => [c.conversationId, [c.lastMessage]]),
  );
  return { bots, friends, conversations, messages };
}

async function bootMobile(page, scenario) {
  await page.setViewportSize({ width: 390, height: 844 });
  await page.addInitScript((mockData) => {
    localStorage.setItem('nebflow_token', 'test');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('stand_sw', '0');
    localStorage.setItem('nebflow_theme', 'light');
    localStorage.setItem('nebflow_mock_social', JSON.stringify(mockData));
  }, {
    friends: scenario.friends,
    incoming: [],
    outgoing: [],
    conversations: scenario.conversations,
    messages: scenario.messages,
  });

  await page.route('**/*', async (route) => {
    const url = new URL(route.request().url());
    const p = decodeURIComponent(url.pathname);
    const method = route.request().method();

    if (p === '/api/neblink/status') {
      return route.fulfill({
        json: {
          loggedIn: true,
          device: { id: 'dev-1', displayName: 'Kai', email: 'kai@stand.dev', githubLogin: 'kai-dev' },
          peers: [],
        },
      });
    }
    if (p === '/api/projects') return route.fulfill({ json: { projects: [] } });
    if (p === '/api/plugins') return route.fulfill({ json: { plugins: [], rejected: [] } });
    if (p === '/api/models') return route.fulfill({ json: { models: [{ ref: 'openai/gpt-5', label: 'GPT-5' }] } });
    if (p === '/api/bots' && method === 'GET') return route.fulfill({ json: { bots: scenario.bots } });
    if (p === '/api/onboarding/v2') return route.fulfill({ json: { state: 'done', configured: true, profileSaved: true } });
    if (p === '/api/friends') return route.fulfill({ json: { friends: scenario.friends, incoming: [], outgoing: [] } });
    if (p === '/api/conversations') return route.fulfill({ json: scenario.conversations });
    const msgMatch = /^\/api\/conversations\/([^/]+)\/messages$/.exec(p);
    if (msgMatch) return route.fulfill({ json: scenario.messages[msgMatch[1]] || [] });
    if (p.startsWith('/api/') || p.startsWith('/agents/')) return route.fulfill({ json: {} });

    const reqPath = p === '/' ? '/index.html' : p;
    const file = normalize(join(web, reqPath));
    if (!file.startsWith(web)) return route.fulfill({ status: 403 });
    try {
      return route.fulfill({
        status: 200,
        contentType: mime[extname(file)] || 'application/octet-stream',
        body: readFileSync(file),
      });
    } catch {
      return route.fulfill({ status: 404 });
    }
  });

  await page.routeWebSocket(/\/ws/, (ws) => {
    ws.onMessage((raw) => {
      let msg;
      try { msg = JSON.parse(String(raw)); } catch { return; }
      if (msg.type === 'getConfig') {
        ws.send(JSON.stringify({
          type: 'configData',
          config: '{"features":{"friends":true},"llm":{"providers":{"openai":{}}}}',
          configured: true,
        }));
      } else if (msg.type === 'getHistory') {
        ws.send(JSON.stringify({
          type: 'historyPage',
          sessionId: msg.sessionId,
          messages: [{ type: 'ai', text: `当前会话：${msg.sessionId}`, timestamp: 1700000000001 }],
          total: 1,
          offset: 0,
          hasMore: false,
        }));
      } else if (msg.type === 'listEventTasks') {
        ws.send(JSON.stringify({
          type: 'eventTaskList',
          tasks: [],
          legacyTasks: [],
          botId: msg.botId || null,
          sessionId: msg.sessionId || null,
        }));
      }
    });
  });

  await page.goto('http://localhost/');
  await page.waitForSelector('body.mobile-layer', { timeout: 15000 });
  await page.locator('#mobile-dock .dock-key[data-dock="messages"]').click();
  await expect(page.locator('.mobile-page.live[data-page="messages"]')).toBeVisible();
  await expect(page.locator('.mobile-page[data-page="messages"] .fm-conv-row').first()).toBeVisible();
}

async function dispatchRealTouchSwipe(cdp, { x0, y0, x1, y1, steps = 12, stepDelayMs = 16 }) {
  await cdp.send('Input.dispatchTouchEvent', {
    type: 'touchStart',
    touchPoints: [{ x: Math.round(x0), y: Math.round(y0), id: 1 }],
  });
  for (let i = 1; i <= steps; i++) {
    const t = i / steps;
    await cdp.send('Input.dispatchTouchEvent', {
      type: 'touchMove',
      touchPoints: [{ x: Math.round(x0 + (x1 - x0) * t), y: Math.round(y0 + (y1 - y0) * t), id: 1 }],
    });
    if (stepDelayMs > 0) await new Promise((r) => setTimeout(r, stepDelayMs));
  }
  await cdp.send('Input.dispatchTouchEvent', {
    type: 'touchEnd',
    touchPoints: [],
  });
}

test('Mobile horizontal swipe priority: diagonal swipes win over vertical scroll, pure vertical scroll stays smooth', async ({ page }) => {
  const errors = [];
  page.on('pageerror', (e) => errors.push(e.message));
  const scenario = createScenario();
  await bootMobile(page, scenario);

  const cdp = await page.context().newCDPSession(page);

  // Confirm messages list is vertically scrollable (find the real scroller element)
  const scrollMetrics = await page.evaluate(() => {
    const pageEl = document.querySelector('.mobile-page.live[data-page="messages"]');
    const candidates = pageEl ? [pageEl, ...pageEl.querySelectorAll('*')] : [];
    const scroller = candidates.find((el) => {
      const oy = getComputedStyle(el).overflowY;
      return (oy === 'auto' || oy === 'scroll' || oy === 'overlay') && el.scrollHeight > el.clientHeight + 50;
    }) || pageEl?.querySelector('#fm-conversations, .mobile-page-body');
    window.__nfTestScroller = scroller;
    return {
      id: scroller?.id || scroller?.className || '',
      scrollHeight: scroller?.scrollHeight || 0,
      clientHeight: scroller?.clientHeight || 0,
      scrollTop: scroller?.scrollTop || 0,
    };
  });
  expect(scrollMetrics.scrollHeight).toBeGreaterThan(scrollMetrics.clientHeight + 50);

  // Track pointercancel events on the messages scroller
  await page.evaluate(() => {
    window.__nfTestPointerCancels = 0;
    window.__nfTestScroller?.addEventListener('pointercancel', () => {
      window.__nfTestPointerCancels += 1;
    }, true);
  });

  // 1. Diagonal left-swipe on Alice row (dx = -130, dy = 110 -> |dy| ≈ 0.85 * |dx|)
  // Must lock horizontal, open swipe actions, 0 pointercancel, and NOT scroll vertically
  const aliceRow = page.locator('.mobile-page[data-page="messages"] .fm-conv-row', { hasText: 'Alice' }).first();
  const aliceBox = await aliceRow.boundingBox();
  expect(aliceBox).toBeTruthy();

  await dispatchRealTouchSwipe(cdp, {
    x0: aliceBox.x + aliceBox.width - 30,
    y0: aliceBox.y + aliceBox.height / 2,
    x1: aliceBox.x + aliceBox.width - 160,
    y1: aliceBox.y + aliceBox.height / 2 + 110,
    steps: 12,
    stepDelayMs: 14,
  });

  await expect(page.locator('.conv-swipe-item.is-open').first()).toBeVisible();
  const afterDiagLeft = await page.evaluate(() => ({
    scrollTop: window.__nfTestScroller?.scrollTop || 0,
    cancels: window.__nfTestPointerCancels || 0,
  }));
  expect(afterDiagLeft.cancels).toBe(0);
  expect(Math.abs(afterDiagLeft.scrollTop - scrollMetrics.scrollTop)).toBeLessThanOrEqual(2);

  // Tap another row to enter conversation (pointerdown dismisses the open swipe row)
  const targetRow = page.locator('.mobile-page[data-page="messages"] .fm-conv-row', { hasText: '联系人 1' }).first();
  await targetRow.click();
  await expect(page.locator('.mobile-page.live[data-page="conversation"]')).toBeVisible();
  expect(await page.evaluate(() => window.__nfMobileNav?.stack)).toEqual(['messages', 'conversation']);

  // 2. Diagonal left-edge right-swipe back (x0=14 -> x1=134, y0=400 -> y1=495; dx=120, dy=95)
  // Previously blocked by LOCK_RATIO=1.4; now must reliably navigate back
  await dispatchRealTouchSwipe(cdp, {
    x0: 14,
    y0: 400,
    x1: 134,
    y1: 495,
    steps: 12,
    stepDelayMs: 14,
  });
  await expect(page.locator('.mobile-page.live[data-page="messages"]')).toBeVisible();
  expect(await page.evaluate(() => window.__nfMobileNav?.stack)).toEqual(['messages']);

  // 3. Pure vertical swipe on messages list (dx=3, dy=-300)
  // Must scroll vertically without opening any swipe-action row
  const scrollBeforeVert = await page.evaluate(() => window.__nfTestScroller?.scrollTop || 0);
  await dispatchRealTouchSwipe(cdp, {
    x0: 200,
    y0: 560,
    x1: 203,
    y1: 260,
    steps: 14,
    stepDelayMs: 14,
  });
  await page.waitForTimeout(150);
  const scrollAfterVert = await page.evaluate(() => window.__nfTestScroller?.scrollTop || 0);
  expect(scrollAfterVert).toBeGreaterThan(scrollBeforeVert + 80);
  await expect(page.locator('.conv-swipe-item.is-open')).toHaveCount(0);

  expect(errors).toEqual([]);
});
