#!/usr/bin/env node
// diff-review-ask-align.spec.mjs — canvas ask 审阅面（.canvas-tab-pane[data-type="askreview"]）
// 与「diff 审阅优化」同一视觉/交互规格的几何与交互断言（作者 2026-12-05 12:42 令：
// 「我们 diff 审阅的优化 好像只做了一半 没有应用到 canvas ask 的 diff 上」）。
//
// 本 spec 只测**几何与命中**（不测业务语义，语义归 canvas-ask-inline-review.spec.mjs）：
//   G1 工具栏归位：动作带/标题段与正文 rect 零相交；折行开关钮不得重现（已退役族）
//   G2 逐块 ✓/× 不压正文：按钮 rect 与所属删除块正文零相交；中心 elementFromPoint
//      命中按钮自身（不是正文）
//   G3 全量带不压正文：同判据；按钮中心命中自身
//   G4 单一染色：行内高亮（.cm-changedText）不得在块高亮之上再叠一层底色
//   G5 可点性：每个动作钮命中区 ≥ 20px（手机档按 44px 规范档读数一并打印）
//   G6 底部留白：正文底到审阅根底之间不得出现「动作带 + 让位」双份占位
//
// 运行：node tests/diff-review-ask-align.spec.mjs
// 可选 env：WEB_DIR（对基点树跑红面）、SHOTS_DIR（截图目录）、PORT。

import { chromium } from 'playwright';
import { createHash } from 'node:crypto';
import { readFileSync, mkdirSync } from 'node:fs';
import { createServer } from 'node:http';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { installTicketMock, ticketGuard } from './nf-ticket-mock.mjs';

const HERE = dirname(fileURLToPath(import.meta.url));
const WEB_DIR = resolve(process.env.WEB_DIR || resolve(HERE, '../src/main/resources/web'));   // 必须 resolve：win 分隔符与注入串不一致时 startsWith 会把全部请求 403
const PORT = Number(process.env.PORT || 0);   // 0 = 临时端口（多会话并行不撞 8117–8300 固定档）
const SHOTS_DIR = process.env.SHOTS_DIR || resolve(HERE, '../.stand/tmp/diff-review-ask-align-20261205/evidence');
mkdirSync(SHOTS_DIR, { recursive: true });

const MIME = { '.html': 'text/html; charset=utf-8', '.js': 'text/javascript; charset=utf-8', '.mjs': 'text/javascript; charset=utf-8', '.css': 'text/css; charset=utf-8', '.json': 'application/json', '.svg': 'image/svg+xml', '.png': 'image/png', '.woff2': 'font/woff2', '.woff': 'font/woff', '.ttf': 'font/ttf' };
const server = createServer((req, res) => {
  const url = new URL(req.url, 'http://127.0.0.1');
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
const BASE = 'http://127.0.0.1:' + server.address().port;

let pass = 0, fail = 0;
function ok(name, cond, detail = '') {
  console.log(`${cond ? 'PASS' : 'FAIL'}  ${name}${detail ? '  — ' + detail : ''}`);
  if (cond) pass++; else fail++;
}

// ── 作者现场件（charged_leakage_breakdown.md 同形）：8 个可审块，块间留 5 行隔离带
//    （> HunkMergeGap ⇒ 独立块），与截图「8 块待审 / +15 −15」同构。────────────────
const UNCHANGED = ['', '## 1. 口径与权重说明', '', '正文继续。', '', '补充说明一段。', ''];
const BASE_LINES = [];
const CUR_LINES = [];
for (let i = 0; i < 8; i++) {
  BASE_LINES.push(`- 块 ${i} 的旧表述：X0 在 P0 下的带电粒子事件。`);
  CUR_LINES.push(`+ 块 ${i} 的新表述：X0 在 P1 下的带电粒子事件（含 $N_{gen} = 200,000$）。`);
  if (i === 0) { BASE_LINES.unshift('# X0 带电泄漏来源拆解 (V1_same / V2_same, P0 / P1, L0 / L2_k2)'); CUR_LINES.unshift('# X0 带电泄漏来源拆解 (V1_same / V2_same, P0 / P1, L0 / L2_k2)'); }
  BASE_LINES.push(...UNCHANGED); CUR_LINES.push(...UNCHANGED);
}
const BASE_TEXT = BASE_LINES.join('\n');
const CUR_TEXT = CUR_LINES.map((l) => l.replace(/^\+ /, '')).join('\n');
const HUNKS = Array.from({ length: 8 }, (_, i) => ({
  id: 'h' + i, oldStart: BASE_LINES.indexOf(`- 块 ${i} 的旧表述：X0 在 P0 下的带电粒子事件。`),
  oldCount: 1, newStart: 2 + i * 8, newCount: 1, added: 1, removed: 1,
}));

const sidOf = (absPath) => 'ask-' + createHash('sha256').update(absPath, 'utf8').digest('hex').slice(0, 8);

async function boot(browser, scheme, forceMobile) {
  const ctx = await browser.newContext({
    viewport: { width: 390, height: 844 },
    isMobile: true, hasTouch: true, deviceScaleFactor: 2, colorScheme: scheme,
    userAgent: 'Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Mobile/15E148 Safari/604.1',
  });
  await ctx.addInitScript(() => {
    localStorage.setItem('nebflow_token', 't'); localStorage.setItem('neblink_token', 't');
    localStorage.setItem('nebflow_locale', 'zh-CN'); localStorage.setItem('neblink_locale', 'zh-CN');
    localStorage.setItem('nebflow_canvas_tabs', JSON.stringify({ v: 2, tabs: [] }));
    localStorage.setItem('neblink_canvas_tabs', JSON.stringify({ v: 2, tabs: [] }));
  });
  const page = await ctx.newPage();
  const errors = [];
  page.on('pageerror', (e) => errors.push(String(e.message || e).slice(0, 300)));
  await page.route('**/api/**', (r) => r.fulfill({ json: {} }));
  await page.route(/\/api\/nf-file\?/, async (route) => {
    if (await ticketGuard(route)) return;
    const p = new URL(route.request().url()).searchParams.get('path') || '';
    return route.fulfill({ status: 200, contentType: 'text/markdown', body: `# ${p}\n\nx\n` });
  });
  await installTicketMock(page);
  await page.routeWebSocket(/\/ws/, (ws) => {
    ws.onMessage((raw) => {
      let m; try { m = JSON.parse(raw); } catch { return; }
      if (m.type === 'askOpen') {
        ws.send(JSON.stringify({ type: 'askState', sessionId: sidOf(m.file.absPath), file: m.file.absPath, fileName: m.file.name, messages: [] }));
      }
      if (m.type === 'askState') {
        ws.send(JSON.stringify({ type: 'askState', sessionId: sidOf(m.file.absPath), file: m.file.absPath, fileName: m.file.name, messages: [] }));
      }
      if (m.type === 'getHistory') ws.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0 }));
    });
    ws.send(JSON.stringify({ type: 'configData', configured: true, onboarding: 'done', models: [], defaults: {} }));
    ws.send(JSON.stringify({ type: 'sessionList', sessions: [{ id: 'sess-1', agentName: 'Stand', title: 'T' }], activeId: 'sess-1', folders: [] }));
    boot.ws = ws;
  });
  await page.goto(BASE + '/index.html');
  await page.waitForSelector('#activity-bar', { state: 'attached' });
  const isMobile = await page.evaluate(() => document.body.classList.contains('mobile-layer'));
  if (!isMobile && forceMobile) await page.evaluate(() => document.body.classList.add('mobile-layer'));
  return { page, errors, ctx };
}

/** 打开文件页签 → 注入 askEditApplied（8 块审阅）→ 等审阅面挂载。 */
async function openReview(page) {
  const abs = '/tmp/ask-align/charged_leakage_breakdown.md';
  await page.evaluate((f) => window.dispatchEvent(new CustomEvent('workspace-open-item', {
    detail: { id: 'file:' + f, itemType: 'markdown', title: 'charged_leakage_breakdown.md', content: '# ' + f, absPath: f, pinned: true },
  })), abs);
  await page.locator('.canvas-tab-pane[data-tab-id^="file:"]').first().waitFor({ state: 'visible', timeout: 15000 });
  const sid = sidOf(abs);
  const frame = JSON.stringify({
    type: 'askEditApplied', sessionId: sid, changeId: 'c1', path: abs, fileName: 'charged_leakage_breakdown.md',
    baseText: BASE_TEXT, currentText: CUR_TEXT, hunks: HUNKS, count: HUNKS.length, updatedAt: Date.now(),
  });
  // 帧可能早于 ask 面板接线（setAskFrameSink 懒接线）落地 ⇒ 短窗重发（幂等 upsert）；
  // 仍未挂载则直接调模块导出面 consumeApplied（同一条落账腿，几何口径不变）。
  let opened = false;
  for (let i = 0; i < 4 && !opened; i++) {
    try { boot.ws.send(frame); } catch { /* 握手未完成 */ }
    opened = await page.locator('.canvas-tab-pane[data-type="askreview"] .nf-dv').first()
      .isVisible().catch(() => false);
    if (!opened) await page.waitForTimeout(400);
  }
  if (!opened) {
    await page.evaluate(async (f) => {
      const m = await import('/js/askEditReview.js');
      m.consumeApplied(JSON.parse(f));
    }, frame);
    opened = await page.locator('.canvas-tab-pane[data-type="askreview"] .nf-dv').first()
      .isVisible().catch(() => false);
  }
  // 审阅页签按「人主动才切换」律**后台**落地（canvas-tab-no-auto）⇒ 人点一次签 = 正在看。
  await page.evaluate(async (tid) => {
    const m = await import('/js/canvas.js');
    m.setActiveTab(tid);
  }, 'askreview:' + sid).catch(() => {});
  await page.locator('.canvas-tab-pane[data-type="askreview"] .nf-dv').first()
    .waitFor({ state: 'visible', timeout: 15000 }).catch(() => {});
  opened = await page.locator('.canvas-tab-pane[data-type="askreview"] .nf-dv').first().isVisible().catch(() => false);
  if (!opened) {
    const diag = await page.evaluate(() => ({
      body: document.body.className,
      nav: (window.__nfMobileNav || {}).top,
      tabs: [...document.querySelectorAll('.canvas-tab')].map(t => t.dataset.tabId).slice(0, 8),
      panes: [...document.querySelectorAll('.canvas-tab-pane')].map(p => p.dataset.type + ':' + (p.dataset.tabId || '') + ':' + p.getBoundingClientRect().width),
      nfDv: document.querySelectorAll('.nf-dv').length,
    }));
    console.log('DIAG', JSON.stringify(diag, null, 1));
    throw new Error('审阅面未挂载');
  }
  await page.waitForTimeout(900);   // CM 虚拟化首帧 + 折叠带渲染
}

/** 几何读数：rect ∩ rect 面积、elementFromPoint 命中。 */
const GEOM = () => {
  const r = (el) => { const b = el.getBoundingClientRect(); return { x: b.x, y: b.y, w: b.width, h: b.height, b: b.bottom, r: b.right }; };
  const inter = (a, c) => {
    const w = Math.max(0, Math.min(a.r, c.r) - Math.max(a.x, c.x));
    const h = Math.max(0, Math.min(a.b, c.b) - Math.max(a.y, c.y));
    return Math.round(w * h);
  };
  const hit = (el) => {
    const b = el.getBoundingClientRect();
    const top = document.elementFromPoint(b.x + b.width / 2, b.y + b.height / 2);
    return !!top && (top === el || el.contains(top) || top.closest('.nf-dv-chunkbtn, .nf-dv-allbtn') === el);
  };
  return { r, inter, hit };
};

const browser = await chromium.launch();
try {
  for (const scheme of ['light', 'dark']) {
    const { page, errors } = await boot(browser, scheme, true);
    await openReview(page);
    ok(`[${scheme}] R0 零 pageerror`, errors.length === 0, errors.join(' | '));

    const m = await page.evaluate(`
      (() => {
        const r = (el) => { const b = el.getBoundingClientRect(); return { x: b.x, y: b.y, w: b.width, h: b.height, b: b.bottom, r: b.right }; };
        const inter = (a, c) => Math.round(Math.max(0, Math.min(a.r, c.r) - Math.max(a.x, c.x)) * Math.max(0, Math.min(a.b, c.b) - Math.max(a.y, c.y)));
        const hit = (el) => { const b = el.getBoundingClientRect(); const top = document.elementFromPoint(b.x + b.width/2, b.y + b.height/2);
          return !!top && (top === el || el.contains(top) || (top.closest && top.closest('.nf-dv-chunkbtn, .nf-dv-allbtn') === el)); };
        const root = document.querySelector('.canvas-tab-pane[data-type="askreview"] .nf-dv');
        if (!root) return { missing: true };
        const ed = root.querySelector('.nf-dv-editor');
        const bands = [...root.querySelectorAll('.nf-dv-head, .nf-dv-allbar, .nf-dv-toolbar')].map((el) => ({ cls: el.className, rect: r(el), overlap: inter(r(el), r(ed)) }));
        const wrapBtns = root.querySelectorAll('.nf-dv-wrapbtn').length;
        const vh = window.innerHeight, vw = window.innerWidth;
        const edBox = r(ed);
        const inView = (b) => b.y >= edBox.y && b.b <= edBox.b && b.y + b.h / 2 > 0 && b.y + b.h / 2 < vh;
        const chunkBtns = [...root.querySelectorAll('.nf-dv-chunkbtn')].map((btn) => {
          const chunk = btn.closest('.cm-deletedChunk') || btn.closest('.cm-changedLine');
          // 正文面 = 该块的行容器（按钮所在的 .cm-chunkButtons 之外的部分）
          const textEl = chunk ? (chunk.querySelector('.cm-deletedText') || chunk.querySelector('.cm-line') || chunk) : null;
          const btnR = r(btn);
          return {
            id: btn.getAttribute('data-chunk-action'),
            w: Math.round(btnR.w), h: Math.round(btnR.h),
            hit: inView(btnR) ? hit(btn) : null,   // 视口外按钮 elementFromPoint 恒 null：不计入
            overlapText: chunk && textEl ? inter(btnR, r(textEl)) : -1,
            inChunk: !!chunk,
            topAt: (() => { const b = btn.getBoundingClientRect(); const t = document.elementFromPoint(b.x + b.width/2, b.y + b.height/2); return t ? (t.className || t.tagName) : null; })(),
            y: Math.round(btnR.y),
          };
        });
        const allBtns = [...root.querySelectorAll('.nf-dv-allbtn')].map((btn) => {
          const b = r(btn);
          return { id: btn.getAttribute('data-chunk-action'), w: Math.round(b.w), h: Math.round(b.h), hit: inView(b) ? hit(btn) : null, overlapEditor: inter(b, r(ed)) };
        });
        // 行内高亮 vs 块高亮（重复染色判据）
        const tinted = [...root.querySelectorAll('.cm-deletedChunk *')].filter((el) => {
          const cs = getComputedStyle(el);
          const bg = cs.backgroundColor;
          return (bg && bg !== 'rgba(0, 0, 0, 0)' && bg !== 'transparent') || (cs.backgroundImage && cs.backgroundImage !== 'none');
        }).slice(0, 6).map((el) => ({ cls: String(el.className), bg: getComputedStyle(el).backgroundColor, img: getComputedStyle(el).backgroundImage }));
        const inline = [...root.querySelectorAll('.cm-deletedChunk .cm-changedText')].slice(0, 6).map((el) => {
          const cs = getComputedStyle(el);
          const chunk = el.closest('.cm-deletedChunk');
          return { bg: cs.backgroundColor, bgImage: cs.backgroundImage, chunkBg: chunk ? getComputedStyle(chunk).backgroundColor : '' };
        });
        const chunkPaints = [...root.querySelectorAll('.cm-deletedChunk')].slice(0, 3).map((el) => getComputedStyle(el).backgroundColor);
        const rootR = r(root), edR = r(ed);
        const allbarEl = root.querySelector('.nf-dv-allbar');
        const gapKids = [...root.children].map((c) => ({ cls: String(c.className), h: Math.round(c.getBoundingClientRect().height) }));
        const edStyle = getComputedStyle(ed), rootStyle = getComputedStyle(root);
        const pane = root.closest('.canvas-tab-pane');
        const shellEl = root.parentElement;
        const cmEd = root.querySelector('.cm-editor');
        const cmSc = root.querySelector('.cm-scroller');
        const csOf = (el) => { const c = getComputedStyle(el); return { h: c.height, flex: c.flex, fd: c.flexDirection, jc: c.justifyContent, ac: c.alignContent, box: c.boxSizing, minH: c.minHeight, maxH: c.maxHeight, disp: c.display }; };
        const styleStack = { root: csOf(root), ed: csOf(ed), shell: csOf(shellEl), cmScroller: cmSc ? csOf(cmSc) : null,
          shellPad: (() => { const c = getComputedStyle(shellEl); return { pb: c.paddingBottom, pt: c.paddingTop }; })(),
          shellRect: { h: Math.round(shellEl.getBoundingClientRect().height) },
          paneKids: pane ? [...pane.children].map((c) => String(c.className) + '@' + Math.round(c.getBoundingClientRect().height)) : [],
          bands: [...document.querySelectorAll('.mf-dots, .mf-band, .mobile-bottom, .ask-fab, .canvas-diff-fab')].map((e) => String(e.className) + ':' + Math.round(e.getBoundingClientRect().height) + '@' + Math.round(e.getBoundingClientRect().top)),
          markCount: root.querySelectorAll('.cm-deletedChunk .cm-deletedText').length,
          markShadow: (() => { const el = root.querySelector('.cm-deletedChunk .cm-deletedText'); return el ? getComputedStyle(el).boxShadow : ''; })(),
          allbarCount: root.querySelectorAll('.nf-dv-allbar').length,
          allbarPosition: allbarEl ? getComputedStyle(allbarEl).position : '',
          blankBelowBar: allbarEl ? Math.round(window.innerHeight - allbarEl.getBoundingClientRect().bottom) : -1,
          bottomChrome: (() => { const d = document.querySelector('.mf-dots'); return d ? Math.round(window.innerHeight - d.getBoundingClientRect().top) : 0; })(),
          rootScroll: root.scrollHeight, rootClient: root.clientHeight,
          kidsTop: [...root.children].map((c) => String(c.className).split(' ')[0] + '@top' + Math.round(c.getBoundingClientRect().top) + 'h' + Math.round(c.getBoundingClientRect().height)),
          after: (() => { const cs = getComputedStyle(root, '::after'); return { h: cs.height, content: cs.content, disp: cs.display }; })(),

          edInline: ed.getAttribute('style'), cmInline: cmEd ? cmEd.getAttribute('style') : null,
          shellInline: shellEl ? shellEl.getAttribute('style') : null };
        const stack = {
          pane: pane ? Math.round(pane.getBoundingClientRect().height) : -1,
          shell: shellEl ? Math.round(shellEl.getBoundingClientRect().height) : -1,
          shellCls: shellEl ? String(shellEl.className) : '',
          root: Math.round(rootR.h),
          editor: Math.round(edR.h),
          cmEditor: cmEd ? Math.round(cmEd.getBoundingClientRect().height) : -1,
          cmScroller: cmSc ? Math.round(cmSc.getBoundingClientRect().height) : -1,
        };
        return { missing: false, bands, wrapBtns, chunkBtns, allBtns, inline, chunkPaints,
          tailGap: Math.round(rootR.b - edR.b), edH: Math.round(edR.h),
          stack, styleStack, tinted, gapKids, allbarH: allbarEl ? Math.round(allbarEl.getBoundingClientRect().height) : 0,
          edPadB: edStyle.paddingBottom, rootPadB: rootStyle.paddingBottom,
          inlineCount: root.querySelectorAll('.cm-changedText').length,
          markCount: root.querySelectorAll('.cm-deletedChunk .cm-deletedText').length,
          markShadow: (() => { const el = root.querySelector('.cm-deletedChunk .cm-deletedText'); return el ? getComputedStyle(el).boxShadow : ''; })(),
          allbarCount: root.querySelectorAll('.nf-dv-allbar').length,
          allbarPosition: allbarEl ? getComputedStyle(allbarEl).position : '',
          blankBelowBar: allbarEl ? Math.round(window.innerHeight - allbarEl.getBoundingClientRect().bottom) : -1,
          bottomChrome: (() => { const d = document.querySelector('.mf-dots'); return d ? Math.round(window.innerHeight - d.getBoundingClientRect().top) : 0; })(),
          mobile: document.body.classList.contains('mobile-layer') };
      })()
    `);

    if (m.missing) { ok(`[${scheme}] R0 审阅面在场`, false, '.nf-dv 缺失'); continue; }
    console.log(`  [${scheme}] mobile=${m.mobile} 正文高=${m.edH} 正文底到根底=${m.tailGap}px 折行钮=${m.wrapBtns}`);

    // G1 工具栏归位：动作带/标题段与正文零相交 + 折行开关钮不得重现
    const worstBand = m.bands.reduce((a, b) => Math.max(a, b.overlap), 0);
    ok(`[${scheme}] G1 工具/动作带不遮挡正文`, m.bands.every((b) => b.overlap === 0), `最大相交=${worstBand}px² 带=${m.bands.map((b) => `${String(b.cls).split(' ')[0]}:${b.overlap}`).join(',')}`);
    ok(`[${scheme}] G1b 折行开关钮已退役（不重现孤悬钮）`, m.wrapBtns === 0, `实测 ${m.wrapBtns} 个 .nf-dv-wrapbtn`);

    // G2 逐块 ✓/×：不压正文 + 中心命中自身 + 命中区 ≥20
    const badOverlap = m.chunkBtns.filter((b) => b.overlapText > 0);
    ok(`[${scheme}] G2 逐块 ✓/× 不压正文`, m.chunkBtns.length > 0 && badOverlap.length === 0,
      `块钮 ${m.chunkBtns.length} 个，压正文 ${badOverlap.length} 个${badOverlap.length ? '（相交=' + badOverlap.map((b) => b.overlapText).join('/') + 'px²）' : ''}`);
    const missChunk = m.chunkBtns.filter((b) => b.hit === false);
    ok(`[${scheme}] G2b 逐块钮中心命中自身`, missChunk.length === 0, `视口内 ${m.chunkBtns.filter((b) => b.hit !== null).length} 个可测，未命中 ${missChunk.length}`);
    ok(`[${scheme}] G5a 逐块钮命中区 ≥20px`, m.chunkBtns.every((b) => b.w >= 20 && b.h >= 20),
      `实测 ${m.chunkBtns.map((b) => b.w + 'x' + b.h).slice(0, 2).join(' ')}`);

    // G3 全量带
    ok(`[${scheme}] G3 全量接受/拒绝不压正文`, m.allBtns.length > 0 && m.allBtns.every((b) => b.overlapEditor === 0),
      `${m.allBtns.length} 颗，最大相交=${Math.max(0, ...m.allBtns.map((b) => b.overlapEditor))}px²`);
    ok(`[${scheme}] G3b 全量钮中心命中自身`, m.allBtns.filter((b) => b.hit === false).length === 0, '');
    ok(`[${scheme}] G5b 全量钮命中区 ≥20px`, m.allBtns.every((b) => b.w >= 20 && b.h >= 20), m.allBtns.map((b) => b.w + 'x' + b.h).join(' '));

    // G4 单一染色
    const doubleTint = m.inline.filter((i) => {
      const hasBg = i.bg && i.bg !== 'rgba(0, 0, 0, 0)' && i.bg !== 'transparent';
      const hasImg = i.bgImage && i.bgImage !== 'none';
      return hasBg || hasImg;
    });
    // 单一染色（作者令）：块级底表达「这一段被删/被增」，块内**任何**子元素不得再铺一层
    // 同色填充；词级差异改由下缘实色线承担，所以还要断言「变了什么」仍看得见。
    const tinted = m.tinted || [];
    ok(`[${scheme}] G4 删除块内不叠第二层底色（单一染色）`, tinted.length === 0,
      `块内自带底色元素 ${tinted.length}${tinted.length ? '（' + tinted[0].bg + '）' : ''}；块底=${m.chunkPaints[0] || '-'}`);
    ok(`[${scheme}] G4b 词级差异仍可见（行内只标「变了什么」）`, m.markCount > 0 && /inset/.test(m.markShadow || ''),
      `.cm-deletedText ${m.markCount} 处，inset 下缘线=${/inset/.test(m.markShadow || '')}`);

    // G6 底部留白
    console.log(`  [${scheme}] 样式栈=${JSON.stringify({root: m.styleStack.root.fd, ed: m.styleStack.ed.flex, shell: m.styleStack.shell.fd})}`);
    console.log(`  [${scheme}] 删除块内带底色的元素=${JSON.stringify(m.tinted)}`);
    console.log(`  [${scheme}] 布局栈=${JSON.stringify(m.stack)} 未命中=${JSON.stringify(m.chunkBtns.filter((b) => b.hit === false).map((b) => ({ id: b.id, y: b.y, top: b.topAt })))}`);
    console.log(`  [${scheme}] 底留白构成: 根子件=${JSON.stringify(m.gapKids)} 动作带高=${m.allbarH} 正文padB=${m.edPadB} 根padB=${m.rootPadB} 行内高亮样本=${m.inlineCount}`);
    // 作者问「底部大留白是不是两层悬浮件叠加」⇒ 判据：动作带**只有一份**且在流内
    // （position:static，不悬浮），带下方空档不超过手机底部点条+悬浮底栏的占位。
    ok(`[${scheme}] G6 底部留白非「两层悬浮件叠加」`,
      m.allbarCount === 1 && m.allbarPosition === 'static' && m.blankBelowBar <= m.bottomChrome + 24,
      `动作带 ${m.allbarCount} 个（position:${m.allbarPosition}），带下方空档 ${m.blankBelowBar}px ≤ 底部 chrome ${m.bottomChrome}px + 24`);

    await page.screenshot({ path: join(SHOTS_DIR, `ask-review-390-${scheme}.png`) });
    await page.context().close();
  }
} finally {
  await browser.close();
  await new Promise((r) => server.close(r));
}
console.log(`\n${fail === 0 ? 'ALL GREEN' : 'RED'}  pass=${pass} fail=${fail}`);
if (fail) process.exitCode = 1;
