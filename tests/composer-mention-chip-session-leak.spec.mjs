import { chromium } from 'playwright';
import { readFileSync } from 'node:fs';
import { extname, join, normalize, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';

const rootDir = join(dirname(fileURLToPath(import.meta.url)), '..');
const web = join(rootDir, 'src', 'main', 'resources', 'web');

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
    name: 'proj-alpha',
    workspace: 'D:\\stand\\proj-alpha',
    agentFile: 'AGENTS.md',
    description: 'Alpha backend',
    createdAt: 1700000003000,
    device: 'DESKTOP-SPE3UDA',
    local: true,
    botIds: ['bot-mashiro'],
    botNames: ['Mashiro'],
  },
];

const BOTS = [
  {
    id: 'bot-mashiro',
    name: 'Mashiro',
    intro: '默认助手',
    sessionId: 'bot-sess-mashiro',
    avatar: {
      palette: ['#111827', '#FACC15', '#F97316'],
      pattern: ['0002000', '0022200', '0222220', '2212122', '2223222', '0222220', '0300030'],
    },
    isDefault: true,
    projectIds: ['proj-alpha'],
    updatedAt: 1700000003000,
  },
  {
    id: 'bot-beta',
    name: 'BetaBot',
    intro: '测试助手',
    sessionId: 'bot-sess-beta',
    avatar: { color: '#6366f1', pattern: [] },
    isDefault: false,
    projectIds: [],
    updatedAt: 1700000002000,
  },
];

const SESSIONS = [
  { id: 'bot-sess-mashiro', name: 'Mashiro', agentName: 'Nebula', sessionKind: 'bot', botId: 'bot-mashiro', lastMessageAt: 1700000006000, lastPreview: 'hello' },
  { id: 'bot-sess-beta', name: 'BetaBot', agentName: 'Nebula', sessionKind: 'bot', botId: 'bot-beta', lastMessageAt: 1700000005000, lastPreview: 'beta' },
  { id: 'temp-sess-1', name: '临时对话', agentName: 'temp', sessionKind: 'temp', lastMessageAt: 1700000004000, lastPreview: 'temp' },
];

let failures = 0;
function ok(label, cond, extra = '') {
  console.log(`${cond ? 'PASS' : 'FAIL'}  ${label}${extra ? '  — ' + extra : ''}`);
  if (!cond) failures++;
}

async function setupContext(browser) {
  const ctx = await browser.newContext({ viewport: { width: 1440, height: 900 }, deviceScaleFactor: 1 });
  await ctx.addInitScript(() => {
    localStorage.setItem('nebflow_token', 'test');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('stand_sw', '0');
    localStorage.setItem('nebflow_theme', 'dark');
    if (navigator.serviceWorker) {
      Object.defineProperty(navigator.serviceWorker, 'register', {
        value: () => Promise.resolve(),
        configurable: true,
      });
    }
  });

  const page = await ctx.newPage();
  const pageErrors = [];
  const sentMessages = [];
  page.on('pageerror', (e) => pageErrors.push(e.message));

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
      activeId: 'bot-sess-mashiro',
    }));
    const sendHistory = (sid) => {
      ws.send(JSON.stringify({
        type: 'historyPage',
        sessionId: sid,
        messages: [{ type: 'ai', text: `History for ${sid}`, timestamp: 1700000004000 }],
        hasMore: false,
        offset: 0,
        total: 1,
      }));
    };
    ws.onMessage((raw) => {
      try {
        const msg = JSON.parse(raw);
        if (msg.type === 'getConfig') config();
        else if (msg.type === 'ping') ws.send(JSON.stringify({ type: 'pong' }));
        else if (msg.type === 'getHistory') sendHistory(msg.sessionId || 'bot-sess-mashiro');
        else if (msg.type === 'switchSession' && msg.sessionId) {
          ws.send(JSON.stringify({ type: 'sessionSwitched', sessionId: msg.sessionId }));
          sendHistory(msg.sessionId);
        } else if (typeof msg.content === 'string') {
          sentMessages.push({ sessionId: msg.sessionId, content: msg.content });
          ws.send(JSON.stringify({ type: 'done', sessionId: msg.sessionId || 'bot-sess-mashiro' }));
        }
      } catch {}
    });
  });

  await page.goto('http://localhost:1/', { waitUntil: 'domcontentloaded' });
  await page.waitForSelector('#input', { state: 'visible', timeout: 15000 });
  await page.waitForFunction(async () => {
    const state = (await import('/js/state.js')).default;
    const { getCachedBots } = await import('/js/botMode.js');
    return state.activeSessionId === 'bot-sess-mashiro' && getCachedBots().length >= 2;
  }, null, { timeout: 10000 });
  return { ctx, page, pageErrors, sentMessages };
}

const browser = await chromium.launch();
try {
  const { ctx, page, pageErrors, sentMessages } = await setupContext(browser);
  const input = page.locator('#input');
  const dropdown = page.locator('#mention-dropdown');

  // 1. 在会话 A (bot-sess-mashiro) 中通过 @ 补全选中 @Mashiro，确认渲染了 @Mashiro 胶囊
  await input.click();
  await input.fill('@Ma');
  await dropdown.waitFor({ state: 'visible', timeout: 5000 });
  await dropdown.locator('.mention-item', { hasText: 'Mashiro' }).first().click();
  await page.waitForFunction(() => document.querySelectorAll('#composer-bot-chips .composer-bot-chip').length === 1, null, { timeout: 5000 });

  const chipTextA = await page.locator('#composer-bot-chips .composer-bot-chip-name').first().textContent();
  ok('Session A renders @Mashiro chip after autocomplete pick', chipTextA === '@Mashiro', `chip=${chipTextA}`);

  // 2. 切换到会话 B (temp-sess-1)，验证输入框与 @ 胶囊完全干净（无串会话残留）
  await page.locator('#messages-btn').click();
  await page.locator('#fm-conversations [data-session-id="temp-sess-1"]').first().click();
  await page.waitForFunction(async () => {
    const state = (await import('/js/state.js')).default;
    return state.activeSessionId === 'temp-sess-1';
  }, null, { timeout: 5000 });

  const stateInB = await page.evaluate(() => ({
    value: /** @type {HTMLTextAreaElement} */ (document.querySelector('#input'))?.value || '',
    chips: document.querySelectorAll('#composer-bot-chips .composer-bot-chip').length,
    dropdownOn: !!document.querySelector('#mention-dropdown')?.classList.contains('on'),
  }));
  ok('Session B has empty input, 0 @ chips, and closed dropdown',
    stateInB.value === '' && stateInB.chips === 0 && !stateInB.dropdownOn,
    JSON.stringify(stateInB));

  // 3. 在会话 B 输入并发送普通消息，验证不会误带会话 A 的 @Mashiro 目标
  await input.fill('hello in temp');
  await input.press('Enter');
  await page.waitForFunction(() => document.querySelector('#input')?.value === '', null, { timeout: 5000 });
  const lastSentB = sentMessages[sentMessages.length - 1];
  ok('Session B sent message does not carry Session A @Mashiro',
    lastSentB && lastSentB.sessionId === 'temp-sess-1' && lastSentB.content === 'hello in temp',
    JSON.stringify(lastSentB));

  // 4. 切回会话 A (bot-sess-mashiro)，验证草稿和 @Mashiro 胶囊按会话恢复
  await page.locator('[data-session-id="bot-sess-mashiro"]').first().click();
  await page.waitForFunction(async () => {
    const state = (await import('/js/state.js')).default;
    return state.activeSessionId === 'bot-sess-mashiro';
  }, null, { timeout: 5000 });

  const restoredA = await page.evaluate(() => ({
    value: /** @type {HTMLTextAreaElement} */ (document.querySelector('#input'))?.value || '',
    chips: Array.from(document.querySelectorAll('#composer-bot-chips .composer-bot-chip-name')).map((el) => el.textContent),
  }));
  ok('Switching back to Session A restores draft text and @Mashiro chip',
    restoredA.value.includes('@Mashiro') && restoredA.chips.length === 1 && restoredA.chips[0] === '@Mashiro',
    JSON.stringify(restoredA));

  // 5. 打开 @ 补全浮层后，不经过 blur 直接程序化切到会话 C (bot-sess-beta)，验证浮层关闭且无芯片残留
  await input.click();
  await input.fill('@Be');
  await dropdown.waitFor({ state: 'visible', timeout: 5000 });
  await page.evaluate(async () => {
    const { openBotSession } = await import('/js/botMode.js');
    openBotSession({ id: 'bot-beta', name: 'BetaBot', sessionId: 'bot-sess-beta' });
  });
  await page.waitForFunction(async () => {
    const state = (await import('/js/state.js')).default;
    return state.activeSessionId === 'bot-sess-beta';
  }, null, { timeout: 5000 });

  const stateInC = await page.evaluate(() => ({
    value: /** @type {HTMLTextAreaElement} */ (document.querySelector('#input'))?.value || '',
    chips: document.querySelectorAll('#composer-bot-chips .composer-bot-chip').length,
    dropdownOn: !!document.querySelector('#mention-dropdown')?.classList.contains('on'),
  }));
  ok('Programmatic switchSession closes @ autocomplete dropdown and clears chips',
    stateInC.value === '' && stateInC.chips === 0 && !stateInC.dropdownOn,
    JSON.stringify(stateInC));

  // 6. 在会话 C 输入 @BetaBot 后调用 returnToMainSession()，验证不会把 @BetaBot 芯片带回主会话
  await input.fill('@BetaBot ');
  await input.dispatchEvent('input');
  await page.waitForFunction(() => document.querySelectorAll('#composer-bot-chips .composer-bot-chip').length === 1, null, { timeout: 5000 });
  await page.evaluate(async () => {
    const { returnToMainSession } = await import('/js/botMode.js');
    returnToMainSession();
  });
  await page.waitForFunction(async () => {
    const state = (await import('/js/state.js')).default;
    return state.activeSessionId === 'bot-sess-mashiro';
  }, null, { timeout: 5000 });

  const afterReturnMain = await page.evaluate(() => ({
    chips: Array.from(document.querySelectorAll('#composer-bot-chips .composer-bot-chip-name')).map((el) => el.textContent),
  }));
  ok('returnToMainSession isolates composer chips (no @BetaBot leak)',
    !afterReturnMain.chips.includes('@BetaBot'),
    JSON.stringify(afterReturnMain));

  ok('zero uncaught pageerror', pageErrors.length === 0, JSON.stringify(pageErrors));
  await ctx.close();
} finally {
  await browser.close();
}

if (failures > 0) {
  console.error(`\n${failures} failure(s)`);
  process.exit(1);
}
console.log('\nALL PASSED');
