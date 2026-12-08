import { test, expect } from '@playwright/test';
import { createServer } from 'node:http';
import { readFile, writeFile, mkdir } from 'node:fs/promises';
import { join, dirname, extname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const WEB = resolve(join(HERE, '..', 'src', 'main', 'resources', 'web'));
const EVIDENCE_DIR = resolve(HERE, '..', '..', '..', 'tmp', 'perf-projects-plugins-load-speed-20261208', 'evidence');
const PORT = 8197;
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
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

function makeManifest(name, overrides = {}) {
  return {
    name,
    version: '1.0.0',
    description: `${name} description`,
    type: 'project',
    projects: [],
    scope: 'general',
    author: 'stand-team',
    trusted: true,
    blocked: false,
    contentChanged: false,
    trust: { status: 'trusted', approvedAt: 1700000000000, digest: 'abc' },
    dispatch: { enabled: true, authorEnabled: true, transitionActive: false, reason: '' },
    skills: [{ id: `${name}/main`, description: `Skill for ${name}`, preview: 'body' }],
    mcpServers: [],
    toolsExtension: [],
    engineTools: [],
    warnings: [],
    flags: [],
    changeSummary: { kind: 'unchanged' },
    ...overrides,
  };
}

test.beforeAll(async () => {
  await mkdir(EVIDENCE_DIR, { recursive: true });
  server = await startServer();
});

test.afterAll(async () => {
  server.closeAllConnections?.();
  await new Promise((r) => server.close(r));
});

test('Projects & Plugins panels: non-blocking render, SWR instant second-open, and mutation invalidation', async ({ page }) => {
  const projectsState = {
    projects: [
      { name: 'stand', workspace: '/ws/stand', description: 'Initial desc', createdAt: 1700000000000, local: true },
      { name: 'alpha', workspace: '/ws/alpha', description: 'Alpha desc', createdAt: 1700000001000, local: true },
    ],
    unmounted: [],
  };
  const registryState = {
    plugins: [
      makeManifest('stand-dev'),
      makeManifest('visual-report'),
    ],
    rejected: [],
  };
  const updatesState = {
    sources: [
      {
        name: 'stand-dev',
        state: 'outdated',
        kind: 'git',
        source: 'git · origin/main',
        installedVersion: '1.0.0',
        remoteVersion: '1.1.0',
        updateAvailable: true,
        checkedAt: 1700000000,
        detail: '',
      },
    ],
    updatable: 1,
  };

  let projectsApiCalls = 0;
  let pluginsApiCalls = 0;
  let updatesApiCalls = 0;

  await page.emulateMedia({ colorScheme: 'dark' });
  await page.addInitScript(() => {
    localStorage.setItem('stand_token', 't');
    localStorage.setItem('nebflow_token', 't');
    localStorage.setItem('neblink_token', 't');
    localStorage.setItem('stand_theme', 'dark');
    localStorage.setItem('nebflow_theme', 'dark');
    localStorage.setItem('stand_locale', 'zh-CN');
    localStorage.setItem('nebflow_locale', 'zh-CN');
  });

  await page.route('**/api/**', (r) => r.fulfill({ json: {} }));
  await page.route('**/api/agents', (r) => r.fulfill({
    json: { agents: [{ name: 'Nebula', displayName: 'Nebula', description: 'orchestrator', category: 'standalone', layer: 'global' }] },
  }));
  await page.route('**/api/projects', async (r) => {
    projectsApiCalls++;
    await sleep(160);
    await r.fulfill({ json: projectsState });
  });
  await page.route('**/api/plugins/updates', async (r) => {
    updatesApiCalls++;
    await sleep(1400); // Simulate slow git ls-remote + clone
    await r.fulfill({ json: updatesState });
  });
  await page.route('**/api/plugins', async (r) => {
    pluginsApiCalls++;
    await sleep(160);
    await r.fulfill({ json: registryState });
  });
  await page.route('**/api/plugins/*/disable', async (r) => {
    const name = decodeURIComponent(r.request().url().match(/plugins\/([^/]+)\/disable/)?.[1] || '');
    registryState.plugins = registryState.plugins.map((p) => (
      p.name === name ? { ...p, dispatch: { ...p.dispatch, enabled: false, authorEnabled: false } } : p
    ));
    await r.fulfill({ json: { ok: true } });
  });
  await page.routeWebSocket(/\/ws/, (ws) => {
    ws.onMessage((raw) => {
      let m;
      try { m = JSON.parse(raw); } catch { return; }
      if (m.type === 'getHistory') {
        ws.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0 }));
      }
    });
    ws.send(JSON.stringify({ type: 'configData', configured: true, onboarding: 'done', models: [], defaults: {} }));
  });

  await page.goto(base);
  await page.waitForSelector('#projects-btn', { timeout: 10000 });

  // 1) Projects panel: Open (SWR/dedup ensures <= 1 call during open)
  const beforeProjCalls = projectsApiCalls;
  const projColdStart = Date.now();
  await page.click('#projects-btn');
  await page.waitForSelector('.project-card[data-project="stand"]', { timeout: 5000 });
  const projColdMs = Date.now() - projColdStart;
  expect(projectsApiCalls - beforeProjCalls).toBeLessThanOrEqual(1);

  // Close projects tab completely so DOM is destroyed
  await page.click('#projects-btn');
  await expect(page.locator('.project-card')).toHaveCount(0);

  // Update backend description to verify SWR background revalidation updates DOM
  projectsState.projects[0] = { ...projectsState.projects[0], description: 'Updated via SWR' };

  // 2) Projects panel: Warm SWR second open (0ms instant render before /api/projects returns)
  const projWarmStart = Date.now();
  await page.click('#projects-btn');
  await page.waitForSelector('.project-card[data-project="stand"]', { timeout: 1000 });
  const projWarmMs = Date.now() - projWarmStart;
  expect(projWarmMs).toBeLessThan(120); // Must render before the 160ms backend response!

  // Wait for SWR background revalidation to converge updated description
  await expect(page.locator('.project-card[data-project="stand"] [data-desc-value]')).toContainText('Updated via SWR', { timeout: 3000 });

  // 3) Plugins panel: Cold open (must NOT block on 1400ms /api/plugins/updates!)
  const plugColdStart = Date.now();
  await page.click('#agents-btn');
  await page.waitForSelector('.plugins-card[data-plugin="stand-dev"]', { timeout: 5000 });
  const plugColdMs = Date.now() - plugColdStart;
  expect(plugColdMs).toBeLessThan(900); // Rendered well before 1400ms updates API!

  // Once /api/plugins/updates resolves asynchronously, source row patches in-place (inside collapsed detail)
  await page.waitForSelector('.plugins-card[data-plugin="stand-dev"] .plugins-source-row[data-source-state="outdated"]', { state: 'attached', timeout: 5000 });

  // Close plugins tab completely so DOM is destroyed
  await page.click('#agents-btn');
  await expect(page.locator('.plugins-card')).toHaveCount(0);

  // 4) Plugins panel: Warm SWR second open
  const plugWarmStart = Date.now();
  await page.click('#agents-btn');
  await page.waitForSelector('.plugins-card[data-plugin="stand-dev"]', { timeout: 1000 });
  const plugWarmMs = Date.now() - plugWarmStart;
  expect(plugWarmMs).toBeLessThan(120); // Instant SWR render before 160ms /api/plugins!

  // 5) Mutation invalidation: disable dispatch on stand-dev and reopen
  await page.locator('.plugins-card[data-plugin="stand-dev"] [data-plugin-item]').click();
  const sw = page.locator('.plugins-card[data-plugin="stand-dev"] [data-plugin-dispatch]');
  await sw.click();
  await expect(sw).not.toHaveClass(/\bon\b/, { timeout: 3000 });

  const metrics = {
    projects: { coldMs: projColdMs, warmSwrMs: projWarmMs, apiCalls: projectsApiCalls },
    plugins: { coldMs: plugColdMs, warmSwrMs: plugWarmMs, simulatedUpdatesDelayMs: 1400, apiCalls: pluginsApiCalls, updatesCalls: updatesApiCalls },
  };
  await writeFile(join(EVIDENCE_DIR, 'frontend-perf.json'), JSON.stringify(metrics, null, 2));
  console.log('PERF_METRICS:', JSON.stringify(metrics));
});
