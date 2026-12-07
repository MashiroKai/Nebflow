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

for (const theme of ['light', 'dark']) {
  test(`Desktop (${theme}): inline Bot status, Bot=Group tag parity, unified fresh-green count badges`, async ({ page }) => {
    const scenario = createScenario();
    await boot(page, { mobile: false, theme, scenario });

    await page.locator('#messages-btn').click();
    await page.waitForSelector('.bot-conv-row[data-session-id="bot-sess-spider"] .bot-conv-status');
    await page.waitForSelector('.fm-conv-row .fm-group-tag');
    await page.waitForTimeout(150);

    const metrics = await page.evaluate(() => {
      const spiderRow = document.querySelector('.bot-conv-row[data-session-id="bot-sess-spider"]');
      const top = spiderRow.querySelector('.bot-conv-top');
      const name = spiderRow.querySelector('.bot-conv-name');
      const botTag = spiderRow.querySelector('.bot-conv-badge');
      const status = spiderRow.querySelector('.bot-conv-status');
      const time = spiderRow.querySelector('.bot-conv-time');
      const bottom = spiderRow.querySelector('.bot-conv-bottom');
      const groupTag = document.querySelector('.fm-conv-row:not(.bot-conv-row) .fm-group-tag');

      const box = (el) => {
        const r = el.getBoundingClientRect();
        return { x: r.x, y: r.y, w: r.width, h: r.height, cy: r.y + r.height / 2, right: r.right, bottom: r.bottom };
      };
      const styleOf = (el) => {
        const cs = getComputedStyle(el);
        return {
          bg: cs.backgroundColor,
          fg: cs.color,
          fs: cs.fontSize,
          radius: cs.borderRadius,
          pt: cs.paddingTop,
          pr: cs.paddingRight,
          pb: cs.paddingBottom,
          pl: cs.paddingLeft,
          tabular: cs.fontVariantNumeric,
          borderWidth: cs.borderTopWidth,
        };
      };

      const badges = {
        rowUnread: document.querySelector('.bot-conv-row .fm-row-badge'),
        groupUnread: document.querySelector('.fm-conv-row:not(.bot-conv-row) .fm-row-badge'),
        sidebarMsg: document.querySelector('#messages-badge'),
        sidebarContact: document.querySelector('#contacts-badge'),
        pillBg: document.querySelector('.bot-topbar-pill .bot-pill-badge'),
      };
      const badgeStyles = {};
      for (const [k, el] of Object.entries(badges)) {
        badgeStyles[k] = el && !el.hidden ? styleOf(el) : null;
      }

      return {
        statusParentIsTop: status.parentElement === top,
        bottomHasStatus: Boolean(bottom.querySelector('.bot-conv-status') || bottom.querySelector('.bot-conv-sub-row')),
        nameBox: box(name),
        botTagBox: box(botTag),
        statusBox: box(status),
        timeBox: box(time),
        botTagStyle: styleOf(botTag),
        statusStyle: styleOf(status),
        statusDotBg: getComputedStyle(status.querySelector('.bot-status-dot')).backgroundColor,
        groupTagStyle: styleOf(groupTag),
        badgeStyles,
        topOverflow: top.scrollWidth - top.clientWidth,
      };
    });

    expect(metrics.statusParentIsTop).toBe(true);
    expect(metrics.bottomHasStatus).toBe(false);
    expect(Math.abs(metrics.statusBox.cy - metrics.botTagBox.cy)).toBeLessThanOrEqual(3);
    expect(metrics.statusBox.x).toBeGreaterThanOrEqual(metrics.botTagBox.right - 1);
    expect(metrics.timeBox.x).toBeGreaterThanOrEqual(metrics.statusBox.right - 1);
    expect(metrics.topOverflow).toBeLessThanOrEqual(1);

    // Bot badge === Group badge === Status chip exact parity
    expect(metrics.botTagStyle).toEqual(metrics.groupTagStyle);
    expect(metrics.statusStyle).toEqual(metrics.groupTagStyle);
    expect(metrics.statusDotBg).toBe(metrics.groupTagStyle.fg);

    // Unified fresh-green count badges
    for (const [k, st] of Object.entries(metrics.badgeStyles)) {
      expect(st, `badge ${k} should be visible`).not.toBeNull();
      expect(st.bg, `badge ${k} bg`).toBe('rgb(7, 193, 96)');
      expect(st.fg, `badge ${k} fg`).toBe('rgb(255, 255, 255)');
      expect(st.tabular, `badge ${k} tabular-nums`).toContain('tabular-nums');
    }

    await page.screenshot({ path: join(evidenceDir, `desktop-${theme}.png`) });
  });

  test(`Mobile 390px (${theme}): inline Bot status zero-overlap, Bot=Group tag parity, unified Dock badge`, async ({ page }) => {
    const scenario = createScenario();
    await boot(page, { mobile: true, theme, scenario });

    await page.waitForSelector('#fm-conversations .bot-conv-row[data-session-id="bot-sess-spider"] .bot-conv-status');
    await page.waitForSelector('#fm-conversations .fm-conv-row .fm-group-tag');
    await page.waitForTimeout(150);

    const metrics = await page.evaluate(() => {
      const rows = Array.from(document.querySelectorAll('#fm-conversations .bot-conv-row[data-session-id]'));
      const rowChecks = rows.map((row) => {
        const top = row.querySelector('.bot-conv-top');
        const name = row.querySelector('.bot-conv-name');
        const botTag = row.querySelector('.bot-conv-badge');
        const status = row.querySelector('.bot-conv-status');
        const time = row.querySelector('.bot-conv-time');
        const rTop = top.getBoundingClientRect();
        const rName = name.getBoundingClientRect();
        const rTag = botTag.getBoundingClientRect();
        const rTime = time ? time.getBoundingClientRect() : null;
        const rStatus = status ? status.getBoundingClientRect() : null;
        return {
          sid: row.dataset.sessionId,
          statusInTop: status ? status.parentElement === top : true,
          sameLineTag: rStatus ? Math.abs((rStatus.y + rStatus.height / 2) - (rTag.y + rTag.height / 2)) <= 3 : true,
          noOverlapTagStatus: rStatus ? rStatus.left >= rTag.right - 1 : true,
          noOverlapStatusTime: (rStatus && rTime) ? rTime.left >= rStatus.right - 1 : true,
          noOverlapNameTag: rTag.left >= rName.right - 1,
          overflow: top.scrollWidth - top.clientWidth,
          rightWithinRow: rTime ? rTime.right <= rTop.right + 1 : true,
        };
      });

      const botTag = document.querySelector('#fm-conversations .bot-conv-row .bot-conv-badge');
      const statusChip = document.querySelector('#fm-conversations .bot-conv-row[data-session-id="bot-sess-spider"] .bot-conv-status');
      const groupTag = document.querySelector('#fm-conversations .fm-conv-row:not(.bot-conv-row) .fm-group-tag');
      const dockBadge = document.querySelector('#mobile-dock .dock-badge.is-count');
      const rowBadge = document.querySelector('#fm-conversations .bot-conv-row .fm-row-badge');
      const pick = (el) => {
        const cs = getComputedStyle(el);
        return { bg: cs.backgroundColor, fg: cs.color, fs: cs.fontSize, radius: cs.borderRadius, borderWidth: cs.borderTopWidth, pt: cs.paddingTop, pr: cs.paddingRight, pb: cs.paddingBottom, pl: cs.paddingLeft };
      };

      return {
        rowChecks,
        botTagStyle: pick(botTag),
        statusStyle: pick(statusChip),
        groupTagStyle: pick(groupTag),
        dockBadgeStyle: dockBadge ? pick(dockBadge) : null,
        rowBadgeStyle: rowBadge ? pick(rowBadge) : null,
      };
    });

    for (const rc of metrics.rowChecks) {
      expect(rc.statusInTop, `${rc.sid} status in top`).toBe(true);
      expect(rc.sameLineTag, `${rc.sid} same line`).toBe(true);
      expect(rc.noOverlapTagStatus, `${rc.sid} tag-status gap`).toBe(true);
      expect(rc.noOverlapStatusTime, `${rc.sid} status-time gap`).toBe(true);
      expect(rc.noOverlapNameTag, `${rc.sid} name-tag gap`).toBe(true);
      expect(rc.overflow, `${rc.sid} top overflow`).toBeLessThanOrEqual(1);
      expect(rc.rightWithinRow, `${rc.sid} time within row`).toBe(true);
    }

    expect(metrics.botTagStyle).toEqual(metrics.groupTagStyle);
    expect(metrics.statusStyle).toEqual(metrics.groupTagStyle);
    expect(metrics.dockBadgeStyle?.bg).toBe('rgb(7, 193, 96)');
    expect(metrics.rowBadgeStyle?.bg).toBe('rgb(7, 193, 96)');

    await page.screenshot({ path: join(evidenceDir, `mobile-${theme}.png`) });
  });
}
