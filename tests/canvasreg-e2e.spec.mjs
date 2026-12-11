// canvasreg E2E（canvas 手机端三件回归批 2026-12-01）· 真实浏览器 + 真实隔离实例。
// 运行：node node_modules/@playwright/test/cli.js test tests/canvasreg-e2e.spec.mjs --workers=1
//   MODE=fix（默认）：本工作树（修复后）⇒ 三测全绿。
//   MODE=base：E2E_CANVASREG_BASE_ROOT（基线导出树，缺省 D:/stand-tmp/stand-canvasreg/base-tree）
//   ⇒ 同一 spec 三测全红（基点 b27194471 = 线上 2026.11.30.3，取证铁律）。
//
// 三幕（作者现场报告 2026-12-01 07:34，IMG_2125：三行胶囊 + 内容已到仍显「加载中…」
// + 被动切页签；全真 Chromium recordVideo 录屏，零合成）：
//   A capsule-max-two-lines：boot 恢复激活长名 md 签（external-fix-audit__20261130_
//      171300.md，40 字）→ canvas 页活签 label 行数 ≤ 2（基点 3 行 = 红）；放不下时
//      中省略「可辨识前缀 + … + 关键尾部/扩展名」（capsuleLabel.js 单源切法）；全名
//      通道 title + aria-label 逐字等于完整文件名。390×844 与 375×812 双视口截图。
//   B loading-exits-when-content-arrives：同场景 —— 内容渲染落地（.canvas-md-scroll
//      在场 + 正文可读）后，激活 pane **不得残留「加载中…」**且 nfLazyState=loaded
//      （基点实测：恢复成功腿 renderFile「不清 pane 只 append」⇒ filler 与正文同屏
//      永挂 = 红；慢链路 1500ms 同判）。
//   C activation-only-user：激活页签只由用户显式操作触发 ——
//      ① 远端写穿「切到 B」（operation 协议 + writer 席位，复刻别的端切签）⇒ 本端
//        激活**不变**（基点：被切走 = 红）；
//      ② 远端补开新签 C ⇒ 激活不变、页签列表收敛（+1）；
//      ③ 用户点叠卡 B ⇒ 激活变 B（用户动作必须有效）；
//      ④ 远端关闭**非激活**签 B ⇒ 激活仍 B、B 从列表摘除；
//      ⑤ 远端关闭**激活**签 B ⇒ 邻位接管（kept-exception，镜像本地 closeTab 语义，
//        报告「待裁定」节申报；基点/修后同语义）。
import { test, expect } from '@playwright/test';
import { mkdtempSync, mkdirSync, readFileSync, writeFileSync, rmSync, readdirSync, copyFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import { spawn } from 'node:child_process';
import { createServer } from 'node:http';
import { once } from 'node:events';
import { randomUUID } from 'node:crypto';

const MODE = process.env.E2E_CANVASREG_MODE || 'fix'; // 'fix' | 'base'
const root = MODE === 'base'
  ? resolve(process.env.E2E_CANVASREG_BASE_ROOT || 'D:/stand-tmp/stand-canvasreg/base-tree')
  : resolve(process.cwd());
const EV = process.env.E2E_CANVASREG_EVIDENCE_DIR || join(root, '..', 'canvasreg-ev');
const LONG_NAME = 'external-fix-audit__20261130_171300.md';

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
  const dir = mkdtempSync(join(tmpdir(), 'stand-canvasreg-e2e-'));
  const home = join(dir, 'home');
  const data = join(home, '.stand');
  const wsDir = join(dir, 'workspace');
  mkdirSync(data, { recursive: true });
  mkdirSync(wsDir, { recursive: true });
  const absA = join(wsDir, LONG_NAME);
  const absB = join(wsDir, 'report.md');
  const absC = join(wsDir, 'wiki-notes.md');
  writeFileSync(absA, '# 外部修复审计报告\n\n- 审计窗口：2026-11-30 17:13\n\n正文段落供恢复腿渲染。\n\n- 项一\n- 项二\n'.repeat(30));
  writeFileSync(absB, '# Stand 交付报告\n\n- E2E 夹具 B。\n');
  writeFileSync(absC, '# Wiki 笔记\n\n- E2E 夹具 C。\n');
  writeFileSync(join(data, 'nebflow.json'), JSON.stringify({
    workSchedule: { enabled: false },
    safety: { defaultMode: 'auto-all' },
    plugins: { sources: { 'stand-dev': { enabled: false } } },
  }));
  mkdirSync(join(data, 'agents', 'bot-default'), { recursive: true });
  writeFileSync(join(data, 'agents', 'bot-default', 'agent.json'), JSON.stringify({ model: { preferred: 'mock/mock-model', fallbacks: [] } }));
  writeFileSync(join(data, 'onboarding.json'), JSON.stringify({ state: 'skipped' }));
  // 预置存档（隔离 data 根 canvas_tabs.json，boot 前）：A（长名 md，激活）+ B。
  const archive = {
    v: 2,
    tabs: [
      { id: `file:${absA}`, title: LONG_NAME, type: 'markdown', absPath: absA, pinned: true },
      { id: `file:${absB}`, title: 'report.md', type: 'markdown', absPath: absB, pinned: true },
    ],
    activeTabId: `file:${absA}`,
  };
  writeFileSync(join(data, 'canvas_tabs.json'), JSON.stringify({ ...archive, writeVersion: 1, operationLedger: [] }));
  const port = await freePort();
  const base = `http://127.0.0.1:${port}`;
  const env = {
    ...process.env,
    HOME: home, USERPROFILE: home, STAND_HOME: data, NEBFLOW_HOME: data,
    NEBFLOW_GATEWAY_PORT: String(port), LANG: 'en_US.UTF-8',
  };
  const cp = readFileSync(join(root, 'target/e2e-classpath.txt'), 'utf8').trim();
  const child = spawn(
    'java',
    // -Dnebflow.webdist=dev：强制 DevTree（<cwd>/src/main/resources/web 现烤现供），
    // 杜绝 disk-dist 陈旧腿 —— fix 树的源编辑必须原样到达浏览器。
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
    const H = { Authorization: `Bearer ${token}` };
    // 供树守卫：fix 树的 canvas.js 必须带本批标记；base 树必须不带（防错指根）。
    const servedJs = await (await fetch(`${base}/js/canvas.js`)).text();
    const marker = 'canvas-reg 批';
    if (MODE === 'fix') expect(servedJs.includes(marker), 'fix 树必须带 canvas-reg 标记').toBe(true);
    else expect(servedJs.includes(marker), 'base 树必须无 canvas-reg 标记').toBe(false);
    return { base, child, exit, token, H, dir, data, wsDir, port, absA, absB, absC, log: () => log };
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
  let portFreed = false;
  for (let i = 0; i < 20 && !portFreed; i++) {
    portFreed = await new Promise((resolveP) => {
      const probe = createServer();
      probe.once('error', () => resolveP(false));
      probe.listen(server.port, '127.0.0.1', () => probe.close(() => resolveP(true)));
    });
    if (!portFreed) await new Promise((r) => setTimeout(r, 250));
  }
  // Windows 下 JVM 退出与句柄释放有尾延迟（backups tmp 文件 EPERM）——rmSync 自带
  // 重试语义覆盖 EPERM（maxRetries × retryDelay）。仍失败 ⇒ 降级为警告＋保留目录
  // （Defender 扫描/句柄尾延迟可达数十秒）：**清理失败不否决用例断言结果**。
  try {
    rmSync(server.dir, { recursive: true, force: true, maxRetries: 40, retryDelay: 1000 });
  } catch (e) {
    console.warn(`[e2e] temp dir kept (teardown cleanup failed, non-fatal): ${server.dir} (${e.code || e.message})`);
  }
  return { dir: server.dir, port: server.port, graceful: !!result, portFreed, pid };
}

async function bootPage(browser, server, viewport, videoDir) {
  const context = await browser.newContext({
    viewport,
    isMobile: true,
    hasTouch: true,
    deviceScaleFactor: 3,
    userAgent: 'Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Mobile/15E148 Safari/604.1',
    ...(videoDir ? { recordVideo: { dir: videoDir, size: { width: viewport.width, height: viewport.height } } } : {}),
  });
  const page = await context.newPage();
  const ticket = (await (await fetch(`${server.base}/api/auth/console-ticket`, { method: 'POST', headers: { Authorization: `Bearer ${server.token}` } })).json()).ticket;
  await page.goto(`${server.base}/?ticket=${encodeURIComponent(ticket)}`, { waitUntil: 'domcontentloaded' });
  await page.waitForSelector('#mobile-dock [data-dock="canvas"]', { state: 'attached', timeout: 60000 });
  await expect.poll(() => page.evaluate(() => document.readyState)).toBe('complete');
  return { context, page };
}

/** 真实用户路径：点 dock「看板」进 canvas 页；等活签 chip + 恢复腿渲染落地。 */
async function gotoCanvas(page) {
  await page.click('#mobile-dock [data-dock="canvas"]');
  await page.waitForSelector('.mf-strip-chip.on .mf-strip-label', { state: 'visible', timeout: 30000 });
}

/** 活签读数：行数 / 中省略形态 / 全名通道 / pane 渲染态 / 激活签 id。 */
async function readCanvasState(page) {
  return page.evaluate(() => {
    const chip = document.querySelector('.mf-strip-chip.on');
    const label = chip?.querySelector('.mf-strip-label');
    const pane = document.querySelector('.canvas-tab-pane.active');
    const fillerInPane = pane ? [...pane.childNodes].some((n) => n.nodeType === 3 && n.textContent.trim() === '加载中…') : false;
    const anyFillerInPane = pane ? (pane.textContent || '').includes('加载中…') : false;
    return {
      activeTab: document.querySelector('.canvas-tab.active')?.dataset.tabId || chip?.dataset.tabId || null,
      tabCount: document.querySelectorAll('.canvas-tab').length,
      chipOn: !!chip,
      lines: label ? Math.round(label.getBoundingClientRect().height / ((parseFloat(getComputedStyle(label).lineHeight) || 1))) : 0,
      labelH: label ? Math.round(label.getBoundingClientRect().height * 10) / 10 : 0,
      labelLinesExact: label ? Math.max(1, Math.round(label.scrollHeight / ((parseFloat(getComputedStyle(label).lineHeight) || 1)))) : 0,
      text: label?.textContent ?? null,
      titleFull: chip?.title ?? null,
      ariaFull: chip?.getAttribute('aria-label') ?? null,
      fullLabel: chip?.dataset.fullLabel ?? null,
      paneLazy: pane?.dataset.nfLazyState ?? null,
      paneFillerTextNode: fillerInPane,
      paneAnyLoading: anyFillerInPane,
      paneHasMdScroll: !!pane?.querySelector('.canvas-md-scroll'),
      paneTextHead: (pane?.textContent || '').trim().slice(0, 30),
    };
  });
}

/** 以「另一台设备」身份取 writer 席位并落一笔 tab operation（他端写穿 → 服务端广播）。 */
async function remoteOp(server, op) {
  const claim = await (await fetch(`${server.base}/api/canvas-writer/claim`, {
    method: 'POST', headers: { ...server.H, 'content-type': 'application/json' },
    body: JSON.stringify({ clientId: 'e2e-device-2', tabInstanceId: 'canvasreg-remote' }),
  })).json();
  if (!claim || !claim.epoch) throw new Error('remote claim failed: ' + JSON.stringify(claim).slice(0, 200));
  const body = { ...op, clientId: 'e2e-device-2', tabInstanceId: 'canvasreg-remote', epoch: claim.epoch };
  const res = await fetch(`${server.base}/api/canvas-tabs`, {
    method: 'PUT', headers: { ...server.H, 'content-type': 'application/json' }, body: JSON.stringify(body),
  });
  if (!res.ok) throw new Error(`remote op failed ${res.status}: ${(await res.text()).slice(0, 200)}`);
  return res.json();
}
const remoteActivate = (server, id) => remoteOp(server, { operationId: randomUUID(), issuedAt: Date.now(), opened: [], closed: [], baseVersion: 0, activeTabId: id });
const remoteOpen = (server, tab) => remoteOp(server, { operationId: randomUUID(), issuedAt: Date.now(), opened: [tab], closed: [], baseVersion: 0 });
const remoteClose = (server, id) => remoteOp(server, { operationId: randomUUID(), issuedAt: Date.now(), opened: [], closed: [{ id, closedAt: Date.now() }], baseVersion: 0 });

/** 用户切签（叠卡点卡 = 真实点击）。 */
async function userSwitchViaDeck(page, tabId) {
  await page.click('.mf-cv-stack');
  await page.waitForSelector('.mf-deck-card', { state: 'visible', timeout: 15000 });
  const cssEscaped = tabId.replace(/[:]/g, '\\$&');
  await page.click(`.mf-deck-card[data-tab-id="${cssEscaped}"]`);
  await page.waitForTimeout(600);
}

async function settle(server, page, ms = 2500) {
  await page.waitForTimeout(ms);
}

async function saveShot(page, name) {
  mkdirSync(EV, { recursive: true });
  await page.screenshot({ path: join(EV, name), clip: { x: 0, y: 0, width: 390, height: 140 } });
  await page.screenshot({ path: join(EV, name.replace('.png', '-full.png')) });
}

async function collectVideo(context, name) {
  const dir = process.env.E2E_CANVASREG_VIDEO_DIR || join(EV, '..', 'videos');
  mkdirSync(dir, { recursive: true });
  await context.close();
  const video = context.pages()[0]?.video();
  const src = await video?.path();
  if (src) copyFileSync(src, join(dir, name));
}

test.describe.configure({ mode: 'serial' });

test('A capsule-max-two-lines', async ({ browser }) => {
  test.setTimeout(240000);
  const server = await start();
  try {
    const videoDir = mkdtempSync(join(tmpdir(), 'canvasreg-video-'));
    const { context, page } = await bootPage(browser, server, { width: 390, height: 844 }, videoDir);
    await gotoCanvas(page);
    // 等恢复腿内容落地（加载态必须已退，正文在场）。
    await expect.poll(async () => (await readCanvasState(page)).paneHasMdScroll, { timeout: 30000 }).toBe(true);
    const s = await readCanvasState(page);
    await saveShot(page, `A-390-${MODE}.png`);
    // 断言①：活签 label 行数 ≤ 2（基点 3 行 = 红）。
    expect(s.lines, `活签行数必须 ≤2（实测 ${s.lines}，labelH=${s.labelH}）`).toBeLessThanOrEqual(2);
    expect(s.labelLinesExact, `scrollHeight 行数必须 ≤2（实测 ${s.labelLinesExact}）`).toBeLessThanOrEqual(2);
    // 断言②：放不下 ⇒ 中省略形态（头 + … + 关键尾部含扩展名），绝不三行肥胶囊。
    if (s.text !== s.fullLabel) {
      expect(s.text.includes('…'), `超宽时必须是中省略形态（实测「${s.text}」）`).toBe(true);
      expect(s.text.endsWith('.md'), `尾部必须保留扩展名（实测「${s.text}」）`).toBe(true);
    }
    // 断言③：全名通道（title + aria-label）= 完整文件名。
    expect(s.titleFull, 'chip.title 必须是完整文件名').toBe(LONG_NAME);
    expect(s.ariaFull, 'chip[aria-label] 必须是完整文件名').toBe(LONG_NAME);
    // 375×812 双视口（同实例第二 context，作者令两档截图）。
    const ctx375 = await browser.newContext({ viewport: { width: 375, height: 812 }, isMobile: true, hasTouch: true, deviceScaleFactor: 3 });
    const page375 = await ctx375.newPage();
    const ticket = (await (await fetch(`${server.base}/api/auth/console-ticket`, { method: 'POST', headers: { Authorization: `Bearer ${server.token}` } })).json()).ticket;
    await page375.goto(`${server.base}/?ticket=${encodeURIComponent(ticket)}`, { waitUntil: 'domcontentloaded' });
    await page375.waitForSelector('#mobile-dock [data-dock="canvas"]', { state: 'attached', timeout: 60000 });
    await page375.click('#mobile-dock [data-dock="canvas"]');
    await page375.waitForSelector('.mf-strip-chip.on .mf-strip-label', { state: 'visible', timeout: 30000 });
    await expect.poll(async () => (await readCanvasState(page375)).paneHasMdScroll, { timeout: 30000 }).toBe(true);
    const s375 = await readCanvasState(page375);
    mkdirSync(EV, { recursive: true });
    await page375.screenshot({ path: join(EV, `A-375-${MODE}.png`), clip: { x: 0, y: 0, width: 375, height: 140 } });
    await page375.screenshot({ path: join(EV, `A-375-${MODE}-full.png`) });
    expect(s375.lines, `375 档活签行数必须 ≤2（实测 ${s375.lines}）`).toBeLessThanOrEqual(2);
    expect(s375.titleFull).toBe(LONG_NAME);
    await ctx375.close();
    await collectVideo(context, `A-capsule-${MODE}.webm`);
  } finally {
    await stop(server);
  }
});

test('B loading-exits-when-content-arrives', async ({ browser }) => {
  test.setTimeout(240000);
  const server = await start();
  try {
    const videoDir = mkdtempSync(join(tmpdir(), 'canvasreg-video-'));
    const { context, page } = await bootPage(browser, server, { width: 390, height: 844 }, videoDir);
    await gotoCanvas(page);
    // 内容落地（恢复成功腿：readFile 应答 → renderFile）。
    await expect.poll(async () => (await readCanvasState(page)).paneHasMdScroll, { timeout: 30000 }).toBe(true);
    const s = await readCanvasState(page);
    await saveShot(page, `B-390-${MODE}.png`);
    // 断言①：加载态必须已退 —— pane 无「加载中…」（文本节点与任何深替都算）。
    expect(s.paneAnyLoading, `内容已渲染但 pane 仍含「加载中…」（实测 head=「${s.paneTextHead}」）`).toBe(false);
    expect(s.paneFillerTextNode, '激活腿置入的 filler 文本节点必须被摘除').toBe(false);
    // 断言②：lazyState 必须是 loaded（不再是 loading）。
    expect(s.paneLazy, '恢复成功腿必须置 nfLazyState=loaded').toBe('loaded');
    // 断言③：正文确实在场（不是被清空）。
    expect(s.paneTextHead.length, 'pane 正文必须在场').toBeGreaterThan(0);
    expect(s.paneHasMdScroll).toBe(true);
    await collectVideo(context, `B-loading-${MODE}.webm`);
  } finally {
    await stop(server);
  }
});

test('C activation-only-user', async ({ browser }) => {
  test.setTimeout(300000);
  const server = await start();
  try {
    const videoDir = mkdtempSync(join(tmpdir(), 'canvasreg-video-'));
    const { context, page } = await bootPage(browser, server, { width: 390, height: 844 }, videoDir);
    await gotoCanvas(page);
    await expect.poll(async () => (await readCanvasState(page)).paneHasMdScroll, { timeout: 30000 }).toBe(true);
    const idA = `file:${server.absA}`;
    const idB = `file:${server.absB}`;
    const idC = `file:${server.absC}`;

    // ① 远端写穿「切到 B」⇒ 本端激活不变（基点：applyLiveTabsFrame 跟随远端
    //    activeTabId = 被切走，红）。
    await remoteActivate(server, idB);
    await settle(server, page);
    let s = await readCanvasState(page);
    await saveShot(page, `C1-remote-switch-${MODE}.png`);
    expect(s.activeTab, `远端切签后本端激活必须不变（实测 ${s.activeTab}）`).toBe(idA);

    // ② 远端补开新签 C ⇒ 激活不变；页签列表收敛（+1）。
    await remoteOpen(server, { id: idC, title: 'wiki-notes.md', type: 'markdown', absPath: server.absC, pinned: true });
    await settle(server, page, 3500);
    s = await readCanvasState(page);
    await saveShot(page, `C2-remote-open-${MODE}.png`);
    expect(s.activeTab, `远端补开后激活必须不变（实测 ${s.activeTab}）`).toBe(idA);
    expect(s.tabCount, `远端补开的签必须进本端列表（实测 ${s.tabCount}）`).toBe(3);

    // ③ 用户点叠卡 B ⇒ 激活变 B（用户动作必须有效——闸不能矫枉过正）。
    await userSwitchViaDeck(page, idB);
    s = await readCanvasState(page);
    await saveShot(page, `C3-user-switch-${MODE}.png`);
    expect(s.activeTab, `用户点卡必须换激活（实测 ${s.activeTab}）`).toBe(idB);

    // ④ 远端关闭**非激活**签 A ⇒ 激活仍 B；A 从列表摘除。
    await remoteClose(server, idA);
    await settle(server, page, 3500);
    s = await readCanvasState(page);
    await saveShot(page, `C4-remote-close-inactive-${MODE}.png`);
    expect(s.activeTab, `远端关非激活签不得动激活（实测 ${s.activeTab}）`).toBe(idB);
    expect(s.tabCount, `被远端关闭的签必须摘除（实测 ${s.tabCount}）`).toBe(2);

    // ⑤ 远端关闭**激活**签 B ⇒ 邻位接管（kept-exception：内容被远端关掉 ≠
    //    激活被抢；语义同本地 closeTab，报告申报）。断言 = 激活必有落点且 ≠ B。
    await remoteClose(server, idB);
    await settle(server, page, 3500);
    s = await readCanvasState(page);
    await saveShot(page, `C5-remote-close-active-${MODE}.png`);
    expect(s.activeTab, '激活签被远端关闭后必须有邻位接管落点').toBeTruthy();
    expect(s.activeTab).not.toBe(idB);
    expect(s.tabCount).toBe(1);
    await collectVideo(context, `C-activation-${MODE}.webm`);
  } finally {
    await stop(server);
  }
});
