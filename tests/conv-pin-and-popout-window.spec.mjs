// conv-pin-and-popout-window.spec.mjs — 电脑端右键菜单「置顶/取消置顶/独立窗口打开」+ 手机端资料页「置顶聊天」开关 E2E 回归
import { createServer } from 'node:http';
import { readFileSync, existsSync, mkdirSync, statSync } from 'node:fs';
import { resolve, extname, normalize } from 'node:path';
import { loadPlaywright, launchBrowser, settle } from '../scripts/lib/visual-harness.mjs';

let checks = 0;
function ok(name, cond, detail = '') {
  if (!cond) {
    console.error(`FAIL ${name}${detail ? ' :: ' + detail : ''}`);
    throw new Error(name);
  }
  checks++;
  console.log(`PASS ${name}${detail ? ' :: ' + detail : ''}`);
}

const WEB_ROOT = resolve(process.cwd(), 'src/main/resources/web');
const EVIDENCE_DIR = process.env.EVIDENCE_DIR
  ? resolve(process.env.EVIDENCE_DIR)
  : resolve(process.cwd(), '../..', 'tmp/conv-pin-and-popout-window-20261208/evidence');
mkdirSync(EVIDENCE_DIR, { recursive: true });

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'application/javascript; charset=utf-8',
  '.mjs': 'application/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.ico': 'image/x-icon',
  '.woff2': 'font/woff2',
  '.woff': 'font/woff',
  '.ttf': 'font/ttf',
};

const BOT_PATTERN = ['0111110', '1000001', '1010101', '1000001', '1011101', '1000001', '0111110'];

function createTestServer() {
  const pinnedKeys = new Set();
  const friendPinned = new Map();
  const friendMuted = new Map();

  const friends = [
    { userId: 'u-1', neblinkId: 'f1', name: 'puerhile', avatarUrl: '', remark: null, since: '2026-12-01T00:00:00Z' },
    { userId: 'u-2', neblinkId: 'f2', name: 'RouRou', avatarUrl: '', remark: null, since: '2026-12-01T00:00:00Z' },
  ];
  const bots = [
    {
      id: 'b1',
      name: 'Spider',
      avatar: { color: '#ef4444', pattern: BOT_PATTERN },
      intro: '多节点调度与巡检助手',
      plugins: [],
      modelRef: null,
      sessionId: 'bot-sess-b1',
      createdAt: 1764620000000,
      updatedAt: 1764620000000,
    },
  ];
  const baseConvs = [
    {
      conversationId: 'conv-u-1',
      kind: 'direct',
      friendUserId: 'u-1',
      unreadCount: 0,
      lastMessage: { id: 101, senderUserId: 'u-1', content: '晚上一起 review PR', createdAt: '2026-12-07T10:00:00Z' },
      lastMessageAt: Date.parse('2026-12-07T10:00:00Z'),
    },
    {
      conversationId: 'conv-u-2',
      kind: 'direct',
      friendUserId: 'u-2',
      unreadCount: 0,
      lastMessage: { id: 102, senderUserId: 'u-2', content: '好的没问题', createdAt: '2026-12-07T08:00:00Z' },
      lastMessageAt: Date.parse('2026-12-07T08:00:00Z'),
    },
  ];

  const jsonRes = (res, status, obj) => {
    res.writeHead(status, { 'Content-Type': 'application/json; charset=utf-8' });
    res.end(JSON.stringify(obj));
  };

  const readJson = (req) => new Promise((resolveBody) => {
    const chunks = [];
    req.on('data', (c) => chunks.push(c));
    req.on('end', () => {
      try { resolveBody(JSON.parse(Buffer.concat(chunks).toString('utf8') || '{}')); }
      catch { resolveBody({}); }
    });
  });

  const server = createServer(async (req, res) => {
    const u = new URL(req.url || '/', 'http://127.0.0.1');
    const path = u.pathname;

    if (path === '/api/neblink/status') {
      return jsonRes(res, 200, { loggedIn: true, userId: 'self-1', relay: { available: true }, device: { id: 'self-1', name: '本机', platform: 'windows' }, peers: [] });
    }
    if (path === '/api/friends') {
      return jsonRes(res, 200, {
        friends: friends.map((f) => ({
          ...f,
          pinned: friendPinned.get(f.userId) ? true : null,
          muted: friendMuted.get(f.userId) ? true : null,
        })),
        incoming: [],
        outgoing: [],
      });
    }
    const pinFriendMatch = path.match(/^\/api\/friends\/([^/]+)\/pinned$/);
    if (pinFriendMatch && req.method === 'PUT') {
      const body = await readJson(req);
      if (body.pinned) friendPinned.set(decodeURIComponent(pinFriendMatch[1]), true);
      else friendPinned.delete(decodeURIComponent(pinFriendMatch[1]));
      return jsonRes(res, 200, { ok: true });
    }
    if (path === '/api/conversations/pinned') {
      if (req.method === 'GET') {
        return jsonRes(res, 200, { pinnedKeys: Array.from(pinnedKeys) });
      }
      if (req.method === 'PUT') {
        const body = await readJson(req);
        if (body.pinned) pinnedKeys.add(String(body.key));
        else pinnedKeys.delete(String(body.key));
        return jsonRes(res, 200, { ok: true });
      }
    }
    if (path === '/api/conversations') {
      return jsonRes(res, 200, baseConvs.map((c) => {
        const f = friends.find((x) => x.userId === c.friendUserId);
        return {
          ...c,
          friend: {
            ...f,
            pinned: friendPinned.get(f.userId) ? true : null,
            muted: friendMuted.get(f.userId) ? true : null,
          },
        };
      }));
    }
    const msgsMatch = path.match(/^\/api\/conversations\/([^/]+)\/messages$/);
    if (msgsMatch) {
      const cid = decodeURIComponent(msgsMatch[1]);
      const conv = baseConvs.find((c) => c.conversationId === cid);
      return jsonRes(res, 200, conv ? [conv.lastMessage] : []);
    }
    if (path === '/api/groups') return jsonRes(res, 200, []);
    if (path === '/api/groups/invites') return jsonRes(res, 200, { incoming: [] });
    if (path === '/api/devices') return jsonRes(res, 200, { devices: [] });
    if (path === '/api/bots') return jsonRes(res, 200, { bots });
    const botProfileMatch = path.match(/^\/api\/bots\/([^/]+)$/);
    if (botProfileMatch) {
      const b = bots.find((x) => x.id === decodeURIComponent(botProfileMatch[1]));
      return jsonRes(res, 200, { bot: b || bots[0], soul: '你是 Spider。' });
    }
    if (path === '/api/models') return jsonRes(res, 200, { models: [] });
    if (path === '/api/projects') return jsonRes(res, 200, { projects: [] });
    if (path === '/api/plugins') return jsonRes(res, 200, { plugins: [] });
    if (path === '/api/profile/sync-status') return jsonRes(res, 200, { status: {} });
    if (path.startsWith('/api/')) return jsonRes(res, 200, { ok: true });

    let rel = path === '/' ? 'index.html' : path.replace(/^\/+/, '');
    const filePath = normalize(resolve(WEB_ROOT, rel));
    if (!filePath.startsWith(WEB_ROOT) || !existsSync(filePath) || statSync(filePath).isDirectory()) {
      res.writeHead(404);
      res.end('Not Found');
      return;
    }
    const ext = extname(filePath);
    res.writeHead(200, { 'Content-Type': MIME[ext] || 'application/octet-stream' });
    res.end(readFileSync(filePath));
  });

  return server;
}

function buildWsInitScript() {
  return () => {
    window.__E2E_AUTH_USER = 'e2e-pin-user';
    const SESSIONS = [
      { id: 'main-1', name: 'Nebula', agentName: 'Nebula', updatedAt: 1764610000000 },
      {
        id: 'bot-sess-b1',
        botId: 'b1',
        name: 'Spider',
        sessionKind: 'bot',
        lastPreview: '三路刚回执，结果同步给你',
        lastMessageAt: 1764620000000,
        updatedAt: 1764620000000,
      },
      {
        id: 'temp-1',
        name: '可用工具介绍',
        sessionKind: 'temp',
        lastPreview: '临时会话预览',
        lastMessageAt: 1764618000000,
        updatedAt: 1764618000000,
      },
    ];
    class MockWS {
      static CONNECTING = 0;
      static OPEN = 1;
      static CLOSING = 2;
      static CLOSED = 3;
      constructor(url) {
        this.url = url;
        this.readyState = 0;
        setTimeout(() => {
          this.readyState = 1;
          this.onopen?.({ type: 'open' });
          this._emit({ type: 'serverConfig', version: '2026.12.08-e2e', deviceId: 'dev-e2e' });
          this._emit({
            type: 'configData',
            config: { llm: { providers: {} }, features: { friends: true, bot: true } },
          });
          this._emit({ type: 'sessionList', sessions: SESSIONS, activeId: 'main-1', folders: [] });
        }, 15);
      }
      _emit(msg) {
        this.onmessage?.({ data: JSON.stringify(msg) });
      }
      send(raw) {
        let msg = {};
        try { msg = JSON.parse(raw); } catch { return; }
        if (msg.type === 'listSessions') {
          this._emit({ type: 'sessionList', sessions: SESSIONS, activeId: 'main-1', folders: [] });
        } else if (msg.type === 'getHistory') {
          this._emit({
            type: 'historyPage',
            sessionId: msg.sessionId,
            messages: [{ role: 'assistant', content: `欢迎来到 ${msg.sessionId}`, timestamp: 1764620000000 }],
            offset: 0,
            total: 1,
          });
        } else if (msg.type === 'listAgents') {
          this._emit({ type: 'agentList', agents: [{ name: 'Nebula' }] });
        }
      }
      close() { this.readyState = 3; }
    }
    window.WebSocket = MockWS;
  };
}

async function listOrder(page) {
  return page.evaluate(() => {
    return Array.from(document.querySelectorAll('#fm-conversations .fm-conv-row')).map((r) => ({
      convId: r.dataset.conversationId || null,
      sessId: r.dataset.sessionId || null,
      pinned: r.dataset.pinned === '1',
      name: r.querySelector('.fm-row-name')?.textContent?.trim() || '',
    }));
  });
}

async function main() {
  const server = createTestServer();
  await new Promise((r) => server.listen(0, '127.0.0.1', r));
  const { port } = server.address();
  const baseUrl = `http://127.0.0.1:${port}/`;
  console.log(`Ephemeral server listening on ${baseUrl}`);

  const loaded = loadPlaywright();
  const { browser } = await launchBrowser(loaded.mod.playwright || loaded.mod);

  try {
    // ── 1. Desktop E2E (1280×800, dpr=1) ──────────────────────────────────
    const deskCtx = await browser.newContext({
      viewport: { width: 1280, height: 800 },
      deviceScaleFactor: 1,
      colorScheme: 'dark',
    });
    await deskCtx.addInitScript(buildWsInitScript());
    const page = await deskCtx.newPage();
    await page.goto(baseUrl, { waitUntil: 'domcontentloaded' });
    await page.locator('#messages-btn').click();
    await page.locator('#fm-conversations .fm-conv-row').first().waitFor({ state: 'visible', timeout: 8000 });
    await settle(page, 400);

    const initRows = await listOrder(page);
    ok('desktop initial list has friend + bot + temp', initRows.length === 4, JSON.stringify(initRows.map((x) => x.name)));

    // Right-click Friend RouRou -> verify menu items & pin
    const rouRow = page.locator('#fm-conversations .fm-conv-row[data-conversation-id="conv-u-2"]');
    await rouRow.click({ button: 'right' });
    await page.locator('.fm-context-menu').waitFor({ state: 'visible' });
    const menuItems1 = await page.locator('.fm-context-menu button').allTextContents();
    ok('desktop context menu has 置顶 + 独立窗口打开',
      menuItems1.includes('置顶') && menuItems1.includes('独立窗口打开'),
      JSON.stringify(menuItems1));
    ok('desktop context menu has dividers',
      await page.locator('.fm-context-menu .fm-context-menu-sep').count() >= 1);
    await page.screenshot({ path: resolve(EVIDENCE_DIR, '01-desktop-context-menu.png') });

    await page.locator('.fm-context-menu button', { hasText: '置顶' }).click();
    await settle(page, 250);
    const afterPinRou = await listOrder(page);
    ok('pinning friend moves RouRou to top', afterPinRou[0].convId === 'conv-u-2' && afterPinRou[0].pinned, JSON.stringify(afterPinRou[0]));

    // Right-click RouRou again -> verify 取消置顶 -> unpin
    await page.locator('#fm-conversations .fm-conv-row[data-conversation-id="conv-u-2"]').click({ button: 'right' });
    await page.locator('.fm-context-menu').waitFor({ state: 'visible' });
    const menuItems2 = await page.locator('.fm-context-menu button').allTextContents();
    ok('pinned row context menu switches to 取消置顶', menuItems2.includes('取消置顶'), JSON.stringify(menuItems2));
    await page.locator('.fm-context-menu button', { hasText: '取消置顶' }).click();
    await settle(page, 250);
    const afterUnpinRou = await listOrder(page);
    ok('unpinning friend restores timestamp order', afterUnpinRou[0].convId !== 'conv-u-2', JSON.stringify(afterUnpinRou.map((x) => x.name)));

    // Right-click Bot Spider -> pin + persist across reload
    await page.locator('#fm-conversations .fm-conv-row[data-session-id="bot-sess-b1"]').click({ button: 'right' });
    await page.locator('.fm-context-menu button', { hasText: '置顶' }).click();
    await settle(page, 300);
    await page.screenshot({ path: resolve(EVIDENCE_DIR, '02-desktop-pinned-list.png') });

    await page.reload({ waitUntil: 'domcontentloaded' });
    await settle(page, 300);
    if (!(await page.locator('#fm-conversations').isVisible())) {
      await page.locator('#messages-btn').click();
    }
    await page.locator('#fm-conversations .fm-conv-row').first().waitFor({ state: 'visible', timeout: 8000 });
    await settle(page, 400);
    const afterReload = await listOrder(page);
    ok('bot pin persists after reload', afterReload[0].sessId === 'bot-sess-b1' && afterReload[0].pinned, JSON.stringify(afterReload[0]));

    // Popout window on Friend puerhile
    const popupPromise = deskCtx.waitForEvent('page');
    await page.locator('#fm-conversations .fm-conv-row[data-conversation-id="conv-u-1"]').click({ button: 'right' });
    await page.locator('.fm-context-menu button', { hasText: '独立窗口打开' }).click();
    const popoutPage = await popupPromise;
    await popoutPage.waitForLoadState('domcontentloaded');
    await settle(popoutPage, 600);
    const popoutUrl = popoutPage.url();
    ok('popout URL has ?popout=1&conv=conv-u-1', popoutUrl.includes('popout=1') && popoutUrl.includes('conv=conv-u-1'), popoutUrl);
    const popoutState = await popoutPage.evaluate(() => {
      const ab = document.getElementById('activity-bar');
      const sb = document.getElementById('sidebar');
      const abHidden = !ab || getComputedStyle(ab).display === 'none';
      const sbHidden = !sb || getComputedStyle(sb).display === 'none';
      const headerText = document.getElementById('header')?.textContent || '';
      return { abHidden, sbHidden, headerText };
    });
    ok('popout hides activity-bar and sidebar', popoutState.abHidden && popoutState.sbHidden, JSON.stringify(popoutState));
    ok('popout mounts target friend conversation', popoutState.headerText.includes('puerhile'), popoutState.headerText);
    await popoutPage.screenshot({ path: resolve(EVIDENCE_DIR, '03-desktop-popout-window.png') });
    await popoutPage.close();

    // Popout window on Bot Spider
    const botPopupPromise = deskCtx.waitForEvent('page');
    await page.locator('#fm-conversations .fm-conv-row[data-session-id="bot-sess-b1"]').click({ button: 'right' });
    await page.locator('.fm-context-menu button', { hasText: '独立窗口打开' }).click();
    const botPopout = await botPopupPromise;
    await botPopout.waitForLoadState('domcontentloaded');
    await settle(botPopout, 600);
    ok('bot popout URL has ?popout=1&sess=bot-sess-b1',
      botPopout.url().includes('popout=1') && botPopout.url().includes('sess=bot-sess-b1'),
      botPopout.url());
    const botPopoutActive = await botPopout.evaluate(() => ({
      abHidden: getComputedStyle(document.getElementById('activity-bar')).display === 'none',
      sbHidden: getComputedStyle(document.getElementById('sidebar')).display === 'none',
      title: document.getElementById('header')?.textContent || '',
    }));
    ok('bot popout hides nav/list and opens Spider', botPopoutActive.abHidden && botPopoutActive.sbHidden && botPopoutActive.title.includes('Spider'), JSON.stringify(botPopoutActive));
    await botPopout.close();
    await deskCtx.close();

    // ── 2. Mobile E2E (390×844, dpr=1) ───────────────────────────────────
    const mobCtx = await browser.newContext({
      viewport: { width: 390, height: 844 },
      deviceScaleFactor: 1,
      isMobile: true,
      hasTouch: true,
      colorScheme: 'light',
    });
    await mobCtx.addInitScript(buildWsInitScript());
    const mob = await mobCtx.newPage();
    await mob.goto(baseUrl, { waitUntil: 'domcontentloaded' });
    await mob.locator('#fm-conversations .fm-conv-row').first().waitFor({ state: 'visible', timeout: 8000 });
    await settle(mob, 400);

    // Open Bot Spider profile from avatar click
    await mob.locator('#fm-conversations .fm-conv-row[data-session-id="bot-sess-b1"] .bot-avatar-wrap').click();
    await mob.locator('[data-bot-toggle="pinned"]').waitFor({ state: 'visible', timeout: 5000 });
    await settle(mob, 250);
    const botPinBefore = await mob.locator('[data-bot-toggle="pinned"]').getAttribute('aria-checked');
    ok('mobile Bot profile shows 置顶聊天 toggle reflecting pinned state', botPinBefore === 'true', botPinBefore);
    await mob.screenshot({ path: resolve(EVIDENCE_DIR, '04-mobile-bot-profile-pin.png') });

    // Toggle Bot pin OFF
    await mob.locator('[data-bot-toggle="pinned"]').click();
    await settle(mob, 250);
    const botPinAfter = await mob.locator('[data-bot-toggle="pinned"]').getAttribute('aria-checked');
    ok('mobile Bot profile toggle updates aria-checked to false', botPinAfter === 'false', botPinAfter);
    // Close Bot profile subpage
    await mob.locator('.mobile-subpage[data-subpage="bot-profile"] .mobile-back-btn').click();
    await settle(mob, 300);

    // Open Friend RouRou chat -> open Friend profile -> toggle 置顶聊天 ON
    await mob.locator('#fm-conversations .fm-conv-row[data-conversation-id="conv-u-2"]').click();
    await settle(mob, 300);
    await mob.locator('.fm-modal-avatar, .fm-main-head .fm-modal-avatar').first().click();
    await mob.locator('#profile-face-overlay [data-pf-toggle="pinned"]').waitFor({ state: 'visible', timeout: 5000 });
    await settle(mob, 250);
    await mob.locator('#profile-face-overlay [data-pf-toggle="pinned"]').click();
    await settle(mob, 300);
    const friendPinChecked = await mob.locator('#profile-face-overlay [data-pf-toggle="pinned"]').getAttribute('aria-checked');
    ok('mobile Friend profile 置顶聊天 toggle switches to true', friendPinChecked === 'true', friendPinChecked);
    await mob.screenshot({ path: resolve(EVIDENCE_DIR, '05-mobile-friend-profile-pin.png') });

    // Reload mobile and verify RouRou is pinned at top
    await mob.reload({ waitUntil: 'domcontentloaded' });
    await mob.locator('#fm-conversations .fm-conv-row').first().waitFor({ state: 'visible', timeout: 8000 });
    await settle(mob, 400);
    const mobOrder = await listOrder(mob);
    ok('mobile Friend pin persists at top after reload', mobOrder[0].convId === 'conv-u-2' && mobOrder[0].pinned, JSON.stringify(mobOrder[0]));

    await mobCtx.close();
    console.log(`ALL CHECKS PASSED (${checks} assertions)`);
  } finally {
    await browser.close();
    server.close();
  }
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});
