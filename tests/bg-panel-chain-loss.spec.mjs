// bg-panel-chain-loss.spec.mjs — 有损完成判词（tainted done）+ 真实台账夹具验收测试
import { test, expect } from '@playwright/test';
import { readFileSync, mkdirSync, existsSync } from 'node:fs';
import { join, dirname, extname, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const WEB = join(dirname(fileURLToPath(import.meta.url)), '..', 'src', 'main', 'resources', 'web');
const EVIDENCE_DIR = 'D:\\stand\\stand\\.stand\\tmp\\task-chain-loss-visibility-20261211\\evidence';

const MIME = {
  '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css',
  '.svg': 'image/svg+xml', '.png': 'image/png', '.ico': 'image/x-icon',
  '.json': 'application/json', '.woff2': 'font/woff2', '.woff': 'font/woff',
  '.ttf': 'font/ttf',
};

const ROOT_SID = 'chain-loss-root-session';
const TAINTED_DELEGATE = 'delegate-nebflow-c38bccf9';
const CLEAN_DELEGATE = 'delegate-clean-0001';
const LOST_CHILD = 'subagent-2f1759a4';
const OK_CHILD = 'subagent-886bd123';
const LIVE_DELEGATE = 'delegate-live-0001';

const T0 = Date.now();
const HOUR = 3600_000;

function storeTask(taskId, over = {}) {
  return {
    taskId,
    parentSessionId: ROOT_SID,
    rootSessionId: ROOT_SID,
    agentName: 'delegate',
    description: 'Task',
    prompt: '',
    source: 'delegate',
    status: 'completed',
    spawnedAt: T0 - 2 * HOUR,
    completedAt: T0 - HOUR,
    retryCount: 0,
    runId: 'run-' + taskId,
    committedRevision: 2,
    executor: 'nebflow',
    executionStatus: 'finished',
    activityAt: T0 - HOUR,
    activityKind: '',
    activityLabel: '',
    resultRef: '',
    terminalReason: '',
    incomplete: false,
    ...over,
  };
}

const CHAIN_LOSS = {
  count: 1,
  members: [
    {
      taskId: LOST_CHILD,
      description: 'Audit all corner FABs across CSS files',
      status: 'failed',
      lastErrorFirstLine: 'restarting-barrier stall: no live actor for the in-flight task — watchdog force-terminalized, result lost',
      at: T0 - HOUR - 60_000,
    },
  ],
};

const TASKS = [
  storeTask(LIVE_DELEGATE, {
    status: 'running',
    executionStatus: 'running',
    completedAt: null,
    spawnedAt: T0 - 15 * 60_000,
    activityLabel: 'Bash',
    description: 'Active delegate keeping panel open',
  }),
  storeTask(TAINTED_DELEGATE, {
    description: 'Unify FAB glass (tainted)',
    chainLoss: CHAIN_LOSS,
  }),
  storeTask(OK_CHILD, {
    parentSessionId: TAINTED_DELEGATE,
    agentName: 'subagent',
    source: 'subagent',
    description: 'Recon Canvas FAB CSS',
  }),
  storeTask(LOST_CHILD, {
    parentSessionId: TAINTED_DELEGATE,
    agentName: 'subagent',
    source: 'subagent',
    status: 'failed',
    executionStatus: 'failed',
    description: 'Audit all corner FABs across CSS files',
    terminalReason: 'restarting-barrier stall: no live actor for the in-flight task — watchdog force-terminalized, result lost',
  }),
];

const DELEGATE_ROWS = [
  {
    delegateId: TAINTED_DELEGATE,
    name: 'fab-glass',
    title: 'Unify FAB glass (tainted)',
    taskNo: '4500',
    executor: 'nebflow',
    status: 'completed',
    taskStatus: 'completed',
    createdAt: T0 - 2 * HOUR,
    chainLoss: CHAIN_LOSS,
  },
  {
    delegateId: CLEAN_DELEGATE,
    name: 'clean-task',
    title: 'Clean delegate (control)',
    taskNo: '4501',
    executor: 'nebflow',
    status: 'completed',
    taskStatus: 'completed',
    createdAt: T0 - 2 * HOUR,
  },
];

const LIVE_SNAPSHOT = [
  {
    sessionId: LIVE_DELEGATE,
    agentId: LIVE_DELEGATE,
    agentName: 'nebflow',
    rootSessionId: ROOT_SID,
    kind: 'Delegate',
    status: 'Processing',
    startedAt: T0 - 15 * 60_000,
    project: '',
    parentSessionId: '',
    task: 'Active delegate keeping panel open',
  },
  {
    sessionId: TAINTED_DELEGATE,
    agentId: TAINTED_DELEGATE,
    agentName: 'fab-glass',
    rootSessionId: ROOT_SID,
    kind: 'Delegate',
    status: 'Completed',
    done: true,
    startedAt: T0 - 2 * HOUR,
    endedAt: T0 - HOUR,
    project: '',
    parentSessionId: '',
    task: 'Unify FAB glass (tainted)',
    chainLoss: CHAIN_LOSS,
  },
  {
    sessionId: CLEAN_DELEGATE,
    agentId: CLEAN_DELEGATE,
    agentName: 'clean-task',
    rootSessionId: ROOT_SID,
    kind: 'Delegate',
    status: 'Processing',
    startedAt: T0 - 2 * HOUR,
    project: '',
    parentSessionId: '',
    task: 'Clean delegate (control)',
  },
];

const MOBILE_UA = 'Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Mobile/15E148 Safari/604.1';

async function bootApp(page, theme = 'light', mobile = false) {
  await page.addInitScript(({ t }) => {
    localStorage.setItem('nebflow_token', 'e2e-token');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('stand_sw', '0');
    localStorage.setItem('nebflow_theme', t);
  }, { t: theme });

  await page.route('**/*', (route) => {
    const url = new URL(route.request().url());
    let p = decodeURIComponent(url.pathname);
    if (p === '/') p = '/index.html';
    if (p.startsWith('/api/subagent-tasks/')) {
      return route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ rootSessionId: ROOT_SID, tasks: TASKS }),
      });
    }
    if (p === '/api/delegates' || p.startsWith('/api/delegates?')) {
      return route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ rows: DELEGATE_ROWS }),
      });
    }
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
      type: 'sessionList',
      sessions: [{ id: ROOT_SID, name: 'root', agentName: 'Nebula' }],
      folders: [],
      activeId: ROOT_SID,
    }));
    sendConfig();
    sendSessions();
    ws.onMessage((raw) => {
      let m;
      try { m = JSON.parse(raw); } catch { return; }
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
  await page.evaluate((t) => {
    document.documentElement.dataset.theme = t;
    document.documentElement.classList.toggle('dark', t === 'dark');
  }, theme);
  await page.waitForTimeout(250);
}

async function openBgPanel(page, mobile = false) {
  await page.evaluate(async ({ snap, root }) => {
    const s = (await import('/js/state.js')).default;
    s.ws.onmessage({ data: JSON.stringify({ type: 'activeAgents', agents: snap }) });
    const dcp = await import('/js/delegateChainProvider.js');
    await dcp.refreshScopedTasks(root);
  }, { snap: LIVE_SNAPSHOT, root: ROOT_SID });
  if (mobile) {
    await page.evaluate(() => import('/js/mobile/navController.js').then((m) => m.pushPage('background')));
    await page.waitForSelector('.mobile-page.live[data-page="background"] .mobile-page-body > #bg-dropdown .bg-task-row', { timeout: 15000 });
  } else {
    await page.waitForSelector('#bgagent-indicator:not(.hidden)', { timeout: 8000 });
    await page.click('#bgagent-indicator');
    await page.waitForSelector('#bg-dropdown:not(.hidden)', { timeout: 8000 });
  }
  await page.evaluate(async ({ root, cleanId, taintedId, chainLoss }) => {
    const s = (await import('/js/state.js')).default;
    const dcp = await import('/js/delegateChainProvider.js');
    await dcp.refreshScopedTasks(root);
    const bg = await import('/js/main/bgAgents.js');
    const bucket = s.sessionBgAgents[root] || {};
    if (bucket[cleanId]) {
      bucket[cleanId] = { ...bucket[cleanId], status: 'Completed', done: true, endedAt: Date.now() };
    }
    if (bucket[taintedId]) {
      bucket[taintedId] = { ...bucket[taintedId], status: 'Completed', done: true, endedAt: Date.now() - 1000, chainLoss };
    }
    bg.refreshAllBgAgentIndicators({ keepDropdownOpen: true });
  }, { root: ROOT_SID, cleanId: CLEAN_DELEGATE, taintedId: TAINTED_DELEGATE, chainLoss: CHAIN_LOSS });
  await page.waitForTimeout(200);
}

test('tainted done row displays warning tone and 已完成 · 有损耗 without expanding, while clean done row stays neutral', async ({ page }) => {
  await page.setViewportSize({ width: 1280, height: 800 });
  await bootApp(page, 'light', false);
  await openBgPanel(page);

  const list = page.locator('#bg-dropdown .bg-section-agents .bg-dropdown-list');
  const taintedRow = list.locator(`.bg-task-row[data-child-session="${TAINTED_DELEGATE}"], .bg-task-row[data-bg-key="${TAINTED_DELEGATE}"]`).first();
  const cleanRow = list.locator(`.bg-task-row[data-child-session="${CLEAN_DELEGATE}"], .bg-task-row[data-bg-key="${CLEAN_DELEGATE}"]`).first();

  await expect(taintedRow).toBeVisible();
  await expect(cleanRow).toBeVisible();

  // Tainted row: warning tone (done-tainted) + "已完成 · 有损耗"
  await expect(taintedRow.locator('.bg-task-state')).toHaveAttribute('data-tone', 'done-tainted');
  await expect(taintedRow.locator('.bg-task-ended.bg-task-ended-tainted')).toHaveText('已完成 · 有损耗');
  const endedTitle = await taintedRow.locator('.bg-task-ended-tainted').getAttribute('title');
  expect(endedTitle || '').toContain('restarting-barrier stall');
  expect(endedTitle || '').toContain('Audit all corner FABs across CSS files');

  // No old independent badge
  await expect(taintedRow).not.toContainText('丢失');

  // Clean row: normal done tone + "已完成"
  await expect(cleanRow.locator('.bg-task-state')).toHaveAttribute('data-tone', 'done');
  await expect(cleanRow.locator('.bg-task-ended')).toHaveText('已完成');
  await expect(cleanRow.locator('.bg-task-ended-tainted')).toHaveCount(0);

  // Default collapsed state preserved for terminal rows with children
  await expect(taintedRow).toHaveAttribute('data-bg-collapsed', 'true');

  // Evidence screenshot: Desktop Light
  if (!existsSync(EVIDENCE_DIR)) mkdirSync(EVIDENCE_DIR, { recursive: true });
  await page.screenshot({ path: join(EVIDENCE_DIR, 'desktop-light.png') });
});

test('capture desktop dark + mobile 390px light/dark evidence screenshots', async ({ page, browser }) => {
  // Desktop Dark
  await page.setViewportSize({ width: 1280, height: 800 });
  await bootApp(page, 'dark', false);
  await openBgPanel(page);
  await page.waitForSelector('#bg-dropdown .bg-task-ended-tainted', { timeout: 8000 });
  if (!existsSync(EVIDENCE_DIR)) mkdirSync(EVIDENCE_DIR, { recursive: true });
  await page.screenshot({ path: join(EVIDENCE_DIR, 'desktop-dark.png') });

  // Mobile 390px Light
  const mCtxLight = await browser.newContext({ viewport: { width: 390, height: 844 }, deviceScaleFactor: 3, isMobile: true, hasTouch: true, userAgent: MOBILE_UA });
  const mPageLight = await mCtxLight.newPage();
  await bootApp(mPageLight, 'light', true);
  await mPageLight.waitForSelector('body.mobile-layer', { timeout: 15000 });
  await openBgPanel(mPageLight, true);
  await mPageLight.waitForSelector('.bg-task-ended-tainted', { timeout: 8000 });
  await mPageLight.screenshot({ path: join(EVIDENCE_DIR, 'mobile-390-light.png') });
  await mCtxLight.close();

  // Mobile 390px Dark
  const mCtxDark = await browser.newContext({ viewport: { width: 390, height: 844 }, deviceScaleFactor: 3, isMobile: true, hasTouch: true, userAgent: MOBILE_UA });
  const mPageDark = await mCtxDark.newPage();
  await bootApp(mPageDark, 'dark', true);
  await mPageDark.waitForSelector('body.mobile-layer', { timeout: 15000 });
  await openBgPanel(mPageDark, true);
  await mPageDark.waitForSelector('.bg-task-ended-tainted', { timeout: 8000 });
  await mPageDark.screenshot({ path: join(EVIDENCE_DIR, 'mobile-390-dark.png') });
  await mCtxDark.close();
});
