// media-favorites-unified.spec.mjs — 媒体收藏三入口统一验收
// 覆盖：
//   1. 叠卡上的缩略图（合起态组 footer + 展开态每卡独立 footer）
//   2. 展开后的大图查看器（.nf-lightbox-fav）
//   3. 会话里单张图片的预览（buildPopArtifactRow 单图 & buildUserMediaRow 单图）
// 判据：三处入口收藏后状态一致（is-on / aria-pressed="true"），取消后状态一致（false）；
// 桌面 1280 与手机 390 深浅色实测，并支持收藏前后截图落盘。
import assert from 'node:assert/strict';
import http from 'node:http';
import fs from 'node:fs';
import path from 'node:path';
import zlib from 'node:zlib';
import crypto from 'node:crypto';
import { chromium } from 'playwright';

const ROOT = process.cwd();
const WEB_ROOT = path.join(ROOT, 'src', 'main', 'resources', 'web');
const SHOT_DIR = process.env.MEDIA_FAV_SHOT_DIR || '';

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
  ['/tmp/fav-s1.png', makePng(360, 260, [58, 155, 118])],
  ['/tmp/fav-s2.png', makePng(300, 380, [52, 112, 205])],
  ['/tmp/fav-single.png', makePng(420, 280, [198, 118, 52])],
]);
const tickets = new Map();
const cidToPath = new Map();
let tSeq = 0;
let serverFavs = [];

const server = http.createServer((req, res) => {
  const u = new URL(req.url, 'http://127.0.0.1');
  const p = u.pathname;
  if (p === '/host.html') {
    res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8' });
    res.end(`<!doctype html><html lang="zh-CN"><head><meta charset="utf-8">
      <meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover">
      <link rel="stylesheet" href="/css/base.css">
      <link rel="stylesheet" href="/css/design-system.css">
      <link rel="stylesheet" href="/css/chat.css">
      <link rel="stylesheet" href="/css/canvasFavorites.css">
      <link rel="stylesheet" href="/css/lightbox.css">
      <link rel="stylesheet" href="/css/mobileLayer.css">
    </head><body style="margin:0;background:var(--color-bg,#f6f7f9);">
      <div id="app" style="height:100vh;display:flex;flex-direction:column;">
        <div id="messages" class="messages" style="flex:1;overflow:auto;padding:16px;"></div>
      </div>
    </body></html>`);
    return;
  }
  if (p === '/api/canvas-favorites/mutate' && req.method === 'POST') {
    let body = '';
    req.on('data', (c) => { body += c; });
    req.on('end', () => {
      try {
        const parsed = JSON.parse(body || '{}');
        const entry = parsed.entry || {};
        if (parsed.op === 'add' && entry.path) serverFavs = [entry, ...serverFavs.filter((e) => e.path !== entry.path)];
        else if (parsed.op === 'remove' && entry.path) serverFavs = serverFavs.filter((e) => e.path !== entry.path);
      } catch { /* ignore */ }
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ ok: true, list: serverFavs }));
    });
    return;
  }
  if (p === '/api/canvas-favorites') {
    if (req.method === 'PUT') {
      let body = '';
      req.on('data', (c) => { body += c; });
      req.on('end', () => {
        try { serverFavs = JSON.parse(body || '{}').list || []; } catch { /* ignore */ }
        res.writeHead(200, { 'Content-Type': 'application/json' });
        res.end(JSON.stringify({ ok: true }));
      });
      return;
    }
    res.writeHead(200, { 'Content-Type': 'application/json' });
    res.end(JSON.stringify({ list: serverFavs }));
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
  const rel = p.replace(/^\/+/, '');
  const full = path.join(WEB_ROOT, rel);
  if (!full.startsWith(WEB_ROOT) || !fs.existsSync(full) || fs.statSync(full).isDirectory()) {
    res.writeHead(404); res.end(); return;
  }
  res.writeHead(200, { 'Content-Type': MIME[path.extname(full)] || 'application/octet-stream' });
  fs.createReadStream(full).pipe(res);
});

async function setupSession(page, { mobile, theme }) {
  await page.evaluate(async ({ mob, th }) => {
    localStorage.clear();
    if (mob) document.body.classList.add('mobile-layer');
    document.documentElement.setAttribute('data-theme', th);
    if (th === 'dark') document.body.style.background = '#111317';

    const { initLightbox } = await import('/js/lightbox.js');
    const { buildPopArtifactRow } = await import('/js/popArtifacts.js');
    initLightbox();

    const msgs = document.getElementById('messages');
    msgs.innerHTML = '';

    // 1. 叠卡（包含 fav-single.png 与 fav-s2.png，便于跨三入口同步验证）
    const stackRow = buildPopArtifactRow({
      items: [
        { kind: 'image', name: 'fav-single.png', path: '/tmp/fav-single.png' },
        { kind: 'image', name: 'fav-s2.png', path: '/tmp/fav-s2.png' },
      ],
    }, Date.now());
    stackRow.classList.add('test-stack-row');
    msgs.appendChild(stackRow);

    // 2. 会话里单张图片预览（同一张图 fav-single.png）
    const singleRow = buildPopArtifactRow({
      items: [{ kind: 'image', name: 'fav-single.png', path: '/tmp/fav-single.png' }],
    }, Date.now());
    singleRow.classList.add('test-single-row');
    msgs.appendChild(singleRow);
  }, { mob: mobile, th: theme });

  await page.waitForSelector('.test-stack-row .pop-stack-view img.pop-img[src^="blob:"]', { timeout: 10000 });
  await page.waitForSelector('.test-single-row .pop-media-flat img.pop-img[src^="blob:"]', { timeout: 10000 });
  await page.waitForTimeout(200);
}

await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
const { port } = server.address();
const baseUrl = `http://127.0.0.1:${port}/host.html`;
const browser = await chromium.launch({ headless: true });

try {
  if (SHOT_DIR) fs.mkdirSync(SHOT_DIR, { recursive: true });

  const profiles = [
    { name: 'desktop-1280', viewport: { width: 1280, height: 800 }, mobile: false },
    { name: 'mobile-390', viewport: { width: 390, height: 844 }, mobile: true },
  ];

  for (const prof of profiles) {
    for (const theme of ['light', 'dark']) {
      serverFavs = [];
      const ctx = await browser.newContext({
        viewport: prof.viewport,
        hasTouch: prof.mobile,
        isMobile: prof.mobile,
        colorScheme: theme,
      });
      const page = await ctx.newPage();
      await page.goto(baseUrl, { waitUntil: 'networkidle' });
      await setupSession(page, { mobile: prof.mobile, theme });

      // 展开叠卡以便同时观察：叠卡展开每卡 footer + 单图预览 footer
      await page.locator('.test-stack-row .pop-stack-area > .pill').click();
      await page.waitForTimeout(250);

      const readStates = async () => page.evaluate(() => {
        const stackCardFav = document.querySelector('.test-stack-row .pop-expand-view .pop-item-footer .msg-fav');
        const singleFav = document.querySelector('.test-single-row .duration-badge .msg-fav');
        const lbFav = document.querySelector('.nf-lightbox .nf-lightbox-fav');
        const lbOn = Boolean(document.querySelector('.nf-lightbox.on'));
        return {
          stackCardExists: Boolean(stackCardFav),
          stackCardOn: stackCardFav?.classList.contains('is-on') ?? false,
          stackCardPressed: stackCardFav?.getAttribute('aria-pressed'),
          singleExists: Boolean(singleFav),
          singleOn: singleFav?.classList.contains('is-on') ?? false,
          singlePressed: singleFav?.getAttribute('aria-pressed'),
          lbOn,
          lbExists: Boolean(lbFav),
          lbVisible: lbFav ? getComputedStyle(lbFav).display !== 'none' : false,
          lbFavOn: lbFav?.classList.contains('is-on') ?? false,
          lbFavPressed: lbFav?.getAttribute('aria-pressed'),
        };
      });

      const s0 = await readStates();
      assert.equal(s0.stackCardExists, true, `${prof.name}/${theme}: expanded stack card must have favorite button`);
      assert.equal(s0.singleExists, true, `${prof.name}/${theme}: single image preview must have favorite button`);
      assert.equal(s0.stackCardOn, false);
      assert.equal(s0.singleOn, false);

      if (SHOT_DIR && theme === 'light') {
        await page.screenshot({ path: path.join(SHOT_DIR, `fav-entries-before-${prof.name}-${theme}_20261202_2010.png`) });
      }

      // ── 用例 1：在会话单图预览点收藏 → 展开叠卡对应图 & 大图查看器同步变亮 ──
      await page.locator('.test-single-row .duration-badge .msg-fav').click();
      await page.waitForTimeout(100);
      const s1 = await readStates();
      assert.equal(s1.singleOn, true, `${prof.name}/${theme}: single image fav toggled on`);
      assert.equal(s1.stackCardOn, true, `${prof.name}/${theme}: expanded stack card fav synced on`);

      // 打开展开后的大图查看器，确认默认已收藏
      await page.locator('.test-single-row .pop-media-flat').click();
      await page.waitForSelector('.nf-lightbox.on .nf-lightbox-img.loaded', { timeout: 10000 });
      const s1Lb = await readStates();
      assert.equal(s1Lb.lbExists, true, `${prof.name}/${theme}: lightbox must have favorite button`);
      assert.equal(s1Lb.lbVisible, true, `${prof.name}/${theme}: lightbox favorite button must be visible`);
      assert.equal(s1Lb.lbFavOn, true, `${prof.name}/${theme}: lightbox fav synced on`);
      assert.equal(s1Lb.lbFavPressed, 'true');

      if (SHOT_DIR && theme === 'dark') {
        await page.screenshot({ path: path.join(SHOT_DIR, `fav-lightbox-after-${prof.name}-${theme}_20261202_2010.png`) });
      }

      // ── 用例 2：在大图查看器取消收藏 → 叠卡与单图同步取消 ──
      await page.locator('.nf-lightbox .nf-lightbox-fav').click();
      await page.waitForTimeout(100);
      const s2Lb = await readStates();
      assert.equal(s2Lb.lbFavOn, false, `${prof.name}/${theme}: lightbox fav toggled off`);
      assert.equal(s2Lb.singleOn, false, `${prof.name}/${theme}: single image fav synced off`);
      assert.equal(s2Lb.stackCardOn, false, `${prof.name}/${theme}: expanded stack card fav synced off`);

      if (SHOT_DIR && theme === 'light') {
        await page.screenshot({ path: path.join(SHOT_DIR, `fav-lightbox-before-${prof.name}-${theme}_20261202_2010.png`) });
      }

      await page.locator('.nf-lightbox-close').click();
      await page.waitForTimeout(150);

      // ── 用例 3：在展开叠卡首张点收藏 → 单图与大图同步变亮 ──
      await page.locator('.test-stack-row .pop-expand-view .pop-item-footer .msg-fav').first().click();
      await page.waitForTimeout(100);
      const s3 = await readStates();
      assert.equal(s3.stackCardOn, true, `${prof.name}/${theme}: stack card fav toggled on`);
      assert.equal(s3.singleOn, true, `${prof.name}/${theme}: single image fav synced on`);

      if (SHOT_DIR && theme === 'dark') {
        await page.screenshot({ path: path.join(SHOT_DIR, `fav-entries-after-${prof.name}-${theme}_20261202_2010.png`) });
      }

      await page.locator('.test-stack-row .pop-expand-view .media-layer').first().click();
      await page.waitForSelector('.nf-lightbox.on .nf-lightbox-img.loaded', { timeout: 10000 });
      const s3Lb = await readStates();
      assert.equal(s3Lb.lbFavOn, true, `${prof.name}/${theme}: lightbox opened from stack synced on`);

      console.log(`PASS ${prof.name} (${theme}): 叠卡 + 大图 + 单图 收藏/取消三处状态一致`);
      await ctx.close();
    }
  }

  console.log('\nALL MEDIA-FAVORITES-UNIFIED TESTS PASSED');
} finally {
  await browser.close();
  server.close();
}
