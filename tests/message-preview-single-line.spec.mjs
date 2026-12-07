// message-preview-single-line.spec.mjs — 回归测试：消息面板会话列表预览严格单行省略（桌面 1440×900 & 手机 390×844）
//
// 覆盖所有会话行类型：临时会话（temp）、常驻 Bot（bot）、好友（friend）、群聊（group）。
// 断言：
//   1. 每条消息预览（.bot-conv-sub / .fm-conv-summary）均为单行（rect.height <= lineHeight * 1.6），
//      white-space: nowrap，overflow-x: hidden，text-overflow: ellipsis。
//   2. 超长文本（含 Markdown 表格、换行符、长英文/URL）触发 ellipsis（scrollWidth > clientWidth），
//      且文本内不含换行符（已压平为单空格）。
//   3. 行容器（.fm-conv-row）与列表容器（#fm-conversations）零横向溢出（scrollWidth <= clientWidth + 1）。
//
// 用法：
//   node tests/message-preview-single-line.spec.mjs
//   PREVIEW_SHOTS_DIR=... PREVIEW_SHOTS_PREFIX=after node tests/message-preview-single-line.spec.mjs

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

const TEMP_TABLE_PREVIEW =
  '我手头现在有 **24 个工具**，按用途分几类：\n| 类别 | 工具 | 干嘛用 |\n|---|---|---|\n| **编排与项目** | `Delegate` / `AskHost` / `Mail` / `Subagent` / `TaskBoard` | 派发任务与回收结果 |';
const BOT_LONG_PREVIEW =
  '第一行日程摘要\n第二行超长英文单词 Supercalifragilisticexpialidocious_and_more_unbreakable_tokens_here_1234567890\n第三行结尾';
const FRIEND_LONG_MSG =
  '你好！这是第一行\n这是第二行超长内容 | col1 | col2 | col3 | col4 | col5 | col6 | 结尾测试文本，确保桌面与手机端都单行省略';
const GROUP_LONG_MSG =
  '群聊第一行消息\n群聊第二行超长消息 https://example.com/very/long/url/that/should/not/overflow/the/container/width/at/all/20261207';

const SESSIONS = [
  { id: 'main-1', name: 'Nebula', agentName: 'Nebula' },
  {
    id: 'temp-1',
    name: '打招呼',
    sessionKind: 'temp',
    lastPreview: TEMP_TABLE_PREVIEW,
    lastMessageAt: 1764610000000,
  },
  {
    id: 'bot-sess-b1',
    name: '邮件小助手',
    sessionKind: 'bot',
    lastPreview: BOT_LONG_PREVIEW,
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
        lastMessage: { id: 9, senderId: 'u-1', kind: 'text', body: FRIEND_LONG_MSG, createdAt: '2026-12-06T06:30:00Z' },
        unreadCount: 0,
      },
      {
        conversationId: 'g1',
        kind: 'group',
        title: '研发群',
        memberCount: 5,
        lastMessage: { id: 10, senderId: 'u-1', kind: 'text', body: GROUP_LONG_MSG, createdAt: '2026-12-06T06:20:00Z' },
        unreadCount: 2,
      },
    ],
  },
  '/api/friends': { body: { friends: [FRIEND1], incoming: [], outgoing: [] } },
  '/api/groups': { body: [] },
  '/api/groups/invites': { body: { incoming: [] } },
  '/api/plugins': { body: { plugins: [], rejected: [] } },
  '/api/models': { body: { models: [] } },
  '/api/bots': { body: { bots: [BOT] } },
};

async function measurePreviewRows(page) {
  return page.evaluate(() => {
    const list = document.getElementById('fm-conversations');
    const rows = [...document.querySelectorAll('#fm-conversations .fm-conv-row')];
    const items = rows.map((row) => {
      const preview = row.querySelector('.bot-conv-sub, .fm-conv-summary');
      const nameEl = row.querySelector('.bot-conv-name, .fm-row-name');
      const ps = preview ? getComputedStyle(preview) : null;
      const ns = nameEl ? getComputedStyle(nameEl) : null;
      const pRect = preview ? preview.getBoundingClientRect() : null;
      const lineHeight = ps ? (parseFloat(ps.lineHeight) || parseFloat(ps.fontSize) * 1.4) : 0;
      const rRect = row.getBoundingClientRect();
      return {
        isBotOrTemp: row.classList.contains('bot-conv-row'),
        sessionKind: row.dataset.sessionKind || null,
        name: nameEl?.textContent || '',
        previewText: preview?.textContent || '',
        hasNewline: preview ? /[\r\n]/.test(preview.textContent || '') : false,
        height: pRect ? Math.round(pRect.height * 100) / 100 : 0,
        lineHeight: Math.round(lineHeight * 100) / 100,
        whiteSpace: ps?.whiteSpace || '',
        textOverflow: ps?.textOverflow || '',
        overflowX: ps?.overflowX || '',
        scrollWidth: preview ? preview.scrollWidth : 0,
        clientWidth: preview ? preview.clientWidth : 0,
        nameWhiteSpace: ns?.whiteSpace || '',
        nameTextOverflow: ns?.textOverflow || '',
        rowScrollWidth: row.scrollWidth,
        rowClientWidth: row.clientWidth,
        rowWidth: Math.round(rRect.width * 100) / 100,
      };
    });
    return {
      listScrollWidth: list ? list.scrollWidth : 0,
      listClientWidth: list ? list.clientWidth : 0,
      items,
    };
  });
}

function assertMeasurements(label, data) {
  ok(`${label}: list has >= 4 rows (temp, bot, friend, group)`, data.items.length >= 4, `count=${data.items.length}`);
  ok(
    `${label}: #fm-conversations zero horizontal overflow`,
    data.listScrollWidth <= data.listClientWidth + 1,
    `scrollWidth=${data.listScrollWidth} clientWidth=${data.listClientWidth}`,
  );
  for (const item of data.items) {
    const tag = `${label} [${item.sessionKind || 'conv'}:${item.name}]`;
    ok(`${tag}: white-space === nowrap`, item.whiteSpace === 'nowrap', `whiteSpace=${item.whiteSpace}`);
    ok(`${tag}: text-overflow === ellipsis`, item.textOverflow === 'ellipsis', `textOverflow=${item.textOverflow}`);
    ok(`${tag}: overflow-x === hidden`, item.overflowX === 'hidden', `overflowX=${item.overflowX}`);
    ok(
      `${tag}: single-line height (${item.height}px <= ${Math.round(item.lineHeight * 1.6 * 100) / 100}px)`,
      item.height > 0 && item.height <= item.lineHeight * 1.6 && item.height <= 28,
      `height=${item.height} lineHeight=${item.lineHeight}`,
    );
    ok(
      `${tag}: ellipsis triggered (scrollWidth ${item.scrollWidth} > clientWidth ${item.clientWidth})`,
      item.scrollWidth > item.clientWidth,
      `scrollWidth=${item.scrollWidth} clientWidth=${item.clientWidth}`,
    );
    ok(`${tag}: no newline in rendered preview text`, !item.hasNewline, `text=${JSON.stringify(item.previewText.slice(0, 40))}`);
    ok(
      `${tag}: row zero horizontal overflow`,
      item.rowScrollWidth <= item.rowClientWidth + 1,
      `rowScrollWidth=${item.rowScrollWidth} rowClientWidth=${item.rowClientWidth}`,
    );
    ok(
      `${tag}: name single-line ellipsis`,
      item.nameWhiteSpace === 'nowrap' && item.nameTextOverflow === 'ellipsis',
      `nameWhiteSpace=${item.nameWhiteSpace} nameTextOverflow=${item.nameTextOverflow}`,
    );
  }
}

const loaded = loadPlaywright();
const { browser } = await launchBrowser(loaded.mod.playwright || loaded.mod);
const SHOTS_DIR = process.env.PREVIEW_SHOTS_DIR ? resolve(process.env.PREVIEW_SHOTS_DIR) : null;
const SHOTS_PREFIX = process.env.PREVIEW_SHOTS_PREFIX || 'shot';
const CAPTURE_ONLY = process.env.PREVIEW_CAPTURE_ONLY === '1';
if (SHOTS_DIR) mkdirSync(SHOTS_DIR, { recursive: true });

try {
  // 1. Desktop 1440×900
  const desktop = await createSession(browser, { width: 1440, height: 900, colorScheme: 'light', locale: 'zh-CN', apiStubs: API_STUBS });
  await desktop.boot({ sessionId: 'main-1', sessions: SESSIONS, config: OPEN_CONFIG, messages: [] });
  await desktop.frame({ type: 'sessionList', sessionId: 'main-1', activeId: 'main-1', folders: [], sessions: SESSIONS });
  await settle(desktop.page, 300);
  await desktop.page.click('#messages-btn');
  await desktop.page.waitForFunction(() => !!document.querySelector('#panel-messages.active'), null, { timeout: 15000 });
  await desktop.page.waitForFunction(() => document.querySelectorAll('#fm-conversations .fm-conv-row').length >= 4, null, { timeout: 15000 });
  await settle(desktop.page, 400);

  if (SHOTS_DIR) {
    await desktop.page.screenshot({ path: `${SHOTS_DIR}/${SHOTS_PREFIX}-desktop.png`, fullPage: false, animations: 'disabled' });
  }
  const desktopData = await measurePreviewRows(desktop.page);
  console.log('DESKTOP_DATA:', JSON.stringify(desktopData, null, 2));
  if (!CAPTURE_ONLY) assertMeasurements('Desktop 1440x900', desktopData);
  ok('Desktop zero JS errors', desktop.errors.length === 0, desktop.errors.join('; '));
  await desktop.close();

  // 2. Mobile 390×844
  const mobile = await createSession(browser, { width: 390, height: 844, colorScheme: 'light', locale: 'zh-CN', apiStubs: API_STUBS });
  await mobile.boot({ sessionId: 'main-1', sessions: SESSIONS, config: OPEN_CONFIG, messages: [] });
  await mobile.frame({ type: 'sessionList', sessionId: 'main-1', activeId: 'main-1', folders: [], sessions: SESSIONS });
  await settle(mobile.page, 300);
  await mobile.page.evaluate(async () => (await import('/js/mobile/navController.js')).navigateTo('messages'));
  await mobile.page.waitForFunction(() => document.querySelectorAll('#fm-conversations .fm-conv-row').length >= 4, null, { timeout: 15000 });
  await settle(mobile.page, 400);

  if (SHOTS_DIR) {
    await mobile.page.screenshot({ path: `${SHOTS_DIR}/${SHOTS_PREFIX}-mobile.png`, fullPage: false, animations: 'disabled' });
  }
  const mobileData = await measurePreviewRows(mobile.page);
  console.log('MOBILE_DATA:', JSON.stringify(mobileData, null, 2));
  if (!CAPTURE_ONLY) assertMeasurements('Mobile 390x844', mobileData);
  ok('Mobile zero JS errors', mobile.errors.length === 0, mobile.errors.join('; '));
  await mobile.close();

  console.log(`\nALL CHECKS PASSED (${checks} assertions)`);
} finally {
  await browser.close();
}
