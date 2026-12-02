// bg-panel-row-actions.spec.mjs — 后台子智能体面板「逐行删除／恢复圆钮」闸（行级清理与恢复批）。
//
// 依据（作者 2026-11-26 17:09 网页控制台，逐字）：「不用历史折叠态，按我们之前定的，
// 完成了的，就正常消失，不正常的和进行中的就留在面板，然后在各条目右边用圆形按钮来
// 删除或者恢复。」
//
// 断言面（R = row actions；每条都是机械读数，不做「看起来像」判断）：
//   R1 运行中行：右侧删除圆钮存在、`textContent.trim()` 为空、aria-label 非空；点击 ⇒
//      收到 WS `cancelAgent` 帧（sessionId = 该行），该行从列表消失，另一行 DOM 逐字节不变。
//   R2 正常完成发布：completed 行**不在**列表（自动消失），`data-bg-row-total` 与头部
//      计数同步（只剩运行中/不正常的行）。
//   R3 异常行：failed / cancelled 行各有删除圆钮（无文字 + aria-label）；点 cancelled 行
//      ⇒ 只有它消失。
//   R4 interrupted 行：恢复＋删除两枚圆钮都在、都无文字；点恢复 ⇒ POST
//      /api/delegates/restore 且 body.taskId = 该行（既有恢复路径）。
//   R5 单行隔离（删除）：三行异常 + 一行运行中，点第 2 行 ⇒ 只有第 2 行消失，
//      其余行 outerHTML 逐字节相同，data-bg-row-total 只减一，头部计数不变。
//   R6 单行隔离（恢复）：点第 2 行恢复 ⇒ 其余行 outerHTML 逐字节相同、行数不变、
//      恢复按钮所在行仍在本帧（恢复请求不返回新状态）。
//   R7 视觉（390 视口）：圆钮 = 圆、尺寸统一、行内垂直居中、零文字；行与面板无横向溢出。
//
// 数据面 = WS 帧直种 + delegateChainStub 夹具（rows/children），零后端、零 sbt。
// Run: npx playwright test tests/bg-panel-row-actions.spec.mjs --workers=1

import { test, expect } from '@playwright/test';
import { readFileSync } from 'node:fs';
import { join, dirname, extname, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const WEB = join(dirname(fileURLToPath(import.meta.url)), '..', 'src', 'main', 'resources', 'web');
const MIME = {
  '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css',
  '.svg': 'image/svg+xml', '.png': 'image/png', '.ico': 'image/x-icon',
  '.json': 'application/json', '.woff2': 'font/woff2', '.woff': 'font/woff',
  '.ttf': 'font/ttf',
};
const ROOT_SID = 'bgra-root-session';
const HEAD_SID = 'delegate-bgra-head';
const T0 = Date.now();

const LIST = '#bg-dropdown .bg-section-agents .bg-dropdown-list';
const ROWS = LIST + ' .bg-task-row';

/** 本用例收到的 WS 帧（node 侧记录；routeWebSocket 处理器跑在 node 上下文）。 */
let sentFrames = [];
/** 本用例打到的 restore 请求体（node 侧记录）。 */
let restoreCalls = [];

function rootStart(sessionId, over = {}) {
  return {
    type: 'agentStart', sessionId: ROOT_SID, rootSessionId: ROOT_SID,
    agentId: sessionId, nodeSessionId: sessionId,
    name: sessionId, taskDescription: '', ...over,
  };
}

async function bootApp(page) {
  sentFrames = [];
  restoreCalls = [];
  await page.addInitScript(() => {
    localStorage.setItem('nebflow_token', 'e2e-token');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('stand_sw', '0');
    localStorage.removeItem('bg_history_hidden_v1'); // 逐行隐藏的存储键（同一套机制）
  });
  await page.route('**/*', (route) => {
    const url = new URL(route.request().url());
    let p = decodeURIComponent(url.pathname);
    if (p === '/') p = '/index.html';
    if (p.startsWith('/api/') || p.startsWith('/agents/')) {
      return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
    }
    const file = normalize(join(WEB, p));
    if (!file.startsWith(WEB)) return route.fulfill({ status: 403, body: 'forbidden' });
    try {
      return route.fulfill({ status: 200, contentType: MIME[extname(file)] || 'application/octet-stream', body: readFileSync(file) });
    } catch {
      return route.fulfill({ status: 404, body: 'nf' });
    }
  });
  // 恢复请求记录（后注册优先 —— 压过上面的通配 route）。
  await page.route('**/api/delegates/restore', (route) => {
    let body = null;
    try { body = JSON.parse(route.request().postData() || '{}'); } catch { body = null; }
    restoreCalls.push(body);
    return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ ok: true }) });
  });
  await page.routeWebSocket(/\/ws/, (ws) => {
    const sendConfig = () => ws.send(JSON.stringify({ type: 'configData', config: '{}', configured: true, onboarding: 'done' }));
    const sendSessions = () => ws.send(JSON.stringify({
      type: 'sessionList', sessions: [{ id: ROOT_SID, name: 'root', agentName: 'Nebula' }], folders: [], activeId: ROOT_SID,
    }));
    sendConfig();
    sendSessions();
    ws.onMessage((raw) => {
      let m; try { m = JSON.parse(raw); } catch { return; }
      sentFrames.push(m);
      if (m.type === 'getConfig') sendConfig();
      else if (m.type === 'getSessions' || m.type === 'listSessions') sendSessions();
      else if (m.type === 'getHistory') ws.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0 }));
    });
  });
  await page.goto('http://localhost:1/');
  await page.waitForFunction(async (rootSid) => {
    const s = (await import('/js/state.js')).default;
    return s.activeSessionId === rootSid && s.ws && s.ws.readyState === 1;
  }, ROOT_SID, { timeout: 15000 });
  await page.waitForTimeout(300);
}

function inject(page, obj) {
  return page.evaluate(async (o) => {
    const s = (await import('/js/state.js')).default;
    s.ws.onmessage({ data: JSON.stringify(o) });
  }, obj);
}

function setFixture(page, fx) {
  return page.evaluate((fixture) => import('/js/delegateChainStub.js').then((m) => m.__setFixture(fixture)), fx);
}

async function openPanel(page) {
  await page.waitForSelector('#bgagent-indicator:not(.hidden)', { timeout: 8000 });
  await page.click('#bgagent-indicator');
  await page.waitForSelector('#bg-dropdown:not(.hidden)', { timeout: 8000 });
  await page.waitForTimeout(200);
}

/** 组头（运行中）+ 五条 store 子行：failed ×2 / cancelled / pending-recovery / completed。 */
function storeFixture() {
  return {
    rows: [{
      taskNo: '81', delegateId: HEAD_SID, title: '行级清理与恢复批', name: '行级批',
      executor: 'nebflow', status: 'running', external: false, project: '',
      createdAt: T0, orchestrationMode: 'subagent-star', mode: 'delegate',
      archivedAt: null, mergeQueue: null, mergeQueuePos: null,
    }],
    children: {
      [HEAD_SID]: [
        { taskId: 'store-fail-1', parentSessionId: HEAD_SID, agentName: 'stand', description: '失败甲', status: 'failed', source: 'subagent', spawnedAt: T0, retryCount: 0 },
        { taskId: 'store-fail-2', parentSessionId: HEAD_SID, agentName: 'stand', description: '失败乙', status: 'failed', source: 'subagent', spawnedAt: T0, retryCount: 0 },
        { taskId: 'store-cancel-1', parentSessionId: HEAD_SID, agentName: 'stand', description: '取消丙', status: 'cancelled', source: 'subagent', spawnedAt: T0, retryCount: 0 },
        { taskId: 'store-resume-1', parentSessionId: HEAD_SID, agentName: 'stand', description: '中断丁', status: 'pending-recovery', source: 'subagent', spawnedAt: T0, retryCount: 0 },
        { taskId: 'store-done-1', parentSessionId: HEAD_SID, agentName: 'stand', description: '完成戊', status: 'completed', source: 'subagent', spawnedAt: T0, completedAt: T0, retryCount: 0 },
      ],
    },
  };
}

const HEAD_INFO = {
  name: '行级批', kind: 'Delegate', sessionId: HEAD_SID, status: 'Processing',
  startedAt: 0, parentSessionId: ROOT_SID,
};

async function seedStorePanel(page) {
  await setFixture(page, storeFixture());
  await page.evaluate(({ sid, head }) => import('/js/state.js').then((m) => {
    m.default.sessionBgAgents[sid] = { [head.sessionId]: head };
    m.default.updateBgAgentIndicator();
  }), { sid: ROOT_SID, head: HEAD_INFO });
}

/** 行 dump（隔离断言读口）：会话锚 + 该行所有圆钮的 aria/文字 + outerHTML。 */
function dumpRows(page) {
  return page.evaluate((sel) => {
    const list = document.querySelector(sel);
    if (!list) return [];
    return [...list.children].filter((el) => el.classList.contains('bg-task-row')).map((el) => ({
      sid: el.getAttribute('data-node-session-id') || el.getAttribute('data-child-session') || '',
      html: el.outerHTML,
      buttons: [...el.querySelectorAll('.bg-row-btn')].map((b) => ({
        text: (b.textContent || '').trim(),
        aria: b.getAttribute('aria-label') || '',
        title: b.getAttribute('title') || '',
        clear: b.getAttribute('data-bg-row-clear') || '',
        restore: b.getAttribute('data-bg-restore') || '',
        stop: b.getAttribute('data-bg-row-stop') || '',
      })),
    }));
  }, LIST);
}

const rowTotal = (page) => page.evaluate((sel) => {
  const list = document.querySelector(sel);
  return list ? Number(list.getAttribute('data-bg-row-total') || '0') : -1;
}, LIST);

const headerText = (page) => page.evaluate(() => (document.querySelector('#bgagent-dropdown .bg-dropdown-header') || {}).textContent || '');

function watchErrors(page) {
  const errors = [];
  page.on('pageerror', (e) => errors.push('pageerror: ' + e.message));
  page.on('console', (m) => { if (m.type() === 'error') errors.push('console: ' + m.text()); });
  return errors;
}

// ── R1：运行中行 —— 圆钮存在且点得动（删除 = 请求停止 + 移出面板）─────────────
// 人工取消确认批（作者令 2026-11-28）口径修订：点圆钮**先出确认弹窗**（那一击
// 本身零帧），确认后才发 cancelAgent 并移行。R1 的原有判据（无文字圆钮 / aria /
// 只移除该行 / 另一行逐字节不变）逐条保留，只在中间补一次显式确认。
// 首击零帧 + Esc 零帧 + 目标绑定由 tests/agent-cancel-confirm.spec.mjs C6 专门钉。
test('R1 运行中行：无文字删除圆钮可点，确认后发 cancelAgent 且只移除该行', async ({ page }) => {
  const errors = watchErrors(page);
  await bootApp(page);
  await inject(page, rootStart('live-run-a', { status: 'Processing', name: '在跑甲' }));
  await inject(page, rootStart('live-run-b', { status: 'Processing', name: '在跑乙' }));
  await openPanel(page);
  const before = await dumpRows(page);
  expect(before).toHaveLength(2);
  for (const row of before) {
    const del = row.buttons.find((b) => b.clear);
    expect(del, '每行都该有删除圆钮').toBeTruthy();
    expect(del.text, '圆钮无文字').toBe('');
    expect(del.aria.length, 'aria-label 必填').toBeGreaterThan(0);
    expect(del.title.length, 'title 必填').toBeGreaterThan(0);
    expect(del.stop, '运行中行删除 = 请求停止').toBe('1');
  }
  const targetRow = page.locator(ROWS).filter({ has: page.locator('[data-bg-row-clear="live-run-a"]') });
  await targetRow.locator('[data-bg-row-clear]').click();
  await page.waitForTimeout(200);
  // 人工取消确认批：首击只开确认窗，零帧、行未动。
  expect(sentFrames.filter((f) => f.type === 'cancelAgent'), '首击不得发帧').toHaveLength(0);
  expect(await page.locator('#delete-box').isVisible(), '必须先出确认窗').toBe(true);
  await page.click('#delete-confirm');
  await page.waitForTimeout(200);

  const cancel = sentFrames.filter((f) => f.type === 'cancelAgent');
  expect(cancel.map((f) => f.sessionId)).toEqual(['live-run-a']);
  const after = await dumpRows(page);
  expect(after.map((r) => r.sid)).toEqual(['live-run-b']);
  expect(after[0].html).toBe(before.find((r) => r.sid === 'live-run-b').html);
  expect(await rowTotal(page)).toBe(1);
  expect(errors).toEqual([]);
});

// ── R2：正常完成与重启恢复终态行自动消失（行集与计数同源）──────────────────
test('R2 终态恢复行：completed/cancelled 恢复行不在列表，行数/头部计数与剩余行一致', async ({ page }) => {
  const errors = watchErrors(page);
  await bootApp(page);
  await seedStorePanel(page);
  await openPanel(page);
  const rows = await dumpRows(page);
  const sids = rows.map((r) => r.sid);
  expect(sids).not.toContain('store-done-1');                 // 完成恢复行不堆回
  expect(sids).not.toContain('store-cancel-1');               // 取消恢复行不堆回
  expect(sids).toEqual(expect.arrayContaining([
    'delegate-bgra-head', 'store-fail-1', 'store-fail-2', 'store-resume-1',
  ]));
  // 行集 = 组头 + 三条异常行；data-bg-row-total 与渲染行数同源。
  expect(rows).toHaveLength(4);
  expect(await rowTotal(page)).toBe(4);
  // 头部计数只数运行中（组头 1 条）；终态行的消失不影响它。
  expect(await headerText(page)).toContain('1');
  // 没有任何「历史折叠」残留结构。
  expect(await page.locator('[data-bg-history-fold]').count()).toBe(0);
  expect(await page.locator('[data-bg-history-toggle]').count()).toBe(0);
  expect(await page.locator('[data-bg-history-clear]').count()).toBe(0);
  expect(errors).toEqual([]);
});

// ── R3：异常行（failed）—— 删除圆钮只删这一条 ───────────────────────────────
test('R3 异常行：failed 都有无文字删除圆钮，点删除只移除该行', async ({ page }) => {
  const errors = watchErrors(page);
  await bootApp(page);
  await seedStorePanel(page);
  await openPanel(page);
  const before = await dumpRows(page);
  for (const sid of ['store-fail-1', 'store-fail-2']) {
    const row = before.find((r) => r.sid === sid);
    expect(row, sid + ' 应在列表').toBeTruthy();
    const del = row.buttons.find((b) => b.clear === sid);
    expect(del, sid + ' 应有删除钮').toBeTruthy();
    expect(del.text).toBe('');
    expect(del.aria.length).toBeGreaterThan(0);
    expect(del.stop, '异常行删除不请求停止').toBe('');
  }
  await page.locator('[data-bg-row-clear="store-fail-1"]').click();
  await page.waitForTimeout(200);
  const after = await dumpRows(page);
  expect(after.map((r) => r.sid)).not.toContain('store-fail-1');
  expect(after).toHaveLength(3);
  expect(await rowTotal(page)).toBe(3);
  // 无文字删除不产生任何 WS 帧。
  expect(sentFrames.filter((f) => f.type === 'cancelAgent')).toEqual([]);
  expect(errors).toEqual([]);
});

// ── R4：interrupted 行 —— 恢复＋删除两枚无文字圆钮，恢复走既有 REST 缝 ────────
test('R4 interrupted 行：恢复+删除两枚圆钮都无文字，点恢复打既有 restore 接口', async ({ page }) => {
  const errors = watchErrors(page);
  await bootApp(page);
  await seedStorePanel(page);
  await openPanel(page);
  const rows = await dumpRows(page);
  const row = rows.find((r) => r.sid === 'store-resume-1');
  expect(row).toBeTruthy();
  expect(row.buttons).toHaveLength(2);
  const restore = row.buttons.find((b) => b.restore === 'store-resume-1');
  const del = row.buttons.find((b) => b.clear === 'store-resume-1');
  expect(restore && del).toBeTruthy();
  for (const b of [restore, del]) {
    expect(b.text).toBe('');
    expect(b.aria.length).toBeGreaterThan(0);
  }
  await page.locator('[data-bg-restore="store-resume-1"]').click();
  await expect.poll(() => restoreCalls.length, { timeout: 5000 }).toBe(1);
  expect(restoreCalls[0]).toEqual({ taskId: 'store-resume-1' });
  // 恢复请求不返回新状态 ⇒ 该行仍在（等快照翻新），行数不变。
  await page.waitForTimeout(200);
  expect((await dumpRows(page)).map((r) => r.sid)).toContain('store-resume-1');
  expect(await rowTotal(page)).toBe(4);
  expect(errors).toEqual([]);
});

// ── R5：单行隔离（删除）────────────────────────────────────────────────
test('R5 单行隔离（删除）：点第 2 行只删第 2 行，其余行 DOM 逐字节不变', async ({ page }) => {
  const errors = watchErrors(page);
  await bootApp(page);
  await seedStorePanel(page);
  await openPanel(page);
  const before = await dumpRows(page);
  expect(before).toHaveLength(4);
  const target = before[1].sid;               // 第 2 行（索引 1）= 第一条 failed 子行
  const others = before.filter((r) => r.sid !== target);
  const totalBefore = await rowTotal(page);
  const headerBefore = await headerText(page);
  await page.locator(`[data-bg-row-clear="${target}"]`).click();
  await page.waitForTimeout(200);
  const after = await dumpRows(page);
  expect(after.map((r) => r.sid)).not.toContain(target);
  for (const o of others) {
    const now = after.find((r) => r.sid === o.sid);
    expect(now, o.sid + ' 必须仍在').toBeTruthy();
    expect(now.html, o.sid + ' DOM 不得变化').toBe(o.html);
  }
  expect(await rowTotal(page)).toBe(totalBefore - 1);
  expect(await headerText(page)).toBe(headerBefore); // 头部只数运行中行
  expect(errors).toEqual([]);
});

// ── R6：单行隔离（恢复）────────────────────────────────────────────────
test('R6 单行隔离（恢复）：点第 2 行恢复，其余行 DOM 逐字节不变、行数不变', async ({ page }) => {
  const errors = watchErrors(page);
  await bootApp(page);
  await seedStorePanel(page);
  await openPanel(page);
  const before = await dumpRows(page);
  const others = before.filter((r) => r.sid !== 'store-resume-1');
  // 恢复行必须已是被恢复圆钮承载的形态（两枚无文字圆钮）——否则这条隔离是在测空气。
  const resumeRow = before.find((r) => r.sid === 'store-resume-1');
  expect(resumeRow.buttons).toHaveLength(2);
  const totalBefore = await rowTotal(page);
  await page.locator('[data-bg-restore="store-resume-1"]').click();
  await expect.poll(() => restoreCalls.length, { timeout: 5000 }).toBe(1);
  await page.waitForTimeout(200);
  const after = await dumpRows(page);
  for (const o of others) {
    const now = after.find((r) => r.sid === o.sid);
    expect(now, o.sid + ' 必须仍在').toBeTruthy();
    expect(now.html, o.sid + ' DOM 不得变化').toBe(o.html);
  }
  expect(await rowTotal(page)).toBe(totalBefore);
  expect(restoreCalls[0]).toEqual({ taskId: 'store-resume-1' });
  expect(errors).toEqual([]);
});

// ── R7：视觉（390 视口）—— 圆钮形态、垂直居中、零文字、无横向溢出 ─────────────
test('R7 视觉 390：圆钮为圆、尺寸统一、行内垂直居中、无横向溢出', async ({ page }) => {
  const errors = watchErrors(page);
  await page.setViewportSize({ width: 390, height: 844 });
  await bootApp(page);
  await seedStorePanel(page);
  // 手机层：桌面顶键不可见（同 bg-merged-panel 手机用例的既有开面法）——
  // body.mobile-layer + evaluate 直驱开面，断言面仍是同一份面板行 DOM。
  await page.evaluate(() => document.body.classList.add('mobile-layer'));
  await page.evaluate(() => document.getElementById('bgagent-indicator').click());
  await expect(page.locator('#bg-dropdown')).toBeVisible();
  await page.waitForTimeout(200);
  const geom = await page.evaluate((sel) => {
    const list = document.querySelector(sel);
    const rows = [...(list ? list.children : [])].filter((el) => el.classList.contains('bg-task-row'));
    return {
      overflow: list ? list.scrollWidth - list.clientWidth : -1,
      docOverflow: document.documentElement.scrollWidth - document.documentElement.clientWidth,
      rows: rows.map((el) => {
        const rowBox = el.getBoundingClientRect();
        const btns = [...el.querySelectorAll('.bg-row-btn')];
        return {
          sid: el.getAttribute('data-node-session-id') || el.getAttribute('data-child-session') || '',
          rowWidth: rowBox.width,
          btns: btns.map((b) => {
            const box = b.getBoundingClientRect();
            const cs = getComputedStyle(b);
            return {
              text: (b.textContent || '').trim(),
              aria: b.getAttribute('aria-label') || '',
              w: box.width,
              h: box.height,
              radius: cs.borderTopLeftRadius,
              centerY: box.top + box.height / 2,
              right: box.right,
              rowTop: rowBox.top,
              rowBottom: rowBox.bottom,
              rowRight: rowBox.right,
            };
          }),
        };
      }),
    };
  }, LIST);
  expect(geom.overflow, '列表不得横向溢出').toBeLessThanOrEqual(0);
  expect(geom.docOverflow, '文档不得横向溢出').toBeLessThanOrEqual(0);
  const allBtns = geom.rows.flatMap((r) => r.btns);
  expect(allBtns.length).toBeGreaterThan(0);
  const sizes = new Set();
  for (const b of allBtns) {
    expect(b.text, '圆钮零文字').toBe('');
    expect(b.aria.length).toBeGreaterThan(0);
    expect(parseFloat(b.radius), '圆钮必须是圆（50%）').toBeGreaterThanOrEqual(Math.min(b.w, b.h) / 2 - 0.5);
    expect(b.right, '按钮必须在行右边界内').toBeLessThanOrEqual(b.rowRight + 0.5);
    const rowCenter = (b.rowTop + b.rowBottom) / 2;
    expect(Math.abs(b.centerY - rowCenter), '按钮垂直居中于行').toBeLessThan(4);
    sizes.add(`${Math.round(b.w)}x${Math.round(b.h)}`);
  }
  expect(sizes.size, '尺寸统一').toBe(1);
  expect(errors).toEqual([]);
});
