import { test, expect } from '@playwright/test';
import { createServer } from 'node:http';
import { readFile, mkdir } from 'node:fs/promises';
import { join, dirname, extname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const WEB = resolve(join(HERE, '..', 'src', 'main', 'resources', 'web'));
const EVIDENCE_DIR = resolve(HERE, '..', '..', '..', 'tmp', 'feat-selector-style-standard-and-gate-20261210', 'evidence');
const PORT = 8196;
const MIME = { '.js': 'text/javascript', '.css': 'text/css', '.html': 'text/html', '.svg': 'image/svg+xml' };

function startServer() {
  return new Promise((resolveDone) => {
    const server = createServer(async (req, res) => {
      try {
        let p = decodeURIComponent(new URL(req.url, 'http://x').pathname);
        if (p === '/') p = '/index.html';
        const file = resolve(join(WEB, p));
        if (!file.startsWith(WEB)) { res.writeHead(403); res.end(); return; }
        const data = await readFile(file);
        res.writeHead(200, { 'content-type': MIME[extname(file)] || 'application/octet-stream' });
        res.end(data);
      } catch {
        res.writeHead(404); res.end('not found');
      }
    });
    server.listen(PORT, '127.0.0.1', () => resolveDone(server));
  });
}

let server;
const base = `http://127.0.0.1:${PORT}`;

const MOCK_MODELS = [
  { ref: 'IricalGemini/gemini-4-neon', provider: 'IricalGemini', model: 'gemini-4-neon', available: true },
  { ref: 'IricalGemini/gemini-4-hydrogen', provider: 'IricalGemini', model: 'gemini-4-hydrogen', available: true },
  { ref: 'OpenAI/gpt-5', provider: 'OpenAI', model: 'gpt-5', available: true },
];

const MOCK_PLUGINS = {
  plugins: [
    {
      name: 'general-helper',
      version: '1.0.0',
      description: 'General helper plugin',
      type: 'project',
      projects: ['stand'],
      scope: 'project',
      author: 'stand-team',
      trusted: true,
      blocked: false,
      contentChanged: false,
      trust: { status: 'trusted', approvedAt: 1700000000000, digest: 'abc' },
      dispatch: { enabled: true, authorEnabled: true, transitionActive: false, reason: '' },
      skills: [{ id: 'general-helper/main', description: 'Main skill', preview: 'body' }],
      mcpServers: [],
      toolsExtension: [],
      engineTools: [],
      warnings: [],
      flags: [],
      changeSummary: { kind: 'unchanged' },
    },
  ],
  rejected: [],
};

async function setupRoutes(page, colorScheme) {
  await page.emulateMedia({ colorScheme });
  await page.addInitScript((scheme) => {
    localStorage.setItem('stand_token', 't');
    localStorage.setItem('nebflow_token', 't');
    localStorage.setItem('neblink_token', 't');
    localStorage.setItem('stand_theme', scheme);
    localStorage.setItem('nebflow_theme', scheme);
    localStorage.setItem('stand_locale', 'zh-CN');
    localStorage.setItem('nebflow_locale', 'zh-CN');
  }, colorScheme);

  await page.route('**/api/**', r => r.fulfill({ json: {} }));
  await page.route('**/api/agents', r => r.fulfill({ json: { agents: [{ name: 'Nebula', displayName: 'Nebula', category: 'standalone', layer: 'global' }] } }));
  await page.route('**/api/projects', r => r.fulfill({ json: { projects: [{ name: 'stand' }, { name: 'alpha' }, { name: 'beta' }], unmounted: [] } }));
  await page.route('**/api/plugins/updates', r => r.fulfill({ json: { sources: [], updatable: 0 } }));
  await page.route('**/api/plugins', r => r.fulfill({ json: MOCK_PLUGINS }));
  await page.routeWebSocket(/\/ws/, ws => {
    ws.onMessage(raw => {
      let m; try { m = JSON.parse(raw); } catch { return; }
      if (m.type === 'getHistory') ws.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0 }));
      if (m.type === 'getModelOptions') ws.send(JSON.stringify({ type: 'modelOptions', sessionId: m.sessionId, models: MOCK_MODELS }));
    });
    ws.send(JSON.stringify({ type: 'configData', configured: true, onboarding: 'done', models: MOCK_MODELS, defaults: {} }));
    ws.send(JSON.stringify({ type: 'sessionList', sessions: [{ id: 's1', name: 'Main', active: true }], activeId: 's1', folders: [] }));
    ws.send(JSON.stringify({ type: 'modelOptions', sessionId: 's1', models: MOCK_MODELS }));
    ws.send(JSON.stringify({ type: 'serverConfig', mcpServers: [], streamTimeoutMs: 60000, version: 'test', thinking: {}, workSchedule: {}, tools: [] }));
  });
}

async function assertSolidOpaqueAndZeroOverflow(page, menuSelector) {
  const info = await page.locator(menuSelector).evaluate((el) => {
    const cs = getComputedStyle(el);
    const rect = el.getBoundingClientRect();
    return {
      bg: cs.backgroundColor,
      backdrop: cs.backdropFilter || cs.webkitBackdropFilter || 'none',
      rect: { left: rect.left, right: rect.right, top: rect.top, bottom: rect.bottom, width: rect.width },
      innerWidth: window.innerWidth,
      scrollWidth: document.documentElement.scrollWidth,
    };
  });
  // rgb(r, g, b) means alpha === 1 (solid opaque)
  expect(info.bg).toMatch(/^rgb\(\d+,\s*\d+,\s*\d+\)$/);
  expect(info.backdrop).toBe('none');
  expect(info.rect.left).toBeGreaterThanOrEqual(0);
  expect(info.rect.right).toBeLessThanOrEqual(info.innerWidth + 1);
  expect(info.scrollWidth).toBeLessThanOrEqual(info.innerWidth + 1);
}

test.beforeAll(async () => {
  await mkdir(EVIDENCE_DIR, { recursive: true });
  server = await startServer();
});

test.afterAll(async () => {
  await new Promise((r) => server.close(r));
});

test('desktop dark & light + mobile dark verify single-select, multi-level select, and multi-select', async ({ browser }) => {
  // 1. Desktop Dark (1440x900)
  const dCtx = await browser.newContext({ viewport: { width: 1440, height: 900 }, deviceScaleFactor: 1 });
  const dPage = await dCtx.newPage();
  await setupRoutes(dPage, 'dark');
  await dPage.goto(base + '/index.html');
  await dPage.waitForSelector('#composer-think-chip', { timeout: 15000 });

  // Single-select: Composer Think
  await dPage.locator('#composer-think-chip').click();
  await expect(dPage.locator('#composer-think-menu')).toBeVisible();
  await assertSolidOpaqueAndZeroOverflow(dPage, '#composer-think-menu');
  await dPage.screenshot({ path: join(EVIDENCE_DIR, '01-desktop-dark-single-composer.png') });
  await dPage.keyboard.press('Escape');

  // Multi-level select: Composer Model
  await dPage.locator('#composer-model-chip').click();
  await expect(dPage.locator('#composer-model-menu')).toBeVisible();
  await assertSolidOpaqueAndZeroOverflow(dPage, '#composer-model-menu');
  await dPage.locator('#composer-model-menu .composer-model-item').first().click();
  await expect(dPage.locator('#composer-model-menu .composer-model-back')).toBeVisible();
  await assertSolidOpaqueAndZeroOverflow(dPage, '#composer-model-menu');
  await dPage.screenshot({ path: join(EVIDENCE_DIR, '02-desktop-dark-multilevel-composer.png') });
  await dPage.keyboard.press('Escape');

  // Multi-select: Plugins project scope (Bot project picker style)
  if (!(await dPage.locator('#plugins-content .plugins-card').count())) {
    await dPage.locator('#agents-btn').click();
  }
  await dPage.waitForSelector('.plugins-card[data-plugin="general-helper"]', { timeout: 10000 });
  await dPage.locator('.plugins-card[data-plugin="general-helper"] [data-plugin-item]').click();
  await dPage.locator('.plugins-project-picker .stand-select-trigger').click();
  await expect(dPage.locator('.stand-select-menu')).toBeVisible();
  expect(await dPage.locator('.stand-select-menu input[type="checkbox"]').count()).toBe(0);
  await assertSolidOpaqueAndZeroOverflow(dPage, '.stand-select-menu');
  await dPage.screenshot({ path: join(EVIDENCE_DIR, '03-desktop-dark-multiselect.png') });
  await dCtx.close();

  // 2. Desktop Light (1440x900)
  const lCtx = await browser.newContext({ viewport: { width: 1440, height: 900 }, deviceScaleFactor: 1 });
  const lPage = await lCtx.newPage();
  await setupRoutes(lPage, 'light');
  await lPage.goto(base + '/index.html');
  await lPage.waitForSelector('#composer-think-chip', { timeout: 15000 });
  await lPage.locator('#composer-think-chip').click();
  await expect(lPage.locator('#composer-think-menu')).toBeVisible();
  await assertSolidOpaqueAndZeroOverflow(lPage, '#composer-think-menu');
  await lPage.screenshot({ path: join(EVIDENCE_DIR, '04-desktop-light-single-composer.png') });
  await lPage.keyboard.press('Escape');

  if (!(await lPage.locator('#plugins-content .plugins-card').count())) {
    await lPage.locator('#agents-btn').click();
  }
  await lPage.waitForSelector('.plugins-card[data-plugin="general-helper"]', { timeout: 10000 });
  await lPage.locator('.plugins-card[data-plugin="general-helper"] [data-plugin-item]').click();
  await lPage.locator('.plugins-project-picker .stand-select-trigger').click();
  await expect(lPage.locator('.stand-select-menu')).toBeVisible();
  await assertSolidOpaqueAndZeroOverflow(lPage, '.stand-select-menu');
  await lPage.screenshot({ path: join(EVIDENCE_DIR, '05-desktop-light-multiselect.png') });
  await lCtx.close();

  // 3. Mobile Dark (390x844)
  const mCtx = await browser.newContext({ viewport: { width: 390, height: 844 }, deviceScaleFactor: 2, isMobile: true, hasTouch: true });
  const mPage = await mCtx.newPage();
  await setupRoutes(mPage, 'dark');
  await mPage.goto(base + '/index.html');
  await mPage.waitForSelector('#nf-boot-gate[data-state="ready"]', { timeout: 15000 });
  await mPage.getByRole('button', { name: '发起临时会话' }).click();
  await mPage.waitForSelector('#composer-think-chip', { timeout: 15000 });
  await mPage.locator('#composer-think-chip').click();
  await expect(mPage.locator('#composer-think-menu')).toBeVisible();
  await assertSolidOpaqueAndZeroOverflow(mPage, '#composer-think-menu');
  await mPage.screenshot({ path: join(EVIDENCE_DIR, '06-mobile-dark-single-composer.png') });
  await mPage.keyboard.press('Escape');

  // Mobile Multi-select: open Workspace -> Plugins -> general-helper
  await mPage.locator('.mobile-back-btn').first().click().catch(() => {});
  await mPage.getByRole('tab', { name: '工作台' }).click();
  await mPage.getByRole('button', { name: /插件/ }).first().click();
  await mPage.waitForSelector('.plugins-card[data-plugin="general-helper"]', { timeout: 10000 });
  await mPage.locator('.plugins-card[data-plugin="general-helper"] [data-plugin-item]').click();
  await mPage.locator('.plugins-project-picker .stand-select-trigger').click();
  await expect(mPage.locator('.stand-select-menu')).toBeVisible();
  await assertSolidOpaqueAndZeroOverflow(mPage, '.stand-select-menu');
  await mPage.screenshot({ path: join(EVIDENCE_DIR, '07-mobile-dark-multiselect.png') });
  await mCtx.close();
});
