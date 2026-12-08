import { test, expect } from '@playwright/test';
import { readFileSync, mkdirSync } from 'node:fs';
import { dirname, extname, join, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const rootDir = join(dirname(fileURLToPath(import.meta.url)), '..');
const web = join(rootDir, 'src', 'main', 'resources', 'web');
const evidenceDir = join(rootDir, '..', '..', 'tmp', 'feat-temp-session-askuser-20261208', 'evidence');
mkdirSync(evidenceDir, { recursive: true });

const mime = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.json': 'application/json; charset=utf-8'
};

async function bootTempSession(page) {
  let wsHandle = null;
  const outboundFrames = [];

  await page.setViewportSize({ width: 1440, height: 900 });
  await page.addInitScript(() => {
    localStorage.setItem('nebflow_token', 'test');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('stand_sw', '0');
  });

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
      return route.fulfill({
        json: {
          bots: [
            {
              id: 'bot-alpha',
              name: 'AlphaBot',
              intro: '代码与构建助手',
              sessionId: 'bot-sess-alpha',
              avatar: { color: '#10b981', pattern: [] },
              isDefault: true,
              projectIds: ['stand']
            }
          ]
        }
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
        { id: 'temp-sess-1', name: '临时会话', agentName: 'temp', sessionKind: 'temp' },
        { id: 'bot-sess-alpha', name: 'AlphaBot', agentName: 'Nebula', sessionKind: 'bot', botId: 'bot-alpha' }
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
            messages: [],
            hasMore: false,
            totalCount: 0
          }));
        }
      } catch {}
    });
  });

  await page.goto('http://localhost:1/');
  await expect.poll(() => wsHandle !== null).toBe(true);
  await expect.poll(async () => {
    return page.evaluate(async () => {
      const { activeView } = await import('/js/chatView.js');
      return activeView?.sessionId || null;
    });
  }).toBe('temp-sess-1');

  return {
    sendWs: (payload) => wsHandle.send(JSON.stringify(payload)),
    outboundFrames
  };
}

test('Temp session renders AskUser card, submits answer with sessionId, and isolates other sessions', async ({ page }) => {
  const { sendWs, outboundFrames } = await bootTempSession(page);

  // 1. Send an askUser event targeting a DIFFERENT session (bot-sess-alpha) — must NOT render in #chat
  sendWs({
    type: 'askUser',
    sessionId: 'bot-sess-alpha',
    requestId: 'asknb-other-1',
    agentName: 'Nebula',
    items: [
      {
        question: '这是其他 Bot 会话的问题，不应该出现在临时会话中',
        options: [{ label: '不应出现' }],
        multiple: false
      }
    ]
  });
  await page.waitForTimeout(150);
  await expect(page.locator('#chat .option-box')).toHaveCount(0);

  // 2. Send an askUser event targeting the active temp session (temp-sess-1)
  sendWs({
    type: 'askUser',
    sessionId: 'temp-sess-1',
    requestId: 'asknb-temp-1',
    agentName: 'temp',
    items: [
      {
        question: '需要我帮你转发给哪个 Bot 吗？',
        options: [
          { label: 'AlphaBot', description: '代码与构建助手' },
          { label: '继续在当前临时会话处理', description: '不转发' }
        ],
        multiple: false
      }
    ]
  });

  const optionBox = page.locator('#chat .option-box[data-request-id="asknb-temp-1"]');
  await expect(optionBox).toBeVisible();
  await expect(optionBox).toContainText('需要我帮你转发给哪个 Bot 吗？');

  await page.screenshot({ path: join(evidenceDir, 'temp-session-askuser-pending.png') });

  // 3. Click the first option and confirm -> sends askUserAnswer with temp-sess-1 and requestId
  await optionBox.locator('.option-btn', { hasText: 'AlphaBot' }).click();
  await optionBox.locator('.option-confirm').click();

  await expect.poll(() =>
    outboundFrames.find((f) => f.type === 'askUserAnswer' && f.requestId === 'asknb-temp-1')
  ).toMatchObject({
    type: 'askUserAnswer',
    sessionId: 'temp-sess-1',
    requestId: 'asknb-temp-1',
    answers: ['AlphaBot']
  });

  await expect(optionBox).toHaveClass(/resolved/);
  await page.screenshot({ path: join(evidenceDir, 'temp-session-askuser-answered.png') });
});

test('Temp session AskUser history replay restores answered and pending cards cleanly', async ({ page }) => {
  const { sendWs } = await bootTempSession(page);

  await page.evaluate(async () => {
    const { restoreFromBackendHistory } = await import('/js/persistence.js');
    restoreFromBackendHistory([
      {
        type: 'askUser',
        requestId: 'asknb-hist-answered',
        items: [{ question: '历史已答问题', options: [{ label: '方案 A' }, { label: '方案 B' }], multiple: false }]
      },
      {
        type: 'user',
        text: '方案 A',
        answerOf: 'asknb-hist-answered'
      },
      {
        type: 'askUser',
        requestId: 'asknb-hist-pending',
        items: [{ question: '历史未答问题', options: [{ label: '确认' }, { label: '取消' }], multiple: false }]
      }
    ], { sessionId: 'temp-sess-1' });
  });

  // History cards render initially as locked/resolved twins before live replay rebinds pending slots
  await expect(page.locator('#chat .option-box.resolved')).toHaveCount(2);
  await expect(page.locator('#chat .option-box.resolved').first()).toContainText('历史已答问题');

  // Replayed pending askUser from InteractionHub replaces the static twin with an interactive card
  sendWs({
    type: 'askUser',
    sessionId: 'temp-sess-1',
    requestId: 'asknb-hist-pending',
    agentName: 'temp',
    replayed: true,
    items: [{ question: '历史未答问题', options: [{ label: '确认' }, { label: '取消' }], multiple: false }]
  });

  const livePending = page.locator('#chat .option-box[data-request-id="asknb-hist-pending"]');
  await expect(livePending).toHaveCount(1);
  await expect(livePending).not.toHaveClass(/resolved/);
  await expect(page.locator('#chat .option-box.resolved')).toHaveCount(1);
  await expect(livePending.locator('.option-btn', { hasText: '确认' })).toBeEnabled();
});
