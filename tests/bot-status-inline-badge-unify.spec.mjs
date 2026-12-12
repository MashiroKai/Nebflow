import { test, expect } from '@playwright/test';
import { readFileSync, mkdirSync } from 'node:fs';
import { dirname, extname, join, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const rootDir = join(dirname(fileURLToPath(import.meta.url)), '..');
const web = join(rootDir, 'src', 'main', 'resources', 'web');
const evidenceDir = join(rootDir, '..', '..', 'tmp', 'bot-status-inline-badge-unify-20261207', 'evidence');
mkdirSync(evidenceDir, { recursive: true });
test.use({ deviceScaleFactor: 1 });

const mime = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.json': 'application/json; charset=utf-8',
};

function createScenario() {
  const nowMs = Date.now();
  const nowSec = Math.floor(nowMs / 1000);
  const bots = [
    {
      id: 'bot-spider',
      name: 'Spider',
      intro: '自动化研究助手',
      sessionId: 'bot-sess-spider',
      avatar: { color: '#ef4444', pattern: [] },
      isDefault: true,
      projectIds: ['stand'],
      plugins: [],
      updatedAt: nowMs - 60_000,
    },
    {
      id: 'bot-pscube',
      name: 'PsCube',
      intro: '工程诊断助手',
      sessionId: 'bot-sess-pscube',
      avatar: { color: '#ec4899', pattern: [] },
      isDefault: false,
      projectIds: [],
      plugins: [],
      updatedAt: nowMs - 120_000,
    },
    {
      id: 'bot-long',
      name: 'LongName Research Assistant Bot',
      intro: '超长名称窄屏截断验证',
      sessionId: 'bot-sess-long',
      avatar: { color: '#3b82f6', pattern: [] },
      isDefault: false,
      projectIds: [],
      plugins: [],
      updatedAt: nowMs - 180_000,
    },
  ];

  const sessions = [
    {
      id: 'bot-sess-spider',
      name: 'Spider',
      sessionKind: 'bot',
      lastPreview: '优化一下插件的协议，让它除了 bot 之外也能统一状态显示和计数角标',
      lastMessageAt: nowMs - 60_000,
      updatedAt: nowMs - 60_000,
      unreadCount: 3,
    },
    {
      id: 'bot-sess-pscube',
      name: 'PsCube',
      sessionKind: 'bot',
      lastPreview: '查清了：本机 kai-research 还没换新，第二行预览空间现在完全释放出来了',
      lastMessageAt: nowMs - 120_000,
      updatedAt: nowMs - 120_000,
      unreadCount: 12,
    },
    {
      id: 'bot-sess-long',
      name: 'LongName Research Assistant Bot',
      sessionKind: 'bot',
      lastPreview: '窄屏 390px 下首行名称优雅省略，不与 Bot 标签和状态重叠',
      lastMessageAt: nowMs - 180_000,
      updatedAt: nowMs - 180_000,
      unreadCount: 0,
    },
    {
      id: 'temp-sess-1',
      name: '临时会话 · 样式核对',
      sessionKind: 'temp',
      lastPreview: '一问一答临时会话与 Bot / 群共用同款身份标签',
      lastMessageAt: nowMs - 300_000,
      updatedAt: nowMs - 300_000,
      unreadCount: 0,
    },
  ];

  const friends = [
    { userId: 'u-kai', neblinkId: 'kai', name: 'Kai', avatarUrl: '' },
    { userId: 'u-lin', neblinkId: 'lin', name: 'Lin', avatarUrl: '' },
  ];

  const conversations = [
    {
      conversationId: 'g-1',
      kind: 'group',
      title: 'Stand 视觉打磨群',
      memberCount: 4,
      myRole: 'owner',
      members: [
        { userId: 'u-kai', name: 'Kai' },
        { userId: 'u-lin', name: 'Lin' },
      ],
      lastMessage: {
        id: 101,
        senderId: 'u-kai',
        senderName: 'Kai',
        kind: 'text',
        body: '群标志和 Bot 标签样式配色保持完全一致，清新极简',
        createdAt: nowSec - 90,
      },
      unreadCount: 5,
    },
    {
      conversationId: 'c-kai',
      friend: friends[0],
      lastMessage: {
        id: 102,
        senderId: 'u-kai',
        kind: 'text',
        body: '好友未读角标也统一为极简清新绿',
        createdAt: nowSec - 240,
      },
      unreadCount: 2,
    },
  ];

  const subagentTasks = {
    'bot-sess-spider': [
      {
        taskId: 'sub-1',
        sessionId: 'agent-1',
        agentId: 'agent-1',
        agentName: 'Web-Scout',
        parentSessionId: 'bot-sess-spider',
        rootSessionId: 'bot-sess-spider',
        task: '检查样式令牌',
        status: 'Processing',
        active: true,
        activeState: 'running',
        startedAt: nowMs - 15_000,
      },
      {
        taskId: 'sub-2',
        sessionId: 'agent-2',
        agentId: 'agent-2',
        agentName: 'CSS-Audit',
        parentSessionId: 'bot-sess-spider',
        rootSessionId: 'bot-sess-spider',
        task: '验证门禁',
        status: 'Processing',
        active: true,
        activeState: 'running',
        startedAt: nowMs - 10_000,
      },
    ],
  };

  return { bots, sessions, friends, conversations, subagentTasks };
}

async function boot(page, { mobile = false, theme = 'light', scenario }) {
  await page.setViewportSize(mobile ? { width: 390, height: 844 } : { width: 1280, height: 800 });
  await page.addInitScript((th) => {
    localStorage.setItem('nebflow_token', 'test');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('stand_sw', '0');
    localStorage.setItem('nebflow_theme', th);
  }, theme);

  await page.route('**/*', async (route) => {
    const url = new URL(route.request().url());
    const p = decodeURIComponent(url.pathname);
    const method = route.request().method();

    if (p === '/api/neblink/status') {
      return route.fulfill({
        json: {
          loggedIn: true,
          relay: { available: true },
          device: { id: 'dev-1', displayName: 'Kai', email: 'kai@stand.dev', githubLogin: 'kai-dev' },
          peers: [],
        },
      });
    }
    if (p === '/api/projects') return route.fulfill({ json: { projects: [] } });
    if (p === '/api/plugins') return route.fulfill({ json: { plugins: [], rejected: [] } });
    if (p === '/api/models') return route.fulfill({ json: { models: [{ ref: 'openai/gpt-5', label: 'GPT-5' }] } });
    if (p === '/api/bots' && method === 'GET') {
      return route.fulfill({ json: { bots: scenario.bots } });
    }
    if (p === '/api/onboarding/v2') {
      return route.fulfill({ json: { state: 'done', configured: true, profileSaved: true } });
    }
    if (p === '/api/friends') {
      return route.fulfill({
        json: {
          friends: scenario.friends,
          incoming: [{ id: 'req-1', fromUserId: 'u-new', fromName: 'Alex', createdAt: Math.floor(Date.now() / 1000) - 60 }],
          outgoing: [],
        },
      });
    }
    if (p === '/api/conversations') {
      return route.fulfill({ json: scenario.conversations });
    }
    if (p === '/api/groups') return route.fulfill({ json: [] });
    if (p === '/api/groups/invites') return route.fulfill({ json: { incoming: [] } });
    if (p.startsWith('/api/subagent-tasks/')) {
      const rootSid = decodeURIComponent(p.slice('/api/subagent-tasks/'.length));
      return route.fulfill({ json: { tasks: scenario.subagentTasks[rootSid] || [] } });
    }
    if (p === '/api/event-tasks') {
      return route.fulfill({ json: { tasks: [] } });
    }
    if (p.startsWith('/api/') || p.startsWith('/agents/')) return route.fulfill({ json: {} });

    const reqPath = p === '/' ? '/index.html' : p;
    const file = normalize(join(web, reqPath));
    if (!file.startsWith(web)) return route.fulfill({ status: 403 });
    try {
      const body = readFileSync(file);
      return route.fulfill({ status: 200, contentType: mime[extname(file)] || 'application/octet-stream', body });
    } catch {
      return route.fulfill({ status: 404 });
    }
  });

  await page.routeWebSocket(/\/ws/, (ws) => {
    const sendConfig = () =>
      ws.send(JSON.stringify({ type: 'configData', config: '{"llm":{"providers":{"openai":{}}}}', configured: true }));
    const sendActiveAgents = () => {
      const agents = [...(scenario.subagentTasks['bot-sess-spider'] || [])];
      ws.send(JSON.stringify({ type: 'activeAgents', agents }));
    };

    ws.onMessage((raw) => {
      let msg;
      try { msg = JSON.parse(String(raw)); } catch { return; }
      if (msg.type === 'getConfig') sendConfig();
      else if (msg.type === 'getHistory') {
        ws.send(JSON.stringify({
          type: 'historyPage',
          sessionId: msg.sessionId,
          messages: [{ type: 'ai', text: `当前会话：${msg.sessionId}`, timestamp: Date.now() - 10_000 }],
          total: 1,
          offset: 0,
          hasMore: false,
        }));
      } else if (msg.type === 'listEventTasks') {
        ws.send(JSON.stringify({ type: 'eventTaskList', tasks: [], legacyTasks: [], botId: msg.botId || null, sessionId: msg.sessionId || null }));
      } else if (msg.type === 'listScheduledTasks') {
        ws.send(JSON.stringify({ type: 'scheduledTaskList', tasks: [], sessionId: msg.sessionId || '' }));
      } else if (msg.type === 'listAgents' || msg.type === 'getActiveAgents') {
        sendActiveAgents();
      }
    });

    ws.send(JSON.stringify({ type: 'serverConfig', version: 'test', thinkMode: 'medium', thinking: 'medium' }));
    sendConfig();
    ws.send(JSON.stringify({ type: 'sessionList', activeId: 'bot-sess-spider', sessions: scenario.sessions }));
    sendActiveAgents();
    ws.send(JSON.stringify({ type: 'sessionBusy', sessionId: 'bot-sess-spider', busy: true }));
    ws.send(JSON.stringify({ type: 'sessionBusy', sessionId: 'bot-sess-pscube', busy: true }));
    ws.send(JSON.stringify({ type: 'sessionBusy', sessionId: 'bot-sess-long', busy: true }));
  });

  await page.goto('http://127.0.0.1:4199/');
  await page.waitForFunction((isMob) => {
    if (isMob) return document.body.classList.contains('mobile-layer') && Boolean(document.querySelector('#mobile-dock'));
    return Boolean(document.querySelector('#messages-btn'));
  }, mobile);
  await page.waitForTimeout(450);

  await page.evaluate(async ({ th }) => {
    document.documentElement.setAttribute('data-theme', th);
    const { incrementBotUnread } = await import('/js/botUnread.js');
    incrementBotUnread('bot-sess-spider', { count: 3, botName: 'Spider' });
    incrementBotUnread('bot-sess-pscube', { count: 12, botName: 'PsCube' });
  }, { th: theme });

  await page.waitForTimeout(250);
}

// 方案 D（作者 2026-12-12 定稿）：状态读数 = 40px 头像右下无边框角标 + 呼吸环 +
// 摘要行状态词；`data-status-state` / `data-bubble-state` 与视觉隐藏的 `.bot-status-text`
// 保留，既有计数角标（fresh-green）与窄屏零溢出断言不变。
async function measureRows(page, sids) {
  return page.evaluate((ids) => {
    const nums = (v) => (String(v).match(/-?[\d.]+(?:e-?\d+)?/g) || []).map(Number);
    const toRgba = (v) => {
      const s2 = String(v).trim();
      if (s2.startsWith('color(srgb')) { const n = nums(s2); return [n[0] * 255, n[1] * 255, n[2] * 255, n.length > 3 ? n[3] : 1]; }
      if (s2.startsWith('rgba')) { const n = nums(s2); return [n[0], n[1], n[2], n.length > 3 ? n[3] : 1]; }
      if (s2.startsWith('rgb')) { const n = nums(s2); return [n[0], n[1], n[2], 1]; }
      return null;
    };
    const rows = ids.map((sid) => {
      const row = document.querySelector(`#fm-conversations .bot-conv-row[data-session-id="${sid}"]`);
      if (!row) return { sid, found: false };
      const av = row.querySelector('.bot-avatar-wrap');
      const badge = row.querySelector('.bot-conv-status');
      const cs = badge ? getComputedStyle(badge) : null;
      const before = badge ? getComputedStyle(badge, '::before') : null;
      const after = badge ? getComputedStyle(badge, '::after') : null;
      const avR = av.getBoundingClientRect();
      const bR = badge.getBoundingClientRect();
      return {
        sid,
        found: true,
        avatar: `${Math.round(avR.width)}x${Math.round(avR.height)}`,
        avatarLeft: avR.left,
        avatarTop: avR.top,
        display: cs?.display ?? null,
        size: `${Math.round(bR.width)}x${Math.round(bR.height)}`,
        border: cs?.borderTopWidth ?? null,
        z: cs?.zIndex ?? null,
        shadow: cs?.boxShadow ?? null,
        rightCss: cs?.right ?? null,
        bottomCss: cs?.bottom ?? null,
        anchorRight: +(bR.right - avR.right).toFixed(2),
        anchorBottom: +(bR.bottom - avR.bottom).toFixed(2),
        glyph: badge?.querySelector('.bot-status-glyph')?.textContent ?? null,
        sr: badge?.querySelector('.bot-status-text')?.textContent ?? null,
        state: badge?.dataset.statusState ?? null,
        bubble: badge?.dataset.bubbleState ?? null,
        title: badge?.title ?? '',
        // 无边框（作者 2026-12-12 二次打回）：`::after` 不得再画任何环/描边
        ringBorder: after?.borderTopWidth ?? null,
        ringAnim: after?.animationName ?? null,
        glyphAnim: badge?.querySelector('.bot-status-glyph') ? getComputedStyle(badge.querySelector('.bot-status-glyph')).animationName : null,
        spinW: before?.width ?? null,
        spinAnim: before?.animationName ?? null,
        bgRgba: cs ? toRgba(cs.backgroundColor) : null,
        word: row.querySelector('.bot-conv-state-word')?.textContent ?? null,
        wordFw: row.querySelector('.bot-conv-state-word')
          ? getComputedStyle(row.querySelector('.bot-conv-state-word')).fontWeight : null,
        wordFs: row.querySelector('.bot-conv-state-word')
          ? getComputedStyle(row.querySelector('.bot-conv-state-word')).fontSize : null,
        wordRadius: row.querySelector('.bot-conv-state-word')
          ? getComputedStyle(row.querySelector('.bot-conv-state-word')).borderRadius : null,
        wordPad: row.querySelector('.bot-conv-state-word')
          ? getComputedStyle(row.querySelector('.bot-conv-state-word')).padding : null,
        wordBorder: row.querySelector('.bot-conv-state-word')
          ? getComputedStyle(row.querySelector('.bot-conv-state-word')).borderTopWidth : null,
        wordFirst: row.querySelector('.bot-conv-sub-row')?.firstElementChild === row.querySelector('.bot-conv-state-word'),
        topOverflow: (() => {
          const top = row.querySelector('.bot-conv-top');
          return top ? top.scrollWidth - top.clientWidth : 0;
        })(),
      };
    });
    const friendAvatar = document.querySelector('#fm-conversations .fm-conv-row:not(.bot-conv-row) .fm-avatar');
    const friendR = friendAvatar ? friendAvatar.getBoundingClientRect() : null;
    return {
      rows,
      friendAvatar: friendR ? `${Math.round(friendR.width)}x${Math.round(friendR.height)}` : null,
      friendAvatarLeft: friendR ? friendR.left : null,
    };
  }, sids);
}

function assertPlanDRow(rc, label) {
  expect(rc.found, `${label}: row rendered`).toBe(true);
  expect(rc.avatar, `${label}: 40px avatar`).toBe('40x40');
  if (rc.display === 'none') {
    expect(rc.state, `${label}: idle state kept on the badge`).toBe('idle');
    expect(rc.sr, `${label}: sr-only label preserved`).toBe('空闲');
    expect(rc.word, `${label}: idle shows no state word`).toBeNull();
    return;
  }
  expect(rc.size, `${label}: 17px corner badge`).toBe('17x17');
  expect(rc.border, `${label}: borderless badge`).toBe('0px');
  expect(rc.z, `${label}: badge above the avatar`).toBe('2');
  expect(rc.shadow, `${label}: drop shadow`).toMatch(/rgba\(0, 0, 0, .+\) 0px 1px 3px/);
  expect(rc.rightCss, `${label}: right -3px`).toBe('-3px');
  expect(rc.bottomCss, `${label}: bottom -3px`).toBe('-3px');
  expect(rc.anchorRight, `${label}: anchored to the avatar right edge`).toBeGreaterThanOrEqual(1);
  expect(rc.anchorRight, `${label}: anchored to the avatar right edge`).toBeLessThanOrEqual(3.5);
  expect(rc.anchorBottom, `${label}: anchored to the avatar bottom edge`).toBeGreaterThanOrEqual(1);
  expect(rc.anchorBottom, `${label}: anchored to the avatar bottom edge`).toBeLessThanOrEqual(3.5);
  expect(rc.topOverflow, `${label}: top row has no overflow`).toBeLessThanOrEqual(1);
  // 状态词胶囊（方案 C「极淡微圆角标签」，作者 2026-12-12 拍板：小字不加粗）
  expect(rc.word, `${label}: state word present`).toBeTruthy();
  expect(rc.wordFirst, `${label}: state word leads the summary row`).toBe(true);
  expect(rc.wordFw, `${label}: state word weight is 400 (not bold)`).toBe('400');
  expect(rc.wordFs, `${label}: state word font-size`).toBe('10.5px');
  expect(rc.wordRadius, `${label}: state word micro radius`).toBe('5px');
  expect(rc.wordPad, `${label}: state word padding`).toBe('0px 6px');
  expect(rc.wordBorder, `${label}: state word has no border`).toBe('0px');
}

for (const theme of ['light', 'dark']) {
  test(`Desktop (${theme}): plan D corner status badges, 40px avatar parity, unified fresh-green count badges`, async ({ page }) => {
    const scenario = createScenario();
    await boot(page, { mobile: false, theme, scenario });

    await page.locator('#messages-btn').click();
    await page.waitForSelector('.bot-conv-row[data-session-id="bot-sess-spider"] .bot-conv-status');
    await page.waitForSelector('#fm-conversations .fm-conv-row:not(.bot-conv-row) .fm-avatar');
    await page.waitForTimeout(150);

    const sids = ['bot-sess-spider', 'bot-sess-pscube', 'bot-sess-long', 'temp-sess-1'];
    const data = await measureRows(page, sids);
    const bySid = Object.fromEntries(data.rows.map((r) => [r.sid, r]));

    for (const sid of sids) assertPlanDRow(bySid[sid], `desktop ${theme} ${sid}`);
    // 三个 bot 会话在 harness 里都发过 sessionBusy=true ⇒ 工作中（自转缺口环，无文本字形）
    for (const sid of ['bot-sess-spider', 'bot-sess-pscube', 'bot-sess-long']) {
      expect(bySid[sid].state, `${sid}: working`).toBe('working');
      expect(bySid[sid].bubble, `${sid}: bubble class kept`).toBe('s-nebula');
      expect(bySid[sid].glyph, `${sid}: working draws a ring, no glyph`).toBeNull();
      // 缺口环是字形不是角标的框：border-box 11×11（(17-11)/2=3 ⇒ 整数落位、圆心与外圆同心）
      expect(bySid[sid].spinW, `${sid}: spinning gap ring`).toBe('11px');
      expect(bySid[sid].ringBorder, `${sid}: badge has no frame`).toBe('0px');
      expect(bySid[sid].sr, `${sid}: sr-only label`).toBe('工作中');
      expect(bySid[sid].word, `${sid}: state word`).toBe('工作中');
    }
    // 40px 统一：Bot 头像与好友行头像同尺寸、同左缘
    expect(data.friendAvatar, 'friend row avatar is 40px').toBe('40x40');
    for (const sid of sids) {
      expect(bySid[sid].avatarLeft, `${sid}: avatar aligned with the friend row`).toBeCloseTo(data.friendAvatarLeft, 1);
    }

    // 统一 fresh-green 计数角标（保持不变）
    const badgeStyles = await page.evaluate(() => {
      // 只看「节点是否存在」：计数角标的配色不随可见性变化（隐藏态的节点也必须是同款绿），
      // 因此这里不再按 hidden 过滤，丢掉一个节点才算失败。
      const pick = (el) => {
        if (!el) return null;
        const cs = getComputedStyle(el);
        return { bg: cs.backgroundColor, fg: cs.color, tabular: cs.fontVariantNumeric };
      };
      return {
        rowUnread: pick(document.querySelector('.bot-conv-row .fm-row-badge')),
        groupUnread: pick(document.querySelector('.fm-conv-row:not(.bot-conv-row) .fm-row-badge')),
        sidebarMsg: pick(document.querySelector('#messages-badge')),
        sidebarContact: pick(document.querySelector('#contacts-badge')),
        pillBg: pick(document.querySelector('.bot-topbar-pill .bot-pill-badge')),
      };
    });
    for (const [k, st] of Object.entries(badgeStyles)) {
      expect(st, `badge ${k} should be visible`).not.toBeNull();
      expect(st.bg, `badge ${k} bg`).toBe('rgb(7, 193, 96)');
      expect(st.fg, `badge ${k} fg`).toBe('rgb(255, 255, 255)');
      expect(st.tabular, `badge ${k} tabular-nums`).toContain('tabular-nums');
    }

    await page.screenshot({ path: join(evidenceDir, `desktop-${theme}.png`) });
  });

  test(`Mobile 390px (${theme}): plan D corner status badges, 40px avatar parity, unified Dock badge`, async ({ page }) => {
    const scenario = createScenario();
    await boot(page, { mobile: true, theme, scenario });

    await page.waitForSelector('#fm-conversations .bot-conv-row[data-session-id="bot-sess-spider"] .bot-conv-status');
    await page.waitForSelector('#fm-conversations .fm-conv-row:not(.bot-conv-row) .fm-avatar');
    await page.waitForTimeout(150);

    const sids = ['bot-sess-spider', 'bot-sess-pscube', 'bot-sess-long', 'temp-sess-1'];
    const data = await measureRows(page, sids);
    const bySid = Object.fromEntries(data.rows.map((r) => [r.sid, r]));

    for (const sid of sids) assertPlanDRow(bySid[sid], `mobile ${theme} ${sid}`);
    for (const sid of ['bot-sess-spider', 'bot-sess-pscube', 'bot-sess-long']) {
      expect(bySid[sid].state, `${sid}: working`).toBe('working');
      // 缺口环是字形不是角标的框：border-box 11×11（(17-11)/2=3 ⇒ 整数落位、圆心与外圆同心）
      expect(bySid[sid].spinW, `${sid}: spinning gap ring`).toBe('11px');
      expect(bySid[sid].ringBorder, `${sid}: badge has no frame`).toBe('0px');
      expect(bySid[sid].sr, `${sid}: sr-only label`).toBe('工作中');
    }
    expect(data.friendAvatar, 'friend row avatar is 40px').toBe('40x40');
    for (const sid of sids) {
      expect(bySid[sid].avatarLeft, `${sid}: avatar aligned with the friend row`).toBeCloseTo(data.friendAvatarLeft, 1);
    }

    const dock = await page.evaluate(() => {
      const pick = (el) => {
        if (!el) return null;
        const cs = getComputedStyle(el);
        return { bg: cs.backgroundColor, fg: cs.color, tabular: cs.fontVariantNumeric };
      };
      return {
        dock: pick(document.querySelector('#mobile-dock .dock-badge.is-count')),
        row: pick(document.querySelector('#fm-conversations .bot-conv-row .fm-row-badge')),
      };
    });
    expect(dock.dock?.bg).toBe('rgb(7, 193, 96)');
    expect(dock.row?.bg).toBe('rgb(7, 193, 96)');

    await page.screenshot({ path: join(evidenceDir, `mobile-${theme}.png`) });
  });
}
