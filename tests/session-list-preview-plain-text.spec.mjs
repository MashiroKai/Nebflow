// session-list-preview-plain-text.spec.mjs — 回归测试：双端会话列表预览纯文本清洗（1440×900 & 390×844 亮/暗主题）
//
// 覆盖：Temp / Bot / 好友 / 群聊 / 设备 会话行。
// 断言：
//   1. 所有预览文本不含 `{{msg:` / `{{delegate:` / `{{takeover:` / `**` / `<report>` / `<span` / `引用未能解析` 等裸语法。
//   2. 390px 手机端零横向溢出（scrollWidth <= clientWidth + 1）。
//   3. 支持输出亮/暗双端实拍截图到 PREVIEW_SHOTS_DIR。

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
  name: '纵横宇宙风格',
  avatar: { color: '#8b5cf6', pattern: BOT_PATTERN },
  intro: 'Bot 助手',
  plugins: [],
  modelRef: null,
  sessionId: 'bot-sess-b1',
  createdAt: 1764600000000,
  updatedAt: 1764600000000,
};

const FRIEND1 = { userId: 'u-1', neblinkId: 'f1', name: 'Alice', avatarUrl: '', remark: null, since: '2026-12-01T00:00:00Z' };

const BOT_UNRESOLVED_PREVIEW =
  '[引用未能解析：{{msg:4127caaf-000004 收工令}}] 原因：格式残缺——牌面核心格式不符：须 `msg:` + 8 位小写十六进制会话短码 + `-` + 6 位序号（可选 `|短名`，短名 1-40 字、禁花括号/竖线/换行）。请让发送方按「双花括号 + msg:sid8-seq6」重写。 收工。';
const TEMP_REPORT_PREVIEW =
  '<details><summary>思考</summary>内部推理</details><report><span style="color:red">最终结论</span>：**全部通过** [文档](https://example.com) 🎉</report>';
const FRIEND_DELEGATE_MSG =
  '[引用 · 收工令 · 来自 作者 · 2026-12-09 22:26 · 共 3 字]\n先到这\n[引用结束 · 4127caaf-000004 · 共 3 字]\n已派发 {{delegate:del-123|任务一}} 请查收';
const GROUP_FENCE_MSG =
  '```mermaid\ngraph TD\nA-->B\n```\n请处理 {{takeover:corr-1}}';
const DEVICE_RAW_MSG = '# 设备状态\n- **CPU**: `正常` {{msg:4127caaf';

const SESSIONS = [
  { id: 'main-1', name: 'Nebula', agentName: 'Nebula' },
  {
    id: 'bot-sess-b1',
    name: '纵横宇宙风格',
    sessionKind: 'bot',
    lastPreview: BOT_UNRESOLVED_PREVIEW,
    lastMessageAt: 1764620000000,
  },
  {
    id: 'temp-1',
    name: '临时总结',
    sessionKind: 'temp',
    lastPreview: TEMP_REPORT_PREVIEW,
    lastMessageAt: 1764610000000,
  },
];

const API_STUBS = {
  '/api/neblink/status': {
    body: {
      loggedIn: true,
      relay: { available: true },
      device: { id: 'self-1', name: '本机', platform: 'windows' },
      peers: [{ id: 'dev-1', name: 'MacBook', platform: 'macos', online: true }],
    },
  },
  '/api/conversations': {
    body: [
      {
        conversationId: 'c1',
        friend: FRIEND1,
        lastMessage: { id: 9, senderId: 'u-1', kind: 'text', body: FRIEND_DELEGATE_MSG, createdAt: '2026-12-09T10:30:00Z' },
        unreadCount: 0,
      },
      {
        conversationId: 'g1',
        kind: 'group',
        title: '研发群',
        memberCount: 5,
        lastMessage: { id: 10, senderId: 'u-1', kind: 'text', body: GROUP_FENCE_MSG, createdAt: '2026-12-09T10:20:00Z' },
        unreadCount: 2,
      },
      {
        conversationId: 'dev-dev-1',
        deviceId: 'dev-1',
        kind: 'device',
        device: { id: 'dev-1', name: 'MacBook', platform: 'macos' },
        lastMessage: { id: 11, senderDeviceId: 'dev-1', kind: 'text', body: DEVICE_RAW_MSG, createdAt: '2026-12-09T10:10:00Z' },
        unreadCount: 0,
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

const FORBIDDEN_PATTERNS = ['{{msg:', '{{delegate:', '{{takeover:', '**', '<report>', '<span', '引用未能解析', '```'];

async function inspectList(page) {
  return page.evaluate(() => {
    const list = document.getElementById('fm-conversations');
    const rows = [...document.querySelectorAll('#fm-conversations .fm-conv-row')];
    return {
      listScrollWidth: list ? list.scrollWidth : 0,
      listClientWidth: list ? list.clientWidth : 0,
      docScrollWidth: document.documentElement.scrollWidth,
      docClientWidth: document.documentElement.clientWidth,
      rows: rows.map((r) => {
        const name = r.querySelector('.bot-conv-name, .fm-row-name')?.textContent || '';
        const preview = r.querySelector('.bot-conv-sub, .fm-conv-summary')?.textContent || '';
        return { name, preview, rowScrollWidth: r.scrollWidth, rowClientWidth: r.clientWidth };
      }),
    };
  });
}

function assertClean(label, data) {
  ok(`${label}: >= 5 rows rendered`, data.rows.length >= 5, `count=${data.rows.length}`);
  ok(`${label}: list zero horizontal overflow`, data.listScrollWidth <= data.listClientWidth + 1, `${data.listScrollWidth}<=${data.listClientWidth}`);
  ok(`${label}: document zero horizontal overflow`, data.docScrollWidth <= data.docClientWidth + 1, `${data.docScrollWidth}<=${data.docClientWidth}`);
  for (const row of data.rows) {
    for (const pat of FORBIDDEN_PATTERNS) {
      ok(`${label} [${row.name}] no "${pat}"`, !row.preview.includes(pat), `preview=${row.preview}`);
    }
    ok(`${label} [${row.name}] non-empty preview`, row.preview.trim().length > 0, `preview=${row.preview}`);
  }
}

const loaded = loadPlaywright();
const { browser } = await launchBrowser(loaded.mod.playwright || loaded.mod);
const SHOTS_DIR = process.env.PREVIEW_SHOTS_DIR ? resolve(process.env.PREVIEW_SHOTS_DIR) : null;
if (SHOTS_DIR) mkdirSync(SHOTS_DIR, { recursive: true });

try {
  for (const theme of ['light', 'dark']) {
    // Desktop 1440x900
    const desktop = await createSession(browser, { width: 1440, height: 900, colorScheme: theme, locale: 'zh-CN', apiStubs: API_STUBS });
    await desktop.boot({ sessionId: 'main-1', sessions: SESSIONS, config: OPEN_CONFIG, messages: [] });
    await desktop.frame({ type: 'sessionList', sessionId: 'main-1', activeId: 'main-1', folders: [], sessions: SESSIONS });
    await settle(desktop.page, 300);
    await desktop.page.click('#messages-btn');
    await desktop.page.waitForFunction(() => document.querySelectorAll('#fm-conversations .fm-conv-row').length >= 5, null, { timeout: 15000 });
    await settle(desktop.page, 400);
    if (SHOTS_DIR) {
      await desktop.page.screenshot({ path: `${SHOTS_DIR}/desktop-${theme}.png`, fullPage: false, animations: 'disabled' });
    }
    assertClean(`Desktop-${theme}`, await inspectList(desktop.page));
    ok(`Desktop-${theme}: zero JS errors`, desktop.errors.length === 0, desktop.errors.join('; '));
    await desktop.close();

    // Mobile 390x844
    const mobile = await createSession(browser, { width: 390, height: 844, colorScheme: theme, locale: 'zh-CN', apiStubs: API_STUBS });
    await mobile.boot({ sessionId: 'main-1', sessions: SESSIONS, config: OPEN_CONFIG, messages: [] });
    await mobile.frame({ type: 'sessionList', sessionId: 'main-1', activeId: 'main-1', folders: [], sessions: SESSIONS });
    await settle(mobile.page, 300);
    await mobile.page.evaluate(async () => (await import('/js/mobile/navController.js')).navigateTo('messages'));
    await mobile.page.waitForFunction(() => document.querySelectorAll('#fm-conversations .fm-conv-row').length >= 5, null, { timeout: 15000 });
    await settle(mobile.page, 400);
    if (SHOTS_DIR) {
      await mobile.page.screenshot({ path: `${SHOTS_DIR}/mobile-${theme}.png`, fullPage: false, animations: 'disabled' });
    }
    assertClean(`Mobile-${theme}`, await inspectList(mobile.page));
    ok(`Mobile-${theme}: zero JS errors`, mobile.errors.length === 0, mobile.errors.join('; '));
    await mobile.close();
  }
  console.log(`\nALL CHECKS PASSED (${checks} assertions)`);
} finally {
  await browser.close();
}
