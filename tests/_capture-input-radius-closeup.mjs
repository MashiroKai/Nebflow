#!/usr/bin/env node
// _capture-input-radius-closeup.mjs — 输入面「圆角裁字」实拍取证（一次性交付件）
// （input-radius-focus-response 批 2026-12-12；作者实拍报障的同一现场：
//   Canvas Ask 输入条 + 组字期 IME 下划线 + 首字 "i"）
//
// 与 tests/input-radius-focus-clip.spec.mjs 的分工：spec 出**判据**（像素差分，跑门禁），
// 本脚本出**人眼可看的对照图**（同一裁剪几何，改前/改后、暗/亮四组）。
//
// 关键手法：IME 下划线是 Chromium 在**组字期**画的，合成 DOM 事件画不出来 ——
// 这里走 CDP `Input.imeSetComposition`，让引擎真的进入组字态（作者截图里的蓝色
// 下划线就是这个），因此「下划线左端被圆弧切掉」这件事会被原样复现。
//
// 运行：
//   NEBFLOW_WEB_ROOT=<web 根> node tests/_capture-input-radius-closeup.mjs <outDir> <tag>
//   例（改前）：git archive <base> src/main/resources/web | tar -x -C /tmp/nf-before
//     NEBFLOW_WEB_ROOT=/tmp/nf-before/src/main/resources/web node tests/_capture-input-radius-closeup.mjs out before
import { chromium } from 'playwright';
import { createServer } from 'node:http';
import { mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { dirname, extname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const ROOT = resolve(HERE, '..');
const WEB = process.env.NEBFLOW_WEB_ROOT ? resolve(process.env.NEBFLOW_WEB_ROOT) : join(ROOT, 'src', 'main', 'resources', 'web');
const OUT = resolve(process.argv[2] || join(ROOT, 'evidence', 'input-radius-closeup'));
const TAG = process.argv[3] || 'shot';
mkdirSync(OUT, { recursive: true });

const MIME = { '.html': 'text/html', '.js': 'text/javascript', '.mjs': 'text/javascript', '.css': 'text/css', '.svg': 'image/svg+xml', '.png': 'image/png', '.json': 'application/json', '.woff': 'font/woff', '.woff2': 'font/woff2' };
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

const browser = await chromium.launch();
const report = { webRoot: WEB, tag: TAG, shots: [] };

for (const theme of ['dark', 'light']) {
  const ctx = await browser.newContext({
    viewport: { width: 1500, height: 950 }, colorScheme: theme, deviceScaleFactor: 4,
    locale: 'zh-CN', reducedMotion: 'reduce',
  });
  await ctx.addInitScript(() => {
    for (const k of ['nebflow_token', 'neblink_token']) localStorage.setItem(k, 't');
    for (const k of ['nebflow_locale', 'neblink_locale']) localStorage.setItem(k, 'zh-CN');
    for (const k of ['nebflow_canvas_tabs', 'neblink_canvas_tabs']) localStorage.setItem(k, JSON.stringify({ v: 2, tabs: [] }));
  });
  const page = await ctx.newPage();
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

  const abs = '/tmp/closeup/裁字实拍.md';
  await page.evaluate(({ abs }) => window.dispatchEvent(new CustomEvent('workspace-open-item', {
    detail: { id: 'file:' + abs, itemType: 'markdown', title: '裁字实拍.md', content: '# t\n\nmock\n', absPath: abs, pinned: true },
  })), { abs });
  await page.waitForSelector(`.canvas-tab-pane[data-tab-id="file:${abs}"]`, { state: 'visible', timeout: 10000 });
  await sleep(300);
  await page.click('.ask-fab');
  await sleep(450);

  const ta = '.ask-dock textarea';
  await page.click(ta);
  await sleep(120);

  // 真组字态：Chromium 因此画 IME 下划线（作者报障截图里的蓝线）
  const cdp = await ctx.newCDPSession(page);
  await cdp.send('Input.imeSetComposition', { text: 'ibbb', selectionStart: 4, selectionEnd: 4 });
  await sleep(250);

  const geo = await page.evaluate((sel) => {
    const el = document.querySelector(sel);
    const shell = document.querySelector('.ask-dock .ask-input');
    const r = el.getBoundingClientRect(), s = shell.getBoundingClientRect();
    const c = getComputedStyle(el);
    return {
      ta: { x: r.x, y: r.y, w: r.width, h: r.height }, shell: { x: s.x, y: s.y, w: s.w || s.width, h: s.height },
      radius: c.borderRadius, padding: c.padding, overflow: c.overflow,
      shellRadius: getComputedStyle(shell).borderRadius, shellOutline: getComputedStyle(shell).outline,
      value: el.value,
    };
  }, ta);
  report.shots.push({ theme, geo });

  const cropAround = (px, pad) => ({ x: Math.max(0, px.x - pad), y: Math.max(0, px.y - pad), width: px.w + pad * 2, height: px.h + pad * 2 });
  const shot = async (name, clip) => {
    const path = join(OUT, `${TAG}-${theme}-${name}.png`);
    await page.screenshot({ path, clip, animations: 'disabled', caret: 'hide' });
    return path;
  };
  // ① 首字特写：文字行盒左侧 34×26 CSS px（作者截图同视角）
  const tight = { x: geo.ta.x - 3, y: geo.ta.y - 2, width: 34, height: 26 };
  report.shots[report.shots.length - 1].tight = await shot('01-glyph-closeup', tight);
  // ①b 同一视角的「组字结束、纯文本」态（去掉 IME 高亮块，只看字形本身的裁切）
  await cdp.send('Input.insertText', { text: 'ibbb' });
  await sleep(200);
  report.shots[report.shots.length - 1].tightPlain = await shot('01b-glyph-plain', tight);
  // ② 输入条全景（聚焦常态：作者要的「干净、无灰色聚焦框」）
  report.shots[report.shots.length - 1].shell = await shot('02-shell', cropAround(geo.shell, 12));
  // ②b 按下态（`:active`）：唯一的灰色反馈影，按住才出现、松手即消失
  await page.mouse.move(geo.ta.x + geo.ta.w * 0.6, geo.ta.y + geo.ta.h * 0.5);
  await page.mouse.down();
  await sleep(260);
  report.shots[report.shots.length - 1].pressed = await shot('02b-shell-pressed', cropAround(geo.shell, 12));
  await page.mouse.up();
  await sleep(260);
  report.shots[report.shots.length - 1].released = await shot('02c-shell-released', cropAround(geo.shell, 12));
  // ③ 页面全景（上下文：暗色 Canvas 面板里的 ask 输入条）
  report.shots[report.shots.length - 1].page = await shot('03-context', { x: 0, y: 0, width: 1500, height: 950 });

  // ── 主会话输入框（作者 09:43 令的参照物：「就像那个主输入框那样」）─────────
  // 同一判据的第二个落点：聚焦常态干净、按住时**只有可输入区域**发灰（圆角柔和）、
  // 底栏工具区 / 发送键 / 附件键不动，松手恢复。
  const mainSel = '#input';
  await page.click(mainSel);
  await page.keyboard.type('ibbb', { delay: 15 });
  await sleep(200);
  const mgeo = await page.evaluate((sel) => {
    const el = document.querySelector(sel);
    const shell = document.querySelector('#input-bar');
    const r = el.getBoundingClientRect(), s = shell.getBoundingClientRect();
    return { ta: { x: r.x, y: r.y, w: r.width, h: r.height }, shell: { x: s.x, y: s.y, w: s.width, h: s.height } };
  }, mainSel);
  const next = () => { report.shots.push({ theme, main: mgeo }); return report.shots[report.shots.length - 1]; };
  next().mainFocus = await shot('04-main-focus', cropAround(mgeo.shell, 12));
  await page.mouse.move(mgeo.ta.x + mgeo.ta.w * 0.5, mgeo.ta.y + mgeo.ta.h * 0.5);
  await page.mouse.down();
  await sleep(260);
  next().mainPressed = await shot('05-main-pressed', cropAround(mgeo.shell, 12));
  await page.mouse.up();
  await sleep(260);
  next().mainReleased = await shot('06-main-released', cropAround(mgeo.shell, 12));

  await ctx.close();
}
await browser.close();
server.close();
writeFileSync(join(OUT, `${TAG}-report.json`), JSON.stringify(report, null, 1));
console.log(JSON.stringify(report, null, 1));
