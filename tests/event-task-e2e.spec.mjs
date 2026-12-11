// event-task-e2e.spec.mjs — S4 自动任务端到端 UI 验收（E2E-8：建任务 → 立即触发 → 启停 → 删除）
// Run: npx playwright test tests/event-task-e2e.spec.mjs --workers=1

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
const SID = 'event-task-e2e-root';

async function bootAutoTaskApp(page, { viewport = { width: 1280, height: 800 }, colorScheme = 'light' } = {}) {
  await page.emulateMedia({ colorScheme });
  await page.setViewportSize(viewport);
  await page.addInitScript((scheme) => {
    localStorage.setItem('nebflow_token', 'e2e-token');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('nebflow_theme', scheme);
  }, colorScheme);

  const captured = [];
  let live = null;
  let seq = 0;
  const backend = { tasks: [] };
  const send = (obj) => live && live.send(JSON.stringify(obj));

  await page.route('**/*', (route) => {
    const url = new URL(route.request().url());
    let p = decodeURIComponent(url.pathname);
    if (p === '/') p = '/index.html';
    if (p.startsWith('/api/')) {
      if (p === '/api/sessions') {
        return route.fulfill({
          status: 200,
          contentType: 'application/json',
          body: JSON.stringify({ sessions: [{ id: SID, name: 'root', agentName: 'Nebula' }], activeId: SID }),
        });
      }
      if (p === '/api/daemons') {
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ daemons: [] }) });
      }
      return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
    }
    const file = normalize(join(WEB, p));
    if (!file.startsWith(WEB)) return route.fulfill({ status: 403, body: 'forbidden' });
    try {
      return route.fulfill({
        status: 200,
        contentType: MIME[extname(file)] || 'application/octet-stream',
        body: readFileSync(file),
      });
    } catch {
      return route.fulfill({ status: 404, body: 'not found' });
    }
  });

  await page.routeWebSocket(/\/ws/, (ws) => {
    live = ws;
    const sendConfig = () => ws.send(JSON.stringify({ type: 'configData', config: '{}', configured: true, onboarding: 'done' }));
    const sendSessions = () => ws.send(JSON.stringify({
      type: 'sessionList',
      sessions: [{ id: SID, name: 'root', agentName: 'Nebula' }],
      folders: [],
      activeId: SID,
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
        case 'getPendingAsks':
          ws.send(JSON.stringify({ type: 'pendingAsksSnapshot', asks: [] }));
          break;
        case 'listEventTasks':
          send({ type: 'eventTaskList', tasks: backend.tasks });
          break;
        case 'previewEventTask': {
          const expr = String(m.cron || m.originalInput || '').trim();
          const parts = expr.split(/\s+/).filter(Boolean);
          if (parts.length === 5 && !parts[0].includes('99')) {
            const base = Date.now() + 60_000;
            send({
              type: 'eventTaskPreview',
              originalInput: expr,
              cron: expr,
              triggerAt: base,
              nextTriggers: [base, base + 60_000, base + 120_000],
              timeZone: m.timeZone || 'Asia/Shanghai',
            });
          } else {
            send({
              type: 'eventTaskFormFallback',
              originalInput: expr,
              error: 'Invalid cron expression',
            });
          }
          break;
        }
        case 'createEventTask': {
          const now = Date.now();
          const triggerSpec = m.triggerSpec || (m.cron
            ? { type: 'scheduled', triggerAt: now + 60_000, repeat: null, cron: m.cron }
            : { type: 'scheduled', triggerAt: now + 3600_000, repeat: m.repeat || null });
          const task = {
            id: `ev-ui-${++seq}`,
            title: m.title || m.content,
            content: m.content,
            kind: m.kind || 'scheduled',
            status: 'running',
            targetSessionId: SID,
            triggerSpec,
            nextTriggerAt: triggerSpec.triggerAt,
            createdAt: now,
            updatedAt: now,
          };
          backend.tasks.push(task);
          send({ type: 'eventTaskCreated', task });
          send({ type: 'eventTaskList', tasks: backend.tasks });
          break;
        }
        case 'fireEventTaskNow': {
          const t = backend.tasks.find((x) => x.id === m.id);
          if (t) {
            t.lastFiredAt = Date.now();
            t.lastResultSummary = '已立即转发至 Bot 会话';
            t.updatedAt = Date.now();
            send({ type: 'eventTaskUpdated', task: t });
            send({ type: 'eventTaskList', tasks: backend.tasks });
          }
          break;
        }
        case 'toggleEventTask': {
          const t = backend.tasks.find((x) => x.id === m.id);
          if (t) {
            t.status = t.status === 'running' ? 'paused' : 'running';
            t.updatedAt = Date.now();
            send({ type: 'eventTaskUpdated', task: t });
            send({ type: 'eventTaskList', tasks: backend.tasks });
          }
          break;
        }
        case 'deleteEventTask': {
          backend.tasks = backend.tasks.filter((x) => x.id !== m.id);
          send({ type: 'eventTaskDeleted', id: m.id });
          send({ type: 'eventTaskList', tasks: backend.tasks });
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
  }, SID, { timeout: 15000 });
  return { captured, backend, send: (obj) => send(obj) };
}

test('E2E-8 UI 端到端: 面板建任务 → 立即触发 → 暂停/恢复 → 删除全生命周期', async ({ page }) => {
  const errors = [];
  page.on('pageerror', (e) => errors.push(`pageerror: ${e.message}`));
  const { captured } = await bootAutoTaskApp(page);

  await page.locator('#reminder-btn').click();
  await expect(page.locator('#reminder-panel')).toHaveClass(/open/);
  await page.waitForSelector('#reminder-panel .v2-auto-shell', { timeout: 5000 });

  // 1. 新建任务
  await page.locator('#reminder-panel .auto-task-fab').click();
  await page.locator('#v2-auto-content').fill('Beta3 CI 巡检');
  await page.locator('#reminder-panel [data-auto="save"]').click();

  const row = page.locator('#reminder-panel .v2-row[data-event-id="ev-ui-1"]');
  await expect(row).toBeVisible();
  await expect(row).toContainText('Beta3 CI 巡检');
  expect(captured.some((f) => f.type === 'createEventTask')).toBe(true);

  // 2. 立即触发
  await row.locator('[data-auto="fire"]').click();
  await expect.poll(() => captured.some((f) => f.type === 'fireEventTaskNow' && f.id === 'ev-ui-1')).toBe(true);
  await expect(row).toContainText('已立即转发至 Bot 会话');

  // 3. 暂停 / 恢复 (toggle)
  await row.locator('[data-auto="toggle"]').click();
  await expect.poll(() => captured.some((f) => f.type === 'toggleEventTask' && f.id === 'ev-ui-1')).toBe(true);

  // 4. 删除
  await row.locator('[data-auto="delete"]').click();
  await expect.poll(() => captured.some((f) => f.type === 'deleteEventTask' && f.id === 'ev-ui-1')).toBe(true);
  await expect(row).toHaveCount(0);

  expect(errors).toEqual([]);
});

test('S5 活跃任务角标 + Cron 预览 + 即焚刷新生命周期', async ({ page }) => {
  const errors = [];
  page.on('pageerror', (e) => errors.push(`pageerror: ${e.message}`));
  const { captured, backend, send } = await bootAutoTaskApp(page);

  // 初始 0 个 running 任务：角标隐藏
  await expect(page.locator('#reminder-btn .reminder-badge')).toHaveCount(0);

  // 打开面板，新建 cron 任务并验证预览
  await page.locator('#reminder-btn').click();
  await page.waitForSelector('#reminder-panel .v2-auto-shell', { timeout: 5000 });
  await page.locator('#reminder-panel .auto-task-fab').click();
  await page.locator('#v2-auto-content').fill('每5分钟巡检');
  await page.locator('#reminder-panel [data-auto="repeat"][data-repeat="cron"]').click();
  await page.locator('#v2-auto-when').fill('*/5 * * * *');

  const preview = page.locator('#reminder-panel [data-auto="cron-preview"]');
  await expect(preview).toContainText('下次 3 次：');
  expect(captured.some((f) => f.type === 'previewEventTask')).toBe(true);

  // 保存任务 -> 角标显示 1
  await page.locator('#reminder-panel [data-auto="save"]').click();
  await expect(page.locator('#reminder-btn .reminder-badge')).toHaveText('1');
  await expect(page.locator('#reminder-panel .v2-row[data-event-id="ev-ui-1"]')).toContainText('cron */5 * * * *');

  // 模拟一次性任务完成即焚（服务端清空并广播 eventTasksUpdated）-> 角标消失
  backend.tasks.length = 0;
  send({ type: 'eventTasksUpdated', timestamp: Date.now() });
  await expect(page.locator('#reminder-btn .reminder-badge')).toHaveCount(0);
  await expect(page.locator('#reminder-panel .v2-row')).toHaveCount(0);

  expect(errors).toEqual([]);
});

const EVIDENCE_DIR = join(dirname(fileURLToPath(import.meta.url)), '..', '..', '..', 'tmp', 'task-s5-cron-ephemeral-badge-20261211', 'evidence');

test('S5 实拍取证 1/3: 桌面浅色', async ({ page }) => {
  const { backend, send } = await bootAutoTaskApp(page, { viewport: { width: 1440, height: 900 }, colorScheme: 'light' });
  backend.tasks.push({
    id: 'ev-s5-active',
    title: '工作日报生成',
    content: '每天汇总进展',
    kind: 'scheduled',
    status: 'running',
    targetSessionId: SID,
    triggerSpec: { type: 'scheduled', triggerAt: Date.now() + 300_000, cron: '0 9 * * 1-5' },
    nextTriggerAt: Date.now() + 300_000,
    createdAt: Date.now(),
    updatedAt: Date.now(),
  });
  send({ type: 'eventTaskList', tasks: backend.tasks });
  await expect(page.locator('#reminder-btn .reminder-badge')).toHaveText('1');
  await page.locator('#reminder-btn').click();
  await page.waitForSelector('#reminder-panel .v2-auto-shell', { timeout: 5000 });
  await page.locator('#reminder-panel .auto-task-fab').click();
  await page.locator('#v2-auto-content').fill('定时构建检查');
  await page.locator('#reminder-panel [data-auto="repeat"][data-repeat="cron"]').click();
  await page.locator('#v2-auto-when').fill('*/5 * * * *');
  await expect(page.locator('#reminder-panel [data-auto="cron-preview"]')).toContainText('下次 3 次：');
  await page.screenshot({ path: join(EVIDENCE_DIR, 's5-desktop-light.png') });
});

test('S5 实拍取证 2/3: 桌面深色', async ({ page }) => {
  const { backend, send } = await bootAutoTaskApp(page, { viewport: { width: 1440, height: 900 }, colorScheme: 'dark' });
  backend.tasks.push({
    id: 'ev-s5-active',
    title: '工作日报生成',
    content: '每天汇总进展',
    kind: 'scheduled',
    status: 'running',
    targetSessionId: SID,
    triggerSpec: { type: 'scheduled', triggerAt: Date.now() + 300_000, cron: '0 9 * * 1-5' },
    nextTriggerAt: Date.now() + 300_000,
    createdAt: Date.now(),
    updatedAt: Date.now(),
  });
  send({ type: 'eventTaskList', tasks: backend.tasks });
  await expect(page.locator('#reminder-btn .reminder-badge')).toHaveText('1');
  await page.locator('#reminder-btn').click();
  await page.waitForSelector('#reminder-panel .v2-auto-shell', { timeout: 5000 });
  await page.locator('#reminder-panel .auto-task-fab').click();
  await page.locator('#v2-auto-content').fill('定时构建检查');
  await page.locator('#reminder-panel [data-auto="repeat"][data-repeat="cron"]').click();
  await page.locator('#v2-auto-when').fill('*/5 * * * *');
  await expect(page.locator('#reminder-panel [data-auto="cron-preview"]')).toContainText('下次 3 次：');
  await page.screenshot({ path: join(EVIDENCE_DIR, 's5-desktop-dark.png') });
});

test('S5 实拍取证 3/3: 手机 390px', async ({ page }) => {
  const { backend, send } = await bootAutoTaskApp(page, { viewport: { width: 390, height: 844 }, colorScheme: 'light' });
  await page.evaluate(async () => {
    const { pushPage } = await import('/js/mobile/navController.js');
    pushPage('chat');
    const pill = document.querySelector('#bot-mobile-topbar-pill');
    if (pill instanceof HTMLElement) pill.hidden = false;
  });
  backend.tasks.push({
    id: 'ev-s5-active',
    title: '工作日报生成',
    content: '每天汇总进展',
    kind: 'scheduled',
    status: 'running',
    targetSessionId: SID,
    triggerSpec: { type: 'scheduled', triggerAt: Date.now() + 300_000, cron: '0 9 * * 1-5' },
    nextTriggerAt: Date.now() + 300_000,
    createdAt: Date.now(),
    updatedAt: Date.now(),
  });
  send({ type: 'eventTaskList', tasks: backend.tasks });
  const mobileBadge = page.locator('#bot-mobile-topbar-pill button[data-bot-action="auto-tasks"] .bot-pill-badge');
  await expect(mobileBadge).toBeVisible();
  await expect(mobileBadge).toHaveText('1');
  await page.screenshot({ path: join(EVIDENCE_DIR, 's5-mobile-390.png') });
});
