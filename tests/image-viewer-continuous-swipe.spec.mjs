// image-viewer-continuous-swipe.spec.mjs — 图片查看器跨消息连续切换、到头边界反馈、
// 叠卡内切换不回归、键盘/滚轮/CDP 真触屏手势、prefers-reduced-motion 与桌面/手机亮暗截图验收
import assert from 'node:assert/strict';
import http from 'node:http';
import fs from 'node:fs';
import path from 'node:path';
import zlib from 'node:zlib';
import { fileURLToPath } from 'node:url';
import { chromium } from '../node_modules/playwright/index.mjs';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const REPO_ROOT = path.resolve(__dirname, '..');
const WEB_ROOT = path.join(REPO_ROOT, 'src', 'main', 'resources', 'web');
const SHOT_DIR = process.env.STAND_IMAGE_SWIPE_SHOT_DIR || 'D:/stand-tmp/stand-image-swipe-20261204';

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
  ihdr[8] = 8;
  ihdr[9] = 6;
  const raw = Buffer.alloc((1 + w * 4) * h);
  for (let y = 0; y < h; y++) {
    const rowStart = y * (1 + w * 4);
    raw[rowStart] = 0;
    for (let x = 0; x < w; x++) raw.set(rgba, rowStart + 1 + x * 4);
  }
  return Buffer.concat([
    Buffer.from([137, 80, 78, 71, 13, 10, 26, 10]),
    chunk('IHDR', ihdr),
    chunk('IDAT', zlib.deflateSync(raw)),
    chunk('IEND', Buffer.alloc(0)),
  ]);
}

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'application/javascript; charset=utf-8',
  '.mjs': 'application/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
};

function startServer() {
  const files = new Map();
  const tickets = new Map();
  let tSeq = 0;

  const server = http.createServer((req, res) => {
    const u = new URL(req.url || '/', 'http://127.0.0.1');
    const p = u.pathname;
    if (p === '/host.html') {
      res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8' });
      res.end(`<!doctype html><html lang="zh-CN"><head><meta charset="utf-8">
        <meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover">
        <link rel="stylesheet" href="/css/base.css">
        <link rel="stylesheet" href="/css/design-system.css">
        <link rel="stylesheet" href="/css/chat.css">
        <link rel="stylesheet" href="/css/lightbox.css">
        <link rel="stylesheet" href="/css/mobileLayer.css">
      </head><body style="margin:0;padding:16px;">
        <div id="messages" class="messages"></div>
      </body></html>`);
      return;
    }
    if (p === '/api/nf-ticket' && req.method === 'POST') {
      let raw = '';
      req.on('data', (c) => (raw += c));
      req.on('end', () => {
        const body = JSON.parse(raw || '{}');
        const paths = Array.isArray(body.paths) ? body.paths : [];
        const out = {};
        for (const fp of paths) {
          const buf = files.get(fp);
          if (!buf) continue;
          const tok = `tok-${++tSeq}`;
          tickets.set(tok, fp);
          out[fp] = { t: tok, exp: Date.now() + 1800000, size: buf.length };
        }
        res.writeHead(200, { 'Content-Type': 'application/json' });
        res.end(JSON.stringify({ tickets: out }));
      });
      return;
    }
    if (p === '/api/nf-file') {
      const tok = u.searchParams.get('ticket') || '';
      const fp = tickets.get(tok) || u.searchParams.get('path') || '';
      const buf = files.get(fp);
      if (!buf) { res.writeHead(404); res.end('not found'); return; }
      res.writeHead(200, { 'Content-Type': 'image/png', 'Content-Length': buf.length });
      res.end(buf);
      return;
    }
    const rel = p.replace(/^\/+/, '');
    const full = path.join(WEB_ROOT, rel);
    if (full.startsWith(WEB_ROOT) && fs.existsSync(full) && fs.statSync(full).isFile()) {
      res.writeHead(200, { 'Content-Type': MIME[path.extname(full)] || 'application/octet-stream' });
      fs.createReadStream(full).pipe(res);
      return;
    }
    res.writeHead(404); res.end('404');
  });

  return {
    server,
    files,
    async start() {
      await new Promise((r) => server.listen(0, '127.0.0.1', r));
      return `http://127.0.0.1:${server.address().port}/host.html`;
    },
    stop() { server.close(); },
  };
}

async function seedMultiPopMessages(page) {
  await page.evaluate(async () => {
    const { initLightbox } = await import('/js/lightbox.js');
    const { buildPopArtifactRow } = await import('/js/popArtifacts.js');
    initLightbox();
    const msgs = document.getElementById('messages');
    // Pop message 1: 2 images (idx 0, 1)
    msgs.appendChild(buildPopArtifactRow({
      items: [
        { kind: 'image', name: 'm1-a.png', path: '/tmp/m1-a.png' },
        { kind: 'image', name: 'm1-b.png', path: '/tmp/m1-b.png' },
      ],
    }));
    // Pop message 2: 2 images (idx 2, 3)
    msgs.appendChild(buildPopArtifactRow({
      items: [
        { kind: 'image', name: 'm2-a.png', path: '/tmp/m2-a.png' },
        { kind: 'image', name: 'm2-b.png', path: '/tmp/m2-b.png' },
      ],
    }));
    // Pop message 3: 1 flat image (idx 4)
    msgs.appendChild(buildPopArtifactRow({
      items: [{ kind: 'image', name: 'm3-a.png', path: '/tmp/m3-a.png' }],
    }));
  });
}

async function cdpSwipe(client, x0, y0, x1, y1, steps = 8) {
  await client.send('Input.dispatchTouchEvent', {
    type: 'touchStart',
    touchPoints: [{ x: x0, y: y0, id: 1 }],
  });
  for (let i = 1; i <= steps; i++) {
    const t = i / steps;
    await client.send('Input.dispatchTouchEvent', {
      type: 'touchMove',
      touchPoints: [{ x: Math.round(x0 + (x1 - x0) * t), y: Math.round(y0 + (y1 - y0) * t), id: 1 }],
    });
    await new Promise((r) => setTimeout(r, 14));
  }
  await client.send('Input.dispatchTouchEvent', {
    type: 'touchEnd',
    touchPoints: [],
  });
}

fs.mkdirSync(SHOT_DIR, { recursive: true });
const srv = startServer();
srv.files.set('/tmp/m1-a.png', makePng(320, 220, [210, 70, 70, 255]));
srv.files.set('/tmp/m1-b.png', makePng(280, 240, [60, 170, 95, 255]));
srv.files.set('/tmp/m2-a.png', makePng(300, 200, [55, 115, 220, 255]));
srv.files.set('/tmp/m2-b.png', makePng(260, 260, [215, 165, 45, 255]));
srv.files.set('/tmp/m3-a.png', makePng(340, 210, [155, 80, 210, 255]));

const baseUrl = await srv.start();
const browser = await chromium.launch({ headless: true });

try {
  // ── 1. 桌面端：叠卡内切换不回归 + 跨消息上一张/下一张 + 滚轮 + 边界反馈 + 亮/暗截图 ──
  for (const scheme of ['light', 'dark']) {
    const ctx = await browser.newContext({
      viewport: { width: 1280, height: 800 },
      colorScheme: scheme,
    });
    const page = await ctx.newPage();
    await page.goto(baseUrl, { waitUntil: 'networkidle' });
    await seedMultiPopMessages(page);
    await page.waitForSelector('.pop-stack-view img.pop-img[src^="blob:"]', { timeout: 10000 });

    // 叠卡内切换不回归：在 Pop 2 的叠卡上横向拖动，只切叠卡内部 front（0 -> 1），不打开灯箱
    const stack2 = page.locator('.pop-stack-area').nth(1);
    const box = await stack2.locator('.pop-stack-view').boundingBox();
    assert.ok(box, 'Pop 2 stack view must have bounding box');
    await page.mouse.move(box.x + box.width * 0.7, box.y + box.height * 0.5);
    await page.mouse.down();
    await page.mouse.move(box.x + box.width * 0.2, box.y + box.height * 0.5, { steps: 6 });
    await page.mouse.up();
    await page.waitForFunction(() => {
      const s = document.querySelectorAll('.pop-stack-area')[1];
      return s && s.popQuoteState?.().index === 1;
    }, { timeout: 5000 });

    const lbOpenAfterStackDrag = await page.evaluate(() => document.querySelector('.nf-lightbox')?.classList.contains('on') || false);
    assert.equal(lbOpenAfterStackDrag, false, 'stack drag must switch stack card without opening lightbox');
    const stack2Front = await stack2.evaluate((el) => el.popQuoteState?.().index);
    assert.equal(stack2Front, 1, 'stack drag must advance front card inside Pop 2 stack');

    // 点击 Pop 2 当前 front 张（idx 3 of 5）打开灯箱
    await stack2.locator('.pop-stack-view').click();
    await page.waitForSelector('.nf-lightbox.on[data-nf-lb-gallery="on"] .nf-lightbox-img.loaded', { timeout: 10000 });

    const readLb = () => page.evaluate(() => {
      const lb = document.querySelector('.nf-lightbox');
      const status = lb?.querySelector('.nf-lightbox-status');
      return {
        on: !!lb?.classList.contains('on'),
        index: Number(lb?.getAttribute('data-nf-lb-gal-index')),
        total: Number(lb?.getAttribute('data-nf-lb-gal-total')),
        pager: lb?.querySelector('.nf-lightbox-pager')?.textContent?.trim(),
        edge: lb?.getAttribute('data-nf-lb-edge') || '',
        statusText: status && getComputedStyle(status).display !== 'none' ? status.textContent?.trim() : '',
      };
    });

    let st = await readLb();
    assert.equal(st.total, 5, 'session stream must contain all 5 Pop images across 3 messages');
    assert.equal(st.index, 3, 'opening Pop 2 front card (m2-b) starts at session index 3');
    assert.equal(st.pager, '4 / 5');

    // 截图：桌面亮/暗
    await page.waitForTimeout(260);
    await page.screenshot({ path: path.join(SHOT_DIR, `desktop-${scheme}.png`) });

    // 滚轮横滑切到下一张（idx 4 = Pop 3）
    await page.mouse.move(640, 400);
    await page.mouse.wheel(80, 0);
    await page.waitForFunction(() => document.querySelector('.nf-lightbox')?.getAttribute('data-nf-lb-gal-index') === '4');
    await page.waitForTimeout(200);

    // 到尾边界反馈（再向右滚轮 + 键盘 ArrowRight）
    await page.mouse.wheel(80, 0);
    await page.waitForTimeout(60);
    st = await readLb();
    assert.equal(st.index, 4);
    assert.equal(st.edge, 'last', 'boundary feedback data-nf-lb-edge="last" must appear at end');
    assert.ok(st.statusText.length > 0, 'boundary status hint must appear at end');

    // 键盘 ArrowLeft 连续回滑跨越 Pop 3 -> Pop 2 -> Pop 1 直到 idx 0
    for (let k = 0; k < 4; k++) {
      await page.keyboard.press('ArrowLeft');
    }
    await page.waitForFunction(() => document.querySelector('.nf-lightbox')?.getAttribute('data-nf-lb-gal-index') === '0');

    // 到头边界反馈（idx 0 再按 ArrowLeft）
    await page.keyboard.press('ArrowLeft');
    await page.waitForTimeout(60);
    st = await readLb();
    assert.equal(st.index, 0);
    assert.equal(st.edge, 'first', 'boundary feedback data-nf-lb-edge="first" must appear at start');

    await ctx.close();
  }
  console.log('PASS Desktop: 叠卡内切换不回归 + 跨消息连续切换 + 滚轮/键盘 + 到头边界反馈 + 亮暗截图');

  // ── 2. 手机端（CDP 真触屏）：横滑跨消息上一张/下一张 + 到头边界 + 亮/暗截图 ──
  for (const scheme of ['light', 'dark']) {
    const ctx = await browser.newContext({
      viewport: { width: 390, height: 844 },
      hasTouch: true,
      isMobile: true,
      colorScheme: scheme,
    });
    const page = await ctx.newPage();
    const client = await ctx.newCDPSession(page);
    await page.goto(baseUrl, { waitUntil: 'networkidle' });
    await page.evaluate(() => document.body.classList.add('mobile-layer'));
    await seedMultiPopMessages(page);
    await page.waitForSelector('.pop-stack-view img.pop-img[src^="blob:"]', { timeout: 10000 });

    // 点击 Pop 2 第一张（idx 2）
    await page.locator('.pop-stack-area').nth(1).locator('.pop-stack-view').click();
    await page.waitForSelector('.nf-lightbox.on[data-nf-lb-gallery="on"] .nf-lightbox-img.loaded', { timeout: 10000 });

    await page.waitForTimeout(260);
    await page.screenshot({ path: path.join(SHOT_DIR, `mobile-${scheme}.png`) });

    // CDP 真触屏右滑 -> 跨消息回到 Pop 1 的 m1-b (idx 1)
    await cdpSwipe(client, 90, 420, 310, 420);
    await page.waitForFunction(() => document.querySelector('.nf-lightbox')?.getAttribute('data-nf-lb-gal-index') === '1');

    // 再右滑 -> m1-a (idx 0)
    await cdpSwipe(client, 90, 420, 310, 420);
    await page.waitForFunction(() => document.querySelector('.nf-lightbox')?.getAttribute('data-nf-lb-gal-index') === '0');

    // 到头边界右滑 -> 停留在 idx 0 且触发 first 边界反馈
    await cdpSwipe(client, 90, 420, 310, 420);
    await page.waitForTimeout(80);
    const edgeFirst = await page.evaluate(() => ({
      index: Number(document.querySelector('.nf-lightbox')?.getAttribute('data-nf-lb-gal-index')),
      edge: document.querySelector('.nf-lightbox')?.getAttribute('data-nf-lb-edge') || '',
    }));
    assert.equal(edgeFirst.index, 0);
    assert.equal(edgeFirst.edge, 'first');

    // 左滑回到 idx 1
    await cdpSwipe(client, 310, 420, 90, 420);
    await page.waitForFunction(() => document.querySelector('.nf-lightbox')?.getAttribute('data-nf-lb-gal-index') === '1');

    await client.detach().catch(() => {});
    await ctx.close();
  }
  console.log('PASS Mobile (CDP 真触屏): 跨消息横滑 + 到头边界反馈 + 亮暗截图');

  // ── 3. prefers-reduced-motion: reduce 无位移动画 ──
  {
    const ctx = await browser.newContext({
      viewport: { width: 1280, height: 800 },
      reducedMotion: 'reduce',
    });
    const page = await ctx.newPage();
    await page.goto(baseUrl, { waitUntil: 'networkidle' });
    await seedMultiPopMessages(page);
    await page.waitForSelector('.pop-stack-view img.pop-img[src^="blob:"]', { timeout: 10000 });
    await page.locator('.pop-stack-area').first().locator('.pop-stack-view').click();
    await page.waitForSelector('.nf-lightbox.on[data-nf-lb-gallery="on"] .nf-lightbox-img.loaded', { timeout: 10000 });

    await page.keyboard.press('ArrowRight');
    const motionCheck = await page.evaluate(() => {
      const img = document.querySelector('.nf-lightbox-img');
      return {
        hasSlideCls: img ? (img.classList.contains('nf-gal-in-left') || img.classList.contains('nf-gal-in-right')) : false,
        transition: img ? getComputedStyle(img).transitionProperty : '',
      };
    });
    assert.equal(motionCheck.hasSlideCls, false, 'prefers-reduced-motion must not add slide transform class');

    await page.keyboard.press('ArrowLeft');
    await page.keyboard.press('ArrowLeft');
    const edgeMotion = await page.evaluate(() => {
      const img = document.querySelector('.nf-lightbox-img');
      return img ? getComputedStyle(img).animationName : '';
    });
    assert.equal(edgeMotion, 'none', 'prefers-reduced-motion must have zero edge animation');
    await ctx.close();
  }
  console.log('PASS Reduced-Motion: 无位移动画');

  console.log('\nALL IMAGE-VIEWER-CONTINUOUS-SWIPE TESTS PASSED');
} finally {
  await browser.close();
  srv.stop();
}
