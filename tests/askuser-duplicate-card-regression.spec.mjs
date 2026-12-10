import { test, expect } from '@playwright/test';
import { readFileSync, mkdirSync } from 'node:fs';
import { dirname, extname, join, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const rootDir = join(dirname(fileURLToPath(import.meta.url)), '..');
const web = join(rootDir, 'src', 'main', 'resources', 'web');
const evidenceDir = join(rootDir, '..', '..', 'tmp', 'fix-askuser-duplicate-card-20261210', 'evidence');
mkdirSync(evidenceDir, { recursive: true });

const mime = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.json': 'application/json; charset=utf-8'
};

const MATRIX = [
  { name: 'desktop-light', width: 1440, height: 900, theme: 'light' },
  { name: 'desktop-dark', width: 1440, height: 900, theme: 'dark' },
  { name: 'mobile-dark', width: 390, height: 844, theme: 'dark' },
  { name: 'mobile-light', width: 390, height: 844, theme: 'light' }
];

const REQUEST_ID = 'ask-dup-reg-1';
const ASK_ITEMS = [
  {
    question: 'Mac(mashiros-macbook-pro / 100.127.149.106)上的 SSH 拒绝了我的免密登录。你希望用哪种方式让我获得访问权？',
    options: [
      { label: '在 Mac 上粘一条授权命令(推荐)', description: '我在下一步给出一条授权命令，你在 Mac 终端粘贴运行一次' },
      { label: '提供 Mac 的登录密码', description: '通过加密凭据方式提供 mashiro 用户的密码，仅进凭据库' },
      { label: '在 Mac 上开启 Tailscale SSH', description: '你在 Mac 终端运行 sudo tailscale up --ssh' }
    ]
  }
];
const ANSWER_TEXT = '提供 Mac 的登录密码';
const AI_TEXT = 'Mac 未启用 Tailscale SSH，免密通道建立不了。需要你授权一种登录方式，我先把本机公钥取出来：';

for (const cfg of MATRIX) {
  test(`AskUser card never duplicates or resets on replay/pending/reconnect (${cfg.name})`, async ({ page }) => {
    let wsHandle = null;
    const outboundFrames = [];
    let historyMsgs = [];

    await page.setViewportSize({ width: cfg.width, height: cfg.height });
    await page.addInitScript((theme) => {
      localStorage.setItem('nebflow_token', 'test');
      localStorage.setItem('nebflow_locale', 'zh-CN');
      localStorage.setItem('stand_sw', '0');
      localStorage.setItem('stand_theme', theme);
      localStorage.setItem('nebflow_theme', theme);
    }, cfg.theme);

    await page.route('**/*', (route) => {
      const url = new URL(route.request().url());
      const p = decodeURIComponent(url.pathname);
      if (p === '/api/neblink/status') {
        return route.fulfill({
          json: {
            loggedIn: true,
            device: { id: 'dev-1', displayName: 'Kai', email: 'kai@stand.dev', githubLogin: 'kai-dev' },
            peers: []
          }
        });
      }
      if (p === '/api/bots') {
        return route.fulfill({ json: { bots: [] } });
      }
      if (p.startsWith('/api/') || p.startsWith('/agents/')) return route.fulfill({ json: {} });
      const reqPath = p === '/' ? '/index.html' : p;
      const file = normalize(join(web, reqPath));
      if (!file.startsWith(web)) return route.fulfill({ status: 403 });
      try {
        return route.fulfill({
          status: 200,
          contentType: mime[extname(file)] || 'application/octet-stream',
          body: readFileSync(file)
        });
      } catch {
        return route.fulfill({ status: 404 });
      }
    });

    await page.routeWebSocket(/\/ws/, (ws) => {
      wsHandle = ws;
      const config = () => ws.send(JSON.stringify({ type: 'configData', config: '{}', configured: true, onboarding: 'done' }));
      config();
      ws.send(JSON.stringify({
        type: 'sessionList',
        sessions: [
          { id: 'temp-sess-1', name: 'Mac的Stand启动', agentName: 'temp', sessionKind: 'temp' }
        ],
        folders: [],
        activeId: 'temp-sess-1'
      }));
      ws.onMessage((raw) => {
        try {
          const msg = JSON.parse(raw);
          outboundFrames.push(msg);
          if (msg.type === 'getConfig') config();
          if (msg.type === 'getHistory') {
            ws.send(JSON.stringify({
              type: 'historyPage',
              sessionId: msg.sessionId,
              messages: historyMsgs,
              hasMore: false,
              totalCount: historyMsgs.length,
              total: historyMsgs.length,
              offset: 0
            }));
          }
        } catch {
          // ignore
        }
      });
    });

    await page.goto('http://127.0.0.1/', { waitUntil: 'domcontentloaded' });
    await page.waitForFunction(() => !!document.querySelector('#chat'), null, { timeout: 15000 });
    await expect.poll(() => wsHandle !== null).toBe(true);

    // Ensure theme class is applied consistently
    await page.evaluate((theme) => {
      document.documentElement.dataset.theme = theme;
      document.documentElement.classList.toggle('dark', theme === 'dark');
      document.documentElement.classList.toggle('light', theme === 'light');
    }, cfg.theme);

    if (cfg.width <= 600) {
      await page.waitForFunction(() => document.body.classList.contains('mobile-layer'), null, { timeout: 10000 });
      await page.evaluate(() => import('/js/mobile/navController.js').then((m) => m.focusMobileChatDock()));
      await page.waitForFunction(() => window.__nfMobileNav && window.__nfMobileNav.top === 'chat', null, { timeout: 10000 });
    }

    // 1. Receive initial askUser frame
    wsHandle.send(JSON.stringify({
      type: 'askUser',
      sessionId: 'temp-sess-1',
      agentName: 'temp',
      requestId: REQUEST_ID,
      items: ASK_ITEMS
    }));

    const cards = page.locator(`#chat .option-box[data-request-id="${REQUEST_ID}"]`);
    await expect(cards).toHaveCount(1);

    // 2. User selects option and confirms
    await cards.first().locator('.option-btn', { hasText: ANSWER_TEXT }).click();
    await cards.first().locator('.option-confirm').click();

    await expect.poll(() => outboundFrames.some((f) => f.type === 'askUserAnswer' && f.requestId === REQUEST_ID)).toBe(true);
    await expect(cards.first().locator('.option-answer')).toHaveText(`-> ${ANSWER_TEXT}`);
    await expect(cards.first()).toHaveClass(/resolved/);

    // 3. Receive assistant text + duplicate askUser + replayed askUser + pendingAsksSnapshot
    wsHandle.send(JSON.stringify({
      type: 'aiDelta',
      sessionId: 'temp-sess-1',
      text: AI_TEXT
    }));
    wsHandle.send(JSON.stringify({
      type: 'roundComplete',
      sessionId: 'temp-sess-1'
    }));
    wsHandle.send(JSON.stringify({
      type: 'done',
      sessionId: 'temp-sess-1'
    }));

    // Duplicate live askUser
    wsHandle.send(JSON.stringify({
      type: 'askUser',
      sessionId: 'temp-sess-1',
      agentName: 'temp',
      requestId: REQUEST_ID,
      items: ASK_ITEMS
    }));
    // Replayed askUser
    wsHandle.send(JSON.stringify({
      type: 'askUser',
      sessionId: 'temp-sess-1',
      agentName: 'temp',
      requestId: REQUEST_ID,
      items: ASK_ITEMS,
      replayed: true,
      replaces: true
    }));
    // Pending snapshot sync
    wsHandle.send(JSON.stringify({
      type: 'pendingAsksSnapshot',
      covers: ['askUser', 'mcpPermission', 'askPermission'],
      asks: [{
        type: 'askUser',
        sessionId: 'temp-sess-1',
        agentName: 'temp',
        requestId: REQUEST_ID,
        items: ASK_ITEMS,
        replayed: true,
        replaces: true
      }]
    }));

    // Simulate reconnect / historyPage sync + trailing replayed askUser
    historyMsgs = [
      { type: 'askUser', requestId: REQUEST_ID, items: ASK_ITEMS },
      { type: 'user', text: ANSWER_TEXT, answerOf: REQUEST_ID },
      { type: 'ai', text: AI_TEXT }
    ];
    wsHandle.send(JSON.stringify({
      type: 'historyPage',
      sessionId: 'temp-sess-1',
      messages: historyMsgs,
      hasMore: false,
      totalCount: historyMsgs.length,
      total: historyMsgs.length,
      offset: 0,
      appendDelta: true
    }));
    wsHandle.send(JSON.stringify({
      type: 'askUser',
      sessionId: 'temp-sess-1',
      agentName: 'temp',
      requestId: REQUEST_ID,
      items: ASK_ITEMS,
      replayed: true,
      replaces: true
    }));

    // Wait for any microtasks / rAFs to settle
    await page.waitForTimeout(300);

    // Assert strictly 1 card for requestId, still in answered state
    await expect(cards).toHaveCount(1);
    await expect(page.locator('#chat .option-box')).toHaveCount(1);
    await expect(cards.first().locator('.option-answer')).toHaveText(`-> ${ANSWER_TEXT}`);
    await expect(cards.first()).toHaveClass(/resolved/);
    await expect(cards.first().locator('.option-btn').first()).toBeDisabled();
    await expect(page.locator('#chat .bubble.ai', { hasText: AI_TEXT })).toHaveCount(1);

    await page.screenshot({
      path: join(evidenceDir, `askuser-dup-reg-${cfg.name}.png`),
      fullPage: true
    });
  });
}
