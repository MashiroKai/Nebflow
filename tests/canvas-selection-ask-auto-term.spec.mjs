import { test, expect } from '@playwright/test';
import http from 'node:http';
import fs from 'node:fs';
import path from 'node:path';

const WEB_ROOT = path.resolve(import.meta.dirname, '../src/main/resources/web');
const EVIDENCE_DIR = path.resolve(
  import.meta.dirname.includes(`${path.sep}.stand${path.sep}worktrees${path.sep}`)
    ? path.resolve(import.meta.dirname, '../../../tmp/canvas-selection-ask-auto-term-20261210/evidence')
    : path.resolve(import.meta.dirname, '../.stand/tmp/canvas-selection-ask-auto-term-20261210/evidence')
);

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'application/javascript; charset=utf-8',
  '.mjs': 'application/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
};

function startWebServer() {
  const server = http.createServer((req, res) => {
    const urlPath = (req.url || '/').split('?')[0];
    if (urlPath === '/__canvas_fixture__.html') {
      res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8' });
      res.end(`<!doctype html>
<html lang="zh-CN" data-theme="light">
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width, initial-scale=1" />
  <link rel="stylesheet" href="/css/base.css" />
  <link rel="stylesheet" href="/css/glass.css" />
  <link rel="stylesheet" href="/css/ask.css" />
  <link rel="stylesheet" href="/css/split.css" />
  <link rel="stylesheet" href="/css/design-system.css" />
  <link rel="stylesheet" href="/css/sapphire.css" />
  <style>
    html, body {
      margin: 0; padding: 0; width: 100%; height: 100%;
      background: var(--color-bg, var(--color-surface));
      color: var(--color-text);
      font-family: var(--ds-font-ui, sans-serif);
    }
    #app-shell {
      display: flex; width: 100%; height: 100%;
    }
    #chat-stub {
      flex: 0 0 280px; border-right: 1px solid var(--color-border); padding: 16px;
      font-size: 13px; opacity: 0.7;
    }
    @media (max-width: 640px) {
      #chat-stub { display: none; }
    }
    #canvas-panel {
      flex: 1 1 auto; display: flex; flex-direction: column; min-width: 0; height: 100%;
      position: relative; background: var(--color-surface);
    }
    #canvas-head {
      height: 44px; display: flex; align-items: center; gap: 8px; padding: 0 14px;
      border-bottom: 1px solid var(--color-border);
      font-weight: 600; font-size: 13px;
    }
    #canvas-content {
      flex: 1 1 auto; overflow: auto; position: relative; padding: 20px 24px;
    }
    .canvas-tab-pane {
      height: 100%; display: flex; flex-direction: column;
    }
    .md-viewer {
      max-width: 720px; line-height: 1.75; font-size: 15px;
    }
    .pdf-page-wrap {
      position: relative; width: 520px; height: 220px; border: 1px solid var(--color-border);
      padding: 16px; margin-bottom: 16px;
    }
    .textLayer {
      position: relative; line-height: 1.6; font-size: 14px;
    }
    .textLayer span {
      display: inline-block;
    }
  </style>
</head>
<body>
  <div id="app-shell">
    <aside id="chat-stub">Main Session</aside>
    <section id="canvas-panel">
      <header id="canvas-head">
        <div id="canvas-tab-bar"></div>
        <span id="canvas-doc-title">design-spec.md</span>
      </header>
      <div id="canvas-content"></div>
    </section>
  </div>
  <script type="module">
    import { openTab, activeCanvasEntry } from '/js/canvas.js';
    import { initCanvasSelectionAsk, canvasSelectionExplainFrame } from '/js/canvasSelectionAsk.js';
    import { refreshAutoTermsInPane } from '/js/viewers/markdown.js';
    import htmlViewer from '/js/viewers/html.js';
    import state, { uiBridge } from '/js/state.js';

    state.ws = new window.WebSocket('ws://127.0.0.1/ws');
    state.connected = true;
    initCanvasSelectionAsk();
    window.__canvasAskTest = {
      openTab,
      activeCanvasEntry,
      canvasSelectionExplainFrame,
      refreshAutoTermsInPane,
      viewHtml: (pane, ctx) => htmlViewer.render(pane, ctx),
      uiBridge,
    };
  </script>
</body>
</html>`);
      return;
    }
    const safeRel = path.normalize(urlPath).replace(/^(\.\.[/\\])+/, '');
    const filePath = path.join(WEB_ROOT, safeRel);
    if (!filePath.startsWith(WEB_ROOT) || !fs.existsSync(filePath) || fs.statSync(filePath).isDirectory()) {
      res.writeHead(404);
      res.end('Not found');
      return;
    }
    const ext = path.extname(filePath).toLowerCase();
    res.writeHead(200, { 'Content-Type': MIME[ext] || 'application/octet-stream' });
    fs.createReadStream(filePath).pipe(res);
  });
  return new Promise((resolve) => {
    server.listen(0, '127.0.0.1', () => {
      const addr = server.address();
      resolve({ server, baseUrl: `http://127.0.0.1:${addr.port}` });
    });
  });
}

async function setupMocks(page) {
  page.on('pageerror', (err) => console.error('PAGEERROR:', err.message));
  page.on('console', (msg) => { if (msg.type() === 'error') console.error('CONSOLE_ERROR:', msg.text()); });
  const glossary = new Map();
  const termCreateCalls = [];
  const wsSent = [];

  await page.addInitScript(() => {
    window.__wsSent = [];
    class MockWS {
      constructor(url) {
        this.url = url;
        this.readyState = 1;
        setTimeout(() => { if (typeof this.onopen === 'function') this.onopen(); }, 0);
      }
      send(raw) {
        window.__wsSent.push(raw);
        try {
          const msg = JSON.parse(raw);
          if (msg.type === 'selectionExplain') {
            window.__lastExplainReq = msg;
            setTimeout(() => {
              const reply = {
                type: 'selectionExplain',
                requestId: msg.requestId,
                text: '上下文围栏是一种将选中文本及其前后邻近语境一起封装传递的上下文结构，用于避免模型误解指代关系。',
              };
              if (typeof window.__canvasAskTest?.canvasSelectionExplainFrame === 'function') {
                window.__canvasAskTest.canvasSelectionExplainFrame('selectionExplain', reply);
              }
            }, 30);
          }
        } catch { /* ignore */ }
      }
      close() { this.readyState = 3; }
    }
    MockWS.OPEN = 1;
    MockWS.CLOSED = 3;
    window.WebSocket = MockWS;
    localStorage.setItem('locale', 'zh-CN');
  });

  await page.route('**/api/projects', async (route) => {
    return route.fulfill({
      json: {
        projects: [
          {
            name: 'stand',
            workspace: 'D:/stand/stand',
            agentFile: 'D:/stand/stand/AGENTS.md',
            createdAt: 1,
          },
        ],
      },
    });
  });

  await page.route('**/api/wiki/graph**', async (route) => {
    const terms = Array.from(glossary.values()).map((t) => ({
      name: t.name,
      aliases: [],
      source: 'glossary',
      rel: 'GLOSSARY.md',
      anchor: `#^term-${t.slug}`,
      definition: `${t.name} — ${t.definition}`,
      tags: [{ facet: 'proj', value: 'stand' }],
    }));
    return route.fulfill({
      json: {
        projects: [{ name: 'stand', vault: 'D:/stand-data/projects/stand/.stand/docs' }],
        nodes: [
          {
            id: 'stand:GLOSSARY.md',
            rel: 'GLOSSARY.md',
            title: 'Glossary',
            project: 'stand',
            device: 'self',
            terms,
          },
          {
            id: 'stand:design-spec.md',
            rel: 'design-spec.md',
            title: 'Design Spec',
            project: 'stand',
            device: 'self',
            terms: [],
          },
        ],
        edges: [],
      },
    });
  });

  await page.route('**/api/wiki/terms', async (route) => {
    if (route.request().method() !== 'POST') {
      return route.fulfill({ json: { results: Array.from(glossary.values()) } });
    }
    const body = route.request().postDataJSON() || {};
    termCreateCalls.push(body);
    const term = String(body.term || '').trim();
    const def = String(body.definition || '').trim();
    if (term.length > 100) {
      return route.fulfill({
        status: 400,
        json: { created: false, existed: false, skipped: true, reason: 'term_too_long' },
      });
    }
    const key = term.toLowerCase();
    if (glossary.has(key)) {
      return route.fulfill({
        json: { created: false, existed: true, term: glossary.get(key) },
      });
    }
    const slug = key.replace(/[^a-z0-9]+/g, '-').replace(/^-|-$/g, '') || 'term-1';
    const record = {
      name: term,
      definition: def,
      slug,
      rel: 'GLOSSARY.md',
      anchor: `#^term-${slug}`,
      project: body.project || 'stand',
    };
    glossary.set(key, record);
    return route.fulfill({
      json: { created: true, existed: false, term: record },
    });
  });

  await page.route('**/api/wiki/term?**', async (route) => {
    const url = new URL(route.request().url());
    const name = (url.searchParams.get('name') || '').trim().toLowerCase();
    const hit = glossary.get(name);
    if (!hit) return route.fulfill({ status: 404, json: { found: false } });
    return route.fulfill({
      json: {
        found: true,
        resolved: true,
        term: {
          name: hit.name,
          definition: `${hit.name} — ${hit.definition}`,
          rel: hit.rel,
          anchor: hit.anchor,
          source: 'glossary',
          project: hit.project,
        },
      },
    });
  });

  return { glossary, termCreateCalls, wsSent };
}

async function selectTextInElement(page, selector, startOffset, endOffset) {
  await page.evaluate(({ selector, startOffset, endOffset }) => {
    const el = document.querySelector(selector);
    if (!el) throw new Error(`Missing element: ${selector}`);
    const walker = document.createTreeWalker(el, NodeFilter.SHOW_TEXT);
    const tn = walker.nextNode();
    if (!tn) throw new Error(`No text node in ${selector}`);
    const range = document.createRange();
    range.setStart(tn, startOffset);
    range.setEnd(tn, endOffset);
    const sel = window.getSelection();
    sel.removeAllRanges();
    sel.addRange(range);
    document.dispatchEvent(new Event('selectionchange'));
  }, { selector, startOffset, endOffset });
}

test.describe('Canvas selection Ask + auto glossary term', () => {
  let srv;

  test.beforeAll(async () => {
    fs.mkdirSync(EVIDENCE_DIR, { recursive: true });
    srv = await startWebServer();
  });

  test.afterAll(async () => {
    await new Promise((r) => srv.server.close(r));
  });

  test('Markdown selection -> lightbulb -> explain -> auto-create term -> instant highlight & duplicate skip & >100 char skip', async ({ page }) => {
    await page.setViewportSize({ width: 1440, height: 900 });
    const { termCreateCalls } = await setupMocks(page);
    await page.goto(`${srv.baseUrl}/__canvas_fixture__.html`);
    await page.waitForFunction(() => Boolean(window.__canvasAskTest));

    // Mount a Markdown pane inside #canvas-content
    await page.evaluate(async () => {
      const { openTab } = window.__canvasAskTest;
      openTab('doc-md', 'design-spec.md', {
        type: 'markdown',
        absPath: 'D:/stand/stand/docs/design-spec.md',
      });
      const pane = document.querySelector('#canvas-content .canvas-tab-pane');
      pane.innerHTML = `<article class="md-viewer markdown-body">
        <p id="p1">在现代编辑器中，Context Fence 用于隔离并传递选中文本及其前后上下文。</p>
        <p id="p2">${'这是一段超过一百个字的测试长文本用于验证系统在面对整段长文划选时只做解释而不会自动创建词条到词汇表中去防止词汇表被整段正文污染'.repeat(2)}</p>
      </article>`;
      await window.__canvasAskTest.refreshAutoTermsInPane(pane, 'stand', 'D:/stand/stand/docs/design-spec.md');
    });

    // 1. Select "Context Fence" (<= 100 chars)
    await selectTextInElement(page, '#p1', 8, 21);
    const fab = page.locator('.canvas-selection-ask-btn');
    await expect(fab).toBeVisible();

    // Click lightbulb -> opens explanation card + auto-creates term
    await fab.click();
    const card = page.locator('.document-term-card');
    await expect(card).toBeVisible();
    await expect(card.locator('.document-term-close')).toHaveCount(0);
    await expect(card.locator('.document-term-badge')).toHaveText('已收录词条');
    await expect(card.locator('.document-term-followup')).toHaveText('追问');
    expect(termCreateCalls.length).toBe(1);
    expect(termCreateCalls[0].term).toBe('Context Fence');
    expect(termCreateCalls[0].project).toBe('stand');

    // Immediate highlight in Markdown document
    const termLink = page.locator('#p1 a.nf-term.nf-wikilink-term', { hasText: 'Context Fence' });
    await expect(termLink).toBeVisible();

    // Capture desktop light screenshot (card + highlighted term visible)
    await page.screenshot({ path: path.join(EVIDENCE_DIR, 'desktop-light.png') });

    // Capture desktop dark screenshot
    await page.evaluate(() => document.documentElement.setAttribute('data-theme', 'dark'));
    await page.waitForTimeout(100);
    await page.screenshot({ path: path.join(EVIDENCE_DIR, 'desktop-dark.png') });
    await page.evaluate(() => document.documentElement.setAttribute('data-theme', 'light'));

    // Close card by clicking blank space & select same term again -> idempotent skip ("词条库已有")
    await page.mouse.click(10, 10);
    await expect(card).toBeHidden();

    await selectTextInElement(page, '#p1 a.nf-term', 0, 13);
    await expect(fab).toBeVisible();
    await fab.click();
    await expect(card).toBeVisible();
    await expect(card.locator('.document-term-badge')).toHaveText('词条库已有');

    // Close card via Escape & select > 100 chars -> explains without calling POST /api/wiki/terms
    await page.keyboard.press('Escape');
    await expect(card).toBeHidden();
    const callsBeforeLong = termCreateCalls.length;
    await selectTextInElement(page, '#p2', 0, 110);
    await expect(fab).toBeVisible();
    await fab.click();
    await expect(card).toBeVisible();
    await expect(card.locator('.document-term-summary')).toContainText('上下文围栏');
    await page.waitForTimeout(150);
    expect(termCreateCalls.length).toBe(callsBeforeLong);
    await expect(card.locator('.document-term-badge')).toBeHidden();
  });

  test('HTML iframe selection -> postMessage bridge -> lightbulb appears & explains', async ({ page }) => {
    await page.setViewportSize({ width: 1280, height: 800 });
    await setupMocks(page);
    await page.goto(`${srv.baseUrl}/__canvas_fixture__.html`);
    await page.waitForFunction(() => Boolean(window.__canvasAskTest));

    await page.evaluate(() => {
      const { openTab, viewHtml } = window.__canvasAskTest;
      openTab('doc-html', 'report.html', {
        type: 'html',
        absPath: 'D:/stand/stand/docs/report.html',
      });
      const pane = document.querySelector('#canvas-content .canvas-tab-pane');
      viewHtml(pane, {
        content: '<p id="hp">HTML 报告中的 Shadow DOM 隔离机制说明。</p>',
        absPath: 'D:/stand/stand/docs/report.html',
      });
    });

    const iframe = page.locator('iframe[data-nf-canvas-html]');
    await expect(iframe).toBeVisible();
    const frame = page.frameLocator('iframe[data-nf-canvas-html]');
    await expect(frame.locator('#hp')).toBeVisible();

    await frame.locator('#hp').evaluate((el) => {
      const tn = el.firstChild;
      const range = document.createRange();
      range.setStart(tn, 10);
      range.setEnd(tn, 20);
      const sel = window.getSelection();
      sel.removeAllRanges();
      sel.addRange(range);
      document.dispatchEvent(new Event('selectionchange'));
    });

    const fab = page.locator('.canvas-selection-ask-btn');
    await expect(fab).toBeVisible();
    await fab.click();
    const card = page.locator('.document-term-card');
    await expect(card).toBeVisible();
    await expect(card.locator('.document-term-close')).toHaveCount(0);
    await expect(card.locator('.document-term-badge')).toHaveText('已收录词条');
  });

  test('PDF textLayer selection snapshots before page unmount & mobile 390x844 screenshot', async ({ page }) => {
    await page.setViewportSize({ width: 390, height: 844 });
    await setupMocks(page);
    await page.goto(`${srv.baseUrl}/__canvas_fixture__.html`);
    await page.waitForFunction(() => Boolean(window.__canvasAskTest));

    await page.evaluate(() => {
      const { openTab } = window.__canvasAskTest;
      openTab('doc-pdf', 'paper.pdf', {
        type: 'pdf',
        absPath: 'D:/stand/stand/docs/paper.pdf',
      });
      const pane = document.querySelector('#canvas-content .canvas-tab-pane');
      pane._nfPdfPage = () => 3;
      pane.innerHTML = `<div class="pdf-pages">
        <div class="pdf-page-wrap" data-page="3">
          <div class="textLayer"><span id="pdf-span">Attention Sink</span></div>
        </div>
      </div>`;
    });

    await selectTextInElement(page, '#pdf-span', 0, 14);
    const fab = page.locator('.canvas-selection-ask-btn');
    await expect(fab).toBeVisible();

    // Simulate virtual scroll clearing selection before click
    await page.evaluate(() => {
      window.getSelection()?.removeAllRanges();
    });

    await fab.click();
    const card = page.locator('.document-term-card');
    await expect(card).toBeVisible();
    await expect(card.locator('.document-term-close')).toHaveCount(0);
    await expect(card.locator('.document-term-badge')).toHaveText('已收录词条');

    const lastReq = await page.evaluate(() => window.__lastExplainReq);
    expect(lastReq.question).toContain('Page: 3');
    expect(lastReq.question).toContain('Attention Sink');

    await page.screenshot({ path: path.join(EVIDENCE_DIR, 'mobile-light.png') });
  });
});
