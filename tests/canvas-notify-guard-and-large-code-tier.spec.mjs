#!/usr/bin/env node
// canvas-notify-guard-and-large-code-tier.spec.mjs
// Real isolated engine + real Monaco + real Canvas E2E verification for:
//   1. Problem 1: unicodeHighlighter banner suppression + invisible char highlight,
//      escape sentinel (hide + console audit + metadata-only republish + whitelist + disconnect).
//   2. Problem 2: Volume-based code tiering (<512KB desktop / <128KB mobile full,
//      above threshold -> lite mode, >8MiB -> largeTextViewer), desktop + mobile
//      benchmark (5k & 20k lines render ms & scroll FPS), one-click switch to full,
//      and lossless edit + Ctrl+S save pipeline.

import { chromium } from 'playwright-core';
import { spawn } from 'node:child_process';
import { createServer } from 'node:net';
import {
  existsSync, mkdirSync, mkdtempSync, readFileSync, realpathSync,
  rmSync, statSync, writeFileSync, readdirSync,
} from 'node:fs';
import { tmpdir } from 'node:os';
import path, { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { establishSession } from './helpers/session-rail.mjs';

const HERE = dirname(fileURLToPath(import.meta.url));
const REPO = resolve(HERE, '..');
const EVIDENCE_DIR = resolve(
  process.argv.includes('--evidence')
    ? process.argv[process.argv.indexOf('--evidence') + 1]
    : 'D:/stand/stand/.stand/tmp/task-canvas-notify-large-code-20261211/evidence'
);

const ISO_BASE = join(tmpdir(), 'stand-canvas-notify-tier', 'iso-runs');
const FORBIDDEN = new Set([6138, 6399, 13764, 8080, 8097, 3000, 5173]);

function resolveClasspath() {
  for (const base of [REPO, resolve(REPO, '../../..')]) {
    const scalaDir = join(base, 'target', 'scala-3.5.2');
    if (existsSync(scalaDir)) {
      const jar = readdirSync(scalaDir)
        .filter((f) => /^stand-assembly-.*\.jar$/.test(f))
        .map((f) => ({ p: join(scalaDir, f), t: statSync(join(scalaDir, f)).mtimeMs }))
        .sort((a, b) => b.t - a.t)[0]?.p;
      if (jar) return `${join(REPO, 'src', 'main', 'resources')}${path.delimiter}${jar}`;
    }
    const cpFile = join(base, 'target', 'iso-fullclasspath.txt');
    if (existsSync(cpFile)) {
      const raw = readFileSync(cpFile, 'utf8').trim().split('\n').pop();
      return `${join(REPO, 'src', 'main', 'resources')}${path.delimiter}${raw}`;
    }
  }
  throw new Error('missing target/iso-fullclasspath.txt and target/scala-3.5.2/stand-assembly-*.jar');
}

const CP = resolveClasspath();
const PROJECT = 'notify-tier-e2e';
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const log = (...a) => console.log('[tier-spec]', ...a);

const assertions = [];
function assert(name, ok, detail = '') {
  assertions.push({ name, ok, detail });
  console.log(`${ok ? 'PASS' : 'FAIL'}  ${name}${detail ? ' — ' + detail : ''}`);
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
  while (Date.now() < end) {
    if (await httpStatus(base + '/api/health') === 200) return true;
    await sleep(250);
  }
  return false;
}

function generateCodeSample(lines, withCjk = false) {
  const out = [];
  for (let i = 1; i <= lines; i++) {
    if (withCjk && i % 2 === 0) {
      out.push(`// 第 ${i} 行中文注释：用于测试 unicodeHighlight 与大文件渲染性能`);
    } else {
      out.push(`export function computeItem_${i}(x) { return (x + ${i}) * 2; }`);
    }
  }
  return out.join('\n') + '\n';
}

let mock = null;
let engine = null;

async function startMockLlm() {
  const port = await freePort();
  const child = spawn(process.execPath, [join(REPO, 'tests/fixtures/diff-ui-real-host/mock-llm.mjs'), String(port)], { stdio: ['pipe', 'pipe', 'pipe'] });
  await sleep(400);
  return { port, child };
}

async function startIsolated() {
  mkdirSync(ISO_BASE, { recursive: true });
  const root = mkdtempSync(join(ISO_BASE, 'nt-'));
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

  // Sample 1: Heavy CJK comments + zero-width space (\u200B)
  const cjkCode = [
    '// 中文注释测试文件：包含大量中文字符与零宽空格测试',
    ...Array.from({ length: 40 }, (_, i) => `// 中文说明第 ${i + 1} 段：验证 Monaco 不再弹出非 ASCII 警告条`),
    'const zwsp = "abc\u200Bdef"; // 零宽空格应保留高亮',
    'export const ok = true;',
  ].join('\n') + '\n';
  writeFileSync(join(ws, 'cjk-zwsp.js'), cjkCode, 'utf8');

  // Sample 2: 5k lines (~230KB)
  const code5k = generateCodeSample(5000, false);
  writeFileSync(join(ws, 'sample-5k.js'), code5k, 'utf8');

  // Sample 3: 20k lines (~950KB)
  const code20k = generateCodeSample(20000, false);
  writeFileSync(join(ws, 'sample-20k.js'), code20k, 'utf8');

  // Sample 4: >8MiB file for largeTextViewer regression check
  const lineBlock = 'const payload_item_long_line_for_large_text_stream_test = 1234567890;\n';
  const bigCount = Math.ceil((8.5 * 1024 * 1024) / lineBlock.length);
  writeFileSync(join(ws, 'huge-9mb.log'), lineBlock.repeat(bigCount), 'utf8');

  const projDir = join(home, 'projects', PROJECT);
  mkdirSync(projDir, { recursive: true });
  writeFileSync(join(projDir, 'project.json'), JSON.stringify({
    name: PROJECT,
    workspace: ws,
    agentFile: join(ws, 'cjk-zwsp.js'),
    createdAt: 1763600000000,
  }, null, 2) + '\n');

  const port = await freePort();
  const base = `http://127.0.0.1:${port}`;
  const env = {
    ...process.env,
    HOME: privateHome,
    USERPROFILE: privateHome,
    STAND_HOME: home,
    NEBFLOW_HOME: home,
    NEBFLOW_HOME_DIR: home,
    NEBFLOW_GATEWAY_PORT: String(port),
  };
  delete env.STAND_OPEN_BROWSER;
  delete env.NEBFLOW_OPEN_BROWSER;
  delete env.NEBFLOW_ALLOW_PROD_ENROLL;
  delete env.STAND_GATEWAY_PORT;

  const child = spawn('java', [
    '--add-opens', 'java.base/java.lang=ALL-UNNAMED',
    '-Dnebflow.webdist=dev',
    '-cp', CP,
    'nebflow.Main',
    '--home', home,
    '--port', String(port),
    '--no-browser',
    '--foreground',
    'start',
  ], { cwd: REPO, env, stdio: ['pipe', 'pipe', 'pipe'] });

  let bootLog = '';
  child.stdout?.on('data', (d) => { bootLog += d; });
  child.stderr?.on('data', (d) => { bootLog += d; });
  const ok = await waitHealth(base, 150_000);
  if (!ok) {
    try { child.kill('SIGKILL'); } catch { /* */ }
    throw new Error('isolated engine not ready: ' + bootLog.slice(-1200));
  }
  log('isolated ready', base, 'pid', child.pid);
  return { root: rootReal, home, ws, port, base, pid: child.pid, child, code5k, code20k, cjkCode };
}

async function bootPage(browser, { width, height, mobile, theme, base }) {
  const ctx = await browser.newContext({
    viewport: { width, height },
    isMobile: mobile,
    hasTouch: mobile,
    deviceScaleFactor: mobile ? 2 : 1,
    colorScheme: theme,
  });
  await ctx.addInitScript((thm) => {
    try { localStorage.setItem('nebflow_locale', 'zh-CN'); localStorage.setItem('neblink_locale', 'zh-CN'); } catch { /* */ }
    try { localStorage.setItem('nebflow-theme', thm); } catch { /* */ }
    try { localStorage.removeItem('nf-canvas-tabs'); } catch { /* */ }
  }, theme);
  const page = await ctx.newPage();
  const consoleWarns = [];
  page.on('console', (msg) => {
    if (msg.type() === 'warning' || msg.type() === 'log') {
      consoleWarns.push(msg.text());
    }
  });
  const token = JSON.parse(readFileSync(join(engine.home, 'auth.json'), 'utf8'));
  await establishSession(base, token, page, { waitUntil: 'load' });
  await page.waitForSelector('#activity-bar', { state: 'attached', timeout: 30000 });
  await page.waitForFunction(() => !!window.__canvasNotify && !!document.getElementById('canvas-notify-host'), null, { timeout: 30000 });
  await sleep(500);
  return { ctx, page, consoleWarns };
}

async function showCanvasPage(page) {
  await page.evaluate(() => document.dispatchEvent(new CustomEvent('nf:canvas-open-intent')));
  await sleep(300);
  await page.waitForSelector('.mobile-page[data-page="canvas"]', { state: 'visible', timeout: 5000 }).catch(() => {});
}

async function openTimedMonaco(page, { id, title, relPath, absPath, rootPath, content, forceFullMode, liteMode }) {
  const detail = {
    id,
    itemType: 'code',
    title,
    path: relPath,
    absPath,
    rootPath,
    content,
    size: Buffer.byteLength(content, 'utf8'),
    pinned: true,
    ...(forceFullMode ? { forceFullMode: true } : {}),
    ...(liteMode !== undefined ? { liteMode } : {}),
  };
  const renderMs = await page.evaluate(async (d) => {
    const t0 = performance.now();
    window.dispatchEvent(new CustomEvent('workspace-open-item', { detail: d }));
    document.dispatchEvent(new CustomEvent('nf:canvas-open-intent'));
    await new Promise((resolve, reject) => {
      const deadline = performance.now() + 25000;
      const tick = () => {
        const pane = document.querySelector(`.canvas-tab-pane[data-tab-id="${CSS.escape(d.id)}"]`);
        if (pane && pane._editorHandle && pane.querySelector('.monaco-editor .view-lines')) {
          requestAnimationFrame(() => resolve());
          return;
        }
        if (performance.now() > deadline) {
          reject(new Error('timeout waiting for monaco render: ' + d.id));
          return;
        }
        requestAnimationFrame(tick);
      };
      requestAnimationFrame(tick);
    });
    return Math.round(performance.now() - t0);
  }, detail);
  await sleep(250);
  return renderMs;
}

async function measureScrollFps(page, tabId) {
  return page.evaluate(async (id) => {
    const pane = document.querySelector(`.canvas-tab-pane[data-tab-id="${CSS.escape(id)}"]`);
    const ed = pane?._editorHandle?.editor;
    if (!ed) return { fps: 0, frames: 0, elapsedMs: 0 };
    const maxTop = Math.max(2000, ed.getScrollHeight() - 600);
    let frames = 0;
    const t0 = performance.now();
    await new Promise((resolve) => {
      const step = () => {
        frames++;
        const elapsed = performance.now() - t0;
        const progress = Math.min(1, elapsed / 900);
        ed.setScrollTop(Math.round(progress * maxTop));
        if (elapsed < 900) {
          requestAnimationFrame(step);
        } else {
          resolve();
        }
      };
      requestAnimationFrame(step);
    });
    const elapsedMs = performance.now() - t0;
    const fps = Math.round((frames * 1000) / elapsedMs);
    ed.setScrollTop(0);
    return { fps, frames, elapsedMs: Math.round(elapsedMs) };
  }, tabId);
}

async function main() {
  mkdirSync(EVIDENCE_DIR, { recursive: true });
  mock = await startMockLlm();
  engine = await startIsolated();

  const browser = await chromium.launch({ headless: true });
  const benchRows = [];

  try {
    // ═══════════════════════════════════════════════════════════════════════
    // PART A: Desktop (1440x900) — Problem 1 + Problem 2 (5k, 20k, >8MiB)
    // ═══════════════════════════════════════════════════════════════════════
    const desk = await bootPage(browser, { width: 1440, height: 900, mobile: false, theme: 'light', base: engine.base });
    const p = desk.page;

    // 1. Problem 1A: CJK + ZWSP file
    const cjkAbs = join(engine.ws, 'cjk-zwsp.js');
    await openTimedMonaco(p, {
      id: 'file:' + cjkAbs,
      title: 'cjk-zwsp.js',
      relPath: 'cjk-zwsp.js',
      absPath: cjkAbs,
      rootPath: engine.ws,
      content: engine.cjkCode,
    });
    await sleep(600);

    const p1a = await p.evaluate((tabId) => {
      const pane = document.querySelector(`.canvas-tab-pane[data-tab-id="${CSS.escape(tabId)}"]`);
      const ed = pane?._editorHandle?.editor;
      const banners = pane ? [...pane.querySelectorAll('.monaco-banner, .banner-widget, .notifications-toasts')] : [];
      const visibleBanners = banners.filter((el) => getComputedStyle(el).display !== 'none');
      // Verify Monaco option state via getOption
      const uhOpt = ed?.getOption ? ed.getRawOptions?.()?.unicodeHighlight : null;
      return {
        tier: pane?.dataset.codeTier,
        visibleBannerCount: visibleBanners.length,
        uhOpt,
        zwspLinePresent: Boolean(pane?.querySelector('.monaco-editor .view-lines')?.textContent?.includes('zwsp')),
      };
    }, 'file:' + cjkAbs);

    assert('P1A: CJK file triggers zero Monaco unicodeHighlight banners', p1a.visibleBannerCount === 0, JSON.stringify(p1a));
    assert(
      'P1A: unicodeHighlight disables nonBasicASCII/ambiguous and keeps invisibleCharacters',
      p1a.uhOpt && p1a.uhOpt.nonBasicASCII === false && p1a.uhOpt.ambiguousCharacters === false && p1a.uhOpt.invisibleCharacters === true,
      JSON.stringify(p1a.uhOpt)
    );
    await p.screenshot({ path: join(EVIDENCE_DIR, '01-desktop-cjk-no-banner.png') });

    // 2. Problem 1B: Escape Sentinel test
    const sentinelRes = await p.evaluate(() => {
      const pane = document.querySelector('.canvas-tab-pane.active');
      if (!pane) return { error: 'no active pane' };

      const SECRET = 'SECRET_DOC_CONTENT_DO_NOT_LEAK_XYZ123';

      // Inject 3 escaped nodes: Monaco banner, Monaco toast, 3rd-party viewer notice
      const monacoBanner = document.createElement('div');
      monacoBanner.className = 'monaco-banner';
      monacoBanner.textContent = 'Banner warning: ' + SECRET;
      pane.appendChild(monacoBanner);

      const monacoToast = document.createElement('div');
      monacoToast.className = 'notifications-toasts';
      monacoToast.textContent = 'Toast: ' + SECRET;
      pane.appendChild(monacoToast);

      const thirdNotice = document.createElement('div');
      thirdNotice.className = 'third-party-notice';
      thirdNotice.textContent = 'Third party: ' + SECRET;
      pane.appendChild(thirdNotice);

      // Inject whitelisted nodes that MUST NOT be hidden
      const wlProgress = document.createElement('div');
      wlProgress.className = 'nf-progress-pane';
      wlProgress.textContent = 'Loading...';
      pane.appendChild(wlProgress);

      const wlReader = document.createElement('div');
      wlReader.className = 'reader-chrome';
      wlReader.textContent = 'Reader status';
      pane.appendChild(wlReader);

      const wlCu = document.createElement('div');
      wlCu.className = 'live-banner-strip';
      wlCu.textContent = 'CU Watch active';
      pane.appendChild(wlCu);

      return new Promise((resolve) => {
        setTimeout(() => {
          const pills = [...document.querySelectorAll('#canvas-notify-host .cnx-pill:not(.cnx-inactive)')]
            .map((el) => ({ kind: el.dataset.cnxKind, text: el.textContent }));
          resolve({
            bannerHidden: getComputedStyle(monacoBanner).display === 'none' && monacoBanner.getAttribute('data-cnx-escaped') === '1',
            toastHidden: getComputedStyle(monacoToast).display === 'none' && monacoToast.getAttribute('data-cnx-escaped') === '1',
            thirdHidden: getComputedStyle(thirdNotice).display === 'none' && thirdNotice.getAttribute('data-cnx-escaped') === '1',
            wlProgressVisible: getComputedStyle(wlProgress).display !== 'none' && !wlProgress.hasAttribute('data-cnx-escaped'),
            wlReaderVisible: getComputedStyle(wlReader).display !== 'none' && !wlReader.hasAttribute('data-cnx-escaped'),
            wlCuVisible: getComputedStyle(wlCu).display !== 'none' && !wlCu.hasAttribute('data-cnx-escaped'),
            pills,
            leakedInPills: pills.some((x) => x.text.includes(SECRET)),
          });
        }, 120);
      });
    });

    const guardWarns = desk.consoleWarns.filter((w) => w.includes('[canvasNotify:escape-guard]'));
    assert('P1B: Escaped Monaco banner/toast & 3rd-party notice are hidden', sentinelRes.bannerHidden && sentinelRes.toastHidden && sentinelRes.thirdHidden, JSON.stringify(sentinelRes));
    assert('P1B: Whitelisted nodes (progressPane/readerChrome/cuWatch) are NOT intercepted', sentinelRes.wlProgressVisible && sentinelRes.wlReaderVisible && sentinelRes.wlCuVisible);
    assert('P1B: Host republishes metadata-only pills (ZERO document content leaked)', sentinelRes.pills.length >= 2 && !sentinelRes.leakedInPills, JSON.stringify(sentinelRes.pills));
    assert('P1B: Console audit recorded without leaking document content', guardWarns.length >= 3 && guardWarns.every((w) => !w.includes('SECRET_DOC_CONTENT')), `warns=${guardWarns.length}`);
    await p.screenshot({ path: join(EVIDENCE_DIR, '02-desktop-escape-sentinel.png') });

    // Clean up escape test pills before Problem 2
    await p.evaluate(() => {
      document.querySelectorAll('[data-cnx-escaped="1"], .nf-progress-pane, .reader-chrome, .live-banner-strip').forEach((n) => n.remove());
      window.__canvasNotify?.dismissKind('escape-guard-monaco-banner');
      window.__canvasNotify?.dismissKind('escape-guard-monaco-toast');
      window.__canvasNotify?.dismissKind('escape-guard-code-notice');
    });

    // 3. Problem 2 Desktop Benchmarks: 5k lines & 20k lines (Full vs Lite)
    const abs5k = join(engine.ws, 'sample-5k.js');
    const abs20k = join(engine.ws, 'sample-20k.js');

    // 5k Full (default on desktop since <512KB)
    const d5kFullMs = await openTimedMonaco(p, {
      id: 'file:' + abs5k, title: 'sample-5k.js', relPath: 'sample-5k.js', absPath: abs5k, rootPath: engine.ws, content: engine.code5k,
    });
    const d5kFullFps = await measureScrollFps(p, 'file:' + abs5k);
    const d5kTier = await p.evaluate((id) => document.querySelector(`.canvas-tab-pane[data-tab-id="${CSS.escape(id)}"]`)?.dataset.codeTier, 'file:' + abs5k);
    assert('P2 Desktop 5k (<512KB): defaults to full tier', d5kTier === 'full', `tier=${d5kTier}`);

    // 5k Lite (explicit liteMode test for comparison)
    const abs5kLite = join(engine.ws, 'sample-5k-lite.js');
    const d5kLiteMs = await openTimedMonaco(p, {
      id: 'file:' + abs5kLite, title: 'sample-5k-lite.js', relPath: 'sample-5k-lite.js', absPath: abs5kLite, rootPath: engine.ws, content: engine.code5k, liteMode: true,
    });
    const d5kLiteFps = await measureScrollFps(p, 'file:' + abs5kLite);
    benchRows.push({ viewport: 'Desktop 1440x900', sample: '5k lines (~230KB)', mode: 'Full (default)', renderMs: d5kFullMs, fps: d5kFullFps.fps });
    benchRows.push({ viewport: 'Desktop 1440x900', sample: '5k lines (~230KB)', mode: 'Lite', renderMs: d5kLiteMs, fps: d5kLiteFps.fps });

    // 20k Full (forced full for comparison)
    const abs20kFull = join(engine.ws, 'sample-20k-full.js');
    const d20kFullMs = await openTimedMonaco(p, {
      id: 'file:' + abs20kFull, title: 'sample-20k-full.js', relPath: 'sample-20k-full.js', absPath: abs20kFull, rootPath: engine.ws, content: engine.code20k, forceFullMode: true,
    });
    const d20kFullFps = await measureScrollFps(p, 'file:' + abs20kFull);

    // 20k Lite (default on desktop since ~950KB >= 512KB)
    const d20kLiteMs = await openTimedMonaco(p, {
      id: 'file:' + abs20k, title: 'sample-20k.js', relPath: 'sample-20k.js', absPath: abs20k, rootPath: engine.ws, content: engine.code20k,
    });
    const d20kLiteFps = await measureScrollFps(p, 'file:' + abs20k);
    benchRows.push({ viewport: 'Desktop 1440x900', sample: '20k lines (~950KB)', mode: 'Full (forced)', renderMs: d20kFullMs, fps: d20kFullFps.fps });
    benchRows.push({ viewport: 'Desktop 1440x900', sample: '20k lines (~950KB)', mode: 'Lite (default)', renderMs: d20kLiteMs, fps: d20kLiteFps.fps });

    const liteNoticeState = await p.evaluate((id) => {
      const pane = document.querySelector(`.canvas-tab-pane[data-tab-id="${CSS.escape(id)}"]`);
      const pill = document.querySelector('#canvas-notify-host .cnx-pill[data-cnx-kind="large-code-lite"]:not(.cnx-inactive)');
      const raw = pane?._editorHandle?.editor?.getRawOptions?.();
      return {
        tier: pane?.dataset.codeTier,
        isLite: pane?._editorHandle?.isLiteMode?.(),
        pillText: pill?.textContent || '',
        hasFullBtn: Boolean(pill?.querySelector('[data-nf-full-mode="1"]')),
        wordWrap: raw?.wordWrap,
        folding: raw?.folding,
        bracketColor: raw?.bracketPairColorization?.enabled,
      };
    }, 'file:' + abs20k);

    assert('P2 Desktop 20k (>=512KB): enters lite mode with top notice', liteNoticeState.tier === 'lite' && liteNoticeState.isLite && liteNoticeState.hasFullBtn && liteNoticeState.wordWrap === 'off' && liteNoticeState.folding === false && liteNoticeState.bracketColor === false, JSON.stringify(liteNoticeState));
    await p.screenshot({ path: join(EVIDENCE_DIR, '03-desktop-20k-lite-notice.png') });

    // Edit in lite mode, then click one-click switch to full mode, then Ctrl+S save!
    const editMarker = '// SAVED_FROM_LITE_TO_FULL_20261211';
    await p.evaluate(({ id, marker }) => {
      const pane = document.querySelector(`.canvas-tab-pane[data-tab-id="${CSS.escape(id)}"]`);
      const h = pane?._editorHandle;
      const cur = h.model.getValue();
      h.model.setValue(marker + '\n' + cur);
    }, { id: 'file:' + abs20k, marker: editMarker });
    await sleep(150);

    await p.locator('#canvas-notify-host .cnx-pill:not(.cnx-inactive)[data-cnx-kind="large-code-lite"] [data-nf-full-mode="1"]').click();
    await sleep(300);

    const afterSwitchState = await p.evaluate((id) => {
      const pane = document.querySelector(`.canvas-tab-pane[data-tab-id="${CSS.escape(id)}"]`);
      const h = pane?._editorHandle;
      const raw = h?.editor?.getRawOptions?.();
      const pill = document.querySelector('#canvas-notify-host .cnx-pill[data-cnx-kind="large-code-lite"]:not(.cnx-inactive)');
      return {
        tier: pane?.dataset.codeTier,
        isLite: h?.isLiteMode?.(),
        dirty: h?.getDirty?.(),
        hasMarker: h?.model?.getValue?.().startsWith('// SAVED_FROM_LITE_TO_FULL_20261211'),
        pillGone: !pill,
        wordWrap: raw?.wordWrap,
        folding: raw?.folding,
        bracketColor: raw?.bracketPairColorization?.enabled,
      };
    }, 'file:' + abs20k);

    assert('P2: One-click switch restores full mode & preserves dirty edit on same editor', afterSwitchState.tier === 'full' && !afterSwitchState.isLite && afterSwitchState.dirty && afterSwitchState.hasMarker && afterSwitchState.pillGone && afterSwitchState.wordWrap === 'on' && afterSwitchState.folding === true, JSON.stringify(afterSwitchState));

    // Trigger Ctrl+S save and verify disk file updated
    await p.evaluate((id) => {
      const pane = document.querySelector(`.canvas-tab-pane[data-tab-id="${CSS.escape(id)}"]`);
      return pane?._editorHandle?.save();
    }, 'file:' + abs20k);
    await sleep(500);
    const savedOnDisk = readFileSync(abs20k, 'utf8').startsWith(editMarker);
    assert('P2: Save pipeline writes edited large file cleanly to disk', savedOnDisk);
    await p.screenshot({ path: join(EVIDENCE_DIR, '04-desktop-20k-switched-full.png') });

    // >8MiB stream regression check
    const abs9mb = join(engine.ws, 'huge-9mb.log');
    await p.evaluate((abs) => {
      window.dispatchEvent(new CustomEvent('workspace-open-item', {
        detail: {
          id: 'file:' + abs,
          itemType: 'code',
          title: 'huge-9mb.log',
          path: 'huge-9mb.log',
          absPath: abs,
          content: '',
          size: 9 * 1024 * 1024,
          stream: { v: 1, kind: 'text' },
          pinned: true,
        },
      }));
    }, abs9mb);
    await sleep(1200);
    const streamState = await p.evaluate((id) => {
      const pane = document.querySelector(`.canvas-tab-pane[data-tab-id="${CSS.escape(id)}"]`);
      return {
        hasStreamClient: Boolean(pane?._streamClient),
        hasMonaco: Boolean(pane?.querySelector('.monaco-editor')),
        text: pane?.textContent?.slice(0, 120) || '',
      };
    }, 'file:' + abs9mb);
    assert('P2: >8MiB stream file routes to largeTextViewer (no Monaco)', streamState.hasStreamClient && !streamState.hasMonaco, JSON.stringify(streamState));

    await desk.ctx.close();

    // ═══════════════════════════════════════════════════════════════════════
    // PART B: Mobile (390x844) — Problem 2 Benchmarks (5k & 20k Full vs Lite)
    // ═══════════════════════════════════════════════════════════════════════
    const mob = await bootPage(browser, { width: 390, height: 844, mobile: true, theme: 'dark', base: engine.base });
    const mp = mob.page;

    // 5k Full (forced) on Mobile
    const abs5kMFull = join(engine.ws, 'sample-5k-mfull.js');
    const m5kFullMs = await openTimedMonaco(mp, {
      id: 'file:' + abs5kMFull, title: 'sample-5k-full.js', relPath: 'sample-5k-mfull.js', absPath: abs5kMFull, rootPath: engine.ws, content: engine.code5k, forceFullMode: true,
    });
    const m5kFullFps = await measureScrollFps(mp, 'file:' + abs5kMFull);

    // 5k Lite (default on mobile since ~230KB >= 128KB calibrated threshold!)
    const m5kLiteMs = await openTimedMonaco(mp, {
      id: 'file:' + abs5k, title: 'sample-5k.js', relPath: 'sample-5k.js', absPath: abs5k, rootPath: engine.ws, content: engine.code5k,
    });
    const m5kLiteFps = await measureScrollFps(mp, 'file:' + abs5k);
    const m5kTier = await mp.evaluate((id) => document.querySelector(`.canvas-tab-pane[data-tab-id="${CSS.escape(id)}"]`)?.dataset.codeTier, 'file:' + abs5k);
    assert('P2 Mobile 5k (~230KB >= 128KB): defaults to lite tier', m5kTier === 'lite', `tier=${m5kTier}`);

    benchRows.push({ viewport: 'Mobile 390x844', sample: '5k lines (~230KB)', mode: 'Full (forced)', renderMs: m5kFullMs, fps: m5kFullFps.fps });
    benchRows.push({ viewport: 'Mobile 390x844', sample: '5k lines (~230KB)', mode: 'Lite (default)', renderMs: m5kLiteMs, fps: m5kLiteFps.fps });
    await mp.screenshot({ path: join(EVIDENCE_DIR, '05-mobile-5k-lite-dark.png') });

    // 20k Full (forced) on Mobile
    const abs20kMFull = join(engine.ws, 'sample-20k-mfull.js');
    const m20kFullMs = await openTimedMonaco(mp, {
      id: 'file:' + abs20kMFull, title: 'sample-20k-full.js', relPath: 'sample-20k-mfull.js', absPath: abs20kMFull, rootPath: engine.ws, content: engine.code20k, forceFullMode: true,
    });
    const m20kFullFps = await measureScrollFps(mp, 'file:' + abs20kMFull);

    // 20k Lite (default) on Mobile
    const m20kLiteMs = await openTimedMonaco(mp, {
      id: 'file:' + abs20k, title: 'sample-20k.js', relPath: 'sample-20k.js', absPath: abs20k, rootPath: engine.ws, content: engine.code20k,
    });
    const m20kLiteFps = await measureScrollFps(mp, 'file:' + abs20k);
    benchRows.push({ viewport: 'Mobile 390x844', sample: '20k lines (~950KB)', mode: 'Full (forced)', renderMs: m20kFullMs, fps: m20kFullFps.fps });
    benchRows.push({ viewport: 'Mobile 390x844', sample: '20k lines (~950KB)', mode: 'Lite (default)', renderMs: m20kLiteMs, fps: m20kLiteFps.fps });
    await mp.screenshot({ path: join(EVIDENCE_DIR, '06-mobile-20k-lite-dark.png') });

    await mob.ctx.close();

    console.log('\n=== PERFORMANCE BENCHMARK TABLE ===');
    console.table(benchRows);
    writeFileSync(join(EVIDENCE_DIR, 'benchmark.json'), JSON.stringify({ benchRows, assertions }, null, 2) + '\n');

    const failed = assertions.filter((a) => !a.ok);
    if (failed.length > 0) {
      console.error(`\n[tier-spec] FAILED (${failed.length}/${assertions.length})`);
      process.exitCode = 1;
    } else {
      console.log(`\n[tier-spec] ALL PASS (${assertions.length}/${assertions.length})`);
    }
  } finally {
    await browser.close().catch(() => {});
    try { engine?.child?.kill('SIGKILL'); } catch { /* */ }
    try { mock?.child?.kill('SIGKILL'); } catch { /* */ }
    try { if (engine?.root) rmSync(engine.root, { recursive: true, force: true }); } catch { /* */ }
  }
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});
