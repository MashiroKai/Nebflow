import { test, expect } from '@playwright/test';
import { mkdirSync, readFileSync } from 'node:fs';
import { dirname, extname, join, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const rootDir = join(dirname(fileURLToPath(import.meta.url)), '..');
const web = join(rootDir, 'src', 'main', 'resources', 'web');
const evidenceDir = join(rootDir, '..', '..', 'tmp', 'archive-header-panel-standard-20261208', 'evidence');

const mime = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.json': 'application/json; charset=utf-8',
};

function createFixtureState() {
  const now = Date.now();
  return {
    bots: [
      {
        id: 'bot-spider',
        name: 'Spider',
        intro: '默认协调 Bot',
        sessionId: 'bot-sess-spider',
        avatar: { color: '#3b82f6', pattern: [] },
        isDefault: true,
        sortOrder: 0,
      },
      {
        id: 'bot-helper',
        name: 'CodeHelper',
        intro: '个人助手',
        sessionId: 'bot-sess-helper',
        avatar: { color: '#6366f1', pattern: [] },
        isDefault: false,
        sortOrder: 1,
      },
    ],
    conversations: [
      {
        conversationId: 'conv-alice',
        kind: 'direct',
        friend: { userId: 'u-alice', neblinkId: 'alice_nl', name: 'Alice', displayName: 'Alice', username: 'alice', avatarUrl: '' },
        lastMessage: { id: 'dm-1', senderId: 'u-alice', body: '嗨，在吗？', createdAt: now - 4000 },
        lastMessageAt: now - 4000,
        unreadCount: 0,
      },
    ],
    sessions: [
      {
        id: 'main-sess',
        name: 'Main',
        sessionKind: 'main',
        createdAt: now - 20000,
        updatedAt: now - 20000,
      },
      {
        id: 'bot-sess-spider',
        name: 'Spider',
        sessionKind: 'bot',
        lastPreview: '我是默认 Spider',
        lastMessageAt: now - 2000,
        updatedAt: now - 2000,
        createdAt: now - 15000,
      },
      {
        id: 'bot-sess-helper',
        name: 'CodeHelper',
        sessionKind: 'bot',
        lastPreview: '我可以帮你审查代码',
        lastMessageAt: now - 1000,
        updatedAt: now - 1000,
        createdAt: now - 10000,
      },
      {
        id: 'temp-sess-1',
        name: '临时调研',
        sessionKind: 'temp',
        lastPreview: '之前聊过的临时会话',
        lastMessageAt: now - 500,
        updatedAt: now - 500,
        createdAt: now - 5000,
      },
    ],
  };
}

async function setupRoutes(page, state, theme = 'light') {
  await page.addInitScript((t) => {
    try {
      localStorage.setItem('nebflow_token', 'test');
      localStorage.setItem('nebflow_locale', 'zh-CN');
      localStorage.setItem('stand_locale', 'zh-CN');
      localStorage.setItem('nebflow_theme', t);
      localStorage.setItem('stand_theme', t);
      localStorage.setItem('stand_sw', '0');
    } catch {}
  }, theme);

  await page.route('**/*', async (route) => {
    const req = route.request();
    const url = new URL(req.url());
    const p = decodeURIComponent(url.pathname);

    if (p === '/api/config') {
      return route.fulfill({ json: { botEnabled: true, authRequired: false } });
    }
    if (p === '/api/neblink/status') {
      return route.fulfill({
        json: {
          loggedIn: true,
          userId: 'u-me',
          device: { id: 'dev-1', displayName: 'Kai', email: 'kai@stand.dev', githubLogin: 'kai-dev' },
          peers: [],
        },
      });
    }
    if (p === '/api/conversations') {
      return route.fulfill({ json: state.conversations });
    }
    if (p === '/api/friends') {
      return route.fulfill({ json: { friends: [] } });
    }
    if (p === '/api/groups') {
      return route.fulfill({ json: { groups: [] } });
    }
    if (p === '/api/bots') {
      return route.fulfill({ json: { bots: state.bots } });
    }
    if (p === '/api/sessions') {
      return route.fulfill({ json: { sessions: state.sessions } });
    }
    if (p === '/api/sessions/bot-sess-helper/messages' || p === '/api/sessions/bot-sess-helper/history') {
      return route.fulfill({
        json: {
          messages: [
            { role: 'user', content: '帮我看看代码' },
            { role: 'assistant', content: '好的，请发给我看看。' },
          ],
        },
      });
    }
    if (p === '/api/sessions/temp-sess-1/messages' || p === '/api/sessions/temp-sess-1/history') {
      return route.fulfill({
        json: {
          messages: [
            { role: 'user', content: '临时问题' },
            { role: 'assistant', content: '收到，已记录。' },
          ],
        },
      });
    }
    if (p.startsWith('/api/') || p.startsWith('/agents/')) {
      return route.fulfill({ json: {} });
    }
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
    const config = () => ws.send(JSON.stringify({ type: 'configData', config: '{}', configured: true, onboarding: 'done' }));
    config();
    ws.onMessage((raw) => {
      try {
        const msg = JSON.parse(raw);
        if (msg.type === 'getConfig') config();
      } catch {}
    });
  });
}

async function openMessagesTab(page, isMobile = false) {
  if (!isMobile) {
    const btn = page.locator('#messages-btn').first();
    await btn.click();
  } else {
    const dock = page.locator('[data-dock="messages"]').first();
    if (await dock.isVisible()) await dock.click();
  }
  await expect(page.locator('#fm-conversations .bot-conv-row[data-session-id="bot-sess-helper"]')).toBeVisible({ timeout: 10000 });
}

async function swipeRowLeft(page, locator) {
  const box = await locator.boundingBox();
  expect(box).toBeTruthy();
  const startX = box.x + box.width - 24;
  const endX = box.x + 80;
  const y = box.y + box.height / 2;
  await page.mouse.move(startX, y);
  await page.mouse.down();
  await page.mouse.move((startX + endX) / 2, y, { steps: 6 });
  await page.mouse.move(endX, y, { steps: 6 });
  await page.mouse.up();
}

async function assertStandardArchiveHeader(page, { isMobile }) {
  const header = page.locator('.fm-archive-header.mobile-page-header.ds-chrome-band');
  await expect(header).toHaveCount(1);
  const backBtn = header.locator('.mobile-back-btn.g2-fab');
  const capsule = header.locator('.mobile-panel-capsule.nf-glass');
  await expect(backBtn).toBeVisible();
  await expect(capsule).toBeVisible();
  await expect(capsule).toHaveText('已归档会话');
  await expect(backBtn.locator('svg')).toHaveCount(1);

  const expectedSize = isMobile ? 48 : 40;
  const backBox = await backBtn.boundingBox();
  const capBox = await capsule.boundingBox();
  expect(backBox).toBeTruthy();
  expect(capBox).toBeTruthy();
  expect(Math.abs(backBox.width - expectedSize)).toBeLessThanOrEqual(1);
  expect(Math.abs(backBox.height - expectedSize)).toBeLessThanOrEqual(1);
  expect(Math.abs(capBox.height - expectedSize)).toBeLessThanOrEqual(1);
  // Zero overlap between back button and centered title capsule
  expect(backBox.x + backBox.width).toBeLessThan(capBox.x);

  const headerStyle = await header.evaluate((el) => {
    const cs = getComputedStyle(el);
    return {
      position: cs.position,
      backgroundColor: cs.backgroundColor,
      borderBottomWidth: cs.borderBottomWidth,
      height: el.getBoundingClientRect().height,
    };
  });
  expect(headerStyle.position).toBe('absolute');
  expect(headerStyle.backgroundColor).toBe('rgba(0, 0, 0, 0)');
  expect(headerStyle.height).toBe(0);

  return { backBox, capBox, gap: capBox.x - (backBox.x + backBox.width) };
}

test.describe('Bot session archive & auto-restore', () => {
  test.beforeAll(() => {
    mkdirSync(evidenceDir, { recursive: true });
  });

  test('Desktop light: archive FAB symmetry, context menu archive/restore/delete, draft & send auto-restore', async ({ page }) => {
    await page.setViewportSize({ width: 1280, height: 800 });
    const state = createFixtureState();
    await setupRoutes(page, state, 'light');
    await page.goto('http://127.0.0.1:4173/', { waitUntil: 'domcontentloaded' });
    await openMessagesTab(page, false);

    // 1. Verify bottom-left Archive FAB is symmetric with bottom-right Temp Session FAB
    const tempFab = page.locator('.bot-fab-wrap[data-bot-fab="messages"] .bot-fab-btn');
    const archiveFab = page.locator('.bot-fab-wrap[data-bot-fab="messages-archive"] .bot-fab-btn');
    await expect(tempFab).toBeVisible();
    await expect(archiveFab).toBeVisible();

    const panelBox = await page.locator('#panel-messages').boundingBox();
    const tempBox = await tempFab.boundingBox();
    const archBox = await archiveFab.boundingBox();
    expect(Math.abs(tempBox.y - archBox.y)).toBeLessThanOrEqual(2);
    expect(Math.abs(tempBox.width - archBox.width)).toBeLessThanOrEqual(1);
    expect(Math.abs(tempBox.height - archBox.height)).toBeLessThanOrEqual(1);
    const leftMargin = archBox.x - panelBox.x;
    const rightMargin = (panelBox.x + panelBox.width) - (tempBox.x + tempBox.width);
    expect(Math.abs(leftMargin - rightMargin)).toBeLessThanOrEqual(2);

    await page.screenshot({ path: join(evidenceDir, '01-desktop-light-normal-list.png') });

    // 2. Right-click Bot session -> shows "归档" (not "不显示")
    const helperRow = page.locator('#fm-conversations .bot-conv-row[data-session-id="bot-sess-helper"]');
    await helperRow.click({ button: 'right' });
    const ctxMenu = page.locator('.fm-context-menu').last();
    await expect(ctxMenu).toBeVisible();
    await expect(ctxMenu.getByText('归档', { exact: true })).toBeVisible();
    await expect(ctxMenu.getByText('不显示', { exact: true })).toHaveCount(0);
    await page.screenshot({ path: join(evidenceDir, '02-desktop-light-context-menu-archive.png') });

    // Click "归档"
    await ctxMenu.getByText('归档', { exact: true }).click();
    await expect(page.locator('#fm-conversations .bot-conv-row[data-session-id="bot-sess-helper"]')).toHaveCount(0);

    // Also archive temp-sess-1 for send-message auto-restore test later
    const tempRow = page.locator('#fm-conversations .bot-conv-row[data-session-id="temp-sess-1"]');
    await tempRow.click({ button: 'right' });
    await page.locator('.fm-context-menu').last().getByText('归档', { exact: true }).click();
    await expect(page.locator('#fm-conversations .bot-conv-row[data-session-id="temp-sess-1"]')).toHaveCount(0);

    // 3. Click bottom-left Archive FAB -> opens archive list view with back button
    await archiveFab.click();
    await expect(page.locator('#panel-messages.is-archive-view')).toBeVisible();
    const deskLightGeo = await assertStandardArchiveHeader(page, { isMobile: false });
    console.log('[GEO desktop-light]', JSON.stringify(deskLightGeo));
    await expect(page.locator('#fm-conversations .bot-conv-row[data-session-id="bot-sess-helper"]')).toBeVisible();
    await expect(page.locator('#fm-conversations .bot-conv-row[data-session-id="temp-sess-1"]')).toBeVisible();
    await page.screenshot({ path: join(evidenceDir, '01-desktop-archive-light.png') });

    // 4. Right-click archived session -> shows "恢复" and "删除"
    const archivedHelper = page.locator('#fm-conversations .bot-conv-row[data-session-id="bot-sess-helper"]');
    await archivedHelper.click({ button: 'right' });
    const archCtx = page.locator('.fm-context-menu').last();
    await expect(archCtx.getByText('恢复', { exact: true })).toBeVisible();
    await expect(archCtx.getByText('删除', { exact: true })).toBeVisible();
    await page.screenshot({ path: join(evidenceDir, '04-desktop-light-archive-context-menu.png') });
    // Dismiss context menu
    await page.keyboard.press('Escape');

    // 5. Click archived session -> opens chat window, stays archived until draft/send
    await archivedHelper.click();
    await expect(page.locator('#fm-conversations .bot-conv-row[data-session-id="bot-sess-helper"]')).toBeVisible();

    // Type a draft -> auto-restores bot-sess-helper!
    const input = page.locator('#input');
    await input.fill('草稿自动恢复测试');
    await expect(page.locator('#fm-conversations .bot-conv-row[data-session-id="bot-sess-helper"]')).toHaveCount(0);

    // Click back button -> returns to normal list where bot-sess-helper is restored
    await page.locator('.fm-archive-header .fm-archive-back-btn').click();
    await expect(page.locator('#panel-messages.is-archive-view')).toHaveCount(0);
    await expect(page.locator('#fm-conversations .bot-conv-row[data-session-id="bot-sess-helper"]')).toBeVisible();
    await page.screenshot({ path: join(evidenceDir, '10-desktop-light-auto-restored.png') });

    // Now test send-message auto-restore on temp-sess-1
    await archiveFab.click();
    const archivedTemp = page.locator('#fm-conversations .bot-conv-row[data-session-id="temp-sess-1"]');
    await expect(archivedTemp).toBeVisible();
    await archivedTemp.click();
    await input.fill('发送消息自动恢复');
    await input.press('Enter');
    await page.locator('.fm-archive-header .fm-archive-back-btn').click();
    await expect(page.locator('#fm-conversations .bot-conv-row[data-session-id="temp-sess-1"]')).toBeVisible();
  });

  test('Desktop dark: archive list view', async ({ page }) => {
    await page.setViewportSize({ width: 1280, height: 800 });
    await page.emulateMedia({ colorScheme: 'dark' });
    const state = createFixtureState();
    await setupRoutes(page, state, 'dark');
    await page.goto('http://127.0.0.1:4173/', { waitUntil: 'domcontentloaded' });
    await page.evaluate(() => { document.documentElement.setAttribute('data-theme', 'dark'); });
    await openMessagesTab(page, false);

    const helperRow = page.locator('#fm-conversations .bot-conv-row[data-session-id="bot-sess-helper"]');
    await helperRow.click({ button: 'right' });
    await page.locator('.fm-context-menu').last().getByText('归档', { exact: true }).click();

    await page.locator('.bot-fab-wrap[data-bot-fab="messages-archive"] .bot-fab-btn').click();
    await expect(page.locator('#panel-messages.is-archive-view')).toBeVisible();
    const deskDarkGeo = await assertStandardArchiveHeader(page, { isMobile: false });
    console.log('[GEO desktop-dark]', JSON.stringify(deskDarkGeo));
    await expect(page.locator('#fm-conversations .bot-conv-row[data-session-id="bot-sess-helper"]')).toBeVisible();
    await page.screenshot({ path: join(evidenceDir, '02-desktop-archive-dark.png') });
  });

  test('Mobile: symmetric archive FAB, swipe archive, archive list with back button, swipe restore/delete', async ({ browser }) => {
    const context = await browser.newContext({ viewport: { width: 390, height: 844 }, deviceScaleFactor: 1 });
    const page = await context.newPage();
    const state = createFixtureState();
    await setupRoutes(page, state, 'light');
    await page.goto('http://127.0.0.1:4173/', { waitUntil: 'domcontentloaded' });
    await page.waitForFunction(() => document.body.classList.contains('mobile-layer'));
    await openMessagesTab(page, true);

    const tempFab = page.locator('.bot-fab-wrap[data-bot-fab="messages"] .bot-fab-btn');
    const archiveFab = page.locator('.bot-fab-wrap[data-bot-fab="messages-archive"] .bot-fab-btn');
    await expect(tempFab).toBeVisible();
    await expect(archiveFab).toBeVisible();

    const tempBox = await tempFab.boundingBox();
    const archBox = await archiveFab.boundingBox();
    expect(Math.abs(tempBox.y - archBox.y)).toBeLessThanOrEqual(2);
    expect(Math.abs(archBox.x - (390 - (tempBox.x + tempBox.width)))).toBeLessThanOrEqual(2);
    await page.screenshot({ path: join(evidenceDir, '06-mobile-normal-list.png') });

    // Left-swipe Bot session -> shows "归档"
    const helperRow = page.locator('#fm-conversations .bot-conv-row[data-session-id="bot-sess-helper"]');
    await swipeRowLeft(page, helperRow);
    const hideBtn = helperRow.locator('[data-swipe-action="hide"]');
    await expect(hideBtn).toBeVisible();
    await expect(hideBtn).toHaveText('归档');
    await page.screenshot({ path: join(evidenceDir, '07-mobile-swipe-archive.png') });

    await hideBtn.click();
    await expect(page.locator('#fm-conversations .bot-conv-row[data-session-id="bot-sess-helper"]')).toHaveCount(0);

    // Enter Archive view on mobile
    await archiveFab.click();
    await expect(page.locator('.mobile-page[data-page="messages"].is-archive-view')).toBeVisible();
    const mobLightGeo = await assertStandardArchiveHeader(page, { isMobile: true });
    console.log('[GEO mobile-light]', JSON.stringify(mobLightGeo));
    const archivedHelper = page.locator('#fm-conversations .bot-conv-row[data-session-id="bot-sess-helper"]');
    await expect(archivedHelper).toBeVisible();
    await page.screenshot({ path: join(evidenceDir, '03-mobile-archive-light.png') });

    // Left-swipe archived session -> shows "恢复" and "删除"
    await swipeRowLeft(page, archivedHelper);
    const restoreBtn = archivedHelper.locator('[data-swipe-action="restore"]');
    const deleteBtn = archivedHelper.locator('[data-swipe-action="delete"]');
    await expect(restoreBtn).toBeVisible();
    await expect(restoreBtn).toHaveText('恢复');
    await expect(deleteBtn).toBeVisible();
    await expect(deleteBtn).toHaveText('删除');
    await page.screenshot({ path: join(evidenceDir, '09-mobile-archive-swipe-restore-delete.png') });

    // Click "恢复" -> returns to normal list on back
    await restoreBtn.click();
    await expect(page.locator('#fm-conversations .bot-conv-row[data-session-id="bot-sess-helper"]')).toHaveCount(0);
    await page.locator('.fm-archive-header .fm-archive-back-btn').click();
    await expect(page.locator('#fm-conversations .bot-conv-row[data-session-id="bot-sess-helper"]')).toBeVisible();
  });

  test('Mobile dark: archive list view', async ({ browser }) => {
    const context = await browser.newContext({ viewport: { width: 390, height: 844 }, deviceScaleFactor: 1, colorScheme: 'dark' });
    const page = await context.newPage();
    const state = createFixtureState();
    await setupRoutes(page, state, 'dark');
    await page.goto('http://127.0.0.1:4173/', { waitUntil: 'domcontentloaded' });
    await page.evaluate(() => { document.documentElement.setAttribute('data-theme', 'dark'); });
    await page.waitForFunction(() => document.body.classList.contains('mobile-layer'));
    await openMessagesTab(page, true);

    const helperRow = page.locator('#fm-conversations .bot-conv-row[data-session-id="bot-sess-helper"]');
    await swipeRowLeft(page, helperRow);
    const hideBtn = helperRow.locator('[data-swipe-action="hide"]');
    await expect(hideBtn).toBeVisible();
    await hideBtn.click();

    await page.locator('.bot-fab-wrap[data-bot-fab="messages-archive"] .bot-fab-btn').click();
    await expect(page.locator('.mobile-page[data-page="messages"].is-archive-view')).toBeVisible();
    const mobDarkGeo = await assertStandardArchiveHeader(page, { isMobile: true });
    console.log('[GEO mobile-dark]', JSON.stringify(mobDarkGeo));
    await expect(page.locator('#fm-conversations .bot-conv-row[data-session-id="bot-sess-helper"]')).toBeVisible();
    await page.screenshot({ path: join(evidenceDir, '04-mobile-archive-dark.png') });
  });
});
