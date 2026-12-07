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

const BOT_A = {
  id: 'bot-alpha',
  name: 'AlphaBot',
  intro: 'Alpha 助手',
  sessionId: 'bot-sess-bot-alpha',
  avatar: { color: '#10b981', pattern: [] },
  avatarUrl: null,
  isDefault: true,
  projectIds: [],
  plugins: [],
  updatedAt: 1700000000000,
};

const BOT_B = {
  id: 'bot-beta',
  name: 'BetaBot',
  intro: 'Beta 助手',
  sessionId: 'bot-sess-bot-beta',
  avatar: { color: '#3b82f6', pattern: [] },
  avatarUrl: null,
  isDefault: false,
  projectIds: [],
  plugins: [],
  updatedAt: 1700000001000,
};

const SESSIONS = [
  {
    id: BOT_A.sessionId,
    name: BOT_A.name,
    sessionKind: 'bot',
    createdAt: 1700000000000,
    updatedAt: 1700000000000,
    lastMessageAt: 1700000000000,
    lastPreview: 'Alpha ready',
  },
  {
    id: BOT_B.sessionId,
    name: BOT_B.name,
    sessionKind: 'bot',
    createdAt: 1700000001000,
    updatedAt: 1700000001000,
    lastMessageAt: 1700000001000,
    lastPreview: 'Beta ready',
  },
];

async function boot(page) {
  await page.setViewportSize({ width: 1440, height: 900 });
  await page.addInitScript(() => {
    localStorage.setItem('nebflow_token', 'test');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('stand_sw', '0');
    localStorage.setItem('nebflow_theme', 'light');
  });

  let wsConn = null;
  const histories = {
    [BOT_A.sessionId]: [
      { type: 'user', text: 'Alpha history 1', timestamp: 1700000000100 },
      { type: 'ai', text: 'Alpha reply 1', timestamp: 1700000000200 },
    ],
    [BOT_B.sessionId]: [
      { type: 'user', text: 'Beta history 1', timestamp: 1700000001100 },
      { type: 'ai', text: 'Beta reply 1', timestamp: 1700000001200 },
    ],
  };

  await page.routeWebSocket(/\/ws/, (ws) => {
    wsConn = ws;
    ws.onMessage((raw) => {
      try {
        const msg = JSON.parse(String(raw));
        if (msg.type === 'getConfig') {
          ws.send(JSON.stringify({ type: 'configData', config: '{}', configured: true }));
        } else if (msg.type === 'getSessions') {
          ws.send(JSON.stringify({ type: 'sessionList', activeId: BOT_A.sessionId, sessions: SESSIONS }));
        } else if (msg.type === 'getPendingAsks') {
          ws.send(JSON.stringify({ type: 'pendingAsksSnapshot', asks: [], covers: ['askUser', 'askPermission'] }));
        } else if (msg.type === 'getHistory' || msg.type === 'subscribeSession') {
          const msgs = histories[msg.sessionId] || [];
          ws.send(JSON.stringify({ type: 'historyPage', sessionId: msg.sessionId, messages: msgs, total: msgs.length, offset: 0, hasMore: false }));
        }
      } catch (_) {}
    });
    ws.send(JSON.stringify({ type: 'serverConfig', version: 'test', thinkMode: 'medium', thinking: 'medium' }));
    ws.send(JSON.stringify({ type: 'configData', config: '{}', configured: true }));
    ws.send(JSON.stringify({ type: 'sessionList', activeId: BOT_A.sessionId, sessions: SESSIONS }));
  });

  await page.route('**/*', async (route) => {
    const url = new URL(route.request().url());
    const p = decodeURIComponent(url.pathname);
    if (p === '/api/neblink/status') {
      return route.fulfill({
        json: { loggedIn: true, userId: 'kai-1', device: { id: 'dev-1', displayName: 'Kai' }, peers: [] },
      });
    }
    if (p === '/api/bots') {
      return route.fulfill({ json: { bots: [BOT_A, BOT_B] } });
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
    if (p.startsWith('/api/')) {
      return route.fulfill({ json: {} });
    }

    const rel = p === '/' ? 'index.html' : p.replace(/^\/+/, '');
    const file = normalize(join(web, rel));
    if (!file.startsWith(web)) return route.fulfill({ status: 403, body: '' });
    try {
      const body = readFileSync(file);
      return route.fulfill({ status: 200, contentType: mime[extname(file)] || 'application/octet-stream', body });
    } catch {
      return route.fulfill({ status: 404, body: '' });
    }
  });

  await page.goto('http://127.0.0.1/');
  await page.waitForSelector('#chat', { timeout: 15000 });
  await page.waitForTimeout(400);

  return {
    sendWsFrame: (obj) => {
      if (!wsConn) throw new Error('WS not connected');
      wsConn.send(JSON.stringify(obj));
    },
  };
}

test.describe('双 Bot 串会话与条幅隔离回归', () => {
  test('Bot B 后台来消息/流式/AskUser/错误卡/通知时 Bot A 零串扰，切换后各自独立展示与隐藏', async ({ page }) => {
    const { sendWsFrame } = await boot(page);

    await page.click('#messages-btn');
    await expect(page.locator(`.bot-conv-row[data-session-id="${BOT_A.sessionId}"]`)).toBeVisible();
    await page.click(`.bot-conv-row[data-session-id="${BOT_A.sessionId}"]`);
    await expect(page.locator('#chat .row')).toHaveCount(2);

    const initialChatHtml = await page.locator('#chat').innerHTML();

    // 模拟 Bot B 在后台收到：新用户消息、流式思考与正文、完整回复、injected 通知、AskUser、错误/不可用卡、超限通知
    sendWsFrame({ type: 'bridgeUser', sessionId: BOT_B.sessionId, text: 'Bot B 用户新消息' });
    sendWsFrame({ type: 'user', injected: true, source: 'mail', sessionId: BOT_B.sessionId, text: 'Bot B injected 通知' });
    sendWsFrame({ type: 'thinkingDelta', sessionId: BOT_B.sessionId, delta: 'Bot B 思考中...' });
    sendWsFrame({ type: 'textDelta', sessionId: BOT_B.sessionId, delta: 'Bot B 流式回复内容' });
    sendWsFrame({ type: 'done', sessionId: BOT_B.sessionId, model: 'test-model' });
    sendWsFrame({
      type: 'askUser',
      sessionId: BOT_B.sessionId,
      requestId: 'ask-beta-1',
      agentName: BOT_B.name,
      items: [{ question: 'Bot B 请确认操作', options: [{ label: '确认' }] }],
    });
    sendWsFrame({ type: 'modelUnavailable', sessionId: BOT_B.sessionId, slot: 'kernel', reason: 'quota' });
    sendWsFrame({ type: 'llmFailure', sessionId: BOT_B.sessionId, layer: 'kernel', modelRef: 'm1', message: 'Bot B failed', agents: [] });
    sendWsFrame({ type: 'errorEscalated', sessionId: BOT_B.sessionId, agentId: BOT_B.name, reason: 'timeout', level: 1, retryCount: 2 });
    sendWsFrame({ type: 'messageTooLarge', sessionId: BOT_B.sessionId, sizeBytes: 70 * 1024 * 1024, limitBytes: 64 * 1024 * 1024 });

    await page.waitForTimeout(200);

    // 1. Bot A 聊天区 DOM 零新增气泡、零流式污染、零错误/不可用卡
    await expect(page.locator('#chat .row')).toHaveCount(2);
    await expect(page.locator('#chat .llm-failure-card, #chat .error-escalation-card, #chat .model-unavailable-card')).toHaveCount(0);
    expect(await page.locator('#chat').innerHTML()).toBe(initialChatHtml);

    // 2. Bot A 零新消息条幅 / scroll-new-pill / notification-banner / ask-pending-bar
    await expect(page.locator('.scroll-new-pill[data-nf-unread-jump="main"]')).toBeHidden();
    await expect(page.locator('#notification-banner .notif-item')).toHaveCount(0);
    await expect(page.locator('#ask-pending-bar')).toBeHidden();

    // 3. 消息列表中 Bot B 的未读绿角标正常递增（done 1 + askUser 1 = 2）
    const botBRowBadge = page.locator(`.bot-conv-row[data-session-id="${BOT_B.sessionId}"] .fm-row-badge`);
    await expect(botBRowBadge).toBeVisible();
    await expect(botBRowBadge).toHaveText('2');
    const rowBg = await botBRowBadge.evaluate((el) => getComputedStyle(el).backgroundColor);
    expect(rowBg).toBe('rgb(7, 193, 96)');

    // 4. 切换到 Bot B：Bot B 自身条幅（AskUser + 归属 Bot B 的 reminder 通知）正确展示
    await page.click(`.bot-conv-row[data-session-id="${BOT_B.sessionId}"]`);
    await expect(botBRowBadge).toHaveCount(0);
    await expect(page.locator('#ask-pending-bar')).toBeVisible();
    await expect(page.locator('#ask-pending-bar .ask-pending-row')).toHaveAttribute('data-request-id', 'ask-beta-1');
    await expect(page.locator('#notification-banner .notif-item')).toHaveCount(1);

    // 5. 切回 Bot A：Bot B 条幅立即消失、零残留
    await page.click(`.bot-conv-row[data-session-id="${BOT_A.sessionId}"]`);
    await expect(page.locator('#ask-pending-bar')).toBeHidden();
    await expect(page.locator('#notification-banner .notif-item')).toHaveCount(0);
    await expect(page.locator('.scroll-new-pill[data-nf-unread-jump="main"]')).toBeHidden();
  });
});
