#!/usr/bin/env node
// e2e-bg-clear-sync.cjs — C 组同步钉（bg-lifecycle 批 2026-12-01 作者裁定「× 真删／一键
// 清理已完成已取消」）：C1 逐行 ×＝服务端台账剪行；C2 面板打开＝台账全量 reconcile
// （缺席行即弃）；B1 头部「清理已结束」＝批量剪终态行。
//
// 双上下文法：Playwright 两个独立 browser context（两套 localStorage）＋ 模块级共享
// 台账充当「服务端」——page.route 从磁盘服务真实前端文件（生产渲染路径），台账端点
// 直接改共享数组，跨 context 天然同步。台账剪行断言是**服务端事实**断言：老前端
// （HEAD 导出树红腿）从不调 remove-task/clear-terminal ⇒ 台账不变 ⇒ 本钉应红（反向负控）。
//
// 台账夹具五行：cancelled（× 目标）+ completed（prune 负控：面板不显示但台账在）+
// failed + running（在飞红线：清理不碰）+ pending-recovery（待恢复动作面：清理保留）。
//
// Run（worktree 根，playwright 解析走 NODE_PATH 或脚本旁 node_modules）：
//   NEBFLOW_WEB_DIR=<web 树> node scripts/e2e-bg-clear-sync.cjs
// 红腿：NEBFLOW_WEB_DIR=<HEAD 导出树> 同命令——预期 fail>0。
const { chromium } = require('playwright');
const { readFileSync } = require('node:fs');
const { join, extname, normalize, resolve } = require('node:path');

const WEB = process.env.NEBFLOW_WEB_DIR
  ? resolve(process.env.NEBFLOW_WEB_DIR)
  : join(__dirname, '..', 'src', 'main', 'resources', 'web');
const SHOT_DIR = process.env.BG_SHOT_DIR || '';
const ROOT_SID = 'e2e-bg-root';
const MIME = {
  '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.svg': 'image/svg+xml',
  '.png': 'image/png', '.ico': 'image/x-icon', '.json': 'application/json', '.woff2': 'font/woff2',
};
const results = [];
const ok = (name, cond, extra = '') => {
  results.push([name, !!cond]);
  console.log(`${cond ? 'PASS' : 'FAIL'}: ${name}${extra ? `  — ${extra}` : ''}`);
};
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const STATE = { reqs: 0, removeCalls: 0, clearCalls: 0 };
const CLEARABLE = ['completed', 'cancelled', 'failed'];

// 台账（「服务端」单点；parentSessionId = ROOT_SID；字段形与 e2e-bg-cancelled-visual 同族）。
const NOW = Date.now();
const ledger = [
  { taskId: 'w-can0001', parentSessionId: ROOT_SID, rootSessionId: ROOT_SID, agentName: 'probe-cancel',
    description: '已取消探针（C1 × 目标）', source: 'delegate', status: 'cancelled',
    spawnedAt: NOW - 7200000, completedAt: NOW - 3600000, retryCount: 0, runId: 'r1',
    executionStatus: 'cancelled', terminalReason: '作者要求改道' },
  { taskId: 'w-done0001', parentSessionId: ROOT_SID, rootSessionId: ROOT_SID, agentName: 'probe-done',
    description: '已完成探针（prune 负控）', source: 'delegate', status: 'completed',
    spawnedAt: NOW - 7200000, completedAt: NOW - 3600000, retryCount: 0, runId: 'r2',
    executionStatus: 'finished' },
  { taskId: 'w-fail0001', parentSessionId: ROOT_SID, rootSessionId: ROOT_SID, agentName: 'probe-fail',
    description: '失败探针（B1 目标）', source: 'delegate', status: 'failed',
    spawnedAt: NOW - 7200000, completedAt: NOW - 3600000, retryCount: 0, runId: 'r3',
    executionStatus: 'failed', terminalReason: 'spawn failed' },
  { taskId: 'w-run0001', parentSessionId: ROOT_SID, rootSessionId: ROOT_SID, agentName: 'probe-run',
    description: '在飞探针（红线：不碰）', source: 'delegate', status: 'running',
    spawnedAt: NOW - 600000, completedAt: null, retryCount: 0, runId: 'r4' },
  { taskId: 'w-pend0001', parentSessionId: ROOT_SID, rootSessionId: ROOT_SID, agentName: 'probe-pend',
    description: '待恢复探针（动作面：清理保留）', source: 'delegate', status: 'pending-recovery',
    spawnedAt: NOW - 7200000, completedAt: null, retryCount: 0, runId: 'r5' },
];
const ledgerIds = () => ledger.map((t) => t.taskId);

function installRoutes(p) {
  p.route('**/*', (route) => {
    const url = new URL(route.request().url());
    let pth = decodeURIComponent(url.pathname);
    if (pth === '/') pth = '/index.html';
    if (pth === `/api/subagent-tasks/${ROOT_SID}`) {
      STATE.reqs += 1;
      return route.fulfill({ status: 200, contentType: 'application/json',
        body: JSON.stringify({ rootSessionId: ROOT_SID, tasks: ledger }) });
    }
    if (pth === '/api/delegates/remove-task') {
      STATE.removeCalls += 1;
      const body = route.request().postDataJSON() || {};
      const taskId = String(body.taskId || '');
      const i = ledger.findIndex((t) => t.taskId === taskId);
      let removed = false;
      if (i >= 0) { ledger.splice(i, 1); removed = true; }
      return route.fulfill({ status: 200, contentType: 'application/json',
        body: JSON.stringify({ ok: true, taskId, removed }) });
    }
    if (pth === '/api/delegates/clear-terminal') {
      STATE.clearCalls += 1;
      const removedIds = ledger.filter((t) => CLEARABLE.includes(String(t.status))).map((t) => t.taskId);
      for (const id of removedIds) {
        const i = ledger.findIndex((t) => t.taskId === id);
        if (i >= 0) ledger.splice(i, 1);
      }
      return route.fulfill({ status: 200, contentType: 'application/json',
        body: JSON.stringify({ ok: true, removed: removedIds, count: removedIds.length }) });
    }
    if (pth.startsWith('/api/')) return route.fulfill({ status: 404, contentType: 'application/json', body: '{"error":"not found"}' });
    const file = normalize(join(WEB, pth));
    if (!file.startsWith(WEB)) return route.fulfill({ status: 403, body: 'forbidden' });
    try {
      return route.fulfill({ status: 200, contentType: MIME[extname(file)] || 'application/octet-stream', body: readFileSync(file) });
    } catch { return route.fulfill({ status: 404, body: 'not found' }); }
  });
}

/** 开一页并驱动到「面板可用」态（生产 ws.js + main.js 分发路径；D1 钉同款打桩）。 */
async function newPanelPage(browser) {
  const p = await browser.newPage({ viewport: { width: 1440, height: 900 }, colorScheme: 'light' });
  const errors = [];
  p.on('pageerror', (e) => errors.push(`pageerror: ${e.message}`));
  await p.addInitScript(() => {
    localStorage.setItem('nebflow_token', 'e2e-token');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    class MockWS {
      static CONNECTING = 0; static OPEN = 1; static CLOSING = 2; static CLOSED = 3;
      constructor(u) { this.url = u; this.readyState = MockWS.CONNECTING; window.__wsMock = this; }
      send() {} close() {} onopen = null; onmessage = null; onclose = null;
    }
    Object.defineProperty(window, 'WebSocket', { value: MockWS });
  });
  installRoutes(p);
  await p.goto('http://localhost:1/', { waitUntil: 'domcontentloaded' });
  await driveOpen(p);
  return { p, errors };
}

/** WS 开闸 + 会话帧（与 D1 钉同手法）。 */
async function driveOpen(p) {
  await p.waitForFunction(() => window.__wsMock, null, { timeout: 15000 });
  await p.evaluate(() => { window.__wsMock.readyState = 1; window.__wsMock.onopen && window.__wsMock.onopen(); });
  await p.waitForTimeout(250);
  const df = (frame) => p.evaluate((f) => window.__wsMock.onmessage({ data: JSON.stringify(f) }), frame);
  await df({ type: 'sessionList', sessionId: ROOT_SID, activeId: ROOT_SID, sessions: [{ id: ROOT_SID, name: 'Nebula', agentName: 'Nebula' }], folders: [] });
  await df({ type: 'configData', config: '{}', configured: true, onboarding: 'done' });
  await df({ type: 'historyPage', sessionId: ROOT_SID, messages: [], hasMore: false, offset: 0 });
}

async function openPanel(p) {
  return p.evaluate(async () => {
    const ind = document.getElementById('bg-indicator');
    const d = document.getElementById('bg-dropdown');
    if (ind && ind.classList.contains('hidden')) ind.classList.remove('hidden');
    for (let i = 0; i < 3 && d && d.classList.contains('hidden'); i++) {
      ind?.click();
      await new Promise((r) => setTimeout(r, 150));
    }
    return d ? !d.classList.contains('hidden') : false;
  });
}

/** 轮询行进场：面板**只开一次**（toggle 互锁——反复点指示器会把开着的面板点关；
 *  D1 钉同教训），其后每轮只补拍一帧镜像重渲（首拉落地时面板可能未开，ETag 早退
 *  无人通知）。选择器内联（evaluate 不跨 Node 闭包）。 */
async function awaitRow(p, sid, timeoutMs = 12000) {
  await openPanel(p);
  const t0 = Date.now();
  while (Date.now() - t0 < timeoutMs) {
    const found = await p.evaluate((s) => {
      window.dispatchEvent(new CustomEvent('delegate-chain-mirror-updated'));
      return !!(document.querySelector(`#bg-dropdown .bg-task-row[data-child-session="${s}"]`)
        || document.querySelector(`#bg-dropdown .bg-task-row[data-bg-key="${s}"]`));
    }, sid);
    if (found) return true;
    await sleep(500);
  }
  return false;
}

// 行读数体（注入页面的纯函数：双行锚兼容——durable 合并行 = data-bg-key，store 子行
// = data-child-session；页面有两块 #bg-dropdown，querySelector 全局扫即可命中行本体）。
function rowOf(s) {
  return document.querySelector(`#bg-dropdown .bg-task-row[data-child-session="${s}"]`)
    || document.querySelector(`#bg-dropdown .bg-task-row[data-bg-key="${s}"]`)
    || null;
}

/** 行读数（存在性 + 类名）。 */
async function readRow(p, sid) {
  const row = await p.evaluate(rowOf, sid);
  return row ? { exists: true, cls: String(row.className || '') } : { exists: false };
}

/** 一键清理钮读数（存在 + 文案）。 */
async function readClearBtn(p) {
  return p.evaluate(() => {
    const b = document.querySelector('[data-bg-clear-terminal]');
    return b ? { exists: true, label: (b.textContent || '').trim(), title: b.getAttribute('title') || '' } : { exists: false };
  });
}

(async () => {
  const browser = await chromium.launch({ headless: true });
  let hadError = false;
  try {
    // ── S 基线：A、B 两个独立上下文从同一台账看到同一面板 ──────────────────────────
    const A = await newPanelPage(browser);
    const s1can = await awaitRow(A.p, 'w-can0001');
    ok('S1-A 台账进场：cancelled 行在 A（生产渲染路径）', s1can, `apiReqs=${STATE.reqs} errs=${JSON.stringify(A.errors).slice(0, 200)}`);
    if (!s1can) hadError = true;
    const s1done = await readRow(A.p, 'w-done0001');
    ok('S2-A 负控：completed 行不进面板（prune 契约未动；台账仍有它）',
      !s1done.exists && ledgerIds().includes('w-done0001'), `row=${s1done.exists} ledger=${ledgerIds().length}`);
    const s1run = await readRow(A.p, 'w-run0001');
    const s1pend = await readRow(A.p, 'w-pend0001');
    ok('S3-A running 与 pending-recovery 行都在（在飞红线 + 待恢复动作面）', s1run.exists && s1pend.exists,
      `run=${s1run.exists} pend=${s1pend.exists}`);

    const B = await newPanelPage(browser);
    const s4b = await awaitRow(B.p, 'w-can0001');
    ok('S4-B 第二独立上下文（独立 localStorage）同样看到 cancelled 行（基线同步）', s4b);
    if (!s4b) hadError = true;

    // ── C1：A 点 ×（非运行行）→ POST remove-task → 服务端台账剪行 ─────────────────
    await A.p.evaluate(() => {
      const btn = document.querySelector('#bg-dropdown .bg-task-row[data-child-session="w-can0001"] [data-bg-row-clear]')
        || document.querySelector('[data-bg-row-clear="w-can0001"]');
      if (btn) btn.click();
    });
    await sleep(700);
    ok('C1-1 服务端端点被调（POST remove-task ×1；老前端 0 次）', STATE.removeCalls === 1, `calls=${STATE.removeCalls}`);
    ok('C1-2 台账已剪行（服务端事实，跨端收敛的唯一载体）', !ledgerIds().includes('w-can0001'), `ledger=${ledgerIds().length}`);
    const c1a = await readRow(A.p, 'w-can0001');
    ok('C1-3 A 面板行已消失', !c1a.exists);

    // ── C2：全新上下文开面板 = 台账全量 reconcile（缺席行即弃）───────────────────
    // 先等行集进场（避免时序伪绿：老前端红腿里台账未剪，cancelled 行**应在场**）。
    const B2 = await newPanelPage(browser);
    const c2fail = await awaitRow(B2.p, 'w-fail0001');
    const c2row = await readRow(B2.p, 'w-can0001');
    const c2hidden = await B2.p.evaluate(() => JSON.stringify(localStorage).includes('w-can0001'));
    ok('C2-0 前提：新上下文行集已进场（failed 在场）', c2fail);
    ok('C2-1 新上下文开面板：无被剪行（台账 reconcile，非本地隐藏——localStorage 无此键）',
      !c2row.exists && !c2hidden, `row=${c2row.exists} hiddenHit=${c2hidden}`);

    // ── B1：头部「清理已结束」→ POST clear-terminal → 两端终态行全掉 ───────────────
    let clearBtn = await readClearBtn(B2.p);
    const labelOk = clearBtn.exists && ['清理已结束', 'Clear ended'].includes(clearBtn.label);
    ok('B1-0 头部「清理已结束」按钮在场且文案正确', labelOk, JSON.stringify(clearBtn));
    if (!clearBtn.exists) hadError = true;
    if (clearBtn.exists) {
      await B2.p.evaluate(() => {
        const b = document.querySelector('[data-bg-clear-terminal]');
        if (b) b.click();
      });
      // 清理腿：POST → 本地隐藏集合兜底 + 强制台账 reconcile → 重渲（轮询等按钮退场）。
      await B2.p.waitForFunction(() => !document.querySelector('[data-bg-clear-terminal]'), null, { timeout: 15000 })
        .catch(() => {});
      await sleep(500);
    }
    clearBtn = await readClearBtn(B2.p);
    ok('B1-1 端点被调（POST clear-terminal ×1）', STATE.clearCalls === 1, `calls=${STATE.clearCalls}`);
    ok('B1-2 台账终态三档全剪、running/pending-recovery 保留（服务端事实）',
      !ledger.some((t) => CLEARABLE.includes(String(t.status)))
        && ledgerIds().includes('w-run0001') && ledgerIds().includes('w-pend0001'),
      `ledger=${JSON.stringify(ledgerIds())}`);
    const b1can = await readRow(B2.p, 'w-can0001');
    const b1fail = await readRow(B2.p, 'w-fail0001');
    const b1run = await readRow(B2.p, 'w-run0001');
    const b1pend = await readRow(B2.p, 'w-pend0001');
    ok('B1-3 清理发起端：cancelled/failed 行消失', !b1can.exists && !b1fail.exists,
      `can=${b1can.exists} fail=${b1fail.exists}`);
    ok('B1-4 清理发起端：running 与 pending-recovery 行保留（在飞红线 + 待恢复动作面）',
      b1run.exists && b1pend.exists, `run=${b1run.exists} pend=${b1pend.exists}`);
    ok('B1-5 清理后按钮退场（终态计数归零 ⇒ 显隐契约会收敛）', !clearBtn.exists);
    const C = await newPanelPage(browser);
    // 先等行集进场（避免时序伪绿：老前端红腿里台账未剪，终态行**应在场**）。
    const c1run = await awaitRow(C.p, 'w-run0001');
    const c1can = await readRow(C.p, 'w-can0001');
    const c1fail = await readRow(C.p, 'w-fail0001');
    ok('B1-6 第三个全新上下文：终态行缺席（ledger-driven，localStorage 干净）',
      !c1can.exists && !c1fail.exists && c1run, `can=${c1can.exists} fail=${c1fail.exists} run=${c1run}`);

    if (SHOT_DIR) {
      await B2.p.screenshot({ path: join(SHOT_DIR, 'page-clear-sync-after.png') });
    }
  } catch (e) {
    hadError = true;
    console.log(`FAIL: harness error — ${e.message.split('\n')[0]}`);
    results.push(['harness', false]);
  } finally {
    await browser.close();
  }
  const fails = results.filter(([, c]) => !c).length;
  console.log(`SUMMARY: total=${results.length} fail=${fails} web=${WEB} removeCalls=${STATE.removeCalls} clearCalls=${STATE.clearCalls}`);
  process.exit(fails > 0 || hadError ? 1 : 0);
})();
