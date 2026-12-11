import { test, expect } from '@playwright/test';
import http from 'node:http';
import fs from 'node:fs';
import path from 'node:path';
import { installTicketMock } from './nf-ticket-mock.mjs';
import { openHubPage } from './_mobile-dock-nav.mjs';

const WEB_ROOT = path.resolve(import.meta.dirname, '../src/main/resources/web');
const EVIDENCE_DIR = 'D:\\stand\\stand\\.stand\\tmp\\task-plugin-panel-button-leak-20261211\\evidence';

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

async function setupConsole(page, { theme = 'light' } = {}) {
  await page.emulateMedia({ colorScheme: theme });
  await page.addInitScript(({ theme }) => {
    localStorage.setItem('nebflow_token', 'test-token');
    localStorage.setItem('neblink_token', 'test-token');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('neblink_locale', 'zh-CN');
    localStorage.setItem('nebflow_theme', theme);
    localStorage.setItem('neblink_theme', theme);
    localStorage.setItem('stand_theme', theme);
  }, { theme });

  await installTicketMock(page);

  await page.route('**/api/**', async (route) => {
    const url = new URL(route.request().url());
    const p = url.pathname;
    if (p === '/api/bootstrap') {
      return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({
        sessions: [{ id: 'sess-1', title: 'Main', updatedAt: Date.now() }],
        activeSessionId: 'sess-1',
        projects: [{ name: 'stand', path: 'D:/stand/stand' }],
        version: 'test',
      }) });
    }
    if (p === '/api/plugins' || p === '/api/plugins/list') {
      return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ plugins: [], rejected: [] }) });
    }
    if (p === '/api/plugins/updates') {
      return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ updates: [] }) });
    }
    if (p === '/api/canvas/notes') {
      return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ notes: [] }) });
    }
    if (p === '/api/projects' || p === '/api/projects/list') {
      return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ projects: [] }) });
    }
    return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({}) });
  });

  await page.route('**/agents/**', (route) => route.fulfill({ json: {} }));

  await page.routeWebSocket(/\/ws/, (ws) => {
    ws.onMessage((raw) => {
      let msg;
      try { msg = JSON.parse(raw); } catch { return; }
      if (msg.type === 'getHistory') {
        ws.send(JSON.stringify({ type: 'historyPage', sessionId: msg.sessionId, messages: [], hasMore: false, offset: 0 }));
      }
    });
    ws.send(JSON.stringify({ type: 'configData', configured: true, onboarding: 'done', models: [], defaults: {} }));
    ws.send(JSON.stringify({
      type: 'sessionList',
      sessions: [{ id: 'sess-main', agentName: 'Stand', title: 'Button Leak Test', updatedAt: Date.now() }],
      activeId: 'sess-main',
      folders: [],
    }));
  });
}

async function openMarkdownDocInCanvas(page) {
  const docPath = 'D:\\stand\\stand\\sample-leak-check.md';
  await page.evaluate((p) => {
    window.dispatchEvent(new CustomEvent('workspace-open-item', {
      detail: {
        id: `file:${p}`,
        itemType: 'markdown',
        title: 'sample-leak-check.md',
        absPath: p,
        project: 'stand',
        content: '# Sample Document\n\nMarkdown body for button leak check.\n',
      },
    }));
  }, docPath);
  await page.waitForSelector('.canvas-tab-pane.active .canvas-md-viewer p', { timeout: 10000 });
}

async function openHtmlDocInCanvas(page) {
  const docPath = 'D:\\stand\\stand\\sample-leak-check.html';
  await page.evaluate((p) => {
    window.dispatchEvent(new CustomEvent('workspace-open-item', {
      detail: {
        id: `file:${p}`,
        itemType: 'html',
        title: 'sample-leak-check.html',
        absPath: p,
        project: 'stand',
        content: '<!doctype html><html><body><h1>Sample HTML</h1></body></html>',
      },
    }));
  }, docPath);
  await page.waitForSelector('.canvas-tab-pane.active[data-type="html"]', { timeout: 10000 });
}

async function assertNoDocButtonLeakOnNonDocPanel(page) {
  const leaks = await page.evaluate(() => {
    const vis = (el) => {
      if (!el) return false;
      const cs = getComputedStyle(el);
      if (cs.display === 'none' || cs.visibility === 'hidden' || cs.opacity === '0') return false;
      const r = el.getBoundingClientRect();
      return r.width > 0 && r.height > 0;
    };
    const selectors = [
      '#canvas-notes-fab',
      '.cn-notes-fab',
      '.cn-notes-popover',
      '.cn-sel-toolbar',
      '.ask-fab',
      '.note-fab',
      '.canvas-diff-entry',
      '.canvas-source-toggle',
      '.canvas-ref-select',
      '.canvas-find-toggle',
      '.canvas-zoom-bar',
      '#canvas-fav-btn',
      '.canvas-pop-btn',
    ];
    return selectors.filter((sel) => Array.from(document.querySelectorAll(sel)).some(vis));
  });
  expect(leaks).toEqual([]);
}

test.describe('Plugin panel & non-document panel button leak guard', () => {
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

  for (const theme of ['light', 'dark']) {
    test(`desktop (${theme}): switching from Markdown/HTML to Plugins/Projects blocks all doc FAB leaks and aligns + FAB`, async ({ page }) => {
      await page.setViewportSize({ width: 1280, height: 800 });
      await setupConsole(page, { theme });
      await page.goto(`${baseUrl}/index.html`, { waitUntil: 'domcontentloaded' });
      await page.waitForSelector('#agents-btn', { timeout: 15000 });

      // 1. Open Markdown doc & HTML doc -> doc FABs should be mounted
      await openMarkdownDocInCanvas(page);
      await expect(page.locator('#canvas-notes-fab')).toBeVisible({ timeout: 5000 });
      await expect(page.locator('.ask-fab').first()).toBeVisible({ timeout: 5000 });

      await openHtmlDocInCanvas(page);
      await expect(page.locator('#canvas-notes-fab')).toBeVisible({ timeout: 5000 });

      // 2. Switch to Plugins panel -> doc FABs must disappear completely
      await page.locator('#agents-btn').click();
      await page.waitForSelector('#plugins-content', { timeout: 8000 });
      await page.waitForTimeout(200);

      await assertNoDocButtonLeakOnNonDocPanel(page);
      await expect(page.locator('#canvas-notes-fab')).toHaveCount(0);

      // 3. Verify .plugins-add-fab size & alignment with #canvas-panel inner corner
      const geom = await page.evaluate(() => {
        const panel = document.getElementById('canvas-panel').getBoundingClientRect();
        const addBtn = document.querySelector('.plugins-add-fab').getBoundingClientRect();
        const trPill = document.getElementById('canvas-tr-pill').getBoundingClientRect();
        const closeBtn = document.getElementById('canvas-head-close').getBoundingClientRect();
        return {
          addW: Math.round(addBtn.width),
          addH: Math.round(addBtn.height),
          bottomOffset: Math.round(panel.bottom - addBtn.bottom),
          rightOffset: Math.round(panel.right - addBtn.right),
          trPillH: Math.round(trPill.height),
          closeH: Math.round(closeBtn.height),
        };
      });
      expect(geom.addW).toBe(40);
      expect(geom.addH).toBe(40);
      expect(Math.abs(geom.bottomOffset - 24)).toBeLessThanOrEqual(2);
      expect(Math.abs(geom.rightOffset - 14)).toBeLessThanOrEqual(2);
      expect(geom.trPillH).toBe(40);
      expect(geom.closeH).toBe(40);

      await page.screenshot({ path: path.join(EVIDENCE_DIR, `desktop-plugins-${theme}.png`) });

      // 4. Switch to Projects panel -> also zero doc FAB leak
      await page.locator('#projects-btn').click();
      await page.waitForTimeout(200);
      await assertNoDocButtonLeakOnNonDocPanel(page);
      await expect(page.locator('#canvas-notes-fab')).toHaveCount(0);

      // 5. Switch back to Markdown doc -> #canvas-notes-fab returns cleanly
      await openMarkdownDocInCanvas(page);
      await expect(page.locator('#canvas-notes-fab')).toBeVisible({ timeout: 5000 });
    });
  }

  test('mobile (390x844): Plugins panel has zero doc FAB leak and 48x48 + FAB', async ({ page }) => {
    await page.setViewportSize({ width: 390, height: 844 });
    await setupConsole(page, { theme: 'light' });
    await page.goto(`${baseUrl}/index.html`, { waitUntil: 'domcontentloaded' });
    await page.waitForSelector('body.mobile-layer', { timeout: 15000 });

    // Open Markdown doc in Canvas first
    await openMarkdownDocInCanvas(page);
    await page.evaluate(() => {
      if (window.__nfMobileNav && typeof window.__nfMobileNav.go === 'function') {
        window.__nfMobileNav.go('canvas');
      }
    });
    await page.waitForTimeout(200);
    await expect(page.locator('#canvas-notes-fab')).toBeVisible({ timeout: 5000 });

    // Navigate to mobile Plugins page
    await openHubPage(page, 'plugins');
    await page.waitForSelector('.mobile-page[data-page="plugins"].live #plugins-content', { timeout: 10000 });
    await page.waitForTimeout(200);

    await assertNoDocButtonLeakOnNonDocPanel(page);
    await expect(page.locator('#canvas-notes-fab')).toHaveCount(0);

    const mobileGeom = await page.evaluate(() => {
      const addBtn = document.querySelector('.mobile-page.live .plugins-add-fab').getBoundingClientRect();
      const dots = document.querySelector('.mf-dots');
      const dotsVis = dots && getComputedStyle(dots).display !== 'none' && !dots.hidden;
      const dotsRect = dotsVis ? dots.getBoundingClientRect() : null;
      const overlapsDots = dotsRect
        ? !(addBtn.right <= dotsRect.left || addBtn.left >= dotsRect.right || addBtn.bottom <= dotsRect.top || addBtn.top >= dotsRect.bottom)
        : false;
      return { w: Math.round(addBtn.width), h: Math.round(addBtn.height), overlapsDots };
    });
    expect(mobileGeom.w).toBe(48);
    expect(mobileGeom.h).toBe(48);
    expect(mobileGeom.overlapsDots).toBe(false);

    await page.screenshot({ path: path.join(EVIDENCE_DIR, 'mobile-plugins-light.png') });
  });
});
