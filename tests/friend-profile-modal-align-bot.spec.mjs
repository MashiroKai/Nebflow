// friend-profile-modal-align-bot.spec.mjs — 好友资料页与 Bot 资料弹窗容器/视觉风格对齐回归 + 三端实拍
import { test, expect } from '@playwright/test';
import { readFileSync, mkdirSync } from 'node:fs';
import { join, dirname, extname, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const ROOT = join(dirname(fileURLToPath(import.meta.url)), '..');
const WEB = join(ROOT, 'src', 'main', 'resources', 'web');
const EVIDENCE_DIR = join(ROOT, '..', '..', 'tmp', 'friend-profile-modal-align-bot-20261210', 'evidence');
mkdirSync(EVIDENCE_DIR, { recursive: true });

const SID = 'friend-profile-align-bot-spec';
const MIME = {
  '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css',
  '.svg': 'image/svg+xml', '.png': 'image/png', '.ico': 'image/x-icon',
  '.json': 'application/json', '.woff2': 'font/woff2', '.woff': 'font/woff', '.ttf': 'font/ttf',
};

const F_MAIN = {
  userId: 'u-f1', neblinkId: 'alice#1001', name: 'Alice', avatarUrl: '',
  remark: '同事 · 设计组', bio: '负责视觉与交互走查。', since: 1762000000000,
};

function seed() {
  const NOW = Date.now();
  return {
    self: { userId: 'me', username: 'Mashiro', neblinkId: 'me@example.com', name: 'Kai', avatarUrl: '', bio: '' },
    users: [],
    friends: [{ ...F_MAIN }],
    incoming: [],
    outgoing: [],
    conversations: [{
      conversationId: 'c-f1',
      friend: { ...F_MAIN },
      lastMessage: { id: 1, senderId: 'u-f1', kind: 'text', body: '在吗，帮忙看下好友资料弹窗', createdAt: NOW },
      unreadCount: 0,
    }],
    messages: { 'c-f1': [{ id: 1, type: 'user', text: '在吗，帮忙看下好友资料弹窗', timestamp: NOW }] },
    groups: [],
    groupInvites: [],
    groupMembers: {},
    _now: NOW,
  };
}

async function boot(page, { theme = 'light' } = {}) {
  await page.addInitScript(({ s, themeVal }) => {
    localStorage.setItem('nebflow_token', 'e2e-token');
    localStorage.setItem('neblink_token', 'e2e-token');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('neblink_locale', 'zh-CN');
    localStorage.setItem('nebflow_theme', themeVal);
    localStorage.setItem('theme', themeVal);
    localStorage.setItem('fm_api_mock', '1');
    localStorage.setItem('fm_api_mock_seed', JSON.stringify(s));
    localStorage.setItem('fm_api_mock_delay', '0');
    Object.defineProperty(navigator.serviceWorker, 'register', { value: () => Promise.resolve(), configurable: true });
  }, { s: seed(), themeVal: theme });

  await page.route('**/*', (route) => {
    const url = new URL(route.request().url());
    let p = decodeURIComponent(url.pathname);
    if (p === '/') p = '/index.html';
    if (p === '/agents/Nebula/agent.json') {
      return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
    }
    if (p.startsWith('/api/')) {
      if (/^\/api\/sessions\/[^/]+\/history$/.test(p)) {
        return route.fulfill({
          status: 200,
          contentType: 'application/json',
          body: JSON.stringify({ messages: [{ id: 'm1', type: 'user', text: '在吗', timestamp: 1762000000000 }], hasMore: false }),
        });
      }
      if (p === '/api/sessions') {
        return route.fulfill({
          status: 200,
          contentType: 'application/json',
          body: JSON.stringify({ sessions: [{ id: SID, name: 'root', agentName: 'Nebula' }], activeId: SID }),
        });
      }
      if (p === '/api/neblink/status') {
        return route.fulfill({
          status: 200,
          contentType: 'application/json',
          body: JSON.stringify({ loggedIn: true, device: { id: 'd1', name: 'DESKTOP-TEST', platform: 'windows' }, peers: [] }),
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
    const sendConfig = () => ws.send(JSON.stringify({ type: 'configData', config: '{}', configured: true, onboarding: 'done' }));
    const sendSessions = () => ws.send(JSON.stringify({
      type: 'sessionList',
      sessions: [{ id: SID, name: 'root', agentName: 'Nebula' }],
      folders: [],
      activeId: SID,
    }));
    sendConfig();
    sendSessions();
    ws.onMessage((raw) => {
      let m;
      try { m = JSON.parse(raw); } catch { return; }
      if (m.type === 'getConfig') sendConfig();
      else if (m.type === 'getSessions' || m.type === 'listSessions') sendSessions();
      else if (m.type === 'getHistory') ws.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0 }));
    });
  });

  await page.goto('http://127.0.0.1:18080/', { waitUntil: 'domcontentloaded' });
  await page.waitForFunction(async (sid) => {
    const s = (await import('/js/state.js')).default;
    return s.activeSessionId === sid && s.ws && s.ws.readyState === 1 && !!document.getElementById('fm-conversations');
  }, SID, { timeout: 15000 });
  await page.waitForTimeout(300);
  if (theme === 'dark') {
    await page.evaluate(() => {
      document.documentElement.dataset.theme = 'dark';
      document.documentElement.classList.add('dark');
    });
  }
}

async function openFriendConvAndProfile(page) {
  const convRow = page.locator('#fm-conversations [data-conv-id="c-f1"], #fm-conversations .fm-conv-item').first();
  if (await convRow.count()) {
    await convRow.click();
    await page.waitForTimeout(150);
  }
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
  await page.waitForTimeout(260);
}

test.describe('desktop light 1440x900', () => {
  test.use({ viewport: { width: 1440, height: 900 } });

  test('居中弹窗形态 + 备注编辑 + 三路关闭（关闭钮/遮罩/ESC）', async ({ page }) => {
    const errors = [];
    page.on('pageerror', (e) => errors.push(e.message));
    page.on('console', (msg) => { if (msg.type() === 'error') errors.push(msg.text()); });

    await boot(page, { theme: 'light' });
    await openFriendConvAndProfile(page);

    const metrics = await page.evaluate(() => {
      const ov = document.getElementById('profile-face-overlay');
      const modal = ov.querySelector('.pf-modal');
      const r = modal.getBoundingClientRect();
      const ovStyle = getComputedStyle(ov);
      const modalStyle = getComputedStyle(modal);
      const titleStyle = getComputedStyle(modal.querySelector('.cfg-modal-title > span'));
      return {
        pfKind: ov.dataset.pfKind,
        width: Math.round(r.width),
        height: Math.round(r.height),
        left: Math.round(r.left),
        right: Math.round(r.right),
        top: Math.round(r.top),
        bottom: Math.round(r.bottom),
        viewportW: window.innerWidth,
        viewportH: window.innerHeight,
        ovBg: ovStyle.backgroundColor,
        modalBg: modalStyle.backgroundColor,
        borderRadius: modalStyle.borderRadius,
        boxShadow: modalStyle.boxShadow,
        titleAlign: titleStyle.textAlign,
        hasCloseBtn: !!modal.querySelector('#profile-face-close'),
      };
    });

    expect(metrics.pfKind).toBe('friend');
    expect(metrics.width).toBe(560);
    expect(metrics.left).toBeGreaterThan(200);
    expect(metrics.right).toBeLessThan(1240);
    expect(metrics.top).toBeGreaterThan(20);
    expect(metrics.bottom).toBeLessThan(880);
    expect(metrics.borderRadius).not.toBe('0px');
    expect(metrics.ovBg).toBe('rgba(0, 0, 0, 0)');
    expect(metrics.modalBg).not.toBe('rgba(0, 0, 0, 0)');
    expect(metrics.boxShadow).not.toBe('none');
    expect(metrics.titleAlign).toBe('center');
    expect(metrics.hasCloseBtn).toBe(true);

    await page.screenshot({ path: join(EVIDENCE_DIR, 'desktop-light-1440x900.png') });

    // 备注编辑 + 保存
    const remarkInput = page.locator('#profile-face-overlay [data-pf-field="remark"] input');
    await remarkInput.fill('核心搭档 · 视觉');
    const saveAll = page.locator('#profile-face-overlay .pf-edit-submit');
    await expect(saveAll).toBeVisible();
    await saveAll.click();
    await expect(page.locator('#profile-face-overlay .pf-hero-name')).toHaveText('核心搭档 · 视觉');
    await expect(page.locator('#profile-face-overlay .pf-edit-bar')).toBeHidden();

    // 1) 点关闭钮关闭
    await page.locator('#profile-face-close').click();
    await expect(page.locator('#profile-face-overlay')).toBeHidden();

    // 2) 重开后点遮罩关闭
    await openFriendConvAndProfile(page);
    await expect(page.locator('#profile-face-overlay .pf-hero-name')).toHaveText('核心搭档 · 视觉');
    await page.mouse.click(24, 24);
    await expect(page.locator('#profile-face-overlay')).toBeHidden();

    // 3) 重开后按 ESC 关闭
    await openFriendConvAndProfile(page);
    await page.keyboard.press('Escape');
    await expect(page.locator('#profile-face-overlay')).toBeHidden();

    expect(errors).toEqual([]);
  });
});

test.describe('desktop dark 1440x900', () => {
  test.use({ viewport: { width: 1440, height: 900 } });

  test('暗色主题居中弹窗无透底无溢出', async ({ page }) => {
    await boot(page, { theme: 'dark' });
    await openFriendConvAndProfile(page);

    const darkMetrics = await page.evaluate(() => {
      const modal = document.querySelector('#profile-face-overlay .pf-modal');
      const r = modal.getBoundingClientRect();
      const s = getComputedStyle(modal);
      return {
        width: Math.round(r.width),
        overflowX: modal.scrollWidth > modal.clientWidth,
        bg: s.backgroundColor,
        radius: s.borderRadius,
      };
    });

    expect(darkMetrics.width).toBe(560);
    expect(darkMetrics.overflowX).toBe(false);
    expect(darkMetrics.bg).not.toBe('rgba(0, 0, 0, 0)');
    expect(darkMetrics.radius).not.toBe('0px');

    await page.screenshot({ path: join(EVIDENCE_DIR, 'desktop-dark-1440x900.png') });
  });
});

test.describe('mobile 390x844', () => {
  test.use({ viewport: { width: 390, height: 844 }, hasTouch: true });

  test('手机端铺平次级页 + 返回钮无溢出', async ({ page }) => {
    await boot(page, { theme: 'light' });
    await page.waitForFunction(() => document.body.classList.contains('mobile-layer'));
    await openFriendConvAndProfile(page);

    const mobileMetrics = await page.evaluate(() => {
      const ov = document.getElementById('profile-face-overlay');
      const modal = ov.querySelector('.pf-modal');
      const r = modal.getBoundingClientRect();
      return {
        width: Math.round(r.width),
        ovWidth: Math.round(ov.getBoundingClientRect().width),
        overflowX: modal.scrollWidth > modal.clientWidth,
        hasBack: ov.querySelectorAll('.mfs-back').length,
        hasCloseX: ov.querySelectorAll('#profile-face-close').length,
      };
    });

    expect(mobileMetrics.width).toBe(390);
    expect(mobileMetrics.ovWidth).toBe(390);
    expect(mobileMetrics.overflowX).toBe(false);
    expect(mobileMetrics.hasBack).toBe(1);
    expect(mobileMetrics.hasCloseX).toBe(0);

    await page.screenshot({ path: join(EVIDENCE_DIR, 'mobile-390x844.png') });
  });
});
