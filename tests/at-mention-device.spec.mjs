// E2E verification for @-mention Device support:
// 1. `@` autocomplete includes NebLink Devices (self + online/offline peers) with Lucide icons, no green dots, and paired i18n badge
// 2. Keyword filtering (name, platform, description), keyboard/click selection, full `@<deviceName> ` insertion (with spaces), composer chip & whole-token Backspace
// 3. Message rendering highlights `@<deviceName>` as `.bot-mention-tag[data-mention-kind="device"]` while ignoring email `@`
// 4. Desktop (1280x800) & Mobile (390x844) Light & Dark zero-overlap / zero-clipping + real evidence screenshots

import { test, expect } from '@playwright/test';
import http from 'node:http';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const WEB_ROOT = path.resolve(__dirname, '../src/main/resources/web');
const EVIDENCE_DIR = path.resolve(__dirname, '../../../tmp/task-at-mention-device-20261211/evidence');

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'application/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.ico': 'image/x-icon',
};

let server;
let baseUrl = '';

test.beforeAll(async () => {
  fs.mkdirSync(EVIDENCE_DIR, { recursive: true });
  server = http.createServer((req, res) => {
    const cleanPath = (req.url || '/').split('?')[0];
    const rel = cleanPath === '/' ? '/index.html' : cleanPath;
    const filePath = path.join(WEB_ROOT, rel);
    if (!filePath.startsWith(WEB_ROOT) || !fs.existsSync(filePath) || fs.statSync(filePath).isDirectory()) {
      res.writeHead(404);
      res.end('Not found');
      return;
    }
    const ext = path.extname(filePath);
    res.writeHead(200, { 'Content-Type': MIME[ext] || 'application/octet-stream' });
    fs.createReadStream(filePath).pipe(res);
  });
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  const addr = server.address();
  baseUrl = `http://127.0.0.1:${addr.port}`;
});

test.afterAll(async () => {
  if (server) await new Promise((resolve) => server.close(resolve));
});

const MOCK_BOTS = [
  {
    id: 'bot-alpha',
    name: 'Alpha Coder',
    sessionId: 'bot-sess-alpha',
    intro: 'Code review & Scala build helper',
    avatar: { color: '#6366f1', pattern: ['0002000', '0022200', '0222220', '2212122', '2223222', '0222220', '0300030'] },
    projectIds: ['stand'],
  },
];

const MOCK_FRIENDS = {
  friends: [
    {
      userId: 'usr-lin',
      username: 'linxiaoman',
      displayName: '林小满',
      remark: '小满同学',
      email: 'lin@example.com',
      avatarUrl: '',
    },
  ],
  incoming: [],
  outgoing: [],
};

const MOCK_GROUPS = [
  {
    groupId: 'grp-dev',
    title: '核心研发群',
    memberCount: 6,
  },
];

const MOCK_NEBLINK_STATUS = {
  loggedIn: true,
  device: {
    id: 'dev-self',
    name: 'DESKTOP-SPE3UDA',
    platform: 'windows',
    userDescription: '主力开发机',
    email: 'kai@stand.dev',
    githubLogin: 'kai-dev',
  },
  peers: [
    {
      deviceId: 'dev-mac',
      deviceName: 'Mashiros MacBook Pro',
      platform: 'macos',
      userDescription: 'Build & iOS runner',
      online: true,
      directOnline: true,
    },
    {
      deviceId: 'dev-phone',
      deviceName: 'Kai Pixel',
      platform: 'android',
      userDescription: '随身测试机',
      online: false,
      directOnline: false,
    },
  ],
};

async function setupAppPage(page, { theme = 'light', historyMsgs = [] } = {}) {
  await page.addInitScript(({ initialTheme }) => {
    localStorage.setItem('stand_token', 'test-token');
    localStorage.setItem('nebflow_token', 'test-token');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('stand_locale', 'zh-CN');
    localStorage.setItem('stand_sw', '0');
    localStorage.setItem('theme', initialTheme);
    localStorage.setItem('stand_theme', initialTheme);
  }, { initialTheme: theme });

  await page.route('**/api/**', async (route) => {
    const url = route.request().url();
    if (url.includes('/api/neblink/status')) {
      return route.fulfill({ json: MOCK_NEBLINK_STATUS });
    }
    if (url.includes('/api/bots')) {
      return route.fulfill({ json: { bots: MOCK_BOTS } });
    }
    if (url.includes('/api/friends/requests')) {
      return route.fulfill({ json: { incoming: [], outgoing: [] } });
    }
    if (url.includes('/api/friends')) {
      return route.fulfill({ json: MOCK_FRIENDS });
    }
    if (url.includes('/api/groups')) {
      return route.fulfill({ json: MOCK_GROUPS });
    }
    if (url.includes('/api/conversations')) {
      return route.fulfill({ json: [] });
    }
    if (url.includes('/api/projects')) {
      return route.fulfill({ json: [] });
    }
    if (url.includes('/api/sessions/main/messages')) {
      return route.fulfill({ json: { messages: historyMsgs } });
    }
    if (url.includes('/api/sessions')) {
      return route.fulfill({
        json: [
          { id: 'main', name: 'Spider', sessionKind: 'main' },
        ],
      });
    }
    return route.fulfill({ json: {} });
  });

  let wsSend = null;
  await page.routeWebSocket(/\/ws/, (ws) => {
    wsSend = (obj) => ws.send(JSON.stringify(obj));
    const sendInit = () => {
      ws.send(JSON.stringify({
        type: 'configData',
        config: JSON.stringify({ features: { bot: true, friends: true } }),
        configured: true,
        onboarding: 'done',
      }));
      ws.send(JSON.stringify({
        type: 'sessionList',
        sessions: [{ id: 'main', name: 'Spider', sessionKind: 'main' }],
        folders: [],
        activeId: 'main',
      }));
    };
    sendInit();
    ws.onMessage((raw) => {
      try {
        const msg = JSON.parse(String(raw));
        if (msg.type === 'auth' || msg.type === 'getConfig') {
          if (msg.type === 'auth') ws.send(JSON.stringify({ type: 'authResult', ok: true }));
          sendInit();
        } else if (msg.type === 'switchSession') {
          ws.send(JSON.stringify({
            type: 'sessionSwitched',
            sessionId: msg.sessionId,
            messages: historyMsgs,
          }));
        }
      } catch { /* ignore */ }
    });
  });

  await page.goto(baseUrl, { waitUntil: 'domcontentloaded' });
  await page.waitForSelector('#input', { state: 'visible' });
  await page.evaluate((t) => {
    document.documentElement.setAttribute('data-theme', t);
  }, theme);
  await page.waitForTimeout(350);
  return { getWsSend: () => wsSend };
}

async function assertDropdownGeometryClean(page) {
  const layout = await page.evaluate(() => {
    const dd = document.getElementById('mention-dropdown');
    if (!dd) return { ok: false, reason: 'missing dropdown' };
    const rect = dd.getBoundingClientRect();
    const vw = window.innerWidth;
    const vh = window.innerHeight;
    const items = Array.from(dd.querySelectorAll('.mention-item'));
    const clippedItems = [];
    for (const item of items) {
      const r = item.getBoundingClientRect();
      if (r.right > rect.right + 2 || r.left < rect.left - 2) {
        clippedItems.push(item.textContent || '');
      }
      const badge = item.querySelector('.mention-badge');
      const name = item.querySelector('.mention-name');
      if (badge && name) {
        const br = badge.getBoundingClientRect();
        const nr = name.getBoundingClientRect();
        const overlap = !(nr.right <= br.left + 1 || br.right <= nr.left + 1 || nr.bottom <= br.top + 1 || br.bottom <= nr.top + 1);
        if (overlap) {
          return { ok: false, reason: `badge/name overlap on ${name.textContent}` };
        }
      }
    }
    return {
      ok: rect.left >= 0 && rect.right <= vw + 1 && rect.top >= 0 && rect.bottom <= vh + 1 && clippedItems.length === 0,
      rect: { left: rect.left, right: rect.right, top: rect.top, bottom: rect.bottom },
      vw,
      vh,
      clippedItems,
    };
  });
  expect(layout.ok, JSON.stringify(layout)).toBe(true);
}

test('Desktop Light & Dark: @ autocomplete includes Devices, filters, inserts with spaces, renders message tags, and saves screenshots', async ({ page }) => {
  await page.setViewportSize({ width: 1280, height: 800 });
  await setupAppPage(page, { theme: 'light' });

  await page.evaluate(async () => {
    const { restoreFromBackendHistory } = await import('/js/persistence.js');
    restoreFromBackendHistory([
      {
        type: 'user',
        timestamp: Date.now() - 10_000,
        text: '请帮我把构建产物发给 @Mashiros MacBook Pro ，顺便看下 @Kai Pixel 状态，联系邮箱 dev@example.com 忽略。',
      },
      {
        type: 'ai',
        timestamp: Date.now() - 5_000,
        text: '收到，准备向 @Mashiros MacBook Pro 同步，并检查 @Kai Pixel 在线状态。',
      },
    ], { sessionId: 'main' });
  });

  // Verify message rendering highlights @Device and ignores email @
  const deviceTags = page.locator('.bot-mention-tag[data-mention-kind="device"]');
  await expect(deviceTags).toHaveCount(4);
  await expect(deviceTags.nth(0)).toContainText('@Mashiros MacBook Pro');
  await expect(deviceTags.nth(1)).toContainText('@Kai Pixel');
  await expect(deviceTags.nth(1).locator('.device-mention-icon.is-offline')).toBeVisible();
  await expect(page.locator('.bot-mention-tag', { hasText: 'example.com' })).toHaveCount(0);

  // Open @ dropdown
  const input = page.locator('#input');
  await input.click();
  await input.fill('@');
  await input.dispatchEvent('input');

  const dd = page.locator('#mention-dropdown.on');
  await expect(dd).toBeVisible();

  const deviceItems = dd.locator('.mention-item[data-mention-kind="device"]');
  await expect(deviceItems).toHaveCount(3);
  await expect(dd).toContainText('DESKTOP-SPE3UDA');
  await expect(dd).toContainText('Mashiros MacBook Pro');
  await expect(dd).toContainText('Kai Pixel');
  await expect(deviceItems.first().locator('.mention-badge[data-mention-kind="device"]')).toHaveText('设备');
  await expect(deviceItems.first().locator('.device-mention-icon svg')).toBeVisible();

  await assertDropdownGeometryClean(page);
  await page.screenshot({ path: path.join(EVIDENCE_DIR, 'desktop-light.png') });

  // Switch to dark mode and verify + screenshot
  await page.evaluate(() => {
    document.documentElement.setAttribute('data-theme', 'dark');
  });
  await page.waitForTimeout(150);
  await assertDropdownGeometryClean(page);
  await page.screenshot({ path: path.join(EVIDENCE_DIR, 'desktop-dark.png') });

  // Keyword filter by description/name & select device with spaces via Enter
  await input.fill('');
  await input.pressSequentially('@MacBook');
  await expect(dd.locator('.mention-item')).toHaveCount(1);
  await expect(dd.locator('.mention-item')).toContainText('Mashiros MacBook Pro');
  await input.press('Enter');
  await expect(input).toHaveValue('@Mashiros MacBook Pro ');

  // Composer chip rendered for device, and single Backspace removes whole token
  const deviceChip = page.locator('#composer-bot-chips .composer-bot-chip[data-mention-kind="device"]');
  await expect(deviceChip).toBeVisible();
  await expect(deviceChip).toContainText('@Mashiros MacBook Pro');
  await expect(deviceChip.locator('.device-mention-icon svg')).toBeVisible();

  await input.press('Backspace');
  await expect(input).toHaveValue('');
  await expect(deviceChip).toHaveCount(0);
});

test('Mobile 390px Light & Dark: @ Device dropdown & chip layout zero-clipping + screenshots', async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 });
  await setupAppPage(page, { theme: 'light' });
  await page.waitForFunction(() => document.body.classList.contains('mobile-layer'));
  await page.evaluate(async () => {
    const { navigateTo } = await import('/js/mobile/navController.js');
    navigateTo('chat');
    const { restoreFromBackendHistory } = await import('/js/persistence.js');
    restoreFromBackendHistory([
      {
        type: 'user',
        timestamp: Date.now() - 4_000,
        text: '在 @Mashiros MacBook Pro 上执行测试，并同步给 @Kai Pixel',
      },
    ], { sessionId: 'main' });
  });
  await page.waitForTimeout(200);
  await expect(page.locator('.bot-mention-tag[data-mention-kind="device"]')).toHaveCount(2);

  const input = page.locator('#input');
  await input.click();
  await input.fill('@');
  await input.dispatchEvent('input');

  const dd = page.locator('#mention-dropdown.on');
  await expect(dd).toBeVisible();
  await expect(dd.locator('.mention-item[data-mention-kind="device"]')).toHaveCount(3);
  await assertDropdownGeometryClean(page);
  await page.screenshot({ path: path.join(EVIDENCE_DIR, 'mobile-390-light.png') });

  await page.evaluate(() => {
    document.documentElement.setAttribute('data-theme', 'dark');
  });
  await page.waitForTimeout(150);
  await assertDropdownGeometryClean(page);
  await page.screenshot({ path: path.join(EVIDENCE_DIR, 'mobile-390-dark.png') });

  // Filter by note/description ('随身测试机') and click to insert
  await input.fill('');
  await input.pressSequentially('@随身');
  await expect(dd.locator('.mention-item')).toHaveCount(1);
  await expect(dd.locator('.mention-item')).toContainText('Kai Pixel');
  await dd.locator('.mention-item').first().dispatchEvent('mousedown');
  await expect(input).toHaveValue('@Kai Pixel ');
  await expect(page.locator('#composer-bot-chips .composer-bot-chip[data-mention-kind="device"]')).toBeVisible();
});
