// conv-list-avatar-left-inset.spec.mjs — 回归测试：消息列表头像左移收紧 + 严格几何对齐
//
// 断言（桌面端 1280×800 与手机端 390×844，deviceScaleFactor: 1）：
//   1. Bot、临时会话、文字头像好友、真实 <img> 头像好友、群聊五类行的头像与状态胶囊
//      严格垂直中轴居中对齐（maxDiff === 0）。
//   2. 所有行的名称与预览严格左对齐（maxDiff === 0）。
//   3. 状态胶囊（● 工作中 / ● 后台中 / ● 空闲）不贴边、不裁切、不换行。
//   4. 拍摄桌面局部特写图与手机整图到 evidence 目录。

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
const IMG_AVATAR_SVG = 'data:image/svg+xml;utf8,' + encodeURIComponent(
  '<svg xmlns="http://www.w3.org/2000/svg" width="40" height="40"><rect width="40" height="40" rx="20" fill="#f97316"/><circle cx="20" cy="16" r="7" fill="#fff"/><path d="M8 36c2-7 22-7 24 0" fill="#fff"/></svg>'
);

const BOTS = [
  {
    id: 'b1',
    name: 'Spider',
    avatar: { color: '#ef4444', pattern: BOT_PATTERN },
    intro: '多节点调度与巡检助手',
    plugins: [],
    modelRef: null,
    sessionId: 'bot-sess-b1',
    createdAt: 1764620000000,
    updatedAt: 1764620000000,
  },
  {
    id: 'b2',
    name: 'PsCube',
    avatar: { color: '#ec4899', pattern: BOT_PATTERN },
    intro: '工程诊断助手',
    plugins: [],
    modelRef: null,
    sessionId: 'bot-sess-b2',
    createdAt: 1764615000000,
    updatedAt: 1764615000000,
  },
];

const FRIEND_TEXT = { userId: 'u-1', neblinkId: 'f1', name: 'puerhile', avatarUrl: '', remark: null, since: '2026-12-01T00:00:00Z' };
const FRIEND_IMG = { userId: 'u-2', neblinkId: 'f2', name: 'Kai', avatarUrl: IMG_AVATAR_SVG, remark: null, since: '2026-12-01T00:00:00Z' };

const SESSIONS = [
  { id: 'main-1', name: 'Nebula', agentName: 'Nebula' },
  {
    id: 'bot-sess-b1',
    name: 'Spider',
    sessionKind: 'bot',
    lastPreview: '已基于新基线 af4315baf 完成排查',
    lastMessageAt: 1764620000000,
  },
  {
    id: 'bot-sess-b2',
    name: 'PsCube',
    sessionKind: 'bot',
    lastPreview: '正在执行前端门禁与视觉回归',
    lastMessageAt: 1764619000000,
  },
  {
    id: 'temp-1',
    name: 'ChatGPT',
    sessionKind: 'temp',
    lastPreview: '已执行完毕，三件事确认完成',
    lastMessageAt: 1764618000000,
  },
];

const API_STUBS = {
  '/api/neblink/status': {
    body: { loggedIn: true, relay: { available: true }, device: { id: 'self-1', name: '本机', platform: 'windows' }, peers: [] },
  },
  '/api/conversations': {
    body: [
      {
        conversationId: 'c-img',
        friend: FRIEND_IMG,
        lastMessage: { id: 8, senderId: 'u-2', kind: 'text', body: '真实头像好友会话对齐核对', createdAt: '2026-12-06T06:35:00Z' },
        unreadCount: 0,
      },
      {
        conversationId: 'c-text',
        friend: FRIEND_TEXT,
        lastMessage: { id: 9, senderId: 'u-1', kind: 'text', body: '文字头像好友会话对齐核对', createdAt: '2026-12-06T06:30:00Z' },
        unreadCount: 0,
      },
      {
        conversationId: 'g1',
        kind: 'group',
        title: 'nebflow',
        memberCount: 6,
        lastMessage: { id: 10, senderId: 'u-2', kind: 'text', body: '群聊会话对齐核对', createdAt: '2026-12-06T06:20:00Z' },
        unreadCount: 2,
      },
    ],
  },
  '/api/friends': { body: { friends: [FRIEND_IMG, FRIEND_TEXT], incoming: [], outgoing: [] } },
  '/api/groups': { body: [] },
  '/api/groups/invites': { body: { incoming: [] } },
  '/api/plugins': { body: { plugins: [], rejected: [] } },
  '/api/models': { body: { models: [] } },
  '/api/bots': { body: { bots: BOTS } },
};

async function measureAndAssert(page, label) {
  const data = await page.evaluate(() => {
    const listEl = document.querySelector('#fm-conversations');
    const listRect = listEl.getBoundingClientRect();
    const rows = [...document.querySelectorAll('#fm-conversations .fm-conv-row')];
    return {
      listLeft: listRect.left,
      rows: rows.map((row) => {
        const kind = row.dataset.sessionKind || (row.dataset.group === '1' ? 'group' : (row.dataset.device === '1' ? 'device' : 'friend'));
        const content = row.querySelector('.conv-swipe-content') || row;
        const avatarCol = row.querySelector('.fm-conv-avatar-col');
        const avEl = avatarCol?.firstElementChild;
        const hasImg = Boolean(avEl?.querySelector('img') || avEl?.tagName === 'IMG');
        const chipEl = row.querySelector('.bot-conv-status');
        const chipTextEl = chipEl?.querySelector('.bot-status-text');
        const nameEl = row.querySelector('.bot-conv-name, .fm-row-name');
        const previewEl = row.querySelector('.bot-conv-sub, .fm-conv-summary');

        const rowR = row.getBoundingClientRect();
        const colR = avatarCol.getBoundingClientRect();
        const avR = avEl.getBoundingClientRect();
        const chipR = chipEl ? chipEl.getBoundingClientRect() : null;
        const chipTextR = chipTextEl ? chipTextEl.getBoundingClientRect() : null;
        const nameR = nameEl.getBoundingClientRect();
        const previewR = previewEl.getBoundingClientRect();
        const cs = getComputedStyle(content);

        return {
          kind,
          sessionId: row.dataset.sessionId || null,
          convId: row.dataset.conversationId || null,
          hasImg,
          padLeft: cs.paddingLeft,
          gap: cs.gap,
          rowLeft: rowR.left,
          colLeft: colR.left,
          colWidth: colR.width,
          avLeft: avR.left,
          avWidth: avR.width,
          avCenterX: avR.left + avR.width / 2,
          chipText: chipTextEl?.textContent || null,
          chipLeft: chipR ? chipR.left : null,
          chipWidth: chipR ? chipR.width : null,
          chipHeight: chipR ? chipR.height : null,
          chipCenterX: chipR ? chipR.left + chipR.width / 2 : null,
          chipScrollW: chipEl ? chipEl.scrollWidth : null,
          chipClientW: chipEl ? chipEl.clientWidth : null,
          chipTextHeight: chipTextR ? chipTextR.height : null,
          nameLeft: nameR.left,
          previewLeft: previewR.left,
        };
      }),
    };
  });

  ok(`${label}: at least 6 rows rendered`, data.rows.length >= 6, `count=${data.rows.length}`);
  const hasBot = data.rows.some((r) => r.kind === 'bot');
  const hasTemp = data.rows.some((r) => r.kind === 'temp');
  const hasTextFriend = data.rows.some((r) => r.kind === 'friend' && !r.hasImg);
  const hasImgFriend = data.rows.some((r) => r.kind === 'friend' && r.hasImg);
  const hasGroup = data.rows.some((r) => r.kind === 'group');
  ok(`${label}: all 5 avatar/row kinds present`, hasBot && hasTemp && hasTextFriend && hasImgFriend && hasGroup,
    `bot=${hasBot} temp=${hasTemp} textFriend=${hasTextFriend} imgFriend=${hasImgFriend} group=${hasGroup}`);

  // 1. Avatar & status pill vertical center-axis alignment (maxDiff = 0)
  const avCenters = data.rows.map((r) => r.avCenterX);
  const avMaxDiff = Math.max(...avCenters) - Math.min(...avCenters);
  ok(`${label}: avatar centerX maxDiff === 0`, avMaxDiff === 0,
    `maxDiff=${avMaxDiff} centers=${JSON.stringify(avCenters)}`);

  const chipRows = data.rows.filter((r) => r.chipCenterX !== null);
  ok(`${label}: all 3 status labels rendered (工作中/后台1个/空闲)`,
    ['工作中', '后台1个', '空闲'].every((lbl) => chipRows.some((r) => r.chipText === lbl)),
    `labels=${chipRows.map((r) => r.chipText).join(',')}`);

  for (const r of chipRows) {
    const diff = Math.abs(r.chipCenterX - r.avCenterX);
    ok(`${label} [${r.sessionId} ${r.chipText}]: pill centerX === avatar centerX (maxDiff=0)`,
      diff === 0, `diff=${diff} chip=${r.chipCenterX} av=${r.avCenterX}`);
    ok(`${label} [${r.sessionId} ${r.chipText}]: pill not touching row edge`,
      r.chipLeft - r.rowLeft >= 3, `chipLeft-rowLeft=${r.chipLeft - r.rowLeft}`);
    ok(`${label} [${r.sessionId} ${r.chipText}]: pill not clipped`,
      r.chipScrollW <= r.chipClientW, `scrollW=${r.chipScrollW} clientW=${r.chipClientW}`);
    ok(`${label} [${r.sessionId} ${r.chipText}]: pill single-line no wrap`,
      r.chipHeight <= 22 && r.chipTextHeight <= 18, `h=${r.chipHeight} textH=${r.chipTextHeight}`);
  }

  // 2. Name & preview left alignment (maxDiff = 0)
  const nameLefts = data.rows.map((r) => r.nameLeft);
  const nameMaxDiff = Math.max(...nameLefts) - Math.min(...nameLefts);
  ok(`${label}: name left maxDiff === 0`, nameMaxDiff === 0,
    `maxDiff=${nameMaxDiff} lefts=${JSON.stringify(nameLefts)}`);

  const previewLefts = data.rows.map((r) => r.previewLeft);
  const previewMaxDiff = Math.max(...previewLefts) - Math.min(...previewLefts);
  ok(`${label}: preview left maxDiff === 0`, previewMaxDiff === 0,
    `maxDiff=${previewMaxDiff} lefts=${JSON.stringify(previewLefts)}`);

  // 3. Name & preview aligned to each other
  const namePreviewDiff = Math.abs(nameLefts[0] - previewLefts[0]);
  ok(`${label}: name & preview aligned`, namePreviewDiff === 0,
    `nameLeft=${nameLefts[0]} previewLeft=${previewLefts[0]}`);
}

async function runCase(browser, { name, width, height, theme, mobile, shotPath, closeupSelector }) {
  const s = await createSession(browser, {
    width,
    height,
    deviceScaleFactor: 1,
    colorScheme: theme,
    locale: 'zh-CN',
    apiStubs: API_STUBS,
  });
  try {
    await s.boot({ sessionId: 'main-1', sessions: SESSIONS, config: OPEN_CONFIG, messages: [] });
    await s.frame({ type: 'sessionList', sessionId: 'main-1', activeId: 'main-1', folders: [], sessions: SESSIONS });
    // Trigger 工作中 (bot-sess-b2) and 后台中 (bot-sess-b1)
    await s.frame({ type: 'sessionBusy', sessionId: 'bot-sess-b2', busy: true });
    await s.frame({ type: 'agentStart', rootSessionId: 'bot-sess-b1', sessionId: 'bot-sess-b1', agentId: 'bg-1', name: '巡检', status: 'running' });
    await s.frame({ type: 'sessionList', sessionId: 'main-1', activeId: 'main-1', folders: [], sessions: SESSIONS });
    await s.page.evaluate((th) => {
      document.documentElement.setAttribute('data-theme', th);
      try { localStorage.setItem('theme', th); } catch {}
    }, theme);
    await settle(s.page, 300);

    if (mobile) {
      await s.page.evaluate(async () => (await import('/js/mobile/navController.js')).navigateTo('messages'));
    } else {
      await s.page.click('#messages-btn');
      await s.page.waitForFunction(() => !!document.querySelector('#panel-messages.active'), null, { timeout: 15000 });
    }
    await s.page.waitForFunction(() => document.querySelectorAll('#fm-conversations .fm-conv-row').length >= 6, null, { timeout: 15000 });
    await settle(s.page, 400);

    await measureAndAssert(s.page, name);
    ok(`${name}: zero JS errors`, s.errors.length === 0, s.errors.join('; '));

    if (shotPath) {
      if (closeupSelector) {
        await s.page.locator(closeupSelector).screenshot({ path: shotPath, animations: 'disabled' });
      } else {
        await s.page.screenshot({ path: shotPath, fullPage: false, animations: 'disabled' });
      }
    }
  } finally {
    await s.close();
  }
}

async function main() {
  const evidenceDir = resolve('D:/stand/stand/.stand/tmp/fix-conv-list-avatar-left-inset-20261208/evidence');
  mkdirSync(evidenceDir, { recursive: true });
  const loaded = loadPlaywright();
  const { browser } = await launchBrowser(loaded.mod.playwright || loaded.mod);
  try {
    await runCase(browser, {
      name: 'desktop-dark-closeup',
      width: 1280,
      height: 800,
      theme: 'dark',
      mobile: false,
      closeupSelector: '#panel-messages',
      shotPath: resolve(evidenceDir, 'desktop-messages-closeup.png'),
    });
    await runCase(browser, {
      name: 'mobile-dark-full',
      width: 390,
      height: 844,
      theme: 'dark',
      mobile: true,
      shotPath: resolve(evidenceDir, 'mobile-messages-full.png'),
    });
    console.log(`ALL PASSED (${checks} checks)`);
  } finally {
    await browser.close();
  }
}

main().catch((e) => { console.error(e); process.exit(1); });
