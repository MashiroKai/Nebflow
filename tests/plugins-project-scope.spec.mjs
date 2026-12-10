import { test, expect } from '@playwright/test';
import { createServer } from 'node:http';
import { readFile, mkdir } from 'node:fs/promises';
import { join, dirname, extname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const WEB = resolve(join(HERE, '..', 'src', 'main', 'resources', 'web'));
const EVIDENCE_DIR = resolve(HERE, '..', '..', '..', 'tmp', 'plugin-project-scope-20261207', 'evidence');
const PORT = 8184;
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

const MOCK_AGENTS = {
  agents: [{ name: 'Nebula', displayName: 'Nebula', description: 'orchestrator', category: 'standalone', layer: 'global' }],
};
const MOCK_PROJECTS = {
  projects: [{ name: 'stand' }, { name: 'alpha' }, { name: 'beta' }],
  unmounted: [],
};

function makeManifest(name, overrides = {}) {
  const projects = overrides.projects || [];
  const type = overrides.type || 'project';
  const scope = type === 'bot' ? 'bot' : (projects.length ? 'project' : 'general');
  return {
    name,
    version: '1.0.0',
    description: `${name} plugin description`,
    type,
    projects,
    scope,
    author: 'stand-team',
    trusted: true,
    blocked: false,
    contentChanged: false,
    trust: { status: 'trusted', approvedAt: 1700000000000, digest: 'abc' },
    dispatch: { enabled: true, authorEnabled: true, transitionActive: false, reason: '' },
    skills: [{ id: `${name}/main`, description: `Main skill for ${name}`, preview: 'body' }],
    mcpServers: [],
    toolsExtension: [],
    engineTools: [],
    warnings: [],
    flags: [],
    changeSummary: { kind: 'unchanged' },
    ...overrides,
  };
}

let registry;
let putRequests = [];

test.beforeAll(async () => {
  await mkdir(EVIDENCE_DIR, { recursive: true });
  server = await startServer();
});

test.afterAll(async () => {
  await new Promise((r) => server.close(r));
});

test.beforeEach(() => {
  putRequests = [];
  registry = {
    plugins: [
      makeManifest('bot-helper', {
        type: 'bot',
        scope: 'bot',
        projects: [],
        bot: { prompt: 'Checklist bot', capabilities: ['triage', 'checklist'] },
      }),
      makeManifest('general-helper', { projects: [] }),
      makeManifest('scoped-helper', { projects: ['stand'] }),
    ],
    rejected: [],
  };
});

async function setupRoutes(page, colorScheme = 'dark') {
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
  await page.route('**/api/agents', r => r.fulfill({ json: MOCK_AGENTS }));
  await page.route('**/api/projects', r => r.fulfill({ json: MOCK_PROJECTS }));
  await page.route('**/api/plugins/updates', r => r.fulfill({ json: { sources: [], updatable: 0 } }));
  await page.route('**/api/plugins', r => r.fulfill({ json: registry }));
  await page.route('**/api/plugins/*/projects', async (r) => {
    if (r.request().method() !== 'PUT') return r.fulfill({ status: 405, json: {} });
    const name = decodeURIComponent(r.request().url().match(/plugins\/([^/]+)\/projects/)?.[1] || '');
    const body = r.request().postDataJSON();
    const projects = Array.isArray(body?.projects) ? body.projects : [];
    putRequests.push({ name, projects });
    const scope = projects.length ? 'project' : 'general';
    let updatedPlugin = null;
    registry.plugins = registry.plugins.map(p => {
      if (p.name === name) {
        updatedPlugin = { ...p, projects, scope };
        return updatedPlugin;
      }
      return p;
    });
    return r.fulfill({ json: { ok: true, name, projects, scope, plugin: updatedPlugin } });
  });
  await page.routeWebSocket(/\/ws/, ws => {
    ws.onMessage(raw => {
      let m; try { m = JSON.parse(raw); } catch { return; }
      if (m.type === 'getHistory') ws.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0 }));
    });
    ws.send(JSON.stringify({ type: 'configData', configured: true, onboarding: 'done', models: [], defaults: {} }));
    ws.send(JSON.stringify({ type: 'sessionList', sessions: [], activeId: null, folders: [] }));
    ws.send(JSON.stringify({ type: 'serverConfig', mcpServers: [], streamTimeoutMs: 60000, version: 'test', thinking: {}, workSchedule: {}, tools: [] }));
  });
}

async function openPluginsPanel(page) {
  await page.goto(base + '/index.html');
  await page.waitForSelector('#activity-bar', { timeout: 15000 });
  const visible = await page.locator('#plugins-content .plugins-card').count();
  if (!visible) {
    await page.locator('#agents-btn').click();
  }
  await page.waitForSelector('#plugins-content .plugins-card[data-plugin="bot-helper"]', { timeout: 10000 });
}

test('plugins panel renders Bot/General/Project tags, configures >1 projects, clears back to general, and captures light+dark screenshots', async ({ browser }) => {
  const context = await browser.newContext({ viewport: { width: 1280, height: 860 }, deviceScaleFactor: 1 });
  const page = await context.newPage();
  const pageErrors = [];
  page.on('pageerror', e => pageErrors.push(e.message));

  await setupRoutes(page, 'dark');
  await openPluginsPanel(page);

  const botCard = page.locator('.plugins-card[data-plugin="bot-helper"]');
  const genCard = page.locator('.plugins-card[data-plugin="general-helper"]');
  const scopedCard = page.locator('.plugins-card[data-plugin="scoped-helper"]');

  await expect(botCard.locator('[data-plugin-scope-pill="bot"]')).toBeVisible();
  await expect(genCard.locator('[data-plugin-scope-pill="general"]')).toBeVisible();
  await expect(scopedCard.locator('[data-plugin-scope-pill="project"]')).toContainText('stand');

  // Bot plugin has no project configurator
  await botCard.locator('[data-plugin-item]').click();
  await expect(botCard.locator('[data-plugin-projects]')).toHaveCount(0);

  // Expand general-helper and assign >1 projects: stand + alpha
  await genCard.locator('[data-plugin-item]').click();
  const genScopeBox = genCard.locator('[data-plugin-projects="general-helper"]');
  await expect(genScopeBox).toBeVisible();
  await genScopeBox.locator('.stand-select-trigger').click();
  await page.locator('.stand-select-menu .stand-select-item[data-value="stand"]').click();
  await page.locator('.stand-select-menu .stand-select-item[data-value="alpha"]').click();
  await page.keyboard.press('Escape');
  await genScopeBox.locator('[data-plugin-projects-save]').click();

  await expect.poll(() => putRequests.length).toBe(1);
  expect(putRequests[0]).toEqual({ name: 'general-helper', projects: ['stand', 'alpha'] });
  await expect(genCard.locator('[data-plugin-scope-pill="project"]')).toContainText('stand, alpha');

  // Dark mode screenshot with expanded project configurator
  await page.screenshot({ path: join(EVIDENCE_DIR, 'plugins-project-scope-dark.png') });

  // Clear scoped-helper back to general
  await scopedCard.locator('[data-plugin-item]').click();
  await scopedCard.locator('[data-plugin-projects-clear="scoped-helper"]').click();
  await expect.poll(() => putRequests.length).toBe(2);
  expect(putRequests[1]).toEqual({ name: 'scoped-helper', projects: [] });
  await expect(scopedCard.locator('[data-plugin-scope-pill="general"]')).toBeVisible();

  await context.close();

  // Light mode verification & screenshot
  const lightCtx = await browser.newContext({ viewport: { width: 1280, height: 860 }, deviceScaleFactor: 1 });
  const lightPage = await lightCtx.newPage();
  lightPage.on('pageerror', e => pageErrors.push(e.message));
  await setupRoutes(lightPage, 'light');
  await openPluginsPanel(lightPage);
  await lightPage.locator('.plugins-card[data-plugin="scoped-helper"] [data-plugin-item]').click();
  await expect(lightPage.locator('.plugins-card[data-plugin="scoped-helper"] [data-plugin-projects]')).toBeVisible();
  await lightPage.screenshot({ path: join(EVIDENCE_DIR, 'plugins-project-scope-light.png') });
  await lightCtx.close();

  expect(pageErrors).toEqual([]);
});
