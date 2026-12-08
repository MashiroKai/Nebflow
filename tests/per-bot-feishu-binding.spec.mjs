// per-bot-feishu-binding.spec.mjs — 逐 Bot 飞书扫码极简绑定（零文本输入框）+ 亮/暗色实拍证据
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
  'D:/stand/stand/.stand/tmp/bot-feishu-qr-minimal-20261208/evidence'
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

function makeUnboundState() {
  return {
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
}

function makeBoundState(appId = 'cli_1234567890abcdef') {
  return {
    botId: initialBot.id,
    enabled: true,
    effectiveEnabled: true,
    verified: true,
    adapterRegistered: true,
    connected: true,
    appId,
    fields: {
      app_id: appId,
      app_secret_ref: '~/.stand/secrets/social-feishu-bot-feishu-1-app-secret',
      region: 'feishu',
    },
    secrets: { app_secret: { exists: true, modeOk: true, readable: true } },
    connection: { connected: true, fingerprintMatch: 'match', liveAppId: appId },
    bindError: null,
    health: null,
    isLegacyFallback: false,
  };
}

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

async function attachFeishuScanRoutes(page, stateRef) {
  await page.route('**/api/bots/bot-feishu-1/feishu', async (route) => {
    const method = route.request().method();
    if (method === 'GET') {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify(stateRef.feishu),
      });
      return;
    }
    if (method === 'DELETE') {
      stateRef.unbindCount++;
      stateRef.feishu = makeUnboundState();
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ ok: true, botId: initialBot.id }),
      });
      return;
    }
    await route.continue();
  });

  await page.route('**/api/bots/bot-feishu-1/feishu/scan-bind/begin', async (route) => {
    stateRef.beginCount++;
    stateRef.scanPhase = 'qr_ready';
    await route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify({ scanId: `scan-${stateRef.beginCount}`, state: 'starting' }),
    });
  });

  await page.route('**/api/bots/bot-feishu-1/feishu/scan-bind/status**', async (route) => {
    const url = new URL(route.request().url());
    const scanId = url.searchParams.get('scanId') || 'scan-1';
    if (stateRef.scanPhase === 'done') {
      stateRef.feishu = makeBoundState('cli_1234567890abcdef');
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ scanId, state: 'done', appId: 'cli_1234567890abcdef' }),
      });
      return;
    }
    await route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify({
        scanId,
        state: 'qr_ready',
        qrUrl: 'https://accounts.feishu.cn/open/verification?user_code=FEI-2026&from=sdk',
        userCode: 'FEI-2026',
        remainSec: 580,
      }),
    });
  });
}

async function assertZeroTextInputs(page, stage) {
  const count = await page.locator('.bot-feishu-section input[type="text"], .bot-feishu-section input[type="password"], .bot-feishu-section textarea').count();
  ok(`${stage}: zero text/password inputs in .bot-feishu-section`, count === 0, `count=${count}`);
}

const loaded = loadPlaywright();
const { browser } = await launchBrowser(loaded.mod.playwright || loaded.mod);

try {
  for (const theme of ['light', 'dark']) {
    const stateRef = {
      feishu: makeUnboundState(),
      beginCount: 0,
      unbindCount: 0,
      scanPhase: 'qr_ready',
    };

    const sess = await createSession(browser, {
      width: 1280,
      height: 860,
      deviceScaleFactor: 1,
      colorScheme: theme,
      locale: 'zh-CN',
      apiStubs: API_STUBS,
    });
    await attachFeishuScanRoutes(sess.page, stateRef);
    await sess.boot({
      sessionId: 'main-1',
      sessions: [{ id: 'main-1', name: 'Nebula', agentName: 'Nebula' }],
      config: OPEN_CONFIG,
      messages: [],
    });
    await settle(sess.page, 300);

    if (theme === 'light') {
      const socialBtnVisible = await sess.page.locator('#social-btn').isVisible();
      ok('D1 global #social-btn is hidden on desktop', !socialBtnVisible, `visible=${socialBtnVisible}`);
      const weixinCount = await sess.page.locator('#social-overlay [data-channel="weixin-ilink"], #social-overlay [data-channel="wechat"]').count();
      ok('D2 no wechat/weixin-ilink card in #social-overlay', weixinCount === 0, `count=${weixinCount}`);
    }

    await sess.page.evaluate(async (bot) => {
      const mod = await import('/js/botMode.js');
      mod.openBotProfileModal(bot);
    }, initialBot);
    await settle(sess.page, 300);

    // 1) Unbound minimal state
    const feishuSec = sess.page.locator('.bot-profile-modal .bot-feishu-section');
    ok(`[${theme}] S1 renders .bot-feishu-section`, await feishuSec.isVisible());
    await assertZeroTextInputs(sess.page, `[${theme}] S1-unbound`);
    const pillUnbound = await sess.page.locator('.bot-feishu-card .social-status-pill').textContent();
    ok(`[${theme}] S1 status pill is 未绑定`, pillUnbound?.trim() === '未绑定', `got=${pillUnbound}`);
    const scanBtn = sess.page.locator('.bot-feishu-scan-btn');
    ok(`[${theme}] S1 primary scan button visible`, await scanBtn.isVisible());
    await feishuSec.scrollIntoViewIfNeeded();
    await sess.page.screenshot({
      path: path.join(EVIDENCE_DIR, `desktop-bot-feishu-unbound-${theme}.png`),
    });

    // 2) Scanning QR code state
    await scanBtn.click();
    await settle(sess.page, 450);
    await assertZeroTextInputs(sess.page, `[${theme}] S2-scanning`);
    const qrCanvas = sess.page.locator('.bot-feishu-card .social-scan-canvas');
    ok(`[${theme}] S2 QR canvas rendered`, await qrCanvas.isVisible());
    const scanCode = await sess.page.locator('.bot-feishu-card [data-scan-code]').textContent();
    ok(`[${theme}] S2 userCode shown`, scanCode?.includes('FEI-2026'), `got=${scanCode}`);
    await feishuSec.scrollIntoViewIfNeeded();
    await sess.page.screenshot({
      path: path.join(EVIDENCE_DIR, `desktop-bot-feishu-scanning-${theme}.png`),
    });

    // 3) Bound concise state (scan completes on next poll)
    stateRef.scanPhase = 'done';
    await settle(sess.page, 2300);
    await assertZeroTextInputs(sess.page, `[${theme}] S3-bound`);
    const pillBound = await sess.page.locator('.bot-feishu-card .social-status-pill').textContent();
    ok(`[${theme}] S3 status pill updates to 已连接`, pillBound?.trim() === '已连接', `got=${pillBound}`);
    const boundText = await sess.page.locator('.bot-feishu-bound-info').textContent();
    ok(`[${theme}] S3 bound info shows appId and ready state`, boundText?.includes('cli_1234567890abcdef') && boundText?.includes('长连接已就绪'), `got=${boundText}`);
    ok(`[${theme}] S3 rescan & unbind buttons visible`, (await sess.page.locator('.bot-feishu-rescan-btn').isVisible()) && (await sess.page.locator('.bot-feishu-unbind-btn').isVisible()));
    await feishuSec.scrollIntoViewIfNeeded();
    await sess.page.screenshot({
      path: path.join(EVIDENCE_DIR, `desktop-bot-feishu-bound-${theme}.png`),
    });

    // 4) Unbind returns to unbound minimal state
    await sess.page.locator('.bot-feishu-unbind-btn').click();
    await settle(sess.page, 200);
    const confirmOk = sess.page.locator('#delete-confirm');
    if (await confirmOk.isVisible().catch(() => false)) {
      await confirmOk.click();
      await settle(sess.page, 300);
    }
    ok(`[${theme}] S4 DELETE /api/bots/:id/feishu called`, stateRef.unbindCount === 1, `unbindCount=${stateRef.unbindCount}`);
    const pillAfterUnbind = await sess.page.locator('.bot-feishu-card .social-status-pill').textContent();
    ok(`[${theme}] S4 returns to 未绑定`, pillAfterUnbind?.trim() === '未绑定', `got=${pillAfterUnbind}`);

    await sess.close();
  }

  // Mobile (body.mobile-layer): Feishu binding section strictly omitted
  const mob = await createSession(browser, {
    width: 390,
    height: 844,
    deviceScaleFactor: 1,
    mobile: true,
    colorScheme: 'light',
    locale: 'zh-CN',
    apiStubs: API_STUBS,
  });
  await mob.boot({
    sessionId: 'main-1',
    sessions: [{ id: 'main-1', name: 'Nebula', agentName: 'Nebula' }],
    config: OPEN_CONFIG,
    messages: [],
  });
  await settle(mob.page, 300);
  ok('M1 body.mobile-layer active', await mob.page.evaluate(() => document.body.classList.contains('mobile-layer')));
  await mob.page.evaluate(async (bot) => {
    const mod = await import('/js/botMode.js');
    mod.openBotProfileModal(bot);
  }, initialBot);
  await settle(mob.page, 300);
  const mobileFeishuCount = await mob.page.locator('.bot-feishu-section').count();
  ok('M2 mobile bot profile omits .bot-feishu-section', mobileFeishuCount === 0, `count=${mobileFeishuCount}`);
  await mob.close();

  console.log(`\nALL ${checks} CHECKS PASSED`);
} finally {
  await browser.close();
}
