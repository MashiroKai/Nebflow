import { test, expect } from '@playwright/test';
import { readFileSync, existsSync, mkdirSync } from 'node:fs';
import { dirname, extname, join, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const rootDir = join(dirname(fileURLToPath(import.meta.url)), '..');
const web = join(rootDir, 'src', 'main', 'resources', 'web');
const evidenceDir = join(rootDir, '..', '..', 'tmp', 'fix-spider-avatar-bot-focus', 'evidence');
mkdirSync(evidenceDir, { recursive: true });

const mime = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.jpg': 'image/jpeg',
  '.json': 'application/json; charset=utf-8',
};

const REAL_SPIDER_AVATAR = existsSync('C:/Users/admin/.stand/bots/bot-default/avatar')
  ? readFileSync('C:/Users/admin/.stand/bots/bot-default/avatar')
  : Buffer.from(
      'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==',
      'base64'
    );

const BOTS = [
  {
    id: 'bot-default',
    name: 'Spider',
    intro: '默认智能体助手',
    sessionId: 'd7c3cb54-dd90-4f3f-bbf6-e7898c425cff',
    avatar: { color: '#6366f1', pattern: [] },
    avatarUrl: '/api/bots/bot-default/avatar',
    isDefault: true,
    projectIds: ['stand'],
    plugins: [],
    createdAt: 1796630007038,
    updatedAt: 1796630007038,
  },
  {
    id: 'bot-dc392bcd',
    name: '邮件助手',
    intro: '你来帮我处理我的邮件',
    sessionId: 'bot-sess-bot-dc392bcd',
    avatar: {
      color: 'var(--bot-palette-0)',
      pattern: ['1000001', '0111110', '1101011', '1111111', '1110111', '0111110', '0100010'],
    },
    avatarUrl: null,
    isDefault: false,
    projectIds: [],
    plugins: [],
    createdAt: 1796616493139,
    updatedAt: 1796616493139,
  },
];

const SESSIONS = [
  {
    id: 'd7c3cb54-dd90-4f3f-bbf6-e7898c425cff',
    name: 'Nebula', // Intentionally stale name to verify frontend uses bot.name ("Spider")
    sessionKind: 'bot',
    botId: 'bot-default',
    lastMessageAt: 1796632920000,
    lastPreview: '收到头像与禁弹键盘反馈',
    updatedAt: 1796632920000,
    createdAt: 1796630007038,
  },
  {
    id: 'bot-sess-bot-dc392bcd',
    name: '邮件助手',
    sessionKind: 'bot',
    botId: 'bot-dc392bcd',
    lastMessageAt: 1796632900000,
    lastPreview: '现在真有了一整排通用工具',
    updatedAt: 1796632900000,
    createdAt: 1796616493139,
  },
];

const FRIENDS_CONVERSATIONS = [
  {
    conversationId: 'conv-puerhile',
    kind: 'dm',
    friend: { userId: 'u-puerhile', neblinkId: 'puerhile', name: 'puerhile', avatarUrl: '' },
    lastMessage: { text: '好的', timestamp: 1796500000000 },
    unreadCount: 0,
  },
  {
    conversationId: 'conv-rourou',
    kind: 'dm',
    friend: { userId: 'u-rourou', neblinkId: 'rourou', name: 'RouRou', avatarUrl: '' },
    lastMessage: { text: '校园网能直连', timestamp: 1796400000000 },
    unreadCount: 0,
  },
];

async function bootApp(page, { mobile }) {
  await page.setViewportSize(mobile ? { width: 390, height: 844 } : { width: 1440, height: 900 });
  await page.addInitScript(() => {
    localStorage.setItem('nebflow_token', 'test');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('stand_sw', '0');
    localStorage.setItem('nebflow_theme', 'light');
  });

  await page.routeWebSocket(/\/ws/, (ws) => {
    ws.onMessage((msg) => {
      try {
        const parsed = JSON.parse(String(msg));
        if (parsed.type === 'getConfig') {
          ws.send(JSON.stringify({
            type: 'configData',
            config: { configured: true, features: { friends: true, bot: true } },
          }));
        } else if (parsed.type === 'getSessions') {
          ws.send(JSON.stringify({
            type: 'sessions',
            activeSessionId: SESSIONS[0].id,
            sessions: SESSIONS,
          }));
        } else if (parsed.type === 'getHistory' || parsed.type === 'historyPage') {
          ws.send(JSON.stringify({
            type: 'historyPage',
            sessionId: parsed.sessionId || SESSIONS[0].id,
            messages: [],
            hasMore: false,
          }));
        }
      } catch { /* ignore */ }
    });
  });

  await page.route('**/*', async (route) => {
    const url = new URL(route.request().url());
    const p = decodeURIComponent(url.pathname);
    const method = route.request().method();

    if (p === '/api/config') {
      return route.fulfill({ json: { configured: true, features: { botMode: true } } });
    }
    if (p === '/api/neblink/status') {
      return route.fulfill({
        json: {
          loggedIn: true,
          device: { id: 'dev-1', displayName: 'Kai', email: 'kai@stand.dev' },
          peers: [],
        },
      });
    }
    if (p === '/api/conversations') {
      return route.fulfill({ json: FRIENDS_CONVERSATIONS });
    }
    if (p === '/api/friends') {
      return route.fulfill({
        json: { friends: FRIENDS_CONVERSATIONS.map((c) => c.friend), incoming: [], blocked: [] },
      });
    }
    if (p === '/api/groups') {
      return route.fulfill({ json: { groups: [] } });
    }
    if (p === '/api/bots' && method === 'GET') {
      return route.fulfill({ json: { bots: BOTS } });
    }
    if (p === '/api/bots/bot-default/avatar' && method === 'GET') {
      return route.fulfill({ status: 200, contentType: 'image/jpeg', body: REAL_SPIDER_AVATAR });
    }
    if (p === '/api/bots/bot-default/profile' && method === 'GET') {
      return route.fulfill({ json: { bot: BOTS[0], soul: '# Spider Soul\n我是默认助手 Spider。' } });
    }
    if (p === '/api/sessions' && method === 'GET') {
      return route.fulfill({ json: { activeSessionId: SESSIONS[0].id, sessions: SESSIONS } });
    }
    if (p === '/api/onboarding/v2' && method === 'GET') {
      return route.fulfill({ json: { state: 'done', profileSaved: true, botId: 'bot-default', botName: 'Spider', configured: true } });
    }
    if (p === '/api/projects') {
      return route.fulfill({ json: { projects: [{ name: 'stand', workspace: 'D:/stand/stand', botNames: ['Spider'] }] } });
    }
    if (p.startsWith('/api/') || p.startsWith('/agents/')) return route.fulfill({ json: {} });

    const reqPath = p === '/' ? '/index.html' : p;
    const filePath = normalize(join(web, reqPath));
    if (!filePath.startsWith(web)) return route.fulfill({ status: 403 });
    try {
      const data = readFileSync(filePath);
      return route.fulfill({
        status: 200,
        contentType: mime[extname(filePath)] || 'application/octet-stream',
        body: data,
      });
    } catch {
      return route.fulfill({ status: 404 });
    }
  });

  await page.goto('http://127.0.0.1:4173/', { waitUntil: 'domcontentloaded' });
}

test('Mobile: Spider name, circular unified avatar, profile card, and no auto-focus on bot click', async ({ page }) => {
  await bootApp(page, { mobile: true });

  // Wait for Spider row in messages list
  const spiderRow = page.locator('.bot-conv-row[data-session-id="d7c3cb54-dd90-4f3f-bbf6-e7898c425cff"]');
  await expect(spiderRow).toBeVisible({ timeout: 10000 });

  // 1. Name must be Spider (NOT Nebula)
  await expect(spiderRow.locator('.bot-conv-name')).toHaveText('Spider');

  // 2. Spider avatar <img> must load real bytes (naturalWidth > 0) and match friend avatar 40x40 size & bg
  const spiderImg = spiderRow.locator('img.bot-avatar-img');
  await expect(spiderImg).toBeVisible();
  const imgMetrics = await spiderImg.evaluate((el) => ({
    complete: el.complete,
    naturalWidth: el.naturalWidth,
    width: el.getBoundingClientRect().width,
    height: el.getBoundingClientRect().height,
  }));
  expect(imgMetrics.complete).toBe(true);
  expect(imgMetrics.naturalWidth).toBeGreaterThan(0);
  expect(Math.round(imgMetrics.width)).toBe(40);
  expect(Math.round(imgMetrics.height)).toBe(40);

  // Compare bot avatar container size/bg with friend avatar container
  const friendAv = page.locator('.fm-conv-row:not(.bot-conv-row) .fm-avatar').first();
  await expect(friendAv).toBeVisible();
  const botWrap = spiderRow.locator('.bot-avatar-wrap');
  const [botStyle, friendStyle] = await Promise.all([
    botWrap.evaluate((el) => {
      const r = el.getBoundingClientRect();
      const cs = getComputedStyle(el);
      return { w: Math.round(r.width), h: Math.round(r.height), bg: cs.backgroundColor, br: cs.borderRadius };
    }),
    friendAv.evaluate((el) => {
      const r = el.getBoundingClientRect();
      const cs = getComputedStyle(el);
      return { w: Math.round(r.width), h: Math.round(r.height), bg: cs.backgroundColor, br: cs.borderRadius };
    }),
  ]);
  expect(botStyle.w).toBe(friendStyle.w);
  expect(botStyle.h).toBe(friendStyle.h);
  expect(botStyle.bg).toBe(friendStyle.bg);

  await page.screenshot({ path: join(evidenceDir, 'mobile-messages-list.png') });

  // 3. Click Spider avatar -> opens replicated .ap-pane Soul/Avatar profile modal
  await botWrap.click();
  const profileModal = page.locator('.bot-profile-modal.bot-profile-ap-shell');
  await expect(profileModal).toBeVisible();
  await expect(profileModal.locator('.ap-avatar-box')).toBeVisible();
  await expect(profileModal.locator('.bot-profile-soul-input')).toHaveValue(/Spider Soul/);
  await page.screenshot({ path: join(evidenceDir, 'mobile-bot-profile-card.png') });
  await profileModal.locator('.bot-btn-secondary', { hasText: '关闭' }).click();
  await expect(profileModal).toHaveCount(0);

  // 4. Click Spider session row -> opens chat, header shows Spider + circular avatar, #input is NOT focused!
  await spiderRow.click();
  await expect(page.locator('#session-name')).toHaveText('Spider');
  const headerImg = page.locator('#bot-header-avatar img.bot-avatar-img');
  await expect(headerImg).toBeVisible();
  const headerImgOk = await headerImg.evaluate((el) => el.complete && el.naturalWidth > 0);
  expect(headerImgOk).toBe(true);

  const activeId = await page.evaluate(() => document.activeElement?.id || '');
  expect(activeId).not.toBe('input');
  await page.screenshot({ path: join(evidenceDir, 'mobile-bot-chat-no-keyboard.png') });
});

test('Desktop: Spider name, circular avatar in messages & header, and no auto-focus on bot click', async ({ page }) => {
  await bootApp(page, { mobile: false });

  // Open messages tab in desktop activity bar
  await page.getByRole('button', { name: '消息', exact: true }).click();

  // Ensure messages panel is visible on desktop
  const spiderRow = page.locator('.bot-conv-row[data-session-id="d7c3cb54-dd90-4f3f-bbf6-e7898c425cff"]');
  await expect(spiderRow).toBeVisible({ timeout: 10000 });
  await expect(spiderRow.locator('.bot-conv-name')).toHaveText('Spider');

  await spiderRow.click();
  await expect(page.locator('#session-name')).toHaveText('Spider');
  const headerImg = page.locator('#bot-header-avatar img.bot-avatar-img');
  await expect(headerImg).toBeVisible();
  const headerImgOk = await headerImg.evaluate((el) => el.complete && el.naturalWidth > 0);
  expect(headerImgOk).toBe(true);

  const activeId = await page.evaluate(() => document.activeElement?.id || '');
  expect(activeId).not.toBe('input');

  await page.screenshot({ path: join(evidenceDir, 'desktop-messages-and-chat.png') });
});
