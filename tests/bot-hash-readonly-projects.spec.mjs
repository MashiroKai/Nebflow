import { chromium } from 'playwright';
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
  'task-bot-hash-readonly-projects-20261211',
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
  '.woff2': 'font/woff2',
  '.woff': 'font/woff',
  '.ttf': 'font/ttf',
};

const PROJECTS = [
  {
    name: 'proj-beta',
    workspace: 'D:\\stand\\proj-beta',
    agentFile: 'AGENTS.md',
    description: 'Beta 文档与知识库项目（未划分给 AlphaBot）。',
    createdAt: 1700000004000,
    device: 'KAI',
    local: false,
    botIds: ['bot-beta'],
    botNames: ['BetaBot'],
  },
  {
    name: 'proj-alpha',
    workspace: 'D:\\stand\\proj-alpha',
    agentFile: 'AGENTS.md',
    description: 'Alpha 核心后端与网关项目。',
    createdAt: 1700000003000,
    device: 'DESKTOP-SPE3UDA',
    local: true,
    botIds: ['bot-alpha'],
    botNames: ['AlphaBot'],
  },
  {
    name: 'proj-gamma',
    workspace: 'D:\\stand\\proj-gamma',
    agentFile: 'AGENTS.md',
    description: 'Gamma 前端工作台项目。',
    createdAt: 1700000002000,
    device: 'DESKTOP-SPE3UDA',
    local: true,
    botIds: ['bot-alpha'],
    botNames: ['AlphaBot'],
  },
  {
    name: 'proj-shared-ro',
    workspace: 'D:\\stand\\proj-shared-ro',
    agentFile: 'AGENTS.md',
    description: '公共参考仓（未分配任何 Bot）。',
    createdAt: 1700000001000,
    device: 'DESKTOP-SPE3UDA',
    local: true,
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
    avatar: {
      palette: ['#111827', '#FACC15', '#F97316'],
      pattern: ['0002000', '0022200', '0222220', '2212122', '2223222', '0222220', '0300030'],
    },
    isDefault: false,
    projectIds: ['proj-alpha', 'proj-gamma'],
    updatedAt: 1700000003000,
  },
  {
    id: 'bot-beta',
    name: 'BetaBot',
    intro: '文档与测试助手',
    sessionId: 'bot-sess-beta',
    avatar: { color: '#6366f1', pattern: [] },
    isDefault: false,
    projectIds: ['proj-beta'],
    updatedAt: 1700000002000,
  },
];

const SESSIONS = [
  { id: 'bot-sess-alpha', name: 'AlphaBot', agentName: 'Nebula', sessionKind: 'bot', botId: 'bot-alpha', lastMessageAt: 1700000006000, lastPreview: '最近消息' },
  { id: 'temp-sess-1', name: '临时对话', agentName: 'temp', sessionKind: 'temp', lastMessageAt: 1700000005000, lastPreview: '最近消息' },
];

let failures = 0;
function ok(label, cond, extra = '') {
  console.log(`${cond ? 'PASS' : 'FAIL'}  ${label}${extra ? '  — ' + extra : ''}`);
  if (!cond) failures++;
}

async function setupContext(browser, { mobile, theme }) {
  const ctx = await browser.newContext({
    viewport: mobile ? { width: 390, height: 844 } : { width: 1440, height: 900 },
    deviceScaleFactor: 1,
  });
  await ctx.addInitScript((th) => {
    localStorage.setItem('nebflow_token', 'test');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('stand_sw', '0');
    localStorage.setItem('nebflow_theme', th);
    if (navigator.serviceWorker) {
      Object.defineProperty(navigator.serviceWorker, 'register', {
        value: () => Promise.resolve(),
        configurable: true,
      });
    }
  }, theme);
  const page = await ctx.newPage();
  const pageErrors = [];
  page.on('pageerror', (e) => pageErrors.push(e.message));

  const historyMessages = [
    {
      type: 'ai',
      text: '你好，我是 AlphaBot。你可以用 `#` 引用我负责的项目或只读参考其他已挂载项目。',
      timestamp: 1700000004000,
    },
  ];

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
    if (p === '/api/bots') return route.fulfill({ json: { bots: BOTS } });
    if (p === '/api/projects') return route.fulfill({ json: { projects: PROJECTS, unmounted: [] } });
    if (p.startsWith('/api/') || p.startsWith('/agents/')) return route.fulfill({ json: {} });
    const reqPath = p === '/' ? '/index.html' : p;
    const file = normalize(join(web, reqPath));
    if (!file.startsWith(normalize(web))) return route.fulfill({ status: 403 });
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
    const sendHistory = (sid) => {
      ws.send(JSON.stringify({
        type: 'historyPage',
        sessionId: sid,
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
        else if (msg.type === 'getHistory') sendHistory(msg.sessionId || 'bot-sess-alpha');
        else if (msg.type === 'switchSession' && msg.sessionId) {
          ws.send(JSON.stringify({ type: 'sessionSwitched', sessionId: msg.sessionId }));
          sendHistory(msg.sessionId);
        } else if (typeof msg.content === 'string') {
          historyMessages.push({ type: 'user', text: msg.content, timestamp: Date.now() });
          ws.send(JSON.stringify({ type: 'done', sessionId: msg.sessionId || 'bot-sess-alpha' }));
        }
      } catch {}
    });
  });

  await page.goto('http://localhost:1/', { waitUntil: 'domcontentloaded' });
  await page.waitForSelector('#input', { state: 'visible', timeout: 15000 });
  await page.evaluate((th) => document.documentElement.setAttribute('data-theme', th), theme);
  if (mobile) {
    await page.waitForFunction(() => document.body.classList.contains('mobile-layer'));
    const convRow = page.locator('#fm-conversations [data-session-id="bot-sess-alpha"]').first();
    await convRow.waitFor({ state: 'visible', timeout: 10000 });
    await convRow.click();
    await page.waitForSelector('#input', { state: 'visible', timeout: 10000 });
  }
  await page.waitForFunction(async () => {
    const { getCachedBots } = await import('/js/botMode.js');
    return getCachedBots().length >= 2;
  }, null, { timeout: 10000 });
  return { ctx, page, pageErrors };
}

const browser = await chromium.launch();
try {
  for (const mobile of [false, true]) {
    for (const theme of ['light', 'dark']) {
      const prefix = `${mobile ? 'mobile' : 'desktop'}-${theme}`;
      const { ctx, page, pageErrors } = await setupContext(browser, { mobile, theme });
      const input = page.locator('#input');
      const dropdown = page.locator('#mention-dropdown');

      // 1. Bot 对话输入 `#`：已划分项目靠前无「只读」，未划分项目排在后面带「只读」徽标
      await input.click();
      await input.fill('#');
      await dropdown.waitFor({ state: 'visible', timeout: 5000 });
      const ddCheck = await page.evaluate(() => {
        const dd = document.querySelector('#mention-dropdown');
        const items = Array.from(dd?.querySelectorAll('.mention-item') || []);
        const rows = items.map((el) => {
          const nameEl = el.querySelector('.mention-name');
          const roBadge = el.querySelector('.mention-badge[data-mention-kind="readonly"]');
          const allBadges = Array.from(el.querySelectorAll('.mention-badge')).map((b) => b.textContent?.trim());
          const pathEl = el.querySelector('.mention-path');
          const nr = nameEl?.getBoundingClientRect();
          const br = roBadge?.getBoundingClientRect();
          const pr = pathEl?.getBoundingClientRect();
          const overlaps = !!(nr && br && !(nr.right <= br.left || br.right <= nr.left || nr.bottom <= br.top || br.bottom <= nr.top))
            || !!(br && pr && !(br.right <= pr.left || pr.right <= br.left || br.bottom <= pr.top || pr.bottom <= br.top));
          return {
            name: nameEl?.textContent?.trim(),
            hasReadOnly: !!roBadge,
            readOnlyText: roBadge?.textContent?.trim() || '',
            allBadges,
            overlaps,
          };
        });
        const ddRect = dd?.getBoundingClientRect();
        return {
          on: !!dd?.classList.contains('on'),
          rows,
          noOverflow: document.documentElement.scrollWidth <= document.documentElement.clientWidth,
          ddInViewport: !!ddRect && ddRect.left >= 0 && ddRect.right <= document.documentElement.clientWidth,
        };
      });

      const names = ddCheck.rows.map((r) => r.name);
      const assignedFirst = names.slice(0, 2).join(',') === 'proj-alpha,proj-gamma'
        && !ddCheck.rows[0]?.hasReadOnly
        && !ddCheck.rows[1]?.hasReadOnly;
      const readOnlyAfter = names.slice(2, 4).join(',') === 'proj-beta,proj-shared-ro'
        && ddCheck.rows[2]?.hasReadOnly && ddCheck.rows[2]?.readOnlyText === '只读'
        && ddCheck.rows[3]?.hasReadOnly && ddCheck.rows[3]?.readOnlyText === '只读';
      const noRowOverlap = ddCheck.rows.every((r) => !r.overlaps);

      ok(
        `${prefix}: Bot # shows assigned first & unassigned read-only after with zero overlap`,
        ddCheck.on && assignedFirst && readOnlyAfter && noRowOverlap && ddCheck.noOverflow && ddCheck.ddInViewport,
        JSON.stringify(ddCheck)
      );
      await page.screenshot({ path: join(evidenceDir, `${prefix}-01-bot-hash-dropdown.png`) });

      // 2. 关键词模糊过滤未划分项目并回车插入完整 `#proj-beta `
      await input.fill('#beta');
      await page.waitForTimeout(120);
      const filteredCheck = await page.evaluate(() => {
        const items = Array.from(document.querySelectorAll('#mention-dropdown .mention-item'));
        return items.map((el) => ({
          name: el.querySelector('.mention-name')?.textContent?.trim(),
          ro: !!el.querySelector('.mention-badge[data-mention-kind="readonly"]'),
        }));
      });
      await page.keyboard.press('Enter');
      await page.waitForTimeout(100);
      const insertedVal = await input.inputValue();
      ok(
        `${prefix}: #beta filters to proj-beta (只读) and Enter inserts '#proj-beta '`,
        filteredCheck.length === 1 && filteredCheck[0].name === 'proj-beta' && filteredCheck[0].ro && insertedVal === '#proj-beta ',
        JSON.stringify({ filteredCheck, insertedVal })
      );

      // 3. 发送含未划分项目的消息，气泡中 `#proj-beta` 正常高亮为 `.mention-tag`
      await input.fill('#proj-beta 请只读排查一下配置');
      await page.keyboard.press('Enter');
      await page.waitForFunction(() => document.querySelectorAll('.mention-tag[data-project="proj-beta"]').length > 0, null, { timeout: 5000 });
      const chipText = await page.locator('.mention-tag[data-project="proj-beta"]').first().textContent();
      ok(`${prefix}: #proj-beta renders as .mention-tag chip in bubble`, chipText === '#proj-beta', chipText || '');
      await page.screenshot({ path: join(evidenceDir, `${prefix}-02-bot-hash-bubble-chip.png`) });

      // 4. 切回非 Bot 临时会话：输入 `#` 应全部项目且无「只读」徽标
      if (!mobile) {
        await page.evaluate(() => {
          const el = /** @type {HTMLElement | null} */ (document.querySelector('[data-session-id="temp-sess-1"]'));
          el?.click();
        });
        await page.waitForFunction(async () => {
          const state = (await import('/js/state.js')).default;
          return state.activeSessionId === 'temp-sess-1';
        }, null, { timeout: 5000 });
        await input.click();
        await input.fill('#');
        await dropdown.waitFor({ state: 'visible', timeout: 5000 });
        const tempCheck = await page.evaluate(() => {
          const roCount = document.querySelectorAll('#mention-dropdown .mention-badge[data-mention-kind="readonly"]').length;
          const total = document.querySelectorAll('#mention-dropdown .mention-item').length;
          return { roCount, total };
        });
        ok(`${prefix}: non-bot session shows all projects without readonly badge`, tempCheck.total === 4 && tempCheck.roCount === 0, JSON.stringify(tempCheck));
      }

      ok(`${prefix}: zero page errors`, pageErrors.length === 0, pageErrors.join('; '));
      await ctx.close();
    }
  }
} finally {
  await browser.close();
}

if (failures > 0) {
  console.error(`\nTOTAL FAILURES: ${failures}`);
  process.exit(1);
}
console.log('\nALL BOT # READ-ONLY PROJECT CHECKS PASSED');
