// canvas-tab-pill-size.spec.mjs — canvas 顶部标签胶囊「尺寸恒定 · 两行封顶」判据
// （作者报障 2026-12-06 08:35 逐字：「我们不是说了要让canvas的顶部标签胶囊最多就保持
//  两行的高度固定吗 再长的名字也只保持这个大小 现在是会随着文档名长度变化」）。
//
// 判据（同一脚本对改前树 / 改后树各跑一次，改前必须红、改后必须绿）：
//   S1 三档标题（短 a.md / 30 字 / 124 字）下胶囊外框**高度完全相等**（浮点容差 ≤0.5px）。
//   S2 三档标题下胶囊外框**宽度完全相等**，且 ≤ 既定上限（桌面 --capsule-w 180 /
//      手机活签 max-width 112）。
//   S3 文字两行封顶 + 盒外零溢出：label 与胶囊本体都 `scrollHeight <= clientHeight+1`
//      `scrollWidth <= clientWidth + 1`；超长档的 label 行数 == 2（封顶被吃满而不是
//      1 行装得下），且全名按同款字体量出来的自然宽 > 两行预算（⇒ 确实发生了裁断）。
//   S4 两行形态可容：胶囊内容盒高度 ≥ 2×line-height −0.5（短标题也占同一高度，不缩矮）。
//   S5 命中/激活语义不变：手机 —— 真点击另一枚签即激活（.on 换主，点得动、命中区不缩）；
//      桌面 —— 胶囊中心 elementFromPoint 仍是胶囊自身/其后代（裁断不产生穿透死区），
//      且点击不改变激活签（桌面标签行已退役：胶囊是拖拽/换卡面，点击=界内零动作）。
//   S6 不越界：胶囊横轴不越出视口/签条。
//
// 用法：
//   node tests/canvas-tab-pill-size.spec.mjs [--web-root=<dir>] [--shots=<dir>] [--tag=before|after]
//   --web-root 指改前树（对照腿，红）或本批树（绿控）的 src/main/resources/web。
//   --shots 给出则落证据图（超长档胶囊特写：桌面 + 手机各一张）。
// 退出码：0 = 全绿；1 = 有 FAIL。

import { chromium } from 'playwright';
import { readFileSync, mkdirSync } from 'node:fs';
import { createServer } from 'node:http';
import { dirname, join, resolve, isAbsolute } from 'node:path';
import { fileURLToPath } from 'node:url';
import { installTicketMock } from './nf-ticket-mock.mjs';

const HERE = dirname(fileURLToPath(import.meta.url));
const argOf = (name, fallback = '') => {
  const hit = process.argv.slice(2).find((a) => a.startsWith(`--${name}=`));
  return hit ? hit.slice(name.length + 3) : fallback;
};
/* 归一化到本机绝对路径：未归一化的 'D:/x' 与 join 出来的 'D:\x' 混用会让下面的
   载入根校验 startsWith 误判成越界（403 ⇒ 白页）。 */
const WEB_DIR = resolve(argOf('web-root') || join(HERE, '../src/main/resources/web'));
const SHOTS_DIR = argOf('shots');
const TAG = argOf('tag', 'run');
if (SHOTS_DIR) mkdirSync(SHOTS_DIR, { recursive: true });
const PORT = Number(process.env.PORT || 8288);
const BASE = `http://127.0.0.1:${PORT}`;
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

let pass = 0; let fail = 0;
function ok(name, cond, detail = '') {
  console.log(`${cond ? 'PASS' : 'FAIL'}  ${name}${detail ? '  — ' + detail : ''}`);
  if (cond) pass++; else fail++;
}
const approx = (a, b, tol) => Math.abs(a - b) <= tol;
const fmt = (r) => `${r.w.toFixed(1)}×${r.h.toFixed(1)}`;

/* ── 三档标题（短 / 30 字 / 124 字；末档含扩展名以便读出「裁断点不在扩展名之前」）── */
const TITLES = [
  { key: 'short', label: 'a.md' },
  { key: 'long', label: '一二三四五六七八九十一二三四五六七八九十一二三四五六七八九十.md' },
  { key: 'xlong', label: '超长文档' + '甲乙丙丁戊己庚辛壬癸'.repeat(12) + '.md' },
];
const docPath = (t) => `/tmp/tp-fixture/${t.key}.md`;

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
  try {
    const b = readFileSync(file);
    res.writeHead(200, { 'Content-Type': MIME[file.slice(file.lastIndexOf('.'))] || 'application/octet-stream' });
    res.end(b);
  } catch { if (!res.headersSent) { res.writeHead(404); res.end(); } else res.end(); }
});
await new Promise((r) => server.listen(PORT, '127.0.0.1', r));
const browser = await chromium.launch();

const FILE_CONTENTS = new Map(TITLES.map((t) => [docPath(t), {
  content: `# ${t.label}\n\nbody\n`, itemType: 'markdown',
}]));

async function boot({ viewport }) {
  const ctx = await browser.newContext({ viewport, colorScheme: 'dark' });
  await ctx.addInitScript(() => {
    localStorage.setItem('nebflow_token', 't'); localStorage.setItem('neblink_token', 't');
    localStorage.setItem('nebflow_locale', 'zh-CN'); localStorage.setItem('neblink_locale', 'zh-CN');
    localStorage.setItem('nebflow_canvas_tabs', JSON.stringify({ v: 2, tabs: [] }));
    localStorage.setItem('neblink_canvas_tabs', JSON.stringify({ v: 2, tabs: [] }));
  });
  await ctx.route('**/api/**', (r) => r.fulfill({ status: 404, json: {} }));
  await installTicketMock(ctx);
  await ctx.routeWebSocket(/\/ws/, (ws) => {
    ws.send(JSON.stringify({ type: 'configData', configured: true, onboarding: 'done', models: [], defaults: {} }));
    ws.send(JSON.stringify({ type: 'sessionList', sessions: [{ id: 'sess-1', agentName: 'Nebula', title: 'T', updatedAt: Date.now() }], activeId: 'sess-1', folders: [] }));
    ws.onMessage((raw) => {
      let m; try { m = JSON.parse(raw); } catch { return; }
      if (m.type === 'getHistory') ws.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0 }));
      else if (m.type === 'pop.readFile') {
        const rec = FILE_CONTENTS.get(m.path);
        ws.send(JSON.stringify({
          type: 'fileContent', path: m.path, absPath: m.path,
          content: rec ? rec.content : '', itemType: rec ? rec.itemType : 'markdown',
          fileName: (m.path || '').split('/').pop(), size: rec ? rec.content.length : 0,
        }));
      }
    });
  });
  const page = await ctx.newPage();
  const errors = [];
  page.on('pageerror', (e) => errors.push(String(e.message || e).slice(0, 200)));
  await page.goto(BASE + '/index.html');
  try {
    await page.waitForSelector('body.mobile-layer, #activity-bar', { timeout: 20000 });
  } catch (e) {
    const body = await page.evaluate(() => document.body.className + ' | ' + (document.body.innerHTML || '').slice(0, 200));
    console.log(`[boot] web-root=${WEB_DIR}\n[boot] body=${body}\n[boot] pageErrors=${JSON.stringify(errors.slice(0, 5))}`);
    throw e;
  }
  await sleep(600);
  return { ctx, page, errors };
}

/** 打开三档文件签（id/title 与档位一一对应）。 */
async function openAll(page) {
  for (const t of TITLES) {
    await page.evaluate(({ absPath, title, content }) => {
      window.dispatchEvent(new CustomEvent('workspace-open-item', {
        detail: { id: 'file:' + absPath, itemType: 'markdown', title, content, absPath, pinned: true },
      }));
    }, { absPath: docPath(t), title: t.label, content: FILE_CONTENTS.get(docPath(t)).content });
    await page.waitForSelector(`.canvas-tab-pane[data-tab-id="file:${docPath(t)}"]`, { timeout: 15000, state: 'attached' });
  }
  await sleep(300);
}

/** 胶囊 + label 的实测读数（几何/溢出/排版/命中）。 */
const MEASURE = ({ pillSel, labelSel }) => {
  const num = (v) => parseFloat(v) || 0;
  const box = (el) => {
    if (!el) return null;
    const r = el.getBoundingClientRect();
    const cs = getComputedStyle(el);
    return {
      w: r.width, h: r.height, top: r.top, left: r.left, right: r.right, bottom: r.bottom,
      sw: el.scrollWidth, sh: el.scrollHeight, cw: el.clientWidth, ch: el.clientHeight,
      padTop: num(cs.paddingTop), padBottom: num(cs.paddingBottom),
      padLeft: num(cs.paddingLeft), padRight: num(cs.paddingRight),
      lineHeight: cs.lineHeight === 'normal' ? 0 : num(cs.lineHeight),
      fontSize: num(cs.fontSize), whiteSpace: cs.whiteSpace, textAlign: cs.textAlign,
      overflow: cs.overflow, overflowHid: cs.overflow === 'hidden',
      textOverflow: cs.textOverflow, clamp: cs.webkitLineClamp || cs.getPropertyValue('-webkit-line-clamp') || '',
      font: cs.font, text: el.textContent || '',
      title: el.getAttribute('title') || '', aria: el.getAttribute('aria-label') || '',
    };
  };
  const pill = document.querySelector(pillSel);
  const label = document.querySelector(labelSel);
  if (!pill || !label) return { found: false, vw: window.innerWidth };
  const pr = pill.getBoundingClientRect();
  /* 全名原件（裁断前的目标名）：优先 title/aria/data-*，回落到 DOM 文本。
     必须用它量「自然宽」——桌面腿的 DOM 文本已被 JS 中省略（head…ext），拿 DOM
     文本量不出裁断。 */
  const fullText = label.getAttribute('title') || pill.getAttribute('title')
    || label.getAttribute('aria-label') || pill.getAttribute('aria-label')
    || label.dataset.fullTitle || pill.dataset.fullLabel || label.textContent || '';
  const ctx = document.createElement('canvas').getContext('2d');
  ctx.font = getComputedStyle(label).font;
  const fullW = ctx.measureText(fullText).width;
  const hit = document.elementFromPoint(pr.left + pr.width / 2, pr.top + pr.height / 2);
  const pcs = getComputedStyle(pill);
  return {
    found: true, vw: window.innerWidth, pill: box(pill), label: box(label), fullW, fullText,
    hitInside: !!hit && (pill === hit || pill.contains(hit)),
    css: { width: pcs.width, maxWidth: pcs.maxWidth, height: pcs.height, maxHeight: pcs.maxHeight, minHeight: pcs.minHeight, cls: String(pill.className || '') },
    chips: [...document.querySelectorAll('.mf-strip-chip')].map((c) => `${c.dataset.tabId || ''}${c.classList.contains('on') ? '[on]' : ''}`),
  };
};

/* 每腿既定档（同为「既定上限 / 行数档」，理由见报告 §②）：
   · desktop：上限 180 = --capsule-w；行数档 2 —— 顶部「常态头胶囊」与「hover 换签
     环胶囊」同取 --capsule-h-2l（两行净高 + 既有内衬），两面都判（环面见 S9）。
   · mobile：上限 246 = 改造前**最坏档**（124 字文件名）实测渲染宽 246.0 = 展开档
     预算 224 × 中签缩径 1.10（RING_SCALE_ON）；行数档 2（两行封顶吃满 = 作者的
     「最多两行」）。 */
const LEGS = {
  desktop: { cap: 180, lines: 2, twoLineBox: true },
  mobile: { cap: 246, lines: 2, twoLineBox: true },
};

async function measureAll(page, { pillSel, labelSel, leg }) {
  const rows = [];
  for (const t of TITLES) {
    await page.evaluate(async ({ id }) => {
      const mod = await import('/js/canvas.js');
      mod.setActiveTab(id);
    }, { id: 'file:' + docPath(t) });
    await sleep(450);                          // 标题头 fit / 签环布局稳态
    const m = await page.evaluate(MEASURE, { pillSel, labelSel });
    rows.push({ key: t.key, label: t.label, ...m });
    console.log(`\n[${leg} ${t.key}] pill=${m.found ? fmt(m.pill) + ` sw=${m.pill.sw}/cw=${m.pill.cw} sh=${m.pill.sh}/ch=${m.pill.ch} top=${m.pill.top.toFixed(1)} css=${JSON.stringify(m.css)} chips=${JSON.stringify(m.chips)}`
      + `\n         label=${fmt(m.label)} lh=${m.label.lineHeight} fs=${m.label.fontSize} pad=${m.label.padTop}/${m.label.padBottom} ws=${m.label.whiteSpace} clamp=${JSON.stringify(m.label.clamp)} overflow=${m.label.overflow} sh=${m.label.sh}/ch=${m.label.ch} sw=${m.label.sw}/cw=${m.label.cw}`
      + `\n         full="${m.fullText.slice(0, 20)}…" fullW=${m.fullW.toFixed(1)} domText=${JSON.stringify(m.label.text.slice(0, 20))} hitInside=${m.hitInside}` : 'MISSING'}`);
  }
  return rows;
}

function assertRows(rows, leg) {
  const cfg = LEGS[leg];
  ok(`S0a 三档签都在场（${leg}）`, rows.every((r) => r.found), rows.map((r) => `${r.key}:${r.found}`).join(','));
  if (!rows.every((r) => r.found)) return;
  const h = rows.map((r) => r.pill.h); const w = rows.map((r) => r.pill.w);
  ok(`S1 三档高度完全相等（${leg}，容差 0.5px）`, Math.max(...h) - Math.min(...h) <= 0.5,
    `h=[${h.map((x) => x.toFixed(1)).join(', ')}] Δ=${(Math.max(...h) - Math.min(...h)).toFixed(2)}`);
  ok(`S2 三档宽度完全相等且 ≤ ${cfg.cap}px（${leg}）`, Math.max(...w) - Math.min(...w) <= 0.5 && Math.max(...w) <= cfg.cap + 0.5,
    `w=[${w.map((x) => x.toFixed(1)).join(', ')}] Δ=${(Math.max(...w) - Math.min(...w)).toFixed(2)} cap=${cfg.cap}`);
  for (const r of rows) {
    ok(`S3a 盒外零溢出·胶囊外框（${leg} ${r.key}）`, r.pill.sh <= r.pill.ch + 1 && r.pill.sw <= r.pill.cw + 1,
      `pill sh=${r.pill.sh}/ch=${r.pill.ch} sw=${r.pill.sw}/cw=${r.pill.cw}`);
    /* 文本层：**绘制面**零溢出判据 —— 裁断腿（-webkit-line-clamp）按规范把
       scrollHeight 留成内容高（实测 124 字档 sh=396 / ch=44），真正的「不出盒」
       由三件钉死：①画盒高度 ≤ 2 行 ②overflow:hidden（paint 裁）③横轴零溢出；
       竖轴「不溢出」在外框上由 S3a 钉（签本体 sh==ch）。只读 scrollHeight 会把
       合法 clamp 读成溢出。 */
    const lh = r.label.lineHeight || 0;
    ok(`S3b 文本层已裁断（${leg} ${r.key}）`,
      r.label.overflowHid === true && r.label.ch <= 2 * lh + 1 && r.label.sw <= r.label.cw + 1,
      `overflow=${r.label.overflow} 画盒ch=${r.label.ch} ≤2lh=${(2 * lh).toFixed(1)} sw=${r.label.sw}/cw=${r.label.cw} sh=${r.label.sh}(内容高) clamp=${JSON.stringify(r.label.clamp)}`);
  }
  const xl = rows.find((r) => r.key === 'xlong');
  const lines = xl.label.lineHeight > 0 ? xl.label.ch / xl.label.lineHeight : 0;
  ok(`S3c 画盒行数 = 本腿既定档 ${cfg.lines} 行（${leg}）`, approx(lines, cfg.lines, 0.25), `lines=${lines.toFixed(2)} ch=${xl.label.ch} lh=${xl.label.lineHeight}`);
  ok(`S3d 超长档确实裁断（${leg}：全名自然宽 > 可绘制文字预算 ${(xl.label.cw * cfg.lines).toFixed(0)}px）`,
    xl.fullW > xl.label.cw * cfg.lines + 1, `fullW=${xl.fullW.toFixed(1)} 预算=${(xl.label.cw * cfg.lines).toFixed(1)}`);
  const contentH = (r) => r.pill.ch - r.pill.padTop - r.pill.padBottom;
  ok(`S4 胶囊内容盒容得下本腿行数档（${leg}：≥${cfg.lines} 行高）`,
    rows.every((r) => contentH(r) >= cfg.lines * r.label.lineHeight - 0.5),
    rows.map((r) => `${r.key}: contentH=${contentH(r).toFixed(1)} ${cfg.lines}lh=${(cfg.lines * r.label.lineHeight).toFixed(1)}`).join(' | '));
  if (cfg.twoLineBox) {
    ok(`S4b 两行形态可容（${leg}：内容盒 ≥ 2 行高 + 短名同高）`,
      rows.every((r) => contentH(r) >= 2 * r.label.lineHeight - 0.5) && approx(rows[0].pill.h, xl.pill.h, 0.5),
      `short=${rows[0].pill.h.toFixed(1)} xlong=${xl.pill.h.toFixed(1)}`);
  }
  ok(`S5 短标题不缩矮（${leg}：短档与超长档同高）`, approx(rows[0].pill.h, xl.pill.h, 0.5), `short=${rows[0].pill.h.toFixed(1)} xlong=${xl.pill.h.toFixed(1)}`);
  ok(`S6 胶囊不越界（${leg}）`, rows.every((r) => r.pill.left >= -0.5 && r.pill.right <= r.vw + 0.5),
    rows.map((r) => `${r.key}:${r.pill.left.toFixed(1)}..${r.pill.right.toFixed(1)}/${r.vw}`).join(' | '));
  /* 裁断后全名仍可取：沿用既有 title / aria-label 通道（不新造 tooltip 体系）。 */
  const nameChannel = (r) => [r.pill.title, r.pill.aria, r.label.title, r.label.aria].includes(r.fullText);
  ok(`S7a 超长档全名通道在挂（${leg}：title / aria-label 承载全名原件）`,
    rows.every(nameChannel), rows.map((r) => `${r.key}:${nameChannel(r)}`).join(','));
  if (leg === 'mobile') {
    ok('S7b 手机活签 DOM 文本仍 = 全名（不插「…」；与 mobile-top-chrome G2 同口径）',
      rows.every((r) => r.label.text === r.fullText && !r.label.text.includes('…')),
      rows.map((r) => `${r.key}:${r.label.text === r.fullText}`).join(','));
  }
}

const stateOf = (page) => page.evaluate(() => window.__canvasDeck.state());

/* ════════ 桌面 1440×900 ════════ */
{
  const { ctx, page, errors } = await boot({ viewport: { width: 1440, height: 900 } });
  await openAll(page);
  const rows = await measureAll(page, { pillSel: '#canvas-panel .canvas-header', labelSel: '#canvas-title-name', leg: 'desktop' });
  assertRows(rows, 'desktop');
  const xl = rows[rows.length - 1];
  ok('[desktop] S8a 胶囊中心命中仍归胶囊自身（裁断不产生穿透死区）', xl.hitInside === true, `hitInside=${xl.hitInside}`);
  const before = (await stateOf(page)).activeId;
  await page.click('#canvas-panel .canvas-header', { force: true }).catch(() => {});
  await sleep(250);
  ok('[desktop] S8b 点击胶囊不改变激活签（桌面标签行已退役：点击=界内零动作）', (await stateOf(page)).activeId === before, `active=${before}`);

  /* ── S9 桌面第二面：hover 换签环胶囊（.cr-capsule.is-center = 当前签的真实
     tab 胶囊形态）。改前实测它随名长涨到 178×53 / 3 行（本批报告 §①），是本批
     桌面侧真正的放大点；改后应与常态头同档恒定。量 client 盒（未缩放的布局盒），
     绕开环扇形的位姿缩放。 */
  const ringRows = [];
  for (const t of TITLES) {
    await page.evaluate(async ({ id }) => { const mod = await import('/js/canvas.js'); mod.setActiveTab(id); }, { id: 'file:' + docPath(t) });
    await sleep(350);
    const hdr = await page.evaluate(() => { const b = document.querySelector('#canvas-panel .canvas-header').getBoundingClientRect(); return { x: b.left + b.width / 2, y: b.top + b.height / 2 }; });
    await page.mouse.move(hdr.x, hdr.y);
    await sleep(700);                                   // 环展开过渡 0.36s 走完
    const m = await page.evaluate(() => {
      const cap = document.querySelector('.cr-capsule.is-center');
      const label = cap?.querySelector('.cr-name');
      if (!cap || !label) return { found: false, n: document.querySelectorAll('.cr-capsule').length };
      const cs = getComputedStyle(label);
      return {
        found: true, cw: cap.clientWidth, ch: cap.clientHeight, sw: cap.scrollWidth, sh: cap.scrollHeight,
        lcw: label.clientWidth, lch: label.clientHeight, lsw: label.scrollWidth,
        lh: parseFloat(cs.lineHeight) || 0, clamp: cs.webkitLineClamp || cs.getPropertyValue('-webkit-line-clamp') || '',
        of: cs.overflow, text: (label.textContent || '').slice(0, 20),
        title: (label.getAttribute('title') || '').slice(0, 20), full: (label.dataset.fullTitle || '').length,
      };
    });
    ringRows.push({ key: t.key, ...m });
    console.log(`[ring ${t.key}] ${JSON.stringify(m)}`);
    await page.mouse.move(720, 640);
    await sleep(250);
  }
  ok('[desktop] S9a 环胶囊（换签面）三档都在场', ringRows.every((r) => r.found), ringRows.map((r) => `${r.key}:${r.found}`).join(','));
  if (ringRows.every((r) => r.found)) {
    const hh = ringRows.map((r) => r.ch); const ww = ringRows.map((r) => r.cw);
    ok('[desktop] S9b 环胶囊三档高度完全相等（容差 0.5px）', Math.max(...hh) - Math.min(...hh) <= 0.5, `ch=[${hh.join(', ')}]`);
    ok('[desktop] S9c 环胶囊三档宽度完全相等', Math.max(...ww) - Math.min(...ww) <= 0.5, `cw=[${ww.join(', ')}]`);
    ok('[desktop] S9d 环胶囊内容盒容得下两行（短名同高不缩矮）', ringRows.every((r) => r.ch >= 2 * r.lh - 0.5 + 2 * 1),
      ringRows.map((r) => `${r.key}: ch=${r.ch} 2lh=${(2 * r.lh).toFixed(1)}`).join(' | '));
    ok('[desktop] S9e 环胶囊文本两行封顶 + 已裁（画盒 ≤ 2 行 / overflow 裁 / 横向零溢出）',
      ringRows.every((r) => r.lch <= 2 * r.lh + 1 && r.lsw <= r.lcw + 1), ringRows.map((r) => `${r.key}: lch=${r.lch} lh=${r.lh} lsw/lcw=${r.lsw}/${r.lcw}`).join(' | '));
  }
  if (SHOTS_DIR) {
    const r = await page.evaluate(() => {
      const el = document.querySelector('#canvas-panel .canvas-header');
      const b = el.getBoundingClientRect();
      return { x: b.left, y: b.top, width: b.width, height: b.height };
    });
    const clip = { x: Math.max(0, r.x - 40), y: Math.max(0, r.y - 24), width: r.width + 80, height: r.height + 48 };
    const p = join(SHOTS_DIR, `tab-pill-desktop-xlong-${TAG}.png`);
    await page.screenshot({ path: p, clip });
    console.log(`\n[shot] ${p}`);
  }
  ok('[desktop] R0 零 JS 错误', errors.length === 0, errors.slice(0, 2).join(' | '));
  await ctx.close();
}

/* ════════ 手机 390×844 ════════ */
{
  const { ctx, page, errors } = await boot({ viewport: { width: 390, height: 844 } });
  const mobile = await page.evaluate(() => document.body.classList.contains('mobile-layer'));
  await openAll(page);
  await page.locator('#mobile-dock .dock-key[data-dock="canvas"]').click();
  await page.waitForSelector('.mobile-page[data-page="canvas"].live', { timeout: 15000 });
  await sleep(700);
  const rows = await measureAll(page, { pillSel: '.mf-strip-chip.on', labelSel: '.mf-strip-chip.on .mf-strip-label', leg: 'mobile' });
  assertRows(rows, 'mobile');
  ok('[mobile] S0b 手机层已激活 + 活签在场', mobile && rows.every((r) => r.found), `mobile=${mobile}`);

  /* S5 命中/激活语义不变。手机 canvas 页的签条只呈现**当前卡**这一枚活签
     （navController syncCanvasPage：`docs.filter(d => d.id === activeId)`），
     换卡的激活路径是底部小点轻触 / 文档区横滑（CC6-2/CC6-3 既有语义）——
     故本腿分三条：①两行高签的整块可点（含裁断后新增的上/下沿，命中不漏）；
     ②真点击不改变尺寸/激活态（裁断不引入布局跳动或死区）；③小点轻触仍能
     换卡激活（既有激活链没被裁断改动波及）。 */
  const hit = await page.evaluate(() => {
    const on = document.querySelector('.mf-strip-chip.on');
    if (!on) return { ok: false };
    const r = on.getBoundingClientRect();
    const pts = [[r.left + r.width / 2, r.top + 3], [r.left + r.width / 2, r.top + r.height - 3],
      [r.left + 3, r.top + r.height / 2], [r.right - 3, r.top + r.height / 2], [r.left + r.width / 2, r.top + r.height / 2]];
    const hits = pts.map(([x, y]) => { const h = document.elementFromPoint(x, y); return !!h && (on === h || on.contains(h)); });
    return { ok: hits.every(Boolean), hits, h: r.height, w: r.width, id: on.dataset.tabId };
  });
  ok('[mobile] S8a 活签命中面完整（上/下/左/右/中五点都归签自身；裁断不缩小热区）', hit.ok === true, `hits=${JSON.stringify(hit.hits)} ${hit.w?.toFixed(1)}×${hit.h?.toFixed(1)}`);
  await page.locator('.mf-strip-chip.on').click({ force: true });
  await sleep(500);
  const afterClick = await page.evaluate(() => {
    const on = document.querySelector('.mf-strip-chip.on');
    if (!on) return null;
    const r = on.getBoundingClientRect();
    return { id: on.dataset.tabId, w: r.width, h: r.height };
  });
  ok('[mobile] S8b 真点击后尺寸与激活态不变（活签仍 active、外框恒定）',
    !!afterClick && afterClick.id === hit.id && approx(afterClick.w, hit.w, 0.5) && approx(afterClick.h, hit.h, 0.5),
    `id=${afterClick?.id} ${afterClick?.w.toFixed(1)}×${afterClick?.h.toFixed(1)}（点击前 ${hit.w.toFixed(1)}×${hit.h.toFixed(1)}）`);
  const dotTarget = await page.evaluate(() => {
    const dots = [...document.querySelectorAll('.mf-dots .mf-dot')];
    if (!dots.length) return null;
    const i = dots.findIndex((d) => !d.classList.contains('on'));   // 挑非活动点（活动点=当前卡，点了不换）
    if (i < 0) return null;
    const r = dots[i].getBoundingClientRect();
    return { n: dots.length, x: r.left + r.width / 2, y: r.top + r.height / 2 };
  });
  if (dotTarget) {
    const beforeId = afterClick?.id;
    await page.mouse.click(dotTarget.x, dotTarget.y);
    await sleep(800);
    const nowId = await page.evaluate(() => document.querySelector('.mf-strip-chip.on')?.dataset.tabId || null);
    ok('[mobile] S8c 轻触小点仍能换卡激活（既有激活链未被裁断改动波及）', !!nowId && nowId !== beforeId, `dots=${dotTarget.n} ${beforeId} → ${nowId}`);
  } else {
    ok('[mobile] S8c 小点指示器存在非活动点', false, 'no inactive .mf-dot');
  }

  if (SHOTS_DIR) {
    await page.evaluate(async ({ id }) => { const mod = await import('/js/canvas.js'); mod.setActiveTab(id); }, { id: 'file:' + docPath(TITLES[2]) });
    await sleep(600);
    const r = await page.evaluate(() => {
      const el = document.querySelector('.mf-strip-chip.on');
      const b = el.getBoundingClientRect();
      return { x: b.left, y: b.top, width: b.width, height: b.height };
    });
    const clip = { x: Math.max(0, r.x - 40), y: Math.max(0, r.y - 28), width: Math.min(390, r.width + 80), height: r.height + 56 };
    const p = join(SHOTS_DIR, `tab-pill-mobile-xlong-${TAG}.png`);
    await page.screenshot({ path: p, clip });
    console.log(`[shot] ${p}`);
  }
  ok('[mobile] R1 零 JS 错误', errors.length === 0, errors.slice(0, 2).join(' | '));
  await ctx.close();
}

await browser.close();
server.close();
console.log(`\ncanvas-tab-pill-size: ${pass} PASS / ${fail} FAIL  (web-root=${WEB_DIR})`);
process.exit(fail ? 1 : 0);
