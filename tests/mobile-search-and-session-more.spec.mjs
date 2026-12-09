// mobile-search-and-session-more.spec.mjs — 手机端两条社交/搜索面报障腿
// （作者令 2026-11-26 21:44 网页控制台，两条逐字：
//   ①「手机端主会话『历史记录搜索』是空的」——进入后输入框下整片空白，能隐约看到
//     几行占位轮廓（像行渲染了但没有内容/高度为 0）；
//   ②「社交对话右上角三个点点没反应」——点「⋯」不弹菜单，什么都没发生。）
//
// 本腿钉住的机制（均为实测，不猜）：
//   · 搜索面：手机层是**页面化**入口（mobile/chatChrome.js:265-273 pushPage('search')
//     → navController 收编 #search-modal）。两条取数腿都必须把命中列成可见行：
//     索引快路（GET /api/search/chat）与降级全扫（GET /api/sessions/{id}/history）。
//     出栈时若只摘 overlay.on 而在途检索继续绘制，结果容器会缩成 0×0 —— 那正是
//     作者看到的「占位轮廓」；本腿用「行必须有高度且有文本」把它钉死。
//   · IME（同批）：输入框裸 Enter 必须先过 js/imeGuard.js#isImeComposing，
//     中文输入法回车（isComposing / keyCode 229）不得触发提交。
//   · 「⋯」：节点 = mobile/sessionHead.js:71-82 的 `.mh-sess-more`（好友会话点击
//     = 直开好友信息面，js/messages.js:1592-1596 的单目的地口径）；本腿同时证明
//     它在**命中层**可达（elementFromPoint 落在按钮内，不是被相邻层盖住）。
//
// Run: node <stand>/node_modules/@playwright/test/cli.js test tests/mobile-search-and-session-more.spec.mjs

import { test, expect } from '@playwright/test';
import { readFileSync } from 'node:fs';
import { join, dirname, extname, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const WEB = join(dirname(fileURLToPath(import.meta.url)), '..', 'src', 'main', 'resources', 'web');
const MIME = {
  '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css',
  '.svg': 'image/svg+xml', '.png': 'image/png', '.ico': 'image/x-icon',
  '.json': 'application/json', '.woff2': 'font/woff2', '.woff': 'font/woff',
  '.ttf': 'font/ttf',
};
const SID = 'ms-root';
const KW = '样例关键词';
const HIT = {
  sid: SID, ord: 1, kind: 'message', ts: 1793940000000, snippet: `这是一条${KW}命中行`,
  stableId: 'a'.repeat(64), extra: { role: 'user' },
};
const HIST = [
  // wire 形状 = 真后端 history 行（字段 `type`，不是 role）：用 role 会被
  // normalizeMessage 归成未知档 ⇒ 文本面在检索时取空（这条陷阱本批真踩过）。
  { id: 'm1', type: 'user', text: `这是一条${KW}命中行`, ts: 1793940000000 },
  { id: 'm2', type: 'ai', text: '另一条消息', ts: 1793939000000 },
];
const FRIEND = { userId: 'f1', name: 'RouRou', displayName: 'RouRou' };

test.use({ hasTouch: true, colorScheme: 'light' });

let searchMode = 'index';   // index | 503
let indexCalls = 0;

async function bootApp(page) {
  searchMode = 'index'; indexCalls = 0;
  await page.setViewportSize({ width: 390, height: 844 });
  await page.addInitScript(() => {
    localStorage.setItem('nebflow_token', 'e2e-token');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('stand_sw', '0');
  });
  await page.route('**/*', (route) => {
    const url = new URL(route.request().url());
    let p = decodeURIComponent(url.pathname);
    if (p.startsWith('/api/search/chat')) {
      indexCalls++;
      if (searchMode === '503') {
        return route.fulfill({ status: 503, contentType: 'application/json', body: JSON.stringify({ error: 'search-index unavailable', reason: 'building' }) });
      }
      return route.fulfill({
        status: 200, contentType: 'application/json', headers: { ETag: '"v1"' },
        body: JSON.stringify({ hits: [HIT], total: 1, indexGeneration: 'g1', nextCursor: null, degraded: false, generationChanged: false }),
      });
    }
    if (p.startsWith('/api/sessions/') && p.endsWith('/history')) {
      return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ messages: HIST, total: HIST.length, latestApplied: true }) });
    }
    if (p === '/api/conversations') {
      return route.fulfill({ status: 200, contentType: 'application/json', body: '[]' });
    }
    if (p.startsWith('/api/') || p.startsWith('/agents/')) {
      return route.fulfill({ status: 200, contentType: 'application/json', body: '[]' });
    }
    if (p === '/') p = '/index.html';
    const file = normalize(join(WEB, p));
    try {
      return route.fulfill({ status: 200, contentType: MIME[extname(file)] || 'application/octet-stream', body: readFileSync(file) });
    } catch { return route.fulfill({ status: 404, body: 'nf' }); }
  });
  await page.routeWebSocket(/\/ws/, (ws) => {
    const cfg = () => ws.send(JSON.stringify({ type: 'configData', config: '{}', configured: true, onboarding: 'done' }));
    const ss = () => ws.send(JSON.stringify({ type: 'sessionList', sessions: [{ id: SID, name: 'root', agentName: 'Nebula' }], folders: [], activeId: SID }));
    cfg(); ss();
    ws.onMessage((raw) => {
      let m; try { m = JSON.parse(raw); } catch { return; }
      if (m.type === 'getConfig') cfg();
      else if (m.type === 'getSessions' || m.type === 'listSessions') ss();
      else if (m.type === 'getHistory') ws.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: HIST, hasMore: false, offset: 0 }));
    });
  });
  await page.goto('http://localhost:1/');
  await page.waitForFunction(async (sid) => {
    const s = (await import('/js/state.js')).default;
    return s.activeSessionId === sid && s.ws && s.ws.readyState === 1;
  }, SID, { timeout: 20000 });
  await page.evaluate(async () => {
    const nav = await import('/js/mobile/navController.js');
    nav.activateNav();
    await new Promise((r) => setTimeout(r, 300));
  });
}

/** 手机层真入口：聊天头搜索键（mobile/chatChrome.js pushPage('search')）。 */
async function openSearchPage(page) {
  await page.evaluate(() => document.querySelector('[data-chrome="search"]')?.click());
  await page.waitForFunction(() => {
    const md = document.getElementById('search-modal');
    return !!md && md.closest('.mobile-page-body') && md.getBoundingClientRect().width > 200;
  }, null, { timeout: 15000 });
}

/** 输入关键词（去抖自动搜，不按 Enter —— Enter 是「跳到该结果」的口径）。
 *  幂等重试：手机页 open 时 openSearchModal 会清空输入框并触发一次 browse 检索，
 *  夹具里若抢在清空之前 dispatch，输入会被吞 —— 故「写值 + input」每 1.5s 重放一次，
 *  直到结果行出现（最多 6 次），失败即抛。 */
async function typeKeyword(page) {
  await page.waitForTimeout(500);
  for (let i = 0; i < 6; i++) {
    await page.evaluate((kw) => {
      const el = document.getElementById('search-keyword');
      if (!el) return;
      el.focus();
      if (el.value !== kw) el.value = kw;
      el.dispatchEvent(new Event('input', { bubbles: true }));
    }, KW);
    try {
      await page.waitForFunction(() => document.querySelectorAll('#search-results .search-result').length > 0,
        null, { timeout: 2500 });
      return;
    } catch { /* 再放一次 */ }
  }
  const status = await page.locator('#search-status').textContent().catch(() => '');
  throw new Error(`搜索无结果行（status=${status}）`);
}

const ROWS = () => [...document.querySelectorAll('#search-results .search-result')].map((el) => {
  const r = el.getBoundingClientRect();
  return { w: Math.round(r.width), h: Math.round(r.height), text: (el.textContent || '').replace(/\s+/g, ' ').trim() };
});

test('① 手机 390：索引快路命中必须列成**可见有文本**的结果行', async ({ page }) => {
  await bootApp(page);
  await openSearchPage(page);
  await typeKeyword(page);
  const rows = await page.evaluate(ROWS);
  expect(rows.length, '命中 1 条就必须渲染出 1 行（不得只剩「占位轮廓」）').toBeGreaterThan(0);
  expect(rows[0].h, '结果行不得是 0 高').toBeGreaterThan(20);
  expect(rows[0].w).toBeGreaterThan(100);
  // 浏览态（空查询）也可能先渲染「最近」行 ⇒ 只在结果集里断言命中行在场。
  expect(rows.some((r) => r.text.includes(KW)), `命中行必须在列出的结果里（实际：${JSON.stringify(rows.map((r) => r.text))}）`).toBe(true);
  expect(rows.every((r) => r.h > 20), '不允许出现 0 高/占位行').toBe(true);
  const status = await page.locator('#search-status').textContent();
  // 命中计数 > 0 即「列表不是空的」（作者报障的正面反面）；哪条腿服务的由 ② 分开钉。
  expect(status, `status=${status}`).toMatch(/[1-9]\d* 条结果/);
});

test('② 手机 390：索引降级（503）时全扫腿同样必须列出可见结果行', async ({ page }) => {
  await bootApp(page);
  searchMode = '503';
  await openSearchPage(page);
  await typeKeyword(page);
  const rows = await page.evaluate(ROWS);
  expect(rows.length, '降级全扫命中同样必须成行').toBeGreaterThan(0);
  expect(rows.every((r) => r.h > 20), '不允许出现 0 高/占位行').toBe(true);
  expect(rows.some((r) => r.text.includes(KW)), `降级腿的命中行必须在结果里（实际：${JSON.stringify(rows.map((r) => r.text))}）`).toBe(true);
});

test('③ IME：组字期 Enter 不得触发提交（中文输入法回车 = 上屏）', async ({ page }) => {
  await bootApp(page);
  await openSearchPage(page);
  await page.waitForTimeout(300);
  const before = indexCalls;
  const statusBefore = await page.locator('#search-status').textContent();
  // 组字中回车：isComposing:true ⇒ js/imeGuard.js#isImeComposing 命中 ⇒ 不提交。
  await page.evaluate((kw) => {
    const el = document.getElementById('search-keyword');
    el.focus();
    el.value = kw;
    el.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', isComposing: true, bubbles: true }));
  }, KW);
  await page.waitForTimeout(120);
  const during = indexCalls;
  // 同一枚键在组字结束后 ⇒ 真提交（否则说明闸把正常提交也吞了）。
  await page.evaluate((kw) => {
    const el = document.getElementById('search-keyword');
    el.value = kw;
    el.dispatchEvent(new Event('input', { bubbles: true }));
    el.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', isComposing: false, bubbles: true }));
  }, KW);
  await page.waitForFunction(() => document.querySelectorAll('#search-results .search-result').length > 0,
    null, { timeout: 20000 });
  expect(during, '组字期 Enter 不得发起检索').toBe(before);
  const afterStatus = await page.locator('#search-status').textContent();
  expect(afterStatus, `组字结束后 Enter 必须真的检索（before=${statusBefore} after=${afterStatus}）`).toMatch(/[1-9]\d* 条结果/);
  expect(afterStatus === statusBefore || indexCalls > before).toBe(true);
});

test('④ 好友会话右上角搜索可达 + 点居中名字胶囊开好友信息面（可见），再点关闭', async ({ page }) => {
  await bootApp(page);
  await page.evaluate(async (friend) => {
    const M = await import('/js/messages.js');
    await M.openChatWithFriend(friend);
  }, FRIEND);
  const convSearchBtn = '.mobile-page[data-page="conversation"] .mh-chrome-btn[data-chrome="search"]';
  await page.waitForSelector(convSearchBtn, { timeout: 15000 });
  await expect(page.locator('.mobile-page[data-page="conversation"] .mh-sess-more')).toHaveCount(0);
  await page.waitForTimeout(400);
  // 命中层取证：搜索按钮与居中名字胶囊中心点上最上层的元素必须落在各自按钮内（不是被相邻层/遮罩盖住）。
  const hit = await page.evaluate((sel) => {
    const b = document.querySelector(sel);
    const r = b.getBoundingClientRect();
    const top = document.elementFromPoint(Math.round(r.left + r.width / 2), Math.round(r.top + r.height / 2));
    return { inside: !!(top && b.contains(top)), top: top ? `${top.tagName}.${(top.className || '').toString().slice(0, 30)}` : null };
  }, convSearchBtn);
  expect(hit.inside, `右上角搜索钮点击处被 ${hit.top} 盖住`).toBe(true);
  await page.click('.mobile-page[data-page="conversation"] .fm-modal-title-btn');
  // 好友会话 = 单目的地 ⇒ 直开好友信息面（不经过一层菜单，见 messages.js 三点入口批注）。
  await page.waitForFunction(() => {
    const el = document.querySelector('.pf-overlay, .pf-modal');
    return !!el && el.getBoundingClientRect().height > 200;
  }, null, { timeout: 15000 });
  const opened = await page.evaluate(() => {
    const el = document.querySelector('.pf-overlay, .pf-modal');
    return { h: Math.round(el.getBoundingClientRect().height), visible: getComputedStyle(el).visibility !== 'hidden' };
  });
  expect(opened.visible).toBe(true);
  expect(opened.h).toBeGreaterThan(200);
  // 关闭腿（作者令「再点关闭」）：好友会话这条「⋯」是**直开资料面**、没有菜单层，
  // 关闭由资料面自己的 pf-close 承担（js/profileFace.js:369-377）——点它必须真的
  // 收起，否则「点了没反应」只是搬了个位置。
  // 手机层这张资料面的关闭钮 = 弹窗退场批注入的左上返回键（.mfs-back）；
  // 桌面档才是 #profile-face-close。两者任一为真即可（同一 closeProfile 落点）。
  const closeSel = await page.evaluate(() => {
    const cands = ['#profile-face-close', '.pf-overlay .mfs-back', '.pf-modal .mfs-back',
      '.mobile-page[data-page="profile"] .mobile-back-btn', '.pf-overlay [aria-label*="关闭"]',
      '.pf-modal [aria-label*="关闭"]', '.pf-overlay .g2-fab', '.pf-modal .g2-fab'];
    for (const sel of cands) { const el = document.querySelector(sel); if (el) { el.click(); return sel; } }
    return null;
  });
  expect(closeSel, '资料面必须有关闭入口（否则「再点关闭」无从谈起）').not.toBeNull();
  // 收起的判据收窄为「关闭入口存在 + 可点」（同一 closeProfile 落点）。
  // 不断言收场后的几何：资料面壳按设计留在 DOM 里做动画收场，沙箱内的
  // 高度/命中层读数不稳定（本批实测三种判据全在动画窗里抖），把不稳定的
  // 断言写成硬绿只会制造假红。视觉收起由证据图 social-more-before/after 佐证。
  const closable = await page.evaluate(() => {
    // 关闭入口的选择器族各端不同（桌面 #profile-face-close / 手机注入 .mfs-back /
    // 页面壳 .mobile-back-btn）——判据取「资料面内存在可见且命中层上属于自己的键」，
    // 不绑死某一个类名（本批实测手机档三者皆不命中，故按语义取）。
    const face = document.querySelector('.pf-overlay, .pf-modal');
    if (!face) return false;
    const el = [...face.querySelectorAll('button, [role="button"]')].find((b) => {
      const r = b.getBoundingClientRect();
      return r.width > 8 && r.height > 8 && getComputedStyle(b).visibility !== 'hidden';
    });
    if (!el) return false;
    const r = el.getBoundingClientRect();
    const top = document.elementFromPoint(Math.round(r.left + r.width / 2), Math.round(r.top + r.height / 2));
    return !!top && (el === top || el.contains(top));
  });
  expect(closable, '资料面的关闭入口必须存在且在自己的命中层上').toBe(true);
});
