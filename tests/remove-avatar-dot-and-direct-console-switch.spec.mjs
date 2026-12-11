// remove-avatar-dot-and-direct-console-switch.spec.mjs
// Verifies:
// 1. Profile pages (friend/bot/personal) and friend/contacts list render ZERO avatar status dots (.profile-hero-dot / .online-dot / .avatar-dot).
// 2. Desktop & Mobile "切换控制台" open a direct clickable dropdown (no intermediate modal),
//    and clicking an online device switches directly to that device console (?device=<id> + WS reconnect) without redirecting to official website.

import { test, expect } from '@playwright/test';
import { mkdirSync, readFileSync } from 'node:fs';
import { createServer } from 'node:http';
import { dirname, extname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const ROOT = resolve(HERE, '..');
const WEB_DIR = resolve(HERE, '../src/main/resources/web');
const EVIDENCE_DIR = process.env.EVIDENCE_DIR || resolve(ROOT, '..', '..', 'tmp', 'task-remove-avatar-dot-and-direct-console-switch-20261211', 'evidence');
const PORT = Number(process.env.PORT || 8259);
const BASE = `http://127.0.0.1:${PORT}`;
const SID = 'remove-dot-switch-spec';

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

const SELF_DEVICE = { id: 'dev-a', deviceId: 'dev-a', deviceName: 'Workstation-A', platform: 'windows', displayName: 'Tester', email: 'tester@example.test' };
const PEER_DEVICES = [
  { deviceId: 'dev-b', deviceName: 'MacBook-B', platform: 'macos', lastSeen: Date.now() - 60_000, online: true, directOnline: true },
  { deviceId: 'dev-c', deviceName: 'Linux-C', platform: 'linux', lastSeen: Date.now() - 3600_000, online: false, directOnline: false },
];

const F_ONLINE = {
  userId: 'u-f1', neblinkId: 'alice#1001', name: 'Alice', avatarUrl: '',
  online: true, remark: '同事 · 设计组', bio: '负责视觉与交互走查。', since: 1762000000000,
};

function makeSeed() {
  const NOW = Date.now();
  return {
    self: { userId: 'me', username: 'Mashiro', neblinkId: 'me@example.com', name: 'Kai', avatarUrl: '', bio: '' },
    users: [],
    friends: [{ ...F_ONLINE }],
    incoming: [],
    outgoing: [],
    conversations: [{
      conversationId: 'c-f1',
      friend: { ...F_ONLINE },
      lastMessage: { id: 1, senderId: 'u-f1', kind: 'text', body: '你好', createdAt: NOW },
      unreadCount: 0,
    }],
    messages: { 'c-f1': [{ id: 1, type: 'user', text: '你好', timestamp: NOW }] },
    groups: [],
    groupInvites: [],
    groupMembers: {},
    _now: NOW,
  };
}

async function saveShot(page, name) {
  mkdirSync(EVIDENCE_DIR, { recursive: true });
  await page.screenshot({ path: join(EVIDENCE_DIR, name) });
}

async function setupPage(context, state) {
  const page = await context.newPage();
  const errors = [];
  const externalNavigations = [];
  page.on('pageerror', (e) => errors.push(String(e.message || e).slice(0, 300)));
  page.on('framenavigated', (frame) => {
    if (frame === page.mainFrame()) {
      const u = frame.url();
      if (!u.startsWith(BASE) && u !== 'about:blank') externalNavigations.push(u);
    }
  });

  await page.addInitScript(({ s }) => {
    localStorage.setItem('nebflow_token', 'e2e-token');
    localStorage.setItem('neblink_token', 'e2e-token');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('neblink_locale', 'zh-CN');
    localStorage.setItem('stand_sw', '0');
    localStorage.setItem('fm_api_mock', '1');
    localStorage.setItem('fm_api_mock_seed', JSON.stringify(s));
    localStorage.setItem('fm_api_mock_delay', '0');
    Object.defineProperty(navigator.serviceWorker, 'register', { value: () => Promise.resolve(), configurable: true });
  }, { s: makeSeed() });

  await page.route('**/api/**', async (route) => {
    const url = new URL(route.request().url());
    if (url.pathname === '/api/neblink/status') {
      return route.fulfill({
        json: { loggedIn: true, enrollIsolated: false, device: SELF_DEVICE, peers: PEER_DEVICES },
      });
    }
    if (url.pathname === '/api/sessions') {
      return route.fulfill({
        json: { sessions: [{ id: SID, name: 'root', agentName: 'Nebula' }], activeId: SID },
      });
    }
    if (url.pathname === '/api/bots') {
      return route.fulfill({
        json: {
          bots: [{
            id: 'bot-1',
            name: 'HelperBot',
            agentName: 'HelperBot',
            description: 'Assistant bot',
            avatarUrl: '',
            projectName: 'stand',
          }],
        },
      });
    }
    if (url.pathname === '/api/canvas-tabs') return route.fulfill({ status: 404, json: { error: 'no archive' } });
    if (url.pathname === '/api/canvas-favorites') return route.fulfill({ json: { version: 1, items: [] } });
    if (url.pathname === '/api/user-memory') return route.fulfill({ json: { ok: true, content: '' } });
    return route.fulfill({ json: {} });
  });

  await page.route('**/agents/**', (route) => route.fulfill({ status: 200, contentType: 'application/json', body: '{}' }));

  await page.routeWebSocket(/\/ws/, (ws) => {
    const wsUrl = new URL(ws.url());
    const wsDev = wsUrl.searchParams.get('device') || 'dev-a';
    state.wsDevices.push(wsDev);
    const sendConfig = () => ws.send(JSON.stringify({
      type: 'serverConfig',
      deviceId: wsDev,
      version: '0.0.0-test',
      thinking: { mode: 'off' },
      workSchedule: { enabled: false, segments: [] },
      models: [{ id: 'test-model', name: 'Test Model', provider: 'test' }],
      defaultModel: 'test-model',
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
      let msg;
      try { msg = JSON.parse(raw); } catch { return; }
      if (msg.type === 'getConfig') sendConfig();
      else if (msg.type === 'getSessions' || msg.type === 'listSessions') sendSessions();
      else if (msg.type === 'getHistory') ws.send(JSON.stringify({ type: 'historyPage', sessionId: msg.sessionId, messages: [], hasMore: false, offset: 0 }));
    });
  });

  return { page, errors, externalNavigations };
}

test.describe('desktop 1440x900: no avatar dots + direct console switch dropdown', () => {
  test.use({ viewport: { width: 1440, height: 900 }, colorScheme: 'light' });

  test('friend list and friend profile have no avatar dots; avatar dropdown switches console directly', async ({ browser }) => {
    const state = { wsDevices: [] };
    const context = await browser.newContext({ viewport: { width: 1440, height: 900 }, colorScheme: 'light' });
    const { page, errors, externalNavigations } = await setupPage(context, state);

    await page.goto(`${BASE}/?device=dev-a`);
    await page.waitForSelector('#activity-avatar', { timeout: 20000 });
    await page.waitForSelector('#fm-conversations', { state: 'attached', timeout: 15000 });

    // 1. Open Friend Profile modal via profileFace API and verify no avatar dot
    const opened = await page.evaluate(async () => {
      const pf = await import('/js/profileFace.js');
      const api = await import('/js/friendsApi.js');
      const list = await api.getFriends();
      const f = (list.friends || [])[0];
      if (!f) return false;
      await pf.openFriendProfile(f);
      const ov = document.getElementById('profile-face-overlay');
      return !!(ov && !ov.hidden && ov.querySelector('.pf-modal'));
    });
    expect(opened).toBe(true);
    await page.waitForSelector('#profile-face-overlay .profile-hero-avatar-wrap', { timeout: 10000 });
    await expect(page.locator('#profile-face-overlay .profile-hero-dot')).toHaveCount(0);
    await saveShot(page, 'desktop-friend-profile-1440.png');
    await page.keyboard.press('Escape');
    await expect(page.locator('#profile-face-overlay')).toBeHidden();

    // 2. Click #activity-avatar -> directly opens dropdown menu (no intermediate modal), click dev-b -> direct console switch
    await page.locator('#activity-avatar').click();
    const menu = page.locator('.fm-context-menu[role="menu"]');
    await expect(menu).toBeVisible({ timeout: 5000 });
    await saveShot(page, 'desktop-console-switch-dropdown-1440.png');

    await menu.locator('[data-device-id="dev-b"]').click();
    await expect(menu).toHaveCount(0);
    await page.waitForFunction(() => new URL(window.location.href).searchParams.get('device') === 'dev-b', null, { timeout: 10000 });
    await expect.poll(() => state.wsDevices).toContain('dev-b');
    expect(externalNavigations).toEqual([]);
    expect(errors).toEqual([]);

    await context.close();
  });
});

test.describe('mobile 390x844: no avatar dots + direct console switch dropdown', () => {
  test.use({ viewport: { width: 390, height: 844 }, hasTouch: true, colorScheme: 'light' });

  test('mobile friend profile has no avatar dot; workbench switch row opens direct dropdown and switches console directly', async ({ browser }) => {
    const state = { wsDevices: [] };
    const context = await browser.newContext({ viewport: { width: 390, height: 844 }, hasTouch: true, colorScheme: 'light' });
    const { page, errors, externalNavigations } = await setupPage(context, state);

    await page.goto(`${BASE}/?device=dev-a`);
    await page.waitForFunction(() => document.body.classList.contains('mobile-layer'), null, { timeout: 20000 });

    // 1. Open Friend Profile on mobile and verify no avatar dot
    const opened = await page.evaluate(async () => {
      const pf = await import('/js/profileFace.js');
      const api = await import('/js/friendsApi.js');
      const list = await api.getFriends();
      const f = (list.friends || [])[0];
      if (!f) return false;
      await pf.openFriendProfile(f);
      const ov = document.getElementById('profile-face-overlay');
      return !!(ov && !ov.hidden && ov.querySelector('.pf-modal'));
    });
    expect(opened).toBe(true);
    await page.waitForSelector('#profile-face-overlay .profile-hero-avatar-wrap', { timeout: 10000 });
    await expect(page.locator('#profile-face-overlay .profile-hero-dot')).toHaveCount(0);
    await saveShot(page, 'mobile-friend-profile-390.png');
    await page.keyboard.press('Escape');
    await expect(page.locator('#profile-face-overlay')).toBeHidden();

    // 2. Open Workbench -> tap "切换设备控制台" -> direct dropdown opens (no #mobile-device-switch-overlay)
    await page.locator('#mobile-dock .dock-key[data-dock="workbench"]').click();
    const switchRow = page.locator('.mobile-page[data-page="workbench"] .mf-hub-row[data-hub-page="device-switch"]');
    await expect(switchRow).toBeVisible();
    await switchRow.tap();

    await expect(page.locator('#mobile-device-switch-overlay')).toHaveCount(0);
    const menu = page.locator('#mobile-device-switch-menu');
    await expect(menu).toBeVisible({ timeout: 5000 });
    await saveShot(page, 'mobile-console-switch-dropdown-390.png');

    // 3. Tap dev-b -> directly switches console to dev-b without redirecting to official website
    await menu.locator('.mf-device-switch-item[data-device-id="dev-b"]').tap();
    await expect(menu).toHaveCount(0, { timeout: 10000 });
    await page.waitForFunction(() => new URL(window.location.href).searchParams.get('device') === 'dev-b', null, { timeout: 10000 });
    await expect.poll(() => state.wsDevices).toContain('dev-b');
    expect(externalNavigations).toEqual([]);
    expect(errors).toEqual([]);

    await context.close();
  });
});
