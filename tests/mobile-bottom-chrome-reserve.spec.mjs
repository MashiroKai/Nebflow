#!/usr/bin/env node
// mobile-bottom-chrome-reserve.spec.mjs — 底部 chrome 足迹闸（末条被输入条/底导航遮挡批，
// 作者报障 2026-12-05 17:18 手机截图：自己发的消息下沿整段压在输入条里，看不到自己的下圆角）。
//
// 为什么另立一条（既有 `mobile-composer-occlusion.spec.mjs` 只覆盖「输入条单件 + 浅色 +
// 一种形状」）：
//   · 作者的几何是**两层**悬浮 chrome 叠加（输入条 + 五栏底 dock），闸必须按层清册断
//     言「滚到底时末条在**两层里最靠上的那一层的上缘**之上」，而不是只对输入条一件断言；
//   · 修前只有主会话一条腿；社交对话页的输入条层是 CSS 魔法常量（62px），输入条长高
//     （附件预览）即失效 —— 这条腿在改前树上是红的（见下方 S2 读数）；
//   · 深浅两档 × 手机/桌面 × dock 在场/缺席 是作者的验收面，必须逐格有读数。
//
// 断言（每格给出数字读数，读数是交付物）：
//   R1 末条气泡 bottom ≤ chromeTop − GAP，chromeTop = 各层上缘最小值（视口坐标）。
//   R2 #chat 的停留净空（= 层并集 reserve）≥ chromeTop 距 #chat 底边的距离
//      —— 覆盖全部在场层，不允许只算一层。
//   R3 末条可完整滚入视口：#chat（或 .fm-flow）滚动到底后 tail 间隙为 0。
//   S1/S2 社交对话页：`.fm-flow` 的末端净空 ≥ 输入条真实高 + dock 让位 + GAP，
//      且与输入条高度**无关**（输入条长高净空跟着长高）—— 输入条长高腿改前必红。
// 负对照（闸不自证空转）：
//   N1 冻结底让位写入（reserve 停在旧值）⇒ 主会话腿必红。
//   N2 冻结输入条足迹发布（回到 CSS 常量 62）⇒ 社交对话页输入条长高腿必红。
//
// 用法：node tests/mobile-bottom-chrome-reserve.spec.mjs [--shots-dir <dir>]
// Exit：0 = 全部绿且两条负对照红；1 = 有违例；2 = 环境缺失（浏览器/playwright）。

import { mkdirSync } from 'node:fs';
import { dirname, extname, join, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';
import { readFileSync } from 'node:fs';
import {
  ROOT, loadPlaywright, launchBrowser, createSession, settle, setWebRoot,
} from '../scripts/lib/visual-harness.mjs';

const HERE = dirname(fileURLToPath(import.meta.url));
// 被验对象可切换（与 mobile-scroll-end.spec.mjs 的 NEB_MOBILE_WEB_ROOT 同一手法）：
// 指向改前树即可复现「先红」读数（红/绿两态同一条闸，不改判据）。
const WEB = process.env.NEB_BOTTOM_CHROME_WEB_ROOT
  ? normalize(process.env.NEB_BOTTOM_CHROME_WEB_ROOT)
  : join(ROOT, 'src/main/resources/web');
setWebRoot(WEB);

const argv = process.argv.slice(2);
const shotsIdx = argv.indexOf('--shots-dir');
const SHOTS = shotsIdx >= 0 ? argv[shotsIdx + 1] : join(ROOT, 'tmp', 'mobile-bottom-chrome-reserve');
mkdirSync(SHOTS, { recursive: true });

const CLOCK = 1793940000000;
const GAP = 2;                     // 末条与 chrome 上缘的最小呼吸缝（与产品 +2px 同档）
const VIEW_M = { width: 390, height: 844 };
const VIEW_D = { width: 1440, height: 900 };
const LONG = '这是一段较长的测试消息，用来把消息流撑出滚动并量末条的几何位置。'.repeat(3);
const HISTORY = Array.from({ length: 14 }, (_, i) => ({
  type: i % 2 ? 'ai' : 'user',
  text: `第 ${i + 1} 条：${LONG}`,
  timestamp: CLOCK - 3600000 + i * 60000,
}));

// ── 主会话几何读数（自足：层清册 + 末条 + 滚动尾隙）──────────────────────────
const CHAT_MEASURE = (gap) => {
  const f = (n) => +n.toFixed(1);
  const R = (el) => (el ? el.getBoundingClientRect() : null);
  const chat = document.getElementById('chat');
  const rows = [...chat.querySelectorAll('.row')].filter((e) => e.getClientRects().length);
  chat.style.scrollBehavior = 'auto';
  chat.scrollTop = chat.scrollHeight;
  const last = rows.at(-1);
  const bubble = last ? (last.querySelector('.bubble') || last) : null;
  const layers = ['#input-area', '#mobile-dock']
    .map((sel) => ({ sel, el: document.querySelector(sel) }))
    .filter((l) => l.el && l.el.getBoundingClientRect().height > 0)
    .map((l) => ({ sel: l.sel, top: f(R(l.el).top), h: f(R(l.el).height) }));
  const chromeTop = layers.length ? Math.min(...layers.map((l) => l.top)) : null;
  const out = {
    layers,
    chromeTop,
    chat: { bottom: f(R(chat).bottom), clientH: chat.clientHeight, scrollH: chat.scrollHeight, scrollTop: f(chat.scrollTop) },
    tail: f(chat.scrollHeight - chat.scrollTop - chat.clientHeight),
    reserve: f(parseFloat(chat.style.paddingBottom) || 0),
    violations: [],
  };
  if (!bubble) { out.violations.push({ rule: 'R0', what: 'no bubble row (vacuous)' }); return out; }
  out.bubbleBottom = f(R(bubble).bottom);
  out.clearance = f(chromeTop - R(bubble).bottom);
  if (R(bubble).bottom > chromeTop - gap) out.violations.push({ rule: 'R1', what: 'tail bubble under bottom chrome', clearance: out.clearance });
  if (out.reserve + 0.5 < R(chat).bottom - chromeTop) out.violations.push({ rule: 'R2', what: 'reserve < chrome stack footprint', reserve: out.reserve, need: f(R(chat).bottom - chromeTop) });
  if (Math.abs(out.tail) > 1) out.violations.push({ rule: 'R3', what: 'not pinned to the bottom', tail: out.tail });
  return out;
};

async function chatCase(browser, { tag, dark, view, attachments = 0, draftLines = 0, freezeReserve = false, tallDockNoSeat = false, isMobile }) {
  const s = await createSession(browser, { width: view.width, height: view.height, colorScheme: dark ? 'dark' : 'light', clock: CLOCK, hasTouch: !!isMobile, isMobile: !!isMobile });
  await s.boot({ config: { llm: { providers: {} }, features: {} }, sessionId: 'bottom-chrome', messages: HISTORY });
  await settle(s.page, 500);
  if (tallDockNoSeat) {
    // 「两层各占一条带」的形状：dock 高远高于令牌档（导航层按**实测**发布
    // --mobile-dock-measured，dock 高本来就不是常量）+ 输入卡不再替 dock 装座位
    // ⇒ dock 上缘跑到输入卡上缘之上、且整段都在冻结的 reserve 之外。只量输入卡
    // 一层的实现（改前树）在此腿红：reserve 停在旧值，末条被 dock 压住。
    await s.page.evaluate(() => {
      document.getElementById('input-area').style.setProperty('padding-bottom', '0px', 'important');
      document.getElementById('mobile-dock').style.height = '200px';
    });
    await settle(s.page, 500);
  }
  for (let i = 0; i < attachments; i++) {
    await s.page.evaluate(async (b64) => {
      const node = document.getElementById('input');
      node.focus();
      const dt = new DataTransfer();
      dt.items.add(new File([Uint8Array.from(atob(b64), (c) => c.charCodeAt(0))], `p${Date.now()}-${Math.random()}.png`, { type: 'image/png' }));
      node.dispatchEvent(new ClipboardEvent('paste', { clipboardData: dt, bubbles: true, cancelable: true }));
      await new Promise((r) => setTimeout(r, 450));
    }, PNG_1x1.toString('base64'));
  }
  if (attachments) await settle(s.page, 500);
  if (draftLines) {
    await s.page.evaluate((n) => {
      const t = document.getElementById('input');
      t.value = Array(n).fill('草稿行一段文字').join('\n');
      t.dispatchEvent(new Event('input', { bubbles: true }));
    }, draftLines);
    await settle(s.page, 450);
  }
  if (freezeReserve) {
    // 负对照：把底让位冻结在一个**陈旧小值**（36px = #chat 的 CSS 基线下垫，也是
    // 「JS 未达/未重算」时的真实兜底）⇒ 末条必被压住（闸据此证明非空转）。
    await s.page.evaluate(() => {
      const chat = document.getElementById('chat');
      const orig = chat.style.setProperty.bind(chat.style);
      chat.style.setProperty = (p, v, pri) => (p === 'padding-bottom' ? undefined : orig(p, v, pri));
      orig('padding-bottom', '36px', 'important');
    });
    await settle(s.page, 300);
  }
  const res = await s.page.evaluate(CHAT_MEASURE, GAP);
  res.tag = tag;
  await s.page.screenshot({ path: join(SHOTS, `${tag}.png`), animations: 'disabled', scale: 'css' });
  await s.close();
  return res;
}

// ── 社交对话页（页壳末端净空）几何读数 ──────────────────────────────────────
const PNG_1x1 = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8DwHwAFAAH/q842iQAAAABJRU5ErkJggg==', 'base64');
const SID = 'bottom-chrome-root';
const MIME = { '.html': 'text/html', '.js': 'text/javascript', '.mjs': 'text/javascript', '.css': 'text/css', '.svg': 'image/svg+xml', '.png': 'image/png', '.ico': 'image/x-icon', '.json': 'application/json', '.woff2': 'font/woff2', '.woff': 'font/woff', '.ttf': 'font/ttf' };

const FM_MEASURE = (gap) => {
  const f = (n) => +n.toFixed(1);
  const R = (el) => (el ? el.getBoundingClientRect() : null);
  const pageEl = document.querySelector('.mobile-page[data-page="conversation"]');
  const flow = pageEl.querySelector('.fm-flow');
  const bar = pageEl.querySelector('.fm-input-bar');
  const dock = document.getElementById('mobile-dock');
  flow.style.scrollBehavior = 'auto';
  flow.scrollTop = flow.scrollHeight;
  const msgs = [...flow.querySelectorAll('.fm-msg')];
  const last = msgs.at(-1);
  const bub = last ? (last.querySelector('.fm-msg-bubble') || last) : null;
  const cs = getComputedStyle(flow);
  const barR = R(bar);
  const dockR = R(dock);
  const chromeTop = Math.min(barR.top, dockR ? dockR.top : Infinity);
  const out = {
    flow: { clientH: flow.clientHeight, scrollH: flow.scrollHeight, tail: f(flow.scrollHeight - flow.scrollTop - flow.clientHeight) },
    flowReserve: f(parseFloat(cs.paddingBottom) || 0),
    composerVar: getComputedStyle(document.body).getPropertyValue('--mobile-composer-measured').trim(),
    barH: f(barR.height),
    dockTop: f(dockR.top),
    violations: [],
  };
  // 净空必须覆盖「两层里最靠上的那一层」到页底的整段（= 输入条与 dock 的并集），
  // 且随输入条高度变化 —— 不是常量。
  const need = flow.getBoundingClientRect().bottom - chromeTop + gap;
  out.need = f(need);
  if (out.flowReserve + 0.5 < need) out.violations.push({ rule: 'S1', what: 'page shell reserve < composer footprint', reserve: out.flowReserve, need: out.need });
  if (!bub) { out.violations.push({ rule: 'S0', what: 'no message (vacuous)' }); return out; }
  out.bubbleBottom = f(R(bub).bottom);
  out.clearance = f(chromeTop - R(bub).bottom);
  if (R(bub).bottom > chromeTop - gap) out.violations.push({ rule: 'S2', what: 'tail message under composer/dock', clearance: out.clearance });
  out.msgs = msgs.length;
  return out;
};

async function fmCase(browser, { tag, dark = true, attachments = 0, freezeFootprint = false }) {
  const p = await problemPage(browser, dark);
  await p.goto('http://localhost:1/');
  await p.waitForTimeout(1100);
  await p.locator('#mobile-dock .dock-key[data-dock="messages"]').click();
  await p.waitForFunction(() => !!document.querySelector('.mobile-page[data-page="messages"].live'));
  await p.locator('.mobile-page[data-page="messages"] .mobile-page-body #fm-conversations .fm-conv-row').first().click();
  await p.waitForFunction(() => !!document.querySelector('.mobile-page[data-page="conversation"].live'));
  await p.waitForTimeout(800);
  if (freezeFootprint) {
    // 负对照：把输入条足迹发布退回 CSS 常量（撤掉实测属性 ⇒ 落到 --mobile-composer-reserve 62px）。
    await p.evaluate(() => {
      document.body.style.removeProperty('--mobile-composer-measured');
      const mo = new MutationObserver(() => document.body.style.removeProperty('--mobile-composer-measured'));
      mo.observe(document.body, { attributes: true, attributeFilter: ['style'] });
      window.__freezeFootprint = mo;
    });
  }
  for (let i = 0; i < attachments; i++) {
    await p.evaluate(async (b64) => {
      const node = document.querySelector('.mobile-page[data-page="conversation"] .fm-input');
      node.focus();
      const dt = new DataTransfer();
      dt.items.add(new File([Uint8Array.from(atob(b64), (c) => c.charCodeAt(0))], `p${Date.now()}-${Math.random()}.png`, { type: 'image/png' }));
      node.dispatchEvent(new ClipboardEvent('paste', { clipboardData: dt, bubbles: true, cancelable: true }));
      await new Promise((r) => setTimeout(r, 700));
    }, PNG_1x1.toString('base64'));
    await p.waitForTimeout(500);
  }
  await p.waitForTimeout(400);
  const res = await p.evaluate(FM_MEASURE, GAP);
  res.tag = tag;
  await p.screenshot({ path: join(SHOTS, `${tag}.png`), animations: 'disabled' });
  await p.close();
  return res;
}

async function problemPage(browser, dark) {
  const SEED = 12;
  const page = await browser.newPage({ viewport: VIEW_M, hasTouch: true, isMobile: true, deviceScaleFactor: 1, colorScheme: dark ? 'dark' : 'light', locale: 'zh-CN', timezoneId: 'Asia/Shanghai', reducedMotion: 'reduce' });
  await page.addInitScript(({ n }) => {
    localStorage.setItem('nebflow_token', 'e2e-token');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    Object.defineProperty(navigator.serviceWorker, 'register', { value: () => Promise.resolve(), configurable: true });
    localStorage.setItem('fm_api_mock', '1');
    localStorage.setItem('fm_api_mock_seed', JSON.stringify({
      self: { userId: 'me', neblinkId: 'me@example.com', name: 'Me', avatarUrl: '' },
      users: [],
      friends: [{ userId: 'u-p', neblinkId: 'pagfriend', name: '分页君', avatarUrl: '', since: Date.now() - 86400e3 }],
      incoming: [], outgoing: [],
      conversations: [{ conversationId: 'c-p', friend: { userId: 'u-p', neblinkId: 'pagfriend', name: '分页君', avatarUrl: '' }, lastMessage: { id: 220, senderId: 'u-p', kind: 'text', body: '历史消息 #220', createdAt: Date.now() - 60e3 }, unreadCount: 0, pendingAskCount: 0 }],
      messages: { 'c-p': Array.from({ length: n }, (_, i) => ({ id: 200 + i, senderId: i % 2 ? 'me' : 'u-p', kind: 'text', body: `结论与范围 #${200 + i} — 历史输入有三项已修复错误，但剂量口径仍需复核；这是一条足够长的正文用于观察被浮层裁切的边界。`, createdAt: Date.now() - (600 - i * 10) * 1e3 })) },
    }));
  }, { n: SEED });
  await page.route('**/*', (route) => {
    const url = new URL(route.request().url());
    let p = decodeURIComponent(url.pathname);
    if (p === '/') p = '/index.html';
    if (p.startsWith('/api/')) {
      if (p === '/api/sessions') return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ sessions: [{ id: SID, name: 'root', agentName: 'Nebula' }], activeId: SID }) });
      if (p === '/api/neblink/status') return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ loggedIn: true, device: { id: 'd1', name: '本机', platform: 'macos', userDescription: '', avatarUrl: '', email: 'me@example.com', displayName: 'Mashiro' }, peers: [] }) });
      return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
    }
    const file = normalize(join(WEB, p));
    if (!file.startsWith(WEB)) return route.fulfill({ status: 403, body: 'forbidden' });
    try { return route.fulfill({ status: 200, contentType: MIME[extname(file)] || 'application/octet-stream', body: readFileSync(file) }); } catch { return route.fulfill({ status: 404, body: 'not found' }); }
  });
  await page.routeWebSocket(/\/ws/, (ws) => {
    const cfg = () => ws.send(JSON.stringify({ type: 'configData', config: '{"features":{"friends":true}}', configured: true, onboarding: 'done' }));
    const sess = () => ws.send(JSON.stringify({ type: 'sessionList', sessions: [{ id: SID, name: 'root', agentName: 'Nebula' }], folders: [], activeId: SID }));
    cfg(); sess();
    ws.onMessage((raw) => {
      let p; try { p = JSON.parse(raw); } catch { return; }
      if (p.type === 'getConfig') cfg();
      else if (p.type === 'getSessions' || p.type === 'listSessions') sess();
      else if (p.type === 'getHistory') ws.send(JSON.stringify({ type: 'historyPage', sessionId: p.sessionId, messages: [], hasMore: false, offset: 0 }));
    });
  });
  return page;
}

// ── 跑全表 ─────────────────────────────────────────────────────────────────
const report = [];
let failed = 0;
const line = (tag, res, expectRed = false) => {
  const red = res.violations.length > 0;
  const ok = expectRed ? red : !red;
  if (!ok) failed++;
  report.push(`${ok ? (expectRed ? 'PASS(red as designed)' : 'PASS') : 'FAIL'} ${tag} ` + JSON.stringify(res));
  console.log(`${ok ? 'PASS' : 'FAIL'} ${tag} ` + JSON.stringify(res));
};

function requireEnv() {
  const pwRes = loadPlaywright();
  return pwRes.mod.playwright || pwRes.mod;
}

const main = async () => {
  const pw = requireEnv();
  const { browser, label } = await launchBrowser(pw);
  console.log(`[mobile-bottom-chrome-reserve] browser=${label}`);

  // ① 单层输入条（无附件行）· 手机 390×844 · 深/浅
  line('M1-mobile-single-dark', await chatCase(browser, { tag: 'M1-mobile-single-dark', dark: true, view: VIEW_M, isMobile: true }));
  line('M1-mobile-single-light', await chatCase(browser, { tag: 'M1-mobile-single-light', dark: false, view: VIEW_M, isMobile: true }));
  // ② 输入条长高（附件预览 / 多行草稿）· 深/浅
  line('M2-mobile-attach-dark', await chatCase(browser, { tag: 'M2-mobile-attach-dark', dark: true, view: VIEW_M, isMobile: true, attachments: 2 }));
  line('M2-mobile-attach-light', await chatCase(browser, { tag: 'M2-mobile-attach-light', dark: false, view: VIEW_M, isMobile: true, attachments: 2 }));
  line('M2-mobile-draft6-dark', await chatCase(browser, { tag: 'M2-mobile-draft6-dark', dark: true, view: VIEW_M, isMobile: true, draftLines: 6 }));
  // ③ 底部导航：手机层「两层各占一条带」（dock 变高 + 输入卡不装座位）；
  //    缺席档 = 桌面层（DOM 里根本没有 #mobile-dock，见 ④ 两腿）。
  line('M3-mobile-tall-dock-no-seat', await chatCase(browser, { tag: 'M3-mobile-tall-dock-no-seat', dark: true, view: VIEW_M, isMobile: true, tallDockNoSeat: true }));
  // ④ 桌面一档 · 深浅两档（桌面层无 dock = 「底部导航不存在」）
  line('M4-desktop-dark', await chatCase(browser, { tag: 'M4-desktop-dark', dark: true, view: VIEW_D, isMobile: false }));
  line('M4-desktop-light', await chatCase(browser, { tag: 'M4-desktop-light', dark: false, view: VIEW_D, isMobile: false }));
  // 负对照 N1：冻结底让位 ⇒ 必红
  line('N1-freeze-reserve-dark', await chatCase(browser, { tag: 'N1-freeze-reserve-dark', dark: true, view: VIEW_M, isMobile: true, freezeReserve: true }), true);

  // 社交对话页（页壳末端净空）：S1 基线 · S2 输入条长高 · N2 负对照（足迹发布冻结）
  line('S1-fm-baseline-dark', await fmCase(browser, { tag: 'S1-fm-baseline-dark', dark: true }));
  line('S2-fm-attach-dark', await fmCase(browser, { tag: 'S2-fm-attach-dark', dark: true, attachments: 2 }));
  line('S2-fm-attach-light', await fmCase(browser, { tag: 'S2-fm-attach-light', dark: false, attachments: 2 }));
  line('N2-fm-freeze-footprint', await fmCase(browser, { tag: 'N2-fm-freeze-footprint', dark: true, attachments: 2, freezeFootprint: true }), true);

  await browser.close();
  const summary = join(SHOTS, 'readings.json');
  const { writeFileSync } = await import('node:fs');
  writeFileSync(summary, JSON.stringify(report, null, 1));
  console.log(`readings: ${summary}`);
  if (failed) { console.error(`mobile-bottom-chrome-reserve: ${failed} failure(s)`); process.exit(1); }
  console.log('mobile-bottom-chrome-reserve: green');
};

main().catch((e) => {
  console.error(`mobile-bottom-chrome-reserve: ${e && e.message ? e.message.split('\n')[0] : e}`);
  process.exit(e && /playwright|browser|Executable/i.test(String(e.message)) ? 2 : 1);
});
