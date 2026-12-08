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

const longBody = (idx) => `第 ${idx} 条未读消息：` + '这是一条足够长用于撑开气泡高度的测试正文内容。'.repeat(16);

function makeConvMessages() {
  const baseTs = Date.now() - 30 * 60_000;
  const msgs = [];
  for (let i = 1; i <= 10; i++) {
    msgs.push({
      id: String(100 + i),
      conversationId: 'c-dm',
      senderId: i <= 5 ? (i % 2 === 0 ? 'kai-1' : 'u-friend') : 'u-friend',
      kind: 'text',
      body: i <= 5 ? `历史消息 ${i}` : longBody(i - 5),
      createdAt: new Date(baseTs + i * 60_000).toISOString(),
    });
  }
  return msgs;
}

const CONV = {
  conversationId: 'c-dm',
  kind: 'dm',
  friend: { userId: 'u-friend', neblinkId: 'nb-friend', name: '林知夏', avatarUrl: null },
  lastMessage: { id: '110', senderId: 'u-friend', kind: 'text', body: longBody(5), createdAt: new Date().toISOString() },
  unreadCount: 5,
};

const GROUP_CONV = {
  conversationId: 'g-1',
  kind: 'group',
  groupId: 'g-1',
  title: '研发群',
  role: 'owner',
  memberCount: 3,
  lastMessageId: 210,
  createdAt: 0,
  unreadCount: 5,
  selfUserId: 'kai-1',
};

function makeGroupMessages() {
  const baseTs = Date.now() - 30 * 60_000;
  const msgs = [];
  for (let i = 1; i <= 10; i++) {
    msgs.push({
      id: String(200 + i),
      conversationId: 'g-1',
      senderId: i <= 5 ? (i % 2 === 0 ? 'kai-1' : 'u-friend') : 'u-friend',
      kind: 'text',
      body: i <= 5 ? `群历史 ${i}` : longBody(i - 5),
      createdAt: new Date(baseTs + i * 60_000).toISOString(),
    });
  }
  return msgs;
}

async function bootApp(page) {
  await page.setViewportSize({ width: 1280, height: 860 });
  const convMsgs = makeConvMessages();
  const groupMsgs = makeGroupMessages();
  const mockSeed = {
    self: { userId: 'kai-1', neblinkId: 'nb-kai', name: 'Kai', avatarUrl: '' },
    friends: [{ userId: 'u-friend', neblinkId: 'nb-friend', name: '林知夏', avatarUrl: '', since: Date.now() - 86400e3 }],
    incoming: [],
    outgoing: [],
    conversations: [CONV],
    messages: { [CONV.conversationId]: convMsgs, [GROUP_CONV.conversationId]: groupMsgs },
    groups: [GROUP_CONV],
    groupInvites: [],
    groupMembers: {
      'g-1': [
        { userId: 'kai-1', username: 'kai', display_name: 'Kai', avatar: null, role: 'owner', joinedAt: 0 },
        { userId: 'u-friend', username: 'lin', display_name: '林知夏', avatar: null, role: 'member', joinedAt: 0 },
      ],
    },
  };
  await page.addInitScript(({ seedJson }) => {
    localStorage.setItem('nebflow_token', 'test');
    localStorage.setItem('neblink_token', 'test');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('neblink_locale', 'zh-CN');
    localStorage.setItem('fm_api_mock', '1');
    localStorage.setItem('fm_api_mock_seed', seedJson);
    localStorage.setItem('fm_api_mock_delay', '0');
    localStorage.setItem('stand_sw', '0');
    localStorage.setItem('nebflow_theme', 'light');
  }, { seedJson: JSON.stringify(mockSeed) });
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
        if (msg.type === 'getConfig') {
          sendConfig();
        } else if (msg.type === 'getSessions' || msg.type === 'listSessions') {
          sendSessions();
        } else if (msg.type === 'getPendingAsks') {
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
    if (p === '/api/conversations') return route.fulfill({ json: { conversations: [CONV] } });
    if (p === '/api/friends') {
      return route.fulfill({ json: { friends: [{ userId: 'u-friend', neblinkId: 'nb-friend', name: '林知夏', avatarUrl: null }] } });
    }
    if (p === '/api/groups') return route.fulfill({ json: { groups: [], pendingInvites: [] } });
    if (p === `/api/conversations/${CONV.conversationId}/messages`) {
      return route.fulfill({ json: { messages: convMsgs, hasMore: false } });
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

test.describe('未读跳转胶囊：点一次直达最早未读顶部 + 手动滚到自动隐藏', () => {
  test('好友对话：进入停底部、点1次直达第1条未读顶部且胶囊立即退出未读态；手动滚到同样自动隐藏', async ({ page }) => {
    await bootApp(page);

    // 打开消息面板并进入含 5 条未读（超出视口高度）的好友对话
    await page.waitForSelector('#messages-btn', { state: 'visible', timeout: 15000 });
    await page.click('#messages-btn');
    await page.waitForSelector('#fm-conversations .fm-conv-row[data-conversation-id="c-dm"]', { timeout: 15000 });
    await page.click('#fm-conversations .fm-conv-row[data-conversation-id="c-dm"]');
    await page.waitForSelector('.fm-modal .fm-flow .fm-msg', { timeout: 15000 });
    await page.waitForTimeout(500);

    // 1. 刚进入时视口在底部，未读跳转胶囊可见且报 5 条未读
    const onOpen = await page.evaluate(() => {
      const flow = document.querySelector('.fm-modal .fm-flow');
      const pill = document.querySelector('.fm-modal > .scroll-new-pill[data-nf-unread-jump="conv"]');
      const distBottom = Math.round(flow.scrollHeight - flow.scrollTop - flow.clientHeight);
      return {
        distBottom,
        pillMissing: !pill,
        pillHidden: pill ? pill.classList.contains('hidden') : true,
        pillText: pill ? pill.textContent.trim() : '',
        pillUnread: pill ? pill.dataset.unread : '',
      };
    });
    expect(onOpen.distBottom).toBeLessThanOrEqual(40);
    expect(onOpen.pillMissing).toBe(false);
    expect(onOpen.pillHidden).toBe(false);
    expect(onOpen.pillUnread).toBe('5');
    expect(onOpen.pillText).toContain('5');

    // 2. 只点 1 次未读跳转胶囊 -> 立即滚到第 1 条（id=106）未读消息顶部且未读胶囊立即退出未读态
    const pillSel = '.fm-modal > .scroll-new-pill[data-nf-unread-jump="conv"]';
    await page.click(pillSel);
    await page.waitForTimeout(800);

    const afterOneClick = await page.evaluate(() => {
      const flow = document.querySelector('.fm-modal .fm-flow');
      const hdr = document.querySelector('.fm-modal .fm-header');
      const firstUnread = document.querySelector('.fm-modal .fm-msg[data-message-id="106"]');
      const pill = document.querySelector('.fm-modal > .scroll-new-pill[data-nf-unread-jump="conv"]');
      const fBox = flow.getBoundingClientRect();
      const rBox = firstUnread.getBoundingClientRect();
      const hBox = hdr ? hdr.getBoundingClientRect() : null;
      const safeTop = Math.max(
        fBox.top + (parseFloat(getComputedStyle(flow).paddingTop) || 0),
        hBox && hBox.bottom > fBox.top ? hBox.bottom : fBox.top,
      );
      return {
        rowTopRelativeToSafeTop: Math.round(rBox.top - safeTop),
        rowTopInFlow: Math.round(rBox.top - fBox.top),
        rowBottomInFlow: Math.round(rBox.bottom - fBox.top),
        flowHeight: Math.round(fBox.height),
        arrive: firstUnread.getAttribute('data-nf-arrive'),
        distBottom: Math.round(flow.scrollHeight - flow.scrollTop - flow.clientHeight),
        pillHidden: pill ? pill.classList.contains('hidden') : true,
        pillUnread: pill ? pill.dataset.unread : '',
        pillText: pill ? pill.textContent.trim() : '',
      };
    });

    // 第 1 条未读顶部落在安全可视区顶部附近（不压顶栏、不遮挡、也不落到 25% 处）
    expect(afterOneClick.rowTopRelativeToSafeTop).toBeGreaterThanOrEqual(-4);
    expect(afterOneClick.rowTopRelativeToSafeTop).toBeLessThanOrEqual(24);
    expect(afterOneClick.rowBottomInFlow).toBeLessThanOrEqual(afterOneClick.flowHeight);
    expect(afterOneClick.arrive).toBe('1');
    // 未读跳转胶囊已清空：不再显示「5 条未读」或「4 条未读」；若离底 >= 320px 只保留「回到底部」
    expect(Number(afterOneClick.pillUnread)).toBe(0);
    expect(afterOneClick.pillText).not.toContain('未读');

    // 3. 若当前显示「回到底部」，点它应直接回到最底部，绝不会一条一条往下跳
    if (!afterOneClick.pillHidden) {
      await page.click(pillSel);
      await page.waitForTimeout(800);
      const backBottom = await page.evaluate(() => {
        const flow = document.querySelector('.fm-modal .fm-flow');
        return Math.round(flow.scrollHeight - flow.scrollTop - flow.clientHeight);
      });
      expect(backBottom).toBeLessThanOrEqual(40);
    }

    // 4. 打开含 5 条未读的群聊 g-1，验证手动向上滚动到最早未读顶部时，胶囊同步自动隐藏
    await page.keyboard.press('Escape');
    await page.waitForTimeout(300);
    await page.click('#fm-conversations .fm-conv-row[data-conversation-id="g-1"]');
    await page.waitForSelector('.fm-modal .fm-flow .fm-msg', { timeout: 15000 });
    await page.waitForTimeout(500);

    const pillBeforeScroll = await page.evaluate(() => {
      const pill = document.querySelector('.fm-modal > .scroll-new-pill[data-nf-unread-jump="conv"]');
      return { hidden: pill ? pill.classList.contains('hidden') : true, unread: pill?.dataset.unread };
    });
    expect(pillBeforeScroll.hidden).toBe(false);
    expect(pillBeforeScroll.unread).toBe('5');

    // 模拟用户手动向上滚动直到第 1 条未读消息（id=206）顶部进入安全可视区
    await page.evaluate(() => {
      const flow = document.querySelector('.fm-modal .fm-flow');
      const firstUnread = document.querySelector('.fm-modal .fm-msg[data-message-id="206"]');
      flow.dispatchEvent(new WheelEvent('wheel', { deltaY: -300, bubbles: true }));
      const padTop = parseFloat(getComputedStyle(flow).paddingTop) || 12;
      const target = flow.scrollTop + (firstUnread.getBoundingClientRect().top - flow.getBoundingClientRect().top) - padTop;
      flow.scrollTop = Math.max(0, Math.round(target));
      flow.dispatchEvent(new Event('scroll'));
    });
    await page.waitForTimeout(300);

    const pillAfterManualScroll = await page.evaluate(() => {
      const pill = document.querySelector('.fm-modal > .scroll-new-pill[data-nf-unread-jump="conv"]');
      return {
        hidden: pill ? pill.classList.contains('hidden') : true,
        unread: pill ? pill.dataset.unread : '',
        text: pill ? pill.textContent.trim() : '',
      };
    });
    expect(Number(pillAfterManualScroll.unread)).toBe(0);
    expect(pillAfterManualScroll.text).not.toContain('未读');
  });

  test('主会话/Bot 窗口：离底收到 5 条消息后点 1 次直达最早未读顶部并退出未读态；手动滚到同样自动隐藏', async ({ page }) => {
    await bootApp(page);
    await page.waitForSelector('#chat .row', { timeout: 15000 });
    await page.waitForTimeout(500);

    // 离开底部并追加 5 条真实助手消息（总高超出视口）
    await page.evaluate(() => {
      const chat = document.querySelector('#chat');
      chat.dispatchEvent(new WheelEvent('wheel', { deltaY: -400, bubbles: true }));
      chat.scrollTop = Math.max(0, chat.scrollHeight - chat.clientHeight - 500);
      chat.dispatchEvent(new Event('scroll'));
    });
    await page.waitForTimeout(250);

    await page.evaluate(() => {
      const chat = document.querySelector('#chat');
      for (let i = 1; i <= 5; i++) {
        const row = document.createElement('div');
        row.className = 'row ai';
        row.dataset.testUnread = String(i);
        row.textContent = `Bot 未读消息 ${i}：` + '这是一条用于测试主窗未读跳转的长消息。'.repeat(16);
        chat.appendChild(row);
      }
    });
    await page.waitForTimeout(400);

    const pillSel = '#main > .scroll-new-pill[data-nf-unread-jump="main"]';
    const beforeClick = await page.evaluate((sel) => {
      const pill = document.querySelector(sel);
      return { hidden: pill ? pill.classList.contains('hidden') : true, unread: pill?.dataset.unread, text: pill?.textContent.trim() };
    }, pillSel);
    expect(beforeClick.hidden).toBe(false);
    expect(beforeClick.unread).toBe('5');

    // 只点 1 次 -> 滚到第 1 条未读顶部，且未读计数立即清零
    await page.click(pillSel);
    await page.waitForTimeout(800);

    const afterClick = await page.evaluate((sel) => {
      const chat = document.querySelector('#chat');
      const first = chat.querySelector('.row[data-test-unread="1"]');
      const pill = document.querySelector(sel);
      const cBox = chat.getBoundingClientRect();
      const rBox = first.getBoundingClientRect();
      const padTop = parseFloat(getComputedStyle(chat).paddingTop) || 12;
      const safeTop = cBox.top + Math.max(12, padTop);
      return {
        rowTopRelativeToSafeTop: Math.round(rBox.top - safeTop),
        arrive: first.getAttribute('data-nf-arrive'),
        unread: pill ? pill.dataset.unread : '',
        text: pill ? pill.textContent.trim() : '',
      };
    }, pillSel);

    expect(afterClick.rowTopRelativeToSafeTop).toBeGreaterThanOrEqual(-4);
    expect(afterClick.rowTopRelativeToSafeTop).toBeLessThanOrEqual(24);
    expect(afterClick.arrive).toBe('1');
    expect(Number(afterClick.unread)).toBe(0);
    expect(afterClick.text).not.toContain('未读');
  });
});
