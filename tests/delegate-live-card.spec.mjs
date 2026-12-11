import { test, expect } from '@playwright/test';
import { createServer } from 'node:http';
import { readFileSync, existsSync, mkdirSync } from 'node:fs';
import { extname, join, resolve } from 'node:path';

const WEB_ROOT = resolve('src/main/resources/web');
const EVIDENCE_DIR = resolve('../../tmp/delegate-receipt-card-model-diff-token-20261210/evidence');

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'application/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.json': 'application/json; charset=utf-8',
};

function startStaticServer() {
  return new Promise((resolvePromise) => {
    const server = createServer((req, res) => {
      const urlPath = (req.url || '/').split('?')[0];
      const rel = urlPath === '/' ? 'index.html' : urlPath.replace(/^\/+/, '');
      const full = join(WEB_ROOT, rel);
      if (existsSync(full)) {
        res.writeHead(200, {
          'Content-Type': MIME[extname(full)] || 'application/octet-stream',
        });
        res.end(readFileSync(full));
        return;
      }
      res.writeHead(404);
      res.end('not found');
    });
    server.listen(0, '127.0.0.1', () => {
      const addr = server.address();
      resolvePromise({ server, baseUrl: `http://127.0.0.1:${addr.port}` });
    });
  });
}

async function setupAppRoutes(page, { delegateCards = {} } = {}) {
  let activeWs = null;
  await page.addInitScript(() => {
    localStorage.setItem('nebflow_token', 'test');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('stand_sw', '0');
  });
  await page.route('**/api/neblink/status', (route) =>
    route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify({ configured: false }),
    })
  );
  await page.route('**/api/bots', (route) =>
    route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify({ bots: [], tempSessions: [] }),
    })
  );
  await page.route('**/api/delegates/*/card/digest', (route) =>
    route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify({
        state: 'ready',
        title: '后台委派任务',
        summary: '已完成核心检查与验证',
        source: 'cache',
      }),
    })
  );
  await page.route('**/api/delegates/*/card', (route) => {
    const url = route.request().url();
    const m = url.match(/\/api\/delegates\/([^/]+)\/card/);
    const id = m ? decodeURIComponent(m[1]) : 'unknown';
    const custom = delegateCards[id];
    if (custom) {
      return route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify(custom),
      });
    }
    return route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify({
        found: true,
        id,
        name: id,
        status: 'running',
        brief: '后台执行任务',
        createdAt: Date.now(),
      }),
    });
  });

  await page.routeWebSocket(/\/ws/, (ws) => {
    activeWs = ws;
    const pushInit = () => {
      ws.send(
        JSON.stringify({
          type: 'configData',
          config: '{}',
          configured: true,
          onboarding: 'done',
        })
      );
      ws.send(
        JSON.stringify({
          type: 'sessionList',
          sessions: [{ id: 'sess-1', name: 'Test Session', agentName: 'Nebula' }],
          folders: [],
          activeId: 'sess-1',
        })
      );
    };
    pushInit();
    ws.onMessage((msg) => {
      try {
        const data = JSON.parse(String(msg));
        if (data.type === 'init' || data.type === 'auth' || data.type === 'getConfig') {
          pushInit();
        }
      } catch {}
    });
  });

  return {
    sendWs: (payload) => {
      if (!activeWs) throw new Error('WebSocket not connected');
      activeWs.send(JSON.stringify(payload));
    },
  };
}

function makeDelegateContent(id, name, project = 'stand') {
  return [
    `Delegate task started in the background (task #101).`,
    `Executor: Nebula; workspace: D:\\stand\\stand (project '${project}').`,
    `It runs in session ${id} with no project context and no memory; the brief is its entire context.`,
    `Quotable: {{delegate:${id}|${name}}} — paste this token into a reply to reference this run.`,
    `Continuation address: "delegate:${id}".`,
  ].join('\n');
}

let srv;
test.beforeAll(async () => {
  mkdirSync(EVIDENCE_DIR, { recursive: true });
  srv = await startStaticServer();
});
test.afterAll(() => {
  srv?.server?.close();
});

test('live WS state sync, click-to-open detail popup, and desktop screenshots', async ({
  page,
}) => {
  await page.setViewportSize({ width: 1280, height: 800 });

  const cardsDb = {
    'delegate-live-1': {
      found: true,
      id: 'delegate-live-1',
      name: '前端重构',
      project: 'stand',
      status: 'running',
      brief: '优化登录页样式与校验',
      createdAt: Date.now() - 3000,
    },
    'delegate-live-2': {
      found: true,
      id: 'delegate-live-2',
      name: '单测修复',
      project: 'core',
      status: 'running',
      brief: '修复 WS 重连边界用例',
      createdAt: Date.now() - 8000,
    },
  };

  const { sendWs } = await setupAppRoutes(page, { delegateCards: cardsDb });
  await page.goto(srv.baseUrl + '/');
  await page.waitForSelector('#chat');
  await page.waitForTimeout(300);

  // Mount a Handoff receipt card + two Delegate live cards via renderTool
  await page.evaluate(
    async ({ c1, c2 }) => {
      const { renderTool } = await import('/js/chat.js');
      const { restoreFromBackendHistory } = await import('/js/persistence.js');
      const state = (await import('/js/state.js')).default;
      state.activeSessionId = 'sess-1';

      const handoffPayload =
        '___HANDOFF_RECEIPT_JSON___' +
        JSON.stringify({
          handoffReceipt: {
            botId: 'bot-mail',
            botName: '邮件助手',
            botSessionId: 'bot-sess-mail',
            taskTitle: '发送周报汇总',
            taskDetail: '整理本周进度并发送给研发团队',
            deliveredAt: Date.now(),
          },
        });

      await restoreFromBackendHistory(
        [
          { type: 'user', content: '帮我把这两个后台任务派出去，并把周报转给邮件助手' },
          {
            type: 'tool',
            label: 'HandoffToBot',
            summary: '已转交 邮件助手',
            content: handoffPayload,
            isError: false,
            input: JSON.stringify({ botId: 'bot-mail', taskTitle: '发送周报汇总' }),
          },
        ],
        { sessionId: 'sess-1' }
      );

      renderTool(
        'Delegate',
        '前端重构',
        c1,
        false,
        JSON.stringify({
          name: '前端重构',
          project: 'stand',
          task: '优化登录页样式与校验',
        }),
        'sess-1'
      );

      renderTool(
        'Delegate',
        '单测修复',
        c2,
        false,
        JSON.stringify({
          name: '单测修复',
          project: 'core',
          task: '修复 WS 重连边界用例',
        }),
        'sess-1'
      );
    },
    {
      c1: makeDelegateContent('delegate-live-1', '前端重构', 'stand'),
      c2: makeDelegateContent('delegate-live-2', '单测修复', 'core'),
    }
  );

  const card1 = page.locator('.nf-delegate-card[data-delegate-id="delegate-live-1"]');
  const card2 = page.locator('.nf-delegate-card[data-delegate-id="delegate-live-2"]');
  await expect(card1).toBeVisible();
  await expect(card2).toBeVisible();
  await expect(card1).toHaveAttribute('data-status', 'running');
  await expect(card1.locator('.nf-dc-name')).toHaveText('前端重构');
  await expect(card1.locator('.nf-dc-proj')).toHaveText('stand');
  await expect(card1.locator('.nf-dc-status')).toHaveText('运行中');

  // Verify Delegate card is noticeably more compact than Handoff card
  const handoffBox = await page.locator('.nf-handoff-receipt-card').boundingBox();
  const card1Box = await card1.boundingBox();
  expect(card1Box.height).toBeLessThan(handoffBox.height);
  expect(card1Box.height).toBeLessThan(80);

  await page.screenshot({ path: join(EVIDENCE_DIR, 'desktop-light-running.png') });

  // 1) agentThinking -> 思考中…
  sendWs({ type: 'agentThinking', sessionId: 'sess-1', nodeSessionId: 'delegate-live-1' });
  await expect(card1.locator('.nf-dc-phase')).toHaveText('思考中…');

  // 2) agentToolStart -> 正在调用 Read
  sendWs({
    type: 'agentToolStart',
    sessionId: 'sess-1',
    nodeSessionId: 'delegate-live-1',
    label: 'Read',
  });
  await expect(card1.locator('.nf-dc-phase')).toHaveText('正在调用 Read');

  // 3) agentTextDelta -> 生成回复中…
  sendWs({
    type: 'agentTextDelta',
    sessionId: 'sess-1',
    nodeSessionId: 'delegate-live-1',
    delta: 'ok',
  });
  await expect(card1.locator('.nf-dc-phase')).toHaveText('生成回复中…');

  // 4) agentFrozen -> 已暂停 (neutral, not 待恢复), then agentResumed -> 运行中
  sendWs({
    type: 'agentFrozen',
    sessionId: 'sess-1',
    nodeSessionId: 'delegate-live-2',
    reason: '等待人工确认',
  });
  await expect(card2).toHaveAttribute('data-status', 'frozen');
  await expect(card2.locator('.nf-dc-status')).toHaveText('已暂停');
  await expect(card2.locator('.nf-dc-phase')).toContainText('等待人工确认');

  // 5) agentDone (completed) on card1, agentDone (failed) on card2
  cardsDb['delegate-live-1'] = {
    ...cardsDb['delegate-live-1'],
    status: 'completed',
    resultSummary: '已完成全部校验并输出报告',
    completedAt: Date.now(),
  };
  sendWs({
    type: 'agentDone',
    sessionId: 'sess-1',
    nodeSessionId: 'delegate-live-1',
    summary: '已完成全部校验并输出报告',
  });
  await expect(card1).toHaveAttribute('data-status', 'completed');
  await expect(card1.locator('.nf-dc-status')).toHaveText('已完成');
  await expect(card1.locator('.nf-dc-phase')).toHaveText('已完成全部校验并输出报告');

  cardsDb['delegate-live-2'] = {
    ...cardsDb['delegate-live-2'],
    status: 'failed',
    errorFirstLine: 'TypeError: invalid token',
    completedAt: Date.now(),
  };
  sendWs({
    type: 'agentDone',
    sessionId: 'sess-1',
    nodeSessionId: 'delegate-live-2',
    isError: true,
    error: 'TypeError: invalid token',
  });
  await expect(card2).toHaveAttribute('data-status', 'failed');
  await expect(card2.locator('.nf-dc-status')).toHaveText('失败');
  await expect(card2.locator('.nf-dc-phase')).toHaveText('TypeError: invalid token');

  await page.screenshot({ path: join(EVIDENCE_DIR, 'desktop-light-terminal.png') });

  // Zero horizontal overflow check
  const overflow = await page.evaluate(
    () => document.documentElement.scrollWidth > document.documentElement.clientWidth
  );
  expect(overflow).toBe(false);

  // Click card1 -> opens detail popup (.flow-agent-modal)
  await card1.click();
  await expect(page.locator('.flow-agent-modal')).toBeVisible();
});

test('history replay hydrates status from /api/delegates/:id/card and preserves {{delegate:...}} chips', async ({
  page,
}) => {
  await page.setViewportSize({ width: 1280, height: 800 });
  const now = Date.now();
  await setupAppRoutes(page, {
    delegateCards: {
      'delegate-hist-1': {
        found: true,
        id: 'delegate-hist-1',
        name: '后端单测',
        project: 'core',
        status: 'completed',
        resultSummary: '全部 42 个测试通过',
        createdAt: now - 15000,
        completedAt: now,
      },
    },
  });

  await page.goto(srv.baseUrl + '/');
  await page.waitForSelector('#chat');
  await page.waitForTimeout(300);

  await page.evaluate(
    async ({ content }) => {
      const { restoreFromBackendHistory } = await import('/js/persistence.js');
      const state = (await import('/js/state.js')).default;
      state.activeSessionId = 'sess-1';
      await restoreFromBackendHistory(
        [
          {
            type: 'tool',
            label: 'Delegate',
            summary: '后端单测',
            content,
            isError: false,
            input: JSON.stringify({
              name: '后端单测',
              project: 'core',
              task: '运行核心模块单元测试',
            }),
          },
          {
            type: 'ai',
            text: '已派发后台任务 {{delegate:delegate-hist-1|后端单测}} 进行测试。',
          },
        ],
        { sessionId: 'sess-1' }
      );
    },
    { content: makeDelegateContent('delegate-hist-1', '后端单测', 'core') }
  );

  const histCard = page.locator('.nf-delegate-card[data-delegate-id="delegate-hist-1"]');
  await expect(histCard).toBeVisible();
  await expect(histCard).toHaveAttribute('data-status', 'completed');
  await expect(histCard.locator('.nf-dc-status')).toHaveText('已完成');
  await expect(histCard.locator('.nf-dc-phase')).toHaveText('全部 42 个测试通过');
  await expect(histCard.locator('.nf-dc-elapsed')).toHaveText('15s');

  // Existing {{delegate:...}} ref chip remains intact
  const refChip = page.locator('.delegate-ref-chip[data-delegate-id="delegate-hist-1"]');
  await expect(refChip).toHaveCount(1);
  await expect(refChip).toContainText('后端单测');
});

test('mobile viewport (390x844) dark & light themes with zero horizontal overflow', async ({
  browser,
}) => {
  const context = await browser.newContext({
    viewport: { width: 390, height: 844 },
    hasTouch: true,
    colorScheme: 'dark',
    locale: 'zh-CN',
  });
  const page = await context.newPage();

  const now = Date.now();
  await setupAppRoutes(page, {
    delegateCards: {
      'delegate-mob-1': {
        found: true,
        id: 'delegate-mob-1',
        name: '样式检查',
        project: 'stand-web-ui',
        status: 'running',
        brief: '检查移动端断点与暗色主题对比度',
        createdAt: now - 12000,
      },
      'delegate-mob-2': {
        found: true,
        id: 'delegate-mob-2',
        name: '构建产物',
        project: 'stand',
        status: 'completed',
        resultSummary: 'esbuild 打包 375 模块成功',
        createdAt: now - 24000,
        completedAt: now,
      },
    },
  });

  await page.goto(srv.baseUrl + '/');
  await page.waitForSelector('#chat');
  await page.waitForTimeout(300);

  await page.evaluate(
    async ({ c1, c2 }) => {
      document.documentElement.setAttribute('data-theme', 'dark');
      const { navigateTo } = await import('/js/mobile/navController.js').catch(() => ({}));
      if (typeof navigateTo === 'function') navigateTo('chat');
      const { restoreFromBackendHistory } = await import('/js/persistence.js');
      const state = (await import('/js/state.js')).default;
      state.activeSessionId = 'sess-1';
      const handoffPayload =
        '___HANDOFF_RECEIPT_JSON___' +
        JSON.stringify({
          handoffReceipt: {
            botId: 'bot-qa',
            botName: 'QA 助手',
            botSessionId: 'bot-sess-qa',
            taskTitle: '回归测试',
            taskDetail: '执行移动端与桌面端回归测试',
            deliveredAt: Date.now(),
          },
        });

      await restoreFromBackendHistory(
        [
          {
            type: 'tool',
            label: 'HandoffToBot',
            summary: '已转交 QA 助手',
            content: handoffPayload,
            isError: false,
            input: JSON.stringify({ botId: 'bot-qa', taskTitle: '回归测试' }),
          },
          {
            type: 'tool',
            label: 'Delegate',
            summary: '样式检查',
            content: c1,
            isError: false,
            input: JSON.stringify({
              name: '样式检查',
              project: 'stand-web-ui',
              task: '检查移动端断点与暗色主题对比度',
            }),
          },
          {
            type: 'tool',
            label: 'Delegate',
            summary: '构建产物',
            content: c2,
            isError: false,
            input: JSON.stringify({
              name: '构建产物',
              project: 'stand',
              task: '验证前端打包产物',
            }),
          },
        ],
        { sessionId: 'sess-1' }
      );
    },
    {
      c1: makeDelegateContent('delegate-mob-1', '样式检查', 'stand-web-ui'),
      c2: makeDelegateContent('delegate-mob-2', '构建产物', 'stand'),
    }
  );

  const mobCard1 = page.locator('.nf-delegate-card[data-delegate-id="delegate-mob-1"]');
  const mobCard2 = page.locator('.nf-delegate-card[data-delegate-id="delegate-mob-2"]');
  await expect(mobCard1).toHaveAttribute('data-status', 'running');
  await expect(mobCard2).toHaveAttribute('data-status', 'completed');
  await page.waitForTimeout(350);

  const mobileMetrics = await page.evaluate(() => {
    const docOverflow =
      document.documentElement.scrollWidth > window.innerWidth;
    const cards = Array.from(document.querySelectorAll('.nf-delegate-card'));
    const cardOverflows = cards.map((el) => {
      const r = el.getBoundingClientRect();
      return { left: r.left, right: r.right, iw: window.innerWidth };
    });
    const nameEl = document.querySelector('.nf-dc-name');
    const nameColor = nameEl ? getComputedStyle(nameEl).color : '';
    return { docOverflow, cardOverflows, nameColor };
  });
  expect(mobileMetrics.docOverflow).toBe(false);
  expect(mobileMetrics.nameColor).toBe('rgb(232, 234, 237)');
  for (const r of mobileMetrics.cardOverflows) {
    expect(r.left).toBeGreaterThanOrEqual(0);
    expect(r.right).toBeLessThanOrEqual(r.iw + 0.5);
  }

  await page.screenshot({ path: join(EVIDENCE_DIR, 'mobile-dark-cards.png') });

  // Switch to light theme on mobile
  await page.evaluate(() => {
    document.documentElement.setAttribute('data-theme', 'light');
  });
  await page.screenshot({ path: join(EVIDENCE_DIR, 'mobile-light-cards.png') });

  await context.close();
});

test('displays model, diffStats (+N -M), tokenUsage, calm bg-task waiting, throttling, and 3-viewport screenshots', async ({
  browser,
}) => {
  const now = Date.now();
  const cardsDb = {
    'delegate-meta-1': {
      found: true,
      id: 'delegate-meta-1',
      name: '回执卡片增强',
      project: 'stand',
      status: 'completed',
      resultSummary: '已补齐模型、diff 统计与 token 消耗展示',
      model: 'anthropic/claude-sonnet-4',
      diffStats: { additions: 128, deletions: 34, files: 5 },
      tokenUsage: {
        inputTokens: 12100,
        outputTokens: 6300,
        cacheReadTokens: 4200,
        totalTokens: 18400,
        rounds: 4,
      },
      createdAt: now - 2474000,
      completedAt: now,
    },
    'delegate-readonly-1': {
      found: true,
      id: 'delegate-readonly-1',
      name: '架构巡检与调研',
      project: 'PsCube',
      status: 'completed',
      resultSummary: '只读排查完成，无工作区改动',
      model: 'gemini-4-neon',
      diffStats: { additions: 0, deletions: 0, files: 0 },
      tokenUsage: {
        inputTokens: 3200,
        outputTokens: 800,
        totalTokens: 4000,
        rounds: 1,
      },
      createdAt: now - 45000,
      completedAt: now,
    },
    'delegate-legacy-1': {
      found: true,
      id: 'delegate-legacy-1',
      name: '历史旧记录兼容',
      project: 'core',
      status: 'completed',
      resultSummary: '任务已完成',
      createdAt: now - 60000,
      completedAt: now,
    },
    'delegate-waiting-1': {
      found: true,
      id: 'delegate-waiting-1',
      name: '后台任务等待中',
      project: 'stand',
      status: 'waiting',
      waitingReason: 'bg-task',
      model: 'claude-sonnet-4',
      tokenUsage: {
        inputTokens: 5100,
        outputTokens: 900,
        totalTokens: 6000,
        rounds: 2,
      },
      createdAt: now - 120000,
    },
  };

  const context = await browser.newContext({
    viewport: { width: 1440, height: 900 },
  });
  const page = await context.newPage();
  const { sendWs } = await setupAppRoutes(page, { delegateCards: cardsDb });
  await page.goto(srv.baseUrl + '/');
  await page.waitForSelector('#chat');
  await page.waitForTimeout(300);

  await page.evaluate(
    async ({ c1, c2, c3, c4 }) => {
      const { restoreFromBackendHistory } = await import('/js/persistence.js');
      const state = (await import('/js/state.js')).default;
      state.activeSessionId = 'sess-1';
      await restoreFromBackendHistory(
        [
          { type: 'user', content: '请检查回执卡片的模型、diff 统计、token 消耗与等待状态' },
          {
            type: 'tool',
            label: 'Delegate',
            summary: '回执卡片增强',
            content: c1,
            isError: false,
            input: JSON.stringify({ name: '回执卡片增强', project: 'stand', task: '实现回执卡片增强' }),
          },
          {
            type: 'tool',
            label: 'Delegate',
            summary: '架构巡检与调研',
            content: c2,
            isError: false,
            input: JSON.stringify({ name: '架构巡检与调研', project: 'PsCube', task: '只读排查' }),
          },
          {
            type: 'tool',
            label: 'Delegate',
            summary: '历史旧记录兼容',
            content: c3,
            isError: false,
            input: JSON.stringify({ name: '历史旧记录兼容', project: 'core', task: '兼容旧记录' }),
          },
          {
            type: 'tool',
            label: 'Delegate',
            summary: '后台任务等待中',
            content: c4,
            isError: false,
            input: JSON.stringify({ name: '后台任务等待中', project: 'stand', task: '等待后台子任务' }),
          },
        ],
        { sessionId: 'sess-1' }
      );
    },
    {
      c1: makeDelegateContent('delegate-meta-1', '回执卡片增强', 'stand'),
      c2: makeDelegateContent('delegate-readonly-1', '架构巡检与调研', 'PsCube'),
      c3: makeDelegateContent('delegate-legacy-1', '历史旧记录兼容', 'core'),
      c4: makeDelegateContent('delegate-waiting-1', '后台任务等待中', 'stand'),
    }
  );

  // 1) Completed card with model + diffStats + tokenUsage
  const metaCard = page.locator('.nf-delegate-card[data-delegate-id="delegate-meta-1"]');
  await expect(metaCard).toHaveAttribute('data-status', 'completed');
  await expect(metaCard.locator('.nf-dc-model')).toHaveText('claude-sonnet-4');
  await expect(metaCard.locator('.nf-dc-diff-add')).toHaveText('+128');
  await expect(metaCard.locator('.nf-dc-diff-del')).toHaveText('-34');
  await expect(metaCard.locator('.nf-dc-tokens')).toHaveText('18.4k tok');
  await expect(metaCard.locator('.nf-dc-tokens')).toHaveAttribute('title', /12,100.*6,300.*18,400/);

  // 2) Read-only card: has model + tokenUsage, NO +0 -0 diff noise
  const roCard = page.locator('.nf-delegate-card[data-delegate-id="delegate-readonly-1"]');
  await expect(roCard).toHaveAttribute('data-status', 'completed');
  await expect(roCard.locator('.nf-dc-model')).toHaveText('gemini-4-neon');
  await expect(roCard.locator('.nf-dc-tokens')).toHaveText('4k tok');
  await expect(roCard.locator('.nf-dc-diff')).toHaveCount(0);

  // 3) Legacy card: no model/diff/token -> graceful 2-line fallback (no .nf-dc-meta)
  const legacyCard = page.locator('.nf-delegate-card[data-delegate-id="delegate-legacy-1"]');
  await expect(legacyCard).toHaveAttribute('data-status', 'completed');
  await expect(legacyCard.locator('.nf-dc-meta')).toHaveCount(0);

  // 4) Waiting on background task: shows 等待后台 (NEVER 待恢复), neutral pill (not amber/red)
  const waitCard = page.locator('.nf-delegate-card[data-delegate-id="delegate-waiting-1"]');
  await expect(waitCard).toHaveAttribute('data-status', 'waiting');
  await expect(waitCard.locator('.nf-dc-status')).toHaveText('等待后台');
  await expect(waitCard.locator('.nf-dc-phase')).toHaveText('正在等待后台任务完成');

  // Even when activeAgents arrives with freeze: { frozen: false } and bgWaitingCount: 2,
  // it must stay waiting / 等待后台 and NEVER flip to frozen / 待恢复!
  sendWs({
    type: 'activeAgents',
    agents: [
      {
        sessionId: 'delegate-waiting-1',
        status: 'Waiting',
        bgWaitingCount: 2,
        freeze: { frozen: false, reasonWire: '', kindWire: '' },
      },
    ],
  });
  await page.waitForTimeout(100);
  await expect(waitCard).toHaveAttribute('data-status', 'waiting');
  await expect(waitCard.locator('.nf-dc-status')).toHaveText('等待后台');

  const waitPillColor = await waitCard
    .locator('.nf-dc-status')
    .evaluate((el) => getComputedStyle(el).color);
  // Neutral muted text, NOT amber (#d97706 = rgb(217, 119, 6)) or red (#dc2626 = rgb(220, 38, 38))
  expect(waitPillColor).not.toBe('rgb(217, 119, 6)');
  expect(waitPillColor).not.toBe('rgb(220, 38, 38)');

  // 5) Throttling check: burst of streaming tool/delta frames on waiting->running card
  // does not synchronously repaint on every frame
  sendWs({ type: 'agentStart', sessionId: 'sess-1', nodeSessionId: 'delegate-waiting-1' });
  await expect(waitCard).toHaveAttribute('data-status', 'running');
  await page.evaluate(() => {
    window.__dcMutations = 0;
    const target = document.querySelector(
      '.nf-delegate-card[data-delegate-id="delegate-waiting-1"] .nf-dc-phase'
    );
    const obs = new MutationObserver(() => {
      window.__dcMutations += 1;
    });
    obs.observe(target, { childList: true, characterData: true, subtree: true });
    window.__dcObs = obs;
  });
  for (let i = 0; i < 10; i++) {
    sendWs({
      type: 'agentToolStart',
      sessionId: 'sess-1',
      nodeSessionId: 'delegate-waiting-1',
      label: `Tool${i}`,
    });
  }
  await page.waitForTimeout(200);
  const immediateMutations = await page.evaluate(() => window.__dcMutations);
  expect(immediateMutations).toBeLessThanOrEqual(1);
  await page.waitForTimeout(1600);
  await expect(waitCard.locator('.nf-dc-phase')).toHaveText('正在调用 Tool9');
  await page.evaluate(() => window.__dcObs?.disconnect());

  // Restore waiting state for clean 3-viewport screenshots
  sendWs({
    type: 'activeAgents',
    agents: [
      {
        sessionId: 'delegate-waiting-1',
        status: 'Waiting',
        bgWaitingCount: 2,
        freeze: { frozen: false },
      },
    ],
  });
  await expect(waitCard).toHaveAttribute('data-status', 'waiting');

  // Desktop Light 1440x900
  await page.evaluate(() => document.documentElement.setAttribute('data-theme', 'light'));
  await page.waitForTimeout(150);
  const desktopLightOverflow = await page.evaluate(
    () => document.documentElement.scrollWidth > document.documentElement.clientWidth
  );
  expect(desktopLightOverflow).toBe(false);
  await page.screenshot({ path: join(EVIDENCE_DIR, 'desktop-light-1440x900.png') });

  // Desktop Dark 1440x900
  await page.evaluate(() => document.documentElement.setAttribute('data-theme', 'dark'));
  await page.waitForTimeout(150);
  const desktopDarkOverflow = await page.evaluate(
    () => document.documentElement.scrollWidth > document.documentElement.clientWidth
  );
  expect(desktopDarkOverflow).toBe(false);
  await page.screenshot({ path: join(EVIDENCE_DIR, 'desktop-dark-1440x900.png') });

  // Mobile 390x844
  await page.setViewportSize({ width: 390, height: 844 });
  await page.evaluate(async () => {
    const { navigateTo } = await import('/js/mobile/navController.js').catch(() => ({}));
    if (typeof navigateTo === 'function') navigateTo('chat');
  });
  await page.waitForTimeout(250);
  await expect(metaCard).toBeVisible();
  const mobileOverflow = await page.evaluate(
    () => document.documentElement.scrollWidth > document.documentElement.clientWidth
  );
  expect(mobileOverflow).toBe(false);
  await page.screenshot({ path: join(EVIDENCE_DIR, 'mobile-390x844.png') });

  await context.close();
});

test('live delegateStatsUpdate pushes real-time diff/netTokens with rolling flip counter and captures desktop/mobile evidence', async ({
  browser,
}) => {
  const TASK_EVIDENCE_DIR = resolve('../../tmp/task-delegate-card-diff-token-model-switch-20261211/evidence');
  mkdirSync(TASK_EVIDENCE_DIR, { recursive: true });

  const now = Date.now();
  const cardsDb = {
    'delegate-live-flip-1': {
      found: true,
      id: 'delegate-live-flip-1',
      name: '笔记极简与入插件',
      project: 'stand',
      status: 'running',
      liveRunning: true,
      model: 'gemini-4-hydrogen',
      diffStats: { additions: 14, deletions: 3, files: 2, source: 'worktree' },
      tokenUsage: {
        inputTokens: 42000,
        outputTokens: 1800,
        cacheReadTokens: 35000,
        totalTokens: 43800,
        netTokens: 8800,
        rounds: 3,
      },
      createdAt: now - 48000,
    },
  };

  const context = await browser.newContext({
    viewport: { width: 1440, height: 900 },
  });
  const page = await context.newPage();
  const { sendWs } = await setupAppRoutes(page, { delegateCards: cardsDb });
  await page.goto(srv.baseUrl + '/');
  await page.waitForSelector('#chat');
  await page.waitForTimeout(300);

  await page.evaluate(
    async ({ c1 }) => {
      const { restoreFromBackendHistory } = await import('/js/persistence.js');
      const state = (await import('/js/state.js')).default;
      state.activeSessionId = 'sess-1';
      await restoreFromBackendHistory(
        [
          { type: 'user', content: '实时统计与翻转动效测试' },
          {
            type: 'tool',
            label: 'Delegate',
            summary: '笔记极简与入插件',
            content: c1,
            isError: false,
            input: JSON.stringify({ name: '笔记极简与入插件', project: 'stand', task: '实时推送验证' }),
          },
        ],
        { sessionId: 'sess-1' }
      );
    },
    { c1: makeDelegateContent('delegate-live-flip-1', '笔记极简与入插件', 'stand') }
  );

  const card = page.locator('.nf-delegate-card[data-delegate-id="delegate-live-flip-1"]');
  await expect(card).toHaveAttribute('data-status', 'running');
  await expect(card.locator('.nf-dc-diff-add')).toHaveText('+14');
  await expect(card.locator('.nf-dc-diff-del')).toHaveText('-3');
  // Displays netTokens (8.8k) instead of cache-inflated totalTokens (43.8k)
  await expect(card.locator('.nf-dc-tokens')).toHaveText('8.8k tok');

  // Push real-time delegateStatsUpdate over WS
  sendWs({
    type: 'delegateStatsUpdate',
    sessionId: 'sess-1',
    nodeSessionId: 'delegate-live-flip-1',
    diffStats: { additions: 42, deletions: 9, files: 4, source: 'worktree' },
    tokenUsage: {
      inputTokens: 120000,
      outputTokens: 3200,
      cacheReadTokens: 108000,
      totalTokens: 123200,
      netTokens: 15200,
      rounds: 7,
    },
  });

  // Wait for throttled refresh + check rolling flip counter DOM & tabular-nums
  await expect(card.locator('.nf-dc-diff-add')).toHaveText('+42');
  await expect(card.locator('.nf-dc-diff-del')).toHaveText('-9');
  await expect(card.locator('.nf-dc-tokens')).toHaveText('15.2k tok');

  const flipCheck = await card.evaluate((el) => {
    const flipping = el.querySelectorAll('.nf-dc-flip-char.is-flipping-up');
    const prevs = Array.from(flipping).map((n) => n.getAttribute('data-prev'));
    const rightEl = el.querySelector('.nf-dc-meta-right');
    const tabular = rightEl ? getComputedStyle(rightEl).fontVariantNumeric : '';
    return { flipCount: flipping.length, prevs, tabular };
  });
  expect(flipCheck.flipCount).toBeGreaterThan(0);
  expect(flipCheck.tabular).toContain('tabular-nums');

  // Desktop Dark 1440x900 screenshot
  await page.evaluate(() => document.documentElement.setAttribute('data-theme', 'dark'));
  await page.waitForTimeout(260);
  await page.screenshot({ path: join(TASK_EVIDENCE_DIR, 'desktop-dark-1440x900.png') });

  // Mobile Dark 390x844 screenshot
  await page.setViewportSize({ width: 390, height: 844 });
  await page.evaluate(async () => {
    const { navigateTo } = await import('/js/mobile/navController.js').catch(() => ({}));
    if (typeof navigateTo === 'function') navigateTo('chat');
  });
  await page.waitForTimeout(250);
  await expect(card).toBeVisible();
  const mobileOverflow = await page.evaluate(
    () => document.documentElement.scrollWidth > document.documentElement.clientWidth
  );
  expect(mobileOverflow).toBe(false);
  await page.screenshot({ path: join(TASK_EVIDENCE_DIR, 'mobile-dark-390x844.png') });

  await context.close();
});
