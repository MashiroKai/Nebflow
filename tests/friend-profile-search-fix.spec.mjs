// friend-profile-search-fix.spec.mjs — 好友资料页顶部防遮挡 + 好友对话右上角搜索入口统一 E2E
//
// 覆盖面：
//   1. 手机端（390×844 × light/dark）：
//      - 好友对话右上角为搜索钮 `.mh-chrome-btn[data-chrome="search"]`（无 `.mh-sess-more`），
//        点击可打开当前好友会话范围的聊天记录搜索。
//      - 点击居中好友头像或名称胶囊直开好友资料页 `#profile-face-overlay`。
//      - 好友资料页 & 群资料页顶部悬浮控件（`.mfs-back`、`.mobile-panel-capsule`）与
//        `.pf-hero` / `.pf-fields` 的 boundingBox 零重叠（overlap === 0）。
//   2. 桌面端（1440×900 × light/dark）：
//      - 好友对话顶栏 `#search-btn` 可打开当前好友会话范围搜索；
//      - 点击好友名称/头像可打开好友资料页，头栏与 `.pf-hero` 零重叠；
//   3. 双端全流程零横向溢出、零 pageerror / console.error，并输出实拍截图到 evidence 目录。

import { test, expect } from '@playwright/test';
import { mkdirSync, readFileSync } from 'node:fs';
import { join, dirname, extname, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const ROOT = join(dirname(fileURLToPath(import.meta.url)), '..');
const WEB = join(ROOT, 'src', 'main', 'resources', 'web');
const EVIDENCE_DIR = process.env.EVIDENCE_DIR
  || 'D:/stand/stand/.stand/tmp/friend-profile-search-fix-20261209/evidence';
const SID = 'fpsf-root';
const MIME = {
  '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css',
  '.svg': 'image/svg+xml', '.png': 'image/png', '.ico': 'image/x-icon',
  '.json': 'application/json', '.woff2': 'font/woff2', '.woff': 'font/woff', '.ttf': 'font/ttf',
};

const F_MAIN = {
  userId: 'u-rourou', neblinkId: 'rourou@stand', name: 'RouRou', avatarUrl: '',
  remark: '产品体验官', bio: '测试好友资料页顶部让位与搜索入口统一。', since: 1762000000000,
};
const G_MAIN = {
  groupId: 'g-1', name: '前端体验群', avatarUrl: '', memberCount: 3,
  description: '群资料页顶部让位验证群', myRemark: '群备注',
};

function makeSeed() {
  const NOW = Date.now();
  return {
    self: { userId: 'me', username: 'Mashiro', neblinkId: 'me@stand', name: '我自己', avatarUrl: '', bio: '' },
    users: [], friends: [{ ...F_MAIN }], incoming: [], outgoing: [],
    conversations: [
      {
        conversationId: 'c-rourou', friend: { ...F_MAIN },
        lastMessage: { id: 1, senderId: 'u-rourou', kind: 'text', body: '在吗，看看顶部有没有遮挡', createdAt: NOW },
        unreadCount: 0,
      },
      {
        conversationId: 'grp:g-1', kind: 'group', groupId: 'g-1', name: G_MAIN.name,
        memberCount: 3,
        lastMessage: { id: 2, senderId: 'u-rourou', kind: 'text', body: '群消息测试', createdAt: NOW - 1000 },
        unreadCount: 0,
      },
    ],
    messages: {
      'c-rourou': [{ id: 1, senderId: 'u-rourou', kind: 'text', body: '在吗，看看顶部有没有遮挡', createdAt: NOW }],
      'grp:g-1': [{ id: 2, senderId: 'u-rourou', kind: 'text', body: '群消息测试', createdAt: NOW - 1000 }],
    },
    groups: [{ ...G_MAIN }], groupInvites: [], groupMembers: { 'g-1': [] }, _now: NOW,
  };
}

function boxOverlap(a, b) {
  if (!a || !b) return 0;
  const x = Math.max(0, Math.min(a.x + a.width, b.x + b.width) - Math.max(a.x, b.x));
  const y = Math.max(0, Math.min(a.y + a.height, b.y + b.height) - Math.max(a.y, b.y));
  return Math.round(x * y);
}

async function bootApp(page, { theme = 'light', mobile = true } = {}) {
  mkdirSync(EVIDENCE_DIR, { recursive: true });
  await page.setViewportSize(mobile ? { width: 390, height: 844 } : { width: 1440, height: 900 });
  await page.emulateMedia({ colorScheme: theme });
  await page.addInitScript(({ s, t }) => {
    localStorage.setItem('nebflow_token', 'e2e-token');
    localStorage.setItem('neblink_token', 'e2e-token');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('neblink_locale', 'zh-CN');
    localStorage.setItem('nebflow_theme', t);
    localStorage.setItem('fm_api_mock', '1');
    localStorage.setItem('fm_api_mock_seed', JSON.stringify(s));
    localStorage.setItem('fm_api_mock_delay', '0');
    Object.defineProperty(navigator, 'serviceWorker', {
      value: { register: () => Promise.resolve() }, configurable: true,
    });
  }, { s: makeSeed(), t: theme });

  await page.route('**/*', (route) => {
    const url = new URL(route.request().url());
    let p = decodeURIComponent(url.pathname);
    if (p === '/') p = '/index.html';
    if (p === '/agents/Nebula/agent.json') {
      return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
    }
    if (p.startsWith('/api/')) {
      if (p === '/api/sessions') {
        return route.fulfill({
          status: 200, contentType: 'application/json',
          body: JSON.stringify({ sessions: [{ id: SID, name: 'root', agentName: 'Nebula' }], activeId: SID }),
        });
      }
      if (p === '/api/neblink/status') {
        return route.fulfill({
          status: 200, contentType: 'application/json',
          body: JSON.stringify({ loggedIn: true, device: { id: 'd1', name: 'DESKTOP', platform: 'windows' }, peers: [] }),
        });
      }
      return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
    }
    const file = normalize(join(WEB, p));
    if (!file.startsWith(normalize(WEB))) return route.fulfill({ status: 403, body: 'forbidden' });
    try {
      return route.fulfill({ status: 200, contentType: MIME[extname(file)] || 'application/octet-stream', body: readFileSync(file) });
    } catch {
      return route.fulfill({ status: 404, body: 'not found' });
    }
  });

  await page.routeWebSocket(/\/ws/, (ws) => {
    const sendConfig = () => ws.send(JSON.stringify({
      type: 'configData', config: '{"features":{"friends":true}}', configured: true, onboarding: 'done',
    }));
    const sendSessions = () => ws.send(JSON.stringify({
      type: 'sessionList', sessions: [{ id: SID, name: 'root', agentName: 'Nebula' }], folders: [], activeId: SID,
    }));
    sendConfig();
    sendSessions();
    ws.onMessage((raw) => {
      let m; try { m = JSON.parse(raw); } catch { return; }
      if (m.type === 'getConfig') sendConfig();
      else if (m.type === 'getSessions' || m.type === 'listSessions') sendSessions();
      else if (m.type === 'getHistory') {
        ws.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0 }));
      }
    });
  });

  await page.goto('http://localhost:1/');
  await page.waitForFunction(async (sid) => {
    const st = (await import('/js/state.js')).default;
    return st.activeSessionId === sid && st.ws && st.ws.readyState === 1;
  }, SID, { timeout: 20000 });
  await page.waitForTimeout(350);
}

for (const theme of ['light', 'dark']) {
  test(`手机端 390×844 (${theme})：好友资料页顶部零遮挡 + 右上角搜索入口统一`, async ({ page }) => {
    const errors = [];
    page.on('pageerror', (e) => errors.push(`pageerror: ${e.message}`));
    page.on('console', (m) => { if (m.type() === 'error') errors.push(`console: ${m.text()}`); });

    await bootApp(page, { theme, mobile: true });

    // 打开好友对话
    await page.evaluate(async (f) => {
      const nav = await import('/js/mobile/navController.js');
      nav.dockTo('messages');
      const { openChatWithFriend } = await import('/js/messages.js');
      await openChatWithFriend(f);
    }, F_MAIN);

    const CONV = '.mobile-page[data-page="conversation"].live';
    await page.waitForSelector(`${CONV} .mh-sess-head`, { timeout: 10000 });
    await page.waitForTimeout(350);

    // 1. 右上角为搜索按钮，无 .mh-sess-more
    await expect(page.locator(`${CONV} .mh-sess-more`)).toHaveCount(0);
    const searchBtn = page.locator(`${CONV} .mh-chrome-btn[data-chrome="search"]`);
    await expect(searchBtn).toHaveCount(1);
    await expect(searchBtn).toBeVisible();

    if (theme === 'light') {
      await page.screenshot({ path: join(EVIDENCE_DIR, 'mobile-friend-conv-light.png') });
    }

    // 2. 点击右上角搜索按钮 → 打开当前好友会话范围的搜索页
    await searchBtn.click();
    await page.waitForSelector('#search-overlay.on', { timeout: 8000 });
    await expect(page.locator('.mobile-page[data-page="search"].live')).toHaveCount(1);
    await page.waitForTimeout(250);
    // 退回好友对话
    await page.locator('.mobile-page[data-page="search"].live .mobile-back-btn').click();
    await page.waitForSelector(`${CONV} .mh-sess-head`, { timeout: 8000 });
    await page.waitForTimeout(250);

    // 3. 点击居中好友名称胶囊直开好友资料页（无菜单）
    await page.locator(`${CONV} .fm-modal-title-btn`).click();
    await page.waitForSelector('#profile-face-overlay:not([hidden]) .pf-modal', { timeout: 8000 });
    await expect(page.locator('.fm-context-menu')).toHaveCount(0);
    await page.waitForTimeout(350);

    // 4. 几何零重叠断言：悬浮返回圆钮 & 胶囊 vs .pf-hero & .pf-fields
    const backBox = await page.locator('#profile-face-overlay .mfs-back').boundingBox();
    const capsuleBox = await page.locator('#profile-face-overlay .mobile-panel-capsule').boundingBox();
    const heroBox = await page.locator('#profile-face-overlay .pf-hero').boundingBox();
    const fieldsBox = await page.locator('#profile-face-overlay .pf-fields').boundingBox();

    expect(backBox, '返回按钮必须可见').not.toBeNull();
    expect(capsuleBox, '顶部胶囊必须可见').not.toBeNull();
    expect(heroBox, '好友资料 hero 区必须可见').not.toBeNull();
    expect(fieldsBox, '好友资料字段区必须可见').not.toBeNull();

    expect(boxOverlap(backBox, heroBox), '返回钮不得遮挡 .pf-hero').toBe(0);
    expect(boxOverlap(capsuleBox, heroBox), '顶部胶囊不得遮挡 .pf-hero').toBe(0);
    expect(boxOverlap(backBox, fieldsBox), '返回钮不得遮挡 .pf-fields').toBe(0);
    expect(boxOverlap(capsuleBox, fieldsBox), '顶部胶囊不得遮挡 .pf-fields').toBe(0);

    await page.screenshot({ path: join(EVIDENCE_DIR, `mobile-friend-profile-${theme}.png`) });

    // 5. 关闭好友资料页，并验证群资料页同样零重叠
    await page.locator('#profile-face-overlay .mfs-back').click();
    await page.waitForTimeout(300);

    await page.evaluate(async (g) => {
      const { openGroupProfile } = await import('/js/profileFace.js');
      await openGroupProfile(g);
    }, G_MAIN);
    await page.waitForSelector('#profile-face-overlay:not([hidden]) .pf-modal', { timeout: 8000 });
    await page.waitForTimeout(350);

    const gBackBox = await page.locator('#profile-face-overlay .mfs-back').boundingBox();
    const gCapsuleBox = await page.locator('#profile-face-overlay .mobile-panel-capsule').boundingBox();
    const gHeroBox = await page.locator('#profile-face-overlay .pf-hero').boundingBox();
    expect(boxOverlap(gBackBox, gHeroBox), '群资料页返回钮不得遮挡 .pf-hero').toBe(0);
    expect(boxOverlap(gCapsuleBox, gHeroBox), '群资料页顶部胶囊不得遮挡 .pf-hero').toBe(0);

    if (theme === 'light') {
      await page.screenshot({ path: join(EVIDENCE_DIR, 'mobile-group-profile-light.png') });
    }

    const overflow = await page.evaluate(() => document.documentElement.scrollWidth - window.innerWidth);
    expect(overflow, '手机端零横向溢出').toBeLessThanOrEqual(0);
    expect(errors).toEqual([]);
  });

  test(`桌面端 1440×900 (${theme})：好友对话右上角搜索 + 资料页顶部零重叠`, async ({ page }) => {
    const errors = [];
    page.on('pageerror', (e) => errors.push(`pageerror: ${e.message}`));
    page.on('console', (m) => { if (m.type() === 'error') errors.push(`console: ${m.text()}`); });

    await bootApp(page, { theme, mobile: false });

    // 打开桌面端好友对话
    await page.evaluate(async (f) => {
      const { openChatWithFriend } = await import('/js/messages.js');
      await openChatWithFriend(f);
    }, F_MAIN);
    await page.waitForSelector('#header .fm-modal-title-btn', { timeout: 10000 });
    await page.waitForTimeout(350);

    if (theme === 'light') {
      await page.screenshot({ path: join(EVIDENCE_DIR, 'desktop-friend-conv-light.png') });
    }

    // 1. 桌面端顶栏右侧搜索按钮可见，点击打开搜索弹窗
    const deskSearch = page.locator('#search-btn');
    await expect(deskSearch).toBeVisible();
    await deskSearch.click();
    await page.waitForSelector('#search-overlay.on', { timeout: 8000 });
    await page.evaluate(async () => { const m = await import('/js/chatSearch.js'); m.closeSearchModal(); });
    await page.waitForTimeout(250);

    // 2. 点击好友名称打开资料页，断言头栏与 .pf-hero 零重叠
    await page.locator('#header .fm-modal-title-btn').click();
    await page.waitForSelector('#profile-face-overlay:not([hidden]) .pf-modal', { timeout: 8000 });
    await page.waitForTimeout(350);

    const closeBox = await page.locator('#profile-face-close').boundingBox();
    const heroBox = await page.locator('#profile-face-overlay .pf-hero').boundingBox();
    expect(closeBox).not.toBeNull();
    expect(heroBox).not.toBeNull();
    expect(boxOverlap(closeBox, heroBox), '桌面端资料页关闭钮不得遮挡 .pf-hero').toBe(0);

    await page.screenshot({ path: join(EVIDENCE_DIR, `desktop-friend-profile-${theme}.png`) });

    const overflow = await page.evaluate(() => document.documentElement.scrollWidth - window.innerWidth);
    expect(overflow, '桌面端零横向溢出').toBeLessThanOrEqual(0);
    expect(errors).toEqual([]);
  });
}
