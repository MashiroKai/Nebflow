#!/usr/bin/env node
// seat-takeover-copy-shots.mjs — 交付物截图（座位误判批 2026-12-06）
//
// 只拍一张卡：控制台接管卡（`#takeover-box`）。用途 = 交付面 before/after 对照：
//   before（改前树）：只有一句通用文案「您在其他地方登录了控制台…」——「被另一台设备接管」
//                    与「连接中断后自愈」共用一句（作者令：不许共用）；
//   after （本批树）：同一帧型按服务端 reason 分流 ⇒ `takeover.msgInterrupted`
//                    「连接中断期间此窗口让出了控制权（并非另一台设备接管）」，
//                    另一腿 `reason=other-device` 才说「另一台设备（手机）已于 HH:MM …」。
//
// 用法：node tests/seat-takeover-copy-shots.mjs --before-root <dir> --out <dir>
// 退出码 0 = 两张都产出。

import { chromium } from '@playwright/test';
import { readFileSync, mkdirSync } from 'node:fs';
import { join, dirname, extname, normalize, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const args = process.argv.slice(2);
const arg = (n, d) => {
  const i = args.indexOf(n);
  return i >= 0 && args[i + 1] ? args[i + 1] : d;
};
const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const AFTER = join(ROOT, 'src', 'main', 'resources', 'web');
const BEFORE = arg('--before-root', AFTER);
const OUT = resolve(arg('--out', join(ROOT, '.stand', 'tmp', 'seat-false-takeover-20261206', 'delivery', 'seat-false-takeover-20261206')));
const SID = 'shots-root';
const MIME = { '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.svg': 'image/svg+xml', '.png': 'image/png', '.ico': 'image/x-icon', '.json': 'application/json', '.woff2': 'font/woff2', '.woff': 'font/woff', '.ttf': 'font/ttf' };

async function shot(webRoot, out, reason) {
  const browser = await chromium.launch();
  const context = await browser.newContext({ viewport: { width: 390, height: 844 }, deviceScaleFactor: 2, hasTouch: true, colorScheme: 'light' });
  let conn = null;
  await context.routeWebSocket(/\/ws/, (ws) => {
    conn = ws;
    ws.send(JSON.stringify({ type: 'configData', config: '{}', configured: true, onboarding: 'done' }));
    ws.send(JSON.stringify({ type: 'sessionList', sessions: [{ id: SID, name: '座位回归', agentName: 'Nebula' }], folders: [], activeId: SID }));
    ws.onMessage(() => {});
  });
  const page = await context.newPage();
  await page.route('**/*', (route) => {
    const url = new URL(route.request().url());
    let p = decodeURIComponent(url.pathname);
    if (p === '/') p = '/index.html';
    if (p.startsWith('/api/')) return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
    try {
      return route.fulfill({ status: 200, contentType: MIME[extname(p)] || 'application/octet-stream', body: readFileSync(normalize(join(webRoot, p))) });
    } catch {
      return route.fulfill({ status: 404, body: '' });
    }
  });
  await page.addInitScript(() => {
    localStorage.setItem('stand_token', 'shots-token');
    localStorage.setItem('stand_locale', 'zh-CN');
    try { Object.defineProperty(navigator.serviceWorker, 'register', { value: () => Promise.resolve() }); } catch { /* keep real */ }
  });
  await page.goto('http://shots.local/index.html', { waitUntil: 'domcontentloaded' });
  for (let i = 0; i < 50 && !conn; i += 1) await page.waitForTimeout(100);
  await page.waitForTimeout(600);
  conn.send(JSON.stringify({ type: 'takeover', at: Date.now(), reason, otherUa: 'iphone' }));
  await page.waitForTimeout(500);
  const box = page.locator('#takeover-box');
  await box.screenshot({ path: out });
  const text = await box.locator('#takeover-msg').textContent().catch(() => '');
  await browser.close();
  return text;
}

mkdirSync(OUT, { recursive: true });
const beforeText = await shot(BEFORE, join(OUT, 'before.png'), 'interrupted');
const afterText = await shot(AFTER, join(OUT, 'after.png'), 'interrupted');
console.log(`before: ${beforeText}`);
console.log(`after : ${afterText}`);
console.log(`shots → ${join(OUT, 'before.png')} / ${join(OUT, 'after.png')}`);
