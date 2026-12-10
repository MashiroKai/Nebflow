// profile-modal-settings-redesign.spec.mjs — Bot & Friend 资料页设置风 + 居中 Hero 回归 & 三端实拍
import { test, expect } from '@playwright/test';
import { readFileSync, mkdirSync } from 'node:fs';
import { join, dirname, extname, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const ROOT = join(dirname(fileURLToPath(import.meta.url)), '..');
const WEB = join(ROOT, 'src', 'main', 'resources', 'web');
const EVIDENCE_DIR = join(ROOT, '..', '..', 'tmp', 'task-4501-a6244ca1', 'evidence');
mkdirSync(EVIDENCE_DIR, { recursive: true });

const SID = 'profile-settings-redesign-spec';
const MIME = {
  '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css',
  '.svg': 'image/svg+xml', '.png': 'image/png', '.ico': 'image/x-icon',
  '.json': 'application/json', '.woff2': 'font/woff2', '.woff': 'font/woff', '.ttf': 'font/ttf',
};

const BOT_PATTERN = ['0002000', '0022200', '0222220', '2212122', '2223222', '0222220', '0300030'];
const SPIDER_BOT = {
  id: 'bot-default',
  name: 'Mashiro',
  avatar: { color: '#FACC15', pattern: BOT_PATTERN, palette: ['#111827', '#FACC15', '#F97316'] },
  avatarUrl: '',
  intro: '默认智能体助手，负责日常协作与代码走查。',
  isDefault: true,
  plugins: [],
  projectIds: ['stand'],
  modelRef: '',
  subagentModelRef: '',
  sessionId: 'bot-sess-default',
  createdAt: 1764600000000,
  updatedAt: 1764600000000,
};

const F_MAIN = {
  userId: 'u-f1', neblinkId: 'puerh', name: '小萌', avatarUrl: '',
  remark: '小萌', bio: '负责视觉与交互走查。', online: true, since: 1762000000000,
};

function seed() {
  const NOW = Date.now();
  return {
    self: { userId: 'me', username: 'Mashiro', neblinkId: 'me@example.com', name: 'Kai', avatarUrl: '', bio: '' },
    users: [],
    friends: [{ ...F_MAIN }],
    incoming: [],
    outgoing: [],
    conversations: [{
      conversationId: 'c-f1',
      friend: { ...F_MAIN },
      lastMessage: { id: 1, senderId: 'u-f1', kind: 'text', body: '在吗，帮忙看下资料页改版', createdAt: NOW },
      unreadCount: 0,
    }],
    messages: { 'c-f1': [{ id: 1, type: 'user', text: '在吗，帮忙看下资料页改版', timestamp: NOW }] },
    groups: [],
    groupInvites: [],
    groupMembers: {},
    _now: NOW,
  };
}

async function boot(page, { theme = 'light' } = {}) {
  await page.addInitScript(({ s, themeVal }) => {
    localStorage.setItem('nebflow_token', 'e2e-token');
    localStorage.setItem('neblink_token', 'e2e-token');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('neblink_locale', 'zh-CN');
    localStorage.setItem('nebflow_theme', themeVal);
    localStorage.setItem('theme', themeVal);
    localStorage.setItem('fm_api_mock', '1');
    localStorage.setItem('fm_api_mock_seed', JSON.stringify(s));
    localStorage.setItem('fm_api_mock_delay', '0');
    Object.defineProperty(navigator.serviceWorker, 'register', { value: () => Promise.resolve(), configurable: true });
  }, { s: seed(), themeVal: theme });

  await page.route('**/*', (route) => {
    const url = new URL(route.request().url());
    let p = decodeURIComponent(url.pathname);
    if (p === '/') p = '/index.html';
    if (p === '/agents/Nebula/agent.json') {
      return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
    }
    if (p.startsWith('/api/')) {
      if (p === '/api/models') {
        return route.fulfill({
          status: 200,
          contentType: 'application/json',
          body: JSON.stringify({ models: [{ ref: 'openai/gpt-5', label: 'GPT-5' }] }),
        });
      }
      if (p === '/api/projects') {
        return route.fulfill({
          status: 200,
          contentType: 'application/json',
          body: JSON.stringify({ projects: [{ id: 'stand', name: 'stand' }] }),
        });
      }
      if (p === '/api/plugins') {
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ plugins: [], rejected: [] }) });
      }
      if (p === '/api/bots') {
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ bots: [SPIDER_BOT] }) });
      }
      if (p === '/api/bots/bot-default/profile') {
        return route.fulfill({
          status: 200,
          contentType: 'application/json',
          body: JSON.stringify({ bot: SPIDER_BOT, soul: '# Soul.md\n\n我是 Mashiro，遵循简洁克制的交互原则。' }),
        });
      }
      if (/^\/api\/bots\/[^/]+\/feishu\/status$/.test(p)) {
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ bound: false }) });
      }
      if (/^\/api\/sessions\/[^/]+\/history$/.test(p)) {
        return route.fulfill({
          status: 200,
          contentType: 'application/json',
          body: JSON.stringify({ messages: [{ id: 'm1', type: 'user', text: '在吗', timestamp: 1762000000000 }], hasMore: false }),
        });
      }
      if (p === '/api/sessions') {
        return route.fulfill({
          status: 200,
          contentType: 'application/json',
          body: JSON.stringify({ sessions: [{ id: SID, name: 'root', agentName: 'Nebula' }], activeId: SID }),
        });
      }
      if (p === '/api/neblink/status') {
        return route.fulfill({
          status: 200,
          contentType: 'application/json',
          body: JSON.stringify({ loggedIn: true, device: { id: 'd1', name: 'DESKTOP-TEST', platform: 'windows' }, peers: [] }),
        });
      }
      return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
    }
    const file = normalize(join(WEB, p));
    if (!file.startsWith(normalize(WEB))) return route.fulfill({ status: 403, body: 'forbidden' });
    try {
      return route.fulfill({ status: 200, contentType: MIME[extname(file)] || 'application/octet-stream', body: readFileSync(file) });
    } catch {
      return route.fulfill({ status: 404, body: 'not found' });
    }
  });

  await page.routeWebSocket(/\/ws/, (ws) => {
    const configObj = { features: { bot: true, friends: true }, llm: { providers: {} } };
    const sendConfig = () => ws.send(JSON.stringify({ type: 'configData', config: JSON.stringify(configObj), configured: true, onboarding: 'done' }));
    const sendSessions = () => ws.send(JSON.stringify({
      type: 'sessionList',
      sessions: [{ id: SID, name: 'root', agentName: 'Nebula' }],
      folders: [],
      activeId: SID,
    }));
    sendConfig();
    sendSessions();
    ws.onMessage((raw) => {
      let m;
      try { m = JSON.parse(raw); } catch { return; }
      if (m.type === 'getConfig') sendConfig();
      else if (m.type === 'getSessions' || m.type === 'listSessions') sendSessions();
      else if (m.type === 'getHistory') ws.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0 }));
    });
  });

  await page.goto('http://127.0.0.1:18080/', { waitUntil: 'domcontentloaded' });
  await page.waitForFunction(async (sid) => {
    const s = (await import('/js/state.js')).default;
    return s.activeSessionId === sid && s.ws && s.ws.readyState === 1 && !!document.getElementById('fm-conversations');
  }, SID, { timeout: 15000 });
  await page.waitForTimeout(300);
  if (theme === 'dark') {
    await page.evaluate(() => {
      document.documentElement.dataset.theme = 'dark';
      document.documentElement.classList.add('dark');
    });
  }
}

async function openBotProfile(page) {
  const opened = await page.evaluate(async (bot) => {
    const bm = await import('/js/botMode.js');
    bm.openBotProfileModal(bot);
    return !!document.querySelector('.bot-profile-hero');
  }, SPIDER_BOT);
  expect(opened).toBe(true);
  await page.waitForTimeout(300);
}

async function closeBotProfile(page) {
  await page.keyboard.press('Escape');
  await page.waitForTimeout(150);
}

async function openFriendProfile(page) {
  const opened = await page.evaluate(async () => {
    const pf = await import('/js/profileFace.js');
    const api = await import('/js/friendsApi.js');
    const list = await api.getFriends();
    const f = (list.friends || [])[0];
    if (!f) return false;
    await pf.openFriendProfile(f);
    const ov = document.getElementById('profile-face-overlay');
    return !!(ov && !ov.hidden && ov.querySelector('.pf-modal'));
  });
  expect(opened).toBe(true);
  await page.waitForTimeout(300);
}

async function assertCloseHoverClean(page, selector) {
  const loc = page.locator(selector);
  await expect(loc).toBeVisible();
  await loc.hover();
  await page.waitForTimeout(220);
  const style = await loc.evaluate((el) => {
    const cs = getComputedStyle(el);
    return {
      bg: cs.backgroundColor,
      borderW: cs.borderTopWidth,
      transform: cs.transform,
      radius: cs.borderRadius,
    };
  });
  expect(style.bg).toBe('rgba(0, 0, 0, 0)');
  expect(style.borderW).toBe('0px');
  expect(style.transform).not.toBe('none');
  const m = style.transform.match(/^matrix\(([^,]+),/);
  expect(m && parseFloat(m[1])).toBeGreaterThan(1.05);
}

test.describe('desktop light 1440x900', () => {
  test.use({ viewport: { width: 1440, height: 900 } });

  test('Bot & 好友资料页：居中 Hero + 设置页分组卡片 + 零溢出 + 交互验证', async ({ page }) => {
    const errors = [];
    page.on('pageerror', (e) => errors.push(e.message));
    page.on('console', (msg) => { if (msg.type() === 'error') errors.push(msg.text()); });

    await boot(page, { theme: 'light' });

    // 1. Bot Profile
    await openBotProfile(page);
    const botMetrics = await page.evaluate(() => {
      const modal = document.querySelector('.bot-profile-modal');
      const hero = modal.querySelector('.bot-profile-hero');
      const avatar = hero.querySelector('.bot-profile-avatar-box');
      const nameRow = hero.querySelector('.profile-hero-name-row');
      const mr = modal.getBoundingClientRect();
      const ar = avatar.getBoundingClientRect();
      const nr = nameRow.getBoundingClientRect();
      const modalCenterX = mr.left + mr.width / 2;
      return {
        width: Math.round(mr.width),
        overflowX: modal.scrollWidth > modal.clientWidth,
        avatarCenterDelta: Math.abs((ar.left + ar.width / 2) - modalCenterX),
        nameCenterDelta: Math.abs((nr.left + nr.width / 2) - modalCenterX),
        cardCount: modal.querySelectorAll('.set-card.profile-set-card').length,
        infoBtnCount: modal.querySelectorAll('.mp-info-btn').length,
        hasSubagentPicker: !!modal.querySelector('.bot-profile-subagent-model-picker'),
      };
    });
    expect(botMetrics.overflowX).toBe(false);
    expect(botMetrics.avatarCenterDelta).toBeLessThan(8);
    expect(botMetrics.nameCenterDelta).toBeLessThan(8);
    expect(botMetrics.cardCount).toBeGreaterThanOrEqual(4);
    expect(botMetrics.infoBtnCount).toBe(2);
    expect(botMetrics.hasSubagentPicker).toBe(true);

    // 点击子智能体默认模型旁 i 按钮，弹出说明框
    await page.locator('.bot-profile-modal .mp-info-btn').nth(1).click();
    await expect(page.locator('.mp-info-popover')).toBeVisible();
    await page.keyboard.press('Escape');
    await expect(page.locator('.mp-info-popover')).toHaveCount(0);

    // 修改显示名称，Hero 实时同步
    await page.locator('.bot-profile-name-input').fill('Mashiro Pro');
    await expect(page.locator('.bot-profile-hero-name')).toHaveText('Mashiro Pro');

    await assertCloseHoverClean(page, '.bot-profile-modal .bot-profile-modal-close');
    await page.screenshot({ path: join(EVIDENCE_DIR, 'bot-desktop-light.png') });
    await closeBotProfile(page);

    // 2. Friend Profile
    await openFriendProfile(page);
    const friendMetrics = await page.evaluate(() => {
      const modal = document.querySelector('#profile-face-overlay .pf-modal');
      const hero = modal.querySelector('.pf-hero');
      const avatar = hero.querySelector('.profile-hero-avatar-wrap');
      const nameRow = hero.querySelector('.profile-hero-name-row');
      const mr = modal.getBoundingClientRect();
      const ar = avatar.getBoundingClientRect();
      const nr = nameRow.getBoundingClientRect();
      const modalCenterX = mr.left + mr.width / 2;
      return {
        width: Math.round(mr.width),
        overflowX: modal.scrollWidth > modal.clientWidth,
        avatarCenterDelta: Math.abs((ar.left + ar.width / 2) - modalCenterX),
        nameCenterDelta: Math.abs((nr.left + nr.width / 2) - modalCenterX),
        cardCount: modal.querySelectorAll('.set-card.profile-set-card').length,
        hasSendMsg: !!hero.querySelector('[data-pf-action="send-message"]'),
        hasAccountRow: !!modal.querySelector('[data-pf-readonly="account"]'),
      };
    });
    expect(friendMetrics.width).toBe(560);
    expect(friendMetrics.overflowX).toBe(false);
    expect(friendMetrics.avatarCenterDelta).toBeLessThan(8);
    expect(friendMetrics.nameCenterDelta).toBeLessThan(8);
    expect(friendMetrics.cardCount).toBe(2);
    expect(friendMetrics.hasSendMsg).toBe(true);
    expect(friendMetrics.hasAccountRow).toBe(true);

    await assertCloseHoverClean(page, '#profile-face-overlay #profile-face-close');
    await page.screenshot({ path: join(EVIDENCE_DIR, 'friend-desktop-light.png') });

    // 编辑备注并保存
    await page.locator('#profile-face-overlay [data-pf-field="remark"] input').fill('小萌 · 设计');
    await page.locator('#profile-face-overlay .pf-edit-submit').click();
    await expect(page.locator('#profile-face-overlay .pf-hero-name')).toHaveText('小萌 · 设计');
    await page.locator('#profile-face-overlay #profile-face-close').click();

    // 3. Settings Modal 关闭按钮 hover 断言
    await page.evaluate(() => {
      document.getElementById('settings-btn')?.click();
    });
    await expect(page.locator('#settings-overlay')).toBeVisible();
    await assertCloseHoverClean(page, '#settings-modal-close');
    await page.locator('#settings-modal-close').click();
    await expect(page.locator('#settings-overlay')).toBeHidden();

    expect(errors).toEqual([]);
  });
});

test.describe('desktop dark 1440x900', () => {
  test.use({ viewport: { width: 1440, height: 900 } });

  test('暗色主题 Bot & 好友资料页无透底无溢出', async ({ page }) => {
    await boot(page, { theme: 'dark' });

    await openBotProfile(page);
    const botDark = await page.evaluate(() => {
      const modal = document.querySelector('.bot-profile-modal');
      const card = modal.querySelector('.set-card.profile-set-card');
      return {
        overflowX: modal.scrollWidth > modal.clientWidth,
        modalBg: getComputedStyle(modal).backgroundColor,
        cardBg: getComputedStyle(card).backgroundColor,
      };
    });
    expect(botDark.overflowX).toBe(false);
    expect(botDark.modalBg).not.toBe('rgba(0, 0, 0, 0)');
    expect(botDark.cardBg).not.toBe('rgba(0, 0, 0, 0)');
    await page.screenshot({ path: join(EVIDENCE_DIR, 'bot-desktop-dark.png') });
    await closeBotProfile(page);

    await openFriendProfile(page);
    const friendDark = await page.evaluate(() => {
      const modal = document.querySelector('#profile-face-overlay .pf-modal');
      const card = modal.querySelector('.set-card.profile-set-card');
      return {
        overflowX: modal.scrollWidth > modal.clientWidth,
        modalBg: getComputedStyle(modal).backgroundColor,
        cardBg: getComputedStyle(card).backgroundColor,
      };
    });
    expect(friendDark.overflowX).toBe(false);
    expect(friendDark.modalBg).not.toBe('rgba(0, 0, 0, 0)');
    expect(friendDark.cardBg).not.toBe('rgba(0, 0, 0, 0)');
    await page.screenshot({ path: join(EVIDENCE_DIR, 'friend-desktop-dark.png') });
  });
});

test.describe('mobile 390x844', () => {
  test.use({ viewport: { width: 390, height: 844 }, hasTouch: true });

  test('手机端 Bot & 好友资料页铺平无横向溢出', async ({ page }) => {
    await boot(page, { theme: 'light' });
    await page.waitForFunction(() => document.body.classList.contains('mobile-layer'));

    await openBotProfile(page);
    const botMob = await page.evaluate(() => {
      const scroll = document.querySelector('.mobile-subpage[data-subpage="bot-profile"] .bot-subpage-scroll');
      return {
        overflowX: scroll.scrollWidth > scroll.clientWidth,
        width: Math.round(scroll.getBoundingClientRect().width),
        cardCount: scroll.querySelectorAll('.set-card.profile-set-card').length,
      };
    });
    expect(botMob.overflowX).toBe(false);
    expect(botMob.width).toBe(390);
    expect(botMob.cardCount).toBeGreaterThanOrEqual(4);
    await page.screenshot({ path: join(EVIDENCE_DIR, 'bot-mobile.png') });
    await page.evaluate(() => {
      document.querySelector('.mobile-subpage[data-subpage="bot-profile"] .mobile-back-btn')?.click();
    });
    await page.waitForTimeout(200);

    await openFriendProfile(page);
    const friendMob = await page.evaluate(() => {
      const modal = document.querySelector('#profile-face-overlay .pf-modal');
      return {
        overflowX: modal.scrollWidth > modal.clientWidth,
        width: Math.round(modal.getBoundingClientRect().width),
        cardCount: modal.querySelectorAll('.set-card.profile-set-card').length,
      };
    });
    expect(friendMob.overflowX).toBe(false);
    expect(friendMob.width).toBe(390);
    expect(friendMob.cardCount).toBe(2);
    await page.screenshot({ path: join(EVIDENCE_DIR, 'friend-mobile.png') });
  });
});
