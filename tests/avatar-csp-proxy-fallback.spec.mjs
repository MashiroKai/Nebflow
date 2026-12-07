import { test, expect } from '@playwright/test';
import { readFileSync, mkdirSync } from 'node:fs';
import { join, dirname, extname, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const ROOT = join(dirname(fileURLToPath(import.meta.url)), '..');
const WEB = join(ROOT, 'src', 'main', 'resources', 'web');
const EVIDENCE_DIR = process.env.AVATAR_EVIDENCE_DIR
  || join(ROOT, '..', '..', 'tmp', 'avatar-csp-proxy-fallback-20261207', 'evidence');

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.ico': 'image/x-icon',
  '.json': 'application/json',
  '.woff2': 'font/woff2',
  '.woff': 'font/woff',
  '.ttf': 'font/ttf',
};

const SID = 'avatar-csp-root-session';

// Valid 1x1-or-96x96 SVG bytes served by the mocked same-origin proxy routes.
const makeSvg = (bg, label) => Buffer.from(
  `<svg xmlns="http://www.w3.org/2000/svg" width="96" height="96">` +
  `<rect width="96" height="96" rx="48" fill="${bg}"/>` +
  `<text x="48" y="56" text-anchor="middle" font-size="36" fill="#fff" font-family="sans-serif">${label}</text>` +
  `</svg>`,
  'utf8'
);

const SELF_AVATAR_SVG = makeSvg('#2f7cf6', 'M');
const FRIEND_ALICE_SVG = makeSvg('#4c7a4f', 'A');
const GROUP_M1_SVG = makeSvg('#7b5ea7', 'G1');
const GROUP_M2_SVG = makeSvg('#c46a3b', 'G2');

const NOW = Date.now();
const SEED = {
  self: { userId: 'me', neblinkId: 'me@example.com', name: 'Me', avatarUrl: 'https://link.mystand.space/avatars/me.png' },
  users: [],
  friends: [
    { userId: 'u-alice', neblinkId: 'alice@example.com', name: 'Alice', avatarUrl: 'https://link.mystand.space/avatars/alice.png' },
    { userId: 'u-broken', neblinkId: 'broken@example.com', name: 'Zed', avatarUrl: 'https://neblink.nebflow.space/avatars/missing.png' },
  ],
  incoming: [],
  outgoing: [],
  conversations: [
    {
      conversationId: 'c-alice',
      friend: { userId: 'u-alice', neblinkId: 'alice@example.com', name: 'Alice', avatarUrl: 'https://link.mystand.space/avatars/alice.png' },
      lastMessage: { id: 1, senderId: 'u-alice', kind: 'text', body: 'hi from alice', createdAt: NOW - 10_000 },
      unreadCount: 0,
    },
    {
      conversationId: 'c-broken',
      friend: { userId: 'u-broken', neblinkId: 'broken@example.com', name: 'Zed', avatarUrl: 'https://neblink.nebflow.space/avatars/missing.png' },
      lastMessage: { id: 2, senderId: 'u-broken', kind: 'text', body: 'hi from zed', createdAt: NOW - 20_000 },
      unreadCount: 0,
    },
    {
      conversationId: 'g-team',
      kind: 'group',
      title: 'Team Alpha',
      memberCount: 3,
      memberAvatars: [
        { userId: 'u-g1', displayName: 'G1', avatarUrl: 'https://link.mystand.space/avatars/g1.png' },
        { userId: 'u-g2', displayName: 'G2', avatarUrl: 'https://staging.nebflow.space/avatars/g2.png' },
        { userId: 'u-g-broken', displayName: 'Bob', avatarUrl: 'https://link.mystand.space/avatars/g-missing.png' },
      ],
      lastMessage: { id: 3, senderId: 'u-g1', kind: 'text', body: 'group hello', createdAt: NOW - 30_000 },
      unreadCount: 0,
    },
  ],
  messages: {},
};

const HISTORY = [
  { type: 'user', text: 'Verify avatar CSP proxy & fallback', timestamp: NOW - 60_000 },
  { type: 'ai', text: 'All avatars route via same-origin proxy.', timestamp: NOW - 50_000 },
];

async function setupStrictCspHarness(page) {
  const cspViolations = [];
  const blockedExternalRequests = [];

  await page.addInitScript(({ seed }) => {
    for (const ns of ['stand', 'nebflow']) {
      localStorage.setItem(`${ns}_token`, 'e2e-token');
      localStorage.setItem(`${ns}_locale`, 'zh-CN');
      localStorage.removeItem(`${ns}_avatar_cache`);
    }
    if (navigator.serviceWorker) {
      Object.defineProperty(navigator.serviceWorker, 'register', { value: () => Promise.resolve(), configurable: true });
    }
    localStorage.setItem('fm_api_mock', '1');
    localStorage.setItem('fm_api_mock_seed', JSON.stringify(seed));
    window.__cspViolations = [];
    document.addEventListener('securitypolicyviolation', (e) => {
      window.__cspViolations.push({
        blockedURI: e.blockedURI,
        violatedDirective: e.violatedDirective,
      });
    });
  }, { seed: SEED });

  await page.route('**/*', (route) => {
    const reqUrl = route.request().url();
    const url = new URL(reqUrl);

    // Enforce strict CSP: block any external https:// request from the browser.
    if (url.protocol === 'https:' || url.hostname !== 'localhost') {
      blockedExternalRequests.push(reqUrl);
      return route.abort('blockedbyclient');
    }

    let p = decodeURIComponent(url.pathname);
    if (p === '/') p = '/index.html';

    if (p === '/api/neblink/status') {
      return route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({
          loggedIn: true,
          enrollIsolated: true,
          device: {
            id: 'self-dev-1',
            name: 'TestDevice',
            platform: 'windows',
            userDescription: '',
            avatarUrl: 'https://link.mystand.space/avatars/me.png',
            email: 'me@example.com',
            displayName: 'Me',
          },
          peers: [],
        }),
      });
    }

    if (p === '/api/neblink/avatar') {
      return route.fulfill({
        status: 200,
        contentType: 'image/svg+xml',
        body: SELF_AVATAR_SVG,
      });
    }

    if (p === '/api/avatars/u-alice') {
      return route.fulfill({ status: 200, contentType: 'image/svg+xml', body: FRIEND_ALICE_SVG });
    }
    if (p === '/api/avatars/u-g1') {
      return route.fulfill({ status: 200, contentType: 'image/svg+xml', body: GROUP_M1_SVG });
    }
    if (p === '/api/avatars/u-g2') {
      return route.fulfill({ status: 200, contentType: 'image/svg+xml', body: GROUP_M2_SVG });
    }
    if (p === '/api/avatars/u-broken' || p === '/api/avatars/u-g-broken') {
      return route.fulfill({
        status: 404,
        contentType: 'application/json',
        body: JSON.stringify({ error: 'no avatar' }),
      });
    }

    if (p === '/api/sessions') {
      return route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ sessions: [{ id: SID, name: 'root', agentName: 'Nebula' }], activeId: SID }),
      });
    }

    if (p.startsWith('/api/') || p.startsWith('/agents/')) {
      return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
    }

    const file = normalize(join(WEB, p));
    if (!file.startsWith(WEB)) return route.fulfill({ status: 403, body: 'forbidden' });
    try {
      const body = readFileSync(file);
      const headers = p === '/index.html'
        ? {
            'Content-Security-Policy':
              "default-src 'self' 'unsafe-inline' 'unsafe-eval' data: blob: ws: http://localhost:1; img-src 'self' data: blob:;",
          }
        : {};
      return route.fulfill({
        status: 200,
        contentType: MIME[extname(file)] || 'application/octet-stream',
        headers,
        body,
      });
    } catch {
      return route.fulfill({ status: 404, body: 'not found' });
    }
  });

  await page.routeWebSocket(/\/ws/, (ws) => {
    const sendConfig = () => ws.send(JSON.stringify({
      type: 'configData',
      config: '{"features":{"friends":true}}',
      configured: true,
      onboarding: 'done',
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
      let parsed;
      try { parsed = JSON.parse(raw); } catch { return; }
      if (parsed.type === 'getConfig') sendConfig();
      else if (parsed.type === 'getSessions' || parsed.type === 'listSessions') sendSessions();
      else if (parsed.type === 'getHistory') {
        ws.send(JSON.stringify({
          type: 'historyPage',
          sessionId: parsed.sessionId,
          messages: HISTORY,
          hasMore: false,
          offset: 0,
          total: HISTORY.length,
        }));
      }
    });
  });

  return { cspViolations, blockedExternalRequests };
}

test('desktop 1440x900: avatars route via same-origin proxy under strict CSP with zero broken images', async ({ page }) => {
  await page.setViewportSize({ width: 1440, height: 900 });
  const { blockedExternalRequests } = await setupStrictCspHarness(page);

  await page.goto('http://localhost:1/');
  await page.waitForFunction(async (rootSid) => {
    const s = (await import('/js/state.js')).default;
    return s.activeSessionId === rootSid && s.ws && s.ws.readyState === 1;
  }, SID, { timeout: 20000 });

  // Wait for own account avatar in left activity bar to load via /api/neblink/avatar
  await page.waitForFunction(() => {
    const photo = document.querySelector('#activity-avatar .activity-avatar-photo');
    return !!photo && !photo.hidden && photo.complete && photo.naturalWidth > 0;
  }, { timeout: 15000 });

  // Open messages panel to render friend + group 9-grid + broken-avatar fallback
  await page.click('#messages-btn');
  await page.waitForFunction(() => {
    const list = document.getElementById('fm-conversations');
    if (!list || list.offsetParent === null) return false;
    const rows = [...list.querySelectorAll('.fm-conv-row')];
    const aliceRow = rows.find((r) => r.textContent.includes('Alice'));
    const brokenRow = rows.find((r) => r.textContent.includes('Zed'));
    const groupRow = rows.find((r) => r.textContent.includes('Team Alpha'));
    const aliceImg = aliceRow?.querySelector('.fm-avatar img');
    const brokenAv = brokenRow?.querySelector('.fm-avatar');
    const groupCells = groupRow ? [...groupRow.querySelectorAll('.fm-avgrid-cell')] : [];
    return aliceImg && aliceImg.complete && aliceImg.naturalWidth > 0
      && brokenAv && !brokenAv.querySelector('img') && brokenAv.textContent.trim() === 'Z'
      && groupCells.length === 3
      && !groupCells[2].querySelector('img') && groupCells[2].textContent.trim() === 'B';
  }, { timeout: 15000 });

  await page.waitForTimeout(300);

  const report = await page.evaluate(() => {
    const activityPhoto = document.querySelector('#activity-avatar .activity-avatar-photo');
    const rows = [...document.querySelectorAll('#fm-conversations .fm-conv-row')];
    const aliceImg = rows.find((r) => r.textContent.includes('Alice'))?.querySelector('.fm-avatar img');
    const brokenAvatar = rows.find((r) => r.textContent.includes('Zed'))?.querySelector('.fm-avatar');
    const groupCells = [...(rows.find((r) => r.textContent.includes('Team Alpha'))?.querySelectorAll('.fm-avgrid-cell') || [])];
    const allVisibleImgs = [...document.querySelectorAll('img')].filter((img) => !img.hidden && img.offsetParent !== null);
    const brokenVisibleImgs = allVisibleImgs.filter((img) => !img.complete || img.naturalWidth === 0);
    return {
      activitySrc: activityPhoto?.getAttribute('src') || '',
      activityNaturalW: activityPhoto?.naturalWidth || 0,
      aliceSrc: aliceImg?.getAttribute('src') || '',
      aliceNaturalW: aliceImg?.naturalWidth || 0,
      brokenText: brokenAvatar?.textContent?.trim() || '',
      brokenHasImg: !!brokenAvatar?.querySelector('img'),
      groupCell0Src: groupCells[0]?.querySelector('img')?.getAttribute('src') || '',
      groupCell1Src: groupCells[1]?.querySelector('img')?.getAttribute('src') || '',
      groupCell2Text: groupCells[2]?.textContent?.trim() || '',
      groupCell2HasImg: !!groupCells[2]?.querySelector('img'),
      brokenVisibleCount: brokenVisibleImgs.length,
      cspViolations: window.__cspViolations || [],
    };
  });

  expect(blockedExternalRequests).toEqual([]);
  expect(report.cspViolations).toEqual([]);
  expect(report.brokenVisibleCount).toBe(0);
  expect(report.activityNaturalW).toBeGreaterThan(0);
  expect(report.activitySrc === '/api/neblink/avatar' || report.activitySrc.startsWith('data:')).toBe(true);
  expect(report.aliceSrc).toBe('/api/avatars/u-alice');
  expect(report.aliceNaturalW).toBeGreaterThan(0);
  expect(report.brokenHasImg).toBe(false);
  expect(report.brokenText).toBe('Z');
  expect(report.groupCell0Src).toBe('/api/avatars/u-g1');
  expect(report.groupCell1Src).toBe('/api/avatars/u-g2');
  expect(report.groupCell2HasImg).toBe(false);
  expect(report.groupCell2Text).toBe('B');

  mkdirSync(EVIDENCE_DIR, { recursive: true });
  await page.screenshot({ path: join(EVIDENCE_DIR, 'avatar-csp-desktop-1440x900.png'), fullPage: false });
});

test('mobile 390x844: avatars route via same-origin proxy under strict CSP with zero broken images', async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 });
  const { blockedExternalRequests } = await setupStrictCspHarness(page);

  await page.goto('http://localhost:1/');
  await page.waitForFunction(async (rootSid) => {
    const s = (await import('/js/state.js')).default;
    return s.activeSessionId === rootSid && s.ws && s.ws.readyState === 1;
  }, SID, { timeout: 20000 });

  // Open messages tab on mobile so the conversations list is visibly rendered
  await page.locator('button:has-text("消息")').first().click();

  await page.waitForFunction(() => {
    const list = document.getElementById('fm-conversations');
    if (!list) return false;
    const rows = [...list.querySelectorAll('.fm-conv-row')];
    const aliceImg = rows.find((r) => r.textContent.includes('Alice'))?.querySelector('.fm-avatar img');
    const brokenRow = rows.find((r) => r.textContent.includes('Zed'))?.querySelector('.fm-avatar');
    const groupCells = [...(rows.find((r) => r.textContent.includes('Team Alpha'))?.querySelectorAll('.fm-avgrid-cell') || [])];
    return aliceImg && aliceImg.complete && aliceImg.naturalWidth > 0
      && brokenRow && !brokenRow.querySelector('img') && brokenRow.textContent.trim() === 'Z'
      && groupCells.length === 3
      && !groupCells[2].querySelector('img') && groupCells[2].textContent.trim() === 'B';
  }, { timeout: 15000 });

  await page.waitForTimeout(300);

  const report = await page.evaluate(() => {
    const rows = [...document.querySelectorAll('#fm-conversations .fm-conv-row')];
    const aliceImg = rows.find((r) => r.textContent.includes('Alice'))?.querySelector('.fm-avatar img');
    const brokenAvatar = rows.find((r) => r.textContent.includes('Zed'))?.querySelector('.fm-avatar');
    const groupCells = [...(rows.find((r) => r.textContent.includes('Team Alpha'))?.querySelectorAll('.fm-avgrid-cell') || [])];
    const allVisibleImgs = [...document.querySelectorAll('img')].filter((img) => !img.hidden && img.offsetParent !== null);
    const brokenVisibleImgs = allVisibleImgs.filter((img) => !img.complete || img.naturalWidth === 0);
    return {
      aliceSrc: aliceImg?.getAttribute('src') || '',
      aliceNaturalW: aliceImg?.naturalWidth || 0,
      brokenText: brokenAvatar?.textContent?.trim() || '',
      brokenHasImg: !!brokenAvatar?.querySelector('img'),
      groupCell0Src: groupCells[0]?.querySelector('img')?.getAttribute('src') || '',
      groupCell1Src: groupCells[1]?.querySelector('img')?.getAttribute('src') || '',
      groupCell2Text: groupCells[2]?.textContent?.trim() || '',
      groupCell2HasImg: !!groupCells[2]?.querySelector('img'),
      brokenVisibleCount: brokenVisibleImgs.length,
      cspViolations: window.__cspViolations || [],
    };
  });

  expect(blockedExternalRequests).toEqual([]);
  expect(report.cspViolations).toEqual([]);
  expect(report.brokenVisibleCount).toBe(0);
  expect(report.aliceSrc).toBe('/api/avatars/u-alice');
  expect(report.aliceNaturalW).toBeGreaterThan(0);
  expect(report.brokenHasImg).toBe(false);
  expect(report.brokenText).toBe('Z');
  expect(report.groupCell0Src).toBe('/api/avatars/u-g1');
  expect(report.groupCell1Src).toBe('/api/avatars/u-g2');
  expect(report.groupCell2HasImg).toBe(false);
  expect(report.groupCell2Text).toBe('B');

  mkdirSync(EVIDENCE_DIR, { recursive: true });
  await page.screenshot({ path: join(EVIDENCE_DIR, 'avatar-csp-mobile-390x844.png'), fullPage: false });
});
