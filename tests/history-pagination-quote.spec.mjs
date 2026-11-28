// history-pagination-quote.spec.mjs — 作者报障（2026-11-29 05:59 +08 逐字「另外还有
// 缺陷就是加载出来的历史消息 无法引用」）的回归网。
//
// 面 = 手机网页上滑补页（`mountHistoryPageChunked`，persistence.js #922 分帧构建腿）
// 落进 DOM 的**既有消息**的行引用入口：挂钮 → 点击 → 引用条 → 发出序列化 → 回放/跳转。
//
// 驱动真实模块（无 stub、无打包）：tests/fixtures/quote-message/harness.html
// （author 已验证的既有壳，本批**零改动**——夹具不重叠：本文件是新增件）。
// 补页腿按 main.js 的同形调用驱动器（同一函数、同一 onBuilt 原子 prepend 语义）。
//
// 需求覆盖（作者点名逐条 → 用例号）：
//   ① 连续分页的普通用户/助手消息    → P1 P2
//   ② 附件引用按既有语义            → P4
//   ③ 设置关闭过程事件仍可引用可见消息 → P5
//   ④ 重复加载不重复挂钮            → P6
//   ⑤ 不拿时间戳/DOM 序号冒充消息身份 → P3（身份 = 行 dataset.msgId，与时间戳无关）
//   ⑥ 初屏/实时 + 滚动锚点不回归      → P7 P8
//   ⑦ 回放/跳转（引用块可点性）      → P7
//   ⑧ 不泄漏隐藏事件 / 跨会话内容    → P5（行身份逐行对账，不串行）
//
// 改前红 = 分页页只有**每页末片**（跨 prepend 那一帧）拿到引用钮：同一夹具 40 行里
// 8 行有、32 行没有（P1 红）；脱管期被跳过的引用块可点性也一并缺失（P7 红）。
// 改后绿 = 全行各一枚、身份逐行对账、跨页跳转 ready。
//
// Run: node node_modules/@playwright/test/cli.js test tests/history-pagination-quote.spec.mjs
//   基线对照（改前）：QUOTE_HARNESS_ROOT=<改动前检出> 同上命令 —— 同一份 spec、
//   同一夹具，只把被服务的 web 根换成改前树。

import { test, expect } from '@playwright/test';
import { spawn } from 'node:child_process';
import fs from 'node:fs';
import net from 'node:net';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = path.dirname(fileURLToPath(import.meta.url));
const BRANCH_ROOT = path.resolve(HERE, '..');
// 被服务的 web 根：默认 = 本分支检出；QUOTE_HARNESS_ROOT 指定改前对照树（红线取证）。
const WEB_ROOT = process.env.QUOTE_HARNESS_ROOT ? path.resolve(process.env.QUOTE_HARNESS_ROOT) : BRANCH_ROOT;
const HARNESS_PATH = '/tests/fixtures/quote-message/harness.html';
const SHOT_DIR = process.env.QUOTE_SHOT_DIR
  || path.join(BRANCH_ROOT, '.stand/tmp/history-message-quote/evidence');
const MOBILE = { width: 390, height: 844 };

let port;
let server;
let browser;
let engineLabel = '';

function freePort() {
  return new Promise((resolve, reject) => {
    const srv = net.createServer();
    srv.listen(0, '127.0.0.1', () => {
      const p = srv.address().port;
      srv.close(() => resolve(p));
    });
    srv.on('error', reject);
  });
}

async function waitForPrereqs() {
  for (let i = 0; i < 120; i++) {
    try {
      const r = await fetch(`http://127.0.0.1:${port}${HARNESS_PATH}`);
      if (r.ok) return;
    } catch { /* server not up yet */ }
    await new Promise(r => setTimeout(r, 100));
  }
  throw new Error('static server never became ready');
}

/** 引擎解析（不安装浏览器 —— 本机策略）：bundled chromium → msedge → chrome。
 *  全不可用 ⇒ 显式失败（绝不静默假绿）。 */
async function launchEngine() {
  const { chromium } = await import('@playwright/test');
  const tries = [
    ['bundled', () => chromium.launch({ headless: true })],
    ['msedge', () => chromium.launch({ channel: 'msedge', headless: true })],
    ['chrome', () => chromium.launch({ channel: 'chrome', headless: true })],
  ];
  const errs = [];
  for (const [label, fn] of tries) {
    try {
      const b = await fn();
      engineLabel = label;
      return b;
    } catch (e) {
      errs.push(`${label}: ${String(e.message || e).split('\n')[0]}`);
    }
  }
  throw new Error(`no usable browser engine (no install attempted): ${errs.join(' | ')}`);
}

test.beforeAll(async () => {
  expect(fs.existsSync(path.join(WEB_ROOT, HARNESS_PATH.replace(/^\//, ''))), `harness 在被服务的根内: ${WEB_ROOT}`).toBe(true);
  fs.mkdirSync(SHOT_DIR, { recursive: true });
  port = await freePort();
  server = spawn('python3', ['-m', 'http.server', String(port), '--bind', '127.0.0.1'], {
    cwd: WEB_ROOT, stdio: 'ignore',
  });
  await waitForPrereqs();
  browser = await launchEngine();
  console.log(`[history-pagination-quote] webRoot=${WEB_ROOT} engine=${engineLabel} port=${port}`);
});

test.afterAll(async () => {
  if (browser) await browser.close();
  if (server) {
    const exited = new Promise(resolve => server.once('exit', resolve));
    server.kill();
    await exited;
  }
});

/* ── 页面装配 ──────────────────────────────────────────────────────────── */

async function openMobile() {
  const context = await browser.newContext({
    viewport: MOBILE, hasTouch: true, deviceScaleFactor: 2, reducedMotion: 'reduce',
  });
  const page = await context.newPage();
  const pageErrors = [];
  page.on('pageerror', e => pageErrors.push(String(e)));
  await page.goto(`http://127.0.0.1:${port}${HARNESS_PATH}`);
  await page.waitForFunction(() => window.__ready === true);
  // 产品真机姿态类（手机层）：触屏唯一引用入口 = 行 footer 引用钮（长按/右键菜单
  // 在 mobile-layer 下不出 —— 长按退役批 2026-10-31）。这正是作者报障的那一面。
  await page.evaluate(() => document.body.classList.add('mobile-layer'));
  // 夹具几何修正（页面内样式，**不改仓库夹具文件**）：harness 的 #chat 固定 680px，
  // 而真实产品手机层是全宽聊天区。390 档下 680px 会把行 footer 徽章推到视口外，
  // 截图里读不出「这一行有没有引用钮」（断言读 DOM 不受影响，但证据要看得到）。
  await page.addStyleTag({ content: '#chat{width:100%!important;max-width:100%!important}' });
  await installProbes(page);
  return { context, page, pageErrors };
}

/** 探针（页面侧）：补页腿驱动器 + 读数。不碰夹具文件，全部经真实模块导入。 */
async function installProbes(page) {
  await page.evaluate(async () => {
    const WEB = '/src/main/resources/web/js';
    const P = await import(`${WEB}/persistence.js`);
    const { chatViews } = await import(`${WEB}/chatView.js`);
    const Q = await import(`${WEB}/msgQuote.js`);
    const I = await import(`${WEB}/input.js`);
    const C = await import(`${WEB}/chat.js`);
    window.__q = { P, Q, I, C, view: chatViews.primary, chat: chatViews.primary.dom.chat };

    const raf2 = () => new Promise(r => requestAnimationFrame(() => requestAnimationFrame(r)));

    /** 上滑补页腿（与 main.js historyPage 分页分支同形：同一函数、原子 prepend、
     *  阅读锚位采集/补偿、页标）。返回本页落 DOM 后的行身份清单。 */
    window.__mountPage = async (msgs, pageTag) => {
      const chat = window.__q.chat;
      let container = null;
      await window.__q.P.mountHistoryPageChunked(msgs, { scrollAnchor: chat }, {
        onBuilt: (c) => {
          container = c;
          c.classList.add('history-page');
          if (pageTag) c.dataset.pageTag = pageTag;
          // main.js 同形：prepend 前后各采/补一次阅读锚（overflowAnchor 关掉，
          // 补偿由 restoreHistoryAnchor 的差值公式给）。
          const anchor = window.__q.P.captureHistoryAnchor(chat);
          const previousOverflowAnchor = chat.style.overflowAnchor;
          chat.style.overflowAnchor = 'none';
          chat.prepend(c);
          window.__q.P.restoreHistoryAnchor(anchor);
          chat.style.overflowAnchor = previousOverflowAnchor;
          return true;
        },
        onDone: () => {},
      });
      await raf2();
      return Array.from(container.querySelectorAll(':scope > .row')).map(r => r.dataset.msgId);
    };

    /** 读数：每行的引用钮数量 + 身份。整体扫描 = 重复挂钮/漏挂的单一读面。 */
    window.__rowAudit = () => Array.from(document.querySelectorAll('#chat > .history-page > .row, #chat > .row'))
      .map(row => ({
        id: row.dataset.msgId || '',
        kind: row.className.replace(/\s+/g, ' ').trim(),
        text: (row.querySelector('.bubble') || {}).textContent || '',
        hasBadge: !!row.querySelector(':scope > .duration-badge'),
        quoteBtns: row.querySelectorAll(':scope > .duration-badge > .msg-quote-btn').length,
        quoteJump: (() => {
          const box = row.querySelector('.msg-quote-block[data-ref-message-id]');
          return box ? (box.dataset.quoteJump || '') : null;
        })(),
      }));

    window.__quoteState = () => {
      const view = window.__q.view;
      const atts = (view.pendingAttachments || []).filter(a => a && a.type === 'ref' && a.refType === 'chat-message');
      return atts.map(a => ({
        refType: a.refType,
        srcMessageId: (a.source && a.source.messageId) || '',
        srcSessionId: (a.source && a.source.sessionId) || '',
        srcRole: (a.source && a.source.senderRole) || '',
        excerpt: (a.content && a.content.excerpt) || '',
        atts: ((a.content && a.content.attachments) || []).map(x => x && x.name),
        ts: (a.meta && a.meta.ts) || 0,
      }));
    };

    window.__lastRefFrame = () => {
      const frames = (window.__sentFrames || []).filter(f => f && Array.isArray(f.refs) && f.refs.length);
      return frames.length ? frames[frames.length - 1] : null;
    };
  });
}

/** 合成历史页（隔离消息，不读线上历史）。 */
function syntheticPage(prefix, { users = 20, ais = 20 } = {}) {
  const msgs = [];
  for (let i = 0; i < users; i++) {
    msgs.push({ type: 'user', text: `${prefix}用户消息 ${i}`, timestamp: 1700000000000 + i * 1000 });
  }
  for (let i = 0; i < ais; i++) {
    msgs.push({ type: 'ai', text: `${prefix}助手回复 ${i}`, timestamp: 1700000100000 + i * 1000, durationMs: 1200 });
  }
  return msgs;
}

/* ═══════ P1 — 上滑补页的每一行都有且仅有一枚引用钮（作者报障主面）═══════ */

test('P1 上滑补页页内每一行都有且仅有一枚行引用钮（连续分页 40 行）', async () => {
  const { context, page, pageErrors } = await openMobile();
  const ids = await page.evaluate(m => window.__mountPage(m, 'p1'), syntheticPage('P1 '));
  expect(ids.length, '本页落 DOM 行数').toBe(40);
  const audit = await page.evaluate(() => window.__rowAudit());
  // 截图先于断言：改前红线也要有图（缺失面本身就是要看的证据）。
  await page.screenshot({ path: path.join(SHOT_DIR, `P1-paginated-rows-quote-buttons-${engineLabel}.png`), fullPage: false });
  const withBadge = audit.filter(r => r.hasBadge);
  expect(withBadge.length, '有 footer 徽章的行（按钮 ⊆ footer）').toBe(40);
  const missing = withBadge.filter(r => r.quoteBtns !== 1).map(r => `${r.id}:${r.quoteBtns}`);
  expect(missing, `缺钮/重钮的行（改前 = 每页末片 8 行之外全缺）`).toEqual([]);
  expect(audit.reduce((s, r) => s + r.quoteBtns, 0), '引用钮总数 = 行数').toBe(40);
  expect(pageErrors).toEqual([]);
  await context.close();
});

/* ═══════ P2 — 点击 → 引用条（手机层唯一入口的整链）═══════ */

test('P2 点分页行的引用钮 → 引用条落 composer + 引用态 = 该行自身身份', async () => {
  const { context, page, pageErrors } = await openMobile();
  const ids = await page.evaluate(m => window.__mountPage(m, 'p2'), syntheticPage('P2 '));
  const targetId = ids[0]; // 第一行 = 改前必定缺钮的那一行
  const rowSel = `#chat .row[data-msg-id="${targetId}"]`;
  const btn = page.locator(`${rowSel} > .duration-badge > .msg-quote-btn`);
  await expect(btn, '改前：末片之外的行无此钮').toHaveCount(1);
  // 真点（触屏尺寸、真坐标）：「无按钮」与「点了没反应」必须区分开。
  await btn.click();
  await page.waitForTimeout(120);
  const state = await page.evaluate(() => window.__quoteState());
  expect(state.length, '引用态 = 恰一条').toBe(1);
  expect(state[0].srcMessageId, '引用目标 = 被点行身份').toBe(targetId);
  expect(state[0].srcSessionId, '会话 = 本会话').toBe('quote-harness');
  expect(state[0].srcRole).toBe('user');
  expect(state[0].excerpt, '摘要取该行正文').toContain('P2 用户消息 0');
  const chip = await page.evaluate(() => window.__quoteStripState());
  expect(chip.hidden, '引用条可见').toBe(false);
  expect(chip.chipText).toContain('P2 用户消息 0');
  await page.screenshot({ path: path.join(SHOT_DIR, `P2-click-to-quote-strip-${engineLabel}.png`) });
  expect(pageErrors).toEqual([]);
  await context.close();
});

/* ═══════ P3 — 发出序列化 + 身份不是时间戳/DOM 序号 ═══════ */

test('P3 带引用发出：wire refs 带该行身份（逐行对账，不靠时间戳/序号）', async () => {
  const { context, page, pageErrors } = await openMobile();
  const ids = await page.evaluate(m => window.__mountPage(m, 'p3'), syntheticPage('P3 '));
  const audit = await page.evaluate(() => window.__rowAudit());
  // 同一时间戳的正控：分页页里的行时间戳逐行不同，但**身份**必须来自行 dataset，
  // 不是时间戳派生；相邻同文不同行也必须引到各自那一行。
  const targetId = ids[5];
  await page.locator(`#chat .row[data-msg-id="${targetId}"] > .duration-badge > .msg-quote-btn`).click();
  await page.fill('#input', 'P3 带引用的一条提问');
  await page.evaluate(async () => { await import('/src/main/resources/web/js/input.js').then(m => m.send()); });
  const frame = await page.evaluate(() => window.__lastRefFrame());
  expect(frame, '存在带 refs 的出站帧').toBeTruthy();
  expect(frame.sessionId, '帧会话').toBe('quote-harness');
  expect(frame.content, '正文').toContain('P3 带引用的一条提问');
  expect(Array.isArray(frame.refs) && frame.refs.length, 'refs 恰一条').toBe(1);
  const ref = frame.refs[0];
  expect(ref.refType).toBe('chat-message');
  expect(ref.source.messageId, 'wire 身份 = 被点行的 dataset 身份').toBe(targetId);
  expect(ref.source.sessionId).toBe('quote-harness');
  expect(ref.content.excerpt).toContain('P3 用户消息 5');
  expect(ref.content.fullText, '注入正文取原文').toContain('P3 用户消息 5');
  // 身份不是时间戳：meta.ts 在场但**不参与**寻址（messageId 不随 ts 变化）。
  expect(ref.source.messageId).not.toBe(String(ref.meta.ts));
  // 行身份与行内文本逐行一致（不串行、不越页）。
  const byId = Object.fromEntries(audit.map(r => [r.id, r]));
  expect(byId[targetId].text).toContain('P3 用户消息 5');
  expect(new Set(audit.map(r => r.id)).size, '页内身份唯一（不撞号）').toBe(audit.length);
  expect(pageErrors).toEqual([]);
  await context.close();
});

/* ═══════ P4 — 附件引用按既有语义（兄弟媒体行合入）═══════ */

test('P4 分页附件消息的引用按既有语义覆盖整条（文本行合入同 id 媒体行附件）', async () => {
  const { context, page, pageErrors } = await openMobile();
  const msgs = [
    {
      type: 'user',
      text: 'P4 带附件的消息',
      timestamp: 1700000000000,
      attachments: [{ type: 'file', name: 'p4-note.md', path: '/tmp/p4-note.md' }, { type: 'image', name: 'p4-shot.png', path: '/tmp/p4-shot.png' }],
    },
    { type: 'ai', text: 'P4 助手回复', timestamp: 1700000001000, durationMs: 900 },
  ];
  const ids = await page.evaluate(m => window.__mountPage(m, 'p4'), msgs);
  const targetId = ids[0];
  // 附件消息在 DOM 里是两行（文本行 + 同 id 媒体行，既有语义 buildUserAttachmentRows
  // 让媒体行继承同一 msgId）—— 引用入口按行给，这里点**文本行**那一枚。
  const textRow = `#chat .row.user:not(.user-media)[data-msg-id="${targetId}"]`;
  await page.locator(`${textRow} > .duration-badge > .msg-quote-btn`).click();
  await page.waitForTimeout(120);
  const state = await page.evaluate(() => window.__quoteState());
  expect(state.length).toBe(1);
  expect(state[0].srcMessageId).toBe(targetId);
  expect(state[0].atts, '既有语义：整条消息的附件随引用').toEqual(['p4-note.md', 'p4-shot.png']);
  // 同 id 媒体行自己也有入口（既有语义：媒体行 footer 信息条含引用钮），且引到同一身份
  const mediaBtns = await page.evaluate((id) => document.querySelectorAll(
    `#chat .row.user-media[data-msg-id="${id}"] > .duration-badge > .msg-quote-btn`).length, targetId);
  expect(mediaBtns, '媒体行入口未被本批改动').toBe(1);
  expect(pageErrors).toEqual([]);
  await context.close();
});

/* ═══════ P5 — 设置关闭过程事件：可见消息仍可引用，不泄漏隐藏内容 ═══════ */

test('P5 过程事件收起/关闭时，可见消息仍可引用且各自引自己（不泄漏隐藏行）', async () => {
  const { context, page, pageErrors } = await openMobile();
  // 产品姿态：过程行折叠（chat dataset nf-bg-fold-process=1）+ 过程行整体收起。
  await page.evaluate(() => {
    const chat = document.getElementById('chat');
    chat.dataset.nfBgFoldProcess = '1';
    document.documentElement.classList.add('nf-hide-main-non-report');
  });
  const msgs = [
    { type: 'user', text: 'P5 可见用户消息', timestamp: 1700000000000 },
    { type: 'ai', thinking: 'P5 过程思考正文', text: '', timestamp: 1700000001000 },
    { type: 'tool', label: 'Read', summary: 'P5 过程工具行', content: 'x', isError: false, timestamp: 1700000002000 },
    { type: 'ai', text: 'P5 可见助手回复', timestamp: 1700000003000, durationMs: 800 },
  ];
  const ids = await page.evaluate(m => window.__mountPage(m, 'p5'), msgs);
  const audit = await page.evaluate(() => window.__rowAudit());
  const rows = audit.filter(r => r.hasBadge);
  expect(rows.length, '可见消息行（用户 + 助手终轮）= 2').toBe(2);
  for (const r of rows) expect(r.quoteBtns, `可见行 ${r.id} 有且仅有一枚钮`).toBe(1);
  // 逐行点→引：引到的必须是自己那一行（隐藏的过程行不会被顶上来）。
  for (const r of rows) {
    await page.locator(`#chat .row[data-msg-id="${r.id}"] > .duration-badge > .msg-quote-btn`).click();
    await page.waitForTimeout(80);
    const st = await page.evaluate(() => window.__quoteState());
    const last = st[st.length - 1];
    expect(last.srcMessageId, `点 ${r.id} 引到该行`).toBe(r.id);
    expect(last.srcSessionId).toBe('quote-harness');
    // 不泄漏隐藏过程内容
    expect(last.excerpt).not.toContain('P5 过程思考正文');
    expect(last.excerpt).not.toContain('P5 过程工具行');
  }
  expect(pageErrors).toEqual([]);
  // 行数与「过程行是否仍渲染」解耦：过程事件过滤属并行批（#3344）的裁决面，
  // 本腿只判「凡可见消息行都能引用、且各引自己」，不锁定过滤后还剩几行。
  expect(ids.length, '本页至少落了可见消息行').toBeGreaterThanOrEqual(2);
  await context.close();
});

/* ═══════ P6 — 重复加载不重复挂钮 ═══════ */

test('P6 同一页重复加载：钮不重复挂（幂等），身份仍唯一', async () => {
  const { context, page, pageErrors } = await openMobile();
  const msgs = syntheticPage('P6 ', { users: 6, ais: 6 });
  const first = await page.evaluate(m => window.__mountPage(m, 'p6a'), msgs);
  const second = await page.evaluate(m => window.__mountPage(m, 'p6b'), msgs);
  const audit = await page.evaluate(() => window.__rowAudit());
  expect(audit.length, '两页行数').toBe(24);
  const bad = audit.filter(r => r.hasBadge && r.quoteBtns !== 1).map(r => `${r.id}:${r.quoteBtns}`);
  expect(bad, '任何一行都不是 0 或 ≥2 枚钮').toEqual([]);
  // 页间身份不撞号（mount token 换了 ⇒ 两页各自身份），页内逐行唯一
  expect(new Set([...first, ...second]).size).toBe(24);
  expect(pageErrors).toEqual([]);
  await context.close();
});

/* ═══════ P7 — 回放/跳转：分页页里的引用块可点性收敛 ═══════ */

test('P7 分页页内的引用块对已挂载目标 = ready（可点），对缺席目标 = 降级无死点击', async () => {
  const { context, page, pageErrors } = await openMobile();
  // 先落“较新”的一页（旧引用块的目标行在这里）
  const newerIds = await page.evaluate(m => window.__mountPage(m, 'p7-newer'), syntheticPage('P7R ', { users: 2, ais: 1 }));
  const targetId = newerIds[0];
  // 再补“更旧”的一页：其中一条用户消息带引用快照（回放腿 m.quote）
  const olderMsgs = [
    {
      type: 'user',
      text: 'P7 引用别人的一条',
      timestamp: 1699999000000,
      quote: {
        refType: 'chat-message',
        source: { kind: 'chat-message', sessionId: 'quote-harness', messageId: targetId, senderRole: 'user', senderName: '我' },
        content: { excerpt: 'P7R 用户消息 0' },
        meta: { ts: 1700000000000 },
      },
    },
    {
      type: 'user',
      text: 'P7 引用了已不存在的一条',
      timestamp: 1699999001000,
      quote: {
        refType: 'chat-message',
        source: { kind: 'chat-message', sessionId: 'quote-harness', messageId: 'h-gone-dead', senderRole: 'user', senderName: '我' },
        content: { excerpt: '早已不在的一条' },
        meta: { ts: 1 },
      },
    },
  ];
  await page.evaluate(m => window.__mountPage(m, 'p7-older'), olderMsgs);
  const audit = await page.evaluate(() => window.__rowAudit());
  const hit = audit.find(r => r.text.includes('P7 引用别人的一条'));
  const miss = audit.find(r => r.text.includes('P7 引用了已不存在的一条'));
  expect(hit && hit.quoteJump, '目标在场 ⇒ 引用块 data-quote-jump=ready（改前：null，整批被跳过）').toBe('ready');
  expect(miss && miss.quoteJump, '目标缺席 ⇒ 降级 none（无死点击）').toBe('none');
  const roleOf = await page.evaluate((id) => {
    const row = document.querySelector(`#chat .row[data-msg-id="${CSS.escape(id)}"]`);
    const box = row && row.querySelector('.msg-quote-block[data-ref-message-id]');
    return box ? (box.getAttribute('role') || '') : '';
  }, hit.id);
  expect(roleOf, 'ready 态才给按钮语义').toBe('button');
  expect(pageErrors).toEqual([]);
  await context.close();
});

/* ═══════ P8 — 初屏/实时不回归 + 滚动锚点保持 ═══════ */

test('P8 初屏同步腿与实时行照旧可引用；补页 prepend 不打乱阅读锚位', async () => {
  const { context, page, pageErrors } = await openMobile();
  // 初屏（同步重放腿）：整屏历史（锚点行**下方**必须还有 ≥1 屏内容，否则 scrollTop
  // 会被内容底部钳住 —— 那是夹具几何限制，不是产品行为）。
  const seedMsgs = [];
  for (let i = 0; i < 30; i++) seedMsgs.push({ type: 'user', text: `P8 初屏用户行 ${i}`, timestamp: 1700000000000 + i * 1000 });
  for (let i = 0; i < 30; i++) seedMsgs.push({ type: 'ai', text: `P8 初屏助手行 ${i}`, timestamp: 1700000100000 + i * 1000, durationMs: 700 });
  const seeded = await page.evaluate(m => window.__renderHistory(m), seedMsgs);
  const seedAudit = await page.evaluate(() => window.__rowAudit());
  expect(seedAudit.filter(r => r.hasBadge).every(r => r.quoteBtns === 1), '初屏同步腿全行有钮（改前也绿）').toBe(true);
  // 实时行
  await page.evaluate(() => window.__renderUserRow('P8 实时用户行'));
  await page.waitForTimeout(150);
  const liveOk = await page.evaluate(() => {
    const rows = [...document.querySelectorAll('#chat > .row.user')];
    const row = rows[rows.length - 1];
    return !!(row && row.querySelector(':scope > .duration-badge > .msg-quote-btn'));
  });
  expect(liveOk, '实时行有钮（改前也绿）').toBe(true);

  // 滚动锚点：把阅读位钉在初屏中段一行（**按几何不变量选行**：其下方仍有
  // ≥1 屏内容，否则 scrollTop 会被内容底部钳住 —— 那是夹具几何，不是产品行为），
  // 补页后该行相对视口位置不跳 —— 这是「保持滚动锚点」的可判定读面。
  const anchorBefore = await page.evaluate((vh) => {
    const chat = document.getElementById('chat');
    chat.scrollTop = 0;
    const rows = [...chat.querySelectorAll(':scope > .row')];
    const target = rows.find((r) => (chat.scrollHeight - (r.offsetTop + r.offsetHeight)) > vh);
    if (!target) return null;
    chat.scrollTop = Math.max(0, target.offsetTop - 120);
    return {
      id: target.dataset.msgId,
      top: Math.round(target.getBoundingClientRect().top),
      scrollTop: chat.scrollTop,
      roomBelow: Math.round(chat.scrollHeight - chat.clientHeight - chat.scrollTop),
    };
  }, MOBILE.height);
  expect(anchorBefore, '存在「下方 ≥1 屏」的锚点行').toBeTruthy();
  expect(anchorBefore.roomBelow, '锚点下方有足够内容（不自钳）').toBeGreaterThan(0);
  await page.evaluate(m => window.__mountPage(m, 'p8-older'), syntheticPage('P8O ', { users: 12, ais: 12 }));
  await page.waitForTimeout(400);
  const anchorAfter = await page.evaluate((id) => {
    const chat = document.getElementById('chat');
    const row = document.querySelector(`#chat .row[data-msg-id="${CSS.escape(id)}"]`);
    return { top: Math.round(row.getBoundingClientRect().top), scrollTop: chat.scrollTop };
  }, anchorBefore.id);
  expect(Math.abs(anchorAfter.top - anchorBefore.top), `阅读行视口位移（前 ${anchorBefore.top} → 后 ${anchorAfter.top}）`).toBeLessThan(4);
  expect(anchorAfter.scrollTop, 'prepend 后滚动位必须下移（内容长高）').toBeGreaterThan(anchorBefore.scrollTop);
  // 补页后旧行仍可引用（新增钮不影响既有行身份）
  const afterAudit = await page.evaluate(() => window.__rowAudit());
  expect(afterAudit.filter(r => r.hasBadge).every(r => r.quoteBtns === 1), '补页后全量行仍各一枚钮').toBe(true);
  expect(pageErrors).toEqual([]);
  await context.close();
});
