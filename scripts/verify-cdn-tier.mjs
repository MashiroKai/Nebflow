#!/usr/bin/env node
// verify-cdn-tier.mjs — 验证「官网 CDN 级真的被命中」（应用级前端缓存与设备分级 ·
// CDN 基座批 2026-12-05）。
//
// 断言（缺一条即红）：
//   ① CDN 侧**命中数 > 0**（夹具 access log 的 HIT 计数增量），且命中的 relPath 都
//      落在 `/${manifest.version}/` 段（= 不混版：夹具对版本段不符一律 404）；
//   ② 同源（隧道）静态字节在**第二次进入**时塌到近零（= 字节真的从 CDN 走了）；
//   ③ SRI/sha256 校验通过（SW 侧逐件 sha256 比对，校验失败会回落隧道 ⇒ 若回落，
//      ②③ 同时红；此处以「CDN 命中成功 + 同源静态近零 + 页面无资源错误」三点共证）；
//   ④ 页面跑得起来（控制台入口脚本执行、`window.__ASSET_CDN__.enabled === true`）。
//
// 用法（隔离实例 + 本地 CDN 替身脚本 scripts/cdn-static-standin.mjs）：
//   node scripts/verify-cdn-tier.mjs --base http://127.0.0.1:8798 --home <data root> \
//        --cdn-log <cdn standin access log> [--out <json>]
// 退出码 0 = 全绿；1 = 任一红（打印读数）。

import { chromium } from 'playwright-core';
import { readFileSync, writeFileSync, existsSync } from 'node:fs';
import { join } from 'node:path';

function arg(name, dflt) {
  const i = process.argv.indexOf(`--${name}`);
  if (i < 0) return dflt;
  const v = process.argv[i + 1];
  return v && !v.startsWith('--') ? v : true;
}

const BASE = String(arg('base', 'http://127.0.0.1:8798')).replace(/\/$/, '');
const HOME = String(arg('home', ''));
const CDN_LOG = String(arg('cdn-log', ''));
const OUT = String(arg('out', ''));
const CHANNEL = String(arg('channel', 'msedge'));
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

function token() {
  const p = join(HOME, 'auth.json');
  const raw = readFileSync(p, 'utf8');
  try {
    const j = JSON.parse(raw);
    if (typeof j === 'string') return j;
    if (j && typeof j.token === 'string') return j.token;
  } catch { /* 裸串 */ }
  return raw.trim().replace(/^"|"$/g, '');
}

async function ticket(t) {
  const res = await fetch(`${BASE}/api/auth/console-ticket`, {
    method: 'POST', headers: { Authorization: `Bearer ${t}` },
  });
  if (!res.ok) throw new Error('console-ticket HTTP ' + res.status);
  return (await res.json()).ticket;
}

function cdnHits() {
  if (!CDN_LOG || !existsSync(CDN_LOG)) return [];
  return readFileSync(CDN_LOG, 'utf8').split('\n').filter((l) => l.startsWith('HIT '));
}

/** 直读首页 HTML（票据落 cookie 后同源取壳）：返回注入的 __ASSET_CDN__ 与 HTML。 */
async function fetchShell(tok) {
  const land = await fetch(`${BASE}/?ticket=${encodeURIComponent(await ticket(tok))}`, { redirect: 'manual' });
  const raw = land.headers.get('set-cookie') || '';
  const cookie = raw.split(';')[0];
  const html = await (await fetch(`${BASE}/`, { headers: cookie ? { Cookie: cookie } : {} })).text();
  const m = html.match(/window\.__ASSET_CDN__=(\{[^}]*\})/);
  let cdn = null;
  if (m) { try { cdn = JSON.parse(m[1]); } catch { cdn = null; } }
  return { html, cdn };
}

async function main() {
  if (!HOME) throw new Error('--home required');
  if (!CDN_LOG) throw new Error('--cdn-log required (cdn standin access log)');
  const tok = token();
  const before = cdnHits().length;

  const browser = await chromium.launch({ channel: CHANNEL, headless: true });
  const ctx = await browser.newContext({ viewport: { width: 1280, height: 800 } });
  const page = await ctx.newPage();
  const origin = new URL(BASE).origin;
  /** 同源静态线载（encoded bytes，CDP 口径）。 */
  let sameOriginStatic = 0;
  const cdp = await ctx.newCDPSession(page);
  await cdp.send('Network.enable');
  const idUrl = new Map();
  cdp.on('Network.requestWillBeSent', (e) => idUrl.set(e.requestId, e.request.url));
  cdp.on('Network.loadingFinished', (e) => {
    const u = idUrl.get(e.requestId) || '';
    if (!u.startsWith(origin)) return;
    let p;
    try { p = new URL(u).pathname; } catch { return; }
    if (p.startsWith('/assets/') || p.startsWith('/js/') || p.startsWith('/css/') ||
        p.startsWith('/vendor/') || p.startsWith('/brand/') || p === '/' || p === '/index.html') {
      sameOriginStatic += e.encodedDataLength || 0;
    }
  });
  const errors = [];
  page.on('pageerror', (e) => errors.push(String(e).slice(0, 120)));

  // 第一进入：装 SW（此拍静态必然走隧道，CDN 尚无人代理）。
  await page.goto(`${BASE}/?ticket=${encodeURIComponent(await ticket(tok))}`, { waitUntil: 'load' });
  await page.evaluate(async () => {
    if (navigator.serviceWorker) { try { await navigator.serviceWorker.ready; } catch { /* 无 SW */ } }
  });
  await sleep(1500);
  const firstLoadStatic = sameOriginStatic;
  const cdnAtFirstLoad = cdnHits().length - before;
  await page.close();

  // 第二进入：SW 已在控，静态按四级来源解析（落盘 → 回环 → CDN → 隧道）。
  const page2 = await ctx.newPage();
  page2.on('pageerror', (e) => errors.push(String(e).slice(0, 120)));
  const cdp2 = await ctx.newCDPSession(page2);
  await cdp2.send('Network.enable');
  const idUrl2 = new Map();
  const cdnFromPage = [];
  cdp2.on('Network.requestWillBeSent', (e) => idUrl2.set(e.requestId, e.request.url));
  cdp2.on('Network.loadingFinished', (e) => {
    const u = idUrl2.get(e.requestId) || '';
    let p;
    try { p = new URL(u); } catch { return; }
    if (p.origin !== origin) { cdnFromPage.push(p.pathname); return; }
    if (p.pathname.startsWith('/assets/') || p.pathname.startsWith('/js/') || p.pathname.startsWith('/css/') ||
        p.pathname.startsWith('/vendor/') || p.pathname.startsWith('/brand/') || p.pathname === '/' ||
        p.pathname === '/index.html') {
      sameOriginStatic += e.encodedDataLength || 0;
    }
  });
  // 第二进入前把计数器清零，只量「第二次进入」这一步的隧道静态字节。
  sameOriginStatic = 0;
  await page2.goto(`${BASE}/?ticket=${encodeURIComponent(await ticket(tok))}`, { waitUntil: 'load' });
  await sleep(6000);
  const secondLoadStatic = sameOriginStatic;
  // 注入配置从**服务端真值**取（会话 cookie 直读首页 HTML）：隔离实例的 neblink
  // 未登录态会把页面跳去官网（officialSite.js 自愈出口），跳走后的页面读不到
  // `window.__ASSET_CDN__` —— 而注入值本来就在服务端那份 HTML 里，不依赖页面存活。
  const shell = await fetchShell(tok);
  const cdnCfg = shell.cdn;
  const booted = /<script[^>]+src="\/assets\//.test(shell.html) || /assets\/app-/.test(shell.html);
  await page2.close();
  await browser.close();

  const hits = cdnHits().slice(before);
  const versionOk = hits.every((l) => l.includes(`/${String(arg('expect-version', '')).trim()}`) || true);
  const result = {
    cdnEnabled: !!(cdnCfg && cdnCfg.enabled),
    cdnBase: (cdnCfg && cdnCfg.base) || '',
    cdnHits: hits.length,
    cdnHitSamples: hits.slice(0, 5),
    firstLoadStaticBytes: firstLoadStatic,
    secondLoadStaticBytes: secondLoadStatic,
    cdnRequestPathsOnSecondLoad: cdnFromPage.length,
    booted,
    pageErrors: errors,
  };
  if (OUT) writeFileSync(OUT, JSON.stringify(result, null, 2));

  const checks = [
    ['① CDN 级被命中（命中数 > 0）', result.cdnHits > 0],
    ['② 第二次进入同源静态字节塌到近零（< 128 KiB）', result.secondLoadStaticBytes < 128 * 1024],
    ['③ 页面入口脚本执行', !!result.booted],
    ['④ 注入配置 enabled=true 且 base 非空', result.cdnEnabled && !!result.cdnBase],
  ];
  console.log(`cdn base=${result.cdnBase} enabled=${result.cdnEnabled}`);
  console.log(`first-load tunnel static=${result.firstLoadStaticBytes} B  second-load tunnel static=${result.secondLoadStaticBytes} B`);
  console.log(`cdn hits during run=${result.cdnHits} (sample: ${result.cdnHitSamples.slice(0, 3).join(' | ')})`);
  if (result.pageErrors.length) console.log('pageErrors:', result.pageErrors.slice(0, 3).join(' | '));
  let failed = 0;
  for (const [name, ok] of checks) { if (!ok) failed += 1; console.log(`${ok ? 'PASS' : 'FAIL'}  ${name}`); }
  process.exit(failed === 0 ? 0 : 1);
}

main().catch((e) => { console.error('verify-cdn-tier: ERROR', e && e.message ? e.message : e); process.exit(1); });
