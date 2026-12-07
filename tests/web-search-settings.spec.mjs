// WebSearch & WebFetch settings panel E2E test:
// Desktop (1440x900) + Mobile (390x844), light & dark themes, Zhipu & DeepSeek config + secret pointer + fallback.
import { test, expect } from '@playwright/test';
import { createServer } from 'node:http';
import { readFile, mkdir } from 'node:fs/promises';
import { resolve, join, extname } from 'node:path';

const WEB = resolve('src/main/resources/web');
const EVIDENCE_DIR = resolve('../../tmp/web-search-settings-20261207/evidence');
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
    secrets: [
      { name: 'zhipu-api-key', size: 32 },
      { name: 'deepseek-api-key', size: 32 },
    ],
    search: {
      configured: false,
      enabled: false,
      provider: 'builtin',
      engine: null,
      baseUrl: null,
      keyRef: null,
      keyConfigured: false,
      fetchProvider: 'builtin',
      fetchBaseUrl: null,
      fetchKeyRef: null,
      fetchKeyConfigured: false,
      health: { status: 'unconfigured' },
    },
    putPayloads: [],
    secretCreates: [],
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
      return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(state.search) });
    }
    if (p === '/api/config/search' && req.method() === 'PUT') {
      const body = req.postDataJSON();
      state.putPayloads.push(body);
      const sp = body.provider || 'builtin';
      const fp = body.fetchProvider || 'builtin';
      const enabled = Boolean(body.enabled);
      const keyOk = sp === 'builtin' || state.secrets.some((s) => s.name === body.keyRef);
      const fKeyOk = fp === 'builtin' || state.secrets.some((s) => s.name === body.fetchKeyRef) || (sp === 'deepseek' && keyOk);
      state.search = {
        configured: true,
        enabled,
        provider: sp,
        engine: body.engine || null,
        baseUrl: body.baseUrl || null,
        keyRef: body.keyRef || null,
        keyConfigured: keyOk,
        fetchProvider: fp,
        fetchBaseUrl: body.fetchBaseUrl || null,
        fetchKeyRef: body.fetchKeyRef || null,
        fetchKeyConfigured: fKeyOk,
        health: enabled && (sp !== 'builtin' || fp !== 'builtin') ? { status: 'up' } : { status: 'unconfigured' },
      };
      return route.fulfill({ status: 200, contentType: 'application/json', body: '{"updated":true}' });
    }
    if (p === '/api/config/search/test' && req.method() === 'POST') {
      const sp = state.search.provider;
      const enabled = state.search.enabled;
      const msg = !enabled || sp === 'builtin'
        ? '未启用外部联网提供方，当前使用系统自带联网工具（WebSearch / WebFetch）'
        : `${sp} 联网搜索连接正常`;
      return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ ok: true, provider: sp, message: msg }) });
    }
    if (p === '/api/secrets' && req.method() === 'GET') {
      return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ secrets: state.secrets }) });
    }
    if (p.startsWith('/api/secrets/') && (req.method() === 'POST' || req.method() === 'PUT')) {
      const name = decodeURIComponent(p.slice('/api/secrets/'.length));
      const body = req.postDataJSON();
      state.secretCreates.push({ name, hasValue: Boolean(body?.value) });
      if (!state.secrets.some((s) => s.name === name)) {
        state.secrets.push({ name, size: String(body?.value || '').length });
      }
      return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ name }) });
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
    const saveBtn = document.getElementById('btn-save-web-search');
    const testBtn = document.getElementById('btn-test-web-search');
    const content = document.getElementById('settings-content');
    const vw = window.innerWidth;
    const sr = sec.getBoundingClientRect();
    const sb = saveBtn.getBoundingClientRect();
    const tb = testBtn.getBoundingClientRect();
    return {
      vw,
      contentOverflow: content ? content.scrollWidth - content.clientWidth : 0,
      secLeft: sr.left,
      secRight: sr.right,
      saveBox: { w: sb.width, h: sb.height, right: sb.right },
      testBox: { w: tb.width, h: tb.height, right: tb.right },
    };
  });
  expect(metrics.contentOverflow, `${label} horizontal overflow`).toBeLessThanOrEqual(2);
  expect(metrics.secLeft, `${label} left edge`).toBeGreaterThanOrEqual(-1);
  expect(metrics.secRight, `${label} right edge`).toBeLessThanOrEqual(metrics.vw + 1);
  expect(metrics.saveBox.w, `${label} save btn width`).toBeGreaterThan(40);
  expect(metrics.saveBox.h, `${label} save btn height`).toBeGreaterThan(24);
  expect(metrics.testBox.w, `${label} test btn width`).toBeGreaterThan(40);
  expect(metrics.testBox.right, `${label} test btn right edge`).toBeLessThanOrEqual(metrics.vw + 1);
}

test('WebSearch settings: Desktop 1440x900 light & dark — Zhipu & DeepSeek config, secret pointer & fallback', async ({ page }) => {
  const state = createBackendState();
  await setupApp(page, { width: 1440, height: 900, theme: 'light', state });
  await openSettings(page, false);

  await expect(page.locator('#web-search-status-badge')).toContainText('系统自带');
  await assertNoOverflow(page, 'desktop-1440-light-builtin');

  // Switch to Zhipu, select existing secret, enable and save
  await page.click('#web-search-enabled');
  await page.selectOption('#web-search-provider', 'zhipu');
  await expect(page.locator('#web-search-engine-row')).toBeVisible();
  await page.selectOption('#web-search-keyref', 'zhipu-api-key');
  await page.click('#btn-save-web-search');
  await expect(page.locator('#web-search-status-badge')).toContainText('已启用 · 智谱');

  expect(state.putPayloads.length).toBe(1);
  expect(state.putPayloads[0].provider).toBe('zhipu');
  expect(state.putPayloads[0].keyRef).toBe('zhipu-api-key');
  expect(state.putPayloads[0].apiKey).toBeUndefined();

  await page.locator('#web-search-section').scrollIntoViewIfNeeded();
  await page.screenshot({ path: join(EVIDENCE_DIR, 'settings-websearch-desktop-1440-light.png') });
  await assertNoOverflow(page, 'desktop-1440-light-zhipu');

  // Test connection button
  await page.click('#btn-test-web-search');
  await expect(page.locator('#web-search-action-status')).toContainText('zhipu 联网搜索连接正常');

  // Switch to dark theme and configure DeepSeek Search + DeepSeek Fetch with new secret
  await page.emulateMedia({ colorScheme: 'dark' });
  await page.selectOption('#web-search-provider', 'deepseek');
  await expect(page.locator('#web-search-engine-row')).toBeHidden();
  await page.selectOption('#web-search-keyref', '__new__');
  await page.fill('#web-search-newkey', 'sk-deepseek-secret-test');
  await page.selectOption('#web-fetch-provider', 'deepseek');
  await page.click('#btn-save-web-search');
  await expect(page.locator('#web-search-status-badge')).toContainText('已启用 · DeepSeek Search + DeepSeek Fetch');

  expect(state.secretCreates.some((c) => c.name === 'search-deepseek-key' && c.hasValue)).toBe(true);
  const lastPut = state.putPayloads[state.putPayloads.length - 1];
  expect(lastPut.provider).toBe('deepseek');
  expect(lastPut.fetchProvider).toBe('deepseek');
  expect(lastPut.keyRef).toBe('search-deepseek-key');
  expect(lastPut.apiKey).toBeUndefined();

  await page.locator('#web-search-section').scrollIntoViewIfNeeded();
  await page.screenshot({ path: join(EVIDENCE_DIR, 'settings-websearch-desktop-1440-dark.png') });
  await assertNoOverflow(page, 'desktop-1440-dark-deepseek');
});

test('WebSearch settings: Mobile 390x844 light & dark — visible, editable, zero overflow', async ({ page }) => {
  const state = createBackendState();
  await setupApp(page, { width: 390, height: 844, theme: 'light', state });
  await openSettings(page, true);

  await expect(page.locator('#web-search-section')).toBeVisible();
  await page.click('#web-search-enabled');
  await page.selectOption('#web-search-provider', 'zhipu');
  await page.selectOption('#web-search-keyref', 'zhipu-api-key');
  await page.selectOption('#web-fetch-provider', 'deepseek');
  await page.selectOption('#web-fetch-keyref', 'deepseek-api-key');
  await page.click('#btn-save-web-search');
  await expect(page.locator('#web-search-status-badge')).toContainText('智谱');

  await page.locator('#web-search-section').scrollIntoViewIfNeeded();
  await assertNoOverflow(page, 'mobile-390-light');
  await page.screenshot({ path: join(EVIDENCE_DIR, 'settings-websearch-mobile-390-light.png') });

  await page.emulateMedia({ colorScheme: 'dark' });
  await page.waitForTimeout(150);
  await assertNoOverflow(page, 'mobile-390-dark');
  await page.screenshot({ path: join(EVIDENCE_DIR, 'settings-websearch-mobile-390-dark.png') });
});
