// bot-profile-edit.spec.mjs — Bot 资料卡编辑（改名称/介绍/模型、增删已授权插件）+ 桌面/手机验证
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
  avatar: { color: '#6366f1', pattern: BOT_PATTERN },
  intro: '只负责日程安排与提醒。',
  plugins: ['ptc-python'],
  modelRef: 'mock/model-a',
  sessionId: 'bot-sess-b1',
  createdAt: 1764600000000,
  updatedAt: 1764600000000,
};

let currentBot = structuredClone(initialBot);
const putPayloads = [];

const API_STUBS = {
  '/api/neblink/status': {
    body: { loggedIn: false, relay: { available: false }, device: null, peers: [] },
  },
  '/api/models': {
    body: {
      models: [
        { ref: 'mock/model-a', label: 'Mock Model A' },
        { ref: 'mock/model-b', label: 'Mock Model B' },
      ],
    },
  },
  '/api/plugins': {
    body: {
      plugins: [
        { name: 'ptc-python', description: 'Python 受控沙箱执行环境' },
        { name: 'imagegen', description: '图像生成插件' },
      ],
      rejected: [],
    },
  },
  '/api/bots': {
    body: { bots: [initialBot] },
  },
};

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

  await s.page.route('**/api/bots', async (route) => {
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

  await s.page.route('**/api/bots/*', async (route) => {
    const req = route.request();
    if (req.method() === 'PUT') {
      const body = req.postDataJSON();
      putPayloads.push(body);
      currentBot = {
        ...currentBot,
        ...(body.name !== undefined ? { name: body.name } : {}),
        ...(body.avatar !== undefined ? { avatar: body.avatar } : {}),
        ...(body.intro !== undefined ? { intro: body.intro } : {}),
        ...(body.plugins !== undefined ? { plugins: body.plugins } : {}),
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

  await s.boot({
    sessionId: 'main-1',
    sessions: [{ id: 'main-1', name: 'Nebula', agentName: 'Nebula' }],
    config: OPEN_CONFIG,
    messages: [],
  });

  // 打开联系人面板（即使未登录 NebLink 也应展示本地 Bot）
  await s.page.click('#contacts-btn');
  await s.page.waitForSelector('.fm-bot-row[data-bot-id="b1"]', { timeout: 8000 });

  // 1. 打开资料卡
  await s.page.click('.fm-bot-row[data-bot-id="b1"] .fm-row-action-btn');
  await s.page.waitForSelector('.bot-profile-modal', { timeout: 8000 });
  const hasEditBtn = (await s.page.locator('.bot-profile-modal button', { hasText: '编辑资料' }).count()) === 1;
  const hasAddPluginBtn = (await s.page.locator('.bot-profile-modal button', { hasText: '+ 添加插件' }).count()) === 1;
  ok('P1 资料卡展示编辑入口与添加插件入口', hasEditBtn && hasAddPluginBtn);

  // 2. 点击「编辑资料」→ 改名称/介绍/模型、增删插件 → 保存
  await s.page.locator('.bot-profile-modal button', { hasText: '编辑资料' }).click();
  await s.page.waitForSelector('.bot-edit-modal', { timeout: 8000 });
  await s.page.waitForSelector('.bot-edit-modal input[type="checkbox"][value="imagegen"]', { timeout: 8000 });

  await s.page.locator('.bot-edit-modal input[type="text"]').first().fill('图像与日程助手');
  await s.page.locator('.bot-edit-modal textarea.bot-textarea').fill('负责日程安排并可生成配图。');
  await s.page.locator('.bot-edit-modal select.bot-select').selectOption('mock/model-b');
  // 保留 ptc-python，新增勾选 imagegen
  await s.page.locator('.bot-edit-modal input[type="checkbox"][value="imagegen"]').check();

  await s.page.locator('.bot-edit-modal button', { hasText: '保存修改' }).click();
  await s.page.waitForSelector('.bot-profile-modal', { timeout: 8000 });

  const lastPut = putPayloads[putPayloads.length - 1];
  ok(
    'P2 编辑保存发出 PUT /api/bots/b1 且载荷包含名称/介绍/模型/插件',
    lastPut
      && lastPut.name === '图像与日程助手'
      && lastPut.intro === '负责日程安排并可生成配图。'
      && lastPut.modelRef === 'mock/model-b'
      && Array.isArray(lastPut.plugins)
      && lastPut.plugins.includes('ptc-python')
      && lastPut.plugins.includes('imagegen'),
    JSON.stringify(lastPut)
  );

  const profileText = await s.page.locator('.bot-profile-modal').textContent();
  ok(
    'P3 保存后资料卡即时刷新新名称、介绍、模型与两个插件',
    (profileText || '').includes('图像与日程助手')
      && (profileText || '').includes('负责日程安排并可生成配图。')
      && (profileText || '').includes('mock/model-b')
      && (profileText || '').includes('ptc-python')
      && (profileText || '').includes('imagegen')
  );

  // 3. 在资料卡内直接点击 chip 上的 × 移除 ptc-python
  await s.page.locator('.bot-profile-modal button[aria-label="移除插件 ptc-python"]').click();
  await settle(s.page, 300);
  const putAfterRemove = putPayloads[putPayloads.length - 1];
  const profileAfterRemove = await s.page.locator('.bot-profile-modal').textContent();
  ok(
    'P4 资料卡内联移除插件成功并刷新资料卡',
    putAfterRemove
      && Array.isArray(putAfterRemove.plugins)
      && !putAfterRemove.plugins.includes('ptc-python')
      && putAfterRemove.plugins.includes('imagegen')
      && !(profileAfterRemove || '').includes('ptc-python')
      && (profileAfterRemove || '').includes('imagegen'),
    JSON.stringify(putAfterRemove)
  );

  // 4. 手机 390x844 下打开编辑弹窗无横向溢出
  await s.page.setViewportSize({ width: 390, height: 844 });
  await s.page.locator('.bot-profile-modal button', { hasText: '编辑资料' }).click();
  await s.page.waitForSelector('.bot-edit-modal', { timeout: 8000 });
  const mobileBox = await s.page.evaluate(() => {
    const m = document.querySelector('.bot-edit-modal');
    if (!m) return null;
    const r = m.getBoundingClientRect();
    return { width: r.width, left: r.left, right: r.right, vw: window.innerWidth, scrollW: m.scrollWidth, clientW: m.clientWidth };
  });
  ok(
    'P5 手机端 390px 编辑弹窗不溢出视口',
    !!mobileBox && mobileBox.left >= 0 && mobileBox.right <= mobileBox.vw + 1 && mobileBox.scrollW <= mobileBox.clientW + 2,
    JSON.stringify(mobileBox)
  );

  ok('P6 页面无 JS 异常', s.errors.length === 0, s.errors.join('; '));
  await s.close();
  console.log(`bot-profile-edit: ${checks} assertions passed`);
} finally {
  await browser.close();
}
