#!/usr/bin/env node
// _social-layout-dump.mjs — 布局结构快照：body 直接子件的 rect + 社交态下的主面板结构。
import { mkdirSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { loadPlaywright, launchBrowser, createSession } from '../scripts/lib/visual-harness.mjs';

const argv = process.argv.slice(2);
const valOf = (f, d = null) => { const i = argv.indexOf(f); return i >= 0 && argv[i + 1] ? argv[i + 1] : d; };
const OUT = valOf('--out', 'D:/stand-tmp/stand-social-parity-fix');
const WIDTH = Number(valOf('--width', '1280'));
mkdirSync(OUT, { recursive: true });

const FIXED = new Date(2026, 10, 6, 9, 0, 0).getTime();
const iso = (ms) => new Date(ms).toISOString();
const FRIEND1 = { userId: 'u-1', neblinkId: 'f1', name: 'Alice', avatarUrl: '', remark: null, since: iso(FIXED - 86400000) };
const MSGS_C1 = Array.from({ length: 12 }, (_, i) => ({
  id: 100 + i, senderId: i % 2 ? 'me' : 'u-1', kind: 'text', body: `Alice message #${i + 1}`, createdAt: iso(FIXED - (12 - i) * 60000),
}));
const CONVS = [{ conversationId: 'c1', friend: FRIEND1, lastMessage: MSGS_C1[11], unreadCount: 0 }];
const API_STUBS = {
  '/api/conversations': { status: 200, body: CONVS },
  '/api/conversations/c1/messages': { status: 200, body: MSGS_C1 },
  '/api/friends': { status: 200, body: { friends: [FRIEND1], incoming: [], outgoing: [] } },
  '/api/groups': { status: 200, body: [] },
  '/api/groups/invites': { status: 200, body: { incoming: [] } },
  '/api/neblink/status': { status: 200, body: { loggedIn: true, relay: { available: true }, device: { id: 'self-1', name: 'Local PC', platform: 'windows' }, peers: [] } },
  '/api/dropbox/send': { status: 200, body: { ok: true, id: 'drop-1' } },
  '/api/dropbox/upload': { status: 200, body: { ok: true, id: 'drop-up-1' } },
};

const pw = loadPlaywright();
const { browser } = await launchBrowser(pw.mod);
const session = await createSession(browser, { width: WIDTH, height: 800, clock: FIXED, apiStubs: API_STUBS });
await session.boot({ config: { llm: { providers: {} }, features: { friends: true } } });
const { page } = session;
await page.waitForTimeout(400);

const dumpOnce = () => page.evaluate(() => {
  const rect = (el) => { const b = el.getBoundingClientRect(); return { l: Math.round(b.left), w: Math.round(b.width), r: Math.round(b.right), h: Math.round(b.height) }; };
  const walk = (el, d) => {
    if (d > 2) return [];
    return [...el.children].map((c) => ({
      tag: c.tagName.toLowerCase() + (c.id ? '#' + c.id : '') + (typeof c.className === 'string' && c.className ? '.' + c.className.trim().split(/\s+/).slice(0, 3).join('.') : ''),
      r: rect(c), vis: getComputedStyle(c).visibility, disp: getComputedStyle(c).display,
      kids: d < 2 ? walk(c, d + 1) : [],
    }));
  };
  return {
    bodyClass: document.body.className,
    body: rect(document.body),
    splitRow: [...document.body.children].map((c) => ({
      tag: c.tagName.toLowerCase() + (c.id ? '#' + c.id : '') + (typeof c.className === 'string' && c.className ? '.' + c.className.trim().split(/\s+/).slice(0, 2).join('.') : ''),
      r: rect(c), disp: getComputedStyle(c).display, vis: getComputedStyle(c).visibility,
    })),
    mainKids: document.getElementById('main') ? walk(document.getElementById('main'), 0) : [],
    headerKids: document.getElementById('header') ? walk(document.getElementById('header'), 0) : [],
  };
});

const a0 = await dumpOnce();
await page.click('#messages-btn');
await page.waitForTimeout(400);
const a1 = await dumpOnce();
await page.click('#fm-conversations .fm-conv-row[data-conversation-id="c1"]');
await page.waitForTimeout(700);
const a2 = await dumpOnce();
await page.screenshot({ path: join(OUT, 'layout-social-open.png') });

writeFileSync(join(OUT, `layout-dump-${WIDTH}.json`), JSON.stringify({ a0, a1, a2 }, null, 1));
console.log('main rect before panel:', JSON.stringify(a0.splitRow.find((x) => x.tag.includes('#main'))));
console.log('sidebar before panel:', JSON.stringify(a0.splitRow.find((x) => x.tag.includes('#sidebar'))));
console.log('after panel:', JSON.stringify(a1.splitRow));
console.log('after conv open:', JSON.stringify(a2.splitRow));
console.log('mainKids(conv open):', JSON.stringify(a2.mainKids, null, 1));
await browser.close();
