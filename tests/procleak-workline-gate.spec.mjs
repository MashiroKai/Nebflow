#!/usr/bin/env node
// procleak-workline-gate.spec.mjs — 修3 v2「终态 turn-header 门（关闭态）」红/绿/负控 spec
// （procleak 批 2026-12-01 fix3b；作者裁定「仅关闭态：单行流式时显示、结束后不显示」）。
//
// 判据（真实浏览器 + 真实模块图 + 真实 CSS + 几何读数；经 _chat-face-harness.mjs
// 帧镜像桩 —— 零实例、零登录；workline 行由真实 workline.js 模块 API 驱动，
// 与 live WS 帧路径同一入口 thinkingWorklineItem / startWorklineItem）：
//   W1  #chat > .nf-workline（live 单行思考揭示）开关关闭（缺省）下**可见**
//       —— 单行流式是状态行，作者裁定保留显示（修3 v2 反转 9e28cb5ca 的同门）；
//       基点（旧修3 workline 门在）必红；修复后绿；负控①（仅重加 workline 门）必红。
//   W2  终态 settleWorklineAsHeader：同元素摘 nf-workline 类、挂 turn-header ⇒
//       关闭态下 turn-header **不可见**（终态门：过程行唯一展开开关折叠，
//       汇报正文不受影响）；默认态（开关开）settle 后 turn-header 可见 —— 结构卫兵。
//       基点（终态门未加）关闭态必红；修复后绿；负控②（仅删 turn-header 门）必红。
//   W3  startWorklineItem('Bash','tool')（工具标签项，同一行形态）同 W1。
//   W4  开关打开：workline 可见（两版一致，保留）。
//
// 运行：node tests/procleak-workline-gate.spec.mjs
//   SHOT_DIR=<绝对目录> 落截图；CHATFACE_WEB_ROOT=<web 树> 指向被测树（负控腿用）。
// 视口：桌面 1280×800 + 手机 390×844 各一遍。

import { mkdirSync } from 'node:fs';
import { join } from 'node:path';
import { chromium } from 'playwright';
import { bootChat, historyFixture } from './_chat-face-harness.mjs';

const SHOT_DIR = process.env.SHOT_DIR || '';

const history = historyFixture(2, { lastRole: 'user' });

const probeRow = (page) => page.evaluate(async () => {
  const el = document.querySelector('#chat > .nf-workline');
  if (!el) return { found: false };
  const r = el.getBoundingClientRect();
  return { found: true, cls: el.className, display: getComputedStyle(el).display, h: Math.round(r.height * 10) / 10 };
});

const probeHeader = (page) => page.evaluate(async () => {
  const el = document.querySelector('#chat .turn-header');
  if (!el) return { found: false };
  const r = el.getBoundingClientRect();
  return { found: true, cls: el.className, display: getComputedStyle(el).display, h: Math.round(r.height * 10) / 10 };
});

async function shot(page, name) {
  if (!SHOT_DIR) return;
  mkdirSync(SHOT_DIR, { recursive: true });
  await page.screenshot({ path: join(SHOT_DIR, name + '.png'), fullPage: false });
}

const failures = [];
const check = (id, ok, desc, actual) => {
  if (ok) console.log(`[PASS] ${id} ${desc}`);
  else { console.log(`[FAIL] ${id} ${desc} actual=${JSON.stringify(actual)}`); failures.push(id); }
};

const rowVisible = (p) => p.found && p.display !== 'none' && p.h > 1;
const rowHidden = (p) => !p.found || p.display === 'none' || p.h <= 1;

async function runLeg(browser, vp, { switchesOn, tag }) {
  const context = await browser.newContext({ viewport: { width: vp.w, height: vp.h } });
  const page = await context.newPage();
  await page.addInitScript((on) => {
    if (on) {
      localStorage.setItem('nebflow_mainBlueMessages', '1');
      localStorage.setItem('nebflow_mainNonReport', '1');
    }
  }, switchesOn);
  try {
    await bootChat(page, { history });
    const gateOn = await page.evaluate(() => document.documentElement.classList.contains('nf-hide-main-non-report'));
    check(`S0${tag}`, switchesOn ? !gateOn : gateOn, `缺省开关⇒nf-hide-main-non-report=${switchesOn ? '不挂' : '挂'}`, gateOn);

    // W1：live 单行思考揭示（真实模块入口 thinkingWorklineItem）—— 两态均可见
    //     （关闭态：单行流式是状态行，作者裁定保留显示）
    await page.evaluate(async () => {
      const cv = await import('./js/chatView.js');
      const wl = await import('./js/workline.js');
      wl.thinkingWorklineItem(cv.activeView, '实时思考揭示：单行宽度展开的思考文本……');
    });
    const w1 = await probeRow(page);
    check(`W1${tag}`, w1.found && rowVisible(w1),
      switchesOn ? '开关开：workline 思考行可见（W4）' : '开关关：workline 思考行可见（单行流式状态行，修3 v2 反转：基点必红）', w1);
    await shot(page, `wlg-thinking-${switchesOn ? 'on' : 'off'}-${vp.name}`);

    // W2：终态 settle ⇒ turn-header —— 关闭态不可见（终态门）；默认态可见（结构卫兵）
    await page.evaluate(async () => {
      const cv = await import('./js/chatView.js');
      const wl = await import('./js/workline.js');
      wl.settleWorklineAsHeader(cv.activeView, ['✻', 'stub-x', '工具 2 次'], '工作线终态');
    });
    const w2 = await probeHeader(page);
    if (switchesOn) {
      check(`W2${tag}`, w2.found && w2.cls.includes('turn-header') && !w2.cls.includes('nf-workline') && rowVisible(w2),
        '结构卫兵：开关开 settle ⇒ turn-header 摘要行可见（nf-workline 类已摘）', w2);
    } else {
      check(`W2${tag}`, w2.found && w2.cls.includes('turn-header') && !w2.cls.includes('nf-workline') && rowHidden(w2),
        '开关关 settle ⇒ turn-header 不可见（终态门：过程行展开开关折叠，修3 v2：基点必红）', w2);
    }
    await shot(page, `wlg-settled-${switchesOn ? 'on' : 'off'}-${vp.name}`);

    // W3：工具标签项（下一轮的行，同一 .nf-workline 形态）—— 两态均可见
    await page.evaluate(async () => {
      const cv = await import('./js/chatView.js');
      const wl = await import('./js/workline.js');
      wl.startWorklineItem(cv.activeView, 'Bash', 'tool');
    });
    const w3 = await probeRow(page);
    check(`W3${tag}`, w3.found && rowVisible(w3),
      switchesOn ? '开关开：workline 工具行可见' : '开关关：workline 工具行可见（单行流式，修3 v2 反转：基点必红）', w3);
  } finally {
    await context.close();
  }
}

const main = async () => {
  console.log('[spec] procleak-workline-gate');
  const browser = await chromium.launch({ channel: 'msedge', headless: true });
  try {
    for (const vp of [{ name: 'desktop', w: 1280, h: 800 }, { name: 'mobile', w: 390, h: 844 }]) {
      await runLeg(browser, vp, { switchesOn: false, tag: `-off-${vp.name}` });
      await runLeg(browser, vp, { switchesOn: true, tag: `-on-${vp.name}` });
    }
  } finally {
    await browser.close();
  }
  console.log(`[spec] PASS ${failures.length === 0 ? 'ALL' : 'PARTIAL'} failures=${failures.length} ${failures.join(',')}`);
  process.exit(failures.length ? 1 : 0);
};

main().catch((e) => { console.error('[spec] fatal', e); process.exit(1); });
