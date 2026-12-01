// ask-code-copy-repro.spec.mjs — canvas ask 代码块「复制」按钮真机复现＋红绿验收。
//
// 作者反馈（2026-12-01 18:56 逐字）：「canvas ask 发的可复制的代码块的复制按钮
// 我点不动 复制不了」。
//
// 本 spec 起一个**真隔离实例**（真路由/真数据/真前端 dist，cwd=本工作树 ⇒
// DiskDist = 本树 build/web-dist），用 mock LLM 让真引擎跑出真 ask 回合，
// 在真 canvas ask 气泡里长出 .code-block-wrap/.code-copy-btn，再按矩阵逐格
// 真点复制按钮并取四类读数：
//   A1 剪贴板读回含唯一标记 ASK_CODE_COPY_MARKER_88（真写入）；
//   A2 document.elementFromPoint(按钮中心) 命中按钮自身/子孙（覆盖层不截指针，
//      定向负控①）；
//   A3 按钮真实收到 pointerdown+mousedown+click（委托链活着，定向负控②）；
//   A4 复制后按钮出现可见成功反馈（.copied / 文案换「已复制」，chat.copied 同节奏）。
// 矩阵：入口 × 视口 × 主题 = 2×2×2 = 8 格。
//   入口 secure  = http://127.0.0.1:<enginePort>（环回 ⇒ 安全上下文）；
//   入口 insecure = http://<局域网IP>:<forwardPort>（TCP 级转发到引擎 ⇒ 浏览器
//     源为非环回 http ⇒ 非安全上下文，navigator.clipboard 缺失）。
// 两步红法：--phase red（修前）期望 insecure 格 A1/A4 红、secure 格绿；
//           --phase green（修后）期望全绿。红相位同时要求 insecure 格捕到
//           控制台 TypeError（根因证据：无回退直接 navigator.clipboard.writeText）。
//
// 隔离纪律：home=mkdtemp（不入宿主数据根）；端口避开 {6138,8080,8097,3000,5173}；
// 只杀自己 spawn 的进程（记 PID、kill、netstat 核对端口无监听）；宿主 :6138 零连接。
//
// 用法：node tests/ask-code-copy-repro.spec.mjs [--phase red|green]
//   PW_CORE=<playwright-core 路径>  CHROMIUM_EXE=<chrome 路径>
//   EVIDENCE_DIR=<证据目录>（缺省 <os.tmpdir>/ask-code-copy-evidence）
//   KEEP_ISO=1 保留隔离 home 供检查

import { spawn, spawnSync } from 'node:child_process';
import net from 'node:net';
import { createRequire } from 'node:module';
import {
  mkdirSync, mkdtempSync, writeFileSync, readFileSync, existsSync, rmSync, readdirSync, cpSync,
} from 'node:fs';
import { tmpdir } from 'node:os';
import { join, resolve, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const REPO = resolve(HERE, '..');
const PHASE = (process.argv.includes('--phase') ? process.argv[process.argv.indexOf('--phase') + 1] : 'observe');
const EVIDENCE_DIR = process.env.EVIDENCE_DIR || join(tmpdir(), 'ask-code-copy-evidence');
const FORBIDDEN = new Set([6138, 8080, 8097, 3000, 5173]);
const MARKER = 'ASK_CODE_COPY_MARKER_88';
const TRIGGER = '给我一个代码块';

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const log = (...a) => console.log('[repro]', ...a);

function resolvePwCore() {
  const cand = [
    process.env.PW_CORE,
    'D:/stand-tmp/stand-ask-code-copy/rt/node_modules/playwright-core',
  ].filter(Boolean);
  for (const c of cand) {
    if (existsSync(join(c, 'package.json'))) return createRequire(join(c, 'package.json'))('playwright-core');
  }
  throw new Error('playwright-core 不可解析：设 PW_CORE=<路径>');
}

function resolveChromium(pw) {
  const cand = [
    process.env.CHROMIUM_EXE,
    'D:/stand-cache/playwright/chromium-1255/chrome-win64/chrome.exe',
  ].filter(Boolean);
  for (const c of cand) if (existsSync(c)) return { executablePath: c };
  return { channel: 'msedge' }; // 本机 Edge 兜底
}

async function freePort() {
  for (;;) {
    const s = net.createServer();
    await new Promise((ok, fail) => s.listen(0, '127.0.0.1', ok).once('error', fail));
    const p = s.address().port;
    await new Promise((ok) => s.close(ok));
    if (p >= 1024 && !FORBIDDEN.has(p)) return p;
  }
}

function netstatListeners(port) {
  const r = spawnSync('netstat', ['-ano', '-p', 'tcp'], { encoding: 'utf8' });
  if (r.error || !r.stdout) return [];
  const out = [];
  for (const line of r.stdout.split('\n')) {
    if (!line.includes('LISTENING')) continue;
    const m = line.trim().match(/(?:[\d.]+|\[::\]):(\d+)\s+\S+\s+(\d+)$/);
    if (m && Number(m[1]) === port) out.push(Number(m[2]));
  }
  return out;
}

import os from 'node:os';
function pickLanIp() {
  const faces = os.networkInterfaces();
  const hits = [];
  for (const [name, addrs] of Object.entries(faces)) {
    for (const a of addrs || []) {
      if (a.family === 'IPv4' && !a.internal) hits.push({ name, addr: a.address });
    }
  }
  hits.sort((x, y) => (/^(192\.168|10\.|172\.(1[6-9]|2\d|3[01]))\./.test(y.addr) ? 1 : 0) - (/^(192\.168|10\.|172\.(1[6-9]|2\d|3[01]))\./.test(x.addr) ? 1 : 0));
  if (!hits.length) throw new Error('本机无非环回 IPv4，insecure 入口无法布线');
  return hits[0];
}

/** TCP 级转发：LAN-IP:listenPort → 127.0.0.1:targetPort（字节透明，HTTP/WS 皆过）。 */
function startForward(listenIp, listenPort, targetPort) {
  const srv = net.createServer((sock) => {
    const up = net.connect(targetPort, '127.0.0.1');
    sock.pipe(up);
    up.pipe(sock);
    sock.on('error', () => { try { up.destroy(); } catch { /* */ } });
    up.on('error', () => { try { sock.destroy(); } catch { /* */ } });
  });
  return new Promise((ok, fail) => {
    srv.once('error', fail);
    srv.listen(listenPort, listenIp, () => ok(srv));
  });
}

async function httpStatus(url, init) {
  try { return (await fetch(url, { signal: AbortSignal.timeout(3000), ...init })).status; } catch { return 0; }
}

async function waitHealth(base, ms) {
  const end = Date.now() + ms;
  while (Date.now() < end) {
    const s = await httpStatus(base + '/api/health');
    if (s === 200) return true;
    await sleep(300);
  }
  return false;
}

function git(cwd, args) {
  const r = spawnSync('git', ['-c', 'user.email=evidence@local', '-c', 'user.name=evidence', ...args], { cwd, encoding: 'utf8' });
  if (r.status !== 0) throw new Error(`git ${args.join(' ')} failed: ${r.stderr || r.stdout}`);
  return (r.stdout || '').trim();
}

const PROJECT = 'ask-code-copy-demo';

async function startMockLlm() {
  const port = await freePort();
  const child = spawn(process.execPath, [join(HERE, 'fixtures', 'ask-code-copy', 'mock-llm.mjs'), String(port)], { stdio: 'pipe' });
  let out = '';
  child.stdout.on('data', (d) => { out += d; });
  child.stderr.on('data', (d) => { out += d; });
  await sleep(600);
  if (!out.includes('listening')) throw new Error('mock-llm 未起：' + out.slice(0, 200));
  log('mock-llm on', port);
  return { port, child };
}

async function startIsolated(mock) {
  const isoBase = join(tmpdir(), 'ask-code-copy-iso');
  mkdirSync(isoBase, { recursive: true });
  const root = mkdtempSync(join(isoBase, 'run-'));
  const home = join(root, 'home');
  mkdirSync(home, { recursive: true });
  const hostRoot = join(os.homedir(), '.stand');
  if (resolve(home) === resolve(hostRoot)) throw new Error('refusing host data root');

  writeFileSync(join(home, 'nebflow.json'), JSON.stringify({
    workSchedule: { enabled: false },
    safety: { defaultMode: 'auto-all' },
    plugins: { autoAllocate: false },
    llm: {
      providers: { mock: { baseUrl: `http://127.0.0.1:${mock.port}/v1/`, apiKey: 'sk-mock', protocol: 'openai', models: [{ id: 'mock-1', maxTokens: 8192, contextWindow: 128000 }] } },
      fallback: { preferred: 'mock/mock-1', fallbacks: [] },
    },
  }, null, 2) + '\n');
  writeFileSync(join(home, 'onboarding.json'), JSON.stringify({ state: 'skipped' }) + '\n');
  try { cpSync(join(hostRoot, 'agents'), join(home, 'agents'), { recursive: true, filter: (s) => !s.includes('.bak') }); } catch { /* optional */ }
  const agentsDir = join(home, 'agents');
  if (existsSync(agentsDir)) {
    for (const name of readdirSync(agentsDir)) {
      const aj = join(agentsDir, name, 'agent.json');
      if (!existsSync(aj)) continue;
      let obj = {};
      try { obj = JSON.parse(readFileSync(aj, 'utf8')); } catch { obj = {}; }
      obj.model = { preferred: 'mock/mock-1', fallbacks: [] };
      writeFileSync(aj, JSON.stringify(obj) + '\n');
    }
  }

  const ws = join(home, 'ws-' + PROJECT);
  mkdirSync(ws, { recursive: true });
  writeFileSync(join(ws, 'project-notes.md'), `# ${PROJECT}\n\nask-code-copy repro workspace.\n`);
  writeFileSync(join(ws, 'welcome.md'), '# 欢迎\n\n第一行\n第二行\n第三行\n');
  writeFileSync(join(ws, '.gitignore'), '.nebflow/\n');
  git(ws, ['init', '-q']);
  git(ws, ['add', '-A']);
  git(ws, ['commit', '-q', '-m', 'baseline']);

  const projDir = join(home, 'projects', PROJECT);
  mkdirSync(projDir, { recursive: true });
  writeFileSync(join(projDir, 'project.json'), JSON.stringify({ name: PROJECT, workspace: ws, agentFile: join(ws, 'project-notes.md'), createdAt: 1763600000000 }, null, 2) + '\n');

  const port = await freePort();
  const base = `http://127.0.0.1:${port}`;
  const env = { ...process.env, STAND_HOME: home, NEBFLOW_HOME: home, NEBFLOW_GATEWAY_PORT: String(port) };
  delete env.STAND_OPEN_BROWSER; delete env.NEBFLOW_OPEN_BROWSER;
  const cp = readFileSync(join(REPO, 'target', 'iso-fullclasspath.txt'), 'utf8').trim().split('\n').pop();
  if (!cp || !cp.includes(';')) throw new Error('classpath 缓存不可用（先跑 sbt export Runtime/fullClasspath）');
  const child = spawn('java', ['-cp', cp, 'nebflow.Main', '--home', home, '--port', String(port), '--no-browser', '--foreground'], {
    cwd: REPO, env, stdio: ['ignore', 'pipe', 'pipe'],
  });
  let eng = '';
  child.stdout.on('data', (d) => { eng += d; });
  child.stderr.on('data', (d) => { eng += d; });
  const ok = await waitHealth(base, 120_000);
  if (!ok) {
    try { child.kill(); } catch { /* */ }
    throw new Error('engine not ready:\n' + eng.slice(-2500));
  }
  const staticLine = eng.split('\n').find((l) => /static|dist|web/i.test(l)) || '';
  log('isolated ready', base, 'pid', child.pid, staticLine.trim().slice(0, 160));
  return { root, home, ws, port, base, child, engineLog: () => eng };
}

function getClipboardOs() {
  const r = spawnSync('powershell', ['-NoProfile', '-Command', 'Get-Clipboard -Raw'], { encoding: 'utf8', timeout: 8000 });
  return r.status === 0 ? String(r.stdout || '') : null;
}

// ── 单格执行 ────────────────────────────────────────────────────────────────

async function runCell(pw, browser, inst, cell) {
  const { entry, viewport, theme } = cell;
  const label = `${entry.name}-${viewport.name}-${theme}`;
  const res = { label, origin: entry.origin, consoleErrors: [], pageErrors: [], notes: [] };
  const shot = async (name) => {
    const file = join(EVIDENCE_DIR, `${label}-${name}.png`);
    await cell._page.screenshot({ path: file });
    return file;
  };
  try {
    const ctx = await browser.newContext({
      viewport: { width: viewport.w, height: viewport.h },
      deviceScaleFactor: viewport.dsf || 1,
      isMobile: !!viewport.mobile,
      hasTouch: !!viewport.mobile,
      colorScheme: theme === 'dark' ? 'dark' : 'light',
    });
    await ctx.grantPermissions(['clipboard-read', 'clipboard-write'], { origin: entry.origin }).catch(() => {});
    await ctx.addInitScript(() => { localStorage.setItem('nebflow_locale', 'zh-CN'); });
    const page = await ctx.newPage();
    cell._page = page;
    page.on('pageerror', (e) => res.pageErrors.push(String(e.message || e).slice(0, 300)));
    page.on('console', (m) => { if (m.type() === 'error') res.consoleErrors.push(m.text().slice(0, 300)); });

    const t = await (await fetch(inst.base + '/api/auth/console-ticket', { method: 'POST', headers: { authorization: `Bearer ${inst.token}` } })).json();
    await page.goto(`${entry.origin}/?ticket=${encodeURIComponent(t.ticket)}`, { waitUntil: 'domcontentloaded', timeout: 30000 });
    await page.waitForSelector('#activity-bar', { state: 'attached', timeout: 30000 });
    await sleep(800);

    // 真用户路径打开 welcome.md：桌面尺寸下经 explorer 展开（点项目夹）→ 点文件行。
    // 手机格先以桌面尺寸完成开档，再缩视口进移动层（= 真实用户「窗口变窄/旋转屏」
    // 路径），最后发应用自身的 nf:canvas-open-intent（navController 既有监听腿）把
    // canvas 页提到前台 —— 手机层无 explorer，文件本就经既有管线从别处开入。
    await page.setViewportSize({ width: 1440, height: 900 });
    const folderRow = page.locator('#explorer-tree .explorer-item.explorer-folder').first();
    await folderRow.waitFor({ state: 'visible', timeout: 20000 });
    const expanded = await folderRow.getAttribute('aria-expanded');
    if (expanded !== 'true') { await folderRow.click(); await sleep(600); }
    const item = page.locator('#explorer-tree .explorer-item.explorer-file[data-path*="welcome.md"]').first();
    await item.waitFor({ state: 'visible', timeout: 20000 });
    await item.click();
    await page.waitForSelector('.canvas-tab-pane', { state: 'visible', timeout: 20000 });
    await sleep(800);
    if (viewport.mobile) {
      await page.setViewportSize({ width: viewport.w, height: viewport.h });
      await sleep(900);
      await page.evaluate(() => document.dispatchEvent(new CustomEvent('nf:canvas-open-intent', { detail: { why: 'ask-code-copy repro mobile' } })));
      await sleep(600);
      res.notes.push('手机格 = 桌面尺寸真 explorer 开档后缩视口进移动层 + canvas-open-intent 提页');
    }

    // ask 面板：点 .ask-fab → 输入 → 发送
    const fab = page.locator('.ask-fab').first();
    await fab.waitFor({ state: 'visible', timeout: 15000 });
    await fab.click();
    await sleep(600);
    const ta = page.locator('.ask-input textarea').first();
    await ta.waitFor({ state: 'visible', timeout: 15000 });
    await ta.fill(TRIGGER);
    await page.locator('.ask-send').first().click();
    res.notes.push('ask 回合已发送，等待 mock 回复');

    const btn = page.locator('.ask-bub .code-block-wrap .code-copy-btn').first();
    await btn.waitFor({ state: 'visible', timeout: 90_000 });
    await sleep(400); // 渲染/高亮稳定

    // 布点读数（修前证据：按钮在视口内、几何健康）
    const geo = await btn.evaluate((el) => {
      const r = el.getBoundingClientRect();
      return { x: r.x, y: r.y, w: r.width, h: r.height, visible: r.width > 0 && r.height > 0 };
    });
    res.geo = geo;
    if (!geo.visible) throw new Error('复制按钮不可见：' + JSON.stringify(geo));

    // 仪器：按钮真事件 + document copy 事件 + elementFromPoint
    await page.evaluate(() => {
      const el = document.querySelector('.ask-bub .code-block-wrap .code-copy-btn');
      window.__copyProbe = { events: [], copyData: null };
      for (const type of ['pointerdown', 'mousedown', 'click']) {
        el.addEventListener(type, (e) => window.__copyProbe.events.push(type + '@' + (e.isTrusted ? 'trusted' : 'synthetic')), { capture: true });
      }
      document.addEventListener('copy', (e) => {
        try { window.__copyProbe.copyData = e.clipboardData ? e.clipboardData.getData('text/plain') : null; } catch { /* */ }
      }, { capture: true });
    });
    const box = await btn.boundingBox();
    const center = { x: box.x + box.width / 2, y: box.y + box.height / 2 };
    res.elementFromPoint = await page.evaluate(([cx, cy]) => {
      const el = document.elementFromPoint(cx, cy);
      return el ? el.tagName.toLowerCase() + (el.classList.length ? '.' + String(el.className).trim().split(/\s+/).slice(0, 3).join('.') : '') : 'null';
    }, [center.x, center.y]);
    res.efpIsButton = await page.evaluate(([cx, cy]) => {
      const el = document.elementFromPoint(cx, cy);
      const btn = document.querySelector('.ask-bub .code-block-wrap .code-copy-btn');
      return !!el && !!btn && (el === btn || btn.contains(el) || el.contains(btn));
    }, [center.x, center.y]);

    res.shotBefore = await shot('before.png');

    // 真点（鼠标走真实 hit-test 路径）
    await page.mouse.move(center.x, center.y);
    await page.mouse.down();
    await page.mouse.up();
    await sleep(500);

    res.probeEvents = await page.evaluate(() => window.__copyProbe.events);
    res.copyEventData = await page.evaluate(() => window.__copyProbe.copyData);
    res.feedback = await btn.evaluate((el) => ({
      copied: el.classList.contains('copied'),
      spanText: (el.querySelector('span') ? el.querySelector('span').textContent : '').trim(),
    }));
    res.shotAfter = await shot('after.png');

    // 剪贴板读回：secure 走 API；insecure 走 copy 事件捕获 + OS 级 Get-Clipboard
    if (entry.secure) {
      await page.bringToFront();
      res.clipboardRead = await page.evaluate(() => navigator.clipboard.readText().catch((e) => 'ERR:' + String(e).slice(0, 80)));
    } else {
      const osClip = getClipboardOs();
      res.clipboardRead = res.copyEventData != null ? res.copyEventData : (osClip != null ? osClip : 'NO_READBACK');
      res.clipboardOsRead = osClip != null ? osClip.slice(0, 200) : null;
    }
    res.markerInClipboard = String(res.clipboardRead || '').includes(MARKER);
  } catch (e) {
    res.error = String(e && e.message || e).slice(0, 400);
    try { await shot('error.png'); } catch { /* */ }
  }
  try { await cell._page ? cell._page.context().close() : null; } catch { /* */ }
  return res;
}

function judge(res) {
  return {
    A1_copy: res.markerInClipboard === true,
    A2_hit: res.efpIsButton === true,
    A3_events: Array.isArray(res.probeEvents) && res.probeEvents.includes('pointerdown@trusted') && res.probeEvents.includes('click@trusted'),
    A4_feedback: !!(res.feedback && (res.feedback.copied || (res.feedback.spanText && res.feedback.spanText !== '复制' && res.feedback.spanText !== 'Copy'))),
  };
}

async function main() {
  mkdirSync(EVIDENCE_DIR, { recursive: true });
  const pw = resolvePwCore();
  const mock = await startMockLlm();
  const inst = await startIsolated(mock);
  inst.token = readFileSync(join(inst.home, 'auth.json'), 'utf8').trim().replace(/^"|"$/g, '');

  const lan = pickLanIp();
  const fwdPort = await freePort();
  const fwd = await startForward(lan.addr, fwdPort, inst.port);
  log('insecure 入口转发', `${lan.addr}:${fwdPort} → 127.0.0.1:${inst.port}（iface ${lan.name}）`);

  const entries = [
    { name: 'secure', origin: `http://127.0.0.1:${inst.port}`, secure: true },
    { name: 'insecure', origin: `http://${lan.addr}:${fwdPort}`, secure: false },
  ];
  const viewports = [
    { name: 'desktop', w: 1440, h: 900, dsf: 1 },
    { name: 'mobile', w: 390, h: 844, dsf: 2, mobile: true },
  ];
  const themes = ['light', 'dark'];

  const browser = await pw.chromium.launch({ headless: false, ...resolveChromium(pw) });
  const cells = [];
  try {
    for (const entry of entries) {
      for (const viewport of viewports) {
        for (const theme of themes) {
          const cell = { entry, viewport, theme };
          log('── cell', `${entry.name}/${viewport.name}/${theme}`);
          const res = await runCell(pw, browser, inst, cell);
          const verdict = judge(res);
          cells.push({ cell: { entry: entry.name, viewport: viewport.name, theme }, ...res, verdict });
          for (const [k, v] of Object.entries(verdict)) log(`   ${v ? 'PASS' : 'FAIL'}  ${k}`);
          if (res.error) log('   ERROR', res.error);
        }
      }
    }
  } finally {
    try { await browser.close(); } catch { /* */ }
    try { fwd.close(); } catch { /* */ }
  }

  // 实例回收：按 PID kill → netstat 核对端口无监听
  const pid = inst.child.pid;
  try { inst.child.kill(); } catch { /* */ }
  await sleep(1500);
  const still = netstatListeners(inst.port);
  if (still.length) {
    try { inst.child.kill('SIGKILL'); } catch { /* */ }
    await sleep(1000);
  }
  const remaining = netstatListeners(inst.port);
  log('instance pid', pid, 'port', inst.port, 'listeners after teardown:', JSON.stringify(remaining), remaining.length ? 'RED' : 'CLEAN');
  try { mock.child.kill(); } catch { /* */ }

  // 汇总断言
  const summary = {
    generatedAt: new Date().toISOString(),
    phase: PHASE,
    enginePort: inst.port, insecureOrigin: entries[1].origin,
    instancePid: pid, portCleanAfterTeardown: remaining.length === 0,
    isoHome: inst.home, evidenceDir: EVIDENCE_DIR,
    cells,
  };
  writeFileSync(join(EVIDENCE_DIR, 'evidence.json'), JSON.stringify(summary, null, 2));
  log('evidence →', join(EVIDENCE_DIR, 'evidence.json'));

  if (PHASE !== 'observe') {
    let ok = true;
    const problems = [];
    for (const c of cells) {
      const insecure = c.cell.entry === 'insecure';
      if (PHASE === 'green') {
        for (const [k, v] of Object.entries(c.verdict)) if (!v) { ok = false; problems.push(`${c.cell.entry}/${c.cell.viewport}/${c.cell.theme} ${k} 应绿实红`); }
        if (!summary.portCleanAfterTeardown) { ok = false; problems.push('端口未清干净'); }
      } else if (PHASE === 'red') {
        if (insecure && (c.verdict.A1_copy || c.verdict.A4_feedback)) { ok = false; problems.push(`${c.cell.entry}/${c.cell.viewport}/${c.cell.theme} 修前应红却绿（A1/A4）`); }
        if (!insecure && (!c.verdict.A1_copy || !c.verdict.A4_feedback)) { ok = false; problems.push(`${c.cell.entry}/${c.cell.viewport}/${c.cell.theme} 修前 secure 应绿却红（A1/A4）`); }
        if (!c.verdict.A2_hit || !c.verdict.A3_events) { ok = false; problems.push(`${c.cell.entry}/${c.cell.viewport}/${c.cell.theme} A2/A3 负控应恒绿却红（根因不在覆盖层/委托）`); }
        if (insecure && !c.consoleErrors.length && !c.pageErrors.length) { ok = false; problems.push(`${c.cell.entry}/… 修前 insecure 未捕到控制台错误（根因证据缺失）`); }
      }
    }
    log(`RESULT: ${ok ? (PHASE === 'red' ? 'EXPECTED-RED CONFIRMED（修前红相位符合预期）' : 'ALL GREEN') : 'UNEXPECTED'}`);
    if (!ok) for (const p of problems) log('  ✗', p);
    process.exitCode = ok ? 0 : 1;
  } else {
    log('RESULT: observe（仅记录，不做红绿判定）');
  }
}

main().catch((e) => { console.error('[repro] FATAL', e); process.exitCode = 1; });
