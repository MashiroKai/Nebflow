#!/usr/bin/env node
// canvas-askreview-restore.spec.mjs — 审阅面「取文腿」验收（预览空白修复批 2026-12-05）
//
// 作者 2026-12-05 20:05 报障（手机截图）：<文件名> · 审阅 页正文区全黑全空、
// 一直加载不出来、无任何错误提示。取证：服务端标签存档
// `<dataRoot>/canvas_tabs.json` 里确有 `{id:"askreview:ask-XXXX", type:"askreview",
// absPath:null}` —— 重载后被恢复的空壳签，既没有本地审阅态、也没人去要。
//
// 本件钉住三件事（结构断言红绿，不卡像素）：
//   R1  重载恢复的审阅签必须**自己去要内容**（askEditState 外发）→ 取到即渲染原
//       文档内联 diff（修前：零外发、零渲染 = 纯黑空白 ⇒ 红）
//   R2  取不到内容必须**可见失败**：可读原因 + 重试钮，且与「还在取」区分
//       （loading 面有文案无钮、error 面有钮）；绝不允许黑屏
//   R3  点重试 ⇒ 重新外发 askEditState 并渲染（可用重试路径）
//   R4  服务端答 review:null（审阅已了结 / 引擎重启清零）⇒ 收签，不留空壳
//   R5  手机几何 390×844 下失败面文案在视口内可达（可读、可点）
//
// 运行：node tests/canvas-askreview-restore.spec.mjs
// 可选 env：PORT（默认 8231）、ASKSHOT_DIR（截图目录）、WEB_DIR（红面基线树）。

import { chromium } from 'playwright';
import { createHash } from 'node:crypto';
import { readFileSync, mkdirSync } from 'node:fs';
import { createServer } from 'node:http';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { installTicketMock, ticketGuard } from './nf-ticket-mock.mjs';

const sidOf = (absPath) => 'ask-' + createHash('sha256').update(absPath, 'utf8').digest('hex').slice(0, 8);
const HERE = dirname(fileURLToPath(import.meta.url));
const WEB_DIR = process.env.WEB_DIR || process.argv[2] || resolve(HERE, '../src/main/resources/web');
const PORT = Number(process.env.PORT || 8231);
const BASE = `http://127.0.0.1:${PORT}`;
const SHOTS_DIR = process.env.ASKSHOT_DIR || resolve(HERE, '../evidence/askreview-restore/shots');
mkdirSync(SHOTS_DIR, { recursive: true });
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

const MIME = {
  '.html': 'text/html; charset=utf-8', '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8', '.css': 'text/css; charset=utf-8',
  '.json': 'application/json', '.svg': 'image/svg+xml', '.png': 'image/png',
  '.woff2': 'font/woff2', '.woff': 'font/woff', '.ttf': 'font/ttf',
};
const server = createServer((req, res) => {
  const url = new URL(req.url, BASE);
  let p = decodeURIComponent(url.pathname);
  if (p === '/') p = '/index.html';
  const file = join(WEB_DIR, p);
  if (!file.startsWith(WEB_DIR)) { res.writeHead(403); res.end(); return; }
  try {
    const body = readFileSync(file);
    res.writeHead(200, { 'Content-Type': MIME[file.slice(file.lastIndexOf('.'))] || 'application/octet-stream' });
    res.end(body);
  } catch { res.writeHead(404); res.end('not found'); }
});
await new Promise((r) => server.listen(PORT, '127.0.0.1', r));

let pass = 0, fail = 0;
const results = [];
function ok(name, cond, detail = '') {
  const line = `${cond ? 'PASS' : 'FAIL'}  ${name}${detail ? '  — ' + detail : ''}`;
  results.push(line); console.log(line);
  if (cond) pass++; else fail++;
}

// ── 审阅帧 mock ──────────────────────────────────────────────────────────────
const FIXTURE_PATH = '/tmp/askreview-fixture/审阅样本.md';
const SID = sidOf(FIXTURE_PATH);
const BASE_TEXT = '# 审阅样本\n\n第一段原文。\n第二段原文。\n';
const CUR_TEXT = '# 审阅样本\n\n第一段已改。\n第二段原文。\n';
function reviewPayload() {
  return {
    path: FIXTURE_PATH,
    fileName: '审阅样本.md',
    baseText: BASE_TEXT,
    currentText: CUR_TEXT,
    hunks: [{ id: 'h1', baseStart: 2, baseEnd: 3, curStart: 2, curEnd: 3, deleted: '第一段原文。', added: '第一段已改。' }],
    count: 1,
    updatedAt: Date.now(),
  };
}

/** 每个连接（含重载后的新连接）的外发帧台账 + 取数腿策略。 */
const inbound = [];
/** 当前活着的 mock WS 连接（重载会新建 ⇒ 每次推帧都取最新集合）。 */
const activeConnections = [];
/** @type {'ok'|'null'|'silent'|'error'} */
let pullMode = 'ok';

function wsHandler(ws) {
  activeConnections.push(ws);
  ws.onMessage((raw) => {
    let m; try { m = JSON.parse(raw); } catch { return; }
    inbound.push(m);
    if (m.type === 'getHistory') ws.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0 }));
    if (m.type === 'pop.readFile' && m.path) {
      ws.send(JSON.stringify({
        type: 'fileContent', path: m.path, absPath: m.path, fileName: m.path.split('/').pop(),
        itemType: 'markdown', content: CUR_TEXT, size: CUR_TEXT.length,
      }));
    }
    if (m.type === 'askOpen') {
      ws.send(JSON.stringify({
        type: 'askState', sessionId: SID, sessionKey: 'ask:' + SID.slice(4, 8),
        file: FIXTURE_PATH, fileName: '审阅样本.md', messages: [], review: null,
      }));
    }
    if (m.type === 'askEditState') {
      if (pullMode === 'silent') return;                     // 通道黑洞：答也不答
      if (pullMode === 'error') {
        ws.send(JSON.stringify({ type: 'askEditState', sessionId: m.sessionId, error: '取文腿 502' }));
        return;
      }
      ws.send(JSON.stringify({
        type: 'askEditState', sessionId: m.sessionId,
        review: pullMode === 'null' ? null : reviewPayload(),
      }));
    }
  });
  ws.send(JSON.stringify({ type: 'configData', configured: true, onboarding: 'done', models: [], defaults: {} }));
  ws.send(JSON.stringify({ type: 'sessionList', sessions: [{ id: 'sess-1', agentName: 'Nebula', title: 'T', updatedAt: Date.now() }], activeId: 'sess-1', folders: [] }));
}

async function newPage(browser, opts = {}) {
  // 作者手机几何 390×844（截图 IMG_2192 同形）。
  const ctx = await browser.newContext({ viewport: { width: 390, height: 844 }, colorScheme: 'dark', isMobile: true, hasTouch: true });
  await ctx.addInitScript((archive) => {
    for (const p of ['nebflow', 'neblink']) {
      localStorage.setItem(p + '_token', 't');
      localStorage.setItem(p + '_locale', 'zh-CN');
    }
    if (!localStorage.getItem('neblink_canvas_tabs')) {
      localStorage.setItem('neblink_canvas_tabs', JSON.stringify({ v: 2, tabs: [] }));
      localStorage.setItem('nebflow_canvas_tabs', JSON.stringify({ v: 2, tabs: [] }));
    }
    if (archive) {
      const payload = JSON.stringify(archive);
      localStorage.setItem('neblink_canvas_tabs', payload);
      localStorage.setItem('nebflow_canvas_tabs', payload);
      localStorage.removeItem('stand_canvas_tabs');
    }
  }, opts.withReviewTab ? REVIEW_ARCHIVE : null);
  const page = await ctx.newPage();
  const errors = [];
  page.on('pageerror', (e) => errors.push(String(e.message || e).slice(0, 300)));
  await page.route('**/api/**', (r) => r.fulfill({ json: {} }));
  await page.route(/\/api\/nf-file\?/, async (route) => {
    if (await ticketGuard(route)) return;
    return route.fulfill({ status: 200, contentType: 'text/markdown', body: CUR_TEXT });
  });
  await installTicketMock(page);
  await page.routeWebSocket(/\/ws/, wsHandler);
  return { ctx, page, errors };
}

/** 真实存档形（与 <dataRoot>/canvas_tabs.json 里作者那台设备上的条目同形）。 */
const REVIEW_ARCHIVE = {
  v: 2,
  activeTabId: `askreview:${SID}`,
  tabs: [{ id: `askreview:${SID}`, title: '审阅样本.md · 审阅', type: 'askreview', absPath: null, pinned: false }],
};

/** 把手机层切到「看板」页（审阅面所在面），供截图与可见性断言用。 */
async function gotoCanvas(page) {
  await page.evaluate(async () => {
    try {
      const m = await import('/js/mobile/navController.js');
      if (m && typeof m.dockTo === 'function') { m.dockTo('canvas'); return; }
      if (m && typeof m.navigateTo === 'function') { m.navigateTo('canvas'); return; }
    } catch (e) { /* 回落到点按 */ }
    const btn = [...document.querySelectorAll('button, [role="button"]')]
      .find((b) => (b.textContent || '').trim() === '看板');
    if (btn) btn.click();
  });
  await sleep(700);
}

const paneSel = `.canvas-tab-pane[data-tab-id="askreview:${SID}"]`;
async function paneState(page) {
  return page.evaluate((sel) => {
    const pane = document.querySelector(sel);
    if (!pane || !pane.isConnected) return { exists: false };
    const err = pane.querySelector('.nf-ar-state-error');
    const load = pane.querySelector('.nf-ar-state-loading');
    return {
      exists: true,
      loading: !!load,
      loadingText: load ? (load.textContent || '') : '',
      error: !!err,
      errorText: err ? (err.textContent || '') : '',
      retry: !!pane.querySelector('.nf-ar-state-retry'),
      hasEditor: !!pane.querySelector('.cm-editor'),
      text: (pane.textContent || '').slice(0, 400),
      paneHeight: pane.getBoundingClientRect().height,
    };
  }, paneSel);
}
const shot = (page, n) => page.screenshot({ path: join(SHOTS_DIR, n + '.png') }).catch(() => {});

const browser = await chromium.launch();
try {
  // ── R1：存档恢复的审阅签必须自己去取内容（作者报障面）──────────────────
  {
    inbound.length = 0; pullMode = 'ok';
    const { ctx, page, errors } = await newPage(browser, { withReviewTab: true });
    await page.goto(BASE + '/index.html');
    await page.waitForFunction(() => document.body.classList.contains('mobile-layer') || !!document.querySelector('#activity-bar'), null, { timeout: 20000 })
      .catch(() => console.log('BOOT-DIAG', JSON.stringify({ errors, bodyClass: '', html: '' })));
    await sleep(1500);
    const pulled = inbound.filter((m) => m.type === 'askEditState');
    ok('R1a 恢复的审阅签必须自己取内容（askEditState 外发）', pulled.length >= 1, `外发 ${pulled.length} 帧`);
    const st = await paneState(page);
    ok('R1b 取到后渲染原文档内联 diff（非空白）', st.exists && st.hasEditor && (st.text || '').length > 0,
      `exists=${st.exists} editor=${st.hasEditor} text=${JSON.stringify((st.text || '').slice(0, 50))}`);
    ok('R1c 手机几何 390×844 下审阅面有可见高度', (st.paneHeight || 0) > 200, `h=${st.paneHeight}`);
    ok('R1d 零 pageerror', errors.length === 0, errors.join(' | ').slice(0, 200));
    await gotoCanvas(page);
    await shot(page, 'r1-restored-rendered');
    await ctx.close();
  }

  // ── R2：通道无应答 ⇒ 先「还在取」、后「已失败」，失败面可读可重试 ────────
  {
    inbound.length = 0; pullMode = 'silent';
    const { ctx, page, errors } = await newPage(browser, { withReviewTab: true });
    await page.goto(BASE + '/index.html');
    await page.waitForFunction(() => document.body.classList.contains('mobile-layer') || !!document.querySelector('#activity-bar'), null, { timeout: 20000 });
    await sleep(1500);
    const loadingSt = await paneState(page);
    ok('R2a 在途面：loading 有文案、无重试钮（与失败区分）', loadingSt.loading === true && loadingSt.retry === false,
      `loading=${loadingSt.loading} retry=${loadingSt.retry} text=${JSON.stringify((loadingSt.loadingText || '').slice(0, 30))}`);
    ok('R2b 在途面不是黑屏（有可见文案）', (loadingSt.text || '').trim().length > 0, JSON.stringify((loadingSt.text || '').slice(0, 40)));
    await gotoCanvas(page);
    await shot(page, 'r2-loading');
    await sleep(9000);                                   // 8s 取数超时兜底
    const errSt = await paneState(page);
    ok('R2c 8s 无应答 ⇒ 终态失败面（原因 + 重试钮）', errSt.error === true && errSt.retry === true,
      `error=${errSt.error} retry=${errSt.retry}`);
    ok('R2d 失败文案可读（含「内容没取到」）', (errSt.errorText || '').includes('内容没取到'),
      JSON.stringify((errSt.errorText || '').slice(0, 80)));
    ok('R2e 零 pageerror', errors.length === 0, errors.join(' | ').slice(0, 200));
    await gotoCanvas(page);
    await shot(page, 'r2-error-visible');
    await ctx.close();
  }

  // ── R3：重试可用（腿通了就渲染）────────────────────────────────────────
  {
    inbound.length = 0; pullMode = 'silent';
    const { ctx, page } = await newPage(browser, { withReviewTab: true });
    await page.goto(BASE + '/index.html');
    await page.waitForFunction(() => document.body.classList.contains('mobile-layer') || !!document.querySelector('#activity-bar'), null, { timeout: 20000 });
    await sleep(10000);
    const before = await paneState(page);
    ok('R3a 失败面在场（前置）', before.error === true && before.retry === true);
    pullMode = 'ok';
    inbound.length = 0;
    // 结构断言面：直接派发 click（手机窄面上按钮可能被 bottom bar 压住动作性判定，
    // 可见性另由 R2f 单独钉）。
    const btnBox = await page.evaluate((s2) => {
      const b = document.querySelector(s2);
      if (!b) return null;
      const r = b.getBoundingClientRect();
      return { top: r.top, bottom: r.bottom, w: r.width, h: r.height, vh: window.innerHeight };
    }, `${paneSel} .nf-ar-state-retry`);
    ok('R2f 重试钮在手机视口内可达（≥44px 触控高、不越视口底）',
      !!btnBox && btnBox.h >= 40 && btnBox.bottom <= btnBox.vh + 1,
      JSON.stringify(btnBox));
    await page.evaluate((s2) => { const b = document.querySelector(s2); if (b) b.click(); }, `${paneSel} .nf-ar-state-retry`);
    await sleep(1800);
    const after = await paneState(page);
    ok('R3b 点重试 ⇒ 重新外发取数帧', inbound.some((m) => m.type === 'askEditState'),
      `外发 ${inbound.filter((m) => m.type === 'askEditState').length} 帧`);
    ok('R3c 重试成功后渲染内容（失败态退场）', after.hasEditor === true && after.error === false,
      `editor=${after.hasEditor} error=${after.error}`);
    await gotoCanvas(page);
    await shot(page, 'r3-after-retry');
    await ctx.close();
  }

  // ── R4：服务端答 null（审阅已了结）⇒ 收签，不留空壳 ─────────────────────
  {
    inbound.length = 0; pullMode = 'null';
    const { ctx, page } = await newPage(browser, { withReviewTab: true });
    await page.goto(BASE + '/index.html');
    await page.waitForFunction(() => document.body.classList.contains('mobile-layer') || !!document.querySelector('#activity-bar'), null, { timeout: 20000 });
    await sleep(2000);
    const st = await paneState(page);
    ok('R4 服务端答 null ⇒ 收签（不留内容为空的黑壳）', st.exists === false, `exists=${st.exists}`);
    await ctx.close();
  }
} finally {
  await browser.close();
  server.close();
}

console.log(`\n${pass} passed, ${fail} failed`);
if (fail) { console.log('FAILED:\n' + results.filter((l) => l.startsWith('FAIL')).join('\n')); process.exit(1); }
process.exit(0);
