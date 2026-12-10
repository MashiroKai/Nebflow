import { test, expect } from '@playwright/test';
import { mkdirSync, readFileSync } from 'node:fs';
import { dirname, extname, join, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const rootDir = join(dirname(fileURLToPath(import.meta.url)), '..');
const web = join(rootDir, 'src', 'main', 'resources', 'web');
const evidenceDir = 'D:/stand/stand/.stand/tmp/fix-bot-session-switch-stale-messages-20261210/evidence';

const mime = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.json': 'application/json; charset=utf-8',
};

function makeFingerprint(msgs, total, offset) {
  const pageLen = msgs.length;
  const lastMsg = pageLen ? msgs[pageLen - 1] : null;
  return {
    total,
    offset,
    pageLen,
    last: pageLen === 0 ? -1 : offset + pageLen - 1,
    lastAt: lastMsg ? (lastMsg.timestamp || 0) : 0,
  };
}

function negotiateHistory(sessionId, fullMsgs, limit, knownFingerprint, requestId) {
  const total = fullMsgs.length;
  const effectiveLimit = typeof limit === 'number' && limit > 0 ? limit : 50;
  const offset = Math.max(0, total - effectiveLimit);
  const slice = fullMsgs.slice(offset);
  const hasMore = offset > 0;
  const fp = makeFingerprint(slice, total, offset);

  if (knownFingerprint) {
    if (JSON.stringify(knownFingerprint) === JSON.stringify(fp)) {
      return {
        type: 'historyPage',
        status: 'ok',
        sessionId,
        unchanged: true,
        total,
        offset,
        hasMore,
        pageFingerprint: fp,
        ...(requestId ? { requestId } : {}),
      };
    }
    const knownTotal = knownFingerprint.total ?? -1;
    const knownLastAt = knownFingerprint.lastAt ?? -1;
    const delta = total - knownTotal;
    if (knownTotal > 0 && delta > 0 && delta < effectiveLimit && slice.length > delta && offset + slice.length === total) {
      const prevTail = slice[slice.length - 1 - delta];
      if ((prevTail?.timestamp || 0) === knownLastAt) {
        return {
          type: 'historyPage',
          status: 'ok',
          sessionId,
          appendDelta: true,
          messages: slice.slice(-delta),
          total,
          offset: total - delta,
          hasMore,
          pageFingerprint: fp,
          ...(requestId ? { requestId } : {}),
        };
      }
    }
  }

  return {
    type: 'historyPage',
    status: 'ok',
    sessionId,
    messages: slice,
    total,
    offset,
    hasMore,
    pageFingerprint: fp,
    ...(requestId ? { requestId } : {}),
  };
}

async function bootApp(page, { viewport, theme = 'light', staleCacheForBotC = null, simulatePrefetchRaceForC = false } = {}) {
  await page.setViewportSize(viewport);
  const conv = {
    conversationId: 'c-dm',
    kind: 'dm',
    friend: { userId: 'u-friend', neblinkId: 'nb-friend', name: '林知夏', avatarUrl: null },
    lastMessage: { id: 'm-1', senderId: 'u-friend', kind: 'text', body: '在吗', createdAt: new Date(Date.now() - 60000).toISOString() },
    unreadCount: 0,
  };
  const mockSeed = {
    self: { userId: 'kai-1', neblinkId: 'nb-kai', name: 'Kai', avatarUrl: '' },
    friends: [{ userId: 'u-friend', neblinkId: 'nb-friend', name: '林知夏', avatarUrl: '', since: Date.now() - 86400e3 }],
    incoming: [],
    outgoing: [],
    conversations: [conv],
    messages: {
      [conv.conversationId]: [
        { id: 'm-1', conversationId: 'c-dm', senderId: 'u-friend', kind: 'text', body: '在吗', createdAt: new Date(Date.now() - 60000).toISOString() },
      ],
    },
    groups: [],
    groupInvites: [],
    groupMembers: {},
  };

  await page.addInitScript(({ seedJson, isMobile, themeVal, staleC }) => {
    localStorage.setItem('nebflow_token', 'test');
    localStorage.setItem('neblink_token', 'test');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('neblink_locale', 'zh-CN');
    localStorage.setItem('fm_api_mock', '1');
    localStorage.setItem('fm_api_mock_seed', seedJson);
    localStorage.setItem('fm_api_mock_delay', '0');
    localStorage.setItem('stand_sw', '0');
    localStorage.setItem('nebflow_theme', themeVal);
    localStorage.removeItem('session_unread_counts');
    if (staleC) {
      localStorage.setItem('nfSessionHistCacheV1', JSON.stringify({
        entries: {
          'bot-sess-bot-c': staleC,
        },
        order: ['bot-sess-bot-c'],
      }));
    } else {
      localStorage.removeItem('nfSessionHistCacheV1');
    }
    if (isMobile) localStorage.setItem('nebflow_mobile_force', '1');
    else localStorage.removeItem('nebflow_mobile_force');
  }, {
    seedJson: JSON.stringify(mockSeed),
    isMobile: viewport.width <= 480,
    themeVal: theme,
    staleC: staleCacheForBotC,
  });

  const bots = [
    {
      id: 'bot-a',
      name: 'Bot Alpha',
      intro: '主助手',
      sessionId: 'bot-sess-bot-a',
      avatar: { color: '#10b981', pattern: [] },
      avatarUrl: null,
      isDefault: true,
      projectIds: [],
      plugins: [],
      updatedAt: 1700000000000,
    },
    {
      id: 'bot-b',
      name: 'Bot Beta',
      intro: '副助手',
      sessionId: 'bot-sess-bot-b',
      avatar: { color: '#3b82f6', pattern: [] },
      avatarUrl: null,
      isDefault: false,
      projectIds: [],
      plugins: [],
      updatedAt: 1700000000000,
    },
    {
      id: 'bot-c',
      name: 'Bot Gamma',
      intro: '缓存助手',
      sessionId: 'bot-sess-bot-c',
      avatar: { color: '#8b5cf6', pattern: [] },
      avatarUrl: null,
      isDefault: false,
      projectIds: [],
      plugins: [],
      updatedAt: 1700000000000,
    },
  ];
  const sessions = bots.map((b) => ({
    id: b.sessionId,
    name: b.name,
    sessionKind: 'bot',
    botId: b.id,
    createdAt: 1700000000000,
    updatedAt: 1700000000000,
    lastMessageAt: 1700000000000,
    lastPreview: '你好',
  }));

  const histories = {
    'bot-sess-bot-a': [
      ...Array.from({ length: 12 }, (_, idx) => ([
        { type: 'user', text: `历史提问 ${idx + 1}`, timestamp: 1700000000000 + idx * 2000 },
        { type: 'ai', text: `历史回答 ${idx + 1}：` + '这是一段用于撑开滚动区高度的旧消息内容。'.repeat(4), timestamp: 1700000000000 + idx * 2000 + 1000 },
      ])).flat(),
      { type: 'ai', text: '旧消息 M1：请确认是否看到最新更新', timestamp: 1700000050000 },
    ],
    'bot-sess-bot-b': [
      { type: 'user', text: '你好 Bot B', timestamp: 1700000010000 },
      { type: 'ai', text: 'Bot B 已就绪', timestamp: 1700000011000 },
    ],
    'bot-sess-bot-c': [
      { type: 'user', text: '旧缓存问题 C', timestamp: 1700000020000 },
      { type: 'ai', text: '本地旧缓存消息 M_old_cached', timestamp: 1700000021000 },
      { type: 'user', text: '后台新问题 C', timestamp: 1700000090000 },
      { type: 'ai', text: '服务端最新消息 M_new', timestamp: 1700000091000 },
    ],
  };

  let activeWs = null;
  let injectedRaceForC = false;

  await page.routeWebSocket(/\/ws/, (ws) => {
    activeWs = ws;
    const sendConfig = () => ws.send(JSON.stringify({
      type: 'configData', config: '{"features":{"friends":true}}', configured: true, onboarding: 'done', models: [], defaults: {},
    }));
    const sendSessions = () => ws.send(JSON.stringify({
      type: 'sessionList', activeId: bots[0].sessionId, sessions, folders: [],
    }));
    ws.onMessage((raw) => {
      try {
        const msg = JSON.parse(String(raw));
        if (msg.type === 'getConfig') sendConfig();
        else if (msg.type === 'getSessions' || msg.type === 'listSessions') sendSessions();
        else if (msg.type === 'getPendingAsks') {
          ws.send(JSON.stringify({ type: 'pendingAsksSnapshot', asks: [], covers: ['askUser', 'askPermission'] }));
        } else if ((msg.type === 'getHistory' || msg.type === 'subscribeSession') && typeof msg.beforeIndex !== 'number') {
          const full = histories[msg.sessionId] || [];
          if (simulatePrefetchRaceForC && !injectedRaceForC && msg.sessionId === 'bot-sess-bot-c' && msg.requestId && !String(msg.requestId).startsWith('prefetch-')) {
            injectedRaceForC = true;
            // Inject an untracked stale unchanged frame right before the real tracked response
            ws.send(JSON.stringify({
              type: 'historyPage',
              status: 'ok',
              sessionId: 'bot-sess-bot-c',
              unchanged: true,
              total: 2,
              offset: 0,
              hasMore: false,
            }));
          }
          const resp = negotiateHistory(msg.sessionId, full, msg.limit, msg.knownFingerprint, msg.requestId);
          ws.send(JSON.stringify(resp));
        }
      } catch (_) {}
    });
    ws.send(JSON.stringify({ type: 'serverConfig', version: 'test', thinkMode: 'medium', thinking: 'medium' }));
    sendConfig();
    sendSessions();
  });

  await page.route('**/*', async (route) => {
    const url = new URL(route.request().url());
    const p = decodeURIComponent(url.pathname);
    if (p === '/api/neblink/status') {
      return route.fulfill({
        json: { loggedIn: true, userId: 'kai-1', device: { id: 'dev-1', displayName: 'Kai' }, peers: [] },
      });
    }
    if (p === '/api/bots') return route.fulfill({ json: { bots } });
    if (p === '/api/sessions') return route.fulfill({ json: { sessions } });
    if (p === '/api/conversations') return route.fulfill({ json: { conversations: [conv] } });
    if (p === '/api/friends') {
      return route.fulfill({ json: { friends: [{ userId: 'u-friend', neblinkId: 'nb-friend', name: '林知夏', avatarUrl: null }] } });
    }
    if (p === '/api/groups') return route.fulfill({ json: { groups: [], pendingInvites: [] } });
    if (p === `/api/conversations/${conv.conversationId}/messages`) {
      return route.fulfill({ json: { messages: mockSeed.messages[conv.conversationId], hasMore: false } });
    }
    if (p.startsWith('/api/')) return route.fulfill({ json: {} });

    const rel = p === '/' ? 'index.html' : p.replace(/^\/+/, '');
    const file = normalize(join(web, rel));
    if (!file.startsWith(web)) return route.fulfill({ status: 403, body: '' });
    try {
      const body = readFileSync(file);
      return route.fulfill({ status: 200, contentType: mime[extname(file)] || 'application/octet-stream', body });
    } catch {
      return route.fulfill({ status: 404, body: '' });
    }
  });

  await page.goto('http://127.0.0.1/');
  await page.waitForSelector('#chat .row', { timeout: 15000 });
  await page.waitForTimeout(350);

  return { histories };
}

async function openMessagesPanel(page, isMobile) {
  if (isMobile) {
    await page.evaluate(() => {
      const dock = document.querySelector('#mobile-dock .dock-key[data-dock="messages"]');
      if (dock) dock.click();
    });
  } else {
    await page.waitForSelector('#messages-btn', { state: 'visible', timeout: 15000 });
    const panelVisible = await page.evaluate(() => {
      const p = document.getElementById('panel-messages');
      return !!(p && p.offsetParent !== null);
    });
    if (!panelVisible) await page.click('#messages-btn');
  }
  await page.waitForSelector('#fm-conversations .bot-conv-row', { state: 'visible', timeout: 15000 });
}

async function clickBotRowOnce(page, isMobile, sessionId) {
  await openMessagesPanel(page, isMobile);
  await page.click(`#fm-conversations .bot-conv-row[data-session-id="${sessionId}"]`);
}

mkdirSync(evidenceDir, { recursive: true });

for (const profile of [
  { tag: 'desktop-light', viewport: { width: 1440, height: 900 }, theme: 'light', isMobile: false },
  { tag: 'desktop-dark', viewport: { width: 1440, height: 900 }, theme: 'dark', isMobile: false },
  { tag: 'mobile-light', viewport: { width: 390, height: 844 }, theme: 'light', isMobile: true },
]) {
  test(`[${profile.tag}] single-click bot switch immediately renders & scrolls to new messages (appendDelta + stale localStorage)`, async ({ page }) => {
    const staleBotCMsgs = [
      { type: 'user', text: '旧缓存问题 C', timestamp: 1700000020000 },
      { type: 'ai', text: '本地旧缓存消息 M_old_cached', timestamp: 1700000021000 },
    ];
    const staleCacheForBotC = {
      sessionId: 'bot-sess-bot-c',
      messages: staleBotCMsgs,
      total: 2,
      offset: 0,
      hasMore: false,
      pageFingerprint: makeFingerprint(staleBotCMsgs, 2, 0),
      updatedAt: 1700000021000,
    };

    const { histories } = await bootApp(page, {
      viewport: profile.viewport,
      theme: profile.theme,
      staleCacheForBotC,
      simulatePrefetchRaceForC: true,
    });

    // Scenario 1: Open Bot A (sees M1) -> switch to Bot B -> server adds M2, M3 -> single click back to Bot A
    await expect(page.locator('#chat')).toContainText('旧消息 M1：请确认是否看到最新更新');

    await clickBotRowOnce(page, profile.isMobile, 'bot-sess-bot-b');
    await expect(page.locator('#chat')).toContainText('Bot B 已就绪', { timeout: 8000 });

    // Backend appends M2, M3 while user is on Bot B
    histories['bot-sess-bot-a'].push(
      { type: 'user', text: '后台新增消息 M2：请汇报状态', timestamp: 1700000080000 },
      { type: 'ai', text: '后台新增回复 M3：最新状态已同步到位', timestamp: 1700000081000 },
    );

    // Single click back to Bot A
    await clickBotRowOnce(page, profile.isMobile, 'bot-sess-bot-a');
    await expect(page.locator('#chat')).toContainText('后台新增消息 M2：请汇报状态', { timeout: 8000 });
    await expect(page.locator('#chat')).toContainText('后台新增回复 M3：最新状态已同步到位', { timeout: 8000 });
    await page.waitForTimeout(250);

    // Verify no duplicate bubbles and M3 is visible in #chat viewport
    const s1Metrics = await page.evaluate(() => {
      const chat = document.getElementById('chat');
      const texts = [...chat.querySelectorAll('.row')].map((r) => r.textContent || '');
      const m1Count = texts.filter((t) => t.includes('旧消息 M1：请确认是否看到最新更新')).length;
      const m2Count = texts.filter((t) => t.includes('后台新增消息 M2：请汇报状态')).length;
      const m3Count = texts.filter((t) => t.includes('后台新增回复 M3：最新状态已同步到位')).length;
      const m3El = [...chat.querySelectorAll('.row')].find((r) => (r.textContent || '').includes('后台新增回复 M3：最新状态已同步到位'));
      const chatRect = chat.getBoundingClientRect();
      const m3Rect = m3El ? m3El.getBoundingClientRect() : null;
      return {
        m1Count,
        m2Count,
        m3Count,
        m3VisibleInChat: !!(m3Rect && m3Rect.bottom <= chatRect.bottom + 4 && m3Rect.top >= chatRect.top - 4),
      };
    });
    expect(s1Metrics.m1Count).toBe(1);
    expect(s1Metrics.m2Count).toBe(1);
    expect(s1Metrics.m3Count).toBe(1);
    expect(s1Metrics.m3VisibleInChat).toBe(true);

    await page.screenshot({ path: `${evidenceDir}/${profile.tag}-scenario1-single-click.png` });

    // Scenario 2: Single click into Bot C from stale localStorage cache + prefetch race -> M_new immediately visible
    await clickBotRowOnce(page, profile.isMobile, 'bot-sess-bot-c');
    await expect(page.locator('#chat')).toContainText('服务端最新消息 M_new', { timeout: 8000 });
    await page.waitForTimeout(250);

    const s2Metrics = await page.evaluate(() => {
      const chat = document.getElementById('chat');
      const texts = [...chat.querySelectorAll('.row')].map((r) => r.textContent || '');
      return {
        oldCount: texts.filter((t) => t.includes('本地旧缓存消息 M_old_cached')).length,
        newCount: texts.filter((t) => t.includes('服务端最新消息 M_new')).length,
      };
    });
    expect(s2Metrics.oldCount).toBe(1);
    expect(s2Metrics.newCount).toBe(1);

    await page.screenshot({ path: `${evidenceDir}/${profile.tag}-scenario2-local-cache.png` });
  });
}
