import { chromium } from 'playwright';
import { mkdirSync, readFileSync } from 'node:fs';
import { createServer } from 'node:http';
import { dirname, join, resolve, extname } from 'node:path';
import { fileURLToPath } from 'node:url';
import assert from 'node:assert/strict';
import { installTicketMock } from './nf-ticket-mock.mjs';

const HERE = dirname(fileURLToPath(import.meta.url));
const ROOT = resolve(HERE, '..');
const WEB_DIR = resolve(process.env.WEB_ROOT || join(ROOT, 'src/main/resources/web'));
const PORT = Number(process.env.PORT || 8197);
const BASE = `http://127.0.0.1:${PORT}`;
const SHOT_PATH = process.env.SHOT_PATH || join(ROOT, '..', '..', 'tmp', 'fix-chat-md-partial-render-20261208', 'evidence', 'mobile-light-md-fixed.png');
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

const SCREENSHOT_MSG = [
  '<report>',
  '**大文件多附件传输修复与提速已完成**（`8c9216fe4`，Scala 26/26 + 10 文件 26.1MB 压测 930ms / 28 MB/s，10/10 SHA-256 零丢失）：',
  '',
  '- **根因**：旧版 ≥5MB 文件直接置空导致缺来源、JSON 帧分片与公式 $O(n)$ 渲染均已对齐，详见 {{delegate:del-002|压测报告}}。',
  '</report>',
].join('\n');

const INTRO_MSG = [
  '收到，已带着实拍图派 {{delegate:del-001|文档公式渲染修复}} 彻查 Canvas / 文档预览里 LaTeX 公式红字裸露的根因并修复回归。',
  '',
  '修完连同还在收尾的「大文件多附件传输修提速」一并合入 `feat/base` ，打包热切新版本。',
].join('\n');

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
  const u = new URL(req.url, BASE);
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
await new Promise((r) => webServer.listen(PORT, '127.0.0.1', r));

let browser;
try {
  browser = await chromium.launch({ headless: true });
  const ctx = await browser.newContext({
    viewport: { width: 390, height: 844 },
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
      sessions: [{ id: 'sess-spider', agentName: 'Spider', title: 'Spider', sessionKind: 'bot', updatedAt: Date.now() }],
      activeId: 'sess-spider',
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
  await sleep(500);

  // 1) Pipeline unit assertions
  const pipeline = await page.evaluate(async (msg) => {
    const { renderMarkdownWithMath } = await import('/js/utils.js');
    const wrap = (html) => {
      const d = document.createElement('div');
      d.innerHTML = html;
      return {
        html,
        text: d.textContent || '',
        strongs: Array.from(d.querySelectorAll('strong')).map((el) => el.textContent),
        codes: Array.from(d.querySelectorAll('code')).map((el) => el.textContent),
        lis: d.querySelectorAll('li').length,
        hasDelegate: !!d.querySelector('.delegate-ref-chip'),
        hasMath: !!d.querySelector('.katex, .nf-math'),
        hasScript: !!d.querySelector('script'),
        hasImgOnerror: !!d.querySelector('img[onerror]'),
        hasJsHref: Array.from(d.querySelectorAll('a')).some((a) => (a.getAttribute('href') || '').startsWith('javascript:')),
      };
    };

    const nonRoot = wrap(renderMarkdownWithMath(msg, true, { cache: false }));
    const rootOpt = wrap(renderMarkdownWithMath(msg, true, { cache: false, report: true }));
    const unclosed = wrap(renderMarkdownWithMath('<report>\n**流式未闭合加粗**（`deadbeef`）：\n\n- **列表**：正常', true, { cache: false }));
    const customTag = wrap(renderMarkdownWithMath('<output>\n**自定义标签加粗**（`cafebabe`）：\n\n- **列表**：正常\n</output>', true, { cache: false }));
    const fencedReport = wrap(renderMarkdownWithMath('```xml\n<report>\n**code**\n</report>\n```', true, { cache: false }));
    const cjkPunct = wrap(renderMarkdownWithMath('**「加粗」**（测试）\n\n：**次段**（`ok`）\n\n**尾段：**测试', true, { cache: false }));
    const unresolvedChip = wrap(renderMarkdownWithMath('[引用未能解析：{{msg:abcd1234-000001|短名}}] 原因：格式残缺\n\n**加粗** `code`', true, { cache: false }));
    const xss = wrap(renderMarkdownWithMath('**安全** <script>alert(1)</script><img src=x onerror="alert(1)"><a href="javascript:alert(1)">x</a>', true, { cache: false }));

    return { nonRoot, rootOpt, unclosed, customTag, fencedReport, cjkPunct, unresolvedChip, xss };
  }, SCREENSHOT_MSG);

  for (const [label, r] of [['nonRoot', pipeline.nonRoot], ['rootOpt', pipeline.rootOpt]]) {
    assert.ok(r.strongs.includes('大文件多附件传输修复与提速已完成'), `${label}: first paragraph bold rendered`);
    assert.ok(r.strongs.includes('根因'), `${label}: list item bold rendered`);
    assert.ok(r.codes.includes('8c9216fe4'), `${label}: inline code rendered`);
    assert.equal(r.lis, 1, `${label}: list rendered`);
    assert.ok(r.hasDelegate, `${label}: delegate chip rendered`);
    assert.ok(r.hasMath, `${label}: math rendered`);
    assert.ok(!r.text.includes('**'), `${label}: no raw ** in text`);
    assert.ok(!r.text.includes('`'), `${label}: no raw backtick in text`);
    assert.ok(!r.text.includes('<report>'), `${label}: no raw <report> in text`);
  }
  assert.ok(pipeline.unclosed.strongs.includes('流式未闭合加粗'), 'unclosed <report> does not swallow first paragraph');
  assert.ok(pipeline.unclosed.codes.includes('deadbeef'), 'unclosed <report> keeps inline code');
  assert.ok(pipeline.customTag.strongs.includes('自定义标签加粗'), 'unknown standalone tag does not swallow first paragraph');
  assert.ok(pipeline.customTag.codes.includes('cafebabe'), 'unknown standalone tag keeps inline code');
  assert.ok(pipeline.fencedReport.codes.some((c) => c.includes('<report>')), 'fenced <report> preserved inside code block');
  assert.deepEqual(pipeline.cjkPunct.strongs, ['「加粗」', '次段', '尾段：'], 'CJK punctuation adjacent to ** rendered');
  assert.ok(pipeline.unresolvedChip.strongs.includes('加粗') && pipeline.unresolvedChip.codes.includes('code'), 'unresolved msg chip + md rendered');
  assert.ok(!pipeline.xss.hasScript && !pipeline.xss.hasImgOnerror && !pipeline.xss.hasJsHref, 'XSS sanitization intact');
  console.log('PASS  pipeline unit assertions');

  // 2) Live streaming (appendAiText + finishAi) vs History replay (restoreFromBackendHistory)
  await page.evaluate(async (msg) => {
    const { appendAiText, finishAi } = await import('/js/chat.js');
    const chat = document.getElementById('chat');
    chat.innerHTML = '';
    const mid = Math.floor(msg.length / 2);
    appendAiText(msg.slice(0, mid), { isRoot: false });
    appendAiText(msg.slice(mid), { isRoot: false });
    finishAi(1200, 'gemini-4-neon');
  }, SCREENSHOT_MSG);
  await sleep(1200);
  const liveHtml = await page.evaluate(() => {
    const b = document.getElementById('chat').querySelector('.row.ai .bubble.ai:not(.nf-main-filtered)');
    if (!b) return '';
    const clone = b.cloneNode(true);
    clone.querySelectorAll('.nf-math, .katex').forEach((m) => { const s = document.createElement('span'); s.className = 'katex-ok'; m.replaceWith(s); });
    return clone.innerHTML;
  });

  await page.evaluate(async ({ intro, msg }) => {
    const { restoreFromBackendHistory } = await import('/js/persistence.js');
    restoreFromBackendHistory([
      { type: 'ai', text: intro, terminal: true, durationMs: 800, model: 'gemini-4-neon', isRoot: false, timestamp: Date.now() - 60000 },
      { type: 'ai', text: msg, terminal: true, durationMs: 1200, model: 'gemini-4-neon', isRoot: false, timestamp: Date.now() - 1000 },
    ], { scrollToBottom: true });
  }, { intro: INTRO_MSG, msg: SCREENSHOT_MSG });
  await sleep(1200);

  const historyCheck = await page.evaluate(() => {
    const chat = document.getElementById('chat');
    const bubbles = Array.from(chat.querySelectorAll('.row.ai .bubble.ai:not(.nf-main-filtered)'));
    const target = bubbles[bubbles.length - 1];
    if (!target) return { found: false };
    const text = target.textContent || '';
    const strongs = Array.from(target.querySelectorAll('strong')).map((el) => el.textContent);
    const codes = Array.from(target.querySelectorAll('code')).map((el) => el.textContent);
    const clone = target.cloneNode(true);
    clone.querySelectorAll('.nf-math, .katex').forEach((m) => { const s = document.createElement('span'); s.className = 'katex-ok'; m.replaceWith(s); });
    return {
      found: true,
      count: bubbles.length,
      html: clone.innerHTML,
      strongs,
      codes,
      lis: target.querySelectorAll('li').length,
      hasDelegate: !!target.querySelector('.delegate-ref-chip'),
      hasMath: !!target.querySelector('.katex, .nf-math'),
      hasRawStars: text.includes('**'),
      hasRawTicks: text.includes('`'),
      hasRawReport: text.includes('<report>'),
    };
  });

  assert.equal(historyCheck.found, true, 'history bubble rendered');
  assert.equal(historyCheck.html, liveHtml, 'live finishAi and history replay render identical HTML');
  assert.ok(historyCheck.strongs.includes('大文件多附件传输修复与提速已完成'), 'page strong rendered');
  assert.ok(historyCheck.codes.includes('8c9216fe4'), 'page inline code rendered');
  assert.equal(historyCheck.lis, 1, 'page list rendered');
  assert.equal(historyCheck.hasDelegate, true, 'page delegate chip rendered');
  assert.equal(historyCheck.hasMath, true, 'page math rendered');
  assert.equal(historyCheck.hasRawStars, false, 'zero raw ** on page');
  assert.equal(historyCheck.hasRawTicks, false, 'zero raw backtick on page');
  assert.equal(historyCheck.hasRawReport, false, 'zero raw <report> on page');
  console.log('PASS  live finishAi == history replay & DOM assertions');

  await page.evaluate(async () => {
    const nav = await import('/js/mobile/navController.js').catch(() => null);
    if (nav && typeof nav.focusMobileChatDock === 'function') nav.focusMobileChatDock();
    else if (nav && typeof nav.dockTo === 'function') nav.dockTo('chat');
    const chat = document.getElementById('chat');
    if (chat) chat.scrollTop = chat.scrollHeight;
  });
  await sleep(300);

  mkdirSync(dirname(SHOT_PATH), { recursive: true });
  await page.screenshot({ path: SHOT_PATH, fullPage: false });
  console.log('PASS  screenshot saved:', SHOT_PATH);

  assert.deepEqual(pageErrors, [], `pageErrors: ${pageErrors.join('; ')}`);
  const nonBenignConsole = consoleErrors.filter((e) => !e.includes('status of 404'));
  assert.deepEqual(nonBenignConsole, [], `consoleErrors: ${nonBenignConsole.join('; ')}`);
  console.log('PASS  zero console/page errors');
} finally {
  if (browser) await browser.close();
  webServer.close();
}
