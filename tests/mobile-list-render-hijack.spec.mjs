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
  const friends = Array.from({ length: 12 }, (_, i) => ({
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

async function bootApp(page, scenario, { mobile = true, retakeHandler = null } = {}) {
  await page.setViewportSize(mobile ? { width: 390, height: 844 } : { width: 1440, height: 900 });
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
    if (p === '/api/takeover/retake' && method === 'POST') {
      if (retakeHandler) return retakeHandler(route);
      return route.fulfill({ json: { ok: true } });
    }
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

  let activeWs = null;
  await page.routeWebSocket(/\/ws/, (ws) => {
    activeWs = ws;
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
  if (mobile) {
    await page.waitForSelector('body.mobile-layer', { timeout: 15000 });
    await page.locator('#mobile-dock .dock-key[data-dock="messages"]').click();
    await expect(page.locator('.mobile-page.live[data-page="messages"]')).toBeVisible();
    await expect(page.locator('.mobile-page[data-page="messages"] .fm-conv-row').first()).toBeVisible();
  } else {
    await page.waitForSelector('#messages-btn', { timeout: 15000 });
    if (!(await page.locator('#panel-messages.active').count())) {
      await page.locator('#messages-btn').click();
    }
    await expect(page.locator('#panel-messages.active')).toBeVisible();
    await expect(page.locator('#fm-conversations .fm-conv-row').first()).toBeVisible();
  }
  return { getWs: () => activeWs };
}

async function dispatchTouchSwipe(cdp, { x0, y0, x1, y1, steps = 10, stepDelayMs = 12 }) {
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

test.describe('Mobile & desktop message list render hijack fixes', () => {
  test('Mobile 390x844: open swipe row stays open & zero focus hijack under high-frequency pushes, and flushes pending render on close', async ({ browser }) => {
    const context = await browser.newContext({ hasTouch: true, isMobile: true, deviceScaleFactor: 2 });
    const page = await context.newPage();
    const errors = [];
    page.on('pageerror', (e) => errors.push(e.message));
    const scenario = createScenario();
    const { getWs } = await bootApp(page, scenario, { mobile: true });
    const cdp = await context.newCDPSession(page);

    // Track .focus() calls on #fm-conversations rows and nf:bg-agents-updated dispatches
    await page.evaluate(() => {
      window.__nfRowFocusCalls = 0;
      const origFocus = HTMLElement.prototype.focus;
      HTMLElement.prototype.focus = function (...args) {
        if (this.classList && this.classList.contains('fm-conv-row')) {
          window.__nfRowFocusCalls += 1;
        }
        return origFocus.apply(this, args);
      };
      window.__nfBgUpdatedCount = 0;
      window.addEventListener('nf:bg-agents-updated', () => {
        window.__nfBgUpdatedCount += 1;
      });
    });

    // Swipe open Alice row
    const aliceRow = page.locator('#fm-conversations .fm-conv-row', { hasText: 'Alice' }).first();
    const aliceBox = await aliceRow.boundingBox();
    expect(aliceBox).toBeTruthy();

    await dispatchTouchSwipe(cdp, {
      x0: aliceBox.x + aliceBox.width - 24,
      y0: aliceBox.y + aliceBox.height / 2,
      x1: aliceBox.x + aliceBox.width - 170,
      y1: aliceBox.y + aliceBox.height / 2,
      steps: 10,
      stepDelayMs: 12,
    });
    await expect(aliceRow).toHaveClass(/is-open/);

    // Capture DOM node reference & transform before high-frequency background pushes
    await page.evaluate(() => {
      window.__swipedAliceEl = document.querySelector('#fm-conversations .fm-conv-row.is-open');
      window.__nfRowFocusCalls = 0;
    });

    // Trigger high-frequency background events + WS status frames + bot unread change while swipe is open
    const ws = getWs();
    for (let i = 0; i < 8; i++) {
      if (ws) {
        ws.send(JSON.stringify({ type: 'sessionBusyStates', sessions: { 'bot-sess-pscube': i % 2 === 0 } }));
        ws.send(JSON.stringify({ type: 'activeAgents', sessionId: 'bot-sess-pscube', agents: [] }));
      }
      await page.evaluate((idx) => {
        window.dispatchEvent(new CustomEvent('nf:bg-agents-updated', { detail: { sessionId: 'bot-sess-pscube', activeCount: idx % 2, total: 1 } }));
        window.dispatchEvent(new CustomEvent('session-busy', { detail: { sessionId: 'bot-sess-pscube', busy: idx % 2 === 0 } }));
        window.dispatchEvent(new CustomEvent('nf:session-runtime-updated', { detail: { sessionId: 'bot-sess-pscube' } }));
        window.dispatchEvent(new CustomEvent('bot-unread-changed', { detail: { sessionId: 'bot-sess-pscube' } }));
      }, i);
      await page.waitForTimeout(20);
    }

    // Verify row stayed open, same DOM node, zero snap-back, zero focus hijack
    const duringSwipe = await page.evaluate(() => {
      const cur = document.querySelector('#fm-conversations .fm-conv-row.is-open');
      const content = cur?.querySelector('.conv-swipe-content');
      return {
        sameNode: cur === window.__swipedAliceEl,
        isOpen: Boolean(cur && cur.classList.contains('is-open')),
        transform: content ? content.style.transform : '',
        focusCalls: window.__nfRowFocusCalls,
      };
    });
    expect(duringSwipe.sameNode).toBe(true);
    expect(duringSwipe.isOpen).toBe(true);
    expect(duringSwipe.transform).toContain('translate3d(-');
    expect(duringSwipe.focusCalls).toBe(0);

    // Verify updateBgAgentIndicator dedupes identical (sid, count, total) dispatches
    const bgDedupe = await page.evaluate(async () => {
      const { updateBgAgentIndicator } = await import('/js/main/bgAgents.js');
      window.__nfBgUpdatedCount = 0;
      updateBgAgentIndicator();
      updateBgAgentIndicator();
      updateBgAgentIndicator();
      return window.__nfBgUpdatedCount;
    });
    expect(bgDedupe).toBeLessThanOrEqual(1);

    // Trigger a data change (manual unread on c-friend-1) while swipe is open -> deferred by pendingListRender
    await page.evaluate(async () => {
      const { setManualUnread, convItemKey } = await import('/js/components/convSwipeActions.js');
      setManualUnread(convItemKey('conv', 'c-friend-1'), true);
      window.dispatchEvent(new CustomEvent('bot-unread-changed', { detail: {} }));
    });
    // Still open -> badge for c-friend-1 not yet rendered
    const friend1Row = page.locator('#fm-conversations .fm-conv-row[data-conversation-id="c-friend-1"]');
    await expect(friend1Row.locator('.fm-row-badge')).toHaveCount(0);

    // Close swipe menu -> pendingListRender flushes automatically and updates c-friend-1 in-place
    await page.evaluate(() => {
      const openRow = document.querySelector('#fm-conversations .fm-conv-row.is-open');
      openRow?.__closeSwipe?.(false);
    });
    await expect(aliceRow).not.toHaveClass(/is-open/);
    await expect(friend1Row.locator('.fm-row-badge')).toHaveText('1');
    expect(await page.evaluate(() => document.querySelector('#fm-conversations .fm-conv-row[data-conversation-id="c-friend-0"]') === window.__swipedAliceEl)).toBe(true);

    expect(errors).toEqual([]);
    await context.close();
  });

  test('Mobile 390x844: pointercancel past 38% threshold keeps swipe open instead of snapping back', async ({ browser }) => {
    const context = await browser.newContext({ hasTouch: true, isMobile: true, deviceScaleFactor: 2 });
    const page = await context.newPage();
    const errors = [];
    page.on('pageerror', (e) => errors.push(e.message));
    const scenario = createScenario();
    await bootApp(page, scenario, { mobile: true });

    const aliceRow = page.locator('#fm-conversations .fm-conv-row', { hasText: 'Alice' }).first();
    const box = await aliceRow.boundingBox();
    expect(box).toBeTruthy();

    await page.evaluate(({ x, y }) => {
      const row = document.querySelector('#fm-conversations .fm-conv-row[data-conversation-id="c-friend-0"]');
      row.dispatchEvent(new PointerEvent('pointerdown', { bubbles: true, pointerId: 7, pointerType: 'touch', clientX: x, clientY: y, button: 0 }));
      row.dispatchEvent(new PointerEvent('pointermove', { bubbles: true, pointerId: 7, pointerType: 'touch', clientX: x - 20, clientY: y, button: 0 }));
      row.dispatchEvent(new PointerEvent('pointermove', { bubbles: true, pointerId: 7, pointerType: 'touch', clientX: x - 140, clientY: y, button: 0 }));
      row.dispatchEvent(new PointerEvent('pointercancel', { bubbles: true, pointerId: 7, pointerType: 'touch', clientX: x - 140, clientY: y, button: 0 }));
    }, { x: box.x + box.width - 24, y: box.y + box.height / 2 });

    await expect(aliceRow).toHaveClass(/is-open/);
    expect(errors).toEqual([]);
    await context.close();
  });

  test('Desktop 1440x900: in-place row reuse, no pointer focus hijack, and takeoverModal hides inside 10s reloadOnce debounce', async ({ browser }) => {
    const context = await browser.newContext();
    const page = await context.newPage();
    const errors = [];
    page.on('pageerror', (e) => errors.push(e.message));
    const scenario = createScenario();
    const { getWs } = await bootApp(page, scenario, { mobile: false });

    // Verify in-place DOM reuse & pointer modality non-hijack on desktop
    await page.evaluate(() => {
      window.__desktopFocusCalls = 0;
      const origFocus = HTMLElement.prototype.focus;
      HTMLElement.prototype.focus = function (...args) {
        if (this.classList && this.classList.contains('fm-conv-row')) {
          window.__desktopFocusCalls += 1;
        }
        return origFocus.apply(this, args);
      };
      window.__desktopAliceEl = document.querySelector('#fm-conversations .fm-conv-row[data-conversation-id="c-friend-0"]');
      // Simulate pointer focus on row
      document.documentElement.dataset.nfModality = 'pointer';
      origFocus.call(window.__desktopAliceEl);
      window.__desktopFocusCalls = 0;
    });

    await page.evaluate(async () => {
      const { setManualUnread, convItemKey } = await import('/js/components/convSwipeActions.js');
      setManualUnread(convItemKey('conv', 'c-friend-0'), true);
      window.dispatchEvent(new CustomEvent('bot-unread-changed', { detail: {} }));
    });

    const desktopCheck = await page.evaluate(() => ({
      sameNode: document.querySelector('#fm-conversations .fm-conv-row[data-conversation-id="c-friend-0"]') === window.__desktopAliceEl,
      focusCalls: window.__desktopFocusCalls,
      badge: document.querySelector('#fm-conversations .fm-conv-row[data-conversation-id="c-friend-0"] .fm-row-badge')?.textContent || '',
    }));
    expect(desktopCheck.sameNode).toBe(true);
    expect(desktopCheck.focusCalls).toBe(0);
    expect(desktopCheck.badge).toBe('1');

    // Verify takeoverModal hides immediately inside 10s reloadOnce debounce window
    await page.evaluate(() => {
      sessionStorage.setItem('stand_takeover_reload_at', String(Date.now()));
    });
    const ws = getWs();
    expect(ws).toBeTruthy();
    ws.send(JSON.stringify({ type: 'takeover', reason: 'other-device', at: Date.now() }));
    await expect(page.locator('#takeover-box')).toBeVisible();

    await page.locator('#takeover-retake').click();
    await expect(page.locator('#takeover-box')).toBeHidden();
    await expect(page.locator('#modal-overlay')).not.toHaveClass(/on/);
    await expect(page.locator('#modal-overlay')).not.toHaveClass(/takeover-live/);

    expect(errors).toEqual([]);
    await context.close();
  });
});
