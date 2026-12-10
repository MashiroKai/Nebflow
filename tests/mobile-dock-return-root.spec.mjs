import { test, expect } from '@playwright/test';
import { readFileSync, mkdirSync } from 'node:fs';
import { dirname, extname, join, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const rootDir = join(dirname(fileURLToPath(import.meta.url)), '..');
const web = join(rootDir, 'src', 'main', 'resources', 'web');
const evidenceDir = join(rootDir, '..', '..', 'tmp', 'fix-mobile-dock-return-root-20261210', 'evidence');
mkdirSync(evidenceDir, { recursive: true });
test.use({ deviceScaleFactor: 1 });

const mime = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.json': 'application/json; charset=utf-8',
};

function createScenario() {
  return {
    bots: [
      {
        id: 'bot-pscube',
        name: 'PsCube',
        intro: '几何与建模助手',
        sessionId: 'bot-sess-pscube',
        avatar: { color: '#3b82f6', pattern: [] },
        isDefault: false,
        projectIds: [],
        plugins: [],
        updatedAt: 1700000005000,
      },
    ],
    sessions: [
      {
        id: 'bot-sess-pscube',
        name: 'PsCube',
        sessionKind: 'bot',
        lastPreview: '已就绪，随时开始',
        lastMessageAt: 1700000005000,
        updatedAt: 1700000005000,
      },
    ],
  };
}

async function bootMobile(page, scenario, { theme = 'light' } = {}) {
  const pageErrors = [];
  page.on('pageerror', (err) => pageErrors.push(String(err)));

  await page.emulateMedia({ colorScheme: theme });
  await page.setViewportSize({ width: 390, height: 844 });
  await page.addInitScript(({ themeMode }) => {
    localStorage.setItem('nebflow_token', 'test');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('stand_sw', '0');
    localStorage.setItem('nebflow_theme', themeMode);
    localStorage.setItem('nebflow_mock_social', JSON.stringify({
      friends: [
        { userId: 'u-alice', neblinkId: 'alice', name: 'Alice', avatarUrl: '', since: Date.now() - 86400e3 },
      ],
      incoming: [],
      outgoing: [],
      conversations: [
        {
          conversationId: 'c-alice',
          friend: { userId: 'u-alice', neblinkId: 'alice', name: 'Alice', avatarUrl: '' },
          lastMessage: { id: 101, senderId: 'u-alice', kind: 'text', body: '你好，记得看下方案', createdAt: Date.now() - 60e3 },
          unreadCount: 0,
          pendingAskCount: 0,
        },
      ],
      messages: {
        'c-alice': [
          { id: 101, senderId: 'u-alice', kind: 'text', body: '你好，记得看下方案', createdAt: Date.now() - 60e3 },
        ],
      },
    }));
  }, { themeMode: theme });

  await page.route('**/*', async (route) => {
    const url = new URL(route.request().url());
    const p = decodeURIComponent(url.pathname);
    const method = route.request().method();

    if (p === '/api/neblink/status') {
      return route.fulfill({
        json: {
          loggedIn: true,
          device: { id: 'dev-1', displayName: 'Kai', email: 'kai@stand.dev', githubLogin: 'kai-dev' },
          peers: [],
        },
      });
    }
    if (p === '/api/projects') return route.fulfill({ json: { projects: [] } });
    if (p === '/api/plugins') return route.fulfill({ json: { plugins: [], rejected: [] } });
    if (p === '/api/models') return route.fulfill({ json: { models: [{ ref: 'openai/gpt-5', label: 'GPT-5' }] } });
    if (p === '/api/bots' && method === 'GET') return route.fulfill({ json: { bots: scenario.bots } });
    if (p === '/api/onboarding/v2') return route.fulfill({ json: { state: 'done', configured: true, profileSaved: true } });
    if (p === '/api/friends') {
      return route.fulfill({
        json: {
          friends: [
            { userId: 'u-alice', neblinkId: 'alice', name: 'Alice', avatarUrl: '', since: Date.now() - 86400e3 },
          ],
          incoming: [],
          outgoing: [],
        },
      });
    }
    if (p === '/api/conversations') {
      return route.fulfill({
        json: [
          {
            conversationId: 'c-alice',
            friend: { userId: 'u-alice', neblinkId: 'alice', name: 'Alice', avatarUrl: '' },
            lastMessage: { id: 101, senderId: 'u-alice', kind: 'text', body: '你好，记得看下方案', createdAt: Date.now() - 60e3 },
            unreadCount: 0,
            pendingAskCount: 0,
          },
        ],
      });
    }
    if (p === '/api/conversations/c-alice/messages') {
      return route.fulfill({
        json: [
          { id: 101, senderId: 'u-alice', kind: 'text', body: '你好，记得看下方案', createdAt: Date.now() - 60e3 },
        ],
      });
    }
    if (p.startsWith('/api/') || p.startsWith('/agents/')) return route.fulfill({ json: {} });

    const reqPath = p === '/' ? '/index.html' : p;
    const file = normalize(join(web, reqPath));
    if (!file.startsWith(web)) return route.fulfill({ status: 403 });
    try {
      return route.fulfill({
        status: 200,
        contentType: mime[extname(file)] || 'application/octet-stream',
        body: readFileSync(file),
      });
    } catch {
      return route.fulfill({ status: 404 });
    }
  });

  await page.routeWebSocket(/\/ws/, (ws) => {
    ws.onMessage((raw) => {
      let msg;
      try {
        msg = JSON.parse(String(raw));
      } catch {
        return;
      }
      if (msg.type === 'getConfig') {
        ws.send(JSON.stringify({
          type: 'configData',
          config: '{"features":{"friends":true,"bots":true},"llm":{"providers":{"openai":{}}}}',
          configured: true,
        }));
      } else if (msg.type === 'getHistory') {
        ws.send(JSON.stringify({
          type: 'historyPage',
          sessionId: msg.sessionId,
          messages: [
            { type: 'ai', text: `当前会话：${msg.sessionId}`, timestamp: 1700000000001 },
          ],
          total: 1,
          offset: 0,
          hasMore: false,
        }));
      } else if (msg.type === 'listSessions') {
        ws.send(JSON.stringify({ type: 'sessionList', sessions: scenario.sessions }));
      }
    });
  });

  await page.goto('http://127.0.0.1/');
  await expect(page.locator('#mobile-dock .dock-key[data-dock="messages"]')).toBeVisible({ timeout: 15000 });
  await expect(page.locator('.mobile-page.live[data-page="messages"]')).toBeVisible();
  await expect(page.locator('#fm-conversations')).toContainText('Alice', { timeout: 15000 });
  return pageErrors;
}

async function assertNoHorizontalOverflow(page) {
  const overflow = await page.evaluate(() => ({
    scrollWidth: document.documentElement.scrollWidth,
    innerWidth: window.innerWidth,
  }));
  expect(overflow.scrollWidth).toBeLessThanOrEqual(overflow.innerWidth);
}

test('mobile dock returns to default root view from archive and sub-pages (light)', async ({ page }) => {
  const pageErrors = await bootMobile(page, createScenario(), { theme: 'light' });

  // 1. 进入消息归档界面
  const archiveFab = page.locator('.mobile-page[data-page="messages"] .bot-fab-wrap[data-bot-fab="messages-archive"] button');
  await expect(archiveFab).toBeVisible({ timeout: 10000 });
  await archiveFab.click();

  const messagesPage = page.locator('.mobile-page[data-page="messages"]');
  await expect(messagesPage).toHaveClass(/is-archive-view/);
  await expect(messagesPage.locator('.fm-archive-header .mobile-panel-capsule')).toBeVisible();
  await expect(archiveFab).toBeHidden();
  await assertNoHorizontalOverflow(page);
  await page.screenshot({ path: join(evidenceDir, 'mobile-390-light-archive.png') });

  // 2. 点击底部 dock「消息」图标，必须立刻退出归档态并回到消息列表
  await page.locator('#mobile-dock .dock-key[data-dock="messages"]').click();
  await expect(messagesPage).not.toHaveClass(/is-archive-view/);
  await expect(messagesPage.locator('.fm-archive-header')).toHaveCount(0);
  await expect(page.locator('#fm-conversations')).toContainText('Alice');
  await expect(archiveFab).toBeVisible();
  const navAfterArchive = await page.evaluate(() => window.__nfMobileNav?.stack);
  expect(navAfterArchive).toEqual(['messages']);
  await assertNoHorizontalOverflow(page);
  await page.screenshot({ path: join(evidenceDir, 'mobile-390-light-back-to-list.png') });

  // 3. 从「消息」点进会话详情（stack = ['messages', 'chat']），再点 dock「消息」返回消息列表
  await page.locator('#fm-conversations .fm-row').filter({ hasText: 'PsCube' }).click();
  await expect.poll(() => page.evaluate(() => window.__nfMobileNav?.top)).toBe('chat');
  await page.locator('#mobile-dock .dock-key[data-dock="messages"]').click();
  await expect(messagesPage).toHaveClass(/live/);
  await expect(page.locator('#fm-conversations')).toContainText('Alice');
  expect(await page.evaluate(() => window.__nfMobileNav?.stack)).toEqual(['messages']);
  await assertNoHorizontalOverflow(page);

  // 4. 从「工作台」进入子页（设置），再点 dock「工作台」返回工作台默认顶层界面
  await page.locator('#mobile-dock .dock-key[data-dock="workbench"]').click();
  const workbenchPage = page.locator('.mobile-page[data-page="workbench"]');
  await expect(workbenchPage).toHaveClass(/live/);
  await workbenchPage.locator('.mf-hub-row[data-hub-page="settings"]').click();
  await expect(page.locator('.mobile-page[data-page="settings"]')).toHaveClass(/live/);
  expect(await page.evaluate(() => window.__nfMobileNav?.stack)).toEqual(['workbench', 'settings']);
  await page.locator('#mobile-dock .dock-key[data-dock="workbench"]').click();
  await expect(workbenchPage).toHaveClass(/live/);
  await expect(page.locator('.mobile-page[data-page="settings"]')).not.toHaveClass(/live/);
  expect(await page.evaluate(() => window.__nfMobileNav?.stack)).toEqual(['workbench']);
  await assertNoHorizontalOverflow(page);

  // 5. 从「看板」打开卡叠视图（若有文档卡可见），再点 dock「看板」关闭卡叠并回到看板默认界面
  await page.locator('#mobile-dock .dock-key[data-dock="canvas"]').click();
  const canvasPage = page.locator('.mobile-page[data-page="canvas"]');
  await expect(canvasPage).toHaveClass(/live/);
  const stackBtn = canvasPage.locator('.mf-cv-stack');
  if (await stackBtn.isVisible()) {
    await stackBtn.click();
    await expect(canvasPage.locator('.mf-stack-view')).toHaveClass(/open/);
    await page.locator('#mobile-dock .dock-key[data-dock="canvas"]').click();
    await expect(canvasPage.locator('.mf-stack-view')).not.toHaveClass(/open/);
    expect(await page.evaluate(() => window.__nfMobileNav?.stack)).toEqual(['canvas']);
    await assertNoHorizontalOverflow(page);
  }

  expect(pageErrors).toEqual([]);
});

test('mobile dock returns from archive to message list (dark)', async ({ page }) => {
  const pageErrors = await bootMobile(page, createScenario(), { theme: 'dark' });

  const archiveFab = page.locator('.mobile-page[data-page="messages"] .bot-fab-wrap[data-bot-fab="messages-archive"] button');
  await expect(archiveFab).toBeVisible({ timeout: 10000 });
  await archiveFab.click();

  const messagesPage = page.locator('.mobile-page[data-page="messages"]');
  await expect(messagesPage).toHaveClass(/is-archive-view/);

  await page.locator('#mobile-dock .dock-key[data-dock="messages"]').click();
  await expect(messagesPage).not.toHaveClass(/is-archive-view/);
  await expect(messagesPage.locator('.fm-archive-header')).toHaveCount(0);
  await expect(page.locator('#fm-conversations')).toContainText('Alice');
  await expect(archiveFab).toBeVisible();
  expect(await page.evaluate(() => window.__nfMobileNav?.stack)).toEqual(['messages']);
  await assertNoHorizontalOverflow(page);
  await page.screenshot({ path: join(evidenceDir, 'mobile-390-dark-back-to-list.png') });

  expect(pageErrors).toEqual([]);
});
