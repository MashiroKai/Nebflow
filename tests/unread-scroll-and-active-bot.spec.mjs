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

async function bootApp(page, { viewport, initialBotUnreadCounts = null } = {}) {
  await page.setViewportSize(viewport);
  const conv = {
    conversationId: 'c-dm',
    kind: 'dm',
    friend: { userId: 'u-friend', neblinkId: 'nb-friend', name: '林知夏', avatarUrl: null },
    lastMessage: { id: 'm-1', senderId: 'u-friend', kind: 'text', body: '在吗', createdAt: new Date(Date.now() - 60000).toISOString() },
    unreadCount: 0,
  };
  const mockSeed = {
    self: { userId: 'kai-1', neblinkId: 'nb-kai', name: 'Kai', avatarUrl: '' },
    friends: [{ userId: 'u-friend', neblinkId: 'nb-friend', name: '林知夏', avatarUrl: '', since: Date.now() - 86400e3 }],
    incoming: [],
    outgoing: [],
    conversations: [conv],
    messages: {
      [conv.conversationId]: [
        { id: 'm-1', conversationId: 'c-dm', senderId: 'u-friend', kind: 'text', body: '在吗', createdAt: new Date(Date.now() - 60000).toISOString() },
      ],
    },
    groups: [],
    groupInvites: [],
    groupMembers: {},
  };

  await page.addInitScript(({ seedJson, isMobile, initialCounts }) => {
    localStorage.setItem('nebflow_token', 'test');
    localStorage.setItem('neblink_token', 'test');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('neblink_locale', 'zh-CN');
    localStorage.setItem('fm_api_mock', '1');
    localStorage.setItem('fm_api_mock_seed', seedJson);
    localStorage.setItem('fm_api_mock_delay', '0');
    localStorage.setItem('stand_sw', '0');
    localStorage.setItem('nebflow_theme', 'light');
    if (initialCounts) {
      localStorage.setItem('session_unread_counts', JSON.stringify(initialCounts));
    } else {
      localStorage.removeItem('session_unread_counts');
    }
    if (isMobile) localStorage.setItem('nebflow_mobile_force', '1');
    else localStorage.removeItem('nebflow_mobile_force');
  }, { seedJson: JSON.stringify(mockSeed), isMobile: viewport.width <= 480, initialCounts: initialBotUnreadCounts });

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
    {
      id: 'bot-b',
      name: 'Bot Beta',
      intro: '副助手',
      sessionId: 'bot-sess-bot-b',
      avatar: { color: '#3b82f6', pattern: [] },
      avatarUrl: null,
      isDefault: false,
      projectIds: [],
      plugins: [],
      updatedAt: 1700000000000,
    },
  ];
  const sessions = bots.map((b) => ({
    id: b.sessionId,
    name: b.name,
    sessionKind: 'bot',
    botId: b.id,
    createdAt: 1700000000000,
    updatedAt: 1700000000000,
    lastMessageAt: 1700000000000,
    lastPreview: '你好',
  }));

  let activeWs = null;
  const olderRequests = [];

  await page.routeWebSocket(/\/ws/, (ws) => {
    activeWs = ws;
    const sendConfig = () => ws.send(JSON.stringify({
      type: 'configData', config: '{"features":{"friends":true}}', configured: true, onboarding: 'done', models: [], defaults: {},
    }));
    const sendSessions = () => ws.send(JSON.stringify({
      type: 'sessionList', activeId: bots[0].sessionId, sessions, folders: [],
    }));
    ws.onMessage((raw) => {
      try {
        const msg = JSON.parse(String(raw));
        if (msg.type === 'getConfig') sendConfig();
        else if (msg.type === 'getSessions' || msg.type === 'listSessions') sendSessions();
        else if (msg.type === 'getPendingAsks') {
          ws.send(JSON.stringify({ type: 'pendingAsksSnapshot', asks: [], covers: ['askUser', 'askPermission'] }));
        } else if ((msg.type === 'getHistory' || msg.type === 'subscribeSession') && typeof msg.beforeIndex !== 'number') {
          const hist = [];
          for (let i = 21; i <= 40; i++) {
            hist.push({ type: 'user', text: `最新提问 ${i}`, timestamp: 1700000000000 + i * 2000 });
            hist.push({ type: 'assistant', text: `最新回答 ${i}：` + '这是一段用于撑开滚动区高度的回复正文。'.repeat(6), timestamp: 1700000000000 + i * 2000 + 1000 });
          }
          ws.send(JSON.stringify({
            type: 'historyPage',
            sessionId: msg.sessionId,
            messages: hist,
            total: 40,
            offset: 20,
            hasMore: true,
          }));
        } else if (msg.type === 'getHistory' && typeof msg.beforeIndex === 'number') {
          olderRequests.push(msg);
          const older = [];
          for (let i = 1; i <= 10; i++) {
            older.push({ type: 'user', text: `更早提问 ${i}`, timestamp: 1700000000000 + i * 2000 });
            older.push({ type: 'assistant', text: `更早回答 ${i}：` + '更早的历史内容。'.repeat(5), timestamp: 1700000000000 + i * 2000 + 1000 });
          }
          ws.send(JSON.stringify({
            type: 'historyPage',
            sessionId: msg.sessionId,
            messages: older,
            total: 40,
            offset: 0,
            hasMore: false,
          }));
        }
      } catch (_) {}
    });
    ws.send(JSON.stringify({ type: 'serverConfig', version: 'test', thinkMode: 'medium', thinking: 'medium' }));
    sendConfig();
    sendSessions();
  });

  await page.route('**/*', async (route) => {
    const url = new URL(route.request().url());
    const p = decodeURIComponent(url.pathname);
    if (p === '/api/neblink/status') {
      return route.fulfill({
        json: { loggedIn: true, userId: 'kai-1', device: { id: 'dev-1', displayName: 'Kai' }, peers: [] },
      });
    }
    if (p === '/api/bots') return route.fulfill({ json: { bots } });
    if (p === '/api/sessions') return route.fulfill({ json: { sessions } });
    if (p === '/api/conversations') return route.fulfill({ json: { conversations: [conv] } });
    if (p === '/api/friends') {
      return route.fulfill({ json: { friends: [{ userId: 'u-friend', neblinkId: 'nb-friend', name: '林知夏', avatarUrl: null }] } });
    }
    if (p === '/api/groups') return route.fulfill({ json: { groups: [], pendingInvites: [] } });
    if (p === `/api/conversations/${conv.conversationId}/messages`) {
      return route.fulfill({ json: { messages: mockSeed.messages[conv.conversationId], hasMore: false } });
    }
    if (p.startsWith('/api/')) return route.fulfill({ json: {} });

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
  await page.waitForSelector('#chat .row', { timeout: 15000 });
  await page.waitForTimeout(400);

  return {
    sendWs(payload) {
      if (!activeWs) throw new Error('WebSocket not connected');
      activeWs.send(JSON.stringify(payload));
    },
    getOlderRequests: () => olderRequests,
    bots,
    sessions,
  };
}

async function openMessagesPanel(page, isMobile) {
  if (isMobile) {
    await page.evaluate(() => {
      const dock = document.querySelector('#mobile-dock .dock-key[data-dock="messages"]');
      if (dock) dock.click();
    });
  } else {
    await page.waitForSelector('#messages-btn', { state: 'visible', timeout: 15000 });
    const panelVisible = await page.evaluate(() => {
      const p = document.getElementById('panel-messages');
      return !!(p && p.offsetParent !== null);
    });
    if (!panelVisible) await page.click('#messages-btn');
  }
  await page.waitForSelector('#fm-conversations .bot-conv-row', { state: 'visible', timeout: 15000 });
}

async function focusBotChat(page, isMobile, sessionId = 'bot-sess-bot-a') {
  if (isMobile) {
    await openMessagesPanel(page, true);
    await page.click(`#fm-conversations .bot-conv-row[data-session-id="${sessionId}"]`);
    await page.waitForTimeout(300);
  }
}

async function getBotBadgeCount(page, sessionId) {
  return page.evaluate((sid) => {
    const row = document.querySelector(`#fm-conversations .bot-conv-row[data-session-id="${sid}"]`);
    const badge = row ? row.querySelector('.fm-row-badge') : null;
    return badge ? badge.textContent.trim() : '0';
  }, sessionId);
}

const VIEWPORTS = [
  { name: '桌面端', width: 1280, height: 860, isMobile: false },
  { name: '手机端', width: 390, height: 844, isMobile: true },
];

for (const vp of VIEWPORTS) {
  test.describe(`未读计数修复回归 (${vp.name})`, () => {
    test('1) 上滑浏览历史并触发加载更早历史分页 → 未读数保持 0，不刷出虚假未读', async ({ page }) => {
      const env = await bootApp(page, { viewport: vp });
      await focusBotChat(page, vp.isMobile, 'bot-sess-bot-a');

      // 连续上滑至顶部触发更早历史分页加载
      await page.evaluate(() => {
        const chat = document.querySelector('#chat');
        chat.dispatchEvent(new WheelEvent('wheel', { deltaY: -400, bubbles: true }));
        chat.scrollTop = 20;
        chat.dispatchEvent(new Event('scroll'));
      });
      await page.waitForTimeout(500);

      // 确认确实加载了更早历史分页（.history-page 已挂载）
      const historyLoaded = await page.evaluate(() => {
        const pages = document.querySelectorAll('#chat .history-page');
        return { pageCount: pages.length };
      });
      expect(historyLoaded.pageCount).toBeGreaterThanOrEqual(1);
      expect(env.getOlderRequests().length).toBeGreaterThanOrEqual(1);

      // 触发底部已有已读气泡的子树变更（如展开/文本更新），验证不会把底部已读消息反推成未读
      await page.evaluate(() => {
        const rows = document.querySelectorAll('#chat > .row.ai');
        const last = rows[rows.length - 1];
        if (last) {
          const span = document.createElement('span');
          span.className = 'test-subtree-update';
          span.textContent = 'updated';
          last.appendChild(span);
        }
      });
      await page.waitForTimeout(300);

      const pillState = await page.evaluate(() => {
        const pill = document.querySelector('#main > .scroll-new-pill[data-nf-unread-jump="main"]');
        return {
          unread: pill ? Number(pill.dataset.unread || 0) : 0,
          text: pill ? pill.textContent.trim() : '',
        };
      });
      expect(pillState.unread).toBe(0);
      expect(pillState.text).not.toContain('未读');
    });

    test('2) 画面停留在某 Bot 对话框内，收到新消息且触发 sessionList 刷新 → 角标保持 0，切走不回弹', async ({ page }) => {
      // 模拟冷启动时 localStorage 残留该激活 Bot 的旧未读计数
      const env = await bootApp(page, {
        viewport: vp,
        initialBotUnreadCounts: { 'bot-sess-bot-a': 3 },
      });
      await focusBotChat(page, vp.isMobile, 'bot-sess-bot-a');

      // 正在 Bot Alpha 对话框内，Bot Alpha 收到新消息 + sessionList 刷新
      env.sendWs({ type: 'textDelta', sessionId: 'bot-sess-bot-a', text: '正在查看时的实时新回复' });
      env.sendWs({ type: 'done', sessionId: 'bot-sess-bot-a' });
      env.sendWs({ type: 'sessionList', activeId: 'bot-sess-bot-a', sessions: env.sessions, folders: [] });
      await page.waitForTimeout(350);

      if (!vp.isMobile) {
        await openMessagesPanel(page, false);
        expect(await getBotBadgeCount(page, 'bot-sess-bot-a')).toBe('0');
      }

      // 切换到其他会话（Bot Beta），确认 Bot Alpha 不会回弹为未读
      await openMessagesPanel(page, vp.isMobile);
      expect(await getBotBadgeCount(page, 'bot-sess-bot-a')).toBe('0');

      await page.click('#fm-conversations .bot-conv-row[data-session-id="bot-sess-bot-b"]');
      await page.waitForTimeout(300);
      if (vp.isMobile) await openMessagesPanel(page, true);
      expect(await getBotBadgeCount(page, 'bot-sess-bot-a')).toBe('0');
    });

    test('3) 在别的会话时非当前 Bot 收到新消息 → 正常显示未读计数，点进该 Bot 后立刻清零', async ({ page }) => {
      const env = await bootApp(page, { viewport: vp });
      await focusBotChat(page, vp.isMobile, 'bot-sess-bot-a');

      // 切到好友会话（此时 Bot Beta 和 Bot Alpha 都不是当前可见焦点）
      await openMessagesPanel(page, vp.isMobile);
      await page.click('#fm-conversations .fm-conv-row[data-conversation-id="c-dm"]');
      await page.waitForSelector('.fm-modal .fm-flow .fm-msg', { timeout: 15000 });

      // Bot Beta 收到 2 条新消息
      env.sendWs({ type: 'textDelta', sessionId: 'bot-sess-bot-b', text: 'Beta 消息 1' });
      env.sendWs({ type: 'done', sessionId: 'bot-sess-bot-b' });
      env.sendWs({ type: 'textDelta', sessionId: 'bot-sess-bot-b', text: 'Beta 消息 2' });
      env.sendWs({ type: 'done', sessionId: 'bot-sess-bot-b' });
      await page.waitForTimeout(300);

      // 桌面端关闭好友窗口回到 Bot Alpha 时，Bot Alpha 应自动清零；Bot Beta 仍为 2
      if (!vp.isMobile) {
        await page.keyboard.press('Escape');
        await page.waitForTimeout(250);
        await openMessagesPanel(page, false);
        expect(await getBotBadgeCount(page, 'bot-sess-bot-a')).toBe('0');
      } else {
        await openMessagesPanel(page, true);
      }
      expect(await getBotBadgeCount(page, 'bot-sess-bot-b')).toBe('2');

      // 点进 Bot Beta → 未读立刻清零
      await page.click('#fm-conversations .bot-conv-row[data-session-id="bot-sess-bot-b"]');
      await page.waitForTimeout(300);
      if (vp.isMobile) await openMessagesPanel(page, true);
      expect(await getBotBadgeCount(page, 'bot-sess-bot-b')).toBe('0');
    });
  });
}
