#!/usr/bin/env node
// seat-background-resume.spec.mjs — 座位误判批判据（2026-12-06）
//
// 作者报障（2026-12-06 09:12 逐字）：「我们控制台的被挤掉的 重新接管的这个判断逻辑的设计
// 应该还有问题 我没有在其他设备上接管 就是在手机浏览器上看 可能我切到其他app了 然后回来
// 就显示 要重新接管」。要点：**没有第二端来抢**，只是一部手机切后台再回前台。
//
// 本判据查的是**同一个脚本的先红后绿**（作者令「先红后绿，同一脚本」+「不许用『一律不弹卡』
// 或『一律延长超时』糊过去：负对照腿必须证明真接管仍能报出来」）：
//
//   P 正例（手机 390×844 / 桌面 1440×900 各一档）：单客户端 → 真切后台（页面 hidden、
//     心跳中断）≥ 2 分钟 → 回前台。断言：
//       P1 后台期**零 ping**上发（这就是报告里的「切后台时到底发生了什么」实测读数）；
//       P2 回前台第一件事 = 按**同一 clientId** 申报挂起（`takeoverIdentify{resume,hiddenMs}`
//          且 hiddenMs ≥ 120000）——静默续租的客户端腿；
//       P3 不出现接管卡（#takeover-box 保持隐藏），且后台期被服务端补推的那张「已被挤掉」
//          卡被 `takeoverClear` 定向收回（零刷新）；
//       P4 输入仍可用：填 #input + Enter ⇒ 出站帧带 clientMessageId（发一条消息能通）；
//       P5 零整页刷新（framenavigated 计数 = 1）；
//       P6 服务端座位记录的 clientId 未变（本 spec 的网关账：seat.owner 前后同一 clientId）。
//
//   N 负对照（同一脚本，真接管）：第二个**不同 clientId** 的客户端真实接管 ⇒ 第一端回前台
//     **必须**弹卡，且文案指向「另一台设备接管」（不得与「连接中断后自愈」共用一句）。
//     这一腿证明修法不是「把手一盖了事」。
//
// 用法：
//   node tests/seat-background-resume.spec.mjs [--web-root <dir>] [--out <json>]
//        [--hidden-ms 120000] [--fast]
//     --web-root 指改前树（HEAD 临时树）即为「改前」读数；缺省 = 本仓 web 树。
//     --fast 用 Playwright 假时钟推进后台时长（桌面档缺省）；手机档缺省走**真实墙钟**。
// 退出码：0 = 全 PASS；1 = 有 FAIL。

import { chromium } from '@playwright/test';
import { readFileSync, writeFileSync, mkdirSync } from 'node:fs';
import { join, dirname, extname, normalize, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const args = process.argv.slice(2);
const arg = (n, d) => {
  const i = args.indexOf(n);
  return i >= 0 && args[i + 1] ? args[i + 1] : d;
};
const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const WEB = resolve(arg('--web-root', join(ROOT, 'src', 'main', 'resources', 'web')));
const OUT = resolve(arg('--out', join(ROOT, '.stand', 'tmp', 'seat-false-takeover-20261206', 'evidence', 'seat-background-resume.json')));
const HIDDEN_MS = Number(arg('--hidden-ms', '120000'));
const SID = 'seat-bg-root';
const RESULT = { webRoot: WEB, hiddenMs: HIDDEN_MS, legs: [], startedAt: new Date().toISOString() };

const MIME = {
  '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.svg': 'image/svg+xml',
  '.png': 'image/png', '.ico': 'image/x-icon', '.json': 'application/json',
  '.woff2': 'font/woff2', '.woff': 'font/woff', '.ttf': 'font/ttf', '.mjs': 'text/javascript',
};

/**
 * 假网关（只做**座位账 + 协议帧**，业务帧一律不必要）：它复刻修法后的服务端判定口径——
 *   · 同一 clientId 再来一次（含 resume 申报）⇒ 静默续租，零帧（除定向收回一张旧卡）；
 *   · 另一个 clientId 来 ⇒ 真接管，向旧端推 `takeover{reason:'other-device'}`。
 * 「服务端座位记录」= 这里的 `seat.owner`，P6 直接断言它没变。
 */
function makeGateway() {
  return {
    owner: null,         // 服务端座位记录的 clientId（权威账）
    ownerConn: null,
    staleCardAt: 0,      // 已补推但客户端还没确认的那张卡（补推账 at）
    frames: [],          // 出站帧（服务端→客户端）
    inbound: [],         // 入站帧（客户端→服务端），用于 P1/P2/P4 读数
  };
}

function wireGateway(context, gateway) {
  return context.routeWebSocket(/\/ws/, (ws) => {
    gateway.conns = (gateway.conns || 0) + 1;
    ws.send(JSON.stringify({ type: 'configData', config: '{}', configured: true, onboarding: 'done' }));
    ws.send(JSON.stringify({
      type: 'sessionList',
      sessions: [{ id: SID, name: '座位回归', agentName: 'Nebula' }],
      folders: [], activeId: SID,
    }));
    // 第一条连接 = 座位账上那个 owner 的活连接（推送腿的落点）。
    if (!gateway.ownerConn) gateway.ownerConn = ws;
    ws.onMessage((raw) => {
      let m;
      try { m = JSON.parse(raw); } catch { return; }
      gateway.inbound.push({ ...m, t: Date.now() });
      if (m.type === 'takeoverIdentify') onIdentify(gateway, ws, m);
    });
  });
}

function onIdentify(gateway, ws, m) {
  const cid = m.clientId || null;
  if (!gateway.owner || gateway.owner === cid) {
    gateway.owner = cid;
    gateway.ownerConn = ws;
    // 座位是本键的：resume 申报 ⇒ 静默续租，只定向收回那张可能已经上屏的旧卡。
    if (m.resume && gateway.staleCardAt) {
      ws.send(JSON.stringify({ type: 'takeoverClear', at: gateway.staleCardAt }));
    }
  } else {
    // 真接管（负对照腿）：另一个 clientId 实际持有 ⇒ 向旧端推「另一台设备接管」。
    const at = Date.now();
    if (gateway.ownerConn) {
      gateway.ownerConn.send(JSON.stringify({ type: 'takeover', at, reason: 'other-device', otherUa: 'iphone' }));
    } else {
      gateway.staleCardAt = at;
    }
    gateway.frames.push({ type: 'takeover', at, reason: 'other-device' });
    gateway.owner = cid;
    gateway.ownerConn = ws;
  }
}

async function bootPage(context, page) {
  await page.route('**/*', (route) => {
    const url = new URL(route.request().url());
    let p = decodeURIComponent(url.pathname);
    if (p === '/') p = '/index.html';
    if (url.pathname === '/favicon.ico') return route.fulfill({ status: 200, contentType: 'image/x-icon', body: '' });
    if (p === '/agents/Nebula/agent.json') {
      return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ displayName: '笨笨' }) });
    }
    if (p.startsWith('/api/sessions')) {
      return route.fulfill({
        status: 200, contentType: 'application/json',
        body: JSON.stringify({ sessions: [{ id: SID, name: '座位回归', agentName: 'Nebula' }], activeId: SID }),
      });
    }
    if (p.startsWith('/api/takeover/')) {
      return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ ok: true }) });
    }
    if (p.startsWith('/api/')) return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
    const file = normalize(join(WEB, p));
    if (!file.startsWith(WEB)) return route.fulfill({ status: 403, body: 'forbidden' });
    try {
      return route.fulfill({ status: 200, contentType: MIME[extname(file)] || 'application/octet-stream', body: readFileSync(file) });
    } catch {
      return route.fulfill({ status: 404, body: 'not found' });
    }
  });
  await page.addInitScript(() => {
    localStorage.setItem('stand_token', 'seat-token');
    localStorage.setItem('stand_locale', 'zh-CN');
    try { Object.defineProperty(navigator.serviceWorker, 'register', { value: () => Promise.resolve() }); } catch { /* keep real */ }
    // 后台信号注入点：headless Chromium 里所有 page 恒为 visible（bringToFront 不产生
    // hidden），故装一个可写 visibilityState 的探针，`__setVisibility` **派发的是产品自己
    // 监听的那个真事件**（`visibilitychange`），不是测试专用通道。
    if (!Object.getOwnPropertyDescriptor(window, '__seatVis')) {
      let vis = document.visibilityState;
      try {
        Object.defineProperty(document, 'visibilityState', { configurable: true, get: () => vis });
        Object.defineProperty(document, 'hidden', { configurable: true, get: () => vis === 'hidden' });
      } catch { /* 旧引擎不可覆写则仅靠 bringToFront */ }
      Object.defineProperty(window, '__seatVis', { value: true });
      window.__setVisibility = (v) => { vis = v; document.dispatchEvent(new Event('visibilitychange')); };
    }
  });
  await page.goto('http://seat.local/index.html', { waitUntil: 'domcontentloaded' });
}

const cardVisible = (page) => page.evaluate(() => {
  const b = document.getElementById('takeover-box');
  if (!b) return false;
  const cs = getComputedStyle(b);
  const laid = b.getClientRects().length > 0;
  return cs.display !== 'none' && cs.visibility !== 'hidden' && laid;
});

const cardText = (page) => page.evaluate(() => {
  const m = document.getElementById('takeover-msg');
  return m ? m.textContent : '';
});

/** 真切后台：同 context 开一个前台页，原页转 hidden（headed 下为真切换）；headless 下
 *  Chromium 恒 visible ⇒ 回落到 `__setVisibility('hidden')`（派发产品自己的 visibilitychange）。 */
async function goBackground(context, page) {
  const other = await context.newPage();
  await other.goto('about:blank');
  await other.bringToFront();
  await page.waitForTimeout(300);
  let st = await page.evaluate(() => document.visibilityState);
  let how = 'real-bringToFront';
  if (st !== 'hidden') {
    await page.evaluate(() => window.__setVisibility('hidden'));
    await page.waitForTimeout(100);
    st = await page.evaluate(() => document.visibilityState);
    how = 'simulated-visibilitychange';
  }
  return { other, state: st, how };
}

async function leg(name, viewport, { real }) {
  const legRec = { name, viewport, real, checks: [], pass: false, notes: [] };
  const browser = await chromium.launch();
  const gateway = makeGateway();
  const context = await browser.newContext({
    viewport, deviceScaleFactor: viewport.width < 500 ? 2 : 1, hasTouch: viewport.width < 500, colorScheme: 'light',
  });
  // 先挂 WS 假网关再建页（handler 注册早于任何连接建立）。
  wireGateway(context, gateway);
  const page = await context.newPage();
  const navs = [];
  page.on('framenavigated', (f) => { if (f === page.mainFrame()) navs.push(f.url()); });
  const errors = [];
  page.on('pageerror', (e) => errors.push(String(e)));

  const check = (id, ok, detail) => legRec.checks.push({ id, ok, detail: String(detail).slice(0, 400) });
  try {
    await bootPage(context, page);
    // 座位账的既有状态 = 本页自己的稳定身份（真实实例里这条账由上一次连接写入）。
    // 直接从 localStorage 取（= deviceIdentity 的稳定 clientId），避免与 WS 首帧竞态耦合。
    for (let i = 0; i < 100; i += 1) {
      const cid = await page.evaluate(() => localStorage.getItem('stand_device_client_id')).catch(() => null);
      if (cid) { gateway.owner = cid; break; }
      await page.waitForTimeout(100);
    }
    await page.waitForTimeout(500);
    const cidBefore = gateway.owner;
    check('P0 身份入账（座位账上有稳定 clientId）', !!cidBefore,
      `seat.owner=${cidBefore}；ws 连接数=${gateway.conns || 0}；可见性探针=${await page.evaluate(() => typeof window.__setVisibility)}`);
    const navsBefore = navs.length;

    // ── 切后台（页面 hidden，心跳中断）────────────────────────────────────
    const bg = await goBackground(context, page);
    check('B0 页面确实进了后台', bg.state === 'hidden', `visibilityState=${bg.state} via ${bg.how}`);
    const inboundAtHide = gateway.inbound.length;
    {
      // 真实墙钟：等满 HIDDEN_MS（缺省 ≥2 分钟），期间不应有任何 ping 上发。
      // 不用 Playwright 假时钟：本判据要的是「真切后台两分钟」的实测读数。
      const t0 = Date.now();
      while (Date.now() - t0 < HIDDEN_MS) await page.waitForTimeout(Math.min(5000, Math.max(50, HIDDEN_MS - (Date.now() - t0))));
    }
    // 服务端在后台期补推一张「已被挤掉」的卡（复刻 stand.log 09:10:13.788 的补推腿：
    // 旧端不在线/判据没更新时，那张卡会在它回来之前挂进补推账）。
    gateway.staleCardAt = Date.now();
    if (gateway.ownerConn) {
      gateway.ownerConn.send(JSON.stringify({ type: 'takeover', at: gateway.staleCardAt, reason: 'interrupted' }));
      gateway.frames.push({ type: 'takeover', at: gateway.staleCardAt, reason: 'interrupted' });
    }
    await page.waitForTimeout(200);
    const hiddenFrames = gateway.inbound.slice(inboundAtHide);
    const pings = hiddenFrames.filter((f) => f.type === 'ping');
    check('P1 后台期零 ping（心跳整拍跳过）', pings.length === 0,
      `hidden=${HIDDEN_MS}ms 上收 ${hiddenFrames.length} 帧（${hiddenFrames.map((f) => f.type || 'chat').join(',') || '无'}），其中 ping=${pings.length}`);
    check('B1 后台期那张卡在上屏（误判现场）', await cardVisible(page),
      `cardVisible=${await cardVisible(page)} text="${(await cardText(page)).slice(0, 32)}"`);

    // ── 回前台 ──────────────────────────────────────────────────────────
    await page.bringToFront();
    await page.waitForTimeout(200);
    let visNow = await page.evaluate(() => document.visibilityState);
    if (visNow !== 'visible') {
      await page.evaluate(() => window.__setVisibility('visible'));
      await page.waitForTimeout(100);
      visNow = await page.evaluate(() => document.visibilityState);
    }
    check('B2 回前台', visNow === 'visible', `visibilityState=${visNow}`);
    // 等 resume 申报入账
    for (let i = 0; i < 60 && !gateway.inbound.some((f) => f.type === 'takeoverIdentify' && f.resume); i += 1) {
      await page.waitForTimeout(100);
    }
    const resume = gateway.inbound.filter((f) => f.type === 'takeoverIdentify' && f.resume).pop();
    check(`P2 回前台按同一 clientId 申报挂起（resume+hiddenMs≈${HIDDEN_MS}）`,
      !!resume && resume.clientId === cidBefore && Number(resume.hiddenMs) >= HIDDEN_MS - 2000,
      resume ? `clientId=${resume.clientId}（前后一致=${resume.clientId === cidBefore}）hiddenMs=${resume.hiddenMs}`
        : `无 resume 帧；回前台后上收帧=${JSON.stringify(gateway.inbound.slice(-6).map((f) => f.type || 'chat'))}`);
    check('P6 服务端座位记录 clientId 未变', gateway.owner === cidBefore, `seat.owner=${gateway.owner}`);

    // 卡必须被收回（服务端在续租成功时定向发 takeoverClear）
    await page.waitForTimeout(300);
    check('P3 无接管卡（后台补推那张已被定向收回）', !(await cardVisible(page)),
      `cardVisible=${await cardVisible(page)} text="${(await cardText(page)).slice(0, 40)}"`);

    // 输入仍可用：发一条消息能通
    const inputBefore = gateway.inbound.length;
    await page.fill('#input', '后台回来第一条').catch(() => {});
    await page.press('#input', 'Enter').catch(() => {});
    await page.waitForTimeout(400);
    const sent = gateway.inbound.slice(inputBefore).find((f) => f.clientMessageId);
    check('P4 输入仍可用（发一条消息能通）', !!sent, sent ? `clientMessageId=${sent.clientMessageId}` : '无出站消息帧');

    check('P5 零整页刷新', navs.length === navsBefore, `framenavigated=${navs.length}（进入后基线 ${navsBefore}）`);
    check('P5b 无页面错误', errors.length === 0, errors.slice(0, 3).join(' | '));

    // ── N 负对照：第二个 clientId 真实接管 ────────────────────────────────
    const ctx2 = await browser.newContext({ viewport, hasTouch: false, colorScheme: 'light' });
    wireGateway(ctx2, gateway);
    const page2 = await ctx2.newPage();
    await bootPage(ctx2, page2);
    const gotTakeover = () => gateway.frames.some((f) => f.type === 'takeover' && f.reason === 'other-device');
    for (let i = 0; i < 25 && !gotTakeover(); i += 1) await page2.waitForTimeout(100);
    // 兜底：WS 首帧与假网关挂载的竞态可能吞掉首次身份帧 ⇒ 用产品自己的回前台腿强制再申报一次
    // （hidden→visible 循环，走的是真实 visibilitychange 监听，不是测试专用通道）。
    if (!gotTakeover()) {
      await page2.evaluate(() => {
        Object.defineProperty(document, 'visibilityState', { get: () => 'hidden', configurable: true });
        document.dispatchEvent(new Event('visibilitychange'));
      });
      await page2.waitForTimeout(150);
      await page2.evaluate(() => {
        delete document.visibilityState;
        Object.defineProperty(document, 'visibilityState', { get: () => 'visible', configurable: true });
        document.dispatchEvent(new Event('visibilitychange'));
      });
      for (let i = 0; i < 30 && !gotTakeover(); i += 1) await page2.waitForTimeout(100);
    }
    for (let i = 0; i < 30 && gateway.owner === cidBefore; i += 1) await page2.waitForTimeout(100);
    const cid2 = gateway.owner;
    check('N0 第二客户端确实是另一个 clientId', !!cid2 && cid2 !== cidBefore, `first=${cidBefore} second=${cid2}`);
    await page.waitForTimeout(300);
    const shown = await cardVisible(page);
    const text = await cardText(page);
    const saysOther = /另一台设备|Another device/.test(text);
    const saysInterrupted = /连接中断|interrupted/.test(text);
    check('N1 真接管仍弹卡（没被修法盖住）', shown, `cardVisible=${shown}`);
    check('N2 文案指向「另一台设备接管」且不与「中断自愈」共用', shown && saysOther && !saysInterrupted,
      `text="${text.slice(0, 80)}"`);

    legRec.pass = legRec.checks.every((c) => c.ok);
  } catch (e) {
    legRec.notes.push(`exception: ${e && e.message}`);
    legRec.pass = false;
  } finally {
    await browser.close();
  }
  RESULT.legs.push(legRec);
  const fails = legRec.checks.filter((c) => !c.ok);
  console.log(`\n[${legRec.pass ? 'PASS' : 'FAIL'}] leg=${name} ${viewer(viewport)} real=${real}`);
  for (const c of legRec.checks) console.log(`  ${c.ok ? 'ok  ' : 'FAIL'} ${c.id} — ${c.detail}`);
  if (fails.length) console.log(`  ⇒ ${fails.length} FAIL`);
  return legRec.pass;
}

const viewer = (v) => `${v.width}×${v.height}`;

const phoneOk = await leg('phone', { width: 390, height: 844 }, { real: true });
const deskOk = await leg('desktop', { width: 1440, height: 900 }, { real: true });

RESULT.pass = phoneOk && deskOk;
RESULT.finishedAt = new Date().toISOString();
RESULT.phone = phoneOk ? 'PASS' : 'FAIL';
RESULT.desktop = deskOk ? 'PASS' : 'FAIL';
const fails = RESULT.legs.reduce((n, l) => n + l.checks.filter((c) => !c.ok).length, 0);
RESULT.failCount = fails;
try {
  mkdirSync(dirname(OUT), { recursive: true });
  writeFileSync(OUT, JSON.stringify(RESULT, null, 2));
  console.log(`\n[seat-background-resume] ${RESULT.pass ? 'PASS' : 'FAIL'} — ${fails} FAIL / ${RESULT.legs.length} legs；读数落盘 ${OUT}`);
} catch (e) {
  console.log(`\n[seat-background-resume] evidence write failed: ${e.message}`);
}
process.exit(RESULT.pass ? 0 : 1);
