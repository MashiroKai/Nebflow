// social-chatview-p1-quote-latency.spec.mjs — 双端（桌面 1440×900 + 手机 390×844，亮/暗主题）回归
// 覆盖：
//   1. B-P1：fm 三窗（好友/群/设备）ChatView 对齐：单图/多图叠卡/大图灯箱画廊（桌面+手机）、390px 零横向溢出、禁回合面控件（无流式/工具卡/AskUser/busy 锁）
//   2. C-3：fm footer 挂 msgQuote 单点（.fm-msg-quote）、点击弹出引用条、发送携带 replyToMessageId + 引用信封、点击引用块跳回、图片消息引用（footer & 灯箱）、设备窗引用发送
//   3. B-P1 前端受控并发：attachUpload.js 多图并发 <= 3 且保序
// Run: node tests/social-chatview-p1-quote-latency.spec.mjs
import { chromium } from 'playwright-core';
import { readFileSync, mkdirSync } from 'node:fs';
import { join, dirname, extname, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const ROOT = join(dirname(fileURLToPath(import.meta.url)), '..');
const WEB = join(ROOT, 'src', 'main', 'resources', 'web');
const EVIDENCE_DIR = join(ROOT, '..', '..', 'tmp', 'social-chatview-p1-quote-latency-20261209', 'evidence');
mkdirSync(EVIDENCE_DIR, { recursive: true });

const MIME = {
  '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css',
  '.svg': 'image/svg+xml', '.png': 'image/png', '.json': 'application/json', '.woff2': 'font/woff2',
};

// Valid 1x1 PNG (67 bytes)
const PNG_1X1 = Buffer.from(
  'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==',
  'base64'
);

let failures = 0;
function ok(name, cond, extra = '') {
  console.log(`${cond ? 'PASS' : 'FAIL'}  ${name}${extra ? '  — ' + extra : ''}`);
  if (!cond) failures++;
}
const sleep = ms => new Promise(r => setTimeout(r, ms));

const browser = await chromium.launch();

async function runScenario(label, { viewport, isMobile, theme, capturePrefix }) {
  const ctx = await browser.newContext({ viewport, isMobile, hasTouch: isMobile, colorScheme: theme });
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
  const pageErrors = [];
  page.on('pageerror', e => pageErrors.push(e.message));

  const sentPayloads = [];
  const sentGroupPayloads = [];
  const sentDevicePayloads = [];
  let nextMsgId = 500;

  const now = Date.now();
  const friendMsgs = [
    { id: 101, senderId: 'u-alice', kind: 'text', body: '第一条文本消息：请确认接口细节', createdAt: now - 120000 },
    {
      id: 102,
      senderId: 'u-alice',
      kind: 'attachment',
      body: '',
      createdAt: now - 90000,
      attachments: [
        { id: 'att-single-1', name: 'single-design.png', size: PNG_1X1.length, sha256: '', state: 'ready', mime: 'image/png' },
      ],
    },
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

  await page.route('**/api/neblink/status', r => r.fulfill({
    json: {
      loggedIn: true,
      device: { id: 'd-self', name: '本机', platform: 'windows', userDescription: '', avatarUrl: '' },
      peers: [{ deviceId: 'd-peer', deviceName: 'MacBook-Peer', name: 'MacBook-Peer', platform: 'macos', online: true, lastSeenAt: now }],
    },
  }));
  await page.route('**/api/friends', r => r.fulfill({
    json: {
      friends: [{ userId: 'u-alice', username: 'alice_nb', display_name: 'Alice', avatar: '', remark: 'Alice备注', since: new Date().toISOString() }],
      incoming: [],
      outgoing: [],
    },
  }));
  await page.route('**/api/groups', r => r.fulfill({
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
  await page.route('**/api/groups/invites', r => r.fulfill({
    json: { incoming: [], selfUserId: 'u-me' },
  }));
  await page.route('**/api/groups/*/members', r => r.fulfill({
    json: { members: [{ userId: 'u-bob', displayName: 'Bob' }] },
  }));
  await page.route('**/api/conversations', r => r.fulfill({
    json: [
      {
        conversationId: 'conv-u1',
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
  await page.route('**/api/groups/*/messages*', async (route) => {
    if (route.request().method() === 'POST') {
      const data = route.request().postDataJSON();
      sentGroupPayloads.push(data);
      const msg = { id: ++nextMsgId, senderId: 'u-me', kind: 'text', body: data.body, createdAt: Date.now() };
      groupMsgs.push(msg);
      return route.fulfill({ status: 201, json: { messageId: msg.id, conversationId: 'grp-1', createdAt: msg.createdAt, selfUserId: 'u-me' } });
    }
    return route.fulfill({ json: groupMsgs });
  });
  await page.route('**/api/friends/*/messages', async (route) => {
    if (route.request().method() === 'POST') {
      const data = route.request().postDataJSON();
      sentPayloads.push(data);
      const msg = {
        id: ++nextMsgId,
        senderId: 'u-me',
        kind: 'text',
        body: data.body,
        replyToMessageId: data.replyToMessageId || null,
        replyToConversationId: data.replyToMessageId ? 'conv-u1' : null,
        createdAt: Date.now(),
      };
      friendMsgs.push(msg);
      return route.fulfill({ status: 201, json: { messageId: msg.id, conversationId: 'conv-u1', createdAt: msg.createdAt } });
    }
    return route.fulfill({ status: 200, json: {} });
  });
  await page.route('**/api/devices/*/messages*', async (route) => {
    if (route.request().method() === 'POST') {
      const data = route.request().postDataJSON();
      sentDevicePayloads.push(data);
      const msg = { id: ++nextMsgId, senderId: 'u-me', senderDeviceId: 'd-self', kind: 'text', body: data.body, createdAt: Date.now() };
      deviceMsgs.push(msg);
      return route.fulfill({ status: 201, json: { messageId: msg.id, conversationId: 'dev:d-peer', createdAt: msg.createdAt } });
    }
    return route.fulfill({ json: { messages: deviceMsgs } });
  });
  await page.route('**/api/friends/attachments/*', (route) =>
    route.fulfill({ status: 200, contentType: 'image/png', body: PNG_1X1 })
  );

  await page.routeWebSocket(/\/ws/, (ws) => {
    ws.onMessage(() => {});
    ws.send(JSON.stringify({ type: 'configData', config: '{"features":{"friends":true}}', configured: true, onboarding: 'done', models: [], defaults: {} }));
    ws.send(JSON.stringify({ type: 'sessionList', sessions: [{ id: 's1', agentName: 'Nebula', title: 'T', updatedAt: now }], activeId: 's1', folders: [] }));
  });

  await page.goto('http://localhost:31337/index.html');
  await page.waitForSelector('#contacts-btn', { state: 'attached', timeout: 15000 });
  await sleep(600);
  if (!isMobile) {
    await page.click('#messages-btn');
    await sleep(400);
  }
  await page.waitForSelector('#fm-conversations .fm-conv-row', { timeout: 10000 });
  await sleep(300);

  // 1) Open Friend conversation
  await page.locator('#fm-conversations .fm-conv-row', { hasText: 'Alice备注' }).first().click();
  await page.waitForSelector('.fm-modal .fm-msg[data-message-id="101"]', { timeout: 8000 });
  await sleep(600);

  // Check images rendered & no turn-mode leakage
  const friendChecks = await page.evaluate(() => {
    const flow = document.querySelector('.fm-flow');
    const singleImg = document.querySelector('.fm-msg[data-message-id="102"] img');
    const stackImgs = document.querySelectorAll('.fm-msg[data-message-id="103"] .pop-stack-area img');
    const quoteBtn101 = document.querySelector('.fm-msg[data-message-id="101"] .fm-msg-quote');
    const quoteBtn102 = document.querySelector('.fm-msg[data-message-id="102"] .fm-msg-quote');
    const input = document.querySelector('.fm-modal .fm-input');
    return {
      docOverflow: document.documentElement.scrollWidth > window.innerWidth,
      flowOverflow: flow ? flow.scrollWidth > flow.clientWidth + 1 : false,
      singleImgLoaded: Boolean(singleImg && singleImg.complete && singleImg.naturalWidth > 0),
      stackCount: stackImgs.length,
      hasQuoteBtn101: Boolean(quoteBtn101),
      hasQuoteBtn102: Boolean(quoteBtn102),
      noTurnLeak: !document.querySelector('.fm-modal .streaming, .fm-modal .tool-card, .fm-modal .askuser-card'),
      inputNotLocked: Boolean(input && !input.disabled),
    };
  });
  ok(`[${label}] 好友窗零横向溢出`, !friendChecks.docOverflow && !friendChecks.flowOverflow, JSON.stringify(friendChecks));
  ok(`[${label}] 好友窗单图/叠卡图正常加载`, friendChecks.singleImgLoaded && friendChecks.stackCount >= 2);
  ok(`[${label}] 好友窗 footer 挂 msgQuote 按钮`, friendChecks.hasQuoteBtn101 && friendChecks.hasQuoteBtn102);
  ok(`[${label}] 好友窗严守非回合面铁律（无流式/工具卡/AskUser/锁输入）`, friendChecks.noTurnLeak && friendChecks.inputNotLocked);

  // 2) Click footer quote on msg 101 -> quote strip appears -> send -> replyToMessageId sent & quote block renders
  await page.locator('.fm-msg[data-message-id="101"] .fm-msg-quote').click();
  await page.waitForSelector('.fm-quote-strip:not([hidden])', { timeout: 4000 });
  if (capturePrefix === 'mobile-light') {
    await sleep(250);
    await page.screenshot({ path: join(EVIDENCE_DIR, 'mobile-390x844-light-friend-quote-strip.png') });
  }
  await page.fill('.fm-modal .fm-input', '收到，已核对');
  await page.click('.fm-modal .fm-send-btn');
  await sleep(350);

  ok(
    `[${label}] 好友引用发送携带 replyToMessageId=101 且清条`,
    sentPayloads.length === 1 && sentPayloads[0].replyToMessageId === 101 && !(await page.locator('.fm-quote-strip').isVisible()),
    JSON.stringify(sentPayloads[0] || {})
  );

  // Verify quote block renders and clicking it jumps/highlights msg 101
  const quoteBoxCount = await page.locator('.fm-quote-block[data-quote-jump="ready"]').count();
  ok(`[${label}] 好友已发气泡渲染可跳回引用块`, quoteBoxCount >= 1);
  if (quoteBoxCount >= 1) {
    await page.locator('.fm-quote-block[data-quote-jump="ready"]').last().click();
    await sleep(250);
    const flashed = await page.locator('.fm-msg[data-message-id="101"].fm-quote-target').count();
    ok(`[${label}] 点击引用块跳回并高亮原消息`, flashed === 1);
  }

  if (capturePrefix === 'desktop-light') {
    await page.screenshot({ path: join(EVIDENCE_DIR, 'desktop-1440x900-light-friend-chat-quote.png') });
  }

  // 3) Click multi-image stack -> verify gallery lightbox opens on BOTH desktop & mobile, and lightbox quote works
  await page.locator('.fm-msg[data-message-id="103"] .pop-stack-area').click();
  await page.waitForSelector('.nf-lightbox.on', { timeout: 5000 });
  await sleep(250);
  const lbState = await page.evaluate(() => {
    const lb = document.querySelector('.nf-lightbox.on');
    const qBtn = lb && lb.querySelector('.nf-lightbox-quote');
    return {
      galleryOn: lb?.getAttribute('data-nf-lb-gallery') === 'on',
      quoteOn: lb?.getAttribute('data-nf-lb-quote') === 'on',
      quoteVisible: Boolean(qBtn && getComputedStyle(qBtn).display !== 'none'),
    };
  });
  ok(`[${label}] 多图叠卡点击开启灯箱画廊与引用按钮`, lbState.galleryOn && lbState.quoteOn && lbState.quoteVisible, JSON.stringify(lbState));
  if (capturePrefix === 'desktop-dark') {
    await page.screenshot({ path: join(EVIDENCE_DIR, 'desktop-1440x900-dark-lightbox-gallery.png') });
  }
  // Click quote inside lightbox -> closes lightbox and populates quote strip for image message
  await page.click('.nf-lightbox.on .nf-lightbox-quote');
  await page.waitForSelector('.fm-quote-strip:not([hidden])', { timeout: 4000 });
  const imgQuoteText = await page.locator('.fm-quote-strip').textContent();
  ok(`[${label}] 灯箱引用图片消息弹出引用条`, Boolean(imgQuoteText && imgQuoteText.includes('图片')), imgQuoteText);
  await page.click('.fm-quote-strip button'); // close quote strip

  async function backToList() {
    if (isMobile) {
      const backBtn = page.locator('.mobile-page[data-page="conversation"] .mobile-back-btn, .fm-modal .fm-modal-back').first();
      if (await backBtn.isVisible().catch(() => false)) {
        await backBtn.click();
        await sleep(300);
      }
    } else {
      const closeBtn = page.locator('.fm-modal-close').first();
      if (await closeBtn.isVisible().catch(() => false)) {
        await closeBtn.click();
        await sleep(250);
      }
      const listVisible = await page.locator('#fm-conversations').isVisible().catch(() => false);
      if (!listVisible) {
        await page.click('#messages-btn');
        await sleep(300);
      }
    }
  }

  // Close friend modal before opening group
  await backToList();

  // 4) Open Group conversation & test quote footer + send
  await page.locator('#fm-conversations .fm-conv-row', { hasText: '研发群' }).first().click();
  await page.waitForSelector('.fm-modal .fm-msg[data-message-id="201"] .fm-msg-quote', { timeout: 6000 });
  await page.locator('.fm-msg[data-message-id="201"] .fm-msg-quote').click();
  await page.waitForSelector('.fm-quote-strip:not([hidden])', { timeout: 4000 });
  await page.fill('.fm-modal .fm-input', '群里收到');
  await page.click('.fm-modal .fm-send-btn');
  await sleep(300);
  ok(`[${label}] 群窗 footer 引用发送成功`, sentGroupPayloads.length === 1 && sentGroupPayloads[0].body.includes('群里收到'));
  if (capturePrefix === 'mobile-dark') {
    await page.screenshot({ path: join(EVIDENCE_DIR, 'mobile-390x844-dark-group-chat.png') });
  }

  await backToList();

  // 5) Open Device conversation & test quote footer + send
  await page.locator('#fm-conversations .fm-conv-row', { hasText: 'MacBook-Peer' }).first().click();
  await page.waitForSelector('.fm-modal .fm-msg[data-message-id="301"] .fm-msg-quote', { timeout: 6000 });
  await page.locator('.fm-msg[data-message-id="301"] .fm-msg-quote').click();
  await page.waitForSelector('.fm-quote-strip:not([hidden])', { timeout: 4000 });
  await page.fill('.fm-modal .fm-input', '设备收到');
  await page.click('.fm-modal .fm-send-btn');
  await sleep(300);
  ok(`[${label}] 设备窗 footer 引用发送成功`, sentDevicePayloads.length === 1 && sentDevicePayloads[0].body.includes('设备收到'));

  // 6) Verify attachUpload.js controlled concurrency <= 3 & order preservation (run once on desktop-light)
  if (capturePrefix === 'desktop-light') {
    let inFlight = 0;
    let maxInFlight = 0;
    await page.route('**/api/attachments*', async (route) => {
      if (route.request().method() === 'POST') {
        const u = new URL(route.request().url());
        const name = u.searchParams.get('name') || 'att';
        inFlight++;
        if (inFlight > maxInFlight) maxInFlight = inFlight;
        await sleep(45);
        inFlight--;
        return route.fulfill({ status: 200, json: { ok: true, attachmentId: `att-conc-${name}` } });
      }
      return route.fulfill({ status: 200, json: {} });
    });
    const concRes = await page.evaluate(async () => {
      const { sendFiles } = await import('/js/attachUpload.js');
      const conv = { conversationId: 'conv-u1', kind: 'friend', friend: { userId: 'u-alice' } };
      const files = Array.from({ length: 6 }, (_, i) => new File([new Uint8Array([1, 2, 3, i])], `img-${i}.png`, { type: 'image/png' }));
      return await sendFiles(conv, files, '并发图片测试', { quiet: true, replyToMessageId: 101 });
    });
    const ordered = Boolean(concRes && concRes.ok && Array.isArray(concRes.ids) && concRes.ids.length === 6 && concRes.ids.every((id, idx) => id === `att-conc-img-${idx}.png`));
    const lastSent = sentPayloads[sentPayloads.length - 1] || {};
    ok(
      `[${label}] attachUpload 多图受控并发 <= 3、保序且透传 replyToMessageId`,
      maxInFlight >= 2 && maxInFlight <= 3 && ordered && lastSent.replyToMessageId === 101,
      `maxInFlight=${maxInFlight}, ids=${(concRes && concRes.ids || []).join(',')}, replyTo=${lastSent.replyToMessageId}`
    );
  }

  ok(`[${label}] 无 pageerror`, pageErrors.length === 0, pageErrors.join('; '));
  await ctx.close();
}

await runScenario('desktop-light', { viewport: { width: 1440, height: 900 }, isMobile: false, theme: 'light', capturePrefix: 'desktop-light' });
await runScenario('desktop-dark', { viewport: { width: 1440, height: 900 }, isMobile: false, theme: 'dark', capturePrefix: 'desktop-dark' });
await runScenario('mobile-light', { viewport: { width: 390, height: 844 }, isMobile: true, theme: 'light', capturePrefix: 'mobile-light' });
await runScenario('mobile-dark', { viewport: { width: 390, height: 844 }, isMobile: true, theme: 'dark', capturePrefix: 'mobile-dark' });

await browser.close();
console.log(`\nSummary: ${failures === 0 ? 'ALL PASS' : failures + ' FAILED'}`);
process.exit(failures === 0 ? 0 : 1);
