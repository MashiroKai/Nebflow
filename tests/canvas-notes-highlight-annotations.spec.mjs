import { test, expect } from '@playwright/test';
import http from 'node:http';
import fs from 'node:fs';
import path from 'node:path';
import { installTicketMock } from './nf-ticket-mock.mjs';

const WEB_ROOT = path.resolve(import.meta.dirname, '../src/main/resources/web');
const EVIDENCE_DIR = 'D:\\stand\\stand\\.stand\\tmp\\task-minimal-note-card-20261211\\evidence';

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

async function setupRealConsole(page, { theme = 'light', initialNotesByDoc = {} } = {}) {
  const notesStore = new Map(Object.entries(initialNotesByDoc));
  let idSeq = 1;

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

    if (p === '/api/canvas/notes') {
      if (req.method() === 'GET') {
        const docPath = url.searchParams.get('path') || '';
        return route.fulfill({ json: { path: docPath, notes: notesStore.get(docPath) || [] } });
      }
      if (req.method() === 'POST') {
        const body = req.postDataJSON();
        const docPath = body.path || '';
        const list = [...(notesStore.get(docPath) || [])];
        const now = Date.now();
        const note = {
          id: `cn-${idSeq++}`,
          color: body.color || 'yellow',
          quote: body.quote || { exact: '' },
          note: body.note || '',
          createdAt: now,
          updatedAt: now,
        };
        list.push(note);
        notesStore.set(docPath, list);
        return route.fulfill({ json: { ok: true, note, notes: list } });
      }
      if (req.method() === 'PATCH') {
        const body = req.postDataJSON();
        const docPath = body.path || '';
        const list = [...(notesStore.get(docPath) || [])];
        const idx = list.findIndex((x) => x.id === body.id);
        if (idx >= 0) {
          list[idx] = {
            ...list[idx],
            ...(body.color ? { color: body.color } : {}),
            ...(body.note !== undefined ? { note: body.note } : {}),
            updatedAt: Date.now(),
          };
          notesStore.set(docPath, list);
          return route.fulfill({ json: { ok: true, note: list[idx], notes: list } });
        }
        return route.fulfill({ status: 404, json: { error: 'not found' } });
      }
      if (req.method() === 'DELETE') {
        const docPath = url.searchParams.get('path') || '';
        const id = url.searchParams.get('id') || '';
        const list = (notesStore.get(docPath) || []).filter((x) => x.id !== id);
        notesStore.set(docPath, list);
        return route.fulfill({ json: { ok: true, notes: list } });
      }
    }

    if (p === '/api/projects') {
      return route.fulfill({
        json: {
          projects: [{ name: 'stand', workspace: 'D:\\stand\\stand', local: true }],
        },
      });
    }

    if (p === '/api/wiki/graph') {
      return route.fulfill({
        json: {
          projects: [{ name: 'stand', vault: 'D:/stand-data/projects/stand/.stand/docs' }],
          nodes: [],
          edges: [],
        },
      });
    }

    return route.fulfill({ json: {} });
  });

  await page.route('**/agents/**', (route) => route.fulfill({ json: {} }));

  await page.routeWebSocket(/\/ws/, (ws) => {
    ws.onMessage((raw) => {
      let msg;
      try { msg = JSON.parse(raw); } catch { return; }
      if (msg.type === 'getHistory') {
        ws.send(JSON.stringify({
          type: 'historyPage',
          sessionId: msg.sessionId,
          messages: [],
          hasMore: false,
          offset: 0,
        }));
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
      sessions: [{ id: 'sess-main', agentName: 'Stand', title: 'Canvas 笔记测试', updatedAt: Date.now() }],
      activeId: 'sess-main',
      folders: [],
    }));
  });

  return { notesStore };
}

test.describe('Canvas Notes Highlight & Annotations E2E', () => {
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

  test('Desktop light (real index.html): Markdown highlight, annotation, color change, filter, export & persistence', async ({ browser }) => {
    const context = await browser.newContext({ viewport: { width: 1440, height: 900 }, colorScheme: 'light' });
    const page = await context.newPage();
    const { notesStore } = await setupRealConsole(page, { theme: 'light' });

    const docPath = 'D:\\stand\\stand\\notes-spec.md';
    await page.goto(`${baseUrl}/index.html`, { waitUntil: 'domcontentloaded' });
    await page.waitForSelector('#activity-bar', { timeout: 15000 });

    const openMd = () => page.evaluate((p) => {
      window.dispatchEvent(new CustomEvent('workspace-open-item', {
        detail: {
          id: `file:${p}`,
          itemType: 'markdown',
          title: 'notes-spec.md',
          absPath: p,
          project: 'stand',
          content: [
            '# Canvas 阅读批注规范',
            '',
            '在多智能体调度中，Context Budget 决定了单轮上下文窗口的分配上限。',
            '',
            '侧车 JSON 独立持久化可以保证零侵入原文档，同时支持跨设备同步与导出。',
          ].join('\n'),
        },
      }));
    }, docPath);

    await openMd();
    await page.waitForSelector('.canvas-tab-pane.active .canvas-md-viewer p');
    await page.waitForTimeout(300);

    // 1. Drag-select "Context Budget" -> verify .cn-sel-toolbar appears
    const box1 = await page.evaluate(() => {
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
    expect(box1).not.toBeNull();
    await page.mouse.move(box1.x1, box1.y1);
    await page.mouse.down();
    await page.mouse.move(box1.x2, box1.y2, { steps: 6 });
    await page.mouse.up();

    const toolbar = page.locator('.cn-sel-toolbar');
    await expect(toolbar).toBeVisible();
    await expect(toolbar.locator('.cn-color-dot')).toHaveCount(5);

    // Pick yellow
    await toolbar.locator('.cn-color-dot[data-color="yellow"]').click();
    await expect(toolbar).toBeHidden();

    const hl1 = page.locator('.canvas-tab-pane.active mark.nf-cn-hl[data-cn-color="yellow"]');
    await expect(hl1).toBeVisible();
    await expect(hl1).toHaveText('Context Budget');
    await expect(page.locator('#canvas-notes-fab .cn-fab-badge')).toHaveText('1');

    // 2. Select second phrase -> click "批注" -> type note -> save
    const box2 = await page.evaluate(() => {
      const ps = document.querySelectorAll('.canvas-tab-pane.active .canvas-md-viewer p');
      const p = ps[1];
      const walker = document.createTreeWalker(p, NodeFilter.SHOW_TEXT);
      let node;
      while ((node = walker.nextNode())) {
        const idx = node.nodeValue.indexOf('零侵入原文档');
        if (idx >= 0) {
          const r = document.createRange();
          r.setStart(node, idx);
          r.setEnd(node, idx + '零侵入原文档'.length);
          const rect = r.getBoundingClientRect();
          return { x1: rect.left + 2, y1: rect.top + rect.height / 2, x2: rect.right - 2, y2: rect.top + rect.height / 2 };
        }
      }
      return null;
    });
    expect(box2).not.toBeNull();
    await page.mouse.move(box2.x1, box2.y1);
    await page.mouse.down();
    await page.mouse.move(box2.x2, box2.y2, { steps: 6 });
    await page.mouse.up();

    await expect(toolbar).toBeVisible();
    await toolbar.locator('[data-act="note"]').click();
    const composer = page.locator('.cn-note-composer');
    await expect(composer).toBeVisible();
    await expect(composer).not.toContainText('侧车 JSON');
    await expect(composer.locator('.cn-note-composer-input')).toHaveAttribute('placeholder', '添加批注…');
    await composer.locator('.cn-note-composer-input').fill('核心架构原则：不修改用户原始 Markdown 文件');
    await composer.locator('[data-act="save"]').click();
    await expect(composer).toBeHidden();
    await expect(page.locator('#canvas-notes-fab .cn-fab-badge')).toHaveText('2');

    // 3. Click existing highlight -> change color to green
    await hl1.first().click();
    await expect(toolbar).toBeVisible();
    await expect(toolbar.locator('[data-act="remove"]')).toBeVisible();
    await toolbar.locator('.cn-color-dot[data-color="green"]').click();
    await expect(page.locator('.canvas-tab-pane.active mark.nf-cn-hl[data-cn-color="green"]')).toHaveText('Context Budget');

    // 4. Open Notes Popover -> verify minimalist copy (no explanatory text) & export
    await page.locator('#canvas-notes-fab').click();
    const popover = page.locator('.cn-notes-popover');
    await expect(popover).toBeVisible();
    await expect(popover.locator('.cn-note-item')).toHaveCount(2);
    await expect(popover).not.toContainText('点击空白即关');
    await expect(popover).not.toContainText('侧车 JSON');
    await expect(popover).not.toContainText('导出带批注 Markdown');
    await expect(popover.locator('[data-act="export-md"]')).toHaveText('导出');

    // Verify export triggers download
    const downloadPromise = page.waitForEvent('download');
    await popover.locator('[data-act="export-md"]').click();
    const download = await downloadPromise;
    expect(download.suggestedFilename()).toBe('notes-spec-notes.md');

    await page.screenshot({ path: path.join(EVIDENCE_DIR, 'desktop-light-canvas-notes.png') });

    // 5. Simulate page reload -> re-open doc -> verify sidecar highlights hydrate from GET /api/canvas/notes
    expect((notesStore.get(docPath) || []).length).toBe(2);
    await page.reload({ waitUntil: 'domcontentloaded' });
    await page.waitForSelector('#activity-bar', { timeout: 15000 });
    await openMd();
    await page.waitForSelector('.canvas-tab-pane.active .canvas-md-viewer p');
    await expect(page.locator('.canvas-tab-pane.active mark.nf-cn-hl[data-cn-color="green"]')).toHaveText('Context Budget');
    await expect(page.locator('#canvas-notes-fab .cn-fab-badge')).toHaveText('2');

    await context.close();
  });

  test('Desktop dark (real index.html): PDF textLayer hydration, zoom re-render & notes popover', async ({ browser }) => {
    const context = await browser.newContext({ viewport: { width: 1440, height: 900 }, colorScheme: 'dark' });
    const page = await context.newPage();
    const pdfPath = 'D:\\stand\\stand\\architecture.pdf';
    await setupRealConsole(page, {
      theme: 'dark',
      initialNotesByDoc: {
        [pdfPath]: [
          {
            id: 'pdf-n1',
            color: 'blue',
            quote: { exact: 'Term Anchor', prefix: 'PDF Page Two ', suffix: '', page: 2 },
            note: 'PDF 第二页关键锚点批注',
            createdAt: Date.now(),
            updatedAt: Date.now(),
          },
        ],
      },
    });

    await page.goto(`${baseUrl}/index.html`, { waitUntil: 'domcontentloaded' });
    await page.waitForSelector('#activity-bar', { timeout: 15000 });

    await page.evaluate(async (p) => {
      const { openTab } = await import('/js/canvas.js');
      const tabEntry = openTab('pdf-notes-test', 'architecture.pdf', {
        type: 'pdf',
        absPath: p,
        project: 'stand',
      });
      const pane = tabEntry?.paneEl || tabEntry;
      pane.innerHTML = `
        <div class="pdf-pages" style="padding:28px;">
          <div class="pdf-page-wrap" data-page="2" style="position:relative;width:540px;height:160px;">
            <div class="textLayer" style="position:relative;font-size:16px;line-height:1.7;"><span>PDF Page Two </span><span>Term Anchor</span></div>
          </div>
        </div>
      `;
      document.dispatchEvent(new CustomEvent('nf-pdf-textlayer-rendered', {
        detail: { pane, page: 2, textLayer: pane.querySelector('.textLayer') },
      }));
    }, pdfPath);

    const pdfMark = page.locator('.canvas-tab-pane.active mark.nf-cn-hl[data-cn-color="blue"]');
    await expect(pdfMark).toBeVisible();
    await expect(pdfMark).toHaveText('Term Anchor');

    // Simulate PDF zoom/re-render: replace textLayer DOM and fire nf-pdf-textlayer-rendered again
    await page.evaluate(() => {
      const pane = document.querySelector('.canvas-tab-pane.active');
      const wrap = pane.querySelector('.pdf-page-wrap');
      wrap.innerHTML = '<div class="textLayer" style="position:relative;font-size:20px;line-height:1.7;"><span>PDF Page Two </span><span>Term Anchor</span></div>';
      document.dispatchEvent(new CustomEvent('nf-pdf-textlayer-rendered', {
        detail: { pane, page: 2, textLayer: wrap.querySelector('.textLayer') },
      }));
    });
    await expect(page.locator('.canvas-tab-pane.active mark.nf-cn-hl[data-cn-color="blue"]')).toHaveText('Term Anchor');

    // Open notes popover in dark mode and capture screenshot
    await page.locator('#canvas-notes-fab').click();
    const darkPopover = page.locator('.cn-notes-popover');
    await expect(darkPopover).toBeVisible();
    await expect(darkPopover).not.toContainText('点击空白即关');
    await expect(darkPopover).not.toContainText('侧车 JSON');
    await expect(darkPopover).not.toContainText('导出带批注 Markdown');
    await page.screenshot({ path: path.join(EVIDENCE_DIR, 'desktop-dark-canvas-notes.png') });

    await context.close();
  });

  test('HTML iframe (real index.html): selection highlight, hydration & delete', async ({ browser }) => {
    const context = await browser.newContext({ viewport: { width: 1440, height: 900 }, colorScheme: 'light' });
    const page = await context.newPage();
    await setupRealConsole(page, { theme: 'light' });

    const htmlPath = 'D:\\stand\\stand\\report.html';
    await page.goto(`${baseUrl}/index.html`, { waitUntil: 'domcontentloaded' });
    await page.waitForSelector('#activity-bar', { timeout: 15000 });

    await page.evaluate((p) => {
      window.dispatchEvent(new CustomEvent('workspace-open-item', {
        detail: {
          id: `file:${p}`,
          itemType: 'html',
          title: 'report.html',
          absPath: p,
          project: 'stand',
          content: '<html><body><p id="p1">HTML iframe selection target: Token Window.</p></body></html>',
        },
      }));
    }, htmlPath);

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

    const toolbar = page.locator('.cn-sel-toolbar');
    await expect(toolbar).toBeVisible();
    await toolbar.locator('.cn-color-dot[data-color="pink"]').click();

    const iframeMark = frame.locator('mark.nf-cn-hl[data-cn-color="pink"]');
    await expect(iframeMark).toBeVisible();

    // Click highlight inside iframe -> remove
    await iframeMark.click();
    await expect(toolbar).toBeVisible();
    await toolbar.locator('[data-act="remove"]').click();
    await expect(iframeMark).toHaveCount(0);

    await context.close();
  });

  test('Mobile (390x844 dark, real index.html + .mf-canvas-page): empty & populated minimalist popover, zero overflow', async ({ browser }) => {
    const context = await browser.newContext({
      viewport: { width: 390, height: 844 },
      colorScheme: 'dark',
      hasTouch: true,
    });
    const page = await context.newPage();
    await setupRealConsole(page, { theme: 'dark' });

    const mobilePath = 'D:\\stand\\stand\\mobile-notes.md';
    await page.goto(`${baseUrl}/index.html`, { waitUntil: 'domcontentloaded' });
    await page.waitForFunction(() => document.body.classList.contains('mobile-layer'), { timeout: 20000 });

    await page.evaluate(async (p) => {
      window.dispatchEvent(new CustomEvent('workspace-open-item', {
        detail: {
          id: `file:${p}`,
          itemType: 'markdown',
          title: 'mobile-notes.md',
          absPath: p,
          project: 'stand',
          content: '# 移动端阅读笔记\n\n在手机端浏览时，Context Budget 同样支持荧光高亮与批注。\n',
        },
      }));
      const nav = await import('/js/mobile/navController.js');
      nav.dockTo('canvas');
    }, mobilePath);

    await page.waitForSelector('.mf-canvas-page .canvas-tab-pane.active .canvas-md-viewer p');

    // Empty state first
    await page.locator('#canvas-notes-fab').click();
    const popover = page.locator('.cn-notes-popover');
    await expect(popover).toBeVisible();
    await expect(popover.locator('.cn-notes-empty')).toHaveText('暂无笔记');
    await expect(popover).not.toContainText('点击空白即关');
    await expect(popover).not.toContainText('侧车 JSON');
    await expect(popover).not.toContainText('导出带批注 Markdown');
    await expect(popover).not.toContainText('在正文中划选文字即可添加');
    await expect(popover.locator('[data-act="export-md"]')).toHaveText('导出');

    const emptyOverflow = await page.evaluate(() => {
      const pop = document.querySelector('.cn-notes-popover');
      const r = pop.getBoundingClientRect();
      return {
        docScrollW: document.documentElement.scrollWidth,
        innerW: window.innerWidth,
        popLeft: r.left,
        popRight: r.right,
        popHeight: r.height,
      };
    });
    expect(emptyOverflow.docScrollW).toBeLessThanOrEqual(emptyOverflow.innerW);
    expect(emptyOverflow.popLeft).toBeGreaterThanOrEqual(0);
    expect(emptyOverflow.popRight).toBeLessThanOrEqual(390);
    expect(emptyOverflow.popHeight).toBeLessThan(200);

    await page.screenshot({ path: path.join(EVIDENCE_DIR, 'mobile-dark-canvas-notes-empty.png') });

    // Dismiss popover via Escape
    await page.keyboard.press('Escape');
    await expect(popover).toBeHidden();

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

    const toolbar = page.locator('.cn-sel-toolbar');
    await expect(toolbar).toBeVisible();
    const tbBox = await toolbar.boundingBox();
    expect(tbBox).not.toBeNull();
    expect(tbBox.x).toBeGreaterThanOrEqual(0);
    expect(tbBox.x + tbBox.width).toBeLessThanOrEqual(390);

    await toolbar.locator('.cn-color-dot[data-color="purple"]').click();
    await expect(page.locator('.mf-canvas-page mark.nf-cn-hl[data-cn-color="purple"]')).toHaveText('Context Budget');

    await page.locator('#canvas-notes-fab').click();
    await expect(popover).toBeVisible();
    await expect(popover.locator('.cn-note-item')).toHaveCount(1);

    const overflow = await page.evaluate(() => {
      const pop = document.querySelector('.cn-notes-popover');
      const r = pop.getBoundingClientRect();
      return {
        docScrollW: document.documentElement.scrollWidth,
        innerW: window.innerWidth,
        popLeft: r.left,
        popRight: r.right,
      };
    });
    expect(overflow.docScrollW).toBeLessThanOrEqual(overflow.innerW);
    expect(overflow.popLeft).toBeGreaterThanOrEqual(0);
    expect(overflow.popRight).toBeLessThanOrEqual(390);

    await page.screenshot({ path: path.join(EVIDENCE_DIR, 'mobile-dark-canvas-notes.png') });

    await context.close();
  });
});
