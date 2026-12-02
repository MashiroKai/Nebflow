// bg-panel-cu-icon.spec.mjs — 后台智能体面板「谁在 CU」行级图标＋#bypass-menu 对齐测试与真实宿主截图
// Run: npx playwright test tests/bg-panel-cu-icon.spec.mjs --workers=1

import { test, expect } from '@playwright/test';
import { mkdirSync, readFileSync } from 'node:fs';
import { join, dirname, extname, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const WEB = join(dirname(fileURLToPath(import.meta.url)), '..', 'src', 'main', 'resources', 'web');
const SHOTS_DIR = process.env.CU_SHOTS_DIR || 'D:/stand-tmp/stand-cu-stage2/shots';
const MIME = {
  '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css',
  '.svg': 'image/svg+xml', '.png': 'image/png', '.ico': 'image/x-icon',
  '.json': 'application/json', '.woff2': 'font/woff2', '.woff': 'font/woff',
  '.ttf': 'font/ttf',
};
const ROOT_SID = 'cu-icon-root-session';
const LIST = '#bg-dropdown .bg-section-agents .bg-dropdown-list';
const ROWS = LIST + ' .bg-task-row';

function agentStartFrame(agentId, name, taskDescription = '') {
  return {
    type: 'agentStart',
    sessionId: ROOT_SID,
    rootSessionId: ROOT_SID,
    agentId,
    nodeSessionId: agentId,
    name,
    taskDescription,
  };
}

async function bootApp(page, { viewport = { width: 1280, height: 800 }, colorScheme = 'light' } = {}) {
  await page.setViewportSize(viewport);
  await page.emulateMedia({ colorScheme });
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
      return route.fulfill({
        status: 200,
        contentType: MIME[extname(file)] || 'application/octet-stream',
        body: readFileSync(file),
      });
    } catch {
      return route.fulfill({ status: 404, body: 'nf' });
    }
  });
  await page.routeWebSocket(/\/ws/, (ws) => {
    const sendConfig = () => ws.send(JSON.stringify({
      type: 'configData',
      config: JSON.stringify({ safetyMode: 'confirm-edits' }),
      configured: true,
      onboarding: 'done',
    }));
    const sendSessions = () => ws.send(JSON.stringify({
      type: 'sessionList',
      sessions: [{ id: ROOT_SID, name: 'CU 监控演示', agentName: 'Nebula' }],
      folders: [],
      activeId: ROOT_SID,
    }));
    sendConfig();
    sendSessions();
    ws.onMessage((raw) => {
      let m; try { m = JSON.parse(raw); } catch { return; }
      if (m.type === 'getConfig') sendConfig();
      else if (m.type === 'getSessions' || m.type === 'listSessions') sendSessions();
      else if (m.type === 'getHistory') {
        ws.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0 }));
      }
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

async function openDesktopBgPanel(page) {
  await page.waitForSelector('#bgagent-indicator:not(.hidden)', { timeout: 8000 });
  await page.click('#bgagent-indicator');
  await page.waitForSelector('#bg-dropdown:not(.hidden)', { timeout: 8000 });
  await page.waitForTimeout(200);
}

async function openMobileBgPanel(page) {
  await page.waitForSelector('[data-dock="workbench"]', { timeout: 8000 });
  await page.click('[data-dock="workbench"]');
  await page.waitForSelector('[data-hub-page="background"]', { timeout: 8000 });
  await page.click('[data-hub-page="background"]');
  await page.waitForSelector('#bg-dropdown .bg-section-agents .bg-task-row', { timeout: 8000 });
  await page.waitForTimeout(250);
}

async function seedTwoAgents(page) {
  await inject(page, agentStartFrame('agent-cu-1', '桌面操作员', '在记事本中填写配置'));
  await inject(page, agentStartFrame('agent-bash-2', '代码巡检员', '检查测试日志'));
  await inject(page, {
    type: 'agentToolStart',
    sessionId: ROOT_SID,
    rootSessionId: ROOT_SID,
    agentId: 'agent-cu-1',
    label: 'desktop_click(app="notepad", x=240, y=180)',
  });
  await inject(page, {
    type: 'agentToolStart',
    sessionId: ROOT_SID,
    rootSessionId: ROOT_SID,
    agentId: 'agent-bash-2',
    label: 'Bash(sbt test)',
  });
}

test('T1-T3: CU 行级图标置位出现、清位消失、冻结与退出不残留（桌面 + 非交互）', async ({ page }) => {
  await bootApp(page, { viewport: { width: 1280, height: 800 }, colorScheme: 'light' });
  await seedTwoAgents(page);
  await openDesktopBgPanel(page);

  const cuRow = page.locator(`${ROWS}[data-bg-key="agent-cu-1"]`);
  const bashRow = page.locator(`${ROWS}[data-bg-key="agent-bash-2"]`);
  await expect(cuRow).toHaveCount(1);
  await expect(bashRow).toHaveCount(1);

  // T1: 置位 → 图标出现；非 CU 行无图标；悬停文字「正在操作电脑」；无点击交互
  const cuIcon = cuRow.locator('.bg-row-cu');
  await expect(cuIcon).toHaveCount(1);
  await expect(cuIcon).toHaveAttribute('title', '正在操作电脑');
  await expect(cuIcon).toHaveAttribute('aria-label', '正在操作电脑');
  await expect(cuIcon).toHaveAttribute('role', 'img');
  await expect(cuIcon.locator('button, a, [tabindex]')).toHaveCount(0);
  await expect(bashRow.locator('.bg-row-cu')).toHaveCount(0);

  // T2: agentToolEnd 清位 → 图标消失；activeAgents 快照清位 → 不复现
  await inject(page, {
    type: 'agentToolEnd',
    sessionId: ROOT_SID,
    rootSessionId: ROOT_SID,
    agentId: 'agent-cu-1',
    label: 'desktop_click(app="notepad", x=240, y=180)',
  });
  await expect(cuRow.locator('.bg-row-cu')).toHaveCount(0);

  // 再次置位，然后由 activeAgents 快照（currentTool: null）权威清位
  await inject(page, {
    type: 'agentToolStart',
    sessionId: ROOT_SID,
    rootSessionId: ROOT_SID,
    agentId: 'agent-cu-1',
    label: 'desktop_type(app="notepad")',
  });
  await expect(cuRow.locator('.bg-row-cu')).toHaveCount(1);
  await inject(page, {
    type: 'activeAgents',
    agents: [
      {
        sessionId: 'agent-cu-1',
        agentId: 'agent-cu-1',
        agentName: '桌面操作员',
        rootSessionId: ROOT_SID,
        status: 'Processing',
        active: true,
        currentTool: null,
      },
      {
        sessionId: 'agent-bash-2',
        agentId: 'agent-bash-2',
        agentName: '代码巡检员',
        rootSessionId: ROOT_SID,
        status: 'Processing',
        active: true,
        currentTool: 'Bash',
      },
    ],
  });
  await expect(cuRow.locator('.bg-row-cu')).toHaveCount(0);

  // T3a: 再次置位后触发 agentFrozen → 图标消失不残留
  await inject(page, {
    type: 'agentToolStart',
    sessionId: ROOT_SID,
    rootSessionId: ROOT_SID,
    agentId: 'agent-cu-1',
    label: 'desktop_record(frameMs=1000)',
  });
  await expect(cuRow.locator('.bg-row-cu')).toHaveCount(1);
  await inject(page, {
    type: 'agentFrozen',
    sessionId: ROOT_SID,
    rootSessionId: ROOT_SID,
    agentId: 'agent-cu-1',
    reason: 'schedule-window',
  });
  await expect(cuRow.locator('.bg-row-cu')).toHaveCount(0);

  // T3b: 唤醒后再次置位，然后 agentDone（进程退出/结束）→ 图标不残留
  await inject(page, {
    type: 'agentResumed',
    sessionId: ROOT_SID,
    rootSessionId: ROOT_SID,
    agentId: 'agent-cu-1',
  });
  await inject(page, {
    type: 'agentToolStart',
    sessionId: ROOT_SID,
    rootSessionId: ROOT_SID,
    agentId: 'agent-cu-1',
    label: 'desktop_scroll(app="notepad")',
  });
  await expect(cuRow.locator('.bg-row-cu')).toHaveCount(1);
  await inject(page, {
    type: 'agentDone',
    sessionId: ROOT_SID,
    rootSessionId: ROOT_SID,
    agentId: 'agent-cu-1',
    nodeSessionId: 'agent-cu-1',
  });
  await expect(cuRow.locator('.bg-row-cu')).toHaveCount(0);
});

test('T4 定点负控：拿掉清位（保留 currentTool）时「不残留」断言应红，有清位保护时应绿', async ({ page }) => {
  await bootApp(page, { viewport: { width: 1280, height: 800 }, colorScheme: 'light' });
  const res = await page.evaluate(async () => {
    const { isCuToolActive, bgCuIconHtml } = await import('/js/main/bgAgents.js');
    // 模拟未清位（currentTool 仍为 desktop_click）但行仍处于 active（即拿掉 agentToolEnd 清位）
    const leaked = isCuToolActive({ status: 'Processing', done: false, currentTool: 'desktop_click' });
    // 正常清位后：currentTool 为 null
    const cleared = isCuToolActive({ status: 'Processing', done: false, currentTool: null });
    // 冻结/退出态即使脏字段残留也不渲染
    const frozenHtml = bgCuIconHtml({ status: 'Frozen', frozen: true, currentTool: 'desktop_click' });
    const doneHtml = bgCuIconHtml({ status: 'Processing', done: true, currentTool: 'desktop_click' });
    return { leaked, cleared, frozenHtml, doneHtml };
  });
  expect(res.leaked).toBe(true); // 拿掉清位确实会残留（负控成立）
  expect(res.cleared).toBe(false);
  expect(res.frozenHtml).toBe('');
  expect(res.doneHtml).toBe('');
});

test('T5 #bypass-menu 对齐 #bypass-toggle 右缘', async ({ page }) => {
  await bootApp(page, { viewport: { width: 1600, height: 900 }, colorScheme: 'light' });
  await page.waitForSelector('#bypass-toggle', { state: 'visible', timeout: 8000 });
  await page.click('#bypass-toggle');
  await page.waitForSelector('#bypass-menu.show', { timeout: 5000 });
  const delta = await page.evaluate(() => {
    const btn = document.getElementById('bypass-toggle').getBoundingClientRect();
    const menu = document.getElementById('bypass-menu').getBoundingClientRect();
    return Math.abs(btn.right - menu.right);
  });
  expect(delta).toBeLessThanOrEqual(2);
  mkdirSync(SHOTS_DIR, { recursive: true });
  await page.screenshot({ path: join(SHOTS_DIR, 'shield-align-desktop-light.png') });
});

test('真实宿主截图：桌面 1280 与手机 390（深浅色，零标注）', async ({ page }) => {
  mkdirSync(SHOTS_DIR, { recursive: true });

  // Desktop 1280 light
  await bootApp(page, { viewport: { width: 1280, height: 800 }, colorScheme: 'light' });
  await seedTwoAgents(page);
  await openDesktopBgPanel(page);
  await expect(page.locator(`${ROWS}[data-bg-key="agent-cu-1"] .bg-row-cu`)).toHaveCount(1);
  await page.screenshot({ path: join(SHOTS_DIR, 'cu-icon-desktop-light.png') });

  // Desktop 1280 dark
  await bootApp(page, { viewport: { width: 1280, height: 800 }, colorScheme: 'dark' });
  await seedTwoAgents(page);
  await openDesktopBgPanel(page);
  await expect(page.locator(`${ROWS}[data-bg-key="agent-cu-1"] .bg-row-cu`)).toHaveCount(1);
  await page.screenshot({ path: join(SHOTS_DIR, 'cu-icon-desktop-dark.png') });

  // Mobile 390 light
  await bootApp(page, { viewport: { width: 390, height: 844 }, colorScheme: 'light' });
  await seedTwoAgents(page);
  await openMobileBgPanel(page);
  await expect(page.locator(`${ROWS}[data-bg-key="agent-cu-1"] .bg-row-cu`)).toHaveCount(1);
  await page.screenshot({ path: join(SHOTS_DIR, 'cu-icon-mobile-light.png') });

  // Mobile 390 dark
  await bootApp(page, { viewport: { width: 390, height: 844 }, colorScheme: 'dark' });
  await seedTwoAgents(page);
  await openMobileBgPanel(page);
  await expect(page.locator(`${ROWS}[data-bg-key="agent-cu-1"] .bg-row-cu`)).toHaveCount(1);
  await page.screenshot({ path: join(SHOTS_DIR, 'cu-icon-mobile-dark.png') });
});
