#!/usr/bin/env node
// tests/button-unify-20261204.spec.mjs
// Real-build isolated E2E verification + before/after visual comparison
// Before: feat/base (a089d0702) build/web-dist
// After : current worktree build/web-dist
// Zero style injection, zero mock HTML pages.

import http from 'node:http';
import { readFileSync, mkdirSync, writeFileSync, existsSync } from 'node:fs';
import { join, extname, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';
import { launchBrowser, settle } from '../scripts/lib/visual-harness.mjs';
import { loadPlaywright } from '../scripts/lib/visual-harness.mjs';

const HERE = fileURLToPath(new URL('.', import.meta.url));
const ROOT = join(HERE, '..');
const AFTER_DIST = join(ROOT, 'build', 'web-dist');
const BEFORE_DIST = 'D:/stand-tmp/stand-button-unify-20261204/base-repo/build/web-dist';
const OUT_DIR = 'D:/stand-tmp/stand-button-unify-20261204';
mkdirSync(OUT_DIR, { recursive: true });

if (!existsSync(join(AFTER_DIST, 'index.html'))) {
  throw new Error(`Missing AFTER_DIST: ${AFTER_DIST}. Run npm run build first.`);
}
if (!existsSync(join(BEFORE_DIST, 'index.html'))) {
  throw new Error(`Missing BEFORE_DIST: ${BEFORE_DIST}.`);
}

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'application/javascript; charset=utf-8',
  '.mjs': 'application/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.jpg': 'image/jpeg',
  '.woff2': 'font/woff2',
  '.woff': 'font/woff',
  '.ttf': 'font/ttf',
};

function startStaticServer(distDir) {
  return new Promise((resolve, reject) => {
    const root = normalize(distDir);
    const server = http.createServer((req, res) => {
      const urlPath = (req.url || '/').split('?')[0];
      const rel = urlPath === '/' ? 'index.html' : urlPath.replace(/^\/+/, '');
      const file = normalize(join(root, rel));
      if (!file.startsWith(root)) {
        res.writeHead(403);
        res.end('forbidden');
        return;
      }
      try {
        const buf = readFileSync(file);
        res.writeHead(200, { 'Content-Type': MIME[extname(file)] || 'application/octet-stream' });
        res.end(buf);
      } catch {
        res.writeHead(404);
        res.end('not found');
      }
    });
    server.on('error', reject);
    server.listen(0, '127.0.0.1', () => {
      const addr = server.address();
      resolve({ server, port: addr.port, url: `http://127.0.0.1:${addr.port}/` });
    });
  });
}

function closeServer(server) {
  return new Promise((resolve) => server.close(() => resolve()));
}

async function openBootedPage(browser, baseURL, opts) {
  const page = await browser.newPage({
    viewport: { width: opts.width, height: opts.height },
    isMobile: !!opts.isMobile,
    hasTouch: !!opts.hasTouch,
    deviceScaleFactor: 1,
    colorScheme: opts.colorScheme,
    locale: 'zh-CN',
    timezoneId: 'Asia/Shanghai',
    reducedMotion: 'reduce',
  });

  const errors = [];
  page.on('pageerror', (e) => {
    const msg = String(e?.message || e);
    if (/workerMain\.js/.test(String(e?.stack || ''))) return;
    errors.push(msg);
  });

  await page.addInitScript(() => {
    try {
      localStorage.setItem('nebflow_token', 'test-token');
      localStorage.setItem('nebflow_locale', 'zh-CN');
    } catch { /* ignore */ }
    class MockWS {
      static CONNECTING = 0; static OPEN = 1; static CLOSING = 2; static CLOSED = 3;
      constructor(u) {
        this.url = u;
        this.readyState = MockWS.CONNECTING;
        window.__wsMock = this;
        window.__wsSent = [];
      }
      send(d) {
        window.__wsSent.push(d);
        try {
          const msg = JSON.parse(d);
          if (msg.type === 'listDir') {
            queueMicrotask(() => this.onmessage?.({
              data: JSON.stringify({
                type: 'dirListing', reqId: msg.reqId, path: msg.path || '',
                entries: [
                  { name: 'README.md', type: 'file', size: 1024, mtime: 1757000000000 },
                  { name: 'src', type: 'dir' },
                ],
              }),
            }));
          } else if (msg.type === 'listDaemons') {
            queueMicrotask(() => this.onmessage?.({
              data: JSON.stringify({
                type: 'daemonList',
                daemons: [{ id: 'd-1', name: 'heartbeat', status: 'running', pid: 1234 }],
              }),
            }));
          } else if (msg.type === 'readFile') {
            queueMicrotask(() => this.onmessage?.({
              data: JSON.stringify({
                type: 'fileContent', reqId: msg.reqId, path: msg.path || 'README.md',
                content: '# Stand\n\nButton unify verification document.',
              }),
            }));
          }
        } catch { /* ignore */ }
      }
      close() { this.readyState = MockWS.CLOSED; }
    }
    window.WebSocket = MockWS;
  });

  await page.route('**/api/**', (route) => {
    const p = new URL(route.request().url()).pathname;
    if (p === '/api/canvas-favorites') {
      return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ list: [], version: 1 }) });
    }
    return route.fulfill({ status: 404, contentType: 'application/json', body: '{"error":"not found"}' });
  });

  await page.goto(baseURL, { waitUntil: 'domcontentloaded' });
  await page.waitForFunction(() => !!window.__wsMock, null, { timeout: 20000 });
  await page.evaluate(() => {
    window.__wsMock.readyState = 1;
    window.__wsMock.onopen?.();
  });
  await page.waitForTimeout(200);
  const frame = (fr) => page.evaluate((f) => window.__wsMock.onmessage({ data: JSON.stringify(f) }), fr);
  await frame({
    type: 'sessionList', sessionId: 's-1', activeId: 's-1', folders: [],
    sessions: [{ id: 's-1', name: 'Nebula', agentName: 'Nebula' }],
  });
  await frame({
    type: 'configData',
    config: JSON.stringify({ llm: { providers: {} }, features: { friends: false } }),
    configured: true, onboarding: 'done',
  });
  await frame({ type: 'historyPage', sessionId: 's-1', messages: [], hasMore: false, offset: 0 });
  await settle(page);
  return { page, frame, errors };
}

async function measureButton(page, cdp, selector) {
  const loc = page.locator(selector).first();
  await loc.waitFor({ state: 'visible', timeout: 8000 });
  const nodeId = await loc.evaluateHandle((el) => el);
  const read = async () => loc.evaluate((el) => {
    const r = el.getBoundingClientRect();
    const cs = getComputedStyle(el);
    const svg = el.querySelector('svg');
    const sr = svg ? svg.getBoundingClientRect() : null;
    return {
      className: el.className,
      w: Math.round(r.width * 100) / 100,
      h: Math.round(r.height * 100) / 100,
      radius: cs.borderTopLeftRadius,
      bg: cs.backgroundColor,
      color: cs.color,
      outline: `${cs.outlineWidth} ${cs.outlineStyle} ${cs.outlineColor}`,
      boxShadow: cs.boxShadow,
      svgW: sr ? Math.round(sr.width * 100) / 100 : null,
      svgH: sr ? Math.round(sr.height * 100) / 100 : null,
      text: (el.textContent || '').trim(),
    };
  });

  const normal = await read();

  // Force :hover via CDP
  const { objectId } = await cdp.send('Runtime.evaluate', {
    expression: `document.querySelector(${JSON.stringify(selector)})`,
  }).then((r) => r.result);
  let hover = null;
  let focusVisible = null;
  if (objectId) {
    const { nodeId: domNodeId } = await cdp.send('DOM.requestNode', { objectId });
    await cdp.send('CSS.forcePseudoState', { nodeId: domNodeId, forcedPseudoClasses: ['hover'] });
    await page.waitForTimeout(250);
    hover = await read();

    await cdp.send('CSS.forcePseudoState', { nodeId: domNodeId, forcedPseudoClasses: ['focus-visible'] });
    await page.waitForTimeout(250);
    focusVisible = await read();

    await cdp.send('CSS.forcePseudoState', { nodeId: domNodeId, forcedPseudoClasses: [] });
  }
  await nodeId.dispose();
  return { normal, hover, focusVisible };
}

async function makeComparisonPng(browser, title, pairs, outPath) {
  const page = await browser.newPage({ viewport: { width: 1400, height: 1000 }, deviceScaleFactor: 1 });
  const payload = pairs.map((p) => ({
    label: p.label,
    before: 'data:image/png;base64,' + p.before.toString('base64'),
    after: 'data:image/png;base64,' + p.after.toString('base64'),
    meta: p.meta,
  }));
  await page.setContent(`<!doctype html><html><head><style>
    body { margin: 0; padding: 20px; background: #14161a; color: #e6e8ec; font: 13px/1.4 system-ui, sans-serif; }
    h1 { margin: 0 0 14px; font-size: 16px; font-weight: 600; }
    .row { margin-bottom: 18px; border: 1px solid #2b303a; border-radius: 8px; padding: 12px; background: #1b1e24; }
    .hdr { display: flex; justify-content: space-between; margin-bottom: 8px; font-weight: 600; color: #9fb4ff; }
    .meta { font-weight: 400; color: #9aa3b2; font-size: 12px; }
    .cols { display: grid; grid-template-columns: 1fr 1fr; gap: 12px; align-items: start; }
    .col { background: #111317; border: 1px solid #262a33; border-radius: 6px; padding: 8px; }
    .tag { font-size: 11px; text-transform: uppercase; letter-spacing: .04em; color: #9aa3b2; margin-bottom: 6px; }
    img { max-width: 100%; height: auto; display: block; border-radius: 4px; }
  </style></head><body><h1></h1><div id="root"></div></body></html>`);
  await page.evaluate(({ title, payload }) => {
    document.querySelector('h1').textContent = title;
    const root = document.getElementById('root');
    for (const item of payload) {
      const row = document.createElement('div');
      row.className = 'row';
      row.innerHTML = `<div class="hdr"><span></span><span class="meta"></span></div>
        <div class="cols">
          <div class="col"><div class="tag">BEFORE (feat/base a089d0702)</div><img class="b"></div>
          <div class="col"><div class="tag">AFTER (feat/button-style-unify-20261204)</div><img class="a"></div>
        </div>`;
      row.querySelector('.hdr span').textContent = item.label;
      row.querySelector('.meta').textContent = item.meta;
      row.querySelector('img.b').src = item.before;
      row.querySelector('img.a').src = item.after;
      root.appendChild(row);
    }
  }, { title, payload });
  await page.evaluate(() => Promise.all([...document.images].map((i) => i.decode())));
  await page.screenshot({ path: outPath, fullPage: true });
  await page.close();
}

async function runDesktopCase(browser, url, colorScheme) {
  const { page, frame, errors } = await openBootedPage(browser, url, { width: 1440, height: 900, colorScheme });
  const cdp = await page.context().newCDPSession(page);
  await cdp.send('DOM.enable');
  await cdp.send('DOM.getDocument', { depth: 0 });
  await cdp.send('CSS.enable');

  const shots = {};
  const metrics = {};

  // 1. Search Modal (#search-modal-close)
  await page.locator('#search-btn').click();
  await settle(page);
  metrics.searchModal = await measureButton(page, cdp, '#search-modal-close');
  shots.searchModal = await page.locator('#search-modal').screenshot({ animations: 'disabled' });
  await page.locator('#search-modal-close').click();
  await settle(page);

  // 2. Daemon Panel (#daemon-close-btn)
  await page.locator('#daemon-btn').click();
  await settle(page);
  metrics.daemon = await measureButton(page, cdp, '#daemon-close-btn');
  shots.daemon = await page.locator('#daemon-panel').screenshot({ animations: 'disabled' });
  await page.locator('#daemon-close-btn').click();
  await settle(page);

  // 3. LLM Failure Card (.llm-failure-close) — render via WS llmFailure and verify click dismisses
  await frame({
    type: 'llmFailure',
    layer: 'chat',
    modelRef: 'test/model',
    failureClass: 'rate_limit',
    message: 'Rate limit exceeded (button-unify E2E)',
  });
  await settle(page);
  metrics.llmFailure = await measureButton(page, cdp, '.llm-failure-card .llm-failure-close');
  shots.llmFailure = await page.locator('.llm-failure-card').first().screenshot({ animations: 'disabled' });
  await page.locator('.llm-failure-card .llm-failure-close').first().click();
  await page.waitForFunction(() => document.querySelectorAll('.llm-failure-card').length === 0, null, { timeout: 5000 });
  await settle(page);

  await page.close();
  return { shots, metrics, errors };
}

async function runMobileCase(browser, url, colorScheme) {
  const { page, errors } = await openBootedPage(browser, url, {
    width: 390, height: 844, isMobile: true, hasTouch: true, colorScheme,
  });
  const cdp = await page.context().newCDPSession(page);
  await cdp.send('DOM.enable');
  await cdp.send('DOM.getDocument', { depth: 0 });
  await cdp.send('CSS.enable');

  const shots = {};
  const metrics = {};

  // Mobile Canvas FAB (.mh-chrome-btn.g2-fab)
  await page.locator('#mobile-dock .dock-key[data-dock="canvas"]').click();
  await page.waitForFunction(() => {
    const el = document.querySelector('.mobile-page[data-page="canvas"]');
    return !!el && el.classList.contains('live');
  }, null, { timeout: 8000 });
  await settle(page);
  metrics.mobileFab = await measureButton(page, cdp, '.mh-chrome-btn.g2-fab');
  shots.mobileCanvas = await page.screenshot({ animations: 'disabled' });

  await page.close();
  return { shots, metrics, errors };
}

async function main() {
  const { mod: pw } = await loadPlaywright();
  const { browser } = await launchBrowser(pw);
  const beforeSrv = await startStaticServer(BEFORE_DIST);
  const afterSrv = await startStaticServer(AFTER_DIST);
  console.log(`Isolated HTTP servers: before=${beforeSrv.url} after=${afterSrv.url}`);

  const allMetrics = {};
  const failures = [];

  try {
    for (const scheme of ['dark', 'light']) {
      const bDesk = await runDesktopCase(browser, beforeSrv.url, scheme);
      const aDesk = await runDesktopCase(browser, afterSrv.url, scheme);
      allMetrics[`desktop_${scheme}`] = { before: bDesk.metrics, after: aDesk.metrics, errors: aDesk.errors };
      if (aDesk.errors.length) failures.push(`desktop_${scheme} pageerrors: ${aDesk.errors.join('; ')}`);

      // Assert Family A .ds-close-btn geometry & states on AFTER
      for (const [k, m] of Object.entries(aDesk.metrics)) {
        if (k === 'searchModal') continue; // Family B (.panel-btn)
        const n = m.normal;
        if (Math.abs(n.w - 24) > 0.5 || Math.abs(n.h - 24) > 0.5) {
          failures.push(`desktop_${scheme}.${k}: expected 24x24, got ${n.w}x${n.h}`);
        }
        if (n.radius !== '6px') {
          failures.push(`desktop_${scheme}.${k}: expected radius 6px, got ${n.radius}`);
        }
        if (n.svgW !== 12 || n.svgH !== 12) {
          failures.push(`desktop_${scheme}.${k}: expected svg 12x12, got ${n.svgW}x${n.svgH}`);
        }
        if (m.hover && m.hover.bg === n.bg) {
          failures.push(`desktop_${scheme}.${k}: :hover bg did not change (${n.bg})`);
        }
        if (m.focusVisible && m.focusVisible.outline.startsWith('0px none') && m.focusVisible.boxShadow === 'none') {
          failures.push(`desktop_${scheme}.${k}: :focus-visible has no ring`);
        }
      }

      const pairs = ['searchModal', 'daemon', 'llmFailure'].map((k) => {
        const bm = bDesk.metrics[k].normal;
        const am = aDesk.metrics[k].normal;
        return {
          label: k,
          before: bDesk.shots[k],
          after: aDesk.shots[k],
          meta: `before: ${bm.w}x${bm.h} r=${bm.radius} svg=${bm.svgW}x${bm.svgH} | after: ${am.w}x${am.h} r=${am.radius} svg=${am.svgW}x${am.svgH}`,
        };
      });
      await makeComparisonPng(
        browser,
        `Button Unify Comparison — Desktop (${scheme})`,
        pairs,
        join(OUT_DIR, `compare-desktop-${scheme}.png`),
      );

      const bMob = await runMobileCase(browser, beforeSrv.url, scheme);
      const aMob = await runMobileCase(browser, afterSrv.url, scheme);
      allMetrics[`mobile_${scheme}`] = { before: bMob.metrics, after: aMob.metrics, errors: aMob.errors };
      if (aMob.errors.length) failures.push(`mobile_${scheme} pageerrors: ${aMob.errors.join('; ')}`);

      const mobPairs = [{
        label: 'mobileCanvas (.mh-chrome-btn.g2-fab)',
        before: bMob.shots.mobileCanvas,
        after: aMob.shots.mobileCanvas,
        meta: `before: ${bMob.metrics.mobileFab.normal.w}x${bMob.metrics.mobileFab.normal.h} r=${bMob.metrics.mobileFab.normal.radius} | after: ${aMob.metrics.mobileFab.normal.w}x${aMob.metrics.mobileFab.normal.h} r=${aMob.metrics.mobileFab.normal.radius}`,
      }];
      if (bMob.shots.mobileModal && aMob.shots.mobileModal) {
        mobPairs.push({
          label: 'mobileModal (.nf-modal-close)',
          before: bMob.shots.mobileModal,
          after: aMob.shots.mobileModal,
          meta: `before: ${bMob.metrics.mobileModal.normal.w}x${bMob.metrics.mobileModal.normal.h} r=${bMob.metrics.mobileModal.normal.radius} | after: ${aMob.metrics.mobileModal.normal.w}x${aMob.metrics.mobileModal.normal.h} r=${aMob.metrics.mobileModal.normal.radius}`,
        });
      }
      await makeComparisonPng(
        browser,
        `Button Unify Comparison — Mobile (${scheme})`,
        mobPairs,
        join(OUT_DIR, `compare-mobile-${scheme}.png`),
      );
    }

    writeFileSync(join(OUT_DIR, 'metrics.json'), JSON.stringify(allMetrics, null, 2));
    console.log('Metrics written to', join(OUT_DIR, 'metrics.json'));
    if (failures.length) {
      console.error('FAILURES:\n' + failures.map((f) => '  - ' + f).join('\n'));
      process.exitCode = 1;
    } else {
      console.log('ALL E2E CHECKS PASSED (desktop/mobile x dark/light)');
    }
  } finally {
    await browser.close();
    await closeServer(beforeSrv.server);
    await closeServer(afterSrv.server);
    console.log(`Closed isolated HTTP servers (ports ${beforeSrv.port}, ${afterSrv.port})`);
  }
}

main().catch((e) => {
  console.error(e);
  process.exit(2);
});
