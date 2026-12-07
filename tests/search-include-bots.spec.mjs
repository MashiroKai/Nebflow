// search-include-bots.spec.mjs — 消息搜索与联系人搜索全面纳入 Bot（桌面端 + 手机端，浅/深色）
import { test, expect } from '@playwright/test';
import { readFileSync, mkdirSync, existsSync } from 'node:fs';
import { join, dirname, extname } from 'node:path';
import { fileURLToPath } from 'node:url';
import { dockTo } from './_mobile-dock-nav.mjs';

const HERE = dirname(fileURLToPath(import.meta.url));
const WEB = join(HERE, '..', 'src', 'main', 'resources', 'web');
const EVID = join(HERE, '..', '.stand', 'tmp', 'feat-search-include-bots-20261207', 'evidence');
const MIME = {
  '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css',
  '.svg': 'image/svg+xml', '.png': 'image/png', '.ico': 'image/x-icon',
  '.json': 'application/json', '.woff2': 'font/woff2', '.woff': 'font/woff',
  '.ttf': 'font/ttf',
};

const SID = 'sib-main-session';

const BOTS = [
  {
    id: 'bot-ops',
    name: '运维巡检 Bot',
    intro: '负责每日服务健康检查与告警分析',
    plugins: ['shell'],
    modelRef: 'anthropic/claude-sonnet-4',
    sessionId: 'bot-sess-bot-ops',
    projectIds: ['apollo-gateway'],
    createdAt: 1700000000000,
    updatedAt: 1700000100000,
  },
  {
    id: 'bot-mail',
    name: '邮件小助手',
    intro: '自动整理重要往来邮件与待办',
    plugins: [],
    modelRef: null,
    sessionId: 'bot-sess-bot-mail',
    projectIds: ['hermes-inbox'],
    createdAt: 1700000000000,
    updatedAt: 1700000100000,
  },
];

const BOT_HISTORIES = {
  'bot-sess-bot-ops': [
    { type: 'user', text: '帮我查一下今天的巡检报告', timestamp: 1700000200000 },
    { type: 'ai', text: '巡检报告已完成：apollo-gateway 全部节点健康。', timestamp: 1700000205000 },
  ],
  'bot-sess-bot-mail': [
    { type: 'user', text: '总结一下昨天的邮件', timestamp: 1700000300000 },
    { type: 'ai', text: '昨天共收到 3 封与前端搜索相关的邮件。', timestamp: 1700000305000 },
  ],
};

async function bootApp(page, { mobile = false, theme = 'light' } = {}) {
  const origin = mobile ? 'http://localhost:8385/' : 'http://localhost:8384/';
  await page.addInitScript(({ themeMode }) => {
    const NOW = Date.now();
    localStorage.setItem('nebflow_token', 'e2e-token');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('nebflow_theme', themeMode);
    Object.defineProperty(navigator.serviceWorker, 'register', { value: () => Promise.resolve(), configurable: true });
    localStorage.setItem('fm_api_mock', '1');
    const friends = [
      { userId: 'u-p', neblinkId: 'pagfriend', name: '分页君', avatarUrl: '', since: NOW - 86400e3 },
    ];
    const conversations = [
      {
        conversationId: 'c-p',
        friend: { userId: 'u-p', neblinkId: 'pagfriend', name: '分页君', avatarUrl: '' },
        lastMessage: { id: 220, senderId: 'u-p', kind: 'text', body: '巡检结果我也看过了', createdAt: NOW - 60e3 },
        unreadCount: 0,
      },
    ];
    const messages = {
      'c-p': [
        { id: 220, senderId: 'u-p', kind: 'text', body: '巡检结果我也看过了', createdAt: NOW - 60e3 },
      ],
    };
    localStorage.setItem('fm_api_mock_seed', JSON.stringify({
      self: { userId: 'me', neblinkId: 'me_nl', name: 'Me' },
      loggedIn: true,
      friends,
      conversations,
      messages,
      incoming: [],
      outgoing: [],
    }));
  }, { themeMode: theme });

  await page.addInitScript(({ sid, bots, botHistories }) => {
    const NativeWS = window.WebSocket;
    class MockWS extends EventTarget {
      constructor(url) {
        super();
        this.url = url;
        this.readyState = 1;
        this._listeners = new Map();
        setTimeout(() => {
          this._emit('open', {});
          this._emit('message', {
            data: JSON.stringify({
              type: 'configData',
              config: { features: { friends: true, bot: true } },
            }),
          });
          this._emit('message', {
            data: JSON.stringify({
              type: 'sessions',
              sessions: [
                { id: sid, name: '主会话', updatedAt: Date.now() },
                ...bots.map((b) => ({
                  id: b.sessionId,
                  botId: b.id,
                  name: b.name,
                  sessionKind: 'bot',
                  lastMessageAt: Date.now() - 30e3,
                  lastPreview: (botHistories[b.sessionId]?.slice(-1)[0]?.text) || b.intro,
                })),
              ],
              activeSessionId: sid,
            }),
          });
        }, 10);
      }
      _emit(type, ev) {
        const event = new MessageEvent(type, ev);
        this.dispatchEvent(event);
        const fn = this['on' + type];
        if (typeof fn === 'function') fn.call(this, event);
      }
      send(raw) {
        let msg;
        try { msg = JSON.parse(raw); } catch { return; }
        if (msg.type === 'getSessions') {
          this._emit('message', {
            data: JSON.stringify({
              type: 'sessions',
              sessions: [{ id: sid, name: '主会话', updatedAt: Date.now() }],
              activeSessionId: sid,
            }),
          });
        } else if (msg.type === 'getHistory') {
          const hist = botHistories[msg.sessionId] || [];
          setTimeout(() => {
            this._emit('message', {
              data: JSON.stringify({
                type: 'historyPage',
                sessionId: msg.sessionId,
                messages: hist,
                total: hist.length,
                offset: 0,
                hasMore: false,
              }),
            });
          }, 15);
        }
      }
      close() { this.readyState = 3; }
    }
    MockWS.CONNECTING = 0; MockWS.OPEN = 1; MockWS.CLOSING = 2; MockWS.CLOSED = 3;
    window.WebSocket = /** @type {any} */ (MockWS);
  }, { sid: SID, bots: BOTS, botHistories: BOT_HISTORIES });

  await page.route('**/*', (route) => {
    const req = route.request();
    const u = new URL(req.url());
    if (u.origin + '/' !== origin) return route.abort();
    const p = u.pathname;
    if (p === '/api/neblink/status') {
      return route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({
          loggedIn: true,
          device: { id: 'd1', name: '本机', platform: 'windows', userDescription: '', avatarUrl: '', email: 'me@example.com', displayName: 'Me' },
          peers: [],
        }),
      });
    }
    if (p === '/api/bots') {
      return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ bots: BOTS }) });
    }
    const histMatch = p.match(/^\/api\/sessions\/([^/]+)\/history$/);
    if (histMatch) {
      const sid = decodeURIComponent(histMatch[1]);
      const msgs = BOT_HISTORIES[sid];
      if (!msgs) return route.fulfill({ status: 404, contentType: 'application/json', body: '{"error":"not found"}' });
      return route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ messages: msgs, total: msgs.length, sessionId: sid, latestApplied: true, offset: 0, limit: 200, hasMore: false }),
      });
    }
    if (p.startsWith('/api/')) {
      return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
    }
    const rel = p === '/' ? 'index.html' : p.slice(1);
    const full = join(WEB, rel);
    if (!existsSync(full)) return route.fulfill({ status: 404, body: 'not found' });
    return route.fulfill({
      status: 200,
      contentType: MIME[extname(full)] || 'application/octet-stream',
      body: readFileSync(full),
    });
  });

  await page.goto(origin, { waitUntil: 'domcontentloaded' });
  await page.evaluate((tMode) => {
    document.documentElement.dataset.theme = tMode;
  }, theme);
  await page.waitForSelector('#chat', { timeout: 10000 });
}

function shotPath(name) {
  mkdirSync(EVID, { recursive: true });
  return join(EVID, name);
}

for (const theme of ['light', 'dark']) {
  test(`desktop: message & contacts search include bots (${theme})`, async ({ browser }) => {
    const ctx = await browser.newContext({ viewport: { width: 1280, height: 820 }, deviceScaleFactor: 1 });
    const page = await ctx.newPage();
    await bootApp(page, { mobile: false, theme });

    // 1. 打开消息面板，验证 5 个筛选胶囊与 Bot 资料 + Bot 聊天记录搜索
    await page.click('#messages-btn');
    const wrap = page.locator('#panel-messages .fm-msg-search');
    await expect(wrap).toBeVisible({ timeout: 8000 });

    const chips = wrap.locator('.mh-scope-chip');
    await expect(chips).toHaveCount(5);
    await expect(chips.nth(0)).toHaveText('全部');
    await expect(chips.nth(1)).toHaveText('Bot');
    await expect(chips.nth(2)).toHaveText('好友');
    await expect(chips.nth(3)).toHaveText('设备');
    await expect(chips.nth(4)).toHaveText('群聊');

    const msgInput = wrap.locator('#fm-msg-search-input');
    await msgInput.fill('巡检');

    // 全部档：既有 Bot 资料命中、Bot 聊天记录命中，也有好友命中
    await expect(wrap.locator('.mh-sr-group-desc')).toBeVisible({ timeout: 8000 });
    await expect(wrap.locator('.mh-sr-row-desc.mh-sr-row-bot[data-bot-id="bot-ops"]')).toBeVisible({ timeout: 8000 });
    await expect(wrap.locator('.mh-sr-group-bot .bot-conv-badge').first()).toHaveText('Bot');
    await expect(wrap.locator('.mh-sr-row-bot .mh-sr-snippet mark').first()).toHaveText('巡检');
    await expect(wrap.locator('.mh-sr-group').filter({ hasText: '分页君' })).toBeVisible({ timeout: 8000 });

    // 切到 Bot 档：只保留 Bot 命中，好友组消失
    await chips.nth(1).click();
    await expect(wrap.locator('.mh-sr-group').filter({ hasText: '分页君' })).toHaveCount(0);
    await expect(wrap.locator('.mh-sr-group-bot')).toBeVisible();
    await page.screenshot({ path: shotPath(`desktop-messages-bot-${theme}.png`), animations: 'disabled' });

    // 点击 Bot 消息命中行 -> 打开对应 Bot 会话并定位/高亮消息
    await wrap.locator('.mh-sr-row-bot:not(.mh-sr-row-desc)').first().click();
    await expect(page.locator('#chat .row.search-hit-flash')).toBeVisible({ timeout: 8000 });

    // 2. 打开联系人面板，验证 Bot 搜索过滤与统一淡蓝 Bot 标识
    await page.click('#contacts-btn');
    const contactsBody = page.locator('#fm-contacts-body');
    await expect(contactsBody.locator('.fm-bot-row')).toHaveCount(2, { timeout: 8000 });
    await expect(contactsBody.locator('.fm-bot-row .bot-conv-badge').first()).toHaveText('Bot');

    // 按绑定项目名搜索 apollo-gateway -> 只保留运维巡检 Bot
    const cInput = contactsBody.locator('.fm-search-input');
    await cInput.fill('apollo-gateway');
    await cInput.press('Enter');
    await expect(contactsBody.locator('.fm-bot-row')).toHaveCount(1, { timeout: 8000 });
    await expect(contactsBody.locator('.fm-bot-row .fm-row-name')).toHaveText('运维巡检 Bot');
    await expect(contactsBody.locator('.fm-bot-row .bot-conv-badge')).toHaveText('Bot');
    await page.screenshot({ path: shotPath(`desktop-contacts-bot-${theme}.png`), animations: 'disabled' });

    // 点击匹配的 Bot 行 -> 进入 Bot 会话
    await contactsBody.locator('.fm-bot-row').first().click();
    await expect(page.locator('#session-name')).toContainText('运维巡检 Bot', { timeout: 8000 });

    await ctx.close();
  });

  test(`mobile: message & contacts search include bots (${theme})`, async ({ browser }) => {
    const ctx = await browser.newContext({ viewport: { width: 390, height: 844 }, deviceScaleFactor: 1, hasTouch: true });
    const page = await ctx.newPage();
    await bootApp(page, { mobile: true, theme });

    // 1. 手机端消息页搜索
    await dockTo(page, 'messages');
    const msgDock = page.locator('.mh-search-dock[data-mh="msgsearch"]');
    await expect(msgDock).toBeVisible({ timeout: 8000 });

    const chips = msgDock.locator('.mh-scope-chip');
    await expect(chips).toHaveCount(5);
    await expect(chips.nth(1)).toHaveText('Bot');

    await msgDock.locator('.mh-search-input').fill('巡检');
    await expect(msgDock.locator('.mh-sr-group-desc')).toBeVisible({ timeout: 8000 });
    await expect(msgDock.locator('.mh-sr-row-desc.mh-sr-row-bot[data-bot-id="bot-ops"]')).toBeVisible({ timeout: 8000 });
    await expect(msgDock.locator('.mh-sr-row-bot .mh-sr-snippet mark').first()).toHaveText('巡检');
    await chips.nth(1).click();
    await expect(msgDock.locator('.mh-sr-group-bot')).toBeVisible();
    await page.screenshot({ path: shotPath(`mobile-messages-bot-${theme}.png`), animations: 'disabled' });

    // 2. 手机端联系人页搜索
    await dockTo(page, 'contacts');
    const cDock = page.locator('.mh-search-dock[data-mh="contactsearch"]');
    await expect(cDock).toBeVisible({ timeout: 8000 });
    await cDock.locator('.mh-search-input').fill('hermes-inbox');
    const contactsBody = page.locator('#fm-contacts-body');
    await expect(contactsBody.locator('.fm-bot-row')).toHaveCount(1, { timeout: 8000 });
    await expect(contactsBody.locator('.fm-bot-row .fm-row-name')).toHaveText('邮件小助手');
    await expect(contactsBody.locator('.fm-bot-row .bot-conv-badge')).toHaveText('Bot');
    await page.screenshot({ path: shotPath(`mobile-contacts-bot-${theme}.png`), animations: 'disabled' });

    // 清空恢复全量 Bot 列表
    await cDock.locator('.mh-search-clear').click();
    await expect(contactsBody.locator('.fm-bot-row')).toHaveCount(2, { timeout: 8000 });

    await ctx.close();
  });
}
