#!/usr/bin/env node
// _record-parity-webm.mjs — 真实 Playwright 录屏（recordVideo → .webm，Chromium 硬件编码器）。
// 产出两段：
//   A social-open-after.webm  — 修后：打开社交窗 + Alice↔长名Bob 切换全程（宽度稳定性目检）
//   B attach-flow.webm        — 附件全流程：主会话粘贴→chip→发送→文件卡+footer；社交粘贴→
//                               pending chip→✕移除→纸夹重选→发送→上传→文件卡+footer
// 用法：node tests/_record-parity-webm.mjs --out D:/stand-tmp/stand-social-parity-fix
import { mkdirSync, writeFileSync, copyFileSync, rmSync } from 'node:fs';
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
  // 真实上传/发送契约（attachUpload.uploadOne 要求 data.ok===true + attachmentId；
  // friendsApi.sendFriendMessage = POST /api/friends/<uid>/messages）
  '/api/attachments': { status: 200, body: { ok: true, attachmentId: 'att-rec-1' } },
  '/api/friends/u-1/messages': { status: 200, body: { messageId: 300 } },
};

// 真实 PDF 字节（最小 %PDF-1.4 头）——走真实 File/MIME 判定，不靠假数据形状
const PDF_BYTES = '%PDF-1.4\n1 0 obj<</Type/Catalog/Pages 2 0 R>>endobj\n2 0 obj<</Type/Pages/Kids[3 0 R]/Count 1>>endobj\n3 0 obj<</Type/Page/Parent 2 0 R/MediaBox[0 0 612 792]>>endobj\nxref\n0 4\ntrailer<</Size 4/Root 1 0 R>>\n%%EOF';
const makePdfFile = (name) => `(() => {
  const bytes = new TextEncoder().encode(${JSON.stringify(PDF_BYTES)});
  return new File([bytes], ${JSON.stringify(name)}, { type: 'application/pdf' });
})()`;

const pasteInto = (page, selector, fileName) => page.evaluate(({ selector, fileExpr }) => {
  const input = document.querySelector(selector);
  if (!input) return { error: 'no input ' + selector };
  // eslint-disable-next-line no-new-func
  const file = new Function('return ' + fileExpr)();
  const dt = new DataTransfer();
  dt.items.add(file);
  input.dispatchEvent(new ClipboardEvent('paste', { bubbles: true, cancelable: true, clipboardData: dt }));
  return { ok: true, name: file.name };
}, { selector, fileExpr: makePdfFile(fileName) });

const pw = loadPlaywright();
const { browser } = await launchBrowser(pw.mod);

const newVideoPage = async (videoDir) => {
  const ctx = await browser.newContext({
    viewport: { width: WIDTH, height: 800 }, deviceScaleFactor: 1, colorScheme: 'dark',
    locale: 'zh-CN', timezoneId: 'Asia/Shanghai', reducedMotion: 'reduce',
    recordVideo: { dir: videoDir, size: { width: WIDTH, height: 800 } },
  });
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
  await page.goto('http://127.0.0.1/', { waitUntil: 'domcontentloaded' });
  await page.waitForFunction(() => window.__wsMock, null, { timeout: 20000 });
  await page.evaluate(() => { const ws = window.__wsMock; ws.readyState = 1; ws.onopen && ws.onopen(); });
  await page.waitForTimeout(250);
  const emit = (o) => page.evaluate((f) => window.__wsMock.onmessage({ data: JSON.stringify(f) }), o);
  await emit({ type: 'sessionList', sessionId: 'visual-root', activeId: 'visual-root', folders: [], sessions: [{ id: 'visual-root', name: 'Nebula', agentName: 'Nebula' }] });
  await emit({ type: 'configData', config: JSON.stringify({ llm: { providers: {} }, features: { friends: true } }), configured: true, onboarding: 'done' });
  await emit({ type: 'historyPage', sessionId: 'visual-root', messages: [], hasMore: false, offset: 0 });
  await page.waitForTimeout(800);
  return { ctx, page };
};

const saveVideo = async (ctx, page, finalName) => {
  const video = page.video();
  await ctx.close();
  const raw = await video.path();
  const dest = join(OUT, finalName);
  copyFileSync(raw, dest);
  rmSync(raw, { force: true });
  return dest;
};

// ── 录屏 A：修后打开社交对话 + 对话切换（宽度稳定性）────────────────────────────
if (!valOf('--only')) {
  const { ctx, page } = await newVideoPage(join(OUT, '_vidA'));
  await page.click('#messages-btn', { noWaitAfter: true });
  await page.waitForTimeout(900);
  await page.click('#fm-conversations .fm-conv-row[data-conversation-id="c1"]', { noWaitAfter: true });
  await page.waitForTimeout(1200);
  await page.click('#fm-conversations .fm-conv-row[data-conversation-id="c2"]', { noWaitAfter: true });
  await page.waitForTimeout(1000);
  await page.click('#fm-conversations .fm-conv-row[data-conversation-id="c1"]', { noWaitAfter: true });
  await page.waitForTimeout(800);
  const dest = await saveVideo(ctx, page, 'social-open-after.webm');
  console.log('VIDEO A →', dest);
}

// ── 录屏 B：附件全流程 主会话 vs 社交 ──────────────────────────────────────────
{
  const { ctx, page } = await newVideoPage(join(OUT, '_vidB'));
  // 主会话：粘贴 PDF → chip（#attachment-preview）→ 输入文字 → 发送 → 文件卡 + footer
  await page.waitForSelector('#input', { state: 'visible', timeout: 15000 });
  const r1 = await pasteInto(page, '#input', 'quarterly-report.pdf');
  console.log('main paste:', JSON.stringify(r1));
  await page.waitForTimeout(500);
  const chipMain = await page.evaluate(() => {
    const strip = document.getElementById('attachment-preview');
    return { chips: strip ? strip.children.length : -1, text: strip ? strip.textContent.slice(0, 60) : '' };
  });
  console.log('main chip:', JSON.stringify(chipMain));
  await page.fill('#input', '这份是报告，请查收。');
  await page.waitForTimeout(300);
  await page.click('#send-btn');
  await page.waitForTimeout(400);
  const mainSent = await page.evaluate(() => ({
    mediaRow: !!document.querySelector('#chat .row.user-media .file-card'),
    bubble: !!document.querySelector('#chat .row.user .bubble'),
    footer: !!document.querySelector('#chat .row.user .duration-badge, #chat .row.user .msg-meta, #chat .row.user [class*="footer"]'),
  }));
  console.log('main sent state:', JSON.stringify(mainSent));
  await page.waitForTimeout(1500);

  // 社交：打开对话 → 粘贴 → pending chip → ✕ 移除 → 纸夹重选 → 发送 → 文件卡 + footer
  await page.click('#messages-btn', { noWaitAfter: true });
  await page.waitForTimeout(500);
  await page.click('#fm-conversations .fm-conv-row[data-conversation-id="c1"]', { noWaitAfter: true });
  await page.waitForTimeout(900);
  const r2 = await pasteInto(page, '.fm-input-bar .fm-input', 'social-memo.pdf');
  console.log('social paste:', JSON.stringify(r2));
  await page.waitForTimeout(500);
  const chipSocial1 = await page.evaluate(() => {
    const strip = document.querySelector('.fm-input-bar .fm-att-strip');
    return { chips: strip ? strip.children.length : -1, text: strip ? strip.textContent.slice(0, 60) : '' };
  });
  console.log('social pending chip:', JSON.stringify(chipSocial1));
  // ✕ 移除（真实点击 chip 上的移除键）
  await page.click('.fm-input-bar .fm-att-strip .att-remove');
  await page.waitForTimeout(400);
  const chipSocial2 = await page.evaluate(() => {
    const strip = document.querySelector('.fm-input-bar .fm-att-strip');
    return { chips: strip ? strip.children.length : -1 };
  });
  console.log('social after remove:', JSON.stringify(chipSocial2));
  // 纸夹真实选择（setInputFiles → 真实 change 事件通道）
  const tmpPdf = join(OUT, '_input-social-memo.pdf');
  writeFileSync(tmpPdf, PDF_BYTES, 'latin1');
  await page.setInputFiles('.fm-input-bar input[type="file"]', tmpPdf);
  await page.waitForTimeout(500);
  const chipSocial3 = await page.evaluate(() => {
    const strip = document.querySelector('.fm-input-bar .fm-att-strip');
    return { chips: strip ? strip.children.length : -1, text: strip ? strip.textContent.slice(0, 60) : '' };
  });
  console.log('social re-added chip:', JSON.stringify(chipSocial3));
  await page.fill('.fm-input-bar .fm-input', '这份是社交侧发的报告。');
  await page.waitForTimeout(300);
  await page.click('.fm-input-bar .fm-send-btn');
  await page.waitForTimeout(600);
  // 服务端权威回显（真实通道形态：ws friend_event / message_new——MockWS 不自动应答，
  // 由 harness 按服务端语义补发 echo，与 boot 帧同一契约）
  await page.evaluate((fixed) => {
    window.__wsMock.onmessage({ data: JSON.stringify({
      type: 'friend_event', event: 'message_new', conversationId: 'c1', messageId: 300,
      senderId: 'me', kind: 'file', body: '这份是社交侧发的报告。',
      createdAt: new Date(fixed).toISOString(),
      attachments: [{ id: 'att-rec-1', name: 'social-memo.pdf', size: 413, state: 'ready', mime: 'application/pdf' }],
    }) });
  }, FIXED);
  await page.waitForTimeout(400);
  const fmSent = await page.evaluate(() => ({
    fileCard: !!document.querySelector('.fm-flow .file-card'),
    outMsg: !!document.querySelector('.fm-flow .fm-msg.out'),
    footer: !!document.querySelector('.fm-flow .fm-msg-meta, .fm-flow .fm-msg-actions'),
    stripLeft: (() => { const s = document.querySelector('.fm-input-bar .fm-att-strip'); return s ? s.children.length : -1; })(),
  }));
  console.log('social sent state:', JSON.stringify(fmSent));
  await page.waitForTimeout(2000);
  rmSync(tmpPdf, { force: true });
  const dest = await saveVideo(ctx, page, 'attach-flow.webm');
  console.log('VIDEO B →', dest);
}

await browser.close();
console.log('DONE');
