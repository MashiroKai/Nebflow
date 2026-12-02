#!/usr/bin/env node
// unify-composer-social-jump.spec.mjs — 社交对话切换零跳动 + 三处输入框行为统一 E2E 回归测试
// 用法：
//   node tests/unify-composer-social-jump.spec.mjs
//   node tests/unify-composer-social-jump.spec.mjs --record D:/stand-tmp/stand-composer-unify-fix

import { mkdirSync, copyFileSync, existsSync, writeFileSync, rmSync } from 'node:fs';
import { join } from 'node:path';
import { execFileSync } from 'node:child_process';
import {
  loadPlaywright, launchBrowser, createSession,
} from '../scripts/lib/visual-harness.mjs';

const argv = process.argv.slice(2);
const valOf = (f, d = null) => { const i = argv.indexOf(f); return i >= 0 && argv[i + 1] ? argv[i + 1] : d; };
const RECORD_DIR = valOf('--record', null);
if (RECORD_DIR) mkdirSync(RECORD_DIR, { recursive: true });

let checks = 0;
let failures = 0;
const ok = (name, cond, extra = '') => {
  checks++;
  console.log(`${cond ? 'PASS' : 'FAIL'}  ${name}${extra ? '  — ' + extra : ''}`);
  if (!cond) failures++;
};

const FIXED = new Date(2026, 10, 6, 9, 0, 0).getTime();
const iso = (ms) => new Date(ms).toISOString();
const FRIEND1 = { userId: 'u-1', neblinkId: 'f1', name: 'Alice', avatarUrl: '', remark: null, since: iso(FIXED - 86400000) };
const FRIEND2 = { userId: 'u-2', neblinkId: 'f2', name: 'Bob With A Very Long Display Name For Header Stability Check', avatarUrl: '', remark: null, since: iso(FIXED - 86400000) };
const DEVICE1 = { deviceId: 'dev-peer-1', name: 'MacBook Pro Studio', platform: 'macos', online: true, userDescription: 'Workstation' };
const MSGS_C1 = Array.from({ length: 12 }, (_, i) => ({
  id: 100 + i, senderId: i % 2 ? 'me' : 'u-1', kind: 'text', body: `Alice message #${i + 1}`, createdAt: iso(FIXED - (12 - i) * 60000),
}));
const CONVS = [
  { conversationId: 'c1', friend: FRIEND1, lastMessage: MSGS_C1[MSGS_C1.length - 1], unreadCount: 0 },
  { conversationId: 'c2', friend: FRIEND2, lastMessage: { id: 201, senderId: 'u-2', kind: 'text', body: 'Hello from Bob!', createdAt: iso(FIXED - 30000) }, unreadCount: 0 },
];

const API_STUBS = {
  '/api/conversations': { status: 200, body: CONVS },
  '/api/conversations/c1/messages': { status: 200, body: MSGS_C1 },
  '/api/conversations/c2/messages': { status: 200, body: [CONVS[1].lastMessage] },
  '/api/friends': { status: 200, body: { friends: [FRIEND1, FRIEND2], incoming: [], outgoing: [] } },
  '/api/groups': { status: 200, body: [] },
  '/api/groups/invites': { status: 200, body: { incoming: [] } },
  '/api/neblink/status': {
    status: 200,
    body: {
      loggedIn: true,
      relay: { available: true },
      device: { id: 'self-1', name: 'Local PC', platform: 'windows' },
      peers: [DEVICE1],
    },
  },
  '/api/dropbox/send': { status: 200, body: { ok: true, id: 'drop-1' } },
  '/api/dropbox/upload': { status: 200, body: { ok: true, id: 'drop-up-1' } },
};

const pw = loadPlaywright();
const { browser } = await launchBrowser(pw.mod);

try {
  // 1. ── 几何稳定性断言（1024px 窄桌面档 + 1280px 常规档）────────────────────────
  for (const width of [1024, 1280]) {
    const session = await createSession(browser, {
      width, height: 800, clock: FIXED, apiStubs: API_STUBS,
    });
    await session.boot({ config: { llm: { providers: {} }, features: { friends: true } } });
    const { page } = session;
    await page.waitForTimeout(300);
    await page.click('#messages-btn');
    await page.waitForTimeout(250);

    const measure = () => page.evaluate(() => {
      const r = (s) => {
        const el = document.querySelector(s);
        if (!el) return null;
        const b = el.getBoundingClientRect();
        return { x: +b.x.toFixed(1), y: +b.y.toFixed(1), w: +b.width.toFixed(1), h: +b.height.toFixed(1), right: +b.right.toFixed(1) };
      };
      return {
        scrollY: window.scrollY,
        docTop: document.documentElement.scrollTop,
        main: r('#main'),
        hdr: r('#header'),
        hCenter: r('#header .header-center'),
        hLeft: r('#header .header-left'),
        hRight: r('#header .header-right'),
        modal: r('.fm-modal'),
        bar: r('.fm-input-bar') || r('#input-bar'),
      };
    });

    const m0 = await measure();
    await page.click('#fm-conversations .fm-conv-row[data-conversation-id="c1"]');
    await page.waitForTimeout(250);
    const m1 = await measure();
    await page.click('#fm-conversations .fm-conv-row[data-conversation-id="c2"]');
    await page.waitForTimeout(250);
    const m2 = await measure();

    const sameBox = (a, b) => a && b && Math.abs(a.x - b.x) <= 1 && Math.abs(a.y - b.y) <= 1 && Math.abs(a.w - b.w) <= 1 && Math.abs(a.h - b.h) <= 1;
    ok(`[${width}] #main box stable (Agent -> c1 -> c2)`, sameBox(m0.main, m1.main) && sameBox(m1.main, m2.main));
    ok(`[${width}] #header box stable (Agent -> c1 -> c2)`, sameBox(m0.hdr, m1.hdr) && sameBox(m1.hdr, m2.hdr));
    ok(`[${width}] .fm-modal fills #main stably (c1 -> c2)`, sameBox(m1.modal, m2.modal) && sameBox(m1.modal, m1.main));
    ok(`[${width}] .fm-input-bar box stable (c1 -> c2)`, sameBox(m1.bar, m2.bar));
    ok(`[${width}] long-name header-center stays inside #header`,
      m2.hCenter.x >= m2.hdr.x && m2.hCenter.right <= m2.hdr.right,
      `hCenter=[${m2.hCenter.x}..${m2.hCenter.right}] hdr=[${m2.hdr.x}..${m2.hdr.right}]`);
    ok(`[${width}] long-name header-center does not overlap left/right`,
      m2.hCenter.x >= m2.hLeft.right - 1 && m2.hCenter.right <= m2.hRight.x + 1,
      `left.right=${m2.hLeft.right} center=[${m2.hCenter.x}..${m2.hCenter.right}] right.x=${m2.hRight.x}`);
    ok(`[${width}] zero page scroll`, m1.scrollY === 0 && m2.scrollY === 0 && m2.docTop === 0);

    await session.close();
  }

  // 2. ── 三处输入框行为统一 + 实录 E2E 视频 ────────────────────────────────────
  // 使用真实 Playwright context.recordVideo 录制操作过程
  const contextOpts = {
    viewport: { width: 1280, height: 800 },
    deviceScaleFactor: 1,
    colorScheme: 'dark',
    locale: 'zh-CN',
    timezoneId: 'Asia/Shanghai',
    ...(RECORD_DIR ? { recordVideo: { dir: RECORD_DIR, size: { width: 1280, height: 800 } } } : {}),
  };
  const ctx = await browser.newContext(contextOpts);
  const page = await ctx.newPage();

  let cdp = null;
  const frameFiles = [];
  const framesDir = RECORD_DIR ? join(RECORD_DIR, '_screencast_frames') : null;
  if (framesDir) {
    mkdirSync(framesDir, { recursive: true });
    cdp = await ctx.newCDPSession(page);
    cdp.on('Page.screencastFrame', async ({ data, sessionId }) => {
      try {
        const idx = String(frameFiles.length).padStart(4, '0');
        const fp = join(framesDir, `frame_${idx}.png`);
        writeFileSync(fp, Buffer.from(data, 'base64'));
        frameFiles.push(fp);
        await cdp.send('Page.screencastFrameAck', { sessionId });
      } catch { /* ignore */ }
    });
    await cdp.send('Page.startScreencast', { format: 'png', everyNthFrame: 2 });
  }

  await page.addInitScript((fixed) => {
    try {
      localStorage.setItem('nebflow_token', 'visual-baseline-token');
      localStorage.setItem('nebflow_locale', 'zh-CN');
    } catch { /* ignore */ }
    const RealDate = Date;
    class FakeDate extends RealDate {
      constructor(...args) { if (args.length === 0) super(fixed); else super(...args); }
      static now() { return fixed; }
    }
    window.Date = FakeDate;
    class MockWS {
      static CONNECTING = 0; static OPEN = 1; static CLOSING = 2; static CLOSED = 3;
      constructor(u) { this.url = u; this.readyState = 0; window.__wsMock = this; window.__wsSent = []; }
      send(data) { try { window.__wsSent.push(JSON.parse(data)); } catch { /* ignore */ } }
      close() { this.readyState = 3; }
      onopen = null; onmessage = null; onclose = null; onerror = null;
    }
    Object.defineProperty(window, 'WebSocket', { value: MockWS });
  }, FIXED);

  // Route static web files + API stubs (same as visual-harness)
  const { readFileSync } = await import('node:fs');
  const { extname, normalize } = await import('node:path');
  const { webRoot } = await import('../scripts/lib/visual-harness.mjs');
  const MIME = {
    '.html': 'text/html', '.js': 'text/javascript', '.mjs': 'text/javascript', '.css': 'text/css',
    '.svg': 'image/svg+xml', '.png': 'image/png', '.jpg': 'image/jpeg', '.json': 'application/json',
    '.woff': 'font/woff', '.woff2': 'font/woff2', '.ttf': 'font/ttf',
  };
  await page.route('**/*', (route) => {
    const url = new URL(route.request().url());
    let p = decodeURIComponent(url.pathname);
    if (p === '/') p = '/index.html';
    for (const k of Object.keys(API_STUBS)) {
      if (p === k || p.startsWith(k + '/') || p.startsWith(k + '?')) {
        const s = API_STUBS[k];
        return route.fulfill({ status: s.status, contentType: 'application/json', body: JSON.stringify(s.body) });
      }
    }
    if (p.startsWith('/api/')) {
      return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
    }
    const fp = normalize(join(webRoot(), p.replace(/^\/+/, '')));
    try {
      const buf = readFileSync(fp);
      return route.fulfill({ status: 200, contentType: MIME[extname(fp)] || 'application/octet-stream', body: buf });
    } catch {
      return route.fulfill({ status: 404, body: '' });
    }
  });

  await page.goto('http://127.0.0.1/', { waitUntil: 'domcontentloaded' });
  await page.evaluate(() => {
    const ws = window.__wsMock;
    if (!ws) return;
    ws.readyState = 1;
    ws.onopen && ws.onopen({});
    const emit = (obj) => ws.onmessage && ws.onmessage({ data: JSON.stringify(obj) });
    emit({ type: 'sessionList', sessions: [{ id: 's-main', title: 'Main Agent', active: true }] });
    emit({ type: 'configData', config: { llm: { providers: {} }, features: { friends: true } } });
    emit({ type: 'historyPage', sessionId: 's-main', entries: [], hasMore: false });
  });
  await page.waitForTimeout(450);

  // 2a. 主会话输入框：粘贴图片添加附件预览 + Shift+Enter 换行
  await page.focus('#input');
  await page.evaluate(() => {
    const dt = new DataTransfer();
    const pngBytes = new Uint8Array([137, 80, 78, 71, 13, 10, 26, 10, 0, 0, 0, 13, 73, 72, 68, 82, 0, 0, 0, 1, 0, 0, 0, 1, 8, 6, 0, 0, 0, 31, 21, 196, 137, 0, 0, 0, 10, 73, 68, 65, 84, 120, 156, 99, 0, 1, 0, 0, 5, 0, 1, 13, 10, 45, 180, 0, 0, 0, 0, 73, 69, 78, 68, 174, 66, 96, 130]);
    dt.items.add(new File([pngBytes], 'pasted-main.png', { type: 'image/png' }));
    const ev = new ClipboardEvent('paste', { bubbles: true, cancelable: true, clipboardData: dt });
    document.getElementById('input').dispatchEvent(ev);
  });
  await page.waitForTimeout(300);
  const mainAttachCount = await page.locator('#attachment-preview .att-chip, #attachment-preview > *').count();
  ok('main composer paste image creates attachment preview', mainAttachCount >= 1, `count=${mainAttachCount}`);

  await page.type('#input', 'Line 1');
  await page.keyboard.press('Shift+Enter');
  await page.type('#input', 'Line 2');
  const mainVal = await page.inputValue('#input');
  ok('main composer Shift+Enter inserts newline', mainVal.includes('\n'), JSON.stringify(mainVal));
  await page.waitForTimeout(300);

  // 2b. 切换社交对话（无跳动）+ 社交输入框粘贴图片 / 多行 / 草稿保持
  await page.click('#messages-btn');
  await page.waitForTimeout(350);
  await page.click('#fm-conversations .fm-conv-row[data-conversation-id="c1"]');
  await page.waitForTimeout(400);
  await page.click('#fm-conversations .fm-conv-row[data-conversation-id="c2"]');
  await page.waitForTimeout(400);

  // 在 c2 输入多行草稿并切回 c1 再切回 c2 验证草稿保留
  const fmInput = page.locator('.fm-input-bar .fm-input');
  await fmInput.click();
  await fmInput.type('Social draft line 1');
  await page.keyboard.press('Shift+Enter');
  await fmInput.type('Social draft line 2');
  const fmValBefore = await fmInput.inputValue();
  ok('social composer Shift+Enter inserts newline', fmValBefore.includes('\n'), JSON.stringify(fmValBefore));
  await page.waitForTimeout(250);

  await page.click('#fm-conversations .fm-conv-row[data-conversation-id="c1"]');
  await page.waitForTimeout(300);
  await page.click('#fm-conversations .fm-conv-row[data-conversation-id="c2"]');
  await page.waitForTimeout(300);
  const fmValRestored = await fmInput.inputValue();
  ok('social composer preserves draft across conversation switch', fmValRestored === fmValBefore, JSON.stringify(fmValRestored));

  // 在好友面粘贴图片：社交同标准批（2026-11-30，作者令「附件……跟主会话使用一个
  // 标准 最好是复用」）改掉了旧即时上传语义 —— 粘贴现在**入队**预发送附件条
  // （与主会话同款 `.att-thumb`/`.att-file`/`.att-remove` chip，点发送才走原通道）。
  // 旧断言（「粘贴即 dispatchFiles → toast」）编码的是被本批取代的即时上传行为，
  // 随行为更新为队列断言；不可用面的可见提示仍由 queueFmFiles 保留（同一闸位）。
  await page.evaluate(() => {
    const dt = new DataTransfer();
    const pngBytes = new Uint8Array([137, 80, 78, 71, 13, 10, 26, 10]);
    dt.items.add(new File([pngBytes], 'social-paste.png', { type: 'image/png' }));
    const ev = new ClipboardEvent('paste', { bubbles: true, cancelable: true, clipboardData: dt });
    document.querySelector('.fm-input-bar .fm-input').dispatchEvent(ev);
  });
  await page.waitForTimeout(350);
  const pendingChips = await page.evaluate(() => {
    const strip = document.querySelector('.fm-input-bar .fm-att-strip');
    return strip ? strip.querySelectorAll('.att-thumb-wrap, .att-file').length : -1;
  });
  ok('social composer paste image queues a pending attachment in the shared strip (main-session standard)', pendingChips >= 1, `chips=${pendingChips}`);

  // 2c. 验证 Ask 对话框内核使用同一 pasteDrop 管线（图片粘贴进 mediaTray，非图片不拦截）
  const askPasteOk = await page.evaluate(async () => {
    const { createAskDialog } = await import('/js/askDialog.js');
    const host = document.createElement('div');
    document.body.appendChild(host);
    const dlg = createAskDialog({
      tt: (zh, en) => zh || en,
      activeSession: () => ({ id: 'ask-test', msgs: [], busy: false }),
      canSubmit: () => true,
      ensureSession: async () => ({ id: 'ask-test', msgs: [], busy: false }),
      ensureBound: async () => {},
      send: () => {},
      frameKind: () => 'ignore',
    });
    host.appendChild(dlg.panel);
    dlg.wire();
    dlg.openDom();
    const dt = new DataTransfer();
    const pngBytes = new Uint8Array([137, 80, 78, 71, 13, 10, 26, 10]);
    dt.items.add(new File([pngBytes], 'ask-paste.png', { type: 'image/png' }));
    dlg.input.dispatchEvent(new ClipboardEvent('paste', { bubbles: true, cancelable: true, clipboardData: dt }));
    await new Promise((r) => setTimeout(r, 80));
    const chips = dlg.panel.querySelectorAll('.ask-media-chip, .ask-media-tray > *').length;
    host.remove();
    return chips >= 1;
  });
  ok('askDialog composer paste image adds to media tray via shared pasteDrop', askPasteOk);
  await page.waitForTimeout(350);

  if (cdp) {
    try { await cdp.send('Page.stopScreencast'); } catch { /* ignore */ }
  }
  const video = page.video();
  await ctx.close();
  if (RECORD_DIR && video) {
    const vpath = await video.path();
    const targetWebm = join(RECORD_DIR, 'e2e-recording.webm');
    if (existsSync(vpath)) {
      copyFileSync(vpath, targetWebm);
      console.log('VIDEO_WEBM:', targetWebm);
    }
  }
  if (framesDir && frameFiles.length > 0) {
    const targetGif = join(RECORD_DIR, 'e2e-demo.gif');
    execFileSync('python3', [
      '-c',
      `import glob; from PIL import Image; fs=sorted(glob.glob(r'${framesDir.replace(/\\/g, '/')}/frame_*.png')); imgs=[Image.open(f).resize((960,600),Image.Resampling.LANCZOS).convert('P',palette=Image.ADAPTIVE) for f in fs]; imgs[0].save(r'${targetGif.replace(/\\/g, '/')}',save_all=True,append_images=imgs[1:],duration=180,loop=0,optimize=True); print('VIDEO_GIF:', r'${targetGif.replace(/\\/g, '/')}', 'frames:', len(imgs))`,
    ], { stdio: 'inherit' });
    rmSync(framesDir, { recursive: true, force: true });
  }
} finally {
  await browser.close();
}

console.log(`\nSummary: ${checks - failures}/${checks} passed (${failures} failed)`);
if (failures > 0) process.exit(1);
