import { test, expect } from '@playwright/test';
import { createServer } from 'node:http';
import { readFileSync, existsSync, mkdirSync } from 'node:fs';
import { extname, join, resolve } from 'node:path';

const WEB_ROOT = resolve('src/main/resources/web');
const EVIDENCE_DIR = resolve('../../tmp/feat-handoff-one-shot-and-global-ref-chips-20261208/evidence');

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'application/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.json': 'application/json; charset=utf-8'
};

function startStaticServer() {
  return new Promise((resolvePromise) => {
    const server = createServer((req, res) => {
      const urlPath = (req.url || '/').split('?')[0];
      const rel = urlPath === '/' ? 'index.html' : urlPath.replace(/^\/+/, '');
      const full = join(WEB_ROOT, rel);
      if (existsSync(full)) {
        res.writeHead(200, { 'Content-Type': MIME[extname(full)] || 'application/octet-stream' });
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

async function setupAppRoutes(page, { onHandoffSelect } = {}) {
  await page.addInitScript(() => {
    localStorage.setItem('nebflow_token', 'test');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('stand_sw', '0');
  });
  await page.route('**/api/neblink/status', (route) =>
    route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ configured: false }) })
  );
  await page.route('**/api/bots', (route) =>
    route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify({ bots: [], tempSessions: [] })
    })
  );
  await page.route('**/api/sessions/msg-token/**', (route) =>
    route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify({
        found: true,
        token: '3b24d4b8-000001',
        sessionId: 'sess-temp-1',
        sessionName: '临时会话',
        ts: Date.now(),
        text: '请将刚才的任务「转发能力连通性测试」使用 HandoffToBot 转交给 Bot「邮件助手」。'
      })
    })
  );
  await page.route('**/api/delegates/*/card/digest', (route) =>
    route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify({
        state: 'ready',
        title: 'Handoff 单次锁定与全局引用芯片',
        summary: '已完成 Handoff 单次锁定与全局引用芯片渲染',
        source: 'cache'
      })
    })
  );
  await page.route('**/api/delegates/*/card', (route) =>
    route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify({
        found: true,
        id: 'del-123',
        state: 'completed',
        target: 'stand',
        model: 'gemini',
        brief: '检查 HandoffToBot 单次消费与全局 {{msg:...}} / {{delegate:...}} 芯片',
        briefPresent: true,
        createdAt: Date.now()
      })
    })
  );
  if (onHandoffSelect) {
    await page.route('**/api/sessions/*/handoff/select', onHandoffSelect);
  }
  await page.routeWebSocket(/\/ws/, (ws) => {
    const pushInit = () => {
      ws.send(JSON.stringify({ type: 'configData', config: '{}', configured: true, onboarding: 'done' }));
      ws.send(JSON.stringify({
        type: 'sessionList',
        sessions: [{ id: 'sess-1', name: 'Test Session', agentName: 'Nebula' }],
        folders: [],
        activeId: 'sess-1'
      }));
    };
    pushInit();
    ws.onMessage((msg) => {
      try {
        const data = JSON.parse(String(msg));
        if (data.type === 'init' || data.type === 'auth' || data.type === 'getConfig') {
          pushInit();
        }
      } catch {
        // ignore
      }
    });
  });
}

let srv;
test.beforeAll(async () => {
  mkdirSync(EVIDENCE_DIR, { recursive: true });
  srv = await startStaticServer();
});

test.afterAll(() => {
  srv?.server?.closeAllConnections?.();
  srv?.server?.close();
});

test('Handoff selection card is one-shot (locks immediately, prevents double-click, stays disabled on replay) and renders global ref chips with popovers', async ({ browser }) => {
  const context = await browser.newContext({ viewport: { width: 1280, height: 800 }, deviceScaleFactor: 1 });
  const page = await context.newPage();
  const pageErrors = [];
  page.on('pageerror', (err) => pageErrors.push(err.message));

  let selectCallCount = 0;
  let resolveSelectRequest;
  await setupAppRoutes(page, {
    onHandoffSelect: async (route) => {
      selectCallCount += 1;
      await new Promise((r) => {
        resolveSelectRequest = r;
      });
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({
          status: 'delivered',
          handoffId: 'handoff-e2e-001',
          selectedBotId: 'bot-a',
          selectedBotName: 'AlphaBot',
          deliveredAt: Date.now(),
          receipt: {
            botId: 'bot-a',
            botName: 'AlphaBot',
            botSessionId: 'bot-sess-a',
            taskTitle: '转发能力连通性测试',
            taskDetail: '用户原始指令：{{msg:3b24d4b8-000001|转发指令}}\n关联任务：{{delegate:del-123|任务一}}',
            deliveredAt: Date.now()
          }
        })
      });
    }
  });

  await page.goto(srv.baseUrl + '/');
  await page.waitForSelector('#chat');
  await page.waitForTimeout(300);

  // 1. Mount selection_required card in #chat via persistence.js
  await page.evaluate(async () => {
    const { restoreFromBackendHistory } = await import('/js/persistence.js');
    const state = (await import('/js/state.js')).default;
    state.activeSessionId = 'sess-1';
    const selPayload = {
      status: 'selection_required',
      handoffId: 'handoff-e2e-001',
      taskTitle: '转发能力连通性测试 · {{msg:3b24d4b8-000001|转发指令}}',
      taskDetail: '请转交给合适的 Bot',
      contextRefs: [],
      availableBots: [
        { id: 'bot-a', name: 'AlphaBot', intro: '处理邮件与 {{delegate:del-123|任务一}}' },
        { id: 'bot-b', name: 'BetaBot', intro: '通用助手' }
      ]
    };
    restoreFromBackendHistory([
      {
        type: 'tool',
        label: 'HandoffToBot',
        summary: '选择目标 Bot',
        content: JSON.stringify(selPayload),
        isError: false
      }
    ], { sessionId: 'sess-1' });
  });

  const selectCard = page.locator('#chat .nf-bot-select-card').first();
  await expect(selectCard).toBeVisible();
  const botButtons = selectCard.locator('.nf-bs-item');
  await expect(botButtons).toHaveCount(2);

  // Verify ref chips inside selection card title & intro
  await expect(selectCard.locator('.nf-bs-task .msg-token-chip')).toHaveCount(1);
  await expect(selectCard.locator('.nf-bs-intro .delegate-ref-chip')).toHaveCount(1);

  // 2. Click AlphaBot twice rapidly while request is in flight
  await botButtons.nth(0).click();
  await expect(selectCard).toHaveClass(/is-submitting/);
  await expect(botButtons.nth(0)).toBeDisabled();
  await expect(botButtons.nth(1)).toBeDisabled();
  await botButtons.nth(1).click({ force: true });
  expect(selectCallCount).toBe(1);

  // Complete the in-flight request
  resolveSelectRequest();

  // 3. Verify card transitions to permanent consumed state & receipt card renders with chips
  await expect(selectCard).toHaveClass(/is-consumed/);
  await expect(botButtons.nth(0)).toHaveClass(/selected/);
  await expect(botButtons.nth(0).locator('.nf-bs-go')).toHaveText('已转交');
  await expect(botButtons.nth(0)).toBeDisabled();
  await expect(botButtons.nth(1)).toBeDisabled();

  const receiptCard = page.locator('#chat .nf-handoff-receipt-card').first();
  await expect(receiptCard).toBeVisible();
  await expect(receiptCard).toHaveAttribute('data-expanded', '0');
  await receiptCard.click();
  await expect(receiptCard).toHaveAttribute('data-expanded', '1');
  await expect(receiptCard.locator('.nf-hr-detail .msg-token-chip')).toHaveCount(1);
  await expect(receiptCard.locator('.nf-hr-detail .delegate-ref-chip')).toHaveCount(1);
  await expect(receiptCard.locator('.nf-hr-detail')).not.toContainText('{{msg:');
  await expect(receiptCard.locator('.nf-hr-detail')).not.toContainText('{{delegate:');

  await page.screenshot({ path: join(EVIDENCE_DIR, '01-handoff-consumed-and-receipt-chips.png') });

  // 4. Click {{msg:...}} chip inside handoff receipt card -> popover opens
  await receiptCard.locator('.nf-hr-detail .msg-token-chip').click();
  const msgPop = page.locator('.msg-token-pop:not(.delegate-ref-pop)');
  await expect(msgPop).toBeVisible();
  await expect(msgPop).toContainText('请将刚才的任务「转发能力连通性测试」');
  await page.screenshot({ path: join(EVIDENCE_DIR, '02-handoff-msg-chip-popover.png') });

  // Close with Escape
  await page.keyboard.press('Escape');
  await expect(msgPop).toHaveCount(0);

  // 5. Click {{delegate:...}} chip inside handoff receipt card -> delegate popover opens
  await receiptCard.locator('.nf-hr-detail .delegate-ref-chip').click();
  const delPop = page.locator('.delegate-ref-pop');
  await expect(delPop).toBeVisible();
  await expect(delPop).toContainText('检查 HandoffToBot 单次消费');
  await page.screenshot({ path: join(EVIDENCE_DIR, '03-delegate-chip-popover.png') });

  // Close by clicking outside
  await page.locator('#chat').click({ position: { x: 10, y: 10 } });
  await expect(delPop).toHaveCount(0);

  // 6. Verify refresh/replay with consumed=true stays permanently disabled
  await page.evaluate(async () => {
    const { restoreFromBackendHistory } = await import('/js/persistence.js');
    const consumedPayload = {
      status: 'selection_required',
      handoffId: 'handoff-e2e-001',
      consumed: true,
      selectedBotId: 'bot-a',
      selectedBotName: 'AlphaBot',
      taskTitle: '转发能力连通性测试',
      availableBots: [
        { id: 'bot-a', name: 'AlphaBot', intro: '处理邮件' },
        { id: 'bot-b', name: 'BetaBot', intro: '通用助手' }
      ]
    };
    restoreFromBackendHistory([
      {
        type: 'tool',
        label: 'HandoffToBot',
        summary: '选择目标 Bot',
        content: JSON.stringify(consumedPayload),
        isError: false
      }
    ], { sessionId: 'sess-1' });
  });
  const replayedCard = page.locator('#chat .nf-bot-select-card').first();
  await expect(replayedCard).toHaveClass(/is-consumed/);
  await expect(replayedCard.locator('.nf-bs-item').nth(0)).toBeDisabled();
  await expect(replayedCard.locator('.nf-bs-item').nth(1)).toBeDisabled();
  await expect(replayedCard.locator('.nf-bs-item').nth(0).locator('.nf-bs-go')).toHaveText('已转交');

  // 7. Verify user bubble & plain-text ref helper render chips (including unresolved fallback)
  await page.evaluate(async () => {
    const { appendTextWithMentions, appendTextWithRefs } = await import('/js/utils.js');
    const chat = document.getElementById('chat');
    const userRow = document.createElement('div');
    userRow.className = 'row user';
    const bubble = document.createElement('div');
    bubble.className = 'bubble user';
    appendTextWithMentions(
      bubble,
      '用户气泡：{{msg:3b24d4b8-000001|转发指令}} 和 {{delegate:del-123|任务一}} 以及 [引用未能解析：{{msg:bad}}] 原因：格式残缺'
    );
    userRow.appendChild(bubble);
    chat.appendChild(userRow);

    const plainBox = document.createElement('div');
    plainBox.id = 'plain-ref-test';
    appendTextWithRefs(plainBox, '普通文本：{{msg:3b24d4b8-000001|转发指令}} / {{delegate:del-123|任务一}}');
    chat.appendChild(plainBox);
  });

  await expect(page.locator('#chat .row.user .msg-token-chip')).toHaveCount(1);
  await expect(page.locator('#chat .row.user .delegate-ref-chip')).toHaveCount(1);
  await expect(page.locator('#chat .row.user .msg-token-fallback')).toHaveCount(1);
  await expect(page.locator('#plain-ref-test .msg-token-chip')).toHaveCount(1);
  await expect(page.locator('#plain-ref-test .delegate-ref-chip')).toHaveCount(1);

  // Clicking chip inside user bubble also opens popover
  await page.locator('#chat .row.user .msg-token-chip').click();
  await expect(page.locator('.msg-token-pop:not(.delegate-ref-pop)')).toBeVisible();
  await page.keyboard.press('Escape');

  expect(pageErrors).toEqual([]);
  await context.close();
});
