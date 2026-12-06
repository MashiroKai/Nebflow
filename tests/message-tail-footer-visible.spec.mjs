#!/usr/bin/env node
// message-tail-footer-visible.spec.mjs — 带图片消息「末端 footer 完全露出」闸
// （作者报障 2026-12-06 09:19：「带图片的消息在手机端底部不能完全显示，以 footer 完全
// 露出来为标准」；上一批 mobile-bottom-chrome-reserve 只覆盖纯文本腿）。
//
// 为什么另立一条：文本腿量的是一次性布局（reserve = 实测 chrome 足迹），图片腿的缺陷
// 不在 reserve 值，而在**reserve 发布之后内容还会长高**——媒体卡先按 CSS 兜底盒成形
// （`.pop-media-flat` 4/3 ⇒ 165px），字节到达后按真实比例重排（实测 900×1400 ⇒ 342.2px）。
// 这次长高不改 #chat 自身盒子（容器 ResizeObserver 收不到）、长在视口下方（不产生 scroll
// 事件 ⇒ 跟随 latch 不刷新），于是「滚到底」的读数停在被遮状态且不自愈。
//
// 判据（每条给数字读数，读数是交付物；公式里的量全部实测，无魔法像素）：
//   T1 footer 完整露出：footerBottom ≤ chromeTop − 0.5，chromeTop = 在场底部 chrome 层
//      （#input-area / #mobile-dock）上缘最小值（视口坐标）＝ composer 顶。
//   T2 footer 矩形整体在可视区内：footerTop ≥ 0 且 footerBottom ≤ innerHeight。
//   T3 真的在底部：tail = scrollH − scrollTop − clientH ≤ 1。
//   T4 空余 = 实测 chrome 足迹（不许多塞空）：|paddingBottom − (chatBottom − chromeTop) − 2|
//      ≤ 2（2 = 产品同档呼吸缝；容差 ±2 是判据给定的）。
//   时间两测：图片字节到达**前**一测、到达并收敛**后**一测；T1~T4 在「后」一测上必须全绿
//   （改前树必红 —— 这就是本次的红腿）。
//   G1 不强拉（作者令「用户已手动上滚时不强拉」）：先上滚 60px（> NEAR_BOTTOM_PX）再让
//      图片到达，断言 scrollTop 一动不动（|Δ| ≤ 2）。
//
// 用法：node tests/message-tail-footer-visible.spec.mjs [--web-root <web 树>] [--shots-dir <dir>]
//     [--delay <ms>] [--only mobile|desktop|guard]
//   改前树读数：--web-root <改前 checkout>/src/main/resources/web（红/绿两态同一条闸）。
// Exit：0 = 全绿；1 = 有违例；2 = 环境缺失（浏览器/playwright）。

import { mkdirSync, writeFileSync } from 'node:fs';
import { join, normalize } from 'node:path';
import zlib from 'node:zlib';
import { ROOT, loadPlaywright, launchBrowser, createSession, settle, setWebRoot } from '../scripts/lib/visual-harness.mjs';

const argv = process.argv.slice(2);
const arg = (name, dflt) => { const i = argv.indexOf(`--${name}`); return i >= 0 ? argv[i + 1] : dflt; };
const WEB = normalize(arg('web-root', process.env.NEB_MESSAGE_TAIL_WEB_ROOT || join(ROOT, 'src/main/resources/web')));
setWebRoot(WEB);
const SHOTS = arg('shots-dir', join(ROOT, 'tmp', 'message-tail-footer-visible'));
mkdirSync(SHOTS, { recursive: true });
const DELAY = Number(arg('delay', 2600));   // 图片字节延迟：必须跨过 boot 的 1200ms settle 窗口，
                                            // 否则「长高后贴底」被那条窗口顺带盖住（改前树实测假绿）
const ONLY = arg('only', '');
const SETTLE_AFTER_LOAD = 700;

const CLOCK = 1793940000000;
const GAP = 0.5;                    // T1 的判据：footer 底必须严格在 composer 顶之上
const TOL = 2;                      // T4 容差（判据给定 ±2px）
const VIEW_M = { width: 390, height: 844 };
const VIEW_D = { width: 1440, height: 900 };
const SID = 'tail-footer';
const LONG = '这是一段较长的测试消息，用来把消息流撑出滚动并量末条 footer 的几何位置。'.repeat(3);

// ── 测试图（900×1400 竖图：真实比例与 CSS 兜底 4/3 差异最大 ⇒ 长高幅度最大）──
const CRC_TABLE = (() => { const t = new Int32Array(256); for (let n = 0; n < 256; n++) { let c = n; for (let k = 0; k < 8; k++) c = c & 1 ? 0xedb88320 ^ (c >>> 1) : c >>> 1; t[n] = c; } return t; })();
const crc32 = (buf) => { let c = -1; for (let i = 0; i < buf.length; i++) c = CRC_TABLE[(c ^ buf[i]) & 0xff] ^ (c >>> 8); return (c ^ -1) >>> 0; };
const pngChunk = (type, data) => { const len = Buffer.alloc(4); len.writeUInt32BE(data.length, 0); const body = Buffer.concat([Buffer.from(type, 'ascii'), data]); const crc = Buffer.alloc(4); crc.writeUInt32BE(crc32(body), 0); return Buffer.concat([len, body, crc]); };
function makePng(w, h, [r, g, b]) {
  const ihdr = Buffer.alloc(13); ihdr.writeUInt32BE(w, 0); ihdr.writeUInt32BE(h, 4); ihdr[8] = 8; ihdr[9] = 2;
  const row = Buffer.alloc(1 + w * 3); for (let x = 0; x < w; x++) { row[1 + x * 3] = r; row[2 + x * 3] = g; row[3 + x * 3] = b; }
  const raw = Buffer.concat(Array.from({ length: h }, () => row));
  return Buffer.concat([Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]), pngChunk('IHDR', ihdr), pngChunk('IDAT', zlib.deflateSync(raw, { level: 9 })), pngChunk('IEND', Buffer.alloc(0))]);
}
const IMG = makePng(900, 1400, [58, 132, 176]);

const history = (media) => [
  ...Array.from({ length: 12 }, (_, i) => ({
    type: i % 2 ? 'ai' : 'user',
    text: `第 ${i + 1} 条：${LONG}`,
    timestamp: CLOCK - 3600000 + i * 60000,
  })),
  {
    type: 'user',
    text: '',
    // 历史重放腿（persistence.buildUserAttachmentRows）：附件无 data: 预览 ⇒ 走
    // attachmentImageUrl → GET /uploads/<sid>/<file> ⇒ 字节到达时刻可被本闸按 --delay 控住。
    attachments: Array.from({ length: media }, (_, i) => ({ type: 'image', name: `shot-${i + 1}.png`, path: `/srv/uploads/${SID}/shot-${i + 1}.png` })),
    timestamp: CLOCK - 10000,
  },
];

// ── 页面内读数（footer = 媒体行里**可见**的那条时间档页脚：单图 = 卡页脚；
//    叠卡 = 组页脚 data-nf-stack-footer="group"，展开态才是每卡页脚）────────────
const MEASURE = () => {
  const f = (n) => +n.toFixed(1);
  const R = (el) => (el ? el.getBoundingClientRect() : null);
  const chat = document.getElementById('chat');
  if (!chat) return { noChat: true, violations: [{ rule: 'R0', what: 'no #chat' }] };
  const layers = ['#input-area', '#mobile-dock']
    .map((sel) => ({ sel, el: document.querySelector(sel) }))
    .filter((l) => l.el && l.el.getBoundingClientRect().height > 0)
    .map((l) => ({ sel: l.sel, top: f(R(l.el).top), h: f(R(l.el).height) }));
  const chromeTop = layers.length ? Math.min(...layers.map((l) => l.top)) : null;
  const mediaRow = [...chat.querySelectorAll('.row.user-media')].filter((e) => e.getClientRects().length).at(-1) || null;
  const footers = mediaRow
    ? [...mediaRow.querySelectorAll('.duration-badge')].filter((e) => e.getClientRects().length && e.getBoundingClientRect().height > 0)
    : [];
  const footer = footers.at(-1) || null;
  const img = mediaRow ? mediaRow.querySelector('img') : null;
  const pb = parseFloat(getComputedStyle(chat).paddingBottom) || 0;
  const out = {
    layers,
    chromeTop,
    chatBottom: f(R(chat).bottom),
    clientH: chat.clientHeight,
    scrollH: chat.scrollHeight,
    scrollTop: f(chat.scrollTop),
    tail: f(chat.scrollHeight - chat.scrollTop - chat.clientHeight),
    paddingBottom: f(pb),
    mediaRow: mediaRow ? { top: f(R(mediaRow).top), bottom: f(R(mediaRow).bottom), h: f(R(mediaRow).height) } : null,
    footerStack: footer ? (footer.dataset.nfStackFooter || 'card') : null,
    footer: footer ? { top: f(R(footer).top), bottom: f(R(footer).bottom), h: f(R(footer).height) } : null,
    img: img ? { complete: img.complete, nw: img.naturalWidth, nh: img.naturalHeight } : null,
    viewportH: innerHeight,
    violations: [],
  };
  out.hiddenPx = footer && chromeTop != null ? f(Math.max(0, R(footer).bottom - chromeTop)) : null;
  out.blankPx = footer ? f(Math.max(0, innerHeight - R(footer).bottom)) : null;
  out.footprint = chromeTop != null ? f(R(chat).bottom - chromeTop) : null;
  if (!mediaRow) out.violations.push({ rule: 'R0', what: 'no media row (vacuous)' });
  else if (!footer) out.violations.push({ rule: 'R0', what: 'no visible footer in the media row' });
  return out;
};

/** T1~T4：footer 完全露出 + 真在底部 + 空余 = 实测足迹。 */
const judge = (m) => {
  const v = [];
  if (m.footer && m.chromeTop != null) {
    if (m.footer.bottom > m.chromeTop - GAP) v.push({ rule: 'T1', what: 'footer under composer top', footerBottom: m.footer.bottom, chromeTop: m.chromeTop, hiddenPx: m.hiddenPx });
    if (m.footer.top < 0) v.push({ rule: 'T2', what: 'footer above viewport', footerTop: m.footer.top });
    if (m.footer.bottom > m.viewportH) v.push({ rule: 'T2', what: 'footer below viewport', footerBottom: m.footer.bottom, viewportH: m.viewportH });
  }
  if (Math.abs(m.tail) > 1) v.push({ rule: 'T3', what: 'not pinned to the bottom', tail: m.tail });
  if (m.footprint != null && Math.abs(m.paddingBottom - m.footprint - 2) > TOL) v.push({ rule: 'T4', what: 'reserve != measured chrome footprint (+2 breathing)', paddingBottom: m.paddingBottom, footprint: m.footprint });
  return [...(m.violations || []), ...v];
};

async function openCase(browser, { dark, view, media, isMobile }) {
  const s = await createSession(browser, { width: view.width, height: view.height, colorScheme: dark ? 'dark' : 'light', clock: CLOCK, hasTouch: !!isMobile, isMobile: !!isMobile });
  await s.page.addInitScript(`window.__tailMeasure = ${MEASURE.toString()};`);
  // /uploads/<sid>/<file>：按 DELAY 延迟应答（字节到达时刻 = 判据里的「加载后」时刻）。
  await s.page.route('**/uploads/**', async (route) => {
    await new Promise((r) => setTimeout(r, DELAY));
    await route.fulfill({ status: 200, contentType: 'image/png', body: IMG });
  });
  await s.boot({ config: { llm: { providers: {} }, features: {} }, sessionId: SID, messages: history(media) });
  await settle(s.page, 400);
  return s;
}

/** 等图片字节到达并收敛（轮询 naturalWidth；不抛异常——读不到就带读数回来，便于定位）。 */
async function waitLoaded(s) {
  const deadline = Date.now() + DELAY + 5000;
  let last = null;
  while (Date.now() < deadline) {
    last = await s.page.evaluate(() => {
      const img = [...document.querySelectorAll('.row.user-media img')].at(-1) || null;
      return { has: !!img, complete: img ? img.complete : null, nw: img ? img.naturalWidth : null, src: img ? String(img.currentSrc || img.src).slice(0, 80) : null, loading: img ? img.loading : null };
    });
    if (last.has && last.complete && last.nw > 0) break;
    await s.page.waitForTimeout(150);
  }
  await s.page.waitForTimeout(SETTLE_AFTER_LOAD);
  return last;
}

async function imageCase(browser, { tag, dark, view, media, isMobile, scrollUpBefore = 0 }) {
  const s = await openCase(browser, { dark, view, media, isMobile });
  const pre = await s.page.evaluate(() => window.__tailMeasure());
  if (scrollUpBefore) {
    // 「用户已手动上滚」必须是**真手势**且发生在 boot 的 settle 窗口之后：那条窗口只被
    // 用户意图（wheel/touch/keydown）拆除，程序写 scrollTop 拆不掉它 —— 窗口还在时它会
    // 把视口按回底部，测到的是窗口而不是本次判据。
    await s.page.waitForTimeout(1800);
    const box = await s.page.evaluate(() => {
      const r = document.getElementById('chat').getBoundingClientRect();
      return { x: Math.round(r.left + r.width / 2), y: Math.round(r.top + r.height / 2) };
    });
    await s.page.mouse.move(box.x, box.y);
    await s.page.mouse.wheel(0, -scrollUpBefore);
    await s.page.waitForTimeout(400);
  }
  const mid = scrollUpBefore ? await s.page.evaluate(() => window.__tailMeasure()) : pre;
  const loadState = await waitLoaded(s);
  const post = await s.page.evaluate(() => window.__tailMeasure());
  if (!loadState || !loadState.nw) (post.violations || (post.violations = [])).push({ rule: 'L0', what: 'image bytes never arrived (vacuous)', loadState });
  const shot = join(SHOTS, `${tag}-after.png`);
  await s.page.screenshot({ path: shot, animations: 'disabled' });
  const res = {
    tag, web: WEB, view: `${view.width}x${view.height}`, dark, media, isMobile,
    imgDelayMs: DELAY, preLoad: pre, afterScrollUp: scrollUpBefore ? mid : null, afterLoad: post,
    loadState,
    preLoadRootCause: {
      // 时间序列的判定面：长高前「图片未到」与长高后「盒子/末条变高」两读数，证明是
      // **内容长高未触发复算**，而不是 reserve 陈旧（reserve 两次都 = 实测足迹）。
      imgPending: pre.img ? !pre.img.complete : null,
      boxBefore: pre.mediaRow ? pre.mediaRow.h : null,
      boxAfter: post.mediaRow ? post.mediaRow.h : null,
      scrollTopBefore: mid.scrollTop,
      scrollTopAfter: post.scrollTop,
      reserveBefore: pre.paddingBottom,
      reserveAfter: post.paddingBottom,
      footprintBefore: pre.footprint,
      footprintAfter: post.footprint,
    },
    shot,
  };
  await s.close();
  return res;
}

// ── 跑全表 ─────────────────────────────────────────────────────────────────
const report = [];
let failed = 0;
const line = (tag, res, violations, extra = '') => {
  const ok = violations.length === 0;
  if (!ok) failed++;
  const cell = {
    tag,
    ok,
    hiddenPx: res.afterLoad ? res.afterLoad.hiddenPx : null,
    blankPx: res.afterLoad ? res.afterLoad.blankPx : null,
    footerBottom: res.afterLoad && res.afterLoad.footer ? res.afterLoad.footer.bottom : null,
    chromeTop: res.afterLoad ? res.afterLoad.chromeTop : null,
    tail: res.afterLoad ? res.afterLoad.tail : null,
    paddingBottom: res.afterLoad ? res.afterLoad.paddingBottom : null,
    footprint: res.afterLoad ? res.afterLoad.footprint : null,
    boxBefore: res.preLoadRootCause ? res.preLoadRootCause.boxBefore : null,
    boxAfter: res.preLoadRootCause ? res.preLoadRootCause.boxAfter : null,
    scrollTopBefore: res.preLoadRootCause ? res.preLoadRootCause.scrollTopBefore : null,
    scrollTopAfter: res.preLoadRootCause ? res.preLoadRootCause.scrollTopAfter : null,
    preLoadOk: res.preLoad ? judge(res.preLoad).length === 0 : null,
    violations,
    extra,
  };
  report.push(cell);
  console.log(`${ok ? 'PASS' : 'FAIL'} ${tag} ` + JSON.stringify(cell));
  return ok;
};

const main = async () => {
  const pwRes = loadPlaywright();
  const pw = pwRes.mod.playwright || pwRes.mod;
  const { browser, label } = await launchBrowser(pw);
  console.log(`[message-tail-footer-visible] browser=${label} web=${WEB} delay=${DELAY}ms`);

  const wantMobile = !ONLY || ONLY === 'mobile';
  const wantDesktop = !ONLY || ONLY === 'desktop';
  const wantGuard = !ONLY || ONLY === 'guard';

  if (wantMobile) {
    // 手机 390×844 · 深浅两档 × 单图/多图（叠卡）——作者的验收面。
    for (const dark of [true, false]) {
      for (const media of [1, 2]) {
        const tag = `M-${media === 1 ? 'single' : 'multi'}-${dark ? 'dark' : 'light'}`;
        const res = await imageCase(browser, { tag, dark, view: VIEW_M, media, isMobile: true });
        line(tag, res, judge(res.afterLoad), `preLoadHidden=${res.preLoad.hiddenPx} preLoadBlank=${res.preLoad.blankPx}`);
      }
    }
  }
  if (wantDesktop) {
    const res = await imageCase(browser, { tag: 'D-desktop-dark', dark: true, view: VIEW_D, media: 1, isMobile: false });
    line('D-desktop-dark', res, judge(res.afterLoad), `preLoadHidden=${res.preLoad.hiddenPx} preLoadBlank=${res.preLoad.blankPx}`);
  }
  if (wantGuard) {
    // G1：用户已手动上滚（60px > NEAR_BOTTOM_PX）⇒ 图片到达后视口一动不动。
    const res = await imageCase(browser, { tag: 'G-no-yank-dark', dark: true, view: VIEW_M, media: 1, isMobile: true, scrollUpBefore: 60 });
    const drift = Math.abs(res.preLoadRootCause.scrollTopAfter - res.preLoadRootCause.scrollTopBefore);
    const leftBottom = res.afterScrollUp ? res.afterScrollUp.tail : null;
    const v = drift > TOL ? [{ rule: 'G1', what: 'image growth yanked a scrolled-up reader', drift, before: res.preLoadRootCause.scrollTopBefore, after: res.preLoadRootCause.scrollTopAfter }] : [];
    // G0 反空转：上滚必须真的把视口从底拉开（tail > 10px），否则 G1 是空断言。
    if (!(leftBottom > 10)) v.push({ rule: 'G0', what: 'the scroll-up gesture did not leave the bottom (vacuous G1)', tailAfterScrollUp: leftBottom });
    line('G-no-yank-dark', res, v, `drift=${drift}`);
  }

  await browser.close();
  const summary = join(SHOTS, 'readings.json');
  writeFileSync(summary, JSON.stringify({ web: WEB, delay: DELAY, browser: label, cells: report }, null, 1));
  const pass = report.filter((c) => c.ok).length;
  console.log(`readings: ${summary}`);
  console.log(`${pass} PASS / ${report.length - pass} FAIL`);
  if (failed) { console.error(`message-tail-footer-visible: ${failed} failure(s)`); process.exit(1); }
  console.log('message-tail-footer-visible: green');
};

main().catch((e) => {
  console.error(`message-tail-footer-visible: ${e && e.message ? e.message.split('\n')[0] : e}`);
  process.exit(e && /playwright|browser|Executable|timeout/i.test(String(e.message)) ? 2 : 1);
});
