// settings-device-switcher.spec.mjs — 设置内设备切换器双端（桌面 1440×900 亮/暗 + 手机 390×844）回归验收
//
// 判据：
//   1. 设备区复用 profileDevices.js（/api/neblink/status），正确标出：
//      - 当前设备（.is-current + aria-current="true" + 本机标记，不可重复点击切换）；
//      - 其他在线设备（.is-switchable，可点击直达）；
//      - 离线设备（.is-offline + aria-disabled="true" + 不可直达提示，点击不跳转）；
//      - 零移除/退出按钮（[data-device-signout] 计数为 0）。
//   2. 点击其他在线设备 → 更新 URL ?device=<targetDeviceId>、触发 WS 重连到目标设备、
//      关闭/收起设置页进入目标设备控制台，且 Canvas 严格隔离（零残留设备 A 页签/内容）。
//   3. 桌面 1440×900 亮/暗、手机 390×844 零横向溢出。

import { test, expect } from '@playwright/test';
import { mkdirSync, readFileSync } from 'node:fs';
import { createServer } from 'node:http';
import { dirname, extname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const WEB_DIR = resolve(HERE, '../src/main/resources/web');
const EVIDENCE_DIR = process.env.EVIDENCE_DIR || '';
const PORT = Number(process.env.PORT || 8249);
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
    res.writeHead(200, { 'Content-Type': MIME[extname(file)] || 'application/octet-stream' });
    res.end(body);
  } catch {
    if (!res.headersSent) { res.writeHead(404); res.end('not found'); }
  }
});

test.beforeAll(async () => { await new Promise((r) => server.listen(PORT, '127.0.0.1', r)); });
test.afterAll(async () => { await new Promise((r) => server.close(r)); });

const DOCS = {
  '/dev-a/alpha.md': { title: 'alpha.md', content: '# Device A Alpha\n\nSecret content of device A alpha.' },
  '/dev-b/beta.md': { title: 'beta.md', content: '# Device B Beta\n\nIndependent content of device B beta.' },
};

const SELF_DEVICE = { id: 'dev-a', deviceId: 'dev-a', deviceName: 'Workstation-A', platform: 'windows', displayName: 'Tester', email: 'tester@example.test' };
const PEER_DEVICES = [
  { deviceId: 'dev-b', deviceName: 'MacBook-B', platform: 'macos', lastSeen: Date.now() - 120_000, online: true, directOnline: true },
  { deviceId: 'dev-c', deviceName: 'Linux-C', platform: 'linux', lastSeen: Date.now() - 3600_000, online: false, directOnline: false },
];

function makeBackendState() {
  return {
    wsDevices: [],
    devices: {
      'dev-a': { tabs: null, favorites: [] },
      'dev-b': { tabs: null, favorites: [] },
    },
  };
}

async function setupConsolePage(context, state, { locale = 'zh-CN' } = {}) {
  const page = await context.newPage();
  const errors = [];
  page.on('pageerror', (e) => errors.push(String(e.message || e).slice(0, 300)));

  await page.addInitScript(({ loc }) => {
    localStorage.setItem('nebflow_token', 'e2e-token');
    localStorage.setItem('nebflow_locale', loc);
    localStorage.setItem('stand_sw', '0');
    Object.defineProperty(navigator.serviceWorker, 'register', { value: () => Promise.resolve(), configurable: true });
  }, { loc: locale });

  await page.route('**/api/**', async (route) => {
    const url = new URL(route.request().url());
    const hdrDev = String(route.request().headers()['x-neblink-device-id'] || '').trim();
    const qDev = String(url.searchParams.get('device') || '').trim();
    const targetDevId = hdrDev || qDev || 'dev-a';
    const dev = state.devices[targetDevId] || state.devices['dev-a'];

    if (url.pathname === '/api/neblink/status') {
      return route.fulfill({
        json: {
          loggedIn: true,
          enrollIsolated: true,
          device: SELF_DEVICE,
          peers: PEER_DEVICES,
        },
      });
    }
    if (url.pathname === '/api/portal/status') {
      return route.fulfill({ json: { boundHost: { deviceId: targetDevId } } });
    }
    if (url.pathname === '/api/canvas-tabs') {
      if (route.request().method() === 'GET') {
        if (!dev.tabs) return route.fulfill({ status: 404, json: { error: 'no archive' } });
        return route.fulfill({ json: dev.tabs });
      }
      if (route.request().method() === 'PUT') {
        dev.tabs = route.request().postDataJSON();
        return route.fulfill({ json: { ok: true } });
      }
    }
    if (url.pathname === '/api/canvas-favorites') {
      if (route.request().method() === 'GET') {
        return route.fulfill({ json: { version: 1, items: dev.favorites } });
      }
      if (route.request().method() === 'PUT') {
        const body = route.request().postDataJSON();
        dev.favorites = Array.isArray(body?.items) ? body.items : [];
        return route.fulfill({ json: { ok: true, version: 1 } });
      }
    }
    if (url.pathname === '/api/remote-file') {
      const p = url.searchParams.get('path') || '';
      const doc = DOCS[p];
      if (!doc) return route.fulfill({ status: 404, json: { error: 'not found' } });
      return route.fulfill({ json: { content: doc.content, title: doc.title, path: p } });
    }
    if (url.pathname === '/api/user-memory') {
      return route.fulfill({ json: { ok: true, content: '' } });
    }
    return route.fulfill({ json: {} });
  });

  await page.route('**/agents/**', (route) => route.fulfill({ status: 200, contentType: 'application/json', body: '{}' }));

  await page.routeWebSocket(/\/ws/, (ws) => {
    const wsUrl = new URL(ws.url());
    const wsDev = wsUrl.searchParams.get('device') || 'dev-a';
    state.wsDevices.push(wsDev);
    const sendConfig = () => {
      ws.send(JSON.stringify({
        type: 'serverConfig',
        deviceId: wsDev,
        version: '0.0.0-test',
        thinking: { mode: 'off' },
        workSchedule: { enabled: false, segments: [] },
        freezeState: { enabled: false, frozen: false },
        stt: { sttConfigured: false },
        mcpServers: [],
      }));
      ws.send(JSON.stringify({
        type: 'configData',
        config: '{}',
        configured: true,
        onboarding: 'done',
      }));
    };
    sendConfig();
    ws.send(JSON.stringify({
      type: 'sessionList',
      sessions: [{ id: `root-${wsDev}`, name: `root-${wsDev}`, agentName: 'Nebula' }],
      folders: [],
      activeId: `root-${wsDev}`,
    }));
    ws.onMessage((raw) => {
      try {
        const msg = JSON.parse(raw);
        if (msg.type === 'getConfig') sendConfig();
        if ((msg.type === 'pop.readFile' || msg.type === 'openFile' || msg.type === 'readFile') && DOCS[msg.path]) {
          const doc = DOCS[msg.path];
          ws.send(JSON.stringify({
            type: 'fileContent',
            path: msg.path,
            absPath: msg.path,
            ...(msg.requestId ? { requestId: msg.requestId } : {}),
            content: doc.content,
            itemType: 'markdown',
            fileName: doc.title,
            size: doc.content.length,
          }));
        }
      } catch { /* ignore */ }
    });
  });

  return { page, errors };
}

async function openDocInCanvas(page, path) {
  const doc = DOCS[path];
  await page.evaluate(async ({ p, title, content }) => {
    const { openWorkspaceItem } = await import('/js/canvas.js');
    await openWorkspaceItem({
      id: `file:${p}`,
      title,
      absPath: p,
      itemType: 'markdown',
      content,
      pinned: true,
    });
  }, { p: path, title: doc.title, content: doc.content });
  await page.waitForSelector(`.canvas-tab[data-tab-id="file:${path}"]`, { state: 'attached', timeout: 10000 });
}

function saveShot(page, name) {
  if (!EVIDENCE_DIR) return Promise.resolve();
  mkdirSync(EVIDENCE_DIR, { recursive: true });
  return page.screenshot({ path: join(EVIDENCE_DIR, name), fullPage: false });
}

for (const scheme of ['light', 'dark']) {
  test.describe(`settings device switcher desktop 1440x900 (${scheme})`, () => {
    test.use({ viewport: { width: 1440, height: 900 }, colorScheme: scheme });

    test(`lists current/online/offline devices, switches cleanly to dev-b, and isolates Canvas (${scheme})`, async ({ browser }) => {
      const state = makeBackendState();
      const context = await browser.newContext({ viewport: { width: 1440, height: 900 }, colorScheme: scheme });
      const { page, errors } = await setupConsolePage(context, state);

      await page.goto(`${BASE}/?device=dev-a`);
      await page.waitForSelector('#activity-avatar', { timeout: 20000 });
      await openDocInCanvas(page, '/dev-a/alpha.md');
      await expect(page.locator('.canvas-tab[data-tab-id="file:/dev-a/alpha.md"]')).toHaveCount(1);

      // 1. Open top-left avatar menu: no raw i18n keys, includes device switcher
      await page.locator('#activity-avatar').click();
      const menu = page.locator('.fm-context-menu[role="menu"]');
      await expect(menu).toBeVisible({ timeout: 10000 });
      await expect(menu).not.toContainText('activity.openOfficialSite');
      await expect(menu.getByRole('menuitem', { name: '个人主页' })).toBeVisible();
      await expect(menu.getByRole('menuitem', { name: '打开官网' })).toBeVisible();

      // Current device: dev-a
      const rowA = menu.locator('[data-device-id="dev-a"]');
      await expect(rowA).toHaveAttribute('data-device-current', '1');
      await expect(rowA).toHaveAttribute('aria-checked', 'true');
      await expect(rowA).toHaveAttribute('data-device-switchable', '0');

      // Online peer: dev-b
      const rowB = menu.locator('[data-device-id="dev-b"]');
      await expect(rowB).toHaveAttribute('data-device-switchable', '1');

      // Offline peer: dev-c
      const rowC = menu.locator('[data-device-id="dev-c"]');
      await expect(rowC).toHaveAttribute('aria-disabled', 'true');
      await expect(rowC).toHaveAttribute('data-device-switchable', '0');

      await saveShot(page, `desktop-avatar-menu-1440-${scheme}.png`);

      // Clicking current device or offline device must NOT switch
      await rowA.click({ force: true });
      await expect(menu).toBeVisible();
      expect(new URL(page.url()).searchParams.get('device')).toBe('dev-a');

      await rowC.click({ force: true });
      await expect(menu).toBeVisible();
      expect(new URL(page.url()).searchParams.get('device')).toBe('dev-a');

      // 2. Open personal profile modal: device switcher removed, centered hero + settings-style groups
      await menu.getByRole('menuitem', { name: '个人主页' }).click();
      await page.waitForSelector('#settings-profile-overlay:not([hidden])', { timeout: 10000 });
      const overlay = page.locator('#settings-profile-overlay');
      await expect(overlay.locator('#settings-profile-devices')).toHaveCount(0);
      await expect(overlay.locator('.pd-device-row')).toHaveCount(0);
      await expect(overlay.locator('.sp-hero .sp-avatar-frame')).toBeVisible();
      await expect(overlay.locator('.set-card')).toHaveCount(2);
      await expect(overlay.locator('#settings-profile-memory .md-doc-toolbar')).toHaveCount(0);
      const sourceFab = overlay.locator('#sp-memory-source-fab');
      const saveFab = overlay.locator('#sp-memory-save-fab');
      await expect(sourceFab).toBeVisible();
      await expect(saveFab).toBeVisible();
      await expect(sourceFab).toHaveAttribute('aria-pressed', 'false');
      await sourceFab.click();
      await expect(sourceFab).toHaveAttribute('aria-pressed', 'true');
      await sourceFab.click();
      await expect(sourceFab).toHaveAttribute('aria-pressed', 'false');

      // Solid opaque surface, centered header title + left close button, & centered hero alignment
      const modalSurface = await page.evaluate(() => {
        const ov = document.getElementById('settings-profile-overlay');
        const box = ov?.querySelector('.settings-profile-modal');
        const head = ov?.querySelector('.sp-modal-head');
        const closeBtn = ov?.querySelector('#settings-profile-close');
        const titleEl = ov?.querySelector('.sp-modal-title');
        const hero = ov?.querySelector('.sp-hero');
        const av = ov?.querySelector('.sp-avatar-frame');
        if (!ov || !box || !head || !closeBtn || !titleEl || !hero || !av) return null;
        const ovCs = getComputedStyle(ov);
        const boxCs = getComputedStyle(box);
        const r = box.getBoundingClientRect();
        const cr = closeBtn.getBoundingClientRect();
        const tr = titleEl.getBoundingClientRect();
        const hr = hero.getBoundingClientRect();
        const ar = av.getBoundingClientRect();
        const hitCenter = document.elementFromPoint(r.left + r.width / 2, r.top + r.height / 2);
        const hitBottom = document.elementFromPoint(r.left + r.width / 2, r.bottom - 8);
        return {
          ovOpacity: Number(ovCs.opacity),
          ovZ: Number(ovCs.zIndex),
          bg: boxCs.backgroundColor,
          backdrop: boxCs.backdropFilter,
          centerInsideModal: !!hitCenter && box.contains(hitCenter),
          bottomInsideModal: !!hitBottom && box.contains(hitBottom),
          heroAvatarOffset: Math.abs((ar.left + ar.width / 2) - (hr.left + hr.width / 2)),
          closeLeftOfTitle: cr.right <= tr.left,
          titleCenterOffset: Math.abs((tr.left + tr.width / 2) - (r.left + r.width / 2)),
        };
      });
      expect(modalSurface).not.toBeNull();
      expect(modalSurface.ovOpacity).toBe(1);
      expect(modalSurface.ovZ).toBeGreaterThanOrEqual(10020);
      expect(modalSurface.bg).toMatch(/^rgb\(\d+,\s*\d+,\s*\d+\)$/);
      expect(modalSurface.backdrop).toBe('none');
      expect(modalSurface.centerInsideModal).toBe(true);
      expect(modalSurface.bottomInsideModal).toBe(true);
      expect(modalSurface.heroAvatarOffset).toBeLessThanOrEqual(2);
      expect(modalSurface.closeLeftOfTitle).toBe(true);
      expect(modalSurface.titleCenterOffset).toBeLessThanOrEqual(2);

      await saveShot(page, `desktop-profile-1440-${scheme}.png`);
      await page.locator('#settings-profile-close').click();
      await expect(overlay).toBeHidden();

      // 3. Re-open avatar menu and click online peer dev-b -> switches to dev-b, updates ?device=dev-b, isolates Canvas
      await page.locator('#activity-avatar').click();
      await expect(menu).toBeVisible();
      await menu.locator('[data-device-id="dev-b"]').click();
      await expect(menu).toHaveCount(0);
      await page.waitForFunction(() => new URL(window.location.href).searchParams.get('device') === 'dev-b', null, { timeout: 10000 });
      await page.waitForFunction(() => !document.querySelector('.canvas-tab[data-tab-id="file:/dev-a/alpha.md"]'), null, { timeout: 10000 });
      await expect.poll(() => state.wsDevices).toContain('dev-b');

      // Re-open avatar menu: dev-b is now current, dev-a is switchable
      await page.locator('#activity-avatar').click();
      await expect(menu).toBeVisible();
      await expect(menu.locator('[data-device-id="dev-b"]')).toHaveAttribute('data-device-current', '1');
      await expect(menu.locator('[data-device-id="dev-a"]')).toHaveAttribute('data-device-switchable', '1');

      expect(errors).toEqual([]);
      await context.close();
    });
  });
}

for (const scheme of ['light', 'dark']) {
  test.describe(`settings device switcher mobile 390x844 (${scheme})`, () => {
    test.use({ viewport: { width: 390, height: 844 }, hasTouch: true, colorScheme: scheme });

    test(`zero horizontal overflow, workbench device switch sheet switches cleanly, and isolates Canvas (${scheme})`, async ({ browser }) => {
      const state = makeBackendState();
      const context = await browser.newContext({ viewport: { width: 390, height: 844 }, hasTouch: true, colorScheme: scheme });
      const { page, errors } = await setupConsolePage(context, state);

      await page.goto(`${BASE}/?device=dev-a`);
      await page.waitForFunction(() => document.body.classList.contains('mobile-layer'), null, { timeout: 20000 });
      await openDocInCanvas(page, '/dev-a/alpha.md');

      // 1. Navigate to workbench -> me page: verify device list is removed from me page
      await page.locator('#mobile-dock .dock-key[data-dock="workbench"]').click();
      await page.locator('.mobile-page[data-page="workbench"] .mf-me-entry').click();
      await page.waitForFunction(() => document.querySelector('.mobile-page[data-page="me"]')?.classList.contains('live'), null, { timeout: 15000 });
      const mePage = page.locator('.mobile-page[data-page="me"]');
      await expect(mePage.locator('.pd-device-row')).toHaveCount(0);
      await saveShot(page, `mobile-me-390-${scheme}.png`);
      await page.locator('.mobile-page[data-page="me"] .mobile-back-btn').click();

      // 2. In workbench, tap "切换设备控制台" row -> opens direct dropdown menu (no intermediate overlay)
      const switchRow = page.locator('.mobile-page[data-page="workbench"] .mf-hub-row[data-hub-page="device-switch"]');
      await expect(switchRow).toBeVisible();
      await expect(switchRow).toHaveAttribute('aria-expanded', 'false');
      await saveShot(page, `mobile-workbench-390-${scheme}.png`);
      await switchRow.tap();

      await expect(page.locator('#mobile-device-switch-overlay')).toHaveCount(0);
      const menu = page.locator('#mobile-device-switch-menu');
      await expect(menu).toBeVisible({ timeout: 10000 });
      await expect(switchRow).toHaveAttribute('aria-expanded', 'true');

      // Verify it is a compact solid-surface dropdown popover (not a fullscreen modal) + zero horizontal overflow
      const layout = await page.evaluate(() => {
        const docOverflow = document.documentElement.scrollWidth - document.documentElement.clientWidth;
        const m = document.getElementById('mobile-device-switch-menu');
        const r = m ? m.getBoundingClientRect() : null;
        const cs = m ? getComputedStyle(m) : null;
        return {
          docOverflow,
          width: r ? r.width : 0,
          height: r ? r.height : 0,
          bg: cs ? cs.backgroundColor : '',
        };
      });
      expect(layout.docOverflow).toBeLessThanOrEqual(0);
      expect(layout.height).toBeGreaterThan(40);
      expect(layout.height).toBeLessThan(400);
      expect(layout.bg).toMatch(/^rgb\(\d+,\s*\d+,\s*\d+\)$/);

      const rowA = menu.locator('.mf-device-switch-item[data-device-id="dev-a"]');
      const rowB = menu.locator('.mf-device-switch-item[data-device-id="dev-b"]');
      const rowC = menu.locator('.mf-device-switch-item[data-device-id="dev-c"]');
      await expect(rowA).toHaveAttribute('data-device-current', '1');
      await expect(rowA).toHaveAttribute('aria-current', 'true');
      await expect(rowB).toHaveAttribute('data-device-switchable', '1');
      await expect(rowC).toHaveAttribute('aria-disabled', 'true');

      await saveShot(page, `mobile-device-switch-390-${scheme}.png`);

      // Tapping offline device keeps dropdown open and stays on dev-a
      await rowC.click({ force: true });
      await page.waitForTimeout(150);
      await expect(menu).toBeVisible();
      expect(new URL(page.url()).searchParams.get('device')).toBe('dev-a');

      // Tapping online peer dev-b closes dropdown and enters target device console directly
      await rowB.tap();
      await expect(menu).toHaveCount(0, { timeout: 10000 });
      await expect(switchRow).toHaveAttribute('aria-expanded', 'false');
      await page.waitForFunction(() => new URL(window.location.href).searchParams.get('device') === 'dev-b', null, { timeout: 10000 });
      await page.waitForFunction(() => !document.querySelector('.canvas-tab[data-tab-id="file:/dev-a/alpha.md"]'), null, { timeout: 10000 });
      await expect.poll(() => state.wsDevices).toContain('dev-b');

      expect(errors).toEqual([]);
      await context.close();
    });
  });
}
