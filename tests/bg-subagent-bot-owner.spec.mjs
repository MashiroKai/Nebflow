import { test, expect } from '@playwright/test';
import { readFileSync } from 'node:fs';
import { join, dirname, extname, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const WEB = join(dirname(fileURLToPath(import.meta.url)), '..', 'src', 'main', 'resources', 'web');
const MIME = {
  '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css',
  '.svg': 'image/svg+xml', '.png': 'image/png', '.ico': 'image/x-icon',
  '.json': 'application/json', '.woff2': 'font/woff2', '.woff': 'font/woff',
  '.ttf': 'font/ttf',
};

const PSCUBE_SID = 'bot-sess-pscube';
const SPIDER_SID = 'bot-sess-bot-default';
const T0 = Date.now();

const BOTS_FIXTURE = [
  {
    id: 'bot-default',
    name: 'Spider',
    sessionId: SPIDER_SID,
    isDefault: true,
    avatar: { color: '#3b82f6', pattern: [] },
    sortOrder: 0,
  },
  {
    id: 'bot-pscube',
    name: 'PsCube',
    sessionId: PSCUBE_SID,
    isDefault: false,
    avatar: { color: '#ec4899', pattern: [] },
    sortOrder: 1,
  },
];

async function installRoutes(page) {
  await page.addInitScript(() => {
    localStorage.setItem('nebflow_token', 'e2e-token');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('stand_sw', '0');
  });
  await page.route('**/*', (route) => {
    const url = new URL(route.request().url());
    let p = decodeURIComponent(url.pathname);
    if (p === '/') p = '/index.html';
    if (p === '/api/bots') {
      return route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ bots: BOTS_FIXTURE }),
      });
    }
    if (p.startsWith('/api/')) {
      return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
    }
    if (p.startsWith('/agents/')) {
      return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
    }
    const file = normalize(join(WEB, p));
    if (!file.startsWith(WEB)) return route.fulfill({ status: 403, body: 'forbidden' });
    try {
      return route.fulfill({
        status: 200,
        contentType: MIME[extname(file)] || 'application/octet-stream',
        body: readFileSync(file),
      });
    } catch {
      return route.fulfill({ status: 404, body: 'nf' });
    }
  });

  await page.routeWebSocket(/\/ws/, (ws) => {
    const sendConfig = () => ws.send(JSON.stringify({
      type: 'configData', config: '{}', configured: true, onboarding: 'done',
    }));
    const sendSessions = () => ws.send(JSON.stringify({
      type: 'sessionList',
      sessions: [
        { id: PSCUBE_SID, name: 'PsCube', agentName: 'PsCube', sessionKind: 'bot', botId: 'bot-pscube' },
        { id: SPIDER_SID, name: 'Spider', agentName: 'Spider', sessionKind: 'bot', botId: 'bot-default' },
      ],
      folders: [],
      activeId: PSCUBE_SID,
    }));
    sendConfig();
    sendSessions();
    ws.onMessage((raw) => {
      let m;
      try { m = JSON.parse(raw); } catch { return; }
      if (m.type === 'getConfig') sendConfig();
      else if (m.type === 'getSessions' || m.type === 'listSessions') sendSessions();
      else if (m.type === 'getHistory') {
        ws.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0 }));
      }
    });
  });
}

async function bootApp(page) {
  await installRoutes(page);
  await page.goto('http://localhost:1/');
  await page.waitForFunction(async (sid) => {
    const s = (await import('/js/state.js')).default;
    const bm = await import('/js/botMode.js');
    return s.activeSessionId === sid && s.ws && s.ws.readyState === 1 && bm.getCachedBots().length >= 2;
  }, PSCUBE_SID, { timeout: 15000 });
  await page.waitForTimeout(250);
}

function inject(page, obj) {
  return page.evaluate(async (o) => {
    const s = (await import('/js/state.js')).default;
    s.ws.onmessage({ data: JSON.stringify(o) });
  }, obj);
}

test.describe('bg-subagent-bot-owner', () => {
  test('desktop: nested subagents inherit PsCube owner badge (snapshot + live fallback) and Spider keeps Spider', async ({ page }) => {
    await page.setViewportSize({ width: 1440, height: 900 });
    await bootApp(page);

    // 1) Snapshot activeAgents with explicit ownerBotId across 3 levels (PsCube) + Spider tree
    await inject(page, {
      type: 'activeAgents',
      agents: [
        {
          sessionId: 'delegate-nebflow-1',
          agentId: 'delegate-nebflow-1',
          agentName: 'PSD与ASIC选型',
          rootSessionId: PSCUBE_SID,
          parentSessionId: PSCUBE_SID,
          kind: 'Delegate',
          status: 'Processing',
          startedAt: T0 - 400_000,
          ownerBotId: 'bot-pscube',
          ownerBotName: 'PsCube',
        },
        {
          sessionId: 'subagent-b56e70',
          agentId: 'subagent-b56e70',
          agentName: 'Verify Intl ASIC Dual-Gate',
          rootSessionId: PSCUBE_SID,
          parentSessionId: 'delegate-nebflow-1',
          kind: 'Subagent',
          status: 'Processing',
          startedAt: T0 - 260_000,
          ownerBotId: 'bot-pscube',
          ownerBotName: 'PsCube',
        },
        {
          sessionId: 'subagent-nested-3',
          agentId: 'subagent-nested-3',
          agentName: 'Deep Leaf Verification',
          rootSessionId: PSCUBE_SID,
          parentSessionId: 'subagent-b56e70',
          kind: 'Subagent',
          status: 'Processing',
          startedAt: T0 - 120_000,
          ownerBotId: 'bot-pscube',
          ownerBotName: 'PsCube',
        },
      ],
    });

    // 2) Also inject live agentStart frames WITHOUT ownerBotId to verify frontend ancestor-chain fallback
    await inject(page, {
      type: 'agentStart',
      sessionId: PSCUBE_SID,
      rootSessionId: PSCUBE_SID,
      agentId: 'delegate-live-1',
      nodeSessionId: 'delegate-live-1',
      parentSessionId: PSCUBE_SID,
      name: 'Live PsCube Delegate',
    });
    await inject(page, {
      type: 'agentStart',
      sessionId: PSCUBE_SID,
      rootSessionId: PSCUBE_SID,
      agentId: 'subagent-live-2',
      nodeSessionId: 'subagent-live-2',
      parentSessionId: 'delegate-live-1',
      name: 'Live Nested Subagent',
    });

    await page.evaluate(async () => {
      const dd = document.getElementById('bg-dropdown');
      if (dd) dd.classList.remove('hidden');
      const bg = await import('/js/main/bgAgents.js');
      bg.renderBgAgentDropdown();
    });
    await page.waitForSelector('#bg-dropdown:not(.hidden) .bg-task-row', { timeout: 8000 });
    await page.waitForTimeout(200);

    const rows = page.locator('#bg-dropdown .bg-task-row');
    await expect(rows).toHaveCount(5);

    for (const title of [
      'PSD与ASIC选型',
      'Verify Intl ASIC Dual-Gate',
      'Deep Leaf Verification',
      'Live PsCube Delegate',
      'Live Nested Subagent',
    ]) {
      const row = page.locator('#bg-dropdown .bg-task-row', { hasText: title }).first();
      await expect(row.locator('.bg-task-bot-name')).toHaveText('PsCube');
    }

    // Switch to Spider session and verify Spider tree shows Spider
    await inject(page, {
      type: 'activeAgents',
      agents: [
        {
          sessionId: 'delegate-spider-1',
          agentId: 'delegate-spider-1',
          agentName: 'Spider Task',
          rootSessionId: SPIDER_SID,
          parentSessionId: SPIDER_SID,
          kind: 'Delegate',
          status: 'Processing',
          startedAt: T0 - 60_000,
          ownerBotId: 'bot-default',
          ownerBotName: 'Spider',
        },
        {
          sessionId: 'subagent-spider-2',
          agentId: 'subagent-spider-2',
          agentName: 'Spider Child Subagent',
          rootSessionId: SPIDER_SID,
          parentSessionId: 'delegate-spider-1',
          kind: 'Subagent',
          status: 'Processing',
          startedAt: T0 - 30_000,
          ownerBotId: 'bot-default',
          ownerBotName: 'Spider',
        },
      ],
    });
    await page.evaluate(async (sid) => {
      const cv = await import('/js/chatView.js');
      const bg = await import('/js/main/bgAgents.js');
      if (cv.activeView) cv.activeView.sessionId = sid;
      bg.renderBgAgentDropdown();
    }, SPIDER_SID);
    await page.waitForTimeout(150);

    const spiderChildRow = page.locator('#bg-dropdown .bg-task-row', { hasText: 'Spider Child Subagent' }).first();
    await expect(spiderChildRow.locator('.bg-task-bot-name')).toHaveText('Spider');
  });

  test('mobile (390x844): nested subagent renders PsCube owner badge without overflow', async ({ page }) => {
    await page.setViewportSize({ width: 390, height: 844 });
    await bootApp(page);

    await inject(page, {
      type: 'activeAgents',
      agents: [
        {
          sessionId: 'delegate-nebflow-1',
          agentId: 'delegate-nebflow-1',
          agentName: 'PSD与ASIC选型',
          rootSessionId: PSCUBE_SID,
          parentSessionId: PSCUBE_SID,
          kind: 'Delegate',
          status: 'Processing',
          startedAt: T0 - 400_000,
          ownerBotId: 'bot-pscube',
          ownerBotName: 'PsCube',
        },
        {
          sessionId: 'subagent-b56e70',
          agentId: 'subagent-b56e70',
          agentName: 'Verify Intl ASIC Dual-Gate',
          rootSessionId: PSCUBE_SID,
          parentSessionId: 'delegate-nebflow-1',
          kind: 'Subagent',
          status: 'Processing',
          startedAt: T0 - 260_000,
          ownerBotId: 'bot-pscube',
          ownerBotName: 'PsCube',
        },
      ],
    });

    // Open mobile Background Tasks page
    await page.evaluate(async () => {
      const nav = await import('/js/mobile/navController.js');
      if (typeof nav.pushPage === 'function') nav.pushPage('background');
      const bg = await import('/js/main/bgAgents.js');
      bg.renderBgAgentDropdown();
    });
    await page.waitForSelector('#bg-dropdown .bg-task-row', { timeout: 8000 });
    await page.waitForTimeout(200);

    const headRow = page.locator('#bg-dropdown .bg-task-row', { hasText: 'PSD与ASIC选型' }).first();
    const childRow = page.locator('#bg-dropdown .bg-task-row', { hasText: 'Verify Intl ASIC Dual-Gate' }).first();
    await expect(headRow.locator('.bg-task-bot-name')).toHaveText('PsCube');
    await expect(childRow.locator('.bg-task-bot-name')).toHaveText('PsCube');

    // Verify no horizontal overflow on child row and badge fits inside row
    const overflow = await childRow.evaluate((el) => {
      const rowRect = el.getBoundingClientRect();
      const badge = el.querySelector('.bg-task-bot');
      const badgeRect = badge ? badge.getBoundingClientRect() : null;
      return {
        scrollW: el.scrollWidth,
        clientW: el.clientWidth,
        badgeInside: badgeRect ? (badgeRect.right <= rowRect.right + 1 && badgeRect.left >= rowRect.left - 1) : false,
      };
    });
    expect(overflow.scrollW).toBeLessThanOrEqual(overflow.clientW + 1);
    expect(overflow.badgeInside).toBe(true);
  });
});
