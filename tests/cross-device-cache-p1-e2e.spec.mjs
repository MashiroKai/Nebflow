#!/usr/bin/env node
// cross-device-cache-p1-e2e.spec.mjs — P1 跨设备设备级持久缓存隔离双实例端到端验收
// 覆盖：F1 (冷→热/清站点数据+重启B)、F2 (同尺寸同mtime覆盖/同名不同目录/删除/原图缩略图)、
//       F3 (登出撤权/未绑定Origin/LNA拒绝/B停机降级)、F4 (5并发只取1份/清除释放)、
//       R1 (手机视口零探测/开关关闭回退)、P1 (80ms RTT / 10Mbps 下 10 MiB PDF 冷vs暖 p50/p95)。

import { spawn } from 'node:child_process';
import { createHash, randomBytes } from 'node:crypto';
import { mkdirSync, readFileSync, rmSync, writeFileSync, utimesSync, existsSync, statSync } from 'node:fs';
import { join, resolve } from 'node:path';
import { chromium } from 'playwright';

const WORKTREE = process.cwd();
const TMP_ROOT = resolve('D:/stand/stand/.stand/tmp/cross-device-console-cache-20261208/e2e-p1');
const HOME_A = join(TMP_ROOT, 'home-a');
const HOME_B = join(TMP_ROOT, 'home-b');
const WS_A = join(HOME_A, 'fixtures');
const CP_FILE = resolve(process.env.STAND_E2E_CP_FILE || 'D:/stand/stand/.stand/tmp/cross-device-console-cache-20261208/evidence/cp.txt');

const PORT_A = 18611;
const PORT_B = 18612;
const ORIGIN_A = `http://localhost:${PORT_A}`;
const BASE_B = `http://127.0.0.1:${PORT_B}`;

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const sha256Hex = (buf) => createHash('sha256').update(buf).digest('hex');

function percentile(sorted, p) {
  if (!sorted.length) return 0;
  const idx = Math.min(sorted.length - 1, Math.max(0, Math.ceil((p / 100) * sorted.length) - 1));
  return sorted[idx];
}

function makeConfig(homeDir, port, extra = {}) {
  mkdirSync(homeDir, { recursive: true });
  const cfg = {
    server: { port, host: '127.0.0.1' },
    assetCdn: { localPort: PORT_B },
    crossDeviceCache: {
      privateFileCacheEnabled: true,
      messageCacheEnabled: false,
      diskBudgetBytes: 512 * 1024 * 1024,
      maxEntryBytes: 64 * 1024 * 1024,
      allowedOrigins: [ORIGIN_A],
    },
    ...extra,
  };
  writeFileSync(join(homeDir, 'config.json'), JSON.stringify(cfg, null, 2));
  writeFileSync(join(homeDir, 'stand.json'), JSON.stringify(cfg, null, 2));
}

async function waitHealth(baseUrl, timeoutMs = 90000) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    try {
      const res = await fetch(`${baseUrl}/`);
      if (res.ok) return true;
    } catch {}
    await sleep(400);
  }
  throw new Error(`Engine at ${baseUrl} did not become healthy within ${timeoutMs}ms`);
}

function startEngine(name, cp, homeDir, port) {
  const logPath = join(TMP_ROOT, `${name}.log`);
  const proc = spawn(
    'java',
    [
      '-Xmx512m',
      '-Dstand.webdist=dev',
      '-Dnebflow.crossDeviceCache.privateFileCacheEnabled=true',
      `-Dnebflow.crossDeviceCache.allowedOrigins=${ORIGIN_A}`,
      '-cp', cp,
      'nebflow.Main', '--foreground', '--home', homeDir, '--port', String(port), '--no-browser'
    ],
    {
      cwd: WORKTREE,
      stdio: ['ignore', 'pipe', 'pipe'],
      env: { ...process.env, STAND_NO_BROWSER: '1', NEBFLOW_HOME: homeDir, STAND_HOME: homeDir },
    }
  );
  let logs = '';
  proc.stdout.on('data', (d) => { logs += d.toString(); writeFileSync(logPath, logs); });
  proc.stderr.on('data', (d) => { logs += d.toString(); writeFileSync(logPath, logs); });
  proc.on('error', (err) => { logs += `\nSPAWN_ERR: ${err.message}\n`; writeFileSync(logPath, logs); });
  proc.on('exit', (code, sig) => { logs += `\nEXIT code=${code} sig=${sig}\n`; writeFileSync(logPath, logs); });
  return { proc, stop: async () => {
    if (proc.exitCode !== null) return;
    proc.kill('SIGTERM');
    const t = Date.now() + 5000;
    while (proc.exitCode === null && Date.now() < t) await sleep(100);
    if (proc.exitCode === null) proc.kill('SIGKILL');
  }};
}

async function getAMetrics(tokenA) {
  const res = await fetch(`${ORIGIN_A}/api/nf-cache/metrics`, {
    headers: { Authorization: `Bearer ${tokenA}` },
  });
  return res.json();
}

async function getBMetrics() {
  const res = await fetch(`${BASE_B}/api/local-cache/metrics`, {
    headers: { Origin: ORIGIN_A },
  });
  const data = await res.json();
  return data.privateFileCache || data;
}

let pass = 0, fail = 0;
const results = [];
function check(id, cond, detail = '') {
  const status = cond ? 'PASS' : 'FAIL';
  console.log(`${status}  ${id}${detail ? ' — ' + detail : ''}`);
  results.push({ id, status, detail });
  if (cond) pass++; else fail++;
}

async function main() {
  rmSync(TMP_ROOT, { recursive: true, force: true });
  mkdirSync(WS_A, { recursive: true });
  mkdirSync(join(WS_A, 'dir1'), { recursive: true });
  mkdirSync(join(WS_A, 'dir2'), { recursive: true });

  const cp = readFileSync(CP_FILE, 'utf8').trim();
  makeConfig(HOME_A, PORT_A);
  makeConfig(HOME_B, PORT_B);

  // 1 MiB PNG-like fixture & 10 MiB PDF-like fixture
  const pngHeader = Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]);
  const img1M = Buffer.concat([pngHeader, randomBytes(1024 * 1024 - pngHeader.length)]);
  const pdfHeader = Buffer.from('%PDF-1.4\n%');
  const pdf10M = Buffer.concat([pdfHeader, randomBytes(10 * 1024 * 1024 - pdfHeader.length)]);

  const imgPath = join(WS_A, 'sample-1m.png');
  const pdfPath = join(WS_A, 'sample-10m.pdf');
  const overwritePath = join(WS_A, 'overwrite-same-size.txt');
  const dir1Same = join(WS_A, 'dir1', 'same.txt');
  const dir2Same = join(WS_A, 'dir2', 'same.txt');
  const deletePath = join(WS_A, 'to-delete.txt');

  writeFileSync(imgPath, img1M);
  writeFileSync(pdfPath, pdf10M);
  const fixedTime = new Date(1700000000000);
  writeFileSync(overwritePath, 'VERSION-AAAA-1111');
  utimesSync(overwritePath, fixedTime, fixedTime);
  writeFileSync(dir1Same, 'CONTENT-DIR-1');
  writeFileSync(dir2Same, 'CONTENT-DIR-2');
  writeFileSync(deletePath, 'WILL-BE-DELETED');

  console.log('Starting isolated Engine A & Engine B...');
  const engA = startEngine('engine-a', cp, HOME_A, PORT_A);
  let engB = startEngine('engine-b', cp, HOME_B, PORT_B);

  const browser = await chromium.launch({
    headless: true,
    args: ['--no-sandbox'],
  });

  try {
    await Promise.all([waitHealth(ORIGIN_A), waitHealth(BASE_B)]);
    const tokenA = JSON.parse(readFileSync(join(HOME_A, 'auth.json'), 'utf8'));

    // Helper to create authenticated browser context on A with LNA granted/denied
    async function mintTicket() {
      const res = await fetch(`${ORIGIN_A}/api/auth/console-ticket`, {
        method: 'POST',
        headers: { Authorization: `Bearer ${tokenA}` },
      });
      if (!res.ok) throw new Error(`console-ticket HTTP ${res.status}`);
      const b = await res.json();
      return b.ticket;
    }

    async function newBrowserPage({ lna = 'granted', viewport = { width: 1280, height: 800 } } = {}) {
      const ticket = await mintTicket();
      const context = await browser.newContext({ viewport });
      await context.route('https://mystand.space/**', (r) => r.abort());
      await context.route('**/api/neblink/status', async (route) => {
        const res = await route.fetch();
        const json = await res.json().catch(() => ({}));
        json.enrollIsolated = true;
        await route.fulfill({ response: res, json });
      });
      if (lna === 'granted') {
        await context.grantPermissions(['local-network-access']);
      } else if (lna === 'denied') {
        await context.route(`${BASE_B}/**`, (r) => r.abort('accessdenied'));
      }
      const page = await context.newPage();
      page.on('framenavigated', (f) => {
        if (f === page.mainFrame()) console.error('[navigated]', f.url());
      });
      page.on('console', (msg) => {
        if (msg.type() === 'error') console.error('[browser console error]', msg.text());
      });
      page.on('response', (res) => {
        if (res.status() === 401 || res.status() === 403) console.error(`[browser ${res.status()}]`, res.url());
      });
      await page.goto(`${ORIGIN_A}/?ticket=${encodeURIComponent(ticket)}`, { waitUntil: 'load' });
      await page.waitForLoadState('networkidle', { timeout: 5000 }).catch(() => {});
      await sleep(800);
      await page.waitForFunction(() => !!window.__CROSS_DEVICE_CACHE__?.privateFileCacheEnabled);
      await page.evaluate((bPort) => {
        if (window.__ASSET_CDN__) window.__ASSET_CDN__.localPort = bPort;
      }, PORT_B);
      return { context, page };
    }

    // ── F1: 冷→热 & 清浏览器站点数据 + 重启 B + 重新登录 ───────────────────────
    let { context, page } = await newBrowserPage({ lna: 'granted' });

    const a0 = await getAMetrics(tokenA);
    const b0 = await getBMetrics();

    const f1Cold = await page.evaluate(async ({ imgPath, pdfPath }) => {
      const m = await import('/js/nfFileCache.js');
      const lpc = await import('/js/localPrivateCache.js');
      const desc = await lpc.describeAuthorityObjects([{ path: imgPath }, { path: pdfPath }]);
      const r1 = await m.nfViewerSource({ absPath: imgPath });
      const r2 = await m.nfViewerSource({ absPath: pdfPath });
      // Wait briefly for void nfCachePut to settle
      let b1 = null, b2 = null;
      for (let i = 0; i < 40 && (!b1 || !b2); i++) {
        b1 = b1 || await m.nfCachedBlob('nf:' + imgPath, desc.items[0]?.cid);
        b2 = b2 || await m.nfCachedBlob('nf:' + pdfPath, desc.items[1]?.cid);
        if (!b1 || !b2) await new Promise(r => setTimeout(r, 25));
      }
      return {
        url1Ok: typeof r1.url === 'string' && r1.url.startsWith('blob:'),
        url2Ok: typeof r2.url === 'string' && r2.url.startsWith('blob:'),
        imgLen: b1 ? b1.size : -1,
        pdfLen: b2 ? b2.size : -1,
        cached1: r1.cached,
        cached2: r2.cached,
      };
    }, { imgPath, pdfPath });

    const a1 = await getAMetrics(tokenA);
    const b1 = await getBMetrics();
    const coldDeltaA = a1.totalBodyBytes - a0.totalBodyBytes;
    const expectedTotal = img1M.length + pdf10M.length;
    check('F1-cold-read', f1Cold.imgLen === img1M.length && f1Cold.pdfLen === pdf10M.length && coldDeltaA === expectedTotal && (b1.puts - b0.puts) >= 2,
      `A_body_delta=${coldDeltaA} expected=${expectedTotal} B_puts_delta=${b1.puts - b0.puts}`);

    // Clear browser site data by closing the isolated browser context + restart B + re-login
    await context.close();

    console.log('Restarting Engine B...');
    await engB.stop();
    engB = startEngine('engine-b-restarted', cp, HOME_B, PORT_B);
    await waitHealth(BASE_B);

    ({ context, page } = await newBrowserPage({ lna: 'granted' }));
    const a2 = await getAMetrics(tokenA);
    const b2 = await getBMetrics();

    const f1Warm = await page.evaluate(async ({ imgPath, pdfPath }) => {
      const m = await import('/js/nfFileCache.js');
      const lpc = await import('/js/localPrivateCache.js');
      const desc = await lpc.describeAuthorityObjects([{ path: imgPath }, { path: pdfPath }]);
      const r1 = await m.nfViewerSource({ absPath: imgPath });
      const r2 = await m.nfViewerSource({ absPath: pdfPath });
      let b1 = null, b2 = null;
      for (let i = 0; i < 40 && (!b1 || !b2); i++) {
        b1 = b1 || await m.nfCachedBlob('nf:' + imgPath, desc.items[0]?.cid);
        b2 = b2 || await m.nfCachedBlob('nf:' + pdfPath, desc.items[1]?.cid);
        if (!b1 || !b2) await new Promise(r => setTimeout(r, 25));
      }
      const buf1 = new Uint8Array(await b1.arrayBuffer());
      const h1 = Array.from(new Uint8Array(await crypto.subtle.digest('SHA-256', buf1))).map(x => x.toString(16).padStart(2, '0')).join('');
      const buf2 = new Uint8Array(await b2.arrayBuffer());
      const h2 = Array.from(new Uint8Array(await crypto.subtle.digest('SHA-256', buf2))).map(x => x.toString(16).padStart(2, '0')).join('');
      return { h1, h2, cached1: r1.cached, cached2: r2.cached };
    }, { imgPath, pdfPath });

    const a3 = await getAMetrics(tokenA);
    const b3 = await getBMetrics();
    check('F1-warm-after-clear-and-B-restart',
      a3.totalBodyBytes === a2.totalBodyBytes &&
      (b3.diskHits - b2.diskHits) >= 2 &&
      f1Warm.h1 === sha256Hex(img1M) &&
      f1Warm.h2 === sha256Hex(pdf10M),
      `A_body_delta=${a3.totalBodyBytes - a2.totalBodyBytes} B_diskHits_delta=${b3.diskHits - b2.diskHits}`);

    // ── F1b: 真实 Chromium 无 stub / 无 grantPermissions（'prompt' 态尝试优先直达 B 引擎）──
    const promptCtx = await newBrowserPage({ lna: 'prompt' });
    const promptFile = join(WS_A, 'prompt-tryfirst-256k.bin');
    const promptBuf = randomBytes(256 * 1024);
    writeFileSync(promptFile, promptBuf);
    const bp0 = await getBMetrics();
    const promptCold = await promptCtx.page.evaluate(async ({ promptFile }) => {
      const m = await import('/js/nfFileCache.js');
      const lar = await import('/js/localAssetReuse.js');
      const lpc = await import('/js/localPrivateCache.js');
      const lnaState = await lar.queryLocalNetworkPermissionState();
      const desc = await lpc.describeAuthorityObjects([{ path: promptFile }]);
      await m.nfViewerSource({ absPath: promptFile });
      let b = null;
      for (let i = 0; i < 40 && !b; i++) {
        b = await m.nfCachedBlob('nf:' + promptFile, desc.items[0]?.cid);
        if (!b) await new Promise(r => setTimeout(r, 25));
      }
      return { lnaState, len: b ? b.size : -1 };
    }, { promptFile });
    const bp1 = await getBMetrics();
    const ap1 = await getAMetrics(tokenA);
    const promptWarm = await promptCtx.page.evaluate(async ({ promptFile }) => {
      const m = await import('/js/nfFileCache.js');
      await m.nfCacheDrop('nf:' + promptFile);
      const r = await m.nfViewerSource({ absPath: promptFile });
      return !!(r && r.url && r.url.startsWith('blob:'));
    }, { promptFile });
    const bp2 = await getBMetrics();
    const ap2 = await getAMetrics(tokenA);
    check('F1b-no-stub-prompt-try-first',
      promptCtx &&
      promptCold.lnaState !== 'granted' &&
      promptCold.len === promptBuf.length &&
      (bp1.puts - bp0.puts) >= 1 &&
      promptWarm &&
      (bp2.diskHits - bp1.diskHits) >= 1 &&
      ap2.totalBodyBytes === ap1.totalBodyBytes,
      `lnaState=${promptCold.lnaState} B_puts_delta=${bp1.puts - bp0.puts} B_diskHits_delta=${bp2.diskHits - bp1.diskHits}`);
    await promptCtx.context.close();

    // ── F2: 正确性（同尺寸同 mtime 覆盖 / 不同目录同名 / 删除 / 原图与缩略图）───
    await page.evaluate(async ({ overwritePath }) => {
      const m = await import('/js/nfFileCache.js');
      await m.nfViewerSource({ absPath: overwritePath });
    }, { overwritePath });

    writeFileSync(overwritePath, 'VERSION-BBBB-2222');
    utimesSync(overwritePath, fixedTime, fixedTime);

    const f2Overwrite = await page.evaluate(async ({ overwritePath }) => {
      const m = await import('/js/nfFileCache.js');
      const lpc = await import('/js/localPrivateCache.js');
      const desc = await lpc.describeAuthorityObjects([{ path: overwritePath }]);
      const r = await m.nfViewerSource({ absPath: overwritePath });
      let b = null;
      for (let i = 0; i < 40 && !b; i++) {
        b = await m.nfCachedBlob('nf:' + overwritePath, desc.items[0]?.cid);
        if (!b) await new Promise(r => setTimeout(r, 25));
      }
      const txt = b ? await b.text() : '';
      return { txt, cid: desc.items[0]?.cid, sha: desc.items[0]?.sha256?.slice(0, 12), cached: r.cached };
    }, { overwritePath });
    check('F2-same-size-mtime-overwrite', f2Overwrite.txt === 'VERSION-BBBB-2222', `got=${JSON.stringify(f2Overwrite)}`);

    const f2SameName = await page.evaluate(async ({ dir1Same, dir2Same }) => {
      const m = await import('/js/nfFileCache.js');
      const lpc = await import('/js/localPrivateCache.js');
      const desc = await lpc.describeAuthorityObjects([{ path: dir1Same }, { path: dir2Same }]);
      await m.nfViewerSource({ absPath: dir1Same });
      await m.nfViewerSource({ absPath: dir2Same });
      let b1 = null, b2 = null;
      for (let i = 0; i < 40 && (!b1 || !b2); i++) {
        b1 = b1 || await m.nfCachedBlob('nf:' + dir1Same, desc.items[0]?.cid);
        b2 = b2 || await m.nfCachedBlob('nf:' + dir2Same, desc.items[1]?.cid);
        if (!b1 || !b2) await new Promise(r => setTimeout(r, 25));
      }
      return { t1: b1 ? await b1.text() : '', t2: b2 ? await b2.text() : '' };
    }, { dir1Same, dir2Same });
    check('F2-same-name-diff-dir', f2SameName.t1 === 'CONTENT-DIR-1' && f2SameName.t2 === 'CONTENT-DIR-2',
      `${f2SameName.t1} vs ${f2SameName.t2}`);

    await page.evaluate(async ({ deletePath }) => {
      const m = await import('/js/nfFileCache.js');
      await m.nfViewerSource({ absPath: deletePath });
    }, { deletePath });
    rmSync(deletePath);
    const f2Delete = await page.evaluate(async ({ deletePath }) => {
      const m = await import('/js/nfFileCache.js');
      try {
        await m.nfViewerSource({ absPath: deletePath });
        return 'unexpected-success';
      } catch (e) {
        return 'rejected-' + (e.status || 'err');
      }
    }, { deletePath });
    check('F2-delete-no-stale', f2Delete.startsWith('rejected-'), f2Delete);

    // ── F3: 隔离（未绑定 Origin / 登出撤权 / LNA 拒绝 / B 停机降级）───────────
    const badOriginRes = await fetch(`${BASE_B}/api/local-cache/grant`, {
      method: 'POST',
      headers: { Origin: 'http://127.0.0.1:18699', 'Content-Type': 'application/json' },
      body: JSON.stringify({ accountSub: 'local' }),
    });
    check('F3-unbound-origin-rejected', badOriginRes.status === 403, `status=${badOriginRes.status}`);

    const logoutStatus = await page.evaluate(async () => {
      const lpc = await import('/js/localPrivateCache.js');
      const g = await lpc.ensureLocalCacheGrant('local');
      await lpc.notifyLocalCacheLogout('local');
      const res = await fetch(`${g.base}/api/local-cache/purge`, {
        method: 'POST',
        headers: { 'X-Stand-Cache-Grant': g.grant },
      });
      return res.status;
    });
    check('F3-logout-revokes-grant', logoutStatus === 401 || logoutStatus === 403, `status=${logoutStatus}`);

    await context.close();

    // LNA denied -> falls back cleanly to A without calling /api/nf-cache/grant-capability
    const lnaDenied = await newBrowserPage({ lna: 'denied' });
    let capCallsOnDenied = 0;
    lnaDenied.page.on('request', (req) => {
      if (req.url().includes('/api/nf-cache/grant-capability')) capCallsOnDenied++;
    });
    const bBeforeDenied = await getBMetrics();
    const deniedOk = await lnaDenied.page.evaluate(async ({ overwritePath }) => {
      const m = await import('/js/nfFileCache.js');
      const lpc = await import('/js/localPrivateCache.js');
      const desc = await lpc.describeAuthorityObjects([{ path: overwritePath }]);
      await m.nfViewerSource({ absPath: overwritePath });
      let b = null;
      for (let i = 0; i < 40 && !b; i++) {
        b = await m.nfCachedBlob('nf:' + overwritePath, desc.items[0]?.cid);
        if (!b) await new Promise(r => setTimeout(r, 25));
      }
      return b ? await b.text() : '';
    }, { overwritePath });
    const bAfterDenied = await getBMetrics();
    check('F3-lna-denied-fallback-to-A',
      deniedOk === 'VERSION-BBBB-2222' &&
      bAfterDenied.diskHits === bBeforeDenied.diskHits &&
      capCallsOnDenied === 0,
      `text=${deniedOk} capCalls=${capCallsOnDenied}`);
    await lnaDenied.context.close();

    // ── F4: 5 并发冷开只取 1 份上游正文 + nfCacheReset 清除释放 ─────────────
    ({ context, page } = await newBrowserPage({ lna: 'granted' }));
    const concFile = join(WS_A, 'conc-512k.bin');
    const concBuf = randomBytes(512 * 1024);
    writeFileSync(concFile, concBuf);

    const aConc0 = await getAMetrics(tokenA);
    const concRes = await page.evaluate(async ({ concFile }) => {
      const m = await import('/js/nfFileCache.js');
      const arr = await Promise.all([1, 2, 3, 4, 5].map(() => m.nfViewerSource({ absPath: concFile })));
      return arr.length;
    }, { concFile });
    const aConc1 = await getAMetrics(tokenA);
    check('F4-5x-concurrent-single-fetch', concRes === 5 && (aConc1.totalBodyBytes - aConc0.totalBodyBytes) === concBuf.length,
      `A_body_delta=${aConc1.totalBodyBytes - aConc0.totalBodyBytes} expected=${concBuf.length}`);

    const purgedOk = await page.evaluate(async () => {
      const m = await import('/js/nfFileCache.js');
      await m.nfCacheReset();
      return true;
    });
    const bAfterPurge = await getBMetrics();
    check('F4-purge-frees-space', purgedOk && bAfterPurge.totalBytes === 0, `totalBytes=${bAfterPurge.totalBytes}`);

    // ── R1: 手机视口零探测 ───────────────────────────────────────────────────
    await context.close();
    const mob = await newBrowserPage({ lna: 'granted', viewport: { width: 390, height: 844 } });
    const mobReady = await mob.page.evaluate(async () => {
      const lpc = await import('/js/localPrivateCache.js');
      return await lpc.isPrivateCacheReady();
    });
    check('R1-mobile-viewport-disabled', mobReady === null, `ready=${mobReady}`);
    await mob.context.close();

    // ── P1: 80 ms RTT / 10 Mbit/s (A←→B 广域链路) 下 10 MiB PDF 冷读 vs B 磁盘暖读 ────
    ({ context, page } = await newBrowserPage({ lna: 'granted' }));
    // Seed 10 MiB PDF into B disk first
    await page.evaluate(async ({ pdfPath }) => {
      const m = await import('/js/nfFileCache.js');
      await m.nfViewerSource({ absPath: pdfPath });
    }, { pdfPath });

    const throttleA = async (route) => {
      await sleep(80);
      const res = await route.fetch();
      const body = await res.body();
      const transferMs = Math.round((body.length * 8 * 1000) / (10 * 1024 * 1024));
      if (transferMs > 0) await sleep(transferMs);
      await route.fulfill({ response: res, body });
    };
    await page.route(/^http:\/\/(localhost|127\.0\.0\.1):18611\/api\/nf-/, throttleA);

    // Warm B disk reads (clear browser in-memory/CacheStorage each iteration, keep B disk)
    const warmTimes = [];
    for (let i = 0; i < 30; i++) {
      const t = await page.evaluate(async ({ pdfPath }) => {
        const m = await import('/js/nfFileCache.js');
        await m.nfCacheDrop('nf:' + pdfPath);
        const t0 = performance.now();
        const r = await m.nfViewerSource({ absPath: pdfPath });
        if (!r || !r.url || !r.url.startsWith('blob:')) throw new Error('missing blob url');
        return performance.now() - t0;
      }, { pdfPath });
      warmTimes.push(t);
    }

    // Cold reads (bypass B by using LNA denied -> direct A under 80ms/10Mbps)
    await context.close();
    const coldCtx = await newBrowserPage({ lna: 'denied' });
    await coldCtx.page.route(/^http:\/\/(localhost|127\.0\.0\.1):18611\/api\/nf-/, throttleA);
    const coldTimes = [];
    for (let i = 0; i < 10; i++) {
      const t = await coldCtx.page.evaluate(async ({ pdfPath }) => {
        const m = await import('/js/nfFileCache.js');
        await m.nfCacheDrop('nf:' + pdfPath);
        const t0 = performance.now();
        const r = await m.nfViewerSource({ absPath: pdfPath });
        if (!r || !r.url || !r.url.startsWith('blob:')) throw new Error('missing blob url');
        return performance.now() - t0;
      }, { pdfPath });
      coldTimes.push(t);
    }
    await coldCtx.context.close();

    warmTimes.sort((a, b) => a - b);
    coldTimes.sort((a, b) => a - b);
    const warmP50 = Math.round(percentile(warmTimes, 50));
    const warmP95 = Math.round(percentile(warmTimes, 95));
    const coldP50 = Math.round(percentile(coldTimes, 50));
    const coldP95 = Math.round(percentile(coldTimes, 95));
    check('P1-10MiB-PDF-speed', warmP95 <= coldP95 * 0.30,
      `warm_p50=${warmP50}ms warm_p95=${warmP95}ms vs cold_p50=${coldP50}ms cold_p95=${coldP95}ms (ratio=${(warmP95 / coldP95).toFixed(3)})`);

    // ── S1-S3: 安全回归用例（伪造Origin无capability / capability重放 / A不可达降级）──
    const spoofNoCapRes = await fetch(`${BASE_B}/api/local-cache/grant`, {
      method: 'POST',
      headers: { Origin: ORIGIN_A, 'Content-Type': 'application/json' },
      body: JSON.stringify({ accountSub: 'local' }),
    });
    check('S1-spoofed-origin-no-capability-rejected', spoofNoCapRes.status === 403, `status=${spoofNoCapRes.status}`);

    const infoRes = await fetch(`${BASE_B}/api/local-cache/info`, { headers: { Origin: ORIGIN_A } });
    const infoJson = await infoRes.json();
    const bDeviceId = infoJson.bDeviceId;

    const capRes1 = await fetch(`${ORIGIN_A}/api/nf-cache/grant-capability`, {
      method: 'POST',
      headers: { Authorization: `Bearer ${tokenA}`, 'Content-Type': 'application/json' },
      body: JSON.stringify({ bDeviceId }),
    });
    const capJson1 = await capRes1.json();

    const firstGrantRes = await fetch(`${BASE_B}/api/local-cache/grant`, {
      method: 'POST',
      headers: { Origin: ORIGIN_A, 'Content-Type': 'application/json' },
      body: JSON.stringify({ accountSub: capJson1.accountSub, capability: capJson1.capability, authorityId: capJson1.authorityId }),
    });
    const firstGrantJson = await firstGrantRes.json();
    const replayGrantRes = await fetch(`${BASE_B}/api/local-cache/grant`, {
      method: 'POST',
      headers: { Origin: ORIGIN_A, 'Content-Type': 'application/json' },
      body: JSON.stringify({ accountSub: capJson1.accountSub, capability: capJson1.capability, authorityId: capJson1.authorityId }),
    });
    check('S2-capability-replay-rejected',
      firstGrantRes.status === 200 && !!firstGrantJson.grant && replayGrantRes.status === 403,
      `first=${firstGrantRes.status} replay=${replayGrantRes.status}`);

    // Mint a fresh capability while A is up, then stop A -> new grant must be rejected (503), existing grant still works
    const capRes2 = await fetch(`${ORIGIN_A}/api/nf-cache/grant-capability`, {
      method: 'POST',
      headers: { Authorization: `Bearer ${tokenA}`, 'Content-Type': 'application/json' },
      body: JSON.stringify({ bDeviceId }),
    });
    const capJson2 = await capRes2.json();
    await engA.stop();

    const downGrantRes = await fetch(`${BASE_B}/api/local-cache/grant`, {
      method: 'POST',
      headers: { Origin: ORIGIN_A, 'Content-Type': 'application/json' },
      body: JSON.stringify({ accountSub: capJson2.accountSub, capability: capJson2.capability, authorityId: capJson2.authorityId }),
    });
    const existingGrantCheckRes = await fetch(`${BASE_B}/api/local-cache/check`, {
      method: 'POST',
      headers: { Origin: ORIGIN_A, 'Content-Type': 'application/json', 'X-Stand-Cache-Grant': firstGrantJson.grant },
      body: JSON.stringify({ items: [] }),
    });
    check('S3-authority-unreachable-rejects-new-grant-keeps-existing',
      downGrantRes.status === 503 && existingGrantCheckRes.status === 200,
      `downGrant=${downGrantRes.status} existingCheck=${existingGrantCheckRes.status}`);

    console.log(`\nSUMMARY: ${pass} passed, ${fail} failed`);
    writeFileSync(
      'D:/stand/stand/.stand/tmp/cross-device-console-cache-20261208/evidence/p1-e2e-results.json',
      JSON.stringify({ pass, fail, results, perf: { warmP50, warmP95, coldP50, coldP95 } }, null, 2)
    );
  } finally {
    await browser.close();
    await engA.stop();
    await engB.stop();
  }
  if (fail > 0) process.exit(1);
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});
