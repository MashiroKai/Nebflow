// panel-width-reset.spec.mjs — 面板宽度在社交切换/窗口 resize 时被重置（bug/panel-width-reset）验收钉。
//
// 根因（问答分身逐行核对）：主宿主布局文件的 relayoutHeader() 用合成 window resize
// 让 header 重新量宽（切社交、切回各触发一次）；画布模块的 resize 监听守卫只认
// canvas-panel 的 inline flex（`panel.style.flex`），而列宽手柄模块把拖拽宽度写进
// documentElement 的 --canvas-width 并显式清空 inline flex ⇒ 守卫永不命中 ⇒ 每次合成
// resize（以及真实窗口 resize）都把画布宽度打回 50/50。连带 pinnedWidth('canvas') 只读
// inline flex ⇒ saveWidths() 存不下拖拽后的画布宽度（只有 closeCanvas 存一次）。
//
// 修法：A) 列宽手柄模块 pinnedWidth('canvas') 改读 documentElement 上的 --canvas-width，
//          并导出 hasPinnedWidth(name)/pinnedCanvasWidth() 查询；saveWidths 随之能存。
//       B) 画布模块 resize 守卫改用该查询：已钉则跳过 computeOpenWidth 重算。
//
// 断言（真 DOM 几何 + CSS 变量实测，桌面 1440×900）：
//   S1 开画布：body.canvas-open + --canvas-width 为对半默认值
//   S2 拖 main|canvas resizer：--canvas-width 变为非对半宽度，面板实测宽跟随
//   S3 【场景核心】切社交（mountInMain）→ 切回（unmountFromMain）：--canvas-width 不变
//   S4 真实窗口 resize（1440→1500→1440）：--canvas-width 不变
//   S5 拖后持久化：localStorage col_widths.canvas === 拖后宽度
//   S6 拖完刷新：页面重载后画布重开，宽度恢复为拖后宽度
//   S7 侧栏行为不变：拖 sidebar|main resizer → inline flex + localStorage，刷新后恢复
//   S8 全程零 pageerror
//
// 定点负控（在 git 层面执行）：只回退 B（画布守卫）改动、保留 A ⇒ S3/S4 红、S5/S6/S7 不红
// （红因收敛在守卫本身；持久化与侧栏路径不受牵连）。
//
// 运行：node tests/panel-width-reset.spec.mjs
// 可选 env：PORT（默认 8247）、PWR_SHOTS_DIR（截图目录）

import { chromium } from 'playwright';
import { mkdirSync, readFileSync } from 'node:fs';
import { createServer } from 'node:http';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const WEB_DIR = resolve(HERE, '../src/main/resources/web');
const PORT = Number(process.env.PORT || 8247);
const BASE = `http://127.0.0.1:${PORT}`;
const SHOTS_DIR = process.env.PWR_SHOTS_DIR || resolve(HERE, '../evidence/panel-width-reset/shots');
mkdirSync(SHOTS_DIR, { recursive: true });

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

// ── 静态服务（serve 真实 web/ 前端源码树）──
const MIME = {
  '.html': 'text/html; charset=utf-8', '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8', '.css': 'text/css; charset=utf-8',
  '.json': 'application/json', '.svg': 'image/svg+xml', '.png': 'image/png',
  '.woff2': 'font/woff2', '.woff': 'font/woff', '.ttf': 'font/ttf', '.ico': 'image/x-icon',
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
  } catch {
    res.writeHead(404); res.end('not found');
  }
});
await new Promise((r) => server.listen(PORT, '127.0.0.1', r));

let pass = 0, fail = 0;
const results = [];
function ok(name, cond, detail = '') {
  const line = `${cond ? 'PASS' : 'FAIL'}  ${name}${detail ? '  — ' + detail : ''}`;
  results.push(line);
  console.log(line);
  if (cond) pass++; else fail++;
}

const HTML_DOC = '<!doctype html><html><head><meta charset="utf-8"></head><body><h1>宽度验收</h1><p>面板宽度切换重置修复的场景夹具。</p></body></html>';

async function boot(browser, { viewport = { width: 1440, height: 900 }, colorScheme = 'dark' } = {}) {
  const ctx = await browser.newContext({ viewport, colorScheme, locale: 'zh-CN' });
  await ctx.addInitScript(() => {
    localStorage.setItem('nebflow_token', 'e2e-token');
    localStorage.setItem('neblink_token', 'e2e-token');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('neblink_locale', 'zh-CN');
    localStorage.setItem('stand_sw', '0');
    localStorage.setItem('nebflow_canvas_tabs', JSON.stringify({ v: 2, tabs: [] }));
    localStorage.setItem('neblink_canvas_tabs', JSON.stringify({ v: 2, tabs: [] }));
    Object.defineProperty(navigator.serviceWorker, 'register', { value: () => new Promise(() => {}), configurable: true });
  });
  const page = await ctx.newPage();
  const errors = [];
  page.on('pageerror', (e) => errors.push(String(e.message || e).slice(0, 240)));
  page.on('console', (m) => { if (m.type() === 'error' && !/Failed to load resource/.test(m.text())) errors.push('console: ' + m.text().slice(0, 200)); });
  await page.route('**/agents/**', (r) => r.fulfill({ status: 200, contentType: 'application/json', body: '{}' }));
  await page.route('**/api/**', (r) => {
    const u = decodeURIComponent(r.request().url());
    if (u.includes('/api/nf-file')) return r.fulfill({ status: 200, contentType: 'text/html; charset=utf-8', body: HTML_DOC });
    return r.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
  });
  await page.routeWebSocket(/\/ws/, (ws) => {
    const cfg = () => ws.send(JSON.stringify({ type: 'configData', config: '{}', configured: true, onboarding: 'done', models: [], defaults: {} }));
    const ses = () => ws.send(JSON.stringify({ type: 'sessionList', sessions: [{ id: 'pwr-root', name: 'root', agentName: 'Nebula' }], folders: [], activeId: 'pwr-root' }));
    cfg(); ses();
    ws.onMessage((raw) => {
      let m; try { m = JSON.parse(raw); } catch { return; }
      if (m.type === 'getConfig') cfg();
      else if (m.type === 'getSessions' || m.type === 'listSessions') ses();
      else if (m.type === 'getHistory') ws.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0 }));
      else if (m.type === 'ping') ws.send(JSON.stringify({ type: 'pong' }));
    });
  });
  await page.goto(BASE + '/index.html');
  await page.waitForFunction(async () => {
    const s = (await import('/js/state.js')).default;
    return s.activeSessionId && s.ws && s.ws.readyState === 1;
  }, null, { timeout: 20000 });
  await page.waitForSelector('#activity-bar', { timeout: 15000 });
  await sleep(600);
  return { ctx, page, errors };
}

async function openCanvasItem(page) {
  await page.evaluate(() => {
    window.dispatchEvent(new CustomEvent('workspace-open-item', {
      detail: { id: 'file:/tmp/pwr/report.html', itemType: 'html', title: '宽度验收.html', content: '<h1>宽度验收</h1>', absPath: '/tmp/pwr/report.html', pinned: true },
    }));
  });
  await page.waitForSelector('.canvas-tab-pane[data-tab-id="file:/tmp/pwr/report.html"]', { timeout: 15000, state: 'attached' });
  await page.waitForFunction(() => document.body.classList.contains('canvas-open'), null, { timeout: 15000 });
  await sleep(600); // CSS flex-basis 过渡（~0.32s）+ 余量
}

/** 真实拖拽一个 .col-resizer 手柄（mousedown → 分步 mousemove → mouseup）。 */
async function dragHandle(page, sel, dx) {
  const box = await page.locator(sel).boundingBox();
  if (!box) throw new Error('resizer handle not visible: ' + sel);
  const cx = box.x + box.width / 2, cy = box.y + box.height / 2;
  await page.mouse.move(cx, cy);
  await page.mouse.down();
  await page.mouse.move(cx + dx, cy, { steps: 8 });
  await page.mouse.up();
  await sleep(500); // saveWidths + 过渡收尾
}

/** 一帧读全关键状态（同帧采样，避免跨帧错位）。 */
const readState = (page) => page.evaluate(() => {
  const lsKey = Object.keys(localStorage).find((k) => k.endsWith('col_widths')) || null;
  let ls = null;
  if (lsKey) { try { ls = JSON.parse(localStorage.getItem(lsKey) || 'null'); } catch { ls = null; } }
  const panel = document.getElementById('canvas-panel');
  const sb = document.getElementById('sidebar');
  return {
    cw: parseFloat(document.documentElement.style.getPropertyValue('--canvas-width')) || null,
    panelW: panel ? Math.round(panel.getBoundingClientRect().width) : null,
    canvasOpen: document.body.classList.contains('canvas-open'),
    overlayForm: document.body.classList.contains('canvas-overlay'),
    sbFlex: sb ? sb.style.flex : null,
    sbW: sb ? Math.round(sb.getBoundingClientRect().width) : null,
    ls,
  };
});

/** 社交切换（真实模块路径）：mountInMain 载入会话窗（切到社交），unmountFromMain 切回。 */
async function switchSocialAndBack(page) {
  await page.evaluate(async () => {
    const mod = await import('/js/messages/mainHost.js');
    const overlay = document.createElement('div');
    const modal = document.createElement('div');
    const head = document.createElement('div');
    mod.mountInMain({ overlay, modal, head, convId: 'e2e-social', convName: 'E2E 会话', onReturn: () => {} });
  });
  await sleep(450);
  await page.evaluate(async () => {
    const mod = await import('/js/messages/mainHost.js');
    mod.unmountFromMain();
  });
  await sleep(450);
}

const browser = await chromium.launch();
try {
  /* ════════ 主腿：画布宽度在社交切换 / 窗口 resize / 刷新下的保持 ════════ */
  {
    const { ctx, page, errors } = await boot(browser);
    await openCanvasItem(page);

    const s1 = await readState(page);
    ok('S1 开画布：面板开 + --canvas-width 为对半默认值（=面板实测宽）',
      s1.canvasOpen && !!s1.cw && Math.abs(s1.cw - s1.panelW) <= 2,
      `cw=${s1.cw} panelW=${s1.panelW}`);

    // S2 拖 main|canvas resizer：canvas 是 data-right，往左拖（dx<0）→ canvas 变宽
    await dragHandle(page, '.col-resizer[data-left="main"]', -160);
    const s2 = await readState(page);
    const dragged = s2.cw;
    ok('S2 拖 main|canvas resizer：--canvas-width 变为非对半宽（|Δ|>50）且面板实测宽跟随',
      !!dragged && Math.abs(dragged - s1.cw) > 50 && Math.abs(dragged - s2.panelW) <= 2,
      `before=${s1.cw} after=${dragged} panelW=${s2.panelW}`);
    await page.screenshot({ path: join(SHOTS_DIR, 'after-drag.png') }).catch(() => {});

    // S3 场景核心：切社交 → 切回，宽度不变
    await switchSocialAndBack(page);
    const s3 = await readState(page);
    ok('S3 切社交→切回：--canvas-width 保持拖后宽度（±1）且面板实测宽不变',
      !!s3.cw && Math.abs(s3.cw - dragged) <= 1 && Math.abs(s3.panelW - dragged) <= 2,
      `dragged=${dragged} after-switch=${s3.cw} panelW=${s3.panelW}`);
    await page.screenshot({ path: join(SHOTS_DIR, 'after-social-switch-back.png') }).catch(() => {});

    // S4 真实窗口 resize：变宽再变回，宽度都不重置
    await page.setViewportSize({ width: 1500, height: 900 });
    await sleep(450);
    const s4a = await readState(page);
    await page.setViewportSize({ width: 1440, height: 900 });
    await sleep(450);
    const s4b = await readState(page);
    ok('S4 真实窗口 resize（1440→1500→1440）：--canvas-width 两步都保持拖后宽度（±1）',
      !!s4a.cw && Math.abs(s4a.cw - dragged) <= 1 && !!s4b.cw && Math.abs(s4b.cw - dragged) <= 1,
      `at1500=${s4a.cw} back1440=${s4b.cw} dragged=${dragged}`);

    // S5 拖后持久化：localStorage col_widths.canvas === 拖后宽度
    const s5 = await readState(page);
    ok('S5 拖后持久化：localStorage col_widths.canvas === 拖后宽度',
      !!s5.ls && Number.isFinite(s5.ls.canvas) && Math.abs(s5.ls.canvas - dragged) <= 1,
      `ls=${JSON.stringify(s5.ls)} dragged=${dragged}`);

    // S6 拖完刷新：重载后画布重开，宽度恢复拖后值
    await page.reload();
    await page.waitForFunction(() => document.body.classList.contains('canvas-open'), null, { timeout: 15000 })
      .catch(async () => {
        // 兜底：若 boot 未自动重开，重放同一 workspace-open-item（observer 仍会在
        // canvas-open 加入时触发 restoreWidths 恢复 localStorage 里的宽度）。
        await openCanvasItem(page);
      });
    await sleep(1200);
    const s6 = await readState(page);
    ok('S6 拖完刷新：画布重开且 --canvas-width 恢复拖后宽度（±2）',
      s6.canvasOpen && !!s6.cw && Math.abs(s6.cw - dragged) <= 2,
      `after-reload=${s6.cw} dragged=${dragged}`);

    await page.screenshot({ path: join(SHOTS_DIR, 'spec-after-reload.png') }).catch(() => {});
    ok('S8 主腿零 pageerror', errors.length === 0, errors.slice(0, 2).join(' | '));
    await ctx.close();
  }

  /* ════════ 侧栏腿：宽度行为不变（inline flex + localStorage，刷新恢复）════════ */
  {
    const { ctx, page, errors } = await boot(browser);
    const s0 = await readState(page);
    const w0 = s0.sbW; // 拖前基准用实测渲染宽（拖前侧栏无 inline flex）
    await dragHandle(page, '.col-resizer[data-left="sidebar"]', 80);
    const s7a = await readState(page);
    const w1 = s7a.sbFlex ? parseFloat(s7a.sbFlex.match(/([\d.]+)px\s*$/)?.[1]) : null;
    ok('S7a 拖 sidebar|main resizer：sidebar 走 inline flex（0 0 Xpx）且 X = 原宽+80、localStorage.sidebar 记账',
      s7a.sbFlex && s7a.sbFlex.startsWith('0 0 ') && w0 != null && w1 != null && Math.abs(w1 - (w0 + 80)) <= 2
        && !!s7a.ls && Math.abs((s7a.ls.sidebar || 0) - w1) <= 1,
      `w0=${w0} flex1=${s7a.sbFlex} ls=${JSON.stringify(s7a.ls)}`);

    await page.reload();
    await page.waitForSelector('#activity-bar', { timeout: 15000 });
    await sleep(800);
    const s7b = await readState(page);
    const w2 = s7b.sbFlex ? parseFloat(s7b.sbFlex.match(/([\d.]+)px\s*$/)?.[1]) : null;
    ok('S7b 刷新后侧栏宽度恢复（行为不变回归闸）',
      s7b.sbFlex && s7b.sbFlex.startsWith('0 0 ') && w2 != null && Math.abs(w2 - w1) <= 2,
      `flex=${s7b.sbFlex} before-reload=${w1}`);
    ok('S8 侧栏腿零 pageerror', errors.length === 0, errors.slice(0, 2).join(' | '));
    await ctx.close();
  }
} finally {
  await browser.close();
  server.close();
}

console.log(results.join('\n'));
console.log(`\n═══ panel-width-reset: ${pass} PASS / ${fail} FAIL ═══`);
process.exit(fail ? 1 : 0);
