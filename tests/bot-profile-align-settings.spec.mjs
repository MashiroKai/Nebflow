// bot-profile-align-settings.spec.mjs — Bot 资料页精简字段（去权限默认/主模型/思考模式，保留后台智能体默认模型）+ 对齐设置页 IMG_2478（桌面 + 390px 手机深浅色 + 子内页导航）
import { mkdirSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { loadPlaywright, createSession, launchBrowser, settle } from '../scripts/lib/visual-harness.mjs';

const ROOT_DIR = join(dirname(fileURLToPath(import.meta.url)), '..');
const EVIDENCE_DIR = join(ROOT_DIR, '..', '..', 'tmp', 'task-bot-profile-align-settings-20261211', 'evidence');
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
    subagentModelRef: '',
    safetyMode: 'auto-edits',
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
    subagentModelRef: '',
    safetyMode: 'confirm-edits',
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
        { name: 'stand-dev', type: 'project', description: '项目工程插件' },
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
    page.route('**/api/bots/*/feishu', async (route) => {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ enabled: false, verified: false, connected: false, fields: {} }),
      });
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
          ...(Object.prototype.hasOwnProperty.call(body, 'subagentModelRef') ? { subagentModelRef: body.subagentModelRef } : {}),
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
      if (url.pathname.endsWith('/profile') || url.pathname.endsWith('/feishu')) {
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
          ...(Object.prototype.hasOwnProperty.call(body, 'subagentModelRef') ? { subagentModelRef: body.subagentModelRef } : {}),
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

async function assertProfileFieldsAndLayout(page, scopeSel, labelPrefix) {
  const res = await page.evaluate((sel) => {
    const scope = document.querySelector(sel);
    if (!scope) return { found: false };
    const text = scope.textContent || '';
    const hasSafetyPicker = !!scope.querySelector('.bot-profile-safety-picker');
    const hasMainModelPicker = !!scope.querySelector('.bot-profile-model-picker');
    const hasSubagentPicker = !!scope.querySelector('.bot-profile-subagent-model-picker');
    const hasPinToggle = !!scope.querySelector('[data-bot-toggle="pinned"]');
    const hasIntroNav = !!scope.querySelector('.bot-profile-intro-nav');
    const hasSoulNav = !!scope.querySelector('.bot-profile-soul-nav');
    const hasFeishuNav = !!scope.querySelector('.bot-profile-feishu-nav');

    const rowChecks = [];
    for (const row of scope.querySelectorAll('.bot-profile-row')) {
      const label = row.querySelector('.set-row-label');
      const ctrl = row.querySelector('.set-row-ctrl');
      if (!label || !ctrl) continue;
      const lr = label.getBoundingClientRect();
      const cr = ctrl.getBoundingClientRect();
      const lCenterY = (lr.top + lr.bottom) / 2;
      const cCenterY = (cr.top + cr.bottom) / 2;
      rowChecks.push({
        label: label.textContent?.trim(),
        inlineAligned: Math.abs(lCenterY - cCenterY) <= 12 && cr.left >= lr.left,
        dy: Math.round(Math.abs(lCenterY - cCenterY)),
      });
    }
    const overflowX = scope.scrollWidth > scope.clientWidth + 2;
    return {
      found: true,
      hasSafetyPicker,
      hasMainModelPicker,
      hasSubagentPicker,
      hasPinToggle,
      hasIntroNav,
      hasSoulNav,
      hasFeishuNav,
      hasSafetyText: text.includes('默认权限') || text.includes('安全模式'),
      hasMainModelText: text.includes('Bot 默认模型'),
      hasThinkingText: text.includes('思考模式'),
      rowChecks,
      overflowX,
    };
  }, scopeSel);

  ok(`${labelPrefix} 容器存在`, res.found);
  ok(`${labelPrefix} 无权限默认选项`, !res.hasSafetyPicker && !res.hasSafetyText, JSON.stringify(res));
  ok(`${labelPrefix} 无主模型选择器`, !res.hasMainModelPicker && !res.hasMainModelText, JSON.stringify(res));
  ok(`${labelPrefix} 无思考模式配置`, !res.hasThinkingText);
  ok(`${labelPrefix} 保留后台智能体默认模型`, res.hasSubagentPicker);
  ok(`${labelPrefix} 置顶聊天 Toggle 存在`, res.hasPinToggle);
  ok(`${labelPrefix} 子内页入口行完整`, res.hasIntroNav && res.hasSoulNav && res.hasFeishuNav);
  ok(`${labelPrefix} 无水平溢出`, !res.overflowX);
  ok(
    `${labelPrefix} 所有行左右同排对齐`,
    res.rowChecks.length >= 4 && res.rowChecks.every((r) => r.inlineAligned),
    JSON.stringify(res.rowChecks)
  );
}

const loaded = loadPlaywright();
const { browser } = await launchBrowser(loaded.mod.playwright || loaded.mod);
try {
  // ── 1. Desktop Dark Session ─────────────────────────────────────────────────
  const ds = await createSession(browser, {
    width: 1280,
    height: 860,
    colorScheme: 'dark',
    locale: 'zh-CN',
    apiStubs: API_STUBS,
  });
  await installDynamicRoutes(ds.page);
  await ds.boot({
    sessionId: 'main-1',
    sessions: [{ id: 'main-1', name: 'Nebula', agentName: 'Nebula' }],
    config: OPEN_CONFIG,
    messages: [],
  });

  await ds.page.click('#contacts-btn');
  await ds.page.waitForSelector('.fm-bot-row[data-bot-id="bot-custom"] .bot-avatar-clickable', { timeout: 8000 });
  await ds.page.click('.fm-bot-row[data-bot-id="bot-custom"] .bot-avatar-clickable');
  await ds.page.waitForSelector('.bot-profile-modal', { timeout: 8000 });
  await settle(ds.page, 350);

  await assertProfileFieldsAndLayout(ds.page, '.bot-profile-modal', '桌面深色(自定义Bot)');
  await ds.page.screenshot({ path: join(EVIDENCE_DIR, 'desktop-dark-bot-profile.png') });

  // Navigate to 人设 / 介绍 subpage
  await ds.page.click('.bot-profile-intro-nav');
  await ds.page.waitForSelector('.bot-profile-subpage-panel[data-bot-subpage="intro"]', { timeout: 5000 });
  await settle(ds.page, 200);
  await ds.page.fill('.bot-profile-intro-input', '更新后的专业人设描述');
  await ds.page.click('.bot-subpage-back-btn');
  await ds.page.waitForSelector('.bot-profile-modal:not([hidden])', { timeout: 5000 });
  const introVal = await ds.page.locator('.bot-profile-intro-nav .set-nav-val').textContent();
  ok('桌面子内页返回后人设摘要同步', (introVal || '').includes('更新后的专业人设描述'), introVal || '');

  // Navigate to Soul.md subpage & toggle source/preview
  await ds.page.click('.bot-profile-soul-nav');
  await ds.page.waitForSelector('.bot-profile-subpage-panel[data-bot-subpage="soul"]', { timeout: 5000 });
  await ds.page.waitForSelector('#bot-profile-source-fab', { timeout: 5000 });
  await settle(ds.page, 200);
  await ds.page.screenshot({ path: join(EVIDENCE_DIR, 'desktop-dark-bot-subpage-soul.png') });
  await ds.page.click('#bot-profile-source-fab');
  await ds.page.waitForSelector('.bot-profile-soul-input', { timeout: 5000 });
  await ds.page.fill('.bot-profile-soul-input', '# PsCube Soul\n已更新的 Soul 内容。');
  await ds.page.click('.bot-subpage-back-btn');
  await ds.page.waitForSelector('.bot-profile-modal:not([hidden])', { timeout: 5000 });

  // Navigate to 飞书绑定 subpage
  await ds.page.click('.bot-profile-feishu-nav');
  await ds.page.waitForSelector('.bot-profile-subpage-panel[data-bot-subpage="feishu"]', { timeout: 5000 });
  await settle(ds.page, 200);
  await ds.page.click('.bot-subpage-back-btn');
  await ds.page.waitForSelector('.bot-profile-modal:not([hidden])', { timeout: 5000 });

  // Change 后台智能体默认模型 and save (cascaded group -> option)
  await ds.page.click('.bot-profile-subagent-model-picker .stand-select-trigger');
  await ds.page.waitForSelector('.stand-select-menu', { timeout: 5000 });
  const groupBtn = ds.page.locator('.stand-select-menu .stand-select-group-item').first();
  if (await groupBtn.count()) await groupBtn.click();
  const modelOpt = ds.page.locator('.stand-select-menu .stand-select-item', { hasText: 'Mock Model B' }).first();
  await modelOpt.waitFor({ state: 'visible', timeout: 5000 });
  await modelOpt.click();
  await settle(ds.page, 150);

  await ds.page.click('.bot-profile-save-btn');
  await ds.page.waitForSelector('.bot-profile-modal', { state: 'detached', timeout: 8000 });

  ok('保存触发 PUT /api/bots/:id 与 /profile', putBotPayloads.length === 1 && putProfilePayloads.length === 1);
  const botBody = putBotPayloads[0].body;
  const profBody = putProfilePayloads[0].body;
  ok(
    '保存 payload 不含 modelRef 与 safetyMode（不清空既有后端配置）',
    !Object.prototype.hasOwnProperty.call(botBody, 'modelRef')
      && !Object.prototype.hasOwnProperty.call(botBody, 'safetyMode')
      && !Object.prototype.hasOwnProperty.call(profBody, 'modelRef')
      && !Object.prototype.hasOwnProperty.call(profBody, 'safetyMode'),
    JSON.stringify({ botBody, profBody })
  );
  ok(
    '保存 payload 正确携带 subagentModelRef',
    botBody.subagentModelRef === 'mock/model-b' && profBody.subagentModelRef === 'mock/model-b'
  );
  ok(
    '后端原有 modelRef 与 safetyMode 未被破坏',
    botsState[1].modelRef === 'mock/model-a' && botsState[1].safetyMode === 'confirm-edits'
  );

  // Also check default Bot on Desktop
  await ds.page.click('.fm-bot-row[data-bot-id="bot-spider"] .bot-avatar-clickable');
  await ds.page.waitForSelector('.bot-profile-modal', { timeout: 8000 });
  await settle(ds.page, 250);
  await assertProfileFieldsAndLayout(ds.page, '.bot-profile-modal', '桌面深色(默认Bot)');
  const defaultDelCount = await ds.page.locator('.bot-profile-delete-btn').count();
  ok('默认 Bot 不显示删除按钮', defaultDelCount === 0);
  await ds.page.click('.bot-profile-close-btn');
  await ds.page.waitForSelector('.bot-profile-modal', { state: 'detached', timeout: 5000 });
  await ds.close();

  // ── 2. Mobile 390px Dark Session (IMG_2478 comparison) ──────────────────────
  const ms = await createSession(browser, {
    width: 390,
    height: 844,
    colorScheme: 'dark',
    locale: 'zh-CN',
    apiStubs: API_STUBS,
  });
  await installDynamicRoutes(ms.page);
  await ms.boot({
    sessionId: 'main-1',
    sessions: [{ id: 'main-1', name: 'Nebula', agentName: 'Nebula' }],
    config: OPEN_CONFIG,
    messages: [],
  });

  await ms.page.evaluate(async () => {
    const { openBotProfileModal } = await import('/js/botMode.js');
    const res = await fetch('/api/bots');
    const data = await res.json();
    const bot = (data.bots || []).find((b) => b.id === 'bot-custom');
    if (bot) openBotProfileModal(bot);
  });
  await ms.page.waitForSelector('.mobile-subpage[data-subpage="bot-profile"]', { timeout: 8000 });
  await settle(ms.page, 400);

  await assertProfileFieldsAndLayout(ms.page, '.mobile-subpage[data-subpage="bot-profile"]', '手机390px深色(自定义Bot)');
  await ms.page.screenshot({ path: join(EVIDENCE_DIR, 'mobile-dark-bot-profile.png') });

  // Mobile subpages: Intro, Soul, Feishu
  await ms.page.click('.bot-profile-intro-nav');
  await ms.page.waitForSelector('.mobile-subpage[data-subpage="bot-profile-intro"]', { timeout: 5000 });
  await settle(ms.page, 250);
  await ms.page.screenshot({ path: join(EVIDENCE_DIR, 'mobile-dark-bot-subpage-intro.png') });
  await ms.page.click('.mobile-subpage[data-subpage="bot-profile-intro"] .mobile-back-btn');
  await ms.page.waitForSelector('.mobile-subpage[data-subpage="bot-profile-intro"]', { state: 'detached', timeout: 5000 });

  await ms.page.click('.bot-profile-soul-nav');
  await ms.page.waitForSelector('.mobile-subpage[data-subpage="bot-profile-soul"]', { timeout: 5000 });
  await settle(ms.page, 250);
  await ms.page.screenshot({ path: join(EVIDENCE_DIR, 'mobile-dark-bot-subpage-soul.png') });
  await ms.page.click('.mobile-subpage[data-subpage="bot-profile-soul"] .mobile-back-btn');
  await ms.page.waitForSelector('.mobile-subpage[data-subpage="bot-profile-soul"]', { state: 'detached', timeout: 5000 });

  await ms.page.click('.bot-profile-feishu-nav');
  await ms.page.waitForSelector('.mobile-subpage[data-subpage="bot-profile-feishu"]', { timeout: 5000 });
  await settle(ms.page, 250);
  await ms.page.screenshot({ path: join(EVIDENCE_DIR, 'mobile-dark-bot-subpage-feishu.png') });
  await ms.page.click('.mobile-subpage[data-subpage="bot-profile-feishu"] .mobile-back-btn');
  await ms.page.waitForSelector('.mobile-subpage[data-subpage="bot-profile-feishu"]', { state: 'detached', timeout: 5000 });
  await ms.close();

  // ── 3. Mobile 390px Light Session ─────────────────────────────────────────
  const msl = await createSession(browser, {
    width: 390,
    height: 844,
    colorScheme: 'light',
    locale: 'zh-CN',
    apiStubs: API_STUBS,
  });
  await installDynamicRoutes(msl.page);
  await msl.boot({
    sessionId: 'main-1',
    sessions: [{ id: 'main-1', name: 'Nebula', agentName: 'Nebula' }],
    config: OPEN_CONFIG,
    messages: [],
  });
  await msl.page.evaluate(async () => {
    const { openBotProfileModal } = await import('/js/botMode.js');
    const res = await fetch('/api/bots');
    const data = await res.json();
    const bot = (data.bots || []).find((b) => b.id === 'bot-spider');
    if (bot) openBotProfileModal(bot);
  });
  await msl.page.waitForSelector('.mobile-subpage[data-subpage="bot-profile"]', { timeout: 8000 });
  await settle(msl.page, 350);
  await assertProfileFieldsAndLayout(msl.page, '.mobile-subpage[data-subpage="bot-profile"]', '手机390px浅色(默认Bot)');
  await msl.page.screenshot({ path: join(EVIDENCE_DIR, 'mobile-light-bot-profile.png') });
  await msl.close();

  console.log(`\nALL PASSED (${checks} checks)`);
} finally {
  await browser.close();
}
