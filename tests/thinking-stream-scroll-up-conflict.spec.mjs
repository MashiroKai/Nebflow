#!/usr/bin/env node
// thinking-stream-scroll-up-conflict.spec.mjs — 思考单行流式输出与用户上滑冲突回归测试
// 双端验收：
//   1. 桌面端 1440x900 亮色 / 暗色：思考单行高频流式（35ms/帧）期间：
//      - 初始在底部时正常自动跟随底部；
//      - 小幅上滑（-120px < NEAR_BOTTOM_PX=200）与大幅上滑（-400px）均立即暂停跟随，
//        连续注入 >=15 个 thinkingDelta 后 scrollTop 稳定停留在上方，绝不被拉回底部；
//      - 用户主动滚回底部后继续注入 thinkingDelta，自动跟随底部正常恢复。
//   2. 移动端 390x844（hasTouch）：思考单行高频流式期间触控上滑查看历史消息，
//      连续注入 >=15 个 thinkingDelta 后 scrollTop 稳定停留在上方；滑回底部后恢复跟随。
//
// Run: node tests/thinking-stream-scroll-up-conflict.spec.mjs
// Optional env: EVIDENCE_DIR=<abs-dir> to write dual-end screenshots.
import { chromium } from 'playwright-core';
import { createServer } from 'node:http';
import { readFile, mkdir } from 'node:fs/promises';
import { join, dirname, extname, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const WEB = join(dirname(fileURLToPath(import.meta.url)), '..', 'src', 'main', 'resources', 'web');
const SID = 's-think-scroll';
const EVIDENCE_DIR = process.env.EVIDENCE_DIR || '';

let failures = 0;
function ok(name, cond, extra = '') {
  console.log(`${cond ? 'PASS' : 'FAIL'}  ${name}${extra ? '  — ' + extra : ''}`);
  if (!cond) failures++;
}
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const MIME = {
  '.html': 'text/html',
  '.js': 'text/javascript',
  '.css': 'text/css',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.json': 'application/json',
  '.woff2': 'font/woff2',
};

function makeHistoryMessages(count = 24) {
  const msgs = [];
  const now = Date.now() - count * 60_000;
  for (let i = 1; i <= count; i++) {
    msgs.push({
      type: 'user',
      text: `历史问题 #${i}：请详细解释异步流式渲染与滚动状态机在浏览器中的协作机制。`,
      timestamp: now + i * 2000,
    });
    msgs.push({
      type: 'ai',
      text: `历史回复 #${i}：在聊天消息流中，视口需要区分「用户在底部跟随新消息」与「用户主动上滑回看历史」两种意图。${'这是一段用于撑开足够滚动高度的详细说明文本。'.repeat(4)}`,
      timestamp: now + i * 2000 + 1000,
    });
  }
  return msgs;
}

const HISTORY_MSGS = makeHistoryMessages(24);

const server = createServer(async (req, res) => {
  try {
    const path = decodeURIComponent(new URL(req.url, 'http://x').pathname);
    const file = normalize(join(WEB, path === '/' ? 'index.html' : path));
    const body = await readFile(file);
    res.writeHead(200, { 'Content-Type': MIME[extname(file)] || 'application/octet-stream' });
    res.end(body);
  } catch {
    res.writeHead(200, { 'Content-Type': 'application/json' });
    res.end('{}');
  }
});
await new Promise((r) => server.listen(0, '127.0.0.1', r));
const BASE = `http://127.0.0.1:${server.address().port}`;

async function setupPage(browser, { viewport, colorScheme, isMobile = false, hasTouch = false }) {
  let currentWs = null;
  const ctx = await browser.newContext({ viewport, colorScheme, isMobile, hasTouch });
  await ctx.addInitScript((scheme) => {
    localStorage.setItem('nebflow_token', 't');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('stand_input_history', '[]');
    if (scheme === 'dark') {
      localStorage.setItem('nebflow_theme', 'dark');
    } else {
      localStorage.setItem('nebflow_theme', 'light');
    }
  }, colorScheme);
  const page = await ctx.newPage();
  const pageErrors = [];
  page.on('pageerror', (e) => pageErrors.push(e.message));
  await page.route('**/api/**', (r) => r.fulfill({ json: {} }));
  await page.routeWebSocket(/\/ws/, (ws) => {
    currentWs = ws;
    ws.onMessage((raw) => {
      let m;
      try { m = JSON.parse(raw); } catch { return; }
      if (m.type === 'ping') { ws.send(JSON.stringify({ type: 'pong' })); return; }
      if (m.type === 'getHistory') {
        ws.send(JSON.stringify({
          type: 'historyPage',
          sessionId: m.sessionId,
          requestId: m.requestId,
          messages: HISTORY_MSGS,
          hasMore: false,
          offset: 0,
          total: HISTORY_MSGS.length,
        }));
      }
    });
    ws.send(JSON.stringify({
      type: 'configData',
      config: '{"features":{},"console":{"inputMode":"queue"}}',
      configured: true,
      onboarding: 'done',
      models: [],
      defaults: {},
    }));
    ws.send(JSON.stringify({
      type: 'sessionList',
      sessions: [{ id: SID, name: '思考流滚动测试' }],
      activeId: SID,
      folders: [],
    }));
  });

  await page.goto(BASE + '/index.html');
  await page.waitForSelector('#input', { state: 'visible', timeout: 20000 });
  await sleep(1500);
  if (colorScheme === 'dark') {
    await page.evaluate(() => {
      document.documentElement.classList.add('dark');
      document.documentElement.dataset.theme = 'dark';
    });
  }

  const sendFrames = (frames) => {
    for (const f of frames) currentWs.send(JSON.stringify(f));
  };
  const readMetrics = () => page.evaluate(() => {
    const chat = document.getElementById('chat');
    const think = document.querySelector('#chat .nf-workline .nf-wl-think');
    return {
      scrollTop: chat ? chat.scrollTop : -1,
      scrollHeight: chat ? chat.scrollHeight : -1,
      clientHeight: chat ? chat.clientHeight : -1,
      distFromBottom: chat ? (chat.scrollHeight - chat.scrollTop - chat.clientHeight) : -1,
      hasThinkingLine: !!think,
      thinkingTextLen: think ? (think.textContent || '').length : 0,
    };
  });

  return { ctx, page, pageErrors, sendFrames, readMetrics };
}

async function injectThinkingDeltas(sendFrames, count, startBlock, prefix = '正在深度分析滚动意图优先级与流式帧合并策略') {
  for (let i = 0; i < count; i++) {
    sendFrames([{
      type: 'thinkingDelta',
      sessionId: SID,
      round: 0,
      block: startBlock + i,
      delta: ` [${startBlock + i}]${prefix}，确保用户上滑查看历史时绝不拉回底部；`,
    }]);
    await sleep(35);
  }
}

async function runDesktopCase(browser, colorScheme, shotName) {
  const tag = `desktop-${colorScheme}`;
  const { ctx, page, pageErrors, sendFrames, readMetrics } = await setupPage(browser, {
    viewport: { width: 1440, height: 900 },
    colorScheme,
  });
  try {
    const init = await readMetrics();
    ok(`${tag}: 历史消息铺设可滚动且初始贴底`,
      init.scrollHeight > init.clientHeight + 800 && init.distFromBottom < 30,
      `sh=${init.scrollHeight} ch=${init.clientHeight} dist=${init.distFromBottom}`);

    await page.fill('#input', '请开始长思考分析');
    await page.keyboard.press('Enter');
    await sleep(250);
    sendFrames([
      { type: 'sessionBusy', sessionId: SID, busy: true },
      { type: 'thinking', sessionId: SID },
    ]);
    await injectThinkingDeltas(sendFrames, 6, 0);
    await sleep(80);

    const streamingBottom = await readMetrics();
    ok(`${tag}: 思考单行流式在底部时正常自动跟随`,
      streamingBottom.hasThinkingLine && streamingBottom.distFromBottom < 30,
      `hasThink=${streamingBottom.hasThinkingLine} dist=${streamingBottom.distFromBottom}`);

    // 小幅上滑（-120px < NEAR_BOTTOM_PX=200）：验证阈值内上滑不被下一帧拉回
    const box = await page.locator('#chat').boundingBox();
    await page.mouse.move(box.x + box.width / 2, box.y + box.height / 2);
    await page.mouse.wheel(0, -120);
    await sleep(100);
    const afterSmallWheel = await readMetrics();
    await injectThinkingDeltas(sendFrames, 16, 10);
    await sleep(80);
    const afterSmallStream = await readMetrics();
    ok(`${tag}: 小幅上滑(-120px)后注入16帧思考delta，scrollTop不被拉回底部`,
      afterSmallWheel.distFromBottom >= 60 && Math.abs(afterSmallStream.scrollTop - afterSmallWheel.scrollTop) <= 2,
      `before=${afterSmallWheel.scrollTop} after=${afterSmallStream.scrollTop} dist=${afterSmallStream.distFromBottom}`);

    // 继续大幅上滑（-400px）查看更早的历史消息
    await page.mouse.wheel(0, -400);
    await sleep(120);
    const afterBigWheel = await readMetrics();
    await injectThinkingDeltas(sendFrames, 18, 30);
    await sleep(80);
    const afterBigStream = await readMetrics();
    ok(`${tag}: 大幅上滑(-400px)后注入18帧思考delta，scrollTop稳定停留在上方`,
      afterBigWheel.distFromBottom >= 400 && Math.abs(afterBigStream.scrollTop - afterBigWheel.scrollTop) <= 2,
      `before=${afterBigWheel.scrollTop} after=${afterBigStream.scrollTop} dist=${afterBigStream.distFromBottom}`);

    if (EVIDENCE_DIR && shotName) {
      await mkdir(EVIDENCE_DIR, { recursive: true });
      await page.screenshot({ path: join(EVIDENCE_DIR, shotName) });
    }

    // 主动滚回底部后恢复自动跟随
    await page.mouse.wheel(0, 900);
    await sleep(150);
    await injectThinkingDeltas(sendFrames, 10, 50);
    await sleep(100);
    const afterReturn = await readMetrics();
    ok(`${tag}: 滚回底部后继续思考流式，自动跟随正常恢复`,
      afterReturn.distFromBottom < 30,
      `dist=${afterReturn.distFromBottom}`);

    ok(`${tag}: 零 pageerror`, pageErrors.length === 0, JSON.stringify(pageErrors));
  } finally {
    await ctx.close();
  }
}

async function touchSwipe(page, cdp, x, startY, endY, steps = 10) {
  await cdp.send('Input.dispatchTouchEvent', {
    type: 'touchStart',
    touchPoints: [{ x, y: startY, id: 1 }],
  });
  let prevY = startY;
  for (let i = 1; i <= steps; i++) {
    const y = Math.round(startY + ((endY - startY) * i) / steps);
    const dy = y - prevY;
    prevY = y;
    await cdp.send('Input.dispatchTouchEvent', {
      type: 'touchMove',
      touchPoints: [{ x, y, id: 1 }],
    });
    // Headless Chromium's dispatchTouchEvent fires DOM touch events without
    // driving compositor scroll; advance scrollTop in lockstep with finger dy.
    await page.evaluate((delta) => {
      const chat = document.getElementById('chat');
      if (chat) chat.scrollTop = Math.max(0, chat.scrollTop - delta);
    }, dy);
    await sleep(16);
  }
  await cdp.send('Input.dispatchTouchEvent', {
    type: 'touchEnd',
    touchPoints: [],
  });
}

async function runMobileCase(browser, shotName) {
  const tag = 'mobile-390x844';
  const { ctx, page, pageErrors, sendFrames, readMetrics } = await setupPage(browser, {
    viewport: { width: 390, height: 844 },
    colorScheme: 'light',
    isMobile: true,
    hasTouch: true,
  });
  try {
    // 移动端默认落在消息列表壳，切入活跃会话的 #main/#chat 视图
    await page.evaluate(async () => {
      const nav = await import('/js/mobile/navController.js');
      if (typeof nav.navigateTo === 'function') nav.navigateTo('chat');
      else if (typeof nav.openMobileChat === 'function') nav.openMobileChat();
    });
    await sleep(400);
    const cdp = await ctx.newCDPSession(page);
    const init = await readMetrics();
    ok(`${tag}: 历史消息铺设可滚动且初始贴底`,
      init.scrollHeight > init.clientHeight + 800 && init.distFromBottom < 30,
      `sh=${init.scrollHeight} ch=${init.clientHeight} dist=${init.distFromBottom}`);

    await page.fill('#input', '手机端思考流测试');
    await page.keyboard.press('Enter');
    await sleep(250);
    sendFrames([
      { type: 'sessionBusy', sessionId: SID, busy: true },
      { type: 'thinking', sessionId: SID },
    ]);
    await injectThinkingDeltas(sendFrames, 6, 0);
    await sleep(80);

    const streamingBottom = await readMetrics();
    ok(`${tag}: 思考单行流式在底部时正常自动跟随`,
      streamingBottom.hasThinkingLine && streamingBottom.distFromBottom < 30,
      `hasThink=${streamingBottom.hasThinkingLine} dist=${streamingBottom.distFromBottom}`);

    // 手机触控下滑手势（内容上滚查看历史）
    await touchSwipe(page, cdp, 195, 260, 660, 12);
    await sleep(200);
    const afterTouch = await readMetrics();
    await injectThinkingDeltas(sendFrames, 18, 10);
    await sleep(80);
    const afterTouchStream = await readMetrics();
    ok(`${tag}: 触控上滑后注入18帧思考delta，scrollTop稳定停留在上方`,
      afterTouch.distFromBottom >= 200 && Math.abs(afterTouchStream.scrollTop - afterTouch.scrollTop) <= 2,
      `before=${afterTouch.scrollTop} after=${afterTouchStream.scrollTop} dist=${afterTouchStream.distFromBottom}`);

    if (EVIDENCE_DIR && shotName) {
      await mkdir(EVIDENCE_DIR, { recursive: true });
      await page.screenshot({ path: join(EVIDENCE_DIR, shotName) });
    }

    // 触控滑回底部，恢复自动跟随
    await touchSwipe(page, cdp, 195, 640, 120, 10);
    await touchSwipe(page, cdp, 195, 640, 120, 10);
    await sleep(250);
    await injectThinkingDeltas(sendFrames, 10, 35);
    await sleep(100);
    const afterReturn = await readMetrics();
    ok(`${tag}: 触控滑回底部后继续思考流式，自动跟随正常恢复`,
      afterReturn.distFromBottom < 30,
      `dist=${afterReturn.distFromBottom}`);

    ok(`${tag}: 零 pageerror`, pageErrors.length === 0, JSON.stringify(pageErrors));
  } finally {
    await ctx.close();
  }
}

const browser = await chromium.launch();
try {
  await runDesktopCase(browser, 'light', 'desktop-light-thinking-scrolled-up.png');
  await runDesktopCase(browser, 'dark', 'desktop-dark-thinking-scrolled-up.png');
  await runMobileCase(browser, 'mobile-thinking-scrolled-up.png');
} finally {
  await browser.close();
  server.close();
}

if (failures > 0) {
  console.error(`\nFAILED: ${failures} assertion(s)`);
  process.exit(1);
}
console.log('\nALL PASSED');
