#!/usr/bin/env node
// ask-attach-isolation.spec.mjs — Canvas Ask 附件串扰与 Windows 路径绑定验收（#3379 接手批）。
//
// 断言面（同断言基点红 / 候选绿）：
//   B1 Ask 面板内粘贴图片 → 只进 Ask 托盘，不进主会话 pendingAttachments（串入主会话红基点）
//   B2 Ask 面板内拖放图片 → 只进 Ask 托盘（canvasDrop 捕获相位不再截胡）
//   B3 文件 A 的草稿不漂进文件 B：A 附图 → 切 B（托盘空）→ 切回 A（托盘仍在）
//   B4 同名并发（absPath 不同）：两文件各自草稿互不串
//   B5 撤除托盘件 → take() 不再交出被撤的件（晚回调不复活已取消件）
//   B6 纯文字（正斜杠路径）发送：askQuestion 帧带服务端权威 sid（askState 先于 askQuestion）
//   B7 反斜杠路径变体（Windows D:\x vs D:/x）：askOpen 后端经 expandTilde 规范化绑定；前端按路径对账同会话
//   B8 切换/关闭/恢复会话：A 图草稿不串 B 的发送帧
//   E 全程零 pageerror
// Run: node tests/ask-attach-isolation.spec.mjs
import { chromium } from 'playwright';
import { createHash } from 'node:crypto';
import { createServer } from 'node:http';
import { readFileSync, mkdirSync } from 'node:fs';
import { dirname, extname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { installTicketMock } from './nf-ticket-mock.mjs';

const HERE = dirname(fileURLToPath(import.meta.url));
const WEB_DIR = resolve(HERE, '..', 'src', 'main', 'resources', 'web');
const SHOTS_ROOT = process.env.EVIDENCE_DIR || 'D:/stand/stand/.stand/tmp/ask-attachment-isolation/evidence/ask-attach-isolation';
const PORT = Number(process.env.PORT || 8292);
const BASE = `http://127.0.0.1:${PORT}`;
const MIME = { '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.svg': 'image/svg+xml', '.png': 'image/png', '.json': 'application/json', '.woff2': 'font/woff2' };
const PNG = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVQI12P4z8AAAAMBAQDJ/pLvAAAAAElFTkSuQmCC', 'base64');

const server = createServer((req, res) => {
  const url = new URL(req.url, BASE);
  let p = decodeURIComponent(url.pathname);
  if (p === '/') p = '/index.html';
  const file = join(WEB_DIR, p);
  if (!file.startsWith(WEB_DIR)) { res.writeHead(403); res.end(); return; }
  let body;
  try { body = readFileSync(file); } catch { res.writeHead(404); res.end('not found'); return; }
  res.writeHead(200, { 'Content-Type': MIME[extname(file)] || 'application/octet-stream' });
  res.end(body);
});
await new Promise((r) => server.listen(PORT, '127.0.0.1', r));

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
let pass = 0, fail = 0;
const failures = [];
function ok(tag, name, cond, detail = '') {
  const line = `${cond ? 'PASS' : 'FAIL'}  [${tag}]  ${name}${detail ? '  — ' + detail : ''}`;
  console.log(line);
  if (cond) pass++; else { fail++; failures.push(line); }
}

// 模拟服务端权威 sid：sha256(normalize(absPath)) 前 8 hex —— 与后端 expandTilde
// + normalizeSeparators（Windows 把 / 归一为 \ 再哈希）对齐：这里用「正斜杠归一为
// 反斜杠」模拟 Windows 后端归一形状，使 D:/x 与 D:\x 哈希同键且**不同于**前端
// ensureSid 对原始正斜杠串的哈希 —— 发送帧只有拿到 mock 回的 askState（服务端权威
// sid）才能命中，从而证明绑定真走了服务端权威链路。
const norm = (p) => String(p).trim().replace(/\\/g, '/');
const normWin = (p) => norm(p).replace(/\//g, '\\');
const serverSidOf = (p) => 'ask-' + createHash('sha256').update(normWin(p), 'utf8').digest('hex').slice(0, 8);

async function boot(browser, { viewport } = { viewport: { width: 1280, height: 900 } }) {
  const ctx = await browser.newContext({ viewport });
  await ctx.addInitScript(() => {
    localStorage.setItem('nebflow_token', 't'); localStorage.setItem('neblink_token', 't');
    localStorage.setItem('nebflow_locale', 'zh-CN'); localStorage.setItem('neblink_locale', 'zh-CN');
    localStorage.setItem('nebflow_canvas_tabs', JSON.stringify({ v: 2, tabs: [] }));
    localStorage.setItem('neblink_canvas_tabs', JSON.stringify({ v: 2, tabs: [] }));
  });
  const page = await ctx.newPage();
  const errors = [];
  page.on('pageerror', (e) => errors.push(String(e.message || e).slice(0, 300)));
  const inbound = [];
  const wsRefs = { send: null };
  await page.route('**/api/**', (r) => r.fulfill({ json: {} }));
  await installTicketMock(page);
  await page.routeWebSocket(/\/ws/, (sock) => {
    wsRefs.send = (obj) => sock.send(JSON.stringify(obj));
    sock.onMessage((raw) => {
      let m; try { m = JSON.parse(raw); } catch { return; }
      inbound.push(m);
      if (m.type === 'getHistory') sock.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0 }));
      if (m.type === 'askOpen') {
        // 服务端权威：expandTilde + Windows 分隔符归一后的哈希；回显 file = 正斜杠展示形状。
        const abs = normWin((m.file && m.file.absPath) || '');
        const sid = serverSidOf(abs);
        sock.send(JSON.stringify({ type: 'askState', requestId: m.requestId, sessionId: sid, sessionKey: 'ask:' + sid.slice(4, 8), file: norm(m.file.absPath), fileName: (m.file && m.file.name) || 'file', messages: [] }));
      }
    });
    sock.send(JSON.stringify({ type: 'configData', configured: true, onboarding: 'done', models: [], defaults: {} }));
    sock.send(JSON.stringify({ type: 'sessionList', sessions: [{ id: 'sess-1', agentName: 'Stand', title: 'T', updatedAt: Date.now() }], activeId: 'sess-1', folders: [] }));
  });
  await page.goto(BASE + '/index.html');
  await page.waitForSelector('#activity-bar', { state: 'attached', timeout: 20000 });
  await sleep(700);
  return { ctx, page, errors, inbound, wsSend: (obj) => wsRefs.send && wsRefs.send(obj) };
}

async function openFile(page, name, absPath) {
  await page.evaluate(({ name: n, absPath: ap }) => {
    window.dispatchEvent(new CustomEvent('workspace-open-item', {
      detail: { id: 'file:' + ap, itemType: 'markdown', title: n, content: `# ${n}\n\nmock body\n`, absPath: ap, pinned: true },
    }));
  }, { name, absPath });
  const cssEscaped = absPath.replace(/\\/g, '\\\\');
  await page.waitForSelector(`.canvas-tab-pane[data-tab-id="file:${cssEscaped}"]`, { state: 'visible', timeout: 10000 });
  await sleep(300);
}

async function dockState(page) {
  return page.evaluate(() => ({
    chips: document.querySelectorAll('.ask-dock .ask-media-chip').length,
    chipNames: Array.from(document.querySelectorAll('.ask-dock .ask-media-chip img')).map((i) => i.getAttribute('title')),
    userImgs: document.querySelectorAll('.ask-dock .ask-bub.user .ask-msg-img').length,
    // 主会话输入框附件条（串扰探针）
    mainAttChips: document.querySelectorAll('#attachment-preview .att-thumb, #attachment-preview .att-file-icon').length,
    mainAttCount: (() => { const el = document.getElementById('attachment-preview'); return el ? el.children.length : -1; })(),
  }));
}

/** 往 Ask 输入条粘贴一张图片（合成 DataTransfer 剪贴板事件） */
async function pasteImageIntoAsk(page) {
  await page.evaluate(() => {
    const b64 = 'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVQI12P4z8AAAAMBAQDJ/pLvAAAAAElFTkSuQmCC';
    const bin = atob(b64);
    const bytes = new Uint8Array(bin.length);
    for (let i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
    const file = new File([bytes], 'paste-clip.png', { type: 'image/png' });
    const dt = new DataTransfer();
    dt.items.add(file);
    const input = document.querySelector('.ask-dock textarea');
    const ev = new ClipboardEvent('paste', { bubbles: true, cancelable: true, clipboardData: dt });
    input.dispatchEvent(ev);
  });
}

async function run(browser, tag) {
  const shotsDir = join(SHOTS_ROOT, tag);
  mkdirSync(shotsDir, { recursive: true });
  const { ctx, page, errors, inbound, wsSend } = await boot(browser);
  try {
    const absA = 'D:/stand-tmp/ask-fixture/iso-甲.md';
    const absB = 'D:/stand-tmp/ask-fixture/iso-乙.md';
    const sidA = serverSidOf(absA);
    const sidB = serverSidOf(absB);

    await openFile(page, 'iso-甲.md', absA);
    await page.click('.ask-fab'); await sleep(400);

    // B1 粘贴图片：只进 Ask 托盘，不进主会话
    await pasteImageIntoAsk(page);
    await sleep(500);
    let st = await dockState(page);
    ok(tag, 'B1 粘贴图 → Ask 托盘 1 件', st.chips === 1, JSON.stringify(st));
    ok(tag, 'B1 粘贴图 → 主会话附件条零串入', st.mainAttCount <= 0, JSON.stringify(st));
    await page.screenshot({ path: join(shotsDir, '01-paste-ask-tray.png') });

    // B2 拖放图片到 Ask 面板
    await page.evaluate(() => {
      const b64 = 'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVQI12P4z8AAAAMBAQDJ/pLvAAAAAElFTkSuQmCC';
      const bin = atob(b64);
      const bytes = new Uint8Array(bin.length);
      for (let i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
      const file = new File([bytes], 'drop-clip.png', { type: 'image/png' });
      const dt = new DataTransfer();
      dt.items.add(file);
      dt.types.push === undefined; // noop
      Object.defineProperty(dt, 'types', { value: ['Files'] });
      const panel = document.querySelector('.ask-dock');
      const rect = panel.getBoundingClientRect();
      const ev = new DragEvent('drop', { bubbles: true, cancelable: true, clientX: rect.left + rect.width / 2, clientY: rect.top + rect.height / 2 });
      Object.defineProperty(ev, 'dataTransfer', { value: dt });
      panel.dispatchEvent(ev);
    });
    await sleep(500);
    st = await dockState(page);
    ok(tag, 'B2 拖放图 → Ask 托盘 2 件（canvasDrop 不截胡）', st.chips === 2, JSON.stringify(st));
    await page.screenshot({ path: join(shotsDir, '02-drop-ask-tray.png') });

    // B3 切到文件 B：托盘应空；切回 A：托盘应仍在（2 件）
    await openFile(page, 'iso-乙.md', absB);
    await sleep(400);
    st = await dockState(page);
    ok(tag, 'B3 切到 B：托盘空（A 的草稿不漂过来）', st.chips === 0, JSON.stringify(st));
    await page.click('.ask-fab'); await sleep(300); // 关 B 的 dock（同一 dock）
    await page.click('.ask-fab'); await sleep(400);
    // 切回 A
    await openFile(page, 'iso-甲.md', absA);
    await sleep(400);
    st = await dockState(page);
    ok(tag, 'B3 切回 A：托盘仍是 2 件（草稿保留）', st.chips === 2, JSON.stringify(st));
    await page.screenshot({ path: join(shotsDir, '03-switch-back-tray.png') });

    // B5 撤除一件 → 发送时只交出 1 件
    await page.click('.ask-dock .ask-media-chip .ask-media-rm');
    await sleep(300);
    st = await dockState(page);
    ok(tag, 'B5 撤除后托盘 1 件', st.chips === 1, JSON.stringify(st));
    const markSend = inbound.length;
    await page.fill('.ask-dock textarea', '带图提问');
    await page.click('.ask-dock .ask-send');
    await sleep(1500);
    const askFramesA = inbound.slice(markSend).filter((m) => m.type === 'askQuestion');
    ok(tag, 'B5 发送帧恰 1 条且只带 1 张图（被撤的件不出现在载荷里）',
      askFramesA.length === 1 && Array.isArray(askFramesA[0].attachments) && askFramesA[0].attachments.length === 1,
      JSON.stringify(askFramesA.map((f) => ({ att: (f.attachments || []).length, sid: f.sessionId }))));
    ok(tag, 'B6 发送帧的 sessionId = 服务端权威 sid（askState 先行绑定）',
      askFramesA.length === 1 && askFramesA[0].sessionId === sidA,
      JSON.stringify({ got: askFramesA[0] && askFramesA[0].sessionId, want: sidA }));
    ok(tag, 'B6 askQuestion 前有对应 askOpen 绑定帧（绑定先行；askState 为 mock→page 方向不入 inbound）',
      inbound.slice(0, markSend).some((m) => m.type === 'askOpen' && norm((m.file && m.file.absPath) || '') === norm(absA)));
    wsSend({ type: 'textDelta', sessionId: sidA, delta: '收到' });
    await sleep(120);
    wsSend({ type: 'done', sessionId: sidA });
    await sleep(300);

    // B4/B7 反斜杠变体：打开 D:\stand-tmp\ask-fixture\iso-丙.md（与 D:/…/iso-丙.md 服务端同 sid）。
    // 前端 tab id 内含反斜杠（id = file:<absPath> 原样），CSS 属性选择器要转义反斜杠。
    const absC = 'D:/stand-tmp/ask-fixture/iso-丙.md';
    const absCBs = 'D:\\stand-tmp\\ask-fixture\\iso-丙.md';
    const sidC = serverSidOf(absC);
    await openFile(page, 'iso-丙.md', absCBs);
    await sleep(400);
    st = await dockState(page);
    ok(tag, 'B4 反斜杠路径打开 → 托盘空（不串 A/B 草稿）', st.chips === 0, JSON.stringify(st));
    const markC = inbound.length;
    await page.fill('.ask-dock textarea', '你好');
    await page.click('.ask-dock .ask-send');
    await sleep(1200);
    const fC = inbound.slice(markC).find((m) => m.type === 'askQuestion');
    ok(tag, 'B7 纯文字「你好」（反斜杠路径）→ 帧 sessionId = 服务端权威 sid（不再 no file binding）',
      !!fC && fC.sessionId === sidC, JSON.stringify({ got: fC && fC.sessionId, want: sidC }));
    wsSend({ type: 'textDelta', sessionId: sidC, delta: '好' });
    await sleep(120);
    wsSend({ type: 'done', sessionId: sidC });
    await sleep(300);

    // B8 切回 A 发第二条：不带上一文件草稿（托盘已清空后不再复活）
    await openFile(page, 'iso-甲.md', absA);
    await sleep(400);
    st = await dockState(page);
    ok(tag, 'B8 切回 A：托盘空（发送后草稿清空，不复活不串）', st.chips === 0, JSON.stringify(st));
    const markD = inbound.length;
    await page.fill('.ask-dock textarea', '第二条');
    await page.click('.ask-dock .ask-send');
    await sleep(1000);
    const fD = inbound.slice(markD).find((m) => m.type === 'askQuestion');
    ok(tag, 'B8 第二条帧 sessionId 仍是 sidA、零附件', !!fD && fD.sessionId === sidA && !('attachments' in (fD || {})),
      JSON.stringify({ got: fD && fD.sessionId, keys: fD && Object.keys(fD) }));
    wsSend({ type: 'textDelta', sessionId: sidA, delta: '好' });
    await sleep(120);
    wsSend({ type: 'done', sessionId: sidA });
    await sleep(200);

    const errs = errors.length;
    ok(tag, 'E 全程零 pageerror', errs === 0, errs ? errors.join(' | ') : '');
    await page.screenshot({ path: join(shotsDir, '09-final.png') });
  } finally {
    await ctx.close();
  }
}

const browser = await chromium.launch();
try {
  await run(browser, 'desktop-1280x900');
} finally {
  await browser.close();
  server.close();
}
console.log(`\nask-attach-isolation: ${pass} passed, ${fail} failed`);
if (fail) { console.log(failures.join('\n')); process.exit(1); }
