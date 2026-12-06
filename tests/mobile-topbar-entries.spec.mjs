#!/usr/bin/env node
// tests/mobile-topbar-entries.spec.mjs — 手机端控制台四颗入口启用判据
// （作者报障 2026-12-06 08:3x 逐字：「联系人 好友 项目 后台智能体 是不是还是对
// 手机端隐藏了 反正我现在在手机端看不到 要启用」）。
//
// 判据（真渲染，零端口静态装置 = visual-harness 同族）：
//   M-vis-*   手机 390×844 深浅两档 × 四颗入口：解析到入口节点后实测
//             boundingBox 在视口内、宽高 > 0、computed display 非 none、
//             visibility 可见、opacity > 0。
//   M-layout-* 窄屏不挤爆：四颗入口两两不重叠、不越出视口、也不与顶缘身份头/
//             双钮/底 dock 相交（重叠 = 裁切/盖压的前兆，一律红）。
//   M-open-*  点击命中盒（真鼠标点击）后目标面 `.mobile-page[data-page=…].live`
//             出现且尺寸 > 0（后台智能体另断言收编面 #bg-dropdown 尺寸 > 0 且非
//             hidden）。
//   D-*       桌面 1440×900 零变化：四个桌面入口节点 + 活动条/顶栏/侧栏/顶带/
//             #chat/#input-area 的 boundingBox 与 computed 指纹，与本批**改前树**
//             那次运行写下的 <out>/<compare-tag>.json 逐值比对。
//
// 用法（改前红 / 改后绿 双跑，同一脚本同一载荷）：
//   node tests/mobile-topbar-entries.spec.mjs --web-root <改前树>/web --tag before
//   node tests/mobile-topbar-entries.spec.mjs --web-root src/main/resources/web --tag after --compare-tag before
// 产物：<out>/<tag>-*.png + <out>/<tag>.json；任何一条 FAIL ⇒ exit 1。

import { mkdirSync, writeFileSync, readFileSync, existsSync } from 'node:fs';
import { join, isAbsolute } from 'node:path';
import { ROOT, loadPlaywright, launchBrowser, createSession, settle, setWebRoot } from '../scripts/lib/visual-harness.mjs';

const argv = process.argv.slice(2);
const valOf = (f, d = null) => { const i = argv.indexOf(f); return i >= 0 && argv[i + 1] ? argv[i + 1] : d; };
const WEB_ROOT = valOf('--web-root', 'src/main/resources/web');
const TAG = valOf('--tag', 'after');
const COMPARE_TAG = valOf('--compare-tag', TAG === 'after' ? 'before' : 'after');
const OUT = valOf('--out', 'reports-evidence/mobile-topbar-entries-20261206');

setWebRoot(isAbsolute(WEB_ROOT) ? WEB_ROOT : join(ROOT, WEB_ROOT));
mkdirSync(OUT, { recursive: true });

const MOBILE = { width: 390, height: 844 };
const DESKTOP = { width: 1440, height: 900 };
const THEMES = ['light', 'dark'];
const ENTRY_OPEN_TIMEOUT_MS = 4000;

const API_STUBS = {
  '/api/nf-authcheck': { status: 204 },
  '/api/neblink/status': {
    body: {
      loggedIn: true,
      device: { id: 'd1', name: 'DESKTOP-SPE3UDA', platform: 'windows', displayName: '本机', email: 'kaimashiro@qq.com' },
      peers: [{ id: 'd2', deviceId: 'd2', name: 'MacBook-Pro', platform: 'macos', online: true }],
    },
  },
  '/api/projects': { body: { projects: [{ name: 'Kai BP', workspace: 'D:\\projects\\kai-bp', agentFile: '', createdAt: 1793940000000, description: 'BP' }], unmounted: [] } },
  '/api/canvas-favorites': { body: { list: [] } },
  '/api/plugins': { body: { plugins: [{ name: 'stand-dev', version: '1.0.0', enabled: true, description: 'dev' }] } },
  '/api/usage': { body: { summary: { totalTokens: 100, totalCost: 0 }, byModel: [] } },
  '/api/reminders': { body: { reminders: [] } },
  '/api/delegates': { body: {} },
  '/api/subagent-tasks': { body: { tasks: [] } },
};

/**
 * 四颗入口的解析梯：**改后树**首选本批新增的顶栏入口钮
 * （`#mobile-console-entries [data-console-entry=…]`）；改前树没有该钮，梯子退到
 * 桌面那颗同语义入口（活动条钮 / 顶栏右簇指示器）—— 改前跑的读数因此不是
 * 「查无节点」而是**实测到的隐藏态**（display:none / 0×0），红得有内容。
 */
const ENTRIES = [
  { id: 'contacts', zh: '联系人', page: 'contacts', ladder: ['#mobile-console-entries [data-console-entry="contacts"]', '#contacts-btn'] },
  { id: 'friends', zh: '好友', page: 'messages', ladder: ['#mobile-console-entries [data-console-entry="friends"]', '#messages-btn'] },
  { id: 'projects', zh: '项目', page: 'projects', ladder: ['#mobile-console-entries [data-console-entry="projects"]', '#projects-btn'] },
  { id: 'bgagents', zh: '后台智能体', page: 'background', ladder: ['#mobile-console-entries [data-console-entry="bgagents"]', '#bgagent-indicator'] },
];

const MOBILE_MEASURE = (entries) => {
  const vis = (el) => !!el && el.getClientRects().length > 0;
  const box = (el) => {
    const r = el.getBoundingClientRect();
    return { x: +r.x.toFixed(2), y: +r.y.toFixed(2), w: +r.width.toFixed(2), h: +r.height.toFixed(2) };
  };
  const state = (el) => {
    if (!el) return null;
    const cs = getComputedStyle(el);
    return {
      display: cs.display, visibility: cs.visibility, opacity: cs.opacity,
      pointerEvents: cs.pointerEvents, rect: box(el), visible: vis(el),
    };
  };
  const vw = window.innerWidth; const vh = window.innerHeight;
  const inViewport = (r) => r.w > 0 && r.h > 0 && r.x >= 0 && r.y >= 0 && r.x + r.w <= vw + 0.5 && r.y + r.h <= vh + 0.5;
  const intersect = (a, b) => a.w > 0 && b.w > 0 && a.x < b.x + b.w && b.x < a.x + a.w && a.y < b.y + b.h && b.y < a.y + a.h;
  const mine = {};
  for (const e of entries) {
    let el = null; let hitSel = null;
    for (const sel of e.ladder) { const n = document.querySelector(sel); if (n) { el = n; hitSel = sel; break; } }
    mine[e.id] = { ...(state(el) || { present: false }), selector: hitSel };
  }
  const row = document.getElementById('mobile-console-entries');
  const neighbours = {};
  const neighSelectors = {
    identityHead: '#agent-avatar-btn', tasksFab: '#mobile-fab-layer [data-chrome="tasks"]',
    searchFab: '#mobile-fab-layer [data-chrome="search"]', dock: '#mobile-dock',
    edgeFade: '#g2-edge-fade', band: '#top-overlays', chat: '#chat',
  };
  for (const [k, sel] of Object.entries(neighSelectors)) {
    const el = document.querySelector(sel);
    neighbours[k] = el ? { ...box(el), display: getComputedStyle(el).display } : null;
  }
  const overlaps = [];
  const ids = entries.map((e) => e.id);
  for (let i = 0; i < ids.length; i += 1) {
    for (let j = i + 1; j < ids.length; j += 1) {
      const a = mine[ids[i]]; const b = mine[ids[j]];
      if (a.rect && b.rect && intersect(a.rect, b.rect)) overlaps.push(`${ids[i]}x${ids[j]}`);
    }
  }
  for (const id of ids) {
    const a = mine[id];
    if (!a.rect) continue;
    for (const k of ['identityHead', 'tasksFab', 'searchFab', 'dock']) {
      if (neighbours[k] && intersect(a.rect, neighbours[k])) overlaps.push(`${id}x${k}`);
    }
  }
  return {
    mobileLayer: document.body.classList.contains('mobile-layer'),
    viewport: { w: vw, h: vh },
    entries: mine,
    row: row ? { ...state(row), entryCount: row.querySelectorAll('[data-console-entry]').length } : null,
    inViewport: Object.fromEntries(ids.map((id) => [id, mine[id].rect ? inViewport(mine[id].rect) : false])),
    overlaps,
    neighbours,
    livePages: [...document.querySelectorAll('.mobile-page.live')].map((p) => p.dataset.page || null),
    bgFace: (() => {
      const f = document.getElementById('bg-dropdown');
      return f ? { ...box(f), display: getComputedStyle(f).display, hidden: f.classList.contains('hidden') } : null;
    })(),
  };
};

const DESKTOP_FINGERPRINT = () => {
  const box = (el) => {
    const r = el.getBoundingClientRect();
    return { x: +r.x.toFixed(2), y: +r.y.toFixed(2), w: +r.width.toFixed(2), h: +r.height.toFixed(2) };
  };
  const nodes = {
    contacts: '#contacts-btn', friends: '#messages-btn', projects: '#projects-btn',
    bgagents: '#bgagent-indicator', activityBar: '#activity-bar', header: '#header',
    sidebar: '#sidebar', band: '#top-overlays', chat: '#chat', inputArea: '#input-area',
    dock: '#mobile-dock',
  };
  const out = { mobileLayer: document.body.classList.contains('mobile-layer'), viewport: { w: window.innerWidth, h: window.innerHeight }, nodes: {} };
  for (const [k, sel] of Object.entries(nodes)) {
    const el = document.querySelector(sel);
    if (!el) { out.nodes[k] = { present: false }; continue; }
    const cs = getComputedStyle(el);
    out.nodes[k] = { present: true, rect: box(el), display: cs.display, visibility: cs.visibility, opacity: cs.opacity };
  }
  // 本批新增的入口行节点（静态在 index.html）：桌面腿**不进逐值比对集**（改前树
  // 没有这个节点，拿它比对必然报差异），改由独立判据断言「在场即零足迹」。
  const rowEl = document.getElementById('mobile-console-entries');
  out.extra = {
    entryRow: rowEl
      ? { present: true, rect: box(rowEl), display: getComputedStyle(rowEl).display, visibility: getComputedStyle(rowEl).visibility }
      : { present: false },
  };
  return out;
};

const checks = [];
const shots = [];
const report = { tag: TAG, webRoot: WEB_ROOT, compareTag: COMPARE_TAG, runs: [], checks, shots, failures: 0 };

function record(id, ok, detail) {
  checks.push({ id, ok: !!ok, detail });
  if (!ok) report.failures += 1;
  console.log(`  ${ok ? 'PASS' : 'FAIL'}  ${id}  ${detail ? JSON.stringify(detail) : ''}`);
}

async function shootTo(page, name) {
  const path = join(OUT, `${name}.png`);
  await page.screenshot({ path, animations: 'disabled' });
  shots.push(path);
  return path;
}

async function waitLive(page, pageId, timeout = ENTRY_OPEN_TIMEOUT_MS) {
  const t0 = Date.now();
  while (Date.now() - t0 < timeout) {
    const r = await page.evaluate((id) => {
      const el = document.querySelector(`.mobile-page[data-page="${id}"].live`);
      if (!el) return null;
      const b = el.getBoundingClientRect();
      return { w: +b.width.toFixed(2), h: +b.height.toFixed(2), x: +b.x.toFixed(2), y: +b.y.toFixed(2) };
    }, pageId);
    if (r) return { ok: true, rect: r, waitedMs: Date.now() - t0 };
    await page.waitForTimeout(80);
  }
  return { ok: false, waitedMs: Date.now() - t0 };
}

async function backHome(page) {
  await page.evaluate(async () => {
    const nav = await import('/js/mobile/navController.js');
    nav.popToRoot();
    nav.dockTo('chat');
  });
  await settle(page, 220);
}

/** 围观钮灰态测量（W 组判据）：只读 DOM/CSSOM，零推导。 */
const WATCH_MEASURE = (sid) => {
  const el = document.querySelector(`[data-bg-watch="${sid}"]`);
  if (!el) return { present: false };
  const r = el.getBoundingClientRect();
  const cs = getComputedStyle(el);
  const vw = window.innerWidth; const vh = window.innerHeight;
  return {
    present: true,
    rect: { x: +r.x.toFixed(2), y: +r.y.toFixed(2), w: +r.width.toFixed(2), h: +r.height.toFixed(2) },
    inViewport: r.width > 0 && r.height > 0 && r.x >= 0 && r.y >= 0 && r.x + r.width <= vw + 0.5 && r.y + r.height <= vh + 0.5,
    ariaDisabled: el.getAttribute('aria-disabled'),
    nativeDisabled: el.disabled === true,
    hasDisabledAttr: el.hasAttribute('disabled'),
    title: el.getAttribute('title'),
    ariaLabel: el.getAttribute('aria-label'),
    tabIndex: el.tabIndex,
    opacity: cs.opacity,
    pointerEvents: cs.pointerEvents,
    focusable: (() => { el.focus(); return document.activeElement === el; })(),
  };
};

async function run() {
  const pwRes = loadPlaywright();
  const pw = pwRes.mod.playwright || pwRes.mod;
  const { browser, label } = await launchBrowser(pw);
  console.log(`[mobile-topbar-entries] browser=${label} webRoot=${WEB_ROOT} tag=${TAG} compare=${COMPARE_TAG}`);

  // ── 手机档：390×844 深浅两档 × 四颗入口 ────────────────────────────────
  for (const theme of THEMES) {
    const s = await createSession(browser, { width: MOBILE.width, height: MOBILE.height, colorScheme: theme, isMobile: true, hasTouch: true, apiStubs: API_STUBS });
    await s.boot({ config: { llm: { providers: {} }, features: {} }, sessionId: 'visual-root' });
    await settle(s.page, 600);
    const shotBase = `mobile-topbar-entries-${TAG}-390x844-${theme}`;
    await shootTo(s.page, `${shotBase}-home`);
    const m = await s.page.evaluate(MOBILE_MEASURE, ENTRIES);
    report.runs.push({ view: 'mobile', theme, measured: m });
    console.log(`[mobile ${MOBILE.width}x${MOBILE.height} ${theme}] mobileLayer=${m.mobileLayer} row=${JSON.stringify(m.row && m.row.rect)}`);

    for (const e of ENTRIES) {
      const t = m.entries[e.id] || { present: false };
      const visibleOk = t.present !== false && t.visible === true && t.display !== 'none'
        && t.visibility !== 'hidden' && Number(t.opacity) > 0
        && !!t.rect && t.rect.w > 0 && t.rect.h > 0 && m.inViewport[e.id] === true;
      record(`M-vis-${e.id}-${theme}`, visibleOk, {
        selector: t.selector || null, display: t.display || null, visibility: t.visibility || null,
        rect: t.rect || null, inViewport: m.inViewport[e.id],
      });
    }
    record(`M-layout-${theme}`, m.overlaps.length === 0, { overlaps: m.overlaps, row: m.row ? m.row.rect : null });

    for (const e of ENTRIES) {
      const t = m.entries[e.id] || {};
      const clickable = t.visible === true && !!t.rect && t.rect.w > 0 && t.rect.h > 0;
      if (!clickable) {
        record(`M-open-${e.id}-${theme}`, false, { reason: 'entry not visible/clickable in the mobile console', rect: t.rect || null });
        continue;
      }
      const owned = e.ladder[0];
      const btn = (await s.page.$(owned)) ? owned : e.ladder[1];
      await s.page.click(btn, { force: true });
      const opened = await waitLive(s.page, e.page);
      await shootTo(s.page, `${shotBase}-${e.id}-open`);
      let bgOk = true; let bgRect = null;
      if (e.id === 'bgagents') {
        bgRect = await s.page.evaluate(() => {
          const f = document.getElementById('bg-dropdown');
          if (!f) return null;
          const b = f.getBoundingClientRect();
          return { w: +b.width.toFixed(2), h: +b.height.toFixed(2), hidden: f.classList.contains('hidden') };
        });
        bgOk = !!bgRect && bgRect.w > 0 && bgRect.h > 0 && bgRect.hidden === false;
      }
      record(`M-open-${e.id}-${theme}`, opened.ok && opened.rect.w > 0 && opened.rect.h > 0 && bgOk, {
        page: e.page, live: opened.ok, rect: opened.rect || null, waitedMs: opened.waitedMs, bgFace: bgRect,
      });
      await backHome(s.page);
    }
    await s.close();
  }

  // ── 围观钮灰态（作者追加令 2026-12-06：讨厌静默失败，灰了必须给解释）────────
  // 判据（390×844，真点击，断言 DOM 文案节点，不靠截图）：灰态必须
  //   ① 语义灰 = aria-disabled="true" + 原生 disabled 缺席（原生 disabled 吞点击、
  //      触屏不渲染 title ⇒ 不会说话的死按钮）；
  //   ② 视觉灰保留族内既有 0.5 档（数值不新造）；
  //   ③ 无障碍：title/aria-label 在、键盘可聚焦（tabIndex ≥ 0 且真的拿到焦点）；
  //   ④ 点一下 ⇒ 出现**带理由**的已知文案可见提示，且不发索票帧（引擎此刻只会拒绝，
  //      省一趟往返、同一事实不播报两次）。
  {
    const WATCH_SID = 'watch-idle-agent';
    const w = await createSession(browser, { width: MOBILE.width, height: MOBILE.height, colorScheme: 'light', isMobile: true, hasTouch: true, apiStubs: API_STUBS });
    await w.boot({ config: { llm: { providers: {} }, features: {} }, sessionId: 'visual-root' });
    await settle(w.page, 500);
    // 注入「挂载 browserWatch 但无活跃会话」的快照行（与引擎 activeAgents 同一条合并单点）。
    await w.page.evaluate(async (sid) => {
      const st = (await import('/js/state.js')).default;
      st.ws.onmessage({
        data: JSON.stringify({
          type: 'activeAgents',
          agents: [{
            sessionId: sid, agentId: sid, rootSessionId: 'visual-root', agentName: 'BU-agent',
            kind: 'Delegate', status: 'Processing', active: true,
            browserWatch: { available: true, session: false, takingOver: false, pendingRequest: null },
          }],
        }),
      });
    }, WATCH_SID);
    await w.page.evaluate(async () => { const nav = await import('/js/mobile/navController.js'); nav.navigateTo('background'); });
    await waitLive(w.page, 'background');
    await settle(w.page, 400);
    await w.page.waitForSelector(`[data-bg-watch="${WATCH_SID}"]`, { timeout: 8000 }).catch(() => {});
    const wm = await w.page.evaluate(WATCH_MEASURE, WATCH_SID);
    report.runs.push({ view: 'mobile', theme: 'light', watch: wm });
    record('W-grey-aria', !!(wm.present && wm.ariaDisabled === 'true' && wm.nativeDisabled === false
      && !wm.hasDisabledAttr && wm.pointerEvents !== 'none'), { present: wm.present, ariaDisabled: wm.ariaDisabled, nativeDisabled: wm.nativeDisabled, hasDisabledAttr: wm.hasDisabledAttr, pointerEvents: wm.pointerEvents, rect: wm.rect, inViewport: wm.inViewport });
    record('W-grey-visual', !!(wm.present && wm.opacity === '0.5'), { opacity: wm.opacity });
    record('W-grey-a11y', !!(wm.present && wm.title && wm.ariaLabel && wm.tabIndex >= 0 && wm.focusable === true),
      { title: wm.title, ariaLabel: wm.ariaLabel, tabIndex: wm.tabIndex, focusable: wm.focusable });
    // 点击 ⇒ 已知文案可见提示 + 零索票帧。
    const sentBefore = await w.page.evaluate(() => (window.__wsSent || []).filter((f) => f.type === 'browserWatchTicket').length);
    if (wm.present && wm.rect && wm.rect.w > 0) await w.page.click(`[data-bg-watch="${WATCH_SID}"]`, { force: true });
    await settle(w.page, 450);
    const toast = await w.page.evaluate(() => {
      const nodes = [...document.querySelectorAll('.nebflow-toast-msg, .cnx-pill-title, .cnx-pill-text')];
      const hit = nodes.filter((n) => /暂无活跃浏览器会话/.test(n.textContent || ''));
      return {
        count: hit.length,
        texts: hit.map((n) => (n.textContent || '').trim()),
        cls: hit.map((n) => n.className),
        visible: hit.map((n) => n.getClientRects().length > 0),
      };
    });
    const sentAfter = await w.page.evaluate(() => (window.__wsSent || []).filter((f) => f.type === 'browserWatchTicket').length);
    await shootTo(w.page, `mobile-topbar-entries-${TAG}-390x844-light-watch-grey-click`);
    record('W-click-toast', !!(toast.count > 0 && toast.visible.every(Boolean)
      && toast.texts.some((t) => /围观未开启/.test(t)) && sentAfter === sentBefore),
    { toast, ticketsBefore: sentBefore, ticketsAfter: sentAfter });
    await w.close();
  }

  // ── 桌面档：1440×900 零变化（与改前树逐值比对）──────────────────────────
  const d = await createSession(browser, { width: DESKTOP.width, height: DESKTOP.height, colorScheme: 'light', apiStubs: API_STUBS });
  await d.boot({ config: { llm: { providers: {} }, features: {} }, sessionId: 'visual-root' });
  await settle(d.page, 600);
  const fp = await d.page.evaluate(DESKTOP_FINGERPRINT);
  await shootTo(d.page, `mobile-topbar-entries-${TAG}-1440x900-desktop`);
  await d.close();
  await browser.close();

  report.desktop = fp;
  writeFileSync(join(OUT, `${TAG}.json`), JSON.stringify(report, null, 1));

  record('D-mobile-layer-off', fp.mobileLayer === false, { mobileLayer: fp.mobileLayer });
  for (const id of ['contacts', 'friends', 'projects']) {
    const n = fp.nodes[id];
    record(`D-entry-${id}`, !!(n && n.present && n.rect.w > 0 && n.rect.h > 0 && n.display !== 'none'), { node: n });
  }
  // 新增入口行在桌面=零足迹（静态节点 + CSS display:none）：外观与行为零变化
  // 指的就是这一条 —— 节点在场但不占位、不绘制、不参与点击。
  {
    const row = fp.extra && fp.extra.entryRow;
    record('D-entry-row-hidden', !!(row && row.present && row.display === 'none'
      && row.rect.w === 0 && row.rect.h === 0), { row });
  }
  const peer = join(OUT, `${COMPARE_TAG}.json`);
  // 对照组来源两级：①同一次双跑写下的 <out>/<compare-tag>.json（本批改前树读数，
  // 交付/评审时用）；②仓库内登记的改前树桌面指纹（tests/mobile-topbar-entries.desktop-
  // baseline.json，随提交分发）—— CI 只有改后树，靠它证明「桌面零变化」。
  const CONTROL = join(ROOT, 'tests/mobile-topbar-entries.desktop-baseline.json');
  const source = existsSync(peer) ? { kind: 'run', path: peer } : (existsSync(CONTROL) ? { kind: 'control', path: CONTROL } : null);
  if (!source) {
    record('D-zero-change', false, { reason: `no comparison source: neither ${peer} nor ${CONTROL}` });
  } else {
    const before = JSON.parse(readFileSync(source.path, 'utf8')).desktop;
    const diffs = [];
    for (const key of Object.keys(before.nodes || {})) {
      const a = JSON.stringify(before.nodes[key]);
      const b = JSON.stringify((fp.nodes || {})[key]);
      if (a !== b) diffs.push({ node: key, before: before.nodes[key], after: (fp.nodes || {})[key] });
    }
    record('D-zero-change', diffs.length === 0, { source: source.kind, comparedNodes: Object.keys(before.nodes || {}).length, diffs });
  }

  const passed = checks.filter((c) => c.ok).length;
  const failed = checks.length - passed;
  report.passed = passed;
  report.failed = failed;
  writeFileSync(join(OUT, `${TAG}.json`), JSON.stringify(report, null, 1));
  console.log(`[mobile-topbar-entries] tag=${TAG} checks=${checks.length} PASS=${passed} FAIL=${failed} out=${OUT}`);
  process.exit(failed === 0 ? 0 : 1);
}

run().catch((e) => { console.error(e); process.exit(1); });
