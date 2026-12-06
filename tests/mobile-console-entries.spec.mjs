#!/usr/bin/env node
// tests/mobile-console-entries.spec.mjs — 手机端「入口归属」判据
// （作者令 2026-12-06 14:37 逐字：「这个是不是做错了 消息和联系人是加载不出数据
//  项目和后台智能体应该显示在工作台 看看以前的设计」；前身 = 同目录
//  mobile-topbar-entries.spec.mjs，顶带四入口批的判据 —— 本批整排撤除顶带入口、
//  恢复工作台两行，故判据面随之换代改名，量测装置（visual-harness）不变）。
//
// 判据（真渲染、真鼠标、零端口静态装置 = visual-harness 同族）：
//   A-topbar-*    同一目的地不许两套入口：顶带行 #mobile-console-entries 必须**不在**；
//                 改前树它在场 —— 且在场上**点不到**（行落 #top-overlays 的 z-index:1，
//                 被 #mobile-pages 的 156 压住，elementFromPoint 取回的是下层列表行），
//                 这一条就是「补入口治不了打不开」的机械证据。
//   H-hub-*       手机 390×844 深浅两档：工作台内「项目」「后台智能体」两行在场、
//                 可见、可点（元素中心命中自身）。
//   H-open-*      点行 → 目标页 .live + **真实数据**（项目 = .project-card 条目数 > 0；
//                 后台 = #bg-dropdown 非 hidden 且 .bg-task-row 行数 > 0）。
//   E-empty-*     空数据场景：同一入口不许白屏 —— 项目空态块 .team-empty 有文案、
//                 后台空态文案「当前无运行中的后台任务」在场。
//   D-dock-*      消息/联系人 = 底 dock 根键唯一入口，点开**有数据**
//                 （#fm-conversations .fm-conv-row > 0 / #fm-contacts-body .fm-friend-row > 0）。
//   S-single-*    同一目的地只一处入口（dock 有消息/联系人键 ⇔ 顶带无重复；工作台有
//                 两行 ⇔ 顶带无项目/后台键）。
//   W-grey-*      围观钮灰态（作者追加令 2026-12-06「讨厌静默失败」）：aria-disabled
//                 + 有理由的可见提示 + 不发索票帧 —— 上一批的修，本批不许回退。
//   D-*           桌面 1440×900 零变化：11 个节点 boundingBox/computed 指纹与**改前树**
//                 那次运行写下的 <out>/<compare-tag>.json 或仓内登记的改前指纹逐值比对；
//                 并断言顶带入口行节点连节点都不存在（零足迹）。
//
// 用法（改前红 / 改后绿 双跑，同一脚本同一载荷）：
//   node tests/mobile-console-entries.spec.mjs --web-root <改前树>/web --tag before
//   node tests/mobile-console-entries.spec.mjs --tag after --compare-tag before
// 产物：<out>/<tag>-*.png + <out>/<tag>.json；任何一条 FAIL ⇒ exit 1。

import { mkdirSync, writeFileSync, readFileSync, existsSync } from 'node:fs';
import { join, isAbsolute } from 'node:path';
import { ROOT, loadPlaywright, launchBrowser, createSession, settle, setWebRoot } from '../scripts/lib/visual-harness.mjs';

const argv = process.argv.slice(2);
const valOf = (f, d = null) => { const i = argv.indexOf(f); return i >= 0 && argv[i + 1] ? argv[i + 1] : d; };
const WEB_ROOT = valOf('--web-root', 'src/main/resources/web');
const TAG = valOf('--tag', 'after');
const COMPARE_TAG = valOf('--compare-tag', TAG === 'after' ? 'before' : 'after');
const OUT = valOf('--out', 'reports-evidence/mobile-console-entries-20261206');

setWebRoot(isAbsolute(WEB_ROOT) ? WEB_ROOT : join(ROOT, WEB_ROOT));
mkdirSync(OUT, { recursive: true });

const MOBILE = { width: 390, height: 844 };
const DESKTOP = { width: 1440, height: 900 };
const THEMES = ['light', 'dark'];
const OPEN_TIMEOUT_MS = 5000;

const FRIEND_A = { userId: 'u1', username: 'alice', display_name: 'Alice', avatar: null };
const FRIEND_B = { userId: 'u2', username: 'bob', display_name: 'Bob', avatar: null };
const PROJECT = { name: 'Kai BP', workspace: 'D:\\projects\\kai-bp', agentFile: '', createdAt: 1793940000000, description: 'BP' };

/** 有数据的桩（与引擎真实接口同形；读数对照 = 条目数 > 0）。 */
const API_STUBS = {
  '/api/nf-authcheck': { status: 204 },
  '/api/neblink/status': {
    body: {
      loggedIn: true,
      device: { id: 'd1', name: 'DESKTOP-SPE3UDA', platform: 'windows', displayName: '本机', email: 'kaimashiro@qq.com' },
      peers: [{ id: 'd2', deviceId: 'd2', name: 'MacBook-Pro', platform: 'macos', online: true }],
    },
  },
  '/api/friends': { body: { friends: [FRIEND_A, FRIEND_B], incoming: [], outgoing: [] } },
  '/api/conversations': {
    body: [
      { conversationId: 'c1', friend: FRIEND_A, lastMessage: { body: 'hi', createdAt: 1793000000000 }, unreadCount: 0 },
      { conversationId: 'c2', friend: FRIEND_B, lastMessage: { body: 'yo', createdAt: 1793000001000 }, unreadCount: 0 },
    ],
  },
  '/api/bots': { body: { bots: [] } },
  '/api/projects': { body: { projects: [PROJECT], unmounted: [] } },
  '/api/canvas-favorites': { body: { list: [] } },
  '/api/plugins': { body: { plugins: [{ name: 'stand-dev', version: '1.0.0', enabled: true, description: 'dev' }] } },
  '/api/usage': { body: { summary: { totalTokens: 100, totalCost: 0 }, byModel: [] } },
  '/api/reminders': { body: { reminders: [] } },
  '/api/delegates': { body: {} },
  '/api/subagent-tasks': { body: { tasks: [] } },
};

/** 空数据桩（空态判据专用）：项目零行、零会话、零好友。 */
const API_STUBS_EMPTY = {
  ...API_STUBS,
  '/api/friends': { body: { friends: [], incoming: [], outgoing: [] } },
  '/api/conversations': { body: [] },
  '/api/projects': { body: { projects: [], unmounted: [] } },
};

/** 顶带旧入口行（改前树在场、改后树整排撤除）与四个目的地。 */
const TOPBAR_DESTINATIONS = ['contacts', 'friends', 'projects', 'bgagents'];

/**
 * 手机层入口面量测（一次求值拿全：顶带重复行、工作台两行、底 dock 键、目标页数据）。
 * 全部只读 DOM/CSSOM，零推导。
 */
const MOBILE_PROBE = () => {
  const box = (el) => {
    const r = el.getBoundingClientRect();
    return { x: +r.x.toFixed(2), y: +r.y.toFixed(2), w: +r.width.toFixed(2), h: +r.height.toFixed(2) };
  };
  const state = (el) => {
    if (!el) return { present: false };
    const cs = getComputedStyle(el);
    return { present: true, rect: box(el), display: cs.display, visibility: cs.visibility, opacity: cs.opacity };
  };
  const vw = window.innerWidth; const vh = window.innerHeight;
  /** 中心点命中判定：可见 ≠ 点得到（改前树顶带行的红就是这么来的）。 */
  const hitTest = (el) => {
    if (!el) return { present: false };
    const r = el.getBoundingClientRect();
    if (!r.width || !r.height) return { present: true, hittable: false, why: 'zero-box' };
    const hit = document.elementFromPoint(r.x + r.width / 2, r.y + r.height / 2);
    return {
      present: true, hittable: !!(hit && el.contains(hit)),
      hit: hit ? `${hit.tagName.toLowerCase()}${hit.id ? `#${hit.id}` : ''}.${typeof hit.className === 'string' ? hit.className : ''}` : null,
    };
  };
  const topRow = document.getElementById('mobile-console-entries');
  const topEntries = {};
  for (const id of ['contacts', 'friends', 'projects', 'bgagents']) {
    topEntries[id] = hitTest(document.querySelector(`#mobile-console-entries [data-console-entry="${id}"]`));
  }
  const hubRows = {};
  for (const page of ['projects', 'background']) {
    const sel = `.mobile-page[data-page="workbench"] .mf-hub-row[data-hub-page="${page}"]`;
    const el = document.querySelector(sel);
    const st = state(el);
    hubRows[page] = { ...st, selector: sel, inViewport: st.present ? (st.rect.w > 0 && st.rect.h > 0 && st.rect.x >= 0 && st.rect.y >= 0 && st.rect.x + st.rect.w <= vw + 0.5 && st.rect.y + st.rect.h <= vh + 0.5) : false, hit: hitTest(el), label: el ? (el.innerText || '').trim() : null };
  }
  const dockKeys = {};
  for (const id of ['messages', 'contacts', 'workbench']) {
    const el = document.querySelector(`#mobile-dock .dock-key[data-dock="${id}"]`);
    dockKeys[id] = { ...state(el), hit: hitTest(el) };
  }
  const livePages = [...document.querySelectorAll('.mobile-page.live')].map((p) => p.dataset.page || null);
  const bg = document.getElementById('bg-dropdown');
  return {
    mobileLayer: document.body.classList.contains('mobile-layer'),
    tier: document.documentElement.dataset.deviceTier || null,
    viewport: { w: vw, h: vh },
    topRow: { present: !!topRow, ...(topRow ? { rect: box(topRow), display: getComputedStyle(topRow).display } : {}) },
    topEntries,
    topEntryCount: document.querySelectorAll('[data-console-entry]').length,
    hubRows,
    dockKeys,
    livePages,
    livePage: livePages.length === 1 ? livePages[0] : null,
    counts: {
      convRows: document.querySelectorAll('.mobile-page[data-page="messages"] .fm-conv-row').length,
      convRowsAnywhere: document.querySelectorAll('#fm-conversations .fm-conv-row').length,
      friendRows: document.querySelectorAll('.mobile-page[data-page="contacts"] .fm-friend-row').length,
      projectCards: document.querySelectorAll('.mobile-page[data-page="projects"] .project-card').length,
      projectCardsAnywhere: document.querySelectorAll('.project-card').length,
      projectEmpty: document.querySelectorAll('.mobile-page[data-page="projects"] .team-empty').length,
      projectEmptyText: (document.querySelector('.mobile-page[data-page="projects"] .team-empty')?.innerText || '').trim(),
      projectEmptyState: document.querySelector('.mobile-page[data-page="projects"] [data-projects-state]')?.getAttribute('data-projects-state') || null,
      bgRows: document.querySelectorAll('#bg-dropdown .bg-task-row').length,
      bgEmptyText: (() => {
        const t = (document.getElementById('bg-dropdown')?.innerText || '').trim();
        return t.includes('当前无运行中的后台任务') ? '当前无运行中的后台任务' : null;
      })(),
    },
    bgFace: bg ? { ...box(bg), hidden: bg.classList.contains('hidden'), display: getComputedStyle(bg).display } : null,
    pageText: Object.fromEntries(['projects', 'background', 'messages', 'contacts'].map((id) => {
      const b = document.querySelector(`.mobile-page[data-page="${id}"] .mobile-page-body`);
      return [id, (b?.innerText || '').trim().slice(0, 120)];
    })),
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
  // 顶带入口行（上一批新增、本批撤除）：桌面零变化的一部分是「连节点都不存在」。
  out.extra = { topEntryRow: document.getElementById('mobile-console-entries') ? { present: true, rect: box(document.getElementById('mobile-console-entries')) } : { present: false } };
  return out;
};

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

/** 等目标页上屏（.live + 非零盒）。 */
async function waitLive(page, pageId, timeout = OPEN_TIMEOUT_MS) {
  const t0 = Date.now();
  while (Date.now() - t0 < timeout) {
    const r = await page.evaluate((id) => {
      const el = document.querySelector(`.mobile-page[data-page="${id}"].live`);
      if (!el) return null;
      const b = el.getBoundingClientRect();
      return { w: +b.width.toFixed(2), h: +b.height.toFixed(2) };
    }, pageId);
    if (r && r.w > 0 && r.h > 0) return { ok: true, rect: r, waitedMs: Date.now() - t0 };
    await page.waitForTimeout(80);
  }
  return { ok: false, waitedMs: Date.now() - t0 };
}

/** 等某个计数 > 0（真实数据上屏 = 异步腿，轮询到有界上限）。 */
async function waitCount(page, selector, timeout = OPEN_TIMEOUT_MS) {
  const t0 = Date.now();
  let last = 0;
  while (Date.now() - t0 < timeout) {
    last = await page.evaluate((sel) => document.querySelectorAll(sel).length, selector);
    if (last > 0) return { ok: true, count: last, waitedMs: Date.now() - t0 };
    await page.waitForTimeout(100);
  }
  return { ok: false, count: last, waitedMs: Date.now() - t0 };
}

/** 回聊天根（不动别的状态）。 */
async function backHome(page) {
  await page.evaluate(async () => {
    const m = await import('/js/mobile/navController.js');
    m.popToRoot();
    m.dockTo('chat');
  });
  await settle(page, 220);
}

/** 等站内通知（右下角 fixed 浮层，z-index 10000、4s 自落）退场。
 *  真机同款：它坐在 dock 右下键的座位上方，真鼠标点击会落到它身上 —— 断言入口
 *  可点之前必须先让它落掉，否则测的是通知而不是入口。 */
async function waitNoToast(page, timeout = 9000) {
  const t0 = Date.now();
  while (Date.now() - t0 < timeout) {
    const n = await page.evaluate(() => document.querySelectorAll('.nebflow-toast').length);
    if (n === 0) return true;
    await page.waitForTimeout(120);
  }
  return false;
}

async function clickDock(page, id) {
  await waitNoToast(page);
  await page.click(`#mobile-dock .dock-key[data-dock="${id}"]`, { force: true });
  await settle(page, 500);
}

/** 注入一条 activeAgents 帧（走真实 ws.js 分发，产品路径，不直写 DOM）。 */
async function injectAgents(page, sid) {
  await page.evaluate(async (agentSid) => {
    const st = (await import('/js/state.js')).default;
    st.ws.onmessage({
      data: JSON.stringify({
        type: 'activeAgents',
        agents: [{
          sessionId: agentSid, agentId: agentSid, rootSessionId: 'visual-root', agentName: 'BU-agent',
          kind: 'Delegate', status: 'Processing', active: true,
          browserWatch: { available: true, session: false, takingOver: false, pendingRequest: null },
        }],
      }),
    });
  }, sid);
  await settle(page, 200);
}

async function run() {
  const pwRes = loadPlaywright();
  const pw = pwRes.mod.playwright || pwRes.mod;
  const { browser, label } = await launchBrowser(pw);
  console.log(`[mobile-console-entries] browser=${label} webRoot=${WEB_ROOT} tag=${TAG} compare=${COMPARE_TAG}`);

  // ── 手机档：390×844 深浅两档（入口归属 + 目标面真实数据）───────────────────
  for (const theme of THEMES) {
    const s = await createSession(browser, { width: MOBILE.width, height: MOBILE.height, colorScheme: theme, isMobile: true, hasTouch: true, apiStubs: API_STUBS });
    await s.boot({ config: { llm: { providers: {} }, features: {} }, sessionId: 'visual-root' });
    await settle(s.page, 700);
    const shotBase = `mobile-console-entries-${TAG}-390x844-${theme}`;

    // ① 消息（底 dock 唯一入口）：点开必须有数据。
    await clickDock(s.page, 'messages');
    const msgsLive = await waitLive(s.page, 'messages');
    const convRows = await waitCount(s.page, '.mobile-page[data-page="messages"] .fm-conv-row');
    await shootTo(s.page, `${shotBase}-dock-messages`);
    record(`D-dock-messages-${theme}`, !!(msgsLive.ok && convRows.ok), { live: msgsLive, convRows });

    // ② 联系人（底 dock 唯一入口）：同上。
    await clickDock(s.page, 'contacts');
    const contactsLive = await waitLive(s.page, 'contacts');
    const friendRows = await waitCount(s.page, '.mobile-page[data-page="contacts"] .fm-friend-row');
    await shootTo(s.page, `${shotBase}-dock-contacts`);
    record(`D-dock-contacts-${theme}`, !!(contactsLive.ok && friendRows.ok), { live: contactsLive, friendRows });

    // ③ 顶带重复入口：改后树 = 整排不在（PASS）；改前树 = 在场但点不到（FAIL）。
    const topState = await s.page.evaluate(() => {
      const row = document.getElementById('mobile-console-entries');
      const ids = ['contacts', 'friends', 'projects', 'bgagents'];
      const hits = {};
      for (const id of ids) {
        const el = document.querySelector(`#mobile-console-entries [data-console-entry="${id}"]`);
        if (!el) { hits[id] = { present: false }; continue; }
        const r = el.getBoundingClientRect();
        const hit = document.elementFromPoint(r.x + r.width / 2, r.y + r.height / 2);
        hits[id] = { present: true, rect: { x: +r.x.toFixed(1), y: +r.y.toFixed(1), w: +r.width.toFixed(1), h: +r.height.toFixed(1) }, hittable: !!(hit && el.contains(hit)), hit: hit ? `${hit.tagName.toLowerCase()}.${typeof hit.className === 'string' ? hit.className : ''}` : null };
      }
      return { rowPresent: !!row, rowCount: document.querySelectorAll('[data-console-entry]').length, hits, page: document.querySelector('.mobile-page.live')?.dataset.page || null };
    });
    const allHit = Object.values(topState.hits).every((h) => h.present && h.hittable);
    record(`A-topbar-duplicate-${theme}`, !topState.rowPresent || allHit, topState);

    // ④ 工作台两行：在场 + 可见 + 可点（容器在，目的地唯一）。
    await clickDock(s.page, 'workbench');
    const hubLive = await waitLive(s.page, 'workbench');
    const hub = await s.page.evaluate(MOBILE_PROBE);
    report.runs.push({ view: 'mobile', theme, measured: hub });
    await shootTo(s.page, `${shotBase}-workbench`);
    console.log(`[mobile ${MOBILE.width}x${MOBILE.height} ${theme}] tier=${hub.tier} hubRows=${JSON.stringify(Object.fromEntries(Object.entries(hub.hubRows).map(([k, v]) => [k, { d: v.display, r: v.rect, hit: v.hit.hittable, inView: v.inViewport, label: v.label }])))}`);
    for (const pageId of ['projects', 'background']) {
      const row = hub.hubRows[pageId];
      const ok = !!(hubLive.ok && row.present && row.display !== 'none' && row.visibility !== 'hidden'
        && Number(row.opacity) > 0 && row.rect.w > 0 && row.rect.h > 0 && row.inViewport && row.hit.hittable);
      record(`H-hub-row-${pageId}-${theme}`, ok, { live: hubLive.ok, row });
    }

    // ⑤ 点「项目」行 → 有真实项目卡。
    const projRowVisible = hub.hubRows.projects.display !== 'none' && hub.hubRows.projects.rect.w > 0;
    if (!projRowVisible) {
      record(`H-open-projects-${theme}`, false, { reason: 'hub row [data-hub-page="projects"] not visible/clickable', row: hub.hubRows.projects });
    } else {
      await waitNoToast(s.page);
      await s.page.click('.mobile-page[data-page="workbench"] .mf-hub-row[data-hub-page="projects"]', { force: true });
      const live = await waitLive(s.page, 'projects');
      const cards = await waitCount(s.page, '.mobile-page[data-page="projects"] .project-card');
      await shootTo(s.page, `${shotBase}-projects-open`);
      record(`H-open-projects-${theme}`, !!(live.ok && cards.ok), { live, cards });
      await clickDock(s.page, 'workbench');
      await settle(s.page, 300);
    }

    // ⑥ 点「后台智能体」行 → 面板有行（先注入一条活跃 agent，走真实 ws 分发）。
    await injectAgents(s.page, `bg-data-${theme}`);
    const bgRowVisible = hub.hubRows.background.display !== 'none' && hub.hubRows.background.rect.w > 0;
    if (!bgRowVisible) {
      record(`H-open-background-${theme}`, false, { reason: 'hub row [data-hub-page="background"] not visible/clickable', row: hub.hubRows.background });
    } else {
      await waitNoToast(s.page);
      await s.page.click('.mobile-page[data-page="workbench"] .mf-hub-row[data-hub-page="background"]', { force: true });
      const live = await waitLive(s.page, 'background');
      const rows = await waitCount(s.page, '#bg-dropdown .bg-task-row');
      const face = await s.page.evaluate(() => {
        const f = document.getElementById('bg-dropdown');
        if (!f) return null;
        const b = f.getBoundingClientRect();
        return { w: +b.width.toFixed(1), h: +b.height.toFixed(1), hidden: f.classList.contains('hidden'), rows: f.querySelectorAll('.bg-task-row').length };
      });
      await shootTo(s.page, `${shotBase}-background-open`);
      record(`H-open-background-${theme}`, !!(live.ok && rows.ok && face && face.hidden === false && face.w > 0 && face.h > 0), { live, rows, face });
    }

    // ⑦ 单一入口：dock 有两键（消息/联系人）且顶带无重复键；工作台有两行。
    const single = await s.page.evaluate(() => ({
      dockMessages: !!document.querySelector('#mobile-dock .dock-key[data-dock="messages"]'),
      dockContacts: !!document.querySelector('#mobile-dock .dock-key[data-dock="contacts"]'),
      dockWorkbench: !!document.querySelector('#mobile-dock .dock-key[data-dock="workbench"]'),
      topRow: !!document.getElementById('mobile-console-entries'),
      hubProjects: !!document.querySelector('.mf-hub-row[data-hub-page="projects"]'),
      hubBackground: !!document.querySelector('.mf-hub-row[data-hub-page="background"]'),
    }));
    record(`S-single-entry-${theme}`, !!(single.dockMessages && single.dockContacts && single.dockWorkbench && single.hubProjects && single.hubBackground && !single.topRow), single);

    await backHome(s.page);
    await s.close();
  }

  // ── 空数据场景（light 一档）：同一入口不许白屏 ────────────────────────────
  {
    const s = await createSession(browser, { width: MOBILE.width, height: MOBILE.height, colorScheme: 'light', isMobile: true, hasTouch: true, apiStubs: API_STUBS_EMPTY });
    await s.boot({ config: { llm: { providers: {} }, features: {} }, sessionId: 'visual-root' });
    await settle(s.page, 600);
    await clickDock(s.page, 'workbench');
    await waitLive(s.page, 'workbench');
    const rowState = await s.page.evaluate(() => {
      const ok = (id) => {
        const el = document.querySelector(`.mf-hub-row[data-hub-page="${id}"]`);
        if (!el) return { present: false };
        const r = el.getBoundingClientRect();
        return { present: true, w: +r.width.toFixed(1), h: +r.height.toFixed(1), display: getComputedStyle(el).display };
      };
      return { projects: ok('projects'), background: ok('background') };
    });
    if (rowState.projects.present && rowState.projects.display !== 'none') {
      await waitNoToast(s.page);
      await s.page.click('.mf-hub-row[data-hub-page="projects"]', { force: true });
      const live = await waitLive(s.page, 'projects');
      // 空态 = 取数落地后的终态（面板先 loading 后 empty），有界等到空态块出现。
      const emptyBlock = await waitCount(s.page, '.mobile-page[data-page="projects"] .team-empty');
      const empty = await s.page.evaluate(() => {
        const el = document.querySelector('.mobile-page[data-page="projects"] .team-empty');
        const scr = document.querySelector('.mobile-page[data-page="projects"] [data-projects-state]');
        return { present: !!el, text: (el?.innerText || '').trim(), state: scr?.getAttribute('data-projects-state') || null };
      });
      await shootTo(s.page, `mobile-console-entries-${TAG}-390x844-light-projects-empty`);
      record('E-empty-projects', !!(live.ok && emptyBlock.ok && empty.present && empty.text.length > 0), { live, emptyBlock, empty });
      await clickDock(s.page, 'workbench');
      await settle(s.page, 300);
    } else {
      record('E-empty-projects', false, { reason: 'hub row projects not visible', row: rowState.projects });
    }
    if (rowState.background.present && rowState.background.display !== 'none') {
      await waitNoToast(s.page);
      await s.page.click('.mf-hub-row[data-hub-page="background"]', { force: true });
      const live = await waitLive(s.page, 'background');
      const empty = await s.page.evaluate(() => {
        const f = document.getElementById('bg-dropdown');
        return { hidden: f ? f.classList.contains('hidden') : null, text: (f?.innerText || '').trim().slice(0, 200) };
      });
      await shootTo(s.page, `mobile-console-entries-${TAG}-390x844-light-background-empty`);
      record('E-empty-background', !!(live.ok && empty.hidden === false && /当前无运行中的后台任务/.test(empty.text)), { live, empty });
    } else {
      record('E-empty-background', false, { reason: 'hub row background not visible', row: rowState.background });
    }
    await s.close();
  }

  // ── 围观钮灰态（上一批的修，本批不许回退）──────────────────────────────
  {
    const WATCH_SID = 'watch-idle-agent';
    const w = await createSession(browser, { width: MOBILE.width, height: MOBILE.height, colorScheme: 'light', isMobile: true, hasTouch: true, apiStubs: API_STUBS });
    await w.boot({ config: { llm: { providers: {} }, features: {} }, sessionId: 'visual-root' });
    await settle(w.page, 500);
    await injectAgents(w.page, WATCH_SID);
    // 入口 = 工作台「后台智能体」行（本批恢复的唯一入口；改前树该行被整行隐藏
    // ⇒ 腿子退回 navController 直调，灰态判据本身与入口归属无关）。
    await clickDock(w.page, 'workbench');
    const bgRowOpen = await w.page.evaluate(() => {
      const el = document.querySelector('.mf-hub-row[data-hub-page="background"]');
      if (!el) return false;
      const r = el.getBoundingClientRect();
      return getComputedStyle(el).display !== 'none' && r.width > 0 && r.height > 0;
    });
    if (bgRowOpen) { await waitNoToast(w.page); await w.page.click('.mf-hub-row[data-hub-page="background"]', { force: true }); }
    await settle(w.page, 400);
    if (!(await w.page.evaluate(() => !!document.querySelector('.mobile-page[data-page="background"].live')))) {
      await w.page.evaluate(async () => { const nav = await import('/js/mobile/navController.js'); nav.navigateTo('background'); });
      await waitLive(w.page, 'background');
    }
    await settle(w.page, 500);
    await w.page.waitForSelector(`[data-bg-watch="${WATCH_SID}"]`, { timeout: 8000 }).catch(() => {});
    const wm = await w.page.evaluate(WATCH_MEASURE, WATCH_SID);
    report.runs.push({ view: 'mobile', theme: 'light', watch: wm });
    record('W-grey-aria', !!(wm.present && wm.ariaDisabled === 'true' && wm.nativeDisabled === false
      && !wm.hasDisabledAttr && wm.pointerEvents !== 'none'), { present: wm.present, ariaDisabled: wm.ariaDisabled, nativeDisabled: wm.nativeDisabled, hasDisabledAttr: wm.hasDisabledAttr, pointerEvents: wm.pointerEvents, rect: wm.rect, inViewport: wm.inViewport });
    record('W-grey-visual', !!(wm.present && wm.opacity === '0.5'), { opacity: wm.opacity });
    record('W-grey-a11y', !!(wm.present && wm.title && wm.ariaLabel && wm.tabIndex >= 0 && wm.focusable === true),
      { title: wm.title, ariaLabel: wm.ariaLabel, tabIndex: wm.tabIndex, focusable: wm.focusable });
    const sentBefore = await w.page.evaluate(() => (window.__wsSent || []).filter((f) => f.type === 'browserWatchTicket').length);
    if (wm.present && wm.rect && wm.rect.w > 0) await w.page.click(`[data-bg-watch="${WATCH_SID}"]`, { force: true });
    await settle(w.page, 450);
    const toast = await w.page.evaluate(() => {
      const nodes = [...document.querySelectorAll('.nebflow-toast-msg, .cnx-pill-title, .cnx-pill-text')];
      const hit = nodes.filter((n) => /暂无活跃浏览器会话/.test(n.textContent || ''));
      return {
        count: hit.length,
        texts: hit.map((n) => (n.textContent || '').trim()),
        visible: hit.map((n) => n.getClientRects().length > 0),
      };
    });
    const sentAfter = await w.page.evaluate(() => (window.__wsSent || []).filter((f) => f.type === 'browserWatchTicket').length);
    await shootTo(w.page, `mobile-console-entries-${TAG}-390x844-light-watch-grey-click`);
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
  await shootTo(d.page, `mobile-console-entries-${TAG}-1440x900-desktop`);
  await d.close();
  await browser.close();

  report.desktop = fp;
  writeFileSync(join(OUT, `${TAG}.json`), JSON.stringify(report, null, 1));

  record('D-mobile-layer-off', fp.mobileLayer === false, { mobileLayer: fp.mobileLayer });
  for (const id of ['contacts', 'friends', 'projects']) {
    const n = fp.nodes[id];
    record(`D-entry-${id}`, !!(n && n.present && n.rect.w > 0 && n.rect.h > 0 && n.display !== 'none'), { node: n });
  }
  record('D-topbar-row-absent', fp.extra.topEntryRow.present === false, { row: fp.extra.topEntryRow });
  const peer = join(OUT, `${COMPARE_TAG}.json`);
  const CONTROL = join(ROOT, 'tests/mobile-console-entries.desktop-baseline.json');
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
  console.log(`[mobile-console-entries] tag=${TAG} checks=${checks.length} PASS=${passed} FAIL=${failed} out=${OUT}`);
  process.exit(failed === 0 ? 0 : 1);
}

run().catch((e) => { console.error(e); process.exit(1); });
