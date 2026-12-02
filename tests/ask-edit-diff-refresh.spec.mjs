// ask-edit-diff-refresh.spec.mjs — Ask 会话改文件差异显示、画布文档自动刷新与代码块底色统一 E2E + 负控
//
// 三处回归修复与对应负控：
//   1. 差异显示（Ask 改绑定文件产出 askEditApplied → 亮起 .canvas-diff-entry + 后台审阅页签 + 点击进 Diff 视角）；
//      负控：若绕过 ask_edit（无 askEditApplied），.canvas-diff-entry 保持 gate-off 且无审阅页签。
//   2. 文档自动刷新（askEditApplied 到达时立即重读干净页签，不等 60s 迟滞；脏态绝不静默覆盖并出提示）；
//      负控：拆掉 askEditApplied 即时刷新（仅走 nf-file-external-change 60s 迟滞）时，1.5s 内干净页签仍停在旧文本。
//   3. 画布 Markdown 代码块底色与主会话统一（共用 --color-code-block-bg 令牌，明暗两档均与画布底有清晰对比）；
//      负控：回退到 --color-frame-input-bg 时，画布代码块背景与 body 底色撞色（#f5f6f8）。

import { test, expect } from '@playwright/test';
import { readFileSync } from 'node:fs';
import { createServer } from 'node:http';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { installTicketMock } from './nf-ticket-mock.mjs';

const HERE = dirname(fileURLToPath(import.meta.url));
const WEB_DIR = resolve(HERE, '../src/main/resources/web');
const PORT = Number(process.env.ASK_DIFF_PORT || 8247);
const BASE = `http://127.0.0.1:${PORT}`;

const MD_V1 = `# 接口设计说明

待修改段落：原始版本内容。

\`\`\`javascript
function greet(name) {
  return \`Hello, \${name}!\`;
}
\`\`\`

说明文字结束。
`;

const MD_V2 = `# 接口设计说明

已修改段落：Ask 会话更新后的最新内容。

\`\`\`javascript
function greet(name) {
  return \`Hello, \${name}!\`;
}
\`\`\`

说明文字结束。
`;

const MIME = {
  '.html': 'text/html; charset=utf-8', '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8', '.css': 'text/css; charset=utf-8',
  '.json': 'application/json', '.svg': 'image/svg+xml', '.png': 'image/png',
  '.woff2': 'font/woff2',
};

let server;
test.beforeAll(async () => {
  server = createServer((req, res) => {
    let p = decodeURIComponent(new URL(req.url, BASE).pathname);
    if (p === '/') p = '/index.html';
    const file = join(WEB_DIR, p);
    if (!file.startsWith(WEB_DIR)) { res.writeHead(403); res.end(); return; }
    try {
      const body = readFileSync(file);
      res.writeHead(200, { 'Content-Type': MIME[file.slice(file.lastIndexOf('.'))] || 'application/octet-stream' });
      res.end(body);
    } catch {
      if (!res.headersSent) { res.writeHead(404); res.end('not found'); }
    }
  });
  await new Promise((r) => server.listen(PORT, '127.0.0.1', r));
});
test.afterAll(async () => { await new Promise((r) => server.close(r)); });

async function bootPage(browser, { files = {}, colorScheme = 'light', chatMessages = [] } = {}) {
  const ctx = await browser.newContext({ viewport: { width: 1280, height: 800 }, colorScheme });
  await ctx.addInitScript(() => {
    localStorage.setItem('nebflow_token', 't'); localStorage.setItem('neblink_token', 't');
    localStorage.setItem('nebflow_locale', 'zh-CN'); localStorage.setItem('neblink_locale', 'zh-CN');
    localStorage.setItem('nebflow_canvas_tabs', JSON.stringify({ v: 2, tabs: [] }));
    localStorage.setItem('neblink_canvas_tabs', JSON.stringify({ v: 2, tabs: [] }));
  });
  const page = await ctx.newPage();
  const errors = [];
  page.on('pageerror', (e) => errors.push(String(e.message || e).slice(0, 300)));
  await page.route('**/api/**', (r) => r.fulfill({ json: {} }));
  await installTicketMock(page);
  const reads = [];
  let pushWs = null;
  await page.routeWebSocket(/\/ws/, (ws) => {
    pushWs = ws;
    ws.onMessage((raw) => {
      let m; try { m = JSON.parse(raw); } catch { return; }
      if (m.type === 'ping') { ws.send(JSON.stringify({ type: 'pong' })); return; }
      if (m.type === 'getHistory') {
        ws.send(JSON.stringify({ type: 'historyPage', historyPage: true, sessionId: m.sessionId, messages: chatMessages, hasMore: false, offset: 0, total: chatMessages.length }));
        return;
      }
      if (m.type === 'askOpen') {
        const sid = 'ask-test1234';
        ws.send(JSON.stringify({
          type: 'askState', requestId: m.requestId, sessionId: sid,
          file: m.file, fileName: 'notes.md', messages: [], review: null,
        }));
        return;
      }
      if (m.type === 'pop.readFile' && files[m.path] !== undefined) {
        reads.push({ t: Date.now(), path: m.path });
        const f = files[m.path];
        ws.send(JSON.stringify({
          type: 'fileContent', path: m.path, absPath: m.path,
          content: f.content, itemType: f.itemType || 'markdown',
          fileName: m.path.split('/').pop(), size: f.content.length, mtimeMs: f.mtimeMs || 1000,
        }));
      }
    });
    ws.send(JSON.stringify({ type: 'configData', configured: true, onboarding: 'done', models: [], defaults: {} }));
    ws.send(JSON.stringify({ type: 'sessionList', sessions: [{ id: 'sess-1', agentName: 'Nebula', title: 'T', updatedAt: Date.now() }], activeId: 'sess-1', folders: [] }));
  });
  await page.goto(BASE + '/index.html');
  await page.waitForSelector('#activity-bar', { timeout: 20000 });
  const pushFrame = (m) => pushWs && pushWs.send(JSON.stringify(m));
  return { ctx, page, errors, reads, pushFrame };
}

async function openMarkdownTab(page, absPath, content) {
  await page.evaluate(({ abs, txt }) => {
    window.dispatchEvent(new CustomEvent('workspace-open-item', {
      detail: { id: 'file:' + abs, itemType: 'markdown', title: 'notes.md', content: txt, absPath: abs, pinned: true, size: txt.length },
    }));
    document.querySelector('#canvas-panel')?.classList.add('open');
    document.body.classList.add('canvas-open');
  }, { abs: absPath, txt: content });
  await page.waitForSelector('.canvas-tab-pane.active .canvas-md-viewer pre', { state: 'visible', timeout: 10000 });
}

test('1. Ask 改文件显示差异（含负控：无 askEditApplied 时无 Diff）', async ({ browser }) => {
  const DOC = '/tmp/ask-diff-1/notes.md';
  const files = { [DOC]: { content: MD_V1, itemType: 'markdown', mtimeMs: 1000 } };
  const { ctx, page, pushFrame } = await bootPage(browser, { files });
  try {
    await openMarkdownTab(page, DOC, MD_V1);
    await page.locator('.ask-fab:not(.note-fab)').first().click();
    await page.waitForTimeout(300);

    // 负控：仅发 toolEnd(Edit) 不发 askEditApplied → 无差异入口、无审阅页签
    pushFrame({ type: 'toolEnd', sessionId: 'ask-test1234', callId: 'c1', name: 'Edit', content: 'ok', isError: false });
    await page.waitForTimeout(300);
    const negEntryOff = await page.locator('.canvas-diff-entry').evaluate((el) => el.classList.contains('gate-off'));
    expect(negEntryOff).toBe(true);
    expect(await page.locator('.canvas-tab-pane[data-tab-id^="askreview:"]').count()).toBe(0);

    // 正向：askEditApplied 到达 → Diff 入口亮起 + 后台审阅页签生成 + 点击进 Diff 视角呈现前后对照
    files[DOC] = { content: MD_V2, itemType: 'markdown', mtimeMs: 2000 };
    pushFrame({
      type: 'askEditApplied',
      sessionId: 'ask-test1234',
      path: DOC,
      fileName: 'notes.md',
      baseText: MD_V1,
      currentText: MD_V2,
      hunks: [{ id: 'h1', beforeStart: 3, beforeLines: ['待修改段落：原始版本内容。'], afterStart: 3, afterLines: ['已修改段落：Ask 会话更新后的最新内容。'] }],
    });

    await expect(page.locator('.canvas-diff-entry')).not.toHaveClass(/gate-off/, { timeout: 5000 });
    expect(await page.locator('.canvas-tab-pane[data-tab-id="askreview:ask-test1234"]').count()).toBe(1);

    await page.evaluate(() => document.querySelector('.canvas-diff-entry').click());
    await page.waitForSelector('.canvas-tab-pane[data-diff-mode="1"] .nf-dv-subbar', { state: 'attached', timeout: 10000 });
    const diffText = await page.locator('.canvas-tab-pane[data-diff-mode="1"]').innerText();
    expect(diffText).toContain('待修改段落：原始版本内容。');
    expect(diffText).toContain('已修改段落：Ask 会话更新后的最新内容。');
  } finally {
    await ctx.close();
  }
});

test('2. Ask 改完后画布文档立即自动更新，且脏态不被静默覆盖（含负控）', async ({ browser }) => {
  const DOC = '/tmp/ask-diff-2/notes.md';
  const files = { [DOC]: { content: MD_V1, itemType: 'markdown', mtimeMs: 1000 } };
  const { ctx, page, reads, pushFrame } = await bootPage(browser, { files });
  try {
    await openMarkdownTab(page, DOC, MD_V1);
    await page.locator('.ask-fab:not(.note-fab)').first().click();
    await page.waitForTimeout(300);

    // 负控：仅走 nf-cache-invalidate（60s 迟滞），1.2s 内干净页签不会立即刷新（停在旧内容）
    files[DOC] = { content: MD_V2, itemType: 'markdown', mtimeMs: 2000 };
    pushFrame({ type: 'nf-cache-invalidate', path: DOC });
    await page.waitForTimeout(1200);
    expect(reads.length).toBe(0);
    expect(await page.locator('.canvas-tab-pane.active .canvas-md-viewer').innerText()).toContain('待修改段落：原始版本内容。');

    // 正向：askEditApplied 到达 → 立即重读刷新（< 2s），文档变为最新内容
    pushFrame({
      type: 'askEditApplied',
      sessionId: 'ask-test1234',
      path: DOC,
      fileName: 'notes.md',
      baseText: MD_V1,
      currentText: MD_V2,
      hunks: [{ id: 'h1', beforeStart: 3, beforeLines: ['待修改段落：原始版本内容。'], afterStart: 3, afterLines: ['已修改段落：Ask 会话更新后的最新内容。'] }],
    });
    await expect(page.locator('.canvas-tab-pane.active .canvas-md-viewer')).toContainText('已修改段落：Ask 会话更新后的最新内容。', { timeout: 5000 });
    expect(reads.length).toBeGreaterThanOrEqual(1);

    // 脏态保护：标脏后再次收到 askEditApplied，绝不覆盖本地编辑且挂出更新提示
    await page.evaluate(() => {
      const pane = document.querySelector('.canvas-tab-pane.active');
      if (pane) pane._dirty = true;
    });
    const readsBeforeDirty = reads.length;
    const MD_V3 = MD_V2.replace('说明文字结束。', '第三次磁盘修改。');
    files[DOC] = { content: MD_V3, itemType: 'markdown', mtimeMs: 3000 };
    pushFrame({
      type: 'askEditApplied',
      sessionId: 'ask-test1234',
      path: DOC,
      fileName: 'notes.md',
      baseText: MD_V1,
      currentText: MD_V3,
      hunks: [{ id: 'h2', beforeStart: 10, beforeLines: ['说明文字结束。'], afterStart: 10, afterLines: ['第三次磁盘修改。'] }],
    });
    await expect(page.locator('.canvas-update-hint')).toBeVisible({ timeout: 5000 });
    expect(reads.length).toBe(readsBeforeDirty);
    expect(await page.locator('.canvas-tab-pane.active .canvas-md-viewer').innerText()).not.toContain('第三次磁盘修改。');
  } finally {
    await ctx.close();
  }
});

test('3. 画布 Markdown 代码块与主会话共用同一底色变量（含负控）', async ({ browser }) => {
  const DOC = '/tmp/ask-diff-3/notes.md';
  const files = { [DOC]: { content: MD_V1, itemType: 'markdown', mtimeMs: 1000 } };
  for (const colorScheme of ['light', 'dark']) {
    const { ctx, page } = await bootPage(browser, { files, colorScheme });
    try {
      await openMarkdownTab(page, DOC, MD_V1);
      await page.evaluate(() => {
        const host = document.querySelector('#chat') || document.querySelector('#chat-area') || document.body;
        const b = document.createElement('div');
        b.className = 'bubble ai';
        b.innerHTML = '<div class="code-block-wrap"><pre><code>console.log(1);</code></pre></div>';
        host.appendChild(b);
      });
      await page.waitForSelector('.bubble.ai pre', { state: 'visible', timeout: 8000 });

      const readStyles = () => page.evaluate(() => {
        const canvasPre = document.querySelector('.canvas-tab-pane.active .canvas-md-viewer pre');
        const chatPre = document.querySelector('.bubble.ai pre');
        const token = getComputedStyle(document.documentElement).getPropertyValue('--color-code-block-bg').trim();
        const bodyBg = getComputedStyle(document.body).backgroundColor;
        return {
          token,
          bodyBg,
          canvasBg: canvasPre ? getComputedStyle(canvasPre).backgroundColor : null,
          chatBg: chatPre ? getComputedStyle(chatPre).backgroundColor : null,
        };
      });

      const styles = await readStyles();
      expect(styles.token).not.toBe('');
      expect(styles.canvasBg).toBe(styles.chatBg);
      expect(styles.canvasBg).not.toBe(styles.bodyBg);

      // 负控：若把 .canvas-md-viewer pre 的底色拆回旧的 --color-frame-input-bg，亮档下会与 bodyBg (#f5f6f8) 撞色
      if (colorScheme === 'light') {
        const reverted = await page.evaluate(() => {
          const pre = document.querySelector('.canvas-tab-pane.active .canvas-md-viewer pre');
          pre.style.background = 'var(--color-frame-input-bg)';
          return {
            revertedBg: getComputedStyle(pre).backgroundColor,
            bodyBg: getComputedStyle(document.body).backgroundColor,
          };
        });
        expect(reverted.revertedBg).toBe(reverted.bodyBg);
      }
    } finally {
      await ctx.close();
    }
  }
});
