#!/usr/bin/env node
// console-activeview-unread-quote.spec.mjs — 作者 2026-12-12 派单批的回归闸：
// 「控制台点击不生效 / 标未读被撤回 / 引用失效」。
//
// 判据（每条 = 一个缺陷，修复前必红；证据见报告「前后对照」）：
//   A  主根因 activeView：别的会话的 STREAM 帧过后，activeView 必须仍是用户的窗
//      （ws.js 普通分发路径 save/restore），且**不碰输入框**直接点「引用」必须成功
//      （修前 startQuote 读被清空的全局 ⇒ 静默 return false）。
//   A2 附件引用 appendRefToActiveView 与 A3 卡片注入 injectUserMessage 在全局为
//      null 时仍落到当前会话（修前分别走空臂 / 抛 null.sessionId）。
//   A4 牌窗本地腿 lookupLocal 在全局为 null 时仍按当前会话对位（修前恒 miss）。
//   A5 三个弹窗拦截分支（ask dock / bg-agent / flow / team）的 activeView 还原
//      **未被本批改动破坏**（同一派发体内直读还原结果）。
//   B  引用牌捕获相：面板在冒泡相 stopPropagation 时牌面点击仍要弹窗（修前被吞）。
//   C  标未读三口：手动标未读不被自动清未读腿（列表重渲/关窗/回前台口径）撤回，
//      且写服务端；显式打开会话才清（②-a ②-b ②-c 同一存储口径）。
//   D  重连窗口：WS 非 OPEN 时提交问答卡的答案必须进补发队列（不静默丢弃）、卡面
//      转「待发送」且卡不摘；补发成功后按直发腿同一语义收口。
//   E  hidden 期保活：后台拍必须发 ping（修前一帧不发 ⇒ 回前台必重连）；拍间隔
//      取受控值，59999ms 抖动与 60s 对齐拍都不得跳拍（裁定一）。
//   F  鼠标点会话行：轻微横移（8px）不再被轴锁判成横滑并吞掉点击；触屏判据不变。
//   G  前端 JS 报错上报：未捕获异常上报一次并可定位，重复报错被冷却闸压住（不刷屏）。
//
// 数据面 = 自包含（静态服务器 + tests/fixtures/console-activeview/harness.html 装载真模块），
// 零后端、零 sbt、零真 WS 握手。
// 运行：node tests/console-activeview-unread-quote.spec.mjs
// 证据：EVIDENCE_DIR（默认 /tmp/console-activeview）

import { chromium } from 'playwright';
import { readFileSync, mkdirSync, writeFileSync } from 'node:fs';
import { createServer } from 'node:http';
import { dirname, join, resolve, sep } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const ROOT = resolve(HERE, '..');
const OUT = process.env.EVIDENCE_DIR || join('/tmp', 'console-activeview');
const PORT = Number(process.env.PORT || 8259);
const BASE = `http://127.0.0.1:${PORT}`;
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

let pass = 0;
let fail = 0;
const readings = {};
function ok(name, cond, detail = '') {
  const line = `${cond ? 'PASS' : 'FAIL'}  ${name}${detail ? '  — ' + detail : ''}`;
  console.log(line);
  readings[name] = { ok: !!cond, detail };
  if (cond) pass++; else fail++;
}

const MIME = {
  '.html': 'text/html; charset=utf-8', '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8', '.css': 'text/css; charset=utf-8',
  '.json': 'application/json', '.svg': 'image/svg+xml', '.png': 'image/png',
  '.woff2': 'font/woff2', '.woff': 'font/woff',
};
const server = createServer((req, res) => {
  const url = new URL(req.url, BASE);
  let p = decodeURIComponent(url.pathname);
  if (p === '/') p = '/index.html';
  const file = join(ROOT, p);
  if (!file.startsWith(ROOT + sep) && file !== ROOT) { res.writeHead(403); res.end(); return; }
  try {
    const b = readFileSync(file);
    res.writeHead(200, { 'Content-Type': MIME[file.slice(file.lastIndexOf('.'))] || 'application/octet-stream' });
    res.end(b);
  } catch { if (!res.headersSent) { res.writeHead(404); res.end(); } else res.end(); }
});
await new Promise((r) => server.listen(PORT, '127.0.0.1', r));
mkdirSync(OUT, { recursive: true });

const browser = await chromium.launch();
const page = await browser.newPage({ viewport: { width: 900, height: 700 } });
const pageErrors = [];
page.on('pageerror', (e) => pageErrors.push(String(e && e.message || e)));
await page.goto(`${BASE}/tests/fixtures/console-activeview/harness.html`);
await page.waitForFunction(() => window.__ready === true);

// ───────────────────────── A：主根因（activeView 被别的会话帧清空）─────────────────────────
{
  const r = await page.evaluate(async () => {
    const h = window.__h;
    h.seed();
    await h.arm();
    h.seed();
    h.clearQuotes();
    const before = h.activeViewIsPrimary();
    const dispatched = h.otherSessionFrame();       // 别的会话 STREAM 帧（真实派发体）
    const afterFrame = { isPrimary: h.activeViewIsPrimary(), view: h.activeView() };
    const quoted = h.quoteNow();                    // 不碰输入框，直接点引用
    return { before, dispatched, afterFrame, quoted, quoteCount: h.quoteCount() };
  });
  ok('A0 seed → activeView = primary', r.before === true, JSON.stringify(r.before));
  ok('A1 别的会话帧进入真实派发体', r.dispatched === true, JSON.stringify(r.dispatched));
  ok('A2 派发后 activeView 已还原为用户的窗', r.afterFrame.isPrimary === true, JSON.stringify(r.afterFrame));
  ok('A3 不碰输入框点引用必须成功（修前静默 false）', r.quoted.ok === true && r.quoteCount === 1, JSON.stringify(r.quoted));
}

// ───────────── A2/A3/A4：四个受害点在「全局被清空」的现场形态下仍可用 ─────────────
{
  const r = await page.evaluate(async () => {
    const h = window.__h;
    h.seed();
    h.clearQuotes();
    // 复现现场：派发期全局 = null（修前这就是别的会话持续来帧时的常态）
    const chatView = await import('/src/main/resources/web/js/chatView.js');
    chatView.setActiveView(null);
    const ref = h.appendRef();
    const inj = await h.injectText('卡片注入的一条');
    const token = await page_tokens();
    return { ref, inj, token };

    async function page_tokens() {
      const chip = await import('/src/main/resources/web/js/chat/msgTokenChip.js');
      const sid8mod = await import('/src/main/resources/web/js/chat/msgTokenChip.js');
      const sid8 = await sid8mod.sid8Of('sess-main');
      // 本地腿按「铸牌序号」对位第 1 条用户行 —— 先放一条真实用户行
      const host = document.getElementById('chat');
      host.innerHTML = '';
      const row = document.createElement('div');
      row.className = 'row user';
      row.dataset.msgId = 'm-local-1';
      const bubble = document.createElement('div');
      bubble.className = 'bubble user';
      bubble.textContent = '本地腿要命中的那条';
      row.appendChild(bubble);
      row.__nfQuoteDesc = { kind: 'text', text: '本地腿要命中的那条' };
      host.appendChild(row);
      chip.resetResolveCacheForTest();
      const hit = await chip.lookupLocal(`{{msg:${sid8}-000001|本地牌}}`, host);
      return hit ? { text: hit.text, local: hit.local } : null;
    }
  });
  ok('A2 附件引用 appendRefToActiveView（全局 null 时）', r.ref.ok === true, JSON.stringify(r.ref));
  ok('A3 卡片注入 injectUserMessage（全局 null 时不抛、真发出）', r.inj.threw === null && r.inj.ret === true && r.inj.sent === 1, JSON.stringify(r.inj));
  ok('A4 牌窗本地腿 lookupLocal（全局 null 时仍命中同会话）', !!r.token && r.token.local === true, JSON.stringify(r.token));
}

// ───────────── A5：三个弹窗拦截分支的 activeView 还原未被破坏（回归面）─────────────
{
  const r = await page.evaluate(async () => {
    const h = window.__h;
    const wsMod = await import('/src/main/resources/web/js/ws.js');
    const chatView = await import('/src/main/resources/web/js/chatView.js');
    h.seed();
    await h.arm();
    h.seed();
    const primary = chatView.chatViews.primary;
    const fakeBg = { id: 'bgagent-x', dom: { chat: document.createElement('div') }, sessionId: 'delegate-x', mounted: true, visible: true, stream: {}, pendingAttachments: [] };
    const fakeFlow = { id: 'flow-x', dom: { chat: document.createElement('div') }, sessionId: 'flow-node-1', mounted: true, visible: true, stream: {}, pendingAttachments: [] };
    chatView.chatViews[fakeBg.id] = fakeBg;
    chatView.chatViews[fakeFlow.id] = fakeFlow;
    wsMod.setAskFrameSink(() => {});
    wsMod.setBgAgentStepInterceptor(() => { chatView.setActiveView(fakeBg); return true; });
    wsMod.setFlowStepInterceptor(() => { chatView.setActiveView(fakeFlow); return true; });
    const out = {};
    // ① ask dock 分支（ask-* 会话 + sink 在场）
    out.askDispatched = h.dispatch({ type: 'askFrameProbe', sessionId: 'ask-abc' });
    out.askRestored = chatView.activeView === primary;
    // ② bg-agent 分支（delegate- nodeSessionId，interceptor 认领）
    h.dispatch({ type: 'nodeProbe', sessionId: 'delegate-x', nodeSessionId: 'delegate-x' });
    out.bgRestored = chatView.activeView === primary;
    // ③ team 分支（team- 前缀）
    const teamView = { id: 'team-x', dom: { chat: document.createElement('div') }, sessionId: 'sess-team-1', mounted: true, visible: true, stream: {}, pendingAttachments: [] };
    chatView.chatViews[teamView.id] = teamView;
    h.dispatch({ type: 'nodeProbe', sessionId: 'sess-team-1', nodeSessionId: 'team-sess-team-1' });
    out.teamRestored = chatView.activeView === primary;
    // ④ flow 分支
    h.dispatch({ type: 'nodeProbe', sessionId: 'flow-node-1', nodeSessionId: 'flow-node-1' });
    out.flowRestored = chatView.activeView === primary;
    out.primaryId = chatView.activeView && chatView.activeView.id;
    return out;
  });
  ok('A5a ask dock 分支后 activeView 还原', r.askRestored === true, JSON.stringify(r));
  ok('A5b bg-agent 分支后 activeView 还原', r.bgRestored === true, JSON.stringify(r));
  ok('A5c team 分支后 activeView 还原', r.teamRestored === true, JSON.stringify(r));
  ok('A5d flow 分支后 activeView 还原', r.flowRestored === true, JSON.stringify(r));
}

// ────────────────────── B：引用牌捕获相穿透 stopPropagation 面板 ──────────────────────
{
  await page.evaluate(() => { window.__h.seed(); window.__h.mountChip(true); });
  const rect = await page.evaluate(() => window.__h.chipRect());
  ok('B0 牌面已挂在「冒泡相 stopPropagation」面板内', !!rect, JSON.stringify(rect));
  await page.mouse.click(rect.x, rect.y);
  await sleep(120);
  const state = await page.evaluate(() => ({
    open: window.__h.popoverOpen(),
    popCount: document.querySelectorAll('.msg-token-pop').length,
  }));
  ok('B1 面板冒泡相 stopPropagation 下牌面点击仍弹窗（修前被吞）', state.open === true, JSON.stringify(state));
  await page.evaluate(() => window.__h.closePopover());
}

// ──────────────────────────── C：标未读三口（撤回闸 + 服务端同步）────────────────────────────
{
  const r = await page.evaluate(() => {
    const h = window.__h;
    h.seed();
    h.clearServerCalls();
    const sid = 'bot-sess-c1';
    const markRet = h.unreadMark(sid);
    const afterMark = h.unreadState(sid);
    const serverAfterMark = h.serverCalls().map(c => `${c.method} ${c.url}`);
    // 自动清未读腿（renderList / 关窗 / 回前台 同一口径）——手动标未读不许被撤回
    const autoRet = h.unreadAutoClear(sid);
    const afterAuto = h.unreadState(sid);
    // 显式打开会话（respectManual=false）才清
    const openRet = h.unreadOpen(sid);
    const afterOpen = h.unreadState(sid);
    return { markRet, afterMark, serverAfterMark, autoRet, afterAuto, openRet, afterOpen };
  });
  ok('C1 侧栏/行开关「标未读」写进统一存储（计数 + 手动标记）', r.markRet === true && r.afterMark.count === 1 && r.afterMark.manual === true, JSON.stringify(r.afterMark));
  ok('C2 标未读同步服务端（/api/sessions/<sid>/unread）', r.serverAfterMark.some(u => u.includes('/unread') && u.includes('bot-sess-c1')), JSON.stringify(r.serverAfterMark));
  ok('C3 自动清未读腿不撤回手动标未读（修前被 renderList 撤回）', r.autoRet === false && r.afterAuto.count === 1 && r.afterAuto.manual === true, JSON.stringify(r));
  ok('C4 显式打开会话才清（手动标记随之撤销）', r.afterOpen.count === 0 && r.afterOpen.manual === false, JSON.stringify(r));
}

// ───────────────── D：重连窗口内问答卡作答不静默丢弃 / 卡不误消失 ─────────────────
{
  const r = await page.evaluate(async () => {
    const h = window.__h;
    h.seed();
    document.getElementById('chat').innerHTML = '';
    h.setWs('closed');                       // 现场形态：WS 不在 OPEN
    const mounted = await h.mountAskCard('rid-d1');
    await h.clickAskConfirm();               // 真点击（选首个选项 + 确认）
    const queued = h.answerQueued();
    const q = h.wsQueue();
    // 连接恢复：同一补发实现冲刷
    h.setWs('open');
    const afterFlush = h.flushQueue();
    const sent = h.sentFrames();
    return { mounted, queued, queue: { count: q.count, types: q.items.map(i => (i && i.type) || '') }, afterFlush, sentTypes: sent.map(s => { try { return JSON.parse(s).type; } catch { return 'raw'; } }) };
  });
  ok('D0 问答卡在 WS 非 OPEN 时已挂载', r.mounted === true, JSON.stringify(r.mounted));
  ok('D1 答案进补发队列（不静默丢弃）', r.queue.count === 1 && r.queue.types[0] === 'askUserAnswer', JSON.stringify(r.queue));
  ok('D2 卡面转「待发送」且卡不消失', r.queued.present === true && r.queued.queued === true && r.queued.note === true, JSON.stringify(r.queued));
  ok('D3 连接恢复后按序补发（真帧到 socket）', r.afterFlush === 0 && r.sentTypes.includes('askUserAnswer'), JSON.stringify({ afterFlush: r.afterFlush, sent: r.sentTypes }));
}

// ─────────────────── E：hidden 期后台保活心跳（修前一帧不发）────────────────────
// 裁定一（作者 2026-12-12 复核）：拍间隔必须做成受控值才能复现「判未满而跳拍」——
// 拍源是 setInterval(30s)，浏览器后台节流/对齐到 ≥60s 且实际触发点带亚毫秒抖动，
// 任何 `距上次保活 ≥60000 才发` 的闸都有一半概率跳拍（⇒ 120s 一发 ⇒ 服务端
// WsZombieGuard.ConsoleLiveness deadAfter=90s 回收）。故 E2a/E2b 用受控时钟锁死：
// ① 59999ms 间隔必须发；② 60s 对齐拍连续多拍每拍都发。
{
  const r = await page.evaluate(() => {
    const h = window.__h;
    h.seed();
    h.setWs('open');
    const before = h.hbStats();
    h.setHidden(true);
    const tick1 = h.hbTick();                 // 后台第一拍
    h.advanceClock(59999);                    // 亚毫秒抖动后的「差 1ms 未满 60s」
    const tick2 = h.hbTick();                 // ① 必须照发（修前 60000 闸在此跳拍）
    h.advanceClock(1);                        // 精确 60s 对齐拍
    const tick3 = h.hbTick();                 // ② 对齐拍每拍都发
    h.advanceClock(60000);
    const tick4 = h.hbTick();                 // ② 连续对齐拍仍每拍都发
    const pings = h.sentFrames().map(s => { try { return JSON.parse(s).type; } catch { return 'raw'; } });
    h.setHidden(false);
    const tickVisible = h.hbTick();
    return { before, tick1, tick2, tick3, tick4, pings, tickVisible };
  });
  const sent = r.pings.filter(t => t === 'ping').length;
  ok('E1 后台一拍发出保活 ping（修前 hidden 直接 return，零帧）', r.pings.includes('ping'), JSON.stringify(r.pings));
  ok('E2a 拍间隔 59999ms 时仍必须发出保活（亚毫秒抖动不跳拍）',
    r.tick2.hiddenKeepAlives === 2 && sent >= 2,
    JSON.stringify({ t1: r.tick1.hiddenKeepAlives, t2: r.tick2.hiddenKeepAlives, sent }));
  ok('E2b 60s 对齐拍连续多拍每拍都发（不出现 120s 空窗）',
    r.tick4.hiddenKeepAlives === 4 && sent >= 4,
    JSON.stringify({ t3: r.tick3.hiddenKeepAlives, t4: r.tick4.hiddenKeepAlives, sent }));
  ok('E3 后台拍不计 miss（不误判死连接）', r.tick2.misses === 0, JSON.stringify(r.tick2));
  ok('E4 回前台恢复判死探针（心跳仍会发 ping）', r.tickVisible.misses === 0, JSON.stringify(r.tickVisible));
}

// ─────────────────── F：鼠标轻微横移不被轴锁吞掉点击（触屏判据不变）───────────────────
{
  const unit = await page.evaluate(() => {
    const h = window.__h;
    return {
      touchTiny: h.axis(8, 1),                 // 触屏：6px 死区即锁横轴（既有）
      mouseTiny: h.axis(8, 1, 'mouse'),        // 鼠标：8px 手抖不算横滑（本批）
      mouseDrag: h.axis(40, 5, 'mouse'),       // 鼠标：真横拖仍锁横轴
      mouseVertical: h.axis(2, 30, 'mouse'),
    };
  });
  ok('F1 触屏判据不变（8px 横滑 = x）', unit.touchTiny === 'x', JSON.stringify(unit));
  ok('F2 鼠标 8px 手抖不再判成横滑', unit.mouseTiny === null, JSON.stringify(unit));
  ok('F3 鼠标真横拖仍锁横轴 / 竖滑仍走纵向', unit.mouseDrag === 'x' && unit.mouseVertical === 'y', JSON.stringify(unit));

  await page.evaluate(() => window.__h.mountSwipeRow());
  const rect = await page.evaluate(() => window.__h.swipeRowRect());
  await page.mouse.move(rect.x, rect.y);
  await page.mouse.down();
  await page.mouse.move(rect.x + 8, rect.y + 1, { steps: 2 });   // 手抖 8px
  await page.mouse.up();
  await sleep(120);
  const clicks = await page.evaluate(() => window.__h.swipeRowClicks());
  ok('F4 鼠标点会话行（8px 横移）不被吞（修前被吞）', clicks === 1, JSON.stringify({ clicks, rect }));
}

// ─────────────────────────── G：前端 JS 报错上报（去重、可定位）───────────────────────────
{
  await page.evaluate(() => window.__h.installErrorReport());
  await page.evaluate(() => window.__h.throwAsync('boom-4669'));
  await sleep(200);
  await page.evaluate(() => window.__h.throwAsync('boom-4669'));  // 同签名，冷却窗内
  await sleep(200);
  const r = await page.evaluate(() => window.__h.jsErrors());
  const first = r.reports[0] || {};
  ok('G1 未捕获异常被上报一次', r.reports.length === 1 && String(first.message).includes('boom-4669'), JSON.stringify({ n: r.reports.length, msg: first.message }));
  ok('G2 上报可定位（kind/来源/栈顶/会话）', first.kind === 'error' && typeof first.stack !== 'undefined' && first.sessionId === 'sess-main', JSON.stringify({ kind: first.kind, top: first.top, sessionId: first.sessionId }));
  ok('G3 重复报错被冷却闸压住（不刷屏）', r.suppressedCount >= 1 && r.reports.length === 1, JSON.stringify({ suppressed: r.suppressedCount, n: r.reports.length }));
}

// ────────────────────────────────── 收尾 ──────────────────────────────────
writeFileSync(join(OUT, 'readings.json'), JSON.stringify({ pass, fail, readings, pageErrors }, null, 2));
console.log(`\nconsole-activeview: ${pass} passed, ${fail} failed  (pageerrors: ${pageErrors.length})`);
if (pageErrors.length) console.log('pageerrors:', pageErrors.slice(0, 5));
await browser.close();
server.close();
process.exit(fail === 0 ? 0 : 1);
