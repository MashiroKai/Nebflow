// todo-store-backend.spec.mjs — 待办数据面**帧级契约**验收（现行协议 = HumanTodo / EventTask）。
//
// 2026-12-03 对表批（todo-tiles-verify）：todo-ui-v2（5169d2ce6）把人待办真源从
// ScheduledTask(listScheduledTasks) 换成 **HumanTodo(listHumanTodos)** 全库面、自动任务
// 换成 **EventTask(listEventTasks)**，桌面待办面由四色方块面板（todoTilesPanel，.td-*）
// 承载、手机面为 Apple 列表（.ta-*）。本 spec 的夹具后端与断言面随协议对齐（用例
// 全数保留；两案机制被协议取代的按现行口径重锚，映射见各案头注释）：
//   ① 首次挂载惰性拉真源：`listHumanTodos {includeCompleted:true}` + `listEventTasks`
//      一发；行顺序 = 前端按后端字段复算（priority 降序 → dueAt 升序 → createdAt；
//      HumanTodo 无 priority ⇒ 全 0，实际序 = dueAt 升序）；chips 行序不参与排序；
//   ② completeItem ⇒ `completeHumanTodo {id}`（全库按 id 寻址，帧不带 sessionId），
//      乐观退场 + humanTodoUpdated 回执收敛 + `uncompleteHumanTodo` 回退；
//   ③ updateItem(title/notes) ⇒ `updateHumanTodo` 字段级 patch（priority 本地显
//      示态、零帧）；createItem ⇒ `createHumanTodo {title, listName, notes?, dueAt?}`；
//      removeItem ⇒ `deleteHumanTodo {id}`；
//   ④ 服务端回执（humanTodoUpdated / humanTodoList）⇒ 可见面收敛（无需用户操作）；
//   ⑤ `__seed` 测试缝仍可用（shots/几何 spec 的数据注入腿不破），`__live` 回真源；
//   ⑥ 服务端显式拒绝 ⇒ 回滚 + console.error（不静默吞）。
//   ⑦ 桌面详情面：在编值可见，保存 ⇒ 独立 `updateHumanTodo` patch 帧。
//   ⑧ 完成被拒 / 他端已删的死寻址 ⇒ error 帧出声 + 刷新收敛。
//   （旧「决策选项作答 / creation-zone 时区改判」两案：HumanTodo 无 decision/dueRule、
//    面上无时区编辑器，问答留在对话面（ask-todo-lifecycle 现行口径）——分别重锚为
//    「详情面完成」与「详情面编辑 patch」，旧机制由 ask-todo-lifecycle / schedule 系
//    spec 继续把守。）
//
// 数据面 = **有状态的 WS 夹具后端**（routeWebSocket 拦截，零后端、零 sbt、零 6138）：
//   夹具按 WsTasksWorkspaceHandlers 的 HumanTodo handler 口径处理写帧并回帧
//   （humanTodoCreated / Updated / Deleted；缺失行回 error{msgType}），因此断言的是
//   「帧 + 回执收敛」的完整闭环，不是单向发包。
// Run: npx playwright test tests/todo-store-backend.spec.mjs

import { test, expect } from '@playwright/test';
import { readFileSync } from 'node:fs';
import { join, dirname, extname, normalize } from 'node:path';
const shot = async (page, name) => { if (process.env.TODO_SHOTS) await page.screenshot({ path: join(process.env.TODO_SHOTS, name + '.png') }); };
import { fileURLToPath } from 'node:url';

const WEB = join(dirname(fileURLToPath(import.meta.url)), '..', 'src', 'main', 'resources', 'web');
const MIME = {
  '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css',
  '.svg': 'image/svg+xml', '.png': 'image/png', '.ico': 'image/x-icon',
  '.json': 'application/json', '.woff2': 'font/woff2', '.woff': 'font/woff',
  '.ttf': 'font/ttf',
};

const SID = 'todo-store-root';
const T0 = Date.now();
const H = 3600_000;

test.use({ viewport: { width: 1280, height: 800 }, colorScheme: 'light' });

/** 人待办夹具（HumanTodo 线上形状，与 HumanTodoModel/逐字段对齐）。
 *  · HumanTodo 无 priority ⇒ 前端排序全 0，实际序 = dueAt 升序 → createdAt 升序：
 *    t2(-3h 逾期) → t4(+1h) → t1(+2h) → t3(+30h)；
 *  · listName = 前端分组投影源（工作 / 生活 / 默认）；
 *  · t5 = 预归档行（completed:true）：归档面与幂等完成的夹具；
 *  · ask-/perm- 镜像行不属 HumanTodo 库（humanTodoStore 只存人建待办）⇒ 夹具不含。 */
function inboxFixture() {
  return [
    { id: 't2', title: '待办二：缴房租', notes: null, listName: '生活', dueAt: T0 - 3 * H, completed: false, completedAt: null, pinned: false, createdAt: T0 - 20 * H, updatedAt: T0 - 20 * H },
    { id: 't4', title: '待办四：设计稿第二批意见', notes: '确认桌面端四色方块与手机端列表逐项对齐。', listName: '生活', dueAt: T0 + 1 * H, completed: false, completedAt: null, pinned: false, createdAt: T0 - 8 * H, updatedAt: T0 - 8 * H },
    { id: 't1', title: '待办一：修登录态过期提示', notes: null, listName: '工作', dueAt: T0 + 2 * H, completed: false, completedAt: null, pinned: false, createdAt: T0 - 10 * H, updatedAt: T0 - 10 * H },
    { id: 't3', title: '待办三：读设计中的设计', notes: null, listName: '默认', dueAt: T0 + 30 * H, completed: false, completedAt: null, pinned: false, createdAt: T0 - 5 * H, updatedAt: T0 - 5 * H },
    { id: 't5', title: '待办五：已归档示例', notes: null, listName: '工作', dueAt: T0 - 26 * H, completed: true, completedAt: T0 - 1 * H, pinned: false, createdAt: T0 - 26 * H, updatedAt: T0 - 1 * H },
  ];
}

/** 有状态 WS 夹具后端：按 WsTasksWorkspaceHandlers 的 HumanTodo handler 口径
 *  处理写帧并回帧（缺失行回 error{msgType}；拒绝腿经 backend.reject* 打开）。 */
async function bootApp(page) {
  await page.addInitScript(() => {
    localStorage.setItem('nebflow_token', 'e2e-token');
    localStorage.setItem('nebflow_locale', 'zh-CN');
  });
  const captured = [];
  const errors = [];
  page.on('console', (m) => {
    if (m.type() !== 'error') return;
    const text = m.text();
    if (/Failed to load resource|fetching the script/i.test(text)) return;
    errors.push(text);
  });
  page.on('pageerror', (e) => errors.push(`pageerror: ${e.message}`));

  await page.route('**/*', (route) => {
    const url = new URL(route.request().url());
    let p = decodeURIComponent(url.pathname);
    if (p === '/') p = '/index.html';
    if (p.startsWith('/api/')) {
      if (p === '/api/sessions') {
        return route.fulfill({
          status: 200, contentType: 'application/json',
          body: JSON.stringify({ sessions: [{ id: SID, name: 'root', agentName: 'Nebula' }], activeId: SID }),
        });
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

  // ── 夹具后端状态（HumanTodo 全库面）────────────────────────────────────
  const backend = { rows: inboxFixture(), createSeq: 0, rejectCreates: false, rejectCompletes: false };
  let live = null;
  const send = (obj) => live && live.send(JSON.stringify(obj));
  const findRow = (id) => backend.rows.find((r) => r.id === id);
  const errFrame = (msgType, message) => send({ type: 'error', msgType, message });

  await page.routeWebSocket(/\/ws/, (ws) => {
    live = ws;
    const sendConfig = () => ws.send(JSON.stringify({ type: 'configData', config: '{}', configured: true, onboarding: 'done' }));
    const sendSessions = () => ws.send(JSON.stringify({
      type: 'sessionList', sessions: [{ id: SID, name: 'root', agentName: 'Nebula' }], folders: [], activeId: SID,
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
          send({ type: 'eventTaskList', tasks: [] });
          break;
        case 'createHumanTodo': {
          // 拒绝腿：按后端口径回 error 帧（msgType 指回创建帧），不落库。
          if (backend.rejectCreates) { errFrame('createHumanTodo', 'fixture: create rejected'); break; }
          const title = String(m.title ?? '').trim();
          if (!title) { errFrame('createHumanTodo', 'title is required'); break; }
          const now = Date.now();
          const item = {
            id: `srv-${++backend.createSeq}`, title,
            notes: typeof m.notes === 'string' && m.notes.trim() ? m.notes.trim() : null,
            listName: String(m.listName ?? '').trim() || '默认',
            dueAt: Number.isFinite(m.dueAt) ? m.dueAt : null,
            completed: false, completedAt: null, pinned: !!m.pinned,
            createdAt: now, updatedAt: now,
          };
          backend.rows.push(item);
          send({ type: 'humanTodoCreated', item });
          break;
        }
        case 'updateHumanTodo': {
          const row = findRow(m.id);
          if (!row) { errFrame('updateHumanTodo', `Todo ${m.id} not found`); break; }
          const now = Date.now();
          if (typeof m.title === 'string' && m.title.trim()) row.title = m.title.trim();
          if (Object.prototype.hasOwnProperty.call(m, 'notes')) row.notes = m.notes == null ? null : String(m.notes);
          if (typeof m.listName === 'string' && m.listName.trim()) row.listName = m.listName.trim();
          if (Object.prototype.hasOwnProperty.call(m, 'dueAt')) row.dueAt = Number.isFinite(m.dueAt) ? m.dueAt : null;
          if (typeof m.pinned === 'boolean') row.pinned = m.pinned;
          row.updatedAt = now;
          send({ type: 'humanTodoUpdated', item: row });
          break;
        }
        case 'completeHumanTodo': {
          const row = findRow(m.id);
          if (!row) { errFrame('completeHumanTodo', `Todo ${m.id} not found`); break; }
          if (backend.rejectCompletes) { errFrame('completeHumanTodo', 'fixture: complete rejected'); break; }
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
        case 'forwardTodoToSpider': {
          const row = findRow(m.id);
          if (!row) { errFrame('forwardTodoToSpider', `Todo ${m.id} not found`); break; }
          row.forwardedToSessionId = String(m.targetSessionId || SID);
          row.forwardedToLabel = 'Spider · 默认 Bot';
          row.forwardedAt = Date.now();
          send({ type: 'humanTodoUpdated', item: row });
          break;
        }
        default: break;
      }
    });
  });

  await page.goto('http://localhost:1/');
  await page.waitForFunction(async (rootSid) => {
    const s = (await import('/js/state.js')).default;
    return s.activeSessionId === rootSid && s.ws && s.ws.readyState === 1;
  }, SID, { timeout: 20000 });

  const store = () => page.evaluate(async () => {
    const { todoStore } = await import('/js/todoStore.js');
    return {
      dataSource: todoStore.dataSource,
      openCount: todoStore.openCount(),
      overdueCount: todoStore.overdueCount(),
      completedCount: todoStore.completedCount(),
      tags: todoStore.tags.map((t) => t.name),
      rows: todoStore.visibleItems().map((x) => ({
        id: x.id, title: x.title, priority: x.priority, due: x.due,
        tag: (todoStore.tagById(x.tagId) || {}).name || null,
      })),
      all: todoStore.allItems().map((x) => ({ id: x.id, completed: x.completed, completedAt: x.completedAt })),
      persistence: todoStore.persistence,
    };
  });

  return {
    captured,
    errors,
    store,
    backend,
    sendFrame: (obj) => send(obj),
    /** 等真源回执落到内存（不禁用 sleep：Playwright 的轮询断言）。 */
    waitRows: (n) => page.waitForFunction(async (want) => {
      const { todoStore } = await import('/js/todoStore.js');
      return todoStore.visibleItems().length === want;
    }, n, { timeout: 8000 }),
    page,
  };
}

const frames = (captured, type) => captured.filter((f) => f.type === type);

/** 桌面四色方块面导航：展开胶囊 → 点「全部」方块进清单视图。 */
async function openDesktopAllList(page) {
  await page.locator('#todo-island .tfl-capsule').click();
  await page.waitForSelector('#todo-island .td-grid', { timeout: 5000 });
  await page.locator('#todo-island .td-card-all').click();
  await page.waitForSelector('#todo-island .v2-row', { timeout: 5000 });
}

test('Ask 待办自由文本覆盖先选预设', async ({ page }) => {
  await bootApp(page);
  await page.evaluate(async () => {
    const pending = await import('/js/askPending.js');
    const { buildAskQuestionCard } = await import('/js/askTodoQuestion.js');
    const frames = [];
    pending.startPendingAskSync((frame) => frames.push(frame));
    const entry = { requestId: 'ask-free-test', sessionId: 'todo-store-root', items: [{ question: '选择', options: [{ label: '甲' }], allowOther: true }] };
    pending.notePendingAsk(entry);
    const card = buildAskQuestionCard(entry);
    document.body.append(card);
    card.querySelector('.ask-todo-opt').click();
    const input = card.querySelector('.ask-todo-other');
    input.value = '自由答案';
    input.dispatchEvent(new Event('input', { bubbles: true }));
    window.__askEvidenceFrames = frames;
  });
  await shot(page, 'ask-other-before-submit');
  await page.locator('.ask-todo-submit').click();
  const result = await page.evaluate(() => window.__askEvidenceFrames.find((f) => f.type === 'askUserAnswer'));
  expect(result.answers).toEqual(['自由答案']);
  await shot(page, 'ask-other-submitted');
});

test('桌面详情面完成待办：completeHumanTodo 帧（全库 id 寻址）+ 行退场收敛', async ({ page }) => {
  // 重锚说明（旧案「桌面决策选项作答后完成并移除」）：问答留在对话面（现行口径）、
  // HumanTodo 无 decision ⇒ 桌面面的完成闭环落详情面：在编值可见 → 标记完成 →
  // 帧 + 乐观退场 + 回执收敛。决策门控/作答由 ask-todo-lifecycle spec 继续把守。
  const h = await bootApp(page);
  await h.waitRows(4);
  await openDesktopAllList(page);
  // 行在场（.v2-row = 四色方块体系的清单行）。
  const row = page.locator('#todo-island .v2-row[data-todo-id="t4"]');
  await expect(row).toHaveCount(1);
  // 点行进详情：在编值可见（标题/备注/截止预填真源值）。
  await row.locator('[data-td="open-item"]').click();
  const title = page.locator('#td-detail-title');
  await expect(title).toHaveValue('待办四：设计稿第二批意见');
  await expect(page.locator('#td-detail-notes')).toHaveValue('确认桌面端四色方块与手机端列表逐项对齐。');
  await shot(page, 'desktop-detail-values');
  // 详情面「标记完成」⇒ 帧面 = {type, id}（全库寻址，帧不带 sessionId）。
  await page.locator('#todo-island [data-td="todo-toggle"][data-id="t4"]').click();
  await expect.poll(() => frames(h.captured, 'completeHumanTodo')).toEqual([{ type: 'completeHumanTodo', id: 't4' }]);
  await shot(page, 'desktop-detail-completed');
  // 回执收敛：可见面退场 + 后端真值完成。
  await expect.poll(async () => (await h.store()).rows.some((r) => r.id === 't4')).toBe(false);
  await expect.poll(() => h.backend.rows.find((r) => r.id === 't4')?.completed).toBe(true);
  expect(h.errors).toEqual([]);
});

test('直接完成普通待办会发送帧并移除行（桌面清单圆钮）', async ({ page }) => {
  const h = await bootApp(page);
  await h.waitRows(4);
  await openDesktopAllList(page);
  const row = page.locator('#todo-island .v2-row[data-todo-id="t4"]');
  await row.locator('.v2-check[data-id="t4"]').click();
  await expect.poll(() => frames(h.captured, 'completeHumanTodo')).toEqual([{ type: 'completeHumanTodo', id: 't4' }]);
  await expect(row).toHaveCount(0);
  expect(h.backend.rows.find((r) => r.id === 't4')?.completed).toBe(true);
  await h.waitRows(3);
  expect(h.errors).toEqual([]);
});

test('完成被服务端拒绝 ⇒ 出声报错 + 刷新恢复待办（不静默吞）', async ({ page }) => {
  // 重锚说明（旧案「未作答决策提示选择且后端拒绝后恢复待办」）：完成门控已随
  // decision 概念退出 HumanTodo 面；「拒绝 ⇒ 恢复」的意图改由完成拒绝腿把守。
  await page.emulateMedia({ reducedMotion: 'reduce' });
  const h = await bootApp(page);
  await h.waitRows(4);
  await openDesktopAllList(page);
  h.backend.rejectCompletes = true;
  const row = page.locator('#todo-island .v2-row[data-todo-id="t4"]');
  await row.locator('.v2-check[data-id="t4"]').click();
  // 服务端回 error{msgType:'completeHumanTodo'}：本地乐观态被刷新纠回，行仍在。
  await expect.poll(() => frames(h.captured, 'completeHumanTodo').length).toBe(1);
  await expect.poll(() => h.errors.join('\n')).toContain('server rejected completeHumanTodo');
  await expect(row).toHaveCount(1);
  expect(h.backend.rows.find((r) => r.id === 't4')?.completed ?? false).toBe(false);
  await shot(page, 'desktop-restore-after-reject');
  // 放行后重试：同一条完成链路走通（帧 + 退场 + 真值收敛）。
  h.backend.rejectCompletes = false;
  await row.locator('.v2-check[data-id="t4"]').click();
  await expect.poll(() => frames(h.captured, 'completeHumanTodo').length).toBe(2);
  await expect(row).toHaveCount(0);
  await expect.poll(() => h.backend.rows.find((r) => r.id === 't4')?.completed).toBe(true);
});

test('已归档行可直接再完成（幂等 completedAt）且不回可见面', async ({ page }) => {
  // 重锚说明（旧案「已作答决策仍可直接完成」）：「已处置的行不挡完成」的意图落
  // 在归档幂等上——completed:true 行可再发 completeHumanTodo 且 completedAt 不被
  // 推移；归档行恒不回可见面，撤销只对显式 uncomplete 生效。
  const h = await bootApp(page);
  await h.waitRows(4);
  const archived = h.backend.rows.find((r) => r.id === 't5');
  // 归档行不在可见面，但已完成计数计入。
  let s = await h.store();
  expect(s.rows.some((r) => r.id === 't5')).toBe(false);
  expect(s.completedCount).toBe(1);
  expect(s.all.find((x) => x.id === 't5')?.completedAt).toBe(archived.completedAt);
  // 对归档行再发完成：帧出、真值幂等（completedAt 沿用首次）。
  await page.evaluate(async () => (await import('/js/todoStore.js')).todoStore.completeItem('t5'));
  await expect.poll(() => frames(h.captured, 'completeHumanTodo')).toEqual([{ type: 'completeHumanTodo', id: 't5' }]);
  await expect.poll(async () => (await h.store()).all.find((x) => x.id === 't5')?.completedAt).toBe(archived.completedAt);
  expect((await h.store()).rows.some((r) => r.id === 't5')).toBe(false);
  // 未完成行照常可完成 + 撤销；归档行不受牵连。
  await page.evaluate(async () => (await import('/js/todoStore.js')).todoStore.completeItem('t4'));
  await expect.poll(async () => (await h.store()).completedCount).toBe(2);
  await page.evaluate(async () => (await import('/js/todoStore.js')).todoStore.uncompleteItem('t4'));
  await expect.poll(async () => (await h.store()).completedCount).toBe(1);
  expect((await h.store()).rows.some((r) => r.id === 't4')).toBe(true);
  expect((await h.store()).all.find((x) => x.id === 't5')?.completed).toBe(true);
  expect(h.errors).toEqual([]);
});

test('移动列表完成待办：completeHumanTodo 帧 + 行退场（.ta-* 面）', async ({ page }) => {
  // 重锚说明（旧案「移动列表决策选项作答后完成并移除」）：手机列表的决策作答面
  // 已随协议退出；移动闭环 = 空心圆打卡 ⇒ completeHumanTodo ⇒ 行退场。
  await page.setViewportSize({ width: 375, height: 812 });
  const h = await bootApp(page);
  await h.waitRows(4);
  await page.evaluate(async () => (await import('/js/mobile/navController.js')).pushPage('todo-apple-list'));
  const panel = page.locator('.mobile-page[data-page="todo-apple-list"]');
  const mobileRow = panel.locator('.ta-item').filter({ hasText: '待办四' });
  await expect(mobileRow).toHaveCount(1);
  await shot(page, 'mobile-before-complete');
  await mobileRow.locator('.ta-check').click();
  await expect.poll(() => frames(h.captured, 'completeHumanTodo')).toEqual([{ type: 'completeHumanTodo', id: 't4' }]);
  await expect(panel.locator('.ta-item-body', { hasText: '待办四' })).toHaveCount(0);
  await shot(page, 'mobile-completed');
  await expect.poll(() => h.backend.rows.find((r) => r.id === 't4')?.completed).toBe(true);
  expect(h.errors).toEqual([]);
});

test('旧待办隐藏决策卡结构化内容，普通待办仍显示', async ({ page }) => {
  // 兼容腿保留：scheduledTaskList 兼容路径上 __decision_card_mvp__ 行仍被
  // isTodoRow 挡在镜像摊外（结构化载荷不裸显、不误写）。
  const h = await bootApp(page);
  await h.waitRows(4);
  h.backend.rows = [
    { id: 'decision', kind: 'todo', sessionId: SID, project: '__decision_card_mvp__', name: '卡', detail: '{"summary":"secret-json"}', content: '{"summary":"secret-json"}' },
    { id: 'normal', kind: 'todo', sessionId: SID, content: '普通待办' },
  ];
  h.sendFrame({ type: 'scheduledTaskList', sessionId: SID, scope: 'all', tasks: h.backend.rows });
  await h.waitRows(1);
  const rows = await page.evaluate(async () => (await import('/js/todoStore.js')).todoStore.allItems());
  // 决策卡行被挡（不入镜像摊）；普通待办在（归档影子行不算可见面）。
  expect(rows.filter((r) => !r.completed).map(row => row.id)).toEqual(['normal']);
  expect(JSON.stringify(rows)).not.toContain('secret-json');
});

test('他端已删的行不可静默寻址：完成缺失行 ⇒ error 帧出声 + 刷新收敛', async ({ page }) => {
  // 重锚说明（旧案「null 来源不回填当前会话且不可错误寻址」）：HumanTodo 全库按
  // id 寻址、无 sessionId 概念；「不可错误寻址」的现行不变量 = 消亡行的寻址必须
  // 出声（error 帧 + console.error）并收敛到服务端真值，绝不静默成功。
  const h = await bootApp(page);
  await h.waitRows(4);
  // 他端静默删掉 t3（无广播帧）：本地镜像摊仍持有该行。
  h.backend.rows = h.backend.rows.filter((r) => r.id !== 't3');
  await page.evaluate(async () => (await import('/js/todoStore.js')).todoStore.completeItem('t3'));
  // 帧已发（不静默抑制）；服务端报缺失；本地出声并收敛（行退场）。
  await expect.poll(() => frames(h.captured, 'completeHumanTodo')).toEqual([{ type: 'completeHumanTodo', id: 't3' }]);
  await expect.poll(() => h.errors.join('\n')).toContain('server rejected completeHumanTodo');
  await expect.poll(async () => (await h.store()).rows.some((r) => r.id === 't3')).toBe(false);
  expect(h.backend.rows.some((r) => r.id === 't3')).toBe(false);
});

test('详情编辑：在编值可见，保存 ⇒ 独立 updateHumanTodo patch 帧', async ({ page }) => {
  // 重锚说明（旧案「creation zone …correction sends a separate frame」）：HumanTodo
  // 的 dueAt 是裸毫秒、无时区面；「编辑器可见真值 + 纠正走独立帧」的意图落在
  // 详情面：标题可见 + 截止改「明天」+ 保存 ⇒ 帧只带变化字段（title/dueAt）。
  const h = await bootApp(page);
  await h.waitRows(4);
  await openDesktopAllList(page);
  const row = page.locator('#todo-island .v2-row[data-todo-id="t4"]');
  await row.locator('[data-td="open-item"]').click();
  const title = page.locator('#td-detail-title');
  await expect(title).toHaveValue('待办四：设计稿第二批意见');
  // 截止行显示当前真值（格式化档：今天/明天 HH:MM）。
  await expect(page.locator('.td-detail-form')).toContainText('截止时间（');
  await shot(page, 'detail-editor-values');
  // 截止改「明天」+ 改标题 ⇒ 保存（预设点击会重建输入框，改值必须在最后一拍）。
  const tomorrowDue = await page.evaluate(() => {
    const n = new Date();
    return new Date(n.getFullYear(), n.getMonth(), n.getDate() + 1, 10, 0, 0, 0).getTime();
  });
  await page.locator('#todo-island [data-td="detail-due"][data-preset="tomorrow"]').click();
  await title.fill('待办四（改名）');
  await page.locator('#todo-island [data-td="detail-save"]').click();
  // 独立 patch 帧：只带变化字段（notes/listName 未动 ⇒ 键缺席）。
  await expect.poll(() => frames(h.captured, 'updateHumanTodo')).toEqual([
    { type: 'updateHumanTodo', id: 't4', title: '待办四（改名）', dueAt: tomorrowDue },
  ]);
  await shot(page, 'detail-saved');
  // 回执收敛：清单行显示新标题，后端真值同步。
  await expect(page.locator('#todo-island .v2-row[data-todo-id="t4"]')).toContainText('待办四（改名）');
  await expect.poll(() => h.backend.rows.find((r) => r.id === 't4')?.title).toBe('待办四（改名）');
  expect(h.errors).toEqual([]);
});

test('① 首次挂载惰性拉真源：listHumanTodos/listEventTasks 一发 + 回执落渲染面（排序按后端字段，chips 行序不参与）', async ({ page }) => {
  const h = await bootApp(page);
  // 零用户操作：等待回执落库（惰性首拉发生在渲染层挂载 subscribe 时）。
  await h.waitRows(4);

  const pulls = frames(h.captured, 'listHumanTodos');
  expect(pulls.length).toBeGreaterThanOrEqual(1);
  expect(pulls[0]).toEqual({ type: 'listHumanTodos', includeCompleted: true });
  // EventTask 帧随首拉同发（自动任务真源腿）。
  expect(frames(h.captured, 'listEventTasks').length).toBeGreaterThanOrEqual(1);

  const s = await h.store();
  expect(s.dataSource).toBe('backend');
  // 5 条人建待办按后端字段序复算（dueAt 升序；HumanTodo 无 priority ⇒ 全 0）。
  expect(s.rows.map((r) => r.id)).toEqual(['t2', 't4', 't1', 't3']);
  expect(s.rows.map((r) => r.title)).toEqual(['待办二：缴房租', '待办四：设计稿第二批意见', '待办一：修登录态过期提示', '待办三：读设计中的设计']);
  // tagId = 后端 listName 的本地投影（后端无 tag 实体）。
  expect(s.rows.map((r) => r.tag)).toEqual(['生活', '生活', '工作', '默认']);
  expect(s.tags.sort()).toEqual(['工作', '生活', '默认']);
  expect(s.openCount).toBe(4);
  expect(s.overdueCount).toBe(1);       // t2 dueAt 已过
  expect(s.completedCount).toBe(1);     // t5 归档
  // 806d45c51: notes aliases durable detail; persistence declares the canonical key.
  expect(s.persistence.notes).toBeUndefined();
  expect(s.persistence.detail).toBe('detail');

  // 反转 chips 行序后行序**不变** ⇒ 真源面没有任何"只有前端知道"的顺序。
  await page.evaluate(async () => {
    const { todoStore } = await import('/js/todoStore.js');
    const ids = todoStore.tags.map((t) => t.id);
    if (ids.length >= 2) todoStore.reorderTag(ids[0], ids[1]);
  });
  const after = await h.store();
  expect(after.rows.map((r) => r.id)).toEqual(['t2', 't4', 't1', 't3']);

  // 显式 refresh ⇒ 再发一帧同形清单请求（回执整表替换收敛）。
  await page.evaluate(async () => {
    const { todoStore } = await import('/js/todoStore.js');
    todoStore.refresh();
  });
  await expect.poll(() => frames(h.captured, 'listHumanTodos').length).toBeGreaterThanOrEqual(2);
  expect(frames(h.captured, 'listHumanTodos')[1]).toEqual({ type: 'listHumanTodos', includeCompleted: true });
  expect(h.errors).toEqual([]);
});

test('② completeItem ⇒ completeHumanTodo 帧（全库 id 寻址）+ 乐观退场 + 回执收敛 + uncomplete 回退', async ({ page }) => {
  const h = await bootApp(page);
  await h.waitRows(4);
  const before = frames(h.captured, 'completeHumanTodo').length;
  expect(before).toBe(0);

  // 乐观更新：行立刻从可见面退场（不等回执）。
  await page.evaluate(async () => {
    const { todoStore } = await import('/js/todoStore.js');
    todoStore.completeItem('t2');
  });
  let s = await h.store();
  expect(s.rows.some((r) => r.id === 't2')).toBe(false);
  expect(s.openCount).toBe(3);

  // 帧面 = {type, id}：全库寻址（帧不带 sessionId）。
  await expect.poll(() => frames(h.captured, 'completeHumanTodo').length).toBe(before + 1);
  expect(frames(h.captured, 'completeHumanTodo').at(-1)).toEqual({ type: 'completeHumanTodo', id: 't2' });

  // 回执收敛（humanTodoUpdated + 去抖刷新）后仍是 3 条，逾期计数随 t2 退场归零。
  await page.waitForTimeout(600);
  s = await h.store();
  expect(s.rows.map((r) => r.id)).toEqual(['t4', 't1', 't3']);
  expect(s.overdueCount).toBe(0);
  expect(h.backend.rows.find((r) => r.id === 't2')?.completed).toBe(true);

  // 取消完成：行回到可见面，帧同形。
  const beforeUndo = frames(h.captured, 'uncompleteHumanTodo').length;
  await page.evaluate(async () => {
    const { todoStore } = await import('/js/todoStore.js');
    todoStore.uncompleteItem('t2');
  });
  await expect.poll(() => frames(h.captured, 'uncompleteHumanTodo').length).toBe(beforeUndo + 1);
  expect(frames(h.captured, 'uncompleteHumanTodo').at(-1)).toEqual({ type: 'uncompleteHumanTodo', id: 't2' });
  await h.waitRows(4);
  s = await h.store();
  expect(s.rows.some((r) => r.id === 't2')).toBe(true);
  expect(s.openCount).toBe(4);
  expect(h.errors).toEqual([]);
});

test('③ updateItem(title/notes) ⇒ updateHumanTodo 字段级 patch（priority 零帧）；新建 ⇒ createHumanTodo；删除 ⇒ deleteHumanTodo', async ({ page }) => {
  const h = await bootApp(page);
  await h.waitRows(4);

  // priority patch：HumanTodo 无 priority ⇒ 本地显示态、零写帧（诚实申报）。
  await page.evaluate(async () => {
    const { todoStore } = await import('/js/todoStore.js');
    todoStore.updateItem('t3', { priority: 3 });
  });
  await page.waitForTimeout(300);
  expect(frames(h.captured, 'updateHumanTodo')).toEqual([]);

  // 标题 patch：帧只带变化字段。
  await page.evaluate(async () => {
    const { todoStore } = await import('/js/todoStore.js');
    todoStore.updateItem('t1', { title: '待办一（改名）' });
  });
  await expect.poll(() => frames(h.captured, 'updateHumanTodo').length).toBe(1);
  expect(frames(h.captured, 'updateHumanTodo').at(-1)).toEqual({ type: 'updateHumanTodo', id: 't1', title: '待办一（改名）' });
  await expect.poll(async () => (await h.store()).rows.find((r) => r.id === 't1')?.title).toBe('待办一（改名）');

  // notes（detail 兼容别名）patch：独立 patch 帧。
  await page.evaluate(async () => {
    const { todoStore } = await import('/js/todoStore.js');
    todoStore.updateItem('t1', { notes: '本地备注' });
  });
  await expect.poll(() => frames(h.captured, 'updateHumanTodo').length).toBe(2);
  expect(frames(h.captured, 'updateHumanTodo').at(-1)).toEqual({ type: 'updateHumanTodo', id: 't1', notes: '本地备注' });
  await expect.poll(() => h.backend.rows.find((r) => r.id === 't1')?.notes).toBe('本地备注');

  // 新建：title + listName（tagId → listName 投影）；priority 不上帧。
  await page.evaluate(async () => {
    const { todoStore } = await import('/js/todoStore.js');
    const tagId = todoStore.tags.find((t) => t.name === '工作')?.id ?? null;
    todoStore.createItem({ tagId, title: '新待办：从适配器创建', priority: 2 });
  });
  await expect.poll(() => frames(h.captured, 'createHumanTodo').length).toBe(1);
  expect(frames(h.captured, 'createHumanTodo')[0]).toEqual({ type: 'createHumanTodo', title: '新待办：从适配器创建', listName: '工作' });

  // 回执收敛：乐观 tmp 行被服务端行替换（不重不漏）。
  await expect.poll(async () => (await h.store()).rows.filter((r) => r.title === '新待办：从适配器创建').length).toBe(1);
  await expect.poll(async () => (await h.store()).rows.some((r) => r.id.startsWith('srv-'))).toBe(true);

  // 物理删除。
  await page.evaluate(async () => {
    const { todoStore } = await import('/js/todoStore.js');
    todoStore.removeItem('t3');
  });
  await expect.poll(() => frames(h.captured, 'deleteHumanTodo')).toEqual([{ type: 'deleteHumanTodo', id: 't3' }]);
  await page.waitForTimeout(600);
  const s = await h.store();
  expect(s.rows.some((r) => r.id === 't3')).toBe(false);
  expect(h.backend.rows.some((r) => r.id === 't3')).toBe(false);
  expect(h.errors).toEqual([]);
});

test('④ 服务端回执（humanTodoUpdated / humanTodoList）⇒ 可见面收敛（零用户操作）', async ({ page }) => {
  const h = await bootApp(page);
  await h.waitRows(4);

  // (a) humanTodoUpdated：把 t3 的 dueAt 提到最早（早于逾期行 t2 的 -3h）⇒ 排序面重排。
  //     夹具后端的状态先跟着变（真后端广播即状态，否则后续清单回执会把行还原，
  //     测出来的就不是收敛而是夹具自相矛盾）。
  const t3 = h.backend.rows.find((r) => r.id === 't3');
  t3.dueAt = T0 - 4 * H;
  t3.updatedAt = Date.now();
  h.sendFrame({ type: 'humanTodoUpdated', item: { ...t3 } });
  await expect.poll(async () => (await h.store()).rows.map((r) => r.id)).toContain('t3');
  await expect.poll(async () => (await h.store()).rows[0].id).toBe('t3');

  // (b) humanTodoUpdated（completed）：行从可见面退场（真源广播驱动，不靠本地写口）。
  const t1 = h.backend.rows.find((r) => r.id === 't1');
  t1.completed = true;
  t1.completedAt = Date.now();
  h.sendFrame({ type: 'humanTodoUpdated', item: { ...t1 } });
  await expect.poll(async () => (await h.store()).rows.some((r) => r.id === 't1')).toBe(false);
  await page.waitForTimeout(600);   // 越过可能的后置刷新，确认收敛不是瞬态
  expect((await h.store()).rows.some((r) => r.id === 't1')).toBe(false);

  // (c) humanTodoList 清单回执整表替换（他端改动/重连后的一次全量）。
  h.sendFrame({ type: 'humanTodoList', items: [
    { id: 'solo', title: '回执替换后的唯一行', notes: null, listName: '默认', dueAt: T0 + 5 * H, completed: false, completedAt: null, pinned: false, createdAt: T0, updatedAt: T0 },
  ] });
  await expect.poll(async () => (await h.store()).rows.length).toBe(1);
  const s = await h.store();
  expect(s.rows[0].title).toBe('回执替换后的唯一行');
  expect(h.errors).toEqual([]);
});

test('⑤ __seed 测试缝不破：夹具数据注入仍可用（旧排序语义 + dataSource=fixture + 零写帧），__live 回真源', async ({ page }) => {
  const h = await bootApp(page);
  await h.waitRows(4);
  const writeTypes = ['createHumanTodo', 'updateHumanTodo', 'completeHumanTodo', 'uncompleteHumanTodo', 'deleteHumanTodo', 'forwardTodoToSpider'];
  const writesBefore = h.captured.filter((f) => writeTypes.includes(f.type)).length;

  const seeded = await page.evaluate(async (now) => {
    const m = await import('/js/todoStore.js');
    const H = 3600_000;
    m.todoStore.__seed({
      tagList: [
        { id: 'tag-work', name: '工作', color: m.TAG_COLOR_PRESETS[5] },
        { id: 'tag-life', name: '生活', color: m.TAG_COLOR_PRESETS[3] },
      ],
      itemList: [
        { id: 'i-1', tagId: 'tag-work', title: '夹具甲', notes: '', due: now + 2 * H, priority: 3, createdAt: now - 26 * H },
        { id: 'i-2', tagId: 'tag-life', title: '夹具乙', notes: '', due: now - 3 * H, priority: 3, createdAt: now - 50 * H },
        { id: 'i-3', tagId: 'tag-work', title: '夹具丙', notes: '', due: now + 26 * H, priority: 2, createdAt: now - 20 * H },
      ],
    });
    return {
      dataSource: m.todoStore.dataSource,
      rows: m.todoStore.visibleItems().map((x) => x.id),
      open: m.todoStore.openCount(),
      overdue: m.todoStore.overdueCount(),
    };
  }, T0);

  expect(seeded.dataSource).toBe('fixture');
  expect(seeded.open).toBe(3);
  expect(seeded.overdue).toBe(1);
  // 夹具面保留旧排序语义（All 视图 = 重要度降序 → chips 行序 → 截止）：
  // i-1（工作，chips 首位）在 i-2（生活）之前。
  expect(seeded.rows).toEqual(['i-1', 'i-2', 'i-3']);

  // 夹具模式下写口零帧（既有 shots 数据注入腿不受真源写帧污染）。
  await page.evaluate(async () => {
    const m = await import('/js/todoStore.js');
    m.todoStore.updateItem('i-3', { priority: 1 });
    m.todoStore.completeItem('i-2');
  });
  await page.waitForTimeout(300);
  const writesAfter = h.captured.filter((f) => writeTypes.includes(f.type)).length;
  expect(writesAfter).toBe(writesBefore);

  // 显式回真源：重新拉回后端清单，夹具被真源覆盖。
  await page.evaluate(async () => {
    const m = await import('/js/todoStore.js');
    m.todoStore.__live();
  });
  await h.waitRows(4);
  const s = await h.store();
  expect(s.dataSource).toBe('backend');
  expect(s.rows.map((r) => r.id)).toEqual(['t2', 't4', 't1', 't3']);
  expect(h.errors).toEqual([]);
});

test('⑥ 服务端显式拒绝 ⇒ 回滚 + console.error（不静默吞）', async ({ page }) => {
  const h = await bootApp(page);
  await h.waitRows(4);
  h.backend.rejectCreates = true;

  await page.evaluate(async () => {
    const { todoStore } = await import('/js/todoStore.js');
    todoStore.createItem({ tagId: null, title: '会被服务端拒的待办', priority: 1 });
  });
  await expect.poll(() => frames(h.captured, 'createHumanTodo').length).toBe(1);
  expect(frames(h.captured, 'createHumanTodo')[0]).toEqual({ type: 'createHumanTodo', title: '会被服务端拒的待办', listName: '默认' });
  // 服务端回 error{msgType:'createHumanTodo'}：乐观行必须撤回，错误必须出声。
  await expect.poll(async () => (await h.store()).rows.some((r) => r.title === '会被服务端拒的待办')).toBe(false);
  await expect.poll(() => h.errors.length).toBeGreaterThanOrEqual(1);
  expect(h.errors.join('\n')).toContain('server rejected createHumanTodo');
  expect(h.backend.rows.some((r) => r.title === '会被服务端拒的待办')).toBe(false);
});
