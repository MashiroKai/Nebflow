#!/usr/bin/env node
// tests/fab-unify-guard.spec.mjs
// ─────────────────────────────────────────────────────────────────────────────
// 全站悬浮按钮（FAB）毛玻璃 / 阴影 / 层级 / 几何防复发运行时 E2E 门禁
// 覆盖：桌面 1440×900 + 手机 390×844，亮/暗双主题：
//   1. 消息列表搜索悬浮钮（滚动收起态 .mh-search-bar.g2-fab）：毛玻璃、阴影、alpha>0、z-index、elementFromPoint 不被列表文字穿透/压盖
//   2. 联系人列表搜索悬浮钮（滚动收起态 .mh-search-bar.g2-fab）：同上
//   3. 自动任务面板新建 `+` 钮（.auto-task-fab）与关闭钮（.auto-task-close）：毛玻璃、阴影、alpha>0、elementFromPoint、面内安全边距（不骑边线）
//   4. 手机主会话顶带悬浮钮（#mobile-fab-layer .g2-fab）：同上
//
// 用法：
//   node tests/fab-unify-guard.spec.mjs [--shots <dir>] [--no-shots]
// ─────────────────────────────────────────────────────────────────────────────
import { mkdirSync } from 'node:fs';
import { join, resolve } from 'node:path';
import { launchBrowser, loadPlaywright, createSession, settle } from '../scripts/lib/visual-harness.mjs';

const args = process.argv.slice(2);
const noShots = args.includes('--no-shots');
const shotsIdx = args.indexOf('--shots');
const shotsDir = shotsIdx >= 0 && args[shotsIdx + 1]
  ? resolve(args[shotsIdx + 1])
  : resolve('reports-evidence/fab-unify-guard');

if (!noShots) mkdirSync(shotsDir, { recursive: true });

const FRIENDS = Array.from({ length: 18 }, (_, i) => ({
  userId: `friend-${i + 1}`,
  username: `friend_${i + 1}`,
  display_name: `联系人 ${i + 1}`,
  avatar: null,
}));

const CONVERSATIONS = FRIENDS.map((f, i) => ({
  conversationId: `conv-${i + 1}`,
  friend: f,
  lastMessage: {
    body: `测试消息内容 ${i + 1}：叠卡片与推送状态验证`,
    createdAt: 1796793000000 - i * 60_000,
  },
  unreadCount: i % 3 === 0 ? 1 : 0,
}));

const TASKS = Array.from({ length: 14 }, (_, k) => ({
  id: `fab-task-${k + 1}`,
  title: `自动任务条目 ${k + 1}`,
  description: `验证悬浮加号按钮的毛玻璃、阴影与安全边距`,
  status: k % 3 === 0 ? 'triggered' : 'pending',
  cron: '0 9 * * *',
  repeat: 'daily',
  triggerAt: Date.parse('2026-12-09T09:30:00+08:00') + k * 3600_000,
  nextTriggerAt: Date.parse('2026-12-09T09:30:00+08:00') + k * 3600_000,
  lastFiredAt: Date.parse('2026-12-08T21:10:00+08:00') - k * 900_000,
  lastResultSummary: `已执行条目 ${k + 1}`,
}));

const API_ROUTES = {
  '/api/nf-authcheck': { status: 204 },
  '/api/neblink/status': {
    body: {
      loggedIn: true,
      device: { id: 'd1', name: 'DESKTOP-SPE3UDA', platform: 'windows', displayName: '本机', email: 'kaimashiro@qq.com' },
      peers: [{ id: 'd2', deviceId: 'd2', name: 'MacBook-Pro', platform: 'macos', online: true }],
    },
  },
  '/api/friends': { body: { friends: FRIENDS, incoming: [], outgoing: [] } },
  '/api/conversations': { body: CONVERSATIONS },
  '/api/bots': { body: { bots: [] } },
  '/api/projects': { body: { projects: [], unmounted: [] } },
};

const checks = [];
function check(id, ok, note) {
  checks.push({ id, ok, note });
}

/** 在页面内检查目标悬浮按钮的计算样式、命中面与面内几何 */
function inspectFab({ selector, surfaceSelector = null }) {
  const el = document.querySelector(selector);
  if (!el) return { missing: true, selector };
  const cs = getComputedStyle(el);
  const r = el.getBoundingClientRect();
  const cx = r.left + r.width / 2;
  const cy = r.top + r.height / 2;
  const hit = document.elementFromPoint(cx, cy);
  const hitSelf = !!hit && (hit === el || el.contains(hit));
  const hitDesc = hit
    ? `${hit.tagName.toLowerCase()}${hit.id ? '#' + hit.id : ''}${typeof hit.className === 'string' && hit.className ? '.' + hit.className.trim().split(/\s+/).slice(0, 2).join('.') : ''}`
    : 'null';

  const bg = cs.backgroundColor || '';
  const m = bg.match(/rgba?\(([^)]+)\)/);
  let alpha = 0;
  if (m) {
    const parts = m[1].split(/[\s,/]+/).filter(Boolean);
    alpha = parts.length >= 4 ? parseFloat(parts[3]) : 1;
  }

  const bf = cs.backdropFilter || cs.webkitBackdropFilter || 'none';
  const shadow = cs.boxShadow || 'none';
  const radius = cs.borderRadius || '';
  const bw = parseFloat(cs.borderTopWidth || '0');

  let inside = true;
  let insets = null;
  if (surfaceSelector) {
    const surf = document.querySelector(surfaceSelector);
    if (surf) {
      const sr = surf.getBoundingClientRect();
      insets = {
        left: Math.round((r.left - sr.left) * 10) / 10,
        right: Math.round((sr.right - r.right) * 10) / 10,
        top: Math.round((r.top - sr.top) * 10) / 10,
        bottom: Math.round((sr.bottom - r.bottom) * 10) / 10,
      };
      inside = r.left >= sr.left + 10 && r.right <= sr.right - 10 && r.top >= sr.top + 10 && r.bottom <= sr.bottom - 10;
    }
  }

  const overflowX = document.documentElement.scrollWidth > document.documentElement.clientWidth;

  return {
    missing: false,
    w: Math.round(r.width),
    h: Math.round(r.height),
    bf,
    shadow,
    bg,
    alpha,
    bw,
    radius,
    hitSelf,
    hitDesc,
    inside,
    insets,
    overflowX,
  };
}

function assertFab(tag, res, { requireSurface = false } = {}) {
  check(`${tag} 存在且可见`, !res.missing && res.w >= 36 && res.h >= 36, res.missing ? `missing ${res.selector}` : `${res.w}x${res.h}`);
  if (res.missing) return;
  check(`${tag} 毛玻璃生效`, /blur\(/i.test(res.bf) && res.bf !== 'none', `backdropFilter=${res.bf}`);
  check(`${tag} 统一阴影存在`, res.shadow !== 'none', `boxShadow=${res.shadow === 'none' ? 'none' : 'set'}`);
  check(`${tag} 底色非全透明`, res.alpha > 0, `bg=${res.bg} alpha=${res.alpha}`);
  check(`${tag} 边框存在`, res.bw >= 1, `borderTopWidth=${res.bw}px`);
  check(`${tag} 命中面归自身（不被下层文字穿透压盖）`, res.hitSelf, `elementFromPoint=${res.hitDesc}`);
  if (requireSurface) {
    check(`${tag} 落位在面内安全边距(>=10px)`, res.inside, `insets=${JSON.stringify(res.insets)}`);
  }
  check(`${tag} 零横向溢出`, !res.overflowX, `overflowX=${res.overflowX}`);
}

async function runDesktop(browser, colorScheme) {
  const session = await createSession(browser, {
    width: 1440,
    height: 900,
    colorScheme,
    apiStubs: API_ROUTES,
  });
  try {
    await session.boot({
      sessionId: 'fab-guard-desk',
      config: { llm: { providers: {} }, features: { friends: true, bots: true } },
      sessions: [{ id: 'fab-guard-desk', name: 'Spider', agentName: 'Spider', sessionKind: 'bot', botId: 'bot-default' }],
      messages: [],
    });
    await session.frame({ type: 'eventTaskList', tasks: TASKS });
    await settle(session.page);

    await session.page.evaluate(() => { /** @type {any} */ (document.getElementById('reminder-btn'))?.click(); });
    await session.page.waitForSelector('#reminder-panel.open .auto-task-fab', { timeout: 10000 });
    await settle(session.page, 350);

    const addFab = await session.page.evaluate(inspectFab, { selector: '#reminder-panel .auto-task-fab', surfaceSelector: '#reminder-panel' });
    assertFab(`desktop/${colorScheme}/autotask-add`, addFab, { requireSurface: true });

    const closeFab = await session.page.evaluate(inspectFab, { selector: '#reminder-panel .auto-task-close', surfaceSelector: '#reminder-panel' });
    assertFab(`desktop/${colorScheme}/autotask-close`, closeFab, { requireSurface: true });

    if (!noShots) {
      await session.page.screenshot({ path: join(shotsDir, `desktop-autotask-fab-${colorScheme}.png`), animations: 'disabled' });
    }
  } finally {
    await session.close();
  }
}

async function runMobile(browser, colorScheme) {
  const session = await createSession(browser, {
    width: 390,
    height: 844,
    hasTouch: true,
    isMobile: true,
    colorScheme,
    apiStubs: API_ROUTES,
  });
  try {
    await session.boot({
      sessionId: 'fab-guard-mob',
      config: { llm: { providers: {} }, features: {} },
      sessions: [{ id: 'fab-guard-mob', name: 'Spider', agentName: 'Spider', sessionKind: 'bot', botId: 'bot-default' }],
      messages: [],
    });
    await settle(session.page, 700);

    // 1. 主会话顶带悬浮钮（先切回主会话视图，再检查首个可见 .g2-fab）
    await session.page.evaluate(() => import('/js/mobile/navController.js').then((m) => m.dockTo('chat')));
    await settle(session.page, 350);
    const chatFab = await session.page.evaluate(() => {
      const els = [...document.querySelectorAll('#mobile-fab-layer .g2-fab')];
      const vis = els.find((el) => {
        const r = el.getBoundingClientRect();
        return r.width > 1 && r.height > 1 && getComputedStyle(el).display !== 'none';
      });
      if (!vis) return { missing: true, selector: '#mobile-fab-layer .g2-fab (visible)' };
      const cs = getComputedStyle(vis);
      const r = vis.getBoundingClientRect();
      const hit = document.elementFromPoint(r.left + r.width / 2, r.top + r.height / 2);
      const bg = cs.backgroundColor || '';
      const m = bg.match(/rgba?\(([^)]+)\)/);
      const parts = m ? m[1].split(/[\s,/]+/).filter(Boolean) : [];
      const alpha = parts.length >= 4 ? parseFloat(parts[3]) : (m ? 1 : 0);
      return {
        missing: false,
        w: Math.round(r.width),
        h: Math.round(r.height),
        bf: cs.backdropFilter || cs.webkitBackdropFilter || 'none',
        shadow: cs.boxShadow || 'none',
        bg,
        alpha,
        bw: parseFloat(cs.borderTopWidth || '0'),
        hitSelf: !!hit && (hit === vis || vis.contains(hit)),
        hitDesc: hit ? hit.tagName.toLowerCase() : 'null',
        overflowX: document.documentElement.scrollWidth > document.documentElement.clientWidth,
      };
    });
    assertFab(`mobile/${colorScheme}/chat-chrome`, chatFab);

    // 2. 消息列表搜索悬浮钮（上滑收起后）
    await session.page.evaluate(() => import('/js/mobile/navController.js').then((m) => m.dockTo('messages')));
    await settle(session.page, 500);
    await session.page.waitForSelector('.mobile-page[data-page="messages"].live .fm-conv-row', { timeout: 10000 });
    await settle(session.page, 250);
    await session.page.evaluate(() => {
      const scroller = document.getElementById('fm-conversations');
      if (scroller) {
        scroller.scrollTop = 240;
        scroller.dispatchEvent(new Event('scroll', { bubbles: false }));
      }
    });
    await session.page.waitForSelector('.mobile-page[data-page="messages"] .mh-search-bar.g2-fab', { timeout: 10000 });
    await settle(session.page, 400);

    const msgSearchFab = await session.page.evaluate(inspectFab, { selector: '.mobile-page[data-page="messages"] .mh-search-bar.g2-fab' });
    assertFab(`mobile/${colorScheme}/msg-search-fab`, msgSearchFab);
    if (!noShots) {
      await session.page.screenshot({ path: join(shotsDir, `mobile-msg-search-fab-${colorScheme}.png`), animations: 'disabled' });
    }

    // 3. 联系人列表搜索悬浮钮（上滑收起后）
    await session.page.evaluate(() => import('/js/mobile/navController.js').then((m) => m.dockTo('contacts')));
    await session.page.waitForSelector('.mobile-page[data-page="contacts"].live .fm-friend-row', { timeout: 10000 });
    await settle(session.page, 250);
    await session.page.evaluate(() => {
      const scroller = document.getElementById('fm-contacts-body');
      if (scroller) {
        scroller.scrollTop = 240;
        scroller.dispatchEvent(new Event('scroll', { bubbles: false }));
      }
    });
    await session.page.waitForSelector('.mobile-page[data-page="contacts"] .mh-search-bar.g2-fab', { timeout: 10000 });
    await settle(session.page, 400);

    const contactSearchFab = await session.page.evaluate(inspectFab, { selector: '.mobile-page[data-page="contacts"] .mh-search-bar.g2-fab' });
    assertFab(`mobile/${colorScheme}/contacts-search-fab`, contactSearchFab);

    // 4. 自动任务面板（手机全屏页）+ 新建按钮
    await session.frame({ type: 'eventTaskList', tasks: TASKS });
    await settle(session.page, 250);
    await session.page.evaluate(() => import('/js/mobile/navController.js').then((m) => m.pushPage('reminder')));
    await session.page.waitForSelector('.mobile-page[data-page="reminder"].live .auto-task-fab', { timeout: 10000 });
    await settle(session.page, 350);

    const mobAutoAdd = await session.page.evaluate(inspectFab, { selector: '.mobile-page[data-page="reminder"] .auto-task-fab', surfaceSelector: '.mobile-page[data-page="reminder"]' });
    assertFab(`mobile/${colorScheme}/autotask-add`, mobAutoAdd, { requireSurface: true });
    if (!noShots) {
      await session.page.screenshot({ path: join(shotsDir, `mobile-autotask-fab-${colorScheme}.png`), animations: 'disabled' });
    }
  } finally {
    await session.close();
  }
}

const pwLoader = loadPlaywright();
const { browser } = await launchBrowser(pwLoader.mod, {});
try {
  for (const scheme of ['light', 'dark']) {
    await runDesktop(browser, scheme);
    await runMobile(browser, scheme);
  }
} finally {
  await browser.close();
}

let pass = 0;
let fail = 0;
for (const c of checks) {
  if (c.ok) {
    pass++;
    console.log(`  PASS  ${c.id} — ${c.note}`);
  } else {
    fail++;
    console.error(`  FAIL  ${c.id} — ${c.note}`);
  }
}

console.log(`\nfab-unify-guard: ${pass} PASS / ${fail} FAIL`);
if (fail > 0) process.exit(1);
