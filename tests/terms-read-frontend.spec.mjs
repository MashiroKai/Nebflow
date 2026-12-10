import { test, expect } from '@playwright/test';
import http from 'node:http';
import fs from 'node:fs';
import path from 'node:path';

const WEB_ROOT = path.resolve(import.meta.dirname, '../src/main/resources/web');
const EVIDENCE_DIR = path.resolve(
  import.meta.dirname.includes(`${path.sep}.stand${path.sep}worktrees${path.sep}`)
    ? path.resolve(import.meta.dirname, '../../../tmp/terms-read-frontend-20261209/evidence')
    : path.resolve(import.meta.dirname, '../.stand/tmp/terms-read-frontend-20261209/evidence')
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
    if (urlPath === '/__terms_fixture__.html') {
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
    #doc-host { max-width: 720px; padding: 24px; line-height: 1.75; }
  </style>
</head>
<body>
  <main id="doc-host" class="markdown-body">
    <h1>词条读侧双端验收样本</h1>
    <p>系统内置 <a href="#" class="nf-wikilink nf-wikilink-term" data-wiki-term-kind="term" data-wiki-target="GCR" data-wiki-project="stand">GCR</a> 与 <a href="#" class="nf-wikilink nf-wikilink-term" data-wiki-term-kind="fallback" data-wiki-target="FallbackOnly" data-wiki-project="stand">FallbackOnly</a> 两个入口，用于验证派生库优先、缓存与回退链。</p>
  </main>
  <script type="module">
    import { setTermTipNav, termTapExpand } from '/js/termTip.js';
    import { openTermSearch, clearTermSearchCache } from '/js/termSearch.js';
    const host = document.getElementById('doc-host');
    setTermTipNav(() => {});
    host.addEventListener('click', (e) => {
      const a = e.target.closest('a.nf-wikilink-term');
      if (a) { e.preventDefault(); termTapExpand(a, host); }
    });
    window.__termsTest = { openTermSearch, clearTermSearchCache };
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

const TERMS_FIXTURE = [
  {
    id: 1,
    name: 'GCR（银河宇宙线）',
    aliases: ['银河宇宙线', 'Galactic Cosmic Rays'],
    project: 'stand',
    rel: 'glossary.md',
    anchor: 'gcr',
    line: 12,
    definition: '来自银河系的高能粒子流，用于测试词条派生库检索、别名匹配与引用溯源跳转。',
    source: 'glossary',
    tags: { project: ['stand'], topic: ['term-index'], extra: ['ctx/engine'] },
    ref_count: 2,
    updated_at: '2026-12-09T12:00:00',
    doc: { project: 'stand', rel: 'glossary.md', abs_path: '/secret/abs/glossary.md', title: '词汇表', doc_type: 'glossary', status: 'current' },
  },
  {
    id: 2,
    name: 'TermIndex',
    aliases: ['词条索引'],
    project: 'stand',
    rel: 'architecture.md',
    anchor: 'term-index',
    line: 24,
    definition: '由 tools/stand-terms 重建的只读 SQLite 派生库。',
    source: 'doc',
    tags: { project: ['stand'], topic: ['architecture'], extra: [] },
    ref_count: 1,
    updated_at: '2026-12-09T12:00:00',
    doc: { project: 'stand', rel: 'architecture.md', abs_path: '/secret/abs/architecture.md', title: '架构', doc_type: 'design', status: 'current' },
  },
  {
    id: 3,
    name: 'DocSummaryTerm',
    aliases: [],
    project: 'stand',
    rel: 'notes.md',
    anchor: 'doc-summary',
    line: 1,
    definition: '仅在开启 include_summaries=1 时返回的文档提要词条。',
    source: 'document_summary',
    tags: { project: ['stand'], topic: ['summary'], extra: [] },
    ref_count: 0,
    updated_at: '2026-12-09T12:00:00',
    doc: { project: 'stand', rel: 'notes.md', abs_path: '/secret/abs/notes.md', title: '笔记', doc_type: 'note', status: 'current' },
  },
];

async function setupTermsMocks(page, { offline = false } = {}) {
  const calls = { lookup: [], terms: [], stats: 0, preflight: [] };
  await page.route('**/api/wiki/**', async (route) => {
    const reqUrl = new URL(route.request().url());
    const pathname = reqUrl.pathname;
    if (pathname === '/api/wiki/terms/stats') {
      calls.stats++;
      if (offline) return route.fulfill({ json: { available: false, error: 'missing db' } });
      return route.fulfill({
        json: {
          available: true,
          last_rebuild: '2026-12-09T22:00:00',
          documents: 2,
          terms: 3,
          projects: [{ project: 'stand', documents: 2 }],
        },
      });
    }
    if (pathname === '/api/wiki/terms/lookup') {
      const name = reqUrl.searchParams.get('name') || '';
      calls.lookup.push(name);
      if (offline) return route.fulfill({ json: { available: false, results: [] } });
      if (name.toLowerCase() === 'gcr' || name.includes('GCR')) {
        return route.fulfill({
          json: {
            available: true,
            name,
            count: 1,
            results: [{
              ...TERMS_FIXTURE[0],
              refs: [
                { from_rel: 'index.md', line: 18, raw: '参见 [[GCR]] 的粒子通量说明', resolved: true },
                { from_rel: 'architecture.md', line: 42, raw: '参考 [[GCR]]', resolved: true },
              ],
            }],
          },
        });
      }
      return route.fulfill({ status: 404, json: { available: true, results: [] } });
    }
    if (pathname === '/api/wiki/terms') {
      const q = (reqUrl.searchParams.get('q') || '').trim().toLowerCase();
      const project = (reqUrl.searchParams.get('project') || '').trim();
      const topic = (reqUrl.searchParams.get('topic') || '').trim();
      const includeSummaries = reqUrl.searchParams.get('include_summaries') === '1';
      calls.terms.push({ q, project, topic, includeSummaries });
      if (offline) return route.fulfill({ json: { available: false, total: 0, shown: 0, terms: [] } });
      const filtered = TERMS_FIXTURE.filter((item) => {
        if (!includeSummaries && item.source === 'document_summary') return false;
        if (project && !(item.tags.project || []).includes(project)) return false;
        if (topic && !(item.tags.topic || []).includes(topic)) return false;
        if (q) {
          const hay = [item.name, ...(item.aliases || []), item.definition].join(' ').toLowerCase();
          if (!hay.includes(q)) return false;
        }
        return true;
      });
      return route.fulfill({ json: { available: true, total: filtered.length, shown: filtered.length, terms: filtered } });
    }
    if (pathname === '/api/wiki/term') {
      return route.fulfill({ status: 404, json: { found: false } });
    }
    if (pathname === '/api/wiki/source/check') {
      const body = route.request().postDataJSON() || {};
      calls.preflight.push(body);
      return route.fulfill({
        json: { status: 'allowed', allowed: true, canReveal: true, project: 'stand', resolvedPath: `D:/stand/stand/.stand/docs/${body.rel || 'glossary.md'}` },
      });
    }
    return route.fulfill({ status: 404, json: {} });
  });
  return calls;
}

test.describe('terms-read-frontend Batch D-2 dual-viewport', () => {
  let srv;

  test.beforeAll(async () => {
    fs.mkdirSync(EVIDENCE_DIR, { recursive: true });
    srv = await startWebServer();
  });

  test.afterAll(async () => {
    await new Promise((r) => srv.server.close(r));
  });

  test('desktop 1440x900: preview card cache/fallback + term search/filter/detail/refs in light & dark', async ({ page }) => {
    await page.setViewportSize({ width: 1440, height: 900 });
    const calls = await setupTermsMocks(page);
    await page.goto(`${srv.baseUrl}/__terms_fixture__.html`);

    // Hover must not trigger lookup
    const gcrLink = page.locator('a.nf-wikilink-term', { hasText: 'GCR' });
    await gcrLink.hover();
    expect(calls.lookup.length).toBe(0);

    // Click opens solid opaque card with definition & aliases
    await gcrLink.click();
    const card = page.locator('.document-term-card');
    await expect(card).toBeVisible();
    await expect(card.locator('.document-term-summary')).toContainText('高能粒子流');

    const cardGeom = await page.evaluate(() => {
      const c = document.querySelector('.document-term-card');
      const a = document.querySelector('a.nf-wikilink-term');
      const cb = c.getBoundingClientRect();
      const ab = a.getBoundingClientRect();
      const overlapX = Math.max(0, Math.min(cb.right, ab.right) - Math.max(cb.left, ab.left));
      const overlapY = Math.max(0, Math.min(cb.bottom, ab.bottom) - Math.max(cb.top, ab.top));
      return {
        bg: getComputedStyle(c).backgroundColor,
        overlap: overlapX * overlapY,
        withinViewport: cb.left >= 16 && cb.right <= window.innerWidth - 16 && cb.top >= 16 && cb.bottom <= window.innerHeight - 16,
      };
    });
    expect(cardGeom.bg).not.toBe('rgba(0, 0, 0, 0)');
    expect(cardGeom.overlap).toBe(0);
    expect(cardGeom.withinViewport).toBe(true);
    expect(calls.lookup.length).toBe(1);

    await page.screenshot({ path: path.join(EVIDENCE_DIR, 'desktop-1440-light-term-card.png') });

    // Close and re-open: 5-min TTL cache prevents second lookup
    await expect(card.locator('.document-term-close')).toHaveCount(0);
    await page.mouse.click(10, 10);
    await expect(card).toBeHidden();
    await gcrLink.click();
    await expect(card).toBeVisible();
    await expect(card.locator('.document-term-summary')).toContainText('高能粒子流');
    expect(calls.lookup.length).toBe(1);
    await page.keyboard.press('Escape');
    await expect(card).toBeHidden();

    // Open term search modal on desktop 1440x900
    await page.evaluate(() => {
      window.__openedSources = [];
      window.__termsTest.openTermSearch({
        onOpenSource: (target) => window.__openedSources.push(target),
      });
    });

    const panel = page.locator('.nf-term-search-panel');
    await expect(panel).toBeVisible();
    // Default excludes document_summary -> 2 terms shown
    await expect(panel.locator('.nf-term-search-item')).toHaveCount(2);
    await expect(panel).not.toContainText('/secret/abs/');

    // Verify solid opaque panel background
    const panelBg = await panel.evaluate((el) => getComputedStyle(el).backgroundColor);
    expect(panelBg).not.toBe('rgba(0, 0, 0, 0)');

    await page.screenshot({ path: path.join(EVIDENCE_DIR, 'desktop-1440-light-term-search.png') });

    // Toggle include_summaries -> 3 terms shown
    await panel.locator('.nf-term-search-toggle input').check();
    await expect(panel.locator('.nf-term-search-item')).toHaveCount(3);

    // Search by definition text
    await panel.locator('.nf-term-search-input').fill('SQLite');
    await expect(panel.locator('.nf-term-search-item')).toHaveCount(1);
    await expect(panel.locator('.nf-term-search-item').first()).toContainText('TermIndex');

    // Clear search and select GCR to verify refs & dark theme
    await panel.locator('.nf-term-search-input').fill('');
    await expect(panel.locator('.nf-term-search-item')).toHaveCount(3);
    await panel.locator('.nf-term-search-item', { hasText: 'GCR' }).click();
    await expect(panel.locator('.nf-term-ref-item')).toHaveCount(2);

    await page.evaluate(() => document.documentElement.setAttribute('data-theme', 'dark'));
    await page.screenshot({ path: path.join(EVIDENCE_DIR, 'desktop-1440-dark-term-search.png') });

    // Click reference -> preflight + onOpenSource
    await panel.locator('.nf-term-ref-item').first().click();
    await expect(panel).toBeHidden();
    const opened = await page.evaluate(() => window.__openedSources);
    expect(opened.length).toBe(1);
    expect(opened[0].rel).toBe('index.md');
    expect(opened[0].line).toBe(18);
  });

  test('mobile 390x844: zero horizontal overflow, full-screen page nav & light/dark screenshots', async ({ page }) => {
    await page.setViewportSize({ width: 390, height: 844 });
    await setupTermsMocks(page);
    await page.goto(`${srv.baseUrl}/__terms_fixture__.html`);

    // Mobile term click preview
    await page.locator('a.nf-wikilink-term', { hasText: 'GCR' }).click();
    const card = page.locator('.document-term-card');
    await expect(card).toBeVisible();
    const mobileCardMetrics = await page.evaluate(() => {
      const c = document.querySelector('.document-term-card').getBoundingClientRect();
      return {
        width: c.width,
        closeCount: document.querySelectorAll('.document-term-close').length,
        overflow: document.documentElement.scrollWidth > window.innerWidth,
      };
    });
    expect(mobileCardMetrics.width).toBeLessThanOrEqual(360);
    expect(mobileCardMetrics.closeCount).toBe(0);
    expect(mobileCardMetrics.overflow).toBe(false);

    await page.screenshot({ path: path.join(EVIDENCE_DIR, 'mobile-390-light-term-card.png') });
    await page.mouse.click(10, 10);
    await expect(card).toBeHidden();

    // Open mobile full-screen Term Search page
    await page.evaluate(() => window.__termsTest.openTermSearch());
    const panel = page.locator('.nf-term-search-panel');
    await expect(panel).toBeVisible();
    await expect(panel).toHaveAttribute('data-view', 'list');

    const listBox = await panel.boundingBox();
    expect(listBox.width).toBe(390);
    expect(listBox.height).toBe(844);
    const listOverflow = await page.evaluate(() => document.documentElement.scrollWidth > window.innerWidth);
    expect(listOverflow).toBe(false);

    await page.screenshot({ path: path.join(EVIDENCE_DIR, 'mobile-390-light-term-search-list.png') });

    // Tap GCR -> transitions to full-screen detail view with Back button
    await panel.locator('.nf-term-search-item', { hasText: 'GCR' }).click();
    await expect(panel).toHaveAttribute('data-view', 'detail');
    await expect(panel.locator('.nf-term-search-back')).toBeVisible();
    await expect(panel.locator('.nf-term-ref-item')).toHaveCount(2);

    await page.evaluate(() => document.documentElement.setAttribute('data-theme', 'dark'));
    const detailOverflow = await page.evaluate(() => document.documentElement.scrollWidth > window.innerWidth);
    expect(detailOverflow).toBe(false);

    await page.screenshot({ path: path.join(EVIDENCE_DIR, 'mobile-390-dark-term-search-detail.png') });
  });

  test('degradation: offline term index shows explicit offline state without crashing', async ({ page }) => {
    await page.setViewportSize({ width: 1440, height: 900 });
    await setupTermsMocks(page, { offline: true });
    await page.goto(`${srv.baseUrl}/__terms_fixture__.html`);

    await page.evaluate(() => {
      window.__termsTest.clearTermSearchCache();
      window.__termsTest.openTermSearch();
    });
    const panel = page.locator('.nf-term-search-panel');
    await expect(panel).toBeVisible();
    await expect(panel.locator('.nf-term-search-status').first()).toContainText('不可用');
  });
});
