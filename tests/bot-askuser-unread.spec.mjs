import { test, expect } from '@playwright/test';
import { readFileSync, mkdirSync } from 'node:fs';
import { dirname, extname, join, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const rootDir = join(dirname(fileURLToPath(import.meta.url)), '..');
const web = join(rootDir, 'src', 'main', 'resources', 'web');
const evidenceDir = join(rootDir, '..', '..', 'tmp', 'bot-askuser-unread', 'evidence');
mkdirSync(evidenceDir, { recursive: true });

const mime = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.json': 'application/json; charset=utf-8',
};

const BOT_A = {
  id: 'bot-default',
  name: 'Stand',
  intro: '默认智能体助手',
  sessionId: 'bot-sess-bot-default',
  avatar: { color: '#10b981', pattern: [] },
  avatarUrl: null,
  isDefault: true,
  projectIds: [],
  plugins: [],
  updatedAt: 1700000000000,
};

const BOT_B = {
  id: 'bot-research',
  name: 'ResearchBot',
  intro: '深度调研助手',
  sessionId: 'bot-sess-bot-research',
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
    lastPreview: '你好，我是 Stand',
  },
  {
    id: BOT_B.sessionId,
    name: BOT_B.name,
    sessionKind: 'bot',
    createdAt: 1700000001000,
    updatedAt: 1700000001000,
    lastMessageAt: 1700000001000,
    lastPreview: '随时为你调研资料',
  },
];

async function boot(page, { mobile = false } = {}) {
  await page.setViewportSize(mobile ? { width: 390, height: 844 } : { width: 1440, height: 900 });
  await page.addInitScript(() => {
    localStorage.setItem('nebflow_token', 'test');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('stand_sw', '0');
    localStorage.setItem('nebflow_theme', 'light');
  });

  let wsConn = null;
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
          ws.send(JSON.stringify({ type: 'historyPage', sessionId: msg.sessionId, messages: [], total: 0, offset: 0, hasMore: false }));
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

test.describe('Bot AskUser 隔离与未读角标/通知闭环', () => {
  test('桌面端：AskUser 条幅按 Bot 会话严格隔离 + Bot 未读按条数计绿标与通知并清零', async ({ page }) => {
    const { sendWsFrame } = await boot(page, { mobile: false });

    // 打开消息列表并进入 Bot A
    await page.click('#messages-btn');
    await expect(page.locator(`.bot-conv-row[data-session-id="${BOT_A.sessionId}"]`)).toBeVisible();
    await page.click(`.bot-conv-row[data-session-id="${BOT_A.sessionId}"]`);

    // 场景 A：Bot A 收到 AskUser -> 显示在 Bot A 页面
    sendWsFrame({
      type: 'askUser',
      sessionId: BOT_A.sessionId,
      requestId: 'ask-bot-a-1',
      agentName: BOT_A.name,
      items: [{ question: 'Bot A 请确认是否继续执行？', options: [{ label: '确认' }, { label: '取消' }] }],
    });

    await expect(page.locator('#ask-pending-bar')).toBeVisible();
    await expect(page.locator('#ask-pending-bar .ask-pending-row')).toHaveCount(1);
    await expect(page.locator('#pending-asks-indicator')).toBeVisible();
    await expect(page.locator('#pending-asks-indicator .pa-count')).toHaveText('1');
    await page.screenshot({ path: join(evidenceDir, 'desktop-askuser-bot-a.png') });

    // 切到 Bot B -> Bot A 的 AskUser 条幅和待答角标自动隐藏
    await page.click(`.bot-conv-row[data-session-id="${BOT_B.sessionId}"]`);
    await expect(page.locator('#ask-pending-bar')).toBeHidden();
    await expect(page.locator('#pending-asks-indicator')).toBeHidden();
    await page.screenshot({ path: join(evidenceDir, 'desktop-askuser-bot-b-isolated.png') });

    // 切回 Bot A -> 条幅准确恢复显示
    await page.click(`.bot-conv-row[data-session-id="${BOT_A.sessionId}"]`);
    await expect(page.locator('#ask-pending-bar')).toBeVisible();
    await expect(page.locator('#ask-pending-bar .ask-pending-row')).toHaveCount(1);
    await expect(page.locator('#pending-asks-indicator .pa-count')).toHaveText('1');

    // 场景 B：当前焦点在 Bot A，Bot A 收到一条回复不应计未读或弹通知
    sendWsFrame({ type: 'textDelta', sessionId: BOT_A.sessionId, delta: 'Bot A 当前窗口回复' });
    sendWsFrame({ type: 'done', sessionId: BOT_A.sessionId });
    await expect(page.locator(`.bot-conv-row[data-session-id="${BOT_A.sessionId}"] .fm-row-badge`)).toHaveCount(0);

    // 非当前焦点 Bot B 连续收到 3 条新消息（2 条回复 + 1 条 AskUser）
    sendWsFrame({ type: 'textDelta', sessionId: BOT_B.sessionId, delta: 'Bot B 第一条调研结论' });
    sendWsFrame({ type: 'done', sessionId: BOT_B.sessionId });
    sendWsFrame({ type: 'textDelta', sessionId: BOT_B.sessionId, delta: 'Bot B 第二条补充说明' });
    sendWsFrame({ type: 'done', sessionId: BOT_B.sessionId });
    sendWsFrame({
      type: 'askUser',
      sessionId: BOT_B.sessionId,
      requestId: 'ask-bot-b-1',
      agentName: BOT_B.name,
      items: [{ question: 'Bot B 需要你选择方案', options: [{ label: '方案1' }] }],
    });

    const botBRowBadge = page.locator(`.bot-conv-row[data-session-id="${BOT_B.sessionId}"] .fm-row-badge`);
    await expect(botBRowBadge).toBeVisible();
    await expect(botBRowBadge).toHaveText('3');
    const rowBg = await botBRowBadge.evaluate((el) => getComputedStyle(el).backgroundColor);
    expect(rowBg).toBe('rgb(7, 193, 96)');

    const msgTabBadge = page.locator('#messages-badge');
    await expect(msgTabBadge).toBeVisible();
    await expect(msgTabBadge).toHaveText('3');
    const tabBg = await msgTabBadge.evaluate((el) => getComputedStyle(el).backgroundColor);
    expect(tabBg).toBe('rgb(7, 193, 96)');

    // Cross-bot new messages must NOT leak a #notification-banner into Bot A's window
    await expect(page.locator('#notification-banner .notif-item')).toHaveCount(0);
    await page.screenshot({ path: join(evidenceDir, 'desktop-bot-unread-badge-3.png') });

    // 点击进入 Bot B -> 未读清零，总未读角标同步清零，且仅显示 Bot B 自己的 AskUser
    await page.click(`.bot-conv-row[data-session-id="${BOT_B.sessionId}"]`);
    await expect(botBRowBadge).toHaveCount(0);
    await expect(msgTabBadge).toBeHidden();
    await expect(page.locator('#ask-pending-bar .ask-pending-row')).toHaveCount(1);
    await expect(page.locator('#ask-pending-bar .ask-pending-row')).toHaveAttribute('data-request-id', 'ask-bot-b-1');
  });

  test('手机端：Bot 未读绿色角标同步消息行与底栏入口，进入后清零', async ({ page }) => {
    const { sendWsFrame } = await boot(page, { mobile: true });

    // 先进入 Bot A 聊天页
    await expect(page.locator(`.bot-conv-row[data-session-id="${BOT_A.sessionId}"]`)).toBeVisible();
    await page.click(`.bot-conv-row[data-session-id="${BOT_A.sessionId}"]`);

    // Bot B 在后台收到 3 条消息
    sendWsFrame({ type: 'textDelta', sessionId: BOT_B.sessionId, delta: '手机端消息 1' });
    sendWsFrame({ type: 'done', sessionId: BOT_B.sessionId });
    sendWsFrame({ type: 'textDelta', sessionId: BOT_B.sessionId, delta: '手机端消息 2' });
    sendWsFrame({ type: 'done', sessionId: BOT_B.sessionId });
    sendWsFrame({
      type: 'askUser',
      sessionId: BOT_B.sessionId,
      requestId: 'ask-bot-b-m1',
      agentName: BOT_B.name,
      items: [{ question: '手机端确认？', options: [{ label: '好' }] }],
    });

    // 返回手机端消息列表页
    const backBtn = page.locator('.bot-mobile-return-btn');
    if (await backBtn.isVisible()) await backBtn.click();

    const botBRowBadge = page.locator(`.bot-conv-row[data-session-id="${BOT_B.sessionId}"] .fm-row-badge`);
    await expect(botBRowBadge).toBeVisible();
    await expect(botBRowBadge).toHaveText('3');
    const rowBg = await botBRowBadge.evaluate((el) => getComputedStyle(el).backgroundColor);
    expect(rowBg).toBe('rgb(7, 193, 96)');

    const dockBadge = page.locator('.dock-key[data-dock="messages"] .dock-badge');
    await expect(dockBadge).toBeVisible();
    await expect(dockBadge).toHaveText('3');
    const dockBg = await dockBadge.evaluate((el) => getComputedStyle(el).backgroundColor);
    expect(dockBg).toBe('rgb(7, 193, 96)');

    await page.screenshot({ path: join(evidenceDir, 'mobile-bot-unread-badge-3.png') });

    // 点击进入 Bot B -> 未读清零
    await page.click(`.bot-conv-row[data-session-id="${BOT_B.sessionId}"]`);
    await expect(botBRowBadge).toHaveCount(0);
    await expect(dockBadge).toBeHidden();
  });
});
