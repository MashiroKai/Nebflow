// bot-profile-edit-config.spec.mjs — Bot 资料卡直接编辑项目/插件/模型/人设/Soul 并持久化回显 + 桌面/手机浅色截图
import { mkdirSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { loadPlaywright, createSession, launchBrowser, settle } from '../scripts/lib/visual-harness.mjs';

const ROOT_DIR = join(dirname(fileURLToPath(import.meta.url)), '..');
const EVIDENCE_DIR = join(ROOT_DIR, '..', '..', 'tmp', 'feat-bot-profile-edit-config-20261208', 'evidence');
mkdirSync(EVIDENCE_DIR, { recursive: true });

let checks = 0;
function ok(name, cond, detail = '') {
  if (!cond) {
    console.error(`FAIL ${name} :: ${detail}`);
    throw new Error(name);
  }
  checks++;
  console.log(`PASS ${name}${detail ? ' :: ' + detail : ''}`);
}

const OPEN_CONFIG = { llm: { providers: {} }, features: { friends: true, bot: true } };
const BOT_PATTERN = ['0111110', '1000001', '1010101', '1000001', '1011101', '1000001', '0111110'];

const botsState = [
  {
    id: 'bot-spider',
    name: 'Spider',
    avatar: { color: '#6366f1', pattern: BOT_PATTERN },
    intro: '默认全局协调助手。',
    plugins: ['bot-mail'],
    projectIds: ['proj-alpha'],
    modelRef: 'mock/model-a',
    sessionId: 'bot-sess-spider',
    isDefault: true,
    createdAt: 1764600000000,
    updatedAt: 1764600000000,
  },
  {
    id: 'bot-custom',
    name: 'PsCube',
    avatar: { color: '#3b82f6', pattern: BOT_PATTERN },
    intro: '初始人设',
    plugins: ['bot-mail'],
    projectIds: ['proj-alpha'],
    modelRef: 'mock/model-a',
    sessionId: 'bot-sess-custom',
    isDefault: false,
    createdAt: 1764600000100,
    updatedAt: 1764600000100,
  },
];
const soulsState = {
  'bot-spider': '# Spider Soul\n默认助手。',
  'bot-custom': '# PsCube Soul\n初始 Soul 内容。',
};
const putBotPayloads = [];
const putProfilePayloads = [];

const API_STUBS = {
  '/api/neblink/status': {
    body: { loggedIn: false, relay: { available: false }, device: null, peers: [] },
  },
  '/api/models': {
    body: {
      models: [
        { ref: 'mock/model-a', label: 'Mock Model A', description: '默认测试模型 A' },
        { ref: 'mock/model-b', label: 'Mock Model B', description: '备选测试模型 B' },
      ],
    },
  },
  '/api/projects': {
    body: {
      projects: [
        { name: 'proj-alpha', workspace: 'D:/work/alpha' },
        { name: 'proj-beta', workspace: 'D:/work/beta' },
      ],
    },
  },
  '/api/plugins': {
    body: {
      plugins: [
        { name: 'bot-mail', type: 'bot', description: 'Bot 邮件收发与整理插件' },
        { name: 'bot-calendar', type: 'bot', description: 'Bot 日历与日程提醒插件' },
        { name: 'stand-dev', type: 'project', description: '项目工程插件（不应出现在 Bot 选择器）' },
      ],
      rejected: [],
    },
  },
};

function installDynamicRoutes(page) {
  return Promise.all([
    page.route('**/api/bots', async (route) => {
      if (route.request().method() === 'GET') {
        await route.fulfill({
          status: 200,
          contentType: 'application/json',
          body: JSON.stringify({ bots: botsState }),
        });
        return;
      }
      await route.continue();
    }),
    page.route('**/api/bots/*/profile', async (route) => {
      const req = route.request();
      const url = new URL(req.url());
      const parts = url.pathname.split('/');
      const botId = decodeURIComponent(parts[3] || '');
      const idx = botsState.findIndex((b) => b.id === botId);
      if (idx < 0) {
        await route.fulfill({ status: 404, contentType: 'application/json', body: JSON.stringify({ error: 'Not found' }) });
        return;
      }
      if (req.method() === 'GET') {
        await route.fulfill({
          status: 200,
          contentType: 'application/json',
          body: JSON.stringify({ bot: botsState[idx], soul: soulsState[botId] || '' }),
        });
        return;
      }
      if (req.method() === 'PUT') {
        const body = req.postDataJSON();
        putProfilePayloads.push({ botId, body });
        if (typeof body.soul === 'string') soulsState[botId] = body.soul;
        botsState[idx] = {
          ...botsState[idx],
          ...(body.name !== undefined ? { name: body.name } : {}),
          ...(body.intro !== undefined ? { intro: body.intro } : {}),
          ...(body.plugins !== undefined ? { plugins: body.plugins } : {}),
          ...(body.projectIds !== undefined ? { projectIds: body.projectIds } : {}),
          ...(Object.prototype.hasOwnProperty.call(body, 'modelRef') ? { modelRef: body.modelRef } : {}),
          updatedAt: Date.now(),
        };
        await route.fulfill({
          status: 200,
          contentType: 'application/json',
          body: JSON.stringify({ bot: botsState[idx], soul: soulsState[botId] || '' }),
        });
        return;
      }
      await route.continue();
    }),
    page.route('**/api/bots/*', async (route) => {
      const req = route.request();
      const url = new URL(req.url());
      if (url.pathname.endsWith('/profile')) {
        await route.fallback();
        return;
      }
      const botId = decodeURIComponent(url.pathname.split('/').pop() || '');
      const idx = botsState.findIndex((b) => b.id === botId);
      if (req.method() === 'PUT' && idx >= 0) {
        const body = req.postDataJSON();
        putBotPayloads.push({ botId, body });
        botsState[idx] = {
          ...botsState[idx],
          ...(body.name !== undefined ? { name: body.name } : {}),
          ...(body.intro !== undefined ? { intro: body.intro } : {}),
          ...(body.plugins !== undefined ? { plugins: body.plugins } : {}),
          ...(body.projectIds !== undefined ? { projectIds: body.projectIds } : {}),
          ...(Object.prototype.hasOwnProperty.call(body, 'modelRef') ? { modelRef: body.modelRef } : {}),
          updatedAt: Date.now(),
        };
        await route.fulfill({
          status: 200,
          contentType: 'application/json',
          body: JSON.stringify({ bot: botsState[idx] }),
        });
        return;
      }
      await route.continue();
    }),
  ]);
}

const loaded = loadPlaywright();
const { browser } = await launchBrowser(loaded.mod.playwright || loaded.mod);
try {
  // ── 1. Desktop light session ────────────────────────────────────────────────
  const s = await createSession(browser, {
    width: 1280,
    height: 860,
    colorScheme: 'light',
    locale: 'zh-CN',
    apiStubs: API_STUBS,
  });
  await installDynamicRoutes(s.page);
  await s.boot({
    sessionId: 'main-1',
    sessions: [{ id: 'main-1', name: 'Nebula', agentName: 'Nebula' }],
    config: OPEN_CONFIG,
    messages: [],
  });

  await s.page.click('#contacts-btn');
  await s.page.waitForSelector('.fm-bot-row[data-bot-id="bot-custom"] .fm-row-action-btn', { timeout: 8000 });
  await s.page.click('.fm-bot-row[data-bot-id="bot-custom"] .fm-row-action-btn');
  await s.page.waitForSelector('.bot-profile-modal', { timeout: 8000 });
  await settle(s.page, 300);

  const hasStandPickers = await s.page.evaluate(() => {
    const modal = document.querySelector('.bot-profile-modal');
    if (!modal) return false;
    const m = modal.querySelector('.bot-profile-model-picker .stand-select-trigger');
    const p = modal.querySelector('.bot-profile-project-picker .stand-select-trigger');
    const pl = modal.querySelector('.bot-profile-plugin-picker .stand-select-trigger');
    const intro = modal.querySelector('.bot-profile-intro-input');
    const nativeSelects = modal.querySelectorAll('select').length;
    return Boolean(m && p && pl && intro) && nativeSelects === 0;
  });
  ok('D1 资料卡展示统一 standSelect（模型/项目/插件）与人设输入框且零原生 select', hasStandPickers);

  // Edit name & intro
  await s.page.locator('.bot-profile-modal .bot-profile-name-input').fill('PsCube Pro');
  await s.page.locator('.bot-profile-modal .bot-profile-intro-input').fill('更新后的人设：负责项目与邮件协同');

  // Change model -> mock/model-b
  await s.page.locator('.bot-profile-modal .bot-profile-model-picker .stand-select-trigger').click();
  await s.page.locator('.stand-select-menu .stand-select-item[data-value="mock/model-b"]').click();

  // Add project -> proj-beta (keeps proj-alpha)
  await s.page.locator('.bot-profile-modal .bot-profile-project-picker .stand-select-trigger').click();
  await s.page.locator('.stand-select-menu .stand-select-item[data-value="proj-beta"]').click();
  // Close multi-select menu by clicking trigger
  await s.page.locator('.bot-profile-modal .bot-profile-project-picker .stand-select-trigger').click();

  // Plugins: uncheck bot-mail, check bot-calendar; verify non-bot stand-dev is absent
  await s.page.locator('.bot-profile-modal .bot-profile-plugin-picker .stand-select-trigger').click();
  const hasNonBotPlugin = (await s.page.locator('.stand-select-menu .stand-select-item[data-value="stand-dev"]').count()) > 0;
  ok('D2 Bot 插件选择器过滤非 Bot 型插件（stand-dev 不出现）', !hasNonBotPlugin);
  await s.page.locator('.stand-select-menu .stand-select-item[data-value="bot-mail"]').click();
  await s.page.locator('.stand-select-menu .stand-select-item[data-value="bot-calendar"]').click();
  await s.page.keyboard.press('Escape');
  await s.page.evaluate(() => {
    const m = document.querySelector('.bot-profile-modal');
    if (m) m.scrollTop = 0;
  });

  await settle(s.page, 200);
  await s.page.screenshot({ path: join(EVIDENCE_DIR, 'desktop-light-bot-profile-edit-config.png') });

  // Save
  await s.page.locator('.bot-profile-modal .bot-modal-actions .bot-btn-primary').click();
  await s.page.waitForSelector('.bot-profile-modal', { state: 'detached', timeout: 8000 });
  await settle(s.page, 200);

  const lastPut = putBotPayloads[putBotPayloads.length - 1];
  ok(
    'D3 点击保存发出 PUT /api/bots/bot-custom 且携带更新后的项目/插件/模型/人设/名称',
    lastPut
      && lastPut.botId === 'bot-custom'
      && lastPut.body.name === 'PsCube Pro'
      && lastPut.body.intro === '更新后的人设：负责项目与邮件协同'
      && lastPut.body.modelRef === 'mock/model-b'
      && Array.isArray(lastPut.body.projectIds)
      && lastPut.body.projectIds.includes('proj-alpha')
      && lastPut.body.projectIds.includes('proj-beta')
      && Array.isArray(lastPut.body.plugins)
      && !lastPut.body.plugins.includes('bot-mail')
      && lastPut.body.plugins.includes('bot-calendar'),
    JSON.stringify(lastPut)
  );

  // Reopen profile card and verify echo
  await s.page.click('.fm-bot-row[data-bot-id="bot-custom"] .fm-row-action-btn');
  await s.page.waitForSelector('.bot-profile-modal', { timeout: 8000 });
  await settle(s.page, 300);
  const echoed = await s.page.evaluate(() => {
    const m = document.querySelector('.bot-profile-modal');
    return {
      name: m?.querySelector('.bot-profile-name-input')?.value || '',
      intro: m?.querySelector('.bot-profile-intro-input')?.value || '',
      modelText: m?.querySelector('.bot-profile-model-picker .stand-select-val')?.textContent || '',
      projText: m?.querySelector('.bot-profile-project-picker .stand-select-val')?.textContent || '',
      plugText: m?.querySelector('.bot-profile-plugin-picker .stand-select-val')?.textContent || '',
    };
  });
  ok(
    'D4 重新打开资料卡回显与保存配置完全一致',
    echoed.name === 'PsCube Pro'
      && echoed.intro === '更新后的人设：负责项目与邮件协同'
      && echoed.modelText.includes('Mock Model B')
      && echoed.projText.includes('proj-alpha')
      && echoed.projText.includes('proj-beta')
      && echoed.plugText.includes('bot-calendar')
      && !echoed.plugText.includes('bot-mail'),
    JSON.stringify(echoed)
  );
  await s.page.locator('.bot-profile-modal .bot-modal-actions button', { hasText: '关闭' }).click();

  // Default Bot (Spider) check
  await s.page.click('.fm-bot-row[data-bot-id="bot-spider"] .fm-row-action-btn');
  await s.page.waitForSelector('.bot-profile-modal', { timeout: 8000 });
  await settle(s.page, 250);
  const spiderAddr = await s.page.locator('.bot-profile-modal .bot-profile-addr').textContent();
  const spiderPickersOk = (await s.page.locator('.bot-profile-modal .stand-select-trigger').count()) === 3;
  ok('D5 默认 Bot（Spider）资料卡保留默认标识且可正常调整项目/插件/模型', (spiderAddr || '').includes('默认') && spiderPickersOk);
  await s.page.locator('.bot-profile-modal .bot-modal-actions button', { hasText: '关闭' }).click();

  ok('D6 桌面端零 JS 异常', s.errors.length === 0, s.errors.join('; '));
  await s.close();

  // ── 2. Mobile light session (390x844) ───────────────────────────────────────
  const m = await createSession(browser, {
    width: 390,
    height: 844,
    colorScheme: 'light',
    locale: 'zh-CN',
    apiStubs: API_STUBS,
  });
  await installDynamicRoutes(m.page);
  await m.boot({
    sessionId: 'main-1',
    sessions: [{ id: 'main-1', name: 'Nebula', agentName: 'Nebula' }],
    config: OPEN_CONFIG,
    messages: [],
  });

  await m.page.evaluate(async () => {
    const { openBotProfileModal } = await import('/js/botMode.js');
    const res = await fetch('/api/bots');
    const data = await res.json();
    const bot = (data.bots || []).find((b) => b.id === 'bot-custom');
    if (bot) openBotProfileModal(bot);
  });
  await m.page.waitForSelector('.mobile-subpage[data-subpage="bot-profile"]', { timeout: 8000 });
  await settle(m.page, 350);

  const mobileLayout = await m.page.evaluate(() => {
    const sub = document.querySelector('.mobile-subpage[data-subpage="bot-profile"]');
    const scroll = sub?.querySelector('.bot-subpage-scroll');
    const triggers = sub?.querySelectorAll('.stand-select-trigger').length || 0;
    return {
      triggers,
      docOverflow: document.documentElement.scrollWidth > window.innerWidth,
      scrollOverflow: scroll ? scroll.scrollWidth > scroll.clientWidth + 2 : true,
    };
  });
  ok(
    'M1 手机端 390x844 资料卡展示 3 个 standSelect 且无横向溢出',
    mobileLayout.triggers === 3 && !mobileLayout.docOverflow && !mobileLayout.scrollOverflow,
    JSON.stringify(mobileLayout)
  );
  await m.page.screenshot({ path: join(EVIDENCE_DIR, 'mobile-light-bot-profile-edit-config.png') });
  ok('M2 手机端零 JS 异常', m.errors.length === 0, m.errors.join('; '));
  await m.close();

  console.log(`bot-profile-edit-config: ${checks} assertions passed`);
} finally {
  await browser.close();
}
