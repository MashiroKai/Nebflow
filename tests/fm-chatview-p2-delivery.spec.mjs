// fm-chatview-p2-delivery.spec.mjs — B-P1 阶段 2（fm 三窗升 ChatView + 手机端专项）+ B-P2（送达态三档）E2E 回归
// 覆盖：桌面 1280×800（亮/暗）+ 手机 390×844（亮）
// Run: node tests/fm-chatview-p2-delivery.spec.mjs
import { chromium } from 'playwright-core';
import { readFileSync, mkdirSync } from 'node:fs';
import { join, dirname, extname, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const ROOT = join(dirname(fileURLToPath(import.meta.url)), '..');
const WEB = join(ROOT, 'src', 'main', 'resources', 'web');
const EVIDENCE_DIR = 'D:\\stand\\stand\\.stand\\tmp\\task-fm-chatview-p2\\evidence';
mkdirSync(EVIDENCE_DIR, { recursive: true });

const MIME = {
  '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css',
  '.svg': 'image/svg+xml', '.png': 'image/png', '.json': 'application/json', '.woff2': 'font/woff2',
};

const PNG_1X1 = Buffer.from(
  'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==',
  'base64'
);

let failures = 0;
function ok(name, cond, extra = '') {
  console.log(`${cond ? 'PASS' : 'FAIL'}  ${name}${extra ? '  — ' + extra : ''}`);
  if (!cond) failures++;
}
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

const browser = await chromium.launch();

async function runScenario(label, { viewport, isMobile, theme, shotFile }) {
  const ctx = await browser.newContext({ viewport, isMobile, hasTouch: isMobile, colorScheme: theme });
  await ctx.addInitScript(({ th }) => {
    localStorage.setItem('nebflow_token', 't');
    localStorage.setItem('neblink_token', 't');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('neblink_locale', 'zh-CN');
    localStorage.setItem('nebflow_theme', th);
    localStorage.setItem('theme', th);
    localStorage.removeItem('fm_api_mock');
    localStorage.removeItem('fm_input_history');
  }, { th: theme });

  const page = await ctx.newPage();
  const pageErrors = [];
  page.on('pageerror', (e) => pageErrors.push(e.message));

  let delaySendMs = 0;
  let failNextSend = false;
  let deliveredMaxId = 100;
  let nextMsgId = 500;
  const now = Date.now();

  const friendMsgs = [
    { id: 101, senderId: 'u-alice', kind: 'text', body: '第一条文本消息：请确认接口细节', createdAt: now - 120000 },
    { id: 102, senderId: 'u-me', kind: 'text', body: '历史已发送消息（未确认送达）', createdAt: now - 90000 },
    {
      id: 103,
      senderId: 'u-alice',
      kind: 'attachment',
      body: '',
      createdAt: now - 60000,
      attachments: [
        { id: 'att-stack-1', name: 'stack-a.png', size: PNG_1X1.length, sha256: '', state: 'ready', mime: 'image/png' },
        { id: 'att-stack-2', name: 'stack-b.png', size: PNG_1X1.length, sha256: '', state: 'ready', mime: 'image/png' },
      ],
    },
  ];
  const groupMsgs = [
    { id: 201, senderId: 'u-bob', kind: 'text', body: '群消息：晚点同步进度', createdAt: now - 50000 },
  ];
  const deviceMsgs = [
    { id: 301, senderId: 'u-me', senderDeviceId: 'd-peer', kind: 'text', body: '设备消息：日志已同步', createdAt: now - 30000 },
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
      device: { id: 'd-self', name: '本机', platform: 'windows', userDescription: '', avatarUrl: '' },
      peers: [{ deviceId: 'd-peer', deviceName: 'MacBook-Peer', name: 'MacBook-Peer', platform: 'macos', online: true, lastSeenAt: now }],
    },
  }));
  await page.route('**/api/friends', (r) => r.fulfill({
    json: {
      friends: [{ userId: 'u-alice', username: 'alice_nb', display_name: 'Alice', avatar: '', remark: 'Alice备注', since: new Date().toISOString() }],
      incoming: [],
      outgoing: [],
    },
  }));
  await page.route('**/api/groups', (r) => r.fulfill({
    json: {
      groups: [{
        conversationId: 'grp-1',
        groupId: 'grp-1',
        kind: 'group',
        title: '研发群',
        role: 'owner',
        memberCount: 3,
        selfUserId: 'u-me',
        lastMessage: groupMsgs[0],
        unreadCount: 0,
      }],
    },
  }));
  await page.route('**/api/groups/invites', (r) => r.fulfill({ json: { incoming: [], selfUserId: 'u-me' } }));
  await page.route('**/api/groups/*/members', (r) => r.fulfill({ json: { members: [{ userId: 'u-bob', displayName: 'Bob' }] } }));
  await page.route('**/api/conversations', (r) => r.fulfill({
    json: [
      {
        conversationId: 'conv-alice',
        kind: 'friend',
        friend: { userId: 'u-alice', username: 'alice_nb', display_name: 'Alice', avatar: '', remark: 'Alice备注' },
        lastMessage: friendMsgs[friendMsgs.length - 1],
        unreadCount: 0,
      },
      {
        conversationId: 'dev:d-peer',
        kind: 'device',
        deviceId: 'd-peer',
        device: { deviceId: 'd-peer', name: 'MacBook-Peer', platform: 'macos', online: true },
        lastMessage: deviceMsgs[0],
        unreadCount: 0,
      },
    ],
  }));
  await page.route('**/api/conversations/*/messages*', (route) => {
    const u = route.request().url();
    if (u.includes('/grp-1/')) return route.fulfill({ json: groupMsgs });
    if (u.includes('dev%3Ad-peer') || u.includes('dev:d-peer')) return route.fulfill({ json: deviceMsgs });
    return route.fulfill({ json: friendMsgs });
  });
  await page.route('**/api/conversations/*/receipts*', (route) => {
    const u = route.request().url();
    if (u.includes('/conv-alice/')) {
      const receipts = [];
      for (const msg of friendMsgs) {
        if (msg.senderId === 'u-me' && msg.id <= deliveredMaxId) {
          receipts.push({ messageId: msg.id, state: 'sent' });
        }
      }
      return route.fulfill({ json: { receipts, lastSentMessageId: deliveredMaxId, lastReadMessageId: 0, conversationKind: 'direct', memberCount: 1 } });
    }
    return route.fulfill({ json: { receipts: [], lastSentMessageId: 0, lastReadMessageId: 0 } });
  });
  await page.route('**/api/friends/*/messages*', async (route) => {
    if (route.request().method() === 'POST') {
      if (delaySendMs > 0) await sleep(delaySendMs);
      if (failNextSend) {
        failNextSend = false;
        return route.fulfill({ status: 503, json: { error: 'temporary_unavailable' } });
      }
      const data = route.request().postDataJSON();
      const id = ++nextMsgId;
      const msg = { id, senderId: 'u-me', kind: 'text', body: data.body || '', createdAt: Date.now() };
      friendMsgs.push(msg);
      return route.fulfill({ status: 201, json: { messageId: id, conversationId: 'conv-alice', createdAt: msg.createdAt } });
    }
    return route.fulfill({ status: 200, json: {} });
  });
  await page.route('**/api/friends/attachments/*', (route) =>
    route.fulfill({ status: 200, contentType: 'image/png', body: PNG_1X1 })
  );

  let wsServer = null;
  await page.routeWebSocket(/\/ws/, (ws) => {
    wsServer = ws;
    ws.onMessage(() => {});
    ws.send(JSON.stringify({ type: 'configData', config: '{"features":{"friends":true}}', configured: true, onboarding: 'done', models: [], defaults: {} }));
    ws.send(JSON.stringify({ type: 'sessionList', sessions: [{ id: 's1', agentName: 'Nebula', title: 'T', updatedAt: now }], activeId: 's1', folders: [] }));
  });

  await page.goto('http://localhost:31337/index.html');
  await page.waitForSelector('#contacts-btn', { state: 'attached', timeout: 15000 });
  await sleep(500);
  if (!isMobile) {
    await page.click('#messages-btn');
    await sleep(400);
  } else {
    const msgTab = page.locator('.dock-key[data-page="messages"], [data-page="messages"]').first();
    if (await msgTab.count()) await msgTab.click();
    await sleep(300);
  }
  await page.waitForSelector('#fm-conversations .fm-conv-row[data-conversation-id="conv-alice"]', { timeout: 10000 });
  await sleep(200);

  // Open Alice friend conversation
  await page.locator('#fm-conversations .fm-conv-row[data-conversation-id="conv-alice"]').click();
  await page.waitForSelector('.fm-flow .fm-msg[data-message-id="101"]', { timeout: 10000 });
  await sleep(300);

  // 1. Verify ChatView promotion & NO turn-surface leakage
  const viewCheck = await page.evaluate(async () => {
    const bridge = await import('/js/messages/fmChatBridge.js');
    const cv = await import('/js/chatView.js');
    const v = bridge.fmViewFor('conv-alice');
    const flow = document.querySelector('.fm-flow');
    return {
      hasView: !!v,
      viewId: v?.id,
      visible: v?.visible,
      sessionId: v?.sessionId,
      isActive: cv.activeView === v,
      domChatMatches: v?.dom?.chat === flow,
      hasStopBtn: !!v?.dom?.stopBtn || !!document.querySelector('.fm-modal .ds-turn-btn--stop, .fm-modal #stop-btn'),
      isMainHost: !!document.querySelector('#fm-chat-overlay.fm-chat-host .fm-modal-main') || document.body.classList.contains('mobile-layer'),
      noOverflow: document.documentElement.scrollWidth <= window.innerWidth,
    };
  });
  ok(`[${label}] fm ChatView first-class (visible=true, sessionId=null, activeView)`, viewCheck.hasView && viewCheck.visible === true && viewCheck.sessionId === null && viewCheck.isActive && viewCheck.domChatMatches, JSON.stringify(viewCheck));
  ok(`[${label}] fm non-turn-surface (no stopBtn, mainHost/mobilePage)`, !viewCheck.hasStopBtn && viewCheck.isMainHost);
  ok(`[${label}] zero horizontal overflow`, viewCheck.noOverflow);

  // 2. Verify 3-tier delivery status (发送中 → 已发送 → 已送达, NO fake 已读)
  const histSentText = await page.locator('.fm-msg[data-message-id="102"] .fm-msg-device-receipt').textContent();
  ok(`[${label}] B-P2 tier 2 (confirmed msg shows 已发送)`, histSentText === '已发送', histSentText || '');

  delaySendMs = 450;
  await page.locator('.fm-input').fill('送达三档测试消息');
  await page.locator('.fm-send-btn').click();
  await sleep(120);
  const sendingState = await page.evaluate(() => {
    const nodes = [...document.querySelectorAll('.fm-flow .fm-msg.out')];
    const last = nodes[nodes.length - 1];
    const chip = last?.querySelector('.fm-msg-device-receipt');
    return { phase: last?.dataset.sendPhase, state: chip?.dataset.deliveryState, text: chip?.textContent };
  });
  ok(`[${label}] B-P2 tier 1 (in-flight shows 发送中)`, sendingState.state === 'sending' && sendingState.text === '发送中', JSON.stringify(sendingState));

  delaySendMs = 0;
  await sleep(600);
  const sentState = await page.evaluate(() => {
    const nodes = [...document.querySelectorAll('.fm-flow .fm-msg.out')];
    const last = nodes[nodes.length - 1];
    const chip = last?.querySelector('.fm-msg-device-receipt');
    return { id: last?.dataset.messageId, phase: last?.dataset.sendPhase, state: chip?.dataset.deliveryState, text: chip?.textContent };
  });
  ok(`[${label}] B-P2 tier 2 after 201 (shows 已发送)`, sentState.state === 'sent' && sentState.text === '已发送', JSON.stringify(sentState));

  // Trigger receipt refresh via real WS friend_event receipt_update
  deliveredMaxId = Number(sentState.id) || 9999;
  wsServer.send(JSON.stringify({
    type: 'friend_event',
    event: 'receipt_update',
    conversationId: 'conv-alice',
    eventId: `evt-rcpt-${sentState.id}`,
  }));
  await sleep(450);
  const deliveredCheck = await page.evaluate(() => {
    const nodes = [...document.querySelectorAll('.fm-flow .fm-msg.out')];
    const last = nodes[nodes.length - 1];
    const chip = last?.querySelector('.fm-msg-device-receipt');
    const anyFakeRead = [...document.querySelectorAll('.fm-msg-device-receipt')].some((el) => (el.textContent || '').includes('已读'));
    return { state: chip?.dataset.deliveryState, text: chip?.textContent, anyFakeRead };
  });
  ok(`[${label}] B-P2 tier 3 (receipts confirms 已送达, zero fake 已读)`, deliveredCheck.state === 'delivered' && deliveredCheck.text === '已送达' && !deliveredCheck.anyFakeRead, JSON.stringify(deliveredCheck));

  // 3. Input history (ArrowUp recalls '送达三档测试消息')
  await page.locator('.fm-input').focus();
  await page.keyboard.press('ArrowUp');
  const recalledVal = await page.locator('.fm-input').inputValue();
  ok(`[${label}] Input history ArrowUp recalls last message`, recalledVal === '送达三档测试消息', recalledVal);
  await page.locator('.fm-input').fill('');

  // 4. Failed send + retry bar (.fm-failed-bar)
  failNextSend = true;
  await page.locator('.fm-input').fill('失败重试条测试');
  await page.locator('.fm-send-btn').click();
  await sleep(350);
  const failedVisible = await page.locator('.fm-failed-bar').isVisible();
  ok(`[${label}] Failed-send retry bar visible on send error`, failedVisible);
  await page.locator('.fm-failed-bar-retry').click();
  await sleep(450);
  const failedCleared = !(await page.locator('.fm-failed-bar').isVisible());
  ok(`[${label}] Failed-send retry bar clears after retry succeeds`, failedCleared);

  // 5. Quote entry (.fm-msg-quote) & Lightbox (__nfFmQuote) & ForwardPicker
  await page.locator('.fm-msg[data-message-id="101"] .fm-msg-quote').click();
  await page.waitForSelector('.fm-quote-strip:not([hidden])', { timeout: 5000 });
  const quoteStripVisible = await page.locator('.fm-quote-strip').isVisible();
  ok(`[${label}] Quote strip opens via .fm-msg-quote`, quoteStripVisible);
  await page.locator('.fm-quote-strip .fm-quote-remove').click();
  await sleep(100);

  // Lightbox from stacked image
  await page.locator('.fm-msg[data-message-id="103"] .pop-stack-area').first().click();
  await page.waitForSelector('.nf-lightbox', { timeout: 5000 });
  const lbQuoteVisible = await page.locator('.nf-lightbox-quote').isVisible();
  ok(`[${label}] Lightbox opens with quote button`, lbQuoteVisible);
  await page.locator('.nf-lightbox-quote').click();
  await page.waitForSelector('.fm-quote-strip:not([hidden])', { timeout: 5000 });
  ok(`[${label}] Lightbox __nfFmQuote opens quote strip`, await page.locator('.fm-quote-strip').isVisible());
  await page.locator('.fm-quote-strip .fm-quote-remove').click();

  // Context menu / Mobile long-press -> ForwardPicker
  if (isMobile) {
    const bubble = page.locator('.fm-msg[data-message-id="101"]');
    await bubble.evaluate((el) => {
      const r = el.getBoundingClientRect();
      const t = new Touch({ identifier: 1, target: el, clientX: r.left + 20, clientY: r.top + 15 });
      el.dispatchEvent(new TouchEvent('touchstart', { touches: [t], targetTouches: [t], changedTouches: [t], bubbles: true }));
    });
    await sleep(680);
    await bubble.evaluate((el) => {
      el.dispatchEvent(new TouchEvent('touchend', { touches: [], targetTouches: [], changedTouches: [], bubbles: true }));
    });
  } else {
    await page.locator('.fm-msg[data-message-id="101"]').click({ button: 'right' });
  }
  await page.waitForSelector('.fm-context-menu', { timeout: 5000 });
  ok(`[${label}] Context / mobile long-press menu opens`, await page.locator('.fm-context-menu').isVisible());

  await page.locator('.fm-context-menu button', { hasText: '转发' }).first().click();
  await page.waitForSelector('[data-testid="nf-forward-picker"]', { timeout: 5000 });
  const fwdCheck = await page.evaluate(() => ({
    visible: !!document.querySelector('[data-testid="nf-forward-picker"]'),
    noOverflow: document.documentElement.scrollWidth <= window.innerWidth,
  }));
  ok(`[${label}] ForwardPicker opens (no overflow)`, fwdCheck.visible && fwdCheck.noOverflow);
  await page.locator('[data-testid="nf-forward-cancel"]').click();

  // Screenshot evidence
  await sleep(200);
  await page.screenshot({ path: join(EVIDENCE_DIR, shotFile), fullPage: false });
  ok(`[${label}] Zero pageerrors`, pageErrors.length === 0, pageErrors.join('; '));
  await ctx.close();
}

await runScenario('desktop-1280x800-light', { viewport: { width: 1280, height: 800 }, isMobile: false, theme: 'light', shotFile: 'desktop-1280x800-light.png' });
await runScenario('desktop-1280x800-dark', { viewport: { width: 1280, height: 800 }, isMobile: false, theme: 'dark', shotFile: 'desktop-1280x800-dark.png' });
await runScenario('mobile-390x844-light', { viewport: { width: 390, height: 844 }, isMobile: true, theme: 'light', shotFile: 'mobile-390x844-light.png' });

await browser.close();
console.log(`\nTotal failures: ${failures}`);
if (failures > 0) process.exit(1);
