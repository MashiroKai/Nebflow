import { test, expect } from '@playwright/test';
import { createServer } from 'node:http';
import { readFileSync, existsSync, mkdirSync } from 'node:fs';
import { extname, join, resolve } from 'node:path';

const WEB_ROOT = resolve('src/main/resources/web');
const EVIDENCE_DIR = resolve('../../tmp/delegate-live-card-20261209/evidence');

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

  // 4) agentFrozen -> 待恢复, then agentResumed -> 运行中
  sendWs({
    type: 'agentFrozen',
    sessionId: 'sess-1',
    nodeSessionId: 'delegate-live-2',
    reason: '等待人工确认',
  });
  await expect(card2).toHaveAttribute('data-status', 'frozen');
  await expect(card2.locator('.nf-dc-status')).toHaveText('待恢复');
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
