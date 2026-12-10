import { test, expect } from '@playwright/test';
import { readFileSync, mkdirSync } from 'node:fs';
import { dirname, extname, join, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const rootDir = join(dirname(fileURLToPath(import.meta.url)), '..');
const web = join(rootDir, 'src', 'main', 'resources', 'web');
const evidenceDir = join(rootDir, '..', '..', 'tmp', 'feat-temp-session-bg-tasks-entry-20261210', 'evidence');
mkdirSync(evidenceDir, { recursive: true });
test.use({ deviceScaleFactor: 1 });

const mime = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.json': 'application/json; charset=utf-8',
};

function createScenario() {
  const bots = [
    {
      id: 'bot-default',
      name: 'Stand',
      intro: '默认智能体助手',
      sessionId: 'bot-sess-bot-default',
      avatar: { color: '#10b981', pattern: [] },
      isDefault: true,
      projectIds: ['stand'],
      plugins: [],
      updatedAt: 1700000000000,
    },
  ];

  const sessions = [
    {
      id: 'bot-sess-bot-default',
      name: 'Stand',
      sessionKind: 'bot',
      lastPreview: '默认 Bot 已就绪',
      lastMessageAt: 1700000001000,
      updatedAt: 1700000001000,
    },
    {
      id: 'temp-sess-1',
      name: '临时问答',
      sessionKind: 'temp',
      lastPreview: '请帮我跑个后台构建检查',
      lastMessageAt: 1700000003000,
      updatedAt: 1700000003000,
    },
  ];

  const bgTasksBySession = {
    'temp-sess-1': [
      {
        taskId: 'bg-temp-1',
        sessionId: 'temp-sess-1',
        rootSessionId: 'temp-sess-1',
        description: 'npm run build -- --check',
        status: 'running',
        startedAt: Date.now() - 12000,
        heartbeat: Date.now() - 1000,
        kind: 'local',
        origin: 'nebula',
        originLabel: 'Temp',
      },
      {
        taskId: 'bg-temp-2',
        sessionId: 'temp-sess-1',
        rootSessionId: 'temp-sess-1',
        description: 'python3 scripts/verify.py',
        status: 'running',
        startedAt: Date.now() - 5000,
        heartbeat: Date.now() - 500,
        kind: 'local',
        origin: 'nebula',
        originLabel: 'Temp',
      },
    ],
    'bot-sess-bot-default': [
      {
        taskId: 'bg-bot-other',
        sessionId: 'bot-sess-bot-default',
        rootSessionId: 'bot-sess-bot-default',
        description: 'UNRELATED_BOT_TASK',
        status: 'running',
        startedAt: Date.now() - 20000,
        heartbeat: Date.now() - 1000,
        kind: 'local',
        origin: 'nebula',
        originLabel: 'Stand',
      },
    ],
  };

  const subagentTasks = {
    'bot-sess-bot-default': [
      {
        taskId: 'sub-bot-1',
        sessionId: 'agent-bot-1',
        agentId: 'agent-bot-1',
        agentName: 'UNRELATED_BOT_AGENT',
        parentSessionId: 'bot-sess-bot-default',
        rootSessionId: 'bot-sess-bot-default',
        task: 'Bot 后台智能体任务',
        status: 'Processing',
        active: true,
        activeState: 'running',
        startedAt: Date.now() - 15000,
      },
    ],
  };

  return { bots, sessions, bgTasksBySession, subagentTasks, cancelPayloads: [] };
}

async function boot(page, { mobile = false, theme = 'light', scenario, startWithTasks = true }) {
  await page.setViewportSize(mobile ? { width: 390, height: 844 } : { width: 1440, height: 900 });
  await page.emulateMedia({ colorScheme: theme });
  await page.addInitScript((th) => {
    localStorage.setItem('nebflow_token', 'test');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('stand_sw', '0');
    localStorage.setItem('nebflow_theme', th);
    localStorage.setItem('stand_theme', th);
    document.documentElement.setAttribute('data-theme', th);
  }, theme);

  await page.route('**/*', async (route) => {
    const url = new URL(route.request().url());
    const p = decodeURIComponent(url.pathname);
    const method = route.request().method();

    if (p === '/api/neblink/status') {
      return route.fulfill({
        json: {
          loggedIn: true,
          device: { id: 'dev-1', displayName: 'Kai', email: 'kai@stand.dev', githubLogin: 'kai-dev' },
          peers: [],
        },
      });
    }
    if (p === '/api/projects') return route.fulfill({ json: { projects: [] } });
    if (p === '/api/plugins') return route.fulfill({ json: { plugins: [], rejected: [] } });
    if (p === '/api/models') return route.fulfill({ json: { models: [{ ref: 'openai/gpt-5', label: 'GPT-5' }] } });
    if (p === '/api/bots' && method === 'GET') return route.fulfill({ json: { bots: scenario.bots } });
    if (p === '/api/onboarding/v2') return route.fulfill({ json: { state: 'done', configured: true, profileSaved: true } });
    if (p.startsWith('/api/subagent-tasks/')) {
      const rootSid = decodeURIComponent(p.slice('/api/subagent-tasks/'.length));
      return route.fulfill({ json: { tasks: scenario.subagentTasks[rootSid] || [] } });
    }
    if (p === '/api/bg-tasks/bg-temp-1/output') {
      const offset = Number(url.searchParams.get('offset') || '0');
      const full = '[build] bundling assets...\n[build] 374 modules ok\n';
      return route.fulfill({
        json: {
          jobId: 'bg-temp-1',
          status: 'running',
          output: offset === 0 ? full : '',
          nextOffset: full.length,
          totalBytes: full.length,
        },
      });
    }
    if (p.startsWith('/api/') || p.startsWith('/agents/')) return route.fulfill({ json: {} });

    const reqPath = p === '/' ? '/index.html' : p;
    const file = normalize(join(web, reqPath));
    if (!file.startsWith(web)) return route.fulfill({ status: 403 });
    try {
      return route.fulfill({
        status: 200,
        contentType: mime[extname(file)] || 'application/octet-stream',
        body: readFileSync(file),
      });
    } catch {
      return route.fulfill({ status: 404 });
    }
  });

  let wsHandle = null;
  let activeTasksSnapshot = startWithTasks ? scenario.bgTasksBySession : {};
  await page.routeWebSocket(/\/ws/, (ws) => {
    wsHandle = ws;
    const sendConfig = () =>
      ws.send(JSON.stringify({ type: 'configData', config: '{"llm":{"providers":{"openai":{}}}}', configured: true }));

    const sendActiveBgTasks = () => {
      ws.send(JSON.stringify({ type: 'activeBgTasks', tasks: activeTasksSnapshot }));
    };

    ws.onMessage((raw) => {
      let msg;
      try {
        msg = JSON.parse(String(raw));
      } catch {
        return;
      }
      if (msg.type === 'getConfig') sendConfig();
      else if (msg.type === 'getHistory') {
        ws.send(
          JSON.stringify({
            type: 'historyPage',
            sessionId: msg.sessionId,
            messages: [{ type: 'ai', text: `临时会话消息：${msg.sessionId}`, timestamp: 1700000000001 }],
            total: 1,
            offset: 0,
            hasMore: false,
          })
        );
      } else if (msg.type === 'getActiveBgTasks') {
        sendActiveBgTasks();
      } else if (msg.type === 'listAgents' || msg.type === 'getActiveAgents') {
        ws.send(JSON.stringify({ type: 'activeAgents', agents: scenario.subagentTasks['bot-sess-bot-default'] }));
      } else if (msg.type === 'cancelBackgroundJob') {
        scenario.cancelPayloads.push(msg);
        const list = scenario.bgTasksBySession[msg.sessionId] || [];
        const target = list.find((t) => t.taskId === msg.jobId);
        if (target) target.status = 'cancelled';
        ws.send(
          JSON.stringify({
            type: 'backgroundTaskUpdate',
            taskId: msg.jobId,
            sessionId: msg.sessionId,
            rootSessionId: msg.sessionId,
            description: target?.description || msg.jobId,
            status: 'cancelled',
            finishedAt: Date.now(),
          })
        );
      }
    });

    ws.send(JSON.stringify({ type: 'serverConfig', version: 'test', thinkMode: 'medium', thinking: 'medium' }));
    sendConfig();
    ws.send(
      JSON.stringify({
        type: 'sessionList',
        activeId: 'temp-sess-1',
        sessions: scenario.sessions,
      })
    );
    sendActiveBgTasks();
  });

  await page.goto('http://127.0.0.1:4173/', { waitUntil: 'domcontentloaded' });
  if (mobile) {
    const tempRow = page.locator('#fm-conversations .bot-conv-row[data-session-id="temp-sess-1"]');
    await expect(tempRow).toBeVisible({ timeout: 15000 });
    await tempRow.click();
  }
  await page.waitForSelector('#main[data-session-kind="temp"]', { timeout: 15000 });
  await page.waitForTimeout(350);
  return { getWs: () => wsHandle, setActiveTasksSnapshot: (snap) => { activeTasksSnapshot = snap; } };
}

test.describe('temp session topbar bg tasks entry', () => {
  test('desktop 1440x900 light + dark: 0-state, live count, isolated panel, output & cancel', async ({ browser }) => {
    // 1. Light mode with 0-state -> live WS push -> panel -> output -> cancel
    const ctxLight = await browser.newContext();
    const page = await ctxLight.newPage();
    const scenario = createScenario();
    const { getWs, setActiveTasksSnapshot } = await boot(page, { mobile: false, theme: 'light', scenario, startWithTasks: false });

    const btn = page.locator('#temp-bg-tasks-btn');
    await expect(btn).toBeVisible();
    const badge = btn.locator('.bot-pill-badge');
    await expect(badge).toBeHidden();

    // Check no overlap between center session-name and right pill
    const headerGeom = await page.evaluate(() => {
      const nameRect = document.getElementById('session-name')?.getBoundingClientRect();
      const pillRect = document.getElementById('header-actions-pill')?.getBoundingClientRect();
      return {
        nameRight: nameRect?.right || 0,
        pillLeft: pillRect?.left || 0,
        overflowX: document.documentElement.scrollWidth > document.documentElement.clientWidth,
      };
    });
    expect(headerGeom.nameRight).toBeLessThan(headerGeom.pillLeft);
    expect(headerGeom.overflowX).toBe(false);

    // Click at 0-state -> opens panel with empty state
    await btn.click();
    const dropdown = page.locator('#bg-dropdown');
    await expect(dropdown).toBeVisible();
    await expect(dropdown.locator('.bg-dropdown-empty')).toBeVisible();
    await expect(dropdown.locator('.bg-section-agents')).toBeHidden();
    await page.screenshot({ path: join(evidenceDir, 'desktop-light-temp-0state.png') });
    await btn.click();
    await expect(dropdown).toBeHidden();

    // Push live backgroundTaskUpdate for temp-sess-1 + unrelated bot task
    await page.evaluate(() => {
      // No-op wait marker; WS frames sent from test handle below
    });
    setActiveTasksSnapshot(scenario.bgTasksBySession);
    const ws = getWs();
    for (const task of [...scenario.bgTasksBySession['temp-sess-1'], ...scenario.bgTasksBySession['bot-sess-bot-default']]) {
      ws.send(JSON.stringify({ type: 'backgroundTaskUpdate', ...task }));
    }
    await expect(badge).toBeVisible();
    await expect(badge).toHaveText('2');
    await page.screenshot({ path: join(evidenceDir, 'desktop-light-temp-pill.png') });

    // Open panel -> only temp-sess-1's 2 tasks, no UNRELATED_BOT_TASK or UNRELATED_BOT_AGENT
    await btn.click();
    await expect(dropdown).toBeVisible();
    await expect(dropdown.locator('.bg-section-tasks .bg-task-row')).toHaveCount(2);
    await expect(dropdown).not.toContainText('UNRELATED_BOT_TASK');
    await expect(dropdown).not.toContainText('UNRELATED_BOT_AGENT');
    await expect(dropdown.locator('.bg-section-agents')).toBeHidden();
    await page.screenshot({ path: join(evidenceDir, 'desktop-light-temp-panel.png') });

    // Click first row -> opens output popup
    await dropdown.locator('.bg-section-tasks .bg-task-row').first().click();
    const outputPopup = page.locator('.bgt-overlay');
    await expect(outputPopup).toBeVisible();
    await expect(outputPopup).toContainText('374 modules ok');
    await outputPopup.locator('.bgt-close, [aria-label="关闭"], button:has-text("关闭")').first().click();
    await expect(outputPopup).toBeHidden();

    // Reopen panel & cancel first task
    await btn.click();
    await expect(dropdown).toBeVisible();
    await dropdown.locator('.bg-section-tasks .bg-task-cancel').first().click();
    await page.waitForTimeout(200);
    expect(scenario.cancelPayloads.length).toBe(1);
    expect(scenario.cancelPayloads[0]).toMatchObject({ type: 'cancelBackgroundJob', sessionId: 'temp-sess-1', jobId: 'bg-temp-1' });
    await ctxLight.close();

    // 2. Dark mode 1440x900
    const ctxDark = await browser.newContext();
    const pageDark = await ctxDark.newPage();
    const scenarioDark = createScenario();
    await boot(pageDark, { mobile: false, theme: 'dark', scenario: scenarioDark, startWithTasks: true });
    const btnDark = pageDark.locator('#temp-bg-tasks-btn');
    await expect(btnDark.locator('.bot-pill-badge')).toHaveText('2');
    await btnDark.click();
    await expect(pageDark.locator('#bg-dropdown')).toBeVisible();
    await pageDark.screenshot({ path: join(evidenceDir, 'desktop-dark-temp-panel.png') });
    await ctxDark.close();
  });

  test('mobile 390x844 light + dark: topbar pill, count badge, full-screen bg tasks page, zero overflow', async ({ browser }) => {
    // 1. Light mode mobile
    const ctxLight = await browser.newContext();
    const page = await ctxLight.newPage();
    const scenario = createScenario();
    await boot(page, { mobile: true, theme: 'light', scenario, startWithTasks: true });

    const mobilePill = page.locator('#temp-mobile-topbar-pill');
    await expect(mobilePill).toBeVisible();
    const bgBtn = mobilePill.locator('[data-temp-action="bg-tasks"]');
    await expect(bgBtn).toBeVisible();
    await expect(bgBtn.locator('.bot-pill-badge')).toHaveText('2');

    const mobileOverflow = await page.evaluate(() => document.documentElement.scrollWidth > document.documentElement.clientWidth);
    expect(mobileOverflow).toBe(false);
    await page.screenshot({ path: join(evidenceDir, 'mobile-light-temp-pill.png') });

    await bgBtn.click();
    const dropdown = page.locator('#bg-dropdown');
    await expect(dropdown).toBeVisible();
    await expect(dropdown.locator('.bg-section-tasks .bg-task-row')).toHaveCount(2);
    await expect(dropdown.locator('.bg-section-agents')).toBeHidden();
    await expect(dropdown).not.toContainText('UNRELATED_BOT_TASK');
    await expect(dropdown).not.toContainText('UNRELATED_BOT_AGENT');
    const panelOverflow = await page.evaluate(() => document.documentElement.scrollWidth > document.documentElement.clientWidth);
    expect(panelOverflow).toBe(false);
    await page.screenshot({ path: join(evidenceDir, 'mobile-light-temp-panel.png') });
    await ctxLight.close();

    // 2. Dark mode mobile
    const ctxDark = await browser.newContext();
    const pageDark = await ctxDark.newPage();
    const scenarioDark = createScenario();
    await boot(pageDark, { mobile: true, theme: 'dark', scenario: scenarioDark, startWithTasks: true });
    await pageDark.locator('#temp-mobile-topbar-pill [data-temp-action="bg-tasks"]').click();
    await expect(pageDark.locator('#bg-dropdown')).toBeVisible();
    await pageDark.screenshot({ path: join(evidenceDir, 'mobile-dark-temp-panel.png') });
    await ctxDark.close();
  });
});
