#!/usr/bin/env node
// bgagent-popup-tail-reserve.spec.mjs — 后台智能体对话弹窗「流末端让位」闸
// （同族第二报障批：作者 2026-12-05 21:01「后台智能体对话窗口底部有一大段截断」，
//  附实拍 96959084359800_image.jpg：弹窗内末条工具卡之下、页脚状态行之上一条死白带）。
//
// 判据（每格给数字读数；读数是交付物）：
//   R1 流末端净空必须**跟着底部浮件的实测足迹走**：padding-bottom ≤ 实测足迹 + 一档
//      呼吸缝（足迹 = 滚动容器底 − 悬浮终止钮上缘；钮缺席时 = 0）。改前该值是常量
//      公式 84px（--ask-fab-bottom + --mtap-lg + --ds-space-3），冻结/已停态钮没有盒子
//      却照付 84px ⇒ 冻结腿必红。
//   R2 滚到底时 tail == 0（贴底），且末条到容器底的空白 ≤ 净空 + 1（不许多留）。
//   R3 钮在场时末条必须完整露在钮之上：末条 bottom ≤ 钮上缘 − 呼吸缝。
//   R4 深浅两档同判据（作者两档都在用）。
// 负对照（闸不自证空转）：
//   N1 把净空改回改前的常量 84px ⇒ 冻结腿必红（证明 R1 真的在盯「足迹 vs 常量」）。
//
// 被验对象可切换（与 mobile-bottom-chrome-reserve.spec.mjs 同一手法）：
//   NEB_BOTTOM_CHROME_WEB_ROOT=<改前树> ⇒ 复现改前红读数（同一条闸、同一判据）。
// 用法：node tests/bgagent-popup-tail-reserve.spec.mjs [--shots-dir <dir>]
// Exit：0 = 绿且负对照红；1 = 有违例；2 = 环境缺失。

import { mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { dirname, join, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';
import { ROOT, loadPlaywright, launchBrowser, createSession, settle, setWebRoot } from '../scripts/lib/visual-harness.mjs';

const HERE = dirname(fileURLToPath(import.meta.url));
const WEB = process.env.NEB_BOTTOM_CHROME_WEB_ROOT
  ? normalize(process.env.NEB_BOTTOM_CHROME_WEB_ROOT)
  : join(ROOT, 'src/main/resources/web');
setWebRoot(WEB);

const argv = process.argv.slice(2);
const shotsIdx = argv.indexOf('--shots-dir');
const SHOTS = shotsIdx >= 0 ? argv[shotsIdx + 1] : join(ROOT, 'tmp', 'bgagent-popup-tail-reserve');
mkdirSync(SHOTS, { recursive: true });

const CLOCK = 1793940000000;
const SID = 'delegate-TailReserve-1';
const ROOT_SID = 'tail-reserve-root';
// 两种形状：作者实拍（一条助手长文 + 六张工具卡，流短于视口）与长流（40 张工具卡，
// 真溢出——只有这一档才谈得上「滚到底还剩多少空白」）。
const historyRows = (tools) => [
  { type: 'ai', text: 'Good progress. Two refinements: make the role cells actually legible in the side view, fix the "inner strips" id range,', timestamp: CLOCK - 300e3 },
  ...Array.from({ length: tools }, (_, i) => ({ type: 'tool', label: '编译(geometry.py)', summary: '1 行已添加  DESKTOP-SPE3UDA', timestamp: CLOCK - 280e3 + i * 10e3 })),
];

const POPUP_MEASURE = (gapFallback) => {
  const f = (n) => +n.toFixed(1);
  const R = (el) => (el ? el.getBoundingClientRect() : null);
  const q = (s) => document.querySelector(s);
  const overlay = q('.bgagent-overlay');
  const chat = overlay ? overlay.querySelector('.flow-agent-chat') : null;
  const footer = q('#bgagent-footer');
  const fab = q('#bgagent-bottom-bar') || q('.bgagent-stop-fab');
  if (!chat) return { violations: [{ rule: 'R0', what: 'no popup chat container' }], tag: 'no-popup' };
  chat.style.scrollBehavior = 'auto';
  chat.scrollTop = chat.scrollHeight;
  const cs = getComputedStyle(chat);
  const chatR = R(chat);
  const fabR = fab ? R(fab) : null;
  const fabVisible = !!fabR && fabR.height > 0;
  const gapToken = parseFloat(getComputedStyle(document.documentElement).getPropertyValue('--ds-space-3')) || gapFallback;
  const footprint = fabVisible ? Math.max(0, chatR.bottom - fabR.top) : 0;
  const rows = [...chat.querySelectorAll('.row')].filter((e) => e.getClientRects().length);
  const last = rows.at(-1);
  const out = {
    vw: innerWidth, vh: innerHeight,
    mobileLayer: document.body.classList.contains('mobile-layer'),
    chat: { top: f(chatR.top), bottom: f(chatR.bottom), clientH: chat.clientHeight, scrollH: chat.scrollHeight, scrollTop: f(chat.scrollTop) },
    tail: f(chat.scrollHeight - chat.scrollTop - chat.clientHeight),
    pb: f(parseFloat(cs.paddingBottom) || 0),
    published: (overlay.style.getPropertyValue('--bgagent-chat-reserve') || '').trim() || null,
    fab: fabR ? { top: f(fabR.top), h: f(fabR.height), visible: fabVisible } : null,
    footprint: f(footprint),
    gapToken: f(gapToken),
    footer: footer ? { top: f(R(footer).top), h: f(R(footer).height) } : null,
    rowCount: rows.length,
    violations: [],
  };
  if (!last) { out.violations.push({ rule: 'R0', what: 'no message row (vacuous)' }); return out; }
  out.lastRow = { top: f(R(last).top), bottom: f(R(last).bottom), cls: String(last.className).slice(0, 30) };
  // 行自带的 margin-bottom 是内容的一部分（不是死白）：末端空白按实测扣掉它。
  out.lastRowMargin = f(parseFloat(getComputedStyle(last).marginBottom) || 0);
  out.blank = f(chatR.bottom - R(last).bottom - out.lastRowMargin);
  if (out.pb > footprint + gapToken + 1) {
    out.violations.push({ rule: 'R1', what: 'reserve does not follow the floating chrome footprint', pb: out.pb, footprint: out.footprint, gap: out.gapToken });
  }
  if (Math.abs(out.tail) > 1) out.violations.push({ rule: 'R2a', what: 'not pinned to the bottom', tail: out.tail });
  // 只在内容真的溢出时判「多留空白」：流短于视口时，底部本来就是空的（内容不到底），
  // 那不是 reserve 的账（作者现场是长流，判定必须在同一前提下做）。
  out.scrollable = chat.scrollHeight > chat.clientHeight + 2;
  if (out.scrollable && out.blank > out.pb + 1) out.violations.push({ rule: 'R2b', what: 'dead blank beyond the intended reserve', blank: out.blank, pb: out.pb, rowMargin: out.lastRowMargin });
  if (fabVisible && R(last).bottom > fabR.top - gapToken) {
    out.violations.push({ rule: 'R3', what: 'tail row under the floating stop button', clearance: f(fabR.top - R(last).bottom) });
  }
  return out;
};

async function popupCase(browser, { tag, dark, view, mobile, status, tools = 6, forceConstant = false }) {
  const s = await createSession(browser, {
    width: view.width, height: view.height, colorScheme: dark ? 'dark' : 'light', clock: CLOCK,
    hasTouch: mobile, isMobile: mobile,
    apiStubs: {
      '/api/agents': { body: { current: 'Irical/deepseek-flash', preferred: 'Irical/deepseek-flash' } },
      '/api/delegates': {
        body: {
          record: {
            id: SID, title: 'D15机制图重出', name: 'D15', createdAt: CLOCK - 3.1 * 3600e3,
            executor: 'claude', project: 'stand', taskId: '1', parentSessionId: ROOT_SID, reportDetail: '',
          },
          live: { status }, verdict: null, task: null, childrenCount: 0,
        },
      },
    },
  });
  await s.boot({ sessionId: ROOT_SID, messages: [] });
  await s.frame({ type: 'modelOptions', models: [{ ref: 'Irical/deepseek-flash' }] });
  await s.page.evaluate(([sid, msgs]) => {
    window.__n = 0;
    setInterval(() => {
      const sent = window.__wsSent || [];
      const pend = sent.filter((fr) => fr.type === 'getHistory' && fr.sessionId === sid);
      if (pend.length > window.__n) {
        window.__n = pend.length;
        window.__wsMock.onmessage({ data: JSON.stringify({ type: 'historyPage', sessionId: sid, messages: msgs, total: msgs.length, offset: 0, hasMore: false }) });
      }
    }, 40);
  }, [SID, historyRows(tools)]);
  await settle(s.page, 150);
  await s.frame({
    type: 'activeAgents',
    agents: [{
      rootSessionId: ROOT_SID, sessionId: SID, agentId: SID, name: 'D15', task: 'D15机制图重出',
      kind: 'Delegate', status, startedAt: CLOCK - 3.1 * 3600e3, retryCount: 0,
    }],
  });
  await settle(s.page, 150);
  await s.page.evaluate(async (sid) => {
    const m = await import('/js/bgAgentPopup.js');
    m.openStepPopup(sid, 'D15', 'D15机制图重出');
  }, SID);
  await s.page.waitForTimeout(1800);
  await settle(s.page, 300);
  if (forceConstant) {
    // 负对照：把净空钉回改前的常量公式（84px = 24 + 48 + 12）。
    await s.page.evaluate(() => {
      const chat = document.querySelector('.bgagent-overlay .flow-agent-chat');
      chat.style.setProperty('padding-bottom', '84px', 'important');
      chat.style.setProperty('scroll-padding-bottom', '84px', 'important');
    });
    await settle(s.page, 200);
  }
  // 先做一次「程序化贴底」（= 弹窗自己的跟随底部路径，作者帧的来路），再等应用
  // 自己的 scroll 处理与 +80ms 复测跑完，然后量 —— 量的是**应用能自愈到哪一步**，
  // 不是把竞态当结论。
  await s.page.evaluate(() => { const c = document.querySelector('.bgagent-overlay .flow-agent-chat'); c.style.scrollBehavior = 'auto'; c.scrollTop = c.scrollHeight; });
  await settle(s.page, 450);
  const res = await s.page.evaluate(POPUP_MEASURE, 12);
  res.tag = tag;
  await s.page.screenshot({ path: join(SHOTS, `${tag}.png`), animations: 'disabled', scale: 'css' });
  await s.close();
  return res;
}

const report = [];
let failed = 0;
const line = (tag, res, expectRed = false) => {
  const red = res.violations.length > 0;
  const ok = expectRed ? red : !red;
  if (!ok) failed++;
  report.push(`${ok ? (expectRed ? 'PASS(red as designed)' : 'PASS') : 'FAIL'} ${tag} ` + JSON.stringify(res));
  console.log(`${ok ? 'PASS' : 'FAIL'} ${tag} ` + JSON.stringify(res));
};

const main = async () => {
  const pwRes = loadPlaywright();
  const pw = pwRes.mod.playwright || pwRes.mod;
  const { browser, label } = await launchBrowser(pw);
  console.log(`[bgagent-popup-tail-reserve] browser=${label} web=${WEB}`);

  // ① 冻结态（作者实拍态）：悬浮终止钮缺席 ⇒ 净空必须为 0
  line('P1-mobile-frozen-dark', await popupCase(browser, { tag: 'P1-mobile-frozen-dark', dark: true, view: { width: 390, height: 844 }, mobile: true, status: 'Frozen' }));
  line('P2-mobile-frozen-light', await popupCase(browser, { tag: 'P2-mobile-frozen-light', dark: false, view: { width: 390, height: 844 }, mobile: true, status: 'Frozen' }));
  // ② 在飞态：终止钮在场 ⇒ 净空 = 实测足迹 + 一档缝，末条不得压在钮下
  line('P3-mobile-running-dark', await popupCase(browser, { tag: 'P3-mobile-running-dark', dark: true, view: { width: 390, height: 844 }, mobile: true, status: 'Processing' }));
  // ③ 桌面层（无悬浮钮：底部 chrome 只有流内页脚，净空 = 基线下垫 12px，本批零变化）
  line('P4-desktop-running-dark', await popupCase(browser, { tag: 'P4-desktop-running-dark', dark: true, view: { width: 1440, height: 900 }, mobile: false, status: 'Processing' }));
  // ④ 长流（真溢出）：滚到底的空白读数 —— 手机冻结态 + 桌面在飞态各一格
  line('P5-mobile-frozen-long', await popupCase(browser, { tag: 'P5-mobile-frozen-long', dark: true, view: { width: 390, height: 844 }, mobile: true, status: 'Frozen', tools: 40 }));
  line('P6-desktop-running-long', await popupCase(browser, { tag: 'P6-desktop-running-long', dark: false, view: { width: 1440, height: 900 }, mobile: false, status: 'Processing', tools: 40 }));
  // 负对照：钉回改前常量 ⇒ 冻结腿必红
  line('N1-frozen-constant-dark', await popupCase(browser, { tag: 'N1-frozen-constant-dark', dark: true, view: { width: 390, height: 844 }, mobile: true, status: 'Frozen', forceConstant: true }), true);

  await browser.close();
  const summary = join(SHOTS, 'readings.json');
  writeFileSync(summary, JSON.stringify(report, null, 1));
  console.log(`readings: ${summary}`);
  if (failed) { console.error(`bgagent-popup-tail-reserve: ${failed} failure(s)`); process.exit(1); }
  console.log('bgagent-popup-tail-reserve: green');
};

main().catch((e) => {
  console.error(`bgagent-popup-tail-reserve: ${e && e.message ? e.message.split('\n')[0] : e}`);
  process.exit(e && /playwright|browser|Executable/i.test(String(e.message)) ? 2 : 1);
});
