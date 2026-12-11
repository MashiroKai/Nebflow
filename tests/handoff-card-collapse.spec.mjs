// E2E verification for Handoff card default-collapsed & click-to-expand/collapse behavior
// Covers both receiver-side mini-card (.nf-handoff-mini-card) and sender-side receipt card (.nf-handoff-receipt-card)
// across desktop (1280x800, light/dark) and mobile (390x844, light) with zero horizontal overflow and zero inner v-scroll.

import { test, expect } from '@playwright/test';
import http from 'node:http';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const WEB_ROOT = path.resolve(__dirname, '../src/main/resources/web');
const EVIDENCE_DIR = path.resolve(__dirname, '../../../tmp/task-handoff-card-collapse-20261211/evidence');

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

async function setupAppPage(page) {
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
      return route.fulfill({ json: { friends: [], incoming: [], outgoing: [] } });
    }
    if (url.includes('/api/groups')) {
      return route.fulfill({ json: [] });
    }
    if (url.includes('/api/conversations') || url.includes('/api/projects')) {
      return route.fulfill({ json: [] });
    }
    if (url.includes('/api/sessions/main/messages') || url.includes('/api/sessions/bot-sess-alpha/messages')) {
      return route.fulfill({ json: { messages: [] } });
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
            messages: [],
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

function injectSampleCards(send) {
  const longDetail = [
    '请先核查前端构建产物与静态门禁是否全部通过，再逐项验证桌面端 1280px 与手机端 390px 下的交接卡片表现：',
    '1. 默认收起态仅保留头部来源、标题与极简展开按钮，不显示冗长正文、上下文引用与回报地址；',
    '2. 点击卡片或按 Enter/Space 后自然展开完整内容，无卡内纵向滚动条；',
    '3. 再次点击可恢复收起态。',
  ].join('\n');

  send({
    type: 'user',
    injected: true,
    sessionId: 'main',
    source: 'handoff',
    timestamp: Date.now() - 30_000,
    text: `来自会话转交（bot-sess-alpha）\n\n【任务】交接卡片默认收起与展开样式核查\n· 详情：${longDetail}\n· 上下文引用：src/main/resources/web/js/handoffCards.js, src/main/resources/web/css/botMode.css\n回报地址：Mail(address="bot-sess-alpha")`,
  });

  send({
    type: 'toolStart',
    sessionId: 'main',
    callId: 'call-handoff-1',
    label: 'HandoffToBot(Alpha Coder)',
  });
  send({
    type: 'toolEnd',
    sessionId: 'main',
    callId: 'call-handoff-1',
    label: 'HandoffToBot(Alpha Coder)',
    summary: '已转交 Alpha Coder',
    isError: false,
    content: '___HANDOFF_RECEIPT_JSON___' + JSON.stringify({
      status: 'delivered',
      handoffReceipt: {
        targetKind: 'bot',
        botId: 'bot-alpha',
        botName: 'Alpha Coder',
        botSessionId: 'bot-sess-alpha',
        taskTitle: '交接卡片默认收起与展开样式核查',
        taskDetail: longDetail,
        deliveredAt: Date.now(),
      },
    }),
  });
}

test('Desktop (light & dark) and Mobile (390px): handoff mini-card & receipt card default collapsed, click/keyboard expand & collapse, zero overflow', async ({ page }) => {
  const pageErrors = [];
  page.on('pageerror', (err) => pageErrors.push(err.message));

  await page.setViewportSize({ width: 1280, height: 800 });
  const { getWsSend } = await setupAppPage(page);
  const send = getWsSend();
  expect(send).toBeTruthy();

  injectSampleCards(send);

  const miniCard = page.locator('.nf-handoff-mini-card');
  const receiptCard = page.locator('.nf-handoff-receipt-card');

  await expect(miniCard).toBeVisible();
  await expect(receiptCard).toBeVisible();

  // 1. Default collapsed state: minimal (no 2-line preview, full detail hidden)
  await expect(miniCard).toHaveAttribute('data-expanded', '0');
  await expect(miniCard).toHaveAttribute('aria-expanded', 'false');
  await expect(miniCard.locator('.nf-hm-summary')).toHaveCount(0);
  await expect(miniCard.locator('.nf-hm-title')).toBeVisible();
  await expect(miniCard.locator('.nf-hm-full')).toBeHidden();
  await expect(miniCard.locator('.nf-hm-toggle')).toHaveText('展开');

  await expect(receiptCard).toHaveAttribute('data-expanded', '0');
  await expect(receiptCard).toHaveAttribute('aria-expanded', 'false');
  await expect(receiptCard.locator('.nf-hr-title')).toBeVisible();
  await expect(receiptCard.locator('.nf-hr-detail')).toBeHidden();
  await expect(receiptCard.locator('.nf-hr-toggle')).toHaveText('展开');

  // Desktop light collapsed screenshot
  await page.screenshot({ path: path.join(EVIDENCE_DIR, 'desktop-collapsed-light.png') });

  // 2. Click to expand both cards -> full content visible, no inner vertical scroll
  await miniCard.click();
  await expect(miniCard).toHaveAttribute('data-expanded', '1');
  await expect(miniCard).toHaveAttribute('aria-expanded', 'true');
  await expect(miniCard.locator('.nf-hm-full')).toBeVisible();
  await expect(miniCard.locator('.nf-hm-refs')).toContainText('handoffCards.js');
  await expect(miniCard.locator('.nf-hm-toggle')).toHaveText('收起');

  await receiptCard.click();
  await expect(receiptCard).toHaveAttribute('data-expanded', '1');
  await expect(receiptCard).toHaveAttribute('aria-expanded', 'true');
  await expect(receiptCard.locator('.nf-hr-detail')).toBeVisible();
  await expect(receiptCard.locator('.nf-hr-toggle')).toHaveText('收起');

  // Verify no inner vertical scroll & no horizontal overflow
  const desktopCheck = await page.evaluate(() => {
    const mini = document.querySelector('.nf-handoff-mini-card');
    const rcpt = document.querySelector('.nf-handoff-receipt-card');
    return {
      docOverflow: document.documentElement.scrollWidth > document.documentElement.clientWidth,
      miniVScroll: mini ? mini.scrollHeight > mini.clientHeight + 2 : true,
      rcptVScroll: rcpt ? rcpt.scrollHeight > rcpt.clientHeight + 2 : true,
    };
  });
  expect(desktopCheck).toEqual({ docOverflow: false, miniVScroll: false, rcptVScroll: false });

  // Desktop light expanded screenshot
  await page.screenshot({ path: path.join(EVIDENCE_DIR, 'desktop-expanded-light.png') });

  // 4. Dark theme evidence (expanded & collapsed)
  await page.evaluate(() => document.documentElement.setAttribute('data-theme', 'dark'));
  await page.waitForTimeout(100);
  await page.screenshot({ path: path.join(EVIDENCE_DIR, 'desktop-expanded-dark.png') });

  // Collapse via keyboard (Enter on miniCard, Space on receiptCard)
  await miniCard.focus();
  await page.keyboard.press('Enter');
  await expect(miniCard).toHaveAttribute('data-expanded', '0');
  await expect(miniCard.locator('.nf-hm-full')).toBeHidden();

  await receiptCard.focus();
  await page.keyboard.press('Space');
  await expect(receiptCard).toHaveAttribute('data-expanded', '0');
  await expect(receiptCard.locator('.nf-hr-detail')).toBeHidden();

  await page.screenshot({ path: path.join(EVIDENCE_DIR, 'desktop-collapsed-dark.png') });

  // 5. Mobile (390x844, light theme)
  await page.evaluate(() => document.documentElement.setAttribute('data-theme', 'light'));
  await page.setViewportSize({ width: 390, height: 844 });
  await page.waitForFunction(() => document.body.classList.contains('mobile-layer'));
  await page.evaluate(async () => {
    const { navigateTo } = await import('/js/mobile/navController.js');
    navigateTo('chat');
  });
  await page.waitForTimeout(200);

  await expect(miniCard).toHaveAttribute('data-expanded', '0');
  await expect(receiptCard).toHaveAttribute('data-expanded', '0');
  const mobileCollapsedOverflow = await page.evaluate(
    () => document.documentElement.scrollWidth > document.documentElement.clientWidth
  );
  expect(mobileCollapsedOverflow).toBe(false);
  await page.screenshot({ path: path.join(EVIDENCE_DIR, 'mobile-collapsed-light.png') });

  await miniCard.click();
  await receiptCard.click();
  await expect(miniCard).toHaveAttribute('data-expanded', '1');
  await expect(receiptCard).toHaveAttribute('data-expanded', '1');

  const mobileExpandedCheck = await page.evaluate(() => {
    const mini = document.querySelector('.nf-handoff-mini-card');
    const rcpt = document.querySelector('.nf-handoff-receipt-card');
    return {
      docOverflow: document.documentElement.scrollWidth > document.documentElement.clientWidth,
      miniVScroll: mini ? mini.scrollHeight > mini.clientHeight + 2 : true,
      rcptVScroll: rcpt ? rcpt.scrollHeight > rcpt.clientHeight + 2 : true,
    };
  });
  expect(mobileExpandedCheck).toEqual({ docOverflow: false, miniVScroll: false, rcptVScroll: false });
  await page.screenshot({ path: path.join(EVIDENCE_DIR, 'mobile-expanded-light.png') });

  expect(pageErrors).toEqual([]);
});
