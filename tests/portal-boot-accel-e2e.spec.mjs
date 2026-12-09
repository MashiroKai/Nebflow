// portal-boot-accel-e2e.spec.mjs — 门户入场 + SW 缓存/本机加速 + 跨设备切换真实 Playwright E2E 验证
//
// Run: node tests/portal-boot-accel-e2e.spec.mjs

import { chromium } from 'playwright-core';
import { createServer } from 'node:http';
import { readFile, mkdir } from 'node:fs/promises';
import { join, dirname, extname, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const ROOT = join(dirname(fileURLToPath(import.meta.url)), '..');
const DIST = join(ROOT, 'build', 'web-dist');
const PROJECT_ROOT = ROOT.includes(`${ join('.stand', 'worktrees') }`)
  ? join(ROOT.split(`${ join('.stand', 'worktrees') }`)[0])
  : ROOT;
const EVIDENCE_DIR = join(PROJECT_ROOT, '.stand', 'tmp', 'portal-boot-accel-fix-20261209', 'evidence');

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.ico': 'image/x-icon',
  '.json': 'application/json; charset=utf-8',
  '.woff2': 'font/woff2',
};

let failures = 0;
function ok(name, cond, extra = '') {
  console.log(`${cond ? 'PASS' : 'FAIL'}  ${name}${extra ? '  — ' + extra : ''}`);
  if (!cond) failures++;
}

// State controlled by tests
const sim = {
  portalDeviceId: 'dev-remote-1',
  portalStamp: 'stamp-v1',
  loopbackMode: 'hit', // 'hit' | 'fail500' | 'html-css' | 'timeout'
  loopbackDeviceId: 'dev-local-1',
  loopbackAssetHits: 0,
  cdnEnabled: false,
  cdnBase: '',
  localPort: 0,
};

function makeInjectedHtml(rawHtml, deviceId, stamp) {
  const inject = `<script>
window.__BRAND__={"name":"Stand","lowerName":"stand"};
window.__NF_DEVICE_ID__=${JSON.stringify(deviceId)};
window.__ASSET_CDN__={"enabled":${sim.cdnEnabled},"base":${JSON.stringify(sim.cdnBase)},"localPort":${sim.localPort}};
window.__CROSS_DEVICE_CACHE__={"privateFileCacheEnabled":false,"messageCacheEnabled":false};
window.__NF_CLIENT_VERSION__="2026.12.09-beta.2";
window.__TEST_STAMP__=${JSON.stringify(stamp)};
</script>`;
  return rawHtml.replace('</head>', `${inject}\n</head>`);
}

// 1. Local Stand loopback server (127.0.0.1)
const loopbackServer = createServer(async (req, res) => {
  const url = new URL(req.url, 'http://127.0.0.1');
  const origin = req.headers.origin || '*';
  const corsHeaders = {
    'Access-Control-Allow-Origin': origin,
    'Access-Control-Allow-Methods': 'GET, OPTIONS',
    'Access-Control-Allow-Headers': 'content-type',
    'Access-Control-Allow-Private-Network': 'true',
  };
  if (req.method === 'OPTIONS') {
    res.writeHead(204, corsHeaders);
    res.end();
    return;
  }
  if (url.pathname === '/api/nf-reach') {
    if (sim.loopbackMode === 'timeout') return; // hang
    if (sim.loopbackMode === 'fail500') {
      res.writeHead(500, corsHeaders);
      res.end('err');
      return;
    }
    res.writeHead(204, { ...corsHeaders, 'x-stand-gateway': '1' });
    res.end();
    return;
  }
  if (url.pathname === '/api/health') {
    res.writeHead(200, { ...corsHeaders, 'Content-Type': 'application/json' });
    res.end(JSON.stringify({ ok: true, deviceId: sim.loopbackDeviceId }));
    return;
  }
  if (url.pathname === '/api/static-manifest') {
    const manifest = await readFile(join(DIST, 'assets', 'manifest.json'));
    res.writeHead(200, { ...corsHeaders, 'Content-Type': 'application/json' });
    res.end(manifest);
    return;
  }
  if (url.pathname.startsWith('/assets/')) {
    if (sim.loopbackMode === 'timeout') return; // hang -> 200ms abort in SW
    if (sim.loopbackMode === 'fail500') {
      res.writeHead(500, corsHeaders);
      res.end('fail');
      return;
    }
    if (sim.loopbackMode === 'html-css') {
      res.writeHead(200, { ...corsHeaders, 'Content-Type': 'text/html' });
      res.end('<html>broken</html>');
      return;
    }
    try {
      const file = normalize(join(DIST, url.pathname));
      const body = await readFile(file);
      sim.loopbackAssetHits++;
      res.writeHead(200, { ...corsHeaders, 'Content-Type': MIME[extname(file)] || 'application/octet-stream' });
      res.end(body);
    } catch {
      res.writeHead(404, corsHeaders);
      res.end('not found');
    }
    return;
  }
  res.writeHead(404, corsHeaders);
  res.end('not found');
});

await new Promise((r) => loopbackServer.listen(0, '127.0.0.1', r));
sim.localPort = loopbackServer.address().port;

// 2. Portal / Relay server (localhost -> treated as secure origin for real SW)
const portalServer = createServer(async (req, res) => {
  const url = new URL(req.url, 'http://localhost');
  const devFromQuery = url.searchParams.get('device') || sim.portalDeviceId;
  if (url.pathname === '/' || url.pathname === '/index.html') {
    const raw = await readFile(join(DIST, 'index.html'), 'utf8');
    // Slight delay on ?ticket= so a buggy SWR SW would have booted stale cache first!
    if (url.searchParams.has('ticket')) {
      await new Promise((r) => setTimeout(r, 120));
    }
    const html = makeInjectedHtml(raw, devFromQuery, sim.portalStamp);
    res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8', 'Cache-Control': 'no-cache' });
    res.end(html);
    return;
  }
  if (url.pathname === '/api/static-manifest') {
    const manifest = await readFile(join(DIST, 'assets', 'manifest.json'));
    res.writeHead(200, { 'Content-Type': 'application/json', 'Cache-Control': 'no-cache' });
    res.end(manifest);
    return;
  }
  if (url.pathname === '/api/health') {
    res.writeHead(200, { 'Content-Type': 'application/json' });
    res.end(JSON.stringify({ ok: true, deviceId: devFromQuery, version: '2026.12.09-beta.2' }));
    return;
  }
  if (url.pathname === '/api/portal/status') {
    res.writeHead(200, { 'Content-Type': 'application/json' });
    res.end(JSON.stringify({ ok: true, boundHost: { deviceId: devFromQuery } }));
    return;
  }
  if (url.pathname === '/api/health/loopback-info') {
    res.writeHead(200, { 'Content-Type': 'application/json' });
    res.end(JSON.stringify({ ok: true, port: sim.localPort }));
    return;
  }
  if (url.pathname === '/api/neblink/nearpath') {
    res.writeHead(200, { 'Content-Type': 'application/json' });
    res.end(JSON.stringify({ enrolled: false, port: sim.localPort, lanAddresses: [] }));
    return;
  }
  if (url.pathname === '/api/nf-asset-stamp') {
    res.writeHead(200, { 'Content-Type': 'application/json' });
    res.end(JSON.stringify({ stamp: sim.portalStamp }));
    return;
  }
  if (url.pathname.startsWith('/api/')) {
    res.writeHead(200, { 'Content-Type': 'application/json' });
    res.end('{}');
    return;
  }
  try {
    const file = normalize(join(DIST, url.pathname));
    const body = await readFile(file);
    res.writeHead(200, {
      'Content-Type': MIME[extname(file)] || 'application/octet-stream',
      'Cache-Control': url.pathname === '/sw.js' ? 'no-cache' : 'public, max-age=3600',
    });
    res.end(body);
  } catch {
    res.writeHead(404);
    res.end('not found');
  }
});

await new Promise((r) => portalServer.listen(0, 'localhost', r));
const PORTAL_BASE = `http://localhost:${portalServer.address().port}`;
await mkdir(EVIDENCE_DIR, { recursive: true });

const browser = await chromium.launch();

async function attachWsStub(page) {
  await page.routeWebSocket(/\/ws/, (ws) => {
    ws.onMessage((raw) => {
      let m;
      try { m = JSON.parse(raw); } catch { return; }
      if (m.type === 'ping') { ws.send(JSON.stringify({ type: 'pong' })); return; }
      if (m.type === 'getHistory') {
        ws.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0, total: 0 }));
      }
    });
    ws.send(JSON.stringify({
      type: 'sessionList',
      sessions: [{ id: 's-main', name: '主会话' }],
      activeId: 's-main',
      folders: [],
    }));
    setTimeout(() => {
      ws.send(JSON.stringify({
        type: 'configData',
        config: '{"features":{}}',
        configured: true,
        onboarding: 'done',
        models: [],
        defaults: {},
      }));
    }, 80);
  });
}

async function createMonitoredPage(context, viewport = { width: 1280, height: 800 }) {
  const page = await context.newPage({ viewport });
  await page.setViewportSize(viewport);
  const errors = [];
  const failedAssets = [];
  let navigations = 0;

  page.on('pageerror', (err) => errors.push(err.message));
  page.on('response', (res) => {
    const u = res.url();
    if ((u.endsWith('.css') || u.includes('/assets/')) && res.status() >= 400) {
      failedAssets.push(`${res.status()} ${u}`);
    }
  });
  page.on('framenavigated', (frame) => {
    if (frame === page.mainFrame()) navigations++;
  });

  await page.addInitScript(() => {
    localStorage.setItem('stand_token', 't-e2e');
    localStorage.setItem('nebflow_token', 't-e2e');
    localStorage.setItem('stand_locale', 'zh-CN');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    window.__bootTrace = [];
    const order = ['css', 'ui', 'host', 'data'];
    let maxIdx = -1;
    window.__bootRegressed = false;
    const sample = () => {
      const st = window.__nfEntryState || {};
      let highest = -1;
      for (let i = 0; i < order.length; i++) {
        if (st[order[i]] === 'done') highest = i;
      }
      if (highest < maxIdx) window.__bootRegressed = true;
      if (highest > maxIdx) maxIdx = highest;
      window.__bootTrace.push({ t: Date.now(), st: { ...st }, gated: document.documentElement.classList.contains('nf-boot-gate') });
    };
    setInterval(sample, 25);
  });

  await attachWsStub(page);
  return { page, errors, failedAssets, getNavigations: () => navigations, resetNavigations: () => { navigations = 0; } };
}

async function verifyConsoleHealthy(page, label, errors, failedAssets) {
  await page.waitForFunction(() => !document.documentElement.classList.contains('nf-boot-gate'), null, { timeout: 15000 });
  const diag = await page.evaluate(() => {
    const links = Array.from(document.querySelectorAll('head link[rel~="stylesheet"]'));
    const sheetResults = links.map((l) => {
      const m = l.getAttribute('media');
      const applicable = !m || (window.matchMedia && window.matchMedia(m).matches);
      let rules = -1;
      try { rules = l.sheet ? l.sheet.cssRules.length : -1; } catch { rules = -2; }
      return { href: l.getAttribute('href'), applicable, rules };
    });
    const badSheets = sheetResults.filter((s) => s.applicable && s.rules <= 0);
    const mainEl = document.getElementById('main');
    const chatEl = document.getElementById('chat');
    const inputBar = document.getElementById('input-bar');
    const mainRect = mainEl ? mainEl.getBoundingClientRect() : null;
    const chatRect = chatEl ? chatEl.getBoundingClientRect() : null;
    const mainStyle = mainEl ? getComputedStyle(mainEl) : null;
    return {
      totalSheets: sheetResults.length,
      badSheets,
      bootRegressed: window.__bootRegressed,
      entryState: window.__nfEntryState || {},
      mainSize: mainRect ? { w: mainRect.width, h: mainRect.height } : null,
      chatSize: chatRect ? { w: chatRect.width, h: chatRect.height } : null,
      mainDisplay: mainStyle ? mainStyle.display : '',
      hasComposer: !!(inputBar && inputBar.children.length > 0),
    };
  });

  ok(`${label}: zero pageerrors`, errors.length === 0, errors.join('; '));
  ok(`${label}: zero failed CSS/asset responses`, failedAssets.length === 0, failedAssets.join('; '));
  ok(`${label}: all applicable stylesheets loaded (cssRules > 0)`, diag.badSheets.length === 0 && diag.totalSheets > 0, JSON.stringify(diag.badSheets));
  ok(`${label}: boot progress strictly monotonic (no retreat)`, !diag.bootRegressed, JSON.stringify(diag.entryState));
  ok(`${label}: console layout & composer rendered (non-broken UI)`, !!(diag.mainSize && diag.mainSize.w > 200 && diag.mainSize.h > 200 && diag.hasComposer), JSON.stringify(diag));
}

try {
  // ── Scenario 1: Remote device with pre-installed SW holding stale dev-old cache ──
  const ctx = await browser.newContext({ viewport: { width: 1280, height: 800 } });
  const m1 = await createMonitoredPage(ctx);
  sim.portalDeviceId = 'dev-old';
  sim.portalStamp = 'stamp-old';
  await m1.page.goto(`${PORTAL_BASE}/?device=dev-old`, { waitUntil: 'networkidle' });
  await m1.page.waitForFunction(() => navigator.serviceWorker && navigator.serviceWorker.controller, null, { timeout: 10000 }).catch(() => {});
  await verifyConsoleHealthy(m1.page, 'S1-warmup(dev-old)', m1.errors, m1.failedAssets);

  // Now open remote device via ?ticket=t1&device=dev-remote-1 (simulating official site entry)
  sim.portalDeviceId = 'dev-remote-1';
  sim.portalStamp = 'stamp-remote-1';
  m1.resetNavigations();
  await m1.page.goto(`${PORTAL_BASE}/?ticket=t1&device=dev-remote-1`, { waitUntil: 'domcontentloaded' });
  await verifyConsoleHealthy(m1.page, 'S1-portal-ticket(dev-remote-1)', m1.errors, m1.failedAssets);
  const devId1 = await m1.page.evaluate(() => window.__NF_DEVICE_ID__);
  ok('S1: received fresh dev-remote-1 HTML (not stale dev-old)', devId1 === 'dev-remote-1', `got ${devId1}`);
  ok('S1: single navigation (no mid-boot INDEX_UPDATED reload)', m1.getNavigations() === 1, `navigations=${m1.getNavigations()}`);

  // ── Scenario 2: Local Stand loopback failure / HTML-CSS / timeout fallback ──
  sim.loopbackMode = 'html-css';
  m1.resetNavigations();
  await m1.page.goto(`${PORTAL_BASE}/?ticket=t2&device=dev-remote-2`, { waitUntil: 'domcontentloaded' });
  await verifyConsoleHealthy(m1.page, 'S2-loopback-html-css-fallback', m1.errors, m1.failedAssets);

  sim.loopbackMode = 'timeout';
  await m1.page.goto(`${PORTAL_BASE}/?ticket=t3&device=dev-remote-3`, { waitUntil: 'domcontentloaded' });
  await verifyConsoleHealthy(m1.page, 'S2-loopback-timeout-fallback', m1.errors, m1.failedAssets);

  // ── Scenario 3: Multi-device switch + reload ──
  sim.loopbackMode = 'hit';
  await m1.page.goto(`${PORTAL_BASE}/?device=dev-remote-1`, { waitUntil: 'domcontentloaded' });
  await verifyConsoleHealthy(m1.page, 'S3-switch-back-dev-remote-1', m1.errors, m1.failedAssets);
  m1.resetNavigations();
  await m1.page.reload({ waitUntil: 'domcontentloaded' });
  await verifyConsoleHealthy(m1.page, 'S3-reload-dev-remote-1', m1.errors, m1.failedAssets);
  ok('S3: reload stayed single navigation', m1.getNavigations() === 1, `navigations=${m1.getNavigations()}`);

  // Desktop evidence screenshot
  await m1.page.screenshot({ path: join(EVIDENCE_DIR, 'desktop-console.png'), fullPage: false });

  // ── Scenario 4: Mobile viewport (390x844) with SW enabled ──
  const mMob = await createMonitoredPage(ctx, { width: 390, height: 844 });
  await mMob.page.goto(`${PORTAL_BASE}/?ticket=t4&device=dev-remote-1`, { waitUntil: 'domcontentloaded' });
  await verifyConsoleHealthy(mMob.page, 'S4-mobile-portal-ticket', mMob.errors, mMob.failedAssets);
  await mMob.page.screenshot({ path: join(EVIDENCE_DIR, 'mobile-console.png'), fullPage: false });

  await ctx.close();
} finally {
  await browser.close();
  portalServer.close();
  loopbackServer.close();
}

console.log(`\nSummary: ${failures === 0 ? 'ALL PASSED' : failures + ' FAILED'}`);
process.exit(failures === 0 ? 0 : 1);
