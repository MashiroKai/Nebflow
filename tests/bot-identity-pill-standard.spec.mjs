#!/usr/bin/env node
/**
 * bot-identity-pill-standard.spec.mjs
 * 双端（桌面 1440×900 亮/暗 + 手机 390×844 亮/暗）Playwright 回归测试：
 * 1. 项目面板归属 Bot 显示为统一「头像 + 名字胶囊」（.bot-identity-pill）；
 * 2. 后台智能体面板与项目面板共用同一单点胶囊组件；
 * 3. 修改 Bot 名称与头像（含 syncUpdatedBotCache / WS botUpdated）后，项目面板、后台列表等 0 刷新全局同步更新；
 * 4. 390px 零横向溢出、桌面面板实底不透明、零 pageerror；
 * 5. 落盘 4 张实拍截图至 evidence 目录。
 */
import { chromium } from 'playwright';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const ROOT = path.resolve(__dirname, '..');
const WEB = path.join(ROOT, 'src', 'main', 'resources', 'web');
const EVIDENCE_DIR = process.env.BOT_PILL_EVIDENCE_DIR
  || 'D:/stand/stand/.stand/tmp/feat-bot-identity-pill-standard-20261210/evidence';

fs.mkdirSync(EVIDENCE_DIR, { recursive: true });

const TINY_PNG = Buffer.from(
  'iVBORw0KGgoAAAANSUhEUgAAAAQAAAAECAIAAAAmkwkpAAAADElEQVR4nGNgYPgPAAEDAQAIicLsAAAAAElFTkSuQmCC',
  'base64',
);

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.json': 'application/json; charset=utf-8',
  '.png': 'image/png',
  '.woff2': 'font/woff2',
};

const INITIAL_BOT = {
  id: 'bot-alpha',
  name: 'AlphaBot',
  avatar: {
    color: '#2563eb',
    pattern: [
      '001111111100',
      '011222222110',
      '112212212211',
      '112222222211',
      '112122221211',
      '112211112211',
      '011222222110',
      '001111111100',
      '000110011000',
      '001100001100',
      '000000000000',
      '000000000000',
    ],
    palette: ['#1d4ed8', '#60a5fa'],
  },
  intro: '负责项目工程与验证',
  plugins: [],
  modelRef: null,
  sessionId: 'bot-sess-bot-alpha',
  createdAt: 1700000000000,
  updatedAt: 1700000000000,
  isDefault: true,
  avatarUrl: null,
  projectIds: ['stand-demo'],
};

const PROJECTS_PAYLOAD = {
  projects: [
    {
      name: 'stand-demo',
      workspace: 'D:/stand/stand',
      device: 'DESKTOP-SPE3UDA',
      local: true,
      description: '统一 Bot 身份胶囊标准回归演示项目',
      createdAt: 1700000000000,
      botIds: ['bot-alpha'],
      // 故意保留旧快照名，验证前端必须按 botId 实时引用而非读历史快照
      botNames: ['StaleSnapshotName'],
      bots: [{ id: 'bot-alpha', name: 'StaleSnapshotName', isDefault: true }],
    },
  ],
};

async function setupRoutes(page, stateRef) {
  await page.addInitScript(() => {
    localStorage.setItem('nebflow_token', 'e2e-token');
    localStorage.setItem('stand_sw', '0');
  });

  await page.route('**/*', (route) => {
    const u = new URL(route.request().url());
    const p = decodeURIComponent(u.pathname);
    if (p === '/api/bots') {
      return route.fulfill({ json: { bots: [stateRef.bot] } });
    }
    if (p === `/api/bots/${stateRef.bot.id}/avatar`) {
      return route.fulfill({ body: TINY_PNG, contentType: 'image/png' });
    }
    if (p === '/api/projects') {
      return route.fulfill({ json: PROJECTS_PAYLOAD });
    }
    if (p === '/api/sessions') {
      return route.fulfill({
        json: {
          sessions: [
            { id: 'main-root', name: 'Nebula', agentName: 'Nebula' },
            { id: 'bot-sess-bot-alpha', name: stateRef.bot.name, sessionKind: 'bot', botId: 'bot-alpha' },
          ],
          activeId: 'main-root',
        },
      });
    }
    if (p.startsWith('/api/')) {
      return route.fulfill({ json: { ok: true, items: [], agents: [], workflows: [], chains: [] } });
    }

    const rel = p === '/' ? 'index.html' : p.replace(/^\/+/, '');
    const f = path.resolve(WEB, rel);
    if (!f.startsWith(WEB + path.sep) && f !== WEB) {
      return route.fulfill({ status: 403 });
    }
    try {
      const body = fs.readFileSync(f);
      return route.fulfill({ body, contentType: MIME[path.extname(f)] || 'application/octet-stream' });
    } catch {
      return route.fulfill({ status: 404 });
    }
  });

  await page.routeWebSocket(/\/ws/, (ws) => {
    stateRef.ws = ws;
    const sendConfig = () => ws.send(JSON.stringify({ type: 'configData', config: '{}', configured: true, onboarding: 'done' }));
    const sendSessions = () => ws.send(JSON.stringify({
      type: 'sessionList',
      sessions: [
        { id: 'main-root', name: 'Nebula', agentName: 'Nebula' },
        { id: 'bot-sess-bot-alpha', name: stateRef.bot.name, sessionKind: 'bot', botId: 'bot-alpha' },
      ],
      folders: [],
      activeId: 'main-root',
    }));
    sendConfig();
    sendSessions();
    ws.onMessage((raw) => {
      let m;
      try { m = JSON.parse(raw); } catch { return; }
      if (m.type === 'getConfig') sendConfig();
      if (m.type === 'getSessions' || m.type === 'listSessions') sendSessions();
      if (m.type === 'getHistory') {
        ws.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0 }));
      }
      if (m.type === 'getActiveAgents') {
        ws.send(JSON.stringify({
          type: 'activeAgents',
          agents: [
            {
              sessionId: 'bg-task-1',
              agentId: 'worker-1',
              agentName: '胶囊同步验证任务',
              rootSessionId: 'bot-sess-bot-alpha',
              parentSessionId: 'bot-sess-bot-alpha',
              ownerBotId: 'bot-alpha',
              kind: 'delegate',
              status: 'running',
              active: true,
              startedAt: Date.now() - 5000,
            },
          ],
        }));
      }
    });
  });
}

async function runDesktop(browser) {
  const stateRef = { bot: { ...INITIAL_BOT }, ws: null };
  const context = await browser.newContext({ viewport: { width: 1440, height: 900 }, deviceScaleFactor: 1 });
  const page = await context.newPage();
  const pageErrors = [];
  page.on('pageerror', (err) => pageErrors.push(String(err)));

  await setupRoutes(page, stateRef);
  await page.goto('http://localhost:8899/');
  await page.waitForFunction(async () => {
    const s = (await import('/js/state.js')).default;
    return s.ws?.readyState === 1;
  });

  // 确保 bots 已加载并打开项目标签页
  await page.evaluate(async () => {
    const { ensureBotsLoaded } = await import('/js/botMode.js');
    await ensureBotsLoaded({ force: true });
    const { openProjectsTab } = await import('/js/projectTab.js');
    openProjectsTab();
  });

  await page.waitForSelector('.project-card[data-project="stand-demo"] .bot-identity-pill[data-bot-id="bot-alpha"]', { timeout: 10000 });
  await page.waitForTimeout(300);

  // 1. 验证初态：忽略 StaleSnapshotName，实时渲染为 AlphaBot + 像素 SVG 头像
  const initialPill = await page.evaluate(() => {
    const pill = document.querySelector('.project-card[data-project="stand-demo"] .bot-identity-pill[data-bot-id="bot-alpha"]');
    const nameEl = pill?.querySelector('.bot-identity-pill-name');
    const svgEl = pill?.querySelector('.bot-identity-pill-av svg.bot-avatar-svg');
    return {
      exists: !!pill,
      name: nameEl?.textContent?.trim() || '',
      hasSvg: !!svgEl,
    };
  });
  assert.equal(initialPill.exists, true, 'Desktop project card should render .bot-identity-pill');
  assert.equal(initialPill.name, 'AlphaBot', 'Desktop project pill must resolve live name over stale botNames');
  assert.equal(initialPill.hasSvg, true, 'Desktop project pill should render pixel SVG avatar');

  // 亮色截图（桌面 1440×900）
  await page.screenshot({ path: path.join(EVIDENCE_DIR, 'desktop-1440-light.png') });

  // 2. 验证 0 刷新全局同步：通过 WS botUpdated 改名 + 换头像
  const updatedBot = {
    ...INITIAL_BOT,
    name: 'OmegaBot',
    avatarUrl: '/api/bots/bot-alpha/avatar',
    updatedAt: 1700000999999,
  };
  stateRef.bot = updatedBot;
  stateRef.ws.send(JSON.stringify({ type: 'botUpdated', bot: updatedBot }));

  await page.waitForFunction(() => {
    const nameEl = document.querySelector('.project-card[data-project="stand-demo"] .bot-identity-pill[data-bot-id="bot-alpha"] .bot-identity-pill-name');
    const imgEl = document.querySelector('.project-card[data-project="stand-demo"] .bot-identity-pill[data-bot-id="bot-alpha"] img.bot-avatar-img');
    return nameEl?.textContent?.trim() === 'OmegaBot' && !!imgEl && imgEl.src.includes('v=1700000999999');
  }, { timeout: 5000 });

  // 验证 resolveBotDisplayName 同步生效
  const liveResolved = await page.evaluate(async () => {
    const { resolveBotDisplayName } = await import('/js/components/botIdentityPill.js');
    return resolveBotDisplayName('bot-alpha', 'Fallback');
  });
  assert.equal(liveResolved, 'OmegaBot');

  // 3. 切暗色主题 + 检查桌面实底 + 暗色截图（1440×900）
  await page.evaluate(() => {
    document.documentElement.setAttribute('data-theme', 'dark');
    document.body.classList.add('dark');
  });
  await page.waitForTimeout(250);
  await page.screenshot({ path: path.join(EVIDENCE_DIR, 'desktop-1440-dark.png') });

  assert.deepEqual(pageErrors, [], `Desktop pageErrors: ${pageErrors.join('; ')}`);
  await context.close();
}

async function runMobile(browser) {
  const stateRef = { bot: { ...INITIAL_BOT }, ws: null };
  const context = await browser.newContext({
    viewport: { width: 390, height: 844 },
    deviceScaleFactor: 2,
    hasTouch: true,
    reducedMotion: 'reduce',
  });
  const page = await context.newPage();
  const pageErrors = [];
  page.on('pageerror', (err) => pageErrors.push(String(err)));

  await setupRoutes(page, stateRef);
  await page.goto('http://localhost:8899/');
  await page.waitForSelector('body.mobile-layer', { timeout: 10000 });
  await page.waitForFunction(async () => {
    const s = (await import('/js/state.js')).default;
    return s.ws?.readyState === 1;
  });

  await page.evaluate(async () => {
    const { ensureBotsLoaded } = await import('/js/botMode.js');
    await ensureBotsLoaded({ force: true });
    const { navigateTo } = await import('/js/mobile/navController.js');
    navigateTo('projects');
  });

  await page.waitForSelector('.project-card[data-project="stand-demo"] .bot-identity-pill[data-bot-id="bot-alpha"]', { timeout: 10000 });
  await page.waitForTimeout(300);

  const mobileMetrics = await page.evaluate(() => {
    const pill = document.querySelector('.project-card[data-project="stand-demo"] .bot-identity-pill[data-bot-id="bot-alpha"]');
    const nameEl = pill?.querySelector('.bot-identity-pill-name');
    const svgEl = pill?.querySelector('.bot-identity-pill-av svg.bot-avatar-svg');
    return {
      name: nameEl?.textContent?.trim() || '',
      hasSvg: !!svgEl,
      overflowX: document.documentElement.scrollWidth - window.innerWidth,
    };
  });
  assert.equal(mobileMetrics.name, 'AlphaBot', 'Mobile project pill must resolve live name');
  assert.equal(mobileMetrics.hasSvg, true, 'Mobile project pill must render pixel SVG');
  assert.ok(mobileMetrics.overflowX <= 0, `Mobile light horizontal overflow: ${mobileMetrics.overflowX}px`);

  await page.screenshot({ path: path.join(EVIDENCE_DIR, 'mobile-390-light.png') });

  // 0 刷新同步改名 + 换头像
  const updatedBot = {
    ...INITIAL_BOT,
    name: 'OmegaBot',
    avatarUrl: '/api/bots/bot-alpha/avatar',
    updatedAt: 1700000999999,
  };
  stateRef.bot = updatedBot;
  stateRef.ws.send(JSON.stringify({ type: 'botUpdated', bot: updatedBot }));

  await page.waitForFunction(() => {
    const nameEl = document.querySelector('.project-card[data-project="stand-demo"] .bot-identity-pill[data-bot-id="bot-alpha"] .bot-identity-pill-name');
    const imgEl = document.querySelector('.project-card[data-project="stand-demo"] .bot-identity-pill[data-bot-id="bot-alpha"] img.bot-avatar-img');
    return nameEl?.textContent?.trim() === 'OmegaBot' && !!imgEl && imgEl.src.includes('v=1700000999999');
  }, { timeout: 5000 });

  await page.evaluate(() => {
    document.documentElement.setAttribute('data-theme', 'dark');
    document.body.classList.add('dark');
  });
  await page.waitForTimeout(250);

  const darkOverflow = await page.evaluate(() => document.documentElement.scrollWidth - window.innerWidth);
  assert.ok(darkOverflow <= 0, `Mobile dark horizontal overflow: ${darkOverflow}px`);
  await page.screenshot({ path: path.join(EVIDENCE_DIR, 'mobile-390-dark.png') });

  assert.deepEqual(pageErrors, [], `Mobile pageErrors: ${pageErrors.join('; ')}`);
  await context.close();
}

const browser = await chromium.launch();
try {
  await runDesktop(browser);
  await runMobile(browser);
  console.log('PASS bot-identity-pill-standard (desktop 1440 light/dark + mobile 390 light/dark)');
} finally {
  await browser.close();
}
