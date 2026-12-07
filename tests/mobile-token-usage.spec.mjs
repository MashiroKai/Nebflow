import { test, expect } from '@playwright/test';
import { readFileSync, mkdirSync } from 'node:fs';
import { join, dirname, extname, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';
import { openHubPage, dockTo } from './_mobile-dock-nav.mjs';

const ROOT = join(dirname(fileURLToPath(import.meta.url)), '..');
const WEB = join(ROOT, 'src', 'main', 'resources', 'web');
const EVIDENCE_DIR = join(ROOT, '..', '..', 'tmp', 'mobile-token-usage-20261207', 'evidence');
mkdirSync(EVIDENCE_DIR, { recursive: true });

const MIME = {
  '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css',
  '.svg': 'image/svg+xml', '.png': 'image/png', '.ico': 'image/x-icon',
  '.json': 'application/json', '.woff2': 'font/woff2', '.woff': 'font/woff',
  '.ttf': 'font/ttf',
};

const SID = 'mobile-token-usage-session';

function aggPayload() {
  return {
    buckets: [],
    totalInput: 120_000,
    totalOutput: 30_000,
    totalCacheRead: 110_000,
    totalCacheWrite: 5_000,
    count: 128,
    costEquivalent: 0.42,
  };
}

function pluginsFixture() {
  return {
    plugins: [
      {
        name: 'stand-dev',
        version: '2.1.0',
        author: 'nebflow',
        description: 'Stand development workflow and verification tools',
        skills: ['stand-dev'],
        mcpServers: [],
        toolsExtension: null,
        blocked: false,
        contentChanged: false,
      },
      {
        name: 'web-search',
        version: '1.4.0',
        author: 'nebflow',
        description: '联网检索与网页摘要',
        skills: ['web-search'],
        mcpServers: ['search-mcp'],
        toolsExtension: null,
        blocked: false,
        contentChanged: false,
      },
    ],
    rejected: [],
  };
}

async function bootApp(page, { theme = 'dark' } = {}) {
  await page.addInitScript((t) => {
    localStorage.setItem('nebflow_token', 'e2e-token');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('nebflow_theme', t);
  }, theme);
  await page.route('**/*', (route) => {
    const url = new URL(route.request().url());
    let p = decodeURIComponent(url.pathname);
    if (p === '/') p = '/index.html';
    if (p.startsWith('/api/')) {
      if (p === '/api/sessions') {
        return route.fulfill({
          status: 200,
          contentType: 'application/json',
          body: JSON.stringify({
            sessions: [{ id: SID, name: 'root', agentName: 'Nebula' }],
            activeId: SID,
          }),
        });
      }
      if (p.startsWith('/api/usage/aggregate')) {
        return route.fulfill({
          status: 200,
          contentType: 'application/json',
          body: JSON.stringify(aggPayload()),
        });
      }
      if (p === '/api/plugins') {
        return route.fulfill({
          status: 200,
          contentType: 'application/json',
          body: JSON.stringify(pluginsFixture()),
        });
      }
      return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
    }
    const file = normalize(join(WEB, p));
    if (!file.startsWith(WEB)) return route.fulfill({ status: 403, body: 'forbidden' });
    try {
      return route.fulfill({
        status: 200,
        contentType: MIME[extname(file)] || 'application/octet-stream',
        body: readFileSync(file),
      });
    } catch {
      return route.fulfill({ status: 404, body: 'not found' });
    }
  });
  await page.routeWebSocket(/\/ws/, (ws) => {
    const sendConfig = () => ws.send(JSON.stringify({
      type: 'configData', config: '{}', configured: true, onboarding: 'done',
    }));
    const sendSessions = () => ws.send(JSON.stringify({
      type: 'sessionList',
      sessions: [{ id: SID, name: 'root', agentName: 'Nebula' }],
      folders: [],
      activeId: SID,
    }));
    sendConfig();
    sendSessions();
    ws.onMessage((raw) => {
      let parsed;
      try { parsed = JSON.parse(raw); } catch { return; }
      if (parsed.type === 'getConfig') sendConfig();
      else if (parsed.type === 'getSessions' || parsed.type === 'listSessions') sendSessions();
      else if (parsed.type === 'getHistory') {
        ws.send(JSON.stringify({
          type: 'historyPage', sessionId: parsed.sessionId, messages: [], hasMore: false, offset: 0,
        }));
      }
    });
  });
  await page.goto('http://localhost:1/');
  await page.waitForFunction(async (rootSid) => {
    const s = (await import('/js/state.js')).default;
    return s.activeSessionId === rootSid && s.ws && s.ws.readyState === 1;
  }, SID, { timeout: 15000 });
  await page.waitForTimeout(300);
}

function rectOverlap(a, b) {
  return !(a.x + a.width <= b.x + 1 || b.x + b.width <= a.x + 1 || a.y + a.height <= b.y + 1 || b.y + b.height <= a.y + 1);
}

async function assertNoHorizontalOverflow(page) {
  const { scrollWidth, innerWidth } = await page.evaluate(() => ({
    scrollWidth: document.documentElement.scrollWidth,
    innerWidth: window.innerWidth,
  }));
  expect(scrollWidth).toBeLessThanOrEqual(innerWidth);
}

for (const theme of ['dark', 'light']) {
  test(`mobile 390x844 (${theme}): token usage & plugins visible, non-overlapping, zero overflow`, async ({ page }) => {
    await page.setViewportSize({ width: 390, height: 844 });
    await page.emulateMedia({ colorScheme: theme });
    await bootApp(page, { theme });

    // 1. Open workbench dock tab
    await dockTo(page, 'workbench');

    // Verify usage & plugins rows are visible, >= 44px height, inside viewport, non-overlapping
    const usageRow = page.locator('.mf-hub-row[data-hub-page="usage"]');
    const pluginsRow = page.locator('.mf-hub-row[data-hub-page="plugins"]');
    await expect(usageRow).toBeVisible();
    await expect(pluginsRow).toBeVisible();

    const usageStyle = await usageRow.evaluate((el) => getComputedStyle(el).display);
    const pluginsStyle = await pluginsRow.evaluate((el) => getComputedStyle(el).display);
    expect(usageStyle).not.toBe('none');
    expect(pluginsStyle).not.toBe('none');

    const usageBox = await usageRow.boundingBox();
    const pluginsBox = await pluginsRow.boundingBox();
    expect(usageBox.width).toBeGreaterThan(0);
    expect(usageBox.height).toBeGreaterThanOrEqual(44);
    expect(pluginsBox.width).toBeGreaterThan(0);
    expect(pluginsBox.height).toBeGreaterThanOrEqual(44);
    expect(usageBox.x).toBeGreaterThanOrEqual(0);
    expect(usageBox.x + usageBox.width).toBeLessThanOrEqual(390);
    expect(pluginsBox.x).toBeGreaterThanOrEqual(0);
    expect(pluginsBox.x + pluginsBox.width).toBeLessThanOrEqual(390);
    expect(rectOverlap(usageBox, pluginsBox)).toBe(false);
    await assertNoHorizontalOverflow(page);

    await page.screenshot({ path: join(EVIDENCE_DIR, `mobile-390-${theme}-workbench.png`) });

    // 2. Open Usage page
    await usageRow.click();
    await expect(page.locator('.mobile-page[data-page="usage"]')).toHaveClass(/live/);
    const dash = page.locator('.mobile-page[data-page="usage"] .mobile-page-body #usage-dashboard');
    await expect(dash).toBeVisible();
    await expect(page.locator('#usage-summary .ud-card').first()).toBeVisible();

    const dashText = await dash.innerText();
    expect(dashText).toMatch(/15|150|0\.42|总消耗/);
    const dashBox = await dash.boundingBox();
    expect(dashBox.width).toBeGreaterThan(0);
    expect(dashBox.height).toBeGreaterThan(0);

    const usageBack = page.locator('.mobile-page[data-page="usage"] .mobile-back-btn');
    const backBox = await usageBack.boundingBox();
    const summaryBox = await page.locator('#usage-summary').boundingBox();
    expect(rectOverlap(backBox, summaryBox)).toBe(false);
    await assertNoHorizontalOverflow(page);

    await page.screenshot({ path: join(EVIDENCE_DIR, `mobile-390-${theme}-usage.png`) });

    await usageBack.click();
    await expect(page.locator('.mobile-page[data-page="workbench"]')).toHaveClass(/live/);

    // 3. Open Plugins page
    await pluginsRow.click();
    await expect(page.locator('.mobile-page[data-page="plugins"]')).toHaveClass(/live/);
    const pluginsContent = page.locator('.mobile-page[data-page="plugins"] .mobile-page-body #plugins-content');
    await expect(pluginsContent).toBeVisible();
    const cards = pluginsContent.locator('.plugins-card');
    await expect(cards.first()).toBeVisible();
    expect(await cards.count()).toBeGreaterThanOrEqual(2);

    // Expand first plugin card to verify management controls
    await cards.first().locator('[data-plugin-item]').click();
    await expect(cards.first().locator('[data-plugin-dispatch]')).toBeVisible();
    await assertNoHorizontalOverflow(page);

    await page.screenshot({ path: join(EVIDENCE_DIR, `mobile-390-${theme}-plugins.png`) });

    const pluginsBack = page.locator('.mobile-page[data-page="plugins"] .mobile-back-btn');
    await pluginsBack.click();
    await expect(page.locator('.mobile-page[data-page="workbench"]')).toHaveClass(/live/);
  });
}

test('mobile 375x667 narrow viewport: token usage & plugins visible, zero overflow', async ({ page }) => {
  await page.setViewportSize({ width: 375, height: 667 });
  await page.emulateMedia({ colorScheme: 'dark' });
  await bootApp(page, { theme: 'dark' });

  await openHubPage(page, 'usage');
  await expect(page.locator('.mobile-page[data-page="usage"] #usage-dashboard')).toBeVisible();
  await assertNoHorizontalOverflow(page);

  await page.locator('.mobile-page[data-page="usage"] .mobile-back-btn').click();
  await expect(page.locator('.mobile-page[data-page="workbench"]')).toHaveClass(/live/);

  await page.locator('.mf-hub-row[data-hub-page="plugins"]').click();
  await expect(page.locator('.mobile-page[data-page="plugins"] #plugins-content .plugins-card').first()).toBeVisible();
  await assertNoHorizontalOverflow(page);
});

for (const theme of ['dark', 'light']) {
  test(`desktop 1440x900 (${theme}): usage & plugins activity bar regression`, async ({ page }) => {
    await page.setViewportSize({ width: 1440, height: 900 });
    await page.emulateMedia({ colorScheme: theme });
    await bootApp(page, { theme });

    const usageBtn = page.locator('#usage-btn');
    const pluginsBtn = page.locator('#agents-btn');
    await expect(usageBtn).toBeVisible();
    await expect(pluginsBtn).toBeVisible();

    await usageBtn.click();
    await expect(page.locator('#usage-dashboard')).toBeVisible();
    await expect(page.locator('#usage-summary .ud-card').first()).toBeVisible();
    await assertNoHorizontalOverflow(page);
    if (theme === 'dark') {
      await page.screenshot({ path: join(EVIDENCE_DIR, 'desktop-1440-dark-usage.png') });
    }
    await page.locator('#usage-close').click();
    await expect(page.locator('#usage-overlay')).toBeHidden();

    // If restoreTabs already opened plugins, clicking #agents-btn toggles it closed;
    // ensure plugins is open (toggle via #agents-btn if not yet visible).
    if (!(await page.locator('#plugins-content').isVisible())) {
      await pluginsBtn.click();
    }
    await expect(page.locator('#plugins-content')).toBeVisible();
    await expect(page.locator('#plugins-content .plugins-card').first()).toBeVisible();
    await assertNoHorizontalOverflow(page);
    if (theme === 'light') {
      await page.screenshot({ path: join(EVIDENCE_DIR, 'desktop-1440-light-plugins.png') });
    }
  });
}
