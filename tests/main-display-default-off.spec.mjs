// main-display-default-off.spec.mjs — 「消息展示 › 事件注入消息 / 过程性文本」两开关的
// **缺省 = 关闭**语义闸（作者令 2026-11-26 18:40 网页控制台，逐字：「消息展示的事件注入
// 消息和过程性文本要默认关闭」）。
//
// 修前语义（feat/base @ 5d3fcf665）：`localStorage.getItem(key(...)) === '0'` 才加 hide 类
// ⇒ **缺省（无值）＝显示**。本批把缺省档翻成隐藏，**行为面（开关本身、写入值、显式设置）
// 一律不动**——这正是「只改默认语义」的边界，也是本文件四条用例的分界线。
//
// 断言面（D = default-off；全部为 DOM/存储机械读数，不做「看起来像」判断）：
//   D1 缺省（键不存在）⇒ 两条 hide class 都在；设置面两开关初态 = 关（aria-checked=false）。
//   D2 显式开（'1'）⇒ hide class 不在；开关初态 = 开。
//   D3 显式关（'0'）⇒ hide class 在；开关初态 = 关（与 D1 同**结果**、不同**来源**：
//      D3 是显式事实，D1 是缺省事实——两者必须都成立，否则「缺省=关」是靠猜实现的）。
//   D4 存量兼容（老值各自保持原意）：历史写入只有 '1'/'0' 两种字符串，混合组合下
//      两条通道必须**各自**独立成立（blue='0' + nonReport='1' ⇒ 只 hide blue；反之亦然）。
//   D5 开关行为未变：缺省态点一次 ⇒ 显式开（'1' + hide 撤销）；再点 ⇒ 显式关（'0' +
//      hide 恢复）。写入口仍是 '1'/'0'，没有引入第三种值。
//
// 数据面 = 本地静态服务 + 空 WS 夹具，零后端、零 sbt。
// Run: npx playwright test tests/main-display-default-off.spec.mjs --workers=1

import { test, expect } from '@playwright/test';
import { readFileSync } from 'node:fs';
import { join, dirname, extname, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const WEB = join(dirname(fileURLToPath(import.meta.url)), '..', 'src', 'main', 'resources', 'web');
const MIME = {
  '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css',
  '.svg': 'image/svg+xml', '.png': 'image/png', '.ico': 'image/x-icon',
  '.json': 'application/json', '.woff2': 'font/woff2', '.woff': 'font/woff', '.ttf': 'font/ttf',
};
const ROOT_SID = 'mddo-root-session';

/** 两开关的存储键后缀（实际键 = `<brand>_<suffix>`，由 branding.js 的 key() 生成）。 */
const SUFFIXES = { blue: 'mainBlueMessages', nonReport: 'mainNonReport' };

async function serveApp(page) {
  await page.route('**/*', (route) => {
    const url = new URL(route.request().url());
    let p = decodeURIComponent(url.pathname);
    if (p === '/') p = '/index.html';
    if (p.startsWith('/api/') || p.startsWith('/agents/')) {
      return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
    }
    const file = normalize(join(WEB, p));
    if (!file.startsWith(WEB)) return route.fulfill({ status: 403, body: 'forbidden' });
    try {
      return route.fulfill({ status: 200, contentType: MIME[extname(file)] || 'application/octet-stream', body: readFileSync(file) });
    } catch {
      return route.fulfill({ status: 404, body: 'nf' });
    }
  });
  await page.routeWebSocket(/\/ws/, (ws) => {
    const sendConfig = () => ws.send(JSON.stringify({ type: 'configData', config: '{}', configured: true, onboarding: 'done' }));
    const sendSessions = () => ws.send(JSON.stringify({
      type: 'sessionList', sessions: [{ id: ROOT_SID, name: 'root', agentName: 'Nebula' }], folders: [], activeId: ROOT_SID,
    }));
    sendConfig();
    sendSessions();
    ws.onMessage((raw) => {
      let m; try { m = JSON.parse(raw); } catch { return; }
      if (m.type === 'getConfig') sendConfig();
      else if (m.type === 'getSessions' || m.type === 'listSessions') sendSessions();
      else if (m.type === 'getHistory') ws.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0 }));
    });
  });
}

/** 首屏（学习真实存储键前缀；此后所有播种都在 reload 之前做）。 */
async function boot(page) {
  await page.addInitScript(() => {
    localStorage.setItem('nebflow_token', 'e2e-token');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('stand_sw', '0');
  });
  await serveApp(page);
  await page.goto('http://localhost:1/');
  await page.waitForFunction(async (rootSid) => {
    const s = (await import('/js/state.js')).default;
    return s.activeSessionId === rootSid && s.ws && s.ws.readyState === 1;
  }, ROOT_SID, { timeout: 15000 });
  await page.waitForTimeout(200);
}

/** 真实存储键（= `<brand.lowerName>_<suffix>`，从页面取，不硬编码前缀）。 */
async function storageKeys(page) {
  return page.evaluate(async (suffixes) => {
    const { key } = await import('/js/branding.js');
    return { blue: key(suffixes.blue), nonReport: key(suffixes.nonReport) };
  }, SUFFIXES);
}

/** 播种 ⇒ reload ⇒ 读面（class + 设置开关初态）。 */
async function seedAndRead(page, seed) {
  const keys = await storageKeys(page);
  await page.evaluate(({ keys, seed }) => {
    for (const slot of ['blue', 'nonReport']) {
      const v = seed[slot];
      if (v === undefined) localStorage.removeItem(keys[slot]);
      else localStorage.setItem(keys[slot], v);
    }
  }, { keys, seed });
  await page.reload();
  await page.waitForFunction(async (rootSid) => {
    const s = (await import('/js/state.js')).default;
    return s.activeSessionId === rootSid && s.ws && s.ws.readyState === 1;
  }, ROOT_SID, { timeout: 15000 });
  await page.waitForTimeout(200);
  await page.click('#settings-btn');
  await page.waitForSelector('#settings-content .set-card', { timeout: 10000 });
  return page.evaluate(() => {
    const html = document.documentElement;
    const state = (id) => {
      const el = document.getElementById(id);
      if (!el) return { present: false };
      return { present: true, on: el.classList.contains('on'), aria: el.getAttribute('aria-checked') };
    };
    return {
      hideBlue: html.classList.contains('nf-hide-main-blue'),
      hideNonReport: html.classList.contains('nf-hide-main-non-report'),
      blueToggle: state('toggle-main-blue-messages'),
      nonReportToggle: state('toggle-main-non-report'),
      stored: {
        blue: localStorage.getItem(Object.keys(localStorage).find((k) => k.endsWith('mainBlueMessages')) || ''),
        nonReport: localStorage.getItem(Object.keys(localStorage).find((k) => k.endsWith('mainNonReport')) || ''),
      },
    };
  });
}

test('D1 缺省（无值）⇒ 两条 hide class 都在、设置开关初态为关', async ({ page }) => {
  await boot(page);
  const r = await seedAndRead(page, { blue: undefined, nonReport: undefined });
  expect(r.hideBlue, '缺省必须隐藏事件注入消息').toBe(true);
  expect(r.hideNonReport, '缺省必须隐藏过程性文本').toBe(true);
  expect(r.blueToggle, '设置面开关必须存在').toMatchObject({ present: true, on: false, aria: 'false' });
  expect(r.nonReportToggle).toMatchObject({ present: true, on: false, aria: 'false' });
  // 缺省不得被读成「用户显式关」以外的东西：读取不得写回存储（不生产假事实）。
  expect(r.stored).toEqual({ blue: null, nonReport: null });
});

test('D2 显式开启（\'1\'）⇒ 不隐藏、开关为开', async ({ page }) => {
  await boot(page);
  const r = await seedAndRead(page, { blue: '1', nonReport: '1' });
  expect(r.hideBlue).toBe(false);
  expect(r.hideNonReport).toBe(false);
  expect(r.blueToggle).toMatchObject({ present: true, on: true, aria: 'true' });
  expect(r.nonReportToggle).toMatchObject({ present: true, on: true, aria: 'true' });
});

test('D3 显式关闭（\'0\'）⇒ 隐藏、开关为关', async ({ page }) => {
  await boot(page);
  const r = await seedAndRead(page, { blue: '0', nonReport: '0' });
  expect(r.hideBlue).toBe(true);
  expect(r.hideNonReport).toBe(true);
  expect(r.blueToggle).toMatchObject({ present: true, on: false, aria: 'false' });
  expect(r.nonReportToggle).toMatchObject({ present: true, on: false, aria: 'false' });
});

test('D4 存量兼容：老值各自保持原意（混合组合逐通道独立成立）', async ({ page }) => {
  await boot(page);
  // 老用户：显式关掉注入、保留过程文本。
  const a = await seedAndRead(page, { blue: '0', nonReport: '1' });
  expect(a.hideBlue, "blue='0' ⇒ 隐藏").toBe(true);
  expect(a.hideNonReport, "nonReport='1' ⇒ 显示").toBe(false);
  expect(a.blueToggle.on).toBe(false);
  expect(a.nonReportToggle.on).toBe(true);
  // 反向组合：显式开注入、关掉过程文本。
  const b = await seedAndRead(page, { blue: '1', nonReport: '0' });
  expect(b.hideBlue, "blue='1' ⇒ 显示").toBe(false);
  expect(b.hideNonReport, "nonReport='0' ⇒ 隐藏").toBe(true);
  expect(b.blueToggle.on).toBe(true);
  expect(b.nonReportToggle.on).toBe(false);
});

test('D5 开关行为未变：缺省态点开 ⇒ 显式 \'1\' 且隐藏撤销；再点 ⇒ 显式 \'0\' 且隐藏恢复', async ({ page }) => {
  await boot(page);
  const keys = await storageKeys(page);
  await page.evaluate(({ keys }) => {
    localStorage.removeItem(keys.blue);
    localStorage.removeItem(keys.nonReport);
  }, { keys });
  await page.reload();
  await page.waitForFunction(async (rootSid) => {
    const s = (await import('/js/state.js')).default;
    return s.activeSessionId === rootSid && s.ws && s.ws.readyState === 1;
  }, ROOT_SID, { timeout: 15000 });
  await page.click('#settings-btn');
  await page.waitForSelector('#settings-content .set-card', { timeout: 10000 });
  // 「消息展示」是折叠组（默认收起）——展开后才可点开关（D1–D4 只读 class/aria，
  // 隐藏元素同样可读，故那四条不展开也不影响判据）。
  await page.click('#message-display-entry');
  await page.waitForSelector('#toggle-main-blue-messages', { state: 'visible', timeout: 5000 });
  const read = () => page.evaluate(({ keys }) => ({
    hideBlue: document.documentElement.classList.contains('nf-hide-main-blue'),
    on: document.getElementById('toggle-main-blue-messages')?.classList.contains('on'),
    aria: document.getElementById('toggle-main-blue-messages')?.getAttribute('aria-checked'),
    stored: localStorage.getItem(keys.blue),
  }), { keys });

  expect(await read(), '起点 = 缺省关').toMatchObject({ hideBlue: true, on: false, aria: 'false', stored: null });
  await page.click('#toggle-main-blue-messages');
  expect(await read(), '点开 ⇒ 显式开（写 \'1\'，隐藏撤销）').toMatchObject({ hideBlue: false, on: true, aria: 'true', stored: '1' });
  await page.click('#toggle-main-blue-messages');
  expect(await read(), '再点 ⇒ 显式关（写 \'0\'，隐藏恢复）').toMatchObject({ hideBlue: true, on: false, aria: 'false', stored: '0' });
});
