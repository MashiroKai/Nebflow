// tag-input-ux.spec.mjs — Browser E2E tests for standard TagInput UX in Secrets panel
// Run: PLAYWRIGHT_BROWSERS_PATH=... node node_modules/playwright/cli.js test tests/tag-input-ux.spec.mjs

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
  '.woff2': 'font/woff2',
  '.ttf': 'font/ttf',
};

let server;
const base = `http://127.0.0.1:${PORT}`;
test.beforeAll(async () => {
  server = await new Promise((resolveDone) => {
    const s = createServer(async (req, res) => {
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
    s.listen(PORT, '127.0.0.1', () => resolveDone(s));
  });
});
test.afterAll(async () => { server.close(); });

const ROWS = [
  {
    name: 'aliyun-oss', size: 42, mtime: 1763000000000, mode: '0600',
    refs: ['social:df-msg'], variableName: 'ALIYUN_OSS',
    description: 'OSS access key for the docs bucket', tags: ['cloud', 'deploy', 'oss'],
    path: '~/.stand/secrets/aliyun-oss',
  },
  {
    name: 'vercel-token', size: 18, mtime: 1763100000000, mode: '0600',
    refs: [], variableName: 'VERCEL_TOKEN',
    description: 'Vercel deploy token', tags: ['deploy'],
    path: '~/.stand/secrets/vercel-token',
  },
];

async function bootPage(page, opts = {}) {
  const { colorScheme = 'light', record = [] } = opts;
  await page.emulateMedia({ colorScheme });
  await page.addInitScript(() => {
    localStorage.setItem('nebflow_token', 't');
    localStorage.setItem('neblink_token', 't');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('neblink_locale', 'zh-CN');
  });
  await page.route('**/api/**', (r) => r.fulfill({ json: {} }));
  await page.route('**/api/secrets', (r) => r.fulfill({ json: { secrets: ROWS } }));
  await page.route('**/api/secrets/**', (r) => {
    const req = r.request();
    const method = req.method();
    let body = null;
    try { body = JSON.parse(req.postData() || 'null'); } catch { body = null; }
    record.push({ method, url: req.url(), body });
    return r.fulfill({ json: { ok: true, name: 'x' } });
  });
  await page.routeWebSocket(/\/ws/, (ws) => {
    ws.onMessage((raw) => {
      let m; try { m = JSON.parse(raw); } catch { return; }
      if (m.type === 'getHistory') {
        ws.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0 }));
      }
    });
    ws.send(JSON.stringify({
      type: 'configData', configured: true, onboarding: 'done', models: [], defaults: {},
      config: JSON.stringify({ llm: { providers: {} } }),
    }));
    ws.send(JSON.stringify({ type: 'serverConfig', version: '1.4.0', streamTimeoutMs: 600000 }));
    ws.send(JSON.stringify({ type: 'sessionList', sessions: [], activeId: null, folders: [] }));
  });
  await page.goto(base + '/index.html');
  await page.waitForFunction(
    () =>
      document.body.classList.contains('mobile-layer') ||
      (document.getElementById('activity-bar') !== null &&
        document.getElementById('activity-bar').offsetParent !== null),
    null,
    { timeout: 15000 }
  );
  await page.evaluate(async () => {
    const m = await import('/js/secretsPanel.js');
    m.openSecretsPanel();
  });
  await page.waitForSelector('#secrets-overlay.on .secrets-row', { timeout: 8000 });
}

test('Enter, comma, blur, Backspace, × remove, paste split, and ARIA attributes', async ({ page }) => {
  const record = [];
  await bootPage(page, { record });
  await page.click('[data-row-head="vercel-token"]');
  const tagInput = page.locator('.secrets-row[data-name="vercel-token"] [data-edit-tags]');
  await tagInput.waitFor({ state: 'visible' });

  // ARIA attributes check
  expect(await tagInput.getAttribute('role')).toBe('combobox');
  expect(await tagInput.getAttribute('aria-autocomplete')).toBe('list');
  const listboxId = await tagInput.getAttribute('aria-controls');
  expect(listboxId).toBeTruthy();

  // Type + Enter creates chip
  await tagInput.click();
  await tagInput.type('Alpha');
  await tagInput.press('Enter');
  // Type + comma creates chip
  await tagInput.type('Beta,');
  // Blur commits pending
  await tagInput.type('Gamma');
  await page.click('.secrets-row[data-name="vercel-token"] [data-edit-desc]');

  const chipsAfterAdd = () => page.evaluate(() =>
    [...document.querySelectorAll('.secrets-row[data-name="vercel-token"] .nf-tag-chip')].map((c) => c.dataset.tagValue)
  );
  expect(await chipsAfterAdd()).toEqual(['deploy', 'alpha', 'beta', 'gamma']);

  // Backspace on empty removes last ('gamma')
  await tagInput.click();
  await tagInput.press('Backspace');
  expect(await chipsAfterAdd()).toEqual(['deploy', 'alpha', 'beta']);

  // Click × on 'alpha' removes it
  await page.click('.secrets-row[data-name="vercel-token"] .nf-tag-chip[data-tag-value="alpha"] .nf-tag-chip-remove');
  expect(await chipsAfterAdd()).toEqual(['deploy', 'beta']);

  // Paste multi-delimiter splits and deduplicates ('deploy' ignored)
  await tagInput.evaluate((el) => {
    const dt = new DataTransfer();
    dt.setData('text/plain', 'deploy, prod；stage\ncdn');
    el.dispatchEvent(new ClipboardEvent('paste', { clipboardData: dt, bubbles: true, cancelable: true }));
  });
  expect(await chipsAfterAdd()).toEqual(['deploy', 'beta', 'prod', 'stage', 'cdn']);

  // Save commits full list
  await page.click('.secrets-row[data-name="vercel-token"] [data-save]');
  await page.waitForTimeout(300);
  const patches = record.filter((r) => r.method === 'PATCH');
  expect(patches.length).toBe(1);
  expect(patches[0].body.tags).toEqual(['deploy', 'beta', 'prod', 'stage', 'cdn']);
});

test('Autocomplete suggestions: ArrowDown/Enter selects, Escape closes only dropdown', async ({ page }) => {
  await bootPage(page);
  await page.click('[data-row-head="vercel-token"]');
  const tagInput = page.locator('.secrets-row[data-name="vercel-token"] [data-edit-tags]');
  await tagInput.click();

  // Existing tags in store: cloud, deploy, oss. 'deploy' is already on vercel-token, so cloud & oss are suggested.
  await page.waitForSelector('.secrets-row[data-name="vercel-token"] .nf-tag-suggest:not([hidden])');
  const opts = await page.evaluate(() =>
    [...document.querySelectorAll('.secrets-row[data-name="vercel-token"] .nf-tag-suggest-item')].map((el) => el.dataset.suggestTag)
  );
  expect(opts).toEqual(['cloud', 'oss']);

  // Inline expansion pushes actions below instead of overlapping them; every chip has visible ×
  const layout = await page.evaluate(() => {
    const row = document.querySelector('.secrets-row[data-name="vercel-token"]');
    const suggest = row.querySelector('.nf-tag-suggest');
    const actions = row.querySelector('.secrets-row-actions');
    const sRect = suggest.getBoundingClientRect();
    const aRect = actions.getBoundingClientRect();
    const chips = [...row.querySelectorAll('.nf-tag-chip')].map((c) => {
      const rm = c.querySelector('.nf-tag-chip-remove');
      const r = rm ? rm.getBoundingClientRect() : { width: 0, height: 0 };
      return { text: rm?.textContent, w: r.width, h: r.height };
    });
    return { suggestBottom: sRect.bottom, actionsTop: aRect.top, chips };
  });
  expect(layout.suggestBottom).toBeLessThanOrEqual(layout.actionsTop + 1);
  for (const ch of layout.chips) {
    expect(ch.text).toBe('×');
    expect(ch.w).toBeGreaterThan(0);
    expect(ch.h).toBeGreaterThan(0);
  }

  // Escape closes suggestion dropdown WITHOUT collapsing the row
  await tagInput.press('Escape');
  expect(await page.locator('.secrets-row[data-name="vercel-token"] .nf-tag-suggest').isHidden()).toBe(true);
  expect(await page.locator('.secrets-row[data-name="vercel-token"] .secrets-row-detail').isVisible()).toBe(true);

  // Type 'o', ArrowDown + Enter picks 'oss'
  await tagInput.type('o');
  await page.waitForSelector('.secrets-row[data-name="vercel-token"] .nf-tag-suggest:not([hidden])');
  await tagInput.press('ArrowDown');
  await tagInput.press('Enter');
  // Add remaining 'cloud' so all library tags are selected -> suggest stays hidden on focus
  await tagInput.type('cloud');
  await tagInput.press('Enter');
  await tagInput.click();
  expect(await page.locator('.secrets-row[data-name="vercel-token"] .nf-tag-suggest').isHidden()).toBe(true);
  const chips = await page.evaluate(() =>
    [...document.querySelectorAll('.secrets-row[data-name="vercel-token"] .nf-tag-chip')].map((c) => c.dataset.tagValue)
  );
  expect(chips).toEqual(['deploy', 'oss', 'cloud']);
});

test('Mobile 390x844: wraps cleanly, no horizontal overflow, accessible touch target', async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 });
  await bootPage(page, { colorScheme: 'dark' });
  await page.click('[data-row-head="aliyun-oss"]');
  const tagInput = page.locator('.secrets-row[data-name="aliyun-oss"] [data-edit-tags]');
  await tagInput.click();
  const metrics = await page.evaluate(() => {
    const box = document.querySelector('.secrets-row[data-name="aliyun-oss"] .nf-tag-input');
    const rm = box.querySelector('.nf-tag-chip-remove');
    const rmRect = rm.getBoundingClientRect();
    return {
      overflowX: box.scrollWidth > box.clientWidth + 1,
      rmW: Math.round(rmRect.width),
      rmH: Math.round(rmRect.height),
    };
  });
  expect(metrics.overflowX).toBe(false);
  expect(metrics.rmW).toBeGreaterThanOrEqual(24);
  expect(metrics.rmH).toBeGreaterThanOrEqual(24);
});
