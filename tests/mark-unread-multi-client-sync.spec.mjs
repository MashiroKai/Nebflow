import { test, expect } from '@playwright/test';
import { createServer } from 'node:http';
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

function startStaticServer() {
  return new Promise((resolve) => {
    const server = createServer((req, res) => {
      const urlPath = (req.url || '/').split('?')[0];
      const rel = urlPath === '/' ? 'index.html' : urlPath.replace(/^\/+/, '');
      const abs = normalize(join(web, rel));
      if (!abs.startsWith(web)) {
        res.writeHead(403).end();
        return;
      }
      try {
        const data = readFileSync(abs);
        res.writeHead(200, { 'Content-Type': mime[extname(abs)] || 'application/octet-stream' });
        res.end(data);
      } catch {
        res.writeHead(404).end();
      }
    });
    server.listen(0, '127.0.0.1', () => {
      const addr = server.address();
      resolve({ server, baseUrl: `http://127.0.0.1:${addr.port}` });
    });
  });
}

function createSharedBackend() {
  const bots = [
    {
      id: 'bot-a',
      name: 'Bot Alpha',
      intro: '主助手',
      sessionId: 'bot-sess-bot-a',
      avatar: { color: '#10b981', pattern: [] },
      avatarUrl: null,
      isDefault: true,
      projectIds: [],
      plugins: [],
      updatedAt: 1700000000000,
    },
  ];

  const sessions = [
    {
      id: 'bot-sess-bot-a',
      name: 'Bot Alpha',
      sessionKind: 'bot',
      botId: 'bot-a',
      createdAt: 1700000000000,
      updatedAt: 1700000000000,
      lastMessageAt: 1700000000000,
      lastPreview: '你好，我是 Bot Alpha',
      hasUnread: false,
    },
  ];

  const conversations = [
    {
      conversationId: 'c-dm-1',
      kind: 'dm',
      friend: { userId: 'u-alice', neblinkId: 'nb-alice', name: '林知夏', avatarUrl: null },
      lastMessage: { id: 101, senderId: 'u-alice', kind: 'text', body: '晚点聊', createdAt: new Date(Date.now() - 60000).toISOString() },
      unreadCount: 0,
    },
    {
      conversationId: 'c-group-1',
      kind: 'group',
      friend: { userId: 'g-1', neblinkId: 'grp-1', name: '产品研发群', avatarUrl: null },
      lastMessage: { id: 202, senderId: 'u-alice', kind: 'text', body: '已同步进展', createdAt: new Date(Date.now() - 30000).toISOString() },
      unreadCount: 0,
    },
  ];

  const messagesByConv = {
    'c-dm-1': [
      { id: 101, conversationId: 'c-dm-1', senderId: 'u-alice', kind: 'text', body: '晚点聊', createdAt: new Date(Date.now() - 60000).toISOString() },
    ],
    'c-group-1': [
      { id: 202, conversationId: 'c-group-1', senderId: 'u-alice', kind: 'text', body: '已同步进展', createdAt: new Date(Date.now() - 30000).toISOString() },
    ],
  };

  const manualUnreadIds = new Set();
  const wsClients = new Set();

  function broadcast(payload) {
    const raw = JSON.stringify(payload);
    for (const ws of wsClients) {
      try { ws.send(raw); } catch { /* ignore closed */ }
    }
  }

  async function attachClient(page, { isMobile }) {
    await page.setViewportSize(isMobile ? { width: 390, height: 844 } : { width: 1280, height: 800 });
    await page.addInitScript(({ mobile }) => {
      localStorage.setItem('nebflow_token', 'test-token');
      localStorage.setItem('neblink_token', 'test-token');
      localStorage.setItem('nebflow_locale', 'zh-CN');
      localStorage.setItem('neblink_locale', 'zh-CN');
      localStorage.setItem('stand_sw', '0');
      localStorage.setItem('nebflow_theme', 'light');
      if (mobile) localStorage.setItem('nebflow_mobile_force', '1');
      else localStorage.removeItem('nebflow_mobile_force');
    }, { mobile: isMobile });

    await page.routeWebSocket(/\/ws/, (ws) => {
      wsClients.add(ws);
      ws.onClose(() => wsClients.delete(ws));
      ws.onMessage((raw) => {
        try {
          const msg = JSON.parse(String(raw));
          if (msg.type === 'getConfig') {
            ws.send(JSON.stringify({
              type: 'configData',
              config: '{"features":{"friends":true},"llm":{"providers":{"openai":{}}}}',
              configured: true,
            }));
          } else if (msg.type === 'getSessions' || msg.type === 'listSessions') {
            ws.send(JSON.stringify({
              type: 'sessionList',
              activeId: 'sess-main-default',
              sessions: [
                {
                  id: 'sess-main-default',
                  name: 'Main',
                  createdAt: 1700000000000,
                  updatedAt: 1700000000000,
                  hasUnread: false,
                },
                ...sessions,
              ],
              folders: [],
            }));
          } else if (msg.type === 'getPendingAsks') {
            ws.send(JSON.stringify({ type: 'pendingAsksSnapshot', asks: [], covers: ['askUser', 'askPermission'] }));
          } else if (msg.type === 'getHistory' || msg.type === 'subscribeSession') {
            ws.send(JSON.stringify({
              type: 'historyPage',
              sessionId: msg.sessionId,
              messages: [],
              total: 0,
              offset: 0,
              hasMore: false,
            }));
          }
        } catch { /* ignore */ }
      });
    });

    await page.route('**/api/**', async (route) => {
      const req = route.request();
      const url = new URL(req.url());
      const path = url.pathname;
      const method = req.method();
      const json = (status, body) => route.fulfill({
        status,
        contentType: 'application/json; charset=utf-8',
        body: JSON.stringify(body),
      });

      if (path === '/api/auth/check') return json(200, { authenticated: true });
      if (path === '/api/onboarding/v2') return json(200, { state: 'done', configured: true, profileSaved: true });
      if (path === '/api/projects') return json(200, { projects: [] });
      if (path === '/api/models') return json(200, { models: [{ ref: 'openai/gpt-5', label: 'GPT-5' }] });
      if (path === '/api/bots') return json(200, { bots });
      if (path === '/api/sessions' && method === 'GET') {
        return json(200, { sessions, activeId: 'sess-main-default' });
      }
      const sessUnreadMatch = path.match(/^\/api\/sessions\/([^/]+)\/(unread|read)$/);
      if (sessUnreadMatch && method === 'POST') {
        const sid = decodeURIComponent(sessUnreadMatch[1]);
        const hasUnread = sessUnreadMatch[2] === 'unread';
        const s = sessions.find((item) => item.id === sid);
        if (!s) return json(404, { error: 'not found' });
        s.hasUnread = hasUnread;
        broadcast({ type: 'sessionUnreadChanged', sessionId: sid, hasUnread });
        return json(200, { ok: true, sessionId: sid, hasUnread });
      }
      if (path === '/api/neblink/status') {
        return json(200, {
          loggedIn: true,
          userId: 'kai-1',
          neblinkId: 'nb-kai',
          name: 'Kai',
          state: 'connected',
          device: { id: 'dev-1', displayName: 'Kai', email: 'kai@stand.dev', githubLogin: 'kai-dev' },
          peers: [],
        });
      }
      if (path === '/api/friends') {
        return json(200, { friends: [{ userId: 'u-alice', neblinkId: 'nb-alice', name: '林知夏', avatarUrl: '' }], incoming: [], outgoing: [] });
      }
      if (path === '/api/friends/requests') return json(200, { incoming: [], outgoing: [] });
      if (path === '/api/groups') {
        return json(200, { groups: [{ id: 'g-1', conversationId: 'c-group-1', name: '产品研发群', memberCount: 3 }] });
      }
      if (path === '/api/groups/invites') return json(200, { invites: [] });
      if (path === '/api/conversations' && method === 'GET') return json(200, conversations);
      if (path === '/api/conversations/pinned' && method === 'GET') return json(200, { pinnedKeys: [] });
      if (path === '/api/conversations/manual-unread' && method === 'GET') {
        return json(200, { conversationIds: [...manualUnreadIds].sort() });
      }
      if (path === '/api/conversations/manual-unread' && method === 'PUT') {
        const body = JSON.parse(req.postData() || '{}');
        const cid = body.conversationId;
        const unread = Boolean(body.unread);
        if (unread) manualUnreadIds.add(cid);
        else manualUnreadIds.delete(cid);
        broadcast({ type: 'conversationUnreadChanged', conversationId: cid, manualUnread: unread });
        return json(200, { ok: true, conversationId: cid, manualUnread: unread });
      }
      const convMsgMatch = path.match(/^\/api\/conversations\/([^/]+)\/messages$/);
      if (convMsgMatch && method === 'GET') {
        const cid = decodeURIComponent(convMsgMatch[1]);
        return json(200, messagesByConv[cid] || []);
      }
      const convReadMatch = path.match(/^\/api\/conversations\/([^/]+)\/read$/);
      if (convReadMatch && method === 'POST') {
        const cid = decodeURIComponent(convReadMatch[1]);
        manualUnreadIds.delete(cid);
        const conv = conversations.find((c) => c.conversationId === cid);
        if (conv) conv.unreadCount = 0;
        broadcast({ type: 'conversationUnreadChanged', conversationId: cid, unread: false, manualUnread: false });
        return json(200, { ok: true });
      }
      if (path === '/api/devices') return json(200, { devices: [] });
      if (path === '/api/tasks' || path.startsWith('/api/todos')) return json(200, { items: [], todos: [] });
      if (path === '/api/skills') return json(200, { skills: [] });
      if (path === '/api/plugins') return json(200, { plugins: [] });
      return json(200, {});
    });
  }

  return { attachClient };
}

async function openMessagesPanel(page, isMobile) {
  await page.waitForFunction(() => document.querySelectorAll('.fm-conv-row').length > 0, { timeout: 15000 });
  if (!isMobile) {
    await page.waitForSelector('#messages-btn', { state: 'visible', timeout: 15000 });
    if (!(await page.locator('.fm-conv-row').first().isVisible().catch(() => false))) {
      await page.click('#messages-btn');
    }
  } else {
    if (!(await page.locator('.fm-conv-row').first().isVisible().catch(() => false))) {
      const mobileTab = page.locator('[data-mobile-tab="messages"], .mobile-tab-btn[data-tab="messages"], .mobile-dock-btn').first();
      if (await mobileTab.count()) await mobileTab.click();
    }
  }
  await page.waitForSelector('.fm-conv-row', { state: 'visible', timeout: 15000 });
}

test('manual unread & read syncs across desktop and mobile clients in real time and across reload', async ({ browser }) => {
  const { server, baseUrl } = await startStaticServer();
  const backend = createSharedBackend();
  const desktopCtx = await browser.newContext();
  const mobileCtx = await browser.newContext();

  try {
    const desktop = await desktopCtx.newPage();
    const mobile = await mobileCtx.newPage();

    await backend.attachClient(desktop, { isMobile: false });
    await backend.attachClient(mobile, { isMobile: true });

    await desktop.goto(baseUrl, { waitUntil: 'domcontentloaded' });
    await mobile.goto(baseUrl, { waitUntil: 'domcontentloaded' });

    await openMessagesPanel(desktop, false);
    await openMessagesPanel(mobile, true);

    const desktopBotRow = desktop.locator('.bot-conv-row[data-session-id="bot-sess-bot-a"]');
    const mobileBotRow = mobile.locator('.bot-conv-row[data-session-id="bot-sess-bot-a"]');
    const desktopDmRow = desktop.locator('.fm-conv-row[data-conversation-id="c-dm-1"]');
    const mobileDmRow = mobile.locator('.fm-conv-row[data-conversation-id="c-dm-1"]');
    const desktopGroupRow = desktop.locator('.fm-conv-row[data-conversation-id="c-group-1"]');
    const mobileGroupRow = mobile.locator('.fm-conv-row[data-conversation-id="c-group-1"]');

    await expect(desktopBotRow).toBeVisible();
    await expect(mobileBotRow).toBeVisible();
    await expect(desktopDmRow).toBeVisible();
    await expect(mobileDmRow).toBeVisible();
    await expect(desktopGroupRow).toBeVisible();
    await expect(mobileGroupRow).toBeVisible();

    // 1. Desktop marks Bot Alpha, Friend DM, and Group Chat as unread -> Mobile updates in real time
    await desktopBotRow.click({ button: 'right' });
    await desktop.locator('.fm-context-menu button[role="menuitem"]', { hasText: '标为未读' }).click();
    await expect(desktopBotRow.locator('.fm-row-badge')).toHaveText('1');
    await expect(mobileBotRow.locator('.fm-row-badge')).toHaveText('1');

    await desktopDmRow.click({ button: 'right' });
    await desktop.locator('.fm-context-menu button[role="menuitem"]', { hasText: '标为未读' }).click();
    await expect(desktopDmRow.locator('.fm-row-badge')).toHaveText('1');
    await expect(mobileDmRow.locator('.fm-row-badge')).toHaveText('1');

    await desktopGroupRow.click({ button: 'right' });
    await desktop.locator('.fm-context-menu button[role="menuitem"]', { hasText: '标为未读' }).click();
    await expect(desktopGroupRow.locator('.fm-row-badge')).toHaveText('1');
    await expect(mobileGroupRow.locator('.fm-row-badge')).toHaveText('1');

    // 2. Both clients reload -> persisted server state keeps all 3 unread badges on both ends
    await desktop.reload({ waitUntil: 'domcontentloaded' });
    await mobile.reload({ waitUntil: 'domcontentloaded' });
    await openMessagesPanel(desktop, false);
    await openMessagesPanel(mobile, true);

    await expect(desktopBotRow.locator('.fm-row-badge')).toHaveText('1');
    await expect(mobileBotRow.locator('.fm-row-badge')).toHaveText('1');
    await expect(desktopDmRow.locator('.fm-row-badge')).toHaveText('1');
    await expect(mobileDmRow.locator('.fm-row-badge')).toHaveText('1');
    await expect(desktopGroupRow.locator('.fm-row-badge')).toHaveText('1');
    await expect(mobileGroupRow.locator('.fm-row-badge')).toHaveText('1');

    // 3. Mobile marks Bot Alpha & Friend DM as read via swipe button, and opens Group Chat -> Desktop clears in real time
    await mobileBotRow.locator('.conv-swipe-btn-read').dispatchEvent('click');
    await expect(mobileBotRow.locator('.fm-row-badge')).toHaveCount(0);
    await expect(desktopBotRow.locator('.fm-row-badge')).toHaveCount(0);

    await mobileDmRow.locator('.conv-swipe-btn-read').dispatchEvent('click');
    await expect(mobileDmRow.locator('.fm-row-badge')).toHaveCount(0);
    await expect(desktopDmRow.locator('.fm-row-badge')).toHaveCount(0);

    await mobileGroupRow.click();
    await expect(desktopGroupRow.locator('.fm-row-badge')).toHaveCount(0);

    // 4. Reload again -> cleared state persists on both ends
    await desktop.reload({ waitUntil: 'domcontentloaded' });
    await mobile.reload({ waitUntil: 'domcontentloaded' });
    await openMessagesPanel(desktop, false);
    await openMessagesPanel(mobile, true);

    await expect(desktopBotRow.locator('.fm-row-badge')).toHaveCount(0);
    await expect(mobileBotRow.locator('.fm-row-badge')).toHaveCount(0);
    await expect(desktopDmRow.locator('.fm-row-badge')).toHaveCount(0);
    await expect(mobileDmRow.locator('.fm-row-badge')).toHaveCount(0);
    await expect(desktopGroupRow.locator('.fm-row-badge')).toHaveCount(0);
    await expect(mobileGroupRow.locator('.fm-row-badge')).toHaveCount(0);
  } finally {
    await desktopCtx.close().catch(() => {});
    await mobileCtx.close().catch(() => {});
    server.close();
  }
});
