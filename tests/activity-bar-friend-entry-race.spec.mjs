#!/usr/bin/env node
// activity-bar-friend-entry-race.spec.mjs — 好友入口加载竞态（「消息」/「联系人」两颗
// 入口在错误到达顺序下被永久摘掉）的判据闸。
//
// 缺陷（修前现场，console-nav 批已在 feat/base 131a1c520 上取证、按范围未修）：
//   · activityBar.js 的 initActivityBar 无条件 detachFriendEntries()（摘入口），
//     enableFriendPanels() 在首个 configData 上回挂；
//   · main.js 的 friendsGateDecided 把判定锁存。
//   ⇒ 若首帧 configData 早于 initActivityBar 到达：回挂腿在「引用还是 null」处
//     早退，随后挂载腿把入口摘掉 ⇒ 消息/联系人永久消失，活动条四颗变两颗、不恢复。
//   修前闸为了绕开它，把 mock 的帧人为延后 600ms（真实实例时序）⇒ 真故障无人覆盖。
//
// 本闸判据（对未修树直跑必须报红 —— G2-G3 的「帧先到」序列就是红位）：
//   G1 全页真启动·帧随连接立即到达（**零固定延时**）：四颗入口在、顺序契约成立、
//      点开能看见面板、空态文案照旧（messages.empty / contacts.empty，非伪造）
//   G2 顺序矩阵（真 index.html + 真 activityBar 模块；main.js 阻塞 ⇒ 本闸按显式顺序
//      驱动同一个判定/挂载面）：帧先到 / 帧后到 / 帧不来 —— 三者都必须最终四颗入口在
//   G3 remote-lite 档 × 帧先到/帧后到：入口在且点得开，侧栏展开落点不退化成空栏
//      （activityBar.js 的 usablePanelId / 按需展开落点逻辑）
//   G4 零 pageerror（三组各自页面）
//
// 隔离：page.route 从磁盘注入真 web 树，mock REST/WS，零端口、零后端、零实例。
// Run:
//   node tests/activity-bar-friend-entry-race.spec.mjs
//   RACE_WEB=<另一棵树的 src/main/resources/web>   # 改前腿反证（base 树 ⇒ 红）
//   RACE_EVIDENCE=<目录>                            # 每组的活动条截图落地
import { chromium } from 'playwright-core';
import { readFileSync, mkdirSync } from 'node:fs';
import { dirname, extname, join, normalize, sep } from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const WEB = normalize(process.env.RACE_WEB || join(HERE, '..', 'src', 'main', 'resources', 'web'));
const EVIDENCE = process.env.RACE_EVIDENCE ? process.env.RACE_EVIDENCE : '';
const ZH = (await import(pathToFileURL(join(WEB, 'js', 'locales', 'zh-CN.js')).href)).default;
const MSGS_EMPTY = ZH['messages.empty'] || '';
const CONTACTS_EMPTY = ZH['contacts.empty'] || '';

const MIME = {
  '.html': 'text/html; charset=utf-8', '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8', '.css': 'text/css; charset=utf-8',
  '.json': 'application/json', '.svg': 'image/svg+xml', '.png': 'image/png',
  '.jpg': 'image/jpeg', '.woff2': 'font/woff2', '.woff': 'font/woff', '.ttf': 'font/ttf',
};
const SID = 'friend-entry-race-session';

let failures = 0;
function check(name, ok, extra = '') {
  console.log(`${ok ? 'PASS' : 'FAIL'}  ${name}${extra ? '  — ' + extra : ''}`);
  if (!ok) failures++;
}

function statusBody() {
  return {
    loggedIn: true,
    relay: { available: false, authRejected: false, lastRejectedStatusCode: null, lastRejectedAt: null, selfHeal: 'not-attempted' },
    device: { id: 'd1', name: '本机', platform: 'windows', userDescription: '', avatarUrl: '', email: 'qa@example.com' },
    peers: [],
  };
}

/** 静态树 + REST 桩（会话/好友都是「服务端明确答复为空」⇒ 空态文案合法出现）。 */
function wireRoutes(page, { blockMain = false } = {}) {
  return page.route('**/*', (route) => {
    const url = new URL(route.request().url());
    let p = decodeURIComponent(url.pathname);
    if (p === '/') p = '/index.html';
    if (p === '/api/sessions') {
      return route.fulfill({
        status: 200, contentType: 'application/json',
        body: JSON.stringify({ sessions: [{ id: SID, name: 'Race', agentName: 'Nebula' }], activeId: SID }),
      });
    }
    if (p.startsWith(`/api/sessions/${SID}/history`)) {
      return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ messages: [], total: 0, sessionId: SID }) });
    }
    if (p === '/api/neblink/status') {
      return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(statusBody()) });
    }
    if (p === '/api/conversations') {
      return route.fulfill({ status: 200, contentType: 'application/json', body: '[]' });
    }
    if (p === '/api/friends') {
      return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ friends: [], incoming: [], outgoing: [] }) });
    }
    if (p === '/api/groups' || p === '/api/groups/invites') {
      return route.fulfill({ status: 200, contentType: 'application/json', body: '[]' });
    }
    if (p.startsWith('/api/')) return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
    // G2/G3 顺序矩阵：main.js 不跑，判定/挂载面由本闸按显式顺序驱动（其余模块照常加载）。
    if (blockMain && p === '/js/main.js') return route.fulfill({ status: 200, contentType: 'text/javascript', body: '/* blocked: ordering matrix drives the real modules itself */' });
    const file = normalize(join(WEB, p));
    if (file !== WEB && !file.startsWith(WEB + sep)) return route.fulfill({ status: 403, body: 'forbidden' });
    try {
      return route.fulfill({ status: 200, contentType: MIME[extname(file)] || 'application/octet-stream', body: readFileSync(file) });
    } catch {
      return route.fulfill({ status: 404, body: 'not found' });
    }
  });
}

/**
 * WS 桩。帧在连接建立后**立即**发出（无 setTimeout 延时）——这正是修前 600ms 延后
 * 要避开的时序：判定与挂载的先后由 G2/G3 显式构造，不靠等。
 * @param {{frame?: 'on'|'off'|'never'}} opts
 */
function wireWs(page, { frame = 'on' } = {}) {
  return page.routeWebSocket(/\/ws/, (ws) => {
    const config = JSON.stringify({ features: { friends: frame !== 'off' } });
    const sendConfig = () => ws.send(JSON.stringify({ type: 'configData', config, configured: true, onboarding: 'done', models: [], defaults: {} }));
    const sendSessions = () => ws.send(JSON.stringify({
      type: 'sessionList', sessions: [{ id: SID, name: 'Race', agentName: 'Nebula' }], folders: [], activeId: SID,
    }));
    if (frame !== 'never') { sendConfig(); sendSessions(); }
    ws.onMessage((raw) => {
      let msg; try { msg = JSON.parse(raw); } catch { return; }
      if (msg.type === 'ping') { ws.send(JSON.stringify({ type: 'pong' })); return; }
      if (msg.type === 'getConfig') { if (frame !== 'never') sendConfig(); return; }
      if (msg.type === 'getSessions' || msg.type === 'listSessions') { if (frame !== 'never') sendSessions(); return; }
      if (msg.type === 'getHistory') ws.send(JSON.stringify({ type: 'historyPage', sessionId: msg.sessionId, messages: [], hasMore: false, offset: 0 }));
    });
  });
}

const FOUR = ['messages-btn', 'contacts-btn', 'social-btn', 'favorites-btn'];

/** 活动条实况：四颗入口的在场/顺序 + 同族参照（social/favorites）。 */
async function barState(page, ids) {
  return page.evaluate((ids) => {
    const order = [...document.querySelectorAll('#activity-bar > *')].map((e) => e.id || e.className);
    const spacerIdx = order.findIndex((c) => String(c).includes('activity-spacer'));
    const present = {};
    for (const id of ids) {
      const el = document.getElementById(id);
      present[id] = !!el && el.isConnected;
    }
    const activePanel = document.querySelector('#sidebar-panel .panel.active');
    const sb = document.getElementById('sidebar');
    return {
      present,
      order,
      spacerIdx,
      connected: { messages: order.indexOf('messages-btn'), contacts: order.indexOf('contacts-btn'), social: order.indexOf('social-btn') },
      collapsed: document.body.classList.contains('sidebar-collapsed'),
      activePanel: activePanel ? activePanel.id : null,
      sidebarWidth: sb ? +sb.getBoundingClientRect().width.toFixed(1) : 0,
      tier: document.documentElement.dataset.deviceTier || null,
    };
  }, ids);
}

/** 顺序契约：messages → contacts → social，且都在 spacer 之前（friendseal ④ W1）。 */
function orderContract(st) {
  return st.connected.messages !== -1 && st.connected.contacts === st.connected.messages + 1
    && st.connected.social === st.connected.contacts + 1 && st.connected.contacts < st.spacerIdx;
}

async function panelRead(page, panelId, boxSelector) {
  return page.evaluate(({ pid, sel }) => {
    const panel = document.getElementById(pid);
    const box = document.querySelector(sel);
    return {
      panelActive: !!panel && panel.classList.contains('active'),
      panelVisible: !!panel && panel.getBoundingClientRect().width > 0,
      pressed: document.getElementById(pid.replace('panel-', '').concat('-btn'))?.getAttribute('aria-pressed') || null,
      emptyText: box ? (box.innerText || '').replace(/\s+/g, ' ').trim() : null,
      rows: box ? box.querySelectorAll('.fm-conv-row').length : 0,
      loginBoxes: box ? box.querySelectorAll('.fm-login-empty').length : 0,
      errBoxes: box ? box.querySelectorAll('.fm-list-error').length : 0,
    };
  }, { pid: panelId, sel: boxSelector });
}

async function shoot(page, name) {
  if (!EVIDENCE) return;
  mkdirSync(EVIDENCE, { recursive: true });
  await page.locator('#activity-bar').screenshot({ path: join(EVIDENCE, name) }).catch(() => {});
}

const browser = await chromium.launch();
console.log(`# tree under test: ${WEB}`);
console.log(`# needles: messages.empty="${MSGS_EMPTY}" contacts.empty="${CONTACTS_EMPTY}"`);

/**
 * 全页真启动（main.js 真跑）：帧随连接立即到达，只等真实条件（零固定延时）。
 * @param {{frame?: 'on'|'off'|'never', lsPanel?: string|null, origin?: string}} opts
 */
async function bootFull({ frame = 'on', lsPanel = null, origin = 'http://localhost:1' } = {}) {
  const ctx = await browser.newContext({ viewport: { width: 1440, height: 900 } });
  const page = await ctx.newPage();
  const errors = [];
  page.on('pageerror', (e) => errors.push(e.message));
  await page.addInitScript((panel) => {
    localStorage.setItem('nebflow_token', 't');
    localStorage.setItem('neblink_token', 't');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('neblink_locale', 'zh-CN');
    if (panel) localStorage.setItem('nebflow_sidebar_active_panel', panel);
  }, lsPanel);
  await wireRoutes(page);
  await wireWs(page, { frame });
  await page.goto(`${origin}/`);
  await page.waitForFunction(async () => {
    const s = (await import('/js/state.js')).default;
    return s.ws && s.ws.readyState === 1 && s.parsedConfig !== null;
  }, undefined, { timeout: 20000 });
  // 入场门揭幕（门面在场会吃掉 elementFromPoint / 真实点击）——等门自己的真信号。
  await page.waitForFunction(() => {
    const face = document.getElementById('nf-boot-gate');
    return !document.documentElement.classList.contains('nf-boot-gate')
      && (!face || getComputedStyle(face).display === 'none');
  }, undefined, { timeout: 20000 });
  return { ctx, page, errors };
}

// ══ G1 全页真启动 · 帧随连接立即到达（零固定延时）═══════════════════════
{
  const { ctx, page, errors } = await bootFull({ frame: 'on' });
  await page.waitForFunction(() => !!document.getElementById('messages-btn') && !!document.getElementById('contacts-btn'), undefined, { timeout: 10000 });

  const st = await barState(page, FOUR);
  check('G1 四颗入口在场（messages/contacts/social/favorites）', FOUR.every((id) => st.present[id]), JSON.stringify(st.present));
  check('G1 顺序契约 messages→contacts→social 且在 spacer 之前', orderContract(st), JSON.stringify(st.order));
  await shoot(page, 'g1-frame-on-activity-bar.png');

  await page.click('#messages-btn', { timeout: 5000 });
  await page.waitForFunction(() => document.getElementById('panel-messages')?.classList.contains('active') === true, undefined, { timeout: 5000 });
  await page.waitForFunction(() => (document.querySelector('#fm-conversations')?.innerText || '').includes('暂无会话'), undefined, { timeout: 5000 }).catch(() => {});
  const msgs = await panelRead(page, 'panel-messages', '#fm-conversations');
  check('G1 点「消息」= 面板激活可见 + 按下态', msgs.panelActive && msgs.panelVisible && msgs.pressed === 'true', JSON.stringify(msgs));
  check('G1 消息空态文案 = messages.empty（服务端明确答复为空）', msgs.emptyText === MSGS_EMPTY, `"${msgs.emptyText}" vs "${MSGS_EMPTY}"`);
  check('G1 空态不冒充登录/错误态', msgs.loginBoxes === 0 && msgs.errBoxes === 0, JSON.stringify(msgs));
  await shoot(page, 'g1-messages-panel.png');

  await page.click('#contacts-btn', { timeout: 5000 });
  await page.waitForFunction(() => (document.querySelector('#fm-contacts-body')?.innerText || '').includes('暂无联系人'), undefined, { timeout: 8000 }).catch(() => {});
  const contacts = await panelRead(page, 'panel-contacts', '#fm-contacts-body');
  check('G1 点「联系人」= 面板激活可见 + 按下态', contacts.panelActive && contacts.panelVisible && contacts.pressed === 'true', JSON.stringify(contacts));
  check('G1 联系人空态文案 = contacts.empty', (contacts.emptyText || '').includes(CONTACTS_EMPTY), `"${contacts.emptyText}" vs "${CONTACTS_EMPTY}"`);
  await shoot(page, 'g1-contacts-panel.png');

  check('G1 零 pageerror', errors.length === 0, errors.join(' ; '));
  await ctx.close();
}

// ══ G4 对照：显式封存（features.friends=false）+ 上次落点 = 消息面板 ════════
// 修后的正常腿是「先按缺省挂上、判定到达即摘」；本组钉住摘除后**不留悬空落点**
// （activePanelId 不能停在已不在 DOM 的面板上，否则点「文件」不动 = 空栏）。
// 这条对 base 也是绿的（base 一启动就摘、落点从没指向过消息面板）——它是本批
// 改动的对照面，不是红位。
{
  const { ctx, page, errors } = await bootFull({ frame: 'off', lsPanel: 'messages' });
  const st = await barState(page, FOUR);
  check('G4 显式封存：消息/联系人入口缺席（无死入口）', st.present['messages-btn'] === false && st.present['contacts-btn'] === false, JSON.stringify(st.present));
  check('G4 显式封存：面板节点也摘除（不是 CSS 藏）', await page.evaluate(() => !document.getElementById('panel-messages') && !document.getElementById('panel-contacts')));
  check('G4 显式封存：落点回到仍在场的文件面板', st.activePanel === 'panel-sessions', String(st.activePanel));
  const filesActive = await page.locator('#files-btn.active').count();
  check('G4 显式封存：文件面板仍是可用落点（点得开）', filesActive === 1, String(filesActive));
  // 点「文件」两拍：第一拍收起（VSCode 语义：点当前面板的图标 = 收起），第二拍
  // 展开并落回文件面板 —— 摘除好友入口后这条通路必须仍然点得开（不留空栏）。
  await page.click('#files-btn', { timeout: 5000 }).catch(() => {});
  const collapsed = await page.evaluate(() => document.body.classList.contains('sidebar-collapsed'));
  await page.click('#files-btn', { timeout: 5000 }).catch(() => {});
  const afterClick = await barState(page, FOUR);
  check('G4 显式封存：点「文件」不落到空栏（收起→展开后文件面板在场且激活）',
    collapsed === true && afterClick.collapsed === false && afterClick.activePanel === 'panel-sessions' && afterClick.sidebarWidth > 0,
    JSON.stringify({ collapsed, afterClick }));
  await shoot(page, 'g4-friends-off-activity-bar.png');
  check('G4 零 pageerror', errors.length === 0, errors.join(' ; '));
  await ctx.close();
}

// ══ G2 顺序矩阵（真 index.html + 真 activityBar 模块；main.js 阻塞）══════════
// 修前红位 = 'frame-first'：判定先落（main.js 的 configData 处理）、挂载后跑。
async function harness(origin, mode) {
  const ctx = await browser.newContext({ viewport: { width: 1440, height: 900 } });
  const page = await ctx.newPage();
  const errors = [];
  page.on('pageerror', (e) => errors.push(e.message));
  await page.addInitScript(() => {
    localStorage.setItem('nebflow_token', 't');
    localStorage.setItem('neblink_token', 't');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('neblink_locale', 'zh-CN');
  });
  await wireRoutes(page, { blockMain: true });
  await wireWs(page, { frame: 'never' }); // 帧由本闸按顺序注入（state.parsedConfig）
  await page.goto(`${origin}/`);
  await page.waitForFunction(() => !!document.getElementById('activity-bar'), undefined, { timeout: 20000 });
  const applied = await page.evaluate(async (m) => {
    const [bar, flags, dt, stateMod] = await Promise.all([
      import('/js/activityBar.js'), import('/js/featureFlags.js'), import('/js/deviceTier.js'), import('/js/state.js'),
    ]);
    // 入场门（#nf-boot-gate）的揭幕腿在 main.js —— 本闸阻塞了 main.js，故此处
    // 手工揭幕，否则门面在场会吃掉真实点击（判据要的是点击行为，不是揭幕时序）。
    document.documentElement.classList.remove('nf-boot-gate');
    document.getElementById('nf-boot-gate')?.remove();
    dt.initDeviceTier(); // main.js 顶层同款（档位读数先行）
    const state = stateMod.default;
    // 修前腿（base 树）只有 enableFriendPanels()、忽略入参：同一份闸能在改前树跑出红。
    const decide = (on) => bar.enableFriendPanels(on);
    if (m === 'frame-first') {
      state.parsedConfig = { features: { friends: true } };  // 首帧已落地
      decide(flags.friendsEnabled());                        // 判定点（main.js 的 latch 面）
      bar.initActivityBar();                                 // 挂载腿随后才跑
    } else if (m === 'frame-later') {
      bar.initActivityBar();                                 // 挂载腿先跑
      state.parsedConfig = { features: { friends: true } };  // 帧后到
      decide(flags.friendsEnabled());
    } else {
      bar.initActivityBar();                                 // 帧不来
    }
    return { tier: document.documentElement.dataset.deviceTier || null };
  }, mode);
  return { ctx, page, errors, tier: applied.tier };
}

for (const mode of ['frame-first', 'frame-later', 'frame-never']) {
  const { ctx, page, errors, tier } = await harness('http://127.0.0.1:9101', mode);
  const st = await barState(page, FOUR);
  check(`G2[${mode}] 四颗入口在场`, FOUR.every((id) => st.present[id]), `tier=${tier} ${JSON.stringify(st.present)}`);
  check(`G2[${mode}] 顺序契约 messages→contacts→social 且在 spacer 之前`, orderContract(st), JSON.stringify(st.order));
  await page.click('#messages-btn', { timeout: 5000 }).catch(() => {});
  await page.waitForFunction(() => document.getElementById('panel-messages')?.classList.contains('active') === true, undefined, { timeout: 5000 }).catch(() => {});
  const after = await barState(page, FOUR);
  check(`G2[${mode}] 点「消息」= 面板激活 + 侧栏展开（点击行为正确）`,
    after.activePanel === 'panel-messages' && after.collapsed === false && after.sidebarWidth > 0, JSON.stringify(after));
  await shoot(page, `g2-${mode}-activity-bar.png`);
  check(`G2[${mode}] 零 pageerror`, errors.length === 0, errors.join(' ; '));
  await ctx.close();
}

// ══ G3 remote-lite × 顺序：入口在、点得开、展开落点不退化成空栏 ═════════════
for (const mode of ['frame-first', 'frame-later']) {
  const { ctx, page, errors, tier } = await harness('http://127.0.0.2:9102', mode);
  const st = await barState(page, FOUR);
  check(`G3[${mode}] 档位 = remote-lite`, tier === 'remote-lite', String(tier));
  check(`G3[${mode}] 四颗入口在场`, FOUR.every((id) => st.present[id]), JSON.stringify(st.present));
  check(`G3[${mode}] 顺序契约成立`, orderContract(st), JSON.stringify(st.order));
  // 远程轻量档「按需展开」：点消息必须展开并落在消息面板上（不是空栏）。
  await page.click('#messages-btn', { timeout: 5000 }).catch(() => {});
  await page.waitForFunction(() => document.getElementById('panel-messages')?.classList.contains('active') === true, undefined, { timeout: 5000 }).catch(() => {});
  const opened = await barState(page, FOUR);
  check(`G3[${mode}] 点「消息」= 侧栏展开 + 消息面板 active + 面板有宽度`,
    opened.collapsed === false && opened.activePanel === 'panel-messages' && opened.sidebarWidth > 0, JSON.stringify(opened));
  // 落点逻辑（activityBar.js usablePanelId / setSideBarCollapsed）：收起后再展开，必须
  // 落在本档**提供**的面板上（文件/会话面板在本档被摘）——否则就是一条空栏。
  const landing = await page.evaluate(async () => {
    const bar = await import('/js/activityBar.js');
    bar.setSideBarCollapsed(true);
    const collapsed = document.body.classList.contains('sidebar-collapsed');
    bar.setSideBarCollapsed(false);
    const active = document.querySelector('#sidebar-panel .panel.active');
    const el = active;
    const btn = el ? document.getElementById(el.id.replace('panel-', '') + '-btn') : null;
    return {
      collapsed,
      reCollapsed: document.body.classList.contains('sidebar-collapsed'),
      activePanel: el ? el.id : null,
      activeWidth: el ? +el.getBoundingClientRect().width.toFixed(1) : 0,
      entryOffered: !!btn && !btn.hidden && getComputedStyle(btn).display !== 'none',
      sidebarWidth: +document.getElementById('sidebar').getBoundingClientRect().width.toFixed(1),
    };
  });
  check(`G3[${mode}] 收起后再展开 = 落在本档提供的面板上（不退化成空栏）`,
    landing.collapsed === true && landing.reCollapsed === false && !!landing.activePanel
      && landing.entryOffered === true && landing.activeWidth > 0 && landing.sidebarWidth > 0, JSON.stringify(landing));
  await shoot(page, `g3-${mode}-remote-lite-bar.png`);
  check(`G3[${mode}] 零 pageerror`, errors.length === 0, errors.join(' ; '));
  await ctx.close();
}

await browser.close();
console.log(`\n${failures === 0 ? 'ALL PASS' : failures + ' FAILED'}`);
process.exit(failures ? 1 : 0);
