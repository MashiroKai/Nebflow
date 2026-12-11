import { test, expect } from '@playwright/test';
import http from 'node:http';
import fs from 'node:fs';
import path from 'node:path';
import { installTicketMock } from './nf-ticket-mock.mjs';

const WEB_ROOT = path.resolve(import.meta.dirname, '../src/main/resources/web');
const EVIDENCE_DIR = path.resolve(
  import.meta.dirname.includes(`${path.sep}.stand${path.sep}worktrees${path.sep}`)
    ? path.resolve(import.meta.dirname, '../../../tmp/task-4494-9fe937f7/evidence')
    : path.resolve(import.meta.dirname, '../.stand/tmp/task-4494-9fe937f7/evidence')
);

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'application/javascript; charset=utf-8',
  '.mjs': 'application/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.woff2': 'font/woff2',
  '.woff': 'font/woff',
  '.ttf': 'font/ttf',
};

function startWebServer() {
  const server = http.createServer((req, res) => {
    const urlPath = (req.url || '/').split('?')[0];
    const rel = urlPath === '/' ? 'index.html' : urlPath.replace(/^\/+/, '');
    const safeRel = path.normalize(rel).replace(/^(\.\.[/\\])+/, '');
    const filePath = path.resolve(WEB_ROOT, safeRel);
    if (!filePath.startsWith(WEB_ROOT)) {
      res.writeHead(403);
      res.end('Forbidden');
      return;
    }
    fs.readFile(filePath, (err, buf) => {
      if (err) {
        res.writeHead(404);
        res.end('Not found');
        return;
      }
      const ext = path.extname(filePath).toLowerCase();
      res.writeHead(200, { 'Content-Type': MIME[ext] || 'application/octet-stream' });
      res.end(buf);
    });
  });
  return new Promise((resolve) => {
    server.listen(0, '127.0.0.1', () => {
      const addr = server.address();
      resolve({ server, baseUrl: `http://127.0.0.1:${addr.port}` });
    });
  });
}

async function setupRealConsole(page, { theme = 'light', mobile = false, onTermCreate, onExplain } = {}) {
  const createdTerms = [];
  const wsSent = [];

  await page.addInitScript(({ theme }) => {
    localStorage.setItem('nebflow_token', 'test-token');
    localStorage.setItem('neblink_token', 'test-token');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('neblink_locale', 'zh-CN');
    localStorage.setItem('nebflow_theme', theme);
    localStorage.setItem('neblink_theme', theme);
  }, { theme });

  await installTicketMock(page);

  await page.route('**/api/**', async (route) => {
    const req = route.request();
    const url = new URL(req.url());
    const p = url.pathname;

    if (p === '/api/projects') {
      return route.fulfill({
        json: {
          projects: [
            { name: 'stand', workspace: 'D:\\stand\\stand', local: true },
          ],
        },
      });
    }

    if (p === '/api/wiki/graph') {
      return route.fulfill({
        json: {
          projects: [
            { name: 'stand', vault: 'D:/stand-data/projects/stand/.stand/docs' },
          ],
          nodes: [
            {
              id: 'stand:GLOSSARY.md',
              rel: 'GLOSSARY.md',
              title: 'Glossary',
              device: 'self',
              project: 'stand',
              terms: [],
            },
          ],
          edges: [],
        },
      });
    }

    if (p === '/api/wiki/terms' && req.method() === 'POST') {
      const body = req.postDataJSON();
      createdTerms.push(body);
      if (onTermCreate) onTermCreate(body);
      const slug = String(body.term || '').toLowerCase().replace(/[^a-z0-9\u4e00-\u9fa5]+/g, '-');
      return route.fulfill({
        json: {
          created: true,
          existed: false,
          term: {
            name: body.term,
            definition: body.definition,
            slug,
            rel: 'GLOSSARY.md',
            anchor: `#^term-${slug}`,
          },
        },
      });
    }

    if (p === '/api/wiki/doc') {
      return route.fulfill({
        json: {
          available: true,
          title: 'design-spec.md',
          summary: 'Stand Canvas 划词解释与自动建词规格文档',
          type: 'spec',
          status: 'active',
        },
      });
    }

    return route.fulfill({ json: {} });
  });

  await page.route('**/agents/**', (route) => route.fulfill({ json: {} }));

  let wsConn = null;
  await page.routeWebSocket(/\/ws/, (ws) => {
    wsConn = ws;
    ws.onMessage((raw) => {
      let msg;
      try { msg = JSON.parse(raw); } catch { return; }
      wsSent.push(msg);

      if (msg.type === 'getHistory') {
        ws.send(JSON.stringify({
          type: 'historyPage',
          sessionId: msg.sessionId,
          messages: [],
          hasMore: false,
          offset: 0,
        }));
        return;
      }

      if (msg.type === 'selectionExplain') {
        if (onExplain) onExplain(msg, ws);
        setTimeout(() => {
          ws.send(JSON.stringify({
            type: 'selectionExplain',
            requestId: msg.requestId,
            text: 'Context Budget 指单次模型调用中分配给系统提示、历史消息与工具上下文的最大令牌预算。用于防止上下文溢出并保持响应质量。',
          }));
        }, 40);
      }
    });

    ws.send(JSON.stringify({
      type: 'configData',
      configured: true,
      onboarding: 'done',
      models: [],
      defaults: {},
    }));
    ws.send(JSON.stringify({
      type: 'sessionList',
      sessions: [
        { id: 'sess-main', agentName: 'Stand', title: 'Canvas 排查会话', updatedAt: Date.now() },
      ],
      activeId: 'sess-main',
      folders: [],
    }));
  });

  return {
    createdTerms,
    wsSent,
    getWs: () => wsConn,
    mobile,
  };
}

test.describe('Real-app Canvas selection ask & auto glossary term', () => {
  let server;
  let baseUrl;

  test.beforeAll(async () => {
    fs.mkdirSync(EVIDENCE_DIR, { recursive: true });
    const started = await startWebServer();
    server = started.server;
    baseUrl = started.baseUrl;
  });

  test.afterAll(async () => {
    if (server) {
      server.closeAllConnections?.();
      await new Promise((r) => server.close(r));
    }
  });

  test('Desktop light (real index.html): multi-tab Canvas Markdown selection, explain lightbulb, auto term creation & highlight', async ({ browser }) => {
    const context = await browser.newContext({ viewport: { width: 1440, height: 900 }, colorScheme: 'light' });
    const page = await context.newPage();
    const { createdTerms, wsSent } = await setupRealConsole(page, { theme: 'light' });

    await page.goto(`${baseUrl}/index.html`, { waitUntil: 'domcontentloaded' });
    await page.waitForSelector('#activity-bar', { timeout: 15000 });

    // Open TWO real Canvas tabs: tab 1 first, then tab 2 (active) — reproduces the real-DOM multi-tab bug!
    await page.evaluate(() => {
      window.dispatchEvent(new CustomEvent('workspace-open-item', {
        detail: {
          id: 'file:D:\\stand\\stand\\notes.md',
          itemType: 'markdown',
          title: 'notes.md',
          absPath: 'D:\\stand\\stand\\notes.md',
          project: 'stand',
          content: '# Notes\n\nFirst tab background content.\n',
        },
      }));
      window.dispatchEvent(new CustomEvent('workspace-open-item', {
        detail: {
          id: 'file:D:\\stand\\stand\\design-spec.md',
          itemType: 'markdown',
          title: 'design-spec.md',
          absPath: 'D:\\stand\\stand\\design-spec.md',
          project: 'stand',
          content: [
            '# 架构设计说明',
            '',
            '在多智能体调度中，Context Budget 决定了单轮上下文窗口的分配上限。',
            '',
            '合理的预算管理能够显著降低长对话的截断风险与延迟。',
          ].join('\n'),
        },
      }));
    });

    await page.waitForSelector('.canvas-tab-pane.active .canvas-md-viewer p');
    await page.waitForTimeout(400);

    // Real mouse drag across "Context Budget" in the ACTIVE (2nd) tab
    const box = await page.evaluate(() => {
      const p = document.querySelector('.canvas-tab-pane.active .canvas-md-viewer p');
      const walker = document.createTreeWalker(p, NodeFilter.SHOW_TEXT);
      let node;
      while ((node = walker.nextNode())) {
        const idx = node.nodeValue.indexOf('Context Budget');
        if (idx >= 0) {
          const r = document.createRange();
          r.setStart(node, idx);
          r.setEnd(node, idx + 'Context Budget'.length);
          const rect = r.getBoundingClientRect();
          return { x1: rect.left + 2, y1: rect.top + rect.height / 2, x2: rect.right - 2, y2: rect.top + rect.height / 2, rect };
        }
      }
      return null;
    });
    expect(box).not.toBeNull();

    await page.mouse.move(box.x1, box.y1);
    await page.mouse.down();
    await page.mouse.move(box.x2, box.y2, { steps: 6 });
    await page.mouse.up();

    const askBtn = page.locator('.canvas-selection-ask-btn');
    await expect(askBtn).toBeVisible();
    await expect(askBtn).toHaveAttribute('data-ask-icon', 'explain');

    // Verify button is positioned below the real .canvas-header and close to selection
    const btnMetrics = await page.evaluate(() => {
      const btn = document.querySelector('.canvas-selection-ask-btn');
      const header = document.querySelector('.canvas-header');
      const br = btn.getBoundingClientRect();
      const hr = header ? header.getBoundingClientRect() : null;
      const cs = getComputedStyle(btn);
      return {
        br: { left: br.left, top: br.top, width: br.width, height: br.height },
        headerBottom: hr ? hr.bottom : 0,
        opacity: cs.opacity,
        zIndex: cs.zIndex,
      };
    });
    expect(btnMetrics.opacity).toBe('1');
    expect(btnMetrics.zIndex).toBe('900');
    expect(btnMetrics.br.width).toBeGreaterThanOrEqual(36);
    expect(btnMetrics.br.top).toBeGreaterThanOrEqual(btnMetrics.headerBottom);

    // Click explain lightbulb
    await askBtn.click();

    const card = page.locator('.document-term-card');
    await expect(card).toBeVisible();
    await expect(card.locator('.document-term-badge')).toHaveText('已收录词条');
    await expect(card.locator('.document-term-summary')).toContainText('Context Budget 指单次模型调用中');

    // Verify WS selectionExplain sent & POST /api/wiki/terms called
    const explainMsg = wsSent.find((m) => m.type === 'selectionExplain' && String(m.requestId).startsWith('csx'));
    expect(explainMsg).toBeTruthy();
    expect(explainMsg.question).toContain('<selection>');
    expect(explainMsg.question).toContain('Context Budget');
    expect(createdTerms.length).toBe(1);
    expect(createdTerms[0]).toMatchObject({
      project: 'stand',
      term: 'Context Budget',
    });

    // Verify immediate .nf-term green highlight in active Markdown doc
    const termLink = page.locator('.canvas-tab-pane.active .canvas-md-viewer a.nf-term', { hasText: 'Context Budget' });
    await expect(termLink).toBeVisible();

    // Screenshot desktop light (showing real 3-column console + explain card + term highlight)
    await page.screenshot({ path: path.join(EVIDENCE_DIR, 'desktop-light-canvas-selection-ask.png') });

    // Also test multi-paragraph drag selection shows explain lightbulb
    const multiBox = await page.evaluate(() => {
      const ps = document.querySelectorAll('.canvas-tab-pane.active .canvas-md-viewer p');
      if (ps.length < 2) return null;
      const r1 = ps[0].getBoundingClientRect();
      const r2 = ps[1].getBoundingClientRect();
      return { x1: r1.left + 10, y1: r1.top + 8, x2: r2.left + 140, y2: r2.top + 8 };
    });
    expect(multiBox).not.toBeNull();
    // Click outside first to dismiss card
    await page.mouse.click(50, 200);
    await expect(card).toBeHidden();

    await page.mouse.move(multiBox.x1, multiBox.y1);
    await page.mouse.down();
    await page.mouse.move(multiBox.x2, multiBox.y2, { steps: 8 });
    await page.mouse.up();
    await expect(askBtn).toBeVisible();

    await context.close();
  });

  test('Desktop dark (real index.html): selection explain lightbulb & card in dark mode', async ({ browser }) => {
    const context = await browser.newContext({ viewport: { width: 1440, height: 900 }, colorScheme: 'dark' });
    const page = await context.newPage();
    await setupRealConsole(page, { theme: 'dark' });

    await page.goto(`${baseUrl}/index.html`, { waitUntil: 'domcontentloaded' });
    await page.waitForSelector('#activity-bar', { timeout: 15000 });

    await page.evaluate(() => {
      window.dispatchEvent(new CustomEvent('workspace-open-item', {
        detail: {
          id: 'file:D:\\stand\\stand\\design-spec.md',
          itemType: 'markdown',
          title: 'design-spec.md',
          absPath: 'D:\\stand\\stand\\design-spec.md',
          project: 'stand',
          content: '# Dark Mode Spec\n\n在调度系统中，Context Budget 控制上下文窗口预算。\n',
        },
      }));
    });

    await page.waitForSelector('.canvas-tab-pane.active .canvas-md-viewer p');
    await page.waitForTimeout(400);

    const box = await page.evaluate(() => {
      const p = document.querySelector('.canvas-tab-pane.active .canvas-md-viewer p');
      const walker = document.createTreeWalker(p, NodeFilter.SHOW_TEXT);
      let node;
      while ((node = walker.nextNode())) {
        const idx = node.nodeValue.indexOf('Context Budget');
        if (idx >= 0) {
          const r = document.createRange();
          r.setStart(node, idx);
          r.setEnd(node, idx + 'Context Budget'.length);
          const rect = r.getBoundingClientRect();
          return { x1: rect.left + 2, y1: rect.top + rect.height / 2, x2: rect.right - 2, y2: rect.top + rect.height / 2 };
        }
      }
      return null;
    });
    expect(box).not.toBeNull();

    await page.mouse.move(box.x1, box.y1);
    await page.mouse.down();
    await page.mouse.move(box.x2, box.y2, { steps: 6 });
    await page.mouse.up();

    const askBtn = page.locator('.canvas-selection-ask-btn');
    await expect(askBtn).toBeVisible();
    await page.screenshot({ path: path.join(EVIDENCE_DIR, 'desktop-dark-canvas-selection-ask.png') });

    await context.close();
  });

  test('PDF textLayer & HTML iframe selection + main-session selectionAsk coexistence', async ({ browser }) => {
    const context = await browser.newContext({ viewport: { width: 1440, height: 900 }, colorScheme: 'light' });
    const page = await context.newPage();
    const { wsSent, getWs } = await setupRealConsole(page, { theme: 'light' });

    await page.goto(`${baseUrl}/index.html`, { waitUntil: 'domcontentloaded' });
    await page.waitForSelector('#activity-bar', { timeout: 15000 });

    // 1. HTML iframe tab
    await page.evaluate(() => {
      window.dispatchEvent(new CustomEvent('workspace-open-item', {
        detail: {
          id: 'file:D:\\stand\\stand\\report.html',
          itemType: 'html',
          title: 'report.html',
          absPath: 'D:\\stand\\stand\\report.html',
          project: 'stand',
          content: '<html><body><p id="p1">HTML iframe selection target: Token Window.</p></body></html>',
        },
      }));
    });

    await page.waitForSelector('.canvas-tab-pane.active iframe[data-nf-canvas-html]');
    const frame = page.frameLocator('.canvas-tab-pane.active iframe[data-nf-canvas-html]');
    await expect(frame.locator('#p1')).toBeVisible();
    await page.waitForTimeout(400);

    const p1Box = await frame.locator('#p1').boundingBox();
    expect(p1Box).not.toBeNull();
    await page.mouse.move(p1Box.x + 8, p1Box.y + p1Box.height / 2);
    await page.mouse.down();
    await page.mouse.move(p1Box.x + Math.min(220, p1Box.width - 8), p1Box.y + p1Box.height / 2, { steps: 6 });
    await page.mouse.up();

    const askBtn = page.locator('.canvas-selection-ask-btn');
    await expect(askBtn).toBeVisible();

    // 2. PDF textLayer pane
    await page.evaluate(async () => {
      const { openTab } = await import('/js/canvas.js');
      const tabEntry = openTab('pdf-test', 'sample.pdf', {
        type: 'pdf',
        absPath: 'D:\\stand\\stand\\sample.pdf',
        project: 'stand',
      });
      const pane = tabEntry?.paneEl || tabEntry;
      pane.innerHTML = `
        <div class="pdf-pages" style="padding:24px;">
          <div class="pdf-page-wrap" data-page="2" style="position:relative;width:520px;height:140px;">
            <div class="textLayer" style="position:relative;font-size:15px;line-height:1.6;"><span>PDF Page Two </span><span>Term Anchor</span></div>
          </div>
        </div>
      `;
    });

    await page.waitForSelector('.canvas-tab-pane.active .textLayer span');
    await page.evaluate(() => {
      const tl = document.querySelector('.canvas-tab-pane.active .textLayer');
      const r = document.createRange();
      r.setStart(tl.firstChild.firstChild, 0);
      r.setEnd(tl.lastChild.firstChild, tl.lastChild.firstChild.length);
      const sel = window.getSelection();
      sel.removeAllRanges();
      sel.addRange(r);
      document.dispatchEvent(new Event('selectionchange'));
    });
    await expect(askBtn).toBeVisible();

    // 3. Main-session selectionAsk coexistence: selecting in #chat shows .selection-ask-btn, not .canvas-selection-ask-btn
    const ws = getWs();
    const chatText = '主会话消息：请确认 Canvas 划词解释与自动建词条链路是否畅通。';
    ws.send(JSON.stringify({ type: 'textDelta', sessionId: 'sess-main', text: chatText }));
    await page.waitForTimeout(80);
    ws.send(JSON.stringify({ type: 'done', sessionId: 'sess-main', text: chatText }));
    await page.evaluate(() => {
      document.documentElement.classList.remove('nf-hide-main-non-report');
      document.body.classList.remove('nf-hide-main-non-report');
    });
    await page.locator('#chat .bubble.ai').first().waitFor({ state: 'visible', timeout: 10000 });
    await page.evaluate(() => {
      const msgBody = document.querySelector('#chat .bubble.ai');
      const walker = document.createTreeWalker(msgBody, NodeFilter.SHOW_TEXT);
      const node = walker.nextNode();
      const r = document.createRange();
      r.setStart(node, 0);
      r.setEnd(node, Math.min(8, node.nodeValue.length));
      const sel = window.getSelection();
      sel.removeAllRanges();
      sel.addRange(r);
      document.dispatchEvent(new Event('selectionchange'));
    });
    await expect(page.locator('.selection-ask-btn')).toBeVisible();
    await expect(askBtn).toBeHidden();
    expect(wsSent.some((m) => m.type === 'selectionExplain')).toBe(false);

    await context.close();
  });

  test('Mobile (390x844, real index.html + .mf-canvas-page): selection explain lightbulb & card', async ({ browser }) => {
    const context = await browser.newContext({
      viewport: { width: 390, height: 844 },
      colorScheme: 'light',
      hasTouch: true,
    });
    const page = await context.newPage();
    await setupRealConsole(page, { theme: 'light', mobile: true });

    await page.goto(`${baseUrl}/index.html`, { waitUntil: 'domcontentloaded' });
    await page.waitForFunction(() => document.body.classList.contains('mobile-layer'), { timeout: 20000 });

    await page.evaluate(async () => {
      window.dispatchEvent(new CustomEvent('workspace-open-item', {
        detail: {
          id: 'file:D:\\stand\\stand\\mobile-spec.md',
          itemType: 'markdown',
          title: 'mobile-spec.md',
          absPath: 'D:\\stand\\stand\\mobile-spec.md',
          project: 'stand',
          content: '# 移动端文档\n\n在手机端浏览时，Context Budget 同样支持划词解释与自动建词。\n',
        },
      }));
      const nav = await import('/js/mobile/navController.js');
      nav.dockTo('canvas');
    });

    await page.waitForSelector('.mf-canvas-page .canvas-tab-pane.active .canvas-md-viewer p');

    await page.evaluate(() => {
      const p = document.querySelector('.mf-canvas-page .canvas-tab-pane.active .canvas-md-viewer p');
      const walker = document.createTreeWalker(p, NodeFilter.SHOW_TEXT);
      let node;
      while ((node = walker.nextNode())) {
        const idx = node.nodeValue.indexOf('Context Budget');
        if (idx >= 0) {
          const r = document.createRange();
          r.setStart(node, idx);
          r.setEnd(node, idx + 'Context Budget'.length);
          const sel = window.getSelection();
          sel.removeAllRanges();
          sel.addRange(r);
          document.dispatchEvent(new Event('selectionchange'));
          break;
        }
      }
    });

    const askBtn = page.locator('.canvas-selection-ask-btn');
    await expect(askBtn).toBeVisible();
    await askBtn.click();

    const card = page.locator('.document-term-card');
    await expect(card).toBeVisible();
    await expect(card.locator('.document-term-badge')).toHaveText('已收录词条');

    await page.screenshot({ path: path.join(EVIDENCE_DIR, 'mobile-canvas-selection-ask.png') });

    await context.close();
  });
});
