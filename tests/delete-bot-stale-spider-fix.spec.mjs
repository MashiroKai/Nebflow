import { test, expect } from '@playwright/test';
import { readFileSync, existsSync, mkdirSync } from 'node:fs';
import { dirname, extname, join, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const rootDir = join(dirname(fileURLToPath(import.meta.url)), '..');
const web = join(rootDir, 'src', 'main', 'resources', 'web');
const evidenceDir = join(rootDir, '..', '..', 'tmp', 'delete-bot-stale-spider-fix-20261209', 'evidence');
mkdirSync(evidenceDir, { recursive: true });

const mime = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.jpg': 'image/jpeg',
  '.json': 'application/json; charset=utf-8',
};

// 1x1 blue PNG (initial) and 1x1 green PNG (updated)
const AVATAR_V1_PNG = Buffer.from(
  'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPj/HwADBwIAMCbHYQAAAABJRU5ErkJggg==',
  'base64'
);
const AVATAR_V2_PNG = Buffer.from(
  'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==',
  'base64'
);
// 1x1 red PNG representing the stale old red spider avatar
const STALE_RED_PNG = Buffer.from(
  'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==',
  'base64'
);

function createFixtures() {
  const bots = [
    {
      id: 'bot-default',
      name: 'Spider',
      intro: '默认智能体助手',
      sessionId: 'd7c3cb54-dd90-4f3f-bbf6-e7898c425cff',
      avatar: { color: '#6366f1', pattern: [] },
      avatarUrl: '/api/bots/bot-default/avatar',
      isDefault: true,
      projectIds: ['stand'],
      plugins: [],
      createdAt: 1796630007038,
      updatedAt: 1796630007038,
    },
    {
      id: 'bot-custom',
      name: 'MutiPix',
      intro: '测试自定义 Bot',
      sessionId: 'bot-sess-bot-custom',
      avatar: {
        color: 'var(--bot-palette-0)',
        pattern: ['1000001', '0111110', '1101011', '1111111', '1110111', '0111110', '0100010'],
      },
      avatarUrl: null,
      isDefault: false,
      projectIds: [],
      plugins: [],
      createdAt: 1796616493139,
      updatedAt: 1796616493139,
    },
  ];

  // Put a stale legacy Nebula session FIRST in the array so the old `sessions.find(isMainSession)` bug would pick it!
  const sessions = [
    {
      id: 'legacy-main-stale',
      name: 'Recovered Session',
      agentName: 'Nebula',
      lastMessageAt: 1796000000000,
      lastPreview: '',
      updatedAt: 1796000000000,
      createdAt: 1796000000000,
    },
    {
      id: 'd7c3cb54-dd90-4f3f-bbf6-e7898c425cff',
      name: 'Spider',
      sessionKind: 'bot',
      botId: 'bot-default',
      lastMessageAt: 1796632920000,
      lastPreview: 'Spider real history message',
      updatedAt: 1796632920000,
      createdAt: 1796630007038,
    },
    {
      id: 'bot-sess-bot-custom',
      name: 'MutiPix',
      sessionKind: 'bot',
      botId: 'bot-custom',
      lastMessageAt: 1796632900000,
      lastPreview: 'MutiPix history message',
      updatedAt: 1796632900000,
      createdAt: 1796616493139,
    },
  ];

  return { bots, sessions, avatarVersion: 1 };
}

async function bootApp(page, { mobile, stateRef }) {
  await page.setViewportSize(mobile ? { width: 390, height: 844 } : { width: 1440, height: 900 });
  await page.addInitScript(() => {
    localStorage.setItem('nebflow_token', 'test');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('stand_sw', '0');
    localStorage.setItem('nebflow_theme', 'dark');
  });

  await page.routeWebSocket(/\/ws/, (ws) => {
    ws.onMessage((msg) => {
      try {
        const parsed = JSON.parse(String(msg));
        if (parsed.type === 'ping') {
          ws.send(JSON.stringify({ type: 'pong' }));
        } else if (parsed.type === 'getConfig') {
          ws.send(JSON.stringify({
            type: 'configData',
            configured: true,
            onboarding: 'done',
            features: { friends: true, bot: true, botMode: true },
          }));
        } else if (parsed.type === 'getSessions' || parsed.type === 'listSessions') {
          ws.send(JSON.stringify({
            type: 'sessionList',
            activeId: 'bot-sess-bot-custom',
            sessions: stateRef.sessions,
            folders: [],
          }));
        } else if (parsed.type === 'getHistory' || parsed.type === 'historyPage') {
          const sid = parsed.sessionId;
          let messages = [];
          if (sid === 'd7c3cb54-dd90-4f3f-bbf6-e7898c425cff') {
            messages = [
              { id: 'm-sp-1', type: 'user', role: 'user', text: 'Hi Spider', content: 'Hi Spider', timestamp: 1796632910000 },
              { id: 'm-sp-2', type: 'ai', role: 'assistant', text: 'Spider real history message', content: 'Spider real history message', timestamp: 1796632920000 },
            ];
          } else if (sid === 'bot-sess-bot-custom') {
            messages = [
              { id: 'm-mu-1', type: 'user', role: 'user', text: 'Hi MutiPix', content: 'Hi MutiPix', timestamp: 1796632890000 },
              { id: 'm-mu-2', type: 'ai', role: 'assistant', text: 'MutiPix history message', content: 'MutiPix history message', timestamp: 1796632900000 },
            ];
          }
          ws.send(JSON.stringify({
            type: 'historyPage',
            historyPage: true,
            sessionId: sid,
            ...(parsed.requestId ? { requestId: parsed.requestId } : {}),
            messages,
            total: messages.length,
            offset: 0,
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

    if (p === '/api/auth/check') {
      return route.fulfill({ json: { authenticated: true, role: 'admin' } });
    }
    if (p === '/api/config') {
      return route.fulfill({ json: { configured: true, features: { friends: true, bot: true, botMode: true } } });
    }
    if (p === '/api/onboarding/v2' && method === 'GET') {
      return route.fulfill({ json: { state: 'done', profileSaved: true, botId: 'bot-default', botName: 'Spider', configured: true } });
    }
    if (p === '/api/sessions' && method === 'GET') {
      return route.fulfill({ json: { activeSessionId: 'bot-sess-bot-custom', sessions: stateRef.sessions } });
    }
    if (p === '/api/conversations') {
      return route.fulfill({ json: [] });
    }
    if (p === '/api/friends') {
      return route.fulfill({ json: { friends: [], incoming: [], blocked: [] } });
    }
    if (p === '/api/groups') {
      return route.fulfill({ json: { groups: [] } });
    }
    if (p === '/api/neblink/status') {
      return route.fulfill({ json: { loggedIn: true, device: { id: 'dev-1', displayName: 'Kai' }, peers: [] } });
    }
    if (p === '/api/identity' || p.startsWith('/api/identity/')) {
      if (p.includes('avatar')) {
        return route.fulfill({ status: 200, contentType: 'image/png', body: STALE_RED_PNG });
      }
      return route.fulfill({ json: { agent: 'Nebula', displayName: 'Spider', hasAvatar: true, updatedAt: 1792904866655 } });
    }
    if (p === '/api/bots' && method === 'GET') {
      return route.fulfill({ json: { bots: stateRef.bots } });
    }
    if (p === '/api/bots/bot-default/avatar' && method === 'GET') {
      const buf = stateRef.avatarVersion >= 2 ? AVATAR_V2_PNG : AVATAR_V1_PNG;
      return route.fulfill({ status: 200, contentType: 'image/png', body: buf });
    }
    if (p === '/api/bots/bot-default/avatar' && method === 'PUT') {
      stateRef.avatarVersion = 2;
      const b = stateRef.bots.find((x) => x.id === 'bot-default');
      if (b) {
        b.updatedAt = 1796800000000;
        b.avatarUrl = '/api/bots/bot-default/avatar';
      }
      return route.fulfill({ json: { bot: b } });
    }
    const profileMatch = p.match(/^\/api\/bots\/([^/]+)\/profile$/);
    if (profileMatch && method === 'GET') {
      const bot = stateRef.bots.find((b) => b.id === profileMatch[1]);
      return route.fulfill({ json: { bot, soul: '' } });
    }
    if (p === '/api/bots/bot-custom' && method === 'DELETE') {
      stateRef.bots = stateRef.bots.filter((b) => b.id !== 'bot-custom');
      stateRef.sessions = stateRef.sessions.filter((s) => s.id !== 'bot-sess-bot-custom');
      return route.fulfill({ json: { ok: true, id: 'bot-custom' } });
    }
    if (p === '/api/models') {
      return route.fulfill({ json: { models: [{ id: 'gemini-4-neon', provider: 'IricalGemini' }] } });
    }
    if (p === '/api/projects') {
      return route.fulfill({ json: { projects: [{ id: 'stand', name: 'stand' }] } });
    }
    if (p === '/api/plugins') {
      return route.fulfill({ json: { plugins: [] } });
    }
    if (p.startsWith('/api/')) {
      return route.fulfill({ json: {} });
    }

    const rel = normalize(p === '/' ? '/index.html' : p).replace(/^([/\\])+/, '');
    const file = join(web, rel);
    if (file.startsWith(web) && existsSync(file)) {
      return route.fulfill({
        status: 200,
        contentType: mime[extname(file).toLowerCase()] || 'application/octet-stream',
        body: readFileSync(file),
      });
    }
    return route.abort();
  });

  await page.goto('http://127.0.0.1:6199/', { waitUntil: 'domcontentloaded' });
}

test('Desktop: delete active custom bot switches to bot-default with latest avatar and real history', async ({ page }) => {
  const stateRef = createFixtures();
  // Simulate user having updated bot-default avatar to v2
  stateRef.avatarVersion = 2;
  stateRef.bots[0].updatedAt = 1796800000000;

  await bootApp(page, { mobile: false, stateRef });

  // Open messages tab and select MutiPix
  await page.getByRole('button', { name: '消息', exact: true }).click();
  const mutiRow = page.locator('.bot-conv-row[data-session-id="bot-sess-bot-custom"]');
  await expect(mutiRow).toBeVisible({ timeout: 10000 });
  await mutiRow.click();

  // Wait for active bot session (MutiPix) to render
  await expect(page.locator('#session-name')).toHaveText('MutiPix', { timeout: 10000 });
  await expect(page.locator('#chat')).toContainText('MutiPix history message');

  // Open MutiPix profile modal via header avatar and delete it
  await page.locator('#bot-header-avatar').click();
  const deleteBtn = page.locator('[data-bot-profile-action="delete"]');
  await expect(deleteBtn).toBeVisible({ timeout: 5000 });
  await deleteBtn.click();

  // Confirm dialog
  const confirmBtn = page.locator('#modal-overlay #delete-confirm, #modal-overlay .btn-danger, #modal-overlay button:has-text("删除"), #modal-overlay button:has-text("确认")').last();
  await expect(confirmBtn).toBeVisible({ timeout: 5000 });
  await confirmBtn.click();

  // Verify redirect to bot-default (Spider) real session, NOT legacy-main-stale
  await expect(page.locator('#session-name')).toHaveText('Spider', { timeout: 5000 });
  await expect(page.locator('#main')).toHaveAttribute('data-session-kind', 'bot');
  await expect(page.locator('#chat')).toContainText('Spider real history message', { timeout: 5000 });

  // Verify #bot-header-avatar uses latest versioned bot-default avatar and #agent-avatar-btn is hidden
  const headerImg = page.locator('#bot-header-avatar img.bot-avatar-img');
  await expect(headerImg).toBeVisible();
  const src = await headerImg.getAttribute('src');
  expect(src).toContain('/api/bots/bot-default/avatar?v=1796800000000');
  await expect(page.locator('#agent-avatar-btn')).toBeHidden();

  await page.screenshot({ path: join(evidenceDir, 'desktop-after-delete-bot.png') });
});

test('Mobile (390x844): delete active custom bot pops back to list and re-entering Spider shows latest avatar + history with zero overflow', async ({ page }) => {
  const stateRef = createFixtures();
  stateRef.avatarVersion = 2;
  stateRef.bots[0].updatedAt = 1796800000000;

  await bootApp(page, { mobile: true, stateRef });

  // Open MutiPix from mobile messages list so nav stack is ['messages', 'chat']
  const mutiRow = page.locator('.bot-conv-row[data-session-id="bot-sess-bot-custom"]');
  await expect(mutiRow).toBeVisible({ timeout: 10000 });
  await mutiRow.click();

  await expect(page.locator('#session-name')).toHaveText('MutiPix', { timeout: 5000 });
  await expect(page.locator('#chat')).toContainText('MutiPix history message');

  // Open MutiPix mobile profile subpage and delete it
  await page.locator('#bot-header-avatar').click();
  const deleteBtn = page.locator('[data-bot-profile-action="delete"]');
  await expect(deleteBtn).toBeVisible({ timeout: 5000 });
  await deleteBtn.click();

  const confirmBtn = page.locator('#modal-overlay #delete-confirm, #modal-overlay .btn-danger, #modal-overlay button:has-text("删除"), #modal-overlay button:has-text("确认")').last();
  await expect(confirmBtn).toBeVisible({ timeout: 5000 });
  await confirmBtn.click();

  // Mobile must pop cleanly back to messages list (no blank stale Spider chat shell!)
  const spiderRow = page.locator('.bot-conv-row[data-session-id="d7c3cb54-dd90-4f3f-bbf6-e7898c425cff"]');
  await expect(spiderRow).toBeVisible({ timeout: 5000 });
  await expect(page.locator('.bot-conv-row[data-session-id="bot-sess-bot-custom"]')).toHaveCount(0);

  // Verify Spider row in messages list shows latest avatar URL
  const rowImgSrc = await spiderRow.locator('img.bot-avatar-img').getAttribute('src');
  expect(rowImgSrc).toContain('/api/bots/bot-default/avatar?v=1796800000000');

  const overflowList = await page.evaluate(() => document.documentElement.scrollWidth > window.innerWidth);
  expect(overflowList).toBe(false);
  await page.screenshot({ path: join(evidenceDir, 'mobile-after-delete-bot-list.png') });

  // Tap Spider in the list -> verify real history, latest avatar, and no legacy red spider
  await spiderRow.click();
  await expect(page.locator('#main')).toHaveAttribute('data-session-kind', 'bot', { timeout: 5000 });
  await expect(page.locator('#session-name')).toHaveText('Spider');
  await expect(page.locator('#chat')).toContainText('Spider real history message', { timeout: 5000 });
  await expect(page.locator('#agent-avatar-btn')).toBeHidden();

  const chatImgSrc = await page.locator('#bot-header-avatar img.bot-avatar-img').getAttribute('src');
  expect(chatImgSrc).toContain('/api/bots/bot-default/avatar?v=1796800000000');

  const overflowChat = await page.evaluate(() => document.documentElement.scrollWidth > window.innerWidth);
  expect(overflowChat).toBe(false);
  await page.screenshot({ path: join(evidenceDir, 'mobile-spider-after-reenter.png') });
});
