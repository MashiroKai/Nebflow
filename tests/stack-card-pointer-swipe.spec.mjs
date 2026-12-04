#!/usr/bin/env node
// stack-card-pointer-swipe.spec.mjs — AskUser 叠卡 & Pop 叠卡电脑端鼠标拖动 + 触屏回归实测
// 覆盖：
//   1. 电脑端真实鼠标拖动（mouse.down/move/up）：AskUser 与 Pop 叠卡上一张/下一张切换
//   2. 阈值以下拖动回弹不切换、不误触打开
//   3. 纵向拖动不触发切卡、不抢纵向滚动
//   4. 拖动中禁止文字选择（nf-stack-dragging + selection 为空）
//   5. prefers-reduced-motion: reduce 下无位移动画（直接到位/复位）
//   6. 叠卡聚焦时键盘 ArrowRight / ArrowLeft 切换
//   7. 点击叠卡仍正常打开当前正面图（点击不回归）
//   8. 手机端真触屏（CDP Input.dispatchTouchEvent）横滑切卡 & 纵滑滚动回归
//   9. 桌面+手机、亮+暗截图放 D:/stand-tmp/stand-stack-swipe-20261204/

import assert from 'node:assert/strict';
import http from 'node:http';
import fs from 'node:fs';
import path from 'node:path';
import zlib from 'node:zlib';
import crypto from 'node:crypto';
import { chromium } from 'playwright';

const ROOT = process.cwd();
const WEB_ROOT = path.join(ROOT, 'src', 'main', 'resources', 'web');
const SHOT_DIR = process.env.STACK_SWIPE_SHOT_DIR || 'D:/stand-tmp/stand-stack-swipe-20261204';

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'application/javascript; charset=utf-8',
  '.mjs': 'application/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.json': 'application/json',
};

function makePng(w, h, [r, g, b]) {
  const ihdr = Buffer.alloc(13);
  ihdr.writeUInt32BE(w, 0); ihdr.writeUInt32BE(h, 4); ihdr[8] = 8; ihdr[9] = 2;
  const row = Buffer.alloc(1 + w * 3);
  for (let x = 0; x < w; x++) { row[1 + x * 3] = r; row[2 + x * 3] = g; row[3 + x * 3] = b; }
  const raw = Buffer.concat(Array.from({ length: h }, () => row));
  const crc = (buf) => {
    let c = -1;
    for (let i = 0; i < buf.length; i++) {
      c ^= buf[i];
      for (let k = 0; k < 8; k++) c = (c >>> 1) ^ (c & 1 ? 0xedb88320 : 0);
    }
    return (c ^ -1) >>> 0;
  };
  const chunk = (t, d) => {
    const l = Buffer.alloc(4); l.writeUInt32BE(d.length, 0);
    const body = Buffer.concat([Buffer.from(t), d]);
    const cb = Buffer.alloc(4); cb.writeUInt32BE(crc(body), 0);
    return Buffer.concat([l, body, cb]);
  };
  return Buffer.concat([
    Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]),
    chunk('IHDR', ihdr),
    chunk('IDAT', zlib.deflateSync(raw)),
    chunk('IEND', Buffer.alloc(0)),
  ]);
}

function shaCid(buf) {
  return crypto.createHash('sha256').update(buf).digest('hex').slice(0, 16);
}

const files = new Map([
  ['/tmp/stack-a1.png', makePng(480, 320, [52, 168, 128])],
  ['/tmp/stack-a2.png', makePng(360, 480, [48, 118, 210])],
  ['/tmp/stack-a3.png', makePng(400, 300, [215, 130, 55])],
  ['/tmp/pop-p1.png', makePng(440, 320, [195, 82, 82])],
  ['/tmp/pop-p2.png', makePng(360, 440, [92, 152, 220])],
  ['/tmp/pop-p3.png', makePng(420, 340, [112, 182, 95])],
]);
const tickets = new Map();
const cidToPath = new Map();
let tSeq = 0;

const server = http.createServer((req, res) => {
  const u = new URL(req.url, 'http://127.0.0.1');
  const p = u.pathname;
  if (p === '/harness.html') {
    res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8' });
    res.end(`<!doctype html><html lang="zh-CN"><head><meta charset="utf-8">
      <meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover">
      <link rel="stylesheet" href="/css/base.css">
      <link rel="stylesheet" href="/css/design-system.css">
      <link rel="stylesheet" href="/css/chat.css">
      <link rel="stylesheet" href="/css/lightbox.css">
      <link rel="stylesheet" href="/css/mobileLayer.css">
      <style>
        html, body { margin: 0; height: 100%; background: var(--color-bg, #f6f7f9); }
        #app { height: 100vh; display: flex; flex-direction: column; }
        #messages { flex: 1; overflow-y: auto; padding: 16px; }
        .spacer { height: 600px; }
      </style>
    </head><body>
      <div id="app">
        <div id="messages" class="messages"></div>
      </div>
    </body></html>`);
    return;
  }
  if (p === '/api/nf-ticket' && req.method === 'POST') {
    let body = '';
    req.on('data', (c) => { body += c; });
    req.on('end', () => {
      const parsed = JSON.parse(body || '{}');
      const paths = Array.isArray(parsed.paths) ? parsed.paths : [];
      const out = {};
      for (const fp of paths) {
        const buf = files.get(fp);
        if (!buf) continue;
        const tok = `tok-${++tSeq}`;
        tickets.set(tok, fp);
        const cid = shaCid(buf);
        cidToPath.set(cid, fp);
        out[fp] = { t: tok, exp: Date.now() + 1800000, size: buf.length, cid };
      }
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ tickets: out }));
    });
    return;
  }
  if (p === '/api/nf-file' || p.startsWith('/api/nf-obj/')) {
    const tok = u.searchParams.get('ticket') || '';
    const objMatch = p.match(/^\/api\/nf-obj\/([^/]+)/);
    const objCid = objMatch ? decodeURIComponent(objMatch[1]) : '';
    const fp = tickets.get(tok) || u.searchParams.get('path') || (objCid ? cidToPath.get(objCid) : '') || '';
    const buf = files.get(fp);
    if (!buf) { res.writeHead(404); res.end(); return; }
    res.writeHead(200, { 'Content-Type': 'image/png', 'Content-Length': buf.length });
    res.end(buf);
    return;
  }
  const rel = p === '/' ? 'index.html' : p.replace(/^\/+/, '');
  const full = path.join(WEB_ROOT, rel);
  if (!full.startsWith(WEB_ROOT) || !fs.existsSync(full) || fs.statSync(full).isDirectory()) {
    res.writeHead(404); res.end(); return;
  }
  res.writeHead(200, { 'Content-Type': MIME[path.extname(full)] || 'application/octet-stream' });
  fs.createReadStream(full).pipe(res);
});

async function setupHarness(page, { mobile, theme }) {
  await page.evaluate(async ({ mob, th }) => {
    if (mob) document.body.classList.add('mobile-layer');
    else document.body.classList.remove('mobile-layer');
    document.documentElement.setAttribute('data-theme', th);
    if (th === 'dark') document.body.style.background = '#111317';

    const { initLightbox } = await import('/js/lightbox.js');
    const { showOptions } = await import('/js/chat.js');
    const { buildMediaStack } = await import('/js/popArtifacts.js');
    const { EVENTS } = await import('/js/events.js');
    initLightbox();

    window.__openedPopItems = [];
    window.addEventListener(EVENTS.WORKSPACE_OPEN_ITEM, (e) => {
      window.__openedPopItems.push(e.detail?.absPath || e.detail?.title || '');
    });

    const msgs = document.getElementById('messages');
    msgs.innerHTML = '';

    const selectableText = document.createElement('p');
    selectableText.id = 'selectable-probe-text';
    selectableText.textContent = '这是一段用于验证拖动叠卡时不会误选中文字的辅助文本。';
    msgs.appendChild(selectableText);

    const popRow = document.createElement('div');
    popRow.className = 'row pop-artifact';
    popRow.id = 'pop-stack-host';
    const popItems = [
      { kind: 'image', name: 'pop-p1.png', path: '/tmp/pop-p1.png' },
      { kind: 'image', name: 'pop-p2.png', path: '/tmp/pop-p2.png' },
      { kind: 'image', name: 'pop-p3.png', path: '/tmp/pop-p3.png' },
    ];
    popRow.appendChild(buildMediaStack(popItems));
    msgs.appendChild(popRow);

    const askHost = document.createElement('div');
    askHost.id = 'ask-stack-host';
    msgs.appendChild(askHost);
    showOptions(askHost, [{
      question: '请选择封面叠卡方案：',
      header: '方案选择',
      options: [
        {
          label: '方案 A：三张叠卡',
          description: '支持鼠标拖动与触屏横滑切换',
          preview: {
            type: 'media',
            items: [
              { kind: 'image', name: 'stack-a1.png', path: '/tmp/stack-a1.png' },
              { kind: 'image', name: 'stack-a2.png', path: '/tmp/stack-a2.png' },
              { kind: 'image', name: 'stack-a3.png', path: '/tmp/stack-a3.png' },
            ],
          },
        },
        { label: '方案 B：纯文字', description: '对照组选项' },
      ],
    }], () => {}, '确认');

    const spacer = document.createElement('div');
    spacer.className = 'spacer';
    msgs.appendChild(spacer);
  }, { mob: mobile, th: theme });

  await page.waitForSelector('#pop-stack-host .pop-stack-view img.pop-img[src^="blob:"]', { timeout: 10000 });
  await page.waitForSelector('#ask-stack-host .pop-stack-view img.pop-img[src^="blob:"]', { timeout: 10000 });
  await page.waitForTimeout(200);
}

async function getFrontIndex(page, selector) {
  return page.evaluate((sel) => {
    const layers = Array.from(document.querySelectorAll(`${sel} .media-layer`));
    return layers.findIndex((el) => el.classList.contains('layer-front'));
  }, selector);
}

async function waitForFrontIndex(page, selector, expected, timeout = 2000) {
  await page.waitForFunction(
    ({ sel, exp }) => {
      const view = document.querySelector(sel);
      if (!view || view.classList.contains('is-switching')) return false;
      const layers = Array.from(view.querySelectorAll('.media-layer'));
      return layers.findIndex((el) => el.classList.contains('layer-front')) === exp;
    },
    { sel: selector, exp: expected },
    { timeout }
  );
  return expected;
}

async function mouseDrag(page, x0, y0, dx, dy, steps = 8) {
  await page.mouse.move(x0, y0);
  await page.mouse.down();
  await page.mouse.move(x0 + dx, y0 + dy, { steps });
  const duringDragging = await page.evaluate(() => ({
    bodyHasClass: document.body.classList.contains('nf-stack-dragging'),
    sel: window.getSelection()?.toString() || '',
  }));
  await page.mouse.up();
  return duringDragging;
}

async function touchSwipe(page, x0, y0, dx, dy, steps = 6) {
  const cdp = await page.context().newCDPSession(page);
  await cdp.send('Input.dispatchTouchEvent', { type: 'touchStart', touchPoints: [{ x: x0, y: y0, id: 1 }] });
  for (let i = 1; i <= steps; i++) {
    await cdp.send('Input.dispatchTouchEvent', {
      type: 'touchMove',
      touchPoints: [{ x: x0 + (dx * i) / steps, y: y0 + (dy * i) / steps, id: 1 }],
    });
  }
  await cdp.send('Input.dispatchTouchEvent', { type: 'touchEnd', touchPoints: [] });
  await cdp.detach();
}

await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
const { port } = server.address();
const baseUrl = `http://127.0.0.1:${port}/harness.html`;
const browser = await chromium.launch({ headless: true });

try {
  fs.mkdirSync(SHOT_DIR, { recursive: true });

  // ── 1. 桌面端（1280×800，亮色 & 暗色）：真实鼠标拖动、阈值、轴锁、防选字、键盘、点击 ──
  for (const theme of ['light', 'dark']) {
    const ctx = await browser.newContext({
      viewport: { width: 1280, height: 800 },
      hasTouch: false,
      isMobile: false,
      colorScheme: theme,
    });
    const page = await ctx.newPage();
    const errors = [];
    page.on('pageerror', (e) => errors.push(String(e)));
    await page.goto(baseUrl, { waitUntil: 'networkidle' });
    await setupHarness(page, { mobile: false, theme });

    for (const target of [
      { name: 'AskUser叠卡', sel: '#ask-stack-host .pop-stack-view', kind: 'ask' },
      { name: 'Pop叠卡', sel: '#pop-stack-host .pop-stack-view', kind: 'pop' },
    ]) {
      const view = page.locator(target.sel);
      await view.scrollIntoViewIfNeeded();
      const box = await view.boundingBox();
      assert.ok(box && box.width > 100, `${target.name} boundingBox valid`);
      const cx = box.x + box.width * 0.5;
      const cy = box.y + box.height * 0.5;

      // 1a. 向左拖动超过阈值 -> 切到下一张 (0 -> 1)，且拖动中禁止文字选择
      assert.equal(await getFrontIndex(page, target.sel), 0);
      const dragLeft = await mouseDrag(page, cx + 30, cy, -90, 4);
      assert.equal(dragLeft.bodyHasClass, true, `${target.name}/${theme}: nf-stack-dragging active during horizontal drag`);
      assert.equal(dragLeft.sel, '', `${target.name}/${theme}: no text selected during drag`);
      assert.equal(await waitForFrontIndex(page, target.sel, 1), 1, `${target.name}/${theme}: mouse drag left switches 0 -> 1`);

      // 1b. 向右拖动超过阈值 -> 切回上一张 (1 -> 0)
      await mouseDrag(page, cx - 30, cy, 90, -3);
      assert.equal(await waitForFrontIndex(page, target.sel, 0), 0, `${target.name}/${theme}: mouse drag right switches 1 -> 0`);

      // 1c. 阈值以下拖动 (dx = -20) -> 回弹不切换，也不误触发打开
      await page.evaluate(() => { window.__openedPopItems = []; });
      await mouseDrag(page, cx, cy, -20, 0);
      await page.waitForTimeout(250);
      assert.equal(await getFrontIndex(page, target.sel), 0, `${target.name}/${theme}: sub-threshold drag does not switch`);
      assert.equal(await page.locator('.nf-lightbox.on').count(), 0, `${target.name}/${theme}: sub-threshold drag does not open lightbox`);
      assert.equal(await page.evaluate(() => window.__openedPopItems.length), 0, `${target.name}/${theme}: sub-threshold drag does not open canvas`);

      // 1d. 纵向拖动 (dy = 120, dx = 5) -> 轴锁为 y，不触发切卡
      const vertProbe = await mouseDrag(page, cx, cy - 40, 5, 120);
      assert.equal(vertProbe.bodyHasClass, false, `${target.name}/${theme}: vertical drag must not arm horizontal dragging`);
      await page.waitForTimeout(200);
      assert.equal(await getFrontIndex(page, target.sel), 0, `${target.name}/${theme}: vertical drag must not switch card`);

      // 1e. 键盘聚焦后 ArrowRight / ArrowLeft 切换
      await view.focus();
      await page.keyboard.press('ArrowRight');
      assert.equal(await waitForFrontIndex(page, target.sel, 1), 1, `${target.name}/${theme}: ArrowRight switches 0 -> 1`);
      await page.keyboard.press('ArrowLeft');
      assert.equal(await waitForFrontIndex(page, target.sel, 0), 0, `${target.name}/${theme}: ArrowLeft switches 1 -> 0`);

      // 1f. 先切到第 1 张再直接点击 -> 打开当前第 1 张（点击切换不回归）
      await page.keyboard.press('ArrowRight');
      assert.equal(await waitForFrontIndex(page, target.sel, 1), 1);
      await view.click();
      await page.waitForSelector('.nf-lightbox.on .nf-lightbox-img.loaded', { timeout: 10000 });
      const lbState = await page.evaluate(() => ({
        alt: document.querySelector('.nf-lightbox-img')?.getAttribute('alt') || '',
        pager: document.querySelector('.nf-lightbox-pager')?.textContent || '',
      }));
      const expectedName = target.kind === 'ask' ? 'stack-a2.png' : 'pop-p2.png';
      assert.ok(
        lbState.alt.includes(expectedName) && lbState.pager.includes('2 /'),
        `${target.name}/${theme}: click opens current front card (index 1, got ${JSON.stringify(lbState)})`
      );
      await page.locator('.nf-lightbox-close').click();
      await page.waitForTimeout(150);
      // 切回第 0 张保持初始态截图整洁
      await page.keyboard.press('ArrowLeft');
      await waitForFrontIndex(page, target.sel, 0);
    }

    await page.screenshot({ path: path.join(SHOT_DIR, `desktop-${theme}.png`) });
    assert.deepEqual(errors, [], `desktop-${theme} zero pageerror`);
    console.log(`PASS desktop-${theme}: AskUser + Pop 鼠标拖动/阈值/轴锁/防选字/键盘/点击`);
    await ctx.close();
  }

  // ── 2. prefers-reduced-motion: reduce 验证（无位移动画直接到位/复位） ──
  {
    const ctx = await browser.newContext({
      viewport: { width: 1280, height: 800 },
      reducedMotion: 'reduce',
      colorScheme: 'light',
    });
    const page = await ctx.newPage();
    await page.goto(baseUrl, { waitUntil: 'networkidle' });
    await setupHarness(page, { mobile: false, theme: 'light' });

    for (const sel of ['#ask-stack-host .pop-stack-view', '#pop-stack-host .pop-stack-view']) {
      const view = page.locator(sel);
      await view.scrollIntoViewIfNeeded();
      const box = await view.boundingBox();
      await mouseDrag(page, box.x + box.width * 0.7, box.y + box.height * 0.5, -80, 0);
      const animCountSwitch = await page.evaluate((s) => document.querySelector(s).getAnimations({ subtree: true }).length, sel);
      assert.equal(animCountSwitch, 0, `${sel}: reduced-motion switch runs zero animations`);
      assert.equal(await getFrontIndex(page, sel), 1, `${sel}: reduced-motion switches immediately`);

      await mouseDrag(page, box.x + box.width * 0.5, box.y + box.height * 0.5, -20, 0);
      const animCountSnap = await page.evaluate((s) => document.querySelector(s).getAnimations({ subtree: true }).length, sel);
      assert.equal(animCountSnap, 0, `${sel}: reduced-motion snapback runs zero animations`);
      assert.equal(await getFrontIndex(page, sel), 1);
    }
    console.log('PASS reduced-motion: 无位移动画直接到位与复位');
    await ctx.close();
  }

  // ── 3. 手机端真触屏（390×844，CDP touch，亮色 & 暗色）回归 ──
  for (const theme of ['light', 'dark']) {
    const ctx = await browser.newContext({
      viewport: { width: 390, height: 844 },
      hasTouch: true,
      isMobile: true,
      deviceScaleFactor: 2,
      colorScheme: theme,
    });
    const page = await ctx.newPage();
    const errors = [];
    page.on('pageerror', (e) => errors.push(String(e)));
    await page.goto(baseUrl, { waitUntil: 'networkidle' });
    await setupHarness(page, { mobile: true, theme });

    for (const target of [
      { name: 'AskUser叠卡', sel: '#ask-stack-host .pop-stack-view' },
      { name: 'Pop叠卡', sel: '#pop-stack-host .pop-stack-view' },
    ]) {
      const view = page.locator(target.sel);
      await view.scrollIntoViewIfNeeded();
      const box = await view.boundingBox();
      const cx = box.x + box.width * 0.5;
      const cy = box.y + box.height * 0.5;

      // 真触屏左滑切下一张
      assert.equal(await getFrontIndex(page, target.sel), 0);
      await touchSwipe(page, cx + 30, cy, -90, 0);
      assert.equal(await waitForFrontIndex(page, target.sel, 1), 1, `mobile-${theme} ${target.name}: touch swipe left 0 -> 1`);

      // 真触屏右滑切回上一张
      await touchSwipe(page, cx - 30, cy, 90, 0);
      assert.equal(await waitForFrontIndex(page, target.sel, 0), 0, `mobile-${theme} ${target.name}: touch swipe right 1 -> 0`);

      // 真触屏纵滑：不切卡且触发列表滚动
      const scrollBefore = await page.evaluate(() => document.getElementById('messages').scrollTop);
      await touchSwipe(page, cx, cy, 0, -140);
      await page.waitForTimeout(250);
      const scrollAfter = await page.evaluate(() => document.getElementById('messages').scrollTop);
      assert.equal(await getFrontIndex(page, target.sel), 0, `mobile-${theme} ${target.name}: vertical touch does not switch`);
      assert.ok(scrollAfter > scrollBefore, `mobile-${theme} ${target.name}: vertical touch scrolls messages (${scrollBefore} -> ${scrollAfter})`);
    }

    await page.evaluate(() => { document.getElementById('messages').scrollTop = 0; });
    await page.waitForTimeout(100);
    await page.screenshot({ path: path.join(SHOT_DIR, `mobile-${theme}.png`) });
    assert.deepEqual(errors, [], `mobile-${theme} zero pageerror`);
    console.log(`PASS mobile-${theme}: AskUser + Pop 真触屏横滑/纵滑滚动`);
    await ctx.close();
  }

  console.log('\nALL STACK-CARD-POINTER-SWIPE TESTS PASSED');
} finally {
  await browser.close();
  server.close();
}
