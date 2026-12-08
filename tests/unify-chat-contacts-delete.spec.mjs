import { test, expect } from '@playwright/test';
import { mkdirSync, readFileSync } from 'node:fs';
import { dirname, extname, join, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const rootDir = join(dirname(fileURLToPath(import.meta.url)), '..');
const web = join(rootDir, 'src', 'main', 'resources', 'web');
const evidenceDir = join(rootDir, '..', '..', 'tmp', 'feat-unify-chat-contacts-delete-20261208', 'evidence');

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
    deletedBots: [],
    deletedFriends: [],
    leftGroups: [],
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
        intro: '代码助手',
        sessionId: 'bot-sess-helper',
        avatar: { color: '#6366f1', pattern: [] },
        isDefault: false,
        sortOrder: 1,
      },
    ],
    friends: [
      { userId: 'u-alice', neblinkId: 'alice_nl', name: 'Alice', displayName: 'Alice', username: 'alice', avatarUrl: '' },
      { userId: 'u-bob', neblinkId: 'bob_nl', name: 'Bob', displayName: 'Bob', username: 'bob', avatarUrl: '' },
    ],
    groups: [
      {
        conversationId: 'grp-design',
        kind: 'group',
        title: '设计评审群',
        memberCount: 3,
        lastMessage: { id: 'gm-1', senderId: 'u-alice', body: '看看新版交互', createdAt: now - 3000 },
        lastMessageAt: now - 3000,
        unreadCount: 0,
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
      {
        conversationId: 'grp-design',
        kind: 'group',
        title: '设计评审群',
        memberCount: 3,
        lastMessage: { id: 'gm-1', senderId: 'u-alice', body: '看看新版交互', createdAt: now - 3000 },
        lastMessageAt: now - 3000,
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
    ],
  };
}

async function setupRoutes(page, state) {
  await page.addInitScript(() => {
    try {
      localStorage.setItem('nebflow_token', 'test');
      localStorage.setItem('nebflow_locale', 'zh-CN');
      localStorage.setItem('stand_locale', 'zh-CN');
      localStorage.setItem('nebflow_theme', 'light');
      localStorage.setItem('stand_sw', '0');
    } catch {}
  });

  await page.route('**/*', async (route) => {
    const req = route.request();
    const method = req.method();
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
      return route.fulfill({ json: { friends: state.friends } });
    }
    if (p.startsWith('/api/friends/') && method === 'DELETE') {
      const uid = p.slice('/api/friends/'.length);
      state.deletedFriends.push(uid);
      state.friends = state.friends.filter((f) => f.userId !== uid);
      state.conversations = state.conversations.filter((c) => !(c.friend && c.friend.userId === uid));
      return route.fulfill({ json: { ok: true } });
    }
    if (p === '/api/conversations/conv-alice/messages') {
      return route.fulfill({
        json: [
          { id: 'dm-1', senderId: 'u-alice', body: '嗨，在吗？', createdAt: Date.now() - 4000 },
          { id: 'dm-2', senderId: 'u-me', body: '在的，刚看到消息', createdAt: Date.now() - 3500 },
        ],
      });
    }
    if (p === '/api/groups') {
      return route.fulfill({ json: { groups: state.groups } });
    }
    if (p === '/api/groups/grp-design/members') {
      return route.fulfill({
        json: {
          members: [
            { userId: 'u-me', name: 'Kai', neblinkId: 'kai_nl', role: 'owner' },
            { userId: 'u-alice', name: 'Alice', neblinkId: 'alice_nl', role: 'member' },
            { userId: 'u-stranger', name: 'Stranger', neblinkId: 'stranger_nl', role: 'member' },
          ],
        },
      });
    }
    if (p === '/api/conversations/grp-design/messages' || p === '/api/groups/grp-design/messages') {
      return route.fulfill({
        json: [
          { id: 'gm-1', senderId: 'u-alice', body: '好友成员发言', createdAt: Date.now() - 3000 },
          { id: 'gm-2', senderId: 'u-stranger', body: '非好友成员发言', createdAt: Date.now() - 2500 },
          { id: 'gm-3', senderId: 'u-me', body: '我自己的发言', createdAt: Date.now() - 2000 },
        ],
      });
    }
    if (p === '/api/groups/grp-design/leave' && method === 'POST') {
      state.leftGroups.push('grp-design');
      state.groups = state.groups.filter((g) => g.conversationId !== 'grp-design');
      state.conversations = state.conversations.filter((c) => c.conversationId !== 'grp-design');
      return route.fulfill({ json: { ok: true } });
    }
    if (p === '/api/bots') {
      return route.fulfill({ json: { bots: state.bots } });
    }
    if (p.startsWith('/api/bots/') && p.endsWith('/profile')) {
      const botId = p.slice('/api/bots/'.length, -'/profile'.length);
      const bot = state.bots.find((b) => b.id === botId);
      return route.fulfill({ json: { bot, soul: `Soul of ${bot?.name || botId}` } });
    }
    if (p.startsWith('/api/bots/') && method === 'DELETE') {
      const botId = p.slice('/api/bots/'.length);
      const bot = state.bots.find((b) => b.id === botId);
      if (bot?.isDefault) {
        return route.fulfill({ status: 403, json: { error: 'Cannot delete default bot' } });
      }
      state.deletedBots.push(botId);
      state.bots = state.bots.filter((b) => b.id !== botId);
      state.sessions = state.sessions.filter((s) => s.id !== bot?.sessionId);
      return route.fulfill({ json: { ok: true, id: botId } });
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

async function openContactsTab(page, isMobile = false) {
  const btn = isMobile
    ? page.locator('[data-dock="contacts"]').first()
    : page.locator('#contacts-btn').first();
  await btn.click();
  await expect(page.locator('.fm-friend-row[data-friend-id="u-alice"]')).toBeVisible({ timeout: 10000 });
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

test.describe('Unify chat avatar interaction, contacts swipe delete, and profile card delete/leave', () => {
  test('mobile (390x844): swipe delete in contacts, profile card actions, avatar clicks & screenshots', async ({ browser }) => {
    mkdirSync(evidenceDir, { recursive: true });
    const context = await browser.newContext({ viewport: { width: 390, height: 844 }, deviceScaleFactor: 1 });
    const page = await context.newPage();
    const state = createFixtureState();
    await setupRoutes(page, state);

    await page.goto('http://localhost:1/', { waitUntil: 'domcontentloaded' });
    await page.waitForFunction(() => document.body.classList.contains('mobile-layer'));
    await openContactsTab(page, true);

    // 1. Default bot (Spider) must NOT have swipe delete
    const spiderRow = page.locator('.fm-bot-row[data-bot-id="bot-spider"]');
    await expect(spiderRow).toBeVisible();
    await expect(spiderRow).toHaveAttribute('data-default-bot', '1');
    await expect(spiderRow.locator('.conv-swipe-btn-delete')).toHaveCount(0);

    // 2. Custom bot left-swipe reveals Delete ("删除")
    const helperRow = page.locator('.fm-bot-row[data-bot-id="bot-helper"]');
    await expect(helperRow).toBeVisible();
    await swipeRowLeft(page, helperRow);
    await expect(helperRow).toHaveClass(/is-open/);
    const helperSwipeDel = helperRow.locator('.conv-swipe-btn-delete');
    await expect(helperSwipeDel).toBeVisible();
    await expect(helperSwipeDel).toHaveText('删除');
    await page.screenshot({ path: join(evidenceDir, 'mobile-light-contacts-swipe-delete.png') });

    // Close swipe by clicking row content, then test friend swipe delete
    await helperRow.locator('.conv-swipe-content').click({ force: true });

    // 3. Friend left-swipe reveals "删除好友" & confirm deletes friend u-bob
    const bobRow = page.locator('.fm-friend-row[data-friend-id="u-bob"]');
    await swipeRowLeft(page, bobRow);
    await expect(bobRow).toHaveClass(/is-open/);
    const bobSwipeDel = bobRow.locator('.conv-swipe-btn-delete');
    await expect(bobSwipeDel).toHaveText('删除好友');
    await bobSwipeDel.click();
    await expect(page.locator('#modal-overlay')).toBeVisible();
    await page.locator('#delete-confirm').first().click();
    await expect.poll(() => state.deletedFriends).toContain('u-bob');
    await expect(page.locator('.fm-friend-row[data-friend-id="u-bob"]')).toHaveCount(0);

    // 4. Open custom Bot profile card -> verify "删除 Bot" button & capture screenshot
    await helperRow.locator('.bot-avatar-clickable').click();
    const botDelBtn = page.locator('[data-bot-profile-action="delete"]');
    await expect(botDelBtn).toBeVisible();
    await expect(botDelBtn).toHaveText('删除 Bot');
    await page.screenshot({ path: join(evidenceDir, 'mobile-light-bot-profile-delete.png') });
    await page.locator('.mobile-subpage[data-subpage="bot-profile"] .mobile-back-btn').click();

    // Default Bot profile card must NOT have delete button
    await spiderRow.locator('.bot-avatar-clickable').click();
    await expect(page.locator('.mobile-subpage[data-subpage="bot-profile"]')).toBeVisible();
    await expect(page.locator('[data-bot-profile-action="delete"]')).toHaveCount(0);
    await page.locator('.mobile-subpage[data-subpage="bot-profile"] .mobile-back-btn').click();

    // 5. Switch to Messages tab -> open Friend DM -> click header avatar & inbound bubble avatar
    await page.locator('[data-dock="messages"]').first().click();
    await page.locator('.fm-conv-row[data-conversation-id="conv-alice"]').click();
    const headAv = page.locator('.fm-modal-avatar').first();
    await expect(headAv).toHaveAttribute('role', 'button');
    const inBubbleAv = page.locator('.fm-msg.in .fm-msg-avatar').first();
    await expect(inBubbleAv).toHaveAttribute('role', 'button');
    await inBubbleAv.click();
    const pfDelFriend = page.locator('[data-pf-action="delete-friend"]');
    await expect(pfDelFriend).toBeVisible();
    await expect(pfDelFriend).toHaveText('删除好友');
    await page.screenshot({ path: join(evidenceDir, 'mobile-light-friend-profile-delete.png'), animations: 'disabled' });
    await page.locator('#profile-face-overlay .mfs-back, #profile-face-overlay button[aria-label="返回"]').first().click();
    await page.locator('[aria-label="会话"] button[aria-label="返回"]').first().click();

    // 6. Open Group chat -> check member avatars & header avatar -> open Group profile -> "退出群聊"
    await page.locator('.fm-conv-row[data-conversation-id="grp-design"]').click();
    const strangerAv = page.locator('.fm-msg.in[data-message-id="gm-2"] .fm-msg-avatar');
    await expect(strangerAv).not.toHaveAttribute('role', 'button');
    const aliceInGroupAv = page.locator('.fm-msg.in[data-message-id="gm-1"] .fm-msg-avatar');
    await expect(aliceInGroupAv).toHaveAttribute('role', 'button');
    await page.locator('.fm-modal-avatar').first().click();
    const pfLeaveGroup = page.locator('[data-pf-action="leave-group"]');
    await expect(pfLeaveGroup).toBeVisible();
    await expect(pfLeaveGroup).toHaveText('退出群聊');
    await page.screenshot({ path: join(evidenceDir, 'mobile-light-group-profile-leave.png'), animations: 'disabled' });

    // Confirm leave group
    await pfLeaveGroup.click();
    await page.locator('#delete-confirm').first().click();
    await expect.poll(() => state.leftGroups).toContain('grp-design');
    await expect(page.locator('.fm-conv-row[data-conversation-id="grp-design"]')).toHaveCount(0);

    await context.close();
  });

  test('desktop (1280x800): header avatar clicks and profile delete actions', async ({ browser }) => {
    const context = await browser.newContext({ viewport: { width: 1280, height: 800 }, deviceScaleFactor: 1 });
    const page = await context.newPage();
    const state = createFixtureState();
    await setupRoutes(page, state);

    await page.goto('http://localhost:1/', { waitUntil: 'domcontentloaded' });
    await openContactsTab(page, false);

    // Click custom bot row to open Bot session -> click #bot-header-avatar -> delete Bot
    await page.locator('.fm-bot-row[data-bot-id="bot-helper"]').click();
    const botHeaderAv = page.locator('#bot-header-avatar');
    await expect(botHeaderAv).toBeVisible();
    await expect(botHeaderAv).toHaveAttribute('role', 'button');
    await botHeaderAv.click();
    const delBotBtn = page.locator('[data-bot-profile-action="delete"]');
    await expect(delBotBtn).toBeVisible();
    await delBotBtn.click();
    await page.locator('#delete-confirm').first().click();
    await expect.poll(() => state.deletedBots).toContain('bot-helper');

    // Open Messages -> Friend DM -> click header avatar -> delete Friend
    await page.locator('#messages-btn').click();
    await page.locator('.fm-conv-row[data-conversation-id="conv-alice"]').click();
    await page.locator('.fm-modal-avatar').first().click();
    const delFriendBtn = page.locator('[data-pf-action="delete-friend"]');
    await expect(delFriendBtn).toBeVisible();
    await delFriendBtn.click();
    await page.locator('#delete-confirm').first().click();
    await expect.poll(() => state.deletedFriends).toContain('u-alice');
    await expect(page.locator('.fm-conv-row[data-conversation-id="conv-alice"]')).toHaveCount(0);

    await context.close();
  });
});
