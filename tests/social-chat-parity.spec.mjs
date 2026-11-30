#!/usr/bin/env node
// social-chat-parity.spec.mjs — 社交对话窗与主会话同标准 E2E 回归（宽度恒定 + 组件复用）
// 阶段 A：打开/切换社交对话时，主面板、会话列、顶栏中央身份块、右侧图标簇几何恒定（0px，亚像素 ≤0.5）。
// 阶段 B：主会话与社交对话的附件/文件/footer 同组件（DOM 结构同源断言见各 check）。
//
// 用法：
//   node tests/social-chat-parity.spec.mjs
//   node tests/social-chat-parity.spec.mjs --record D:/stand-tmp/stand-social-parity-fix

import { mkdirSync, copyFileSync, existsSync } from 'node:fs';
import { join } from 'node:path';
import { loadPlaywright, launchBrowser, createSession } from '../scripts/lib/visual-harness.mjs';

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
      peers: [],
    },
  },
  '/api/dropbox/send': { status: 200, body: { ok: true, id: 'drop-1' } },
  '/api/dropbox/upload': { status: 200, body: { ok: true, id: 'drop-up-1' } },
};

const pw = loadPlaywright();
const { browser } = await launchBrowser(pw.mod);

try {
  // ══ 1. 阶段 A：几何恒定（1024 窄档 + 1280 常规档 + 1600 宽档）══════════════════
  for (const width of [1024, 1280, 1600]) {
    const session = await createSession(browser, { width, height: 800, clock: FIXED, apiStubs: API_STUBS });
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
        return { x: +b.x.toFixed(2), y: +b.y.toFixed(2), w: +b.width.toFixed(2), h: +b.height.toFixed(2), right: +b.right.toFixed(2) };
      };
      // 右簇图标落位（社交态可见的链内件）
      const icons = {};
      for (const [k, sel] of Object.entries({ search: '#search-btn', reminder: '#reminder-btn', daemon: '#daemon-btn', memory: '#memory-btn', toggle: '#sidebar-toggle', canvas: '#canvas-toggle-btn' })) {
        const el = document.querySelector(sel);
        if (el && getComputedStyle(el).display !== 'none') icons[k] = r(sel);
      }
      const flow = document.querySelector('.fm-modal-main > .fm-flow');
      return {
        scrollY: window.scrollY,
        main: r('#main'),
        side: r('#sidebar'),
        hdr: r('#header'),
        hCenter: r('#header .header-center'),
        hCenterW: document.querySelector('#header .header-center')?.style.width || null,
        hLeft: r('#header .header-left'),
        hRight: r('#header .header-right'),
        icons,
        modal: r('.fm-modal-main'),
        bar: r('.fm-modal-main > .fm-input-bar') || r('#input-bar'),
        flow: flow ? r('.fm-modal-main > .fm-flow') : null,
        flowScrollbar: flow ? { sw: getComputedStyle(flow).scrollbarWidth, gutted: flow.clientWidth !== flow.getBoundingClientRect().width } : null,
        cut: window.__headerLayout ? { cut: window.__headerLayout.cut, hidden: window.__headerLayout.hiddenIds } : null,
      };
    });

    const m0 = await measure(); // agent 基线（社交未开）
    await page.click('#fm-conversations .fm-conv-row[data-conversation-id="c1"]');
    await page.waitForTimeout(300);
    const m1 = await measure();
    await page.click('#fm-conversations .fm-conv-row[data-conversation-id="c2"]');
    await page.waitForTimeout(300);
    const m2 = await measure();
    await page.click('#fm-conversations .fm-conv-row[data-conversation-id="c1"]');
    await page.waitForTimeout(300);
    const m3 = await measure();

    const sameBox = (a, b, tol = 0.5) => !!a && !!b && ['x', 'y', 'w', 'h', 'right'].every((k) => Math.abs(a[k] - b[k]) <= tol);
    const sameIcons = (a, b, tol = 0.5) => {
      if (!a || !b) return false;
      const ka = Object.keys(a), kb = Object.keys(b);
      if (ka.length !== kb.length || ka.some((k) => !kb.includes(k))) return false;
      return ka.every((k) => Math.abs(a[k].x - b[k].x) <= tol && Math.abs(a[k].right - b[k].right) <= tol && Math.abs(a[k].w - b[k].w) <= tol);
    };

    ok(`[${width}] #main box constant (agent -> c1 -> c2 -> c1)`, sameBox(m0.main, m1.main) && sameBox(m1.main, m2.main) && sameBox(m2.main, m3.main));
    ok(`[${width}] #sidebar box constant`, sameBox(m0.side, m1.side) && sameBox(m1.side, m2.side) && sameBox(m2.side, m3.side));
    ok(`[${width}] #header box constant`, sameBox(m0.hdr, m1.hdr) && sameBox(m1.hdr, m2.hdr) && sameBox(m2.hdr, m3.hdr));
    ok(`[${width}] .fm-modal-main fills #main constantly (c1 -> c2 -> c1)`, sameBox(m1.modal, m2.main) && sameBox(m1.modal, m2.modal) && sameBox(m2.modal, m3.modal));
    ok(`[${width}] .fm-input-bar constant (c1 -> c2 -> c1)`, sameBox(m1.bar, m2.bar) && sameBox(m2.bar, m3.bar));
    ok(`[${width}] .fm-flow constant (c1 -> c2 -> c1)`, m1.flow && sameBox(m1.flow, m2.flow) && sameBox(m2.flow, m3.flow));
    // ── 核心验收：顶栏中央身份块在社交态对话切换时宽度/位置恒定 ──
    ok(`[${width}] header-center box constant across conversation switch`, sameBox(m1.hCenter, m2.hCenter, 0.5) && sameBox(m2.hCenter, m3.hCenter, 0.5),
      `c1=${JSON.stringify(m1.hCenter)} c2=${JSON.stringify(m2.hCenter)} c1'=${JSON.stringify(m3.hCenter)}`);
    ok(`[${width}] header-center width is pinned (inline width set in social mode)`, typeof m1.hCenterW === 'string' && m1.hCenterW.endsWith('px') && m1.hCenterW === m2.hCenterW && m2.hCenterW === m3.hCenterW,
      `w=${m1.hCenterW}/${m2.hCenterW}/${m3.hCenterW}`);
    ok(`[${width}] header-center truncates long name (no overlap with left/right)`,
      m2.hCenter.x >= m2.hdr.x && m2.hCenter.right <= m2.hdr.right
      && m2.hCenter.x >= m2.hLeft.right - 1 && m2.hCenter.right <= m2.hRight.x + 1,
      `center=[${m2.hCenter.x}..${m2.hCenter.right}] left.right=${m2.hLeft.right} right.x=${m2.hRight.x}`);
    // ── 核心验收：右簇图标落位对话无关（切换零重排）──
    ok(`[${width}] header right/left icon seats constant across switch`, sameIcons(m1.icons, m2.icons) && sameIcons(m2.icons, m3.icons),
      `c1=${JSON.stringify(Object.fromEntries(Object.entries(m1.icons).map(([k, v]) => [k, v.x])))} c2=${JSON.stringify(Object.fromEntries(Object.entries(m2.icons).map(([k, v]) => [k, v.x])))}`);
    // ── hide-chain 截位对话无关（观测契约）──
    ok(`[${width}] hide-chain cut identical for every conversation`, JSON.stringify(m1.cut) === JSON.stringify(m2.cut) && JSON.stringify(m2.cut) === JSON.stringify(m3.cut),
      `cut=${JSON.stringify(m1.cut)}/${JSON.stringify(m2.cut)}/${JSON.stringify(m3.cut)}`);
    // ── fm 流滚动条隐藏（与 #chat 同标准：布局宽度恒定）──
    ok(`[${width}] .fm-flow scrollbar hidden (layout width = content width)`, m1.flowScrollbar && m1.flowScrollbar.sw === 'none' && !m1.flowScrollbar.gutted,
      JSON.stringify(m1.flowScrollbar));
    ok(`[${width}] zero page scroll`, m1.scrollY === 0 && m2.scrollY === 0 && m3.scrollY === 0);

    // ── 逐帧采样：切换全程（点击 → 稳定）主面板/会话列/中央块/右簇零移动 ──
    const PROBE_SELS = ['#main', '#sidebar', '#header .header-center', '#header .header-right', '#header .header-left', '.fm-modal-main'];
    const probePromise = page.evaluate((sels) => {
      return new Promise((resolve) => {
        const snap = () => sels.map((s) => {
          const el = document.querySelector(s);
          if (!el) return null;
          const b = el.getBoundingClientRect();
          return [+b.x.toFixed(2), +b.width.toFixed(2)];
        });
        const frames = [];
        let stopped = false;
        const tick = () => {
          if (!stopped) frames.push(snap());
          if (frames.length < 240 && !stopped) requestAnimationFrame(tick);
        };
        requestAnimationFrame(tick);
        /** @type {any} */ (window).__stopProbe = () => { stopped = true; resolve(frames); };
      });
    }, PROBE_SELS);
    await page.click('#fm-conversations .fm-conv-row[data-conversation-id="c2"]');
    await page.waitForTimeout(500);
    await page.evaluate(() => window.__stopProbe && window.__stopProbe());
    const frames = await probePromise;
    let maxShift = 0;
    let worst = '';
    for (const f of frames) {
      f.forEach((pair, i) => {
        const base = frames[0][i];
        if (!pair || !base) return;
        const dx = Math.abs(pair[0] - base[0]);
        const dw = Math.abs(pair[1] - base[1]);
        if (Math.max(dx, dw) > maxShift) { maxShift = Math.max(dx, dw); worst = PROBE_SELS[i]; }
      });
    }
    ok(`[${width}] per-frame geometry drift ≤ 0.5px during whole switch`, maxShift <= 0.5, `max=${maxShift.toFixed(2)}px on ${worst} frames=${frames.length} sels=${PROBE_SELS.join(',')}`);

    await session.close();
  }

  // ══ 2. 阶段 B 断言（组件复用）══════════════════════════════════════════════
  // 2a. 主会话与社交对话的 footer 由同一基座装配（.duration-badge 根 + 时间 + 分隔）
  {
    const session = await createSession(browser, { width: 1280, height: 800, clock: FIXED, apiStubs: API_STUBS });
    await session.boot({ config: { llm: { providers: {} }, features: { friends: true } } });
    const { page } = session;
    await page.waitForTimeout(300);
    const footprints = await page.evaluate(async (fixed) => {
      // 主会话 footer：走真实 chatItem.messageFooter 装配（durationBadges = A 侧字段映射）
      const { createMsgFooterBadge } = await import('/js/chat/durationBadges.js');
      // 社交 footer：走真实 bubbleEl 依赖的 chatItem.messageFooter（经 messages.js 的 spec 面）
      const { messageFooter } = await import('/js/chatItem.js');
      const mod = await import('/js/chatUi.js');
      const mainFoot = createMsgFooterBadge(fixed, 'hello world');
      const socialFoot = messageFooter({
        extraClass: 'fm-msg-meta', dividerClass: 'fm-msg-divider', timeClass: 'fm-msg-time',
        alwaysTime: true, timestamp: fixed, timeFormat: 'clock', timeText: '09:00',
        copyText: 'hello world',
      });
      const shape = (el) => ({
        root: el.className,
        hasTime: !!el.querySelector('.duration-badge-time, .fm-msg-time'),
        timeIsDurationBadgeTime: !!el.querySelector('.duration-badge-time'),
        hasDivider: !!el.querySelector('.duration-badge-divider, .fm-msg-divider'),
        hasCopy: !!el.querySelector('.msg-copy'),
      });
      return { main: shape(mainFoot), social: shape(socialFoot), sameFactory: typeof mod.chatFooter === 'function' };
    }, FIXED);
    ok('stage B: footer time uses the shared duration-badge-time element on BOTH sides', footprints.main.timeIsDurationBadgeTime && footprints.social.timeIsDurationBadgeTime, JSON.stringify(footprints));
    ok('stage B: both footers carry the divider element from the shared base', footprints.main.hasDivider && footprints.social.hasDivider);
    ok('stage B: both footers carry the shared copy button', footprints.main.hasCopy && footprints.social.hasCopy);

    // 2b. 附件预览共享模块：主会话与社交 composer 消费同一 renderAttachmentFace 面
    const att = await page.evaluate(async () => {
      const { renderAttachmentFace, attachmentRemoveButton } = await import('/js/chat/attachmentFace.js');
      const mk = (a) => {
        const host = document.createElement('div');
        host.appendChild(renderAttachmentFace(a, { rm: attachmentRemoveButton(() => {}) }));
        return {
          thumb: !!host.querySelector('.att-thumb-wrap > img.att-thumb'),
          file: !!host.querySelector('.att-file .att-file-name'),
          remove: !!host.querySelector('.att-remove'),
        };
      };
      return {
        image: mk({ type: 'image', name: 'a.png', src: 'data:image/png;base64,AAAA', mime: 'image/png' }),
        file: mk({ type: 'file', name: 'b.pdf', size: 1234 }),
      };
    }).catch((e) => ({ error: String(e && e.message || e) }));
    if (att.error) {
      ok('stage B: shared attachment face module consumes both sides', false, att.error);
    } else {
      ok('stage B: shared attachment face renders image thumb + remove', att.image.thumb && att.image.remove);
      ok('stage B: shared attachment face renders file chip + remove', att.file.file && att.file.remove);
    }

    // 2c. 社交 composer 挂上预发送附件条（与主会话同标准：.att-thumb/.att-file/.att-remove）
    await page.click('#messages-btn');
    await page.waitForTimeout(300);
    await page.click('#fm-conversations .fm-conv-row[data-conversation-id="c1"]');
    await page.waitForTimeout(400);
    const fmAtt = await page.evaluate(() => {
      const input = document.querySelector('.fm-input-bar .fm-input');
      if (!input) return { error: 'no fm input' };
      const dt = new DataTransfer();
      const png = new Uint8Array([137, 80, 78, 71, 13, 10, 26, 10, 0, 0, 0, 13, 73, 72, 68, 82, 0, 0, 0, 1, 0, 0, 0, 1, 8, 6, 0, 0, 0, 31, 21, 196, 137, 0, 0, 0, 10, 73, 68, 65, 84, 120, 156, 99, 0, 1, 0, 0, 5, 0, 1, 13, 10, 45, 180, 0, 0, 0, 0, 73, 69, 78, 68, 174, 66, 96, 130]);
      dt.items.add(new File([png], 'fm-pending.png', { type: 'image/png' }));
      input.dispatchEvent(new ClipboardEvent('paste', { bubbles: true, cancelable: true, clipboardData: dt }));
      return { ok: true };
    });
    await page.waitForTimeout(400);
    const stripState = await page.evaluate(() => {
      const bar = document.querySelector('.fm-input-bar');
      const strip = bar && (bar.querySelector('.fm-att-strip') || bar.querySelector('#attachment-preview'));
      const chips = strip ? strip.querySelectorAll('.att-thumb-wrap, .att-file').length : 0;
      const rm = strip ? strip.querySelectorAll('.att-remove').length : 0;
      return { hasStrip: !!strip, chips, rm, cls: strip ? strip.className : null };
    });
    if (fmAtt.error) {
      ok('stage B: social composer paste queues a pending attachment', false, fmAtt.error);
    } else {
      ok('stage B: social composer paste queues a pending attachment in the shared strip', stripState.hasStrip && stripState.chips >= 1 && stripState.rm >= 1, JSON.stringify(stripState));
    }

    // 2d. 发出的文件消息卡：主会话与社交用同一 popArtifacts 卡组件
    const card = await page.evaluate(async () => {
      const { buildFileCard } = await import('/js/popArtifacts.js');
      const el = buildFileCard({ name: 'report.pdf', size: 2048 }, {});
      return { cls: el.className, hasName: !!el.querySelector('.fc-name, .att-file-name, [class*="name"]') };
    }).catch((e) => ({ error: String(e && e.message || e) }));
    if (card.error) ok('stage B: file card shared component reachable', false, card.error);
    else ok('stage B: file card built by shared popArtifacts.buildFileCard', /file-card/.test(card.cls), card.cls);

    await session.close();
  }
} finally {
  await browser.close();
}

console.log(`\nSummary: ${checks - failures}/${checks} passed (${failures} failed)`);
if (failures > 0) process.exit(1);
