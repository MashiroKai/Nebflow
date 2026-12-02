#!/usr/bin/env node
// _capture-diff-ui-real-host.mjs — Canvas Diff P0-UI 定稿（§9.1）**真实宿主**外观取证
// （canvas-diff-p0-ui r2 批 2026-12-02；作者令：外观类必须在真实宿主（Canvas 查看器）
// 里验收、与同画布的 HTML 查看器对照，明／暗、桌面／手机真机截图；夹具样张不算）。
//
// 装置与 tests/_capture-real-canvas-evidence.mjs 同族（作者 2026-11-19「夹具/对照页
// 不能当验收证据」令的真 canvas 取证配方）：
//   · 真隔离实例：真引擎（真路由/真数据/真工具链），mock LLM 顶替模型端点（零外部
//     网络、零花费）；数据根 = mkdtemp 临时根，端口 = 随机空闲位（拒绝宿主端口）；
//   · 真 ask_edit 回合：mock LLM 返回 ask_edit 工具调用 → 真引擎真落盘 + 真
//     `askEditApplied` 帧 → canvas 自然长出 askreview 审阅页签（nf-dv 块尾幽灵行）；
//   · 真「Diff 视角」：文件页签入口钮（.canvas-diff-entry，真实 gate 亮起）人手点击
//     → pane[data-diff-mode=1]（吸顶条去重 / 底带·角落双勾 ✓✓✗✗ / Ask 唯一实心）；
//   · 对照面：同画布的 markdown 查看器与 HTML 查看器页签（同 header/主题下对照）。
// 每张截图附「真 canvas 凭据」（页面 URL + .canvas-tab-pane 在场 + 容器链可视读数）
// 与 UI 探针读数，落 manifest.json。
//
// 用法：node tests/_capture-diff-ui-real-host.mjs <outDir>
// 收尾：SIGTERM 自己 spawn 的引擎 pid → 验端口释放 → 删自建临时根。

import { chromium } from 'playwright';
import { spawn, spawnSync } from 'node:child_process';
import { createServer } from 'node:net';
import { createHash } from 'node:crypto';
import { existsSync, mkdirSync, mkdtempSync, readFileSync, realpathSync, rmSync, writeFileSync, cpSync, readdirSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const REPO = resolve(HERE, '..');
const OUT = resolve(process.argv[2] && !process.argv[2].startsWith('--')
  ? process.argv[2] : join(REPO, 'evidence', 'diff-ui-real-host'));
mkdirSync(OUT, { recursive: true });
const HOST_ROOT = join(process.env.HOME || '', '.stand');
const ISO_BASE = join(tmpdir(), 'stand-diff-ui-real');
const FORBIDDEN = new Set([6138, 8080, 8097, 3000, 5173]);
const CP = readFileSync(join(REPO, 'target', 'iso-fullclasspath.txt'), 'utf8').trim().split('\n').pop();

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const log = (...a) => console.log('[real-ui]', ...a);

async function freePort() {
  for (;;) {
    const s = createServer();
    await new Promise((ok, fail) => s.listen(0, '127.0.0.1', ok).once('error', fail));
    const p = s.address().port;
    await new Promise((ok) => s.close(ok));
    if (p >= 1024 && !FORBIDDEN.has(p)) return p;
  }
}
async function httpStatus(url) {
  try { return (await fetch(url, { signal: AbortSignal.timeout(2000) })).status; } catch { return 0; }
}
async function waitHealth(base, ms) {
  const end = Date.now() + ms;
  while (Date.now() < end) { if (await httpStatus(base + '/api/health') === 200) return true; await sleep(250); }
  return false;
}

const PROJECT = 'diff-ui-real-demo';
const NOTES_SEED = 'alpha\nbeta\ngamma\ndelta\nepsilon\nzeta\neta\ntheta\niota\n'
  + 'kappa\nlambda\nmu\nnu\nxi\nomicron\npi\nrho\nsigma\ntau\nupsilon\nphi\nchi\npsi\nomega\n';
const HTML_SEED = '<!doctype html><html><head><meta charset="utf-8"><title>对照页</title></head>'
  + '<body><h1>HTML 查看器对照面</h1>' + '<p>同画布 HTML 查看器对照行</p>\n'.repeat(0)
  + Array.from({ length: 24 }, (_, i) => `<p>对照段落 ${i + 1}：同画布 HTML 查看器对照行。</p>`).join('\n')
  + '</body></html>\n';

let mock = null;
let engine = null;

async function startMockLlm() {
  const port = await freePort();
  const child = spawn(process.execPath, [join(REPO, 'tests/fixtures/diff-ui-real-host/mock-llm.mjs'), String(port)], { stdio: ['pipe', 'pipe', 'pipe'] });
  let out = ''; child.stdout.on('data', (d) => { out += d; }); child.stderr.on('data', (d) => { out += d; });
  await sleep(400);
  log('mock-llm on', port);
  return { port, child, log: () => out };
}

async function startIsolated() {
  mkdirSync(ISO_BASE, { recursive: true });
  const root = mkdtempSync(join(ISO_BASE, 'run-'));
  // 8.3 短路径归一（Windows 坑：%TEMP% 可能给短形 D:\STAND-~3\...，而引擎侧文件
  // API 回长形 D:\stand-tmp\...——同目录两种字符串形态会让 absPath/sid 全线错配）。
  const rootReal = realpathSync.native(root);   // native 才展开 8.3 短名（realpathSync 原样返回）
  const home = join(rootReal, 'home');
  mkdirSync(home, { recursive: true });
  writeFileSync(join(home, 'nebflow.json'), JSON.stringify({
    workSchedule: { enabled: false },
    safety: { defaultMode: 'auto-all' },
    plugins: { autoAllocate: false },
    llm: {
      providers: { mock: { baseUrl: `http://127.0.0.1:${mock.port}/v1/`, apiKey: 'sk-mock', protocol: 'openai', models: [{ id: 'mock-1', maxTokens: 8192, contextWindow: 128000 }] } },
      fallback: { preferred: 'mock/mock-1', fallbacks: [] },
    },
  }, null, 2) + '\n');
  writeFileSync(join(home, 'onboarding.json'), JSON.stringify({ state: 'skipped' }) + '\n');
  try { cpSync(join(HOST_ROOT, 'agents'), join(home, 'agents'), { recursive: true, filter: (s) => !s.includes('.bak') }); } catch { /* optional */ }
  const agentsDir = join(home, 'agents');
  if (existsSync(agentsDir)) {
    for (const name of readdirSync(agentsDir)) {
      const aj = join(agentsDir, name, 'agent.json');
      if (!existsSync(aj)) continue;
      let obj = {};
      try { obj = JSON.parse(readFileSync(aj, 'utf8')); } catch { obj = {}; }
      obj.model = { preferred: 'mock/mock-1', fallbacks: [] };
      writeFileSync(aj, JSON.stringify(obj) + '\n');
    }
  }
  const ws = join(home, 'ws-' + PROJECT);
  mkdirSync(ws, { recursive: true });
  writeFileSync(join(ws, 'project-notes.md'), `# ${PROJECT}\n\nreal-host diff-ui evidence workspace.\n`);
  writeFileSync(join(ws, 'notes.md'), NOTES_SEED);
  writeFileSync(join(ws, 'page.html'), HTML_SEED);
  writeFileSync(join(ws, '.gitignore'), '.nebflow/\n');
  const git = (args) => spawnSync('git', ['-c', 'user.email=evidence@local', '-c', 'user.name=evidence', ...args], { cwd: ws, encoding: 'utf8' });
  git(['init', '-q']); git(['add', '-A']); git(['commit', '-q', '-m', 'baseline']);

  const projDir = join(home, 'projects', PROJECT);
  mkdirSync(projDir, { recursive: true });
  writeFileSync(join(projDir, 'project.json'), JSON.stringify({ name: PROJECT, workspace: ws, agentFile: join(ws, 'project-notes.md'), createdAt: 1763600000000 }, null, 2) + '\n');

  const port = await freePort();
  const base = `http://127.0.0.1:${port}`;
  const env = { ...process.env, STAND_HOME: home, NEBFLOW_HOME: home, NEBFLOW_GATEWAY_PORT: String(port) };
  delete env.STAND_OPEN_BROWSER; delete env.NEBFLOW_OPEN_BROWSER;
  const child = spawn('java', ['-cp', CP, 'nebflow.Main', '--home', home, '--port', String(port), '--no-browser', '--foreground'], {
    cwd: REPO, env, stdio: ['ignore', 'pipe', 'pipe'],
  });
  let eng = '';
  const flushEng = () => { try { writeFileSync(join(OUT, '_engine.log'), eng); } catch { /* */ } };
  child.stdout.on('data', (d) => { eng += d; flushEng(); });
  child.stderr.on('data', (d) => { eng += d; flushEng(); });
  const ok = await waitHealth(base, 90_000);
  if (!ok) { try { child.kill('SIGKILL'); } catch { /* */ } throw new Error('engine not ready:\n' + eng.slice(-2000)); }
  writeFileSync(join(OUT, '_engine.log'), eng);
  log('isolated ready', base, 'pid', child.pid, 'home', home);
  return { root: rootReal, home, ws, port, base, pid: child.pid, child, engineLog: () => eng };
}

/** 真 canvas 凭据：页面 URL + 活动画布页签容器在场 + 容器链可视读数。 */
async function canvasCredential(page, tabIdPrefix) {
  return page.evaluate((prefix) => {
    const panes = Array.from(document.querySelectorAll('.canvas-tab-pane'));
    const active = panes.filter((e) => e.classList.contains('active'));
    const mate = panes.filter((e) => String(e.dataset.tabId || '').startsWith(prefix));
    const pane = mate[mate.length - 1] || null;
    return {
      pageUrl: location.href,
      canvasPane: {
        selector: pane ? `.canvas-tab-pane[data-tab-id="${pane.dataset.tabId}"]` : null,
        present: !!pane, tabId: pane ? pane.dataset.tabId : null,
        active: pane ? pane.classList.contains('active') : null,
        diffMode: pane ? pane.dataset.diffMode || null : null,
        rect: pane ? (({ x, y, width, height }) => ({ x: Math.round(x), y: Math.round(y), w: Math.round(width), h: Math.round(height) }))(pane.getBoundingClientRect()) : null,
      },
      activeTabs: active.map((e) => e.dataset.tabId),
      allTabs: panes.map((e) => e.dataset.tabId),
      bodyMobileLayer: document.body.classList.contains('mobile-layer'),
      canvasPanelPresent: !!document.querySelector('#canvas-panel'),
      viewport: { w: window.innerWidth, h: window.innerHeight },
    };
  }, tabIdPrefix);
}

/** Diff 视角 UI 探针（真实宿主 computed 读数：定稿 ①②③④ 各一条）。 */
const DIFF_PROBE = `(() => {
  const cs = (el) => el ? getComputedStyle(el) : null;
  const alpha0 = (c) => !c || c === 'transparent' || /rgba?\\(\\s*0(?:,\\s*0){2}(?:,\\s*0)?\\s*\\)/.test(c);
  const pane = document.querySelector('.canvas-tab-pane[data-diff-mode="1"]');
  const subbar = pane ? pane.querySelector('.nf-dv-subbar') : null;
  const s = subbar ? cs(subbar) : null;
  const chunkBtns = [...(pane ? pane.querySelectorAll('.nf-dv-chunkbtn') : [])].map((b) => {
    const r = b.getBoundingClientRect(); const st = cs(b);
    const row = b.closest('.cm-chunkButtons');
    return { text: (b.textContent || '').trim(), svg: !!b.querySelector('svg'),
      w: +r.width.toFixed(1), h: +r.height.toFixed(1),
      bgTransparent: alpha0(st.backgroundColor), border: st.borderTopWidth + ' ' + st.borderTopStyle,
      rowPosition: row ? cs(row).position : null,
      rowBorderTop: row ? cs(row).borderTopStyle + ' ' + cs(row).borderTopWidth : null,
      rowOrder: row ? cs(row).order : null };
  });
  const band = ['.canvas-diff-accept-all', '.canvas-diff-reject-all', '.canvas-diff-exit'].map((sel) => {
    const b = document.querySelector(sel); if (!b) return { sel, present: false };
    const r = b.getBoundingClientRect(); const st = cs(b);
    return { sel, present: true, text: (b.textContent || '').trim(), svg: !!b.querySelector('svg'),
      svgPaths: b.querySelectorAll('svg path').length,
      w: +r.width.toFixed(1), h: +r.height.toFixed(1),
      title: b.title || '', bgTransparent: alpha0(st.backgroundColor) };
  });
  const ask = document.querySelector('.ask-fab:not(.note-fab)');
  const entry = document.querySelector('.canvas-diff-entry');
  // 反馈批 r3 座位缝距（作者令「间距也不对…按钮不得相碰」）：exit↔ask 与
  // accept↔reject 的实测水平缝（px，圆整；负值 = 重叠）。
  const gap = (sa, sb) => {
    const ra = document.querySelector(sa), rb = document.querySelector(sb);
    if (!ra || !rb) return null;
    const A = ra.getBoundingClientRect(), B = rb.getBoundingClientRect();
    return Math.round(Math.max(B.left - A.right, A.left - B.right));
  };
  const subbarCapsule = pane ? pane.querySelector('.nf-dv-subbar-capsule') : null;
  const capRect = subbarCapsule ? (() => { const r = subbarCapsule.getBoundingClientRect(); return { x: Math.round(r.x), y: Math.round(r.y), w: Math.round(r.width), h: Math.round(r.height) }; })() : null;
  return {
    subbar: subbar ? { fileSeg: !!subbar.querySelector('.nf-dv-subbar-file'),
      counts: (subbar.querySelector('.nf-dv-subbar-counts') || {}).textContent || null,
      navpos: (subbar.querySelector('.nf-dv-navpos') || {}).textContent || null,
      navbtns: subbar.querySelectorAll('.nf-dv-navbtn').length,
      border: s.borderBottomWidth + ' ' + s.borderBottomStyle, bgTransparent: alpha0(s.backgroundColor),
      position: s.position,
      capsuleClass: subbarCapsule ? subbarCapsule.className : null,
      capsuleBg: subbarCapsule ? cs(subbarCapsule).backgroundColor : null,
      capsuleRect: capRect,
      stripH: pane ? (getComputedStyle(pane).getPropertyValue('--mf-strip-h').trim() || null) : null } : null,
    chunkBtns, band,
    seats: { exitAskGapPx: gap('.canvas-diff-exit', '.ask-fab:not(.note-fab)'),
             acceptRejectGapPx: gap('.canvas-diff-accept-all', '.canvas-diff-reject-all') },
    askFab: ask ? { bg: cs(ask).backgroundColor, bgTransparent: alpha0(cs(ask).backgroundColor) } : null,
    entryGateOff: entry ? entry.classList.contains('gate-off') : null,
  };
})()`;

async function shot(page, name, cred, probe) {
  const file = join(OUT, name);
  await page.screenshot({ path: file });
  log('shot', name);
  return { image: name, ...cred, probe };
}

/** 阶段 1 特写（反馈批 r3 样张②③）：①顶部灵动岛胶囊 element 特写；
 *  ②底部按钮条 = chrome 圆钮 ∪ ask-fab ∪ mf-dots 的 union clip 特写（外扩 16px）。 */
async function closeups(page, name, theme, sink) {
  const capsule = page.locator('.canvas-tab-pane[data-diff-mode="1"] .nf-dv-subbar-capsule');
  if (await capsule.count()) {
    await capsule.screenshot({ path: join(OUT, `${name}-capsule-${theme}.png`) });
    sink.push({ image: `${name}-capsule-${theme}.png`, closeup: 'capsule' });
    log('shot', `${name}-capsule-${theme}.png`);
  }
  const box = await page.evaluate(() => {
    const sels = ['.canvas-diff-accept-all', '.canvas-diff-reject-all', '.canvas-diff-exit', '.ask-fab', '.mf-dots'];
    let l = Infinity, t = Infinity, r = -Infinity, b = -Infinity;
    for (const sel of sels) for (const el of document.querySelectorAll(sel)) {
      const x = el.getBoundingClientRect();
      if (x.width < 2 && x.height < 2) continue;
      l = Math.min(l, x.left); t = Math.min(t, x.top); r = Math.max(r, x.right); b = Math.max(b, x.bottom);
    }
    return (l < r && t < b) ? { x: l, y: t, w: r - l, h: b - t } : null;
  });
  if (box) {
    const pad = 16;
    const cx = Math.max(0, Math.floor(box.x - pad));
    const cy = Math.max(0, Math.floor(box.y - pad));
    const clip = {
      x: cx,
      y: cy,
      width: Math.min(page.viewportSize().width - cx, Math.ceil(box.w + pad * 2)),
      height: Math.min(page.viewportSize().height - cy, Math.ceil(box.h + pad * 2)),
    };
    await page.screenshot({ path: join(OUT, `${name}-band-${theme}.png`), clip });
    sink.push({ image: `${name}-band-${theme}.png`, closeup: 'band', clip });
    log('shot', `${name}-band-${theme}.png`);
  }
}

/** 手机层把「看板」页提到栈顶（app 自身开卡意图事件）。 */
async function showCanvasPage(page) {
  await page.evaluate(() => document.dispatchEvent(new CustomEvent('nf:canvas-open-intent')));
  await sleep(500);
  await page.waitForSelector('.mobile-page[data-page="canvas"]', { state: 'visible', timeout: 8000 })
    .catch(async () => { /* 桌面层无此页 —— 忽略 */ });
  await sleep(300);
}

async function bootPage(browser, { width, height, mobile, theme, base }) {
  const ctx = await browser.newContext({
    viewport: { width, height }, deviceScaleFactor: mobile ? 3 : 1,
    isMobile: mobile, hasTouch: mobile, colorScheme: theme,
  });
  await ctx.addInitScript(() => {
    localStorage.setItem('nebflow_locale', 'zh-CN'); localStorage.setItem('neblink_locale', 'zh-CN');
    const Orig = window.WebSocket;
    window.__nfFrames = { in: [], out: [] };
    function W(...a) { const ws = new Orig(...a); ws.addEventListener('message', (e) => { try { window.__nfFrames.in.push(JSON.parse(e.data)); } catch { /* */ } }); const s = ws.send.bind(ws); ws.send = (d) => { try { window.__nfFrames.out.push(JSON.parse(d)); } catch { /* */ } s(d); }; return ws; }
    W.prototype = Orig.prototype; W.CONNECTING = 0; W.OPEN = 1; W.CLOSING = 2; W.CLOSED = 3; window.WebSocket = W;
  });
  const page = await ctx.newPage();
  const errors = [];
  page.on('pageerror', (e) => errors.push(String(e.message || e).slice(0, 200)));
  page.on('console', (m) => { if (m.type() === 'error') errors.push('console: ' + m.text().slice(0, 160)); });
  const token = readFileSync(join(engine.home, 'auth.json'), 'utf8').trim().replace(/^"|"$/g, '');
  const t = await (await fetch(base + '/api/auth/console-ticket', { method: 'POST', headers: { authorization: `Bearer ${token}` } })).json();
  await page.goto(`${base}/?ticket=${encodeURIComponent(t.ticket)}`, { waitUntil: 'domcontentloaded' });
  await page.waitForSelector('#activity-bar', { state: 'attached', timeout: 30000 });
  await page.waitForFunction(() => document.readyState === 'complete');
  await sleep(1500);
  return { ctx, page, errors };
}

/** 打开工作区文件为画布页签并激活（真用户开卡路径）。 */
async function openFile(page, item) {
  await page.evaluate((it) => {
    window.dispatchEvent(new CustomEvent('workspace-open-item', {
      detail: { id: 'file:' + it.abs, itemType: it.type, title: it.title, content: it.content, absPath: it.abs, pinned: true, size: it.content.length },
    }));
  }, item);
  await sleep(400);
  await page.evaluate(async (it) => {
    const m = await import('/js/canvas.js');
    m.openCanvas(it.title);
    m.setActiveTab('file:' + it.abs);
  }, item);
  await showCanvasPage(page);
  await page.waitForSelector(`.canvas-tab-pane[data-tab-id="file:${item.abs}"]`, { state: 'attached', timeout: 8000 }).catch(() => {});
  await sleep(600);
}

/** 真·用户路径切画布页签：手机 = 点 `.mf-strip-chip`（环带点签即切）；
 *  桌面 = 点 `#deck-fab` 展开叠卡环 → 点 `.deck-card`（点击切换，环随收）。
 *  不走 import('/js/canvas.js') —— esbuild 把 /js/* 全量吞进 chunk，动态 import
 *  拿到的是**第二份模块实例**（盲Map），setActiveTab 对 app 状态零效果。 */
async function clickTab(page, tabId) {
  const esc = tabId.replace(/\\/g, '\\\\').replace(/"/g, '\\"');
  const mobile = await page.evaluate(() => document.body.classList.contains('mobile-layer'));
  if (mobile) {
    const chip = page.locator(`.mf-strip-chip[data-tab-id="${esc}"]`);
    await chip.click({ timeout: 8000, force: true }).catch((e) => log('chip click err', String(e).slice(0, 120)));
  } else {
    await page.locator('#deck-fab').click({ timeout: 8000 }).catch((e) => log('deck-fab click err', String(e).slice(0, 120)));
    await page.waitForSelector('.deck-card', { state: 'visible', timeout: 6000 }).catch(() => {});
    await sleep(400);
    const card = page.locator(`.deck-card[data-tab="${esc}"]`);
    await card.click({ timeout: 8000, force: true }).catch((e) => log('deck card click err', String(e).slice(0, 120)));
    await sleep(900);
  }
  await sleep(500);
}

async function main() {
  mock = await startMockLlm();
  engine = await startIsolated();
  const notesAbs = join(engine.ws, 'notes.md');
  const htmlAbs = join(engine.ws, 'page.html');
  const sid = 'ask-' + createHash('sha256').update(notesAbs).digest('hex').slice(0, 8);
  const manifest = { generatedAt: new Date().toISOString(), enginePid: engine.pid, enginePort: engine.port, images: [], notes: {} };
  const browser = await chromium.launch();

  const runLayer = async (name, { width, height, mobile }) => {
    log(`== ${name} ==`);
    const { ctx, page, errors } = await bootPage(browser, { width, height, mobile, theme: 'light', base: engine.base });
    const layerShots = [];

    // ── 对照面：同画布 markdown 查看器 + HTML 查看器（亮）────────────────
    await openFile(page, { abs: notesAbs, type: 'markdown', title: 'notes.md', content: NOTES_SEED });
    layerShots.push(await shot(page, `${name}-viewer-md-light.png`,
      await canvasCredential(page, 'file:'), await page.evaluate(DIFF_PROBE).catch((e) => ({ probeErr: String(e).slice(0, 120) }))));
    await openFile(page, { abs: htmlAbs, type: 'html', title: 'page.html', content: HTML_SEED });
    layerShots.push(await shot(page, `${name}-viewer-html-light.png`,
      await canvasCredential(page, 'file:'), null));

    // ── 真 ask_edit 回合 → askreview 页签（块尾幽灵行）────────────────────
    await openFile(page, { abs: notesAbs, type: 'markdown', title: 'notes.md', content: NOTES_SEED });
    await page.locator('.ask-fab').first().click({ timeout: 6000 }).catch((e) => log('ask-fab err', String(e).slice(0, 120)));
    await sleep(1200);
    const dockState = await page.evaluate(() => {
      const dock = document.querySelector('.ask-dock');
      const ta = document.querySelector('.ask-input textarea');
      return { dockOpen: !!dock && !dock.classList.contains('closed'), hasInput: !!ta, dockClass: dock ? dock.className : null };
    }).catch(() => null);
    log('ask dock state', JSON.stringify(dockState));
    const ta = page.locator('.ask-input textarea').first();
    await ta.click().catch((e) => log('ta click err', String(e).slice(0, 120)));
    await ta.fill('do ask edit now');
    await sleep(250);
    await ta.press('Enter').catch((e) => log('enter err', String(e).slice(0, 120)));
    await sleep(400);
    await page.locator('.ask-send').first().click({ timeout: 3000, force: true }).catch((e) => log('send err', String(e).slice(0, 120)));
    const reviewSel = `.canvas-tab-pane[data-tab-id="askreview:${sid}"]`;
    const appeared = await page.waitForSelector(reviewSel, { state: 'attached', timeout: 60_000 }).then(() => true).catch(() => false);
    // sid 兜底：引擎/sid 派生若与本地 sha256 口径不一致，按前缀从 DOM 取真签 id
    const realTabId = await page.evaluate(() => {
      const el = [...document.querySelectorAll('.canvas-tab-pane')].find((e) => String(e.dataset.tabId || '').startsWith('askreview:'));
      return el ? el.dataset.tabId : null;
    }).catch(() => null);
    log('askreview appeared', appeared, 'computed', 'askreview:' + sid, 'real', realTabId);
    const reviewTabId = appeared ? 'askreview:' + sid : realTabId;
    if (!appeared) {
      // 失败自检包：发送后的 dock/气泡态 + WS 帧尾（发送了吗？引擎答了吗？）
      const diag = await page.evaluate(() => {
        const dock = document.querySelector('.ask-dock');
        const bubbles = [...document.querySelectorAll('.ask-dock .bubble, .ask-dock [class*="bubble"]')].map((b) => (b.textContent || '').trim().slice(0, 80)).slice(-4);
        const inF = (window.__nfFrames.in || []).slice(-40).map((f) => JSON.stringify(f).slice(0, 160));
        const outF = (window.__nfFrames.out || []).slice(-10).map((f) => JSON.stringify(f).slice(0, 160));
        const tabIds = [...document.querySelectorAll('.canvas-tab-pane')].map((e) => e.dataset.tabId);
        return { dockClass: dock ? dock.className : null, bubbles, inTail: inF, outTail: outF, tabIds, inCount: (window.__nfFrames.in || []).length };
      }).catch((e) => ({ diagErr: String(e).slice(0, 160) }));
      log('ask diag', JSON.stringify(diag).slice(0, 600));
      try { writeFileSync(join(OUT, '_frames-tail.json'), JSON.stringify(diag, null, 1)); } catch { /* */ }
    }
    log('askreview appeared', appeared);
    // 人点签（canvas-tab-no-auto 批：自动帧开签为 background）
    await clickTab(page, reviewTabId);
    await showCanvasPage(page);
    await sleep(1400);
    layerShots.push(await shot(page, `${name}-askreview-light.png`,
      await canvasCredential(page, 'askreview:'), await page.evaluate(DIFF_PROBE).catch(() => null)));

    // 收起 ask 抽屉（真用户路径：ask 钮再点即收）——抽屉开着会遮 Diff 视角画面、
    // 且把底带右侧实心钮顶成收起 chevron，实心 Ask 钮就拍不到了。
    const collapseAsk = await page.evaluate(() => {
      const fab = document.querySelector('.ask-fab');
      if (fab) fab.click();
      const d = document.querySelector('.ask-dock');
      return d ? d.classList.contains('closed') : true;
    });
    log('ask dock collapsed', collapseAsk);
    if (!collapseAsk) await page.evaluate(() => { const d = document.querySelector('.ask-dock'); if (d) d.classList.add('closed'); });
    await sleep(600);

    // ── 真「Diff 视角」：入口 gate 亮 → 人点 → diff-mode 面 ────────────────
    await clickTab(page, 'file:' + notesAbs);
    await showCanvasPage(page);
    await page.waitForSelector('.canvas-diff-entry', { state: 'attached', timeout: 10000 });
    const gateLit = await page.waitForFunction(() => {
      const b = document.querySelector('.canvas-diff-entry');
      return b && !b.classList.contains('gate-off') && b.getClientRects().length > 0;
    }, null, { timeout: 20000 }).then(() => true).catch(() => false);
    if (!gateLit) {
      const gateDiag = await page.evaluate(async (abs) => {
        const ar = await import('/js/askEditReview.js');
        const cv = await import('/js/canvas.js');
        const tabs = (cv.docTabs ? cv.docTabs() : []).map((d) => ({ id: d.id, absPath: d.absPath, type: d.type, active: d.active }));
        const btn = document.querySelector('.canvas-diff-entry');
        const norm = (s) => String(s || '').replace(/\\/g, '/').toLowerCase();
        return {
          hasReviewLong: ar.hasReviewForPath ? ar.hasReviewForPath(abs) : null,
          hasReviewNorm: ar.hasReviewForPath ? ar.hasReviewForPath(norm(abs)) : null,
          tabs: tabs.slice(0, 8),
          btnClass: btn ? btn.className : null,
          mobileLayer: document.body.classList.contains('mobile-layer'),
        };
      }, notesAbs).catch((e) => ({ gateDiagErr: String(e).slice(0, 160) }));
      log('entry gate diag', JSON.stringify(gateDiag).slice(0, 700));
      try { writeFileSync(join(OUT, '_gate-diag.json'), JSON.stringify(gateDiag, null, 1)); } catch { /* */ }
    }
    if (!gateLit) throw new Error('entry gate did not light');
    await page.evaluate(() => document.querySelector('.canvas-diff-entry').click());
    await page.waitForSelector('.canvas-tab-pane[data-diff-mode="1"] .nf-dv-subbar', { state: 'attached', timeout: 20000 });
    await sleep(1200);
    layerShots.push(await shot(page, `${name}-difftab-light.png`,
      await canvasCredential(page, 'file:'), await page.evaluate(DIFF_PROBE)));
    await closeups(page, name, 'light', layerShots);

    // ── 暗色同三面 ────────────────────────────────────────────────────────
    await page.emulateMedia({ colorScheme: 'dark' });
    await sleep(800);
    layerShots.push(await shot(page, `${name}-viewer-md-dark.png`, await canvasCredential(page, 'file:'), null));
    await clickTab(page, reviewTabId);
    await showCanvasPage(page);
    await sleep(900);
    layerShots.push(await shot(page, `${name}-askreview-dark.png`, await canvasCredential(page, 'askreview:'), null));
    await clickTab(page, 'file:' + notesAbs);
    await showCanvasPage(page);
    await sleep(900);
    layerShots.push(await shot(page, `${name}-difftab-dark.png`, await canvasCredential(page, 'file:'), await page.evaluate(DIFF_PROBE)));
    await closeups(page, name, 'dark', layerShots);

    manifest.images.push(...layerShots);
    manifest.notes[name] = { pageErrors: errors.slice(0, 6) };
    await ctx.close();
  };

  try {
    await runLayer('mobile-375', { width: 375, height: 812, mobile: true });
    await runLayer('desk-1440', { width: 1440, height: 900, mobile: false });
  } finally {
    await browser.close();
  }
  writeFileSync(join(OUT, 'manifest.json'), JSON.stringify(manifest, null, 1) + '\n');
  log('manifest →', join(OUT, 'manifest.json'), `images=${manifest.images.length}`);
}

try {
  await main();
} finally {
  // 收尾（只动自己 spawn 的进程/目录）：SIGTERM → 验端口释放 → 删自建临时根
  if (engine) {
    try { engine.child.kill('SIGTERM'); } catch { /* */ }
    const dead = await (async () => { for (let i = 0; i < 20; i++) { if (await httpStatus(`http://127.0.0.1:${engine.port}` + '/api/health') === 0) return true; await sleep(500); } return false; })();
    log('engine pid', engine.pid, 'terminated, port freed:', dead);
    if (!dead) { try { engine.child.kill('SIGKILL'); } catch { /* */ } }
    try { rmSync(engine.root, { recursive: true, force: true }); } catch (e) { log('tmp root cleanup err', String(e).slice(0, 120)); }
  }
  if (mock) {
    try { mock.child.kill('SIGTERM'); } catch { /* */ }
    try { writeFileSync(join(OUT, '_mock-llm.log'), mock.log() || '(empty)'); } catch { /* */ }
  }
}
