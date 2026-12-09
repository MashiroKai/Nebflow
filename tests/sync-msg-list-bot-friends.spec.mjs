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

const delay = (ms) => new Promise((r) => setTimeout(r, ms));

async function setupRoutes(page, {
  friendsDelayMs = 20,
  botsDelayMs = 350,
  sessionsDelayMs = 350,
  botsStatus = 200,
  botPreview = '你好，我是 AlphaBot',
} = {}) {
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
    if (p === '/api/conversations') {
      if (friendsDelayMs > 0) await delay(friendsDelayMs);
      return route.fulfill({
        json: [
          {
            conversationId: 'conv-friend-1',
            kind: 'direct',
            friend: { userId: 'u-alice', displayName: 'Alice', username: 'alice' },
            lastMessage: { id: 'm-1', body: '嗨，在吗？', createdAt: Date.now() - 5000 },
            lastMessageAt: Date.now() - 5000,
            unreadCount: 0,
          },
        ],
      });
    }
    if (p === '/api/friends') {
      if (friendsDelayMs > 0) await delay(friendsDelayMs);
      return route.fulfill({
        json: {
          friends: [{ userId: 'u-alice', displayName: 'Alice', username: 'alice' }],
        },
      });
    }
    if (p === '/api/groups') {
      if (friendsDelayMs > 0) await delay(friendsDelayMs);
      return route.fulfill({ json: { groups: [] } });
    }
    if (p === '/api/bots') {
      if (botsDelayMs > 0) await delay(botsDelayMs);
      if (botsStatus !== 200) {
        return route.fulfill({ status: botsStatus, json: { error: 'bot service error' } });
      }
      return route.fulfill({
        json: {
          bots: [
            {
              id: 'bot-alpha',
              name: 'AlphaBot',
              intro: '代码与构建助手',
              sessionId: 'bot-sess-alpha',
              avatar: { color: '#10b981', pattern: [] },
              isDefault: true,
              sortOrder: 0,
            },
          ],
        },
      });
    }
    if (p === '/api/sessions') {
      if (sessionsDelayMs > 0) await delay(sessionsDelayMs);
      return route.fulfill({
        json: {
          sessions: [
            {
              id: 'bot-sess-alpha',
              name: 'AlphaBot',
              sessionKind: 'bot',
              lastPreview: botPreview,
              lastMessageAt: Date.now() - 1000,
              updatedAt: Date.now() - 1000,
              createdAt: Date.now() - 10000,
            },
          ],
        },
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
    const config = () => ws.send(JSON.stringify({ type: 'configData', config: '{}', configured: true, onboarding: 'done' }));
    config();
    ws.onMessage((raw) => {
      try {
        const msg = JSON.parse(raw);
        if (msg.type === 'getConfig') config();
      } catch {}
    });
  });
}

async function installListObserver(page) {
  await page.addInitScript(() => {
    window.__msgListTimeline = [];
    const record = (box) => {
      if (!box) return;
      const friendCount = box.querySelectorAll('.fm-conv-row[data-conversation-id]').length;
      const botCount = box.querySelectorAll('.bot-conv-row[data-session-id]').length;
      if (friendCount > 0 || botCount > 0) {
        window.__msgListTimeline.push({ friendCount, botCount, ts: performance.now() });
      }
    };
    const attach = () => {
      const box = document.getElementById('fm-conversations');
      if (!box) {
        requestAnimationFrame(attach);
        return;
      }
      record(box);
      const mo = new MutationObserver(() => record(box));
      mo.observe(box, { childList: true });
    };
    if (document.readyState === 'loading') {
      document.addEventListener('DOMContentLoaded', attach, { once: true });
    } else {
      attach();
    }
  });
}

test('Mobile cold-start: Friends (20ms) and Bot (350ms) appear in the same render without friends-only flash', async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 });
  await page.addInitScript(() => {
    localStorage.setItem('nebflow_token', 'test');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('stand_sw', '0');
  });
  await installListObserver(page);
  await setupRoutes(page, { friendsDelayMs: 20, botsDelayMs: 350, sessionsDelayMs: 350 });

  await page.goto('http://localhost:1/');
  await page.waitForFunction(() => document.body.classList.contains('mobile-layer'));

  await expect(page.locator('#fm-conversations .fm-conv-row[data-conversation-id="conv-friend-1"]')).toBeVisible();
  await expect(page.locator('#fm-conversations .bot-conv-row[data-session-id="bot-sess-alpha"]')).toBeVisible();

  const timeline = await page.evaluate(() => window.__msgListTimeline || []);
  expect(timeline.length).toBeGreaterThan(0);
  const friendsWithoutBot = timeline.filter((s) => s.friendCount > 0 && s.botCount === 0);
  expect(friendsWithoutBot).toEqual([]);
});

test('Mobile hot-entry (cached): Friends and Bot render together immediately and silently refresh', async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 });
  await page.addInitScript(() => {
    localStorage.setItem('nebflow_token', 'test');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('stand_sw', '0');
  });
  await setupRoutes(page, { friendsDelayMs: 10, botsDelayMs: 10, sessionsDelayMs: 10, botPreview: '初始缓存预览' });
  await page.goto('http://localhost:1/');
  await page.waitForFunction(() => document.body.classList.contains('mobile-layer'));
  await expect(page.locator('#fm-conversations .fm-conv-row[data-conversation-id="conv-friend-1"]')).toBeVisible();
  await expect(page.locator('#fm-conversations .bot-conv-row[data-session-id="bot-sess-alpha"]')).toBeVisible();

  // Re-enter with slow network (500ms) and updated preview: cached frame must have both together
  await installListObserver(page);
  await page.unrouteAll({ behavior: 'ignoreErrors' });
  await setupRoutes(page, { friendsDelayMs: 500, botsDelayMs: 500, sessionsDelayMs: 500, botPreview: '静默刷新后的最新预览' });
  await page.reload();
  await page.waitForFunction(() => document.body.classList.contains('mobile-layer'));

  await expect(page.locator('#fm-conversations .fm-conv-row[data-conversation-id="conv-friend-1"]')).toBeVisible();
  await expect(page.locator('#fm-conversations .bot-conv-row[data-session-id="bot-sess-alpha"]')).toBeVisible();
  await expect(page.locator('#fm-conversations .bot-conv-row[data-session-id="bot-sess-alpha"] .bot-conv-sub')).toHaveText('静默刷新后的最新预览');

  const timeline = await page.evaluate(() => window.__msgListTimeline || []);
  expect(timeline.length).toBeGreaterThan(0);
  const friendsWithoutBot = timeline.filter((s) => s.friendCount > 0 && s.botCount === 0);
  expect(friendsWithoutBot).toEqual([]);
});

test('Mobile timeout/error fallback: Bot API 500 + slow sessions (2200ms) never blocks Friends list', async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 });
  await page.addInitScript(() => {
    localStorage.setItem('nebflow_token', 'test');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('stand_sw', '0');
  });
  await setupRoutes(page, { friendsDelayMs: 20, botsDelayMs: 50, botsStatus: 500, sessionsDelayMs: 2200 });

  await page.goto('http://localhost:1/');
  await page.waitForFunction(() => document.body.classList.contains('mobile-layer'));

  // Friends list renders after timeout fallback without waiting forever
  await expect(page.locator('#fm-conversations .fm-conv-row[data-conversation-id="conv-friend-1"]')).toBeVisible({ timeout: 5000 });
  // When slow /api/sessions eventually resolves, bot row also appears
  await expect(page.locator('#fm-conversations .bot-conv-row[data-session-id="bot-sess-alpha"]')).toBeVisible({ timeout: 5000 });
});

test('Desktop cold-start: Friends (20ms) and Bot (350ms) appear in the same render without friends-only flash', async ({ page }) => {
  await page.setViewportSize({ width: 1280, height: 800 });
  await page.addInitScript(() => {
    localStorage.setItem('nebflow_token', 'test');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('stand_sw', '0');
  });
  await installListObserver(page);
  await setupRoutes(page, { friendsDelayMs: 20, botsDelayMs: 350, sessionsDelayMs: 350 });

  await page.goto('http://localhost:1/');
  await page.click('#messages-btn');

  await expect(page.locator('#fm-conversations .fm-conv-row[data-conversation-id="conv-friend-1"]')).toBeVisible();
  await expect(page.locator('#fm-conversations .bot-conv-row[data-session-id="bot-sess-alpha"]')).toBeVisible();

  const timeline = await page.evaluate(() => window.__msgListTimeline || []);
  expect(timeline.length).toBeGreaterThan(0);
  const friendsWithoutBot = timeline.filter((s) => s.friendCount > 0 && s.botCount === 0);
  expect(friendsWithoutBot).toEqual([]);
});

test('Transient /api/sessions 500 recovers automatically via retry so Bot is never permanently missing', async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 });
  await page.addInitScript(() => {
    localStorage.setItem('nebflow_token', 'test');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('stand_sw', '0');
  });

  let sessionsCalls = 0;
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
    if (p === '/api/conversations') {
      return route.fulfill({
        json: [
          {
            conversationId: 'conv-friend-1',
            kind: 'direct',
            friend: { userId: 'u-alice', displayName: 'Alice', username: 'alice' },
            lastMessage: { id: 'm-1', body: '嗨，在吗？', createdAt: Date.now() - 5000 },
            lastMessageAt: Date.now() - 5000,
            unreadCount: 0,
          },
        ],
      });
    }
    if (p === '/api/friends') {
      return route.fulfill({ json: { friends: [{ userId: 'u-alice', displayName: 'Alice', username: 'alice' }] } });
    }
    if (p === '/api/groups') return route.fulfill({ json: { groups: [] } });
    if (p === '/api/bots') {
      return route.fulfill({
        json: {
          bots: [{
            id: 'bot-alpha',
            name: 'AlphaBot',
            intro: '代码与构建助手',
            sessionId: 'bot-sess-alpha',
            avatar: { color: '#10b981', pattern: [] },
            isDefault: true,
            sortOrder: 0,
          }],
        },
      });
    }
    if (p === '/api/sessions') {
      sessionsCalls += 1;
      if (sessionsCalls <= 2) {
        return route.fulfill({ status: 500, json: { error: 'cold start busy' } });
      }
      return route.fulfill({
        json: {
          sessions: [{
            id: 'bot-sess-alpha',
            name: 'AlphaBot',
            sessionKind: 'bot',
            lastPreview: '重试后成功恢复的 Bot 预览',
            lastMessageAt: Date.now() - 1000,
            updatedAt: Date.now() - 1000,
            createdAt: Date.now() - 10000,
          }],
        },
      });
    }
    if (p.startsWith('/api/') || p.startsWith('/agents/')) return route.fulfill({ json: {} });
    const reqPath = p === '/' ? '/index.html' : p;
    const file = normalize(join(web, reqPath));
    if (!file.startsWith(web)) return route.fulfill({ status: 403 });
    try {
      return route.fulfill({ status: 200, contentType: mime[extname(file)] || 'application/octet-stream', body: readFileSync(file) });
    } catch {
      return route.fulfill({ status: 404 });
    }
  });

  await page.routeWebSocket(/\/ws/, (ws) => {
    const config = () => ws.send(JSON.stringify({ type: 'configData', config: '{}', configured: true, onboarding: 'done' }));
    config();
    ws.onMessage((raw) => {
      try {
        const msg = JSON.parse(raw);
        if (msg.type === 'getConfig') config();
      } catch {}
    });
  });

  await page.goto('http://localhost:1/');
  await page.waitForFunction(() => document.body.classList.contains('mobile-layer'));

  await expect(page.locator('#fm-conversations .fm-conv-row[data-conversation-id="conv-friend-1"]')).toBeVisible({ timeout: 5000 });
  await expect(page.locator('#fm-conversations .bot-conv-row[data-session-id="bot-sess-alpha"]')).toBeVisible({ timeout: 8000 });
  await expect(page.locator('#fm-conversations .bot-conv-row[data-session-id="bot-sess-alpha"] .bot-conv-sub')).toHaveText('重试后成功恢复的 Bot 预览');
  expect(sessionsCalls).toBeGreaterThanOrEqual(3);
});

test('Early WS sessionList without preview still merges cached bot preview instead of hiding Bot', async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 });
  await page.addInitScript(() => {
    localStorage.setItem('nebflow_token', 'test');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('stand_sw', '0');
  });

  // First visit populates cache
  await setupRoutes(page, { friendsDelayMs: 10, botsDelayMs: 10, sessionsDelayMs: 10, botPreview: '缓存中的 Bot 预览' });
  await page.goto('http://localhost:1/');
  await page.waitForFunction(() => document.body.classList.contains('mobile-layer'));
  await expect(page.locator('#fm-conversations .bot-conv-row[data-session-id="bot-sess-alpha"]')).toBeVisible();

  // Second visit: WS pushes sessionList WITHOUT lastPreview BEFORE configData, and /api/sessions fails
  await page.unrouteAll({ behavior: 'ignoreErrors' });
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
    if (p === '/api/conversations') {
      return route.fulfill({
        json: [{
          conversationId: 'conv-friend-1',
          kind: 'direct',
          friend: { userId: 'u-alice', displayName: 'Alice', username: 'alice' },
          lastMessage: { id: 'm-1', body: '嗨，在吗？', createdAt: Date.now() - 5000 },
          lastMessageAt: Date.now() - 5000,
          unreadCount: 0,
        }],
      });
    }
    if (p === '/api/friends') return route.fulfill({ json: { friends: [{ userId: 'u-alice', displayName: 'Alice', username: 'alice' }] } });
    if (p === '/api/groups') return route.fulfill({ json: { groups: [] } });
    if (p === '/api/bots') return route.fulfill({ json: { bots: [{ id: 'bot-alpha', name: 'AlphaBot', sessionId: 'bot-sess-alpha', isDefault: true }] } });
    if (p === '/api/sessions') return route.fulfill({ status: 503, json: { error: 'unavailable' } });
    if (p.startsWith('/api/') || p.startsWith('/agents/')) return route.fulfill({ json: {} });
    const reqPath = p === '/' ? '/index.html' : p;
    const file = normalize(join(web, reqPath));
    if (!file.startsWith(web)) return route.fulfill({ status: 403 });
    try {
      return route.fulfill({ status: 200, contentType: mime[extname(file)] || 'application/octet-stream', body: readFileSync(file) });
    } catch {
      return route.fulfill({ status: 404 });
    }
  });

  await page.routeWebSocket(/\/ws/, (ws) => {
    ws.send(JSON.stringify({
      type: 'sessionList',
      sessions: [{ id: 'bot-sess-alpha', name: 'AlphaBot', sessionKind: 'bot', updatedAt: Date.now() - 1000 }],
      activeId: 'bot-sess-alpha',
    }));
    setTimeout(() => {
      ws.send(JSON.stringify({ type: 'configData', config: '{}', configured: true, onboarding: 'done' }));
    }, 30);
  });

  await page.reload();
  await page.waitForFunction(() => document.body.classList.contains('mobile-layer'));
  await expect(page.locator('#fm-conversations .fm-conv-row[data-conversation-id="conv-friend-1"]')).toBeVisible();
  await expect(page.locator('#fm-conversations .bot-conv-row[data-session-id="bot-sess-alpha"]')).toBeVisible();
  await expect(page.locator('#fm-conversations .bot-conv-row[data-session-id="bot-sess-alpha"] .bot-conv-sub')).toHaveText('缓存中的 Bot 预览');
});
