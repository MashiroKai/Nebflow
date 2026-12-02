// bg-panel-lifecycle-2s.spec.mjs — 后台子智能体面板终态 2 秒自动移除（假计时器 + 边界验证）。
//
// 验收面（L = lifecycle-2s）：
//   L1 完成行（done）：第 1 秒在，第 2.5 秒自动移除，行数与头部计数同步，无历史折叠态。
//   L2 主动取消行（cancelled）：第 1 秒在，第 2.5 秒自动移除，计数同步。
//   L3 异常行（frozen / failed / pending-recovery）：推进 10 秒仍留面板；手动清除才走；
//      运行中行清除需确认（取消确认则行留），非运行态直接清除；单行隔离。
//   L4 边界：面板关闭时行结束（1s 内打开可见，2.5s 自动移除；全程关闭到期不复活）。
//   L5 边界：引擎重启台账恢复出的终态行（completed / cancelled）不堆回面板。
//   L6 边界：被取消子任务过期后不再拖住已完成父行。
//   L7 边界：重渲染按 sessionId 独立定位计时器不错删、不重置；prefers-reduced-motion 下无动画也移除。
//   L8 右侧圆钮契约：无文字、带 aria-label、固定槽位尺寸一致、无假暂停按钮。
//
// Run: PLAYWRIGHT_BROWSERS_PATH=... npx playwright test tests/bg-panel-lifecycle-2s.spec.mjs --workers=1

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
const ROOT_SID = 'bg2s-root-session';
const HEAD_SID = 'delegate-bg2s-head';
const LIST = '#bg-dropdown .bg-section-agents .bg-dropdown-list';
const ROWS = LIST + ' .bg-task-row';

let sentFrames = [];

function rootStart(sessionId, over = {}) {
  return {
    type: 'agentStart', sessionId: ROOT_SID, rootSessionId: ROOT_SID,
    agentId: sessionId, nodeSessionId: sessionId,
    name: sessionId, taskDescription: '', ...over,
  };
}

function agentDoneFrame(sessionId, over = {}) {
  return {
    type: 'agentDone', sessionId: ROOT_SID, rootSessionId: ROOT_SID,
    agentId: sessionId, nodeSessionId: sessionId,
    ...over,
  };
}

async function bootApp(page, { installClock = true } = {}) {
  sentFrames = [];
  if (installClock) await page.clock.install({ time: Date.now() });
  await page.addInitScript(() => {
    localStorage.setItem('nebflow_token', 'e2e-token');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('stand_sw', '0');
    localStorage.removeItem('bg_history_hidden_v1');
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
      else if (m.type === 'getActiveAgents') ws.send(JSON.stringify({ type: 'activeAgents', agents: [] }));
    });
  });
  await page.goto('http://localhost:1/');
  await page.waitForFunction(async (rootSid) => {
    const s = (await import('/js/state.js')).default;
    return s.activeSessionId === rootSid && s.ws && s.ws.readyState === 1;
  }, ROOT_SID, { timeout: 15000 });
  await page.waitForTimeout(450);
}

function inject(page, obj) {
  return page.evaluate(async (o) => {
    const s = (await import('/js/state.js')).default;
    s.ws.onmessage({ data: JSON.stringify(o) });
  }, obj);
}

async function pauseClock(page) {
  const now = await page.evaluate(() => Date.now());
  await page.clock.pauseAt(now + 50);
  return now + 50;
}

function setFixture(page, fx) {
  return page.evaluate(async (fixture) => {
    const stub = await import('/js/delegateChainStub.js');
    stub.__setFixture(fixture);
    const bg = await import('/js/main/bgAgents.js');
    bg.refreshAllBgAgentIndicators({ keepDropdownOpen: true });
  }, fx);
}

async function openPanel(page) {
  await page.waitForSelector('#bgagent-indicator:not(.hidden)', { timeout: 8000 });
  await page.click('#bgagent-indicator');
  await page.waitForSelector('#bg-dropdown:not(.hidden)', { timeout: 8000 });
}

function dumpRows(page) {
  return page.locator(ROWS).evaluateAll((els) => els.map((el) => ({
    sid: el.getAttribute('data-child-session') || el.getAttribute('data-node-session-id') || el.getAttribute('data-bg-key') || '',
    html: el.outerHTML,
    buttons: [...el.querySelectorAll('.bg-row-actions .bg-row-btn')].map((b) => {
      const r = b.getBoundingClientRect();
      return {
        ic: b.getAttribute('data-nf-ic') || '',
        clear: b.getAttribute('data-bg-row-clear') || '',
        restore: b.getAttribute('data-bg-restore') || '',
        stop: b.getAttribute('data-bg-row-stop') || '',
        text: (b.textContent || '').trim(),
        aria: b.getAttribute('aria-label') || '',
        w: Math.round(r.width),
        h: Math.round(r.height),
      };
    }),
  })));
}

async function rowTotal(page) {
  return Number(await page.locator(LIST).getAttribute('data-bg-row-total'));
}

test('L1 完成行（done）：假计时器第 1s 在、第 2.5s 自动移除，计数同步，无历史折叠态', async ({ page }) => {
  await bootApp(page);
  await pauseClock(page);

  const SID = 'subagent-done-1';
  await inject(page, rootStart(SID, { name: '完成探索', taskDescription: '扫描代码' }));
  await openPanel(page);
  await expect(page.locator(ROWS)).toHaveCount(1);
  await expect(page.locator('#bgagent-indicator .bgagent-count')).toHaveText('1');

  await inject(page, agentDoneFrame(SID));
  // 1s 时仍在列表，但运行计数已降为 0
  await page.clock.runFor(1000);
  await expect(page.locator(`.bg-task-row[data-node-session-id="${SID}"]`)).toHaveCount(1);
  expect(await rowTotal(page)).toBe(1);
  await expect(page.locator('#bgagent-indicator .bgagent-count')).toHaveText('0');

  // 2.5s 时自动移除，徽标隐藏，无历史折叠态
  await page.clock.runFor(1500);
  await expect(page.locator(`.bg-task-row[data-node-session-id="${SID}"]`)).toHaveCount(0);
  await expect(page.locator('#bgagent-indicator.hidden')).toHaveCount(1);
  expect(await page.locator('[data-bg-history-fold], [data-bg-history-toggle], [data-bg-history-clear]').count()).toBe(0);
});

test('L2 主动取消行（cancelled）：假计时器第 1s 在、第 2.5s 自动移除', async ({ page }) => {
  await bootApp(page);
  await pauseClock(page);
  const T0 = Date.now();

  await setFixture(page, {
    rows: [{
      taskNo: '91', delegateId: HEAD_SID, title: '主委派', name: '主委派',
      executor: 'nebflow', status: 'running', external: false, project: '',
      createdAt: T0, orchestrationMode: 'subagent-star', mode: 'delegate',
      archivedAt: null, mergeQueue: null, mergeQueuePos: null,
    }],
    children: {
      [HEAD_SID]: [
        { taskId: 'child-cancel-1', parentSessionId: HEAD_SID, agentName: 'worker', description: '待取消子任务', status: 'running', source: 'subagent', spawnedAt: T0, retryCount: 0 },
      ],
    },
  });
  await inject(page, rootStart(HEAD_SID, { name: '主委派' }));
  await openPanel(page);
  await expect(page.locator('.bg-task-row[data-child-session="child-cancel-1"]')).toHaveCount(1);

  // 子任务转为 cancelled
  await setFixture(page, {
    rows: [{
      taskNo: '91', delegateId: HEAD_SID, title: '主委派', name: '主委派',
      executor: 'nebflow', status: 'running', external: false, project: '',
      createdAt: T0, orchestrationMode: 'subagent-star', mode: 'delegate',
      archivedAt: null, mergeQueue: null, mergeQueuePos: null,
    }],
    children: {
      [HEAD_SID]: [
        { taskId: 'child-cancel-1', parentSessionId: HEAD_SID, agentName: 'worker', description: '待取消子任务', status: 'cancelled', source: 'subagent', spawnedAt: T0, endedAt: T0 + 500, retryCount: 0 },
      ],
    },
  });

  // 1s 时仍在
  await page.clock.runFor(1000);
  await expect(page.locator('.bg-task-row[data-child-session="child-cancel-1"]')).toHaveCount(1);

  // 2.5s 时自动移除，只剩运行中的父行
  await page.clock.runFor(1500);
  await expect(page.locator('.bg-task-row[data-child-session="child-cancel-1"]')).toHaveCount(0);
  await expect(page.locator(`.bg-task-row[data-node-session-id="${HEAD_SID}"]`)).toHaveCount(1);
  expect(await rowTotal(page)).toBe(1);
});

test('L3 异常行（frozen/failed/interrupted）10s 留面板、手动清除才走，且按钮满足固定槽位圆钮契约', async ({ page }) => {
  await bootApp(page);
  await pauseClock(page);
  const T0 = Date.now();

  await setFixture(page, {
    rows: [{
      taskNo: '92', delegateId: HEAD_SID, title: '异常保留批', name: '异常保留批',
      executor: 'nebflow', status: 'running', external: false, project: '',
      createdAt: T0, orchestrationMode: 'subagent-star', mode: 'delegate',
      archivedAt: null, mergeQueue: null, mergeQueuePos: null,
    }],
    children: {
      [HEAD_SID]: [
        { taskId: 'err-failed', parentSessionId: HEAD_SID, agentName: 'failAgent', description: '失败行', status: 'failed', source: 'subagent', spawnedAt: T0, retryCount: 0 },
        { taskId: 'err-frozen', parentSessionId: HEAD_SID, agentName: 'frozenAgent', description: '冻结行', status: 'frozen', freezeReason: 'needs_human', source: 'subagent', spawnedAt: T0, retryCount: 0 },
        { taskId: 'err-interrupted', parentSessionId: HEAD_SID, agentName: 'resumeAgent', description: '中断行', status: 'interrupted', source: 'subagent', spawnedAt: T0, retryCount: 0 },
      ],
    },
  });
  await inject(page, rootStart(HEAD_SID, { name: '异常保留批' }));
  await openPanel(page);

  // 推进 10 秒：全部保留（先同步一次渲染以固定当前 uptime，再做逐字节隔离比对）
  await page.clock.runFor(10000);
  await page.evaluate(() => import('/js/main/bgAgents.js').then((m) => m.refreshAllBgAgentIndicators({ keepDropdownOpen: true })));
  const rows = await dumpRows(page);
  expect(rows.map((r) => r.sid)).toEqual(['delegate-bg2s-head', 'err-failed', 'err-frozen', 'err-interrupted']);

  // 按钮契约：无文字、有 aria-label、无假暂停按钮、圆钮尺寸一致
  for (const r of rows) {
    for (const b of r.buttons) {
      expect(b.text).toBe('');
      expect(b.aria.length).toBeGreaterThan(0);
      expect(b.ic).not.toBe('pause');
      expect(b.w).toBeGreaterThan(0);
      expect(b.w).toBe(b.h);
    }
  }

  // 单行隔离：手动清除 err-frozen，其余行 DOM 逐字节不变
  const beforeFrozen = rows.find((r) => r.sid === 'err-frozen');
  expect(beforeFrozen).toBeTruthy();
  const others = rows.filter((r) => r.sid !== 'err-frozen');
  await page.locator('[data-bg-row-clear="err-frozen"]').click();
  await page.clock.runFor(50);
  const after = await dumpRows(page);
  expect(after.map((r) => r.sid)).not.toContain('err-frozen');
  for (const o of others) {
    const match = after.find((r) => r.sid === o.sid);
    expect(match).toBeTruthy();
    expect(match.html).toBe(o.html);
  }
  expect(sentFrames.filter((f) => f.type === 'cancelAgent')).toEqual([]);

  // 运行中行点清除：先弹确认窗，取消确认则行留面板、零 cancelAgent 帧
  await page.locator(`[data-bg-row-clear="${HEAD_SID}"]`).click();
  await page.keyboard.press('Escape');
  await page.clock.runFor(50);
  expect((await dumpRows(page)).map((r) => r.sid)).toContain(HEAD_SID);
  expect(sentFrames.filter((f) => f.type === 'cancelAgent')).toEqual([]);
});

test('L4 边界：面板关闭时行结束，1s 内打开可见、2.5s 自动移除；全程关闭到期不复活', async ({ page }) => {
  await bootApp(page);
  await pauseClock(page);

  const SID1 = 'subagent-closed-1';
  const SID2 = 'subagent-closed-2';
  // 面板全程关闭
  await inject(page, rootStart(SID1, { name: '关面板任务1' }));
  await inject(page, rootStart(SID2, { name: '关面板任务2' }));
  await expect(page.locator('#bg-dropdown.hidden')).toHaveCount(1);

  // SID1 在面板关闭时结束
  await inject(page, agentDoneFrame(SID1));
  await page.clock.runFor(1000);
  // 1s 时打开面板，仍可看到 SID1（与运行中的 SID2）
  await openPanel(page);
  await expect(page.locator(`.bg-task-row[data-node-session-id="${SID1}"]`)).toHaveCount(1);
  await expect(page.locator(`.bg-task-row[data-node-session-id="${SID2}"]`)).toHaveCount(1);
  // 再过 1.5s（总计 2.5s），SID1 自动移除
  await page.clock.runFor(1500);
  await expect(page.locator(`.bg-task-row[data-node-session-id="${SID1}"]`)).toHaveCount(0);

  // 关闭面板，让 SID2 在关闭期间结束并走完 2.5s
  await page.click('#bgagent-indicator');
  await expect(page.locator('#bg-dropdown.hidden')).toHaveCount(1);
  await inject(page, agentDoneFrame(SID2));
  await page.clock.runFor(2500);
  // 徽标应已隐藏且面板不复活
  await expect(page.locator('#bgagent-indicator.hidden')).toHaveCount(1);
});

test('L5 边界：引擎重启台账恢复出的终态行（completed/cancelled）不堆回面板', async ({ page }) => {
  await bootApp(page);
  const T0 = Date.now();
  await setFixture(page, {
    rows: [{
      taskNo: '93', delegateId: HEAD_SID, title: '重启恢复批', name: '重启恢复批',
      executor: 'nebflow', status: 'running', external: false, project: '',
      createdAt: T0, orchestrationMode: 'subagent-star', mode: 'delegate',
      archivedAt: null, mergeQueue: null, mergeQueuePos: null,
    }],
    children: {
      [HEAD_SID]: [
        { taskId: 'restored-done', parentSessionId: HEAD_SID, agentName: 'doneW', description: '已完', status: 'completed', source: 'subagent', spawnedAt: T0, endedAt: T0 + 50, retryCount: 0 },
        { taskId: 'restored-cancel', parentSessionId: HEAD_SID, agentName: 'cancelW', description: '已取消', status: 'cancelled', source: 'subagent', spawnedAt: T0, endedAt: T0 + 60, retryCount: 0 },
        { taskId: 'restored-fail', parentSessionId: HEAD_SID, agentName: 'failW', description: '异常保留', status: 'failed', source: 'subagent', spawnedAt: T0, endedAt: T0 + 70, retryCount: 0 },
      ],
    },
  });
  await page.evaluate(({ sid, head }) => import('/js/state.js').then((m) => {
    m.default.sessionBgAgents[sid] = {
      [head]: { name: '重启恢复批', kind: 'Delegate', sessionId: head, status: 'Processing', startedAt: 0, parentSessionId: sid },
    };
    m.default.updateBgAgentIndicator();
  }), { sid: ROOT_SID, head: HEAD_SID });
  await openPanel(page);
  const sids = (await dumpRows(page)).map((r) => r.sid);
  expect(sids).not.toContain('restored-done');
  expect(sids).not.toContain('restored-cancel');
  expect(sids).toContain('restored-fail');
});

test('L6 边界：被取消子任务过期后不拖住已完成父行', async ({ page }) => {
  await bootApp(page);
  await pauseClock(page);
  const T0 = Date.now();

  await setFixture(page, {
    rows: [{
      taskNo: '94', delegateId: HEAD_SID, title: '父子联动', name: '父子联动',
      executor: 'nebflow', status: 'running', external: false, project: '',
      createdAt: T0, orchestrationMode: 'subagent-star', mode: 'delegate',
      archivedAt: null, mergeQueue: null, mergeQueuePos: null,
    }],
    children: {
      [HEAD_SID]: [
        { taskId: 'child-c1', parentSessionId: HEAD_SID, agentName: 'sub1', description: '子任务', status: 'running', source: 'subagent', spawnedAt: T0, retryCount: 0 },
      ],
    },
  });
  await inject(page, rootStart(HEAD_SID, { name: '父子联动' }));
  await openPanel(page);

  // 父行先完成，子任务同时被取消
  await inject(page, agentDoneFrame(HEAD_SID));
  await setFixture(page, {
    rows: [{
      taskNo: '94', delegateId: HEAD_SID, title: '父子联动', name: '父子联动',
      executor: 'nebflow', status: 'completed', external: false, project: '',
      createdAt: T0, endedAt: T0 + 100, orchestrationMode: 'subagent-star', mode: 'delegate',
      archivedAt: null, mergeQueue: null, mergeQueuePos: null,
    }],
    children: {
      [HEAD_SID]: [
        { taskId: 'child-c1', parentSessionId: HEAD_SID, agentName: 'sub1', description: '子任务', status: 'cancelled', source: 'subagent', spawnedAt: T0, endedAt: T0 + 100, retryCount: 0 },
      ],
    },
  });

  // 1s 时已完成父行仍在（终态组头默认收起，展开后可见被取消子任务仍在 2s 宽限期内）
  await page.clock.runFor(1000);
  await expect(page.locator(`.bg-task-row[data-node-session-id="${HEAD_SID}"]`)).toHaveCount(1);
  await page.click(`[data-bg-caret="${HEAD_SID}"]`);
  await expect(page.locator('.bg-task-row[data-child-session="child-c1"]')).toHaveCount(1);

  // 2.5s 时子任务过期，已完成父行不再被拖住，一并移除
  await page.clock.runFor(1500);
  await expect(page.locator(ROWS)).toHaveCount(0);
  await expect(page.locator('#bgagent-indicator.hidden')).toHaveCount(1);
});

test('L7 边界：重渲染按 sessionId 独立定位计时器不错删、不重置；prefers-reduced-motion 下无动画也移除', async ({ page }) => {
  await page.emulateMedia({ reducedMotion: 'reduce' });
  await bootApp(page);
  await pauseClock(page);

  const A = 'subagent-iso-a';
  const B = 'subagent-iso-b';
  await inject(page, rootStart(A, { name: '任务A' }));
  await inject(page, rootStart(B, { name: '任务B' }));
  await openPanel(page);

  // t=0: A 完成
  await inject(page, agentDoneFrame(A));
  // t=1000ms: B 完成（触发重渲染，但不得重置 A 的 2s 计时器）
  await page.clock.runFor(1000);
  await inject(page, agentDoneFrame(B));
  await expect(page.locator(`.bg-task-row[data-node-session-id="${A}"]`)).toHaveCount(1);
  await expect(page.locator(`.bg-task-row[data-node-session-id="${B}"]`)).toHaveCount(1);

  // t=2200ms: A 已到期移除，B 仍在（还剩 800ms）
  await page.clock.runFor(1200);
  await expect(page.locator(`.bg-task-row[data-node-session-id="${A}"]`)).toHaveCount(0);
  await expect(page.locator(`.bg-task-row[data-node-session-id="${B}"]`)).toHaveCount(1);

  // t=3200ms: B 到期移除
  await page.clock.runFor(1000);
  await expect(page.locator(`.bg-task-row[data-node-session-id="${B}"]`)).toHaveCount(0);
});
