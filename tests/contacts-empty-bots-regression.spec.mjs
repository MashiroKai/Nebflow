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

const TINY_PNG = Buffer.from(
  'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+ip1sAAAAASUVORK5CYII=',
  'base64',
);

const MOCK_BOTS = [
  {
    id: 'bot-a604e137',
    name: 'PsCube',
    intro: '',
    sessionId: 'bot-sess-bot-a604e137',
    avatar: { color: 'var(--bot-palette-3)', pattern: [] },
    isDefault: false,
    avatarUrl: null,
    plugins: [],
    projectIds: ['DOSTEL'],
    modelRef: null,
    createdAt: 1796633316642,
    updatedAt: 1796633316642,
  },
  {
    id: 'bot-default',
    name: 'Spider',
    intro: '',
    sessionId: 'd7c3cb54-dd90-4f3f-bbf6-e7898c425cff',
    avatar: { color: '#6366f1', pattern: [] },
    isDefault: true,
    avatarUrl: '/api/bots/bot-default/avatar',
    plugins: [],
    projectIds: ['stand'],
    modelRef: null,
    createdAt: 1796630007038,
    updatedAt: 1796630007038,
  },
  {
    id: 'bot-dc392bcd',
    name: '邮件助手',
    intro: '你来帮我处理我的邮件',
    sessionId: 'bot-sess-bot-dc392bcd',
    avatar: { color: 'var(--bot-palette-0)', pattern: [] },
    isDefault: false,
    avatarUrl: null,
    plugins: [],
    projectIds: [],
    modelRef: null,
    createdAt: 1796616493139,
    updatedAt: 1796616493139,
  },
];

const MOCK_SESSIONS = [
  {
    id: 'main-1',
    name: 'Nebula',
    sessionKind: 'main',
    updatedAt: Date.now() - 3000,
  },
  {
    id: 'd7c3cb54-dd90-4f3f-bbf6-e7898c425cff',
    name: 'Spider',
    sessionKind: 'bot',
    botId: 'bot-default',
    lastMessageAt: Date.now() - 1000,
    lastPreview: '你好，我是 Spider',
    createdAt: Date.now() - 10000,
    updatedAt: Date.now() - 1000,
  },
  {
    id: 'bot-sess-bot-a604e137',
    name: 'PsCube',
    sessionKind: 'bot',
    botId: 'bot-a604e137',
    lastMessageAt: Date.now() - 2000,
    lastPreview: '你好，我是 PsCube',
    createdAt: Date.now() - 20000,
    updatedAt: Date.now() - 2000,
  },
];

async function bootMobile(page, { failFirstBotsFetch = false } = {}) {
  const pageErrors = [];
  let botsFetchCount = 0;
  page.on('pageerror', (err) => {
    pageErrors.push(err?.message || String(err));
  });

  await page.setViewportSize({ width: 390, height: 844 });
  await page.addInitScript(() => {
    try {
      localStorage.setItem('nebflow_lang', 'zh');
    } catch { /* ignore */ }
  });

  await page.routeWebSocket(/\/ws/, (ws) => {
    ws.onMessage((msg) => {
      try {
        const parsed = JSON.parse(String(msg));
        if (parsed.type === 'getConfig') {
          ws.send(JSON.stringify({
            type: 'configData',
            config: { configured: true, features: { friends: true, bot: true } },
          }));
        } else if (parsed.type === 'getSessions') {
          ws.send(JSON.stringify({
            type: 'sessions',
            activeSessionId: MOCK_SESSIONS[0].id,
            sessions: MOCK_SESSIONS,
          }));
        } else if (parsed.type === 'getHistory' || parsed.type === 'historyPage') {
          ws.send(JSON.stringify({
            type: 'historyPage',
            sessionId: parsed.sessionId || MOCK_SESSIONS[0].id,
            messages: [],
            hasMore: false,
          }));
        }
      } catch { /* ignore */ }
    });
  });

  await page.route('**/*', async (route) => {
    const url = new URL(route.request().url());
    const p = decodeURIComponent(url.pathname);
    const method = route.request().method();

    if (p === '/api/config') {
      return route.fulfill({ json: { configured: true, features: { botMode: true } } });
    }
    if (p === '/api/neblink/status') {
      return route.fulfill({
        json: {
          loggedIn: true,
          device: { id: 'dev-1', displayName: 'Kai', email: 'kai@stand.dev', githubLogin: 'kai-dev' },
          peers: [],
        },
      });
    }
    if (p === '/api/onboarding/v2' && method === 'GET') {
      return route.fulfill({
        json: { state: 'done', profileSaved: true, botId: 'bot-default', botName: 'Spider', configured: true },
      });
    }
    if (p === '/api/bots' && method === 'GET') {
      botsFetchCount += 1;
      if (failFirstBotsFetch && botsFetchCount === 1) {
        return route.fulfill({ status: 502, json: { error: 'relay timeout' } });
      }
      return route.fulfill({ json: { bots: MOCK_BOTS } });
    }
    if (p === '/api/bots/bot-default/avatar' && method === 'GET') {
      return route.fulfill({ status: 200, contentType: 'image/png', body: TINY_PNG });
    }
    if (p === '/api/sessions' && method === 'GET') {
      return route.fulfill({
        json: {
          activeSessionId: MOCK_SESSIONS[0].id,
          sessions: MOCK_SESSIONS,
        },
      });
    }
    if (p === '/api/conversations') {
      return route.fulfill({
        json: [
          {
            conversationId: 'conv-friend-1',
            kind: 'direct',
            friend: { userId: 'u-rouruo', displayName: 'RouRou', username: 'rouruo' },
            lastMessage: { id: 'm-1', body: 'hi', createdAt: Date.now() - 5000 },
            lastMessageAt: Date.now() - 5000,
            unreadCount: 0,
          },
        ],
      });
    }
    if (p === '/api/friends') {
      return route.fulfill({
        json: {
          friends: [{ userId: 'u-rouruo', displayName: 'RouRou', username: 'rouruo' }],
          incoming: [],
          blocked: [],
        },
      });
    }
    if (p === '/api/groups') {
      return route.fulfill({ json: { groups: [] } });
    }
    if (p === '/api/projects') {
      return route.fulfill({ json: { projects: [{ name: 'stand', workspace: 'D:/stand/stand', botNames: ['Spider'] }] } });
    }
    if (p.startsWith('/api/') || p.startsWith('/agents/')) {
      return route.fulfill({ json: {} });
    }
    const reqPath = p === '/' ? '/index.html' : p;
    const filePath = normalize(join(web, reqPath));
    if (!filePath.startsWith(web)) return route.fulfill({ status: 403 });
    try {
      const data = readFileSync(filePath);
      return route.fulfill({
        status: 200,
        contentType: mime[extname(filePath)] || 'application/octet-stream',
        body: data,
      });
    } catch {
      return route.fulfill({ status: 404 });
    }
  });

  await page.goto('http://127.0.0.1:4173/', { waitUntil: 'domcontentloaded' });
  await page.waitForFunction(() => document.body.classList.contains('mobile-layer'));
  return pageErrors;
}

test('Mobile Contacts tab renders full Bot list (not 暂无 Bot) and clicking a Bot opens its session', async ({ page }) => {
  const pageErrors = await bootMobile(page);

  await page.locator('#mobile-dock .dock-key[data-dock="contacts"]').click();
  const contactsPage = page.locator('.mobile-page[data-page="contacts"]');
  await expect(contactsPage).toBeVisible();

  const botsEntry = contactsPage.locator('.fm-bots-entry');
  await expect(botsEntry).toBeVisible({ timeout: 10000 });
  await expect(botsEntry.locator('.fm-nf-label')).toHaveText('Bot (3)');
  await expect(botsEntry).toHaveAttribute('aria-expanded', 'true');

  const botList = contactsPage.locator('.fm-bot-list[data-bot-section="1"]');
  await expect(botList).toBeVisible();
  await expect(botList.locator('.fm-empty')).toHaveCount(0);
  await expect(botList).not.toContainText('暂无 Bot');

  for (const bot of MOCK_BOTS) {
    const row = botList.locator(`.fm-bot-row[data-bot-id="${bot.id}"]`);
    await expect(row).toBeVisible();
    await expect(row.locator('.fm-row-name')).toHaveText(bot.name);
  }

  // Collapse and re-expand Bot group
  await botsEntry.click();
  await expect(botsEntry).toHaveAttribute('aria-expanded', 'false');
  await expect(botList).toHaveCount(0);
  await botsEntry.click();
  await expect(botsEntry).toHaveAttribute('aria-expanded', 'true');
  await expect(botList.locator('.fm-bot-row')).toHaveCount(3);

  // Click PsCube in Contacts -> opens Bot chat session
  await botList.locator('.fm-bot-row[data-bot-id="bot-a604e137"]').click();
  await expect(page.locator('#main')).toHaveAttribute('data-session-kind', 'bot');
  await expect(page.locator('#session-name')).toHaveText('PsCube');
  expect(pageErrors).toEqual([]);
});

test('Mobile Messages tab clicking Bot row opens Bot session without runtime error', async ({ page }) => {
  const pageErrors = await bootMobile(page);

  const spiderRow = page.locator('.bot-conv-row[data-session-id="d7c3cb54-dd90-4f3f-bbf6-e7898c425cff"]');
  await expect(spiderRow).toBeVisible({ timeout: 10000 });
  await spiderRow.click();

  await expect(page.locator('#main')).toHaveAttribute('data-session-kind', 'bot');
  await expect(page.locator('#session-name')).toHaveText('Spider');
  expect(pageErrors).toEqual([]);
});

test('Mobile Messages and Contacts FABs remain visible and singleton under delayed WS configData', async ({ page }) => {
  const pageErrors = [];
  page.on('pageerror', (err) => pageErrors.push(err?.message || String(err)));

  await page.setViewportSize({ width: 390, height: 844 });
  await page.addInitScript(() => {
    try { localStorage.setItem('nebflow_lang', 'zh'); } catch { /* ignore */ }
  });

  await page.routeWebSocket(/\/ws/, (ws) => {
    ws.onMessage((msg) => {
      const parsed = JSON.parse(String(msg));
      if (parsed.type === 'getConfig') {
        setTimeout(() => {
          ws.send(JSON.stringify({
            type: 'configData',
            config: JSON.stringify({ configured: true, features: { friends: true, bot: true } }),
          }));
        }, 1200);
      } else if (parsed.type === 'getSessions') {
        setTimeout(() => {
          ws.send(JSON.stringify({ type: 'sessionList', sessions: MOCK_SESSIONS, activeId: 'main-1' }));
        }, 1200);
      }
    });
  });

  await page.route('**/*', async (route) => {
    const url = new URL(route.request().url());
    if (url.hostname !== '127.0.0.1' || url.port !== '4173') return route.continue();
    const path = url.pathname;
    if (path === '/api/neblink/status') {
      return route.fulfill({ json: { loggedIn: true, user: { userId: 'u1', username: 'kai', displayName: 'Kai' }, relay: { available: true } } });
    }
    if (path === '/api/bots') return route.fulfill({ json: { bots: MOCK_BOTS } });
    if (path === '/api/sessions') return route.fulfill({ json: { sessions: MOCK_SESSIONS, activeId: 'main-1' } });
    if (path === '/api/friends') return route.fulfill({ json: { friends: [], incoming: [], outgoing: [] } });
    if (path === '/api/conversations') return route.fulfill({ json: { conversations: [] } });
    if (path === '/api/groups') return route.fulfill({ json: { groups: [], pendingInvites: [] } });
    if (path === '/api/bots/bot-default/avatar') return route.fulfill({ status: 200, contentType: 'image/png', body: TINY_PNG });
    if (path.startsWith('/api/')) return route.fulfill({ json: {} });
    const rel = path === '/' ? 'index.html' : path.replace(/^\/+/, '');
    const abs = normalize(join(web, rel));
    if (!abs.startsWith(web)) return route.fulfill({ status: 403, body: 'Forbidden' });
    try {
      const body = readFileSync(abs);
      return route.fulfill({ status: 200, contentType: mime[extname(abs)] || 'application/octet-stream', body });
    } catch {
      return route.fulfill({ status: 404, body: 'Not found' });
    }
  });

  await page.goto('http://127.0.0.1:4173/', { waitUntil: 'domcontentloaded' });
  await page.waitForFunction(() => document.body.classList.contains('mobile-layer'));

  const msgFab = page.locator('#mobile-pages .mobile-page[data-page="messages"] > .bot-fab-wrap[data-bot-fab="messages"]');
  await expect(msgFab).toBeVisible({ timeout: 5000 });
  await expect(msgFab).toHaveCount(1);

  // Wait past delayed configData arrival and verify singleton FAB remains adopted on messages page
  await page.waitForTimeout(1600);
  await expect(msgFab).toHaveCount(1);
  await expect(msgFab).toBeVisible();

  await page.locator('#mobile-dock .dock-key[data-dock="contacts"]').click();
  const contactsFab = page.locator('#mobile-pages .mobile-page[data-page="contacts"] > .bot-fab-wrap[data-bot-fab="contacts"]');
  await expect(contactsFab).toHaveCount(1);
  await expect(contactsFab).toBeVisible();
  expect(pageErrors).toEqual([]);
});

test('Mobile Contacts retries /api/bots on tab activation after initial failure', async ({ page }) => {
  const pageErrors = await bootMobile(page, { failFirstBotsFetch: true });
  await page.locator('#mobile-dock .dock-key[data-dock="contacts"]').click();
  const contactsPage = page.locator('.mobile-page[data-page="contacts"]');
  await expect(contactsPage).toBeVisible();
  await expect(contactsPage.locator('.fm-bot-row')).toHaveCount(3, { timeout: 10000 });
  expect(pageErrors).toEqual([]);
});
