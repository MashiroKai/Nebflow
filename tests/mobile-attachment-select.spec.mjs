#!/usr/bin/env node
// mobile-attachment-select.spec.mjs — Regression suite for mobile attachment/image selection
// Covers:
//   M1 Main session mobile: persistent off-screen file input (not display:none), immediate chip & upload ready
//   M2 Main session mobile: re-selecting the exact same file triggers change a second time
//   M3 Main session mobile: empty MIME (`type: ''`) image file recognized by extension and attached
//   M4 Main session mobile: upload failure (HTTP 413/500) surfaces visible toast + error chip and does NOT lock subsequent selection
//   M5 Main session mobile: WS message / activeView mutation while picker is open does NOT lose attachment callback
//   M6 Friend/Group chat mobile (.fm-modal): file input not display:none, selects image, re-selects same file, handles empty MIME
//   E  Zero pageerror throughout
// Run: node tests/mobile-attachment-select.spec.mjs

import { chromium } from 'playwright';
import { createServer } from 'node:http';
import { readFileSync } from 'node:fs';
import { extname, join, resolve, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const WEB_DIR = resolve(HERE, '..', 'src', 'main', 'resources', 'web');
const PORT = Number(process.env.PORT || 8269);
const BASE = `http://127.0.0.1:${PORT}`;
const MIME = {
  '.html': 'text/html',
  '.js': 'text/javascript',
  '.css': 'text/css',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.json': 'application/json',
  '.woff2': 'font/woff2',
};
const PNG = Buffer.from(
  'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVQI12P4z8AAAAMBAQDJ/pLvAAAAAElFTkSuQmCC',
  'base64',
);

const server = createServer((req, res) => {
  const url = new URL(req.url, BASE);
  let p = decodeURIComponent(url.pathname);
  if (p === '/') p = '/index.html';
  const file = join(WEB_DIR, p);
  if (!file.startsWith(WEB_DIR)) { res.writeHead(403); res.end(); return; }
  let body;
  try { body = readFileSync(file); } catch { res.writeHead(404); res.end('not found'); return; }
  res.writeHead(200, { 'Content-Type': MIME[extname(file)] || 'application/octet-stream' });
  res.end(body);
});
await new Promise((r) => server.listen(PORT, '127.0.0.1', r));

let pass = 0;
let fail = 0;
const failures = [];
function ok(tag, name, cond, detail = '') {
  const line = `${cond ? 'PASS' : 'FAIL'}  [${tag}]  ${name}${detail ? '  — ' + detail : ''}`;
  console.log(line);
  if (cond) pass++; else { fail++; failures.push(line); }
}

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

const browser = await chromium.launch({ headless: true });

try {
  const ctx = await browser.newContext({
    viewport: { width: 390, height: 844 },
    hasTouch: true,
    isMobile: true,
  });
  await ctx.addInitScript(() => {
    localStorage.setItem('nebflow_token', 't');
    localStorage.setItem('neblink_token', 't');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('neblink_locale', 'zh-CN');
  });

  const page = await ctx.newPage();
  const errors = [];
  page.on('pageerror', (e) => errors.push(String(e.message || e).slice(0, 300)));

  let uploadMode = 'ok'; // 'ok' | 'fail-413'
  const uploadedNames = [];

  // Register catch-all /api/** FIRST so specific routes registered below take precedence in Playwright
  await page.route('**/api/**', (r) => r.fulfill({ json: {} }));
  await page.route('**/api/neblink/friends', (r) => r.fulfill({
    json: {
      friends: [
        { userId: 'friend-1', displayName: 'Alice', online: true },
      ],
    },
  }));
  await page.route('**/api/neblink/conversations', (r) => r.fulfill({
    json: {
      conversations: [
        {
          conversationId: 'conv-1',
          kind: 'direct',
          friend: { userId: 'friend-1', displayName: 'Alice', online: true },
          unreadCount: 0,
          updatedAt: Date.now(),
        },
      ],
    },
  }));
  await page.route('**/api/neblink/groups', (r) => r.fulfill({ json: { groups: [] } }));
  await page.route('**/api/neblink/devices', (r) => r.fulfill({ json: { devices: [] } }));
  await page.route('**/api/uploads/single*', async (route) => {
    const reqUrl = new URL(route.request().url());
    const name = reqUrl.searchParams.get('name') || 'file';
    const mimeType = reqUrl.searchParams.get('mimeType') || '';
    if (uploadMode === 'fail-413') {
      await route.fulfill({
        status: 413,
        contentType: 'application/json',
        body: JSON.stringify({ ok: false, code: 'too_large', error: 'Payload Too Large' }),
      });
      return;
    }
    uploadedNames.push({ name, mimeType });
    await route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify({
        ok: true,
        uploadId: 'up-' + uploadedNames.length,
        path: `/uploads/sess-1/${name}`,
        resourceKey: name,
        name,
        mimeType,
        size: PNG.length,
        sha256: 'abc123',
      }),
    });
  });

  let wsSock = null;
  await page.routeWebSocket(/\/ws/, (sock) => {
    wsSock = sock;
    sock.onMessage((raw) => {
      let m; try { m = JSON.parse(raw); } catch { return; }
      if (m.type === 'getHistory') {
        sock.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0 }));
      }
    });
    sock.send(JSON.stringify({ type: 'configData', configured: true, onboarding: 'done', models: [], defaults: {} }));
    sock.send(JSON.stringify({
      type: 'sessionList',
      sessions: [
        { id: 'sess-1', agentName: 'Stand', title: 'Mobile Chat', updatedAt: Date.now() },
        { id: 'sess-2', agentName: 'Stand', title: 'Other Chat', updatedAt: Date.now() - 1000 },
      ],
      activeId: 'sess-1',
      folders: [],
    }));
  });

  await page.goto(BASE + '/index.html');
  await page.waitForSelector('#attach-btn', { timeout: 10000 });
  await sleep(400);

  // M1: Persistent off-screen file input inside #input-bar (not display:none)
  const mainInputInfo = await page.evaluate(() => {
    const inp = document.querySelector('#input-bar input[type="file"]');
    if (!inp) return { exists: false };
    return {
      exists: true,
      display: getComputedStyle(inp).display,
      multiple: inp.multiple,
    };
  });
  ok('M1', 'Main chat has persistent off-screen file input (not display:none)',
    mainInputInfo.exists && mainInputInfo.display !== 'none' && mainInputInfo.multiple,
    JSON.stringify(mainInputInfo));

  // Select first image in main chat
  await page.setInputFiles('#input-bar input[type="file"]', {
    name: 'photo1.png',
    mimeType: 'image/png',
    buffer: PNG,
  });
  await page.waitForSelector('#attachment-preview .att-thumb-wrap', { timeout: 5000 });
  await sleep(250);
  const count1 = await page.locator('#attachment-preview .att-thumb-wrap').count();
  ok('M1', 'Main chat image selection renders chip & uploads', count1 === 1 && uploadedNames.length === 1, `chips=${count1}, uploads=${uploadedNames.length}`);

  // M2: Re-selecting the exact same file triggers change a second time
  await page.setInputFiles('#input-bar input[type="file"]', {
    name: 'photo1.png',
    mimeType: 'image/png',
    buffer: PNG,
  });
  await sleep(250);
  const count2 = await page.locator('#attachment-preview .att-thumb-wrap').count();
  ok('M2', 'Re-selecting exact same file triggers change a second time', count2 === 2, `chips=${count2}`);

  // M3: Empty MIME image file (`mimeType: ''`) is recognized as image by extension
  await page.evaluate(() => {
    const inp = document.querySelector('#input-bar input[type="file"]');
    const dt = new DataTransfer();
    const bytes = new Uint8Array([137, 80, 78, 71, 13, 10, 26, 10]);
    const file = new File([bytes], 'camera_pic.jpg', { type: '' });
    dt.items.add(file);
    inp.files = dt.files;
    inp.dispatchEvent(new Event('change', { bubbles: true }));
  });
  await sleep(250);
  const count3 = await page.locator('#attachment-preview .att-thumb-wrap').count();
  const lastUploaded = uploadedNames[uploadedNames.length - 1];
  ok('M3', 'Empty MIME image file inferred as image/jpeg and attached',
    count3 === 3 && lastUploaded && lastUploaded.name === 'camera_pic.jpg' && lastUploaded.mimeType === 'image/jpeg',
    JSON.stringify({ count3, lastUploaded }));

  // M4: Upload failure surfaces visible toast + error chip, and does NOT lock subsequent selection
  uploadMode = 'fail-413';
  await page.setInputFiles('#input-bar input[type="file"]', {
    name: 'too-big.png',
    mimeType: 'image/png',
    buffer: PNG,
  });
  await sleep(300);
  const failState = await page.evaluate(() => {
    const errChips = document.querySelectorAll('#attachment-preview .att-upload-error').length;
    const toastText = Array.from(document.querySelectorAll('.toast, #toast, .nf-toast, [role="alert"], .att-error'))
      .map((el) => el.textContent || '')
      .join(' | ');
    return { errChips, toastText };
  });
  ok('M4', 'Upload failure shows visible error toast and error chip',
    failState.errChips >= 1 && failState.toastText.includes('Payload Too Large'),
    JSON.stringify(failState));

  // Verify subsequent selection works after failure (not locked!)
  uploadMode = 'ok';
  await page.setInputFiles('#input-bar input[type="file"]', {
    name: 'recover.png',
    mimeType: 'image/png',
    buffer: PNG,
  });
  await sleep(300);
  const countAfterRecover = await page.locator('#attachment-preview .att-thumb-wrap').count();
  ok('M4', 'Subsequent selection works after upload failure (no lock)', countAfterRecover === 5, `chips=${countAfterRecover}`);

  // M5: WS session/message event arriving while picker is open does NOT lose callback
  await page.click('#attach-btn').catch(() => {});
  if (wsSock) {
    wsSock.send(JSON.stringify({ type: 'chatDelta', sessionId: 'sess-2', text: 'bg ping' }));
    wsSock.send(JSON.stringify({ type: 'chatEnd', sessionId: 'sess-2' }));
  }
  await sleep(100);
  await page.setInputFiles('#input-bar input[type="file"]', {
    name: 'after-ws.png',
    mimeType: 'image/png',
    buffer: PNG,
  });
  await sleep(300);
  const countAfterWs = await page.locator('#attachment-preview .att-thumb-wrap').count();
  ok('M5', 'WS background event during selection does not lose attachment callback', countAfterWs === 6, `chips=${countAfterWs}`);

  // M6: Friend/Group chat (.fm-modal) mobile attachment selection
  // Open friends/messages drawer or modal via exported helper or UI
  const fmOpened = await page.evaluate(async () => {
    const mod = await import('/js/messages.js');
    if (typeof mod.openMessagesModal === 'function') {
      await mod.openMessagesModal();
    }
    const row = document.querySelector('.fm-conv-row, [data-conv-id="conv-1"]');
    if (row) row.click();
    return !!document.querySelector('.fm-modal input[type="file"]');
  });
  if (fmOpened) {
    const fmInputDisplay = await page.evaluate(() => {
      const inp = document.querySelector('.fm-modal input[type="file"]');
      return inp ? getComputedStyle(inp).display : 'missing';
    });
    ok('M6', 'Friend chat file input is attached and not display:none', fmInputDisplay !== 'none' && fmInputDisplay !== 'missing', `display=${fmInputDisplay}`);

    await page.setInputFiles('.fm-modal input[type="file"]', {
      name: 'dm1.png',
      mimeType: 'image/png',
      buffer: PNG,
    });
    await sleep(150);
    await page.setInputFiles('.fm-modal input[type="file"]', {
      name: 'dm1.png',
      mimeType: 'image/png',
      buffer: PNG,
    });
    await sleep(150);
    await page.evaluate(() => {
      const inp = document.querySelector('.fm-modal input[type="file"]');
      const dt = new DataTransfer();
      dt.items.add(new File([new Uint8Array([137, 80, 78, 71])], 'dm-empty-mime.jpg', { type: '' }));
      inp.files = dt.files;
      inp.dispatchEvent(new Event('change', { bubbles: true }));
    });
    await sleep(150);
    const fmCount = await page.locator('.fm-modal .fm-att-strip .att-thumb-wrap').count();
    ok('M6', 'Friend chat selects image, re-selects same file, and handles empty MIME', fmCount === 3, `fmChips=${fmCount}`);
  } else {
    // Fallback: test buildFmComposer directly in page context
    const fmDirect = await page.evaluate(async () => {
      const { buildFmComposer } = await import('/js/messages/fmComposer.js');
      const queued = [];
      const comp = buildFmComposer({
        canAttach: true,
        onSend: () => {},
        onFiles: (files) => { queued.push(...files); comp.queueFiles(files); },
      });
      document.body.appendChild(comp.bar);
      const inp = comp.bar.querySelector('input[type="file"]');
      const display = inp ? getComputedStyle(inp).display : 'missing';
      const trigger = (name, type) => {
        const dt = new DataTransfer();
        dt.items.add(new File([new Uint8Array([137, 80, 78, 71])], name, { type }));
        inp.files = dt.files;
        inp.dispatchEvent(new Event('change', { bubbles: true }));
      };
      trigger('dm1.png', 'image/png');
      trigger('dm1.png', 'image/png');
      trigger('dm-empty.jpg', '');
      const chips = comp.attStrip.querySelectorAll('.att-thumb-wrap').length;
      comp.bar.remove();
      return { display, queuedLen: queued.length, chips };
    });
    ok('M6', 'fmComposer file input not display:none, re-selects same file, handles empty MIME',
      fmDirect.display !== 'none' && fmDirect.queuedLen === 3 && fmDirect.chips === 3,
      JSON.stringify(fmDirect));
  }

  ok('E', 'Zero pageerror throughout mobile attachment tests', errors.length === 0, errors.join(' | '));
} finally {
  await browser.close();
  server.close();
}

console.log(`\nSummary: ${pass} passed, ${fail} failed`);
if (fail > 0) {
  console.error('Failures:\n' + failures.join('\n'));
  process.exit(1);
}
