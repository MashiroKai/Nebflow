#!/usr/bin/env node
// procleak-thinking-tool-gate.spec.mjs — 修2「思考行 / 工具卡行门控」红/绿/负控 spec
// （procleak 批 2026-12-01；行穷举表 #3/#4：两类行此前零门控）。
//
// 驱动路径（v4，诊断结论见 progress.md）：真实 WS 帧驱动一轮 live turn
// （thinking → thinkingDelta → toolStart → toolEnd）→ 失败终态帧 {type:'error'}
// —— 真实 main.js error 腿 → turnGroup.failTurn ⇒ 剥 nf-tucked ⇒ 过程行**平铺
// 可见**（失败轮排障面，作者可见的泄露路径之一）。主会话面 done 腿的
// collapseTurn 对 chat.id==='chat' 只折不建头（无 turn-header 可点），故用失败腿
// 做揭示面；done 腿的折叠面由同一 failTurn 之外的既有 spec 覆盖。
// 断言面：
//   TW  两类行在失败前存在且 nf-tucked（结构卫兵：泄露来自 failTurn 揭示）。
//   T1  开关关闭（缺省）：失败轮平铺后 #chat 思考行不可见 —— 基点必红（平铺即
//       现形），修复（新增 display:none 门）后绿；负控（仅回退本修规则）必红。
//   T2  .row.tool 同上。
//   T3  弹窗裸行面（nfBareProcessRows 容器不在 #chat 内）：同类行两态均可见 ——
//       门是 #chat 作用域，弹窗面保留（结构断言，两态都跑）。
//   T5  失败轮错误行本身两态可见（门只管过程行，错误气泡保留）。
//   T4  开关打开（mainBlueMessages=1 / mainNonReport=1）：平铺后两类行可见。
//
// 运行：node tests/procleak-thinking-tool-gate.spec.mjs
//   SHOT_DIR=<绝对目录> 落截图；CHATFACE_WEB_ROOT=<web 树> 指向被测树（负控腿用）。
// 视口：桌面 1280×800 + 手机 390×844 各一遍。

import { mkdirSync } from 'node:fs';
import { join } from 'node:path';
import { chromium } from 'playwright';
import { bootChat, historyFixture, SID } from './_chat-face-harness.mjs';

const SHOT_DIR = process.env.SHOT_DIR || '';

const history = historyFixture(2, { lastRole: 'user' });

const probeAll = (page, sel) => page.evaluate((s) => [...document.querySelectorAll(s)].map((el) => {
  const r = el.getBoundingClientRect();
  return { display: getComputedStyle(el).display, h: Math.round(r.height * 10) / 10, tucked: el.classList.contains('nf-tucked') };
}), sel);
const anyVisible = (list) => list.some((x) => x.display !== 'none' && x.h > 1);

const popupProbe = (page) => page.evaluate(() => {
  const host = document.createElement('div');
  host.id = 'nf-spec-popup-host'; // 非 #chat 容器 = 弹窗裸行面（nfBareProcessRows）作用域替身
  document.body.appendChild(host);
  const mk = (cls) => {
    const row = document.createElement('div');
    row.className = cls;
    const b = document.createElement('div');
    b.className = 'bubble';
    b.style.height = '18px';
    row.appendChild(b);
    host.appendChild(row);
    return getComputedStyle(row).display;
  };
  return { thinking: mk('row ai thinking-row'), tool: mk('row tool') };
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

/** 一轮真实 live turn 到失败终态：thinking → thinkingDelta → toolStart → toolEnd
 *  → error（真实 failTurn 平铺揭示）。帧序与 live WS 帧同形（main.js onMessage 同入口）。 */
async function driveFailedTurn(page, ws) {
  const push = (m) => ws.send(JSON.stringify({ sessionId: SID, ...m }));
  push({ type: 'thinking' });
  await page.waitForSelector('#chat > .nf-workline', { state: 'attached', timeout: 10000 });
  push({ type: 'thinkingDelta', delta: '第一段思考内容：读取配置并核对缓存键，确认失效原因。' });
  await page.waitForSelector('#chat .row.ai.thinking-row', { state: 'attached', timeout: 10000 });
  push({ type: 'toolStart', label: 'Bash' });
  await page.waitForSelector('#chat .row.tool', { state: 'attached', timeout: 10000 });
  push({ type: 'toolEnd', label: 'Bash', summary: 'npm run check:static' });
  await page.waitForTimeout(200);
}

async function runLeg(browser, vp, { switchesOn, tag }) {
  const context = await browser.newContext({ viewport: { width: vp.w, height: vp.h } });
  const page = await context.newPage();
  await page.addInitScript((on) => {
    if (on) {
      localStorage.setItem('nebflow_mainBlueMessages', '1');
      localStorage.setItem('nebflow_mainNonReport', '1');
    }
  }, switchesOn);
  let wsHandle = null;
  try {
    await bootChat(page, { history, onWsRoute: (ws) => { wsHandle = ws; } });
    const gateOn = await page.evaluate(() => document.documentElement.classList.contains('nf-hide-main-non-report'));
    check(`S0${tag}`, switchesOn ? !gateOn : gateOn, `缺省开关⇒nf-hide-main-non-report=${switchesOn ? '不挂' : '挂'}`, gateOn);

    await driveFailedTurn(page, wsHandle);
    const tw = await page.evaluate(() => {
      const think = document.querySelector('#chat .row.ai.thinking-row');
      const tool = document.querySelector('#chat .row.tool');
      return {
        think: think ? { tucked: think.classList.contains('nf-tucked'), h: Math.round(think.getBoundingClientRect().height * 10) / 10 } : null,
        tool: tool ? { tucked: tool.classList.contains('nf-tucked'), h: Math.round(tool.getBoundingClientRect().height * 10) / 10 } : null,
      };
    });
    check(`TW${tag}`, !!tw.think && !!tw.tool && tw.think.tucked && tw.tool.tucked,
      '失败前两类过程行在场且 nf-tucked（泄露来自 failTurn 揭示）', tw);

    // 失败终态：真实 error 腿 ⇒ failTurn 剥 tuck 平铺
    wsHandle.send(JSON.stringify({ type: 'error', sessionId: SID, message: 'stub: 引擎本轮失败（procleak spec 夹具）' }));
    await page.waitForSelector('#chat .row.error', { timeout: 10000 });
    await page.waitForTimeout(400);

    const think = await probeAll(page, '#chat .row.ai.thinking-row');
    check(`T1${tag}`, think.length >= 1 && (switchesOn ? anyVisible(think) : !anyVisible(think)),
      switchesOn ? '开关开：平铺后思考行可见' : '开关关：平铺后思考行不可见（修2对象：基点必红）',
      { count: think.length, rows: think });
    const tool = await probeAll(page, '#chat .row.tool');
    check(`T2${tag}`, tool.length >= 1 && (switchesOn ? anyVisible(tool) : !anyVisible(tool)),
      switchesOn ? '开关开：平铺后工具行可见' : '开关关：平铺后工具行不可见（修2对象：基点必红）',
      { count: tool.length, rows: tool });
    const errRow = await page.evaluate(() => {
      const el = document.querySelector('#chat .row.error');
      if (!el) return { found: false };
      const r = el.getBoundingClientRect();
      return { found: true, display: getComputedStyle(el).display, h: Math.round(r.height * 10) / 10 };
    });
    check(`T5${tag}`, errRow.found && errRow.display !== 'none' && errRow.h > 1,
      '失败错误行本身可见（门只管过程行，错误气泡保留）', errRow);
    const pop = await popupProbe(page);
    check(`T3${tag}`, pop.thinking !== 'none' && pop.tool !== 'none', '弹窗面（非 #chat 容器）两类行不受门影响', pop);
    await shot(page, `ttg-${switchesOn ? 'on' : 'off'}-${vp.name}`);
  } finally {
    await context.close();
  }
}

const main = async () => {
  console.log('[spec] procleak-thinking-tool-gate');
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
