import { test, expect } from '@playwright/test';
import { createServer } from 'node:http';
import { readFile, mkdir } from 'node:fs/promises';
import { join, dirname, extname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { openHubPage } from './_mobile-dock-nav.mjs';

const HERE = dirname(fileURLToPath(import.meta.url));
const WEB = resolve(process.env.PLUGINS_SPEC_WEB || join(HERE, '..', 'src', 'main', 'resources', 'web'));
const EVIDENCE_DIR = resolve(HERE, '..', '..', '..', 'tmp', 'task-4500-1c5fb696', 'evidence');
const PORT = 8187;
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

function makePlugin(name, version, builtin, over = {}) {
  return {
    name,
    version,
    description: `${builtin ? 'Built-in' : 'Local'} plugin ${name}`,
    builtin,
    type: 'project',
    projects: [],
    scope: 'general',
    author: builtin ? 'Stand' : 'Local',
    digest: 'a'.repeat(64),
    fileCount: 4,
    trusted: true,
    blocked: false,
    contentChanged: false,
    dispatch: { enabled: true, authorEnabled: true, transitionActive: false, reason: '' },
    skills: [{ id: `${name}/core`, description: 'Core skill', preview: 'body' }],
    mcpServers: [],
    toolsExtension: [],
    engineTools: [],
    warnings: [],
    ...over,
  };
}

const MOCK_PLUGINS = [
  makePlugin('visual-report', '2.0.3', true),
  makePlugin('browser-use', '2.0.1', true),
  makePlugin('design-spec', '1.0.2', true),
  makePlugin('kai-research', '1.3.5', false),
  makePlugin('pscube-sim', '1.1.2', false),
];

async function setupPage(page, { colorScheme, locale = 'zh-CN', viewport }) {
  await page.setViewportSize(viewport);
  await page.emulateMedia({ colorScheme });
  await page.addInitScript(({ scheme, loc }) => {
    localStorage.setItem('nebflow_token', 't');
    localStorage.setItem('neblink_token', 't');
    localStorage.setItem('stand_locale', loc);
    localStorage.setItem('stand_theme', scheme);
  }, { scheme: colorScheme, loc: locale });

  await page.route('**/api/**', r => r.fulfill({ json: {} }));
  await page.route('**/api/plugins/updates', r => r.fulfill({ json: { sources: [], updatable: 0 } }));
  await page.route('**/api/plugins', r => r.fulfill({ json: { plugins: MOCK_PLUGINS, rejected: [] } }));
  await page.route('**/api/agents', r => r.fulfill({ json: { agents: [] } }));
  await page.routeWebSocket(/\/ws/, ws => {
    ws.onMessage(raw => {
      let m; try { m = JSON.parse(raw); } catch { return; }
      if (m.type === 'getHistory') ws.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0 }));
    });
    ws.send(JSON.stringify({ type: 'configData', configured: true, onboarding: 'done', models: [], defaults: {} }));
    ws.send(JSON.stringify({ type: 'sessionList', sessions: [], activeId: null, folders: [] }));
    ws.send(JSON.stringify({ type: 'serverConfig', mcpServers: [], streamTimeoutMs: 60000, version: 'test', thinking: {}, workSchedule: {}, tools: [] }));
  });

  await page.goto(base + '/index.html');
  if (viewport.width >= 768) {
    await page.waitForSelector('#activity-bar', { timeout: 15000 });
    await page.evaluate(async () => {
      const p = await import('/js/plugins.js');
      if (typeof p.openPlugins === 'function') p.openPlugins();
      const c = await import('/js/canvas.js');
      if (!c.isCanvasOpen()) c.openCanvas();
      if (c.hasTab('plugins')) c.setActiveTab('plugins');
    });
    await page.waitForFunction(() => (document.getElementById('plugins-content')?.clientWidth || 0) >= 300, { timeout: 10000 });
  } else {
    await openHubPage(page, 'plugins');
  }
  await page.waitForSelector('#plugins-content .plugins-card[data-plugin="visual-report"]', { state: 'visible', timeout: 15000 });
}

async function assertBadgesAndGeometry(page) {
  const builtinText = await page.evaluate(() => import('/js/i18n.js').then(m => m.t('plugins.builtin')));
  const report = await page.evaluate((expectedText) => {
    const results = [];
    for (const card of document.querySelectorAll('#plugins-content .plugins-card[data-plugin]')) {
      const name = card.getAttribute('data-plugin');
      const pill = card.querySelector('[data-plugin-builtin-pill]');
      const head = card.querySelector('.plugins-card-head');
      const headRect = head?.getBoundingClientRect();
      const pillRect = pill?.getBoundingClientRect();
      results.push({
        name,
        hasPill: !!pill,
        pillText: pill?.textContent?.trim() || null,
        matchesExpected: pill ? pill.textContent.trim() === expectedText : false,
        headScrollW: head?.scrollWidth || 0,
        headClientW: head?.clientWidth || 0,
        noOverflowX: head ? head.scrollWidth <= head.clientWidth + 1 : false,
        pillWithinHead: pillRect && headRect
          ? pillRect.right <= headRect.right + 1 && pillRect.left >= headRect.left - 1
          : true,
      });
    }
    const content = document.getElementById('plugins-content');
    return {
      cards: results,
      contentScrollW: content?.scrollWidth || 0,
      contentClientW: content?.clientWidth || 0,
      panelNoOverflowX: content ? content.clientWidth > 0 && content.scrollWidth <= content.clientWidth + 1 : false,
    };
  }, builtinText);

  expect(report.contentClientW).toBeGreaterThan(0);
  expect(report.contentScrollW).toBeLessThanOrEqual(report.contentClientW + 1);
  for (const c of report.cards) {
    const isBuiltin = ['visual-report', 'browser-use', 'design-spec'].includes(c.name);
    expect(c.hasPill).toBe(isBuiltin);
    if (isBuiltin) {
      expect(c.matchesExpected).toBe(true);
    }
    expect(c.noOverflowX).toBe(true);
    expect(c.pillWithinHead).toBe(true);
  }
}

test.beforeAll(async () => {
  await mkdir(EVIDENCE_DIR, { recursive: true });
  server = await startServer();
});

test.afterAll(async () => {
  server?.close();
});

test('builtin plugin badge renders cleanly across desktop light, desktop dark, and mobile', async ({ page }) => {
  const errors = [];
  page.on('pageerror', e => errors.push(String(e)));

  // 1. Desktop Light
  await setupPage(page, { colorScheme: 'light', viewport: { width: 1280, height: 800 } });
  await page.evaluate(() => document.documentElement.setAttribute('data-theme', 'light'));
  await assertBadgesAndGeometry(page);
  await page.locator('#plugins-content').screenshot({
    path: join(EVIDENCE_DIR, 'plugins-builtin-desktop-light.png'),
  });

  // 2. Desktop Dark
  await setupPage(page, { colorScheme: 'dark', viewport: { width: 1280, height: 800 } });
  await page.evaluate(() => document.documentElement.setAttribute('data-theme', 'dark'));
  await assertBadgesAndGeometry(page);
  await page.locator('#plugins-content').screenshot({
    path: join(EVIDENCE_DIR, 'plugins-builtin-desktop-dark.png'),
  });

  // 3. Mobile
  await setupPage(page, { colorScheme: 'dark', viewport: { width: 390, height: 844 } });
  await page.evaluate(() => document.documentElement.setAttribute('data-theme', 'dark'));
  await assertBadgesAndGeometry(page);
  await page.locator('#plugins-content').screenshot({
    path: join(EVIDENCE_DIR, 'plugins-builtin-mobile.png'),
  });

  expect(errors).toEqual([]);
});
