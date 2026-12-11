// local-no-reload-on-neblink-reconnect.spec.mjs
// Playwright E2E regression test:
//   When the user is on a local direct console (http://127.0.0.1:<port>),
//   NebLink disconnect -> reconnect (peerListChanged + /api/neblink/status
//   relay.available true -> false -> true) MUST NOT trigger location.reload(),
//   MUST NOT destroy/rebuild #chat DOM, and MUST preserve #msg-input draft and scrollTop.

import { chromium } from 'playwright';
import { createServer } from 'node:http';
import { readFile } from 'node:fs/promises';
import { join, dirname, extname } from 'node:path';
import { fileURLToPath } from 'node:url';
import { WebSocketServer } from 'ws';

const ROOT = join(dirname(fileURLToPath(import.meta.url)), '..');
const WEB = join(ROOT, 'src', 'main', 'resources', 'web');

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.ico': 'image/x-icon',
  '.json': 'application/json',
};

let failures = 0;
function ok(name, cond, extra = '') {
  console.log(`${cond ? 'PASS' : 'FAIL'}  ${name}${extra ? '  — ' + extra : ''}`);
  if (!cond) failures++;
}
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

let relayAvailable = true;
let peerOnline = true;
let statusFetches = 0;
let wsClient = null;

const server = createServer(async (req, res) => {
  const url = new URL(req.url, 'http://127.0.0.1');
  const p = decodeURIComponent(url.pathname);
  if (p === '/api/nf-authcheck') {
    res.writeHead(204, { 'x-stand-credential': 'session' });
    res.end();
    return;
  }
  if (p === '/api/nf-asset-stamp') {
    res.writeHead(200, { 'Content-Type': 'application/json' });
    res.end(JSON.stringify({ stamp: 'test-stamp-v1' }));
    return;
  }
  if (p === '/api/neblink/status') {
    statusFetches++;
    res.writeHead(200, { 'Content-Type': 'application/json' });
    res.end(JSON.stringify({
      loggedIn: true,
      enrollIsolated: true,
      relay: { available: relayAvailable, authRejected: false },
      device: { id: 'dev-local-win', name: 'DESKTOP-LOCAL', platform: 'windows' },
      peers: [
        {
          deviceId: 'dev-remote-mac',
          deviceName: 'RemoteMac',
          platform: 'macos',
          online: peerOnline,
          directOnline: false,
          relayAvailable,
        },
      ],
    }));
    return;
  }
  if (p === '/api/neblink/nearpath') {
    res.writeHead(200, { 'Content-Type': 'application/json' });
    res.end(JSON.stringify({ enrolled: false, port: 0, lanAddresses: [] }));
    return;
  }
  if (p.startsWith('/api/')) {
    res.writeHead(200, { 'Content-Type': 'application/json' });
    res.end(JSON.stringify({ ok: true, sessions: [], items: [], friends: [], groups: [], conversations: [] }));
    return;
  }
  try {
    const file = p === '/' ? 'index.html' : p;
    const body = await readFile(join(WEB, file));
    res.writeHead(200, { 'Content-Type': MIME[extname(file)] || 'application/octet-stream' });
    res.end(body);
  } catch {
    res.writeHead(404);
    res.end('not found');
  }
});

const wss = new WebSocketServer({ server, path: '/ws' });
wss.on('connection', (ws) => {
  wsClient = ws;
  ws.send(JSON.stringify({
    type: 'serverConfig',
    selfDevice: { id: 'dev-local-win', name: 'DESKTOP-LOCAL' },
    activeSessionId: 'local-session-1',
  }));
  ws.send(JSON.stringify({
    type: 'sessionList',
    sessions: [{ id: 'local-session-1', title: 'Local Session', updatedAt: Date.now() }],
    activeSessionId: 'local-session-1',
  }));
  ws.on('message', (raw) => {
    try {
      const msg = JSON.parse(String(raw));
      if (msg.type === 'ping') {
        ws.send(JSON.stringify({ type: 'pong', ts: msg.ts }));
      } else if (msg.type === 'getHistory') {
        ws.send(JSON.stringify({
          type: 'historyPage',
          sessionId: msg.sessionId || 'local-session-1',
          messages: [],
          total: 0,
          offset: 0,
          hasMore: false,
          pageFingerprint: { total: 0, offset: 0, last: -1, lastAt: 0 },
        }));
      }
    } catch { /* ignore */ }
  });
});

await new Promise((r) => server.listen(0, '127.0.0.1', r));
const port = server.address().port;
const BASE = `http://127.0.0.1:${port}`;

const browser = await chromium.launch();
const page = await browser.newPage();
const pageErrors = [];
page.on('pageerror', (e) => pageErrors.push(String(e.message || e).slice(0, 200)));

let frameNavigationsAfterLoad = 0;
let loaded = false;
page.on('framenavigated', (frame) => {
  if (loaded && frame === page.mainFrame()) frameNavigationsAfterLoad++;
});

await page.goto(`${BASE}/?nfsw=0`, { waitUntil: 'load' });
await page.waitForSelector('#chat', { state: 'visible', timeout: 15000 });
await page.waitForSelector('#input', { state: 'visible', timeout: 15000 });
for (let i = 0; i < 40 && (!wsClient || statusFetches === 0); i++) await sleep(100);
loaded = true;

// Seed chat DOM with a sentinel node + scrollable height, set scrollTop, and type draft
const setup = await page.evaluate(() => {
  window.__testBeforeUnloadCount = 0;
  window.addEventListener('beforeunload', () => { window.__testBeforeUnloadCount++; });

  const chat = document.getElementById('chat');
  const sentinel = document.createElement('div');
  sentinel.className = 'msg assistant';
  sentinel.dataset.testSentinel = 'keep-me';
  sentinel.style.height = '1800px';
  sentinel.style.minHeight = '1800px';
  sentinel.style.flexShrink = '0';
  sentinel.textContent = 'Local conversation content';
  chat.appendChild(sentinel);
  window.__testSentinelRef = sentinel;
  if (chat.scrollHeight <= chat.clientHeight || getComputedStyle(chat).overflowY === 'visible') {
    chat.style.height = '300px';
    chat.style.maxHeight = '300px';
    chat.style.overflowY = 'auto';
  }

  chat.scrollTop = 120;
  const input = document.getElementById('input');
  input.value = 'unsent local draft';
  input.dispatchEvent(new Event('input', { bubbles: true }));
  return { scrollTop: chat.scrollTop, draft: input.value };
});

ok('initial local state setup', setup.draft === 'unsent local draft' && setup.scrollTop > 0, JSON.stringify(setup));

const beforeDisconnectFetches = statusFetches;

// 1) Simulate NebLink disconnect
relayAvailable = false;
peerOnline = false;
wsClient.send(JSON.stringify({ type: 'peerListChanged' }));
for (let i = 0; i < 30 && statusFetches === beforeDisconnectFetches; i++) await sleep(50);
await sleep(200);

// 2) Simulate NebLink reconnect
const beforeReconnectFetches = statusFetches;
relayAvailable = true;
peerOnline = true;
wsClient.send(JSON.stringify({ type: 'peerListChanged' }));
for (let i = 0; i < 30 && statusFetches === beforeReconnectFetches; i++) await sleep(50);
await sleep(300);

const after = await page.evaluate(() => {
  const chat = document.getElementById('chat');
  const input = document.getElementById('input');
  const sentinel = chat.querySelector('[data-test-sentinel="keep-me"]');
  return {
    sameDomNode: sentinel === window.__testSentinelRef,
    scrollTop: chat.scrollTop,
    draft: input.value,
    beforeUnloadCount: window.__testBeforeUnloadCount,
  };
});

ok('NebLink disconnect & reconnect triggered status refresh', statusFetches >= beforeDisconnectFetches + 2, `statusFetches=${statusFetches}`);
ok('no page reload or navigation on NebLink disconnect/reconnect', frameNavigationsAfterLoad === 0 && after.beforeUnloadCount === 0, JSON.stringify({ frameNavigationsAfterLoad, beforeUnloadCount: after.beforeUnloadCount }));
ok('chat DOM preserved (same sentinel node)', after.sameDomNode === true);
ok('composer draft preserved', after.draft === 'unsent local draft', `draft=${after.draft}`);
ok('chat scrollTop preserved', after.scrollTop === setup.scrollTop, `before=${setup.scrollTop} after=${after.scrollTop}`);
ok('zero page errors', pageErrors.length === 0, pageErrors.join(' | '));

await browser.close();
wss.close();
server.close();
if (failures > 0) process.exit(1);
