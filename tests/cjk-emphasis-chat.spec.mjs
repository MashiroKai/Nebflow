import { chromium } from 'playwright';
import { readFileSync } from 'node:fs';
import { createServer } from 'node:http';
import { dirname, join, resolve, extname } from 'node:path';
import { fileURLToPath } from 'node:url';
import assert from 'node:assert/strict';
import { installTicketMock } from './nf-ticket-mock.mjs';

const HERE = dirname(fileURLToPath(import.meta.url));
const ROOT = resolve(HERE, '..');
const WEB_DIR = resolve(process.env.WEB_ROOT || join(ROOT, 'src/main/resources/web'));
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.md': 'text/markdown; charset=utf-8',
};

const webServer = createServer((req, res) => {
  const u = new URL(req.url, 'http://127.0.0.1');
  let p = decodeURIComponent(u.pathname);
  if (p === '/') p = '/index.html';
  const file = join(WEB_DIR, p);
  if (!file.startsWith(WEB_DIR)) { res.writeHead(403); res.end(); return; }
  try {
    const body = readFileSync(file);
    res.writeHead(200, { 'Content-Type': MIME[extname(file)] || 'application/octet-stream' });
    res.end(body);
  } catch {
    if (p === '/favicon.ico') { res.writeHead(204); res.end(); return; }
    res.writeHead(404);
    res.end('not found');
  }
});
await new Promise((r) => webServer.listen(0, '127.0.0.1', r));
const { port } = webServer.address();
const BASE = `http://127.0.0.1:${port}`;

const TEST_MSG = [
  '**「假装这是一本会动的印刷漫画」**。',
  '',
  '这是**「假装这是一本会动的印刷漫画」**。',
  '',
  '混合：**『书名』**、**“引语”**的、**（括号）**：、**【标签】**、**《作品》**。',
  '',
  '行内代码 `**「假装」**。` 与链接 https://example.com/a*b*c 以及公式 $a * b$。',
  '',
  '```js',
  'const s = "**「假装这是一本会动的印刷漫画」**。";',
  '```',
].join('\n');

let browser;
try {
  browser = await chromium.launch({ headless: true });
  const ctx = await browser.newContext({
    viewport: { width: 1280, height: 800 },
    deviceScaleFactor: 1,
    colorScheme: 'light',
  });
  await ctx.addInitScript(() => {
    localStorage.setItem('nebflow_token', 't');
    localStorage.setItem('neblink_token', 't');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('neblink_locale', 'zh-CN');
    localStorage.setItem('nebflow_theme', 'light');
    localStorage.setItem('neblink_theme', 'light');
  });
  const page = await ctx.newPage();
  page.setDefaultTimeout(30000);
  const pageErrors = [];
  const consoleErrors = [];
  page.on('pageerror', (e) => pageErrors.push(String(e.message || e).slice(0, 300)));
  page.on('console', (m) => { if (m.type() === 'error') consoleErrors.push(String(m.text()).slice(0, 300)); });

  await page.route('**/api/**', (r) => r.fulfill({ json: {} }));
  await page.route('**/agents/**', (r) => r.fulfill({ json: {} }));
  await installTicketMock(page);
  await page.routeWebSocket(/\/ws/, (ws) => {
    ws.onMessage((raw) => {
      let m;
      try { m = JSON.parse(raw); } catch { return; }
      if (m.type === 'getHistory') {
        return ws.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0 }));
      }
    });
    ws.send(JSON.stringify({ type: 'configData', configured: true, onboarding: 'done', models: [], defaults: {} }));
    ws.send(JSON.stringify({
      type: 'sessionList',
      sessions: [{ id: 'sess-cjk', agentName: 'Spider', title: 'Spider', sessionKind: 'bot', updatedAt: Date.now() }],
      activeId: 'sess-cjk',
      folders: [],
    }));
  });

  await page.goto(BASE + '/index.html');
  await page.waitForSelector('#activity-bar', { timeout: 20000, state: 'attached' });
  await page.evaluate(() => {
    document.querySelectorAll('.onboarding-overlay').forEach((o) => o.remove());
    document.documentElement.classList.remove('ui-init');
    document.documentElement.setAttribute('data-theme', 'light');
    const main = document.getElementById('main');
    if (main) main.dataset.sessionKind = 'bot';
  });
  await sleep(400);

  // 1) Live streaming into chat message bubble
  await page.evaluate(async (msg) => {
    const { appendAiText, finishAi } = await import('/js/chat.js');
    const chat = document.getElementById('chat');
    chat.innerHTML = '';
    const mid = Math.floor(msg.length / 2);
    appendAiText(msg.slice(0, mid), { isRoot: false });
    appendAiText(msg.slice(mid), { isRoot: false });
    finishAi(900, 'gemini-4-neon');
  }, TEST_MSG);
  await sleep(800);

  const liveResult = await page.evaluate(() => {
    const bubble = document.getElementById('chat').querySelector('.row.ai .bubble.ai:not(.nf-main-filtered)');
    if (!bubble) return null;
    const clone = bubble.cloneNode(true);
    // Strip code blocks, inline code, links, and math before checking for raw ** in prose
    clone.querySelectorAll('pre, code, a, .nf-math, .katex').forEach((el) => el.remove());
    return {
      html: bubble.innerHTML,
      strongs: Array.from(bubble.querySelectorAll('strong')).map((el) => el.textContent),
      codes: Array.from(bubble.querySelectorAll('code')).map((el) => el.textContent),
      links: Array.from(bubble.querySelectorAll('a')).map((el) => el.getAttribute('href')),
      proseText: clone.textContent || '',
    };
  });

  assert.ok(liveResult, 'live chat bubble rendered');
  assert.ok(liveResult.html.includes('<strong>「假装这是一本会动的印刷漫画」</strong>。'), 'user quote rendered as <strong>...</strong>。');
  assert.ok(liveResult.html.includes('这是<strong>「假装这是一本会动的印刷漫画」</strong>。'), 'CJK-preceded user quote rendered as <strong>...</strong>。');
  for (const expected of ['「假装这是一本会动的印刷漫画」', '『书名』', '“引语”', '（括号）', '【标签】', '《作品》']) {
    assert.ok(liveResult.strongs.includes(expected), `missing <strong>${expected}</strong>`);
  }
  assert.ok(!liveResult.proseText.includes('**'), `raw ** leaked in prose: ${liveResult.proseText}`);
  assert.ok(liveResult.codes.some((c) => c.includes('**「假装」**。')), 'inline code preserved raw **');
  assert.ok(liveResult.codes.some((c) => c.includes('const s = "**「假装这是一本会动的印刷漫画」**。";')), 'fenced code block preserved raw **');
  assert.ok(liveResult.links.includes('https://example.com/a*b*c'), 'URL with * preserved');

  // 2) History replay parity
  await page.evaluate(async (msg) => {
    const { restoreFromBackendHistory } = await import('/js/persistence.js');
    restoreFromBackendHistory([
      { type: 'ai', text: msg, terminal: true, durationMs: 900, model: 'gemini-4-neon', isRoot: false, timestamp: Date.now() - 1000 },
    ]);
  }, TEST_MSG);
  await sleep(600);

  const replayResult = await page.evaluate(() => {
    const bubble = document.getElementById('chat').querySelector('.row.ai .bubble.ai:not(.nf-main-filtered)');
    if (!bubble) return null;
    const clone = bubble.cloneNode(true);
    clone.querySelectorAll('pre, code, a, .nf-math, .katex').forEach((el) => el.remove());
    return {
      html: bubble.innerHTML,
      proseText: clone.textContent || '',
    };
  });
  assert.ok(replayResult, 'history replay bubble rendered');
  assert.ok(replayResult.html.includes('<strong>「假装这是一本会动的印刷漫画」</strong>。'), 'replay rendered <strong>...</strong>。');
  assert.ok(!replayResult.proseText.includes('**'), 'replay has zero raw ** in prose');

  assert.deepEqual(pageErrors, [], `unexpected page errors: ${pageErrors.join('; ')}`);
  const nonBenignConsole = consoleErrors.filter((e) => !e.includes('status of 404'));
  assert.deepEqual(nonBenignConsole, [], `unexpected console errors: ${nonBenignConsole.join('; ')}`);
  console.log('PASS  cjk-emphasis-chat.spec.mjs');
} finally {
  if (browser) await browser.close();
  webServer.close();
}
