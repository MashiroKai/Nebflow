#!/usr/bin/env node
// app-cache-device-tier.spec.mjs — 设备分级数据面门的**可判红**验收用例（应用级前端
// 缓存与设备分级实施批 2026-12-05）。独立 runner（import playwright-core，无
// `@playwright/test` 形态 ⇒ 不会被 playwright 收集器当套件收集），点名直跑。
//
// 判据（作者逐字要求：手机档不发这些请求、桌面档照发、打开视图后按需拉）：
//   A 手机档冷进      → 五族重数据请求**一条都不许发**
//   B 桌面档冷进      → delegate 行面 / 摘要面**照发**（零回归）
//   C 档位升到放行    → 被挡下的预拉**补上**（同一页面、不刷新；= 「按需拉」的
//                       档位驱动面；显式视图入口见 delegateChainView.
//                       openDelegateChainStructure / bgAgentPopup 的 userInitiated 腿）
//
// 用法（必须指向隔离实例；拿 6138 等**改前**实例跑同一份用例即为红读数）：
//   node tests/app-cache-device-tier.spec.mjs --base http://127.0.0.1:8798 \
//        --home <data root> [--cases A,B,C] [--settle-ms 9000] [--channel msedge]
//
// 退出码 0 = 全绿；1 = 至少一条红（逐条打印 FAIL + 实测请求清单）。

import { chromium } from 'playwright-core';
import { readFileSync } from 'node:fs';
import { join } from 'node:path';

function arg(name, dflt) {
  const i = process.argv.indexOf(`--${name}`);
  if (i < 0) return dflt;
  const v = process.argv[i + 1];
  return v && !v.startsWith('--') ? v : true;
}

const BASE = String(arg('base', 'http://127.0.0.1:8798')).replace(/\/$/, '');
const HOME = String(arg('home', ''));
const SETTLE_MS = Number(arg('settle-ms', 9000));
const CHANNEL = String(arg('channel', 'msedge'));
const CASES = String(arg('cases', 'A,B,C')).split(',').map((s) => s.trim().toUpperCase());

/** 轻档不许发的重数据族（前缀判据；与 deviceTier.js 的门一一对应）。 */
const HEAVY_FAMILIES = [
  ['/api/wiki/graph', 'api/wiki/graph'],
  ['/api/delegates', 'api/delegates'],
  ['/api/subagent-tasks/', 'api/subagent-tasks'],
  ['/api/avatars/', 'api/avatars'],
  ['/api/chain-digests', 'api/chain-digests'],
];
/** 桌面档必须照发的两族（delegate 镜像 boot 首刷 = 本轮被门挡的那条腿）。 */
const DESKTOP_REQUIRED = ['/api/delegates', '/api/chain-digests'];


/**
 * 钉住「已登录」读数（**只翻这一个位**）：隔离实例没有设备凭据 ⇒
 * `/api/neblink/status` 回 `loggedIn:false` ⇒ 控制台按 officialSite.js 的
 * 未登录自愈出口整页跳官网个人主页，随后本页只剩官网站点（档位读数与档位升级
 * 都测不到）。生产实例该位为真，故这里按真实读数 + 翻登录位，其余字段原样。
 * 注意：`route` 一旦启用即绕过 SW —— 本用例只判**请求集合**，不量缓存命中，
 * 不受影响（CDN 验证另走 scripts/verify-cdn-tier.mjs，不用 route）。
 * @param {import('playwright-core').BrowserContext} ctx
 */
async function pinLoggedIn(ctx) {
  await ctx.route('**/api/neblink/status', async (route) => {
    const res = await route.fetch();
    let body = {};
    try { body = await res.json(); } catch { /* 非 JSON ⇒ 空壳 */ }
    await route.fulfill({ response: res, json: { ...body, loggedIn: true, enrollIsolated: true } });
  });
}

const MOBILE_UA =
  'Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Mobile/15E148 Safari/604.1';
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

function readToken() {
  const raw = readFileSync(join(HOME, 'auth.json'), 'utf8');
  try {
    const p = JSON.parse(raw);
    if (typeof p === 'string') return p;
    if (p && typeof p.token === 'string') return p.token;
  } catch { /* 裸串 */ }
  return raw.trim().replace(/^"|"$/g, '');
}

async function mintTicket(token) {
  const res = await fetch(`${BASE}/api/auth/console-ticket`, {
    method: 'POST',
    headers: { Authorization: `Bearer ${token}` },
  });
  if (!res.ok) throw new Error(`console-ticket HTTP ${res.status}`);
  const b = await res.json();
  return b.ticket;
}

/** 一次冷进：返回该窗口内命中 HEAVY_FAMILIES 的请求路径集合。 */
async function coldEntry(context, ticket, settleMs, { afterGoto } = {}) {
  const page = await context.newPage();
  const seen = [];
  const origin = new URL(BASE).origin;
  page.on('request', (req) => {
    const u = req.url();
    if (!u.startsWith(origin)) return;
    try { seen.push(new URL(u).pathname + (new URL(u).search ? '?' : '')); } catch { /* 忽略 */ }
  });
  await page.goto(`${BASE}/?ticket=${encodeURIComponent(ticket)}`, { waitUntil: 'load' });
  await sleep(settleMs);
  if (afterGoto) { await afterGoto(page, seen); }
  return { page, seen };
}

function heavyHits(paths) {
  const out = [];
  for (const p of paths) {
    for (const [prefix] of HEAVY_FAMILIES) if (p.startsWith(prefix)) out.push(p);
  }
  return out;
}

async function main() {
  if (!HOME) throw new Error('--home <isolated data root> is required (token source)');
  const token = readToken();
  const browser = await chromium.launch({ channel: CHANNEL, headless: true });
  const results = [];

  // ── A：手机档冷进 —— 一条重数据请求都不许发 ───────────────────────────────
  if (CASES.includes('A')) {
    const ctx = await browser.newContext({
      viewport: { width: 390, height: 844 }, deviceScaleFactor: 3, isMobile: true, hasTouch: true, userAgent: MOBILE_UA,
    });
    // 票是**一次性**的（console-ticket：一次落 cookie）⇒ 每一幕单铸一张。
    await pinLoggedIn(ctx);
    const { page, seen } = await coldEntry(ctx, await mintTicket(token), SETTLE_MS);
    const tier = await page.evaluate(() => (window.__DEVICE_TIER__ && window.__DEVICE_TIER__.tier) || '');
    const hits = heavyHits(seen);
    results.push({
      case: 'A mobile cold-entry issues no heavy prefetch',
      pass: hits.length === 0,
      detail: `tier=${tier} heavy=${hits.length === 0 ? 'none' : hits.join(',')} requests=${seen.length}`,
    });
    await ctx.close();
  }

  // ── B：桌面档冷进 —— delegate 行面/摘要面照发（零回归）────────────────────
  if (CASES.includes('B')) {
    const ctx = await browser.newContext({ viewport: { width: 1440, height: 900 } });
    await pinLoggedIn(ctx);
    const { page, seen } = await coldEntry(ctx, await mintTicket(token), SETTLE_MS);
    const tier = await page.evaluate(() => (window.__DEVICE_TIER__ && window.__DEVICE_TIER__.tier) || '');
    const missing = DESKTOP_REQUIRED.filter((p) => !seen.some((s) => s.startsWith(p)));
    results.push({
      case: 'B desktop cold-entry still prefetches delegate rows/digests',
      pass: missing.length === 0,
      detail: `tier=${tier} missing=${missing.length ? missing.join(',') : 'none'} requests=${seen.length}`,
    });
    await ctx.close();
  }

  // ── C：档位升到放行 ⇒ 被挡下的预拉补上（不刷新页面）──────────────────────
  if (CASES.includes('C')) {
    const ctx = await browser.newContext({
      viewport: { width: 390, height: 844 }, deviceScaleFactor: 3, isMobile: true, hasTouch: true, userAgent: MOBILE_UA,
    });
    await pinLoggedIn(ctx);
    const { page, seen } = await coldEntry(ctx, await mintTicket(token), SETTLE_MS);
    const beforeHeavy = heavyHits(seen).length;
    const mark = seen.length;
    await page.setViewportSize({ width: 1440, height: 900 });
    // matchMedia 变更 → applyDeviceTierDom → tier 由 mobile 变 local → whenHeavyDataAllowed 放行。
    await sleep(Math.max(4000, SETTLE_MS / 2));
    const afterPaths = seen.slice(mark);
    const released = afterPaths.filter((p) => p.startsWith('/api/delegates'));
    results.push({
      case: 'C tier upgrade releases the deferred prefetch (on demand)',
      pass: beforeHeavy === 0 && released.length > 0,
      detail: `heavyBeforeUpgrade=${beforeHeavy} delegatesAfterUpgrade=${released.length}`,
    });
    await ctx.close();
  }

  await browser.close();
  let failed = 0;
  for (const r of results) {
    if (!r.pass) failed += 1;
    console.log(`${r.pass ? 'PASS' : 'FAIL'}  ${r.case}  [${r.detail}]`);
  }
  console.log(`app-cache-device-tier: ${results.length - failed}/${results.length} green base=${BASE}`);
  process.exit(failed === 0 ? 0 : 1);
}

main().catch((e) => {
  console.error('app-cache-device-tier: ERROR', e && e.message ? e.message : e);
  process.exit(1);
});
