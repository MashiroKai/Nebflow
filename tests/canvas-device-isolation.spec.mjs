// canvas-device-isolation.spec.mjs — 跨设备切换控制台时 Canvas 记录按设备严格隔离验收
//
// 判据：
//   1. 同 origin 进入设备 A（dev-a），打开若干文档标签 + 收藏，确认落盘到 dev-a 独立命名空间；
//   2. 同 origin 切换到设备 B（dev-b）（含冷启动延迟到达 deviceId 竞态 + 遗留裸键存在场景）：
//      - 设备 B Canvas 零残留设备 A 的任何标签、内容或收藏；
//      - 绝不把设备 A 的旧标签/收藏写进设备 B 后端存档（PUT /api/canvas-tabs, PUT /api/canvas-favorites）；
//   3. 在设备 B 打开独立标签与收藏，再切回设备 A：
//      - 设备 A 完整恢复自己的标签与收藏，且不含设备 B 的任何标签或收藏；
//   4. 同页 WS 重连切换设备（dev-a -> dev-b）时，立即清空内存中的上一设备 Canvas DOM/状态并加载目标设备记录；
//   5. 覆盖桌面 1440×900 与手机 390×844。

import { test, expect } from '@playwright/test';
import { mkdirSync, readFileSync } from 'node:fs';
import { createServer } from 'node:http';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { installTicketMock } from './nf-ticket-mock.mjs';

const HERE = dirname(fileURLToPath(import.meta.url));
const WEB_DIR = resolve(HERE, '../src/main/resources/web');
const EVIDENCE_DIR = process.env.EVIDENCE_DIR || '';
const PORT = Number(process.env.PORT || 8247);
const BASE = `http://127.0.0.1:${PORT}`;

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.woff2': 'font/woff2',
};

const server = createServer((req, res) => {
  let p = decodeURIComponent(new URL(req.url, BASE).pathname);
  if (p === '/') p = '/index.html';
  const file = join(WEB_DIR, p);
  if (!file.startsWith(WEB_DIR)) { res.writeHead(403); res.end(); return; }
  try {
    const body = readFileSync(file);
    res.writeHead(200, { 'Content-Type': MIME[file.slice(file.lastIndexOf('.'))] || 'application/octet-stream' });
    res.end(body);
  } catch {
    if (!res.headersSent) { res.writeHead(404); res.end('not found'); }
  }
});

test.beforeAll(async () => { await new Promise((r) => server.listen(PORT, '127.0.0.1', r)); });
test.afterAll(async () => { await new Promise((r) => server.close(r)); });

const DOCS = {
  '/dev-a/alpha.md': { title: 'alpha.md', content: '# Device A Alpha\n\nSecret content of device A alpha.' },
  '/dev-a/beta.md': { title: 'beta.md', content: '# Device A Beta\n\nSecret content of device A beta.' },
  '/dev-b/gamma.md': { title: 'gamma.md', content: '# Device B Gamma\n\nIndependent content of device B gamma.' },
};

function makeBackendState() {
  return {
    currentDevice: 'dev-a',
    unscopedCookieDevice: '',
    identityDelayMs: 0,
    devices: {
      'dev-a': {
        tabs: null,
        tabsPutLog: [],
        favorites: [],
        favoritesVersion: 0,
        favoritesPutLog: [],
      },
      'dev-b': {
        tabs: null,
        tabsPutLog: [],
        favorites: [],
        favoritesVersion: 0,
        favoritesPutLog: [],
      },
    },
  };
}

async function wireConsoleRoutes(context, state) {
  const page = await context.newPage();
  const errors = [];
  page.on('pageerror', (e) => errors.push(String(e.message || e).slice(0, 300)));

  await page.route('**/api/**', async (route) => {
    const url = new URL(route.request().url());
    const hdrDev = String(route.request().headers()['x-neblink-device-id'] || '').trim();
    const targetDevId = hdrDev || state.unscopedCookieDevice || state.currentDevice;
    const dev = state.devices[targetDevId] || state.devices[state.currentDevice];
    if (url.pathname === '/api/neblink/status') {
      const reply = () => route.fulfill({
        json: {
          loggedIn: true,
          enrollIsolated: true,
          device: { id: state.currentDevice, name: `Name-${state.currentDevice}` },
        },
      });
      if (state.identityDelayMs > 0) setTimeout(reply, state.identityDelayMs);
      else reply();
      return;
    }
    if (url.pathname === '/api/portal/status') {
      const reply = () => route.fulfill({
        json: { boundHost: { deviceId: state.currentDevice } },
      });
      if (state.identityDelayMs > 0) setTimeout(reply, state.identityDelayMs);
      else reply();
      return;
    }
    if (url.pathname === '/api/canvas-tabs') {
      if (route.request().method() === 'GET') {
        if (!dev.tabs) return route.fulfill({ status: 404, json: { error: 'no canvas tabs archive' } });
        return route.fulfill({ json: dev.tabs });
      }
      if (route.request().method() === 'PUT') {
        const body = route.request().postDataJSON();
        dev.tabsPutLog.push(body);
        dev.tabs = { v: 2, tabs: body.tabs || [], activeTabId: body.activeTabId || null };
        return route.fulfill({ json: { ok: true } });
      }
    }
    if (url.pathname === '/api/canvas-writer') {
      return route.fulfill({ json: { role: 'writer', epoch: 1 } });
    }
    if (url.pathname === '/api/canvas-writer/claim') {
      return route.fulfill({ json: { role: 'writer', epoch: 1 } });
    }
    if (url.pathname === '/api/canvas-writer/release') {
      return route.fulfill({ json: { role: 'reader' } });
    }
    if (url.pathname === '/api/canvas-favorites') {
      if (route.request().method() === 'GET') {
        return route.fulfill({ json: { list: dev.favorites, version: dev.favoritesVersion } });
      }
      if (route.request().method() === 'PUT') {
        const body = route.request().postDataJSON();
        dev.favoritesPutLog.push(body);
        dev.favorites = Array.isArray(body.list) ? body.list : [];
        dev.favoritesVersion += 1;
        return route.fulfill({ json: { ok: true, count: dev.favorites.length, version: dev.favoritesVersion } });
      }
    }
    if (url.pathname === '/api/canvas-favorites/mutate') {
      const body = route.request().postDataJSON() || {};
      const entry = body.entry || {};
      if (body.op === 'add' && entry.path) {
        dev.favorites = [entry, ...dev.favorites.filter((e) => e.path !== entry.path)];
        dev.favoritesVersion += 1;
      } else if (body.op === 'remove' && entry.path) {
        dev.favorites = dev.favorites.filter((e) => e.path !== entry.path);
        dev.favoritesVersion += 1;
      }
      return route.fulfill({ json: { ok: true, count: dev.favorites.length, version: dev.favoritesVersion, list: dev.favorites } });
    }
    return route.fulfill({ json: {} });
  });

  await installTicketMock(page);

  let activeSocket = null;
  await page.routeWebSocket(/\/ws/, (ws) => {
    activeSocket = ws;
    const sendHello = () => {
      ws.send(JSON.stringify({
        type: 'serverConfig',
        deviceId: state.currentDevice,
        version: '0.0.0-test',
        thinking: { mode: 'off' },
        workSchedule: { enabled: false, segments: [] },
        freezeState: { enabled: false, frozen: false },
        stt: { sttConfigured: false },
        mcpServers: [],
      }));
      ws.send(JSON.stringify({ type: 'configData', configured: true, onboarding: 'done', models: [], defaults: {} }));
      ws.send(JSON.stringify({
        type: 'sessionList',
        sessions: [{ id: `sess-${state.currentDevice}`, agentName: 'Nebula', title: 'T', updatedAt: Date.now() }],
        activeId: `sess-${state.currentDevice}`,
        folders: [],
      }));
    };
    if (state.identityDelayMs > 0) setTimeout(sendHello, state.identityDelayMs);
    else sendHello();

    ws.onMessage((raw) => {
      let m; try { m = JSON.parse(raw); } catch { return; }
      if (m.type === 'getHistory') {
        ws.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0 }));
      }
      if ((m.type === 'pop.readFile' || m.type === 'readFile') && DOCS[m.path]) {
        const doc = DOCS[m.path];
        ws.send(JSON.stringify({
          type: 'fileContent',
          path: m.path,
          absPath: m.path,
          ...(m.requestId ? { requestId: m.requestId } : {}),
          content: doc.content,
          itemType: 'markdown',
          fileName: doc.title,
          size: doc.content.length,
        }));
      }
    });
  });

  return {
    page,
    errors,
    sendFrame: (frame) => activeSocket?.send(JSON.stringify(frame)),
  };
}

async function captureShot(page, name) {
  if (!EVIDENCE_DIR) return;
  mkdirSync(EVIDENCE_DIR, { recursive: true });
  await page.screenshot({ path: join(EVIDENCE_DIR, name), fullPage: false });
}

for (const vp of [
  { name: 'desktop', width: 1440, height: 900 },
  { name: 'mobile', width: 390, height: 844 },
]) {
  test.describe(`canvas device isolation (${vp.name} ${vp.width}x${vp.height})`, () => {
    test('cross-device switch on same origin isolates tabs, favorites, and ignores legacy bare keys', async ({ browser }) => {
      const state = makeBackendState();
      const ctx = await browser.newContext({ viewport: { width: vp.width, height: vp.height } });
      await ctx.addInitScript(() => {
        localStorage.setItem('stand_token', 'test-token');
        localStorage.setItem('stand_locale', 'zh-CN');
      });

      // ── Step 1: Enter Device A (dev-a), open alpha.md & beta.md + favorite alpha.md ──
      const conn1 = await wireConsoleRoutes(ctx, state);
      await conn1.page.goto(BASE + '/index.html');
      await conn1.page.waitForSelector('#activity-bar', { state: 'attached', timeout: 20000 });
      await conn1.page.waitForTimeout(300);

      await conn1.page.evaluate(async () => {
        const { openWorkspaceItem } = await import('/js/canvas.js');
        const { toggleFavoritePath } = await import('/js/canvasFavorites.js');
        await openWorkspaceItem({ id: 'file:/dev-a/alpha.md', title: 'alpha.md', absPath: '/dev-a/alpha.md', itemType: 'markdown', content: '# Device A Alpha\n\nSecret content of device A alpha.', pinned: true });
        await openWorkspaceItem({ id: 'file:/dev-a/beta.md', title: 'beta.md', absPath: '/dev-a/beta.md', itemType: 'markdown', content: '# Device A Beta\n\nSecret content of device A beta.', pinned: true });
        toggleFavoritePath({ path: '/dev-a/alpha.md', title: 'alpha.md' });
      });

      await expect(conn1.page.locator('.canvas-tab-pane[data-tab-id="file:/dev-a/alpha.md"]')).toBeAttached({ timeout: 10000 });
      await expect(conn1.page.locator('.canvas-tab-pane[data-tab-id="file:/dev-a/beta.md"]')).toBeAttached({ timeout: 10000 });
      await expect.poll(() => state.devices['dev-a'].tabsPutLog.length, { timeout: 5000 }).toBeGreaterThan(0);
      await expect.poll(() => state.devices['dev-a'].favorites.length, { timeout: 5000 }).toBeGreaterThan(0);
      await captureShot(conn1.page, `${vp.name}-dev-a-tabs.png`);

      // Verify localStorage has NO bare un-scoped keys and DOES have dev-a scoped keys
      const lsAfterA = await conn1.page.evaluate(() => Object.keys(localStorage));
      expect(lsAfterA.some((k) => k === 'stand_canvas_tabs')).toBe(false);
      expect(lsAfterA.some((k) => k === 'stand_canvas_favorites_v1')).toBe(false);
      expect(lsAfterA.some((k) => k.includes('dev-a') && k.includes('canvas_tabs'))).toBe(true);
      await conn1.page.close();

      // ── Step 2: Switch to Device B (dev-b) on SAME origin with cold-start identity delay + unscoped cookie pointing to dev-a + legacy bare key poison ──
      state.currentDevice = 'dev-b';
      state.unscopedCookieDevice = 'dev-a';
      state.identityDelayMs = 250;
      const conn2 = await wireConsoleRoutes(ctx, state);
      await conn2.page.addInitScript(() => {
        // Poison bare keys to verify cold-start race never reads them
        localStorage.setItem('stand_canvas_tabs', JSON.stringify({
          v: 2,
          tabs: [{ id: 'file:/dev-a/alpha.md', title: 'alpha.md', type: 'markdown', absPath: '/dev-a/alpha.md', pinned: true, closable: true }],
        }));
        localStorage.setItem('stand_canvas_favorites_v1', JSON.stringify([
          { path: '/dev-a/alpha.md', title: 'alpha.md', kind: 'markdown' },
        ]));
      });
      await conn2.page.goto(BASE + '/index.html');
      await conn2.page.waitForSelector('#activity-bar', { state: 'attached', timeout: 20000 });
      await conn2.page.waitForTimeout(600);

      // Device B must have ZERO tabs/favorites from Device A, and dev-b localStorage must NOT be poisoned
      await expect(conn2.page.locator('.canvas-tab-pane[data-tab-id="file:/dev-a/alpha.md"]')).toHaveCount(0);
      await expect(conn2.page.locator('.canvas-tab-pane[data-tab-id="file:/dev-a/beta.md"]')).toHaveCount(0);
      const devBLocalPoisoned = await conn2.page.evaluate(() => {
        const raw = localStorage.getItem('stand_canvas_tabs::dev-b') || '';
        return raw.includes('/dev-a/');
      });
      expect(devBLocalPoisoned).toBe(false);
      const devBFavs = await conn2.page.evaluate(async () => {
        const { loadFavorites } = await import('/js/canvasFavorites.js');
        return loadFavorites();
      });
      expect(devBFavs).toEqual([]);
      // Device B backend must NOT have received Device A's tabs or favorites
      expect(state.devices['dev-b'].tabsPutLog.some((b) => JSON.stringify(b).includes('/dev-a/'))).toBe(false);
      expect(state.devices['dev-b'].favoritesPutLog.some((b) => JSON.stringify(b).includes('/dev-a/'))).toBe(false);
      await captureShot(conn2.page, `${vp.name}-dev-b-clean.png`);

      // ── Step 3: Open independent tab & favorite on Device B ──
      state.identityDelayMs = 0;
      state.unscopedCookieDevice = '';
      await conn2.page.evaluate(async () => {
        const { openWorkspaceItem } = await import('/js/canvas.js');
        const { toggleFavoritePath } = await import('/js/canvasFavorites.js');
        await openWorkspaceItem({ id: 'file:/dev-b/gamma.md', title: 'gamma.md', absPath: '/dev-b/gamma.md', itemType: 'markdown', content: '# Device B Gamma\n\nIndependent content of device B gamma.', pinned: true });
        toggleFavoritePath({ path: '/dev-b/gamma.md', title: 'gamma.md' });
      });
      await expect(conn2.page.locator('.canvas-tab-pane[data-tab-id="file:/dev-b/gamma.md"]')).toBeAttached({ timeout: 10000 });
      await expect.poll(() => state.devices['dev-b'].tabsPutLog.length, { timeout: 5000 }).toBeGreaterThan(0);
      await captureShot(conn2.page, `${vp.name}-dev-b-own-tab.png`);

      // Reload Device B and verify only gamma.md restores (never alpha.md/beta.md) + zero horizontal overflow on mobile
      await conn2.page.reload();
      await conn2.page.waitForSelector('#activity-bar', { state: 'attached', timeout: 20000 });
      await expect(conn2.page.locator('.canvas-tab-pane[data-tab-id="file:/dev-b/gamma.md"]')).toBeAttached({ timeout: 10000 });
      await expect(conn2.page.locator('.canvas-tab-pane[data-tab-id="file:/dev-a/alpha.md"]')).toHaveCount(0);
      const overflowB = await conn2.page.evaluate(() => document.documentElement.scrollWidth > window.innerWidth);
      expect(overflowB).toBe(false);

      // ── Step 4: Switch BACK to Device A (in-page WS serverConfig switch) ──
      state.currentDevice = 'dev-a';
      conn2.sendFrame({
        type: 'serverConfig',
        deviceId: 'dev-a',
        version: '0.0.0-test',
        thinking: { mode: 'off' },
        workSchedule: { enabled: false, segments: [] },
        freezeState: { enabled: false, frozen: false },
        stt: { sttConfigured: false },
        mcpServers: [],
      });

      // Device B's tab must disappear immediately, Device A's tabs & favorites must restore
      await expect(conn2.page.locator('.canvas-tab-pane[data-tab-id="file:/dev-b/gamma.md"]')).toHaveCount(0, { timeout: 10000 });
      await expect(conn2.page.locator('.canvas-tab-pane[data-tab-id="file:/dev-a/alpha.md"]')).toBeAttached({ timeout: 10000 });
      await expect(conn2.page.locator('.canvas-tab-pane[data-tab-id="file:/dev-a/beta.md"]')).toBeAttached({ timeout: 10000 });

      await expect.poll(async () => {
        const favs = await conn2.page.evaluate(async () => {
          const { loadFavorites } = await import('/js/canvasFavorites.js');
          return loadFavorites().map((f) => f.path);
        });
        return favs;
      }, { timeout: 5000 }).toEqual(['/dev-a/alpha.md']);

      // ── Step 5: Same-tab navigation via ?ticket= without ?device= must NOT stay pinned to dev-a ──
      state.currentDevice = 'dev-b';
      await conn2.page.goto(BASE + '/index.html?ticket=tk-dev-b');
      await conn2.page.waitForSelector('#activity-bar', { state: 'attached', timeout: 20000 });
      await expect(conn2.page.locator('.canvas-tab-pane[data-tab-id="file:/dev-b/gamma.md"]')).toBeAttached({ timeout: 10000 });
      await expect(conn2.page.locator('.canvas-tab-pane[data-tab-id="file:/dev-a/alpha.md"]')).toHaveCount(0);
      expect(conn2.errors).toEqual([]);
      await ctx.close();
    });
  });
}
