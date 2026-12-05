#!/usr/bin/env node
// measure-console-cold-entry.mjs — 控制台「冷进」线载实测器（应用级前端缓存与设备分级批
// 2026-12-05）。
//
// 为什么要有它：设备分级是否「落到数据面」不能靠读代码判断，只能量——同一次冷进里
// **哪些请求真的发出去、每个多少 wire 字节**。本脚本用 CDP `Network.loadingFinished`
// 的 `encodedDataLength`（= 实际过线字节，含 gzip 压缩后体）逐请求记账，按路径分类
// 汇总，输出 JSON + 一张表。零业务代码依赖、零 mock。
//
// 用法（必须指向**隔离实例**，绝不指向在役 6138）：
//   node scripts/measure-console-cold-entry.mjs \
//     --base http://127.0.0.1:8798 --home <isolated-data-root> --out <json path> \
//     [--mobile | --desktop] [--settle-ms 9000] [--channel msedge]
//
// 口径与纪律：
//   · 会话建立走既有 console-ticket 链（同 tests/helpers/session-rail.mjs）：POST
//     /api/auth/console-ticket 拿一次性票 → GET /?ticket=… 落 HttpOnly cookie；
//   · 冷进 = 一次导航 + settle 窗口内的全部请求。**不**触碰 localStorage（清空与否由
//     --fresh 决定；默认保持 profile 原样，二次进入的复用实测另跑一份）；
//   · 输出**只报数**：每个 URL 的 encoded bytes、总数、按路径前缀的归类；
//   · 退出码：0 = 量到了（哪怕有失败请求），1 = 起不来/落不了地。

import { chromium } from 'playwright-core';
import { readFileSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';

function arg(name, dflt) {
  const i = process.argv.indexOf(`--${name}`);
  if (i < 0) return dflt;
  const v = process.argv[i + 1];
  return v && !v.startsWith('--') ? v : true;
}

const BASE = String(arg('base', 'http://127.0.0.1:8798')).replace(/\/$/, '');
const HOME = String(arg('home', ''));
const OUT = String(arg('out', ''));
const MOBILE = !process.argv.includes('--desktop');
const SETTLE_MS = Number(arg('settle-ms', 9000));
const CHANNEL = String(arg('channel', 'msedge'));
const FRESH = process.argv.includes('--fresh');

function readToken() {
  const p = join(HOME, 'auth.json');
  const raw = readFileSync(p, 'utf8');
  try {
    const parsed = JSON.parse(raw);
    if (typeof parsed === 'string') return parsed;
    if (parsed && typeof parsed.token === 'string') return parsed.token;
  } catch { /* 裸串 */ }
  return raw.trim().replace(/^"|"$/g, '');
}

async function mintTicket(token) {
  const res = await fetch(`${BASE}/api/auth/console-ticket`, {
    method: 'POST',
    headers: { Authorization: `Bearer ${token}` },
  });
  if (!res.ok) throw new Error(`console-ticket HTTP ${res.status}`);
  const body = await res.json();
  if (!body || typeof body.ticket !== 'string') throw new Error('console-ticket: no ticket');
  return body.ticket;
}

/** 路径归类：把实测请求折成「数据面大类」，便于改前改后对比。 */
function classify(pathname) {
  if (pathname.startsWith('/api/wiki/graph')) return 'api/wiki/graph';
  if (pathname === '/api/delegates' || pathname.startsWith('/api/delegates?')) return 'api/delegates';
  if (pathname.startsWith('/api/subagent-tasks/')) return 'api/subagent-tasks';
  if (pathname.startsWith('/api/avatars/')) return 'api/avatars';
  if (pathname.startsWith('/api/chain-digests')) return 'api/chain-digests';
  if (pathname.startsWith('/api/child-batch')) return 'api/child-batch';
  if (pathname.startsWith('/api/chains')) return 'api/chains';
  if (pathname.startsWith('/api/')) return 'api/other';
  if (pathname.startsWith('/js/') || pathname.startsWith('/vendor/') ||
      pathname.startsWith('/css/') || pathname.startsWith('/brand/') ||
      pathname.startsWith('/assets/') || pathname === '/' || pathname === '/index.html' ||
      pathname === '/sw.js' || pathname === '/api/static-manifest') return 'static';
  return 'other';
}

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

async function main() {
  if (!HOME) throw new Error('--home <isolated data root> is required (token source)');
  const token = readToken();
  const ticket = await mintTicket(token);

  const browser = await chromium.launch({ channel: CHANNEL, headless: true });
  const context = await browser.newContext(
    MOBILE
      ? {
          viewport: { width: 390, height: 844 },
          deviceScaleFactor: 3,
          isMobile: true,
          hasTouch: true,
          userAgent:
            'Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15 ' +
            '(KHTML, like Gecko) Version/17.0 Mobile/15E148 Safari/604.1',
        }
      : { viewport: { width: 1440, height: 900 } }
  );
  if (FRESH) {
    const page0 = await context.newPage();
    await page0.goto(`${BASE}/?nfsw=0`, { waitUntil: 'domcontentloaded' });
    await page0.evaluate(() => { localStorage.clear(); sessionStorage.clear(); });
    if (context.serviceWorkers().length || true) {
      await page0.evaluate(async () => {
        if (typeof caches !== 'undefined') {
          for (const n of await caches.keys()) await caches.delete(n);
        }
      });
    }
    await page0.close();
  }

  const page = await context.newPage();
  const cdp = await context.newCDPSession(page);
  await cdp.send('Network.enable');

  /** @type {Map<string, {url: string, type: string, bytes: number, status: number}>} */
  const byRequest = new Map();
  /** @type {Map<string, string>} requestId → url */
  const idUrl = new Map();
  const urlStatus = new Map();

  /** requestId → 发起方（JS 栈顶帧 url:line + 函数名）：定位「谁发的这条预拉」。 */
  const idInit = new Map();
  cdp.on('Network.requestWillBeSent', (e) => {
    idUrl.set(e.requestId, e.request.url);
    const st = e.initiator && e.initiator.stack && e.initiator.stack.callFrames;
    const f = Array.isArray(st) && st.length ? st[0] : null;
    if (f) {
      const u = String(f.url || '');
      idInit.set(e.requestId, `${u.slice(u.lastIndexOf('/') + 1)}:${(f.lineNumber || 0) + 1}:${f.functionName || '(anon)'}`);
    }
  });
  cdp.on('Network.responseReceived', (e) => {
    urlStatus.set(e.requestId, e.response.status);
  });
  cdp.on('Network.loadingFinished', (e) => {
    const url = idUrl.get(e.requestId) || '';
    if (!url) return;
    let u;
    try { u = new URL(url); } catch { return; }
    if (u.origin !== new URL(BASE).origin) return; // 只算本站线载
    byRequest.set(e.requestId, {
      url,
      type: classify(u.pathname),
      bytes: e.encodedDataLength || 0,
      status: urlStatus.get(e.requestId) || 0,
      initiator: idInit.get(e.requestId) || '',
    });
  });

  const t0 = Date.now();
  await page.goto(`${BASE}/?ticket=${encodeURIComponent(ticket)}`, { waitUntil: 'load' });
  await sleep(SETTLE_MS);
  const settleMs = Date.now() - t0;

  const rows = [...byRequest.values()].sort((a, b) => b.bytes - a.bytes);
  const total = rows.reduce((s, r) => s + r.bytes, 0);
  /** @type {Record<string, {count: number, bytes: number}>} */
  const buckets = {};
  for (const r of rows) {
    const b = (buckets[r.type] = buckets[r.type] || { count: 0, bytes: 0 });
    b.count += 1;
    b.bytes += r.bytes;
  }
  const result = {
    base: BASE,
    profile: MOBILE ? 'mobile-390x844' : 'desktop-1440x900',
    fresh: FRESH,
    settleMs,
    totalBytes: total,
    buckets,
    requests: rows,
  };
  if (OUT) writeFileSync(OUT, JSON.stringify(result, null, 2));

  const kb = (n) => (n / 1024).toFixed(1) + ' KB';
  console.log(`profile=${result.profile} fresh=${FRESH} settle=${settleMs}ms total=${kb(total)} (${total} B)`);
  for (const [k, v] of Object.entries(buckets).sort((a, b) => b[1].bytes - a[1].bytes)) {
    console.log(`  ${k.padEnd(22)} count=${String(v.count).padStart(3)} bytes=${v.bytes} (${kb(v.bytes)})`);
  }
  await browser.close();
  return result;
}

main().then(
  () => process.exit(0),
  (e) => {
    console.error('measure-console-cold-entry: FAIL', e && e.message ? e.message : e);
    process.exit(1);
  }
);
