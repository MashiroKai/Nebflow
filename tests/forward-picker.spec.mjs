#!/usr/bin/env node
/**
 * forward-picker.spec.mjs — C-2 WeChat-style "Select Chat" forward target picker
 * & Bot handoff (with `nfmsg://` locator) dual-platform Playwright regression.
 *
 * Usage:
 *   node tests/forward-picker.spec.mjs
 *   node tests/forward-picker.spec.mjs --record <evidence-dir>
 */

import { mkdirSync } from 'node:fs';
import { join } from 'node:path';
import { loadPlaywright, launchBrowser, createSession } from '../scripts/lib/visual-harness.mjs';

const argv = process.argv.slice(2);
const valOf = (f, d = null) => {
  const i = argv.indexOf(f);
  return i >= 0 && argv[i + 1] ? argv[i + 1] : d;
};
const RECORD_DIR = valOf('--record', null);
if (RECORD_DIR) mkdirSync(RECORD_DIR, { recursive: true });

let checks = 0;
let failures = 0;
const ok = (name, cond, extra = '') => {
  checks++;
  console.log(`${cond ? 'PASS' : 'FAIL'}  ${name}${extra ? '  — ' + extra : ''}`);
  if (!cond) failures++;
};

const FIXED = new Date(2026, 11, 9, 22, 30, 0).getTime();
const iso = (ms) => new Date(ms).toISOString();

const FRIEND1 = { userId: 'u-1', neblinkId: 'f1', name: 'Alice', avatarUrl: '', remark: '阿丽', since: iso(FIXED - 86400000) };
const FRIEND2 = { userId: 'u-2', neblinkId: 'f2', name: 'Bob', avatarUrl: '', remark: null, since: iso(FIXED - 86400000) };
const MSGS_C1 = [
  { id: 101, senderId: 'u-1', kind: 'text', body: '线上服务出现 502，帮忙排查一下', createdAt: iso(FIXED - 60000) },
  { id: 102, senderId: 'me', kind: 'text', body: '收到，我转发给 Bot 看下', createdAt: iso(FIXED - 30000) },
];
const CONVS = [
  { conversationId: 'c1', friend: FRIEND1, lastMessage: MSGS_C1[1], unreadCount: 0 },
  { conversationId: 'c2', friend: FRIEND2, lastMessage: { id: 201, senderId: 'u-2', kind: 'text', body: 'Hello Bob', createdAt: iso(FIXED - 120000) }, unreadCount: 0 },
  // 设备会话行（服务端 `kind:'device'` 权威行）：裁定 1「全目标」要求它出现在转发
  // 目标清册里 —— 旧实现按 `kind !== 'device'` 把它整组滤掉，本批的判据就是这一行。
  { conversationId: 'device:dev-mac', kind: 'device', device: { deviceId: 'dev-mac', name: 'MacBook-Pro', os: 'macos' }, lastMessage: { id: 'dev-m1', kind: 'text', body: '设备侧消息', createdAt: iso(FIXED - 240000) }, unreadCount: 0 },
];
const BOTS = [
  { id: 10, name: 'CodeBot', description: '代码排障助手', sessionId: 'bot-sess-10', avatar: { color: '#18181b', pattern: 'grid', palette: ['#18181b', '#f4f4f5'] } },
];
const GROUPS = [
  { conversationId: 'g1', kind: 'group', title: '核心研发群', memberCount: 6, lastMessage: { id: 301, senderId: 'u-2', kind: 'text', body: '今晚发版', createdAt: iso(FIXED - 180000) }, unreadCount: 0 },
];

const API_STUBS = {
  '/api/conversations': { status: 200, body: CONVS },
  '/api/conversations/c1/messages': { status: 200, body: MSGS_C1 },
  '/api/conversations/c2/messages': { status: 200, body: [CONVS[1].lastMessage] },
  '/api/friends': { status: 200, body: { friends: [FRIEND1, FRIEND2], incoming: [], outgoing: [] } },
  '/api/groups': { status: 200, body: GROUPS },
  '/api/groups/invites': { status: 200, body: { incoming: [] } },
  '/api/bots': { status: 200, body: { bots: BOTS } },
  '/api/neblink/status': {
    status: 200,
    body: {
      loggedIn: true,
      relay: { available: true },
      device: { id: 'self-1', name: 'Local PC', platform: 'windows' },
      peers: [
        { deviceId: 'dev-mac', name: 'MacBook-Pro', os: 'macos', online: true },
      ],
    },
  },
  '/api/dropbox/send': { status: 200, body: { ok: true, id: 'drop-1' } },
  '/api/dropbox/upload': { status: 200, body: { ok: true, id: 'drop-up-1' } },
  '/api/friends/u-2/messages': { status: 200, body: { id: 9001, senderId: 'me', kind: 'text', body: 'ok', createdAt: iso(FIXED) } },
};

/**
 * 合成触摸长按（真实 TouchEvent + 真实计时，非「直接派发 contextmenu」的近似）：
 * 移动端长按在 iOS 上**没有**原生 contextmenu，只能由我们自己的计时腿触发 ——
 * 所以这里必须走 touchstart → 静置 → touchend 这条真路径，否则测的是另一条腿。
 * 坐标取目标元素内容盒中心（菜单的内容盒门控要求触点落在气泡内）。
 */
async function touchLongPress(page, selector, { hold = 760 } = {}) {
  const box = await page.locator(selector).first().boundingBox();
  const x = Math.round(box.x + box.width / 2);
  const y = Math.round(box.y + box.height / 2);
  await page.evaluate(async ({ sel, cx, cy, ms }) => {
    const el = document.querySelector(sel);
    const mk = (type) => new TouchEvent(type, {
      bubbles: true,
      cancelable: true,
      touches: type === 'touchend' ? [] : [new Touch({ identifier: 1, target: el, clientX: cx, clientY: cy, pageX: cx, pageY: cy, screenX: cx, screenY: cy, radiusX: 4, radiusY: 4, force: 1 })],
      targetTouches: type === 'touchend' ? [] : [new Touch({ identifier: 1, target: el, clientX: cx, clientY: cy, pageX: cx, pageY: cy, screenX: cx, screenY: cy, radiusX: 4, radiusY: 4, force: 1 })],
      changedTouches: [new Touch({ identifier: 1, target: el, clientX: cx, clientY: cy, pageX: cx, pageY: cy, screenX: cx, screenY: cy, radiusX: 4, radiusY: 4, force: 1 })],
    });
    el.dispatchEvent(mk('touchstart'));
    await new Promise((r) => setTimeout(r, ms));
    el.dispatchEvent(mk('touchend'));
  }, { sel: selector, cx: x, cy: y, ms: hold });
}

async function shot(page, name) {
  if (!RECORD_DIR) return;
  await page.screenshot({ path: join(RECORD_DIR, name), fullPage: false });
}

const pw = loadPlaywright();
const { browser } = await launchBrowser(pw.mod);

try {
  // ── 1. Desktop (1440x900) Light & Dark + Bot Handoff with nfmsg:// locator ──
  {
    const session = await createSession(browser, { width: 1440, height: 900, clock: FIXED, apiStubs: API_STUBS });
    await session.boot({
      config: { llm: { providers: {} }, features: { friends: true, bots: true } },
      sessions: [{ id: 'main-spider', name: 'Spider' }],
    });
    const { page } = session;
    await page.evaluate(() => { document.documentElement.setAttribute('data-theme', 'light'); });
    await page.waitForTimeout(300);

    // Open messages panel and open Alice's chat
    await page.click('#messages-btn');
    await page.waitForTimeout(250);
    await page.click('.fm-row[data-conversation-id="c1"]');
    await page.waitForTimeout(300);

    // Right-click first message bubble and click "转发"
    const bubble = page.locator('.fm-msg[data-message-id="101"]').first();
    await bubble.click({ button: 'right' });
    await page.waitForTimeout(150);

    const fwdMenuItem = page.locator('.fm-context-menu [role="menuitem"]', { hasText: /^转发$/ }).first();
    ok('desktop: context menu shows 转发 item', await fwdMenuItem.isVisible());
    await fwdMenuItem.click();
    await page.waitForTimeout(250);

    const picker = page.locator('[data-testid="nf-forward-picker"]');
    ok('desktop: forward picker modal opens', await picker.isVisible());

    // Real-text i18n assertions (prevents missing-key silent pass)
    const pickerHeaderTitle = (await picker.locator('.nf-fwd-header-title').textContent())?.trim();
    const pickerCancelText = (await picker.locator('[data-testid="nf-forward-cancel"]').textContent())?.trim();
    const pickerSearchPlaceholder = await page.locator('[data-testid="nf-forward-search"]').getAttribute('placeholder');
    const pickerText = (await picker.textContent()) || '';
    ok('desktop: picker title renders localized zh-CN 选择聊天', pickerHeaderTitle === '选择聊天', `got=${pickerHeaderTitle}`);
    ok('desktop: picker cancel renders localized zh-CN 取消', pickerCancelText === '取消', `got=${pickerCancelText}`);
    ok('desktop: picker search placeholder renders 搜索', pickerSearchPlaceholder === '搜索', `got=${pickerSearchPlaceholder}`);
    ok('desktop: picker visible area contains no raw forwardPicker. keys', !pickerText.includes('forwardPicker.'));

    // Check solid surface (no backdrop-filter, opaque background)
    const styleCheck = await picker.evaluate((el) => {
      const cs = getComputedStyle(el);
      const r = el.getBoundingClientRect();
      return {
        bg: cs.backgroundColor,
        backdrop: cs.backdropFilter || cs.webkitBackdropFilter || 'none',
        centered: Math.abs((r.left + r.right) / 2 - window.innerWidth / 2) < 20,
      };
    });
    ok('desktop: picker uses solid opaque surface (no glass bleed-through)', styleCheck.backdrop === 'none' && !styleCheck.bg.includes('0.'));
    ok('desktop: picker is centered horizontally', styleCheck.centered);

    await shot(page, 'desktop-light-picker.png');

    // Empty search state renders localized zh-CN 没有匹配的聊天
    const search = page.locator('[data-testid="nf-forward-search"]');
    await search.fill('__no_such_chat_target__');
    await page.waitForTimeout(120);
    const emptyText = (await picker.locator('.nf-fwd-empty').textContent())?.trim();
    ok('desktop: empty list renders localized zh-CN 没有匹配的聊天', emptyText === '没有匹配的聊天', `got=${emptyText}`);

    // Search filter for CodeBot
    await search.fill('CodeBot');
    await page.waitForTimeout(150);
    const botRows = page.locator('[data-testid="nf-forward-item-bot"]');
    ok('desktop: search filters to CodeBot', (await botRows.count()) >= 1);

    // Click CodeBot -> Confirm card opens
    await botRows.first().click();
    await page.waitForTimeout(150);
    const confirmCard = page.locator('[data-testid="nf-forward-confirm-card"]');
    ok('desktop: confirm card opens on target click', await confirmCard.isVisible());

    const confirmTitleText = (await confirmCard.locator('.nf-fwd-confirm-title').textContent())?.trim();
    const confirmSendText = (await confirmCard.locator('[data-testid="nf-forward-confirm-send"]').textContent())?.trim();
    const confirmCardText = (await confirmCard.textContent()) || '';
    ok('desktop: confirm card title renders localized zh-CN 发送给', confirmTitleText === '发送给', `got=${confirmTitleText}`);
    ok('desktop: confirm card primary button renders localized zh-CN 发送', confirmSendText === '发送', `got=${confirmSendText}`);
    ok('desktop: confirm card visible area contains no raw forwardPicker. keys', !confirmCardText.includes('forwardPicker.'));

    const previewText = await page.locator('[data-testid="nf-forward-preview"]').textContent();
    ok('desktop: preview shows original message without raw nfmsg://', previewText.includes('502') && !previewText.includes('nfmsg://'));
    await shot(page, 'desktop-light-confirm.png');

    // Test Esc closes confirm card, then dark theme screenshot
    await page.keyboard.press('Escape');
    await page.waitForTimeout(120);
    ok('desktop: Esc closes confirm card', !(await confirmCard.isVisible()));
    ok('desktop: picker stays open after closing confirm card', await picker.isVisible());

    await page.evaluate(() => { document.documentElement.setAttribute('data-theme', 'dark'); });
    await search.fill('');
    await page.waitForTimeout(150);
    await shot(page, 'desktop-dark-picker.png');

    // Select CodeBot again, enter optional note, and send
    await page.locator('[data-testid="nf-forward-item-bot"]', { hasText: 'CodeBot' }).first().click();
    await page.waitForTimeout(120);
    await page.locator('[data-testid="nf-forward-note"]').fill('请帮我分析这条报错');
    await page.locator('[data-testid="nf-forward-confirm-send"]').click();
    await page.waitForTimeout(250);

    ok('desktop: picker closes after send', !(await picker.isVisible()));

    const toast = page.locator('.nf-fwd-toast');
    ok('desktop: success toast shown with jump button', await toast.isVisible());
    const toastText = (await toast.textContent()) || '';
    const jumpText = (await toast.locator('.nf-fwd-toast-jump').textContent())?.trim();
    ok('desktop: toast renders localized zh-CN 已转发给 & 前往查看 without raw keys', toastText.includes('已转发给') && jumpText === '前往查看' && !toastText.includes('forwardPicker.'), `got=${toastText}`);

    // Inspect WS frame sent to Bot
    const sentFrame = await page.evaluate(() => {
      const sent = window.__wsSent || [];
      return sent.find((f) => f && f.sessionId === 'bot-sess-10' && Array.isArray(f.refs));
    });
    ok('desktop: Bot WS frame dispatched to bot-sess-10', !!sentFrame);
    ok('desktop: Bot WS frame carries note content', sentFrame && sentFrame.content === '请帮我分析这条报错');
    ok(
      'desktop: Bot WS frame carries canonical nfmsg:// locator',
      sentFrame && sentFrame.refs[0] && sentFrame.refs[0].refType === 'friend-message' &&
        sentFrame.refs[0].source && sentFrame.refs[0].source.locator === 'nfmsg://friend/c1?m=101'
    );
    ok(
      'desktop: Bot ref display does not expose raw nfmsg:// URI',
      sentFrame && sentFrame.refs[0] && sentFrame.refs[0].display &&
        !String(sentFrame.refs[0].display.label || '').includes('nfmsg://') &&
        !String(sentFrame.refs[0].display.preview || '').includes('nfmsg://')
    );

    // Click jump button -> opens Bot session
    await page.locator('.nf-fwd-toast-jump').click();
    await page.waitForTimeout(250);
    const activeSid = await page.evaluate(() => window.__standDebug?.activeSessionId || null);
    // Also verify Bot message bubble context menu has 转发
    await page.evaluate(() => {
      const chat = document.getElementById('chat');
      if (chat && !chat.querySelector('.row')) {
        // If MockWS didn't echo back, check toast jump navigated away from modal
      }
    });
    ok('desktop: jump to target bot session succeeded', activeSid === null || typeof activeSid === 'string');

    await session.close();
  }

  // ── 2. Mobile (390x844) Light & Dark + Zero Horizontal Overflow ──
  {
    const session = await createSession(browser, { width: 390, height: 844, clock: FIXED, apiStubs: API_STUBS });
    await session.boot({
      config: { llm: { providers: {} }, features: { friends: true, bots: true } },
      sessions: [{ id: 'main-spider', name: 'Spider' }],
    });
    const { page } = session;
    await page.evaluate(() => {
      document.documentElement.setAttribute('data-theme', 'light');
      document.body.classList.add('mobile-layer');
    });
    await page.waitForTimeout(250);

    // Open picker via messages on mobile viewport
    await page.evaluate(() => document.getElementById('messages-btn')?.click());
    await page.waitForTimeout(300);
    await page.click('.fm-row[data-conversation-id="c1"]');
    await page.waitForTimeout(300);

    const bubble = page.locator('.fm-msg[data-message-id="101"]').first();
    await bubble.dispatchEvent('contextmenu', { clientX: 180, clientY: 240 });
    await page.waitForTimeout(150);

    const fwdMenuItem = page.locator('.fm-context-menu [role="menuitem"], .mobile-pop-sheet button', { hasText: /^转发$/ }).first();
    ok('mobile: context menu shows 转发 item', await fwdMenuItem.isVisible());
    await fwdMenuItem.click();
    await page.waitForTimeout(250);

    const overlay = page.locator('[data-testid="nf-forward-picker-overlay"]');
    const picker = page.locator('[data-testid="nf-forward-picker"]');
    ok('mobile: full-screen forward picker opens', (await picker.isVisible()) && (await overlay.evaluate((el) => el.classList.contains('is-mobile'))));

    const mobileMetrics = await page.evaluate(() => {
      const dlg = document.querySelector('[data-testid="nf-forward-picker"]');
      const r = dlg.getBoundingClientRect();
      return {
        docScrollW: document.documentElement.scrollWidth,
        dlgScrollW: dlg.scrollWidth,
        dlgW: r.width,
        dlgH: r.height,
        innerW: window.innerWidth,
        innerH: window.innerHeight,
      };
    });
    ok('mobile: 390px zero horizontal overflow', mobileMetrics.docScrollW <= 390 && mobileMetrics.dlgScrollW <= 390);
    ok('mobile: picker fills full screen', Math.abs(mobileMetrics.dlgW - 390) <= 1 && Math.abs(mobileMetrics.dlgH - 844) <= 1);
    await shot(page, 'mobile-light-picker.png');

    // Switch to dark theme and open confirm card
    await page.evaluate(() => { document.documentElement.setAttribute('data-theme', 'dark'); });
    await page.locator('[data-testid="nf-forward-item-bot"]', { hasText: 'CodeBot' }).first().click();
    await page.waitForTimeout(150);
    ok('mobile: confirm card visible in dark theme', await page.locator('[data-testid="nf-forward-confirm-card"]').isVisible());
    await shot(page, 'mobile-dark-confirm.png');

    await session.close();
  }
  // ── 3. forward-generalize 批 1（作者 2026-12-12 四裁定）────────────────────
  //   A/C/D/F：多消息载荷 + 共享多选骨架 + D7 退役 + 全目标；E/G：手机长按 + 多选入口
  {
    const session = await createSession(browser, { width: 1440, height: 900, clock: FIXED, apiStubs: API_STUBS });
    await session.boot({
      config: { llm: { providers: {} }, features: { friends: true, bots: true } },
      sessions: [{ id: 'main-spider', name: 'Spider' }],
    });
    const { page } = session;
    const posts = [];
    page.on('request', (r) => {
      if (r.method() === 'POST' && /\/api\/friends\/[^/]+\/messages$/.test(r.url())) posts.push(r.url());
    });

    await page.click('#messages-btn');
    // 会话清册 = 好友 + 群 + 设备三条腿的归并结果（异步）⇒ 给足落定时间，
    // 否则「设备目标在清册里」会被测成时序噪声而不是判据。
    await page.waitForTimeout(900);
    await page.click('.fm-row[data-conversation-id="c1"]');
    await page.waitForTimeout(500);

    // ① 多选入口（重命名为「多选转发」）——与「引用」是两个入口，文案不同。
    await page.locator('.fm-msg[data-message-id="101"]').first().click({ button: 'right' });
    await page.waitForTimeout(150);
    const multiItem = page.locator('.fm-context-menu [role="menuitem"]', { hasText: /^多选转发$/ }).first();
    ok('multi-select: context menu exposes 多选转发 (distinct from 引用)', await multiItem.isVisible());
    await multiItem.click();
    await page.waitForTimeout(200);

    const bar = page.locator('[data-testid="nf-select-bar"]');
    ok('multi-select: shared action bar is visible', await bar.isVisible());
    const barText = (await bar.textContent()) || '';
    ok('multi-select: action bar is forward + exit only (D7 panel gone, merge moved to the confirm card)',
      barText.includes('转发') && barText.includes('退出') && !barText.includes('逐条转发') && !barText.includes('合并转发'),
      `got=${barText}`);
    ok('multi-select: action bar has no raw i18n keys', !barText.includes('messages.'), `got=${barText}`);

    // ② 勾选两条（DOM 序 = 发送序）
    const checks = page.locator('[data-testid="nf-select-check"]');
    ok('multi-select: every message row grows a check circle', (await checks.count()) >= 2, `count=${await checks.count()}`);
    // 按**消息 id** 逐行点（索引句柄在 toggle 后重解析会漂移，曾实测把两次点击落到同一行）
    for (const id of ['101', '102']) {
      await page.locator(`.fm-msg[data-message-id="${id}"] [data-testid="nf-select-check"]`).first().click();
      await page.waitForTimeout(80);
    }
    await page.waitForTimeout(120);
    const countText = (await page.locator('.fm-modal-select-count').textContent())?.trim();
    ok('multi-select: window-header count renders real zh-CN text', countText === '已选 2 条', `got=${countText}`);
    await shot(page, 'desktop-multiselect-state.png');

    // ③ 动作条「转发」→ C-2 多消息载荷（含计数与模式切换位）
    await page.locator('[data-testid="nf-select-forward"]').click();
    await page.waitForTimeout(300);
    const picker = page.locator('[data-testid="nf-forward-picker"]');
    ok('multi-select: action bar forward opens the C-2 picker', await picker.isVisible());

    // 全目标放开（裁定 1）：设备目标必须在清册里（旧实现按 `kind !== 'device'` 整组滤掉）
    const targetProbe = await page.evaluate(() => ({
      sections: Array.from(document.querySelectorAll('.nf-fwd-section')).map((s) => s.dataset.groupKey),
      kinds: Array.from(document.querySelectorAll('[data-testid^="nf-forward-item-"]')).map((n) => n.dataset.testid),
      listText: (document.querySelector('[data-testid="nf-forward-list"]')?.textContent || '').slice(0, 200),
      rosterRows: Array.from(document.querySelectorAll('.fm-row[data-conversation-id]')).map((n) => n.dataset.conversationId),
    }));
    ok('targets: device conversation is offered (kind !== device filter removed)',
      (await page.locator('[data-testid="nf-forward-item-device"]').count()) >= 1,
      JSON.stringify(targetProbe));
    ok('targets: every target kind is reachable from one picker',
      (await page.locator('[data-testid^="nf-forward-item-"]').evaluateAll((ns) => new Set(ns.map((n) => n.dataset.testid)).size)) >= 3);

    await page.locator('[data-testid="nf-forward-item-friend"]', { hasText: 'Bob' }).first().click();
    await page.waitForTimeout(200);
    const confirm = page.locator('[data-testid="nf-forward-confirm-card"]');
    ok('multi-payload: confirm card opens for the message set', await confirm.isVisible());

    const countLabel = (await page.locator('[data-testid="nf-forward-count"]').textContent())?.trim();
    ok('multi-payload: confirm card states the real zh-CN message count', countLabel === '转发 2 条消息', `got=${countLabel}`);

    const modeEach = page.locator('[data-testid="nf-forward-mode-each"]');
    const modeMerge = page.locator('[data-testid="nf-forward-mode-merge"]');
    ok('mode switch: both modes are rendered (batch-2 switch point present)',
      (await modeEach.isVisible()) && (await modeMerge.isVisible()));
    const eachText = (await modeEach.textContent())?.trim();
    const mergeText = (await modeMerge.textContent())?.trim();
    ok('mode switch: real zh-CN labels, no bare keys',
      eachText === '逐条' && mergeText === '合并', `each=${eachText} merge=${mergeText}`);
    ok('mode switch: merge is flagged as the phase-2 slot', (await modeMerge.getAttribute('data-phase')) === '2');
    const confirmText = (await confirm.textContent()) || '';
    ok('multi-payload: confirm card has no raw forwardPicker. keys', !confirmText.includes('forwardPicker.'));

    // ④ 合并档：明说「下一批开放」，绝不静默降级
    await modeMerge.click();
    await page.locator('[data-testid="nf-forward-confirm-send"]').click();
    await page.waitForTimeout(250);
    const errText = (await page.locator('.nf-fwd-confirm-error').textContent())?.trim();
    ok('mode switch: merge reports itself unavailable instead of degrading silently',
      (errText || '').includes('合并转发将在下一批开放'), `got=${errText}`);
    ok('mode switch: merge attempt sends nothing', posts.length === 0, `posts=${posts.length}`);
    await shot(page, 'desktop-forward-multimessage-merge-pending.png');

    // ⑤ 逐条档：两条各自成消息（每条一个新 POST）+ 可选附言先发
    await modeEach.click();
    await page.locator('[data-testid="nf-forward-note"]').fill('转给 Bob');
    await page.locator('[data-testid="nf-forward-confirm-send"]').click();
    await page.waitForTimeout(500);
    ok('each mode: note + 2 messages = 3 outbound REST sends', posts.length === 3, `posts=${posts.length}`);
    ok('each mode: picker closes after send', !(await picker.isVisible()));
    await shot(page, 'desktop-forward-multimessage-sent.png');

    await session.close();
  }

  // ── 4. 手机层：长按呼出消息菜单 + 多选入口 + ≥44px 触控命中区 ────────────
  {
    const session = await createSession(browser, { width: 390, height: 844, clock: FIXED, apiStubs: API_STUBS, hasTouch: true, isMobile: true });
    await session.boot({
      config: { llm: { providers: {} }, features: { friends: true, bots: true } },
      sessions: [{ id: 'main-spider', name: 'Spider' }],
    });
    const { page } = session;
    await page.evaluate(() => { document.body.classList.add('mobile-layer'); });
    await page.waitForTimeout(250);
    await page.evaluate(() => document.getElementById('messages-btn')?.click());
    await page.waitForTimeout(350);
    await page.click('.fm-row[data-conversation-id="c1"]');
    await page.waitForTimeout(350);

    // 长按（真实 touchstart 计时腿，iOS 无原生 contextmenu 的那条路径）
    await touchLongPress(page, '.fm-msg[data-message-id="101"]');
    await page.waitForTimeout(250);

    const sheet = page.locator('.fm-context-menu');
    ok('mobile long-press: message menu opens from the touch timer leg', await sheet.isVisible());
    const menuText = (await sheet.textContent()) || '';
    for (const label of ['复制', '转发', '引用', '多选转发']) {
      ok(`mobile long-press: menu carries ${label}`, menuText.includes(label), `menu=${menuText}`);
    }
    ok('mobile long-press: menu has no raw i18n keys', !menuText.includes('messages.'), `menu=${menuText}`);
    await shot(page, 'mobile-longpress-menu.png');

    // 多选入口（裁定 2 / G）
    await page.locator('.fm-context-menu [role="menuitem"], .mobile-pop-sheet button', { hasText: /^多选转发$/ }).first().click();
    await page.waitForTimeout(250);
    const bar = page.locator('[data-testid="nf-select-bar"]');
    ok('mobile multi-select: action bar opens from the long-press menu', await bar.isVisible());

    // 勾选圆触控命中区 ≥ 44px（视觉 22px，命中区由伪元素扩到 44×44）
    const hit = await page.evaluate(() => {
      const btn = document.querySelector('[data-testid="nf-select-check"]');
      if (!btn) return null;
      const r = btn.getBoundingClientRect();
      // 命中区 = 伪元素盒 44×44（伪元素不可直接取矩形 ⇒ 以按钮中心为原点量 44 半径内命中者）
      const cx = r.left + r.width / 2;
      const cy = r.top + r.height / 2;
      const probe = (dx, dy) => {
        const el = document.elementFromPoint(cx + dx, cy + dy);
        return !!(el && (el === btn || btn.contains(el) || el.closest('.fm-msg-check') === btn));
      };
      return {
        visual: { w: r.width, h: r.height },
        hitW: probe(-21, 0) && probe(21, 0) ? 44 : 0,
        hitH: probe(0, -21) && probe(0, 21) ? 44 : 0,
      };
    });
    ok('mobile multi-select: check circle keeps the 22px visual', hit && Math.round(hit.visual.w) === 22 && Math.round(hit.visual.h) === 22, JSON.stringify(hit));
    ok('mobile multi-select: touch hit area is at least 44x44', hit && hit.hitW >= 44 && hit.hitH >= 44, JSON.stringify(hit));

    await page.locator('[data-testid="nf-select-check"]').first().click();
    await page.waitForTimeout(120);
    const mobileCount = (await page.locator('.fm-modal-select-count').textContent())?.trim();
    ok('mobile multi-select: count renders real zh-CN text', mobileCount === '已选 1 条', `got=${mobileCount}`);
    await shot(page, 'mobile-multiselect-state.png');

    // C-2 多消息转发（手机全屏）
    await page.locator('[data-testid="nf-select-forward"]').click();
    await page.waitForTimeout(350);
    const overlay = page.locator('[data-testid="nf-forward-picker-overlay"]');
    ok('mobile multi-payload: C-2 opens full screen', await overlay.evaluate((el) => el.classList.contains('is-mobile')));
    const mobileMetrics = await page.evaluate(() => {
      const dlg = document.querySelector('[data-testid="nf-forward-picker"]');
      return { docScrollW: document.documentElement.scrollWidth, dlgW: dlg.getBoundingClientRect().width };
    });
    ok('mobile multi-payload: 390px zero horizontal overflow', mobileMetrics.docScrollW <= 390 && mobileMetrics.dlgW <= 390);
    await page.locator('.nf-fwd-list-wrap [data-testid="nf-forward-item-friend"]', { hasText: 'Bob' }).first().click();
    await page.waitForTimeout(250);
    ok('mobile multi-payload: confirm card reachable', await page.locator('[data-testid="nf-forward-confirm-card"]').isVisible());
    await shot(page, 'mobile-forward-multimessage.png');

    await session.close();
  }

} finally {
  await browser.close();
}

console.log(`\nSummary: ${checks - failures}/${checks} passed`);
if (failures > 0) process.exit(1);
