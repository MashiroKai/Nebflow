import { loadPlaywright, launchBrowser, createSession } from '../scripts/lib/visual-harness.mjs';
const FIXED = new Date(2026, 10, 6, 9, 0, 0).getTime();
const iso = (ms) => new Date(ms).toISOString();
const FRIEND1 = { userId: 'u-1', neblinkId: 'f1', name: 'Alice', avatarUrl: '', remark: null, since: iso(FIXED - 86400000) };
const MSGS_C1 = [
  { id: 100, senderId: 'u-1', kind: 'text', body: '收到。', createdAt: iso(FIXED - 120000) },
  { id: 102, senderId: 'me', kind: 'text', body: '这份是报告。', createdAt: iso(FIXED - 30000) },
];
const API_STUBS = {
  '/api/conversations': { status: 200, body: [{ conversationId: 'c1', friend: FRIEND1, lastMessage: MSGS_C1[1], unreadCount: 0 }] },
  '/api/conversations/c1/messages': { status: 200, body: MSGS_C1 },
  '/api/friends': { status: 200, body: { friends: [FRIEND1], incoming: [], outgoing: [] } },
  '/api/groups': { status: 200, body: [] },
  '/api/groups/invites': { status: 200, body: { incoming: [] } },
  '/api/neblink/status': { status: 200, body: { loggedIn: true, relay: { available: true }, device: { id: 'self-1', name: 'PC', platform: 'windows' }, peers: [] } },
};
const pw = loadPlaywright();
const { browser } = await launchBrowser(pw.mod);
const session = await createSession(browser, { width: 1280, height: 800, clock: FIXED, apiStubs: API_STUBS });
await session.boot({ config: { llm: { providers: {} }, features: { friends: true } } });
const { page } = session;
await page.waitForTimeout(300);
await page.click('#messages-btn');
await page.waitForTimeout(300);
await page.click('#fm-conversations .fm-conv-row[data-conversation-id="c1"]');
await page.waitForTimeout(700);
const out = await page.evaluate(async (fixed) => {
  const { createMsgFooterBadge } = await import('/js/chat/durationBadges.js');
  const describe = (el) => el ? [...el.children].map((c) => c.className + (c.textContent ? ':' + c.textContent.trim().slice(0, 14) : '')) : null;
  const fmFoot = document.querySelector('.fm-flow .fm-msg.out .fm-msg-meta');
  const fmFootIn = document.querySelector('.fm-flow .fm-msg:not(.out) .fm-msg-meta');
  const mainFoot = createMsgFooterBadge(fixed, 'x');
  return { fmOut: describe(fmFoot), fmIn: describe(fmFootIn), main: describe(mainFoot) };
}, FIXED);
console.log(JSON.stringify(out, null, 1));
await browser.close();
