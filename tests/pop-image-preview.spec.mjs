// pop-image-preview.spec.mjs — Pop 图片预览自愈、堆叠卡懒加载、失败态可见性与同路径内容更新验收
import assert from 'node:assert/strict';
import http from 'node:http';
import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';
import zlib from 'node:zlib';
import { fileURLToPath } from 'node:url';
import { chromium } from '../node_modules/playwright/index.mjs';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const REPO_ROOT = path.resolve(__dirname, '..');
const WEB_ROOT = path.join(REPO_ROOT, 'src', 'main', 'resources', 'web');

function makePng(w, h, rgba = [255, 0, 0, 255]) {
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

const PNG_1x1 = makePng(1, 1, [255, 0, 0, 255]);
const PNG_2x2 = makePng(2, 2, [0, 255, 0, 255]);

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'application/javascript; charset=utf-8',
  '.mjs': 'application/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
};

function startTestServer() {
  const files = new Map(); // absPath -> Buffer
  const tickets = new Map(); // token -> { path, exp }
  let ticketSeq = 0;
  let ticketExpireAfterMs = 60_000;
  let forceAuthFailCount = 0;
  let forceDeterministicReject = null; // path -> reason
  let alwaysFailPath = null;
  let nfObjRequests = 0;
  let nfFileRequests = 0;
  let nfTicketRequests = 0;
  let failNfObjWith401 = false;

  const shaCid = (buf) => crypto.createHash('sha256').update(buf).digest('hex').slice(0, 32);

  const server = http.createServer(async (req, res) => {
    const u = new URL(req.url || '/', 'http://127.0.0.1');
    const p = u.pathname;

    if (p === '/harness.html') {
      res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8' });
      res.end(`<!doctype html><html><head><meta charset="utf-8">
        <link rel="stylesheet" href="/css/design-system.css">
        <link rel="stylesheet" href="/css/chat.css">
      </head><body style="margin:0;padding:16px;background:#fff;">
        <div id="host" class="messages"></div>
      </body></html>`);
      return;
    }

    if (p === '/api/nf-ticket' && req.method === 'POST') {
      nfTicketRequests++;
      const chunks = [];
      for await (const c of req) chunks.push(c);
      const body = JSON.parse(Buffer.concat(chunks).toString('utf8') || '{}');
      if (forceAuthFailCount > 0) {
        forceAuthFailCount--;
        res.writeHead(403, { 'Content-Type': 'text/plain', 'X-Nf-Reason': 'credential-required' });
        res.end('credential-required');
        return;
      }
      const out = {};
      const rejected = [];
      for (const fp of (body.paths || [])) {
        if (forceDeterministicReject && forceDeterministicReject.has(fp)) {
          rejected.push({ path: fp, reason: forceDeterministicReject.get(fp) });
          continue;
        }
        const buf = files.get(fp);
        if (!buf) {
          rejected.push({ path: fp, reason: 'not-found' });
          continue;
        }
        const tok = `tk-${++ticketSeq}`;
        const exp = Date.now() + ticketExpireAfterMs;
        tickets.set(tok, { path: fp, exp });
        out[fp] = { t: tok, exp, size: buf.length, cid: shaCid(buf) };
      }
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ tickets: out, rejected }));
      return;
    }

    if (p.startsWith('/api/nf-obj/')) {
      nfObjRequests++;
      if (failNfObjWith401) {
        res.writeHead(500, { 'Content-Type': 'text/plain' });
        res.end('obj-unavailable');
        return;
      }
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
      nfFileRequests++;
      const fp = u.searchParams.get('path') || '';
      const tk = u.searchParams.get('ticket') || '';
      if (alwaysFailPath && fp === alwaysFailPath) {
        res.writeHead(403, { 'Content-Type': 'text/plain', 'X-Nf-Reason': 'credential-required' });
        res.end('denied');
        return;
      }
      if (!tk) {
        res.writeHead(401, { 'Content-Type': 'text/plain', 'X-Nf-Reason': 'credential-required' });
        res.end('missing ticket');
        return;
      }
      const rec = tickets.get(tk);
      if (!rec || rec.path !== fp) {
        res.writeHead(403, { 'Content-Type': 'text/plain', 'X-Nf-Reason': 'invalid-ticket' });
        res.end('invalid ticket');
        return;
      }
      if (Date.now() > rec.exp) {
        res.writeHead(403, { 'Content-Type': 'text/plain', 'X-Nf-Reason': 'expired' });
        res.end('expired');
        return;
      }
      const buf = files.get(fp);
      if (!buf) { res.writeHead(404); res.end('missing'); return; }
      res.writeHead(200, { 'Content-Type': 'image/png', 'Cache-Control': 'no-store' });
      res.end(buf);
      return;
    }

    const rel = p.replace(/^\/+/, '');
    const full = path.join(WEB_ROOT, rel);
    if (full.startsWith(WEB_ROOT) && fs.existsSync(full) && fs.statSync(full).isFile()) {
      const ext = path.extname(full).toLowerCase();
      res.writeHead(200, { 'Content-Type': MIME[ext] || 'application/octet-stream' });
      fs.createReadStream(full).pipe(res);
      return;
    }
    res.writeHead(404);
    res.end('not found');
  });

  return new Promise((resolve) => {
    server.listen(0, '127.0.0.1', () => {
      const addr = /** @type {import('node:net').AddressInfo} */ (server.address());
      resolve({
        base: `http://127.0.0.1:${addr.port}`,
        files,
        tickets,
        setExpireAfterMs: (ms) => { ticketExpireAfterMs = ms; },
        setForceAuthFailCount: (n) => { forceAuthFailCount = n; },
        setFailNfObjWith401: (v) => { failNfObjWith401 = v; },
        setAlwaysFailPath: (fp) => { alwaysFailPath = fp; },
        setDeterministicReject: (m) => { forceDeterministicReject = m; },
        stats: () => ({ nfObjRequests, nfFileRequests, nfTicketRequests }),
        resetStats: () => { nfObjRequests = 0; nfFileRequests = 0; nfTicketRequests = 0; },
        close: () => new Promise((r) => server.close(r)),
      });
    });
  });
}

const srv = await startTestServer();
const browser = await chromium.launch({ headless: true });

try {
  // ── T1: 堆叠卡多图 + 票过期后懒加载（推进计时器）→ 自动重铸并加载成功 ──
  {
    const ctx = await browser.newContext({ viewport: { width: 1280, height: 800 } });
    const page = await ctx.newPage();
    srv.resetStats();
    srv.setFailNfObjWith401(true); // 走 ticketUrl (/api/nf-file?ticket=...) 路径以触发懒加载过期票
    srv.setExpireAfterMs(200);    // 200ms 短票 TTL
    const items = [];
    for (let i = 0; i < 6; i++) {
      const fp = `D:/test-pop/stack-${i}.png`;
      srv.files.set(fp, PNG_1x1);
      items.push({ kind: 'image', name: `stack-${i}.png`, path: fp });
    }
    await page.goto(`${srv.base}/harness.html`);
    await page.evaluate(async (its) => {
      window.__nfPopHealBackoffMs = [20, 40, 80];
      const pop = await import('/js/popArtifacts.js');
      const row = pop.buildPopArtifactRow(pop.parsePopPayload('___POP_JSON___' + JSON.stringify({ items: its })));
      document.getElementById('host').appendChild(row);
    }, items);

    // 等待超过 200ms 让首轮铸出的票全部过期，再恢复正常 TTL 并展开堆叠卡触发懒加载
    await page.waitForTimeout(350);
    srv.setExpireAfterMs(60_000);
    const mintsBeforeExpand = srv.stats().nfTicketRequests;
    await page.locator('.ds-media-stack__pill').click();
    await page.waitForTimeout(800);

    const expandState = await page.evaluate(() => {
      const imgs = [...document.querySelectorAll('.pop-expand-view img.pop-img')];
      return {
        total: imgs.length,
        loaded: imgs.filter(im => im.naturalWidth > 0).length,
        failed: imgs.filter(im => im.classList.contains('nf-img-failed')).length,
      };
    });
    assert.equal(expandState.total, 6);
    assert.equal(expandState.loaded, 6, 'T1: 票过期后展开懒加载必须全部重铸并加载成功');
    assert.equal(expandState.failed, 0, 'T1: 不得残留失败标记');
    assert.ok(srv.stats().nfTicketRequests > mintsBeforeExpand, 'T1: 必须向服务端重新铸票');
    await ctx.close();
    console.log('PASS T1: 堆叠卡多图+票过期后懒加载自动重铸成功');
  }

  // ── T2: 一次多图并发（29 张）+ 瞬态 401/403 断线窗恢复后自动带退避自愈 ──
  {
    const ctx = await browser.newContext({ viewport: { width: 1280, height: 800 } });
    const page = await ctx.newPage();
    srv.resetStats();
    srv.setFailNfObjWith401(false);
    srv.setForceAuthFailCount(2); // 首轮 2 次 /api/nf-ticket 403，模拟瞬态断线恢复
    const items = [];
    for (let i = 0; i < 29; i++) {
      const fp = `D:/test-pop/concurrent-${i}.png`;
      srv.files.set(fp, PNG_1x1);
      items.push({ kind: 'image', name: `concurrent-${i}.png`, path: fp });
    }
    await page.goto(`${srv.base}/harness.html`);
    await page.evaluate(async (its) => {
      window.__nfPopHealBackoffMs = [40, 80, 160];
      const pop = await import('/js/popArtifacts.js');
      const row = pop.buildPopArtifactRow(pop.parsePopPayload('___POP_JSON___' + JSON.stringify({ items: its })));
      document.getElementById('host').appendChild(row);
    }, items);

    await page.waitForTimeout(800);
    await page.locator('.ds-media-stack__pill').click();
    await page.waitForTimeout(1000);

    const state29 = await page.evaluate(() => {
      const imgs = [...document.querySelectorAll('.pop-expand-view img.pop-img')];
      return {
        total: imgs.length,
        loaded: imgs.filter(im => im.naturalWidth > 0).length,
        failed: imgs.filter(im => im.classList.contains('nf-img-failed')).length,
      };
    });
    assert.equal(state29.total, 29);
    assert.equal(state29.loaded, 29, 'T2: 29 张并发遇瞬态 403 恢复后必须全部自愈加载成功');
    assert.equal(state29.failed, 0);
    await ctx.close();
    console.log('PASS T2: 29 张多图并发+瞬态 403 自动退避自愈无永久失败');
  }

  // ── T3: 终态失败可读错误态居中可见（不被 overflow:hidden 裁掉）+ 点击重试恢复 ──
  {
    const ctx = await browser.newContext({ viewport: { width: 1280, height: 800 } });
    const page = await ctx.newPage();
    srv.resetStats();
    srv.setFailNfObjWith401(true);
    const fp = 'D:/test-pop/fail-ui.png';
    const fp2 = 'D:/test-pop/ok-ui.png';
    srv.files.set(fp, PNG_1x1);
    srv.files.set(fp2, PNG_1x1);
    srv.setAlwaysFailPath(fp);

    await page.goto(`${srv.base}/harness.html`);
    await page.evaluate(async ([a, b]) => {
      window.__nfPopHealBackoffMs = [15, 25];
      const pop = await import('/js/popArtifacts.js');
      const row = pop.buildPopArtifactRow(pop.parsePopPayload('___POP_JSON___' + JSON.stringify({
        items: [
          { kind: 'image', name: 'fail-ui.png', path: a },
          { kind: 'image', name: 'ok-ui.png', path: b },
        ],
      })));
      document.getElementById('host').appendChild(row);
    }, [fp, fp2]);

    await page.waitForTimeout(400);
    const uiCheck = await page.evaluate(() => {
      const layer = document.querySelector('.pop-stack-view .media-layer');
      const note = layer.querySelector('.nf-media-failed-note');
      const retry = layer.querySelector('button.nf-media-retry');
      const lr = layer.getBoundingClientRect();
      const nr = note ? note.getBoundingClientRect() : null;
      const rr = retry ? retry.getBoundingClientRect() : null;
      return {
        noteText: note ? note.textContent : '',
        noteInLayer: !!nr && nr.height > 0 && nr.top >= lr.top && nr.bottom <= lr.bottom,
        retryInLayer: !!rr && rr.height > 0 && rr.top >= lr.top && rr.bottom <= lr.bottom,
      };
    });
    assert.ok(uiCheck.noteText.includes('fail-ui.png'), 'T3: 必须展示可读失败文件名');
    assert.equal(uiCheck.noteInLayer, true, 'T3: 错误提示必须在卡片内可见（不能被裁掉）');
    assert.equal(uiCheck.retryInLayer, true, 'T3: 重试按钮必须在卡片内可见且可点击');

    // 恢复服务端，点击重试按钮应成功恢复
    srv.setAlwaysFailPath(null);
    await page.locator('.pop-stack-view .media-layer button.nf-media-retry').first().click();
    await page.waitForTimeout(400);
    const recovered = await page.evaluate(() => {
      const img = document.querySelector('.pop-stack-view .media-layer img.pop-img');
      return { w: img.naturalWidth, failed: img.classList.contains('nf-img-failed') };
    });
    assert.ok(recovered.w > 0 && !recovered.failed, 'T3: 点击重试后应成功加载并清除失败态');
    await ctx.close();
    console.log('PASS T3: 失败态提示与重试按钮在堆叠卡内居中可见，点击重试恢复');
  }

  // ── T4: 同路径内容变更后预览必须更新（V1 -> 覆盖 V2，不发事件）──
  {
    const ctx = await browser.newContext({ viewport: { width: 1280, height: 800 } });
    const page = await ctx.newPage();
    srv.resetStats();
    srv.setFailNfObjWith401(false);
    const fp = 'D:/test-pop/overwrite.png';
    srv.files.set(fp, PNG_1x1);

    await page.goto(`${srv.base}/harness.html`);
    const w1 = await page.evaluate(async (p) => {
      const pop = await import('/js/popArtifacts.js');
      const row = pop.buildPopArtifactRow(pop.parsePopPayload('___POP_JSON___' + JSON.stringify({
        items: [{ kind: 'image', name: 'overwrite.png', path: p }],
      })));
      document.getElementById('host').appendChild(row);
      await new Promise(r => setTimeout(r, 300));
      return row.querySelector('img.pop-img').naturalWidth;
    }, fp);
    assert.equal(w1, 1, 'T4: 首次预览应为 V1 (1px)');

    // 同一内容再渲染一次：应命中缓存（零新增字节请求）
    const objBeforeUnchanged = srv.stats().nfObjRequests;
    await page.evaluate(async (p) => {
      const pop = await import('/js/popArtifacts.js');
      const row = pop.buildPopArtifactRow(pop.parsePopPayload('___POP_JSON___' + JSON.stringify({
        items: [{ kind: 'image', name: 'overwrite.png', path: p }],
      })));
      document.getElementById('host').appendChild(row);
      await new Promise(r => setTimeout(r, 200));
    }, fp);
    assert.equal(srv.stats().nfObjRequests, objBeforeUnchanged, 'T4: 内容未变时应命中缓存零字节抓取');

    // 覆盖磁盘同一路径为 V2 (2x2 PNG)，不发 nf-cache-invalidate 事件
    srv.files.set(fp, PNG_2x2);
    const w2 = await page.evaluate(async (p) => {
      const pop = await import('/js/popArtifacts.js');
      const row = pop.buildPopArtifactRow(pop.parsePopPayload('___POP_JSON___' + JSON.stringify({
        items: [{ kind: 'image', name: 'overwrite.png', path: p }],
      })));
      document.getElementById('host').appendChild(row);
      await new Promise(r => setTimeout(r, 400));
      return row.querySelector('img.pop-img').naturalWidth;
    }, fp);
    assert.equal(w2, 2, 'T4: 同路径内容覆盖后第二次预览必须是 V2 (2px)');
    await ctx.close();
    console.log('PASS T4: 同路径覆盖后预览实时更新为新内容，未变更时零重复取数');
  }

  // ── T5: 预览与点开走同一套授权（nfViewerUrl + /api/nf-ticket）──
  {
    const ctx = await browser.newContext({ viewport: { width: 1280, height: 800 } });
    const page = await ctx.newPage();
    const fp = 'D:/test-pop/auth-parity.png';
    srv.files.set(fp, PNG_2x2);
    srv.setDeterministicReject(new Map([[fp, 'path-denied']]));
    await page.goto(`${srv.base}/harness.html`);
    const openBlocked = await page.evaluate(async (p) => {
      const { nfViewerUrl } = await import('/js/nfFileCache.js');
      try {
        await nfViewerUrl({ absPath: p, objectUrl: null });
        return false;
      } catch {
        return true;
      }
    }, fp);
    assert.equal(openBlocked, true, 'T5: 凭据/路径被拒时点开链路同样被拒，不绕过授权');
    srv.setDeterministicReject(null);
    await ctx.close();
    console.log('PASS T5: 预览与点开走同一套授权判据');
  }

  console.log('\nALL 5 POP-IMAGE-PREVIEW TESTS PASSED');
} finally {
  await browser.close();
  await srv.close();
}
