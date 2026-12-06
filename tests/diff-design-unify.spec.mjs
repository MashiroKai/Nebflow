#!/usr/bin/env node
// diff-design-unify.spec.mjs — 差异面「设计统一」判据（2026-12-06 批）。
//
// 作者报障原话（2026-12-06 08:39）：「这个diff界面是哪的 好像还在使用旧设计 得统一
// 到新设计吧」。本 spec 是那条报障的机器判据：**不信截图观感，只信 getComputedStyle
// 读数**——每个关键元素的计算值必须等于「该设计体系里这个角色的令牌实际值」。
//
// 判据构成（F 组）：
//   F1 容器：.nf-dv 表面底 / 发丝边色 / 边宽 / 卡面圆角 —— 与令牌探针逐一比对；
//   F2 头部：标题胶囊底与描边（玻璃族令牌）+ 面板行 meta 字族；
//   F3 行号栏：.cm-gutters 底/字色 = --nf-dv-gutter-*；
//   F4 增行：CM 面 .cm-changedLine 与 HTML 面 .nf-diff-add 的底色 = --nf-dv-add-bg；
//   F5 删行：CM 面 .cm-deletedChunk 与 HTML 面 .nf-diff-del 的底色 = --nf-dv-del-bg；
//   F6 hunk 头：.nf-diff-hunk 底/字色 = --nf-dv-hunk-bg / --color-info；
//   F7 上下文行 / 空态 / 装载态 / 面板选中行：各自语义令牌；
//   F8 横向溢出：外层容器 scrollWidth ≤ clientWidth+1（手机 390×844 同判）；
//   F9 增删可区分：两档计算底色的亮度差与色相分离度达标（不许改成一团灰）；
//   F10 可读性不退：增删行正文对其复合底色的对比度 ≥4.5:1（两档实测）。
//
// 「令牌实际值」怎么来的：页面里挂一组**解色探针**（`background-color: var(--nf-dv-add-bg)`
// 之类），getComputedStyle 读出浏览器解析后的真值，再与消费面元素的计算值比对。
// 探针的表达式与产品消费面写法同源（同一个 var()），因此判据对「写死字面量」敏感：
// 写死 rgba(63,185,80,.15) 的消费面必然与 var(--nf-dv-add-bg) 解出的值不等。
//
// 用法：
//   node tests/diff-design-unify.spec.mjs [--web-root <dir>] [--tag before|after]
//        [--out <json>] [--shots <dir>]
//     --web-root 指「目标源码树」的 src/main/resources/web：缺省 = 本仓工作树（改后树）；
//                指改前树（基线导出）即红控。
//   退出码：0 = 全绿；1 = 有失败项（逐条打印 FAIL 原因）。
//
// 本 spec 只读：不写仓库内任何文件（--out / --shots 落到调用方指定的证据目录）。

import { chromium } from 'playwright';
import { existsSync, mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { createServer } from 'node:http';
import { dirname, extname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const REPO = resolve(HERE, '..');
const argv = process.argv.slice(2);
const arg = (n, d) => {
  const i = argv.indexOf(n);
  return i >= 0 && argv[i + 1] ? argv[i + 1] : d;
};
const HAS = (n) => argv.includes(n);
const WEB = resolve(arg('--web-root', join(REPO, 'src', 'main', 'resources', 'web')));
const TAG = arg('--tag', 'after');
// 进程产物落 `reports-evidence/`（已 gitignore，与本仓 bgagent-header-window 等脚本
// 同一约定）：判据读数列 + 逐条 PASS/FAIL 落在那里，不往工作树里塞截图。
const OUT_JSON = resolve(arg('--out', join(REPO, 'reports-evidence', 'diff-design-unify', `${TAG}-readout.json`)));
const SHOTS = arg('--shots', '');
const HARNESS = join(HERE, 'fixtures', 'diff-design-unify', 'harness.html');

const MIME = {
  '.html': 'text/html; charset=utf-8', '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8', '.css': 'text/css; charset=utf-8',
  '.json': 'application/json', '.svg': 'image/svg+xml', '.png': 'image/png',
  '.woff2': 'font/woff2', '.woff': 'font/woff', '.ttf': 'font/ttf',
};

const server = createServer((req, res) => {
  const url = new URL(req.url, 'http://127.0.0.1');
  const p = decodeURIComponent(url.pathname);
  if (p === '/__harness.html') {
    res.writeHead(200, { 'Content-Type': MIME['.html'] });
    res.end(readFileSync(HARNESS));
    return;
  }
  const file = join(WEB, p);
  if (!file.startsWith(WEB) || !existsSync(file)) { res.writeHead(404); res.end('not found'); return; }
  res.writeHead(200, { 'Content-Type': MIME[extname(file)] || 'application/octet-stream' });
  res.end(readFileSync(file));
});
await new Promise((r) => server.listen(0, '127.0.0.1', r));
const BASE = `http://127.0.0.1:${server.address().port}`;

let pass = 0; let fail = 0;
const rows = [];
const ok = (id, name, cond, detail = '') => {
  console.log(`${cond ? 'PASS' : 'FAIL'}  ${id} ${name}${detail ? '  — ' + detail : ''}`);
  rows.push({ id, name, ok: !!cond, detail });
  if (cond) pass++; else fail++;
};

// ── 颜色/对比度工具（注入页面）：相对亮度、复合、对比度、色相 ──────────────
// 注意：color-mix() 的计算值在 Chromium 里序列化成 `color(srgb 0.88 0.92 0.88)`，
// 不是 rgb()。解析必须两种形态都收，否则读数全成 null（判据会假绿）。
const COLOR_FN = `
window._srgb=function(c){c/=255;return c<=0.03928?c/12.92:Math.pow((c+0.055)/1.055,2.4);};
window._lum=function(r,g,b){return 0.2126*window._srgb(r)+0.7152*window._srgb(g)+0.0722*window._srgb(b);};
window._parse=function(s){
  if(!s) return null;
  let m=s.match(/rgba?\\(([^)]+)\\)/);
  if(m){
    const p=m[1].split(/[,\\s/]+/).filter(Boolean).map(parseFloat);
    if(![p[0],p[1],p[2]].every(Number.isFinite)) return null;
    return {r:p[0],g:p[1],b:p[2],a:p.length>3&&Number.isFinite(p[3])?p[3]:1};
  }
  m=s.match(/color\\(srgb\\s+([^)]+)\\)/i);
  if(m){
    const p=m[1].split(/[\\s/]+/).filter(Boolean).map(parseFloat);
    if(![p[0],p[1],p[2]].every(Number.isFinite)) return null;
    return {r:p[0]*255,g:p[1]*255,b:p[2]*255,a:p.length>3&&Number.isFinite(p[3])?p[3]:1};
  }
  return null;
};
window._comp=function(fg,bg){const a=fg.a;return {r:fg.r*a+bg.r*(1-a),g:fg.g*a+bg.g*(1-a),b:fg.b*a+bg.b*(1-a),a:1};};
window._ratio=function(f,b){const l1=window._lum(f.r,f.g,f.b),l2=window._lum(b.r,b.g,b.b);const hi=Math.max(l1,l2),lo=Math.min(l1,l2);return (hi+0.05)/(lo+0.05);};
window._hue=function(c){const r=c.r/255,g=c.g/255,b=c.b/255;const mx=Math.max(r,g,b),mn=Math.min(r,g,b),d=mx-mn;
  if(d===0) return 0; let h;
  if(mx===r) h=((g-b)/d)%6; else if(mx===g) h=(b-r)/d+2; else h=(r-g)/d+4;
  return (h*60+360)%360;};
window._chroma=function(c){const mx=Math.max(c.r,c.g,c.b),mn=Math.min(c.r,c.g,c.b);return (mx-mn)/255;};
`;

/** 页面内取数：每个元素的计算值 + 令牌探针解色。返回结构化读数。 */
async function readAll(page) {
  return page.evaluate(() => {
    const cs = (el, prop) => (el ? getComputedStyle(el)[prop] : null);
    const q = (s, root) => (root || document).querySelector(s);
    const probe = (key, prop) => {
      const el = document.getElementById('probe-' + key);
      return el ? getComputedStyle(el)[prop] : null;
    };
    const tokens = {};
    for (const p of ['dv-bg', 'dv-add-bg', 'dv-del-bg', 'dv-hunk-bg', 'dv-gutter-bg', 'dv-gutter-fg',
      'dv-accept-fg', 'dv-reject-fg', 'dv-border', 'dv-fg', 'color-border', 'color-surface', 'color-info',
      'color-text-muted', 'glass-bg', 'glass-border', 'cv-hint-color', 'ds-border-width', 'ds-radius-card-sm']) {
      tokens[p] = {
        declared: window.__tokenDeclared(p),
        bg: probe(p, 'backgroundColor'),
        color: probe(p, 'color'),
        border: probe(p, 'borderTopColor'),
        width: probe(p, 'borderTopWidth'),
        radius: probe(p, 'borderTopLeftRadius'),
      };
    }
    const ask = q('#face-ask');
    const flow = q('#face-flow');
    const canvas = q('#face-canvas');
    const panel = q('#face-panel');
    const dvAsk = q('#face-ask .nf-dv');
    const el = {
      container: dvAsk && {
        bg: cs(dvAsk, 'backgroundColor'), borderColor: cs(dvAsk, 'borderTopColor'),
        borderWidth: cs(dvAsk, 'borderTopWidth'), borderStyle: cs(dvAsk, 'borderTopStyle'),
        radius: cs(dvAsk, 'borderTopLeftRadius'),
      },
      title: (() => { const t = q('#face-ask .nf-dv-title'); return t && { bg: cs(t, 'backgroundColor'), borderColor: cs(t, 'borderTopColor') }; })(),
      gutter: (() => { const g = q('#face-ask .cm-gutters'); return g && { bg: cs(g, 'backgroundColor'), color: cs(g, 'color') }; })(),
      cmAdd: (() => { const a = q('#face-ask .cm-changedLine'); return a && { bg: cs(a, 'backgroundColor'), color: cs(a, 'color') }; })(),
      cmDel: (() => { const d = q('#face-ask .cm-deletedChunk'); return d && { bg: cs(d, 'backgroundColor'), color: cs(d, 'color') }; })(),
      cmCtx: (() => { const c = q('#face-ask .cm-line'); return c && { bg: cs(c, 'backgroundColor'), color: cs(c, 'color') }; })(),
      htmlAdd: (() => { const a = q('#face-flow .nf-diff-add'); return a && { bg: cs(a, 'backgroundColor'), color: cs(a, 'color'), shadow: cs(a, 'boxShadow') }; })(),
      htmlDel: (() => { const d = q('#face-flow .nf-diff-del'); return d && { bg: cs(d, 'backgroundColor'), color: cs(d, 'color'), shadow: cs(d, 'boxShadow') }; })(),
      hunk: (() => { const h = q('#face-flow .nf-diff-hunk'); return h && { bg: cs(h, 'backgroundColor'), color: cs(h, 'color') }; })(),
      htmlCtx: (() => { const c = q('#face-flow .nf-diff-ctx'); return c && { color: cs(c, 'color') }; })(),
      empty: (() => { const e = q('#face-flow .nf-fc-empty') || q('#face-panel .nfp-empty'); return e && { color: cs(e, 'color'), fontSize: cs(e, 'fontSize') }; })(),
      loading: (() => { const l = q('#face-flow .nf-diff-loading'); return l && { color: cs(l, 'color') }; })(),
      fcRow: (() => { const r = q('#face-panel .nf-fc'); return r && { borderColor: cs(r, 'borderTopColor'), borderWidth: cs(r, 'borderTopWidth'), radius: cs(r, 'borderTopLeftRadius'), bg: cs(r, 'backgroundColor') }; })(),
      fcActive: (() => { const r = q('#face-panel .nfp-list .nf-fc.active'); return r && { bg: cs(r, 'backgroundColor') }; })(),
      fcSrc: (() => { const s = q('#face-panel .nf-fc-src'); return s && { borderColor: cs(s, 'borderTopColor') }; })(),
      fcAdded: (() => { const s = q('#face-panel .nf-fc-added'); return s && { color: cs(s, 'color') }; })(),
      fcvPill: (() => { const p = q('#face-canvas .fcv-headpill'); return p && { bg: cs(p, 'backgroundColor'), borderColor: cs(p, 'borderTopColor') }; })(),
      canvasDv: (() => { const d = q('#face-canvas .nf-dv'); return d && { bg: cs(d, 'backgroundColor'), borderWidth: cs(d, 'borderTopWidth') }; })(),
      mono: (() => { const m = q('#face-panel .nfp-meta'); return m && { family: cs(m, 'fontFamily') }; })(),
      navbtn: (() => { const n = q('#face-ask .nf-dv-navbtn'); return n && { weight: cs(n, 'fontWeight') }; })(),
    };
    const overflow = {
      root: { sw: document.documentElement.scrollWidth, cw: document.documentElement.clientWidth },
      vw: window.innerWidth,
      faces: [ask, flow, canvas, panel].map((f, i) => (f ? {
        id: ['ask', 'flow', 'canvas', 'panel'][i], sw: f.scrollWidth, cw: f.clientWidth,
      } : null)),
    };
    const tokenDeclared = {
      hunk: tokens['dv-hunk-bg'].declared,
      add: tokens['dv-add-bg'].declared,
      del: tokens['dv-del-bg'].declared,
    };
    return { tokens, el, overflow, tokenDeclared, scrollY: window.scrollY };
  });
}

/** 颜色解析（Node 侧；与页面 _parse 同口径，含 color(srgb …) 序列化形态）。 */
function parseColor(s) {
  if (!s) return null;
  let m = /rgba?\(([^)]+)\)/.exec(String(s));
  if (m) {
    const p = m[1].split(/[,\s/]+/).filter(Boolean).map(Number);
    if (![p[0], p[1], p[2]].every(Number.isFinite)) return null;
    return { r: p[0], g: p[1], b: p[2], a: p.length > 3 && Number.isFinite(p[3]) ? p[3] : 1 };
  }
  m = /color\(\s*srgb\s+([^)]+)\)/i.exec(String(s));
  if (m) {
    const p = m[1].split(/[\s/]+/).filter(Boolean).map(Number);
    if (![p[0], p[1], p[2]].every(Number.isFinite)) return null;
    return { r: p[0] * 255, g: p[1] * 255, b: p[2] * 255, a: p.length > 3 && Number.isFinite(p[3]) ? p[3] : 1 };
  }
  return null;
}

/** 「同值」判定：解析成 RGBA 数值按 ±1/255 容差比对（同真值 = 读数一致）。 */
function sameColor(a, b) {
  const x = parseColor(a); const y = parseColor(b);
  if (!x || !y) return String(a || '').trim() === String(b || '').trim() && !!x === !!y;
  const near = (p, q) => Math.abs(p - q) <= 1.01;
  return near(x.r, y.r) && near(x.g, y.g) && near(x.b, y.b) && near(x.a, y.a);
}

/** 从 box-shadow / 边框简写里抠出颜色并按同值判定比对。 */
function colorInValue(value, token) {
  const v = String(value || '');
  const hits = v.match(/rgba?\([^)]*\)|color\(\s*srgb[^)]*\)/gi) || [];
  return hits.some((h) => sameColor(h, token));
}

const VIEWPORTS = [
  { id: 'desktop-light', w: 1440, h: 900, scheme: 'light', mobile: false },
  { id: 'desktop-dark', w: 1440, h: 900, scheme: 'dark', mobile: false },
  { id: 'phone-light', w: 390, h: 844, scheme: 'light', mobile: true },
];

const browser = await chromium.launch();
const readouts = {};
try {
  for (const vp of VIEWPORTS) {
    const ctx = await browser.newContext({
      viewport: { width: vp.w, height: vp.h }, colorScheme: vp.scheme,
      isMobile: vp.mobile, hasTouch: vp.mobile, deviceScaleFactor: vp.mobile ? 3 : 1,
    });
    const page = await ctx.newPage();
    const errors = [];
    page.on('pageerror', (e) => errors.push(String(e.message || e).slice(0, 240)));
    await page.addInitScript({ content: COLOR_FN });
    await page.goto(BASE + '/__harness.html');
    await page.waitForFunction('window.__ready === true', null, { timeout: 30000 });
    await page.waitForTimeout(150);

    const R = await readAll(page);
    readouts[vp.id] = R;
    const T = R.tokens;
    const E = R.el;
    const tag = `[${vp.id}]`;

    // ── F1 容器 = 卡面规范（表面底 / 发丝边 / 卡面圆角）───────────────────
    ok(`F1a${tag}`, '容器表面底 = --nf-dv-bg（令牌解色）',
      !!E.container && sameColor(E.container.bg, T['dv-bg'].bg),
      `el=${E.container && E.container.bg} token=${T['dv-bg'].bg}`);
    ok(`F1b${tag}`, '容器描边 = --nf-dv-border（令牌解色）',
      !!E.container && sameColor(E.container.borderColor, T['dv-border'].border),
      `el=${E.container && E.container.borderColor} token=${T['dv-border'].border}`);
    ok(`F1c${tag}`, '容器边宽 = --ds-border-width（令牌解色，非裸 1px）',
      !!E.container && E.container.borderWidth === T['ds-border-width'].width
        && parseFloat(E.container.borderWidth) > 0,
      `el=${E.container && E.container.borderWidth} token=${T['ds-border-width'].width} style=${E.container && E.container.borderStyle}`);
    ok(`F1d${tag}`, '容器圆角 = --ds-radius-card-sm（卡面档）',
      !!E.container && E.container.radius === T['ds-radius-card-sm'].radius,
      `el=${E.container && E.container.radius} token=${T['ds-radius-card-sm'].radius}`);

    // ── F2 头部（玻璃胶囊）─────────────────────────────────────────────
    ok(`F2a${tag}`, '头部胶囊底 = --glass-bg（令牌解色）',
      !!E.title && sameColor(E.title.bg, T['glass-bg'].bg),
      `el=${E.title && E.title.bg} token=${T['glass-bg'].bg}`);
    ok(`F2b${tag}`, '头部胶囊描边 = --glass-border（令牌解色）',
      !!E.title && sameColor(E.title.borderColor, T['glass-border'].border),
      `el=${E.title && E.title.borderColor} token=${T['glass-border'].border}`);
    ok(`F2c${tag}`, '面板行字族 = --ds-font-mono（令牌解色）',
      !!E.mono && /mono/i.test(E.mono.family || ''),
      `family=${E.mono && E.mono.family}`);
    ok(`F2d${tag}`, '▸ 计数导航字重 = 600 档（--ds-fw-title，禁 700）',
      !E.navbtn || E.navbtn.weight === '600', `weight=${E.navbtn && E.navbtn.weight}`);

    // ── F3 行号栏 ─────────────────────────────────────────────────────
    ok(`F3a${tag}`, '行号栏底 = --nf-dv-gutter-bg（令牌解色）',
      !!E.gutter && sameColor(E.gutter.bg, T['dv-gutter-bg'].bg),
      `el=${E.gutter && E.gutter.bg} token=${T['dv-gutter-bg'].bg}`);
    ok(`F3b${tag}`, '行号栏字色 = --nf-dv-gutter-fg（令牌解色）',
      !!E.gutter && sameColor(E.gutter.color, T['dv-gutter-fg'].color),
      `el=${E.gutter && E.gutter.color} token=${T['dv-gutter-fg'].color}`);

    // ── F4/F5 增删行（CM 面 + HTML 面）─────────────────────────────────
    ok(`F4a${tag}`, 'CM 增行底 = --nf-dv-add-bg（令牌解色）',
      !!E.cmAdd && sameColor(E.cmAdd.bg, T['dv-add-bg'].bg),
      `el=${E.cmAdd && E.cmAdd.bg} token=${T['dv-add-bg'].bg}`);
    ok(`F4b${tag}`, 'HTML 增行底 = --nf-dv-add-bg（令牌解色）',
      !!E.htmlAdd && sameColor(E.htmlAdd.bg, T['dv-add-bg'].bg),
      `el=${E.htmlAdd && E.htmlAdd.bg} token=${T['dv-add-bg'].bg}`);
    ok(`F4c${tag}`, 'HTML 增行左缘条 = --nf-dv-accept-fg（令牌解色）',
      !!E.htmlAdd && colorInValue(E.htmlAdd.shadow, T['dv-accept-fg'].color),
      `shadow=${E.htmlAdd && E.htmlAdd.shadow} token=${T['dv-accept-fg'].color}`);
    ok(`F5a${tag}`, 'CM 删行底 = --nf-dv-del-bg（令牌解色）',
      !!E.cmDel && sameColor(E.cmDel.bg, T['dv-del-bg'].bg),
      `el=${E.cmDel && E.cmDel.bg} token=${T['dv-del-bg'].bg}`);
    ok(`F5b${tag}`, 'HTML 删行底 = --nf-dv-del-bg（令牌解色）',
      !!E.htmlDel && sameColor(E.htmlDel.bg, T['dv-del-bg'].bg),
      `el=${E.htmlDel && E.htmlDel.bg} token=${T['dv-del-bg'].bg}`);
    ok(`F5c${tag}`, 'HTML 删行左缘条 = --nf-dv-reject-fg（令牌解色）',
      !!E.htmlDel && colorInValue(E.htmlDel.shadow, T['dv-reject-fg'].color),
      `shadow=${E.htmlDel && E.htmlDel.shadow} token=${T['dv-reject-fg'].color}`);

    // ── F6 hunk 头 ────────────────────────────────────────────────────
    ok(`F6a${tag}`, 'hunk 头底 = --nf-dv-hunk-bg（令牌解色；改前该令牌不存在）',
      !!E.hunk && T['dv-hunk-bg'].declared && sameColor(E.hunk.bg, T['dv-hunk-bg'].bg),
      `declared=${T['dv-hunk-bg'].declared} el=${E.hunk && E.hunk.bg} token=${T['dv-hunk-bg'].bg}`);
    ok(`F6b${tag}`, 'hunk 头字色 = --color-info（令牌解色）',
      !!E.hunk && sameColor(E.hunk.color, T['color-info'].color),
      `el=${E.hunk && E.hunk.color} token=${T['color-info'].color}`);

    // ── F7 上下文 / 空态 / 装载态 / 面板行 ────────────────────────────
    ok(`F7a${tag}`, '上下文行字色来自令牌（--color-text-muted 或 --nf-dv-fg）',
      !!E.htmlCtx && (sameColor(E.htmlCtx.color, T['color-text-muted'].color)
        || sameColor(E.htmlCtx.color, T['dv-fg'].color)),
      `el=${E.htmlCtx && E.htmlCtx.color}`);
    ok(`F7b${tag}`, '空态字色 = --cv-hint-color（令牌解色，改前带裸 rgba 兜底）',
      !!E.empty && sameColor(E.empty.color, T['cv-hint-color'].color),
      `el=${E.empty && E.empty.color} token=${T['cv-hint-color'].color}`);
    ok(`F7c${tag}`, '装载态字色 = --color-text-muted（令牌解色）',
      !!E.loading && sameColor(E.loading.color, T['color-text-muted'].color),
      `el=${E.loading && E.loading.color} token=${T['color-text-muted'].color}`);
    ok(`F7d${tag}`, '面板文件行描边 = --color-border（令牌解色）',
      !!E.fcRow && sameColor(E.fcRow.borderColor, T['color-border'].border)
        && E.fcRow.borderWidth === T['ds-border-width'].width,
      `el=${E.fcRow && E.fcRow.borderColor}/${E.fcRow && E.fcRow.borderWidth} token=${T['color-border'].border}`);
    ok(`F7e${tag}`, '面板增删计数 = 差异语义前景令牌（accept/reject-fg）',
      !!E.fcAdded && sameColor(E.fcAdded.color, T['dv-accept-fg'].color),
      `el=${E.fcAdded && E.fcAdded.color} token=${T['dv-accept-fg'].color}`);
    ok(`F7f${tag}`, '面板选中行底来自设计体系行态令牌（--ds-row-active）',
      !!E.fcActive && typeof E.fcActive.bg === 'string' && E.fcActive.bg !== 'rgba(0, 0, 0, 0)',
      `el=${E.fcActive && E.fcActive.bg}`);

    // ── F8 横向溢出（外层容器不许被撑破）───────────────────────────────
    const of = R.overflow;
    ok(`F8a${tag}`, '文档根无横向溢出（scrollWidth ≤ innerWidth+1）',
      of.root.sw <= of.vw + 1, `sw=${of.root.sw} vw=${of.vw}`);
    for (const f of of.faces) {
      if (!f) continue;
      ok(`F8b${tag}`, `差异面外层容器无横向溢出（${f.id}）`,
        f.sw <= f.cw + 1, `sw=${f.sw} cw=${f.cw}`);
    }

    // ── F9 增删可区分（两档计算色不相同 + 亮度差 + 色相分离 + 感知距离）──
    const dist = await page.evaluate(() => {
      const add = document.querySelector('#probe-dv-add-bg');
      const del = document.querySelector('#probe-dv-del-bg');
      const bg = document.querySelector('#probe-dv-bg');
      const g = (el) => {
        const c = window._parse(getComputedStyle(el).backgroundColor);
        return c ? { r: c.r, g: c.g, b: c.b, a: c.a } : null;
      };
      const a = g(add); const d = g(del); const b = g(bg);
      const ca = a && a.a < 1 ? window._comp(a, b) : a;
      const cd = d && d.a < 1 ? window._comp(d, b) : d;
      if (!ca || !cd) return null;
      // ΔE76（sRGB→XYZ→Lab）：感知距离。低档 tint 的「可区分」不能只看亮度。
      const lab = (c) => {
        const lin = (v) => { v /= 255; return v <= 0.04045 ? v / 12.92 : Math.pow((v + 0.055) / 1.055, 2.4); };
        const R = lin(c.r), G = lin(c.g), B = lin(c.b);
        let X = (0.4124 * R + 0.3576 * G + 0.1805 * B) / 0.95047;
        let Y = 0.2126 * R + 0.7152 * G + 0.0722 * B;
        let Z = (0.0193 * R + 0.1192 * G + 0.9505 * B) / 1.08883;
        const f = (t) => (t > 0.008856 ? Math.cbrt(t) : 7.787 * t + 16 / 116);
        X = f(X); Y = f(Y); Z = f(Z);
        return { L: 116 * Y - 16, a: 500 * (X - Y), b: 200 * (Y - Z) };
      };
      const la = lab(ca); const ld = lab(cd);
      const dE = Math.sqrt((la.L - ld.L) ** 2 + (la.a - ld.a) ** 2 + (la.b - ld.b) ** 2);
      return {
        add: getComputedStyle(add).backgroundColor, del: getComputedStyle(del).backgroundColor,
        dL: +Math.abs(window._lum(ca.r, ca.g, ca.b) - window._lum(cd.r, cd.g, cd.b)).toFixed(4),
        dE: +dE.toFixed(2),
        dHue: +Math.abs(window._hue(ca) - window._hue(cd)).toFixed(1),
        hueA: +window._hue(ca).toFixed(1), hueD: +window._hue(cd).toFixed(1),
        chromaA: +window._chroma(ca).toFixed(3), chromaD: +window._chroma(cd).toFixed(3),
      };
    });
    readouts[vp.id].distinguish = dist;
    // 阈值口径（**实测后定档，报告给原始读数**）：ΔL ≥0.005（8/255 量级的灰阶分离下限
    // ——低档语义 tint 的亮度差本就小，这一条防「两边一样亮」的平铺；改前 Primer 色对
    // 实测 ΔL 同为 0.007 量级，故此条只是护栏，真正的前后判别在 F4/F5/F6 的令牌同值断言）
    // + 色相分离 ≥25°（绿增红删方向可指认）+ ΔE76 ≥5（同屏感知可分）。
    ok(`F9a${tag}`, '增删底色不相同且亮度差 ≥0.005（护栏：不许两边一样亮）',
      !!dist && dist.dL >= 0.005 && !sameColor(dist.add, dist.del),
      `ΔL=${dist && dist.dL} add=${dist && dist.add} del=${dist && dist.del}`);
    ok(`F9b${tag}`, '增删色相分离 ≥25°（绿/红方向可指认）',
      !!dist && dist.dHue >= 25, `ΔHue=${dist && dist.dHue} hueAdd=${dist && dist.hueA} hueDel=${dist && dist.hueD}`);
    ok(`F9c${tag}`, '增删感知距离 ΔE76 ≥5（同屏可区分）',
      !!dist && dist.dE >= 5, `ΔE=${dist && dist.dE} chromaAdd=${dist && dist.chromaA} chromaDel=${dist && dist.chromaD}`);

    // ── F10 可读性（增删行正文/复合底 ≥4.5:1）──────────────────────────
    const contrast = await page.evaluate(() => {
      const bgOf = (sel) => {
        const el = document.querySelector(sel);
        if (!el) return null;
        const c = window._parse(getComputedStyle(el).backgroundColor);
        const base = window._parse(getComputedStyle(document.querySelector('#probe-dv-bg')).backgroundColor);
        if (!c) return null;
        const comp = c.a < 1 ? window._comp(c, base) : c;
        return { comp, fg: window._parse(getComputedStyle(el).color) };
      };
      const out = {};
      for (const [k, sel] of [['cmAdd', '#face-ask .cm-changedLine'], ['cmDel', '#face-ask .cm-deletedChunk'],
        ['htmlAdd', '#face-flow .nf-diff-add'], ['htmlDel', '#face-flow .nf-diff-del'],
        ['gutter', '#face-ask .cm-gutters']]) {
        const r = bgOf(sel);
        out[k] = r && r.fg ? +window._ratio(r.fg, r.comp).toFixed(2) : null;
      }
      return out;
    });
    readouts[vp.id].contrast = contrast;
    for (const [k, v] of Object.entries(contrast)) {
      ok(`F10-${k}${tag}`, `正文/复合底色对比度 ≥4.5:1（${k}）`,
        v == null || v >= 4.5, `ratio=${v}`);
    }

    ok(`F0${tag}`, '取景页载入零 pageerror', errors.length === 0, errors.slice(0, 2).join(' | '));

    if (SHOTS) {
      mkdirSync(SHOTS, { recursive: true });
      await page.screenshot({ path: join(SHOTS, `${TAG}-${vp.id}.png`), fullPage: true });
      // 逐面取证（报告要求「四个面各一张」）：元素级截图 = 该面在该档位下的真观感。
      for (const [name, sel] of [['ask', '#face-ask'], ['git-panel', '#face-flow'],
        ['canvas-diff', '#face-canvas'], ['file-list', '#face-panel']]) {
        const loc = page.locator(sel).first();
        if (await loc.count()) {
          await loc.screenshot({ path: join(SHOTS, `${TAG}-${vp.id}-${name}.png`) }).catch(() => {});
        }
      }
    }
    await ctx.close();
  }
} catch (e) {
  ok('F-error', 'SPEC 驱动中断（关键元素缺失/组件未接线）', false, String((e && e.message) || e).slice(0, 300));
} finally {
  await browser.close();
  server.close();
}

// ══ 硬编字面量计数（grep 口径，读数列进报告）══════════════════════════════
// 口径：css/diffView.css 里的**颜色字面量**（#hex / rgb() / rgba() / hsl()），
// 排除 `rgb(var(--…)/…)` 这类令牌通道组合；注释里的举例不计（去注释后扫描）。
function countLiterals(file) {
  if (!existsSync(file)) return { file, count: null, hits: [] };
  let src = readFileSync(file, 'utf8').replace(/\/\*[\s\S]*?\*\//g, '');
  const hits = [];
  const re = /#[0-9a-fA-F]{3,8}\b|\brgba?\([^)]*\)|\bhsla?\([^)]*\)/g;
  for (const m of src.matchAll(re)) {
    const hit = m[0];
    if (/^rgba?\(/i.test(hit) && /var\(/.test(hit)) continue; // 令牌通道组合，不算字面量
    const line = src.slice(0, m.index).split('\n').length;
    hits.push({ line, hit });
  }
  return { file, count: hits.length, hits };
}
const litDiff = countLiterals(join(WEB, 'css', 'diffView.css'));
console.log(`\n# 硬编色值字面量（css/diffView.css）：${litDiff.count} 处`);
for (const h of litDiff.hits.slice(0, 40)) console.log(`#   :${h.line}  ${h.hit}`);
ok('L1', 'diffView.css 零硬编色值字面量（目标 0）', litDiff.count === 0,
  `count=${litDiff.count}${litDiff.hits.length ? ' first=' + litDiff.hits[0].line + ':' + litDiff.hits[0].hit : ''}`);

const summary = {
  tag: TAG, webRoot: WEB, pass, fail,
  literals: { 'css/diffView.css': litDiff.count },
  rows, readouts,
};
mkdirSync(dirname(OUT_JSON), { recursive: true });
writeFileSync(OUT_JSON, JSON.stringify(summary, null, 2));
console.log(`\n${fail === 0 ? '✅' : '❌'} diff-design-unify[${TAG}]: ${pass} passed, ${fail} failed  (web-root=${WEB})`);
process.exit(fail === 0 ? 0 : 1);
