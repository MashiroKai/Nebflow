import { test, expect } from '@playwright/test';
import { createServer } from 'node:http';
import { readFile, mkdir } from 'node:fs/promises';
import { join, dirname, extname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const WEB = resolve(join(HERE, '..', 'src', 'main', 'resources', 'web'));
const EVIDENCE_DIR = resolve(HERE, '..', '..', '..', 'tmp', 'task-4513-727702ce', 'evidence');
const MIME = {
  '.js': 'text/javascript',
  '.css': 'text/css',
  '.html': 'text/html',
  '.svg': 'image/svg+xml',
  '.json': 'application/json',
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
        res.writeHead(404); res.end('not found');
      }
    });
    server.listen(0, '127.0.0.1', () => {
      const addr = server.address();
      resolveDone({ server, port: typeof addr === 'object' && addr ? addr.port : 0 });
    });
  });
}

let server;
let base = '';

const MOCK_MODELS = [
  { ref: 'IricalGemini/gemini-4-neon', provider: 'IricalGemini', model: 'gemini-4-neon', available: true },
];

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

  await page.route('**/api/**', (route) => {
    const url = route.request().url();
    if (url.includes('/api/config/provider-types')) {
      return route.fulfill({
        json: {
          domains: [
            { id: 'llm', enabledSwitch: false },
            { id: 'imagegen', enabledSwitch: true },
          ],
          adapters: { llm: ['anthropic', 'openai'], imagegen: ['cogview'] },
        },
      });
    }
    if (url.includes('/api/config/imagegen')) {
      return route.fulfill({ json: { enabled: false, compiledIn: true, providers: {} } });
    }
    if (url.includes('/api/config')) {
      return route.fulfill({ json: { llm: { providers: {} } } });
    }
    if (url.includes('/api/models')) {
      return route.fulfill({ json: { models: MOCK_MODELS } });
    }
    return route.fulfill({ json: {} });
  });

  await page.routeWebSocket(/\/ws/, (ws) => {
    ws.onMessage((raw) => {
      let m;
      try { m = JSON.parse(raw); } catch { return; }
      if (m.type === 'getHistory') {
        ws.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0 }));
      } else if (m.type === 'getModelOptions') {
        ws.send(JSON.stringify({ type: 'modelOptions', sessionId: m.sessionId, models: MOCK_MODELS }));
      } else if (m.type === 'getMemory') {
        ws.send(JSON.stringify({
          type: 'memoryData',
          scope: m.scope,
          content: m.scope === 'user' ? '# User\n- 偏好简洁中文回复' : '# Memory\n- 决定设计规范时 → design-language/',
        }));
      }
    });
    ws.send(JSON.stringify({ type: 'configData', configured: true, onboarding: 'done', models: MOCK_MODELS, defaults: {} }));
    ws.send(JSON.stringify({ type: 'sessionList', sessions: [{ id: 's1', name: 'Main', active: true }], activeId: 's1', folders: [] }));
    ws.send(JSON.stringify({ type: 'modelOptions', sessionId: 's1', models: MOCK_MODELS }));
    ws.send(JSON.stringify({ type: 'serverConfig', mcpServers: [], streamTimeoutMs: 60000, version: 'test', thinking: {}, workSchedule: {}, tools: [] }));
  });
}

async function assertSegmentedBarStandard(locator) {
  const info = await locator.evaluate((bar) => {
    const tabs = [...bar.querySelectorAll('.ui-seg-tab')];
    const barRect = bar.getBoundingClientRect();
    const csBar = getComputedStyle(bar);
    const activeTab = tabs.find((t) => t.getAttribute('aria-selected') === 'true' || t.getAttribute('aria-checked') === 'true');
    const csActive = activeTab ? getComputedStyle(activeTab) : null;
    return {
      hasStandardClass: bar.classList.contains('ui-seg-bar'),
      role: bar.getAttribute('role'),
      tabCount: tabs.length,
      allHaveTabClass: tabs.every((t) => t.classList.contains('ui-seg-tab')),
      allHaveTabRole: tabs.every((t) => t.getAttribute('role') === 'tab' || t.getAttribute('role') === 'radio'),
      overflowX: bar.scrollWidth > bar.clientWidth + 1,
      tabsWithinBar: tabs.every((t) => {
        const r = t.getBoundingClientRect();
        return r.left >= barRect.left - 1 && r.right <= barRect.right + 1;
      }),
      barRadius: parseFloat(csBar.borderRadius),
      activeBg: csActive ? csActive.backgroundColor : '',
    };
  });
  expect(info.hasStandardClass).toBe(true);
  expect(['tablist', 'radiogroup']).toContain(info.role);
  expect(info.tabCount).toBeGreaterThanOrEqual(2);
  expect(info.allHaveTabClass).toBe(true);
  expect(info.allHaveTabRole).toBe(true);
  expect(info.overflowX).toBe(false);
  expect(info.tabsWithinBar).toBe(true);
  expect(info.barRadius).toBeGreaterThanOrEqual(20);
  return info;
}

test.beforeAll(async () => {
  await mkdir(EVIDENCE_DIR, { recursive: true });
  const started = await startServer();
  server = started.server;
  base = `http://127.0.0.1:${started.port}`;
});

test.afterAll(async () => {
  if (server) await new Promise((r) => server.close(r));
});

for (const [label, scheme] of [['light', 'light'], ['dark', 'dark']]) {
  test(`Desktop (${label}): Settings LLM provider & Profile Memory switch bars share standard`, async ({ browser }) => {
    const context = await browser.newContext({ viewport: { width: 1280, height: 800 } });
    const page = await context.newPage();
    await setupRoutes(page, scheme);
    await page.goto(base, { waitUntil: 'domcontentloaded' });

    // 1. Open Settings -> expand Providers disclosure -> Provider panel (#provider-type-tabs)
    await page.locator('#settings-btn').click();
    await page.waitForSelector('#settings-content .set-card', { timeout: 10000 });
    await page.evaluate(() => document.querySelector('[data-settings-disclosure="providers"]')?.click());
    const providerTabs = page.locator('#provider-type-tabs');
    await providerTabs.waitFor({ state: 'visible', timeout: 10000 });
    const provInfo = await assertSegmentedBarStandard(providerTabs);

    // Click imagegen tab and verify state + keyboard ArrowLeft back to llm
    await providerTabs.locator('[data-provider-type="imagegen"]').click();
    await expect(providerTabs.locator('[data-provider-type="imagegen"]')).toHaveAttribute('aria-selected', 'true');
    await providerTabs.locator('[data-provider-type="imagegen"]').focus();
    await page.keyboard.press('ArrowLeft');
    await expect(providerTabs.locator('[data-provider-type="llm"]')).toHaveAttribute('aria-selected', 'true');

    await page.screenshot({ path: join(EVIDENCE_DIR, `settings-provider-desktop-${label}.png`) });

    // 2. Open Profile Modal -> Personal Memory switch bar (User.md / Memory.md)
    await page.evaluate(async () => {
      const m = await import('/js/settingsIdentity.js');
      m.openProfileFace();
    });
    const spmTabs = page.locator('#settings-profile-memory .ui-seg-bar.spm-tabs');
    await spmTabs.waitFor({ state: 'visible', timeout: 10000 });
    const spmInfo = await assertSegmentedBarStandard(spmTabs);

    // Same active background token as #provider-type-tabs
    expect(spmInfo.activeBg).toBe(provInfo.activeBg);

    // Switch to Memory.md tab via click, then back to User.md via ArrowLeft
    await spmTabs.locator('[data-scope="memory"]').click();
    await expect(spmTabs.locator('[data-scope="memory"]')).toHaveAttribute('aria-selected', 'true');
    await expect(page.locator('#settings-profile-memory .spm-hint')).toContainText('Memory.md');
    await spmTabs.locator('[data-scope="memory"]').focus();
    await page.keyboard.press('ArrowLeft');
    await expect(spmTabs.locator('[data-scope="user"]')).toHaveAttribute('aria-selected', 'true');

    await page.screenshot({ path: join(EVIDENCE_DIR, `profile-memory-desktop-${label}.png`) });
    await context.close();
  });
}

test('Mobile (390x844): Settings LLM provider & Me page Memory switch bars share standard with zero overflow', async ({ browser }) => {
  const context = await browser.newContext({ viewport: { width: 390, height: 844 }, isMobile: true, hasTouch: true });
  const page = await context.newPage();
  await setupRoutes(page, 'light');
  await page.goto(base, { waitUntil: 'domcontentloaded' });
  await page.waitForSelector('body.mobile-layer', { timeout: 10000 });

  // 1. Mobile Me page -> User.md / Memory.md switch bar
  await page.evaluate(async () => {
    const nav = await import('/js/mobile/navController.js');
    nav.navigateTo('me');
  });
  const meMemTabs = page.locator('.mobile-page[data-page="me"] .ui-seg-bar.spm-tabs');
  await meMemTabs.waitFor({ state: 'visible', timeout: 10000 });
  const meInfo = await assertSegmentedBarStandard(meMemTabs);
  await meMemTabs.locator('[data-scope="memory"]').click();
  await expect(meMemTabs.locator('[data-scope="memory"]')).toHaveAttribute('aria-selected', 'true');
  await page.waitForTimeout(350);
  await page.screenshot({ path: join(EVIDENCE_DIR, 'profile-memory-mobile.png') });

  // 2. Mobile Settings page -> expand Providers disclosure -> LLM provider switch bar
  await page.evaluate(async () => {
    const nav = await import('/js/mobile/navController.js');
    nav.navigateTo('settings');
  });
  await page.waitForSelector('.mobile-page[data-page="settings"] .set-card', { timeout: 10000 });
  await page.evaluate(() => document.querySelector('.mobile-page[data-page="settings"] [data-settings-disclosure="providers"]')?.click());
  const mobProvTabs = page.locator('.mobile-page[data-page="settings"] #provider-type-tabs');
  await mobProvTabs.waitFor({ state: 'visible', timeout: 10000 });
  const mobProvInfo = await assertSegmentedBarStandard(mobProvTabs);
  expect(meInfo.activeBg).toBe(mobProvInfo.activeBg);
  await page.screenshot({ path: join(EVIDENCE_DIR, 'settings-provider-mobile.png') });

  await context.close();
});
