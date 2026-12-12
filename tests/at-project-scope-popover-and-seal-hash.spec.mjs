import { test, expect } from '@playwright/test';
import { readFileSync, mkdirSync } from 'node:fs';
import { dirname, extname, join, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const rootDir = join(dirname(fileURLToPath(import.meta.url)), '..');
const web = join(rootDir, 'src', 'main', 'resources', 'web');
const evidenceDir = join(
  rootDir,
  '..',
  '..',
  'tmp',
  'feat-at-project-scope-popover-and-seal-hash-20261208',
  'evidence'
);
mkdirSync(evidenceDir, { recursive: true });

const mime = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.json': 'application/json; charset=utf-8',
};

const PROJECTS = [
  {
    name: 'proj-alpha',
    workspace: 'D:\\stand\\proj-alpha',
    agentFile: 'AGENTS.md',
    description: 'Alpha 核心后端与网关项目，负责 WS 路由与会话编排。',
    createdAt: 1700000003000,
    device: 'DESKTOP-SPE3UDA',
    local: true,
    botIds: ['bot-alpha'],
    botNames: ['AlphaBot'],
  },
  {
    name: 'proj-beta',
    workspace: 'D:\\stand\\proj-beta',
    agentFile: 'AGENTS.md',
    description: 'Beta 文档与知识库项目。',
    createdAt: 1700000002000,
    device: 'DESKTOP-SPE3UDA',
    local: true,
    botIds: ['bot-beta'],
    botNames: ['BetaBot'],
  },
  {
    name: 'proj-gamma',
    workspace: 'D:\\stand\\proj-gamma',
    agentFile: 'AGENTS.md',
    description: '',
    createdAt: 1700000001000,
    device: 'KAI',
    local: false,
    botIds: [],
    botNames: [],
  },
];

const BOTS = [
  {
    id: 'bot-alpha',
    name: 'AlphaBot',
    intro: '代码与构建助手',
    sessionId: 'bot-sess-alpha',
    avatar: { color: '#10b981', pattern: [] },
    isDefault: true,
    projectIds: ['proj-alpha'],
  },
  {
    id: 'bot-empty',
    name: 'EmptyBot',
    intro: '未分配项目的 Bot',
    sessionId: 'bot-sess-empty',
    avatar: { color: '#6366f1', pattern: [] },
    isDefault: false,
    projectIds: [],
  },
];

const SESSIONS = [
  { id: 'bot-sess-alpha', name: 'AlphaBot', agentName: 'Nebula', sessionKind: 'bot', botId: 'bot-alpha', lastMessageAt: 1700000006000, lastPreview: '最近消息' },
  { id: 'bot-sess-empty', name: 'EmptyBot', agentName: 'Nebula', sessionKind: 'bot', botId: 'bot-empty', lastMessageAt: 1700000005000, lastPreview: '最近消息' },
  { id: 'temp-sess-1', name: '临时对话', agentName: 'temp', sessionKind: 'temp', lastMessageAt: 1700000004000, lastPreview: '最近消息' },
];

async function boot(page, mobile = false) {
  await page.setViewportSize(mobile ? { width: 390, height: 844 } : { width: 1440, height: 900 });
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
          device: { id: 'dev-1', displayName: 'DESKTOP-SPE3UDA', email: 'kai@stand.dev', githubLogin: 'kai-dev' },
          peers: [],
        },
      });
    }
    if (p === '/api/bots') {
      return route.fulfill({ json: { bots: BOTS } });
    }
    if (p === '/api/projects') {
      return route.fulfill({ json: { projects: PROJECTS, unmounted: [] } });
    }
    if (p === '/api/tasks' || p === '/api/todos') {
      return route.fulfill({
        json: {
          tasks: [{ id: 'deadbeef', name: '封存测试待办', kind: 'todo', completed: false, detail: '不应被 # 触发' }],
        },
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
        body: readFileSync(file),
      });
    } catch {
      return route.fulfill({ status: 404 });
    }
  });

  await page.routeWebSocket(/\/ws/, (ws) => {
    const config = () => ws.send(JSON.stringify({ type: 'configData', config: '{}', configured: true, onboarding: 'done' }));
    config();
    ws.send(JSON.stringify({
      type: 'sessionList',
      sessions: SESSIONS,
      folders: [],
      activeId: 'bot-sess-alpha',
    }));
    const historyMessages = [
      {
        type: 'user',
        text: '请帮我看一下 @proj-alpha 和 #封存测试待办·deadbeef 的情况',
        timestamp: 1700000005000,
      },
      {
        type: 'assistant',
        text: '好的，我来查看 @proj-alpha 与 @proj-gamma 。',
        timestamp: 1700000006000,
      },
    ];
    // requestId 回显是收帧判据（chat/historyPagination.js:94 matchHistoryResponse）：
    // 不回显的 historyPage 被走「陈旧帧」丢弃 ⇒ 首屏消息不落 DOM、`.mention-tag` 永不出现。
    const sendHistory = (sid, requestId) => {
      ws.send(JSON.stringify({
        type: 'historyPage',
        sessionId: sid,
        requestId: requestId || undefined,
        messages: historyMessages,
        hasMore: false,
        offset: 0,
        total: historyMessages.length,
      }));
    };
    ws.onMessage((raw) => {
      try {
        const msg = JSON.parse(raw);
        if (msg.type === 'getConfig') config();
        else if (msg.type === 'ping') ws.send(JSON.stringify({ type: 'pong' }));
        else if (msg.type === 'getHistory') sendHistory(msg.sessionId || 'bot-sess-alpha', msg.requestId);
        else if (msg.type === 'switchSession' && msg.sessionId) {
          ws.send(JSON.stringify({ type: 'sessionSwitched', sessionId: msg.sessionId }));
          sendHistory(msg.sessionId, msg.requestId);
        }
      } catch {}
    });
  });

  await page.goto('http://localhost:1/', { waitUntil: 'domcontentloaded' });
  await expect(page.locator('#input')).toBeVisible({ timeout: 15000 });
  if (mobile) {
    await page.waitForFunction(() => document.body.classList.contains('mobile-layer'));
  }
  await page.waitForFunction(() => document.querySelectorAll('.mention-tag').length > 0, { timeout: 10000 });
}

test.use({ deviceScaleFactor: 1 });

test('desktop: @project scope, # seal, and term-style project popover', async ({ page }) => {
  await boot(page, false);
  const input = page.locator('#input');
  const dropdown = page.locator('#mention-dropdown');

  // 1. 常驻 Bot（AlphaBot）只列出分配给它的 proj-alpha
  await input.click();
  await input.fill('@');
  await expect(dropdown).toHaveClass(/on/);
  const alphaItems = await dropdown.locator('.mention-item .mention-name').allTextContents();
  expect(alphaItems).toEqual(['proj-alpha']);
  await page.screenshot({ path: join(evidenceDir, '01-resident-bot-at-list.png') });

  // 1b. 未分配任何项目的常驻 Bot（EmptyBot）不列出未分配项目
  await page.locator('#messages-btn').click();
  const emptyConv = page.locator('[data-session-id="bot-sess-empty"]').first();
  await expect(emptyConv).toBeVisible();
  await emptyConv.click();
  await input.fill('');
  await input.fill('@');
  await expect(dropdown.locator('.mention-item')).toHaveCount(0);

  // 2. 临时会话列出全部 3 个项目
  const tempConv = page.locator('[data-session-id="temp-sess-1"]').first();
  await expect(tempConv).toBeVisible();
  await tempConv.click();
  await input.fill('');
  await input.fill('@');
  await expect(dropdown).toHaveClass(/on/);
  const tempItems = await dropdown.locator('.mention-item .mention-name').allTextContents();
  expect(tempItems.sort()).toEqual(['proj-alpha', 'proj-beta', 'proj-gamma']);
  await page.screenshot({ path: join(evidenceDir, '02-temp-session-at-list.png') });

  // 3. # 话题随待办封存一起封存：输入 # 不弹出补全
  await input.fill('');
  await input.fill('#');
  await page.waitForTimeout(200);
  await expect(dropdown).not.toHaveClass(/\bon\b/);
  await expect(page.locator('.todo-tag')).toHaveCount(0);

  // 4. 点击消息里的 @proj-alpha 弹出词条式简介小窗，不跳文件浏览器
  const tag = page.locator('.mention-tag[data-project="proj-alpha"]').first();
  await tag.click();
  const card = page.locator('.document-term-card');
  await expect(card).toBeVisible();
  await expect(card.locator('strong')).toHaveText('proj-alpha');
  await expect(card.locator('.document-term-summary')).toContainText('Alpha 核心后端与网关项目');
  await expect(card.locator('.document-term-meta')).toContainText('DESKTOP-SPE3UDA');
  await expect(card.locator('.document-term-meta')).toContainText('AlphaBot');
  await expect(card.locator('.document-term-path')).toContainText('D:\\stand\\proj-alpha');
  await expect(page.locator('#explorer-panel.open, .explorer-drawer.open')).toHaveCount(0);
  await page.screenshot({ path: join(evidenceDir, '03-desktop-project-popover.png') });

  // 关闭方式：关闭按钮 & Esc
  await card.locator('.document-term-close').click();
  await expect(card).toHaveCount(0);
  await tag.click();
  await expect(card).toBeVisible();
  await page.keyboard.press('Escape');
  await expect(card).toHaveCount(0);
});

test('mobile: @project popover stays inside viewport and does not open explorer', async ({ page }) => {
  await boot(page, true);
  const convRow = page.locator('#fm-conversations [data-session-id="bot-sess-alpha"]').first();
  await expect(convRow).toBeVisible();
  await convRow.click();
  const tag = page.locator('.mention-tag[data-project="proj-alpha"]').first();
  await expect(tag).toBeVisible();
  await tag.click();
  const card = page.locator('.document-term-card');
  await expect(card).toBeVisible();
  const box = await card.boundingBox();
  expect(box).not.toBeNull();
  expect(box.x).toBeGreaterThanOrEqual(0);
  expect(box.y).toBeGreaterThanOrEqual(0);
  expect(box.x + box.width).toBeLessThanOrEqual(390);
  expect(box.y + box.height).toBeLessThanOrEqual(844);
  await page.screenshot({ path: join(evidenceDir, '04-mobile-project-popover.png') });
});
