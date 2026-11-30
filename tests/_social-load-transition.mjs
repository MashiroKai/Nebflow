#!/usr/bin/env node
// _social-load-transition.mjs — 打开对话后 50ms 采样：加载中 vs 加载完成，谁在变宽。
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
await page.click('#messages-btn');
await page.waitForTimeout(400);

await page.evaluate(() => {
  const REC = { samples: [], t0: performance.now() };
  /** @type {any} */ (window).__rec = REC;
  const rect = (el) => { if (!el) return null; const b = el.getBoundingClientRect(); return { l: +b.left.toFixed(1), w: +b.width.toFixed(1) }; };
  const sample = () => {
    const flow = document.querySelector('.fm-modal-main > .fm-flow');
    const bar = document.querySelector('.fm-modal-main > .fm-input-bar');
    const status = document.querySelector('.fm-flow-status');
    const rows = document.querySelectorAll('.fm-flow > *');
    const avatar = document.querySelector('.fm-input-bar .fm-ai-avatar, .fm-input-bar .fm-avatar, .fm-input-bar img, .fm-input-bar canvas');
    const input = document.querySelector('.fm-input-bar .fm-input, .fm-input-bar textarea');
    const s = {
      t: +(performance.now() - REC.t0).toFixed(1),
      flow: rect(flow), bar: rect(bar),
      status: status ? (status.className + ':' + status.textContent.trim().slice(0, 12)) : null,
      kids: rows.length,
      kid0: rows[0] ? (rows[0].className + ' ' + JSON.stringify(rect(rows[0]))).slice(0, 80) : null,
      kidW: [...rows].map((k) => rect(k)),
      barKids: bar ? [...bar.children].map((k) => k.tagName.toLowerCase() + '.' + String(k.className).split(/\s+/).slice(0, 2).join('.') + ' ' + JSON.stringify(rect(k))) : null,
      barPad: bar ? getComputedStyle(bar).paddingLeft + '/' + getComputedStyle(bar).paddingRight : null,
      inputPadL: input ? getComputedStyle(input).paddingLeft : null,
      avatar: avatar ? rect(avatar) : null,
    };
    REC.samples.push(s);
    if (REC.samples.length < 80) setTimeout(sample, 50);
  };
  sample();
});

await page.click('#fm-conversations .fm-conv-row[data-conversation-id="c1"]');
await page.waitForTimeout(2600);
const rec = await page.evaluate(() => window.__rec);
writeFileSync(join(OUT, 'load-transition-1280.json'), JSON.stringify(rec, null, 1));
for (const s of rec.samples) {
  console.log(`t=${s.t} flow=${JSON.stringify(s.flow)} bar=${JSON.stringify(s.bar)} status=${s.status} kids=${s.kids} avatar=${JSON.stringify(s.avatar)}`);
}
console.log('WROTE load-transition-1280.json');
await browser.close();
