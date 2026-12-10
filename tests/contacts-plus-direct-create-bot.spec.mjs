// contacts-plus-direct-create-bot.spec.mjs — 联系人面板 + 按钮直接打开「创建 Bot」（桌面端 + 手机端，零多余选择菜单）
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

const API_STUBS = {
  '/api/neblink/status': {
    body: { loggedIn: false, relay: { available: false }, device: null, peers: [] },
  },
  '/api/models': {
    body: { models: [{ ref: 'mock/model-a', label: 'Mock Model A', provider: 'mock' }] },
  },
  '/api/projects': {
    body: { projects: [{ id: 'stand', name: 'stand', workspace: 'D:\\stand\\stand' }] },
  },
  '/api/plugins': {
    body: { plugins: [], rejected: [] },
  },
  '/api/bots': {
    body: { bots: [] },
  },
};

const loaded = loadPlaywright();
const { browser } = await launchBrowser(loaded.mod.playwright || loaded.mod);

try {
  // 1. 桌面端 zh-CN
  const sZh = await createSession(browser, {
    width: 1280,
    height: 800,
    colorScheme: 'light',
    locale: 'zh-CN',
    apiStubs: API_STUBS,
  });
  await sZh.boot({
    sessionId: 'main-1',
    sessions: [{ id: 'main-1', name: 'Nebula', agentName: 'Nebula' }],
    config: OPEN_CONFIG,
    messages: [],
  });

  await sZh.page.click('#contacts-btn');
  await sZh.page.waitForSelector('#panel-contacts.active', { timeout: 8000 });
  const fabBtnZh = sZh.page.locator('#panel-contacts .bot-fab-wrap[data-bot-fab="contacts"] .bot-fab-btn');
  await fabBtnZh.waitFor({ state: 'visible', timeout: 8000 });

  const metaZh = await fabBtnZh.evaluate((el) => ({
    title: el.getAttribute('title'),
    ariaLabel: el.getAttribute('aria-label'),
    hasPopup: el.hasAttribute('aria-haspopup'),
    hasExpanded: el.hasAttribute('aria-expanded'),
  }));
  ok(
    'D1 桌面端 zh-CN 联系人 + 按钮文案为「新建 Bot」且无菜单属性',
    metaZh.title === '新建 Bot' && metaZh.ariaLabel === '新建 Bot' && !metaZh.hasPopup && !metaZh.hasExpanded,
    JSON.stringify(metaZh),
  );

  await fabBtnZh.click();
  await sZh.page.waitForSelector('.bot-modal:not(.bot-profile-modal)', { timeout: 8000 });
  await settle(sZh.page, 150);

  const desktopMenuCount = await sZh.page.locator('.bot-fab-menu, .bot-fab-menu-item').count();
  ok('D2 桌面端点击 + 按钮直接弹出创建 Bot 弹窗，零选择菜单', desktopMenuCount === 0, `menuCount=${desktopMenuCount}`);
  ok('D3 桌面端 zh-CN 无 JS 异常', sZh.errors.length === 0, sZh.errors.join('; '));
  await sZh.close();

  // 2. 桌面端 en
  const sEn = await createSession(browser, {
    width: 1280,
    height: 800,
    colorScheme: 'light',
    locale: 'en-US',
    apiStubs: API_STUBS,
  });
  await sEn.page.addInitScript(() => {
    localStorage.setItem('stand_locale', 'en');
    localStorage.setItem('nebflow_locale', 'en');
  });
  await sEn.boot({
    sessionId: 'main-1',
    sessions: [{ id: 'main-1', name: 'Nebula', agentName: 'Nebula' }],
    config: OPEN_CONFIG,
    messages: [],
  });

  await sEn.page.click('#contacts-btn');
  await sEn.page.waitForSelector('#panel-contacts.active', { timeout: 8000 });
  const fabBtnEn = sEn.page.locator('#panel-contacts .bot-fab-wrap[data-bot-fab="contacts"] .bot-fab-btn');
  await fabBtnEn.waitFor({ state: 'visible', timeout: 8000 });

  const metaEn = await fabBtnEn.evaluate((el) => ({
    title: el.getAttribute('title'),
    ariaLabel: el.getAttribute('aria-label'),
  }));
  ok(
    'D4 桌面端 en 联系人 + 按钮文案为「Create Bot」',
    metaEn.title === 'Create Bot' && metaEn.ariaLabel === 'Create Bot',
    JSON.stringify(metaEn),
  );

  await fabBtnEn.click();
  await sEn.page.waitForSelector('.bot-modal:not(.bot-profile-modal)', { timeout: 8000 });
  const enMenuCount = await sEn.page.locator('.bot-fab-menu, .bot-fab-menu-item').count();
  ok('D5 桌面端 en 点击 + 按钮直接弹出创建 Bot 弹窗，零选择菜单', enMenuCount === 0, `menuCount=${enMenuCount}`);
  await sEn.close();

  // 3. 手机端 390×844 zh-CN
  const m = await createSession(browser, {
    width: 390,
    height: 844,
    colorScheme: 'light',
    locale: 'zh-CN',
    apiStubs: API_STUBS,
  });
  await m.boot({
    sessionId: 'main-1',
    sessions: [{ id: 'main-1', name: 'Nebula', agentName: 'Nebula' }],
    config: OPEN_CONFIG,
    messages: [],
  });

  await m.page.locator('#mobile-dock .dock-key[data-dock="contacts"]').click();
  const mobFabBtn = m.page.locator('.mobile-page[data-page="contacts"] .bot-fab-wrap[data-bot-fab="contacts"] .bot-fab-btn');
  await mobFabBtn.waitFor({ state: 'visible', timeout: 8000 });

  const metaMob = await mobFabBtn.evaluate((el) => ({
    title: el.getAttribute('title'),
    ariaLabel: el.getAttribute('aria-label'),
    hasPopup: el.hasAttribute('aria-haspopup'),
    hasExpanded: el.hasAttribute('aria-expanded'),
  }));
  ok(
    'M1 手机端联系人 + 按钮文案为「新建 Bot」且无菜单属性',
    metaMob.title === '新建 Bot' && metaMob.ariaLabel === '新建 Bot' && !metaMob.hasPopup && !metaMob.hasExpanded,
    JSON.stringify(metaMob),
  );

  await mobFabBtn.click();
  await m.page.waitForSelector('.mobile-subpage[data-subpage="bot-form"]', { timeout: 8000 });
  await settle(m.page, 150);

  const mobileMenuCount = await m.page.locator('.bot-fab-menu, .bot-fab-menu-item').count();
  ok('M2 手机端点击 + 按钮直接打开创建 Bot 子页，零选择菜单', mobileMenuCount === 0, `menuCount=${mobileMenuCount}`);
  ok('M3 手机端无 JS 异常', m.errors.length === 0, m.errors.join('; '));
  await m.close();

  console.log(`\nALL PASSED (${checks} checks)`);
} finally {
  await browser.close();
}
