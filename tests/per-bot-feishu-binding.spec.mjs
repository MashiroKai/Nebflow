// per-bot-feishu-binding.spec.mjs — 逐 Bot 飞书绑定（仅电脑端可见）+ 移除微信绑定入口 + 实拍证据
import fs from 'node:fs';
import path from 'node:path';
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

const EVIDENCE_DIR = path.resolve(
  'D:/stand/stand/.stand/tmp/feat-per-bot-feishu-binding-remove-wechat-20261208/evidence'
);
fs.mkdirSync(EVIDENCE_DIR, { recursive: true });

const OPEN_CONFIG = { llm: { providers: {} }, features: { friends: true, bot: true } };
const BOT_PATTERN = ['0111110', '1000001', '1010101', '1000001', '1011101', '1000001', '0111110'];

const initialBot = {
  id: 'bot-feishu-1',
  name: '日程小助手',
  avatar: { color: '#2563eb', pattern: BOT_PATTERN },
  intro: '负责日程安排与飞书消息同步。',
  plugins: ['ptc-python'],
  modelRef: 'mock/model-a',
  sessionId: 'bot-sess-1',
  createdAt: 1764600000000,
  updatedAt: 1764600000000,
  isDefault: false,
};

let feishuState = {
  botId: initialBot.id,
  enabled: false,
  effectiveEnabled: false,
  verified: false,
  adapterRegistered: false,
  connected: false,
  appId: null,
  fields: {},
  secrets: { app_secret: { exists: false, modeOk: false, readable: false } },
  connection: { connected: false, fingerprintMatch: 'unknown' },
  bindError: null,
  health: null,
  isLegacyFallback: false,
};

const savedPayloads = [];
let unbindCount = 0;

const API_STUBS = {
  '/api/neblink/status': {
    body: { loggedIn: false, relay: { available: false }, device: null, peers: [] },
  },
  '/api/models': {
    body: { models: [{ ref: 'mock/model-a', label: 'Mock Model A' }] },
  },
  '/api/plugins': {
    body: { plugins: [{ name: 'ptc-python', description: 'Python 受控沙箱执行环境' }], rejected: [] },
  },
  '/api/projects': {
    body: { projects: [{ name: 'stand', path: 'D:/stand/stand' }] },
  },
  '/api/bots': {
    body: { bots: [initialBot] },
  },
  '/api/bots/bot-feishu-1/profile': {
    body: { bot: initialBot, soul: '# 日程小助手\n专注于日程提醒。' },
  },
};

async function attachFeishuRoutes(page) {
  await page.route('**/api/bots/bot-feishu-1/feishu', async (route) => {
    const method = route.request().method();
    if (method === 'GET') {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify(feishuState),
      });
      return;
    }
    if (method === 'PUT' || method === 'POST') {
      const body = JSON.parse(route.request().postData() || '{}');
      savedPayloads.push(body);
      const fields = body.fields || {};
      feishuState = {
        ...feishuState,
        enabled: true,
        effectiveEnabled: true,
        verified: true,
        adapterRegistered: true,
        connected: true,
        appId: fields.app_id,
        fields: {
          app_id: fields.app_id,
          app_secret_ref: '~/.stand/secrets/social-feishu-bot-feishu-1-app-secret',
          region: fields.region || 'feishu',
          allowed_open_ids: fields.allowed_open_ids || '',
        },
        secrets: { app_secret: { exists: true, modeOk: true, readable: true } },
        connection: { connected: true, fingerprintMatch: 'match', liveAppId: fields.app_id },
      };
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ ok: true, probe: feishuState.secrets }),
      });
      return;
    }
    if (method === 'DELETE') {
      unbindCount++;
      feishuState = {
        ...feishuState,
        enabled: false,
        effectiveEnabled: false,
        verified: false,
        adapterRegistered: false,
        connected: false,
        appId: null,
        fields: {},
        secrets: { app_secret: { exists: false, modeOk: false, readable: false } },
        connection: { connected: false, fingerprintMatch: 'unknown' },
      };
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ ok: true, botId: initialBot.id }),
      });
      return;
    }
    await route.continue();
  });
}

const loaded = loadPlaywright();
const { browser } = await launchBrowser(loaded.mod.playwright || loaded.mod);

try {
  // 1. Desktop Light Theme: no WeChat entry, Bot profile shows Feishu binding, save works
  const deskLight = await createSession(browser, {
    width: 1280,
    height: 860,
    deviceScaleFactor: 1,
    colorScheme: 'light',
    locale: 'zh-CN',
    apiStubs: API_STUBS,
  });
  await attachFeishuRoutes(deskLight.page);
  await deskLight.boot({
    sessionId: 'main-1',
    sessions: [{ id: 'main-1', name: 'Nebula', agentName: 'Nebula' }],
    config: OPEN_CONFIG,
    messages: [],
  });
  await settle(deskLight.page, 300);

  const socialBtnVisible = await deskLight.page.locator('#social-btn').isVisible();
  ok('D1 global #social-btn is hidden on desktop', !socialBtnVisible, `visible=${socialBtnVisible}`);

  const weixinCardCount = await deskLight.page.locator('#social-overlay [data-channel="weixin-ilink"], #social-overlay [data-channel="wechat"]').count();
  ok('D2 no wechat/weixin-ilink card in #social-overlay', weixinCardCount === 0, `count=${weixinCardCount}`);

  // Open Bot profile modal
  await deskLight.page.evaluate(async (bot) => {
    const mod = await import('/js/botMode.js');
    mod.openBotProfileModal(bot);
  }, initialBot);
  await settle(deskLight.page, 300);

  const feishuSec = deskLight.page.locator('.bot-profile-modal .bot-feishu-section');
  ok('D3 desktop bot profile renders .bot-feishu-section', await feishuSec.isVisible());

  const initialStatus = await deskLight.page.locator('.bot-feishu-card .social-status-pill').textContent();
  ok('D4 initial feishu status is 未绑定', initialStatus?.trim() === '未绑定', `got=${initialStatus}`);

  // Fill and save Feishu binding
  await deskLight.page.locator('.bot-feishu-app-id').fill('cli_1234567890abcdef');
  await deskLight.page.locator('.bot-feishu-app-secret').fill('sec_test_1234567890');
  await deskLight.page.locator('.bot-feishu-allowed-ids').fill('ou_alpha, ou_beta');
  await deskLight.page.locator('.bot-feishu-save-btn').click();
  await settle(deskLight.page, 350);

  ok('D5 PUT /api/bots/:id/feishu called with fields', savedPayloads.length === 1 && savedPayloads[0].fields?.app_id === 'cli_1234567890abcdef');
  const afterSaveStatus = await deskLight.page.locator('.bot-feishu-card .social-status-pill').textContent();
  ok('D6 status pill updates to 已连接 after save', afterSaveStatus?.trim() === '已连接', `got=${afterSaveStatus}`);
  ok('D7 unbind button is visible when bound', await deskLight.page.locator('.bot-feishu-unbind-btn').isVisible());

  await deskLight.page.locator('.bot-feishu-section').scrollIntoViewIfNeeded();
  await deskLight.page.screenshot({
    path: path.join(EVIDENCE_DIR, 'desktop-bot-feishu-light.png'),
  });
  await deskLight.close();

  // 2. Desktop Dark Theme: verify bound state styling + unbind interaction
  const deskDark = await createSession(browser, {
    width: 1280,
    height: 860,
    deviceScaleFactor: 1,
    colorScheme: 'dark',
    locale: 'zh-CN',
    apiStubs: API_STUBS,
  });
  await attachFeishuRoutes(deskDark.page);
  await deskDark.boot({
    sessionId: 'main-1',
    sessions: [{ id: 'main-1', name: 'Nebula', agentName: 'Nebula' }],
    config: OPEN_CONFIG,
    messages: [],
  });
  await settle(deskDark.page, 300);

  await deskDark.page.evaluate(async (bot) => {
    const mod = await import('/js/botMode.js');
    mod.openBotProfileModal(bot);
  }, initialBot);
  await settle(deskDark.page, 350);

  await deskDark.page.locator('.bot-feishu-section').scrollIntoViewIfNeeded();
  await deskDark.page.screenshot({
    path: path.join(EVIDENCE_DIR, 'desktop-bot-feishu-dark.png'),
  });

  // Test unbind
  await deskDark.page.locator('.bot-feishu-unbind-btn').click();
  await settle(deskDark.page, 200);
  const confirmOk = deskDark.page.locator('#delete-confirm');
  if (await confirmOk.isVisible().catch(() => false)) {
    await confirmOk.click();
    await settle(deskDark.page, 300);
  }
  ok('D8 DELETE /api/bots/:id/feishu called on unbind', unbindCount === 1, `unbindCount=${unbindCount}`);
  const afterUnbindStatus = await deskDark.page.locator('.bot-feishu-card .social-status-pill').textContent();
  ok('D9 status returns to 未绑定 after unbind', afterUnbindStatus?.trim() === '未绑定', `got=${afterUnbindStatus}`);
  await deskDark.close();

  // 3. Mobile (body.mobile-layer): Feishu binding section strictly hidden / not rendered
  const mob = await createSession(browser, {
    width: 390,
    height: 844,
    deviceScaleFactor: 1,
    mobile: true,
    colorScheme: 'light',
    locale: 'zh-CN',
    apiStubs: API_STUBS,
  });
  await attachFeishuRoutes(mob.page);
  await mob.boot({
    sessionId: 'main-1',
    sessions: [{ id: 'main-1', name: 'Nebula', agentName: 'Nebula' }],
    config: OPEN_CONFIG,
    messages: [],
  });
  await settle(mob.page, 300);

  const hasMobileLayer = await mob.page.evaluate(() => document.body.classList.contains('mobile-layer'));
  ok('M1 body.mobile-layer is active on mobile', hasMobileLayer);

  await mob.page.evaluate(async (bot) => {
    const mod = await import('/js/botMode.js');
    mod.openBotProfileModal(bot);
  }, initialBot);
  await settle(mob.page, 300);

  const mobileFeishuCount = await mob.page.locator('.bot-feishu-section').count();
  ok('M2 mobile bot profile strictly hides/omits .bot-feishu-section', mobileFeishuCount === 0, `count=${mobileFeishuCount}`);

  await mob.page.screenshot({
    path: path.join(EVIDENCE_DIR, 'mobile-bot-profile-no-feishu.png'),
  });
  await mob.close();

  console.log(`\nALL ${checks} CHECKS PASSED`);
} finally {
  await browser.close();
}
