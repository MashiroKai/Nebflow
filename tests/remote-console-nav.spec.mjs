#!/usr/bin/env node
// remote-console-nav.spec.mjs — 远程档（从另一台电脑设备访问控制台）左侧导航条
// 四枚入口的可点性 / 可见性闸。
//
// 作者 2026-12-05 13:29 报（逐字）：「怎么我从其他电脑设备上访问控制台，这几个按钮
// 都点不开了」+ 现场截图（竖排四枚图标全灰）。
//
// 判定面（对未修源码直跑应报红 —— A 组是本次修复的全部内容）：
//   A 远程轻量档（非本机来源、LNA 未授权）：四枚入口可点 **且点开能看见**
//     A1 无 disabled / aria-disabled / pointer-events:none / inert
//     A2 elementFromPoint(中心) 命中该按钮或其子孙（无遮挡层）
//     A3 真实点击后目标视图可见（侧栏展开 + 目标面板 active + 面板宽度 > 0；
//        或 overlay 打开）——「点了没反应」= 红
//     A4 点开后入口进入按下态（不是灰着的死按钮）
//   B 本机档（对照）行为不变：四枚同样可点、点开同样可见
//   C 空态：目标视图内容为空时给空态文案（非空字符串），不以置灰/空白占位
//   D 零 pageerror
//
// 隔离：自足 —— page.route 从磁盘注入真 web 树，零端口、零后端、零实例；
// 「远程档」= 非 127.0.0.1/localhost 的来源（deviceTier.js computeTier），这里用
// 127.0.0.2（回环网段、同样走到本机，但请求全被 route 拦截 ⇒ 不需要监听端口）。
//
// Run: node tests/remote-console-nav.spec.mjs [--shoot] [--probe]
//   REMOTE_NAV_WEB      指向别的 web 树（「改前腿」反证）
//   REMOTE_NAV_EVIDENCE 截图落地目录
//   --probe             只取证不断言（打印 DOM 实况后 exit 0）
import { chromium } from 'playwright';
import { readFileSync, mkdirSync } from 'node:fs';
import { dirname, extname, join, normalize, sep } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const WEB = normalize(process.env.REMOTE_NAV_WEB || join(HERE, '..', 'src', 'main', 'resources', 'web'));
const EVIDENCE = process.env.REMOTE_NAV_EVIDENCE || join(HERE, '..', 'evidence');
const PROBE = process.argv.includes('--probe');
const SHOOT = process.argv.includes('--shoot') || PROBE;

const MIME = {
  '.html': 'text/html; charset=utf-8', '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8', '.css': 'text/css; charset=utf-8',
  '.json': 'application/json', '.svg': 'image/svg+xml', '.png': 'image/png',
  '.jpg': 'image/jpeg', '.woff2': 'font/woff2', '.woff': 'font/woff', '.ttf': 'font/ttf',
};
const SID = 'remote-console-nav-session';

const checks = [];
function check(name, ok, extra = '') {
  checks.push({ name, ok });
  console.log(`${ok ? 'PASS' : 'FAIL'}  ${name}${extra ? '  — ' + extra : ''}`);
}

function wireRoutes(page) {
  return page.route('**/*', (route) => {
    const url = new URL(route.request().url());
    let p = decodeURIComponent(url.pathname);
    if (p === '/') p = '/index.html';
    if (p === '/api/sessions') {
      return route.fulfill({
        status: 200, contentType: 'application/json',
        body: JSON.stringify({ sessions: [{ id: SID, name: 'Smoke', agentName: 'Nebula' }], activeId: SID }),
      });
    }
    if (p.startsWith('/api/')) return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
    const file = normalize(join(WEB, p));
    if (file !== WEB && !file.startsWith(WEB + sep)) return route.fulfill({ status: 403, body: 'forbidden' });
    try {
      return route.fulfill({ status: 200, contentType: MIME[extname(file)] || 'application/octet-stream', body: readFileSync(file) });
    } catch {
      return route.fulfill({ status: 404, body: 'not found' });
    }
  });
}

function wireWs(page) {
  return page.routeWebSocket(/\/ws/, (ws) => {
    // friends ON：作者现场截图里四枚图标（消息/联系人/手机接入/收藏）全在，
    // 所以复现必须开这一档（release 默认关会把消息/联系人从 DOM 摘掉）。
    const sendConfig = () => ws.send(JSON.stringify({
      type: 'configData', config: '{"features":{"friends":true}}', configured: true, onboarding: 'done',
    }));
    const sendSessions = () => ws.send(JSON.stringify({
      type: 'sessionList', sessions: [{ id: SID, name: 'Smoke', agentName: 'Nebula' }], folders: [], activeId: SID,
    }));
    // 帧随连接立即发（无固定延时）：判定先于/晚于挂载都必须收敛到同一根条 ——
    // 这条时序由 activity-bar-friend-entry-race.spec.mjs 正面钉住；本闸不再人为
    // 把帧推到挂载之后（加载竞态修复批 2026-12-05，原 600ms 延后已删）。
    sendConfig(); sendSessions();
    ws.onMessage((raw) => {
      let msg; try { msg = JSON.parse(raw); } catch { return; }
      if (msg.type === 'ping') { ws.send(JSON.stringify({ type: 'pong' })); return; }
      if (msg.type === 'getConfig') setTimeout(sendConfig, 0);
      else if (msg.type === 'getSessions' || msg.type === 'listSessions') setTimeout(sendSessions, 0);
      else if (msg.type === 'getHistory') ws.send(JSON.stringify({ type: 'historyPage', sessionId: msg.sessionId, messages: [], hasMore: false, offset: 0 }));
    });
  });
}

const ENTRIES = [
  { id: 'messages-btn', view: 'panel-messages', label: '消息' },
  { id: 'contacts-btn', view: 'panel-contacts', label: '联系人' },
  { id: 'social-btn', view: 'social-overlay', label: '手机接入' },
  { id: 'favorites-btn', view: 'panel-favorites', label: '收藏' },
];

/** 四枚入口的 DOM 实况（改前取证面）。 */
async function dumpBar(page) {
  return page.evaluate((ids) => {
    const out = [];
    for (const id of ids) {
      const el = document.getElementById(id);
      if (!el) { out.push({ id, present: false }); continue; }
      const cs = getComputedStyle(el);
      const r = el.getBoundingClientRect();
      const cx = r.left + r.width / 2;
      const cy = r.top + r.height / 2;
      const hit = (r.width > 0 && r.height > 0) ? document.elementFromPoint(cx, cy) : null;
      out.push({
        id, present: true,
        rect: { left: +r.left.toFixed(1), top: +r.top.toFixed(1), w: +r.width.toFixed(1), h: +r.height.toFixed(1) },
        hidden: el.hidden, disabledAttr: el.getAttribute('disabled'), disabledProp: el.disabled === true,
        ariaDisabled: el.getAttribute('aria-disabled'), ariaPressed: el.getAttribute('aria-pressed'),
        className: el.className,
        display: cs.display, visibility: cs.visibility, opacity: cs.opacity,
        pointerEvents: cs.pointerEvents, color: cs.color, cursor: cs.cursor,
        insideInert: !!el.closest('[inert]'),
        hitElement: hit ? (hit.id || hit.className || hit.tagName) : null,
        hitOwn: !!hit && (hit === el || el.contains(hit)),
      });
    }
    const sb = document.getElementById('sidebar');
    return {
      tier: document.documentElement.dataset.deviceTier,
      snapshot: window.__DEVICE_TIER__ || null,
      sidebar: sb ? { display: getComputedStyle(sb).display, width: +sb.getBoundingClientRect().width.toFixed(1) } : null,
      collapsed: document.body.classList.contains('sidebar-collapsed'),
      entries: out,
    };
  }, ENTRIES.map((e) => e.id));
}

/** 点开后的「看得见」读数：目标视图是否真的呈现给用户。 */
async function viewState(page, viewId) {
  return page.evaluate((vid) => {
    const sb = document.getElementById('sidebar');
    const v = document.getElementById(vid);
    const r = v ? v.getBoundingClientRect() : null;
    const activePanel = document.querySelector('#sidebar-panel .panel.active');
    return {
      sidebarVisible: !!sb && getComputedStyle(sb).display !== 'none' && sb.getBoundingClientRect().width > 0,
      collapsed: document.body.classList.contains('sidebar-collapsed'),
      activePanel: activePanel ? activePanel.id : null,
      viewActive: !!v && (v.classList.contains('active') || v.classList.contains('on')),
      viewWidth: r ? +r.width.toFixed(1) : 0,
      viewText: v ? (v.innerText || '').replace(/\s+/g, ' ').trim().slice(0, 120) : '',
      overlayOn: vid === 'social-overlay' ? (v?.classList.contains('on') || false) : false,
    };
  }, viewId);
}

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

async function closeSocial(page) {
  const open = await page.evaluate(() => document.getElementById('social-overlay')?.classList.contains('on') || false);
  if (!open) return;
  await page.keyboard.press('Escape');
  await sleep(200);
}

async function boot(browser, origin, viewport = { width: 1440, height: 900 }) {
  const ctx = await browser.newContext({ viewport });
  const page = await ctx.newPage();
  const errors = [];
  page.on('pageerror', (e) => errors.push(e.message));
  await page.addInitScript(() => {
    localStorage.setItem('nebflow_token', 'remote-nav-token');
    localStorage.setItem('nebflow_locale', 'zh-CN');
  });
  await wireRoutes(page);
  await wireWs(page);
  await page.goto(`${origin}/`);
  await page.waitForFunction(() => !!document.documentElement.dataset.deviceTier, null, { timeout: 20000 });
  // 好友入口：等真条件（首帧 configData 已落 + 入口在 DOM），不睡固定时长。
  await page.waitForFunction(async () => {
    const s = (await import('/js/state.js')).default;
    return s.parsedConfig !== null && !!document.getElementById('messages-btn') && !!document.getElementById('contacts-btn');
  }, null, { timeout: 20000 });
  // 入场门揭幕后才有可点的条（门面在场会吃掉 elementFromPoint 的命中）——等真
  // 信号（root 类摘除 + 门面 display:none），不再用固定等待。
  await page.waitForFunction(() => {
    const face = document.getElementById('nf-boot-gate');
    return !document.documentElement.classList.contains('nf-boot-gate')
      && (!face || getComputedStyle(face).display === 'none');
  }, null, { timeout: 20000 });
  return { ctx, page, errors };
}

function shootDir() {
  if (!SHOOT) return null;
  mkdirSync(EVIDENCE, { recursive: true });
  return EVIDENCE;
}

const browser = await chromium.launch();
const shots = shootDir();

// ── A：远程轻量档 ─────────────────────────────────────────
const remote = await boot(browser, 'http://127.0.0.2:9001');
const remoteDump = await dumpBar(remote.page);
console.log('REMOTE DUMP ' + JSON.stringify(remoteDump, null, 2));
if (shots) {
  await remote.page.locator('#activity-bar').screenshot({ path: join(shots, 'remote-tier-bar-before.png') }).catch(() => {});
}

check('A0 remote origin lands on remote-lite', remoteDump.tier === 'remote-lite', String(remoteDump.tier));
for (const e of remoteDump.entries) {
  if (!e.present) { check(`A1 ${e.id} present`, false, 'absent from DOM'); continue; }
  check(`A1 ${e.id} no disabled`, e.disabledProp === false && e.disabledAttr === null && e.insideInert === false);
  check(`A1 ${e.id} aria-disabled not true`, e.ariaDisabled !== 'true', String(e.ariaDisabled));
  check(`A1 ${e.id} pointer-events auto`, e.pointerEvents !== 'none', e.pointerEvents);
  check(`A2 ${e.id} elementFromPoint hits it`, e.hitOwn === true, `hit=${e.hitElement}`);
}

for (const entry of ENTRIES) {
  await closeSocial(remote.page);
  const clickErr = await remote.page.click(`#${entry.id}`, { timeout: 5000 }).then(() => null).catch((err) => err.message.split('\n')[0]);
  check(`A3 ${entry.id} reachable`, clickErr === null, clickErr || '');
  await sleep(450);
  const st = await viewState(remote.page, entry.view);
  const visible = entry.view === 'social-overlay'
    ? st.overlayOn === true
    : (st.sidebarVisible && st.viewActive === true && st.viewWidth > 0 && st.activePanel === entry.view);
  check(`A3 ${entry.id} opens a VISIBLE view`, visible, JSON.stringify(st));
  const pressed = await remote.page.evaluate((id) => document.getElementById(id)?.getAttribute('aria-pressed'), entry.id);
  check(`A4 ${entry.id} shows pressed state`, pressed === 'true' || entry.view === 'social-overlay', String(pressed));
  if (entry.view !== 'social-overlay') {
    check(`C ${entry.id} renders content or empty state`, st.viewText.length > 0, JSON.stringify(st.viewText));
  }
  if (shots) await remote.page.screenshot({ path: join(shots, `remote-after-${entry.id}.png`) });
}
await closeSocial(remote.page);
check('D remote no page errors', remote.errors.length === 0, remote.errors.join('; '));
await remote.ctx.close();

// ── B：本机档（对照）────────────────────────────────────
const local = await boot(browser, 'http://127.0.0.1:9002');
const localDump = await dumpBar(local.page);
console.log('LOCAL DUMP ' + JSON.stringify(localDump, null, 2));
check('B0 local origin lands on local tier', localDump.tier === 'local', String(localDump.tier));
check('B0 local boots with the Side Bar expanded (baseline unchanged)', localDump.collapsed === false && localDump.sidebar?.width > 0, JSON.stringify(localDump.sidebar));
for (const e of localDump.entries) {
  if (!e.present) { check(`B1 ${e.id} present`, false, 'absent from DOM'); continue; }
  check(`B1 ${e.id} no disabled`, e.disabledProp === false && e.ariaDisabled !== 'true');
  check(`B2 ${e.id} elementFromPoint hits it`, e.hitOwn === true, `hit=${e.hitElement}`);
}
for (const entry of ENTRIES) {
  await closeSocial(local.page);
  const clickErr = await local.page.click(`#${entry.id}`, { timeout: 5000 }).then(() => null).catch((err) => err.message.split('\n')[0]);
  check(`B3 ${entry.id} reachable`, clickErr === null, clickErr || '');
  await sleep(350);
  const st = await viewState(local.page, entry.view);
  const visible = entry.view === 'social-overlay'
    ? st.overlayOn === true
    : (st.sidebarVisible && st.viewActive === true && st.activePanel === entry.view);
  check(`B3 ${entry.id} opens a VISIBLE view`, visible, JSON.stringify(st));
}
await closeSocial(local.page);
if (shots) {
  await local.page.screenshot({ path: join(shots, 'local-after-entries.png') });
  await local.page.locator('#activity-bar').screenshot({ path: join(shots, 'local-tier-bar.png') }).catch(() => {});
}
check('D local no page errors', local.errors.length === 0, local.errors.join('; '));
await local.ctx.close();

// ── M：手机档（对照：这条竖条是桌面壳，手机档整壳退场）──────────
const mob = await boot(browser, 'http://127.0.0.1:9003', { width: 390, height: 812 });
const mobDump = await dumpBar(mob.page);
check('M0 phone viewport lands on mobile tier', mobDump.tier === 'mobile', String(mobDump.tier));
check('M0 phone retires the desktop Activity Bar (mobile shell unchanged)',
  await mob.page.evaluate(() => getComputedStyle(document.getElementById('activity-bar')).display === 'none'));
check('D mobile no page errors', mob.errors.length === 0, mob.errors.join('; '));
await mob.ctx.close();

// ── E：展开落点（远程轻量档：键盘展开不得落在被隐藏的文件面板上）────
const remote2 = await boot(browser, 'http://127.0.0.2:9004');
await remote2.page.click('#messages-btn', { timeout: 5000 }).catch(() => {});
await sleep(300);
await remote2.page.click('#messages-btn', { timeout: 5000 }).catch(() => {}); // 再点一次 = 收起
await sleep(300);
await remote2.page.evaluate(() => document.body.click());
await remote2.page.keyboard.press('Meta+b');
await sleep(400);
const kbState = await viewState(remote2.page, 'panel-messages');
check('E1 ⌘B expand lands on a usable panel (no empty bar)',
  kbState.sidebarVisible === true && kbState.activePanel === 'panel-messages', JSON.stringify(kbState));
await remote2.ctx.close();

await browser.close();

const failed = checks.filter((c) => !c.ok);
console.log(`\n${checks.length - failed.length}/${checks.length} passed`);
if (PROBE) {
  console.log('\nPROBE MODE — assertions not enforced');
  process.exit(0);
}
process.exit(failed.length ? 1 : 0);
