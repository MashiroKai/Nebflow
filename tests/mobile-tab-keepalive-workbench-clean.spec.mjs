import { test, expect } from '@playwright/test';
import { readFileSync, mkdirSync } from 'node:fs';
import { dirname, extname, join, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const rootDir = join(dirname(fileURLToPath(import.meta.url)), '..');
const web = join(rootDir, 'src', 'main', 'resources', 'web');
const evidenceDir = join(rootDir, '..', '..', 'tmp', 'mobile-tab-keepalive-workbench-clean-20261207', 'evidence');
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
      id: 'bot-pscube',
      name: 'PsCube',
      intro: '几何与建模助手',
      sessionId: 'bot-sess-pscube',
      avatar: { color: '#3b82f6', pattern: [] },
      isDefault: false,
      projectIds: [],
      plugins: [],
      updatedAt: 1700000005000,
    },
    {
      id: 'bot-spider',
      name: 'Spider',
      intro: '网络抓取与情报巡检',
      sessionId: 'bot-sess-spider',
      avatar: { color: '#8b5cf6', pattern: [] },
      isDefault: false,
      projectIds: [],
      plugins: [],
      updatedAt: 1700000004000,
    },
  ];

  const sessions = [
    {
      id: 'bot-sess-pscube',
      name: 'PsCube',
      sessionKind: 'bot',
      lastPreview: '已就绪，随时开始',
      lastMessageAt: 1700000005000,
      updatedAt: 1700000005000,
    },
    {
      id: 'bot-sess-spider',
      name: 'Spider',
      sessionKind: 'bot',
      lastPreview: '巡检任务待命',
      lastMessageAt: 1700000004000,
      updatedAt: 1700000004000,
    },
  ];

  const eventTasks = [
    {
      id: 'et-pscube-1',
      title: 'PsCube 每日模型检查',
      content: '每天检查网格拓扑',
      targetSessionId: 'bot-sess-pscube',
      botId: 'bot-pscube',
      kind: 'scheduled',
      triggerSpec: { type: 'scheduled', triggerAt: 1800000000000, repeat: 'daily' },
      status: 'running',
      nextTriggerAt: 1800000000000,
      createdAt: 1700000000000,
      updatedAt: 1700000000000,
    },
  ];

  const subagentTasks = {
    'bot-sess-pscube': [
      {
        taskId: 'sub-ps-1',
        sessionId: 'agent-ps-1',
        agentId: 'agent-ps-1',
        agentName: 'Mesh-Check',
        parentSessionId: 'bot-sess-pscube',
        rootSessionId: 'bot-sess-pscube',
        task: '校验顶点法线',
        status: 'Processing',
        active: true,
        activeState: 'running',
        startedAt: Date.now() - 12000,
      },
    ],
  };

  return {
    bots,
    sessions,
    eventTasks,
    subagentTasks,
    historyRequests: [],
  };
}

async function bootMobile(page, scenario, { withFriend = false } = {}) {
  await page.setViewportSize({ width: 390, height: 844 });
  await page.addInitScript(({ withFriend }) => {
    localStorage.setItem('nebflow_token', 'test');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('stand_sw', '0');
    localStorage.setItem('nebflow_theme', 'light');
    if (withFriend) {
      localStorage.setItem('nebflow_mock_social', JSON.stringify({
        friends: [
          { userId: 'u-alice', neblinkId: 'alice', name: 'Alice', avatarUrl: '', since: Date.now() - 86400e3 },
        ],
        incoming: [],
        outgoing: [],
        conversations: [
          {
            conversationId: 'c-alice',
            friend: { userId: 'u-alice', neblinkId: 'alice', name: 'Alice', avatarUrl: '' },
            lastMessage: { id: 101, senderId: 'u-alice', kind: 'text', body: '你好，记得看下方案', createdAt: Date.now() - 60e3 },
            unreadCount: 0,
            pendingAskCount: 0,
          },
        ],
        messages: {
          'c-alice': [
            { id: 101, senderId: 'u-alice', kind: 'text', body: '你好，记得看下方案', createdAt: Date.now() - 60e3 },
          ],
        },
      }));
    }
  }, { withFriend });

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
    if (p === '/api/bots' && method === 'GET') {
      return route.fulfill({ json: { bots: scenario.bots } });
    }
    if (p === '/api/onboarding/v2') {
      return route.fulfill({ json: { state: 'done', configured: true, profileSaved: true } });
    }
    if (p.startsWith('/api/subagent-tasks/')) {
      const rootSid = decodeURIComponent(p.slice('/api/subagent-tasks/'.length));
      return route.fulfill({ json: { tasks: scenario.subagentTasks[rootSid] || [] } });
    }
    if (p === '/api/friends' && withFriend) {
      return route.fulfill({
        json: {
          friends: [
            { userId: 'u-alice', neblinkId: 'alice', name: 'Alice', avatarUrl: '', since: Date.now() - 86400e3 },
          ],
          incoming: [],
          outgoing: [],
        },
      });
    }
    if (p === '/api/conversations' && withFriend) {
      return route.fulfill({
        json: [
          {
            conversationId: 'c-alice',
            friend: { userId: 'u-alice', neblinkId: 'alice', name: 'Alice', avatarUrl: '' },
            lastMessage: { id: 101, senderId: 'u-alice', kind: 'text', body: '你好，记得看下方案', createdAt: Date.now() - 60e3 },
            unreadCount: 0,
            pendingAskCount: 0,
          },
        ],
      });
    }
    if (p === '/api/conversations/c-alice/messages' && withFriend) {
      return route.fulfill({
        json: [
          { id: 101, senderId: 'u-alice', kind: 'text', body: '你好，记得看下方案', createdAt: Date.now() - 60e3 },
        ],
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

  await page.routeWebSocket(/\/ws/, (ws) => {
    const sendConfig = () =>
      ws.send(JSON.stringify({
        type: 'configData',
        config: '{"features":{"friends":true},"llm":{"providers":{"openai":{}}}}',
        configured: true,
      }));

    const sendActiveAgents = () => {
      ws.send(JSON.stringify({
        type: 'activeAgents',
        agents: scenario.subagentTasks['bot-sess-pscube'] || [],
      }));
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
        scenario.historyRequests.push(msg.sessionId);
        ws.send(
          JSON.stringify({
            type: 'historyPage',
            sessionId: msg.sessionId,
            messages: [
              { type: 'ai', text: `当前会话：${msg.sessionId}`, timestamp: 1700000000001 },
            ],
            total: 1,
            offset: 0,
            hasMore: false,
          })
        );
      } else if (msg.type === 'listEventTasks') {
        ws.send(
          JSON.stringify({
            type: 'eventTaskList',
            tasks: scenario.eventTasks,
            legacyTasks: [],
            botId: msg.botId || null,
            sessionId: msg.sessionId || null,
          })
        );
      } else if (msg.type === 'listScheduledTasks') {
        ws.send(JSON.stringify({ type: 'scheduledTaskList', tasks: [], sessionId: msg.sessionId || '' }));
      } else if (msg.type === 'listAgents' || msg.type === 'getActiveAgents') {
        sendActiveAgents();
      }
    });

    ws.send(JSON.stringify({ type: 'serverConfig', version: 'test', thinkMode: 'medium', thinking: 'medium' }));
    sendConfig();
    ws.send(
      JSON.stringify({
        type: 'sessionList',
        activeId: 'bot-sess-pscube',
        sessions: scenario.sessions,
      })
    );
    sendActiveAgents();
  });

  await page.goto('http://127.0.0.1:4173/', { waitUntil: 'domcontentloaded' });
  await page.waitForSelector('#mobile-dock', { timeout: 10000 });
  await page.waitForSelector('.mobile-page.live[data-page="messages"]', { timeout: 10000 });
}

test('Mobile: switching dock tabs keeps active Bot session alive without reload; workbench removes background/auto tasks while Bot pill still opens them', async ({ page }) => {
  const scenario = createScenario();
  await bootMobile(page, scenario);

  // 1. Enter PsCube Bot session from messages list
  const pscubeRow = page.locator('.mobile-page[data-page="messages"] .fm-conv-row', { hasText: 'PsCube' }).first();
  await expect(pscubeRow).toBeVisible({ timeout: 8000 });
  await pscubeRow.click();

  await page.waitForSelector('#main[data-session-kind="bot"]', { timeout: 8000 });
  await expect.poll(() => page.evaluate(() => window.__nfMobileNav?.stack)).toEqual(['messages', 'chat']);
  await expect(page.locator('#bot-mobile-topbar-pill')).toBeVisible();
  await expect(page.locator('#bot-mobile-return-btn')).toBeVisible();

  // Type draft into main chat composer and record getHistory count
  const chatInput = page.getByRole('textbox', { name: '输入消息...' });
  await chatInput.fill('keepalive draft text');
  const historyCountBeforeSwitch = scenario.historyRequests.length;

  // 2. Switch to Canvas tab
  await page.locator('#mobile-dock .dock-key[data-dock="canvas"]').click();
  await expect(page.locator('.mobile-page.live[data-page="canvas"]')).toHaveCount(1);
  await expect.poll(() => page.evaluate(() => window.__nfMobileNav?.stack)).toEqual(['canvas']);
  const pillCovered = await page.evaluate(() => {
    const pill = document.getElementById('bot-mobile-topbar-pill');
    if (!pill) return true;
    const r = pill.getBoundingClientRect();
    const topEl = document.elementFromPoint(r.left + r.width / 2, r.top + r.height / 2);
    return !pill.contains(topEl) && !!topEl?.closest('.mobile-page.live[data-page="canvas"]');
  });
  expect(pillCovered).toBe(true);

  // 3. Switch to Workbench tab & verify background/auto tasks are removed cleanly
  await page.locator('#mobile-dock .dock-key[data-dock="workbench"]').click();
  await expect(page.locator('.mobile-page.live[data-page="workbench"]')).toHaveCount(1);
  await expect.poll(() => page.evaluate(() => window.__nfMobileNav?.stack)).toEqual(['workbench']);

  const hubPages = await page.evaluate(() =>
    [...document.querySelectorAll('.mobile-page[data-page="workbench"] .mf-hub-row')].map((el) => el.getAttribute('data-hub-page'))
  );
  expect(hubPages).not.toContain('background');
  expect(hubPages).not.toContain('reminder');
  expect(hubPages).toEqual(['favorites', 'projects', 'plugins', 'usage', 'settings']);

  await expect(page.locator('.mobile-page[data-page="workbench"] .mf-hub-row[data-hub-page="background"]')).toHaveCount(0);
  await expect(page.locator('.mobile-page[data-page="workbench"] .mf-hub-row[data-hub-page="reminder"]')).toHaveCount(0);
  const workbenchText = await page.locator('.mobile-page[data-page="workbench"] .mf-hub').innerText();
  expect(workbenchText).not.toContain('后台任务');
  expect(workbenchText).not.toContain('自动任务');

  await page.screenshot({ path: join(evidenceDir, 'mobile-workbench-cleaned.png') });

  // 4. Switch back to Messages tab -> must restore PsCube Bot session without reload
  await page.locator('#mobile-dock .dock-key[data-dock="messages"]').click();
  await expect.poll(() => page.evaluate(() => window.__nfMobileNav?.stack)).toEqual(['messages', 'chat']);
  await expect(page.locator('#mobile-pages .mobile-page.live')).toHaveCount(0);
  await expect(page.locator('#bot-mobile-topbar-pill')).toBeVisible();
  await expect(page.locator('#bot-mobile-return-btn')).toBeVisible();
  await expect(chatInput).toHaveValue('keepalive draft text');
  expect(scenario.historyRequests.length).toBe(historyCountBeforeSwitch);

  await page.screenshot({ path: join(evidenceDir, 'mobile-tab-keepalive-restored.png') });

  // 5. Bot topbar pill buttons (auto-tasks & bg-agents) still open normally
  await page.locator('#bot-mobile-topbar-pill [data-bot-action="auto-tasks"]').click();
  await expect(page.locator('.mobile-page.live[data-page="reminder"]')).toHaveCount(1);
  await expect(page.locator('.mobile-page[data-page="reminder"] .mobile-panel-capsule')).toHaveText('自动任务');
  await page.locator('.mobile-page[data-page="reminder"] .mobile-back-btn').click();
  await expect.poll(() => page.evaluate(() => window.__nfMobileNav?.stack)).toEqual(['messages', 'chat']);

  await page.locator('#bot-mobile-topbar-pill [data-bot-action="bg-agents"]').click();
  await expect(page.locator('.mobile-page.live[data-page="background"]')).toHaveCount(1);
  await expect(page.locator('.mobile-page[data-page="background"] .mobile-panel-capsule')).toHaveText('后台任务');
  await page.locator('.mobile-page[data-page="background"] .mobile-back-btn').click();
  await expect.poll(() => page.evaluate(() => window.__nfMobileNav?.stack)).toEqual(['messages', 'chat']);

  // 6. Clicking '<' back button explicitly exits session to messages list
  await page.locator('#bot-mobile-return-btn').click();
  await expect(page.locator('.mobile-page.live[data-page="messages"]')).toHaveCount(1);
  await expect.poll(() => page.evaluate(() => window.__nfMobileNav?.stack)).toEqual(['messages']);
});

test('Mobile: switching dock tabs keeps Friend DM conversation alive and explicit back exits to list', async ({ page }) => {
  const scenario = createScenario();
  await bootMobile(page, scenario, { withFriend: true });

  // Open Friend DM conversation
  const friendRow = page.locator('.mobile-page[data-page="messages"] .fm-conv-row', { hasText: 'Alice' }).first();
  await expect(friendRow).toBeVisible({ timeout: 8000 });
  await friendRow.click();

  await expect(page.locator('.mobile-page.live[data-page="conversation"]')).toHaveCount(1);
  await expect.poll(() => page.evaluate(() => window.__nfMobileNav?.stack)).toEqual(['messages', 'conversation']);

  const dmInput = page.locator('.mobile-page[data-page="conversation"] .fm-chat-input, .mobile-page[data-page="conversation"] textarea').first();
  await expect(dmInput).toBeVisible({ timeout: 5000 });
  await dmInput.fill('dm keepalive draft');

  // Switch to Workbench and back to Messages
  await page.locator('#mobile-dock .dock-key[data-dock="workbench"]').click();
  await expect(page.locator('.mobile-page.live[data-page="workbench"]')).toHaveCount(1);

  await page.locator('#mobile-dock .dock-key[data-dock="messages"]').click();
  await expect(page.locator('.mobile-page.live[data-page="conversation"]')).toHaveCount(1);
  await expect.poll(() => page.evaluate(() => window.__nfMobileNav?.stack)).toEqual(['messages', 'conversation']);
  await expect(dmInput).toHaveValue('dm keepalive draft');

  // Explicit '<' back button exits to messages list
  await page.locator('.mobile-page[data-page="conversation"] .mobile-back-btn').click();
  await expect(page.locator('.mobile-page.live[data-page="messages"]')).toHaveCount(1);
  await expect.poll(() => page.evaluate(() => window.__nfMobileNav?.stack)).toEqual(['messages']);
});
