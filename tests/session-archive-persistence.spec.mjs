import { test, expect } from '@playwright/test';
import { mkdirSync, readFileSync } from 'node:fs';
import { dirname, extname, join, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const rootDir = join(dirname(fileURLToPath(import.meta.url)), '..');
const web = join(rootDir, 'src', 'main', 'resources', 'web');
const evidenceDir = join(rootDir, '..', '..', 'tmp', 'fix-session-archive-persistence-20261210', 'evidence');

const mime = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.json': 'application/json; charset=utf-8',
};

function createServerState() {
  const now = Date.now();
  return {
    bots: [
      {
        id: 'bot-spider',
        name: 'Spider',
        intro: '默认协调 Bot',
        sessionId: 'bot-sess-spider',
        avatar: { color: '#3b82f6', pattern: [] },
        isDefault: true,
        sortOrder: 0,
      },
      {
        id: 'bot-helper',
        name: 'CodeHelper',
        intro: '代码助手',
        sessionId: 'bot-sess-helper',
        avatar: { color: '#6366f1', pattern: [] },
        isDefault: false,
        sortOrder: 1,
      },
    ],
    conversations: [
      {
        conversationId: 'conv-alice',
        kind: 'direct',
        friend: { userId: 'u-alice', neblinkId: 'alice_nl', name: 'Alice', displayName: 'Alice', username: 'alice', avatarUrl: '' },
        lastMessage: { id: 'dm-1', senderId: 'u-alice', body: '嗨，在吗？', createdAt: now - 4000 },
        lastMessageAt: now - 4000,
        unreadCount: 0,
      },
    ],
    sessions: [
      {
        id: 'main-sess',
        name: 'Main',
        sessionKind: 'main',
        createdAt: now - 20000,
        updatedAt: now - 20000,
      },
      {
        id: 'bot-sess-spider',
        name: 'Spider',
        sessionKind: 'bot',
        lastPreview: '我是默认 Spider',
        lastMessageAt: now - 2000,
        updatedAt: now - 2000,
        createdAt: now - 15000,
      },
      {
        id: 'bot-sess-helper',
        name: 'CodeHelper',
        sessionKind: 'bot',
        lastPreview: '我可以帮你审查代码',
        lastMessageAt: now - 1000,
        updatedAt: now - 1000,
        createdAt: now - 10000,
      },
      {
        id: 'temp-sess-1',
        name: '临时调研',
        sessionKind: 'temp',
        lastPreview: '之前聊过的临时会话',
        lastMessageAt: now - 500,
        updatedAt: now - 500,
        createdAt: now - 5000,
      },
    ],
  };
}

async function setupRoutes(page, state, theme = 'light') {
  await page.addInitScript((t) => {
    try {
      localStorage.setItem('nebflow_token', 'test');
      localStorage.setItem('nebflow_locale', 'zh-CN');
      localStorage.setItem('stand_locale', 'zh-CN');
      localStorage.setItem('nebflow_theme', t);
      localStorage.setItem('stand_theme', t);
      localStorage.setItem('stand_sw', '0');
    } catch {}
  }, theme);

  await page.route('**/*', async (route) => {
    const req = route.request();
    const url = new URL(req.url());
    const p = decodeURIComponent(url.pathname);

    if (p === '/api/config') {
      return route.fulfill({ json: { botEnabled: true, authRequired: false } });
    }
    if (p === '/api/neblink/status') {
      return route.fulfill({
        json: {
          loggedIn: true,
          userId: 'u-me',
          device: { id: 'dev-1', displayName: 'Kai', email: 'kai@stand.dev', githubLogin: 'kai-dev' },
          peers: [],
        },
      });
    }
    if (p === '/api/conversations') {
      return route.fulfill({ json: state.conversations });
    }
    if (p === '/api/friends') {
      return route.fulfill({ json: { friends: [] } });
    }
    if (p === '/api/groups') {
      return route.fulfill({ json: { groups: [] } });
    }
    if (p === '/api/bots') {
      return route.fulfill({ json: { bots: state.bots } });
    }
    if (p === '/api/sessions') {
      return route.fulfill({ json: { sessions: state.sessions } });
    }
    const archMatch = p.match(/^\/api\/sessions\/([^/]+)\/(archive|unarchive)$/);
    if (archMatch && req.method() === 'POST') {
      const sid = decodeURIComponent(archMatch[1]);
      const archived = archMatch[2] === 'archive';
      const target = state.sessions.find((s) => s.id === sid);
      if (!target) {
        return route.fulfill({ status: 404, json: { error: `session not found: ${sid}` } });
      }
      if (archived) {
        target.archived = true;
        target.archivedAt = target.archivedAt || Date.now();
        return route.fulfill({
          json: { ok: true, sessionId: sid, archived: true, archivedAt: target.archivedAt },
        });
      }
      delete target.archived;
      delete target.archivedAt;
      return route.fulfill({
        json: { ok: true, sessionId: sid, archived: false, archivedAt: null },
      });
    }
    if (p.startsWith('/api/') || p.startsWith('/agents/')) {
      return route.fulfill({ json: {} });
    }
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

async function openMessagesTab(page, isMobile = false) {
  if (!isMobile) {
    const btn = page.locator('#messages-btn').first();
    await expect(btn).toBeVisible({ timeout: 10000 });
    await page.waitForFunction(() => {
      const el = document.getElementById('messages-btn');
      return el && !el.hidden;
    });
    await expect(async () => {
      await btn.click();
      await expect(page.locator('#panel-messages')).toBeVisible({ timeout: 1000 });
    }).toPass({ timeout: 10000 });
  } else {
    const dock = page.locator('[data-dock="messages"]').first();
    if (await dock.isVisible()) await dock.click();
  }
  await expect(page.locator('#fm-conversations .bot-conv-row').first()).toBeVisible({ timeout: 10000 });
}

async function swipeRowLeft(page, locator) {
  const box = await locator.boundingBox();
  expect(box).toBeTruthy();
  const startX = box.x + box.width - 24;
  const endX = box.x + 80;
  const y = box.y + box.height / 2;
  await page.mouse.move(startX, y);
  await page.mouse.down();
  await page.mouse.move((startX + endX) / 2, y, { steps: 6 });
  await page.mouse.move(endX, y, { steps: 6 });
  await page.mouse.up();
}

test.describe('Session archive server persistence', () => {
  test.beforeAll(() => {
    mkdirSync(evidenceDir, { recursive: true });
  });

  test('Desktop 1440x900 light: archive -> reload (cleared localStorage) -> stays archived -> unarchive -> reload -> restored', async ({ page }) => {
    await page.setViewportSize({ width: 1440, height: 900 });
    const state = createServerState();
    await setupRoutes(page, state, 'light');
    await page.goto('http://127.0.0.1:4173/', { waitUntil: 'domcontentloaded' });
    await openMessagesTab(page, false);

    // Archive bot-sess-helper via right-click menu and wait for POST /archive
    const helperRow = page.locator('#fm-conversations .bot-conv-row[data-session-id="bot-sess-helper"]');
    await expect(helperRow).toBeVisible();
    const archReq = page.waitForResponse((r) => r.url().includes('/api/sessions/bot-sess-helper/archive') && r.status() === 200);
    await helperRow.click({ button: 'right' });
    await page.locator('.fm-context-menu').last().getByText('归档', { exact: true }).click();
    await archReq;
    await expect(page.locator('#fm-conversations .bot-conv-row[data-session-id="bot-sess-helper"]')).toHaveCount(0);

    // Clear localStorage archive keys to simulate opening on a fresh client/browser or after cache loss
    await page.evaluate(() => {
      for (const k of Object.keys(localStorage)) {
        if (k.includes('archived') || k.includes('hidden') || k.includes('bot_sessions_cache')) {
          localStorage.removeItem(k);
        }
      }
    });

    // Reload page -> server state must keep bot-sess-helper out of main list and in archive list
    await page.reload({ waitUntil: 'domcontentloaded' });
    await openMessagesTab(page, false);
    await expect(page.locator('#fm-conversations .bot-conv-row[data-session-id="bot-sess-helper"]')).toHaveCount(0);

    await page.locator('.bot-fab-wrap[data-bot-fab="messages-archive"] .bot-fab-btn').click();
    await expect(page.locator('#panel-messages.is-archive-view')).toBeVisible();
    const archivedHelper = page.locator('#fm-conversations .bot-conv-row[data-session-id="bot-sess-helper"]');
    await expect(archivedHelper).toBeVisible();
    await page.screenshot({ path: join(evidenceDir, '01-desktop-1440-light-archived-after-reload.png') });

    // Unarchive -> verify POST /unarchive and restoration to main list across reload
    const unarchReq = page.waitForResponse((r) => r.url().includes('/api/sessions/bot-sess-helper/unarchive') && r.status() === 200);
    await archivedHelper.click({ button: 'right' });
    await page.locator('.fm-context-menu').last().getByText('恢复', { exact: true }).click();
    await unarchReq;
    await expect(page.locator('#fm-conversations .bot-conv-row[data-session-id="bot-sess-helper"]')).toHaveCount(0);

    await page.locator('.fm-archive-header .fm-archive-back-btn').click();
    await expect(page.locator('#fm-conversations .bot-conv-row[data-session-id="bot-sess-helper"]')).toBeVisible();

    await page.reload({ waitUntil: 'domcontentloaded' });
    await openMessagesTab(page, false);
    await expect(page.locator('#fm-conversations .bot-conv-row[data-session-id="bot-sess-helper"]')).toBeVisible();
    await page.screenshot({ path: join(evidenceDir, '02-desktop-1440-light-restored.png') });
  });

  test('Desktop 1440x900 dark: archive temp session -> reload -> stays in archive list', async ({ page }) => {
    await page.setViewportSize({ width: 1440, height: 900 });
    const state = createServerState();
    await setupRoutes(page, state, 'dark');
    await page.goto('http://127.0.0.1:4173/', { waitUntil: 'domcontentloaded' });
    await page.evaluate(() => { document.documentElement.setAttribute('data-theme', 'dark'); });
    await openMessagesTab(page, false);

    const tempRow = page.locator('#fm-conversations .bot-conv-row[data-session-id="temp-sess-1"]');
    const archReq = page.waitForResponse((r) => r.url().includes('/api/sessions/temp-sess-1/archive') && r.status() === 200);
    await tempRow.click({ button: 'right' });
    await page.locator('.fm-context-menu').last().getByText('归档', { exact: true }).click();
    await archReq;

    await page.evaluate(() => {
      for (const k of Object.keys(localStorage)) {
        if (k.includes('archived') || k.includes('hidden') || k.includes('bot_sessions_cache')) {
          localStorage.removeItem(k);
        }
      }
    });

    await page.reload({ waitUntil: 'domcontentloaded' });
    await page.evaluate(() => { document.documentElement.setAttribute('data-theme', 'dark'); });
    await openMessagesTab(page, false);
    await expect(page.locator('#fm-conversations .bot-conv-row[data-session-id="temp-sess-1"]')).toHaveCount(0);

    await page.locator('.bot-fab-wrap[data-bot-fab="messages-archive"] .bot-fab-btn').click();
    await expect(page.locator('#panel-messages.is-archive-view')).toBeVisible();
    await expect(page.locator('#fm-conversations .bot-conv-row[data-session-id="temp-sess-1"]')).toBeVisible();
    await page.screenshot({ path: join(evidenceDir, '03-desktop-1440-dark-archived-after-reload.png') });
  });

  test('Mobile 390x844 light: swipe archive -> reload -> stays archived -> swipe restore', async ({ browser }) => {
    const context = await browser.newContext({ viewport: { width: 390, height: 844 }, deviceScaleFactor: 1 });
    const page = await context.newPage();
    const state = createServerState();
    await setupRoutes(page, state, 'light');
    await page.goto('http://127.0.0.1:4173/', { waitUntil: 'domcontentloaded' });
    await page.waitForFunction(() => document.body.classList.contains('mobile-layer'));
    await openMessagesTab(page, true);

    const helperRow = page.locator('#fm-conversations .bot-conv-row[data-session-id="bot-sess-helper"]');
    await swipeRowLeft(page, helperRow);
    const hideBtn = helperRow.locator('[data-swipe-action="hide"]');
    await expect(hideBtn).toBeVisible();
    const archReq = page.waitForResponse((r) => r.url().includes('/api/sessions/bot-sess-helper/archive') && r.status() === 200);
    await hideBtn.click();
    await archReq;
    await expect(page.locator('#fm-conversations .bot-conv-row[data-session-id="bot-sess-helper"]')).toHaveCount(0);

    await page.evaluate(() => {
      for (const k of Object.keys(localStorage)) {
        if (k.includes('archived') || k.includes('hidden') || k.includes('bot_sessions_cache')) {
          localStorage.removeItem(k);
        }
      }
    });

    await page.reload({ waitUntil: 'domcontentloaded' });
    await page.waitForFunction(() => document.body.classList.contains('mobile-layer'));
    await openMessagesTab(page, true);
    await expect(page.locator('#fm-conversations .bot-conv-row[data-session-id="bot-sess-helper"]')).toHaveCount(0);

    await page.locator('.bot-fab-wrap[data-bot-fab="messages-archive"] .bot-fab-btn').click();
    await expect(page.locator('.mobile-page[data-page="messages"].is-archive-view')).toBeVisible();
    const archivedHelper = page.locator('#fm-conversations .bot-conv-row[data-session-id="bot-sess-helper"]');
    await expect(archivedHelper).toBeVisible();
    await page.screenshot({ path: join(evidenceDir, '04-mobile-390-light-archived-after-reload.png') });

    await swipeRowLeft(page, archivedHelper);
    const restoreBtn = archivedHelper.locator('[data-swipe-action="restore"]');
    await expect(restoreBtn).toBeVisible();
    const unarchReq = page.waitForResponse((r) => r.url().includes('/api/sessions/bot-sess-helper/unarchive') && r.status() === 200);
    await restoreBtn.click();
    await unarchReq;
    await page.locator('.fm-archive-header .fm-archive-back-btn').click();
    await expect(page.locator('#fm-conversations .bot-conv-row[data-session-id="bot-sess-helper"]')).toBeVisible();
  });
});
