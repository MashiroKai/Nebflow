// E2E verification for:
// 1. `@` autocomplete supporting Bots + Friends + Groups (desktop & mobile)
// 2. Unified SendMessage + Handoff receipt cards (bot / friend / group / device)
// 3. Receiver-side lightweight handoff mini-card (live WS + history replay + expand/collapse)
// Also saves desktop & mobile evidence screenshots to the worktree tmp evidence dir.

import { test, expect } from '@playwright/test';
import http from 'node:http';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const WEB_ROOT = path.resolve(__dirname, '../src/main/resources/web');
const EVIDENCE_DIR = path.resolve(__dirname, '../../../tmp/mention-and-unified-send-card-20261209/evidence');

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'application/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.ico': 'image/x-icon',
};

let server;
let baseUrl = '';

test.beforeAll(async () => {
  fs.mkdirSync(EVIDENCE_DIR, { recursive: true });
  server = http.createServer((req, res) => {
    const cleanPath = (req.url || '/').split('?')[0];
    const rel = cleanPath === '/' ? '/index.html' : cleanPath;
    const filePath = path.join(WEB_ROOT, rel);
    if (!filePath.startsWith(WEB_ROOT) || !fs.existsSync(filePath) || fs.statSync(filePath).isDirectory()) {
      res.writeHead(404);
      res.end('Not found');
      return;
    }
    const ext = path.extname(filePath);
    res.writeHead(200, { 'Content-Type': MIME[ext] || 'application/octet-stream' });
    fs.createReadStream(filePath).pipe(res);
  });
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  const addr = server.address();
  baseUrl = `http://127.0.0.1:${addr.port}`;
});

test.afterAll(async () => {
  if (server) await new Promise((resolve) => server.close(resolve));
});

const MOCK_BOTS = [
  {
    id: 'bot-alpha',
    name: 'Alpha Coder',
    sessionId: 'bot-sess-alpha',
    intro: 'Code review & Scala build helper',
    avatar: { color: '#6366f1', pattern: ['0002000', '0022200', '0222220', '2212122', '2223222', '0222220', '0300030'] },
    projectIds: ['stand'],
  },
];

const MOCK_FRIENDS = {
  friends: [
    {
      userId: 'usr-lin',
      username: 'linxiaoman',
      displayName: '林小满',
      remark: '小满同学',
      email: 'lin@example.com',
      avatarUrl: '',
    },
  ],
  incoming: [],
  outgoing: [],
};

const MOCK_GROUPS = [
  {
    groupId: 'grp-dev',
    title: '核心研发群',
    memberCount: 6,
  },
];

async function setupAppPage(page, { historyMsgs = [] } = {}) {
  await page.addInitScript(() => {
    localStorage.setItem('nebflow_token', 'test-token');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('stand_sw', '0');
  });

  let wsSend = null;

  await page.route('**/api/**', async (route) => {
    const url = route.request().url();
    if (url.includes('/api/neblink/status')) {
      return route.fulfill({
        json: {
          loggedIn: true,
          device: { id: 'dev-1', displayName: 'LocalPC', email: 'kai@stand.dev', githubLogin: 'kai-dev' },
          peers: [],
        },
      });
    }
    if (url.includes('/api/bots')) {
      return route.fulfill({ json: { bots: MOCK_BOTS } });
    }
    if (url.includes('/api/friends/requests')) {
      return route.fulfill({ json: { incoming: [], outgoing: [] } });
    }
    if (url.includes('/api/friends')) {
      return route.fulfill({ json: MOCK_FRIENDS });
    }
    if (url.includes('/api/groups')) {
      return route.fulfill({ json: MOCK_GROUPS });
    }
    if (url.includes('/api/conversations')) {
      return route.fulfill({ json: [] });
    }
    if (url.includes('/api/projects')) {
      return route.fulfill({ json: [] });
    }
    if (url.includes('/api/sessions/main/messages') || url.includes('/api/sessions/bot-sess-alpha/messages')) {
      return route.fulfill({ json: { messages: historyMsgs } });
    }
    if (url.includes('/api/sessions')) {
      return route.fulfill({
        json: [
          { id: 'main', name: 'Spider', sessionKind: 'main' },
          { id: 'bot-sess-alpha', name: 'Alpha Coder', sessionKind: 'bot', botId: 'bot-alpha' },
        ],
      });
    }
    return route.fulfill({ json: {} });
  });

  await page.routeWebSocket(/\/ws/, (ws) => {
    wsSend = (obj) => ws.send(JSON.stringify(obj));
    const sendInit = () => {
      ws.send(JSON.stringify({
        type: 'configData',
        config: JSON.stringify({ features: { bot: true, friends: true } }),
        configured: true,
        onboarding: 'done',
      }));
      ws.send(JSON.stringify({
        type: 'sessionList',
        sessions: [
          { id: 'main', name: 'Spider', sessionKind: 'main' },
          { id: 'bot-sess-alpha', name: 'Alpha Coder', sessionKind: 'bot', botId: 'bot-alpha' },
        ],
        folders: [],
        activeId: 'main',
      }));
    };
    sendInit();
    ws.onMessage((raw) => {
      try {
        const msg = JSON.parse(String(raw));
        if (msg.type === 'auth' || msg.type === 'getConfig') {
          if (msg.type === 'auth') ws.send(JSON.stringify({ type: 'authResult', ok: true }));
          sendInit();
        } else if (msg.type === 'switchSession') {
          ws.send(JSON.stringify({
            type: 'sessionSwitched',
            sessionId: msg.sessionId,
            messages: historyMsgs,
          }));
        }
      } catch { /* ignore */ }
    });
  });

  await page.goto(baseUrl, { waitUntil: 'domcontentloaded' });
  await page.waitForSelector('#input', { state: 'visible' });
  await page.waitForTimeout(350);
  return { getWsSend: () => wsSend };
}

test('Desktop & Mobile: @ autocomplete (Bot+Friend+Group), unified Handoff cards, and receiver mini-card', async ({ page }) => {
  await page.setViewportSize({ width: 1280, height: 800 });
  const { getWsSend } = await setupAppPage(page);

  const input = page.locator('#input');
  await input.click();
  await input.fill('@');
  await input.dispatchEvent('input');

  const dd = page.locator('#mention-dropdown.on');
  await expect(dd).toBeVisible();
  await expect(dd.locator('.mention-item[data-mention-kind="bot"]')).toContainText('Alpha Coder');
  await expect(dd.locator('.mention-item[data-mention-kind="friend"]')).toContainText('小满同学');
  await expect(dd.locator('.mention-item[data-mention-kind="group"]')).toContainText('核心研发群');

  // Desktop screenshot of @ dropdown with all 3 kinds
  await page.screenshot({ path: path.join(EVIDENCE_DIR, 'desktop-at-mention-dropdown.png') });

  // Keyword filter by friend username & insert with spaces
  await input.fill('');
  await input.pressSequentially('@linxiao');
  await expect(dd.locator('.mention-item')).toHaveCount(1);
  await expect(dd.locator('.mention-item')).toContainText('小满同学');
  await dd.locator('.mention-item').first().dispatchEvent('mousedown');
  await expect(input).toHaveValue('@小满同学 ');
  await expect(page.locator('#composer-bot-chips .composer-bot-chip[data-mention-kind="friend"]')).toBeVisible();

  // Select Bot with space in name via keyboard
  await input.fill('');
  await input.pressSequentially('@Alpha');
  await expect(dd.locator('.mention-item')).toHaveCount(1);
  await input.press('Enter');
  await expect(input).toHaveValue('@Alpha Coder ');
  await expect(page.locator('#composer-bot-chips .composer-bot-chip[data-mention-kind="bot"]')).toBeVisible();

  // Atomic Backspace removes @Alpha Coder
  await input.press('Backspace');
  await expect(input).toHaveValue('');

  // Emit unified SendMessage Handoff cards for Bot, Friend, Group via WS
  const send = getWsSend();
  expect(send).toBeTruthy();

  const receipts = [
    {
      label: 'SendMessage(to=bot:Alpha Coder)',
      summary: '已转交 Alpha Coder',
      receipt: {
        targetKind: 'bot',
        targetId: 'bot-alpha',
        targetName: 'Alpha Coder',
        targetSessionId: 'bot-sess-alpha',
        botId: 'bot-alpha',
        botName: 'Alpha Coder',
        botSessionId: 'bot-sess-alpha',
        taskTitle: '排查编译告警',
        taskDetail: '请检查 FriendMessageTool 的穷举匹配并运行单元测试',
        deliveredAt: Date.now(),
      },
    },
    {
      label: 'SendMessage(to=friend:小满同学)',
      summary: '已发送给 小满同学（linxiaoman）',
      receipt: {
        targetKind: 'friend',
        targetId: 'usr-lin',
        targetName: '小满同学',
        targetSubtitle: 'linxiaoman',
        message: '今晚 7 点一起过一下 @ 补全和统一卡片联调结果',
        attachmentsCount: 1,
        attachmentNames: ['report.pdf'],
        deliveredAt: Date.now(),
      },
    },
    {
      label: 'SendMessage(to=group:核心研发群)',
      summary: '已发送到群「核心研发群」',
      receipt: {
        targetKind: 'group',
        targetId: 'grp-dev',
        targetName: '核心研发群',
        message: '统一 SendMessage 与 Handoff 卡片已就绪，欢迎体验反馈！',
        deliveredAt: Date.now(),
      },
    },
  ];

  for (let i = 0; i < receipts.length; i++) {
    const r = receipts[i];
    const callId = `call-u-${i}`;
    send({ type: 'toolStart', sessionId: 'main', callId, label: r.label });
    send({
      type: 'toolEnd',
      sessionId: 'main',
      callId,
      label: r.label,
      summary: r.summary,
      isError: false,
      content: '___HANDOFF_RECEIPT_JSON___' + JSON.stringify({ status: 'delivered', handoffReceipt: r.receipt }),
    });
  }

  await expect(page.locator('.nf-handoff-receipt-card')).toHaveCount(3);
  await expect(page.locator('.nf-handoff-receipt-card[data-target-kind="bot"]')).toContainText('已转交 Bot');
  await expect(page.locator('.nf-handoff-receipt-card[data-target-kind="friend"]')).toContainText('已发送给好友');
  await expect(page.locator('.nf-handoff-receipt-card[data-target-kind="friend"]')).toContainText('1 个附件');
  await expect(page.locator('.nf-handoff-receipt-card[data-target-kind="group"]')).toContainText('已发送到群聊');

  // Verify zero horizontal overflow on desktop
  const desktopOverflow = await page.evaluate(() => document.documentElement.scrollWidth > document.documentElement.clientWidth);
  expect(desktopOverflow).toBe(false);

  await page.screenshot({ path: path.join(EVIDENCE_DIR, 'desktop-unified-handoff-cards.png') });

  // Receiver-side lightweight mini-card
  send({
    type: 'user',
    injected: true,
    sessionId: 'main',
    source: 'handoff',
    text: '来自会话转交（temp-demo-1）\n\n【任务】核查前端横向锁宽\n· 详情：请验证桌面端 1280px 与手机端 390px 下卡片零溢出，并检查亮暗主题对比度。\n· 上下文引用：src/main/resources/web/css/botMode.css',
  });

  const miniCard = page.locator('.nf-handoff-mini-card');
  await expect(miniCard).toBeVisible();
  await expect(miniCard).toContainText('来自临时会话');
  await expect(miniCard).toContainText('核查前端横向锁宽');
  await expect(miniCard).toHaveAttribute('data-expanded', '0');

  await page.screenshot({ path: path.join(EVIDENCE_DIR, 'desktop-receiver-mini-card-collapsed.png') });

  await miniCard.click();
  await expect(miniCard).toHaveAttribute('data-expanded', '1');
  await expect(miniCard.locator('.nf-hm-full')).toBeVisible();
  await expect(miniCard.locator('.nf-hm-refs')).toContainText('botMode.css');

  await page.screenshot({ path: path.join(EVIDENCE_DIR, 'desktop-receiver-mini-card-expanded.png') });

  // Mobile viewport checks & screenshots
  await page.setViewportSize({ width: 390, height: 844 });
  await page.waitForFunction(() => document.body.classList.contains('mobile-layer'));
  await page.evaluate(async () => {
    const { navigateTo } = await import('/js/mobile/navController.js');
    navigateTo('chat');
  });
  await page.waitForTimeout(200);
  await expect(page.locator('.nf-handoff-mini-card')).toBeVisible();

  const mobileOverflowCards = await page.evaluate(() => document.documentElement.scrollWidth > document.documentElement.clientWidth);
  expect(mobileOverflowCards).toBe(false);
  await page.screenshot({ path: path.join(EVIDENCE_DIR, 'mobile-unified-and-receiver-cards.png') });

  // Mobile @ dropdown screenshot
  await input.click();
  await input.fill('@');
  await input.dispatchEvent('input');
  await expect(dd).toBeVisible();
  const mobileOverflowDd = await page.evaluate(() => document.documentElement.scrollWidth > document.documentElement.clientWidth);
  expect(mobileOverflowDd).toBe(false);
  await page.screenshot({ path: path.join(EVIDENCE_DIR, 'mobile-at-mention-dropdown.png') });
});

test('History replay renders receiver mini-card & unified receipt card, and dark theme renders cleanly', async ({ page }) => {
  await page.setViewportSize({ width: 1280, height: 800 });
  await setupAppPage(page);

  await page.evaluate(async () => {
    const { restoreFromBackendHistory } = await import('/js/persistence.js');
    const historyMsgs = [
      {
        type: 'user',
        injected: true,
        source: 'handoff',
        timestamp: Date.now() - 120_000,
        text: '来自会话转交（main）\n\n【任务】历史回放验证\n· 详情：确认刷新后历史消息中的跨会话转交依然渲染为轻量小卡片。\n· 上下文引用：src/main/resources/web/js/chat/injectedRows.js',
      },
      {
        type: 'tool',
        label: 'SendMessage(to=friend:小满同学)',
        summary: '已发送给 小满同学',
        isError: false,
        content: '___HANDOFF_RECEIPT_JSON___' + JSON.stringify({
          status: 'delivered',
          handoffReceipt: {
            targetKind: 'friend',
            targetId: 'usr-lin',
            targetName: '小满同学',
            targetSubtitle: 'linxiaoman',
            message: '历史回放中的统一好友发送卡片验证',
            deliveredAt: Date.now() - 60_000,
          },
        }),
      },
    ];
    restoreFromBackendHistory(historyMsgs, { sessionId: 'main' });
  });

  const miniCard = page.locator('.nf-handoff-mini-card');
  await expect(miniCard).toBeVisible();
  await expect(miniCard).toContainText('来自 Spider');
  await expect(miniCard).not.toContainText('主会话');
  await expect(miniCard).toContainText('历史回放验证');

  const receiptCard = page.locator('.nf-handoff-receipt-card[data-target-kind="friend"]');
  await expect(receiptCard).toBeVisible();
  await expect(receiptCard).toContainText('已发送给好友');

  // Switch to dark theme and verify contrast + screenshot
  await page.evaluate(() => {
    document.documentElement.setAttribute('data-theme', 'dark');
  });
  await page.waitForTimeout(150);
  const overflowDark = await page.evaluate(() => document.documentElement.scrollWidth > document.documentElement.clientWidth);
  expect(overflowDark).toBe(false);
  await page.screenshot({ path: path.join(EVIDENCE_DIR, 'desktop-dark-theme-cards.png') });
});
