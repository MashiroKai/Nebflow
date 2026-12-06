// bot-release-hide.spec.mjs — 常驻 Bot / 临时会话「发布隐藏、显式开关打开」判据
// （bot-release-hide 批，作者 2026-12-03 13:01 console 令逐字：「让bot功能发布的时候
//  隐藏 本地我们可以使用」）。
//
// 装置 = 仓内既有零端口夹具 `scripts/lib/visual-harness.mjs`（page.route 从磁盘喂
// src/main/resources/web，`/api/*` 走桩；不起服务、不碰宿主实例、不跑 sbt）。
// 判据全部打在**真 DOM 与产品自己的装配路径**上（configData → featureFlags.botEnabled
// → initBotFabs / contacts.render / messages.renderList），不直写 DOM。
//
// 开关 = `src/main/resources/web/js/featureFlags.js` → `botEnabled()`
// （<home>/nebflow.json 的 `"features": { "bot": true }`；缺席 = 封存 = 默认）。
//
// ── 入口清单（逐条对应下面的判据；清单来源 = 仓内实读，不是设计文档）──
//   E1 桌面 `#panel-contacts` 右下 `+` 悬浮钮 `.bot-fab-wrap[data-bot-fab="contacts"]`
//      （气泡项「+ 新建常驻 Bot」→ openCreateBotModal）——botMode.js:initBotFabs
//   E2 桌面 `#panel-messages` 右下同族钮 `[data-bot-fab="messages"]`
//      （气泡项「+ 发起临时会话」→ createTempSession）——botMode.js:initBotFabs
//   E3 联系人页「Bot」入口行 `.fm-nf-entry.fm-bots-entry` + 行内「新建」钮
//      `.fm-nf-add-btn` ——contacts.js:render → buildBotsEntry
//   E4 联系人页 bot 行体 `.fm-bot-list[data-bot-section]` / `.fm-bot-row[data-bot-id]`
//      （行「资料卡」钮 + 右键菜单同在行体上）——contacts.js:buildBotRows
//   E5 消息页 bot / 临时会话行 `.bot-conv-row`（`Bot` / `临时会话` 徽标）——
//      messages.js:getBotAndTempSessions → botSessionRow
//   E6 会话头「返回主会话」钮 `#bot-return-main-btn`、bot 头像 `#bot-header-avatar`、
//      会话类型标 `#main[data-session-kind]`（手机返回钮 / 任务钮让位判据同源）——
//      botMode.js:syncMainSessionChrome（+ mobile/chatChrome.js 读该标）
//   E7 手机层 FAB 收编 `.mobile-page[data-page=contacts|messages] .bot-fab-wrap`——
//      mobile/socialFaces.js:adoptBotFab（收编的就是 E1/E2 那两个节点，无第二份 DOM）
//   E8 搜索 / 命令面板：**零 bot 条目**（commandPalette.js 无 bot 注册项，panelSearch
//      只搜面板 DOM ⇒ E3/E4/E5 不入 DOM 即不可搜）；深链：本仓无 hash 路由，bot/临时
//      会话就是普通会话 id ⇒ 无独立深链面。故 E8 无需闸，仅在此登记盘查结论。
//
// ── 负控（必须让 S 组变红，否则判据对该缺陷不敏感）──
//   N1 把 `botEnabled()` 改成 `return true;`（撤掉开关判断）⇒ S1–S5 必须红。
//   N2 撤掉 contacts.js 的 `if (botEnabled())` 包（直挂 buildBotsEntry）⇒ S1 必须红。
//   跑法（改完即还原）：
//     node tests/bot-release-hide.spec.mjs            # 绿
//     # 手改 featureFlags.js:botEnabled → return true
//     node tests/bot-release-hide.spec.mjs            # 必红（S1 起）
//
// 用法：node tests/bot-release-hide.spec.mjs

import { loadPlaywright, launchBrowser, createSession, settle } from '../scripts/lib/visual-harness.mjs';
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
let checks = 0;
function ok(name, cond, detail) {
  if (!cond) {
    console.error(`FAIL ${name} :: ${detail}`);
    throw new Error(name);
  }
  checks++;
  console.log(`PASS ${name}${detail ? ' :: ' + detail : ''}`);
}

/** 显式关闭配置：`"features": { "bot": false }`（保留手动关闭能力）。 */
const SEALED_CONFIG = { llm: { providers: {} }, features: { friends: true, bot: false } };
/** 默认开放配置：`features.bot` 键**缺席**（新 beta 默认开放姿态）。 */
const OPEN_CONFIG = { llm: { providers: {} }, features: { friends: true } };

const BOT_PATTERN = ['0111110', '1000001', '1010101', '1000001', '1011101', '1000001', '0111110'];
const BOT = {
  id: 'b1',
  name: '邮件小助手',
  avatar: { color: '#8b5cf6', pattern: BOT_PATTERN },
  intro: '只回答日程相关问题',
  plugins: [],
  modelRef: null,
  sessionId: 'bot-sess-b1',
  createdAt: 1764600000000,
  updatedAt: 1764600000000,
};
const FRIEND1 = { userId: 'u-1', neblinkId: 'f1', name: 'Alice', avatarUrl: '', remark: null, since: '2026-12-01T00:00:00Z' };
/** 会话列表：主会话 + 一条 bot 会话 + 一条临时会话（两条都带 lastPreview，
 *  否则 getBotAndTempSessions 的既有判据本就不收它们 —— 避免判据互串）。 */
const SESSIONS = [
  { id: 'main-1', name: 'Nebula', agentName: 'Nebula' },
  { id: 'bot-sess-b1', name: '邮件小助手', sessionKind: 'bot', lastPreview: '好的，明天 9 点', lastMessageAt: 1764600000000 },
  { id: 'temp-1', name: '临时会话', sessionKind: 'temp', lastPreview: '一问一答', lastMessageAt: 1764590000000 },
];

const API_STUBS = {
  '/api/neblink/status': {
    body: { loggedIn: true, relay: { available: true }, device: { id: 'self-1', name: '本机', platform: 'windows' }, peers: [] },
  },
  '/api/conversations': {
    body: [{ conversationId: 'c1', friend: FRIEND1, lastMessage: { id: 9, senderId: 'u-1', kind: 'text', body: 'hi', createdAt: '2026-12-02T00:00:00Z' }, unreadCount: 0 }],
  },
  '/api/friends': { body: { friends: [FRIEND1], incoming: [], outgoing: [] } },
  '/api/groups': { body: [] },
  '/api/groups/invites': { body: { incoming: [] } },
  '/api/plugins': { body: { plugins: [], rejected: [] } },
  '/api/models': { body: { models: [] } },
  // bot 数据面：E3/E4 的行体来源（封存态**不该**被请求，见 S4）。
  '/api/bots': { body: { bots: [BOT] } },
};

/** 面板/会话头一次读数（封存与打开两态同一把尺子）。 */
function readSurface(page) {
  return page.evaluate(() => {
    const q = (s) => document.querySelectorAll(s).length;
    const main = document.getElementById('main');
    const ret = document.getElementById('bot-return-main-btn');
    const av = document.getElementById('bot-header-avatar');
    return {
      fabs: q('.bot-fab-wrap'),
      contactsFab: q('.bot-fab-wrap[data-bot-fab="contacts"]'),
      messagesFab: q('.bot-fab-wrap[data-bot-fab="messages"]'),
      botsEntry: q('.fm-bots-entry'),
      botsAddBtn: q('.fm-bots-entry .fm-nf-add-btn'),
      botsList: q('.fm-bot-list'),
      botRows: q('.fm-bot-row'),
      botConvRows: q('.bot-conv-row'),
      botConvBadges: [...document.querySelectorAll('.bot-conv-row .bot-conv-badge')].map((e) => e.textContent),
      returnBtnHidden: ret ? ret.hidden : null,
      headerAvatarHidden: av ? av.hidden : null,
      sessionKind: main?.dataset.sessionKind ?? null,
      // 不误伤读数：联系人页好友行 / 消息页普通会话行照常存在
      friendRows: q('#fm-contacts-body .fm-row.fm-friend-row:not(.fm-bot-row)'),
      convRows: q('#fm-conversations .fm-conv-row:not(.bot-conv-row)'),
      contactsBody: q('#fm-contacts-body'),
      conversationsBody: q('#fm-conversations'),
    };
  });
}

async function openPanel(page, panel) {
  const btn = panel === 'contacts' ? '#contacts-btn' : '#messages-btn';
  const sel = panel === 'contacts' ? '#panel-contacts' : '#panel-messages';
  const body = panel === 'contacts' ? '#fm-contacts-body' : '#fm-conversations';
  await page.click(btn);
  await page.waitForFunction((s) => !!document.querySelector(s + '.active'), sel, { timeout: 15000 });
  await page.waitForFunction((s) => !!document.querySelector(s), body, { timeout: 15000 });
  await settle(page, 400);
}

/** 会话列表帧重放（产品路径：WS sessionList → 侧栏 + 消息页 renderList）。 */
async function pushSessions(session) {
  await session.frame({
    type: 'sessionList', sessionId: 'main-1', activeId: 'main-1', folders: [], sessions: SESSIONS,
  });
  await settle(session.page, 400);
}

const loaded = loadPlaywright();
const { browser } = await launchBrowser(loaded.mod.playwright || loaded.mod);
const LIVE_SHOTS = process.env.BOT_HIDE_SHOTS ? resolve(process.env.BOT_HIDE_SHOTS) : null;
if (LIVE_SHOTS) mkdirSync(LIVE_SHOTS, { recursive: true });
let failures = 0;

try {
  // ══════════════════════════════════════════════════════════════════════
  // A 组 = 封存态（默认配置，`features.bot` 缺席）：入口全部不存在
  // ══════════════════════════════════════════════════════════════════════
  const sealed = await createSession(browser, { width: 1280, height: 900, colorScheme: 'light', locale: 'zh-CN', apiStubs: API_STUBS });
  const botRequests = [];
  sealed.page.on('request', (r) => {
    if (/\/api\/bots(\?|$|\/)/.test(new URL(r.url()).pathname)) botRequests.push(r.url());
  });
  await sealed.boot({ sessionId: 'main-1', sessions: SESSIONS, config: SEALED_CONFIG, messages: [] });
  await pushSessions(sealed);

  await openPanel(sealed.page, 'contacts');
  const sealedContacts = await readSurface(sealed.page);
  if (LIVE_SHOTS) await sealed.page.screenshot({ path: `${LIVE_SHOTS}/bot-default-hidden-desktop-contacts.png`, fullPage: false, animations: 'disabled' });
  ok('S1 封存态联系人页：bot 入口行 / 行体 / 新建钮零命中',
    sealedContacts.botsEntry === 0 && sealedContacts.botsList === 0
      && sealedContacts.botRows === 0 && sealedContacts.botsAddBtn === 0,
    JSON.stringify({ entry: sealedContacts.botsEntry, list: sealedContacts.botsList, rows: sealedContacts.botRows, add: sealedContacts.botsAddBtn }));
  ok('S1 封存态联系人页零 FAB（E1 不挂）', sealedContacts.contactsFab === 0, `fabs=${sealedContacts.fabs}`);
  ok('S1 不误伤：联系人页自身与好友行照常',
    sealedContacts.contactsBody === 1 && sealedContacts.friendRows >= 1,
    JSON.stringify({ body: sealedContacts.contactsBody, friends: sealedContacts.friendRows }));

  await openPanel(sealed.page, 'messages');
  const sealedMsgs = await readSurface(sealed.page);
  if (LIVE_SHOTS) await sealed.page.screenshot({ path: `${LIVE_SHOTS}/bot-default-hidden-desktop-messages.png`, fullPage: false, animations: 'disabled' });
  ok('S2 封存态消息页：bot/临时会话行零命中（会话数据仍在 store 里）',
    sealedMsgs.botConvRows === 0 && sealedMsgs.messagesFab === 0,
    JSON.stringify({ botRows: sealedMsgs.botConvRows, badges: sealedMsgs.botConvBadges, fab: sealedMsgs.messagesFab }));
  ok('S2 不误伤：消息页普通会话行照常渲染',
    sealedMsgs.conversationsBody === 1 && sealedMsgs.convRows >= 1, `convRows=${sealedMsgs.convRows}`);

  ok('S3 封存态会话头：返回主会话钮 / bot 头像保持 hidden、无会话类型标',
    sealedMsgs.returnBtnHidden === true && sealedMsgs.headerAvatarHidden === true
      && sealedMsgs.sessionKind === null,
    JSON.stringify({ ret: sealedMsgs.returnBtnHidden, av: sealedMsgs.headerAvatarHidden, kind: sealedMsgs.sessionKind }));

  ok('S4 封存态零 /api/bots 请求（隐藏 ≠ 白拉一次数据）',
    botRequests.length === 0, `requests=${JSON.stringify(botRequests)}`);

  // S5 恢复点在位：模块导出与组件一行未删（封存 ≠ 删除），且**开关本身就是唯一门**
  //    —— 先断言缺席配置时 initBotFabs 入口零挂载；打开态另由 B 组全流程验证。
  const restore = await sealed.page.evaluate(async () => {
    const bot = await import('/js/botMode.js');
    const flags = await import('/js/featureFlags.js');
    const exportsOk = ['initBotFabs', 'openCreateBotModal', 'createTempSession', 'openBotSession', 'syncMainSessionChrome']
      .every((k) => typeof bot[k] === 'function');
    const before = document.querySelectorAll('.bot-fab-wrap').length;
    const flag = flags.botEnabled();
    bot.initBotFabs();
    // 幂等：连调两次不得出第二套钮（封存态仍为零）
    bot.initBotFabs();
    return { exportsOk, before, flag, after: document.querySelectorAll('.bot-fab-wrap').length };
  });
  ok('S5 恢复点：botMode 导出面完整；封存态重复 init 仍零入口',
    restore.exportsOk && restore.flag === false && restore.before === 0 && restore.after === 0,
    JSON.stringify(restore));

  if (LIVE_SHOTS) {
    await sealed.page.setViewportSize({ width: 390, height: 844 });
    await sealed.page.evaluate(async () => (await import('/js/mobile/navController.js')).navigateTo('contacts'));
    await settle(sealed.page, 450);
    await sealed.page.screenshot({ path: `${LIVE_SHOTS}/bot-default-hidden-mobile-contacts.png`, fullPage: false, animations: 'disabled' });
  }
  ok('S6 页面无 JS 异常', sealed.errors.length === 0, sealed.errors.join('; '));
  await sealed.close();

  // ══════════════════════════════════════════════════════════════════════
  // B 组 = 打开态（"features": { "bot": true }）：入口存在且功能可用
  // ══════════════════════════════════════════════════════════════════════
  const open = await createSession(browser, { width: 1280, height: 900, colorScheme: 'light', locale: 'zh-CN', apiStubs: API_STUBS });
  const openBotRequests = [];
  const tempSessionPosts = [];
  open.page.on('request', (r) => {
    if (/\/api\/bots(\?|$|\/)/.test(new URL(r.url()).pathname)) openBotRequests.push(r.url());
  });
  await open.page.route('**/api/sessions', async (route) => {
    const req = route.request();
    if (req.method() === 'POST') {
      const body = JSON.parse(req.postData() || '{}');
      tempSessionPosts.push(body);
      const meta = { id: 'temp-new-1', name: body.name || '新对话', sessionKind: body.sessionKind || null, createdAt: Date.now(), updatedAt: Date.now() };
      return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(meta) });
    }
    return route.fulfill({ status: 200, contentType: 'application/json', body: '{"sessions":[]}' });
  });
  await open.boot({ sessionId: 'main-1', sessions: SESSIONS, config: OPEN_CONFIG, messages: [] });
  await pushSessions(open);
  await open.page.evaluate(async () => {
    const bot = await import('/js/botMode.js');
    bot.setCachedBots([{ id: 'b1', name: '邮件小助手', sessionId: 'bot-sess-b1', avatar: { pattern: ['0111110','1000001','1010101','1000001','1011101','1000001','0111110'] } }]);
    bot.syncMainSessionChrome();
  });
  ok('O0 打开态：开关读数为 true',
    await open.page.evaluate(async () => {
      const m = await import('/js/featureFlags.js');
      return m.botEnabled() === true;
    }));

  await openPanel(open.page, 'contacts');
  await open.page.waitForFunction(() => document.querySelectorAll('.fm-bot-row').length >= 1, null, { timeout: 15000 });
  if (LIVE_SHOTS) await open.page.screenshot({ path: `${LIVE_SHOTS}/bot-enabled-desktop-contacts.png`, fullPage: false, animations: 'disabled' });
  const openContacts = await readSurface(open.page);
  ok('O1 打开态联系人页：入口行 + 新建钮 + bot 行体都在（E1/E3/E4）',
    openContacts.botsEntry === 1 && openContacts.botsAddBtn === 1
      && openContacts.botsList === 1 && openContacts.botRows === 1 && openContacts.contactsFab === 1,
    JSON.stringify(openContacts));
  ok('O1 bot 数据面被真实取回（/api/bots ≥ 1）', openBotRequests.length >= 1, `n=${openBotRequests.length}`);
  const rowName = await open.page.locator('.fm-bot-row .fm-row-name').first().textContent();
  ok('O1 bot 行渲染的是真数据（名字）', (rowName || '').includes('邮件小助手'), `name=${rowName}`);

  // E1 功能可用：FAB → 气泡项 → 建 Bot 弹窗（产品自己的装配路径）
  await open.page.click('.bot-fab-wrap[data-bot-fab="contacts"] .bot-fab-btn');
  await open.page.waitForFunction(() => {
    const m = document.querySelector('.bot-fab-wrap[data-bot-fab="contacts"] .bot-fab-menu');
    return !!m && !m.hidden;
  }, null, { timeout: 5000 });
  await open.page.click('.bot-fab-wrap[data-bot-fab="contacts"] .bot-fab-menu-item');
  await open.page.waitForFunction(() => !!document.querySelector('.bot-modal-backdrop .bot-modal'), null, { timeout: 8000 });
  const modalTitle = await open.page.locator('.bot-modal-backdrop .bot-modal-title').first().textContent();
  ok('O2 打开态：FAB 气泡项可用 → 建 Bot 弹窗打开', (modalTitle || '').includes('新建常驻 Bot'), `title=${modalTitle}`);
  await open.page.evaluate(() => document.querySelector('.bot-modal-backdrop')?.remove());

  await openPanel(open.page, 'messages');
  const openMsgs = await readSurface(open.page);
  if (LIVE_SHOTS) await open.page.screenshot({ path: `${LIVE_SHOTS}/bot-enabled-desktop-messages.png`, fullPage: false, animations: 'disabled' });
  ok('O3 打开态消息页：bot + 临时会话行都在（E2/E5）',
    openMsgs.botConvRows === 2 && openMsgs.messagesFab === 1
      && openMsgs.botConvBadges.includes('Bot') && openMsgs.botConvBadges.includes('临时会话'),
    JSON.stringify({ rows: openMsgs.botConvRows, badges: openMsgs.botConvBadges, fab: openMsgs.messagesFab }));

  // E2 功能可用：临时会话 FAB → 真发 POST /api/sessions（sessionKind=temp）
  await open.page.click('.bot-fab-wrap[data-bot-fab="messages"] .bot-fab-btn');
  await open.page.waitForFunction(() => {
    const m = document.querySelector('.bot-fab-wrap[data-bot-fab="messages"] .bot-fab-menu');
    return !!m && !m.hidden;
  }, null, { timeout: 5000 });
  await open.page.click('.bot-fab-wrap[data-bot-fab="messages"] .bot-fab-menu-item');
  for (let i = 0; i < 60 && tempSessionPosts.length === 0; i++) await sleep(100);
  ok('O4 打开态：临时会话 FAB 发出 POST /api/sessions（sessionKind=temp）',
    tempSessionPosts.length === 1 && tempSessionPosts[0].sessionKind === 'temp',
    JSON.stringify(tempSessionPosts));

  // E6 功能可用：点 bot 行进 bot 会话 → 会话类型标 + 返回主会话钮回来
  await openPanel(open.page, 'contacts');
  await open.page.click('.fm-bot-row[data-bot-id="b1"]');
  await open.page.waitForFunction(() => document.getElementById('main')?.dataset.sessionKind === 'bot', null, { timeout: 8000 });
  const inBot = await readSurface(open.page);
  if (LIVE_SHOTS) await open.page.screenshot({ path: `${LIVE_SHOTS}/bot-enabled-desktop-bot-session.png`, fullPage: false, animations: 'disabled' });
  ok('O5 打开态进 bot 会话：会话类型标 + 返回主会话钮可见（E6 原样可用）',
    inBot.sessionKind === 'bot' && inBot.returnBtnHidden === false && inBot.headerAvatarHidden === false,
    JSON.stringify({ kind: inBot.sessionKind, ret: inBot.returnBtnHidden, av: inBot.headerAvatarHidden }));
  await open.page.click('#bot-return-main-btn');
  await open.page.waitForFunction(() => !document.getElementById('main')?.dataset.sessionKind, null, { timeout: 8000 });
  ok('O5 返回主会话钮有效（回到普通会话形态）', true);

  if (LIVE_SHOTS) {
    await open.page.setViewportSize({ width: 390, height: 844 });
    await open.page.evaluate(async () => (await import('/js/mobile/navController.js')).navigateTo('contacts'));
    await settle(open.page, 450);
    await open.page.screenshot({ path: `${LIVE_SHOTS}/bot-enabled-mobile-contacts.png`, fullPage: false, animations: 'disabled' });
  }
  ok('O6 页面无 JS 异常', open.errors.length === 0, open.errors.join('; '));
  await open.close();

  // ══════════════════════════════════════════════════════════════════════
  // C 组 = 未登录 NebLink（loggedIn=false）但 features.bot=true：本地 Bot 照常可用
  // ══════════════════════════════════════════════════════════════════════
  const loggedOutStubs = {
    ...API_STUBS,
    '/api/neblink/status': {
      body: { loggedIn: false, relay: { available: false }, device: null, peers: [] },
    },
  };
  const loggedOutOpen = await createSession(browser, { width: 1280, height: 900, colorScheme: 'light', locale: 'zh-CN', apiStubs: loggedOutStubs });
  await loggedOutOpen.boot({ sessionId: 'main-1', sessions: SESSIONS, config: OPEN_CONFIG, messages: [] });
  await pushSessions(loggedOutOpen);
  await openPanel(loggedOutOpen.page, 'contacts');
  await loggedOutOpen.page.waitForFunction(() => document.querySelectorAll('.fm-bot-row').length >= 1, null, { timeout: 8000 });
  const loggedOutSurface = await readSurface(loggedOutOpen.page);
  const hasLoginHint = await loggedOutOpen.page.evaluate(() => !!document.querySelector('#fm-contacts-body .fm-login-empty'));
  ok('C1 未登录 NebLink 但 features.bot=true：本地 Bot 栏与行体照常渲染',
    loggedOutSurface.botsEntry === 1 && loggedOutSurface.botsAddBtn === 1 && loggedOutSurface.botRows >= 1 && hasLoginHint,
    JSON.stringify({ entry: loggedOutSurface.botsEntry, add: loggedOutSurface.botsAddBtn, rows: loggedOutSurface.botRows, hasLoginHint }));
  ok('C2 未登录 NebLink 页面无 JS 异常', loggedOutOpen.errors.length === 0, loggedOutOpen.errors.join('; '));
  await loggedOutOpen.close();
} catch (e) {
  failures++;
  console.error(`bot-release-hide: FAIL — ${e.message}`);
} finally {
  await browser.close();
}

if (failures) {
  process.exitCode = 1;
} else {
  console.log(`bot-release-hide: ${checks} assertions passed (sealed entries absent, open entries present + usable)`);
}
