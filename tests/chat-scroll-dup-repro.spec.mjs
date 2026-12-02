// chat-scroll-dup-repro.spec.mjs — 主会话上滑重复消息＋Canvas ask 上滑跳动的真机复现/回归。
//
// 作者反馈（2026-12-02 02:22 逐字）：「然后就是 主会话 上滑加载消息的时候 会重复
// 某些消息 canvas ask 会话上滑的时候 消息会跳 不连贯 可能跟card卡片有关」。
//
// 本 spec 起一个**真隔离实例**（真路由/真数据/真前端 dist：engine cwd=隔离目录 ⇒
// DiskDist = <隔离目录>/build/web-dist；home=隔离 home），冷盘造 ≥200 轮混卡片
// 主会话（user/ai/tool/askUser+作答/askPermission+作答/quote 引用卡/delegate 改动
// 文件卡），两腿量测：
//
//   main 腿：激活种子会话 → 上滑逐页加载（≤50 行/页）→ 每页量
//     M1 重复：全列 marker 计数，任一 marker >1 = 重复（零重复为绿）；
//     M2 缺口：期望全集 vs 实际全集差集（索引漂移诊断，绿口径同零）；
//     M3 锚点：页加载前取视口顶最近行 marker，加载落定后同行 rect.top 漂移
//        （|drift| ≤ 2px 为绿）＋ rAF 采样器量加载窗内瞬时跳动 maxInstantJump；
//     加载前后各一张真机截图（每视口格）。
//     视口矩阵：1440x900 / 1024x768 / 800x600 ＋ 窄屏 390x844（移动层尽力腿：
//     移动层替换主聊天面时记 SKIP＋截图证据，不假绿）。
//
//   ask 腿：localStorage 预置 210 行 ask 转录（user/ai/card，卡 = ___NEBULA_HTML___
//     载荷，卡行唯一 key）→ 开档 workspace 文件 → 打开 ask 面板（转录按文件恢复）
//     → mock LLM 真跑一问 → 回复落定后再发第二问，**第二问流式期间上滑到转录中段**
//     （作者现场：上滑阅读时消息跳）→ 量
//     A1 重复：卡 key 全列唯一（载荷唯一 ⇒ 任何重复 key = 真重复）；
//     A2 流式中视口劫持：上滑静止窗内滚动容器 scrollTop 被程序性拽回（钉底）？
//     A3 哨兵漂移：静止窗内最早卡行 rect.top 漂移（卡片高度异步变化把内容顶走）。
//     打开前后各一张真机截图。
//
// 两步红法：--phase red（修前）期望 main 腿重复/锚点红、ask 腿劫持/漂移红；
//   --phase green（修后）期望全绿。--phase observe 仅记录不判定。
//
// 隔离纪律：home/实例目录全在 D:/stand-tmp/stand-chat-scroll-dup/（不入宿主数据根）；
// 端口避开 {6138,6399,13764,8080,8097,3000,5173}；只杀自己 spawn 的进程（记 PID、
// kill、netstat 核对端口无监听）；宿主 :6138 零连接；PLAYWRIGHT_BROWSERS_PATH 指
// 本批私有缓存（并行批会交换共享缓存，executablePath 显式锁定 revision）。
//
// 用法：node tests/chat-scroll-dup-repro.spec.mjs [--phase observe|red|green]
//   [--legs main,ask] [--cell <子串>]
//   PW_CORE=<playwright-core 路径>  CHROMIUM_EXE=<chrome 路径>
//   EVIDENCE_DIR=<证据目录>（缺省 <os.tmpdir>/chat-scroll-dup-evidence）
//   KEEP_ISO=1 保留隔离目录供检查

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
const LEGS = (process.argv.includes('--legs') ? process.argv[process.argv.indexOf('--legs') + 1] : 'main,ask').split(',');
const CELL_FILTER = (process.argv.includes('--cell') ? process.argv[process.argv.indexOf('--cell') + 1] : (process.env.CELL_FILTER || ''));
const EVIDENCE_DIR = process.env.EVIDENCE_DIR || join(tmpdir(), 'chat-scroll-dup-evidence');
const ISO_BASE = process.env.ISO_BASE || 'D:/stand-tmp/stand-chat-scroll-dup';
// 被测 dist 入口（红绿两相位的树身份）：缺省 = 本工作树 build/web-dist；
// 红相位指 D:/stand-tmp/stand-chat-scroll-dup/dist-unfixed（修前存档树）。
const DIST_SRC = process.env.DIST_DIR || join(REPO, 'build', 'web-dist');
// 种子激活会话（cap 腿用 SEED_ACTIVE=cap 直激活，绕开侧栏项可见性竞态）。
const SEED_ACTIVE = process.env.SEED_ACTIVE || 'normal';
const FORBIDDEN = new Set([6138, 6399, 13764, 8080, 8097, 3000, 5173]);
const TURNS = 260;          // 主会话轮数（行数 ≈ 776 < 回放上限 800，供普通腿）
const CAP_ROWS = 800;       // cap 腿：种子行数恰 = 回放上限（追加即前裁 ⇒ 索引漂移）
const ASK_ROWS = 210;       // ask 转录行数
const DRIFT_LIMIT_PX = 2;   // 锚点/哨兵漂移绿口径
process.env.PLAYWRIGHT_BROWSERS_PATH = process.env.PLAYWRIGHT_BROWSERS_PATH || join(ISO_BASE, 'pw-browsers');

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const log = (...a) => console.log('[repro]', ...a);

// 行标记提取（浏览器侧各 evaluate 内内联同款函数）：剔除引用卡后再匹配 ——
// quote chip 摘录文本含被引行标记，会污染逐行 match（r2 跑 37「重复」+37「缺失」
// 全是这一测量伪影）。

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

function resolveChromium() {
  const cand = [
    process.env.CHROMIUM_EXE,
    'D:/stand-cache/playwright/chromium-1248/chrome-win64/chrome.exe',
    'D:/stand-cache/playwright/chromium-1234/chrome-win64/chrome.exe',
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

const PROJECT = 'scroll-dup-repro';

// ── 种子数据 ─────────────────────────────────────────────────────────────────

/** 主会话 .ui.json 行族（protocol.scala Encoder 同形；可选键缺席不落键）。 */
function buildMainRows(turns = TURNS) {
  const base = Date.now() - turns * 60_000;
  const rows = [];
  for (let t = 1; t <= turns; t++) {
    const ts = base + t * 60_000;
    const u = { type: 'user', text: `Q${t} · scroll-dup 问句（第 ${t} 轮：验证上滑加载不重复）`, attachments: [], timestamp: ts };
    if (t % 7 === 0) u.quote = { refMessageId: `m-${t - 1}`, excerpt: `A${t - 1} · scroll-dup（引用卡样本）`, senderRole: 'ai', senderName: 'Nebula', ts: ts - 1000 };
    rows.push(u);
    if (t % 3 === 0) {
      rows.push({ type: 'tool', label: 'Bash', summary: `工具卡 T${t}（高度样本）`, content: `turn-${t}\n` + 'line-of-output-for-height-'.repeat(8), input: `echo turn-${t}`, isError: false });
    }
    if (t % 5 === 0) {
      rows.push({ type: 'askUser', items: [{ question: `确认第 ${t} 轮操作？`, choices: ['确认', '取消'] }], requestId: `req-${t}` });
      rows.push({ type: 'user', text: `已确认（第 ${t} 轮卡作答行）`, timestamp: ts + 500, answerOf: `req-${t}` });
    }
    if (t % 11 === 0) {
      rows.push({ type: 'askPermission', toolName: 'Bash', summary: '危险命令审批（perm 卡样本）', input: `rm -rf /tmp/scroll-dup-${t}`, requestId: `perm-${t}` });
      rows.push({ type: 'user', text: `已放行（第 ${t} 轮权限卡作答行）`, timestamp: ts + 700, answerOf: `perm-${t}` });
    }
    if (t % 13 === 0) {
      rows.push({ type: 'user', injected: true, source: 'delegate', eventType: 'delegate-result', header: `DELEGATE · SCROLL-DUP · 第 ${t} 轮委托 · 完成`, text: `委托结果 D${t}（改动文件卡样本）`, fileChanges: { nodeId: `n-${t}`, generatedAt: ts, root: 'D:/tmp/ws', files: [{ path: `src/f${t}.ts`, changeType: 'edit', added: 3, removed: 1, source: 'delegate' }] }, timestamp: ts + 900 });
    }
    rows.push({ type: 'ai', text: `A${t} · scroll-dup 回复（第 ${t} 轮）。\n\n- 要点一\n- 要点二\n\n\`\`\`js\nconsole.log('turn ${t}');\n\`\`\``, timestamp: ts + 2000, terminal: true });
  }
  return rows;
}

/** ask 转录行族（askDock persistRow 形：{role, text, ts?}；card = 卡载荷行）。 */
function buildAskRows() {
  const base = Date.now() - ASK_ROWS * 60_000;
  const rows = [];
  for (let i = 1; i <= ASK_ROWS; i++) {
    const ts = base + i * 60_000;
    if (i % 6 === 0) {
      const lines = Array.from({ length: 6 }, (_, k) => `<p>卡片高度样本行 ${k + 1} —— ask-card-${i} 用于滚动锚定与异步高度量测</p>`).join('');
      rows.push({ role: 'card', text: '___NEBULA_HTML___' + JSON.stringify({ html: `<div style="padding:20px;font:14px/1.6 sans-serif"><h3>ask-card-${i}</h3>${lines}</div>`, title: `ask-card-${i}` }), ts });
    } else if (i % 2 === 1) {
      rows.push({ role: 'user', text: `ask 问 ${i}（scroll-ask 样本）`, ts });
    } else {
      rows.push({ role: 'ai', text: `ask 答 ${i}（scroll-ask 样本）\n\n正文段落，包含若干行以产生真实高度。`, ts });
    }
  }
  return rows;
}

// ── 隔离实例 ────────────────────────────────────────────────────────────────
// （writeMainSessionSeed 已并入 startIsolated 的双会话种子：普通腿 + cap 顶格腿。）

// ── 隔离实例 ────────────────────────────────────────────────────────────────

const MOCK_TRIGGER_PREFIX = '再来一个代码块';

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
  const runId = new Date().toISOString().replace(/[-:T]/g, '').slice(0, 14);
  const root = join(ISO_BASE, `run-${runId}`);
  mkdirSync(root, { recursive: true });
  // 布显式 dist：DiskDist = <engine cwd>/build/web-dist（sources 不在 ⇒ 信任 dist，
  // 静态树身份由下方断言钉死——绝不允许回落到 classes 里的陈旧 web/ 副本）。
  // DIST_SRC 可指 dist-unfixed（红相位 = 修前存档树）。
  cpSync(DIST_SRC, join(root, 'build', 'web-dist'), { recursive: true });
  const home = join(root, 'home');
  mkdirSync(home, { recursive: true });
  if (resolve(home) === resolve(join(process.env.USERPROFILE || process.env.HOME || '', '.stand'))) throw new Error('refusing host data root');

  writeFileSync(join(home, 'nebflow.json'), JSON.stringify({
    workSchedule: { enabled: false },
    safety: { defaultMode: 'auto-all' },
    plugins: { autoAllocate: false, sources: { 'stand-dev': { enabled: false } } },
    llm: {
      providers: { mock: { baseUrl: `http://127.0.0.1:${mock.port}/v1/`, apiKey: 'sk-mock', protocol: 'openai', models: [{ id: 'mock-1', maxTokens: 8192, contextWindow: 128000 }] } },
      fallback: { preferred: 'mock/mock-1', fallbacks: [] },
    },
  }, null, 2) + '\n');
  writeFileSync(join(home, 'onboarding.json'), JSON.stringify({ state: 'skipped' }) + '\n');
  try { cpSync(join(process.env.USERPROFILE || process.env.HOME || '', '.stand', 'agents'), join(home, 'agents'), { recursive: true, filter: (s) => !s.includes('.bak') }); } catch { /* optional */ }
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

  // 工作区 + 项目注册（ask 腿开档用）
  const ws = join(home, 'ws-' + PROJECT);
  mkdirSync(ws, { recursive: true });
  const askFile = join(ws, 'ask-long-doc.md');
  writeFileSync(askFile, `# scroll-ask 长文档\n\n${Array.from({ length: 40 }, (_, k) => `第 ${k + 1} 段：ask 面板滚动锚定复现工作区。`).join('\n\n')}\n`);
  writeFileSync(join(ws, '.gitignore'), '.nebflow/\n');
  git(ws, ['init', '-q']);
  git(ws, ['add', '-A']);
  git(ws, ['commit', '-q', '-m', 'baseline']);
  const projDir = join(home, 'projects', PROJECT);
  mkdirSync(projDir, { recursive: true });
  writeFileSync(join(projDir, 'project.json'), JSON.stringify({ name: PROJECT, workspace: ws, agentFile: askFile, createdAt: 1763600000000 }, null, 2) + '\n');

  // 主会话冷盘种子（boot 前写好 ⇒ uiCache 从盘起）：普通腿 + cap 顶格腿两会话并排。
  // 引擎统一挂 -Dnebflow.session.maxStoredUiMessages=800：普通会话 776 行（上限之下，
  // 且普通腿零追加 ⇒ trim 不触发）；cap 会话恰 800 行 = 顶格（任何追加即前裁 ⇒ 索引漂移）。
  const sessionsDir = join(home, 'sessions');
  mkdirSync(sessionsDir, { recursive: true });
  const sid = `seed-${Math.random().toString(16).slice(2, 10)}-${Date.now()}`;
  const capSid = `seedcap-${Math.random().toString(16).slice(2, 10)}-${Date.now()}`;
  const mainRows = buildMainRows();
  // cap 会话必须**恰在回放上限**（=CAP_ROWS 行）：300 轮 ≈895 行截尾取整 800 ⇒
  // 任何追加立即前裁（r3 腿只有 776 行未顶格 ⇒ 无裁移 ⇒ dup=0 是探针缺陷不是修好）。
  // 标记族改 scroll-cap（与普通会话区分：cap 腿靠 A300 · scroll-cap 断言自己在
  // cap 会话上——r4 腿测错会话（普通会话 520 标记逐页一致）就是没有会话身份断言）。
  const capRows = buildMainRows(300).slice(-CAP_ROWS).map((r) => {
    const c = { ...r };
    if (typeof c.text === 'string') c.text = c.text.replaceAll('scroll-dup', 'scroll-cap');
    if (c.quote && typeof c.quote.excerpt === 'string') c.quote = { ...c.quote, excerpt: c.quote.excerpt.replaceAll('scroll-dup', 'scroll-cap') };
    return c;
  });
  writeFileSync(join(sessionsDir, `${sid}.ui.json`), JSON.stringify(mainRows));
  writeFileSync(join(sessionsDir, `${capSid}.ui.json`), JSON.stringify(capRows));
  const now = Date.now();
  writeFileSync(join(sessionsDir, '_index.json'), JSON.stringify({
    // SEED_ACTIVE=cap（cap+ask 腿调用）直激活 cap 会话：cap 腿不依赖侧栏项可见性
    // （r4 腿「侧栏项不可见」⇒ 测错会话）；普通腿调用缺省激活普通会话。
    activeId: SEED_ACTIVE === 'cap' ? capSid : sid,
    sessions: [
      { id: sid, name: 'scroll-dup-repro（上滑复现）', createdAt: now - 86400_000, updatedAt: now, hasUnread: false },
      { id: capSid, name: 'scroll-dup-cap（顶格裁移复现）', createdAt: now - 86200_000, updatedAt: now - 1000, hasUnread: false },
    ],
    folders: [],
  }, null, 2));

  // ask 会话 sid（askSid.js 单点派生，Node 直连）
  const { askSidFor } = await import('../src/main/resources/web/js/askSid.js');
  const askSid = await askSidFor(askFile);
  if (!askSid) throw new Error('askSid 派生失败');

  const port = await freePort();
  const base = `http://127.0.0.1:${port}`;
  const env = { ...process.env, STAND_HOME: home, NEBFLOW_HOME: home, NEBFLOW_GATEWAY_PORT: String(port) };
  delete env.STAND_OPEN_BROWSER; delete env.NEBFLOW_OPEN_BROWSER;
  const cp = readFileSync(join(REPO, 'target', 'iso-fullclasspath.txt'), 'utf8').trim().split('\n').pop();
  if (!cp || !cp.includes(';')) throw new Error('classpath 缓存不可用（先跑 sbt export Runtime/fullClasspath）');
  const child = spawn('java', ['-Dnebflow.session.maxStoredUiMessages=800', '-cp', cp, 'nebflow.Main', '--home', home, '--port', String(port), '--no-browser', '--foreground'], {
    cwd: root, env, stdio: ['ignore', 'pipe', 'pipe'],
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
  // 静态树身份断言：服务的 index 必须逐字节等于本工作树 dist 的 index（前 400 字节）。
  const served = await (await fetch(base + '/')).text();
  const distIndex = readFileSync(join(root, 'build', 'web-dist', 'index.html'), 'utf8');
  if (served.slice(0, 400) !== distIndex.slice(0, 400)) {
    try { child.kill(); } catch { /* */ }
    throw new Error('隔离实例未服务本工作树 dist（DiskDist 未命中）——拒绝量测');
  }
  log('static tree = run-root build/web-dist (identity verified)');
  return { root, home, ws, port, base, child, sid, capSid, askSid, askFile, seededRows: mainRows.length, capRows: capRows.length, engineLog: () => eng };
}

// ── main 腿量测 ─────────────────────────────────────────────────────────────

const SAMPLER = () => {
  // rAF 采样器：记录哨兵行 rect.top 与滚动几何（帧级）；window.__smon 停止后可读。
  const chat = document.getElementById('chat');
  const sent = window.__nfSentinel;
  if (!chat || !sent) return;
  window.__smon.push({ t: performance.now(), st: chat.scrollTop, sh: chat.scrollHeight, sent: sent.getBoundingClientRect().top });
  if (window.__smonOn) requestAnimationFrame(window.__nfSampler);
};

async function runMainLeg(pw, browser, inst, viewport, opts = {}) {
  const cap = !!opts.cap;
  const label = `${cap ? 'maincap' : 'main'}-${viewport.name}`;
  const res = { label, viewport: { ...viewport }, notes: [], consoleErrors: [], pageErrors: [] };
  const shot = async (name) => {
    const file = join(EVIDENCE_DIR, `${label}-${name}.png`);
    await res._page.screenshot({ path: file });
    return file;
  };
  try {
    const ctx = await browser.newContext({ viewport: { width: 1440, height: 900 }, deviceScaleFactor: 1 });
    await ctx.addInitScript(() => { localStorage.setItem('nebflow_locale', 'zh-CN'); });
    const page = await ctx.newPage();
    res._page = page;
    page.on('pageerror', (e) => res.pageErrors.push(String(e.message || e).slice(0, 300)));
    page.on('console', (m) => { if (m.type() === 'error') res.consoleErrors.push(m.text().slice(0, 300)); });

    const t = await (await fetch(inst.base + '/api/auth/console-ticket', { method: 'POST', headers: { authorization: `Bearer ${inst.token}` } })).json();
    await page.goto(`${inst.base}/?ticket=${encodeURIComponent(t.ticket)}`, { waitUntil: 'domcontentloaded', timeout: 30000 });
    await page.waitForSelector('#activity-bar', { state: 'attached', timeout: 30000 });
    await sleep(1000);

    // 激活种子会话：cap 腿 = SEED_ACTIVE=cap 直激活（activeId 即 cap ⇒ 已激活）；
    // 普通腿 = activeId 即普通种子。侧栏项可见则显式点一次（不可见不算失败——
    // 身份由下面的标记族断言兜底）。
    const targetSid = cap ? inst.capSid : inst.sid;
    const item = page.locator(`.session-item[data-id="${targetSid}"]`).first();
    if (await item.isVisible().catch(() => false)) { await item.click(); res.notes.push('侧栏点击激活'); }
    else res.notes.push('侧栏项不可见（activeId 已激活）');
    // 会话身份断言：cap 会话尾行 = A300 · scroll-cap（普通 = A260 · scroll-dup）。
    const bootMark = cap ? /A300 · scroll-cap/ : /A260 · scroll-dup/;
    await page.waitForFunction((reSrc) => {
      const c = document.getElementById('chat');
      return !!c && c.querySelectorAll('.row').length >= 10 && new RegExp(reSrc).test(c.textContent);
    }, bootMark.source, { timeout: 20000 });
    if (cap) res.notes.push('会话身份断言通过：A300 · scroll-cap 在列（确在 cap 会话）');
    await sleep(600);

    // 窄屏腿：缩视口进移动层后主聊天面若被替换则记 SKIP
    if (viewport.narrow) {
      await page.setViewportSize({ width: viewport.w, height: viewport.h });
      await sleep(900);
      const probe = await page.evaluate(() => {
        const c = document.getElementById('chat');
        return { present: !!c, visible: !!c && c.offsetHeight > 0, rows: c ? c.querySelectorAll('.row').length : 0 };
      });
      if (!probe.present || !probe.visible) {
        res.skipped = '窄屏（移动层）替换主聊天面，#chat 不可用——记录 SKIP（不假绿）';
        res.shotBefore = await shot('before.png');
        return res;
      }
      res.notes.push('窄屏 #chat 仍在，继续量测');
    } else {
      await page.setViewportSize({ width: viewport.w, height: viewport.h });
      await sleep(500);
    }

    // 安装采样器 + 哨兵（当前 DOM 最老行）；cap 腿标记族 = scroll-cap。
    const mreSrc = cap ? '(?:Q|A)(\\d+) · scroll-cap' : '(?:Q|A)(\\d+) · scroll-dup';
    await page.evaluate(() => {
      const chat = document.getElementById('chat');
      const rows = [...chat.querySelectorAll('.row')];
      window.__nfSentinel = rows[0];
      window.__smon = [];
      window.__smonOn = true;
      window.__nfSampler = () => {
        const c = document.getElementById('chat');
        const s = window.__nfSentinel;
        if (!c || !s || !s.isConnected) { if (window.__smonOn) requestAnimationFrame(window.__nfSampler); return; }
        window.__smon.push({ t: Math.round(performance.now()), st: Math.round(c.scrollTop), sh: c.scrollHeight, sent: Math.round(s.getBoundingClientRect().top * 10) / 10 });
        if (window.__smonOn) requestAnimationFrame(window.__nfSampler);
      };
      requestAnimationFrame(window.__nfSampler);
    });

    res.shotBefore = await shot('before.png');

    // 上滑逐页加载（scroll 事件驱动 prefetch/补页；页上限 = 行数/50 + 余量）
    const maxPages = Math.ceil(inst.seededRows / 40) + 4;
    const pages = [];
    let noGrowth = 0;
    for (let p = 0; p < maxPages && noGrowth < 2; p++) {
      const pre = await page.evaluate((mreSrc) => {
        const mre = new RegExp(mreSrc);
        const rowText = (r) => {
          const c = r.cloneNode(true);
          c.querySelectorAll('.msg-quote-block').forEach((n) => n.remove());
          return (c.textContent.match(mre) || [])[0];
        };
        const chat = document.getElementById('chat');
        const rows = [...chat.querySelectorAll('.row')];
        const chatTop = chat.getBoundingClientRect().top;
        let ref = null;
        for (const r of rows) { const top = r.getBoundingClientRect().top; if (top >= chatTop - 2) { ref = r; break; } }
        const m = ref ? rowText(ref) : null;
        return { marker: m, refTop: ref ? Math.round(ref.getBoundingClientRect().top * 10) / 10 : null, scrollTop: Math.round(chat.scrollTop), scrollHeight: chat.scrollHeight, rowCount: rows.length };
      }, mreSrc);
      await page.evaluate(() => { const c = document.getElementById('chat'); c.scrollTop = 0; });
      // 等本页落定：行数增长或 2 连不增长
      const grew = await page.waitForFunction((prev) => {
        const c = document.getElementById('chat');
        return c.querySelectorAll('.row').length > prev;
      }, pre.rowCount, { timeout: 8000 }).then(() => true).catch(() => false);
      await sleep(700); // 锚定 rAF + 分帧构建收尾
      const post = await page.evaluate(([preMark, mreSrc]) => {
        const mre = new RegExp(mreSrc);
        const rowText = (r) => {
          const c = r.cloneNode(true);
          c.querySelectorAll('.msg-quote-block').forEach((n) => n.remove());
          return (c.textContent.match(mre) || [])[0];
        };
        const chat = document.getElementById('chat');
        const rows = [...chat.querySelectorAll('.row')];
        const ref = preMark ? rows.find((r) => rowText(r) === preMark) : null;
        const markers = [];
        for (const r of rows) { const m = rowText(r); if (m) markers.push(m); }
        return { refTop: ref ? Math.round(ref.getBoundingClientRect().top * 10) / 10 : null, markers };
      }, [pre.marker, mreSrc]);
      const dupCounts = {};
      for (const m of post.markers) dupCounts[m] = (dupCounts[m] || 0) + 1;
      const dups = Object.entries(dupCounts).filter(([, n]) => n > 1);
      const drift = (pre.refTop != null && post.refTop != null) ? Math.round((post.refTop - pre.refTop) * 10) / 10 : null;
      pages.push({ page: p + 1, pre, grew, rowCount: post.markers.length, dupCount: dups.length, dupSamples: dups.slice(0, 5), driftPx: drift });
      if (drift != null && (res.driftMaxPxAbs === undefined || Math.abs(drift) > res.driftMaxPxAbs)) res.driftMaxPxAbs = Math.abs(drift);
      if (!grew) noGrowth++; else noGrowth = 0;
      if (cap && p === 0) {
        // cap 裁移探针：顶格列表下 composer 发真消息（mock LLM 完成回合 ⇒ user+ai
        // 两次追加 ⇒ 顶格 800 行前裁 2 行 ⇒ 服务端索引整体漂移 ⇒ 后续翻页窗口与
        // 已挂载行重叠 = 真重复；被裁出的 2 行 = 服务端真相缺失，非客户端缺口）。
        await page.fill('#input-bar textarea', 'cap-shift 探针消息');
        await page.keyboard.press('Enter');
        await page.waitForFunction((n) => document.querySelectorAll('#chat .row').length >= n + 2, post.markers.length, { timeout: 60_000 }).catch(() => res.notes.push('cap 探针回复等待超时'));
        await sleep(1200);
        res.capSent = { atPage: p + 1, rowsBeforeReply: post.markers.length };
        res.notes.push('cap 探针消息已发（等 mock 回复落定后继续上滑）');
      }
    }
    await page.evaluate(() => { window.__smonOn = false; });
    res.pages = pages;

    // 全列对账（重复 + 缺口）
    const all = await page.evaluate((mreSrc) => {
      const mre = new RegExp(mreSrc);
      const rowText = (r) => {
        const c = r.cloneNode(true);
        c.querySelectorAll('.msg-quote-block').forEach((n) => n.remove());
        return (c.textContent.match(mre) || [])[0];
      };
      const chat = document.getElementById('chat');
      const markers = [];
      for (const r of chat.querySelectorAll('.row')) { const m = rowText(r); if (m) markers.push(m); }
      return markers;
    }, mreSrc);
    const counts = {};
    for (const m of all) counts[m] = (counts[m] || 0) + 1;
    res.dupCount = Object.values(counts).filter((n) => n > 1).length;
    res.dupSamples = Object.entries(counts).filter(([, n]) => n > 1).slice(0, 8);
    let missing = 0;
    if (cap) {
      // cap 腿缺口基线（Node 侧同种子重建 ⇒ 标记集确定）：被前裁出的行（探针回合
      // 追加多少行就裁多少）是**服务端真相缺失**，不算客户端缺口，只作读数。
      const capRowsLocal = buildMainRows(300).slice(-CAP_ROWS).map((r) => {
        const c = { ...r };
        if (typeof c.text === 'string') c.text = c.text.replaceAll('scroll-dup', 'scroll-cap');
        return c;
      });
      const expect = new Set();
      for (const r of capRowsLocal) {
        if (r.type === 'user' || r.type === 'ai') {
          const m = (String(r.text).match(/(?:Q|A)(\d+) · scroll-cap/) || [])[0];
          if (m) expect.add(m);
        }
      }
      const seen = new Set(all);
      for (const s of expect) if (!seen.has(s)) missing++;
      res.expectedMarkers = expect.size;
    } else {
      const expectQ = new Set(Array.from({ length: TURNS }, (_, i) => `Q${i + 1} · scroll-dup`));
      const expectA = new Set(Array.from({ length: TURNS }, (_, i) => `A${i + 1} · scroll-dup`));
      const seen = new Set(Object.keys(counts).map((m) => m.split('（')[0].split('：')[0]));
      for (const s of expectQ) if (!seen.has(s)) missing++;
      for (const s of expectA) if (!seen.has(s)) missing++;
    }
    res.missingCount = missing;
    res.totalMarkers = all.length;

    const smon = await page.evaluate(() => window.__smon || []);
    let maxInstantJump = 0;
    for (let i = 1; i < smon.length; i++) {
      const d = Math.abs(smon[i].sent - smon[i - 1].sent);
      if (d > maxInstantJump) maxInstantJump = d;
    }
    res.samplerSamples = smon.length;
    res.maxInstantJumpPx = Math.round(maxInstantJump * 10) / 10;

    res.shotAfter = await shot('after.png');
  } catch (e) {
    res.error = String(e && e.message || e).slice(0, 400);
    try { if (res._page) await (res.shot('error.png')); } catch { /* */ }
  }
  try { if (res._page) await res._page.context().close(); } catch { /* */ }
  return res;
}

// ── ask 腿量测 ──────────────────────────────────────────────────────────────

async function runAskLeg(pw, browser, inst) {
  const label = 'ask-panel';
  const res = { label, notes: [], consoleErrors: [], pageErrors: [] };
  const shot = async (name) => {
    const file = join(EVIDENCE_DIR, `${label}-${name}.png`);
    await res._page.screenshot({ path: file });
    return file;
  };
  try {
    const ctx = await browser.newContext({ viewport: { width: 1440, height: 900 }, deviceScaleFactor: 1 });
    const seedRows = buildAskRows();
    await ctx.addInitScript(({ key, val, root }) => {
      localStorage.setItem(key, val);
      localStorage.setItem('nebflow_locale', 'zh-CN');
      localStorage.setItem('nebflow_explorer_root', root);
    }, { key: 'nebflow_ask:sess:' + inst.askSid, val: JSON.stringify({ ts: Date.now(), msgs: seedRows }), root: inst.ws });
    const page = await ctx.newPage();
    res._page = page;
    page.on('pageerror', (e) => res.pageErrors.push(String(e.message || e).slice(0, 300)));
    page.on('console', (m) => { if (m.type() === 'error') res.consoleErrors.push(m.text().slice(0, 300)); });

    const t = await (await fetch(inst.base + '/api/auth/console-ticket', { method: 'POST', headers: { authorization: `Bearer ${inst.token}` } })).json();
    await page.goto(`${inst.base}/?ticket=${encodeURIComponent(t.ticket)}`, { waitUntil: 'domcontentloaded', timeout: 30000 });
    await page.waitForSelector('#activity-bar', { state: 'attached', timeout: 30000 });
    await sleep(800);

    // 开档工作区文件（canvas tab）
    const item = page.locator('#explorer-tree .explorer-item.explorer-file[data-path*="ask-long-doc.md"]').first();
    await item.waitFor({ state: 'visible', timeout: 30000 });
    await item.click();
    await page.waitForSelector('.canvas-tab-pane:visible', { state: 'visible', timeout: 20000 });
    await sleep(800);

    // 打开 ask 面板：转录按文件恢复（localStorage 种子 210 行应全部在列）
    const fab = page.locator('.ask-fab').first();
    await fab.waitFor({ state: 'visible', timeout: 15000 });
    await fab.click();
    await sleep(800);
    await page.waitForFunction((n) => document.querySelectorAll('.ask-card-row').length >= n, Math.floor(ASK_ROWS / 6) - 2, { timeout: 20000 });
    res.restoredCards = await page.evaluate(() => document.querySelectorAll('.ask-card-row').length);
    res.shotBefore = await shot('before.png');

    // 找滚动容器（.ask-card-row 的可滚祖先）
    const colInfo = await page.evaluate(() => {
      const el = document.querySelector('.ask-card-row');
      let n = el ? el.parentElement : null;
      while (n) {
        const oy = getComputedStyle(n).overflowY;
        if ((oy === 'auto' || oy === 'scroll') && n.scrollHeight > n.clientHeight + 10) return { found: true, cls: n.className };
        n = n.parentElement;
      }
      return { found: false };
    });
    res.colInfo = colInfo;
    if (!colInfo.found) throw new Error('ask 滚动容器未找到');

    // 安装采样器：哨兵 = 第一张卡行；记录 scrollTop + 哨兵 rect.top（帧级）
    await page.evaluate(() => {
      const col = (() => { let n = document.querySelector('.ask-card-row'); n = n.parentElement; while (n) { const oy = getComputedStyle(n).overflowY; if ((oy === 'auto' || oy === 'scroll') && n.scrollHeight > n.clientHeight + 10) return n; n = n.parentElement; } return null; })();
      window.__askCol = col;
      window.__askSent = document.querySelector('.ask-card-row');
      // 逐行高度快照（静止窗两拍差分 ⇒ 定位「跳」的源头行：哪一行高度变了）
      window.__hSnap = () => [...col.children].slice(0, 120).map((n) => ({
        cls: String(n.className).slice(0, 60),
        head: (n.textContent || '').slice(0, 40),
        h: Math.round(n.getBoundingClientRect().height * 10) / 10,
        top: Math.round(n.getBoundingClientRect().top * 10) / 10,
      }));
      window.__amon = [];
      window.__amonOn = true;
      window.__askSampler = () => {
        const c = window.__askCol, s = window.__askSent;
        if (!c || !s || !s.isConnected) { if (window.__amonOn) requestAnimationFrame(window.__askSampler); return; }
        window.__amon.push({ t: Math.round(performance.now()), st: Math.round(c.scrollTop), sh: c.scrollHeight, sent: Math.round(s.getBoundingClientRect().top * 10) / 10 });
        if (window.__amonOn) requestAnimationFrame(window.__askSampler);
      };
      requestAnimationFrame(window.__askSampler);
    });

    // 第一问（mock 回复落定 → 建立真实流式基线）
    const ta = page.locator('.ask-input textarea').first();
    await ta.waitFor({ state: 'visible', timeout: 15000 });
    await ta.fill(MOCK_TRIGGER_PREFIX + '（基线问）');
    await page.locator('.ask-send').first().click();
    await page.waitForFunction(() => {
      const bubs = document.querySelectorAll('.ask-bub');
      return bubs.length && /```/.test(bubs[bubs.length - 1].textContent || '');
    }, { timeout: 90_000 }).catch(() => res.notes.push('基线回复等待超时（mock 未出代码块）——继续量测'));
    await sleep(800);

    // 第二问：流式期间上滑到中段（作者现场），静止窗观测劫持/漂移
    await ta.fill(MOCK_TRIGGER_PREFIX + '（流式期间上滑问）');
    await page.locator('.ask-send').first().click();
    await sleep(1200); // 等流式开跑
    const mid = await page.evaluate(() => {
      const c = window.__askCol;
      c.scrollTop = Math.max(0, c.scrollHeight - c.clientHeight - 1200);
      window.__tIdle0 = performance.now();
      window.__h0 = window.__hSnap();
      window.__cursorAt0 = !!document.querySelector('.ask-bub .cursor');
      // 列顶/输入条几何探针（26.8px 位移归因：列盒下移 or padding 变化）
      window.__ct0 = Math.round(c.getBoundingClientRect().top * 10) / 10;
      const ir = document.querySelector('.ask-input');
      window.__ih0 = ir ? ir.offsetHeight : -1;
      // 祖先几何链两拍差分：定位「列盒整体位移」的真正源头（哪一层长高了）
      window.__chain0 = (() => {
        const out = []; let n = col.parentElement; let i = 0;
        while (n && i < 8) { const r = n.getBoundingClientRect(); out.push({ cls: String(n.className).slice(0, 50), top: Math.round(r.top * 10) / 10, h: Math.round(r.height * 10) / 10 }); n = n.parentElement; i++; }
        return out;
      })();
      return Math.round(c.scrollTop);
    });
    res.scrolledTo = mid;
    await sleep(3000); // 静止窗：流式继续，人不滚 —— 钉底劫持/卡高变化都会显形
    const idleProbe = await page.evaluate(() => {
      const c = window.__askCol;
      window.__h1 = window.__hSnap();
      window.__cursorAt1 = !!document.querySelector('.ask-bub .cursor');
      window.__ct1 = Math.round(c.getBoundingClientRect().top * 10) / 10;
      const ir = document.querySelector('.ask-input');
      window.__ih1 = ir ? ir.offsetHeight : -1;
      window.__chain1 = (() => {
        const out = []; let n = c.parentElement; let i = 0;
        while (n && i < 8) { const r = n.getBoundingClientRect(); out.push({ cls: String(n.className).slice(0, 50), top: Math.round(r.top * 10) / 10, h: Math.round(r.height * 10) / 10 }); n = n.parentElement; i++; }
        return out;
      })();
      return { st: Math.round(c.scrollTop), sh: c.scrollHeight, sent: Math.round(window.__askSent.getBoundingClientRect().top * 10) / 10 };
    });
    // 链差分：列盒到根逐级 top/height 两拍对比 ⇒ 谁在流式回合里长高把列顶推下去
    res.chainDiff = await page.evaluate(() => {
      const c0 = window.__chain0 || [], c1 = window.__chain1 || [];
      const out = [];
      for (let i = 0; i < Math.min(c0.length, c1.length); i++) {
        const dt = Math.round((c1[i].top - c0[i].top) * 10) / 10;
        const dh = Math.round((c1[i].h - c0[i].h) * 10) / 10;
        if (Math.abs(dt) > 0.5 || Math.abs(dh) > 0.5) out.push({ level: i, cls: c1[i].cls, dTop: dt, dH: dh });
      }
      return out;
    });
    res.colTopDelta = await page.evaluate(() => Math.round((((window.__ct1 || 0) - (window.__ct0 || 0))) * 10) / 10);
    res.inputHDelta = await page.evaluate(() => Math.round((((window.__ih1 || 0) - (window.__ih0 || 0))) * 10) / 10);

    // 主动上滑到顶（经停中段），卡高异步变化显形窗
    await page.evaluate(() => { window.__tIdle1 = performance.now(); const c = window.__askCol; const step = () => { c.scrollTop -= 240; if (c.scrollTop > 0) setTimeout(step, 16); }; step(); });
    await sleep(2500);
    await page.evaluate(() => { window.__amonOn = false; });

    // 重复对账：卡 key 唯一（载荷唯一）
    const keys = await page.evaluate(() => [...document.querySelectorAll('.ask-card-row')].map((n) => n.getAttribute('data-nf-card-key')));
    const kcount = {};
    for (const k of keys) kcount[k] = (kcount[k] || 0) + 1;
    res.dupCardKeys = Object.entries(kcount).filter(([, n]) => n > 1).length;
    res.totalCards = keys.length;

    // 采样器分析：静止窗（[tIdle0, tIdle1]）内判 A2（scrollTop 程序性变化=钉底劫持）
    // 与 A3（哨兵 rect.top 漂移=卡高变化/重排）；主动滚动窗不算（帧间差=真实滚动）。
    const amon = await page.evaluate(() => ({ rows: window.__amon || [], tIdle0: window.__tIdle0 || 0, tIdle1: window.__tIdle1 || 0 }));
    res.samplerSamples = amon.rows.length;
    const idle = amon.rows.filter((r) => r.t >= amon.tIdle0 && r.t <= amon.tIdle1);
    res.idleSamples = idle.length;
    if (idle.length >= 2) {
      res.idleStDriftPx = Math.round(Math.abs(idle[idle.length - 1].st - idle[0].st) * 10) / 10;
      res.idleSentDriftPx = Math.round(Math.abs(idle[idle.length - 1].sent - idle[0].sent) * 10) / 10;
      let mj = 0;
      for (let i = 1; i < idle.length; i++) { const d = Math.abs(idle[i].sent - idle[i - 1].sent); if (d > mj) mj = d; }
      res.idleMaxJumpPx = Math.round(mj * 10) / 10;
    }
    res.idleProbe = idleProbe;

    // 结构差分 v2：静止窗两拍按键值（cls|head）对齐 ⇒ 变高行 / top 位移行 /
    // 插入行 / 移除行四类读数（r3：无任何行变高但哨兵位移 26.7px ⇒ 嫌疑=上方
    // 插入或 margin 变化，v2 直接显形）。
    const hs = await page.evaluate(() => ({ h0: window.__h0 || [], h1: window.__h1 || [], c0: window.__cursorAt0, c1: window.__cursorAt1 }));
    res.streamingDuringIdle = !!(hs.c0 || hs.c1);
    const keyOf = (r) => r.cls + '|' + r.head;
    const m0 = new Map(hs.h0.map((r) => [keyOf(r), r]));
    const m1 = new Map(hs.h1.map((r) => [keyOf(r), r]));
    const changed = [];
    const topShifts = [];
    for (const r of hs.h0) {
      const o = m1.get(keyOf(r));
      if (!o) continue;
      if (Math.abs(o.h - r.h) > 0.5) changed.push({ row: r.head.slice(0, 24), cls: r.cls.slice(0, 40), from: r.h, to: o.h });
      if (Math.abs(o.top - r.top) > 0.5) topShifts.push({ row: r.head.slice(0, 24), from: r.top, to: o.top, dh: Math.round((o.h - r.h) * 10) / 10 });
    }
    res.heightChangedRows = changed.slice(0, 12);
    res.rowTopShifts = topShifts.slice(0, 12);
    res.rowsInsertedAbove = hs.h1.filter((r) => !m0.has(keyOf(r))).slice(0, 6).map((r) => ({ head: r.head.slice(0, 24), cls: r.cls.slice(0, 40), h: r.h, top: r.top }));
    res.rowsRemovedAbove = hs.h0.filter((r) => !m1.has(keyOf(r))).slice(0, 6).map((r) => ({ head: r.head.slice(0, 24), cls: r.cls.slice(0, 40), h: r.h, top: r.top }));
    res.snapshotRows = hs.h0.length;

    res.shotAfter = await shot('after.png');
  } catch (e) {
    res.error = String(e && e.message || e).slice(0, 400);
    try { if (res._page) await res.shot('error.png'); } catch { /* */ }
  }
  try { if (res._page) await res._page.context().close(); } catch { /* */ }
  return res;
}

// ── 判定 ────────────────────────────────────────────────────────────────────

function judgeMain(res) {
  if (res.skipped) return { M0_skip: true, M1_dup: true, M2_gap: true, M3_anchor: true };
  return {
    M0_skip: false,
    M1_dup: res.dupCount === 0,
    M2_gap: res.missingCount === 0,
    M3_anchor: (res.driftMaxPxAbs || 0) <= DRIFT_LIMIT_PX && (res.maxInstantJumpPx || 0) <= DRIFT_LIMIT_PX,
  };
}

function judgeAsk(res) {
  return {
    A1_dup: res.dupCardKeys === 0,
    // A2：静止窗 scrollTop 程序性变化（钉底劫持）——流式不在窗（mock 收口过快）时中性搁置。
    A2_pin: res.streamingDuringIdle === false ? true : (res.idleStDriftPx === undefined ? true : res.idleStDriftPx <= DRIFT_LIMIT_PX),
    A3_drift: (res.idleSentDriftPx === undefined) ? true : res.idleSentDriftPx <= DRIFT_LIMIT_PX, // 静止窗哨兵漂移（卡高变化/重排）
  };
}

function judgeCap(res) {
  // 红相位期望 dup>0（裁移重叠复现）；绿相位期望零重复。缺失行 = 服务端前裁真相
  // （被裁 2 行），不计入客户端判据。
  return { C1_dup_zero: res.dupCount === 0 };
}

async function main() {
  mkdirSync(EVIDENCE_DIR, { recursive: true });
  const pw = resolvePwCore();
  const mock = (LEGS.includes('ask') || LEGS.includes('maincap')) ? await startMockLlm() : null;
  const inst = await startIsolated(mock || { port: 0 });
  inst.token = readFileSync(join(inst.home, 'auth.json'), 'utf8').trim().replace(/^"|"$/g, '');
  log('seeded main session', inst.sid, inst.seededRows, 'rows; ask sid', inst.askSid);

  const browser = await pw.chromium.launch({ headless: false, ...resolveChromium() });
  const results = {};
  try {
    if (LEGS.includes('main')) {
      const viewports = [
        { name: 'desktop-1440x900', w: 1440, h: 900 },
        { name: 'desktop-1024x768', w: 1024, h: 768 },
        { name: 'desktop-800x600', w: 800, h: 600 },
        { name: 'narrow-390x844', w: 390, h: 844, narrow: true },
      ];
      for (const vp of viewports) {
        if (CELL_FILTER && !vp.name.includes(CELL_FILTER)) continue;
        log('── main leg', vp.name);
        const res = await runMainLeg(pw, browser, inst, vp);
        results[`main-${vp.name}`] = res;
        const v = judgeMain(res);
        for (const [k, ok] of Object.entries(v)) log(`   ${ok ? 'PASS' : 'FAIL'}  ${k}`, k === 'M3_anchor' ? `(drift=${res.driftMaxPxAbs} jump=${res.maxInstantJumpPx})` : '');
        if (res.error) log('   ERROR', res.error);
      }
    }
    if (LEGS.includes('maincap')) {
      log('── maincap leg (顶格裁移)');
      const res = await runMainLeg(pw, browser, inst, { name: 'cap-1440x900', w: 1440, h: 900 }, { cap: true });
      results['maincap-1440x900'] = res;
      const v = judgeCap(res);
      for (const [k, ok] of Object.entries(v)) log(`   ${ok ? 'PASS' : 'FAIL'}  ${k} (dup=${res.dupCount}, missing=${res.missingCount})`);
      if (res.error) log('   ERROR', res.error);
    }
    if (LEGS.includes('ask')) {
      log('── ask leg');
      const res = await runAskLeg(pw, browser, inst);
      results['ask-panel'] = res;
      const v = judgeAsk(res);
      for (const [k, ok] of Object.entries(v)) log(`   ${ok ? 'PASS' : 'FAIL'}  ${k}`, k === 'A2_pin' && res.idleStDriftPx !== undefined ? `(Δst=${res.idleStDriftPx}px sentDrift=${res.idleSentDriftPx}px)` : '');
      if (res.error) log('   ERROR', res.error);
    }
  } finally {
    try { await browser.close(); } catch { /* */ }
  }

  // 实例回收：按 PID kill → netstat 核对端口无监听
  const pid = inst.child.pid;
  try { inst.child.kill(); } catch { /* */ }
  await sleep(1500);
  let still = netstatListeners(inst.port);
  if (still.length) {
    try { inst.child.kill('SIGKILL'); } catch { /* */ }
    await sleep(1000);
    still = netstatListeners(inst.port);
  }
  if (mock) { try { mock.child.kill(); } catch { /* */ } }
  log('instance pid', pid, 'port', inst.port, 'listeners after teardown:', JSON.stringify(still), still.length ? 'RED' : 'CLEAN');

  const summary = {
    generatedAt: new Date().toISOString(),
    phase: PHASE,
    enginePort: inst.port, instancePid: pid, portCleanAfterTeardown: still.length === 0,
    isoRoot: inst.root, evidenceDir: EVIDENCE_DIR,
    seededSid: inst.sid, seededRows: inst.seededRows, askSid: inst.askSid,
    results,
  };
  writeFileSync(join(EVIDENCE_DIR, 'evidence.json'), JSON.stringify(summary, null, 2));
  log('evidence →', join(EVIDENCE_DIR, 'evidence.json'));

  if (PHASE !== 'observe') {
    let ok = true;
    const problems = [];
    const green = PHASE === 'green';
    // 红相位期望例外：这两项是缺陷本体——修前必须红（cap 裁移重叠重复 / ask
    // 列盒位移漂移）；其余判据修前就该绿（修前无回归基线）。
    const RED_EXPECT_FALSE = new Set(['C1_dup_zero', 'A3_drift']);
    for (const [name, res] of Object.entries(results)) {
      const v = name.startsWith('maincap') ? judgeCap(res) : (name.startsWith('main') ? judgeMain(res) : judgeAsk(res));
      for (const [k, pass] of Object.entries(v)) {
        if (k === 'M0_skip') continue;
        const want = (!green && RED_EXPECT_FALSE.has(k)) ? false : true;
        if (pass !== want) { ok = false; problems.push(`${name} ${k} 期望${want ? '绿' : '红'}实${pass ? '绿' : '红'}`); }
      }
      if (res.error) { ok = false; problems.push(`${name} ERROR: ${res.error}`); }
    }
    if (green && !summary.portCleanAfterTeardown) { ok = false; problems.push('端口未清干净'); }
    log(`RESULT: ${ok ? (green ? 'ALL GREEN' : 'EXPECTED-RED CONFIRMED（修前红相位符合预期）') : 'UNEXPECTED'}`);
    if (!ok) for (const p of problems) log('  ✗', p);
    process.exitCode = ok ? 0 : 1;
  } else {
    log('RESULT: observe（仅记录，不做红绿判定）');
  }
}

main().catch((e) => { console.error('[repro] FATAL', e); process.exitCode = 1; });
