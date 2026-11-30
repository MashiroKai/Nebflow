#!/usr/bin/env node
// _social-width-shift-measure.mjs — 逐帧几何量测：点击打开社交对话时主面板/会话列/顶栏是否位移。
// 用法：
//   node tests/_social-width-shift-measure.mjs --tag before
//   node tests/_social-width-shift-measure.mjs --tag after --record D:/stand-tmp/stand-social-parity-fix
// 产出：<out>/measure-<tag>.json（逐帧 rect + mutation + layout-shift）

import { mkdirSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { loadPlaywright, launchBrowser, createSession } from '../scripts/lib/visual-harness.mjs';

const argv = process.argv.slice(2);
const valOf = (f, d = null) => { const i = argv.indexOf(f); return i >= 0 && argv[i + 1] ? argv[i + 1] : d; };
const TAG = valOf('--tag', 'before');
const OUT = valOf('--out', 'D:/stand-tmp/stand-social-parity-fix');
const WIDTH = Number(valOf('--width', '1280'));
mkdirSync(OUT, { recursive: true });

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
const session = await createSession(browser, { width: WIDTH, height: 800, clock: FIXED, apiStubs: API_STUBS });
await session.boot({ config: { llm: { providers: {} }, features: { friends: true } } });
const { page } = session;
await page.waitForTimeout(400);
await page.click('#messages-btn');
await page.waitForTimeout(400);

// ── 安装逐帧记录器（产品路径不变，只旁路测量）────────────────────────────────
await page.evaluate(() => {
  const REC = { frames: [], muts: [], shifts: [], t0: performance.now() };
  /** @type {any} */ (window).__rec = REC;
  const SELECTORS = [
    'html', 'body', '#main', '#sidebar', '#sidebar-panel', '#fm-conversations',
    '#header', '#header .header-left', '#header .header-center', '#header .header-right',
    '#chat', '#input-area', '#top-overlays', '#main > .fm-chat-host',
    '.fm-modal-main', '.fm-modal-main > .fm-input-bar', '.fm-modal-main > .fm-flow',
  ];
  const rectOf = (el) => {
    if (!el) return null;
    const b = el.getBoundingClientRect();
    return { l: +b.left.toFixed(2), w: +b.width.toFixed(2), r: +b.right.toFixed(2), t: +b.top.toFixed(2), h: +b.height.toFixed(2) };
  };
  const snap = () => {
    const out = {};
    for (const s of SELECTORS) out[s] = rectOf(document.querySelector(s));
    const de = document.documentElement;
    out['@doc'] = { clientW: de.clientWidth, scrollW: de.scrollWidth, clientH: de.clientHeight, scrollH: de.scrollHeight };
    const bodyEl = document.body;
    out['@body'] = { clientW: bodyEl.clientWidth, scrollW: bodyEl.scrollWidth, cls: bodyEl.className };
    const main = document.getElementById('main');
    out['@mainCls'] = main ? main.className : '';
    const center = document.querySelector('#header .header-center');
    if (center) {
      const cs = getComputedStyle(center);
      out['@centerCs'] = { maxWidth: cs.maxWidth, minWidth: cs.minWidth, display: cs.display, width: cs.width };
    }
    const sb = document.getElementById('sidebar');
    if (sb) {
      const cs = getComputedStyle(sb);
      out['@sidebarCs'] = { width: cs.width, flexBasis: cs.flexBasis, marginLeft: cs.marginLeft, paddingLeft: cs.paddingLeft, opacity: cs.opacity, display: cs.display };
    }
    return out;
  };
  const tick = () => {
    REC.frames.push({ t: +(performance.now() - REC.t0).toFixed(2), s: snap() });
    if (REC.frames.length < 400) requestAnimationFrame(tick); // ~6.5s 上限
  };
  requestAnimationFrame(tick);

  // DOM 变更（属性/子树）——定位第一个变化帧的诱因元素与属性
  const desc = (n) => {
    if (!n || n.nodeType !== 1) return String(n && n.nodeName);
    const id = n.id ? '#' + n.id : '';
    const cls = (n.className && typeof n.className === 'string') ? '.' + n.className.trim().split(/\s+/).slice(0, 4).join('.') : '';
    return n.tagName.toLowerCase() + id + cls;
  };
  const mo = new MutationObserver((list) => {
    for (const m of list) {
      REC.muts.push({
        t: +(performance.now() - REC.t0).toFixed(2),
        type: m.type,
        target: desc(m.target),
        attr: m.attributeName || null,
        old: m.type === 'attributes' ? m.oldValue : null,
        now: m.type === 'attributes' ? (m.target.getAttribute && m.target.getAttribute(m.attributeName)) : null,
        added: m.type === 'childList' ? [...m.addedNodes].map(desc).slice(0, 6) : null,
        removed: m.type === 'childList' ? [...m.removedNodes].map(desc).slice(0, 6) : null,
      });
    }
  });
  mo.observe(document.documentElement, {
    subtree: true, attributes: true, attributeOldValue: true,
    attributeFilter: ['class', 'style', 'hidden', 'inert', 'data-face', 'open', 'aria-pressed'],
    childList: true,
  });

  try {
    new PerformanceObserver((l) => {
      for (const e of l.getEntries()) {
        REC.shifts.push({
          t: +e.startTime.toFixed(2), value: e.value,
          sources: (e.sources || []).map((s) => ({ node: desc(s.node), prev: s.previousRect && { l: Math.round(s.previousRect.x), w: Math.round(s.previousRect.width) }, cur: s.currentRect && { l: Math.round(s.currentRect.x), w: Math.round(s.currentRect.width) } })),
        });
      }
    }).observe({ type: 'layout-shift', buffered: true });
  } catch { /* 老内核无 layout-shift */ }
});

// 标记点击时刻，然后点开对话
const tClick = await page.evaluate(() => performance.now());
await page.click('#fm-conversations .fm-conv-row[data-conversation-id="c1"]');
await page.waitForTimeout(2200);
const rec = await page.evaluate(() => window.__rec);

// ── 分析：找第一个发生变化的帧 ────────────────────────────────────────────────
const base = rec.frames[0] ? rec.frames[0].s : {};
const metric = (s) => ({
  mainL: s['#main'] && s['#main'].l, mainW: s['#main'] && s['#main'].w,
  sideW: s['#sidebar'] && s['#sidebar'].w, sideL: s['#sidebar'] && s['#sidebar'].l,
  chatW: s['#chat'] && s['#chat'].w,
  hdrL: s['#header'] && s['#header'].l, hdrW: s['#header'] && s['#header'].w,
  docW: s['@doc'] && s['@doc'].clientW,
});
const m0 = metric(base);
const changes = [];
for (const f of rec.frames) {
  const m = metric(f.s);
  const d = {};
  for (const k of Object.keys(m0)) if (m0[k] != null && m[k] != null && Math.abs(m[k] - m0[k]) > 0.5) d[k] = +(m[k] - m0[k]).toFixed(2);
  if (Object.keys(d).length) changes.push({ t: f.t, d });
}
const first = changes[0] || null;
const settle = (() => {
  // 最后一个仍有变化的帧之后
  return changes.length ? changes[changes.length - 1].t : null;
})();

const out = {
  tag: TAG, width: WIDTH, clickAt: +tClick.toFixed(2), recT0: rec.t0,
  frameCount: rec.frames.length,
  baseline: m0,
  firstChange: first,
  changeCount: changes.length,
  lastChangeAt: settle,
  changes: changes.slice(0, 120),
  // 首 40 帧全量快照（人工核对用）
  head: rec.frames.slice(0, 40),
  muts: rec.muts.slice(0, 400),
  shifts: rec.shifts,
};
writeFileSync(join(OUT, `measure-${TAG}-${WIDTH}.json`), JSON.stringify(out, null, 1));

console.log(`[${TAG}] frames=${rec.frames.length} firstChange=${JSON.stringify(first)} lastChangeAt=${settle}`);
console.log(`[${TAG}] baseline=${JSON.stringify(m0)}`);
console.log(`[${TAG}] layout-shifts=${rec.shifts.length} maxShift=${rec.shifts.reduce((a, e) => Math.max(a, e.value), 0).toFixed(4)}`);
const suspects = rec.muts.filter((m) => m.t <= (settle || 0) + 60).slice(0, 60);
console.log(`[${TAG}] mutations within settle window: ${suspects.length}`);
for (const m of suspects.slice(0, 25)) {
  console.log(`  t=${m.t} ${m.type} ${m.target}${m.attr ? ' ' + m.attr + ': ' + String(m.old).slice(0, 60) + ' -> ' + String(m.now).slice(0, 60) : ''}${m.added ? ' +[' + m.added.join(',') + ']' : ''}${m.removed ? ' -[' + m.removed.join(',') + ']' : ''}`);
}
console.log('WROTE:', join(OUT, `measure-${TAG}-${WIDTH}.json`));
await browser.close();
