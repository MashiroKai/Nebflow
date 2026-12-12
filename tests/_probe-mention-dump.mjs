// _probe-mention-dump.mjs — 一次性取证探针（本方自用，非门禁）：起真 web 树 + mock API/WS，
// 分别敲 `#` 与 `@`，把弹层每行的 DOM 结构、可见文本、头像节点全量 dump 出来 + 截图。
// 目的：定位「# 关联项目行里裸露的 token 地址」与「@ 补全里以代码字面量展示的 kind」的真实现状。
import { chromium } from 'playwright';
import { readFileSync, mkdirSync } from 'node:fs';
import { dirname, extname, join, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const rootDir = join(dirname(fileURLToPath(import.meta.url)), '..');
const web = join(rootDir, 'src', 'main', 'resources', 'web');
const outDir = join(rootDir, '..', '..', 'tmp', 'task-4658-839a9f6f', 'evidence');
mkdirSync(outDir, { recursive: true });

const mime = {
  '.html': 'text/html; charset=utf-8', '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8', '.svg': 'image/svg+xml', '.png': 'image/png',
  '.json': 'application/json; charset=utf-8', '.woff2': 'font/woff2', '.woff': 'font/woff', '.ttf': 'font/ttf',
};

const PROJECTS = [
  {
    id: 'proj-alpha', name: 'proj-alpha', workspace: 'D:\\stand\\proj-alpha', agentFile: 'AGENTS.md',
    description: 'Alpha 核心后端与网关项目，负责 WS 路由与会话编排。', createdAt: 1700000003000,
    device: '5c5118fd', local: true, botIds: ['bot-alpha'], botNames: ['AlphaBot'],
    bots: [{ id: 'bot-alpha', name: 'AlphaBot', isDefault: true }],
  },
  {
    id: 'proj-beta', name: 'proj-beta', workspace: '/Users/kaiyu/proj-beta', agentFile: 'AGENTS.md',
    description: 'Beta 文档与知识库项目。', createdAt: 1700000002000,
    device: 'Mashiros-MacBook-Pro', local: false, botIds: ['bot-beta'], botNames: ['BetaBot'],
    bots: [{ id: 'bot-beta', name: 'BetaBot', isDefault: false }],
  },
];

const BOTS = [
  {
    id: 'bot-alpha', name: 'AlphaBot', intro: '代码与构建助手', sessionId: 'bot-sess-alpha',
    avatar: { palette: ['#111827', '#FACC15', '#F97316'], pattern: ['0002000', '0022200', '0222220', '2212122', '2223222', '0222220', '0300030'] },
    isDefault: true, projectIds: ['proj-alpha'], updatedAt: 1700000003000,
  },
  {
    id: 'bot-beta', name: 'BetaBot', intro: '文档与测试助手', sessionId: 'bot-sess-beta',
    avatarUrl: '/api/bots/bot-beta/avatar-missing.png', avatar: { color: '#6366f1', pattern: [] },
    isDefault: false, projectIds: ['proj-beta'], updatedAt: 1700000002000,
  },
];

const browser = await chromium.launch();
const ctx = await browser.newContext({ viewport: { width: 1440, height: 900 }, deviceScaleFactor: 1 });
await ctx.addInitScript(() => {
  localStorage.setItem('nebflow_token', 'test');
  localStorage.setItem('nebflow_locale', 'zh-CN');
  localStorage.setItem('stand_sw', '0');
  localStorage.setItem('nebflow_theme', 'light');
  if (navigator.serviceWorker) {
    Object.defineProperty(navigator.serviceWorker, 'register', { value: () => Promise.resolve(), configurable: true });
  }
});
const page = await ctx.newPage();
page.on('pageerror', (e) => console.log('PAGEERROR:', e.message));

await page.route('**/*', (route) => {
  const url = new URL(route.request().url());
  const p = decodeURIComponent(url.pathname);
  if (p === '/api/neblink/status') {
    return route.fulfill({ json: { loggedIn: true, device: { id: '5c5118fd', displayName: 'DESKTOP-SPE3UDA' }, peers: [] } });
  }
  if (p === '/api/bots/bot-beta/avatar-missing.png') return route.fulfill({ status: 404, body: 'missing' });
  if (p === '/api/bots') return route.fulfill({ json: { bots: BOTS } });
  if (p === '/api/projects') return route.fulfill({ json: { projects: PROJECTS, unmounted: [] } });
  if (p.startsWith('/api/') || p.startsWith('/agents/')) return route.fulfill({ json: {} });
  const reqPath = p === '/' ? '/index.html' : p;
  const file = normalize(join(web, reqPath));
  if (!file.startsWith(normalize(web))) return route.fulfill({ status: 403 });
  try {
    return route.fulfill({ status: 200, contentType: mime[extname(file)] || 'application/octet-stream', body: readFileSync(file) });
  } catch { return route.fulfill({ status: 404 }); }
});

await page.routeWebSocket(/\/ws/, (ws) => {
  const config = () => ws.send(JSON.stringify({ type: 'configData', config: '{}', configured: true, onboarding: 'done' }));
  config();
  ws.send(JSON.stringify({ type: 'sessionList', sessions: [
    { id: 'temp-sess-1', name: '临时对话', agentName: 'temp', sessionKind: 'temp', lastMessageAt: 1700000006000, lastPreview: '最近消息' },
    { id: 'bot-sess-alpha', name: 'AlphaBot', agentName: 'Nebula', sessionKind: 'bot', botId: 'bot-alpha', lastMessageAt: 1700000005000, lastPreview: '最近消息' },
  ], folders: [], activeId: 'temp-sess-1' }));
  ws.onMessage((raw) => {
    try {
      const msg = JSON.parse(raw);
      if (msg.type === 'getConfig') config();
      else if (msg.type === 'ping') ws.send(JSON.stringify({ type: 'pong' }));
      else if (msg.type === 'getHistory') {
        ws.send(JSON.stringify({ type: 'historyPage', sessionId: msg.sessionId || 'temp-sess-1', messages: [], hasMore: false, offset: 0, total: 0 }));
      } else if (msg.type === 'switchSession' && msg.sessionId) {
        ws.send(JSON.stringify({ type: 'sessionSwitched', sessionId: msg.sessionId }));
      }
    } catch { /* ignore */ }
  });
});

await page.goto('http://localhost:1/', { waitUntil: 'domcontentloaded' });
await page.waitForSelector('#input', { state: 'visible', timeout: 15000 });
await page.waitForTimeout(600);

const input = page.locator('#input');
const dropdown = page.locator('#mention-dropdown');

async function dump(label) {
  const data = await page.evaluate(() => {
    const dd = document.querySelector('#mention-dropdown');
    const rows = Array.from(dd?.querySelectorAll('.mention-item') || []);
    const desc = (el) => el ? `${el.tagName.toLowerCase()}.${el.className}` : null;
    return {
      on: !!dd?.classList.contains('on'),
      groupTitle: dd?.querySelector('.dd-group-title')?.textContent || '',
      rows: rows.map((r) => ({
        text: r.innerText.replace(/\n/g, ' | '),
        kindAttr: r.getAttribute('data-mention-kind'),
        children: Array.from(r.children).map((c) => ({
          tag: desc(c),
          text: c.textContent,
          kind: c.getAttribute('data-mention-kind'),
          html: c.innerHTML.slice(0, 400),
        })),
      })),
    };
  });
  console.log(`\n===== ${label} =====`);
  console.log(JSON.stringify(data, null, 2));
  await page.screenshot({ path: join(outDir, `${label}.png`) });
}

await input.click();
await input.fill('#');
await dropdown.waitFor({ state: 'visible', timeout: 5000 });
await page.waitForTimeout(400);
await dump('01-hash-project-dropdown');

await input.fill('@');
await page.waitForTimeout(400);
await dump('02-at-mention-dropdown');

await browser.close();
