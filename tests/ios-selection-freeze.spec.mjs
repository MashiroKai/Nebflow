// ios-selection-freeze.spec.mjs — 手机端设备会话长按选字卡死修复回归 E2E
// 对照 WebKit (iPhone 390×844) 与 Chromium (390×844) + 普通 Bot/好友会话回归 + 桌面右键不回归
// Run: node tests/ios-selection-freeze.spec.mjs
import { chromium, webkit } from 'playwright-core';
import { readFileSync, mkdirSync } from 'node:fs';
import { join, dirname, extname, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const ROOT = join(dirname(fileURLToPath(import.meta.url)), '..');
const WEB = join(ROOT, 'src', 'main', 'resources', 'web');
const EVIDENCE_DIR = 'D:\\stand\\stand\\.stand\\tmp\\task-ios-selection-freeze-20261211\\evidence';
mkdirSync(EVIDENCE_DIR, { recursive: true });

const MIME = {
  '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css',
  '.svg': 'image/svg+xml', '.png': 'image/png', '.json': 'application/json', '.woff2': 'font/woff2',
};

const IPHONE_UA = 'Mozilla/5.0 (iPhone; CPU iPhone OS 17_5 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.5 Mobile/15E148 Safari/604.1';
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

let failures = 0;
function ok(name, cond, extra = '') {
  console.log(`${cond ? 'PASS' : 'FAIL'}  ${name}${extra ? '  — ' + extra : ''}`);
  if (!cond) failures++;
}

async function setupRoutes(page, now) {
  const deviceMsgs = [];
  for (let i = 1; i <= 120; i++) {
    deviceMsgs.push({
      id: 1000 + i,
      senderId: i % 3 === 0 ? 'u-me' : 'u-peer',
      senderDeviceId: i % 3 === 0 ? 'd-self' : 'd-peer',
      kind: 'text',
      body: i === 118
        ? '设备节点 PC-20250724ETEA 已完成日志同步，请检查工作区状态与构建产物。'
        : `设备消息 #${i}：来自 PC-20250724ETEA 的状态同步与长列表文本。`,
      createdAt: now - (125 - i) * 60000,
      agentSent: i % 4 === 0,
    });
  }
  const friendMsgs = [
    { id: 201, senderId: 'u-alice', kind: 'text', body: '好友消息正文：确认选字回归正常', createdAt: now - 30000 },
  ];

  await page.route('**/*', (route) => {
    const url = new URL(route.request().url());
    const p = decodeURIComponent(url.pathname);
    if (p.startsWith('/api/')) return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
    const reqPath = p === '/' ? '/index.html' : p;
    const file = normalize(join(WEB, reqPath));
    if (!file.startsWith(normalize(WEB))) return route.fulfill({ status: 403, body: 'forbidden' });
    try {
      return route.fulfill({ status: 200, contentType: MIME[extname(file)] || 'application/octet-stream', body: readFileSync(file) });
    } catch {
      return route.fulfill({ status: 404, body: 'not found' });
    }
  });

  await page.route('**/api/neblink/status', (r) => r.fulfill({
    json: {
      loggedIn: true,
      device: { id: 'd-self', name: 'DESKTOP-SPE3UDA', platform: 'windows', userDescription: '', avatarUrl: '' },
      peers: [{ deviceId: 'd-peer', deviceName: 'PC-20250724ETEA', name: 'PC-20250724ETEA', platform: 'windows', online: true, lastSeenAt: now }],
    },
  }));
  await page.route('**/api/friends', (r) => r.fulfill({
    json: {
      friends: [{ userId: 'u-alice', username: 'alice_nb', display_name: 'Alice', avatar: '', remark: 'Alice', since: new Date().toISOString() }],
      incoming: [], outgoing: [],
    },
  }));
  await page.route('**/api/groups', (r) => r.fulfill({ json: { groups: [] } }));
  await page.route('**/api/groups/invites', (r) => r.fulfill({ json: { incoming: [], selfUserId: 'u-me' } }));
  await page.route('**/api/conversations', (r) => r.fulfill({
    json: [
      {
        conversationId: 'dev:d-peer',
        kind: 'device',
        deviceId: 'd-peer',
        device: { deviceId: 'd-peer', name: 'PC-20250724ETEA', platform: 'windows', online: true },
        lastMessage: deviceMsgs[deviceMsgs.length - 1],
        unreadCount: 0,
      },
      {
        conversationId: 'conv-alice',
        kind: 'friend',
        friend: { userId: 'u-alice', username: 'alice_nb', display_name: 'Alice', avatar: '', remark: 'Alice' },
        lastMessage: friendMsgs[0],
        unreadCount: 0,
      },
    ],
  }));
  await page.route('**/api/conversations/*/messages*', (r) => {
    const u = r.request().url();
    if (u.includes('conv-alice')) return r.fulfill({ json: friendMsgs });
    return r.fulfill({ json: deviceMsgs });
  });
  await page.route('**/api/conversations/*/receipts*', (r) => r.fulfill({ json: { receipts: [], lastSentMessageId: 0, lastReadMessageId: 0 } }));

  await page.routeWebSocket(/\/ws/, (ws) => {
    ws.onMessage(() => {});
    ws.send(JSON.stringify({ type: 'configData', config: '{"features":{"friends":true}}', configured: true, onboarding: 'done', models: [], defaults: {} }));
    ws.send(JSON.stringify({
      type: 'sessionList',
      sessions: [{ id: 's1', agentName: 'Nebula', title: 'BotSession', updatedAt: now }],
      activeId: 's1',
      folders: [],
    }));
  });
}

async function runMobileEngine(engineName, browserType, theme, captureShots = false) {
  const browser = await browserType.launch();
  const ctxOpts = {
    viewport: { width: 390, height: 844 },
    hasTouch: true,
    userAgent: IPHONE_UA,
    colorScheme: theme,
    deviceScaleFactor: 2,
  };
  if (engineName === 'chromium') ctxOpts.isMobile = true;
  const ctx = await browser.newContext(ctxOpts);
  await ctx.addInitScript(({ th }) => {
    localStorage.setItem('nebflow_token', 't');
    localStorage.setItem('neblink_token', 't');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('neblink_locale', 'zh-CN');
    localStorage.setItem('nebflow_theme', th);
    localStorage.setItem('theme', th);
    localStorage.removeItem('fm_api_mock');
  }, { th: theme });

  const page = await ctx.newPage();
  const now = Date.now();
  await setupRoutes(page, now);

  await page.goto('http://localhost:31337/index.html');
  await page.waitForSelector('.dock-key[data-page="messages"], [data-page="messages"]', { timeout: 15000 });
  await sleep(300);
  await page.locator('.dock-key[data-page="messages"], [data-page="messages"]').first().click();
  await page.waitForSelector('#fm-conversations .fm-conv-row[data-conversation-id="dev:d-peer"]', { timeout: 10000 });
  await page.locator('#fm-conversations .fm-conv-row[data-conversation-id="dev:d-peer"]').click();
  await page.waitForSelector('.fm-flow .fm-msg[data-message-id="1118"]', { timeout: 10000 });
  await sleep(400);

  if (captureShots) {
    await page.screenshot({ path: join(EVIDENCE_DIR, `mobile-normal-${theme}.png`) });
  }

  // 1. Normal state: mobile-layer active, nf-selecting inactive, glass active, non-body user-select: none
  const baseline = await page.evaluate(() => {
    const countBlur = () => Array.from(document.querySelectorAll('*')).filter((el) => {
      const cs = getComputedStyle(el);
      const bf = cs.backdropFilter || cs.webkitBackdropFilter || 'none';
      const r = el.getBoundingClientRect();
      return bf && bf !== 'none' && r.width > 0 && r.height > 0;
    }).length;
    const isNone = (sel) => {
      const el = document.querySelector(sel);
      if (!el) return true;
      const cs = getComputedStyle(el);
      return cs.userSelect === 'none' || cs.webkitUserSelect === 'none';
    };
    return {
      mobileLayer: document.body.classList.contains('mobile-layer'),
      nfSelecting: document.body.classList.contains('nf-selecting'),
      blurCount: countBlur(),
      pillNone: isNone('.fm-flow .fm-msg[data-message-id="1118"] .duration-badge'),
      timeNone: isNone('.fm-flow .fm-msg[data-message-id="1118"] .duration-badge-time'),
      actNone: isNone('.fm-flow .fm-msg[data-message-id="1118"] .fm-msg-act'),
      idNameNone: isNone('.mh-idhead-name'),
      idAvatarNone: isNone('.mh-idhead-avatar'),
    };
  });

  ok(`[${engineName}/${theme}] mobile-layer active`, baseline.mobileLayer);
  ok(`[${engineName}/${theme}] nf-selecting inactive in normal state`, !baseline.nfSelecting);
  ok(`[${engineName}/${theme}] normal glass active (blurCount=${baseline.blurCount})`, baseline.blurCount > 0);
  ok(`[${engineName}/${theme}] non-body user-select: none`, baseline.pillNone && baseline.timeNone && baseline.actNone && baseline.idNameNone && baseline.idAvatarNone);

  // 2. Touch long-press on bubble does NOT open custom menu; contextmenu not defaultPrevented
  const box = await page.locator('.fm-flow .fm-msg[data-message-id="1118"] .bubble').boundingBox();
  const cx = Math.round(box.x + box.width * 0.45);
  const cy = Math.round(box.y + box.height * 0.45);
  await page.evaluate(({ x, y }) => {
    const el = document.elementFromPoint(x, y);
    if (!el) return;
    let ev;
    try {
      const t = new Touch({ identifier: 1, target: el, clientX: x, clientY: y, pageX: x, pageY: y });
      ev = new TouchEvent('touchstart', { touches: [t], targetTouches: [t], changedTouches: [t], bubbles: true, cancelable: true });
    } catch {
      ev = new CustomEvent('touchstart', { bubbles: true, cancelable: true });
      Object.defineProperty(ev, 'touches', { value: [{ identifier: 1, target: el, clientX: x, clientY: y }] });
    }
    el.dispatchEvent(ev);
  }, { x: cx, y: cy });
  await sleep(680);
  const lpMenu = await page.evaluate(({ x, y }) => {
    const menuOpen = !!document.querySelector('.fm-context-menu');
    const el = document.elementFromPoint(x, y);
    const notCancelled = el ? el.dispatchEvent(new MouseEvent('contextmenu', { bubbles: true, cancelable: true, clientX: x, clientY: y })) : true;
    return { menuOpen, defaultPrevented: !notCancelled };
  }, { x: cx, y: cy });
  ok(`[${engineName}/${theme}] long-press yields to native selection (no custom menu)`, !lpMenu.menuOpen && !lpMenu.defaultPrevented);

  // 3. Select PC-20250724ETEA -> nf-selecting activates, blurCount drops to 0, idhead pointer-events: none, no longtask freeze
  const selDuring = await page.evaluate(async () => {
    const longtasks = [];
    if ('PerformanceObserver' in window) {
      try {
        new PerformanceObserver((l) => longtasks.push(...l.getEntries())).observe({ type: 'longtask', buffered: false });
      } catch {}
    }
    const bubble = document.querySelector('.fm-flow .fm-msg[data-message-id="1118"] .bubble');
    const walker = document.createTreeWalker(bubble, NodeFilter.SHOW_TEXT);
    let node = null;
    while (walker.nextNode()) {
      if (walker.currentNode.textContent.includes('PC-20250724ETEA')) { node = walker.currentNode; break; }
    }
    const sel = window.getSelection();
    sel.removeAllRanges();
    const r = document.createRange();
    const idx = node.textContent.indexOf('PC-20250724ETEA');
    r.setStart(node, idx);
    r.setEnd(node, idx + 'PC-20250724ETEA'.length);
    sel.addRange(r);
    await new Promise((res) => setTimeout(res, 60));

    const activeBlurEls = Array.from(document.querySelectorAll('*')).filter((el) => {
      const cs = getComputedStyle(el);
      const bf = cs.backdropFilter || cs.webkitBackdropFilter || 'none';
      const rc = el.getBoundingClientRect();
      return bf && bf !== 'none' && rc.width > 0 && rc.height > 0;
    }).map((el) => ({ tag: el.tagName, id: el.id, cls: el.className, bf: getComputedStyle(el).backdropFilter || getComputedStyle(el).webkitBackdropFilter }));
    const activeBlurDuring = activeBlurEls.length;
    const idAvatarPtr = getComputedStyle(document.querySelector('.mh-idhead-avatar')).pointerEvents;
    const idNamePtr = getComputedStyle(document.querySelector('.mh-idhead-name')).pointerEvents;
    return {
      selected: sel.toString(),
      hasSelecting: document.body.classList.contains('nf-selecting'),
      activeBlurDuring,
      activeBlurEls,
      idAvatarPtr,
      idNamePtr,
      maxLongtask: longtasks.reduce((m, e) => Math.max(m, e.duration), 0),
    };
  });

  if (captureShots) {
    await page.screenshot({ path: join(EVIDENCE_DIR, `mobile-selecting-${theme}.png`) });
  }

  ok(`[${engineName}/${theme}] selection activates nf-selecting`, selDuring.selected === 'PC-20250724ETEA' && selDuring.hasSelecting);
  ok(`[${engineName}/${theme}] backdrop-filter downgraded during selection (blurCount=${selDuring.activeBlurDuring})`, selDuring.activeBlurDuring === 0, JSON.stringify(selDuring.activeBlurEls));
  ok(`[${engineName}/${theme}] mh-idhead pointer-events: none during selection`, selDuring.idAvatarPtr === 'none' && selDuring.idNamePtr === 'none');
  ok(`[${engineName}/${theme}] no longtask freeze during selection (max=${selDuring.maxLongtask}ms)`, selDuring.maxLongtask < 200);

  // 4. Clear selection -> nf-selecting removed and glass restored
  await page.evaluate(() => { window.getSelection().removeAllRanges(); });
  await sleep(180);
  const afterClear = await page.evaluate(() => ({
    hasSelecting: document.body.classList.contains('nf-selecting'),
    blurRestored: Array.from(document.querySelectorAll('*')).filter((el) => {
      const cs = getComputedStyle(el);
      const bf = cs.backdropFilter || cs.webkitBackdropFilter || 'none';
      const rc = el.getBoundingClientRect();
      return bf && bf !== 'none' && rc.width > 0 && rc.height > 0;
    }).length,
  }));
  ok(`[${engineName}/${theme}] nf-selecting cleared & glass restored (blurCount=${afterClear.blurRestored})`, !afterClear.hasSelecting && afterClear.blurRestored > 0);

  await browser.close();
}

// Bot (#chat) + Friend conversation regression check
async function runBotAndFriendRegression() {
  const browser = await chromium.launch();
  const ctx = await browser.newContext({
    viewport: { width: 390, height: 844 },
    hasTouch: true,
    isMobile: true,
    userAgent: IPHONE_UA,
    colorScheme: 'light',
  });
  await ctx.addInitScript(() => {
    localStorage.setItem('nebflow_token', 't');
    localStorage.setItem('neblink_token', 't');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('neblink_locale', 'zh-CN');
    localStorage.setItem('nebflow_theme', 'light');
    localStorage.setItem('theme', 'light');
  });
  const page = await ctx.newPage();
  await setupRoutes(page, Date.now());
  await page.goto('http://localhost:31337/index.html');
  await page.waitForSelector('.dock-key[data-page="messages"], [data-page="messages"]', { timeout: 15000 });
  await sleep(300);

  // Bot (#chat) bubble selection regression
  const botSel = await page.evaluate(async () => {
    const chat = document.getElementById('chat');
    if (!chat) return { ok: false, reason: 'no #chat' };
    const row = document.createElement('div');
    row.className = 'msg ai';
    const bub = document.createElement('div');
    bub.className = 'bubble';
    bub.textContent = 'Bot会话测试文本：选择与清除不回归';
    row.appendChild(bub);
    chat.appendChild(row);
    const sel = window.getSelection();
    sel.removeAllRanges();
    const r = document.createRange();
    r.selectNodeContents(bub.firstChild);
    sel.addRange(r);
    await new Promise((res) => setTimeout(res, 60));
    const active = document.body.classList.contains('nf-selecting');
    const txt = sel.toString();
    sel.removeAllRanges();
    await new Promise((res) => setTimeout(res, 160));
    const cleared = !document.body.classList.contains('nf-selecting');
    row.remove();
    return { ok: txt.includes('Bot会话测试文本') && active && cleared };
  });
  ok('[mobile/bot] #chat text selection toggles nf-selecting and restores cleanly', botSel.ok);

  // Friend conversation regression
  await page.locator('.dock-key[data-page="messages"], [data-page="messages"]').first().click();
  await page.waitForSelector('#fm-conversations .fm-conv-row[data-conversation-id="conv-alice"]', { timeout: 10000 });
  await page.locator('#fm-conversations .fm-conv-row[data-conversation-id="conv-alice"]').click();
  await page.waitForSelector('.fm-flow .fm-msg[data-message-id="201"]', { timeout: 10000 });
  const friendSel = await page.evaluate(async () => {
    const b = document.querySelector('.fm-flow .fm-msg[data-message-id="201"] .bubble');
    const w = document.createTreeWalker(b, NodeFilter.SHOW_TEXT);
    const n = w.nextNode() ? w.currentNode : null;
    const sel = window.getSelection();
    sel.removeAllRanges();
    const r = document.createRange();
    r.selectNodeContents(n);
    sel.addRange(r);
    await new Promise((res) => setTimeout(res, 60));
    const active = document.body.classList.contains('nf-selecting');
    const txt = sel.toString();
    sel.removeAllRanges();
    await new Promise((res) => setTimeout(res, 160));
    return { ok: txt.includes('好友消息正文') && active && !document.body.classList.contains('nf-selecting') };
  });
  ok('[mobile/friend] conv-alice text selection works & restores cleanly', friendSel.ok);
  await browser.close();
}

// Desktop right-click regression check (must still open .fm-context-menu)
async function runDesktopRightClickCheck() {
  const browser = await chromium.launch();
  const ctx = await browser.newContext({ viewport: { width: 1280, height: 800 }, colorScheme: 'light' });
  await ctx.addInitScript(() => {
    localStorage.setItem('nebflow_token', 't');
    localStorage.setItem('neblink_token', 't');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('neblink_locale', 'zh-CN');
    localStorage.setItem('nebflow_theme', 'light');
    localStorage.setItem('theme', 'light');
  });
  const page = await ctx.newPage();
  await setupRoutes(page, Date.now());
  await page.goto('http://localhost:31337/index.html');
  await page.waitForSelector('#messages-btn', { timeout: 15000 });
  await page.click('#messages-btn');
  await page.waitForSelector('#fm-conversations .fm-conv-row[data-conversation-id="dev:d-peer"]', { timeout: 10000 });
  await page.locator('#fm-conversations .fm-conv-row[data-conversation-id="dev:d-peer"]').click();
  await page.waitForSelector('.fm-flow .fm-msg[data-message-id="1118"]', { timeout: 10000 });
  await page.locator('.fm-flow .fm-msg[data-message-id="1118"] .bubble').click({ button: 'right' });
  await sleep(100);
  const desktopMenu = await page.evaluate(() => !!document.querySelector('.fm-context-menu'));
  ok('[desktop/chromium] right-click contextmenu still opens .fm-context-menu', desktopMenu);
  await browser.close();
}

await runMobileEngine('webkit', webkit, 'dark', true);
await runMobileEngine('webkit', webkit, 'light', true);
await runMobileEngine('chromium', chromium, 'dark', false);
await runBotAndFriendRegression();
await runDesktopRightClickCheck();

if (failures > 0) {
  console.error(`FAILED: ${failures} assertion(s)`);
  process.exit(1);
}
console.log('ALL PASSED');
