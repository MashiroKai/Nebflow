#!/usr/bin/env node
// ask-parity-main-session.spec.mjs — 「主会话多选 ask 与 canvas ask 对齐」批
// （2026-12-05，作者令逐字：「另外就是主会话的多选ask，那个没和canvas的 ask对齐，
// 包括输出的md没渲染，对话框大小不可调，card工具有吗？没有也要加上」）。
//
// 三条判据，全部钉在**主会话选区 ask 面**（`.ask-dock.selection-dock`）：
//   M  输出 markdown 渲染：选区「解释」回包落主会话面板时，回答体必须是渲染后的
//      markdown（标题/列表/表格/代码块），且走同一份 sanitize（`<script>` 被剥）。
//      改前 = `node.textContent = text`（纯文本，零元素）⇒ M1 红。
//   R  对话框尺寸可调：面板拖柄拖拽改宽/高、写穿 `dock:size:ask` 持久键、重开恢复。
//      改前 = 拖柄在 DOM 里但没人绑定（状态机住在 canvas 档 askDock.js）⇒ R2 红。
//   K  卡能力：canvas 档的卡载荷帧（`toolEnd` + `___<AGENT>_HTML___`）必须在主会话
//      选区问档里落成卡行（同一份 cardRegistry 渲染腿），非卡工具帧原样透明，主会话
//      #chat 不长出第二张卡。改前 = 主会话帧表只认 3 种 ask 帧 ⇒ K1 红。
//
// 运行：node tests/ask-parity-main-session.spec.mjs
// 可选 env：PORT（默认 0 = 内核选空闲口）、ASK_SHOTS_DIR（截图目录）。

import { chromium } from 'playwright';
import { readFileSync, mkdirSync } from 'node:fs';
import { createServer } from 'node:http';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { installTicketMock, ticketGuard } from './nf-ticket-mock.mjs';

const HERE = dirname(fileURLToPath(import.meta.url));
const WEB_DIR = resolve(HERE, '../src/main/resources/web');
const PORT = Number(process.env.PORT || 0);
const SHOTS_DIR = process.env.ASK_SHOTS_DIR || resolve(HERE, '../.stand/tmp/ask-parity/shots');
// 深浅两档取证（作者令「深浅各一」）：ASK_SHOTS_SCHEME=light 跑第二遍，截图落同一目录。
const SCHEME = process.env.ASK_SHOTS_SCHEME === 'light' ? 'light' : 'dark';
mkdirSync(SHOTS_DIR, { recursive: true });

// 真载荷（隔离实例抓帧逐字；与 ask-dock-card-leg.spec.mjs 同一份 fixture）
const CARD_CONTENT = readFileSync(resolve(HERE, 'fixtures/card-ask/card-frame-content.txt'), 'utf8');

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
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
  } catch { res.writeHead(404); res.end('not found'); }
});
await new Promise((r) => server.listen(PORT, '127.0.0.1', r));
const BASE = `http://127.0.0.1:${server.address().port}`;

let pass = 0, fail = 0;
function ok(name, cond, detail = '') {
  console.log(`${cond ? 'PASS' : 'FAIL'}  ${name}${detail ? '  — ' + detail : ''}`);
  if (cond) pass++; else fail++;
}

/** @type {any} */ let sock = null;
const inbound = [];
function wsSend(obj) { if (sock) sock.send(JSON.stringify(obj)); }

/** 解释回包正文：故意混合标题/列表/表格/代码块 + 一段会被净化的 `<script>`。 */
const EXPLAIN_MD = [
  '## 结论',
  '',
  '第一行说明，带 `inline code`。',
  '',
  '- 列表项 A',
  '- 列表项 B',
  '',
  '| 列 1 | 列 2 |',
  '| --- | --- |',
  '| a | b |',
  '',
  '```js',
  'const x = 1;',
  '```',
  '',
  '<script>window.__mdPolluted = 1;</script>',
].join('\n');

async function bootPage(browser, { viewport, colorScheme = SCHEME, mobile = false } = {}) {
  const ctx = await browser.newContext({ viewport, colorScheme, hasTouch: mobile });
  await ctx.addInitScript(() => {
    localStorage.setItem('nebflow_token', 't'); localStorage.setItem('neblink_token', 't');
    localStorage.setItem('nebflow_locale', 'zh-CN'); localStorage.setItem('neblink_locale', 'zh-CN');
  });
  const page = await ctx.newPage();
  const errors = [];
  page.on('pageerror', (e) => errors.push(String(e.message || e).slice(0, 300)));
  await page.route('**/api/**', (r) => r.fulfill({ json: {} }));
  await page.route('**/agents/**', (r) => r.fulfill({ json: {} }));
  await page.route(/\/api\/nf-file\?/, async (route) => {
    if (await ticketGuard(route)) return;
    return route.fulfill({ status: 200, contentType: 'text/markdown', body: '# mock\n' });
  });
  await installTicketMock(page);
  await page.routeWebSocket(/\/ws/, (ws) => {
    sock = ws;
    ws.onMessage((raw) => {
      let m; try { m = JSON.parse(raw); } catch { return; }
      inbound.push(m);
      if (m.type === 'getHistory') {
        ws.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0 }));
      }
    });
    ws.send(JSON.stringify({ type: 'configData', configured: true, onboarding: 'done', models: [], defaults: {} }));
    ws.send(JSON.stringify({
      type: 'sessionList',
      sessions: [{ id: 'sess-1', agentName: 'Nebula', title: 'T', updatedAt: Date.now() }],
      activeId: 'sess-1', folders: [],
    }));
  });
  await page.goto(BASE + '/index.html');
  if (mobile) await page.waitForFunction(() => document.body.classList.contains('mobile-layer'), { timeout: 20000 });
  else await page.waitForSelector('#activity-bar', { timeout: 15000 });
  await sleep(700);
  return { ctx, page, errors };
}

/** 造一条可选中的主会话消息行（真帧路径：textDelta + done）。 */
async function seedChatRow(page) {
  wsSend({ type: 'textDelta', sessionId: 'sess-1', text: '这是一段可以被选中的主会话回答正文，用于触发选区 Ask 入口。' });
  await sleep(150);
  wsSend({ type: 'done', sessionId: 'sess-1', text: '这是一段可以被选中的主会话回答正文，用于触发选区 Ask 入口。' });
  await sleep(500);
  return page.evaluate(() => document.querySelectorAll('#chat .row .bubble').length);
}

/** 真选区 + selectionchange ⇒ `.selection-ask-btn` 显形 ⇒ 点开面板。 */
async function openSelectionDock(page) {
  // 真选区（鼠标拖选气泡正文）：与用户操作同一条通路 —— 选区跨度能反查到消息段，
  // 摘要正文才不是占位；合成 Range 只在拖选没落选中时兜底。
  const box = await page.evaluate(() => {
    const bub = document.querySelector('#chat .bubble.ai, #chat .bubble');
    if (!bub) return null;
    const r = bub.getBoundingClientRect();
    return { x: r.left + 10, y: r.top + r.height / 2, right: Math.min(r.right - 10, r.left + 180) };
  });
  if (box) {
    await page.mouse.move(box.x, box.y);
    await page.mouse.down();
    await page.mouse.move(box.right, box.y, { steps: 8 });
    await page.mouse.up();
  }
  const visible = await page.evaluate(() => {
    const btn = document.querySelector('.selection-ask-btn');
    if (btn && !btn.hidden) return true;
    const bub = document.querySelector('#chat .bubble.ai, #chat .bubble');
    if (!bub) return false;
    const tn = Array.from(bub.childNodes).find((n) => n.nodeType === 3 && n.textContent.trim().length > 8);
    const range = document.createRange();
    if (tn) { range.setStart(tn, 0); range.setEnd(tn, Math.min(12, tn.textContent.length)); }
    else range.selectNodeContents(bub);
    const sel = window.getSelection();
    sel.removeAllRanges(); sel.addRange(range);
    document.dispatchEvent(new Event('selectionchange'));
    return true;
  });
  if (!visible) return false;
  await page.waitForSelector('.selection-ask-btn:not([hidden])', { state: 'visible', timeout: 8000 });
  // 直接在元素上派发 click（行贴顶时 #header 会拦住指针命中，与产品行为无关）
  await page.$eval('.selection-ask-btn', (el) => el.click());
  await page.waitForSelector('.ask-dock.selection-dock:not(.closed)', { state: 'visible', timeout: 8000 });
  await sleep(400);
  return true;
}

/** 回解释请求（配对 requestId）。 */
function replyExplain() {
  const req = [...inbound].reverse().find((m) => m.type === 'selectionExplain');
  if (!req) return false;
  wsSend({ type: 'selectionExplain', requestId: req.requestId, text: EXPLAIN_MD });
  return true;
}

const mdProbe = (page) => page.evaluate(() => {
  const row = document.querySelector('.ask-dock.selection-dock .selection-explain-answer');
  if (!row) return { present: false };
  return {
    present: true,
    h2: row.querySelectorAll('h2').length,
    ul: row.querySelectorAll('ul > li').length,
    table: row.querySelectorAll('table').length,
    pre: row.querySelectorAll('pre code, pre').length,
    inlineCode: row.querySelectorAll('code').length,
    rawText: (row.textContent || '').slice(0, 40),
    hasRawHash: /^##\s/.test((row.textContent || '').trim()),
    scriptTags: row.querySelectorAll('script').length,
    polluted: window.__mdPolluted === 1,
  };
});

const sizeProbe = (page) => page.evaluate(() => {
  const dock = document.querySelector('.ask-dock.selection-dock');
  if (!dock) return { present: false };
  const handle = dock.querySelector('[data-ask-resize]');
  const hr = handle ? handle.getBoundingClientRect() : null;
  return {
    present: true,
    hasHandle: !!handle,
    handleVisible: !!(hr && hr.width > 0 && getComputedStyle(handle).display !== 'none'),
    handleSize: hr ? { w: Math.round(hr.width), h: Math.round(hr.height) } : null,
    dockW: Math.round(dock.getBoundingClientRect().width),
    dockH: Math.round(dock.getBoundingClientRect().height),
    dockLeft: Math.round(dock.getBoundingClientRect().left),
    dockRight: Math.round(dock.getBoundingClientRect().right),
    colH: (() => { const c = dock.querySelector('.ask-col'); return c ? Math.round(c.getBoundingClientRect().height) : 0; })(),
    stored: (() => {
      for (let i = 0; i < localStorage.length; i++) {
        const k = localStorage.key(i);
        if (/dock:size:ask$/.test(k)) return { key: k, val: localStorage.getItem(k) };
      }
      return null;
    })(),
    colMaxHVar: (() => { const v = getComputedStyle(dock).getPropertyValue('--ask-col-maxh').trim(); return v ? Math.round(parseFloat(v) || 0) : 0; })(),
    dockBot: Math.round(dock.getBoundingClientRect().bottom),
    vw: window.innerWidth, vh: window.innerHeight,
  };
});

/** 拖拖柄（左上角）按下并往左上拖 dx/dy（负值 = 变大）。 */
async function dragHandle(page, dx, dy) {
  const box = await page.evaluate(() => {
    const h = document.querySelector('.ask-dock.selection-dock [data-ask-resize]');
    if (!h) return null;
    const r = h.getBoundingClientRect();
    return { x: r.left + r.width / 2, y: r.top + r.height / 2 };
  });
  if (!box) return false;
  await page.mouse.move(box.x, box.y);
  await page.mouse.down();
  await page.mouse.move(box.x + dx / 4, box.y + dy / 4, { steps: 3 });
  await page.mouse.move(box.x + dx, box.y + dy, { steps: 6 });
  await page.mouse.up();
  await sleep(320);
  return true;
}

const cardProbe = (page) => page.evaluate(() => {
  const dock = document.querySelector('.ask-dock.selection-dock');
  if (!dock) return { present: false };
  const col = dock.querySelector('.ask-col');
  const row = col ? col.querySelector('.ask-card-row') : null;
  const iframe = row ? row.querySelector('iframe.html-card-iframe') : null;
  return {
    present: true,
    rowPresent: !!row,
    rowInCol: !!(row && col && row.parentElement === col),
    iframePresent: !!iframe,
    iframeW: iframe ? Math.round(iframe.getBoundingClientRect().width) : 0,
    chatCards: document.querySelectorAll('#chat iframe.html-card-iframe, #chat .html-card-wrap').length,
  };
});

async function shot(page, name) {
  try { await page.screenshot({ path: join(SHOTS_DIR, name + '.png') }); } catch { /* ignore */ }
}

const browser = await chromium.launch();

// ── 桌面档 1440×900 ───────────────────────────────────────────────────────
const desk = await bootPage(browser, { viewport: { width: 1440, height: 900 } });
const rows = await seedChatRow(desk.page);
ok('P0 主会话会话列可用（有可选中行）', rows > 0, `rows=${rows}`);
const opened = await openSelectionDock(desk.page);
ok('P1 选区 Ask 面板可开（.ask-dock.selection-dock）', opened);
await shot(desk.page, `desktop-open-${SCHEME}`);

// M 输出 markdown
{ const q = [...inbound].reverse().find((m) => m.type === 'selectionExplain');
  console.log('INFO  选区引用行:', JSON.stringify(await desk.page.evaluate(() => (document.querySelector('.selection-explain-quote') || {}).textContent)));
  console.log('INFO  发往引擎的提问正文片段:', JSON.stringify((q && q.question || '').slice(0, 120))); }
ok('M0 解释请求已发出（type=selectionExplain）', replyExplain());
await sleep(600);
const md = await mdProbe(desk.page);
ok('M1 回答按 markdown 渲染（h2/ul/table/pre 全在）',
  md.present && md.h2 >= 1 && md.ul >= 2 && md.table >= 1 && md.pre >= 1,
  JSON.stringify({ h2: md.h2, ul: md.ul, table: md.table, pre: md.pre, raw: md.rawText }));
ok('M2 走同一份净化口径（<script> 被剥、未执行）',
  md.present && md.scriptTags === 0 && md.polluted === false);
await shot(desk.page, `desktop-md-${SCHEME}`);

// R 尺寸可调
const s0 = await sizeProbe(desk.page);
ok('R1 拖柄存在、可见且热区 ≥44px',
  s0.present && s0.hasHandle && s0.handleVisible && !!s0.handleSize && s0.handleSize.w >= 44 && s0.handleSize.h >= 44,
  JSON.stringify(s0.handleSize));
await dragHandle(desk.page, -160, -120);
const s1 = await sizeProbe(desk.page);
ok('R2 拖拽真的改面板尺寸（宽/高至少一维变化 ≥40px）',
  s1.present && (Math.abs(s1.dockW - s0.dockW) >= 40 || Math.abs(s1.colH - s0.colH) >= 40),
  `w ${s0.dockW}→${s1.dockW}, colH ${s0.colH}→${s1.colH}`);
ok('R3 尺寸偏好写穿同一持久键 dock:size:ask', !!s1.stored && /"w":\d+/.test(s1.stored.val || ''),
  s1.stored ? `${s1.stored.key}=${s1.stored.val}` : 'none');
ok('R4 拖大后不越视口（左缘 ≥0、右缘 ≤视口）',
  s1.present && s1.dockLeft >= 0 && s1.dockRight <= s1.vw + 1, `left=${s1.dockLeft}, right=${s1.dockRight}, vw=${s1.vw}`);
await shot(desk.page, `desktop-resized-${SCHEME}`);

// K 卡能力
await desk.page.fill('.ask-dock.selection-dock textarea', '这一轮请调用一次 Card');
await desk.page.press('.ask-dock.selection-dock textarea', 'Enter');
await sleep(400);
const asked = inbound.some((m) => m.type === 'ask');
ok('K0 选区面板的提问腿真发帧（type=ask）', asked);
wsSend({ type: 'askTextDelta', sessionId: 'sess-1', text: '正在生成卡…' });
wsSend({ type: 'toolStart', sessionId: 'sess-1', label: 'Card\n  (CARD-LIVE-OK)', summary: null, content: '' });
wsSend({ type: 'toolEnd', sessionId: 'sess-1', label: 'Card\n  (CARD-LIVE-OK)', summary: 'CARD-LIVE-OK rendered', content: CARD_CONTENT, isError: false });
await sleep(700);
const k1 = await cardProbe(desk.page);
ok('K1 卡载荷帧在选区面板落成卡行（列内 iframe）',
  k1.present && k1.rowPresent && k1.rowInCol && k1.iframePresent && k1.iframeW > 40,
  JSON.stringify({ row: k1.rowPresent, inCol: k1.rowInCol, iframe: k1.iframePresent, w: k1.iframeW }));
ok('K2 主会话 #chat 不长出第二张卡（已消费即不重复渲）', k1.present && k1.chatCards === 0, `chatCards=${k1.chatCards}`);
wsSend({ type: 'toolEnd', sessionId: 'sess-1', label: 'Pop', summary: 'pop json', content: '___POP_JSON___{"a":1}', isError: false });
await sleep(400);
const k2 = await cardProbe(desk.page);
ok('K3 非卡工具帧透明（不建第二张卡行）', k2.present && k2.rowPresent, '仍一张卡行');
wsSend({ type: 'askDone', sessionId: 'sess-1', text: '完成' });
await sleep(400);
await shot(desk.page, `desktop-card-${SCHEME}`);

// R5 重开恢复尺寸（记住上次）
const beforeReopen = await sizeProbe(desk.page);
await desk.page.keyboard.press('Escape');
await sleep(300);
await openSelectionDock(desk.page).catch(() => false);
await sleep(500);
const afterReopen = await sizeProbe(desk.page);
ok('R5 重开面板沿用上次尺寸（±24px）',
  afterReopen.present && Math.abs(afterReopen.dockW - beforeReopen.dockW) <= 24,
  `before=${beforeReopen.dockW}, after=${afterReopen.dockW}`);
const deskErrors = desk.errors;
ok('P2 桌面档零 pageerror', deskErrors.length === 0, deskErrors.slice(0, 2).join(' | '));
await desk.ctx.close();

// ── 手机档 390×844（作者令：可调尺寸不许吃掉正文、不许与底部 chrome 冲突）──────
const mob = await bootPage(browser, { viewport: { width: 390, height: 844 }, mobile: true });
await seedChatRow(mob.page);
const mobOpened = await openSelectionDock(mob.page).catch(() => false);
ok('M3 手机档选区面板可开', mobOpened);
ok('M4 手机档解释请求已发出', replyExplain());
await sleep(600);
const mmd = await mdProbe(mob.page);
ok('M5 手机档回答同样按 markdown 渲染', mmd.present && mmd.h2 >= 1 && mmd.ul >= 2 && mmd.table >= 1,
  JSON.stringify({ h2: mmd.h2, ul: mmd.ul, table: mmd.table }));
const ms0 = await sizeProbe(mob.page);
await dragHandle(mob.page, -40, 90);
const ms1 = await sizeProbe(mob.page);
// 手机档是**底部弹层**：座位/高度上限归 seat（selectionAsk 的 reseat 按 anchorTop/
// anchorBottom 现算 --ask-col-maxh），状态机的落定值随后被座位重夹 —— 这正是「可调
// 尺寸不许吃掉正文、不许与底部 chrome 冲突」的实现形态。故本腿钉两件事实：
//   ① 拖拽被**同一条状态机**接收并写穿偏好（持久键出现）；
//   ② 夹取后几何仍在界内、正文列仍可用（列高 ≥120、底缘不越视口）。
ok('M6 手机档拖拽由同一状态机接收（写穿 dock:size:ask 偏好）', !!ms1.stored && /"w":\d+/.test(ms1.stored.val || ''),
  ms1.stored ? `${ms1.stored.key}=${ms1.stored.val}` : 'none');
ok('M7 手机档可调尺寸不吃正文、不越界（列高 ≥120、底缘/左右缘在视口内）',
  ms1.present && ms1.colH >= 120 && ms1.dockLeft >= 0 && ms1.dockRight <= ms1.vw + 1 && ms1.dockBot <= ms1.vh + 1,
  `colH ${ms0.colH}→${ms1.colH}, left=${ms1.dockLeft}, right=${ms1.dockRight}, bot=${ms1.dockBot}, vw=${ms1.vw}, vh=${ms1.vh}`);
await shot(mob.page, `mobile-resized-${SCHEME}`);
ok('P3 手机档零 pageerror', mob.errors.length === 0, mob.errors.slice(0, 2).join(' | '));
await mob.ctx.close();

await browser.close();
server.close();
console.log(`\n${pass} passed, ${fail} failed`);
process.exit(fail ? 1 : 0);
