import { test, expect } from '@playwright/test';
import http from 'node:http';
import fs from 'node:fs';
import path from 'node:path';

const WEB_ROOT = path.resolve(import.meta.dirname, '../src/main/resources/web');
const EVIDENCE_DIR = path.resolve(
  import.meta.dirname.includes(`${path.sep}.stand${path.sep}worktrees${path.sep}`)
    ? path.resolve(import.meta.dirname, '../../../tmp/terms-gap-closure-20261209/evidence')
    : path.resolve(import.meta.dirname, '../.stand/tmp/terms-gap-closure-20261209/evidence')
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
    if (urlPath === '/__fixture__.html') {
      res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8' });
      res.end(`<!doctype html>
<html lang="zh-CN" data-theme="light">
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width, initial-scale=1" />
  <link rel="stylesheet" href="/css/base.css" />
  <link rel="stylesheet" href="/css/glass.css" />
  <link rel="stylesheet" href="/css/split.css" />
  <link rel="stylesheet" href="/css/design-system.css" />
  <link rel="stylesheet" href="/css/sapphire.css" />
  <style>
    html, body { margin: 0; padding: 0; min-height: 100vh; background: var(--color-surface); color: var(--color-text); font-family: var(--ds-font-ui, sans-serif); }
    #md-host { max-width: 720px; padding: 24px; line-height: 1.7; }
    code, pre { font-family: ui-monospace, monospace; background: var(--glass-control-bg, rgba(148,163,184,0.16)); padding: 2px 5px; border-radius: 4px; }
    pre { padding: 12px; overflow-x: auto; }
  </style>
</head>
<body>
  <main id="md-host" class="markdown-body"></main>
  <script type="module">
    import { renderPathMentions, renderDocumentMentions } from '/js/viewers/markdown.js';
    import { setTermTipNav, termTapExpand } from '/js/termTip.js';
    window.__testHooks = { renderPathMentions, renderDocumentMentions, setTermTipNav, termTapExpand };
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

async function setupWikiMocks(page, { preflightMode = 'deny-outside' } = {}) {
  const calls = { preflight: [] };
  await page.route('**/api/wiki/**', async (route) => {
    const url = route.request().url();
    if (url.includes('/api/wiki/terms/stats')) {
      return route.fulfill({ json: { available: true, last_rebuild: '2026-12-09T21:00:00' } });
    }
    if (url.includes('/api/wiki/terms/lookup')) {
      return route.fulfill({ json: { available: true, results: [] } });
    }
    if (url.includes('/api/wiki/term')) {
      return route.fulfill({ status: 404, json: { found: false } });
    }
    if (url.includes('/api/wiki/source/check')) {
      const body = route.request().postDataJSON() || {};
      calls.preflight.push(body);
      if (preflightMode === 'allow') {
        return route.fulfill({
          json: { status: 'allowed', allowed: true, canReveal: true, project: 'stand', resolvedPath: 'D:/stand/stand/docs/design.md', handle: 'h-1', message: 'ok' },
        });
      }
      return route.fulfill({
        json: { status: 'outside_scope', allowed: false, canReveal: false, message: '来源路径不可访问' },
      });
    }
    return route.fulfill({ status: 404, json: {} });
  });
  return calls;
}

const SAMPLE_HTML = `
  <h1>Architecture Notes</h1>
  <p>See UniqueDoc and guide.md#overview for details. Also check docs/design.md and ignore package.json, v1.2.3, user@example.com, example.com.</p>
  <p>Inline code path: <code>docs/design.md</code> and <code>~/secret.txt</code>.</p>
  <pre><code>src/main/scala/nebflow/gateway/WikiRoutes.scala</code></pre>
`;

const SAMPLE_GRAPH = {
  projects: [{ name: 'stand', vault: 'D:/stand/stand/.stand/docs' }],
  nodes: [
    { id: '1', project: 'stand', rel: 'UniqueDoc.md', title: 'UniqueDoc', summary: '唯一文档说明：用于验证正文提及与卡片预览。', device: 'self' },
    { id: '2', project: 'stand', rel: 'guide.md', title: 'Guide', summary: '使用指南：包含章节锚点与来源预检。', device: 'self' },
    { id: '3', project: 'stand', rel: 'docs/design.md', title: 'Design Spec', summary: '设计正本：记录路径识别与安全边界。', device: 'self' },
  ],
};

test.describe('canvas-document-terms dual-viewport', () => {
  let srv;

  test.beforeAll(async () => {
    fs.mkdirSync(EVIDENCE_DIR, { recursive: true });
    srv = await startWebServer();
  });

  test.afterAll(async () => {
    await new Promise((r) => srv.server.close(r));
  });

  test('desktop: path mentions, code-path textContent preservation, card preflight & light/dark screenshots', async ({ page }) => {
    await page.setViewportSize({ width: 1280, height: 800 });
    const calls = await setupWikiMocks(page, { preflightMode: 'deny-outside' });
    await page.goto(`${srv.baseUrl}/__fixture__.html`);

    const metrics = await page.evaluate(({ html, graph }) => {
      const host = document.getElementById('md-host');
      host.innerHTML = html;
      const { renderDocumentMentions, renderPathMentions, setTermTipNav, termTapExpand } = window.__testHooks;
      setTermTipNav(() => {});
      host.addEventListener('click', (e) => {
        const a = e.target.closest('a.nf-term');
        if (a) { e.preventDefault(); termTapExpand(a, host); }
      });
      renderPathMentions(host, graph, 'stand', 'D:/stand/stand/.stand/docs/current.md');
      renderDocumentMentions(host, graph, 'stand', 'D:/stand/stand/.stand/docs/current.md');
      return {
        proseLinks: [...host.querySelectorAll('a.nf-term')].map((a) => a.textContent),
        codePaths: [...host.querySelectorAll('.nf-code-path')].map((s) => ({
          text: s.textContent,
          role: s.getAttribute('role'),
          tabIndex: s.tabIndex,
        })),
        inlineCodeText: host.querySelector('p code')?.textContent,
        preCodeText: host.querySelector('pre code')?.textContent,
      };
    }, { html: SAMPLE_HTML, graph: SAMPLE_GRAPH });

    expect(metrics.proseLinks).toContain('UniqueDoc');
    expect(metrics.proseLinks).toContain('guide.md#overview');
    expect(metrics.proseLinks).toContain('docs/design.md');
    expect(metrics.proseLinks).not.toContain('package.json');
    expect(metrics.proseLinks).not.toContain('v1.2.3');
    expect(metrics.proseLinks).not.toContain('example.com');

    // textContent in code/pre is preserved verbatim
    expect(metrics.inlineCodeText).toBe('docs/design.md');
    expect(metrics.preCodeText).toBe('src/main/scala/nebflow/gateway/WikiRoutes.scala');
    expect(metrics.codePaths.length).toBeGreaterThanOrEqual(2);
    expect(metrics.codePaths[0].role).toBe('link');
    expect(metrics.codePaths[0].tabIndex).toBe(0);

    // Click guide.md#overview -> opens card with Open + Reveal (no close button)
    await page.locator('a.nf-term', { hasText: 'guide.md#overview' }).click();
    const card = page.locator('.document-term-card');
    await expect(card).toBeVisible();
    await expect(card.locator('.document-term-open').first()).toContainText('打开原文');
    await expect(card.locator('.document-term-reveal')).toBeVisible();
    await expect(card.locator('.document-term-close')).toHaveCount(0);

    await page.screenshot({ path: path.join(EVIDENCE_DIR, 'desktop-light-card.png') });

    // Switch to dark theme and trigger preflight denial -> card stays open with concise error
    await page.evaluate(() => document.documentElement.setAttribute('data-theme', 'dark'));
    await card.locator('.document-term-reveal').click();
    await expect(card).toBeVisible();
    await expect(card.locator('.document-term-error')).toContainText('来源路径不可访问');
    expect(calls.preflight.length).toBeGreaterThanOrEqual(1);

    await page.screenshot({ path: path.join(EVIDENCE_DIR, 'desktop-dark-preflight-error.png') });
  });

  test('mobile 390px: code paths remain plain text, zero horizontal overflow, no reveal button', async ({ page }) => {
    await page.setViewportSize({ width: 390, height: 844 });
    await setupWikiMocks(page, { preflightMode: 'allow' });
    await page.goto(`${srv.baseUrl}/__fixture__.html`);

    const metrics = await page.evaluate(({ html, graph }) => {
      const host = document.getElementById('md-host');
      host.innerHTML = html;
      const { renderDocumentMentions, renderPathMentions, setTermTipNav, termTapExpand } = window.__testHooks;
      setTermTipNav(() => {});
      host.addEventListener('click', (e) => {
        const a = e.target.closest('a.nf-term');
        if (a) { e.preventDefault(); termTapExpand(a, host); }
      });
      renderPathMentions(host, graph, 'stand', 'D:/stand/stand/.stand/docs/current.md');
      renderDocumentMentions(host, graph, 'stand', 'D:/stand/stand/.stand/docs/current.md');
      return {
        codePathCount: host.querySelectorAll('.nf-code-path').length,
        overflow: document.documentElement.scrollWidth > window.innerWidth,
      };
    }, { html: SAMPLE_HTML, graph: SAMPLE_GRAPH });

    expect(metrics.codePathCount).toBe(0);
    expect(metrics.overflow).toBe(false);

    // Light mode card on 390px: reveal button must be hidden
    await page.locator('a.nf-term', { hasText: 'UniqueDoc' }).click();
    const card = page.locator('.document-term-card');
    await expect(card).toBeVisible();
    await expect(card.locator('.document-term-reveal')).toBeHidden();
    const box = await card.boundingBox();
    expect(box.width).toBeLessThanOrEqual(390);

    await page.screenshot({ path: path.join(EVIDENCE_DIR, 'mobile-390-light-card.png') });

    // Close card by clicking blank space, switch to dark theme, verify zero overflow & plain code paths
    await page.mouse.click(10, 10);
    await expect(card).toBeHidden();
    await page.evaluate(() => document.documentElement.setAttribute('data-theme', 'dark'));
    const darkOverflow = await page.evaluate(() => document.documentElement.scrollWidth > window.innerWidth);
    expect(darkOverflow).toBe(false);

    await page.screenshot({ path: path.join(EVIDENCE_DIR, 'mobile-390-dark-plain-paths.png') });
  });
});
