import { test, expect } from '@playwright/test';
import { readFileSync, mkdirSync } from 'node:fs';
import { join, dirname, extname, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const ROOT = join(dirname(fileURLToPath(import.meta.url)), '..');
const WEB = join(ROOT, 'src', 'main', 'resources', 'web');
const EVIDENCE_DIR = join(ROOT, '..', '..', 'tmp', 'task-4619-4aaf01d0', 'evidence');
mkdirSync(EVIDENCE_DIR, { recursive: true });

/** 1×1 透明 PNG（Bot 上传头像的字节面夹具）。 */
const PNG_1X1 = 'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg==';

const MIME = {
  '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css',
  '.svg': 'image/svg+xml', '.png': 'image/png', '.ico': 'image/x-icon',
  '.json': 'application/json', '.woff2': 'font/woff2', '.woff': 'font/woff',
  '.ttf': 'font/ttf',
};

/* 按 Bot 拆分批（2026-12-11 拍板）的归属键面：Bot 默认模型 / 具名 Bot / 子智能体 /
 * 临时会话（单独成行）/ 辅助小 LLM 站点。夹具刻意保留这两个具名 Bot——面板每行要
 * 显示头像 + Bot 名，`bot-default` 与 `bot-alpha` 是头像回退的两种形态（有上传头像 /
 * 只有 color/pattern 首字块）。 */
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
      key: 'bot:bot-default',
      count: 25,
      inputTokens: 900_000,
      outputTokens: 180_000,
      cacheReadTokens: 750_000,
      cacheWriteTokens: 40_000,
      costEquivalent: 600_000,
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
      key: 'temp',
      count: 4,
      inputTokens: 40_000,
      outputTokens: 6_000,
      cacheReadTokens: 10_000,
      cacheWriteTokens: 1_000,
      costEquivalent: 31_000,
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

/** 展开某行后的类别明细（`dim=category`）夹具。 */
function categoryBuckets(agentKey) {
  const base = {
    'bot:bot-default': [
      { key: 'default', count: 20, inputTokens: 800_000, outputTokens: 160_000, cacheReadTokens: 700_000, cacheWriteTokens: 30_000 },
      { key: 'subagent', count: 4, inputTokens: 90_000, outputTokens: 18_000, cacheReadTokens: 45_000, cacheWriteTokens: 9_000 },
      { key: 'small-llm', count: 1, inputTokens: 10_000, outputTokens: 2_000, cacheReadTokens: 5_000, cacheWriteTokens: 1_000 },
    ],
    'bot:bot-alpha': [
      { key: 'default', count: 9, inputTokens: 380_000, outputTokens: 58_000, cacheReadTokens: 290_000, cacheWriteTokens: 14_000 },
      { key: 'small-llm', count: 1, inputTokens: 20_000, outputTokens: 2_000, cacheReadTokens: 10_000, cacheWriteTokens: 1_000 },
    ],
  }[agentKey];
  return base || [{ key: 'default', count: 1, inputTokens: 1000, outputTokens: 100, cacheReadTokens: 0, cacheWriteTokens: 0 }];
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
      const agentFilter = url.searchParams.get('agent') || '';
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
      if (dim === 'category') {
        return route.fulfill({
          status: 200,
          contentType: 'application/json',
          body: JSON.stringify({
            totalInput: 900_000,
            totalOutput: 180_000,
            totalCacheRead: 750_000,
            totalCacheWrite: 40_000,
            count: 25,
            costEquivalent: 600_000,
            buckets: categoryBuckets(agentFilter),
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
    // 上传头像的实际字节面：1×1 PNG（真 `<img>` 只有解码成功才会留在 DOM 里——
    // 兜底首字块由 img 的 error 事件替换，所以这条路由必须给真图）。
    if (p === '/api/bots/bot-alpha/avatar') {
      return route.fulfill({
        status: 200,
        contentType: 'image/png',
        body: Buffer.from(PNG_1X1, 'base64'),
      });
    }
    if (p === '/api/bots') {
      return route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({
          bots: [
            {
              id: 'bot-default',
              name: 'Mashiro',
              sessionId: 'bot-sess-bot-default',
              avatar: { color: '#6366f1', pattern: [], palette: [] },
            },
            {
              id: 'bot-alpha',
              name: 'StandBot',
              sessionId: 'bot-sess-bot-alpha',
              avatar: { color: '#FACC15', pattern: [], palette: [] },
              avatarUrl: '/api/bots/bot-alpha/avatar',
            },
          ],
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
  test(`desktop usage panel splits usage by Bot with avatars (${theme}, zh-CN)`, async ({ page }) => {
    await page.setViewportSize({ width: 1440, height: 900 });
    await mountRoutes(page, 'zh-CN', theme);
    await page.goto('http://127.0.0.1/index.html', { waitUntil: 'domcontentloaded' });
    await page.evaluate((th) => {
      document.documentElement.setAttribute('data-theme', th);
    }, theme);

    await page.locator('#usage-btn').click();
    await expect(page.locator('#usage-dashboard')).toBeVisible();

    // 最耗 agent 卡片：Bot 名 + 头像（不截断）
    await expect(page.locator('#usage-summary')).toContainText('Mashiro');
    await expect(page.locator('#usage-summary .ud-topagent .ud-bot-avatar')).toHaveCount(1);
    await expect(page.locator('#usage-summary .ud-topagent-name')).toHaveText('Bot（Mashiro）');

    // Agent filter select preserves raw values and renders Bot-based labels
    const opts = await page.locator('#usage-filter-agent option').evaluateAll((els) =>
      els.map((o) => ({ value: o.value, text: o.textContent }))
    );
    expect(opts).toEqual([
      { value: '', text: '全部' },
      { value: 'subagent', text: '子智能体' },
      { value: 'bot:bot-default', text: 'Bot（Mashiro）' },
      { value: 'bot:bot-alpha', text: 'Bot（StandBot）' },
      { value: 'temp', text: '临时会话' },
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
    await expect(page.locator('#usage-drill')).toContainText('Bot（Mashiro）');
    await expect(page.locator('#usage-drill')).toContainText('Bot（StandBot）');
    await expect(page.locator('#usage-drill')).toContainText('临时会话');

    // 每行都有头像（bot:bot-default 走首字块兜底、bot:bot-alpha 走 /avatar 图）
    const botRows = page.locator('#usage-drill .ud-table tbody tr[data-agent-key^="bot:"]');
    await expect(botRows).toHaveCount(2);
    await expect(page.locator('#usage-drill .ud-table tbody tr[data-agent-key="bot:bot-default"] .ud-bot-avatar')).toHaveCount(1);
    await expect(page.locator('#usage-drill .ud-table tbody tr[data-agent-key="bot:bot-default"] .ud-bot-initial')).toHaveCount(1);
    await expect(page.locator('#usage-drill .ud-table tbody tr[data-agent-key="bot:bot-alpha"] .ud-bot-avatar img')).toHaveCount(1);

    // 展开类别明细：default / subagent / small-llm（明细行按所属归属键定位——
    // 行序按总量排序，`.first()` 不一定是 Bot 默认模型行）
    const row = page.locator('#usage-drill .ud-table tbody tr[data-agent-key="bot:bot-default"]');
    await row.locator('.ud-cat-toggle').click();
    const detail = page.locator('#usage-drill .ud-catrow[data-cat-for="bot:bot-default"]');
    await expect(detail).toBeVisible();
    await expect(detail).toContainText('类别明细');
    await expect(detail.locator('.ud-cat-line[data-cat="default"]')).toContainText('Bot 自身会话');
    await expect(detail.locator('.ud-cat-line[data-cat="subagent"]')).toContainText('子智能体');
    await expect(detail.locator('.ud-cat-line[data-cat="small-llm"]')).toContainText('小 LLM');

    await page.screenshot({
      path: join(EVIDENCE_DIR, `usage-by-bot-${theme}.png`),
      fullPage: false,
    });
  });
}

test('usage panel splits usage by Bot with avatars in English (en)', async ({ page }) => {
  await page.setViewportSize({ width: 1440, height: 900 });
  await mountRoutes(page, 'en', 'dark');
  await page.goto('http://127.0.0.1/index.html', { waitUntil: 'domcontentloaded' });
  await page.locator('#usage-btn').click();
  await expect(page.locator('#usage-dashboard')).toBeVisible();
  await expect(page.locator('#usage-summary')).toContainText('Mashiro');
  const opts = await page.locator('#usage-filter-agent option').evaluateAll((els) =>
    els.map((o) => ({ value: o.value, text: o.textContent }))
  );
  expect(opts).toEqual([
    { value: '', text: 'All' },
    { value: 'subagent', text: 'Subagent' },
    { value: 'bot:bot-default', text: 'Bot (Mashiro)' },
    { value: 'bot:bot-alpha', text: 'Bot (StandBot)' },
    { value: 'temp', text: 'Temporary session' },
    { value: 'session-auto-title', text: 'Auto title' },
    { value: 'delegate-card-digest', text: 'Delegate digest' },
    { value: 'delegate-judge', text: 'Delegate judge' },
  ]);
});
