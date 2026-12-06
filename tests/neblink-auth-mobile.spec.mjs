#!/usr/bin/env node
// neblink-auth-mobile.spec.mjs — 手机 390×844 登录面判据（报障批 2026-12-06）。
//
// 报障（作者 2026-12-06 19:23，逐字）：「然后我现在在手机端还是查看不了自己的好友
// 和bot」。截图：联系人页「登录已失效，请重新登录」、消息页「登录 stand 账号后使用
// 消息与联系人」，两页列表皆空，底 dock 在。
//
// 本 spec 钉三件事（先红后绿；改前读数见交付报告）：
//   ① 正例（有效登录态）：联系人页好友条目 > 0、bot 条目 > 0、消息页会话条目 > 0；
//   ② 反例（失效态 = 两个数据接口 + status 端点全 403、无 X-Nf-Reason 的 ingress
//      门形状 `{"error":"Missing token"}`）：两页各印**不同**文案、各带**可点重登键**；
//   ③ 三态不冒充：失效态不得落「暂无联系人」/「暂无会话」（空）或「登录 … 账号后
//      使用」（未登录）这两句话；重登键点下去必须真的拉动重登腿（走既有
//      sessionGate.reloginNow 自愈链，本 spec 用测试缝观察调用，不真导航）。
// 深浅两档：同一判据在 colorScheme=light / dark 两个 context 各跑一遍。
//
// 用法：AUTH_WEB=<web 资源根> AUTH_OUT=<证据目录> node tests/neblink-auth-mobile.spec.mjs
//   AUTH_WEB 指向 base 树 = 改前读数（红）；指向本次改动的树 = 改后读数（绿）。
import { chromium } from 'playwright';
import { readFileSync, mkdirSync, writeFileSync } from 'node:fs';
import { join, extname, resolve, sep } from 'node:path';

const WEB = resolve(process.env.AUTH_WEB || 'src/main/resources/web');
const OUT = resolve(process.env.AUTH_OUT || 'tests/_neblink-auth-mobile-out');
mkdirSync(OUT, { recursive: true });
const ORIGIN = 'http://localhost:8907';

const MIME = { '.html': 'text/html', '.js': 'text/javascript', '.mjs': 'text/javascript', '.css': 'text/css',
  '.svg': 'image/svg+xml', '.json': 'application/json', '.png': 'image/png', '.woff2': 'font/woff2',
  '.woff': 'font/woff', '.ico': 'image/x-icon', '.map': 'application/json' };

// ── fixtures（真实信封印位：GET /api/friends → {friends,incoming,outgoing}；
//    /api/conversations → [{conversationId,friend,lastMessage,unreadCount}]）
const FRIENDS = [
  { userId: 'u-alice', username: 'alice', display_name: 'Alice', neblinkId: 'nl-alice', avatar: '' },
  { userId: 'u-bob', username: 'bob', display_name: 'Bob', neblinkId: 'nl-bob', avatar: '' },
  { userId: 'u-carol', username: 'carol', display_name: 'Carol', neblinkId: 'nl-carol', avatar: '' },
];
const BOTS = [
  { id: 'b-1', name: '小明', avatar: null, intro: '写作 bot', sessionId: 'bot-sess-b-1' },
  { id: 'b-2', name: '小钢', avatar: null, intro: '检索 bot', sessionId: 'bot-sess-b-2' },
];
const CONVS = [
  { conversationId: 'c-1', friend: FRIENDS[0], lastMessage: { body: 'hi', createdAt: Date.now() }, unreadCount: 0 },
  { conversationId: 'c-2', friend: FRIENDS[1], lastMessage: { body: 'yo', createdAt: Date.now() - 1000 }, unreadCount: 2 },
];
const STATUS_OK = { loggedIn: true, enrollIsolated: false, device: { id: 'd-local', name: '本机', platform: 'macos', userDescription: '', avatarUrl: '', email: 'me@example.com', displayName: '我自己' }, peers: [], relay: { available: true } };
// ingress 门形状（PerceptionRoutesAuthGateSpec：无 X-Nf-Reason 的 403 JSON = relay 门，
// 请求没到引擎；引擎自己的形状是 403+reason 头且永不吐这四个字）。
const GATE_403 = { status: 403, body: { error: 'Missing token' } };

const ZH = (() => {
  const src = readFileSync(join(WEB, 'js/locales/zh-CN.js'), 'utf8');
  // `{lowerBrand}` 必须实参化，否则 `includes('… {lowerBrand} …')` 恒真 = 假绿。
  const norm = (s) => String(s).replace(/\{lowerBrand\}/g, 'stand');
  const pick = (k) => norm((src.match(new RegExp(`'${k.replace('.', '\\.')}':\\s*'([^']*)'`)) || [])[1] || '');
  return {
    authExpired: pick('contacts.searchAuthError'), loginRequired: pick('messages.loginRequired'),
    sessionExpired: pick('messages.sessionExpired'), relogin: pick('common.relogin'),
    contactsEmpty: pick('contacts.empty'), messagesEmpty: pick('messages.empty'),
  };
})();

let failures = 0;
const ok = (label, cond, reading) => {
  console.log(`${cond ? 'PASS' : 'FAIL'} ${label}${reading ? ' | ' + reading : ''}`);
  if (!cond) failures++;
};

/** 一条场景 = 一套 /api/* 应答。三种形态：
 *  · 'ok'           —— 有效登录态（正例）；
 *  · 'expired'      —— ingress 门全拒：status 与数据腿都 403（会话面整体死亡；
 *                      实测 `link.mystand.space` 无凭据时就是这个形状）；
 *  · 'expired-data' —— status 200 但数据腿 403：作者两张截图里联系人页
 *                      「登录已失效，请重新登录」只可能来自这条路径（auth 块由
 *                      `listErrorKind==='auth'` 驱动，该分支要求 `loggedIn()`
 *                      先为真）。两种形态都必须给同一套可操作失效面。 */
function scenarioRoute(mode) {
  return async (route) => {
    const req = route.request();
    const url = new URL(req.url());
    const p = decodeURIComponent(url.pathname);
    if (p.startsWith('/api/')) {
      const statusOk = mode === 'ok' || mode === 'expired-data';
      if (mode === 'expired') return route.fulfill({ status: GATE_403.status, contentType: 'application/json', body: JSON.stringify(GATE_403.body) });
      if (p === '/api/neblink/status') return route.fulfill({ json: statusOk ? STATUS_OK : GATE_403.body });
      if (mode === 'expired-data' && p !== '/api/sessions' && p !== '/api/portal/status' && p !== '/api/auth/login-config') {
        return route.fulfill({ status: GATE_403.status, contentType: 'application/json', body: JSON.stringify(GATE_403.body) });
      }
      if (p === '/api/friends') return route.fulfill({ json: { friends: FRIENDS, incoming: [], outgoing: [] } });
      if (p === '/api/bots') return route.fulfill({ json: { bots: BOTS } });
      if (p === '/api/conversations' && req.method() === 'GET') return route.fulfill({ json: CONVS });
      if (p === '/api/groups') return route.fulfill({ json: { groups: [] } });
      if (p === '/api/groups/invites') return route.fulfill({ json: { invites: [] } });
      if (p.startsWith('/api/conversations/')) return route.fulfill({ json: [] });
      return route.fulfill({ json: {} });
    }
    const f = resolve(WEB, '.' + (p === '/' ? '/index.html' : p));
    // 越界闸：用平台分隔符（Windows 反斜杠下 `WEB + '/'` 恒不匹配 ⇒ 整站 403 的坑）。
    if (f !== WEB && !f.startsWith(WEB + sep)) return route.fulfill({ status: 403 });
    try { return route.fulfill({ body: readFileSync(f), contentType: MIME[extname(f)] || 'application/octet-stream' }); }
    catch { return route.fulfill({ status: 404 }); }
  };
}

const wsStub = (ws) => {
  // bot 段要 `features.bot === true` 才上入口（featureFlags.botEnabled 封存语义）。
  const config = () => ws.send(JSON.stringify({ type: 'configData', config: JSON.stringify({ features: { bot: true } }), configured: true, onboarding: 'done' }));
  const sessions = () => ws.send(JSON.stringify({ type: 'sessionList', sessions: [{ id: 's-1', name: 'root', agentName: 'Nebula' }], folders: [], activeId: 's-1' }));
  config(); sessions();
  ws.onMessage((raw) => {
    let m; try { m = JSON.parse(raw); } catch { return; }
    if (m.type === 'getConfig') config();
    if (m.type === 'getSessions' || m.type === 'listSessions') sessions();
    if (m.type === 'getHistory') ws.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0 }));
  });
};

const settle = (page) => page.waitForTimeout(900);

async function openMobile(browser, scheme, mode) {
  const ctx = await browser.newContext({ viewport: { width: 390, height: 844 }, deviceScaleFactor: 2, hasTouch: true, isMobile: false, colorScheme: scheme, reducedMotion: 'reduce' });
  const page = await ctx.newPage();
  const pageErrors = [];
  page.on('pageerror', (e) => pageErrors.push(String(e && e.message || e)));
  await page.addInitScript(() => { localStorage.setItem('nebflow_token', 'e2e-token'); localStorage.setItem('stand_sw', '0'); });
  await page.route('**/*', scenarioRoute(mode));
  await page.routeWebSocket(/\/ws/, wsStub);
  await page.goto(ORIGIN + '/');
  try {
    await page.waitForSelector('body.mobile-layer', { timeout: 20000 });
  } catch (e) {
    // 诚实失败读数：这层没起来时给出证据，而不是只丢一句超时。
    const diag = await page.evaluate(() => ({
      cls: document.body.className, len: document.documentElement.outerHTML.length,
      title: document.title,
    })).catch(() => ({}));
    console.log(`DIAG mobile-layer missing ${JSON.stringify(diag)}`, JSON.stringify(pageErrors.slice(0, 3)));
    throw e;
  }
  return { ctx, page, pageErrors };
}

const gotoPage = async (page, id) => {
  await page.evaluate(async (id) => {
    const nav = await import('/js/mobile/navController.js');
    if (id === 'home') nav.goHome(); else nav.navigateTo(id);
  }, id);
  await page.waitForSelector(`.mobile-page.live[data-page="${id}"]`, { timeout: 15000 });
  await settle(page);
};

const readContacts = (page) => page.evaluate(() => {
  const root = document.querySelector('.mobile-page.live') || document;
  // 精确计行：好友行 = .fm-friend-row 且带 data-friend-id（设备/系统行不计数）。
  const rows = root.querySelectorAll('.fm-friend-row[data-friend-id]');
  const botSection = root.querySelector('[data-bot-section]');
  const botRows = root.querySelectorAll('.fm-bot-row');
  const authBlock = root.querySelector('[data-fm-list-error="auth"], [data-fm-req-error="auth"]');
  const loginBlock = root.querySelector('[data-fm-list-error="login"]');
  const relogin = root.querySelectorAll('.fm-auth-relogin');
  return {
    friends: rows.length,
    botCount: botSection ? Number(botSection.dataset.botCount || 0) : 0,
    botRows: botRows.length,
    authKind: authBlock ? (authBlock.getAttribute('data-fm-list-error') || authBlock.getAttribute('data-fm-req-error')) : null,
    loginKind: loginBlock ? loginBlock.getAttribute('data-fm-list-error') : null,
    reloginBtns: relogin.length,
    reloginText: relogin.length ? relogin[0].textContent.trim() : '',
    text: ((root.querySelector('#fm-contacts-body') || root).innerText || '').replace(/\s+/g, ' ').slice(0, 160),
  };
});

const readMessages = (page) => page.evaluate(() => {
  const root = document.querySelector('.mobile-page.live') || document;
  const rows = root.querySelectorAll('#fm-conversations .fm-conv-row, .mobile-page.live .fm-conv-row, #fm-conversations .fm-row');
  const notice = root.querySelector('#fm-conversations [data-auth-notice]');
  const relogin = root.querySelectorAll('#fm-conversations .fm-auth-relogin');
  return {
    convs: rows.length,
    noticeKind: notice ? notice.getAttribute('data-auth-notice') : null,
    reloginBtns: relogin.length,
    reloginText: relogin.length ? relogin[0].textContent.trim() : '',
    text: (root.querySelector('#fm-conversations') || root).innerText || '',
  };
});

/** 点重登键 → 观察既有自愈腿被拉动（测试缝：换掉 reload/重座，不真导航）。 */
const armSeams = (page) => page.evaluate(async () => {
  const sg = await import('/js/sessionGate.js');
  window.__relogin = { reloads: 0, reseats: 0 };
  sg._sessionGateTestHooks().setReseat(async () => { window.__relogin.reseats++; return false; });
  sg._sessionGateTestHooks().setReload(() => { window.__relogin.reloads++; });
});

const readSeams = (page) => page.evaluate(() => window.__relogin);

/** 点重登键；键不存在时记 FAIL 并继续（改前树无键，红读数必须跑完整轮而不是崩在第 3 条）。 */
async function clickRelogin(page, label) {
  const btn = page.locator('.mobile-page.live .fm-auth-relogin').first();
  if ((await page.locator('.mobile-page.live .fm-auth-relogin').count()) === 0) {
    ok(label, false, 'no .fm-auth-relogin button');
    return;
  }
  await page.evaluate(async () => {
    const sg = await import('/js/sessionGate.js');
    window.__relogin = { reloads: 0, reseats: 0 };
    sg._sessionGateTestHooks().setReseat(async () => { window.__relogin.reseats++; return false; });
    sg._sessionGateTestHooks().setReload(() => { window.__relogin.reloads++; });
  });
  await btn.click({ timeout: 8000 });
  await page.waitForTimeout(300);
  const s = await readSeams(page);
  // 设计契约：先试静默重座（1 次），重座不可用（本缝恒 false）才落 reload 兜底（1 次）。
  ok(label, s.reseats === 1 && s.reloads === 1, JSON.stringify(s));
}

const browser = await chromium.launch();
const shots = [];
for (const scheme of ['light', 'dark']) {
  // ── 正例：有效登录态 ────────────────────────────────────────────────
  {
    const { ctx, page, pageErrors } = await openMobile(browser, scheme, 'ok');
    await gotoPage(page, 'contacts');
    const c = await readContacts(page);
    console.log(`READING contacts/${scheme} ${JSON.stringify({ friends: c.friends, bots: c.botCount, botRows: c.botRows, reloginBtns: c.reloginBtns })}`);
    ok(`① 正例 联系人页好友条目 > 0（${scheme}）`, c.friends > 0, `friends=${c.friends}`);
    ok(`① 正例 联系人页 bot 条目 > 0（${scheme}）`, Math.max(c.botCount, c.botRows) > 0, `botCount=${c.botCount} botRows=${c.botRows}`);
    ok(`① 正例 联系人页不出现失效/未登录块（${scheme}）`, c.reloginBtns === 0, `reloginBtns=${c.reloginBtns}`);
    const p1 = join(OUT, `mobile-contacts-data-${scheme}.png`);
    await page.screenshot({ path: p1 }); shots.push(p1);

    await gotoPage(page, 'messages');
    const m = await readMessages(page);
    console.log(`READING messages/${scheme} ${JSON.stringify({ convs: m.convs, notice: m.noticeKind, reloginBtns: m.reloginBtns })}`);
    ok(`① 正例 消息页会话条目 > 0（${scheme}）`, m.convs > 0, `convs=${m.convs}`);
    ok(`① 正例 消息页不出现登录块（${scheme}）`, m.noticeKind === null && m.reloginBtns === 0, `notice=${m.noticeKind} reloginBtns=${m.reloginBtns}`);
    const p2 = join(OUT, `mobile-messages-data-${scheme}.png`);
    await page.screenshot({ path: p2 }); shots.push(p2);
    ok(`① 零 pageerror（${scheme}）`, pageErrors.length === 0, JSON.stringify(pageErrors.slice(0, 2)));
    await ctx.close();
  }

  // ── 反例：失效态（两种断点各跑一遍，两页都必须给可操作失效面）───────
  for (const [mode, tag] of [['expired', 'A: ingress 门全拒'], ['expired-data', 'B: status 200 + 数据腿拒绝']]) {
    console.log(`\n-- 反例 ${tag} / ${scheme} --`);
    const { ctx, page, pageErrors } = await openMobile(browser, scheme, mode);
    await gotoPage(page, 'contacts');
    const c = await readContacts(page);
    console.log(`READING contacts-${mode}/${scheme} ${JSON.stringify({ authKind: c.authKind, loginKind: c.loginKind, reloginBtns: c.reloginBtns, reloginText: c.reloginText, text: c.text })}`);
    ok(`② 反例 联系人页=失效态（auth 块）（${scheme}）`, c.authKind === 'auth', `authKind=${c.authKind}`);
    ok('② 反例 联系人页含可点重登键', c.reloginBtns >= 1 && !!ZH.relogin && c.reloginText === ZH.relogin, `btns=${c.reloginBtns} text="${c.reloginText}" expect="${ZH.relogin}"`);
    ok('③ 反例 联系人页不用空态冒充（不含 contacts.empty）', !!ZH.contactsEmpty && !c.text.includes(ZH.contactsEmpty), `contactsEmpty="${ZH.contactsEmpty}"`);
    const p3 = join(OUT, `mobile-contacts-expired-${scheme}.png`);
    await page.screenshot({ path: p3 }); shots.push(p3);

    await armSeams(page);
    await clickRelogin(page, '③ 失效态点重登 → 走动既有重登腿（联系人页）');

    await gotoPage(page, 'messages');
    const m = await readMessages(page);
    console.log(`READING messages-${mode}/${scheme} ${JSON.stringify({ notice: m.noticeKind, reloginBtns: m.reloginBtns, text: m.text.slice(0, 90) })}`);
    ok(`② 反例 消息页=失效态（expired 通知）（${scheme}）`, m.noticeKind === 'expired', `notice=${m.noticeKind}`);
    ok('② 反例 消息页含可点重登键', m.reloginBtns >= 1 && m.reloginText === ZH.relogin, `btns=${m.reloginBtns} text="${m.reloginText}"`);
    ok('② 反例 两页文案互不相同（失效不许同句）',
      !!ZH.sessionExpired && !!ZH.authExpired && ZH.sessionExpired !== ZH.authExpired && m.text.includes(ZH.sessionExpired),
      `contacts="${ZH.authExpired}" messages="${ZH.sessionExpired}"`);
    ok('③ 反例 消息页不把失效说成未登录（不含 messages.loginRequired）', !!ZH.loginRequired && !m.text.includes(ZH.loginRequired), `loginRequired="${ZH.loginRequired}"`);
    ok('③ 反例 消息页不用空态冒充（不含 messages.empty）', !!ZH.messagesEmpty && !m.text.includes(ZH.messagesEmpty), `messagesEmpty="${ZH.messagesEmpty}"`);
    const p4 = join(OUT, `mobile-messages-expired-${scheme}.png`);
    await page.screenshot({ path: p4 }); shots.push(p4);

    await armSeams(page);
    await clickRelogin(page, '③ 失效态点重登 → 走动既有重登腿（消息页）');
    ok(`② 零 pageerror（失效态 ${scheme}）`, pageErrors.length === 0, JSON.stringify(pageErrors.slice(0, 2)));
    const bg = await page.evaluate(() => getComputedStyle(document.body).backgroundColor);
    console.log(`READING scheme=${scheme} body.backgroundColor=${bg}`);
    await ctx.close();
  }
}
await browser.close();
writeFileSync(join(OUT, 'readings.json'), JSON.stringify({ web: WEB, zh: ZH, failures, shots }, null, 2));
console.log(`\n==== neblink-auth-mobile: ${failures === 0 ? 'ALL PASS' : failures + ' FAIL'} (web=${WEB}) ====`);
process.exit(failures === 0 ? 0 : 1);
