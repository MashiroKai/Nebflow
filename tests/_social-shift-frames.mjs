#!/usr/bin/env node
// _social-shift-frames.mjs — 逐帧画面捕获（CDP screencast），用于目检「打开社交对话」瞬间。
// 用法：node tests/_social-shift-frames.mjs --tag before --out D:/stand-tmp/stand-social-parity-fix/frames-before
import { mkdirSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { loadPlaywright, launchBrowser, createSession } from '../scripts/lib/visual-harness.mjs';

const argv = process.argv.slice(2);
const valOf = (f, d = null) => { const i = argv.indexOf(f); return i >= 0 && argv[i + 1] ? argv[i + 1] : d; };
const TAG = valOf('--tag', 'before');
const OUT = valOf('--out', `D:/stand-tmp/stand-social-parity-fix/frames-${TAG}`);
const WIDTH = Number(valOf('--width', '1280'));
mkdirSync(OUT, { recursive: true });

const FIXED = new Date(2026, 10, 6, 9, 0, 0).getTime();
const iso = (ms) => new Date(ms).toISOString();
const FRIEND1 = { userId: 'u-1', neblinkId: 'f1', name: 'Alice', avatarUrl: '', remark: null, since: iso(FIXED - 86400000) };
const FRIEND2 = { userId: 'u-2', neblinkId: 'f2', name: 'Bob With A Very Long Display Name For Header Stability Check', avatarUrl: '', remark: null, since: iso(FIXED - 86400000) };
const MSGS_C1 = Array.from({ length: 12 }, (_, i) => ({
  id: 100 + i, senderId: i % 2 ? 'me' : 'u-1', kind: 'text', body: `Alice message #${i + 1}`, createdAt: iso(FIXED - (12 - i) * 60000),
}));
const CONVS = [
  { conversationId: 'c1', friend: FRIEND1, lastMessage: MSGS_C1[11], unreadCount: 0 },
  { conversationId: 'c2', friend: FRIEND2, lastMessage: { id: 201, senderId: 'u-2', kind: 'text', body: 'Hello from Bob!', createdAt: iso(FIXED - 30000) }, unreadCount: 0 },
];
const API_STUBS = {
  '/api/conversations': { status: 200, body: CONVS },
  '/api/conversations/c1/messages': { status: 200, body: MSGS_C1 },
  '/api/conversations/c2/messages': { status: 200, body: [{ id: 201, senderId: 'u-2', kind: 'text', body: 'Hello from Bob!', createdAt: iso(FIXED - 30000) }] },
  '/api/friends': { status: 200, body: { friends: [FRIEND1, FRIEND2], incoming: [], outgoing: [] } },
  '/api/groups': { status: 200, body: [] },
  '/api/groups/invites': { status: 200, body: { incoming: [] } },
  '/api/neblink/status': { status: 200, body: { loggedIn: true, relay: { available: true }, device: { id: 'self-1', name: 'Local PC', platform: 'windows' }, peers: [] } },
  '/api/dropbox/send': { status: 200, body: { ok: true, id: 'drop-1' } },
  '/api/dropbox/upload': { status: 200, body: { ok: true, id: 'drop-up-1' } },
};

const pw = loadPlaywright();
const { browser } = await launchBrowser(pw.mod);
const ctx = await browser.newContext({ viewport: { width: WIDTH, height: 800 }, deviceScaleFactor: 1, colorScheme: 'dark', locale: 'zh-CN', timezoneId: 'Asia/Shanghai', reducedMotion: 'reduce' });
const page = await ctx.newPage();
const session = { page };
await page.addInitScript((cfg) => {
  try { localStorage.setItem('nebflow_token', 'visual-baseline-token'); localStorage.setItem('nebflow_locale', cfg.locale); } catch { /* ignore */ }
  const RealDate = Date;
  class FakeDate extends RealDate {
    constructor(...a) { if (!a.length) super(cfg.clock); else super(...a); }
    static now() { return cfg.clock; }
  }
  window.Date = FakeDate;
  class MockWS {
    static CONNECTING = 0; static OPEN = 1; static CLOSING = 2; static CLOSED = 3;
    constructor(u) { this.url = u; this.readyState = 0; window.__wsMock = this; }
    send(d) { try { (window.__wsSent ||= []).push(JSON.parse(d)); } catch { /* ignore */ } }
    close() { this.readyState = 3; }
    onopen = null; onmessage = null; onclose = null; onerror = null;
  }
  Object.defineProperty(window, 'WebSocket', { value: MockWS });
}, { locale: 'zh-CN', clock: FIXED });

const { readFileSync } = await import('node:fs');
const { extname, normalize } = await import('node:path');
const { webRoot } = await import('../scripts/lib/visual-harness.mjs');
const MIME = { '.html': 'text/html', '.js': 'text/javascript', '.mjs': 'text/javascript', '.css': 'text/css', '.svg': 'image/svg+xml', '.png': 'image/png', '.jpg': 'image/jpeg', '.json': 'application/json', '.woff': 'font/woff', '.woff2': 'font/woff2', '.ttf': 'font/ttf' };
await page.route('**/*', (route) => {
  const url = new URL(route.request().url());
  let p = decodeURIComponent(url.pathname);
  if (p === '/') p = '/index.html';
  for (const k of Object.keys(API_STUBS)) {
    if (p === k || p.startsWith(k + '/') || p.startsWith(k + '?')) {
      return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(API_STUBS[k].body) });
    }
  }
  if (p.startsWith('/api/')) return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
  const fp = normalize(join(webRoot(), p.replace(/^\/+/, '')));
  try { return route.fulfill({ status: 200, contentType: MIME[extname(fp)] || 'application/octet-stream', body: readFileSync(fp) }); }
  catch { return route.fulfill({ status: 404, body: '' }); }
});

// CDP screencast every frame
const cdp = await ctx.newCDPSession(page);
const frames = [];
let cap = false;
cdp.on('Page.screencastFrame', async ({ data, sessionId, metadata }) => {
  if (cap) {
    const idx = String(frames.length).padStart(4, '0');
    const fp = join(OUT, `f${idx}.png`);
    writeFileSync(fp, Buffer.from(data, 'base64'));
    frames.push({ fp, ts: metadata.timestamp });
  }
  try { await cdp.send('Page.screencastFrameAck', { sessionId }); } catch { /* ignore */ }
});

await page.goto('http://127.0.0.1/', { waitUntil: 'domcontentloaded' });
await page.waitForFunction(() => window.__wsMock, null, { timeout: 20000 });

// 用 visual-harness 的 boot 帧序列（同一产品初始化契约）
const bootFrames = async () => {
  await page.evaluate(() => { const ws = window.__wsMock; ws.readyState = 1; ws.onopen && ws.onopen(); });
  await page.waitForTimeout(250);
  const emit = (o) => page.evaluate((f) => window.__wsMock.onmessage({ data: JSON.stringify(f) }), o);
  await emit({ type: 'sessionList', sessionId: 'visual-root', activeId: 'visual-root', folders: [], sessions: [{ id: 'visual-root', name: 'Nebula', agentName: 'Nebula' }] });
  await emit({ type: 'configData', config: JSON.stringify({ llm: { providers: {} }, features: { friends: true } }), configured: true, onboarding: 'done' });
  await emit({ type: 'historyPage', sessionId: 'visual-root', messages: [], hasMore: false, offset: 0 });
};
await bootFrames();
await page.waitForTimeout(800);

await cdp.send('Page.startScreencast', { format: 'png', everyNthFrame: 1 });
await page.waitForTimeout(200);
cap = true;
await page.click('#messages-btn', { noWaitAfter: true });
await page.waitForTimeout(600);
await page.click('#fm-conversations .fm-conv-row[data-conversation-id="c1"]', { noWaitAfter: true });
await page.waitForTimeout(1200);
cap = false;
try { await cdp.send('Page.stopScreencast'); } catch { /* ignore */ }
writeFileSync(join(OUT, 'frames.json'), JSON.stringify(frames, null, 1));
console.log(`frames=${frames.length} dir=${OUT}`);
await browser.close();
