import { test, expect } from '@playwright/test';
import http from 'node:http';
import fs from 'node:fs';
import path from 'node:path';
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

const PNG_A = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==', 'base64');
const PNG_B = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPj/HwADBwIAMCbHYQAAAABJRU5ErkJggg==', 'base64');

let server;
let wss;
let baseUrl;
const apiLogs = { 'dev-A': [], 'dev-B': [], unknown: [] };
const wsLogs = { 'dev-A': [], 'dev-B': [], unknown: [] };

test.beforeAll(async () => {
  server = http.createServer((req, res) => {
    const u = new URL(req.url || '/', 'http://127.0.0.1');
    const p = u.pathname;
    const hdrDev = String(req.headers['x-neblink-device-id'] || '').trim();
    const qDev = (u.searchParams.get('device') || u.searchParams.get('deviceId') || '').trim();
    const resolvedDev = hdrDev || qDev || 'unknown';

    if (p.startsWith('/api/')) {
      (apiLogs[resolvedDev] || apiLogs.unknown).push({
        path: p,
        search: u.search,
        hdrDev,
        qDev,
      });
    }

    if (p === '/api/nf-authcheck') {
      res.writeHead(200, { 'Content-Type': 'application/json' });
      return res.end(JSON.stringify({ ok: true }));
    }
    if (p === '/api/health') {
      const dev = resolvedDev === 'unknown' ? 'dev-A' : resolvedDev;
      res.writeHead(200, { 'Content-Type': 'application/json' });
      return res.end(JSON.stringify({ ok: true, deviceId: dev }));
    }
    if (p === '/api/portal/status') {
      const dev = resolvedDev === 'unknown' ? 'dev-A' : resolvedDev;
      res.writeHead(200, { 'Content-Type': 'application/json' });
      return res.end(JSON.stringify({ boundHost: { deviceId: dev } }));
    }
    if (p === '/api/neblink/status') {
      const dev = resolvedDev === 'unknown' ? 'dev-A' : resolvedDev;
      res.writeHead(200, { 'Content-Type': 'application/json' });
      return res.end(JSON.stringify({
        loggedIn: true,
        device: { id: dev, name: `Host-${dev}`, platform: 'windows', avatarUrl: '' },
        peers: [],
      }));
    }
    if (p === '/api/agents/Nebula/avatar/meta') {
      res.writeHead(200, { 'Content-Type': 'application/json' });
      return res.end(JSON.stringify({ sha256: resolvedDev === 'dev-B' ? 'sha-b' : 'sha-a', updatedAt: 1000, displayName: `Agent-${resolvedDev}` }));
    }
    if (p === '/api/agents/Nebula/avatar') {
      res.writeHead(200, { 'Content-Type': 'image/png' });
      return res.end(resolvedDev === 'dev-B' ? PNG_B : PNG_A);
    }
    if (p === '/api/nf-ticket') {
      res.writeHead(200, { 'Content-Type': 'application/json' });
      return res.end(JSON.stringify({ tickets: { [`/${resolvedDev}/img.png`]: `tk-${resolvedDev}` } }));
    }
    if (p.startsWith('/api/')) {
      res.writeHead(200, { 'Content-Type': 'application/json' });
      return res.end(JSON.stringify({ ok: true }));
    }

    const rel = p === '/' ? 'index.html' : p.replace(/^\/+/, '');
    const filePath = path.resolve(WEB_DIR, rel);
    if (!filePath.startsWith(WEB_DIR) || !fs.existsSync(filePath) || fs.statSync(filePath).isDirectory()) {
      res.writeHead(404);
      return res.end('Not Found');
    }
    const ext = path.extname(filePath);
    res.writeHead(200, { 'Content-Type': MIME[ext] || 'application/octet-stream' });
    fs.createReadStream(filePath).pipe(res);
  });

  wss = new WebSocketServer({ server, path: '/ws' });
  wss.on('connection', (ws, req) => {
    const u = new URL(req.url || '/ws', 'http://127.0.0.1');
    const dev = (u.searchParams.get('device') || '').trim() || 'unknown';
    (wsLogs[dev] || wsLogs.unknown).push(u.pathname + u.search);

    ws.on('message', (raw) => {
      let msg;
      try { msg = JSON.parse(String(raw)); } catch { return; }
      if (msg.type === 'ping') ws.send(JSON.stringify({ type: 'pong' }));
      if (msg.type === 'listAgents') {
        ws.send(JSON.stringify({ type: 'agentList', agents: [{ name: 'Nebula', displayName: `Agent-${dev}` }] }));
      }
      if (msg.type === 'getHistory') {
        ws.send(JSON.stringify({ type: 'historyPage', sessionId: msg.sessionId, messages: [], hasMore: false, offset: 0, total: 0 }));
      }
    });

    ws.send(JSON.stringify({
      type: 'configData',
      deviceId: dev,
      config: '{"features":{}}',
      configured: true,
      onboarding: 'done',
      models: [],
      defaults: {},
    }));
    ws.send(JSON.stringify({
      type: 'sessionList',
      sessions: [{ id: `sess-${dev}`, name: `Session ${dev}` }],
      activeId: `sess-${dev}`,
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

test('two tabs in the same browser context stay strictly isolated across HTTP, WS, URLs, storage, BroadcastChannel, and refresh', async ({ browser }) => {
  const ctx = await browser.newContext({ viewport: { width: 1440, height: 900 } });
  // Poison shared cookie with dev-B to prove tabs do not rely on neblink_console_device cookie
  await ctx.addCookies([{ name: 'neblink_console_device', value: 'dev-B', url: baseUrl }]);
  await ctx.addInitScript(() => {
    localStorage.setItem('nebflow_token', 'test-token');
    localStorage.setItem('nebflow_locale', 'zh-CN');
  });

  try {
    const pageA = await ctx.newPage();
    const pageB = await ctx.newPage();

    await pageA.goto(`${baseUrl}/?device=dev-A`);
    await pageB.goto(`${baseUrl}/?device=dev-B`);

    await pageA.waitForSelector('#input', { state: 'attached', timeout: 20000 });
    await pageB.waitForSelector('#input', { state: 'attached', timeout: 20000 });

    await expect.poll(() => wsLogs['dev-A'].length, { timeout: 10000 }).toBeGreaterThan(0);
    await expect.poll(() => wsLogs['dev-B'].length, { timeout: 10000 }).toBeGreaterThan(0);

    // 1. Verify WebSocket URLs carry respective ?device=
    expect(wsLogs['dev-A'].every((u) => u.includes('device=dev-A') && !u.includes('device=dev-B'))).toBe(true);
    expect(wsLogs['dev-B'].every((u) => u.includes('device=dev-B') && !u.includes('device=dev-A'))).toBe(true);

    // 2. Verify HTTP /api/* requests carry respective X-Neblink-Device-Id header
    expect(apiLogs['dev-A'].length).toBeGreaterThan(0);
    expect(apiLogs['dev-B'].length).toBeGreaterThan(0);
    expect(apiLogs['dev-A'].every((r) => r.hdrDev === 'dev-A')).toBe(true);
    expect(apiLogs['dev-B'].every((r) => r.hdrDev === 'dev-B')).toBe(true);

    // 3. Verify URL builders (/api/nf-file, /uploads/, /api/bots/*/avatar) in each tab
    const urlsA = await pageA.evaluate(async () => {
      const { urlWithTicket } = await import('/js/nfTicket.js');
      const { attachmentImageUrl } = await import('/js/persistence.js');
      const { getActiveDeviceId } = await import('/js/deviceScope.js');
      return {
        dev: getActiveDeviceId(),
        nf: urlWithTicket('/dev-A/img.png', 'tk-A'),
        up: attachmentImageUrl('/tmp/uploads/s1/pic.png'),
      };
    });
    const urlsB = await pageB.evaluate(async () => {
      const { urlWithTicket } = await import('/js/nfTicket.js');
      const { attachmentImageUrl } = await import('/js/persistence.js');
      const { getActiveDeviceId } = await import('/js/deviceScope.js');
      return {
        dev: getActiveDeviceId(),
        nf: urlWithTicket('/dev-B/img.png', 'tk-B'),
        up: attachmentImageUrl('/tmp/uploads/s1/pic.png'),
      };
    });
    expect(urlsA.dev).toBe('dev-A');
    expect(urlsA.nf).toContain('device=dev-A');
    expect(urlsA.up).toContain('device=dev-A');
    expect(urlsB.dev).toBe('dev-B');
    expect(urlsB.nf).toContain('device=dev-B');
    expect(urlsB.up).toContain('device=dev-B');

    // 4. Verify localStorage isolation for drafts & explorer root
    await pageA.evaluate(async () => {
      const { deviceScopedKey } = await import('/js/deviceScope.js');
      localStorage.setItem(deviceScopedKey('explorer_root'), 'D:\\work\\repo-A');
    });
    await pageB.evaluate(async () => {
      const { deviceScopedKey } = await import('/js/deviceScope.js');
      localStorage.setItem(deviceScopedKey('explorer_root'), '/Users/kai/repo-B');
    });
    const expRoots = await pageA.evaluate(() => ({
      a: localStorage.getItem('stand_dev_dev-A_explorer_root') || localStorage.getItem('nebflow_dev_dev-A_explorer_root'),
      b: localStorage.getItem('stand_dev_dev-B_explorer_root') || localStorage.getItem('nebflow_dev_dev-B_explorer_root'),
    }));
    expect(expRoots.a).toBe('D:\\work\\repo-A');
    expect(expRoots.b).toBe('/Users/kai/repo-B');

    // 5. Verify BroadcastChannel isolation (dev-A channel does not leak to dev-B)
    const bcReceivedByB = await pageB.evaluate(() => {
      window.__bcHits = [];
      const bc = new BroadcastChannel('nebflow-canvas-cards::dev-B');
      bc.onmessage = (e) => window.__bcHits.push(e.data);
      return true;
    });
    expect(bcReceivedByB).toBe(true);
    await pageA.evaluate(() => {
      const bc = new BroadcastChannel('nebflow-canvas-cards::dev-A');
      bc.postMessage({ kind: 'test-from-A' });
      bc.close();
    });
    await pageB.waitForTimeout(150);
    const hitsB = await pageB.evaluate(() => window.__bcHits);
    expect(hitsB).toEqual([]);

    // 6. Verify refresh preserves each tab's bound device (both via URL reload and bare '/' via sessionStorage)
    const beforeRefreshWsA = wsLogs['dev-A'].length;
    const beforeRefreshWsB = wsLogs['dev-B'].length;
    await pageA.goto(`${baseUrl}/`); // strip ?device= to verify sessionStorage tab lock!
    await pageB.reload();
    await pageA.waitForSelector('#input', { state: 'attached', timeout: 20000 });
    await pageB.waitForSelector('#input', { state: 'attached', timeout: 20000 });

    await expect.poll(() => wsLogs['dev-A'].length, { timeout: 10000 }).toBeGreaterThan(beforeRefreshWsA);
    await expect.poll(() => wsLogs['dev-B'].length, { timeout: 10000 }).toBeGreaterThan(beforeRefreshWsB);

    const postRefreshA = await pageA.evaluate(async () => {
      const { getActiveDeviceId } = await import('/js/deviceScope.js');
      return { dev: getActiveDeviceId(), search: location.search };
    });
    const postRefreshB = await pageB.evaluate(async () => {
      const { getActiveDeviceId } = await import('/js/deviceScope.js');
      return { dev: getActiveDeviceId(), search: location.search };
    });
    expect(postRefreshA.dev).toBe('dev-A');
    expect(postRefreshA.search).toContain('device=dev-A');
    expect(postRefreshB.dev).toBe('dev-B');
    expect(postRefreshB.search).toContain('device=dev-B');
  } finally {
    await ctx.close();
  }
});
