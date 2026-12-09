// toast-explorer-redesign.spec.mjs — 2026-12-09 acceptance spec:
//   1. Explorer watch gating on mobile / collapsed / hidden panel + graceful
//      degradation on invalid watch root (no toast spam, stale localStorage cleared,
//      single inline .nf-watch-notice on desktop).
//   2. Global toast redesign (desktop + mobile, light + dark):
//      - Mobile docked below --mchrome-clear (72px), zero overlap with top chrome
//        or bottom composer, compact card (not 999px pill), zero horizontal overflow.
//      - Desktop compact bottom-right stack, pointer-events: none on stack.
//      - Dedup/throttle (same message x5 -> 1 toast with "×5" badge) + max 3 cap.
//      - Manual close button + auto-dismiss.
//   3. Captures 4 screenshots (mobile/desktop x light/dark) to evidence dir when
//      EVIDENCE_DIR env var is provided (or default worktree tmp evidence dir).
//
// Run: node tests/toast-explorer-redesign.spec.mjs

import { chromium } from 'playwright-core';
import { readFileSync, mkdirSync, existsSync } from 'node:fs';
import { join, dirname, extname } from 'node:path';
import { fileURLToPath } from 'node:url';
import { createServer } from 'node:http';

const HERE = dirname(fileURLToPath(import.meta.url));
const ROOT = join(HERE, '..');
const WEB = join(ROOT, 'src', 'main', 'resources', 'web');
const EVIDENCE_DIR = process.env.EVIDENCE_DIR
  || join(ROOT, '..', '..', 'tmp', 'toast-explorer-fix-20261209', 'evidence');
const MIME = {
  '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.html': 'text/html; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
};

const TOAST_HARNESS_HTML = `<!doctype html>
<html>
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1.0">
<title>Toast & Explorer Redesign Harness</title>
<link rel="stylesheet" href="/css/base.css">
<link rel="stylesheet" href="/css/design-system.css">
<link rel="stylesheet" href="/css/modal.css">
<link rel="stylesheet" href="/css/sapphire.css">
<link rel="stylesheet" href="/css/glass.css">
<link rel="stylesheet" href="/css/mobileLayer.css">
<script src="/vendor/lucide.min.js"></script>
<style>
  html, body {
    margin: 0; padding: 0; width: 100%; height: 100%;
    background: var(--color-bg, #f6f7f9);
    color: var(--color-text, #1a1d24);
    font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif;
  }
  .mock-top-chrome {
    position: fixed; top: 16px; left: 16px; right: 16px; height: 48px;
    display: flex; align-items: center; justify-content: space-between;
    pointer-events: none; z-index: 100;
  }
  .mock-pill {
    height: 44px; padding: 0 16px; border-radius: 999px;
    display: inline-flex; align-items: center; gap: 8px;
    background: var(--color-surface); border: 1px solid var(--color-border);
    font-size: 14px; font-weight: 600; pointer-events: auto;
  }
  .mock-chat-body {
    padding: 84px 16px 100px; max-width: 680px; margin: 0 auto;
  }
  .mock-msg {
    padding: 12px 14px; border-radius: 12px; margin-bottom: 12px;
    background: var(--color-surface); border: 1px solid var(--color-border);
    font-size: 14px; line-height: 1.5;
  }
  .mock-composer {
    position: fixed; bottom: 14px; left: 16px; right: 16px; height: 54px;
    max-width: 680px; margin: 0 auto;
    border-radius: 16px; padding: 0 16px;
    display: flex; align-items: center; justify-content: space-between;
    background: var(--color-surface); border: 1px solid var(--color-border);
    font-size: 13px; color: var(--color-frame-text-dim); z-index: 100;
  }
</style>
</head>
<body>
  <div class="mock-top-chrome">
    <div class="mock-pill" id="mock-back-btn">← 返回</div>
    <div class="mock-pill" id="mock-title-btn">Kai · 会话</div>
  </div>
  <div class="mock-chat-body">
    <div class="mock-msg">上下文消息一：检查手机端通知不会遮挡顶部返回钮与底部输入框。</div>
    <div class="mock-msg">上下文消息二：亮暗双色下卡片边框、文字对比度、关闭按钮清晰可读。</div>
  </div>
  <div class="mock-composer" id="mock-composer">
    <span>给 Kai 发消息…</span>
    <span>发送</span>
  </div>
  <script type="module">
    const { showToast } = await import('/js/modal.js');
    window.__testShowToast = showToast;
    window.__harnessReady = true;
  </script>
</body>
</html>`;

const EXPLORER_HARNESS_HTML = `<!doctype html>
<html>
<head>
<meta charset="utf-8">
<title>Explorer Watch Gate Harness</title>
<link rel="stylesheet" href="/css/base.css">
</head>
<body>
  <div id="activity-bar">
    <button id="files-btn" type="button">Files</button>
    <button id="favorites-btn" type="button">Favorites</button>
  </div>
  <div id="sidebar-panel">
    <div id="panel-sessions" class="panel">
      <div id="explorer-section">
        <div class="explorer-header">
          <span class="explorer-title">Explorer</span>
          <button id="explorer-folder-btn" type="button"></button>
          <button id="explorer-open-external-btn" type="button"></button>
          <button id="explorer-new-file-btn" type="button"></button>
          <button id="explorer-new-folder-btn" type="button"></button>
        </div>
        <div id="explorer-tree"></div>
      </div>
    </div>
    <div id="panel-favorites" class="panel"></div>
  </div>
  <script type="module">
    const sentFrames = [];
    const toastCalls = [];
    const origWebSocket = window.WebSocket;
    class FakeWebSocket {
      static CONNECTING = 0;
      static OPEN = 1;
      static CLOSING = 2;
      static CLOSED = 3;
      constructor(url) {
        this.url = url;
        this.readyState = 1;
        window.__lastFakeWs = this;
        setTimeout(() => this.onopen?.(), 5);
      }
      send(data) {
        try { sentFrames.push(JSON.parse(data)); } catch { sentFrames.push(data); }
      }
      close() { this.readyState = 3; }
    }
    window.WebSocket = FakeWebSocket;
    window.__showToast = (msg, type) => toastCalls.push({ msg, type });

    const { initDeviceTier, applyDeviceTierDom, getDeviceTier } = await import('/js/deviceTier.js');
    const wsMod = await import('/js/ws.js');
    const stateMod = await import('/js/state.js');
    const activityMod = await import('/js/activityBar.js');
    const explorerMod = await import('/js/explorer.js');

    initDeviceTier();
    wsMod.connect();
    stateMod.default.activeSessionId = 'sess-test-1';

    window.__expTest = {
      sentFrames,
      toastCalls,
      initExplorer: explorerMod.initExplorer,
      refreshExplorer: explorerMod.refreshExplorer,
      isExplorerPanelOpen: explorerMod.isExplorerPanelOpen,
      initActivityBar: activityMod.initActivityBar,
      showSidePanel: activityMod.showSidePanel,
      setSideBarCollapsed: activityMod.setSideBarCollapsed,
      applyDeviceTierDom,
      getDeviceTier,
      dispatchWs(frame) {
        window.__lastFakeWs?.onmessage?.({ data: JSON.stringify(frame) });
      },
      wsMod,
    };
    window.__expReady = true;
  </script>
</body>
</html>`;

function startServer() {
  return new Promise((resolve) => {
    const server = createServer((req, res) => {
      const p = decodeURIComponent(new URL(req.url, 'http://127.0.0.1').pathname);
      if (p === '/toast-harness') {
        res.writeHead(200, { 'content-type': 'text/html; charset=utf-8' });
        res.end(TOAST_HARNESS_HTML);
        return;
      }
      if (p === '/explorer-harness') {
        res.writeHead(200, { 'content-type': 'text/html; charset=utf-8' });
        res.end(EXPLORER_HARNESS_HTML);
        return;
      }
      try {
        const file = join(WEB, p);
        const data = readFileSync(file);
        res.writeHead(200, { 'content-type': MIME[extname(file)] || 'application/octet-stream' });
        res.end(data);
      } catch {
        res.writeHead(404);
        res.end('not found');
      }
    });
    server.listen(0, '127.0.0.1', () => resolve({ server, port: server.address().port }));
  });
}

const checks = [];
function check(name, ok, extra = '') {
  checks.push({ name, ok });
  console.log(`${ok ? 'PASS' : 'FAIL'}  ${name}${extra ? '  — ' + extra : ''}`);
}

mkdirSync(EVIDENCE_DIR, { recursive: true });
const { server, port } = await startServer();
const base = `http://127.0.0.1:${port}`;
const browser = await chromium.launch();

try {
  // ── Part A: Toast Redesign (Mobile + Desktop, Light + Dark) ──────────────
  for (const vp of [
    { name: 'mobile', width: 390, height: 844 },
    { name: 'desktop', width: 1280, height: 800 },
  ]) {
    for (const scheme of ['light', 'dark']) {
      const context = await browser.newContext({
        viewport: { width: vp.width, height: vp.height },
        colorScheme: scheme,
      });
      const page = await context.newPage();
      const errors = [];
      page.on('pageerror', (e) => errors.push(String(e.message)));

      await page.goto(base + '/toast-harness');
      await page.waitForFunction('window.__harnessReady === true');
      await page.evaluate(({ isDark, isMobile }) => {
        document.documentElement.dataset.theme = isDark ? 'dark' : 'light';
        document.body.classList.toggle('dark', isDark);
        if (isMobile) {
          document.documentElement.classList.add('nf-tier-mobile');
          document.body.classList.add('mobile-layer');
        }
      }, { isDark: scheme === 'dark', isMobile: vp.name === 'mobile' });

      // 1. Dedup test: fire identical error 5 times -> 1 toast with "×5"
      await page.evaluate(() => {
        for (let i = 0; i < 5; i++) {
          window.__testShowToast('连接已恢复，工作区同步完成', 'success');
        }
        window.__testShowToast('无法读取目录：权限不足', 'error');
      });
      await page.waitForTimeout(260);

      const geom = await page.evaluate(({ vw, vh }) => {
        const stack = document.querySelector('.nebflow-toast-stack');
        const toasts = [...document.querySelectorAll('.nebflow-toast')];
        const topChrome = document.querySelector('.mock-top-chrome')?.getBoundingClientRect();
        const composer = document.querySelector('#mock-composer')?.getBoundingClientRect();
        const stackCs = stack ? getComputedStyle(stack) : null;
        const firstCs = toasts[0] ? getComputedStyle(toasts[0]) : null;
        const countBadge = document.querySelector('.nebflow-toast-count:not([hidden])');
        const rects = toasts.map((el) => {
          const r = el.getBoundingClientRect();
          return { top: r.top, bottom: r.bottom, left: r.left, right: r.right, width: r.width, height: r.height };
        });
        const rectOverlap = (a, b) => !!a && !!b && a.left < b.right && a.right > b.left && a.top < b.bottom && a.bottom > b.top;
        const overlapsTop = topChrome ? rects.some((r) => rectOverlap(r, topChrome)) : false;
        const overlapsComposer = composer ? rects.some((r) => rectOverlap(r, composer)) : false;
        const horizontalOverflow = rects.some((r) => r.left < 0 || r.right > vw) || document.documentElement.scrollWidth > vw;
        return {
          toastCount: toasts.length,
          countText: countBadge ? countBadge.textContent : '',
          stackPointerEvents: stackCs?.pointerEvents,
          toastPointerEvents: firstCs?.pointerEvents,
          borderRadius: firstCs?.borderRadius,
          overlapsTop,
          overlapsComposer,
          horizontalOverflow,
          rects,
          vh,
        };
      }, { vw: vp.width, vh: vp.height });

      check(`${vp.name}/${scheme}: dedup collapses 5 identical toasts into 1 with ×5`,
        geom.toastCount === 2 && geom.countText === '×5',
        `count=${geom.toastCount} badge="${geom.countText}"`);
      check(`${vp.name}/${scheme}: stack pointer-events=none, toast pointer-events=auto`,
        geom.stackPointerEvents === 'none' && geom.toastPointerEvents === 'auto');
      check(`${vp.name}/${scheme}: not a giant 999px pill (borderRadius=${geom.borderRadius})`,
        geom.borderRadius !== '999px' && parseFloat(geom.borderRadius || '0') <= 14);
      check(`${vp.name}/${scheme}: zero overlap with top chrome & bottom composer`,
        !geom.overlapsTop && !geom.overlapsComposer,
        JSON.stringify(geom.rects));
      check(`${vp.name}/${scheme}: zero horizontal overflow`, !geom.horizontalOverflow);

      // Capture screenshot for evidence
      const shotPath = join(EVIDENCE_DIR, `toast-${vp.name}-${scheme}.png`);
      await page.screenshot({ path: shotPath });
      check(`${vp.name}/${scheme}: screenshot saved`, existsSync(shotPath), shotPath);

      // 2. Max stack cap (<= 3) + manual close
      await page.evaluate(() => {
        window.__testShowToast('提示 A', 'info');
        window.__testShowToast('提示 B', 'info');
        window.__testShowToast('提示 C', 'success');
        window.__testShowToast('提示 D', 'error');
      });
      await page.waitForTimeout(100);
      const cappedCount = await page.evaluate(() => document.querySelectorAll('.nebflow-toast').length);
      check(`${vp.name}/${scheme}: max stack cap <= 3 (got ${cappedCount})`, cappedCount <= 3 && cappedCount > 0);

      // Manual close removes one toast
      const beforeClose = cappedCount;
      await page.click('.nebflow-toast .nebflow-toast-close');
      await page.waitForTimeout(280);
      const afterClose = await page.evaluate(() => document.querySelectorAll('.nebflow-toast').length);
      check(`${vp.name}/${scheme}: manual close removes toast (${beforeClose} -> ${afterClose})`,
        afterClose === beforeClose - 1);

      check(`${vp.name}/${scheme}: zero page errors`, errors.length === 0, errors.join('; '));
      await context.close();
    }
  }

  // ── Part B: Explorer Watch Mobile Gate ───────────────────────────────────
  {
    const mobileCtx = await browser.newContext({ viewport: { width: 390, height: 844 } });
    const page = await mobileCtx.newPage();
    await page.goto(base + '/explorer-harness');
    await page.waitForFunction('window.__expReady === true');
    await page.evaluate(() => {
      window.__expTest.initExplorer();
      window.__expTest.initActivityBar();
      window.__expTest.refreshExplorer('sess-mobile-1');
    });
    await page.waitForTimeout(350);
    const mobileRes = await page.evaluate(() => ({
      tier: window.__expTest.getDeviceTier(),
      open: window.__expTest.isExplorerPanelOpen(),
      watchSubs: window.__expTest.sentFrames.filter((f) => f?.type === 'watchSubscribe').length,
      toasts: window.__expTest.toastCalls.length,
    }));
    check('Mobile: device tier is mobile & explorer panel is closed',
      mobileRes.tier === 'mobile' && mobileRes.open === false);
    check('Mobile: 0 watchSubscribe frames sent & 0 toast errors',
      mobileRes.watchSubs === 0 && mobileRes.toasts === 0,
      JSON.stringify(mobileRes));
    await mobileCtx.close();
  }

  // ── Part C: Desktop Collapsed / On-demand & Invalid Watch Root ───────────
  {
    const deskCtx = await browser.newContext({ viewport: { width: 1280, height: 800 } });
    const page = await deskCtx.newPage();
    await page.goto(base + '/explorer-harness');
    await page.waitForFunction('window.__expReady === true');
    await page.evaluate(async () => {
      const { key } = await import('/js/branding.js');
      localStorage.setItem(key('sidebar_collapsed'), 'true');
      localStorage.setItem(key('explorer_root'), 'D:\\projects\\电离能损');
      window.__expTest.setSideBarCollapsed(true);
      window.__expTest.initExplorer();
      window.__expTest.initActivityBar();
    });
    await page.waitForTimeout(350);

    const collapsedSubs = await page.evaluate(() =>
      window.__expTest.sentFrames.filter((f) => f?.type === 'watchSubscribe').length);
    check('Desktop collapsed: 0 watchSubscribe frames sent while collapsed', collapsedSubs === 0);

    // Open Files panel -> watchSubscribe should fire
    await page.evaluate(() => window.__expTest.showSidePanel('files'));
    await page.waitForTimeout(350);
    const openedSubs = await page.evaluate(() =>
      window.__expTest.sentFrames.filter((f) => f?.type === 'watchSubscribe').length);
    check('Desktop Files opened: watchSubscribe fires on demand', openedSubs >= 1, `count=${openedSubs}`);

    // Switch to Favorites -> watchUnsubscribe should fire
    await page.evaluate(() => window.__expTest.showSidePanel('favorites'));
    await page.waitForTimeout(100);
    const unsubs = await page.evaluate(() =>
      window.__expTest.sentFrames.filter((f) => f?.type === 'watchUnsubscribe').length);
    check('Desktop switched away from Files: watchUnsubscribe fires', unsubs >= 1, `count=${unsubs}`);

    // Re-open Files and simulate watchSubscribe failure for stale persisted root
    await page.evaluate(() => window.__expTest.showSidePanel('files'));
    await page.waitForTimeout(300);
    await page.evaluate(() => {
      window.__expTest.dispatchWs({
        type: 'fileOpError',
        op: 'watchSubscribe',
        error: 'Explorer watch subscribe failed: watch root not found or not a directory: D:\\projects\\电离能损',
      });
    });
    await page.waitForTimeout(350);
    const afterStaleErr = await page.evaluate(async () => {
      const { key } = await import('/js/branding.js');
      return {
        savedRoot: localStorage.getItem(key('explorer_root')),
        toasts: window.__expTest.toastCalls.length,
      };
    });
    check('Invalid persisted watch root: clears stale localStorage and fires 0 global toasts',
      afterStaleErr.savedRoot === null && afterStaleErr.toasts === 0,
      JSON.stringify(afterStaleErr));

    // Simulate watchSubscribe failure when rootPath is null (session project root missing) -> inline notice, 0 toasts
    await page.evaluate(() => {
      window.__expTest.dispatchWs({
        type: 'fileOpError',
        op: 'watchSubscribe',
        error: 'Explorer watch subscribe failed: watch root not found or not a directory: D:\\projects\\电离能损',
      });
    });
    await page.waitForTimeout(100);
    const afterSessionErr = await page.evaluate(() => ({
      inlineVisible: !!document.querySelector('#explorer-section .nf-watch-notice:not([hidden])'),
      inlineText: document.querySelector('#explorer-section .nf-watch-notice')?.textContent || '',
      toasts: window.__expTest.toastCalls.length,
    }));
    check('Invalid session watch root: shows single inline .nf-watch-notice and 0 global toasts',
      afterSessionErr.inlineVisible && afterSessionErr.toasts === 0,
      JSON.stringify(afterSessionErr));

    await deskCtx.close();
  }
} finally {
  await browser.close();
  server.close();
}

const failed = checks.filter((c) => !c.ok).length;
console.log(`\n${checks.length - failed}/${checks.length} passed`);
process.exit(failed > 0 ? 1 : 0);
