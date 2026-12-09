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

const longBody = (idx) => `第 ${idx} 条长未读消息：` + '这是一段足够长用于撑开气泡高度超过有效可视区或被输入框遮挡的测试正文内容。'.repeat(42);

async function bootApp(page, { viewport, unreadCount = 0, msgs = [], botUnread = 0 } = {}) {
  await page.setViewportSize(viewport);
  const conv = {
    conversationId: 'c-dm',
    kind: 'dm',
    friend: { userId: 'u-friend', neblinkId: 'nb-friend', name: '林知夏', avatarUrl: null },
    lastMessage: msgs.length
      ? { id: msgs[msgs.length - 1].id, senderId: msgs[msgs.length - 1].senderId, kind: 'text', body: msgs[msgs.length - 1].body, createdAt: msgs[msgs.length - 1].createdAt }
      : null,
    unreadCount,
  };
  const mockSeed = {
    self: { userId: 'kai-1', neblinkId: 'nb-kai', name: 'Kai', avatarUrl: '' },
    friends: [{ userId: 'u-friend', neblinkId: 'nb-friend', name: '林知夏', avatarUrl: '', since: Date.now() - 86400e3 }],
    incoming: [],
    outgoing: [],
    conversations: [conv],
    messages: { [conv.conversationId]: msgs },
    groups: [],
    groupInvites: [],
    groupMembers: {},
  };
  await page.addInitScript(({ seedJson, isMobile }) => {
    localStorage.setItem('nebflow_token', 'test');
    localStorage.setItem('neblink_token', 'test');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('neblink_locale', 'zh-CN');
    localStorage.setItem('fm_api_mock', '1');
    localStorage.setItem('fm_api_mock_seed', seedJson);
    localStorage.setItem('fm_api_mock_delay', '0');
    localStorage.setItem('stand_sw', '0');
    localStorage.setItem('nebflow_theme', 'light');
    if (isMobile) localStorage.setItem('nebflow_mobile_force', '1');
    else localStorage.removeItem('nebflow_mobile_force');
  }, { seedJson: JSON.stringify(mockSeed), isMobile: viewport.width <= 480 });

  const bots = [{
    id: 'bot-default',
    name: 'Stand',
    intro: '默认助手',
    sessionId: 'bot-sess-bot-default',
    avatar: { color: '#10b981', pattern: [] },
    avatarUrl: null,
    isDefault: true,
    projectIds: [],
    plugins: [],
    unreadCount: botUnread,
    updatedAt: 1700000000000,
  }];
  const sessions = [{
    id: bots[0].sessionId,
    name: bots[0].name,
    sessionKind: 'bot',
    createdAt: 1700000000000,
    updatedAt: 1700000000000,
    lastMessageAt: 1700000000000,
    lastPreview: '你好',
  }];

  await page.routeWebSocket(/\/ws/, (ws) => {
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
        } else if (msg.type === 'getHistory' || msg.type === 'subscribeSession') {
          const hist = [];
          for (let i = 1; i <= 14; i++) {
            hist.push({ type: 'user', text: `历史提问 ${i}`, timestamp: 1700000000000 + i * 2000 });
            hist.push({ type: 'assistant', text: `历史回答 ${i}：` + '占位正文。'.repeat(12), timestamp: 1700000000000 + i * 2000 + 1000 });
          }
          ws.send(JSON.stringify({ type: 'historyPage', sessionId: msg.sessionId, messages: hist, total: hist.length, offset: 0, hasMore: false }));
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
      return route.fulfill({ json: { messages: msgs, hasMore: false } });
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
  await page.waitForSelector('#chat', { timeout: 15000 });
  await page.waitForTimeout(400);
}

async function openDmConversation(page, isMobile) {
  if (isMobile) {
    await page.evaluate(() => {
      const dock = document.querySelector('#mobile-dock .dock-key[data-dock="messages"]');
      if (dock) dock.click();
    });
  } else {
    await page.waitForSelector('#messages-btn', { state: 'visible', timeout: 15000 });
    await page.click('#messages-btn');
  }
  await page.waitForSelector('#fm-conversations .fm-conv-row[data-conversation-id="c-dm"]', { state: 'visible', timeout: 15000 });
  await page.click('#fm-conversations .fm-conv-row[data-conversation-id="c-dm"]');
  await page.waitForSelector('.fm-modal .fm-flow .fm-msg', { timeout: 15000 });
  await page.waitForTimeout(450);
}

async function openMainChat(page, isMobile) {
  await page.waitForSelector('#chat .row', { timeout: 15000 });
  if (isMobile) {
    // 手机层默认落在 messages 页，点返回或切回会话流让 #chat 处于最前可交互层
    await page.evaluate(() => {
      const pages = document.getElementById('mobile-pages');
      if (pages) pages.style.display = 'none';
      const dock = document.getElementById('mobile-dock');
      if (dock) dock.style.display = 'none';
    });
  }
  await page.waitForTimeout(450);
}

const VIEWPORTS = [
  { name: '桌面端', width: 1280, height: 860, isMobile: false },
  { name: '手机端', width: 390, height: 844, isMobile: true },
];

for (const vp of VIEWPORTS) {
  test.describe(`新消息可视区完整性判定 (${vp.name})`, () => {
    test('1) 多条短未读消息全部完整落在有效可视区内 → 不跳转、不显示跳转按钮', async ({ page }) => {
      const baseTs = Date.now() - 10 * 60_000;
      const msgs = [
        { id: '101', conversationId: 'c-dm', senderId: 'kai-1', kind: 'text', body: '在吗？', createdAt: new Date(baseTs + 1000).toISOString() },
        { id: '102', conversationId: 'c-dm', senderId: 'u-friend', kind: 'text', body: '在的', createdAt: new Date(baseTs + 2000).toISOString() },
        { id: '103', conversationId: 'c-dm', senderId: 'u-friend', kind: 'text', body: '刚看到消息', createdAt: new Date(baseTs + 3000).toISOString() },
        { id: '104', conversationId: 'c-dm', senderId: 'u-friend', kind: 'text', body: '马上处理', createdAt: new Date(baseTs + 4000).toISOString() },
      ];
      await bootApp(page, { viewport: vp, unreadCount: 3, msgs });
      await openDmConversation(page, vp.isMobile);

      const state = await page.evaluate(() => {
        const pill = document.querySelector('.fm-modal > .scroll-new-pill[data-nf-unread-jump="conv"]');
        return {
          hidden: pill ? pill.classList.contains('hidden') : true,
          unread: pill ? pill.dataset.unread : '0',
          text: pill ? pill.textContent.trim() : '',
        };
      });
      expect(state.hidden).toBe(true);
      expect(Number(state.unread || 0)).toBe(0);
      expect(state.text).not.toContain('未读');
    });

    test('2) 单条长未读消息（仅 1 条）超出有效可视区 → 触发显示跳转按钮并可直达顶部', async ({ page }) => {
      const baseTs = Date.now() - 10 * 60_000;
      const msgs = [
        { id: '201', conversationId: 'c-dm', senderId: 'kai-1', kind: 'text', body: '发一下详细说明', createdAt: new Date(baseTs + 1000).toISOString() },
        { id: '202', conversationId: 'c-dm', senderId: 'u-friend', kind: 'text', body: longBody(1), createdAt: new Date(baseTs + 2000).toISOString() },
      ];
      await bootApp(page, { viewport: vp, unreadCount: 1, msgs });
      await openDmConversation(page, vp.isMobile);

      const pillSel = '.fm-modal > .scroll-new-pill[data-nf-unread-jump="conv"]';
      const beforeClick = await page.evaluate((sel) => {
        const pill = document.querySelector(sel);
        return {
          hidden: pill ? pill.classList.contains('hidden') : true,
          unread: pill ? pill.dataset.unread : '',
          text: pill ? pill.textContent.trim() : '',
        };
      }, pillSel);
      expect(beforeClick.hidden).toBe(false);
      expect(beforeClick.unread).toBe('1');
      expect(beforeClick.text).toContain('1');

      await page.click(pillSel);
      await page.waitForTimeout(950);

      const afterClick = await page.evaluate((sel) => {
        const flow = document.querySelector('.fm-modal .fm-flow');
        const hdr = document.querySelector('.fm-modal .fm-header');
        const row = document.querySelector('.fm-modal .fm-msg[data-message-id="202"]');
        const pill = document.querySelector(sel);
        const fBox = flow.getBoundingClientRect();
        const rBox = row.getBoundingClientRect();
        const hBox = hdr ? hdr.getBoundingClientRect() : null;
        const safeTop = Math.max(
          fBox.top + (parseFloat(getComputedStyle(flow).paddingTop) || 0),
          hBox && hBox.bottom > fBox.top ? hBox.bottom : fBox.top,
        );
        return {
          rowTopRelativeToSafeTop: Math.round(rBox.top - safeTop),
          arrive: row.getAttribute('data-nf-arrive'),
          unread: pill ? pill.dataset.unread : '',
          text: pill ? pill.textContent.trim() : '',
        };
      }, pillSel);
      expect(afterClick.rowTopRelativeToSafeTop).toBeGreaterThanOrEqual(-4);
      expect(afterClick.rowTopRelativeToSafeTop).toBeLessThanOrEqual(24);
      expect(afterClick.arrive).toBe('1');
      expect(Number(afterClick.unread)).toBe(0);
    });

    test('3) 用户向上回看历史，主会话收到 1 条短新消息在视口下方不可见 → 触发显示跳转按钮并直达；流式增高/resize 同步', async ({ page }) => {
      await bootApp(page, { viewport: vp });
      await openMainChat(page, vp.isMobile);

      // 向上回看历史（离开底部）
      await page.evaluate(() => {
        const chat = document.querySelector('#chat');
        chat.dispatchEvent(new WheelEvent('wheel', { deltaY: -400, bubbles: true }));
        chat.scrollTop = Math.max(0, chat.scrollHeight - chat.clientHeight - 450);
        chat.dispatchEvent(new Event('scroll'));
      });
      await page.waitForTimeout(250);

      // 仅到达 1 条短新消息（在视口下方不可见）
      await page.evaluate(() => {
        const chat = document.querySelector('#chat');
        const row = document.createElement('div');
        row.className = 'row ai';
        row.dataset.testSingleShort = '1';
        row.textContent = '只有 1 条短消息，但用户在上面看历史。';
        chat.appendChild(row);
      });
      await page.waitForTimeout(350);

      const pillSel = '#main > .scroll-new-pill[data-nf-unread-jump="main"]';
      const state1 = await page.evaluate((sel) => {
        const pill = document.querySelector(sel);
        return {
          hidden: pill ? pill.classList.contains('hidden') : true,
          unread: pill ? pill.dataset.unread : '',
          text: pill ? pill.textContent.trim() : '',
        };
      }, pillSel);
      expect(state1.hidden).toBe(false);
      expect(state1.unread).toBe('1');
      expect(state1.text).toContain('1');

      // 点击直达该条新消息
      await page.click(pillSel);
      await page.waitForTimeout(950);
      const arrived = await page.evaluate(() => {
        const row = document.querySelector('#chat .row[data-test-single-short="1"]');
        return row ? row.getAttribute('data-nf-arrive') : null;
      });
      expect(arrived).toBe('1');
    });

    test('4) 有效可视区扣除顶部悬浮区与底部输入框遮挡，且流式增高溢出时自动弹出跳转按钮', async ({ page }) => {
      await bootApp(page, { viewport: vp });
      await openMainChat(page, vp.isMobile);

      // 模拟：将当前视口滚动到最后一条消息刚好露出、未被 #input-area 遮挡的位置，
      // 然后通过流式追加内容使其底部超出 #input-area 顶缘（被输入框遮挡）。
      const res = await page.evaluate(async () => {
        const chat = document.querySelector('#chat');
        const inputArea = document.querySelector('#input-area');
        // 清理测试环境：先让最后一条消息短且完全可见
        const row = document.createElement('div');
        row.className = 'row ai';
        row.dataset.testStream = '1';
        row.textContent = '流式开始：第一行';
        chat.appendChild(row);

        // 先轻微离底（>= 200px 以进入未读记录，但通过 paddingBottom 让最后一条刚好在 #input-area 上方完整可见）
        chat.style.paddingBottom = '360px';
        chat.scrollTop = Math.max(0, chat.scrollHeight - chat.clientHeight - 240);
        chat.dispatchEvent(new Event('scroll'));

        await new Promise((r) => setTimeout(r, 150));

        // 再追加一条短消息，此时它完全在 [safeTop, inputArea.top] 内
        const row2 = document.createElement('div');
        row2.className = 'row ai';
        row2.dataset.testStream = '2';
        row2.textContent = '短消息初始完整可见';
        chat.appendChild(row2);

        await new Promise((r) => setTimeout(r, 200));
        const pill = document.querySelector('#main > .scroll-new-pill[data-nf-unread-jump="main"]');
        const beforeGrow = {
          hidden: pill ? pill.classList.contains('hidden') : true,
          unread: pill ? pill.dataset.unread : '',
          row2Bottom: Math.round(row2.getBoundingClientRect().bottom),
          inputTop: inputArea ? Math.round(inputArea.getBoundingClientRect().top) : 0,
          bottomDist: Math.round(chat.scrollHeight - chat.scrollTop - chat.clientHeight),
        };

        // 流式输出使 row2 高度增长，底部超出 #input-area 顶缘（被输入框遮挡）
        row2.textContent = '流式输出不断增长：' + '撑高高度直到被底部输入框遮挡。'.repeat(28);
        await new Promise((r) => setTimeout(r, 250));

        const afterGrow = {
          hidden: pill ? pill.classList.contains('hidden') : true,
          unread: pill ? pill.dataset.unread : '',
          row2Top: Math.round(row2.getBoundingClientRect().top),
          row2Bottom: Math.round(row2.getBoundingClientRect().bottom),
          chatBottom: Math.round(chat.getBoundingClientRect().bottom),
          inputTop: inputArea ? Math.round(inputArea.getBoundingClientRect().top) : 0,
          bottomDist: Math.round(chat.scrollHeight - chat.scrollTop - chat.clientHeight),
        };
        return { beforeGrow, afterGrow };
      });

      expect(res.beforeGrow.row2Bottom).toBeLessThanOrEqual(res.beforeGrow.inputTop + 2);
      expect(res.beforeGrow.hidden).toBe(true);
      expect(res.afterGrow.row2Bottom).toBeGreaterThan(res.afterGrow.inputTop + 2);
      expect(res.afterGrow.hidden).toBe(false);
      expect(Number(res.afterGrow.unread)).toBeGreaterThanOrEqual(1);
    });
  });
}
