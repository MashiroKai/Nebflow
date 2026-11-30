#!/usr/bin/env node
// _strip-clear-probe.mjs — 发送后预发送条收口探针：发送→上传成功→clearPendingFiles→strip 清空。
import { loadPlaywright, launchBrowser, createSession } from '../scripts/lib/visual-harness.mjs';

const FIXED = new Date(2026, 10, 6, 9, 0, 0).getTime();
const iso = (ms) => new Date(ms).toISOString();
const FRIEND1 = { userId: 'u-1', neblinkId: 'f1', name: 'Alice', avatarUrl: '', remark: null, since: iso(FIXED - 86400000) };
const MSGS_C1 = [{ id: 100, senderId: 'u-1', kind: 'text', body: 'hi', createdAt: iso(FIXED - 60000) }];
const API_STUBS = {
  '/api/conversations': { status: 200, body: [{ conversationId: 'c1', friend: FRIEND1, lastMessage: MSGS_C1[0], unreadCount: 0 }] },
  '/api/conversations/c1/messages': { status: 200, body: MSGS_C1 },
  '/api/friends': { status: 200, body: { friends: [FRIEND1], incoming: [], outgoing: [] } },
  '/api/groups': { status: 200, body: [] },
  '/api/groups/invites': { status: 200, body: { incoming: [] } },
  '/api/neblink/status': { status: 200, body: { loggedIn: true, relay: { available: true }, device: { id: 'self-1', name: 'Local PC', platform: 'windows' }, peers: [] } },
  '/api/dropbox/send': { status: 200, body: { ok: true, id: 'drop-1' } },
  '/api/dropbox/upload': { status: 200, body: { ok: true, id: 'drop-up-1' } },
  '/api/attachments': { status: 200, body: { ok: true, attachmentId: 'att-probe-1' } },
};

const pw = loadPlaywright();
const { browser } = await launchBrowser(pw.mod);
const session = await createSession(browser, { width: 1280, height: 800, clock: FIXED, apiStubs: API_STUBS });
await session.boot({ config: { llm: { providers: {} }, features: { friends: true } } });
const { page } = session;
page.on('request', (r) => { const u = r.url(); if (u.includes('/api/')) console.log('REQ', r.method(), u.replace('http://127.0.0.1', '')); });
page.on('response', async (r) => { const u = r.url(); if (u.includes('/api/')) console.log('RES', r.status(), u.replace('http://127.0.0.1', ''), (await r.text()).slice(0, 80)); });
page.on('console', (m) => { if (m.type() === 'error' || m.type() === 'warning') console.log('CONSOLE', m.type(), m.text().slice(0, 160)); });
await page.waitForTimeout(400);
await page.click('#messages-btn');
await page.waitForTimeout(300);
await page.click('#fm-conversations .fm-conv-row[data-conversation-id="c1"]');
await page.waitForTimeout(700);

const readStrip = () => page.evaluate(() => {
  const s = document.querySelector('.fm-input-bar .fm-att-strip');
  return s ? s.children.length : -1;
});
await page.evaluate(() => {
  const input = document.querySelector('.fm-input-bar .fm-input');
  const dt = new DataTransfer();
  dt.items.add(new File([new TextEncoder().encode('%PDF-1.4 test')], 'probe.pdf', { type: 'application/pdf' }));
  input.dispatchEvent(new ClipboardEvent('paste', { bubbles: true, cancelable: true, clipboardData: dt }));
});
await page.waitForTimeout(400);
console.log('chip after paste =', await readStrip());
await page.click('.fm-input-bar .fm-send-btn');
let prev = 0;
for (const ms of [200, 400, 800, 1500, 3000]) {
  await page.waitForTimeout(ms - prev);
  prev = ms;
  const st = await page.evaluate(() => ({
    strip: (() => { const s = document.querySelector('.fm-input-bar .fm-att-strip'); return s ? s.children.length : -1; })(),
    toast: document.querySelector('.fm-toast, .toast, [class*="toast"]')?.textContent || '',
    outMsgs: document.querySelectorAll('.fm-flow .fm-msg.out').length,
    fileCards: document.querySelectorAll('.fm-flow .file-card').length,
    uploadCards: document.querySelectorAll('.fm-flow [data-upload-id]').length,
    wsSent: (window.__wsSent || []).map((f) => f.type),
  }));
  console.log(`t≈${ms}ms`, JSON.stringify(st));
}
await browser.close();
