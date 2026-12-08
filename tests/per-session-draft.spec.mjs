// per-session-draft.spec.mjs — 回归测试：每个会话输入框草稿独立隔离持久化 + 消息列表 [草稿] 标签（桌面 1440×900 & 手机 390×844）
//
// 用法：
//   node tests/per-session-draft.spec.mjs
//   DRAFT_SHOTS_DIR=D:\stand\stand\.stand\tmp\feat-per-session-draft-20261208\evidence node tests/per-session-draft.spec.mjs

import { loadPlaywright, launchBrowser, createSession, settle } from '../scripts/lib/visual-harness.mjs';
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';

let checks = 0;
function ok(name, cond, detail) {
  if (!cond) {
    console.error(`FAIL ${name} :: ${detail}`);
    throw new Error(name);
  }
  checks++;
  console.log(`PASS ${name}${detail ? ' :: ' + detail : ''}`);
}

const OPEN_CONFIG = { llm: { providers: {} }, features: { friends: true, bot: true } };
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

const SESSIONS = [
  { id: 'main-1', name: 'Nebula', agentName: 'Nebula' },
  {
    id: 'temp-1',
    name: '打招呼',
    sessionKind: 'temp',
    lastPreview: '临时会话原摘要',
    lastMessageAt: 1764610000000,
  },
  {
    id: 'bot-sess-b1',
    name: '邮件小助手',
    sessionKind: 'bot',
    lastPreview: 'Bot原摘要内容',
    lastMessageAt: 1764600000000,
  },
];

const API_STUBS = {
  '/api/neblink/status': {
    body: { loggedIn: true, relay: { available: true }, device: { id: 'self-1', name: '本机', platform: 'windows' }, peers: [] },
  },
  '/api/conversations': {
    body: [
      {
        conversationId: 'c1',
        friend: FRIEND1,
        lastMessage: { id: 9, senderId: 'u-1', kind: 'text', body: '好友原消息摘要', createdAt: '2026-12-06T06:30:00Z' },
        unreadCount: 0,
      },
    ],
  },
  '/api/conversations/c1/messages': {
    body: [
      { id: 9, senderId: 'u-1', kind: 'text', body: '好友原消息摘要', createdAt: '2026-12-06T06:30:00Z' },
    ],
  },
  '/api/conversations/c1/read': { body: { ok: true } },
  '/api/friends': { body: { friends: [FRIEND1], incoming: [], outgoing: [] } },
  '/api/groups': { body: [] },
  '/api/groups/invites': { body: { incoming: [] } },
  '/api/plugins': { body: { plugins: [], rejected: [] } },
  '/api/models': { body: { models: [] } },
  '/api/bots': { body: { bots: [BOT] } },
};

async function readConvRowSummary(page, selector) {
  return page.evaluate((sel) => {
    const row = document.querySelector(sel);
    if (!row) return null;
    const sum = row.querySelector('.fm-conv-summary');
    const tag = sum?.querySelector('.conv-draft-tag');
    return {
      text: sum?.textContent || '',
      hasTag: !!tag,
      tagText: tag?.textContent || '',
      tagColor: tag ? getComputedStyle(tag).color : '',
      sumColor: sum ? getComputedStyle(sum).color : '',
    };
  }, selector);
}

const loaded = loadPlaywright();
const { browser } = await launchBrowser(loaded.mod.playwright || loaded.mod);
const SHOTS_DIR = process.env.DRAFT_SHOTS_DIR ? resolve(process.env.DRAFT_SHOTS_DIR) : null;
if (SHOTS_DIR) mkdirSync(SHOTS_DIR, { recursive: true });

try {
  // ── 1. Desktop 1440×900 ──────────────────────────────────────────────────
  const desktop = await createSession(browser, { width: 1440, height: 900, colorScheme: 'light', locale: 'zh-CN', apiStubs: API_STUBS });
  await desktop.boot({ sessionId: 'main-1', sessions: SESSIONS, config: OPEN_CONFIG, messages: [] });
  await desktop.frame({ type: 'sessionList', sessionId: 'main-1', activeId: 'main-1', folders: [], sessions: SESSIONS });
  await settle(desktop.page, 300);
  if (!(await desktop.page.$('#panel-messages.active'))) {
    await desktop.page.click('#messages-btn');
  }
  await desktop.page.waitForFunction(() => document.querySelectorAll('#fm-conversations .fm-conv-row').length >= 3, null, { timeout: 15000 });
  await settle(desktop.page, 250);

  // Open Bot A and type multiline draft
  await desktop.page.click('.bot-conv-row[data-session-id="bot-sess-b1"]');
  await settle(desktop.page, 200);
  ok('Desktop: Bot A input starts empty', (await desktop.page.inputValue('#input')) === '', 'val=' + (await desktop.page.inputValue('#input')));
  await desktop.page.fill('#input', '第一行草稿\n第二行内容');
  await settle(desktop.page, 150);

  // Switch to Temp B -> input must be empty (no leak!)
  await desktop.page.click('.bot-conv-row[data-session-id="temp-1"]');
  await settle(desktop.page, 200);
  ok('Desktop: Temp B input is empty after switching from Bot A', (await desktop.page.inputValue('#input')) === '', 'val=' + (await desktop.page.inputValue('#input')));
  await desktop.page.fill('#input', '临时会话草稿');
  await settle(desktop.page, 150);

  // Switch to Friend C -> composer input must be empty, type draft
  await desktop.page.click('.fm-conv-row[data-conversation-id="c1"]');
  await desktop.page.waitForSelector('.fm-modal-main .fm-input-bar textarea', { timeout: 10000 });
  await settle(desktop.page, 200);
  ok('Desktop: Friend C input is empty', (await desktop.page.inputValue('.fm-modal-main .fm-input-bar textarea')) === '', '');
  await desktop.page.fill('.fm-modal-main .fm-input-bar textarea', '好友草稿测试');
  await settle(desktop.page, 150);

  // Verify [草稿] badge on all 3 rows
  const dBot = await readConvRowSummary(desktop.page, '.bot-conv-row[data-session-id="bot-sess-b1"]');
  const dTemp = await readConvRowSummary(desktop.page, '.bot-conv-row[data-session-id="temp-1"]');
  const dFriend = await readConvRowSummary(desktop.page, '.fm-conv-row[data-conversation-id="c1"]');
  ok('Desktop: Bot A row shows [草稿] + flattened draft', dBot?.hasTag && dBot.tagText === '[草稿]' && dBot.text.includes('第一行草稿 第二行内容'), JSON.stringify(dBot));
  ok('Desktop: Bot A [草稿] tag uses danger color distinct from preview', dBot.tagColor !== dBot.sumColor, `${dBot.tagColor} vs ${dBot.sumColor}`);
  ok('Desktop: Temp B row shows [草稿] + draft', dTemp?.hasTag && dTemp.text.includes('临时会话草稿'), JSON.stringify(dTemp));
  ok('Desktop: Friend C row shows [草稿] + draft', dFriend?.hasTag && dFriend.text.includes('好友草稿测试'), JSON.stringify(dFriend));

  // Switch back to Bot A -> restores multiline draft
  await desktop.page.click('.bot-conv-row[data-session-id="bot-sess-b1"]');
  await settle(desktop.page, 200);
  ok('Desktop: Bot A restores multiline draft', (await desktop.page.inputValue('#input')) === '第一行草稿\n第二行内容', JSON.stringify(await desktop.page.inputValue('#input')));

  // Reload page -> drafts persist in localStorage
  await desktop.page.reload({ waitUntil: 'domcontentloaded' });
  await desktop.boot({ sessionId: 'bot-sess-b1', sessions: SESSIONS, config: OPEN_CONFIG, messages: [] });
  await desktop.frame({ type: 'sessionList', sessionId: 'bot-sess-b1', activeId: 'bot-sess-b1', folders: [], sessions: SESSIONS });
  await settle(desktop.page, 300);
  ok('Desktop: Bot A draft survives page reload', (await desktop.page.inputValue('#input')) === '第一行草稿\n第二行内容', JSON.stringify(await desktop.page.inputValue('#input')));

  if (!(await desktop.page.$('#panel-messages.active'))) {
    await desktop.page.click('#messages-btn');
  }
  await desktop.page.waitForFunction(() => document.querySelectorAll('#fm-conversations .fm-conv-row').length >= 3, null, { timeout: 15000 });
  await settle(desktop.page, 250);
  const dBotAfter = await readConvRowSummary(desktop.page, '.bot-conv-row[data-session-id="bot-sess-b1"]');
  const dFriendAfter = await readConvRowSummary(desktop.page, '.fm-conv-row[data-conversation-id="c1"]');
  ok('Desktop: [草稿] persists in list after reload (Bot A)', dBotAfter?.hasTag && dBotAfter.text.includes('第一行草稿 第二行内容'), JSON.stringify(dBotAfter));
  ok('Desktop: [草稿] persists in list after reload (Friend C)', dFriendAfter?.hasTag && dFriendAfter.text.includes('好友草稿测试'), JSON.stringify(dFriendAfter));

  // Clear Bot A draft -> [草稿] disappears and original summary returns
  await desktop.page.fill('#input', '   ');
  await settle(desktop.page, 150);
  const dBotCleared = await readConvRowSummary(desktop.page, '.bot-conv-row[data-session-id="bot-sess-b1"]');
  ok('Desktop: clearing Bot A draft restores original preview', !dBotCleared?.hasTag && dBotCleared.text.includes('Bot原摘要内容'), JSON.stringify(dBotCleared));

  // Re-enter Friend C -> restores draft, then close and verify
  await desktop.page.click('.fm-conv-row[data-conversation-id="c1"]');
  await desktop.page.waitForSelector('.fm-modal-main .fm-input-bar textarea', { timeout: 10000 });
  await settle(desktop.page, 200);
  ok('Desktop: Friend C draft restored after reload', (await desktop.page.inputValue('.fm-modal-main .fm-input-bar textarea')) === '好友草稿测试', '');

  ok('Desktop zero JS errors', desktop.errors.length === 0, desktop.errors.join('; '));
  await desktop.close();

  // ── 2. Mobile 390×844 (Light + Screenshot) ───────────────────────────────
  const mobile = await createSession(browser, { width: 390, height: 844, deviceScaleFactor: 1, colorScheme: 'light', locale: 'zh-CN', apiStubs: API_STUBS });
  await mobile.boot({ sessionId: 'main-1', sessions: SESSIONS, config: OPEN_CONFIG, messages: [] });
  await mobile.frame({ type: 'sessionList', sessionId: 'main-1', activeId: 'main-1', folders: [], sessions: SESSIONS });
  await settle(mobile.page, 300);

  await mobile.page.evaluate(async () => { const nav = await import('/js/mobile/navController.js'); nav.popToRoot(); nav.navigateTo('messages'); });
  await mobile.page.waitForFunction(() => document.querySelectorAll('#fm-conversations .fm-conv-row').length >= 3, null, { timeout: 15000 });
  await settle(mobile.page, 250);

  // Open Bot A on mobile, type draft
  await mobile.page.click('.bot-conv-row[data-session-id="bot-sess-b1"]');
  await settle(mobile.page, 250);
  await mobile.page.fill('#input', '帮我把明天的周报发给项目组\n记得附上进度截图');
  await settle(mobile.page, 150);

  // Back to messages list, open Friend C -> must be empty, type draft
  await mobile.page.evaluate(async () => {
    const nav = await import('/js/mobile/navController.js');
    nav.popToRoot();
    nav.navigateTo('messages');
  });
  await settle(mobile.page, 250);
  await mobile.page.click('.fm-conv-row[data-conversation-id="c1"]');
  await mobile.page.waitForSelector('.fm-input-bar textarea', { timeout: 10000 });
  await settle(mobile.page, 250);
  ok('Mobile: Friend C input is empty', (await mobile.page.inputValue('.fm-input-bar textarea')) === '', '');
  await mobile.page.fill('.fm-input-bar textarea', '晚上七点老地方见，别忘了带文件');
  await settle(mobile.page, 150);

  // Back to messages list
  await mobile.page.evaluate(async () => { const nav = await import('/js/mobile/navController.js'); nav.popToRoot(); nav.navigateTo('messages'); });
  await settle(mobile.page, 350);

  const mBot = await readConvRowSummary(mobile.page, '.bot-conv-row[data-session-id="bot-sess-b1"]');
  const mFriend = await readConvRowSummary(mobile.page, '.fm-conv-row[data-conversation-id="c1"]');
  ok('Mobile: Bot A shows [草稿] + single-line draft', mBot?.hasTag && mBot.tagText === '[草稿]' && mBot.text.includes('帮我把明天的周报发给项目组 记得附上进度截图'), JSON.stringify(mBot));
  ok('Mobile: Friend C shows [草稿] + draft', mFriend?.hasTag && mFriend.tagText === '[草稿]' && mFriend.text.includes('晚上七点老地方见'), JSON.stringify(mFriend));

  if (SHOTS_DIR) {
    await mobile.page.screenshot({ path: `${SHOTS_DIR}/mobile-light-draft-list.png`, fullPage: false, animations: 'disabled' });
  }

  // Re-enter Friend C on mobile -> restores draft
  await mobile.page.click('.fm-conv-row[data-conversation-id="c1"]');
  await mobile.page.waitForSelector('.fm-input-bar textarea', { timeout: 10000 });
  await settle(mobile.page, 250);
  ok('Mobile: Friend C restores draft on re-enter', (await mobile.page.inputValue('.fm-input-bar textarea')) === '晚上七点老地方见，别忘了带文件', '');

  // Clear Friend C draft on mobile -> [草稿] disappears
  await mobile.page.fill('.fm-input-bar textarea', '');
  await settle(mobile.page, 150);
  await mobile.page.evaluate(async () => { const nav = await import('/js/mobile/navController.js'); nav.popToRoot(); nav.navigateTo('messages'); });
  await settle(mobile.page, 250);
  const mFriendCleared = await readConvRowSummary(mobile.page, '.fm-conv-row[data-conversation-id="c1"]');
  ok('Mobile: clearing Friend C draft removes [草稿]', !mFriendCleared?.hasTag && mFriendCleared.text.includes('好友原消息摘要'), JSON.stringify(mFriendCleared));

  ok('Mobile light zero JS errors', mobile.errors.length === 0, mobile.errors.join('; '));
  await mobile.close();

  // ── 3. Mobile 390×844 (Dark Screenshot) ──────────────────────────────────
  const mobileDark = await createSession(browser, { width: 390, height: 844, deviceScaleFactor: 1, colorScheme: 'dark', locale: 'zh-CN', apiStubs: API_STUBS });
  await mobileDark.boot({ sessionId: 'main-1', sessions: SESSIONS, config: OPEN_CONFIG, messages: [] });
  await mobileDark.frame({ type: 'sessionList', sessionId: 'main-1', activeId: 'main-1', folders: [], sessions: SESSIONS });
  await settle(mobileDark.page, 300);

  await mobileDark.page.evaluate(async () => { const nav = await import('/js/mobile/navController.js'); nav.popToRoot(); nav.navigateTo('messages'); });
  await mobileDark.page.waitForFunction(() => document.querySelectorAll('#fm-conversations .fm-conv-row').length >= 3, null, { timeout: 15000 });
  await settle(mobileDark.page, 250);

  await mobileDark.page.click('.bot-conv-row[data-session-id="bot-sess-b1"]');
  await settle(mobileDark.page, 250);
  await mobileDark.page.fill('#input', '帮我把明天的周报发给项目组');
  await settle(mobileDark.page, 150);

  await mobileDark.page.evaluate(async () => { const nav = await import('/js/mobile/navController.js'); nav.popToRoot(); nav.navigateTo('messages'); });
  await settle(mobileDark.page, 250);
  await mobileDark.page.click('.fm-conv-row[data-conversation-id="c1"]');
  await mobileDark.page.waitForSelector('.fm-input-bar textarea', { timeout: 10000 });
  await settle(mobileDark.page, 250);
  await mobileDark.page.fill('.fm-input-bar textarea', '晚上七点老地方见，别忘了带文件');
  await settle(mobileDark.page, 150);

  await mobileDark.page.evaluate(async () => { const nav = await import('/js/mobile/navController.js'); nav.popToRoot(); nav.navigateTo('messages'); });
  await settle(mobileDark.page, 350);

  const mdBot = await readConvRowSummary(mobileDark.page, '.bot-conv-row[data-session-id="bot-sess-b1"]');
  ok('Mobile dark: [草稿] tag uses danger color distinct from preview', mdBot?.hasTag && mdBot.tagColor !== mdBot.sumColor, `${mdBot?.tagColor} vs ${mdBot?.sumColor}`);

  if (SHOTS_DIR) {
    await mobileDark.page.screenshot({ path: `${SHOTS_DIR}/mobile-dark-draft-list.png`, fullPage: false, animations: 'disabled' });
  }
  ok('Mobile dark zero JS errors', mobileDark.errors.length === 0, mobileDark.errors.join('; '));
  await mobileDark.close();

  console.log(`\nALL CHECKS PASSED (${checks} assertions)`);
} finally {
  await browser.close();
}
