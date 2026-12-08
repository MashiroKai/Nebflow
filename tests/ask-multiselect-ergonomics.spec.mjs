#!/usr/bin/env node
// ask-multiselect-ergonomics.spec.mjs — 主会话多选 Ask 按钮内侧落位 + 弹窗自适应摆放（桌面/手机）
// 隔离：自包含（本机静态服务 + routeWebSocket mock），不碰宿主端口/进程/主检出。
// Run: node tests/ask-multiselect-ergonomics.spec.mjs
import { chromium } from 'playwright';
import { mkdirSync, readFileSync } from 'node:fs';
import { createServer } from 'node:http';
import { dirname, extname, join, normalize, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const WEB = resolve(join(HERE, '..', 'src', 'main', 'resources', 'web'));
const PORT = Number(process.env.PORT || 0);
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

const MIME = {
  '.html': 'text/html; charset=utf-8', '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8', '.css': 'text/css; charset=utf-8',
  '.json': 'application/json', '.svg': 'image/svg+xml', '.png': 'image/png',
  '.woff2': 'font/woff2', '.woff': 'font/woff', '.ttf': 'font/ttf',
};

const server = createServer((req, res) => {
  const url = new URL(req.url, 'http://127.0.0.1');
  let p = decodeURIComponent(url.pathname);
  if (p === '/') p = '/index.html';
  const file = normalize(join(WEB, p));
  if (!file.startsWith(normalize(WEB))) { res.writeHead(403); res.end(); return; }
  try {
    const b = readFileSync(file);
    res.writeHead(200, { 'Content-Type': MIME[extname(file)] || 'application/octet-stream' });
    res.end(b);
  } catch { res.writeHead(404); res.end('not found'); }
});
await new Promise((r) => server.listen(PORT, '127.0.0.1', r));
const BASE = `http://127.0.0.1:${server.address().port}`;

let pass = 0, fail = 0;
function ok(name, cond, detail = '') {
  const line = `${cond ? 'PASS' : 'FAIL'}  ${name}${detail ? ' — ' + detail : ''}`;
  console.log(line);
  if (cond) pass++; else fail++;
}

const SELECT_SPAN = (firstId, lastId) => {
  const textOf = (id, first) => {
    const row = document.querySelector(`#chat .row[data-msg-id="${id}"]`);
    const bubble = row && [...row.querySelectorAll('.bubble')].find((b) => String(b.textContent || '').trim());
    if (!bubble) return null;
    const w = document.createTreeWalker(bubble, NodeFilter.SHOW_TEXT);
    let n, last = null;
    while ((n = w.nextNode())) {
      if (n.textContent.trim()) {
        if (first) return n;
        last = n;
      }
    }
    return last;
  };
  const a = textOf(firstId, true);
  const b = textOf(lastId, false);
  if (!a || !b) return false;
  const r = document.createRange();
  r.setStart(a, 0);
  r.setEnd(b, Math.min(12, b.textContent.length));
  const s = getSelection();
  s.removeAllRanges();
  s.addRange(r);
  document.dispatchEvent(new Event('selectionchange'));
  document.dispatchEvent(new MouseEvent('mouseup', { bubbles: true, cancelable: true }));
  return true;
};

const MEASURE = () => {
  const box = (el) => {
    if (!el) return null;
    const r = el.getBoundingClientRect();
    if (r.width === 0 && r.height === 0) return null;
    return {
      left: Math.round(r.left), right: Math.round(r.right),
      top: Math.round(r.top), bottom: Math.round(r.bottom),
      width: Math.round(r.width), height: Math.round(r.height),
    };
  };
  const btn = document.querySelector('.selection-ask-btn');
  const panel = document.querySelector('.ask-dock.selection-dock');
  const col = panel ? panel.querySelector('.ask-col') : null;
  const ta = panel ? panel.querySelector('textarea') : null;
  return {
    vw: window.innerWidth, vh: window.innerHeight,
    scrollW: document.documentElement.scrollWidth,
    chat: box(document.getElementById('chat')),
    canvas: document.body.classList.contains('canvas-open') ? box(document.getElementById('canvas-panel')) : null,
    header: box(document.getElementById('header')),
    overlays: box(document.getElementById('top-overlays')),
    inputBar: box(document.getElementById('input-bar')),
    mobileDock: box(document.getElementById('mobile-dock')),
    btn: btn && !btn.hidden ? box(btn) : null,
    btnAttrs: btn ? { askSide: btn.dataset.askSide, askPos: btn.dataset.askPos } : null,
    panelOpen: !!panel && !panel.classList.contains('closed'),
    panelPlacement: panel ? panel.dataset.askPlacement || null : null,
    panel: panel && !panel.classList.contains('closed') ? box(panel) : null,
    colOverflowY: col ? getComputedStyle(col).overflowY : null,
    ta: ta ? box(ta) : null,
    pushCount: document.querySelectorAll('.nf-ask-push').length,
  };
};

async function openMockPage(browser, { mobile = false, width = 1280, height = 800 } = {}) {
  const ctx = await browser.newContext({
    viewport: { width, height },
    isMobile: mobile,
    hasTouch: mobile,
    colorScheme: 'light',
  });
  const page = await ctx.newPage();
  const errors = [];
  page.on('pageerror', (e) => errors.push(e.message));
  await page.route('https://**/*', (r) => r.abort());
  await page.route('**/api/**', (route) => {
    const url = route.request().url();
    if (url.includes('/api/neblink/status')) {
      return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ loggedIn: true, enrollIsolated: true }) });
    }
    if (url.includes('/api/auth/')) {
      return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ authenticated: true }) });
    }
    return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
  });
  await page.routeWebSocket(/\/ws/, (ws) => {
    const send = (o) => { try { ws.send(JSON.stringify(o)); } catch {} };
    send({ type: 'sessionList', activeId: 's1', sessions: [{ id: 's1', name: 'ergo' }] });
    ws.onMessage((raw) => {
      let m; try { m = JSON.parse(String(raw)); } catch { return; }
      if (m.type === 'ping') send({ type: 'pong' });
      else if (m.type === 'getHistory') send({ type: 'historyPage', sessionId: m.sessionId || 's1', messages: [], hasMore: false, offset: 0, total: 0 });
      else if (m.type === 'selectionExplain') {
        send({
          type: 'selectionExplain',
          requestId: m.requestId,
          text: '第一段解释：多选按钮已切到会话内部侧。\n第二段解释：弹窗会按可用空间自适应上下翻转或底部限高展示。',
        });
      }
    });
  });
  await page.addInitScript(() => {
    localStorage.setItem('theme', 'light');
    localStorage.setItem('nebflow_theme', 'light');
  });
  await page.goto(BASE + '/', { waitUntil: 'load' });
  await page.waitForSelector('#activity-bar', { timeout: 15000 }).catch(() => {});
  if (mobile) {
    await page.waitForFunction(() => document.body.classList.contains('mobile-layer'), null, { timeout: 15000 });
    await page.evaluate(async () => { const m = await import('/js/mobile/navController.js'); m.navigateTo('chat'); });
    await sleep(400);
  }
  await page.waitForFunction(async () => {
    const cv = await import('/js/chatView.js');
    return !!(cv.activeView && cv.activeView.dom && cv.activeView.dom.chat);
  }, null, { timeout: 15000 });
  await sleep(300);
  await page.evaluate(async () => {
    document.documentElement.dataset.theme = 'light';
    document.documentElement.classList.remove('dark');
    const chat = await import('/js/chat.js');
    const persist = await import('/js/persistence.js');
    persist.restoreFromBackendHistory([
      { type: 'user', text: '历史用户消息：用于占位' },
      { type: 'ai', text: '历史 AI 消息：用于验证左侧气泡的按钮也落在靠会话内部侧（气泡右侧）。' },
    ], { scrollToBottom: false, busyTail: false });
    for (let i = 0; i < 10; i++) {
      chat.renderUserBubble(`第 ${i + 1} 条用户消息：用于测试多选 Ask 按钮与弹窗自适应布局。`, [], Date.now() + i * 2, { msgId: `u-${i}` });
    }
  });
  await sleep(350);
  return { ctx, page, errors };
}

const browser = await chromium.launch({ headless: true });
try {
  // ── 1. Desktop (Canvas Closed) ───────────────────────────────────────────
  {
    const { ctx, page, errors } = await openMockPage(browser, { mobile: false, width: 1280, height: 800 });
    await page.evaluate(async () => {
      const c = await import('/js/canvas.js');
      if (typeof c.closeCanvas === 'function') c.closeCanvas();
    });
    await sleep(200);

    // 1a: 底部附近气泡 → 按钮靠内侧 + 弹窗向上(above)避开输入栏与顶栏
    await page.evaluate(() => {
      document.querySelector('#chat .row[data-msg-id="u-9"]')?.scrollIntoView({ block: 'end' });
    });
    await sleep(150);
    await page.evaluate(([a, b, fn]) => new Function(`return (${fn})`)()(a, b), ['u-8', 'u-9', SELECT_SPAN.toString()]);
    await page.waitForFunction(() => { const b = document.querySelector('.selection-ask-btn'); return !!b && !b.hidden; });
    const btnM = await page.evaluate(() => {
      const b = document.querySelector('.selection-ask-btn').getBoundingClientRect();
      const chat = document.getElementById('chat').getBoundingClientRect();
      return {
        askPos: document.querySelector('.selection-ask-btn').dataset.askPos,
        askSide: document.querySelector('.selection-ask-btn').dataset.askSide,
        btnLeft: Math.round(b.left),
        btnRight: Math.round(b.right),
        chatLeft: Math.round(chat.left),
        chatRight: Math.round(chat.right),
      };
    });
    ok('D1-closed 按钮靠近用户选区悬浮且在会话列内', /^overlay-/.test(String(btnM.askPos || '')) && btnM.askSide === 'right' && btnM.btnLeft >= btnM.chatLeft && btnM.btnRight <= btnM.chatRight, JSON.stringify(btnM));

    await page.locator('.selection-ask-btn').click();
    await page.waitForFunction(() => { const p = document.querySelector('.ask-dock.selection-dock'); return !!p && !p.classList.contains('closed'); });
    await sleep(350);
    const popBottomM = await page.evaluate(MEASURE);
    const topSafe = Math.max(popBottomM.header?.bottom || 0, popBottomM.overlays?.bottom || 0);
    if (process.env.SAVE_SHOTS === '1') {
      const r2Dir = resolve(HERE, '..', '..', '..', 'tmp', 'ask-multiselect-ergonomics', 'evidence', 'r2');
      mkdirSync(r2Dir, { recursive: true });
      await page.screenshot({ path: join(r2Dir, 'after-desktop-canvas-closed-popup.png') });
    }
    ok('D2-closed 底部选区弹窗向上(above)摆放、右侧对齐且左留拉手空隙、不压顶栏/输入栏',
      popBottomM.panelOpen
      && popBottomM.panelPlacement === 'above'
      && popBottomM.panel.top >= topSafe
      && popBottomM.panel.bottom <= popBottomM.inputBar.top
      && popBottomM.panel.left >= popBottomM.chat.left
      && popBottomM.panel.right <= popBottomM.chat.right
      && (popBottomM.chat.right - popBottomM.panel.right) <= 24
      && (popBottomM.panel.left - popBottomM.chat.left) >= 16
      && popBottomM.pushCount === 0,
      JSON.stringify({ placement: popBottomM.panelPlacement, panel: popBottomM.panel, chat: popBottomM.chat, topSafe, inputTop: popBottomM.inputBar.top }));

    await page.keyboard.press('Escape');
    await sleep(250);

    // 1b: 顶部附近气泡 → 上方空间不足，弹窗自动向下翻转(below)
    await page.evaluate(() => {
      const host = document.getElementById('chat');
      if (host) host.scrollTop = 0;
    });
    await sleep(150);
    await page.evaluate(([a, b, fn]) => new Function(`return (${fn})`)()(a, b), ['u-0', 'u-0', SELECT_SPAN.toString()]);
    await page.waitForFunction(() => { const b = document.querySelector('.selection-ask-btn'); return !!b && !b.hidden; });
    await page.locator('.selection-ask-btn').click();
    await page.waitForFunction(() => { const p = document.querySelector('.ask-dock.selection-dock'); return !!p && !p.classList.contains('closed'); });
    await sleep(350);
    const popTopM = await page.evaluate(MEASURE);
    ok('D3-closed 顶部选区上方空间不足时向下翻转(below)、右侧对齐且不压顶栏/输入栏',
      popTopM.panelOpen
      && popTopM.panelPlacement === 'below'
      && popTopM.panel.top >= topSafe
      && popTopM.panel.bottom <= popTopM.inputBar.top
      && (popTopM.chat.right - popTopM.panel.right) <= 24
      && (popTopM.panel.left - popTopM.chat.left) >= 16,
      JSON.stringify({ placement: popTopM.panelPlacement, panel: popTopM.panel, chat: popTopM.chat, topSafe }));

    // 1c: AI 气泡(左侧) → 按钮落气泡右侧(靠会话内部侧)
    await page.keyboard.press('Escape');
    await sleep(200);
    const aiId = await page.evaluate(() => {
      const a = document.querySelector('#chat .row.ai');
      if (a) a.scrollIntoView({ block: 'center' });
      return a?.dataset.msgId || null;
    });
    await sleep(150);
    await page.evaluate(([a, b, fn]) => new Function(`return (${fn})`)()(a, b), [aiId, aiId, SELECT_SPAN.toString()]);
    await page.waitForFunction(() => { const b = document.querySelector('.selection-ask-btn'); return !!b && !b.hidden; });
    const aiBtnM = await page.evaluate(() => {
      const b = document.querySelector('.selection-ask-btn').getBoundingClientRect();
      const chat = document.getElementById('chat').getBoundingClientRect();
      return {
        askPos: document.querySelector('.selection-ask-btn').dataset.askPos,
        askSide: document.querySelector('.selection-ask-btn').dataset.askSide,
        btnLeft: Math.round(b.left),
        btnRight: Math.round(b.right),
        chatLeft: Math.round(chat.left),
        chatRight: Math.round(chat.right),
      };
    });
    ok('D5-closed 按钮靠近AI选区悬浮且在会话列内', /^overlay-/.test(String(aiBtnM.askPos || '')) && aiBtnM.askSide === 'left' && aiBtnM.btnLeft >= aiBtnM.chatLeft && aiBtnM.btnRight <= aiBtnM.chatRight, JSON.stringify(aiBtnM));

    ok('D4-closed 零 pageerror', errors.length === 0, errors.join('; '));
    await ctx.close();
  }

  // ── 2. Desktop (Canvas Open) ─────────────────────────────────────────────
  {
    const { ctx, page, errors } = await openMockPage(browser, { mobile: false, width: 1280, height: 800 });
    await page.evaluate(async () => {
      const c = await import('/js/canvas.js');
      if (typeof c.openCanvas === 'function') c.openCanvas();
    });
    await sleep(300);

    await page.evaluate(() => {
      document.querySelector('#chat .row[data-msg-id="u-8"]')?.scrollIntoView({ block: 'center' });
    });
    await sleep(150);
    await page.evaluate(([a, b, fn]) => new Function(`return (${fn})`)()(a, b), ['u-8', 'u-8', SELECT_SPAN.toString()]);
    await page.waitForFunction(() => { const b = document.querySelector('.selection-ask-btn'); return !!b && !b.hidden; });
    const btnOpen = await page.evaluate(() => {
      const b = document.querySelector('.selection-ask-btn').getBoundingClientRect();
      const chat = document.getElementById('chat').getBoundingClientRect();
      return {
        askPos: document.querySelector('.selection-ask-btn').dataset.askPos,
        btnLeft: Math.round(b.left),
        btnRight: Math.round(b.right),
        chatLeft: Math.round(chat.left),
        chatRight: Math.round(chat.right),
      };
    });
    ok('C1-open 画布打开时按钮靠近选区悬浮且不探入画布缝',
      /^overlay-/.test(String(btnOpen.askPos || '')) && btnOpen.btnLeft >= btnOpen.chatLeft - 1 && btnOpen.btnRight <= btnOpen.chatRight,
      JSON.stringify(btnOpen));

    await page.locator('.selection-ask-btn').click();
    await page.waitForFunction(() => { const p = document.querySelector('.ask-dock.selection-dock'); return !!p && !p.classList.contains('closed'); });
    await sleep(350);
    const popOpen = await page.evaluate(MEASURE);
    const topSafe = Math.max(popOpen.header?.bottom || 0, popOpen.overlays?.bottom || 0);
    if (process.env.SAVE_SHOTS === '1') {
      const r2Dir = resolve(HERE, '..', '..', '..', 'tmp', 'ask-multiselect-ergonomics', 'evidence', 'r2');
      mkdirSync(r2Dir, { recursive: true });
      await page.screenshot({ path: join(r2Dir, 'after-desktop-canvas-open-popup.png') });
    }
    ok('C2-open 画布打开时弹窗右侧对齐、左留拉手空隙、不越界、不压画布/顶栏/输入栏',
      popOpen.panelOpen
      && popOpen.panel.top >= topSafe
      && popOpen.panel.bottom <= popOpen.inputBar.top
      && popOpen.panel.left >= popOpen.chat.left
      && popOpen.panel.right <= popOpen.chat.right
      && (popOpen.chat.right - popOpen.panel.right) <= 24
      && (popOpen.panel.left - popOpen.chat.left) >= 16
      && (!popOpen.canvas || popOpen.panel.right <= popOpen.canvas.left),
      JSON.stringify({ placement: popOpen.panelPlacement, panel: popOpen.panel, chat: popOpen.chat, canvas: popOpen.canvas }));

    ok('C3-open 零 pageerror', errors.length === 0, errors.join('; '));
    await ctx.close();
  }

  // ── 3. Mobile (390×844 + 软键盘 390×544) ─────────────────────────────────
  {
    const { ctx, page, errors } = await openMockPage(browser, { mobile: true, width: 390, height: 844 });
    await page.evaluate(() => {
      document.querySelector('#chat .row[data-msg-id="u-8"]')?.scrollIntoView({ block: 'center' });
    });
    await sleep(200);
    await page.evaluate(([a, b, fn]) => new Function(`return (${fn})`)()(a, b), ['u-8', 'u-9', SELECT_SPAN.toString()]);
    await page.waitForFunction(() => { const b = document.querySelector('.selection-ask-btn'); return !!b && !b.hidden; });
    const mobBtn = await page.evaluate(() => {
      const b = document.querySelector('.selection-ask-btn').getBoundingClientRect();
      return {
        askPos: document.querySelector('.selection-ask-btn').dataset.askPos,
        btnLeft: Math.round(b.left),
        btnRight: Math.round(b.right),
        vw: window.innerWidth,
      };
    });
    ok('M1 手机端按钮靠近选区悬浮且在视口安全区内', /^overlay-/.test(String(mobBtn.askPos || '')) && mobBtn.btnLeft >= 0 && mobBtn.btnRight <= mobBtn.vw, JSON.stringify(mobBtn));

    await page.locator('.selection-ask-btn').click();
    await page.waitForFunction(() => { const p = document.querySelector('.ask-dock.selection-dock'); return !!p && !p.classList.contains('closed'); });
    await sleep(350);
    const mobPop = await page.evaluate(MEASURE);
    const mobSafeTop = mobPop.overlays?.bottom || 0;
    const mobSafeBot = Math.min(mobPop.inputBar?.top || 844, mobPop.mobileDock?.top || 844);
    ok('M2 手机端弹窗在安全区内、不压顶带/输入栏/底栏、无横向溢出、列可滚',
      mobPop.panelOpen
      && mobPop.scrollW <= mobPop.vw
      && mobPop.panel.left >= 0 && mobPop.panel.right <= mobPop.vw
      && mobPop.panel.top >= mobSafeTop
      && mobPop.panel.bottom <= mobSafeBot
      && (mobPop.colOverflowY === 'auto' || mobPop.colOverflowY === 'scroll'),
      JSON.stringify({ placement: mobPop.panelPlacement, panel: mobPop.panel, mobSafeTop, mobSafeBot, colOverflowY: mobPop.colOverflowY }));

    // 模拟软键盘弹起 (390×544)
    await page.setViewportSize({ width: 390, height: 544 });
    await sleep(450);
    const mobKb = await page.evaluate(MEASURE);
    ok('M3 手机端软键盘弹起后弹窗与输入框仍在可视区内',
      mobKb.panelOpen && mobKb.panel.bottom <= 544 && mobKb.ta && mobKb.ta.bottom <= 544,
      JSON.stringify({ vh: mobKb.vh, panel: mobKb.panel, ta: mobKb.ta }));

    ok('M4 手机端零 pageerror', errors.length === 0, errors.join('; '));
    await ctx.close();
  }
} finally {
  await browser.close();
  server.close();
}

console.log(fail === 0 ? `\nALL PASS (${pass})` : `\n${fail} FAILED (${pass} passed)`);
process.exit(fail === 0 ? 0 : 1);
