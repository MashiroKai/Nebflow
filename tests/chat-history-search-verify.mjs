import { createRequire } from 'node:module';
import { readFileSync, mkdirSync } from 'node:fs';
import { join, extname, normalize, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';

const REPO = join(dirname(fileURLToPath(import.meta.url)), '..');
const require = createRequire(join(process.env.PLAYWRIGHT_ROOT || REPO, 'package.json'));
const { chromium } = require('playwright');

const WEB = join(REPO, 'src', 'main', 'resources', 'web');
const SHOTS = 'D:/stand-tmp/stand-chat-search/shots';
mkdirSync(SHOTS, { recursive: true });

const MIME = {
  '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.svg': 'image/svg+xml',
  '.png': 'image/png', '.ico': 'image/x-icon', '.json': 'application/json',
  '.woff2': 'font/woff2', '.woff': 'font/woff', '.ttf': 'font/ttf',
};

const NOW = Date.now();
const DAY = 86400000;
const MAIN_SID = 'main-session-001';
const BRIDGE_SID = 'bridge-session-002';
const ASK_SID = 'ask-9f8e7d6c';

const SESSIONS = {
  activeId: MAIN_SID,
  folders: [],
  sessions: [
    { id: MAIN_SID, name: '主对话（Nebula）', agentName: 'Nebula', createdAt: NOW - 45 * DAY, updatedAt: NOW - 60000 },
    { id: BRIDGE_SID, name: '微信桥接对话', createdAt: NOW - 20 * DAY, updatedAt: NOW - 3 * DAY },
  ],
};

const MESSAGE_HITS = [
  {
    sid: MAIN_SID, ord: 101, kind: 'message', ts: NOW - 60000,
    snippet: '今天的最新对话：已确认服务状态正常', stableId: 'a'.repeat(64), occurrenceCount: 1,
    extra: { role: 'ai', origin: 'memory-db' },
  },
  {
    sid: BRIDGE_SID, ord: 201, kind: 'message', ts: NOW - 3 * DAY,
    snippet: '微信桥接历史消息：下周评审会纪要已整理', stableId: 'b'.repeat(64), occurrenceCount: 1,
    extra: { role: 'user', origin: 'memory-db' },
  },
  {
    sid: ASK_SID, ord: 301, kind: 'message', ts: NOW - 10 * DAY,
    snippet: '画布问答记录：这段检索路径为什么只查了最近消息', stableId: 'c'.repeat(64), occurrenceCount: 1,
    extra: { role: 'user', origin: 'memory-db' },
  },
  {
    sid: MAIN_SID, ord: 12, kind: 'message', ts: NOW - 35 * DAY,
    snippet: '压缩前早期消息：第一壁材料热流密度设计基线（2026-10 月归档）', stableId: 'd'.repeat(64), occurrenceCount: 1,
    extra: { role: 'user', origin: 'memory-db' },
  },
];

const FILE_HITS = [
  {
    sid: MAIN_SID, ord: 102, kind: 'file', ts: NOW - 120000,
    snippet: '部署清单_20261202.md', stableId: 'e'.repeat(64), occurrenceCount: 1,
    extra: {
      id: 'e'.repeat(64), sessionId: MAIN_SID, msgOrd: 102, ts: NOW - 120000,
      type: 'file', source: 'agent', name: '部署清单_20261202.md', ext: 'md', size: 4096,
      ref: 'D:/docs/deploy.md', thumbRef: '',
    },
  },
  {
    sid: MAIN_SID, ord: 9, kind: 'file', ts: NOW - 32 * DAY,
    snippet: '历史架构设计稿_v1.pdf', stableId: 'f'.repeat(64), occurrenceCount: 1,
    extra: {
      id: 'f'.repeat(64), sessionId: MAIN_SID, msgOrd: 9, ts: NOW - 32 * DAY,
      type: 'file', source: 'agent', name: '历史架构设计稿_v1.pdf', ext: 'pdf', size: 245760,
      ref: 'D:/docs/legacy-arch-v1.pdf', thumbRef: '',
    },
  },
  {
    sid: BRIDGE_SID, ord: 202, kind: 'file', ts: NOW - 14 * DAY,
    snippet: '微信发送的会议纪要.docx', stableId: '1'.repeat(64), occurrenceCount: 1,
    extra: {
      id: '1'.repeat(64), sessionId: BRIDGE_SID, msgOrd: 202, ts: NOW - 14 * DAY,
      type: 'file', source: 'user', name: '微信发送的会议纪要.docx', ext: 'docx', size: 81920,
      ref: 'D:/docs/meeting-notes.docx', thumbRef: '',
    },
  },
];

async function setupPage(page, theme, mobile) {
  await page.setViewportSize(mobile ? { width: 390, height: 844 } : { width: 1280, height: 800 });
  await page.addInitScript((th) => {
    localStorage.setItem('stand_token', 'e2e-token');
    localStorage.setItem('stand_locale', 'zh-CN');
    localStorage.setItem('stand_theme', th);
    localStorage.setItem('nebflow_theme', th);
  }, theme);

  await page.route('**/*', (route) => {
    const url = new URL(route.request().url());
    let p = decodeURIComponent(url.pathname);
    if (p === '/') p = '/index.html';

    if (p === '/api/search/chat') {
      const kinds = (url.searchParams.get('kinds') || 'message').split(',');
      const sid = url.searchParams.get('sid') || '';
      const pool = kinds.includes('file') ? FILE_HITS : MESSAGE_HITS;
      const filtered = sid ? pool.filter(h => h.sid === sid) : pool;
      return route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({
          hits: filtered,
          total: filtered.length,
          degraded: false,
          indexGeneration: 'test-gen-1',
          generationChanged: false,
          nextCursor: null,
        }),
      });
    }
    if (p === '/api/sessions') {
      return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(SESSIONS) });
    }
    if (p.startsWith('/api/sessions/') && p.endsWith('/history')) {
      return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ sessionId: MAIN_SID, messages: [], total: 0 }) });
    }
    if (p.startsWith('/api/')) {
      return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
    }
    const file = normalize(join(WEB, p));
    if (!file.startsWith(WEB)) return route.fulfill({ status: 403, body: 'forbidden' });
    try {
      return route.fulfill({ status: 200, contentType: MIME[extname(file)] || 'application/octet-stream', body: readFileSync(file) });
    } catch {
      return route.fulfill({ status: 404, body: 'not found' });
    }
  });

  await page.routeWebSocket(/\/ws/, (ws) => {
    const sendConfig = () => ws.send(JSON.stringify({ type: 'configData', config: '{}', configured: true, onboarding: 'done' }));
    const sendSessions = () => ws.send(JSON.stringify({
      type: 'sessionList', sessions: SESSIONS.sessions, folders: [], activeId: MAIN_SID,
    }));
    ws.onMessage((raw) => {
      try {
        const parsed = JSON.parse(raw);
        if (parsed.type === 'getConfig') sendConfig();
        else if (parsed.type === 'getSessions' || parsed.type === 'listSessions') sendSessions();
      } catch {}
    });
    sendConfig();
    sendSessions();
  });

  await page.goto('http://localhost:1/');
  await page.waitForFunction(async (sid) => {
    const s = (await import('/js/state.js')).default;
    return s.activeSessionId === sid && s.ws && s.ws.readyState === 1;
  }, MAIN_SID, { timeout: 20000 });
  await page.evaluate((th) => {
    document.documentElement.setAttribute('data-theme', th);
    document.body.classList.toggle('dark', th === 'dark');
  }, theme);
  await page.waitForTimeout(300);
}

function assert(cond, msg) {
  if (!cond) throw new Error(`Assertion failed: ${msg}`);
}

const browser = await chromium.launch();
try {
  // 1. 桌面端 1280（浅色 & 深色）
  for (const theme of ['light', 'dark']) {
    const ctx = await browser.newContext({ colorScheme: theme });
    const page = await ctx.newPage();
    await setupPage(page, theme, false);

    await page.locator('#search-btn').click();
    await page.waitForFunction(() => document.getElementById('search-overlay')?.classList.contains('on'));
    await page.waitForFunction(() => document.querySelectorAll('#search-results .search-result').length >= 4, undefined, { timeout: 10000 });

    const defaultScope = await page.locator('#search-scope').evaluate(el => el.value);
    assert(defaultScope === 'all', `桌面默认范围应为 all，实际=${defaultScope}`);

    const textAll = await page.locator('#search-results').textContent();
    assert(textAll.includes('第一壁材料热流密度'), '全部标签应包含压缩前早期消息');
    assert(textAll.includes('微信桥接历史消息'), '全部标签应包含桥接会话消息');
    assert(textAll.includes('画布问答记录'), '全部标签应包含画布问答消息');

    await page.waitForTimeout(250);
    await page.screenshot({ path: join(SHOTS, `desktop1280_${theme}_all.png`) });

    // 切到「文件」标签
    await page.locator('#search-tab-files').click();
    await page.waitForFunction(() => document.querySelectorAll('#search-results .search-media-card').length >= 3, undefined, { timeout: 10000 });
    const textFiles = await page.locator('#search-results').textContent();
    assert(textFiles.includes('历史架构设计稿_v1.pdf'), '文件标签应包含压缩前历史文件卡片');
    assert(textFiles.includes('微信发送的会议纪要.docx'), '文件标签应包含跨会话文件卡片');

    await page.waitForTimeout(250);
    await page.screenshot({ path: join(SHOTS, `desktop1280_${theme}_files.png`) });

    // 定向突变负控：把范围改回 current，跨会话的微信文件卡片必须消失
    if (theme === 'light') {
      await page.locator('#search-tab-all').click();
      await page.waitForFunction(() => document.querySelectorAll('#search-results .search-result').length >= 4);
      await page.locator('#search-scope').evaluate(el => {
        el.value = 'current';
        el.dispatchEvent(new Event('change', { bubbles: true }));
      });
      await page.waitForFunction(() => !document.querySelector('#search-results').textContent.includes('微信桥接历史消息'), undefined, { timeout: 10000 });
      console.log('[neg-ctrl] scope=current 突变后跨会话消息不可见 => PASS');
    }
    await ctx.close();
  }

  // 2. 手机端 390（浅色全部 & 深色文件）
  for (const [theme, tab] of [['light', 'all'], ['dark', 'files']]) {
    const ctx = await browser.newContext({ colorScheme: theme, hasTouch: true, isMobile: true });
    const page = await ctx.newPage();
    await setupPage(page, theme, true);
    await page.evaluate(() => document.querySelector('[data-chrome="search"]')?.click());
    await page.waitForFunction(() => document.getElementById('search-overlay')?.classList.contains('on'));
    if (tab === 'files') {
      await page.locator('#search-tab-files').click();
      await page.waitForFunction(() => document.querySelectorAll('#search-results .search-media-card').length >= 1, undefined, { timeout: 10000 });
    } else {
      await page.waitForFunction(() => document.querySelectorAll('#search-results .search-result').length >= 1, undefined, { timeout: 10000 });
    }
    await page.waitForTimeout(250);
    await page.screenshot({ path: join(SHOTS, `mobile390_${theme}_${tab}.png`) });
    await ctx.close();
  }

  console.log('[playwright] ALL CHECKS PASSED');
} finally {
  await browser.close();
}
