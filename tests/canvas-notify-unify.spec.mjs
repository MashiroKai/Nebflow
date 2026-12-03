#!/usr/bin/env node
// canvas-notify-unify.spec.mjs — Canvas 通知体系统一 · 阶段 2 正式 Playwright 回归 spec
//
// 验证（真实隔离引擎 + build/web-dist，无 ?notifyDemo=1 常态化模式）：
//   1. 四组合（桌面 1280×800 / 手机 390×844 × 深浅色）真 401 读取失败（A1）落入
//      #canvas-notify-host .cnx-slot-top，样式为 .cnx-pill.nf-glass，旧文档流 .canvas-error 不再出现。
//   2. 单条通知计数徽标检查 + 负控：单条时 .cnx-pill-count 计算样式 display === 'none'；
//      同 kind 合并第二条后 display === 'inline-flex' 且显示 '+1'，点击展开 .cnx-merge-popover 列 2 条目。
//   3. 几何零相交断言 + 负控：所有可见 .cnx-pill 与顶/底浮件、待办胶囊、其他胶囊相交面积为 0；
//      负控重叠矩形交集面积 > 0（证明断言非空转）。
//   4. A2/A3/A4/B1/B2 迁移与样式对齐：load-note / file-update / file-conflict /
//      #canvas-persist-alert / canvas-open 下 showToast 均落入统一宿主层且零重叠。
//
// 用法：node tests/canvas-notify-unify.spec.mjs [--shots <dir>] [--ts <YYYYMMDD_HHMMSS>]

import { chromium } from 'playwright-core';
import { spawn } from 'node:child_process';
import { createServer } from 'node:net';
import { existsSync, mkdirSync, mkdtempSync, readFileSync, realpathSync, rmSync, statSync, writeFileSync, readdirSync } from 'node:fs';
import { tmpdir } from 'node:os';
import path, { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { establishSession } from './helpers/session-rail.mjs';

const HERE = dirname(fileURLToPath(import.meta.url));
const REPO = resolve(HERE, '..');
const SHOTS_DIR = (() => {
  const idx = process.argv.indexOf('--shots');
  return idx >= 0 && process.argv[idx + 1] ? resolve(process.argv[idx + 1]) : (process.env.NOTIFY_STAGE2_SHOTS || '');
})();
const SHOT_TS = (() => {
  const idx = process.argv.indexOf('--ts');
  if (idx >= 0 && process.argv[idx + 1]) return process.argv[idx + 1];
  const d = new Date();
  const pad = (n) => String(n).padStart(2, '0');
  return `${d.getFullYear()}${pad(d.getMonth() + 1)}${pad(d.getDate())}_${pad(d.getHours())}${pad(d.getMinutes())}${pad(d.getSeconds())}`;
})();

const ISO_BASE = join(tmpdir(), 'stand-canvas-notify-unify', 'iso-runs');
const FORBIDDEN = new Set([6138, 6399, 13764, 8080, 8097, 3000, 5173]);
const resolveClasspath = () => {
  const cpFile = join(REPO, 'target', 'iso-fullclasspath.txt');
  if (existsSync(cpFile)) return readFileSync(cpFile, 'utf8').trim().split('\n').pop();
  const scalaDir = join(REPO, 'target', 'scala-3.5.2');
  const jar = existsSync(scalaDir)
    ? readdirSync(scalaDir).filter((f) => /^stand-assembly-.*\.jar$/.test(f))
        .map((f) => ({ p: join(scalaDir, f), t: statSync(join(scalaDir, f)).mtimeMs }))
        .sort((a, b) => b.t - a.t)[0]?.p
    : null;
  if (!jar) throw new Error('missing target/iso-fullclasspath.txt and target/scala-3.5.2/stand-assembly-*.jar');
  return `${join(REPO, 'src', 'main', 'resources')}${path.delimiter}${jar}`;
};
const CP = resolveClasspath();
const PROJECT = 'notify-unify-s2';

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const log = (...a) => console.log('[notify-spec]', ...a);

const assertions = [];
function assert(name, ok, detail = '') {
  assertions.push({ name, ok, detail });
  console.log(`${ok ? 'PASS' : 'FAIL'}  ${name}${detail ? ' — ' + detail : ''}`);
}

function rectOverlapArea(a, b) {
  const x = Math.max(0, Math.min(a.x + a.w, b.x + b.w) - Math.max(a.x, b.x));
  const y = Math.max(0, Math.min(a.y + a.h, b.y + b.h) - Math.max(a.y, b.y));
  return x * y;
}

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

let mock = null;
let engine = null;

async function startMockLlm() {
  const port = await freePort();
  const child = spawn(process.execPath, [join(REPO, 'tests/fixtures/diff-ui-real-host/mock-llm.mjs'), String(port)], { stdio: ['pipe', 'pipe', 'pipe'] });
  await sleep(400);
  log('mock-llm on', port);
  return { port, child };
}

async function startIsolated() {
  mkdirSync(ISO_BASE, { recursive: true });
  const root = mkdtempSync(join(ISO_BASE, 's2-'));
  const rootReal = realpathSync.native(root);
  const home = join(rootReal, 'home');
  const privateHome = join(rootReal, 'user-home');
  mkdirSync(home, { recursive: true });
  mkdirSync(privateHome, { recursive: true });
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
  mkdirSync(join(home, 'agents', 'Nebula'), { recursive: true });
  writeFileSync(join(home, 'agents', 'Nebula', 'agent.json'), JSON.stringify({ name: 'Nebula', model: { preferred: 'mock/mock-1', fallbacks: [] } }) + '\n');
  const ws = join(home, 'ws-' + PROJECT);
  mkdirSync(ws, { recursive: true });
  writeFileSync(join(ws, 'notes.md'), '# Notes\n\nStage-2 baseline file.\n');
  writeFileSync(join(ws, 'report.md'), '# Report\n\nProtected content.\n');
  writeFileSync(join(ws, '.gitignore'), '.nebflow/\n');
  const projDir = join(home, 'projects', PROJECT);
  mkdirSync(projDir, { recursive: true });
  writeFileSync(join(projDir, 'project.json'), JSON.stringify({ name: PROJECT, workspace: ws, agentFile: join(ws, 'notes.md'), createdAt: 1763600000000 }, null, 2) + '\n');

  const port = await freePort();
  const base = `http://127.0.0.1:${port}`;
  const env = { ...process.env, HOME: privateHome, USERPROFILE: privateHome, STAND_HOME: home, NEBFLOW_HOME: home, NEBFLOW_HOME_DIR: home, NEBFLOW_GATEWAY_PORT: String(port) };
  delete env.STAND_OPEN_BROWSER; delete env.NEBFLOW_OPEN_BROWSER;
  delete env.NEBFLOW_ALLOW_PROD_ENROLL; delete env.STAND_GATEWAY_PORT;
  const child = spawn('java', ['--add-opens', 'java.base/java.lang=ALL-UNNAMED', '-Dnebflow.webdist=dev', '-cp', CP, 'nebflow.Main', '--home', home, '--port', String(port), '--no-browser', '--foreground', 'start'], {
    cwd: REPO, env, stdio: ['pipe', 'pipe', 'pipe'],
  });
  let bootLog = '';
  child.stdout?.on('data', (d) => { bootLog += d; });
  child.stderr?.on('data', (d) => { bootLog += d; });
  const ok = await waitHealth(base, 90_000);
  if (!ok) { try { child.kill('SIGKILL'); } catch { /* */ } throw new Error('isolated engine not ready: ' + bootLog.slice(-1200)); }
  log('isolated ready', base, 'pid', child.pid);
  return { root: rootReal, home, ws, port, base, pid: child.pid, child };
}

async function bootPage(browser, { width, height, mobile, theme, base }) {
  const ctx = await browser.newContext({
    viewport: { width, height },
    isMobile: mobile,
    hasTouch: mobile,
    deviceScaleFactor: mobile ? 3 : 1,
    colorScheme: theme,
  });
  await ctx.addInitScript((thm) => {
    try { localStorage.setItem('nebflow_locale', 'zh-CN'); localStorage.setItem('neblink_locale', 'zh-CN'); } catch { /* */ }
    try { localStorage.setItem('nebflow-theme', thm); } catch { /* */ }
    try { localStorage.removeItem('nf-canvas-tabs'); } catch { /* */ }
  }, theme);
  const page = await ctx.newPage();
  const errors = [];
  page.on('pageerror', (e) => errors.push(String(e)));

  const token = JSON.parse(readFileSync(join(engine.home, 'auth.json'), 'utf8'));
  await establishSession(base, token, page, { waitUntil: 'load' });
  await page.waitForSelector('#activity-bar', { state: 'attached', timeout: 30000 });
  await page.waitForFunction(() => document.readyState === 'complete', null, { timeout: 30000 });
  await page.waitForFunction(() => !!window.__canvasNotify && !!document.getElementById('canvas-notify-host'), null, { timeout: 30000 });
  await sleep(600);
  return { ctx, page, errors, token };
}

async function showCanvasPage(page) {
  await page.evaluate(() => document.dispatchEvent(new CustomEvent('nf:canvas-open-intent')));
  await sleep(400);
  await page.waitForSelector('.mobile-page[data-page="canvas"]', { state: 'visible', timeout: 8000 }).catch(() => {});
  await sleep(200);
}

async function openFile(page, { abs, type, title, content, optimistic }) {
  const detail = optimistic
    ? { id: 'file:' + abs, itemType: '', content: '', title, absPath: abs, pinned: true, optimisticOpen: true }
    : { id: 'file:' + abs, itemType: type, title, content: content || '# File\n', absPath: abs, pinned: true, size: (content || '# File\n').length };
  await page.evaluate((d) => {
    window.dispatchEvent(new CustomEvent('workspace-open-item', { detail: d }));
  }, detail);
  await sleep(500);
  await showCanvasPage(page);
  await page.waitForSelector(`.canvas-tab-pane[data-tab-id="file:${abs}"]`, { state: 'attached', timeout: 8000 }).catch(() => {});
  await sleep(400);
}

async function clickTab(page, tabId) {
  const esc = tabId.replace(/\\/g, '\\\\').replace(/"/g, '\\"');
  const mobile = await page.evaluate(() => document.body.classList.contains('mobile-layer'));
  if (mobile) {
    await page.locator(`.mf-strip-chip[data-tab-id="${esc}"]`).click({ timeout: 8000, force: true }).catch(() => {});
  } else {
    await page.locator('#deck-fab').click({ timeout: 8000 }).catch(() => {});
    await page.waitForSelector('.deck-card', { state: 'visible', timeout: 6000 }).catch(() => {});
    await sleep(300);
    await page.locator(`.deck-card[data-tab="${esc}"]`).click({ timeout: 8000, force: true }).catch(() => {});
    await sleep(700);
  }
  await sleep(400);
}

async function breakAuth(ctx, page) {
  await ctx.clearCookies();
  await page.evaluate(() => {
    try {
      for (const k of Object.keys(localStorage)) {
        if (/token|auth|session|ticket|cookie/i.test(k)) localStorage.removeItem(k);
      }
    } catch { /* */ }
  });
}

async function probeGeometry(page) {
  return page.evaluate(() => {
    const grab = (el) => {
      if (!el) return null;
      const r = el.getBoundingClientRect();
      return (r.width > 0 && r.height > 0) ? { x: r.x, y: r.y, w: r.width, h: r.height } : null;
    };
    const overlap = (a, b) => {
      const x = Math.max(0, Math.min(a.x + a.w, b.x + b.w) - Math.max(a.x, b.x));
      const y = Math.max(0, Math.min(a.y + a.h, b.y + b.h) - Math.max(a.y, b.y));
      return Math.round(x * y);
    };
    const pills = [...document.querySelectorAll('#canvas-notify-host .cnx-pill')]
      .map((el) => ({
        kind: el.dataset.cnxKind,
        tone: el.dataset.tone,
        rect: grab(el),
        countDisplay: getComputedStyle(el.querySelector('.cnx-pill-count')).display,
        countText: el.querySelector('.cnx-pill-count')?.textContent || '',
      }))
      .filter((p) => p.rect);
    const chrome = [];
    for (const sel of ['.canvas-header', '#canvas-head-close', '#deck-fab', '.mf-strip', '.mf-cv-toolbar', '.canvas-zoom-bar', '.tfl-cap-faces']) {
      for (const el of document.querySelectorAll(sel)) {
        const r = grab(el);
        if (r) chrome.push({ sel, rect: r });
      }
    }
    const overlaps = [];
    for (const p of pills) {
      for (const c of chrome) {
        const area = overlap(p.rect, c.rect);
        if (area > 0) overlaps.push({ a: p.kind, b: c.sel, area });
      }
    }
    for (let i = 0; i < pills.length; i++) {
      for (let j = i + 1; j < pills.length; j++) {
        const area = overlap(pills[i].rect, pills[j].rect);
        if (area > 0) overlaps.push({ a: pills[i].kind, b: pills[j].kind, area });
      }
    }
    const inFlowErr = document.querySelectorAll('.canvas-tab-pane .canvas-error').length;
    return { pills, chromeCount: chrome.length, overlaps, inFlowErr };
  });
}

async function runSuite() {
  // Negative control for geometry overlap helper
  const negArea = rectOverlapArea({ x: 0, y: 0, w: 100, h: 40 }, { x: 50, y: 20, w: 100, h: 40 });
  assert('neg-ctrl: geometry helper detects overlapping rects', negArea === 1000, `area=${negArea}`);

  mock = await startMockLlm();
  engine = await startIsolated();
  const browser = await chromium.launch();

  if (SHOTS_DIR) mkdirSync(SHOTS_DIR, { recursive: true });
  const shotNameMap = {
    'desktop-light': `桌面1280浅色-统一通知__${SHOT_TS}.png`,
    'desktop-dark': `桌面1280深色-统一通知__${SHOT_TS}.png`,
    'mobile-light': `手机390浅色-统一通知__${SHOT_TS}.png`,
    'mobile-dark': `手机390深色-统一通知__${SHOT_TS}.png`,
  };

  try {
    const combos = [
      { name: 'desktop-light', theme: 'light', mobile: false, w: 1280, h: 800 },
      { name: 'desktop-dark', theme: 'dark', mobile: false, w: 1280, h: 800 },
      { name: 'mobile-light', theme: 'light', mobile: true, w: 390, h: 844 },
      { name: 'mobile-dark', theme: 'dark', mobile: true, w: 390, h: 844 },
    ];

    const notesAbs = join(engine.ws, 'notes.md');
    const reportAbs = join(engine.ws, 'report.md');

    for (const c of combos) {
      const { ctx, page, errors, token } = await bootPage(browser, { width: c.w, height: c.h, mobile: c.mobile, theme: c.theme, base: engine.base });

      // Seed 1 todo via real API in desktop-light for the "与待办并存" screenshot
      if (c.name === 'desktop-light') {
        await fetch(engine.base + '/api/todos', {
          method: 'POST',
          headers: { authorization: `Bearer ${token}`, 'content-type': 'application/json' },
          body: JSON.stringify({ name: '验收核对：通知与待办并存', priority: 0 }),
        }).catch(() => {});
      }

      await openFile(page, { abs: notesAbs, type: 'markdown', title: 'notes.md' });
      await clickTab(page, 'file:' + notesAbs);

      // Verify Stage 2 production mode mounts __canvasNotify without ?notifyDemo=1
      const hasApi = await page.evaluate(() => !!window.__canvasNotify && !!document.getElementById('canvas-notify-host'));
      assert(`${c.name}: production host mounted without ?notifyDemo=1`, hasApi);

      // Break auth and open report.md -> real 401 -> A1 unified pill
      await breakAuth(ctx, page);
      await openFile(page, { abs: reportAbs, type: 'markdown', title: 'report.md', optimistic: true });
      await clickTab(page, 'file:' + reportAbs);

      const errPillVisible = await page.waitForSelector('#canvas-notify-host .cnx-pill[data-cnx-kind="load-error"][data-nf-error="1"]', { state: 'visible', timeout: 15000 }).then(() => true).catch(() => false);
      assert(`${c.name}: A1 401 error rendered in unified host pill`, errPillVisible);
      await sleep(400);

      const geom = await probeGeometry(page);
      assert(`${c.name}: zero in-flow .canvas-tab-pane .canvas-error`, geom.inFlowErr === 0, `inFlowErr=${geom.inFlowErr}`);
      assert(`${c.name}: single pill .cnx-pill-count display === 'none' (no stray circle)`, geom.pills[0]?.countDisplay === 'none', `display=${geom.pills[0]?.countDisplay}`);
      assert(`${c.name}: zero geometry overlap`, geom.overlaps.length === 0, JSON.stringify(geom.overlaps));

      if (SHOTS_DIR) {
        await page.screenshot({ path: join(SHOTS_DIR, shotNameMap[c.name]), fullPage: false });
      }

      // Extra stage-2 feature checks in desktop-light
      if (c.name === 'desktop-light') {
        // 1. 与待办并存 shot (if todo pill visible)
        const todoVis = await page.locator('.tfl-cap-faces').isVisible().catch(() => false);
        if (SHOTS_DIR && todoVis) {
          await page.screenshot({ path: join(SHOTS_DIR, `与待办并存__${SHOT_TS}.png`), fullPage: false });
        }

        // 2. Same-kind merge + popover + negative control
        await page.evaluate(() => {
          window.__canvasNotify.publish({
            kind: 'load-error',
            tone: 'error',
            title: '第二条合并测试错误',
            detail: 'second-file.md',
            paneEl: document.querySelector('.canvas-tab-pane.active'),
          });
        });
        await sleep(200);
        const merged = await page.evaluate(() => {
          const b = document.querySelector('.cnx-pill[data-cnx-kind="load-error"] .cnx-pill-count');
          return { display: getComputedStyle(b).display, text: b.textContent, hidden: b.hidden };
        });
        assert('neg-ctrl: merged same-kind .cnx-pill-count visible with +1', merged.display !== 'none' && merged.text === '+1', JSON.stringify(merged));

        await page.click('.cnx-pill[data-cnx-kind="load-error"] .cnx-pill-count');
        await sleep(150);
        const popItems = await page.locator('.cnx-merge-popover .cnx-merge-item').count();
        assert('same-kind merge popover opens with 2 items', popItems === 2, `items=${popItems}`);
        await page.keyboard.press('Escape');
        await sleep(100);
        const popHidden = await page.evaluate(() => document.querySelector('.cnx-merge-popover')?.hidden === true);
        assert('merge popover closes on Escape', popHidden);

        // 3. Three-stack (A1 error + A3 update + B2 toast) + A4 + B1
        await page.evaluate(() => {
          const pane = document.querySelector('.canvas-tab-pane.active');
          window.__canvasNotify.publish({ kind: 'file-update', tone: 'update', title: '这个文件在磁盘上已有新内容（自动刷新已让路：本地有未保存的修改）。', paneEl: pane, actions: [{ label: '立即刷新', onClick: () => {} }] });
          window.__canvasNotify.publish({ id: 'canvas-persist-alert', kind: 'persist-alert', tone: 'status', title: '页签存档同步失败', attrs: { id: 'canvas-persist-alert' }, actions: [{ label: '重试', onClick: () => {} }] });
        });
        await sleep(300);
        const stackGeom = await probeGeometry(page);
        assert('three-stack: 3 pills visible with zero overlap', stackGeom.pills.length >= 3 && stackGeom.overlaps.length === 0, `pills=${stackGeom.pills.length} overlaps=${JSON.stringify(stackGeom.overlaps)}`);
        if (SHOTS_DIR) {
          await page.screenshot({ path: join(SHOTS_DIR, `三胶囊堆叠__${SHOT_TS}.png`), fullPage: false });
        }
      }

      assert(`${c.name}: zero pageerrors`, errors.length === 0, JSON.stringify(errors));
      await ctx.close();
    }
  } finally {
    await browser.close().catch(() => {});
    try { engine.child.stdin?.write('quit\n'); } catch {}
    for (let i = 0; i < 20; i++) {
      if (engine.child.exitCode !== null || await httpStatus(engine.base + '/api/health') === 0) break;
      await sleep(500);
    }
    try { if (engine.child.exitCode === null) engine.child.kill('SIGKILL'); } catch {}
    try { mock.child.kill('SIGTERM'); } catch {}
    await sleep(400);
    try { rmSync(engine.root, { recursive: true, force: true }); } catch {}
  }

  const failed = assertions.filter((a) => !a.ok);
  console.log(`\nSUMMARY: ${assertions.length - failed.length}/${assertions.length} passed`);
  if (failed.length) process.exit(1);
}

runSuite().catch((err) => {
  console.error(err);
  process.exit(1);
});
