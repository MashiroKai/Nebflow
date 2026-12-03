#!/usr/bin/env node
// Browser acceptance for remote Pop pointer stack hydration (collapsed 3 + expanded 6).
import assert from 'node:assert/strict';
import { chromium } from 'playwright';
import { readFileSync } from 'node:fs';
import { createServer } from 'node:http';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = resolve(dirname(fileURLToPath(import.meta.url)), '../src/main/resources/web');
const mime = { '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.png': 'image/png', '.svg': 'image/svg+xml' };
const requests = [];
const png = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==', 'base64');
const server = createServer((req, res) => {
  const u = new URL(req.url, 'http://127.0.0.1');
  if (u.pathname === '/api/remote-file') {
    requests.push({ device: u.searchParams.get('device'), path: u.searchParams.get('path') });
    res.writeHead(200, { 'content-type': 'image/png', 'content-length': png.length, etag: '"fixture"', 'cache-control': 'no-store' });
    res.end(png); return;
  }
  const file = resolve(root, '.' + decodeURIComponent(u.pathname));
  if (!file.startsWith(root)) { res.writeHead(403); res.end(); return; }
  try { const body = readFileSync(file); res.writeHead(200, { 'content-type': mime[file.slice(file.lastIndexOf('.'))] || 'application/octet-stream' }); res.end(body); }
  catch { res.writeHead(404); res.end('not found'); }
});
await new Promise((r) => server.listen(0, '127.0.0.1', r));
const address = server.address();
const base = `http://127.0.0.1:${address.port}`;
let browser;
try {
  browser = await chromium.launch({ headless: true });
  const page = await browser.newPage();
  await page.addInitScript(() => { window.__BRAND__ = {}; localStorage.setItem('nebflow_token', 'fixture'); });
  await page.goto(base + '/index.html');
  await page.evaluate(async () => {
    const { buildPopArtifactRow } = await import('/js/popArtifacts.js');
    const items = Array.from({ length: 6 }, (_, i) => ({ kind: 'image', name: `img-${i + 1}.png`, ext: 'png', path: `/unused/pickups/${i + 1}.png`, device: 'dev-alpha-box', remotePath: `/workspace/img-${i + 1}.png` }));
    const row = buildPopArtifactRow({ items, warnings: [] });
    row.id = 'pointer-pop-fixture'; document.body.appendChild(row);
    window.__pointerPop = row.querySelector('.pop-stack-area');
  });
  const collapsed = await page.waitForFunction(() => {
    const area = window.__pointerPop;
    const imgs = [...area.querySelector('.pop-stack-view').querySelectorAll('img.pop-img')].slice(0, 3);
    return imgs.length === 3 && imgs.every((img) => img.src.startsWith('blob:') && img.complete && img.naturalWidth > 0);
  }, null, { timeout: 10000 }).then(() => true).catch(() => false);
  assert.equal(collapsed, true, 'collapsed front-three remote images load without expansion');
  const collapsedRequests = requests.slice();
  const collapsedPaths = new Set(collapsedRequests.map((r) => r.path));
  assert(collapsedRequests.length >= 3, 'collapsed state issues at least three pointer requests');
  assert.deepEqual([...collapsedPaths].sort(), ['/workspace/img-1.png', '/workspace/img-2.png', '/workspace/img-3.png']);
  assert(collapsedRequests.every((r) => r.device === 'dev-alpha-box'));

  await page.evaluate(() => window.__pointerPop.querySelector('button.pill').click());
  const expanded = await page.waitForFunction(() => {
    const area = window.__pointerPop;
    const imgs = [...area.querySelector('.pop-expand-view').querySelectorAll('img.pop-img')];
    return imgs.length === 6 && imgs.every((img) => img.src.startsWith('blob:') && img.complete && img.naturalWidth > 0);
  }, null, { timeout: 10000 }).then(() => true).catch(() => false);
  assert.equal(expanded, true, 'expanded six independent image nodes all load');
  const allRequests = requests.slice();
  const expandedPaths = new Set(allRequests.slice(collapsedRequests.length).map((r) => r.path));
  assert(expandedPaths.size >= 6, 'expanded layer independently requests all six pointer paths');
  assert.deepEqual([...expandedPaths].sort(), Array.from({ length: 6 }, (_, i) => `/workspace/img-${i + 1}.png`).sort());
  assert(allRequests.every((r) => r.device === 'dev-alpha-box'));
  assert.equal(allRequests.some((r) => r.path.includes('pickups')), false, 'no pickup paths sent to remote route');
  console.log(JSON.stringify({ result: 'PASS', collapsedRequests: collapsedRequests.length, expandedRequests: allRequests.length - collapsedRequests.length, requests: allRequests, noPickupPath: true }));
} finally {
  if (browser) await browser.close();
  await new Promise((r) => server.close(r));
}
