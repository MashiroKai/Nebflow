// mobile-search-jump.spec.mjs — 手机层「检索结果点击跳转」回归守卫。
//
// 契约（弹窗退场批① 2026-10-31 + 本批 2026-12-08）：手机层主会话点搜索结果 =
// act-and-exit —— 搜索页出栈、**回聊天根**（top='chat'）再定位高亮；不得退回
// 消息列表。回归背景：12-08 d3b4044f7 把手机端默认首页改为 'messages' 后，
// jumpToResult 的 goHome 腿把聊天页一并弹出 ⇒ 作者报障「点结果没跳转、直接
// 退出了」。修复 = popToPage('chat')（chatSearch.js）。本 spec 守住栈终态。
//
// Self-contained: route-intercepted static files + mocked REST/WS, no backend.
// Run: node tests/mobile-search-jump.spec.mjs        （手机层）
//      node tests/mobile-search-jump.spec.mjs desktop（桌面层对照）

import { chromium } from 'playwright-core';
import { readFileSync } from 'node:fs';
import { join, dirname, extname, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const WEB = join(dirname(fileURLToPath(import.meta.url)), '..', 'src', 'main', 'resources', 'web');
const MIME = { '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.svg': 'image/svg+xml', '.png': 'image/png', '.json': 'application/json', '.woff2': 'font/woff2' };
const DESKTOP = process.argv.includes('desktop');
const SID = 'jump-session-1';
const NOW = Date.now();
const HISTORY = [
  { type: 'user', text: '今天第一条普通消息 jump-marker', timestamp: NOW - 3600000 },
  { type: 'ai', text: '今天 AI 的回复', timestamp: NOW - 3500000 },
];

const checks = [];
function check(name, ok, extra = '') {
  checks.push({ name, ok });
  console.log(`${ok ? 'PASS' : 'FAIL'}  ${name}${extra ? '  — ' + extra : ''}`);
}

const browser = await chromium.launch();
const page = await (await browser.newContext({
  viewport: DESKTOP ? { width: 1440, height: 900 } : { width: 390, height: 844 },
})).newPage();
const pageErrors = [];
page.on('pageerror', (e) => pageErrors.push(e.message));
await page.addInitScript(() => {
  localStorage.setItem('nebflow_token', 'smoke-token');
  // 「主会话只看报告」偏好缺省隐藏非报告 AI 行（nf-hide-main-non-report）——
  // 与本回归无关的既有过滤；测试里显式打开，保证命中行可见可断言。
  localStorage.setItem('nebflow_mainNonReport', '1');
  localStorage.setItem('nebflow_mainBlueMessages', '1');
});

await page.route('**/*', (route) => {
  const url = new URL(route.request().url());
  let p = decodeURIComponent(url.pathname);
  if (p === '/') p = '/index.html';
  if (p === '/api/sessions') {
    return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ sessions: [{ id: SID, name: 'Jump', agentName: 'Nebula' }], activeId: SID }) });
  }
  if (p.startsWith(`/api/sessions/${SID}/history`)) {
    return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ messages: HISTORY, total: HISTORY.length, sessionId: SID }) });
  }
  if (p.startsWith('/api/')) return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
  const file = normalize(join(WEB, p));
  if (!file.startsWith(WEB)) return route.fulfill({ status: 403, body: 'forbidden' });
  try { return route.fulfill({ status: 200, contentType: MIME[extname(file)] || 'application/octet-stream', body: readFileSync(file) }); }
  catch { return route.fulfill({ status: 404, body: 'not found' }); }
});
await page.routeWebSocket(/\/ws/, (ws) => {
  const sendConfig = () => ws.send(JSON.stringify({ type: 'configData', config: '{}', configured: true, onboarding: 'done' }));
  const sendSessions = () => ws.send(JSON.stringify({ type: 'sessionList', sessions: [{ id: SID, name: 'Jump', agentName: 'Nebula' }], folders: [], activeId: SID }));
  sendConfig(); sendSessions();
  ws.onMessage((raw) => {
    let msg; try { msg = JSON.parse(raw); } catch { return; }
    if (msg.type === 'getConfig') sendConfig();
    else if (msg.type === 'getSessions' || msg.type === 'listSessions') sendSessions();
    else if (msg.type === 'getHistory') ws.send(JSON.stringify({ type: 'historyPage', sessionId: msg.sessionId, messages: HISTORY, hasMore: false, offset: HISTORY.length, total: HISTORY.length }));
  });
});

await page.goto('http://localhost:1/');
await page.waitForFunction(async (sid) => {
  const s = (await import('/js/state.js')).default;
  return s.activeSessionId === sid && s.ws && s.ws.readyState === 1;
}, SID, { timeout: 15000 });

// 手机层：聊天根（'chat'）→ 搜索页（'search'）——与 chatChrome 搜索钮同一入口。
if (!DESKTOP) {
  await page.evaluate(async () => {
    document.body.classList.add('mobile-layer');
    const nav = await import('/js/mobile/navController.js');
    nav.activateNav?.();
    nav.navigateTo('chat');
    await nav.pushPage('search');
  });
} else {
  await page.evaluate(async () => { (await import('/js/chatSearch.js')).openSearchModal(); });
}
await page.waitForSelector('#search-overlay.on', { timeout: 5000 });
await page.waitForSelector('#search-results .search-result', { timeout: 8000 });

// 点第一条检索结果（jump-marker 命中行）
await page.locator('#search-results .search-result').first().click();
await page.waitForSelector('#chat .search-hit-flash', { timeout: 8000 });
check('跳转定位：#chat 命中行 .search-hit-flash 高亮', true);

if (!DESKTOP) {
  const st = await page.evaluate(async () => {
    const nav = await import('/js/mobile/navController.js');
    const navState = nav.navState();
    const main = document.getElementById('main');
    const r = main ? main.getBoundingClientRect() : { width: 0, height: 0 };
    return {
      stack: navState.stack,
      top: navState.top,
      mfPageOpen: document.body.classList.contains('mf-page-open'),
      overlayOn: document.getElementById('search-overlay')?.classList.contains('on') || false,
      chatVisible: r.width > 0 && r.height > 0,
    };
  });
  // 回归点（2026-12-08 报障）：栈必须停在聊天根——修复前 goHome 把聊天页一并
  // 弹出 ⇒ top='messages'、mf-page-open=true，定位发生在被盖住的 #main 里。
  check('栈终态回聊天根：top === "chat"', st.top === 'chat', JSON.stringify(st.stack));
  check('搜索页已出栈：stack 不含 "search"', !st.stack.includes('search'), JSON.stringify(st.stack));
  check('聊天根在前台：无 mf-page-open', st.mfPageOpen === false);
  check('聊天窗可见：#main 有非零几何', st.chatVisible === true);
} else {
  const st = await page.evaluate(() => ({
    overlayOn: document.getElementById('search-overlay')?.classList.contains('on') || false,
    chatVisible: (() => { const m = document.getElementById('main'); if (!m) return false; const r = m.getBoundingClientRect(); return r.width > 0 && r.height > 0; })(),
  }));
  check('桌面 act-and-exit：搜索模态已关 + 聊天窗在场', st.overlayOn === false && st.chatVisible === true);
}
check('无页面错误', pageErrors.length === 0, pageErrors.join('; '));

// ── 场景二：「主会话只看报告」开启时，跳转到被隐藏的非报告 AI 行临时揭示 ──
{
  const HIDDEN_HISTORY = [
    { type: 'user', text: '用户提问普通消息', timestamp: NOW - 3600000 },
    { type: 'ai', text: '过程性非报告回复 hidden-target-marker', timestamp: NOW - 3500000 },
    { type: 'ai', text: '另一条非报告回复 hidden-other-marker', timestamp: NOW - 3400000 },
  ];
  const ctx2 = await browser.newContext({
    viewport: DESKTOP ? { width: 1440, height: 900 } : { width: 390, height: 844 },
  });
  const p2 = await ctx2.newPage();
  const p2Errors = [];
  p2.on('pageerror', (e) => p2Errors.push(e.message));
  await p2.addInitScript(() => {
    localStorage.setItem('nebflow_token', 'smoke-token');
    localStorage.setItem('nebflow_mainNonReport', '0');
    localStorage.setItem('stand_mainNonReport', '0');
  });
  await p2.route('**/*', (route) => {
    const url = new URL(route.request().url());
    let p = decodeURIComponent(url.pathname);
    if (p === '/') p = '/index.html';
    if (p === '/api/sessions') {
      return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ sessions: [{ id: SID, name: 'Jump', agentName: 'Nebula' }], activeId: SID }) });
    }
    if (p.startsWith(`/api/sessions/${SID}/history`)) {
      return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ messages: HIDDEN_HISTORY, total: HIDDEN_HISTORY.length, sessionId: SID }) });
    }
    if (p.startsWith('/api/')) return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
    const file = normalize(join(WEB, p));
    if (!file.startsWith(WEB)) return route.fulfill({ status: 403, body: 'forbidden' });
    try { return route.fulfill({ status: 200, contentType: MIME[extname(file)] || 'application/octet-stream', body: readFileSync(file) }); }
    catch { return route.fulfill({ status: 404, body: 'not found' }); }
  });
  await p2.routeWebSocket(/\/ws/, (ws) => {
    const sendConfig = () => ws.send(JSON.stringify({ type: 'configData', config: '{}', configured: true, onboarding: 'done' }));
    const sendSessions = () => ws.send(JSON.stringify({ type: 'sessionList', sessions: [{ id: SID, name: 'Jump', agentName: 'Nebula' }], folders: [], activeId: SID }));
    sendConfig(); sendSessions();
    ws.onMessage((raw) => {
      let msg; try { msg = JSON.parse(raw); } catch { return; }
      if (msg.type === 'getConfig') sendConfig();
      else if (msg.type === 'getSessions' || msg.type === 'listSessions') sendSessions();
      else if (msg.type === 'getHistory') ws.send(JSON.stringify({ type: 'historyPage', sessionId: msg.sessionId, messages: HIDDEN_HISTORY, hasMore: false, offset: HIDDEN_HISTORY.length, total: HIDDEN_HISTORY.length }));
    });
  });

  await p2.goto('http://localhost:1/');
  await p2.waitForFunction(async (sid) => {
    const s = (await import('/js/state.js')).default;
    return s.activeSessionId === sid && s.ws && s.ws.readyState === 1;
  }, SID, { timeout: 15000 });
  await p2.waitForFunction(() => document.querySelectorAll('#chat .row.ai').length >= 2, null, { timeout: 8000 });

  const preHidden = await p2.evaluate(() => {
    const rows = [...document.querySelectorAll('#chat .row.ai')];
    const target = rows.find((r) => r.textContent.includes('hidden-target-marker'));
    const other = rows.find((r) => r.textContent.includes('hidden-other-marker'));
    return {
      hasGlobalHide: document.documentElement.classList.contains('nf-hide-main-non-report'),
      targetHidden: !!target && getComputedStyle(target).display === 'none',
      otherHidden: !!other && getComputedStyle(other).display === 'none',
    };
  });
  check('只看报告初始态：全局类在位且两非报告 AI 行均隐藏', preHidden.hasGlobalHide && preHidden.targetHidden && preHidden.otherHidden, JSON.stringify(preHidden));

  if (!DESKTOP) {
    await p2.evaluate(async () => {
      document.body.classList.add('mobile-layer');
      const nav = await import('/js/mobile/navController.js');
      nav.activateNav?.();
      nav.navigateTo('chat');
      await nav.pushPage('search');
    });
  } else {
    await p2.evaluate(async () => { (await import('/js/chatSearch.js')).openSearchModal(); });
  }
  await p2.waitForSelector('#search-overlay.on', { timeout: 5000 });
  await p2.fill('#search-keyword', 'hidden-target-marker');
  await p2.waitForFunction(() => {
    const rows = [...document.querySelectorAll('#search-results .search-result')];
    return rows.length === 1 && rows[0].textContent.includes('hidden-target-marker');
  }, null, { timeout: 8000 });
  await p2.locator('#search-results .search-result').first().click();
  await p2.waitForSelector('#chat .row.nf-search-reveal.search-hit-flash', { timeout: 8000 });

  const postReveal = await p2.evaluate(() => {
    const rows = [...document.querySelectorAll('#chat .row.ai')];
    const target = rows.find((r) => r.textContent.includes('hidden-target-marker'));
    const other = rows.find((r) => r.textContent.includes('hidden-other-marker'));
    const rect = target ? target.getBoundingClientRect() : { width: 0, height: 0 };
    return {
      hasGlobalHide: document.documentElement.classList.contains('nf-hide-main-non-report'),
      rowCount: rows.length,
      targetCls: target?.className || null,
      targetDisplay: target ? getComputedStyle(target).display : null,
      targetRect: rect,
      otherCls: other?.className || null,
      otherDisplay: other ? getComputedStyle(other).display : null,
      targetRevealed: !!target && target.classList.contains('nf-search-reveal') && getComputedStyle(target).display !== 'none' && rect.width > 0 && rect.height > 0,
      otherStillHidden: !!other && !other.classList.contains('nf-search-reveal') && getComputedStyle(other).display === 'none',
    };
  });
  check('只看报告跳转：仅目标非报告行临时揭示并有非零几何', postReveal.targetRevealed, JSON.stringify(postReveal));
  check('只看报告跳转：其余非报告行仍隐藏且全局开关不变', postReveal.hasGlobalHide && postReveal.otherStillHidden, JSON.stringify(postReveal));
  check('只看报告跳转：无页面错误', p2Errors.length === 0, p2Errors.join('; '));
  await ctx2.close();
}

await browser.close();
const failed = checks.filter(c => !c.ok);
console.log(`\n${checks.length - failed.length}/${checks.length} passed`);
process.exitCode = failed.length ? 1 : 0;
