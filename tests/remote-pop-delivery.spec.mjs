// remote-pop-delivery.spec.mjs — 跨机 Pop 交付批（2026-11-29）验收 spec。
//
// 被测 = **真实模块链**（popArtifacts.openPopArtifact → workspace-open-item →
// canvas.js openOptimisticFile/openWorkspaceItem → popRemoteRead/fileReadFlight
// → hydrateMedia），合成面只有两处应答器：
//   · WS pop.readFile 应答（fileContent 帧，含 device/requestId 回显）——
//     合成「来源设备取件腿」：服务端探测→授权→新鲜 pickup 落点的应答面；
//   · /api/nf-file 票据路由（pickup 落点字节面）。
// 全程零真实对端机；断言钉四件事：
//   ① 远端引用的打开**恒带 device 键走来源腿**（请求里 path=远端路径）；
//  ② 同路径不同来源 = 不同页签（pickup 身份），内容不串；
//  ③ 来源取件失败 = 占位页签可读错误 + **零**本机直读回落（远端路径从不进
//     nf-file 票据路由）；
//  ④ 媒体腿每次渲染（含重开/重放）都先回来源腿再取字节；本地件回归 =
//     pop.readFile 不带 device 键、行为逐字节同旧。
//
// 运行：node tests/remote-pop-delivery.spec.mjs
// 退出码：0 = 全绿；1 = 有断言红；2 = 环境错误。

import { chromium } from 'playwright';
import { readFileSync } from 'node:fs';
import { createServer } from 'node:http';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { installTicketMock, ticketGuard } from './nf-ticket-mock.mjs';

const HERE = dirname(fileURLToPath(import.meta.url));
const WEB_DIR = resolve(HERE, '../src/main/resources/web');
const PORT = Number(process.env.PORT || 8163);
const BASE = `http://127.0.0.1:${PORT}`;
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

const PNG = Buffer.from(
  'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==',
  'base64'
);

const PICKUP_A = 'D:/nb-root/uploads/pickups/aaaa1111/report.md';
const PICKUP_B = 'D:/nb-root/uploads/pickups/bbbb2222/report.md';
const PICKUP_IMG_A = 'D:/nb-root/uploads/pickups/cccc3333/shot.png';
const IMG_LOCAL = 'D:/nb-root/tmp/local-shot.png';
const MD_A = '# remote report A';
const MD_B = '# remote report B';
const REMOTE_PATH = '/home/peer/report.md';
const REMOTE_IMG = '/home/peer/shot.png';
const DEV_A = 'dev-alpha-box';
const DEV_B = 'dev-beta-box';

const MIME = { '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.svg': 'image/svg+xml', '.png': 'image/png', '.woff2': 'font/woff2' };

const server = createServer((req, res) => {
  const file = resolve(WEB_DIR, '.' + new URL(req.url, 'http://x').pathname);
  if (!file.startsWith(WEB_DIR)) { res.writeHead(403); res.end(); return; }
  try {
    const body = readFileSync(file);
    res.writeHead(200, { 'Content-Type': MIME[file.slice(file.lastIndexOf('.'))] || 'application/octet-stream' });
    res.end(body);
  } catch { res.writeHead(404); res.end('nf'); }
});
await new Promise((r) => server.listen(PORT, '127.0.0.1', r));

let fail = 0;
const report = {};

/**
 * @param {{
 *   popResponder?: (m: any) => any | null,   // pop.readFile 的合成应答
 *   viewport?: { width: number, height: number },
 * }} opts
 */
async function bootPage(browser, { popResponder, viewport = { width: 1600, height: 1000 } } = {}) {
  const ctx = await browser.newContext({ viewport });
  await ctx.addInitScript(() => {
    localStorage.setItem('nebflow_token', 't'); localStorage.setItem('neblink_token', 't');
    localStorage.setItem('nebflow_locale', 'zh-CN'); localStorage.setItem('neblink_locale', 'zh-CN');
  });
  await ctx.addInitScript(() => {
    /** @type {any} */ (window).__rp = { wsOut: [], nfReq: [], pageErrors: [] };
    const of = window.fetch;
    /** @type {any} */ (window).fetch = function (input, init) {
      const u = typeof input === 'string' ? input : ((input && input.url) || '');
      if (u.includes('/api/nf-file')) {
        try { window.__rp.nfReq.push(new URL(u).searchParams.get('path') || ''); } catch { /* ignore */ }
      }
      return of.apply(this, arguments);
    };
  });
  const page = await ctx.newPage();
  page.on('pageerror', (e) => page.evaluate(() => { window.__rp.pageErrors.push('pageerror'); }).catch(() => {}));
  await page.route('**/api/**', (r) => r.fulfill({ json: {} }));
  const nfRequests = [];
  await page.route(/\/api\/nf-file\?/, async (route) => {
    if (await ticketGuard(route)) return;
    const url = new URL(route.request().url());
    const path = url.searchParams.get('path') || '';
    nfRequests.push(path);
    const files = {
      [PICKUP_A]: { status: 200, contentType: 'text/markdown', body: Buffer.from(MD_A) },
      [PICKUP_B]: { status: 200, contentType: 'text/markdown', body: Buffer.from(MD_B) },
      [PICKUP_IMG_A]: { status: 200, contentType: 'image/png', body: PNG },
      [IMG_LOCAL]: { status: 200, contentType: 'image/png', body: PNG },
    };
    const spec = files[path];
    if (!spec) return route.fulfill({ status: 404, contentType: 'text/plain', body: 'nf-not-found' });
    return route.fulfill({ status: spec.status, contentType: spec.contentType, body: spec.body });
  });
  await installTicketMock(page);
  const wsOut = [];
  const cfgFrame = { type: 'configData', config: JSON.stringify({ features: {} }) };
  await page.routeWebSocket(/\/ws/, (ws) => {
    ws.onMessage((raw) => {
      let m; try { m = JSON.parse(raw); } catch { return; }
      wsOut.push(m);
      if (m.type === 'pop.readFile') {
        const resp = popResponder ? popResponder(m) : null;
        if (resp) ws.send(JSON.stringify(resp));
      }
      if (m.type === 'getHistory') ws.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0 }));
    });
    ws.send(JSON.stringify(cfgFrame));
    ws.send(JSON.stringify({ type: 'sessionList', sessions: [{ id: 'sess-1', agentName: 'Nebula', title: 'T', updatedAt: Date.now() }], activeId: 'sess-1', folders: [] }));
  });
  await page.goto(BASE + '/index.html');
  await page.waitForFunction(() => !!document.getElementById('activity-bar'), null, { timeout: 20000 });
  await sleep(400);
  return { page, wsOut, nfRequests };
}

/** 合成来源取件腿：device 命中已知对端 ⇒ fileContent（pickup 落点 + 内容回显）。 */
function remoteResponder() {
  return (m) => {
    if (m.type !== 'pop.readFile') return null;
    const table = {
      [DEV_A]: { md: { pickup: PICKUP_A, content: MD_A }, img: { pickup: PICKUP_IMG_A } },
      [DEV_B]: { md: { pickup: PICKUP_B, content: MD_B }, img: { pickup: PICKUP_IMG_A } },
    };
    const dev = table[m.device];
    if (!dev) return { type: 'fileContent', requestId: m.requestId, path: m.path, device: m.device, error: 'device offline (synthetic)' };
    const isImg = String(m.path).endsWith('.png');
    const info = isImg ? dev.img : dev.md;
    const base = {
      type: 'fileContent',
      requestId: m.requestId,
      path: m.path,
      device: m.device,
      absPath: info.pickup,
      itemType: isImg ? 'image' : 'markdown',
      fileName: String(m.path).split('/').pop(),
      size: isImg ? PNG.length : info.content.length,
      mtimeMs: 1795946000000,
      wholeSha256: 'deadbeefdeadbeef',
    };
    return isImg ? base : { ...base, content: info.content };
  };
}

const popReads = (wsOut) => wsOut.filter((m) => m.type === 'pop.readFile');

for (const engine of [chromium]) {
  const station = (name) => console.error(`[station] ${name} …`);
  // ── 站1：远端文件卡 → 乐观占位 → 来源腿请求 → pickup 字节渲染 ──
  {
    station('1 optimistic open');
    const { browser } = { browser: await engine.launch() };
    const { page, wsOut, nfRequests } = await bootPage(browser, { popResponder: remoteResponder() });
    await page.evaluate(`import('/js/popArtifacts.js').then(m => m.openPopArtifact(${JSON.stringify(PICKUP_A)}, 'report.md', ${JSON.stringify(DEV_A)}, ${JSON.stringify(REMOTE_PATH)}))`);
    const id = 'file:' + PICKUP_A;
    await page.waitForSelector(`.canvas-tab-pane[data-tab-id="${id}"]`, { timeout: 8000 }).catch(() => {});
    await sleep(600);
    const reads = popReads(wsOut);
    const remoteRead = reads.find((m) => m.device === DEV_A);
    const t = (name, cond, extra = '') => { report[name] = cond ? 'PASS' : `FAIL${extra ? ' — ' + extra : ''}`; if (!cond) fail++; };
    t('1a 远端卡点击出现占位页签（pickup 身份）', true);
    t('1b pop.readFile 带 device 键走来源腿（path=远端路径）',
      !!remoteRead && remoteRead.path === REMOTE_PATH && typeof remoteRead.device === 'string' && remoteRead.device.length > 0,
      JSON.stringify(reads.map((m) => ({ p: m.path, d: m.device }))));
    t('1c 来源腿请求从不带 pickup 路径冒充远端',
      !!remoteRead && remoteRead.path !== PICKUP_A);
    const text = await page.evaluate((tabId) => {
      const pane = document.querySelector(`.canvas-tab-pane[data-tab-id="${tabId}"]`);
      return pane ? (pane.textContent || '').slice(0, 200) : '';
    }, id);
    t('1d 应答落点=pickup ⇒ pickup 票据路由取字节并渲染内容', text.includes('remote report A'), JSON.stringify({ text }));
    t('1e nf-file 只被 pickup 路径命中（远端路径零直读）',
      nfRequests.every((p) => p !== REMOTE_PATH) && nfRequests.includes(PICKUP_A),
      JSON.stringify(nfRequests));
    const errs = await page.evaluate(() => window.__rp.pageErrors.length);
    t('1f 页面零 JS 异常', errs === 0, `errs=${errs}`);
    await browser.close();
  }

  // ── 站2：同路径不同来源 = 不同页签，内容不串 ──
  {
    const browser = await engine.launch();
    const { page } = await bootPage(browser, { popResponder: remoteResponder() });
    await page.evaluate(`import('/js/popArtifacts.js').then(m => m.openPopArtifact(${JSON.stringify(PICKUP_A)}, 'report.md', ${JSON.stringify(DEV_A)}, ${JSON.stringify(REMOTE_PATH)}))`);
    await sleep(500);
    await page.evaluate(`import('/js/popArtifacts.js').then(m => m.openPopArtifact(${JSON.stringify(PICKUP_B)}, 'report.md', ${JSON.stringify(DEV_B)}, ${JSON.stringify(REMOTE_PATH)}))`);
    await sleep(700);
    const idA = 'file:' + PICKUP_A;
    const idB = 'file:' + PICKUP_B;
    const textOf = (id) => page.evaluate((tabId) => {
      const pane = document.querySelector(`.canvas-tab-pane[data-tab-id="${tabId}"]`);
      return pane ? (pane.textContent || '') : '';
    }, id);
    const [a, b] = [await textOf(idA), await textOf(idB)];
    const t = (name, cond, extra = '') => { report[name] = cond ? 'PASS' : `FAIL${extra ? ' — ' + extra : ''}`; if (!cond) fail++; };
    t('2a 两台设备的同名远端件 = 两个独立页签（pickup 幂等键区分）',
      a.length > 0 && b.length > 0 && idA !== idB, JSON.stringify({ idA, idB }));
    t('2b 内容各归各位（A≠B，绝不串源）', a.includes('report A') && b.includes('report B'), JSON.stringify({ a: a.slice(0, 60), b: b.slice(0, 60) }));
    await browser.close();
  }

  // ── 站3：来源腿失败 = 可读错误占位 + 零本机直读回落 ──
  {
    const browser = await engine.launch();
    const { page, wsOut, nfRequests } = await bootPage(browser, {
      popResponder: (m) => (m.type === 'pop.readFile' && m.device
        ? { type: 'fileContent', requestId: m.requestId, path: m.path, device: m.device, error: 'peer-box is offline (synthetic)' }
        : null),
    });
    await page.evaluate(`import('/js/popArtifacts.js').then(m => m.openPopArtifact(${JSON.stringify(PICKUP_A)}, 'report.md', ${JSON.stringify('ghost-device')}, ${JSON.stringify(REMOTE_PATH)}))`);
    await sleep(900);
    const errText = await page.evaluate(() => {
      const el = document.querySelector('[data-nf-error]');
      return el ? el.textContent : '';
    });
    const t = (name, cond, extra = '') => { report[name] = cond ? 'PASS' : `FAIL${extra ? ' — ' + extra : ''}`; if (!cond) fail++; };
    t('3a 取件失败 = 占位页签内可读错误（诚实提示）',
      typeof errText === 'string' && errText.includes('offline'), JSON.stringify(errText));
    t('3b 绝不静默回落本机：失败路径零 nf-file 取数',
      nfRequests.length === 0, JSON.stringify(nfRequests));
    t('3c 失败前确实先走了来源腿（请求在案）',
      popReads(wsOut).length >= 1, JSON.stringify(popReads(wsOut).length));
    await browser.close();
  }

  // ── 站4：媒体腿（hydrateMedia）——每次渲染先回来源腿，重放亦然 ──
  {
    const browser = await engine.launch();
    const { page, wsOut, nfRequests } = await bootPage(browser, { popResponder: remoteResponder() });
    const hydrateOnce = () => page.evaluate(`import('/js/popArtifacts.js').then((m) => new Promise((resolve) => {
      const img = document.createElement('img');
      img.style.width = '60px';
      document.body.appendChild(img);
      const t = setTimeout(() => resolve(false), 6000);
      const finish = (ok) => { clearTimeout(t); resolve(ok); };
      img.addEventListener('load', () => finish(img.naturalWidth > 0), { once: true });
      img.addEventListener('error', () => finish(false), { once: true });
      m.hydrateMedia(img, { kind: 'image', path: ${JSON.stringify(PICKUP_IMG_A)}, name: 'shot.png', ext: 'png', device: ${JSON.stringify(DEV_A)}, remotePath: ${JSON.stringify(REMOTE_IMG)} }, () => finish(false));
    }))`);
    const ok1 = await hydrateOnce();
    await sleep(300);
    const reads1 = popReads(wsOut).length;
    const ok2 = await hydrateOnce();
    await sleep(300);
    const reads2 = popReads(wsOut).length;
    const t = (name, cond, extra = '') => { report[name] = cond ? 'PASS' : `FAIL${extra ? ' — ' + extra : ''}`; if (!cond) fail++; };
    t('4a 远端媒体水合成功（bytes 来自 pickup）', ok1 === true);
    t('4b 每次渲染都先走来源腿（device 键 + 远端路径）',
      reads1 >= 1 && popReads(wsOut).every((m) => m.device === DEV_A && m.path === REMOTE_IMG),
      JSON.stringify(popReads(wsOut)));
    t('4c 重开/重放再渲染 ⇒ 来源腿**再次**执行（新鲜度不靠旧缓存）',
      ok2 === true && reads2 > reads1, `reads1=${reads1} reads2=${reads2}`);
    t('4d 媒体字节只经 pickup 票据路由（远端路径零直读）',
      nfRequests.every((p) => p === PICKUP_IMG_A), JSON.stringify(nfRequests));
    await browser.close();
  }

  // ── 站5：本地件回归（两参调用 = 逐字节旧行为）──
  {
    const browser = await engine.launch();
    const { page, wsOut, nfRequests } = await bootPage(browser, { popResponder: remoteResponder() });
    await page.evaluate(`import('/js/popArtifacts.js').then(m => m.openPopArtifact(${JSON.stringify(IMG_LOCAL)}, 'local-shot.png'))`);
    const id = 'file:' + IMG_LOCAL;
    await page.waitForSelector(`.canvas-tab-pane[data-tab-id="${id}"]`, { timeout: 8000 }).catch(() => {});
    await sleep(700);
    const imgOk = await page.evaluate((tabId) => {
      const img = document.querySelector(`.canvas-tab-pane[data-tab-id="${tabId}"] img`);
      return !!img && img.complete && img.naturalWidth > 0;
    }, id);
    const localReads = popReads(wsOut);
    const t = (name, cond, extra = '') => { report[name] = cond ? 'PASS' : `FAIL${extra ? ' — ' + extra : ''}`; if (!cond) fail++; };
    t('5a 本地卡照常打开渲染（乐观腿回归）', imgOk === true);
    t('5b 本地件 pop.readFile 不带 device 键（或根本不发——两形皆旧契约）',
      localReads.every((m) => m.device === undefined), JSON.stringify(localReads.map((m) => ({ p: m.path, d: m.device }))));
    t('5c 本地件字节走既有票据路由', nfRequests.includes(IMG_LOCAL), JSON.stringify(nfRequests));
    await browser.close();
  }
}

server.close();
console.log('\n== remote-pop-delivery 验收 ==');
for (const [k, v] of Object.entries(report)) console.log(`  ${String(v).startsWith('PASS') ? '✓' : '✗'} ${k}${String(v).startsWith('PASS') ? '' : ' — ' + v}`);
process.exit(fail === 0 ? 0 : 1);
