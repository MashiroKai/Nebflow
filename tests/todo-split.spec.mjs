// todo-split.spec.mjs — 待办体系改版批（2026-10-31 作者令）前端验收（**入口收敛批
// 2026-11-04 改写**：入口行与 #todo-page 退役；**2026-12-03 对表批 todo-tiles-verify
// 再改写**：数据面协议与人待办承载面随 todo-ui-v2（5169d2ce6）对齐现行）。
//
// ⚠ 2026-12-03 改写说明（不删测试）：原 ①②③④⑤⑥⑦ 的**意图逐条保留**
//   （分家渲染 / 待办面读数与行集 / 闭环写帧 / 收件箱首拉 / 项目维度筛选 / 手机下钻），
//   但帧与承载面按现行协议重锚：
//   · 人待办真源 = **HumanTodo 全库面**（`listHumanTodos {includeCompleted:true}` →
//     `humanTodoList {items}`；写 = createHumanTodo / updateHumanTodo / completeHumanTodo /
//     uncompleteHumanTodo / deleteHumanTodo；全库按 id 寻址、行帧不带 sessionId）；
//   · 自动任务真源 = **EventTask**（`listEventTasks` → `eventTaskList {tasks}`）——
//     顶栏时钟浮层 #reminder-panel 现挂自动任务面板（todoV2Panel 的 .v2-auto-shell）；
//   · 提醒徽标 `.reminder-badge` 仍由 ScheduledTask 读口喂（scheduled-task.js 现行
//     代码路径：面板开合发 `listScheduledTasks`，超时 kind≠todo 计数）；
//   · 桌面待办面 = 四色方块面板（todoTilesPanel）：首页方块 .td-card-* + 我的列表
//     .td-list-row（listName 投影，取代旧 project chips）+ 清单行 .v2-row[data-todo-id]
//     + 行尾完成钮 .v2-check（取代 .tfl-row / .tfl-complete / .tfl-fab-add / .tfl-chip-tag）；
//   · 行内编辑 ⇒ 详情面（#td-detail-title + 保存），patch 帧只带变化字段；
//   · 「跨会话收件箱」随 HumanTodo 全库化退役：行集断言改按「镜像行不入库面」的
//     现行口径（ask-/perm- 镜像不属 HumanTodo 库，夹具不含；ScheduledTask 兼容
//     摊行只在 scope:'all' 兼容腿入摊，本 spec 不喂该面）。
//
// 数据面 = 有状态 WS 夹具后端（routeWebSocket 拦截，零后端、零 sbt、零监听端口），
// 按 WsTasksWorkspaceHandlers 的 HumanTodo handler 口径处理写帧并回帧
// （humanTodoCreated / Updated / Deleted），断言「帧 + 回执收敛」的完整闭环。
// Run: npx playwright test tests/todo-split.spec.mjs

import { test, expect } from '@playwright/test';
import { readFileSync } from 'node:fs';
import { join, dirname, extname, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const WEB = join(dirname(fileURLToPath(import.meta.url)), '..', 'src', 'main', 'resources', 'web');
const SHOT_DIR = join(dirname(fileURLToPath(import.meta.url)), '..', '.nebflow', 'evidence', '20261031_todo-inbox-redesign', 'shots');
const MIME = {
  '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css',
  '.svg': 'image/svg+xml', '.png': 'image/png', '.ico': 'image/x-icon',
  '.json': 'application/json', '.woff2': 'font/woff2', '.woff': 'font/woff',
  '.ttf': 'font/ttf',
};

const SID = 'todo-split-root';
const H = 3600_000;
let T0;

test.use({ viewport: { width: 1280, height: 800 }, colorScheme: 'light' });

/** 人待办夹具（HumanTodo 线上形状，与 HumanTodoModel 逐字段对齐）。
 *  未完成 4（h1 逾期）+ 归档 1（h5，不计可见面）；
 *  listName = 前端分组投影源（工作 / 生活）——取代旧 project chips 的分组维度。
 *  ask-/perm- 镜像行不属 HumanTodo 库（humanTodoStore 只存人建待办）⇒ 夹具不含；
 *  dueAt 相对于当天中午生成，确保七分钟级前序门禁后仍在本地今日。 */
function humanTodosFixture() {
  const now = new Date();
  now.setHours(12, 0, 0, 0);
  const T0 = now.getTime();
  return [
    { id: 'h1', title: '已到期的人建待办', notes: null, listName: '生活', dueAt: T0 - 3 * H, completed: false, completedAt: null, pinned: false, createdAt: T0 - 20 * H, updatedAt: T0 - 20 * H },
    { id: 'h2', title: '人建待办甲', notes: null, listName: '工作', dueAt: T0 + 2 * H, completed: false, completedAt: null, pinned: false, createdAt: T0 - 10 * H, updatedAt: T0 - 10 * H },
    { id: 'h3', title: '周报打卡待办', notes: '缺卡 4 次', listName: '工作', dueAt: T0 + 2 * H, completed: false, completedAt: null, pinned: false, createdAt: T0 - 9 * H, updatedAt: T0 - 9 * H },
    { id: 'h4', title: '生活清单的待办', notes: null, listName: '生活', dueAt: T0 + H, completed: false, completedAt: null, pinned: false, createdAt: T0 - 5 * H, updatedAt: T0 - 5 * H },
    { id: 'h5', title: '已归档示例', notes: null, listName: '工作', dueAt: T0 - 26 * H, completed: true, completedAt: null, pinned: false, createdAt: T0 - 26 * H, updatedAt: T0 - H },
  ];
}

/** 自动任务夹具（EventTask 线上形状）：即将触发 1 + 已过点 1。
 *  提醒面（#reminder-panel）= 自动任务面板，行集只含 EventTask，零人待办混入。 */
function eventTasksFixture() {
  return [
    { id: 's1', title: '即将触发的自动任务', content: '即将触发的自动任务', kind: 'scheduled', status: 'running', nextTriggerAt: T0 + H },
    { id: 's2', title: '已过点的自动任务', content: '已过点的自动任务', kind: 'scheduled', status: 'running', nextTriggerAt: T0 - H },
  ];
}

/** 定时任务夹具（ScheduledTask 线上形状，提醒徽标腿专用）：kind=null 两条（超时 1）。
 *  徽标 = 已超时未触发 kind≠todo 计数（待办已从提醒徽标拆出，不计）。 */
function scheduledTasksFixture() {
  return [
    { id: 'sk1', content: '即将触发的定时任务', triggerAt: T0 + H, enabled: true, triggered: false, kind: null },
    { id: 'sk2', content: '已超时的定时任务', triggerAt: T0 - H, enabled: true, triggered: false, kind: null },
  ];
}

/** 有状态 WS 夹具后端：HumanTodo 写帧按 WsTasksWorkspaceHandlers 口径处理并回帧
 *  （缺失行回 error{msgType}）；EventTask / ScheduledTask 只供读口。 */
async function bootApp(page, { viewport } = {}) {
  const fixtureBase = new Date();
  fixtureBase.setHours(12, 0, 0, 0);
  T0 = fixtureBase.getTime();
  await page.clock.install({ time: fixtureBase });
  if (viewport) await page.setViewportSize(viewport);
  await page.addInitScript(() => {
    localStorage.setItem('nebflow_token', 'e2e-token');
    localStorage.setItem('nebflow_locale', 'zh-CN');
  });
  const captured = [];
  let live = null;
  /** 真源回执模拟：`completeHumanTodo` 被接受 ⇒ 真源行置 completed ⇒ 后续
   *  humanTodoList 回执必须回已完成态（否则 todoStore 的去抖 refresh 会把行
   *  拉回未完成态，行不会退场）。与持久化票「完成 ⇒ 刷新后仍在已完成态」同语义。 */
  const backend = { rows: humanTodosFixture(), createSeq: 0 };
  const send = (obj) => live && live.send(JSON.stringify(obj));
  const findRow = (id) => backend.rows.find((r) => r.id === id);
  const errFrame = (msgType, message) => send({ type: 'error', msgType, message });

  await page.route('**/*', (route) => {
    const url = new URL(route.request().url());
    let p = decodeURIComponent(url.pathname);
    if (p === '/') p = '/index.html';
    if (p.startsWith('/api/')) {
      if (p === '/api/sessions') {
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ sessions: [{ id: SID, name: 'root', agentName: 'Nebula' }], activeId: SID }) });
      }
      return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
    }
    const file = normalize(join(WEB, p));
    if (!file.startsWith(WEB)) return route.fulfill({ status: 403, body: 'forbidden' });
    try {
      return route.fulfill({ status: 200, contentType: MIME[extname(file)] || 'application/octet-stream', body: readFileSync(file) });
    } catch {
      return route.fulfill({ status: 404, body: 'not found' });
    }
  });

  await page.routeWebSocket(/\/ws/, (ws) => {
    live = ws;
    const sendConfig = () => ws.send(JSON.stringify({
      type: 'configData', config: '{}', configured: true, onboarding: 'done',
    }));
    const sendSessions = () => ws.send(JSON.stringify({
      type: 'sessionList',
      sessions: [{ id: SID, name: 'root', agentName: 'Nebula' }],
      folders: [], activeId: SID,
    }));
    sendConfig();
    sendSessions();
    ws.onMessage((raw) => {
      let m;
      try { m = JSON.parse(raw); } catch { return; }
      captured.push(m);
      switch (m.type) {
        case 'getConfig': sendConfig(); break;
        case 'getSessions': case 'listSessions': sendSessions(); break;
        case 'getHistory':
          ws.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0 }));
          break;
        case 'listHumanTodos': {
          const rows = m.includeCompleted === false ? backend.rows.filter((r) => !r.completed) : backend.rows;
          send({ type: 'humanTodoList', items: rows });
          break;
        }
        case 'listEventTasks':
          send({ type: 'eventTaskList', tasks: eventTasksFixture() });
          break;
        case 'listScheduledTasks':
          // 单会话回执 = 提醒徽标腿（scheduled-task.js）；todoStore 只认 scope:'all'
          // 兼容摊，这里不喂（人待办真源已迁 HumanTodo 全库面）。
          send({ type: 'scheduledTaskList', scope: 'session', tasks: scheduledTasksFixture() });
          break;
        case 'createHumanTodo': {
          const title = String(m.title ?? '').trim();
          if (!title) { errFrame('createHumanTodo', 'title is required'); break; }
          const now = Date.now();
          const item = {
            id: `srv-${++backend.createSeq}`, title,
            notes: typeof m.notes === 'string' && m.notes.trim() ? m.notes.trim() : null,
            listName: String(m.listName ?? '').trim() || '默认',
            dueAt: Number.isFinite(m.dueAt) ? m.dueAt : null,
            completed: false, completedAt: null, pinned: false,
            createdAt: now, updatedAt: now,
          };
          backend.rows.push(item);
          send({ type: 'humanTodoCreated', item });
          break;
        }
        case 'updateHumanTodo': {
          const row = findRow(m.id);
          if (!row) { errFrame('updateHumanTodo', `Todo ${m.id} not found`); break; }
          if (typeof m.title === 'string' && m.title.trim()) row.title = m.title.trim();
          if (Object.prototype.hasOwnProperty.call(m, 'notes')) row.notes = m.notes == null ? null : String(m.notes);
          if (typeof m.listName === 'string' && m.listName.trim()) row.listName = m.listName.trim();
          if (Object.prototype.hasOwnProperty.call(m, 'dueAt')) row.dueAt = Number.isFinite(m.dueAt) ? m.dueAt : null;
          row.updatedAt = Date.now();
          send({ type: 'humanTodoUpdated', item: row });
          break;
        }
        case 'completeHumanTodo': {
          const row = findRow(m.id);
          if (!row) { errFrame('completeHumanTodo', `Todo ${m.id} not found`); break; }
          // 幂等：已完成沿用首次完成时刻（不重复写 done 痕）。
          row.completed = true;
          row.completedAt = row.completedAt ?? Date.now();
          row.updatedAt = Date.now();
          send({ type: 'humanTodoUpdated', item: row });
          break;
        }
        case 'uncompleteHumanTodo': {
          const row = findRow(m.id);
          if (!row) { errFrame('uncompleteHumanTodo', `Todo ${m.id} not found`); break; }
          row.completed = false;
          row.completedAt = null;
          row.updatedAt = Date.now();
          send({ type: 'humanTodoUpdated', item: row });
          break;
        }
        case 'deleteHumanTodo': {
          backend.rows = backend.rows.filter((r) => r.id !== m.id);
          send({ type: 'humanTodoDeleted', id: m.id });
          break;
        }
        case 'getPendingAsks': ws.send(JSON.stringify({ type: 'pendingAsksSnapshot', asks: [] })); break;
        default: break;
      }
    });
  });
  await page.goto('http://localhost:1/');
  await page.waitForFunction(async (rootSid) => {
    const s = (await import('/js/state.js')).default;
    return s.activeSessionId === rootSid && s.ws && s.ws.readyState === 1;
  }, SID, { timeout: 15000 });
  // 首拉回执落库（渲染层挂载即惰性拉真源）。
  await page.waitForFunction(async () => {
    const { todoStore } = await import('/js/todoStore.js');
    todoStore.init();
    return todoStore.dataSource === 'backend' && todoStore.visibleItems().length === 4;
  }, undefined, { timeout: 15000 });
  return { captured, backend };
}

function watchErrors(page) {
  const errors = [];
  page.on('pageerror', (e) => errors.push(`pageerror: ${e.message}`));
  page.on('console', (m) => {
    if (m.type() !== 'error') return;
    const text = m.text();
    // 资源面噪音豁免：夹具只伺服 WEB 目录，品牌 SVG 等静态件 404 属环境噪声，
    // 与功能断言无关（pageerror 与 JS console.error 仍全收）。
    if (/Failed to load resource|fetching the script/i.test(text)) return;
    errors.push(`console: ${text}`);
  });
  return errors;
}

const frames = (captured, type) => captured.filter((f) => f.type === type);

/** 打开待办面（唯一入口 = 顶带待办胶囊；点开即岛形变为四色方块面板）。 */
async function openTodoFace(page) {
  const capsule = page.locator('#todo-island .tfl-capsule');
  await expect(capsule).toHaveCount(1);
  await expect(capsule).toBeVisible();
  await capsule.click();
  await expect(page.locator('#todo-island')).toHaveAttribute('data-state', 'open');
  await page.waitForSelector('#todo-island .td-grid', { timeout: 5000 });
}

/** 首页 → 点「全部」方块进清单视图（四色方块体系的清单行 .v2-row）。 */
async function openDesktopAllList(page) {
  await openTodoFace(page);
  await page.locator('#todo-island .td-card-all').click();
  await page.waitForSelector('#todo-island .v2-row[data-todo-id]', { timeout: 5000 });
}

test('①② 分家渲染 + 待办入口收敛：提醒面纯自动任务（徽标=超时 1），侧边栏 todo 槽退役，入口行退役，胶囊读数=4 待办 / 1 逾期', async ({ page }) => {
  const errors = watchErrors(page);
  await bootApp(page);

  // 侧边栏槽位退役（改版批硬约束：不占单独侧边栏空间）。
  await expect(page.locator('#todo-btn')).toHaveCount(0);
  await expect(page.locator('#panel-todo')).toHaveCount(0);

  // 提醒面（顶栏时钟浮层）= 自动任务面板：行集只有 EventTask 两条，零人待办行
  // （分家语义不回退；人待办真源已迁 HumanTodo 全库面，不在本浮层）。
  await page.locator('#reminder-btn').click();
  await expect(page.locator('#reminder-panel')).toHaveClass(/open/);
  await page.waitForSelector('#reminder-panel .v2-auto-shell .v2-row[data-event-id]', { timeout: 5000 });
  const autoRows = await page.locator('#reminder-panel .v2-auto-shell .v2-row[data-event-id]').allTextContents();
  expect(autoRows.join('\n')).toContain('即将触发的自动任务');
  expect(autoRows.join('\n')).toContain('已过点的自动任务');
  expect(autoRows.join('\n')).not.toContain('人建待办甲');
  expect(autoRows.join('\n')).not.toContain('已到期的人建待办');
  // 小节头 = 自动任务面板现行口径的标签 + 计数（自动任务批 5f861d9de Slice 1 把
  // daemon 卡片并进本面板时，标签由「全部自动任务」改为「定时与事件触发」，
  // 见 todoV2Panel.js:377；对着已不存在的旧文案断言才是错的，故对齐真实渲染）。
  await expect(page.locator('#reminder-panel .v2-auto-shell .v2-sec-label')).toContainText('定时与事件触发');
  await expect(page.locator('#reminder-btn .reminder-badge')).toHaveText('1');
  await page.screenshot({ path: join(SHOT_DIR, '01-reminder-face-scheduled-only.png') });

  // 入口收敛（本批硬约束）：消息列表顶部「待办事项」入口行退役 ⇒ 零命中；
  // 消息列表面本身仍在（不是把面板一起撤了）。
  await page.locator('#messages-btn').click();
  await expect(page.locator('#panel-messages')).toHaveClass(/active/);
  await expect(page.locator('.fm-todo-entry')).toHaveCount(0);
  await expect(page.locator('#fm-conversations [data-todo-entry]')).toHaveCount(0);

  // 读数接班：待销账待办数（原入口行徽标）= 胶囊计数节点；逾期读数同节点翻面。
  await expect(page.locator('#task-list .tfl-capsule')).toHaveCount(1);
  await expect(page.locator('#task-list .tfl-capsule-count')).toHaveText('4 待办');
  await expect(page.locator('#task-list .tfl-capsule-overdue')).toHaveText('1 逾期');
  await expect(page.locator('#task-list .tfl-capsule')).toHaveClass(/is-overdue/);

  expect(errors).toEqual([]);
});

test('③ 待办面（四色方块面板）：方块读数=今天4/逾期1/全部4/已完成1，我的列表=工作/生活投影，逾期面只剩逾期行', async ({ page }) => {
  const errors = watchErrors(page);
  await bootApp(page);
  await openTodoFace(page);

  // 四色方块读数（todoStore 派生：今天 = 今日到期未完成，逾期 = 过点未完成，
  // 已完成 = 归档计数——夹具含 1 条归档行 h5，可见面不含它）。
  await expect(page.locator('#todo-island .td-card-today .td-card-n')).toHaveText('4');
  await expect(page.locator('#todo-island .td-card-overdue .td-card-n')).toHaveText('1');
  await expect(page.locator('#todo-island .td-card-all .td-card-n')).toHaveText('4');
  await expect(page.locator('#todo-island .td-card-completed .td-card-n')).toHaveText('1');
  await expect(page.locator('#todo-island .td-sec-label')).toHaveText('我的列表');

  // 我的列表 = listName 投影（工作 / 生活；归档行 h5 不加 open 计数）。
  const listNames = (await page.locator('#todo-island .td-listcard .td-list-name').allTextContents()).map((s) => s.trim()).sort();
  expect(listNames).toEqual(['工作', '生活']);
  const listCounts = (await page.locator('#todo-island .td-listcard .td-list-count').allTextContents()).map((s) => s.trim()).sort();
  expect(listCounts).toEqual(['2', '2']);

  // 逾期面（逾期方块进清单）：标题「逾期」、只剩逾期行 h1 —— 逾期语言由红面
  // 方块 + 逾期清单承载（旧「行尾红字 due」档随 .tfl-row 面退役）。
  await page.locator('#todo-island .td-card-overdue').click();
  await page.waitForSelector('#todo-island .v2-row[data-todo-id]', { timeout: 5000 });
  await expect(page.locator('#todo-island .td-header-title')).toHaveText('逾期');
  await expect(page.locator('#todo-island .v2-row[data-todo-id]')).toHaveCount(1);
  await expect(page.locator('#todo-island .v2-row[data-todo-id="h1"]')).toContainText('已到期的人建待办');
  await page.screenshot({ path: join(SHOT_DIR, '02-todo-capsule-panel.png') });

  expect(errors).toEqual([]);
});

test('④ 闭环：完成钮 ⇒ completeHumanTodo 帧全库 id 寻址（无 sessionId）；行退场 + 计数收敛 4→3；首拉帧 = listHumanTodos{includeCompleted:true}', async ({ page }) => {
  const errors = watchErrors(page);
  const { captured } = await bootApp(page);
  await openDesktopAllList(page);

  // 首拉帧（原「收件箱请求帧带 scope:all」的现行口径）：HumanTodo 全库读口一发。
  const pulls = frames(captured, 'listHumanTodos');
  expect(pulls.length).toBeGreaterThanOrEqual(1);
  expect(pulls[0]).toEqual({ type: 'listHumanTodos', includeCompleted: true });

  // 行尾完成钮（.v2-check）⇒ completeHumanTodo {type,id}（全库按 id 寻址，
  // 帧不带 sessionId）。完成 = 乐观退场 + 回执收敛，等「行退场」后再读帧。
  await page.locator('#todo-island .v2-row[data-todo-id="h4"] .v2-check').click();
  await expect(page.locator('#todo-island .v2-row[data-todo-id="h4"]')).toHaveCount(0, { timeout: 5000 });
  await expect.poll(() => frames(captured, 'completeHumanTodo')).toEqual([{ type: 'completeHumanTodo', id: 'h4' }]);

  // 本地乐观收敛：可见行 4→3；读数节点（胶囊与面板头同一节点）同步 3 待办。
  await expect(page.locator('#todo-island .v2-row[data-todo-id]')).toHaveCount(3);
  await expect(page.locator('#todo-island .tfl-capsule-count')).toHaveText('3 待办');

  expect(errors).toEqual([]);
});

test('⑤ 待办创建：清单视图 FAB 内联创建 ⇒ createHumanTodo 帧带 title+listName+dueAt；乐观行落清单，自动任务面零混入', async ({ page }) => {
  const errors = watchErrors(page);
  const { captured } = await bootApp(page);
  await openDesktopAllList(page);

  await page.locator('#todo-island .tfl-add-btn').click();
  const input = page.locator('#td-inline-title');
  await expect(input).toBeVisible();
  await input.fill('写周报前三段');
  // 草稿进 DOM 才继续：due-toggle 会整块重绘（todoTilesPanel 的 render 重写
  // container.innerHTML），若重绘抢在 input 事件落定前，Enter 会走「空标题」分支
  // ⇒ 一帧都不发（#4022 RUN_11 实证 createHumanTodo=0/5s）。把「重绘后草稿仍在」
  // 显式钉住，红的时候直接指到重绘丢值，而不是留给下游 5s 轮询猜。
  await expect(input).toHaveValue('写周报前三段');
  await page.locator('#todo-island [data-td="inline-due-toggle"]').click();
  await expect(input).toHaveValue('写周报前三段');
  await input.press('Enter');

  // 帧落库是异步的（WS 回执经 onmessage 才进 captured）：条件轮询，不用固定等待。
  await expect.poll(() => frames(captured, 'createHumanTodo').length).toBe(1);
  const createFrames = frames(captured, 'createHumanTodo');
  expect(createFrames[0].type).toBe('createHumanTodo');
  expect(createFrames[0].title).toBe('写周报前三段');
  expect(createFrames[0].listName).toBe('默认');
  expect(Number.isFinite(createFrames[0].dueAt)).toBe(true);

  // 乐观行落在清单（4+1）；自动任务面行集不变（纯 EventTask 2 条，零混入）。
  await expect(page.locator('#todo-island .v2-row[data-todo-id]')).toHaveCount(5);
  await expect(page.locator('#todo-island .tfl-capsule-count')).toHaveText('5 待办');
  await page.locator('#reminder-btn').click();
  await expect(page.locator('#reminder-panel')).toHaveClass(/open/);
  const autoRows = await page.locator('#reminder-panel .v2-auto-shell .v2-row[data-event-id]').allTextContents();
  expect(autoRows).toHaveLength(2);
  expect(autoRows.join('\n')).not.toContain('写周报前三段');
  await page.screenshot({ path: join(SHOT_DIR, '03-todo-inline-create.png') });

  expect(errors).toEqual([]);
});

test('⑦ 清单维度（原项目维度）：我的列表单选生效（行随滤）；行内编辑 ⇒ 详情面保存 updateHumanTodo 字段级 patch；分组内新建带 listName', async ({ page }) => {
  const errors = watchErrors(page);
  const { captured } = await bootApp(page);
  await openTodoFace(page);

  // 我的列表由 listName 投影：工作 / 生活（无 listName 的行归「默认」，本夹具无）。
  const listNames = (await page.locator('#todo-island .td-listcard .td-list-name').allTextContents()).map((s) => s.trim()).sort();
  expect(listNames).toEqual(['工作', '生活']);

  // 点「生活」⇒ 只剩该清单 2 行；其它清单行不在视图。
  await page.locator('#todo-island .td-list-row', { hasText: '生活' }).click();
  await page.waitForSelector('#todo-island .v2-row[data-todo-id]', { timeout: 5000 });
  await expect(page.locator('#todo-island .td-header-title')).toHaveText('生活');
  await expect(page.locator('#todo-island .v2-row[data-todo-id]')).toHaveCount(2);
  await expect(page.locator('#todo-island .v2-row[data-todo-id="h2"]')).toHaveCount(0);

  // 回全部 ⇒ 恢复 4 行。
  await page.locator('#todo-island [data-td="back-home"]').click();
  await page.locator('#todo-island .td-card-all').click();
  await page.waitForSelector('#todo-island .v2-row[data-todo-id]', { timeout: 5000 });
  await expect(page.locator('#todo-island .v2-row[data-todo-id]')).toHaveCount(4);

  // 行内编辑（详情面档）：点行体进详情 → 改标题 + 保存 ⇒ updateHumanTodo
  // 字段级 patch（notes/listName/dueAt 未动 ⇒ 键缺席）+ 行就地更新。
  await page.locator('#todo-island .v2-row[data-todo-id="h2"] [data-td="open-item"]').click();
  const detailTitle = page.locator('#td-detail-title');
  await expect(detailTitle).toHaveValue('人建待办甲');
  await detailTitle.fill('人建待办甲（改版后）');
  await page.locator('#todo-island [data-td="detail-save"]').click();
  await expect.poll(() => frames(captured, 'updateHumanTodo')).toEqual([
    { type: 'updateHumanTodo', id: 'h2', title: '人建待办甲（改版后）' },
  ]);
  await expect(page.locator('#todo-island .v2-row[data-todo-id="h2"] .v2-title')).toHaveText('人建待办甲（改版后）');

  // 分组内新建（生活清单视图下）⇒ createHumanTodo 帧带 listName=生活。
  await page.locator('#todo-island .td-hdr-btn[data-td="back-home"]').click();
  await page.locator('#todo-island .td-list-row', { hasText: '生活' }).click();
  await page.waitForSelector('#todo-island .v2-row[data-todo-id]', { timeout: 5000 });
  await page.locator('#todo-island .tfl-add-btn').click();
  const createInput = page.locator('#td-inline-title');
  await createInput.fill('生活清单的新待办');
  await createInput.press('Enter');
  // 帧落库是异步的（WS 回执经 onmessage 才进 captured）：条件轮询，不用固定等待。
  await expect.poll(() => frames(captured, 'createHumanTodo').filter((f) => f.title === '生活清单的新待办').length).toBe(1);
  const createFrames = frames(captured, 'createHumanTodo').filter((f) => f.title === '生活清单的新待办');
  expect(createFrames[0].listName).toBe('生活');
  await page.screenshot({ path: join(SHOT_DIR, '05-todo-project-filter-edit.png') });

  expect(errors).toEqual([]);
});

test('⑥ 手机层级：只读待办摘要胶囊进入 Apple 待办页；新建仅由页内 FAB 提供', async ({ page }) => {
  const errors = watchErrors(page);
  await bootApp(page, { viewport: { width: 375, height: 720 } });

  await expect(page.locator('body.mobile-layer')).toHaveCount(1);
  await expect(page.locator('.fm-todo-entry')).toHaveCount(0);
  await expect(page.locator('[data-chrome="tasks"]')).toHaveCount(1);
  await expect(page.locator('#task-list')).toBeHidden();
  await page.locator('[data-chrome="tasks"]').click();
  await page.waitForSelector(".mobile-page[data-page='tasks'].live .ta-root", { timeout: 10000 });
  await page.locator('.mobile-page[data-page="tasks"] .ta-card-all').click();
  await page.waitForSelector('.mobile-page[data-page="todo-apple-list"].live .ta-root', { timeout: 10000 });
  await expect(page.locator(".mobile-page[data-page='tasks'] .ta-card-all .ta-card-n")).toHaveText('4');
  const listCreateBtn = page.locator('.mobile-page[data-page="todo-apple-list"] .ta-pill-btn[data-todo-create]');
  await expect(listCreateBtn).toBeVisible();
  await expect(page.locator('.mobile-page[data-page="todo-apple-list"] .ta-list-add-btn')).toHaveCount(0);
  await listCreateBtn.click();
  await expect(page.locator('.mobile-page[data-page="todo-apple-item"].live .ta-title-input')).toBeVisible();
  await page.screenshot({ path: join(SHOT_DIR, '04-mobile-todo-panel.png') });

  // 消息页（dock 键）不再有待办入口行。
  await page.locator('#mobile-dock .dock-key[data-dock="messages"]').click();
  await expect(page.locator('.mobile-page[data-page="messages"].live')).toHaveCount(1);
  await expect(page.locator('.mobile-page[data-page="messages"] .fm-todo-entry')).toHaveCount(0);
  await expect(page.locator('#todo-page')).not.toHaveClass(/open/);

  expect(errors).toEqual([]);
});
