// win-path-picker-cross-drive.spec.mjs — Windows 路径选择器跨盘选择回归测试（本机 + 跨设备 + POSIX 零回归 + 实拍截图）。
// Run:
//   node node_modules/@playwright/test/cli.js test tests/win-path-picker-cross-drive.spec.mjs --workers=1 --reporter=line

import { test, expect } from '@playwright/test';
import { readFileSync, mkdirSync } from 'node:fs';
import { join, dirname, extname, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const ROOT = join(HERE, '..');
const WEB = join(ROOT, 'src', 'main', 'resources', 'web');
// Primary checkout's .stand/tmp/<wt>/evidence (outside checkout)
const EVID_DIR = join(ROOT, '..', '..', 'tmp', 'win-path-picker-cross-drive', 'evidence');
const MIME = {
  '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css',
  '.svg': 'image/svg+xml', '.png': 'image/png', '.ico': 'image/x-icon',
  '.json': 'application/json', '.woff2': 'font/woff2', '.woff': 'font/woff',
  '.ttf': 'font/ttf',
};
const ROOT_SID = 'win-picker-root';

const ROSTER = {
  loggedIn: true,
  device: { id: 'dev-self', name: 'DESKTOP-LOCAL', platform: 'win32' },
  peers: [
    { deviceId: 'dev-win', deviceName: 'PC-Win-Peer', online: true, directOnline: true },
    { deviceId: 'dev-mac', deviceName: 'Studio-M2', online: true, directOnline: true },
  ],
};

// Mock Windows local & remote filesystems + POSIX remote filesystem
const WIN_FS = {
  '/': ['C:\\', 'D:\\', 'E:\\'],
  'C:\\': ['Users', 'Windows', 'Program Files'],
  'C:\\Users': ['admin', 'Public'],
  'C:\\Users\\admin': ['Desktop', 'Documents', 'app'],
  'C:\\Users\\admin\\app': ['src'],
  'D:\\': ['projects', 'work', 'datasets'],
  'D:\\projects': ['stand', 'demo-app'],
  'E:\\': ['work', 'backups'],
  'E:\\work': ['notes'],
};

const POSIX_FS = {
  '/': ['Users', 'Volumes', 'tmp'],
  '/Users': ['kai'],
  '/Users/kai': ['code'],
};

function normWinLookup(p) {
  if (!p || p === '/' || p === '\\') return '/';
  const s = p.replace(/\//g, '\\').replace(/\\+$/, '');
  if (/^[A-Za-z]:$/.test(s)) return s.toUpperCase() + '\\';
  return s.replace(/^[a-z]:/, (m) => m.toUpperCase());
}

async function bootApp(page, { theme = 'light', viewport = null } = {}) {
  if (viewport) await page.setViewportSize(viewport);
  await page.emulateMedia({ colorScheme: theme });
  const outbox = [];
  const pageErrors = [];
  page.on('pageerror', (e) => {
    const s = String(e.stack || e.message || '');
    if (/workerMain\.js/.test(s)) return;
    pageErrors.push(e.message);
  });
  await page.addInitScript((th) => {
    localStorage.setItem('nebflow_token', 'e2e-token');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('theme', th);
    localStorage.removeItem('nebflow_explorer_root');
    localStorage.removeItem('nebflow_explorer_root_device');
  }, theme);
  await page.route('**/*', (route) => {
    const url = new URL(route.request().url());
    let p = decodeURIComponent(url.pathname);
    if (p === '/') p = '/index.html';
    if (p.startsWith('/api/')) {
      if (p === '/api/neblink/status') {
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(ROSTER) });
      }
      return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
    }
    const file = normalize(join(WEB, p));
    if (!file.startsWith(WEB)) return route.fulfill({ status: 403, body: 'forbidden' });
    try {
      return route.fulfill({ status: 200, contentType: MIME[extname(file)] || 'application/octet-stream', body: readFileSync(file) });
    } catch {
      return route.fulfill({ status: 404, body: 'not found' });
    }
  });
  await page.routeWebSocket(/\/ws/, (ws) => {
    const sendConfig = () => ws.send(JSON.stringify({ type: 'configData', config: '{}', configured: true, onboarding: 'done' }));
    const sendSessions = () => ws.send(JSON.stringify({
      type: 'sessionList',
      sessions: [{ id: ROOT_SID, name: 'root', agentName: 'Nebula' }],
      folders: [], activeId: ROOT_SID,
    }));
    sendConfig();
    sendSessions();
    ws.onMessage((raw) => {
      let msg; try { msg = JSON.parse(raw); } catch { return; }
      outbox.push(msg);
      if (msg.type === 'getConfig') sendConfig();
      else if (msg.type === 'getSessions' || msg.type === 'listSessions') sendSessions();
      else if (msg.type === 'getHistory') {
        ws.send(JSON.stringify({ type: 'historyPage', sessionId: msg.sessionId, messages: [], hasMore: false, offset: 0 }));
      } else if (msg.type === 'wsBrowse.list') {
        if (msg.device === 'dev-mac') {
          const req = msg.path === '~' ? '/' : msg.path;
          const entries = POSIX_FS[req] || [];
          ws.send(JSON.stringify({ type: 'wsBrowseList', path: req, resolvedPath: req, entries, device: 'dev-mac' }));
        } else if (msg.device === 'dev-win') {
          const req = msg.path === '~' ? 'C:\\Users\\admin' : normWinLookup(msg.path);
          const entries = WIN_FS[req] || [];
          ws.send(JSON.stringify({ type: 'wsBrowseList', path: req, resolvedPath: req, entries, device: 'dev-win' }));
        } else {
          const home = 'C:\\Users\\admin';
          const req = msg.path === '~' ? home : normWinLookup(msg.path);
          const entries = WIN_FS[req];
          if (!entries) {
            ws.send(JSON.stringify({ type: 'wsBrowseList', path: req, home, entries: [], error: 'not a directory' }));
          } else {
            ws.send(JSON.stringify({ type: 'wsBrowseList', path: req, home, entries }));
          }
        }
      } else if (msg.type === 'browsePath') {
        const home = 'C:\\Users\\admin';
        const req = msg.path === '~' ? home : normWinLookup(msg.path);
        const list = WIN_FS[req];
        if (!list) {
          ws.send(JSON.stringify({
            type: 'browseResult',
            path: msg.path,
            entries: [],
            total: 0,
            truncated: false,
            query: msg.query || '',
            errorKind: 'invalid-path',
            error: `No such directory: ${msg.path}`,
          }));
        } else {
          const q = (msg.query || '').trim().toLowerCase();
          const filtered = q ? list.filter((n) => n.toLowerCase().includes(q)) : list;
          ws.send(JSON.stringify({
            type: 'browseResult',
            path: req,
            entries: filtered.map((n) => ({
              name: n,
              path: req === '/' ? n : (req.endsWith('\\') ? req + n : req + '\\' + n),
            })),
            total: filtered.length,
            truncated: false,
            query: msg.query || '',
          }));
        }
      }
    });
  });
  await page.goto('http://localhost:1/');
  await page.evaluate((th) => {
    document.documentElement.setAttribute('data-theme', th);
  }, theme);
  await page.waitForFunction(async (sid) => {
    const s = (await import('/js/state.js')).default;
    return s.activeSessionId === sid && s.ws && s.ws.readyState === 1;
  }, ROOT_SID, { timeout: 15000 });
  await page.waitForTimeout(250);
  return { outbox, pageErrors };
}

async function openPickerDirect(page, opts = {}) {
  await page.evaluate(async (o) => {
    window.__picked = null;
    const m = await import('/js/workspacePicker.js');
    m.openPicker({
      onPick: (p, d) => { window.__picked = { p, d: d || null }; },
      onCancel: () => {},
      ...o,
    });
  }, opts);
  await page.waitForSelector('.wsp-list', { timeout: 5000 });
}

test.setTimeout(120_000);

test('1. Local Windows: step up from C:\\Users\\admin to drive list and pick D:\\projects', async ({ page }) => {
  const { pageErrors } = await bootApp(page, { theme: 'light', viewport: { width: 1440, height: 900 } });
  await openPickerDirect(page);

  // Initial: C:\Users\admin (Desktop, Documents, app)
  await expect(page.locator('.wsp-list .wsp-row-name', { hasText: 'Desktop' })).toBeVisible();
  // Breadcrumbs: 此电脑 / 主目录
  await expect(page.locator('.wsp-crumbs')).toContainText('此电脑');
  await expect(page.locator('.wsp-crumbs')).toContainText('主目录');

  // Step up: C:\Users\admin -> C:\Users -> C:\ -> / (drive list)
  await page.click('.wsp-up-row');
  await expect(page.locator('.wsp-list .wsp-row-name', { hasText: 'admin' })).toBeVisible();
  await page.click('.wsp-up-row');
  await expect(page.locator('.wsp-list .wsp-row-name', { hasText: 'Users' })).toBeVisible();
  await page.click('.wsp-up-row');

  // Now at drive list (/): sees C:\, D:\, E:\; no '..' row; pickBtn disabled
  await expect(page.locator('.wsp-up-row')).toHaveCount(0);
  await expect(page.locator('.wsp-list .wsp-drive .wsp-row-name')).toHaveText(['C:\\', 'D:\\', 'E:\\']);
  await expect(page.locator('.wsp-pick')).toBeDisabled();

  // Capture Desktop Light (drive list)
  mkdirSync(EVID_DIR, { recursive: true });
  await page.screenshot({ path: join(EVID_DIR, 'desktop-light-drives.png') });

  // Enter D:\ -> D:\projects -> pick
  await page.locator('.wsp-list .wsp-drive', { hasText: 'D:\\' }).click();
  await expect(page.locator('.wsp-list .wsp-row-name', { hasText: 'projects' })).toBeVisible();
  await expect(page.locator('.wsp-pick')).toBeEnabled();
  await page.locator('.wsp-list .wsp-dir', { hasText: 'projects' }).click();
  await expect(page.locator('.wsp-list .wsp-row-name', { hasText: 'stand' })).toBeVisible();
  await expect(page.locator('.wsp-crumbs')).toContainText('D:');
  await expect(page.locator('.wsp-crumbs')).toContainText('projects');

  // Capture Desktop Light (inside D:\projects)
  await page.screenshot({ path: join(EVID_DIR, 'desktop-light-d-drive.png') });

  await page.click('.wsp-pick');
  const picked = await page.evaluate(() => window.__picked);
  expect(picked).toEqual({ p: 'D:\\projects', d: null });
  expect(pageErrors).toEqual([]);
});

test('2. Local Windows: breadcrumb "此电脑" jump & goto input cross-drive jump', async ({ page }) => {
  const { pageErrors } = await bootApp(page, { theme: 'dark', viewport: { width: 1440, height: 900 } });
  await openPickerDirect(page);

  // Enter app -> C:\Users\admin\app
  await page.locator('.wsp-list .wsp-dir', { hasText: 'app' }).click();
  await expect(page.locator('.wsp-list .wsp-row-name', { hasText: 'src' })).toBeVisible();

  // Click leftmost "此电脑" breadcrumb -> jumps straight to drive list
  await page.locator('.wsp-crumb', { hasText: '此电脑' }).click();
  await expect(page.locator('.wsp-list .wsp-drive .wsp-row-name')).toHaveText(['C:\\', 'D:\\', 'E:\\']);

  // Capture Desktop Dark (drive list)
  mkdirSync(EVID_DIR, { recursive: true });
  await page.screenshot({ path: join(EVID_DIR, 'desktop-dark-drives.png') });

  // Use goto input to jump directly to E:/work
  await page.fill('.wsp-goto-input', 'E:/work');
  await page.click('.wsp-goto-btn');
  await expect(page.locator('.wsp-list .wsp-row-name', { hasText: 'notes' })).toBeVisible();
  await expect(page.locator('.wsp-crumbs')).toContainText('E:');
  await expect(page.locator('.wsp-crumbs')).toContainText('work');

  await page.click('.wsp-pick');
  const picked = await page.evaluate(() => window.__picked);
  expect(picked).toEqual({ p: 'E:\\work', d: null });
  expect(pageErrors).toEqual([]);
});

test('3. Cross-device Windows peer + POSIX peer zero-regression + Mobile capture', async ({ page }) => {
  const { pageErrors } = await bootApp(page, { theme: 'light', viewport: { width: 390, height: 844 } });
  await openPickerDirect(page);

  // Switch to remote Windows peer PC-Win-Peer
  await page.click('.wsp-dev-btn');
  await page.locator('.wsp-dev-row .dev-item', { hasText: 'PC-Win-Peer' }).click();
  await expect(page.locator('.wsp-list .wsp-drive .wsp-row-name')).toHaveText(['C:\\', 'D:\\', 'E:\\']);
  await expect(page.locator('.wsp-pick')).toBeDisabled();

  // Capture Mobile (390x844) remote Windows drive list
  mkdirSync(EVID_DIR, { recursive: true });
  await page.screenshot({ path: join(EVID_DIR, 'mobile-drives.png') });

  // Enter C:\ -> .. back to / -> enter D:\ -> D:\projects -> pick
  await page.locator('.wsp-list .wsp-drive', { hasText: 'C:\\' }).click();
  await expect(page.locator('.wsp-list .wsp-row-name', { hasText: 'Users' })).toBeVisible();
  await page.click('.wsp-up-row');
  await expect(page.locator('.wsp-list .wsp-drive .wsp-row-name')).toHaveText(['C:\\', 'D:\\', 'E:\\']);
  await page.locator('.wsp-list .wsp-drive', { hasText: 'D:\\' }).click();
  await page.locator('.wsp-list .wsp-dir', { hasText: 'projects' }).click();
  await expect(page.locator('.wsp-list .wsp-row-name', { hasText: 'stand' })).toBeVisible();

  // Switch to remote POSIX peer Studio-M2: must NOT show '此电脑' virtual layer
  await page.click('.wsp-dev-btn');
  await page.locator('.wsp-dev-row .dev-item', { hasText: 'Studio-M2' }).click();
  await expect(page.locator('.wsp-list .wsp-row-name', { hasText: 'Volumes' })).toBeVisible();
  await expect(page.locator('.wsp-crumbs')).not.toContainText('此电脑');
  await expect(page.locator('.wsp-up-row')).toHaveCount(0);
  await expect(page.locator('.wsp-pick')).toBeEnabled();

  expect(pageErrors).toEqual([]);
});
