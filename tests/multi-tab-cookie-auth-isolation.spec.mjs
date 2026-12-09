import { test, expect } from '@playwright/test';
import http from 'node:http';
import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';
import { WebSocketServer } from 'ws';

const WEB_DIR = path.resolve('src/main/resources/web');
const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.json': 'application/json',
  '.woff2': 'font/woff2',
};

function cookieNameForDevice(deviceId) {
  const clean = String(deviceId || '').trim();
  if (!clean) return 'stand_session';
  const hex = crypto.createHash('sha256').update(clean, 'utf8').digest('hex').slice(0, 8);
  return `stand_session_${hex}`;
}

function parseCookies(header) {
  const map = new Map();
  for (const part of String(header || '').split(';')) {
    const idx = part.indexOf('=');
    if (idx <= 0) continue;
    const k = part.slice(0, idx).trim();
    const v = part.slice(idx + 1).trim();
    if (k) map.set(k, v);
  }
  return map;
}

const VALID_TICKETS = new Map([
  ['tk-kai', { deviceId: 'dev-kai', accountSub: 'logto|kai', email: 'kai@example.com' }],
  ['tk-local', { deviceId: 'dev-local', accountSub: 'logto|local', email: 'local@example.com' }],
]);

const SESSIONS = new Map(); // sid -> { deviceId, accountSub, email }
const api401s = [];
const wsAuthResults = { 'dev-kai': [], 'dev-local': [] };
const indexHits = [];

let server;
let wss;
let baseUrl;

function authenticateReq(req, deviceId) {
  const cookies = parseCookies(req.headers.cookie);
  const expectedName = cookieNameForDevice(deviceId);
  const sid = cookies.get(expectedName);
  if (!sid) return null;
  const rec = SESSIONS.get(sid);
  if (!rec || rec.deviceId !== deviceId) return null;
  return { sid, rec };
}

test.beforeAll(async () => {
  server = http.createServer((req, res) => {
    const u = new URL(req.url || '/', 'http://127.0.0.1');
    const p = u.pathname;
    const hdrDev = String(req.headers['x-neblink-device-id'] || '').trim();
    const qDev = (u.searchParams.get('device') || u.searchParams.get('deviceId') || u.searchParams.get('d') || '').trim();
    const resolvedDev = hdrDev || qDev || 'dev-local';

    // 1. Ticket redemption: GET /?device=...&ticket=...
    if (p === '/' && u.searchParams.has('ticket')) {
      const ticket = u.searchParams.get('ticket') || '';
      const info = VALID_TICKETS.get(ticket);
      if (!info) {
        res.writeHead(403, { 'Content-Type': 'text/plain; charset=utf-8' });
        return res.end('invalid ticket');
      }
      VALID_TICKETS.delete(ticket); // one-time ticket
      const sid = `sid-${info.deviceId}-${crypto.randomBytes(8).toString('hex')}`;
      SESSIONS.set(sid, info);

      const carried = new URLSearchParams();
      for (const [k, v] of u.searchParams.entries()) {
        if (k !== 'ticket') carried.append(k, v);
      }
      const qs = carried.toString();
      const location = qs ? `/?${qs}` : '/';
      const cookieName = cookieNameForDevice(info.deviceId);
      res.writeHead(303, {
        Location: location,
        'Set-Cookie': `${cookieName}=${sid}; Path=/; HttpOnly; SameSite=Lax`,
      });
      return res.end();
    }

    // 2. Auth-protected API endpoints (enforce device-scoped session cookie)
    if (p === '/api/nf-authcheck') {
      const hit = authenticateReq(req, resolvedDev);
      if (!hit) {
        api401s.push({ path: p, resolvedDev });
        res.writeHead(401, { 'Content-Type': 'application/json' });
        return res.end(JSON.stringify({ error: 'unauthorized' }));
      }
      const cookieName = cookieNameForDevice(hit.rec.deviceId);
      res.writeHead(204, {
        'Set-Cookie': `${cookieName}=${hit.sid}; Path=/; HttpOnly; SameSite=Lax`,
        'x-stand-credential': 'session',
      });
      return res.end();
    }

    if (p === '/api/portal/status') {
      // Simulate link-server boundHost switched to dev-local even when Tab 1 is dev-kai!
      res.writeHead(200, { 'Content-Type': 'application/json' });
      return res.end(JSON.stringify({ boundHost: { deviceId: 'dev-local' } }));
    }

    if (p === '/api/neblink/status') {
      const hit = authenticateReq(req, resolvedDev);
      if (!hit) {
        api401s.push({ path: p, resolvedDev });
        res.writeHead(401, { 'Content-Type': 'application/json' });
        return res.end(JSON.stringify({ error: 'unauthorized' }));
      }
      res.writeHead(200, { 'Content-Type': 'application/json' });
      return res.end(JSON.stringify({
        loggedIn: true,
        device: { id: hit.rec.deviceId, name: `Host-${hit.rec.deviceId}`, email: hit.rec.email, platform: 'windows' },
        peers: [],
      }));
    }

    if (p === '/api/static-manifest') {
      res.writeHead(200, { 'Content-Type': 'application/json', 'Cache-Control': 'no-cache' });
      return res.end(JSON.stringify({ version: 'test', assets: {} }));
    }

    if (p.startsWith('/api/')) {
      const hit = authenticateReq(req, resolvedDev);
      if (!hit) {
        api401s.push({ path: p, resolvedDev });
        res.writeHead(401, { 'Content-Type': 'application/json' });
        return res.end(JSON.stringify({ error: 'unauthorized' }));
      }
      res.writeHead(200, { 'Content-Type': 'application/json' });
      return res.end(JSON.stringify({ ok: true, deviceId: hit.rec.deviceId }));
    }

    if (p === '/' || p === '/index.html') {
      indexHits.push({ url: req.url, qDev });
      const rawHtml = fs.readFileSync(path.join(WEB_DIR, 'index.html'), 'utf8');
      // Tag HTML with server-seen device so SW cross-device cache leak would be immediately visible
      const tagged = rawHtml.replace('</head>', `<meta name="x-served-device" content="${qDev || 'none'}"></head>`);
      res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8', 'Cache-Control': 'no-cache' });
      return res.end(tagged);
    }

    const rel = p.replace(/^\/+/, '');
    const filePath = path.resolve(WEB_DIR, rel);
    if (!filePath.startsWith(WEB_DIR) || !fs.existsSync(filePath) || fs.statSync(filePath).isDirectory()) {
      res.writeHead(404);
      return res.end('Not Found');
    }
    const ext = path.extname(filePath);
    const headers = { 'Content-Type': MIME[ext] || 'application/octet-stream' };
    if (rel === 'sw.js') headers['Cache-Control'] = 'no-cache';
    res.writeHead(200, headers);
    fs.createReadStream(filePath).pipe(res);
  });

  wss = new WebSocketServer({ noServer: true });
  server.on('upgrade', (req, socket, head) => {
    const u = new URL(req.url || '/ws', 'http://127.0.0.1');
    if (u.pathname !== '/ws') {
      socket.destroy();
      return;
    }
    const dev = (u.searchParams.get('device') || '').trim();
    const hit = authenticateReq(req, dev);
    if (!hit) {
      if (wsAuthResults[dev]) wsAuthResults[dev].push(401);
      socket.write('HTTP/1.1 401 Unauthorized\r\n\r\n');
      socket.destroy();
      return;
    }
    if (wsAuthResults[dev]) wsAuthResults[dev].push(200);
    wss.handleUpgrade(req, socket, head, (ws) => {
      wss.emit('connection', ws, req, hit.rec);
    });
  });

  wss.on('connection', (ws, _req, rec) => {
    ws.on('message', (raw) => {
      let msg;
      try { msg = JSON.parse(String(raw)); } catch { return; }
      if (msg.type === 'ping') ws.send(JSON.stringify({ type: 'pong' }));
      if (msg.type === 'listAgents') {
        ws.send(JSON.stringify({ type: 'agentList', agents: [{ name: 'Nebula', displayName: `Agent-${rec.deviceId}` }] }));
      }
    });
    ws.send(JSON.stringify({
      type: 'configData',
      deviceId: rec.deviceId,
      config: '{"features":{}}',
      configured: true,
      onboarding: 'done',
      models: [],
      defaults: {},
    }));
    ws.send(JSON.stringify({
      type: 'sessionList',
      sessions: [{ id: `sess-${rec.deviceId}`, name: `Session ${rec.deviceId}` }],
      activeId: `sess-${rec.deviceId}`,
      folders: [],
    }));
  });

  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  const { port } = server.address();
  baseUrl = `http://127.0.0.1:${port}`;
});

test.afterAll(async () => {
  try { wss?.close(); } catch {}
  try { server?.close(); } catch {}
});

test('multi-tab cookie auth isolation + SW cache isolation + reload keeps device=dev-kai without 401', async ({ browser }) => {
  const ctx = await browser.newContext({ viewport: { width: 1280, height: 800 } });
  await ctx.addInitScript(() => {
    localStorage.setItem('stand_locale', 'zh-CN');
  });

  try {
    // 1. Tab 1 opens dev-kai via ticket redemption
    const page1 = await ctx.newPage();
    await page1.goto(`${baseUrl}/?device=dev-kai&ticket=tk-kai`);
    await page1.waitForSelector('#input', { state: 'attached', timeout: 20000 });
    await expect.poll(() => wsAuthResults['dev-kai'].length, { timeout: 10000 }).toBeGreaterThan(0);

    // 2. Tab 2 opens dev-local via ticket redemption in the SAME BrowserContext
    const page2 = await ctx.newPage();
    await page2.goto(`${baseUrl}/?device=dev-local&ticket=tk-local`);
    await page2.waitForSelector('#input', { state: 'attached', timeout: 20000 });
    await expect.poll(() => wsAuthResults['dev-local'].length, { timeout: 10000 }).toBeGreaterThan(0);

    // Verify both device-scoped HttpOnly cookies coexist in the shared browser cookie jar
    const cookies = await ctx.cookies(baseUrl);
    const kaiCookieName = cookieNameForDevice('dev-kai');
    const localCookieName = cookieNameForDevice('dev-local');
    expect(cookies.some((c) => c.name === kaiCookieName && c.httpOnly)).toBe(true);
    expect(cookies.some((c) => c.name === localCookieName && c.httpOnly)).toBe(true);

    // 3. After Tab 2 finished, Tab 1 triggers API requests — must stay logged in with 0 401s
    const tab1Checks = await page1.evaluate(async () => {
      const auth = await fetch('/api/nf-authcheck', { credentials: 'same-origin' });
      const status = await fetch('/api/neblink/status', { credentials: 'same-origin' });
      const statusJson = await status.json();
      const { getActiveDeviceId } = await import('/js/deviceScope.js');
      return {
        authStatus: auth.status,
        neblinkStatus: status.status,
        deviceId: statusJson?.device?.id,
        email: statusJson?.device?.email,
        activeDev: getActiveDeviceId(),
      };
    });
    expect(tab1Checks.authStatus).toBe(204);
    expect(tab1Checks.neblinkStatus).toBe(200);
    expect(tab1Checks.deviceId).toBe('dev-kai');
    expect(tab1Checks.email).toBe('kai@example.com');
    expect(tab1Checks.activeDev).toBe('dev-kai');

    // Wait for sw.js to become active if registered
    await page1.evaluate(async () => {
      if (navigator.serviceWorker) {
        await navigator.serviceWorker.ready.catch(() => null);
      }
    });

    // 4. Reload Tab 1 (dev-kai) — must keep ?device=dev-kai, dev-kai identity, and valid session
    const wsBeforeReload1 = wsAuthResults['dev-kai'].length;
    await page1.reload();
    await page1.waitForSelector('#input', { state: 'attached', timeout: 20000 });
    await expect.poll(() => wsAuthResults['dev-kai'].length, { timeout: 10000 }).toBeGreaterThan(wsBeforeReload1);

    const afterReload1 = await page1.evaluate(async () => {
      const { getActiveDeviceId } = await import('/js/deviceScope.js');
      const auth = await fetch('/api/nf-authcheck', { credentials: 'same-origin' });
      const meta = document.querySelector('meta[name="x-served-device"]')?.getAttribute('content');
      return {
        href: window.location.href,
        search: window.location.search,
        activeDev: getActiveDeviceId(),
        authStatus: auth.status,
        meta,
      };
    });
    expect(afterReload1.search).toContain('device=dev-kai');
    expect(afterReload1.activeDev).toBe('dev-kai');
    expect(afterReload1.authStatus).toBe(204);
    expect(afterReload1.meta).toBe('dev-kai');

    // 5. Reload Tab 2 (dev-local) — must keep ?device=dev-local and independent login state
    const wsBeforeReload2 = wsAuthResults['dev-local'].length;
    await page2.reload();
    await page2.waitForSelector('#input', { state: 'attached', timeout: 20000 });
    await expect.poll(() => wsAuthResults['dev-local'].length, { timeout: 10000 }).toBeGreaterThan(wsBeforeReload2);

    const afterReload2 = await page2.evaluate(async () => {
      const { getActiveDeviceId } = await import('/js/deviceScope.js');
      const status = await fetch('/api/neblink/status', { credentials: 'same-origin' });
      const statusJson = await status.json();
      const meta = document.querySelector('meta[name="x-served-device"]')?.getAttribute('content');
      return {
        search: window.location.search,
        activeDev: getActiveDeviceId(),
        status: status.status,
        email: statusJson?.device?.email,
        meta,
      };
    });
    expect(afterReload2.search).toContain('device=dev-local');
    expect(afterReload2.activeDev).toBe('dev-local');
    expect(afterReload2.status).toBe(200);
    expect(afterReload2.email).toBe('local@example.com');
    expect(afterReload2.meta).toBe('dev-local');

    expect(api401s).toEqual([]);
    expect(wsAuthResults['dev-kai'].every((code) => code === 200)).toBe(true);
    expect(wsAuthResults['dev-local'].every((code) => code === 200)).toBe(true);
  } finally {
    await ctx.close();
  }
});
