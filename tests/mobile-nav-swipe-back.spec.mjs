import { test, expect } from '@playwright/test';
import { readFileSync } from 'node:fs';
import { dirname, extname, join, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const rootDir = join(dirname(fileURLToPath(import.meta.url)), '..');
const web = join(rootDir, 'src', 'main', 'resources', 'web');
test.use({ deviceScaleFactor: 1 });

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

  const sessions = [
    {
      id: 'bot-sess-pscube',
      name: 'PsCube',
      sessionKind: 'bot',
      lastPreview: '已就绪，随时开始',
      lastMessageAt: 1700000005000,
      updatedAt: 1700000005000,
    },
    {
      id: 'temp-sess-1',
      name: '临时会话 · 方案讨论',
      sessionKind: 'temp',
      lastPreview: '临时草稿内容',
      lastMessageAt: 1700000004000,
      updatedAt: 1700000004000,
    },
  ];

  const eventTasks = [
    {
      id: 'et-pscube-1',
      title: 'PsCube 每日模型检查',
      content: '每天检查网格拓扑',
      targetSessionId: 'bot-sess-pscube',
      botId: 'bot-pscube',
      kind: 'scheduled',
      triggerSpec: { type: 'scheduled', triggerAt: 1800000000000, repeat: 'daily' },
      status: 'running',
      nextTriggerAt: 1800000000000,
      createdAt: 1700000000000,
      updatedAt: 1700000000000,
    },
  ];

  return { bots, sessions, eventTasks, historyRequests: [] };
}

async function bootMobile(page, scenario) {
  await page.setViewportSize({ width: 390, height: 844 });
  await page.addInitScript(() => {
    localStorage.setItem('nebflow_token', 'test');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('stand_sw', '0');
    localStorage.setItem('nebflow_theme', 'light');
    localStorage.setItem('nebflow_mock_social', JSON.stringify({
      friends: [
        { userId: 'u-alice', neblinkId: 'alice', name: 'Alice', avatarUrl: '', since: Date.now() - 86400e3 },
      ],
      incoming: [],
      outgoing: [],
      conversations: [
        {
          conversationId: 'c-alice',
          friend: { userId: 'u-alice', neblinkId: 'alice', name: 'Alice', avatarUrl: '' },
          lastMessage: { id: 101, senderId: 'u-alice', kind: 'text', body: '你好，记得看下方案', createdAt: Date.now() - 60e3 },
          unreadCount: 0,
          pendingAskCount: 0,
        },
      ],
      messages: {
        'c-alice': [
          { id: 101, senderId: 'u-alice', kind: 'text', body: '你好，记得看下方案', createdAt: Date.now() - 60e3 },
        ],
      },
    }));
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
    if (p === '/api/bots' && method === 'GET') {
      return route.fulfill({ json: { bots: scenario.bots } });
    }
    if (p === '/api/onboarding/v2') {
      return route.fulfill({ json: { state: 'done', configured: true, profileSaved: true } });
    }
    if (p === '/api/friends') {
      return route.fulfill({
        json: {
          friends: [
            { userId: 'u-alice', neblinkId: 'alice', name: 'Alice', avatarUrl: '', since: Date.now() - 86400e3 },
          ],
          incoming: [],
          outgoing: [],
        },
      });
    }
    if (p === '/api/conversations') {
      return route.fulfill({
        json: [
          {
            conversationId: 'c-alice',
            friend: { userId: 'u-alice', neblinkId: 'alice', name: 'Alice', avatarUrl: '' },
            lastMessage: { id: 101, senderId: 'u-alice', kind: 'text', body: '你好，记得看下方案', createdAt: Date.now() - 60e3 },
            unreadCount: 0,
            pendingAskCount: 0,
          },
        ],
      });
    }
    if (p === '/api/conversations/c-alice/messages') {
      return route.fulfill({
        json: [
          { id: 101, senderId: 'u-alice', kind: 'text', body: '你好，记得看下方案', createdAt: Date.now() - 60e3 },
        ],
      });
    }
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
    const sendConfig = () =>
      ws.send(JSON.stringify({
        type: 'configData',
        config: '{"features":{"friends":true},"llm":{"providers":{"openai":{}}}}',
        configured: true,
      }));

    ws.onMessage((raw) => {
      let msg;
      try { msg = JSON.parse(String(raw)); } catch { return; }
      if (msg.type === 'getConfig') sendConfig();
      else if (msg.type === 'getHistory') {
        scenario.historyRequests.push(msg.sessionId);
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
          tasks: scenario.eventTasks,
          legacyTasks: [],
          botId: msg.botId || null,
          sessionId: msg.sessionId || null,
        }));
      } else if (msg.type === 'listScheduledTasks') {
        ws.send(JSON.stringify({ type: 'scheduledTaskList', tasks: [], sessionId: msg.sessionId || '' }));
      } else if (msg.type === 'listAgents' || msg.type === 'getActiveAgents') {
        ws.send(JSON.stringify({ type: 'activeAgents', agents: [] }));
      }
    });

    ws.send(JSON.stringify({ type: 'serverConfig', version: 'test', thinkMode: 'medium', thinking: 'medium' }));
    sendConfig();
    ws.send(JSON.stringify({
      type: 'sessionList',
      activeId: 'bot-sess-pscube',
      sessions: scenario.sessions,
    }));
  });

  await page.goto('http://127.0.0.1:4173/', { waitUntil: 'domcontentloaded' });
  await page.waitForSelector('#mobile-dock', { timeout: 10000 });
  await page.waitForSelector('.mobile-page.live[data-page="messages"]', { timeout: 10000 });
}

async function dispatchSwipe(page, { x0, y0, x1, y1, steps = 8, stepDelayMs = 12, pointerType = 'touch' }) {
  await page.evaluate(
    async ({ x0, y0, x1, y1, steps, stepDelayMs, pointerType }) => {
      const target = document.elementFromPoint(x0, y0) || document.body;
      const pid = 42;
      const fire = (type, x, y) => {
        target.dispatchEvent(new PointerEvent(type, {
          pointerId: pid,
          pointerType,
          isPrimary: true,
          button: 0,
          buttons: type === 'pointerup' ? 0 : 1,
          clientX: x,
          clientY: y,
          bubbles: true,
          cancelable: true,
        }));
      };
      fire('pointerdown', x0, y0);
      for (let i = 1; i <= steps; i++) {
        const t = i / steps;
        fire('pointermove', x0 + (x1 - x0) * t, y0 + (y1 - y0) * t);
        if (stepDelayMs > 0) await new Promise((r) => setTimeout(r, stepDelayMs));
      }
      fire('pointerup', x1, y1);
    },
    { x0, y0, x1, y1, steps, stepDelayMs, pointerType },
  );
}

test('Mobile: clicking Messages tab inside any conversation returns to messages list', async ({ page }) => {
  const errors = [];
  page.on('pageerror', (e) => errors.push(e.message));
  const scenario = createScenario();
  await bootMobile(page, scenario);

  // 1. Bot conversation -> click Messages tab -> returns to messages list
  const botRow = page.locator('.mobile-page[data-page="messages"] .fm-conv-row', { hasText: 'PsCube' }).first();
  await expect(botRow).toBeVisible();
  await botRow.click();
  await expect(page.locator('#main')).toBeVisible();
  expect(await page.evaluate(() => window.__nfMobileNav?.stack)).toEqual(['messages', 'chat']);

  await page.locator('#mobile-dock .dock-key[data-dock="messages"]').click();
  await expect(page.locator('.mobile-page.live[data-page="messages"]')).toBeVisible();
  expect(await page.evaluate(() => window.__nfMobileNav?.stack)).toEqual(['messages']);
  await expect(page.locator('#mobile-dock .dock-key[data-dock="messages"]')).toHaveClass(/active/);

  // 2. Clicking Messages tab while already at messages list stays stable
  await page.locator('#mobile-dock .dock-key[data-dock="messages"]').click();
  await expect(page.locator('.mobile-page.live[data-page="messages"]')).toBeVisible();
  expect(await page.evaluate(() => window.__nfMobileNav?.stack)).toEqual(['messages']);

  // 3. Temporary session -> click Messages tab -> returns to messages list
  const tempRow = page.locator('.mobile-page[data-page="messages"] .fm-conv-row', { hasText: '临时会话' }).first();
  await expect(tempRow).toBeVisible();
  await tempRow.click();
  expect(await page.evaluate(() => window.__nfMobileNav?.stack)).toEqual(['messages', 'chat']);
  await page.locator('#mobile-dock .dock-key[data-dock="messages"]').click();
  await expect(page.locator('.mobile-page.live[data-page="messages"]')).toBeVisible();
  expect(await page.evaluate(() => window.__nfMobileNav?.stack)).toEqual(['messages']);

  // 4. Friend DM -> click Messages tab -> returns to messages list
  const aliceRow = page.locator('.mobile-page[data-page="messages"] .fm-conv-row', { hasText: 'Alice' }).first();
  await expect(aliceRow).toBeVisible();
  await aliceRow.click();
  await expect(page.locator('.mobile-page.live[data-page="conversation"]')).toBeVisible();
  expect(await page.evaluate(() => window.__nfMobileNav?.stack)).toEqual(['messages', 'conversation']);

  await page.locator('#mobile-dock .dock-key[data-dock="messages"]').click();
  await expect(page.locator('.mobile-page.live[data-page="messages"]')).toBeVisible();
  expect(await page.evaluate(() => window.__nfMobileNav?.stack)).toEqual(['messages']);

  expect(errors).toEqual([]);
});

test('Mobile: unified left-edge right-swipe back across conversations, subpages, overlays, and anti-false-triggers', async ({ page }) => {
  const errors = [];
  page.on('pageerror', (e) => errors.push(e.message));
  const scenario = createScenario();
  await bootMobile(page, scenario);

  // 1. Bot conversation (#main): left-edge right-swipe (x=12 -> x=140) returns to messages list
  await page.locator('.mobile-page[data-page="messages"] .fm-conv-row', { hasText: 'PsCube' }).first().click();
  expect(await page.evaluate(() => window.__nfMobileNav?.stack)).toEqual(['messages', 'chat']);

  // Anti-false-trigger A: mid-screen swipe (x=180 -> x=300) does NOT go back
  await dispatchSwipe(page, { x0: 180, y0: 420, x1: 300, y1: 424 });
  expect(await page.evaluate(() => window.__nfMobileNav?.stack)).toEqual(['messages', 'chat']);

  // Anti-false-trigger B: vertical scroll from left edge (x=16, y=300 -> x=20, y=520) does NOT go back
  await dispatchSwipe(page, { x0: 16, y0: 300, x1: 20, y1: 520 });
  expect(await page.evaluate(() => window.__nfMobileNav?.stack)).toEqual(['messages', 'chat']);

  // Anti-false-trigger C: slow sub-threshold swipe (x=12 -> x=42 over 320ms) does NOT go back
  await dispatchSwipe(page, { x0: 12, y0: 420, x1: 42, y1: 422, steps: 8, stepDelayMs: 40 });
  expect(await page.evaluate(() => window.__nfMobileNav?.stack)).toEqual(['messages', 'chat']);

  // Valid left-edge right-swipe (x=12 -> x=140) -> returns to messages list
  await dispatchSwipe(page, { x0: 12, y0: 420, x1: 140, y1: 425 });
  await expect(page.locator('.mobile-page.live[data-page="messages"]')).toBeVisible();
  expect(await page.evaluate(() => window.__nfMobileNav?.stack)).toEqual(['messages']);

  // 2. Friend DM conversation: left-edge right-swipe returns to messages list
  await page.locator('.mobile-page[data-page="messages"] .fm-conv-row', { hasText: 'Alice' }).first().click();
  await expect(page.locator('.mobile-page.live[data-page="conversation"]')).toBeVisible();
  await dispatchSwipe(page, { x0: 12, y0: 420, x1: 140, y1: 425 });
  await expect(page.locator('.mobile-page.live[data-page="messages"]')).toBeVisible();
  expect(await page.evaluate(() => window.__nfMobileNav?.stack)).toEqual(['messages']);

  // 3. Multi-layer nested: messages -> Bot conversation -> reminder subpage -> 2x left-edge swipe back layer by layer
  await page.locator('.mobile-page[data-page="messages"] .fm-conv-row', { hasText: 'PsCube' }).first().click();
  await expect(page.locator('#bot-mobile-topbar-pill')).toBeVisible();
  await page.locator('#bot-mobile-topbar-pill [data-bot-action="auto-tasks"]').click();
  await expect(page.locator('.mobile-page.live[data-page="reminder"]')).toBeVisible();
  expect(await page.evaluate(() => window.__nfMobileNav?.stack)).toEqual(['messages', 'chat', 'reminder']);

  // First swipe: reminder -> chat
  await dispatchSwipe(page, { x0: 14, y0: 420, x1: 140, y1: 422 });
  expect(await page.evaluate(() => window.__nfMobileNav?.stack)).toEqual(['messages', 'chat']);

  // Second swipe: chat -> messages
  await dispatchSwipe(page, { x0: 14, y0: 420, x1: 140, y1: 422 });
  await expect(page.locator('.mobile-page.live[data-page="messages"]')).toBeVisible();
  expect(await page.evaluate(() => window.__nfMobileNav?.stack)).toEqual(['messages']);

  // 4. Unified subpages & standalone overlays: Workbench -> Settings & Favorites
  await page.locator('#mobile-dock .dock-key[data-dock="workbench"]').click();
  await expect(page.locator('.mobile-page.live[data-page="workbench"]')).toBeVisible();

  // Settings subpage -> left-edge swipe -> returns to workbench
  await page.locator('.mf-hub-row[data-hub-page="settings"]').click();
  await expect(page.locator('.mobile-page.live[data-page="settings"]')).toBeVisible();
  await dispatchSwipe(page, { x0: 12, y0: 420, x1: 140, y1: 422 });
  await expect(page.locator('.mobile-page.live[data-page="workbench"]')).toBeVisible();

  // Favorites overlay (#canvas-fav-page) -> left-edge swipe -> closes favorites
  await page.locator('.mf-hub-row[data-hub-page="favorites"]').click();
  await expect(page.locator('#canvas-fav-page.is-open')).toBeVisible();
  await dispatchSwipe(page, { x0: 12, y0: 420, x1: 140, y1: 422 });
  await expect(page.locator('#canvas-fav-page')).toHaveCount(0);

  // Horizontal scroll container with scrollLeft > 0 does NOT trigger edge swipe back
  await page.locator('.mf-hub-row[data-hub-page="settings"]').click();
  await expect(page.locator('.mobile-page.live[data-page="settings"]')).toBeVisible();
  await page.evaluate(() => {
    const body = document.querySelector('.mobile-page.live[data-page="settings"] .mobile-page-body');
    const hbox = document.createElement('div');
    hbox.id = 'test-hscroll-box';
    hbox.style.cssText = 'position:fixed;left:0;top:300px;width:200px;height:80px;overflow-x:auto;z-index:50;';
    const inner = document.createElement('div');
    inner.style.cssText = 'width:800px;height:60px;';
    hbox.appendChild(inner);
    body.appendChild(hbox);
    hbox.scrollLeft = 120;
  });
  await dispatchSwipe(page, { x0: 12, y0: 340, x1: 140, y1: 342 });
  await expect(page.locator('.mobile-page.live[data-page="settings"]')).toBeVisible();
  await page.evaluate(() => document.getElementById('test-hscroll-box')?.remove());
  await dispatchSwipe(page, { x0: 12, y0: 420, x1: 140, y1: 422 });
  await expect(page.locator('.mobile-page.live[data-page="workbench"]')).toBeVisible();

  // 5. Message list left-swipe actions (convSwipeActions) still work without conflict
  await page.locator('#mobile-dock .dock-key[data-dock="messages"]').click();
  await expect(page.locator('.mobile-page.live[data-page="messages"]')).toBeVisible();
  const aliceBox = await page.locator('.mobile-page[data-page="messages"] .fm-conv-row', { hasText: 'Alice' }).first().boundingBox();
  expect(aliceBox).toBeTruthy();
  await dispatchSwipe(page, {
    x0: aliceBox.x + aliceBox.width - 30,
    y0: aliceBox.y + aliceBox.height / 2,
    x1: aliceBox.x + 40,
    y1: aliceBox.y + aliceBox.height / 2,
    steps: 6,
    stepDelayMs: 10,
  });
  await expect(page.locator('.conv-swipe-item.is-open').first()).toBeVisible();

  expect(errors).toEqual([]);
});

test('Mobile: browser popstate guard, multi-layer back parity, widened 40px hotspot, and no bot reply avatar', async ({ page }) => {
  const errors = [];
  page.on('pageerror', (err) => errors.push(err.message));

  const scenario = createScenario();
  await bootMobile(page, scenario);
  const baseUrl = page.url();

  // 1. CSS overscroll-behavior-x: none on mobile-layer & html
  const overscroll = await page.evaluate(() => ({
    html: getComputedStyle(document.documentElement).overscrollBehaviorX,
    body: getComputedStyle(document.body).overscrollBehaviorX,
    pages: getComputedStyle(document.getElementById('mobile-pages')).overscrollBehaviorX,
  }));
  expect(overscroll).toEqual({ html: 'none', body: 'none', pages: 'none' });

  // 2. Browser popstate guard: messages -> chat -> reminder -> 2x goBack() pops layer-by-layer without leaving app
  await page.locator('.mobile-page[data-page="messages"] .fm-conv-row', { hasText: 'PsCube' }).first().click();
  await expect(page.locator('#bot-mobile-topbar-pill')).toBeVisible();
  await page.locator('#bot-mobile-topbar-pill [data-bot-action="auto-tasks"]').click();
  await expect(page.locator('.mobile-page.live[data-page="reminder"]')).toBeVisible();
  expect(await page.evaluate(() => window.__nfMobileNav?.stack)).toEqual(['messages', 'chat', 'reminder']);
  expect(await page.evaluate(() => window.history.state?.__nfMobileBackSentinel)).toBe(true);

  await page.goBack();
  await page.waitForTimeout(80);
  expect(await page.evaluate(() => window.__nfMobileNav?.stack)).toEqual(['messages', 'chat']);
  expect(page.url()).toBe(baseUrl);
  expect(await page.evaluate(() => window.history.state?.__nfMobileBackSentinel)).toBe(true);

  await page.goBack();
  await page.waitForTimeout(80);
  expect(await page.evaluate(() => window.__nfMobileNav?.stack)).toEqual(['messages']);
  expect(page.url()).toBe(baseUrl);
  expect(await page.evaluate(() => !!window.history.state?.__nfMobileBackSentinel)).toBe(false);

  // 3. Multi-layer back parity: workbench -> plugins -> left-edge swipe (x=38 inside 40px hotspot) -> returns to workbench
  await page.locator('#mobile-dock .dock-key[data-dock="workbench"]').click();
  await expect(page.locator('.mobile-page.live[data-page="workbench"]')).toBeVisible();
  await page.locator('.mf-hub-row[data-hub-page="plugins"]').click();
  await expect(page.locator('.mobile-page.live[data-page="plugins"]')).toBeVisible();
  expect(await page.evaluate(() => window.__nfMobileNav?.stack)).toEqual(['workbench', 'plugins']);
  await dispatchSwipe(page, { x0: 38, y0: 420, x1: 150, y1: 422 });
  await expect(page.locator('.mobile-page.live[data-page="workbench"]')).toBeVisible();
  expect(await page.evaluate(() => window.__nfMobileNav?.stack)).toEqual(['workbench']);

  // 4. Bot reply has NO .chat-msg-avatar, header avatar still opens bot-profile, and swipe back returns chat -> messages
  await page.locator('#mobile-dock .dock-key[data-dock="messages"]').click();
  await page.locator('.mobile-page[data-page="messages"] .fm-conv-row', { hasText: 'PsCube' }).first().click();
  await expect(page.locator('#bot-header-avatar')).toBeVisible();

  await page.evaluate(async () => {
    const chatMod = await import('/js/chat.js');
    chatMod.appendAiText('你好，我是无头像气泡的 Bot 回复测试消息，正文宽度应该完整占满气泡区域。');
    chatMod.finishAi?.();
  });
  await expect(page.locator('#chat .row.ai .bubble', { hasText: '无头像气泡的 Bot 回复' }).first()).toBeVisible();
  await expect(page.locator('#chat .row.ai .chat-msg-avatar')).toHaveCount(0);
  await expect(page.locator('#chat .row.ai.bot-msg-has-avatar')).toHaveCount(0);

  await page.waitForTimeout(350);
  await page.screenshot({
    path: 'D:/stand/stand/.stand/tmp/fix-edge-back-browser-conflict-and-no-bot-msg-avatar-20261208/evidence/mobile-bot-reply-no-avatar.png',
  });

  // Tap #bot-header-avatar -> opens bot-profile -> left-edge swipe -> returns to chat -> left-edge swipe -> messages
  await page.locator('#bot-header-avatar').click();
  await expect(page.locator('.mobile-subpage[data-subpage="bot-profile"]')).toBeVisible();
  await dispatchSwipe(page, { x0: 14, y0: 420, x1: 140, y1: 422 });
  await expect(page.locator('.mobile-subpage[data-subpage="bot-profile"]')).toHaveCount(0);
  expect(await page.evaluate(() => window.__nfMobileNav?.stack)).toEqual(['messages', 'chat']);

  await dispatchSwipe(page, { x0: 14, y0: 420, x1: 140, y1: 422 });
  await expect(page.locator('.mobile-page.live[data-page="messages"]')).toBeVisible();
  expect(await page.evaluate(() => window.__nfMobileNav?.stack)).toEqual(['messages']);

  expect(errors).toEqual([]);
});
