#!/usr/bin/env node
// chat-send-reveal-footer.spec.mjs — 发送消息/近底来新消息时稳定露出末条 footer 回归测试
// 覆盖桌面端 (1440x900) 与手机端 (390x844)：
//   A: 已在最底发送（含多行输入发送后输入框缩回）+ AI 回复完成，footer 完整露出
//   B: 向上轻微滚动（80px / 120px，均 < NEAR_BOTTOM_PX=200）后发送 / 来新消息，稳定滚底并完整露出 footer
//   C: 向上大幅滚动（650px+）来新消息不劫持视口

import { loadPlaywright, launchBrowser, createSession, settle } from '../scripts/lib/visual-harness.mjs';

const CLOCK = 1793940000000;
const SID = 'send-reveal-footer';
const LONG = '这是一段用于撑出聊天滚动条的测试文本，用来验证发送和来新消息后 footer 是否完整露出。'.repeat(2);

const HISTORY = Array.from({ length: 24 }, (_, i) => ({
  type: i % 2 ? 'ai' : 'user',
  text: i % 2
    ? `<report>第 ${i + 1} 条 AI 历史消息：${LONG}</report>`
    : `第 ${i + 1} 条历史消息：${LONG}`,
  timestamp: CLOCK - 3600000 + i * 60000,
}));

const MEASURE = () => {
  const f = (n) => +n.toFixed(1);
  const R = (el) => (el ? el.getBoundingClientRect() : null);
  const chat = document.getElementById('chat');
  const layers = ['#input-area', '#mobile-dock']
    .map((sel) => ({ sel, el: document.querySelector(sel) }))
    .filter((l) => l.el && l.el.getBoundingClientRect().height > 0)
    .map((l) => ({ sel: l.sel, top: f(R(l.el).top), h: f(R(l.el).height) }));
  const chromeTop = layers.length ? Math.min(...layers.map((l) => l.top)) : null;
  const rows = [...chat.querySelectorAll(':scope > .row')].filter((r) => r.getClientRects().length > 0 && !r.classList.contains('nf-workline'));
  const lastRow = rows.at(-1) || null;
  const badges = lastRow ? [...lastRow.querySelectorAll('.duration-badge')].filter((b) => b.getClientRects().length > 0) : [];
  const footer = badges.at(-1) || null;
  return {
    rows: rows.length,
    scrollTop: f(chat.scrollTop),
    scrollHeight: chat.scrollHeight,
    clientHeight: chat.clientHeight,
    tail: f(chat.scrollHeight - chat.scrollTop - chat.clientHeight),
    chromeTop,
    footerTop: footer ? f(R(footer).top) : null,
    footerBottom: footer ? f(R(footer).bottom) : null,
    footerClearance: footer && chromeTop != null ? f(chromeTop - R(footer).bottom) : null,
  };
};

let failures = 0;
function check(label, cond, detail) {
  console.log(`${cond ? 'PASS' : 'FAIL'}  ${label}  ${JSON.stringify(detail)}`);
  if (!cond) failures++;
}

async function waitFrames(page, ms = 250) {
  await page.waitForTimeout(ms);
  await page.evaluate(() => new Promise((r) => requestAnimationFrame(() => requestAnimationFrame(r))));
}

async function sendViaComposer(page, text) {
  const input = page.locator('#input');
  await input.fill(text);
  await waitFrames(page, 120);
  await page.evaluate(() => document.getElementById('send-btn').click());
  await waitFrames(page, 300);
}

async function scrollUpBy(page, px) {
  await page.evaluate((delta) => {
    const chat = document.getElementById('chat');
    chat.scrollTop = Math.max(0, chat.scrollHeight - chat.clientHeight - delta);
  }, px);
  await waitFrames(page, 150);
}

async function runSuite(browser, { name, width, height, isMobile }) {
  const s = await createSession(browser, { width, height, isMobile, hasTouch: isMobile, clock: CLOCK });
  await s.boot({ config: { llm: { providers: {} }, features: {} }, sessionId: SID, messages: HISTORY });
  await settle(s.page, 400);

  // Scenario A1: At bottom, send multiline message (composer grows then shrinks back on send)
  let m = await s.page.evaluate(MEASURE);
  check(`${name} A0 initial at bottom`, m.rows === 24 && m.tail <= 1 && m.footerClearance >= 0.5, m);

  let prevRows = m.rows;
  await sendViaComposer(s.page, '场景A多行发送测试\n第二行\n第三行\n第四行');
  m = await s.page.evaluate(MEASURE);
  check(`${name} A1 send at bottom reveals user footer`, m.rows === prevRows + 1 && m.tail <= 1 && m.footerBottom !== null && m.footerClearance >= 0.5 && m.footerTop >= 0, m);

  // Scenario A2: AI streaming + done reveals AI footer
  prevRows = m.rows;
  await s.frame({ type: 'thinking', sessionId: SID });
  await s.frame({ type: 'textDelta', sessionId: SID, delta: '<report>这是场景 A 的 AI 回复内容。</report>' });
  await waitFrames(s.page, 100);
  await s.frame({ type: 'textDone', sessionId: SID, model: 'test-model', durationMs: 1200 });
  await s.frame({ type: 'done', sessionId: SID, model: 'test-model' });
  await waitFrames(s.page, 300);
  m = await s.page.evaluate(MEASURE);
  check(`${name} A2 AI done reveals AI footer`, m.rows === prevRows + 1 && m.tail <= 1 && m.footerBottom !== null && m.footerClearance >= 0.5 && m.footerTop >= 0, m);

  // Scenario B1: Scrolled up 120px (< 200px), user sends a message -> pins & reveals footer
  await scrollUpBy(s.page, 120);
  const preB1 = await s.page.evaluate(MEASURE);
  check(`${name} B1 pre-scroll 120px`, preB1.tail >= 100 && preB1.tail <= 140, preB1);
  prevRows = preB1.rows;
  await sendViaComposer(s.page, '场景B1轻度上滑120px后主动发送\n第二行');
  m = await s.page.evaluate(MEASURE);
  check(`${name} B1 send from 120px reveals user footer`, m.rows === prevRows + 1 && m.tail <= 1 && m.footerBottom !== null && m.footerClearance >= 0.5 && m.footerTop >= 0, m);

  // Scenario B2: Scrolled up 80px (< 200px), incoming AI turn arrives -> follows & reveals footer
  await scrollUpBy(s.page, 80);
  const preB2 = await s.page.evaluate(MEASURE);
  check(`${name} B2 pre-scroll 80px`, preB2.tail >= 60 && preB2.tail <= 100, preB2);
  prevRows = preB2.rows;
  await s.frame({ type: 'textDelta', sessionId: SID, delta: '<report>场景B2：距底 80px 时来新消息应自动跟底并完整露出 footer。</report>' });
  await waitFrames(s.page, 100);
  await s.frame({ type: 'textDone', sessionId: SID, model: 'test-model', durationMs: 800 });
  await s.frame({ type: 'done', sessionId: SID, model: 'test-model' });
  await waitFrames(s.page, 300);
  m = await s.page.evaluate(MEASURE);
  check(`${name} B2 incoming at 80px reveals AI footer`, m.rows === prevRows + 1 && m.tail <= 1 && m.footerBottom !== null && m.footerClearance >= 0.5 && m.footerTop >= 0, m);

  // Scenario B3: Scrolled up 120px (< 200px), incoming AI turn arrives -> follows & reveals footer
  await scrollUpBy(s.page, 120);
  prevRows = m.rows;
  await s.frame({ type: 'textDelta', sessionId: SID, delta: '<report>场景B3：距底 120px 时来新消息也应稳定露出 footer。</report>' });
  await waitFrames(s.page, 100);
  await s.frame({ type: 'textDone', sessionId: SID, model: 'test-model', durationMs: 600 });
  await s.frame({ type: 'done', sessionId: SID, model: 'test-model' });
  await waitFrames(s.page, 300);
  m = await s.page.evaluate(MEASURE);
  check(`${name} B3 incoming at 120px reveals footer`, m.rows === prevRows + 1 && m.tail <= 1 && m.footerBottom !== null && m.footerClearance >= 0.5 && m.footerTop >= 0, m);

  // Scenario C: Scrolled up 650px (> 200px), incoming message does NOT hijack viewport
  await scrollUpBy(s.page, 650);
  const preC = await s.page.evaluate(MEASURE);
  await s.frame({ type: 'textDelta', sessionId: SID, delta: '<report>场景C：用户上翻 650px 看历史，不应强行拉回底部。</report>' });
  await waitFrames(s.page, 100);
  await s.frame({ type: 'textDone', sessionId: SID, model: 'test-model', durationMs: 500 });
  await s.frame({ type: 'done', sessionId: SID, model: 'test-model' });
  await waitFrames(s.page, 300);
  m = await s.page.evaluate(MEASURE);
  check(`${name} C scrolled up 650px NOT hijacked`, m.rows === preC.rows + 1 && m.tail >= 500 && Math.abs(m.scrollTop - preC.scrollTop) <= 5, { preRows: preC.rows, postRows: m.rows, preTop: preC.scrollTop, postTop: m.scrollTop, tail: m.tail });

  await s.close();
}

const main = async () => {
  const pwRes = loadPlaywright();
  const pw = pwRes.mod.playwright || pwRes.mod;
  const { browser, label } = await launchBrowser(pw);
  console.log(`[chat-send-reveal-footer] browser=${label}`);
  try {
    await runSuite(browser, { name: 'desktop', width: 1440, height: 900, isMobile: false });
    await runSuite(browser, { name: 'mobile', width: 390, height: 844, isMobile: true });
  } finally {
    await browser.close();
  }
  console.log(`chat-send-reveal-footer: ${failures === 0 ? 'ALL PASS' : `${failures} FAILURE(S)`}`);
  if (failures > 0) process.exit(1);
};

main().catch((err) => {
  console.error(err);
  process.exit(1);
});
