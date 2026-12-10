import { test, expect } from '@playwright/test';
import { readFileSync, mkdirSync } from 'node:fs';
import { dirname, extname, join, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const rootDir = join(dirname(fileURLToPath(import.meta.url)), '..');
const web = join(rootDir, 'src', 'main', 'resources', 'web');
const evidenceDir = join(rootDir, '..', '..', 'tmp', 'askuser-card-bot-name-20261210', 'evidence');
mkdirSync(evidenceDir, { recursive: true });

const mime = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.json': 'application/json; charset=utf-8',
};

const BOT_DEFAULT = {
  id: 'bot-default',
  name: 'Mashiro',
  intro: '默认助手',
  sessionId: 'bot-sess-bot-default',
  avatar: { color: '#10b981', pattern: [] },
  avatarUrl: null,
  isDefault: true,
  projectIds: [],
  plugins: [],
  updatedAt: 1700000000000,
};

const BOT_PHYSICS = {
  id: 'bot-physics',
  name: 'PhysicsBot',
  intro: '核物理仿真助手',
  sessionId: 'bot-sess-physics',
  avatar: { color: '#3b82f6', pattern: [] },
  avatarUrl: null,
  isDefault: false,
  projectIds: [],
  plugins: [],
  updatedAt: 1700000001000,
};

const SESSIONS = [
  {
    id: BOT_DEFAULT.sessionId,
    name: BOT_DEFAULT.name,
    sessionKind: 'bot',
    botId: BOT_DEFAULT.id,
    createdAt: 1700000000000,
    updatedAt: 1700000000000,
    lastMessageAt: 1700000000000,
    lastPreview: '你好，我是 Mashiro',
  },
  {
    id: BOT_PHYSICS.sessionId,
    name: BOT_PHYSICS.name,
    sessionKind: 'bot',
    botId: BOT_PHYSICS.id,
    createdAt: 1700000001000,
    updatedAt: 1700000001000,
    lastMessageAt: 1700000001000,
    lastPreview: '双探头联合仿真已就绪',
  },
];

async function bootApp(page, { mobile = false, theme = 'light', historyBySession = {} } = {}) {
  await page.setViewportSize(mobile ? { width: 390, height: 844 } : { width: 1440, height: 900 });
  await page.addInitScript((th) => {
    localStorage.setItem('nebflow_token', 'test');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('stand_sw', '0');
    localStorage.setItem('nebflow_theme', th);
  }, theme);

  let wsConn = null;
  await page.routeWebSocket(/\/ws/, (ws) => {
    wsConn = ws;
    ws.onMessage((raw) => {
      try {
        const msg = JSON.parse(String(raw));
        if (msg.type === 'getHistory') {
          const sid = msg.sessionId;
          const messages = historyBySession[sid] || [];
          ws.send(JSON.stringify({
            type: 'historyPage',
            sessionId: sid,
            messages,
            total: messages.length,
            offset: 0,
            hasMore: false,
          }));
        } else if (msg.type === 'listPendingAsks') {
          ws.send(JSON.stringify({ type: 'pendingAsksSnapshot', requests: [], covers: ['askUser', 'askPermission'] }));
        }
      } catch {
        // ignore non-json
      }
    });

    ws.send(JSON.stringify({ type: 'configData', config: '{}', configured: true, onboarding: 'done' }));
    ws.send(JSON.stringify({ type: 'agentList', agents: [{ name: 'Nebula', displayName: 'Spider' }] }));
    ws.send(JSON.stringify({ type: 'sessionList', sessions: SESSIONS }));
  });

  await page.route('**/*', (route) => {
    const url = new URL(route.request().url());
    const p = decodeURIComponent(url.pathname);
    if (p === '/api/neblink/status') {
      return route.fulfill({
        json: { loggedIn: true, userId: 'kai-1', device: { id: 'dev-1', displayName: 'Kai' }, peers: [] },
      });
    }
    if (p === '/api/bots') {
      return route.fulfill({ json: { bots: [BOT_DEFAULT, BOT_PHYSICS] } });
    }
    if (p === '/api/sessions') {
      return route.fulfill({ json: { sessions: SESSIONS } });
    }
    if (p === '/api/conversations') {
      return route.fulfill({ json: { conversations: [] } });
    }
    if (p === '/api/friends') {
      return route.fulfill({ json: { friends: [] } });
    }
    if (p === '/api/groups') {
      return route.fulfill({ json: { groups: [], pendingInvites: [] } });
    }
    if (p === '/agents/Nebula/agent.json') {
      return route.fulfill({ json: { name: 'Nebula', displayName: 'Spider' } });
    }
    if (p.startsWith('/api/') || p.startsWith('/agents/')) return route.fulfill({ json: {} });
    const rel = p === '/' ? 'index.html' : p.replace(/^\/+/, '');
    const file = normalize(join(web, rel));
    if (!file.startsWith(web)) return route.fulfill({ status: 403, body: '' });
    try {
      return route.fulfill({
        status: 200,
        contentType: mime[extname(file)] || 'application/octet-stream',
        body: readFileSync(file),
      });
    } catch {
      return route.fulfill({ status: 404, body: '' });
    }
  });

  await page.goto('http://127.0.0.1/');
  await page.waitForSelector('#chat', { timeout: 15000 });
  await page.waitForTimeout(400);
  return { getWs: () => wsConn };
}

async function openBotSession(page, sessionId, { mobile = false } = {}) {
  if (!mobile) {
    await page.click('#messages-btn');
  }
  const row = page.locator(`.bot-conv-row[data-session-id="${sessionId}"]`);
  await expect(row).toBeVisible({ timeout: 5000 });
  await row.click();
  await page.waitForTimeout(250);
}

test.describe('Bot AskUser card source label', () => {
  test('custom Bot displays its own name in pending, answered, and refresh-replay states (never Spider)', async ({ page, browser }) => {
    const askItems = [
      {
        question: '要不要补跑一版「EJ-254 掺硼 + 1" CLYC」双探头联合仿真？',
        options: [
          { label: '加跑「EJ-254 + 1" CLYC」联合仿真对比', description: '量化实时 γ 标定与吸热中子影响' },
          { label: '维持 EJ-200 + 1" CLYC，不换材料', description: '维持现行定型，不再加跑' },
        ],
      },
    ];

    const { getWs } = await bootApp(page);
    await openBotSession(page, BOT_PHYSICS.sessionId);

    // 1. Live pending state
    const ws = getWs();
    ws.send(JSON.stringify({
      type: 'askUser',
      sessionId: BOT_PHYSICS.sessionId,
      agentName: 'PhysicsBot',
      requestId: 'ask-physics-1',
      items: askItems,
    }));

    const badge = page.locator('.ask-user-source').first();
    await expect(badge).toBeVisible({ timeout: 5000 });
    await expect(badge).toHaveText('PhysicsBot');
    await expect(badge).not.toHaveText('Spider');

    // 2. Answered state
    await page.locator('.option-btn[data-label^="加跑"]').click();
    await page.locator('.option-confirm').click();
    await expect(page.locator('.option-answer')).toContainText('加跑');
    await expect(badge).toHaveText('PhysicsBot');

    await page.screenshot({ path: join(evidenceDir, 'bot-askuser-name-desktop-light.png') });

    // 3. Refresh replay state (fresh page load with historyPage: answered askUser + user answer row)
    const darkCtx = await browser.newContext({ viewport: { width: 1440, height: 900 } });
    const darkPage = await darkCtx.newPage();
    try {
      await bootApp(darkPage, {
        theme: 'dark',
        historyBySession: {
          [BOT_PHYSICS.sessionId]: [
            {
              type: 'askUser',
              requestId: 'ask-physics-hist-1',
              agentName: 'PhysicsBot',
              items: askItems,
            },
            {
              type: 'user',
              text: '[回答提问] 加跑「EJ-254 + 1" CLYC」联合仿真对比',
              answerOf: 'ask-physics-hist-1',
              answerText: '加跑「EJ-254 + 1" CLYC」联合仿真对比',
            },
          ],
        },
      });
      await openBotSession(darkPage, BOT_PHYSICS.sessionId);
      await darkPage.evaluate(() => document.documentElement.setAttribute('data-theme', 'dark'));
      const replayBadge = darkPage.locator('.ask-user-source').first();
      await expect(replayBadge).toBeVisible({ timeout: 5000 });
      await expect(replayBadge).toHaveText('PhysicsBot');
      await expect(darkPage.locator('.option-answer')).toContainText('加跑');
      await darkPage.waitForTimeout(200);
      await darkPage.screenshot({ path: join(evidenceDir, 'bot-askuser-name-desktop-dark.png') });
    } finally {
      await darkCtx.close();
    }
  });

  test('renamed bot-default displays its configured displayName (Mashiro) instead of Spider, and delegate ownerName is preserved', async ({ page }) => {
    const { getWs } = await bootApp(page, { mobile: true, theme: 'light' });
    await openBotSession(page, BOT_DEFAULT.sessionId, { mobile: true });

    const ws = getWs();
    // Simulate backend payload with legacy 'Nebula' key as well — frontend still resolves bot-default's Mashiro
    ws.send(JSON.stringify({
      type: 'askUser',
      sessionId: BOT_DEFAULT.sessionId,
      agentName: 'Nebula',
      requestId: 'ask-default-1',
      items: [{ question: '默认 Bot 改名后是否显示 Mashiro？', options: [{ label: '确认' }] }],
    }));

    const badge = page.locator('.ask-user-source').first();
    await expect(badge).toBeVisible({ timeout: 5000 });
    await expect(badge).toHaveText('Mashiro');
    await expect(badge).not.toHaveText('Spider');

    // Delegate ask inside Bot session preserves explicit delegate ownerName
    ws.send(JSON.stringify({
      type: 'askUser',
      sessionId: BOT_DEFAULT.sessionId,
      agentName: 'Nebula',
      ownerName: 'delegate-sim-batch',
      nodeName: 'solver',
      requestId: 'ask-delegate-1',
      items: [{ question: '委托节点提问是否保留真实来源？', options: [{ label: '保留' }] }],
    }));

    const delegateBadge = page.locator('.ask-user-source').nth(1);
    await expect(delegateBadge).toBeVisible({ timeout: 5000 });
    await expect(delegateBadge).toHaveText('delegate-sim-batch · solver');

    await page.waitForTimeout(350);
    await page.screenshot({ path: join(evidenceDir, 'bot-askuser-name-mobile.png') });
  });
});
