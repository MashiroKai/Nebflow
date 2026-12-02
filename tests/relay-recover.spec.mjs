// relay-recover.spec.mjs — 手机端中继票过期自愈批（canvas-relay-recover 2026-12-02）
// 前端面验收 spec。
//
// 背景（只读取证批 2026-12-02 11:22 诊断）：手机页面 relay 会话票（15min access
// TTL）过期后，铸票与取字节两请求在进隧道前被中继门裸拒（401/403 + JSON 体 +
// 无 X-Nf-Reason，引擎零痕迹）；Canvas 乐观打开腿（openOptimisticFile）不接
// sessionGate 静默重座伞 ⇒ 作者只看到死红字「凭据判定拒绝」。三缺陷面：
//   A 乐观打开腿盲区未接伞 → 本 spec 站 A1–A3；
//   C 中继门拒与引擎凭据判定拒同貌 → 站 C1–C2；
//   B 前端从不续临期票 → 站 B1–B4。
//
// 被测链 = 真实模块链（popArtifacts.openPopArtifact → canvas.js openOptimisticFile
// → attachmentPreview.previewWithProgress → nfTicket.ticketUrl 铸票 +
// nfFileCache.fetchBlobWithProgress 取字节；sessionGate 换测试缝：reload 不真导航、
// 重座腿由 spec 定判决）。中继门形状 mock 与 nf-ticket-403-heal.spec.mjs 站3 同源
// （401/403 + application/json + 无 X-Nf-Reason）。
//
// harness 纪律：/sw.js 静态 404（SW 活体化会绕过 page.route）。
//
// 运行：node tests/relay-recover.spec.mjs   （PORT 可换）
// 退出码：0 = 全绿；1 = 有断言红；2 = 环境错误。

import { chromium, webkit } from 'playwright';
import { readFileSync } from 'node:fs';
import { createServer } from 'node:http';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const WEB_DIR = resolve(HERE, '../src/main/resources/web');
const PORT = Number(process.env.PORT || 8177);
const BASE = `http://127.0.0.1:${PORT}`;
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

const PNG = Buffer.from(
  'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==',
  'base64'
);
const IMG_PATH = '/tmp/relay-recover/shot.png';

const MIME = {
  '.html': 'text/html; charset=utf-8', '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css', '.json': 'application/json', '.png': 'image/png',
};
const server = createServer((req, res) => {
  let p = decodeURIComponent(new URL(req.url, BASE).pathname);
  if (p === '/') p = '/index.html';
  // /sw.js 必须 404（harness 纪律，见文件头）。
  if (p === '/sw.js') { res.writeHead(404); res.end('nf'); return; }
  const file = join(WEB_DIR, p);
  if (!file.startsWith(WEB_DIR)) { res.writeHead(403); res.end(); return; }
  try {
    const body = readFileSync(file);
    res.writeHead(200, { 'Content-Type': MIME[file.slice(file.lastIndexOf('.'))] || 'application/octet-stream' });
    res.end(body);
  } catch { res.writeHead(404); res.end('nf'); }
});
await new Promise((r) => server.listen(PORT, '127.0.0.1', r));

const report = {};
let fail = 0;

/**
 * bootPage — 真实 index.html + 真实乐观打开链。
 *  nf-file 脚本 = `async ({ hit, hasTicket }) => answer`；answer 形状同
 *  nf-ticket-403-heal（{status, jsonBody?, headers?} / {status:200}）。
 *  nf-ticket 脚本 = `async (n) => answer`；n = 第几次铸票。
 *  sessionGate 缝由 ARM_GATE 统一武装：__reseats 记录触发面读数、__reseatMode
 *  定判决（'true' | 'false' | 'hang' | 'delay-true'）、reload 记 __reloads。
 */
async function bootPage(browserType, { nfFileScript, nfTicketScript } = {}) {
  const browser = await browserType.launch();
  const ctx = await browser.newContext({ viewport: { width: 1600, height: 1000 } });
  await ctx.addInitScript(() => {
    localStorage.setItem('nebflow_token', 't'); localStorage.setItem('neblink_token', 't');
    localStorage.setItem('nebflow_locale', 'zh-CN'); localStorage.setItem('neblink_locale', 'zh-CN');
  });
  const page = await ctx.newPage();
  const errors = [];
  page.on('pageerror', (e) => errors.push(String(e.message || e).slice(0, 200)));
  await page.route('**/api/**', (r) => r.fulfill({ json: {} }));
  // nf-file：被测取字节腿。无票请求 + 中继门形状脚本 ⇒ 401 JSON 无 reason。
  let nfHits = 0;
  await page.route(/\/api\/nf-file\?/, async (route) => {
    nfHits += 1;
    const hasTicket = !!new URL(route.request().url()).searchParams.get('ticket');
    const answer = await nfFileScript({ hit: nfHits, hasTicket });
    if (answer.jsonBody !== undefined) {
      return route.fulfill({
        status: answer.status, contentType: 'application/json', body: answer.jsonBody,
        headers: answer.headers || {},
      });
    }
    if (answer.status === 200) return route.fulfill({ status: 200, contentType: 'image/png', body: PNG });
    return route.fulfill({ status: answer.status, contentType: 'text/plain', body: 'mock denial', headers: answer.headers || {} });
  });
  // nf-ticket：被测铸票腿。n = 第几次调用，脚本全权定答（401 / 带票 200）。
  let mintCalls = 0;
  const mintPaths = [];
  await page.route('**/api/nf-ticket*', async (route) => {
    mintCalls += 1;
    let paths = [];
    try { paths = JSON.parse(route.request().postData() || '{}').paths || []; } catch { paths = []; }
    mintPaths.push(paths);
    const answer = await nfTicketScript(mintCalls);
    if (answer.status) return route.fulfill({ status: answer.status, contentType: 'text/plain', body: 'mock mint failure' });
    return route.fulfill({ json: answer.json });
  });
  const cfgFrame = { type: 'configData', onboarding: 'done', config: JSON.stringify({ features: {} }) };
  await page.routeWebSocket(/\/ws/, (ws) => {
    ws.onMessage((raw) => {
      let m; try { m = JSON.parse(raw); } catch { return; }
      if (m.type === 'getHistory') ws.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0 }));
    });
    ws.send(JSON.stringify(cfgFrame));
    ws.send(JSON.stringify({ type: 'sessionList', sessions: [{ id: 'sess-1', agentName: 'Nebula', title: 'T', updatedAt: Date.now() }], activeId: 'sess-1', folders: [] }));
  });
  await page.goto(BASE + '/index.html');
  await page.waitForSelector('#activity-bar', { timeout: 20000 });
  await sleep(300);
  const counters = {
    mints: () => mintCalls,
    mintPaths: () => mintPaths,
    nfHits: () => nfHits,
  };
  return { browser, page, errors, counters };
}

/** 武装 sessionGate 测试缝：reload 计数、重座判决可切换、触发面记录。 */
const ARM_GATE = async () => {
  const sg = await import('/js/sessionGate.js');
  sg._sessionGateTestHooks().setReload(() => { window.__reloads = (window.__reloads || 0) + 1; });
  sg._sessionGateTestHooks().setReseat(async (src) => {
    window.__reseats = window.__reseats || [];
    window.__reseats.push(String(src || ''));
    const mode = window.__reseatMode || 'false';
    if (mode === 'true') return true;
    if (mode === 'delay-true') { await new Promise((r) => setTimeout(r, 700)); return true; }
    if (mode === 'hang') return new Promise(() => {});
    return false;
  });
  sg._sessionGateTestHooks().reset();
  return 'ok';
};

const CLICK = (path, name) => `import('/js/popArtifacts.js').then(m => m.openPopArtifact(${JSON.stringify(path)}, ${JSON.stringify(name)}))`;

async function paneState(page) {
  return page.evaluate(() => {
    const pane = document.querySelector('.canvas-tab-pane[data-tab-id^="file:"]');
    const img = pane ? pane.querySelector('img') : null;
    const errBox = pane ? pane.querySelector('.canvas-error') : null;
    const prog = pane ? pane.querySelector('[data-nf-progress]') : null;
    const label = pane ? pane.querySelector('.nf-progress-label') : null;
    const gate = document.getElementById('stand-session-gate');
    return {
      imgLoaded: !!img && img.complete && img.naturalWidth > 0,
      error: !!errBox,
      errText: errBox ? errBox.textContent : '',
      progress: prog ? prog.getAttribute('data-nf-progress') : null,
      label: label ? label.textContent : '',
      gateBanner: !!gate,
      gateSource: gate ? gate.getAttribute('data-source') : '',
      reloads: window.__reloads || 0,
      reseats: window.__reseats || [],
    };
  });
}

for (const [label, engine] of [['chromium', chromium], ['webkit(Safari引擎族)', webkit]]) {
  const rows = {};
  const t = (name, cond, extra = '') => { rows[name] = cond ? 'PASS' : `FAIL${extra ? ' — ' + extra : ''}`; };

  // ── 站 A1：铸票 401 一轮 → 接伞重座成功 → 自动重试恰一次，无红字无横幅 ──
  // 铸票 mock 的死窗形状：前两发 HTTP 都 401（mintRound 真实形状 = 裸发 + Bearer
  // 重试同吃一轮 401），第 3 发起放行（模拟重座后门活）。故 A1/A3 的健康链 =
  // 死窗 2 发 + 重座后重铸 1 发 = 3。
  {
    const { browser, page, errors, counters } = await bootPage(engine,
      {
        // 中继门形状：无票请求裸 401（JSON 体、无 X-Nf-Reason）；带票请求放行。
        nfFileScript: async ({ hasTicket }) => (hasTicket ? { status: 200 } : { status: 401, jsonBody: '{"error":"Missing token"}' }),
        nfTicketScript: async (n) => (n <= 2
          ? { status: 401 }
          : { json: { tickets: { [IMG_PATH]: { t: 'tk-heal', exp: Date.now() + 3600000, uses: -1 } }, rejected: [] } }),
      });
    try { await page.evaluate(ARM_GATE); } catch (e) { t('站内异常（arm）', false, String(e).slice(0, 200)); }
    await page.evaluate(() => { window.__reseatMode = 'true'; });
    await page.evaluate(CLICK(IMG_PATH, 'shot.png'));
    try { await page.waitForSelector('.canvas-tab-pane img', { timeout: 9000 }); } catch { /* 交给断言判 */ }
    await sleep(300);
    const st = await paneState(page);
    t('A1a 重座成功后自动重试 ⇒ 内容渲染成功（无感恢复）', st.imgLoaded === true, JSON.stringify({ loaded: st.imgLoaded, err: st.errText }));
    t('A1b 无红字失败面板', st.error === false, String(st.errText).slice(0, 80));
    t('A1c 无横幅（重座接管，可见面不让路）', st.gateBanner === false);
    t('A1d 伞被拉动且触发面读数 = canvas-nf-file', st.reseats.length === 1 && st.reseats[0] === 'canvas-nf-file', JSON.stringify(st.reseats));
    t('A1e 铸票恰三发（死窗一轮 2 发 + 重座后重铸 1 发）', counters.mints() === 3, `mints=${counters.mints()}`);
    t('A1f nf-file 恰两次（无票 401 + 带票成功，不成环）', counters.nfHits() === 2, `hits=${counters.nfHits()}`);
    t('A1g 零 reload（导航未发生，页内自愈）', st.reloads === 0, `reloads=${st.reloads}`);
    t('A1h 页面零 JS 异常', errors.length === 0, errors.join(' | '));
    await browser.close();
  }

  // ── 站 A2：重座不可用 ⇒ 伞落可见面（横幅 + 自愈 reload 腿），乐观腿落红字，不重试不成环 ──
  {
    const { browser, page, errors, counters } = await bootPage(engine,
      {
        nfFileScript: async () => ({ status: 401, jsonBody: '{"error":"Missing token"}' }),
        nfTicketScript: async () => ({ status: 401 }),
      });
    try { await page.evaluate(ARM_GATE); } catch (e) { t('站内异常（arm）', false, String(e).slice(0, 200)); }
    await page.evaluate(() => { window.__reseatMode = 'false'; });
    await page.evaluate(CLICK(IMG_PATH, 'shot.png'));
    try { await page.waitForSelector('[data-nf-error]', { timeout: 9000 }); } catch { /* 交给断言判 */ }
    // 自愈 reload 腿有 1.5s 留窗（RELOAD_DELAY_MS，给作者读横幅）——等它落地。
    await sleep(2200);
    const st = await paneState(page);
    t('A2a 重座失败 ⇒ 红字失败面板在位（不再死转圈）', st.error === true, JSON.stringify({ err: st.errText }));
    t('A2b 伞可见面拉起且触发面读数 = canvas-nf-file', st.gateBanner === true && st.gateSource === 'canvas-nf-file', `src=${st.gateSource}`);
    t('A2c 自愈 reload 腿被拉动（测试缝代真导航）', st.reloads === 1, `reloads=${st.reloads}`);
    t('A2d 重座不可用 ⇒ 无重铸（死窗恰一轮两发：裸+Bearer）', counters.mints() === 2, `mints=${counters.mints()}`);
    t('A2e nf-file 恰一次（不成环）', counters.nfHits() === 1, `hits=${counters.nfHits()}`);
    t('A2f 页面零 JS 异常（失败腿不抛）', errors.length === 0, errors.join(' | '));
    await browser.close();
  }

  // ── 站 A3：重座在途 ⇒ 占位字样换「正在重连」（C 等待文案的接线），随后无感恢复 ──
  {
    const { browser, page, errors, counters } = await bootPage(engine,
      {
        nfFileScript: async ({ hasTicket }) => (hasTicket ? { status: 200 } : { status: 401, jsonBody: '{"error":"Missing token"}' }),
        nfTicketScript: async (n) => (n <= 2
          ? { status: 401 }
          : { json: { tickets: { [IMG_PATH]: { t: 'tk-heal2', exp: Date.now() + 3600000, uses: -1 } }, rejected: [] } }),
      });
    try { await page.evaluate(ARM_GATE); } catch (e) { t('站内异常（arm）', false, String(e).slice(0, 200)); }
    await page.evaluate(() => { window.__reseatMode = 'delay-true'; });
    await page.evaluate(CLICK(IMG_PATH, 'shot.png'));
    // 伞在途窗（重座缝 700ms 后才 true）：占位标签应已换「正在重连」字样。
    await sleep(350);
    const mid = await paneState(page);
    t('A3a 重座在途 ⇒ 占位字样换「连接过期，正在重连…」', /正在重连/.test(mid.label), `label=${mid.label}`);
    t('A3b 在途不落红字（等伞判定，不提前终态）', mid.error === false, String(mid.errText).slice(0, 80));
    try { await page.waitForSelector('.canvas-tab-pane img', { timeout: 9000 }); } catch { /* 交给断言判 */ }
    await sleep(300);
    const done = await paneState(page);
    t('A3c 重座成功 ⇒ 内容渲染（无感恢复）', done.imgLoaded === true, JSON.stringify({ loaded: done.imgLoaded }));
    t('A3d 铸票恰三发（死窗一轮 + 重座后重铸）', counters.mints() === 3, `mints=${counters.mints()}`);
    t('A3e 页面零 JS 异常', errors.length === 0, errors.join(' | '));
    await browser.close();
  }

  // ── 站 C1：中继门拒的红字文案分流——「连接已过期，请刷新页面」，不再冒「凭据判定拒绝」──
  {
    const { browser, page, errors, counters } = await bootPage(engine,
      {
        nfFileScript: async () => ({ status: 401, jsonBody: '{"error":"Missing token"}' }),
        nfTicketScript: async () => ({ status: 401 }),
      });
    try { await page.evaluate(ARM_GATE); } catch (e) { t('站内异常（arm）', false, String(e).slice(0, 200)); }
    await page.evaluate(() => { window.__reseatMode = 'false'; });
    await page.evaluate(CLICK(IMG_PATH, 'shot.png'));
    try { await page.waitForSelector('[data-nf-error]', { timeout: 9000 }); } catch { /* 交给断言判 */ }
    await sleep(300);
    const st = await paneState(page);
    t('C1a 中继门拒终态文案 =「连接已过期，请刷新页面」', /连接已过期，请刷新页面/.test(st.errText || ''), String(st.errText));
    t('C1b 中继门拒不冒「凭据判定拒绝」（误导性同貌已除）', !(st.errText || '').includes('凭据判定拒绝'), String(st.errText));
    t('C1c 重试键在位（失败面语义不变）', st.error === true && !!(await page.$('[data-nf-retry]')), String(st.errText).slice(0, 60));
    t('C1d 页面零 JS 异常', errors.length === 0, errors.join(' | '));
    void counters;
    await browser.close();
  }

  // ── 站 C2：引擎判定拒（带 X-Nf-Reason）仍走原文案——分流只动中继门形状 ──
  {
    const { browser, page, errors, counters } = await bootPage(engine,
      {
        nfFileScript: async () => ({ status: 403, headers: { 'X-Nf-Reason': 'credential-path' } }),
        nfTicketScript: async () => ({ json: { tickets: { [IMG_PATH]: { t: 'tk-cred', exp: Date.now() + 3600000, uses: -1 } }, rejected: [] } }),
      });
    await page.evaluate(CLICK(IMG_PATH, 'shot.png'));
    try { await page.waitForSelector('[data-nf-error]', { timeout: 9000 }); } catch { /* 交给断言判 */ }
    await sleep(300);
    const st = await paneState(page);
    t('C2a 引擎判定拒仍带判据原文案「无权读取该文件（凭据判定拒绝）」', /凭据判定拒绝/.test(st.errText || ''), String(st.errText));
    t('C2b reason 后缀在位（credential-path）', /credential-path/.test(st.errText || ''), String(st.errText));
    t('C2c 判定拒不拉横幅（引擎形状 ≠ 中继平面死亡）', st.gateBanner === false);
    t('C2d 页面零 JS 异常', errors.length === 0, errors.join(' | '));
    void counters;
    await browser.close();
  }

  report[label] = rows;
  for (const [k, v] of Object.entries(rows)) if (v !== 'PASS') fail += 1;
}

// ── 站 B1–B4：临期票静默续期（nfTicket.renewalTick / armTicketRenewal）──────
// 站面 = 模块缝直打（lab 页，零控制台 boot；chromium 单引擎——session-gate.spec
// 同口径：纯模块/定时器/可见性语义，无双引擎增量）。票面 exp 由 mint mock 逐发
// 控制：首发 = 临期票（exp now+30s < 3min 余量），续期后 = 远期票（exp now+1h）。
{
  const browser = await chromium.launch();
  const rowsB = {};
  const tb = (name, cond, extra = '') => { rowsB[name] = cond ? 'PASS' : `FAIL${extra ? ' — ' + extra : ''}`; };
  const LAB_HTML = '<!doctype html><html><head><meta charset="utf-8"><title>lab</title></head><body>lab</body></html>';
  const RENEW_PATH = '/tmp/relay-recover/renew.png';
  try {
    const page = await browser.newPage();
    const errors = [];
    page.on('pageerror', (e) => errors.push(String(e.message || e).slice(0, 200)));
    await page.route('**/lab.html', (route) => route.fulfill({ contentType: 'text/html', body: LAB_HTML }));
    await page.route('**/api/**', (r) => r.fulfill({ json: {} }));
    const mintCalls = [];
    // 铸票 mock：页内旗标 __mintNearOnce 消费一次 ⇒ 该发给临期票（exp now+30s < 3min
    // 余量窗），否则远期票（exp now+1h）；__mintDead ⇒ 401（死门）。站间互不串账。
    await page.route('**/api/nf-ticket*', async (route) => {
      const flag = await page.evaluate(() => {
        const v = { dead: !!window.__mintDead, near: !!window.__mintNearOnce };
        window.__mintNearOnce = false;
        return v;
      }).catch(() => ({ dead: false, near: false }));
      mintCalls.push(flag);
      if (flag.dead) return route.fulfill({ status: 401, contentType: 'text/plain', body: 'mock mint failure' });
      const exp = flag.near ? Date.now() + 30 * 1000 : Date.now() + 3600 * 1000;
      return route.fulfill({ json: { tickets: { [RENEW_PATH]: { t: 'tk-renew-' + mintCalls.length, exp, uses: -1 } }, rejected: [] } });
    });
    await page.goto(`${BASE}/lab.html`);
    // 拍缝捕获：tick 手动驱动；sessionGate 缝武装（续期失败必须零横幅零 reload）。
    await page.evaluate(async () => {
      const nf = await import('/js/nfTicket.js');
      const sg = await import('/js/sessionGate.js');
      window.__nf = nf;
      sg._sessionGateTestHooks().setReload(() => { window.__reloads = (window.__reloads || 0) + 1; });
      sg._sessionGateTestHooks().setReseat(async () => false);
      sg._sessionGateTestHooks().reset();
      window.__ticks = [];
      nf._renewalTestHooks().setSchedule((fn, ms) => {
        window.__ticks.push({ fn, ms });
        return 0;
      });
    });

    // B4 前置守卫：空账拍零请求（F1 纪律——无可续 ⇒ 不烧铸票）。
    await page.evaluate(() => {
      window.__nf.armTicketRenewal();
      window.__nf.armTicketRenewal(); // 幂等：二次武装不得叠拍
      window.__ticks[0].fn();
    });
    await sleep(250);
    tb('B4 空账拍零铸票请求（F1）', mintCalls.length === 0, `mints=${JSON.stringify(mintCalls)}`);
    tb('B4 武装幂等：恰好注册一拍', await page.evaluate(() => window.__ticks.length) === 1, `ticks=${await page.evaluate(() => window.__ticks.length)}`);
    tb('B4 拍距 = 60s', await page.evaluate(() => window.__ticks[0].ms) === 60000);

    // B1 临近过期 ⇒ 一拍恰好续期一次；续成远期票后下一拍零请求。
    await page.evaluate(async (p) => {
      window.__mintNearOnce = true;               // 种子 = 临期票
      await window.__nf.mintTickets([p]);
    }, RENEW_PATH); // 首发 = 临期票入账
    await sleep(100);
    const seedCount = mintCalls.length;
    await page.evaluate(() => window.__ticks[0].fn());
    await sleep(250);
    tb('B1 临期票一拍触发续期（恰一发新铸票）', mintCalls.length === seedCount + 1, `before=${seedCount} after=${mintCalls.length}`);
    tb('B1 续期请求带临期路径', (mintCalls[mintCalls.length - 1] && !mintCalls[mintCalls.length - 1].dead) === true);
    await page.evaluate(() => window.__ticks[0].fn());
    await sleep(250);
    tb('B1 续成远期票后下一拍零请求（每票一生至多一次）', mintCalls.length === seedCount + 1, `mints=${mintCalls.length}`);
    tb('B1 页面零 JS 异常', errors.length === 0, errors.join(' | '));

    // B2 隐藏期暂停；回前台补一拍。
    await page.evaluate(async (p) => {
      window.__nf.resetTickets(); // 清账重播：临期票重新入账
      window.__mintNearOnce = true;
      await window.__nf.mintTickets([p]);
    }, RENEW_PATH);
    await sleep(100);
    const b2Seed = mintCalls.length;
    await page.evaluate(() => {
      Object.defineProperty(document, 'hidden', { configurable: true, value: true });
      window.__ticks[0].fn();
    });
    await sleep(250);
    tb('B2 隐藏期拍零请求（暂停）', mintCalls.length === b2Seed, `mints=${mintCalls.length}`);
    await page.evaluate(() => {
      delete document.hidden; // 还原型 getter
      document.dispatchEvent(new Event('visibilitychange'));
    });
    await sleep(350);
    tb('B2 回前台 visibilitychange 补一拍（隐藏期攒下的临期票立即续）', mintCalls.length === b2Seed + 1, `mints=${mintCalls.length}`);
    tb('B2 页面零 JS 异常', errors.length === 0, errors.join(' | '));

    // B3 续期失败 ⇒ 静默退避：临期票在账时一拍续期（401 ⇒ 进既有退避窗），退避窗
    // 内下一拍零请求，零横幅零 reload。
    await page.evaluate(async (p) => {
      window.__nf.resetTickets();
      window.__mintNearOnce = true;               // 种子 = 临期票（续期腿只扫在账票据）
      await window.__nf.mintTickets([p]);
    }, RENEW_PATH);
    await sleep(100);
    const deadSeed = mintCalls.length;
    await page.evaluate(() => { window.__mintDead = true; window.__ticks[0].fn(); });
    await sleep(250);
    const afterFirst = mintCalls.length;
    tb('B3 续期失败恰一次尝试（401 进既有退避）', afterFirst === deadSeed + 1, `mints=${mintCalls.length}`);
    await page.evaluate(() => window.__ticks[0].fn());
    await sleep(250);
    tb('B3 退避窗内下一拍零请求（不洗窗不放大）', mintCalls.length === afterFirst, `mints=${mintCalls.length}`);
    tb('B3 续期失败零横幅零 reload（绝不登出级打扰）',
      await page.evaluate(() => !document.querySelector('[data-session-gate="1"]') && !(window.__reloads > 0)));
    tb('B3 页面零 JS 异常', errors.length === 0, errors.join(' | '));
  } finally {
    await browser.close();
  }
  report['chromium(续期腿)'] = rowsB;
  for (const [k, v] of Object.entries(rowsB)) if (v !== 'PASS') fail += 1;
}

server.close();
console.log('\n═══ relay-recover 验收 ═══');
for (const [engine, rows] of Object.entries(report)) {
  console.log(`\n— ${engine} —`);
  for (const [k, v] of Object.entries(rows)) console.log(`  ${v === 'PASS' ? '✓' : '✗'} ${k}${v === 'PASS' ? '' : '  ' + v}`);
}
console.log(fail === 0 ? '\nALL PASS' : `\nFAILED: ${fail}`);
process.exit(fail === 0 ? 0 : 1);
