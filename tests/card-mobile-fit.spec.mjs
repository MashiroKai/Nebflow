#!/usr/bin/env node
// card-mobile-fit.spec.mjs — Card 工具产出的卡在手机上横向截断（作者 2026-12-12 01:45
// 手机截图报障；当日裁定「①写卡规范 + ②平台卡壳」一起做）。
//
// 缺陷（两层，诊断逐项可复跑）：
//   · 作者侧 —— 卡按桌面宽排版：`grid-template-columns:1fr` 的列下限取网格项自动最小宽，
//     一个 nowrap 长文件名项把整卡 min-content 顶到 ≈392px，手机卡内容区只有 ≈313px；
//   · 平台侧 —— 卡壳 `#nf-wrap{overflow-x:hidden}` 只硬裁：不滚、不缩、不提示，而页面
//     viewport 是 `user-scalable=no`，读者无法自救。
//
// 本 spec 钉住修好之后的行为（真壳：真 index.html 手机层 + 真 ws 路由 + 真 cardRegistry
// 渲染腿 + 真载荷，起法抄 `tests/ask-dock-card-leg.spec.mjs`）：
//   M1 真壳 393×852：卡 iframe 盒宽 = 聊天内容盒宽（不缩到内容宽、也不溢出列）
//   M2 夹具 A（复现卡：grid 1fr + nowrap 文件名行）→ 帧内不可达溢出 = 0，且**不动用**
//      缩放（zoom=1）、不置 `.is-wide`、提示条不显形 —— 纯 CSS 兜底就够的那一类
//   M3 夹具 B（6 列不换行宽表）→ 存在可横滑容器（元素级 `.nf-card-hscroll`；本基线从
//      034851c6d 起表/预格式块由它承载，整卡不再叠第二层滚动）＋父页 `.is-wide` ＋提示文案
//   M4 夹具 C（固定 360px 手机样机）→ 走缩放：0.8 ≤ k < 1、不可达溢出 = 0、高度重报与内容一致
//   M5 393 → 844 旋转：缩放复位为 1 / 滚动撤销 / `.is-wide` 摘除；两拍读数相同（无抖动）
//   M6 桌面 1280：普通卡零变化（无缩放、无 `.is-wide`），卡盒宽仍等于聊天内容盒宽
//   M7 语料扫描：诊断中溢出的 5 张样例卡（bot / D11 / permcard / StandJSON / 020405）
//     逐张断言不可达溢出 = 0，并打印 原生/缩放/滚动 三类计数
//
// 判据口径（唯一一份）：`tests/card-mobile-fit-probe.mjs`。它同时被交付报告里的
// 149 张历史卡全量 sweep 使用，闸门与交付数字不可能各说一套。
// 该探针有三条已登记的反教训（诊断期踩过，写在这里防止有人「修回去」）：
//   1. 裁剪边界是 `#nf-wrap` 的**右缘**（它 overflow-x:hidden 且因卡自带 body padding 而
//      内缩），不是帧宽 —— 拿帧宽当边界会漏报内缩那一段；
//   2. 边界是**绝对坐标右缘**，不是宽度 —— 拿宽度去减右缘会把整卡错判成溢出 22px；
//   3. 自己裁剪/自己滚动的元素以盒右缘为准 —— 把滚动容器的 scrollWidth 计成丢失宽度，
//      正是诊断期 permcard 报 474px phantom 的原因。
//
// 运行：node tests/card-mobile-fit.spec.mjs
// 可选 env：PORT（默认 0 = 内核选空闲口）、CARD_FIT_SHOTS_DIR（截图目录）。

import { chromium } from 'playwright';
import { readFileSync, mkdirSync } from 'node:fs';
import { createServer } from 'node:http';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { installTicketMock, ticketGuard } from './nf-ticket-mock.mjs';
import { probeCardFrame } from './card-mobile-fit-probe.mjs';

const HERE = dirname(fileURLToPath(import.meta.url));
const WEB_DIR = resolve(HERE, '../src/main/resources/web');
const FIXTURES = resolve(HERE, 'fixtures/card-mobile-fit');
const PORT = Number(process.env.PORT || 0);
const SHOTS_DIR = process.env.CARD_FIT_SHOTS_DIR || resolve(HERE, '../evidence/card-mobile-fit/shots');
mkdirSync(SHOTS_DIR, { recursive: true });

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const fixture = (name) => readFileSync(join(FIXTURES, name), 'utf8');

const MIME = {
  '.html': 'text/html; charset=utf-8', '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8', '.css': 'text/css; charset=utf-8',
  '.json': 'application/json', '.svg': 'image/svg+xml', '.png': 'image/png',
  '.woff2': 'font/woff2', '.woff': 'font/woff', '.ttf': 'font/ttf',
};
const server = createServer((req, res) => {
  const url = new URL(req.url, 'http://127.0.0.1');
  let p = decodeURIComponent(url.pathname);
  if (p === '/') p = '/index.html';
  const file = join(WEB_DIR, p);
  if (!file.startsWith(WEB_DIR)) { res.writeHead(403); res.end(); return; }
  try {
    const body = readFileSync(file);
    res.writeHead(200, { 'Content-Type': MIME[file.slice(file.lastIndexOf('.'))] || 'application/octet-stream' });
    res.end(body);
  } catch {
    res.writeHead(404); res.end('not found');
  }
});
await new Promise((r) => server.listen(PORT, '127.0.0.1', r));
const BASE = `http://127.0.0.1:${server.address().port}`;

let pass = 0, fail = 0;
function ok(name, cond, detail = '') {
  console.log(`${cond ? 'PASS' : 'FAIL'}  ${name}${detail ? '  — ' + detail : ''}`);
  if (cond) pass++; else fail++;
}

/** @type {any} */ let ws = null;
let cardSeq = 0;

async function bootPage(browser, { viewport }) {
  const ctx = await browser.newContext({ viewport, colorScheme: 'dark', isMobile: viewport.width < 600, hasTouch: viewport.width < 600, deviceScaleFactor: 2 });
  await ctx.addInitScript(() => {
    localStorage.setItem('nebflow_token', 't'); localStorage.setItem('neblink_token', 't');
    localStorage.setItem('nebflow_locale', 'zh-CN'); localStorage.setItem('neblink_locale', 'zh-CN');
    localStorage.setItem('nebflow_canvas_tabs', JSON.stringify({ v: 2, tabs: [] }));
    localStorage.setItem('neblink_canvas_tabs', JSON.stringify({ v: 2, tabs: [] }));
  });
  const page = await ctx.newPage();
  const errors = [];
  page.on('pageerror', (e) => errors.push(String(e.message || e).slice(0, 300)));
  await page.route('**/api/**', (r) => r.fulfill({ json: {} }));
  await page.route('**/agents/**', (r) => r.fulfill({ json: {} }));
  await page.route(/\/api\/nf-file\?/, async (route) => {
    if (await ticketGuard(route)) return;
    return route.fulfill({ status: 200, contentType: 'text/plain', body: 'x' });
  });
  await installTicketMock(page);
  await page.routeWebSocket(/\/ws/, (s) => {
    ws = s;
    s.onMessage((raw) => {
      let m; try { m = JSON.parse(raw); } catch { return; }
      if (m.type === 'getHistory') s.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0 }));
    });
    s.send(JSON.stringify({ type: 'configData', configured: true, onboarding: 'done', models: [], defaults: {} }));
    s.send(JSON.stringify({ type: 'sessionList', sessions: [{ id: 'sess-1', agentName: 'Nebula', title: 'T', updatedAt: Date.now() }], activeId: 'sess-1', folders: [] }));
  });
  await page.goto(BASE + '/index.html');
  if (viewport.width < 600) await page.waitForFunction(() => document.body.classList.contains('mobile-layer'), { timeout: 20000 });
  else await page.waitForSelector('#activity-bar', { timeout: 15000 });
  await sleep(600);
  return { ctx, page, errors };
}

/** 真 ws 帧：一轮 agentStart → textDelta → toolStart(Card) → toolEnd(真载荷) → done。
 *  每张卡用唯一 label，避免工具行按 label 合并。 */
async function addCard(page, html) {
  const label = `Card\n  (fit-${++cardSeq})`;
  const content = '___CARD_HTML___' + JSON.stringify({ warnings: [], html, title: label });
  const before = await page.evaluate(() => document.querySelectorAll('#chat iframe.html-card-iframe').length);
  ws.send(JSON.stringify({ type: 'agentStart', agentName: 'Nebula', name: 'Nebula' }));
  ws.send(JSON.stringify({ type: 'textDelta', delta: '卡片渲染', round: 1 }));
  ws.send(JSON.stringify({ type: 'toolStart', label, summary: null, content: '' }));
  ws.send(JSON.stringify({ type: 'toolEnd', label, summary: 'rendered', content, isError: false }));
  ws.send(JSON.stringify({ type: 'done', model: 'm', inputTokens: 1, outputTokens: 1 }));
  const got = await page.waitForFunction(
    (n) => document.querySelectorAll('#chat iframe.html-card-iframe').length > n,
    before, { timeout: 8000 },
  ).then(() => true).catch(() => false);
  const iframe = await lastCardIframe(page);
  if (iframe) await iframe.scrollIntoViewIfNeeded().catch(() => {});
  // 等 fit 停下来：连续两拍读数一致才认为稳定（拟真等待，非固定 sleep）
  let prev = '';
  for (let i = 0; i < 24; i++) {
    await sleep(220);
    const cur = await page.evaluate(() => {
      const f = [...document.querySelectorAll('#chat iframe.html-card-iframe')].pop();
      try {
        const d = f.contentDocument;
        const w = d && d.getElementById('nf-wrap');
        return w ? `${w.style.zoom || ''}|${w.style.overflowX || ''}|${d.body.scrollHeight}|${d.querySelectorAll('.nf-card-hscroll').length}` : '';
      } catch { return ''; }
    });
    if (cur && cur === prev) break;
    prev = cur;
  }
  return got;
}

async function frameProbe(page) {
  const fh = await lastCardIframe(page);
  const cf = fh ? await fh.contentFrame() : null;
  if (!cf) return { error: 'no frame' };
  try { return await cf.evaluate(probeCardFrame); } catch (e) { return { error: String(e.message || e).slice(0, 120) }; }
}

/** 最后一张卡的 iframe。**不能**用 `:last-of-type`：每张卡各在自己的 .row 里，
 *  `.html-card-wrap` 在每个 .row 内都是「最后一个 div」，选择器会命中第一张。 */
async function lastCardIframe(page) {
  const handles = await page.$$('#chat .html-card-wrap iframe.html-card-iframe');
  return handles.length ? handles[handles.length - 1] : null;
}

/** 父页侧读数：卡壳 / 提示条 / 卡盒宽 / 聊天内容盒宽（M1 口径）。 */
const parentProbe = (page) => page.evaluate(() => {
  const wrap = [...document.querySelectorAll('#chat .html-card-wrap')].pop();
  const iframe = wrap ? wrap.querySelector('iframe.html-card-iframe') : null;
  const hint = wrap ? wrap.querySelector('.html-card-wide-hint') : null;
  const chat = document.querySelector('#chat');
  const ccs = chat ? getComputedStyle(chat) : null;
  const chatContentW = chat && ccs ? chat.clientWidth - parseFloat(ccs.paddingLeft) - parseFloat(ccs.paddingRight) : 0;
  return {
    hasWrap: !!wrap,
    isWide: !!(wrap && wrap.classList.contains('is-wide')),
    hintDisplay: hint ? getComputedStyle(hint).display : null,
    // 右缘渐隐是 ::after 伪元素：桌面关断必须同样按设备语义（触屏横屏保留）。
    hintAfterDisplay: wrap ? getComputedStyle(wrap, '::after').display : null,
    coarsePointer: window.matchMedia('(pointer: coarse)').matches,
    fineHover: window.matchMedia('(hover: hover) and (pointer: fine)').matches,
    hintText: hint ? hint.textContent : null,
    wrapW: wrap ? Math.round(wrap.getBoundingClientRect().width) : 0,
    wrapRight: wrap ? Math.round(wrap.getBoundingClientRect().right) : 0,
    iframeW: iframe ? Math.round(iframe.getBoundingClientRect().width) : 0,
    iframeH: iframe ? Math.round(iframe.getBoundingClientRect().height) : 0,
    chatContentW: Math.round(chatContentW),
    chatRight: chat ? Math.round(chat.getBoundingClientRect().right) : 0,
  };
});

async function shot(page, name) {
  try { await page.screenshot({ path: join(SHOTS_DIR, name + '.png'), fullPage: false }); } catch { /* ignore */ }
}

// 夹具 C 的样机固定宽（与 tests/fixtures/card-mobile-fit/phone-mockup.html 同步；
// M5a 用它把 fit 的 zoom 比钉在几何值上，而不是「只要小于 1 就算过」）。
const FIXTURE_C_W = 400;

// 语料（诊断中溢出的 5 张：作者数据根的原样副本）
const CORPUS = ['corpus-bot.html', 'corpus-d11.html', 'corpus-permcard.html', 'corpus-standjson.html', 'corpus-020405.html'];

// 夹具 D（第二批 ②，2026-12-12）：固定 520px 内容块 —— k≈0.6 < 0.8 的 zoom 下限，
// 整卡横滑分支的唯一夹具。宽度必须是硬的（见 fixtures/fixed-wide-block.html）。
const FIXTURE_D_W = 520;

// ═══════════════════════════════════════════════════════════════════════════
const browser = await chromium.launch();
const counts = { native: 0, zoom: 0, scroll: 0 };
try {
  // ── 手机档 393×852 ──
  const { page, errors } = await bootPage(browser, { viewport: { width: 393, height: 852 } });

  // M1 真壳几何：卡盒宽 = 聊天内容盒宽
  await addCard(page, fixture('corpus-bot.html'));
  const p1 = await parentProbe(page);
  ok('M1 真壳 393×852：卡 iframe 盒宽 = 聊天内容盒宽（不缩到内容宽、不溢出列）',
    p1.hasWrap && p1.chatContentW > 0 && Math.abs(p1.iframeW - (p1.chatContentW - 2)) <= 1.5 && p1.wrapRight <= p1.chatRight + 1,
    JSON.stringify(p1));
  ok('M1b 真壳载入零 pageerror', errors.length === 0, errors.slice(0, 2).join(' | '));

  // M2 夹具 A：纯 CSS 兜底就该够 —— 不缩放、不横滑、无宽提示
  const a = await frameProbe(page);
  ok('M2a 夹具 A（复现卡）帧内不可达溢出 = 0', a.unreach === 0, JSON.stringify({ unreach: a.unreach, raw: a.raw, worst: a.worst, mode: a.mode, err: a.error }));
  ok('M2b 夹具 A 不动用缩放、不横滑（原生排版即适配）', a.zoom === 1 && a.wrapScroll === false, JSON.stringify({ zoom: a.zoom, wrapOx: a.wrapOx }));
  ok('M2c 夹具 A 父页无 .is-wide、提示条不显形', p1.isWide === false && p1.hintDisplay === 'none', JSON.stringify({ isWide: p1.isWide, hintDisplay: p1.hintDisplay }));
  counts.native++;
  await shot(page, 'm2-393-fixture-a');

  // M3 夹具 B：6 列宽表 —— 内容可达（元素级局部横滑）＋ 父页宽提示
  await addCard(page, fixture('wide-table.html'));
  const b = await frameProbe(page);
  const p3 = await parentProbe(page);
  const reachable = (b.innerScrollers > 0) || b.wrapScroll === true;
  ok('M3a 夹具 B 宽表内容可达（存在可横滑容器：元素级 .nf-card-hscroll 或整卡横滑）', reachable, JSON.stringify({ innerScrollers: b.innerScrollers, wrapScroll: b.wrapScroll, wrapOx: b.wrapOx }));
  ok('M3b 夹具 B 父页置 .is-wide 且提示条显形（zh 文案）', p3.isWide === true && p3.hintDisplay === 'flex' && p3.hintText === '内容较宽 · 可左右滑动', JSON.stringify({ isWide: p3.isWide, hintDisplay: p3.hintDisplay, hintText: p3.hintText }));
  ok('M3c 夹具 B 不可达溢出 = 0', b.unreach === 0, JSON.stringify({ unreach: b.unreach, raw: b.raw, worst: b.worst }));
  counts.native++;
  await shot(page, 'm3-393-fixture-b');

  // M4 夹具 C：固定宽样机 —— 缩放适配（0.8 ≤ k < 1），且高度重报与内容一致
  await addCard(page, fixture('phone-mockup.html'));
  const c = await frameProbe(page);
  const p4 = await parentProbe(page);
  ok('M4a 夹具 C 走缩放适配且 0.8 ≤ k < 1', c.mode === 'zoom' && c.zoom >= 0.8 && c.zoom < 1, JSON.stringify({ mode: c.mode, zoom: c.zoom, wrapOx: c.wrapOx }));
  ok('M4b 夹具 C 缩放后不可达溢出 = 0', c.unreach === 0, JSON.stringify({ unreach: c.unreach, raw: c.raw, worst: c.worst }));
  ok('M4c 夹具 C 高度重报与内容一致（iframe 高 ≥ 内容高 - 4，且非占位 150px）',
    p4.iframeH >= c.bodyScrollH - 4 && p4.iframeH > 200, JSON.stringify({ iframeH: p4.iframeH, bodyScrollH: c.bodyScrollH }));
  counts.zoom++;
  await shot(page, 'm4-393-fixture-c');

  // M5 旋转 393 → 844（横向）：fit 必须在帧宽变化时重算，ratio 由几何决定，
  //    且不得粘滞（宽盒下必须复位为 1）、不得抖动（幂等）。
  //    注意：手机层在 844 宽仍是窄对话列（实测 chatContentW≈352），所以「旋转后必然
  //    复位」在本档并不成立 —— 断言直接钉几何关系：zoom = min(1, 可用宽/样机宽)。
  //    真正的复位腿在 M5e（宽盒 ⇒ 必须回到 1）。
  await page.setViewportSize({ width: 844, height: 390 });
  await sleep(700);
  const r1 = await frameProbe(page);
  const q1 = await parentProbe(page);
  await sleep(700);
  const r2 = await frameProbe(page);
  const q2 = await parentProbe(page);
  const expected = Math.min(1, (q2.chatContentW - 2) / FIXTURE_C_W);
  ok('M5a 旋转后 fit 按新可用宽重算：zoom = min(1, 可用宽/样机宽)',
    Math.abs(r2.zoom - expected) <= 0.02,
    JSON.stringify({ zoom: r2.zoom, expected: Math.round(expected * 1000) / 1000, chatContentW: q2.chatContentW, unreach: r2.unreach, raw: r2.raw }));
  ok('M5b 旋转后无整卡横滑（滚动撤销）', r2.wrapScroll === false, JSON.stringify({ wrapOx: r2.wrapOx, wrapScroll: r2.wrapScroll }));
  ok('M5c 旋转后 .is-wide 摘除、提示条收回', q2.isWide === false && q2.hintDisplay === 'none', JSON.stringify({ isWide: q2.isWide, hintDisplay: q2.hintDisplay }));
  ok('M5d fit 幂等：两拍读数完全一致（无抖动循环）',
    JSON.stringify([r1.zoom, r1.wrapOx, r1.unreach, q1.isWide]) === JSON.stringify([r2.zoom, r2.wrapOx, r2.unreach, q2.isWide]),
    JSON.stringify({ t1: [r1.zoom, r1.wrapOx, r1.unreach, q1.isWide], t2: [r2.zoom, r2.wrapOx, r2.unreach, q2.isWide] }));
  await shot(page, 'm5-844-fixture-c');

  // M7 语料扫描：诊断期溢出的 5 张，逐张不可达溢出 = 0 + 三类计数
  const corpusRows = [];
  for (const name of CORPUS) {
    await page.setViewportSize({ width: 393, height: 852 });
    await sleep(300);
    await addCard(page, fixture(name));
    const r = await frameProbe(page);
    const pr = await parentProbe(page);
    corpusRows.push({ name, mode: r.mode, unreach: r.unreach, raw: r.raw, zoom: r.zoom, wrapScroll: r.wrapScroll, inner: r.innerScrollers, isWide: pr.isWide });
    if (r.mode === 'zoom') counts.zoom++;
    else if (r.mode === 'scroll') counts.scroll++;
    else counts.native++;
    ok(`M7 ${name} 不可达溢出 = 0`, r.unreach === 0, JSON.stringify({ mode: r.mode, unreach: r.unreach, raw: r.raw, worst: r.worst, zoom: r.zoom }));
    if (name === 'corpus-d11.html') await shot(page, 'm7-393-corpus-d11');
  }
  console.log('  语料分类计数 ' + JSON.stringify(counts));
  console.log('  语料明细 ' + JSON.stringify(corpusRows));

  // M8 夹具 D（第二批 ②）：固定 520px 版面 —— zoom 缩不到下限 ⇒ 整卡横滑分支
  //   这条腿此前没有夹具守着：夹具 A 走 CSS 兜底、B 走元素级 `.nf-card-hscroll`、
  //   C 走 zoom，三条腿都不产生「`#nf-wrap` 自己是横滑容器」。
  await page.setViewportSize({ width: 393, height: 852 });
  await sleep(300);
  await addCard(page, fixture('fixed-wide-block.html'));
  const d = await frameProbe(page);
  const pd = await parentProbe(page);
  ok('M8a 夹具 D 走整卡横滑分支：#nf-wrap overflow-x=auto 且 scrollWidth > clientWidth',
    d.wrapScroll === true && d.wrapOx === 'auto' && d.wrapScrollW > d.wrapClientW + 1,
    JSON.stringify({ wrapScroll: d.wrapScroll, wrapOx: d.wrapOx, sw: d.wrapScrollW, cw: d.wrapClientW, mode: d.mode, zoom: d.zoom }));
  ok('M8b 夹具 D 未走缩放（k < 0.8 不可用）：zoom = 1',
    d.zoom === 1, JSON.stringify({ zoom: d.zoom, mode: d.mode }));
  ok('M8c 夹具 D 父页置 .is-wide 且提示条显形（zh 文案）',
    pd.isWide === true && pd.hintDisplay === 'flex' && pd.hintText === '内容较宽 · 可左右滑动',
    JSON.stringify({ isWide: pd.isWide, hintDisplay: pd.hintDisplay, hintText: pd.hintText }));
  ok('M8d 夹具 D 不可达溢出 = 0（整卡一次可达；raw 仍记录几何超量）',
    d.unreach === 0 && d.raw > 100, JSON.stringify({ unreach: d.unreach, raw: d.raw, worst: d.worst }));
  const dScroll = await lastCardIframe(page).then(async (fh) => {
    const cf = fh ? await fh.contentFrame() : null;
    if (!cf) return null;
    return cf.evaluate(() => {
      const w = document.getElementById('nf-wrap');
      w.scrollLeft = 1e6;
      return { sl: w.scrollLeft, sw: w.scrollWidth, cw: w.clientWidth };
    });
  });
  ok('M8e 夹具 D 可横滑到最右（右端内容真实可达，不是只声明可滚）',
    !!dScroll && dScroll.sl > 0 && dScroll.sl + dScroll.cw >= dScroll.sw - 1,
    JSON.stringify(dScroll));
  counts.scroll++;
  await shot(page, 'm8-393-fixture-d');
  // 转宽：fit 必须按新几何重算（不粘滞）。844×390 是**触屏横屏**：手机页面层
  // 已让位给桌面壳，但设备语义仍是触屏（pointer: coarse）——整卡横滑还在，提示条
  // 与右缘渐隐就必须留（退回 2 修复点：门槛按设备语义，不按 body.mobile-layer）。
  await page.setViewportSize({ width: 844, height: 390 });
  await sleep(900);
  const d2 = await frameProbe(page);
  const pd2 = await parentProbe(page);
  ok('M8f 触屏横屏 844×390：fit 按新几何重算，整卡横滑仍在且提示条/右缘渐隐显形',
    d2.zoom === 1 && (d2.wrapScroll ? d2.wrapOx === 'auto' : d2.wrapOx === 'hidden') &&
      pd2.isWide === true && pd2.hintDisplay === 'flex' && pd2.hintAfterDisplay !== 'none' &&
      pd2.coarsePointer === true,
    JSON.stringify({ isWide: pd2.isWide, hintDisplay: pd2.hintDisplay, hintAfter: pd2.hintAfterDisplay, coarse: pd2.coarsePointer, fineHover: pd2.fineHover, zoom: d2.zoom, wrapOx: d2.wrapOx, wrapScroll: d2.wrapScroll, iframeW: pd2.iframeW }));
  ok('M8f2 触屏横屏下提示条文案仍是 zh 可滑动句（不是空盒子）',
    pd2.hintDisplay === 'flex' && (pd2.hintText || '').includes('可左右滑动'),
    JSON.stringify({ hintDisplay: pd2.hintDisplay, hintText: pd2.hintText }));
  await shot(page, 'm8-844-fixture-d');
  await page.context().close();

  // M6 桌面 1280：普通卡零变化
  const desk = await bootPage(browser, { viewport: { width: 1280, height: 900 } });
  await addCard(desk.page, fixture('corpus-bot.html'));
  const p6 = await parentProbe(desk.page);
  const m6 = await frameProbe(desk.page);
  ok('M6a 桌面 1280 普通卡零变化（无缩放、无 .is-wide、无整卡横滑）',
    m6.zoom === 1 && p6.isWide === false && m6.wrapScroll === false && p6.hintDisplay === 'none',
    JSON.stringify({ zoom: m6.zoom, isWide: p6.isWide, wrapScroll: m6.wrapScroll, hintDisplay: p6.hintDisplay }));
  ok('M6b 桌面 1280 桌面排版下不可达溢出 = 0', m6.unreach === 0, JSON.stringify({ unreach: m6.unreach, raw: m6.raw }));
  ok('M6c 桌面 1280 卡盒宽仍 = 聊天内容盒宽', Math.abs(p6.iframeW - (p6.chatContentW - 2)) <= 1.5, JSON.stringify({ iframeW: p6.iframeW, chatContentW: p6.chatContentW }));
  ok('M6d 桌面档零 pageerror', desk.errors.length === 0, desk.errors.slice(0, 2).join(' | '));
  // M5e 复位腿：同一张固定宽样机卡，宽盒（桌面 1280，卡盒 ≈480）下必须回到 zoom=1
  //  —— 决策按当前可用宽现算，不粘滞、不记忆手机档的结果。
  await addCard(desk.page, fixture('phone-mockup.html'));
  const m5e = await frameProbe(desk.page);
  const q5e = await parentProbe(desk.page);
  ok('M5e 宽盒复位：桌面档同一张样机卡 zoom=1、无 .is-wide、不可达溢出 = 0',
    m5e.zoom === 1 && q5e.isWide === false && m5e.unreach === 0,
    JSON.stringify({ zoom: m5e.zoom, isWide: q5e.isWide, unreach: m5e.unreach, chatContentW: q5e.chatContentW, mode: m5e.mode }));
  await shot(desk.page, 'm6-1280-fixture-a');
  // M8g 转宽撤销腿（夹具 D）：手机档是整卡横滑的卡，换到桌面档（卡盒 480）后
  //     整卡横滑必须撤销、改走缩放；同时 1280×900 鼠标环境（hover+fine）必须零侵入：
  //     提示条与右缘渐隐都不出现，且不能靠砍掉几何/改测量来实现。
  await addCard(desk.page, fixture('fixed-wide-block.html'));
  const d3 = await frameProbe(desk.page);
  const q3 = await parentProbe(desk.page);
  ok('M8g 桌面 1280 鼠标：整卡横滑撤销改走缩放（0.8 ≤ k < 1）、无 .is-wide、提示条不出现',
    d3.wrapScroll === false && d3.wrapOx === 'hidden' && d3.zoom >= 0.8 && d3.zoom < 1 &&
      d3.unreach === 0 && q3.isWide === false && q3.hintDisplay === 'none' &&
      q3.fineHover === true && q3.coarsePointer === false,
    JSON.stringify({ wrapOx: d3.wrapOx, wrapScroll: d3.wrapScroll, zoom: d3.zoom, unreach: d3.unreach, isWide: q3.isWide, hintDisplay: q3.hintDisplay, fineHover: q3.fineHover, coarse: q3.coarsePointer, chatContentW: q3.chatContentW }));
  // M8g2 桌面 CSS 闸门（不依赖 fit 是否真的置类）：在 1280 鼠标环境强行挂上
  //      `.is-wide`，提示条与右缘渐隐仍必须 display:none —— 设备语义关断的单点证明。
  const deskGate = await desk.page.evaluate(() => {
    const wrap = [...document.querySelectorAll('#chat .html-card-wrap')].pop();
    if (!wrap) return null;
    const hint = wrap.querySelector('.html-card-wide-hint');
    wrap.classList.add('is-wide');
    const r = {
      hint: hint ? getComputedStyle(hint).display : null,
      after: getComputedStyle(wrap, '::after').display,
      coarse: window.matchMedia('(pointer: coarse)').matches,
    };
    wrap.classList.remove('is-wide');
    return r;
  });
  ok('M8g2 桌面 CSS 闸门：强行挂 .is-wide 时提示条与右缘渐隐仍 display:none（触屏语义不成立）',
    !!deskGate && deskGate.hint === 'none' && deskGate.after === 'none' && deskGate.coarse === false,
    JSON.stringify(deskGate));
  await shot(desk.page, 'm8g-1280-fixture-d');
  await desk.page.context().close();
} finally {
  await browser.close();
  server.close();
}

console.log(`\nCARD MOBILE FIT: ${pass} pass / ${fail} fail   (fixtures: native ${counts.native} / zoom ${counts.zoom} / scroll ${counts.scroll})`);
process.exit(fail === 0 ? 0 : 1);
