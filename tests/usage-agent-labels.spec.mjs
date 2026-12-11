import { test, expect } from '@playwright/test';
import { readFileSync, mkdirSync } from 'node:fs';
import { join, dirname, extname, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const ROOT = join(dirname(fileURLToPath(import.meta.url)), '..');
const WEB = join(ROOT, 'src', 'main', 'resources', 'web');
const EVIDENCE_DIR = join(ROOT, '..', '..', 'tmp', 'task-4612-482e9380', 'evidence');
mkdirSync(EVIDENCE_DIR, { recursive: true });

const MIME = {
  '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css',
  '.svg': 'image/svg+xml', '.png': 'image/png', '.ico': 'image/x-icon',
  '.json': 'application/json', '.woff2': 'font/woff2', '.woff': 'font/woff',
  '.ttf': 'font/ttf',
};

function agentBuckets() {
  return [
    {
      key: 'subagent',
      count: 42,
      inputTokens: 1_800_000,
      outputTokens: 320_000,
      cacheReadTokens: 1_400_000,
      cacheWriteTokens: 120_000,
      costEquivalent: 540_000,
    },
    {
      key: 'Nebula',
      count: 25,
      inputTokens: 900_000,
      outputTokens: 180_000,
      cacheReadTokens: 750_000,
      cacheWriteTokens: 40_000,
      costEquivalent: 225_000,
    },
    {
      key: 'bot:bot-alpha',
      count: 10,
      inputTokens: 400_000,
      outputTokens: 60_000,
      cacheReadTokens: 300_000,
      cacheWriteTokens: 15_000,
      costEquivalent: 130_000,
    },
    {
      key: 'session-auto-title',
      count: 15,
      inputTokens: 30_000,
      outputTokens: 3_000,
      cacheReadTokens: 0,
      cacheWriteTokens: 0,
      costEquivalent: 30_000,
    },
    // 辅助小模型站点（kernel 侧 delegate-card:* / delegate-judge）：桶键落在
    // delegate- 前缀族里，若显示名表缺项就会回落「子智能体」——本 spec 钉死它们
    // 各自有专属标签（委派摘要 / 委派评审），绝不回落 subagent 或裸键。
    {
      key: 'delegate-card-digest',
      count: 8,
      inputTokens: 120_000,
      outputTokens: 12_000,
      cacheReadTokens: 60_000,
      cacheWriteTokens: 4_000,
      costEquivalent: 36_000,
    },
    {
      key: 'delegate-judge',
      count: 6,
      inputTokens: 90_000,
      outputTokens: 9_000,
      cacheReadTokens: 45_000,
      cacheWriteTokens: 3_000,
      costEquivalent: 27_000,
    },
  ];
}

async function mountRoutes(page, locale = 'zh-CN', theme = 'dark') {
  await page.addInitScript(({ locale, theme }) => {
    localStorage.setItem('stand_locale', locale);
    localStorage.setItem('nebflow_locale', locale);
    localStorage.setItem('nebflow_theme', theme);
    localStorage.setItem('stand_theme', theme);
  }, { locale, theme });

  await page.route('**/*', async (route) => {
    const url = new URL(route.request().url());
    const p = url.pathname;
    if (p.startsWith('/api/usage/aggregate')) {
      const dim = url.searchParams.get('dim') || '';
      const todayKey = new Date().toISOString().slice(0, 10);
      if (dim === 'agent') {
        return route.fulfill({
          status: 200,
          contentType: 'application/json',
          body: JSON.stringify({
            totalInput: 3_340_000,
            totalOutput: 563_000,
            totalCacheRead: 2_450_000,
            totalCacheWrite: 175_000,
            count: 92,
            costEquivalent: 925_000,
            buckets: agentBuckets(),
          }),
        });
      }
      if (dim === 'day') {
        return route.fulfill({
          status: 200,
          contentType: 'application/json',
          body: JSON.stringify({
            totalInput: 3_340_000,
            totalOutput: 563_000,
            totalCacheRead: 2_450_000,
            totalCacheWrite: 175_000,
            count: 92,
            costEquivalent: 925_000,
            buckets: [
              {
                key: todayKey,
                count: 92,
                inputTokens: 3_340_000,
                outputTokens: 563_000,
                cacheReadTokens: 2_450_000,
                cacheWriteTokens: 175_000,
              },
            ],
          }),
        });
      }
      if (dim === 'hour') {
        return route.fulfill({
          status: 200,
          contentType: 'application/json',
          body: JSON.stringify({
            totalInput: 3_340_000,
            totalOutput: 563_000,
            totalCacheRead: 2_450_000,
            totalCacheWrite: 175_000,
            count: 92,
            costEquivalent: 925_000,
            buckets: [
              {
                key: `${todayKey}T12`,
                count: 92,
                inputTokens: 3_340_000,
                outputTokens: 563_000,
                cacheReadTokens: 2_450_000,
                cacheWriteTokens: 175_000,
              },
            ],
          }),
        });
      }
      if (dim === 'model') {
        return route.fulfill({
          status: 200,
          contentType: 'application/json',
          body: JSON.stringify({
            totalInput: 3_340_000,
            totalOutput: 563_000,
            totalCacheRead: 2_450_000,
            totalCacheWrite: 175_000,
            count: 92,
            costEquivalent: 925_000,
            buckets: [
              {
                key: 'gemini-4-hydrogen',
                count: 92,
                inputTokens: 3_340_000,
                outputTokens: 563_000,
                cacheReadTokens: 2_450_000,
                cacheWriteTokens: 175_000,
                costEquivalent: 925_000,
              },
            ],
          }),
        });
      }
      return route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({
          totalInput: 3_340_000,
          totalOutput: 563_000,
          totalCacheRead: 2_450_000,
          totalCacheWrite: 175_000,
          count: 92,
          costEquivalent: 925_000,
          buckets: [],
        }),
      });
    }
    if (p === '/api/bots') {
      return route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({
          bots: [{ id: 'bot-alpha', name: 'StandBot', sessionId: 'bot-sess-bot-alpha' }],
        }),
      });
    }
    if (p === '/api/config') {
      return route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ llm: { providers: { google: { models: [{ id: 'gemini-4-hydrogen' }] } } } }),
      });
    }
    if (p === '/api/plugins') {
      return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ plugins: [], rejected: [] }) });
    }
    if (p.startsWith('/api/')) {
      return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
    }
    let rel = p === '/' ? '/index.html' : p;
    rel = normalize(rel).replace(/^(\.\.[/\\])+/, '');
    const filePath = join(WEB, rel);
    try {
      const data = readFileSync(filePath);
      return route.fulfill({
        status: 200,
        contentType: MIME[extname(filePath)] || 'application/octet-stream',
        body: data,
      });
    } catch {
      return route.fulfill({ status: 404, body: 'not found' });
    }
  });
}

for (const theme of ['dark', 'light']) {
  test(`desktop usage panel displays 3-class agent labels (${theme}, zh-CN)`, async ({ page }) => {
    await page.setViewportSize({ width: 1440, height: 900 });
    await mountRoutes(page, 'zh-CN', theme);
    await page.goto('http://127.0.0.1/index.html', { waitUntil: 'domcontentloaded' });
    await page.evaluate((th) => {
      document.documentElement.setAttribute('data-theme', th);
    }, theme);

    await page.locator('#usage-btn').click();
    await expect(page.locator('#usage-dashboard')).toBeVisible();

    // Top agent card shows localized label for 'subagent'
    await expect(page.locator('#usage-summary')).toContainText('子智能体');

    // Agent filter select preserves raw values and renders localized labels
    const opts = await page.locator('#usage-filter-agent option').evaluateAll((els) =>
      els.map((o) => ({ value: o.value, text: o.textContent }))
    );
    expect(opts).toEqual([
      { value: '', text: '全部' },
      { value: 'subagent', text: '子智能体' },
      { value: 'Nebula', text: '主会话（Nebula）' },
      { value: 'bot:bot-alpha', text: 'Bot（StandBot）' },
      { value: 'session-auto-title', text: '会话自动标题' },
      { value: 'delegate-card-digest', text: '委派摘要' },
      { value: 'delegate-judge', text: '委派评审' },
    ]);

    // Click today cell in heatmap to open curve + drilldown
    const todayKey = new Date().toISOString().slice(0, 10);
    await page.locator(`.ud-cell[data-date="${todayKey}"]`).click();
    await page.locator('#usage-curve .ud-drill-open').click();
    await expect(page.locator('#usage-drill')).toBeVisible();
    await expect(page.locator('#usage-drill')).toContainText('子智能体');
    await expect(page.locator('#usage-drill')).toContainText('主会话（Nebula）');
    await expect(page.locator('#usage-drill')).toContainText('Bot（StandBot）');

    await page.screenshot({
      path: join(EVIDENCE_DIR, `usage-3class-${theme}.png`),
      fullPage: false,
    });
  });
}

test('usage panel displays 3-class agent labels in English (en)', async ({ page }) => {
  await page.setViewportSize({ width: 1440, height: 900 });
  await mountRoutes(page, 'en', 'dark');
  await page.goto('http://127.0.0.1/index.html', { waitUntil: 'domcontentloaded' });
  await page.locator('#usage-btn').click();
  await expect(page.locator('#usage-dashboard')).toBeVisible();
  await expect(page.locator('#usage-summary')).toContainText('Subagent');
  const opts = await page.locator('#usage-filter-agent option').evaluateAll((els) =>
    els.map((o) => ({ value: o.value, text: o.textContent }))
  );
  expect(opts).toEqual([
    { value: '', text: 'All' },
    { value: 'subagent', text: 'Subagent' },
    { value: 'Nebula', text: 'Main (Nebula)' },
    { value: 'bot:bot-alpha', text: 'Bot (StandBot)' },
    { value: 'session-auto-title', text: 'Auto title' },
    { value: 'delegate-card-digest', text: 'Delegate digest' },
    { value: 'delegate-judge', text: 'Delegate judge' },
  ]);
});
