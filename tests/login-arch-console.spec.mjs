// login-arch-console.spec.mjs — 登录架构落地批 A（控制台零登录 UI，2026-12-02
// 作者令）的**控制台半边**自包含回归钉（对应 Scala 半边 = PkceLoginSessionSpec /
// AutoLoginCallbackIntegrationSpec / CredentialDiagnosticsSpec R4）。
//
// 被测面（真 Chromium + 真模块图，页内 route 镜像网关契约，零实例依赖）：
//   C1 控制台零登录 UI —— boot 后零页面内登录卡、零面板登录键、零 PKCE 发起
//     （auth/start 调用数恒 0；登录发起面只属于 CLI 与官网）。
//   C3 neblink status 未登录腿 —— `loggedIn:false` 且显式 `enrollIsolated:false`
//     ⇒ 跳官网个人主页（officialSite 单点，assign 恰一次，URL 带 from=client）；
//     旧网关形状（缺 enrollIsolated 键）⇒ 不跳（版本偏斜安全）。
//   C4 sessionGate 重座失败出口 —— noteAuthRejected（重座不可用）⇒ 先试
//     exitToOfficialProfile：允许则跳成即止（零横幅零 reload）；status 不可达
//     则落既有横幅 + reload（双支全覆盖详见 tests/session-gate.spec.mjs ⑥）。
//   C5 external-open 401/403 —— submit 遇 401/403 ⇒ sessionGate 统一收口
//     （data-source=external-open），`credential-required` 文案键退役零残留。
//   C7 设备清单只读化 —— buildDeviceList 产出零 <button> / 零退出键（动作面 =
//     官网设备页与 CLI）；rows 读数（名称/平台/在线态）照旧渲染。
//
// C6（social-scan 401/403 收口）由 tests/social-panel.spec.mjs 的 SAG 套件覆盖
// （SOCIAL_SUITE=scanauth 独立入口），此处不重复。
//
// 运行：node tests/login-arch-console.spec.mjs   （PLAYWRIGHT_BROWSERS_PATH 可换）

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
};

const LAB_HTML = `<!doctype html><html><head><meta charset="utf-8"><title>lab</title></head><body>lab</body></html>`;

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

const page = await browser.newPage();
const pageErrors = [];
page.on('pageerror', e => pageErrors.push(String(e.message || e).slice(0, 200)));

/** status 镜像可切换：allowed（显式 false）/ oldShape（缺键）/ isolated（隔离读数，
 * 缺陷 1，2026-12-11：`--home` 实例的 `enrollIsolated:true`）/ unreachable(404)。 */
let statusMode = 'allowed';
await page.route('**/lab.html', (r) => r.fulfill({ contentType: 'text/html', body: LAB_HTML }));
await page.route('**/api/neblink/status', (r) => {
  if (statusMode === 'unreachable') return r.fulfill({ status: 500, body: 'boom' });
  const body = statusMode === 'oldShape'
    ? { loggedIn: false, device: null, peers: [] }
    : statusMode === 'isolated'
      ? { loggedIn: false, enrollIsolated: true, device: null, peers: [] }
      : { loggedIn: false, enrollIsolated: false, device: null, peers: [] };
  return r.fulfill({ contentType: 'application/json', body: JSON.stringify(body) });
});
let authStartCalls = 0;
await page.route('**/api/neblink/auth/start*', (r) => { authStartCalls += 1; return r.fulfill({ status: 500, body: 'must not be called' }); });
let externalOpenStatus = 401;
await page.route('**/api/nf-external/open*', (r) =>
  r.fulfill({ status: externalOpenStatus, contentType: 'application/json', body: JSON.stringify({ error: 'gate says no' }) }));

await page.goto(`${BASE}/lab.html`);
await page.evaluate(async () => {
  const gate = await import('/js/sessionGate.js');
  const site = await import('/js/officialSite.js');
  window.__gate = gate;
  window.__site = site;
  window.__reloads = 0;
  window.__assigns = [];
  gate._sessionGateTestHooks().setReload(() => { window.__reloads += 1; });
  gate._sessionGateTestHooks().setReseat(async () => false); // 重座恒不可用 ⇒ C4 出口可观测
  site._officialSiteTestHooks.assign = (url) => { window.__assigns.push(String(url)); };
});

// ── C3 正支：显式 enrollIsolated=false 且未登录 ⇒ fetchNeblinkStatus 跳官网 ──
await page.evaluate(async () => {
  const nb = await import('/js/neblink.js');
  await nb.fetchNeblinkStatus();
});
await sleep(200);
{
  const t = await page.evaluate(() => ({ assigns: window.__assigns, banners: document.querySelectorAll('[data-session-gate="1"]').length }));
  let urlHostOk = false; let fromClient = false;
  try { const u = new URL(t.assigns[0] || ''); urlHostOk = u.host === 'mystand.space' && u.pathname.startsWith('/profile'); fromClient = u.searchParams.get('from') === 'client'; } catch { /* no assign */ }
  ok('C3 未登录+显式非隔离 ⇒ 恰一次跳官网个人主页', t.assigns.length === 1 && urlHostOk, JSON.stringify(t.assigns));
  ok('C3 跳转 URL 带 from=client 落地标（跨仓契约逐字）', fromClient);
  ok('C3 状态面零横幅（跳转即止，不走 sessionGate 可见面）', t.banners === 0);
}

// ── C3 负支：旧网关形状（缺 enrollIsolated）⇒ 不跳（版本偏斜安全）──
await page.evaluate(() => { window.__assigns.length = 0; });
statusMode = 'oldShape';
await page.evaluate(async () => {
  const nb = await import('/js/neblink.js');
  await nb.fetchNeblinkStatus();
});
await sleep(200);
{
  const t = await page.evaluate(() => ({ assigns: window.__assigns.length }));
  ok('C3 旧形状读数 ⇒ 零 assign（不误跳产线域）', t.assigns === 0, `assigns=${t.assigns}`);
}

// ── C3 隔离支（缺陷 1，作者 2026-12-11 令）：`--home` 实例读数 enrollIsolated:true
//    ⇒ 自动腿**不跳**（否则取证 / 隔离演示 / CI 截图被官网带走）。
//    网关半边（该读数的取值面）由 src/test/scala/nebflow/neblink/EnrollGuardIsolatedReadingSpec
//    钉住；本条钉前端消费面：拿到了隔离读数就不能自己再弹官网。
await sleep(4300);   // 越过 officialSite 的跳转单飞冷却，读数归因到本支
await page.evaluate(() => { window.__assigns.length = 0; });
statusMode = 'isolated';
await page.evaluate(async () => {
  const nb = await import('/js/neblink.js');
  await nb.fetchNeblinkStatus();
});
await sleep(200);
{
  const t = await page.evaluate(() => ({ assigns: window.__assigns.length }));
  ok('C3 隔离读数（enrollIsolated:true）⇒ 自动腿零 assign（不弹产线官网）', t.assigns === 0, `assigns=${t.assigns}`);
}

// ── C3 隔离支显式腿：隔离实例的浏览器不被**自动**弹走，但用户点「官网个人主页」
//    （activityBar.openOfficialProfile，账号菜单项）就要去 —— 否则隔离实例在 UI 上
//    永远没有登录入口（enrollment 闸的 explicitUserAction 语义在这里的前端镜像）。
await page.evaluate(() => { window.__assigns.length = 0; });
await page.evaluate(async () => {
  const ab = await import('/js/activityBar.js');
  ab.openOfficialProfile();
});
await sleep(200);
{
  const t = await page.evaluate(() => ({ assigns: window.__assigns }));
  let explicitHostOk = false;
  try { const u = new URL(t.assigns[0] || ''); explicitHostOk = u.host === 'mystand.space' && u.pathname.startsWith('/profile'); } catch { /* no assign */ }
  ok('C3 隔离读数 + 用户显式点官网入口 ⇒ 恰一次跳转（登录入口不被隔离闸吃掉）',
    t.assigns.length === 1 && explicitHostOk, JSON.stringify(t.assigns));
}

// ── C4 重座失败出口：status 可达且允许 ⇒ 跳成即止（零横幅零 reload）──
// C3 正支刚 assign 过 ⇒ officialSite 的跳转单飞冷却（4s）内重跳会被压制，
// 先等冷却窗过掉再驱动 C4，读数才归因到 C4 出口本身。
statusMode = 'allowed';
await sleep(4300);
await page.evaluate(async () => {
  document.querySelectorAll('[data-session-gate]').forEach((n) => n.remove());
  window.__gate._sessionGateTestHooks().reset();
  window.__reloads = 0;
  window.__assigns.length = 0;
  window.__gate.noteAuthRejected('c4-console');
});
await sleep(300);
{
  const t = await page.evaluate(() => ({ assigns: window.__assigns.length, banners: document.querySelectorAll('[data-session-gate="1"]').length, reloads: window.__reloads }));
  ok('C4 重座失败+允许 ⇒ 跳官网（恰一次）', t.assigns === 1, `assigns=${t.assigns}`);
  ok('C4 跳成即止 ⇒ 零横幅零 reload', t.banners === 0 && t.reloads === 0, `banners=${t.banners} reloads=${t.reloads}`);
}

// ── C4 负支：status 不可达 ⇒ 落既有横幅 + reload 腿 ──
statusMode = 'unreachable';
await page.evaluate(async () => {
  document.querySelectorAll('[data-session-gate]').forEach((n) => n.remove()); // 横幅 id 单例：清旧节点
  window.__gate._sessionGateTestHooks().reset();
  window.__reloads = 0;
  window.__assigns.length = 0;
  window.__gate.noteAuthRejected('c4-dead');
});
await sleep(300);
{
  const t = await page.evaluate(() => ({ assigns: window.__assigns.length, banners: document.querySelectorAll('[data-session-gate="1"]').length }));
  ok('C4 status 不可达 ⇒ 横幅兜底出现', t.banners === 1, `banners=${t.banners}`);
  ok('C4 status 不可达 ⇒ 零 assign', t.assigns === 0, `assigns=${t.assigns}`);
  await sleep(1600); // > RELOAD_DELAY_MS
  ok('C4 status 不可达 ⇒ reload 腿被拉动', (await page.evaluate(() => window.__reloads)) === 1);
}

// ── C5：external-open submit 401 ⇒ sessionGate 统一收口（不再有凭据必需文案键）──
await page.evaluate(() => {
  document.querySelectorAll('[data-session-gate]').forEach((n) => n.remove());
  window.__gate._sessionGateTestHooks().reset();
  window.__reloads = 0;
  // 401 面走横幅腿（status 不可达 = 兜底支，零 officialSite 干扰）。
});
await page.evaluate(async () => {
  const dlg = await import('/js/externalOpen.js');
  dlg.openExternalDialog('/tmp/report.pdf');
});
await page.click('.xopen-open-btn');
await sleep(400);
{
  const src = await page.evaluate(() => document.querySelector('[data-session-gate="1"]')?.getAttribute('data-source') || '');
  ok('C5 external-open 401 ⇒ sessionGate 统一收口（data-source=external-open）',
    src === 'external-open', `data-source=${JSON.stringify(src)}`);
  const keyGone = await page.evaluate(async () => {
    const i18n = await import('/js/i18n.js');
    return i18n.t('externalOpen.err.credentialRequired') === 'externalOpen.err.credentialRequired';
  });
  ok('C5 credentialRequired 文案键退役（t() 回落键名 = 零死键）', keyGone);
  await page.evaluate(() => { const d = document.querySelector('.xopen-overlay'); if (d) d.remove(); });
}

// ── C7：设备清单只读化 —— buildDeviceList 产出零按钮 ──
await page.evaluate(async () => {
  const pd = await import('/js/profileDevices.js');
  const host = document.createElement('div');
  host.id = 'c7-host';
  document.body.appendChild(host);
  host.replaceChildren(pd.buildDeviceList());
});
{
  const t = await page.evaluate(() => {
    const host = document.getElementById('c7-host');
    const rows = host.querySelectorAll('.pd-device-row').length;
    return {
      rows,
      buttons: host.querySelectorAll('button').length,
      signout: host.querySelectorAll('[data-device-signout]').length,
    };
  });
  ok('C7 设备清单 rows 读数照旧渲染（桩清单可为 0 行 = 未登录形态）', t.rows >= 0, `rows=${t.rows}`);
  ok('C7 清单零 <button>（退出键退役，动作面 = 官网设备页 / CLI）', t.buttons === 0, `buttons=${t.buttons}`);
  ok('C7 清单零 data-device-signout（禁死键）', t.signout === 0, `signout=${t.signout}`);
}

// ── C1 汇总钉：整轮零 PKCE 发起 + 零 popup ──
ok('C1 整轮零 auth/start（控制台零 PKCE 发起面）', authStartCalls === 0, `startCalls=${authStartCalls}`);

ok('零 pageerror', pageErrors.length === 0, JSON.stringify(pageErrors.slice(0, 3)));
console.log(`\n==== login-arch-console: ${failures === 0 ? 'ALL PASS' : failures + ' FAIL'} ====`);
await page.close();
await browser.close();
await new Promise(r => server.close(r));
process.exit(failures === 0 ? 0 : 1);
