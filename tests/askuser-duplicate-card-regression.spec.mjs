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
    await page.evaluate(() => new Promise((r) => requestAnimationFrame(() => requestAnimationFrame(r))));

    // 1b. Verify top & bottom safe-area avoidance when AskUser is the first and only item
    // Also trigger a background pending ask bar in #top-overlays to verify it never overlaps header/botname pill
    wsHandle.send(JSON.stringify({
      type: 'pendingAsksSnapshot',
      covers: ['askUser', 'mcpPermission', 'askPermission'],
      asks: [
        {
          type: 'askUser',
          sessionId: 'temp-sess-1',
          agentName: 'temp',
          requestId: REQUEST_ID,
          items: ASK_ITEMS
        },
        {
          type: 'askUser',
          sessionId: 'other-temp-sess',
          agentName: 'temp',
          requestId: 'other-pending-bar-1',
          items: [{ question: '锐评完了，下一步怎么走？', options: [{ label: '继续' }] }]
        }
      ]
    }));
    await page.evaluate(() => new Promise((r) => requestAnimationFrame(() => requestAnimationFrame(r))));

    const firstCardGeom = await page.evaluate((rid) => {
      const box = document.querySelector(`#chat .option-box[data-request-id="${rid}"]`);
      const cardRect = box.getBoundingClientRect();
      const pill = document.querySelector('#header #session-name, #main .mh-idhead .mh-idhead-name, #main .mh-idhead #session-name');
      const pillRect = pill ? pill.getBoundingClientRect() : null;
      const bar = document.querySelector('#ask-pending-bar');
      const barRect = bar ? bar.getBoundingClientRect() : null;
      const topSelectors = ['#header', '#header .header-center', '#header #session-name', '#top-overlays', '#main .mh-idhead'];
      let topGuardBottom = 0;
      for (const sel of topSelectors) {
        const el = document.querySelector(sel);
        if (!el) continue;
        const r = el.getBoundingClientRect();
        if (r.height > 0 && r.width > 0) topGuardBottom = Math.max(topGuardBottom, r.bottom);
      }
      const bottomSelectors = ['#input-area', '#mobile-dock'];
      let bottomGuardTop = window.innerHeight;
      for (const sel of bottomSelectors) {
        const el = document.querySelector(sel);
        if (!el) continue;
        const r = el.getBoundingClientRect();
        if (r.height > 0 && r.width > 0) bottomGuardTop = Math.min(bottomGuardTop, r.top);
      }
      return {
        cardTop: cardRect.top,
        cardBottom: cardRect.bottom,
        topGuardBottom,
        bottomGuardTop,
        pillBottom: (pillRect && pillRect.height > 0) ? pillRect.bottom : 0,
        barTop: (barRect && barRect.height > 0) ? barRect.top : null,
        barBottom: (barRect && barRect.height > 0) ? barRect.bottom : null
      };
    }, REQUEST_ID);
    if (firstCardGeom.barTop !== null && firstCardGeom.pillBottom > 0) {
      expect(firstCardGeom.barTop, 'Pending ask bar must not overlap header/botname pill').toBeGreaterThanOrEqual(firstCardGeom.pillBottom - 1);
    }
    expect(firstCardGeom.cardTop, 'First AskUser card must not be covered by top header/overlays').toBeGreaterThanOrEqual(firstCardGeom.topGuardBottom - 1);
    expect(firstCardGeom.cardBottom, 'Bottom of AskUser card must not be covered by input/dock').toBeLessThanOrEqual(firstCardGeom.bottomGuardTop + 1);

    // 2. User selects option and confirms
    await cards.first().locator('.option-btn', { hasText: ANSWER_TEXT }).click();
    await cards.first().locator('.option-confirm').click();

    await expect.poll(() => outboundFrames.some((f) => f.type === 'askUserAnswer' && f.requestId === REQUEST_ID)).toBe(true);
    await expect(cards.first().locator('.option-answer')).toHaveText(`-> ${ANSWER_TEXT}`);
    await expect(cards.first()).toHaveClass(/resolved/);

    // 3. Receive assistant text + duplicate askUser + replayed askUser + pendingAsksSnapshot
    wsHandle.send(JSON.stringify({
      type: 'textDelta',
      sessionId: 'temp-sess-1',
      delta: AI_TEXT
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
      offset: 0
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

    // Assert floor order (askCardRow before aiRow) and horizontal left-edge alignment
    const layoutCheck = await page.evaluate(({ rid, aiText }) => {
      const visibleAiBubble = (r) => [...r.querySelectorAll('.bubble.ai:not(.ob-ghost-seat)')]
        .find((el) => el.getBoundingClientRect().width > 0);
      const rows = [...document.querySelectorAll('#chat .row')];
      const askIdx = rows.findIndex((r) => r.querySelector(`.option-box[data-request-id="${rid}"]`));
      const aiIdx = rows.findIndex((r) => visibleAiBubble(r) && r.textContent.includes(aiText));
      const box = document.querySelector(`#chat .option-box[data-request-id="${rid}"]`);
      const aiBub = visibleAiBubble(rows[aiIdx]);
      const boxRect = box.getBoundingClientRect();
      const aiRect = aiBub.getBoundingClientRect();
      const chatRect = document.getElementById('chat').getBoundingClientRect();
      return {
        askIdx,
        aiIdx,
        leftDelta: Math.abs(boxRect.left - aiRect.left),
        boxWidth: boxRect.width,
        boxRight: boxRect.right,
        chatRight: chatRect.right
      };
    }, { rid: REQUEST_ID, aiText: AI_TEXT });
    expect(layoutCheck.askIdx, 'AskUser row must exist').toBeGreaterThanOrEqual(0);
    expect(layoutCheck.aiIdx, 'AI reply row must come after AskUser row').toBeGreaterThan(layoutCheck.askIdx);
    expect(layoutCheck.leftDelta, 'AskUser card left edge must align with AI bubble').toBeLessThanOrEqual(2);
    expect(layoutCheck.boxWidth, 'AskUser card must not shrink to a narrow strip').toBeGreaterThanOrEqual(240);
    expect(layoutCheck.boxRight, 'AskUser card must not overflow #chat right edge').toBeLessThanOrEqual(layoutCheck.chatRight + 1);

    await page.screenshot({
      path: join(evidenceDir, `askuser-dup-reg-${cfg.name}.png`),
      fullPage: true
    });
  });

  test(`AskUser card follows streaming AI bubble in exact order and survives full refresh replay (${cfg.name})`, async ({ page }) => {
    let wsHandle = null;
    const PRE_AI_TEXT = '先检查一下本机环境：';
    const POST_AI_TEXT = '收到，正在写入加密凭据并重试连接。';
    const RID_2 = 'ask-pos-order-20261210';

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
      if (p === '/api/sessions') {
        return route.fulfill({
          json: [{ id: 'temp-sess-2', name: 'Mac的Stand启动', sessionKind: 'temp', kind: 'temp' }]
        });
      }
      if (p === '/api/config') {
        return route.fulfill({ json: { safetyMode: 'ask', locale: 'zh-CN' } });
      }
      if (p === '/api/bots') {
        return route.fulfill({ json: { bots: [] } });
      }
      if (p.startsWith('/api/') || p.startsWith('/agents/')) {
        return route.fulfill({ json: {} });
      }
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
        sessions: [{ id: 'temp-sess-2', name: 'Mac的Stand启动', agentName: 'temp', sessionKind: 'temp' }],
        folders: [],
        activeId: 'temp-sess-2'
      }));
      ws.onMessage((raw) => {
        try {
          const msg = JSON.parse(String(raw));
          if (msg.type === 'getConfig') config();
          if (msg.type === 'switchSession' || msg.type === 'getHistory') {
            ws.send(JSON.stringify({
              type: 'historyPage',
              sessionId: msg.sessionId || 'temp-sess-2',
              messages: [],
              hasMore: false,
              totalCount: 0,
              total: 0,
              offset: 0
            }));
          }
        } catch {}
      });
    });

    await page.goto('http://127.0.0.1/', { waitUntil: 'domcontentloaded' });
    await page.waitForFunction(() => document.querySelector('#chat') !== null);
    await expect.poll(() => wsHandle !== null).toBe(true);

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

    // 1. Stream AI text WITHOUT roundComplete, then immediately push askUser
    wsHandle.send(JSON.stringify({
      type: 'textDelta',
      sessionId: 'temp-sess-2',
      delta: PRE_AI_TEXT
    }));
    wsHandle.send(JSON.stringify({
      type: 'askUser',
      sessionId: 'temp-sess-2',
      agentName: 'temp',
      requestId: RID_2,
      items: ASK_ITEMS
    }));

    const cards = page.locator(`#chat .option-box[data-request-id="${RID_2}"]`);
    await expect(cards).toHaveCount(1);
    await expect(page.locator('#chat .bubble.ai', { hasText: PRE_AI_TEXT })).toHaveCount(1);

    // 2. Answer card and append follow-up AI reply
    await cards.first().locator('.option-btn', { hasText: ANSWER_TEXT }).click();
    await cards.first().locator('.option-confirm').click();
    await expect(cards.first().locator('.option-answer')).toHaveText(`-> ${ANSWER_TEXT}`);

    wsHandle.send(JSON.stringify({
      type: 'textDelta',
      sessionId: 'temp-sess-2',
      delta: POST_AI_TEXT
    }));
    wsHandle.send(JSON.stringify({ type: 'roundComplete', sessionId: 'temp-sess-2' }));
    wsHandle.send(JSON.stringify({ type: 'done', sessionId: 'temp-sess-2' }));
    await expect(page.locator('#chat .bubble.ai', { hasText: POST_AI_TEXT })).toHaveCount(1);

    // 3. Simulate full refresh/historyPage replay with [preAi, askUser, userAnswer, postAi]
    wsHandle.send(JSON.stringify({
      type: 'historyPage',
      sessionId: 'temp-sess-2',
      messages: [
        { type: 'ai', text: PRE_AI_TEXT },
        { type: 'askUser', requestId: RID_2, items: ASK_ITEMS },
        { type: 'user', text: ANSWER_TEXT, answerOf: RID_2 },
        { type: 'ai', text: POST_AI_TEXT }
      ],
      hasMore: false,
      totalCount: 4,
      total: 4,
      offset: 0
    }));
    await page.waitForTimeout(300);

    await expect(cards).toHaveCount(1);
    const orderAndAlign = await page.evaluate(({ rid, preAi, postAi }) => {
      const visibleAiBubble = (r) => [...r.querySelectorAll('.bubble.ai:not(.ob-ghost-seat)')]
        .find((el) => el.getBoundingClientRect().width > 0);
      const rows = [...document.querySelectorAll('#chat .row')];
      const preIdx = rows.findIndex((r) => visibleAiBubble(r) && r.textContent.includes(preAi));
      const askIdx = rows.findIndex((r) => r.querySelector(`.option-box[data-request-id="${rid}"]`));
      const postIdx = rows.findIndex((r) => visibleAiBubble(r) && r.textContent.includes(postAi));
      const boxRect = document.querySelector(`#chat .option-box[data-request-id="${rid}"]`).getBoundingClientRect();
      const preRect = visibleAiBubble(rows[preIdx]).getBoundingClientRect();
      const topSelectors = ['#header', '#top-overlays', '#main .mh-idhead'];
      let topGuardBottom = 0;
      for (const sel of topSelectors) {
        const el = document.querySelector(sel);
        if (!el) continue;
        const r = el.getBoundingClientRect();
        if (r.height > 0 && r.width > 0) topGuardBottom = Math.max(topGuardBottom, r.bottom);
      }
      return {
        preIdx,
        askIdx,
        postIdx,
        leftDelta: Math.abs(boxRect.left - preRect.left),
        preTop: preRect.top,
        topGuardBottom
      };
    }, { rid: RID_2, preAi: PRE_AI_TEXT, postAi: POST_AI_TEXT });

    expect(orderAndAlign.preIdx, 'Pre-ask AI row must be first').toBeGreaterThanOrEqual(0);
    expect(orderAndAlign.askIdx, 'AskUser card must follow pre-ask AI row').toBeGreaterThan(orderAndAlign.preIdx);
    expect(orderAndAlign.postIdx, 'Post-answer AI row must follow AskUser card').toBeGreaterThan(orderAndAlign.askIdx);
    expect(orderAndAlign.leftDelta, 'AskUser card left edge must align with AI bubble').toBeLessThanOrEqual(2);
    expect(orderAndAlign.preTop, 'First AI row must clear top floating header/overlays').toBeGreaterThanOrEqual(orderAndAlign.topGuardBottom - 1);

    await page.screenshot({
      path: join(evidenceDir, `askuser-pos-order-${cfg.name}.png`),
      fullPage: true
    });
  });
}
