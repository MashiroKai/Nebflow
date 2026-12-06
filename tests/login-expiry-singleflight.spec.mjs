// login-expiry-singleflight.spec.mjs — 登录失效弹窗循环 + 旧域跳转修复批
// （作者 2026-10-31 07:33/07:36 手机实测报障 + 07:37 根因令）的自包含回归钉。
//
// 🔴 登录架构落地批 A 换代（2026-12-02 作者令：控制台零登录 UI）：页面内登录卡
//   （#nebflow-login-modal / #login-unified / #login-open-auth）与面板「重新登录」
//   键（.fm-login-btn）整件退役；App 内登录入口只剩「跳官网个人主页」
//   （activityBar openLoginModal → officialSite.js 单点，隔离闸判据在彼处）。
//   本 spec 原判据随之换代 —— 卡死根（弹窗循环）的防复发钉保留在「零 popup +
//   零登录卡 + 零 PKCE 发起」，动作面判据翻转为退役面禁死键：
//   ① 失效自动链零 window.open、零页面内登录卡（退役面零残留）、零 auth/start
//     （控制台不再发起 PKCE —— 登录发起面只属于 CLI 与官网）；
//   ② 登录失效单例闩（friendsApi.notifyAuthRequired）原样钉住：一个失效回合
//     全站只派一次 fm-auth-required；fm-auth-resolved 复位后下一段失效照常首派；
//   ③ 联系人失效块：失效文案两区可见，但零「重新登录」键、零「重试」键
//     （只读兜底文案；跳转走全局链）；
//   ④ 跳转腿负控：本镜像是「凭据活着」的形态（status 无 enrollIsolated 键）⇒
//     官网跳转判据不过 ⇒ assign 零调用（隔离闸不误跳产线域的机械读数）。
//
// 场景形态：NebLink 本机凭据活着（/api/neblink/status loggedIn:true）但好友域
//  会话已死（/api/friends 恒 403）——正是作者报障时的真实形态：boot 即触发的
//  好友取数 403 ⇒ 首派 fm-auth-required。
//
// 🔴 诚实申报（与 rcptcode spec 同款纪律）：本 spec 的「网关」= 页内 route 的
//   契约镜像；覆盖**前端消费链**。零实例依赖：不起 gateway（无 sbt、零端口占用）。
// 运行：node tests/login-expiry-singleflight.spec.mjs

import { chromium } from 'playwright';
import { createServer } from 'node:http';
import { readFile } from 'node:fs/promises';
import { join, dirname, extname } from 'node:path';
import { fileURLToPath } from 'node:url';

const ROOT = join(dirname(fileURLToPath(import.meta.url)), '..');
const WEB = join(ROOT, 'src', 'main', 'resources', 'web');

let failures = 0;
function ok(name, cond, extra = '') {
  console.log(`${cond ? 'PASS' : 'FAIL'}  ${name}${extra ? '  — ' + extra : ''}`);
  if (!cond) failures++;
}
const sleep = ms => new Promise(r => setTimeout(r, ms));

const MIME = {
  '.html': 'text/html', '.js': 'text/javascript', '.mjs': 'text/javascript',
  '.css': 'text/css', '.svg': 'image/svg+xml', '.png': 'image/png',
  '.ico': 'image/x-icon', '.json': 'application/json',
  '.woff2': 'font/woff2', '.woff': 'font/woff', '.ttf': 'font/ttt',
};

const SRV = { authStartCalls: 0 };

const browser = await chromium.launch();
const server = createServer(async (req, res) => {
  try {
    const path = decodeURIComponent(new URL(req.url, 'http://x').pathname);
    const body = await readFile(join(WEB, path === '/' ? 'index.html' : path));
    res.writeHead(200, { 'Content-Type': MIME[extname(path)] || 'application/octet-stream' });
    res.end(body);
  } catch { res.writeHead(404); res.end('not found'); }
});
await new Promise(r => server.listen(0, '127.0.0.1', r));
const BASE = `http://127.0.0.1:${server.address().port}`;

const ctx = await browser.newContext({ viewport: { width: 1280, height: 900 }, colorScheme: 'light' });
await ctx.addInitScript(() => {
  localStorage.setItem('nebflow_token', 'dead-token');
  localStorage.setItem('neblink_token', 'dead-token');
  localStorage.setItem('nebflow_locale', 'zh-CN');
  localStorage.setItem('neblink_locale', 'zh-CN');
  window.__authRequired = 0;
  window.addEventListener('fm-auth-required', () => { window.__authRequired += 1; });
  window.__assigns = [];
});
let popupCount = 0;

const page = await ctx.newPage();
// 只数主窗派生的 popup（ctx.on('page') 会把 newPage() 本体也算进来，不可用作弹窗计数）。
page.on('popup', () => { popupCount += 1; });
const pageErrors = [];
page.on('pageerror', e => pageErrors.push(String(e.message || e).slice(0, 200)));

// 契约镜像：NebLink 凭据活着、好友域会话已死（恒 403 无语义码 = 被踢/失效形态）。
await page.route('**/api/**', async (route) => {
  const p = new URL(route.request().url()).pathname;
  const json = (status, body) => route.fulfill({ status, contentType: 'application/json', body: JSON.stringify(body) });
  if (p === '/api/neblink/status') {
    // 刻意**不带** enrollIsolated 键 = 旧网关形状 ⇒ officialProfileAllowed 不过
    // （隔离闸判据只认显式 false），④ 的 assign 零调用读数因此成立。
    return json(200, { loggedIn: true, relay: null, device: { id: 'd1', name: '本机', platform: 'macos', capabilities: {}, userDescription: '', avatarUrl: '', email: 'qa@example.com', displayName: 'QA' }, peers: [] });
  }
  if (p === '/api/friends') return json(403, { error: 'Missing or invalid token' });
  if (p === '/api/neblink/auth/start') {
    SRV.authStartCalls += 1;
    return json(200, { authorizeUrl: 'https://auth.mystand.space/oidc/auth?client_id=pkce-app&redirect_uri=http%3A%2F%2F127.0.0.1%3A6138%2Fauth%2Fcallback', slotId: 'slot-qa' });
  }
  if (p === '/api/conversations') return json(200, { conversations: [] });
  return json(200, {});
});
// WS 最小活会话镜像（cardwin/rcptcode 同形）：configData 到达才渲染活动栏按钮。
await ctx.routeWebSocket(/\/ws/, (ws) => {
  ws.send(JSON.stringify({ type: 'configData', configured: true, onboarding: 'done', models: [], defaults: {} }));
  ws.send(JSON.stringify({ type: 'sessionList', sessions: [], activeId: null, folders: [] }));
  ws.onMessage((raw) => {
    let m; try { m = JSON.parse(raw); } catch { return; }
    if (m.type === 'getHistory') ws.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0 }));
  });
});

await page.goto(BASE + '/index.html');
await page.waitForSelector('#contacts-btn', { state: 'attached', timeout: 15000 });
// boot 期好友取数 403 ⇒ 首派 fm-auth-required ⇒ 自动链走「跳官网」入口
// （本镜像无 enrollIsolated ⇒ 判据不过 ⇒ 不跳，页面留在原处）。
await sleep(600);

const t1 = await page.evaluate(() => ({
  auth: window.__authRequired,
  blockedToast: !!document.querySelector('.nebflow-toast'),
  loginModal: !!document.getElementById('nebflow-login-modal'),
  assigns: window.__assigns.length,
}));
ok('② 失效首派恰好一次（boot 期 401 轮询不叠派）', t1.auth === 1, `auth=${t1.auth}`);
ok('① 自动登录链零 window.open（无 popup 事件）', popupCount === 0, `popups=${popupCount}`);
ok('① 页面内登录卡零残留（批 A 退役面禁死键）', t1.loginModal === false);
ok('① 零「弹窗被拦截」toast（弹窗循环根已随卡退役）', t1.blockedToast === false);
ok('④ 跳转腿负控：旧形状读数 ⇒ 不离站（URL 未变）',
  new URL(page.url()).host === new URL(BASE).host, page.url().slice(0, 72));

// ── ② 闩的硬钉：同回合再炸 N 次 401 ⇒ 派发数不增；fm-auth-resolved 复位 ⇒ 再首派。
const t2 = await page.evaluate(async () => {
  const api = await import('/js/friendsApi.js');
  const burst = async () => { try { await api.getFriends(); } catch (_) { /* 403 预期 */ } };
  await burst(); await burst(); await burst();
  const latched = window.__authRequired;
  window.dispatchEvent(new CustomEvent('fm-auth-resolved'));
  await burst();
  return { latched, afterResolve: window.__authRequired };
});
ok('② 闩内 401 连爆不重演（3 连击派发零增量）', t2.latched === 1, `auth=${t2.latched}`);
ok('② fm-auth-resolved 复位后下一段失效照常首派', t2.afterResolve === 2, `auth=${t2.afterResolve}`);

// ── ③ 联系人失效块：关卡（已无卡可关）→ 开面板 → 展开「新的朋友」⇒ 文案两处 + 每块一枚重登键 ──
await page.click('#contacts-btn');
await page.waitForSelector('[data-fm-list-error="auth"]', { timeout: 10000 });
await page.click('.fm-nf-entry');
await page.waitForSelector('[data-fm-req-error="auth"]', { timeout: 10000 });
const t3 = await page.evaluate(() => ({
  textBlocks: document.querySelectorAll('#fm-contacts-body [data-fm-list-error="auth"], #fm-contacts-body [data-fm-req-error="auth"]').length,
  reloginBtns: document.querySelectorAll('#fm-contacts-body .fm-auth-relogin').length,
  retryBtns: [...document.querySelectorAll('#fm-contacts-body button')].filter(b => b.textContent.trim() === '重试').length,
}));
ok('③ 失效文案两区仍可见（好友列表区 + 请求区）', t3.textBlocks === 2, `blocks=${t3.textBlocks}`);
// 报障批 2026-12-06 改判：批 A 的「App 内无登录键」把失效面做成了零动作死字（作者手机端
// 实报「看不了自己的好友和 bot」）⇒ 失效块必须有**可点**重登键，且每块一枚（不重复挂载）。
ok('③ 失效块各有且仅有一枚「重新登录」键（每块一枚，单例不重复）', t3.reloginBtns === t3.textBlocks && t3.reloginBtns === 2, `btns=${t3.reloginBtns} blocks=${t3.textBlocks}`);
ok('③ auth 态不给「重试」（重拉对已死会话无意义）', t3.retryBtns === 0, `retry=${t3.retryBtns}`);

// ── ④ 控制台零登录发起面：整轮失效风暴后 auth/start 调用数必须为零 ──
ok('④ 零 auth/start（PKCE 发起面只属于 CLI 与官网，控制台零发起）', SRV.authStartCalls === 0, `startCalls=${SRV.authStartCalls}`);

ok('零 pageerror', pageErrors.length === 0, JSON.stringify(pageErrors.slice(0, 2)));
console.log(`\n==== login-expiry-singleflight: ${failures === 0 ? 'ALL PASS' : failures + ' FAIL'} ====`);
await ctx.close();
await browser.close();
await new Promise(r => server.close(r));
process.exit(failures === 0 ? 0 : 1);
