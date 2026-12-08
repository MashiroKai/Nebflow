#!/usr/bin/env node
// explain-anchor-persist.spec.mjs — 主会话「ask 解释」绿色下划线标注的**持久化**闸
// （作者令 2026-12-05 12:15 逐字：「就是我们现在主会话的ask 解释，那个被解释内容的
// 绿色下划线，对话窗口一关闭就消失了，我希望它持久，让我问完之后可以一直点击查看。」）
//
// 隔离：自包含（本机静态服务 + routeWebSocket mock），不碰宿主端口/进程/主检出。
// 运行时前端资源可由 WEB_DIR 覆盖 —— 同一份判据可对**改前树**直跑取证（先红后绿）。
//
// 判据（逐条对应验收 1–6）：
//   C1 关窗后下划线仍在（改前必红）；
//   C2 刷新页面后仍在（改前必红）；C3 点击可重开那次解释（原问题/原回答 + 来源时间）；
//   C4 原文被编辑 ⇒ 按上下文重定位（data-explain-relocated=1，可点击）；
//      原文所在消息被删 ⇒ 标记不画但存档不丢（会话存档里仍在）；
//   C5 同段文字第二次解释 ⇒ 同一枚标记内两条都能被访问；
//   C6 既有正文文本流/选择不受影响 + 无页面错误。
// 另：手机 390×844 深浅两档 —— 命中区 ≥20px、轻点可命中、长按不弹上下文菜单、
//      prefers-reduced-motion 下无动画。
//
// Run: node tests/explain-anchor-persist.spec.mjs
//      WEB_DIR=<改前 web 目录> node tests/explain-anchor-persist.spec.mjs
import { chromium } from 'playwright';
import { mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { createServer } from 'node:http';
import { dirname, extname, join, normalize, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const WEB = process.env.WEB_DIR
  ? resolve(process.env.WEB_DIR)
  : resolve(join(HERE, '..', 'src', 'main', 'resources', 'web'));
const EVID = process.env.EVID_DIR
  ? resolve(process.env.EVID_DIR)
  // 缺省落在 checkout 自己的 .stand/tmp（CI 主检出即项目根，符合工件规则）；
  // 链接 worktree 跑本轮证据时用 EVID_DIR 指到主检出的 .stand/tmp/<wt>/evidence。
  : resolve(join(HERE, '..', '.stand', 'tmp', 'explain-anchor-persist-20261205', 'evidence'));
const TAG = process.env.RUN_TAG || 'after';
mkdirSync(EVID, { recursive: true });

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
  const file = normalize(join(WEB, p));
  if (!file.startsWith(normalize(WEB))) { res.writeHead(403); res.end(); return; }
  try {
    const b = readFileSync(file);
    res.writeHead(200, { 'Content-Type': MIME[extname(file)] || 'application/octet-stream' });
    res.end(b);
  } catch { res.writeHead(404); res.end('not found'); }
});
await new Promise((r) => server.listen(0, '127.0.0.1', r));
const BASE = `http://127.0.0.1:${server.address().port}`;

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
let pass = 0; let fail = 0;
const rows = [];
function ok(name, cond, detail = '') {
  const line = { name, pass: !!cond, detail: detail ? String(detail).slice(0, 400) : '' };
  rows.push(line);
  console.log(`${cond ? 'PASS' : 'FAIL'}  ${name}${detail ? ' — ' + line.detail : ''}`);
  if (cond) pass++; else fail++;
}

const USER_TEXT = '用户历史行：这条用来占位，确保会话流里有两条消息。';
const AI_TEXT = '解释持久化探针：这一段文字会被做成绿色下划线的解释标记，关窗、刷新、重进会话之后它都应该还在，点一下就打开当时那次解释的存档内容。';
const TARGET = '绿色下划线的解释标记';
const ANSWER_1 = '第一次解释回答：这是绿色下划线要长期保留的内容，关窗以后也应该还能点开。';
const ANSWER_2 = '第二次解释回答：同一段文字的第二次解释，两条都要能翻到。';

function historyMessages(mode) {
  if (mode === 'missing') return [{ type: 'user', text: USER_TEXT }];
  if (mode === 'edited') return [{ type: 'user', text: USER_TEXT }, { type: 'ai', text: '【改动】' + AI_TEXT }];
  return [{ type: 'user', text: USER_TEXT }, { type: 'ai', text: AI_TEXT }];
}

/** 打开一页（mock WS：历史内容由 mode 决定；selectionExplain 依 answers 队列作答）。 */
async function openPage(browser, opts = {}) {
  const { mobile = false, width = 1280, height = 800, dark = false, reducedMotion = 'no-preference' } = opts;
  const ctx = await browser.newContext({
    viewport: { width, height }, isMobile: mobile, hasTouch: mobile,
    colorScheme: dark ? 'dark' : 'light', reducedMotion,
  });
  const page = await ctx.newPage();
  const errors = [];
  page.on('pageerror', (e) => errors.push(String(e.message)));
  await page.route('https://**/*', (r) => r.abort());
  await page.route('**/api/**', (route) => {
    const url = route.request().url();
    if (url.includes('/api/neblink/status')) return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ loggedIn: true, enrollIsolated: true }) });
    if (url.includes('/api/auth/')) return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ authenticated: true }) });
    return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
  });
  const state = { mode: 'full', answers: [ANSWER_1, ANSWER_2], answerAt: 0 };
  await page.routeWebSocket(/\/ws/, (ws) => {
    const send = (o) => { try { ws.send(JSON.stringify(o)); } catch { /* closed */ } };
    send({ type: 'sessionList', activeId: 's1', sessions: [{ id: 's1', name: 'explain-persist' }] });
    ws.onMessage((raw) => {
      let m; try { m = JSON.parse(String(raw)); } catch { return; }
      if (m.type === 'ping') send({ type: 'pong' });
      else if (m.type === 'getHistory') {
        const messages = historyMessages(state.mode);
        send({ type: 'historyPage', sessionId: m.sessionId || 's1', messages, hasMore: false, offset: 0, total: messages.length });
      } else if (m.type === 'selectionExplain') {
        const text = state.answers[Math.min(state.answerAt, state.answers.length - 1)];
        state.answerAt++;
        send({ type: 'selectionExplain', requestId: m.requestId, text });
      } else if (m.type === 'ask') {
        send({ type: 'askTextDelta', text: '追问回答占位。' });
        send({ type: 'askDone' });
      }
    });
  });
  await page.addInitScript(() => {
    window.__nf = {
      /** 在会话列里按**文本流偏移**取点（跨芯片节点也成立）。 */
      point(bubble, offset) {
        const w = document.createTreeWalker(bubble, NodeFilter.SHOW_TEXT);
        let acc = 0; let n;
        while ((n = w.nextNode())) {
          const len = n.textContent ? n.textContent.length : 0;
          const from = acc; acc += len;
          if (offset >= from && offset <= acc) return { node: n, offset: Math.max(0, Math.min(len, offset - from)) };
        }
        return null;
      },
      bubbleOf(row) {
        return row ? [...row.querySelectorAll('.bubble')].find((b) => String(b.textContent || '').trim()) || null : null;
      },
      /** 选中会话列里 target 的首次出现（真实 Range + selectionchange/mouseup）。 */
      select(target) {
        for (const row of document.querySelectorAll('#chat .row')) {
          const bubble = this.bubbleOf(row);
          if (!bubble) continue;
          const text = String(bubble.textContent || '');
          const at = text.indexOf(target);
          if (at < 0) continue;
          const a = this.point(bubble, at); const b = this.point(bubble, at + target.length);
          if (!a || !b) continue;
          const r = document.createRange();
          r.setStart(a.node, a.offset); r.setEnd(b.node, b.offset);
          const s = getSelection(); s.removeAllRanges(); s.addRange(r);
          document.dispatchEvent(new Event('selectionchange'));
          document.dispatchEvent(new MouseEvent('mouseup', { bubbles: true, cancelable: true }));
          return { ok: true, at, sel: String(s).slice(0, 60), row: row.dataset.msgId || '' };
        }
        return { ok: false };
      },
      chips() {
        return [...document.querySelectorAll('#chat .selection-explain-chip')].map((a) => ({
          id: a.dataset.explainId || '', part: a.dataset.explainPart || '',
          reloc: a.dataset.explainRelocated || '', text: String(a.textContent || ''),
          rect: (() => { const r = a.getBoundingClientRect(); return { w: Math.round(r.width), h: Math.round(r.height), left: Math.round(r.left), top: Math.round(r.top) }; })(),
        }));
      },
      tip() {
        const c = document.querySelector('.document-term-card');
        return c && getComputedStyle(c).display !== 'none'
          ? { text: String(c.textContent || ''), animation: getComputedStyle(c).animationName }
          : null;
      },
      anchorCount() { return document.querySelectorAll('#chat .selection-explain-chip').length; },
      anchors: async () => {
        // 改前树没有 explainStore.js ⇒ 动态 import 失败按「零标注」计（判据照样可红）。
        try {
          const s = await import('/js/explainStore.js');
          await s.loadSessionAnchors('s1');
          return s.listSessionAnchors('s1');
        } catch { return []; }
      },
    };
  });
  await page.goto(BASE + '/', { waitUntil: 'load' });
  await page.waitForSelector('#activity-bar', { timeout: 20000 }).catch(() => {});
  if (mobile) {
    await page.waitForFunction(() => document.body.classList.contains('mobile-layer'), null, { timeout: 20000 }).catch(() => {});
    await page.evaluate(async () => { const m = await import('/js/mobile/navController.js'); m.navigateTo('chat'); });
  }
  if (dark) await page.evaluate(() => { document.documentElement.dataset.theme = 'dark'; document.documentElement.classList.add('dark'); });
  await waitRows(page);
  return { ctx, page, errors, state };
}

async function waitRows(page) {
  // 主会话「只看 report」显示档（作者设置，缺省=关）会把不含 report 的 ai 行 display:none；
  // 本闸要量正文与命中区，故打开显示（等价于把该开关置 '1'，不动别的东西）。
  await page.evaluate(() => { try { document.documentElement.classList.remove('nf-hide-main-non-report'); } catch { /* 无 DOM */ } });
  await page.waitForFunction(() => document.querySelectorAll('#chat .row').length >= 1, null, { timeout: 20000 }).catch(() => {});
  // markdown 升级批两相渲染（先 textContent 后 innerHTML）：等正文落定再动选区。
  await page.waitForFunction(() => {
    const rows = [...document.querySelectorAll('#chat .row')];
    return rows.some((r) => String(r.textContent || '').includes('解释持久化探针'));
  }, null, { timeout: 15000 }).catch(() => {});
  await sleep(400);
  if (process.env.DUMP) {
    console.log('ROWS', JSON.stringify(await page.evaluate(() => [...document.querySelectorAll('#chat .row')].map((r) => ({ c: r.className, t: String(r.textContent || '').slice(0, 24) })))));
  }
}

async function waitChip(page, timeout = 12000) {
  try {
    await page.waitForFunction(() => document.querySelectorAll('#chat .selection-explain-chip').length > 0, null, { timeout });
    return true;
  } catch { return false; }
}

/** 一轮「选中 → 一键直接解释」：不弹提问框，直接产出绿色下划线标注与解释卡片。 */
async function askExplanation(page) {
  const sel = await page.evaluate(() => window.__nf.select('绿色下划线的解释标记'));
  if (process.env.DUMP) console.log('SELECT', JSON.stringify(sel));
  await page.waitForFunction(() => {
    const b = document.querySelector('.selection-ask-btn');
    return !!b && !b.hidden && b.getBoundingClientRect().width > 0;
  }, null, { timeout: 8000 }).catch(() => {});
  await page.locator('.selection-ask-btn').click({ timeout: 8000 }).catch(() => {});
  let open = false;
  try {
    await page.waitForFunction(() => {
      const dock = document.querySelector('.ask-dock.selection-dock');
      const dockClosed = !dock || dock.classList.contains('closed');
      const card = document.querySelector('.document-term-card');
      const chip = document.querySelector('#chat .selection-explain-chip');
      return dockClosed && !!chip && !!card && getComputedStyle(card).display !== 'none';
    }, null, { timeout: 8000 });
    open = true;
  } catch { open = false; }
  return { sel, open };
}

/** 清掉本机的消息缓存（不碰解释标注库）：让「重新进入该会话」真的从历史重放取证。 */
async function clearCaches() {
  try { localStorage.clear(); } catch { /* 设置/草稿 */ }
  try { const ls = await import('/js/localStore.js'); await ls.clear('messages'); } catch { /* IDB 消息缓存 */ }
}

const browser = await chromium.launch({ headless: true });
const report = { tag: TAG, web: WEB, rows: [], errors: [] };
try {
  const SCEN = process.env.SCEN || 'all';
  // ── 桌面 1280×800：C1 / C3 / C5 / C4 / C6 ────────────────────────────────
  if (SCEN === 'all' || SCEN === 'desktop') {
    const { ctx, page, errors, state } = await openPage(browser, {});
    const bubblesBefore = await page.evaluate(() => [...document.querySelectorAll('#chat .row .bubble')].map((b) => String(b.textContent || '')).join('\u0001'));
    await page.screenshot({ path: `${EVID}/${TAG}-desktop-0-before.png` });

    const round1 = await askExplanation(page);
    const gotChip1 = await waitChip(page);
    await sleep(600);
    const chips1 = await page.evaluate(() => window.__nf.chips());
    await page.screenshot({ path: `${EVID}/${TAG}-desktop-1-panel-open.png` });

    // 关窗（Esc）→ 标记必须还在（C1）
    await page.keyboard.press('Escape');
    await sleep(700);
    const afterClose = await page.evaluate(() => ({
      chips: window.__nf.anchorCount(),
      panelClosed: (() => { const d = document.querySelector('.ask-dock.selection-dock'); return !d || d.classList.contains('closed'); })(),
      chipText: [...document.querySelectorAll('#chat .selection-explain-chip')].map((a) => String(a.textContent || '')).join(''),
    }));
    await page.screenshot({ path: `${EVID}/${TAG}-desktop-2-after-close.png` });
    ok('C1 [desktop] 关窗后面板已收 + 绿色下划线仍在', round1.open && gotChip1 && afterClose.panelClosed && afterClose.chips > 0 && afterClose.chipText.includes('绿色下划线的解释标记'),
      JSON.stringify({ open: round1.open, gotChip1, afterClose, chips1: chips1.length }));

    // 点下划线 → 打开当时那次解释的存档（C3 的第一半：同页关窗后仍可点开）
    await page.locator('#chat .selection-explain-chip').first().click({ timeout: 6000 }).catch(() => {});
    await sleep(500);
    const tip1 = await page.evaluate(() => window.__nf.tip());
    await page.screenshot({ path: `${EVID}/${TAG}-desktop-3-chip-tip.png` });
    ok('C1b [desktop] 关窗后点下划线 = 打开存档问答（含来源时间）',
      !!tip1 && tip1.text.includes('第一次解释回答') && /\d{4}-\d{2}-\d{2} \d{2}:\d{2}/.test(tip1.text),
      tip1 ? tip1.text.slice(0, 200) : 'tip=null');

    // 刷新页面（真 reload）→ 标记必须回来（C2）+ 点击可重开（C3）
    await page.reload({ waitUntil: 'load' });
    await waitRows(page);
    const backAfterReload = await waitChip(page, 15000);
    await sleep(400);
    const chipsReload = await page.evaluate(() => window.__nf.chips());
    // 刷新后的取证图：等启动门（#nf-boot-gate）退场、把标记滚进视口再拍。
    await page.waitForFunction(() => {
      const g = document.getElementById('nf-boot-gate');
      return !g || !g.isConnected || getComputedStyle(g).display === 'none' || getComputedStyle(g).opacity === '0';
    }, null, { timeout: 25000 }).catch(() => {});
    await page.locator('#chat .selection-explain-chip').first().scrollIntoViewIfNeeded().catch(() => {});
    await sleep(600);
    await page.screenshot({ path: `${EVID}/${TAG}-desktop-4-after-reload.png` });
    await page.locator('#chat .selection-explain-chip').first().click({ timeout: 6000 }).catch(() => {});
    await sleep(500);
    const tip2 = await page.evaluate(() => window.__nf.tip());
    await page.screenshot({ path: `${EVID}/${TAG}-desktop-5-reload-tip.png` });
    ok('C2 [desktop] 刷新页面后下划线仍在', backAfterReload && chipsReload.length > 0,
      JSON.stringify({ backAfterReload, chips: chipsReload.length }));
    ok('C3 [desktop] 刷新后点下划线能重开那次解释（原回答 + 时间）',
      !!tip2 && tip2.text.includes('第一次解释回答') && /\d{4}-\d{2}-\d{2} \d{2}:\d{2}/.test(tip2.text),
      tip2 ? tip2.text.slice(0, 200) : 'tip=null');

    // 同段文字第二次解释 ⇒ 合并为同一枚标记，两条都可访问（C5）
    await page.keyboard.press('Escape');
    await sleep(200);
    const round2 = await askExplanation(page);
    await sleep(900);
    const anchors2 = await page.evaluate(async () => (await window.__nf.anchors()).map((a) => ({ id: a.id, entries: (a.entries || []).length, parts: (a.parts || []).length, relocated: (a.parts || []).some((p) => p.relocated) })));
    const chips2 = await page.evaluate(() => window.__nf.chips());
    const ids = [...new Set(chips2.map((c) => c.id))];
    await page.keyboard.press('Escape');
    await sleep(300);
    await page.locator('#chat .selection-explain-chip').first().click({ timeout: 6000 }).catch(() => {});
    await sleep(500);
    const tip3 = await page.evaluate(() => window.__nf.tip());
    await page.screenshot({ path: `${EVID}/${TAG}-desktop-6-two-entries.png` });
    ok('C5 [desktop] 同段文字第二次解释：同一枚标记内两条都可访问',
      round2.open && ids.length === 1 && anchors2.length === 1 && anchors2[0].entries >= 2
      && !!tip3 && tip3.text.includes('第一次解释回答') && tip3.text.includes('第二次解释回答'),
      JSON.stringify({ ids, anchors2, tip: tip3 ? tip3.text.slice(0, 220) : null }));

    // C6 既有正文文本流/选择无回归
    await page.keyboard.press('Escape');
    await sleep(200);
    const regression = await page.evaluate(() => {
      const bubbles = [...document.querySelectorAll('#chat .row .bubble')];
      const now = bubbles.map((b) => String(b.textContent || '')).join('\u0001');
      // 跨芯片选择：从「解释持久化探针」起，选到「存档内容」止（横跨被标记的那一段）。
      const bubble = window.__nf.bubbleOf([...document.querySelectorAll('#chat .row')].find((r) => String(r.textContent || '').includes('解释持久化探针')));
      const text = String(bubble.textContent || '');
      const from = text.indexOf('解释持久化探针');
      const to = text.indexOf('存档内容') + '存档内容'.length;
      const a = window.__nf.point(bubble, from); const b = window.__nf.point(bubble, to);
      const r = document.createRange(); r.setStart(a.node, a.offset); r.setEnd(b.node, b.offset);
      const s = getSelection(); s.removeAllRanges(); s.addRange(r);
      const selected = String(s);
      const expected = text.slice(from, to);
      return { same: now, selected, expected, chipInside: !!bubble.querySelector('.selection-explain-chip') };
    });
    ok('C6 [desktop] 正文文本流零损失 + 跨标记选择仍取到完整原文（复制语义不变）',
      regression.same === bubblesBefore && regression.chipInside && regression.selected === regression.expected,
      JSON.stringify({ textSame: regression.same === bubblesBefore, chipInside: regression.chipInside, selLen: regression.selected.length, expected: regression.expected.length }));

    report.errors.push(...errors);
    ok('C6b [desktop] 无页面错误', errors.length === 0, JSON.stringify(errors.slice(0, 3)));
    await ctx.close();
  }

  // ── C4 降级：原文被编辑（重定位）/ 消息被删（不画标记但存档不丢）──────────
  if (SCEN === 'all' || SCEN === 'degrade') {
    const { ctx, page, errors, state } = await openPage(browser, {});
    const r1 = await askExplanation(page);
    await waitChip(page);
    await sleep(700);
    await page.keyboard.press('Escape');
    await sleep(400);

    // 编辑：历史文本前加「【改动】」⇒ 行指纹变、偏移变 ⇒ 必须按上下文重新定位
    state.mode = 'edited';
    await page.evaluate(clearCaches);
    await page.reload({ waitUntil: 'load' });
    await waitRows(page);
    const reloc = await waitChip(page, 15000) && await page.evaluate(() => window.__nf.chips());
    await page.locator('#chat .selection-explain-chip').first().click({ timeout: 6000 }).catch(() => {});
    await sleep(500);
    const tipReloc = await page.evaluate(() => window.__nf.tip());
    await page.screenshot({ path: `${EVID}/${TAG}-desktop-7-relocated.png` });
    ok('C4a [desktop] 原文被编辑 ⇒ 按上下文重定位（标记保留且可点开存档）',
      r1.open && !!reloc && reloc.some((c) => c.reloc === '1') && !!tipReloc
      && tipReloc.text.includes('第一次解释回答') && tipReloc.text.includes('重新定位'),
      JSON.stringify({ open: r1.open, chips: reloc ? reloc.map((c) => ({ reloc: c.reloc, text: c.text })) : null, tip: tipReloc ? tipReloc.text.slice(0, 200) : null }));

    // 删除：历史里只剩用户那条 ⇒ 标记不画，但存档仍在（不丢数据）
    state.mode = 'missing';
    await page.evaluate(clearCaches);
    await page.reload({ waitUntil: 'load' });
    await waitRows(page);
    await sleep(800);
    const gone = await page.evaluate(async () => ({
      chips: window.__nf.anchorCount(),
      anchors: (await window.__nf.anchors()).length,
    }));
    await page.screenshot({ path: `${EVID}/${TAG}-desktop-8-message-gone.png` });
    ok('C4b [desktop] 原文所在消息被删 ⇒ 不画标记，但会话存档不丢',
      gone.chips === 0 && gone.anchors >= 1, JSON.stringify(gone));
    report.errors.push(...errors.map((e) => 'C4:' + e));
    await ctx.close();
  }

  // ── 手机 390×844：深浅两档（命中区 ≥20px / 轻点命中 / 长按不冲突）────────
  for (const dark of (SCEN === 'all' || SCEN === 'mobile') ? [false, true] : []) {
    const label = dark ? 'mobile-dark' : 'mobile-light';
    const { ctx, page, errors } = await openPage(browser, { mobile: true, width: 390, height: 844, dark });
    await page.screenshot({ path: `${EVID}/${TAG}-${label}-0-before.png` });
    const r = await askExplanation(page);
    const got = await waitChip(page);
    await sleep(800);
    await page.keyboard.press('Escape');
    await sleep(500);
    const chips = await page.evaluate(() => window.__nf.chips());
    const h = chips.length ? chips[0].rect.h : 0;
    // 命中区实测：取首行行盒（getClientRects()[0]）中心点做 elementFromPoint 命中测试（跨行折行时 union bbox 中心可能落在行间空白）
    const hit = await page.evaluate(() => {
      const a = document.querySelector('#chat .selection-explain-chip');
      if (!a) return null;
      const r = (a.getClientRects && a.getClientRects()[0]) || a.getBoundingClientRect();
      const el = document.elementFromPoint(Math.round(r.left + r.width / 2), Math.round(r.top + r.height / 2));
      return { inside: !!el && (a.contains(el) || el === a), h: Math.round(r.height), x: Math.round(r.left + r.width / 2), y: Math.round(r.top + r.height / 2) };
    });
    await page.screenshot({ path: `${EVID}/${TAG}-${label}-1-underline.png` });
    // 轻点命中 ⇒ 打开存档
    if (hit) await page.touchscreen.tap(hit.x, hit.y).catch(() => {});
    await sleep(600);
    const tip = await page.evaluate(() => window.__nf.tip());
    await page.screenshot({ path: `${EVID}/${TAG}-${label}-2-tap-tip.png` });
    // 长按：600ms 按住再抬起 ⇒ 不得弹出消息上下文菜单（选择/复制语义不被抢）
    await page.keyboard.press('Escape');
    await sleep(200);
    const longPress = await page.evaluate(async () => {
      const a = document.querySelector('#chat .selection-explain-chip');
      if (!a) return { fired: false };
      const r = a.getBoundingClientRect();
      const x = Math.round(r.left + r.width / 2); const y = Math.round(r.top + r.height / 2);
      const opts = { bubbles: true, cancelable: true, clientX: x, clientY: y, pointerType: 'touch', isPrimary: true };
      a.dispatchEvent(new PointerEvent('pointerdown', opts));
      a.dispatchEvent(new TouchEvent('touchstart', { bubbles: true, cancelable: true }));
      await new Promise((res) => setTimeout(res, 650));
      a.dispatchEvent(new TouchEvent('touchend', { bubbles: true, cancelable: true }));
      a.dispatchEvent(new PointerEvent('pointerup', opts));
      await new Promise((res) => setTimeout(res, 120));
      return {
        fired: true,
        chips: document.querySelectorAll('#chat .selection-explain-chip').length,
        menu: !!document.querySelector('.fm-context-menu'),
      };
    });
    const anim = await page.evaluate(() => {
      const a = document.querySelector('#chat .selection-explain-chip');
      if (!a) return null;
      const cs = getComputedStyle(a);
      return { animation: cs.animationName, transition: cs.transitionDuration };
    });
    const ratio = await page.evaluate(() => {
      const a = document.querySelector('#chat .selection-explain-chip');
      if (!a) return null;
      const cs = getComputedStyle(a);
      return { fontSize: cs.fontSize, lineHeight: cs.lineHeight, paddingBlock: cs.paddingTop + '/' + cs.paddingBottom };
    });
    await page.screenshot({ path: `${EVID}/${TAG}-${label}-3-after-long-press.png` });
    ok(`[${label}] 关窗后下划线仍在（手机）`, r.open && got && chips.length > 0, JSON.stringify({ open: r.open, chips: chips.length }));
    ok(`[${label}] 命中区 ≥20px 且中心点命中`, (hit ? hit.h >= 20 && hit.inside : false) && h >= 20,
      JSON.stringify({ hit, h, ratio }));
    ok(`[${label}] 轻点下划线可命中并打开存档`, !!tip && tip.text.includes('第一次解释回答'),
      tip ? tip.text.slice(0, 160) : 'tip=null');
    ok(`[${label}] 长按不冲突（标记仍在、不弹消息上下文菜单）`,
      longPress.fired && !longPress.menu && longPress.chips > 0, JSON.stringify(longPress));
    ok(`[${label}] prefers-reduced-motion 下无动画`, !!anim && anim.animation === 'none' && (anim.transition === 'none' || anim.transition.startsWith('0s')),
      JSON.stringify(anim));
    report.errors.push(...errors.map((e) => label + ':' + e));
    await ctx.close();
  }
} finally {
  await browser.close();
  server.close();
  writeFileSync(`${EVID}/${TAG}-explain-anchor-persist.json`, JSON.stringify({ ...report, rows }, null, 2));
  console.log(`VERDICT=${fail === 0 ? 'PASS' : 'FAIL'} pass=${pass} fail=${fail} evidence=${EVID}/${TAG}-explain-anchor-persist.json`);
  if (fail) process.exitCode = 1;
}
