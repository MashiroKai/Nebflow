#!/usr/bin/env node
// mixed-attachment-footer.spec.mjs — 混合交付组 footer 重复批验收（2026-11-28）
//
// 报障（作者手机 Web 控制台截图）：**同一次** Pop 交付（两张 PNG + 一份 MD，回执
// displayed media=2 files=1）下出现**两条完全相同**的 `12:43 AM | 下载 | 引用`
// 工具栏。不是工具调用重复、不是重复附件消息 —— 是同一条交付行里媒体组与文件组
// 各自生成了一套 footer 信息条（结构面：popArtifacts.js 每文件 `.pop-file-unit`
// 内一枚 footer + 行级一枚 footer）。
//
// 本套件钉的语义（作者令「单个混合交付组只显示一套时间/操作，下载和引用语义齐全，
// 保留图片展开、各文件卡打开；不同 Pop 或相邻普通消息仍各有正确页脚，不按同一
// 时间戳粗暴去重」＋ openspec/changes/stack-footer-per-state spec SFP-REQ-001
// 「合起态 = 一枚行 footer，引用覆盖整行、下载 = 全行 ZIP」）：
//   T1 混合组（MD+图+图）合起态 = **恰好一套**可见 footer 信息条（时间档 + 下载键 +
//      + 引用钮），时间档 = 该交付 ts；同款工具栏不得出现两次（计数 = 结构面，不靠
//      CSS 可见性掩盖第二份 DOM）。
//   T2 语义齐：文件卡可点开（workspace-open-item 命中该文件 path）、叠卡可展开
//      （两张卡面出）、行 footer 引用覆盖整行、下载键真落盘。
//   T3 负控（不按时间戳粗暴去重）：两个**不同** Pop 交付各自一套 footer 且 data-ts
//      各自正确；相邻普通文本消息 footer 正常；仅媒体组、仅文件组、两文件组各自
//      **恰好一套**（文件件数不乘 toolbar 行数）。
//   T4 live 腿：ws 推真 toolEnd 帧 → 原位直出同一语义（1 套）。
//   T5 刷新回放腿：live 行入历史后 reload → 重放腿同语义（1 套，ts 不变）。
//   T6 零 console error（资源 404 / RO 噪声过滤）。
//
// 数据面 = 自包含 harness（route 静态文件 + WS getHistory 夹具 + nf-ticket mock
// + ws toolEnd 帧注入），零后端、零 sbt。Run: node tests/mixed-attachment-footer.spec.mjs
//   PHASE=before → 改前取证（重复面预期红）。截图落 MAF_OUT_DIR/shots。
import { chromium } from 'playwright';
import { mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { stat } from 'node:fs/promises';
import { deflateSync, crc32 as zlibCrc32 } from 'node:zlib';
import { join, dirname, extname, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';
import { installTicketMock, ticketGuard } from './nf-ticket-mock.mjs';

const HERE = dirname(fileURLToPath(import.meta.url));
const WEB = join(HERE, '..', 'src', 'main', 'resources', 'web');
const PHASE = process.env.PHASE === 'before' ? 'before' : 'after';
const TS = new Date().toISOString().replace(/[-:]/g, '').replace('T', '_').slice(0, 15);
const OUT = process.env.MAF_OUT_DIR || join(HERE, '..', 'evidence', `${TS}_mixed-attachment-footer-${PHASE}`);
const SHOTS = join(OUT, 'shots');
mkdirSync(SHOTS, { recursive: true });

const MIME = {
  '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css',
  '.svg': 'image/svg+xml', '.png': 'image/png', '.ico': 'image/x-icon',
  '.json': 'application/json', '.woff2': 'font/woff2', '.woff': 'font/woff',
  '.ttf': 'font/ttf',
};
const SID = 'mixed-attachment-footer-root';
const ORIGIN = 'http://localhost:8899';

let failures = 0;
const ok = (name, cond, extra = '') => {
  console.log(`${cond ? 'PASS' : 'FAIL'}  ${name}${extra ? '  — ' + extra : ''}`);
  if (!cond) failures++;
};

const consoleErrors = [];
const NOISE = /Failed to load resource|fetching the script|ResizeObserver loop completed/i;
const watchErrors = (page) => {
  page.on('pageerror', (e) => { if (!NOISE.test(e.message)) consoleErrors.push(`pageerror: ${e.message}`); });
  page.on('console', (m) => { if (m.type() === 'error' && !NOISE.test(m.text())) consoleErrors.push(`console.error: ${m.text()}`); });
};

/* ── 夹具字节 ─────────────────────────────────────────────────────────── */

function pngChunk(type, data) {
  const len = Buffer.alloc(4);
  len.writeUInt32BE(data.length);
  const body = Buffer.concat([Buffer.from(type, 'ascii'), data]);
  const crc = Buffer.alloc(4);
  crc.writeUInt32BE(zlibCrc32(body), 0);
  return Buffer.concat([len, body, crc]);
}
function makeSolidPng(w, h, [r, g, b]) {
  const ihdr = Buffer.alloc(13);
  ihdr.writeUInt32BE(w, 0);
  ihdr.writeUInt32BE(h, 4);
  ihdr[8] = 8; ihdr[9] = 2;
  const stride = w * 3 + 1;
  const raw = Buffer.alloc(stride * h);
  for (let y = 0; y < h; y++) {
    for (let x = 0; x < w; x++) {
      const o = y * stride + 1 + x * 3;
      raw[o] = r; raw[o + 1] = g; raw[o + 2] = b;
    }
  }
  return Buffer.concat([
    Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]),
    pngChunk('IHDR', ihdr),
    pngChunk('IDAT', deflateSync(raw)),
    pngChunk('IEND', Buffer.alloc(0)),
  ]);
}
const PNG_ONE = makeSolidPng(96, 64, [30, 100, 220]);
const PNG_TWO = makeSolidPng(96, 64, [220, 90, 40]);
const MD_DOC = Buffer.from('# Agent-shell 持久化调研\n\n' + 'x'.repeat(18 * 1024) + '\n', 'utf8');
const CSV_BYTES = Buffer.from('k,v\n1,2\n', 'utf8');

const P_MD = '/tmp/mixed-footer/Agent-shell持久化调研报告.md';
const P_IMG1 = '/tmp/mixed-footer/stand-states-01.png';
const P_IMG2 = '/tmp/mixed-footer/stand-states-02.png';
const P_CSV = '/tmp/mixed-footer/metrics.csv';
const P_OTHER = '/tmp/mixed-footer/other.md';

const popPayload = (items) => '___POP_JSON___' + JSON.stringify({
  fileRefs: { inlined: 0, referenced: items.length, failed: 0, omitted: 0 },
  warnings: [], notes: [], items,
});

// 作者实况路径顺序：MD、图1、图2（同一 Pop 一次调用）。
const MIXED_ITEMS = [
  { kind: 'file', name: 'Agent-shell持久化调研报告.md', path: P_MD, size: MD_DOC.length, ext: 'md' },
  { kind: 'image', name: 'stand-states-01.png', path: P_IMG1, size: PNG_ONE.length, ext: 'png' },
  { kind: 'image', name: 'stand-states-02.png', path: P_IMG2, size: PNG_TWO.length, ext: 'png' },
];
const MEDIA_ITEMS = [
  { kind: 'image', name: 'stand-states-01.png', path: P_IMG1, size: PNG_ONE.length, ext: 'png' },
  { kind: 'image', name: 'stand-states-02.png', path: P_IMG2, size: PNG_TWO.length, ext: 'png' },
];
const FILE_ITEMS = [{ kind: 'file', name: 'metrics.csv', path: P_CSV, size: CSV_BYTES.length, ext: 'csv' }];
const FILES2_ITEMS = [
  { kind: 'file', name: 'metrics.csv', path: P_CSV, size: CSV_BYTES.length, ext: 'csv' },
  { kind: 'file', name: 'other.md', path: P_OTHER, size: MD_DOC.length, ext: 'md' },
];

const now = Date.now();
const T_USERMIX = now - 660_000;   // 同形体面对照：作者自己发的同一批附件
const T_TEXT = now - 600_000;
const T_MIXED = now - 420_000;
const T_MIXED2 = now - 300_000;   // 负控：另一个 Pop（自己 ts）
const T_MEDIA = now - 180_000;
const T_FILE = now - 120_000;
const T_FILES2 = now - 60_000;

const HISTORY = () => ([
  { type: 'ai', text: '相邻普通消息：它的 footer 不受影响。', timestamp: T_TEXT },
  {
    // 同形体面对照（作者自己发的同一批附件）：`.row.user-media` 一直是「整套一枚
    // footer + 卡上单件引用键」，Pop 交付行本批与它对齐——两面同形才不会再漂。
    type: 'user', text: '', timestamp: T_USERMIX, injected: false,
    attachments: [
      { name: 'Agent-shell持久化调研报告.md', type: 'file', path: P_MD },
      { name: 'stand-states-01.png', type: 'image', path: P_IMG1 },
      { name: 'stand-states-02.png', type: 'image', path: P_IMG2 },
    ],
  },
  { type: 'tool', label: 'Pop("混合交付")', summary: '3 items delivered', isError: false, timestamp: T_MIXED, content: popPayload(MIXED_ITEMS) },
  { type: 'tool', label: 'Pop("又一次交付")', summary: '2 items delivered', isError: false, timestamp: T_MIXED2, content: popPayload(FILES2_ITEMS) },
  { type: 'tool', label: 'Pop("仅媒体")', summary: '2 images delivered', isError: false, timestamp: T_MEDIA, content: popPayload(MEDIA_ITEMS) },
  { type: 'tool', label: 'Pop("仅文件")', summary: '1 file delivered', isError: false, timestamp: T_FILE, content: popPayload(FILE_ITEMS) },
  { type: 'tool', label: 'Pop("两文件")', summary: '2 files delivered', isError: false, timestamp: T_FILES2, content: popPayload(FILES2_ITEMS) },
]);

/* ── boot ─────────────────────────────────────────────────────────────── */

async function boot(width, height, scheme) {
  const browser = await chromium.launch();
  const ctx = await browser.newContext({
    viewport: { width, height }, colorScheme: scheme, deviceScaleFactor: 2,
    hasTouch: width <= 768, acceptDownloads: true, locale: 'zh-CN',
  });
  const page = await ctx.newPage();
  watchErrors(page);
  await page.addInitScript(() => {
    localStorage.setItem('nebflow_token', 'e2e-token');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('stand_input_history', '[]');
    localStorage.setItem('stand_sw', '0');
    Object.defineProperty(navigator.serviceWorker, 'register', { value: () => new Promise(() => {}), configurable: true });
    Object.defineProperty(navigator, 'canShare', { value: undefined, configurable: true });
    Object.defineProperty(navigator, 'share', { value: undefined, configurable: true });
  });
  const dlCounts = { file: 0 };
  // 刷新回放腿：live 帧入历史后 reload 时由 /ws getHistory 夹具回放。
  const liveHistory = [];
  await page.route('**/*', (route) => {
    if (!/^https?:/i.test(route.request().url())) return route.continue();
    let p = decodeURIComponent(new URL(route.request().url()).pathname);
    if (p === '/') p = '/index.html';
    if (p.startsWith('/api/')) {
      if (p.startsWith('/api/nf-file')) {
        return ticketGuard(route).then((guarded) => {
          if (guarded) return;
          dlCounts.file += 1;
          const path = new URL(route.request().url()).searchParams.get('path') || '';
          const body = path === P_IMG1 ? PNG_ONE : path === P_IMG2 ? PNG_TWO
            : path === P_CSV ? CSV_BYTES : path === P_MD || path === P_OTHER ? MD_DOC : Buffer.from('x');
          return route.fulfill({ status: 200, contentType: 'application/octet-stream', body });
        });
      }
      if (p === '/api/sessions') {
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ sessions: [{ id: SID, name: 'root', agentName: 'Nebula' }], activeId: SID }) });
      }
      return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
    }
    const file = normalize(join(WEB, p));
    if (!file.startsWith(WEB)) return route.fulfill({ status: 403, body: 'forbidden' });
    try {
      return route.fulfill({ status: 200, contentType: MIME[extname(file)] || 'application/octet-stream', body: readFileSync(file) });
    } catch {
      return route.fulfill({ status: 404, body: 'not found' });
    }
  });
  await installTicketMock(page);
  await page.routeWebSocket(/\/ws/, (ws) => {
    const sendConfig = () => ws.send(JSON.stringify({ type: 'configData', config: '{}', configured: true, onboarding: 'done' }));
    const sendSessions = () => ws.send(JSON.stringify({ type: 'sessionList', sessions: [{ id: SID, name: 'root', agentName: 'Nebula' }], folders: [], activeId: SID }));
    sendConfig();
    sendSessions();
    ws.onMessage((raw) => {
      let m; try { m = JSON.parse(raw); } catch { return; }
      if (m.type === 'getConfig') sendConfig();
      else if (m.type === 'getSessions' || m.type === 'listSessions') sendSessions();
      else if (m.type === 'getHistory') {
        const msgs = HISTORY().concat(liveHistory);
        ws.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: msgs, hasMore: false, offset: 0 }));
      } else if (m.type === 'ping') ws.send(JSON.stringify({ type: 'pong' }));
      else if (m.type === 'toolEnd') {
        liveHistory.push({
          type: 'tool', label: m.label, summary: m.summary, isError: false,
          timestamp: Date.now(), content: m.content,
        });
        ws.send(raw);
      }
    });
  });
  await page.goto(`${ORIGIN}/`);
  await page.waitForFunction(async (rootSid) => {
    const s = (await import('/js/state.js')).default;
    return s.activeSessionId === rootSid && s.ws && s.ws.readyState === 1;
  }, SID, { timeout: 20000 });
  await page.waitForFunction(() => document.querySelectorAll('#chat .row.pop-artifact').length >= 5, null, { timeout: 20000 });
  await page.waitForTimeout(600);
  return { page, browser, dlCounts, liveHistory };
}

/* ── 行清点（结构面；可见性是辅助字段，判据是 DOM 计数） ───────────────── */

const rowsCensus = (page) => page.evaluate(() => {
  const norm = (s) => (s || '').replace(/\s+/g, ' ').trim();
  const rows = Array.from(document.querySelectorAll('#chat .row.pop-artifact:not(.user)'));
  return rows.map((r) => {
    const badges = Array.from(r.querySelectorAll('.duration-badge'));
    const desc = badges.map((b) => {
      const timeEl = b.querySelector('.duration-badge-time, [data-ts]');
      const rect = b.getBoundingClientRect();
      const css = getComputedStyle(b);
      return {
        text: norm(b.textContent),
        hasTime: !!timeEl,
        ts: timeEl ? (timeEl.getAttribute('data-ts') || '') : '',
        visible: rect.height > 0 && rect.width > 0 && css.display !== 'none' && css.visibility !== 'hidden',
        hasDl: !!b.querySelector('.msg-dl'),
        hasQuote: !!b.querySelector('.msg-quote-btn, .msg-quote-item-btn'),
        inFileUnit: !!b.closest('.pop-file-unit'),
        directRowChild: b.parentElement === r,
      };
    });
    // 「一套时间/操作」= 合起态**可见**的 footer 信息条；隐藏的展开态/卡片位不计。
    const visibleBadges = desc.filter((d) => d.visible);
    return {
      ts: (desc.find((d) => d.hasTime) || {}).ts || '',
      badgeCount: badges.length,
      visibleCount: visibleBadges.length,
      visibleTexts: visibleBadges.map((d) => d.text),
      timeCount: desc.filter((d) => d.hasTime).length,
      oneSetHasDl: visibleBadges.length === 1 ? visibleBadges[0].hasDl : false,
      oneSetHasQuote: visibleBadges.length === 1 ? visibleBadges[0].hasQuote : false,
      cards: r.querySelectorAll('.file-card').length,
      cardQuote: r.querySelectorAll('.file-card .msg-quote-item-btn').length,
      stacks: r.querySelectorAll('.pop-stack-area').length,
      msgId: r.dataset.msgId || '',
    };
  });
});

/** 「单个交付组只有一套时间/操作」硬断言（T1/T3/T4/T5 共用）。 */
function assertOneSet(tag, row, label) {
  const present = !!row;
  ok(`${tag} ${label}：合起态恰好 1 套可见 footer 信息条`, present && row.visibleCount === 1, present ? `visible=${row.visibleCount} texts=${JSON.stringify(row.visibleTexts)}` : 'row missing');
  ok(`${tag} ${label}：行内时间档唯一（不重复生成）`, present && row.timeCount === 1, present ? `timeCount=${row.timeCount}` : 'row missing');
  const dup = present && row.visibleTexts.length > 1 && new Set(row.visibleTexts).size === 1;
  ok(`${tag} ${label}：无同款工具栏重复`, !dup, dup ? `duplicate=${JSON.stringify(row.visibleTexts[0])}` : '');
}

/* ── 用例 ─────────────────────────────────────────────────────────────── */

const VIEWS = [
  ['phone-dark', 375, 812, 'dark'],
  ['phone-light', 375, 812, 'light'],
  ['desktop-dark', 1280, 900, 'dark'],
];

for (const [viewName, w, h, scheme] of VIEWS) {
  console.log(`\n── ${viewName} (${w}x${h} ${scheme}) phase=${PHASE} ─────────────`);
  const { page, browser, dlCounts, liveHistory } = await boot(w, h, scheme);

  // ── T1 混合组：一套时间/操作 ──
  let census = await rowsCensus(page);
  writeFileSync(join(OUT, `census-${viewName}-${PHASE}.json`), JSON.stringify(census, null, 2));
  const mixed = census.find((r) => r.cards === 1 && r.stacks === 1);
  ok(`${viewName} 混合组行在场（MD 卡 + 叠卡同组）`, !!mixed, `rows=${census.length}`);
  if (mixed) {
    assertOneSet(viewName, mixed, '混合组');
    ok(`${viewName} 混合组 footer 时间档 = 该交付 ts`, mixed.ts === String(T_MIXED), `got=${mixed.ts}`);
    ok(`${viewName} 混合组一套 footer 内下载键 + 引用钮齐（下载/引用语义）`, mixed.oneSetHasDl && mixed.oneSetHasQuote, `dl=${mixed.oneSetHasDl} quote=${mixed.oneSetHasQuote}`);
  }

  // ── T2 语义面：下载真落盘 + 引用覆盖整行 + 叠卡展开 + 文件卡打开 ──
  const mixedLoc = page.locator('#chat .row.pop-artifact:not(.user)').filter({ has: page.locator('.pop-stack-area') }).filter({ has: page.locator('.file-card') }).first();
  ok(`${viewName} 混合组定位到 1 行`, (await mixedLoc.count()) === 1, `count=${await mixedLoc.count()}`);
  await page.evaluate(() => { window.__opens = []; window.addEventListener('workspace-open-item', (e) => window.__opens.push(e.detail)); });

  const dlPromise = page.waitForEvent('download', { timeout: 15000 }).catch(() => null);
  // 定位口径 = **最上面那条**可见 footer（改前面两条工具栏叠放时，底下那条的命中
  // 测试会被上面那条拦截；最上面一条在所有相位都点得到），改后只有一枚 ⇒ 同一句。
  await mixedLoc.locator('.duration-badge:visible .msg-dl').last().click();
  const dl = await dlPromise;
  ok(`${viewName} 混合组下载键真落盘`, !!dl, dl ? dl.suggestedFilename() : 'no download event');
  if (dl) {
    const tmp = join(SHOTS, `.dl-mixed-${viewName}`);
    await dl.saveAs(tmp);
    ok(`${viewName} 混合组下载字节非空`, (await stat(tmp)).size > 0, `size=${(await stat(tmp)).size}`);
  }
  await page.waitForTimeout(200);

  await mixedLoc.locator('.duration-badge:visible .msg-quote-btn').last().click();
  const groupQuote = await page.evaluate(async () => {
    const s = (await import('/js/state.js')).default;
    const q = s.getActiveView().pendingAttachments.filter((a) => a.refType === 'chat-message').at(-1);
    return (q && q.content && q.content.attachments ? q.content.attachments : []).map((a) => a.name);
  });
  ok(`${viewName} 行引用覆盖整组三件`, Array.isArray(groupQuote) && groupQuote.length === 3, JSON.stringify(groupQuote));
  await page.evaluate(async () => { const m = await import('/js/msgQuote.js'); m.clearQuote(); });

  // 文件级引用（每份文件仍可单独引用 ⇒ 引用语义未缩水；不新增工具栏行）
  const fileQuoteBtn = mixedLoc.locator('.file-card .msg-quote-item-btn').first();
  ok(`${viewName} 文件卡保留单件引用入口`, (await fileQuoteBtn.count()) === 1, `count=${await fileQuoteBtn.count()}`);
  const fileQuoteGeom = await mixedLoc.evaluate((row) => {
    const card = row.querySelector('.file-card');
    const btn = row.querySelector('.file-card .msg-quote-item-btn');
    if (!card || !btn) return null;
    const c = card.getBoundingClientRect(), b = btn.getBoundingClientRect();
    return {
      w: Math.round(b.width), h: Math.round(b.height),
      insideCard: b.left >= c.left - 1 && b.right <= c.right + 1,
      insideViewport: b.left >= -1 && b.right <= innerWidth + 1,
      cardRight: Math.round(c.right), btnLeft: Math.round(b.left),
    };
  });
  ok(`${viewName} 文件卡单件引用键可见且在卡面/视口内（触屏可达）`,
    !!fileQuoteGeom && fileQuoteGeom.w > 0 && fileQuoteGeom.h > 0 && fileQuoteGeom.insideCard && fileQuoteGeom.insideViewport,
    JSON.stringify(fileQuoteGeom));
  if (await fileQuoteBtn.count()) {
    await fileQuoteBtn.click();
    const oneQuote = await page.evaluate(async () => {
      const s = (await import('/js/state.js')).default;
      const q = s.getActiveView().pendingAttachments.filter((a) => a.refType === 'chat-message').at(-1);
      return (q && q.content && q.content.attachments ? q.content.attachments : []).map((a) => a.name);
    });
    ok(`${viewName} 文件卡单件引用仅本文件`, JSON.stringify(oneQuote) === JSON.stringify(['Agent-shell持久化调研报告.md']), JSON.stringify(oneQuote));
    await page.evaluate(async () => { const m = await import('/js/msgQuote.js'); m.clearQuote(); });
  }

  // 展开：叠卡「展开 2」→ 两张卡面出；展开态不新增第二条**行级** footer
  const pill = mixedLoc.locator('.pop-stack-area .pill').first();
  ok(`${viewName} 叠卡「展开 2」键在场`, (await pill.count()) === 1);
  await pill.click();
  await page.waitForTimeout(450);
  const expanded = await page.evaluate(() => {
    const row = Array.from(document.querySelectorAll('#chat .row.pop-artifact:not(.user)'))
      .find((r) => r.querySelector('.pop-stack-area') && r.querySelector('.file-card'));
    if (!row) return null;
    const stack = row.querySelector('.pop-stack-area');
    const imgs = Array.from(stack ? stack.querySelectorAll('img') : [])
      .filter((el) => el.getBoundingClientRect().height > 0);
    return { visibleCards: imgs.length, rowBadges: row.querySelectorAll(':scope > .duration-badge').length };
  });
  ok(`${viewName} 展开后面片仍出（图片展开保留）`, !!expanded && expanded.visibleCards >= 2, JSON.stringify(expanded));
  ok(`${viewName} 展开态未新增第二枚行级 footer`, !!expanded && expanded.rowBadges === 1, `rowBadges=${expanded && expanded.rowBadges}`);
  await mixedLoc.screenshot({ path: join(SHOTS, `mixed-expanded-${viewName}-${PHASE}.png`) });
  await pill.click();
  await page.waitForTimeout(450);
  await mixedLoc.screenshot({ path: join(SHOTS, `mixed-collapsed-${viewName}-${PHASE}.png`) });
  await page.evaluate(() => { const c = document.querySelector('#chat'); c.scrollTop = c.scrollHeight; });
  await page.waitForTimeout(300);
  await page.screenshot({ path: join(SHOTS, `chat-${viewName}-${PHASE}.png`), fullPage: false });

  // 文件卡打开（放最后：手机层点开会进 Canvas 页，遮住聊天面）
  await mixedLoc.locator('.file-card').first().click();
  await page.waitForTimeout(500);
  const opened = await page.evaluate(() => (window.__opens.at(-1) || {}).absPath || '');
  ok(`${viewName} 文件卡实点打开对应文档`, opened === P_MD, `got=${opened}`);
  if (await page.locator('#mobile-dock [data-dock="chat"]').count()) {
    await page.locator('#mobile-dock [data-dock="chat"]').click();
    await page.waitForTimeout(450);
  }

  // ── T3 负控：不同 Pop / 相邻普通消息 / 仅媒体 / 仅文件 / 两文件 ──
  census = await rowsCensus(page);
  const byTs = Object.fromEntries(census.filter((r) => r.ts).map((r) => [r.ts, r]));
  const mixed2 = census.filter((r) => r.ts === String(T_MIXED2))[0];
  assertOneSet(viewName, mixed2, '另一个 Pop（两文件，另一条交付）');
  ok(`${viewName} 负控：两 Pop ts 各自正确（不按时间戳去重）`,
    !!byTs[String(T_MIXED)] && !!byTs[String(T_MIXED2)] && byTs[String(T_MIXED)].ts !== byTs[String(T_MIXED2)].ts,
    `${byTs[String(T_MIXED)] && byTs[String(T_MIXED)].ts} vs ${mixed2 && mixed2.ts}`);
  assertOneSet(viewName, census.filter((r) => r.ts === String(T_MEDIA))[0], '仅媒体组');
  const fileOnly = census.filter((r) => r.ts === String(T_FILE))[0];
  assertOneSet(viewName, fileOnly, '仅文件组');
  ok(`${viewName} 仅文件组一套 footer 内下载键 + 引用钮齐`, !!fileOnly && fileOnly.oneSetHasDl && fileOnly.oneSetHasQuote, JSON.stringify(fileOnly && { dl: fileOnly.oneSetHasDl, q: fileOnly.oneSetHasQuote }));
  assertOneSet(viewName, census.filter((r) => r.ts === String(T_FILES2))[0], '两文件组');
  // 相邻普通文本消息：footer 结构与时间档不受本批影响。注：可见性由既有
  // `#chat .row:has(> .bubble[data-nf-zero-output]) > .duration-badge { display:none }`
  // 规则掌管（本夹具文本无 <output> 段 ⇒ 零输出态隐藏），与本批无关。
  const textFooter = await page.evaluate(() => {
    const rows = Array.from(document.querySelectorAll('#chat .row'));
    const t = rows.find((r) => !r.classList.contains('pop-artifact') && (r.textContent || '').includes('相邻普通消息'));
    const badges = t ? Array.from(t.querySelectorAll('.duration-badge')) : [];
    return t ? { badges: badges.length, ts: (badges[0] && badges[0].querySelector('[data-ts]')?.getAttribute('data-ts')) || '' } : null;
  });
  ok(`${viewName} 相邻普通消息保留自有一枚 footer 且时间档正确`, !!textFooter && textFooter.badges === 1 && textFooter.ts === String(T_TEXT), JSON.stringify(textFooter));

  // 同形体面对照：用户上传行（`.row.user-media`）= 同样「整套一枚 footer + 卡上
  // 单件引用键」——Pop 交付行与之对齐（两面同形是本批的判据，不是巧合）。
  const userRow = await page.evaluate(() => {
    const r = document.querySelector('#chat .row.user-media');
    if (!r) return null;
    const badges = Array.from(r.querySelectorAll('.duration-badge'));
    const vis = badges.filter((b) => b.getBoundingClientRect().height > 0);
    return {
      visible: vis.length,
      ts: (vis[0] && vis[0].querySelector('[data-ts]')?.getAttribute('data-ts')) || '',
      hasDl: !!(vis[0] && vis[0].querySelector('.msg-dl')),
      hasQuote: !!(vis[0] && vis[0].querySelector('.msg-quote-btn, .msg-quote-item-btn')),
      cards: r.querySelectorAll('.file-card').length,
      cardQuote: r.querySelectorAll('.file-card .msg-quote-item-btn').length,
      stacks: r.querySelectorAll('.pop-stack-area').length,
    };
  });
  ok(`${viewName} 同形体面：用户上传行同样只有一套 footer（时间+下载+引用）`,
    !!userRow && userRow.visible === 1 && userRow.ts === String(T_USERMIX) && userRow.hasDl && userRow.hasQuote, JSON.stringify(userRow));
  ok(`${viewName} 同形体面：用户上传行保留文件卡与单件引用键`,
    !!userRow && userRow.cards === 1 && userRow.cardQuote === 1 && userRow.stacks === 1, JSON.stringify(userRow));

  // ── T4 live 腿：真 toolEnd 帧 → 原位直出 ──
  {
    const before = await page.evaluate(() => document.querySelectorAll('#chat .row.pop-artifact:not(.user)').length);
    await page.evaluate((payload) => import('/js/state.js').then(({ default: s }) => {
      s.ws.send(JSON.stringify({
        type: 'toolEnd', sessionId: 'mixed-attachment-footer-root',
        label: 'Pop("live 混合交付")', summary: '3 items delivered', isError: false,
        content: payload,
        input: JSON.stringify({ filePath: '/tmp/mixed-footer/live.md', title: 'live 混合交付' }),
      }));
    }), popPayload(MIXED_ITEMS));
    await page.waitForFunction((n) => document.querySelectorAll('#chat .row.pop-artifact:not(.user)').length > n, before, { timeout: 15000 });
    await page.waitForTimeout(900);
    const liveCensus = (await rowsCensus(page)).at(-1);
    assertOneSet(viewName, liveCensus, 'live 腿混合组');
    ok(`${viewName} live 腿混合组一套 footer 内下载键 + 引用钮齐`, !!liveCensus && liveCensus.oneSetHasDl && liveCensus.oneSetHasQuote, JSON.stringify(liveCensus && { dl: liveCensus.oneSetHasDl, q: liveCensus.oneSetHasQuote }));
    ok(`${viewName} live 腿时间档 ≈ 到达时刻`, !!liveCensus && Math.abs(Number(liveCensus.ts) - Date.now()) < 20000, liveCensus && liveCensus.ts);
    await page.evaluate(() => { const c = document.querySelector('#chat'); c.scrollTop = c.scrollHeight; });
    await page.waitForTimeout(300);
    await page.screenshot({ path: join(SHOTS, `live-${viewName}-${PHASE}.png`), fullPage: false });
  }

  // ── T5 刷新回放腿 ──
  {
    ok(`${viewName} live 帧已入回放夹具`, liveHistory.length >= 1, `n=${liveHistory.length}`);
    await page.reload({ waitUntil: 'domcontentloaded' });
    await page.waitForFunction(async (rootSid) => {
      const s = (await import('/js/state.js')).default;
      return s.activeSessionId === rootSid && s.ws && s.ws.readyState === 1;
    }, SID, { timeout: 20000 });
    await page.waitForFunction(() => document.querySelectorAll('#chat .row.pop-artifact').length >= 6, null, { timeout: 20000 });
    await page.waitForTimeout(900);
    const replay = await rowsCensus(page);
    writeFileSync(join(OUT, `census-replay-${viewName}-${PHASE}.json`), JSON.stringify(replay, null, 2));
    const replayMixed = replay.filter((r) => r.cards === 1 && r.stacks === 1);
    ok(`${viewName} 回放腿混合组行数 = 2（历史 1 + live 回放 1）`, replayMixed.length === 2, `got=${replayMixed.length}`);
    replayMixed.forEach((r, i) => assertOneSet(viewName, r, `回放腿混合组#${i + 1}`));
    ok(`${viewName} 回放腿两行 ts 各自保留（历史 ts / live 到达 ts）`,
      replayMixed.length === 2 && replayMixed[0].ts !== replayMixed[1].ts,
      JSON.stringify(replayMixed.map((r) => r.ts)));
    await page.evaluate(() => { const c = document.querySelector('#chat'); c.scrollTop = 0; });
    await page.waitForTimeout(400);
    await page.screenshot({ path: join(SHOTS, `replay-${viewName}-${PHASE}.png`), fullPage: false });
  }

  // ── T6 零 console error ──
  const errs = consoleErrors.splice(0);
  ok(`${viewName} 零 console error`, errs.length === 0, errs.slice(0, 3).join(' | '));

  await browser.close();
}

writeFileSync(join(OUT, `readings.${PHASE}.json`), JSON.stringify({
  phase: PHASE, at: new Date().toISOString(), failures,
  note: 'mixed-attachment-footer spec readings',
}, null, 2));

console.log(`\n${failures === 0 ? 'ALL PASS' : failures + ' FAILURES'}  (phase=${PHASE}, shots → ${SHOTS})`);
process.exit(failures === 0 ? 0 : 1);
