// pop-white-temp-loading.spec.mjs — 回归测试：
// 1) 4 图 Pop 叠卡（1 张 inlined data: + 3 张 referenced /api/nf-file）逐张切换、逆向切换、展开，
//    每张 img.complete && naturalWidth > 0 且实际渲染像素非纯白（回归第 4 张白图 bug）。
// 2) 新建临时会话并切入，顶部不存在残留「加载中」元素/文本（回归临时会话顶部一直加载中 bug）。
// 双端：桌面 (1280×800) + 手机 (390×844)，并留档实拍截图至 evidence 目录。

import { test, expect } from '@playwright/test';
import { createServer } from 'node:http';
import { readFileSync, mkdirSync, writeFileSync } from 'node:fs';
import { join, dirname, extname, normalize, sep } from 'node:path';
import { fileURLToPath } from 'node:url';
import crypto from 'node:crypto';
import zlib from 'node:zlib';

const HERE = dirname(fileURLToPath(import.meta.url));
const REPO_ROOT = join(HERE, '..');
const WEB = join(REPO_ROOT, 'src', 'main', 'resources', 'web');
const EVIDENCE_DIR = process.env.EVIDENCE_DIR
  || 'D:/stand/stand/.stand/tmp/pop-white-temp-loading-20261209/evidence';

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.ico': 'image/x-icon',
  '.json': 'application/json; charset=utf-8',
  '.woff2': 'font/woff2',
  '.woff': 'font/woff',
  '.ttf': 'font/ttf',
};

function makePng(w, h, rgba) {
  const crcTable = new Uint32Array(256);
  for (let n = 0; n < 256; n++) {
    let c = n;
    for (let k = 0; k < 8; k++) c = (c & 1) ? (0xedb88320 ^ (c >>> 1)) : (c >>> 1);
    crcTable[n] = c >>> 0;
  }
  const crc32 = (buf) => {
    let c = 0xffffffff;
    for (let i = 0; i < buf.length; i++) c = crcTable[(c ^ buf[i]) & 0xff] ^ (c >>> 8);
    return (c ^ 0xffffffff) >>> 0;
  };
  const chunk = (type, data) => {
    const len = Buffer.alloc(4);
    len.writeUInt32BE(data.length, 0);
    const body = Buffer.concat([Buffer.from(type, 'ascii'), data]);
    const crc = Buffer.alloc(4);
    crc.writeUInt32BE(crc32(body), 0);
    return Buffer.concat([len, body, crc]);
  };
  const ihdr = Buffer.alloc(13);
  ihdr.writeUInt32BE(w, 0);
  ihdr.writeUInt32BE(h, 4);
  ihdr[8] = 8; // bit depth
  ihdr[9] = 6; // RGBA
  const raw = Buffer.alloc((1 + w * 4) * h);
  for (let y = 0; y < h; y++) {
    const rowStart = y * (1 + w * 4);
    raw[rowStart] = 0;
    for (let x = 0; x < w; x++) {
      raw.set(rgba, rowStart + 1 + x * 4);
    }
  }
  return Buffer.concat([
    Buffer.from([137, 80, 78, 71, 13, 10, 26, 10]),
    chunk('IHDR', ihdr),
    chunk('IDAT', zlib.deflateSync(raw)),
    chunk('IEND', Buffer.alloc(0)),
  ]);
}

/** Decode a PNG buffer (8-bit RGB or RGBA) and return the center pixel [r, g, b]. */
function readCenterPngRgb(pngBuf) {
  let pos = 8;
  let width = 0;
  let height = 0;
  let colorType = 6;
  const idatParts = [];
  while (pos + 8 <= pngBuf.length) {
    const len = pngBuf.readUInt32BE(pos);
    const type = pngBuf.subarray(pos + 4, pos + 8).toString('ascii');
    const data = pngBuf.subarray(pos + 8, pos + 8 + len);
    if (type === 'IHDR') {
      width = data.readUInt32BE(0);
      height = data.readUInt32BE(4);
      colorType = data[9];
    } else if (type === 'IDAT') {
      idatParts.push(data);
    } else if (type === 'IEND') {
      break;
    }
    pos += 12 + len;
  }
  const bpp = colorType === 6 ? 4 : 3;
  const stride = width * bpp;
  const raw = zlib.inflateSync(Buffer.concat(idatParts));
  const recon = Buffer.alloc(height * stride);
  const paeth = (a, b, c) => {
    const p = a + b - c;
    const pa = Math.abs(p - a);
    const pb = Math.abs(p - b);
    const pc = Math.abs(p - c);
    return pa <= pb && pa <= pc ? a : (pb <= pc ? b : c);
  };
  for (let y = 0; y < height; y++) {
    const filter = raw[y * (1 + stride)];
    const rowIn = y * (1 + stride) + 1;
    const rowOut = y * stride;
    for (let i = 0; i < stride; i++) {
      const x = raw[rowIn + i];
      const a = i >= bpp ? recon[rowOut + i - bpp] : 0;
      const b = y > 0 ? recon[rowOut - stride + i] : 0;
      const c = (y > 0 && i >= bpp) ? recon[rowOut - stride + i - bpp] : 0;
      let val = x;
      if (filter === 1) val = (x + a) & 0xff;
      else if (filter === 2) val = (x + b) & 0xff;
      else if (filter === 3) val = (x + ((a + b) >> 1)) & 0xff;
      else if (filter === 4) val = (x + paeth(a, b, c)) & 0xff;
      recon[rowOut + i] = val;
    }
  }
  const cx = Math.floor(width / 2);
  const cy = Math.floor(height / 2);
  const off = cy * stride + cx * bpp;
  return [recon[off], recon[off + 1], recon[off + 2]];
}

const COLORS = [
  { name: 'red', rgba: [229, 57, 53, 255] },
  { name: 'green', rgba: [67, 160, 71, 255] },
  { name: 'blue', rgba: [30, 136, 229, 255] },
  { name: 'orange', rgba: [251, 140, 0, 255] },
];

const PNGS = COLORS.map((c) => makePng(48, 48, c.rgba));

function startTestServer() {
  const files = new Map([
    ['/tmp/pop/card-1.png', PNGS[1]],
    ['/tmp/pop/card-2.png', PNGS[2]],
    ['/tmp/pop/card-3.png', PNGS[3]],
  ]);
  const tickets = new Map();
  let ticketSeq = 0;
  let createdTempSeq = 0;
  const shaCid = (buf) => crypto.createHash('sha256').update(buf).digest('hex').slice(0, 32);

  const server = createServer(async (req, res) => {
    const u = new URL(req.url || '/', 'http://127.0.0.1');
    const p = decodeURIComponent(u.pathname);

    if (p === '/api/bots') {
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({
        bots: [{ id: 'bot-1', name: 'TestBot', sessionId: 'bot-session-1', intro: 'test bot' }],
      }));
      return;
    }

    if (p === '/api/sessions' && req.method === 'POST') {
      const chunks = [];
      for await (const c of req) chunks.push(c);
      const body = JSON.parse(Buffer.concat(chunks).toString('utf8') || '{}');
      const id = `temp-sess-${++createdTempSeq}`;
      const now = Date.now();
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({
        id,
        name: body.name || '新对话',
        agentName: 'Nebula',
        sessionKind: body.sessionKind || 'temp',
        createdAt: now,
        updatedAt: now,
        hasUnread: false,
      }));
      return;
    }

    if (p === '/api/nf-ticket' && req.method === 'POST') {
      const chunks = [];
      for await (const c of req) chunks.push(c);
      const body = JSON.parse(Buffer.concat(chunks).toString('utf8') || '{}');
      const out = {};
      const rejected = [];
      for (const fp of (body.paths || [])) {
        const buf = files.get(fp);
        if (!buf) {
          rejected.push({ path: fp, reason: 'not-found' });
          continue;
        }
        const tok = `tk-${++ticketSeq}`;
        const exp = Date.now() + 60_000;
        tickets.set(tok, { path: fp, exp });
        out[fp] = { t: tok, exp, size: buf.length, cid: shaCid(buf) };
      }
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ tickets: out, rejected }));
      return;
    }

    if (p.startsWith('/api/nf-obj/')) {
      const cid = decodeURIComponent(p.split('/')[3] || '');
      for (const [, buf] of files) {
        if (shaCid(buf) === cid) {
          res.writeHead(200, { 'Content-Type': 'image/png', 'Cache-Control': 'private, max-age=300' });
          res.end(buf);
          return;
        }
      }
      res.writeHead(404);
      res.end('not found');
      return;
    }

    if (p === '/api/nf-file') {
      const fp = u.searchParams.get('path') || '';
      const tk = u.searchParams.get('ticket') || '';
      const rec = tickets.get(tk);
      if (!rec || rec.path !== fp) {
        res.writeHead(403, { 'Content-Type': 'text/plain' });
        res.end('invalid ticket');
        return;
      }
      const buf = files.get(fp);
      if (!buf) {
        res.writeHead(404);
        res.end('missing');
        return;
      }
      res.writeHead(200, { 'Content-Type': 'image/png', 'Cache-Control': 'no-store' });
      res.end(buf);
      return;
    }

    if (p.startsWith('/api/')) {
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end('{}');
      return;
    }

    const rel = p === '/' ? '/index.html' : p;
    const target = normalize(join(WEB, rel.replace(/^\/+/, '')));
    if (!target.startsWith(WEB + sep) && target !== WEB) {
      res.writeHead(403);
      res.end();
      return;
    }
    try {
      const body = readFileSync(target);
      res.writeHead(200, { 'Content-Type': MIME[extname(target)] || 'application/octet-stream' });
      res.end(body);
    } catch {
      res.writeHead(404);
      res.end('not found');
    }
  });

  return new Promise((resolve) => {
    server.listen(0, '127.0.0.1', () => resolve({ server, port: server.address().port }));
  });
}

async function bootApp(page, { history }) {
  const { server, port } = await startTestServer();
  page.once('close', () => {
    server.closeAllConnections?.();
    server.close();
  });

  await page.routeWebSocket(/\/ws/, (ws) => {
    const sendConfig = () => ws.send(JSON.stringify({
      type: 'configData',
      config: '{"features":{"bot":true}}',
      configured: true,
      onboarding: 'done',
      models: [],
      defaults: {},
    }));
    const sendSessions = () => ws.send(JSON.stringify({
      type: 'sessionList',
      sessions: [{
        id: 'main-sess-1',
        name: '主会话',
        agentName: 'Nebula',
        sessionKind: 'main',
      }],
      folders: [],
      activeId: 'main-sess-1',
    }));
    sendConfig();
    sendSessions();
    ws.onMessage((raw) => {
      let m;
      try { m = JSON.parse(raw); } catch { return; }
      if (m.type === 'ping') { ws.send(JSON.stringify({ type: 'pong' })); return; }
      if (m.type === 'getConfig') sendConfig();
      else if (m.type === 'getSessions' || m.type === 'listSessions') sendSessions();
      else if (m.type === 'getHistory') {
        ws.send(JSON.stringify({
          type: 'historyPage',
          sessionId: m.sessionId,
          messages: m.sessionId === 'main-sess-1' ? history : [],
          hasMore: false,
          offset: 0,
          total: m.sessionId === 'main-sess-1' ? history.length : 0,
        }));
      }
    });
  });

  await page.goto(`http://127.0.0.1:${port}/`);
  await page.waitForSelector('#input', { state: 'visible', timeout: 20000 });
}

async function swipeStack(page, stackView, direction = 1) {
  const box = await stackView.boundingBox();
  expect(box).toBeTruthy();
  const cx = box.x + box.width / 2;
  const cy = box.y + box.height / 2;
  const dx = direction > 0 ? -120 : 120;
  await page.mouse.move(cx, cy);
  await page.mouse.down();
  await page.mouse.move(cx + dx, cy, { steps: 8 });
  await page.mouse.up();
  await page.waitForTimeout(450);
}

function buildPop4History() {
  const now = Date.now();
  const inlinedDataUri = `data:image/png;base64,${PNGS[0].toString('base64')}`;
  const payload = '___POP_JSON___' + JSON.stringify({
    fileRefs: { inlined: 1, referenced: 3, failed: 0, omitted: 0 },
    warnings: [],
    notes: [],
    items: [
      { kind: 'image', name: 'card-0.png', src: inlinedDataUri, size: PNGS[0].length, ext: 'png' },
      { kind: 'image', name: 'card-1.png', path: '/tmp/pop/card-1.png', size: PNGS[1].length, ext: 'png' },
      { kind: 'image', name: 'card-2.png', path: '/tmp/pop/card-2.png', size: PNGS[2].length, ext: 'png' },
      { kind: 'image', name: 'card-3.png', path: '/tmp/pop/card-3.png', size: PNGS[3].length, ext: 'png' },
    ],
  });
  return [
    { type: 'user', text: '请用 Pop 展示 4 张图', timestamp: now - 10_000 },
    {
      type: 'tool',
      label: 'Pop("四图预览")',
      summary: '4 images delivered',
      isError: false,
      timestamp: now - 5_000,
      content: payload,
    },
  ];
}

const VIEWPORTS = [
  { name: 'desktop', viewport: { width: 1280, height: 800 } },
  { name: 'mobile', viewport: { width: 390, height: 844 } },
];

for (const vp of VIEWPORTS) {
  test.describe(`Pop 4-image & Temp Session Loading (${vp.name})`, () => {
    test.use({ viewport: vp.viewport });

    test(`4-image Pop stack (1 inlined + 3 referenced): all 4 cards render non-white pixels on swipe & expand (${vp.name})`, async ({ page }) => {
      mkdirSync(EVIDENCE_DIR, { recursive: true });
      const pageErrors = [];
      page.on('pageerror', (e) => pageErrors.push(String(e)));

      await bootApp(page, { history: buildPop4History() });
      if (vp.name === 'mobile') {
        await page.waitForFunction(() => document.body.classList.contains('mobile-layer'), null, { timeout: 10000 });
        await page.evaluate(() => import('/js/state.js').then((m) => m.uiBridge.focusMobileChatDock?.()));
        await page.waitForTimeout(250);
      }

      const stackView = page.locator('#chat .pop-stack-view').first();
      await stackView.waitFor({ state: 'visible', timeout: 15000 });
      await expect(stackView.locator('.media-layer')).toHaveCount(4);

      const assertFrontColor = async (expectedIdx) => {
        const frontImg = stackView.locator('.media-layer.layer-front img.pop-img');
        await expect(frontImg).toBeVisible();
        await frontImg.scrollIntoViewIfNeeded();
        await page.waitForFunction(
          () => {
            const img = document.querySelector('#chat .pop-stack-view .media-layer.layer-front img.pop-img');
            return img instanceof HTMLImageElement && img.complete && img.naturalWidth > 0;
          },
          null,
          { timeout: 10000 },
        );
        await page.waitForTimeout(100);
        const pngBuf = await frontImg.screenshot();
        const [r, g, b] = readCenterPngRgb(pngBuf);
        const [er, eg, eb] = COLORS[expectedIdx].rgba;
        if (Math.abs(r - er) + Math.abs(g - eg) + Math.abs(b - eb) >= 15) {
          const diag = await frontImg.evaluate((el) => {
            const rect = el.getBoundingClientRect();
            const hit = document.elementFromPoint(rect.left + rect.width / 2, rect.top + rect.height / 2);
            return { rect: { x: rect.x, y: rect.y, w: rect.width, h: rect.height }, hitTag: hit?.tagName, hitClass: hit?.className, hitId: hit?.id };
          });
          throw new Error(`card ${expectedIdx} color mismatch: got [${r},${g},${b}] expected [${er},${eg},${eb}], diag=${JSON.stringify(diag)}`);
        }
        expect([r, g, b], `card ${expectedIdx} must not be white [255,255,255]`).not.toEqual([255, 255, 255]);
      };

      // 0 -> 1 -> 2 -> 3 forward swipes
      await assertFrontColor(0);
      await swipeStack(page, stackView, 1);
      await assertFrontColor(1);
      await swipeStack(page, stackView, 1);
      await assertFrontColor(2);
      await swipeStack(page, stackView, 1);
      await assertFrontColor(3);

      // Save evidence screenshot of 4th card in front
      const shotStack = await page.screenshot();
      writeFileSync(join(EVIDENCE_DIR, `pop-4th-card-${vp.name}.png`), shotStack);

      // Also test backward swipe from 0 -> 3 directly
      await swipeStack(page, stackView, 1); // 3 -> 0
      await assertFrontColor(0);
      await swipeStack(page, stackView, -1); // 0 -> 3
      await assertFrontColor(3);

      // Expand stack and verify all 4 expanded cards render real non-white pixels
      const expandPill = page.locator('#chat .ds-media-stack__pill').first();
      await expandPill.scrollIntoViewIfNeeded();
      await expandPill.click();
      const expandedImgs = page.locator('#chat .pop-expand-view.show .pop-expanded-card img.pop-img');
      await expect(expandedImgs).toHaveCount(4);
      for (let i = 0; i < 4; i++) {
        const img = expandedImgs.nth(i);
        await img.scrollIntoViewIfNeeded();
        await page.waitForFunction(
          (idx) => {
            const el = document.querySelectorAll('#chat .pop-expand-view.show .pop-expanded-card img.pop-img')[idx];
            return el instanceof HTMLImageElement && el.complete && el.naturalWidth > 0;
          },
          i,
          { timeout: 10000 },
        );
        const pngBuf = await img.screenshot();
        const [r, g, b] = readCenterPngRgb(pngBuf);
        const [er, eg, eb] = COLORS[i].rgba;
        expect([r, g, b], `expanded card ${i} must not be white`).not.toEqual([255, 255, 255]);
        expect(Math.abs(r - er) + Math.abs(g - eg) + Math.abs(b - eb)).toBeLessThan(15);
      }

      const shotExpanded = await page.screenshot();
      writeFileSync(join(EVIDENCE_DIR, `pop-4-expanded-${vp.name}.png`), shotExpanded);
      expect(pageErrors).toEqual([]);
    });

    test(`New temp session has no stuck "加载中" indicator at top (${vp.name})`, async ({ page }) => {
      mkdirSync(EVIDENCE_DIR, { recursive: true });
      const pageErrors = [];
      page.on('pageerror', (e) => pageErrors.push(String(e)));

      await bootApp(page, { history: [] });

      // Trigger createTempSession via the real messages FAB button (or switch to messages tab on mobile first)
      if (vp.name === 'mobile') {
        await page.waitForFunction(() => document.body.classList.contains('mobile-layer'), null, { timeout: 10000 });
        const msgTab = page.locator('#mobile-dock .dock-key[data-dock="messages"]').first();
        if (await msgTab.isVisible().catch(() => false)) await msgTab.click();
        await page.waitForTimeout(200);
      }
      const fabBtn = page.locator('.bot-fab-wrap[data-bot-fab="messages"] .bot-fab-btn--bubble').first();
      if (await fabBtn.isVisible().catch(() => false)) {
        await fabBtn.click();
      } else {
        await page.evaluate(async () => {
          const mod = await import('/js/botMode.js');
          await mod.createTempSession();
        });
      }

      await page.waitForSelector('#main[data-session-kind="temp"]', { timeout: 15000 });
      // Wait past POST /api/sessions resolution and microtasks
      await page.waitForTimeout(400);

      // Assert no visible .history-loader and no visible "加载中" text at top of #chat or header
      const loaderState = await page.evaluate(() => {
        const loaders = Array.from(document.querySelectorAll('#chat .history-loader'));
        const visibleLoaders = loaders.filter((el) => {
          const st = getComputedStyle(el);
          return st.display !== 'none' && st.visibility !== 'hidden' && el.offsetHeight > 0;
        });
        const headerText = (document.querySelector('#main-header, .chat-header, #mobile-header')?.textContent || '').trim();
        return {
          loaderCount: loaders.length,
          visibleLoaderCount: visibleLoaders.length,
          visibleTexts: visibleLoaders.map((el) => el.textContent?.trim()),
          headerHasLoading: headerText.includes('加载中'),
        };
      });

      expect(loaderState.visibleLoaderCount, `unexpected visible .history-loader: ${JSON.stringify(loaderState)}`).toBe(0);
      expect(loaderState.headerHasLoading).toBe(false);

      const shotTemp = await page.screenshot();
      writeFileSync(join(EVIDENCE_DIR, `temp-session-clean-${vp.name}.png`), shotTemp);
      expect(pageErrors).toEqual([]);
    });
  });
}
