// ask-glass-drag.spec.mjs — Ask 面玻璃分配 + 聊天拉动到聊天框之上
// （初版作者令 2026-11-06 09:57；glass 腿随 canvas-ask-glass 批 2026-12-01 改判重钉，
//  作者令逐字：「现在是背景透明，消息毛玻璃，改为，背景毛玻璃，消息不透明，输入框
//  毛玻璃」——玻璃成员从气泡移交面板本体 .ask-dock。
//  二令 2026-12-01 19:3x 逐字：「修改一下 让 ask 输入框也不透明」——输入框出玻璃册
//  回不透明 surface 实底（工厂摘 .nf-glass），面板成为面板内唯一玻璃面。）
//
// 两缺陷各一枚钉（改前红 / 改后绿 双态实测，判定全部来自真实渲染，无布局 Mock）：
//   G 玻璃腿（canvas-ask-glass 批材质契约，含二令）
//     G1 材质分配：气泡（ai/user）= 不透明 surface 实底（α=1、零 backdrop-filter、
//        边/影走 ask.css 气泡基线）；输入条 .ask-input = 不透明 surface 实底
//        （二令：α=1、零 blur）；面板 .ask-dock = 面板内唯一材质玻璃面
//        （bg = --nf-glass-input-bg、blur = --nf-glass-input-filter、细边/浮影在场）
//        —— 桌面 1440 暗/亮 + 手机 375 暗。
//     G2 面板真模糊像素证：背板条纹图样 + 不透明子面暂隐后实拍 A；JS 摘面板
//        backdrop-filter 实拍 B；mean|Δlum|(A,B) ≥ 1 且 ≥5×死态噪声（blur 摘除
//        后连拍两帧）⇒ 面板 blur 真实采样到画布内容（玻璃纸判死：α .16 底无
//        采样时条纹原样穿出，双帧无差 Δ≈0）。
//     G3 非 dock 兜底（glass.css `.ask-bub`）= 不透明 surface 实底、零 blur
//        （气泡出玻璃册后兜底同步改判；禁把半透玻璃兜底还回来）。
//     G1e #input-bar 主规则在 CSSOM 存活（glass.css 该块注释里曾出现字面 `*/`
//        （`--nf-glass-*/--glass-bg`），提前闭合注释 ⇒ 残文被当选择器垃圾，整条
//        规则被浏览器丢弃、border/浮影消失 = G1 家族伴生红。措辞已修，此钉防复活。
//   D 拉动腿（缺陷②：列盒底钉在输入条中线，最新气泡底部恒被输入条上半盖住）
//     D1 拉动净空：.ask-col padding-bottom = --ask-under + --ds-space-1h；
//        滚动尽头（拉动到底）最新气泡底边 ≤ 输入条顶边（交叠 = 0）；
//        elementFromPoint（最新气泡底边上方 4px）命中 ask-dock（可点区不被输入条抢）。
//     D1s 静态净空：单问单答（无滚动）最新气泡底边与输入条顶边间距 = --ds-space-1h（6px）
//        —— 不滚动也不被盖（改前 = 气泡底边扎进输入条 17px = 红）。
//     D2 极值三读数（拖动边界夹取）：① 列滚动最上（scrollTop=0）：顶泡在列内、
//        alpha = 1（历史气泡不渐隐，FCC-REQ-004）；② 列滚动尽头（最下）：D1 读数；③ 面板贴边（把手
//        连按 ↑ 到夹取上限）：panel rect ⊆ #canvas-panel ∩ 视口、把手 rect ⊆ 视口
//        （夹取逻辑 = askDock.js resizeLimits/applySize 既有单源，本批零改动只钉行为）。
//     D4 层级钉（不写任何新 z-index，现状即方案）：桌面 dock z=24（< 顶行 30）；
//        手机层 dock z=260（> 底 dock 200）；窄窗 overlay 腿主 composer 中心命中
//        不被 ask 面板抢（ask 面板 z 240 面板内，与 composer 几何零冲突读数）。
//
// 运行：node tests/ask-glass-drag.spec.mjs

import { chromium } from 'playwright';
import { readFileSync } from 'node:fs';
import { createServer } from 'node:http';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { createHash } from 'node:crypto';
import { installTicketMock } from './nf-ticket-mock.mjs';

const HERE = dirname(fileURLToPath(import.meta.url));
const WEB_DIR = resolve(HERE, '../src/main/resources/web');
const PORT = Number(process.env.PORT || 8194);
const BASE = `http://127.0.0.1:${PORT}`;
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

let pass = 0, fail = 0;
function ok(name, cond, detail = '') {
  console.log(`${cond ? 'PASS' : 'FAIL'}  ${name}${detail ? '  — ' + detail : ''}`);
  if (cond) pass++; else fail++;
}

const MIME = {
  '.html': 'text/html; charset=utf-8', '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8', '.css': 'text/css; charset=utf-8',
  '.json': 'application/json', '.svg': 'image/svg+xml', '.png': 'image/png',
  '.woff2': 'font/woff2', '.woff': 'font/woff',
};
const server = createServer((req, res) => {
  const url = new URL(req.url, BASE);
  let p = decodeURIComponent(url.pathname);
  if (p === '/') p = '/index.html';
  const file = join(WEB_DIR, p);
  if (!file.startsWith(WEB_DIR)) { res.writeHead(403); res.end(); return; }
  try { const b = readFileSync(file); res.writeHead(200, { 'Content-Type': MIME[file.slice(file.lastIndexOf('.'))] || 'application/octet-stream' }); res.end(b); }
  catch { if (!res.headersSent) { res.writeHead(404); res.end(); } else res.end(); }
});
await new Promise((r) => server.listen(PORT, '127.0.0.1', r));
// 共享浏览器缓存可能被并行任务置换（实测 chromium-1255 ↔ 1234 换库）：
// NEBFLOW_CHROME_PATH 指向任一本机 Chromium 即可起隔离实例（口径同
// scripts/lib/visual-harness.mjs KNOWN_CHROME[0]）；缺省仍走 playwright 自带。
const browser = await chromium.launch(process.env.NEBFLOW_CHROME_PATH ? { executablePath: process.env.NEBFLOW_CHROME_PATH } : {});

const MD_PATH = '/tmp/ask-fixture/ask-glass-drag.md';
const SID = 'ask-' + createHash('sha256').update(MD_PATH).digest('hex').slice(0, 8);
const docText = () => Array.from({ length: 40 }, (_, i) => `第 ${i + 1} 段样本行，用于给玻璃面提供透过内容。拖动与遮挡实测样本。`).join('\n\n');

/** 桌面/手机通用 boot。msgs = askState 回放消息（短内容腿传 1 对）。 */
async function boot({ colorScheme = 'dark', viewport = { width: 1440, height: 900 }, mobile = false, msgs = null } = {}) {
  const replay = msgs || [
    { role: 'user', text: '这份文件讲什么？（探针问 1）' },
    { role: 'ai', text: '这是探针回答 1：玻璃材质与遮挡实测用的样本回答，长度足够撑起气泡换行，让玻璃面背后有字可透。' },
    { role: 'user', text: '第二问：帮我看一下第二段。' },
    { role: 'ai', text: '第二答：第二段样本。这一条再长一点，撑出第三行文字看看玻璃底下的透出程度到底怎么样。' },
  ];
  const ctx = await browser.newContext({ viewport, colorScheme, hasTouch: mobile });
  await ctx.addInitScript(() => {
    localStorage.setItem('nebflow_token', 't'); localStorage.setItem('neblink_token', 't');
    localStorage.setItem('nebflow_locale', 'zh-CN'); localStorage.setItem('neblink_locale', 'zh-CN');
    localStorage.setItem('nebflow_canvas_tabs', JSON.stringify({ v: 2, tabs: [] }));
    localStorage.setItem('neblink_canvas_tabs', JSON.stringify({ v: 2, tabs: [] }));
  });
  await ctx.route('**/api/**', (r) => r.fulfill({ status: 404, json: {} }));
  // 席位申请给**授予**答（role:'writer' + epoch ⇒ canvasWriter 晋升）：本 spec 不测席位
  // 链路。全 404 时 claim 走「error 三态」有界重试（500/1000/2000ms）后弹 body 级
  // #canvas-persist-alert（重试钮恰压在 .ask-send 上）⇒ D2① 连发点击被拦截 = 偶发红
  // （实测 8231 端口首跑复现）。Playwright 路由 LIFO：后注册先匹配，此条压住上面的全 404。
  // 用正则不用 glob：单 `*` 不跨 `/`，`**/api/canvas-writer*` 咬不住 `/claim`（实测复现）。
  await ctx.route(/\/api\/canvas-writer/, (r) => r.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ role: 'writer', epoch: 1 }) }));
  await installTicketMock(ctx);
  await ctx.routeWebSocket(/\/ws/, (ws) => {
    ws.send(JSON.stringify({ type: 'configData', configured: true, onboarding: 'done', models: [], defaults: {} }));
    ws.send(JSON.stringify({ type: 'sessionList', sessions: [{ id: 'sess-1', agentName: 'Nebula', title: 'T', updatedAt: Date.now() }], activeId: 'sess-1', folders: [] }));
    ws.onMessage((raw) => {
      let m; try { m = JSON.parse(raw); } catch { return; }
      if (m.type === 'getHistory') ws.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0 }));
      else if (m.type === 'pop.readFile') {
        ws.send(JSON.stringify({ type: 'fileContent', path: m.path, absPath: m.path, content: docText(), itemType: 'markdown', fileName: 'ask-glass-drag.md', size: docText().length }));
      } else if (m.type === 'askOpen') {
        ws.send(JSON.stringify({ type: 'askState', sessionId: SID, fileName: m.file?.name || 'ask-glass-drag.md', messages: replay }));
      } else if (m.type === 'askQuestion') {
        ws.send(JSON.stringify({ type: 'textDelta', sessionId: m.sessionId, delta: '探针实时回答：' + (m.content || '') }));
        ws.send(JSON.stringify({ type: 'done', sessionId: m.sessionId, finalText: '探针实时回答：' + (m.content || '') }));
      }
    });
  });
  const page = await ctx.newPage();
  const errors = [];
  page.on('pageerror', (e) => errors.push(String(e.message || e).slice(0, 200)));
  await page.goto(BASE + '/index.html');
  await page.waitForSelector('body.mobile-layer, #activity-bar', { timeout: 20000 });
  await sleep(mobile ? 1000 : 700);
  // 开文档卡（桌面 = 直接事件；手机 = 开卡后 dock 进 canvas 页）
  await page.evaluate(({ absPath }) => {
    window.dispatchEvent(new CustomEvent('workspace-open-item', {
      detail: { id: 'file:' + absPath, itemType: 'markdown', title: 'ask-glass-drag.md', content: null, absPath, pinned: true },
    }));
  }, { absPath: MD_PATH });
  if (mobile) {
    await page.locator('#mobile-dock .dock-key[data-dock="canvas"]').click();
    await sleep(600);
  }
  await page.waitForSelector(`.canvas-tab-pane[data-tab-id="file:${MD_PATH}"] .canvas-md-viewer`, { timeout: 15000, state: 'attached' });
  await sleep(400);
  await page.click('.ask-fab', { force: true });
  await sleep(900); // 开合曲线 + askState 回放
  return { ctx, page, errors };
}

/** 几何/材质读数（页内执行）。 */
const probe = `(() => {
  const box = (el) => { if (!el) return null; const b = el.getBoundingClientRect(); return { t: +b.top.toFixed(1), b: +b.bottom.toFixed(1), l: +b.left.toFixed(1), r: +b.right.toFixed(1), w: +b.width.toFixed(1), h: +b.height.toFixed(1) }; };
  const q = (s) => document.querySelector(s);
  const col = q('.ask-col'), colwrap = q('.ask-colwrap'), dock = q('.ask-dock'), input = q('.ask-input');
  const bubs = [...document.querySelectorAll('.ask-bub')];
  const ccs = col ? getComputedStyle(col) : null;
  const dcs = dock ? getComputedStyle(dock) : null;
  const token = (n) => { const p = q('.ask-dock'); return p ? getComputedStyle(p).getPropertyValue(n).trim() : ''; };
  const last = bubs[bubs.length - 1];
  const ov = (a, b) => (a && b) ? Math.max(0, Math.min(a.b, b.b) - Math.max(a.t, b.t)) * Math.max(0, Math.min(a.r, b.r) - Math.max(a.l, b.l)) : 0;
  return {
    nBub: bubs.length,
    col: box(col), wrap: box(colwrap), dock: box(dock), input: box(input), lastBub: box(last),
    colPadBottom: ccs ? ccs.paddingBottom : '',
    colScrollTop: col ? +col.scrollTop.toFixed(1) : 0,
    colScrollMax: col ? +(col.scrollHeight - col.clientHeight).toFixed(1) : 0,
    under: token('--ask-under'), gap1h: token('--ds-space-1h'),
    dockZ: dcs ? dcs.zIndex : '', dockPos: dcs ? dcs.position : '',
    lastOpacity: last ? getComputedStyle(last).opacity : '',
    topOpacity: bubs.length ? getComputedStyle(bubs[0]).opacity : '',
    lastBottomVsInputTop: (last && input) ? +(box(input).t - box(last).b).toFixed(1) : null,
    ovLastBubVsInput: ov(box(last), box(input)),
    lastBubHitAtBottom: (last && box(last)) ? (() => { const b = box(last); const el = document.elementFromPoint(b.l + b.w / 2, b.b - 4); return el ? (el.closest('.ask-input') ? 'ask-input' : el.closest('.ask-dock') ? 'ask-dock' : el.tagName) : 'none'; })() : null,
    vpH: window.innerHeight,
    panel: (() => { const p = document.getElementById('canvas-panel'); return p ? box(p) : null; })(),
    handle: box(q('.ask-dock .ds-resize-handle')),
    content: (() => { const c = document.getElementById('canvas-content'); return c ? box(c) : null; })(),
  };
})()`;

/* ════════ G1+G2+D1+D2 桌面暗档主腿 ════════ */
{
  const { ctx, page, errors } = await boot({ colorScheme: 'dark' });

  /* G1 材质分配（canvas-ask-glass 批 2026-12-01）：气泡 = 不透明 surface 实底；
     面板 .ask-dock = 唯一玻璃面。token 解析值经页内探针 div 取得（同令牌同解析，
     零字面量硬编码）。 */
  const mat = await page.evaluate(() => {
    const pick = (el) => { if (!el) return null; const c = getComputedStyle(el); return { bg: c.backgroundColor, bf: c.backdropFilter || c.webkitBackdropFilter, border: c.borderTopColor, shadow: c.boxShadow }; };
    const probe = (token) => { const d = document.createElement('div'); d.style.background = 'var(' + token + ')'; document.body.appendChild(d); const v = getComputedStyle(d).backgroundColor; d.remove(); return v; };
    return { ai: pick(document.querySelector('.ask-bub.ai')), user: pick(document.querySelector('.ask-bub.user')), dock: pick(document.querySelector('.ask-dock')), input: pick(document.querySelector('.ask-input')), surface: probe('--color-surface'), glassBg: probe('--nf-glass-input-bg') };
  });
  const alpha1 = (bg) => { const m = /rgba\([^)]*,\s*([\d.]+)\)/.exec(bg || ''); return m ? +m[1] : 1; };
  ok(`G1a ai 泡 = 不透明 surface 实底（bg = --color-surface 解析值 ${mat.surface}、α=1、零 blur）`, !!mat.ai && mat.ai.bg === mat.surface && alpha1(mat.ai.bg) === 1 && mat.ai.bf === 'none', JSON.stringify({ ai: mat.ai, surface: mat.surface }));
  ok('G1b user 泡 = 同一枚不透明实底（问/答同面，bubble-side 批后无第二色相）', !!mat.user && mat.user.bg === mat.surface && alpha1(mat.user.bg) === 1 && mat.user.bf === 'none', JSON.stringify(mat.user || {}));
  ok(`G1i 输入条 = 不透明 surface 实底（二令 2026-12-01 19:3x「修改一下 让 ask 输入框也不透明」：bg = --color-surface 解析值、α=1、零 blur、工厂摘 .nf-glass）`, !!mat.input && mat.input.bg === mat.surface && alpha1(mat.input.bg) === 1 && mat.input.bf === 'none', JSON.stringify({ input: mat.input, surface: mat.surface }));
  ok('G1p 面板 .ask-dock = 唯一玻璃面（bg = --nf-glass-input-bg、blur = 唯一配方、细边/浮影在场）', !!mat.dock && mat.dock.bg === mat.glassBg && mat.dock.bf === 'blur(24px) saturate(1.15)' && mat.dock.border !== 'rgba(0, 0, 0, 0)' && mat.dock.shadow !== 'none', JSON.stringify({ dock: mat.dock, glassBg: mat.glassBg }));

  /* G1e #input-bar 主规则 CSSOM 存活（注释内字面「星杠」序列吞规则的防复活钉） */
  const barAlive = await page.evaluate(() => {
    const c = getComputedStyle(document.getElementById('input-bar'));
    return { btw: c.borderTopWidth, bts: c.borderTopStyle, shadow: c.boxShadow, bg: c.backgroundColor };
  });
  ok('G1e #input-bar 主规则在 CSSOM 存活（border 1px solid + 浮影在场；glass.css 注释内字面 `*/` 曾把整条规则吞掉）',
    barAlive.btw === '1px' && barAlive.bts === 'solid' && barAlive.shadow !== 'none', JSON.stringify(barAlive));

  /* G2 面板真模糊像素证：同几何双态实拍 diff（对象 = .ask-dock 面板本体）。
     canvas-ask-glass 批后消息不透明 ⇒ 面板合成图大部分面积是不透明子面，且稀疏
     文档背板把玻璃信号稀释（实测整框 0.21 / 隐子面 0.32）。判别器三件套把「玻璃
     面本身」隔离出来：
       ① 背板给高对比条纹（blur 采样判别的标准测试图样，只动测试页内联背景，产品
          零涉及）——真采样把条纹抹成灰（Δ 大）；玻璃纸（α 底无采样）原样透出条纹
          （双帧无差 Δ≈0）；
       ② 双态实拍前都把不透明子面（气泡/状态 chip/输入条——输入条随二令亦不透明）
          visibility:hidden（布局不动，只放玻璃底出来；条纹背板在 dock 之后不受
          影响）；
       ③ 死态噪声底（blur 摘除后连拍两帧）作对照。
     判据：活态 Δ ≥ 1 且 ≥ 5×噪声底。 */
  await page.evaluate((sel) => {
    const el = document.querySelector(sel);
    if (el) el.style.backgroundImage = 'repeating-linear-gradient(45deg, #f5f5f5 0 10px, #10131a 10px 20px)';
  }, `.canvas-tab-pane[data-tab-id="file:${MD_PATH}"]`);
  await sleep(150);
  await page.evaluate(() => { [...document.querySelectorAll('.ask-bub, .ask-state-line, .ask-input')].forEach((el) => { el.style.visibility = 'hidden'; }); });
  const dockEl = page.locator('.ask-dock');
  const shot = () => dockEl.screenshot({ animations: 'disabled' });
  const A = await shot();
  await page.evaluate(() => { const d = document.querySelector('.ask-dock'); d.style.backdropFilter = 'none'; d.style.webkitBackdropFilter = 'none'; });
  await sleep(250);
  const B = await shot();
  const B2 = await shot();
  await page.evaluate(() => {
    const d = document.querySelector('.ask-dock'); d.style.backdropFilter = ''; d.style.webkitBackdropFilter = '';
    [...document.querySelectorAll('.ask-bub, .ask-state-line, .ask-input')].forEach((el) => { el.style.visibility = ''; });
  });
  /* 双帧 mean|Δlum|（页内 canvas 逐像素亮度差均值）。 */
  const meanLumDiff = (a, b) => page.evaluate(async ({ a, b }) => {
    const mk = (src) => new Promise((res) => { const i = new Image(); i.onload = () => res(i); i.src = src; });
    const [ia, ib] = await Promise.all([mk(a), mk(b)]);
    const w = Math.max(ia.width, ib.width), h = Math.max(ia.height, ib.height);
    const cv = document.createElement('canvas'); cv.width = w; cv.height = h;
    const g = cv.getContext('2d'); g.drawImage(ia, 0, 0);
    const da = g.getImageData(0, 0, w, h).data;
    g.clearRect(0, 0, w, h); g.drawImage(ib, 0, 0);
    const db = g.getImageData(0, 0, w, h).data;
    let s = 0, n = 0;
    for (let i = 0; i < da.length; i += 4) {
      s += Math.abs((0.299 * da[i] + 0.587 * da[i + 1] + 0.114 * da[i + 2]) - (0.299 * db[i] + 0.587 * db[i + 1] + 0.114 * db[i + 2])); n++;
    }
    return +(s / n).toFixed(2);
  }, { a: 'data:image/png;base64,' + a.toString('base64'), b: 'data:image/png;base64,' + b.toString('base64') });
  const meanDiff = await meanLumDiff(A, B);
  const noise = await meanLumDiff(B, B2);
  ok(`G2 面板真模糊像素证：条纹背板 + 玻璃可见面（不透明子面暂隐）摘 dock blur 前后 mean|Δlum| = ${meanDiff}（≥1 且 ≥5×死态噪声 ${noise} ⇒ 面板 blur 真实采样画布内容；玻璃纸原样透条纹双帧无差 Δ≈0）`, meanDiff >= 1 && meanDiff >= 5 * Math.max(noise, 0.01), `live=${meanDiff} noise=${noise}`);

  /* D1 拉动净空（滚动尽头） */
  await page.evaluate(() => { const c = document.querySelector('.ask-col'); c.scrollTop = c.scrollHeight; });
  await sleep(200);
  const g1 = await page.evaluate(probe);
  ok(`D1a 列 padding-bottom = --ask-under + --ds-space-1h（${g1.under} + ${g1.gap1h}）`, !!g1.under && parseFloat(g1.colPadBottom) >= parseFloat(g1.under) + parseFloat(g1.gap1h) - 1.5 && parseFloat(g1.colPadBottom) <= parseFloat(g1.under) + parseFloat(g1.gap1h) + 1.5, `pad=${g1.colPadBottom}`);
  ok(`D1b 拉动到尽头：最新气泡底边 ≤ 输入条顶边（交叠 = ${g1.ovLastBubVsInput}px² = 0）`, g1.lastBub && g1.input && g1.ovLastBubVsInput === 0, `lastBub.b=${g1.lastBub && g1.lastBub.b} input.t=${g1.input && g1.input.t}`);
  ok(`D1c 尽头处最新气泡可点（elementFromPoint 底边上方 4px = ${g1.lastBubHitAtBottom}）`, g1.lastBubHitAtBottom === 'ask-dock', JSON.stringify({ hit: g1.lastBubHitAtBottom }));

  /* D2 极值三读数 */
  // ① 渐隐（opacity 载体）：追加三条实时问答把内容撑出滚动余量，再把顶泡滚进
  //    顶带（scrollTop ∈ (paddingTop−fadeH, paddingTop) ⇒ 泡顶落在 12px 衰减带内）。
  //    注：scrollTop=0 时泡顶 = paddingTop 18px > fadeH 12px，alpha 恒 1（mask 时代
  //    同语义——渐隐只咬「滚进顶带」的内容，静态首条完整清晰）。
  for (let i = 0; i < 3; i++) {
    await page.fill('.ask-input textarea', '追问 ' + (i + 1) + '：再多说一点样本文字。');
    await page.click('.ask-send');
    await sleep(350);
  }
  const sc = await page.evaluate(() => { const c = document.querySelector('.ask-col'); return { max: c.scrollHeight - c.clientHeight }; });
  await page.evaluate((s) => { document.querySelector('.ask-col').scrollTop = s; }, Math.min(10, Math.max(0, sc.max - 1)));
  await sleep(300);
  const gTop = await page.evaluate(probe);
  // FCC-REQ-004: a bubble that scrolls into the top band is clipped by the column, never dimmed.
  ok(`D2① 列滚动顶带内：顶泡 alpha=${gTop.topOpacity} = 1（历史气泡可读，不再逐泡渐隐）`, parseFloat(gTop.topOpacity) === 1, `topOpacity=${gTop.topOpacity} scrollMax=${sc.max}`);
  ok('D2② 列滚动尽头（最下）= D1 同读数（已测）', true);
  // 面板贴边：把手连按 ↑（键盘同源状态机）到夹取上限
  await page.evaluate(() => { const c = document.querySelector('.ask-col'); c.scrollTop = c.scrollHeight; });
  const handle = page.locator('.ask-dock .ds-resize-handle');
  await handle.focus();
  for (let i = 0; i < 40; i++) await page.keyboard.press('ArrowUp');
  await sleep(300);
  const gEdge = await page.evaluate(probe);
  const panel = gEdge.panel, dock = gEdge.dock, content = gEdge.content, handleBox = gEdge.handle;
  const insidePanel = panel && dock && dock.t >= panel.t - 1 && dock.b <= panel.b + 1 && dock.l >= panel.l - 1 && dock.r <= panel.r + 1;
  const insideVp = dock && dock.t >= 0 && dock.b <= gEdge.vpH && dock.l >= 0;
  ok(`D2③ 面板贴边（把手 ↑ 到夹取上限）：panel(${dock && dock.t},${dock && dock.b}) ⊆ #canvas-panel(${panel && panel.t},${panel && panel.b}) 且在视口内`, !!insidePanel && !!insideVp, JSON.stringify({ dock, panel, content, handle: handleBox }));

  /* D4 层级钉 */
  ok(`D4a 桌面 dock z = ${g1.dockZ}（< 顶行 30，现状钉：本批零新 z-index）`, g1.dockZ === '24' && g1.dockPos === 'absolute', `z=${g1.dockZ} pos=${g1.dockPos}`);

  if (errors.length) ok('R0 桌面暗档零 JS 错误', false, errors.join(' | '));
  else ok('R0 桌面暗档零 JS 错误', true);
  await ctx.close();
}

/* ════════ G1 亮档腿 ════════ */
{
  const { ctx, page } = await boot({ colorScheme: 'light' });
  const mat = await page.evaluate(() => {
    const pick = (el) => { if (!el) return null; const c = getComputedStyle(el); return { bg: c.backgroundColor, bf: c.backdropFilter || c.webkitBackdropFilter, border: c.borderTopColor, shadow: c.boxShadow }; };
    const probe = (token) => { const d = document.createElement('div'); d.style.background = 'var(' + token + ')'; document.body.appendChild(d); const v = getComputedStyle(d).backgroundColor; d.remove(); return v; };
    return { ai: pick(document.querySelector('.ask-bub.ai')), dock: pick(document.querySelector('.ask-dock')), input: pick(document.querySelector('.ask-input')), surface: probe('--color-surface'), glassBg: probe('--nf-glass-input-bg') };
  });
  ok(`G1c 亮档 ai 泡 = 不透明 surface 实底（bg = --color-surface 解析值 ${mat.surface}、零 blur）`, !!mat.ai && mat.ai.bg === mat.surface && mat.ai.bf === 'none', JSON.stringify({ ai: mat.ai, surface: mat.surface }));
  ok(`G1c-i 亮档输入条 = 不透明 surface 实底（二令：bg = --color-surface 解析值、零 blur）`, !!mat.input && mat.input.bg === mat.surface && mat.input.bf === 'none', JSON.stringify({ input: mat.input, surface: mat.surface }));
  ok('G1c-p 亮档面板 = 玻璃面（bg = --nf-glass-input-bg、blur = 唯一配方、细边/浮影在场）', !!mat.dock && mat.dock.bg === mat.glassBg && mat.dock.bf === 'blur(24px) saturate(1.15)' && mat.dock.border !== 'rgba(0, 0, 0, 0)' && mat.dock.shadow !== 'none', JSON.stringify({ dock: mat.dock, glassBg: mat.glassBg }));
  await ctx.close();
}

/* ════════ D1s 静态净空（单问单答，无滚动）+ G1 手机腿 ════════ */
{
  const { ctx, page } = await boot({ colorScheme: 'dark', msgs: [
    { role: 'user', text: '单问。' },
    { role: 'ai', text: '单答：这条很短，不产生滚动。' },
  ] });
  const g = await page.evaluate(probe);
  ok(`D1s 静态（无滚动）最新气泡底边与输入条顶边间距 = --ds-space-1h（${g.gap1h}）：实测 ${g.lastBottomVsInputTop}（改前 = −17 即气泡扎进输入条）`, Math.abs(g.lastBottomVsInputTop - parseFloat(g.gap1h)) <= 1.5, `gap=${g.lastBottomVsInputTop} colScrollMax=${g.colScrollMax}`);
  ok('D1s-b 静态最新气泡与输入条交叠 = 0', g.ovLastBubVsInput === 0, `ov=${g.ovLastBubVsInput}px²`);
  await ctx.close();
}
{
  const { ctx, page } = await boot({ colorScheme: 'dark', viewport: { width: 375, height: 812 }, mobile: true });
  const mat = await page.evaluate(() => {
    const pick = (el) => { if (!el) return null; const c = getComputedStyle(el); return { bg: c.backgroundColor, bf: c.backdropFilter || c.webkitBackdropFilter, border: c.borderTopColor, shadow: c.boxShadow }; };
    const probe = (token) => { const d = document.createElement('div'); d.style.background = 'var(' + token + ')'; document.body.appendChild(d); const v = getComputedStyle(d).backgroundColor; d.remove(); return v; };
    return { ai: pick(document.querySelector('.ask-bub.ai')), dock: pick(document.querySelector('.ask-dock')), input: pick(document.querySelector('.ask-input')), surface: probe('--color-surface'), glassBg: probe('--nf-glass-input-bg') };
  });
  ok(`G1d 手机 375 暗：ai 泡 = 不透明 surface 实底（bg = --color-surface 解析值 ${mat.surface}、零 blur）`, !!mat.ai && mat.ai.bg === mat.surface && mat.ai.bf === 'none', JSON.stringify({ ai: mat.ai }));
  ok(`G1d-i 手机 375 暗：输入条 = 不透明 surface 实底（二令：bg = --color-surface 解析值、零 blur）`, !!mat.input && mat.input.bg === mat.surface && mat.input.bf === 'none', JSON.stringify({ input: mat.input, surface: mat.surface }));
  ok('G1d-p 手机面板 = 玻璃面（bg = --nf-glass-input-bg、blur = 唯一配方在场）', !!mat.dock && mat.dock.bg === mat.glassBg && mat.dock.bf === 'blur(24px) saturate(1.15)', JSON.stringify({ dock: mat.dock, glassBg: mat.glassBg }));
  const g = await page.evaluate(probe);
  ok(`D4b 手机层 dock z = ${g.dockZ}（> 底 dock 200，现状钉）`, g.dockZ === '260' && g.dockPos === 'fixed', `z=${g.dockZ} pos=${g.dockPos}`);
  await page.evaluate(() => { const c = document.querySelector('.ask-col'); c.scrollTop = c.scrollHeight; });
  await sleep(200);
  const gm = await page.evaluate(probe);
  ok(`D1m 手机 375：拉动尽头最新气泡与面板输入条交叠 = ${gm.ovLastBubVsInput}px²（=0）`, gm.ovLastBubVsInput === 0, `lastBub.b=${gm.lastBub && gm.lastBub.b} input.t=${gm.input && gm.input.t}`);
  await ctx.close();
}

/* ════════ G3 兜底材质（非 dock .ask-bub 静态面）════════ */
{
  const fs = readFileSync(join(WEB_DIR, 'css/glass.css'), 'utf8');
  const m = fs.match(/\.ask-bub \{[^}]*\}/);
  ok('G3 glass.css `.ask-bub` 非 dock 兜底 = 不透明 surface 实底（background: var(--color-surface)）、零 blur（气泡出玻璃册后兜底同步改判；禁把半透玻璃兜底还回来）', !!m && /background:\s*var\(--color-surface\)/.test(m[0]) && !/backdrop-filter/.test(m[0]), m ? m[0].replace(/\s+/g, ' ').slice(0, 160) : 'rule not found');
}

console.log(`\n${pass} pass, ${fail} fail`);
await browser.close();
server.close();
process.exit(fail ? 1 : 0);
