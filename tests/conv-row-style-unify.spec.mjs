// conv-row-style-unify.spec.mjs — 回归测试：Bot/临时会话 与 好友/群聊 会话行视觉统一
//
// 断言：
//   1. 手机端（390×844, dpr=1）与桌面端（1280×800, dpr=1）下，同屏渲染的 Bot、临时会话、
//      好友、群聊四类会话行在 getComputedStyle 下以下指标逐项完全一致：
//        - 名称 fontSize / fontWeight / lineHeight / color
//        - 预览 fontSize / color
//        - 时间 fontSize / color
//        - 头像 width / height
//        - 行 paddingTop / paddingBottom / paddingLeft / paddingRight / gap
//   2. 窄屏 390px 下超长名称触发省略（scrollWidth > clientWidth），不挤压时间戳与右侧标签。
//   3. Bot / 临时会话预览文本剥离裸露的 Markdown 符号（** / ` / ~~ / |）。
//   4. 拍摄手机端（浅色+深色）与桌面端（浅色+深色）实拍图到 evidence 目录。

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
    name: 'PsCube超长名称用于验证窄屏390px优雅省略不挤压时间与徽标',
    avatar: { color: '#ec4899', pattern: BOT_PATTERN },
    intro: '绘图与实验助手',
    plugins: [],
    modelRef: null,
    sessionId: 'bot-sess-b2',
    createdAt: 1764615000000,
    updatedAt: 1764615000000,
  },
];

const FRIEND1 = { userId: 'u-1', neblinkId: 'f1', name: 'puerhile', avatarUrl: '', remark: null, since: '2026-12-01T00:00:00Z' };
const FRIEND2 = { userId: 'u-2', neblinkId: 'f2', name: 'RouRou', avatarUrl: '', remark: null, since: '2026-12-01T00:00:00Z' };

const SESSIONS = [
  { id: 'main-1', name: 'Nebula', agentName: 'Nebula' },
  {
    id: 'bot-sess-b1',
    name: 'Spider',
    sessionKind: 'bot',
    lastPreview: '三路刚回执，结果同步给你（手机端实测已通过）',
    lastMessageAt: 1764620000000,
  },
  {
    id: 'temp-1',
    name: '可用工具介绍',
    sessionKind: 'temp',
    lastPreview: '**结论**：更新链本身是热的——`hot-swap` 即生效；| 类别 | 工具 |',
    lastMessageAt: 1764618000000,
  },
  {
    id: 'bot-sess-b2',
    name: 'PsCube超长名称用于验证窄屏390px优雅省略不挤压时间与徽标',
    sessionKind: 'bot',
    lastPreview: '都搞定了，3 张彩色新版图已弹出 (`main @ 2732f75`)',
    lastMessageAt: 1764615000000,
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
        lastMessage: { id: 9, senderId: 'u-1', kind: 'text', body: '好的', createdAt: '2026-12-06T06:30:00Z' },
        unreadCount: 0,
      },
      {
        conversationId: 'g1',
        kind: 'group',
        title: 'nebflow',
        memberCount: 6,
        lastMessage: { id: 10, senderId: 'u-2', kind: 'text', body: '啊啊，我没注意', createdAt: '2026-12-06T06:20:00Z' },
        unreadCount: 2,
      },
    ],
  },
  '/api/friends': { body: { friends: [FRIEND1, FRIEND2], incoming: [], outgoing: [] } },
  '/api/groups': { body: [] },
  '/api/groups/invites': { body: { incoming: [] } },
  '/api/plugins': { body: { plugins: [], rejected: [] } },
  '/api/models': { body: { models: [] } },
  '/api/bots': { body: { bots: BOTS } },
};

async function measureRows(page) {
  return page.evaluate(() => {
    const rows = [...document.querySelectorAll('#fm-conversations .fm-conv-row')];
    return rows.map((row) => {
      const kind = row.dataset.sessionKind || (row.dataset.group === '1' ? 'group' : (row.dataset.device === '1' ? 'device' : 'friend'));
      const nameEl = row.querySelector('.bot-conv-name, .fm-row-name');
      const previewEl = row.querySelector('.bot-conv-sub, .fm-conv-summary');
      const timeEl = row.querySelector('.fm-conv-time');
      const avEl = row.querySelector('.fm-avatar');
      const badgeEl = row.querySelector('.bot-conv-badge, .fm-group-tag');
      const rs = getComputedStyle(row);
      const ns = nameEl ? getComputedStyle(nameEl) : null;
      const ps = previewEl ? getComputedStyle(previewEl) : null;
      const ts = timeEl ? getComputedStyle(timeEl) : null;
      const as = avEl ? getComputedStyle(avEl) : null;
      const avRect = avEl ? avEl.getBoundingClientRect() : null;
      const timeRect = timeEl ? timeEl.getBoundingClientRect() : null;
      const badgeRect = badgeEl ? badgeEl.getBoundingClientRect() : null;
      return {
        kind,
        sessionId: row.dataset.sessionId || null,
        nameText: nameEl?.textContent || '',
        previewText: previewEl?.textContent || '',
        rowPaddingTop: rs.paddingTop,
        rowPaddingBottom: rs.paddingBottom,
        rowPaddingLeft: rs.paddingLeft,
        rowPaddingRight: rs.paddingRight,
        rowGap: rs.gap,
        rowScrollWidth: row.scrollWidth,
        rowClientWidth: row.clientWidth,
        nameFontSize: ns?.fontSize,
        nameFontWeight: ns?.fontWeight,
        nameLineHeight: ns?.lineHeight,
        nameColor: ns?.color,
        nameScrollWidth: nameEl?.scrollWidth || 0,
        nameClientWidth: nameEl?.clientWidth || 0,
        previewFontSize: ps?.fontSize,
        previewColor: ps?.color,
        timeFontSize: ts?.fontSize,
        timeColor: ts?.color,
        timeWidth: timeRect ? Math.round(timeRect.width) : 0,
        badgeWidth: badgeRect ? Math.round(badgeRect.width) : 0,
        avatarCssWidth: as?.width,
        avatarCssHeight: as?.height,
        avatarRectWidth: avRect ? Math.round(avRect.width) : 0,
        avatarRectHeight: avRect ? Math.round(avRect.height) : 0,
      };
    });
  });
}

function assertUnified(label, rows) {
  const bot = rows.find((r) => r.kind === 'bot' && r.sessionId === 'bot-sess-b1');
  const temp = rows.find((r) => r.kind === 'temp');
  const friend = rows.find((r) => r.kind === 'friend');
  const group = rows.find((r) => r.kind === 'group');
  ok(`${label}: all 4 row kinds rendered`, Boolean(bot && temp && friend && group),
    `kinds=${rows.map((r) => r.kind).join(',')}`);

  const props = [
    'nameFontSize',
    'nameFontWeight',
    'nameLineHeight',
    'nameColor',
    'previewFontSize',
    'previewColor',
    'timeFontSize',
    'timeColor',
    'avatarCssWidth',
    'avatarCssHeight',
    'avatarRectWidth',
    'avatarRectHeight',
    'rowPaddingTop',
    'rowPaddingBottom',
    'rowPaddingLeft',
    'rowPaddingRight',
    'rowGap',
  ];

  for (const [k, row] of [['bot', bot], ['temp', temp], ['group', group]]) {
    for (const p of props) {
      ok(`${label} [${k} vs friend] ${p} identical`, row[p] === friend[p],
        `${k}=${row[p]} friend=${friend[p]}`);
    }
  }

  for (const r of [bot, temp]) {
    ok(`${label} [${r.kind}] no raw markdown (** / \` / ~~ / |)`,
      !/(\*\*|`[^`]*`|~~|\|)/.test(r.previewText),
      `preview="${r.previewText}"`);
  }
}

async function runCase(browser, { name, width, height, theme, mobile, shotPath }) {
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
    await s.page.waitForFunction(() => document.querySelectorAll('#fm-conversations .fm-conv-row').length >= 5, null, { timeout: 15000 });
    await settle(s.page, 500);

    const rows = await measureRows(s.page);
    console.log(`${name} ROWS:`, JSON.stringify(rows, null, 2));
    assertUnified(name, rows);

    if (mobile) {
      const longRow = rows.find((r) => r.sessionId === 'bot-sess-b2');
      ok(`${name} [long-name] truncates with ellipsis`,
        longRow && longRow.nameScrollWidth > longRow.nameClientWidth,
        `scroll=${longRow?.nameScrollWidth} client=${longRow?.nameClientWidth}`);
      ok(`${name} [long-name] does not squeeze time/badge`,
        longRow && longRow.timeWidth >= 20 && longRow.badgeWidth >= 20 && longRow.rowScrollWidth <= longRow.rowClientWidth + 1,
        `timeW=${longRow?.timeWidth} badgeW=${longRow?.badgeWidth} rowScroll=${longRow?.rowScrollWidth}/${longRow?.rowClientWidth}`);
    }

    ok(`${name}: zero JS errors`, s.errors.length === 0, s.errors.join('; '));

    if (shotPath) {
      await s.page.screenshot({ path: shotPath, fullPage: false, animations: 'disabled' });
    }
  } finally {
    await s.close();
  }
}

async function main() {
  const evidenceDir = resolve('D:/stand/stand/.stand/tmp/fix-conv-row-style-unify-20261207/evidence');
  mkdirSync(evidenceDir, { recursive: true });
  const loaded = loadPlaywright();
  const { browser } = await launchBrowser(loaded.mod.playwright || loaded.mod);
  try {
    await runCase(browser, {
      name: 'Mobile-Light 390x844',
      width: 390,
      height: 844,
      theme: 'light',
      mobile: true,
      shotPath: resolve(evidenceDir, 'mobile-light.png'),
    });
    await runCase(browser, {
      name: 'Mobile-Dark 390x844',
      width: 390,
      height: 844,
      theme: 'dark',
      mobile: true,
      shotPath: resolve(evidenceDir, 'mobile-dark.png'),
    });
    await runCase(browser, {
      name: 'Desktop-Light 1280x800',
      width: 1280,
      height: 800,
      theme: 'light',
      mobile: false,
      shotPath: resolve(evidenceDir, 'desktop-light.png'),
    });
    await runCase(browser, {
      name: 'Desktop-Dark 1280x800',
      width: 1280,
      height: 800,
      theme: 'dark',
      mobile: false,
      shotPath: resolve(evidenceDir, 'desktop-dark.png'),
    });
  } finally {
    await browser.close();
  }

  console.log(`\nALL CHECKS PASSED (${checks} assertions)`);
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});
