#!/usr/bin/env node
// _webm-frames.mjs — 用真实 Chromium 解码 .webm 并逐时刻截图（本机无 ffmpeg）。
// 用法：node tests/_webm-frames.mjs --video <abs.webm> --out <dir> --step 0.2
import { mkdirSync, readFileSync } from 'node:fs';
import { join } from 'node:path';
import { loadPlaywright, launchBrowser } from '../scripts/lib/visual-harness.mjs';

const argv = process.argv.slice(2);
const valOf = (f, d = null) => { const i = argv.indexOf(f); return i >= 0 && argv[i + 1] ? argv[i + 1] : d; };
const VIDEO = valOf('--video');
const OUT = valOf('--out', 'D:/stand-tmp/stand-social-parity-fix/webm-frames');
const STEP = Number(valOf('--step', '0.25'));
mkdirSync(OUT, { recursive: true });

const pw = loadPlaywright();
const { browser } = await launchBrowser(pw.mod);
const page = await browser.newPage({ viewport: { width: 1280, height: 800 } });
if (!process.env.VIDEO_PAGE) await page.route('**/*', (route) => {
  const u = route.request().url();
  if (u.startsWith('http://vid/')) {
    return route.fulfill({ status: 200, contentType: 'text/html', body: '<html><body style="margin:0;background:#000"><video id="v" src="/v.webm" muted playsinline style="width:1280px;height:800px;display:block"></video></body></html>' });
  }
  if (u.endsWith('/v.webm')) return route.fulfill({ status: 200, contentType: 'video/webm', body: readFileSync(VIDEO) });
  return route.fulfill({ status: 200, body: '' });
});
await page.goto(process.env.VIDEO_PAGE || 'http://vid/');
await page.waitForFunction(() => { const v = document.getElementById('v'); return v && v.readyState >= 1 && v.duration > 0; }, null, { timeout: 20000 });
const dur = await page.evaluate(() => document.getElementById('v').duration);
console.log('duration', dur);
const times = [];
for (let t = 0; t <= dur; t += STEP) times.push(+t.toFixed(3));
let i = 0;
for (const t of times) {
  await page.evaluate(async (tt) => {
    const v = document.getElementById('v');
    await new Promise((res) => {
      const done = () => { v.removeEventListener('seeked', done); res(); };
      v.addEventListener('seeked', done);
      v.currentTime = tt;
    });
  }, t);
  const fp = join(OUT, `t${String(i).padStart(3, '0')}_${t.toFixed(2)}.png`);
  await page.screenshot({ path: fp, clip: { x: 0, y: 0, width: 1280, height: 800 } });
  i++;
}
console.log('frames', i, OUT);
await browser.close();
