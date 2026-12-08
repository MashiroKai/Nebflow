// bot-profile-edit.spec.mjs — Bot 资料页直编（名称/7×7像素头像/介绍/模型/插件）+ 去重次级面板 + 保留新建 Bot
import { loadPlaywright, createSession, launchBrowser, settle } from '../scripts/lib/visual-harness.mjs';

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

const initialBot = {
  id: 'b1',
  name: '日程小助手',
  avatar: { color: '#6366f1', pattern: BOT_PATTERN, palette: ['#6366f1'] },
  intro: '只负责日程安排与提醒。',
  plugins: ['ptc-python'],
  projectIds: ['stand'],
  modelRef: 'mock/model-a',
  sessionId: 'bot-sess-b1',
  createdAt: 1764600000000,
  updatedAt: 1764600000000,
};

let currentBot = structuredClone(initialBot);
let currentSoul = '# 日程小助手\n\n专注日程与提醒。';
const putPayloads = [];

const API_STUBS = {
  '/api/neblink/status': {
    body: { loggedIn: false, relay: { available: false }, device: null, peers: [] },
  },
  '/api/models': {
    body: {
      models: [
        { ref: 'mock/model-a', label: 'Mock Model A', provider: 'mock' },
        { ref: 'mock/model-b', label: 'Mock Model B', provider: 'mock' },
      ],
    },
  },
  '/api/projects': {
    body: {
      projects: [
        { id: 'stand', name: 'stand', workspace: 'D:\\stand\\stand' },
      ],
    },
  },
  '/api/plugins': {
    body: {
      plugins: [
        { name: 'ptc-python', type: 'bot', description: 'Python 受控沙箱执行环境' },
        { name: 'imagegen', type: 'bot', description: '图像生成插件' },
      ],
      rejected: [],
    },
  },
  '/api/bots': {
    body: { bots: [initialBot] },
  },
};

function attachBotRoutes(s) {
  s.page.route('**/api/bots', async (route) => {
    if (route.request().method() === 'GET') {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ bots: [currentBot] }),
      });
      return;
    }
    await route.continue();
  });

  s.page.route('**/api/bots/b1**', async (route) => {
    const req = route.request();
    const url = req.url();
    const method = req.method();
    if (url.endsWith('/profile') && method === 'GET') {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ bot: currentBot, soul: currentSoul }),
      });
      return;
    }
    if (url.endsWith('/profile') && method === 'PUT') {
      const body = req.postDataJSON();
      if (typeof body?.soul === 'string') currentSoul = body.soul;
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ bot: currentBot, soul: currentSoul }),
      });
      return;
    }
    if (url.endsWith('/feishu') && method === 'GET') {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ enabled: false, verified: false, connected: false }),
      });
      return;
    }
    if (method === 'PUT') {
      const body = req.postDataJSON();
      putPayloads.push(body);
      currentBot = {
        ...currentBot,
        ...(body.name !== undefined ? { name: body.name } : {}),
        ...(body.avatar !== undefined ? { avatar: body.avatar } : {}),
        ...(body.avatarUrl !== undefined ? { avatarUrl: body.avatarUrl } : {}),
        ...(body.intro !== undefined ? { intro: body.intro } : {}),
        ...(body.plugins !== undefined ? { plugins: body.plugins } : {}),
        ...(Array.isArray(body.projectIds) ? { projectIds: body.projectIds } : {}),
        ...(Object.prototype.hasOwnProperty.call(body, 'modelRef') ? { modelRef: body.modelRef } : {}),
        updatedAt: Date.now(),
      };
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ bot: currentBot }),
      });
      return;
    }
    await route.continue();
  });
}

const loaded = loadPlaywright();
const { browser } = await launchBrowser(loaded.mod.playwright || loaded.mod);
try {
  const s = await createSession(browser, {
    width: 1280,
    height: 860,
    colorScheme: 'light',
    locale: 'zh-CN',
    apiStubs: API_STUBS,
  });
  attachBotRoutes(s);

  await s.boot({
    sessionId: 'main-1',
    sessions: [{ id: 'main-1', name: 'Nebula', agentName: 'Nebula' }],
    config: OPEN_CONFIG,
    messages: [],
  });

  // 打开联系人面板（即使未登录 NebLink 也应展示本地 Bot）
  await s.page.click('#contacts-btn');
  await s.page.waitForSelector('.fm-bot-row[data-bot-id="b1"]', { timeout: 8000 });

  // 1. 打开资料页，确认无重复「编辑 Bot」次级面板入口
  await s.page.click('.fm-bot-row[data-bot-id="b1"] .bot-avatar-clickable');
  await s.page.waitForSelector('.bot-profile-modal', { timeout: 8000 });
  await settle(s.page, 300);

  const noEditModal = (await s.page.locator('.bot-edit-modal').count()) === 0;
  const noProjectsEntry = (await s.page.locator('.bot-profile-projects-btn').count()) === 0;
  const noOldEditBtn = (await s.page.locator('.bot-profile-modal button', { hasText: '编辑资料' }).count()) === 0;
  const pillBtnCount = await s.page.locator('.bot-profile-fab-bar .ui-pill-btn, .bot-profile-fab-bar .ui-btn').count();
  ok('P1 资料页无重复编辑次级面板入口且仅保留关闭/保存两钮', noEditModal && noProjectsEntry && noOldEditBtn && pillBtnCount === 2, `pillBtns=${pillBtnCount}`);

  // 2. 在资料页内直接展开 7×7 像素头像、改名称/介绍/模型/插件 → 保存
  await s.page.locator('.bot-profile-pixel-toggle').click();
  const pixelOpen = await s.page.locator('.bot-profile-pixel-panel').isVisible();
  await s.page.locator('.bot-profile-pixel-panel .bot-preset-btn:has-text("换一个图案")').click();

  await s.page.locator('.bot-profile-name-input').fill('图像与日程助手');
  await s.page.locator('.bot-profile-intro-input').fill('负责日程安排并可生成配图。');

  // 切换模型 mock/model-b
  await s.page.locator('.bot-profile-model-picker .stand-select-trigger').click();
  const mockGroup = s.page.locator('.stand-select-group-item:has-text("mock")');
  if (await mockGroup.count()) await mockGroup.click();
  await s.page.locator('.stand-select-item:has-text("Mock Model B")').click();

  // 勾选 imagegen 插件（保留 ptc-python）
  await s.page.locator('.bot-profile-plugin-picker .stand-select-trigger').click();
  await s.page.locator('.stand-select-item:has-text("imagegen")').click();
  await s.page.keyboard.press('Escape');

  await s.page.locator('.bot-profile-save-btn').click();
  await s.page.waitForSelector('.bot-profile-modal', { state: 'detached', timeout: 8000 });

  const lastPut = putPayloads[putPayloads.length - 1];
  ok(
    'P2 资料页直编保存发出 PUT /api/bots/b1 且包含名称/像素头像/介绍/模型/插件',
    pixelOpen
      && lastPut
      && lastPut.name === '图像与日程助手'
      && !!lastPut.avatar
      && lastPut.intro === '负责日程安排并可生成配图。'
      && lastPut.modelRef === 'mock/model-b'
      && Array.isArray(lastPut.plugins)
      && lastPut.plugins.includes('ptc-python')
      && lastPut.plugins.includes('imagegen'),
    JSON.stringify(lastPut),
  );

  // 3. 再次打开资料页验证持久化回显
  await s.page.click('.fm-bot-row[data-bot-id="b1"] .bot-avatar-clickable');
  await s.page.waitForSelector('.bot-profile-modal', { timeout: 8000 });
  await settle(s.page, 250);
  const nameVal = await s.page.locator('.bot-profile-name-input').inputValue();
  const introVal = await s.page.locator('.bot-profile-intro-input').inputValue();
  const modelText = await s.page.locator('.bot-profile-model-picker').textContent();
  const pluginText = await s.page.locator('.bot-profile-plugin-picker').textContent();
  ok(
    'P3 重开资料页即时回显新名称、介绍、模型与两个插件',
    nameVal === '图像与日程助手'
      && introVal === '负责日程安排并可生成配图。'
      && (modelText || '').includes('Mock Model B')
      && (pluginText || '').includes('ptc-python')
      && (pluginText || '').includes('imagegen'),
    `${nameVal} | ${modelText} | ${pluginText}`,
  );
  await s.page.locator('.bot-profile-close-btn').click();
  await s.page.waitForSelector('.bot-profile-modal', { state: 'detached', timeout: 8000 });

  // 4. 桌面端「新建常驻 Bot」仍可正常打开
  await s.page.locator('#panel-contacts [aria-label="添加 Bot 或朋友"]').first().click();
  await s.page.locator('.bot-fab-menu-item:has-text("添加 Bot")').first().click();
  await s.page.waitForSelector('.bot-modal:not(.bot-profile-modal)', { timeout: 8000 });
  const createTitle = await s.page.locator('.bot-modal:not(.bot-profile-modal) .bot-modal-title').textContent();
  ok('P4 桌面端「新建常驻 Bot」流程正常', (createTitle || '').trim() === '新建常驻 Bot', createTitle);
  ok('P5 桌面端无 JS 异常', s.errors.length === 0, s.errors.join('; '));
  await s.close();

  // 5. 手机 390×844 下打开资料页无横向溢出、无重复按钮
  const m = await createSession(browser, {
    width: 390,
    height: 844,
    colorScheme: 'light',
    locale: 'zh-CN',
    apiStubs: API_STUBS,
  });
  attachBotRoutes(m);
  await m.boot({
    sessionId: 'main-1',
    sessions: [{ id: 'main-1', name: 'Nebula', agentName: 'Nebula' }],
    config: OPEN_CONFIG,
    messages: [],
  });

  await m.page.locator('#mobile-dock .dock-key[data-dock="contacts"]').click();
  await m.page.waitForSelector('.fm-bot-row[data-bot-id="b1"]', { timeout: 8000 });
  await m.page.click('.fm-bot-row[data-bot-id="b1"] .bot-avatar-clickable');
  await m.page.waitForSelector('.mobile-subpage[data-subpage="bot-profile"]', { timeout: 8000 });
  await settle(m.page, 300);

  const mobileBox = await m.page.evaluate(() => {
    const sub = document.querySelector('.mobile-subpage[data-subpage="bot-profile"]');
    const scroll = sub?.querySelector('.bot-subpage-scroll');
    return {
      vw: window.innerWidth,
      subW: sub ? sub.getBoundingClientRect().width : 0,
      scrollW: scroll ? scroll.scrollWidth : 0,
      clientW: scroll ? scroll.clientWidth : 0,
      noProjectsFab: document.querySelectorAll('#bot-profile-projects-fab').length === 0,
      hasSaveFab: document.querySelectorAll('#bot-profile-save-fab').length === 1,
    };
  });
  ok(
    'P6 手机端 390px Bot 资料页无重复入口、仅单圆钮保存且不溢出视口',
    mobileBox.noProjectsFab && mobileBox.hasSaveFab && mobileBox.scrollW <= mobileBox.clientW + 2,
    JSON.stringify(mobileBox),
  );
  ok('P7 手机端无 JS 异常', m.errors.length === 0, m.errors.join('; '));
  await m.close();

  console.log(`bot-profile-edit: ${checks} assertions passed`);
} finally {
  await browser.close();
}
