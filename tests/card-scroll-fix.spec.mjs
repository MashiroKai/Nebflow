// card-scroll-fix.spec.mjs — Verify Card local horizontal scroll + no inner vertical scroll conflict
// Covers Desktop (1280x800) and Mobile (390x844, hasTouch: true) on real index.html.
//
// Run: node tests/card-scroll-fix.spec.mjs
// Optional env: PORT=8138, CARD_SCROLL_SHOTS_DIR=<dir>

import { chromium } from 'playwright';
import { readFileSync, mkdirSync } from 'node:fs';
import { createServer } from 'node:http';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { installTicketMock } from './nf-ticket-mock.mjs';

const HERE = dirname(fileURLToPath(import.meta.url));
const WEB_DIR = resolve(HERE, '../src/main/resources/web');
const PORT = Number(process.env.PORT || 8138);
const BASE = `http://127.0.0.1:${PORT}`;
const SHOTS_DIR = process.env.CARD_SCROLL_SHOTS_DIR || '';
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
if (SHOTS_DIR) mkdirSync(SHOTS_DIR, { recursive: true });

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.woff2': 'font/woff2',
  '.woff': 'font/woff',
};

const server = createServer((req, res) => {
  const url = new URL(req.url, BASE);
  let p = decodeURIComponent(url.pathname);
  if (p === '/') p = '/index.html';
  const file = join(WEB_DIR, p);
  if (!file.startsWith(WEB_DIR)) { res.writeHead(403); res.end(); return; }
  try {
    const body = readFileSync(file);
    res.writeHead(200, { 'Content-Type': MIME[file.slice(file.lastIndexOf('.'))] || 'application/octet-stream' });
    res.end(body);
  } catch {
    res.writeHead(404); res.end('not found');
  }
});
await new Promise((r) => server.listen(PORT, '127.0.0.1', r));

let pass = 0, fail = 0;
const failures = [];
function ok(name, cond, extra = '') {
  if (cond) { pass++; console.log(`PASS  ${name}`); }
  else { fail++; failures.push(name); console.log(`FAIL  ${name}${extra ? '  — ' + extra : ''}`); }
}

const TEST_CARD_HTML = `
<style>
  /* Hostile styles attempting to force 100vh and internal vertical scroll */
  html, body { height: 100vh !important; overflow-y: auto !important; }
  .card-body { padding: 14px; font-family: -apple-system, sans-serif; }
  .inner-vscroll { max-height: 140px; overflow-y: auto; border: 1px solid var(--color-border, #ccc); padding: 8px; margin-bottom: 12px; }
  table.wide-tbl { border-collapse: collapse; font-size: 13px; }
  table.wide-tbl th, table.wide-tbl td { border: 1px solid var(--color-border, #ccc); padding: 8px 14px; white-space: nowrap; }
  pre.wide-pre { padding: 10px; background: var(--color-surface, #f5f5f5); border-radius: 6px; font-size: 12px; }
  .wide-block { width: 920px; height: 48px; background: linear-gradient(90deg, #3b82f6, #10b981); color: #fff; display: flex; align-items: center; padding: 0 12px; border-radius: 6px; margin-top: 10px; }
  .tab-panel { display: none; margin-top: 10px; padding: 10px; border: 1px dashed var(--color-border, #aaa); }
  .tab-panel.active { display: block; }
</style>
<div class="card-body">
  <h3>Card Scroll & Table Verification</h3>
  <div class="inner-vscroll" id="inner-box">
    <p>Paragraph 1 inside formerly constrained box.</p>
    <p>Paragraph 2 inside formerly constrained box.</p>
    <p>Paragraph 3 inside formerly constrained box.</p>
    <p>Paragraph 4 inside formerly constrained box.</p>
    <p>Paragraph 5 inside formerly constrained box.</p>
    <p>Paragraph 6 inside formerly constrained box.</p>
  </div>

  <table class="wide-tbl" id="wide-table">
    <thead>
      <tr>
        <th>Entry</th><th>Data Source</th><th>Retrieval Mode</th><th>Scoring</th><th>Latency</th><th>Owner</th><th>Rightmost Column</th>
      </tr>
    </thead>
    <tbody>
      <tr><td>TaskSearch</td><td>tasks-v2 + delegate</td><td>embedding cosine + token overlap</td><td>BM25 + decay</td><td>12ms</td><td>Engine</td><td>END_MARKER_COL_1</td></tr>
      <tr><td>StructuredMemory</td><td>structured-memory.db</td><td>keyword + entity + freshness</td><td>hybrid</td><td>8ms</td><td>Memory</td><td>END_MARKER_COL_2</td></tr>
      <tr><td>ConversationSearch</td><td>memory.db</td><td>FTS5 bigram BM25</td><td>tau=30d</td><td>15ms</td><td>Recall</td><td>END_MARKER_COL_3</td></tr>
    </tbody>
  </table>

  <div class="pre-existing-wrap" style="overflow-x:auto; margin-top:10px;">
    <table class="wide-tbl" id="prewrapped-table">
      <tr><th>A</th><th>B</th><th>C</th><th>D</th><th>E</th><th>F</th><th>G</th><th>H</th></tr>
      <tr><td>111111</td><td>222222</td><td>333333</td><td>444444</td><td>555555</td><td>666666</td><td>777777</td><td>888888</td></tr>
    </table>
  </div>

  <pre class="wide-pre" id="wide-pre">const veryLongLineForHorizontalScrollVerification = "ABCDEFGHIJKLMNOPQRSTUVWXYZ_0123456789_ABCDEFGHIJKLMNOPQRSTUVWXYZ_0123456789_END";</pre>

  <div class="wide-block" id="wide-block">Standalone wide block (920px) — should scroll locally</div>

  <div style="margin-top:12px;">
    <button type="button" id="btn-tall" onclick="document.getElementById('tab-tall').classList.add('active');document.getElementById('tab-short').classList.remove('active');">Tall Tab</button>
    <button type="button" id="btn-short" onclick="document.getElementById('tab-short').classList.add('active');document.getElementById('tab-tall').classList.remove('active');">Short Tab</button>
  </div>
  <div id="tab-short" class="tab-panel active">Short tab content</div>
  <div id="tab-tall" class="tab-panel">
    <div style="height:260px;display:flex;align-items:center;justify-content:center;background:rgba(59,130,246,0.1);">Expanded tall tab content (260px)</div>
  </div>
</div>
`;

async function bootAndRenderCard(browser, { width, height, hasTouch }) {
  const context = await browser.newContext({ viewport: { width, height }, hasTouch });
  const page = await context.newPage();

  await page.addInitScript(() => {
    window.WebSocket = class MockWS {
      constructor() {
        this.readyState = 1;
        setTimeout(() => this.onopen && this.onopen(), 10);
      }
      send() {}
      close() {}
    };
  });
  await installTicketMock(page);
  await page.goto(BASE + '/', { waitUntil: 'domcontentloaded' });
  await page.waitForFunction(() => Boolean(document.querySelector('#chat')), { timeout: 10000 });
  if (width <= 768) {
    await page.waitForFunction(() => document.body.classList.contains('mobile-layer'), { timeout: 10000 });
    await page.evaluate(async () => {
      const { pushPage } = await import('/js/mobile/navController.js');
      pushPage('chat');
    });
  }
  await sleep(300);

  await page.evaluate(async (cardHtml) => {
    const { renderWithRegistry } = await import('/js/cardRegistry.js');
    const chat = document.querySelector('#chat');
    chat.innerHTML = '';

    // Add filler messages above and below so #chat is genuinely scrollable
    for (let i = 0; i < 6; i++) {
      const filler = document.createElement('div');
      filler.className = 'row';
      filler.innerHTML = `<div class="bubble ai" style="padding:16px;margin:8px 0;">Filler message above #${i + 1}</div>`;
      chat.appendChild(filler);
    }

    const cardRow = document.createElement('div');
    cardRow.className = 'row card-content';
    const host = document.createElement('div');
    cardRow.appendChild(host);
    chat.appendChild(cardRow);

    renderWithRegistry(host, { html: cardHtml, title: 'ScrollTest' }, 'Card');

    for (let i = 0; i < 12; i++) {
      const filler = document.createElement('div');
      filler.className = 'row';
      filler.innerHTML = `<div class="bubble ai" style="padding:20px;margin:8px 0;">Filler message below #${i + 1}</div>`;
      chat.appendChild(filler);
    }
    chat.scrollTop = 0;
  }, TEST_CARD_HTML);

  // Wait for lazy srcdoc + height measurement
  const iframeHandle = await page.waitForSelector('iframe.html-card-iframe[srcdoc]', { timeout: 10000 });
  await page.waitForFunction(() => {
    const f = document.querySelector('iframe.html-card-iframe');
    return f && parseInt(f.style.height || '0', 10) > 100 && f.style.opacity === '1';
  }, { timeout: 10000 });
  await sleep(300);

  return { context, page, iframeHandle };
}

const browser = await chromium.launch({ headless: true });

try {
  // ===== 1. Desktop (1280x800) =====
  {
    const { context, page } = await bootAndRenderCard(browser, { width: 1280, height: 800, hasTouch: false });

    const metrics = await page.evaluate(() => {
      const iframe = document.querySelector('iframe.html-card-iframe');
      const doc = iframe.contentDocument;
      const htmlCS = getComputedStyle(doc.documentElement);
      const bodyCS = getComputedStyle(doc.body);
      const innerBox = doc.getElementById('inner-box');
      const innerCS = getComputedStyle(innerBox);
      const wideTable = doc.getElementById('wide-table');
      const tableWrap = wideTable.parentElement;
      const pre = doc.getElementById('wide-pre');
      const preWrap = pre.parentElement;
      const preWrappedTable = doc.getElementById('prewrapped-table');
      const wideBlock = doc.getElementById('wide-block');
      const wideBlockWrap = wideBlock.parentElement;
      return {
        iframeH: parseInt(iframe.style.height, 10),
        htmlOverflowX: htmlCS.overflowX,
        htmlOverflowY: htmlCS.overflowY,
        bodyOverflowX: bodyCS.overflowX,
        bodyOverflowY: bodyCS.overflowY,
        docScrollW: doc.documentElement.scrollWidth,
        docClientW: doc.documentElement.clientWidth,
        bodyScrollH: doc.body.scrollHeight,
        innerOverflowY: innerCS.overflowY,
        innerScrollH: innerBox.scrollHeight,
        innerClientH: innerBox.clientHeight,
        tableWrapped: tableWrap.classList.contains('nf-card-hscroll'),
        tableWrapOverflowX: getComputedStyle(tableWrap).overflowX,
        tableCanScrollX: tableWrap.scrollWidth > tableWrap.clientWidth,
        preWrapped: preWrap.classList.contains('nf-card-hscroll'),
        preWrappedNoDouble: !preWrappedTable.parentElement.classList.contains('nf-card-hscroll'),
        wideBlockWrapped: wideBlockWrap.classList.contains('nf-card-hscroll'),
      };
    });

    ok('Desktop: html/body overflow-x hidden', metrics.htmlOverflowX === 'hidden' && metrics.bodyOverflowX === 'hidden', JSON.stringify(metrics));
    ok('Desktop: html/body overflow-y hidden', metrics.htmlOverflowY === 'hidden' && metrics.bodyOverflowY === 'hidden', JSON.stringify(metrics));
    ok('Desktop: no whole-card horizontal overflow', metrics.docScrollW <= metrics.docClientW + 1, `${metrics.docScrollW} <= ${metrics.docClientW}`);
    ok('Desktop: inner vertical scroll box expanded (no inner scrollbar)', metrics.innerOverflowY === 'visible' && metrics.innerScrollH <= metrics.innerClientH + 2, JSON.stringify(metrics));
    ok('Desktop: wide table wrapped in .nf-card-hscroll', metrics.tableWrapped && metrics.tableWrapOverflowX === 'auto', JSON.stringify(metrics));
    ok('Desktop: wide pre wrapped in .nf-card-hscroll', metrics.preWrapped, JSON.stringify(metrics));
    ok('Desktop: pre-existing overflow-x:auto wrapper not double-wrapped', metrics.preWrappedNoDouble, JSON.stringify(metrics));
    ok('Desktop: wide standalone block wrapped in .nf-card-hscroll', metrics.wideBlockWrapped, JSON.stringify(metrics));

    // Dynamic tab expand/collapse height sync
    const hBefore = metrics.iframeH;
    const frame = page.frameLocator('iframe.html-card-iframe');
    await frame.locator('#btn-tall').click();
    await sleep(250);
    const hTall = await page.evaluate(() => parseInt(document.querySelector('iframe.html-card-iframe').style.height, 10));
    ok('Desktop: dynamic tab expand grows iframe height', hTall > hBefore + 150, `${hBefore} -> ${hTall}`);

    await frame.locator('#btn-short').click();
    await sleep(250);
    const hShort = await page.evaluate(() => parseInt(document.querySelector('iframe.html-card-iframe').style.height, 10));
    ok('Desktop: dynamic tab collapse shrinks iframe height', hShort < hTall - 150, `${hTall} -> ${hShort}`);

    // Desktop mouse wheel over iframe scrolls outer #chat
    const chatBeforeWheel = await page.evaluate(() => {
      const c = document.querySelector('#chat');
      const f = document.querySelector('iframe.html-card-iframe');
      f.scrollIntoView({ block: 'start' });
      return { top: c.scrollTop, sh: c.scrollHeight, ch: c.clientHeight };
    });
    await sleep(50);
    const box = await page.locator('iframe.html-card-iframe').boundingBox();
    const wx = box.x + box.width / 2;
    const wy = Math.max(80, Math.min(box.y + 120, 400));
    await page.mouse.move(wx, wy);
    await page.mouse.wheel(0, 320);
    await sleep(150);
    const chatAfterWheel = await page.evaluate(() => document.querySelector('#chat').scrollTop);
    ok('Desktop: wheel over card iframe scrolls outer #chat', chatAfterWheel > chatBeforeWheel.top + 100, `before=${chatBeforeWheel.top}, after=${chatAfterWheel}, sh=${chatBeforeWheel.sh}, ch=${chatBeforeWheel.ch}`);

    if (SHOTS_DIR) {
      await page.evaluate(() => { document.querySelector('#chat').scrollTop = 180; });
      await sleep(100);
      await page.screenshot({ path: join(SHOTS_DIR, 'desktop-card-wide-table.png') });
    }
    await context.close();
  }

  // ===== 2. Mobile (390x844, hasTouch: true) =====
  {
    const { context, page } = await bootAndRenderCard(browser, { width: 390, height: 844, hasTouch: true });

    const mMetrics = await page.evaluate(() => {
      const iframe = document.querySelector('iframe.html-card-iframe');
      const doc = iframe.contentDocument;
      const wideTable = doc.getElementById('wide-table');
      const tableWrap = wideTable.parentElement;
      const wrapCS = getComputedStyle(tableWrap);
      tableWrap.scrollLeft = 220;
      return {
        docScrollW: doc.documentElement.scrollWidth,
        docClientW: doc.documentElement.clientWidth,
        tableWrapped: tableWrap.classList.contains('nf-card-hscroll'),
        tableCanScrollX: tableWrap.scrollWidth > tableWrap.clientWidth + 50,
        tableScrollLeft: tableWrap.scrollLeft,
        wrapTouchAction: wrapCS.touchAction,
        bodyTouchAction: getComputedStyle(doc.body).touchAction,
        bodyOverflowY: getComputedStyle(doc.body).overflowY,
      };
    });

    ok('Mobile: no whole-card horizontal overflow at 390px', mMetrics.docScrollW <= mMetrics.docClientW + 1, `${mMetrics.docScrollW} <= ${mMetrics.docClientW}`);
    ok('Mobile: wide table has local horizontal scroll', mMetrics.tableWrapped && mMetrics.tableCanScrollX && mMetrics.tableScrollLeft > 100, JSON.stringify(mMetrics));
    ok('Mobile: touch-action pan-x pan-y on table wrap & pan-y on body', mMetrics.wrapTouchAction.includes('pan-x') && mMetrics.wrapTouchAction.includes('pan-y') && mMetrics.bodyTouchAction.includes('pan-y'), JSON.stringify(mMetrics));
    ok('Mobile: body overflow-y hidden', mMetrics.bodyOverflowY === 'hidden', JSON.stringify(mMetrics));

    if (SHOTS_DIR) {
      await page.evaluate(() => {
        const f = document.querySelector('iframe.html-card-iframe');
        const c = document.querySelector('#chat');
        const tbl = f.contentDocument.getElementById('wide-table');
        const fRect = f.getBoundingClientRect();
        const tRect = tbl.getBoundingClientRect();
        c.scrollTop += (fRect.top + tRect.top) - 180;
      });
      await sleep(150);
      await page.screenshot({ path: join(SHOTS_DIR, 'mobile-card-wide-table.png') });
    }

    // Mobile vertical touch swipe inside the card iframe scrolls outer #chat
    await page.evaluate(() => { document.querySelector('#chat').scrollTop = 0; });
    await sleep(100);
    const box = await page.locator('iframe.html-card-iframe').boundingBox();
    const cx = Math.round(box.x + box.width / 2);
    const startY = Math.round(Math.min(box.y + 160, 700));
    await page.evaluate(({ x, y0 }) => {
      const iframe = document.querySelector('iframe.html-card-iframe');
      const doc = iframe.contentDocument;
      const rect = iframe.getBoundingClientRect();
      const localX = x - rect.left;
      const localY = y0 - rect.top;
      const target = doc.elementFromPoint(localX, localY) || doc.body;
      const makeTouch = (y) => new doc.defaultView.Touch({ identifier: 1, target, clientX: localX, clientY: y });
      target.dispatchEvent(new doc.defaultView.TouchEvent('touchstart', { bubbles: true, cancelable: true, touches: [makeTouch(localY)], targetTouches: [makeTouch(localY)], changedTouches: [makeTouch(localY)] }));
      for (let step = 1; step <= 6; step++) {
        const ny = localY - step * 35;
        target.dispatchEvent(new doc.defaultView.TouchEvent('touchmove', { bubbles: true, cancelable: true, touches: [makeTouch(ny)], targetTouches: [makeTouch(ny)], changedTouches: [makeTouch(ny)] }));
      }
      target.dispatchEvent(new doc.defaultView.TouchEvent('touchend', { bubbles: true, cancelable: true, touches: [], targetTouches: [], changedTouches: [makeTouch(localY - 210)] }));
    }, { x: cx, y0: startY });
    await sleep(150);

    const chatAfterTouch = await page.evaluate(() => document.querySelector('#chat').scrollTop);
    ok('Mobile: vertical touch swipe inside card iframe scrolls outer #chat', chatAfterTouch > 100, `chat.scrollTop=${chatAfterTouch}`);

    if (SHOTS_DIR) {
      await page.screenshot({ path: join(SHOTS_DIR, 'mobile-card-outer-scroll.png') });
    }

    await context.close();
  }
} finally {
  await browser.close();
  server.close();
}

console.log(`\nSummary: ${pass} passed, ${fail} failed`);
if (fail > 0) {
  console.error('Failed:', failures.join(', '));
  process.exit(1);
}
