// stale-row-clear.spec.mjs — 后台智能体面板「已失效（重启前会话）」行的判定与清理
// （面板残行清理批 2026-12-05 · 作者报障「有一条 delegate 一直卡在后台智能体面板，
// 我即使清理了也不好使」）。
//
// 验收面（R = stale row）：
//   R1 无终态事件 + 会话不在活会话注册表 ⇒ 行显「已失效（重启前会话）」，**不再显
//      「已冻结」**；× 不是「停止并删除」（data-bg-row-stop 缺席）——旧实现两者皆反：
//      行顶着雪花「已冻结」，× 走取消路径去等一个永远不存在的活会话。
//   R2 清理落到持久层：× → POST /api/delegates/remove-task（服务端台账剪行 + 记录退役）；
//      **重开页面后不再出现**（本 spec 的 mock = 服务端事实的替身：只有被 POST 改写的
//      行才会消失，前端本地隐藏集合在 reload 后本就清空）。
//   R3 活着的会话不受影响：在跑的行照旧显示「进行中」，× 仍是「停止并删除」。
//   R4 批量面：面板有已失效行 ⇒ 头部出「清理已失效」，一次请求清干净（POST
//      /api/delegates/clear-stale），在跑行照旧留着。
//
// Run: PLAYWRIGHT_BROWSERS_PATH=... npx playwright test tests/stale-row-clear.spec.mjs --workers=1

import { test, expect } from '@playwright/test';
import { readFileSync } from 'node:fs';
import { join, dirname, extname, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

// WEB_ROOT 覆写：本 spec 的**先红**读数（同一份用例跑旧前端码）用它指到另一棵码树；
// 缺省 = 本 spec 所在码树（绿读数）。
const WEB = normalize(process.env.WEB_ROOT || join(dirname(fileURLToPath(import.meta.url)), '..', 'src', 'main', 'resources', 'web'));
const MIME = {
  '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css',
  '.svg': 'image/svg+xml', '.png': 'image/png', '.ico': 'image/x-icon',
  '.json': 'application/json', '.woff2': 'font/woff2', '.woff': 'font/woff',
  '.ttf': 'font/ttf',
};
const ROOT_SID = 'stale-root-session';
const STALE_ID = 'delegate-stale-01';
const LIVE_ID = 'subagent-live-01';
const LIST = '#bg-dropdown .bg-section-agents .bg-dropdown-list';

/** 服务端事实替身：只有被端点改写的行才会消失（= 持久层的真实语义）。 */
function serverState() {
  return {
    tasks: [
      {
        // 作者报障那一行的形态：无终态、status 停在重启前的 'frozen'、会话已不在。
        taskId: STALE_ID, parentSessionId: ROOT_SID, agentName: 'nebflow',
        description: '实施批 · hostprotect-impl：宿主保护第一期——堆上限可在设置里调',
        status: 'frozen', executionStatus: 'frozen', retryCount: 0,
        spawnedAt: Date.now() - 84 * 3600 * 1000, source: 'delegate', stale: true,
      },
      {
        taskId: LIVE_ID, parentSessionId: ROOT_SID, agentName: 'worker',
        description: '在跑的子智能体', status: 'running', executionStatus: 'running',
        retryCount: 0, spawnedAt: Date.now() - 60_000, source: 'subagent',
      },
    ],
  };
}

async function boot(page, state, posted) {
  await page.addInitScript(() => {
    localStorage.setItem('nebflow_token', 'e2e-token');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('stand_sw', '0');
    localStorage.removeItem('bg_history_hidden_v1');
  });
  await page.route('**/*', async (route) => {
    const req = route.request();
    const url = new URL(req.url());
    let p = decodeURIComponent(url.pathname);
    if (p === '/api/subagent-tasks/' + ROOT_SID) {
      return route.fulfill({
        status: 200,
        contentType: 'application/json',
        headers: { ETag: `"${JSON.stringify(state.tasks).length}-${state.tasks.map((t) => t.taskId).join('.')}"` },
        body: JSON.stringify({ rootSessionId: ROOT_SID, tasks: state.tasks }),
      });
    }
    if (p === '/api/delegates/remove-task' && req.method() === 'POST') {
      const body = JSON.parse(req.postData() || '{}');
      posted.push({ endpoint: 'remove-task', body });
      const before = state.tasks.length;
      state.tasks = state.tasks.filter((t) => t.taskId !== body.taskId);
      return route.fulfill({
        status: 200, contentType: 'application/json',
        body: JSON.stringify({ ok: true, taskId: body.taskId, removed: state.tasks.length < before, retired: true }),
      });
    }
    if (p === '/api/delegates/clear-stale' && req.method() === 'POST') {
      posted.push({ endpoint: 'clear-stale', body: {} });
      const cleared = state.tasks.filter((t) => t.stale === true).map((t) => t.taskId);
      state.tasks = state.tasks.filter((t) => t.stale !== true);
      return route.fulfill({
        status: 200, contentType: 'application/json',
        body: JSON.stringify({ ok: true, cleared, count: cleared.length }),
      });
    }
    if (p.startsWith('/api/') || p.startsWith('/agents/')) {
      return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
    }
    if (p === '/') p = '/index.html';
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
  await pullRows(page);
  await page.evaluate(() => import('/js/main/bgAgents.js').then((m) => m.refreshAllBgAgentIndicators({ keepDropdownOpen: true })));
}

/** 拉一次台账镜像（等价于面板的 5s 一拍）+ 重渲。 */
async function pullRows(page) {
  await page.evaluate(async () => {
    const provider = await import('/js/delegateChainProvider.js');
    await provider.refreshScopedTasks();
    const bg = await import('/js/main/bgAgents.js');
    bg.refreshAllBgAgentIndicators({ keepDropdownOpen: true });
  });
}

async function openPanel(page) {
  await page.waitForSelector('#bgagent-indicator:not(.hidden)', { timeout: 8000 });
  await page.click('#bgagent-indicator');
  await page.waitForSelector('#bg-dropdown:not(.hidden)', { timeout: 8000 });
}

function row(page, id) {
  return page.locator(`${LIST} .bg-task-row[data-node-session-id="${id}"], ${LIST} .bg-task-row[data-child-session="${id}"]`).first();
}

test('R1 已失效行：显「已失效（重启前会话）」、不再是「已冻结」、× 不再是「停止并删除」', async ({ page }) => {
  const state = serverState();
  const posted = [];
  await boot(page, state, posted);
  await openPanel(page);

  const stale = row(page, STALE_ID);
  await expect(stale).toHaveCount(1);
  await expect(stale).toContainText('已失效（重启前会话）');
  await expect(stale).not.toContainText('已冻结');
  // × 的语义：清理（不是「停止并删除」——那条路径要一个活会话才收得了尾）。
  const clearBtn = page.locator(`[data-bg-row-clear="${STALE_ID}"]`);
  await expect(clearBtn).toHaveCount(1);
  expect(await clearBtn.getAttribute('data-bg-row-stop')).toBeNull();
  // 取证口径（与 tests/*-shots.mjs 同族）：SHOT_DIR 在场才落盘，缺省零副作用。
  if (process.env.SHOT_DIR) await page.locator('#bg-dropdown').screenshot({ path: join(process.env.SHOT_DIR, 'panel-stale-row-new-ui.png') });
});

test('R2 清理是持久的：× → 服务端剪行/退役，重开页面不再出现', async ({ page }) => {
  const state = serverState();
  const posted = [];
  await boot(page, state, posted);
  await openPanel(page);

  await page.locator(`[data-bg-row-clear="${STALE_ID}"]`).click();
  // 已失效行不是「运行中」⇒ 不弹取消确认窗，直接落服务端清理。
  await expect(page.locator('#delete-box')).toBeHidden();
  await expect.poll(() => posted.filter((x) => x.endpoint === 'remove-task').length).toBe(1);
  expect(posted.find((x) => x.endpoint === 'remove-task').body.taskId).toBe(STALE_ID);
  await expect(row(page, STALE_ID)).toHaveCount(0);

  // 重开页面：本地隐藏集合在 reload 后本就清空 ⇒ 行是否还在只由服务端事实决定。
  await page.reload();
  await page.waitForFunction(async (rootSid) => {
    const s = (await import('/js/state.js')).default;
    return s.activeSessionId === rootSid && s.ws && s.ws.readyState === 1;
  }, ROOT_SID, { timeout: 15000 });
  await pullRows(page);
  await openPanel(page);
  await expect(row(page, STALE_ID)).toHaveCount(0);
  await expect(row(page, LIVE_ID)).toHaveCount(1);
});

test('R3 活着的会话不受影响：在跑的行读数不变，× 仍是「停止并删除」', async ({ page }) => {
  const state = serverState();
  const posted = [];
  await boot(page, state, posted);
  await openPanel(page);

  const live = row(page, LIVE_ID);
  await expect(live).toHaveCount(1);
  // 读数不因本批改动而变（durable store 行的状态词由执行相位给——既有口径，本批不碰）；
  // 本批的界线：**它不许被判成已失效**，且 × 仍是「停止并删除」（活会话才收得了尾）。
  await expect(live).not.toContainText('已失效');
  expect(await page.locator(`[data-bg-row-clear="${LIVE_ID}"]`).getAttribute('data-bg-row-stop')).toBe('1');
});

test('R4 批量面：头部「清理已失效」一次清干净，在跑行留着', async ({ page }) => {
  const state = serverState();
  const posted = [];
  await boot(page, state, posted);
  await openPanel(page);

  const bulk = page.locator('[data-bg-clear-stale]');
  await expect(bulk).toHaveCount(1);
  // 头部挂点在合并面板/ghost 载体布局下不保证在可见流里（既有 wake-all 注同款），
  // 本 spec 验的是**接线与收敛**（按钮在场 + 一条请求清干净），不验几何。
  await bulk.dispatchEvent('click');
  await expect.poll(() => posted.filter((x) => x.endpoint === 'clear-stale').length).toBe(1);
  await expect(row(page, STALE_ID)).toHaveCount(0);
  await expect(row(page, LIVE_ID)).toHaveCount(1);

  // 清完之后按钮消失（没有已失效行 ⇒ 零按钮，不发明空动作）。
  await pullRows(page);
  await expect(page.locator('[data-bg-clear-stale]')).toHaveCount(0);
});
