#!/usr/bin/env node
// 双端回归：手机端 Canvas「引用」交互（场景 A 来自对话窗 / 场景 B 来自消息列表暂存+选会话填入 / 无自动聚焦弹键盘 / 桌面回归 / 亮暗零溢出）
import { createServer } from 'node:http';
import { readFileSync, existsSync, statSync, mkdirSync, writeFileSync } from 'node:fs';
import { extname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { loadPlaywright } from '../scripts/lib/visual-harness.mjs';

const ROOT = fileURLToPath(new URL('..', import.meta.url));
const WEB = resolve(ROOT, 'src/main/resources/web');
const FIX_DIR = '/tmp/nf-mobile-canvas-quote';
mkdirSync(FIX_DIR, { recursive: true });
const DOCS = [
  { path: `${FIX_DIR}/需求评审看板.md`, title: '需求评审看板', content: '# 需求评审看板\n\n- 状态：进行中\n' },
  { path: `${FIX_DIR}/架构设计草稿.md`, title: '架构设计草稿', content: '# 架构设计草稿\n\n- 模块：Mobile Nav\n' },
];
for (const d of DOCS) writeFileSync(d.path, d.content);

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'application/javascript; charset=utf-8',
  '.mjs': 'application/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.woff2': 'font/woff2',
};

const portArg = process.argv.find((a) => a.startsWith('--port='));
const PORT = portArg ? Number(portArg.slice('--port='.length)) : 18507;
const server = createServer((req, res) => {
  const rel = decodeURIComponent((req.url || '/').split('?')[0]);
  const full = resolve(WEB, rel === '/' ? 'index.html' : rel.replace(/^\/+/, ''));
  if (!full.startsWith(WEB) || !existsSync(full) || statSync(full).isDirectory()) {
    res.writeHead(404);
    res.end();
    return;
  }
  res.writeHead(200, { 'Content-Type': MIME[extname(full)] || 'application/octet-stream' });
  res.end(readFileSync(full));
});
await new Promise((r) => server.listen(PORT, '127.0.0.1', r));
const BASE = `http://127.0.0.1:${PORT}`;

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
let pass = 0;
let fail = 0;
function check(id, name, ok, detail = '') {
  console.log(`${ok ? 'PASS' : 'FAIL'}  ${id}  ${name}${detail ? `\n        ${detail}` : ''}`);
  if (ok) pass++;
  else fail++;
}

const pwRes = loadPlaywright();
const { chromium } = pwRes.mod.playwright || pwRes.mod;
const browser = await chromium.launch();
const pageErrors = [];

async function boot({ width, height, mobile, colorScheme = 'light' }) {
  const ctx = await browser.newContext({
    viewport: { width, height },
    colorScheme,
    locale: 'zh-CN',
    hasTouch: !!mobile,
  });
  await ctx.addInitScript(() => {
    for (const k of ['nebflow', 'neblink']) {
      localStorage.setItem(`${k}_token`, 't');
      localStorage.setItem(`${k}_locale`, 'zh-CN');
      localStorage.setItem(`${k}_canvas_tabs`, JSON.stringify({ v: 2, tabs: [] }));
    }
    localStorage.setItem('stand_sw', '0');
  });
  await ctx.route('**/api/**', (r) => {
    const url = r.request().url();
    if (url.includes('neblink/status')) {
      return r.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({
          loggedIn: true,
          configured: true,
          device: { id: 'dev-1', displayName: 'DESKTOP-TEST', email: 'kai@stand.dev', githubLogin: 'kai-dev' },
          peers: [],
          user: { id: 'u1', username: 'kai', displayName: 'Kai' },
        }),
      });
    }
    if (url.includes('/api/bots')) {
      return r.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ bots: [{ id: 'alpha', name: '会话甲', sessionId: 's1' }] }),
      });
    }
    if (url.includes('/conversations') || url.includes('/friends')) {
      return r.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ conversations: [], friends: [], requests: [] }),
      });
    }
    return r.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
  });
  const files = new Map(DOCS.map((d) => [d.path, d.content]));
  await ctx.routeWebSocket(/\/ws/, (ws) => {
    const now = Date.now();
    const config = JSON.stringify({ features: { friends: true, bot: true } });
    const sendConfig = () => ws.send(JSON.stringify({ type: 'configData', config, configured: true, onboarding: 'done', models: [], defaults: {} }));
    const sendSessions = () => ws.send(JSON.stringify({
      type: 'sessionList',
      sessions: [
        { id: 's1', name: '会话甲', agentName: 'Nebula', sessionKind: 'bot', lastMessageAt: now, lastPreview: '最近消息甲', updatedAt: now },
        { id: 's2', name: '会话乙', agentName: 'Nebula', sessionKind: 'temp', lastMessageAt: now - 5000, lastPreview: '最近消息乙', updatedAt: now - 5000 },
      ],
      activeId: 's1',
      folders: [],
    }));
    sendConfig();
    sendSessions();
    ws.onMessage((raw) => {
      let m;
      try { m = JSON.parse(raw); } catch { return; }
      if (m.type === 'getConfig') { sendConfig(); return; }
      if (m.type === 'getHistory') {
        ws.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0 }));
      } else if (m.type === 'pop.readFile') {
        ws.send(JSON.stringify({
          type: 'fileContent',
          path: m.path,
          absPath: m.path,
          content: files.get(m.path) || '',
          itemType: 'markdown',
          fileName: (m.path || '').split('/').pop(),
          size: 0,
        }));
      }
    });
  });
  const page = await ctx.newPage();
  page.on('pageerror', (e) => pageErrors.push(`${width}x${height}(${colorScheme}): ${e.message}`));
  await page.goto(`${BASE}/index.html`, { waitUntil: 'domcontentloaded' });
  await page.waitForSelector(mobile ? 'body.mobile-layer' : '#activity-bar', { timeout: 20000 });
  if (!mobile) {
    await page.waitForFunction(async () => !!(await import('/js/chatView.js')).activeView, undefined, { timeout: 20000 });
  }
  await sleep(600);
  return { ctx, page };
}

async function openDoc(page, doc, pinned = true) {
  await page.evaluate(({ path, title, pin }) => {
    window.dispatchEvent(new CustomEvent('workspace-open-item', {
      detail: { id: `file:${path}`, itemType: 'markdown', title, absPath: path, pinned: pin },
    }));
  }, { path: doc.path, title: doc.title, pin: pinned });
  await page.waitForSelector(`.canvas-tab-pane[data-tab-id="file:${doc.path}"] .canvas-md-scroll`, { timeout: 15000, state: 'attached' });
  await sleep(300);
}

async function readState(page) {
  return page.evaluate(() => {
    const ta = document.querySelector('#input-bar textarea');
    const active = document.activeElement;
    const refs = [...document.querySelectorAll('#attachment-preview .att-ref')].map((el) => ({
      refId: el.dataset.refId || '',
      label: (el.querySelector('.att-ref-label') || {}).textContent || '',
      meta: (el.querySelector('.att-ref-meta') || {}).textContent || '',
    }));
    const toasts = [...document.querySelectorAll('.nebflow-toast, [class*="toast"], #canvas-notify-host .cnx-pill[data-cnx-kind^="toast-"]')]
      .filter((n) => n.getClientRects().length > 0)
      .map((n) => (n.textContent || '').trim())
      .filter(Boolean);
    return {
      nav: window.__nfMobileNav ? { top: window.__nfMobileNav.top, stack: [...window.__nfMobileNav.stack] } : null,
      pageOpen: document.body.classList.contains('mf-page-open'),
      inputFocused: !!ta && (active === ta || ta.contains(active)),
      activeTag: active ? `${active.tagName.toLowerCase()}${active.id ? `#${active.id}` : ''}` : 'none',
      refs,
      toasts,
      overflowX: document.documentElement.scrollWidth - window.innerWidth,
    };
  });
}

// ── 1. 手机端 390x844（亮/暗两档）：场景 A + 场景 B ────────────────────────────
for (const scheme of ['light', 'dark']) {
  // 场景 A：从对话窗进 Canvas → 点引用 → 回到 chat（非 messages）、挂上引用、无自动聚焦、零溢出
  {
    const { ctx, page } = await boot({ width: 390, height: 844, mobile: true, colorScheme: scheme });
    await page.locator('.bot-conv-row').first().click({ timeout: 8000 });
    await sleep(350);
    const beforeCanvas = await readState(page);
    await openDoc(page, DOCS[0], true);
    await page.locator('#mobile-dock .dock-key[data-dock="canvas"]').click({ timeout: 8000 });
    await sleep(600);
    await page.tap('.mf-strip-chip.on');
    await sleep(350);
    await page.tap('.mf-strip-chip.is-expanded .mf-strip-quote', { timeout: 6000 });
    await sleep(700);
    const afterQuote = await readState(page);
    check(
      `M-A-${scheme}`,
      `手机端(${scheme}) 场景 A：对话窗→Canvas→引用 回到 chat 且不弹键盘、零溢出`,
      beforeCanvas.nav?.top === 'chat'
        && afterQuote.nav?.top === 'chat'
        && afterQuote.pageOpen === false
        && afterQuote.refs.length === 1
        && afterQuote.refs[0].label === DOCS[0].title
        && afterQuote.inputFocused === false
        && afterQuote.overflowX <= 0,
      `top=${afterQuote.nav?.top} stack=${JSON.stringify(afterQuote.nav?.stack)} pageOpen=${afterQuote.pageOpen}`
      + ` refs=${afterQuote.refs.length} focused=${afterQuote.inputFocused} active=${afterQuote.activeTag} overflowX=${afterQuote.overflowX}`,
    );
    await ctx.close();
  }

  // 场景 B：从消息列表进 Canvas → 点引用 → 回消息列表暂存（无自动聚焦）→ 点进会话甲自动填入（无自动聚焦）→ 切会话乙不重复填入
  {
    const { ctx, page } = await boot({ width: 390, height: 844, mobile: true, colorScheme: scheme });
    await openDoc(page, DOCS[0], true);
    await openDoc(page, DOCS[1], true);
    await page.locator('#mobile-dock .dock-key[data-dock="canvas"]').click({ timeout: 8000 });
    await sleep(600);
    await page.tap('.mf-strip-chip.on');
    await sleep(350);
    await page.tap('.mf-strip-chip.is-expanded .mf-strip-quote', { timeout: 6000 });
    await sleep(600);
    const afterQuote = await readState(page);
    check(
      `M-B1-${scheme}`,
      `手机端(${scheme}) 场景 B1：消息列表→Canvas→引用 回到 messages、暂存轻提示、不注入、不弹键盘`,
      afterQuote.nav?.top === 'messages'
        && afterQuote.pageOpen === true
        && afterQuote.refs.length === 0
        && afterQuote.inputFocused === false
        && afterQuote.toasts.some((t) => /暂存|选择会话/.test(t))
        && afterQuote.overflowX <= 0,
      `top=${afterQuote.nav?.top} refs=${afterQuote.refs.length} focused=${afterQuote.inputFocused}`
      + ` toasts=${JSON.stringify(afterQuote.toasts)} overflowX=${afterQuote.overflowX}`,
    );

    // 点进第一个会话（会话甲）
    await page.locator('.bot-conv-row', { hasText: '会话甲' }).first().click({ timeout: 8000 });
    await sleep(600);
    const afterFirstSession = await readState(page);
    check(
      `M-B2-${scheme}`,
      `手机端(${scheme}) 场景 B2：点击会话甲进入 chat，自动填入暂存引用且不自动聚焦`,
      afterFirstSession.nav?.top === 'chat'
        && afterFirstSession.pageOpen === false
        && afterFirstSession.refs.length === 1
        && afterFirstSession.refs[0].label === DOCS[1].title
        && afterFirstSession.inputFocused === false
        && afterFirstSession.overflowX <= 0,
      `top=${afterFirstSession.nav?.top} refs=${JSON.stringify(afterFirstSession.refs)}`
      + ` focused=${afterFirstSession.inputFocused} active=${afterFirstSession.activeTag} overflowX=${afterFirstSession.overflowX}`,
    );

    // 回到消息列表并切入另一个会话（会话乙），断言不重复填入
    await page.evaluate(async () => {
      const m = await import('/js/mobile/navController.js');
      m.popToPage('messages');
    });
    await sleep(350);
    await page.locator('.bot-conv-row', { hasText: '会话乙' }).first().click({ timeout: 8000 });
    await sleep(600);
    const afterSecondSession = await readState(page);
    check(
      `M-B3-${scheme}`,
      `手机端(${scheme}) 场景 B3：切到会话乙后暂存已消费清空，不重复填入`,
      afterSecondSession.nav?.top === 'chat'
        && afterSecondSession.refs.length === 0
        && afterSecondSession.inputFocused === false
        && afterSecondSession.overflowX <= 0,
      `top=${afterSecondSession.nav?.top} refs=${afterSecondSession.refs.length} focused=${afterSecondSession.inputFocused} overflowX=${afterSecondSession.overflowX}`,
    );
    await ctx.close();
  }
}

// ── 2. 桌面端 1440x900 回归（亮/暗两档）：右击 Canvas 标签 → 「引用当前页」正常插入输入框 ──
for (const scheme of ['light', 'dark']) {
  const { ctx, page } = await boot({ width: 1440, height: 900, mobile: false, colorScheme: scheme });
  await page.click('#messages-btn', { timeout: 8000 });
  await page.locator('.bot-conv-row').first().click({ timeout: 8000 });
  await sleep(300);
  await openDoc(page, DOCS[0], true);
  await page.click('#canvas-panel .canvas-header', { button: 'right', timeout: 8000 });
  await sleep(350);
  const menuInfo = await page.evaluate(async () => {
    const cv = await import('/js/chatView.js');
    const m = document.querySelector('.canvas-tab-context-menu');
    const b = m && [...m.querySelectorAll('button')].find((x) => /引用当前页/.test(x.textContent || ''));
    const txt = m ? (m.textContent || '').replace(/\s+/g, ' ').trim() : null;
    if (b) b.click();
    return { txt, clicked: !!b, hasAv: !!cv.activeView, attEl: !!cv.activeView?.dom?.attPreview?.isConnected };
  });
  await page.waitForFunction(() => document.querySelectorAll('#attachment-preview .att-ref').length === 1, undefined, { timeout: 5000 }).catch(() => {});
  const desk = await readState(page);
  check(
    `D-${scheme}`,
    `桌面端(${scheme}) 1440×900 回归：右键「引用当前页」正常插入输入框且零溢出`,
    desk.refs.length === 1
      && desk.refs[0].label === DOCS[0].title
      && desk.overflowX <= 0,
    `menu=${JSON.stringify(menuInfo)} toasts=${JSON.stringify(desk.toasts)} refs=${JSON.stringify(desk.refs)} overflowX=${desk.overflowX}`,
  );
  await ctx.close();
}

await browser.close();
server.close();
if (pageErrors.length) {
  console.error('Page errors:', pageErrors);
  fail += pageErrors.length;
}
console.log(`\nRESULT ${pass}/${pass + fail} PASS, ${fail} FAIL`);
process.exit(fail === 0 ? 0 : 1);
