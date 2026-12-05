// unread-jump.spec.mjs — 「一键跳到未读消息」验收（unreadjump 批，作者 2026-12-05 17:18
// 逐字：「我还想做一个功能就是像飞书那样的 一键跳转到未读消息的 这个对主会话 bot
// 消息联系人等各种对话窗口都生效」）。
//
// 判据面（先红后绿：本文件在改前树上必然红 —— 改前树上根本没有这颗入口，
// `与现役无异` 的形态见批报告的「验红读数」段）：
//   J1 三会话各 1 条未读 ⇒ 消息列表顶部出现**唯一一颗**「3 条未读」入口
//      （计数 = 会话行 unreadCount 之和，与侧栏角标同一读数源）。
//   J2 点它 ⇒ 进「未读最多的会话」并**落到最早那条未读**（定位命中 + 到达高亮），
//      且胶囊读数仍是 1（跳 ≠ 全读：点击不把整会话标已读）。
//   J3 单一入口：会话窗开着时列表顶部那颗**不出现**（不在同一面并列两颗）。
//   J4 群/频道面逐条验：① 群窗入场即有「1 条未读」② 离底后再到 2 条 ⇒ 「3 条未读」
//      ③ 点击 ⇒ 定位到最早未读、计数仍 3（不清零）④ 往下滚过一条 ⇒ 计数 2
//      （按现役「滚过即已读」递减，不是清零）⑤ 用户自己回到底部 ⇒ 计数 0 + 胶囊收起。
//   J5 联系人私聊面（好友单聊）同一枚胶囊在场且计数正确（与 J4 同一口径）。
//   J6 桌面键盘：Mod+Shift+U 触发同一定位（沿用仓内 keymap 注册表，不自造键位约定）。
//   J7 手机 390×844：列表入口可点（elementFromPoint 命中自身）且不与底部悬浮 chrome
//      重叠；会话窗内的胶囊可点、不被输入条遮住。
//   J8 零 pageerror / console error。
//
// 夹具（与会话真值同形，禁手写界面数值）：fm_api_mock 种 2 个单聊 + 1 个群会话，
// 各带 1 条未读；每个会话 12 条消息（正文撑高 ⇒ 可滚、未读行不在首屏视野内的边缘）。
// 自包含：静态文件全走 route 拦截，无后端、无静态服务器端口占用（不碰宿主 :6138）。
//
// Run: node tests/unread-jump.spec.mjs

import { chromium } from 'playwright-core';
import { readFileSync, mkdirSync } from 'node:fs';
import { join, dirname, extname, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';
import { execFileSync } from 'node:child_process';

const HERE = dirname(fileURLToPath(import.meta.url));
const ROOT = join(HERE, '..');
const WEB = join(ROOT, 'src', 'main', 'resources', 'web');
// 交付件落点必须**在 checkout 之外**（引擎的 artifacts 规则：linked worktree 的证据
// 走主 checkout 的 `.stand/tmp/<wt>/{delivery,evidence}/`，七天 TTL）。主 checkout 路径
// 由 git 自己回答（`--git-common-dir` 指向主仓 .git），不写死盘符。
function primaryCheckout() {
  try {
    const common = execFileSync('git', ['rev-parse', '--path-format=absolute', '--git-common-dir'], {
      cwd: ROOT, encoding: 'utf8',
    }).trim();
    return dirname(common);
  } catch {
    return ROOT;
  }
}
const SHOTS = process.env.UNREAD_JUMP_SHOTS
  || join(primaryCheckout(), '.stand', 'tmp', 'unread-jump', 'delivery', 'shots');

const MIME = {
  '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css',
  '.svg': 'image/svg+xml', '.png': 'image/png', '.ico': 'image/x-icon',
  '.json': 'application/json', '.woff2': 'font/woff2', '.woff': 'font/woff',
  '.ttf': 'font/ttf',
};

const SID = 'unread-jump-session';

let failures = 0;
function ok(name, cond, extra = '') {
  console.log(`${cond ? 'PASS' : 'FAIL'}  ${name}${extra ? '  — ' + extra : ''}`);
  if (!cond) failures++;
}

/** 每个会话 12 条：第 1..11 条交替（本机/对方），**末条恒对方**（= 那 1 条未读）；
 *  正文长度撑到单条约 3 行 ⇒ 12 行远超一屏，未读行在开窗首屏之外。 */
function threadLines(peerId, baseId, n = 12) {
  const now = Date.now();
  const out = [];
  for (let i = 0; i < n; i += 1) {
    const last = i === n - 1;
    const mine = !last && i % 2 === 1;
    out.push({
      id: baseId + i,
      senderId: mine ? 'me' : peerId,
      kind: 'text',
      body: `第 ${i + 1} 条消息：这里是一段足够长的正文，用来把单条气泡撑到三行左右，`
        + `这样十二条消息一定会超出手机与桌面两种视口，未读那一条必然不在开窗首屏里。`,
      createdAt: now - (n - i) * 60e3,
    });
  }
  return out;
}

function seed() {
  const now = Date.now();
  const mk = (id, userId, name, baseId) => ({
    conversationId: id,
    friend: { userId, neblinkId: userId + '@example.com', name, avatarUrl: '' },
    lastMessage: { id: baseId + 11, senderId: userId, kind: 'text', body: '未读的那一条', createdAt: now - 60e3 },
    unreadCount: 1,
  });
  return {
    self: { userId: 'me', neblinkId: 'me@example.com', name: 'Me', avatarUrl: '' },
    users: [],
    friends: [
      { userId: 'u-a', neblinkId: 'anzhi@example.com', name: '安之则', avatarUrl: '', since: now - 86400e3 },
      { userId: 'u-b', neblinkId: 'bai@example.com', name: '白露', avatarUrl: '', since: now - 86400e3 },
    ],
    incoming: [],
    outgoing: [],
    conversations: [
      mk('c-a', 'u-a', '安之则', 101),
      mk('c-b', 'u-b', '白露', 201),
    ],
    messages: {
      'c-a': threadLines('u-a', 101),
      'c-b': threadLines('u-b', 201),
      'g-1': threadLines('u-b', 301),
    },
    groups: [{
      groupId: 'g-1', title: '项目群', role: 'owner', memberCount: 3,
      lastMessageId: 312, createdAt: 0, unreadCount: 1, selfUserId: 'me',
    }],
    groupInvites: [],
    groupMembers: {
      'g-1': [
        { userId: 'me', username: 'me', display_name: 'Me', avatar: null, role: 'owner', joinedAt: 0 },
        { userId: 'u-a', username: 'a', display_name: '安之则', avatar: null, role: 'member', joinedAt: 0 },
        { userId: 'u-b', username: 'b', display_name: '白露', avatar: null, role: 'member', joinedAt: 0 },
      ],
    },
  };
}

/** 主会话（含 bot 消息）夹具：与主窗历史同形的行（`{type,text,timestamp}`）。 */
function mainHistory() {
  const now = Date.now();
  const rows = [];
  for (let i = 1; i <= 30; i += 1) {
    rows.push({
      type: i % 2 ? 'user' : 'assistant',
      text: `主会话第 ${i} 条：` + '这一段足够长，用来把主会话撑出一屏以上，好让「离开贴底」可测。'.repeat(3),
      timestamp: now - (30 - i) * 60e3,
    });
  }
  return rows;
}

async function boot(page, { width = 1280, height = 860, activatePanel = true, withMainHistory = false } = {}) {
  await page.setViewportSize({ width, height });
  await page.addInitScript(({ seedJson }) => {
    localStorage.setItem('nebflow_token', 'e2e-token');
    localStorage.setItem('neblink_token', 'e2e-token');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('neblink_locale', 'zh-CN');
    localStorage.setItem('fm_api_mock', '1');
    localStorage.setItem('fm_api_mock_seed', seedJson);
    localStorage.setItem('fm_api_mock_delay', '0');
    Object.defineProperty(navigator.serviceWorker, 'register', { value: () => Promise.resolve(), configurable: true });
  }, { seedJson: JSON.stringify(seed()) });

  await page.route('**/*', (route) => {
    const url = new URL(route.request().url());
    let p = decodeURIComponent(url.pathname);
    if (p === '/') p = '/index.html';
    if (p === '/agents/Nebula/agent.json') return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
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
          body: JSON.stringify({
            loggedIn: true,
            device: { id: 'd1', name: '本机', platform: 'macos', userDescription: '', avatarUrl: '', email: 'me@example.com', displayName: '测试用户' },
            peers: [],
          }),
        });
      }
      return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
    }
    const file = normalize(join(WEB, p));
    if (!file.startsWith(WEB)) return route.fulfill({ status: 403, body: 'forbidden' });
    try {
      return route.fulfill({ status: 200, contentType: MIME[extname(file)] || 'application/octet-stream', body: readFileSync(file) });
    } catch {
      return route.fulfill({ status: 404, body: 'not found' });
    }
  });

  let sock = null;
  await page.routeWebSocket(/\/ws/, (ws) => {
    sock = ws;
    const sendConfig = () => ws.send(JSON.stringify({
      type: 'configData', config: '{"features":{"friends":true}}', configured: true, onboarding: 'done', models: [], defaults: {},
    }));
    const sendSessions = () => ws.send(JSON.stringify({
      type: 'sessionList', sessions: [{ id: SID, name: 'root', agentName: 'Nebula' }], folders: [], activeId: SID,
    }));
    sendConfig();
    sendSessions();
    ws.onMessage((raw) => {
      let msg; try { msg = JSON.parse(raw); } catch { return; }
      if (msg.type === 'getConfig') sendConfig();
      else if (msg.type === 'getSessions' || msg.type === 'listSessions') sendSessions();
      else if (msg.type === 'getHistory') {
        ws.send(JSON.stringify({
          type: 'historyPage', sessionId: msg.sessionId,
          messages: withMainHistory ? mainHistory() : [], hasMore: false, offset: 0,
        }));
      }
    });
  });

  await page.goto('http://localhost:1/');
  await page.waitForSelector('#messages-btn', { state: 'attached', timeout: 15000 });
  // 桌面：图标栏常显 ⇒ 直接开面板。手机层：图标栏在页里不可见，面板由底部 dock 键
  // 收编成页面（调用方自己点 dock 键，判据同样落在真 DOM 上）。
  if (activatePanel) {
    await page.click('#messages-btn');
    await page.waitForSelector('#fm-conversations .fm-conv-row', { state: 'visible', timeout: 15000 });
  }
  return { push: (frame) => sock.send(JSON.stringify(frame)) };
}

/** 列表入口读数（判据面 = 文案 / 位置 / 命中 / 唯一性）。 */
function listEntry(page) {
  return page.evaluate(() => {
    const all = [...document.querySelectorAll('[data-nf-unread-jump="list"]')];
    const el = all[0];
    if (!el) return { count: 0 };
    const r = el.getBoundingClientRect();
    const hit = document.elementFromPoint(r.left + r.width / 2, r.top + r.height / 2);
    return {
      count: all.length,
      text: el.textContent.trim(),
      aria: el.getAttribute('aria-label'),
      rect: { x: Math.round(r.x), y: Math.round(r.y), w: Math.round(r.width), h: Math.round(r.height) },
      inViewport: r.top >= 0 && r.left >= 0 && r.right <= window.innerWidth && r.bottom <= window.innerHeight,
      hitSelf: !!hit && (hit === el || el.contains(hit)),
      // 形态判据：列表首行（随 `#fm-conversations` 双端同现的既有形态），且
      // **零定位声明**（浮层棘轮 check-floating-discovery 的面）——不是浮层。
      inScroller: !!el.closest('#fm-conversations'),
      isFirstChild: el.parentElement ? el.parentElement.firstElementChild === el : false,
      position: getComputedStyle(el).position,
    };
  });
}

/** 会话窗胶囊读数。 */
function convPill(page) {
  return page.evaluate(() => {
    const el = document.querySelector('.fm-modal > .scroll-new-pill[data-nf-unread-jump="conv"]');
    if (!el) return { missing: true };
    const r = el.getBoundingClientRect();
    const hit = document.elementFromPoint(r.left + r.width / 2, r.top + r.height / 2);
    return {
      hidden: el.classList.contains('hidden'),
      text: el.textContent.trim(),
      unread: el.dataset.unread,
      rect: { x: Math.round(r.x), y: Math.round(r.y), w: Math.round(r.width), h: Math.round(r.height) },
      inViewport: r.top >= 0 && r.left >= 0 && r.right <= window.innerWidth && r.bottom <= window.innerHeight,
      hitSelf: !!hit && (hit === el || el.contains(hit)),
    };
  });
}

/** 定位命中读数：目标行是否在滚区视野内 + 是否拿到了到达高亮。 */
function jumpHit(page, msgId) {
  return page.evaluate((id) => {
    const flow = document.querySelector('.fm-modal .fm-flow');
    const row = document.querySelector(`.fm-msg[data-message-id="${id}"]`);
    if (!flow || !row) return { missing: true, rowFound: !!row, flowFound: !!flow };
    const fr = flow.getBoundingClientRect();
    const rr = row.getBoundingClientRect();
    const visible = rr.bottom > fr.top && rr.top < fr.bottom;
    return {
      rowFound: true,
      visible,
      arrive: row.getAttribute('data-nf-arrive'),
      arriveClass: row.classList.contains('nf-unread-arrive'),
      rowTop: Math.round(rr.top - fr.top),
      flowH: Math.round(fr.height),
      scrollTop: Math.round(flow.scrollTop),
      distBottom: Math.round(flow.scrollHeight - flow.scrollTop - flow.clientHeight),
    };
  }, String(msgId));
}

/** 用户动作：先发真实手势（wheel 解除进场落底窗），再把滚动位改到位。 */
async function userScroll(page, dy) {
  await page.evaluate((delta) => {
    const flow = document.querySelector('.fm-modal .fm-flow');
    if (!flow) return;
    flow.dispatchEvent(new WheelEvent('wheel', { deltaY: delta, bubbles: true }));
    flow.scrollTop = Math.max(0, Math.min(flow.scrollHeight - flow.clientHeight, flow.scrollTop + delta));
    flow.dispatchEvent(new Event('scroll'));
  }, dy);
  await page.waitForTimeout(220);
}

/** 用户动作：往下滚刚好「越过」某一行（该行底缘越过可视顶缘）但仍不贴底 ——
 *  读数由几何算出，不写死像素（行高随字体/视口变化）。 */
async function scrollPastRow(page, msgId) {
  const moved = await page.evaluate((id) => {
    const flow = document.querySelector('.fm-modal .fm-flow');
    const row = document.querySelector(`.fm-msg[data-message-id="${id}"]`);
    if (!flow || !row) return null;
    const need = Math.ceil(row.getBoundingClientRect().bottom - flow.getBoundingClientRect().top) + 12;
    const room = Math.round(flow.scrollHeight - flow.clientHeight - flow.scrollTop);
    const dy = Math.max(0, Math.min(need, room - 80));   // 留 80px 不贴底
    flow.dispatchEvent(new WheelEvent('wheel', { deltaY: dy, bubbles: true }));
    flow.scrollTop += dy;
    flow.dispatchEvent(new Event('scroll'));
    return { dy, need, room };
  }, String(msgId));
  await page.waitForTimeout(240);
  return moved;
}

const browser = await chromium.launch();
const errors = [];
mkdirSync(SHOTS, { recursive: true });

async function newPage(opts) {
  const ctx = await browser.newContext({ viewport: { width: opts.width, height: opts.height }, colorScheme: 'light', hasTouch: !!opts.touch });
  const page = await ctx.newPage();
  page.on('pageerror', (e) => errors.push(`pageerror: ${e.message}`));
  page.on('console', (m) => { if (m.type() === 'error') errors.push(`console: ${m.text()}`); });
  return { ctx, page };
}

try {
  // ══ 桌面档 ═══════════════════════════════════════════════════════
  {
    const { ctx, page } = await newPage({ width: 1280, height: 860 });
    const { push } = await boot(page);

    // ── J1 三会话各 1 条未读 ⇒ 唯一一颗「3 条未读」入口 ─────────────
    const rowBadges = await page.$$eval('#fm-conversations .fm-conv-row .fm-row-badge', els => els.map(e => e.textContent));
    const j1 = await listEntry(page);
    ok('J1 三会话各 1 条未读 ⇒ 列表顶部出现「3 条未读」入口',
      j1.count === 1 && j1.text.includes('3'), JSON.stringify({ entry: j1, rowBadges }));
    ok('J1b 入口计数与会话行徽标同源（3 行各 1）',
      rowBadges.length === 3 && rowBadges.every(x => x === '1'), JSON.stringify(rowBadges));
    ok('J1c 入口形态 = 列表首行（双端同现的既有形态）+ 零定位声明 + 视口内 + 命中自身',
      j1.inScroller === true && j1.isFirstChild === true && j1.position === 'static'
      && j1.inViewport === true && j1.hitSelf === true,
      JSON.stringify(j1));
    // 形态代价的机械记录（不是缺陷，是同形态的必然）：入口在列表滚区内 —— 列表可滚时
    // 随列表滚走、滚回顶部即回位；列表不满一屏时它恒在位（夹具只有 3 行，属后者）。
    const scrolled = await page.evaluate(() => {
      const list = document.getElementById('fm-conversations');
      const scrollable = list.scrollHeight > list.clientHeight + 1;
      list.scrollTop = list.scrollHeight;
      const el = document.querySelector('[data-nf-unread-jump="list"]');
      const r = el.getBoundingClientRect();
      const away = r.bottom <= list.getBoundingClientRect().top + 1;
      list.scrollTop = 0;
      const r2 = el.getBoundingClientRect();
      return { scrollable, away, back: r2.top >= list.getBoundingClientRect().top - 1 };
    });
    ok('J1d 入口在列表滚区内：可滚则随列表滚走、滚回顶部即回位（不可滚则恒在位）',
      scrolled.back === true && (scrolled.scrollable ? scrolled.away === true : true),
      JSON.stringify(scrolled));
    await page.screenshot({ path: join(SHOTS, 'j1-list-unread-1280.png') });

    // ── J2 点击 ⇒ 进未读最多会话 + 落到最早那条未读 + 计数不清零 ──────
    await page.click('[data-nf-unread-jump="list"]');
    await page.waitForSelector('.fm-modal .fm-flow .fm-msg', { timeout: 15000 });
    await page.waitForTimeout(900); // 平滑滚动落地
    const openConv = await page.evaluate(() => document.querySelector('.fm-modal')?.getAttribute('aria-label'));
    const hit = await jumpHit(page, 112);   // c-a 的末条（唯一那条未读）
    ok('J2 点击后进入未读最多的会话（c-a 安之则）', openConv === '安之则', String(openConv));
    ok('J2b 落到最早那条未读且定位命中（行在视野内）',
      hit.rowFound === true && hit.visible === true, JSON.stringify(hit));
    ok('J2c 到达高亮在场（data-nf-arrive=1 + 类）',
      hit.arrive === '1' && hit.arriveClass === true, JSON.stringify({ arrive: hit.arrive, cls: hit.arriveClass }));
    const p2 = await convPill(page);
    ok('J2d 跳 ≠ 全读：胶囊仍报 1 条未读（点击不清零）',
      p2.hidden === false && p2.unread === '1' && p2.text.includes('1'), JSON.stringify(p2));
    await page.screenshot({ path: join(SHOTS, 'j2-jumped-first-unread-1280.png') });

    // ── J3 单一入口：窗开着时列表那颗不出现 ─────────────────────────
    const j3 = await listEntry(page);
    ok('J3 会话窗开着 ⇒ 列表顶部入口不出现（单一一颗）', j3.count === 0, JSON.stringify(j3));

    // ── J5 联系人私聊面（好友单聊）：同一枚胶囊、同一口径 ────────────
    await page.keyboard.press('Escape');
    await page.waitForTimeout(400);
    await page.click('#fm-conversations .fm-conv-row[data-conversation-id="c-b"]');
    await page.waitForSelector('.fm-modal .fm-flow .fm-msg', { timeout: 15000 });
    await page.waitForTimeout(900);
    const p5 = await convPill(page);
    ok('J5 好友单聊窗：入场即有「1 条未读」胶囊（现场役未读基线）',
      p5.missing !== true && p5.hidden === false && p5.unread === '1', JSON.stringify(p5));
    await page.click('.fm-modal > .scroll-new-pill[data-nf-unread-jump="conv"]');
    await page.waitForTimeout(900);
    const hit5 = await jumpHit(page, 212);
    ok('J5b 好友面点击 ⇒ 定位到最早未读 + 到达高亮 + 计数不变',
      hit5.visible === true && hit5.arrive === '1' && (await convPill(page)).unread === '1',
      JSON.stringify({ hit: hit5, pill: await convPill(page) }));

    // ── J4 群/频道面：计数递减（非清零）+ 回底收敛 ──────────────────
    await page.keyboard.press('Escape');
    await page.waitForTimeout(400);
    await page.click('#fm-conversations .fm-conv-row[data-conversation-id="g-1"]');
    await page.waitForSelector('.fm-modal .fm-flow .fm-msg', { timeout: 15000 });
    await page.waitForTimeout(900);
    const p4a = await convPill(page);
    ok('J4a 群面入场：胶囊在场且计数 = 1（服务端未读基线）',
      p4a.missing !== true && p4a.hidden === false && p4a.unread === '1', JSON.stringify(p4a));

    // 离底（用户动作）后再到 2 条 ⇒ 游标 1 + 2 = 3。
    // 🔴 这两条正文必须**长**：最早那条未读（基线）下方要有 ≥ ~0.75 屏的内容，
    // 否则定位只能钳到真底部（那时「最早未读」就是最上面能看到的一条，测不出
    // 「跳到最后 vs 跳到最早」的差别，也测不出「滚过一条就递减」）。
    await userScroll(page, -500);
    const longBody = (tag) => `${tag}：` + '这一条正文特意写得很长，用来把气泡撑到接近半屏。'.repeat(20);
    push({ type: 'friend_event', event: 'message_new', conversationId: 'g-1', messageId: '901', senderId: 'u-b', kind: 'text', body: longBody('群里新到的一条（一）'), createdAt: new Date().toISOString() });
    push({ type: 'friend_event', event: 'message_new', conversationId: 'g-1', messageId: '902', senderId: 'u-b', kind: 'text', body: longBody('群里新到的一条（二）'), createdAt: new Date().toISOString() });
    await page.waitForTimeout(700);
    const p4b = await convPill(page);
    ok('J4b 离底后到达 2 条 ⇒ 计数 = 3（基线 1 + 到达 2，同一套口径）',
      p4b.hidden === false && p4b.unread === '3', JSON.stringify(p4b));

    // 点击 ⇒ 定位最早未读（基线那条 id 312），计数仍 3（跳 ≠ 全读）
    await page.click('.fm-modal > .scroll-new-pill[data-nf-unread-jump="conv"]');
    await page.waitForTimeout(900);
    const hit4 = await jumpHit(page, 312);
    const p4c = await convPill(page);
    ok('J4c 群面点击 ⇒ 定位到**最早**那条未读（不是最后一条）+ 到达高亮',
      hit4.visible === true && hit4.arrive === '1', JSON.stringify(hit4));
    ok('J4c2 落点 = 视野上方 1/4 处（按对齐比落位，不是「跳到最后」）',
      (hit4.rowTop || 0) >= Math.round((hit4.flowH || 0) * 0.15)
      && (hit4.rowTop || 0) <= Math.round((hit4.flowH || 0) * 0.45),
      JSON.stringify({ distBottom: hit4.distBottom, rowTop: hit4.rowTop, flowH: hit4.flowH }));
    ok('J4d 点击不清零：计数仍 3', p4c.hidden === false && p4c.unread === '3', JSON.stringify(p4c));
    await page.screenshot({ path: join(SHOTS, 'j4-group-jumped-1280.png') });

    // 往下滚过一条 ⇒ 递减到 2（现役「滚过即已读」），不是清零
    const moved = await scrollPastRow(page, 312);
    const p4e = await convPill(page);
    ok('J4e 往下滚过一条 ⇒ 计数 3 → 2（递减，非清零）',
      p4e.hidden === false && p4e.unread === '2', JSON.stringify({ pill: p4e, moved }));

    // 用户自己回到底部 ⇒ 未读集清空 + 胶囊收起（现役「贴底即全见」）
    await userScroll(page, 4000);
    await page.waitForTimeout(300);
    const p4f = await convPill(page);
    ok('J4f 用户自己回到底部 ⇒ 计数归零 + 胶囊收起（现役规则未被改写）',
      p4f.hidden === true, JSON.stringify(p4f));

    // ── J6 快捷键（沿用仓内 keymap 注册表：Mod+Shift+U）──────────────
    // 先把窗关掉、再推一条新未读（各会话的未读在 J2/J5/J4 里都已按现役规则清掉），
    // 于是「列表入口 + 未读最多会话」的落点可复现，窗内也有可定位的目标。
    await page.keyboard.press('Escape');
    await page.waitForTimeout(400);
    push({ type: 'friend_event', event: 'message_new', conversationId: 'c-b', messageId: '903', senderId: 'u-b', kind: 'text', body: '快捷键用例：一条新的未读', createdAt: new Date().toISOString() });
    await page.waitForTimeout(500);
    await page.click('[data-nf-unread-jump="list"]');
    await page.waitForSelector('.fm-modal .fm-flow .fm-msg', { timeout: 15000 });
    await page.waitForTimeout(900);
    await userScroll(page, -600);                   // 用户先往上翻，制造可测的位差
    const beforeShortcut = await page.evaluate(() => Math.round(document.querySelector('.fm-modal .fm-flow').scrollTop));
    await page.keyboard.press('Control+Shift+U');
    await page.waitForTimeout(900);
    const afterShortcut = await page.evaluate(() => Math.round(document.querySelector('.fm-modal .fm-flow').scrollTop));
    const shortcutHit = await page.evaluate(() => {
      const row = document.querySelector('.fm-msg[data-nf-arrive="1"]');
      if (!row) return { none: true };
      const flowEl = document.querySelector('.fm-modal .fm-flow');
      const flow = flowEl.getBoundingClientRect();
      const rr = row.getBoundingClientRect();
      // 「最早那条未读」= 已加载未读块的最上面一条；本用例里该会话只有一条未读
      // （最近一条入向），因此判据 = 它正是最后一条 `.fm-msg.in`。
      const inbound = [...document.querySelectorAll('.fm-modal .fm-flow .fm-msg.in')];
      const lastInbound = inbound[inbound.length - 1];
      return {
        id: row.getAttribute('data-message-id'),
        visible: rr.bottom > flow.top && rr.top < flow.bottom,
        earliest: lastInbound === row,
        inboundCount: inbound.length,
      };
    });
    ok('J6 Mod+Shift+U ⇒ 跳到最早未读（行拿到到达高亮且回到视野内）',
      shortcutHit.none !== true && shortcutHit.visible === true
      && shortcutHit.earliest === true    // 落点 = 已加载未读块的最上面那条
      && afterShortcut !== beforeShortcut,
      JSON.stringify({ beforeShortcut, afterShortcut, shortcutHit }));

    ok('J8 桌面档零 pageerror / console error', errors.length === 0, JSON.stringify(errors.slice(0, 5)));
    await ctx.close();
  }

  // ══ 主会话（含 bot 消息）档：J9 ═══════════════════════════════════
  // 作者令的两处在场：主会话与 bot 消息。这里的未读口径**不是**服务端计数，而是
  // 「离开贴底后到达的真实行」（utils.js rec.unreadRows 那一份，现役口径原样）。
  {
    const { ctx, page } = await newPage({ width: 1280, height: 860 });
    await boot(page, { width: 1280, height: 860, activatePanel: false, withMainHistory: true });
    await page.waitForSelector('#chat .row', { timeout: 15000 });
    await page.waitForTimeout(600);

    // 离开贴底（用户动作）
    await page.evaluate(() => {
      const chat = document.querySelector('#chat');
      chat.dispatchEvent(new WheelEvent('wheel', { deltaY: -420, bubbles: true }));
      chat.scrollTop = Math.max(0, chat.scrollHeight - chat.clientHeight - 1200);
      chat.dispatchEvent(new Event('scroll'));
    });
    await page.waitForTimeout(320);

    // 三条「bot/助手」行在离底期间到达（真实到达腿 = MutationObserver 计数）
    const appended = await page.evaluate(() => {
      const chat = document.querySelector('#chat');
      const marks = [];
      for (let i = 1; i <= 3; i += 1) {
        const row = document.createElement('div');
        row.className = 'row ai';
        row.textContent = `离底期间到达的助手消息 ${i}：` + '这一条也写长一点，好让三条到达行一屏放不下。'.repeat(14);
        chat.appendChild(row);
        marks.push(`离底期间到达的助手消息 ${i}`);
      }
      return marks;
    });
    await page.waitForTimeout(400);
    const p9 = await page.evaluate(() => {
      const el = document.querySelector('#main > .scroll-new-pill[data-nf-unread-jump="main"]');
      if (!el) return { missing: true };
      return { hidden: el.classList.contains('hidden'), text: el.textContent.trim(), unread: el.dataset.unread };
    });
    ok('J9a 主会话：离底后到达 3 条助手消息 ⇒ 同一枚胶囊报「3 条未读」',
      p9.missing !== true && p9.hidden === false && p9.unread === '3' && p9.text.includes('3'),
      JSON.stringify({ pill: p9, appended }));

    // 点击 ⇒ 落到**最早**那条到达行（不是最后一条），且计数不清零
    await page.click('#main > .scroll-new-pill[data-nf-unread-jump="main"]');
    await page.waitForTimeout(900);
    const j9 = await page.evaluate((marks) => {
      const chat = document.querySelector('#chat');
      const cbox = chat.getBoundingClientRect();
      const rows = [...chat.querySelectorAll('.row.ai')].filter(r => marks.some(mk => (r.textContent || '').startsWith(mk)));
      const hit = document.querySelector('#chat .row[data-nf-arrive="1"]');
      const visible = (r) => { const b = r.getBoundingClientRect(); return b.bottom > cbox.top && b.top < cbox.bottom; };
      const pill = document.querySelector('#main > .scroll-new-pill[data-nf-unread-jump="main"]');
      return {
        rowCount: rows.length,
        hitText: hit ? (hit.textContent || '').slice(0, 18) : null,
        firstIsHit: !!hit && rows[0] === hit,
        lastVisible: rows.length ? visible(rows[rows.length - 1]) : null,
        hitVisible: !!hit && visible(hit),
        hitTop: hit ? Math.round(hit.getBoundingClientRect().top - cbox.top) : null,
        flowH: Math.round(cbox.height),
        distBottom: Math.round(chat.scrollHeight - chat.scrollTop - chat.clientHeight),
        pillUnread: pill ? pill.dataset.unread : null,
        pillHidden: pill ? pill.classList.contains('hidden') : null,
      };
    }, appended);
    ok('J9b 主会话点击 ⇒ 落到最早那条未读（不是最后一条）+ 到达高亮',
      j9.firstIsHit === true && j9.hitVisible === true
      && (j9.distBottom || 0) > 100      // 落点不是真底部 ⇒ 跳的是最早那条，不是最后一条
      && (j9.hitTop || 0) >= Math.round((j9.flowH || 0) * 0.1)
      && (j9.hitTop || 0) <= Math.round((j9.flowH || 0) * 0.5),
      JSON.stringify(j9));
    ok('J9c 主会话：跳 ≠ 全读（计数仍 3，未清零）',
      j9.pillHidden === false && j9.pillUnread === '3', JSON.stringify(j9));

    // 用户自己回到底部 ⇒ 现役「贴底即全见」照旧生效
    await page.evaluate(() => {
      const chat = document.querySelector('#chat');
      chat.dispatchEvent(new WheelEvent('wheel', { deltaY: 9999, bubbles: true }));
      chat.scrollTop = chat.scrollHeight;
      chat.dispatchEvent(new Event('scroll'));
    });
    await page.waitForTimeout(400);
    const j9d = await page.evaluate(() => {
      const pill = document.querySelector('#main > .scroll-new-pill[data-nf-unread-jump="main"]');
      return { hidden: pill ? pill.classList.contains('hidden') : true };
    });
    ok('J9d 主会话：用户回到底部 ⇒ 计数归零 + 胶囊收起（现役规则未改）', j9d.hidden === true, JSON.stringify(j9d));
    await page.screenshot({ path: join(SHOTS, 'j9-main-jumped-1280.png') });
    await ctx.close();
  }

  // ══ 手机档 390×844（作者令的手机判据：可点、不遮挡）════════════════
  {
    const { ctx, page } = await newPage({ width: 390, height: 844, touch: true });
    await boot(page, { width: 390, height: 844, activatePanel: false });
    const mobileLayer = await page.evaluate(() => document.body.classList.contains('mobile-layer'));
    ok('J7a 390×844 ⇒ 独立交互层已激活', mobileLayer === true);

    // 手机层：消息面 = 底部 dock 的「消息」键
    await page.evaluate(() => {
      const dock = document.querySelector('#mobile-dock .dock-key[data-dock="messages"]');
      if (dock) dock.click();
    });
    await page.waitForSelector('#fm-conversations .fm-conv-row', { state: 'visible', timeout: 15000 });
    await page.waitForTimeout(400);
    const j7 = await listEntry(page);
    const geo = await page.evaluate((r) => {
      const dock = document.querySelector('#mobile-dock');
      const dr = dock ? dock.getBoundingClientRect() : null;
      const vv = window.innerHeight;
      return {
        vv,
        dockTop: dr ? Math.round(dr.top) : null,
        overlapDock: dr ? !(r.y + r.h <= dr.top || r.y >= dr.bottom) : false,
      };
    }, j7.rect || { x: 0, y: 0, w: 0, h: 0 });
    ok('J7b 手机列表入口在场、计数 3、视口内可点（elementFromPoint 命中自身）',
      j7.count === 1 && j7.text.includes('3') && j7.inViewport === true && j7.hitSelf === true,
      JSON.stringify({ entry: j7, geo }));
    ok('J7c 手机入口不与底部悬浮 chrome 重叠（dock 上缘以上）',
      geo.overlapDock === false, JSON.stringify(geo));
    ok('J7d 手机入口触控目标 ≥ 44px 高', (j7.rect?.h || 0) >= 44, JSON.stringify(j7.rect));
    await page.screenshot({ path: join(SHOTS, 'j7-mobile-list-390.png') });

    await page.tap('[data-nf-unread-jump="list"]');
    await page.waitForSelector('.fm-modal .fm-flow .fm-msg', { timeout: 15000 });
    await page.waitForTimeout(900);
    const p7 = await convPill(page);
    ok('J7e 手机会话窗：胶囊可点（命中自身）且不被输入条遮住',
      p7.missing !== true && p7.hidden === false && p7.hitSelf === true && p7.inViewport === true,
      JSON.stringify(p7));
    const hit7 = await jumpHit(page, 112);
    ok('J7f 手机跨会话跳转同样落到最早未读', hit7.visible === true, JSON.stringify(hit7));
    await page.screenshot({ path: join(SHOTS, 'j7-mobile-jumped-390.png') });

    ok('J8b 手机档零 pageerror / console error', errors.length === 0, JSON.stringify(errors.slice(0, 5)));
    await ctx.close();
  }
} finally {
  await browser.close();
}

console.log(failures === 0 ? '\nALL PASS' : `\n${failures} FAIL`);
process.exit(failures === 0 ? 0 : 1);
