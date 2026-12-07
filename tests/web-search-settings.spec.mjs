// WebSearch & WebFetch settings panel E2E test:
// Reuses model provider card + modal design; desktop (1440x900) + mobile (390x844), light & dark themes.
import { test, expect } from '@playwright/test';
import { createServer } from 'node:http';
import { readFile, mkdir } from 'node:fs/promises';
import { resolve, join, extname } from 'node:path';

const WEB = resolve('src/main/resources/web');
const EVIDENCE_DIR = resolve('../../tmp/web-search-coding-plan-20261207/evidence');
let PORT = 0;
let BASE = '';

const MIME = {
  '.html': 'text/html',
  '.js': 'text/javascript',
  '.css': 'text/css',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.ico': 'image/x-icon',
  '.json': 'application/json',
  '.woff2': 'font/woff2',
  '.woff': 'font/woff',
  '.ttf': 'font/ttf',
};

let server;
test.beforeAll(async () => {
  await mkdir(EVIDENCE_DIR, { recursive: true });
  server = await new Promise((done) => {
    const s = createServer(async (req, res) => {
      try {
        let p = decodeURIComponent(new URL(req.url, 'http://x').pathname);
        if (p === '/') p = '/index.html';
        if (p === '/favicon.ico') {
          res.writeHead(204);
          res.end();
          return;
        }
        const file = resolve(join(WEB, p));
        if (!file.startsWith(WEB)) {
          res.writeHead(403);
          res.end();
          return;
        }
        const data = await readFile(file);
        res.writeHead(200, {
          'content-type': MIME[extname(file)] || 'application/octet-stream',
          'cache-control': 'no-store',
        });
        res.end(data);
      } catch {
        res.writeHead(404);
        res.end('not found');
      }
    });
    s.listen(0, '127.0.0.1', () => {
      const addr = s.address();
      PORT = typeof addr === 'object' && addr ? addr.port : 0;
      BASE = `http://127.0.0.1:${PORT}`;
      done(s);
    });
  });
});

test.afterAll(async () => {
  if (server) server.close();
});

const SID = 'web-search-root';
const BASE_CONFIG = {
  llm: {
    providers: {
      deepseek: {
        baseUrl: 'https://api.deepseek.com/v1',
        apiKey: '***',
        protocol: 'openai',
        models: [{ id: 'deepseek-chat', contextWindow: 64000 }],
      },
    },
  },
};

function createBackendState() {
  return {
    activeProvider: 'builtin',
    providers: {}, // { [name]: { type, apiKey, baseUrl } }
    putPayloads: [],
    testPayloads: [],
  };
}

function projectSearchStatus(state) {
  const provs = {};
  for (const [name, p] of Object.entries(state.providers)) {
    provs[name] = {
      type: p.type,
      baseUrl: p.baseUrl || null,
      plan: p.plan || null,
      keyConfigured: Boolean(p.apiKey),
    };
  }
  const active = state.activeProvider && state.providers[state.activeProvider] ? state.activeProvider : 'builtin';
  return {
    configured: Object.keys(state.providers).length > 0 || active !== 'builtin',
    enabled: active !== 'builtin',
    activeProvider: active,
    providers: provs,
    health: active !== 'builtin' ? { status: 'up' } : { status: 'unconfigured' },
  };
}

async function setupApp(page, { width, height, theme, state }) {
  await page.setViewportSize({ width, height });
  await page.emulateMedia({ colorScheme: theme });
  await page.addInitScript(() => {
    localStorage.setItem('nebflow_token', 'e2e-token');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    Object.defineProperty(navigator.serviceWorker, 'register', { value: () => Promise.resolve() });
  });

  await page.route('**/*', async (route) => {
    const req = route.request();
    const url = new URL(req.url());
    const p = decodeURIComponent(url.pathname);
    if (p === '/favicon.ico') return route.fulfill({ status: 200, contentType: 'image/x-icon', body: '' });
    if (p === '/agents/Nebula/agent.json') return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });

    if (p === '/api/config/search' && req.method() === 'GET') {
      return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(projectSearchStatus(state)) });
    }
    if (p.startsWith('/api/config/search/keys/') && req.method() === 'GET') {
      const name = decodeURIComponent(p.slice('/api/config/search/keys/'.length));
      const val = state.providers[name]?.apiKey;
      if (!val) return route.fulfill({ status: 404, contentType: 'application/json', body: '{"error":"not found"}' });
      return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ value: val }) });
    }
    if (p === '/api/config/search' && req.method() === 'PUT') {
      const body = req.postDataJSON();
      state.putPayloads.push(body);
      if (body.providers && typeof body.providers === 'object') {
        for (const [name, entry] of Object.entries(body.providers)) {
          if (entry === null) {
            delete state.providers[name];
          } else {
            const prevKey = state.providers[name]?.apiKey || '';
            const nextKey = entry.apiKey && entry.apiKey !== '***' ? entry.apiKey : prevKey;
            state.providers[name] = {
              type: entry.type || 'zhipu',
              apiKey: nextKey,
              baseUrl: entry.baseUrl || null,
              plan: entry.plan || null,
            };
          }
        }
      }
      if (typeof body.activeProvider === 'string') {
        state.activeProvider = body.activeProvider;
      }
      return route.fulfill({ status: 200, contentType: 'application/json', body: '{"updated":true}' });
    }
    if (p === '/api/config/search/test' && req.method() === 'POST') {
      let body = null;
      try { body = req.postDataJSON(); } catch { body = null; }
      state.testPayloads.push(body);
      if (body && body.type) {
        const pname = body.provider || body.type;
        const storedKey = body.provider ? state.providers[body.provider]?.apiKey : '';
        if (!body.apiKey && !storedKey) {
          return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ ok: false, error: '请先填写 API Key' }) });
        }
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ ok: true, provider: pname, message: `${pname} 联网搜索连接正常` }) });
      }
      const active = state.activeProvider;
      const entry = state.providers[active];
      const msg = !entry || active === 'builtin'
        ? '未启用外部联网提供方，当前使用系统自带联网工具（WebSearch / WebFetch）'
        : `${entry.type} 联网搜索连接正常`;
      return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ ok: true, provider: active, message: msg }) });
    }
    if (p === '/api/secrets' && req.method() === 'GET') {
      return route.fulfill({ status: 200, contentType: 'application/json', body: '{"secrets":[]}' });
    }
    if (p === '/api/sessions') {
      return route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ sessions: [{ id: SID, name: 'root', agentName: 'Nebula' }], activeId: SID }),
      });
    }
    if (p.startsWith('/api/')) {
      return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
    }
    return route.continue();
  });

  await page.routeWebSocket(/\/ws/, (ws) => {
    const cfg = JSON.stringify(BASE_CONFIG);
    const sendConfig = () => ws.send(JSON.stringify({ type: 'configData', config: cfg, configured: true, onboarding: 'done' }));
    const sendSessions = () => ws.send(JSON.stringify({ type: 'sessionList', sessions: [{ id: SID, name: 'root', agentName: 'Nebula' }], folders: [], activeId: SID }));
    sendConfig();
    sendSessions();
    ws.onMessage((raw) => {
      let m;
      try { m = JSON.parse(raw); } catch { return; }
      if (m.type === 'getConfig') sendConfig();
      else if (m.type === 'getSessions' || m.type === 'listSessions') sendSessions();
      else if (m.type === 'getHistory') ws.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0, total: 0 }));
    });
  });

  await page.goto(`${BASE}/index.html`);
  await page.waitForSelector('#activity-bar', { state: 'attached', timeout: 20000 });
  await page.waitForTimeout(300);
}

async function openSettings(page, isMobile) {
  if (isMobile) {
    await page.evaluate(async () => {
      const nav = await import('/js/mobile/navController.js');
      nav.activateNav();
      nav.pushPage('settings');
    });
  } else {
    await page.evaluate(async () => {
      const sb = await import('/js/sidebar.js');
      sb.openSettingsPanel();
    });
  }
  await page.waitForSelector('#web-search-section', { state: 'visible', timeout: 10000 });
  await page.waitForTimeout(250);
}

async function assertNoOverflow(page, label) {
  const metrics = await page.evaluate(() => {
    const sec = document.getElementById('web-search-section');
    const addBtn = document.getElementById('btn-add-web-search-provider');
    const content = document.getElementById('settings-content');
    const statusRow = document.getElementById('web-search-status-badge')?.closest('.set-row');
    const cards = Array.from(document.querySelectorAll('#web-search-provider-list .cfg-card'));
    const vw = window.innerWidth;
    const sr = sec.getBoundingClientRect();
    const ab = addBtn.getBoundingClientRect();
    const statusBottom = statusRow ? statusRow.getBoundingClientRect().bottom : sr.top;
    const cardMargins = cards.map((c, idx) => {
      const cr = c.getBoundingClientRect();
      return {
        leftGap: cr.left - sr.left,
        rightGap: sr.right - cr.right,
        bottomGap: sr.bottom - cr.bottom,
        topGapFromStatus: idx === 0 ? cr.top - statusBottom : null,
      };
    });
    return {
      vw,
      contentOverflow: content ? content.scrollWidth - content.clientWidth : 0,
      secLeft: sr.left,
      secRight: sr.right,
      addBox: { w: ab.width, h: ab.height, leftGap: ab.left - sr.left, rightGap: sr.right - ab.right, bottomGap: sr.bottom - ab.bottom, right: ab.right },
      cardMargins,
    };
  });
  expect(metrics.contentOverflow, `${label} horizontal overflow`).toBeLessThanOrEqual(2);
  expect(metrics.secLeft, `${label} left edge`).toBeGreaterThanOrEqual(-1);
  expect(metrics.secRight, `${label} right edge`).toBeLessThanOrEqual(metrics.vw + 1);
  expect(metrics.addBox.w, `${label} add btn width`).toBeGreaterThan(40);
  expect(metrics.addBox.right, `${label} add btn right edge`).toBeLessThanOrEqual(metrics.vw + 1);
  expect(metrics.addBox.leftGap, `${label} add btn left margin`).toBeGreaterThanOrEqual(12);
  expect(metrics.addBox.rightGap, `${label} add btn right margin`).toBeGreaterThanOrEqual(12);
  expect(metrics.addBox.bottomGap, `${label} add btn bottom margin`).toBeGreaterThanOrEqual(8);
  for (const [i, cm] of metrics.cardMargins.entries()) {
    expect(cm.leftGap, `${label} card[${i}] left margin`).toBeGreaterThanOrEqual(12);
    expect(cm.rightGap, `${label} card[${i}] right margin`).toBeGreaterThanOrEqual(12);
    expect(cm.bottomGap, `${label} card[${i}] bottom margin`).toBeGreaterThanOrEqual(12);
    if (cm.topGapFromStatus !== null) {
      expect(cm.topGapFromStatus, `${label} card[0] top gap`).toBeGreaterThanOrEqual(6);
    }
  }
}

test('WebSearch settings: Desktop 1440x900 light & dark — minimal modal (no baseUrl/protocol), auto-name, modal test & fallback', async ({ page }) => {
  const state = createBackendState();
  await setupApp(page, { width: 1440, height: 900, theme: 'light', state });
  await openSettings(page, false);

  await expect(page.locator('#web-search-status-badge')).toContainText('系统自带');
  await expect(page.locator('#web-search-active')).toHaveValue('builtin');
  await expect(page.locator('#web-search-section #btn-test-web-search')).toHaveCount(0);
  await assertNoOverflow(page, 'desktop-1440-light-builtin');

  // 1. Add Zhipu provider: no baseUrl field, conditional plan selector for multi-scheme vendors
  await page.click('#btn-add-web-search-provider');
  await expect(page.locator('#cfg-modal')).toBeVisible();
  await expect(page.locator('#cfg-modal input[data-field="baseUrl"]')).toHaveCount(0);
  const vendorValues = await page.locator('#cfg-modal select[data-field="type"] option').evaluateAll((opts) => opts.map((o) => o.value));
  expect(vendorValues).toEqual(['zhipu', 'deepseek', 'kimi', 'openai', 'anthropic', 'minimax']);

  // Zhipu shows plan selector (coding_plan / payg)
  const planSelect = page.locator('#cfg-modal select[data-field="plan"]');
  await expect(planSelect).toBeVisible();
  await expect(planSelect).toBeEnabled();
  await expect(planSelect).toHaveValue('coding_plan');
  const zhipuPlans = await planSelect.locator('option').evaluateAll((opts) => opts.map((o) => o.value));
  expect(zhipuPlans).toEqual(['coding_plan', 'payg']);

  // DeepSeek (single-scheme) hides & disables plan selector
  await expect(page.locator('#cfg-modal input[data-field="name"]')).toHaveValue('');
  await page.selectOption('#cfg-modal select[data-field="type"]', 'deepseek');
  await expect(planSelect).toBeHidden();
  await expect(planSelect).toBeDisabled();
  await expect(page.locator('#cfg-modal input[data-field="name"]')).toHaveValue('');

  // MiniMax shows plan selector (cn / global)
  await page.selectOption('#cfg-modal select[data-field="type"]', 'minimax');
  await expect(planSelect).toBeVisible();
  await expect(planSelect).toHaveValue('cn');

  // Switch back to Zhipu and test Coding Plan
  await page.selectOption('#cfg-modal select[data-field="type"]', 'zhipu');
  await expect(planSelect).toBeVisible();
  await expect(planSelect).toHaveValue('coding_plan');

  await page.fill('#cfg-modal input[data-field="apiKey"]', 'sk-zhipu-plain-test');
  await page.click('#cfg-modal #btn-test-web-search');
  await expect(page.locator('#cfg-modal .cfg-test-result-line.ok')).toContainText('联网搜索连接正常');
  expect(state.testPayloads[0]).toEqual({ type: 'zhipu', plan: 'coding_plan', apiKey: 'sk-zhipu-plain-test' });
  await page.waitForTimeout(200);
  await page.screenshot({ path: join(EVIDENCE_DIR, 'settings-websearch-modal-desktop-1440-light.png') });
  await page.click('#cfg-modal-save');
  await expect(page.locator('#cfg-modal')).toBeHidden();

  await expect(page.locator('#web-search-status-badge')).toContainText('已启用 · zhipu（搜索 + 抓取）');
  const zhipuCard = page.locator('#web-search-provider-list .cfg-card[data-provider="zhipu"]');
  await expect(zhipuCard).toHaveAttribute('data-active', '1');
  await expect(zhipuCard).toContainText('搜索 + 抓取');
  await expect(zhipuCard).toContainText('Coding Plan 套餐');

  // 2. Add OpenAI provider with custom optional label (no baseUrl in PUT payload)
  await page.click('#btn-add-web-search-provider');
  await page.selectOption('#cfg-modal select[data-field="type"]', 'openai');
  await page.fill('#cfg-modal input[data-field="apiKey"]', 'sk-openai-plain-test');
  await page.fill('#cfg-modal input[data-field="name"]', 'my-openai');
  await page.click('#cfg-modal-save');

  expect(state.putPayloads[1].providers['my-openai']).toEqual({ type: 'openai', apiKey: 'sk-openai-plain-test' });

  // Switch active provider to my-openai and verify capability text on card & badge
  await page.selectOption('#web-search-active', 'my-openai');
  await expect(page.locator('#web-search-status-badge')).toContainText('已启用 · my-openai（搜索（抓取回落系统自带））');
  const openaiCard = page.locator('#web-search-provider-list .cfg-card[data-provider="my-openai"]');
  await expect(openaiCard).toHaveAttribute('data-active', '1');
  await expect(openaiCard).toContainText('搜索（抓取回落系统自带）');

  await page.locator('#web-search-section').scrollIntoViewIfNeeded();
  await assertNoOverflow(page, 'desktop-1440-light-multi');
  await page.screenshot({ path: join(EVIDENCE_DIR, 'settings-websearch-desktop-1440-light.png') });

  // 3. Edit my-openai card: test using stored key without re-typing, and reveal API key via eye button
  await openaiCard.click();
  await expect(page.locator('#cfg-modal')).toBeVisible();
  await expect(page.locator('#cfg-modal input[data-field="baseUrl"]')).toHaveCount(0);
  await expect(page.locator('#cfg-modal select[data-field="type"]')).toHaveValue('openai');
  await expect(page.locator('#cfg-modal input[data-field="name"]')).toBeDisabled();
  await page.click('#cfg-modal #btn-test-web-search');
  await expect(page.locator('#cfg-modal .cfg-test-result-line.ok')).toContainText('联网搜索连接正常');
  await page.click('#cfg-modal .cfg-eye-btn');
  await expect(page.locator('#cfg-modal input[data-field="apiKey"]')).toHaveValue('sk-openai-plain-test');
  await page.click('#cfg-modal-cancel');

  // 4. Dark mode screenshot + overflow check
  await page.emulateMedia({ colorScheme: 'dark' });
  await page.waitForTimeout(150);
  await page.locator('#web-search-section').scrollIntoViewIfNeeded();
  await page.screenshot({ path: join(EVIDENCE_DIR, 'settings-websearch-desktop-1440-dark.png') });
  await assertNoOverflow(page, 'desktop-1440-dark-my-openai');

  // 5. Switch back to builtin -> falls back cleanly
  await page.selectOption('#web-search-active', 'builtin');
  await expect(page.locator('#web-search-status-badge')).toContainText('系统自带');
});

test('WebSearch settings: Mobile 390x844 light & dark — minimal modal, auto-name, zero overflow', async ({ page }) => {
  const state = createBackendState();
  await setupApp(page, { width: 390, height: 844, theme: 'light', state });
  await openSettings(page, true);

  await expect(page.locator('#web-search-section')).toBeVisible();
  await expect(page.locator('#web-search-section #btn-test-web-search')).toHaveCount(0);
  await page.click('#btn-add-web-search-provider');
  await expect(page.locator('#cfg-modal')).toBeVisible();
  await expect(page.locator('#cfg-modal input[data-field="baseUrl"]')).toHaveCount(0);
  const mPlanSelect = page.locator('#cfg-modal select[data-field="plan"]');
  await expect(mPlanSelect).toBeVisible();
  await expect(mPlanSelect).toHaveValue('coding_plan');
  await page.waitForTimeout(150);
  await page.screenshot({ path: join(EVIDENCE_DIR, 'settings-websearch-modal-mobile-390-light.png') });
  await page.selectOption('#cfg-modal select[data-field="type"]', 'anthropic');
  await expect(mPlanSelect).toBeHidden();
  await expect(mPlanSelect).toBeDisabled();
  await page.fill('#cfg-modal input[data-field="apiKey"]', 'sk-ant-mobile-key');
  await page.click('#cfg-modal-save');

  await expect(page.locator('#web-search-status-badge')).toContainText('已启用 · anthropic（搜索 + 抓取）');
  await page.locator('#web-search-section').scrollIntoViewIfNeeded();
  await assertNoOverflow(page, 'mobile-390-light');
  await page.screenshot({ path: join(EVIDENCE_DIR, 'settings-websearch-mobile-390-light.png') });

  await page.emulateMedia({ colorScheme: 'dark' });
  await page.waitForTimeout(150);
  await assertNoOverflow(page, 'mobile-390-dark');
  await page.screenshot({ path: join(EVIDENCE_DIR, 'settings-websearch-mobile-390-dark.png') });
});
