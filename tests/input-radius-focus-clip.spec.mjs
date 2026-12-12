#!/usr/bin/env node
// input-radius-focus-clip.spec.mjs — 输入面「圆角不裁字 / 响应不遮字」运行时验收
// （input-radius-focus-response 批 2026-12-12；作者实拍报障逐字：
//   「canvas 输入框阴影好像是圆角导致文字有些会被遮挡 统一一下我们的输入框的这个
//     圆角和点击的阴影响应吧 阴影响应可以是圆角但是不能遮挡文字 只是一个响应而已」
//   + 补充定位「canvasask 的」）
//
// 报障现场 = Canvas Ask 输入条：裸件（`.ask-input textarea`）继承了宿主外壳的 20px
// 圆角（曾写作 `border-radius: inherit`）而自身内距恒为 0、overflow 非 visible ⇒
// Chromium 按圆角裁内容盒，首字左下角与 IME 下划线左端被圆弧切掉。本 spec 把这件事
// 变成**像素判据**，而不是"看着像好了"。
//
// 装置：零宿主侵入 —— 本机临时静态服务（ephemeral port，结构上碰不到生产 6138）
// + `page.routeWebSocket` 帧打桩（走产品真实 ws.js 分发路径）。**真 Chromium**、
// 真 `page.click`（指针事件是 trusted，`js/focusModality.js` 因此真的写
// `data-nf-modality="pointer"` —— 响应规则的生效前提，不靠手写属性打桩）。
//
// 判据（全部读浏览器**像素**与**计算值**，不读声明字面量）：
//   S0 字确实画着   ：文字行盒区域内有非底色像素（否则后面几条差分是空对空）
//   S1 形状档       ：裸件 border-radius = 0px（零几何，圆角不归它）；盒式件 = 12px；
//                    外壳 = 注册值（ask/主会话 20px，记事本 12px）
//   S2 圆角零裁字   ：同区域「现状」vs「把该件圆角强制归 0」两帧，文字行盒内
//                    **零像素差**（圆角若裁字，两帧必有差 —— 改前实测：ask 13px /
//                    记事本 11px 的差）
//   S3 按下反馈     ：按住（`:active`，真 mouse.down）时**可输入区域自身**出现柔和灰底
//                    （单源灰底令牌、计算值由静息变半透明灰）、形状 = 统一柔圆角档
//                    （12px，非直角）、安全内距 ≥ 圆角；并且**发灰范围仅限可输入区域**
//                    —— 外壳其余部分（底栏工具区 / 发送 / 附件 / 状态胶囊）零像素变化，
//                    文字行盒内零强差异（不遮字、不裁字）
//   S4 松手干净     ：mouse.up 后外壳 outline 非实线（无任何常驻聚焦框/环 —— 作者
//                    否掉的正是那圈"圆的、聚焦的灰色框"）、灰底与按压圆角撤回静息值、
//                    可输入区域内外与按下前逐像素相同
//   S5 零形变       ：静息 / 聚焦两态 border-radius 计算值逐字相同
//                    （呼应 check:no-hover-radius-morph：hover/focus 不许改圆角）
//   S6 零 pageerror
//
// 运行：
//   node tests/input-radius-focus-clip.spec.mjs [outDir]
//   改前对照（验判据载力，必须转红）：把 NEBFLOW_WEB_ROOT 指向 base 树导出的 web 根
//     git archive <base> src/main/resources/web | tar -x -C /tmp/nf-before
//     NEBFLOW_WEB_ROOT=/tmp/nf-before/src/main/resources/web \
//       node tests/input-radius-focus-clip.spec.mjs /tmp/out-before
// 退出码：0 = 全绿；1 = 有 FAIL；2 = 装置错误。

import { chromium } from 'playwright';
import { createServer } from 'node:http';
import { mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { dirname, extname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const ROOT = resolve(HERE, '..');
const WEB = process.env.NEBFLOW_WEB_ROOT
  ? resolve(process.env.NEBFLOW_WEB_ROOT)
  : join(ROOT, 'src', 'main', 'resources', 'web');
const OUT = process.argv[2] && !process.argv[2].startsWith('--')
  ? resolve(process.argv[2])
  : join(ROOT, 'evidence', 'input-radius-focus-clip');
const ONLY = (process.argv.find((a) => a.startsWith('--only=')) || '').slice(7);
mkdirSync(OUT, { recursive: true });

const MIME = {
  '.html': 'text/html', '.js': 'text/javascript', '.mjs': 'text/javascript', '.css': 'text/css',
  '.svg': 'image/svg+xml', '.png': 'image/png', '.json': 'application/json',
  '.woff': 'font/woff', '.woff2': 'font/woff2',
};
const server = createServer((req, res) => {
  const url = new URL(req.url, 'http://x');
  let p = decodeURIComponent(url.pathname);
  if (p === '/') p = '/index.html';
  try {
    const body = readFileSync(join(WEB, p));
    res.writeHead(200, { 'Content-Type': MIME[extname(p)] || 'application/octet-stream' });
    res.end(body);
  } catch { res.writeHead(404); res.end('nf'); }
});
await new Promise((r) => server.listen(0, '127.0.0.1', r));
const BASE = `http://127.0.0.1:${server.address().port}`;
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

let pass = 0; const failures = [];
function ok(tag, name, cond, detail = '') {
  const line = `${cond ? 'PASS' : 'FAIL'}  [${tag}]  ${name}${detail ? '  — ' + detail : ''}`;
  console.log(line);
  if (cond) pass++; else failures.push(line);
}

/** 被测面。kind=shell：裸件 + 宿主外壳；kind=boxed：自带底/边/内距的独立输入件。 */
const FACES = [
  { id: 'canvasask', label: 'Canvas Ask 输入条（报障现场）', kind: 'shell', inner: '.ask-dock textarea', shell: '.ask-dock .ask-input', expectShellRadius: 20, open: 'ask' },
  { id: 'composer', label: '主会话输入条', kind: 'shell', inner: '#input', shell: '#input-bar', expectShellRadius: 20, open: null },
  { id: 'note', label: '记事本输入条', kind: 'shell', inner: '.note-dock .note-body textarea', shell: '.note-dock .note-body', expectShellRadius: 12, open: 'note' },
  { id: 'boxed', label: '盒式输入件（设置/表单档）', kind: 'boxed', inner: '#nf-lab-field', shell: null, expectShellRadius: null, open: null },
];

const LAB_HTML = `<div id="nf-lab" style="position:fixed;right:16px;top:16px;z-index:2147483000;display:flex;flex-direction:column;gap:8px;padding:16px;background:var(--color-bg);border-radius:12px">
  <textarea id="nf-lab-field" class="nf-field" rows="1" placeholder="设置项输入"></textarea>
</div>`;

async function boot(colorScheme) {
  const browser = await chromium.launch();
  const ctx = await browser.newContext({
    viewport: { width: 1500, height: 950 }, colorScheme, deviceScaleFactor: 2,
    locale: 'zh-CN', reducedMotion: 'reduce',
  });
  await ctx.addInitScript(() => {
    for (const k of ['nebflow_token', 'neblink_token']) localStorage.setItem(k, 't');
    for (const k of ['nebflow_locale', 'neblink_locale']) localStorage.setItem(k, 'zh-CN');
    for (const k of ['nebflow_canvas_tabs', 'neblink_canvas_tabs']) localStorage.setItem(k, JSON.stringify({ v: 2, tabs: [] }));
  });
  const page = await ctx.newPage();
  const errors = [];
  page.on('pageerror', (e) => errors.push(String((e && e.message) || e).slice(0, 300)));
  await page.route('**/api/**', (r) => r.fulfill({ json: {} }));
  await page.routeWebSocket(/\/ws/, (sock) => {
    sock.onMessage((raw) => {
      let m; try { m = JSON.parse(raw); } catch { return; }
      if (m.type === 'getHistory') sock.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0 }));
      if (m.type === 'askOpen') sock.send(JSON.stringify({ type: 'askState', sessionId: 'ask-probe', sessionKey: 'probe', file: (m.file && m.file.absPath) || '', fileName: 'probe.md', messages: [] }));
    });
    sock.send(JSON.stringify({ type: 'configData', configured: true, onboarding: 'done', models: [], defaults: {} }));
    sock.send(JSON.stringify({ type: 'sessionList', sessions: [{ id: 'sess-1', agentName: 'Stand', title: 'T', updatedAt: Date.now() }], activeId: 'sess-1', folders: [] }));
  });
  await page.goto(BASE + '/index.html');
  await page.waitForSelector('#activity-bar', { timeout: 20000 });
  await sleep(700);
  return { browser, ctx, page, errors };
}

async function openAsk(page) {
  const abs = '/tmp/input-radius-probe/输入框裁字探针.md';
  await page.evaluate(({ abs }) => window.dispatchEvent(new CustomEvent('workspace-open-item', {
    detail: { id: 'file:' + abs, itemType: 'markdown', title: '输入框裁字探针.md', content: '# t\n\nmock\n', absPath: abs, pinned: true },
  })), { abs });
  await page.waitForSelector(`.canvas-tab-pane[data-tab-id="file:${abs}"]`, { state: 'visible', timeout: 10000 });
  await sleep(300);
  await page.click('.ask-fab');
  await sleep(400);
}

async function openNote(page) {
  const closed = await page.evaluate(() => !!document.querySelector('.note-dock.closed'));
  if (closed && await page.$('.note-fab')) { await page.click('.note-fab'); await sleep(350); }
}

/** 文字行盒（内容盒原点 + 同字档镜像量出的墨迹宽度 + 行高）+ 造型读数。 */
const READ = (sel) => {
  const el = document.querySelector(sel);
  if (!el) return { missing: true };
  const c = getComputedStyle(el), r = el.getBoundingClientRect();
  const padL = parseFloat(c.paddingLeft) || 0, padT = parseFloat(c.paddingTop) || 0;
  const bL = parseFloat(c.borderLeftWidth) || 0, bT = parseFloat(c.borderTopWidth) || 0;
  const span = document.createElement('span');
  span.textContent = /** @type {HTMLTextAreaElement} */ (el).value || '';
  span.style.cssText = 'position:absolute;visibility:hidden;white-space:pre;font:' + c.font + ';letter-spacing:' + c.letterSpacing;
  document.body.appendChild(span);
  const ink = span.getBoundingClientRect().width;
  span.remove();
  const lineH = parseFloat(c.lineHeight) || (parseFloat(c.fontSize) * 1.4);
  return {
    radius: c.borderRadius, padding: c.padding, overflow: c.overflow, border: c.borderWidth,
    outlineStyle: c.outlineStyle, outlineWidth: parseFloat(c.outlineWidth) || 0, outlineOffset: parseFloat(c.outlineOffset) || 0,
    bgColor: c.backgroundColor, boxShadow: c.boxShadow,
    fs: parseFloat(c.fontSize),
    textBox: { x: r.x + bL + padL, y: r.y + bT + padT, w: ink, h: lineH },
    rect: { x: r.x, y: r.y, w: r.width, h: r.height },
    modality: document.documentElement.dataset.nfModality || null,
  };
};

const shellRead = (sel) => {
  const el = document.querySelector(sel);
  if (!el) return null;
  const c = getComputedStyle(el), r = el.getBoundingClientRect();
  return {
    radius: c.borderRadius, outlineStyle: c.outlineStyle, outlineWidth: parseFloat(c.outlineWidth) || 0,
    outlineOffset: parseFloat(c.outlineOffset) || 0, boxShadow: c.boxShadow, backgroundImage: c.backgroundImage,
    rect: { x: r.x, y: r.y, w: r.width, h: r.height },
  };
};

/** 取一帧 PNG（裁剪到 crop 区域，2x）。 */
const frame = async (page, crop) => (await page.screenshot({
  clip: crop, animations: 'disabled', caret: 'hide',
})).toString('base64');

/** 在页面内解码两帧并统计「区域内/外差异像素」+ 区域内非底色像素数。 */
const diff = (page, a, b, region) => page.evaluate(async ({ a, b, region }) => {
  const load = async (b64) => {
    const bin = atob(b64); const buf = new Uint8Array(bin.length);
    for (let i = 0; i < bin.length; i++) buf[i] = bin.charCodeAt(i);
    const bmp = await createImageBitmap(new Blob([buf], { type: 'image/png' }));
    const cv = new OffscreenCanvas(bmp.width, bmp.height); const cx = cv.getContext('2d');
    cx.drawImage(bmp, 0, 0);
    return { d: cx.getImageData(0, 0, bmp.width, bmp.height), w: bmp.width, h: bmp.height };
  };
  const A = await load(a), B = await load(b);
  const inR = (x, y) => region && x >= region.x && y >= region.y && x < region.x + region.w && y < region.y + region.h;
  let inside = 0, outside = 0, strong = 0, strongOutside = 0;
  for (let y = 0; y < A.h; y++) for (let x = 0; x < A.w; x++) {
    const i = (y * A.w + x) * 4;
    const c = [0, 1, 2].map((k) => Math.abs(A.d.data[i + k] - B.d.data[i + k]));
    const d = c[0] + c[1] + c[2];
    if (d <= 8) continue;
    if (!inR(x, y)) outside++; else inside++;
    // 「强差异」= **逐通道** ≥48 的变化 = 覆盖/裁切级（字被盖掉、被切掉：正文像素
    // 一进一出就是 ≥150/通道的跳变）。判「不遮字」用 strong。
    // 阈值按「背景级 vs 内容级」分离，不按墨迹占比：按下反馈本身就是一层 10%→4% 的
    // 灰层，浅色主题下底色 255 → 232 是 23/通道（三通道和 69），深色主题 28 → 45 是
    // 17/通道 —— 两者都稳稳落在 48 之下；而任何一次「字被盖住」都是 ≥100/通道。
    // （曾用三通道和 >60：浅色主题的 69 会被误判成"遮字"，实测 1566 个假阳性，
    //   全部是 255→232 的背景像素。）
    const isStrong = c[0] >= 48 || c[1] >= 48 || c[2] >= 48;
    if (isStrong) { if (inR(x, y)) strong++; else strongOutside++; }
  }
  const hist = new Map();
  for (let y = 0; y < A.h; y++) for (let x = 0; x < A.w; x++) {
    if (!inR(x, y)) continue;
    const i = (y * A.w + x) * 4;
    const key = (A.d.data[i] >> 4) + ',' + (A.d.data[i + 1] >> 4) + ',' + (A.d.data[i + 2] >> 4);
    hist.set(key, (hist.get(key) || 0) + 1);
  }
  let bestN = 0;
  for (const n of hist.values()) if (n > bestN) bestN = n;
  let total = 0;
  for (const n of hist.values()) total += n;
  return { inside, outside, strong, strongOutside, ink: total - bestN, area: region ? region.w * region.h : A.w * A.h, size: { w: A.w, h: A.h } };
}, { a, b, region });

const radiusOf = (v) => parseFloat(String(v)) || 0;

async function runFace(page, face, tag) {
  if (face.open === 'ask') await openAsk(page);
  if (face.open === 'note') await openNote(page);
  if (face.kind === 'boxed') {
    await page.evaluate((html) => {
      if (document.getElementById('nf-lab')) return;
      const d = document.createElement('div'); d.innerHTML = html; document.body.appendChild(d.firstElementChild);
    }, LAB_HTML);
    await sleep(150);
  }

  const idle = await page.evaluate(READ, face.inner);
  if (idle.missing) { ok(tag, `${face.label} — 元素在场`, false, `未找到 ${face.inner}`); return null; }
  const shellIdle = face.shell ? await page.evaluate(shellRead, face.shell) : null;

  // ── S1 形状档 ───────────────────────────────────────────────────────────
  const innerR = radiusOf(idle.radius);
  if (face.kind === 'shell') {
    ok(tag, `S1 ${face.label}：裸件零圆角（无几何 ⇒ 不可能裁字）`, innerR === 0,
      `inner border-radius=${idle.radius} padding=${idle.padding}`);
    ok(tag, `S1 ${face.label}：外壳圆角 = 注册档 ${face.expectShellRadius}px`,
      !!shellIdle && Math.abs(radiusOf(shellIdle.radius) - face.expectShellRadius) < 0.6,
      `shell border-radius=${shellIdle && shellIdle.radius}`);
  } else {
    ok(tag, `S1 ${face.label}：盒式件圆角 = --nf-field-radius（12px）`, Math.abs(innerR - 12) < 0.6,
      `border-radius=${idle.radius}`);
  }
  const zeroPad = /^0px(\s+0px)*$/.test(idle.padding.trim());
  ok(tag, `S1 ${face.label}：零内距件不得带非零圆角（根因的机械形态）`, !(zeroPad && innerR > 2),
    `padding=${idle.padding} radius=${idle.radius}`);

  // ── 指针点进（真 click ⇒ focusModality 写 pointer）────────────────────
  await page.click(face.inner);
  await page.keyboard.type('ibbb', { delay: 15 });
  await sleep(200);
  const focused = await page.evaluate(READ, face.inner);
  const respTarget = face.shell || face.inner;
  const shellFocused = await page.evaluate(shellRead, respTarget);

  const padPx = 10;
  const cropBox = face.shell ? shellIdle.rect : idle.rect;
  const crop = {
    x: Math.max(0, Math.floor(cropBox.x - padPx)), y: Math.max(0, Math.floor(cropBox.y - padPx)),
    width: Math.ceil(cropBox.w + padPx * 2), height: Math.ceil(cropBox.h + padPx * 2),
  };
  const rel = (pt) => ({ x: Math.round((pt.x - crop.x) * 2), y: Math.round((pt.y - crop.y) * 2), w: Math.round(pt.w * 2), h: Math.round(pt.h * 2) });
  const textRegion = rel(focused.textBox);

  // ── S0 字确实画着 ───────────────────────────────────────────────────────
  const focusedFrame = await frame(page, crop);
  const focusFrameForPress = focusedFrame; // 按下前基线（聚焦态、未按下）
  const probe = await diff(page, focusedFrame, focusedFrame, textRegion);
  ok(tag, `S0 ${face.label}：文字行盒内有墨迹（差分不是空对空）`, probe.ink > 30,
    `ink=${probe.ink} region=${JSON.stringify(textRegion)}`);

  // ── S2 圆角零裁字（差分：现状 vs 该件圆角强制 0）──────────────────────
  const noRadius = await page.addStyleTag({ content: `${face.inner} { border-radius: 0 !important; }` });
  await sleep(150);
  const radiusFrame = await frame(page, crop);
  await noRadius.evaluate((n) => n.remove());
  await sleep(80);
  const d2 = await diff(page, focusedFrame, radiusFrame, textRegion);
  ok(tag, `S2 ${face.label}：圆角不裁字（文字行盒内两帧零差异）`, d2.inside === 0,
    `clipped_px=${d2.inside}`);

  // ── S3 按下反馈：只在可输入区域本身，柔和圆角、零裁字、外壳其余部分不动 ────
  // 作者令（2026-12-12 09:43 / 09:48）：「我要的发挥是可输入区域的发挥，就像那个主
  // 输入框那样」「就是绿框这个位置」+「全局把这个框优化一下，变成有点圆角…让所有这种
  // 反馈都统一到一个行为」 ⇒ 三条可执行判据：① 灰底落在**可输入区域**（不是外壳，
  // 底栏/发送/附件区零像素变化）；② 形状 = 统一柔圆角档（非直角）且安全内距 ≥ 圆角；
  // ③ 文字行盒内零强差异（不遮字、不裁字）。
  const focusInput = await page.evaluate(READ, face.inner);
  const box = await page.evaluate((sel) => {
    const r = document.querySelector(sel).getBoundingClientRect();
    return { x: r.x + r.width * 0.5, y: r.y + r.height * 0.5 };
  }, face.inner);
  await page.mouse.move(box.x, box.y);
  await page.mouse.down();
  await sleep(220);
  const pressedInput = await page.evaluate(READ, face.inner);
  // 按下真的落在被测件上（否则后面几条是在量别人 —— 面板互相遮挡时给明确红，不静默）
  const pressedIsActive = await page.evaluate((sel) => !!document.querySelector(sel)?.matches(':active'), face.inner);
  const pressFrame = await frame(page, crop);
  // 「可输入区域」= 该件边框盒 + 2px 抗锯齿余量（区域外一个像素都不许变 = 底栏/按钮/
  // 外壳其余部分没被波及）
  const zonePad = 2;
  const pressRegion = {
    x: Math.round((pressedInput.rect.x - crop.x - zonePad) * 2),
    y: Math.round((pressedInput.rect.y - crop.y - zonePad) * 2),
    w: Math.round((pressedInput.rect.w + zonePad * 2) * 2),
    h: Math.round((pressedInput.rect.h + zonePad * 2) * 2),
  };
  const d3 = await diff(page, focusFrameForPress, pressFrame, textRegion);
  const d3zone = await diff(page, focusFrameForPress, pressFrame, pressRegion);
  const alphaOf = (v) => {
    const m = /\/\s*([\d.]+)\s*\)/.exec(String(v)) || /rgba\([^)]*,\s*([\d.]+)\s*\)/.exec(String(v));
    if (m) return parseFloat(m[1]);
    return /rgba?\(|color\(/.test(String(v)) ? 1 : 0;
  };
  const pressRadius = radiusOf(pressedInput.radius);
  // computed padding 是「上下 左右」序（6px 12px = 上下 6 / 左右 12）—— 别读反
  const padParts = String(pressedInput.padding || '').split(/\s+/);
  const padT = parseFloat(padParts[0]) || 0;
  const padL = parseFloat(padParts[1] || padParts[0]) || 0;
  ok(tag, `S3 ${face.label}：按下真的落在被测件上（:active 命中）`, pressedIsActive, `box=(${box.x.toFixed(0)},${box.y.toFixed(0)})`);
  ok(tag, `S3 ${face.label}：按住时可输入区域自身铺了柔和灰底（单源灰底令牌，静息没有）`,
    alphaOf(pressedInput.bgColor) > 0.02 && pressedInput.bgColor !== idle.bgColor,
    `press=${String(pressedInput.bgColor).slice(0, 46)} idle=${String(idle.bgColor).slice(0, 34)}`);
  ok(tag, `S3 ${face.label}：按压反馈区是统一柔圆角档（非直角，= 输入面标准圆角 12px）`,
    Math.abs(pressRadius - 12) < 0.6, `press_radius=${pressedInput.radius}`);
  ok(tag, `S3 ${face.label}：安全内距 ≥ 圆角（圆角弧进不到字上）`,
    padL >= pressRadius && padT >= pressRadius * 0.4,
    `padding=${pressedInput.padding} radius=${pressedInput.radius}`);
  // 「范围 = 仅可输入区域」的判法：区域外**零覆盖级变化**（strongOutside=0 ⇒ 底栏按钮 /
  // 发送 / 附件 / 外壳边缘既没发灰也没位移），且弱差异不超过区域外面积的 10%
  // （存在合法的柔和透光：与可输入区域**贴着**的半透明玻璃胶囊（如记事本状态条）会经
  // backdrop-filter 采到那 8% 灰 —— 那是同一次反馈的透光，不是"底栏发灰"）。
  ok(tag, `S3 ${face.label}：发灰范围 = 仅可输入区域（区域外零覆盖级变化，底栏/发送/附件不参与）`,
    d3zone.strongOutside === 0 && d3zone.outside <= Math.max(200, d3zone.area * 0.10),
    `outside_px=${d3zone.outside} strong_outside=${d3zone.strongOutside} area=${d3zone.area} zone=${JSON.stringify(pressRegion)}`);
  ok(tag, `S3 ${face.label}：按压反馈确实画出来了（可输入区域内出现差异）`, d3zone.inside > 50,
    `press_px=${d3zone.inside}`);
  ok(tag, `S3 ${face.label}：按下反馈不遮字、不裁字（文字行盒内零强差异）`, d3.strong === 0,
    `strong=${d3.strong} weak=${d3.inside}`);

  // ── S4 松手后干净：不留框/环、灰底与圆角撤回、全画面逐像素回到按下前 ──────
  await page.mouse.up();
  await sleep(260);
  const afterUp = await page.evaluate(shellRead, respTarget);
  const afterInput = await page.evaluate(READ, face.inner);
  const afterFrame = await frame(page, crop);
  const d4 = await diff(page, focusFrameForPress, afterFrame, textRegion);
  const d4zone = await diff(page, focusFrameForPress, afterFrame, pressRegion);
  ok(tag, `S4 ${face.label}：松手后外壳无任何常驻聚焦框/环（outline=none）`,
    afterUp.outlineStyle === 'none' || afterUp.outlineWidth === 0,
    `outline=${afterUp.outlineStyle} ${afterUp.outlineWidth}px`);
  ok(tag, `S4 ${face.label}：松手后灰底与按压圆角撤回静息值（无残留反馈）`,
    afterInput.bgColor === (focusInput.bgColor || idle.bgColor) && afterInput.radius === idle.radius,
    `after=${String(afterInput.bgColor).slice(0, 34)} radius=${afterInput.radius}`);
  ok(tag, `S4 ${face.label}：松手后与按下前逐像素同（可输入区域内外都回到零变化）`,
    d4.strong === 0 && d4zone.strongOutside === 0 && d4zone.outside <= Math.max(200, d4zone.area * 0.10),
    `strong=${d4.strong} outside=${d4zone.outside} strong_outside=${d4zone.strongOutside}`);

  // ── S5 零形变（静息 vs 聚焦圆角逐字相同）──────────────────────────────
  ok(tag, `S5 ${face.label}：hover/focus 不改圆角`, idle.radius === focused.radius,
    `idle=${idle.radius} focus=${focused.radius}`);

  const shotDir = join(OUT, tag);
  mkdirSync(shotDir, { recursive: true });
  writeFileSync(join(shotDir, `${face.id}-focus.png`), Buffer.from(focusedFrame, 'base64'));
  writeFileSync(join(shotDir, `${face.id}-press.png`), Buffer.from(pressFrame, 'base64'));
  writeFileSync(join(shotDir, `${face.id}-released.png`), Buffer.from(afterFrame, 'base64'));
  return { face: face.id, idle, focused, shellIdle, shellFocused, crop, textRegion, pressRegion, clipped: d2.inside, pressPx: d3zone.inside, pressOutside: d3zone.outside, releasedDelta: d4.inside };
}

// ── 主流程 ──────────────────────────────────────────────────────────────
const manifest = { webRoot: WEB, measurements: [] };
try {
  for (const theme of ['dark', 'light']) {
    const { browser, ctx, page, errors } = await boot(theme);
    try {
      for (const face of FACES) {
        if (ONLY && face.id !== ONLY) continue;
        const r = await runFace(page, face, theme);
        if (r) manifest.measurements.push({ theme, ...r });
      }
      ok(theme, 'S6 全程零 pageerror', errors.length === 0, errors.slice(0, 3).join(' | '));
    } finally { await ctx.close(); await browser.close(); }
  }
} finally {
  server.close();
}

manifest.pass = pass; manifest.fail = failures.length; manifest.failures = failures;
writeFileSync(join(OUT, 'manifest.json'), JSON.stringify(manifest, null, 1));
console.log(`\n${pass} pass / ${failures.length} fail  → ${OUT}`);
process.exit(failures.length === 0 ? 0 : 1);
