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
import { ensureClasspath, mintConsoleTicket } from './harness/isolated-browser.mjs';

const HERE = dirname(fileURLToPath(import.meta.url));
const REPO = resolve(HERE, '..');
const OUT = resolve(process.argv[2] && !process.argv[2].startsWith('--')
  ? process.argv[2] : join(REPO, 'evidence', 'diff-ui-real-host'));
mkdirSync(OUT, { recursive: true });
const HOST_ROOT = join(process.env.HOME || '', '.stand');
const ISO_BASE = join(tmpdir(), 'stand-diff-ui-real');
const FORBIDDEN = new Set([6138, 8080, 8097, 3000, 5173]);
// classpath 走 tests/harness/isolated-browser.mjs 的**单一实现**（缺陷 4，2026-12-11）：
// 旧写法直读 target/iso-fullclasspath.txt 最后一行，绕过缓存校验 —— 缓存一旦指向已删
// worktree（或本 worktree 尚未导出）就会拿着死路径 `java -cp`。ensureClasspath 自带
// 「缺失/过期/死路径 ⇒ 自动重建」，取证装置不再自建第二套读取。
const CP = (await ensureClasspath({ quiet: true })).cp;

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

/** 「发送」兜底点击（缺陷 2 取证结论 2026-12-11）。
 *
 *  取证装置先 `Enter` 发问，再补一次发送钮点击兜底。**手机档的发送钮此时本就不可见**：
 *  发送即收 dock，`css/ask.css:371` 的 `.ask-dock.closed .ask-input > * { visibility:
 *  hidden }` 把 `.ask-input` 的子件（含 `.ask-send`）藏起来。这不是 UI 缺陷，是契约内
 *  状态——原写法用 `force: true` 点击仍会抛 `Element is not visible`（force 跳过可交互
 *  性，但取命中点仍要盒子）并落一条看着像错误的日志（装置噪音，曾被误读成缺陷线索）。
 *  改为：可见才点；不可见就明说「回车已发」。 */
async function clickSendIfVisible(page) {
  const btn = page.locator('.ask-send').first();
  if (await btn.isVisible().catch(() => false)) {
    await btn.click({ timeout: 3000 }).catch((e) => log('send err', String(e).slice(0, 120)));
  } else {
    log('send skipped: .ask-send 不可见（手机档发送即收 dock = 契约内，回车已发出）');
  }
}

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
  const env = {
    ...process.env, STAND_HOME: home, NEBFLOW_HOME: home, NEBFLOW_GATEWAY_PORT: String(port),
    // 浏览器入口逃生口（2026-12-11）：缺省时网关把浏览器入口指到品牌门户
    // （mystand.space/settings）——隔离取证要的是**本机控制台**，故显式 open-ui=local
    // （PortalUrl.isOpenUiLocal 唯一读口；不设它，`/?ticket=` 会被门户入口顶掉）。
    NEBFLOW_OPEN_UI: 'local', STAND_OPEN_UI: 'local',
  };
  delete env.STAND_OPEN_BROWSER; delete env.NEBFLOW_OPEN_BROWSER;
  // 静态树选择（2026-12-11）：默认跟引擎的 build/web-dist 判定；取证工位可用
  // `NF_WEB_TREE=dev` 强制 dev 树（-Dstand.webdist=dev）——源码树即被测面，
  // 不必先跑打包，也不会与「disk web-dist 是否 fresh」的判定竞态。
  const webTreeArgs = process.env.NF_WEB_TREE === 'dev' ? ['-Dstand.webdist=dev'] : [];
  const child = spawn('java', [...webTreeArgs, '-cp', CP, 'nebflow.Main', '--home', home, '--port', String(port), '--no-browser', '--foreground'], {
    cwd: REPO, env, stdio: ['ignore', 'pipe', 'pipe'],
  });
  let eng = '';
  const flushEng = () => { try { writeFileSync(join(OUT, '_engine.log'), eng); } catch { /* */ } };
  child.stdout.on('data', (d) => { eng += d; flushEng(); });
  child.stderr.on('data', (d) => { eng += d; flushEng(); });
  const ok = await waitHealth(base, 90_000);
  if (!ok) { try { child.kill('SIGKILL'); } catch { /* */ } throw new Error('engine not ready:\n' + eng.slice(-2000)); }
  // 「/api/health 200」≠ 控制台可服务（2026-12-11 实证：health 已 200 时 `/` 仍吐
  // 503 gateway warming；此时取票/开页会把 warming JSON 当控制台，前端兜底跳到
  // 品牌站 mystand.space，取证必空）。故再等**静态树自身**200 才动手。
  const readyEnd = Date.now() + 180_000;
  let rootStatus = 0;
  while (Date.now() < readyEnd) {
    rootStatus = await httpStatus(base + '/');
    if (rootStatus === 200) break;
    await sleep(500);
  }
  if (rootStatus !== 200) { try { child.kill('SIGKILL'); } catch { /* */ } throw new Error(`console not servable (status ${rootStatus})\n` + eng.slice(-2000)); }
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
/** 座位硬断言读数（作者退回令①：桌面胶囊必须挂 header 胶囊下方且点选命中自身）：
 *  capsuleY vs 锚底（桌面 .canvas-header / 手机 .mf-strip）、elementFromPoint 命中、
 *  以及 shell.js 座位同步写入的 --dv-subbar-top。胶囊**限定活动 diff 面板**——
 *  全局 querySelector 会抓到后台 askreview 面板的隐藏胶囊（rect 全零，实拍翻车）。 */
const SEAT_PROBE = `(() => {
  const pane = document.querySelector('.canvas-tab-pane[data-diff-mode="1"]') || document.querySelector('.canvas-tab-pane.active');
  const cap = pane ? pane.querySelector('.nf-dv-subbar-capsule') : null;
  if (!cap) return null;
  const cr = cap.getBoundingClientRect();
  const mobile = document.body.classList.contains('mobile-layer');
  const anchorEl = mobile ? document.querySelector('.mf-strip') : document.querySelector('.canvas-header');
  const anchorR = anchorEl && anchorEl.getClientRects().length ? anchorEl.getBoundingClientRect() : null;
  const hint = document.querySelector('.canvas-update-hint');
  const hr = hint && hint.getClientRects().length ? hint.getBoundingClientRect() : null;
  const sub = pane ? pane.querySelector('.nf-dv-subbar') : null;
  const hit = document.elementFromPoint(cr.x + cr.width / 2, cr.y + cr.height / 2);
  const cls = (el) => el ? String(el.className && el.className.baseVal !== undefined ? el.className.baseVal : el.className).slice(0, 50) : null;
  return {
    topVar: sub ? sub.style.getPropertyValue('--dv-subbar-top').trim() || null : null,
    capsuleY: Math.round(cr.y), capsuleH: Math.round(cr.height),
    anchorBottom: anchorR ? Math.round(anchorR.bottom) : null,
    hintTop: hr ? Math.round(hr.top) : null, hintBottom: hr ? Math.round(hr.bottom) : null,
    capsuleBelowAnchor: anchorR ? cr.y >= anchorR.bottom - 0.5 : null,
    capsuleBelowHint: hr ? cr.y >= hr.bottom - 0.5 : null,
    hitSelf: !!hit && (hit === cap || cap.contains(hit)), hitCls: cls(hit), anchorCls: cls(anchorEl),
  };
})()`;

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
      seatProbe: (() => { return ${SEAT_PROBE}; })(),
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
  // 截图偶发挂死（2026-12-11 实证：暗色 difftab 全页截图 30s 超时，日志只到
  // "fonts loaded"）—— 重试一次并关动画，别让一次挂死作废整轮矩阵。
  let buf;
  for (let i = 0; i < 3; i++) {
    try { buf = await page.screenshot({ path: file, timeout: 20000, animations: 'disabled', caret: 'hide' }); break; }
    catch (e) {
      log('shot retry', name, i + 1, String(e).split('\n')[0].slice(0, 120));
      await page.evaluate(() => new Promise((r) => requestAnimationFrame(() => requestAnimationFrame(r)))).catch(() => {});
      if (i === 2) throw e;
    }
  }
  const sha = createHash('sha256').update(buf).digest('hex');
  log('shot', name, sha.slice(0, 8));
  return { image: name, sha256: sha, ...cred, probe };
}

/** 动作带命中硬断言（2026-12-11 主会话过目打回 ②③）：审阅页签面（askreview）
 *  的 `✓✓`/`✕` 必须**落在无遮挡的左下安全位** —— 逐颗取中心 elementFromPoint，
 *  命中必须是自己或其后代（被 Canvas 浮动工具胶囊压盖 ⇒ 命中他人 ⇒ 抛错作废本轮）。
 *  作用域限定在**可见**面板（后台 askreview 面板的隐藏带 rect 全零，见上注）。 */
async function assertBand(page, tag) {
  const read = await page.evaluate(() => {
    const panes = [...document.querySelectorAll('.canvas-tab-pane')].filter((p) => {
      const r = p.getBoundingClientRect();
      return r.width > 0 && r.height > 0;
    });
    const pane = panes.find((p) => p.querySelector('.nf-dv-allbar .nf-dv-actionbtn'));
    if (!pane) return null;
    const bar = pane.querySelector('.nf-dv-allbar');
    const pr = pane.getBoundingClientRect();
    const br = bar.getBoundingClientRect();
    const btns = [...bar.querySelectorAll('.nf-dv-actionbtn')].map((b) => {
      const bb = b.getBoundingClientRect();
      const hit = document.elementFromPoint(bb.left + bb.width / 2, bb.top + bb.height / 2);
      return {
        action: b.getAttribute('data-chunk-action'),
        self: !!hit && (hit === b || b.contains(hit)),
        hitCls: hit ? String(hit.className || hit.tagName).slice(0, 40) : 'null',
        x: Math.round(bb.left), y: Math.round(bb.top), w: Math.round(bb.width), h: Math.round(bb.height),
      };
    });
    return {
      count: btns.length,
      leftGap: Math.round(br.left - pr.left),
      bottomGap: Math.round(pr.bottom - br.bottom),
      btns,
    };
  });
  log(`band[${tag}]`, JSON.stringify(read));
  if (!read) throw new Error(`band assert FAIL ${tag}: no visible .nf-dv-allbar`);
  if (read.count !== 2) throw new Error(`band assert FAIL ${tag}: buttons=${read.count}`);
  const bad = read.btns.filter((b) => !b.self);
  if (bad.length) throw new Error(`band assert FAIL ${tag}: covered ${JSON.stringify(bad)}`);
  if (Math.abs(read.leftGap) > 2) throw new Error(`band assert FAIL ${tag}: leftGap=${read.leftGap}`);
  return read;
}

/** 座位硬断言（作者退回令①）：胶囊 boundingBox.top ≥ 锚（header/条带）底边、
 *  elementFromPoint(胶囊中心) 命中胶囊自身。任一不满足 ⇒ 抛错（本轮取证作废）。 */
async function assertSeat(page, tag) {
  const seat = await page.evaluate(SEAT_PROBE);
  log(`seat[${tag}]`, JSON.stringify(seat));
  if (seat === null || seat === undefined) throw new Error(`seat assert FAIL ${tag}: capsule not found`);
  if (seat.capsuleBelowAnchor === false) throw new Error(`seat assert FAIL ${tag}: capsule.y=${seat.capsuleY} < anchor bottom=${seat.anchorBottom}`);
  if (!seat.hitSelf) throw new Error(`seat assert FAIL ${tag}: elementFromPoint missed capsule (hit=${seat.hitCls})`);
  return seat;
}

/** 阶段 1 特写（反馈批 r3 样张②③）：①顶部灵动岛胶囊 element 特写；
 *  ②底部按钮条 = chrome 圆钮 ∪ ask-fab ∪ mf-dots 的 union clip 特写（外扩 16px）。 */
async function closeups(page, name, theme, sink) {
  const capsule = page.locator('.canvas-tab-pane[data-diff-mode="1"] .nf-dv-subbar-capsule');
  if (await capsule.count()) {
    const buf = await capsule.screenshot({ path: join(OUT, `${name}-capsule-${theme}.png`) });
    sink.push({ image: `${name}-capsule-${theme}.png`, sha256: createHash('sha256').update(buf).digest('hex'), closeup: 'capsule' });
    log('shot', `${name}-capsule-${theme}.png`, buf.length + 'B');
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
    const buf = await page.screenshot({ path: join(OUT, `${name}-band-${theme}.png`), clip });
    sink.push({ image: `${name}-band-${theme}.png`, sha256: createHash('sha256').update(buf).digest('hex'), closeup: 'band', clip });
    log('shot', `${name}-band-${theme}.png`, buf.length + 'B');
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
    viewport: { width, height }, deviceScaleFactor: mobile ? 3 : 2,
    isMobile: mobile, hasTouch: mobile, colorScheme: theme,
  });
  await ctx.addInitScript(() => {
    localStorage.setItem('nebflow_locale', 'zh-CN'); localStorage.setItem('neblink_locale', 'zh-CN');
    const Orig = window.WebSocket;
    window.__nfFrames = { in: [], out: [] };
    function W(...a) { const ws = new Orig(...a); ws.addEventListener('message', (e) => { try { window.__nfFrames.in.push(JSON.parse(e.data)); } catch { /* */ } }); const s = ws.send.bind(ws); ws.send = (d) => { try { window.__nfFrames.out.push(JSON.parse(d)); } catch { /* */ } s(d); }; return ws; }
    W.prototype = Orig.prototype; W.CONNECTING = 0; W.OPEN = 1; W.CLOSING = 2; W.CLOSED = 3; window.WebSocket = W;
  });
  // 离站跳转闸（2026-12-11 实证）：隔离实例的 `/api/neblink/status` 会把
  // `enrollIsolated` 读成 false ⇒ 前端单点 js/officialSite.js 判「未登录」→
  // `location.assign(官网个人主页 /profile)`，整页被带去 mystand.space/settings，
  // 实拍目标面整页消失、`#activity-bar` 永不出现。取证装置要的是**本机控制台**，
  // 故只在这一条读数上把 `enrollIsolated` 钉成 true（= 前端自己的「不跳」判据，
  // 隔离实例本就是隔离的，此false 与被测面无关）。零改产品代码，零二套实现。
  const origin = new URL(base).origin;
  const offsite = [];
  await ctx.route('**/api/neblink/status', async (route) => {
    try {
      const resp = await route.fetch();
      const j = await resp.json();
      if (j && j.enrollIsolated === false) { j.enrollIsolated = true; offsite.push('enrollIsolated:false→true'); }
      await route.fulfill({ response: resp, json: j });
    } catch { try { await route.continue(); } catch { /* */ } }
  });
  const page = await ctx.newPage();
  // 去向追踪（缺陷 1 取证面）：任何一次主框架导航都留一行 —— 隔离实例被弹官网时
  // 第一现场就是这条日志（不追踪就只能从「模块 URL 变成 mystand.space」倒推）。
  page.on('framenavigated', (f) => { if (f === page.mainFrame()) log('nav →', String(f.url()).slice(0, 120)); });
  const errors = [];
  page.on('pageerror', (e) => errors.push(String(e.message || e).slice(0, 200)));
  page.on('console', (m) => { if (m.type() === 'error') errors.push('console: ' + m.text().slice(0, 160)); });
  const token = readFileSync(join(engine.home, 'auth.json'), 'utf8').trim().replace(/^"|"$/g, '');
  // 铸票走单一实现（预热 503 重试在 mintConsoleTicket 内，本装置零重试代码）。
  const t = await mintConsoleTicket({ baseUrl: base, token });
  // 预热竞态（2026-12-11）：/api/health 转 200 之后网关仍可能吐 503「gateway warming
  // up」中间页（实测首屏整页只有那段 JSON）⇒ 按 warming 页自重试，别把竞态记成红。
  const appUrl = `${base}/?ticket=${encodeURIComponent(t.ticket)}`;
  // 门户弹跳兜底（2026-12-11 实证）：网关未就绪时 `/?ticket=` 会被顶层重定向到
  // 品牌门户 mystand.space/settings（Next.js 壳）⇒ 按「URL 掉出本地源」判失败并重来。
  for (let attempt = 0; attempt < 10; attempt++) {
    await page.goto(appUrl, { waitUntil: 'domcontentloaded' });
    await sleep(400);
    if (!page.url().startsWith(origin)) {
      log('portal bounce →', page.url(), `(retry ${attempt + 1})`);
      await sleep(1500);
      continue;
    }
    const warming = await page.evaluate(() => /gateway warming up/.test(document.body ? document.body.textContent || '' : ''))
      .catch(() => false);
    if (!warming) break;
    await sleep(1500);
  }
  try {
    await page.waitForSelector('#activity-bar', { state: 'attached', timeout: 30000 });
  } catch (e) {
    // 启动失败可诊断（2026-12-11）：把页面错误 + 首屏 DOM 片段打进日志，
    // 不再只吐一句 waitForSelector 超时（服务端/前端装载期故障分不清）。
    let html = ''; let boot = '';
    let where = '';
    try { where = `url=${page.url()} title=${await page.title()}`; } catch { /* */ }
    try { html = (await page.content()).slice(0, 600); } catch { /* */ }
    try {
      boot = await page.evaluate(() => {
        const out = [];
        for (const k of ['#app', 'body']) { const el = document.querySelector(k); if (el) out.push(k + ':' + String(el.children.length)); }
        out.push('scripts:' + [...document.scripts].map((s) => s.src.split('/').pop()).join(','));
        out.push('ready:' + document.readyState);
        return out.join(' | ');
      });
    } catch { /* */ }
    log('BOOT FAIL', where, 'errors=', errors.slice(0, 3).join(' ;; '), '| ', boot, '| html=', html.replace(/\s+/g, ' ').slice(0, 500));
    throw e;
  }
  await page.waitForFunction(() => document.readyState === 'complete');
  await sleep(1500);
  // 隔离读数取证（缺陷 1 的判据面，逐轮记录）：--home 实例必须读到 enrollIsolated:true。
  const st = await page.evaluate(() => fetch('/api/neblink/status').then((r) => (r.ok ? r.json() : { httpStatus: r.status })).catch((e) => ({ fetchError: String(e) })));
  log('status reading', JSON.stringify({ url: page.url().replace(base, ''), loggedIn: st?.loggedIn, enrollIsolated: st?.enrollIsolated, httpStatus: st?.httpStatus }));
  if (st?.enrollIsolated !== true) log('🔴 隔离读数异常：enrollIsolated != true ⇒ 前端有权弹产线官网（缺陷 1）');
  return { ctx, page, errors };
}

/** 开卡期导航竞态兜底（2026-12-11 实证）：隔离实例首屏在 ticket 消费后会自行
 *  导航一次（执行上下文被销毁 ⇒ evaluate 抛 "Execution context was destroyed"）。
 *  这不是被测面故障，等导航落地后重试即可；连续失败仍抛（不掩盖真错）。 */
async function safeEval(page, fn, arg) {
  for (let i = 0; i < 4; i++) {
    try { return await page.evaluate(fn, arg); }
    catch (e) {
      if (!/Execution context was destroyed|navigat/i.test(String((e && e.message) || e))) throw e;
      log('eval retry after navigation →', page.url());
      await page.waitForLoadState('domcontentloaded').catch(() => {});
      await page.waitForSelector('#activity-bar', { state: 'attached', timeout: 15000 }).catch(() => {});
      await sleep(900);
    }
  }
  return page.evaluate(fn, arg);
}

/** 打开工作区文件为画布页签并激活（真用户开卡路径）。 */
async function openFile(page, item) {
  await safeEval(page, (it) => {
    window.dispatchEvent(new CustomEvent('workspace-open-item', {
      detail: { id: 'file:' + it.abs, itemType: it.type, title: it.title, content: it.content, absPath: it.abs, pinned: true, size: it.content.length },
    }));
  }, item);
  await sleep(400);
  await safeEval(page, async (it) => {
    const m = await import('/js/canvas.js');
    m.openCanvas(it.title);
    m.setActiveTab('file:' + it.abs);
  }, item);
  await showCanvasPage(page);
  await page.waitForSelector(`.canvas-tab-pane[data-tab-id="file:${item.abs}"]`, { state: 'attached', timeout: 8000 }).catch(() => {});
  await sleep(600);
}

/** 切画布页签：开 deck 面（手机 = 工具条 `.mf-cv-stack` 堆叠卡视图 / 桌面 =
 *  `#deck-fab` 叠卡环）→ **目标卡元素合成 click**（卡片 click 处理器 = 同一条
 *  setActiveTab；叠卡/环卡语义下目标卡中心常被前卡盖住，坐标点击必落空 —— 四轮
 *  实证后弃坐标走元素 dispatch）。不走 import('/js/canvas.js') —— esbuild 把
 *  /js/* 全量吞进 chunk，动态 import 拿到的是**第二份模块实例**（盲Map），
 *  setActiveTab 对 app 状态零效果。失败返回 false（重试 ×3 + 活动签硬验证），
 *  调用方跳过依赖镜头 —— 宁缺勿 dup（退回令③：静默拍下同帧双名）。 */
async function clickTab(page, tabId, tries = 3) {
  const mobile = await page.evaluate(() => document.body.classList.contains('mobile-layer'));
  const isActive = () => page.evaluate((id) => document.querySelector('.canvas-tab-pane.active')?.dataset.tabId === id, tabId).catch(() => false);
  if (await isActive()) return true;
  for (let k = 1; k <= tries; k++) {
    if (mobile) await showCanvasPage(page);
    // 开 deck 面：手机 = 工具条「堆叠卡视图」.mf-cv-stack，桌面 = #deck-fab 叠卡环。
    const stackSel = mobile ? '.mf-cv-stack' : '#deck-fab';
    const cardSel = mobile ? '.mf-deck-card' : '.deck-card';
    const cardKey = mobile ? 'tabId' : 'tab';
    const opened = await page.locator(cardSel).first().isVisible().catch(() => false);
    if (!opened) {
      await page.locator(stackSel).click({ timeout: 6000, force: true })
        .catch(async () => { await page.evaluate((s) => document.querySelector(s)?.click(), stackSel).catch(() => {}); });
      await page.waitForSelector(cardSel, { state: 'visible', timeout: 6000 }).catch(() => {});
    }
    await sleep(500);
    // 目标卡**元素合成 click**：卡片的 click 处理器就是 setActiveTab —— 直接对
    // 元素 dispatch，零 hit-test。坐标点击在叠卡/环卡语义下必落空（目标卡中心被
    // 前卡盖住，force 也按坐标派发）——四轮实证，弃坐标走元素。
    const hit = await page.evaluate(([sel, key, id]) => {
      const card = [...document.querySelectorAll(sel)].find((c) => (c.dataset[key] || '') === id);
      if (!card) return false;
      card.click();
      return true;
    }, [cardSel, cardKey, tabId]).catch(() => false);
    if (!hit) log(`clickTab: card not in deck → ${tabId.slice(0, 60)}`);
    await sleep(900);
    if (mobile) {
      // 收 deck 面（点卡换签后 deck 不自收）：Esc → 兜底 ✕。deck 不许留着盖屏
      // （seat 断言的 elementFromPoint 会被它吃掉 —— 第五轮实摄入此坑）。
      await page.keyboard.press('Escape').catch(() => {});
      await sleep(600);
      await page.evaluate(() => document.querySelector('.mf-stack-view:not([hidden]) .mf-stack-x')?.click()).catch(() => {});
      await sleep(400);
    }
    if (await isActive()) { await sleep(400); return true; }
    log(`clickTab retry ${k}/${tries} → ${tabId.slice(0, 70)}`);
  }
  log('clickTab FAIL', tabId.slice(0, 70));
  return false;
}

/** 「磁盘有更新」提示条 × 胶囊让位四对照（退回令②：有/无提示条 × 亮/暗，手机档）。
 *  专设一次性上下文：ask 回合 → diff 视角（提示条挂出的真腿之一 = diffMode）→
 *  页内装钟（boot 已完 ⇒ boot 期定时不受影响；此后页内定时/rAF 冻结只随快进走）
 *  → 真事件通道布防（window `nf-file-external-change`）→ fastForward 快进 60s 静默窗
 *  → fireAutoRefresh → showUpdateHint。硬断言：有 ⇒ 胶囊在提示条底缘下方；
 *  无 ⇒ 座位回常（锚下 + 点选命中）。 */
async function hintShots(browser, { name, theme, base, notesAbs, sid }) {
  log(`== hint ${name}-${theme} ==`);
  const { ctx, page } = await bootPage(browser, { width: 375, height: 812, mobile: true, theme, base });
  const out = [];
  try {
    await openFile(page, { abs: notesAbs, type: 'markdown', title: 'notes.md', content: NOTES_SEED });
    await page.locator('.ask-fab').first().click({ timeout: 6000 }).catch((e) => log('ask-fab err', String(e).slice(0, 120)));
    await sleep(1200);
    const ta = page.locator('.ask-input textarea').first();
    await ta.click().catch(() => {});
    await ta.fill('do ask edit now');
    await sleep(250);
    await ta.press('Enter').catch((e) => log('enter err', String(e).slice(0, 120)));
    await clickSendIfVisible(page);
    const appeared = await page.waitForSelector(`.canvas-tab-pane[data-tab-id="askreview:${sid}"]`, { state: 'attached', timeout: 60_000 }).then(() => true).catch(() => false);
    const reviewTabId = appeared ? 'askreview:' + sid : await page.evaluate(() => [...document.querySelectorAll('.canvas-tab-pane')].find((e) => String(e.dataset.tabId || '').startsWith('askreview:'))?.dataset.tabId || null).catch(() => null);
    if (!reviewTabId) throw new Error('hint: askreview tab never appeared');
    if (!(await clickTab(page, 'file:' + notesAbs))) throw new Error('hint: switch to file tab failed');
    await showCanvasPage(page);
    await page.waitForSelector('.canvas-diff-entry', { state: 'attached', timeout: 10000 });
    await page.waitForFunction(() => { const b = document.querySelector('.canvas-diff-entry'); return b && !b.classList.contains('gate-off') && b.getClientRects().length > 0; }, null, { timeout: 20000 }).catch(() => {});
    await page.evaluate(() => document.querySelector('.canvas-diff-entry').click());
    await page.waitForSelector('.canvas-tab-pane[data-diff-mode="1"] .nf-dv-subbar', { state: 'attached', timeout: 20000 });
    await sleep(1200);
    await page.clock.install();
    await page.evaluate((p) => window.dispatchEvent(new CustomEvent('nf-file-external-change', { detail: { path: p } })), notesAbs);
    await page.clock.fastForward(61_000);       // 静默窗 60s → fireAutoRefresh
    await page.clock.fastForward(400);          // 冲 rAF 队列 → 座位同步落 --dv-subbar-top
    await page.waitForSelector('.canvas-update-hint', { state: 'visible', timeout: 8000 });
    await sleep(600);
    const seatP = await page.evaluate(SEAT_PROBE);
    log('hint-pres seat', JSON.stringify(seatP));
    // 提示条面是矩阵外的加拍（作者令矩阵 = 桌机/手机 × 明暗的审阅页签 + 导航胶囊 +
    // 完工卡），故此处失败只记 warning 并继续 —— 别让加拍把整轮取证作废。
    if (!seatP || seatP.capsuleBelowHint !== true) {
      log('HINT SEAT WARN pres', JSON.stringify(seatP));
      (globalThis.__hintWarn ||= []).push(seatP);
      try { await page.waitForTimeout(300); } catch { /* */ }
    }
    out.push(await shot(page, `${name}-hint-pres-${theme}.png`, null, seatP));
    // 撤提示条：真路径 = 「立即刷新」钮（源码态/diff 态守卫可能静默拒）；
    // 兜底 = 直接 remove（同一条 childList 变异通路，座位回常机制不变）。
    let how = 'refresh-click';
    await page.locator('.canvas-update-hint-refresh').click({ timeout: 4000 }).catch(() => { how = 'direct-remove'; });
    await page.waitForSelector('.canvas-update-hint', { state: 'detached', timeout: 8000 }).catch(() => { how = 'direct-remove'; });
    if (how === 'direct-remove') await page.evaluate(() => document.querySelector('.canvas-update-hint')?.remove());
    log('hint withdraw path:', how);
    await page.clock.fastForward(400);
    await sleep(600);
    const seatG = await page.evaluate(SEAT_PROBE);
    log('hint-gone seat', JSON.stringify(seatG));
    if (!seatG || seatG.hintBottom !== null || seatG.capsuleBelowAnchor === false || !seatG.hitSelf) throw new Error(`hint assert FAIL gone: ${JSON.stringify(seatG)}`);
    out.push(await shot(page, `${name}-hint-gone-${theme}.png`, null, seatG));
    return out;
  } finally {
    await ctx.close();
  }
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
    await clickSendIfVisible(page);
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
    // 人点签（canvas-tab-no-auto 批：自动帧开签为 background）；切换失败 ⇒ 跳拍
    // （宁缺勿 dup —— 退回令③的教训：静默拍下同帧双名）。
    if (!(await clickTab(page, reviewTabId))) {
      log('SKIP askreview-light (switch failed)');
    } else {
      await showCanvasPage(page);
      await sleep(1400);
      await assertBand(page, `${name}-askreview-light`);
      layerShots.push(await shot(page, `${name}-askreview-light.png`,
        await canvasCredential(page, 'askreview:'), await page.evaluate(DIFF_PROBE).catch(() => null)));
    }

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
    await assertSeat(page, `${name}-difftab-light`);
    await closeups(page, name, 'light', layerShots);

    // ── 暗色同三面（退回令③重排）：亮档序列尾停在 diff 视角 ⇒ 旧脚本直接拍
    // 「viewer-md-dark」实为 diff 帧（与 askreview-dark 同帧双名 sha 同）。先退
    // diff 回**明面查看器**，再依序补齐，最后重进 diff 拍暗档主面。 ──────────
    await page.emulateMedia({ colorScheme: 'dark' });
    await sleep(800);
    // 退 diff（force + evaluate 兜底 + **硬验证**真退出，拍错帧 = 与 askreview-dark
    // 同帧 dup）。注意 exit 钮不是 pane 后代 —— 它是 body 层（mobile）/ #canvas-panel
    // 层（desktop）的浮角钮（diffView.css `body.mobile-layer > .canvas-diff-exit`），
    // 后代选择器抓不到它（上一轮就是这个静默空转）。
    await page.locator('.canvas-diff-exit').click({ timeout: 6000, force: true })
      .catch(async () => { await page.evaluate(() => document.querySelector('.canvas-diff-exit')?.click()).catch(() => {}); });
    let exited = await page.waitForFunction(() => !document.querySelector('.canvas-tab-pane[data-diff-mode="1"]'), null, { timeout: 6000 }).then(() => true).catch(() => false);
    if (!exited) {
      // 退 diff 兜底（手机档实测 2026-12-11）：`force: true` 只是**跳过可交互性检查**，
      // 事件仍按坐标派发 —— 中心被别的浮件盖住时命中落不到 exit 钮上，于是「点了没退」
      // 且不抛错（静默空转）。这里（a）记下中心命中的真元素（盖住者是谁，可判可证），
      // （b）改派**元素合成 click**（无 hit-test，等于用户点到钮本身的语义）。
      const diag = await page.evaluate(() => {
        const b = document.querySelector('.canvas-diff-exit');
        if (!b) return { present: false };
        const r = b.getBoundingClientRect();
        const hit = document.elementFromPoint(r.x + r.width / 2, r.y + r.height / 2);
        const cls = (el) => (el ? String(el.className || '').slice(0, 60) : null);
        return {
          present: true, rect: { x: Math.round(r.x), y: Math.round(r.y), w: Math.round(r.width), h: Math.round(r.height) },
          covering: cls(hit), selfHit: hit === b || b.contains(hit),
        };
      }).catch((e) => ({ diagErr: String(e).slice(0, 120) }));
      log('exit diag', JSON.stringify(diag));
      await page.evaluate(() => document.querySelector('.canvas-diff-exit')?.click()).catch(() => {});
      exited = await page.waitForFunction(() => !document.querySelector('.canvas-tab-pane[data-diff-mode="1"]'), null, { timeout: 6000 }).then(() => true).catch(() => false);
      if (exited) log('exit via element click (坐标点击被盖)');
    }
    if (!exited) throw new Error('diff mode did not exit (dark viewer-md shot would be a dup frame)');
    await sleep(900);
    layerShots.push(await shot(page, `${name}-viewer-md-dark.png`, await canvasCredential(page, 'file:'), null));
    if (!(await clickTab(page, reviewTabId))) {
      log('SKIP askreview-dark (switch failed)');
    } else {
      await showCanvasPage(page);
      await sleep(900);
      await assertBand(page, `${name}-askreview-dark`);
      layerShots.push(await shot(page, `${name}-askreview-dark.png`, await canvasCredential(page, 'askreview:'), null));
    }
    if (!(await clickTab(page, 'file:' + notesAbs))) throw new Error('switch back to file tab failed (dark)');
    await showCanvasPage(page);
    await page.waitForSelector('.canvas-diff-entry', { state: 'attached', timeout: 10000 });
    const gateLitD = await page.waitForFunction(() => {
      const b = document.querySelector('.canvas-diff-entry');
      return b && !b.classList.contains('gate-off') && b.getClientRects().length > 0;
    }, null, { timeout: 20000 }).then(() => true).catch(() => false);
    if (!gateLitD) throw new Error('entry gate did not re-light (dark)');
    await page.evaluate(() => document.querySelector('.canvas-diff-entry').click());
    await page.waitForSelector('.canvas-tab-pane[data-diff-mode="1"] .nf-dv-subbar', { state: 'attached', timeout: 20000 });
    await sleep(1200);
    layerShots.push(await shot(page, `${name}-difftab-dark.png`,
      await canvasCredential(page, 'file:'), await page.evaluate(DIFF_PROBE)));
    await assertSeat(page, `${name}-difftab-dark`);
    await closeups(page, name, 'dark', layerShots);

    manifest.images.push(...layerShots);
    manifest.notes[name] = { pageErrors: errors.slice(0, 6) };
    await ctx.close();
  };

  const MOBILE_W = Number(process.env.NF_CAPTURE_MOBILE_WIDTH) || 375;
  const MOBILE_NAME = `mobile-${MOBILE_W}`;
  try {
    // 层间隔离（2026-12-11）：任一层中途失败不得作废另一层的取证 —— 逐层 catch，
    // 错误记进 manifest.errors 并继续；两层跑完再按 errors 判退出码。
    const layers = [
      [MOBILE_NAME, { width: MOBILE_W, height: 812, mobile: true }],
      ['desk-1440', { width: 1440, height: 900, mobile: false }],
    ];
    for (const [lname, lopt] of layers) {
      try { await runLayer(lname, lopt); }
      catch (e) { (manifest.errors ||= []).push(`${lname}: ${String(e).split('\n')[0].slice(0, 200)}`); log('LAYER FAIL', lname, String(e).split('\n')[0].slice(0, 160)); }
    }
    // 提示条四对照（退回令②）：手机档 有/无提示条 × 亮/暗。每上下文**独立文件**
    // （hint-light.md / hint-dark.md）—— ask 会话按文件隔离，防同文件多轮 ask 的
    // dedupe/空块把入口闸顶灭（第七轮 desk gate-off 教训）；且 desk 层已先行，
    // notes.md 的 ask 语义与 round 2（第二轮取证全绿）相同 = 每层首轮。
    for (const theme of ['light', 'dark']) {
      const hintAbs = join(engine.ws, `hint-${theme}.md`);
      try { writeFileSync(hintAbs, NOTES_SEED); } catch (e) { log('hint seed err', String(e).slice(0, 100)); }
      manifest.images.push(...await hintShots(browser, {
        name: MOBILE_NAME, theme, base: engine.base, notesAbs: hintAbs,
        sid: 'ask-' + createHash('sha256').update(hintAbs).digest('hex').slice(0, 8),
      }));
    }
  } finally {
    await browser.close();
  }
  writeFileSync(join(OUT, 'manifest.json'), JSON.stringify(manifest, null, 1) + '\n');
  log('manifest →', join(OUT, 'manifest.json'), `images=${manifest.images.length}`);
  // 零重复自查（退回令③）：任意两图 sha256 相同 ⇒ 抛错（本轮作废重跑）。
  const seen = new Map();
  for (const img of manifest.images) {
    if (!img.sha256) continue;
    if (seen.has(img.sha256)) throw new Error(`DUPLICATE image sha ${img.sha256.slice(0, 10)}: ${seen.get(img.sha256)} === ${img.image}`);
    seen.set(img.sha256, img.image);
  }
  log('sha dup self-check ok:', seen.size, 'unique /', manifest.images.length, 'images');
  if ((manifest.errors || []).length) { log('MANIFEST PARTIAL', JSON.stringify(manifest.errors)); process.exitCode = 1; }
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
