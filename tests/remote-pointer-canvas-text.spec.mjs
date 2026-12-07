#!/usr/bin/env node
// Acceptance spec: remote Pop text/markdown pointer click -> loading -> readRemotePointer -> render & failure -> retry.
import assert from 'node:assert/strict';
import { chromium } from 'playwright';
import { readFileSync } from 'node:fs';
import { createServer } from 'node:http';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const WEB_DIR = resolve(HERE, '../src/main/resources/web');
const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.woff2': 'font/woff2',
};

const remoteHits = [];
let mdMode = 'ok'; // 'ok' | 'fail-then-ok'
let mdAttempts = 0;

const server = createServer((req, res) => {
  const u = new URL(req.url, 'http://127.0.0.1');
  if (u.pathname === '/api/remote-file') {
    const device = u.searchParams.get('device') || '';
    const path = u.searchParams.get('path') || '';
    remoteHits.push({ device, path });
    if (path.endsWith('/retry.md')) {
      mdAttempts += 1;
      if (mdMode === 'fail-then-ok' && mdAttempts === 1) {
        res.writeHead(404, { 'Content-Type': 'application/json' });
        res.end(JSON.stringify({ error: 'Device offline or file missing' }));
        return;
      }
      setTimeout(() => {
        res.writeHead(200, { 'Content-Type': 'text/markdown; charset=utf-8', 'Cache-Control': 'no-store' });
        res.end('# Retry Success Heading\n\nRecovered remote markdown body.\n');
      }, 180);
      return;
    }
    if (path.endsWith('/doc.md')) {
      setTimeout(() => {
        res.writeHead(200, { 'Content-Type': 'text/markdown; charset=utf-8', 'Cache-Control': 'no-store' });
        res.end('# Remote Markdown Title\n\nBody line from peer device.\n');
      }, 220);
      return;
    }
    if (path.endsWith('/notes.txt')) {
      res.writeHead(200, { 'Content-Type': 'text/plain; charset=utf-8', 'Cache-Control': 'no-store' });
      res.end('Remote plain text line 1\nRemote plain text line 2\n');
      return;
    }
    if (path.endsWith('/config.yaml')) {
      res.writeHead(200, { 'Content-Type': 'text/yaml; charset=utf-8', 'Cache-Control': 'no-store' });
      res.end('service: remote-pointer\nenabled: true\n');
      return;
    }
    res.writeHead(404, { 'Content-Type': 'application/json' });
    res.end(JSON.stringify({ error: 'Not found' }));
    return;
  }
  if (u.pathname.startsWith('/api/')) {
    res.writeHead(200, { 'Content-Type': 'application/json' });
    res.end('{}');
    return;
  }
  const file = resolve(WEB_DIR, '.' + decodeURIComponent(u.pathname));
  if (!file.startsWith(WEB_DIR)) { res.writeHead(403); res.end(); return; }
  try {
    const body = readFileSync(file);
    const ext = file.slice(file.lastIndexOf('.'));
    res.writeHead(200, { 'Content-Type': MIME[ext] || 'application/octet-stream' });
    res.end(body);
  } catch {
    res.writeHead(404);
    res.end('not found');
  }
});

await new Promise((r) => server.listen(0, '127.0.0.1', r));
const port = server.address().port;
const base = `http://127.0.0.1:${port}`;

let browser;
try {
  browser = await chromium.launch({ headless: true });
  const ctx = await browser.newContext({ viewport: { width: 1440, height: 900 } });
  await ctx.addInitScript(() => {
    localStorage.setItem('nebflow_token', 'fixture-token');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    window.__nfTestReq = [];
    const origFetch = window.fetch;
    window.fetch = function (input) {
      const u = typeof input === 'string' ? input : (input && input.url) || '';
      if (u.includes('/api/nf-file')) window.__nfTestReq.push(u);
      return origFetch.apply(this, arguments);
    };
  });
  const page = await ctx.newPage();
  page.on('console', (m) => { if (m.type() === 'error') console.error('PAGE_CONSOLE_ERR:', m.text()); });
  page.on('pageerror', (e) => console.error('PAGE_ERR:', e));
  await page.goto(base + '/index.html', { waitUntil: 'domcontentloaded' });
  await page.waitForFunction(() => Boolean(window.__nfFileViewers), null, { timeout: 10000 });

  // 1. Remote .md: click -> loading state -> fetch -> render
  await page.evaluate(async () => {
    const { openPopArtifact } = await import('/js/popArtifacts.js');
    openPopArtifact('', 'doc.md', 'dev-alpha-box', '/workspace/doc.md');
  });

  await page.waitForFunction(() => {
    return !!document.querySelector('[data-nf-progress]');
  }, null, { timeout: 5000 });

  await page.waitForFunction(() => {
    const v = document.querySelector('.canvas-tab-pane.active .canvas-md-viewer');
    return v && v.textContent.includes('Remote Markdown Title') && v.textContent.includes('Body line from peer device.');
  }, null, { timeout: 10000 });

  const mdBadge = await page.evaluate(() => {
    const b = document.querySelector('.canvas-tab-pane.active .nf-remote-pointer-badge');
    return b ? b.textContent : '';
  });
  assert(mdBadge.includes('dev-alpha-box:/workspace/doc.md'), 'remote badge displays source pointer');

  // 2. Remote .md failure -> retry -> render
  mdMode = 'fail-then-ok';
  mdAttempts = 0;
  await page.evaluate(async () => {
    const { openPopArtifact } = await import('/js/popArtifacts.js');
    openPopArtifact('', 'retry.md', 'dev-alpha-box', '/workspace/retry.md');
  });

  await page.waitForFunction(() => {
    return !!document.querySelector('[data-nf-error="1"] [data-nf-retry="1"], [data-nf-retry="1"]');
  }, null, { timeout: 10000 });

  await page.click('[data-nf-retry="1"]');

  await page.waitForFunction(() => {
    const v = document.querySelector('.canvas-tab-pane.active .canvas-md-viewer');
    return v && v.textContent.includes('Retry Success Heading') && v.textContent.includes('Recovered remote markdown body.');
  }, null, { timeout: 10000 });

  // 3. Remote .txt & .yaml via openPopArtifact -> readRemotePointer -> textReader & yamlViewer
  await page.evaluate(async () => {
    const { openPopArtifact } = await import('/js/popArtifacts.js');
    openPopArtifact('', 'notes.txt', 'dev-alpha-box', '/workspace/notes.txt');
  });
  await page.waitForFunction(() => {
    return (document.body.innerText || '').includes('Remote plain text line 1');
  }, null, { timeout: 10000 });

  await page.evaluate(async () => {
    const { openPopArtifact } = await import('/js/popArtifacts.js');
    openPopArtifact('', 'config.yaml', 'dev-alpha-box', '/workspace/config.yaml');
  });
  await page.waitForFunction(() => {
    return (document.body.innerText || '').includes('remote-pointer');
  }, null, { timeout: 10000 });

  const nfFileCount = await page.evaluate(() => window.__nfTestReq.length);
  assert.equal(nfFileCount, 0, 'remote text/md opens never touch /api/nf-file');
  assert(remoteHits.some((h) => h.device === 'dev-alpha-box' && h.path === '/workspace/doc.md'));
  assert(remoteHits.filter((h) => h.path === '/workspace/retry.md').length === 2, 'retry triggers second remote fetch');
  assert(remoteHits.some((h) => h.path === '/workspace/notes.txt'));
  assert(remoteHits.some((h) => h.path === '/workspace/config.yaml'));

  console.log(JSON.stringify({
    result: 'PASS',
    remoteHitsCount: remoteHits.length,
    mdBadge,
    nfFileCount,
  }));
} finally {
  if (browser) await browser.close();
  await new Promise((r) => server.close(r));
}
