// fm-history-sparse-pagination.spec.mjs — Regression test for fm (friend/group)
// conversation history pagination across sparse >4000 global ID gaps.
//
// Run: node tests/fm-history-sparse-pagination.spec.mjs
// Exit code 0 = all assertions pass.

import { chromium } from 'playwright';
import { readFileSync } from 'node:fs';
import { join, dirname, extname, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const WEB = process.env.WEB_ROOT
  ? normalize(process.env.WEB_ROOT)
  : join(HERE, '..', 'src', 'main', 'resources', 'web');

const MIME = {
  '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css',
  '.svg': 'image/svg+xml', '.png': 'image/png', '.ico': 'image/x-icon',
  '.json': 'application/json', '.woff2': 'font/woff2', '.woff': 'font/woff', '.ttf': 'font/ttf',
};

let failures = 0;
function ok(name, cond, extra = '') {
  if (!cond) failures++;
  console.log(`${cond ? 'PASS' : 'FAIL'}  ${name}${extra ? ' — ' + extra : ''}`);
}

async function run() {
  const browser = await chromium.launch({ headless: true });
  try {
    const context = await browser.newContext({ viewport: { width: 1280, height: 800 } });
    const page = await context.newPage();

    const conv = {
      conversationId: 'c-sparse',
      kind: 'dm',
      friend: { userId: 'u-alice', neblinkId: 'nb-alice', name: 'Alice', avatarUrl: null },
      lastMessage: { id: 10200, senderId: 'u-alice', kind: 'text', body: 'recent-msg-200', createdAt: 1700010200000 },
      unreadCount: 0,
    };
    const sparseMsgs = [
      { id: 1, conversationId: 'c-sparse', senderId: 'u-alice', kind: 'text', body: 'oldest-msg-1', createdAt: 1700000001000 },
      { id: 2, conversationId: 'c-sparse', senderId: 'u-alice', kind: 'text', body: 'oldest-msg-2', createdAt: 1700000002000 },
      { id: 3, conversationId: 'c-sparse', senderId: 'u-alice', kind: 'text', body: 'oldest-msg-3', createdAt: 1700000003000 },
      ...Array.from({ length: 200 }, (_, i) => ({
        id: 10001 + i,
        conversationId: 'c-sparse',
        senderId: 'u-alice',
        kind: 'text',
        body: `recent-msg-${i + 1}`,
        createdAt: 1700010001000 + i * 1000,
      })),
    ];
    const mockSeed = {
      self: { userId: 'kai-1', neblinkId: 'nb-kai', name: 'Kai', avatarUrl: '' },
      friends: [{ userId: 'u-alice', neblinkId: 'nb-alice', name: 'Alice', avatarUrl: '', since: 1700000000000 }],
      incoming: [],
      outgoing: [],
      conversations: [conv],
      messages: { 'c-sparse': sparseMsgs },
      groups: [],
      groupInvites: [],
      groupMembers: {},
    };

    await page.addInitScript(({ seedJson }) => {
      localStorage.setItem('nebflow_token', 'e2e-token');
      localStorage.setItem('neblink_token', 'e2e-token');
      localStorage.setItem('nebflow_locale', 'zh-CN');
      localStorage.setItem('neblink_locale', 'zh-CN');
      localStorage.setItem('fm_api_mock', '1');
      localStorage.setItem('fm_api_mock_seed', seedJson);
      localStorage.setItem('fm_api_mock_delay', '0');
      localStorage.setItem('stand_sw', '0');
    }, { seedJson: JSON.stringify(mockSeed) });

    await page.route('**/*', async (route) => {
      const url = new URL(route.request().url());
      let p = decodeURIComponent(url.pathname);
      if (p === '/') p = '/index.html';
      if (p.startsWith('/api/')) {
        if (p === '/api/neblink/status') {
          return route.fulfill({
            status: 200,
            contentType: 'application/json',
            body: JSON.stringify({ loggedIn: true, userId: 'kai-1', device: { id: 'dev-1', displayName: 'Kai' }, peers: [] }),
          });
        }
        if (p === '/api/sessions') {
          return route.fulfill({
            status: 200,
            contentType: 'application/json',
            body: JSON.stringify({ sessions: [{ id: 's-1', name: 'Main', agentName: 'Main' }], activeId: 's-1' }),
          });
        }
        return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
      }
      const file = normalize(join(WEB, p));
      if (!file.startsWith(WEB)) return route.fulfill({ status: 403, body: 'forbidden' });
      try {
        const body = readFileSync(file);
        return route.fulfill({ status: 200, contentType: MIME[extname(file)] || 'application/octet-stream', body });
      } catch {
        return route.fulfill({ status: 404, body: 'not found' });
      }
    });

    await page.routeWebSocket(/\/ws/, (ws) => {
      ws.send(JSON.stringify({ type: 'configData', config: '{"features":{"friends":true}}', configured: true, onboarding: 'done', models: [], defaults: {} }));
      ws.send(JSON.stringify({ type: 'sessionList', sessions: [{ id: 's-1', name: 'Main', agentName: 'Main' }], folders: [], activeId: 's-1' }));
      ws.onMessage((raw) => {
        try {
          const m = JSON.parse(raw);
          if (m.type === 'ping') ws.send(JSON.stringify({ type: 'pong' }));
          else if (m.type === 'getHistory') {
            ws.send(JSON.stringify({ type: 'historyPage', status: 'ok', sessionId: m.sessionId, messages: [], total: 0, offset: 0, hasMore: false, requestId: m.requestId }));
          }
        } catch {}
      });
    });

    await page.goto('http://127.0.0.1/');
    await page.waitForSelector('#messages-btn', { state: 'visible', timeout: 15000 });
    await page.click('#messages-btn');
    await page.waitForSelector('#fm-conversations .fm-conv-row[data-conversation-id="c-sparse"]', { state: 'visible', timeout: 15000 });
    await page.click('#fm-conversations .fm-conv-row[data-conversation-id="c-sparse"]');
    await page.waitForSelector('.fm-load-more', { state: 'visible', timeout: 10000 });
    ok('FM1: load-more button visible across >4000 ID sparse gap', true);

    await page.click('.fm-load-more');
    await page.waitForFunction(() => {
      const flow = document.querySelector('.fm-flow');
      return flow && (flow.textContent || '').includes('oldest-msg-1');
    }, null, { timeout: 10000 });

    const afterLoad = await page.evaluate(() => {
      const flow = document.querySelector('.fm-flow');
      return {
        hasOldest1: (flow?.textContent || '').includes('oldest-msg-1'),
        hasOldest3: (flow?.textContent || '').includes('oldest-msg-3'),
        loadMoreStillPresent: !!flow?.querySelector('.fm-load-more-row'),
      };
    });
    ok('FM2: loaded older messages across >4000 ID gap', afterLoad.hasOldest1 && afterLoad.hasOldest3);
    ok('FM3: load-more button removed only after true start reached', !afterLoad.loadMoreStillPresent);

    await context.close();
  } finally {
    await browser.close();
  }
  process.exit(failures > 0 ? 1 : 0);
}

run().catch((err) => {
  console.error(err);
  process.exit(1);
});
