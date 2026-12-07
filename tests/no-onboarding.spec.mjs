// no-onboarding.spec.mjs — regression spec verifying Stand's onboarding flow is completely removed.
// Cold-start empty state (configured: false, no onboarding marker, empty sessions/models)
// lands directly on the interactive main console on both desktop (1440x900) and mobile (390x844).
// Run: npx playwright test tests/no-onboarding.spec.mjs

import { test, expect } from '@playwright/test';
import { createServer } from 'node:http';
import { readFile } from 'node:fs/promises';
import { join, dirname, extname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const WEB = resolve(HERE, '..', 'src', 'main', 'resources', 'web');
const PORT = 8189;
const MIME = {
  '.js': 'text/javascript',
  '.css': 'text/css',
  '.html': 'text/html',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
};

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
        res.writeHead(404);
        res.end('not found');
      }
    });
    server.listen(PORT, '127.0.0.1', () => resolveDone(server));
  });
}

let server;
const base = `http://127.0.0.1:${PORT}`;
test.beforeAll(async () => { server = await startServer(); });
test.afterAll(async () => { server.close(); });

async function bootColdEmpty(page, viewport) {
  await page.setViewportSize(viewport);
  const pageErrors = [];
  const notFound = [];
  page.on('pageerror', err => pageErrors.push(String(err)));
  page.on('response', res => {
    if (res.status() === 404 && !res.url().includes('/api/static-manifest')) notFound.push(res.url());
  });

  await page.addInitScript(() => {
    localStorage.clear();
    localStorage.setItem('nebflow_token', 't');
    localStorage.setItem('neblink_token', 't');
    localStorage.setItem('nebflow_locale', 'zh-CN');
  });

  await page.route('**/api/**', r => r.fulfill({ json: {} }));
  await page.route('**/agents/**', r => r.fulfill({ json: {} }));
  await page.route('**/api/neblink/status', r => r.fulfill({
    json: { loggedIn: false, device: null, peers: [] },
  }));

  await page.routeWebSocket(/\/ws/, ws => {
    ws.onMessage(raw => {
      let m; try { m = JSON.parse(raw); } catch { return; }
      if (m.type === 'getHistory') {
        ws.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0 }));
      }
    });
    ws.send(JSON.stringify({ type: 'configData', config: JSON.stringify({ llm: { providers: {} } }), configured: false, models: [], defaults: {} }));
    ws.send(JSON.stringify({ type: 'serverConfig', version: '2026.12.07', streamTimeoutMs: 600000 }));
    ws.send(JSON.stringify({ type: 'sessionList', sessions: [], activeId: null, folders: [] }));
  });

  await page.goto(base + '/index.html');
  await page.waitForSelector('#input-area', { state: 'visible', timeout: 15000 });
  // Allow any post-boot async handlers to settle.
  await page.waitForTimeout(500);
  return { pageErrors, notFound };
}

for (const [label, viewport] of [
  ['desktop 1440x900', { width: 1440, height: 900 }],
  ['mobile 390x844', { width: 390, height: 844 }],
]) {
  test(`cold-start empty state [${label}] lands directly on console with zero onboarding`, async ({ page }) => {
    const { pageErrors, notFound } = await bootColdEmpty(page, viewport);

    expect(pageErrors, 'zero pageerror').toEqual([]);
    expect(notFound, 'zero 404 dead references').toEqual([]);

    const obCount = await page.locator('.onboarding-overlay, #onboarding-panel, .ob-sim-bubble, .ob-flow-skip-wrap, .ask-card').count();
    expect(obCount, 'zero onboarding overlays/cards').toBe(0);

    // Main input is directly interactive
    const input = page.locator('#input-area textarea').first();
    await expect(input).toBeVisible();
    await input.fill('hello stand');
    await expect(input).toHaveValue('hello stand');

    // /onboarding slash command is removed
    const slashResult = await page.evaluate(async () => {
      const m = await import('/js/input/slashCommands.js');
      return {
        onboardingHandled: m.handleSlash('/onboarding'),
      };
    });
    expect(slashResult.onboardingHandled).toBe(false);
  });
}

test('settings panel retains normal configuration without rerun-onboarding button', async ({ page }) => {
  const { pageErrors } = await bootColdEmpty(page, { width: 1440, height: 900 });
  expect(pageErrors).toEqual([]);

  await page.click('#settings-btn');
  await page.waitForSelector('#settings-content .set-card, #settings-content .set-group', { timeout: 10000 });

  const dump = await page.evaluate(() => {
    const content = document.getElementById('settings-content');
    return {
      rerunOnboarding: !!content.querySelector('#btn-rerun-onboarding'),
      toggleJson: !!content.querySelector('#btn-toggle-json'),
      clearCache: !!content.querySelector('#btn-clear-nf-cache'),
      rows: content.querySelectorAll('.set-row, .set-nav-row').length,
      cards: content.querySelectorAll('.set-card, .set-group').length,
    };
  });

  expect(dump.rerunOnboarding).toBe(false);
  expect(dump.toggleJson).toBe(true);
  expect(dump.clearCache).toBe(true);
  expect(dump.rows).toBeGreaterThan(0);
  expect(dump.cards).toBeGreaterThan(0);
});
