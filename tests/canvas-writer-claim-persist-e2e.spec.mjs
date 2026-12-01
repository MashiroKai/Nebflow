// canvas-writer-claim-persist E2E（fixclaim 批 2026-12-01）· 真实浏览器 + 真实隔离实例。
// 运行：node node_modules/@playwright/test/cli.js test tests/canvas-writer-claim-persist-e2e.spec.mjs --workers=1
//
// 三幕（同一 spec 在改前/改后两态各跑一轮：改前必红 = 缺陷面成立，改后必绿；全程真实
// Chromium recordVideo → .webm，真实隔离 java 实例，零合成、零 mock DOM）：
//   R1 桌面 1440×960：claim 前开签 → writer 晋升入档 → reload 不丢签。
//      改前红面：openTab 在 role≠writer 时把页签计入 readerLocalTabs 且晋升后不重评
//      ⇒ 首个防抖 PUT 序列化时集合已被排除 ⇒ `saved 0 tabs`、LS 空、服务端存档无此签
//      ⇒ reload 必丢签（上批 G2 实测形态）。
//   R2 桌面 1440×960：claim fetch 失败不得静默——route.abort 断网模拟真实瞬态失败：
//      改前红面 = 恰 1 次尝试、零重试、无任何可见失败态；改后 = 有界重试（≥3 次）+
//      最终失败给可见状态与重试入口，解除断网后点重试 ⇒ 席位授予、页签入档、状态自隐。
//   M  手机 390×844（真实录屏 + 取证截图）：R2 的断网失败腿 + reload 恢复腿同流程复核；
//      并取证「手机端桌面页签条结构性不可见」——#canvas-tab-bar 计算样式 display:none
//      （设计使然：手机 canvas 页自绘 .mf-strip chip 环，页签有替代可见面）。
//
// 隔离纪律（沿用 canvas-tab-live-sync / ask-file-binding 先例）：每用例独立 mkdtemp
// HOME + 随机环回端口（排除 6138/6399）+ stdin quit + kill 兜底 + 端口释放探针。
import { test, expect } from '@playwright/test';
import { mkdtempSync, mkdirSync, readFileSync, writeFileSync, rmSync, readdirSync, copyFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import { spawn } from 'node:child_process';
import { createServer } from 'node:http';
import { once } from 'node:events';

const root = resolve(process.cwd());
const cp = readFileSync(join(root, 'target/e2e-classpath.txt'), 'utf8').trim();
// 录屏/截图/取证落盘目录由外层批处理注入（worktree 外交付面）；缺省进 test-results。
const VIDEO_OUT = process.env.E2E_CLAIM_VIDEO_DIR || join(root, 'test-results', 'claim-videos');
const SHOT_OUT = process.env.E2E_CLAIM_SHOT_DIR || join(root, 'test-results', 'claim-shots');
const TAG = process.env.E2E_CLAIM_TAG || 'run'; // red / fix —— 录屏文件名前缀

async function freePort() {
  const s = createServer();
  s.listen(0, '127.0.0.1');
  await once(s, 'listening');
  const port = s.address().port;
  await new Promise((ok, fail) => s.close((e) => (e ? fail(e) : ok())));
  if ([6138, 6399, 8080, 8097].includes(port)) throw new Error('protected port selected');
  return port;
}

async function start() {
  const dir = mkdtempSync(join(tmpdir(), 'stand-claim-e2e-'));
  const home = join(dir, 'home');
  const data = join(home, '.stand');
  mkdirSync(data, { recursive: true });
  writeFileSync(join(data, 'nebflow.json'), JSON.stringify({
    workSchedule: { enabled: false },
    safety: { defaultMode: 'auto-all' },
    plugins: { sources: { 'stand-dev': { enabled: false } } },
  }));
  writeFileSync(join(data, 'onboarding.json'), JSON.stringify({ state: 'skipped' }));
  const port = await freePort();
  const base = `http://127.0.0.1:${port}`;
  const env = {
    ...process.env,
    HOME: home,
    USERPROFILE: home,
    STAND_HOME: data,
    NEBFLOW_HOME: data,
    NEBFLOW_GATEWAY_PORT: String(port),
    LANG: 'en_US.UTF-8',
  };
  const child = spawn(
    'java',
    // -Dnebflow.webdist=dev：钉住 StaticRoutes 的 dev 源树腿（杜绝 fresh-dist 抢服
    // ——本 spec 的红/绿两态由**本树 src/main/resources/web 的内容**决定）。
    [`-Duser.home=${home}`, '-Dnebflow.webdist=dev', '-cp', cp, 'nebflow.Main', '--foreground', '--home', data, '--port', String(port), '--no-browser'],
    { cwd: root, env, stdio: ['pipe', 'pipe', 'pipe'] },
  );
  let log = '';
  child.stdout.on('data', (d) => { log += d; });
  child.stderr.on('data', (d) => { log += d; });
  const exit = new Promise((r) => child.once('exit', (code, signal) => r({ code, signal })));
  try {
    await expect.poll(
      async () => {
        if (child.exitCode !== null) throw new Error(`server exited ${child.exitCode}: ${log.slice(-3000)}`);
        try { return (await fetch(`${base}/api/health`)).status; } catch { return 0; }
      },
      { timeout: 120000, intervals: [250, 500, 1000] },
    ).toBe(200);
    const token = JSON.parse(readFileSync(join(data, 'auth.json'), 'utf8'));
    return { base, child, exit, token, dir, data, port, log: () => log };
  } catch (e) {
    try { child.stdin.write('quit\n'); } catch {}
    try { child.kill(); } catch {}
    throw new Error(`${e.message}\n--- server log ---\n${log.slice(-3000)}`);
  }
}

async function stop(server) {
  const pid = server.child.pid;
  try { server.child.stdin.write('quit\n'); } catch {}
  let result = await Promise.race([server.exit, new Promise((r) => setTimeout(() => r(null), 45000))]);
  if (!result) {
    try { server.child.kill(); } catch {}
    result = await Promise.race([server.exit, new Promise((r) => setTimeout(() => r(null), 5000))]);
  }
  // 进程纪律：清理后端口必须无监听（按 PID 停，禁 pkill -f / killall）。
  let portFreed = false;
  for (let i = 0; i < 20 && !portFreed; i++) {
    portFreed = await new Promise((res) => {
      const probe = createServer();
      probe.once('error', () => res(false));
      probe.listen(server.port, '127.0.0.1', () => probe.close(() => res(true)));
    });
    if (!portFreed) await new Promise((r) => setTimeout(r, 250));
  }
  return { dir: server.dir, port: server.port, graceful: !!result, portFreed, pid };
}

/** boot：真实 console-ticket 鉴权 + recordVideo 上下文。mobile=true ⇒ 390×844 手机层。
 *  claim 路由钩子在 goto **之前**安装（boot 首个防抖 PUT 的 claim 必被覆盖——时序面
 *  确定性：R1 的 gate 扣住首个 claim POST（boot 恢复腿 plugins 面板签触发），保证测试
 *  显式开签一定落在「role=reader、claim 在途」的缺陷窗口内；R2/M 的 abortClaims 则
 *  从 boot 起全断 claim（瞬态断网面）。 */
async function boot(browser, server, opts = {}) {
  const mobile = !!opts.mobile;
  const videoDir = mkdtempSync(join(tmpdir(), 'stand-claim-video-'));
  const context = await browser.newContext(mobile
    ? {
        viewport: { width: 390, height: 844 }, isMobile: true, hasTouch: true, deviceScaleFactor: 2,
        userAgent: 'Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Mobile/15E148 Safari/604.1',
        recordVideo: { dir: videoDir, size: { width: 390, height: 844 } },
      }
    : { viewport: { width: 1440, height: 960 }, recordVideo: { dir: videoDir, size: { width: 1440, height: 960 } } });
  const page = await context.newPage();
  const errors = [];
  const consoleLines = [];
  const claimRequests = { n: 0 };
  page.on('pageerror', (e) => errors.push(e.message));
  page.on('console', (m) => consoleLines.push(m.text()));
  page.on('request', (req) => {
    try { if (new URL(req.url()).pathname === '/api/canvas-writer/claim' && req.method() === 'POST') claimRequests.n++; } catch {}
  });
  if (opts.claimGate) {
    let held = false;
    await page.route('**/api/canvas-writer/claim', async (route) => {
      if (!held) { held = true; await opts.claimGate.promise; }
      await route.continue();
    });
  } else if (opts.abortClaims) {
    await page.route('**/api/canvas-writer/claim', (route) => route.abort('failed'));
  }
  const ticketResponse = await fetch(`${server.base}/api/auth/console-ticket`, {
    method: 'POST', headers: { Authorization: `Bearer ${server.token}` },
  });
  expect(ticketResponse.status).toBe(200);
  const { ticket } = await ticketResponse.json();
  await page.goto(`${server.base}/?ticket=${encodeURIComponent(ticket)}`, { waitUntil: 'domcontentloaded' });
  await page.waitForSelector('#activity-bar', { state: 'attached', timeout: 30000 });
  await expect.poll(() => page.evaluate(() => document.readyState)).toBe('complete');
  return { context, page, errors, consoleLines, claimRequests, videoDir };
}

/** 真实产品开签通道 = workspace-open-item（explorer/Pop 同款事件，canvas.js 显式腿）。
 *  inline 内容直开（确定性）；pinned:true 走显式 pinned 腿（G2 同形）。 */
async function openTabViaRealChannel(page, id, title) {
  await page.evaluate(([tid, t]) => window.dispatchEvent(new CustomEvent('workspace-open-item', { detail: {
    id: tid, itemType: 'markdown', title: t, content: `# ${t}\n\nfixclaim E2E 夹具正文。\n`, pinned: true,
  } })), [id, title]);
  const css = id.replace(/[:]/g, '\\$&');
  await page.waitForSelector(`.canvas-tab-pane[data-tab-id="${css}"]`, { state: 'attached', timeout: 20000 });
}

/** 服务端权威存档读数（GET /api/canvas-tabs；无存档 = null）。 */
async function serverArchive(page) {
  return page.evaluate(async () => {
    const r = await fetch('/api/canvas-tabs');
    return r.ok ? await r.json() : null;
  });
}

/** 本地降级缓存读数（branding key：nebflow_canvas_tabs；键名漂移时按包含匹配兜底）。 */
async function lsArchive(page) {
  return page.evaluate(() => {
    const direct = localStorage.getItem('nebflow_canvas_tabs');
    if (direct) { try { return JSON.parse(direct); } catch { return null; } }
    for (let i = 0; i < localStorage.length; i++) {
      const k = localStorage.key(i);
      if (k && k.includes('canvas_tabs')) {
        try { return JSON.parse(localStorage.getItem(k)); } catch { return null; }
      }
    }
    return null;
  });
}

/** 手机层：dock 切到 canvas 根页（G2 同款真实 UI 腿）。 */
async function dockToCanvas(page) {
  await page.waitForSelector('#mobile-dock .dock-key[data-dock="canvas"]', { state: 'visible', timeout: 20000 });
  await page.click('#mobile-dock .dock-key[data-dock="canvas"]');
}

/** 用例收尾：停实例 → 关上下文（录屏落盘）→ 录屏/截图拷贝 → 端口释放断言。 */
async function teardown(server, booted, videoPrefix, shots = []) {
  const stopped = await stop(server);
  await booted.context.close();
  mkdirSync(VIDEO_OUT, { recursive: true });
  if (shots.length) {
    mkdirSync(SHOT_OUT, { recursive: true });
    for (const s of shots) {
      try { copyFileSync(s.from, join(SHOT_OUT, s.to)); } catch (e) { console.warn(`[e2e] shot copy failed: ${e.message}`); }
    }
  }
  for (const v of readdirSync(booted.videoDir).filter((f) => f.endsWith('.webm'))) {
    copyFileSync(join(booted.videoDir, v), join(VIDEO_OUT, `${videoPrefix}-${v}`));
  }
  expect(stopped.portFreed, `port ${stopped.port} must be freed after stop (pid ${stopped.pid})`).toBeTruthy();
  for (let i = 0; i < 3; i++) {
    try { rmSync(stopped.dir, { recursive: true, force: true }); break; }
    catch (e) { if (i === 2) console.warn(`[e2e] temp dir kept as evidence: ${stopped.dir} (${e.code || e.message})`); else await new Promise((r) => setTimeout(r, 1500)); }
  }
}

const ALERT = '#canvas-persist-alert';

test.describe.configure({ mode: 'serial' });
test.setTimeout(240000);

test('R1 claim 前开签：晋升后必须入档，reload 不丢签（真实服务端，真实录屏）', async ({ browser }) => {
  const server = await start();
  // 时序确定性闸：扣住**首个** claim POST（boot 恢复腿 plugins 面板签的防抖 PUT 触发）
  // —— 本测显式开签必须落在「role=reader、claim 在途」窗口内（红面对照 G2 现场）。
  // 闸在 goto 前安装，boot 的 claim 必被扣住。签开完（已在 readerLocalTabs 记账）再放行。
  let releaseClaim;
  const claimGatePromise = new Promise((r) => { releaseClaim = r; });
  const booted = await boot(browser, server, { claimGate: { promise: claimGatePromise } });
  const { page, consoleLines, claimRequests } = booted;
  try {
    // 会话早期（claim 完成前）经真实通道开签 —— 缺陷面上的 readerLocalTabs 记账点。
    await openTabViaRealChannel(page, 'file:claim-r1', 'claimR1.md');
    await new Promise((r) => setTimeout(r, 400)); // 留出 persistTabs 序列化拍（记账先于裁决）
    releaseClaim();
    // 晋升（首个 claim）+ 防抖 PUT 落定后，服务端权威存档与本地降级缓存都必须含此签。
    try {
      await expect.poll(async () => {
        const a = await serverArchive(page);
        return Array.isArray(a?.tabs) ? a.tabs.map((t) => t.id) : [];
      }, { timeout: 12000, intervals: [300, 600, 1000] }).toContain('file:claim-r1');
    } catch (e) {
      // 红面取证：persistTabs 的 `saved N tabs` 读数 + 存档读数 + LS 读数一并抛出。
      const saved = consoleLines.filter((l) => l.includes('persistTabs'));
      const a = await serverArchive(page);
      const ls = await lsArchive(page);
      throw new Error(`[R1-red] archive tabs=${JSON.stringify(a?.tabs ?? null)} lsTabs=${JSON.stringify(ls?.tabs ?? null)} claimRequests=${claimRequests.n} savedLog=${JSON.stringify(saved.slice(-40))}\n${e.message}`);
    }
    await expect.poll(async () => {
      const ls = await lsArchive(page);
      return Array.isArray(ls?.tabs) ? ls.tabs.map((t) => t.id) : [];
    }, { timeout: 8000, intervals: [300, 600, 1000] }).toContain('file:claim-r1');

    // reload ⇒ 恢复腿必须把签带回（数据模型面 = #canvas-tab-bar 的 tabEl；桌面态
    // 标签行 CSS 退役但 DOM 常在 —— split.css 只 display:none）。
    await page.reload({ waitUntil: 'domcontentloaded' });
    await page.waitForSelector('#activity-bar', { state: 'attached', timeout: 30000 });
    await expect.poll(
      () => page.evaluate(() => !!document.querySelector('#canvas-tab-bar .canvas-tab[data-tab-id="file:claim-r1"]')),
      { timeout: 15000, intervals: [300, 600, 1000] },
    ).toBe(true);
    const paneAfter = await page.evaluate(() => !!document.querySelector('.canvas-tab-pane[data-tab-id="file:claim-r1"]'));
    const saved = consoleLines.filter((l) => l.includes('persistTabs'));
    console.log(`[R1] saved-log=${JSON.stringify(saved.slice(-4))} paneAfterReload=${paneAfter}`);
    expect(paneAfter, 'restored tab must also have its pane in DOM').toBe(true);
  } finally {
    await teardown(server, booted, `${TAG}-r1-desktop`);
  }
});

test('R2 claim fetch 失败不得静默：有界重试 + 可见失败态 + 重试入口真实可用（真实录屏）', async ({ browser }) => {
  const server = await start();
  // 断网：仅黑掉 claim POST（瞬态网络失败面；其余 API 全放行）。goto 前安装 ⇒ boot
  // 首个 claim 也被断（时序确定性：测试显式开签必落「role=reader、claim 失败」窗口）。
  const booted = await boot(browser, server, { abortClaims: true });
  const { page, claimRequests } = booted;
  try {
    await openTabViaRealChannel(page, 'file:claim-r2', 'claimR2.md');
    // 有界重试窗：0.5s/1s/2s 退避 ⇒ 最终失败约 4s。窗口后读数：尝试次数 ≥3（改前恰 1）。
    await page.waitForTimeout(6000);
    const attemptsAfterWindow = claimRequests.n;
    expect(attemptsAfterWindow, `claim must retry with backoff (got ${attemptsAfterWindow} attempt(s) after 6s)`).toBeGreaterThanOrEqual(3);
    // 最终失败 ⇒ 页签条面（body 级胶囊，桌面/手机同一元素）给出可见状态 + 重试入口。
    const alert = page.locator(ALERT);
    await expect(alert, 'final claim failure must surface a visible state with a retry entry').toBeVisible({ timeout: 10000 });
    const alertBox = await alert.boundingBox();
    expect(alertBox, 'alert must have a real hit target').not.toBeNull();

    // 解除断网 ⇒ 点「重试」⇒ 席位授予、晋升入档、失败态自隐。
    await page.unroute('**/api/canvas-writer/claim');
    await page.click(`${ALERT} .canvas-persist-retry`);
    await expect.poll(async () => {
      const a = await serverArchive(page);
      return Array.isArray(a?.tabs) ? a.tabs.map((t) => t.id) : [];
    }, { timeout: 12000, intervals: [300, 600, 1000] }).toContain('file:claim-r2');
    await expect(alert, 'alert must hide once the seat is granted and the archive lands').toBeHidden({ timeout: 10000 });
    console.log(`[R2] claim attempts total=${claimRequests.n} alertBox=${JSON.stringify(alertBox)}`);
  } finally {
    await teardown(server, booted, `${TAG}-r2-desktop`);
  }
});

test('M 手机 390×844：断网 claim 失败有界重试+可见失败态、重试后入档、reload 恢复 + 页签条结构性取证（真实录屏）', async ({ browser }) => {
  const server = await start();
  // 断网从 boot 起（goto 前安装）⇒ 测试显式开签必落「role=reader、claim 失败」窗口。
  const booted = await boot(browser, server, { mobile: true, abortClaims: true });
  const { page, claimRequests } = booted;
  const shots = [];
  try {
    // 取证①：手机层桌面页签条结构性不可见 —— 证据面 = 整个 #canvas-panel 被
    // mobileLayer.css 以 display:none!important 强隐（其内 #canvas-tab-bar 随之
    // 结构性不可见），而非条自身规则；盒几何读数佐证（rect 全零）。
    await dockToCanvas(page); // 手机 canvas 页（.mf-strip 环所在）
    const barProbe = await page.evaluate(() => {
      const bar = document.querySelector('#canvas-tab-bar');
      const panel = document.querySelector('#canvas-panel');
      const r = bar ? bar.getBoundingClientRect() : null;
      return {
        panelDisplay: panel ? getComputedStyle(panel).display : null,
        barOwnDisplay: bar ? getComputedStyle(bar).display : null,
        barRect: r ? { w: Math.round(r.width), h: Math.round(r.height) } : null,
      };
    });
    console.log(`[M] desktop-tab-bar probe=${JSON.stringify(barProbe)}`);
    expect(barProbe.panelDisplay, 'mobile layer force-hides #canvas-panel (so the desktop tab bar is structurally invisible)').toBe('none');
    expect(barProbe.barRect, 'desktop tab bar must have zero geometry on mobile (structural invisibility evidence)').toEqual({ w: 0, h: 0 });

    // 断网 claim 失败腿（与 R2 同形，手机视口；路由已自 boot 断网）：会话早期开签。
    await openTabViaRealChannel(page, 'file:claim-m1', 'claimM1.md');
    await page.waitForTimeout(6000);
    expect(claimRequests.n, `mobile: claim must retry (got ${claimRequests.n})`).toBeGreaterThanOrEqual(3);
    await expect(page.locator(ALERT), 'mobile: final claim failure must be visible').toBeVisible({ timeout: 10000 });
    const alertShotPath = join(tmpdir(), `claim-alert-mobile-${TAG}.png`);
    await page.locator(ALERT).screenshot({ path: alertShotPath });
    shots.push({ from: alertShotPath, to: `${TAG}-m-alert.png` });

    // 解除断网 ⇒ 重试 ⇒ 入档。
    await page.unroute('**/api/canvas-writer/claim');
    await page.click(`${ALERT} .canvas-persist-retry`);
    await expect.poll(async () => {
      const a = await serverArchive(page);
      return Array.isArray(a?.tabs) ? a.tabs.map((t) => t.id) : [];
    }, { timeout: 12000, intervals: [300, 600, 1000] }).toContain('file:claim-m1');
    await expect(page.locator(ALERT)).toBeHidden({ timeout: 10000 });

    // 取证②：手机 canvas 页的页签替代可见面 —— .mf-strip chip 环上该签在场。
    await dockToCanvas(page);
    await page.waitForSelector('.mf-strip-chip[data-tab-id="file:claim-m1"]', { state: 'attached', timeout: 15000 });
    const stripShotPath = join(tmpdir(), `claim-strip-mobile-${TAG}.png`);
    await page.screenshot({ path: stripShotPath });
    shots.push({ from: stripShotPath, to: `${TAG}-m-strip.png` });

    // reload 恢复腿：权威存档已有此签 ⇒ 手机 canvas 页签环必须把签带回来。
    await page.reload({ waitUntil: 'domcontentloaded' });
    await page.waitForSelector('#activity-bar', { state: 'attached', timeout: 30000 });
    await new Promise((r) => setTimeout(r, 3000)); // 手机层壳装配 + 恢复拍落位（G2 同款）
    await dockToCanvas(page);
    await page.waitForSelector('.mf-strip-chip[data-tab-id="file:claim-m1"]', { state: 'attached', timeout: 15000 });
    const restoredShotPath = join(tmpdir(), `claim-restored-mobile-${TAG}.png`);
    await page.screenshot({ path: restoredShotPath });
    shots.push({ from: restoredShotPath, to: `${TAG}-m-restored.png` });
    console.log(`[M] claim attempts total=${claimRequests.n}`);
  } finally {
    await teardown(server, booted, `${TAG}-m-mobile`, shots);
  }
});
