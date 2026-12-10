// bot-first-empty-state-and-owner.spec.mjs — Playwright E2E 验收：全 Bot 口径空态引导 + Bot 创建项目自动归属实时同步
import assert from 'node:assert/strict';
import fs from 'node:fs';
import http from 'node:http';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { chromium } from 'playwright';
import { WebSocketServer } from 'ws';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const REPO = path.resolve(__dirname, '..');
const WEB = path.join(REPO, 'src', 'main', 'resources', 'web');
const EVIDENCE_DIR = path.resolve(
  REPO,
  '..',
  '..',
  'tmp',
  'feat-bot-first-copy-and-auto-project-owner-20261210',
  'evidence',
);
fs.mkdirSync(EVIDENCE_DIR, { recursive: true });

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'application/javascript; charset=utf-8',
  '.mjs': 'application/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.ico': 'image/x-icon',
};

const MOCK_BOT = {
  id: 'bot-test-1',
  name: '代码助手',
  intro: '专注代码与项目构建',
  sessionId: 'sess-bot-1',
  projectIds: [],
  plugins: [],
  modelRef: 'anthropic/claude-sonnet-4-5',
};

const MOCK_MODELS = [
  { ref: 'anthropic/claude-sonnet-4-5', label: 'Claude Sonnet 4.5', description: '均衡主力' },
];

function startServer() {
  let projects = [];
  let bots = [{ ...MOCK_BOT }];
  const sockets = new Set();

  const server = http.createServer((req, res) => {
    const urlPath = (req.url || '/').split('?')[0];
    const json = (obj) => {
      res.writeHead(200, { 'Content-Type': 'application/json; charset=utf-8' });
      res.end(JSON.stringify(obj));
    };

    if (urlPath === '/api/models') return json({ models: MOCK_MODELS });
    if (urlPath === '/api/projects') return json({ projects });
    if (urlPath === '/api/plugins') return json({ plugins: [], rejected: [] });
    if (urlPath === '/api/bots') return json({ bots });
    if (urlPath.startsWith('/api/bots/')) return json({ bot: bots[0] });
    if (urlPath === '/api/neblink/status') return json({ loggedIn: false, peers: [] });
    if (urlPath === '/api/config') return json({ config: {} });
    if (urlPath.startsWith('/api/')) return json({});

    const rel = urlPath === '/' ? 'index.html' : urlPath.replace(/^\/+/, '');
    const file = path.resolve(WEB, rel);
    if (!file.startsWith(WEB) || !fs.existsSync(file) || fs.statSync(file).isDirectory()) {
      res.writeHead(404);
      res.end('Not found');
      return;
    }
    const ext = path.extname(file);
    res.writeHead(200, { 'Content-Type': MIME[ext] || 'application/octet-stream' });
    fs.createReadStream(file).pipe(res);
  });

  const wss = new WebSocketServer({ server, path: '/ws' });
  wss.on('connection', (ws) => {
    sockets.add(ws);
    ws.on('close', () => sockets.delete(ws));
    ws.on('message', (buf) => {
      let msg;
      try { msg = JSON.parse(String(buf)); } catch { return; }
      if (msg.type === 'auth') {
        ws.send(JSON.stringify({ type: 'authOk', sessionId: 'sess-bot-1' }));
        ws.send(JSON.stringify({
          type: 'serverConfig',
          language: 'zh-CN',
          thinking: { enabled: true, effort: 'medium', budgetTokens: 8192 },
          features: { bot: true },
          models: MOCK_MODELS,
        }));
        ws.send(JSON.stringify({
          type: 'sessions',
          sessions: [
            {
              id: 'sess-bot-1',
              title: '代码助手',
              kind: 'bot',
              sessionKind: 'bot',
              botId: 'bot-test-1',
              botName: '代码助手',
              updatedAt: Date.now(),
            },
          ],
          activeSessionId: 'sess-bot-1',
        }));
        ws.send(JSON.stringify({ type: 'modelOptions', models: MOCK_MODELS }));
      } else if (msg.type === 'getModelOptions') {
        ws.send(JSON.stringify({ type: 'modelOptions', models: MOCK_MODELS }));
      }
    });
  });

  const broadcastProjectCreated = () => {
    const newProj = {
      name: 'demo-auto-owned',
      workspace: 'D:\\workspaces\\demo-auto-owned',
      mounted: true,
      botIds: ['bot-test-1'],
      botNames: ['代码助手'],
      bots: [{ id: 'bot-test-1', name: '代码助手' }],
    };
    projects = [newProj];
    bots = [{ ...MOCK_BOT, projectIds: ['demo-auto-owned'] }];
    for (const ws of sockets) {
      ws.send(JSON.stringify({ type: 'projectCreated', project: newProj }));
      ws.send(JSON.stringify({ type: 'botUpdated', bot: bots[0] }));
    }
  };

  return new Promise((resolve) => {
    server.listen(0, '127.0.0.1', () => {
      const addr = server.address();
      resolve({
        server,
        wss,
        url: `http://127.0.0.1:${addr.port}`,
        broadcastProjectCreated,
        reset: () => {
          projects = [];
          bots = [{ ...MOCK_BOT, projectIds: [] }];
        },
      });
    });
  });
}

async function openAndVerify(browser, url, opts) {
  const context = await browser.newContext({
    viewport: opts.mobile ? { width: 390, height: 844 } : { width: 1440, height: 900 },
    deviceScaleFactor: 1,
    hasTouch: !!opts.mobile,
    isMobile: !!opts.mobile,
  });
  await context.addInitScript((theme) => {
    localStorage.setItem('nebflow_token', 'test');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('stand_sw', '0');
    localStorage.setItem('nebflow_theme', theme);
  }, opts.theme);

  const page = await context.newPage();
  await page.goto(url, { waitUntil: 'domcontentloaded' });
  await page.waitForSelector('#composer-think-chip', { timeout: 15000 });
  await page.evaluate((theme) => {
    document.documentElement.setAttribute('data-theme', theme);
  }, opts.theme);

  // Switch active session to our mock Bot session and open projects tab
  await page.evaluate(async (isMobile) => {
    const state = (await import('/js/state.js')).default;
    state.activeSessionId = 'sess-bot-1';
    state.activeBotId = 'bot-test-1';
    if (!Array.isArray(state.sessions) || !state.sessions.some((s) => s.id === 'sess-bot-1')) {
      state.sessions = [
        {
          id: 'sess-bot-1',
          title: '代码助手',
          kind: 'bot',
          sessionKind: 'bot',
          botId: 'bot-test-1',
          botName: '代码助手',
        },
      ];
    }
    const projMod = await import('/js/projectTab.js');
    if (isMobile) {
      const nav = await import('/js/mobile/navController.js');
      nav.pushPage('projects');
    } else {
      projMod.openProjectsTab();
    }
    if (typeof projMod.refreshProjects === 'function') await projMod.refreshProjects();
  }, !!opts.mobile);

  await page.waitForSelector('[data-projects-empty-cta]', { timeout: 10000 });
  await page.waitForTimeout(300);

  const ctaText = await page.locator('[data-projects-empty-cta]').innerText();
  const emptyText = await page.locator('.team-empty').innerText();
  assert.ok(ctaText.includes('让 代码助手 创建项目'), `Expected Bot-named CTA, got: ${ctaText}`);
  assert.ok(!/主\s*Agent|Nebula|Spider/i.test(emptyText), `Legacy wording found in empty state: ${emptyText}`);

  const shotPath = path.join(EVIDENCE_DIR, opts.shotName);
  await page.screenshot({ path: shotPath, fullPage: false });

  // Verify CTA prefill behavior
  await page.locator('[data-projects-empty-cta]').click();
  const inputVal = await page.locator('#input').inputValue();
  assert.ok(inputVal.length > 0, 'Expected CTA click to prefill #input');

  await context.close();
  return shotPath;
}

const srv = await startServer();
const browser = await chromium.launch({ headless: true });
try {
  const s1 = await openAndVerify(browser, srv.url, {
    theme: 'light',
    mobile: false,
    shotName: 'desktop-light-empty-bot.png',
  });
  const s2 = await openAndVerify(browser, srv.url, {
    theme: 'dark',
    mobile: false,
    shotName: 'desktop-dark-empty-bot.png',
  });
  const s3 = await openAndVerify(browser, srv.url, {
    theme: 'light',
    mobile: true,
    shotName: 'mobile-light-empty-bot.png',
  });

  // Also verify WS projectCreated + botUpdated real-time sync
  const ctx = await browser.newContext({ viewport: { width: 1440, height: 900 } });
  await ctx.addInitScript(() => {
    localStorage.setItem('nebflow_token', 'test');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('stand_sw', '0');
    localStorage.setItem('nebflow_theme', 'light');
  });
  const page = await ctx.newPage();
  await page.goto(srv.url, { waitUntil: 'domcontentloaded' });
  await page.waitForSelector('#composer-think-chip', { timeout: 15000 });
  await page.evaluate(async () => {
    const projMod = await import('/js/projectTab.js');
    projMod.openProjectsTab();
  });
  await page.waitForSelector('[data-projects-empty-cta]', { timeout: 10000 });

  srv.broadcastProjectCreated();
  await page.waitForSelector('[data-project="demo-auto-owned"]', { timeout: 10000 });
  await ctx.close();

  console.log('PASS', { shots: [s1, s2, s3] });
} finally {
  await browser.close();
  srv.wss.close();
  srv.server.close();
}
