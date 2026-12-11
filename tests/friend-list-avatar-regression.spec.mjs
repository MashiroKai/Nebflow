import { test, expect } from '@playwright/test';
import { readFileSync, mkdirSync } from 'node:fs';
import { join, dirname, extname, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const ROOT = join(dirname(fileURLToPath(import.meta.url)), '..');
const WEB = join(ROOT, 'src', 'main', 'resources', 'web');
const EVIDENCE_DIR = process.env.AVATAR_EVIDENCE_DIR
  || join(ROOT, '..', '..', 'tmp', 'bug-friend-list-avatar-gray-20261210', 'evidence');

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

const SID = 'friend-list-avatar-reg-session';

const makeSvg = (bg, accent, label) => Buffer.from(
  `<svg xmlns="http://www.w3.org/2000/svg" width="96" height="96" viewBox="0 0 96 96">` +
  `<defs><linearGradient id="g" x1="0" y1="0" x2="1" y2="1"><stop offset="0%" stop-color="${bg}"/><stop offset="100%" stop-color="${accent}"/></linearGradient></defs>` +
  `<rect width="96" height="96" fill="url(#g)"/>` +
  `<circle cx="48" cy="36" r="16" fill="rgba(255,255,255,0.9)"/>` +
  `<path d="M20 84c4-18 52-18 56 0" fill="rgba(255,255,255,0.85)"/>` +
  `<text x="48" y="42" text-anchor="middle" font-size="18" font-weight="700" fill="${bg}" font-family="sans-serif">${label}</text>` +
  `</svg>`,
  'utf8'
);

const SELF_AVATAR_SVG = makeSvg('#2f7cf6', '#1e40af', 'M');
const PUERHILE_SVG = makeSvg('#2e7d32', '#81c784', 'P');
const ASYNC_BOB_SVG = makeSvg('#d97706', '#fbbf24', 'B');
const GROUP_G1_SVG = makeSvg('#7b5ea7', '#a78bfa', 'G1');

const NOW = Date.now();

async function setupHarness(page, { theme = 'dark', initialAsyncAvatarUrl = '' } = {}) {
  let asyncAvatarUrl = initialAsyncAvatarUrl;

  await page.addInitScript(({ initialTheme }) => {
    document.documentElement.setAttribute('data-theme', initialTheme);
    for (const ns of ['stand', 'nebflow']) {
      localStorage.setItem(`${ns}_token`, 'e2e-token');
      localStorage.setItem(`${ns}_locale`, 'zh-CN');
      localStorage.setItem(`${ns}_theme`, initialTheme);
      localStorage.removeItem(`${ns}_avatar_cache`);
    }
    if (navigator.serviceWorker) {
      Object.defineProperty(navigator.serviceWorker, 'register', { value: () => Promise.resolve(), configurable: true });
    }
  }, { initialTheme: theme });

  await page.route('**/*', (route) => {
    const reqUrl = route.request().url();
    const url = new URL(reqUrl);

    if (url.protocol === 'https:' || url.hostname !== 'localhost') {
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
      return route.fulfill({ status: 200, contentType: 'image/svg+xml', body: SELF_AVATAR_SVG });
    }
    if (p === '/api/avatars/u-puerhile') {
      return route.fulfill({ status: 200, contentType: 'image/svg+xml', body: PUERHILE_SVG });
    }
    if (p === '/api/avatars/u-async') {
      return route.fulfill({ status: 200, contentType: 'image/svg+xml', body: ASYNC_BOB_SVG });
    }
    if (p === '/api/avatars/u-g1') {
      return route.fulfill({ status: 200, contentType: 'image/svg+xml', body: GROUP_G1_SVG });
    }
    if (p === '/api/avatars/u-broken') {
      return route.fulfill({
        status: 404,
        contentType: 'application/json',
        body: JSON.stringify({ error: 'no avatar' }),
      });
    }

    if (p === '/api/friends') {
      return route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({
          friends: [
            { userId: 'u-puerhile', username: 'puerh', display_name: 'puerhile', avatar: 'https://link.mystand.space/avatars/puerhile.png' },
            { userId: 'u-async', username: 'bob@example.com', display_name: 'Bob', avatar: asyncAvatarUrl },
            { userId: 'u-broken', username: 'zed@example.com', display_name: 'Zed', avatar: 'https://neblink.nebflow.space/avatars/missing.png' },
          ],
          incoming: [],
          outgoing: [],
        }),
      });
    }

    if (p === '/api/conversations') {
      return route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify([
          {
            conversationId: 'c-puerhile',
            friend: { userId: 'u-puerhile', username: 'puerh', display_name: 'puerhile', avatar: 'https://link.mystand.space/avatars/puerhile.png' },
            lastMessage: { id: 1, senderId: 'u-puerhile', kind: 'text', body: 'ok', createdAt: NOW - 5_000 },
            unreadCount: 0,
          },
          {
            conversationId: 'c-async',
            friend: { userId: 'u-async', username: 'bob@example.com', display_name: 'Bob', avatar: '' },
            lastMessage: { id: 3, senderId: 'u-async', kind: 'text', body: 'async avatar check', createdAt: NOW - 25_000 },
            unreadCount: 0,
          },
          {
            conversationId: 'c-broken',
            friend: { userId: 'u-broken', username: 'zed@example.com', display_name: 'Zed', avatar: 'https://neblink.nebflow.space/avatars/missing.png' },
            lastMessage: { id: 4, senderId: 'u-broken', kind: 'text', body: 'broken fallback check', createdAt: NOW - 35_000 },
            unreadCount: 0,
          },
        ]),
      });
    }

    if (p === '/api/groups') {
      return route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({
          groups: [
            {
              groupId: 'g-team',
              title: 'Project Group',
              memberCount: 2,
              // Deliberately include u-puerhile AFTER c-puerhile in the list to guard against
              // unmounted <img> pool node theft when building desiredNodes.
              memberAvatars: [
                { userId: 'u-puerhile', displayName: 'puerhile', avatar: 'https://link.mystand.space/avatars/puerhile.png' },
                { userId: 'u-g1', displayName: 'G1', avatar: 'https://link.mystand.space/avatars/g1.png' },
              ],
              lastMessage: { id: 2, senderId: 'u-puerhile', kind: 'text', body: 'group sync', createdAt: NOW - 15_000 },
              unreadCount: 0,
            },
          ],
          pendingInvites: [],
        }),
      });
    }

    if (p === '/api/conversations/c-puerhile/messages') {
      return route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify([
          { id: 101, senderId: 'u-puerhile', kind: 'text', body: 'ok', createdAt: NOW - 5_000 },
          { id: 102, senderId: 'me', kind: 'text', body: '左上头像正常', createdAt: NOW - 3_000 },
        ]),
      });
    }

    if (p === '/api/conversations/c-puerhile/receipts') {
      return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ receipts: [] }) });
    }

    if (p === '/api/conversations/pinned') {
      return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ pinnedKeys: ['conv:c-puerhile'] }) });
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
      return route.fulfill({
        status: 200,
        contentType: MIME[extname(file)] || 'application/octet-stream',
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
          messages: [{ type: 'user', text: 'hello', timestamp: NOW - 60_000 }],
          hasMore: false,
          offset: 0,
          total: 1,
        }));
      }
    });
  });

  return {
    setAsyncAvatarUrl(url) {
      asyncAvatarUrl = url;
    },
  };
}

test('friend list avatar matches dialog, updates on async refresh, falls back cleanly, and captures 3-端 screenshots', async ({ browser }) => {
  mkdirSync(EVIDENCE_DIR, { recursive: true });

  // 1. Desktop Dark (1440x900): full functional assertions + screenshot
  {
    const context = await browser.newContext({ viewport: { width: 1440, height: 900 }, colorScheme: 'dark' });
    const page = await context.newPage();
    const ctrl = await setupHarness(page, { theme: 'dark', initialAsyncAvatarUrl: '' });
    await page.goto('http://localhost:1/', { waitUntil: 'domcontentloaded' });

    await page.waitForFunction(async (rootSid) => {
      const s = (await import('/js/state.js')).default;
      return s.activeSessionId === rootSid && s.ws && s.ws.readyState === 1;
    }, SID, { timeout: 20000 });

    await page.click('#messages-btn');
    await page.waitForSelector('#fm-conversations .fm-conv-row[data-conversation-id="c-puerhile"]');

    // ① puerhile in left conversation list must render a loaded <img> (never stolen by g-team's grid, never gray circle)
    const listImg = page.locator('#fm-conversations .fm-conv-row[data-conversation-id="c-puerhile"] .fm-avatar img');
    await expect(listImg).toBeVisible();
    await expect.poll(async () => listImg.evaluate((el) => el.complete && el.naturalWidth > 0)).toBe(true);

    // ③ u-broken falls back cleanly to initial 'Z' (never empty gray circle)
    const brokenAvatar = page.locator('#fm-conversations .fm-conv-row[data-conversation-id="c-broken"] .fm-avatar');
    await expect.poll(async () => (await brokenAvatar.textContent())?.trim()).toBe('Z');
    await expect(brokenAvatar.locator('img')).toHaveCount(0);

    // ② u-async starts without avatarUrl -> shows 'B', then async friends refresh updates list row in-place to <img>
    const asyncAvatar = page.locator('#fm-conversations .fm-conv-row[data-conversation-id="c-async"] .fm-avatar');
    await expect.poll(async () => (await asyncAvatar.textContent())?.trim()).toBe('B');

    ctrl.setAsyncAvatarUrl('https://link.mystand.space/avatars/bob.png');
    await page.evaluate(() => window.dispatchEvent(new CustomEvent('fm-friends-changed')));

    const asyncImg = page.locator('#fm-conversations .fm-conv-row[data-conversation-id="c-async"] .fm-avatar img');
    await expect(asyncImg).toBeVisible({ timeout: 10000 });
    await expect.poll(async () => asyncImg.evaluate((el) => el.complete && el.naturalWidth > 0)).toBe(true);

    // ②-bis Pinned row (c-puerhile) has distinct WeChat-style background vs normal row (c-async)
    const pinnedRow = page.locator('#fm-conversations .fm-conv-row[data-conversation-id="c-puerhile"]');
    const normalRow = page.locator('#fm-conversations .fm-conv-row[data-conversation-id="c-async"]');
    await expect(pinnedRow).toHaveClass(/is-pinned/);
    await expect(normalRow).not.toHaveClass(/is-pinned/);
    const normalBg = await normalRow.evaluate((el) => getComputedStyle(el).backgroundColor);
    await expect.poll(async () => pinnedRow.evaluate((el) => getComputedStyle(el).backgroundColor)).not.toBe(normalBg);
    const pinnedBg = await pinnedRow.evaluate((el) => getComputedStyle(el).backgroundColor);

    // ①-bis Verify single-source avatar consistency across contacts, message list, and @ mention popup
    const isSingleSourceAvatar = (src) => typeof src === 'string' && (src.startsWith('/api/avatars/u-puerhile') || src.startsWith('blob:'));
    const listAvatarSrc = await listImg.evaluate((el) => el.getAttribute('src'));
    expect(isSingleSourceAvatar(listAvatarSrc)).toBe(true);
    await page.click('#contacts-btn');
    await page.waitForSelector('#fm-contacts-body .fm-friend-row');
    const contactPuerImg = page.locator('#fm-contacts-body .fm-friend-row', { hasText: 'puerhile' }).locator('.fm-avatar img');
    await expect(contactPuerImg).toBeVisible();
    await expect.poll(async () => contactPuerImg.evaluate((el) => el.complete && el.naturalWidth > 0)).toBe(true);
    const contactAvatarSrc = await contactPuerImg.evaluate((el) => el.getAttribute('src'));
    expect(isSingleSourceAvatar(contactAvatarSrc)).toBe(true);

    await page.click('#messages-btn');
    await page.waitForSelector('#fm-conversations .fm-conv-row[data-conversation-id="c-puerhile"]');

    // Open puerhile dialog and verify selected state background differs from pinned background, and dialog header shows loaded <img>
    await pinnedRow.click();
    await page.waitForSelector('.fm-modal-avatar .fm-avatar img');
    await expect.poll(async () => pinnedRow.evaluate((el) => getComputedStyle(el).backgroundColor)).not.toBe(pinnedBg);
    const modalImg = page.locator('.fm-modal-avatar .fm-avatar img');
    await expect(modalImg).toBeVisible();
    await expect.poll(async () => modalImg.evaluate((el) => el.complete && el.naturalWidth > 0)).toBe(true);

    // Re-verify list row still has its loaded <img> after opening modal
    await expect.poll(async () => listImg.evaluate((el) => el.complete && el.naturalWidth > 0 && el.isConnected)).toBe(true);

    // Close dialog modal so pinned row shows its pinned background cleanly, then open @ mention popup
    await page.keyboard.press('Escape');
    const input = page.locator('#input');
    await input.click();
    await input.fill('@');
    await input.dispatchEvent('input');
    const dd = page.locator('#mention-dropdown.on');
    await expect(dd).toBeVisible();
    const mentionPuerImg = dd.locator('.mention-item[data-mention-kind="friend"]', { hasText: 'puerhile' }).locator('.fm-avatar img');
    await expect(mentionPuerImg).toBeVisible();
    await expect.poll(async () => mentionPuerImg.evaluate((el) => el.complete && el.naturalWidth > 0)).toBe(true);
    const mentionAvatarSrc = await mentionPuerImg.evaluate((el) => el.getAttribute('src'));
    expect(isSingleSourceAvatar(mentionAvatarSrc)).toBe(true);
    expect(mentionAvatarSrc).toBe(contactAvatarSrc);

    await page.screenshot({ path: join(EVIDENCE_DIR, 'desktop-dark.png'), fullPage: false });
    await context.close();
  }

  // 2. Desktop Light (1440x900)
  {
    const context = await browser.newContext({ viewport: { width: 1440, height: 900 } });
    const page = await context.newPage();
    await setupHarness(page, { theme: 'light', initialAsyncAvatarUrl: 'https://link.mystand.space/avatars/bob.png' });
    await page.goto('http://localhost:1/', { waitUntil: 'domcontentloaded' });

    await page.waitForFunction(async (rootSid) => {
      const s = (await import('/js/state.js')).default;
      return s.activeSessionId === rootSid && s.ws && s.ws.readyState === 1;
    }, SID, { timeout: 20000 });

    await page.click('#messages-btn');
    await page.waitForSelector('#fm-conversations .fm-conv-row[data-conversation-id="c-puerhile"]');
    const puerImg = page.locator('#fm-conversations .fm-conv-row[data-conversation-id="c-puerhile"] .fm-avatar img');
    const asyncImg = page.locator('#fm-conversations .fm-conv-row[data-conversation-id="c-async"] .fm-avatar img');
    await expect.poll(async () => puerImg.evaluate((el) => el.complete && el.naturalWidth > 0)).toBe(true);
    await expect.poll(async () => asyncImg.evaluate((el) => el.complete && el.naturalWidth > 0)).toBe(true);

    const lightNormalBg = await page.locator('#fm-conversations .fm-conv-row[data-conversation-id="c-async"]').evaluate((el) => getComputedStyle(el).backgroundColor);
    await expect.poll(async () => page.locator('#fm-conversations .fm-conv-row[data-conversation-id="c-puerhile"]').evaluate((el) => getComputedStyle(el).backgroundColor)).not.toBe(lightNormalBg);

    const input = page.locator('#input');
    await input.click();
    await input.fill('@');
    await input.dispatchEvent('input');
    const dd = page.locator('#mention-dropdown.on');
    await expect(dd).toBeVisible();
    const mentionPuerImg = dd.locator('.mention-item[data-mention-kind="friend"]', { hasText: 'puerhile' }).locator('.fm-avatar img');
    await expect.poll(async () => mentionPuerImg.evaluate((el) => el.complete && el.naturalWidth > 0)).toBe(true);

    await page.screenshot({ path: join(EVIDENCE_DIR, 'desktop-light.png'), fullPage: false });
    await context.close();
  }

  // 3. Mobile (390x844)
  {
    const context = await browser.newContext({ viewport: { width: 390, height: 844 }, hasTouch: true, isMobile: true });
    const page = await context.newPage();
    await setupHarness(page, { theme: 'dark', initialAsyncAvatarUrl: 'https://link.mystand.space/avatars/bob.png' });
    await page.goto('http://localhost:1/', { waitUntil: 'domcontentloaded' });

    await page.waitForFunction(async (rootSid) => {
      const s = (await import('/js/state.js')).default;
      return s.activeSessionId === rootSid && s.ws && s.ws.readyState === 1;
    }, SID, { timeout: 20000 });

    await page.locator('button:has-text("消息")').first().click();
    await page.waitForSelector('#fm-conversations .fm-conv-row[data-conversation-id="c-puerhile"]');
    const mobileImg = page.locator('#fm-conversations .fm-conv-row[data-conversation-id="c-puerhile"] .fm-avatar img');
    await expect(mobileImg).toBeVisible();
    await expect.poll(async () => mobileImg.evaluate((el) => el.complete && el.naturalWidth > 0)).toBe(true);

    await page.screenshot({ path: join(EVIDENCE_DIR, 'mobile-dark.png'), fullPage: false });
    await context.close();
  }
});
