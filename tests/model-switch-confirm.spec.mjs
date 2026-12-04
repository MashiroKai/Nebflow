// model-switch-confirm.spec.mjs — 设置页切换模型确认弹窗验收（第 3 步 + 第 4 步零端口静态 harness）
//
// 判据：
//   ① 切换设置页模型选择器弹出中性确认窗（#delete-box.confirm-neutral），展示当前运行中任务数；
//      弹出期间原选择器保持 disabled 防重复提交，默认焦点落在取消键（#delete-cancel）；
//   ② 取消（点取消键 / Esc / 遮罩 / 手机返回）关闭弹窗、不发 PUT、选择器回滚原值（含 follower
//      follow 态回滚为 ''）、重新启用并恢复焦点；
//   ③ 「仅新派发」（#delete-confirm）发送 PUT applyToRunning: false；
//   ④ 「同时切换在跑任务」（#delete-alt）发送 PUT applyToRunning: true；
//   ⑤ PUT 失败时通过权威刷新回滚为服务端当前值并重新启用；
//   ⑥ 桌面（1280×800）与手机（390×844）亮/暗四象限均正常渲染，产出 4 张截图到 SHOTS_DIR。
//
// 运行：node tests/model-switch-confirm.spec.mjs
// 可选 env：PORT=0、SHOTS_DIR=D:/stand-tmp/stand-model-switch-confirm-20261204、HEADLESS=0

import { chromium } from 'playwright-core';
import { createServer } from 'node:http';
import { readFileSync, mkdirSync } from 'node:fs';
import { dirname, join, resolve, extname } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const ROOT = resolve(HERE, '..');
const WEB_DIR = resolve(process.env.WEB_DIR || resolve(ROOT, 'src/main/resources/web'));
const PORT = Number(process.env.PORT ?? 0);
const SHOTS_DIR = process.env.SHOTS_DIR || 'D:/stand-tmp/stand-model-switch-confirm-20261204';
const SID = 'msc-root-session';
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
mkdirSync(SHOTS_DIR, { recursive: true });

let failures = 0;
const ok = (name, cond, extra = '') => {
  console.log(`${cond ? 'PASS' : 'FAIL'}  ${name}${extra ? '  — ' + extra : ''}`);
  if (!cond) failures++;
};

const PROVIDERS = {
  zhipu: { baseUrl: 'https://open.bigmodel.cn/api/paas/v4/', apiKey: '***', protocol: 'openai', models: [{ id: 'glm-5.3-flash' }] },
  kimi: { baseUrl: 'https://api.moonshot.cn/v1/', apiKey: '***', protocol: 'openai', models: [{ id: 'kimi-for-coding' }] },
};
const MIME = {
  '.html': 'text/html; charset=utf-8', '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css', '.json': 'application/json', '.svg': 'image/svg+xml',
};

const webServer = createServer((req, res) => {
  const p0 = decodeURIComponent(new URL(req.url, 'http://127.0.0.1').pathname);
  const p = p0 === '/' ? '/index.html' : p0;
  if (p.startsWith('/api/')) { res.writeHead(200, { 'Content-Type': 'application/json' }); res.end('{}'); return; }
  const file = join(WEB_DIR, p);
  if (!file.startsWith(WEB_DIR)) { res.writeHead(403); res.end(); return; }
  try {
    res.writeHead(200, { 'Content-Type': MIME[extname(file)] || 'application/octet-stream' });
    res.end(readFileSync(file));
  } catch { res.writeHead(404); res.end('not found'); }
});
await new Promise((r) => webServer.listen(PORT, '127.0.0.1', r));
const actualPort = webServer.address().port;
const BASE = `http://127.0.0.1:${actualPort}`;

async function setupPage(browser, { viewport, colorScheme, locale = 'zh-CN' }) {
  const sim = {
    chains: {
      Nebula: { preferred: 'zhipu/glm-5.3-flash', fallbacks: [] },
      kernel: null,
      'project-dispatcher': null,
      node: null,
      subagent: null,
    },
    runningCounts: { Nebula: 3, kernel: 0, 'project-dispatcher': 1, node: 0, subagent: 2 },
    puts: [],
    failRole: null,
    mode: 'follow',
  };
  const ctx = await browser.newContext({ viewport, colorScheme });
  await ctx.addInitScript(({ loc, scheme }) => {
    localStorage.setItem('nebflow_token', 't');
    localStorage.setItem('neblink_token', 't');
    localStorage.setItem('nebflow_locale', loc);
    localStorage.setItem('neblink_locale', loc);
    localStorage.setItem('nebflow_theme', scheme);
    localStorage.setItem('stand_sw', '0');
  }, { loc: locale, scheme: colorScheme });
  const page = await ctx.newPage();
  const errors = [];
  page.on('pageerror', (e) => errors.push(`pageerror: ${String(e.message || e).slice(0, 200)}`));
  page.on('console', (m) => { if (m.type() === 'error') errors.push(`console: ${m.text().slice(0, 200)}`); });

  await page.route('**/agents/*/agent.json', (r) => r.fulfill({ json: {} }));
  await page.route('**/api/**', (r) => {
    const p = decodeURIComponent(new URL(r.request().url()).pathname);
    if (p === '/api/model-rules/mode') {
      sim.mode = r.request().postDataJSON().mode;
      return r.fulfill({ json: { mode: sim.mode } });
    }
    if (p === '/api/model-rules') {
      return r.fulfill({ json: { mode: sim.mode, source: '', diagram: { nodes: [] } } });
    }
    if (p === '/api/sessions') {
      return r.fulfill({ json: { sessions: [{ id: SID, name: 'root', agentName: 'Nebula' }], activeId: SID } });
    }
    if (p.startsWith(`/api/sessions/${SID}/history`)) {
      return r.fulfill({ json: { messages: [], total: 0, sessionId: SID } });
    }
    if (/\/api\/agents\/[^/]+\/model$/.test(p)) {
      const role = decodeURIComponent(p.split('/')[3]);
      if (r.request().method() === 'PUT') {
        if (sim.failRole === role) {
          return r.fulfill({ status: 500, json: { error: 'Injected failure' } });
        }
        const body = r.request().postDataJSON();
        sim.puts.push({ role, ...body });
        sim.chains[role] = body && body.model ? body.model : null;
      }
      const own = sim.chains[role];
      const effective = own || sim.chains.Nebula;
      return r.fulfill({
        json: {
          mode: own ? 'explicit' : 'follow',
          chain: own,
          effectiveChain: effective,
          resolvedFrom: own ? 'own-chain' : 'nebula-chain',
          current: effective.preferred,
          settable: true,
          runningCount: sim.runningCounts[role] ?? 0,
        },
      });
    }
    return r.fulfill({ json: {} });
  });
  await page.routeWebSocket(/\/ws/, (ws) => {
    const sendConfig = () => ws.send(JSON.stringify({
      type: 'configData', configured: true, onboarding: 'done', models: [], defaults: {},
      config: JSON.stringify({ llm: { providers: PROVIDERS } }),
    }));
    sendConfig();
    ws.send(JSON.stringify({ type: 'serverConfig', version: '1.4.0', streamTimeoutMs: 600000 }));
    ws.send(JSON.stringify({ type: 'sessionList', sessions: [{ id: SID, name: 'root', agentName: 'Nebula' }], folders: [], activeId: SID }));
    ws.onMessage((raw) => {
      let m; try { m = JSON.parse(raw); } catch { return; }
      if (m.type === 'ping') ws.send(JSON.stringify({ type: 'pong' }));
      if (m.type === 'getConfig') sendConfig();
      if (m.type === 'getHistory') ws.send(JSON.stringify({ type: 'historyPage', sessionId: SID, messages: [], hasMore: false, offset: 0, total: 0 }));
    });
  });

  await page.goto(BASE + '/index.html');
  await page.waitForSelector('#activity-bar', { state: 'attached', timeout: 20000 });
  await sleep(500);
  if (viewport.width <= 600) {
    await page.locator('#mobile-dock .dock-key[data-dock="workbench"]').click();
    await page.waitForFunction(() => document.querySelector('.mobile-page[data-page="workbench"]')?.classList.contains('live'));
    await page.evaluate(async () => (await import('/js/mobile/navController.js')).pushPage('settings'));
    await page.waitForFunction(() => document.querySelector('.mobile-page[data-page="settings"]')?.classList.contains('live'));
  } else {
    await page.click('#settings-btn');
  }
  const disclosure = page.locator('#model-chain-section [data-settings-disclosure="models"]');
  if (await disclosure.getAttribute('aria-expanded') !== 'true') await disclosure.click();
  await page.waitForSelector('#model-chain-section-body [data-role="Nebula"] .mp-settings-role-model', { state: 'visible', timeout: 15000 });
  await sleep(300);
  return { ctx, page, sim, errors };
}

const browser = await chromium.launch({ headless: process.env.HEADLESS !== '0' });

// ── 1. 桌面亮色：核心交互全路径 ──
{
  const { ctx, page, sim, errors } = await setupPage(browser, { viewport: { width: 1280, height: 800 }, colorScheme: 'light' });
  const nebSelect = page.locator('#model-role-select-Nebula');
  const deleteBox = page.locator('#delete-box');
  const deleteCancel = page.locator('#delete-cancel');
  const deleteConfirm = page.locator('#delete-confirm');
  const deleteAlt = page.locator('#delete-alt');

  // 触发切换 → 弹出中性确认窗 + 展示受影响运行数 + 禁用选择器 + 默认焦点在取消键
  await nebSelect.selectOption('kimi/kimi-for-coding');
  await deleteBox.waitFor({ state: 'visible', timeout: 5000 });
  const modalState = await page.evaluate(() => ({
    neutral: document.querySelector('#delete-box')?.classList.contains('confirm-neutral'),
    msg: document.querySelector('#delete-msg')?.textContent || '',
    confirmText: document.querySelector('#delete-confirm')?.textContent || '',
    altText: document.querySelector('#delete-alt')?.textContent || '',
    altHidden: document.querySelector('#delete-alt')?.hidden,
    cancelText: document.querySelector('#delete-cancel')?.textContent || '',
    activeId: document.activeElement?.id || '',
    selectDisabled: document.querySelector('#model-role-select-Nebula')?.disabled,
  }));
  ok('桌面亮色：中性确认窗打开且展示运行数 3',
    modalState.neutral && modalState.msg.includes('3') && !modalState.altHidden &&
    modalState.confirmText === '仅新派发' && modalState.altText === '同时切换在跑任务' &&
    modalState.cancelText === '取消',
    JSON.stringify(modalState));
  ok('桌面亮色：默认焦点落在取消键且原选择器已禁用',
    modalState.activeId === 'delete-cancel' && modalState.selectDisabled === true,
    JSON.stringify(modalState));

  await page.screenshot({ path: join(SHOTS_DIR, 'desktop-light.png') });

  // 点取消键 → 关窗、零 PUT、回滚原值、启用、焦点回原选择器
  await deleteCancel.click();
  await deleteBox.waitFor({ state: 'hidden', timeout: 5000 });
  const afterCancel = await page.evaluate(() => ({
    val: document.querySelector('#model-role-select-Nebula')?.value,
    disabled: document.querySelector('#model-role-select-Nebula')?.disabled,
    activeId: document.activeElement?.id,
  }));
  ok('取消键关闭：零 PUT、回滚 zhipu/glm-5.3-flash、重新启用、焦点恢复',
    sim.puts.length === 0 && afterCancel.val === 'zhipu/glm-5.3-flash' &&
    afterCancel.disabled === false && afterCancel.activeId === 'model-role-select-Nebula',
    JSON.stringify(afterCancel));

  // Esc 关闭 → 回滚
  await nebSelect.selectOption('kimi/kimi-for-coding');
  await deleteBox.waitFor({ state: 'visible', timeout: 5000 });
  await page.keyboard.press('Escape');
  await deleteBox.waitFor({ state: 'hidden', timeout: 5000 });
  ok('Esc 关闭：零 PUT、回滚原值且重新启用',
    sim.puts.length === 0 && (await nebSelect.inputValue()) === 'zhipu/glm-5.3-flash' && !(await nebSelect.isDisabled()));

  // 开分开档测试 follower follow 态遮罩取消回滚为 ''
  const sw = page.locator('#model-chain-modes [data-rule-mode="slots"]');
  if (await sw.getAttribute('aria-checked') !== 'true') {
    await sw.click();
    await page.waitForSelector('#model-role-select-subagent', { state: 'visible', timeout: 5000 });
  }
  const subSelect = page.locator('#model-role-select-subagent');
  await subSelect.selectOption('kimi/kimi-for-coding');
  await deleteBox.waitFor({ state: 'visible', timeout: 5000 });
  await page.locator('#modal-overlay').click({ position: { x: 10, y: 10 } });
  await deleteBox.waitFor({ state: 'hidden', timeout: 5000 });
  ok('遮罩点击关闭：follower follow 态回滚为空字符串 ""',
    sim.puts.length === 0 && (await subSelect.inputValue()) === '' && !(await subSelect.isDisabled()));

  // 「仅新派发」→ PUT applyToRunning: false
  await nebSelect.selectOption('kimi/kimi-for-coding');
  await deleteBox.waitFor({ state: 'visible', timeout: 5000 });
  const putNewOnly = page.waitForResponse((r) => r.request().method() === 'PUT' && r.url().includes('/agents/Nebula/model'));
  await deleteConfirm.click();
  await putNewOnly;
  await deleteBox.waitFor({ state: 'hidden', timeout: 5000 });
  ok('「仅新派发」发送 PUT applyToRunning: false',
    sim.puts.length === 1 && sim.puts[0].role === 'Nebula' && sim.puts[0].applyToRunning === false &&
    sim.puts[0].model?.preferred === 'kimi/kimi-for-coding',
    JSON.stringify(sim.puts));

  // 「同时切换在跑任务」→ PUT applyToRunning: true
  await subSelect.selectOption('kimi/kimi-for-coding');
  await deleteBox.waitFor({ state: 'visible', timeout: 5000 });
  const putRunning = page.waitForResponse((r) => r.request().method() === 'PUT' && r.url().includes('/agents/subagent/model'));
  await deleteAlt.click();
  await putRunning;
  await deleteBox.waitFor({ state: 'hidden', timeout: 5000 });
  ok('「同时切换在跑任务」发送 PUT applyToRunning: true',
    sim.puts.length === 2 && sim.puts[1].role === 'subagent' && sim.puts[1].applyToRunning === true &&
    sim.puts[1].model?.preferred === 'kimi/kimi-for-coding',
    JSON.stringify(sim.puts));

  // PUT 失败 → 权威刷新回滚为 kimi/kimi-for-coding
  sim.failRole = 'Nebula';
  await nebSelect.selectOption('zhipu/glm-5.3-flash');
  await deleteBox.waitFor({ state: 'visible', timeout: 5000 });
  const failedPut = page.waitForResponse((r) => r.request().method() === 'PUT' && r.url().includes('/agents/Nebula/model'));
  await deleteConfirm.click();
  await failedPut;
  const reverted = await page.waitForFunction(
    () => {
      const el = document.querySelector('#model-role-select-Nebula');
      return el && el.value === 'kimi/kimi-for-coding' && !el.disabled;
    },
    null, { timeout: 5000 }
  ).then(() => true, () => false);
  ok('PUT 失败后权威刷新回滚且选择器重新启用', reverted);
  sim.failRole = null;

  const NOISE = /favicon|net::ERR|WebSocket|404|ResizeObserver loop|status of 500/i;
  ok('桌面亮色零意外 console/pageerror', errors.filter((e) => !NOISE.test(e)).length === 0, errors.join(' | '));
  await ctx.close();
}

// ── 2. 桌面暗色截图 ──
{
  const { ctx, page } = await setupPage(browser, { viewport: { width: 1280, height: 800 }, colorScheme: 'dark' });
  await page.locator('#model-role-select-Nebula').selectOption('kimi/kimi-for-coding');
  await page.locator('#delete-box').waitFor({ state: 'visible', timeout: 5000 });
  await sleep(150);
  await page.screenshot({ path: join(SHOTS_DIR, 'desktop-dark.png') });
  await ctx.close();
}

// ── 3. 手机亮色（390×844）+ 截图 + 返回/取消回滚 ──
{
  const { ctx, page, sim, errors } = await setupPage(browser, { viewport: { width: 390, height: 844 }, colorScheme: 'light' });
  const nebSelect = page.locator('#model-role-select-Nebula');
  await nebSelect.selectOption('kimi/kimi-for-coding');
  await page.locator('#delete-box').waitFor({ state: 'visible', timeout: 5000 });
  await sleep(150);
  const overflow = await page.evaluate(() => document.documentElement.scrollWidth > window.innerWidth);
  ok('手机亮色弹窗无横向溢出', !overflow);
  await page.screenshot({ path: join(SHOTS_DIR, 'mobile-light.png') });
  await page.locator('#delete-cancel').click();
  await page.locator('#delete-box').waitFor({ state: 'hidden', timeout: 5000 });
  ok('手机亮色取消后回滚原值', sim.puts.length === 0 && (await nebSelect.inputValue()) === 'zhipu/glm-5.3-flash');
  const NOISE = /favicon|net::ERR|WebSocket|404|ResizeObserver loop/i;
  ok('手机亮色零意外 console/pageerror', errors.filter((e) => !NOISE.test(e)).length === 0, errors.join(' | '));
  await ctx.close();
}

// ── 4. 手机暗色（390×844）截图 ──
{
  const { ctx, page } = await setupPage(browser, { viewport: { width: 390, height: 844 }, colorScheme: 'dark' });
  await page.locator('#model-role-select-Nebula').selectOption('kimi/kimi-for-coding');
  await page.locator('#delete-box').waitFor({ state: 'visible', timeout: 5000 });
  await sleep(150);
  await page.screenshot({ path: join(SHOTS_DIR, 'mobile-dark.png') });
  await ctx.close();
}

await browser.close();
webServer.close();
console.log(failures === 0 ? '\nALL PASS' : `\n${failures} FAIL`);
process.exit(failures ? 1 : 0);
